package com.sysadmindoc.alarmclock.service

import android.Manifest
import android.app.AlarmManager
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.sysadmindoc.alarmclock.AlarmClockApp
import com.sysadmindoc.alarmclock.data.local.AlarmDatabase
import com.sysadmindoc.alarmclock.data.local.DurableOperationIntentDao
import com.sysadmindoc.alarmclock.data.local.IssuedOccurrenceDao
import com.sysadmindoc.alarmclock.data.local.entity.IssuedOccurrence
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
import com.sysadmindoc.alarmclock.di.CanonicalSessionEntryPoint
import com.sysadmindoc.alarmclock.directboot.outputauthority.SharedOutputAuthorityGate
import com.sysadmindoc.alarmclock.domain.AlarmScheduler
import com.sysadmindoc.alarmclock.domain.CanonicalSnoozeCancelOutcome
import com.sysadmindoc.alarmclock.domain.DeadlineEvaluationResult
import com.sysadmindoc.alarmclock.domain.NextAlarmCalculator
import com.sysadmindoc.alarmclock.domain.ProductionSchedulingRoute
import com.sysadmindoc.alarmclock.domain.ProductionSchedulingRouteAuthority
import com.sysadmindoc.alarmclock.domain.SessionDeadlineEvaluator
import com.sysadmindoc.alarmclock.domain.session.AlarmSessionInactiveAdapter
import com.sysadmindoc.alarmclock.domain.session.AlarmSessionRuntimeBridge
import com.sysadmindoc.alarmclock.domain.session.AlarmSessionState
import com.sysadmindoc.alarmclock.domain.session.AlarmSessionTransitionEngine
import com.sysadmindoc.alarmclock.domain.session.BridgeStartRequest
import com.sysadmindoc.alarmclock.domain.session.BridgeTerminalRequest
import com.sysadmindoc.alarmclock.domain.session.SessionBridgeOutcome
import com.sysadmindoc.alarmclock.domain.session.SessionRuntimeBridgeAuthority
import com.sysadmindoc.alarmclock.domain.session.SessionTransitionOutcome
import com.sysadmindoc.alarmclock.domain.session.BridgeAction
import com.sysadmindoc.alarmclock.receiver.SnoozeCountdownReceiver
import dagger.hilt.android.EntryPointAccessors
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.spyk
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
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
import kotlin.time.Duration.Companion.milliseconds

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AlarmSessionDeadlinePrecedenceTest {

    private lateinit var context: Context
    private lateinit var app: Application
    private lateinit var appEntryPoint: AlarmClockApp.AppEntryPoint
    private lateinit var sessionEntryPoint: CanonicalSessionEntryPoint
    private lateinit var db: AlarmDatabase
    private lateinit var alarmRepository: AlarmRepository
    private lateinit var sessionRepository: AlarmSessionRepository
    private lateinit var issuedOccurrenceDao: IssuedOccurrenceDao
    private lateinit var durableIntentDao: DurableOperationIntentDao
    private lateinit var incidentRepository: AlarmIncidentRepository
    private lateinit var eventRepository: AlarmEventRepository
    private lateinit var mockWorkManager: androidx.work.WorkManager

    private lateinit var activeAuthority: SessionRuntimeBridgeAuthority
    private lateinit var activeBridge: AlarmSessionRuntimeBridge

    private val createdAlarmIds = mutableListOf<Long>()
    private val baseWallMs = 1_800_000_000_000L
    private val baseElapsedMs = 500_000L
    private val baseBootCount = 7L
    private val fiveHoursMs = 5L * 3600L * 1000L
    private val twentyFourHoursMs = 24L * 3600L * 1000L

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        app = context.applicationContext as Application
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        ShadowAlarmManager.setCanScheduleExactAlarms(true)

        mockkStatic(androidx.work.WorkManager::class)
        mockWorkManager = mockk(relaxed = true)
        every { androidx.work.WorkManager.getInstance(any<Context>()) } returns mockWorkManager

        mockkObject(SnoozeCountdownReceiver.Companion)
        every { SnoozeCountdownReceiver.schedule(any(), any(), any()) } returns Unit
        every { SnoozeCountdownReceiver.schedule(any(), any(), any(), any(), any(), any()) } returns Unit
        coEvery { SnoozeCountdownReceiver.scheduleAwait(any(), any(), any(), any(), any(), any()) } returns Unit
        every { SnoozeCountdownReceiver.cancel(any()) } returns Unit
        every { SnoozeCountdownReceiver.cancel(any(), any(), any()) } returns Unit
        coEvery { SnoozeCountdownReceiver.cancelAwait(any(), any(), any()) } returns Unit

        appEntryPoint = EntryPointAccessors.fromApplication(app, AlarmClockApp.AppEntryPoint::class.java)
        sessionEntryPoint = EntryPointAccessors.fromApplication(app, CanonicalSessionEntryPoint::class.java)
        db = appEntryPoint.alarmDatabase()
        alarmRepository = appEntryPoint.alarmRepository()
        sessionRepository = AlarmSessionRepository(db.alarmSessionDao())
        issuedOccurrenceDao = db.issuedOccurrenceDao()
        durableIntentDao = db.durableOperationIntentDao()
        incidentRepository = AlarmIncidentRepository(db.alarmIncidentEventDao(), context)
        eventRepository = AlarmEventRepository(db.alarmEventDao())

        activeAuthority = SessionRuntimeBridgeAuthority.createTestActiveAuthority()
        val transitionEngine = AlarmSessionTransitionEngine(sessionRepository)
        activeBridge = AlarmSessionRuntimeBridge(
            authority = activeAuthority,
            repository = sessionRepository,
            transitionEngine = transitionEngine,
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
        clearScheduledAlarms()
        AlarmService.activeAlarm.set(null)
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
        AlarmService.clearUiGuardsForTesting()
        AlarmServiceCallbackPolicy.defaultTracker.resetState()
        AlarmFullScreenFallback.clearForTesting()
        context.getSystemService(NotificationManager::class.java).cancelAll()
        drainStartedIntents()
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

    private fun shadowAlarmManager(): ShadowAlarmManager =
        shadowOf(context.getSystemService(AlarmManager::class.java))

    private fun drainStartedIntents() {
        val shadowApp = shadowOf(app)
        while (shadowApp.nextStartedActivity != null) {
            // drain
        }
        while (shadowApp.nextStartedService != null) {
            // drain
        }
    }

    private fun countTableRows(tableName: String): Int {
        db.openHelper.readableDatabase.query("SELECT COUNT(*) FROM $tableName").use { cursor ->
            return if (cursor.moveToFirst()) cursor.getInt(0) else 0
        }
    }

    private fun setFieldIfPresent(target: Any, fieldName: String, value: Any?) {
        val field = target::class.java.declaredFields.firstOrNull { it.name == fieldName }
            ?: throw AssertionError("${target::class.java.simpleName} missing @VisibleForTesting field '$fieldName'")
        field.isAccessible = true
        field.set(target, value)
    }

    private fun buildPreferencesMock(autoSilenceMinutes: Int = 10): PreferencesManager =
        mockk<PreferencesManager>(relaxed = true).apply {
            every { isSettingsLoaded } returns true
            every { getCachedSettings() } returns AppSettings(
                autoSilenceMinutes = autoSilenceMinutes,
                repeatMissedAlarms = false,
                showAlarmClockIcon = false
            )
            coEvery { getCurrentSettings() } returns AppSettings(
                autoSilenceMinutes = autoSilenceMinutes,
                repeatMissedAlarms = false,
                showAlarmClockIcon = false
            )
            every { enqueueActiveAlarmUpdate(any(), any(), any()) } answers {
                thirdArg<CompletableDeferred<PreferencesManager.ActiveAlarmUpdateResult>?>()
                    ?.complete(PreferencesManager.ActiveAlarmUpdateResult.COMMITTED)
                true
            }
        }

    private fun buildRealScheduler(
        calculator: NextAlarmCalculator = mockk(relaxed = true),
        prefs: PreferencesManager = buildPreferencesMock()
    ): AlarmScheduler = AlarmScheduler(
        context = context,
        repository = alarmRepository,
        calculator = calculator,
        preferencesManager = prefs,
        holidayRepository = mockk<HolidayRepository>(relaxed = true),
        alarmIncidentRepository = incidentRepository,
        weatherRepository = mockk<WeatherRepository>(relaxed = true),
        routeAuthority = ProductionSchedulingRouteAuthority()
    )

    private fun buildService(
        bridgeProvider: (() -> AlarmSessionRuntimeBridge?)? = { activeBridge },
        clockAndBoot: Triple<Long, Long, Long> = Triple(baseWallMs, baseElapsedMs, baseBootCount),
        schedulerOverride: AlarmScheduler = buildRealScheduler(),
        prefsOverride: PreferencesManager = buildPreferencesMock(),
        useActiveBridgeHooks: Boolean = true
    ): Pair<ServiceController<AlarmService>, AlarmService> {
        val controller = Robolectric.buildService(AlarmService::class.java).create()
        val svc = controller.get()
        svc.repository = alarmRepository
        svc.alarmScheduler = schedulerOverride
        svc.alarmIncidentRepository = incidentRepository
        svc.eventRepository = eventRepository
        svc.preferencesManager = prefsOverride
        svc.outputAuthorityGate = SharedOutputAuthorityGate(
            bootCount = baseBootCount,
            processSessionToken = "p5b2-deadline-precedence-test"
        ).apply { isEnabled = false }
        svc.webhookService = mockk(relaxed = true)
        svc.wearNextAlarmBridge = mockk(relaxed = true)
        svc.dismissActionExecutor = mockk(relaxed = true)
        svc.weatherRepository = mockk(relaxed = true)
        svc.calendarRepository = mockk(relaxed = true)
        if (useActiveBridgeHooks) {
            setFieldIfPresent(svc, "testCanonicalBridgeProvider", bridgeProvider)
            setFieldIfPresent(svc, "testClockAndBootProvider", { clockAndBoot })
        }
        return controller to svc
    }

    private suspend fun awaitLatch(latch: CompletableDeferred<Unit>) {
        withTimeout(5_000.milliseconds) {
            while (!latch.isCompleted) {
                ShadowLooper.idleMainLooper()
                delay(10.milliseconds)
            }
        }
        ShadowLooper.idleMainLooper()
    }

    private fun saveTestAlarm(
        alarmId: Long,
        label: String = "P5-B2 Deadline Precedence",
        generation: Int = 1,
        revision: Int = 1,
        snoozeMinutes: Int = 5,
        repeating: Boolean = true,
        nextTriggerTime: Long = baseWallMs,
        restoreEpoch: Long = 7L
    ): Alarm {
        createdAlarmIds.add(alarmId)
        val alarm = Alarm(
            id = alarmId,
            hour = 7,
            minute = 0,
            label = label,
            repeatDays = if (repeating) java.time.DayOfWeek.entries.toSet() else emptySet(),
            scheduleKind = if (repeating) Alarm.SCHEDULE_KIND_REPEATING else Alarm.SCHEDULE_KIND_ONE_TIME,
            kind = Alarm.KIND_NORMAL,
            isEnabled = true,
            ringtoneUri = "silent",
            vibrationEnabled = false,
            generation = generation,
            revision = revision,
            snoozeDurationMinutes = snoozeMinutes,
            maxSnoozeCount = 3,
            wakeConfirmEnabled = false,
            nextTriggerTime = nextTriggerTime
        )
        runBlocking {
            db.scheduleAuthorityDao().insertMeta(
                ScheduleAuthorityMeta(
                    id = 1,
                    restoreEpoch = restoreEpoch,
                    bootstrapState = "INITIALIZED"
                )
            )
            alarmRepository.save(alarm)
        }
        return alarm
    }

    // D01: A at 5h minus 1ms stays FIRING (KNO-164 non-terminating preemption) & promotes on B dismiss while preserving original 5h budget
    @Test
    fun D01_activeSessionAtFiveHoursMinus1msStaysFiringAndPromotesWithinBudget() = runBlocking {
        val t1 = baseWallMs
        val delta = fiveHoursMs - 1L
        val t2 = t1 + delta
        val alarmA = saveTestAlarm(alarmId = 97_001L, nextTriggerTime = t1, repeating = false)
        val alarmB = saveTestAlarm(alarmId = 97_002L, nextTriggerTime = t2, repeating = false)

        val noAutoEndPrefs = buildPreferencesMock(autoSilenceMinutes = 0)
        val (c1, s1) = buildService(prefsOverride = noAutoEndPrefs)
        val sessionAId: String
        try {
            val lA = CompletableDeferred<Unit>()
            s1.testStartAlarmCompletionLatch = lA
            s1.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarmA.id, t1, expectedGeneration = alarmA.generation),
                0, 1
            )
            awaitLatch(lA)
            sessionAId = sessionRepository.getActiveSessionsForAlarm(alarmA.id).single().sessionId
        } finally {
            c1.destroy()
        }

        AlarmService.clearUiGuardsForTesting()
        var currentClock = Triple(t2, baseElapsedMs + delta, baseBootCount)
        val (c2, s2) = buildService(
            clockAndBoot = currentClock,
            prefsOverride = noAutoEndPrefs
        )
        setFieldIfPresent(s2, "testClockAndBootProvider", { currentClock })
        try {
            val lB = CompletableDeferred<Unit>()
            s2.testStartAlarmCompletionLatch = lB
            s2.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarmB.id, t2, expectedGeneration = alarmB.generation),
                0, 2
            )
            awaitLatch(lB)

            // At 5h - 1ms, A has NOT exceeded its 5h budget and MUST NOT be terminated by B's preemption
            val sA = sessionRepository.getSessionById(sessionAId)!!
            assertEquals(AlarmSessionState.FIRING.name, sA.sessionState)
            assertNull(sA.terminalReason)
            assertEquals(t1 + fiveHoursMs, sA.absoluteDeadlineEpochMs)

            val sB = sessionRepository.getActiveSessionsForAlarm(alarmB.id).single()
            assertEquals(AlarmSessionState.FIRING.name, sB.sessionState)
            assertEquals(t2 + fiveHoursMs, sB.absoluteDeadlineEpochMs)
            assertEquals(alarmB.id, AlarmService.activeAlarm.get()?.alarmId)

            // Dismiss B while A is still at 5h - 1ms -> A promotes back to FG with its original 5h budget intact
            val lDismissB = CompletableDeferred<Unit>()
            s2.testOnDismissActionCompletionLatch = lDismissB
            val fireIdB = AlarmFireDismissContract.fireId(alarmB.id, t2)
            s2.onStartCommand(
                AlarmFireDismissContract.dismissServiceIntent(context, alarmB.id, t2, fireIdB),
                0, 3
            )
            awaitLatch(lDismissB)

            val sAAfterPromote = sessionRepository.getSessionById(sessionAId)!!
            assertEquals(AlarmSessionState.FIRING.name, sAAfterPromote.sessionState)
            assertEquals(t1 + fiveHoursMs, sAAfterPromote.absoluteDeadlineEpochMs)
            assertEquals(alarmA.id, AlarmService.activeAlarm.get()?.alarmId)

            // 1ms later A hits its 5h cap -> electForegroundOwner/recovery terminates A as ABSOLUTE_TIMEOUT
            currentClock = Triple(t1 + fiveHoursMs, baseElapsedMs + fiveHoursMs, baseBootCount)
            val recoveryResult = CompletableDeferred<Boolean>()
            val recoveryLatch = CompletableDeferred<Unit>()
            CoroutineScope(Dispatchers.Default).launch {
                try {
                    recoveryResult.complete(s2.recoverCanonicalForegroundState())
                } catch (t: Throwable) {
                    recoveryResult.completeExceptionally(t)
                } finally {
                    recoveryLatch.complete(Unit)
                }
            }
            awaitLatch(recoveryLatch)
            assertFalse(recoveryResult.await())
            val sAAfterTimeout = sessionRepository.getSessionById(sessionAId)!!
            assertEquals(AlarmSessionState.COMPLETED.name, sAAfterTimeout.sessionState)
            assertEquals("ABSOLUTE_TIMEOUT", sAAfterTimeout.terminalReason)
        } finally {
            c2.destroy()
        }
    }

    // D02: A at exactly 5h -> ABSOLUTE_TIMEOUT
    @Test
    fun D02_activeSessionAtExactFiveHoursTerminatesAsAbsoluteTimeout() = runBlocking {
        val t1 = baseWallMs
        val delta = fiveHoursMs
        val t2 = t1 + delta
        val alarmA = saveTestAlarm(alarmId = 97_003L, nextTriggerTime = t1, repeating = false)
        val alarmB = saveTestAlarm(alarmId = 97_004L, nextTriggerTime = t2, repeating = false)

        val (c1, s1) = buildService()
        val sessionAId: String
        try {
            val lA = CompletableDeferred<Unit>()
            s1.testStartAlarmCompletionLatch = lA
            s1.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarmA.id, t1, expectedGeneration = alarmA.generation),
                0, 1
            )
            awaitLatch(lA)
            sessionAId = sessionRepository.getActiveSessionsForAlarm(alarmA.id).single().sessionId
        } finally {
            c1.destroy()
        }

        AlarmService.clearUiGuardsForTesting()
        val (c2, s2) = buildService(clockAndBoot = Triple(t2, baseElapsedMs + delta, baseBootCount))
        try {
            val lB = CompletableDeferred<Unit>()
            s2.testStartAlarmCompletionLatch = lB
            s2.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarmB.id, t2, expectedGeneration = alarmB.generation),
                0, 2
            )
            awaitLatch(lB)

            val sA = sessionRepository.getSessionById(sessionAId)!!
            assertEquals(AlarmSessionState.COMPLETED.name, sA.sessionState)
            assertEquals("ABSOLUTE_TIMEOUT", sA.terminalReason)
            assertEquals(0L, sA.refireEpochMs)

            val sB = sessionRepository.getActiveSessionsForAlarm(alarmB.id).single()
            assertEquals(AlarmSessionState.FIRING.name, sB.sessionState)
            assertEquals(t2 + fiveHoursMs, sB.absoluteDeadlineEpochMs)
        } finally {
            c2.destroy()
        }
    }

    // D03: A > 5h -> ABSOLUTE_TIMEOUT
    @Test
    fun D03_activeSessionBeyondFiveHoursTerminatesAsAbsoluteTimeout() = runBlocking {
        val t1 = baseWallMs
        val delta = fiveHoursMs + 120_000L
        val t2 = t1 + delta
        val alarmA = saveTestAlarm(alarmId = 97_005L, nextTriggerTime = t1, repeating = false)
        val alarmB = saveTestAlarm(alarmId = 97_006L, nextTriggerTime = t2, repeating = false)

        val (c1, s1) = buildService()
        val sessionAId: String
        try {
            val lA = CompletableDeferred<Unit>()
            s1.testStartAlarmCompletionLatch = lA
            s1.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarmA.id, t1, expectedGeneration = alarmA.generation),
                0, 1
            )
            awaitLatch(lA)
            sessionAId = sessionRepository.getActiveSessionsForAlarm(alarmA.id).single().sessionId
        } finally {
            c1.destroy()
        }

        AlarmService.clearUiGuardsForTesting()
        val (c2, s2) = buildService(clockAndBoot = Triple(t2, baseElapsedMs + delta, baseBootCount))
        try {
            val lB = CompletableDeferred<Unit>()
            s2.testStartAlarmCompletionLatch = lB
            s2.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarmB.id, t2, expectedGeneration = alarmB.generation),
                0, 2
            )
            awaitLatch(lB)

            val sA = sessionRepository.getSessionById(sessionAId)!!
            assertEquals(AlarmSessionState.COMPLETED.name, sA.sessionState)
            assertEquals("ABSOLUTE_TIMEOUT", sA.terminalReason)

            val sB = sessionRepository.getActiveSessionsForAlarm(alarmB.id).single()
            assertEquals(AlarmSessionState.FIRING.name, sB.sessionState)
        } finally {
            c2.destroy()
        }
    }

    // D04: wall >= 24h (even with elapsed < 5h) -> ABSOLUTE_TIMEOUT
    @Test
    fun D04_wallClockBeyond24HoursWithShortElapsedTerminatesAsAbsoluteTimeout() = runBlocking {
        val t1 = baseWallMs
        val t2 = t1 + twentyFourHoursMs
        val shortElapsed = baseElapsedMs + 60_000L
        val alarmA = saveTestAlarm(alarmId = 97_007L, nextTriggerTime = t1, repeating = false)
        val alarmB = saveTestAlarm(alarmId = 97_008L, nextTriggerTime = t2, repeating = false)

        val (c1, s1) = buildService()
        val sessionAId: String
        try {
            val lA = CompletableDeferred<Unit>()
            s1.testStartAlarmCompletionLatch = lA
            s1.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarmA.id, t1, expectedGeneration = alarmA.generation),
                0, 1
            )
            awaitLatch(lA)
            sessionAId = sessionRepository.getActiveSessionsForAlarm(alarmA.id).single().sessionId
        } finally {
            c1.destroy()
        }

        AlarmService.clearUiGuardsForTesting()
        val (c2, s2) = buildService(clockAndBoot = Triple(t2, shortElapsed, baseBootCount))
        try {
            val lB = CompletableDeferred<Unit>()
            s2.testStartAlarmCompletionLatch = lB
            s2.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarmB.id, t2, expectedGeneration = alarmB.generation),
                0, 2
            )
            awaitLatch(lB)

            val sA = sessionRepository.getSessionById(sessionAId)!!
            assertEquals(AlarmSessionState.COMPLETED.name, sA.sessionState)
            assertEquals("ABSOLUTE_TIMEOUT", sA.terminalReason)

            val sB = sessionRepository.getActiveSessionsForAlarm(alarmB.id).single()
            assertEquals(AlarmSessionState.FIRING.name, sB.sessionState)
            assertEquals(t2 + fiveHoursMs, sB.absoluteDeadlineEpochMs)
        } finally {
            c2.destroy()
        }
    }

    // D05: forward bootCount mismatch -> CROSS_BOOT_UNCERTAIN_TIME (OD5)
    @Test
    fun D05_bootCountMismatchTerminatesOldSessionAsCrossBootUncertainTime() = runBlocking {
        val t1 = baseWallMs
        val t2 = t1 + 60_000L
        val alarmA = saveTestAlarm(alarmId = 97_009L, nextTriggerTime = t1, repeating = false)
        val alarmB = saveTestAlarm(alarmId = 97_010L, nextTriggerTime = t2, repeating = false)

        val (c1, s1) = buildService()
        val sessionAId: String
        try {
            val lA = CompletableDeferred<Unit>()
            s1.testStartAlarmCompletionLatch = lA
            s1.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarmA.id, t1, expectedGeneration = alarmA.generation),
                0, 1
            )
            awaitLatch(lA)
            sessionAId = sessionRepository.getActiveSessionsForAlarm(alarmA.id).single().sessionId
        } finally {
            c1.destroy()
        }

        AlarmService.clearUiGuardsForTesting()
        val newBootCount = baseBootCount + 1L
        val (c2, s2) = buildService(clockAndBoot = Triple(t2, baseElapsedMs + 10_000L, newBootCount))
        try {
            val lB = CompletableDeferred<Unit>()
            s2.testStartAlarmCompletionLatch = lB
            s2.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarmB.id, t2, expectedGeneration = alarmB.generation),
                0, 2
            )
            awaitLatch(lB)

            val sA = sessionRepository.getSessionById(sessionAId)!!
            assertEquals(AlarmSessionState.COMPLETED.name, sA.sessionState)
            assertEquals("CROSS_BOOT_UNCERTAIN_TIME", sA.terminalReason)

            val sB = sessionRepository.getActiveSessionsForAlarm(alarmB.id).single()
            assertEquals(AlarmSessionState.FIRING.name, sB.sessionState)
            assertEquals(newBootCount, sB.bootCount)
        } finally {
            c2.destroy()
        }
    }

    // D06: clock discontinuity (wall backward jump & monotonic glitch) obeys SessionDeadlineEvaluator
    @Test
    fun D06_clockDiscontinuityObeysSessionDeadlineEvaluatorResult() = runBlocking {
        // 1. Wall-clock backward jump (currentWallClockMs < createdAtEpochMs)
        val alarmWallJump = saveTestAlarm(alarmId = 97_011L, nextTriggerTime = baseWallMs, repeating = false)
        val sWall = ((activeBridge.onStart(
            BridgeStartRequest(
                alarm = alarmWallJump,
                settings = AppSettings(autoSilenceMinutes = 10),
                effectiveNormalAutoSilenceMinutes = 10,
                fireId = "fire_d06_wall",
                canonicalBaseTriggerMs = baseWallMs,
                scheduledTargetEpochMs = baseWallMs,
                nowWallClockMs = baseWallMs,
                elapsedRealtimeMs = baseElapsedMs,
                bootCount = baseBootCount
            )
        ) as SessionBridgeOutcome.CanonicalResult).outcome as SessionTransitionOutcome.Success).session

        val jumpedWall = baseWallMs - 60_000L
        val wallEval = SessionDeadlineEvaluator.evaluate(sWall, jumpedWall, baseElapsedMs + 1_000L, baseBootCount)
        assertTrue(wallEval is DeadlineEvaluationResult.ExpiredTimeout)

        val supWall = (activeBridge.onSupersede(
            BridgeTerminalRequest(
                sessionId = sWall.sessionId,
                expectedVersion = sWall.sessionVersion,
                expectedState = sWall.sessionState,
                expectedAdmissionKey = sWall.admissionKey,
                expectedGeneration = sWall.generation,
                expectedRevision = sWall.revision,
                nowWallClockMs = jumpedWall,
                elapsedRealtimeMs = baseElapsedMs + 1_000L,
                bootCount = baseBootCount
            )
        ) as SessionBridgeOutcome.CanonicalResult).outcome as SessionTransitionOutcome.Success
        assertEquals(AlarmSessionState.COMPLETED.name, supWall.session.sessionState)
        assertEquals("ABSOLUTE_TIMEOUT", supWall.session.terminalReason)

        // 2. Monotonic clock backward glitch (currentElapsedRealtimeMs < createdElapsedRealtimeMs, >= 0)
        val alarmMonoGlitch = saveTestAlarm(alarmId = 97_012L, nextTriggerTime = baseWallMs, repeating = false)
        val sMono = ((activeBridge.onStart(
            BridgeStartRequest(
                alarm = alarmMonoGlitch,
                settings = AppSettings(autoSilenceMinutes = 10),
                effectiveNormalAutoSilenceMinutes = 10,
                fireId = "fire_d06_mono",
                canonicalBaseTriggerMs = baseWallMs,
                scheduledTargetEpochMs = baseWallMs,
                nowWallClockMs = baseWallMs,
                elapsedRealtimeMs = baseElapsedMs,
                bootCount = baseBootCount
            )
        ) as SessionBridgeOutcome.CanonicalResult).outcome as SessionTransitionOutcome.Success).session

        val glitchedElapsed = baseElapsedMs - 10_000L
        val monoEval = SessionDeadlineEvaluator.evaluate(sMono, baseWallMs + 1_000L, glitchedElapsed, baseBootCount)
        assertTrue(monoEval is DeadlineEvaluationResult.ExpiredTimeout)

        val supMono = (activeBridge.onSupersede(
            BridgeTerminalRequest(
                sessionId = sMono.sessionId,
                expectedVersion = sMono.sessionVersion,
                expectedState = sMono.sessionState,
                expectedAdmissionKey = sMono.admissionKey,
                expectedGeneration = sMono.generation,
                expectedRevision = sMono.revision,
                nowWallClockMs = baseWallMs + 1_000L,
                elapsedRealtimeMs = glitchedElapsed,
                bootCount = baseBootCount
            )
        ) as SessionBridgeOutcome.CanonicalResult).outcome as SessionTransitionOutcome.Success
        assertEquals(AlarmSessionState.COMPLETED.name, supMono.session.sessionState)
        assertEquals("ABSOLUTE_TIMEOUT", supMono.session.terminalReason)
    }

    // D07: expired SNOOZED A -> ABSOLUTE_TIMEOUT + exact token cleanup while Legacy R preserved
    @Test
    fun D07_expiredSnoozedSessionTerminatesAsAbsoluteTimeoutWithExactTokenCleanup() = runBlocking {
        val t1 = baseWallMs
        val snoozeAt = t1 + 300_000L
        val t2 = t1 + fiveHoursMs + 60_000L
        val calculator = mockk<NextAlarmCalculator>(relaxed = true).apply {
            every { calculate(any(), any()) } returns t2
        }
        val alarm = saveTestAlarm(alarmId = 97_013L, generation = 1, nextTriggerTime = t2, repeating = true)
        val fireId1 = AlarmFireDismissContract.fireId(alarm.id, t1)
        val scheduler = buildRealScheduler(calculator = calculator)
        assertTrue(scheduler.schedule(alarm, requestWidgetUpdate = false).isArmed)

        val (c1, s1) = buildService(schedulerOverride = scheduler)
        val session1Id: String
        val snoozeToken: String
        try {
            val l1 = CompletableDeferred<Unit>()
            s1.testStartAlarmCompletionLatch = l1
            s1.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarm.id, t1, fireId1, expectedGeneration = alarm.generation),
                0, 1
            )
            awaitLatch(l1)
            session1Id = sessionRepository.getActiveSessionsForAlarm(alarm.id).single().sessionId

            val lSnooze = CompletableDeferred<Unit>()
            s1.testOnSnoozeActionCompletionLatch = lSnooze
            s1.onStartCommand(
                AlarmFireDismissContract.snoozeServiceIntent(context, alarm.id, t1, fireId1, snoozeAtMillis = snoozeAt),
                0, 2
            )
            awaitLatch(lSnooze)
            snoozeToken = issuedOccurrenceDao.getOccurrencesByAlarmAndScheduledAt(alarm.id, snoozeAt).single().issueToken
            assertEquals(2, shadowAlarmManager().scheduledAlarms.size)
        } finally {
            c1.destroy()
        }

        AlarmService.clearUiGuardsForTesting()
        val (c2, s2) = buildService(
            schedulerOverride = scheduler,
            clockAndBoot = Triple(t2, baseElapsedMs + fiveHoursMs + 60_000L, baseBootCount)
        )
        try {
            val l2 = CompletableDeferred<Unit>()
            s2.testStartAlarmCompletionLatch = l2
            s2.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarm.id, t2, expectedGeneration = alarm.generation),
                0, 3
            )
            awaitLatch(l2)

            val s1After = sessionRepository.getSessionById(session1Id)!!
            assertEquals(AlarmSessionState.COMPLETED.name, s1After.sessionState)
            assertEquals("ABSOLUTE_TIMEOUT", s1After.terminalReason)
            assertEquals(0L, s1After.refireEpochMs)
            assertEquals(IssuedOccurrence.STATUS_REVOKED, issuedOccurrenceDao.getOccurrence(snoozeToken)?.status)
            assertEquals(1, shadowAlarmManager().scheduledAlarms.size)
            assertNull(shadowOf(shadowAlarmManager().scheduledAlarms.single().operation).savedIntent.data)

            val activeB = sessionRepository.getActiveSessionsForAlarm(alarm.id).single()
            assertNotEquals(session1Id, activeB.sessionId)
            assertEquals(AlarmSessionState.FIRING.name, activeB.sessionState)
        } finally {
            c2.destroy()
        }
    }

    // D08: expired A + CAS conflict -> preserve A & S, reject B
    @Test
    fun D08_expiredSessionPlusCasConflictPreservesAAndSnoozeToken() = runBlocking {
        val t1 = baseWallMs
        val snoozeAt = t1 + 300_000L
        val t2 = t1 + twentyFourHoursMs
        val alarm = saveTestAlarm(alarmId = 97_014L, generation = 2, nextTriggerTime = t1, repeating = true)
        val fireId1 = AlarmFireDismissContract.fireId(alarm.id, t1)
        val scheduler = buildRealScheduler()

        val (c1, s1) = buildService(schedulerOverride = scheduler)
        val session1Id: String
        val snoozeToken: String
        try {
            val l1 = CompletableDeferred<Unit>()
            s1.testStartAlarmCompletionLatch = l1
            s1.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarm.id, t1, fireId1, expectedGeneration = alarm.generation),
                0, 1
            )
            awaitLatch(l1)
            session1Id = sessionRepository.getActiveSessionsForAlarm(alarm.id).single().sessionId

            val lSnooze = CompletableDeferred<Unit>()
            s1.testOnSnoozeActionCompletionLatch = lSnooze
            s1.onStartCommand(
                AlarmFireDismissContract.snoozeServiceIntent(context, alarm.id, t1, fireId1, snoozeAtMillis = snoozeAt),
                0, 2
            )
            awaitLatch(lSnooze)
            snoozeToken = issuedOccurrenceDao.getOccurrencesByAlarmAndScheduledAt(alarm.id, snoozeAt).single().issueToken
        } finally {
            c1.destroy()
        }

        AlarmService.clearUiGuardsForTesting()
        val (c2, s2) = buildService(
            schedulerOverride = scheduler,
            clockAndBoot = Triple(t2, baseElapsedMs + twentyFourHoursMs, baseBootCount)
        )
        setFieldIfPresent(s2, "testBeforeBridgeSupersedeHook", suspend {
            db.openHelper.writableDatabase.execSQL(
                "UPDATE alarm_sessions SET sessionVersion = sessionVersion + 1 WHERE sessionId = ?",
                arrayOf(session1Id)
            )
        })
        try {
            val l2 = CompletableDeferred<Unit>()
            s2.testStartAlarmCompletionLatch = l2
            s2.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarm.id, t2, expectedGeneration = alarm.generation),
                0, 3
            )
            awaitLatch(l2)

            assertEquals(1, countTableRows("alarm_sessions"))
            val s1After = sessionRepository.getSessionById(session1Id)!!
            assertEquals(AlarmSessionState.SNOOZED.name, s1After.sessionState)
            assertNull(s1After.terminalReason)
            assertEquals(1, shadowAlarmManager().scheduledAlarms.size)
            assertEquals(IssuedOccurrence.STATUS_ISSUED, issuedOccurrenceDao.getOccurrence(snoozeToken)?.status)
            assertFalse(s2.testAudioStarted.get())
            assertTrue(shadowOf(s2).isStoppedBySelf)
        } finally {
            setFieldIfPresent(s2, "testBeforeBridgeSupersedeHook", null)
            c2.destroy()
        }
    }

    // D09: expired A + post-CAS OS cancel failure -> A = ABSOLUTE_TIMEOUT + recovery witness + Terminal Fence
    @Test
    fun D09_expiredSessionPostCasOsCancelFailurePreservesRecoveryWitnessAndTerminalFence() = runBlocking {
        val t1 = baseWallMs
        val snoozeAt = t1 + 300_000L
        val t2 = t1 + fiveHoursMs + 60_000L
        val calculator = mockk<NextAlarmCalculator>(relaxed = true).apply {
            every { calculate(any(), any()) } returns t2
        }
        val alarm = saveTestAlarm(alarmId = 97_015L, generation = 3, nextTriggerTime = t2, repeating = true)
        val fireId1 = AlarmFireDismissContract.fireId(alarm.id, t1)
        val scheduler = buildRealScheduler(calculator = calculator)
        assertTrue(scheduler.schedule(alarm, requestWidgetUpdate = false).isArmed)

        val (c1, s1) = buildService(schedulerOverride = scheduler)
        val session1Id: String
        val snoozeToken: String
        try {
            val l1 = CompletableDeferred<Unit>()
            s1.testStartAlarmCompletionLatch = l1
            s1.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarm.id, t1, fireId1, expectedGeneration = alarm.generation),
                0, 1
            )
            awaitLatch(l1)
            session1Id = sessionRepository.getActiveSessionsForAlarm(alarm.id).single().sessionId

            val lSnooze = CompletableDeferred<Unit>()
            s1.testOnSnoozeActionCompletionLatch = lSnooze
            s1.onStartCommand(
                AlarmFireDismissContract.snoozeServiceIntent(context, alarm.id, t1, fireId1, snoozeAtMillis = snoozeAt),
                0, 2
            )
            awaitLatch(lSnooze)
            snoozeToken = issuedOccurrenceDao.getOccurrencesByAlarmAndScheduledAt(alarm.id, snoozeAt).single().issueToken
            assertEquals(2, shadowAlarmManager().scheduledAlarms.size)
        } finally {
            c1.destroy()
        }

        scheduler.testCanonicalSnoozeOsCancelException = { RuntimeException("IPC_CANCEL_FAILED_D09") }
        AlarmService.clearUiGuardsForTesting()
        val (c2, s2) = buildService(
            schedulerOverride = scheduler,
            clockAndBoot = Triple(t2, baseElapsedMs + fiveHoursMs + 60_000L, baseBootCount)
        )
        try {
            val l2 = CompletableDeferred<Unit>()
            s2.testStartAlarmCompletionLatch = l2
            s2.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarm.id, t2, expectedGeneration = alarm.generation),
                0, 3
            )
            awaitLatch(l2)

            val s1After = sessionRepository.getSessionById(session1Id)!!
            assertEquals(AlarmSessionState.COMPLETED.name, s1After.sessionState)
            assertEquals("ABSOLUTE_TIMEOUT", s1After.terminalReason)

            val occ = issuedOccurrenceDao.getOccurrence(snoozeToken)!!
            assertEquals(IssuedOccurrence.STATUS_ISSUED, occ.status)
            val intent = durableIntentDao.getIntentByToken(snoozeToken)!!
            assertEquals(session1Id, intent.incarnationId)
            assertTrue(
                incidentRepository.getRecent(20).any {
                    it.alarmId == alarm.id &&
                        it.fireId == "alarm-${alarm.id}-$snoozeToken" &&
                        it.reasonCode == "SUPERSEDE_SNOOZE_CANCEL_UNCERTAIN"
                }
            )

            val s2Active = sessionRepository.getActiveSessionsForAlarm(alarm.id).single()
            assertEquals(AlarmSessionState.FIRING.name, s2Active.sessionState)
            assertTrue(s2.testAudioStarted.get())

            // P5-C sweeper later cancels exact S without touching Legacy R
            scheduler.testCanonicalSnoozeOsCancelException = null
            val p5cRecovery = scheduler.cancelCanonicalSnoozeTokenized(
                bridgeAuthority = activeAuthority,
                alarmId = occ.alarmId,
                snoozeIssueToken = occ.issueToken,
                expectedAlarmGeneration = occ.alarmGeneration,
                expectedSessionRevision = occ.scheduleRevision.toInt(),
                expectedScheduledAt = occ.scheduledAt
            )
            assertTrue(p5cRecovery is CanonicalSnoozeCancelOutcome.CancelledAndRevoked)
            assertEquals(IssuedOccurrence.STATUS_REVOKED, issuedOccurrenceDao.getOccurrence(snoozeToken)?.status)
            assertEquals(1, shadowAlarmManager().scheduledAlarms.size)
            assertNull(shadowOf(shadowAlarmManager().scheduledAlarms.single().operation).savedIntent.data)
        } finally {
            scheduler.testCanonicalSnoozeOsCancelException = null
            c2.destroy()
        }
    }

    // D10: legitimate repeating B after +24h -> ADMIT with fresh deadline while A becomes ABSOLUTE_TIMEOUT
    @Test
    fun D10_repeatingOccurrenceAfter24hAdmitsWithFreshDeadline() = runBlocking {
        val t1 = baseWallMs
        val snoozeAt = t1 + 300_000L
        val t2 = t1 + twentyFourHoursMs
        val t3 = t2 + twentyFourHoursMs
        val calculator = mockk<NextAlarmCalculator>(relaxed = true).apply {
            every { calculate(any(), any()) } returns t3
        }
        val alarm = saveTestAlarm(alarmId = 97_016L, generation = 1, nextTriggerTime = t2, repeating = true)
        val fireId1 = AlarmFireDismissContract.fireId(alarm.id, t1)
        val scheduler = buildRealScheduler(calculator = calculator)
        assertTrue(scheduler.schedule(alarm, requestWidgetUpdate = false).isArmed)

        val (c1, s1) = buildService(schedulerOverride = scheduler)
        val session1Id: String
        val session1Deadline: Long
        try {
            val l1 = CompletableDeferred<Unit>()
            s1.testStartAlarmCompletionLatch = l1
            s1.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarm.id, t1, fireId1, expectedGeneration = alarm.generation),
                0, 1
            )
            awaitLatch(l1)
            val s1Init = sessionRepository.getActiveSessionsForAlarm(alarm.id).single()
            session1Id = s1Init.sessionId
            session1Deadline = s1Init.absoluteDeadlineEpochMs

            val lSnooze = CompletableDeferred<Unit>()
            s1.testOnSnoozeActionCompletionLatch = lSnooze
            s1.onStartCommand(
                AlarmFireDismissContract.snoozeServiceIntent(context, alarm.id, t1, fireId1, snoozeAtMillis = snoozeAt),
                0, 2
            )
            awaitLatch(lSnooze)
        } finally {
            c1.destroy()
        }

        AlarmService.clearUiGuardsForTesting()
        val (c2, s2) = buildService(
            schedulerOverride = scheduler,
            clockAndBoot = Triple(t2, baseElapsedMs + twentyFourHoursMs, baseBootCount)
        )
        try {
            val l2 = CompletableDeferred<Unit>()
            s2.testStartAlarmCompletionLatch = l2
            s2.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarm.id, t2, expectedGeneration = alarm.generation),
                0, 3
            )
            awaitLatch(l2)

            val s1After = sessionRepository.getSessionById(session1Id)!!
            assertEquals(AlarmSessionState.COMPLETED.name, s1After.sessionState)
            assertEquals("ABSOLUTE_TIMEOUT", s1After.terminalReason)
            assertEquals(session1Deadline, s1After.absoluteDeadlineEpochMs)

            val s2Active = sessionRepository.getActiveSessionsForAlarm(alarm.id).single()
            assertNotEquals(session1Id, s2Active.sessionId)
            assertEquals(AlarmSessionState.FIRING.name, s2Active.sessionState)
            assertEquals(t2, s2Active.canonicalBaseTriggerMs)
            assertEquals(0, s2Active.snoozeCount)
            assertEquals(t2 + fiveHoursMs, s2Active.absoluteDeadlineEpochMs)
            assertTrue(s2.testAudioStarted.get())

            // Verify fresh B deadline allows B to snooze normally right after admission
            val bSnoozeAt = t2 + 300_000L
            val lBSnooze = CompletableDeferred<Unit>()
            s2.testOnSnoozeActionCompletionLatch = lBSnooze
            s2.onStartCommand(
                AlarmFireDismissContract.snoozeServiceIntent(context, alarm.id, t2, snoozeAtMillis = bSnoozeAt),
                0, 4
            )
            awaitLatch(lBSnooze)
            val s2Snoozed = sessionRepository.getSessionById(s2Active.sessionId)!!
            assertEquals(AlarmSessionState.SNOOZED.name, s2Snoozed.sessionState)
            assertEquals(1, s2Snoozed.snoozeCount)
        } finally {
            c2.destroy()
        }
    }

    // D11: active A normal preemption (<5h, <24h, same bootCount) -> SUPERSEDED
    @Test
    fun D11_activeNonExpiredNormalPreemptionTerminatesAsSuperseded() = runBlocking {
        val t1 = baseWallMs
        val snoozeAt = t1 + 300_000L
        val t2 = t1 + 600_000L
        val alarm = saveTestAlarm(alarmId = 97_017L, generation = 1, nextTriggerTime = t1, repeating = true)
        val fireId1 = AlarmFireDismissContract.fireId(alarm.id, t1)
        val scheduler = buildRealScheduler()

        val (c1, s1) = buildService(schedulerOverride = scheduler)
        val session1Id: String
        val snoozeToken: String
        try {
            val l1 = CompletableDeferred<Unit>()
            s1.testStartAlarmCompletionLatch = l1
            s1.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarm.id, t1, fireId1, expectedGeneration = alarm.generation),
                0, 1
            )
            awaitLatch(l1)
            session1Id = sessionRepository.getActiveSessionsForAlarm(alarm.id).single().sessionId

            val lSnooze = CompletableDeferred<Unit>()
            s1.testOnSnoozeActionCompletionLatch = lSnooze
            s1.onStartCommand(
                AlarmFireDismissContract.snoozeServiceIntent(context, alarm.id, t1, fireId1, snoozeAtMillis = snoozeAt),
                0, 2
            )
            awaitLatch(lSnooze)
            snoozeToken = issuedOccurrenceDao.getOccurrencesByAlarmAndScheduledAt(alarm.id, snoozeAt).single().issueToken
        } finally {
            c1.destroy()
        }

        AlarmService.clearUiGuardsForTesting()
        val (c2, s2) = buildService(
            schedulerOverride = scheduler,
            clockAndBoot = Triple(t2, baseElapsedMs + 600_000L, baseBootCount)
        )
        try {
            val l2 = CompletableDeferred<Unit>()
            s2.testStartAlarmCompletionLatch = l2
            s2.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarm.id, t2, expectedGeneration = alarm.generation),
                0, 3
            )
            awaitLatch(l2)

            val s1After = sessionRepository.getSessionById(session1Id)!!
            assertEquals(AlarmSessionState.COMPLETED.name, s1After.sessionState)
            assertEquals("SUPERSEDED", s1After.terminalReason)
            assertEquals(IssuedOccurrence.STATUS_REVOKED, issuedOccurrenceDao.getOccurrence(snoozeToken)?.status)

            val s2Active = sessionRepository.getActiveSessionsForAlarm(alarm.id).single()
            assertEquals(AlarmSessionState.FIRING.name, s2Active.sessionState)
            assertTrue(s2.testAudioStarted.get())
        } finally {
            c2.destroy()
        }
    }

    // D12: Production OFF parity (0 canonical writes, inactive bridge even after >=5h/+24h)
    @Test
    fun D12_productionOffParityWritesZeroCanonicalRowsAndReturnsInactiveBridge() = runBlocking {
        assertFalse(sessionEntryPoint.sessionRuntimeBridgeAuthority().isBridgeActive())
        assertEquals(ProductionSchedulingRoute.LEGACY_ONLY, ProductionSchedulingRouteAuthority().currentRoute)
        assertFalse(SharedOutputAuthorityGate(bootCount = baseBootCount, processSessionToken = "prod-d12").isEnabled)

        val prodBridge = sessionEntryPoint.alarmSessionRuntimeBridge()
        assertFalse(prodBridge.isBridgeActive())
        assertEquals(
            SessionBridgeOutcome.InactiveBridge,
            prodBridge.onSupersede(
                BridgeTerminalRequest(
                    sessionId = "nonexistent-session",
                    expectedVersion = 1L,
                    expectedState = AlarmSessionState.FIRING.name,
                    expectedAdmissionKey = "adm-1",
                    expectedGeneration = 1,
                    expectedRevision = 1,
                    nowWallClockMs = baseWallMs + twentyFourHoursMs,
                    elapsedRealtimeMs = baseElapsedMs + twentyFourHoursMs,
                    bootCount = baseBootCount
                )
            )
        )

        val t1 = baseWallMs
        val t2 = t1 + twentyFourHoursMs
        val alarmA = saveTestAlarm(alarmId = 97_018L, nextTriggerTime = t1, repeating = false)
        val alarmB = saveTestAlarm(alarmId = 97_019L, nextTriggerTime = t2, repeating = false)

        val (controller, service) = buildService(useActiveBridgeHooks = false)
        try {
            val lA = CompletableDeferred<Unit>()
            service.testStartAlarmCompletionLatch = lA
            service.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarmA.id, t1, expectedGeneration = alarmA.generation),
                0, 1
            )
            awaitLatch(lA)

            val lB = CompletableDeferred<Unit>()
            service.testStartAlarmCompletionLatch = lB
            service.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarmB.id, t2, expectedGeneration = alarmB.generation),
                0, 2
            )
            awaitLatch(lB)

            assertEquals(0, countTableRows("alarm_sessions"))
            assertEquals(0, countTableRows("alarm_admission_tombstones"))
            assertEquals(alarmB.id, AlarmService.activeAlarm.get()?.alarmId)
            assertTrue(service.testAudioStarted.get())
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun T01_liveAutoEndWorkerCompletesOnMain() = runBlocking {
        val alarm = saveTestAlarm(
            alarmId = 97_101L,
            nextTriggerTime = baseWallMs,
            repeating = false
        )

        val clock =
            java.util.concurrent.atomic.AtomicReference(
                Triple(
                    baseWallMs,
                    baseElapsedMs,
                    baseBootCount
                )
            )

        val (controller, service) =
            buildService(useActiveBridgeHooks = true)

        val audioStartHookReached =
            CompletableDeferred<Unit>()

        val timeoutBoundaryReached =
            CompletableDeferred<Boolean>()

        val teardownBoundaryReached =
            CompletableDeferred<
                Triple<Boolean, Boolean, Boolean>
            >()

        val admittedSessionId =
            CompletableDeferred<String>()

        try {
            setFieldIfPresent(
                service,
                "testClockAndBootProvider",
                { clock.get() }
            )

            service.testBeforeAudioStartHook = {
                val session =
                    sessionRepository
                        .getActiveSessionsForAlarm(alarm.id)
                        .single()

                assertEquals(
                    "FIRING",
                    session.sessionState
                )

                assertEquals(
                    "RUNNING",
                    session.fgTimerState
                )

                assertEquals(
                    baseBootCount,
                    session.fgSegmentBootCount
                )

                assertTrue(
                    session.fgSegmentStartElapsedMs >= 0L
                )

                val snapshot =
                    com.squareup.moshi.Moshi.Builder()
                        .build()
                        .adapter(
                            com.sysadmindoc.alarmclock
                                .data.local.entity
                                .AlarmConfigurationSnapshot::class.java
                        )
                        .fromJson(
                            session.configurationSnapshotJson
                        )

                val actualSnapshot =
                    checkNotNull(snapshot)

                assertEquals(
                    "Existing fixture AutoEnd budget MUST be 10 minutes",
                    10,
                    actualSnapshot.autoSilenceMinutes
                )

                val budgetMs =
                    actualSnapshot.autoSilenceMinutes.toLong() *
                        60_000L

                val consumedMs =
                    session.fgAccumulatedElapsedMs

                assertTrue(consumedMs >= 0L)
                assertTrue(consumedMs < budgetMs)

                val targetElapsed =
                    session.fgSegmentStartElapsedMs +
                        (budgetMs - consumedMs)

                val priorClock = clock.get()

                assertTrue(
                    targetElapsed >= priorClock.second
                )

                val delta =
                    targetElapsed - priorClock.second

                clock.set(
                    Triple(
                        priorClock.first + delta,
                        targetElapsed,
                        priorClock.third
                    )
                )

                println(
                    "ACX_E22: CLOCK_ADVANCED" +
                        " budgetMs=$budgetMs" +
                        " consumedMs=$consumedMs" +
                        " targetElapsed=$targetElapsed" +
                        " delta=$delta"
                )

                admittedSessionId.complete(
                    session.sessionId
                )

                audioStartHookReached.complete(Unit)
            }

            service.testOnBridgeBoundaryChecked =
                { action, active ->
                    if (
                        action == BridgeAction.AUTO_END_TIMEOUT &&
                        active
                    ) {
                        val isMain =
                            android.os.Looper.myLooper() ==
                                android.os.Looper.getMainLooper()

                        println(
                            "ACX_E22: LIVE_TIMEOUT_BOUNDARY" +
                                " thread=${Thread.currentThread().name}" +
                                " isMain=$isMain"
                        )

                        timeoutBoundaryReached.complete(
                            isMain
                        )
                    }
                }

            service.testBeforeLifoPromotionHook = {
                val isMain =
                    android.os.Looper.myLooper() ==
                        android.os.Looper.getMainLooper()

                val audioStarted =
                    service.testAudioStarted.get()

                val vibrationStarted =
                    service.testVibrationStarted.get()

                println(
                    "ACX_E22: TEARDOWN_BOUNDARY" +
                        " isMain=$isMain" +
                        " audioStarted=$audioStarted" +
                        " vibrationStarted=$vibrationStarted"
                )

                teardownBoundaryReached.complete(
                    Triple(
                        isMain,
                        audioStarted,
                        vibrationStarted
                    )
                )
            }

            val startLatch =
                CompletableDeferred<Unit>()

            service.testStartAlarmCompletionLatch =
                startLatch

            service.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(
                    context,
                    alarm.id,
                    baseWallMs,
                    expectedGeneration = alarm.generation
                ),
                0,
                1
            )

            awaitLatch(startLatch)

            assertTrue(
                "Audio start hook MUST be reached",
                audioStartHookReached.isCompleted
            )

            kotlinx.coroutines.withTimeout(10_000L) {
                while (
                    !timeoutBoundaryReached.isCompleted ||
                    !teardownBoundaryReached.isCompleted
                ) {
                    org.robolectric.shadows.ShadowLooper
                        .idleMainLooper()

                    kotlinx.coroutines.delay(10L)
                }
            }

            assertTrue(
                "Actual live timeout boundary MUST be reached",
                timeoutBoundaryReached.isCompleted
            )

            assertTrue(
                "Actual teardown boundary MUST be reached",
                teardownBoundaryReached.isCompleted
            )

            assertFalse(
                "Live timeout must originate on worker",
                timeoutBoundaryReached.await()
            )

            val teardown =
                teardownBoundaryReached.await()

            assertTrue(
                "Timeout teardown must reach promotion on Main",
                teardown.first
            )

            assertFalse(
                "Old audio must stop before promotion",
                teardown.second
            )

            assertFalse(
                "Old vibration must stop before promotion",
                teardown.third
            )

            val completedSession =
                checkNotNull(
                    sessionRepository.getSessionById(
                        admittedSessionId.await()
                    )
                )

            assertEquals(
                "COMPLETED",
                completedSession.sessionState
            )

            val actualReason =
                completedSession.terminalReason

            assertEquals(
                "AUTO_END",
                actualReason
            )

            println(
                "ACX_E22: TERMINAL_READBACK" +
                    " sessionId=${completedSession.sessionId}" +
                    " state=${completedSession.sessionState}" +
                    " reason=$actualReason"
            )

        } finally {
            controller.destroy()
        }
    }

    @Test
    fun T02_liveAbsoluteTimeoutWorkerCompletesOnMain() = runBlocking {
        val alarm = saveTestAlarm(
            alarmId = 97_102L,
            nextTriggerTime = baseWallMs,
            repeating = false
        )

        val clock =
            java.util.concurrent.atomic.AtomicReference(
                Triple(
                    baseWallMs,
                    baseElapsedMs,
                    baseBootCount
                )
            )

        val prefs = buildPreferencesMock(
            autoSilenceMinutes = 0
        )

        val (controller, service) =
            buildService(
                useActiveBridgeHooks = true,
                prefsOverride = prefs,
                schedulerOverride = buildRealScheduler(
                    prefs = prefs
                )
            )

        val audioStartHookReached =
            CompletableDeferred<Unit>()

        val timeoutBoundaryReached =
            CompletableDeferred<Boolean>()

        val teardownBoundaryReached =
            CompletableDeferred<
                Triple<Boolean, Boolean, Boolean>
            >()

        val admittedSessionId =
            CompletableDeferred<String>()

        val unexpectedAutoEndReached =
            java.util.concurrent.atomic.AtomicBoolean(false)

        try {
            setFieldIfPresent(
                service,
                "testClockAndBootProvider",
                { clock.get() }
            )

            service.testBeforeAudioStartHook = {
                val session =
                    sessionRepository
                        .getActiveSessionsForAlarm(alarm.id)
                        .single()

                assertEquals(
                    "FIRING",
                    session.sessionState
                )

                assertEquals(
                    "RUNNING",
                    session.fgTimerState
                )

                assertEquals(
                    baseBootCount,
                    session.fgSegmentBootCount
                )

                assertTrue(
                    session.fgSegmentStartElapsedMs >= 0L
                )

                val snapshot =
                    com.squareup.moshi.Moshi.Builder()
                        .build()
                        .adapter(
                            com.sysadmindoc.alarmclock
                                .data.local.entity
                                .AlarmConfigurationSnapshot::class.java
                        )
                        .fromJson(
                            session.configurationSnapshotJson
                        )

                val actualSnapshot =
                    checkNotNull(snapshot)

                assertEquals(
                    "AutoEnd MUST be disabled for Absolute Timeout test",
                    0,
                    actualSnapshot.autoSilenceMinutes
                )

                val priorClock = clock.get()

                val absoluteBudgetMs = 18_000_000L

                assertEquals(
                    baseBootCount,
                    session.bootCount
                )

                assertTrue(
                    session.createdElapsedRealtimeMs >= 0L
                )

                assertTrue(
                    session.absoluteDeadlineEpochMs > priorClock.first
                )

                val elapsedDeadline =
                    session.createdElapsedRealtimeMs + absoluteBudgetMs

                val remainingElapsed =
                    elapsedDeadline - priorClock.second

                val remainingWall =
                    session.absoluteDeadlineEpochMs - priorClock.first

                assertTrue(remainingElapsed > 0L)
                assertTrue(remainingWall > 0L)

                assertEquals(
                    "Same-boot fixture deadlines MUST agree",
                    remainingElapsed,
                    remainingWall
                )

                val delta =
                    minOf(remainingElapsed, remainingWall)

                clock.set(
                    Triple(
                        priorClock.first + delta,
                        priorClock.second + delta,
                        priorClock.third
                    )
                )

                println(
                    "ACX_E24: CLOCK_ADVANCED" +
                        " absoluteBudgetMs=$absoluteBudgetMs" +
                        " remainingElapsed=$remainingElapsed" +
                        " remainingWall=$remainingWall" +
                        " delta=$delta" +
                        " autoEndMinutes=${actualSnapshot.autoSilenceMinutes}"
                )

                admittedSessionId.complete(
                    session.sessionId
                )

                audioStartHookReached.complete(Unit)
            }

            service.testOnBridgeBoundaryChecked =
                { action, active ->
                    if (
                        action == BridgeAction.AUTO_END_TIMEOUT &&
                        active
                    ) {
                        unexpectedAutoEndReached.set(true)
                    }

                    if (
                        action == BridgeAction.ABSOLUTE_TIMEOUT &&
                        active
                    ) {
                        val isMain =
                            android.os.Looper.myLooper() ==
                                android.os.Looper.getMainLooper()

                        println(
                            "ACX_E24: LIVE_TIMEOUT_BOUNDARY" +
                                " thread=${Thread.currentThread().name}" +
                                " isMain=$isMain"
                        )

                        timeoutBoundaryReached.complete(
                            isMain
                        )
                    }
                }

            service.testBeforeLifoPromotionHook = {
                val isMain =
                    android.os.Looper.myLooper() ==
                        android.os.Looper.getMainLooper()

                val audioStarted =
                    service.testAudioStarted.get()

                val vibrationStarted =
                    service.testVibrationStarted.get()

                println(
                    "ACX_E24: TEARDOWN_BOUNDARY" +
                        " isMain=$isMain" +
                        " audioStarted=$audioStarted" +
                        " vibrationStarted=$vibrationStarted"
                )

                teardownBoundaryReached.complete(
                    Triple(
                        isMain,
                        audioStarted,
                        vibrationStarted
                    )
                )
            }

            val startLatch =
                CompletableDeferred<Unit>()

            service.testStartAlarmCompletionLatch =
                startLatch

            service.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(
                    context,
                    alarm.id,
                    baseWallMs,
                    expectedGeneration = alarm.generation
                ),
                0,
                1
            )

            awaitLatch(startLatch)

            assertTrue(
                "Audio start hook MUST be reached",
                audioStartHookReached.isCompleted
            )

            kotlinx.coroutines.withTimeout(10_000L) {
                while (
                    !timeoutBoundaryReached.isCompleted ||
                    !teardownBoundaryReached.isCompleted
                ) {
                    org.robolectric.shadows.ShadowLooper
                        .idleMainLooper()

                    kotlinx.coroutines.delay(10L)
                }
            }

            assertTrue(
                "Actual live timeout boundary MUST be reached",
                timeoutBoundaryReached.isCompleted
            )

            assertTrue(
                "Actual teardown boundary MUST be reached",
                teardownBoundaryReached.isCompleted
            )

            assertFalse(
                "AutoEnd MUST NOT fire in Absolute Timeout test",
                unexpectedAutoEndReached.get()
            )

            assertFalse(
                "Live timeout must originate on worker",
                timeoutBoundaryReached.await()
            )

            val teardown =
                teardownBoundaryReached.await()

            assertTrue(
                "Timeout teardown must reach promotion on Main",
                teardown.first
            )

            assertFalse(
                "Old audio must stop before promotion",
                teardown.second
            )

            assertFalse(
                "Old vibration must stop before promotion",
                teardown.third
            )

            val completedSession =
                checkNotNull(
                    sessionRepository.getSessionById(
                        admittedSessionId.await()
                    )
                )

            assertEquals(
                "COMPLETED",
                completedSession.sessionState
            )

            val actualReason =
                completedSession.terminalReason

            assertEquals(
                "ABSOLUTE_TIMEOUT",
                actualReason
            )

            println(
                "ACX_E24: TERMINAL_READBACK" +
                    " sessionId=${completedSession.sessionId}" +
                    " state=${completedSession.sessionState}" +
                    " reason=$actualReason"
            )

        } finally {
            controller.destroy()
        }
    }

    @Test
    fun T03_timeoutTeardownCompletesBeforeSuccessorPromotion() = runBlocking {
        val alarmA = saveTestAlarm(
            alarmId = 97_103L,
            nextTriggerTime = baseWallMs,
            repeating = false
        )

        val alarmB = saveTestAlarm(
            alarmId = 97_104L,
            nextTriggerTime = baseWallMs + 1000L,
            repeating = false
        )

        val clock =
            java.util.concurrent.atomic.AtomicReference(
                Triple(
                    baseWallMs,
                    baseElapsedMs,
                    baseBootCount
                )
            )

        val (controller, service) =
            buildService(useActiveBridgeHooks = true)

        val startLatchA = CompletableDeferred<Unit>()
        val startLatchB = CompletableDeferred<Unit>()

        val bTimeoutBoundaryReached = CompletableDeferred<Boolean>()
        val teardownBoundaryReached = CompletableDeferred<Triple<Boolean, Boolean, Boolean>>()
        val aPromotionHookReached = CompletableDeferred<Unit>()

        val bAdmittedSessionId = CompletableDeferred<String>()
        val aSessionId = CompletableDeferred<String>()

        val preemptionVerified =
            CompletableDeferred<Unit>()

        val capturedBTimeoutJob =
            CompletableDeferred<kotlinx.coroutines.Job>()

        val capturedBCompletionCause =
            CompletableDeferred<Throwable?>()

        val timeoutJobField =
            AlarmService::class.java
                .getDeclaredField("autoSilenceJob")
                .apply {
                    isAccessible = true
                }

        try {
            setFieldIfPresent(
                service,
                "testClockAndBootProvider",
                { clock.get() }
            )

            // Step 1: Admit Alarm A
            service.testStartAlarmCompletionLatch = startLatchA
            service.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(
                    context,
                    alarmA.id,
                    baseWallMs,
                    expectedGeneration = alarmA.generation
                ),
                0,
                1
            )
            awaitLatch(startLatchA)

            val sessionA = checkNotNull(
                sessionRepository.getActiveSessionsForAlarm(alarmA.id).singleOrNull()
            )
            assertEquals("FIRING", sessionA.sessionState)
            assertEquals("RUNNING", sessionA.fgTimerState)
            assertNull(sessionA.terminalReason)
            aSessionId.complete(sessionA.sessionId)
            assertEquals(alarmA.id, AlarmService.activeAlarm.get()?.alarmId)

            // Step 2: Advance clock by 1 second and Admit Alarm B (Preemption)
            val priorClock1 = clock.get()
            clock.set(
                Triple(
                    priorClock1.first + 1000L,
                    priorClock1.second + 1000L,
                    priorClock1.third
                )
            )

            service.testBeforeAudioStartHook = {
                val currentActive = AlarmService.activeAlarm.get()
                if (currentActive?.alarmId == alarmB.id) {
                    val sessionB = sessionRepository.getActiveSessionsForAlarm(alarmB.id).single()

                    assertTrue(
                        "A admission must already be recorded",
                        aSessionId.isCompleted
                    )

                    val sessionAAtPreemption =
                        checkNotNull(
                            sessionRepository.getSessionById(
                                aSessionId.await()
                            )
                        )

                    assertEquals(
                        "FIRING",
                        sessionAAtPreemption.sessionState
                    )

                    assertEquals(
                        "PAUSED_BG",
                        sessionAAtPreemption.fgTimerState
                    )

                    assertNull(
                        sessionAAtPreemption.terminalReason
                    )

                    assertEquals(
                        "FIRING",
                        sessionB.sessionState
                    )

                    assertEquals(
                        "RUNNING",
                        sessionB.fgTimerState
                    )

                    assertNull(
                        sessionB.terminalReason
                    )

                    val envelopeAtPreemption =
                        checkNotNull(
                            AlarmService.activeCanonicalEnvelope.value
                        )

                    assertEquals(
                        sessionB.sessionId,
                        envelopeAtPreemption.sessionId
                    )

                    assertTrue(
                        envelopeAtPreemption.hasOperationalLease
                    )

                    assertTrue(
                        "Preemption must be verified exactly once",
                        preemptionVerified.complete(Unit)
                    )

                    println(
                        "ACX_E27: PREEMPTION_VERIFIED_BEFORE_CLOCK_ADVANCE" +
                            " aSessionId=${sessionAAtPreemption.sessionId}" +
                            " aState=${sessionAAtPreemption.sessionState}" +
                            " aFgTimer=${sessionAAtPreemption.fgTimerState}" +
                            " bSessionId=${sessionB.sessionId}" +
                            " bState=${sessionB.sessionState}" +
                            " bFgTimer=${sessionB.fgTimerState}"
                    )

                    val snapshot = com.squareup.moshi.Moshi.Builder()
                        .build()
                        .adapter(com.sysadmindoc.alarmclock.data.local.entity.AlarmConfigurationSnapshot::class.java)
                        .fromJson(sessionB.configurationSnapshotJson)

                    val actualSnapshot = checkNotNull(snapshot)
                    assertEquals(10, actualSnapshot.autoSilenceMinutes)

                    val budgetMs = 600_000L
                    val consumedMs = sessionB.fgAccumulatedElapsedMs
                    val targetElapsed = sessionB.fgSegmentStartElapsedMs + (budgetMs - consumedMs)
                    val priorClock2 = clock.get()
                    val delta = targetElapsed - priorClock2.second

                    if (delta >= 0L) {
                        clock.set(
                            Triple(
                                priorClock2.first + delta,
                                targetElapsed,
                                priorClock2.third
                            )
                        )

                        println(
                            "ACX_E25: B_CLOCK_ADVANCED" +
                                " budgetMs=$budgetMs" +
                                " consumedMs=$consumedMs" +
                                " targetElapsed=$targetElapsed" +
                                " delta=$delta"
                        )
                    }

                    bAdmittedSessionId.complete(sessionB.sessionId)
                } else if (currentActive?.alarmId == alarmA.id && bAdmittedSessionId.isCompleted) {
                    aPromotionHookReached.complete(Unit)
                }
            }

            service.testOnBridgeBoundaryChecked =
                { action, active ->
                    if (
                        action == BridgeAction.AUTO_END_TIMEOUT &&
                        active
                    ) {
                        val publishedAlarm =
                            AlarmService.activeAlarm.get()

                        val publishedEnvelope =
                            AlarmService.activeCanonicalEnvelope.value

                        assertEquals(
                            "Timeout MUST belong to alarm B",
                            alarmB.id,
                            publishedAlarm?.alarmId
                        )

                        assertTrue(
                            "B admission MUST already be recorded",
                            bAdmittedSessionId.isCompleted
                        )

                        assertNotNull(
                            "B published envelope MUST exist",
                            publishedEnvelope
                        )

                        @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
                        assertEquals(
                            "Captured timeout must belong to admitted B session",
                            bAdmittedSessionId.getCompleted(),
                            publishedEnvelope?.sessionId
                        )

                        assertTrue(
                            publishedEnvelope?.hasOperationalLease == true
                        )

                        val currentJob =
                            checkNotNull(
                                timeoutJobField.get(service)
                                    as? kotlinx.coroutines.Job
                            )

                        assertTrue(
                            "B timeout job MUST not yet be completed",
                            !currentJob.isCompleted
                        )

                        assertTrue(
                            "B timeout job MUST be captured once",
                            capturedBTimeoutJob.complete(currentJob)
                        )

                        currentJob.invokeOnCompletion { cause ->
                            capturedBCompletionCause.complete(cause)
                        }

                        println(
                            "ACX_E26: B_TIMEOUT_JOB_CAPTURED" +
                                " alarmId=${publishedAlarm?.alarmId}" +
                                " sessionId=${publishedEnvelope?.sessionId}" +
                                " jobIdentity=${System.identityHashCode(currentJob)}"
                        )

                        val isMain =
                            android.os.Looper.myLooper() ==
                                android.os.Looper.getMainLooper()

                        println(
                            "ACX_E25: B_TIMEOUT_BOUNDARY" +
                                " thread=${Thread.currentThread().name}" +
                                " isMain=$isMain"
                        )

                        bTimeoutBoundaryReached.complete(
                            isMain
                        )
                    }
                }

            service.testBeforeLifoPromotionHook = {
                val isMain = android.os.Looper.myLooper() == android.os.Looper.getMainLooper()
                val audioStarted = service.testAudioStarted.get()
                val vibrationStarted = service.testVibrationStarted.get()

                println(
                    "ACX_E25: B_TEARDOWN_BOUNDARY" +
                        " isMain=$isMain" +
                        " audioStarted=$audioStarted" +
                        " vibrationStarted=$vibrationStarted"
                )

                teardownBoundaryReached.complete(
                    Triple(isMain, audioStarted, vibrationStarted)
                )
            }

            service.testStartAlarmCompletionLatch = startLatchB
            service.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(
                    context,
                    alarmB.id,
                    baseWallMs + 1000L,
                    expectedGeneration = alarmB.generation
                ),
                0,
                2
            )
            awaitLatch(startLatchB)

            // Step 3: Verify Preemption
            // Preemption was verified before advancing
            // the clock and scheduling B's timeout.
            assertTrue(
                "Preemption MUST have been verified before timeout",
                preemptionVerified.isCompleted
            )

            preemptionVerified.await()

            // Step 4: Bounded Wait for B Timeout, Teardown, and A Promotion
            kotlinx.coroutines.withTimeout(10_000L) {
                while (
                    !bTimeoutBoundaryReached.isCompleted ||
                    !teardownBoundaryReached.isCompleted ||
                    !aPromotionHookReached.isCompleted
                ) {
                    org.robolectric.shadows.ShadowLooper.idleMainLooper()
                    kotlinx.coroutines.delay(10L)
                }
            }

            assertTrue("B timeout boundary MUST be reached", bTimeoutBoundaryReached.isCompleted)
            assertTrue("B teardown boundary MUST be reached", teardownBoundaryReached.isCompleted)
            assertTrue("A promotion hook MUST be reached", aPromotionHookReached.isCompleted)

            assertFalse("B timeout must originate on worker", bTimeoutBoundaryReached.await())

            val teardown = teardownBoundaryReached.await()
            assertTrue("B teardown must reach promotion on Main", teardown.first)
            assertFalse("B audio must stop before promotion", teardown.second)
            assertFalse("B vibration must stop before promotion", teardown.third)

            // Step 5: Readback & Successor Verification
            val completedSessionB = checkNotNull(sessionRepository.getSessionById(bAdmittedSessionId.await()))
            assertEquals("COMPLETED", completedSessionB.sessionState)
            assertEquals("AUTO_END", completedSessionB.terminalReason)

            val promotedSessionA = checkNotNull(sessionRepository.getSessionById(aSessionId.await()))
            assertEquals("FIRING", promotedSessionA.sessionState)
            assertEquals("RUNNING", promotedSessionA.fgTimerState)
            assertNull(promotedSessionA.terminalReason)

            val publishedAlarm = AlarmService.activeAlarm.get()
            val publishedEnvelope = AlarmService.activeCanonicalEnvelope.value

            assertEquals(alarmA.id, publishedAlarm?.alarmId)
            assertEquals(promotedSessionA.sessionId, publishedEnvelope?.sessionId)
            assertTrue(publishedEnvelope?.hasOperationalLease == true)

            println(
                "ACX_E25: A_PROMOTED" +
                    " sessionId=${promotedSessionA.sessionId}" +
                    " state=${promotedSessionA.sessionState}"
            )

            // Step 6: Exact B Timeout Job Completion Verification
            assertTrue(
                "B timeout job MUST have been captured at its boundary",
                capturedBTimeoutJob.isCompleted
            )

            val originalBJob =
                capturedBTimeoutJob.await()

            kotlinx.coroutines.withTimeout(10_000L) {
                while (!originalBJob.isCompleted) {
                    org.robolectric.shadows.ShadowLooper
                        .idleMainLooper()

                    kotlinx.coroutines.delay(10L)
                }
            }

            assertTrue(
                "Original B timeout job MUST be completed",
                originalBJob.isCompleted
            )

            kotlinx.coroutines.withTimeout(5_000L) {
                while (!capturedBCompletionCause.isCompleted) {
                    org.robolectric.shadows.ShadowLooper
                        .idleMainLooper()

                    kotlinx.coroutines.delay(10L)
                }
            }

            val completionCause =
                capturedBCompletionCause.await()

            if (completionCause == null) {
                assertFalse(
                    "Normally completed B job must not be cancelled",
                    originalBJob.isCancelled
                )
            } else {
                assertTrue(
                    "Old B job must not terminate with an unexpected exception: $completionCause",
                    completionCause is java.util.concurrent.CancellationException
                )

                val seenCauses =
                    java.util.Collections.newSetFromMap(
                        java.util.IdentityHashMap<Throwable, Boolean>()
                    )

                var nestedCause: Throwable? =
                    completionCause

                while (nestedCause != null) {
                    val currentCause =
                        checkNotNull(nestedCause)

                    assertTrue(
                        "Completion cause chain must not contain a cycle",
                        seenCauses.add(currentCause)
                    )

                    assertTrue(
                        "Cancellation chain must not conceal a non-cancellation failure: $currentCause",
                        currentCause is java.util.concurrent.CancellationException
                    )

                    assertTrue(
                        "Cancellation must not conceal suppressed failures",
                        currentCause.suppressed.isEmpty()
                    )

                    nestedCause = currentCause.cause
                }

                assertTrue(
                    "B job must expose cancelled state",
                    originalBJob.isCancelled
                )
            }

            println(
                "ACX_E28: B_JOB_COMPLETION_CAUSE" +
                    " completed=${originalBJob.isCompleted}" +
                    " cancelled=${originalBJob.isCancelled}" +
                    " causeType=${completionCause?.javaClass?.name ?: "NONE"}" +
                    " causeMessage=${completionCause?.message ?: "NONE"}"
            )

            org.robolectric.shadows.ShadowLooper
                .idleMainLooper()

            val promotedAJob =
                checkNotNull(
                    timeoutJobField.get(service)
                        as? kotlinx.coroutines.Job
                )

            assertTrue(
                "Promoted A job MUST differ from original B job",
                promotedAJob !== originalBJob
            )

            assertTrue(
                "Promoted A timer MUST remain active",
                promotedAJob.isActive
            )

            println(
                "ACX_E26: B_TIMEOUT_JOB_COMPLETED" +
                    " bJobIdentity=${System.identityHashCode(originalBJob)}" +
                    " aJobIdentity=${System.identityHashCode(promotedAJob)}" +
                    " bCompleted=${originalBJob.isCompleted}" +
                    " aActive=${promotedAJob.isActive}"
            )

            val postCompletionSessionA = checkNotNull(sessionRepository.getSessionById(aSessionId.await()))
            assertEquals("FIRING", postCompletionSessionA.sessionState)
            assertEquals("RUNNING", postCompletionSessionA.fgTimerState)
            assertEquals(alarmA.id, AlarmService.activeAlarm.get()?.alarmId)

            assertNull(
                postCompletionSessionA.terminalReason
            )

            val postCompletionEnvelope =
                AlarmService.activeCanonicalEnvelope.value

            assertEquals(
                postCompletionSessionA.sessionId,
                postCompletionEnvelope?.sessionId
            )

            assertEquals(
                postCompletionSessionA.sessionVersion,
                postCompletionEnvelope?.sessionVersion
            )

            assertEquals(
                postCompletionSessionA.generation,
                postCompletionEnvelope?.generation
            )

            assertEquals(
                postCompletionSessionA.revision,
                postCompletionEnvelope?.revision
            )

            assertTrue(
                postCompletionEnvelope?.hasOperationalLease == true
            )

            assertTrue(
                "Successor audio start flag MUST remain set",
                service.testAudioStarted.get()
            )

            val postCompletionSessionB =
                checkNotNull(
                    sessionRepository.getSessionById(
                        bAdmittedSessionId.await()
                    )
                )

            assertEquals(
                "COMPLETED",
                postCompletionSessionB.sessionState
            )

            assertEquals(
                "AUTO_END",
                postCompletionSessionB.terminalReason
            )

            println(
                "ACX_E26: A_POST_COMPLETION_OWNER_VERIFIED" +
                    " sessionId=${postCompletionSessionA.sessionId}" +
                    " version=${postCompletionSessionA.sessionVersion}" +
                    " ownerEpoch=${postCompletionEnvelope?.ownerLeaseEpoch}"
            )

        } finally {
            controller.destroy()
        }
    }
    private fun runDestroyRaceBoundaryTest(
        position: String,
        setupHooks: (
            service: AlarmService,
            activeBridge: AlarmSessionRuntimeBridge,
            destroyBoundaryReached: CompletableDeferred<Unit>,
            allowContinuation: CompletableDeferred<Unit>,
            destroyCompleted: CompletableDeferred<Unit>
        ) -> Unit
    ) = runBlocking {
        require(
            position in setOf(
                "PRE_ELECTION",
                "BEFORE_RECONCILE",
                "AFTER_RECONCILE_BEFORE_LEASE"
            )
        )

        val activeBridge =
            this@AlarmSessionDeadlinePrecedenceTest.activeBridge

        val alarmA = saveTestAlarm(
            alarmId = if (position == "PRE_ELECTION") 97_105L else if (position == "BEFORE_RECONCILE") 97_107L else 97_109L,
            nextTriggerTime = baseWallMs,
            repeating = false
        )

        val alarmB = saveTestAlarm(
            alarmId = if (position == "PRE_ELECTION") 97_106L else if (position == "BEFORE_RECONCILE") 97_108L else 97_110L,
            nextTriggerTime = baseWallMs + 1000L,
            repeating = false
        )

        val clock =
            java.util.concurrent.atomic.AtomicReference(
                Triple(
                    baseWallMs,
                    baseElapsedMs,
                    baseBootCount
                )
            )

        val (controller, service) =
            buildService(
                bridgeProvider = { activeBridge },
                useActiveBridgeHooks = true
            )

        val startLatchA = CompletableDeferred<Unit>()
        val startLatchB = CompletableDeferred<Unit>()

        val bTimeoutBoundaryReached = CompletableDeferred<Boolean>()
        val teardownBoundaryReached = CompletableDeferred<Triple<Boolean, Boolean, Boolean>>()
        val aPromotionHookReached = CompletableDeferred<Unit>()

        val bAdmittedSessionId = CompletableDeferred<String>()
        val aSessionId = CompletableDeferred<String>()

        val preemptionVerified = CompletableDeferred<Unit>()

        val capturedBTimeoutJob = CompletableDeferred<kotlinx.coroutines.Job>()
        val capturedBCompletionCause = CompletableDeferred<Throwable?>()

        val destroyBoundaryReached = CompletableDeferred<Unit>()
        val allowContinuation = CompletableDeferred<Unit>()
        val destroyCompleted = CompletableDeferred<Unit>()
        var controllerDestroyed = false

        val timeoutJobField =
            AlarmService::class.java
                .getDeclaredField("autoSilenceJob")
                .apply {
                    isAccessible = true
                }

        val absoluteTimeoutJobField =
            AlarmService::class.java
                .getDeclaredField("absoluteTimeoutJob")
                .apply {
                    isAccessible = true
                }

        try {
            setFieldIfPresent(
                service,
                "testClockAndBootProvider",
                { clock.get() }
            )

            // Step 1: Admit Alarm A
            service.testStartAlarmCompletionLatch = startLatchA
            service.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(
                    context,
                    alarmA.id,
                    baseWallMs,
                    expectedGeneration = alarmA.generation
                ),
                0,
                1
            )
            awaitLatch(startLatchA)

            val sessionA = checkNotNull(
                sessionRepository.getActiveSessionsForAlarm(alarmA.id).singleOrNull()
            )
            assertEquals("FIRING", sessionA.sessionState)
            assertEquals("RUNNING", sessionA.fgTimerState)
            assertNull(sessionA.terminalReason)
            aSessionId.complete(sessionA.sessionId)
            assertEquals(alarmA.id, AlarmService.activeAlarm.get()?.alarmId)

            // Step 2: Advance clock by 1 second and Admit Alarm B (Preemption)
            val priorClock1 = clock.get()
            clock.set(
                Triple(
                    priorClock1.first + 1000L,
                    priorClock1.second + 1000L,
                    priorClock1.third
                )
            )

            service.testBeforeAudioStartHook = {
                val currentActive = AlarmService.activeAlarm.get()
                if (currentActive?.alarmId == alarmB.id) {
                    val sessionB = sessionRepository.getActiveSessionsForAlarm(alarmB.id).single()

                    assertTrue(
                        "A admission must already be recorded",
                        aSessionId.isCompleted
                    )

                    val sessionAAtPreemption =
                        checkNotNull(
                            sessionRepository.getSessionById(
                                aSessionId.await()
                            )
                        )

                    assertEquals(
                        "FIRING",
                        sessionAAtPreemption.sessionState
                    )

                    assertEquals(
                        "PAUSED_BG",
                        sessionAAtPreemption.fgTimerState
                    )

                    assertNull(
                        sessionAAtPreemption.terminalReason
                    )

                    assertEquals(
                        "FIRING",
                        sessionB.sessionState
                    )

                    assertEquals(
                        "RUNNING",
                        sessionB.fgTimerState
                    )

                    assertNull(
                        sessionB.terminalReason
                    )

                    val envelopeAtPreemption =
                        checkNotNull(
                            AlarmService.activeCanonicalEnvelope.value
                        )

                    assertEquals(
                        sessionB.sessionId,
                        envelopeAtPreemption.sessionId
                    )

                    assertTrue(
                        envelopeAtPreemption.hasOperationalLease
                    )

                    assertTrue(
                        "Preemption must be verified exactly once",
                        preemptionVerified.complete(Unit)
                    )

                    println(
                        "ACX_E27: PREEMPTION_VERIFIED_BEFORE_CLOCK_ADVANCE" +
                            " aSessionId=${sessionAAtPreemption.sessionId}" +
                            " aState=${sessionAAtPreemption.sessionState}" +
                            " aFgTimer=${sessionAAtPreemption.fgTimerState}" +
                            " bSessionId=${sessionB.sessionId}" +
                            " bState=${sessionB.sessionState}" +
                            " bFgTimer=${sessionB.fgTimerState}"
                    )

                    val snapshot = com.squareup.moshi.Moshi.Builder()
                        .build()
                        .adapter(com.sysadmindoc.alarmclock.data.local.entity.AlarmConfigurationSnapshot::class.java)
                        .fromJson(sessionB.configurationSnapshotJson)

                    val actualSnapshot = checkNotNull(snapshot)
                    assertEquals(10, actualSnapshot.autoSilenceMinutes)

                    val budgetMs = 600_000L
                    val consumedMs = sessionB.fgAccumulatedElapsedMs
                    val targetElapsed = sessionB.fgSegmentStartElapsedMs + (budgetMs - consumedMs)
                    val priorClock2 = clock.get()
                    val delta = targetElapsed - priorClock2.second

                    if (delta >= 0L) {
                        clock.set(
                            Triple(
                                priorClock2.first + delta,
                                targetElapsed,
                                priorClock2.third
                            )
                        )

                        println(
                            "ACX_E25: B_CLOCK_ADVANCED" +
                                " budgetMs=$budgetMs" +
                                " consumedMs=$consumedMs" +
                                " targetElapsed=$targetElapsed" +
                                " delta=$delta"
                        )
                    }

                    bAdmittedSessionId.complete(sessionB.sessionId)
                } else if (currentActive?.alarmId == alarmA.id && bAdmittedSessionId.isCompleted) {
                    aPromotionHookReached.complete(Unit)
                }
            }

            service.testOnBridgeBoundaryChecked =
                { action, active ->
                    if (
                        action == BridgeAction.AUTO_END_TIMEOUT &&
                        active
                    ) {
                        val publishedAlarm =
                            AlarmService.activeAlarm.get()

                        val publishedEnvelope =
                            AlarmService.activeCanonicalEnvelope.value

                        assertEquals(
                            "Timeout MUST belong to alarm B",
                            alarmB.id,
                            publishedAlarm?.alarmId
                        )

                        assertTrue(
                            "B admission MUST already be recorded",
                            bAdmittedSessionId.isCompleted
                        )

                        assertNotNull(
                            "B published envelope MUST exist",
                            publishedEnvelope
                        )

                        @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
                        assertEquals(
                            "Captured timeout must belong to admitted B session",
                            bAdmittedSessionId.getCompleted(),
                            publishedEnvelope?.sessionId
                        )

                        assertTrue(
                            publishedEnvelope?.hasOperationalLease == true
                        )

                        val actualBridgeLease =
                            checkNotNull(
                                activeBridge.currentOwnerLeaseOrNull()
                            )

                        assertEquals(
                            publishedEnvelope?.sessionId,
                            actualBridgeLease.sessionId
                        )

                        assertEquals(
                            publishedEnvelope?.ownerLeaseEpoch,
                            actualBridgeLease.ownerEpoch
                        )

                        assertTrue(
                            activeBridge.isOwnerLeaseCurrent(
                                actualBridgeLease
                            )
                        )

                        println(
                            "ACX_E33: EXACT_BRIDGE_OWNER_VERIFIED" +
                                " position=$position" +
                                " sessionId=${actualBridgeLease.sessionId}" +
                                " ownerEpoch=${actualBridgeLease.ownerEpoch}" +
                                " bridgeIdentity=${System.identityHashCode(activeBridge)}"
                        )

                        val currentJob =
                            checkNotNull(
                                timeoutJobField.get(service)
                                    as? kotlinx.coroutines.Job
                            )

                        assertTrue(
                            "B timeout job MUST not yet be completed",
                            !currentJob.isCompleted
                        )

                        assertTrue(
                            "B timeout job MUST be captured once",
                            capturedBTimeoutJob.complete(currentJob)
                        )

                        currentJob.invokeOnCompletion { cause ->
                            capturedBCompletionCause.complete(cause)
                        }

                        println(
                            "ACX_E26: B_TIMEOUT_JOB_CAPTURED" +
                                " alarmId=${publishedAlarm?.alarmId}" +
                                " sessionId=${publishedEnvelope?.sessionId}" +
                                " jobIdentity=${System.identityHashCode(currentJob)}"
                        )

                        val isMain =
                            android.os.Looper.myLooper() ==
                                android.os.Looper.getMainLooper()

                        println(
                            "ACX_E25: B_TIMEOUT_BOUNDARY" +
                                " thread=${Thread.currentThread().name}" +
                                " isMain=$isMain"
                        )

                        bTimeoutBoundaryReached.complete(
                            isMain
                        )
                    }
                }

            setupHooks(
                service,
                activeBridge,
                destroyBoundaryReached,
                allowContinuation,
                destroyCompleted
            )

            val configuredPromotionHook =
                checkNotNull(
                    service.testBeforeLifoPromotionHook
                )

            service.testBeforeLifoPromotionHook = {
                val isMain =
                    android.os.Looper.myLooper() ==
                        android.os.Looper.getMainLooper()

                val audioStarted =
                    service.testAudioStarted.get()

                val vibrationStarted =
                    service.testVibrationStarted.get()

                assertTrue(
                    "Timeout teardown must reach promotion on Main",
                    isMain
                )

                assertFalse(
                    "Old audio must stop before promotion",
                    audioStarted
                )

                assertFalse(
                    "Old vibration must stop before promotion",
                    vibrationStarted
                )

                assertTrue(
                    "Teardown witness must complete exactly once",
                    teardownBoundaryReached.complete(
                        Triple(
                            isMain,
                            audioStarted,
                            vibrationStarted
                        )
                    )
                )

                println(
                    "ACX_E33: COMMON_TEARDOWN_VERIFIED" +
                        " position=$position" +
                        " isMain=$isMain" +
                        " audioStarted=$audioStarted" +
                        " vibrationStarted=$vibrationStarted"
                )

                configuredPromotionHook.invoke()
            }

            service.testStartAlarmCompletionLatch = startLatchB
            service.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(
                    context,
                    alarmB.id,
                    baseWallMs + 1000L,
                    expectedGeneration = alarmB.generation
                ),
                0,
                2
            )
            awaitLatch(startLatchB)

            assertTrue(
                "Preemption MUST have been verified before timeout",
                preemptionVerified.isCompleted
            )

            preemptionVerified.await()

            kotlinx.coroutines.withTimeout(10_000L) {
                while (
                    !bTimeoutBoundaryReached.isCompleted ||
                    !teardownBoundaryReached.isCompleted ||
                    !destroyBoundaryReached.isCompleted
                ) {
                    org.robolectric.shadows.ShadowLooper
                        .idleMainLooper()

                    kotlinx.coroutines.delay(10L)
                }
            }

            assertFalse(
                "B timeout must originate on worker",
                bTimeoutBoundaryReached.await()
            )

            assertTrue(
                "Original B job must be captured",
                capturedBTimeoutJob.isCompleted
            )

            val originalBJob =
                capturedBTimeoutJob.await()

            val terminalBBeforeDestroy =
                checkNotNull(
                    sessionRepository.getSessionById(
                        bAdmittedSessionId.await()
                    )
                )

            assertEquals(
                "COMPLETED",
                terminalBBeforeDestroy.sessionState
            )

            assertEquals(
                "AUTO_END",
                terminalBBeforeDestroy.terminalReason
            )

            val backgroundABeforeDestroy =
                checkNotNull(
                    sessionRepository.getSessionById(
                        aSessionId.await()
                    )
                )

            assertEquals(
                "FIRING",
                backgroundABeforeDestroy.sessionState
            )

            assertNull(
                backgroundABeforeDestroy.terminalReason
            )

            assertFalse(
                "A must not have been promoted before destroy",
                aPromotionHookReached.isCompleted
            )

            println(
                "ACX_E29: PRE_DESTROY_WITNESS" +
                    " position=$position" +
                    " aState=${backgroundABeforeDestroy.sessionState}" +
                    " aFgTimer=${backgroundABeforeDestroy.fgTimerState}" +
                    " bState=${terminalBBeforeDestroy.sessionState}" +
                    " bReason=${terminalBBeforeDestroy.terminalReason}"
            )

            assertEquals(
                android.os.Looper.getMainLooper(),
                android.os.Looper.myLooper()
            )

            controller.destroy()

            controllerDestroyed = true

            destroyCompleted.complete(Unit)

            println(
                "ACX_E29: SERVICE_DESTROY_COMPLETED"
            )

            val envelopeAfterDestroy =
                AlarmService.activeCanonicalEnvelope.value

            assertFalse(
                "Destroyed service must not retain an operational envelope",
                envelopeAfterDestroy?.hasOperationalLease == true
            )

            assertFalse(
                service.testAudioStarted.get()
            )

            assertFalse(
                service.testVibrationStarted.get()
            )

            allowContinuation.complete(Unit)

            kotlinx.coroutines.withTimeout(5_000L) {
                while (!capturedBCompletionCause.isCompleted) {
                    org.robolectric.shadows.ShadowLooper
                        .idleMainLooper()

                    kotlinx.coroutines.delay(10L)
                }
            }

            val completionCause =
                capturedBCompletionCause.await()

            assertTrue(
                "Original B timeout job must be completed",
                originalBJob.isCompleted
            )

            if (completionCause == null) {
                assertFalse(
                    "Normally completed B job must not be cancelled",
                    originalBJob.isCancelled
                )
            } else {
                assertTrue(
                    "Old B job must not terminate with an unexpected exception: $completionCause",
                    completionCause is java.util.concurrent.CancellationException
                )

                val seenCauses =
                    java.util.Collections.newSetFromMap(
                        java.util.IdentityHashMap<Throwable, Boolean>()
                    )

                var nestedCause: Throwable? =
                    completionCause

                while (nestedCause != null) {
                    val currentCause =
                        checkNotNull(nestedCause)

                    assertTrue(
                        "Completion cause chain must not contain a cycle",
                        seenCauses.add(currentCause)
                    )

                    assertTrue(
                        "Cancellation chain must not conceal a non-cancellation failure: $currentCause",
                        currentCause is java.util.concurrent.CancellationException
                    )

                    assertTrue(
                        "Cancellation must not conceal suppressed failures",
                        currentCause.suppressed.isEmpty()
                    )

                    nestedCause = currentCause.cause
                }

                assertTrue(
                    "B job must expose cancelled state",
                    originalBJob.isCancelled
                )
            }

            println(
                "ACX_E28: B_JOB_COMPLETION_CAUSE" +
                    " completed=${originalBJob.isCompleted}" +
                    " cancelled=${originalBJob.isCancelled}" +
                    " causeType=${completionCause?.javaClass?.name ?: "NONE"}" +
                    " causeMessage=${completionCause?.message ?: "NONE"}"
            )

            org.robolectric.shadows.ShadowLooper
                .idleMainLooper()

            // COMMON FINAL WITNESS (READBACK BEFORE SAFETY ASSERTIONS)
            val finalHookReached = aPromotionHookReached.isCompleted
            val finalEnvelope = AlarmService.activeCanonicalEnvelope.value
            val finalAlarm = AlarmService.activeAlarm.get()
            val finalBridgeLease = activeBridge.currentOwnerLeaseOrNull()
            val audioStarted = service.testAudioStarted.get()
            val vibrationStarted = service.testVibrationStarted.get()
            val postDestroyAutoEndJob = timeoutJobField.get(service) as? kotlinx.coroutines.Job
            val postDestroyAbsoluteJob = absoluteTimeoutJobField.get(service) as? kotlinx.coroutines.Job
            val preservedSessionA = checkNotNull(sessionRepository.getSessionById(aSessionId.await()))
            val finalSessionB = checkNotNull(sessionRepository.getSessionById(bAdmittedSessionId.await()))

            println(
                "ACX_E31: FINAL_DESTROY_WITNESS" +
                    " position=$position" +
                    " fixtureBridgeIdentity=${System.identityHashCode(activeBridge)}" +
                    " originalBJobCompleted=${originalBJob.isCompleted}" +
                    " completionCauseType=${completionCause?.javaClass?.name ?: "NONE"}" +
                    " promotionHookReached=$finalHookReached" +
                    " activeAlarmId=${finalAlarm?.alarmId}" +
                    " operationalEnvelope=${finalEnvelope?.hasOperationalLease}" +
                    " bridgeOwnerSessionId=${finalBridgeLease?.sessionId}" +
                    " bridgeOwnerEpoch=${finalBridgeLease?.ownerEpoch}" +
                    " audioStarted=$audioStarted" +
                    " vibrationStarted=$vibrationStarted" +
                    " autoEndActive=${postDestroyAutoEndJob?.isActive}" +
                    " absoluteTimeoutActive=${postDestroyAbsoluteJob?.isActive}" +
                    " aState=${preservedSessionA.sessionState}" +
                    " aFgTimer=${preservedSessionA.fgTimerState}" +
                    " aTerminalReason=${preservedSessionA.terminalReason}" +
                    " aFgAccumulatedElapsedMs=${preservedSessionA.fgAccumulatedElapsedMs}" +
                    " aFgSegmentStartElapsedMs=${preservedSessionA.fgSegmentStartElapsedMs}" +
                    " bState=${finalSessionB.sessionState}" +
                    " bTerminalReason=${finalSessionB.terminalReason}"
            )

            // COMMON SAFETY ASSERTIONS
            assertFalse(
                "Destroyed service must not reach A firing effects",
                finalHookReached
            )

            assertFalse(
                "Destroyed service must not publish an operational envelope",
                finalEnvelope?.hasOperationalLease == true
            )

            assertNull(
                "Destroyed service must not retain a bridge owner",
                activeBridge.currentOwnerLeaseOrNull()
            )

            assertNull(
                "Destroyed service must not publish successor active alarm",
                finalAlarm
            )

            assertFalse(
                "Destroyed service must not restart audio",
                audioStarted
            )

            assertFalse(
                "Destroyed service must not restart vibration",
                vibrationStarted
            )

            assertFalse(
                "Destroyed service must not retain AutoEnd job",
                postDestroyAutoEndJob?.isActive == true
            )

            assertFalse(
                "Destroyed service must not retain Absolute job",
                postDestroyAbsoluteJob?.isActive == true
            )

            assertEquals(
                "A same session must remain preserved",
                aSessionId.await(),
                preservedSessionA.sessionId
            )

            assertEquals(
                "FIRING",
                preservedSessionA.sessionState
            )

            assertNull(
                preservedSessionA.terminalReason
            )

            assertEquals(
                "COMPLETED",
                finalSessionB.sessionState
            )

            assertEquals(
                "AUTO_END",
                finalSessionB.terminalReason
            )

            assertEquals(
                "Destroyed service must leave A FG timer paused without dead-service accumulation",
                "PAUSED_BG",
                preservedSessionA.fgTimerState
            )

            assertEquals(
                1_000L,
                preservedSessionA.fgAccumulatedElapsedMs
            )

            assertEquals(
                -1L,
                preservedSessionA.fgSegmentStartElapsedMs
            )

            assertEquals(
                -1L,
                preservedSessionA.fgSegmentBootCount
            )

            if (position == "BEFORE_RECONCILE") {
                assertEquals(
                    "Pre-reconcile fence must leave A sessionVersion untouched",
                    1L,
                    preservedSessionA.sessionVersion
                )
            }

            val recoveryProjection =
                activeBridge.projectForegroundOwnerReadOnly(
                    nowWallClockMs = clock.get().first + 900_000L,
                    elapsedRealtimeMs = clock.get().second + 900_000L,
                    bootCount = clock.get().third
                )

            assertTrue(
                "Dead-service elapsed time must not falsely expire A during recovery: $recoveryProjection",
                recoveryProjection is com.sysadmindoc.alarmclock.domain.session.LifoForegroundElectionResult.ForegroundOwner &&
                    recoveryProjection.session.sessionId == preservedSessionA.sessionId &&
                    recoveryProjection.isRingingEligible &&
                    recoveryProjection.session.fgTimerState == "PAUSED_BG" &&
                    recoveryProjection.session.fgAccumulatedElapsedMs == 1_000L &&
                    recoveryProjection.session.fgSegmentStartElapsedMs == -1L
            )

        } finally {
            activeBridge.testBeforeReconcileHook = null
            activeBridge.testAfterReconcileBeforeLeaseHook = null
            allowContinuation.complete(Unit)

            if (!controllerDestroyed) {
                controller.destroy()
            }
        }
    }

    @Test
    fun T05_destroyDuringTimeoutDoesNotPromoteNewOwner() {
        runDestroyRaceBoundaryTest("PRE_ELECTION") { service, _, destroyBoundaryReached, allowContinuation, destroyCompleted ->
            service.testBeforeLifoPromotionHook = {
                val isMain = android.os.Looper.myLooper() == android.os.Looper.getMainLooper()
                val audioStarted = service.testAudioStarted.get()
                val vibrationStarted = service.testVibrationStarted.get()

                assertTrue("Timeout teardown must reach promotion on Main", isMain)
                assertFalse("B audio must stop before promotion", audioStarted)
                assertFalse("B vibration must stop before promotion", vibrationStarted)

                assertTrue("Destroy boundary must be reached once", destroyBoundaryReached.complete(Unit))
                println("ACX_E31: DESTROY_BOUNDARY position=PRE_ELECTION")

                allowContinuation.await()
                assertTrue("Service destroy must complete before release", destroyCompleted.isCompleted)
            }
        }
    }

    @Test
    fun T05B_destroyBeforeElectionReconcileDoesNotAcquireOwner() {
        runDestroyRaceBoundaryTest("BEFORE_RECONCILE") { service, activeBridge, destroyBoundaryReached, allowContinuation, destroyCompleted ->
            service.testBeforeLifoPromotionHook = {
                activeBridge.testBeforeReconcileHook = {
                    assertTrue("Destroy boundary must be reached once", destroyBoundaryReached.complete(Unit))
                    println("ACX_E31: DESTROY_BOUNDARY position=BEFORE_RECONCILE")
                    allowContinuation.await()
                    assertTrue("Service destroy must complete before release", destroyCompleted.isCompleted)
                }
            }
        }
    }

    @Test
    fun T05C_destroyAfterElectionReconcileDoesNotAcquireOwner() {
        runDestroyRaceBoundaryTest("AFTER_RECONCILE_BEFORE_LEASE") { service, activeBridge, destroyBoundaryReached, allowContinuation, destroyCompleted ->
            service.testBeforeLifoPromotionHook = {
                activeBridge.testAfterReconcileBeforeLeaseHook = {
                    assertTrue("Destroy boundary must be reached once", destroyBoundaryReached.complete(Unit))
                    println("ACX_E31: DESTROY_BOUNDARY position=AFTER_RECONCILE_BEFORE_LEASE")
                    allowContinuation.await()
                    assertTrue("Service destroy must complete before release", destroyCompleted.isCompleted)
                }
            }
        }
    }

    // E36 T04: Stale AutoEnd timeout from old Owner A resumes after B acquires Owner, reaches real Bridge guard,
    // is rejected as FailClosedRejected(STALE_OR_INVALID_OWNER_LEASE), and preserves B's session/lease/timer/output
    @Test
    fun T04_delayedAutoEndTimeoutHitsRealGuardAndPreservesSuccessorOwnerB() = runBlocking {
        val tA = baseWallMs
        val tB = tA + 61_000L
        val alarmA = saveTestAlarm(alarmId = 97_120L, generation = 1, revision = 1, nextTriggerTime = tA, repeating = false)
        val alarmB = saveTestAlarm(alarmId = 97_121L, generation = 1, revision = 1, nextTriggerTime = tB, repeating = false)
        val fireIdA = AlarmFireDismissContract.fireId(alarmA.id, tA)
        val fireIdB = AlarmFireDismissContract.fireId(alarmB.id, tB)

        val bridgeSpy = spyk(activeBridge)
        val recordedTimeoutOutcomes = java.util.Collections.synchronizedList(mutableListOf<SessionBridgeOutcome>())
        val timeoutOutcomeObserved = CompletableDeferred<Unit>()
        coEvery { bridgeSpy.onAutoEndTimeout(any()) } coAnswers {
            val outcome = callOriginal()
            recordedTimeoutOutcomes.add(outcome)
            timeoutOutcomeObserved.complete(Unit)
            outcome
        }

        val clock1 = java.util.concurrent.atomic.AtomicReference(Triple(tA, baseElapsedMs, baseBootCount))
        val clock2 = java.util.concurrent.atomic.AtomicReference(Triple(tB, baseElapsedMs + 61_000L, baseBootCount))
        val prefs1Min = buildPreferencesMock(autoSilenceMinutes = 1)
        val prefs10Min = buildPreferencesMock(autoSilenceMinutes = 10)

        val (controller1, service1) = buildService(
            bridgeProvider = { bridgeSpy },
            prefsOverride = prefs1Min,
            schedulerOverride = buildRealScheduler(prefs = prefs1Min)
        )
        setFieldIfPresent(service1, "testClockAndBootProvider", { clock1.get() })

        val (controller2, service2) = buildService(
            bridgeProvider = { bridgeSpy },
            prefsOverride = prefs10Min,
            schedulerOverride = buildRealScheduler(prefs = prefs10Min)
        )
        setFieldIfPresent(service2, "testClockAndBootProvider", { clock2.get() })

        val timeoutJobField = AlarmService::class.java.getDeclaredField("autoSilenceJob").apply { isAccessible = true }
        val allowOldTimeoutToCallBridge = CompletableDeferred<Unit>()
        val oldTimeoutBoundaryReached = CompletableDeferred<Unit>()

        try {
            // Step 1: Service 1 admits A (ownerEpoch = 1); advance clock1 right before autoSilenceJob schedules so it hits AUTO_END_TIMEOUT immediately
            service1.testBeforeAudioStartHook = {
                clock1.set(Triple(tA + 60_000L, baseElapsedMs + 60_000L, baseBootCount))
            }
            service1.testOnBridgeBoundaryChecked = { action, active ->
                if (action == BridgeAction.AUTO_END_TIMEOUT && active && !oldTimeoutBoundaryReached.isCompleted) {
                    oldTimeoutBoundaryReached.complete(Unit)
                    runBlocking { allowOldTimeoutToCallBridge.await() }
                }
            }
            val startLatchA = CompletableDeferred<Unit>()
            service1.testStartAlarmCompletionLatch = startLatchA
            service1.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarmA.id, tA, fireIdA, expectedGeneration = alarmA.generation),
                0,
                1
            )
            awaitLatch(startLatchA)
            awaitLatch(oldTimeoutBoundaryReached)

            val sessionABefore = sessionRepository.getActiveSessionsForAlarm(alarmA.id).single()
            val leaseA = service1.currentCanonicalOwnerLeaseForTesting()!!
            val oldJobA = timeoutJobField.get(service1) as kotlinx.coroutines.Job
            assertEquals(1L, leaseA.ownerEpoch)

            // Step 2: While A's timeout worker is paused right before bridge.onAutoEndTimeout, Service 2 legitimately acquires Owner B
            val startLatchB = CompletableDeferred<Unit>()
            service2.testStartAlarmCompletionLatch = startLatchB
            service2.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarmB.id, tB, fireIdB, expectedGeneration = alarmB.generation),
                0,
                2
            )
            awaitLatch(startLatchB)

            val sessionBBefore = sessionRepository.getActiveSessionsForAlarm(alarmB.id).single()
            val leaseB = service2.currentCanonicalOwnerLeaseForTesting()!!
            val jobB = timeoutJobField.get(service2) as kotlinx.coroutines.Job
            assertTrue("Owner B must receive higher ownerEpoch than A", leaseB.ownerEpoch > leaseA.ownerEpoch)
            assertTrue("B autoSilenceJob must be active", jobB.isActive)

            // Step 3: Resume A's delayed timeout -> hits real Bridge guard and MUST fail closed without harming B
            allowOldTimeoutToCallBridge.complete(Unit)
            awaitLatch(timeoutOutcomeObserved)
            repeat(5) {
                ShadowLooper.idleMainLooper()
                delay(10L)
            }

            // Mandatory 9-field readback BEFORE teardown
            val sessionAAfter = checkNotNull(sessionRepository.getSessionById(sessionABefore.sessionId))
            val sessionBAfter = checkNotNull(sessionRepository.getSessionById(sessionBBefore.sessionId))
            val currentBridgeLease = checkNotNull(bridgeSpy.currentOwnerLeaseOrNull())
            val currentEnvelope = checkNotNull(AlarmService.activeCanonicalEnvelope.value)
            val currentActiveAlarm = checkNotNull(AlarmService.activeAlarm.get())
            val oldTimeoutOutcome = recordedTimeoutOutcomes.single()
            val currentJobB = checkNotNull(timeoutJobField.get(service2) as? kotlinx.coroutines.Job)

            println(
                "ACX_E36_T04_READBACK:" +
                    " oldSessionId=${sessionAAfter.sessionId}" +
                    " currentSessionId=${sessionBAfter.sessionId}" +
                    " oldOwnerEpoch=${leaseA.ownerEpoch}" +
                    " currentOwnerEpoch=${currentBridgeLease.ownerEpoch}" +
                    " oldSessionVersion=${sessionAAfter.sessionVersion}" +
                    " currentSessionVersion=${sessionBAfter.sessionVersion}" +
                    " oldGenRev=${sessionAAfter.generation}/${sessionAAfter.revision}" +
                    " currentGenRev=${sessionBAfter.generation}/${sessionBAfter.revision}" +
                    " envelopeSessionId=${currentEnvelope.sessionId}" +
                    " envelopeEpoch=${currentEnvelope.ownerLeaseEpoch}" +
                    " activeAlarmId=${currentActiveAlarm.alarmId}" +
                    " oldTimeoutOutcome=$oldTimeoutOutcome" +
                    " currentTimerJobId=${System.identityHashCode(currentJobB)}" +
                    " currentTimerActive=${currentJobB.isActive}"
            )

            assertEquals(
                SessionBridgeOutcome.FailClosedRejected("STALE_OR_INVALID_OWNER_LEASE"),
                oldTimeoutOutcome
            )
            assertEquals(sessionBBefore.sessionId, sessionBAfter.sessionId)
            assertEquals(AlarmSessionState.FIRING.name, sessionBAfter.sessionState)
            assertEquals("RUNNING", sessionBAfter.fgTimerState)
            assertNull(sessionBAfter.terminalReason)
            assertEquals(1L, sessionBAfter.sessionVersion)
            assertEquals(alarmB.generation, sessionBAfter.generation)
            assertEquals(alarmB.revision, sessionBAfter.revision)

            assertEquals(AlarmSessionState.FIRING.name, sessionAAfter.sessionState)
            assertEquals("PAUSED_BG", sessionAAfter.fgTimerState)
            assertNull(sessionAAfter.terminalReason)

            assertEquals(leaseB, currentBridgeLease)
            assertTrue(bridgeSpy.isOwnerLeaseCurrent(leaseB))
            assertFalse(bridgeSpy.isOwnerLeaseCurrent(leaseA))
            assertEquals(sessionBBefore.sessionId, currentEnvelope.sessionId)
            assertEquals(leaseB.ownerEpoch, currentEnvelope.ownerLeaseEpoch)
            assertTrue(currentEnvelope.hasOperationalLease)
            assertEquals(alarmB.id, currentActiveAlarm.alarmId)
            assertEquals(fireIdB, currentActiveAlarm.fireId)
            assertEquals("FIRING", currentActiveAlarm.state)

            assertTrue("Current timer job identity must remain B's job", currentJobB === jobB)
            assertTrue("Current timer job must differ from old A job", currentJobB !== oldJobA)
            assertTrue(currentJobB.isActive)
            assertFalse(currentJobB.isCancelled)
            assertFalse(currentJobB.isCompleted)
            assertTrue(service2.testAudioStarted.get())
            assertFalse(shadowOf(service2).isForegroundStopped)
            assertFalse(shadowOf(service2).isStoppedBySelf)
        } finally {
            allowOldTimeoutToCallBridge.complete(Unit)
            service1.testBeforeAudioStartHook = null
            service1.testOnBridgeBoundaryChecked = null
            controller1.destroy()
            controller2.destroy()
        }
    }

    // E36 T04B: Same-session Owner epoch bump (epoch 1 -> epoch 2) rejects delayed timeout from epoch 1 without terminating session
    @Test
    fun T04B_sameSessionEpochBumpRejectsStaleTimeout() = runBlocking {
        val tA = baseWallMs
        val alarmA = saveTestAlarm(alarmId = 97_122L, generation = 1, revision = 1, nextTriggerTime = tA, repeating = false)
        val fireIdA = AlarmFireDismissContract.fireId(alarmA.id, tA)

        val bridgeSpy = spyk(activeBridge)
        val recordedTimeoutOutcomes = java.util.Collections.synchronizedList(mutableListOf<SessionBridgeOutcome>())
        val timeoutOutcomeObserved = CompletableDeferred<Unit>()
        coEvery { bridgeSpy.onAutoEndTimeout(any()) } coAnswers {
            val outcome = callOriginal()
            recordedTimeoutOutcomes.add(outcome)
            timeoutOutcomeObserved.complete(Unit)
            outcome
        }

        val clock1 = java.util.concurrent.atomic.AtomicReference(Triple(tA, baseElapsedMs, baseBootCount))
        val clock2 = java.util.concurrent.atomic.AtomicReference(Triple(tA + 10_000L, baseElapsedMs + 10_000L, baseBootCount))
        val prefs10Min = buildPreferencesMock(autoSilenceMinutes = 10)

        val (controller1, service1) = buildService(
            bridgeProvider = { bridgeSpy },
            prefsOverride = prefs10Min,
            schedulerOverride = buildRealScheduler(prefs = prefs10Min)
        )
        setFieldIfPresent(service1, "testClockAndBootProvider", { clock1.get() })

        val (controller2, service2) = buildService(
            bridgeProvider = { bridgeSpy },
            prefsOverride = prefs10Min,
            schedulerOverride = buildRealScheduler(prefs = prefs10Min)
        )
        setFieldIfPresent(service2, "testClockAndBootProvider", { clock2.get() })

        val timeoutJobField = AlarmService::class.java.getDeclaredField("autoSilenceJob").apply { isAccessible = true }
        val allowOldTimeoutToCallBridge = CompletableDeferred<Unit>()
        val oldTimeoutBoundaryReached = CompletableDeferred<Unit>()

        try {
            service1.testBeforeAudioStartHook = {
                clock1.set(Triple(tA + 600_000L, baseElapsedMs + 600_000L, baseBootCount))
            }
            service1.testOnBridgeBoundaryChecked = { action, active ->
                if (action == BridgeAction.AUTO_END_TIMEOUT && active && !oldTimeoutBoundaryReached.isCompleted) {
                    oldTimeoutBoundaryReached.complete(Unit)
                    runBlocking { allowOldTimeoutToCallBridge.await() }
                }
            }
            val startLatchA = CompletableDeferred<Unit>()
            service1.testStartAlarmCompletionLatch = startLatchA
            service1.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarmA.id, tA, fireIdA, expectedGeneration = alarmA.generation),
                0,
                1
            )
            awaitLatch(startLatchA)
            awaitLatch(oldTimeoutBoundaryReached)

            val sessionA = sessionRepository.getActiveSessionsForAlarm(alarmA.id).single()
            val leaseEpoch1 = service1.currentCanonicalOwnerLeaseForTesting()!!
            val oldJob = timeoutJobField.get(service1) as kotlinx.coroutines.Job
            assertEquals(1L, leaseEpoch1.ownerEpoch)

            // Service 2 recovers the exact same session -> ownerEpoch bumps 1 -> 2
            assertTrue(service2.recoverCanonicalForegroundState())
            val leaseEpoch2 = service2.currentCanonicalOwnerLeaseForTesting()!!
            val newJob = timeoutJobField.get(service2) as kotlinx.coroutines.Job
            assertEquals(sessionA.sessionId, leaseEpoch2.sessionId)
            assertTrue("Same-session takeover by Service 2 must bump ownerEpoch", leaseEpoch2.ownerEpoch > leaseEpoch1.ownerEpoch)
            assertTrue(newJob.isActive)

            // Release epoch 1's delayed timeout -> MUST be rejected at Bridge guard
            allowOldTimeoutToCallBridge.complete(Unit)
            awaitLatch(timeoutOutcomeObserved)
            repeat(5) {
                ShadowLooper.idleMainLooper()
                delay(10L)
            }

            val sessionAAfter = checkNotNull(sessionRepository.getSessionById(sessionA.sessionId))
            val currentBridgeLease = checkNotNull(bridgeSpy.currentOwnerLeaseOrNull())
            val currentEnvelope = checkNotNull(AlarmService.activeCanonicalEnvelope.value)
            val currentActiveAlarm = checkNotNull(AlarmService.activeAlarm.get())
            val currentJob2 = checkNotNull(timeoutJobField.get(service2) as? kotlinx.coroutines.Job)

            println(
                "ACX_E36_T04B_READBACK:" +
                    " oldSessionId=${sessionA.sessionId}" +
                    " currentSessionId=${sessionAAfter.sessionId}" +
                    " oldOwnerEpoch=${leaseEpoch1.ownerEpoch}" +
                    " currentOwnerEpoch=${currentBridgeLease.ownerEpoch}" +
                    " sessionVersion=${sessionAAfter.sessionVersion}" +
                    " genRev=${sessionAAfter.generation}/${sessionAAfter.revision}" +
                    " envelopeEpoch=${currentEnvelope.ownerLeaseEpoch}" +
                    " activeAlarmId=${currentActiveAlarm.alarmId}" +
                    " oldTimeoutOutcome=${recordedTimeoutOutcomes.single()}" +
                    " currentTimerJobId=${System.identityHashCode(currentJob2)}" +
                    " currentTimerActive=${currentJob2.isActive}"
            )

            assertEquals(
                SessionBridgeOutcome.FailClosedRejected("STALE_OR_INVALID_OWNER_LEASE"),
                recordedTimeoutOutcomes.single()
            )
            assertEquals(AlarmSessionState.FIRING.name, sessionAAfter.sessionState)
            assertEquals("RUNNING", sessionAAfter.fgTimerState)
            assertNull(sessionAAfter.terminalReason)
            assertEquals(leaseEpoch2, currentBridgeLease)
            assertEquals(sessionA.sessionId, currentEnvelope.sessionId)
            assertEquals(leaseEpoch2.ownerEpoch, currentEnvelope.ownerLeaseEpoch)
            assertEquals(alarmA.id, currentActiveAlarm.alarmId)
            assertTrue(currentJob2 === newJob)
            assertTrue(currentJob2 !== oldJob)
            assertTrue(currentJob2.isActive)
            assertTrue(service2.testAudioStarted.get())
        } finally {
            allowOldTimeoutToCallBridge.complete(Unit)
            service1.testBeforeAudioStartHook = null
            service1.testOnBridgeBoundaryChecked = null
            controller1.destroy()
            controller2.destroy()
        }
    }
}