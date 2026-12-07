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
import com.sysadmindoc.alarmclock.receiver.SnoozeCountdownReceiver
import dagger.hilt.android.EntryPointAccessors
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
        every { SnoozeCountdownReceiver.cancel(any()) } returns Unit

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
            assertFalse(s2.recoverCanonicalForegroundState())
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
}
