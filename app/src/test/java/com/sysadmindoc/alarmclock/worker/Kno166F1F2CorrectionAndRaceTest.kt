package com.sysadmindoc.alarmclock.worker

import android.app.AlarmManager
import android.app.Application
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.UserManager
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.Data
import androidx.work.ListenableWorker
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.sysadmindoc.alarmclock.data.local.AlarmDatabase
import com.sysadmindoc.alarmclock.data.local.entity.ScheduleAuthorityMeta
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.data.preferences.AppSettings
import com.sysadmindoc.alarmclock.data.preferences.PreferencesManager
import com.sysadmindoc.alarmclock.data.repository.AlarmIncidentRepository
import com.sysadmindoc.alarmclock.data.repository.AlarmRepository
import com.sysadmindoc.alarmclock.data.repository.HolidayRepository
import com.sysadmindoc.alarmclock.data.repository.WeatherRepository
import com.sysadmindoc.alarmclock.directboot.DirectBootAlarmCache
import com.sysadmindoc.alarmclock.directboot.DirectBootAlarmReceiver
import com.sysadmindoc.alarmclock.directboot.DirectBootAlarmService
import com.sysadmindoc.alarmclock.directboot.DirectBootServiceTestFixture
import com.sysadmindoc.alarmclock.domain.AlarmScheduler
import com.sysadmindoc.alarmclock.domain.NextAlarmCalculator
import com.sysadmindoc.alarmclock.domain.ProductionSchedulingRouteAuthority
import com.sysadmindoc.alarmclock.receiver.AlarmReceiver
import com.sysadmindoc.alarmclock.service.AlarmService
import com.sysadmindoc.alarmclock.service.BedtimeZenRuleManager
import com.sysadmindoc.alarmclock.widget.WidgetUpdater
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.spyk
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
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

/**
 * KNO-166 R2-OS2-F-D2 deterministic verification suite covering:
 * - Physical output proof separation (DeliveredConsumed / OutputUnknown / OutputStartFailed / ReadFailed / ActiveV1OutputSnapshot)
 * - Shared per-alarm lock + post-lock freshness barrier race proof between FireWatchdogWorker and AlarmScheduler
 * - Explicit typed DE ACK & OS cancel result handling (osCancel == false, PersistenceFailed, ConcurrentDrift, residual recovery)
 * - CancellationException propagation across DirectBootAlarmCache and AlarmScheduler
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class Kno166F1F2CorrectionAndRaceTest {

    private lateinit var context: Context
    private lateinit var db: AlarmDatabase
    private lateinit var repository: AlarmRepository
    private lateinit var calculator: NextAlarmCalculator
    private lateinit var preferencesManager: PreferencesManager
    private lateinit var holidayRepository: HolidayRepository
    private lateinit var incidentRepository: AlarmIncidentRepository
    private lateinit var weatherRepository: WeatherRepository
    private lateinit var workManager: WorkManager
    private var activeServiceController: ServiceController<DirectBootAlarmService>? = null

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        shadowOf(context as Application).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(context.getSystemService(UserManager::class.java)).setUserUnlocked(true)
        org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(true)

        db = Room.inMemoryDatabaseBuilder(context, AlarmDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        runBlocking {
            db.scheduleAuthorityDao().insertMeta(
                ScheduleAuthorityMeta(id = 1, restoreEpoch = 10L, bootstrapState = "INITIALIZED")
            )
        }

        repository = AlarmRepository(
            database = db,
            dao = db.alarmDao(),
            groupDao = db.alarmGroupDao()
        )
        calculator = mockk()
        preferencesManager = mockk(relaxed = true)
        holidayRepository = mockk()
        incidentRepository = AlarmIncidentRepository(db.alarmIncidentEventDao(), context)
        weatherRepository = mockk(relaxed = true)
        workManager = mockk(relaxed = true)

        mockkStatic(WorkManager::class)
        every { WorkManager.getInstance(any<Context>()) } returns workManager
        every { workManager.cancelUniqueWork(any()) } returns mockk(relaxed = true)
        every { workManager.enqueueUniqueWork(any(), any(), any<OneTimeWorkRequest>()) } returns mockk(relaxed = true)

        mockkObject(WidgetUpdater)
        every { WidgetUpdater.requestUpdate(any()) } just Runs

        mockkObject(BedtimeZenRuleManager)
        every { BedtimeZenRuleManager.syncRule(any(), any(), any()) } returns mockk(relaxed = true)

        coEvery { preferencesManager.getCurrentSettings() } returns AppSettings(repeatMissedAlarms = true)
        every { preferencesManager.getCachedSettings() } returns AppSettings(repeatMissedAlarms = true)
        coEvery { holidayRepository.isHoliday(any()) } returns false

        resetAllState()
        shadowOf(context as Application).clearStartedServices()
    }

    @After
    fun tearDown() {
        try {
            activeServiceController?.destroy()
        } catch (_: Throwable) {
        }
        activeServiceController = null
        resetAllState()
        unmockkAll()
        db.close()
    }

    private fun resetAllState() {
        beforeWatchdogSlotLockBarrierSeam = null
        outputAuthorityGateSeam = null
        roomReceiptCheckerSeam = null
        DirectBootAlarmCache.resetFiredMarkerSeamsForTesting()
        DirectBootAlarmService.clearActiveV1OutputSnapshotForTesting()
        WakeConfirmOccurrenceStore.resetSeamsForTesting()
        DirectBootAlarmCache.clear(context)
        context.createDeviceProtectedStorageContext()
            .getSharedPreferences("direct_boot_next_alarm", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        context.getSharedPreferences("alarm_scheduler_armed_slots", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    private fun createWatchdogWorker(
        alarmId: Long,
        scheduledAt: Long,
        expectedGeneration: Int = 1,
        expectedRestoreEpoch: Long = 10L
    ): FireWatchdogWorker {
        val wp = mockk<WorkerParameters>(relaxed = true)
        every { wp.inputData } returns workDataOf(
            FireWatchdogWorker.KEY_ALARM_ID to alarmId,
            FireWatchdogWorker.KEY_SCHEDULED_AT to scheduledAt,
            FireWatchdogWorker.KEY_EXPECTED_GENERATION to expectedGeneration,
            FireWatchdogWorker.KEY_EXPECTED_RESTORE_EPOCH to expectedRestoreEpoch
        )
        return FireWatchdogWorker(
            context = context,
            workerParams = wp,
            alarmRepository = repository,
            preferencesManager = preferencesManager,
            alarmIncidentRepository = incidentRepository
        )
    }

    private fun buildBootWorker(scheduler: AlarmScheduler, attempt: Int): BootRescheduleWorker {
        val wp = mockk<WorkerParameters>(relaxed = true)
        every { wp.inputData } returns Data.EMPTY
        every { wp.runAttemptCount } returns attempt
        return BootRescheduleWorker(
            context = context,
            workerParams = wp,
            alarmScheduler = scheduler,
            routeAuthority = ProductionSchedulingRouteAuthority()
        )
    }

    private fun buildScheduler(
        repo: AlarmRepository = repository,
        alarmManager: AlarmManager = spyk(context.getSystemService(Context.ALARM_SERVICE) as AlarmManager)
    ): AlarmScheduler = AlarmScheduler(
        context = context,
        repository = repo,
        calculator = calculator,
        preferencesManager = preferencesManager,
        holidayRepository = holidayRepository,
        alarmIncidentRepository = incidentRepository,
        weatherRepository = weatherRepository
    ).apply {
        testAlarmManager = alarmManager
    }

    // -------------------------------------------------------------------------
    // Policy & Evidence Semantics
    // -------------------------------------------------------------------------

    @Test
    fun `policy distinguishes BFU OutputUnknown ReadFailed ActiveOutput and OutputStartFailed`() {
        val scheduledAt = 1_000_000_000_000L
        val nowMs = scheduledAt + FireWatchdogPolicy.WATCHDOG_DELAY_MS

        assertEquals(
            FireWatchdogPolicy.Decision.SKIP_BFU_OUTPUT_UNKNOWN,
            FireWatchdogPolicy.decide(
                repeatMissedEnabled = true,
                alarmExists = true,
                isEnabled = true,
                deliveryCount = 0,
                scheduledAtMs = scheduledAt,
                nowMs = nowMs,
                bfuFiredEvidenceStatus = DirectBootAlarmCache.DirectBootV1FiredEvidenceStatus.OutputUnknown(
                    alarmId = 8L,
                    triggerTime = scheduledAt,
                    firedAt = scheduledAt + 10L,
                    detail = "OUTPUT_STATUS_UNKNOWN"
                ),
                bfuActiveOutputOwnsOccurrence = false
            )
        )

        assertEquals(
            FireWatchdogPolicy.Decision.SKIP_BFU_EVIDENCE_READ_FAILED,
            FireWatchdogPolicy.decide(
                repeatMissedEnabled = true,
                alarmExists = true,
                isEnabled = true,
                deliveryCount = 0,
                scheduledAtMs = scheduledAt,
                nowMs = nowMs,
                bfuFiredEvidenceStatus = DirectBootAlarmCache.DirectBootV1FiredEvidenceStatus.ReadFailed(
                    reason = "Simulated DE read failure"
                ),
                bfuActiveOutputOwnsOccurrence = false
            )
        )

        val rescueDecision = FireWatchdogPolicy.decide(
            repeatMissedEnabled = true,
            alarmExists = true,
            isEnabled = true,
            deliveryCount = 0,
            scheduledAtMs = scheduledAt,
            nowMs = nowMs,
            bfuFiredEvidenceStatus = DirectBootAlarmCache.DirectBootV1FiredEvidenceStatus.OutputStartFailed(
                alarmId = 8L,
                triggerTime = scheduledAt,
                firedAt = scheduledAt + 10L
            ),
            bfuActiveOutputOwnsOccurrence = false
        )
        assertEquals(FireWatchdogPolicy.Decision.REFIRE_AFTER_BFU_OUTPUT_FAILED, rescueDecision)
        assertTrue(rescueDecision.shouldRefire)

        assertEquals(
            FireWatchdogPolicy.Decision.SKIP_BFU_OUTPUT_ACTIVE,
            FireWatchdogPolicy.decide(
                repeatMissedEnabled = true,
                alarmExists = true,
                isEnabled = true,
                deliveryCount = 0,
                scheduledAtMs = scheduledAt,
                nowMs = nowMs,
                bfuFiredEvidenceStatus = DirectBootAlarmCache.DirectBootV1FiredEvidenceStatus.OutputStartFailed(
                    alarmId = 8L,
                    triggerTime = scheduledAt,
                    firedAt = scheduledAt + 10L
                ),
                bfuActiveOutputOwnsOccurrence = true
            )
        )
    }

    @Test
    fun `worker skips with SKIP_BFU_OUTPUT_ACTIVE when DirectBootAlarmService actively owns audio output`() = runBlocking {
        DirectBootServiceTestFixture.configureAudioAndVibrationEnvironment(context)
        val alarmId = 8L
        val scheduledAt = System.currentTimeMillis() - FireWatchdogPolicy.WATCHDOG_DELAY_MS
        db.alarmDao().insert(
            Alarm(
                id = alarmId,
                hour = 7,
                minute = 33,
                isEnabled = true,
                repeatDays = emptySet(),
                nextTriggerTime = scheduledAt,
                generation = 1,
                revision = 1
            )
        )

        val bfuStartIntent = Intent(context, DirectBootAlarmService::class.java).apply {
            action = DirectBootAlarmService.ACTION_START
            putExtra(DirectBootAlarmReceiver.EXTRA_ALARM_ID, alarmId)
            putExtra(DirectBootAlarmReceiver.EXTRA_TRIGGER_TIME, scheduledAt)
            putExtra(DirectBootAlarmReceiver.EXTRA_TIME_LABEL, "07:33")
            putExtra(DirectBootAlarmReceiver.EXTRA_PLAY_DEFAULT_SOUND, true)
            putExtra(DirectBootAlarmReceiver.EXTRA_VIBRATION_ENABLED, true)
        }
        activeServiceController = Robolectric.buildService(DirectBootAlarmService::class.java, bfuStartIntent)
            .create()
            .startCommand(0, 0)

        assertTrue(DirectBootAlarmService.isActivelyFiringV1Occurrence(alarmId, scheduledAt))
        val activeSnapshot = DirectBootAlarmService.getActiveV1OutputSnapshot()
        assertNotNull(activeSnapshot)
        assertTrue(activeSnapshot!!.isAudioPlaying || activeSnapshot.isVibrating)

        shadowOf(context as Application).clearStartedServices()
        val result = createWatchdogWorker(alarmId, scheduledAt).doWork()
        assertEquals(ListenableWorker.Result.success(), result)
        assertNull(shadowOf(context as Application).nextStartedService)
        assertTrue(
            incidentRepository.getRecent(20).any {
                it.reasonCode == FireWatchdogPolicy.Decision.SKIP_BFU_OUTPUT_ACTIVE.reasonCode
            }
        )
    }

    @Test
    fun `worker rescues with REFIRE_AFTER_BFU_OUTPUT_FAILED when BFU physical output failed`() = runBlocking {
        val alarmId = 8L
        val scheduledAt = System.currentTimeMillis() - FireWatchdogPolicy.WATCHDOG_DELAY_MS
        val firedAt = scheduledAt + 50L
        db.alarmDao().insert(
            Alarm(
                id = alarmId,
                hour = 7,
                minute = 33,
                isEnabled = true,
                repeatDays = emptySet(),
                nextTriggerTime = scheduledAt,
                generation = 1,
                revision = 1
            )
        )

        DirectBootAlarmCache.recordFired(context, alarmId, scheduledAt, firedAt)
        assertTrue(
            DirectBootAlarmCache.recordFiredOutputOutcome(
                context = context,
                alarmId = alarmId,
                triggerTime = scheduledAt,
                firedAt = firedAt,
                outputStatus = DirectBootAlarmCache.OUTPUT_START_FAILED
            )
        )
        assertFalse(DirectBootAlarmService.isActivelyFiringV1Occurrence(alarmId, scheduledAt))

        val result = createWatchdogWorker(alarmId, scheduledAt).doWork()
        assertEquals(ListenableWorker.Result.success(), result)
        val startedService = shadowOf(context as Application).nextStartedService
        assertNotNull(startedService)
        assertEquals(AlarmService::class.java.name, startedService?.component?.className)
        assertTrue(
            incidentRepository.getRecent(20).any {
                it.reasonCode == FireWatchdogPolicy.Decision.REFIRE_AFTER_BFU_OUTPUT_FAILED.reasonCode
            }
        )
    }

    @Test
    fun `worker fails closed with SKIP_BFU_OUTPUT_UNKNOWN when DE marker output status is OUTPUT_STATUS_UNKNOWN`() = runBlocking {
        val alarmId = 8L
        val scheduledAt = System.currentTimeMillis() - FireWatchdogPolicy.WATCHDOG_DELAY_MS
        db.alarmDao().insert(
            Alarm(
                id = alarmId,
                hour = 7,
                minute = 33,
                isEnabled = true,
                repeatDays = emptySet(),
                nextTriggerTime = scheduledAt,
                generation = 1,
                revision = 1
            )
        )
        // recordFired initializes fired_output_status = OUTPUT_STATUS_UNKNOWN
        DirectBootAlarmCache.recordFired(context, alarmId, scheduledAt, scheduledAt + 50L)

        val result = createWatchdogWorker(alarmId, scheduledAt).doWork()
        assertEquals(ListenableWorker.Result.success(), result)
        assertNull(shadowOf(context as Application).nextStartedService)
        assertTrue(
            incidentRepository.getRecent(20).any {
                it.reasonCode == FireWatchdogPolicy.Decision.SKIP_BFU_OUTPUT_UNKNOWN.reasonCode
            }
        )
    }

    @Test
    fun `worker fails closed with SKIP_BFU_EVIDENCE_READ_FAILED when DE prefs read throws`() = runBlocking {
        val alarmId = 8L
        val scheduledAt = System.currentTimeMillis() - FireWatchdogPolicy.WATCHDOG_DELAY_MS
        db.alarmDao().insert(
            Alarm(
                id = alarmId,
                hour = 7,
                minute = 33,
                isEnabled = true,
                repeatDays = emptySet(),
                nextTriggerTime = scheduledAt,
                generation = 1,
                revision = 1
            )
        )
        val failingPrefs = mockk<SharedPreferences>()
        every { failingPrefs.getLong(any(), any()) } throws IllegalStateException("Simulated DE storage corruption")
        DirectBootAlarmCache.firedMarkerPrefsReadSeam = { failingPrefs }

        val result = createWatchdogWorker(alarmId, scheduledAt).doWork()
        assertEquals(ListenableWorker.Result.success(), result)
        assertNull(shadowOf(context as Application).nextStartedService)
        assertTrue(
            incidentRepository.getRecent(20).any {
                it.reasonCode == FireWatchdogPolicy.Decision.SKIP_BFU_EVIDENCE_READ_FAILED.reasonCode
            }
        )
    }

    // -------------------------------------------------------------------------
    // F1/F2 Race Proof (Barrier + Shared Per-Alarm Lock)
    // -------------------------------------------------------------------------

    @Test
    fun `F1 F2 barrier race Watchdog reading pre-lock enabled snapshot re-verifies inside shared lock after Scheduler settlement and skips`() = runBlocking {
        val now = System.currentTimeMillis()
        val scheduledAt = now - FireWatchdogPolicy.WATCHDOG_DELAY_MS
        val firedAt = scheduledAt + 50L
        val tomorrowT3 = scheduledAt + 86_400_000L
        val alarmId = 8L

        db.alarmDao().insert(
            Alarm(
                id = alarmId,
                hour = 7,
                minute = 33,
                isEnabled = true,
                repeatDays = emptySet(),
                nextTriggerTime = scheduledAt,
                generation = 1,
                revision = 1
            )
        )
        DirectBootAlarmCache.recordFired(context, alarmId, scheduledAt, firedAt)
        assertTrue(
            DirectBootAlarmCache.recordFiredOutputOutcome(
                context = context,
                alarmId = alarmId,
                triggerTime = scheduledAt,
                firedAt = firedAt,
                outputStatus = DirectBootAlarmCache.OUTPUT_START_ACCEPTED
            )
        )
        every { calculator.calculate(any<Alarm>()) } returns tomorrowT3
        every { calculator.calculate(any<Alarm>(), any()) } returns tomorrowT3

        val watchdogReachedBarrier = CompletableDeferred<Unit>()
        val allowWatchdogResume = CompletableDeferred<Unit>()
        beforeWatchdogSlotLockBarrierSeam = { id, _ ->
            if (id == alarmId) {
                watchdogReachedBarrier.complete(Unit)
                allowWatchdogResume.await()
            }
        }

        val watchdogJob = async(Dispatchers.Default) {
            createWatchdogWorker(alarmId, scheduledAt).doWork()
        }

        withTimeout(5_000L) {
            watchdogReachedBarrier.await()
        }

        // Scheduler runs while Watchdog is paused right after reading pre-lock alarm(isEnabled=true).
        // Scheduler commits CE disable and clears the DE fired marker.
        val scheduler = buildScheduler()
        val batchResult = scheduler.rescheduleAllInBatches()
        assertEquals(0, batchResult.failedCount)
        assertFalse(repository.getById(alarmId)?.isEnabled ?: true)
        assertFalse(DirectBootAlarmCache.hasFiredWitness(context, alarmId, scheduledAt))

        // Release Watchdog into shared per-alarm lock. It MUST re-verify inside lock and skip.
        allowWatchdogResume.complete(Unit)
        val watchdogResult = withTimeout(5_000L) { watchdogJob.await() }

        assertEquals(ListenableWorker.Result.success(), watchdogResult)
        assertNull(
            "Watchdog MUST NOT start AlarmService after CE settlement cleared DE marker",
            shadowOf(context as Application).nextStartedService
        )
        assertTrue(
            incidentRepository.getRecent(20).any {
                it.reasonCode == FireWatchdogPolicy.Decision.SKIP_DISABLED.reasonCode
            }
        )
    }

    // -------------------------------------------------------------------------
    // F2 Explicit DE ACK & OS Cancel Result Handling
    // -------------------------------------------------------------------------

    @Test
    fun `F2 OS cancel failure preserves DE fired marker returns retry and Attempt 2 settles residual disabled alarm`() = runBlocking {
        val now = System.currentTimeMillis()
        val firedTriggerT2 = now - 60_000L
        val tomorrowT3 = firedTriggerT2 + 86_400_000L
        val alarmId = 8L

        db.alarmDao().insert(
            Alarm(
                id = alarmId,
                hour = 7,
                minute = 33,
                isEnabled = true,
                repeatDays = emptySet(),
                nextTriggerTime = firedTriggerT2,
                generation = 1,
                revision = 1
            )
        )
        DirectBootAlarmCache.recordFired(context, alarmId, firedTriggerT2, firedTriggerT2 + 50L)
        DirectBootAlarmCache.recordFiredOutputOutcome(
            context,
            alarmId,
            firedTriggerT2,
            firedTriggerT2 + 50L,
            DirectBootAlarmCache.OUTPUT_START_ACCEPTED
        )

        // Register the exact PendingIntent lookupPendingIntentForCancel looks up so applyRawOsCancel calls alarmManager.cancel(...)
        val existingPi = PendingIntent.getBroadcast(
            context,
            alarmId.toInt(),
            Intent(context, AlarmReceiver::class.java).apply {
                action = "com.sysadmindoc.alarmclock.ALARM_FIRE"
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        assertNotNull(existingPi)

        every { calculator.calculate(any<Alarm>()) } returns tomorrowT3
        every { calculator.calculate(any<Alarm>(), any()) } returns tomorrowT3

        val spyAm = spyk(context.getSystemService(Context.ALARM_SERVICE) as AlarmManager)
        var cancelAttempts = 0
        every { spyAm.cancel(any<PendingIntent>()) } answers {
            cancelAttempts++
            if (cancelAttempts == 1) {
                throw SecurityException("Simulated OS AlarmManager.cancel failure")
            }
            callOriginal()
        }
        val scheduler = buildScheduler(alarmManager = spyAm)

        // Attempt 1: CE setEnabled(false) succeeds, OS cancel fails -> DE marker MUST be preserved, worker MUST retry
        val attempt1 = buildBootWorker(scheduler, attempt = 0).doWork()
        assertEquals(ListenableWorker.Result.retry(), attempt1)
        assertFalse(repository.getById(alarmId)?.isEnabled ?: true)
        assertTrue(
            "DE fired witness MUST be preserved when OS cancel fails",
            DirectBootAlarmCache.hasFiredWitness(context, alarmId, firedTriggerT2)
        )

        // Attempt 2: Alarm is already disabled in CE (!in enabledIds), residual recovery retries OS cancel & clears DE marker
        val attempt2 = buildBootWorker(scheduler, attempt = 1).doWork()
        assertEquals(ListenableWorker.Result.success(), attempt2)
        assertFalse(
            "Residual DE fired witness MUST be cleared once OS cancel succeeds",
            DirectBootAlarmCache.hasFiredWitness(context, alarmId, firedTriggerT2)
        )
        val settled = repository.getById(alarmId)
        assertNotNull(settled)
        assertFalse(settled!!.isEnabled)
        assertEquals(0L, settled.nextTriggerTime)
        verify(exactly = 0) { spyAm.setAlarmClock(any(), any()) }
        verify(exactly = 0) { spyAm.setExactAndAllowWhileIdle(any(), any(), any()) }
    }

    @Test
    fun `F2 DE marker clear PersistenceFailed preserves marker returns retry and Attempt 2 clears residual disabled alarm`() = runBlocking {
        val now = System.currentTimeMillis()
        val firedTriggerT2 = now - 60_000L
        val tomorrowT3 = firedTriggerT2 + 86_400_000L
        val alarmId = 8L

        db.alarmDao().insert(
            Alarm(
                id = alarmId,
                hour = 7,
                minute = 33,
                isEnabled = true,
                repeatDays = emptySet(),
                nextTriggerTime = firedTriggerT2,
                generation = 1,
                revision = 1
            )
        )
        DirectBootAlarmCache.recordFired(context, alarmId, firedTriggerT2, firedTriggerT2 + 50L)
        DirectBootAlarmCache.recordFiredOutputOutcome(
            context,
            alarmId,
            firedTriggerT2,
            firedTriggerT2 + 50L,
            DirectBootAlarmCache.OUTPUT_START_ACCEPTED
        )
        every { calculator.calculate(any<Alarm>()) } returns tomorrowT3
        every { calculator.calculate(any<Alarm>(), any()) } returns tomorrowT3

        var commitFailuresRemaining = 1
        DirectBootAlarmCache.firedMarkerCommitSeam = { editor ->
            if (commitFailuresRemaining > 0) {
                commitFailuresRemaining--
                false
            } else {
                editor.commit()
            }
        }

        val spyAm = spyk(context.getSystemService(Context.ALARM_SERVICE) as AlarmManager)
        val scheduler = buildScheduler(alarmManager = spyAm)

        // Attempt 1: CE setEnabled succeeds, OS cancel succeeds, DE marker commit() returns false -> retry
        val attempt1 = buildBootWorker(scheduler, attempt = 0).doWork()
        assertEquals(ListenableWorker.Result.retry(), attempt1)
        assertFalse(repository.getById(alarmId)?.isEnabled ?: true)
        assertTrue(
            "DE fired witness MUST still exist after SharedPreferences.commit() returned false",
            DirectBootAlarmCache.hasFiredWitness(context, alarmId, firedTriggerT2)
        )

        // Attempt 2: Residual recovery retries CAS clear and succeeds
        val attempt2 = buildBootWorker(scheduler, attempt = 1).doWork()
        assertEquals(ListenableWorker.Result.success(), attempt2)
        assertFalse(DirectBootAlarmCache.hasFiredWitness(context, alarmId, firedTriggerT2))
        verify(exactly = 0) { spyAm.setAlarmClock(any(), any()) }
        verify(exactly = 0) { spyAm.setExactAndAllowWhileIdle(any(), any(), any()) }
    }

    @Test
    fun `F2 clearFiredOneShotMarkerIfMatches preserves newer drifted occurrence on ConcurrentDrift`() {
        val tOld = 1_700_000_000_000L
        val firedAtOld = tOld + 50L
        val tNew = tOld + 60_000L
        val firedAtNew = tNew + 50L

        DirectBootAlarmCache.recordFired(context, 8L, tOld, firedAtOld)
        val expectedOld = DirectBootAlarmCache.FiredOneShotMarkerMatch(
            alarmId = 8L,
            firedTriggerTime = tOld,
            firedAt = firedAtOld,
            outputStatus = DirectBootAlarmCache.OUTPUT_STATUS_UNKNOWN
        )

        // Concurrent new firing overwrites DE fired marker before CAS clear
        DirectBootAlarmCache.recordFired(context, 8L, tNew, firedAtNew)

        val clearResult = DirectBootAlarmCache.clearFiredOneShotMarkerIfMatches(context, expectedOld)
        assertTrue(clearResult is DirectBootAlarmCache.FiredOneShotMarkerClearResult.ConcurrentDrift)
        assertTrue(
            "Newer drifted DE fired marker MUST be preserved",
            DirectBootAlarmCache.hasFiredWitness(context, 8L, tNew)
        )
    }

    @Test
    fun `CancellationException propagates from DirectBootAlarmCache and AlarmScheduler`() = runBlocking {
        val alarmId = 8L
        val scheduledAt = System.currentTimeMillis() - 60_000L

        DirectBootAlarmCache.firedMarkerPrefsReadSeam = { throw CancellationException("Test cancel DE inspect") }
        var cacheCancelled = false
        try {
            DirectBootAlarmCache.inspectFiredEvidenceForOccurrence(context, alarmId, scheduledAt)
        } catch (_: CancellationException) {
            cacheCancelled = true
        }
        assertTrue("CancellationException must propagate from inspectFiredEvidenceForOccurrence", cacheCancelled)

        DirectBootAlarmCache.resetFiredMarkerSeamsForTesting()
        db.alarmDao().insert(
            Alarm(
                id = alarmId,
                hour = 7,
                minute = 33,
                isEnabled = true,
                repeatDays = emptySet(),
                nextTriggerTime = scheduledAt,
                generation = 1,
                revision = 1
            )
        )
        DirectBootAlarmCache.recordFired(context, alarmId, scheduledAt, scheduledAt + 50L)
        DirectBootAlarmCache.recordFiredOutputOutcome(
            context,
            alarmId,
            scheduledAt,
            scheduledAt + 50L,
            DirectBootAlarmCache.OUTPUT_START_ACCEPTED
        )

        val spyRepo = spyk(repository)
        coEvery { spyRepo.setEnabled(alarmId, false, 0L) } throws CancellationException("Test cancel CE setEnabled")
        val scheduler = buildScheduler(repo = spyRepo)

        var schedulerCancelled = false
        try {
            scheduler.rescheduleAllInBatches()
        } catch (_: CancellationException) {
            schedulerCancelled = true
        }
        assertTrue("CancellationException must propagate from AlarmScheduler.rescheduleAllInBatches", schedulerCancelled)
    }

    // -------------------------------------------------------------------------
    // F-D2-R Correction A: SharedPreferences memory-before-disk failure
    // -------------------------------------------------------------------------

    private class MemoryWipingCommitFailingPrefs(
        private val delegate: SharedPreferences,
        private val shouldFailCommit: () -> Boolean
    ) : SharedPreferences by delegate {
        var removeCommitAttempts: Int = 0
            private set

        override fun edit(): SharedPreferences.Editor {
            val realEditor = delegate.edit()
            return object : SharedPreferences.Editor {
                private var hasRemove = false
                override fun putString(key: String?, value: String?): SharedPreferences.Editor {
                    realEditor.putString(key, value); return this
                }
                override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor {
                    realEditor.putStringSet(key, values); return this
                }
                override fun putInt(key: String?, value: Int): SharedPreferences.Editor {
                    realEditor.putInt(key, value); return this
                }
                override fun putLong(key: String?, value: Long): SharedPreferences.Editor {
                    realEditor.putLong(key, value); return this
                }
                override fun putFloat(key: String?, value: Float): SharedPreferences.Editor {
                    realEditor.putFloat(key, value); return this
                }
                override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor {
                    realEditor.putBoolean(key, value); return this
                }
                override fun remove(key: String?): SharedPreferences.Editor {
                    hasRemove = true
                    realEditor.remove(key)
                    return this
                }
                override fun clear(): SharedPreferences.Editor {
                    realEditor.clear(); return this
                }
                override fun commit(): Boolean {
                    if (hasRemove) removeCommitAttempts++
                    // Mirror AOSP SharedPreferencesImpl: apply memory state BEFORE disk write fails.
                    realEditor.commit()
                    return !shouldFailCommit()
                }
                override fun apply() {
                    realEditor.apply()
                }
            }
        }
    }

    @Test
    fun `Correction A memory deletion before commit false preserves evidence retry and ConcurrentDrift`() {
        val rawPrefs = context.createDeviceProtectedStorageContext()
            .getSharedPreferences("direct_boot_next_alarm", Context.MODE_PRIVATE)
        var failDisk = false
        val wrapperPrefs = MemoryWipingCommitFailingPrefs(rawPrefs) { failDisk }
        DirectBootAlarmCache.firedMarkerPrefsReadSeam = { wrapperPrefs }

        val t1 = 1_700_000_000_000L
        val firedAt1 = t1 + 50L
        DirectBootAlarmCache.recordFired(context, 8L, t1, firedAt1)
        DirectBootAlarmCache.recordFiredOutputOutcome(
            context, 8L, t1, firedAt1, DirectBootAlarmCache.OUTPUT_START_ACCEPTED
        )

        val expected = DirectBootAlarmCache.FiredOneShotMarkerMatch(
            alarmId = 8L,
            firedTriggerTime = t1,
            firedAt = firedAt1,
            outputStatus = DirectBootAlarmCache.OUTPUT_START_ACCEPTED
        )

        // Disk write now fails AFTER realEditor.commit() wipes mMap in memory
        failDisk = true
        val attempt1 = DirectBootAlarmCache.clearFiredOneShotMarkerIfMatches(context, expected)
        assertTrue(
            "Attempt 1 MUST return PersistenceFailed even when memory restore runs (got $attempt1)",
            attempt1 is DirectBootAlarmCache.FiredOneShotMarkerClearResult.PersistenceFailed
        )
        assertTrue(
            "Evidence MUST remain visible after memory-wiping commit failure",
            DirectBootAlarmCache.hasFiredWitness(context, 8L, t1)
        )

        // Simulate external memory map wipe before retry while disk is still failing:
        // Retry MUST NOT short-circuit to AlreadyAbsent or Cleared.
        rawPrefs.edit().clear().commit()
        val attempt2WhileFailing = DirectBootAlarmCache.clearFiredOneShotMarkerIfMatches(context, expected)
        assertTrue(
            "Retry with wiped mMap and failing disk MUST return PersistenceFailed, not AlreadyAbsent/Cleared (got $attempt2WhileFailing)",
            attempt2WhileFailing is DirectBootAlarmCache.FiredOneShotMarkerClearResult.PersistenceFailed
        )
        assertTrue(wrapperPrefs.removeCommitAttempts >= 2)

        // Disk recovers -> retry succeeds
        failDisk = false
        val attempt3 = DirectBootAlarmCache.clearFiredOneShotMarkerIfMatches(context, expected)
        assertEquals(DirectBootAlarmCache.FiredOneShotMarkerClearResult.Cleared, attempt3)
        assertFalse(DirectBootAlarmCache.hasFiredWitness(context, 8L, t1))

        // ConcurrentDrift while pending uncertain state exists MUST NOT overwrite newer marker
        DirectBootAlarmCache.recordFired(context, 8L, t1, firedAt1)
        failDisk = true
        val failedOld = DirectBootAlarmCache.clearFiredOneShotMarkerIfMatches(context, expected)
        assertTrue(failedOld is DirectBootAlarmCache.FiredOneShotMarkerClearResult.PersistenceFailed)

        val t2 = t1 + 60_000L
        val firedAt2 = t2 + 50L
        failDisk = false
        DirectBootAlarmCache.recordFired(context, 8L, t2, firedAt2)

        val driftResult = DirectBootAlarmCache.clearFiredOneShotMarkerIfMatches(context, expected)
        assertTrue(
            "Newer marker written after uncertain failure MUST yield ConcurrentDrift (got $driftResult)",
            driftResult is DirectBootAlarmCache.FiredOneShotMarkerClearResult.ConcurrentDrift
        )
        assertTrue(DirectBootAlarmCache.hasFiredWitness(context, 8L, t2))
    }

    @Test
    fun `Correction A CancellationException propagates from clearFiredOneShotMarkerIfMatches`() {
        val t1 = 1_700_000_000_000L
        val firedAt1 = t1 + 50L
        DirectBootAlarmCache.recordFired(context, 8L, t1, firedAt1)
        val expected = DirectBootAlarmCache.FiredOneShotMarkerMatch(
            alarmId = 8L,
            firedTriggerTime = t1,
            firedAt = firedAt1,
            outputStatus = DirectBootAlarmCache.OUTPUT_STATUS_UNKNOWN
        )

        DirectBootAlarmCache.firedMarkerCommitSeam = {
            throw CancellationException("Test cancel during DE marker clear commit")
        }
        var cancelled = false
        try {
            DirectBootAlarmCache.clearFiredOneShotMarkerIfMatches(context, expected)
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue("CancellationException MUST propagate from clearFiredOneShotMarkerIfMatches", cancelled)
    }

    // -------------------------------------------------------------------------
    // F-D2-R Correction B: Output status & One-shot settlement ordering
    // -------------------------------------------------------------------------

    @Test
    fun `Correction B1 OUTPUT_START_FAILED Scheduler first defers then Watchdog rescues then Scheduler settles without tomorrow arm`() = runBlocking {
        val now = System.currentTimeMillis()
        val scheduledAt = now - 120_000L // 2m ago (inside Watchdog window)
        val tomorrowT3 = scheduledAt + 86_400_000L
        val alarmId = 8L

        db.alarmDao().insert(
            Alarm(
                id = alarmId,
                hour = 7,
                minute = 33,
                isEnabled = true,
                repeatDays = emptySet(),
                nextTriggerTime = scheduledAt,
                generation = 1,
                revision = 1
            )
        )
        DirectBootAlarmCache.recordFired(context, alarmId, scheduledAt, scheduledAt + 50L)
        DirectBootAlarmCache.recordFiredOutputOutcome(
            context, alarmId, scheduledAt, scheduledAt + 50L, DirectBootAlarmCache.OUTPUT_START_FAILED
        )

        every { calculator.calculate(any<Alarm>()) } returns tomorrowT3
        every { calculator.calculate(any<Alarm>(), any()) } returns tomorrowT3

        val spyAm = spyk(context.getSystemService(Context.ALARM_SERVICE) as AlarmManager)
        val scheduler = buildScheduler(alarmManager = spyAm)

        // Step 1: Scheduler runs first -> MUST defer without disabling, without clearing DE marker, without arming tomorrow
        val batch1 = scheduler.rescheduleAllInBatches()
        assertEquals(0, batch1.failedCount)
        assertEquals(0, batch1.armedCount)
        val deferredOutcome = batch1.outcomes[alarmId] as? com.sysadmindoc.alarmclock.domain.ScheduleOutcome.NoArm
        assertNotNull(deferredOutcome)
        assertEquals("ONE_SHOT_OUTPUT_FAILED_RESCUE_PENDING", deferredOutcome!!.reason)
        assertTrue("Alarm MUST stay enabled so Watchdog/AlarmService admission stays valid", repository.getById(alarmId)!!.isEnabled)
        assertTrue("DE marker MUST stay preserved until rescue/consumption", DirectBootAlarmCache.hasFiredWitness(context, alarmId, scheduledAt))
        verify(exactly = 0) { spyAm.setAlarmClock(any(), any()) }
        verify(exactly = 0) { spyAm.setExactAndAllowWhileIdle(any(), any(), any()) }
        verify(exactly = 0) { workManager.cancelUniqueWork(any()) }

        // Step 2: Watchdog rescues via AlarmService
        val watchdogRes = createWatchdogWorker(alarmId, scheduledAt).doWork()
        assertEquals(ListenableWorker.Result.success(), watchdogRes)
        assertNotNull("Watchdog MUST rescue OUTPUT_START_FAILED", shadowOf(context as Application).nextStartedService)

        // Simulate AlarmService accepted delivery
        incidentRepository.record(
            alarmId = alarmId,
            fireId = com.sysadmindoc.alarmclock.data.local.entity.AlarmIncidentEvent.fireIdFor(alarmId, scheduledAt),
            scheduledAt = scheduledAt,
            type = com.sysadmindoc.alarmclock.data.local.entity.AlarmIncidentEvent.TYPE_NOTIFICATION,
            status = com.sysadmindoc.alarmclock.data.local.entity.AlarmIncidentEvent.STATUS_SUCCEEDED,
            reasonCode = "ALARM_NOTIFICATION_POSTED",
            source = "AlarmService"
        )

        // Step 3: Subsequent Scheduler run settles CE & clears DE marker without arming tomorrow
        val batch2 = scheduler.rescheduleAllInBatches()
        assertEquals(0, batch2.failedCount)
        assertEquals(0, batch2.armedCount)
        assertFalse(repository.getById(alarmId)!!.isEnabled)
        assertEquals(0L, repository.getById(alarmId)!!.nextTriggerTime)
        assertFalse(DirectBootAlarmCache.hasFiredWitness(context, alarmId, scheduledAt))
        verify(exactly = 0) { spyAm.setAlarmClock(any(), any()) }
    }

    @Test
    fun `Correction B2 OUTPUT_START_FAILED Watchdog rescues first then Scheduler settles without double ring or tomorrow arm`() = runBlocking {
        val now = System.currentTimeMillis()
        val scheduledAt = now - 120_000L
        val tomorrowT3 = scheduledAt + 86_400_000L
        val alarmId = 8L

        db.alarmDao().insert(
            Alarm(
                id = alarmId,
                hour = 7,
                minute = 33,
                isEnabled = true,
                repeatDays = emptySet(),
                nextTriggerTime = scheduledAt,
                generation = 1,
                revision = 1
            )
        )
        DirectBootAlarmCache.recordFired(context, alarmId, scheduledAt, scheduledAt + 50L)
        DirectBootAlarmCache.recordFiredOutputOutcome(
            context, alarmId, scheduledAt, scheduledAt + 50L, DirectBootAlarmCache.OUTPUT_START_FAILED
        )

        every { calculator.calculate(any<Alarm>()) } returns tomorrowT3
        every { calculator.calculate(any<Alarm>(), any()) } returns tomorrowT3

        // Step 1: Watchdog rescues first
        assertEquals(ListenableWorker.Result.success(), createWatchdogWorker(alarmId, scheduledAt).doWork())
        assertNotNull(shadowOf(context as Application).nextStartedService)
        shadowOf(context as Application).clearStartedServices()

        // Simulate AlarmService accepted delivery
        incidentRepository.record(
            alarmId = alarmId,
            fireId = com.sysadmindoc.alarmclock.data.local.entity.AlarmIncidentEvent.fireIdFor(alarmId, scheduledAt),
            scheduledAt = scheduledAt,
            type = com.sysadmindoc.alarmclock.data.local.entity.AlarmIncidentEvent.TYPE_NOTIFICATION,
            status = com.sysadmindoc.alarmclock.data.local.entity.AlarmIncidentEvent.STATUS_SUCCEEDED,
            reasonCode = "ALARM_NOTIFICATION_POSTED",
            source = "AlarmService"
        )

        // Step 2: Scheduler settles cleanly without re-arming tomorrow
        val spyAm = spyk(context.getSystemService(Context.ALARM_SERVICE) as AlarmManager)
        val scheduler = buildScheduler(alarmManager = spyAm)
        val batch = scheduler.rescheduleAllInBatches()
        assertEquals(0, batch.failedCount)
        assertEquals(0, batch.armedCount)
        assertFalse(repository.getById(alarmId)!!.isEnabled)
        assertFalse(DirectBootAlarmCache.hasFiredWitness(context, alarmId, scheduledAt))
        verify(exactly = 0) { spyAm.setAlarmClock(any(), any()) }

        // Step 3: Any subsequent Watchdog run MUST NOT double ring
        assertEquals(ListenableWorker.Result.success(), createWatchdogWorker(alarmId, scheduledAt).doWork())
        assertNull(shadowOf(context as Application).nextStartedService)
    }

    @Test
    fun `Correction B3 OUTPUT_STATUS_UNKNOWN defers in both Watchdog and Scheduler without settling or re-arming`() = runBlocking {
        val now = System.currentTimeMillis()
        val scheduledAt = now - 120_000L
        val tomorrowT3 = scheduledAt + 86_400_000L
        val alarmId = 8L

        db.alarmDao().insert(
            Alarm(
                id = alarmId,
                hour = 7,
                minute = 33,
                isEnabled = true,
                repeatDays = emptySet(),
                nextTriggerTime = scheduledAt,
                generation = 1,
                revision = 1
            )
        )
        DirectBootAlarmCache.recordFired(context, alarmId, scheduledAt, scheduledAt + 50L)
        every { calculator.calculate(any<Alarm>()) } returns tomorrowT3
        every { calculator.calculate(any<Alarm>(), any()) } returns tomorrowT3

        assertEquals(ListenableWorker.Result.success(), createWatchdogWorker(alarmId, scheduledAt).doWork())
        assertNull(shadowOf(context as Application).nextStartedService)

        val spyAm = spyk(context.getSystemService(Context.ALARM_SERVICE) as AlarmManager)
        val scheduler = buildScheduler(alarmManager = spyAm)
        val batch = scheduler.rescheduleAllInBatches()
        assertEquals(0, batch.failedCount)
        assertEquals(0, batch.armedCount)
        val outcome = batch.outcomes[alarmId] as? com.sysadmindoc.alarmclock.domain.ScheduleOutcome.NoArm
        assertNotNull(outcome)
        assertEquals("ONE_SHOT_OUTPUT_STATUS_UNKNOWN_DEFERRED", outcome!!.reason)
        assertTrue("OUTPUT_STATUS_UNKNOWN MUST NOT unconditionally disable alarm", repository.getById(alarmId)!!.isEnabled)
        assertTrue("OUTPUT_STATUS_UNKNOWN MUST retain DE marker", DirectBootAlarmCache.hasFiredWitness(context, alarmId, scheduledAt))
        verify(exactly = 0) { spyAm.setAlarmClock(any(), any()) }
        verify(exactly = 0) { spyAm.setExactAndAllowWhileIdle(any(), any(), any()) }
    }

    @Test
    fun `Correction B4 NO_OUTPUT_REQUESTED settles one-shot cleanly as valid consumption`() = runBlocking {
        val now = System.currentTimeMillis()
        val scheduledAt = now - 120_000L
        val tomorrowT3 = scheduledAt + 86_400_000L
        val alarmId = 8L

        db.alarmDao().insert(
            Alarm(
                id = alarmId,
                hour = 7,
                minute = 33,
                isEnabled = true,
                repeatDays = emptySet(),
                nextTriggerTime = scheduledAt,
                generation = 1,
                revision = 1
            )
        )
        DirectBootAlarmCache.recordFired(context, alarmId, scheduledAt, scheduledAt + 50L)
        DirectBootAlarmCache.recordFiredOutputOutcome(
            context, alarmId, scheduledAt, scheduledAt + 50L, DirectBootAlarmCache.OUTPUT_NO_OUTPUT_REQUESTED
        )
        every { calculator.calculate(any<Alarm>()) } returns tomorrowT3
        every { calculator.calculate(any<Alarm>(), any()) } returns tomorrowT3

        assertEquals(ListenableWorker.Result.success(), createWatchdogWorker(alarmId, scheduledAt).doWork())
        assertNull(shadowOf(context as Application).nextStartedService)

        val spyAm = spyk(context.getSystemService(Context.ALARM_SERVICE) as AlarmManager)
        val scheduler = buildScheduler(alarmManager = spyAm)
        val batch = scheduler.rescheduleAllInBatches()
        assertEquals(0, batch.failedCount)
        assertEquals("ONE_SHOT_CONSUMED", (batch.outcomes[alarmId] as? com.sysadmindoc.alarmclock.domain.ScheduleOutcome.NoArm)?.reason)
        assertFalse(repository.getById(alarmId)!!.isEnabled)
        assertFalse(DirectBootAlarmCache.hasFiredWitness(context, alarmId, scheduledAt))
        verify(exactly = 0) { spyAm.setAlarmClock(any(), any()) }
    }

    @Test
    fun `Correction B repeatMissedAlarms OFF with OUTPUT_START_FAILED skips rescue and settles without tomorrow arm`() = runBlocking {
        coEvery { preferencesManager.getCurrentSettings() } returns AppSettings(repeatMissedAlarms = false)
        every { preferencesManager.getCachedSettings() } returns AppSettings(repeatMissedAlarms = false)

        val now = System.currentTimeMillis()
        val scheduledAt = now - 120_000L
        val tomorrowT3 = scheduledAt + 86_400_000L
        val alarmId = 8L

        db.alarmDao().insert(
            Alarm(
                id = alarmId,
                hour = 7,
                minute = 33,
                isEnabled = true,
                repeatDays = emptySet(),
                nextTriggerTime = scheduledAt,
                generation = 1,
                revision = 1
            )
        )
        DirectBootAlarmCache.recordFired(context, alarmId, scheduledAt, scheduledAt + 50L)
        DirectBootAlarmCache.recordFiredOutputOutcome(
            context, alarmId, scheduledAt, scheduledAt + 50L, DirectBootAlarmCache.OUTPUT_START_FAILED
        )
        every { calculator.calculate(any<Alarm>()) } returns tomorrowT3
        every { calculator.calculate(any<Alarm>(), any()) } returns tomorrowT3

        assertEquals(ListenableWorker.Result.success(), createWatchdogWorker(alarmId, scheduledAt).doWork())
        assertNull(shadowOf(context as Application).nextStartedService)

        val spyAm = spyk(context.getSystemService(Context.ALARM_SERVICE) as AlarmManager)
        val scheduler = buildScheduler(alarmManager = spyAm)
        val batch = scheduler.rescheduleAllInBatches()
        assertEquals(0, batch.failedCount)
        assertEquals("ONE_SHOT_CONSUMED", (batch.outcomes[alarmId] as? com.sysadmindoc.alarmclock.domain.ScheduleOutcome.NoArm)?.reason)
        assertFalse(repository.getById(alarmId)!!.isEnabled)
        assertFalse(DirectBootAlarmCache.hasFiredWitness(context, alarmId, scheduledAt))
        verify(exactly = 0) { spyAm.setAlarmClock(any(), any()) }
    }

    // -------------------------------------------------------------------------
    // F-D2-R Correction C: Post-batch residual fired marker recovery fences
    // -------------------------------------------------------------------------

    private fun registerBroadcastPi(alarmId: Long): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            alarmId.toInt(),
            Intent(context, AlarmReceiver::class.java).apply {
                action = "com.sysadmindoc.alarmclock.ALARM_FIRE"
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    private fun lookupBroadcastPiNoCreate(alarmId: Long): PendingIntent? =
        PendingIntent.getBroadcast(
            context,
            alarmId.toInt(),
            Intent(context, AlarmReceiver::class.java).apply {
                action = "com.sysadmindoc.alarmclock.ALARM_FIRE"
            },
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )

    @Test
    fun `Correction C2 disabled alarm edited to new generation withholds residual OS cancel`() = runBlocking {
        val now = System.currentTimeMillis()
        val firedTriggerT2 = now - 60_000L
        val alarmId = 8L

        db.alarmDao().insert(
            Alarm(
                id = alarmId,
                hour = 7,
                minute = 33,
                isEnabled = false,
                repeatDays = emptySet(),
                nextTriggerTime = 0L,
                generation = 2,
                revision = 2
            )
        )
        // Old gen=1 settlement witness and DE fired marker
        incidentRepository.record(
            alarmId = alarmId,
            fireId = com.sysadmindoc.alarmclock.data.local.entity.AlarmIncidentEvent.fireIdFor(alarmId, firedTriggerT2),
            scheduledAt = firedTriggerT2,
            type = com.sysadmindoc.alarmclock.data.local.entity.AlarmIncidentEvent.TYPE_SCHEDULE,
            status = com.sysadmindoc.alarmclock.data.local.entity.AlarmIncidentEvent.STATUS_SUCCEEDED,
            reasonCode = "LEGACY_V1_ONE_SHOT_CE_SETTLED_GEN_1_EPOCH_10",
            source = "AlarmScheduler"
        )
        DirectBootAlarmCache.recordFired(context, alarmId, firedTriggerT2, firedTriggerT2 + 50L)
        DirectBootAlarmCache.recordFiredOutputOutcome(
            context, alarmId, firedTriggerT2, firedTriggerT2 + 50L, DirectBootAlarmCache.OUTPUT_START_ACCEPTED
        )

        registerBroadcastPi(alarmId)
        val spyAm = spyk(context.getSystemService(Context.ALARM_SERVICE) as AlarmManager)
        val scheduler = buildScheduler(alarmManager = spyAm)

        val batch = scheduler.rescheduleAllInBatches()
        assertEquals(0, batch.failedCount)
        verify(exactly = 0) { spyAm.cancel(any<PendingIntent>()) }
        assertNotNull("OS PendingIntent MUST NOT be cancelled for gen 2 alarm from gen 1 marker", lookupBroadcastPiNoCreate(alarmId))
    }

    @Test
    fun `Correction C3 restore ID reuse withholds residual OS cancel and preserves restored occurrence`() = runBlocking {
        val now = System.currentTimeMillis()
        val firedTriggerT2 = now - 60_000L
        val alarmId = 8L

        // Old epoch=10 settlement witness + DE marker
        incidentRepository.record(
            alarmId = alarmId,
            fireId = com.sysadmindoc.alarmclock.data.local.entity.AlarmIncidentEvent.fireIdFor(alarmId, firedTriggerT2),
            scheduledAt = firedTriggerT2,
            type = com.sysadmindoc.alarmclock.data.local.entity.AlarmIncidentEvent.TYPE_SCHEDULE,
            status = com.sysadmindoc.alarmclock.data.local.entity.AlarmIncidentEvent.STATUS_SUCCEEDED,
            reasonCode = "LEGACY_V1_ONE_SHOT_CE_SETTLED_GEN_1_EPOCH_10",
            source = "AlarmScheduler"
        )
        DirectBootAlarmCache.recordFired(context, alarmId, firedTriggerT2, firedTriggerT2 + 50L)
        DirectBootAlarmCache.recordFiredOutputOutcome(
            context, alarmId, firedTriggerT2, firedTriggerT2 + 50L, DirectBootAlarmCache.OUTPUT_START_ACCEPTED
        )

        // Restore with isReplace=true bumps restoreEpoch 10 -> 11 and reuses alarmId = 8
        repository.restoreAlarmsTransaction(
            alarms = listOf(
                Alarm(
                    id = alarmId,
                    hour = 8,
                    minute = 0,
                    isEnabled = false,
                    repeatDays = emptySet(),
                    nextTriggerTime = 0L,
                    generation = 1,
                    revision = 1
                )
            ),
            isReplace = true
        )

        registerBroadcastPi(alarmId)
        val spyAm = spyk(context.getSystemService(Context.ALARM_SERVICE) as AlarmManager)
        val scheduler = buildScheduler(alarmManager = spyAm)

        val batch = scheduler.rescheduleAllInBatches()
        assertEquals(0, batch.failedCount)
        verify(exactly = 0) { spyAm.cancel(any<PendingIntent>()) }
        assertNotNull("Restored alarm OS PendingIntent MUST NOT be cancelled by pre-restore DE marker", lookupBroadcastPiNoCreate(alarmId))
    }

    @Test
    fun `Correction C4 deleted alarm treats residual DE marker as UNKNOWN and withholds OS cancel`() = runBlocking {
        val now = System.currentTimeMillis()
        val firedTriggerT2 = now - 60_000L
        val alarmId = 8L

        DirectBootAlarmCache.recordFired(context, alarmId, firedTriggerT2, firedTriggerT2 + 50L)
        DirectBootAlarmCache.recordFiredOutputOutcome(
            context, alarmId, firedTriggerT2, firedTriggerT2 + 50L, DirectBootAlarmCache.OUTPUT_START_ACCEPTED
        )
        registerBroadcastPi(alarmId)

        val spyAm = spyk(context.getSystemService(Context.ALARM_SERVICE) as AlarmManager)
        val scheduler = buildScheduler(alarmManager = spyAm)

        val batch = scheduler.rescheduleAllInBatches()
        assertEquals(0, batch.failedCount)
        verify(exactly = 0) { spyAm.cancel(any<PendingIntent>()) }
        assertNotNull("Deleted alarm residual marker MUST treat V1 identity as UNKNOWN without blind OS cancel", lookupBroadcastPiNoCreate(alarmId))
    }

    @Test
    fun `Correction C5 concurrent marker drift before residual OS cancel withholds OS cancel and preserves new marker`() = runBlocking {
        val now = System.currentTimeMillis()
        val firedTriggerT2 = now - 60_000L
        val driftedTriggerTNew = now - 10_000L
        val alarmId = 8L

        db.alarmDao().insert(
            Alarm(
                id = alarmId,
                hour = 7,
                minute = 33,
                isEnabled = false,
                repeatDays = emptySet(),
                nextTriggerTime = 0L,
                generation = 1,
                revision = 1
            )
        )
        incidentRepository.record(
            alarmId = alarmId,
            fireId = com.sysadmindoc.alarmclock.data.local.entity.AlarmIncidentEvent.fireIdFor(alarmId, firedTriggerT2),
            scheduledAt = firedTriggerT2,
            type = com.sysadmindoc.alarmclock.data.local.entity.AlarmIncidentEvent.TYPE_SCHEDULE,
            status = com.sysadmindoc.alarmclock.data.local.entity.AlarmIncidentEvent.STATUS_SUCCEEDED,
            reasonCode = "LEGACY_V1_ONE_SHOT_CE_SETTLED_GEN_1_EPOCH_10",
            source = "AlarmScheduler"
        )
        DirectBootAlarmCache.recordFired(context, alarmId, firedTriggerT2, firedTriggerT2 + 50L)
        DirectBootAlarmCache.recordFiredOutputOutcome(
            context, alarmId, firedTriggerT2, firedTriggerT2 + 50L, DirectBootAlarmCache.OUTPUT_START_ACCEPTED
        )
        registerBroadcastPi(alarmId)

        val spyAm = spyk(context.getSystemService(Context.ALARM_SERVICE) as AlarmManager)
        val scheduler = buildScheduler(alarmManager = spyAm)
        scheduler.testBeforeResidualOsCancelBarrier = { id, _ ->
            if (id == alarmId) {
                DirectBootAlarmCache.recordFired(context, alarmId, driftedTriggerTNew, driftedTriggerTNew + 50L)
            }
        }

        val batch = scheduler.rescheduleAllInBatches()
        assertEquals(0, batch.failedCount)
        verify(exactly = 0) { spyAm.cancel(any<PendingIntent>()) }
        assertNotNull("Drifted new occurrence OS PendingIntent MUST NOT be cancelled", lookupBroadcastPiNoCreate(alarmId))
        assertTrue("New drifted DE marker MUST be preserved", DirectBootAlarmCache.hasFiredWitness(context, alarmId, driftedTriggerTNew))
    }
}
