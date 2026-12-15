package com.sysadmindoc.alarmclock.ui.alarmfiring

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import com.squareup.moshi.Moshi
import com.sysadmindoc.alarmclock.data.local.entity.AlarmConfigurationSnapshot
import com.sysadmindoc.alarmclock.data.local.entity.AlarmSessionEntity
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.data.preferences.AppSettings
import com.sysadmindoc.alarmclock.data.preferences.PreferencesManager
import com.sysadmindoc.alarmclock.data.repository.AlarmEventRepository
import com.sysadmindoc.alarmclock.data.repository.AlarmRepository
import com.sysadmindoc.alarmclock.data.repository.WeatherRepository
import com.sysadmindoc.alarmclock.domain.AlarmScheduler
import com.sysadmindoc.alarmclock.domain.session.AlarmSessionRuntimeBridge
import com.sysadmindoc.alarmclock.domain.session.AlarmSessionState
import com.sysadmindoc.alarmclock.domain.session.CanonicalBridgeResolution
import com.sysadmindoc.alarmclock.domain.session.ForegroundOwnerLease
import com.sysadmindoc.alarmclock.domain.session.LifoForegroundElectionResult
import com.sysadmindoc.alarmclock.service.AlarmFireDismissContract
import com.sysadmindoc.alarmclock.service.AlarmRuntimeState
import com.sysadmindoc.alarmclock.service.AlarmService
import com.sysadmindoc.alarmclock.ui.alarmfiring.challenges.Challenge
import com.sysadmindoc.alarmclock.ui.alarmfiring.challenges.ChallengeNoticeTone
import com.sysadmindoc.alarmclock.ui.alarmfiring.challenges.DigitalInkChallengeRecognizer
import com.sysadmindoc.alarmclock.ui.alarmfiring.challenges.DigitalInkRecognitionRequest
import com.sysadmindoc.alarmclock.ui.alarmfiring.challenges.DigitalInkRecognitionResult
import com.sysadmindoc.alarmclock.ui.alarmfiring.challenges.InkPoint
import com.sysadmindoc.alarmclock.ui.alarmfiring.challenges.InkStroke
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The firing ViewModel had no test at all, which is how the voice and
 * handwriting notice tones shipped unverified: nothing said that a rejected
 * answer reads as a problem and an accepted one reads as success.
 *
 * The other thing pinned here is the fail-open rule. Dismissal stays locked
 * until the alarm row is loaded, so every path out of loading has to unlock it.
 * An alarm that cannot be turned off is worse than a challenge that gets
 * skipped.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class)
class AlarmFiringViewModelTest {

    private val dispatcher = StandardTestDispatcher()
    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var repository: AlarmRepository
    private lateinit var recognizer: FakeInkRecognizer

    @Before
    fun setUp() {
        (context.applicationContext as? com.sysadmindoc.alarmclock.AlarmClockApp)?.onTerminate()
        AlarmService.clearUiGuardsForTesting()
        Dispatchers.setMain(dispatcher)
        repository = mockk(relaxed = true)
        recognizer = FakeInkRecognizer()
    }

    @After
    fun tearDown() {
        (context.applicationContext as? com.sysadmindoc.alarmclock.AlarmClockApp)?.onTerminate()
        AlarmService.clearUiGuardsForTesting()
        Dispatchers.resetMain()
    }

    @Test
    fun `a rejected voice answer reads as a problem`() = runTest(dispatcher) {
        val viewModel = viewModelFor(challengeType = "VOICE_PHRASE")
        advanceUntilIdle()

        viewModel.submitVoicePhrase("this is not the phrase at all")

        val state = viewModel.uiState.value
        assertEquals(ChallengeNoticeTone.PROBLEM, state.voiceStatusTone)
        assertFalse(state.challengeSolved)
        assertEquals(1, state.wrongAttempts)
        assertEquals(1, state.totalWrongAttempts)
        // The transcript is kept so the user can see what was heard.
        assertEquals("this is not the phrase at all", state.voiceTranscript)
    }

    @Test
    fun `an accepted voice answer reads as success and finishes the chain`() = runTest(dispatcher) {
        val viewModel = viewModelFor(challengeType = "VOICE_PHRASE")
        advanceUntilIdle()
        // The phrase is picked at random when the challenge is built, so it has
        // to be read back rather than assumed.
        val phrase = (viewModel.uiState.value.challenge as Challenge.VoicePhraseChallenge).phrase

        viewModel.submitVoicePhrase(phrase)

        val state = viewModel.uiState.value
        assertEquals(ChallengeNoticeTone.SUCCESS, state.voiceStatusTone)
        assertTrue(state.challengeSolved)
        assertEquals(0, state.totalWrongAttempts)
    }

    @Test
    fun `saying nothing at all is a problem, not a pass`() = runTest(dispatcher) {
        val viewModel = viewModelFor(challengeType = "VOICE_PHRASE")
        advanceUntilIdle()

        viewModel.submitVoicePhrase("   ")

        assertEquals(ChallengeNoticeTone.PROBLEM, viewModel.uiState.value.voiceStatusTone)
        assertFalse(viewModel.uiState.value.challengeSolved)
    }

    @Test
    fun `handwriting shows progress while the recogniser is working`() = runTest(dispatcher) {
        val viewModel = viewModelFor(challengeType = "HANDWRITING")
        advanceUntilIdle()
        var toneDuringRecognition: ChallengeNoticeTone? = null
        var busyDuringRecognition = false
        recognizer.onRecognize = {
            toneDuringRecognition = viewModel.uiState.value.handwritingStatusTone
            busyDuringRecognition = viewModel.uiState.value.handwritingBusy
        }
        recognizer.result = DigitalInkRecognitionResult(candidates = listOf("something else"))

        viewModel.submitHandwriting(strokes = listOf(stroke()), width = 100f, height = 100f)
        advanceUntilIdle()

        assertEquals(ChallengeNoticeTone.PROGRESS, toneDuringRecognition)
        assertTrue("the canvas should be locked while recognising", busyDuringRecognition)
        assertFalse("the canvas must unlock afterwards", viewModel.uiState.value.handwritingBusy)
    }

    @Test
    fun `handwriting the wrong word reads as a problem`() = runTest(dispatcher) {
        val viewModel = viewModelFor(challengeType = "HANDWRITING")
        advanceUntilIdle()
        recognizer.result = DigitalInkRecognitionResult(candidates = listOf("something else"))

        viewModel.submitHandwriting(strokes = listOf(stroke()), width = 100f, height = 100f)
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertEquals(ChallengeNoticeTone.PROBLEM, state.handwritingStatusTone)
        assertFalse(state.challengeSolved)
        assertEquals(1, state.wrongAttempts)
    }

    @Test
    fun `handwriting the right word reads as success`() = runTest(dispatcher) {
        val viewModel = viewModelFor(challengeType = "HANDWRITING")
        advanceUntilIdle()
        val target = (viewModel.uiState.value.challenge as Challenge.HandwritingChallenge).targetText
        recognizer.result = DigitalInkRecognitionResult(candidates = listOf(target))

        viewModel.submitHandwriting(strokes = listOf(stroke()), width = 100f, height = 100f)
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertEquals(ChallengeNoticeTone.SUCCESS, state.handwritingStatusTone)
        assertTrue(state.challengeSolved)
        assertFalse(state.handwritingBusy)
    }

    @Test
    fun `an unavailable recogniser is a problem the user can work around`() = runTest(dispatcher) {
        val viewModel = viewModelFor(challengeType = "HANDWRITING")
        advanceUntilIdle()
        recognizer.result = DigitalInkRecognitionResult(
            candidates = emptyList(),
            unavailableReason = "model not downloaded"
        )

        viewModel.submitHandwriting(strokes = listOf(stroke()), width = 100f, height = 100f)
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertEquals(ChallengeNoticeTone.PROBLEM, state.handwritingStatusTone)
        assertFalse(state.handwritingBusy)
        // Not counted against the user: the recogniser failed, they did not.
        assertEquals(0, state.wrongAttempts)

        // The typed fallback still has to work, or the alarm is unbeatable.
        val target = (state.challenge as Challenge.HandwritingChallenge).targetText
        viewModel.submitHandwritingFallback(target)
        assertEquals(ChallengeNoticeTone.SUCCESS, viewModel.uiState.value.handwritingStatusTone)
        assertTrue(viewModel.uiState.value.challengeSolved)
    }

    @Test
    fun `an empty canvas never reaches the recogniser`() = runTest(dispatcher) {
        val viewModel = viewModelFor(challengeType = "HANDWRITING")
        advanceUntilIdle()

        viewModel.submitHandwriting(
            strokes = listOf(InkStroke(points = listOf(InkPoint(1f, 1f, 0L)))),
            width = 100f,
            height = 100f
        )
        advanceUntilIdle()

        assertEquals(0, recognizer.calls)
        assertEquals(ChallengeNoticeTone.PROBLEM, viewModel.uiState.value.handwritingStatusTone)
    }

    @Test
    fun `a missing alarm row still unlocks dismissal`() = runTest(dispatcher) {
        coEvery { repository.getById(any()) } returns null

        val viewModel = viewModel()
        advanceUntilIdle()

        assertTrue(
            "dismissal stays locked, so the alarm would ring with no way to stop it",
            viewModel.uiState.value.alarmLoaded
        )
    }

    @Test
    fun `a failure while loading still unlocks dismissal`() = runTest(dispatcher) {
        coEvery { repository.getById(any()) } throws IllegalStateException("database gone")

        val viewModel = viewModel()
        advanceUntilIdle()

        assertTrue(viewModel.uiState.value.alarmLoaded)
    }

    @Test
    fun `submitting the wrong kind of answer changes nothing`() = runTest(dispatcher) {
        val viewModel = viewModelFor(challengeType = "VOICE_PHRASE")
        advanceUntilIdle()
        val before = viewModel.uiState.value

        // The screen for another challenge type cannot reach into this one.
        viewModel.submitHandwriting(strokes = listOf(stroke()), width = 100f, height = 100f)
        viewModel.submitHandwritingFallback("anything")
        advanceUntilIdle()

        assertEquals(before, viewModel.uiState.value)
        assertEquals(0, recognizer.calls)
    }

    @Test
    fun `a technical failure swaps the challenge for math for the current session`() = runTest(dispatcher) {
        val viewModel = viewModelFor(challengeType = "SHAKE")
        advanceUntilIdle()
        val originalChallenge = viewModel.uiState.value.challenge
        assertTrue(originalChallenge is Challenge.ShakeChallenge)

        viewModel.handleTechnicalFailure("SENSOR_ERROR")

        val state = viewModel.uiState.value
        assertTrue("challenge should be math after failure", state.challenge is Challenge.MathChallenge)
        assertEquals("MATH_MEDIUM", state.challenge?.type?.name)
        assertFalse("challengeNotice should be populated", state.challengeNotice.isBlank())
        assertFalse("challengeSolved should stay false", state.challengeSolved)
        // Verify state reset
        assertEquals(0, state.shakeCount)
    }

    @Test
    fun `NFC hardware missing swaps the challenge for math`() = runTest(dispatcher) {
        val viewModel = viewModelFor(challengeType = "NFC_SCAN", nfcTagId = "nfc_tag_123")
        advanceUntilIdle()
        assertTrue(viewModel.uiState.value.challenge is Challenge.NfcChallenge)

        viewModel.handleTechnicalFailure("NFC_HARDWARE_MISSING")

        val state = viewModel.uiState.value
        assertTrue(state.challenge is Challenge.MathChallenge)
        assertEquals("MATH_MEDIUM", state.challenge?.type?.name)
    }

    @Test
    fun `canonical snooze cap refuses snooze even without a challenge`() = runTest(dispatcher) {
        val scheduledAt = 1_850_000_000_000L
        val fireId = AlarmFireDismissContract.fireId(5L, scheduledAt)
        val alarm = Alarm(
            id = 5L,
            hour = 7,
            minute = 0,
            label = "Capped",
            isEnabled = true,
            challengeType = "NONE",
            maxSnoozeCount = 1,
            snoozeDurationMinutes = 10,
            nextTriggerTime = scheduledAt
        )
        coEvery { repository.getById(5L) } returns alarm
        val session = AlarmSessionEntity(
            sessionId = "sess-5",
            admissionKey = "adm-5",
            alarmId = 5L,
            originKind = "NORMAL",
            originScheduleKind = "ONE_TIME",
            generation = 1,
            revision = 1,
            fireId = fireId,
            occurrenceKey = "occ-5",
            canonicalBaseTriggerMs = scheduledAt,
            scheduledTargetEpochMs = scheduledAt,
            sessionState = AlarmSessionState.FIRING.name,
            sessionVersion = 2L,
            creationSequence = 3L,
            snoozeCount = 1,
            createdAtEpochMs = scheduledAt,
            createdElapsedRealtimeMs = 1_000L,
            bootCount = 10L,
            updatedAtEpochMs = scheduledAt + 1_000L,
            absoluteDeadlineEpochMs = scheduledAt + 18_000_000L,
            configurationSnapshotJson = "{}"
        )
        val lease = ForegroundOwnerLease(
            ownerEpoch = 1L,
            sessionId = session.sessionId,
            sessionVersion = session.sessionVersion,
            creationSequence = session.creationSequence,
            admissionKey = session.admissionKey,
            generation = session.generation,
            revision = session.revision,
            bridgeInstanceToken = "lease-token-5",
            observedSequenceWatermark = 3L
        )
        val bridge = mockk<AlarmSessionRuntimeBridge>(relaxed = true)
        coEvery { bridge.observedSequenceWatermark() } returns 3L
        coEvery { bridge.projectForegroundOwnerReadOnly(any(), any(), any(), any()) } returns
            LifoForegroundElectionResult.ForegroundOwner(
                session = session,
                ownerLease = lease,
                isRingingEligible = true
            )

        val viewModel = canonicalViewModel(
            savedStateHandle = canonicalSavedStateHandle(session, lease),
            bridge = bridge
        )
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertTrue(state.alarmLoaded)
        assertEquals(1, state.snoozesUsed)
        assertEquals(0, state.snoozesRemaining)
        assertFalse("Canonical snooze cap must refuse even non-challenge alarms", state.snoozeAllowed)
    }

    @Test
    fun `canonical challengeUnlocked true skips challenge on WakeCheck refire`() = runTest(dispatcher) {
        val scheduledAt = 1_850_000_000_000L
        val fireId = AlarmFireDismissContract.fireId(5L, scheduledAt)
        val alarm = Alarm(
            id = 5L,
            hour = 7,
            minute = 0,
            label = "WakeCheck",
            isEnabled = true,
            challengeType = "MATH_MEDIUM",
            wakeConfirmEnabled = true,
            nextTriggerTime = scheduledAt
        )
        coEvery { repository.getById(5L) } returns alarm
        val session = AlarmSessionEntity(
            sessionId = "sess-wc",
            admissionKey = "adm-wc",
            alarmId = 5L,
            originKind = "NORMAL",
            originScheduleKind = "ONE_TIME",
            generation = 1,
            revision = 1,
            fireId = fireId,
            occurrenceKey = "occ-wc",
            canonicalBaseTriggerMs = scheduledAt,
            scheduledTargetEpochMs = scheduledAt,
            sessionState = AlarmSessionState.FIRING.name,
            sessionVersion = 5L,
            creationSequence = 4L,
            challengeUnlocked = true,
            createdAtEpochMs = scheduledAt,
            createdElapsedRealtimeMs = 1_000L,
            bootCount = 10L,
            updatedAtEpochMs = scheduledAt + 5_000L,
            absoluteDeadlineEpochMs = scheduledAt + 18_000_000L,
            configurationSnapshotJson = "{}"
        )
        val lease = ForegroundOwnerLease(
            ownerEpoch = 2L,
            sessionId = session.sessionId,
            sessionVersion = session.sessionVersion,
            creationSequence = session.creationSequence,
            admissionKey = session.admissionKey,
            generation = session.generation,
            revision = session.revision,
            bridgeInstanceToken = "lease-token-wc",
            observedSequenceWatermark = 4L
        )
        val bridge = mockk<AlarmSessionRuntimeBridge>(relaxed = true)
        coEvery { bridge.observedSequenceWatermark() } returns 4L
        coEvery { bridge.projectForegroundOwnerReadOnly(any(), any(), any(), any()) } returns
            LifoForegroundElectionResult.ForegroundOwner(
                session = session,
                ownerLease = lease,
                isRingingEligible = true
            )

        val viewModel = canonicalViewModel(
            savedStateHandle = canonicalSavedStateHandle(session, lease),
            bridge = bridge
        )
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertTrue(state.alarmLoaded)
        assertEquals(null, state.challenge)
        assertTrue(state.challengeSolved)
        assertTrue(state.canDismiss)
    }

    @Test
    fun `syncCanonicalEnvelope updates version and watermark only for matching operational lease`() = runTest(dispatcher) {
        val scheduledAt = 1_850_000_000_000L
        val fireId = AlarmFireDismissContract.fireId(5L, scheduledAt)
        coEvery { repository.getById(5L) } returns Alarm(
            id = 5L,
            hour = 7,
            minute = 0,
            label = "EnvelopeSync",
            isEnabled = true,
            challengeType = "MATH_EASY",
            nextTriggerTime = scheduledAt
        )
        val session = AlarmSessionEntity(
            sessionId = "sess-sync",
            admissionKey = "adm-sync",
            alarmId = 5L,
            originKind = "NORMAL",
            originScheduleKind = "ONE_TIME",
            generation = 1,
            revision = 1,
            fireId = fireId,
            occurrenceKey = "occ-sync",
            canonicalBaseTriggerMs = scheduledAt,
            scheduledTargetEpochMs = scheduledAt,
            sessionState = AlarmSessionState.FIRING.name,
            sessionVersion = 1L,
            creationSequence = 2L,
            createdAtEpochMs = scheduledAt,
            createdElapsedRealtimeMs = 1_000L,
            bootCount = 10L,
            updatedAtEpochMs = scheduledAt,
            absoluteDeadlineEpochMs = scheduledAt + 18_000_000L,
            configurationSnapshotJson = "{}"
        )
        val lease = ForegroundOwnerLease(
            ownerEpoch = 3L,
            sessionId = session.sessionId,
            sessionVersion = session.sessionVersion,
            creationSequence = session.creationSequence,
            admissionKey = session.admissionKey,
            generation = session.generation,
            revision = session.revision,
            bridgeInstanceToken = "lease-token-sync",
            observedSequenceWatermark = 2L
        )
        val bridge = mockk<AlarmSessionRuntimeBridge>(relaxed = true)
        coEvery { bridge.observedSequenceWatermark() } returns 2L
        coEvery { bridge.projectForegroundOwnerReadOnly(any(), any(), any(), any()) } returns
            LifoForegroundElectionResult.ForegroundOwner(
                session = session,
                ownerLease = lease,
                isRingingEligible = true
            )

        val viewModel = canonicalViewModel(
            savedStateHandle = canonicalSavedStateHandle(session, lease),
            bridge = bridge
        )
        advanceUntilIdle()

        val initial = AlarmFireDismissContract.CanonicalEnvelope.fromSession(session, lease)
        // Non-operational envelope must be ignored
        viewModel.syncCanonicalEnvelope(initial.copy(sessionVersion = 2L, leaseToken = ""))
        assertEquals(1L, viewModel.uiState.value.sessionVersion)

        // Mismatching leaseToken must be ignored
        viewModel.syncCanonicalEnvelope(initial.copy(sessionVersion = 2L, leaseToken = "other-token"))
        assertEquals(1L, viewModel.uiState.value.sessionVersion)

        // Matching operational advance updates version & watermark
        viewModel.syncCanonicalEnvelope(initial.copy(sessionVersion = 3L, leaseWatermark = 9L))
        assertEquals(3L, viewModel.uiState.value.sessionVersion)
        assertEquals(9L, viewModel.uiState.value.leaseWatermark)
    }

    @Test
    fun `canonical backgroundWaitingCount is projected and Quick Alarm disables snooze`() = runTest(dispatcher) {
        val scheduledAt = 1_850_000_000_000L
        val fireId = AlarmFireDismissContract.fireId(6L, scheduledAt)
        val quickAlarm = Alarm(
            id = 6L,
            hour = 7,
            minute = 15,
            label = "Quick Nap",
            isEnabled = true,
            kind = Alarm.KIND_QUICK,
            quickTriggerEpochMs = scheduledAt,
            snoozeDurationMinutes = 5,
            maxSnoozeCount = 3,
            nextTriggerTime = scheduledAt
        )
        coEvery { repository.getById(6L) } returns quickAlarm
        val snapshot = AlarmConfigurationSnapshot.from(quickAlarm, AppSettings())
        val snapshotJson = snapshotAdapter.toJson(snapshot)
        val session = AlarmSessionEntity(
            sessionId = "sess-quick",
            admissionKey = "adm-quick",
            alarmId = 6L,
            originKind = "QUICK",
            originScheduleKind = "ONE_TIME",
            generation = 1,
            revision = 1,
            fireId = fireId,
            occurrenceKey = "occ-quick",
            canonicalBaseTriggerMs = scheduledAt,
            scheduledTargetEpochMs = scheduledAt,
            sessionState = AlarmSessionState.FIRING.name,
            sessionVersion = 1L,
            creationSequence = 5L,
            createdAtEpochMs = scheduledAt,
            createdElapsedRealtimeMs = 1_000L,
            bootCount = 10L,
            updatedAtEpochMs = scheduledAt,
            absoluteDeadlineEpochMs = scheduledAt + 18_000_000L,
            configurationSnapshotJson = snapshotJson
        )
        val lease = ForegroundOwnerLease(
            ownerEpoch = 1L,
            sessionId = session.sessionId,
            sessionVersion = session.sessionVersion,
            creationSequence = session.creationSequence,
            admissionKey = session.admissionKey,
            generation = session.generation,
            revision = session.revision,
            bridgeInstanceToken = "lease-quick",
            observedSequenceWatermark = 5L
        )
        val bridge = mockk<AlarmSessionRuntimeBridge>(relaxed = true)
        coEvery { bridge.observedSequenceWatermark() } returns 5L
        every { bridge.parseConfigurationSnapshot(any()) } answers {
            snapshotAdapter.fromJson(firstArg<String>())
        }
        coEvery { bridge.projectForegroundOwnerReadOnly(any(), any(), any(), any()) } returns
            LifoForegroundElectionResult.ForegroundOwner(
                session = session,
                ownerLease = lease,
                isRingingEligible = true,
                backgroundWaitingCount = 2
            )

        val viewModel = canonicalViewModel(
            savedStateHandle = canonicalSavedStateHandle(session, lease),
            bridge = bridge
        )
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertTrue(state.alarmLoaded)
        assertEquals(2, state.backgroundWaitingCount)
        assertFalse("Quick Alarm must never offer snooze", state.snoozeAllowed)
        assertEquals(0, state.snoozesRemaining)
    }

    @Test
    fun `canonical SNOOZED FG recovery projects snoozed state and synthesizes alarm when row missing`() = runTest(dispatcher) {
        val scheduledAt = 1_850_000_000_000L
        val refireAt = scheduledAt + 300_000L
        val fireId = AlarmFireDismissContract.fireId(7L, scheduledAt)
        coEvery { repository.getById(7L) } returns null
        val snapshot = AlarmConfigurationSnapshot(
            alarmId = 7L,
            kind = "NORMAL",
            label = "Snapshot Alarm",
            group = "Work",
            ringtoneUri = "",
            ringtonePool = "",
            vibrationEnabled = true,
            vibrationIntensity = 2,
            vibrationPattern = "DEFAULT",
            volume = 80,
            overrideSystemVolume = false,
            gradualVolumeSeconds = 0,
            snoozeEnabled = true,
            snoozeDurationMinutes = 5,
            maxSnoozeCount = 2,
            progressiveSnoozeEnabled = false,
            wakeConfirmEnabled = false,
            wakeConfirmDelayMinutes = 3,
            challengeType = "MATH_EASY",
            challengeChain = "",
            walkStepsRequired = 10,
            requiredSquats = 5,
            holdToDismissEnabled = false,
            hardwareButtonAction = "NONE",
            dismissAtRingtoneEnd = false,
            locationDismissEnabled = false,
            quickTriggerEpochMs = 0L
        )
        val session = AlarmSessionEntity(
            sessionId = "sess-snoozed",
            admissionKey = "adm-snoozed",
            alarmId = 7L,
            originKind = "NORMAL",
            originScheduleKind = "ONE_TIME",
            generation = 1,
            revision = 1,
            fireId = fireId,
            occurrenceKey = "occ-snoozed",
            canonicalBaseTriggerMs = scheduledAt,
            scheduledTargetEpochMs = scheduledAt,
            sessionState = AlarmSessionState.SNOOZED.name,
            sessionVersion = 2L,
            creationSequence = 6L,
            snoozeCount = 1,
            refireEpochMs = refireAt,
            createdAtEpochMs = scheduledAt,
            createdElapsedRealtimeMs = 1_000L,
            bootCount = 10L,
            updatedAtEpochMs = scheduledAt + 1_000L,
            absoluteDeadlineEpochMs = scheduledAt + 18_000_000L,
            configurationSnapshotJson = snapshotAdapter.toJson(snapshot)
        )
        val lease = ForegroundOwnerLease(
            ownerEpoch = 4L,
            sessionId = session.sessionId,
            sessionVersion = session.sessionVersion,
            creationSequence = session.creationSequence,
            admissionKey = session.admissionKey,
            generation = session.generation,
            revision = session.revision,
            bridgeInstanceToken = "lease-snoozed",
            observedSequenceWatermark = 6L
        )
        val bridge = mockk<AlarmSessionRuntimeBridge>(relaxed = true)
        coEvery { bridge.observedSequenceWatermark() } returns 6L
        every { bridge.parseConfigurationSnapshot(any()) } answers {
            snapshotAdapter.fromJson(firstArg<String>())
        }
        coEvery { bridge.projectForegroundOwnerReadOnly(any(), any(), any(), any()) } returns
            LifoForegroundElectionResult.ForegroundOwner(
                session = session,
                ownerLease = lease,
                isRingingEligible = false,
                backgroundWaitingCount = 1
            )

        val handle = SavedStateHandle(
            mapOf(
                AlarmScheduler.EXTRA_ALARM_ID to session.alarmId,
                AlarmScheduler.EXTRA_SCHEDULED_AT to session.canonicalBaseTriggerMs,
                AlarmScheduler.EXTRA_ALARM_FIRE_ID to session.fireId,
                AlarmService.EXTRA_ALARM_STATE to AlarmSessionState.SNOOZED.name,
                AlarmService.EXTRA_REFIRE_AT to refireAt,
                AlarmFireDismissContract.EXTRA_CANONICAL_SESSION_ID to session.sessionId,
                AlarmFireDismissContract.EXTRA_CANONICAL_VERSION to session.sessionVersion,
                AlarmFireDismissContract.EXTRA_CANONICAL_GENERATION to session.generation,
                AlarmFireDismissContract.EXTRA_CANONICAL_REVISION to session.revision,
                AlarmFireDismissContract.EXTRA_CANONICAL_OCCURRENCE_KEY to session.occurrenceKey,
                AlarmFireDismissContract.EXTRA_CANONICAL_OWNER_EPOCH to lease.ownerEpoch,
                AlarmFireDismissContract.EXTRA_CANONICAL_LEASE_WATERMARK to lease.observedSequenceWatermark,
                AlarmFireDismissContract.EXTRA_CANONICAL_LEASE_TOKEN to lease.bridgeInstanceToken
            )
        )
        val viewModel = canonicalViewModel(savedStateHandle = handle, bridge = bridge)
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertTrue(state.alarmLoaded)
        assertEquals("Snapshot Alarm", state.alarm?.label)
        assertEquals(AlarmSessionState.SNOOZED.name, state.activeState)
        assertEquals(refireAt, state.refireAt)
        assertEquals(1, state.backgroundWaitingCount)
        assertFalse("Already snoozed FG cannot snooze again directly", state.snoozeAllowed)
        assertFalse("Math challenge must remain gated until solved", state.canDismiss)
    }

    @Test
    fun `syncCanonicalEnvelope attaches lease onto read-only projection and refreshCanonicalProjection resets actionInFlight`() = runTest(dispatcher) {
        val scheduledAt = 1_850_000_000_000L
        val fireId = AlarmFireDismissContract.fireId(8L, scheduledAt)
        coEvery { repository.getById(8L) } returns Alarm(
            id = 8L,
            hour = 7,
            minute = 0,
            label = "ReadOnlyToLeased",
            isEnabled = true,
            challengeType = "NONE",
            nextTriggerTime = scheduledAt
        )
        val session = AlarmSessionEntity(
            sessionId = "sess-ro",
            admissionKey = "adm-ro",
            alarmId = 8L,
            originKind = "NORMAL",
            originScheduleKind = "ONE_TIME",
            generation = 1,
            revision = 1,
            fireId = fireId,
            occurrenceKey = "occ-ro",
            canonicalBaseTriggerMs = scheduledAt,
            scheduledTargetEpochMs = scheduledAt,
            sessionState = AlarmSessionState.FIRING.name,
            sessionVersion = 2L,
            creationSequence = 7L,
            createdAtEpochMs = scheduledAt,
            createdElapsedRealtimeMs = 1_000L,
            bootCount = 10L,
            updatedAtEpochMs = scheduledAt,
            absoluteDeadlineEpochMs = scheduledAt + 18_000_000L,
            configurationSnapshotJson = "{}"
        )
        val lease = ForegroundOwnerLease(
            ownerEpoch = 5L,
            sessionId = session.sessionId,
            sessionVersion = session.sessionVersion,
            creationSequence = session.creationSequence,
            admissionKey = session.admissionKey,
            generation = session.generation,
            revision = session.revision,
            bridgeInstanceToken = "lease-ro-attached",
            observedSequenceWatermark = 7L
        )
        val bridge = mockk<AlarmSessionRuntimeBridge>(relaxed = true)
        coEvery { bridge.observedSequenceWatermark() } returns 7L
        coEvery { bridge.projectForegroundOwnerReadOnly(any(), any(), any(), any()) } returns
            LifoForegroundElectionResult.ForegroundOwner(
                session = session,
                ownerLease = lease,
                isRingingEligible = true,
                backgroundWaitingCount = 1
            )

        val readOnlyHandle = SavedStateHandle(
            mapOf(
                AlarmScheduler.EXTRA_ALARM_ID to session.alarmId,
                AlarmScheduler.EXTRA_SCHEDULED_AT to session.canonicalBaseTriggerMs,
                AlarmScheduler.EXTRA_ALARM_FIRE_ID to session.fireId,
                AlarmService.EXTRA_ALARM_STATE to "FIRING",
                AlarmFireDismissContract.EXTRA_CANONICAL_SESSION_ID to session.sessionId,
                AlarmFireDismissContract.EXTRA_CANONICAL_VERSION to session.sessionVersion,
                AlarmFireDismissContract.EXTRA_CANONICAL_GENERATION to session.generation,
                AlarmFireDismissContract.EXTRA_CANONICAL_REVISION to session.revision,
                AlarmFireDismissContract.EXTRA_CANONICAL_OCCURRENCE_KEY to session.occurrenceKey
            )
        )
        val viewModel = canonicalViewModel(savedStateHandle = readOnlyHandle, bridge = bridge)
        advanceUntilIdle()
        assertEquals("", viewModel.uiState.value.leaseToken)

        // Stale operational lease (older version 1 < 2) must NOT attach
        val opEnv = AlarmFireDismissContract.CanonicalEnvelope.fromSession(session, lease)
        viewModel.syncCanonicalEnvelope(opEnv.copy(sessionVersion = 1L))
        assertEquals("", viewModel.uiState.value.leaseToken)

        // Matching operational lease attaches cleanly and resets actionInFlight
        viewModel.setActionInFlight(true)
        assertTrue(viewModel.uiState.value.actionInFlight)
        viewModel.syncCanonicalEnvelope(opEnv)
        assertEquals("lease-ro-attached", viewModel.uiState.value.leaseToken)
        assertEquals(5L, viewModel.uiState.value.ownerLeaseEpoch)
        assertFalse(viewModel.uiState.value.actionInFlight)

        // Projection update resets actionInFlight while keeping same session
        viewModel.setActionInFlight(true)
        coEvery { bridge.projectForegroundOwnerReadOnly(any(), any(), any(), any()) } returns
            LifoForegroundElectionResult.ForegroundOwner(
                session = session.copy(sessionVersion = 3L),
                ownerLease = lease,
                isRingingEligible = true,
                backgroundWaitingCount = 0
            )
        viewModel.refreshCanonicalProjection()
        advanceUntilIdle()
        assertFalse(viewModel.uiState.value.actionInFlight)
        assertEquals(3L, viewModel.uiState.value.sessionVersion)
        assertEquals(0, viewModel.uiState.value.backgroundWaitingCount)
        assertTrue(viewModel.finishEvents.replayCache.isEmpty())

        // When FG changes to another session B, refresh resets actionInFlight and finishes UI
        viewModel.setActionInFlight(true)
        val sessionB = session.copy(sessionId = "sess-other", alarmId = 99L, occurrenceKey = "occ-other")
        coEvery { bridge.projectForegroundOwnerReadOnly(any(), any(), any(), any()) } returns
            LifoForegroundElectionResult.ForegroundOwner(
                session = sessionB,
                ownerLease = lease.copy(sessionId = "sess-other"),
                isRingingEligible = true
            )
        viewModel.refreshCanonicalProjection()
        advanceUntilIdle()
        assertFalse(viewModel.uiState.value.actionInFlight)
        assertEquals(1, viewModel.finishEvents.replayCache.size)
    }

    @Test
    fun `canonical UI ignores legacy activeAlarm and AppSettings activeAlarmId`() = runTest(dispatcher) {
        val scheduledAt = 1_850_000_000_000L
        val fireId = AlarmFireDismissContract.fireId(9L, scheduledAt)
        coEvery { repository.getById(9L) } returns Alarm(
            id = 9L,
            hour = 8,
            minute = 0,
            label = "Canonical Truth",
            isEnabled = true,
            nextTriggerTime = scheduledAt
        )
        val session = AlarmSessionEntity(
            sessionId = "sess-truth",
            admissionKey = "adm-truth",
            alarmId = 9L,
            originKind = "NORMAL",
            originScheduleKind = "ONE_TIME",
            generation = 1,
            revision = 1,
            fireId = fireId,
            occurrenceKey = "occ-truth",
            canonicalBaseTriggerMs = scheduledAt,
            scheduledTargetEpochMs = scheduledAt,
            sessionState = AlarmSessionState.FIRING.name,
            sessionVersion = 1L,
            creationSequence = 8L,
            createdAtEpochMs = scheduledAt,
            createdElapsedRealtimeMs = 1_000L,
            bootCount = 10L,
            updatedAtEpochMs = scheduledAt,
            absoluteDeadlineEpochMs = scheduledAt + 18_000_000L,
            configurationSnapshotJson = "{}"
        )
        val lease = ForegroundOwnerLease(
            ownerEpoch = 6L,
            sessionId = session.sessionId,
            sessionVersion = session.sessionVersion,
            creationSequence = session.creationSequence,
            admissionKey = session.admissionKey,
            generation = session.generation,
            revision = session.revision,
            bridgeInstanceToken = "lease-truth",
            observedSequenceWatermark = 8L
        )
        val bridge = mockk<AlarmSessionRuntimeBridge>(relaxed = true)
        coEvery { bridge.observedSequenceWatermark() } returns 8L
        every { bridge.parseConfigurationSnapshot(any()) } answers {
            runCatching { snapshotAdapter.fromJson(firstArg<String>())?.takeIf { it.alarmId > 0L } }.getOrNull()
        }
        coEvery { bridge.projectForegroundOwnerReadOnly(any(), any(), any(), any()) } returns
            LifoForegroundElectionResult.ForegroundOwner(
                session = session,
                ownerLease = lease,
                isRingingEligible = true
            )

        // Corrupt legacy stores with conflicting alarm ID & SNOOZED state
        AlarmService.activeAlarm.set(
            AlarmService.Companion.ActiveAlarmSnapshot(999L, scheduledAt, "wrong-fire", scheduledAt, "SNOOZED")
        )
        AlarmRuntimeState.clear(context, 9L)
        val prefs: PreferencesManager = mockk(relaxed = true)
        val corruptedSettings = AppSettings(activeAlarmId = 999L, activeAlarmState = "SNOOZED")
        every { prefs.settings } returns flowOf(corruptedSettings)
        coEvery { prefs.getCurrentSettings() } returns corruptedSettings
        every { prefs.getCachedSettings() } returns corruptedSettings

        try {
            val viewModel = AlarmFiringViewModel(
                appContext = context,
                savedStateHandle = canonicalSavedStateHandle(session, lease),
                repository = repository,
                eventRepository = mockk(relaxed = true),
                preferencesManager = prefs,
                weatherRepository = mockk(relaxed = true),
                digitalInkChallengeRecognizer = recognizer
            ).apply {
                testCanonicalBridgeResolutionOverride = { CanonicalBridgeResolution.Active(bridge) }
                testClockAndBootProvider = { Triple(1_850_000_005_000L, 6_000L, 10L) }
            }
            advanceUntilIdle()

            assertTrue(viewModel.uiState.value.alarmLoaded)
            assertEquals("Canonical Truth", viewModel.uiState.value.alarm?.label)
            assertEquals(AlarmSessionState.FIRING.name, viewModel.uiState.value.activeState)
            assertTrue(viewModel.finishEvents.replayCache.isEmpty())
        } finally {
            AlarmService.activeAlarm.set(null)
        }
    }

    private fun canonicalSavedStateHandle(
        session: AlarmSessionEntity,
        lease: ForegroundOwnerLease
    ): SavedStateHandle = SavedStateHandle(
        mapOf(
            AlarmScheduler.EXTRA_ALARM_ID to session.alarmId,
            AlarmScheduler.EXTRA_SCHEDULED_AT to session.canonicalBaseTriggerMs,
            AlarmScheduler.EXTRA_ALARM_FIRE_ID to session.fireId,
            AlarmService.EXTRA_ALARM_STATE to "FIRING",
            AlarmFireDismissContract.EXTRA_CANONICAL_SESSION_ID to session.sessionId,
            AlarmFireDismissContract.EXTRA_CANONICAL_VERSION to session.sessionVersion,
            AlarmFireDismissContract.EXTRA_CANONICAL_GENERATION to session.generation,
            AlarmFireDismissContract.EXTRA_CANONICAL_REVISION to session.revision,
            AlarmFireDismissContract.EXTRA_CANONICAL_OCCURRENCE_KEY to session.occurrenceKey,
            AlarmFireDismissContract.EXTRA_CANONICAL_OWNER_EPOCH to lease.ownerEpoch,
            AlarmFireDismissContract.EXTRA_CANONICAL_LEASE_WATERMARK to lease.observedSequenceWatermark,
            AlarmFireDismissContract.EXTRA_CANONICAL_LEASE_TOKEN to lease.bridgeInstanceToken
        )
    )

    private fun canonicalViewModel(
        savedStateHandle: SavedStateHandle,
        bridge: AlarmSessionRuntimeBridge
    ): AlarmFiringViewModel {
        val preferencesManager: PreferencesManager = mockk(relaxed = true)
        every { preferencesManager.settings } returns flowOf(AppSettings())
        coEvery { preferencesManager.getCurrentSettings() } returns AppSettings()
        every { preferencesManager.getCachedSettings() } returns AppSettings()

        return AlarmFiringViewModel(
            appContext = context,
            savedStateHandle = savedStateHandle,
            repository = repository,
            eventRepository = mockk<AlarmEventRepository>(relaxed = true),
            preferencesManager = preferencesManager,
            weatherRepository = mockk<WeatherRepository>(relaxed = true),
            digitalInkChallengeRecognizer = recognizer
        ).apply {
            every { bridge.parseConfigurationSnapshot(any()) } answers {
                runCatching { snapshotAdapter.fromJson(firstArg<String>())?.takeIf { it.alarmId > 0L } }.getOrNull()
            }
            testCanonicalBridgeResolutionOverride = { CanonicalBridgeResolution.Active(bridge) }
            testClockAndBootProvider = { Triple(1_850_000_005_000L, 6_000L, 10L) }
        }
    }

    private fun stroke() = InkStroke(
        points = listOf(InkPoint(1f, 1f, 0L), InkPoint(20f, 30f, 12L), InkPoint(40f, 10f, 24L))
    )

    private fun viewModelFor(challengeType: String, nfcTagId: String = ""): AlarmFiringViewModel {
        coEvery { repository.getById(any()) } returns Alarm(
            id = 5L,
            hour = 7,
            minute = 0,
            label = "Wake",
            isEnabled = true,
            challengeType = challengeType,
            nfcTagId = nfcTagId
        )
        return viewModel()
    }

    private fun viewModel(): AlarmFiringViewModel {
        val preferencesManager: PreferencesManager = mockk(relaxed = true)
        every { preferencesManager.settings } returns flowOf(AppSettings())
        coEvery { preferencesManager.getCurrentSettings() } returns AppSettings()
        every { preferencesManager.getCachedSettings() } returns AppSettings()

        return AlarmFiringViewModel(
            appContext = context,
            savedStateHandle = SavedStateHandle(mapOf(AlarmScheduler.EXTRA_ALARM_ID to 5L)),
            repository = repository,
            eventRepository = mockk<AlarmEventRepository>(relaxed = true),
            preferencesManager = preferencesManager,
            weatherRepository = mockk<WeatherRepository>(relaxed = true),
            digitalInkChallengeRecognizer = recognizer
        )
    }

    private val snapshotAdapter = Moshi.Builder().build().adapter(AlarmConfigurationSnapshot::class.java)

    private class FakeInkRecognizer : DigitalInkChallengeRecognizer {
        var result = DigitalInkRecognitionResult(candidates = emptyList())
        var calls = 0
        var onRecognize: (() -> Unit)? = null

        override suspend fun recognize(
            request: DigitalInkRecognitionRequest
        ): DigitalInkRecognitionResult {
            calls++
            onRecognize?.invoke()
            return result
        }
    }
}
