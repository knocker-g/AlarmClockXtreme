package com.sysadmindoc.alarmclock.service

import android.Manifest
import android.app.Application
import android.content.Context
import android.media.AudioManager
import android.os.Looper
import android.os.UserManager
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.sysadmindoc.alarmclock.AlarmClockApp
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
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.time.Duration

/** The volume of the phone outlives the process. A ringing alarm must not leave its own step behind when the process ends. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AlarmVolumeRestoreTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val maxStep = audio.getStreamMaxVolume(AudioManager.STREAM_ALARM)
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
            outputAuthorityGate = SharedOutputAuthorityGate(bootCount = 10L, processSessionToken = "restore")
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
        AlarmService.activeAlarm.set(null)
        AlarmService.clearUiGuardsForTesting()
        AlarmServiceCallbackPolicy.resetState()
        AlarmFullScreenFallback.clearForTesting()
    }

    private fun field(name: String) = AlarmService::class.java.getDeclaredField(name).apply { isAccessible = true }

    private fun applyGain() {
        AlarmService::class.java.getDeclaredMethod("applyPlaybackGain").apply { isAccessible = true }.invoke(service)
    }

    private fun setStep(alarm: Alarm) {
        AlarmService::class.java.getDeclaredMethod("setConfiguredAlarmStreamVolume", Alarm::class.java)
            .apply { isAccessible = true }.invoke(service, alarm)
    }

    private fun alarm(id: Long) = Alarm(
        id = id, hour = 7, minute = 0, isEnabled = true, overrideSystemVolume = true, volume = 5,
        backupSoundEnabled = true, backupSoundDelaySec = 20,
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
        RecordingPlayer().also { field("alarmPlayback").set(service, it); setStep(alarm); applyGain() }
    }

    private fun step() = audio.getStreamVolume(AudioManager.STREAM_ALARM)

    private fun stop(id: Long, at: Long) {
        AlarmService::class.java.getDeclaredMethod("stopAlarmPlayback", AlarmGeneration::class.java)
            .apply { isAccessible = true }
            .invoke(service, AlarmGeneration(id, at, AlarmFireDismissContract.fireId(id, at)))
    }

    /** Nothing the ended process had in memory takes part. */
    private fun startProcess() = AlarmVolumeRestore.onProcessStart(context)

    private fun userSets(step: Int) = audio.setStreamVolume(AudioManager.STREAM_ALARM, step, 0)

    @Test
    fun processEndsWhileAnAlarmRings_theNextStartPutsTheVolumeBack() {
        userSets(6)
        ring(alarm(1L), 1_000_000L)
        assertEquals(1, step())

        startProcess()

        assertEquals(6, step())
        userSets(1)
        startProcess()
        assertEquals("Only once", 1, step())
    }

    @Test
    fun processEndsWhileTheBackupSoundPlays_theNextStartPutsTheVolumeBack() {
        userSets(6)
        ring(alarm(2L), 1_000_000L)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(21))
        assertEquals(maxStep, step())

        startProcess()

        assertEquals(6, step())
    }

    @Test
    fun volumeChangedByTheUserSinceThen_stays() {
        userSets(6)
        ring(alarm(3L), 1_000_000L)
        userSets(4)

        startProcess()

        assertEquals(4, step())
    }

    @Test
    fun alarmThatStoppedNormally_leavesNothingToPutBack() {
        userSets(6)
        ring(alarm(4L), 1_000_000L)
        stop(4L, 1_000_000L)
        assertEquals(6, step())
        userSets(1)

        startProcess()

        assertEquals(1, step())
    }

    @Test
    fun theAppPutsTheVolumeBack_evenBeforeTheFirstUnlock() {
        userSets(1)
        AlarmVolumeRestore.remember(context, original = 6, set = 1)
        val users = shadowOf(context.getSystemService(UserManager::class.java))
        users.setUserUnlocked(false)
        try {
            (context as AlarmClockApp).onCreate()
            assertEquals(6, step())
        } finally {
            users.setUserUnlocked(true)
            (context as AlarmClockApp).onTerminate()
        }
    }
}
