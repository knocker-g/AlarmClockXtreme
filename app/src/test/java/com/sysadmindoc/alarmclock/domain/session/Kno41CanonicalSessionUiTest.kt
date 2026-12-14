package com.sysadmindoc.alarmclock.domain.session

import android.Manifest
import android.app.AlarmManager
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import com.sysadmindoc.alarmclock.AlarmClockApp
import com.sysadmindoc.alarmclock.MainActivity
import com.sysadmindoc.alarmclock.data.local.AlarmDatabase
import com.sysadmindoc.alarmclock.data.local.DurableOperationIntentDao
import com.sysadmindoc.alarmclock.data.local.IssuedOccurrenceDao
import com.sysadmindoc.alarmclock.data.local.entity.AlarmSessionEntity
import com.sysadmindoc.alarmclock.data.local.entity.ScheduleAuthorityMeta
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.data.preferences.AppSettings
import com.sysadmindoc.alarmclock.data.preferences.PreferencesManager
import com.sysadmindoc.alarmclock.data.repository.AlarmEventRepository
import com.sysadmindoc.alarmclock.data.repository.AlarmIncidentRepository
import com.sysadmindoc.alarmclock.data.repository.AlarmRepository
import com.sysadmindoc.alarmclock.data.repository.AlarmSessionRepository
import com.sysadmindoc.alarmclock.data.repository.HolidayRepository
import com.sysadmindoc.alarmclock.data.repository.WeatherRepository
import com.sysadmindoc.alarmclock.directboot.outputauthority.SharedOutputAuthorityGate
import com.sysadmindoc.alarmclock.domain.AlarmScheduler
import com.sysadmindoc.alarmclock.domain.NextAlarmCalculator
import com.sysadmindoc.alarmclock.domain.ProductionSchedulingRouteAuthority
import com.sysadmindoc.alarmclock.receiver.SnoozeCountdownReceiver
import com.sysadmindoc.alarmclock.service.AlarmFireDismissContract
import com.sysadmindoc.alarmclock.service.AlarmFullScreenFallback
import com.sysadmindoc.alarmclock.service.AlarmRuntimeState
import com.sysadmindoc.alarmclock.service.AlarmService
import com.sysadmindoc.alarmclock.service.AlarmServiceCallbackPolicy
import com.sysadmindoc.alarmclock.ui.alarmfiring.AlarmFiringActivity
import com.sysadmindoc.alarmclock.ui.alarmfiring.AlarmFiringViewModel
import com.sysadmindoc.alarmclock.ui.alarmfiring.challenges.Challenge
import com.sysadmindoc.alarmclock.ui.alarmfiring.challenges.DigitalInkChallengeRecognizer
import dagger.hilt.android.EntryPointAccessors
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class Kno41CanonicalSessionUiTest {

    private lateinit var context: Context
    private lateinit var app: Application
    private lateinit var appEntryPoint: AlarmClockApp.AppEntryPoint
    private lateinit var db: AlarmDatabase
    private lateinit var alarmRepository: AlarmRepository
    private lateinit var sessionRepository: AlarmSessionRepository
    private lateinit var issuedOccurrenceDao: IssuedOccurrenceDao
    private lateinit var durableIntentDao: DurableOperationIntentDao
    private lateinit var incidentRepository: AlarmIncidentRepository
    private lateinit var eventRepository: AlarmEventRepository
    private lateinit var activeAuthority: SessionRuntimeBridgeAuthority
    private lateinit var activeBridge: AlarmSessionRuntimeBridge

    private val createdAlarmIds = mutableListOf<Long>()
    private val baseWallMs = 1_870_000_000_000L
    private val baseElapsedMs = 900_000L
    private val baseBootCount = 29L

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        app = context.applicationContext as Application
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        android.provider.Settings.Global.putLong(
            context.contentResolver,
            android.provider.Settings.Global.BOOT_COUNT,
            baseBootCount
        )

        mockkStatic(androidx.work.WorkManager::class)
        every { androidx.work.WorkManager.getInstance(any<Context>()) } returns mockk(relaxed = true)

        mockkObject(SnoozeCountdownReceiver.Companion)
        every { SnoozeCountdownReceiver.schedule(any(), any(), any()) } returns Unit
        every { SnoozeCountdownReceiver.cancel(any()) } returns Unit

        appEntryPoint = EntryPointAccessors.fromApplication(app, AlarmClockApp.AppEntryPoint::class.java)
        db = appEntryPoint.alarmDatabase()
        alarmRepository = appEntryPoint.alarmRepository()
        sessionRepository = AlarmSessionRepository(db.alarmSessionDao())
        issuedOccurrenceDao = db.issuedOccurrenceDao()
        durableIntentDao = db.durableOperationIntentDao()
        incidentRepository = AlarmIncidentRepository(db.alarmIncidentEventDao(), context)
        eventRepository = AlarmEventRepository(db.alarmEventDao())

        activeAuthority = SessionRuntimeBridgeAuthority.createTestActiveAuthority()
        activeBridge = AlarmSessionRuntimeBridge(
            authority = activeAuthority,
            repository = sessionRepository,
            transitionEngine = AlarmSessionTransitionEngine(sessionRepository),
            inactiveAdapter = AlarmSessionInactiveAdapter,
            issuedOccurrenceDao = issuedOccurrenceDao,
            durableOperationIntentDao = durableIntentDao,
            alarmDao = db.alarmDao(),
            scheduleAuthorityDao = db.scheduleAuthorityDao()
        )

        (app as? AlarmClockApp)?.onTerminate()
        context.getSharedPreferences("app_prefs", Context.MODE_PRIVATE)
            .edit()
            .putBoolean("default_alarm_seeded", true)
            .commit()
        clearAllCanonicalTables()
        db.openHelper.writableDatabase.execSQL("DELETE FROM alarms")
        db.openHelper.writableDatabase.execSQL("DELETE FROM alarm_events")
        db.openHelper.writableDatabase.execSQL("DELETE FROM alarm_incident_events")
        clearScheduledAlarms()
        AlarmService.activeAlarm.set(null)
        AlarmService.activeCanonicalEnvelope.value = null
        AlarmService.clearUiGuardsForTesting()
        AlarmServiceCallbackPolicy.defaultTracker.resetState()
        AlarmFullScreenFallback.clearForTesting()
        ShadowLooper.idleMainLooper()
        drainStartedIntents()
    }

    @After
    fun tearDown() {
        ShadowLooper.idleMainLooper()
        createdAlarmIds.forEach { alarmId ->
            AlarmRuntimeState.clear(context, alarmId)
            db.openHelper.writableDatabase.execSQL("DELETE FROM alarms WHERE id = ?", arrayOf(alarmId))
            db.openHelper.writableDatabase.execSQL("DELETE FROM alarm_events WHERE alarmId = ?", arrayOf(alarmId))
            db.openHelper.writableDatabase.execSQL("DELETE FROM alarm_incident_events WHERE alarmId = ?", arrayOf(alarmId))
        }
        createdAlarmIds.clear()
        clearAllCanonicalTables()
        clearScheduledAlarms()
        AlarmService.activeAlarm.set(null)
        AlarmService.activeCanonicalEnvelope.value = null
        AlarmService.clearUiGuardsForTesting()
        AlarmServiceCallbackPolicy.defaultTracker.resetState()
        AlarmFullScreenFallback.clearForTesting()
        context.getSystemService(NotificationManager::class.java).cancelAll()
        drainStartedIntents()
        (app as? AlarmClockApp)?.onTerminate()
        unmockkObject(SnoozeCountdownReceiver.Companion)
        unmockkStatic(androidx.work.WorkManager::class)
    }

    private fun clearAllCanonicalTables() {
        db.openHelper.writableDatabase.execSQL("DELETE FROM durable_operation_intent")
        db.openHelper.writableDatabase.execSQL("DELETE FROM issued_occurrences")
        db.openHelper.writableDatabase.execSQL("DELETE FROM issue_slots")
        db.openHelper.writableDatabase.execSQL("DELETE FROM alarm_sessions")
        db.openHelper.writableDatabase.execSQL("DELETE FROM alarm_admission_tombstones")
    }

    @Suppress("DEPRECATION")
    private fun clearScheduledAlarms() {
        val shadowAm = shadowOf(context.getSystemService(AlarmManager::class.java))
        while (shadowAm.peekNextScheduledAlarm() != null) {
            shadowAm.getNextScheduledAlarm()
        }
    }

    private fun drainStartedIntents() {
        val shadowApp = shadowOf(app)
        @Suppress("ControlFlowWithEmptyBody")
        while (shadowApp.nextStartedActivity != null) {
        }
        @Suppress("ControlFlowWithEmptyBody")
        while (shadowApp.nextStartedService != null) {
        }
    }

    private fun countTableRows(tableName: String): Int {
        db.openHelper.readableDatabase.query("SELECT COUNT(*) FROM $tableName").use { cursor ->
            return if (cursor.moveToFirst()) cursor.getInt(0) else 0
        }
    }

    private fun setFieldIfPresent(target: Any, fieldName: String, value: Any?) {
        val field = target::class.java.declaredFields.firstOrNull { it.name == fieldName }
            ?: throw AssertionError("${target::class.java.simpleName} missing field '$fieldName'")
        field.isAccessible = true
        field.set(target, value)
    }

    private fun buildPreferencesMock(
        autoSilenceMinutes: Int = 10,
        activeAlarmSnapshot: AlarmService.Companion.ActiveAlarmSnapshot? = null
    ): PreferencesManager = mockk<PreferencesManager>(relaxed = true).apply {
        val settings = AppSettings(
            autoSilenceMinutes = autoSilenceMinutes,
            repeatMissedAlarms = false,
            showAlarmClockIcon = false,
            activeAlarmId = activeAlarmSnapshot?.alarmId,
            activeAlarmScheduledAt = activeAlarmSnapshot?.scheduledAt ?: 0L,
            activeAlarmFireId = activeAlarmSnapshot?.fireId.orEmpty(),
            activeAlarmFiredAt = activeAlarmSnapshot?.firedAt ?: 0L,
            activeAlarmState = activeAlarmSnapshot?.state ?: "FIRING",
            activeAlarmRefireAt = activeAlarmSnapshot?.refireAt ?: 0L
        )
        every { isSettingsLoaded } returns true
        every { this@apply.settings } returns MutableStateFlow(settings)
        every { getCachedSettings() } returns settings
        coEvery { getCurrentSettings() } returns settings
        every { enqueueActiveAlarmUpdate(any(), any(), any()) } answers {
            thirdArg<CompletableDeferred<PreferencesManager.ActiveAlarmUpdateResult>?>()
                ?.complete(PreferencesManager.ActiveAlarmUpdateResult.COMMITTED)
            true
        }
    }

    private fun buildRealScheduler(
        prefs: PreferencesManager = buildPreferencesMock()
    ): AlarmScheduler = AlarmScheduler(
        context = context,
        repository = alarmRepository,
        calculator = mockk<NextAlarmCalculator>(relaxed = true),
        preferencesManager = prefs,
        holidayRepository = mockk<HolidayRepository>(relaxed = true),
        alarmIncidentRepository = incidentRepository,
        weatherRepository = mockk<WeatherRepository>(relaxed = true),
        routeAuthority = ProductionSchedulingRouteAuthority()
    )

    private fun buildService(
        bridgeProvider: (() -> AlarmSessionRuntimeBridge?)? = { activeBridge },
        clockProvider: () -> Triple<Long, Long, Long> = { Triple(baseWallMs, baseElapsedMs, baseBootCount) },
        prefsOverride: PreferencesManager = buildPreferencesMock()
    ): Pair<ServiceController<AlarmService>, AlarmService> {
        val controller = Robolectric.buildService(AlarmService::class.java).create()
        val svc = controller.get()
        svc.repository = alarmRepository
        svc.alarmScheduler = buildRealScheduler(prefsOverride)
        svc.alarmIncidentRepository = incidentRepository
        svc.eventRepository = eventRepository
        svc.preferencesManager = prefsOverride
        svc.outputAuthorityGate = SharedOutputAuthorityGate(
            bootCount = baseBootCount,
            processSessionToken = "kno41-runtime-test"
        ).apply { isEnabled = false }
        svc.webhookService = mockk(relaxed = true)
        svc.wearNextAlarmBridge = mockk(relaxed = true)
        svc.dismissActionExecutor = mockk(relaxed = true)
        svc.weatherRepository = mockk(relaxed = true)
        svc.calendarRepository = mockk(relaxed = true)
        setFieldIfPresent(svc, "testCanonicalBridgeProvider", bridgeProvider)
        setFieldIfPresent(svc, "testClockAndBootProvider", clockProvider)
        return controller to svc
    }

    private suspend fun awaitLatch(latch: CompletableDeferred<Unit>) {
        withTimeout(5_000L) {
            while (!latch.isCompleted) {
                ShadowLooper.idleMainLooper()
                delay(10L)
            }
        }
        ShadowLooper.idleMainLooper()
    }

    private fun saveTestAlarm(
        alarmId: Long,
        label: String = "KNO-41 Alarm $alarmId",
        kind: String = Alarm.KIND_NORMAL,
        challengeType: String = "NONE",
        maxSnoozeCount: Int = 3,
        snoozeDurationMinutes: Int = 5,
        nextTriggerTime: Long = baseWallMs
    ): Alarm {
        createdAlarmIds.add(alarmId)
        val alarm = Alarm(
            id = alarmId,
            hour = 7,
            minute = 0,
            label = label,
            scheduleKind = Alarm.SCHEDULE_KIND_ONE_TIME,
            kind = kind,
            quickTriggerEpochMs = if (kind == Alarm.KIND_QUICK) nextTriggerTime else 0L,
            isEnabled = true,
            ringtoneUri = "silent",
            vibrationEnabled = false,
            generation = 1,
            revision = 1,
            snoozeDurationMinutes = snoozeDurationMinutes,
            maxSnoozeCount = maxSnoozeCount,
            challengeType = challengeType,
            wakeConfirmEnabled = false,
            nextTriggerTime = nextTriggerTime
        )
        runBlocking {
            db.scheduleAuthorityDao().insertMeta(
                ScheduleAuthorityMeta(id = 1, restoreEpoch = 7L, bootstrapState = "INITIALIZED")
            )
            alarmRepository.save(alarm)
        }
        return alarm
    }

    private suspend fun admitFiringSession(
        alarm: Alarm,
        scheduledAt: Long,
        bridge: AlarmSessionRuntimeBridge = activeBridge
    ): AlarmSessionEntity {
        val fireId = AlarmFireDismissContract.fireId(alarm.id, scheduledAt)
        val admitOutcome = bridge.onStart(
            BridgeStartRequest(
                alarm = alarm,
                settings = AppSettings(autoSilenceMinutes = 10),
                effectiveNormalAutoSilenceMinutes = if (alarm.isQuickAlarm) null else 10,
                fireId = fireId,
                canonicalBaseTriggerMs = scheduledAt,
                scheduledTargetEpochMs = scheduledAt,
                nowWallClockMs = scheduledAt,
                elapsedRealtimeMs = baseElapsedMs + (scheduledAt - baseWallMs),
                bootCount = baseBootCount
            )
        )
        return ((admitOutcome as SessionBridgeOutcome.CanonicalResult).outcome as SessionTransitionOutcome.Success).session
    }

    // =========================================================================
    // 1. KNO-40 HANDOFF: POST-RECONCILE / PRE-LEASE WATERMARK ABA & FG DRIFT
    // =========================================================================

    @Test
    fun handoff_kno40_postReconcileWatermarkDriftAndFgChangeFailClosedWithoutBindingNewWatermark(): Unit = runBlocking {
        val tA = baseWallMs
        val tB = tA + 5_000L
        val alarmA = saveTestAlarm(41_001L, nextTriggerTime = tA)
        val alarmB = saveTestAlarm(41_002L, nextTriggerTime = tB)
        admitFiringSession(alarmA, tA)
        val preElectionWatermark = activeBridge.observedSequenceWatermark()

        // Independent writer B arrives between reconcileForegroundSegmentOnElection and lease binding,
        // then stops so A remains top candidate — Room sequence watermark drifted (ABA)!
        val writerB = AlarmSessionRuntimeBridge(
            authority = activeAuthority,
            repository = sessionRepository,
            transitionEngine = AlarmSessionTransitionEngine(sessionRepository),
            inactiveAdapter = AlarmSessionInactiveAdapter,
            issuedOccurrenceDao = issuedOccurrenceDao,
            durableOperationIntentDao = durableIntentDao,
            alarmDao = db.alarmDao(),
            scheduleAuthorityDao = db.scheduleAuthorityDao()
        )
        var hookFired = false
        activeBridge.testAfterReconcileBeforeLeaseHook = {
            hookFired = true
            val sessionB = admitFiringSession(alarmB, tB, bridge = writerB)
            val bOwner = writerB.electForegroundOwner(tB + 100L, baseElapsedMs + 5_100L, baseBootCount)
                as LifoForegroundElectionResult.ForegroundOwner
            val stopB = writerB.onStop(
                BridgeTerminalRequest(
                    sessionId = sessionB.sessionId,
                    expectedVersion = bOwner.session.sessionVersion,
                    expectedState = bOwner.session.sessionState,
                    expectedAdmissionKey = bOwner.session.admissionKey,
                    expectedGeneration = bOwner.session.generation,
                    expectedRevision = bOwner.session.revision,
                    nowWallClockMs = tB + 200L,
                    elapsedRealtimeMs = baseElapsedMs + 5_200L,
                    bootCount = baseBootCount,
                    expectedOwnerLease = bOwner.ownerLease
                )
            )
            assertTrue((stopB as SessionBridgeOutcome.CanonicalResult).outcome is SessionTransitionOutcome.Success)
        }

        val abaResult = try {
            activeBridge.electForegroundOwner(tA + 1_000L, baseElapsedMs + 1_000L, baseBootCount)
        } finally {
            activeBridge.testAfterReconcileBeforeLeaseHook = null
        }
        assertTrue(hookFired)
        assertTrue(
            "Expected POST_RECONCILE_WATERMARK_ABA_DRIFT, got $abaResult",
            abaResult is LifoForegroundElectionResult.BlockedByUnknownOrQuarantine &&
                abaResult.reason == "POST_RECONCILE_WATERMARK_ABA_DRIFT"
        )
        assertNull("Drifted election must never bind lease/watermark onto A", activeBridge.currentOwnerLeaseOrNull())
        assertTrue(activeBridge.observedSequenceWatermark() > preElectionWatermark)

        // Case 2: Independent writer C stays LIVE as higher-priority FG after reconcile of A
        val alarmC = saveTestAlarm(41_003L, nextTriggerTime = tB + 10_000L)
        activeBridge.testAfterReconcileBeforeLeaseHook = {
            admitFiringSession(alarmC, tB + 10_000L, bridge = writerB)
        }
        val fgChangedResult = try {
            activeBridge.electForegroundOwner(tB + 10_500L, baseElapsedMs + 15_500L, baseBootCount)
        } finally {
            activeBridge.testAfterReconcileBeforeLeaseHook = null
        }
        assertTrue(
            "Expected POST_RECONCILE_FG_CHANGED or drift rejection, got $fgChangedResult",
            fgChangedResult is LifoForegroundElectionResult.BlockedByUnknownOrQuarantine &&
                (fgChangedResult.reason == "POST_RECONCILE_FG_CHANGED" ||
                    fgChangedResult.reason == "POST_RECONCILE_WATERMARK_ABA_DRIFT")
        )
        assertNull(activeBridge.currentOwnerLeaseOrNull())
    }

    // =========================================================================
    // 2. COMMON SESSION PROJECTION: FG ONLY, BG WAITING COUNT, QUICK, CHALLENGE, SNOOZE CAP
    // =========================================================================

    @Test
    fun projection_fgOnlyBgWaitingCountQuickNoSnoozeChallengeAndLifoRepromotion(): Unit = runBlocking {
        val tA = baseWallMs
        val tQ = tA + 10_000L
        val alarmA = saveTestAlarm(
            alarmId = 41_010L,
            label = "Normal Math",
            challengeType = "MATH_EASY",
            maxSnoozeCount = 1,
            nextTriggerTime = tA
        )
        val alarmQ = saveTestAlarm(
            alarmId = 41_011L,
            label = "Quick Tea",
            kind = Alarm.KIND_QUICK,
            challengeType = "NONE",
            maxSnoozeCount = 3,
            snoozeDurationMinutes = 5,
            nextTriggerTime = tQ
        )

        val sessionA = admitFiringSession(alarmA, tA)
        val sessionQ = admitFiringSession(alarmQ, tQ)

        // Read-only projection selects Q as FG with 1 BG session waiting (A)
        val roQ = activeBridge.projectForegroundOwnerReadOnly(tQ + 1_000L, baseElapsedMs + 11_000L, baseBootCount)
            as LifoForegroundElectionResult.ForegroundOwner
        assertEquals(sessionQ.sessionId, roQ.session.sessionId)
        assertEquals(1, roQ.backgroundWaitingCount)

        val vmQ = AlarmFiringViewModel(
            appContext = context,
            savedStateHandle = SavedStateHandle(
                mapOf(
                    AlarmScheduler.EXTRA_ALARM_ID to alarmQ.id,
                    AlarmScheduler.EXTRA_SCHEDULED_AT to tQ,
                    AlarmScheduler.EXTRA_ALARM_FIRE_ID to sessionQ.fireId,
                    AlarmService.EXTRA_ALARM_STATE to "FIRING",
                    AlarmFireDismissContract.EXTRA_CANONICAL_SESSION_ID to sessionQ.sessionId,
                    AlarmFireDismissContract.EXTRA_CANONICAL_VERSION to sessionQ.sessionVersion,
                    AlarmFireDismissContract.EXTRA_CANONICAL_GENERATION to sessionQ.generation,
                    AlarmFireDismissContract.EXTRA_CANONICAL_REVISION to sessionQ.revision,
                    AlarmFireDismissContract.EXTRA_CANONICAL_OCCURRENCE_KEY to sessionQ.occurrenceKey
                )
            ),
            repository = alarmRepository,
            eventRepository = mockk(relaxed = true),
            preferencesManager = buildPreferencesMock(),
            weatherRepository = mockk(relaxed = true),
            digitalInkChallengeRecognizer = mockk<DigitalInkChallengeRecognizer>(relaxed = true)
        ).apply {
            testCanonicalBridgeProvider = { activeBridge }
            testClockAndBootProvider = { Triple(tQ + 1_000L, baseElapsedMs + 11_000L, baseBootCount) }
            reloadForTesting()
        }
        withTimeout(5_000L) {
            while (!vmQ.uiState.value.alarmLoaded) {
                ShadowLooper.idleMainLooper()
                delay(10L)
            }
        }
        assertEquals("Quick Tea", vmQ.uiState.value.alarm?.label)
        assertEquals(1, vmQ.uiState.value.backgroundWaitingCount)
        assertFalse("Quick Alarm must NOT expose snooze", vmQ.uiState.value.snoozeAllowed)
        assertEquals(0, vmQ.uiState.value.snoozesRemaining)
        assertTrue(vmQ.uiState.value.canDismiss)

        // Stop Quick Q -> A re-promotes to FG with backgroundWaitingCount == 0 and unsolved math challenge
        val qOwner = activeBridge.electForegroundOwner(tQ + 2_000L, baseElapsedMs + 12_000L, baseBootCount)
            as LifoForegroundElectionResult.ForegroundOwner
        val stopQ = activeBridge.onStop(
            BridgeTerminalRequest(
                sessionId = sessionQ.sessionId,
                expectedVersion = qOwner.session.sessionVersion,
                expectedState = qOwner.session.sessionState,
                expectedAdmissionKey = qOwner.session.admissionKey,
                expectedGeneration = qOwner.session.generation,
                expectedRevision = qOwner.session.revision,
                nowWallClockMs = tQ + 2_000L,
                elapsedRealtimeMs = baseElapsedMs + 12_000L,
                bootCount = baseBootCount,
                expectedOwnerLease = qOwner.ownerLease
            )
        )
        assertTrue((stopQ as SessionBridgeOutcome.CanonicalResult).outcome is SessionTransitionOutcome.Success)

        val roA = activeBridge.projectForegroundOwnerReadOnly(tQ + 3_000L, baseElapsedMs + 13_000L, baseBootCount)
            as LifoForegroundElectionResult.ForegroundOwner
        assertEquals(sessionA.sessionId, roA.session.sessionId)
        assertEquals(0, roA.backgroundWaitingCount)

        val vmA = AlarmFiringViewModel(
            appContext = context,
            savedStateHandle = SavedStateHandle(
                mapOf(
                    AlarmScheduler.EXTRA_ALARM_ID to alarmA.id,
                    AlarmScheduler.EXTRA_SCHEDULED_AT to tA,
                    AlarmScheduler.EXTRA_ALARM_FIRE_ID to sessionA.fireId,
                    AlarmService.EXTRA_ALARM_STATE to "FIRING",
                    AlarmFireDismissContract.EXTRA_CANONICAL_SESSION_ID to roA.session.sessionId,
                    AlarmFireDismissContract.EXTRA_CANONICAL_VERSION to roA.session.sessionVersion,
                    AlarmFireDismissContract.EXTRA_CANONICAL_GENERATION to roA.session.generation,
                    AlarmFireDismissContract.EXTRA_CANONICAL_REVISION to roA.session.revision,
                    AlarmFireDismissContract.EXTRA_CANONICAL_OCCURRENCE_KEY to roA.session.occurrenceKey
                )
            ),
            repository = alarmRepository,
            eventRepository = mockk(relaxed = true),
            preferencesManager = buildPreferencesMock(),
            weatherRepository = mockk(relaxed = true),
            digitalInkChallengeRecognizer = mockk<DigitalInkChallengeRecognizer>(relaxed = true)
        ).apply {
            testCanonicalBridgeProvider = { activeBridge }
            testClockAndBootProvider = { Triple(tQ + 3_000L, baseElapsedMs + 13_000L, baseBootCount) }
            reloadForTesting()
        }
        withTimeout(5_000L) {
            while (!vmA.uiState.value.alarmLoaded) {
                ShadowLooper.idleMainLooper()
                delay(10L)
            }
        }
        assertEquals("Normal Math", vmA.uiState.value.alarm?.label)
        assertEquals(0, vmA.uiState.value.backgroundWaitingCount)
        assertTrue(vmA.uiState.value.challenge is Challenge.MathChallenge)
        assertFalse(vmA.uiState.value.canDismiss)
        assertTrue(vmA.uiState.value.snoozeAllowed)
        assertEquals(1, vmA.uiState.value.snoozesRemaining)

        // Solving the math challenge unlocks dismiss
        vmA.submitMathAnswer(true)
        assertTrue(vmA.uiState.value.challengeSolved)
        assertTrue(vmA.uiState.value.canDismiss)
    }

    // =========================================================================
    // 3. FIRING / SNOOZED RECOVERY & SNOOZED FG STOP
    // =========================================================================

    @Test
    fun recovery_snoozedFgStopCancelsSnoozeTokenAndRejectsStalePreSnoozeDismiss(): Unit = runBlocking {
        val tA = baseWallMs
        val alarmA = saveTestAlarm(41_020L, label = "Snoozed Stop", snoozeDurationMinutes = 5, maxSnoozeCount = 2, nextTriggerTime = tA)
        val fireIdA = AlarmFireDismissContract.fireId(alarmA.id, tA)

        val (svcCtrl, service) = buildService(clockProvider = { Triple(tA, baseElapsedMs, baseBootCount) })
        try {
            val lStart = CompletableDeferred<Unit>()
            service.testStartAlarmCompletionLatch = lStart
            service.onStartCommand(
                Intent(context, AlarmService::class.java).apply {
                    action = AlarmService.ACTION_START_ALARM
                    putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarmA.id)
                    putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, tA)
                    putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, fireIdA)
                },
                0,
                1
            )
            awaitLatch(lStart)

            val firingEnv = AlarmService.activeCanonicalEnvelope.value!!
            assertTrue(firingEnv.hasOperationalLease)

            // Snooze A -> transitions to SNOOZED (version 2)
            val lSnooze = CompletableDeferred<Unit>()
            service.testOnSnoozeActionCompletionLatch = lSnooze
            service.onStartCommand(
                AlarmFireDismissContract.snoozeServiceIntent(
                    context = context,
                    alarmId = alarmA.id,
                    scheduledAt = tA,
                    fireId = fireIdA,
                    canonicalEnvelope = firingEnv
                ),
                0,
                2
            )
            awaitLatch(lSnooze)

            val snoozedSession = sessionRepository.getSessionById(firingEnv.sessionId)!!
            assertEquals(AlarmSessionState.SNOOZED.name, snoozedSession.sessionState)
            assertNull("Snooze teardown clears ringing AlarmService activeCanonicalEnvelope", AlarmService.activeCanonicalEnvelope.value)

            // Stale FIRING-versioned DISMISS (version 1) MUST be rejected & NOT transition SNOOZED -> COMPLETED
            val lStaleDismiss = CompletableDeferred<Unit>()
            service.testOnDismissActionCompletionLatch = lStaleDismiss
            service.onStartCommand(
                AlarmFireDismissContract.dismissServiceIntent(
                    context = context,
                    alarmId = alarmA.id,
                    scheduledAt = tA,
                    fireId = fireIdA,
                    canonicalEnvelope = firingEnv
                ),
                0,
                3
            )
            awaitLatch(lStaleDismiss)
            assertEquals(AlarmSessionState.SNOOZED.name, sessionRepository.getSessionById(firingEnv.sessionId)!!.sessionState)

            // Unleased DISMISS on SNOOZED FG MUST also be rejected
            val lUnleasedDismiss = CompletableDeferred<Unit>()
            service.testOnDismissActionCompletionLatch = lUnleasedDismiss
            service.onStartCommand(
                AlarmFireDismissContract.dismissServiceIntent(
                    context = context,
                    alarmId = alarmA.id,
                    scheduledAt = tA,
                    fireId = fireIdA,
                    canonicalEnvelope = AlarmFireDismissContract.CanonicalEnvelope.fromSession(snoozedSession)
                ),
                0,
                4
            )
            awaitLatch(lUnleasedDismiss)
            assertEquals(AlarmSessionState.SNOOZED.name, sessionRepository.getSessionById(firingEnv.sessionId)!!.sessionState)

            // Recover SNOOZED FG UI in AlarmFiringActivity using elected Snoozed FG operational lease
            val snoozedOwner = activeBridge.electForegroundOwner(
                nowWallClockMs = tA + 2_000L,
                elapsedRealtimeMs = baseElapsedMs + 2_000L,
                bootCount = baseBootCount
            ) as LifoForegroundElectionResult.ForegroundOwner
            assertEquals(AlarmSessionState.SNOOZED.name, snoozedOwner.session.sessionState)
            assertFalse(snoozedOwner.isRingingEligible)
            val snoozedEnv = AlarmFireDismissContract.CanonicalEnvelope.fromSession(
                snoozedOwner.session,
                snoozedOwner.ownerLease
            )
            assertTrue(snoozedEnv.hasOperationalLease)
            val recoveryIntent = Intent(context, AlarmFiringActivity::class.java).apply {
                putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarmA.id)
                putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, tA)
                putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, fireIdA)
                putExtra(AlarmService.EXTRA_ALARM_STATE, AlarmSessionState.SNOOZED.name)
                putExtra(AlarmService.EXTRA_REFIRE_AT, snoozedSession.refireEpochMs)
                snoozedEnv.writeTo(this)
            }
            val dispatchedToService = mutableListOf<Intent>()
            val actCtrl = Robolectric.buildActivity(AlarmFiringActivity::class.java, recoveryIntent)
            val act = actCtrl.get()
            act.testCanonicalBridgeProvider = { activeBridge }
            act.testClockAndBootProvider = { Triple(tA + 2_500L, baseElapsedMs + 2_500L, baseBootCount) }
            act.testStartForegroundServiceOverride = { intent -> dispatchedToService.add(intent) }
            actCtrl.create().start().resume()
            val vm = ViewModelProvider(act)[AlarmFiringViewModel::class.java]
            withTimeout(5_000L) {
                while (!vm.uiState.value.alarmLoaded) {
                    ShadowLooper.idleMainLooper()
                    delay(10L)
                }
            }
            ShadowLooper.idleMainLooper()

            assertFalse("Recovered SNOOZED FG Activity must stay open", act.isFinishing)
            assertEquals(AlarmSessionState.SNOOZED.name, vm.uiState.value.activeState)
            assertFalse("Recovered SNOOZED FG cannot re-snooze", vm.uiState.value.snoozeAllowed)
            assertEquals(snoozedEnv.leaseToken, vm.uiState.value.leaseToken)
            assertTrue(vm.uiState.value.canDismiss)

            // Stop from SNOOZED FG Activity -> dispatches operational DISMISS -> service commits COMPLETED & cancels snooze
            val dismissMethod = AlarmFiringActivity::class.java.getDeclaredMethod("dismiss").apply { isAccessible = true }
            dismissMethod.invoke(act)
            ShadowLooper.idleMainLooper()
            assertEquals(1, dispatchedToService.size)
            val stopIntent = dispatchedToService.single()
            assertEquals(AlarmService.ACTION_DISMISS, stopIntent.action)
            assertEquals(snoozedEnv, AlarmFireDismissContract.CanonicalEnvelope.fromIntent(stopIntent))

            val lStop = CompletableDeferred<Unit>()
            service.testOnDismissActionCompletionLatch = lStop
            service.onStartCommand(stopIntent, 0, 5)
            awaitLatch(lStop)
            ShadowLooper.idleMainLooper()

            assertEquals(AlarmSessionState.COMPLETED.name, sessionRepository.getSessionById(firingEnv.sessionId)!!.sessionState)
            assertTrue("Activity finishes after CanonicalUiActionEvent.Committed", act.isFinishing)
            verify(atLeast = 1) { SnoozeCountdownReceiver.cancel(any()) }
            actCtrl.destroy()
        } finally {
            svcCtrl.destroy()
        }
    }

    // =========================================================================
    // 4. UI ACTION AUTHORITY: READ-ONLY NAV -> LEASE ATTACH, IN-FLIGHT GUARD, HOME/BACK NO-OP, PROCESS RECREATION
    // =========================================================================

    @Test
    fun authority_readOnlyNavigationAttachesLeaseInFlightResetsAndHomeBackScreenOffDoNotMutate(): Unit = runBlocking {
        val tA = baseWallMs
        val alarmA = saveTestAlarm(41_030L, label = "Authority Guard", nextTriggerTime = tA)
        val fireIdA = AlarmFireDismissContract.fireId(alarmA.id, tA)

        // Corrupt legacy stores to prove Canonical UI does not depend on them
        AlarmService.activeAlarm.set(
            AlarmService.Companion.ActiveAlarmSnapshot(999_999L, tA, "wrong-fire", tA, "SNOOZED")
        )
        val corruptedPrefs = buildPreferencesMock(
            activeAlarmSnapshot = AlarmService.Companion.ActiveAlarmSnapshot(999_999L, tA, "wrong-fire", tA, "SNOOZED")
        )

        val (svcCtrl, service) = buildService(
            clockProvider = { Triple(tA, baseElapsedMs, baseBootCount) },
            prefsOverride = corruptedPrefs
        )
        try {
            val lStart = CompletableDeferred<Unit>()
            service.testStartAlarmCompletionLatch = lStart
            service.onStartCommand(
                Intent(context, AlarmService::class.java).apply {
                    action = AlarmService.ACTION_START_ALARM
                    putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarmA.id)
                    putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, tA)
                    putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, fireIdA)
                },
                0,
                1
            )
            awaitLatch(lStart)
            val operationalEnv = AlarmService.activeCanonicalEnvelope.value!!
            val sessionA = sessionRepository.getSessionById(operationalEnv.sessionId)!!

            // MainActivity.onResume launches AlarmFiringActivity with read-only Navigation Envelope
            drainStartedIntents()
            val mainCtrl = Robolectric.buildActivity(MainActivity::class.java)
            val mainAct = mainCtrl.create().get()
            mainAct.testCanonicalBridgeProvider = { activeBridge }
            mainAct.testClockAndBootProvider = { Triple(tA + 500L, baseElapsedMs + 500L, baseBootCount) }
            mainCtrl.start().resume()
            val launchedFromMain = withTimeout(5_000L) {
                while (true) {
                    ShadowLooper.idleMainLooper()
                    val next = shadowOf(app).nextStartedActivity
                    if (next?.component?.className == AlarmFiringActivity::class.java.name) return@withTimeout next
                    delay(15L)
                }
                @Suppress("UNREACHABLE_CODE")
                error("unreachable")
            }
            mainCtrl.pause().stop().destroy()

            val navEnv = AlarmFireDismissContract.CanonicalEnvelope.fromIntent(launchedFromMain)!!
            assertFalse("MainActivity navigation envelope must be read-only", navEnv.hasAnyLeaseMetadata)
            assertEquals(sessionA.sessionId, navEnv.sessionId)

            // Launch AlarmFiringActivity using MainActivity's read-only navigation intent
            var throwOnDispatch = true
            val dispatched = mutableListOf<Intent>()
            val actCtrl = Robolectric.buildActivity(AlarmFiringActivity::class.java, launchedFromMain)
            val act = actCtrl.get()
            act.testCanonicalBridgeProvider = { activeBridge }
            act.testClockAndBootProvider = { Triple(tA + 1_000L, baseElapsedMs + 1_000L, baseBootCount) }
            act.testStartForegroundServiceOverride = { intent ->
                if (throwOnDispatch) throw IllegalStateException("FGS start blocked in test")
                dispatched.add(intent)
            }
            actCtrl.create().start().resume()
            val vm = ViewModelProvider(act)[AlarmFiringViewModel::class.java]
            withTimeout(5_000L) {
                while (!vm.uiState.value.alarmLoaded) {
                    ShadowLooper.idleMainLooper()
                    delay(10L)
                }
            }
            ShadowLooper.idleMainLooper()

            // Lease attached cleanly from AlarmService.activeCanonicalEnvelope
            assertEquals(operationalEnv.leaseToken, vm.uiState.value.leaseToken)
            assertEquals("Authority Guard", vm.uiState.value.alarm?.label)
            assertFalse(vm.uiState.value.actionInFlight)

            // Home / Back / Recent (onBackPressed / onPause / onStop) must NOT change canonical state
            act.onBackPressedDispatcher.onBackPressed()
            actCtrl.pause().stop()
            ShadowLooper.idleMainLooper()
            val afterHide = sessionRepository.getSessionById(sessionA.sessionId)!!
            assertEquals(AlarmSessionState.FIRING.name, afterHide.sessionState)
            assertEquals(sessionA.sessionVersion, afterHide.sessionVersion)
            assertFalse(act.isFinishing)
            actCtrl.start().resume()

            // Stale/wrong lease envelope emitted later does NOT overwrite operational lease or re-issue one
            AlarmService.activeCanonicalEnvelope.value = operationalEnv.copy(leaseToken = "wrong-token")
            ShadowLooper.idleMainLooper()
            assertEquals(operationalEnv.leaseToken, vm.uiState.value.leaseToken)
            AlarmService.activeCanonicalEnvelope.value = operationalEnv
            ShadowLooper.idleMainLooper()

            // In-flight guard resets without finishing when startForegroundService fails
            val dismissMethod = AlarmFiringActivity::class.java.getDeclaredMethod("dismiss").apply { isAccessible = true }
            val snoozeMethod = AlarmFiringActivity::class.java.getDeclaredMethod(
                "snooze",
                Integer::class.java,
                java.lang.Long::class.java
            ).apply {
                isAccessible = true
            }
            dismissMethod.invoke(act)
            ShadowLooper.idleMainLooper()
            assertFalse("Failed FGS dispatch must reset actionInFlight", vm.uiState.value.actionInFlight)
            assertFalse("Failed FGS dispatch must keep Activity open for retry", act.isFinishing)

            // Now dispatch succeeds -> actionInFlight stays true & blocks duplicate snooze/dismiss until service outcome
            throwOnDispatch = false
            dismissMethod.invoke(act)
            ShadowLooper.idleMainLooper()
            assertTrue(vm.uiState.value.actionInFlight)
            snoozeMethod.invoke(act, null, null)
            dismissMethod.invoke(act)
            ShadowLooper.idleMainLooper()
            assertEquals("Duplicate actions while in-flight must be blocked", 1, dispatched.size)

            // Service emits Rejected event matching submitted request -> In-flight guard resets without finishing Activity
            val submittedIntent = dispatched.last()
            AlarmService.canonicalUiActionEvents.tryEmit(
                AlarmService.CanonicalUiActionEvent.Rejected(
                    alarmId = alarmA.id,
                    sessionId = sessionA.sessionId,
                    reasonCode = "TEST_REJECTED",
                    actionRequestId = submittedIntent.getStringExtra(AlarmFireDismissContract.EXTRA_ACTION_REQUEST_ID).orEmpty(),
                    submittedVersion = submittedIntent.getLongExtra(AlarmFireDismissContract.EXTRA_SUBMITTED_VERSION, 0L),
                    action = AlarmService.ACTION_DISMISS
                )
            )
            withTimeout(3_000L) {
                while (vm.uiState.value.actionInFlight) {
                    ShadowLooper.idleMainLooper()
                    delay(10L)
                }
            }
            assertFalse("Rejected service outcome must reset actionInFlight", vm.uiState.value.actionInFlight)
            assertFalse("Rejected service outcome for active FG must keep Activity open", act.isFinishing)

            // Simulate process recreation (savedInstanceState with stale process token) -> recovers & stays operational
            val savedState = Bundle()
            actCtrl.saveInstanceState(savedState)
            savedState.putString("acx_process_instance_token", "dead-process-token")
            actCtrl.pause().stop().destroy()

            val actCtrl2 = Robolectric.buildActivity(AlarmFiringActivity::class.java, launchedFromMain)
            val act2 = actCtrl2.get()
            act2.testCanonicalBridgeProvider = { activeBridge }
            act2.testClockAndBootProvider = { Triple(tA + 2_000L, baseElapsedMs + 2_000L, baseBootCount) }
            act2.testStartForegroundServiceOverride = { intent -> dispatched.add(intent) }
            actCtrl2.create(savedState).start().resume()
            val vm2 = ViewModelProvider(act2)[AlarmFiringViewModel::class.java]
            withTimeout(5_000L) {
                while (!vm2.uiState.value.alarmLoaded) {
                    ShadowLooper.idleMainLooper()
                    delay(10L)
                }
            }
            ShadowLooper.idleMainLooper()
            assertFalse(act2.isFinishing)
            assertEquals(operationalEnv.leaseToken, vm2.uiState.value.leaseToken)

            // Retry dismiss after process recreation commits and closes Activity
            dismissMethod.invoke(act2)
            ShadowLooper.idleMainLooper()
            val retryIntent = dispatched.last()
            val lDismiss = CompletableDeferred<Unit>()
            service.testOnDismissActionCompletionLatch = lDismiss
            service.onStartCommand(retryIntent, 0, 2)
            awaitLatch(lDismiss)
            ShadowLooper.idleMainLooper()

            assertEquals(AlarmSessionState.COMPLETED.name, sessionRepository.getSessionById(sessionA.sessionId)!!.sessionState)
            assertTrue(act2.isFinishing)
            actCtrl2.destroy()
        } finally {
            svcCtrl.destroy()
        }
        Unit
    }

    // =========================================================================
    // 5. BRIDGE OFF PRESERVATION
    // =========================================================================

    @Test
    fun bridgeOff_legacyBehaviorPreservedForSnoozedActivityLaunchRejection(): Unit = runBlocking {
        val alarm = saveTestAlarm(41_040L, label = "Legacy Preserved", nextTriggerTime = baseWallMs)
        val fireId = AlarmFireDismissContract.fireId(alarm.id, baseWallMs)
        AlarmService.activeAlarm.set(
            AlarmService.Companion.ActiveAlarmSnapshot(alarm.id, baseWallMs, fireId, baseWallMs, "SNOOZED")
        )
        val snoozedIntent = Intent(context, AlarmFiringActivity::class.java).apply {
            putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarm.id)
            putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, baseWallMs)
            putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, fireId)
            putExtra(AlarmService.EXTRA_ALARM_STATE, "SNOOZED")
        }
        val actCtrl = Robolectric.buildActivity(AlarmFiringActivity::class.java, snoozedIntent)
        val act = actCtrl.get()
        act.testCanonicalBridgeProvider = { null }
        actCtrl.create()
        ShadowLooper.idleMainLooper()

        assertTrue("Bridge OFF must keep rejecting SNOOZED AlarmFiringActivity launch", act.isFinishing)
        assertEquals(0, countTableRows("alarm_sessions"))
        actCtrl.destroy()
        Unit
    }
}
