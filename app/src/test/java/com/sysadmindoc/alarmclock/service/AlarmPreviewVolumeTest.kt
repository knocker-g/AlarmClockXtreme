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
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

/** A tone preview is as loud as the alarm, and leaves the alarm volume of the phone as it was. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AlarmPreviewVolumeTest {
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
            outputAuthorityGate = SharedOutputAuthorityGate(bootCount = 10L, processSessionToken = "preview")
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
        AlarmPreviewVolume.end(context)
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

    /** The step the phone uses for the alarm itself. */
    private fun stepOfAlarm(id: Long, volume: Int): Int {
        ring(alarm(id).copy(volume = volume), id * 1_000_000L)
        return step().also {
            stop(id, id * 1_000_000L)
            reset()
        }
    }

    /** A new process: nothing the ended one had in memory is left. */
    private fun startProcess() {
        AlarmPreviewVolume::class.java.getDeclaredField("original").apply { isAccessible = true }.set(null, null)
        AlarmVolumeRestore::class.java.getDeclaredField("inUse").apply { isAccessible = true }.setBoolean(null, false)
        AlarmVolumeRestore.putBack(context)
    }

    /** 10 dB for each step. */
    private val tenDb: (AudioManager, Int) -> Float = { _, step -> 10f * (step - maxStep) }

    @Test
    fun phoneLouderThanTheAlarm_isNeverTurnedDown_thePlayerIs() {
        audio.setStreamVolume(AudioManager.STREAM_ALARM, maxStep, 0)
        for ((id, volume) in listOf(11L to 5, 12L to 50, 13L to 100)) {
            val down = maxStep - stepOfAlarm(id, volume)
            val gain = AlarmPreviewVolume.begin(context, volume, tenDb)
            // A process that ends here leaves the phone as it was.
            assertEquals("$volume %", maxStep, step())
            assertEquals("$volume %", Math.pow(10.0, -down / 2.0).toFloat(), gain, 0.0001f)
            AlarmPreviewVolume.end(context)
            assertEquals(maxStep, step())
        }
    }

    @Test
    fun phoneQuieterThanTheAlarm_isTurnedUpForThePreviewOnly() {
        audio.setStreamVolume(AudioManager.STREAM_ALARM, 1, 0)
        val ofTheAlarm = stepOfAlarm(14L, 100)
        assertEquals(1f, AlarmPreviewVolume.begin(context, 100, tenDb), 0f)
        assertEquals(ofTheAlarm, step())
        AlarmPreviewVolume.end(context)
        assertEquals(1, step())
    }

    @Test
    fun unknownLoudness_leavesThePhoneAlone() {
        audio.setStreamVolume(AudioManager.STREAM_ALARM, maxStep, 0)
        for (db in listOf(Float.NaN, Float.NEGATIVE_INFINITY)) {
            assertEquals(1f, AlarmPreviewVolume.begin(context, 5, { _, _ -> db }), 0f)
            assertEquals(maxStep, step())
        }
    }

    @Test
    fun alarmDuringAPreview_putsTheStepOfTheUserBack() {
        audio.setStreamVolume(AudioManager.STREAM_ALARM, 3, 0)
        AlarmPreviewVolume.begin(context, 100)

        ring(alarm(2L), 1_000_000L)
        AlarmPreviewVolume.end(context)
        assertEquals("The end of the preview must not change the ringing alarm", 1, step())

        stop(2L, 1_000_000L)
        assertEquals(3, step())
    }

    @Test
    fun previewDuringAnAlarm_leavesItsVolumeAlone() {
        ring(alarm(3L), 1_000_000L)
        AlarmPreviewVolume.begin(context, 100)
        assertEquals(1, step())
        AlarmPreviewVolume.end(context)
        assertEquals(1, step())
    }

    @Test
    fun volumeKeysDuringAPreview_win() {
        audio.setStreamVolume(AudioManager.STREAM_ALARM, 3, 0)
        AlarmPreviewVolume.begin(context, 100)
        audio.setStreamVolume(AudioManager.STREAM_ALARM, 4, 0)
        AlarmPreviewVolume.end(context)
        assertEquals(4, step())
    }

    @Test
    fun processEndsWhileThePreviewIsTurnedUp_theNextStartPutsTheVolumeBack() {
        audio.setStreamVolume(AudioManager.STREAM_ALARM, 1, 0)
        AlarmPreviewVolume.begin(context, 100)
        assertEquals(maxStep, step())

        startProcess()

        assertEquals(1, step())
        audio.setStreamVolume(AudioManager.STREAM_ALARM, maxStep, 0)
        startProcess()
        assertEquals("Only once", maxStep, step())
    }

    @Test
    fun screenResumedDuringThePreview_leavesItsVolumeAlone() {
        audio.setStreamVolume(AudioManager.STREAM_ALARM, 1, 0)
        AlarmPreviewVolume.begin(context, 100)
        AlarmVolumeRestore.putBack(context)
        assertEquals(maxStep, step())
    }

    @Test
    fun previewThatEndedNormally_leavesNothingToPutBack() {
        audio.setStreamVolume(AudioManager.STREAM_ALARM, 1, 0)
        AlarmPreviewVolume.begin(context, 100)
        AlarmPreviewVolume.end(context)
        audio.setStreamVolume(AudioManager.STREAM_ALARM, maxStep, 0)

        startProcess()

        assertEquals(maxStep, step())
    }

    @Test
    fun processEndsInAnAlarmThatStartedDuringAPreview_theStepOfTheUserComesBack() {
        audio.setStreamVolume(AudioManager.STREAM_ALARM, 3, 0)
        AlarmPreviewVolume.begin(context, 100)
        ring(alarm(4L), 1_000_000L)
        AlarmPreviewVolume.end(context)
        assertEquals(1, step())

        startProcess()

        assertEquals(3, step())
    }
}
