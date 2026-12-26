package com.sysadmindoc.alarmclock.service

import android.content.Context
import android.media.AudioManager
import android.util.Log

/** The step of the alarm stream for an alarm volume in percent. */
internal fun alarmStreamStep(maxStep: Int, alarmVolume: Int): Int =
    (maxStep * alarmVolume / 100f).toInt().coerceIn(1, maxStep)

/**
 * A tone preview is as loud as the alarm: it uses the same step of the alarm stream, and puts the step of the user back
 * afterwards. An alarm that starts meanwhile takes that step over and puts it back itself.
 */
internal object AlarmPreviewVolume {
    private var original: Int? = null
    private var set: Int = 0

    @Synchronized
    fun begin(context: Context, alarmVolume: Int) {
        if (original != null || alarmVolume <= 0 || AlarmService.activeAlarm.get() != null) return
        val audio = context.getSystemService(AudioManager::class.java) ?: return
        try {
            val before = audio.getStreamVolume(AudioManager.STREAM_ALARM)
            val step = alarmStreamStep(audio.getStreamMaxVolume(AudioManager.STREAM_ALARM), alarmVolume)
            audio.setStreamVolume(AudioManager.STREAM_ALARM, step, 0)
            original = before
            set = step
        } catch (e: Exception) {
            Log.w("AlarmPreviewVolume", "Preview keeps the current alarm volume", e)
        }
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
