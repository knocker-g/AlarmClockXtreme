package com.sysadmindoc.alarmclock.service

import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteFullException
import android.os.UserManager
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.data.preferences.AppSettings
import com.sysadmindoc.alarmclock.data.preferences.PreferencesManager
import com.sysadmindoc.alarmclock.data.repository.AlarmEventRepository
import com.sysadmindoc.alarmclock.directboot.outputauthority.SharedOutputAuthorityGate
import com.sysadmindoc.alarmclock.domain.P6eRig
import com.sysadmindoc.alarmclock.worker.BootRescheduleWorker
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import java.time.ZonedDateTime
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager
import org.robolectric.shadows.ShadowLooper

/** The automatic stop comes when nobody is there. It has to end the alarm also when nothing can be read or stored. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AutomaticStopStorageErrorTest {
    private lateinit var context: Context
    private lateinit var rig: P6eRig
    private val at = ZonedDateTime.now().withSecond(0).withNano(0)
    private val due = at.toInstant().toEpochMilli()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        shadowOf(context as Application).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(context.getSystemService(UserManager::class.java)).setUserUnlocked(true)
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        AlarmService.clearUiGuardsForTesting()
        AlarmServiceCallbackPolicy.defaultTracker.resetState()
        rig = P6eRig(context)
        rig.db.openHelper.writableDatabase.execSQL("INSERT INTO sqlite_sequence(name, seq) VALUES ('alarms', 90000)")
        rig.settings = AppSettings(autoSilenceMinutes = 1, repeatMissedAlarms = false)
        every { rig.prefs.isSettingsLoaded } returns true
        every { rig.prefs.enqueueActiveAlarmUpdate(any(), any(), any()) } answers {
            thirdArg<CompletableDeferred<PreferencesManager.ActiveAlarmUpdateResult>?>()?.complete(PreferencesManager.ActiveAlarmUpdateResult.COMMITTED)
            true
        }
    }

    @After
    fun tearDown() {
        ShadowLooper.idleMainLooper()
        AlarmService.activeAlarm.set(null)
        AlarmService.clearUiGuardsForTesting()
        AlarmServiceCallbackPolicy.defaultTracker.resetState()
        rig.db.close()
    }

    private val events by lazy { spyk(AlarmEventRepository(rig.db.alarmEventDao())) }
    private val alarms by lazy { spyk(rig.repository) }
    private val scheduler by lazy { spyk(rig.scheduler) }

    private fun service() = Robolectric.buildService(AlarmService::class.java).create().also {
        with(it.get()) {
            repository = alarms
            alarmScheduler = scheduler
            alarmIncidentRepository = rig.incidents
            eventRepository = events
            preferencesManager = rig.prefs
            outputAuthorityGate = SharedOutputAuthorityGate(bootCount = 10L, processSessionToken = "next").apply { isEnabled = false }
            webhookService = mockk(relaxed = true)
            wearNextAlarmBridge = mockk(relaxed = true)
            dismissActionExecutor = mockk(relaxed = true)
            weatherRepository = mockk(relaxed = true)
            calendarRepository = mockk(relaxed = true)
        }
    }

    private suspend fun alarm(name: String, enabled: Boolean = true) = rig.alarm(
        rig.repository.save(
            Alarm(
                hour = at.hour, minute = at.minute, label = name, specificDate = at.toLocalDate().toString(), ringtoneUri = "silent",
                vibrationEnabled = false, nextTriggerTime = due, isEnabled = enabled
            )
        )
    )

    private suspend fun waitUntil(what: String, condition: suspend () -> Boolean) = try {
        withTimeout(8_000L) { while (!condition()) { ShadowLooper.idleMainLooper(); delay(10L) } }
    } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
        throw AssertionError("Timed out: $what", e)
    }

    /** Rings one alarm up to its automatic stop, with [fault] set as soon as it rings. */
    private fun stopsWith(fault: (Alarm) -> Unit) = runBlocking {
        val only = alarm("only")
        val uncaught = CopyOnWriteArrayList<Throwable>()
        val before = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, error -> uncaught += error }
        val controller = service(); val service = controller.get()
        try {
            service.autoSilenceMinuteMillis = 1_500L
            service.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, only.id, due, AlarmFireDismissContract.fireId(only.id, due), expectedGeneration = only.generation), 0, 1
            )
            waitUntil("rings") { AlarmService.activeAlarm.get()?.alarmId == only.id }
            fault(only)
            runCatching { waitUntil("the service ends") { uncaught.isNotEmpty() || shadowOf(service).isStoppedBySelf } }
            assertEquals("The process must not end", emptyList<Throwable>(), uncaught.toList())
            assertTrue("The service ends", shadowOf(service).isStoppedBySelf)
            assertTrue(shadowOf(service).isForegroundStopped)
            assertNull(service.currentGeneration())
            assertTrue("The missed alarm is shown", shadowOf(context.getSystemService(NotificationManager::class.java)).allNotifications.isNotEmpty())
        } finally {
            controller.destroy()
            Thread.setDefaultUncaughtExceptionHandler(before)
        }
    }

    @Test
    fun withoutAnError() = stopsWith { }

    @Test
    fun theOutcomeCannotBeStored() = stopsWith { coEvery { events.record(any()) } throws SQLiteFullException("database or disk is full") }

    @Test
    fun theAlarmCannotBeRead() = stopsWith { coEvery { alarms.getById(it.id) } throws SQLiteException("disk I/O error") }

    @Test
    fun theNextTimeCannotBeStored() {
        stopsWith { coEvery { scheduler.handleAlarmFired(any(), any()) } throws SQLiteFullException("database or disk is full") }
        val retry = WorkManager.getInstance(context).getWorkInfosForUniqueWork(BootRescheduleWorker.RESERVATION_RETRY_WORK_NAME).get()
        assertEquals("The reservations are tried again", 1, retry.size)
    }
}
