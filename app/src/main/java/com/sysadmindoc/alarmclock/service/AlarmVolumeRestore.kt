package com.sysadmindoc.alarmclock.service

import android.content.Context
import android.content.SharedPreferences
import android.media.AudioManager
import android.util.Log

/**
 * The alarm volume the user had before a ringing alarm changed it. It is kept on disk, because the volume of the phone
 * outlives the process: without it, a process that ends while an alarm rings leaves later alarms at the step of that one.
 */
internal object AlarmVolumeRestore {
    private const val ORIGINAL = "original"
    private const val SET = "set"

    /** Readable before the first unlock: the process can start then, after a reboot. */
    private fun store(context: Context): SharedPreferences =
        (if (context.isDeviceProtectedStorage) context else context.createDeviceProtectedStorageContext())
            .getSharedPreferences("alarm_volume_restore", Context.MODE_PRIVATE)

    /** Call before the volume is changed. A failure must not keep the alarm from ringing. */
    fun remember(context: Context, original: Int, set: Int) {
        try {
            store(context).edit().putInt(ORIGINAL, original).putInt(SET, set).commit()
        } catch (e: Exception) {
            Log.w("AlarmVolumeRestore", "The alarm volume could not be saved", e)
        }
    }

    /** Call after the volume was put back. */
    fun forget(context: Context) {
        try {
            store(context).edit().clear().commit()
        } catch (e: Exception) {
            Log.w("AlarmVolumeRestore", "The saved alarm volume could not be removed", e)
        }
    }

    /** Only for the start of the process, when nothing can ring yet. */
    fun onProcessStart(context: Context) {
        try {
            val store = store(context)
            if (!store.contains(ORIGINAL)) return
            val audio = context.getSystemService(AudioManager::class.java) ?: return
            // Changed since then: that is what the user wants now.
            if (audio.getStreamVolume(AudioManager.STREAM_ALARM) == store.getInt(SET, -1)) {
                val max = audio.getStreamMaxVolume(AudioManager.STREAM_ALARM)
                audio.setStreamVolume(AudioManager.STREAM_ALARM, store.getInt(ORIGINAL, max).coerceIn(0, max), 0)
            }
            forget(context)
        } catch (e: Exception) {
            Log.w("AlarmVolumeRestore", "The alarm volume could not be put back", e)
        }
    }
}
