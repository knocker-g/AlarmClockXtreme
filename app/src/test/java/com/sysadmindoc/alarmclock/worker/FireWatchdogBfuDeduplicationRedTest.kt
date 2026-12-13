package com.sysadmindoc.alarmclock.worker

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.UserManager
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.sysadmindoc.alarmclock.data.local.AlarmDatabase
import com.sysadmindoc.alarmclock.data.local.entity.ScheduleAuthorityMeta
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.data.preferences.AppSettings
import com.sysadmindoc.alarmclock.data.preferences.PreferencesManager
import com.sysadmindoc.alarmclock.data.repository.AlarmIncidentRepository
import com.sysadmindoc.alarmclock.data.repository.AlarmRepository
import com.sysadmindoc.alarmclock.directboot.DirectBootAlarmCache
import com.sysadmindoc.alarmclock.directboot.DirectBootAlarmReceiver
import com.sysadmindoc.alarmclock.directboot.DirectBootAlarmService
import com.sysadmindoc.alarmclock.service.AlarmService
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.unmockkAll
import kotlinx.coroutines.runBlocking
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
 * KNO-166 F1 RED & Preservation Oracle:
 * Reproduces post-unlock duplicate delivery when DirectBootAlarmService delivered/owns a BFU
 * occurrence under LEGACY_ONLY (SharedOutputAuthorityGate OFF) while CE incident deliveryCount
 * is still 0, and guards normal undelivered Watchdog rescue against blanket suppression.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class FireWatchdogBfuDeduplicationRedTest {

    private lateinit var context: Context
    private lateinit var db: AlarmDatabase
    private lateinit var repository: AlarmRepository
    private lateinit var preferencesManager: PreferencesManager
    private lateinit var incidentRepository: AlarmIncidentRepository
    private var activeServiceController: ServiceController<DirectBootAlarmService>? = null

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        shadowOf(context as Application).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(context.getSystemService(UserManager::class.java)).setUserUnlocked(true)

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
        preferencesManager = mockk(relaxed = true)
        coEvery { preferencesManager.getCurrentSettings() } returns AppSettings(repeatMissedAlarms = true)
        every { preferencesManager.getCachedSettings() } returns AppSettings(repeatMissedAlarms = true)
        incidentRepository = AlarmIncidentRepository(db.alarmIncidentEventDao(), context)

        clearDePrefs()
        shadowOf(context as Application).clearStartedServices()
    }

    @After
    fun tearDown() {
        try {
            activeServiceController?.destroy()
        } catch (_: Throwable) {
        }
        activeServiceController = null
        clearDePrefs()
        unmockkAll()
        db.close()
    }

    private fun clearDePrefs() {
        DirectBootAlarmCache.clear(context)
        context.createDeviceProtectedStorageContext()
            .getSharedPreferences("direct_boot_next_alarm", Context.MODE_PRIVATE)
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

    @Test
    fun `F1 RED unlocked FireWatchdogWorker must not start CE AlarmService when same occurrence already fired in BFU`() = runBlocking {
        val alarmId = 8L
        val scheduledAt = System.currentTimeMillis() - FireWatchdogPolicy.WATCHDOG_DELAY_MS
        val alarm = Alarm(
            id = alarmId,
            hour = 7,
            minute = 33,
            isEnabled = true,
            repeatDays = emptySet(),
            nextTriggerTime = scheduledAt,
            generation = 1,
            revision = 1
        )
        db.alarmDao().insert(alarm)

        // Step 1: Legitimate BFU delivery via DirectBootAlarmService while device is locked (LEGACY_ONLY / Gate OFF)
        shadowOf(context.getSystemService(UserManager::class.java)).setUserUnlocked(false)
        val bfuStartIntent = Intent(context, DirectBootAlarmService::class.java).apply {
            action = DirectBootAlarmService.ACTION_START
            putExtra(DirectBootAlarmReceiver.EXTRA_ALARM_ID, alarmId)
            putExtra(DirectBootAlarmReceiver.EXTRA_TRIGGER_TIME, scheduledAt)
            putExtra(DirectBootAlarmReceiver.EXTRA_TIME_LABEL, "07:33")
            putExtra(DirectBootAlarmReceiver.EXTRA_PLAY_DEFAULT_SOUND, false)
            putExtra(DirectBootAlarmReceiver.EXTRA_VIBRATION_ENABLED, false)
        }
        activeServiceController = Robolectric.buildService(DirectBootAlarmService::class.java, bfuStartIntent)
            .create()
            .startCommand(0, 0)

        assertTrue(
            "Precondition: DirectBootAlarmService must record DE fired witness",
            DirectBootAlarmCache.hasFiredWitness(context, alarmId, scheduledAt)
        )

        // Step 2: Device unlocks; CE incident table has deliveryCount == 0 for this occurrence
        shadowOf(context.getSystemService(UserManager::class.java)).setUserUnlocked(true)
        shadowOf(context as Application).clearStartedServices()
        assertEquals(0, incidentRepository.occurrenceDeliveryCount(alarmId, scheduledAt))

        // Step 3: FireWatchdogWorker runs post-unlock inside watchdog window
        val result = createWatchdogWorker(alarmId, scheduledAt).doWork()
        assertEquals(ListenableWorker.Result.success(), result)

        val startedService = shadowOf(context as Application).nextStartedService
        val refireIncidents = incidentRepository.getRecent(50)
            .filter { it.reasonCode == FireWatchdogPolicy.Decision.REFIRE.reasonCode }

        assertNull(
            "F1 RED: FireWatchdogWorker MUST NOT start CE AlarmService (${startedService?.component?.className}) when BFU already fired/owns occurrence ($alarmId @ $scheduledAt)",
            startedService
        )
        assertTrue(
            "F1 RED: FireWatchdogWorker MUST NOT emit FIRE_WATCHDOG_REFIRE for BFU-delivered occurrence",
            refireIncidents.isEmpty()
        )
    }

    @Test
    fun `Preservation oracle undelivered occurrence without BFU witness MUST still be rescued by FireWatchdogWorker`() = runBlocking {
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
        assertFalse(DirectBootAlarmCache.hasFiredWitness(context, alarmId, scheduledAt))
        assertEquals(0, incidentRepository.occurrenceDeliveryCount(alarmId, scheduledAt))

        val result = createWatchdogWorker(alarmId, scheduledAt).doWork()
        assertEquals(ListenableWorker.Result.success(), result)

        val startedService = shadowOf(context as Application).nextStartedService
        assertNotNull("Undelivered occurrence MUST still start AlarmService", startedService)
        assertEquals(AlarmService::class.java.name, startedService?.component?.className)
        assertTrue(
            incidentRepository.getRecent(50)
                .any { it.reasonCode == FireWatchdogPolicy.Decision.REFIRE.reasonCode }
        )
    }

    @Test
    fun `Preservation oracle DE fired witness for DIFFERENT occurrence triggerTime MUST NOT suppress current Watchdog rescue`() = runBlocking {
        val alarmId = 8L
        val scheduledAt = System.currentTimeMillis() - FireWatchdogPolicy.WATCHDOG_DELAY_MS
        val previousDayTrigger = scheduledAt - 86_400_000L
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
        DirectBootAlarmCache.recordFired(
            context = context,
            alarmId = alarmId,
            triggerTime = previousDayTrigger,
            firedAt = previousDayTrigger + 50L
        )
        assertFalse(DirectBootAlarmCache.hasFiredWitness(context, alarmId, scheduledAt))

        val result = createWatchdogWorker(alarmId, scheduledAt).doWork()
        assertEquals(ListenableWorker.Result.success(), result)

        val startedService = shadowOf(context as Application).nextStartedService
        assertNotNull("Other-occurrence DE witness MUST NOT block rescue of current occurrence", startedService)
        assertEquals(AlarmService::class.java.name, startedService?.component?.className)
    }
}
