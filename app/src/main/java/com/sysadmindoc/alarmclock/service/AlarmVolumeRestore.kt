package com.sysadmindoc.alarmclock.service

import android.content.Context
import android.content.SharedPreferences
import android.media.AudioManager
import android.util.Log

/**
 * The alarm volume the user had before a ringing alarm or a tone preview changed it. It is kept on disk, because the
 * volume of the phone outlives the process: without it, a process that ends meanwhile leaves later alarms at that step.
 */
internal object AlarmVolumeRestore {
    private const val ORIGINAL = "original"
    private const val SET = "set"

    /** An alarm or preview of this process has changed the volume and will put it back itself. */
    @Volatile
    private var inUse = false

    /** Readable before the first unlock: the process can start then, after a reboot. */
    private fun store(context: Context): SharedPreferences =
        (if (context.isDeviceProtectedStorage) context else context.createDeviceProtectedStorageContext())
            .getSharedPreferences("alarm_volume_restore", Context.MODE_PRIVATE)

    /** Call before the volume is changed. A failure must not keep the alarm from ringing. */
    fun remember(context: Context, original: Int, set: Int) {
        inUse = true
        try {
            store(context).edit().putInt(ORIGINAL, original).putInt(SET, set).commit()
        } catch (e: Exception) {
            Log.w("AlarmVolumeRestore", "The alarm volume could not be saved", e)
        }
    }

    /** Call after the alarm or preview put the volume back. */
    fun finished(context: Context) {
        inUse = false
        putBack(context)
    }

    /**
     * Puts back what an ended process left. Android 17 ignores a change from the background without an error, so this
     * is called at the start of the process, when a screen of the app opens and before an alarm rings, until it worked.
     */
    fun putBack(context: Context) {
        if (inUse) return
        try {
            val store = store(context)
            if (!store.contains(ORIGINAL)) return
            val audio = context.getSystemService(AudioManager::class.java) ?: return
            val set = store.getInt(SET, -1)
            val original = store.getInt(ORIGINAL, set)
            // Changed since then: that is what the user wants now.
            if (original != set && audio.getStreamVolume(AudioManager.STREAM_ALARM) == set) {
                val max = audio.getStreamMaxVolume(AudioManager.STREAM_ALARM)
                audio.setStreamVolume(AudioManager.STREAM_ALARM, original.coerceIn(0, max), 0)
                if (audio.getStreamVolume(AudioManager.STREAM_ALARM) == set) return
            }
            store.edit().clear().commit()
        } catch (e: Exception) {
            Log.w("AlarmVolumeRestore", "The alarm volume could not be put back", e)
        }
    }
}
