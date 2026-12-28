package com.sysadmindoc.alarmclock.service

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.Intent
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.sysadmindoc.alarmclock.data.local.AlarmDatabase
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.data.preferences.AppSettings
import com.sysadmindoc.alarmclock.data.preferences.PreferencesManager
import com.sysadmindoc.alarmclock.data.repository.AlarmIncidentRepository
import com.sysadmindoc.alarmclock.data.repository.AlarmRepository
import com.sysadmindoc.alarmclock.directboot.outputauthority.SharedOutputAuthorityGate
import com.sysadmindoc.alarmclock.domain.ScheduleOutcome
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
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
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

/**
 * The process ended while an alarm rang; the app shows that alarm again and the user stops or snoozes it. The command
 * comes with startForegroundService, and Android ends the process if the service never calls startForeground.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AlarmStopAfterProcessEndTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var db: AlarmDatabase
    private lateinit var controller: ServiceController<AlarmService>
    private lateinit var service: AlarmService
    private val id = 41L
    private val at = 1_800_000_000_000L
    private val fireId = AlarmFireDismissContract.fireId(id, at)

    @Before
    fun setUp() {
        shadowOf(context as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        reset()
        db = Room.inMemoryDatabaseBuilder(context, AlarmDatabase::class.java).allowMainThreadQueries().build()
        val preferences = mockk<PreferencesManager>(relaxed = true) {
            every { getCachedSettings() } returns AppSettings()
            coEvery { getCurrentSettings() } returns AppSettings()
            every { isSettingsLoaded } returns true
            every { enqueueActiveAlarmUpdate(any(), any(), any()) } answers {
                thirdArg<CompletableDeferred<PreferencesManager.ActiveAlarmUpdateResult>?>()
                    ?.complete(PreferencesManager.ActiveAlarmUpdateResult.COMMITTED)
                true
            }
        }
        controller = Robolectric.buildService(AlarmService::class.java)
        service = controller.create().get().apply {
            repository = AlarmRepository(db, db.alarmDao(), db.alarmGroupDao())
            alarmIncidentRepository = AlarmIncidentRepository(db.alarmIncidentEventDao(), context)
            preferencesManager = preferences
            outputAuthorityGate = SharedOutputAuthorityGate(bootCount = 10L, processSessionToken = "stop")
                .apply { isEnabled = false }
            eventRepository = mockk(relaxed = true)
            webhookService = mockk(relaxed = true)
            wearNextAlarmBridge = mockk(relaxed = true)
            dismissActionExecutor = mockk(relaxed = true)
            weatherRepository = mockk(relaxed = true)
            calendarRepository = mockk(relaxed = true)
            alarmScheduler = mockk(relaxed = true) {
                every { canScheduleExactAlarms() } returns true
                coEvery { scheduleSnoozeAt(any(), any(), any()) } answers { ScheduleOutcome.Armed(id, secondArg()) }
            }
        }
        runBlocking {
            service.repository.save(
                Alarm(id = id, hour = 7, minute = 0, isEnabled = true, ringtoneUri = "silent", vibrationEnabled = false)
            )
        }
    }

    @After
    fun tearDown() {
        controller.destroy()
        db.close()
        reset()
    }

    private fun reset() {
        AlarmService.activeAlarm.set(null)
        AlarmService.clearUiGuardsForTesting()
        AlarmServiceCallbackPolicy.resetState()
        AlarmFullScreenFallback.clearForTesting()
    }

    /** What the app restores from its settings when it is opened again. */
    private fun restoreInterruptedAlarm() = AlarmService.activeAlarm.set(
        AlarmService.Companion.ActiveAlarmSnapshot(id, at, fireId, firedAt = at, state = "FIRING", refireAt = 0L)
    )

    private fun await(done: CompletableDeferred<Unit>) = runBlocking {
        withTimeout(5_000L) {
            while (!done.isCompleted) {
                ShadowLooper.idleMainLooper()
                yield()
            }
        }
    }

    private fun send(intent: Intent, startId: Int = 1) {
        val done = CompletableDeferred<Unit>()
        service.testOnDismissActionCompletionLatch = done
        service.testOnSnoozeActionCompletionLatch = done
        service.onStartCommand(intent, 0, startId)
        await(done)
    }

    private fun assertAnsweredAndNothingLeft() {
        assertEquals(AlarmService.COMMAND_NOTIFICATION_ID, shadowOf(service).lastForegroundNotificationId)
        assertTrue(shadowOf(service).isForegroundStopped)
        assertNull(shadowOf(service).lastForegroundNotification)
        assertTrue(shadowOf(service).isStoppedBySelf)
    }

    @Test
    fun stop_ofAnInterruptedAlarm_answersTheForegroundStart() {
        restoreInterruptedAlarm()
        send(AlarmFireDismissContract.dismissServiceIntent(context, id, at, fireId))
        assertAnsweredAndNothingLeft()
    }

    @Test
    fun snooze_ofAnInterruptedAlarm_answersTheForegroundStart() {
        restoreInterruptedAlarm()
        send(AlarmFireDismissContract.snoozeServiceIntent(context, id, at, fireId, snoozeAtMillis = System.currentTimeMillis() + 300_000L))
        assertAnsweredAndNothingLeft()
    }

    @Test
    fun stop_ofAnAlarmThatIsOverAlready_answersTheForegroundStart() {
        send(AlarmFireDismissContract.dismissServiceIntent(context, id, at, fireId))
        assertAnsweredAndNothingLeft()
    }

    @Test
    fun stop_ofARingingAlarm_keepsItsOwnNotification() {
        val started = CompletableDeferred<Unit>()
        service.testStartAlarmCompletionLatch = started
        service.onStartCommand(AlarmFireDismissContract.startServiceIntent(context, id, at, fireId), 0, 1)
        await(started)
        send(AlarmFireDismissContract.dismissServiceIntent(context, id, at, fireId), startId = 2)
        assertEquals(AlarmService.NOTIFICATION_ID, shadowOf(service).lastForegroundNotificationId)
        assertTrue(shadowOf(service).isForegroundStopped)
        assertTrue(shadowOf(service).isStoppedBySelf)
    }
}
