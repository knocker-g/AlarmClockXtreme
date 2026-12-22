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
import com.sysadmindoc.alarmclock.data.local.entity.AlarmIncidentEvent
import com.sysadmindoc.alarmclock.data.local.entity.DurableOperationIntent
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
import com.sysadmindoc.alarmclock.domain.NextAlarmCalculator
import com.sysadmindoc.alarmclock.domain.ProductionSchedulingRouteAuthority
import com.sysadmindoc.alarmclock.domain.ScheduleOutcome
import com.sysadmindoc.alarmclock.domain.session.AlarmSessionInactiveAdapter
import com.sysadmindoc.alarmclock.domain.session.AlarmSessionRuntimeBridge
import com.sysadmindoc.alarmclock.domain.session.AlarmSessionState
import com.sysadmindoc.alarmclock.domain.session.AlarmSessionTransitionEngine
import com.sysadmindoc.alarmclock.domain.session.BridgeAction
import com.sysadmindoc.alarmclock.domain.session.BridgeStartRequest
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
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AlarmServiceActiveOrderingTest {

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

    private lateinit var inactiveAuthority: SessionRuntimeBridgeAuthority
    private lateinit var activeAuthority: SessionRuntimeBridgeAuthority
    private lateinit var inactiveBridge: AlarmSessionRuntimeBridge
    private lateinit var activeBridge: AlarmSessionRuntimeBridge

    private val createdAlarmIds = mutableListOf<Long>()
    private val baseWallMs = 1_800_000_000_000L
    private val baseElapsedMs = 500_000L
    private val baseBootCount = 7L

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        app = context.applicationContext as Application
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        ShadowAlarmManager.setCanScheduleExactAlarms(true)

        mockkStatic(androidx.work.WorkManager::class)
        val mockWorkManager = mockk<androidx.work.WorkManager>(relaxed = true)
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

        inactiveAuthority = SessionRuntimeBridgeAuthority()
        activeAuthority = SessionRuntimeBridgeAuthority.createTestActiveAuthority()
        val transitionEngine = AlarmSessionTransitionEngine(sessionRepository)
        inactiveBridge = AlarmSessionRuntimeBridge(
            authority = inactiveAuthority,
            repository = sessionRepository,
            transitionEngine = transitionEngine,
            inactiveAdapter = AlarmSessionInactiveAdapter,
            issuedOccurrenceDao = issuedOccurrenceDao,
            durableOperationIntentDao = durableIntentDao,
            alarmDao = db.alarmDao(),
            scheduleAuthorityDao = db.scheduleAuthorityDao()
        )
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
            ?: throw AssertionError("${target::class.java.simpleName} missing required @VisibleForTesting field '$fieldName'")
        field.isAccessible = true
        field.set(target, value)
    }

    private fun buildPreferencesMock(
        autoSilenceMinutes: Int = 10,
        onActiveAlarmUpdate: ((AlarmService.Companion.ActiveAlarmSnapshot?, AlarmGeneration?) -> Unit)? = null
    ): PreferencesManager = mockk<PreferencesManager>(relaxed = true).apply {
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
            val snap = firstArg<AlarmService.Companion.ActiveAlarmSnapshot?>()
            val gen = secondArg<AlarmGeneration?>()
            onActiveAlarmUpdate?.invoke(snap, gen)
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
            processSessionToken = "p5b-active-ordering-test"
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
        label: String = "P5-B Ordering",
        generation: Int = 1,
        revision: Int = 1,
        snoozeMinutes: Int = 5,
        repeating: Boolean = true,
        enabled: Boolean = true,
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
            isEnabled = enabled,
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

    // B01: Production OFF full lifecycle parity (0 canonical DB writes)
    @Test
    fun B01_productionOffFullLifecycleParityWritesZeroCanonicalRows() = runBlocking {
        assertFalse(sessionEntryPoint.sessionRuntimeBridgeAuthority().isBridgeActive())
        val t1 = baseWallMs
        val tSnooze = t1 + 300_000L
        val alarm = saveTestAlarm(alarmId = 95_001L, nextTriggerTime = t1)
        val fireId1 = AlarmFireDismissContract.fireId(alarm.id, t1)

        val scheduler = mockk<AlarmScheduler>(relaxed = true).apply {
            coEvery { canScheduleExactAlarms() } returns true
            coEvery { scheduleSnoozeAt(any(), any(), any(), any(), any()) } returns ScheduleOutcome.Armed(alarm.id, tSnooze)
        }
        val (c1, s1) = buildService(
            bridgeProvider = null,
            schedulerOverride = scheduler,
            useActiveBridgeHooks = false
        )
        val observed = CopyOnWriteArrayList<Pair<BridgeAction, Boolean>>()
        s1.testOnBridgeBoundaryChecked = { action, active -> observed.add(action to active) }

        try {
            val l1 = CompletableDeferred<Unit>()
            s1.testStartAlarmCompletionLatch = l1
            s1.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarm.id, t1, fireId1, expectedGeneration = alarm.generation),
                0, 1
            )
            awaitLatch(l1)
            assertEquals("FIRING", AlarmService.activeAlarm.get()?.state)

            val l2 = CompletableDeferred<Unit>()
            s1.testOnSnoozeActionCompletionLatch = l2
            s1.onStartCommand(
                AlarmFireDismissContract.snoozeServiceIntent(context, alarm.id, t1, fireId1, snoozeAtMillis = tSnooze),
                0, 2
            )
            awaitLatch(l2)
            assertEquals("SNOOZED", AlarmService.activeAlarm.get()?.state)
        } finally {
            c1.destroy()
        }

        AlarmService.clearUiGuardsForTesting()
        val (c2, s2) = buildService(
            bridgeProvider = null,
            schedulerOverride = scheduler,
            useActiveBridgeHooks = false
        )
        s2.testOnBridgeBoundaryChecked = { action, active -> observed.add(action to active) }
        val fireId2 = AlarmFireDismissContract.fireId(alarm.id, tSnooze)
        try {
            val l3 = CompletableDeferred<Unit>()
            s2.testStartAlarmCompletionLatch = l3
            s2.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarm.id, tSnooze, fireId2, expectedGeneration = alarm.generation),
                0, 3
            )
            awaitLatch(l3)

            val stopCalled = CompletableDeferred<Unit>()
            s2.testOnStopSelfCalled = { stopCalled.complete(Unit) }
            s2.onStartCommand(
                AlarmFireDismissContract.dismissServiceIntent(context, alarm.id, tSnooze, fireId2),
                0, 4
            )
            awaitLatch(stopCalled)
        } finally {
            c2.destroy()
        }

        assertEquals(
            listOf(
                BridgeAction.ADMIT to false,
                BridgeAction.SNOOZE to false,
                BridgeAction.SNOOZE_REFIRE to false,
                BridgeAction.STOP to false
            ),
            observed.toList()
        )
        assertNull(AlarmService.activeAlarm.get())
        assertEquals(0, countTableRows("alarm_sessions"))
        assertEquals(0, countTableRows("alarm_admission_tombstones"))
        assertEquals(0, countTableRows("issued_occurrences"))
        assertEquals(0, countTableRows("durable_operation_intent"))
    }

    // B02: START CAS success precedes projection and audio ordering
    @Test
    fun B02_startCasSuccessPrecedesProjectionAndAudioOrdering() = runBlocking {
        val t1 = baseWallMs
        val alarm = saveTestAlarm(alarmId = 95_002L, generation = 2, nextTriggerTime = t1)
        val fireId = AlarmFireDismissContract.fireId(alarm.id, t1)

        var sessionCountAtFiringProjection = -1
        var sessionStateAtFiringProjection: String? = null
        val prefs = buildPreferencesMock { snap, _ ->
            if (snap?.state == "FIRING") {
                sessionCountAtFiringProjection = countTableRows("alarm_sessions")
                sessionStateAtFiringProjection = runBlocking {
                    sessionRepository.getActiveSessionsForAlarm(alarm.id).singleOrNull()?.sessionState
                }
            }
        }
        val (controller, service) = buildService(prefsOverride = prefs)
        val observed = CopyOnWriteArrayList<Pair<BridgeAction, Boolean>>()
        service.testOnBridgeBoundaryChecked = { action, active -> observed.add(action to active) }

        try {
            val startLatch = CompletableDeferred<Unit>()
            service.testStartAlarmCompletionLatch = startLatch
            service.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarm.id, t1, fireId, expectedGeneration = alarm.generation),
                0, 1
            )
            // Synchronously after onStartCommand returns, FIRING projection & audio must NOT have started yet!
            assertNull("FIRING projection must not commit before canonical CAS", AlarmService.activeAlarm.get())
            assertFalse("Audio must not start before canonical CAS", service.testAudioStarted.get())

            awaitLatch(startLatch)

            assertEquals("Canonical session MUST exist before FIRING projection", 1, sessionCountAtFiringProjection)
            assertEquals(AlarmSessionState.FIRING.name, sessionStateAtFiringProjection)
            assertEquals(1, countTableRows("alarm_sessions"))
            assertEquals(1, countTableRows("alarm_admission_tombstones"))
            val session = sessionRepository.getActiveSessionsForAlarm(alarm.id).single()
            assertEquals(1L, session.sessionVersion)
            assertEquals(AlarmSessionState.FIRING.name, session.sessionState)
            assertEquals("FIRING", AlarmService.activeAlarm.get()?.state)
            assertTrue(service.testAudioStarted.get())
            assertTrue(observed.contains(BridgeAction.ADMIT to true))
            val incidents = incidentRepository.getRecent(20)
            assertTrue(incidents.any { it.alarmId == alarm.id && it.reasonCode == "ALARM_NOTIFICATION_POSTED" })
        } finally {
            controller.destroy()
        }
    }

    // B03: START stale identity fails closed with zero projection and zero audio
    @Test
    fun B03_startStaleIdentityFailsClosedWithZeroProjectionAndZeroAudio() = runBlocking {
        val t1 = baseWallMs
        val alarm = saveTestAlarm(alarmId = 95_003L, generation = 4, nextTriggerTime = t1)
        val fireId = AlarmFireDismissContract.fireId(alarm.id, t1)

        val projectionEvents = CopyOnWriteArrayList<String>()
        val prefs = buildPreferencesMock { snap, _ ->
            projectionEvents.add(snap?.state ?: "NULL")
        }
        val (controller, service) = buildService(prefsOverride = prefs)

        try {
            val latch = CompletableDeferred<Unit>()
            service.testStartAlarmCompletionLatch = latch
            service.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(
                    context,
                    alarm.id,
                    t1,
                    fireId,
                    expectedGeneration = 3 // stale!
                ),
                0, 1
            )
            awaitLatch(latch)

            assertEquals(0, countTableRows("alarm_sessions"))
            assertEquals(0, countTableRows("alarm_admission_tombstones"))
            assertNull(AlarmService.activeAlarm.get())
            assertTrue("Zero FIRING projections allowed", projectionEvents.none { it == "FIRING" })
            assertFalse(service.testAudioStarted.get())
            assertTrue(shadowOf(service).isStoppedBySelf)
            assertTrue(shadowOf(service).isForegroundStopped)
            assertNull(shadowOf(service).lastForegroundNotification)
            assertTrue(
                incidentRepository.getRecent(20).any {
                    it.alarmId == alarm.id && it.reasonCode == "STALE_FIRE_REJECTED_STALE_GENERATION"
                }
            )
        } finally {
            controller.destroy()
        }
    }

    // B04: Snooze OS failure keeps FIRING, audio, and FGS intact without calling bridge.onSnooze
    @Test
    fun B04_snoozeOsFailureKeepsFiringAudioAndForegroundWithoutCallingOnSnooze() = runBlocking {
        val t1 = baseWallMs
        val alarm = saveTestAlarm(alarmId = 95_004L, generation = 1, nextTriggerTime = t1)
        val fireId = AlarmFireDismissContract.fireId(alarm.id, t1)
        val scheduler = buildRealScheduler()
        val (controller, service) = buildService(schedulerOverride = scheduler)
        val observed = CopyOnWriteArrayList<Pair<BridgeAction, Boolean>>()
        service.testOnBridgeBoundaryChecked = { action, active -> observed.add(action to active) }

        try {
            val startLatch = CompletableDeferred<Unit>()
            service.testStartAlarmCompletionLatch = startLatch
            service.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarm.id, t1, fireId, expectedGeneration = alarm.generation),
                0, 1
            )
            awaitLatch(startLatch)
            val beforeSession = sessionRepository.getActiveSessionsForAlarm(alarm.id).single()

            // Force OS exact alarm permission denial / registration failure
            ShadowAlarmManager.setCanScheduleExactAlarms(false)
            val snoozeLatch = CompletableDeferred<Unit>()
            service.testOnSnoozeActionCompletionLatch = snoozeLatch
            service.onStartCommand(
                AlarmFireDismissContract.snoozeServiceIntent(context, alarm.id, t1, fireId, snoozeAtMillis = t1 + 300_000L),
                0, 2
            )
            awaitLatch(snoozeLatch)

            assertFalse("bridge.onSnooze must NOT run on OS failure", observed.any { it.first == BridgeAction.SNOOZE })
            val afterSession = sessionRepository.getSessionById(beforeSession.sessionId)!!
            assertEquals(AlarmSessionState.FIRING.name, afterSession.sessionState)
            assertEquals(1L, afterSession.sessionVersion)
            assertEquals(0, afterSession.snoozeCount)
            assertEquals("FIRING", AlarmService.activeAlarm.get()?.state)
            assertTrue(service.testAudioStarted.get())
            assertFalse(shadowOf(service).isStoppedBySelf)
            assertTrue(
                incidentRepository.getRecent(20).any {
                    it.alarmId == alarm.id && it.reasonCode == "SNOOZE_REGISTRATION_FAILED"
                }
            )
        } finally {
            ShadowAlarmManager.setCanScheduleExactAlarms(true)
            controller.destroy()
        }
    }

    // B05: Snooze CAS failure exact compensation cancels ONLY snooze token without touching Legacy Normal R
    @Test
    fun B05_snoozeCasFailureExactCompensationCancelsOnlySnoozeTokenPreservingLegacyR() = runBlocking {
        val t1 = baseWallMs
        val t2 = baseWallMs + 86_400_000L
        val calculator = mockk<NextAlarmCalculator>(relaxed = true).apply {
            every { calculate(any(), any()) } returns t2
        }
        val alarm = saveTestAlarm(alarmId = 95_005L, generation = 2, nextTriggerTime = t2, repeating = true)
        val fireId = AlarmFireDismissContract.fireId(alarm.id, t1)
        val scheduler = buildRealScheduler(calculator = calculator)

        // Arm Legacy Normal R on OS AlarmManager
        assertTrue(scheduler.schedule(alarm, requestWidgetUpdate = false).isArmed)
        assertEquals(1, shadowAlarmManager().scheduledAlarms.size)

        val (controller, service) = buildService(schedulerOverride = scheduler)
        try {
            val startLatch = CompletableDeferred<Unit>()
            service.testStartAlarmCompletionLatch = startLatch
            service.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarm.id, t1, fireId, expectedGeneration = alarm.generation),
                0, 1
            )
            awaitLatch(startLatch)
            val session = sessionRepository.getActiveSessionsForAlarm(alarm.id).single()

            // Subcase 1: PREPARED -> ISSUED CAS fails after OS set -> cancels ONLY snooze token
            setFieldIfPresent(scheduler, "testCanonicalSnoozeIssuedCasOverride", suspend { 0 })
            val latch1 = CompletableDeferred<Unit>()
            service.testOnSnoozeActionCompletionLatch = latch1
            service.onStartCommand(
                AlarmFireDismissContract.snoozeServiceIntent(context, alarm.id, t1, fireId, snoozeAtMillis = t1 + 300_000L),
                0, 2
            )
            awaitLatch(latch1)

            // Only Legacy R stays armed!
            assertEquals(1, shadowAlarmManager().scheduledAlarms.size)
            assertNull(shadowOf(shadowAlarmManager().scheduledAlarms.single().operation).savedIntent.data)
            assertEquals(AlarmSessionState.FIRING.name, sessionRepository.getSessionById(session.sessionId)?.sessionState)
            assertTrue(service.testAudioStarted.get())
            assertFalse(shadowOf(service).isStoppedBySelf)

            // Subcase 2: scheduleCanonicalSnoozeTokenized arms S (2 OS entries: R + S), then bridge.onSnooze fails CAS -> cancels ONLY S!
            setFieldIfPresent(scheduler, "testCanonicalSnoozeIssuedCasOverride", null)
            AlarmService.clearUiGuardsForTesting()
            var armedTokenCountDuringHook = 0
            setFieldIfPresent(service, "testBeforeBridgeSnoozeHook", suspend {
                armedTokenCountDuringHook = shadowAlarmManager().scheduledAlarms.size
                // Force real Room CAS ConflictRejected on expectedVersion = 1
                db.openHelper.writableDatabase.execSQL(
                    "UPDATE alarm_sessions SET sessionVersion = sessionVersion + 1 WHERE sessionId = ?",
                    arrayOf(session.sessionId)
                )
            })
            val latch2 = CompletableDeferred<Unit>()
            service.testOnSnoozeActionCompletionLatch = latch2
            service.onStartCommand(
                AlarmFireDismissContract.snoozeServiceIntent(context, alarm.id, t1, fireId, snoozeAtMillis = t1 + 600_000L),
                0, 3
            )
            awaitLatch(latch2)

            assertEquals("Both Legacy R and Snooze S were armed before onSnooze CAS", 2, armedTokenCountDuringHook)
            assertEquals("Compensation must cancel ONLY S and keep Legacy R", 1, shadowAlarmManager().scheduledAlarms.size)
            val remainingIntent = shadowOf(shadowAlarmManager().scheduledAlarms.single().operation).savedIntent
            assertNull(remainingIntent.data)
            assertEquals(t2, remainingIntent.getLongExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, 0L))

            val latestSession = sessionRepository.getSessionById(session.sessionId)!!
            assertEquals(AlarmSessionState.FIRING.name, latestSession.sessionState)
            assertEquals(0, latestSession.snoozeCount)
            assertEquals("FIRING", AlarmService.activeAlarm.get()?.state)
            assertTrue(service.testAudioStarted.get())
            assertFalse(shadowOf(service).isStoppedBySelf)
            val revokedOccs = db.issuedOccurrenceDao().getOccurrencesByAlarmAndScheduledAt(alarm.id, t1 + 600_000L)
            assertTrue(revokedOccs.isNotEmpty())
            assertTrue(revokedOccs.all { it.status == IssuedOccurrence.STATUS_REVOKED })
        } finally {
            setFieldIfPresent(scheduler, "testCanonicalSnoozeIssuedCasOverride", null)
            setFieldIfPresent(service, "testBeforeBridgeSnoozeHook", null)
            controller.destroy()
        }
    }

    // B06: Snooze CompensationUncertain preserves recoverable PREPARED/PENDING witness and keeps FIRING
    @Test
    fun B06_snoozeCompensationUncertainPreservesRecoverableWitnessAndKeepsFiring() = runBlocking {
        val t1 = baseWallMs
        val snoozeAt = t1 + 300_000L
        val alarm = saveTestAlarm(alarmId = 95_006L, generation = 1, nextTriggerTime = t1)
        val fireId = AlarmFireDismissContract.fireId(alarm.id, t1)
        val scheduler = buildRealScheduler()
        val (controller, service) = buildService(schedulerOverride = scheduler)
        val observed = CopyOnWriteArrayList<Pair<BridgeAction, Boolean>>()
        service.testOnBridgeBoundaryChecked = { action, active -> observed.add(action to active) }

        try {
            val startLatch = CompletableDeferred<Unit>()
            service.testStartAlarmCompletionLatch = startLatch
            service.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarm.id, t1, fireId, expectedGeneration = alarm.generation),
                0, 1
            )
            awaitLatch(startLatch)
            val session = sessionRepository.getActiveSessionsForAlarm(alarm.id).single()

            setFieldIfPresent(scheduler, "testCanonicalSnoozeIssuedCasOverride", suspend { 0 })
            setFieldIfPresent(scheduler, "testCanonicalSnoozeOsCancelException", { RuntimeException("IPC_CANCEL_FAILED") })

            val snoozeLatch = CompletableDeferred<Unit>()
            service.testOnSnoozeActionCompletionLatch = snoozeLatch
            service.onStartCommand(
                AlarmFireDismissContract.snoozeServiceIntent(context, alarm.id, t1, fireId, snoozeAtMillis = snoozeAt),
                0, 2
            )
            awaitLatch(snoozeLatch)

            assertFalse("bridge.onSnooze must NOT run on CompensationUncertain", observed.any { it.first == BridgeAction.SNOOZE })
            val occ = issuedOccurrenceDao.getOccurrencesByAlarmAndScheduledAt(alarm.id, snoozeAt).single()
            assertEquals(IssuedOccurrence.STATUS_PREPARED, occ.status)
            assertEquals(IssuedOccurrence.OUTCOME_PENDING, occ.outcome)
            assertEquals(session.admissionKey, occ.authorityInstanceToken)
            val intent = durableIntentDao.getIntentByToken(occ.issueToken)!!
            assertEquals("SNOOZE", intent.operationKind)
            assertEquals(DurableOperationIntent.PHASE_PENDING, intent.phase)

            assertEquals(AlarmSessionState.FIRING.name, sessionRepository.getSessionById(session.sessionId)?.sessionState)
            assertEquals("FIRING", AlarmService.activeAlarm.get()?.state)
            assertTrue(service.testAudioStarted.get())
            assertFalse(shadowOf(service).isStoppedBySelf)
            assertTrue(
                incidentRepository.getRecent(20).any {
                    it.alarmId == alarm.id &&
                        it.status == AlarmIncidentEvent.STATUS_FAILED &&
                        it.reasonCode == "SNOOZE_COMPENSATION_UNCERTAIN"
                }
            )
        } finally {
            setFieldIfPresent(scheduler, "testCanonicalSnoozeIssuedCasOverride", null)
            setFieldIfPresent(scheduler, "testCanonicalSnoozeOsCancelException", null)
            controller.destroy()
        }
    }

    // B07: SnoozeRefire preserves same Session continuity (SNOOZED -> FIRING, snoozeCount preserved, ISSUED -> ADMITTED)
    @Test
    fun B07_snoozeRefireMaintainsSameSessionContinuityAndAdmitsToken() = runBlocking {
        val t1 = baseWallMs
        val snoozeAt = t1 + 300_000L
        val alarm = saveTestAlarm(alarmId = 95_007L, generation = 3, nextTriggerTime = t1)
        val fireId1 = AlarmFireDismissContract.fireId(alarm.id, t1)
        val scheduler = buildRealScheduler()

        val (c1, s1) = buildService(schedulerOverride = scheduler)
        val originalSessionId: String
        val snoozeToken: String
        try {
            val l1 = CompletableDeferred<Unit>()
            s1.testStartAlarmCompletionLatch = l1
            s1.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarm.id, t1, fireId1, expectedGeneration = alarm.generation),
                0, 1
            )
            awaitLatch(l1)
            originalSessionId = sessionRepository.getActiveSessionsForAlarm(alarm.id).single().sessionId

            val l2 = CompletableDeferred<Unit>()
            s1.testOnSnoozeActionCompletionLatch = l2
            s1.onStartCommand(
                AlarmFireDismissContract.snoozeServiceIntent(context, alarm.id, t1, fireId1, snoozeAtMillis = snoozeAt),
                0, 2
            )
            awaitLatch(l2)

            val snoozed = sessionRepository.getSessionById(originalSessionId)!!
            assertEquals(AlarmSessionState.SNOOZED.name, snoozed.sessionState)
            assertEquals(1, snoozed.snoozeCount)
            assertEquals(snoozeAt, snoozed.refireEpochMs)
            snoozeToken = issuedOccurrenceDao.getOccurrencesByAlarmAndScheduledAt(alarm.id, snoozeAt).single().issueToken
            assertEquals(IssuedOccurrence.STATUS_ISSUED, issuedOccurrenceDao.getOccurrence(snoozeToken)?.status)
        } finally {
            c1.destroy()
        }

        // Fresh service instance handles tokenized snooze refire at snoozeAt
        AlarmService.clearUiGuardsForTesting()
        val (c2, s2) = buildService(
            schedulerOverride = scheduler,
            clockAndBoot = Triple(snoozeAt, baseElapsedMs + 300_000L, baseBootCount)
        )
        try {
            val l3 = CompletableDeferred<Unit>()
            s2.testStartAlarmCompletionLatch = l3
            s2.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(
                    context = context,
                    alarmId = alarm.id,
                    scheduledAt = snoozeAt,
                    fireId = AlarmFireDismissContract.fireId(alarm.id, snoozeAt),
                    expectedGeneration = alarm.generation,
                    issueToken = snoozeToken
                ),
                0, 3
            )
            awaitLatch(l3)

            assertEquals(1, countTableRows("alarm_sessions"))
            val refired = sessionRepository.getSessionById(originalSessionId)!!
            assertEquals(originalSessionId, refired.sessionId)
            assertEquals(AlarmSessionState.FIRING.name, refired.sessionState)
            assertEquals(1, refired.snoozeCount)
            assertEquals(0L, refired.refireEpochMs)
            assertEquals(3L, refired.sessionVersion)
            assertEquals(IssuedOccurrence.STATUS_ADMITTED, issuedOccurrenceDao.getOccurrence(snoozeToken)?.status)
            assertEquals(1, s2.currentSnoozeCount)
            assertTrue(s2.testAudioStarted.get())
            assertEquals("FIRING", AlarmService.activeAlarm.get()?.state)
        } finally {
            c2.destroy()
        }
    }

    // B08: Stale / revoked / post-terminal Snooze Token rejected without creating a new Session
    @Test
    fun B08_staleOrRevokedSnoozeTokenRejectedWithoutNewSession() = runBlocking {
        val t1 = baseWallMs
        val snoozeAt = t1 + 300_000L
        val alarm = saveTestAlarm(alarmId = 95_008L, generation = 2, nextTriggerTime = t1)
        val fireId = AlarmFireDismissContract.fireId(alarm.id, t1)
        val scheduler = buildRealScheduler()

        val (c1, s1) = buildService(schedulerOverride = scheduler)
        val revokedToken: String
        val terminatedSessionId: String
        try {
            val l1 = CompletableDeferred<Unit>()
            s1.testStartAlarmCompletionLatch = l1
            s1.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarm.id, t1, fireId, expectedGeneration = alarm.generation),
                0, 1
            )
            awaitLatch(l1)
            val s = sessionRepository.getActiveSessionsForAlarm(alarm.id).single()
            terminatedSessionId = s.sessionId

            val l2 = CompletableDeferred<Unit>()
            s1.testOnSnoozeActionCompletionLatch = l2
            s1.onStartCommand(
                AlarmFireDismissContract.snoozeServiceIntent(context, alarm.id, t1, fireId, snoozeAtMillis = snoozeAt),
                0, 2
            )
            awaitLatch(l2)
            revokedToken = issuedOccurrenceDao.getOccurrencesByAlarmAndScheduledAt(alarm.id, snoozeAt).single().issueToken

            // Cancel token & supersede session so token is REVOKED + session is COMPLETED
            scheduler.cancelCanonicalSnoozeTokenized(
                bridgeAuthority = activeAuthority,
                alarmId = alarm.id,
                snoozeIssueToken = revokedToken,
                expectedAlarmGeneration = alarm.generation,
                expectedSessionRevision = s.revision,
                expectedScheduledAt = snoozeAt
            )
            db.openHelper.writableDatabase.execSQL(
                "UPDATE alarm_sessions SET sessionState = 'COMPLETED', terminalReason = 'DISMISSED', completedAtEpochMs = ? WHERE sessionId = ?",
                arrayOf<Any>(t1 + 10_000L, terminatedSessionId)
            )
        } finally {
            c1.destroy()
        }

        AlarmService.activeAlarm.set(null)
        AlarmService.clearUiGuardsForTesting()
        val (c2, s2) = buildService(
            schedulerOverride = scheduler,
            clockAndBoot = Triple(snoozeAt, baseElapsedMs + 300_000L, baseBootCount)
        )
        try {
            val l3 = CompletableDeferred<Unit>()
            s2.testStartAlarmCompletionLatch = l3
            s2.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(
                    context = context,
                    alarmId = alarm.id,
                    scheduledAt = snoozeAt,
                    fireId = AlarmFireDismissContract.fireId(alarm.id, snoozeAt),
                    expectedGeneration = alarm.generation,
                    issueToken = revokedToken
                ),
                0, 4
            )
            awaitLatch(l3)

            assertEquals(1, countTableRows("alarm_sessions"))
            assertEquals(AlarmSessionState.COMPLETED.name, sessionRepository.getSessionById(terminatedSessionId)?.sessionState)
            assertFalse(s2.testAudioStarted.get())
            assertNull(AlarmService.activeAlarm.get())
            assertTrue(shadowOf(s2).isStoppedBySelf)
        } finally {
            c2.destroy()
        }
    }

    // B09: Legacy Normal R fires while SNOOZED distinguishes stale same-occurrence from legitimate T2
    @Test
    fun B09_legacyNormalRFiresWhileSnoozedDistinguishesStaleOccurrenceFromNewDistinctOccurrence() = runBlocking {
        val t1 = baseWallMs
        val snoozeAt = t1 + 300_000L
        val t2 = t1 + 86_400_000L
        val calculator = mockk<NextAlarmCalculator>(relaxed = true).apply {
            every { calculate(any(), any()) } returns t2
        }
        val alarm = saveTestAlarm(alarmId = 95_009L, generation = 1, nextTriggerTime = t2, repeating = true)
        val fireId1 = AlarmFireDismissContract.fireId(alarm.id, t1)
        val scheduler = buildRealScheduler(calculator = calculator)

        // Arm Legacy Normal R at T2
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

            val l2 = CompletableDeferred<Unit>()
            s1.testOnSnoozeActionCompletionLatch = l2
            s1.onStartCommand(
                AlarmFireDismissContract.snoozeServiceIntent(context, alarm.id, t1, fireId1, snoozeAtMillis = snoozeAt),
                0, 2
            )
            awaitLatch(l2)
            snoozeToken = issuedOccurrenceDao.getOccurrencesByAlarmAndScheduledAt(alarm.id, snoozeAt).single().issueToken
        } finally {
            c1.destroy()
        }

        // Verify R (data=null) and S (tokenized) coexist in OS AlarmManager
        assertEquals(2, shadowAlarmManager().scheduledAlarms.size)

        // 1. Stale trigger for T1 (same occurrence, no token) while SNOOZED must fail closed and preserve SNOOZED S1 + S PI
        AlarmService.clearUiGuardsForTesting()
        val (c2, s2) = buildService(
            schedulerOverride = scheduler,
            clockAndBoot = Triple(t1 + 60_000L, baseElapsedMs + 60_000L, baseBootCount)
        )
        try {
            val lStale = CompletableDeferred<Unit>()
            s2.testStartAlarmCompletionLatch = lStale
            s2.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarm.id, t1, fireId1, expectedGeneration = alarm.generation),
                0, 3
            )
            awaitLatch(lStale)

            assertEquals(1, countTableRows("alarm_sessions"))
            assertEquals(AlarmSessionState.SNOOZED.name, sessionRepository.getSessionById(session1Id)?.sessionState)
            assertEquals(IssuedOccurrence.STATUS_ISSUED, issuedOccurrenceDao.getOccurrence(snoozeToken)?.status)
            assertEquals(2, shadowAlarmManager().scheduledAlarms.size)
            assertFalse(s2.testAudioStarted.get())
        } finally {
            c2.destroy()
        }

        // 2. Legitimate new distinct occurrence T2 (tokenless Normal R) cleanly supersedes S1 and admits T2 without mixing snoozeCount
        AlarmService.clearUiGuardsForTesting()
        val (c3, s3) = buildService(
            schedulerOverride = scheduler,
            clockAndBoot = Triple(t2, baseElapsedMs + 86_400_000L, baseBootCount)
        )
        try {
            val lNew = CompletableDeferred<Unit>()
            s3.testStartAlarmCompletionLatch = lNew
            s3.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(
                    context = context,
                    alarmId = alarm.id,
                    scheduledAt = t2,
                    fireId = AlarmFireDismissContract.fireId(alarm.id, t2),
                    expectedGeneration = alarm.generation
                ),
                0, 4
            )
            awaitLatch(lNew)

            assertEquals(2, countTableRows("alarm_sessions"))
            val s1After = sessionRepository.getSessionById(session1Id)!!
            assertEquals(AlarmSessionState.COMPLETED.name, s1After.sessionState)
            assertEquals("ABSOLUTE_TIMEOUT", s1After.terminalReason)
            assertEquals(IssuedOccurrence.STATUS_REVOKED, issuedOccurrenceDao.getOccurrence(snoozeToken)?.status)

            val activeT2 = sessionRepository.getActiveSessionsForAlarm(alarm.id).single()
            assertNotEquals(session1Id, activeT2.sessionId)
            assertEquals(AlarmSessionState.FIRING.name, activeT2.sessionState)
            assertEquals(t2, activeT2.canonicalBaseTriggerMs)
            assertEquals(0, activeT2.snoozeCount)
            assertTrue(s3.testAudioStarted.get())
        } finally {
            c3.destroy()
        }
    }

    // B10: Dismiss CAS-before-teardown and CAS failure never destroys new session's OS reservation or projection
    @Test
    fun B10_dismissCasBeforeTeardownAndCasFailureNeverDestroysNewSession() = runBlocking {
        val t1 = baseWallMs
        val alarm = saveTestAlarm(alarmId = 95_010L, generation = 1, nextTriggerTime = t1, repeating = false)
        val fireId1 = AlarmFireDismissContract.fireId(alarm.id, t1)

        var sessionStateAtDataStoreClear: String? = null
        var sessionStateAtHandleAlarmFired: String? = null
        val prefs = buildPreferencesMock { snap, _ ->
            if (snap == null) {
                sessionStateAtDataStoreClear = runBlocking {
                    db.alarmSessionDao().getActiveSessionsForAlarm(alarm.id).singleOrNull()?.sessionState
                        ?: "COMPLETED_OR_ABSENT"
                }
            }
        }
        val schedulerSpy = mockk<AlarmScheduler>(relaxed = true).apply {
            coEvery { canScheduleExactAlarms() } returns true
            coEvery { handleAlarmFired(alarm.id, any()) } answers {
                sessionStateAtHandleAlarmFired = runBlocking {
                    db.alarmSessionDao().getActiveSessionsForAlarm(alarm.id).singleOrNull()?.sessionState
                        ?: "COMPLETED_OR_ABSENT"
                }
                ScheduleOutcome.NoArm(alarm.id, "ONE_SHOT_DISABLED")
            }
        }

        val (c1, s1) = buildService(schedulerOverride = schedulerSpy, prefsOverride = prefs)
        val sessionId1: String
        try {
            val l1 = CompletableDeferred<Unit>()
            s1.testStartAlarmCompletionLatch = l1
            s1.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarm.id, t1, fireId1, expectedGeneration = alarm.generation),
                0, 1
            )
            awaitLatch(l1)
            sessionId1 = sessionRepository.getActiveSessionsForAlarm(alarm.id).single().sessionId

            val dismissLatch = CompletableDeferred<Unit>()
            setFieldIfPresent(s1, "testOnDismissActionCompletionLatch", dismissLatch)
            s1.onStartCommand(
                AlarmFireDismissContract.dismissServiceIntent(context, alarm.id, t1, fireId1),
                0, 2
            )
            awaitLatch(dismissLatch)

            val done = sessionRepository.getSessionById(sessionId1)!!
            assertEquals(AlarmSessionState.COMPLETED.name, done.sessionState)
            assertEquals("DISMISSED", done.terminalReason)
            assertEquals("COMPLETED_OR_ABSENT", sessionStateAtDataStoreClear)
            assertEquals("COMPLETED_OR_ABSENT", sessionStateAtHandleAlarmFired)
            assertNull(AlarmService.activeAlarm.get())
            assertTrue(shadowOf(s1).isStoppedBySelf)
        } finally {
            c1.destroy()
        }

        // Subcase 2: Dismiss CAS failure (stale version in DB while new session B is active) must NOT destroy B's projection/OS reservation
        val t2 = t1 + 120_000L
        val calculator = mockk<NextAlarmCalculator>(relaxed = true).apply {
            every { calculate(any(), any()) } returns t2
        }
        val alarmB = saveTestAlarm(alarmId = 95_011L, generation = 1, nextTriggerTime = t2, repeating = true)
        val fireIdB = AlarmFireDismissContract.fireId(alarmB.id, t2)
        val realScheduler = buildRealScheduler(calculator = calculator)
        assertTrue(realScheduler.schedule(alarmB, requestWidgetUpdate = false).isArmed)

        var handleAlarmFiredCalledOnCasFailure = false
        val prefsB = buildPreferencesMock()
        val schedulerWrap = mockk<AlarmScheduler>(relaxed = true).apply {
            coEvery { handleAlarmFired(any(), any()) } answers {
                handleAlarmFiredCalledOnCasFailure = true
                ScheduleOutcome.NoArm(firstArg(), "UNEXPECTED")
            }
        }

        AlarmService.clearUiGuardsForTesting()
        val (c2, s2) = buildService(schedulerOverride = schedulerWrap, prefsOverride = prefsB)
        try {
            val lStartB = CompletableDeferred<Unit>()
            s2.testStartAlarmCompletionLatch = lStartB
            s2.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarmB.id, t2, fireIdB, expectedGeneration = alarmB.generation),
                0, 3
            )
            awaitLatch(lStartB)
            val sessionB = sessionRepository.getActiveSessionsForAlarm(alarmB.id).single()

            // Force DB version mismatch on sessionB so bridge.onStop returns ConflictRejected
            db.openHelper.writableDatabase.execSQL(
                "UPDATE alarm_sessions SET sessionVersion = sessionVersion + 5 WHERE sessionId = ?",
                arrayOf(sessionB.sessionId)
            )
            val dismissFailLatch = CompletableDeferred<Unit>()
            setFieldIfPresent(s2, "testOnDismissActionCompletionLatch", dismissFailLatch)
            s2.onStartCommand(
                AlarmFireDismissContract.dismissServiceIntent(context, alarmB.id, t2, fireIdB),
                0, 4
            )
            awaitLatch(dismissFailLatch)

            assertFalse("handleAlarmFired must NOT run when onStop CAS fails", handleAlarmFiredCalledOnCasFailure)
            assertEquals("FIRING", AlarmService.activeAlarm.get()?.state)
            assertEquals(alarmB.id, AlarmService.activeAlarm.get()?.alarmId)
            assertEquals(1, shadowAlarmManager().scheduledAlarms.size)
            assertTrue(s2.testAudioStarted.get())
            assertFalse(shadowOf(s2).isStoppedBySelf)
        } finally {
            c2.destroy()
        }
    }

    // B11 (KNO-164): Preemption across distinct alarmIds preserves A as FIRING in Room (non-terminating) and elects B via LIFO, then promotes A on B dismiss
    @Test
    fun B11_preemptionCrossAlarmIdAwaitsSupersedeAndCleanupBeforeNewAdmit() = runBlocking {
        val t1 = baseWallMs
        val t2 = t1 + 30_000L
        val alarmA = saveTestAlarm(alarmId = 95_012L, label = "Alarm A", nextTriggerTime = t1, repeating = false)
        val alarmB = saveTestAlarm(alarmId = 95_013L, label = "Alarm B", nextTriggerTime = t2, repeating = false)

        val trace = CopyOnWriteArrayList<String>()
        val scheduler = mockk<AlarmScheduler>(relaxed = true).apply {
            coEvery { handleAlarmFired(alarmA.id, t1) } answers {
                trace.add("A_FINALIZED")
                ScheduleOutcome.NoArm(alarmA.id, "ONE_SHOT_DISABLED")
            }
            coEvery { handleAlarmFired(alarmB.id, t2) } answers {
                trace.add("B_FINALIZED")
                ScheduleOutcome.NoArm(alarmB.id, "ONE_SHOT_DISABLED")
            }
        }
        val prefs = buildPreferencesMock { snap, _ ->
            if (snap?.state == "FIRING" && snap.alarmId == alarmB.id) {
                val bRow = runBlocking { sessionRepository.getActiveSessionsForAlarm(alarmB.id) }
                if (bRow.singleOrNull()?.sessionState == AlarmSessionState.FIRING.name) {
                    trace.add("B_PROJECTED_AFTER_CANONICAL_COMMIT")
                }
            }
        }

        val (controller, service) = buildService(schedulerOverride = scheduler, prefsOverride = prefs)
        val observed = CopyOnWriteArrayList<BridgeAction>()
        service.testOnBridgeBoundaryChecked = { action, active -> if (active) observed.add(action) }

        try {
            val lA = CompletableDeferred<Unit>()
            service.testStartAlarmCompletionLatch = lA
            service.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarmA.id, t1, expectedGeneration = alarmA.generation),
                0, 1
            )
            awaitLatch(lA)
            val sessionAId = sessionRepository.getActiveSessionsForAlarm(alarmA.id).single().sessionId

            val lB = CompletableDeferred<Unit>()
            service.testStartAlarmCompletionLatch = lB
            service.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarmB.id, t2, expectedGeneration = alarmB.generation),
                0, 2
            )
            awaitLatch(lB)

            val sessionA = sessionRepository.getSessionById(sessionAId)!!
            val sessionB = sessionRepository.getActiveSessionsForAlarm(alarmB.id).single()
            assertEquals(AlarmSessionState.FIRING.name, sessionA.sessionState)
            assertNull(sessionA.terminalReason)
            assertEquals(AlarmSessionState.FIRING.name, sessionB.sessionState)
            assertTrue(sessionB.creationSequence > sessionA.creationSequence)

            assertFalse("Cross-alarm preemption MUST NOT finalize A", trace.contains("A_FINALIZED"))
            assertTrue(trace.contains("B_PROJECTED_AFTER_CANONICAL_COMMIT"))
            assertFalse(observed.contains(BridgeAction.SUPERSEDE))
            assertEquals(alarmB.id, AlarmService.activeAlarm.get()?.alarmId)
            assertTrue(service.testAudioStarted.get())

            // Dismiss B -> promotes A back to FG without stopping FGS
            val dB = CompletableDeferred<Unit>()
            setFieldIfPresent(service, "testOnDismissActionCompletionLatch", dB)
            service.onStartCommand(
                AlarmFireDismissContract.dismissServiceIntent(context, alarmB.id, t2),
                0, 3
            )
            awaitLatch(dB)

            assertEquals(alarmA.id, AlarmService.activeAlarm.get()?.alarmId)
            assertEquals("FIRING", AlarmService.activeAlarm.get()?.state)
            assertTrue(service.testAudioStarted.get())
        } finally {
            controller.destroy()
        }
    }

    // B12: Preemption same-alarmId different occurrence awaited (including SNOOZED and FIRING)
    @Test
    fun B12_preemptionSameAlarmIdDifferentOccurrenceAwaitedIncludingSnoozedAndFiring() = runBlocking {
        val t1 = baseWallMs
        val t2 = t1 + 60_000L
        val t3 = t2 + 120_000L
        val snoozeAt = t2 + 300_000L
        val alarm = saveTestAlarm(alarmId = 95_014L, generation = 1, nextTriggerTime = t1, repeating = true)
        val scheduler = buildRealScheduler()

        val (controller, service) = buildService(schedulerOverride = scheduler)
        try {
            // 1. T1 FIRING -> preempted by T2 (same alarmId, FIRING)
            val l1 = CompletableDeferred<Unit>()
            service.testStartAlarmCompletionLatch = l1
            service.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarm.id, t1, expectedGeneration = alarm.generation),
                0, 1
            )
            awaitLatch(l1)
            val s1Id = sessionRepository.getActiveSessionsForAlarm(alarm.id).single().sessionId

            val l2 = CompletableDeferred<Unit>()
            service.testStartAlarmCompletionLatch = l2
            service.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarm.id, t2, expectedGeneration = alarm.generation),
                0, 2
            )
            awaitLatch(l2)

            val s1 = sessionRepository.getSessionById(s1Id)!!
            assertEquals(AlarmSessionState.COMPLETED.name, s1.sessionState)
            assertEquals("SUPERSEDED", s1.terminalReason)
            val s2 = sessionRepository.getActiveSessionsForAlarm(alarm.id).single()
            assertEquals(t2, s2.canonicalBaseTriggerMs)
            assertEquals(AlarmSessionState.FIRING.name, s2.sessionState)

            // 2. Snooze T2 -> SNOOZED, then preempt with T3 (same alarmId, SNOOZED)
            val lSnooze = CompletableDeferred<Unit>()
            service.testOnSnoozeActionCompletionLatch = lSnooze
            service.onStartCommand(
                AlarmFireDismissContract.snoozeServiceIntent(context, alarm.id, t2, snoozeAtMillis = snoozeAt),
                0, 3
            )
            awaitLatch(lSnooze)
            val snoozeToken = issuedOccurrenceDao.getOccurrencesByAlarmAndScheduledAt(alarm.id, snoozeAt).single().issueToken
            assertEquals(1, shadowAlarmManager().scheduledAlarms.size)

            AlarmService.clearUiGuardsForTesting()
            val (c2, service2) = buildService(
                schedulerOverride = scheduler,
                clockAndBoot = Triple(t3, baseElapsedMs + 180_000L, baseBootCount)
            )
            try {
                val l3 = CompletableDeferred<Unit>()
                service2.testStartAlarmCompletionLatch = l3
                service2.onStartCommand(
                    AlarmFireDismissContract.startServiceIntent(context, alarm.id, t3, expectedGeneration = alarm.generation),
                    0, 4
                )
                awaitLatch(l3)

                val s2After = sessionRepository.getSessionById(s2.sessionId)!!
                assertEquals(AlarmSessionState.COMPLETED.name, s2After.sessionState)
                assertEquals("SUPERSEDED", s2After.terminalReason)
                assertEquals(IssuedOccurrence.STATUS_REVOKED, issuedOccurrenceDao.getOccurrence(snoozeToken)?.status)
                assertEquals("Snooze token PI must be cancelled on same-alarmId SNOOZED preemption", 0, shadowAlarmManager().scheduledAlarms.size)

                val s3 = sessionRepository.getActiveSessionsForAlarm(alarm.id).single()
                assertEquals(t3, s3.canonicalBaseTriggerMs)
                assertEquals(AlarmSessionState.FIRING.name, s3.sessionState)
                assertEquals(0, s3.snoozeCount)
                assertTrue(alarmRepository.getById(alarm.id)!!.isEnabled)
            } finally {
                c2.destroy()
            }
        } finally {
            controller.destroy()
        }
    }

    // B13: Concurrent Snooze / Dismiss / Preemption serialized across different Service coroutines
    @Test
    fun B13_concurrentSnoozeDismissAndPreemptionSerializedSafely() = runBlocking {
        val t1 = baseWallMs
        val t2 = t1 + 60_000L
        val alarmA = saveTestAlarm(alarmId = 95_015L, generation = 1, nextTriggerTime = t1, repeating = true)
        val alarmB = saveTestAlarm(alarmId = 95_016L, generation = 1, nextTriggerTime = t2, repeating = true)
        val fireIdA = AlarmFireDismissContract.fireId(alarmA.id, t1)
        val scheduler = buildRealScheduler()

        val (controller, service) = buildService(schedulerOverride = scheduler)
        try {
            val lStart = CompletableDeferred<Unit>()
            service.testStartAlarmCompletionLatch = lStart
            service.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarmA.id, t1, fireIdA, expectedGeneration = alarmA.generation),
                0, 1
            )
            awaitLatch(lStart)
            val sessionAId = sessionRepository.getActiveSessionsForAlarm(alarmA.id).single().sessionId

            // Fire concurrent SNOOZE(A), DISMISS(A), and START(B) without idling looper between them
            val snoozeLatch = CompletableDeferred<Unit>()
            val dismissLatch = CompletableDeferred<Unit>()
            val startBLatch = CompletableDeferred<Unit>()
            service.testOnSnoozeActionCompletionLatch = snoozeLatch
            setFieldIfPresent(service, "testOnDismissActionCompletionLatch", dismissLatch)
            service.testStartAlarmCompletionLatch = startBLatch

            service.onStartCommand(
                AlarmFireDismissContract.snoozeServiceIntent(context, alarmA.id, t1, fireIdA, snoozeAtMillis = t1 + 300_000L),
                0, 2
            )
            service.onStartCommand(
                AlarmFireDismissContract.dismissServiceIntent(context, alarmA.id, t1, fireIdA),
                0, 3
            )
            service.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarmB.id, t2, expectedGeneration = alarmB.generation),
                0, 4
            )

            awaitLatch(snoozeLatch)
            awaitLatch(dismissLatch)
            awaitLatch(startBLatch)

            // Serialized execution guarantees consistent Room state:
            // B is FIRING, A is either COMPLETED(DISMISSED) or COMPLETED(SUPERSEDED) or SNOOZED (if snooze won first, cross-alarm B preserves A's SNOOZED or dismiss lost)
            val sessionA = sessionRepository.getSessionById(sessionAId)!!
            val sessionB = sessionRepository.getActiveSessionsForAlarm(alarmB.id).single()
            assertEquals(AlarmSessionState.FIRING.name, sessionB.sessionState)
            assertTrue(
                "Session A must be in a single clean canonical state, got ${sessionA.sessionState}/${sessionA.terminalReason}",
                (sessionA.sessionState == AlarmSessionState.COMPLETED.name &&
                    sessionA.terminalReason in setOf("DISMISSED", "SUPERSEDED")) ||
                    (sessionA.sessionState == AlarmSessionState.SNOOZED.name && shadowAlarmManager().scheduledAlarms.size == 1)
            )
            if (sessionA.sessionState == AlarmSessionState.COMPLETED.name) {
                assertEquals("Completed A must leave zero armed snooze tokens", 0, shadowAlarmManager().scheduledAlarms.size)
            }
        } finally {
            controller.destroy()
        }
    }

    // B14: Cold-start Service Room fallback for ACTION_SNOOZE and ACTION_DISMISS
    @Test
    fun B14_coldStartServiceRoomFallbackHandlesSnoozeAndDismissWithoutDataStore() = runBlocking {
        // Empty DataStore snapshot (simulates lost/missing DataStore after process death)
        val emptyPrefs = buildPreferencesMock()
        val scheduler = buildRealScheduler(prefs = emptyPrefs)

        // 1. Cold-start ACTION_SNOOZE
        val t1 = baseWallMs
        val snoozeAt = t1 + 300_000L
        val alarm1 = saveTestAlarm(alarmId = 95_017L, generation = 1, nextTriggerTime = t1)
        val fireId1 = AlarmFireDismissContract.fireId(alarm1.id, t1)
        val admit1 = activeBridge.onStart(
            BridgeStartRequest(
                alarm = alarm1,
                settings = AppSettings(autoSilenceMinutes = 10),
                effectiveNormalAutoSilenceMinutes = 10,
                fireId = fireId1,
                canonicalBaseTriggerMs = t1,
                scheduledTargetEpochMs = t1,
                nowWallClockMs = t1,
                elapsedRealtimeMs = baseElapsedMs,
                bootCount = baseBootCount,
                incomingExpectedGeneration = alarm1.generation
            )
        ) as SessionBridgeOutcome.CanonicalResult
        val s1Id = (admit1.outcome as SessionTransitionOutcome.Success).session.sessionId
        AlarmService.activeAlarm.set(null)

        val (c1, svc1) = buildService(schedulerOverride = scheduler, prefsOverride = emptyPrefs)
        try {
            val snoozeLatch = CompletableDeferred<Unit>()
            svc1.testOnSnoozeActionCompletionLatch = snoozeLatch
            svc1.onStartCommand(
                AlarmFireDismissContract.snoozeServiceIntent(context, alarm1.id, t1, fireId1, snoozeAtMillis = snoozeAt),
                0, 1
            )
            awaitLatch(snoozeLatch)

            val s1 = sessionRepository.getSessionById(s1Id)!!
            assertEquals(AlarmSessionState.SNOOZED.name, s1.sessionState)
            assertEquals(1, s1.snoozeCount)
            assertEquals(snoozeAt, s1.refireEpochMs)
            assertEquals(1, shadowAlarmManager().scheduledAlarms.size)
            assertTrue(shadowOf(svc1).isStoppedBySelf)
        } finally {
            c1.destroy()
        }

        // 2. Cold-start ACTION_DISMISS
        clearScheduledAlarms()
        AlarmService.activeAlarm.set(null)
        AlarmService.clearUiGuardsForTesting()
        val t2 = t1 + 60_000L
        val alarm2 = saveTestAlarm(alarmId = 95_018L, generation = 1, nextTriggerTime = t2, repeating = false)
        val fireId2 = AlarmFireDismissContract.fireId(alarm2.id, t2)
        val admit2 = activeBridge.onStart(
            BridgeStartRequest(
                alarm = alarm2,
                settings = AppSettings(autoSilenceMinutes = 10),
                effectiveNormalAutoSilenceMinutes = 10,
                fireId = fireId2,
                canonicalBaseTriggerMs = t2,
                scheduledTargetEpochMs = t2,
                nowWallClockMs = t2,
                elapsedRealtimeMs = baseElapsedMs + 60_000L,
                bootCount = baseBootCount,
                incomingExpectedGeneration = alarm2.generation
            )
        ) as SessionBridgeOutcome.CanonicalResult
        val s2Id = (admit2.outcome as SessionTransitionOutcome.Success).session.sessionId

        val (c2, svc2) = buildService(
            schedulerOverride = scheduler,
            prefsOverride = emptyPrefs,
            clockAndBoot = Triple(t2, baseElapsedMs + 60_000L, baseBootCount)
        )
        try {
            val dismissLatch = CompletableDeferred<Unit>()
            setFieldIfPresent(svc2, "testOnDismissActionCompletionLatch", dismissLatch)
            svc2.onStartCommand(
                AlarmFireDismissContract.dismissServiceIntent(context, alarm2.id, t2, fireId2),
                0, 2
            )
            awaitLatch(dismissLatch)

            val s2 = sessionRepository.getSessionById(s2Id)!!
            assertEquals(AlarmSessionState.COMPLETED.name, s2.sessionState)
            assertEquals("DISMISSED", s2.terminalReason)
            assertFalse(alarmRepository.getById(alarm2.id)!!.isEnabled)
            assertTrue(shadowOf(svc2).isStoppedBySelf)
        } finally {
            c2.destroy()
        }
    }

    // B15: FGS placeholder lifecycle parity (<5s synchronous placeholder, clean stopForeground + stopSelf on reject/dismiss/snooze)
    @Test
    fun B15_fgsPlaceholderLifecycleParityAcrossRejectDismissAndSnooze() = runBlocking {
        val t1 = baseWallMs
        val alarm = saveTestAlarm(alarmId = 95_019L, generation = 5, nextTriggerTime = t1)
        val fireId = AlarmFireDismissContract.fireId(alarm.id, t1)
        val scheduler = buildRealScheduler()

        // 1. Rejected START still gets synchronous placeholder FGS and cleans up stopForeground + stopSelf
        val (cReject, svcReject) = buildService(schedulerOverride = scheduler)
        try {
            val lReject = CompletableDeferred<Unit>()
            svcReject.testStartAlarmCompletionLatch = lReject
            svcReject.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarm.id, t1, fireId, expectedGeneration = 4),
                0, 1
            )
            assertNotNull("Placeholder FGS must start synchronously inside onStartCommand", shadowOf(svcReject).lastForegroundNotification)
            awaitLatch(lReject)
            assertTrue(shadowOf(svcReject).isForegroundStopped)
            assertNull(shadowOf(svcReject).lastForegroundNotification)
            assertTrue(shadowOf(svcReject).isStoppedBySelf)
        } finally {
            cReject.destroy()
        }

        // 2. Accepted START -> SNOOZE cleans up FGS + stopSelf
        AlarmService.clearUiGuardsForTesting()
        val (cSnooze, svcSnooze) = buildService(schedulerOverride = scheduler)
        try {
            val lStart = CompletableDeferred<Unit>()
            svcSnooze.testStartAlarmCompletionLatch = lStart
            svcSnooze.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarm.id, t1, fireId, expectedGeneration = 5),
                0, 2
            )
            assertNotNull(shadowOf(svcSnooze).lastForegroundNotification)
            awaitLatch(lStart)

            val lSnooze = CompletableDeferred<Unit>()
            svcSnooze.testOnSnoozeActionCompletionLatch = lSnooze
            svcSnooze.onStartCommand(
                AlarmFireDismissContract.snoozeServiceIntent(context, alarm.id, t1, fireId, snoozeAtMillis = t1 + 300_000L),
                0, 3
            )
            awaitLatch(lSnooze)
            assertTrue(shadowOf(svcSnooze).isForegroundStopped)
            assertNull(shadowOf(svcSnooze).lastForegroundNotification)
            assertTrue(shadowOf(svcSnooze).isStoppedBySelf)
        } finally {
            cSnooze.destroy()
        }

        // 3. Accepted START -> DISMISS cleans up FGS + stopSelf
        clearAllCanonicalTables()
        clearScheduledAlarms()
        AlarmService.activeAlarm.set(null)
        AlarmService.clearUiGuardsForTesting()
        val t2 = t1 + 60_000L
        val fireId2 = AlarmFireDismissContract.fireId(alarm.id, t2)
        val (cDismiss, svcDismiss) = buildService(schedulerOverride = scheduler)
        try {
            val lStart2 = CompletableDeferred<Unit>()
            svcDismiss.testStartAlarmCompletionLatch = lStart2
            svcDismiss.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarm.id, t2, fireId2, expectedGeneration = 5),
                0, 4
            )
            assertNotNull(shadowOf(svcDismiss).lastForegroundNotification)
            awaitLatch(lStart2)

            val lDismiss = CompletableDeferred<Unit>()
            setFieldIfPresent(svcDismiss, "testOnDismissActionCompletionLatch", lDismiss)
            svcDismiss.onStartCommand(
                AlarmFireDismissContract.dismissServiceIntent(context, alarm.id, t2, fireId2),
                0, 5
            )
            awaitLatch(lDismiss)
            assertTrue(shadowOf(svcDismiss).isForegroundStopped)
            assertNull(shadowOf(svcDismiss).lastForegroundNotification)
            assertTrue(shadowOf(svcDismiss).isStoppedBySelf)
        } finally {
            cDismiss.destroy()
        }
    }
}
