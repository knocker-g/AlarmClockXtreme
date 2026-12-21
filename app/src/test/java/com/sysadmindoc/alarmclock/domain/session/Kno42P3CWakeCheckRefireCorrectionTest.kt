package com.sysadmindoc.alarmclock.domain.session

import android.Manifest
import android.app.AlarmManager
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.workDataOf
import com.sysadmindoc.alarmclock.AlarmClockApp
import com.sysadmindoc.alarmclock.data.local.AlarmDatabase
import com.sysadmindoc.alarmclock.data.local.DurableOperationIntentDao
import com.sysadmindoc.alarmclock.data.local.IssuedOccurrenceDao
import com.sysadmindoc.alarmclock.data.local.entity.AlarmIncidentEvent
import com.sysadmindoc.alarmclock.data.local.entity.AlarmSessionEntity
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
import com.sysadmindoc.alarmclock.directboot.outputauthority.SharedOutputAuthorityGate
import com.sysadmindoc.alarmclock.domain.AlarmScheduler
import com.sysadmindoc.alarmclock.domain.NextAlarmCalculator
import com.sysadmindoc.alarmclock.domain.ProductionSchedulingRouteAuthority
import com.sysadmindoc.alarmclock.receiver.AlarmReceiver
import com.sysadmindoc.alarmclock.receiver.SnoozeCountdownReceiver
import com.sysadmindoc.alarmclock.receiver.testAlarmRepository
import com.sysadmindoc.alarmclock.receiver.testCanonicalBridgeAuthorityOverride
import com.sysadmindoc.alarmclock.receiver.testIncidentRepository
import com.sysadmindoc.alarmclock.receiver.testWakeCheckRefireBridgeProvider
import com.sysadmindoc.alarmclock.receiver.testWakeCheckRefirePreferencesManager
import com.sysadmindoc.alarmclock.receiver.testWakeCheckRefireServiceStarter
import com.sysadmindoc.alarmclock.service.AlarmFireDismissContract
import com.sysadmindoc.alarmclock.service.AlarmFullScreenFallback
import com.sysadmindoc.alarmclock.service.AlarmRuntimeState
import com.sysadmindoc.alarmclock.service.AlarmService
import com.sysadmindoc.alarmclock.service.AlarmServiceCallbackPolicy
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
class Kno42P3CWakeCheckRefireCorrectionTest {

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
    private val baseWallMs = 1_890_000_000_000L
    private val baseElapsedMs = 1_500_000L
    private val baseBootCount = 41L

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        app = context.applicationContext as Application
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        Settings.Global.putLong(context.contentResolver, Settings.Global.BOOT_COUNT, baseBootCount)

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
        resetHooks()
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
        resetHooks()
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

    private fun resetHooks() {
        WakeConfirmOccurrenceStore.resetSeamsForTesting()
        AlarmScheduler.testWakeCheckRefireOsScheduleOverride = null
        testWakeCheckRefireServiceStarter = null
        testWakeCheckRefireBridgeProvider = null
        testWakeCheckRefirePreferencesManager = null
        testCanonicalBridgeAuthorityOverride = null
        testAlarmRepository = null
        testIncidentRepository = null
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
            ScheduleAuthorityMeta(id = 1, restoreEpoch = 9L, bootstrapState = "INITIALIZED")
        )
    }

    private suspend fun insertTestAlarm(
        id: Long,
        repeatDays: Set<DayOfWeek> = setOf(DayOfWeek.MONDAY),
        wakeConfirmEnabled: Boolean = true,
        wakeConfirmDelayMinutes: Int = 2,
        challengeType: String = "MATH_EASY",
        nextTriggerTime: Long = baseWallMs
    ): Alarm {
        ensureAuthorityMeta()
        val raw = Alarm(
            id = id,
            hour = 7,
            minute = 0,
            label = "P3C Refire Alarm",
            isEnabled = true,
            repeatDays = repeatDays,
            ringtoneUri = "silent",
            vibrationEnabled = false,
            wakeConfirmEnabled = wakeConfirmEnabled,
            wakeConfirmDelayMinutes = wakeConfirmDelayMinutes,
            snoozeDurationMinutes = 5,
            maxSnoozeCount = 3,
            challengeType = challengeType,
            kind = Alarm.KIND_NORMAL,
            nextTriggerTime = nextTriggerTime,
            generation = 2,
            revision = 3,
            scheduleKind = if (repeatDays.isNotEmpty()) Alarm.SCHEDULE_KIND_REPEATING else Alarm.SCHEDULE_KIND_ONE_TIME
        )
        val savedId = alarmRepository.save(raw)
        createdAlarmIds.add(savedId)
        return alarmRepository.getById(savedId)!!
    }

    private fun createMockPreferences(
        settings: AppSettings = AppSettings(
            autoSilenceMinutes = 10,
            defaultSnoozeDuration = 5,
            showAlarmClockIcon = true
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

    private fun buildRealScheduler(prefs: PreferencesManager = createMockPreferences()): AlarmScheduler =
        AlarmScheduler(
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
            processSessionToken = "kno42-p3c-test"
        ).apply { isEnabled = false }
        service.webhookService = mockk(relaxed = true)
        service.wearNextAlarmBridge = mockk(relaxed = true)
        service.dismissActionExecutor = mockk(relaxed = true)
        service.weatherRepository = mockk(relaxed = true)
        service.calendarRepository = mockk(relaxed = true)
        service.testCanonicalBridgeProvider = {
            (resolutionOverride as? CanonicalBridgeResolution.Active)?.bridge
        }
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
        prefs: PreferencesManager = createMockPreferences(),
        runAttemptCount: Int = 0,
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
            .setRunAttemptCount(runAttemptCount)
            .setWorkerFactory(object : androidx.work.WorkerFactory() {
                override fun createWorker(
                    appContext: Context,
                    workerClassName: String,
                    workerParameters: androidx.work.WorkerParameters
                ): ListenableWorker = WakeConfirmWorker(
                    context = appContext,
                    workerParams = workerParameters,
                    alarmRepository = alarmRepository,
                    preferencesManager = prefs,
                    alarmIncidentRepository = incidentRepository
                )
            })
            .build()
        worker.testCanonicalBridgeProvider = { activeBridge }
        worker.testCanonicalBridgeResolutionOverride = CanonicalBridgeResolution.Active(activeBridge)
        worker.testClockAndBootProvider = { Triple(wallClock(), elapsedClock(), baseBootCount) }
        worker.testStartForegroundServiceOverride = { intent -> startedServiceIntents.add(intent) }
        return worker
    }

    private suspend fun driveAlarmIntoWakeCheckActive(
        alarmId: Long,
        nowWallRef: LongArray,
        nowElapsedRef: LongArray,
        withSnoozeAndChallenge: Boolean = false
    ): AlarmSessionEntity {
        val alarm = insertTestAlarm(id = alarmId, nextTriggerTime = nowWallRef[0])
        val schedAt = alarm.nextTriggerTime
        val fireId = AlarmFireDismissContract.fireId(alarm.id, schedAt)
        val controller = Robolectric.buildService(AlarmService::class.java).apply { create() }
        configureServiceHarness(controller.get(), { nowWallRef[0] }, { nowElapsedRef[0] })

        runServiceStartAndAwait(
            controller,
            AlarmFireDismissContract.startServiceIntent(context, alarm.id, schedAt, fireId)
        ) { svc, d -> svc.testStartAlarmCompletionLatch = d }

        if (withSnoozeAndChallenge) {
            val env0 = AlarmService.activeCanonicalEnvelope.value!!
            nowWallRef[0] += 15_000L
            nowElapsedRef[0] += 15_000L
            runServiceStartAndAwait(
                controller,
                AlarmFireDismissContract.challengeUnlockServiceIntent(context, alarm.id, schedAt, fireId, canonicalEnvelope = env0)
            ) { svc, d -> svc.testOnChallengeActionCompletionLatch = d }

            val unlockedEnv = AlarmService.activeCanonicalEnvelope.value!!
            runServiceStartAndAwait(
                controller,
                AlarmFireDismissContract.snoozeServiceIntent(context, alarm.id, schedAt, fireId, canonicalEnvelope = unlockedEnv)
            ) { svc, d -> svc.testOnSnoozeActionCompletionLatch = d }

            val snoozed = sessionRepository.getSessionById(env0.sessionId)!!
            nowWallRef[0] = snoozed.refireEpochMs
            nowElapsedRef[0] += 5 * 60_000L
            val snoozeIssueToken = issuedOccurrenceDao
                .getOccurrencesByAlarmAndScheduledAt(alarm.id, snoozed.refireEpochMs)
                .firstOrNull { it.status == IssuedOccurrence.STATUS_ISSUED }
                ?.issueToken
            assertNotNull("Expected ISSUED snooze token for refire", snoozeIssueToken)
            runServiceStartAndAwait(
                controller,
                AlarmFireDismissContract.startServiceIntent(context, alarm.id, snoozed.refireEpochMs, fireId).apply {
                    putExtra(AlarmScheduler.EXTRA_ISSUE_TOKEN, snoozeIssueToken)
                }
            ) { svc, d -> svc.testStartAlarmCompletionLatch = d }
        }

        val activeEnv = AlarmService.activeCanonicalEnvelope.value!!
        nowWallRef[0] += 20_000L
        nowElapsedRef[0] += 20_000L
        runServiceStartAndAwait(
            controller,
            AlarmFireDismissContract.dismissServiceIntent(context, alarm.id, schedAt, fireId, canonicalEnvelope = activeEnv)
        ) { svc, d -> svc.testOnDismissActionCompletionLatch = d }
        controller.destroy()

        val waiting = sessionRepository.getSessionById(activeEnv.sessionId)!!
        nowWallRef[0] = waiting.refireEpochMs
        nowElapsedRef[0] += 2 * 60_000L
        assertEquals(
            ListenableWorker.Result.success(),
            buildWakeConfirmWorker(waiting.sessionId, WakeConfirmWorker.PHASE_ACTIVATE, waiting.sessionVersion, { nowWallRef[0] }, { nowElapsedRef[0] }).doWork()
        )
        return sessionRepository.getSessionById(waiting.sessionId)!!
    }

    @Test
    fun `timeout registers exact alarmClock and exactIdle alarms and receiver dispatches to service`(): Unit = runBlocking {
        val nowWall = longArrayOf(baseWallMs)
        val nowElapsed = longArrayOf(baseElapsedMs)
        val activeWc = driveAlarmIntoWakeCheckActive(4250L, nowWall, nowElapsed, withSnoozeAndChallenge = true)
        assertEquals(1, activeWc.snoozeCount)
        assertTrue(activeWc.challengeUnlocked)

        // 1. showAlarmClockIcon = true -> setAlarmClock
        nowWall[0] = activeWc.wakeCheckDeadlineEpochMs
        nowElapsed[0] += 60_000L
        val directStarts = mutableListOf<Intent>()
        val timeoutWorker = buildWakeConfirmWorker(
            sessionId = activeWc.sessionId,
            phase = WakeConfirmWorker.PHASE_TIMEOUT,
            version = activeWc.sessionVersion,
            wallClock = { nowWall[0] },
            elapsedClock = { nowElapsed[0] },
            prefs = createMockPreferences(AppSettings(showAlarmClockIcon = true)),
            startedServiceIntents = directStarts
        )
        assertEquals(ListenableWorker.Result.success(), timeoutWorker.doWork())
        assertTrue("Worker must not start foreground service directly", directStarts.isEmpty())

        val am = context.getSystemService(AlarmManager::class.java)
        val shadowAm = shadowOf(am)
        val scheduledClock = shadowAm.scheduledAlarms.filter {
            shadowOf(it.operation).savedIntent.action == AlarmService.ACTION_WAKE_CHECK_REFIRE
        }.single()
        assertNotNull("setAlarmClock mode must attach showIntent", scheduledClock.showIntent)
        val scheduledIntent = shadowOf(scheduledClock.operation).savedIntent
        assertEquals(AlarmService.ACTION_WAKE_CHECK_REFIRE, scheduledIntent.action)
        assertEquals(activeWc.sessionId, scheduledIntent.getStringExtra(AlarmFireDismissContract.EXTRA_CANONICAL_SESSION_ID))
        assertEquals(activeWc.sessionVersion + 1L, scheduledIntent.getLongExtra(AlarmFireDismissContract.EXTRA_CANONICAL_VERSION, -1L))
        assertEquals(activeWc.generation, scheduledIntent.getIntExtra(AlarmFireDismissContract.EXTRA_CANONICAL_GENERATION, -1))
        assertEquals(activeWc.revision, scheduledIntent.getIntExtra(AlarmFireDismissContract.EXTRA_CANONICAL_REVISION, -1))
        assertEquals(activeWc.occurrenceKey, scheduledIntent.getStringExtra(AlarmFireDismissContract.EXTRA_CANONICAL_OCCURRENCE_KEY))

        val scheduleIncidents = db.alarmIncidentEventDao().getRecent(100).filter { it.alarmId == activeWc.alarmId }
        assertTrue(scheduleIncidents.any { it.reasonCode == "WAKE_CHECK_REFIRE_SET_ALARM_CLOCK" && it.status == AlarmIncidentEvent.STATUS_SUCCEEDED })

        // Dispatch via AlarmReceiver -> AlarmService
        val forwarded = mutableListOf<Intent>()
        testCanonicalBridgeAuthorityOverride = activeAuthority
        testWakeCheckRefireServiceStarter = { forwarded.add(it) }
        AlarmReceiver().onReceive(context, scheduledIntent)
        assertEquals(1, forwarded.size)

        val refireCtrl = Robolectric.buildService(AlarmService::class.java).apply { create() }
        configureServiceHarness(refireCtrl.get(), { nowWall[0] }, { nowElapsed[0] })
        runServiceStartAndAwait(refireCtrl, forwarded.single()) { svc, d -> svc.testStartAlarmCompletionLatch = d }

        val resumed = sessionRepository.getSessionById(activeWc.sessionId)!!
        assertEquals(AlarmSessionState.FIRING.name, resumed.sessionState)
        assertEquals(1, resumed.snoozeCount)
        assertTrue(resumed.challengeUnlocked)
        assertEquals(0L, resumed.fgAccumulatedElapsedMs)
        assertEquals(resumed.sessionId, AlarmService.activeCanonicalEnvelope.value?.sessionId)
        refireCtrl.destroy()

        // 2. showAlarmClockIcon = false -> setExactAndAllowWhileIdle on a fresh alarm
        clearScheduledAlarms()
        val nowWall2 = longArrayOf(baseWallMs + 10_000_000L)
        val nowElapsed2 = longArrayOf(baseElapsedMs + 10_000_000L)
        val activeWc2 = driveAlarmIntoWakeCheckActive(4251L, nowWall2, nowElapsed2)
        nowWall2[0] = activeWc2.wakeCheckDeadlineEpochMs
        nowElapsed2[0] += 60_000L
        assertEquals(
            ListenableWorker.Result.success(),
            buildWakeConfirmWorker(
                sessionId = activeWc2.sessionId,
                phase = WakeConfirmWorker.PHASE_TIMEOUT,
                version = activeWc2.sessionVersion,
                wallClock = { nowWall2[0] },
                elapsedClock = { nowElapsed2[0] },
                prefs = createMockPreferences(AppSettings(showAlarmClockIcon = false))
            ).doWork()
        )
        val scheduledIdle = shadowAm.scheduledAlarms.filter {
            shadowOf(it.operation).savedIntent.action == AlarmService.ACTION_WAKE_CHECK_REFIRE
        }.single()
        assertNull("setExactAndAllowWhileIdle mode must not use AlarmClock showIntent", scheduledIdle.showIntent)
        val idleIncidents = db.alarmIncidentEventDao().getRecent(100).filter { it.alarmId == activeWc2.alarmId }
        assertTrue(idleIncidents.any { it.reasonCode == "WAKE_CHECK_REFIRE_SET_EXACT_ALLOW_WHILE_IDLE" && it.status == AlarmIncidentEvent.STATUS_SUCCEEDED })
    }

    @Test
    fun `missing exact alarm permission fails closed and terminates session cleanly`(): Unit = runBlocking {
        val nowWall = longArrayOf(baseWallMs)
        val nowElapsed = longArrayOf(baseElapsedMs)
        val activeWc = driveAlarmIntoWakeCheckActive(4252L, nowWall, nowElapsed)

        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        nowWall[0] = activeWc.wakeCheckDeadlineEpochMs
        nowElapsed[0] += 60_000L

        val result = buildWakeConfirmWorker(
            sessionId = activeWc.sessionId,
            phase = WakeConfirmWorker.PHASE_TIMEOUT,
            version = activeWc.sessionVersion,
            wallClock = { nowWall[0] },
            elapsedClock = { nowElapsed[0] }
        ).doWork()

        assertEquals(ListenableWorker.Result.failure(), result)
        val terminated = sessionRepository.getSessionById(activeWc.sessionId)!!
        assertEquals(AlarmSessionState.COMPLETED.name, terminated.sessionState)
        assertEquals("WAKE_CHECK_REFIRE_EXACT_ALARM_PERMISSION_DENIED", terminated.terminalReason)
        assertEquals(0, shadowOf(context.getSystemService(AlarmManager::class.java)).scheduledAlarms.size)
        assertEquals(0, shadowOf(context.getSystemService(NotificationManager::class.java)).allNotifications.size)
        val incidents = db.alarmIncidentEventDao().getRecent(100).filter { it.alarmId == activeWc.alarmId }
        assertTrue(
            incidents.any {
                it.reasonCode == "WAKE_CHECK_REFIRE_EXACT_ALARM_PERMISSION_DENIED" &&
                    it.status == AlarmIncidentEvent.STATUS_FAILED
            }
        )
    }

    @Test
    fun `exact alarm SecurityException terminates session fail closed and reelects remaining alarm`(): Unit = runBlocking {
        val nowWall = longArrayOf(baseWallMs)
        val nowElapsed = longArrayOf(baseElapsedMs)
        // Alarm A goes into WAKE_CHECK_ACTIVE first, then Alarm B goes into WAKE_CHECK_ACTIVE (LIFO owner = B)
        val activeA = driveAlarmIntoWakeCheckActive(4253L, nowWall, nowElapsed)
        nowWall[0] += 5_000L
        nowElapsed[0] += 5_000L
        val activeB = driveAlarmIntoWakeCheckActive(4254L, nowWall, nowElapsed)

        AlarmScheduler.testWakeCheckRefireOsScheduleOverride = { _, _, _ ->
            throw SecurityException("Exact alarm revoked during schedule")
        }
        nowWall[0] = activeB.wakeCheckDeadlineEpochMs
        nowElapsed[0] += 60_000L
        val result = buildWakeConfirmWorker(
            sessionId = activeB.sessionId,
            phase = WakeConfirmWorker.PHASE_TIMEOUT,
            version = activeB.sessionVersion,
            wallClock = { nowWall[0] },
            elapsedClock = { nowElapsed[0] }
        ).doWork()

        assertEquals(ListenableWorker.Result.failure(), result)
        val terminatedB = sessionRepository.getSessionById(activeB.sessionId)!!
        assertEquals(AlarmSessionState.COMPLETED.name, terminatedB.sessionState)
        assertEquals("WAKE_CHECK_REFIRE_OS_SECURITY_EXCEPTION", terminatedB.terminalReason)

        val reElected = activeBridge.electForegroundOwner(nowWall[0], nowElapsed[0], baseBootCount)
        assertTrue(reElected is LifoForegroundElectionResult.ForegroundOwner)
        assertEquals(activeA.sessionId, (reElected as LifoForegroundElectionResult.ForegroundOwner).session.sessionId)
    }

    @Test
    fun `transient schedule failure retries idempotently and terminates after max retries`(): Unit = runBlocking {
        val nowWall = longArrayOf(baseWallMs)
        val nowElapsed = longArrayOf(baseElapsedMs)
        val activeWc = driveAlarmIntoWakeCheckActive(4255L, nowWall, nowElapsed)

        // Attempt 0: transient IllegalStateException -> Result.retry(), FIRING committed once at version + 1
        AlarmScheduler.testWakeCheckRefireOsScheduleOverride = { _, _, _ ->
            throw IllegalStateException("Transient AlarmManager binder failure")
        }
        nowWall[0] = activeWc.wakeCheckDeadlineEpochMs
        nowElapsed[0] += 60_000L
        val firstAttempt = buildWakeConfirmWorker(
            sessionId = activeWc.sessionId,
            phase = WakeConfirmWorker.PHASE_TIMEOUT,
            version = activeWc.sessionVersion,
            wallClock = { nowWall[0] },
            elapsedClock = { nowElapsed[0] },
            runAttemptCount = 0
        ).doWork()
        assertEquals(ListenableWorker.Result.retry(), firstAttempt)

        val firingAfterAttempt0 = sessionRepository.getSessionById(activeWc.sessionId)!!
        assertEquals(AlarmSessionState.FIRING.name, firingAfterAttempt0.sessionState)
        assertEquals(activeWc.sessionVersion + 1L, firingAfterAttempt0.sessionVersion)

        // Attempt 1 succeeds -> isPostTimeoutRecovery recovers exact alarm WITHOUT re-incrementing version
        AlarmScheduler.testWakeCheckRefireOsScheduleOverride = null
        val secondAttempt = buildWakeConfirmWorker(
            sessionId = activeWc.sessionId,
            phase = WakeConfirmWorker.PHASE_TIMEOUT,
            version = activeWc.sessionVersion,
            wallClock = { nowWall[0] + 1_000L },
            elapsedClock = { nowElapsed[0] + 1_000L },
            runAttemptCount = 1
        ).doWork()
        assertEquals(ListenableWorker.Result.success(), secondAttempt)
        val recovered = sessionRepository.getSessionById(activeWc.sessionId)!!
        assertEquals(firingAfterAttempt0.sessionVersion, recovered.sessionVersion)
        assertEquals(1, shadowOf(context.getSystemService(AlarmManager::class.java)).scheduledAlarms.size)

        // Separate session exhausting retries (runAttemptCount == MAX_REFIRE_SCHEDULE_RETRIES) -> Result.failure() + COMPLETED
        clearScheduledAlarms()
        val nowWall2 = longArrayOf(baseWallMs + 20_000_000L)
        val nowElapsed2 = longArrayOf(baseElapsedMs + 20_000_000L)
        val exhaustWc = driveAlarmIntoWakeCheckActive(4256L, nowWall2, nowElapsed2)
        AlarmScheduler.testWakeCheckRefireOsScheduleOverride = { _, _, _ ->
            throw IllegalStateException("Persistent binder failure")
        }
        nowWall2[0] = exhaustWc.wakeCheckDeadlineEpochMs
        nowElapsed2[0] += 60_000L
        val exhausted = buildWakeConfirmWorker(
            sessionId = exhaustWc.sessionId,
            phase = WakeConfirmWorker.PHASE_TIMEOUT,
            version = exhaustWc.sessionVersion,
            wallClock = { nowWall2[0] },
            elapsedClock = { nowElapsed2[0] },
            runAttemptCount = WakeConfirmWorker.MAX_REFIRE_SCHEDULE_RETRIES
        ).doWork()
        assertEquals(ListenableWorker.Result.failure(), exhausted)
        val terminated = sessionRepository.getSessionById(exhaustWc.sessionId)!!
        assertEquals(AlarmSessionState.COMPLETED.name, terminated.sessionState)
        assertEquals("WAKE_CHECK_REFIRE_OS_SCHEDULE_RETRY_EXHAUSTED", terminated.terminalReason)
    }

    @Test
    fun `invalid stale and inactive bridge refire intents rejected before foreground notification`(): Unit = runBlocking {
        val nowWall = longArrayOf(baseWallMs)
        val nowElapsed = longArrayOf(baseElapsedMs)
        val activeWc = driveAlarmIntoWakeCheckActive(4257L, nowWall, nowElapsed)

        // 1. Missing generation/revision/occurrenceKey -> rejected BEFORE startForegroundWithPlaceholder
        val invalidSvcCtrl = Robolectric.buildService(AlarmService::class.java).apply { create() }
        configureServiceHarness(invalidSvcCtrl.get(), { nowWall[0] }, { nowElapsed[0] })
        runServiceStartAndAwait(
            invalidSvcCtrl,
            AlarmFireDismissContract.wakeCheckRefireServiceIntent(
                context = context,
                alarmId = activeWc.alarmId,
                scheduledAt = activeWc.canonicalBaseTriggerMs,
                fireId = activeWc.fireId,
                sessionId = activeWc.sessionId,
                cycleVersion = activeWc.sessionVersion + 1L
            )
        ) { svc, d -> svc.testStartAlarmCompletionLatch = d }
        assertNull(
            "Invalid ACTION_WAKE_CHECK_REFIRE must not promote placeholder foreground notification",
            shadowOf(invalidSvcCtrl.get()).lastForegroundNotification
        )
        assertFalse(invalidSvcCtrl.get().testAudioStarted.get())
        withTimeout(5_000L) {
            while (db.alarmIncidentEventDao().getRecent(100).none {
                    it.alarmId == activeWc.alarmId && it.reasonCode == "INVALID_WAKE_CHECK_REFIRE_REJECTED"
                }
            ) {
                delay(20L)
            }
        }
        val rejectedIncidents = db.alarmIncidentEventDao().getRecent(100).filter { it.alarmId == activeWc.alarmId }
        assertTrue(rejectedIncidents.any { it.reasonCode == "INVALID_WAKE_CHECK_REFIRE_REJECTED" })
        invalidSvcCtrl.destroy()

        // 2. Receiver rejects missing envelope extras & rejects inactive bridge
        val receiverForwarded = mutableListOf<Intent>()
        testWakeCheckRefireServiceStarter = { receiverForwarded.add(it) }
        testCanonicalBridgeAuthorityOverride = activeAuthority
        AlarmReceiver().onReceive(
            context,
            AlarmFireDismissContract.wakeCheckRefireBroadcastIntent(
                context = context,
                alarmId = activeWc.alarmId,
                scheduledAt = activeWc.canonicalBaseTriggerMs,
                fireId = activeWc.fireId,
                sessionId = activeWc.sessionId,
                cycleVersion = activeWc.sessionVersion + 1L,
                generation = -1,
                revision = activeWc.revision,
                occurrenceKey = activeWc.occurrenceKey
            )
        )
        assertTrue(receiverForwarded.isEmpty())

        testCanonicalBridgeAuthorityOverride = SessionRuntimeBridgeAuthority()
        AlarmReceiver().onReceive(
            context,
            AlarmFireDismissContract.wakeCheckRefireBroadcastIntent(
                context = context,
                alarmId = activeWc.alarmId,
                scheduledAt = activeWc.canonicalBaseTriggerMs,
                fireId = activeWc.fireId,
                sessionId = activeWc.sessionId,
                cycleVersion = activeWc.sessionVersion + 1L,
                generation = activeWc.generation,
                revision = activeWc.revision,
                occurrenceKey = activeWc.occurrenceKey
            )
        )
        assertTrue(receiverForwarded.isEmpty())
        withTimeout(5_000L) {
            while (db.alarmIncidentEventDao().getRecent(100).none {
                    it.alarmId == activeWc.alarmId && it.reasonCode == "WAKE_CHECK_REFIRE_BRIDGE_INACTIVE"
                }
            ) {
                delay(20L)
            }
        }
        val inactiveIncidents = db.alarmIncidentEventDao().getRecent(100).filter { it.alarmId == activeWc.alarmId }
        assertTrue(inactiveIncidents.any { it.reasonCode == "WAKE_CHECK_REFIRE_BRIDGE_INACTIVE" })

        // 3. After WAKE_UP completes session, AlarmService rejects the old refire service intent
        testCanonicalBridgeAuthorityOverride = activeAuthority
        nowWall[0] = activeWc.wakeCheckDeadlineEpochMs
        nowElapsed[0] += 60_000L
        assertEquals(
            ListenableWorker.Result.success(),
            buildWakeConfirmWorker(activeWc.sessionId, WakeConfirmWorker.PHASE_TIMEOUT, activeWc.sessionVersion, { nowWall[0] }, { nowElapsed[0] }).doWork()
        )
        val savedBroadcast = shadowOf(shadowOf(context.getSystemService(AlarmManager::class.java)).scheduledAlarms.single().operation).savedIntent
        AlarmReceiver().onReceive(context, savedBroadcast)
        val oldRefireSvcIntent = receiverForwarded.single()

        // Complete the session (e.g. 5h absolute timeout) before the old refire intent reaches AlarmService
        val firingSession = sessionRepository.getSessionById(activeWc.sessionId)!!
        val absOutcome = activeBridge.onAbsoluteTimeout(
            BridgeTerminalRequest(
                sessionId = firingSession.sessionId,
                expectedVersion = firingSession.sessionVersion,
                expectedState = firingSession.sessionState,
                expectedAdmissionKey = firingSession.admissionKey,
                expectedGeneration = firingSession.generation,
                expectedRevision = firingSession.revision,
                nowWallClockMs = nowWall[0] + 18_000_000L,
                elapsedRealtimeMs = nowElapsed[0] + 18_000_000L,
                bootCount = baseBootCount
            ),
            reason = "ABSOLUTE_TIMEOUT"
        )
        assertTrue(absOutcome is SessionBridgeOutcome.CanonicalResult)
        assertEquals(AlarmSessionState.COMPLETED.name, sessionRepository.getSessionById(activeWc.sessionId)!!.sessionState)

        val staleSvcCtrl = Robolectric.buildService(AlarmService::class.java).apply { create() }
        configureServiceHarness(staleSvcCtrl.get(), { nowWall[0] }, { nowElapsed[0] })
        runServiceStartAndAwait(staleSvcCtrl, oldRefireSvcIntent) { svc, d -> svc.testStartAlarmCompletionLatch = d }
        assertFalse(staleSvcCtrl.get().testAudioStarted.get())
        assertNull(AlarmService.activeCanonicalEnvelope.value)
        staleSvcCtrl.destroy()
    }

    @Test
    fun `cancelCanonicalWork cancels scheduled wake check refire exact alarm pending intent`(): Unit = runBlocking {
        val nowWall = longArrayOf(baseWallMs)
        val nowElapsed = longArrayOf(baseElapsedMs)
        val activeWc = driveAlarmIntoWakeCheckActive(4258L, nowWall, nowElapsed)

        nowWall[0] = activeWc.wakeCheckDeadlineEpochMs
        nowElapsed[0] += 60_000L
        assertEquals(
            ListenableWorker.Result.success(),
            buildWakeConfirmWorker(activeWc.sessionId, WakeConfirmWorker.PHASE_TIMEOUT, activeWc.sessionVersion, { nowWall[0] }, { nowElapsed[0] }).doWork()
        )
        val refired = sessionRepository.getSessionById(activeWc.sessionId)!!
        val am = context.getSystemService(AlarmManager::class.java)
        assertEquals(1, shadowOf(am).scheduledAlarms.size)
        assertNotNull(
            AlarmFireDismissContract.lookupWakeCheckRefireBroadcastPendingIntent(
                context = context,
                alarmId = refired.alarmId,
                scheduledAt = refired.canonicalBaseTriggerMs,
                fireId = refired.fireId,
                sessionId = refired.sessionId,
                cycleVersion = refired.sessionVersion,
                generation = refired.generation,
                revision = refired.revision,
                occurrenceKey = refired.occurrenceKey
            )
        )

        WakeConfirmWorker.cancelCanonicalWork(context, refired.sessionId, refired.sessionVersion, session = refired)

        assertEquals(0, shadowOf(am).scheduledAlarms.size)
        assertNull(
            AlarmFireDismissContract.lookupWakeCheckRefireBroadcastPendingIntent(
                context = context,
                alarmId = refired.alarmId,
                scheduledAt = refired.canonicalBaseTriggerMs,
                fireId = refired.fireId,
                sessionId = refired.sessionId,
                cycleVersion = refired.sessionVersion,
                generation = refired.generation,
                revision = refired.revision,
                occurrenceKey = refired.occurrenceKey
            )
        )
    }

    @Test
    fun `alarm receiver FGS start failure records failed incident and posts silent fallback only for FG owner`(): Unit = runBlocking {
        val realWallNow = System.currentTimeMillis()
        val realElapsedNow = android.os.SystemClock.elapsedRealtime().coerceAtLeast(100_000L)
        val nowWall = longArrayOf(realWallNow)
        val nowElapsed = longArrayOf(realElapsedNow)
        val activeWc = driveAlarmIntoWakeCheckActive(4259L, nowWall, nowElapsed)

        nowWall[0] = activeWc.wakeCheckDeadlineEpochMs
        nowElapsed[0] += 60_000L
        assertEquals(
            ListenableWorker.Result.success(),
            buildWakeConfirmWorker(activeWc.sessionId, WakeConfirmWorker.PHASE_TIMEOUT, activeWc.sessionVersion, { nowWall[0] }, { nowElapsed[0] }).doWork()
        )
        val refired = sessionRepository.getSessionById(activeWc.sessionId)!!
        val broadcastIntent = shadowOf(
            shadowOf(context.getSystemService(AlarmManager::class.java)).scheduledAlarms.single().operation
        ).savedIntent

        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis((nowWall[0] - System.currentTimeMillis()).coerceAtLeast(0L)))
        testCanonicalBridgeAuthorityOverride = activeAuthority
        testWakeCheckRefireBridgeProvider = { activeBridge }
        testAlarmRepository = alarmRepository
        testIncidentRepository = incidentRepository
        testWakeCheckRefirePreferencesManager = createMockPreferences()
        testWakeCheckRefireServiceStarter = { throw SecurityException("ForegroundServiceStartNotAllowedException simulated") }

        AlarmReceiver().onReceive(context, broadcastIntent)

        // Wait for AlarmReceiver goAsync IO coroutine to record incidents and post fallback
        val nm = context.getSystemService(NotificationManager::class.java)
        withTimeout(5_000L) {
            while (db.alarmIncidentEventDao().getRecent(100).none {
                    it.alarmId == refired.alarmId && it.reasonCode.startsWith("WAKE_CHECK_REFIRE_FGS_START_FAILED_")
                } || shadowOf(nm).allNotifications.isEmpty()
            ) {
                delay(20L)
            }
        }

        val incidents = db.alarmIncidentEventDao().getRecent(100).filter { it.alarmId == refired.alarmId }
        assertTrue(incidents.any { it.reasonCode == "WAKE_CHECK_REFIRE_FGS_START_FAILED_SECURITYEXCEPTION" && it.status == AlarmIncidentEvent.STATUS_FAILED })
        assertFalse(incidents.any { it.reasonCode == "WAKE_CHECK_REFIRE_START_REQUESTED" })

        val fallbackNotification = shadowOf(nm).allNotifications.single()
        assertNotNull(fallbackNotification.fullScreenIntent)

        // Now revoke POST_NOTIFICATIONS so fallback returns false -> session terminates fail-closed
        nm.cancelAll()
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        AlarmReceiver().onReceive(context, broadcastIntent)
        withTimeout(5_000L) {
            while (sessionRepository.getSessionById(refired.sessionId)?.sessionState != AlarmSessionState.COMPLETED.name) {
                delay(20L)
            }
        }
        val terminated = sessionRepository.getSessionById(refired.sessionId)!!
        assertEquals(AlarmSessionState.COMPLETED.name, terminated.sessionState)
        assertEquals("WAKE_CHECK_REFIRE_FGS_AND_FALLBACK_FAILED", terminated.terminalReason)
    }

    @Test
    fun `boot reschedule worker schedules exact refire alarm when transitioning expired WAKE_CHECK_ACTIVE to FIRING`(): Unit = runBlocking {
        val nowWall = longArrayOf(baseWallMs)
        val nowElapsed = longArrayOf(baseElapsedMs)
        val activeWc = driveAlarmIntoWakeCheckActive(4260L, nowWall, nowElapsed)

        nowWall[0] = activeWc.wakeCheckDeadlineEpochMs + 5_000L
        nowElapsed[0] += 65_000L
        clearScheduledAlarms()

        val prefs = createMockPreferences()
        val worker = TestListenableWorkerBuilder<com.sysadmindoc.alarmclock.worker.BootRescheduleWorker>(context)
            .setWorkerFactory(object : androidx.work.WorkerFactory() {
                override fun createWorker(
                    appContext: Context,
                    workerClassName: String,
                    workerParameters: androidx.work.WorkerParameters
                ): ListenableWorker = com.sysadmindoc.alarmclock.worker.BootRescheduleWorker(
                    context = appContext,
                    workerParams = workerParameters,
                    alarmScheduler = buildRealScheduler(prefs),
                    alarmRepository = alarmRepository,
                    sessionRuntimeBridgeAuthority = activeAuthority,
                    alarmSessionRepository = sessionRepository,
                    alarmSessionTransitionEngine = AlarmSessionTransitionEngine(sessionRepository),
                    alarmSessionRuntimeBridge = activeBridge,
                    scheduleAuthorityOwnerProvider = javax.inject.Provider {
                        com.sysadmindoc.alarmclock.domain.ScheduleAuthorityOwner(
                            authorityDao = db.scheduleAuthorityDao(),
                            mainSlotApplier = com.sysadmindoc.alarmclock.domain.MainSlotApplier { true },
                            exactPermissionChecker = { true }
                        )
                    },
                    preferencesManager = prefs
                )
            })
            .build()
        worker.allowPartialCanonicalTestHarness = true
        worker.testCanonicalBridgeAuthorityOverride = activeAuthority
        worker.canonicalWallClockProvider = { nowWall[0] }
        worker.canonicalElapsedRealtimeProvider = { nowElapsed[0] }
        worker.canonicalBootCountProvider = { baseBootCount }

        val result = worker.doWork()
        assertEquals(ListenableWorker.Result.success(), result)

        val refired = sessionRepository.getSessionById(activeWc.sessionId)!!
        assertEquals(AlarmSessionState.FIRING.name, refired.sessionState)
        assertEquals(activeWc.sessionVersion + 1L, refired.sessionVersion)

        val am = context.getSystemService(AlarmManager::class.java)
        val refireAlarms = shadowOf(am).scheduledAlarms.filter {
            shadowOf(it.operation).savedIntent.action == AlarmService.ACTION_WAKE_CHECK_REFIRE
        }
        assertEquals("BootRescheduleWorker must schedule WAKE_CHECK_REFIRE exact alarm", 1, refireAlarms.size)
        val savedIntent = shadowOf(refireAlarms.single().operation).savedIntent
        assertEquals(refired.sessionId, savedIntent.getStringExtra(AlarmFireDismissContract.EXTRA_CANONICAL_SESSION_ID))
        assertEquals(refired.sessionVersion, savedIntent.getLongExtra(AlarmFireDismissContract.EXTRA_CANONICAL_VERSION, -1L))

        val incidents = db.alarmIncidentEventDao().getRecent(100).filter { it.alarmId == refired.alarmId }
        assertTrue(incidents.any { it.reasonCode == "WAKE_CHECK_REFIRE_SET_ALARM_CLOCK" && it.status == AlarmIncidentEvent.STATUS_SUCCEEDED })
    }

    @Test
    fun `wake confirm timeout still schedules exact refire alarm when concurrent CAS already committed FIRING`(): Unit = runBlocking {
        val nowWall = longArrayOf(baseWallMs)
        val nowElapsed = longArrayOf(baseElapsedMs)
        val activeWc = driveAlarmIntoWakeCheckActive(4261L, nowWall, nowElapsed)

        nowWall[0] = activeWc.wakeCheckDeadlineEpochMs + 5_000L
        nowElapsed[0] += 65_000L
        clearScheduledAlarms()

        val casReconciler = AuthoritativeSessionCasReconciler(
            context = context,
            authority = activeAuthority,
            transitionEngine = AlarmSessionTransitionEngine(sessionRepository),
            repository = sessionRepository,
            database = db,
            scheduleAuthorityOwnerProvider = javax.inject.Provider {
                com.sysadmindoc.alarmclock.domain.ScheduleAuthorityOwner(
                    authorityDao = db.scheduleAuthorityDao(),
                    mainSlotApplier = com.sysadmindoc.alarmclock.domain.MainSlotApplier { true },
                    exactPermissionChecker = { true }
                )
            },
            schedulerProvider = { buildRealScheduler() }
        )
        val raceBridge = io.mockk.spyk(activeBridge)
        coEvery { raceBridge.onWakeCheckTimeout(any()) } coAnswers {
            // Simulate BootRescheduleWorker winning the CAS race right before WakeConfirmWorker commits timeout
            val casOutcome = casReconciler.reconcileSessionCas(
                sessionId = activeWc.sessionId,
                nowWallClockMs = nowWall[0],
                nowElapsedRealtimeMs = nowElapsed[0],
                currentBootCount = baseBootCount
            )
            assertTrue(casOutcome is ReconcileCasResult.CasSuccess)
            callOriginal()
        }

        val prefs = createMockPreferences()
        val worker = TestListenableWorkerBuilder<WakeConfirmWorker>(context)
            .setInputData(
                workDataOf(
                    WakeConfirmWorker.KEY_CANONICAL_SESSION_ID to activeWc.sessionId,
                    WakeConfirmWorker.KEY_CANONICAL_PHASE to WakeConfirmWorker.PHASE_TIMEOUT,
                    WakeConfirmWorker.KEY_CANONICAL_VERSION to activeWc.sessionVersion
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
                    preferencesManager = prefs,
                    alarmIncidentRepository = incidentRepository
                )
            })
            .build()
        worker.testCanonicalBridgeProvider = { raceBridge }
        worker.testCanonicalBridgeResolutionOverride = CanonicalBridgeResolution.Active(raceBridge)
        worker.testClockAndBootProvider = { Triple(nowWall[0], nowElapsed[0], baseBootCount) }

        val result = worker.doWork()
        assertEquals(ListenableWorker.Result.success(), result)

        val refired = sessionRepository.getSessionById(activeWc.sessionId)!!
        assertEquals(AlarmSessionState.FIRING.name, refired.sessionState)
        assertEquals(activeWc.sessionVersion + 1L, refired.sessionVersion)

        val am = context.getSystemService(AlarmManager::class.java)
        val refireAlarms = shadowOf(am).scheduledAlarms.filter {
            shadowOf(it.operation).savedIntent.action == AlarmService.ACTION_WAKE_CHECK_REFIRE
        }
        assertEquals("WakeConfirmWorker must recover and schedule WAKE_CHECK_REFIRE after CAS race", 1, refireAlarms.size)
        val incidents = db.alarmIncidentEventDao().getRecent(100).filter { it.alarmId == refired.alarmId }
        assertTrue(incidents.any { it.reasonCode == "WAKE_CHECK_REFIRE_SET_ALARM_CLOCK" && it.status == AlarmIncidentEvent.STATUS_SUCCEEDED })
    }
}
