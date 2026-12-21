package com.sysadmindoc.alarmclock.domain.session

import android.Manifest
import android.app.AlarmManager
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.workDataOf
import com.sysadmindoc.alarmclock.AlarmClockApp
import com.sysadmindoc.alarmclock.MainActivity
import com.sysadmindoc.alarmclock.data.local.AlarmDatabase
import com.sysadmindoc.alarmclock.data.local.DurableOperationIntentDao
import com.sysadmindoc.alarmclock.data.local.IssuedOccurrenceDao
import com.sysadmindoc.alarmclock.data.local.entity.AlarmEvent
import com.sysadmindoc.alarmclock.data.local.entity.AlarmSessionEntity
import com.sysadmindoc.alarmclock.data.local.entity.ScheduleAuthorityMeta
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.data.preferences.AppSettings
import com.sysadmindoc.alarmclock.data.preferences.PreferencesManager
import com.sysadmindoc.alarmclock.data.repository.ActiveSessionMutationBlockedException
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
import com.sysadmindoc.alarmclock.domain.evaluator.DurableOneTimeOverrideAdapter
import com.sysadmindoc.alarmclock.domain.evaluator.OneTimeOverrideOutcome
import com.sysadmindoc.alarmclock.receiver.SnoozeCountdownReceiver
import com.sysadmindoc.alarmclock.service.AlarmFireDismissContract
import com.sysadmindoc.alarmclock.service.AlarmFullScreenFallback
import com.sysadmindoc.alarmclock.service.AlarmRuntimeState
import com.sysadmindoc.alarmclock.service.AlarmService
import com.sysadmindoc.alarmclock.service.AlarmServiceCallbackPolicy
import com.sysadmindoc.alarmclock.ui.alarmedit.AlarmEditViewModel
import com.sysadmindoc.alarmclock.ui.alarmfiring.AlarmFiringActivity
import com.sysadmindoc.alarmclock.ui.alarmfiring.AlarmFiringViewModel
import com.sysadmindoc.alarmclock.ui.alarmlist.AlarmListViewModel
import com.sysadmindoc.alarmclock.worker.WakeConfirmOccurrenceStore
import com.sysadmindoc.alarmclock.worker.WakeConfirmWorker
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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import java.time.DayOfWeek
import java.time.LocalTime

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class Kno42CanonicalWakeCheckTest {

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
    private lateinit var mockWorkManager: androidx.work.WorkManager

    private val createdAlarmIds = mutableListOf<Long>()
    private val baseWallMs = 1_880_000_000_000L
    private val baseElapsedMs = 1_200_000L
    private val baseBootCount = 31L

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

        mockWorkManager = mockk(relaxed = true)
        val successFuture = androidx.work.impl.utils.futures.SettableFuture
            .create<androidx.work.Operation.State.SUCCESS>()
            .apply { set(androidx.work.Operation.SUCCESS) }
        val okOp = object : androidx.work.Operation {
            override fun getState(): androidx.lifecycle.LiveData<androidx.work.Operation.State> =
                androidx.lifecycle.MutableLiveData(androidx.work.Operation.SUCCESS)

            override fun getResult(): com.google.common.util.concurrent.ListenableFuture<androidx.work.Operation.State.SUCCESS> =
                successFuture
        }
        every {
            mockWorkManager.enqueueUniqueWork(
                any<String>(),
                any<androidx.work.ExistingWorkPolicy>(),
                any<androidx.work.OneTimeWorkRequest>()
            )
        } returns okOp
        mockkStatic(androidx.work.WorkManager::class)
        every { androidx.work.WorkManager.getInstance(any<Context>()) } returns mockWorkManager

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
        if (!db.isOpen) {
            runCatching { db.openHelper.setWriteAheadLoggingEnabled(false) }
        }
        clearAllCanonicalTables()
        db.openHelper.writableDatabase.execSQL("DELETE FROM alarms")
        db.openHelper.writableDatabase.execSQL("DELETE FROM alarm_events")
        db.openHelper.writableDatabase.execSQL("DELETE FROM alarm_incident_events")
        clearScheduledAlarms()
        WakeConfirmOccurrenceStore.resetSeamsForTesting()
        com.sysadmindoc.alarmclock.receiver.testWakeCheckRefireServiceStarter = null
        com.sysadmindoc.alarmclock.receiver.testWakeCheckRefireBridgeProvider = null
        com.sysadmindoc.alarmclock.receiver.testWakeCheckRefirePreferencesManager = null
        com.sysadmindoc.alarmclock.receiver.testCanonicalBridgeAuthorityOverride = null
        AlarmScheduler.testWakeCheckRefireOsScheduleOverride = null
        AlarmService.activeAlarm.set(null)
        AlarmService.activeCanonicalEnvelope.value = null
        AlarmService.clearUiGuardsForTesting()
        AlarmServiceCallbackPolicy.defaultTracker.resetState()
        AlarmFullScreenFallback.clearForTesting()
        context.getSystemService(NotificationManager::class.java).cancelAll()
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
        WakeConfirmOccurrenceStore.resetSeamsForTesting()
        com.sysadmindoc.alarmclock.receiver.testWakeCheckRefireServiceStarter = null
        com.sysadmindoc.alarmclock.receiver.testWakeCheckRefireBridgeProvider = null
        com.sysadmindoc.alarmclock.receiver.testWakeCheckRefirePreferencesManager = null
        com.sysadmindoc.alarmclock.receiver.testCanonicalBridgeAuthorityOverride = null
        AlarmScheduler.testWakeCheckRefireOsScheduleOverride = null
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

    private suspend fun ensureAuthorityMeta() {
        db.scheduleAuthorityDao().insertMeta(
            ScheduleAuthorityMeta(id = 1, restoreEpoch = 7L, bootstrapState = "INITIALIZED")
        )
    }

    private suspend fun insertTestAlarm(
        id: Long,
        hour: Int = 7,
        minute: Int = 0,
        label: String = "Morning Wake Check",
        repeatDays: Set<DayOfWeek> = emptySet(),
        wakeConfirmEnabled: Boolean = true,
        wakeConfirmDelayMinutes: Int = 5,
        snoozeDurationMinutes: Int = 5,
        maxSnoozeCount: Int = 3,
        challengeType: String = "MATH_EASY",
        isQuickAlarm: Boolean = false,
        nextTriggerTime: Long = baseWallMs
    ): Alarm {
        ensureAuthorityMeta()
        val raw = Alarm(
            id = id,
            hour = hour,
            minute = minute,
            label = label,
            isEnabled = true,
            repeatDays = repeatDays,
            ringtoneUri = "silent",
            vibrationEnabled = false,
            wakeConfirmEnabled = wakeConfirmEnabled,
            wakeConfirmDelayMinutes = wakeConfirmDelayMinutes,
            snoozeDurationMinutes = snoozeDurationMinutes,
            maxSnoozeCount = maxSnoozeCount,
            challengeType = challengeType,
            kind = if (isQuickAlarm) Alarm.KIND_QUICK else Alarm.KIND_NORMAL,
            quickTriggerEpochMs = if (isQuickAlarm) nextTriggerTime else 0L,
            nextTriggerTime = nextTriggerTime,
            generation = 1,
            revision = 1,
            scheduleKind = if (repeatDays.isNotEmpty()) Alarm.SCHEDULE_KIND_REPEATING else Alarm.SCHEDULE_KIND_ONE_TIME
        )
        val savedId = alarmRepository.save(raw)
        createdAlarmIds.add(savedId)
        return alarmRepository.getById(savedId)!!
    }

    private fun buildRealScheduler(
        prefs: PreferencesManager = createMockPreferences()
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

    private fun configureServiceHarness(
        service: AlarmService,
        wallClock: () -> Long,
        elapsedClock: () -> Long,
        bootClock: () -> Long = { baseBootCount },
        bridgeProvider: (() -> AlarmSessionRuntimeBridge?)? = { activeBridge },
        resolutionOverride: CanonicalBridgeResolution = CanonicalBridgeResolution.Active(activeBridge)
    ) {
        val prefs = createMockPreferences()
        service.repository = alarmRepository
        service.alarmScheduler = buildRealScheduler(prefs)
        service.alarmIncidentRepository = incidentRepository
        service.eventRepository = eventRepository
        service.preferencesManager = prefs
        service.outputAuthorityGate = SharedOutputAuthorityGate(
            bootCount = baseBootCount,
            processSessionToken = "kno42-runtime-test"
        ).apply { isEnabled = false }
        service.webhookService = mockk(relaxed = true)
        service.wearNextAlarmBridge = mockk(relaxed = true)
        service.dismissActionExecutor = mockk(relaxed = true)
        service.weatherRepository = mockk(relaxed = true)
        service.calendarRepository = mockk(relaxed = true)
        service.testCanonicalBridgeProvider = bridgeProvider
        service.testCanonicalBridgeResolutionOverride = { resolutionOverride }
        service.testClockAndBootProvider = { Triple(wallClock(), elapsedClock(), bootClock()) }
    }

    private suspend fun runServiceStartAndAwait(
        controller: ServiceController<AlarmService>,
        intent: Intent,
        latchSetter: (AlarmService, CompletableDeferred<Unit>) -> Unit
    ) {
        val latch = CompletableDeferred<Unit>()
        latchSetter(controller.get(), latch)
        controller.withIntent(intent).startCommand(0, 1)
        withTimeout(5_000L) {
            while (!latch.isCompleted) {
                ShadowLooper.idleMainLooper()
                delay(10L)
            }
        }
        ShadowLooper.idleMainLooper()
    }

    private fun buildWakeConfirmWorker(
        sessionId: String,
        phase: String,
        version: Long,
        wallClock: () -> Long,
        elapsedClock: () -> Long,
        bootClock: () -> Long = { baseBootCount },
        bridge: AlarmSessionRuntimeBridge = activeBridge,
        startedServiceIntents: MutableList<Intent> = mutableListOf()
    ): WakeConfirmWorker {
        val worker = TestListenableWorkerBuilder<WakeConfirmWorker>(context)
            .setInputData(
                workDataOf(
                    WakeConfirmWorker.KEY_CANONICAL_SESSION_ID to sessionId,
                    WakeConfirmWorker.KEY_CANONICAL_PHASE to phase,
                    WakeConfirmWorker.KEY_CANONICAL_VERSION to version
                )
            )
            .setWorkerFactory(object : androidx.work.WorkerFactory() {
                override fun createWorker(
                    appContext: Context,
                    workerClassName: String,
                    workerParameters: androidx.work.WorkerParameters
                ): ListenableWorker = WakeConfirmWorker(
                    context = appContext,
                    workerParams = workerParameters,
                    alarmRepository = alarmRepository,
                    preferencesManager = appEntryPoint.preferencesManager(),
                    alarmIncidentRepository = incidentRepository
                )
            })
            .build()
        worker.testCanonicalBridgeProvider = { bridge }
        worker.testCanonicalBridgeResolutionOverride = CanonicalBridgeResolution.Active(bridge)
        worker.testClockAndBootProvider = { Triple(wallClock(), elapsedClock(), bootClock()) }
        worker.testStartForegroundServiceOverride = { intent -> startedServiceIntents.add(intent) }
        return worker
    }

    private fun scheduledWakeCheckRefireBroadcasts(): List<Intent> {
        val shadowAm = shadowOf(context.getSystemService(AlarmManager::class.java))
        return shadowAm.scheduledAlarms.mapNotNull { scheduled ->
            val saved = shadowOf(scheduled.operation).savedIntent
            if (saved.action == AlarmService.ACTION_WAKE_CHECK_REFIRE) saved else null
        }
    }

    private fun dispatchScheduledWakeCheckRefiresViaReceiver(): List<Intent> {
        val broadcasts = scheduledWakeCheckRefireBroadcasts()
        val startedServices = mutableListOf<Intent>()
        val prevAuthority = com.sysadmindoc.alarmclock.receiver.testCanonicalBridgeAuthorityOverride
        val prevStarter = com.sysadmindoc.alarmclock.receiver.testWakeCheckRefireServiceStarter
        com.sysadmindoc.alarmclock.receiver.testCanonicalBridgeAuthorityOverride = activeAuthority
        com.sysadmindoc.alarmclock.receiver.testWakeCheckRefireServiceStarter = { svcIntent ->
            startedServices.add(svcIntent)
        }
        try {
            broadcasts.forEach { broadcastIntent ->
                com.sysadmindoc.alarmclock.receiver.AlarmReceiver().onReceive(context, broadcastIntent)
            }
        } finally {
            com.sysadmindoc.alarmclock.receiver.testWakeCheckRefireServiceStarter = prevStarter
            com.sysadmindoc.alarmclock.receiver.testCanonicalBridgeAuthorityOverride = prevAuthority
        }
        return startedServices
    }

    private fun createMockPreferences(
        settings: AppSettings = AppSettings(
            autoSilenceMinutes = 10,
            defaultSnoozeDuration = 5
        )
    ): PreferencesManager {
        val flow = MutableStateFlow(settings)
        return mockk<PreferencesManager>(relaxed = true).apply {
            every { isSettingsLoaded } returns true
            every { this@apply.settings } returns flow
            every { getCachedSettings() } returns flow.value
            coEvery { getCurrentSettings() } returns flow.value
            every { enqueueActiveAlarmUpdate(any(), any(), any()) } answers {
                thirdArg<CompletableDeferred<PreferencesManager.ActiveAlarmUpdateResult>?>()
                    ?.complete(PreferencesManager.ActiveAlarmUpdateResult.COMMITTED)
                true
            }
        }
    }

    @Test
    fun `happy path firing to stop to wake check waiting to active to wake up completes session`() : Unit = runBlocking {
        var nowWall = baseWallMs
        var nowElapsed = baseElapsedMs
        val alarm = insertTestAlarm(
            id = 4201L,
            repeatDays = emptySet(),
            wakeConfirmEnabled = true,
            wakeConfirmDelayMinutes = 5,
            challengeType = "NONE"
        )
        val schedAt = alarm.nextTriggerTime
        val fireId = AlarmFireDismissContract.fireId(alarm.id, schedAt)

        val nm = context.getSystemService(NotificationManager::class.java)
        assertEquals(0, shadowOf(nm).allNotifications.size)

        val controller = Robolectric.buildService(AlarmService::class.java)
        controller.create()
        val service = controller.get()
        configureServiceHarness(service, { nowWall }, { nowElapsed })

        runServiceStartAndAwait(
            controller,
            AlarmFireDismissContract.startServiceIntent(context, alarm.id, schedAt, fireId)
        ) { svc, d -> svc.testStartAlarmCompletionLatch = d }

        val firingEnv = AlarmService.activeCanonicalEnvelope.value
        assertNotNull(firingEnv)
        assertTrue(firingEnv!!.hasOperationalLease)

        // Stop -> WAKE_CHECK_WAITING (one-shot alarm must remain enabled until COMPLETED)
        nowWall += 5_000L
        nowElapsed += 5_000L
        val dismissIntent = AlarmFireDismissContract.dismissServiceIntent(
            context = context,
            alarmId = alarm.id,
            scheduledAt = schedAt,
            fireId = fireId,
            canonicalEnvelope = firingEnv
        )
        runServiceStartAndAwait(controller, dismissIntent) { svc, d ->
            svc.testOnDismissActionCompletionLatch = d
        }

        val waitingSession = sessionRepository.getSessionById(firingEnv.sessionId)!!
        assertEquals(AlarmSessionState.WAKE_CHECK_WAITING.name, waitingSession.sessionState)
        assertEquals(baseWallMs + 5_000L + 5 * 60_000L, waitingSession.refireEpochMs)
        assertNull(AlarmService.activeAlarm.get())
        assertTrue(alarmRepository.getById(alarm.id)!!.isEnabled)
        // Legacy WakeConfirmOccurrenceStore MUST remain completely untouched in Canonical mode
        assertNull(WakeConfirmOccurrenceStore.findRecord(context, alarm.id, schedAt))
        // Zero notifications during WAKE_CHECK_WAITING
        assertEquals(0, shadowOf(nm).allNotifications.size)

        // Advance to checkAt -> WakeConfirmWorker ACTIVATE -> WAKE_CHECK_ACTIVE + nav-only notification
        nowWall = waitingSession.refireEpochMs
        nowElapsed += 5 * 60_000L
        val activateWorker = buildWakeConfirmWorker(
            sessionId = waitingSession.sessionId,
            phase = WakeConfirmWorker.PHASE_ACTIVATE,
            version = waitingSession.sessionVersion,
            wallClock = { nowWall },
            elapsedClock = { nowElapsed }
        )
        assertEquals(ListenableWorker.Result.success(), activateWorker.doWork())

        val activeSession = sessionRepository.getSessionById(waitingSession.sessionId)!!
        assertEquals(AlarmSessionState.WAKE_CHECK_ACTIVE.name, activeSession.sessionState)
        assertEquals(nowWall + 60_000L, activeSession.wakeCheckDeadlineEpochMs)

        // Navigation-only notification with read-only CanonicalEnvelope (zero action buttons, zero lease extras)
        val notifications = shadowOf(nm).allNotifications
        assertEquals(1, notifications.size)
        val notif = notifications.single()
        assertEquals(0, notif.actions?.size ?: 0)
        val contentIntent = shadowOf(notif.contentIntent).savedIntent
        val notifEnv = AlarmFireDismissContract.CanonicalEnvelope.fromIntent(contentIntent)
        assertNotNull(notifEnv)
        assertTrue(notifEnv!!.isValid)
        assertFalse(notifEnv.hasOperationalLease)
        assertEquals(AlarmSessionState.WAKE_CHECK_ACTIVE.name, contentIntent.getStringExtra(AlarmService.EXTRA_ALARM_STATE))

        // Published operational envelope allows AlarmFiringActivity -> Wake Up -> COMPLETED
        val activeEnv = AlarmService.activeCanonicalEnvelope.value!!
        assertTrue(activeEnv.hasOperationalLease)
        assertEquals(activeSession.sessionId, activeEnv.sessionId)

        nowWall += 10_000L
        nowElapsed += 10_000L
        val wakeUpController = Robolectric.buildService(AlarmService::class.java)
        wakeUpController.create()
        configureServiceHarness(wakeUpController.get(), { nowWall }, { nowElapsed })
        val wakeUpIntent = AlarmFireDismissContract.wakeUpServiceIntent(
            context = context,
            alarmId = alarm.id,
            scheduledAt = schedAt,
            fireId = fireId,
            canonicalEnvelope = activeEnv,
            actionRequestId = "req-wake-1"
        )
        runServiceStartAndAwait(wakeUpController, wakeUpIntent) { svc, d ->
            svc.testOnWakeUpActionCompletionLatch = d
        }

        val completedSession = sessionRepository.getSessionById(activeSession.sessionId)!!
        assertEquals(AlarmSessionState.COMPLETED.name, completedSession.sessionState)
        assertEquals("DISMISSED", completedSession.terminalReason)
        // One-time alarm is disabled ONLY upon COMPLETED
        assertFalse(alarmRepository.getById(alarm.id)!!.isEnabled)
        // Wake Check notification cleared
        assertEquals(0, shadowOf(nm).allNotifications.size)
        assertEquals(1, db.alarmEventDao().countDismissedByOccurrence(alarm.id, schedAt))
        assertEquals(0, db.alarmEventDao().missedCountForAlarm(alarm.id, 0L))

        controller.destroy()
        wakeUpController.destroy()
    }

    @Test
    fun `wake check pass after snooze refire anchors dismissed history at canonicalBaseTriggerMs`() : Unit = runBlocking {
        var nowWall = baseWallMs
        var nowElapsed = baseElapsedMs
        val alarm = insertTestAlarm(
            id = 4210L,
            repeatDays = emptySet(),
            wakeConfirmEnabled = true,
            wakeConfirmDelayMinutes = 3,
            snoozeDurationMinutes = 5,
            maxSnoozeCount = 3,
            challengeType = "NONE"
        )
        val schedAt = alarm.nextTriggerTime
        val fireId = AlarmFireDismissContract.fireId(alarm.id, schedAt)

        val controller = Robolectric.buildService(AlarmService::class.java).apply { create() }
        configureServiceHarness(controller.get(), { nowWall }, { nowElapsed })
        runServiceStartAndAwait(
            controller,
            AlarmFireDismissContract.startServiceIntent(context, alarm.id, schedAt, fireId)
        ) { svc, d -> svc.testStartAlarmCompletionLatch = d }

        val firingEnv1 = AlarmService.activeCanonicalEnvelope.value!!
        nowWall += 5_000L
        nowElapsed += 5_000L
        runServiceStartAndAwait(
            controller,
            AlarmFireDismissContract.snoozeServiceIntent(context, alarm.id, schedAt, fireId, canonicalEnvelope = firingEnv1)
        ) { svc, d -> svc.testOnSnoozeActionCompletionLatch = d }

        val snoozed = sessionRepository.getSessionById(firingEnv1.sessionId)!!
        val refireAt = snoozed.refireEpochMs
        val refireFireId = AlarmFireDismissContract.fireId(alarm.id, refireAt)
        nowWall = refireAt
        nowElapsed += 5 * 60_000L
        val snoozeIssueToken = issuedOccurrenceDao
            .getOccurrencesByAlarmAndScheduledAt(alarm.id, refireAt)
            .firstOrNull { it.status == com.sysadmindoc.alarmclock.data.local.entity.IssuedOccurrence.STATUS_ISSUED }
            ?.issueToken
        assertNotNull(snoozeIssueToken)
        runServiceStartAndAwait(
            controller,
            AlarmFireDismissContract.startServiceIntent(context, alarm.id, refireAt, refireFireId).apply {
                putExtra(AlarmScheduler.EXTRA_ISSUE_TOKEN, snoozeIssueToken)
            }
        ) { svc, d -> svc.testStartAlarmCompletionLatch = d }

        val firingEnv2 = AlarmService.activeCanonicalEnvelope.value!!
        nowWall += 5_000L
        nowElapsed += 5_000L
        runServiceStartAndAwait(
            controller,
            AlarmFireDismissContract.dismissServiceIntent(context, alarm.id, refireAt, refireFireId, canonicalEnvelope = firingEnv2)
        ) { svc, d -> svc.testOnDismissActionCompletionLatch = d }

        val waiting = sessionRepository.getSessionById(firingEnv1.sessionId)!!
        assertEquals(AlarmSessionState.WAKE_CHECK_WAITING.name, waiting.sessionState)

        nowWall = waiting.refireEpochMs
        nowElapsed += 3 * 60_000L
        assertEquals(
            ListenableWorker.Result.success(),
            buildWakeConfirmWorker(waiting.sessionId, WakeConfirmWorker.PHASE_ACTIVATE, waiting.sessionVersion, { nowWall }, { nowElapsed }).doWork()
        )
        val activeEnv = AlarmService.activeCanonicalEnvelope.value!!

        nowWall += 10_000L
        nowElapsed += 10_000L
        val wakeUpController = Robolectric.buildService(AlarmService::class.java).apply { create() }
        configureServiceHarness(wakeUpController.get(), { nowWall }, { nowElapsed })
        runServiceStartAndAwait(
            wakeUpController,
            AlarmFireDismissContract.wakeUpServiceIntent(
                context = context,
                alarmId = alarm.id,
                scheduledAt = refireAt,
                fireId = refireFireId,
                canonicalEnvelope = activeEnv,
                actionRequestId = "req-wake-after-snooze"
            )
        ) { svc, d -> svc.testOnWakeUpActionCompletionLatch = d }

        val eventDao = db.alarmEventDao()
        assertEquals(1, eventDao.countDismissedByOccurrence(alarm.id, schedAt))
        assertEquals(0, eventDao.countDismissedByOccurrence(alarm.id, refireAt))
        assertEquals(0, eventDao.missedCountForAlarm(alarm.id, 0L))
        val events = eventDao.getRecent(20).filter { it.alarmId == alarm.id }
        val dismissRow = events.single { it.action == AlarmEvent.ACTION_DISMISSED }
        assertEquals(schedAt, dismissRow.scheduledTime)
        assertEquals(schedAt, dismissRow.firedAt)
        assertEquals(nowWall, dismissRow.actionAt)

        controller.destroy()
        wakeUpController.destroy()
    }

    @Test
    fun `wake check timeout returns same session to firing preserves snoozeCount and challengeUnlocked and resets autoEnd`() : Unit = runBlocking {
        var nowWall = baseWallMs
        var nowElapsed = baseElapsedMs
        val alarm = insertTestAlarm(
            id = 4202L,
            repeatDays = setOf(DayOfWeek.MONDAY),
            wakeConfirmEnabled = true,
            wakeConfirmDelayMinutes = 3,
            snoozeDurationMinutes = 5,
            maxSnoozeCount = 3,
            challengeType = "MATH"
        )
        val schedAt = alarm.nextTriggerTime
        val fireId = AlarmFireDismissContract.fireId(alarm.id, schedAt)

        val controller = Robolectric.buildService(AlarmService::class.java)
        controller.create()
        val service = controller.get()
        configureServiceHarness(service, { nowWall }, { nowElapsed })

        runServiceStartAndAwait(
            controller,
            AlarmFireDismissContract.startServiceIntent(context, alarm.id, schedAt, fireId)
        ) { svc, d -> svc.testStartAlarmCompletionLatch = d }

        val firingEnv1 = AlarmService.activeCanonicalEnvelope.value!!
        // Unlock challenge + Snooze once so snoozeCount=1 & challengeUnlocked=true
        nowWall += 10_000L
        nowElapsed += 10_000L
        runServiceStartAndAwait(
            controller,
            AlarmFireDismissContract.challengeUnlockServiceIntent(context, alarm.id, schedAt, fireId, firingEnv1)
        ) { svc, d -> svc.testOnChallengeActionCompletionLatch = d }
        val unlockedEnv = AlarmService.activeCanonicalEnvelope.value!!
        runServiceStartAndAwait(
            controller,
            AlarmFireDismissContract.snoozeServiceIntent(context, alarm.id, schedAt, fireId, canonicalEnvelope = unlockedEnv)
        ) { svc, d -> svc.testOnSnoozeActionCompletionLatch = d }

        val snoozed = sessionRepository.getSessionById(firingEnv1.sessionId)!!
        assertEquals(AlarmSessionState.SNOOZED.name, snoozed.sessionState)
        assertEquals(1, snoozed.snoozeCount)
        assertTrue(snoozed.challengeUnlocked)

        // Snooze refire back to FIRING, then accumulate 40s FG elapsed, then Stop -> WAKE_CHECK_WAITING
        nowWall = snoozed.refireEpochMs
        nowElapsed += 5 * 60_000L
        val snoozeIssueToken = issuedOccurrenceDao
            .getOccurrencesByAlarmAndScheduledAt(alarm.id, snoozed.refireEpochMs)
            .firstOrNull { it.status == com.sysadmindoc.alarmclock.data.local.entity.IssuedOccurrence.STATUS_ISSUED }
            ?.issueToken
        assertNotNull("Expected ISSUED snooze token for refire", snoozeIssueToken)
        runServiceStartAndAwait(
            controller,
            AlarmFireDismissContract.startServiceIntent(context, alarm.id, snoozed.refireEpochMs, fireId).apply {
                putExtra(AlarmScheduler.EXTRA_ISSUE_TOKEN, snoozeIssueToken)
            }
        ) { svc, d -> svc.testStartAlarmCompletionLatch = d }

        val firingEnv2 = AlarmService.activeCanonicalEnvelope.value!!
        nowWall += 40_000L
        nowElapsed += 40_000L
        runServiceStartAndAwait(
            controller,
            AlarmFireDismissContract.dismissServiceIntent(context, alarm.id, schedAt, fireId, canonicalEnvelope = firingEnv2)
        ) { svc, d -> svc.testOnDismissActionCompletionLatch = d }

        val waiting = sessionRepository.getSessionById(firingEnv1.sessionId)!!
        assertEquals(AlarmSessionState.WAKE_CHECK_WAITING.name, waiting.sessionState)

        // Activate -> WAKE_CHECK_ACTIVE
        nowWall = waiting.refireEpochMs
        nowElapsed += 3 * 60_000L
        assertEquals(
            ListenableWorker.Result.success(),
            buildWakeConfirmWorker(waiting.sessionId, WakeConfirmWorker.PHASE_ACTIVATE, waiting.sessionVersion, { nowWall }, { nowElapsed }).doWork()
        )
        val activeWc = sessionRepository.getSessionById(waiting.sessionId)!!
        assertEquals(AlarmSessionState.WAKE_CHECK_ACTIVE.name, activeWc.sessionState)

        // Timeout -> returns SAME sessionId to FIRING, preserves snoozeCount=1 & challengeUnlocked=true, resets Auto-end budget
        nowWall = activeWc.wakeCheckDeadlineEpochMs
        nowElapsed += 60_000L
        val startedServices = mutableListOf<Intent>()
        val timeoutWorker = buildWakeConfirmWorker(
            sessionId = activeWc.sessionId,
            phase = WakeConfirmWorker.PHASE_TIMEOUT,
            version = activeWc.sessionVersion,
            wallClock = { nowWall },
            elapsedClock = { nowElapsed },
            startedServiceIntents = startedServices
        )
        assertEquals(ListenableWorker.Result.success(), timeoutWorker.doWork())

        val refired = sessionRepository.getSessionById(activeWc.sessionId)!!
        assertEquals(AlarmSessionState.FIRING.name, refired.sessionState)
        assertEquals(activeWc.sessionId, refired.sessionId)
        assertEquals(1, refired.snoozeCount)
        assertTrue(refired.challengeUnlocked)
        assertEquals(0L, refired.fgAccumulatedElapsedMs)
        assertTrue(startedServices.isEmpty())
        val refireBroadcasts = scheduledWakeCheckRefireBroadcasts()
        assertEquals(1, refireBroadcasts.size)
        val nm = context.getSystemService(NotificationManager::class.java)
        assertEquals(0, shadowOf(nm).allNotifications.size)

        // Verify AlarmReceiver dispatches ACTION_WAKE_CHECK_REFIRE and AlarmService resumes FG FIRING cleanly
        val deliveredServiceIntents = dispatchScheduledWakeCheckRefiresViaReceiver()
        assertEquals(AlarmService.ACTION_WAKE_CHECK_REFIRE, deliveredServiceIntents.singleOrNull()?.action)
        val refireController = Robolectric.buildService(AlarmService::class.java)
        refireController.create()
        configureServiceHarness(refireController.get(), { nowWall }, { nowElapsed })
        runServiceStartAndAwait(refireController, deliveredServiceIntents.single()) { svc, d ->
            svc.testStartAlarmCompletionLatch = d
        }
        assertEquals(AlarmSessionState.FIRING.name, AlarmService.activeAlarm.get()?.state)
        assertEquals(refired.sessionId, AlarmService.activeCanonicalEnvelope.value?.sessionId)

        controller.destroy()
        refireController.destroy()
    }

    @Test
    fun `multi cycle wake check rejects stale worker and stale cycle action event`() : Unit = runBlocking {
        var nowWall = baseWallMs
        var nowElapsed = baseElapsedMs
        val alarm = insertTestAlarm(
            id = 4203L,
            repeatDays = setOf(DayOfWeek.TUESDAY),
            wakeConfirmEnabled = true,
            wakeConfirmDelayMinutes = 2,
            challengeType = "NONE"
        )
        val schedAt = alarm.nextTriggerTime
        val fireId = AlarmFireDismissContract.fireId(alarm.id, schedAt)

        val controller = Robolectric.buildService(AlarmService::class.java)
        controller.create()
        configureServiceHarness(controller.get(), { nowWall }, { nowElapsed })
        runServiceStartAndAwait(
            controller,
            AlarmFireDismissContract.startServiceIntent(context, alarm.id, schedAt, fireId)
        ) { svc, d -> svc.testStartAlarmCompletionLatch = d }

        // Cycle 1: Stop -> WAITING -> ACTIVE -> Timeout -> FIRING
        val env1 = AlarmService.activeCanonicalEnvelope.value!!
        runServiceStartAndAwait(
            controller,
            AlarmFireDismissContract.dismissServiceIntent(context, alarm.id, schedAt, fireId, canonicalEnvelope = env1)
        ) { svc, d -> svc.testOnDismissActionCompletionLatch = d }
        val w1 = sessionRepository.getSessionById(env1.sessionId)!!
        nowWall = w1.refireEpochMs
        nowElapsed += 2 * 60_000L
        buildWakeConfirmWorker(w1.sessionId, WakeConfirmWorker.PHASE_ACTIVATE, w1.sessionVersion, { nowWall }, { nowElapsed }).doWork()
        val a1 = sessionRepository.getSessionById(env1.sessionId)!!
        val cycle1Env = AlarmService.activeCanonicalEnvelope.value!!

        nowWall = a1.wakeCheckDeadlineEpochMs
        nowElapsed += 60_000L
        buildWakeConfirmWorker(a1.sessionId, WakeConfirmWorker.PHASE_TIMEOUT, a1.sessionVersion, { nowWall }, { nowElapsed }).doWork()
        val c1Refires = dispatchScheduledWakeCheckRefiresViaReceiver()
        clearScheduledAlarms()

        // Cycle 2: Refire -> Stop -> WAITING -> ACTIVE
        val c2Svc = Robolectric.buildService(AlarmService::class.java).apply { create() }
        configureServiceHarness(c2Svc.get(), { nowWall }, { nowElapsed })
        runServiceStartAndAwait(c2Svc, c1Refires.single()) { svc, d -> svc.testStartAlarmCompletionLatch = d }
        val env2 = AlarmService.activeCanonicalEnvelope.value!!
        nowWall += 5_000L
        nowElapsed += 5_000L
        runServiceStartAndAwait(
            c2Svc,
            AlarmFireDismissContract.dismissServiceIntent(context, alarm.id, schedAt, fireId, canonicalEnvelope = env2)
        ) { svc, d -> svc.testOnDismissActionCompletionLatch = d }
        val w2 = sessionRepository.getSessionById(env1.sessionId)!!
        nowWall = w2.refireEpochMs
        nowElapsed += 2 * 60_000L
        buildWakeConfirmWorker(w2.sessionId, WakeConfirmWorker.PHASE_ACTIVATE, w2.sessionVersion, { nowWall }, { nowElapsed }).doWork()
        val a2 = sessionRepository.getSessionById(env1.sessionId)!!
        assertTrue(a2.sessionVersion > a1.sessionVersion)

        // Stale Cycle 1 TIMEOUT worker must NOT timeout Cycle 2!
        nowWall += 70_000L
        nowElapsed += 70_000L
        buildWakeConfirmWorker(a1.sessionId, WakeConfirmWorker.PHASE_TIMEOUT, a1.sessionVersion, { nowWall }, { nowElapsed }).doWork()
        assertEquals(AlarmSessionState.WAKE_CHECK_ACTIVE.name, sessionRepository.getSessionById(a2.sessionId)!!.sessionState)

        // Stale Cycle 1 Wake Up envelope must be rejected during Cycle 2
        val staleWakeSvc = Robolectric.buildService(AlarmService::class.java).apply { create() }
        configureServiceHarness(staleWakeSvc.get(), { nowWall }, { nowElapsed })
        runServiceStartAndAwait(
            staleWakeSvc,
            AlarmFireDismissContract.wakeUpServiceIntent(context, alarm.id, schedAt, fireId, canonicalEnvelope = cycle1Env, actionRequestId = "stale-c1")
        ) { svc, d -> svc.testOnWakeUpActionCompletionLatch = d }
        assertEquals(AlarmSessionState.WAKE_CHECK_ACTIVE.name, sessionRepository.getSessionById(a2.sessionId)!!.sessionState)

        controller.destroy()
        c2Svc.destroy()
        staleWakeSvc.destroy()
    }

    @Test
    fun `first commit wins wake up vs timeout and 5h absolute timeout takes precedence`() : Unit = runBlocking {
        var nowWall = baseWallMs
        var nowElapsed = baseElapsedMs
        val alarm = insertTestAlarm(
            id = 4204L,
            repeatDays = setOf(DayOfWeek.WEDNESDAY),
            wakeConfirmEnabled = true,
            wakeConfirmDelayMinutes = 2,
            challengeType = "NONE"
        )
        val schedAt = alarm.nextTriggerTime
        val fireId = AlarmFireDismissContract.fireId(alarm.id, schedAt)

        val controller = Robolectric.buildService(AlarmService::class.java).apply { create() }
        configureServiceHarness(controller.get(), { nowWall }, { nowElapsed })
        runServiceStartAndAwait(
            controller.get().let { controller },
            AlarmFireDismissContract.startServiceIntent(context, alarm.id, schedAt, fireId)
        ) { svc, d -> svc.testStartAlarmCompletionLatch = d }

        val firingEnv = AlarmService.activeCanonicalEnvelope.value!!
        runServiceStartAndAwait(
            controller,
            AlarmFireDismissContract.dismissServiceIntent(context, alarm.id, schedAt, fireId, canonicalEnvelope = firingEnv)
        ) { svc, d -> svc.testOnDismissActionCompletionLatch = d }
        val w = sessionRepository.getSessionById(firingEnv.sessionId)!!
        nowWall = w.refireEpochMs
        nowElapsed += 2 * 60_000L
        buildWakeConfirmWorker(w.sessionId, WakeConfirmWorker.PHASE_ACTIVATE, w.sessionVersion, { nowWall }, { nowElapsed }).doWork()
        val activeEnv = AlarmService.activeCanonicalEnvelope.value!!
        val activeSession = sessionRepository.getSessionById(w.sessionId)!!

        // Wake Up commits COMPLETED before timeout worker runs
        nowWall = activeSession.wakeCheckDeadlineEpochMs + 1_000L
        nowElapsed += 61_000L
        val wakeSvc = Robolectric.buildService(AlarmService::class.java).apply { create() }
        configureServiceHarness(wakeSvc.get(), { nowWall }, { nowElapsed })
        runServiceStartAndAwait(
            wakeSvc,
            AlarmFireDismissContract.wakeUpServiceIntent(context, alarm.id, schedAt, fireId, canonicalEnvelope = activeEnv, actionRequestId = "race-win")
        ) { svc, d -> svc.testOnWakeUpActionCompletionLatch = d }
        assertEquals(AlarmSessionState.COMPLETED.name, sessionRepository.getSessionById(w.sessionId)!!.sessionState)

        // Loser timeout worker fails CAS and emits zero refire service intents
        val loserRefires = mutableListOf<Intent>()
        buildWakeConfirmWorker(
            activeSession.sessionId,
            WakeConfirmWorker.PHASE_TIMEOUT,
            activeSession.sessionVersion,
            { nowWall },
            { nowElapsed },
            startedServiceIntents = loserRefires
        ).doWork()
        assertEquals(AlarmSessionState.COMPLETED.name, sessionRepository.getSessionById(w.sessionId)!!.sessionState)
        assertTrue(loserRefires.isEmpty())
        assertTrue(scheduledWakeCheckRefireBroadcasts().isEmpty())

        // Separate session: 5h Absolute Timeout supersedes WAKE_CHECK_ACTIVE
        val absAlarm = insertTestAlarm(
            id = 4205L,
            repeatDays = setOf(DayOfWeek.THURSDAY),
            wakeConfirmEnabled = true,
            wakeConfirmDelayMinutes = 2,
            challengeType = "NONE",
            nextTriggerTime = nowWall
        )
        val absSched = absAlarm.nextTriggerTime
        val absFireId = AlarmFireDismissContract.fireId(absAlarm.id, absSched)
        val absSvc = Robolectric.buildService(AlarmService::class.java).apply { create() }
        configureServiceHarness(absSvc.get(), { nowWall }, { nowElapsed })
        runServiceStartAndAwait(
            absSvc,
            AlarmFireDismissContract.startServiceIntent(context, absAlarm.id, absSched, absFireId)
        ) { svc, d -> svc.testStartAlarmCompletionLatch = d }
        val absEnv = AlarmService.activeCanonicalEnvelope.value!!
        runServiceStartAndAwait(
            absSvc,
            AlarmFireDismissContract.dismissServiceIntent(context, absAlarm.id, absSched, absFireId, canonicalEnvelope = absEnv)
        ) { svc, d -> svc.testOnDismissActionCompletionLatch = d }
        val absW = sessionRepository.getSessionById(absEnv.sessionId)!!
        nowWall = absW.refireEpochMs
        nowElapsed += 2 * 60_000L
        buildWakeConfirmWorker(absW.sessionId, WakeConfirmWorker.PHASE_ACTIVATE, absW.sessionVersion, { nowWall }, { nowElapsed }).doWork()
        val absActive = sessionRepository.getSessionById(absW.sessionId)!!

        // Jump past 5h absolute deadline -> timeout worker must expire with ABSOLUTE_TIMEOUT and zero refire
        nowWall = absActive.absoluteDeadlineEpochMs + 1_000L
        nowElapsed = absActive.createdElapsedRealtimeMs + 18_001_000L
        val absRefires = mutableListOf<Intent>()
        buildWakeConfirmWorker(
            absActive.sessionId,
            WakeConfirmWorker.PHASE_TIMEOUT,
            absActive.sessionVersion,
            { nowWall },
            { nowElapsed },
            startedServiceIntents = absRefires
        ).doWork()
        val expired = sessionRepository.getSessionById(absActive.sessionId)!!
        assertEquals(AlarmSessionState.COMPLETED.name, expired.sessionState)
        assertEquals("ABSOLUTE_TIMEOUT", expired.terminalReason)
        assertTrue(absRefires.isEmpty())
        assertTrue(scheduledWakeCheckRefireBroadcasts().isEmpty())

        controller.destroy()
        wakeSvc.destroy()
        absSvc.destroy()
    }

    @Test
    fun `background wake check commits logical states with zero notifications and zero fg promotion`() : Unit = runBlocking {
        var nowWall = baseWallMs
        var nowElapsed = baseElapsedMs
        val bgAlarm = insertTestAlarm(
            id = 4206L,
            repeatDays = setOf(DayOfWeek.FRIDAY),
            wakeConfirmEnabled = true,
            wakeConfirmDelayMinutes = 2,
            challengeType = "NONE"
        )
        val fgAlarm = insertTestAlarm(
            id = 4207L,
            repeatDays = setOf(DayOfWeek.SATURDAY),
            wakeConfirmEnabled = false,
            challengeType = "NONE",
            nextTriggerTime = nowWall + 500L
        )
        val bgSched = bgAlarm.nextTriggerTime
        val bgFireId = AlarmFireDismissContract.fireId(bgAlarm.id, bgSched)
        val fgSched = fgAlarm.nextTriggerTime
        val fgFireId = AlarmFireDismissContract.fireId(fgAlarm.id, fgSched)

        // Start A -> Stop A -> WAKE_CHECK_WAITING
        val controller = Robolectric.buildService(AlarmService::class.java).apply { create() }
        configureServiceHarness(controller.get(), { nowWall }, { nowElapsed })
        runServiceStartAndAwait(
            controller,
            AlarmFireDismissContract.startServiceIntent(context, bgAlarm.id, bgSched, bgFireId)
        ) { svc, d -> svc.testStartAlarmCompletionLatch = d }
        val envA = AlarmService.activeCanonicalEnvelope.value!!
        runServiceStartAndAwait(
            controller,
            AlarmFireDismissContract.dismissServiceIntent(context, bgAlarm.id, bgSched, bgFireId, canonicalEnvelope = envA)
        ) { svc, d -> svc.testOnDismissActionCompletionLatch = d }

        // Start higher-sequence B so A is strictly Background
        nowWall += 1_000L
        nowElapsed += 1_000L
        val fgController = Robolectric.buildService(AlarmService::class.java).apply { create() }
        configureServiceHarness(fgController.get(), { nowWall }, { nowElapsed })
        runServiceStartAndAwait(
            fgController,
            AlarmFireDismissContract.startServiceIntent(context, fgAlarm.id, fgSched, fgFireId)
        ) { svc, d -> svc.testStartAlarmCompletionLatch = d }

        val nm = context.getSystemService(NotificationManager::class.java)
        nm.cancelAll()

        // A activates in BG -> WAKE_CHECK_ACTIVE -> zero notification!
        val wA = sessionRepository.getSessionById(envA.sessionId)!!
        nowWall = wA.refireEpochMs
        nowElapsed += 2 * 60_000L
        buildWakeConfirmWorker(wA.sessionId, WakeConfirmWorker.PHASE_ACTIVATE, wA.sessionVersion, { nowWall }, { nowElapsed }).doWork()
        val actA = sessionRepository.getSessionById(envA.sessionId)!!
        assertEquals(AlarmSessionState.WAKE_CHECK_ACTIVE.name, actA.sessionState)
        assertEquals(0, shadowOf(nm).allNotifications.size)

        // A times out in BG -> FIRING in BG -> zero FGS launch, zero notification, FG still B!
        nowWall = actA.wakeCheckDeadlineEpochMs
        nowElapsed += 60_000L
        val bgRefires = mutableListOf<Intent>()
        buildWakeConfirmWorker(
            actA.sessionId,
            WakeConfirmWorker.PHASE_TIMEOUT,
            actA.sessionVersion,
            { nowWall },
            { nowElapsed },
            startedServiceIntents = bgRefires
        ).doWork()
        val refiredBgA = sessionRepository.getSessionById(envA.sessionId)!!
        assertEquals(AlarmSessionState.FIRING.name, refiredBgA.sessionState)
        assertTrue(bgRefires.isEmpty())
        assertTrue(scheduledWakeCheckRefireBroadcasts().isEmpty())
        assertEquals(0, shadowOf(nm).allNotifications.size)
        assertEquals(fgAlarm.id, AlarmService.activeAlarm.get()?.alarmId)
        assertEquals(
            fgAlarm.id,
            sessionRepository.getSessionById(AlarmService.activeCanonicalEnvelope.value!!.sessionId)?.alarmId
        )

        controller.destroy()
        fgController.destroy()
    }

    @Test
    fun `firing viewmodel and mainActivity project wake check active and correlate actions by requestId and version`() : Unit = runBlocking {
        var nowWall = baseWallMs
        var nowElapsed = baseElapsedMs
        val alarm = insertTestAlarm(
            id = 4208L,
            repeatDays = setOf(DayOfWeek.SUNDAY),
            wakeConfirmEnabled = true,
            wakeConfirmDelayMinutes = 2,
            challengeType = "MATH"
        )
        val schedAt = alarm.nextTriggerTime
        val fireId = AlarmFireDismissContract.fireId(alarm.id, schedAt)

        // Admit -> Stop -> WAKE_CHECK_WAITING -> WAKE_CHECK_ACTIVE
        val controller = Robolectric.buildService(AlarmService::class.java).apply { create() }
        configureServiceHarness(controller.get(), { nowWall }, { nowElapsed })
        runServiceStartAndAwait(
            controller,
            AlarmFireDismissContract.startServiceIntent(context, alarm.id, schedAt, fireId)
        ) { svc, d -> svc.testStartAlarmCompletionLatch = d }
        val env1 = AlarmService.activeCanonicalEnvelope.value!!
        runServiceStartAndAwait(
            controller,
            AlarmFireDismissContract.dismissServiceIntent(context, alarm.id, schedAt, fireId, canonicalEnvelope = env1)
        ) { svc, d -> svc.testOnDismissActionCompletionLatch = d }
        val w = sessionRepository.getSessionById(env1.sessionId)!!
        nowWall = w.refireEpochMs
        nowElapsed += 2 * 60_000L
        buildWakeConfirmWorker(w.sessionId, WakeConfirmWorker.PHASE_ACTIVATE, w.sessionVersion, { nowWall }, { nowElapsed }).doWork()
        val activeWc = sessionRepository.getSessionById(w.sessionId)!!

        // AlarmFiringViewModel projects WAKE_CHECK_ACTIVE cleanly with originalSessionStartEpochMs & deadline
        val readOnlyEnv = AlarmFireDismissContract.CanonicalEnvelope.fromSession(activeWc)
        val vm = AlarmFiringViewModel(
            savedStateHandle = SavedStateHandle(
                mapOf(
                    AlarmScheduler.EXTRA_ALARM_ID to alarm.id,
                    AlarmScheduler.EXTRA_SCHEDULED_AT to schedAt,
                    AlarmScheduler.EXTRA_ALARM_FIRE_ID to fireId,
                    AlarmService.EXTRA_ALARM_STATE to AlarmSessionState.WAKE_CHECK_ACTIVE.name
                )
            ).apply {
                set(AlarmFireDismissContract.EXTRA_CANONICAL_SESSION_ID, readOnlyEnv.sessionId)
                set(AlarmFireDismissContract.EXTRA_CANONICAL_VERSION, readOnlyEnv.sessionVersion)
                set(AlarmFireDismissContract.EXTRA_CANONICAL_GENERATION, readOnlyEnv.generation)
                set(AlarmFireDismissContract.EXTRA_CANONICAL_REVISION, readOnlyEnv.revision)
                set(AlarmFireDismissContract.EXTRA_CANONICAL_OCCURRENCE_KEY, readOnlyEnv.occurrenceKey)
            },
            appContext = context,
            repository = alarmRepository,
            eventRepository = eventRepository,
            preferencesManager = createMockPreferences(),
            weatherRepository = mockk<WeatherRepository>(relaxed = true),
            digitalInkChallengeRecognizer = mockk(relaxed = true)
        ).apply {
            testCanonicalBridgeProvider = { activeBridge }
            testCanonicalBridgeResolutionOverride = { CanonicalBridgeResolution.Active(activeBridge) }
            testClockAndBootProvider = { Triple(nowWall, nowElapsed, baseBootCount) }
            reloadForTesting()
        }
        withTimeout(5_000L) {
            while (!vm.uiState.value.alarmLoaded) {
                ShadowLooper.idleMainLooper()
                delay(10L)
            }
        }
        val state = vm.uiState.value
        assertEquals(AlarmSessionState.WAKE_CHECK_ACTIVE.name, state.activeState)
        assertEquals(activeWc.canonicalBaseTriggerMs, state.originalSessionStartEpochMs)
        assertEquals(activeWc.wakeCheckDeadlineEpochMs, state.wakeCheckDeadlineEpochMs)

        // Action correlation: stale Committed event from earlier version/requestId MUST NOT match current cycle
        val reqId = vm.beginCanonicalAction(activeWc.sessionVersion, AlarmService.ACTION_WAKE_UP)
        assertTrue(vm.uiState.value.actionInFlight)
        val staleEvent = AlarmService.CanonicalUiActionEvent.Committed(
            alarmId = alarm.id,
            sessionId = activeWc.sessionId,
            action = AlarmService.ACTION_DISMISS,
            actionRequestId = "old-req",
            submittedVersion = activeWc.sessionVersion - 1
        )
        assertFalse(vm.matchesPendingCanonicalAction(staleEvent, activeWc.sessionId, alarm.id))

        val matchingEvent = AlarmService.CanonicalUiActionEvent.Committed(
            alarmId = alarm.id,
            sessionId = activeWc.sessionId,
            action = AlarmService.ACTION_WAKE_UP,
            actionRequestId = reqId,
            submittedVersion = activeWc.sessionVersion
        )
        assertTrue(vm.matchesPendingCanonicalAction(matchingEvent, activeWc.sessionId, alarm.id))

        // Missed action event recovery: if session transitions to FIRING via timeout, refreshCanonicalProjection recovers UI
        nowWall = activeWc.wakeCheckDeadlineEpochMs + 1_000L
        nowElapsed += 61_000L
        buildWakeConfirmWorker(activeWc.sessionId, WakeConfirmWorker.PHASE_TIMEOUT, activeWc.sessionVersion, { nowWall }, { nowElapsed }).doWork()
        vm.refreshCanonicalProjection()
        withTimeout(5_000L) {
            while (vm.uiState.value.activeState != AlarmSessionState.FIRING.name || vm.uiState.value.actionInFlight) {
                ShadowLooper.idleMainLooper()
                delay(10L)
            }
        }
        assertFalse(vm.uiState.value.actionInFlight)
        assertEquals(AlarmSessionState.FIRING.name, vm.uiState.value.activeState)

        controller.destroy()
    }

    @Test
    fun `f57 active definition lock blocks mutations across all 4 active states and unlocks on completed`() : Unit = runBlocking {
        var nowWall = baseWallMs
        var nowElapsed = baseElapsedMs
        val alarm = insertTestAlarm(
            id = 4209L,
            repeatDays = setOf(DayOfWeek.MONDAY),
            wakeConfirmEnabled = true,
            wakeConfirmDelayMinutes = 3,
            challengeType = "NONE",
            nextTriggerTime = nowWall + 3_600_000L
        )
        val schedAt = alarm.nextTriggerTime
        val fireId = AlarmFireDismissContract.fireId(alarm.id, schedAt)

        // Construct AlarmRepository & DurableOneTimeOverrideAdapter wired with activeAuthority
        val guardedRepo = AlarmRepository(
            database = db,
            dao = db.alarmDao(),
            groupDao = db.alarmGroupDao(),
            coordinator = null,
            sessionBridgeAuthority = activeAuthority
        )
        val guardedOverride = DurableOneTimeOverrideAdapter(
            database = db,
            alarmScheduler = mockk<AlarmScheduler>(relaxed = true),
            sessionBridgeAuthority = activeAuthority
        )

        // Admit FG session (FIRING)
        val controller = Robolectric.buildService(AlarmService::class.java).apply { create() }
        configureServiceHarness(controller.get(), { nowWall }, { nowElapsed })
        runServiceStartAndAwait(
            controller,
            AlarmFireDismissContract.startServiceIntent(context, alarm.id, schedAt, fireId)
        ) { svc, d -> svc.testStartAlarmCompletionLatch = d }
        val env = AlarmService.activeCanonicalEnvelope.value!!

        // 1. Repository & Override blocked during FIRING
        var repoBlocked = false
        try {
            guardedRepo.setEnabled(alarm.id, enabled = false, nextTrigger = 0L)
        } catch (_: ActiveSessionMutationBlockedException) {
            repoBlocked = true
        }
        assertTrue("Expected ActiveSessionMutationBlockedException in FIRING", repoBlocked)
        assertEquals(
            OneTimeOverrideOutcome.ACTIVE_SESSION,
            guardedOverride.executeSkipOnce(alarm.id, alarm.nextTriggerTime, nowEpochMs = nowWall).outcome
        )
        assertEquals(
            OneTimeOverrideOutcome.ACTIVE_SESSION,
            guardedOverride.executeChangeTimeOnce(alarm.id, alarm.nextTriggerTime, LocalTime.of(9, 30), nowEpochMs = nowWall).outcome
        )

        // 2. Snooze -> SNOOZED -> still blocked
        runServiceStartAndAwait(
            controller,
            AlarmFireDismissContract.snoozeServiceIntent(context, alarm.id, schedAt, fireId, canonicalEnvelope = env)
        ) { svc, d -> svc.testOnSnoozeActionCompletionLatch = d }
        var deleteBlockedInSnoozed = false
        try {
            guardedRepo.deleteById(alarm.id)
        } catch (_: ActiveSessionMutationBlockedException) {
            deleteBlockedInSnoozed = true
        }
        assertTrue(deleteBlockedInSnoozed)

        // 3. Stop SNOOZED -> WAKE_CHECK_WAITING -> AlarmListViewModel & AlarmEditViewModel & Repo blocked!
        val snoozed = sessionRepository.getSessionById(env.sessionId)!!
        val snoozeEnv = AlarmFireDismissContract.CanonicalEnvelope.fromSession(
            snoozed,
            activeBridge.electForegroundOwner(nowWall, nowElapsed, baseBootCount)
                .let { (it as LifoForegroundElectionResult.ForegroundOwner).ownerLease }
        )
        runServiceStartAndAwait(
            controller,
            AlarmFireDismissContract.dismissServiceIntent(context, alarm.id, schedAt, fireId, canonicalEnvelope = snoozeEnv)
        ) { svc, d -> svc.testOnDismissActionCompletionLatch = d }
        val waiting = sessionRepository.getSessionById(env.sessionId)!!
        assertEquals(AlarmSessionState.WAKE_CHECK_WAITING.name, waiting.sessionState)

        val mockPrefs = createMockPreferences(AppSettings())
        val editVm = AlarmEditViewModel(
            savedStateHandle = SavedStateHandle(mapOf("alarmId" to alarm.id)),
            context = context,
            repository = guardedRepo,
            scheduler = mockk<AlarmScheduler>(relaxed = true),
            calculator = NextAlarmCalculator(),
            preferencesManager = mockPrefs,
            sessionBridgeAuthority = activeAuthority
        )
        withTimeout(5_000L) {
            while (!editVm.uiState.value.isActiveSessionLocked) {
                ShadowLooper.idleMainLooper()
                delay(10L)
            }
        }
        assertTrue(editVm.uiState.value.isActiveSessionLocked)
        var editSaved = false
        editVm.save { editSaved = true }
        withTimeout(5_000L) {
            while (editVm.uiState.value.saveError == null) {
                ShadowLooper.idleMainLooper()
                delay(10L)
            }
        }
        assertFalse(editSaved)
        assertNotNull(editVm.uiState.value.saveError)

        val listVm = AlarmListViewModel(
            context = context,
            repository = guardedRepo,
            scheduler = mockk<AlarmScheduler>(relaxed = true),
            calculator = NextAlarmCalculator(),
            preferencesManager = mockPrefs,
            eventRepository = eventRepository,
            database = db,
            oneTimeOverrideAdapter = guardedOverride,
            sessionBridgeAuthority = activeAuthority
        )
        withTimeout(5_000L) {
            while (alarm.id !in listVm.uiState.value.activeAlarmIds) {
                ShadowLooper.idleMainLooper()
                delay(10L)
            }
        }
        assertTrue(alarm.id in listVm.uiState.value.activeAlarmIds)

        // 4. Activate -> WAKE_CHECK_ACTIVE -> still locked; Wake Up -> COMPLETED -> unlocked!
        nowWall = waiting.refireEpochMs
        nowElapsed += 3 * 60_000L
        buildWakeConfirmWorker(waiting.sessionId, WakeConfirmWorker.PHASE_ACTIVATE, waiting.sessionVersion, { nowWall }, { nowElapsed }).doWork()
        val activeEnv = AlarmService.activeCanonicalEnvelope.value!!
        assertTrue(alarm.id in listVm.uiState.value.activeAlarmIds)

        val wakeSvc = Robolectric.buildService(AlarmService::class.java).apply { create() }
        configureServiceHarness(wakeSvc.get(), { nowWall }, { nowElapsed })
        runServiceStartAndAwait(
            wakeSvc,
            AlarmFireDismissContract.wakeUpServiceIntent(context, alarm.id, schedAt, fireId, canonicalEnvelope = activeEnv, actionRequestId = "unlock-after-complete")
        ) { svc, d -> svc.testOnWakeUpActionCompletionLatch = d }
        ShadowLooper.idleMainLooper()
        wakeSvc.destroy()
        db.invalidationTracker.refreshVersionsSync()
        ShadowLooper.idleMainLooper()

        kotlinx.coroutines.withTimeoutOrNull(10_000L) {
            while (alarm.id in listVm.uiState.value.activeAlarmIds || editVm.uiState.value.isActiveSessionLocked) {
                db.invalidationTracker.refreshVersionsSync()
                ShadowLooper.idleMainLooper()
                Thread.sleep(50L)
                ShadowLooper.idleMainLooper()
                delay(10L)
            }
        }
        val remainingActive = sessionRepository.getActiveSessionsForAlarm(alarm.id)
        assertFalse(
            "Expected alarm ${alarm.id} unlocked in listVm (remainingActive=$remainingActive, activeIds=${listVm.uiState.value.activeAlarmIds})",
            alarm.id in listVm.uiState.value.activeAlarmIds
        )
        assertFalse(
            "Expected alarm ${alarm.id} unlocked in editVm (remainingActive=$remainingActive, locked=${editVm.uiState.value.isActiveSessionLocked})",
            editVm.uiState.value.isActiveSessionLocked
        )
        guardedRepo.setEnabled(alarm.id, enabled = false, nextTrigger = 0L)
        assertFalse(alarmRepository.getById(alarm.id)!!.isEnabled)

        controller.destroy()
        wakeSvc.destroy()
    }
}
