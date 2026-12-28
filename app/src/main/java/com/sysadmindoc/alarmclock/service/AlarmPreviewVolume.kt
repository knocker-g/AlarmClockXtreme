package com.sysadmindoc.alarmclock.service

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.util.Log
import kotlin.math.pow

/** The step of the alarm stream for an alarm volume in percent. */
internal fun alarmStreamStep(maxStep: Int, alarmVolume: Int): Int =
    (maxStep * alarmVolume / 100f).toInt().coerceIn(1, maxStep)

/**
 * A tone preview is as loud as the alarm. It never turns the phone down: if the process ended meanwhile, every later
 * alarm would stay quiet. The player makes up for a phone that is louder. Only a phone that is quieter than the alarm is
 * turned up for the preview and back afterwards, by [AlarmVolumeRestore] if the process ended meanwhile; an alarm that
 * starts meanwhile takes that step over and puts it back itself.
 */
internal object AlarmPreviewVolume {
    private var original: Int? = null
    private var set: Int = 0

    /** Returns the gain for the player, on top of the alarm volume. */
    @Synchronized
    fun begin(
        context: Context,
        alarmVolume: Int,
        loudnessDb: (AudioManager, Int) -> Float = ::speakerDb
    ): Float {
        if (original != null || alarmVolume <= 0 || AlarmService.activeAlarm.get() != null) return 1f
        val audio = context.getSystemService(AudioManager::class.java) ?: return 1f
        try {
            val before = audio.getStreamVolume(AudioManager.STREAM_ALARM)
            val step = alarmStreamStep(audio.getStreamMaxVolume(AudioManager.STREAM_ALARM), alarmVolume)
            if (before > step) {
                val gain = 10f.pow((loudnessDb(audio, step) - loudnessDb(audio, before)) / 20f)
                return if (gain > 0f && gain <= 1f) gain else 1f
            }
            if (before < step) {
                original = before
                set = step
                AlarmVolumeRestore.remember(context, before, step)
                audio.setStreamVolume(AudioManager.STREAM_ALARM, step, 0)
            }
        } catch (e: Exception) {
            Log.w("AlarmPreviewVolume", "Preview keeps the current alarm volume", e)
        }
        return 1f
    }

    /** Before Android 9 the loudness of a step is unknown; the preview is then louder than the alarm. */
    private fun speakerDb(audio: AudioManager, step: Int): Float =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            audio.getStreamVolumeDb(AudioManager.STREAM_ALARM, step, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
        } else {
            0f
        }

    @Synchronized
    fun end(context: Context) {
        val before = original ?: return
        original = null
        val audio = context.getSystemService(AudioManager::class.java) ?: return
        try {
            // Changed with the volume keys meanwhile: that is what the user wants now.
            if (audio.getStreamVolume(AudioManager.STREAM_ALARM) == set) {
                audio.setStreamVolume(AudioManager.STREAM_ALARM, before, 0)
            }
        } catch (e: Exception) {
            Log.w("AlarmPreviewVolume", "The alarm volume could not be put back", e)
        }
        AlarmVolumeRestore.finished(context)
    }

    /** For an alarm that starts now: the step to put back after it. */
    @Synchronized
    fun takeOver(audio: AudioManager): Int {
        val current = audio.getStreamVolume(AudioManager.STREAM_ALARM)
        val before = original
        original = null
        return if (before != null && current == set) before else current
    }
}
