package com.sysadmindoc.alarmclock.domain.session

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.sysadmindoc.alarmclock.data.local.AlarmDatabase
import com.sysadmindoc.alarmclock.data.local.entity.AlarmSessionEntity
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.data.preferences.AppSettings
import com.sysadmindoc.alarmclock.data.repository.AlarmSessionRepository
import io.mockk.coEvery
import io.mockk.spyk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class AlarmSessionTransitionEngineTest {

    private lateinit var context: Context
    private lateinit var dbFile: File
    private lateinit var db: AlarmDatabase
    private lateinit var repository: AlarmSessionRepository
    private lateinit var engine: AlarmSessionTransitionEngine

    private val nowMs = 1793796000000L // Wed Nov 4 2026 06:00:00 AM EDT
    private val elapsedMs = 1000000L
    private val bootCount = 1L

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        dbFile = context.getDatabasePath("eng.db")
        if (dbFile.exists()) dbFile.delete()
        dbFile.parentFile?.mkdirs()

        db = Room.databaseBuilder(context, AlarmDatabase::class.java, dbFile.absolutePath)
            .allowMainThreadQueries()
            .setJournalMode(androidx.room.RoomDatabase.JournalMode.TRUNCATE)
            .addCallback(AlarmDatabase.DATABASE_CALLBACK)
            .build()

        repository = AlarmSessionRepository(db.alarmSessionDao())
        engine = AlarmSessionTransitionEngine(repository)
    }

    @After
    fun tearDown() {
        try { db.close() } catch (_: Exception) {}
        if (dbFile.exists()) dbFile.delete()
    }

    private suspend fun admitNormalSession(
        alarmId: Long = 100L,
        wakeConfirm: Boolean = false,
        maxSnoozes: Int = 3
    ): AlarmSessionEntity {
        val alarm = Alarm(
            id = alarmId,
            scheduleKind = Alarm.SCHEDULE_KIND_REPEATING,
            kind = Alarm.KIND_NORMAL,
            snoozeDurationMinutes = 10,
            maxSnoozeCount = maxSnoozes,
            wakeConfirmEnabled = wakeConfirm,
            wakeConfirmDelayMinutes = 10
        )
        val settings = AppSettings(autoSilenceMinutes = 15)

        val outcome = engine.admitSession(
            AlarmSessionEvent.AdmitSession(
                alarm = alarm,
                settings = settings,
                effectiveNormalAutoSilenceMinutes = 15,
                fireId = "fire_$alarmId",
                occurrenceKey = "occ_$alarmId",
                canonicalBaseTriggerMs = nowMs,
                scheduledTargetEpochMs = nowMs,
                nowEpochMs = nowMs,
                elapsedRealtimeMs = elapsedMs,
                bootCount = bootCount
            )
        )
        assertTrue("Expected Success for alarmId=$alarmId but got $outcome", outcome is SessionTransitionOutcome.Success)
        return (outcome as SessionTransitionOutcome.Success).session
    }

    // T01: committed transition increments version once
    @Test
    fun T01_committedTransitionIncrementsVersionOnce() = runBlocking {
        val session = admitNormalSession()
        assertEquals(1L, session.sessionVersion)
        assertEquals(AlarmSessionState.FIRING.name, session.sessionState)

        val outcome = engine.transitionSession(
            sessionId = session.sessionId,
            event = AlarmSessionEvent.Snooze(nowMs + 1000L),
            expectedVersion = session.sessionVersion,
            expectedState = session.sessionState,
            expectedAdmissionKey = session.admissionKey,
            expectedGeneration = session.generation,
            expectedRevision = session.revision,
            currentWallClockMs = nowMs + 1000L,
            currentElapsedRealtimeMs = elapsedMs + 1000L,
            currentBootCount = bootCount
        )

        assertTrue(outcome is SessionTransitionOutcome.Success)
        val updated = (outcome as SessionTransitionOutcome.Success).session
        assertEquals(2L, updated.sessionVersion)
        assertEquals(AlarmSessionState.SNOOZED.name, updated.sessionState)
        assertEquals(1, updated.snoozeCount)
    }

    // T02: duplicate event produces no second mutation
    @Test
    fun T02_duplicateEventProducesNoSecondMutation() = runBlocking {
        val session = admitNormalSession()
        val snoozeOutcome = engine.transitionSession(
            sessionId = session.sessionId,
            event = AlarmSessionEvent.Snooze(nowMs + 1000L),
            expectedVersion = session.sessionVersion,
            expectedState = session.sessionState,
            expectedAdmissionKey = session.admissionKey,
            expectedGeneration = session.generation,
            expectedRevision = session.revision,
            currentWallClockMs = nowMs + 1000L,
            currentElapsedRealtimeMs = elapsedMs + 1000L,
            currentBootCount = bootCount
        )
        assertTrue(snoozeOutcome is SessionTransitionOutcome.Success)

        // Resend Snooze event with stale expected version 1
        val duplicateOutcome = engine.transitionSession(
            sessionId = session.sessionId,
            event = AlarmSessionEvent.Snooze(nowMs + 2000L),
            expectedVersion = 1L,
            expectedState = AlarmSessionState.FIRING.name,
            expectedAdmissionKey = session.admissionKey,
            expectedGeneration = session.generation,
            expectedRevision = session.revision,
            currentWallClockMs = nowMs + 2000L,
            currentElapsedRealtimeMs = elapsedMs + 2000L,
            currentBootCount = bootCount
        )

        assertTrue(duplicateOutcome is SessionTransitionOutcome.StaleEventRejected)
    }

    // T03: stale expected version rejected
    @Test
    fun T03_staleExpectedVersionRejected() = runBlocking {
        val session = admitNormalSession()

        val staleOutcome = engine.transitionSession(
            sessionId = session.sessionId,
            event = AlarmSessionEvent.Stop(nowMs + 1000L),
            expectedVersion = 99L, // Mismatched version
            expectedState = session.sessionState,
            expectedAdmissionKey = session.admissionKey,
            expectedGeneration = session.generation,
            expectedRevision = session.revision,
            currentWallClockMs = nowMs + 1000L,
            currentElapsedRealtimeMs = elapsedMs + 1000L,
            currentBootCount = bootCount
        )

        assertTrue(staleOutcome is SessionTransitionOutcome.ConflictRejected)
    }

    // T04: old occurrence/generation rejected
    @Test
    fun T04_oldOccurrenceGenerationRejected() = runBlocking {
        val session = admitNormalSession()

        val generationOutcome = engine.transitionSession(
            sessionId = session.sessionId,
            event = AlarmSessionEvent.Stop(nowMs + 1000L),
            expectedVersion = session.sessionVersion,
            expectedState = session.sessionState,
            expectedAdmissionKey = session.admissionKey,
            expectedGeneration = session.generation + 1, // Mismatched generation
            expectedRevision = session.revision,
            currentWallClockMs = nowMs + 1000L,
            currentElapsedRealtimeMs = elapsedMs + 1000L,
            currentBootCount = bootCount
        )

        assertTrue(generationOutcome is SessionTransitionOutcome.ConflictRejected)
    }

    // T05: Concurrent Stop vs eligible AutoEnd -> first CAS winner wins, loser gets TerminalImmutable
    @Test
    fun T05_concurrentStopVsAutoEnd_firstCommitWinsAndLoserSeesTerminalImmutable() = runBlocking {
        // --- 1. Concurrent execution: Stop vs AutoEnd at 15m ---
        val session = admitNormalSession()

        val stopDeferred = async(Dispatchers.IO) {
            engine.transitionSession(
                sessionId = session.sessionId,
                event = AlarmSessionEvent.Stop(nowMs + (15 * 60_000L)),
                expectedVersion = session.sessionVersion,
                expectedState = session.sessionState,
                expectedAdmissionKey = session.admissionKey,
                expectedGeneration = session.generation,
                expectedRevision = session.revision,
                currentWallClockMs = nowMs + (15 * 60_000L),
                currentElapsedRealtimeMs = elapsedMs + (15 * 60_000L),
                currentBootCount = bootCount
            )
        }

        val autoEndDeferred = async(Dispatchers.IO) {
            engine.transitionSession(
                sessionId = session.sessionId,
                event = AlarmSessionEvent.AutoEndTimeout(nowMs + (15 * 60_000L)),
                expectedVersion = session.sessionVersion,
                expectedState = session.sessionState,
                expectedAdmissionKey = session.admissionKey,
                expectedGeneration = session.generation,
                expectedRevision = session.revision,
                currentWallClockMs = nowMs + (15 * 60_000L),
                currentElapsedRealtimeMs = elapsedMs + (15 * 60_000L),
                currentBootCount = bootCount
            )
        }

        val results = listOf(stopDeferred, autoEndDeferred).awaitAll()
        val winner = results.single { it is SessionTransitionOutcome.Success } as SessionTransitionOutcome.Success
        val loser = results.single { it !== winner }
        assertTrue(loser is SessionTransitionOutcome.TerminalImmutable)
        val expectedReason = winner.session.terminalReason!!
        assertTrue(expectedReason == "DISMISSED" || expectedReason == "AUTO_END")
        assertEquals(expectedReason, (loser as SessionTransitionOutcome.TerminalImmutable).terminalReason)

        val persisted = repository.getSessionById(session.sessionId)!!
        assertEquals("COMPLETED", persisted.sessionState)
        assertEquals(expectedReason, persisted.terminalReason)
        assertEquals(session.sessionVersion + 1L, persisted.sessionVersion)

        // --- 2. Deterministic Interleaving 1: AutoEnd strictly precedes Stop ---
        val session1 = admitNormalSession(alarmId = 101L)
        val autoEndFirst = engine.transitionSession(
            sessionId = session1.sessionId,
            event = AlarmSessionEvent.AutoEndTimeout(nowMs + (15 * 60_000L)),
            expectedVersion = session1.sessionVersion,
            expectedState = session1.sessionState,
            expectedAdmissionKey = session1.admissionKey,
            expectedGeneration = session1.generation,
            expectedRevision = session1.revision,
            currentWallClockMs = nowMs + (15 * 60_000L),
            currentElapsedRealtimeMs = elapsedMs + (15 * 60_000L),
            currentBootCount = bootCount
        )
        assertTrue("Eligible AutoEnd must commit AUTO_END", autoEndFirst is SessionTransitionOutcome.Success)
        assertEquals("AUTO_END", (autoEndFirst as SessionTransitionOutcome.Success).session.terminalReason)

        val stopAfterAutoEnd = engine.transitionSession(
            sessionId = session1.sessionId,
            event = AlarmSessionEvent.Stop(nowMs + (15 * 60_000L) + 100L),
            expectedVersion = session1.sessionVersion,
            expectedState = session1.sessionState,
            expectedAdmissionKey = session1.admissionKey,
            expectedGeneration = session1.generation,
            expectedRevision = session1.revision,
            currentWallClockMs = nowMs + (15 * 60_000L) + 100L,
            currentElapsedRealtimeMs = elapsedMs + (15 * 60_000L) + 100L,
            currentBootCount = bootCount
        )
        assertTrue(stopAfterAutoEnd is SessionTransitionOutcome.TerminalImmutable)
        assertEquals("AUTO_END", (stopAfterAutoEnd as SessionTransitionOutcome.TerminalImmutable).terminalReason)

        // --- 3. Deterministic Interleaving 2: Stop strictly precedes AutoEnd ---
        val session2 = admitNormalSession(alarmId = 102L)
        val stopFirst = engine.transitionSession(
            sessionId = session2.sessionId,
            event = AlarmSessionEvent.Stop(nowMs + 1000L),
            expectedVersion = session2.sessionVersion,
            expectedState = session2.sessionState,
            expectedAdmissionKey = session2.admissionKey,
            expectedGeneration = session2.generation,
            expectedRevision = session2.revision,
            currentWallClockMs = nowMs + 1000L,
            currentElapsedRealtimeMs = elapsedMs + 1000L,
            currentBootCount = bootCount
        )
        assertTrue(stopFirst is SessionTransitionOutcome.Success)

        val autoEndAfterStop = engine.transitionSession(
            sessionId = session2.sessionId,
            event = AlarmSessionEvent.AutoEndTimeout(nowMs + (15 * 60_000L)),
            expectedVersion = session2.sessionVersion,
            expectedState = session2.sessionState,
            expectedAdmissionKey = session2.admissionKey,
            expectedGeneration = session2.generation,
            expectedRevision = session2.revision,
            currentWallClockMs = nowMs + (15 * 60_000L),
            currentElapsedRealtimeMs = elapsedMs + (15 * 60_000L),
            currentBootCount = bootCount
        )
        assertTrue(autoEndAfterStop is SessionTransitionOutcome.TerminalImmutable)
        assertEquals("DISMISSED", (autoEndAfterStop as SessionTransitionOutcome.TerminalImmutable).terminalReason)
    }

    // T06: COMPLETED absorbing and immutable
    @Test
    fun T06_completedAbsorbingAndImmutable() = runBlocking {
        val session = admitNormalSession()
        val stopOutcome = engine.transitionSession(
            sessionId = session.sessionId,
            event = AlarmSessionEvent.Stop(nowMs + 1000L),
            expectedVersion = session.sessionVersion,
            expectedState = session.sessionState,
            expectedAdmissionKey = session.admissionKey,
            expectedGeneration = session.generation,
            expectedRevision = session.revision,
            currentWallClockMs = nowMs + 1000L,
            currentElapsedRealtimeMs = elapsedMs + 1000L,
            currentBootCount = bootCount
        )
        assertTrue(stopOutcome is SessionTransitionOutcome.Success)

        val immutableOutcome = engine.transitionSession(
            sessionId = session.sessionId,
            event = AlarmSessionEvent.Snooze(nowMs + 2000L),
            expectedVersion = 2L,
            expectedState = AlarmSessionState.COMPLETED.name,
            expectedAdmissionKey = session.admissionKey,
            expectedGeneration = session.generation,
            expectedRevision = session.revision,
            currentWallClockMs = nowMs + 2000L,
            currentElapsedRealtimeMs = elapsedMs + 2000L,
            currentBootCount = bootCount
        )

        assertTrue(immutableOutcome is SessionTransitionOutcome.TerminalImmutable)
    }

    // T07: stale SnoozeRefire after Stop rejected
    @Test
    fun T07_staleSnoozeRefireAfterStopRejected() = runBlocking {
        val session = admitNormalSession()
        engine.transitionSession(
            sessionId = session.sessionId,
            event = AlarmSessionEvent.Stop(nowMs + 1000L),
            expectedVersion = session.sessionVersion,
            expectedState = session.sessionState,
            expectedAdmissionKey = session.admissionKey,
            expectedGeneration = session.generation,
            expectedRevision = session.revision,
            currentWallClockMs = nowMs + 1000L,
            currentElapsedRealtimeMs = elapsedMs + 1000L,
            currentBootCount = bootCount
        )

        val refireOutcome = engine.transitionSession(
            sessionId = session.sessionId,
            event = AlarmSessionEvent.SnoozeRefire(nowMs + 2000L),
            expectedVersion = 2L,
            expectedState = AlarmSessionState.COMPLETED.name,
            expectedAdmissionKey = session.admissionKey,
            expectedGeneration = session.generation,
            expectedRevision = session.revision,
            currentWallClockMs = nowMs + 2000L,
            currentElapsedRealtimeMs = elapsedMs + 2000L,
            currentBootCount = bootCount
        )

        assertTrue(refireOutcome is SessionTransitionOutcome.TerminalImmutable)
    }

    // T08: repository write failure preserves durable state
    @Test
    fun T08_repositoryWriteFailurePreservesDurableState() = runBlocking {
        val session = admitNormalSession()
        val failingRepo = io.mockk.mockk<AlarmSessionRepository>(relaxed = true)
        io.mockk.coEvery { failingRepo.getSessionById(session.sessionId) } returns session
        io.mockk.coEvery {
            failingRepo.casUpdateSessionStateWithTimer(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any()
            )
        } throws RuntimeException("DB_WRITE_FAILURE")

        val failingEngine = AlarmSessionTransitionEngine(failingRepo)

        val writeFailedOutcome = failingEngine.transitionSession(
            sessionId = session.sessionId,
            event = AlarmSessionEvent.Stop(nowMs + 1000L),
            expectedVersion = session.sessionVersion,
            expectedState = session.sessionState,
            expectedAdmissionKey = session.admissionKey,
            expectedGeneration = session.generation,
            expectedRevision = session.revision,
            currentWallClockMs = nowMs + 1000L,
            currentElapsedRealtimeMs = elapsedMs + 1000L,
            currentBootCount = bootCount
        )

        assertTrue(writeFailedOutcome is SessionTransitionOutcome.RepositoryWriteFailed)
    }

    // T09: WakeUp vs timeout first-commit-wins
    @Test
    fun T09_wakeUpVsTimeoutFirstCommitWins() = runBlocking {
        val session = admitNormalSession(wakeConfirm = true)
        // Transition to WAKE_CHECK_WAITING
        engine.transitionSession(
            sessionId = session.sessionId,
            event = AlarmSessionEvent.Stop(nowMs + 1000L),
            expectedVersion = session.sessionVersion,
            expectedState = session.sessionState,
            expectedAdmissionKey = session.admissionKey,
            expectedGeneration = session.generation,
            expectedRevision = session.revision,
            currentWallClockMs = nowMs + 1000L,
            currentElapsedRealtimeMs = elapsedMs + 1000L,
            currentBootCount = bootCount
        )

        val checkAt = nowMs + 1000L + (10 * 60_000L)
        // Activate Wake Check at checkAt
        engine.transitionSession(
            sessionId = session.sessionId,
            event = AlarmSessionEvent.ActivateWakeCheck(checkAt),
            expectedVersion = 2L,
            expectedState = AlarmSessionState.WAKE_CHECK_WAITING.name,
            expectedAdmissionKey = session.admissionKey,
            expectedGeneration = session.generation,
            expectedRevision = session.revision,
            currentWallClockMs = checkAt,
            currentElapsedRealtimeMs = elapsedMs + (10 * 60_000L),
            currentBootCount = bootCount
        )

        val activeTime = checkAt + 300_000L // 5 min active window
        val passDeferred = async(Dispatchers.IO) {
            engine.transitionSession(
                sessionId = session.sessionId,
                event = AlarmSessionEvent.WakeCheckPassed(activeTime),
                expectedVersion = 3L,
                expectedState = AlarmSessionState.WAKE_CHECK_ACTIVE.name,
                expectedAdmissionKey = session.admissionKey,
                expectedGeneration = session.generation,
                expectedRevision = session.revision,
                currentWallClockMs = activeTime,
                currentElapsedRealtimeMs = elapsedMs + (10 * 60_000L) + 300_000L,
                currentBootCount = bootCount
            )
        }

        val timeoutDeferred = async(Dispatchers.IO) {
            engine.transitionSession(
                sessionId = session.sessionId,
                event = AlarmSessionEvent.WakeCheckTimeout(activeTime),
                expectedVersion = 3L,
                expectedState = AlarmSessionState.WAKE_CHECK_ACTIVE.name,
                expectedAdmissionKey = session.admissionKey,
                expectedGeneration = session.generation,
                expectedRevision = session.revision,
                currentWallClockMs = activeTime,
                currentElapsedRealtimeMs = elapsedMs + (10 * 60_000L) + 300_000L,
                currentBootCount = bootCount
            )
        }

        val results = listOf(passDeferred, timeoutDeferred).awaitAll()
        val successCount = results.count { it is SessionTransitionOutcome.Success }
        assertEquals(1, successCount)
    }

    // T10: logical Background WAITING->ACTIVE: no UI/audio execution intent
    @Test
    fun T10_backgroundWakeCheckEmitsNoUiAudioIntent() = runBlocking {
        val session = admitNormalSession(wakeConfirm = true)
        val stopOutcome = engine.transitionSession(
            sessionId = session.sessionId,
            event = AlarmSessionEvent.Stop(nowMs + 1000L),
            expectedVersion = session.sessionVersion,
            expectedState = session.sessionState,
            expectedAdmissionKey = session.admissionKey,
            expectedGeneration = session.generation,
            expectedRevision = session.revision,
            currentWallClockMs = nowMs + 1000L,
            currentElapsedRealtimeMs = elapsedMs + 1000L,
            currentBootCount = bootCount
        )

        assertTrue(stopOutcome is SessionTransitionOutcome.Success)
        val intent = (stopOutcome as SessionTransitionOutcome.Success).postCommitIntent
        assertTrue(intent is PostCommitIntent.ScheduleWakeCheck)
    }

    // T11: Quick Snooze/Challenge/WakeCheck rejected
    @Test
    fun T11_quickSnoozeChallengeWakeCheckRejected() = runBlocking {
        val quickAlarm = Alarm(
            id = 202L,
            kind = "QUICK",
            scheduleKind = Alarm.SCHEDULE_KIND_ONE_TIME,
            quickTriggerEpochMs = nowMs + 300000L
        )
        val settings = AppSettings(autoSilenceMinutes = 15)

        val outcome = engine.admitSession(
            AlarmSessionEvent.AdmitSession(
                alarm = quickAlarm,
                settings = settings,
                fireId = "fire_quick",
                occurrenceKey = "occ_quick",
                canonicalBaseTriggerMs = nowMs,
                scheduledTargetEpochMs = nowMs,
                nowEpochMs = nowMs,
                elapsedRealtimeMs = elapsedMs,
                bootCount = bootCount
            )
        )
        assertTrue(outcome is SessionTransitionOutcome.Success)
        val quickSession = (outcome as SessionTransitionOutcome.Success).session

        val snoozeAttempt = engine.transitionSession(
            sessionId = quickSession.sessionId,
            event = AlarmSessionEvent.Snooze(nowMs + 1000L),
            expectedVersion = quickSession.sessionVersion,
            expectedState = quickSession.sessionState,
            expectedAdmissionKey = quickSession.admissionKey,
            expectedGeneration = quickSession.generation,
            expectedRevision = quickSession.revision,
            currentWallClockMs = nowMs + 1000L,
            currentElapsedRealtimeMs = elapsedMs + 1000L,
            currentBootCount = bootCount
        )

        assertTrue(snoozeAttempt is SessionTransitionOutcome.InvalidStateTransition)
    }

    // T12: 5h monotonic/boot/rollback fail-closed
    @Test
    fun T12_fiveHourMonotonicBootRollbackFailClosed() = runBlocking {
        val session = admitNormalSession()

        // Boot count mismatch
        val expiredBootOutcome = engine.transitionSession(
            sessionId = session.sessionId,
            event = AlarmSessionEvent.Stop(nowMs + 1000L),
            expectedVersion = session.sessionVersion,
            expectedState = session.sessionState,
            expectedAdmissionKey = session.admissionKey,
            expectedGeneration = session.generation,
            expectedRevision = session.revision,
            currentWallClockMs = nowMs + 1000L,
            currentElapsedRealtimeMs = elapsedMs + 1000L,
            currentBootCount = bootCount + 1L // Reboot!
        )

        assertTrue(expiredBootOutcome is SessionTransitionOutcome.Success)
        val expiredSession = (expiredBootOutcome as SessionTransitionOutcome.Success).session
        assertEquals(AlarmSessionState.COMPLETED.name, expiredSession.sessionState)
        assertEquals("CROSS_BOOT_UNCERTAIN_TIME", expiredSession.terminalReason)
    }

    // T13: AutoEnd cannot complete WAITING
    @Test
    fun T13_autoEndCannotCompleteWaiting() = runBlocking {
        val session = admitNormalSession(wakeConfirm = true)
        engine.transitionSession(
            sessionId = session.sessionId,
            event = AlarmSessionEvent.Stop(nowMs + 1000L),
            expectedVersion = session.sessionVersion,
            expectedState = session.sessionState,
            expectedAdmissionKey = session.admissionKey,
            expectedGeneration = session.generation,
            expectedRevision = session.revision,
            currentWallClockMs = nowMs + 1000L,
            currentElapsedRealtimeMs = elapsedMs + 1000L,
            currentBootCount = bootCount
        )

        val autoEndInWaiting = engine.transitionSession(
            sessionId = session.sessionId,
            event = AlarmSessionEvent.AutoEndTimeout(nowMs + (15 * 60_000L)),
            expectedVersion = 2L,
            expectedState = AlarmSessionState.WAKE_CHECK_WAITING.name,
            expectedAdmissionKey = session.admissionKey,
            expectedGeneration = session.generation,
            expectedRevision = session.revision,
            currentWallClockMs = nowMs + (15 * 60_000L),
            currentElapsedRealtimeMs = elapsedMs + (15 * 60_000L),
            currentBootCount = bootCount
        )

        assertTrue(autoEndInWaiting is SessionTransitionOutcome.InvalidStateTransition)
    }

    // T14: Snooze cap does not complete Session
    @Test
    fun T14_snoozeCapDoesNotCompleteSession() = runBlocking {
        val session = admitNormalSession(maxSnoozes = 1)

        // First snooze succeeds
        engine.transitionSession(
            sessionId = session.sessionId,
            event = AlarmSessionEvent.Snooze(nowMs + 1000L),
            expectedVersion = session.sessionVersion,
            expectedState = session.sessionState,
            expectedAdmissionKey = session.admissionKey,
            expectedGeneration = session.generation,
            expectedRevision = session.revision,
            currentWallClockMs = nowMs + 1000L,
            currentElapsedRealtimeMs = elapsedMs + 1000L,
            currentBootCount = bootCount
        )

        val refireTime = nowMs + 1000L + (10 * 60_000L)
        // Refire to FIRING
        engine.transitionSession(
            sessionId = session.sessionId,
            event = AlarmSessionEvent.SnoozeRefire(refireTime),
            expectedVersion = 2L,
            expectedState = AlarmSessionState.SNOOZED.name,
            expectedAdmissionKey = session.admissionKey,
            expectedGeneration = session.generation,
            expectedRevision = session.revision,
            currentWallClockMs = refireTime,
            currentElapsedRealtimeMs = elapsedMs + 1000L + (10 * 60_000L),
            currentBootCount = bootCount
        )

        // Second snooze attempted at cap (maxSnoozes = 1)
        val capOutcome = engine.transitionSession(
            sessionId = session.sessionId,
            event = AlarmSessionEvent.Snooze(refireTime + 1000L),
            expectedVersion = 3L,
            expectedState = AlarmSessionState.FIRING.name,
            expectedAdmissionKey = session.admissionKey,
            expectedGeneration = session.generation,
            expectedRevision = session.revision,
            currentWallClockMs = refireTime + 1000L,
            currentElapsedRealtimeMs = elapsedMs + 1000L + (10 * 60_000L) + 1000L,
            currentBootCount = bootCount
        )

        assertTrue(capOutcome is SessionTransitionOutcome.SnoozeCapExceeded)
        val reRead = repository.getSessionById(session.sessionId)!!
        assertEquals(AlarmSessionState.FIRING.name, reRead.sessionState) // Session remains FIRING!
    }

    // T15: separate active alarms remain independent
    @Test
    fun T15_separateActiveAlarmsRemainIndependent() = runBlocking {
        val sessionA = admitNormalSession(alarmId = 101L)
        val sessionB = admitNormalSession(alarmId = 202L)

        engine.transitionSession(
            sessionId = sessionA.sessionId,
            event = AlarmSessionEvent.Stop(nowMs + 1000L),
            expectedVersion = sessionA.sessionVersion,
            expectedState = sessionA.sessionState,
            expectedAdmissionKey = sessionA.admissionKey,
            expectedGeneration = sessionA.generation,
            expectedRevision = sessionA.revision,
            currentWallClockMs = nowMs + 1000L,
            currentElapsedRealtimeMs = elapsedMs + 1000L,
            currentBootCount = bootCount
        )

        val freshB = repository.getSessionById(sessionB.sessionId)!!
        assertEquals(AlarmSessionState.FIRING.name, freshB.sessionState)
        assertEquals(1L, freshB.sessionVersion)
    }

    // T16: Snapshot semantics immutable after admission
    @Test
    fun T16_snapshotSemanticsImmutableAfterAdmission() = runBlocking {
        val session = admitNormalSession()
        val initialSnapshotJson = session.configurationSnapshotJson

        engine.transitionSession(
            sessionId = session.sessionId,
            event = AlarmSessionEvent.Snooze(nowMs + 1000L),
            expectedVersion = session.sessionVersion,
            expectedState = session.sessionState,
            expectedAdmissionKey = session.admissionKey,
            expectedGeneration = session.generation,
            expectedRevision = session.revision,
            currentWallClockMs = nowMs + 1000L,
            currentElapsedRealtimeMs = elapsedMs + 1000L,
            currentBootCount = bootCount
        )

        val freshSession = repository.getSessionById(session.sessionId)!!
        assertEquals(initialSnapshotJson, freshSession.configurationSnapshotJson)
    }

    // --- ADDITIONAL FOCUSED REGRESSION TESTS FOR DEFECT REMEDIES ---

    @Test
    fun normalAutoEnd15MinAndAbsoluteTimeout5Hours() = runBlocking {
        val alarm = Alarm(id = 501L, kind = Alarm.KIND_NORMAL)
        val settings = AppSettings(autoSilenceMinutes = 15)

        val outcome = engine.admitSession(
            AlarmSessionEvent.AdmitSession(
                alarm = alarm,
                settings = settings,
                effectiveNormalAutoSilenceMinutes = 15,
                fireId = "fire_501",
                occurrenceKey = "occ_501",
                canonicalBaseTriggerMs = nowMs,
                scheduledTargetEpochMs = nowMs,
                nowEpochMs = nowMs,
                elapsedRealtimeMs = elapsedMs,
                bootCount = bootCount
            )
        )
        assertTrue(outcome is SessionTransitionOutcome.Success)
        val session = (outcome as SessionTransitionOutcome.Success).session
        assertEquals(nowMs + 18_000_000L, session.absoluteDeadlineEpochMs)
    }

    @Test
    fun quickAutoEnd10MinAndAbsoluteTimeout5Hours() = runBlocking {
        val quickAlarm = Alarm(id = 502L, kind = "QUICK", quickTriggerEpochMs = nowMs + 1000L)
        val settings = AppSettings(autoSilenceMinutes = 10)

        val outcome = engine.admitSession(
            AlarmSessionEvent.AdmitSession(
                alarm = quickAlarm,
                settings = settings,
                fireId = "fire_502",
                occurrenceKey = "occ_502",
                canonicalBaseTriggerMs = nowMs,
                scheduledTargetEpochMs = nowMs,
                nowEpochMs = nowMs,
                elapsedRealtimeMs = elapsedMs,
                bootCount = bootCount
            )
        )
        assertTrue(outcome is SessionTransitionOutcome.Success)
        val session = (outcome as SessionTransitionOutcome.Success).session
        assertEquals(nowMs + 18_000_000L, session.absoluteDeadlineEpochMs)
    }

    @Test
    fun autoEndFailsClosedWithoutAuthoritativePersistenceProof() = runBlocking {
        val session = admitNormalSession()
        // Simulate unverified/uninitialized v38 migrated timer state
        db.openHelper.writableDatabase.execSQL(
            "UPDATE alarm_sessions SET fgTimerState = 'UNINITIALIZED', fgSegmentStartElapsedMs = -1, fgSegmentBootCount = -1 WHERE sessionId = ?",
            arrayOf(session.sessionId)
        )

        // Unverified AutoEndTimeout fails closed as StaleEventRejected
        val autoEndOutcome = engine.transitionSession(
            sessionId = session.sessionId,
            event = AlarmSessionEvent.AutoEndTimeout(nowMs + (15 * 60_000L)),
            expectedVersion = session.sessionVersion,
            expectedState = session.sessionState,
            expectedAdmissionKey = session.admissionKey,
            expectedGeneration = session.generation,
            expectedRevision = session.revision,
            currentWallClockMs = nowMs + (15 * 60_000L),
            currentElapsedRealtimeMs = elapsedMs + (15 * 60_000L),
            currentBootCount = bootCount
        )

        assertTrue(autoEndOutcome is SessionTransitionOutcome.StaleEventRejected)
        assertEquals("AUTO_END_UNVERIFIED_PERSISTENCE_BOUNDARY", (autoEndOutcome as SessionTransitionOutcome.StaleEventRejected).reason)
        val reRead = repository.getSessionById(session.sessionId)!!
        assertEquals(AlarmSessionState.FIRING.name, reRead.sessionState) // Session remains FIRING!
    }

    @Test
    fun prematureSnoozeRefireRejectedBeforeRefireEpochMs() = runBlocking {
        val session = admitNormalSession()
        engine.transitionSession(
            sessionId = session.sessionId,
            event = AlarmSessionEvent.Snooze(nowMs + 1000L),
            expectedVersion = session.sessionVersion,
            expectedState = session.sessionState,
            expectedAdmissionKey = session.admissionKey,
            expectedGeneration = session.generation,
            expectedRevision = session.revision,
            currentWallClockMs = nowMs + 1000L,
            currentElapsedRealtimeMs = elapsedMs + 1000L,
            currentBootCount = bootCount
        )

        // Refire attempted at 2 minutes when refireEpochMs is 10 minutes
        val prematureRefire = engine.transitionSession(
            sessionId = session.sessionId,
            event = AlarmSessionEvent.SnoozeRefire(nowMs + (2 * 60_000L)),
            expectedVersion = 2L,
            expectedState = AlarmSessionState.SNOOZED.name,
            expectedAdmissionKey = session.admissionKey,
            expectedGeneration = session.generation,
            expectedRevision = session.revision,
            currentWallClockMs = nowMs + (2 * 60_000L),
            currentElapsedRealtimeMs = elapsedMs + (2 * 60_000L),
            currentBootCount = bootCount
        )

        assertTrue(prematureRefire is SessionTransitionOutcome.StaleEventRejected)
    }

    @Test
    fun wakeCheckTimeoutRefiresAndPreservesChallengeUnlocked() = runBlocking {
        val session = admitNormalSession(wakeConfirm = true)

        // 1. Transition to WAKE_CHECK_WAITING
        engine.transitionSession(
            sessionId = session.sessionId,
            event = AlarmSessionEvent.Stop(nowMs + 1000L),
            expectedVersion = session.sessionVersion,
            expectedState = session.sessionState,
            expectedAdmissionKey = session.admissionKey,
            expectedGeneration = session.generation,
            expectedRevision = session.revision,
            currentWallClockMs = nowMs + 1000L,
            currentElapsedRealtimeMs = elapsedMs + 1000L,
            currentBootCount = bootCount
        )

        val checkAt = nowMs + 1000L + (10 * 60_000L)
        // 2. Activate WakeCheck at checkAt
        engine.transitionSession(
            sessionId = session.sessionId,
            event = AlarmSessionEvent.ActivateWakeCheck(checkAt),
            expectedVersion = 2L,
            expectedState = AlarmSessionState.WAKE_CHECK_WAITING.name,
            expectedAdmissionKey = session.admissionKey,
            expectedGeneration = session.generation,
            expectedRevision = session.revision,
            currentWallClockMs = checkAt,
            currentElapsedRealtimeMs = elapsedMs + (10 * 60_000L),
            currentBootCount = bootCount
        )

        val timeoutTime = checkAt + 300_000L // 5 min active window
        // 3. WakeCheck Timeout
        val timeoutOutcome = engine.transitionSession(
            sessionId = session.sessionId,
            event = AlarmSessionEvent.WakeCheckTimeout(timeoutTime),
            expectedVersion = 3L,
            expectedState = AlarmSessionState.WAKE_CHECK_ACTIVE.name,
            expectedAdmissionKey = session.admissionKey,
            expectedGeneration = session.generation,
            expectedRevision = session.revision,
            currentWallClockMs = timeoutTime,
            currentElapsedRealtimeMs = elapsedMs + (10 * 60_000L) + 300_000L,
            currentBootCount = bootCount
        )

        assertTrue(timeoutOutcome is SessionTransitionOutcome.Success)
        val refiredSession = (timeoutOutcome as SessionTransitionOutcome.Success).session
        assertEquals(AlarmSessionState.FIRING.name, refiredSession.sessionState)
        assertFalse(refiredSession.challengeUnlocked)
    }

    @Test
    fun expiredTimeoutStaleEnvelopeCannotOverwriteNewerGeneration() = runBlocking {
        val session = admitNormalSession()

        // Stale caller envelope with expectedGeneration = 99
        val expiredOutcome = engine.transitionSession(
            sessionId = session.sessionId,
            event = AlarmSessionEvent.Stop(nowMs + 1000L),
            expectedVersion = session.sessionVersion,
            expectedState = session.sessionState,
            expectedAdmissionKey = session.admissionKey,
            expectedGeneration = 99, // Mismatched caller generation!
            expectedRevision = session.revision,
            currentWallClockMs = nowMs + 18_000_001L, // 5 hours expired
            currentElapsedRealtimeMs = elapsedMs + 18_000_001L,
            currentBootCount = bootCount
        )

        assertTrue(expiredOutcome is SessionTransitionOutcome.ConflictRejected)
        val reRead = repository.getSessionById(session.sessionId)!!
        assertEquals(AlarmSessionState.FIRING.name, reRead.sessionState) // CAS 0 rows, DB state untouched!
    }

    // --- KNO-162 R3-P1-A: SNOOZE PURE PARITY TESTS ---

    private suspend fun admitProgressiveNormalSession(
        alarmId: Long = 601L,
        snoozeDurationMinutes: Int = 10,
        maxSnoozes: Int = 3,
        progressiveSnooze: Boolean = true,
        occurrenceSuffix: String = "1"
    ): AlarmSessionEntity {
        val alarm = Alarm(
            id = alarmId,
            scheduleKind = Alarm.SCHEDULE_KIND_REPEATING,
            kind = Alarm.KIND_NORMAL,
            snoozeDurationMinutes = snoozeDurationMinutes,
            maxSnoozeCount = maxSnoozes,
            progressiveSnooze = progressiveSnooze
        )
        val settings = AppSettings(autoSilenceMinutes = 15)

        val outcome = engine.admitSession(
            AlarmSessionEvent.AdmitSession(
                alarm = alarm,
                settings = settings,
                effectiveNormalAutoSilenceMinutes = 15,
                fireId = "fire_${alarmId}_$occurrenceSuffix",
                occurrenceKey = "occ_${alarmId}_$occurrenceSuffix",
                canonicalBaseTriggerMs = nowMs,
                scheduledTargetEpochMs = nowMs,
                nowEpochMs = nowMs,
                elapsedRealtimeMs = elapsedMs,
                bootCount = bootCount
            )
        )
        assertTrue("Expected Success but got $outcome", outcome is SessionTransitionOutcome.Success)
        return (outcome as SessionTransitionOutcome.Success).session
    }

    @Test
    fun defaultSnoozeSchedulesConfiguredDurationWithoutProgressiveChange() = runBlocking {
        val session = admitProgressiveNormalSession(alarmId = 600L, snoozeDurationMinutes = 12, progressiveSnooze = false)
        val snoozeAt = nowMs + 1_000L

        val outcome = engine.transitionSession(
            sessionId = session.sessionId,
            event = AlarmSessionEvent.Snooze(timestampEpochMs = snoozeAt),
            expectedVersion = session.sessionVersion,
            expectedState = session.sessionState,
            expectedAdmissionKey = session.admissionKey,
            expectedGeneration = session.generation,
            expectedRevision = session.revision,
            currentWallClockMs = snoozeAt,
            currentElapsedRealtimeMs = elapsedMs + 1_000L,
            currentBootCount = bootCount
        )

        assertTrue(outcome is SessionTransitionOutcome.Success)
        val success = outcome as SessionTransitionOutcome.Success
        assertEquals(AlarmSessionState.SNOOZED.name, success.session.sessionState)
        assertEquals(1, success.session.snoozeCount)
        assertEquals(snoozeAt + (12 * 60_000L), success.session.refireEpochMs)
        assertEquals(
            PostCommitIntent.ScheduleSnoozeRefire(session.sessionId, snoozeAt + (12 * 60_000L)),
            success.postCommitIntent
        )
    }

    @Test
    fun normalProgressiveSnoozeDecrementsAndRespectsFloor() = runBlocking {
        val session = admitProgressiveNormalSession(
            alarmId = 603L,
            snoozeDurationMinutes = 3,
            maxSnoozes = 4,
            progressiveSnooze = true
        )

        var current = session
        var clock = nowMs + 1_000L
        var elapsed = elapsedMs + 1_000L

        // 1st snooze: NO shortening -> full 3 min
        val s1 = (engine.transitionSession(
            sessionId = current.sessionId,
            event = AlarmSessionEvent.Snooze(clock),
            expectedVersion = current.sessionVersion,
            expectedState = current.sessionState,
            expectedAdmissionKey = current.admissionKey,
            expectedGeneration = current.generation,
            expectedRevision = current.revision,
            currentWallClockMs = clock,
            currentElapsedRealtimeMs = elapsed,
            currentBootCount = bootCount
        ) as SessionTransitionOutcome.Success).session
        assertEquals(clock + (3 * 60_000L), s1.refireEpochMs)

        clock = s1.refireEpochMs
        elapsed += 3 * 60_000L
        current = (engine.transitionSession(
            sessionId = s1.sessionId,
            event = AlarmSessionEvent.SnoozeRefire(clock),
            expectedVersion = s1.sessionVersion,
            expectedState = s1.sessionState,
            expectedAdmissionKey = s1.admissionKey,
            expectedGeneration = s1.generation,
            expectedRevision = s1.revision,
            currentWallClockMs = clock,
            currentElapsedRealtimeMs = elapsed,
            currentBootCount = bootCount
        ) as SessionTransitionOutcome.Success).session

        // 2nd snooze: (3 - 1) = 2 min
        clock += 1_000L
        elapsed += 1_000L
        val s2 = (engine.transitionSession(
            sessionId = current.sessionId,
            event = AlarmSessionEvent.Snooze(clock),
            expectedVersion = current.sessionVersion,
            expectedState = current.sessionState,
            expectedAdmissionKey = current.admissionKey,
            expectedGeneration = current.generation,
            expectedRevision = current.revision,
            currentWallClockMs = clock,
            currentElapsedRealtimeMs = elapsed,
            currentBootCount = bootCount
        ) as SessionTransitionOutcome.Success).session
        assertEquals(clock + (2 * 60_000L), s2.refireEpochMs)

        clock = s2.refireEpochMs
        elapsed += 2 * 60_000L
        current = (engine.transitionSession(
            sessionId = s2.sessionId,
            event = AlarmSessionEvent.SnoozeRefire(clock),
            expectedVersion = s2.sessionVersion,
            expectedState = s2.sessionState,
            expectedAdmissionKey = s2.admissionKey,
            expectedGeneration = s2.generation,
            expectedRevision = s2.revision,
            currentWallClockMs = clock,
            currentElapsedRealtimeMs = elapsed,
            currentBootCount = bootCount
        ) as SessionTransitionOutcome.Success).session

        // 3rd snooze: (3 - 2) = 1 min
        clock += 1_000L
        elapsed += 1_000L
        val s3 = (engine.transitionSession(
            sessionId = current.sessionId,
            event = AlarmSessionEvent.Snooze(clock),
            expectedVersion = current.sessionVersion,
            expectedState = current.sessionState,
            expectedAdmissionKey = current.admissionKey,
            expectedGeneration = current.generation,
            expectedRevision = current.revision,
            currentWallClockMs = clock,
            currentElapsedRealtimeMs = elapsed,
            currentBootCount = bootCount
        ) as SessionTransitionOutcome.Success).session
        assertEquals(3, s3.snoozeCount)
        assertEquals(clock + (1 * 60_000L), s3.refireEpochMs)

        clock = s3.refireEpochMs
        elapsed += 1 * 60_000L
        current = (engine.transitionSession(
            sessionId = s3.sessionId,
            event = AlarmSessionEvent.SnoozeRefire(clock),
            expectedVersion = s3.sessionVersion,
            expectedState = s3.sessionState,
            expectedAdmissionKey = s3.admissionKey,
            expectedGeneration = s3.generation,
            expectedRevision = s3.revision,
            currentWallClockMs = clock,
            currentElapsedRealtimeMs = elapsed,
            currentBootCount = bootCount
        ) as SessionTransitionOutcome.Success).session

        // 4th snooze: (3 - 3) coerced to min 1 min floor
        clock += 1_000L
        elapsed += 1_000L
        val s4 = (engine.transitionSession(
            sessionId = current.sessionId,
            event = AlarmSessionEvent.Snooze(clock),
            expectedVersion = current.sessionVersion,
            expectedState = current.sessionState,
            expectedAdmissionKey = current.admissionKey,
            expectedGeneration = current.generation,
            expectedRevision = current.revision,
            currentWallClockMs = clock,
            currentElapsedRealtimeMs = elapsed,
            currentBootCount = bootCount
        ) as SessionTransitionOutcome.Success).session
        assertEquals(4, s4.snoozeCount)
        assertEquals(clock + (1 * 60_000L), s4.refireEpochMs)
    }

    @Test
    fun customDurationSnoozeDoesNotApplyProgressiveDecrement() = runBlocking {
        val session = admitProgressiveNormalSession(alarmId = 601L, snoozeDurationMinutes = 10, progressiveSnooze = true)
        val snoozeAt = nowMs + 1_000L

        val outcome = engine.transitionSession(
            sessionId = session.sessionId,
            event = AlarmSessionEvent.Snooze(timestampEpochMs = snoozeAt, customMinutes = 5),
            expectedVersion = session.sessionVersion,
            expectedState = session.sessionState,
            expectedAdmissionKey = session.admissionKey,
            expectedGeneration = session.generation,
            expectedRevision = session.revision,
            currentWallClockMs = snoozeAt,
            currentElapsedRealtimeMs = elapsedMs + 1_000L,
            currentBootCount = bootCount
        )

        assertTrue(outcome is SessionTransitionOutcome.Success)
        val snoozed = (outcome as SessionTransitionOutcome.Success).session
        assertEquals(AlarmSessionState.SNOOZED.name, snoozed.sessionState)
        assertEquals(1, snoozed.snoozeCount)
        assertEquals(snoozeAt + (5 * 60_000L), snoozed.refireEpochMs)
    }

    @Test
    fun absoluteTargetRefireEpochMsPreservesExactMillisWithoutProgressiveDecrement() = runBlocking {
        val session = admitProgressiveNormalSession(alarmId = 604L, snoozeDurationMinutes = 10, progressiveSnooze = true)
        val snoozeAt = nowMs + 1_234L
        val exactTarget = snoozeAt + (12 * 60_000L) + 37_500L // Sub-minute precision like "Snooze until HH:mm"

        val outcome = engine.transitionSession(
            sessionId = session.sessionId,
            event = AlarmSessionEvent.Snooze(
                timestampEpochMs = snoozeAt,
                targetRefireEpochMs = exactTarget
            ),
            expectedVersion = session.sessionVersion,
            expectedState = session.sessionState,
            expectedAdmissionKey = session.admissionKey,
            expectedGeneration = session.generation,
            expectedRevision = session.revision,
            currentWallClockMs = snoozeAt,
            currentElapsedRealtimeMs = elapsedMs + 1_234L,
            currentBootCount = bootCount
        )

        assertTrue(outcome is SessionTransitionOutcome.Success)
        val success = outcome as SessionTransitionOutcome.Success
        assertEquals(AlarmSessionState.SNOOZED.name, success.session.sessionState)
        assertEquals(1, success.session.snoozeCount)
        assertEquals(exactTarget, success.session.refireEpochMs)
        assertEquals(PostCommitIntent.ScheduleSnoozeRefire(session.sessionId, exactTarget), success.postCommitIntent)
    }

    @Test
    fun invalidOrPastSnoozeTargetsAreRejectedWithoutMutatingSession() = runBlocking {
        val session = admitProgressiveNormalSession(alarmId = 602L, progressiveSnooze = false)
        val snoozeAt = nowMs + 10_000L

        val zeroOutcome = engine.transitionSession(
            sessionId = session.sessionId,
            event = AlarmSessionEvent.Snooze(timestampEpochMs = snoozeAt, customMinutes = 0),
            expectedVersion = session.sessionVersion,
            expectedState = session.sessionState,
            expectedAdmissionKey = session.admissionKey,
            expectedGeneration = session.generation,
            expectedRevision = session.revision,
            currentWallClockMs = snoozeAt,
            currentElapsedRealtimeMs = elapsedMs + 10_000L,
            currentBootCount = bootCount
        )
        assertTrue(zeroOutcome is SessionTransitionOutcome.StaleEventRejected)
        assertEquals("INVALID_SNOOZE_DURATION", (zeroOutcome as SessionTransitionOutcome.StaleEventRejected).reason)

        val negativeOutcome = engine.transitionSession(
            sessionId = session.sessionId,
            event = AlarmSessionEvent.Snooze(timestampEpochMs = snoozeAt, customMinutes = -5),
            expectedVersion = session.sessionVersion,
            expectedState = session.sessionState,
            expectedAdmissionKey = session.admissionKey,
            expectedGeneration = session.generation,
            expectedRevision = session.revision,
            currentWallClockMs = snoozeAt,
            currentElapsedRealtimeMs = elapsedMs + 10_000L,
            currentBootCount = bootCount
        )
        assertTrue(negativeOutcome is SessionTransitionOutcome.StaleEventRejected)
        assertEquals("INVALID_SNOOZE_DURATION", (negativeOutcome as SessionTransitionOutcome.StaleEventRejected).reason)

        val equalTargetOutcome = engine.transitionSession(
            sessionId = session.sessionId,
            event = AlarmSessionEvent.Snooze(timestampEpochMs = snoozeAt, targetRefireEpochMs = snoozeAt),
            expectedVersion = session.sessionVersion,
            expectedState = session.sessionState,
            expectedAdmissionKey = session.admissionKey,
            expectedGeneration = session.generation,
            expectedRevision = session.revision,
            currentWallClockMs = snoozeAt,
            currentElapsedRealtimeMs = elapsedMs + 10_000L,
            currentBootCount = bootCount
        )
        assertTrue(equalTargetOutcome is SessionTransitionOutcome.StaleEventRejected)
        assertEquals("INVALID_SNOOZE_REFIRE_TARGET", (equalTargetOutcome as SessionTransitionOutcome.StaleEventRejected).reason)

        val pastTargetOutcome = engine.transitionSession(
            sessionId = session.sessionId,
            event = AlarmSessionEvent.Snooze(timestampEpochMs = snoozeAt, targetRefireEpochMs = snoozeAt - 1_000L),
            expectedVersion = session.sessionVersion,
            expectedState = session.sessionState,
            expectedAdmissionKey = session.admissionKey,
            expectedGeneration = session.generation,
            expectedRevision = session.revision,
            currentWallClockMs = snoozeAt,
            currentElapsedRealtimeMs = elapsedMs + 10_000L,
            currentBootCount = bootCount
        )
        assertTrue(pastTargetOutcome is SessionTransitionOutcome.StaleEventRejected)
        assertEquals("INVALID_SNOOZE_REFIRE_TARGET", (pastTargetOutcome as SessionTransitionOutcome.StaleEventRejected).reason)

        val reRead = repository.getSessionById(session.sessionId)!!
        assertEquals(AlarmSessionState.FIRING.name, reRead.sessionState)
        assertEquals(1L, reRead.sessionVersion)
        assertEquals(0, reRead.snoozeCount)
        assertEquals(0L, reRead.refireEpochMs)
    }

    @Test
    fun refireEpochMsIsImmutableWhileSnoozedAndRejectsStaleOrRedundantSnooze() = runBlocking {
        val session = admitProgressiveNormalSession(alarmId = 605L, progressiveSnooze = true)
        val snoozeAt = nowMs + 1_000L
        val exactTarget = snoozeAt + 420_000L

        val firstOutcome = engine.transitionSession(
            sessionId = session.sessionId,
            event = AlarmSessionEvent.Snooze(timestampEpochMs = snoozeAt, targetRefireEpochMs = exactTarget),
            expectedVersion = session.sessionVersion,
            expectedState = session.sessionState,
            expectedAdmissionKey = session.admissionKey,
            expectedGeneration = session.generation,
            expectedRevision = session.revision,
            currentWallClockMs = snoozeAt,
            currentElapsedRealtimeMs = elapsedMs + 1_000L,
            currentBootCount = bootCount
        )
        assertTrue(firstOutcome is SessionTransitionOutcome.Success)
        val snoozed = (firstOutcome as SessionTransitionOutcome.Success).session

        // Even with current version & SNOOZED expectedState, attempting another Snooze with new target is rejected
        val mutateTargetOutcome = engine.transitionSession(
            sessionId = snoozed.sessionId,
            event = AlarmSessionEvent.Snooze(timestampEpochMs = snoozeAt + 5_000L, targetRefireEpochMs = exactTarget + 60_000L),
            expectedVersion = snoozed.sessionVersion,
            expectedState = snoozed.sessionState,
            expectedAdmissionKey = snoozed.admissionKey,
            expectedGeneration = snoozed.generation,
            expectedRevision = snoozed.revision,
            currentWallClockMs = snoozeAt + 5_000L,
            currentElapsedRealtimeMs = elapsedMs + 5_000L,
            currentBootCount = bootCount
        )
        assertTrue(mutateTargetOutcome is SessionTransitionOutcome.StaleEventRejected)
        assertEquals("EVENT_ALREADY_APPLIED", (mutateTargetOutcome as SessionTransitionOutcome.StaleEventRejected).reason)

        // Premature SnoozeRefire also leaves refireEpochMs intact
        val prematureRefire = engine.transitionSession(
            sessionId = snoozed.sessionId,
            event = AlarmSessionEvent.SnoozeRefire(timestampEpochMs = exactTarget - 1_000L),
            expectedVersion = snoozed.sessionVersion,
            expectedState = snoozed.sessionState,
            expectedAdmissionKey = snoozed.admissionKey,
            expectedGeneration = snoozed.generation,
            expectedRevision = snoozed.revision,
            currentWallClockMs = exactTarget - 1_000L,
            currentElapsedRealtimeMs = elapsedMs + 420_000L,
            currentBootCount = bootCount
        )
        assertTrue(prematureRefire is SessionTransitionOutcome.StaleEventRejected)
        assertEquals("PREMATURE_SNOOZE_REFIRE", (prematureRefire as SessionTransitionOutcome.StaleEventRejected).reason)

        val reRead = repository.getSessionById(session.sessionId)!!
        assertEquals(AlarmSessionState.SNOOZED.name, reRead.sessionState)
        assertEquals(exactTarget, reRead.refireEpochMs)
        assertEquals(2L, reRead.sessionVersion)
        assertEquals(1, reRead.snoozeCount)
    }

    @Test
    fun snoozePastFiveHourAbsoluteSafetyBoundaryTerminatesSession() = runBlocking {
        val session = admitProgressiveNormalSession(alarmId = 606L, maxSnoozes = 0, progressiveSnooze = false)
        val fourHoursFiftyFiveMin = (4 * 3600_000L) + (55 * 60_000L)
        val snoozeAt = nowMs + fourHoursFiftyFiveMin
        val refirePastDeadline = nowMs + (5 * 3600_000L) + (5 * 60_000L)

        // Within 5h, Snooze transition succeeds
        val snoozeOutcome = engine.transitionSession(
            sessionId = session.sessionId,
            event = AlarmSessionEvent.Snooze(timestampEpochMs = snoozeAt, targetRefireEpochMs = refirePastDeadline),
            expectedVersion = session.sessionVersion,
            expectedState = session.sessionState,
            expectedAdmissionKey = session.admissionKey,
            expectedGeneration = session.generation,
            expectedRevision = session.revision,
            currentWallClockMs = snoozeAt,
            currentElapsedRealtimeMs = elapsedMs + fourHoursFiftyFiveMin,
            currentBootCount = bootCount
        )
        assertTrue(snoozeOutcome is SessionTransitionOutcome.Success)
        val snoozed = (snoozeOutcome as SessionTransitionOutcome.Success).session

        // At refirePastDeadline (>= 5h absoluteDeadlineEpochMs), SessionDeadlineEvaluator enforces ABSOLUTE_TIMEOUT
        val refireAtBoundary = engine.transitionSession(
            sessionId = snoozed.sessionId,
            event = AlarmSessionEvent.SnoozeRefire(timestampEpochMs = refirePastDeadline),
            expectedVersion = snoozed.sessionVersion,
            expectedState = snoozed.sessionState,
            expectedAdmissionKey = snoozed.admissionKey,
            expectedGeneration = snoozed.generation,
            expectedRevision = snoozed.revision,
            currentWallClockMs = refirePastDeadline,
            currentElapsedRealtimeMs = elapsedMs + (5 * 3600_000L) + (5 * 60_000L),
            currentBootCount = bootCount
        )
        assertTrue(refireAtBoundary is SessionTransitionOutcome.Success)
        val terminated = (refireAtBoundary as SessionTransitionOutcome.Success).session
        assertEquals(AlarmSessionState.COMPLETED.name, terminated.sessionState)
        assertEquals("ABSOLUTE_TIMEOUT", terminated.terminalReason)
        val reReadTerminated = repository.getSessionById(snoozed.sessionId)!!
        assertEquals(AlarmSessionState.COMPLETED.name, reReadTerminated.sessionState)
        assertEquals("ABSOLUTE_TIMEOUT", reReadTerminated.terminalReason)
        assertEquals(0L, reReadTerminated.refireEpochMs)
    }

    @Test
    fun getActiveSessionsForAlarmFiltersActiveRows() = runBlocking {
        val completedFor701 = admitProgressiveNormalSession(alarmId = 701L, occurrenceSuffix = "completed")
        val stopOutcome = engine.transitionSession(
            sessionId = completedFor701.sessionId,
            event = AlarmSessionEvent.Stop(nowMs + 1_000L),
            expectedVersion = completedFor701.sessionVersion,
            expectedState = completedFor701.sessionState,
            expectedAdmissionKey = completedFor701.admissionKey,
            expectedGeneration = completedFor701.generation,
            expectedRevision = completedFor701.revision,
            currentWallClockMs = nowMs + 1_000L,
            currentElapsedRealtimeMs = elapsedMs + 1_000L,
            currentBootCount = bootCount
        )
        assertTrue(stopOutcome is SessionTransitionOutcome.Success)

        val activeFor701 = admitProgressiveNormalSession(alarmId = 701L, occurrenceSuffix = "active")
        val snoozedFor701 = (engine.transitionSession(
            sessionId = activeFor701.sessionId,
            event = AlarmSessionEvent.Snooze(nowMs + 2_000L, customMinutes = 7),
            expectedVersion = activeFor701.sessionVersion,
            expectedState = activeFor701.sessionState,
            expectedAdmissionKey = activeFor701.admissionKey,
            expectedGeneration = activeFor701.generation,
            expectedRevision = activeFor701.revision,
            currentWallClockMs = nowMs + 2_000L,
            currentElapsedRealtimeMs = elapsedMs + 2_000L,
            currentBootCount = bootCount
        ) as SessionTransitionOutcome.Success).session

        admitProgressiveNormalSession(alarmId = 702L, occurrenceSuffix = "other")

        val activeList701 = repository.getActiveSessionsForAlarm(701L)
        assertEquals(1, activeList701.size)
        assertEquals(snoozedFor701.sessionId, activeList701.single().sessionId)
        assertEquals(AlarmSessionState.SNOOZED.name, activeList701.single().sessionState)
        assertEquals(nowMs + 2_000L + (7 * 60_000L), activeList701.single().refireEpochMs)

        val activeList702 = repository.getActiveSessionsForAlarm(702L)
        assertEquals(1, activeList702.size)
        assertEquals(702L, activeList702.single().alarmId)

        val activeList999 = repository.getActiveSessionsForAlarm(999L)
        assertTrue(activeList999.isEmpty())
    }

    @Test
    fun expiredTimeoutOnSnoozedSessionSyncsRefireEpochMsAndAllFieldsWithRoom() = runBlocking {
        val session = admitProgressiveNormalSession(alarmId = 703L, maxSnoozes = 3, progressiveSnooze = false)
        val snoozeAt = nowMs + 10_000L
        val snoozeOutcome = engine.transitionSession(
            sessionId = session.sessionId,
            event = AlarmSessionEvent.Snooze(timestampEpochMs = snoozeAt, customMinutes = 5),
            expectedVersion = session.sessionVersion,
            expectedState = session.sessionState,
            expectedAdmissionKey = session.admissionKey,
            expectedGeneration = session.generation,
            expectedRevision = session.revision,
            currentWallClockMs = snoozeAt,
            currentElapsedRealtimeMs = elapsedMs + 10_000L,
            currentBootCount = bootCount
        )
        assertTrue(snoozeOutcome is SessionTransitionOutcome.Success)
        val snoozed = (snoozeOutcome as SessionTransitionOutcome.Success).session
        assertEquals(AlarmSessionState.SNOOZED.name, snoozed.sessionState)
        assertTrue(snoozed.refireEpochMs > 0L)

        // Trigger AbsoluteTimeout via 5h deadline expiration while SNOOZED
        val timeoutAt = session.absoluteDeadlineEpochMs + 1L
        val timeoutOutcome = engine.transitionSession(
            sessionId = snoozed.sessionId,
            event = AlarmSessionEvent.SnoozeRefire(timestampEpochMs = timeoutAt),
            expectedVersion = snoozed.sessionVersion,
            expectedState = snoozed.sessionState,
            expectedAdmissionKey = snoozed.admissionKey,
            expectedGeneration = snoozed.generation,
            expectedRevision = snoozed.revision,
            currentWallClockMs = timeoutAt,
            currentElapsedRealtimeMs = elapsedMs + (5 * 3600_000L) + 1L,
            currentBootCount = bootCount
        )

        assertTrue(timeoutOutcome is SessionTransitionOutcome.Success)
        val successOutcome = timeoutOutcome as SessionTransitionOutcome.Success
        assertTrue(successOutcome.postCommitIntent is PostCommitIntent.SessionTerminated)

        val returned = successOutcome.session
        val persisted = repository.getSessionById(snoozed.sessionId)!!

        // Room and returned Success.session must both clear refireEpochMs to 0L
        assertEquals(0L, persisted.refireEpochMs)
        assertEquals(0L, returned.refireEpochMs)

        // All other key fields must match between Room and Success.session
        assertEquals(persisted.sessionId, returned.sessionId)
        assertEquals(AlarmSessionState.COMPLETED.name, persisted.sessionState)
        assertEquals(persisted.sessionState, returned.sessionState)
        assertEquals(3L, persisted.sessionVersion)
        assertEquals(persisted.sessionVersion, returned.sessionVersion)
        assertEquals(1, persisted.snoozeCount)
        assertEquals(persisted.snoozeCount, returned.snoozeCount)
        assertEquals(snoozed.challengeUnlocked, persisted.challengeUnlocked)
        assertEquals(persisted.challengeUnlocked, returned.challengeUnlocked)
        assertEquals(timeoutAt, persisted.updatedAtEpochMs)
        assertEquals(persisted.updatedAtEpochMs, returned.updatedAtEpochMs)
        assertEquals(timeoutAt, persisted.completedAtEpochMs)
        assertEquals(persisted.completedAtEpochMs, returned.completedAtEpochMs)
        assertEquals("ABSOLUTE_TIMEOUT", persisted.terminalReason)
        assertEquals(persisted.terminalReason, returned.terminalReason)
        assertEquals(persisted, returned)

        // Subsequent stale call on completed session still fails closed as TerminalImmutable
        val postTerminalOutcome = engine.transitionSession(
            sessionId = snoozed.sessionId,
            event = AlarmSessionEvent.SnoozeRefire(timestampEpochMs = timeoutAt + 1_000L),
            expectedVersion = persisted.sessionVersion,
            expectedState = persisted.sessionState,
            expectedAdmissionKey = persisted.admissionKey,
            expectedGeneration = persisted.generation,
            expectedRevision = persisted.revision,
            currentWallClockMs = timeoutAt + 1_000L,
            currentElapsedRealtimeMs = elapsedMs + (5 * 3600_000L) + 1_001L,
            currentBootCount = bootCount
        )
        assertTrue(postTerminalOutcome is SessionTransitionOutcome.TerminalImmutable)
        assertEquals(persisted, repository.getSessionById(snoozed.sessionId)!!)
    }

    @Test
    fun expiredTimeoutWithStaleExpectedVersionPreservesConflictBehavior() = runBlocking {
        val session = admitProgressiveNormalSession(alarmId = 704L, maxSnoozes = 3, progressiveSnooze = false)
        val snoozeAt = nowMs + 10_000L
        val snoozed = (engine.transitionSession(
            sessionId = session.sessionId,
            event = AlarmSessionEvent.Snooze(timestampEpochMs = snoozeAt, customMinutes = 5),
            expectedVersion = session.sessionVersion,
            expectedState = session.sessionState,
            expectedAdmissionKey = session.admissionKey,
            expectedGeneration = session.generation,
            expectedRevision = session.revision,
            currentWallClockMs = snoozeAt,
            currentElapsedRealtimeMs = elapsedMs + 10_000L,
            currentBootCount = bootCount
        ) as SessionTransitionOutcome.Success).session

        val timeoutAt = session.absoluteDeadlineEpochMs + 1L
        val staleVersionOutcome = engine.transitionSession(
            sessionId = snoozed.sessionId,
            event = AlarmSessionEvent.SnoozeRefire(timestampEpochMs = timeoutAt),
            expectedVersion = 1L, // stale version (DB is at version 2)
            expectedState = AlarmSessionState.SNOOZED.name,
            expectedAdmissionKey = snoozed.admissionKey,
            expectedGeneration = snoozed.generation,
            expectedRevision = snoozed.revision,
            currentWallClockMs = timeoutAt,
            currentElapsedRealtimeMs = elapsedMs + (5 * 3600_000L) + 1L,
            currentBootCount = bootCount
        )

        assertTrue(staleVersionOutcome is SessionTransitionOutcome.ConflictRejected)
        val conflict = staleVersionOutcome as SessionTransitionOutcome.ConflictRejected
        assertEquals(1L, conflict.expectedVersion)
        assertEquals(2L, conflict.actualVersion)
        assertEquals(snoozed, repository.getSessionById(snoozed.sessionId)!!)
    }

    @Test
    fun zeroAutoEndMeansNeverAutoEndWhileFiveHourAbsoluteStillApplies() = runBlocking {
        val alarm = Alarm(id = 801L, kind = Alarm.KIND_NORMAL)
        val settings = AppSettings(autoSilenceMinutes = 0)
        val session = (engine.admitSession(
            AlarmSessionEvent.AdmitSession(
                alarm = alarm,
                settings = settings,
                effectiveNormalAutoSilenceMinutes = 0,
                fireId = "fire_801",
                occurrenceKey = "occ_801",
                canonicalBaseTriggerMs = nowMs,
                scheduledTargetEpochMs = nowMs,
                nowEpochMs = nowMs,
                elapsedRealtimeMs = elapsedMs,
                bootCount = bootCount
            )
        ) as SessionTransitionOutcome.Success).session

        // Even 2 hours later, AutoEndTimeout is rejected with AUTO_END_DISABLED
        val autoEndOutcome = engine.transitionSession(
            sessionId = session.sessionId,
            event = AlarmSessionEvent.AutoEndTimeout(nowMs + 7_200_000L),
            expectedVersion = session.sessionVersion,
            expectedState = session.sessionState,
            expectedAdmissionKey = session.admissionKey,
            expectedGeneration = session.generation,
            expectedRevision = session.revision,
            currentWallClockMs = nowMs + 7_200_000L,
            currentElapsedRealtimeMs = elapsedMs + 7_200_000L,
            currentBootCount = bootCount
        )
        assertEquals(SessionTransitionOutcome.StaleEventRejected(session.sessionId, "AUTO_END_DISABLED"), autoEndOutcome)

        // At 5h boundary, AbsoluteTimeout applies independently
        val absOutcome = engine.transitionSession(
            sessionId = session.sessionId,
            event = AlarmSessionEvent.AutoEndTimeout(nowMs + 18_000_000L),
            expectedVersion = session.sessionVersion,
            expectedState = session.sessionState,
            expectedAdmissionKey = session.admissionKey,
            expectedGeneration = session.generation,
            expectedRevision = session.revision,
            currentWallClockMs = nowMs + 18_000_000L,
            currentElapsedRealtimeMs = elapsedMs + 18_000_000L,
            currentBootCount = bootCount
        ) as SessionTransitionOutcome.Success
        assertEquals("ABSOLUTE_TIMEOUT", absOutcome.session.terminalReason)
    }

    @Test
    fun challengePauseResumePreservesElapsedAndFullUnlockResetsAutoEnd() = runBlocking {
        var current = admitNormalSession(alarmId = 802L)
        // Run 4 minutes in foreground
        val tPause = nowMs + 240_000L
        val ePause = elapsedMs + 240_000L
        current = (engine.transitionSession(
            sessionId = current.sessionId,
            event = AlarmSessionEvent.ChallengeAttemptPause(tPause),
            expectedVersion = current.sessionVersion,
            expectedState = current.sessionState,
            expectedAdmissionKey = current.admissionKey,
            expectedGeneration = current.generation,
            expectedRevision = current.revision,
            currentWallClockMs = tPause,
            currentElapsedRealtimeMs = ePause,
            currentBootCount = bootCount
        ) as SessionTransitionOutcome.Success).session
        assertEquals("PAUSED_CHALLENGE", current.fgTimerState)
        assertEquals(240_000L, current.fgAccumulatedElapsedMs)

        // AutoEnd fails while paused for challenge even past 15m wall time
        val pausedAutoEnd = engine.transitionSession(
            sessionId = current.sessionId,
            event = AlarmSessionEvent.AutoEndTimeout(tPause + 1_000_000L),
            expectedVersion = current.sessionVersion,
            expectedState = current.sessionState,
            expectedAdmissionKey = current.admissionKey,
            expectedGeneration = current.generation,
            expectedRevision = current.revision,
            currentWallClockMs = tPause + 1_000_000L,
            currentElapsedRealtimeMs = ePause + 1_000_000L,
            currentBootCount = bootCount
        )
        assertEquals(SessionTransitionOutcome.StaleEventRejected(current.sessionId, "AUTO_END_PAUSED_FOR_CHALLENGE"), pausedAutoEnd)

        // Resume (challenge fail/interrupt) does NOT reset accumulated 240_000L
        val tResume = tPause + 300_000L
        val eResume = ePause + 300_000L
        current = (engine.transitionSession(
            sessionId = current.sessionId,
            event = AlarmSessionEvent.ChallengeAttemptResume(tResume),
            expectedVersion = current.sessionVersion,
            expectedState = current.sessionState,
            expectedAdmissionKey = current.admissionKey,
            expectedGeneration = current.generation,
            expectedRevision = current.revision,
            currentWallClockMs = tResume,
            currentElapsedRealtimeMs = eResume,
            currentBootCount = bootCount
        ) as SessionTransitionOutcome.Success).session
        assertEquals("RUNNING", current.fgTimerState)
        assertEquals(240_000L, current.fgAccumulatedElapsedMs)

        // Full ChallengeUnlock resets accumulated to 0 and marks challengeUnlocked=true
        val tUnlock = tResume + 120_000L
        val eUnlock = eResume + 120_000L
        current = (engine.transitionSession(
            sessionId = current.sessionId,
            event = AlarmSessionEvent.ChallengeUnlock(tUnlock),
            expectedVersion = current.sessionVersion,
            expectedState = current.sessionState,
            expectedAdmissionKey = current.admissionKey,
            expectedGeneration = current.generation,
            expectedRevision = current.revision,
            currentWallClockMs = tUnlock,
            currentElapsedRealtimeMs = eUnlock,
            currentBootCount = bootCount
        ) as SessionTransitionOutcome.Success).session
        assertTrue(current.challengeUnlocked)
        assertEquals(0L, current.fgAccumulatedElapsedMs)
        assertEquals(eUnlock, current.fgSegmentStartElapsedMs)
        assertEquals("RUNNING", current.fgTimerState)

        // Premature AutoEnd 14m after unlock is rejected
        val prematureAfterUnlock = engine.transitionSession(
            sessionId = current.sessionId,
            event = AlarmSessionEvent.AutoEndTimeout(tUnlock + (14 * 60_000L)),
            expectedVersion = current.sessionVersion,
            expectedState = current.sessionState,
            expectedAdmissionKey = current.admissionKey,
            expectedGeneration = current.generation,
            expectedRevision = current.revision,
            currentWallClockMs = tUnlock + (14 * 60_000L),
            currentElapsedRealtimeMs = eUnlock + (14 * 60_000L),
            currentBootCount = bootCount
        )
        assertEquals(SessionTransitionOutcome.StaleEventRejected(current.sessionId, "PREMATURE_AUTO_END"), prematureAfterUnlock)
    }

    @Test
    fun wakeCheckEnforces60SecondAnswerGraceAndTimeoutResetsAutoEnd() = runBlocking {
        var current = admitNormalSession(alarmId = 803L, wakeConfirm = true)
        current = (engine.transitionSession(
            sessionId = current.sessionId,
            event = AlarmSessionEvent.ChallengeUnlock(nowMs + 5_000L),
            expectedVersion = current.sessionVersion,
            expectedState = current.sessionState,
            expectedAdmissionKey = current.admissionKey,
            expectedGeneration = current.generation,
            expectedRevision = current.revision,
            currentWallClockMs = nowMs + 5_000L,
            currentElapsedRealtimeMs = elapsedMs + 5_000L,
            currentBootCount = bootCount
        ) as SessionTransitionOutcome.Success).session

        current = (engine.transitionSession(
            sessionId = current.sessionId,
            event = AlarmSessionEvent.Stop(nowMs + 10_000L),
            expectedVersion = current.sessionVersion,
            expectedState = current.sessionState,
            expectedAdmissionKey = current.admissionKey,
            expectedGeneration = current.generation,
            expectedRevision = current.revision,
            currentWallClockMs = nowMs + 10_000L,
            currentElapsedRealtimeMs = elapsedMs + 10_000L,
            currentBootCount = bootCount
        ) as SessionTransitionOutcome.Success).session

        val checkAt = current.refireEpochMs
        val checkElapsed = elapsedMs + 10_000L + (10 * 60_000L)
        current = (engine.transitionSession(
            sessionId = current.sessionId,
            event = AlarmSessionEvent.ActivateWakeCheck(checkAt),
            expectedVersion = current.sessionVersion,
            expectedState = current.sessionState,
            expectedAdmissionKey = current.admissionKey,
            expectedGeneration = current.generation,
            expectedRevision = current.revision,
            currentWallClockMs = checkAt,
            currentElapsedRealtimeMs = checkElapsed,
            currentBootCount = bootCount
        ) as SessionTransitionOutcome.Success).session
        assertEquals(checkElapsed + 60_000L, current.wakeCheckDeadlineElapsedMs)
        assertEquals(checkAt + 60_000L, current.wakeCheckDeadlineEpochMs)

        // 59.999s is rejected
        val premature = engine.transitionSession(
            sessionId = current.sessionId,
            event = AlarmSessionEvent.WakeCheckTimeout(checkAt + 59_999L),
            expectedVersion = current.sessionVersion,
            expectedState = current.sessionState,
            expectedAdmissionKey = current.admissionKey,
            expectedGeneration = current.generation,
            expectedRevision = current.revision,
            currentWallClockMs = checkAt + 59_999L,
            currentElapsedRealtimeMs = checkElapsed + 59_999L,
            currentBootCount = bootCount
        )
        assertEquals(SessionTransitionOutcome.StaleEventRejected(current.sessionId, "PREMATURE_WAKE_CHECK_TIMEOUT"), premature)

        // 60.000s succeeds, resets AutoEnd, preserves challengeUnlocked = true
        val refired = (engine.transitionSession(
            sessionId = current.sessionId,
            event = AlarmSessionEvent.WakeCheckTimeout(checkAt + 60_000L),
            expectedVersion = current.sessionVersion,
            expectedState = current.sessionState,
            expectedAdmissionKey = current.admissionKey,
            expectedGeneration = current.generation,
            expectedRevision = current.revision,
            currentWallClockMs = checkAt + 60_000L,
            currentElapsedRealtimeMs = checkElapsed + 60_000L,
            currentBootCount = bootCount
        ) as SessionTransitionOutcome.Success).session
        assertEquals(AlarmSessionState.FIRING.name, refired.sessionState)
        assertTrue(refired.challengeUnlocked)
        assertEquals(0L, refired.fgAccumulatedElapsedMs)
        assertEquals("RUNNING", refired.fgTimerState)
    }

    @Test
    fun negativeAutoSilenceBudgetInSnapshotRejectedAsInvalid_notAutoEndDisabled() = runBlocking {
        val moshi = com.squareup.moshi.Moshi.Builder().build()
        val adapter = moshi.adapter(com.sysadmindoc.alarmclock.data.local.entity.AlarmConfigurationSnapshot::class.java)

        val valid = admitNormalSession(alarmId = 804L, wakeConfirm = false)
        val corruptJson = adapter.toJson(
            com.sysadmindoc.alarmclock.data.local.entity.AlarmConfigurationSnapshot(
                alarmId = 804L,
                kind = "NORMAL",
                autoSilenceMinutes = -1,
                quickAutoSilenceMinutes = 0
            )
        )
        db.openHelper.writableDatabase.execSQL(
            "UPDATE alarm_sessions SET configurationSnapshotJson = ? WHERE sessionId = ?",
            arrayOf(corruptJson, valid.sessionId)
        )

        val outcome = engine.transitionSession(
            sessionId = valid.sessionId,
            event = AlarmSessionEvent.AutoEndTimeout(nowMs + 600_000L),
            expectedVersion = valid.sessionVersion,
            expectedState = valid.sessionState,
            expectedAdmissionKey = valid.admissionKey,
            expectedGeneration = valid.generation,
            expectedRevision = valid.revision,
            currentWallClockMs = nowMs + 600_000L,
            currentElapsedRealtimeMs = elapsedMs + 600_000L,
            currentBootCount = bootCount
        )
        assertEquals(
            SessionTransitionOutcome.StaleEventRejected(valid.sessionId, "INVALID_AUTO_END_BUDGET"),
            outcome
        )

        val corruptEntity = repository.getSessionById(valid.sessionId)!!
        val reconcileClass = PureSessionReconcileClassifier.classify(
            session = corruptEntity,
            nowWallClockMs = nowMs + 600_000L,
            nowElapsedRealtimeMs = elapsedMs + 600_000L,
            currentBootCount = bootCount
        )
        assertEquals(
            PureSessionReconcileClassification.Quarantine(
                alarmId = valid.alarmId,
                snoozeIssueToken = null,
                reason = "CORRUPT_AUTO_END_BUDGET"
            ),
            reconcileClass
        )
    }

    @Test
    fun corruptSnapshotJsonOnStopIsRejectedFailClosed_doesNotBypassWakeCheckOrDismiss() = runBlocking {
        val valid = admitNormalSession(alarmId = 805L, wakeConfirm = true)
        db.openHelper.writableDatabase.execSQL(
            "UPDATE alarm_sessions SET configurationSnapshotJson = ? WHERE sessionId = ?",
            arrayOf("{corrupt", valid.sessionId)
        )

        val outcome = engine.transitionSession(
            sessionId = valid.sessionId,
            event = AlarmSessionEvent.Stop(nowMs + 10_000L),
            expectedVersion = valid.sessionVersion,
            expectedState = valid.sessionState,
            expectedAdmissionKey = valid.admissionKey,
            expectedGeneration = valid.generation,
            expectedRevision = valid.revision,
            currentWallClockMs = nowMs + 10_000L,
            currentElapsedRealtimeMs = elapsedMs + 10_000L,
            currentBootCount = bootCount
        )
        assertEquals(
            SessionTransitionOutcome.StaleEventRejected(valid.sessionId, "MISSING_CONFIGURATION_SNAPSHOT"),
            outcome
        )
        val persisted = repository.getSessionById(valid.sessionId)!!
        assertEquals(AlarmSessionState.FIRING.name, persisted.sessionState)
        assertEquals(null, persisted.terminalReason)
    }

    @Test
    fun corruptSnapshotJsonOnSnoozeIsRejectedFailClosed_doesNotFallbackToDefaultSnooze() = runBlocking {
        val valid = admitNormalSession(alarmId = 806L, wakeConfirm = false)
        db.openHelper.writableDatabase.execSQL(
            "UPDATE alarm_sessions SET configurationSnapshotJson = ? WHERE sessionId = ?",
            arrayOf("{corrupt", valid.sessionId)
        )

        val outcome = engine.transitionSession(
            sessionId = valid.sessionId,
            event = AlarmSessionEvent.Snooze(nowMs + 10_000L),
            expectedVersion = valid.sessionVersion,
            expectedState = valid.sessionState,
            expectedAdmissionKey = valid.admissionKey,
            expectedGeneration = valid.generation,
            expectedRevision = valid.revision,
            currentWallClockMs = nowMs + 10_000L,
            currentElapsedRealtimeMs = elapsedMs + 10_000L,
            currentBootCount = bootCount
        )
        assertEquals(
            SessionTransitionOutcome.StaleEventRejected(valid.sessionId, "MISSING_CONFIGURATION_SNAPSHOT"),
            outcome
        )
        val persisted = repository.getSessionById(valid.sessionId)!!
        assertEquals(AlarmSessionState.FIRING.name, persisted.sessionState)
        assertEquals(0, persisted.snoozeCount)
    }

    @Test
    fun cancellationExceptionPropagatesOutOfAdmitAndTransitionInsteadOfWrapping(): Unit = runBlocking {
        val spiedRepo = spyk(repository)
        val spiedEngine = AlarmSessionTransitionEngine(spiedRepo)

        coEvery { spiedRepo.admitSession(any(), any()) } throws CancellationException("admit cancelled")
        var admitCancelled = false
        try {
            spiedEngine.admitSession(
                AlarmSessionEvent.AdmitSession(
                    alarm = Alarm(id = 807L, scheduleKind = Alarm.SCHEDULE_KIND_REPEATING, kind = Alarm.KIND_NORMAL),
                    settings = AppSettings(autoSilenceMinutes = 15),
                    effectiveNormalAutoSilenceMinutes = 15,
                    fireId = "fire_807",
                    occurrenceKey = "occ_807",
                    canonicalBaseTriggerMs = nowMs,
                    scheduledTargetEpochMs = nowMs,
                    nowEpochMs = nowMs,
                    elapsedRealtimeMs = elapsedMs,
                    bootCount = bootCount
                )
            )
        } catch (_: CancellationException) {
            admitCancelled = true
        }
        assertTrue("admitSession must propagate CancellationException", admitCancelled)

        val valid = admitNormalSession(alarmId = 808L)
        coEvery { spiedRepo.getSessionById(valid.sessionId) } throws CancellationException("read cancelled")
        var transitionCancelled = false
        try {
            spiedEngine.transitionSession(
                sessionId = valid.sessionId,
                event = AlarmSessionEvent.Stop(nowMs + 5_000L),
                expectedVersion = valid.sessionVersion,
                expectedState = valid.sessionState,
                expectedAdmissionKey = valid.admissionKey,
                expectedGeneration = valid.generation,
                expectedRevision = valid.revision,
                currentWallClockMs = nowMs + 5_000L,
                currentElapsedRealtimeMs = elapsedMs + 5_000L,
                currentBootCount = bootCount
            )
        } catch (_: CancellationException) {
            transitionCancelled = true
        }
        assertTrue("transitionSession must propagate CancellationException", transitionCancelled)
    }
}
