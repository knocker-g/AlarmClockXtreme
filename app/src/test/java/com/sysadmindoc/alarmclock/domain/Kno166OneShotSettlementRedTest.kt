package com.sysadmindoc.alarmclock.domain

import android.app.AlarmManager
import android.app.Application
import android.content.Context
import android.os.UserManager
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.Data
import androidx.work.ListenableWorker
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.sysadmindoc.alarmclock.data.local.AlarmDatabase
import com.sysadmindoc.alarmclock.data.local.entity.AlarmSessionEntity
import com.sysadmindoc.alarmclock.data.local.entity.ScheduleAuthorityMeta
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.data.preferences.AppSettings
import com.sysadmindoc.alarmclock.data.preferences.PreferencesManager
import com.sysadmindoc.alarmclock.data.repository.AlarmIncidentRepository
import com.sysadmindoc.alarmclock.data.repository.AlarmRepository
import com.sysadmindoc.alarmclock.data.repository.HolidayRepository
import com.sysadmindoc.alarmclock.data.repository.WeatherRepository
import com.sysadmindoc.alarmclock.directboot.DirectBootAlarmCache
import com.sysadmindoc.alarmclock.domain.session.SessionRuntimeBridgeAuthority
import com.sysadmindoc.alarmclock.service.BedtimeZenRuleManager
import com.sysadmindoc.alarmclock.widget.WidgetUpdater
import com.sysadmindoc.alarmclock.worker.BootRescheduleWorker
import com.sysadmindoc.alarmclock.worker.WakeConfirmOccurrenceStore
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
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * KNO-166 F2 RED (INT bounded adaptation — generic CE setEnabled failure):
 * Verifies DE fired one-shot marker preservation when CE setEnabled() fails, followed by clean
 * settlement on retry without re-arming the one-shot alarm for tomorrow.
 *
 * Note: Canonical Session Test 1 (ActiveSessionMutationBlockedException / AlarmSessionEntity /
 * SessionRuntimeBridgeAuthority) is excluded in INT-A1 because KNO-228 canonical session runtime
 * types are held out of INT under KNO-228 HARD HOLD.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class Kno166OneShotSettlementRedTest {

    private lateinit var context: Context
    private lateinit var db: AlarmDatabase
    private lateinit var calculator: NextAlarmCalculator
    private lateinit var preferencesManager: PreferencesManager
    private lateinit var holidayRepository: HolidayRepository
    private lateinit var incidentRepository: AlarmIncidentRepository
    private lateinit var weatherRepository: WeatherRepository
    private lateinit var workManager: WorkManager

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

        clearStores()
    }

    @After
    fun tearDown() {
        clearStores()
        unmockkAll()
        db.close()
    }

    private fun clearStores() {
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
        WakeConfirmOccurrenceStore.resetSeamsForTesting()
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

    @Test
    fun `F2 RED ActiveSessionMutationBlockedException on setEnabled must preserve DE fired marker and prevent tomorrow rearm on retry`() = runBlocking {
        val now = System.currentTimeMillis()
        val firedTriggerT2 = now - 60_000L
        val tomorrowT3 = firedTriggerT2 + 86_400_000L
        val alarmId = 8L

        val realRepo = AlarmRepository(
            database = db,
            dao = db.alarmDao(),
            groupDao = db.alarmGroupDao(),
            sessionBridgeAuthority = SessionRuntimeBridgeAuthority.createTestActiveAuthority()
        )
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
        db.alarmSessionDao().insertSession(
            AlarmSessionEntity(
                sessionId = "session_8_bfu",
                admissionKey = "adm_8_bfu",
                alarmId = alarmId,
                originKind = "NORMAL",
                originScheduleKind = "ONE_TIME",
                generation = 1,
                revision = 1,
                fireId = "${alarmId}_$firedTriggerT2",
                occurrenceKey = "occ_8_$firedTriggerT2",
                canonicalBaseTriggerMs = firedTriggerT2,
                scheduledTargetEpochMs = firedTriggerT2,
                sessionState = "FIRING",
                createdAtEpochMs = firedTriggerT2 + 50L,
                createdElapsedRealtimeMs = 1_000L,
                updatedAtEpochMs = now,
                absoluteDeadlineEpochMs = firedTriggerT2 + 1_800_000L,
                configurationSnapshotJson = "{}"
            )
        )
        DirectBootAlarmCache.recordFired(
            context = context,
            alarmId = alarmId,
            triggerTime = firedTriggerT2,
            firedAt = firedTriggerT2 + 50L
        )
        assertTrue(
            DirectBootAlarmCache.recordFiredOutputOutcome(
                context = context,
                alarmId = alarmId,
                triggerTime = firedTriggerT2,
                firedAt = firedTriggerT2 + 50L,
                outputStatus = DirectBootAlarmCache.OUTPUT_START_ACCEPTED
            )
        )
        every { calculator.calculate(any<Alarm>()) } returns tomorrowT3
        every { calculator.calculate(any<Alarm>(), any()) } returns tomorrowT3

        val spyAm = spyk(context.getSystemService(Context.ALARM_SERVICE) as AlarmManager)
        val scheduler = AlarmScheduler(
            context = context,
            repository = realRepo,
            calculator = calculator,
            preferencesManager = preferencesManager,
            holidayRepository = holidayRepository,
            alarmIncidentRepository = incidentRepository,
            weatherRepository = weatherRepository
        ).apply {
            testAlarmManager = spyAm
        }

        // Attempt 1: Active session blocks setEnabled(8, false, 0) -> BootRescheduleWorker retries
        val attempt1Result = buildBootWorker(scheduler, attempt = 0).doWork()
        assertEquals(ListenableWorker.Result.retry(), attempt1Result)
        assertTrue(
            "Active session protection MUST remain intact",
            realRepo.getById(alarmId)?.isEnabled == true
        )
        val witnessPreservedAfterAttempt1 = DirectBootAlarmCache.hasFiredWitness(context, alarmId, firedTriggerT2)

        // Attempt 2: Retry executes while canonical session is still active (no F1 needed)
        val attempt2Result = buildBootWorker(scheduler, attempt = 1).doWork()
        val alarmAfterAttempt2 = realRepo.getById(alarmId)

        assertTrue(
            "F2 RED: DE fired witness MUST be preserved after failed CE setEnabled (was preserved=$witnessPreservedAfterAttempt1) " +
                "and Retry MUST NOT re-arm one-shot for tomorrow (attempt2Result=$attempt2Result, nextTriggerTime=${alarmAfterAttempt2?.nextTriggerTime}, tomorrowT3=$tomorrowT3)",
            witnessPreservedAfterAttempt1 && alarmAfterAttempt2?.nextTriggerTime != tomorrowT3
        )
        verify(exactly = 0) { spyAm.setAlarmClock(any(), any()) }
        verify(exactly = 0) { spyAm.setExactAndAllowWhileIdle(any(), any(), any()) }
    }

    @Test
    fun `F2 RED generic CE setEnabled failure must preserve DE fired marker and allow clean settlement on retry without tomorrow rearm`() = runBlocking {
        val now = System.currentTimeMillis()
        val firedTriggerT2 = now - 60_000L
        val tomorrowT3 = firedTriggerT2 + 86_400_000L
        val alarmId = 8L

        val baseRepo = AlarmRepository(
            database = db,
            dao = db.alarmDao(),
            groupDao = db.alarmGroupDao()
        )
        val spyRepo = spyk(baseRepo)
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
        DirectBootAlarmCache.recordFired(
            context = context,
            alarmId = alarmId,
            triggerTime = firedTriggerT2,
            firedAt = firedTriggerT2 + 50L
        )
        assertTrue(
            DirectBootAlarmCache.recordFiredOutputOutcome(
                context = context,
                alarmId = alarmId,
                triggerTime = firedTriggerT2,
                firedAt = firedTriggerT2 + 50L,
                outputStatus = DirectBootAlarmCache.OUTPUT_START_ACCEPTED
            )
        )
        every { calculator.calculate(any<Alarm>()) } returns tomorrowT3
        every { calculator.calculate(any<Alarm>(), any()) } returns tomorrowT3

        var setEnabledAttempts = 0
        coEvery { spyRepo.setEnabled(alarmId, false, 0L) } coAnswers {
            setEnabledAttempts++
            if (setEnabledAttempts == 1) {
                throw IllegalStateException("Simulated transient CE DB write failure")
            }
            baseRepo.setEnabled(alarmId, false, 0L)
        }

        val spyAm = spyk(context.getSystemService(Context.ALARM_SERVICE) as AlarmManager)
        val scheduler = AlarmScheduler(
            context = context,
            repository = spyRepo,
            calculator = calculator,
            preferencesManager = preferencesManager,
            holidayRepository = holidayRepository,
            alarmIncidentRepository = incidentRepository,
            weatherRepository = weatherRepository
        ).apply {
            testAlarmManager = spyAm
        }

        // Attempt 1: Generic CE DB failure
        val attempt1Result = buildBootWorker(scheduler, attempt = 0).doWork()
        assertEquals(ListenableWorker.Result.retry(), attempt1Result)
        val witnessPreservedAfterAttempt1 = DirectBootAlarmCache.hasFiredWitness(context, alarmId, firedTriggerT2)

        // Attempt 2: Retry succeeds in CE -> must disable alarm and only then clear DE marker, never arming tomorrow
        val attempt2Result = buildBootWorker(scheduler, attempt = 1).doWork()
        val settledAlarm = baseRepo.getById(alarmId)

        assertTrue(
            "F2 RED: DE fired witness MUST survive failed Attempt 1 (preserved=$witnessPreservedAfterAttempt1) and Attempt 2 MUST settle one-shot as disabled without tomorrow re-arm (attempt2Result=$attempt2Result, isEnabled=${settledAlarm?.isEnabled}, nextTriggerTime=${settledAlarm?.nextTriggerTime})",
            witnessPreservedAfterAttempt1 &&
                attempt2Result == ListenableWorker.Result.success() &&
                settledAlarm?.isEnabled == false &&
                settledAlarm.nextTriggerTime == 0L
        )
        assertFalse(
            "DE fired witness must be cleared only after CE settlement commits",
            DirectBootAlarmCache.hasFiredWitness(context, alarmId, firedTriggerT2)
        )
        verify(exactly = 0) { spyAm.setAlarmClock(any(), any()) }
        verify(exactly = 0) { spyAm.setExactAndAllowWhileIdle(any(), any(), any()) }
    }
}
