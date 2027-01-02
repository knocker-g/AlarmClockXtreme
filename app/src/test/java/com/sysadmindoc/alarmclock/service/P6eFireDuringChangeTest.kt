package com.sysadmindoc.alarmclock.service

import android.app.Application
import android.content.Context
import android.os.UserManager
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.data.preferences.AppSettings
import com.sysadmindoc.alarmclock.data.preferences.PreferencesManager
import com.sysadmindoc.alarmclock.data.repository.AlarmEventRepository
import com.sysadmindoc.alarmclock.directboot.outputauthority.SharedOutputAuthorityGate
import com.sysadmindoc.alarmclock.domain.P6eRig
import io.mockk.every
import io.mockk.mockk
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.TimeZone
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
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

/** ACX Phase 4 P6-E: the real service and the real scheduler while the definition or the zone changes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class P6eFireDuringChangeTest {
    private lateinit var context: Context
    private lateinit var rig: P6eRig
    private val zone = TimeZone.getDefault()

    @Before
    fun setUp() {
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Tokyo"))
        context = ApplicationProvider.getApplicationContext()
        shadowOf(context as Application).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(context.getSystemService(UserManager::class.java)).setUserUnlocked(true)
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        AlarmService.clearUiGuardsForTesting()
        AlarmServiceCallbackPolicy.defaultTracker.resetState()
        rig = P6eRig(context)
        // The application under test has alarms of its own in the same AlarmManager.
        rig.db.openHelper.writableDatabase.execSQL("INSERT INTO sqlite_sequence(name, seq) VALUES ('alarms', 90000)")
        rig.settings = AppSettings(autoSilenceMinutes = 0, repeatMissedAlarms = false)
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
        TimeZone.setDefault(zone)
    }

    private fun service() = Robolectric.buildService(AlarmService::class.java).create().also {
        with(it.get()) {
            repository = rig.repository
            alarmScheduler = rig.scheduler
            alarmIncidentRepository = rig.incidents
            eventRepository = AlarmEventRepository(rig.db.alarmEventDao())
            preferencesManager = rig.prefs
            outputAuthorityGate = SharedOutputAuthorityGate(bootCount = 10L, processSessionToken = "p6e").apply { isEnabled = false }
            webhookService = mockk(relaxed = true)
            wearNextAlarmBridge = mockk(relaxed = true)
            dismissActionExecutor = mockk(relaxed = true)
            weatherRepository = mockk(relaxed = true)
            calendarRepository = mockk(relaxed = true)
        }
    }

    private suspend fun waitUntil(what: String, condition: suspend () -> Boolean) = try {
        withTimeout(8_000L) {
            while (!condition()) {
                ShadowLooper.idleMainLooper()
                delay(10L)
            }
        }
        ShadowLooper.idleMainLooper()
    } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
        throw AssertionError("Timed out: $what", e)
    }

    /** The start is announced before the alarm is looked up; until that is done, a changed definition rightly refuses it. */
    private suspend fun rings(id: Long) = AlarmService.activeAlarm.get()?.let { it.alarmId == id && rig.incidents.occurrenceDeliveryCount(id, it.scheduledAt) > 0 } == true

    private fun startIntent(alarm: Alarm, at: Long) = AlarmFireDismissContract.startServiceIntent(
        context, alarm.id, at, AlarmFireDismissContract.fireId(alarm.id, at), expectedGeneration = alarm.generation
    )

    /** What the calendar sync does with its one-time alarm, at the moment it is ringing. */
    @Test
    fun oneTimeAlarmRedefinedWhileRinging_keepsItsNewReservation() = runBlocking {
        val now = ZonedDateTime.now().withSecond(0).withNano(0)
        fun dated(at: ZonedDateTime) = Alarm(
            hour = at.hour, minute = at.minute, label = "cal", specificDate = at.toLocalDate().toString(), isEnabled = true,
            ringtoneUri = "silent", vibrationEnabled = false, profileName = "calendar_auto", nextTriggerTime = at.toInstant().toEpochMilli()
        )
        val id = rig.repository.save(dated(now))
        val rung = rig.alarm(id)
        val controller = service()
        val service = controller.get()
        try {
            service.onStartCommand(startIntent(rung, rung.nextTriggerTime), 0, 1)
            waitUntil("ringing") { rings(id) }

            val tomorrow = now.plusDays(1).plusMinutes(20)
            assertTrue(rig.scheduler.cancelSuspending(id))
            rig.repository.save(dated(tomorrow).copy(id = id, nextTriggerTime = 0L))
            rig.scheduler.schedule(rig.alarm(id))
            val expected = tomorrow.toInstant().toEpochMilli()
            assertEquals(listOf(expected), rig.os()[id])

            service.onStartCommand(
                AlarmFireDismissContract.dismissServiceIntent(context, id, rung.nextTriggerTime, AlarmFireDismissContract.fireId(id, rung.nextTriggerTime)), 0, 2
            )
            waitUntil("stopped") { rig.db.alarmEventDao().findRecentDismissedScheduledTimes(id).isNotEmpty() && AlarmService.activeAlarm.get() == null }
            repeat(50) { ShadowLooper.idleMainLooper(); delay(10L) }

            assertTrue("The new date stays on", rig.alarm(id).isEnabled)
            assertEquals(expected, rig.alarm(id).nextTriggerTime)
            assertEquals(listOf(expected), rig.os()[id])
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun oneTimeAlarmThatWasNotRedefined_isSwitchedOffAsBefore() = runBlocking {
        val now = ZonedDateTime.now().withSecond(0).withNano(0)
        val at = now.toInstant().toEpochMilli()
        val id = rig.repository.save(
            Alarm(hour = now.hour, minute = now.minute, specificDate = now.toLocalDate().toString(), ringtoneUri = "silent", vibrationEnabled = false, nextTriggerTime = at)
        )
        val controller = service()
        try {
            controller.get().onStartCommand(startIntent(rig.alarm(id), at), 0, 1)
            waitUntil("ringing") { rings(id) }
            controller.get().onStartCommand(AlarmFireDismissContract.dismissServiceIntent(context, id, at, AlarmFireDismissContract.fireId(id, at)), 0, 2)
            waitUntil("switched off") { !rig.alarm(id).isEnabled }
            assertNull(rig.os()[id])
        } finally {
            controller.destroy()
        }
    }

    /** AlarmManager delivers the time of the old zone before the recovery work has run. */
    @Test
    fun fireOfTheLeftZone_staysSilent_andTheNewTimeIsReserved() = runBlocking {
        val at = ZonedDateTime.now().withSecond(0).withNano(0)
        val stale = at.toInstant().toEpochMilli()
        val id = rig.create(rig.definition(hours = 0).copy(ringtoneUri = "silent", vibrationEnabled = false, nextTriggerTime = 0L))
        rig.db.alarmDao().update(rig.alarm(id).copy(nextTriggerTime = stale))
        TimeZone.setDefault(TimeZone.getTimeZone("Pacific/Honolulu"))
        val controller = service()
        try {
            controller.get().onStartCommand(startIntent(rig.alarm(id), stale), 0, 1)
            waitUntil("decision") { rig.alarm(id).nextTriggerTime != stale || AlarmService.activeAlarm.get()?.alarmId == id }
            repeat(50) { ShadowLooper.idleMainLooper(); delay(10L) }
            assertNull("The old time must not ring", AlarmService.activeAlarm.get())
            val next = rig.alarm(id).nextTriggerTime
            assertTrue(next > System.currentTimeMillis())
            assertEquals(rig.alarm(id).time, Instant.ofEpochMilli(next).atZone(ZoneId.systemDefault()).toLocalTime())
            assertEquals(listOf(next), rig.os()[id])
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun fireInTheSameZone_andFireWithoutPermissionToReplaceIt_ring() = runBlocking {
        for (moved in listOf(false, true)) {
            val at = ZonedDateTime.now().withSecond(0).withNano(0)
            val due = at.toInstant().toEpochMilli()
            val id = rig.create(rig.definition(hours = 0).copy(ringtoneUri = "silent", vibrationEnabled = false, nextTriggerTime = 0L))
            rig.db.alarmDao().update(rig.alarm(id).copy(nextTriggerTime = due))
            if (moved) {
                TimeZone.setDefault(TimeZone.getTimeZone("Pacific/Honolulu"))
                ShadowAlarmManager.setCanScheduleExactAlarms(false)
            }
            val controller = service()
            try {
                controller.get().onStartCommand(startIntent(rig.alarm(id), due), 0, 1)
                waitUntil("ringing, moved=$moved") { AlarmService.activeAlarm.get()?.alarmId == id }
                assertNotNull(AlarmService.activeAlarm.get())
            } finally {
                controller.destroy()
                AlarmService.activeAlarm.set(null)
            }
        }
    }

    /** The daily alarm rings, is moved two hours ahead meanwhile, and is then stopped or snoozed. */
    @Test
    fun dailyAlarmRedefinedWhileRinging_keepsTodaysNewTime_whetherStoppedOrSnoozed() = runBlocking {
        for (snooze in listOf(false, true)) {
            val at = ZonedDateTime.now().withSecond(0).withNano(0)
            val due = at.toInstant().toEpochMilli()
            val id = rig.create(rig.definition(hours = 0).copy(ringtoneUri = "silent", vibrationEnabled = false, nextTriggerTime = 0L))
            rig.db.alarmDao().update(rig.alarm(id).copy(nextTriggerTime = due))
            val controller = service()
            val service = controller.get()
            try {
                service.onStartCommand(startIntent(rig.alarm(id), due), 0, 1)
                waitUntil("ringing") { rings(id) }
                val later = at.plusHours(2)
                val expected = later.toInstant().toEpochMilli()
                rig.repository.update(rig.alarm(id).copy(hour = later.hour, minute = later.minute))
                rig.scheduler.schedule(rig.alarm(id))
                assertEquals(listOf(expected), rig.os()[id])

                val fireId = AlarmFireDismissContract.fireId(id, due)
                if (snooze) {
                    service.onStartCommand(AlarmFireDismissContract.snoozeServiceIntent(context, id, due, fireId), 0, 2)
                } else {
                    service.onStartCommand(AlarmFireDismissContract.dismissServiceIntent(context, id, due, fireId), 0, 2)
                    waitUntil("stopped") { AlarmService.activeAlarm.get() == null }
                }
                repeat(100) { ShadowLooper.idleMainLooper(); delay(10L) }
                println("P6E snooze=$snooze active=${AlarmService.activeAlarm.get()} next=${rig.alarm(id).nextTriggerTime - due} os=${rig.os()[id]?.map { it - due }}")
                assertEquals("snooze=$snooze: today's new time stays reserved", listOf(expected), rig.os()[id])
                if (snooze) assertNotNull("A refused snooze keeps ringing", AlarmService.activeAlarm.get())
            } finally {
                controller.destroy()
                AlarmService.activeAlarm.set(null)
            }
        }
    }
}
