package com.sysadmindoc.alarmclock.service

import android.app.Application
import android.content.Context
import android.os.UserManager
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import com.sysadmindoc.alarmclock.data.local.entity.AlarmEvent
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.data.preferences.AppSettings
import com.sysadmindoc.alarmclock.data.preferences.PreferencesManager
import com.sysadmindoc.alarmclock.data.repository.AlarmEventRepository
import com.sysadmindoc.alarmclock.directboot.outputauthority.SharedOutputAuthorityGate
import com.sysadmindoc.alarmclock.domain.P6eRig
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import java.time.ZonedDateTime
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

/** One alarm is being ended and waits for something to be stored. The next alarm that arrives meanwhile keeps the service and rings. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NextAlarmWhileEndingTest {
    private lateinit var context: Context
    private lateinit var rig: P6eRig
    private val at = ZonedDateTime.now().withSecond(0).withNano(0)
    private val due = at.toInstant().toEpochMilli()

    /** What is held back until the test lets it go, and whether it was reached. */
    private class Gate {
        val reached = CompletableDeferred<Unit>()
        val open = CompletableDeferred<Unit>()
        suspend fun pass() {
            reached.complete(Unit)
            open.await()
        }
    }

    private var heldAnswer: CompletableDeferred<PreferencesManager.ActiveAlarmUpdateResult>? = null
    private var holdAnswer = false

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
        rig.settings = AppSettings(autoSilenceMinutes = 0, repeatMissedAlarms = false)
        every { rig.prefs.isSettingsLoaded } returns true
        every { rig.prefs.enqueueActiveAlarmUpdate(any(), any(), any()) } answers {
            val answer = thirdArg<CompletableDeferred<PreferencesManager.ActiveAlarmUpdateResult>?>()
            if (holdAnswer && answer != null) heldAnswer = answer else answer?.complete(PreferencesManager.ActiveAlarmUpdateResult.COMMITTED)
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

    private fun service() = Robolectric.buildService(AlarmService::class.java).create().also {
        with(it.get()) {
            repository = alarms
            alarmScheduler = rig.scheduler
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

    private suspend fun settle() = repeat(60) { ShadowLooper.idleMainLooper(); delay(10L) }

    private fun AlarmService.start(alarm: Alarm, startId: Int) = onStartCommand(
        AlarmFireDismissContract.startServiceIntent(context, alarm.id, due, AlarmFireDismissContract.fireId(alarm.id, due), expectedGeneration = alarm.generation), 0, startId
    )

    private fun AlarmService.dismiss(alarm: Alarm, startId: Int) =
        onStartCommand(AlarmFireDismissContract.dismissServiceIntent(context, alarm.id, due, AlarmFireDismissContract.fireId(alarm.id, due)), 0, startId)

    private fun AlarmService.ringing() = currentGeneration()?.alarmId

    private fun assertRings(service: AlarmService, alarm: Alarm) {
        assertEquals("The next alarm is the one that rings", alarm.id, service.ringing())
        assertFalse("The service stays", shadowOf(service).isStoppedBySelf)
        assertFalse("It stays in the foreground", shadowOf(service).isForegroundStopped)
    }

    @Test
    fun arrivesWhileTheEndIsBeingStored_keepsRinging() = runBlocking {
        val first = alarm("first"); val next = alarm("next")
        val controller = service(); val service = controller.get()
        try {
            service.start(first, 1)
            waitUntil("first rings") { AlarmService.activeAlarm.get()?.alarmId == first.id }
            holdAnswer = true
            service.dismiss(first, 2)
            waitUntil("the end waits") { heldAnswer != null }
            holdAnswer = false
            service.start(next, 3)
            waitUntil("next rings") { AlarmService.activeAlarm.get()?.alarmId == next.id }
            heldAnswer!!.complete(PreferencesManager.ActiveAlarmUpdateResult.COMMITTED)
            settle()
            assertRings(service, next)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun arrivesWhileTheStopIsBeingRecorded_isNotForgotten() = runBlocking {
        val first = alarm("first"); val next = alarm("next")
        val record = Gate()
        coEvery { events.record(match { it.alarmId == first.id && it.action == AlarmEvent.ACTION_DISMISSED }) } coAnswers { record.pass(); 1L }
        val controller = service(); val service = controller.get()
        try {
            service.start(first, 1)
            waitUntil("first rings") { AlarmService.activeAlarm.get()?.alarmId == first.id }
            service.dismiss(first, 2)
            waitUntil("the end waits") { record.reached.isCompleted }
            service.start(next, 3)
            waitUntil("next rings") { service.ringing() == next.id }
            record.open.complete(Unit)
            settle()
            assertRings(service, next)
        } finally {
            record.open.complete(Unit)
            controller.destroy()
        }
    }

    /** The next alarm is still being looked up when the first one has ended completely. */
    private suspend fun lookedUpWhileTheFirstEnds(next: Alarm, then: suspend (AlarmService) -> Unit) {
        val first = alarm("first")
        val lookup = Gate()
        val controller = service(); val service = controller.get()
        try {
            service.start(first, 1)
            waitUntil("first rings") { AlarmService.activeAlarm.get()?.alarmId == first.id }
            coEvery { alarms.getById(next.id) } coAnswers { lookup.pass(); rig.alarm(next.id) }
            service.start(next, 2)
            waitUntil("next is looked up") { lookup.reached.isCompleted }
            service.dismiss(first, 3)
            waitUntil("first has ended") { rig.db.alarmEventDao().findRecentDismissedScheduledTimes(first.id).isNotEmpty() && service.ringing() == null }
            settle()
            assertFalse("The service waits for the decision", shadowOf(service).isStoppedBySelf)
            lookup.open.complete(Unit)
            then(service)
        } finally {
            lookup.open.complete(Unit)
            controller.destroy()
        }
    }

    @Test
    fun stillBeingLookedUp_ringsAfterwards() = runBlocking {
        val next = alarm("next")
        lookedUpWhileTheFirstEnds(next) { service ->
            waitUntil("next rings") { service.ringing() == next.id }
            settle()
            assertRings(service, next)
        }
    }

    @Test
    fun stillBeingLookedUp_andThenRefused_endsTheService() = runBlocking {
        lookedUpWhileTheFirstEnds(alarm("switched off", enabled = false)) { service ->
            waitUntil("the service ends") { shadowOf(service).isStoppedBySelf }
            assertNull(service.ringing())
            assertTrue(shadowOf(service).isForegroundStopped)
        }
    }

    @Test
    fun withoutANextAlarm_theServiceEndsAsBefore() = runBlocking {
        val only = alarm("only")
        val controller = service(); val service = controller.get()
        try {
            service.start(only, 1)
            waitUntil("rings") { AlarmService.activeAlarm.get()?.alarmId == only.id }
            service.dismiss(only, 2)
            waitUntil("the service ends") { shadowOf(service).isStoppedBySelf }
            assertTrue(shadowOf(service).isForegroundStopped)
            assertEquals("Only up to the last start it has seen", 2, shadowOf(service).stopSelfResultId)
        } finally {
            controller.destroy()
        }
    }
}
