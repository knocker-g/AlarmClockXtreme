package com.sysadmindoc.alarmclock.service

import android.Manifest
import android.app.Application
import android.content.Context
import android.media.AudioManager
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.sysadmindoc.alarmclock.data.local.AlarmDatabase
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.data.preferences.AppSettings
import com.sysadmindoc.alarmclock.data.preferences.PreferencesManager
import com.sysadmindoc.alarmclock.data.repository.AlarmIncidentRepository
import com.sysadmindoc.alarmclock.data.repository.AlarmRepository
import com.sysadmindoc.alarmclock.directboot.outputauthority.SharedOutputAuthorityGate
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
 * A phone call mutes the alarm. The app has no phone permission, so on Android 12 and later it reads the audio mode.
 * An app call does not mute: an app that forgets to leave its call mode must not silence the alarm.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CallMuteWithoutPhonePermissionTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private lateinit var db: AlarmDatabase
    private lateinit var controller: ServiceController<AlarmService>
    private lateinit var service: AlarmService

    private class RecordingPlayer : AlarmPlaybackPlayer {
        var gain = -1f
        override fun setVolume(left: Float, right: Float) { gain = left }
        override fun durationMs() = 0L
        override fun seekTo(positionMs: Long) = Unit
        override fun stopAndRelease() = Unit
    }

    @Before
    fun setUp() {
        shadowOf(context as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        reset()
        db = Room.inMemoryDatabaseBuilder(context, AlarmDatabase::class.java).allowMainThreadQueries().build()
        val preferences = mockk<PreferencesManager>(relaxed = true) {
            every { getCachedSettings() } returns AppSettings()
            coEvery { getCurrentSettings() } returns AppSettings()
            every { isSettingsLoaded } returns true
        }
        controller = Robolectric.buildService(AlarmService::class.java)
        service = controller.create().get().apply {
            repository = AlarmRepository(db, db.alarmDao(), db.alarmGroupDao())
            alarmIncidentRepository = AlarmIncidentRepository(db.alarmIncidentEventDao(), context)
            preferencesManager = preferences
            outputAuthorityGate = SharedOutputAuthorityGate(bootCount = 10L, processSessionToken = "call-mute")
                .apply { isEnabled = false }
            eventRepository = mockk(relaxed = true)
            webhookService = mockk(relaxed = true)
            wearNextAlarmBridge = mockk(relaxed = true)
            dismissActionExecutor = mockk(relaxed = true)
            weatherRepository = mockk(relaxed = true)
            calendarRepository = mockk(relaxed = true)
            alarmScheduler = mockk(relaxed = true) { every { canScheduleExactAlarms() } returns true }
        }
    }

    @After
    fun tearDown() {
        controller.destroy()
        db.close()
        reset()
    }

    private fun reset() {
        audio.mode = AudioManager.MODE_NORMAL
        AlarmService.activeAlarm.set(null)
        AlarmService.clearUiGuardsForTesting()
        AlarmServiceCallbackPolicy.resetState()
        AlarmFullScreenFallback.clearForTesting()
    }

    private fun field(name: String) = AlarmService::class.java.getDeclaredField(name).apply { isAccessible = true }

    private fun applyGain() {
        AlarmService::class.java.getDeclaredMethod("applyPlaybackGain").apply { isAccessible = true }.invoke(service)
    }

    private fun call(name: String) {
        AlarmService::class.java.getDeclaredMethod(name).apply { isAccessible = true }.invoke(service)
        ShadowLooper.idleMainLooper()
    }

    private fun mode(value: Int) {
        audio.mode = value
        ShadowLooper.idleMainLooper()
    }

    private fun alarm(id: Long) = Alarm(
        id = id, hour = 7, minute = 0, isEnabled = true, volume = 50,
        ringtoneUri = "silent", vibrationEnabled = false // the test puts its own player in place of the sound
    )

    private fun ring(alarm: Alarm, at: Long): RecordingPlayer = runBlocking {
        service.repository.save(alarm)
        val started = CompletableDeferred<Unit>()
        service.testStartAlarmCompletionLatch = started
        val fireId = AlarmFireDismissContract.fireId(alarm.id, at)
        service.onStartCommand(AlarmFireDismissContract.startServiceIntent(context, alarm.id, at, fireId), 0, 1)
        withTimeout(5_000L) {
            while (!started.isCompleted) {
                ShadowLooper.idleMainLooper()
                yield()
            }
        }
        call("registerCallObserver") // startAudio does this before it prepares a player
        RecordingPlayer().also { field("alarmPlayback").set(service, it); applyGain() }
    }

    private fun stop(id: Long, at: Long) {
        AlarmService::class.java.getDeclaredMethod("stopAlarmPlayback", AlarmGeneration::class.java)
            .apply { isAccessible = true }
            .invoke(service, AlarmGeneration(id, at, AlarmFireDismissContract.fireId(id, at)))
    }

    @Test
    fun incomingAndActiveCall_muteTheAlarm_andHangingUpRestoresIt() {
        val player = ring(alarm(1L), 1_000_000L)
        assertEquals(0.5f, player.gain, 0.0001f)

        mode(AudioManager.MODE_RINGTONE)
        assertEquals(0f, player.gain, 0.0001f)
        mode(AudioManager.MODE_IN_CALL)
        assertEquals(0f, player.gain, 0.0001f)
        mode(AudioManager.MODE_NORMAL)
        assertEquals(0.5f, player.gain, 0.0001f)
    }

    @Test
    fun alarmDuringACall_startsMuted_andHangingUpRestoresIt() {
        mode(AudioManager.MODE_IN_CALL)
        val player = ring(alarm(2L), 1_000_000L)
        assertEquals(0f, player.gain, 0.0001f)

        mode(AudioManager.MODE_NORMAL)
        assertEquals(0.5f, player.gain, 0.0001f)
    }

    @Test
    fun hangingUpBeforeThePlayerExists_doesNotLeaveTheAlarmMuted() {
        val player = ring(alarm(3L), 1_000_000L)
        mode(AudioManager.MODE_IN_CALL)
        field("alarmPlayback").set(service, null) // a fallback is being prepared
        mode(AudioManager.MODE_NORMAL)
        field("alarmPlayback").set(service, player)
        applyGain()

        assertEquals(0.5f, player.gain, 0.0001f)
    }

    @Test
    fun appCall_doesNotMuteTheAlarm() {
        mode(AudioManager.MODE_IN_COMMUNICATION)
        val player = ring(alarm(4L), 1_000_000L)

        assertEquals(0.5f, player.gain, 0.0001f)
    }

    @Test
    fun afterTheAlarmStopped_callsAreNoLongerObserved_andTheNextAlarmIsAudible() {
        ring(alarm(5L), 1_000_000L)
        mode(AudioManager.MODE_IN_CALL)
        stop(5L, 1_000_000L)
        mode(AudioManager.MODE_NORMAL)
        mode(AudioManager.MODE_IN_CALL)
        assertFalse(field("callMutedAudio").getBoolean(service))
        mode(AudioManager.MODE_NORMAL)

        assertEquals(0.5f, ring(alarm(6L), 2_000_000L).gain, 0.0001f)
    }
}
