package com.sysadmindoc.alarmclock.service

import android.Manifest
import android.app.AlarmManager
import android.app.Application
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.sysadmindoc.alarmclock.AlarmClockApp
import com.sysadmindoc.alarmclock.data.backup.RestoreJournalCoordinator
import com.sysadmindoc.alarmclock.data.local.AlarmDatabase
import com.sysadmindoc.alarmclock.data.local.entity.AlarmIncidentEvent
import com.sysadmindoc.alarmclock.data.local.entity.ScheduleAuthorityMeta
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.data.preferences.AppSettings
import com.sysadmindoc.alarmclock.data.preferences.PreferencesManager
import com.sysadmindoc.alarmclock.data.repository.AlarmIncidentRepository
import com.sysadmindoc.alarmclock.data.repository.AlarmRepository
import com.sysadmindoc.alarmclock.directboot.outputauthority.SharedOutputAuthorityGate
import com.sysadmindoc.alarmclock.domain.AlarmScheduler
import com.sysadmindoc.alarmclock.domain.NextAlarmCalculator
import com.sysadmindoc.alarmclock.domain.QuickAlarmScheduler
import com.sysadmindoc.alarmclock.receiver.AlarmReceiver
import com.sysadmindoc.alarmclock.receiver.ReceiverAlarmIncident
import com.sysadmindoc.alarmclock.receiver.outputAuthorityGateSeam
import com.sysadmindoc.alarmclock.receiver.testAlarmRepository
import com.sysadmindoc.alarmclock.receiver.testIncidentRepository
import com.sysadmindoc.alarmclock.receiver.testOnIncidentRecordedCompletion
import com.sysadmindoc.alarmclock.worker.FireWatchdogWorker
import com.sysadmindoc.alarmclock.worker.WakeConfirmOccurrenceStore
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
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
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AlarmGenerationFenceTest {

    private lateinit var context: Context
    private lateinit var app: Application
    private lateinit var db: AlarmDatabase
    private lateinit var repo: AlarmRepository
    private lateinit var incidentRepo: AlarmIncidentRepository
    private lateinit var preferencesManager: PreferencesManager
    private lateinit var gate: SharedOutputAuthorityGate

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        app = context.applicationContext as Application
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        ShadowAlarmManager.setCanScheduleExactAlarms(true)

        File(context.filesDir, RestoreJournalCoordinator.JOURNAL_FILENAME).delete()
        File(context.filesDir, "${RestoreJournalCoordinator.JOURNAL_FILENAME}.bak").delete()
        val deCtx = context.createDeviceProtectedStorageContext()
        deCtx.filesDir.listFiles()?.forEach { it.deleteRecursively() }

        AlarmService.activeAlarm.set(null)
        AlarmService.clearUiGuardsForTesting()
        AlarmServiceCallbackPolicy.defaultTracker.resetState()
        AlarmFullScreenFallback.clearForTesting()
        testAlarmRepository = null
        testIncidentRepository = null
        testOnIncidentRecordedCompletion = null
        outputAuthorityGateSeam = null
        com.sysadmindoc.alarmclock.worker.outputAuthorityGateSeam = null

        db = Room.inMemoryDatabaseBuilder(context, AlarmDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repo = AlarmRepository(db, db.alarmDao(), db.alarmGroupDao())
        incidentRepo = AlarmIncidentRepository(db.alarmIncidentEventDao(), context)
        preferencesManager = mockk(relaxed = true) {
            every { getCachedSettings() } returns AppSettings(repeatMissedAlarms = true)
            coEvery { getCurrentSettings() } returns AppSettings(repeatMissedAlarms = true)
            every { isSettingsLoaded } returns true
        }
        gate = SharedOutputAuthorityGate(
            bootCount = 10L,
            processSessionToken = "test-gen-fence"
        ).apply { isEnabled = false }

        (app as? AlarmClockApp)?.onTerminate()
        ShadowLooper.idleMainLooper()
        clearScheduledAlarms()
        context.getSystemService(NotificationManager::class.java).cancelAll()
        drainStartedIntents()
    }

    @After
    fun tearDown() {
        ShadowLooper.idleMainLooper()
        AlarmService.activeAlarm.set(null)
        AlarmService.clearUiGuardsForTesting()
        AlarmServiceCallbackPolicy.defaultTracker.resetState()
        AlarmFullScreenFallback.clearForTesting()
        testAlarmRepository = null
        testIncidentRepository = null
        testOnIncidentRecordedCompletion = null
        outputAuthorityGateSeam = null
        com.sysadmindoc.alarmclock.worker.outputAuthorityGateSeam = null
        clearScheduledAlarms()
        context.getSystemService(NotificationManager::class.java).cancelAll()
        drainStartedIntents()
        db.close()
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
        while (shadowApp.nextStartedActivity != null) {
            // drain
        }
        while (shadowApp.nextStartedService != null) {
            // drain
        }
    }

    private fun buildService(scheduler: AlarmScheduler = mockk(relaxed = true)): Pair<ServiceController<AlarmService>, AlarmService> {
        val controller = Robolectric.buildService(AlarmService::class.java)
        val svc = controller.create().get()
        svc.repository = repo
        svc.alarmScheduler = scheduler
        svc.alarmIncidentRepository = incidentRepo
        svc.preferencesManager = preferencesManager
        svc.outputAuthorityGate = gate
        svc.eventRepository = mockk(relaxed = true)
        svc.webhookService = mockk(relaxed = true)
        svc.wearNextAlarmBridge = mockk(relaxed = true)
        svc.dismissActionExecutor = mockk(relaxed = true)
        svc.weatherRepository = mockk(relaxed = true)
        svc.calendarRepository = mockk(relaxed = true)
        return controller to svc
    }

    private fun buildScheduler(calculator: NextAlarmCalculator = mockk(relaxed = true)): AlarmScheduler =
        AlarmScheduler(
            context = context,
            repository = repo,
            calculator = calculator,
            preferencesManager = preferencesManager,
            holidayRepository = mockk(relaxed = true),
            alarmIncidentRepository = incidentRepo,
            weatherRepository = mockk(relaxed = true)
        )

    private suspend fun awaitLatch(latch: CompletableDeferred<Unit>) {
        withTimeout(5_000L) {
            while (!latch.isCompleted) {
                ShadowLooper.idleMainLooper()
                delay(10L)
            }
        }
        ShadowLooper.idleMainLooper()
    }

    @Test
    fun t01_staleGeneration1Intent_againstDbGeneration2_isRejectedWithoutRinging() = runBlocking {
        val t1 = System.currentTimeMillis() + 60_000L
        val t2 = System.currentTimeMillis() + 120_000L
        repo.save(
            Alarm(
                id = 601L,
                hour = 7,
                minute = 0,
                label = "Gen2 Alarm",
                isEnabled = true,
                ringtoneUri = "silent",
                vibrationEnabled = false,
                generation = 2,
                nextTriggerTime = t2
            )
        )

        val (controller, service) = buildService()
        try {
            val latch = CompletableDeferred<Unit>()
            service.testStartAlarmCompletionLatch = latch
            val staleIntent = AlarmFireDismissContract.startServiceIntent(
                context = context,
                alarmId = 601L,
                scheduledAt = t1,
                fireId = AlarmFireDismissContract.fireId(601L, t1)
            ).apply {
                putExtra(FireWatchdogWorker.KEY_EXPECTED_GENERATION, 1)
            }

            service.onStartCommand(staleIntent, 0, 1)
            awaitLatch(latch)

            assertFalse("T01: Stale gen=1 MUST NOT start audio", service.testAudioStarted.get())
            assertFalse("T01: Stale gen=1 MUST NOT start vibration", service.testVibrationStarted.get())
            assertNull("T01: Stale gen=1 MUST NOT leave activeAlarm", AlarmService.activeAlarm.get())
            assertTrue("T01: Idle service MUST stopSelf after stale rejection", shadowOf(service).isStoppedBySelf)

            val incidents = incidentRepo.getRecent(20)
            assertFalse(
                "T01: Stale gen=1 MUST NOT post ALARM_NOTIFICATION_POSTED",
                incidents.any { it.alarmId == 601L && it.reasonCode == "ALARM_NOTIFICATION_POSTED" }
            )
            assertTrue(
                "T01: Expected STALE_FIRE_REJECTED_STALE_GENERATION incident",
                incidents.any { it.alarmId == 601L && it.reasonCode == "STALE_FIRE_REJECTED_STALE_GENERATION" }
            )
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun t02_matchingGeneration2_schedulesExpectedGenerationExtraAndRingsNormally() = runBlocking {
        mockkStatic(WorkManager::class)
        val mockWm = mockk<WorkManager>(relaxed = true)
        every { WorkManager.getInstance(any<Context>()) } returns mockWm
        try {
            val t2 = System.currentTimeMillis() + 120_000L
            val alarmGen2 = Alarm(
                id = 602L,
                hour = 7,
                minute = 30,
                label = "Valid Gen2",
                isEnabled = true,
                ringtoneUri = "silent",
                vibrationEnabled = false,
                generation = 2,
                nextTriggerTime = t2
            )
            repo.save(alarmGen2)
            val calculator = mockk<NextAlarmCalculator>(relaxed = true) {
                every { calculate(any<Alarm>()) } returns t2
                every { calculate(any<Alarm>(), any()) } returns t2
            }
            val scheduler = buildScheduler(calculator)
            val outcome = scheduler.scheduleAt(alarmGen2, t2, requestWidgetUpdate = false)
            assertTrue("T02: scheduleAt must succeed", outcome.isArmed)

            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            @Suppress("DEPRECATION")
            val scheduledAlarm = shadowOf(am).scheduledAlarms.single()
            @Suppress("DEPRECATION")
            val piIntent = shadowOf(scheduledAlarm.operation).savedIntent
            assertEquals(
                "T02: Armed Normal OS PI MUST carry expected_generation=2",
                2,
                piIntent.getIntExtra(AlarmScheduler.EXTRA_EXPECTED_GENERATION, 0)
            )

            val (controller, service) = buildService(scheduler)
            try {
                val latch = CompletableDeferred<Unit>()
                service.testStartAlarmCompletionLatch = latch
                val startIntent = AlarmFireDismissContract.startServiceIntent(
                    context = context,
                    alarmId = 602L,
                    scheduledAt = t2,
                    fireId = AlarmFireDismissContract.fireId(602L, t2)
                ).apply {
                    putExtra(FireWatchdogWorker.KEY_EXPECTED_GENERATION, 2)
                }

                service.onStartCommand(startIntent, 0, 1)
                awaitLatch(latch)

                assertTrue("T02: Valid gen=2 MUST start audio", service.testAudioStarted.get())
                assertEquals(602L, AlarmService.activeAlarm.get()?.alarmId)
                assertEquals("FIRING", AlarmService.activeAlarm.get()?.state)
                assertFalse("T02: Valid gen=2 MUST stay alive", shadowOf(service).isStoppedBySelf)
                assertNotNull("T02: Valid gen=2 MUST keep foreground notification", shadowOf(service).lastForegroundNotification)

                val incidents = incidentRepo.getRecent(20)
                assertTrue(
                    "T02: Valid gen=2 MUST post ALARM_NOTIFICATION_POSTED",
                    incidents.any { it.alarmId == 602L && it.reasonCode == "ALARM_NOTIFICATION_POSTED" }
                )
            } finally {
                controller.destroy()
            }
        } finally {
            unmockkStatic(WorkManager::class)
        }
    }

    @Test
    fun t03_whileGeneration2IsFiring_staleGeneration1StartPreservesAudioFgsSessionAndNotification() = runBlocking {
        val now = System.currentTimeMillis()
        val t2 = now + 60_000L
        val t1Late = now + 180_000L // T1 > T2 triggers ADMIT_NEW in AlarmServiceAdmissionPolicy!
        val fireId2 = AlarmFireDismissContract.fireId(603L, t2)
        val fireId1 = AlarmFireDismissContract.fireId(603L, t1Late)

        repo.save(
            Alarm(
                id = 603L,
                hour = 7,
                minute = 0,
                label = "Active Gen2",
                isEnabled = true,
                ringtoneUri = "silent",
                vibrationEnabled = false,
                generation = 2,
                nextTriggerTime = t2
            )
        )

        val (controller, service) = buildService()
        try {
            val startLatch2 = CompletableDeferred<Unit>()
            service.testStartAlarmCompletionLatch = startLatch2
            val validGen2Intent = AlarmFireDismissContract.startServiceIntent(
                context = context,
                alarmId = 603L,
                scheduledAt = t2,
                fireId = fireId2
            ).apply {
                putExtra(FireWatchdogWorker.KEY_EXPECTED_GENERATION, 2)
            }
            service.onStartCommand(validGen2Intent, 0, 1)
            awaitLatch(startLatch2)

            assertTrue("Precondition: gen=2 audio started", service.testAudioStarted.get())
            val activeNotifBefore = shadowOf(service).lastForegroundNotification
            assertNotNull("Precondition: gen=2 FGS notification present", activeNotifBefore)
            assertEquals(AlarmGeneration(603L, t2, fireId2), service.currentGeneration())

            // Case A: Stale gen=1 arrives with T1 > T2 (which AlarmServiceAdmissionPolicy classifies as ADMIT_NEW)
            val staleLatch = CompletableDeferred<Unit>()
            service.testStartAlarmCompletionLatch = staleLatch
            val staleGen1Intent = AlarmFireDismissContract.startServiceIntent(
                context = context,
                alarmId = 603L,
                scheduledAt = t1Late,
                fireId = fireId1
            ).apply {
                putExtra(FireWatchdogWorker.KEY_EXPECTED_GENERATION, 1)
            }
            service.onStartCommand(staleGen1Intent, 0, 2)
            awaitLatch(staleLatch)

            assertTrue("T03-A: gen=2 audio MUST remain active", service.testAudioStarted.get())
            assertFalse("T03-A: FGS MUST NOT call stopSelf()", shadowOf(service).isStoppedBySelf)
            assertEquals("T03-A: currentGeneration MUST stay gen=2", AlarmGeneration(603L, t2, fireId2), service.currentGeneration())
            val snapshotAfterA = AlarmService.activeAlarm.get()
            assertNotNull("T03-A: activeAlarm session MUST remain present", snapshotAfterA)
            assertEquals(t2, snapshotAfterA?.scheduledAt)
            assertEquals(fireId2, snapshotAfterA?.fireId)
            assertEquals("FIRING", snapshotAfterA?.state)
            val notifAfterA = shadowOf(service).lastForegroundNotification
            assertNotNull("T03-A: foreground notification MUST remain present", notifAfterA)
            assertEquals(
                t2,
                shadowOf(notifAfterA!!.fullScreenIntent).savedIntent.getLongExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, -1L)
            )

            // Case B: Stale gen=1 arrives with identical (alarmId, t2, fireId2)
            val sameSlotStaleGen1Intent = AlarmFireDismissContract.startServiceIntent(
                context = context,
                alarmId = 603L,
                scheduledAt = t2,
                fireId = fireId2
            ).apply {
                putExtra(FireWatchdogWorker.KEY_EXPECTED_GENERATION, 1)
            }
            service.onStartCommand(sameSlotStaleGen1Intent, 0, 3)
            ShadowLooper.idleMainLooper()

            assertTrue("T03-B: gen=2 audio MUST remain active", service.testAudioStarted.get())
            assertFalse("T03-B: FGS MUST NOT call stopSelf()", shadowOf(service).isStoppedBySelf)
            assertEquals(AlarmGeneration(603L, t2, fireId2), service.currentGeneration())
            assertEquals(fireId2, AlarmService.activeAlarm.get()?.fireId)

            val incidents = incidentRepo.getRecent(30)
            assertTrue(
                "T03: Stale gen=1 rejection incident MUST be recorded",
                incidents.any {
                    it.alarmId == 603L &&
                        it.fireId == fireId1 &&
                        it.reasonCode == "STALE_FIRE_REJECTED_STALE_GENERATION"
                }
            )
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun t04_fireWatchdogWorkerPropagatesExpectedGenerationAndRestoreEpoch_rejectingPostDbCheckToctouChange() = runBlocking {
        val scheduledAt = System.currentTimeMillis() - 120_000L

        // Part A: generation bumped 1 -> 2 AFTER FireWatchdogWorker DB check, BEFORE AlarmService runs
        db.scheduleAuthorityDao().insertMeta(ScheduleAuthorityMeta(1, restoreEpoch = 3L, bootstrapState = "COMPLETED"))
        val alarmGen1 = Alarm(
            id = 604L,
            hour = 7,
            minute = 0,
            label = "Watchdog TOCTOU Gen",
            isEnabled = true,
            ringtoneUri = "silent",
            vibrationEnabled = false,
            generation = 1,
            nextTriggerTime = scheduledAt
        )
        repo.save(alarmGen1)

        val capturedIntents = mutableListOf<Intent>()
        val toctouCtx = object : ContextWrapper(context) {
            override fun startForegroundService(service: Intent?): ComponentName? {
                if (service != null) {
                    capturedIntents += Intent(service)
                    // Simulate user edit bumping DB generation 1 -> 2 right after worker DB read!
                    runBlocking {
                        repo.save(alarmGen1.copy(minute = 5, isEnabled = true))
                    }
                }
                return ComponentName(packageName, AlarmService::class.java.name)
            }
        }

        val wp = mockk<WorkerParameters>(relaxed = true)
        every { wp.inputData } returns workDataOf(
            FireWatchdogWorker.KEY_ALARM_ID to 604L,
            FireWatchdogWorker.KEY_SCHEDULED_AT to scheduledAt,
            FireWatchdogWorker.KEY_EXPECTED_GENERATION to 1,
            FireWatchdogWorker.KEY_EXPECTED_RESTORE_EPOCH to 3L
        )
        val worker = FireWatchdogWorker(toctouCtx, wp, repo, preferencesManager, incidentRepo)
        assertEquals(ListenableWorker.Result.success(), worker.doWork())
        assertEquals(1, capturedIntents.size)

        val watchdogStartIntent = capturedIntents.single()
        assertEquals(
            "T04: FireWatchdogWorker MUST propagate expected_generation to AlarmService",
            1,
            watchdogStartIntent.getIntExtra(FireWatchdogWorker.KEY_EXPECTED_GENERATION, 0)
        )
        assertEquals(
            "T04: FireWatchdogWorker MUST propagate restore_epoch to AlarmService",
            3L,
            watchdogStartIntent.getLongExtra(AlarmScheduler.EXTRA_RESTORE_EPOCH, 0L)
        )

        val (ctrlA, svcA) = buildService()
        try {
            val latchA = CompletableDeferred<Unit>()
            svcA.testStartAlarmCompletionLatch = latchA
            svcA.onStartCommand(watchdogStartIntent, 0, 1)
            awaitLatch(latchA)

            assertFalse("T04-A: Post-worker TOCTOU gen bump MUST block audio", svcA.testAudioStarted.get())
            assertTrue("T04-A: Idle service MUST stopSelf", shadowOf(svcA).isStoppedBySelf)
            assertTrue(
                "T04-A: Expected STALE_FIRE_REJECTED_STALE_GENERATION",
                incidentRepo.getRecent(20).any {
                    it.alarmId == 604L && it.reasonCode == "STALE_FIRE_REJECTED_STALE_GENERATION"
                }
            )
        } finally {
            ctrlA.destroy()
        }

        // Part B: restoreEpoch bumped 3 -> 4 AFTER FireWatchdogWorker DB check, BEFORE AlarmService runs
        val alarmEpoch = Alarm(
            id = 6041L,
            hour = 7,
            minute = 10,
            label = "Watchdog TOCTOU Epoch",
            isEnabled = true,
            ringtoneUri = "silent",
            vibrationEnabled = false,
            generation = 1,
            nextTriggerTime = scheduledAt
        )
        repo.save(alarmEpoch)
        val capturedEpochIntents = mutableListOf<Intent>()
        val epochToctouCtx = object : ContextWrapper(context) {
            override fun startForegroundService(service: Intent?): ComponentName? {
                if (service != null) {
                    capturedEpochIntents += Intent(service)
                    runBlocking {
                        db.scheduleAuthorityDao().insertMeta(
                            ScheduleAuthorityMeta(1, restoreEpoch = 4L, bootstrapState = "COMPLETED")
                        )
                    }
                }
                return ComponentName(packageName, AlarmService::class.java.name)
            }
        }
        val wpB = mockk<WorkerParameters>(relaxed = true)
        every { wpB.inputData } returns workDataOf(
            FireWatchdogWorker.KEY_ALARM_ID to 6041L,
            FireWatchdogWorker.KEY_SCHEDULED_AT to scheduledAt,
            FireWatchdogWorker.KEY_EXPECTED_GENERATION to 1,
            FireWatchdogWorker.KEY_EXPECTED_RESTORE_EPOCH to 3L
        )
        val workerB = FireWatchdogWorker(epochToctouCtx, wpB, repo, preferencesManager, incidentRepo)
        assertEquals(ListenableWorker.Result.success(), workerB.doWork())

        val (ctrlB, svcB) = buildService()
        try {
            val latchB = CompletableDeferred<Unit>()
            svcB.testStartAlarmCompletionLatch = latchB
            svcB.onStartCommand(capturedEpochIntents.single(), 0, 1)
            awaitLatch(latchB)

            assertFalse("T04-B: Post-worker TOCTOU restoreEpoch bump MUST block audio", svcB.testAudioStarted.get())
            assertTrue(
                "T04-B: Expected STALE_FIRE_REJECTED_STALE_RESTORE_EPOCH",
                incidentRepo.getRecent(20).any {
                    it.alarmId == 6041L && it.reasonCode == "STALE_FIRE_REJECTED_STALE_RESTORE_EPOCH"
                }
            )
        } finally {
            ctrlB.destroy()
        }
    }

    @Test
    fun t05_alarmReceiverNormalAndFallbackPathsEnforceSameGenerationFence() = runBlocking {
        val t1 = System.currentTimeMillis() + 60_000L
        val t2 = System.currentTimeMillis() + 120_000L

        // 1. Normal AlarmReceiver -> AlarmService path
        repo.save(
            Alarm(
                id = 605L,
                hour = 8,
                minute = 0,
                label = "Receiver Normal Gen2",
                isEnabled = true,
                ringtoneUri = "silent",
                vibrationEnabled = false,
                generation = 2,
                nextTriggerTime = t2
            )
        )
        val capturedServices = mutableListOf<Intent>()
        val capturingCtx = object : ContextWrapper(context) {
            override fun startForegroundService(service: Intent?): ComponentName? {
                if (service != null) capturedServices += Intent(service)
                return ComponentName(packageName, AlarmService::class.java.name)
            }
        }
        val broadcastGen1 = Intent(context, AlarmReceiver::class.java).apply {
            action = "com.sysadmindoc.alarmclock.ALARM_FIRE"
            putExtra(AlarmScheduler.EXTRA_ALARM_ID, 605L)
            putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, t1)
            putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, AlarmFireDismissContract.fireId(605L, t1))
            putExtra(AlarmScheduler.EXTRA_QUICK_ALARM, false)
            putExtra(FireWatchdogWorker.KEY_EXPECTED_GENERATION, 1)
        }
        AlarmReceiver().onReceive(capturingCtx, broadcastGen1)
        assertEquals(1, capturedServices.size)
        val forwardedIntent = capturedServices.single()
        assertEquals(
            "T05: AlarmReceiver MUST forward expected_generation to serviceIntent",
            1,
            forwardedIntent.getIntExtra(FireWatchdogWorker.KEY_EXPECTED_GENERATION, 0)
        )

        val (ctrl, svc) = buildService()
        try {
            val latch = CompletableDeferred<Unit>()
            svc.testStartAlarmCompletionLatch = latch
            svc.onStartCommand(forwardedIntent, 0, 1)
            awaitLatch(latch)
            assertFalse("T05: Normal receiver path MUST reject gen=1 against DB gen=2", svc.testAudioStarted.get())
            assertTrue(
                incidentRepo.getRecent(20).any {
                    it.alarmId == 605L && it.reasonCode == "STALE_FIRE_REJECTED_STALE_GENERATION"
                }
            )
        } finally {
            ctrl.destroy()
        }

        // 2. Fallback AlarmReceiver path (startForegroundService throws)
        testAlarmRepository = repo
        testIncidentRepository = incidentRepo
        val fallbackLatch = CompletableDeferred<List<ReceiverAlarmIncident>>()
        testOnIncidentRecordedCompletion = { events ->
            if (!fallbackLatch.isCompleted) fallbackLatch.complete(events)
        }

        val throwingCtx = object : ContextWrapper(context) {
            override fun startForegroundService(service: Intent?): ComponentName? {
                throw IllegalStateException("FGS restricted")
            }
        }
        val nm = context.getSystemService(NotificationManager::class.java)
        val tFallbackStale = t1 + 1_000L
        val broadcastFallbackStale = Intent(context, AlarmReceiver::class.java).apply {
            action = "com.sysadmindoc.alarmclock.ALARM_FIRE"
            putExtra(AlarmScheduler.EXTRA_ALARM_ID, 605L)
            putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, tFallbackStale)
            putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, AlarmFireDismissContract.fireId(605L, tFallbackStale))
            putExtra(AlarmScheduler.EXTRA_QUICK_ALARM, false)
            putExtra(FireWatchdogWorker.KEY_EXPECTED_GENERATION, 1)
        }
        AlarmReceiver().onReceive(throwingCtx, broadcastFallbackStale)
        val fallbackEvents = withTimeout(5_000L) { fallbackLatch.await() }
        assertTrue(
            "T05: Fallback path MUST reject stale generation with STALE_FIRE_REJECTED_STALE_GENERATION",
            fallbackEvents.any { it.reasonCode == "STALE_FIRE_REJECTED_STALE_GENERATION" }
        )
        assertFalse(
            "T05: Fallback path MUST NOT post notification on generation mismatch",
            fallbackEvents.any { it.reasonCode == "ALARM_NOTIFICATION_POSTED" }
        )
        assertEquals(0, nm.activeNotifications.size)

        // 3. Positive control fallback: matching generation=1 posts fallback notification
        repo.save(
            Alarm(
                id = 6051L,
                hour = 8,
                minute = 15,
                label = "Receiver Fallback Valid Gen1",
                isEnabled = true,
                generation = 1,
                nextTriggerTime = t1
            )
        )
        val validFallbackLatch = CompletableDeferred<List<ReceiverAlarmIncident>>()
        testOnIncidentRecordedCompletion = { events ->
            if (!validFallbackLatch.isCompleted) validFallbackLatch.complete(events)
        }
        val broadcastFallbackValid = Intent(context, AlarmReceiver::class.java).apply {
            action = "com.sysadmindoc.alarmclock.ALARM_FIRE"
            putExtra(AlarmScheduler.EXTRA_ALARM_ID, 6051L)
            putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, t1)
            putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, AlarmFireDismissContract.fireId(6051L, t1))
            putExtra(AlarmScheduler.EXTRA_QUICK_ALARM, false)
            putExtra(FireWatchdogWorker.KEY_EXPECTED_GENERATION, 1)
        }
        AlarmReceiver().onReceive(throwingCtx, broadcastFallbackValid)
        val validEvents = withTimeout(5_000L) { validFallbackLatch.await() }
        assertTrue(
            "T05: Matching gen=1 fallback MUST post ALARM_NOTIFICATION_POSTED",
            validEvents.any { it.reasonCode == "ALARM_NOTIFICATION_POSTED" }
        )
    }

    @Test
    fun t06_legacyIntentWithoutExpectedGenerationMaintainsBackwardsCompatibility() = runBlocking {
        val scheduledAt = System.currentTimeMillis() + 60_000L
        repo.save(
            Alarm(
                id = 606L,
                hour = 9,
                minute = 0,
                label = "Legacy Compatibility",
                isEnabled = true,
                ringtoneUri = "silent",
                vibrationEnabled = false,
                generation = 3,
                nextTriggerTime = scheduledAt
            )
        )

        val (controller, service) = buildService()
        try {
            val latch = CompletableDeferred<Unit>()
            service.testStartAlarmCompletionLatch = latch
            val legacyIntent = AlarmFireDismissContract.startServiceIntent(
                context = context,
                alarmId = 606L,
                scheduledAt = scheduledAt,
                fireId = AlarmFireDismissContract.fireId(606L, scheduledAt)
            )
            assertFalse(
                "T06: Legacy startServiceIntent without expectedGeneration omits extra",
                legacyIntent.hasExtra(FireWatchdogWorker.KEY_EXPECTED_GENERATION)
            )

            service.onStartCommand(legacyIntent, 0, 1)
            awaitLatch(latch)

            assertTrue("T06: Legacy intent without extra MUST ring normally", service.testAudioStarted.get())
            assertFalse(shadowOf(service).isStoppedBySelf)
            val incidents = incidentRepo.getRecent(20)
            assertTrue(incidents.any { it.alarmId == 606L && it.reasonCode == "ALARM_NOTIFICATION_POSTED" })
            assertFalse(incidents.any { it.alarmId == 606L && it.reasonCode == "STALE_FIRE_REJECTED_STALE_GENERATION" })
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun t07_quickAlarmAndWakeConfirmMaintainExistingBehavior() = runBlocking {
        val now = System.currentTimeMillis()
        val quickAt = now + 60_000L
        val quickAlarm = Alarm(
            id = 607L,
            hour = 10,
            minute = 0,
            label = "Quick Timer",
            isEnabled = true,
            ringtoneUri = "silent",
            vibrationEnabled = false,
            kind = Alarm.KIND_QUICK,
            quickTriggerEpochMs = quickAt,
            generation = 2
        )
        repo.save(quickAlarm)
        val quickScheduler = QuickAlarmScheduler(context, repo)
        assertTrue(quickScheduler.scheduleQuickAlarm(quickAlarm).isArmed)
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val quickPiIntent = shadowOf(shadowOf(am).scheduledAlarms.single().operation).savedIntent
        assertFalse(
            "T07: Quick Alarm PI must not carry expected_generation",
            quickPiIntent.hasExtra(FireWatchdogWorker.KEY_EXPECTED_GENERATION)
        )

        val (ctrlQuick, svcQuick) = buildService()
        try {
            val latchQuick = CompletableDeferred<Unit>()
            svcQuick.testStartAlarmCompletionLatch = latchQuick
            // Even if an unexpected generation extra were present, Quick alarm is exempt (!alarm.isQuickAlarm)
            val quickStart = AlarmFireDismissContract.startServiceIntent(
                context = context,
                alarmId = 607L,
                scheduledAt = quickAt,
                fireId = AlarmFireDismissContract.fireId(607L, quickAt),
                isQuickAlarm = true
            ).apply {
                putExtra(FireWatchdogWorker.KEY_EXPECTED_GENERATION, 1)
            }
            svcQuick.onStartCommand(quickStart, 0, 1)
            awaitLatch(latchQuick)
            assertTrue("T07: Quick alarm MUST ring normally", svcQuick.testAudioStarted.get())
            assertFalse(shadowOf(svcQuick).isStoppedBySelf)
        } finally {
            ctrlQuick.destroy()
        }

        // WakeConfirm refire (> 0) for disabled one-shot alarm with authorized lineage
        val wcAt = now - 30_000L
        val wcFireId = AlarmFireDismissContract.fireId(6071L, wcAt)
        repo.save(
            Alarm(
                id = 6071L,
                hour = 10,
                minute = 15,
                label = "WakeConfirm OneShot",
                isEnabled = false,
                ringtoneUri = "silent",
                vibrationEnabled = false,
                generation = 2,
                nextTriggerTime = 0L
            )
        )
        val lineageRes = WakeConfirmOccurrenceStore.commitDismissLineage(
            context = context,
            alarmId = 6071L,
            scheduledAt = wcAt,
            fireId = wcFireId,
            refireCount = 0,
            wakeConfirmEnabled = true,
            isRecurringSchedule = false
        ) as WakeConfirmOccurrenceStore.CommitResult.Committed
        WakeConfirmOccurrenceStore.consumeRefireStep(
            context = context,
            alarmId = 6071L,
            scheduledAt = wcAt,
            currentRefireCount = 0,
            workerStepToken = lineageRes.record.stepToken
        )

        val (ctrlWc, svcWc) = buildService()
        try {
            val latchWc = CompletableDeferred<Unit>()
            svcWc.testStartAlarmCompletionLatch = latchWc
            val wcStart = AlarmFireDismissContract.startServiceIntent(
                context = context,
                alarmId = 6071L,
                scheduledAt = wcAt,
                fireId = wcFireId
            ).apply {
                putExtra(AlarmService.EXTRA_WAKE_CONFIRM_REFIRE_COUNT, 1)
                putExtra(FireWatchdogWorker.KEY_EXPECTED_GENERATION, 1)
            }
            svcWc.onStartCommand(wcStart, 0, 1)
            awaitLatch(latchWc)
            assertTrue("T07: WakeConfirm refire MUST ring normally", svcWc.testAudioStarted.get())
            assertFalse(shadowOf(svcWc).isStoppedBySelf)
        } finally {
            WakeConfirmOccurrenceStore.cancelAllForAlarm(context, 6071L)
            ctrlWc.destroy()
        }
    }

    @Test
    fun t08_flagUpdateCurrentAliasOverwritesOsPendingIntentExtras_whileFrozenBroadcastRemainsFenced() = runBlocking {
        mockkStatic(WorkManager::class)
        val mockWm = mockk<WorkManager>(relaxed = true)
        every { WorkManager.getInstance(any<Context>()) } returns mockWm
        try {
            val now = System.currentTimeMillis()
            val t1 = now + 60_000L
            val t2 = now + 120_000L
            val calculator = mockk<NextAlarmCalculator>(relaxed = true)
            val scheduler = buildScheduler(calculator)
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager

            // Schedule gen=1 at T1
            val alarmGen1 = Alarm(
                id = 608L,
                hour = 7,
                minute = 0,
                label = "Alias Risk",
                isEnabled = true,
                ringtoneUri = "silent",
                vibrationEnabled = false,
                generation = 1,
                nextTriggerTime = t1
            )
            repo.save(alarmGen1)
            assertTrue(scheduler.scheduleAt(alarmGen1, t1, requestWidgetUpdate = false).isArmed)
            val pi1 = shadowOf(am).scheduledAlarms.single().operation
            val frozenDispatchedIntent = Intent(shadowOf(pi1).savedIntent)
            assertEquals(1, frozenDispatchedIntent.getIntExtra(FireWatchdogWorker.KEY_EXPECTED_GENERATION, 0))
            assertEquals(t1, frozenDispatchedIntent.getLongExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, 0L))

            // Edit alarm -> generation bumps 1 -> 2, schedule at T2
            repo.save(alarmGen1.copy(minute = 5, isEnabled = true))
            val alarmGen2 = repo.getById(608L)!!
            assertEquals(2, alarmGen2.generation)
            assertTrue(scheduler.scheduleAt(alarmGen2, t2, requestWidgetUpdate = false).isArmed)
            val pi2 = shadowOf(am).scheduledAlarms.single().operation

            // Residual risk proof: FLAG_UPDATE_CURRENT on (data=null, requestCode=608) aliases and mutates PI extras in place
            assertSame("T08 residual risk: Same PendingIntent slot reused", pi1, pi2)
            assertEquals(
                "T08 residual risk: OS PI extras overwritten in-place to generation=2",
                2,
                shadowOf(pi1).savedIntent.getIntExtra(FireWatchdogWorker.KEY_EXPECTED_GENERATION, 0)
            )
            assertEquals(t2, shadowOf(pi1).savedIntent.getLongExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, 0L))

            // Meanwhile, an already-dispatched frozen broadcast (carrying gen=1) is still fenced by AlarmService!
            val captured = mutableListOf<Intent>()
            val capturingCtx = object : ContextWrapper(context) {
                override fun startForegroundService(service: Intent?): ComponentName? {
                    if (service != null) captured += Intent(service)
                    return ComponentName(packageName, AlarmService::class.java.name)
                }
            }
            AlarmReceiver().onReceive(capturingCtx, frozenDispatchedIntent)
            val (ctrl, svc) = buildService(scheduler)
            try {
                val latch = CompletableDeferred<Unit>()
                svc.testStartAlarmCompletionLatch = latch
                svc.onStartCommand(captured.single(), 0, 1)
                awaitLatch(latch)
                assertFalse("T08: Frozen dispatched gen=1 snapshot MUST still be rejected", svc.testAudioStarted.get())
                assertTrue(
                    incidentRepo.getRecent(20).any {
                        it.alarmId == 608L && it.reasonCode == "STALE_FIRE_REJECTED_STALE_GENERATION"
                    }
                )
            } finally {
                ctrl.destroy()
            }
        } finally {
            unmockkStatic(WorkManager::class)
        }
    }

    @Test
    fun t09_generationMismatchRejectionDoesNotCancelNewOsScheduleOrPendingIntent() = runBlocking {
        mockkStatic(WorkManager::class)
        val mockWm = mockk<WorkManager>(relaxed = true)
        every { WorkManager.getInstance(any<Context>()) } returns mockWm
        try {
            val now = System.currentTimeMillis()
            val t1 = now + 60_000L
            val t2 = now + 180_000L
            val alarmGen2 = Alarm(
                id = 609L,
                hour = 7,
                minute = 45,
                label = "Preserved Gen2 OS PI",
                isEnabled = true,
                ringtoneUri = "silent",
                vibrationEnabled = false,
                generation = 2,
                nextTriggerTime = t2
            )
            repo.save(alarmGen2)
            val scheduler = buildScheduler()
            assertTrue(scheduler.scheduleAt(alarmGen2, t2, requestWidgetUpdate = false).isArmed)

            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            assertEquals(1, shadowOf(am).scheduledAlarms.size)

            fun lookupGen2Pi(): PendingIntent? = PendingIntent.getBroadcast(
                context,
                609,
                Intent(context, AlarmReceiver::class.java).apply {
                    action = "com.sysadmindoc.alarmclock.ALARM_FIRE"
                },
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
            )
            assertNotNull("Precondition: OS PI must exist", lookupGen2Pi())

            // Reject stale gen=1 at AlarmService
            val (ctrl, svc) = buildService(scheduler)
            try {
                val latch = CompletableDeferred<Unit>()
                svc.testStartAlarmCompletionLatch = latch
                val staleStart = AlarmFireDismissContract.startServiceIntent(
                    context = context,
                    alarmId = 609L,
                    scheduledAt = t1,
                    fireId = AlarmFireDismissContract.fireId(609L, t1)
                ).apply {
                    putExtra(FireWatchdogWorker.KEY_EXPECTED_GENERATION, 1)
                }
                svc.onStartCommand(staleStart, 0, 1)
                awaitLatch(latch)
                assertFalse(svc.testAudioStarted.get())
            } finally {
                ctrl.destroy()
            }

            // Reject stale gen=1 at AlarmReceiver fallback
            testAlarmRepository = repo
            testIncidentRepository = incidentRepo
            val fallbackLatch = CompletableDeferred<List<ReceiverAlarmIncident>>()
            testOnIncidentRecordedCompletion = { events ->
                if (!fallbackLatch.isCompleted) fallbackLatch.complete(events)
            }
            val throwingCtx = object : ContextWrapper(context) {
                override fun startForegroundService(service: Intent?): ComponentName? {
                    throw IllegalStateException("FGS restricted")
                }
            }
            AlarmReceiver().onReceive(
                throwingCtx,
                Intent(context, AlarmReceiver::class.java).apply {
                    action = "com.sysadmindoc.alarmclock.ALARM_FIRE"
                    putExtra(AlarmScheduler.EXTRA_ALARM_ID, 609L)
                    putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, t1)
                    putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, AlarmFireDismissContract.fireId(609L, t1))
                    putExtra(AlarmScheduler.EXTRA_QUICK_ALARM, false)
                    putExtra(FireWatchdogWorker.KEY_EXPECTED_GENERATION, 1)
                }
            )
            withTimeout(5_000L) { fallbackLatch.await() }

            // Assert new OS schedule, PendingIntent, and DB row are completely untouched!
            assertEquals("T09: New OS schedule count MUST remain 1", 1, shadowOf(am).scheduledAlarms.size)
            val survivingPi = lookupGen2Pi()
            assertNotNull("T09: Gen=2 OS PendingIntent MUST NOT be cancelled", survivingPi)
            val survivingIntent = shadowOf(survivingPi).savedIntent
            assertEquals(t2, survivingIntent.getLongExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, 0L))
            assertEquals(2, survivingIntent.getIntExtra(FireWatchdogWorker.KEY_EXPECTED_GENERATION, 0))

            val dbAlarm = repo.getById(609L)!!
            assertTrue("T09: DB alarm MUST stay enabled", dbAlarm.isEnabled)
            assertEquals(2, dbAlarm.generation)
            assertEquals(t2, dbAlarm.nextTriggerTime)
        } finally {
            unmockkStatic(WorkManager::class)
        }
    }
}
