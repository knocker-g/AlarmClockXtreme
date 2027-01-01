package com.sysadmindoc.alarmclock.domain.session

import android.Manifest
import android.app.AlarmManager
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.provider.AlarmClock
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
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
import com.sysadmindoc.alarmclock.data.local.entity.AlarmGroup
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
import com.sysadmindoc.alarmclock.domain.QuickAlarmScheduler
import com.sysadmindoc.alarmclock.platform.AlarmClockHandleResult
import com.sysadmindoc.alarmclock.platform.AlarmClockIntentDeliveryGuard
import com.sysadmindoc.alarmclock.platform.AlarmClockIntentHandler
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
import com.sysadmindoc.alarmclock.ui.timer.TimerStore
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class Kno42P1A1ContractClosureTest {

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
    private val baseWallMs = 1_890_000_000_000L
    private val baseElapsedMs = 2_400_000L
    private val baseBootCount = 41L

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

    private fun stubWorkManagerAsyncFailure() {
        every {
            mockWorkManager.enqueueUniqueWork(
                any<String>(),
                any<ExistingWorkPolicy>(),
                any<OneTimeWorkRequest>()
            )
        } answers {
            val failed = Operation.State.FAILURE(RuntimeException("WorkManager async enqueue failed"))
            val future = SettableFuture.create<Operation.State.SUCCESS>().apply {
                setException(RuntimeException("WorkManager async enqueue failed"))
            }
            object : Operation {
                override fun getState(): LiveData<Operation.State> = MutableLiveData(failed)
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
            processSessionToken = "kno42-p1a1-test"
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

    // =========================================================================
    // F58: Durable Deadline / WorkManager Result / Recovery / Early Callbacks
    // =========================================================================

    @Test
    fun `f58 missing durable deadlines fail closed without synthesizing now plus 60s`() = runBlocking {
        val alarm = insertTestAlarm(
            id = 4301L,
            repeatDays = setOf(DayOfWeek.MONDAY),
            wakeConfirmEnabled = true,
            wakeConfirmDelayMinutes = 3
        )
        val (waiting, controller) = admitAndStopToWaiting(alarm, baseWallMs, baseElapsedMs)
        controller.destroy()

        // 1. Corrupt WAKE_CHECK_WAITING refireEpochMs <= 0 -> enqueue & worker fail closed without activating
        db.openHelper.writableDatabase.execSQL(
            "UPDATE alarm_sessions SET refireEpochMs = 0 WHERE sessionId = ?",
            arrayOf(waiting.sessionId)
        )
        val corruptedWaiting = sessionRepository.getSessionById(waiting.sessionId)!!
        val waitEnqueue = WakeConfirmWorker.enqueueCanonicalWakeCheckWait(context, corruptedWaiting, baseWallMs)
        assertTrue(waitEnqueue is WakeConfirmWorker.CanonicalEnqueueOutcome.Failed)

        val actResult = buildWakeConfirmWorker(
            sessionId = waiting.sessionId,
            phase = WakeConfirmWorker.PHASE_ACTIVATE,
            version = waiting.sessionVersion,
            wallClock = { baseWallMs + 10_000L },
            elapsedClock = { baseElapsedMs + 10_000L }
        ).doWork()
        assertEquals(ListenableWorker.Result.failure(), actResult)
        assertEquals(
            AlarmSessionState.WAKE_CHECK_WAITING.name,
            sessionRepository.getSessionById(waiting.sessionId)!!.sessionState
        )

        // 2. Corrupt WAKE_CHECK_ACTIVE wakeCheckDeadlineEpochMs <= 0 -> timeout enqueue & worker fail closed
        db.openHelper.writableDatabase.execSQL(
            "UPDATE alarm_sessions SET sessionState = ?, sessionVersion = ?, wakeCheckDeadlineEpochMs = 0 WHERE sessionId = ?",
            arrayOf<Any>(AlarmSessionState.WAKE_CHECK_ACTIVE.name, waiting.sessionVersion + 1L, waiting.sessionId)
        )
        val corruptedActive = sessionRepository.getSessionById(waiting.sessionId)!!
        val timeoutEnqueue = WakeConfirmWorker.enqueueCanonicalWakeCheckTimeout(context, corruptedActive, baseWallMs)
        assertTrue(timeoutEnqueue is WakeConfirmWorker.CanonicalEnqueueOutcome.Failed)

        val timeoutResult = buildWakeConfirmWorker(
            sessionId = waiting.sessionId,
            phase = WakeConfirmWorker.PHASE_TIMEOUT,
            version = corruptedActive.sessionVersion,
            wallClock = { baseWallMs + 20_000L },
            elapsedClock = { baseElapsedMs + 20_000L }
        ).doWork()
        assertEquals(ListenableWorker.Result.failure(), timeoutResult)
        assertEquals(
            AlarmSessionState.WAKE_CHECK_ACTIVE.name,
            sessionRepository.getSessionById(waiting.sessionId)!!.sessionState
        )
    }

    @Test
    fun `f58 workmanager sync and async failures are surfaced and activate retry recovers timeout from persisted deadline`() = runBlocking {
        val alarm = insertTestAlarm(
            id = 4302L,
            repeatDays = setOf(DayOfWeek.TUESDAY),
            wakeConfirmEnabled = true,
            wakeConfirmDelayMinutes = 3
        )
        val (waiting, controller) = admitAndStopToWaiting(alarm, baseWallMs, baseElapsedMs)
        controller.destroy()

        // 1. Sync throw and async FAILURE both produce Failed(isTransient = true)
        every {
            mockWorkManager.enqueueUniqueWork(any<String>(), any<ExistingWorkPolicy>(), any<OneTimeWorkRequest>())
        } throws IllegalStateException("WorkManager binder dead")
        val syncFail = WakeConfirmWorker.enqueueCanonicalWakeCheckWait(context, waiting, baseWallMs)
        assertTrue(syncFail is WakeConfirmWorker.CanonicalEnqueueOutcome.Failed && syncFail.isTransient)

        stubWorkManagerAsyncFailure()
        val asyncFail = WakeConfirmWorker.enqueueCanonicalWakeCheckWait(context, waiting, baseWallMs)
        assertTrue(asyncFail is WakeConfirmWorker.CanonicalEnqueueOutcome.Failed && asyncFail.isTransient)

        // 2. PHASE_ACTIVATE succeeds state transition but TIMEOUT enqueue fails -> Result.retry() (never success!)
        val activateWall = waiting.refireEpochMs
        val activateElapsed = baseElapsedMs + 3 * 60_000L
        val firstAttempt = buildWakeConfirmWorker(
            sessionId = waiting.sessionId,
            phase = WakeConfirmWorker.PHASE_ACTIVATE,
            version = waiting.sessionVersion,
            wallClock = { activateWall },
            elapsedClock = { activateElapsed }
        ).doWork()
        assertEquals(ListenableWorker.Result.retry(), firstAttempt)

        val activeAfterCommit = sessionRepository.getSessionById(waiting.sessionId)!!
        assertEquals(AlarmSessionState.WAKE_CHECK_ACTIVE.name, activeAfterCommit.sessionState)
        assertEquals(waiting.sessionVersion + 1L, activeAfterCommit.sessionVersion)
        val durableDeadline = activeAfterCommit.wakeCheckDeadlineEpochMs
        assertTrue(durableDeadline > activateWall)

        // 3. WorkManager recovers; retry of the SAME PHASE_ACTIVATE work recovers timeout enqueue & prompt
        //    WITHOUT re-activating, WITHOUT incrementing sessionVersion, and WITHOUT shifting deadline!
        stubWorkManagerSuccess()
        enqueuedRequests.clear()
        val retryAttempt = buildWakeConfirmWorker(
            sessionId = waiting.sessionId,
            phase = WakeConfirmWorker.PHASE_ACTIVATE,
            version = waiting.sessionVersion,
            wallClock = { activateWall + 15_000L },
            elapsedClock = { activateElapsed + 15_000L }
        ).doWork()
        assertEquals(ListenableWorker.Result.success(), retryAttempt)

        val activeAfterRetry = sessionRepository.getSessionById(waiting.sessionId)!!
        assertEquals(activeAfterCommit.sessionVersion, activeAfterRetry.sessionVersion)
        assertEquals(durableDeadline, activeAfterRetry.wakeCheckDeadlineEpochMs)
        assertEquals(1, enqueuedRequests.size)
        assertEquals("${WakeConfirmWorker.canonicalCycleKey(waiting.sessionId, activeAfterCommit.sessionVersion)}_timeout", enqueuedRequests.single().first)

        val nm = context.getSystemService(NotificationManager::class.java)
        val wakeCheckNotifs = shadowOf(nm).allNotifications.filter {
            it.channelId == WakeConfirmWorker.CHANNEL_WAKE_CONFIRM
        }
        assertEquals(1, wakeCheckNotifs.size)
    }

    @Test
    fun `f58 dismiss records enqueue failure outside mutex when wait enqueue fails asynchronously`() = runBlocking {
        val alarm = insertTestAlarm(
            id = 4303L,
            repeatDays = setOf(DayOfWeek.WEDNESDAY),
            wakeConfirmEnabled = true,
            wakeConfirmDelayMinutes = 3
        )
        stubWorkManagerAsyncFailure()
        val (_, controller) = admitAndStopToWaiting(alarm, baseWallMs, baseElapsedMs)
        controller.destroy()

        val incidents = incidentRepository.getRecent(20)
        assertTrue(
            "Expected WAKE_CHECK_WAIT_ENQUEUE_FAILED incident when async WorkManager enqueue fails",
            incidents.any { it.reasonCode.startsWith("WAKE_CHECK_WAIT_ENQUEUE_FAILED_") }
        )
        assertFalse(
            "Must NOT log WAKE_CHECK_WAITING_ENQUEUED when enqueue failed",
            incidents.any { it.reasonCode == "WAKE_CHECK_WAITING_ENQUEUED" }
        )
    }

    @Test
    fun `f58 early activate keeps waiting and early timeout preserves canonical prompt while rescheduling remaining`() = runBlocking {
        val alarm = insertTestAlarm(
            id = 4304L,
            repeatDays = setOf(DayOfWeek.THURSDAY),
            wakeConfirmEnabled = true,
            wakeConfirmDelayMinutes = 5
        )
        val (waiting, controller) = admitAndStopToWaiting(alarm, baseWallMs, baseElapsedMs)
        controller.destroy()

        // Early PHASE_ACTIVATE (60s before refireEpochMs)
        enqueuedRequests.clear()
        val earlyActRes = buildWakeConfirmWorker(
            sessionId = waiting.sessionId,
            phase = WakeConfirmWorker.PHASE_ACTIVATE,
            version = waiting.sessionVersion,
            wallClock = { waiting.refireEpochMs - 60_000L },
            elapsedClock = { baseElapsedMs + 4 * 60_000L }
        ).doWork()
        assertEquals(ListenableWorker.Result.success(), earlyActRes)
        assertEquals(
            AlarmSessionState.WAKE_CHECK_WAITING.name,
            sessionRepository.getSessionById(waiting.sessionId)!!.sessionState
        )
        assertEquals("${WakeConfirmWorker.canonicalCycleKey(waiting.sessionId, waiting.sessionVersion)}_activate", enqueuedRequests.single().first)

        // Real activate
        val actRes = buildWakeConfirmWorker(
            sessionId = waiting.sessionId,
            phase = WakeConfirmWorker.PHASE_ACTIVATE,
            version = waiting.sessionVersion,
            wallClock = { waiting.refireEpochMs },
            elapsedClock = { baseElapsedMs + 5 * 60_000L }
        ).doWork()
        assertEquals(ListenableWorker.Result.success(), actRes)
        val activeWc = sessionRepository.getSessionById(waiting.sessionId)!!
        val notifTag = WakeConfirmWorker.canonicalNotificationTag(activeWc.sessionId, activeWc.sessionVersion)
        val notifId = WakeConfirmWorker.canonicalNotificationId(activeWc.sessionId, activeWc.sessionVersion)
        val nm = context.getSystemService(NotificationManager::class.java)
        val shadowNm = shadowOf(nm)
        val activatedNotification = shadowNm.getNotification(notifTag, notifId)
        assertNotNull("Wake check notification must be posted for active cycle", activatedNotification)
        assertEquals(WakeConfirmWorker.CHANNEL_WAKE_CONFIRM, activatedNotification!!.channelId)
        val wakeCheckNotifsAfterActivate = shadowNm.allNotifications.filter {
            it.channelId == WakeConfirmWorker.CHANNEL_WAKE_CONFIRM
        }
        assertEquals(1, wakeCheckNotifsAfterActivate.size)

        // Early PHASE_TIMEOUT (20s before wakeCheckDeadlineEpochMs) -> preserves prompt & reschedules timeout
        enqueuedRequests.clear()
        val earlyTimeoutRes = buildWakeConfirmWorker(
            sessionId = activeWc.sessionId,
            phase = WakeConfirmWorker.PHASE_TIMEOUT,
            version = activeWc.sessionVersion,
            wallClock = { activeWc.wakeCheckDeadlineEpochMs - 20_000L },
            elapsedClock = { baseElapsedMs + 5 * 60_000L + 40_000L }
        ).doWork()
        assertEquals(ListenableWorker.Result.success(), earlyTimeoutRes)
        assertEquals(
            AlarmSessionState.WAKE_CHECK_ACTIVE.name,
            sessionRepository.getSessionById(waiting.sessionId)!!.sessionState
        )
        val preservedNotification = shadowNm.getNotification(notifTag, notifId)
        assertNotNull(
            "Early timeout callback MUST preserve canonical Wake Check notification prompt",
            preservedNotification
        )
        assertEquals(WakeConfirmWorker.CHANNEL_WAKE_CONFIRM, preservedNotification!!.channelId)
        val wakeCheckNotifsAfterEarlyTimeout = shadowNm.allNotifications.filter {
            it.channelId == WakeConfirmWorker.CHANNEL_WAKE_CONFIRM
        }
        assertEquals(
            "Early timeout callback MUST preserve canonical Wake Check notification prompt",
            1,
            wakeCheckNotifsAfterEarlyTimeout.size
        )
        assertEquals(
            "${WakeConfirmWorker.canonicalCycleKey(activeWc.sessionId, activeWc.sessionVersion)}_timeout",
            enqueuedRequests.single().first
        )

        // Stale PHASE_TIMEOUT for wrong cycle version -> cancels prompt and returns success (non-retry)
        val staleTimeoutRes = buildWakeConfirmWorker(
            sessionId = activeWc.sessionId,
            phase = WakeConfirmWorker.PHASE_TIMEOUT,
            version = activeWc.sessionVersion - 1L,
            wallClock = { activeWc.wakeCheckDeadlineEpochMs + 1_000L },
            elapsedClock = { baseElapsedMs + 6 * 60_000L + 1_000L }
        ).doWork()
        assertEquals(ListenableWorker.Result.success(), staleTimeoutRes)
    }

    // =========================================================================
    // F59: Exact UI Action Correlation / Guard Integrity / Lease Re-Binding
    // =========================================================================

    @Test
    fun `f59 strict UI action correlation rejects blank id zero version wrong action and recovers via room projection`(): Unit = runBlocking<Unit> {
        val alarm = insertTestAlarm(
            id = 4305L,
            repeatDays = setOf(DayOfWeek.FRIDAY),
            wakeConfirmEnabled = true,
            wakeConfirmDelayMinutes = 2,
            challengeType = "NONE"
        )
        val (waiting, controller) = admitAndStopToWaiting(alarm, baseWallMs, baseElapsedMs)
        controller.destroy()

        var nowWall = waiting.refireEpochMs
        var nowElapsed = baseElapsedMs + 2 * 60_000L
        buildWakeConfirmWorker(
            waiting.sessionId,
            WakeConfirmWorker.PHASE_ACTIVATE,
            waiting.sessionVersion,
            { nowWall },
            { nowElapsed }
        ).doWork()
        val activeWc = sessionRepository.getSessionById(waiting.sessionId)!!
        val operationalEnv = AlarmService.activeCanonicalEnvelope.value!!

        // Launch AlarmFiringActivity cleanly from MainActivity-style read-only intent
        val launchIntent = AlarmFireDismissContract.firingActivityIntent(
            context = context,
            alarmId = alarm.id,
            scheduledAt = alarm.nextTriggerTime,
            fireId = activeWc.fireId,
            canonicalEnvelope = AlarmFireDismissContract.CanonicalEnvelope.fromSession(activeWc),
            alarmState = AlarmSessionState.WAKE_CHECK_ACTIVE.name,
            refireAt = activeWc.wakeCheckDeadlineEpochMs
        )
        val dispatched = mutableListOf<Intent>()
        val actCtrl = Robolectric.buildActivity(AlarmFiringActivity::class.java, launchIntent)
        val act = actCtrl.get()
        act.testCanonicalBridgeProvider = { activeBridge }
        act.testClockAndBootProvider = { Triple(nowWall, nowElapsed, baseBootCount) }
        act.testStartForegroundServiceOverride = { intent -> dispatched.add(intent) }
        actCtrl.create().start().resume()

        val vm = ViewModelProvider(act)[AlarmFiringViewModel::class.java]
        withTimeout(5_000L) {
            while (!vm.uiState.value.alarmLoaded) {
                ShadowLooper.idleMainLooper()
                delay(10L)
            }
        }
        assertEquals(operationalEnv.leaseToken, vm.uiState.value.leaseToken)

        // 1. Unsubmitted event never matches
        assertFalse(
            vm.matchesPendingCanonicalAction(
                AlarmService.CanonicalUiActionEvent.Rejected(
                    alarmId = alarm.id,
                    sessionId = activeWc.sessionId,
                    reasonCode = "UNSUBMITTED",
                    actionRequestId = "req-x",
                    submittedVersion = activeWc.sessionVersion,
                    action = AlarmService.ACTION_WAKE_UP
                ),
                activeWc.sessionId,
                alarm.id
            )
        )

        // 2. Submit WAKE_UP -> actionInFlight = true
        val reqId = vm.beginCanonicalAction(activeWc.sessionVersion, AlarmService.ACTION_WAKE_UP)
        assertTrue(vm.uiState.value.actionInFlight)

        // Blank actionRequestId, version=0, wrong action all fail to match & MUST NOT clear guard!
        val invalidEvents = listOf(
            AlarmService.CanonicalUiActionEvent.Rejected(alarm.id, activeWc.sessionId, "R1", "", activeWc.sessionVersion, AlarmService.ACTION_WAKE_UP),
            AlarmService.CanonicalUiActionEvent.Rejected(alarm.id, activeWc.sessionId, "R2", reqId, 0L, AlarmService.ACTION_WAKE_UP),
            AlarmService.CanonicalUiActionEvent.Rejected(alarm.id, activeWc.sessionId, "R3", reqId, activeWc.sessionVersion, AlarmService.ACTION_DISMISS),
            AlarmService.CanonicalUiActionEvent.Committed(alarm.id, activeWc.sessionId, AlarmService.ACTION_DISMISS, reqId, activeWc.sessionVersion)
        )
        invalidEvents.forEach { ev ->
            assertFalse(vm.matchesPendingCanonicalAction(ev, activeWc.sessionId, alarm.id))
            AlarmService.canonicalUiActionEvents.tryEmit(ev)
        }
        ShadowLooper.idleMainLooper()
        assertTrue("Mismatched/blank/zero-version events must NOT clear actionInFlight", vm.uiState.value.actionInFlight)

        // Exact 4-tuple match succeeds
        assertTrue(
            vm.matchesPendingCanonicalAction(
                AlarmService.CanonicalUiActionEvent.Rejected(
                    alarmId = alarm.id,
                    sessionId = activeWc.sessionId,
                    reasonCode = "EXACT_REJECTED",
                    actionRequestId = reqId,
                    submittedVersion = activeWc.sessionVersion,
                    action = AlarmService.ACTION_WAKE_UP
                ),
                activeWc.sessionId,
                alarm.id
            )
        )

        // 3. Genuine FG lease rotation on bridge for SAME immutable session re-binds UI lease & preserves in-flight guard;
        //    stale lower-watermark envelope is rejected.
        activeBridge.releaseOwnerLeaseOnServiceDestroy(activeBridge.currentOwnerLeaseOrNull())
        val rotatedElection = activeBridge.electForegroundOwner(
            nowWallClockMs = nowWall + 1_000L,
            elapsedRealtimeMs = nowElapsed + 1_000L,
            bootCount = baseBootCount
        ) as LifoForegroundElectionResult.ForegroundOwner
        val rotatedLease = AlarmFireDismissContract.CanonicalEnvelope.fromSession(
            rotatedElection.session,
            rotatedElection.ownerLease
        )
        assertTrue(rotatedLease.ownerLeaseEpoch > operationalEnv.ownerLeaseEpoch)
        AlarmService.activeCanonicalEnvelope.value = rotatedLease
        withTimeout(5_000L) {
            while (vm.uiState.value.ownerLeaseEpoch != rotatedLease.ownerLeaseEpoch) {
                ShadowLooper.idleMainLooper()
                delay(10L)
            }
        }
        assertEquals(
            "Legitimate FG lease rotation on same immutable session must re-bind UI ownerLeaseEpoch",
            rotatedLease.ownerLeaseEpoch,
            vm.uiState.value.ownerLeaseEpoch
        )
        assertEquals(rotatedLease.leaseToken, vm.uiState.value.leaseToken)
        assertTrue(
            "Same-version FG lease rotation must preserve pending in-flight guard until matching outcome or projection change",
            vm.uiState.value.actionInFlight
        )

        val staleLowerWatermark = rotatedLease.copy(
            ownerLeaseEpoch = rotatedLease.ownerLeaseEpoch + 1L,
            leaseWatermark = rotatedLease.leaseWatermark - 1L,
            leaseToken = "stale-lower-watermark-token"
        )
        AlarmService.activeCanonicalEnvelope.value = staleLowerWatermark
        ShadowLooper.idleMainLooper()
        delay(50L)
        ShadowLooper.idleMainLooper()
        assertEquals(
            "Stale lower-watermark envelope must NOT overwrite rotated lease",
            rotatedLease.ownerLeaseEpoch,
            vm.uiState.value.ownerLeaseEpoch
        )
        assertEquals(rotatedLease.leaseToken, vm.uiState.value.leaseToken)

        // 4. Missed Committed event recovery via Room projection (timeout -> FIRING)
        nowWall = activeWc.wakeCheckDeadlineEpochMs + 1_000L
        nowElapsed += 61_000L
        val timeoutDeferred = async(Dispatchers.Default) {
            buildWakeConfirmWorker(
                activeWc.sessionId,
                WakeConfirmWorker.PHASE_TIMEOUT,
                activeWc.sessionVersion,
                { nowWall },
                { nowElapsed }
            ).doWork()
        }
        withTimeout(5_000L) {
            while (!timeoutDeferred.isCompleted) {
                ShadowLooper.idleMainLooper()
                delay(10L)
            }
        }
        assertEquals(ListenableWorker.Result.success(), timeoutDeferred.await())
        vm.refreshCanonicalProjection()
        withTimeout(5_000L) {
            while (vm.uiState.value.activeState != AlarmSessionState.FIRING.name || vm.uiState.value.actionInFlight) {
                ShadowLooper.idleMainLooper()
                delay(10L)
            }
        }
        assertFalse(vm.uiState.value.actionInFlight)
        assertEquals(AlarmSessionState.FIRING.name, vm.uiState.value.activeState)

        actCtrl.pause().stop().destroy()
    }

    // =========================================================================
    // F60: In-TX Active Session Locks (Batch Toggle / DeleteGroup / IntentHandler)
    // =========================================================================

    @Test
    fun `f60 in-tx active session locks block batch toggle deleteGroup and intent dismiss while preserving OS schedule`() = runBlocking {
        val groupName = "MorningGroup"
        db.alarmGroupDao().insert(AlarmGroup(name = groupName))

        val activeAlarm = insertTestAlarm(
            id = 4306L,
            label = "Group Active",
            group = groupName,
            isEnabled = true,
            repeatDays = setOf(DayOfWeek.MONDAY),
            wakeConfirmEnabled = true,
            wakeConfirmDelayMinutes = 3,
            nextTriggerTime = baseWallMs + 3_600_000L
        )
        val idleAlarm = insertTestAlarm(
            id = 4307L,
            label = "Group Idle",
            group = groupName,
            isEnabled = true,
            repeatDays = setOf(DayOfWeek.TUESDAY),
            wakeConfirmEnabled = false,
            nextTriggerTime = baseWallMs + 7_200_000L
        )
        val oneTimeNonRinging = insertTestAlarm(
            id = 4308L,
            label = "Active OneTime",
            isEnabled = true,
            repeatDays = emptySet(),
            wakeConfirmEnabled = true,
            wakeConfirmDelayMinutes = 4,
            nextTriggerTime = baseWallMs + 1_800_000L
        )

        val (waitingGroup, ctrl1) = admitAndStopToWaiting(activeAlarm, baseWallMs, baseElapsedMs)
        ctrl1.destroy()
        val (_, ctrl2) = admitAndStopToWaiting(oneTimeNonRinging, baseWallMs + 100L, baseElapsedMs + 100L)
        ctrl2.destroy()

        val guardedRepo = AlarmRepository(
            database = db,
            dao = db.alarmDao(),
            groupDao = db.alarmGroupDao(),
            coordinator = null,
            sessionBridgeAuthority = activeAuthority
        )

        // 1. updateAlarmsEnabledTransaction rolls back atomically if any alarm in batch has active session
        var batchBlocked = false
        try {
            guardedRepo.updateAlarmsEnabledTransaction(
                listOf(
                    idleAlarm.copy(isEnabled = false, nextTriggerTime = 0L),
                    activeAlarm.copy(isEnabled = false, nextTriggerTime = 0L)
                )
            )
        } catch (_: ActiveSessionMutationBlockedException) {
            batchBlocked = true
        }
        assertTrue("Batch toggle touching active session must fail atomically", batchBlocked)
        assertTrue("Rollback must keep idleAlarm enabled", alarmRepository.getById(idleAlarm.id)!!.isEnabled)
        assertTrue("Rollback must keep activeAlarm enabled", alarmRepository.getById(activeAlarm.id)!!.isEnabled)

        // 2. deleteGroupWithAlarms throws ActiveSessionMutationBlockedException & preserves group + alarms
        var deleteGroupBlocked = false
        try {
            guardedRepo.deleteGroupWithAlarms(groupName)
        } catch (_: ActiveSessionMutationBlockedException) {
            deleteGroupBlocked = true
        }
        assertTrue(deleteGroupBlocked)
        assertTrue(db.alarmGroupDao().getAll().any { it.name == groupName })
        assertNotNull(alarmRepository.getById(activeAlarm.id))
        assertNotNull(alarmRepository.getById(idleAlarm.id))

        // 3. AlarmEditViewModel.deleteGroup surfaces active_session_mutation_blocked
        val mockPrefs = createMockPreferences(AppSettings())
        // The screen takes a moment to open.
        coEvery { mockPrefs.getCurrentSettings() } coAnswers { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { delay(300L) }; AppSettings() }
        val editVm = AlarmEditViewModel(
            savedStateHandle = SavedStateHandle(mapOf("alarmId" to idleAlarm.id)),
            context = context,
            repository = guardedRepo,
            scheduler = buildRealScheduler(mockPrefs, guardedRepo),
            calculator = NextAlarmCalculator(),
            preferencesManager = mockPrefs,
            sessionBridgeAuthority = activeAuthority
        )
        // Nobody can delete the group before the screen shows the alarm; loading it would also replace the message.
        withTimeout(5_000L) {
            while (!editVm.uiState.value.isLoaded) {
                ShadowLooper.idleMainLooper()
                delay(10L)
            }
        }
        editVm.deleteGroup(groupName)
        withTimeout(5_000L) {
            while (editVm.uiState.value.saveError == null) {
                ShadowLooper.idleMainLooper()
                delay(10L)
            }
        }
        assertNotNull(editVm.uiState.value.saveError)
        assertTrue(db.alarmGroupDao().getAll().any { it.name == groupName })

        // 3b. AlarmListViewModel.setGroupEnabled skips active member cleanly & keeps activeAlarm enabled
        val schedulerSpy = buildRealScheduler(mockPrefs, guardedRepo)
        val listVm = AlarmListViewModel(
            context = context,
            repository = guardedRepo,
            scheduler = schedulerSpy,
            calculator = NextAlarmCalculator(),
            preferencesManager = mockPrefs,
            eventRepository = eventRepository,
            database = db,
            sessionBridgeAuthority = activeAuthority
        )
        val groupResult = listVm.setGroupEnabled(groupName, targetEnabled = false)
        assertEquals(1, groupResult.skippedCount)
        assertTrue(alarmRepository.getById(activeAlarm.id)!!.isEnabled)

        // 4. AlarmClockIntentHandler.dismissAlarm skips active non-ringing WAKE_CHECK_WAITING alarm
        val intentHandler = AlarmClockIntentHandler(
            context = context,
            repository = guardedRepo,
            scheduler = schedulerSpy,
            calculator = NextAlarmCalculator(),
            timerStore = TimerStore(context),
            deliveryGuard = AlarmClockIntentDeliveryGuard(context)
        ).apply {
            testCanonicalBridgeProvider = { activeBridge }
            testCanonicalBridgeResolutionOverride = { CanonicalBridgeResolution.Active(activeBridge) }
            testClockAndBootProvider = { Triple(baseWallMs + 2_000L, baseElapsedMs + 2_000L, baseBootCount) }
        }
        val dismissIntent = Intent(AlarmClock.ACTION_DISMISS_ALARM).apply {
            putExtra(AlarmClock.EXTRA_ALARM_SEARCH_MODE, AlarmClock.ALARM_SEARCH_MODE_LABEL)
            putExtra(AlarmClock.EXTRA_MESSAGE, "Active OneTime")
        }
        val handleRes = intentHandler.handle(dismissIntent)
        assertTrue(handleRes is AlarmClockHandleResult.CancelFailed)
        assertTrue(
            "One-time alarm in WAKE_CHECK_WAITING must remain enabled",
            alarmRepository.getById(oneTimeNonRinging.id)!!.isEnabled
        )

        // 5. Internal Quick cleanup contract remains unblocked once session transitions to COMPLETED
        val quickAlarm = insertTestAlarm(
            id = 4309L,
            label = "Quick",
            isQuickAlarm = true,
            wakeConfirmEnabled = false,
            nextTriggerTime = baseWallMs + 900_000L
        )
        val qSched = QuickAlarmScheduler(
            context = context,
            repository = guardedRepo
        )
        val quickDeleted = qSched.deleteCompletedQuickIfIdentityMatches(quickAlarm.id, quickAlarm.nextTriggerTime)
        assertTrue(quickDeleted)
        assertNull(alarmRepository.getById(quickAlarm.id))
        assertNotNull(sessionRepository.getSessionById(waitingGroup.sessionId))
    }

    // =========================================================================
    // F61: Effect Fences & Unverified Placeholder FSI Suppression
    // =========================================================================

    @Test
    fun `f61 canonical fallback aborts on invalid envelope or failed pre-notify verifier and stale refire suppresses FSI placeholder`(): Unit = runBlocking<Unit> {
        val alarm = insertTestAlarm(
            id = 4310L,
            repeatDays = setOf(DayOfWeek.SATURDAY),
            wakeConfirmEnabled = true,
            wakeConfirmDelayMinutes = 2,
            challengeType = "NONE"
        )
        val (waiting, controller) = admitAndStopToWaiting(alarm, baseWallMs, baseElapsedMs)
        controller.destroy()

        // 1. AlarmFullScreenFallback.postCanonical refuses invalid envelope
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.cancelAll()
        val invalidPosted = AlarmFullScreenFallback.postCanonical(
            context = context,
            alarmId = alarm.id,
            scheduledAt = alarm.nextTriggerTime,
            fireId = waiting.fireId,
            hideLabel = false,
            label = alarm.label,
            canonicalEnvelope = AlarmFireDismissContract.CanonicalEnvelope(
                sessionId = "",
                sessionVersion = 0L,
                generation = 0,
                revision = 0,
                occurrenceKey = ""
            ),
            preNotifyCanonicalVerifier = { true }
        )
        assertFalse(invalidPosted)
        assertEquals(0, shadowOf(nm).allNotifications.size)

        // 2. AlarmFullScreenFallback.postCanonical aborts when preNotifyCanonicalVerifier flips false mid-build
        var checks = 0
        val abortedBeforeNotify = AlarmFullScreenFallback.postCanonical(
            context = context,
            alarmId = alarm.id,
            scheduledAt = alarm.nextTriggerTime,
            fireId = waiting.fireId,
            hideLabel = false,
            label = alarm.label,
            canonicalEnvelope = AlarmFireDismissContract.CanonicalEnvelope.fromSession(waiting),
            preNotifyCanonicalVerifier = {
                checks++
                checks == 1 // passes before build, fails right before notify!
            }
        )
        assertFalse(abortedBeforeNotify)
        assertEquals(2, checks)
        assertEquals(0, shadowOf(nm).allNotifications.size)

        // 3. Stale ACTION_WAKE_CHECK_REFIRE sent to AlarmService does NOT attach fullScreenIntent to placeholder notification
        val staleServiceCtrl = Robolectric.buildService(AlarmService::class.java).apply { create() }
        val staleSvc = staleServiceCtrl.get()
        configureServiceHarness(staleSvc, { baseWallMs + 10_000L }, { baseElapsedMs + 10_000L })

        val latch = CompletableDeferred<Unit>()
        staleSvc.testStartAlarmCompletionLatch = latch
        val staleRefireIntent = AlarmFireDismissContract.wakeCheckRefireServiceIntent(
            context = context,
            alarmId = alarm.id,
            scheduledAt = alarm.nextTriggerTime,
            fireId = waiting.fireId,
            sessionId = waiting.sessionId,
            cycleVersion = waiting.sessionVersion, // waiting, NOT firing!
            generation = waiting.generation,
            revision = waiting.revision,
            occurrenceKey = waiting.occurrenceKey
        )
        staleServiceCtrl.withIntent(staleRefireIntent).startCommand(0, 1)
        val fgNotification: Notification? = shadowOf(staleSvc).lastForegroundNotification
        assertNull(
            "Placeholder notification for unverified ACTION_WAKE_CHECK_REFIRE MUST NOT carry fullScreenIntent",
            fgNotification?.fullScreenIntent
        )
        withTimeout(5_000L) {
            while (!latch.isCompleted) {
                ShadowLooper.idleMainLooper()
                delay(10L)
            }
        }
        ShadowLooper.idleMainLooper()
        assertFalse(staleSvc.testAudioStarted.get())
        assertNull(AlarmService.activeCanonicalEnvelope.value)
        staleServiceCtrl.destroy()

        // 4. Stale ACTION_WAKE_UP sent to AlarmService also suppresses FSI on placeholder notification
        val staleWakeUpCtrl = Robolectric.buildService(AlarmService::class.java).apply { create() }
        val staleWakeUpSvc = staleWakeUpCtrl.get()
        configureServiceHarness(staleWakeUpSvc, { baseWallMs + 12_000L }, { baseElapsedMs + 12_000L })
        val wakeLatch = CompletableDeferred<Unit>()
        staleWakeUpSvc.testOnWakeUpActionCompletionLatch = wakeLatch
        val staleWakeUpIntent = AlarmFireDismissContract.wakeUpServiceIntent(
            context = context,
            alarmId = alarm.id,
            scheduledAt = alarm.nextTriggerTime,
            fireId = waiting.fireId,
            canonicalEnvelope = AlarmFireDismissContract.CanonicalEnvelope.fromSession(waiting),
            actionRequestId = "stale-wake-up-req"
        )
        staleWakeUpCtrl.withIntent(staleWakeUpIntent).startCommand(0, 1)
        val wakeFgNotif: Notification? = shadowOf(staleWakeUpSvc).lastForegroundNotification
        assertNull(
            "Placeholder notification for stale ACTION_WAKE_UP MUST NOT carry fullScreenIntent",
            wakeFgNotif?.fullScreenIntent
        )
        withTimeout(5_000L) {
            while (!wakeLatch.isCompleted) {
                ShadowLooper.idleMainLooper()
                delay(10L)
            }
        }
        ShadowLooper.idleMainLooper()
        staleWakeUpCtrl.destroy()
    }
}
