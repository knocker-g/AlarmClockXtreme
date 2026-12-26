package com.sysadmindoc.alarmclock.service

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.UserManager
import android.os.Looper
import android.os.SystemClock
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.data.preferences.AppSettings
import com.sysadmindoc.alarmclock.data.preferences.PreferencesManager
import com.sysadmindoc.alarmclock.data.repository.AlarmEventRepository
import com.sysadmindoc.alarmclock.directboot.outputauthority.SharedOutputAuthorityGate
import com.sysadmindoc.alarmclock.domain.P6eRig
import com.sysadmindoc.alarmclock.domain.ScheduleAuthorityOwner
import io.mockk.every
import io.mockk.mockk
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.TimeZone
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

/**
 * ACX Phase 4 P6-F (R6): what the limit of the time zone check does. Within it a time of the left zone stays silent;
 * beyond it the alarm rings, because silence needs proof, and the recovery work afterwards leaves one reservation.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class P6fZoneCheckTimeoutTest {
    private lateinit var context: Context
    private lateinit var rig: P6eRig
    private val zone = TimeZone.getDefault()
    private val release = CompletableDeferred<Unit>()
    private var holder: Job? = null

    /** Alarms whose output has started. The active alarm is set earlier, for the placeholder notification. */
    private val rang = java.util.concurrent.CopyOnWriteArrayList<Long>()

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
        // On disk with a write-ahead log as in the app: a writer does not block readers.
        rig = P6eRig(context, onDisk = "p6f-zone.db")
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
        release.complete(Unit)
        runBlocking { holder?.cancelAndJoin() }
        ShadowLooper.idleMainLooper()
        AlarmService.activeAlarm.set(null)
        AlarmService.clearUiGuardsForTesting()
        AlarmServiceCallbackPolicy.defaultTracker.resetState()
        rig.db.close()
        context.deleteDatabase("p6f-zone.db")
        TimeZone.setDefault(zone)
    }

    private fun service() = Robolectric.buildService(AlarmService::class.java).create().also {
        with(it.get()) {
            repository = rig.repository
            alarmScheduler = rig.scheduler
            alarmIncidentRepository = rig.incidents
            eventRepository = AlarmEventRepository(rig.db.alarmEventDao())
            preferencesManager = rig.prefs
            outputAuthorityGate = SharedOutputAuthorityGate(bootCount = 10L, processSessionToken = "p6f").apply { isEnabled = false }
            webhookService = mockk(relaxed = true)
            wearNextAlarmBridge = mockk(relaxed = true)
            testBeforeAudioStartHook = { AlarmService.activeAlarm.get()?.let { active -> rang += active.alarmId } }
            dismissActionExecutor = mockk(relaxed = true)
            weatherRepository = mockk(relaxed = true)
            calendarRepository = mockk(relaxed = true)
        }
    }

    /** Moves the clock of the main thread, on which the service measures its limit, by 20 milliseconds. */
    private suspend fun tick() {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20))
        delay(2L)
    }

    /** The limit is only there to end a test that hangs. Returns the milliseconds of the main thread's clock. */
    private suspend fun waitUntil(what: String, condition: suspend () -> Boolean): Long = try {
        withTimeout(60_000L) {
            val start = SystemClock.uptimeMillis()
            while (!condition()) tick()
            SystemClock.uptimeMillis() - start
        }
    } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
        throw AssertionError("Hangs: $what", e)
    }

    private fun startIntent(alarm: Alarm, at: Long) = AlarmFireDismissContract.startServiceIntent(
        context, alarm.id, at, AlarmFireDismissContract.fireId(alarm.id, at), expectedGeneration = alarm.generation
    )

    /** An alarm whose time in Tokyo is now. */
    private suspend fun dueNow(edit: Alarm.() -> Alarm = { this }): Pair<Long, Long> {
        val due = ZonedDateTime.now().withSecond(0).withNano(0).toInstant().toEpochMilli()
        val id = rig.create(rig.definition(hours = 0).copy(ringtoneUri = "silent", vibrationEnabled = false, nextTriggerTime = 0L).edit())
        rig.db.alarmDao().update(rig.alarm(id).copy(nextTriggerTime = due))
        return id to due
    }

    private fun leaveTokyo() = TimeZone.setDefault(TimeZone.getTimeZone("Pacific/Honolulu"))

    /** Another run holds the recovery gate, or a database write, until [release]. */
    private suspend fun occupy(database: Boolean = false) {
        val held = CompletableDeferred<Unit>()
        holder = CoroutineScope(Dispatchers.IO).launch {
            if (database) {
                rig.db.withTransaction { held.complete(Unit); release.await() }
            } else {
                ScheduleAuthorityOwner.withAuthenticatedRecoveryGate(context, onBlocked = {}, block = { held.complete(Unit); release.await() })
            }
        }
        held.await()
    }

    private fun rings(id: Long) = id in rang

    @Test
    fun gateFreeAgainWithinTheLimit_oldTimeStaysSilent() = runBlocking {
        val (id, due) = dueNow()
        leaveTokyo()
        occupy()
        val controller = service()
        try {
            controller.get().onStartCommand(startIntent(rig.alarm(id), due), 0, 1)
            val start = SystemClock.uptimeMillis()
            while (SystemClock.uptimeMillis() - start < 3_900L) tick()
            assertFalse("Undecided just before the limit", rings(id))
            assertEquals(due, rig.alarm(id).nextTriggerTime)
            release.complete(Unit)
            holder!!.join()
            // The main thread's clock stands still: the check itself has to end within the rest of the limit.
            withTimeout(60_000L) { while (rig.os()[id] == listOf(due) || rig.alarm(id).nextTriggerTime == due) delay(5L) }
            // So does the answer: moving the clock here would let the limit pass first on a slow machine.
            withTimeout(60_000L) {
                while (AlarmService.activeAlarm.get() != null) {
                    shadowOf(Looper.getMainLooper()).idle()
                    delay(5L)
                }
            }
            repeat(300) { tick() }
            assertFalse("The time of the left zone must not ring", rings(id))
            assertEquals(listOf(rig.alarm(id).nextTriggerTime), rig.os()[id])
        } finally {
            controller.destroy()
        }
    }

    /** Also without any zone change, the sound does not wait for a record that cannot be written yet. */
    @Test
    fun databaseLocked_soundStartsAtOnce() = runBlocking<Unit> {
        val (id, due) = dueNow()
        occupy(database = true)
        val controller = service()
        try {
            controller.get().onStartCommand(startIntent(rig.alarm(id), due), 0, 1)
            val after = waitUntil("sound while the database is locked") { rings(id) }
            assertTrue("Waited $after ms", after < 3_900L)
            release.complete(Unit)
            holder!!.join()
            // Nothing is lost: the records are written afterwards.
            waitUntil("records") { rig.incidents.getRecent(50).any { it.alarmId == id && it.reasonCode == "ALARM_NOTIFICATION_POSTED" } }
        } finally {
            controller.destroy()
        }
    }

    /** Takes a minute, the shortest automatic stop there is. The stop used to end the process instead of the alarm. */
    @Test
    fun automaticStop_endsTheAlarmAndTheService() = runBlocking<Unit> {
        rig.settings = AppSettings(autoSilenceMinutes = 1, repeatMissedAlarms = false)
        val (id, due) = dueNow()
        val controller = service()
        try {
            controller.get().onStartCommand(startIntent(rig.alarm(id), due), 0, 1)
            waitUntil("ringing") { rings(id) }
            assertFalse(shadowOf(controller.get()).isStoppedBySelf)
            withTimeout(120_000L) {
                while (!shadowOf(controller.get()).isStoppedBySelf) {
                    shadowOf(Looper.getMainLooper()).idle()
                    delay(20L)
                }
            }
            assertEquals(null, AlarmService.activeAlarm.get())
            assertTrue(shadowOf(controller.get()).isForegroundStopped)
            assertTrue(rig.incidents.getRecent(50).any { it.alarmId == id && it.reasonCode == "AUTO_SILENCED_AFTER_1_MINUTES" })
        } finally {
            controller.destroy()
        }
    }

    private fun beyondTheLimit(database: Boolean) = runBlocking {
        val (id, due) = dueNow()
        val (other, _) = dueNow()
        leaveTokyo()
        occupy(database)
        val controller = service()
        try {
            controller.get().onStartCommand(startIntent(rig.alarm(id), due), 0, 1)
            val after = waitUntil("ringing while the other run still holds on") { rings(id) }
            println("P6F-R6 database=$database rang after $after ms")
            assertTrue("Not before the limit: $after", after >= 3_900L)
            assertTrue("Right after the limit: $after", after < 6_000L)
            release.complete(Unit)
            holder!!.join()
            controller.get().onStartCommand(
                AlarmFireDismissContract.dismissServiceIntent(context, id, due, AlarmFireDismissContract.fireId(id, due)), 0, 2
            )
            waitUntil("stopped") { AlarmService.activeAlarm.get() == null }
        } finally {
            controller.destroy()
        }
        rig.boot(Intent.ACTION_TIMEZONE_CHANGED, force = true)
        for (alarmId in listOf(id, other)) {
            val next = rig.alarm(alarmId).nextTriggerTime
            assertTrue(next > System.currentTimeMillis())
            assertEquals("The set local time", rig.alarm(alarmId).time, Instant.ofEpochMilli(next).atZone(ZoneId.systemDefault()).toLocalTime())
            assertEquals("One reservation, none of the old zone", listOf(next), rig.os()[alarmId])
        }
    }

    @Test
    fun gateHeldBeyondTheLimit_rings_andTheRecoveryLeavesOneReservation() = beyondTheLimit(database = false)

    @Test
    fun databaseLockedBeyondTheLimit_rings_andTheRecoveryLeavesOneReservation() = beyondTheLimit(database = true)

    /** Only a delivery that can belong to the left zone waits at all. */
    @Test
    fun otherDeliveries_ringWithoutWaitingForTheGate() = runBlocking {
        val cases = listOf<Pair<Boolean, Alarm.() -> Alarm>>(
            false to { this },
            true to { copy(timezonePolicy = Alarm.TIMEZONE_POLICY_FIXED, fixedTimezoneId = "Asia/Tokyo") }
        )
        val due = cases.map { (_, edit) -> dueNow(edit) }
        occupy()
        cases.forEachIndexed { i, (moved, _) ->
            if (moved) leaveTokyo()
            val (id, at) = due[i]
            val controller = service()
            try {
                controller.get().onStartCommand(startIntent(rig.alarm(id), at), 0, 1)
                val after = waitUntil("ringing, case $i") { rings(id) }
                assertTrue("Case $i waited $after ms", after < 3_900L)
            } finally {
                controller.destroy()
                AlarmService.activeAlarm.set(null)
            }
        }
    }
}
