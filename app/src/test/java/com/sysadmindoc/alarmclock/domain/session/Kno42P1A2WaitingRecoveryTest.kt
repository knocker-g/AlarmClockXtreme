package com.sysadmindoc.alarmclock.domain.session

import android.Manifest
import android.app.AlarmManager
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.test.core.app.ApplicationProvider
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.OneTimeWorkRequest
import androidx.work.Operation
import androidx.work.WorkManager
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.impl.utils.futures.SettableFuture
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.workDataOf
import com.google.common.util.concurrent.ListenableFuture
import com.sysadmindoc.alarmclock.AlarmClockApp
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
import com.sysadmindoc.alarmclock.domain.MainSlotApplier
import com.sysadmindoc.alarmclock.domain.NextAlarmCalculator
import com.sysadmindoc.alarmclock.domain.ProductionSchedulingRouteAuthority
import com.sysadmindoc.alarmclock.domain.ScheduleAuthorityOwner
import com.sysadmindoc.alarmclock.receiver.SnoozeCountdownReceiver
import com.sysadmindoc.alarmclock.service.AlarmFireDismissContract
import com.sysadmindoc.alarmclock.service.AlarmFullScreenFallback
import com.sysadmindoc.alarmclock.service.AlarmRuntimeState
import com.sysadmindoc.alarmclock.service.AlarmService
import com.sysadmindoc.alarmclock.service.AlarmServiceCallbackPolicy
import com.sysadmindoc.alarmclock.worker.BootRescheduleWorker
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class Kno42P1A2WaitingRecoveryTest {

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
    private lateinit var mockWorkManager: WorkManager

    private val createdAlarmIds = mutableListOf<Long>()
    private val enqueuedRequests = mutableListOf<Pair<String, OneTimeWorkRequest>>()
    private val baseWallMs = 1_895_000_000_000L
    private val baseElapsedMs = 3_000_000L
    private val baseBootCount = 42L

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

        enqueuedRequests.clear()
        mockWorkManager = mockk(relaxed = true)
        stubWorkManagerSuccess()
        mockkStatic(WorkManager::class)
        every { WorkManager.getInstance(any<Context>()) } returns mockWorkManager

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
        runCatching { db.openHelper.setWriteAheadLoggingEnabled(false) }
        clearAllCanonicalTables()
        db.openHelper.writableDatabase.execSQL("DELETE FROM alarms")
        db.openHelper.writableDatabase.execSQL("DELETE FROM alarm_groups")
        db.openHelper.writableDatabase.execSQL("DELETE FROM alarm_events")
        db.openHelper.writableDatabase.execSQL("DELETE FROM alarm_incident_events")
        clearScheduledAlarms()
        WakeConfirmOccurrenceStore.resetSeamsForTesting()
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
        db.openHelper.writableDatabase.execSQL("DELETE FROM alarm_groups")
        clearScheduledAlarms()
        WakeConfirmOccurrenceStore.resetSeamsForTesting()
        AlarmService.activeAlarm.set(null)
        AlarmService.activeCanonicalEnvelope.value = null
        AlarmService.clearUiGuardsForTesting()
        AlarmServiceCallbackPolicy.defaultTracker.resetState()
        AlarmFullScreenFallback.clearForTesting()
        context.getSystemService(NotificationManager::class.java).cancelAll()
        drainStartedIntents()
        (app as? AlarmClockApp)?.onTerminate()
        unmockkObject(SnoozeCountdownReceiver.Companion)
        unmockkStatic(WorkManager::class)
    }

    private fun stubWorkManagerSuccess() {
        every {
            mockWorkManager.enqueueUniqueWork(
                any<String>(),
                any<ExistingWorkPolicy>(),
                any<OneTimeWorkRequest>()
            )
        } answers {
            val name = firstArg<String>()
            val req = thirdArg<OneTimeWorkRequest>()
            enqueuedRequests.add(name to req)
            val future = SettableFuture.create<Operation.State.SUCCESS>().apply {
                set(Operation.SUCCESS)
            }
            object : Operation {
                override fun getState(): LiveData<Operation.State> = MutableLiveData(Operation.SUCCESS)
                override fun getResult(): ListenableFuture<Operation.State.SUCCESS> = future
            }
        }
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
        label: String = "Test $id",
        hour: Int = 7,
        minute: Int = 0,
        isEnabled: Boolean = true,
        group: String = "",
        repeatDays: Set<DayOfWeek> = emptySet(),
        wakeConfirmEnabled: Boolean = true,
        wakeConfirmDelayMinutes: Int = 5,
        snoozeDurationMinutes: Int = 5,
        maxSnoozeCount: Int = 3,
        challengeType: String = "NONE",
        isQuickAlarm: Boolean = false,
        nextTriggerTime: Long = baseWallMs
    ): Alarm {
        ensureAuthorityMeta()
        val raw = Alarm(
            id = id,
            hour = hour,
            minute = minute,
            label = label,
            isEnabled = isEnabled,
            group = group,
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

    private fun buildRealScheduler(
        prefs: PreferencesManager = createMockPreferences(),
        repo: AlarmRepository = alarmRepository
    ): AlarmScheduler = AlarmScheduler(
        context = context,
        repository = repo,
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
            processSessionToken = "kno42-p1a2-test"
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

    private suspend fun admitAndStopToWaiting(
        alarm: Alarm,
        nowWall: Long,
        nowElapsed: Long
    ): Pair<AlarmSessionEntity, ServiceController<AlarmService>> {
        val schedAt = alarm.nextTriggerTime
        val fireId = AlarmFireDismissContract.fireId(alarm.id, schedAt)
        val controller = Robolectric.buildService(AlarmService::class.java).apply { create() }
        configureServiceHarness(controller.get(), { nowWall }, { nowElapsed })
        runServiceStartAndAwait(
            controller,
            AlarmFireDismissContract.startServiceIntent(context, alarm.id, schedAt, fireId)
        ) { svc, d -> svc.testStartAlarmCompletionLatch = d }
        val env = AlarmService.activeCanonicalEnvelope.value!!
        runServiceStartAndAwait(
            controller,
            AlarmFireDismissContract.dismissServiceIntent(context, alarm.id, schedAt, fireId, canonicalEnvelope = env)
        ) { svc, d -> svc.testOnDismissActionCompletionLatch = d }
        val waiting = sessionRepository.getSessionById(env.sessionId)!!
        assertEquals(AlarmSessionState.WAKE_CHECK_WAITING.name, waiting.sessionState)
        return waiting to controller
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
            .setWorkerFactory(object : WorkerFactory() {
                override fun createWorker(
                    appContext: Context,
                    workerClassName: String,
                    workerParameters: WorkerParameters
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

    // =========================================================================
    // Targeted KNO-42 P1-A2 Tests
    // =========================================================================

    @Test
    fun `f58 initial wait enqueue failure triggers recovery and enqueues BootRescheduleWorker`() = runBlocking {
        val alarm = insertTestAlarm(
            id = 4401L,
            repeatDays = setOf(DayOfWeek.MONDAY),
            wakeConfirmEnabled = true,
            wakeConfirmDelayMinutes = 3
        )

        // Make direct activate enqueue fail, but allow recovery enqueue of BootRescheduleWorker to succeed
        every {
            mockWorkManager.enqueueUniqueWork(
                any<String>(),
                any<ExistingWorkPolicy>(),
                any<OneTimeWorkRequest>()
            )
        } answers {
            val name = firstArg<String>()
            val req = thirdArg<OneTimeWorkRequest>()
            enqueuedRequests.add(name to req)
            if (name.endsWith("_activate")) {
                // Initial activate enqueue fails asynchronously
                val failed = Operation.State.FAILURE(RuntimeException("Transient WorkManager failure"))
                val future = SettableFuture.create<Operation.State.SUCCESS>().apply {
                    setException(RuntimeException("Transient WorkManager failure"))
                }
                object : Operation {
                    override fun getState(): LiveData<Operation.State> = MutableLiveData(failed)
                    override fun getResult(): ListenableFuture<Operation.State.SUCCESS> = future
                }
            } else {
                // BootRescheduleWorker recovery enqueue succeeds
                val future = SettableFuture.create<Operation.State.SUCCESS>().apply {
                    set(Operation.SUCCESS)
                }
                object : Operation {
                    override fun getState(): LiveData<Operation.State> = MutableLiveData(Operation.SUCCESS)
                    override fun getResult(): ListenableFuture<Operation.State.SUCCESS> = future
                }
            }
        }

        val (waiting, controller) = admitAndStopToWaiting(alarm, baseWallMs, baseElapsedMs)
        controller.destroy()

        val incidents = incidentRepository.getRecent(20)
        assertTrue(
            "Initial enqueue failure incident must be recorded",
            incidents.any { it.reasonCode.startsWith("WAKE_CHECK_WAIT_ENQUEUE_FAILED_") }
        )
        assertTrue(
            "Waiting recovery must be confirmed and recorded",
            incidents.any { it.reasonCode == "WAKE_CHECK_WAITING_RECOVERED" }
        )
        assertFalse(
            "Must NOT record recovery blocked when BootRescheduleWorker successfully enqueued",
            incidents.any { it.reasonCode.startsWith("WAKE_CHECK_WAIT_RECOVERY_BLOCKED_") }
        )

        // Verify BootRescheduleWorker was enqueued as recovery trigger
        assertTrue(
            "BootRescheduleWorker must be enqueued as recovery trigger",
            enqueuedRequests.any { it.first == BootRescheduleWorker.WORK_NAME }
        )

        // Verify session invariants: no re-stop, no re-activate, ID and deadline preserved
        val persisted = sessionRepository.getSessionById(waiting.sessionId)!!
        assertEquals(AlarmSessionState.WAKE_CHECK_WAITING.name, persisted.sessionState)
        assertEquals(waiting.sessionId, persisted.sessionId)
        assertEquals(waiting.sessionVersion, persisted.sessionVersion)
        assertEquals(waiting.refireEpochMs, persisted.refireEpochMs)
    }

    @Test
    fun `f58 recovery returns BLOCKED when no viable recovery trigger exists`() = runBlocking {
        val alarm = insertTestAlarm(
            id = 4402L,
            repeatDays = setOf(DayOfWeek.TUESDAY),
            wakeConfirmEnabled = true,
            wakeConfirmDelayMinutes = 3
        )
        val (waiting, controller) = admitAndStopToWaiting(alarm, baseWallMs, baseElapsedMs)
        controller.destroy()

        // 1. Inactive authority returns BLOCKED
        val inactiveAuthority = SessionRuntimeBridgeAuthority() // active = false
        val blockedAuthority = WakeConfirmWorker.recoverCanonicalWakeCheckWait(
            context = context,
            session = waiting,
            nowWallMs = baseWallMs,
            bridgeAuthority = inactiveAuthority
        )
        assertTrue(
            "Must return Blocked when bridge is inactive, got $blockedAuthority",
            blockedAuthority is WakeConfirmWorker.CanonicalEnqueueOutcome.Blocked &&
                blockedAuthority.reason == "BRIDGE_INACTIVE_NO_RECOVERY_TRIGGER"
        )

        // 2. Corrupt deadline (refireEpochMs <= 0) returns BLOCKED
        val corruptDeadlineSession = waiting.copy(refireEpochMs = 0L)
        val blockedDeadline = WakeConfirmWorker.recoverCanonicalWakeCheckWait(
            context = context,
            session = corruptDeadlineSession,
            nowWallMs = baseWallMs,
            bridgeAuthority = activeAuthority
        )
        assertTrue(
            "Must return Blocked when refire deadline is missing, got $blockedDeadline",
            blockedDeadline is WakeConfirmWorker.CanonicalEnqueueOutcome.Blocked &&
                blockedDeadline.reason == "MISSING_DURABLE_WAIT_DEADLINE"
        )

        // 3. Completed state returns BLOCKED
        val completedSession = waiting.copy(sessionState = AlarmSessionState.COMPLETED.name)
        val blockedState = WakeConfirmWorker.recoverCanonicalWakeCheckWait(
            context = context,
            session = completedSession,
            nowWallMs = baseWallMs,
            bridgeAuthority = activeAuthority
        )
        assertTrue(
            "Must return Blocked when session is not in waiting state, got $blockedState",
            blockedState is WakeConfirmWorker.CanonicalEnqueueOutcome.Blocked &&
                blockedState.reason == "SESSION_NOT_IN_WAITING_STATE"
        )
    }

    @Test
    fun `f58 boot reschedule worker recovers waiting session after process death`() = runBlocking {
        val alarm = insertTestAlarm(
            id = 4403L,
            repeatDays = setOf(DayOfWeek.WEDNESDAY),
            wakeConfirmEnabled = true,
            wakeConfirmDelayMinutes = 5
        )
        val (waiting, controller) = admitAndStopToWaiting(alarm, baseWallMs, baseElapsedMs)
        controller.destroy()

        // Clear recorded requests from initial dismissal
        enqueuedRequests.clear()

        // Simulate Process Death & Recovery: instantiate BootRescheduleWorker in canonical mode
        val worker = TestListenableWorkerBuilder<BootRescheduleWorker>(context)
            .setWorkerFactory(object : WorkerFactory() {
                override fun createWorker(
                    appContext: Context,
                    workerClassName: String,
                    workerParameters: WorkerParameters
                ): ListenableWorker = BootRescheduleWorker(
                    context = appContext,
                    workerParams = workerParameters,
                    alarmScheduler = buildRealScheduler(),
                    alarmRepository = alarmRepository,
                    sessionRuntimeBridgeAuthority = activeAuthority,
                    alarmSessionRepository = sessionRepository,
                    alarmSessionTransitionEngine = AlarmSessionTransitionEngine(sessionRepository),
                    alarmSessionRuntimeBridge = activeBridge,
                    scheduleAuthorityOwnerProvider = javax.inject.Provider {
                        ScheduleAuthorityOwner(
                            authorityDao = db.scheduleAuthorityDao(),
                            mainSlotApplier = MainSlotApplier { true },
                            exactPermissionChecker = { true }
                        )
                    },
                    preferencesManager = appEntryPoint.preferencesManager()
                )
            })
            .build()
        worker.allowPartialCanonicalTestHarness = true
        worker.testCanonicalBridgeAuthorityOverride = activeAuthority
        worker.canonicalWallClockProvider = { baseWallMs + 60_000L } // 1 minute into 5 minute wait
        worker.canonicalElapsedRealtimeProvider = { baseElapsedMs + 60_000L }
        worker.canonicalBootCountProvider = { baseBootCount }

        val result = worker.doWork()
        assertEquals(ListenableWorker.Result.success(), result)

        // Verify that WakeConfirmWorker activate work was enqueued
        val expectedCycleKey = WakeConfirmWorker.canonicalCycleKey(waiting.sessionId, waiting.sessionVersion)
        val activateReq = enqueuedRequests.firstOrNull { it.first == "${expectedCycleKey}_activate" }
        assertNotNull("WakeConfirmWorker activate unique work must be enqueued by BootRescheduleWorker", activateReq)

        // Invariants: session in Room remains WAKE_CHECK_WAITING with untouched version and refire deadline
        val postRecovery = sessionRepository.getSessionById(waiting.sessionId)!!
        assertEquals(AlarmSessionState.WAKE_CHECK_WAITING.name, postRecovery.sessionState)
        assertEquals(waiting.sessionId, postRecovery.sessionId)
        assertEquals(waiting.sessionVersion, postRecovery.sessionVersion)
        assertEquals(waiting.refireEpochMs, postRecovery.refireEpochMs)
    }

    @Test
    fun `f58 full pipeline - initial enqueue failure to BootRescheduleWorker recovery to ACTIVATE and TIMEOUT registration with REPLACE policy`() = runBlocking {
        val alarm = insertTestAlarm(
            id = 4450L,
            repeatDays = setOf(DayOfWeek.THURSDAY),
            wakeConfirmEnabled = true,
            wakeConfirmDelayMinutes = 3
        )

        var failInitialActivateEnqueue = true
        val policiesUsed = mutableListOf<Pair<String, ExistingWorkPolicy>>()

        every {
            mockWorkManager.enqueueUniqueWork(
                any<String>(),
                any<ExistingWorkPolicy>(),
                any<OneTimeWorkRequest>()
            )
        } answers {
            val name = firstArg<String>()
            val policy = secondArg<ExistingWorkPolicy>()
            val req = thirdArg<OneTimeWorkRequest>()
            policiesUsed.add(name to policy)
            enqueuedRequests.add(name to req)

            if (name.endsWith("_activate") && failInitialActivateEnqueue) {
                // Initial direct activate enqueue fails asynchronously
                val failed = Operation.State.FAILURE(RuntimeException("Simulated initial WorkManager failure"))
                val future = SettableFuture.create<Operation.State.SUCCESS>().apply {
                    setException(RuntimeException("Simulated initial WorkManager failure"))
                }
                object : Operation {
                    override fun getState(): LiveData<Operation.State> = MutableLiveData(failed)
                    override fun getResult(): ListenableFuture<Operation.State.SUCCESS> = future
                }
            } else {
                // BootRescheduleWorker recovery and subsequent WakeConfirmWorker enqueues succeed
                val future = SettableFuture.create<Operation.State.SUCCESS>().apply {
                    set(Operation.SUCCESS)
                }
                object : Operation {
                    override fun getState(): LiveData<Operation.State> = MutableLiveData(Operation.SUCCESS)
                    override fun getResult(): ListenableFuture<Operation.State.SUCCESS> = future
                }
            }
        }

        // Step 1: Initial stop-to-waiting fails initial enqueue, engages BootRescheduleWorker recovery
        val (waiting, controller) = admitAndStopToWaiting(alarm, baseWallMs, baseElapsedMs)
        controller.destroy()

        // Verify recovery trigger was registered (RecoveryRegistered)
        assertTrue(
            "BootRescheduleWorker must be enqueued as recovery trigger",
            enqueuedRequests.any { it.first == BootRescheduleWorker.WORK_NAME }
        )

        // Stop failing activate enqueue for subsequent real recovery steps
        failInitialActivateEnqueue = false
        enqueuedRequests.clear()

        // Step 2: Execute BootRescheduleWorker (real recovery worker)
        val bootWorker = TestListenableWorkerBuilder<BootRescheduleWorker>(context)
            .setWorkerFactory(object : WorkerFactory() {
                override fun createWorker(
                    appContext: Context,
                    workerClassName: String,
                    workerParameters: WorkerParameters
                ): ListenableWorker = BootRescheduleWorker(
                    context = appContext,
                    workerParams = workerParameters,
                    alarmScheduler = buildRealScheduler(),
                    alarmRepository = alarmRepository,
                    sessionRuntimeBridgeAuthority = activeAuthority,
                    alarmSessionRepository = sessionRepository,
                    alarmSessionTransitionEngine = AlarmSessionTransitionEngine(sessionRepository),
                    alarmSessionRuntimeBridge = activeBridge,
                    scheduleAuthorityOwnerProvider = javax.inject.Provider {
                        ScheduleAuthorityOwner(
                            authorityDao = db.scheduleAuthorityDao(),
                            mainSlotApplier = MainSlotApplier { true },
                            exactPermissionChecker = { true }
                        )
                    },
                    preferencesManager = appEntryPoint.preferencesManager()
                )
            })
            .build()
        bootWorker.allowPartialCanonicalTestHarness = true
        bootWorker.testCanonicalBridgeAuthorityOverride = activeAuthority
        bootWorker.canonicalWallClockProvider = { baseWallMs + 30_000L }
        bootWorker.canonicalElapsedRealtimeProvider = { baseElapsedMs + 30_000L }
        bootWorker.canonicalBootCountProvider = { baseBootCount }

        val bootResult = bootWorker.doWork()
        assertEquals(ListenableWorker.Result.success(), bootResult)

        // Step 3: Verify authentic ACTIVATE phase registration occurred post-reconcile with ExistingWorkPolicy.REPLACE
        val expectedCycleKey1 = WakeConfirmWorker.canonicalCycleKey(waiting.sessionId, waiting.sessionVersion)
        val activateWorkName = "${expectedCycleKey1}_activate"
        val activateReq = enqueuedRequests.firstOrNull { it.first == activateWorkName }
        assertNotNull("Authentic ACTIVATE phase unique work must be enqueued by BootRescheduleWorker", activateReq)
        val activatePolicy = policiesUsed.firstOrNull { it.first == activateWorkName }?.second
        assertEquals("ACTIVATE enqueue must use ExistingWorkPolicy.REPLACE", ExistingWorkPolicy.REPLACE, activatePolicy)

        // Step 4: Advance clock to checkAt time and execute WakeConfirmWorker (ACTIVATE phase)
        val checkAtWall = waiting.refireEpochMs + 1_000L
        val checkAtElapsed = baseElapsedMs + (waiting.refireEpochMs - baseWallMs) + 1_000L
        enqueuedRequests.clear()

        val activateWorker = buildWakeConfirmWorker(
            sessionId = waiting.sessionId,
            phase = WakeConfirmWorker.PHASE_ACTIVATE,
            version = waiting.sessionVersion,
            wallClock = { checkAtWall },
            elapsedClock = { checkAtElapsed }
        )

        val activateResult = activateWorker.doWork()
        assertEquals(ListenableWorker.Result.success(), activateResult)

        // Verify session transitioned to WAKE_CHECK_ACTIVE in Room
        val activeSession = sessionRepository.getSessionById(waiting.sessionId)!!
        assertEquals(AlarmSessionState.WAKE_CHECK_ACTIVE.name, activeSession.sessionState)
        assertEquals(waiting.sessionVersion + 1L, activeSession.sessionVersion)

        // Step 5: Verify authentic ACTIVE TIMEOUT phase registration occurred with ExistingWorkPolicy.REPLACE
        val expectedCycleKey2 = WakeConfirmWorker.canonicalCycleKey(activeSession.sessionId, activeSession.sessionVersion)
        val timeoutWorkName = "${expectedCycleKey2}_timeout"
        val timeoutReq = enqueuedRequests.firstOrNull { it.first == timeoutWorkName }
        assertNotNull("Authentic TIMEOUT phase unique work must be enqueued upon activation", timeoutReq)
        val timeoutPolicy = policiesUsed.firstOrNull { it.first == timeoutWorkName }?.second
        assertEquals("TIMEOUT enqueue must use ExistingWorkPolicy.REPLACE", ExistingWorkPolicy.REPLACE, timeoutPolicy)
    }

    @Test
    fun `f58 wakeconfirm pre-election transient conflict returns Result_retry and preserves prompt`() = runBlocking {
        val alarm = insertTestAlarm(
            id = 4404L,
            repeatDays = setOf(DayOfWeek.THURSDAY),
            wakeConfirmEnabled = true,
            wakeConfirmDelayMinutes = 2
        )
        val (waiting, controller) = admitAndStopToWaiting(alarm, baseWallMs, baseElapsedMs)
        controller.destroy()

        // Mock active bridge to return transient BlockedByUnknownOrQuarantine during pre-election
        val mockBridge = mockk<AlarmSessionRuntimeBridge>(relaxed = true)
        coEvery { mockBridge.getSessionById(waiting.sessionId) } returns waiting
        coEvery {
            mockBridge.electForegroundOwner(any(), any(), any(), any(), any())
        } returns LifoForegroundElectionResult.BlockedByUnknownOrQuarantine(
            reason = "POST_RECONCILE_WATERMARK_ABA_DRIFT",
            blockingSessionId = waiting.sessionId
        )

        val worker = buildWakeConfirmWorker(
            sessionId = waiting.sessionId,
            phase = WakeConfirmWorker.PHASE_ACTIVATE,
            version = waiting.sessionVersion,
            wallClock = { baseWallMs + 10_000L },
            elapsedClock = { baseElapsedMs + 10_000L },
            bridge = mockBridge
        )

        val result = worker.doWork()
        assertEquals(
            "Transient election conflict MUST return Result.retry()",
            ListenableWorker.Result.retry(),
            result
        )

        // Verify session was NOT completed
        val currentSession = sessionRepository.getSessionById(waiting.sessionId)!!
        assertEquals(AlarmSessionState.WAKE_CHECK_WAITING.name, currentSession.sessionState)
    }

    @Test
    fun `f58 wakeconfirm pre-election definitive quarantine cancels prompt and returns Result_success`() = runBlocking {
        val alarm = insertTestAlarm(
            id = 4405L,
            repeatDays = setOf(DayOfWeek.FRIDAY),
            wakeConfirmEnabled = true,
            wakeConfirmDelayMinutes = 2
        )
        val (waiting, controller) = admitAndStopToWaiting(alarm, baseWallMs, baseElapsedMs)
        controller.destroy()

        val mockBridge = mockk<AlarmSessionRuntimeBridge>(relaxed = true)
        coEvery { mockBridge.getSessionById(waiting.sessionId) } returns waiting
        coEvery {
            mockBridge.electForegroundOwner(any(), any(), any(), any(), any())
        } returns LifoForegroundElectionResult.BlockedByUnknownOrQuarantine(
            reason = "R06_SNOOZE_WITNESS_CORRUPT",
            blockingSessionId = waiting.sessionId
        )

        val worker = buildWakeConfirmWorker(
            sessionId = waiting.sessionId,
            phase = WakeConfirmWorker.PHASE_ACTIVATE,
            version = waiting.sessionVersion,
            wallClock = { baseWallMs + 10_000L },
            elapsedClock = { baseElapsedMs + 10_000L },
            bridge = mockBridge
        )

        val result = worker.doWork()
        assertEquals(
            "Definitive quarantine MUST return Result.success() fail-closed",
            ListenableWorker.Result.success(),
            result
        )
    }

    @Test
    fun `f58 early timeout with monotonic deadline preserves prompt and reschedules with monotonic duration`() = runBlocking {
        val alarm = insertTestAlarm(
            id = 4406L,
            repeatDays = setOf(DayOfWeek.SATURDAY),
            wakeConfirmEnabled = true,
            wakeConfirmDelayMinutes = 2
        )
        val (waiting, controller) = admitAndStopToWaiting(alarm, baseWallMs, baseElapsedMs)
        controller.destroy()

        // Transition session to WAKE_CHECK_ACTIVE with monotonic deadline
        val activateWall = waiting.refireEpochMs
        val activateElapsed = baseElapsedMs + 120_000L
        val deadlineElapsed = activateElapsed + 60_000L
        val deadlineEpoch = activateWall + 60_000L

        db.openHelper.writableDatabase.execSQL(
            """
            UPDATE alarm_sessions SET
                sessionState = ?,
                sessionVersion = ?,
                wakeCheckDeadlineElapsedMs = ?,
                wakeCheckDeadlineEpochMs = ?,
                wakeCheckBootCount = ?
            WHERE sessionId = ?
            """.trimIndent(),
            arrayOf<Any>(
                AlarmSessionState.WAKE_CHECK_ACTIVE.name,
                waiting.sessionVersion + 1L,
                deadlineElapsed,
                deadlineEpoch,
                baseBootCount,
                waiting.sessionId
            )
        )
        val activeSession = sessionRepository.getSessionById(waiting.sessionId)!!
        assertEquals(AlarmSessionState.WAKE_CHECK_ACTIVE.name, activeSession.sessionState)

        // Clear recorded requests
        enqueuedRequests.clear()

        // Simulate Wall Clock Jump Forward: wall clock is past deadline (+120s),
        // but monotonic elapsed time is only 20s in (deadline is at +60s, so 40s remaining!)
        val shiftedWallMs = activateWall + 120_000L
        val currentElapsedMs = activateElapsed + 20_000L

        val worker = buildWakeConfirmWorker(
            sessionId = activeSession.sessionId,
            phase = WakeConfirmWorker.PHASE_TIMEOUT,
            version = activeSession.sessionVersion,
            wallClock = { shiftedWallMs },
            elapsedClock = { currentElapsedMs }
        )

        val result = worker.doWork()
        assertEquals(
            "Early callback via monotonic check must return Result.success()",
            ListenableWorker.Result.success(),
            result
        )

        // Verify that timeout was re-enqueued
        val expectedCycleKey = WakeConfirmWorker.canonicalCycleKey(activeSession.sessionId, activeSession.sessionVersion)
        val timeoutReq = enqueuedRequests.firstOrNull { it.first == "${expectedCycleKey}_timeout" }
        assertNotNull("Timeout must be re-enqueued for remaining duration", timeoutReq)

        // Session must remain in WAKE_CHECK_ACTIVE (not timed out to FIRING)
        val postSession = sessionRepository.getSessionById(activeSession.sessionId)!!
        assertEquals(AlarmSessionState.WAKE_CHECK_ACTIVE.name, postSession.sessionState)
    }

    @Test
    fun `f58 boot reschedule worker recovers unexpired WAKE_CHECK_ACTIVE session by re-enqueuing timeout`() = runBlocking {
        val alarm = insertTestAlarm(
            id = 4407L,
            repeatDays = setOf(DayOfWeek.SUNDAY),
            wakeConfirmEnabled = true,
            wakeConfirmDelayMinutes = 3
        )
        val (waiting, controller) = admitAndStopToWaiting(alarm, baseWallMs, baseElapsedMs)
        controller.destroy()

        val activateWall = waiting.refireEpochMs
        val activateElapsed = baseElapsedMs + 180_000L
        val deadlineElapsed = activateElapsed + 60_000L
        val deadlineEpoch = activateWall + 60_000L

        db.openHelper.writableDatabase.execSQL(
            """
            UPDATE alarm_sessions SET
                sessionState = ?,
                sessionVersion = ?,
                wakeCheckDeadlineElapsedMs = ?,
                wakeCheckDeadlineEpochMs = ?,
                wakeCheckBootCount = ?
            WHERE sessionId = ?
            """.trimIndent(),
            arrayOf<Any>(
                AlarmSessionState.WAKE_CHECK_ACTIVE.name,
                waiting.sessionVersion + 1L,
                deadlineElapsed,
                deadlineEpoch,
                baseBootCount,
                waiting.sessionId
            )
        )
        val activeSession = sessionRepository.getSessionById(waiting.sessionId)!!
        enqueuedRequests.clear()

        val worker = TestListenableWorkerBuilder<BootRescheduleWorker>(context)
            .setWorkerFactory(object : WorkerFactory() {
                override fun createWorker(
                    appContext: Context,
                    workerClassName: String,
                    workerParameters: WorkerParameters
                ): ListenableWorker = BootRescheduleWorker(
                    context = appContext,
                    workerParams = workerParameters,
                    alarmScheduler = buildRealScheduler(),
                    alarmRepository = alarmRepository,
                    sessionRuntimeBridgeAuthority = activeAuthority,
                    alarmSessionRepository = sessionRepository,
                    alarmSessionTransitionEngine = AlarmSessionTransitionEngine(sessionRepository),
                    alarmSessionRuntimeBridge = activeBridge,
                    scheduleAuthorityOwnerProvider = javax.inject.Provider {
                        ScheduleAuthorityOwner(
                            authorityDao = db.scheduleAuthorityDao(),
                            mainSlotApplier = MainSlotApplier { true },
                            exactPermissionChecker = { true }
                        )
                    },
                    preferencesManager = appEntryPoint.preferencesManager()
                )
            })
            .build()
        worker.allowPartialCanonicalTestHarness = true
        worker.testCanonicalBridgeAuthorityOverride = activeAuthority
        worker.canonicalWallClockProvider = { activateWall + 20_000L }
        worker.canonicalElapsedRealtimeProvider = { activateElapsed + 20_000L }
        worker.canonicalBootCountProvider = { baseBootCount }

        val result = worker.doWork()
        assertEquals(ListenableWorker.Result.success(), result)

        val expectedCycleKey = WakeConfirmWorker.canonicalCycleKey(activeSession.sessionId, activeSession.sessionVersion)
        val timeoutReq = enqueuedRequests.firstOrNull { it.first == "${expectedCycleKey}_timeout" }
        assertNotNull("BootRescheduleWorker must re-enqueue _timeout work for unexpired WAKE_CHECK_ACTIVE session", timeoutReq)

        val postSession = sessionRepository.getSessionById(activeSession.sessionId)!!
        assertEquals(AlarmSessionState.WAKE_CHECK_ACTIVE.name, postSession.sessionState)
        assertEquals(activeSession.sessionVersion, postSession.sessionVersion)
    }

    @Test
    fun `f58 boot reschedule worker transitions expired WAKE_CHECK_ACTIVE session to FIRING via WakeCheckTimeout`() = runBlocking {
        val alarm = insertTestAlarm(
            id = 4408L,
            repeatDays = setOf(DayOfWeek.MONDAY),
            wakeConfirmEnabled = true,
            wakeConfirmDelayMinutes = 3
        )
        val (waiting, controller) = admitAndStopToWaiting(alarm, baseWallMs, baseElapsedMs)
        controller.destroy()

        val activateWall = waiting.refireEpochMs
        val activateElapsed = baseElapsedMs + 180_000L
        val deadlineElapsed = activateElapsed + 60_000L
        val deadlineEpoch = activateWall + 60_000L

        db.openHelper.writableDatabase.execSQL(
            """
            UPDATE alarm_sessions SET
                sessionState = ?,
                sessionVersion = ?,
                wakeCheckDeadlineElapsedMs = ?,
                wakeCheckDeadlineEpochMs = ?,
                wakeCheckBootCount = ?
            WHERE sessionId = ?
            """.trimIndent(),
            arrayOf<Any>(
                AlarmSessionState.WAKE_CHECK_ACTIVE.name,
                waiting.sessionVersion + 1L,
                deadlineElapsed,
                deadlineEpoch,
                baseBootCount,
                waiting.sessionId
            )
        )
        val activeSession = sessionRepository.getSessionById(waiting.sessionId)!!
        enqueuedRequests.clear()

        val worker = TestListenableWorkerBuilder<BootRescheduleWorker>(context)
            .setWorkerFactory(object : WorkerFactory() {
                override fun createWorker(
                    appContext: Context,
                    workerClassName: String,
                    workerParameters: WorkerParameters
                ): ListenableWorker = BootRescheduleWorker(
                    context = appContext,
                    workerParams = workerParameters,
                    alarmScheduler = buildRealScheduler(),
                    alarmRepository = alarmRepository,
                    sessionRuntimeBridgeAuthority = activeAuthority,
                    alarmSessionRepository = sessionRepository,
                    alarmSessionTransitionEngine = AlarmSessionTransitionEngine(sessionRepository),
                    alarmSessionRuntimeBridge = activeBridge,
                    scheduleAuthorityOwnerProvider = javax.inject.Provider {
                        ScheduleAuthorityOwner(
                            authorityDao = db.scheduleAuthorityDao(),
                            mainSlotApplier = MainSlotApplier { true },
                            exactPermissionChecker = { true }
                        )
                    },
                    preferencesManager = appEntryPoint.preferencesManager()
                )
            })
            .build()
        worker.allowPartialCanonicalTestHarness = true
        worker.testCanonicalBridgeAuthorityOverride = activeAuthority
        worker.canonicalWallClockProvider = { deadlineEpoch + 5_000L }
        worker.canonicalElapsedRealtimeProvider = { deadlineElapsed + 5_000L }
        worker.canonicalBootCountProvider = { baseBootCount }

        val result = worker.doWork()
        assertEquals(ListenableWorker.Result.success(), result)

        val summary = worker.lastCanonicalRecoverySummary
        assertNotNull(summary)
        assertEquals(0, summary!!.sessionCasFailedCount)
        assertTrue(summary.sessionCasSucceededCount >= 1)

        val postSession = sessionRepository.getSessionById(activeSession.sessionId)!!
        assertEquals(AlarmSessionState.FIRING.name, postSession.sessionState)
        assertEquals(activeSession.sessionVersion + 1L, postSession.sessionVersion)
        assertEquals("RUNNING", postSession.fgTimerState)
    }
}
