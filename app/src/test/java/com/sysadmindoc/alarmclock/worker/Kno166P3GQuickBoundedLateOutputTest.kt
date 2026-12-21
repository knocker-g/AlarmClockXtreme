package com.sysadmindoc.alarmclock.worker

import android.Manifest
import android.app.AlarmManager
import android.app.Application
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.UserManager
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.sysadmindoc.alarmclock.AlarmClockApp
import com.sysadmindoc.alarmclock.data.local.AlarmDatabase
import com.sysadmindoc.alarmclock.data.local.entity.AlarmIncidentEvent
import com.sysadmindoc.alarmclock.data.local.entity.DirectBootOccurrenceReceipt
import com.sysadmindoc.alarmclock.data.local.entity.ScheduleAuthorityMeta
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.data.model.AlarmKind
import com.sysadmindoc.alarmclock.data.model.AlarmOccurrenceId
import com.sysadmindoc.alarmclock.data.preferences.AppSettings
import com.sysadmindoc.alarmclock.data.preferences.PreferencesManager
import com.sysadmindoc.alarmclock.data.repository.AlarmEventRepository
import com.sysadmindoc.alarmclock.data.repository.AlarmIncidentRepository
import com.sysadmindoc.alarmclock.data.repository.AlarmRepository
import com.sysadmindoc.alarmclock.data.repository.AlarmSessionRepository
import com.sysadmindoc.alarmclock.data.repository.HolidayRepository
import com.sysadmindoc.alarmclock.data.repository.WeatherRepository
import com.sysadmindoc.alarmclock.directboot.DeliveryAppendResult
import com.sysadmindoc.alarmclock.directboot.DirectBootCeTakeoverStore
import com.sysadmindoc.alarmclock.directboot.DirectBootDeliveryLedger
import com.sysadmindoc.alarmclock.directboot.DirectBootDeliveryRecord
import com.sysadmindoc.alarmclock.directboot.DirectBootFiredWitnessLedger
import com.sysadmindoc.alarmclock.directboot.DirectBootLegacyClaimStore
import com.sysadmindoc.alarmclock.directboot.DirectBootUnlockReceiver
import com.sysadmindoc.alarmclock.directboot.outputauthority.SharedOutputAuthorityGate
import com.sysadmindoc.alarmclock.domain.AlarmScheduler
import com.sysadmindoc.alarmclock.domain.NextAlarmCalculator
import com.sysadmindoc.alarmclock.domain.ProductionSchedulingRouteAuthority
import com.sysadmindoc.alarmclock.domain.QuickAlarmScheduler
import com.sysadmindoc.alarmclock.domain.ScheduleAuthorityOwner
import com.sysadmindoc.alarmclock.domain.ScheduleOutcome
import com.sysadmindoc.alarmclock.domain.session.AlarmSessionInactiveAdapter
import com.sysadmindoc.alarmclock.domain.session.AlarmSessionRuntimeBridge
import com.sysadmindoc.alarmclock.domain.session.AlarmSessionState
import com.sysadmindoc.alarmclock.domain.session.AlarmSessionTransitionEngine
import com.sysadmindoc.alarmclock.domain.session.CanonicalBridgeResolution
import com.sysadmindoc.alarmclock.domain.session.LifoForegroundElectionResult
import com.sysadmindoc.alarmclock.domain.session.SessionRuntimeBridgeAuthority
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
class Kno166P3GQuickBoundedLateOutputTest {

    private lateinit var context: Context
    private lateinit var app: Application
    private lateinit var db: AlarmDatabase
    private lateinit var alarmRepository: AlarmRepository
    private lateinit var sessionRepository: AlarmSessionRepository
    private lateinit var incidentRepository: AlarmIncidentRepository
    private lateinit var eventRepository: AlarmEventRepository
    private lateinit var activeAuthority: SessionRuntimeBridgeAuthority
    private lateinit var activeBridge: AlarmSessionRuntimeBridge
    private lateinit var mockWorkManager: WorkManager

    private val createdAlarmIds = mutableListOf<Long>()
    private val baseWallMs = 1_890_000_000_000L
    private val baseElapsedMs = 200_000_000L
    private val baseBootCount = 21L

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        app = context.applicationContext as Application
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(context.getSystemService(UserManager::class.java)).setUserUnlocked(true)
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
                any<OneTimeWorkRequest>()
            )
        } returns okOp
        mockkStatic(WorkManager::class)
        every { WorkManager.getInstance(any<Context>()) } returns mockWorkManager

        mockkObject(SnoozeCountdownReceiver.Companion)
        every { SnoozeCountdownReceiver.schedule(any(), any(), any()) } returns Unit
        every { SnoozeCountdownReceiver.cancel(any()) } returns Unit
        every { SnoozeCountdownReceiver.cancel(any(), any(), any()) } returns Unit

        val entryPoint = EntryPointAccessors.fromApplication(app, AlarmClockApp.AppEntryPoint::class.java)
        db = entryPoint.alarmDatabase()
        alarmRepository = entryPoint.alarmRepository()
        sessionRepository = AlarmSessionRepository(db.alarmSessionDao())
        incidentRepository = AlarmIncidentRepository(db.alarmIncidentEventDao(), context)
        eventRepository = AlarmEventRepository(db.alarmEventDao())

        activeAuthority = SessionRuntimeBridgeAuthority.createTestActiveAuthority()
        activeBridge = AlarmSessionRuntimeBridge(
            authority = activeAuthority,
            repository = sessionRepository,
            transitionEngine = AlarmSessionTransitionEngine(sessionRepository),
            inactiveAdapter = AlarmSessionInactiveAdapter,
            database = db
        )

        (app as? AlarmClockApp)?.onTerminate()
        context.getSharedPreferences("app_prefs", Context.MODE_PRIVATE)
            .edit()
            .putBoolean("default_alarm_seeded", true)
            .commit()
        if (!db.isOpen) {
            runCatching { db.openHelper.setWriteAheadLoggingEnabled(false) }
        }
        clearAllState()
    }

    @After
    fun tearDown() {
        ShadowLooper.idleMainLooper()
        clearAllState()
        createdAlarmIds.forEach { alarmId ->
            AlarmRuntimeState.clear(context, alarmId)
        }
        createdAlarmIds.clear()
        (app as? AlarmClockApp)?.onTerminate()
        unmockkObject(SnoozeCountdownReceiver.Companion)
        unmockkStatic(WorkManager::class)
    }

    private fun clearAllState() {
        DirectBootDeliveryLedger.resetSeamsForTesting()
        DirectBootCeTakeoverStore.resetSeamsForTesting()
        DirectBootFiredWitnessLedger.resetSeamsForTesting()
        DirectBootLegacyClaimStore.resetSeamsForTesting()
        DirectBootUnlockReceiver.resetSeamsForTesting()
        WakeConfirmOccurrenceStore.resetSeamsForTesting()
        QuickBoundedLateOutputStore.resetSeamsForTesting()
        AlarmScheduler.testWakeCheckRefireOsScheduleOverride = null
        testWakeCheckRefireServiceStarter = null
        testWakeCheckRefireBridgeProvider = null
        testWakeCheckRefirePreferencesManager = null
        testCanonicalBridgeAuthorityOverride = null
        testAlarmRepository = null
        testIncidentRepository = null
        (app as? AlarmClockApp)?.testCanonicalBridgeAuthorityOverride = null

        val deContext = context.createDeviceProtectedStorageContext()
        deContext.getSharedPreferences(DirectBootDeliveryLedger.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()
        deContext.getSharedPreferences(DirectBootFiredWitnessLedger.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()
        DirectBootLegacyClaimStore.prefs(context).edit().clear().commit()
        context.getSharedPreferences(DirectBootCeTakeoverStore.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()
        context.getSharedPreferences("quick_bounded_late_output_store", Context.MODE_PRIVATE)
            .edit().clear().commit()

        db.openHelper.writableDatabase.execSQL("DELETE FROM durable_operation_intent")
        db.openHelper.writableDatabase.execSQL("DELETE FROM issued_occurrences")
        db.openHelper.writableDatabase.execSQL("DELETE FROM issue_slots")
        db.openHelper.writableDatabase.execSQL("DELETE FROM alarm_sessions")
        db.openHelper.writableDatabase.execSQL("DELETE FROM alarm_admission_tombstones")
        db.openHelper.writableDatabase.execSQL("DELETE FROM direct_boot_occurrence_receipts")
        db.openHelper.writableDatabase.execSQL("DELETE FROM alarms")
        db.openHelper.writableDatabase.execSQL("DELETE FROM alarm_events")
        db.openHelper.writableDatabase.execSQL("DELETE FROM alarm_incident_events")

        cancelAllScheduledAlarms()
        AlarmService.activeAlarm.set(null)
        AlarmService.activeCanonicalEnvelope.value = null
        AlarmService.clearUiGuardsForTesting()
        AlarmServiceCallbackPolicy.defaultTracker.resetState()
        AlarmFullScreenFallback.clearForTesting()
        context.getSystemService(NotificationManager::class.java).cancelAll()
        ShadowLooper.idleMainLooper()
        drainStartedIntents()
    }

    @Suppress("DEPRECATION")
    private fun cancelAllScheduledAlarms() {
        val am = context.getSystemService(AlarmManager::class.java)
        val shadowAm = shadowOf(am)
        shadowAm.scheduledAlarms.toList().forEach { scheduled ->
            scheduled.operation?.let { pi ->
                am.cancel(pi)
                pi.cancel()
            }
        }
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

    private suspend fun ensureAuthorityMeta(restoreEpoch: Long = 7L) {
        db.scheduleAuthorityDao().insertMeta(
            ScheduleAuthorityMeta(
                id = 1,
                restoreEpoch = restoreEpoch,
                bootstrapState = "INITIALIZED"
            )
        )
    }

    private suspend fun insertQuickAlarm(
        id: Long,
        triggerEpochMs: Long,
        relativeElapsedMs: Long = 0L,
        quickBootCount: Long = baseBootCount - 1L,
        enabled: Boolean = true,
        label: String = "Quick-$id"
    ): Alarm {
        ensureAuthorityMeta()
        val alarm = Alarm(
            id = id,
            hour = 8,
            minute = 0,
            label = label,
            isEnabled = enabled,
            ringtoneUri = "silent",
            vibrationEnabled = false,
            kind = AlarmKind.QUICK.name,
            scheduleKind = Alarm.SCHEDULE_KIND_ONE_TIME,
            quickTriggerEpochMs = triggerEpochMs,
            quickRelativeElapsedMs = relativeElapsedMs,
            quickBootCount = quickBootCount,
            snoozeDurationMinutes = 5,
            maxSnoozeCount = 1
        )
        db.alarmDao().insert(alarm)
        createdAlarmIds.add(id)
        return alarm
    }

    private suspend fun insertNormalAlarm(
        id: Long,
        nextTriggerTime: Long = baseWallMs + 3_600_000L,
        label: String = "Normal-$id"
    ): Alarm {
        ensureAuthorityMeta()
        val alarm = Alarm(
            id = id,
            hour = 7,
            minute = 30,
            label = label,
            isEnabled = true,
            repeatDays = setOf(DayOfWeek.MONDAY),
            ringtoneUri = "silent",
            vibrationEnabled = false,
            kind = Alarm.KIND_NORMAL,
            scheduleKind = Alarm.SCHEDULE_KIND_REPEATING,
            nextTriggerTime = nextTriggerTime,
            generation = 1,
            revision = 1
        )
        db.alarmDao().insert(alarm)
        createdAlarmIds.add(id)
        return alarm
    }

    private fun createMockPreferences(
        settings: AppSettings = AppSettings(
            autoSilenceMinutes = 10,
            defaultSnoozeDuration = 5,
            showAlarmClockIcon = false
        )
    ): PreferencesManager {
        val flow = MutableStateFlow(settings)
        return mockk<PreferencesManager>(relaxed = true).apply {
            every { isSettingsLoaded } returns true
            every { hasSettingsReadError } returns false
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

    private fun buildBootWorker(
        sourceAction: String = BootRescheduleWorker.ACTION_PROCESS_START,
        runAttemptCount: Int = 0,
        nowWallProvider: () -> Long = { baseWallMs },
        nowElapsedProvider: () -> Long = { baseElapsedMs },
        bootCountProvider: () -> Long = { baseBootCount },
        prefs: PreferencesManager = createMockPreferences(),
        quickSchedulerOverride: QuickAlarmScheduler? = null,
        externalUnknownProvider: () -> String? = { null }
    ): BootRescheduleWorker {
        val params = mockk<androidx.work.WorkerParameters>(relaxed = true).apply {
            every { inputData } returns workDataOf(
                "source_action" to sourceAction,
                "force_recalculate" to false
            )
            every { this@apply.runAttemptCount } returns runAttemptCount
        }
        val quickScheduler = quickSchedulerOverride ?: object : QuickAlarmScheduler(context, alarmRepository) {
            override fun currentBootCount(): Long = bootCountProvider()
        }
        return BootRescheduleWorker(
            context = context,
            workerParams = params,
            alarmScheduler = buildRealScheduler(prefs),
            routeAuthority = ProductionSchedulingRouteAuthority(),
            quickAlarmScheduler = quickScheduler,
            alarmRepository = alarmRepository,
            sessionRuntimeBridgeAuthority = activeAuthority,
            alarmSessionRepository = sessionRepository,
            alarmSessionTransitionEngine = AlarmSessionTransitionEngine(sessionRepository),
            alarmSessionRuntimeBridge = activeBridge,
            scheduleAuthorityOwnerProvider = javax.inject.Provider {
                ScheduleAuthorityOwner(
                    authorityDao = db.scheduleAuthorityDao(),
                    mainSlotApplier = com.sysadmindoc.alarmclock.domain.MainSlotApplier { true },
                    exactPermissionChecker = { true }
                )
            },
            preferencesManager = prefs
        ).apply {
            testCanonicalBridgeAuthorityOverride = activeAuthority
            canonicalWallClockProvider = nowWallProvider
            canonicalElapsedRealtimeProvider = nowElapsedProvider
            canonicalBootCountProvider = bootCountProvider
            testExternalOutputUnknownReasonProvider = externalUnknownProvider
        }
    }

    private fun configureServiceHarness(
        service: AlarmService,
        wallClock: () -> Long = { baseWallMs },
        elapsedClock: () -> Long = { baseElapsedMs },
        bootClock: () -> Long = { baseBootCount }
    ) {
        val prefs = createMockPreferences()
        service.repository = alarmRepository
        service.alarmScheduler = buildRealScheduler(prefs)
        service.alarmIncidentRepository = incidentRepository
        service.eventRepository = eventRepository
        service.preferencesManager = prefs
        service.outputAuthorityGate = SharedOutputAuthorityGate(
            bootCount = baseBootCount,
            processSessionToken = "kno166-p3g-test"
        ).apply { isEnabled = false }
        service.webhookService = mockk(relaxed = true)
        service.wearNextAlarmBridge = mockk(relaxed = true)
        service.dismissActionExecutor = mockk(relaxed = true)
        service.weatherRepository = mockk(relaxed = true)
        service.calendarRepository = mockk(relaxed = true)
        service.testCanonicalBridgeProvider = { activeBridge }
        service.testCanonicalBridgeResolutionOverride = { CanonicalBridgeResolution.Active(activeBridge) }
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

    private fun scheduledWakeCheckRefireIntents(): List<Intent> {
        val shadowAm = shadowOf(context.getSystemService(AlarmManager::class.java))
        return shadowAm.scheduledAlarms.mapNotNull { scheduled ->
            val intent = shadowOf(scheduled.operation).savedIntent
            if (intent.action == AlarmService.ACTION_WAKE_CHECK_REFIRE) intent else null
        }
    }

    @Test
    fun t01_boundedLateQuick_endToEnd_processStartToRefireToAlarmServiceAudioAndStop_withoutReAdmissionOrNormalReplacement(): Unit =
        runBlocking {
            val triggerEpoch = baseWallMs - 120_000L // 2 minutes overdue
            val quick = insertQuickAlarm(id = 7101L, triggerEpochMs = triggerEpoch)

            val worker = buildBootWorker(sourceAction = BootRescheduleWorker.ACTION_PROCESS_START)
            val res = worker.doWork()
            assertEquals("summary=${worker.lastCanonicalRecoverySummary}", ListenableWorker.Result.success(), res)

            val summary = worker.lastCanonicalRecoverySummary!!
            assertTrue(summary.isCleanCompletion)
            assertEquals(1, summary.quickBoundedLateAdmittedCount)
            val elected = summary.lifoElectionResult as? LifoForegroundElectionResult.ForegroundOwner
            assertNotNull("Bounded-late Quick session must be elected ForegroundOwner", elected)
            val session = elected!!.session
            assertEquals(Alarm.KIND_QUICK, session.originKind)
            assertTrue(session.sessionVersion > 0L)
            assertEquals(AlarmSessionState.FIRING.name, session.sessionState)

            // Quick DB definition disabled, NOT replaced with Normal, session still FIRING
            val dbRowAfterAdmit = alarmRepository.getById(quick.id)!!
            assertEquals(Alarm.KIND_QUICK, dbRowAfterAdmit.kind)
            assertFalse("One-shot Quick row disabled independently of FIRING session", dbRowAfterAdmit.isEnabled)

            // Exactly 1 ACTION_WAKE_CHECK_REFIRE exact alarm scheduled for this Quick session
            val refireIntents = scheduledWakeCheckRefireIntents()
            assertEquals(
                "Bounded-late Quick recovery MUST schedule ACTION_WAKE_CHECK_REFIRE exact alarm",
                1,
                refireIntents.size
            )
            val refireIntent = refireIntents.single()
            assertEquals(session.sessionId, refireIntent.getStringExtra(AlarmFireDismissContract.EXTRA_CANONICAL_SESSION_ID))
            assertEquals(session.sessionVersion, refireIntent.getLongExtra(AlarmFireDismissContract.EXTRA_CANONICAL_VERSION, -1L))
            assertEquals(session.occurrenceKey, refireIntent.getStringExtra(AlarmFireDismissContract.EXTRA_CANONICAL_OCCURRENCE_KEY))

            // Dispatch via AlarmReceiver -> AlarmService
            val forwardedServices = mutableListOf<Intent>()
            testCanonicalBridgeAuthorityOverride = activeAuthority
            testWakeCheckRefireServiceStarter = { forwardedServices.add(it) }
            AlarmReceiver().onReceive(context, refireIntent)
            assertEquals(1, forwardedServices.size)
            assertEquals(AlarmService.ACTION_WAKE_CHECK_REFIRE, forwardedServices.single().action)

            val serviceCtrl = Robolectric.buildService(AlarmService::class.java).apply { create() }
            configureServiceHarness(serviceCtrl.get())
            runServiceStartAndAwait(serviceCtrl, forwardedServices.single()) { svc, latch ->
                svc.testStartAlarmCompletionLatch = latch
            }

            // Same Quick session outputs WITHOUT onStart re-admission or WakeCheck states
            assertTrue("AlarmService must start audio/output", serviceCtrl.get().testAudioStarted.get())
            val activeSnap = AlarmService.activeAlarm.get()
            assertNotNull(activeSnap)
            assertEquals(quick.id, activeSnap!!.alarmId)
            assertEquals(triggerEpoch, activeSnap.scheduledAt)
            assertEquals("FIRING", activeSnap.state)

            val sessionsMid = sessionRepository.getNonCompletedSessionsDesc()
            assertEquals(1, sessionsMid.size)
            assertEquals(session.sessionId, sessionsMid.single().sessionId)
            assertEquals(AlarmSessionState.FIRING.name, sessionsMid.single().sessionState)

            // Stop / Dismiss completes and retires Quick cleanly
            val envelope = AlarmService.activeCanonicalEnvelope.value!!
            assertEquals(session.sessionId, envelope.sessionId)
            val dismissIntent = AlarmFireDismissContract.dismissServiceIntent(
                context = context,
                alarmId = quick.id,
                scheduledAt = triggerEpoch,
                fireId = session.fireId,
                canonicalEnvelope = envelope
            )
            runServiceStartAndAwait(serviceCtrl, dismissIntent) { svc, latch ->
                svc.testOnDismissActionCompletionLatch = latch
            }
            serviceCtrl.destroy()

            val terminal = sessionRepository.getSessionById(session.sessionId)!!
            assertEquals(AlarmSessionState.COMPLETED.name, terminal.sessionState)
            assertEquals("DISMISSED", terminal.terminalReason)
            assertNull("Completed Quick row must be retired", alarmRepository.getById(quick.id))
        }

    @Test
    fun t02_admittedCleanupFailed_separatesCleanupFailureFromOutputEligibility_andProceedsToOutput(): Unit =
        runBlocking {
            val triggerEpoch = baseWallMs - 120_000L
            val quick = insertQuickAlarm(id = 7102L, triggerEpochMs = triggerEpoch)

            var failCleanupOnce = true
            val realQuickScheduler = object : QuickAlarmScheduler(context, alarmRepository) {
                override fun currentBootCount(): Long = baseBootCount
                override suspend fun cleanupQuickIfIdentityMatches(
                    alarmId: Long,
                    expectedTriggerEpochMs: Long
                ): Boolean {
                    if (failCleanupOnce) {
                        failCleanupOnce = false
                        return false
                    }
                    return super.cleanupQuickIfIdentityMatches(alarmId, expectedTriggerEpochMs)
                }
            }

            val worker1 = buildBootWorker(
                sourceAction = BootRescheduleWorker.ACTION_PROCESS_START,
                quickSchedulerOverride = realQuickScheduler
            )
            assertEquals(ListenableWorker.Result.retry(), worker1.doWork())

            val summary1 = worker1.lastCanonicalRecoverySummary!!
            assertEquals(1, summary1.quickBoundedLateAdmittedCount)
            assertEquals(1, summary1.quickBoundedLateFailedCount)
            assertTrue("Cleanup failure kept Quick enabled", alarmRepository.getById(quick.id)!!.isEnabled)

            // Despite ADMITTED_CLEANUP_FAILED, output eligibility is preserved -> exact refire scheduled ONCE
            val refireIntents = scheduledWakeCheckRefireIntents()
            assertEquals(
                "ADMITTED_CLEANUP_FAILED must still schedule Quick output refire",
                1,
                refireIntents.size
            )

            // Retry pass repairs cleanup without double-scheduling output
            val worker2 = buildBootWorker(
                sourceAction = BootRescheduleWorker.ACTION_PROCESS_START,
                runAttemptCount = 1,
                quickSchedulerOverride = realQuickScheduler
            )
            assertEquals(ListenableWorker.Result.success(), worker2.doWork())
            assertFalse(alarmRepository.getById(quick.id)!!.isEnabled)
            assertEquals(
                "Retry after cleanup must not schedule a duplicate refire alarm",
                1,
                scheduledWakeCheckRefireIntents().size
            )
        }

    @Test
    fun t03_crashAfterAdmissionBeforeOsSchedule_recoversFromPersistentStorageAcrossRestart(): Unit =
        runBlocking {
            val triggerEpoch = baseWallMs - 120_000L
            val quick = insertQuickAlarm(id = 7103L, triggerEpochMs = triggerEpoch)

            // Simulate process interruption during OS scheduling right after Room ADMIT + cleanup
            AlarmScheduler.testWakeCheckRefireOsScheduleOverride = { _, _, _ ->
                throw IllegalStateException("Simulated crash before OS schedule")
            }
            val workerInterrupted = buildBootWorker(
                sourceAction = BootRescheduleWorker.ACTION_PROCESS_START,
                runAttemptCount = 0
            )
            assertEquals(ListenableWorker.Result.retry(), workerInterrupted.doWork())
            AlarmScheduler.testWakeCheckRefireOsScheduleOverride = null

            // Persisted state after crash: session is FIRING in Room, Quick row is disabled, 0 OS alarms
            val persistedSessions = sessionRepository.getNonCompletedSessionsDesc()
            assertEquals(1, persistedSessions.size)
            val admittedSession = persistedSessions.single()
            assertEquals(Alarm.KIND_QUICK, admittedSession.originKind)
            assertEquals(AlarmSessionState.FIRING.name, admittedSession.sessionState)
            assertFalse(alarmRepository.getById(quick.id)!!.isEnabled)
            assertEquals(0, scheduledWakeCheckRefireIntents().size)

            // Brand-new worker after restart (MY_PACKAGE_REPLACED) has empty in-memory newly-admitted list,
            // yet must recover from persistent state and schedule exact refire ONCE.
            val workerRestarted = buildBootWorker(
                sourceAction = Intent.ACTION_MY_PACKAGE_REPLACED,
                runAttemptCount = 0
            )
            assertEquals(ListenableWorker.Result.success(), workerRestarted.doWork())
            val refireIntents = scheduledWakeCheckRefireIntents()
            assertEquals(
                "Restarted worker must recover un-scheduled FIRING Quick session from persistent storage",
                1,
                refireIntents.size
            )
            assertEquals(
                admittedSession.sessionId,
                refireIntents.single().getStringExtra(AlarmFireDismissContract.EXTRA_CANONICAL_SESSION_ID)
            )
        }

    @Test
    fun t04_processStartAndMyPackageReplaced_closelySpaced_outputsAtMostOnce(): Unit =
        runBlocking {
            val triggerEpoch = baseWallMs - 120_000L
            insertQuickAlarm(id = 7104L, triggerEpochMs = triggerEpoch)

            val w1 = buildBootWorker(sourceAction = BootRescheduleWorker.ACTION_PROCESS_START)
            assertEquals(ListenableWorker.Result.success(), w1.doWork())
            assertEquals(1, scheduledWakeCheckRefireIntents().size)

            // Simulate OS having already popped/cleared the AlarmManager slot just before MY_PACKAGE_REPLACED arrives
            cancelAllScheduledAlarms()

            val w2 = buildBootWorker(
                sourceAction = Intent.ACTION_MY_PACKAGE_REPLACED,
                nowWallProvider = { baseWallMs + 100L },
                nowElapsedProvider = { baseElapsedMs + 100L }
            )
            assertEquals(ListenableWorker.Result.success(), w2.doWork())

            assertEquals(1, sessionRepository.getNonCompletedSessionsDesc().size)
            assertEquals(
                "Closely spaced MY_PACKAGE_REPLACED must not re-schedule/duplicate already-scheduled Quick session",
                0,
                scheduledWakeCheckRefireIntents().size
            )
        }

    @Test
    fun t05_cannotRuleOutPriorOutput_failsClosedWithoutResend(): Unit =
        runBlocking {
            // Subcase A: externalOutputUnknownReasonProvider -> fail closed, 0 refire
            val quickA = insertQuickAlarm(id = 7105L, triggerEpochMs = baseWallMs - 120_000L)
            val wUnknown = buildBootWorker(
                sourceAction = BootRescheduleWorker.ACTION_PROCESS_START,
                externalUnknownProvider = { "EXTERNAL_OUTPUT_STATE_UNKNOWN" }
            )
            assertEquals(ListenableWorker.Result.failure(), wUnknown.doWork())
            assertTrue(wUnknown.lastCanonicalRecoverySummary?.lifoElectionResult is LifoForegroundElectionResult.BlockedByUnknownOrQuarantine)
            assertEquals(0, scheduledWakeCheckRefireIntents().size)
            assertEquals(
                0,
                shadowOf(context.getSystemService(AlarmManager::class.java)).scheduledAlarms.size
            )

            // Subcase B: Prior AUDIO/BROADCAST incident recorded for Quick occurrence -> cannot rule out prior output
            clearAllState()
            val trigB = baseWallMs - 120_000L
            val quickB = insertQuickAlarm(id = 7106L, triggerEpochMs = trigB)
            incidentRepository.record(
                alarmId = quickB.id,
                fireId = AlarmIncidentEvent.fireIdFor(quickB.id, trigB),
                scheduledAt = trigB,
                eventAt = trigB + 1_000L,
                type = AlarmIncidentEvent.TYPE_AUDIO,
                status = AlarmIncidentEvent.STATUS_SUCCEEDED,
                reasonCode = "MEDIA3_PLAYER_STARTED",
                source = "AlarmService"
            )
            val wPriorIncident = buildBootWorker(sourceAction = BootRescheduleWorker.ACTION_PROCESS_START)
            wPriorIncident.doWork()
            assertEquals(
                "Prior audio incident for Quick must prevent bounded-late resend",
                0,
                scheduledWakeCheckRefireIntents().size
            )

            // Subcase C: Corrupt QuickBoundedLateOutputStore fails closed without mutating payload or resending
            clearAllState()
            val corruptPayload = "{not_valid_json"
            val storePrefs = context.getSharedPreferences(QuickBoundedLateOutputStore.PREFS_NAME, Context.MODE_PRIVATE)
            storePrefs.edit().putString(QuickBoundedLateOutputStore.KEY_PAYLOAD, corruptPayload).commit()
            insertQuickAlarm(id = 7112L, triggerEpochMs = baseWallMs - 120_000L)
            val wCorrupt = buildBootWorker(sourceAction = BootRescheduleWorker.ACTION_PROCESS_START)
            assertEquals(ListenableWorker.Result.retry(), wCorrupt.doWork())
            assertEquals(0, wCorrupt.lastCanonicalRecoverySummary!!.quickBoundedLateAdmittedCount)
            assertEquals(1, wCorrupt.lastCanonicalRecoverySummary!!.quickBoundedLateFailedCount)
            assertEquals(0, scheduledWakeCheckRefireIntents().size)
            assertEquals(
                "Corrupt store payload must remain preserved unmodified on disk",
                corruptPayload,
                storePrefs.getString(QuickBoundedLateOutputStore.KEY_PAYLOAD, null)
            )
        }

    @Test
    fun t06_foregroundHandover_newerNormalPreemptsQuick_staleQuickRefireRejectedAndPreservesSuccessor(): Unit =
        runBlocking {
            val quickTrig = baseWallMs - 120_000L
            val quick = insertQuickAlarm(id = 7107L, triggerEpochMs = quickTrig)
            val worker = buildBootWorker(sourceAction = BootRescheduleWorker.ACTION_PROCESS_START)
            assertEquals(ListenableWorker.Result.success(), worker.doWork())

            val staleQuickRefireIntent = scheduledWakeCheckRefireIntents().single()

            // Normal alarm N fires later and takes LIFO foreground ownership in AlarmService
            val normalTrig = baseWallMs + 10_000L
            val normal = insertNormalAlarm(id = 7108L, nextTriggerTime = normalTrig)
            val normalStartIntent = Intent(context, AlarmService::class.java).apply {
                action = AlarmService.ACTION_START_ALARM
                putExtra(AlarmScheduler.EXTRA_ALARM_ID, normal.id)
                putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, normalTrig)
                putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, AlarmIncidentEvent.fireIdFor(normal.id, normalTrig))
                putExtra(AlarmScheduler.EXTRA_EXPECTED_GENERATION, normal.generation)
                putExtra(AlarmScheduler.EXTRA_QUICK_ALARM, false)
            }
            val serviceCtrl = Robolectric.buildService(AlarmService::class.java).apply { create() }
            configureServiceHarness(
                serviceCtrl.get(),
                wallClock = { normalTrig },
                elapsedClock = { baseElapsedMs + 10_000L }
            )
            runServiceStartAndAwait(serviceCtrl, normalStartIntent) { svc, latch ->
                svc.testStartAlarmCompletionLatch = latch
            }
            assertEquals(normal.id, AlarmService.activeAlarm.get()?.alarmId)
            val normalSessionId = AlarmService.activeCanonicalEnvelope.value!!.sessionId

            // Deliver Quick's stale ACTION_WAKE_CHECK_REFIRE via AlarmReceiver -> AlarmService
            val forwardedStale = mutableListOf<Intent>()
            testCanonicalBridgeAuthorityOverride = activeAuthority
            testWakeCheckRefireServiceStarter = { forwardedStale.add(it) }
            AlarmReceiver().onReceive(context, staleQuickRefireIntent)
            assertEquals(1, forwardedStale.size)

            runServiceStartAndAwait(serviceCtrl, forwardedStale.single()) { svc, latch ->
                svc.testStartAlarmCompletionLatch = latch
            }

            // Newer Normal foreground owner MUST remain active and undisturbed
            assertEquals(normal.id, AlarmService.activeAlarm.get()?.alarmId)
            assertEquals(normalSessionId, AlarmService.activeCanonicalEnvelope.value!!.sessionId)
            assertTrue(serviceCtrl.get().testAudioStarted.get())
            val quickSession = sessionRepository.getActiveSessionsForAlarm(quick.id).single()
            assertEquals(AlarmSessionState.FIRING.name, quickSession.sessionState)
            val skipIncidents = db.alarmIncidentEventDao().getRecent(50)
                .filter { it.alarmId == quick.id && it.reasonCode == "WAKE_CHECK_REFIRE_NOT_FOREGROUND_OR_STALE" }
            assertTrue("Stale Quick refire during Normal ownership must be explicitly rejected", skipIncidents.isNotEmpty())

            // Dismissing Normal cleanly promotes Quick via LIFO handover
            val normalEnvelope = AlarmService.activeCanonicalEnvelope.value!!
            val dismissNormal = AlarmFireDismissContract.dismissServiceIntent(
                context = context,
                alarmId = normal.id,
                scheduledAt = normalTrig,
                fireId = AlarmIncidentEvent.fireIdFor(normal.id, normalTrig),
                canonicalEnvelope = normalEnvelope
            )
            runServiceStartAndAwait(serviceCtrl, dismissNormal) { svc, latch ->
                svc.testOnDismissActionCompletionLatch = latch
            }
            assertEquals(quick.id, AlarmService.activeAlarm.get()?.alarmId)
            assertEquals(quickSession.sessionId, AlarmService.activeCanonicalEnvelope.value?.sessionId)
            serviceCtrl.destroy()
        }

    @Test
    fun t07_expiredAlreadyDeliveredAndPermissionDenied_handledBoundedAndCleanly(): Unit =
        runBlocking {
            // A: > 10m expired Quick -> deleted, 0 refire
            val expiredQuick = insertQuickAlarm(id = 7109L, triggerEpochMs = baseWallMs - 700_000L)
            val wExp = buildBootWorker(sourceAction = BootRescheduleWorker.ACTION_PROCESS_START)
            assertEquals(ListenableWorker.Result.success(), wExp.doWork())
            assertNull(alarmRepository.getById(expiredQuick.id))
            assertEquals(0, scheduledWakeCheckRefireIntents().size)

            // B: Already delivered in DirectBootDeliveryLedger -> suppressed & DE retired, 0 refire
            clearAllState()
            val deliveredTrig = baseWallMs - 120_000L
            val deliveredQuick = insertQuickAlarm(id = 7110L, triggerEpochMs = deliveredTrig)
            val deContext = context.createDeviceProtectedStorageContext()
            val deRec = DirectBootDeliveryRecord.createQuick(
                alarmId = deliveredQuick.id,
                triggerTime = deliveredTrig,
                deliveredAt = deliveredTrig + 50L,
                provenance = "DIRECT_BOOT",
                restoreEpoch = 7L
            )
            assertTrue(DirectBootDeliveryLedger.appendRecord(deContext, deRec) is DeliveryAppendResult.Appended)
            val wDeliv = buildBootWorker(sourceAction = BootRescheduleWorker.ACTION_PROCESS_START)
            assertEquals(ListenableWorker.Result.success(), wDeliv.doWork())
            assertEquals(1, wDeliv.lastCanonicalRecoverySummary!!.quickDuplicateSuppressedCount)
            assertEquals(0, scheduledWakeCheckRefireIntents().size)

            // C: Exact alarm permission denied -> explicit incident & clean session termination (no WakeCheck states)
            clearAllState()
            val deniedTrig = baseWallMs - 120_000L
            val deniedQuick = insertQuickAlarm(id = 7111L, triggerEpochMs = deniedTrig)
            ShadowAlarmManager.setCanScheduleExactAlarms(false)
            val wDenied = buildBootWorker(sourceAction = BootRescheduleWorker.ACTION_PROCESS_START)
            wDenied.doWork()
            assertEquals(0, scheduledWakeCheckRefireIntents().size)
            val sessionsAfterDenied = sessionRepository.getLatestSessionForAlarm(deniedQuick.id)!!
            assertEquals(AlarmSessionState.COMPLETED.name, sessionsAfterDenied.sessionState)
            assertEquals("QUICK_BOUNDED_LATE_REFIRE_EXACT_ALARM_PERMISSION_DENIED", sessionsAfterDenied.terminalReason)
            val deniedIncidents = db.alarmIncidentEventDao().getRecent(50).filter { it.alarmId == deniedQuick.id }
            assertTrue(
                deniedIncidents.any {
                    it.reasonCode == "QUICK_BOUNDED_LATE_REFIRE_EXACT_ALARM_PERMISSION_DENIED" &&
                        it.status == AlarmIncidentEvent.STATUS_FAILED
                }
            )
        }

    @Test
    fun t08_persistenceFailures_onMarkPendingOsScheduleAndAfterOsSchedule_failClosedAndPreventDuplicateOsRegistration(): Unit =
        runBlocking {
            // Part A: Failure persisting PENDING_OS_SCHEDULE after admission -> worker must NOT report clean success
            val trigA = baseWallMs - 120_000L
            val quickA = insertQuickAlarm(id = 7201L, triggerEpochMs = trigA)
            var failPendingOs = true
            QuickBoundedLateOutputStore.testCommitOverride = { editor ->
                val raw = QuickBoundedLateOutputStore.inspectStorageState(context)
                if (failPendingOs && raw is QuickBoundedLateOutputStore.StorageState.ValidWithRecords) {
                    false
                } else {
                    editor.commit()
                }
            }
            val wPendingFail = buildBootWorker(sourceAction = BootRescheduleWorker.ACTION_PROCESS_START, runAttemptCount = 0)
            val resA = wPendingFail.doWork()
            QuickBoundedLateOutputStore.testCommitOverride = null

            assertEquals("PENDING_OS_SCHEDULE persistence failure must request retry", ListenableWorker.Result.retry(), resA)
            assertFalse(wPendingFail.lastCanonicalRecoverySummary!!.isCleanCompletion)
            assertTrue(wPendingFail.lastCanonicalRecoverySummary!!.quickBoundedLateFailedCount > 0)
            assertEquals("Must NOT schedule OS refire while PENDING_OS_SCHEDULE persistence failed", 0, scheduledWakeCheckRefireIntents().size)

            // Retry once persistence heals -> recovers cleanly once
            val wPendingRetry = buildBootWorker(sourceAction = BootRescheduleWorker.ACTION_PROCESS_START, runAttemptCount = 1)
            assertEquals(ListenableWorker.Result.success(), wPendingRetry.doWork())
            assertEquals(1, scheduledWakeCheckRefireIntents().size)
            assertEquals(
                QuickBoundedLateOutputStore.State.OS_SCHEDULED,
                QuickBoundedLateOutputStore.findMatchingRecord(
                    context, quickA.id, trigA, AlarmIncidentEvent.fireIdFor(quickA.id, trigA)
                ).second?.state
            )

            // Part B: OS scheduleWakeCheckRefireExactAlarm SUCCEEDS, then markOsScheduled fails persistence!
            clearAllState()
            val trigB = baseWallMs - 120_000L
            val quickB = insertQuickAlarm(id = 7202L, triggerEpochMs = trigB)
            val fireIdB = AlarmIncidentEvent.fireIdFor(quickB.id, trigB)
            var osScheduleInvokeCount = 0
            AlarmScheduler.testWakeCheckRefireOsScheduleOverride = { _, _, _ ->
                osScheduleInvokeCount++
                true
            }
            QuickBoundedLateOutputStore.testCommitOverride = { editor ->
                val st = QuickBoundedLateOutputStore.findMatchingRecord(context, quickB.id, trigB, fireIdB).second
                if (st?.state == QuickBoundedLateOutputStore.State.PENDING_OS_SCHEDULE) {
                    false // Inject failure specifically at markOsScheduled AFTER OS registration
                } else {
                    editor.commit()
                }
            }
            val wOsPersistFail = buildBootWorker(sourceAction = BootRescheduleWorker.ACTION_PROCESS_START, runAttemptCount = 0)
            val resB1 = wOsPersistFail.doWork()
            QuickBoundedLateOutputStore.testCommitOverride = null

            // OS registration outcome & store persistence failure MUST be recorded independently, and worker must NOT claim clean SCHEDULED success
            assertEquals(1, osScheduleInvokeCount)
            assertEquals(ListenableWorker.Result.retry(), resB1)
            assertFalse(wOsPersistFail.lastCanonicalRecoverySummary!!.isCleanCompletion)
            assertEquals(0, wOsPersistFail.lastCanonicalRecoverySummary!!.quickBoundedLateOutputScheduledCount)
            assertTrue(wOsPersistFail.lastCanonicalRecoverySummary!!.quickBoundedLateFailedCount > 0)
            val incidentsB = incidentRepository.getRecent(50).filter { it.alarmId == quickB.id }
            assertTrue(
                "OS schedule success MUST be independently recorded ($incidentsB)",
                incidentsB.any { it.type == AlarmIncidentEvent.TYPE_SCHEDULE && it.status == AlarmIncidentEvent.STATUS_SUCCEEDED && it.reasonCode.startsWith("QUICK_BOUNDED_LATE_REFIRE_") }
            )
            assertTrue(
                "Store persistence failure MUST be independently recorded ($incidentsB)",
                incidentsB.any { it.status == AlarmIncidentEvent.STATUS_FAILED && it.reasonCode.contains("PERSIST_FAILED") }
            )

            // Subsequent MY_PACKAGE_REPLACED after persistence heals MUST NOT re-invoke scheduleWakeCheckRefireExactAlarm
            val wB2 = buildBootWorker(sourceAction = Intent.ACTION_MY_PACKAGE_REPLACED, runAttemptCount = 0)
            assertEquals(ListenableWorker.Result.success(), wB2.doWork())
            assertEquals("Must NOT re-register OS alarm on retry after prior OS schedule succeeded", 1, osScheduleInvokeCount)
            assertEquals(
                QuickBoundedLateOutputStore.State.OS_SCHEDULED,
                QuickBoundedLateOutputStore.findMatchingRecord(context, quickB.id, trigB, fireIdB).second?.state
            )
        }

    @Test
    fun t09_alarmServicePersistenceFailures_recordedIndependently_andCanonicalCompletedReconciles64Capacity(): Unit =
        runBlocking {
            // Part A: AlarmService markOutputStartedIfPresent and markCompletedIfPresent fail persistence -> explicit diagnostic incidents
            val trigA = baseWallMs - 120_000L
            val quickA = insertQuickAlarm(id = 7203L, triggerEpochMs = trigA)
            val fireIdA = AlarmIncidentEvent.fireIdFor(quickA.id, trigA)
            assertEquals(ListenableWorker.Result.success(), buildBootWorker(sourceAction = BootRescheduleWorker.ACTION_PROCESS_START).doWork())
            val refireIntent = scheduledWakeCheckRefireIntents().single()

            val forwarded = mutableListOf<Intent>()
            testCanonicalBridgeAuthorityOverride = activeAuthority
            testWakeCheckRefireServiceStarter = { forwarded.add(it) }
            AlarmReceiver().onReceive(context, refireIntent)
            val serviceCtrl = Robolectric.buildService(AlarmService::class.java).apply { create() }
            configureServiceHarness(serviceCtrl.get())

            QuickBoundedLateOutputStore.testCommitOverride = { false }
            runServiceStartAndAwait(serviceCtrl, forwarded.single()) { svc, latch ->
                svc.testStartAlarmCompletionLatch = latch
            }
            assertTrue("Canonical audio must still start even when secondary store commit fails", serviceCtrl.get().testAudioStarted.get())

            val envelope = AlarmService.activeCanonicalEnvelope.value!!
            val dismissIntent = AlarmFireDismissContract.dismissServiceIntent(
                context = context,
                alarmId = quickA.id,
                scheduledAt = trigA,
                fireId = fireIdA,
                canonicalEnvelope = envelope
            )
            runServiceStartAndAwait(serviceCtrl, dismissIntent) { svc, latch ->
                svc.testOnDismissActionCompletionLatch = latch
            }
            QuickBoundedLateOutputStore.testCommitOverride = null
            serviceCtrl.destroy()

            val incidentsA = incidentRepository.getRecent(60).filter { it.alarmId == quickA.id }
            assertTrue(
                "Output-started persistence failure must record diagnostic incident ($incidentsA)",
                incidentsA.any { it.status == AlarmIncidentEvent.STATUS_FAILED && it.reasonCode.contains("OUTPUT_STARTED_PERSIST_FAILED") }
            )
            assertTrue(
                "Completed persistence failure must record diagnostic incident ($incidentsA)",
                incidentsA.any { it.status == AlarmIncidentEvent.STATUS_FAILED && it.reasonCode.contains("COMPLETED_PERSIST_FAILED") }
            )

            // Part B: 64 records stuck in OUTPUT_STARTED in store whose canonical AlarmSessions in Room are COMPLETED
            // must be reconciled to COMPLETED so #65 bounded-late Quick is NOT blocked by 64-entry cap
            clearAllState()
            for (i in 1..64) {
                val aid = 8000L + i
                val trig = baseWallMs - 1_000_000L - i * 1000L
                val fid = AlarmIncidentEvent.fireIdFor(aid, trig)
                val q = insertQuickAlarm(id = aid, triggerEpochMs = trig, label = "Hist-$i")
                val res = activeBridge.onStart(
                    com.sysadmindoc.alarmclock.domain.session.BridgeStartRequest(
                        alarm = q,
                        settings = AppSettings(),
                        effectiveNormalAutoSilenceMinutes = null,
                        fireId = fid,
                        canonicalBaseTriggerMs = trig,
                        scheduledTargetEpochMs = trig,
                        nowWallClockMs = trig,
                        elapsedRealtimeMs = baseElapsedMs,
                        bootCount = baseBootCount
                    )
                ) as com.sysadmindoc.alarmclock.domain.session.SessionBridgeOutcome.CanonicalResult
                val sess = (res.outcome as com.sysadmindoc.alarmclock.domain.session.SessionTransitionOutcome.Success).session
                activeBridge.onStop(
                    com.sysadmindoc.alarmclock.domain.session.BridgeTerminalRequest(
                        sessionId = sess.sessionId,
                        expectedVersion = sess.sessionVersion,
                        expectedState = sess.sessionState,
                        expectedAdmissionKey = sess.admissionKey,
                        expectedGeneration = sess.generation,
                        expectedRevision = sess.revision,
                        nowWallClockMs = trig + 5000L,
                        elapsedRealtimeMs = baseElapsedMs + 5000L,
                        bootCount = baseBootCount
                    )
                )
                db.alarmDao().deleteById(aid)
                assertTrue(
                    QuickBoundedLateOutputStore.recordPendingAdmission(context, aid, trig, fid, "TEST", trig)
                        is QuickBoundedLateOutputStore.MutationResult.Committed
                )
                assertTrue(
                    QuickBoundedLateOutputStore.markPendingOsSchedule(context, aid, trig, fid, sess.sessionId, sess.sessionVersion, "TEST", trig)
                        is QuickBoundedLateOutputStore.MutationResult.Committed
                )
                assertTrue(
                    QuickBoundedLateOutputStore.markOsScheduled(context, aid, trig, fid, sess.sessionId, sess.sessionVersion, "TEST", trig)
                        is QuickBoundedLateOutputStore.MutationResult.Committed
                )
                assertTrue(
                    QuickBoundedLateOutputStore.markOutputStartedIfPresent(context, aid, trig, fid, sess.sessionId, trig)
                        is QuickBoundedLateOutputStore.MutationResult.Committed
                )
            }

            // Now #65 bounded-late Quick arrives
            val trig65 = baseWallMs - 120_000L
            val quick65 = insertQuickAlarm(id = 8100L, triggerEpochMs = trig65)
            val w65 = buildBootWorker(sourceAction = BootRescheduleWorker.ACTION_PROCESS_START)
            val res65 = w65.doWork()
            assertEquals("summary=${w65.lastCanonicalRecoverySummary}", ListenableWorker.Result.success(), res65)
            assertEquals(1, w65.lastCanonicalRecoverySummary!!.quickBoundedLateAdmittedCount)
            assertEquals(1, scheduledWakeCheckRefireIntents().size)
            val rec65 = QuickBoundedLateOutputStore.findMatchingRecord(
                context, quick65.id, trig65, AlarmIncidentEvent.fireIdFor(quick65.id, trig65)
            ).second
            assertEquals(QuickBoundedLateOutputStore.State.OS_SCHEDULED, rec65?.state)
        }

    @Test
    fun t10_concurrentSynchronizedProcessStartAndMyPackageReplaced_andSessionMismatchUnchanged(): Unit =
        runBlocking {
            // Part A: Synchronized concurrent PROCESS_START & MY_PACKAGE_REPLACED workers at contention point
            val trig = baseWallMs - 120_000L
            val quick = insertQuickAlarm(id = 7204L, triggerEpochMs = trig)
            val fireId = AlarmIncidentEvent.fireIdFor(quick.id, trig)

            var osScheduleCalls = 0
            val firstEnteredSchedule = CompletableDeferred<Unit>()
            val allowFirstToFinish = CompletableDeferred<Unit>()
            AlarmScheduler.testWakeCheckRefireOsScheduleOverride = { _, _, _ ->
                osScheduleCalls++
                if (!firstEnteredSchedule.isCompleted) {
                    firstEnteredSchedule.complete(Unit)
                    runBlocking {
                        withTimeout(3000L) { allowFirstToFinish.await() }
                    }
                }
                true
            }

            val wProcess = buildBootWorker(sourceAction = BootRescheduleWorker.ACTION_PROCESS_START)
            val wPkgReplaced = buildBootWorker(sourceAction = Intent.ACTION_MY_PACKAGE_REPLACED)

            val job1 = this@runBlocking.async(kotlinx.coroutines.Dispatchers.Default) { wProcess.doWork() }
            withTimeout(3000L) { firstEnteredSchedule.await() }
            val job2 = this@runBlocking.async(kotlinx.coroutines.Dispatchers.Default) { wPkgReplaced.doWork() }
            delay(150L)
            allowFirstToFinish.complete(Unit)

            val r1 = job1.await()
            val r2 = job2.await()
            AlarmScheduler.testWakeCheckRefireOsScheduleOverride = null

            assertEquals(ListenableWorker.Result.success(), r1)
            assertEquals(ListenableWorker.Result.success(), r2)
            assertEquals("Concurrent synchronized workers MUST invoke scheduleWakeCheckRefireExactAlarm at most ONCE", 1, osScheduleCalls)
            assertEquals(1, sessionRepository.getNonCompletedSessionsDesc().size)
            assertEquals(
                QuickBoundedLateOutputStore.State.OS_SCHEDULED,
                QuickBoundedLateOutputStore.findMatchingRecord(context, quick.id, trig, fireId).second?.state
            )

            // Part B: Incompatible Unchanged when sessionId/sessionVersion mismatches does not overwrite record
            val matched = QuickBoundedLateOutputStore.findMatchingRecord(context, quick.id, trig, fireId).second!!
            val mismatchPending = QuickBoundedLateOutputStore.markPendingOsSchedule(
                context = context,
                alarmId = quick.id,
                triggerEpochMs = trig,
                fireId = fireId,
                sessionId = "different-session",
                sessionVersion = 999L,
                entrySource = "MISMATCH",
                nowWallMs = baseWallMs + 50L
            )
            assertTrue(mismatchPending is QuickBoundedLateOutputStore.MutationResult.Unchanged)
            val afterMismatch = QuickBoundedLateOutputStore.findMatchingRecord(context, quick.id, trig, fireId).second!!
            assertEquals(matched.sessionId, afterMismatch.sessionId)
            assertEquals(matched.sessionVersion, afterMismatch.sessionVersion)
        }
}
