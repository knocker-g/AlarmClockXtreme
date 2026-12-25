package com.sysadmindoc.alarmclock.service

import android.app.Application
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.os.UserManager
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import com.sysadmindoc.alarmclock.AlarmClockApp
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.data.preferences.AppSettings
import com.sysadmindoc.alarmclock.data.preferences.PreferencesManager
import com.sysadmindoc.alarmclock.data.repository.AlarmEventRepository
import com.sysadmindoc.alarmclock.directboot.outputauthority.SharedOutputAuthorityGate
import com.sysadmindoc.alarmclock.domain.AlarmScheduler
import com.sysadmindoc.alarmclock.domain.P6eRig
import com.sysadmindoc.alarmclock.ui.alarmfiring.AlarmFiringActivity
import dagger.hilt.android.EntryPointAccessors
import io.mockk.every
import io.mockk.mockk
import java.time.Duration
import java.time.ZonedDateTime
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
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
import org.robolectric.android.controller.ActivityController
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager
import org.robolectric.shadows.ShadowKeyguardManager
import org.robolectric.shadows.ShadowLooper
import org.robolectric.util.ReflectionHelpers

/** ACX Phase 4 P6-G: the real ringing screen while the real service ends its alarm by another way than the screen. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class P6gFiringScreenTest {
    private lateinit var app: Application
    private lateinit var rig: P6eRig
    private lateinit var service: ServiceController<AlarmService>
    private val screens = mutableListOf<ActivityController<AlarmFiringActivity>>()
    private val entryPoint get() = EntryPointAccessors.fromApplication(app, AlarmClockApp.AppEntryPoint::class.java)
    private var startId = 0

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(app.getSystemService(UserManager::class.java)).setUserUnlocked(true)
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        AlarmService.clearUiGuardsForTesting()
        AlarmServiceCallbackPolicy.defaultTracker.resetState()
        rig = P6eRig(app)
        rig.db.openHelper.writableDatabase.execSQL("INSERT INTO sqlite_sequence(name, seq) VALUES ('alarms', 90000)")
        rig.settings = AppSettings(autoSilenceMinutes = 0, repeatMissedAlarms = false)
        every { rig.prefs.isSettingsLoaded } returns true
        every { rig.prefs.enqueueActiveAlarmUpdate(any(), any(), any()) } answers {
            thirdArg<CompletableDeferred<PreferencesManager.ActiveAlarmUpdateResult>?>()?.complete(PreferencesManager.ActiveAlarmUpdateResult.COMMITTED)
            true
        }
        service = service()
    }

    @After
    fun tearDown() {
        screens.forEach { it.destroy() }
        service.destroy()
        ShadowLooper.idleMainLooper()
        AlarmService.activeAlarm.set(null)
        AlarmService.clearUiGuardsForTesting()
        AlarmServiceCallbackPolicy.defaultTracker.resetState()
        rig.db.close()
    }

    private fun service() = Robolectric.buildService(AlarmService::class.java).create().also {
        with(it.get()) {
            repository = rig.repository
            alarmScheduler = rig.scheduler
            alarmIncidentRepository = rig.incidents
            eventRepository = AlarmEventRepository(rig.db.alarmEventDao())
            preferencesManager = rig.prefs
            outputAuthorityGate = SharedOutputAuthorityGate(bootCount = 10L, processSessionToken = "p6g").apply { isEnabled = false }
            webhookService = mockk(relaxed = true)
            wearNextAlarmBridge = mockk(relaxed = true)
            dismissActionExecutor = mockk(relaxed = true)
            weatherRepository = mockk(relaxed = true)
            calendarRepository = mockk(relaxed = true)
        }
    }

    private suspend fun settle(millis: Long = 600L) = repeat((millis / 20).toInt()) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20))
        delay(5L)
    }

    private suspend fun waitUntil(what: String, condition: suspend () -> Boolean) = try {
        withTimeout(60_000L) {
            while (!condition()) {
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20))
                delay(5L)
            }
        }
    } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
        throw AssertionError("Did not happen: $what", e)
    }

    private class Ringing(val id: Long, val at: Long) {
        val fireId = AlarmFireDismissContract.fireId(id, at)
    }

    /** An alarm that rings, known to the service's database and to the one the screen reads. */
    private suspend fun ring(edit: Alarm.() -> Alarm = { this }): Ringing {
        val due = ZonedDateTime.now().withSecond(0).withNano(0).toInstant().toEpochMilli()
        val id = rig.create(rig.definition(hours = 0).copy(ringtoneUri = "silent", vibrationEnabled = false, nextTriggerTime = 0L).edit())
        rig.db.alarmDao().update(rig.alarm(id).copy(nextTriggerTime = due, isEnabled = true))
        entryPoint.alarmRepository().save(rig.alarm(id))
        val ringing = Ringing(id, due)
        send(AlarmFireDismissContract.startServiceIntent(app, id, due, ringing.fireId, expectedGeneration = rig.alarm(id).generation))
        waitUntil("$id rings") { AlarmService.activeAlarm.get()?.alarmId == id && service.get().currentAlarmId == id }
        settle(200L)
        return ringing
    }

    private fun send(intent: Intent) = service.get().onStartCommand(intent, 0, ++startId)
    private fun stopIntent(of: Ringing) = AlarmFireDismissContract.dismissServiceIntent(app, of.id, of.at, of.fireId)
    private fun snoozeIntent(of: Ringing) = AlarmFireDismissContract.snoozeServiceIntent(app, of.id, of.at, of.fireId)

    private suspend fun open(of: Ringing): ActivityController<AlarmFiringActivity> {
        val controller = Robolectric.buildActivity(
            AlarmFiringActivity::class.java, AlarmFireDismissContract.firingActivityIntent(app, of.id, of.at, of.fireId)
        ).create().start().resume()
        screens += controller
        settle()
        assertFalse("The screen of a ringing alarm stays open", controller.get().isFinishing)
        return controller
    }

    private val ActivityController<AlarmFiringActivity>.closed get() = get().isFinishing

    private fun startedScreens() = generateSequence { shadowOf(app).nextStartedActivity }
        .filter { it.component?.className == AlarmFiringActivity::class.java.name }.toList()

    private fun stopFromNotification(owner: Boolean) = runBlocking<Unit> {
        rig.ownerActive = owner
        val alarm = ring()
        val screen = open(alarm)
        send(stopIntent(alarm))
        waitUntil("the screen closes") { screen.closed }
        waitUntil("the service ends") { shadowOf(service.get()).isStoppedBySelf }
        assertNull(AlarmService.activeAlarm.get())
    }

    private fun snoozeFromNotification(owner: Boolean) = runBlocking<Unit> {
        rig.ownerActive = owner
        val alarm = ring()
        val screen = open(alarm)
        send(snoozeIntent(alarm))
        waitUntil("the screen closes") { screen.closed }
        assertEquals("SNOOZED", AlarmService.activeAlarm.get()?.state)
        assertNotNull("The snooze stays registered", rig.os()[alarm.id])
    }

    @Test fun stopFromNotification_closesTheScreen_legacy() = stopFromNotification(owner = false)
    @Test fun stopFromNotification_closesTheScreen_owner() = stopFromNotification(owner = true)
    @Test fun snoozeFromNotification_closesTheScreen_legacy() = snoozeFromNotification(owner = false)
    @Test fun snoozeFromNotification_closesTheScreen_owner() = snoozeFromNotification(owner = true)

    /** G7 on the phone: the request brought the PIN page up over the ringing page, so nobody could stop the alarm there. */
    @Test
    fun ringingScreenOverTheLock_doesNotAskForThePin() = runBlocking<Unit> {
        locked {
            val alarm = ring()
            val screen = open(alarm)
            assertFalse("The PIN page would cover the stop button", unlockRequested())
            screen.pause().resume()
            settle()
            assertFalse(unlockRequested())
            assertTrue("Shown over the lock", shadowOf(screen.get()).showWhenLocked)
        }
    }

    /** The permission page cannot be shown over the lock, so this alarm still needs the unlock first. */
    @Test
    fun missingPermissionOfAChallenge_asksForThePin() = runBlocking<Unit> {
        locked {
            open(ring { copy(challengeType = "WALK_STEPS") })
            waitUntil("the unlock is requested") { unlockRequested() }
        }
    }

    private suspend fun locked(block: suspend () -> Unit) {
        val keyguard = shadowOf(app.getSystemService(KeyguardManager::class.java))
        keyguard.setKeyguardLocked(true)
        keyguard.setIsKeyguardSecure(true)
        try {
            block()
        } finally {
            keyguard.setKeyguardLocked(false)
            keyguard.setIsKeyguardSecure(false)
        }
    }

    /** The shadow keeps the callback of an open request until the keyguard goes away. */
    private fun unlockRequested() =
        ReflectionHelpers.getStaticField<Any?>(ShadowKeyguardManager::class.java, "callback") != null

    @Test
    fun automaticStop_closesTheScreen() = runBlocking<Unit> {
        rig.settings = AppSettings(autoSilenceMinutes = 1, repeatMissedAlarms = false)
        val alarm = ring()
        val screen = open(alarm)
        waitUntil("the screen closes") { screen.closed }
        waitUntil("the service ends") { shadowOf(service.get()).isStoppedBySelf }
    }

    /** Snoozes are used up and a challenge guards the stop: the alarm keeps ringing, so its screen has to stay. */
    @Test
    fun refusedSnooze_keepsTheScreen() = runBlocking<Unit> {
        val alarm = ring { copy(maxSnoozeCount = 1, challengeType = "MATH_EASY") }
        val screen = open(alarm)
        service.get().currentSnoozeCount = 1
        send(snoozeIntent(alarm))
        waitUntil("refused") { rig.incidents.getRecent(50).any { it.reasonCode == "SNOOZE_CAP_REACHED" } }
        settle()
        assertFalse(screen.closed)
        assertEquals("FIRING", AlarmService.activeAlarm.get()?.state)
    }

    @Test
    fun stoppedWhileTheScreenIsOff_closesTheScreen() = runBlocking<Unit> {
        val alarm = ring()
        val screen = open(alarm)
        screen.pause().stop()
        send(stopIntent(alarm))
        waitUntil("the screen closes") { screen.closed }
    }

    @Test
    fun stoppedWhileTheScreenIsRecreated_doesNotComeBack() = runBlocking<Unit> {
        val alarm = ring()
        val screen = open(alarm)
        val state = android.os.Bundle()
        screen.pause().stop().saveInstanceState(state)
        send(stopIntent(alarm))
        waitUntil("stopped") { AlarmService.activeAlarm.get() == null }
        val again = Robolectric.buildActivity(
            AlarmFiringActivity::class.java, AlarmFireDismissContract.firingActivityIntent(app, alarm.id, alarm.at, alarm.fireId)
        ).create(state)
        screens += again
        settle()
        assertTrue(again.closed)
    }

    @Test
    fun stopAndSnoozeTogether_andRepeatedStops_endOnce() = runBlocking<Unit> {
        val alarm = ring()
        val screen = open(alarm)
        send(stopIntent(alarm))
        send(snoozeIntent(alarm))
        send(stopIntent(alarm))
        send(stopIntent(alarm))
        waitUntil("the screen closes") { screen.closed }
        settle()
        val snoozed = AlarmService.activeAlarm.get()?.state == "SNOOZED"
        val stops = rig.db.alarmEventDao().findRecentDismissedScheduledTimes(alarm.id).size
        assertTrue("Either stopped once or snoozed: stops=$stops snoozed=$snoozed", if (snoozed) stops == 0 else stops == 1)
    }

    /** The next alarm takes over: its own screen replaces the old one, and nothing old acts on it. */
    @Test
    fun anotherAlarmRings_itsScreenTakesOver_andOldActionsDoNotReachIt() = runBlocking<Unit> {
        val first = ring()
        val screen = open(first)
        startedScreens()
        val second = ring()
        waitUntil("the old screen closes") { screen.closed }
        settle()
        val started = startedScreens()
        assertTrue("A screen for the second alarm", started.isNotEmpty())
        assertTrue(started.all { it.getLongExtra(AlarmScheduler.EXTRA_ALARM_ID, -1L) == second.id })
        val newScreen = open(second)
        send(stopIntent(first))
        send(snoozeIntent(first))
        settle()
        assertEquals(second.id, AlarmService.activeAlarm.get()?.alarmId)
        assertEquals("FIRING", AlarmService.activeAlarm.get()?.state)
        assertFalse("The second alarm still rings", newScreen.closed)
        send(stopIntent(second))
        waitUntil("the second screen closes") { newScreen.closed }
    }

    /** The end of the first alarm must not be taken for the end of the one after it. */
    @Test
    fun screenOfTheNextOccurrence_isNotClosedByTheEarlierEnd() = runBlocking<Unit> {
        val first = ring()
        val screen = open(first)
        send(stopIntent(first))
        waitUntil("the screen closes") { screen.closed }
        waitUntil("the service ends") { shadowOf(service.get()).isStoppedBySelf }
        service.destroy()
        service = service()
        val second = ring()
        val next = open(second)
        AlarmService.markActionUiClosing(AlarmGeneration(first.id, first.at, first.fireId), "DISMISSED")
        settle()
        assertFalse(next.closed)
    }

    /** The calendar sync moves its one-time alarm while it rings; the screen then ends the occurrence that rings. */
    @Test
    fun oneTimeAlarmChangedWhileRinging_theScreenCloses_andTheNewDateStays() = runBlocking<Unit> {
        val now = ZonedDateTime.now().withSecond(0).withNano(0)
        val alarm = ring {
            copy(repeatDays = emptySet(), scheduleKind = Alarm.SCHEDULE_KIND_ONE_TIME, specificDate = now.toLocalDate().toString(), hour = now.hour, minute = now.minute)
        }
        val screen = open(alarm)
        val tomorrow = now.plusDays(1).plusMinutes(20)
        assertTrue(rig.scheduler.cancelSuspending(alarm.id))
        rig.repository.save(
            rig.alarm(alarm.id).copy(
                specificDate = tomorrow.toLocalDate().toString(), hour = tomorrow.hour, minute = tomorrow.minute, isEnabled = true, nextTriggerTime = 0L
            )
        )
        rig.scheduler.schedule(rig.alarm(alarm.id))
        settle()
        assertFalse("It still rings", screen.closed)
        send(stopIntent(alarm))
        waitUntil("the screen closes") { screen.closed }
        waitUntil("the service ends") { shadowOf(service.get()).isStoppedBySelf }
        assertTrue(rig.alarm(alarm.id).isEnabled)
        assertEquals(listOf(tomorrow.toInstant().toEpochMilli()), rig.os()[alarm.id])
    }

    /** The old notification is used again after tomorrow's reservation was made. */
    @Test
    fun oldActionsAfterTheNextReservation_changeNothing() = runBlocking<Unit> {
        val alarm = ring()
        val screen = open(alarm)
        send(stopIntent(alarm))
        waitUntil("the screen closes") { screen.closed }
        waitUntil("the next one is reserved") { rig.os()[alarm.id]?.singleOrNull()?.let { it > alarm.at } == true }
        waitUntil("the service ends") { shadowOf(service.get()).isStoppedBySelf }
        val next = rig.os()[alarm.id]
        startedScreens()
        service.destroy()
        service = service()
        send(stopIntent(alarm))
        send(snoozeIntent(alarm))
        settle()
        assertEquals(next, rig.os()[alarm.id])
        assertNull(AlarmService.activeAlarm.get())
        assertEquals(emptyList<Intent>(), startedScreens())
    }

    /** The process died while ringing. The system brings the screen back; the notification then stops the alarm. */
    @Test
    fun afterProcessRecreation_stopFromNotificationClosesTheScreen() = runBlocking<Unit> {
        val alarm = ring()
        val snapshot = AlarmService.activeAlarm.get()!!
        val saved = CompletableDeferred<PreferencesManager.ActiveAlarmUpdateResult>()
        entryPoint.preferencesManager().enqueueActiveAlarmUpdate(snapshot, AlarmGeneration(alarm.id, alarm.at, alarm.fireId), saved)
        saved.await()
        rig.settings = rig.settings.copy(
            activeAlarmId = alarm.id, activeAlarmScheduledAt = alarm.at, activeAlarmFireId = alarm.fireId,
            activeAlarmFiredAt = snapshot.firedAt, activeAlarmState = "FIRING"
        )
        service.destroy()
        AlarmService.activeAlarm.set(null)
        AlarmService.clearUiGuardsForTesting()
        AlarmServiceCallbackPolicy.defaultTracker.resetState()
        service = service()
        try {
            val screen = open(alarm)
            send(stopIntent(alarm))
            waitUntil("the screen closes") { screen.closed }
        } finally {
            val cleared = CompletableDeferred<PreferencesManager.ActiveAlarmUpdateResult>()
            entryPoint.preferencesManager().enqueueActiveAlarmUpdate(null, AlarmGeneration(alarm.id, alarm.at, alarm.fireId), cleared)
            cleared.await()
        }
    }
}
