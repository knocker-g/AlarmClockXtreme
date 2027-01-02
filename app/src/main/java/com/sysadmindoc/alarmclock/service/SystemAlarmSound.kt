package com.sysadmindoc.alarmclock.service

import android.content.Context
import android.media.RingtoneManager
import android.net.Uri

internal object SystemAlarmSound {
    /**
     * "The alarm sound of this phone" is an address in the settings that refers to the sound, and the settings refuse to open it
     * as a file. MediaPlayer looks the sound up by itself, Media3 does not (F5). Any other address is returned as it is.
     */
    fun whereItIs(context: Context, uri: Uri): Uri {
        val type = RingtoneManager.getDefaultType(uri)
        if (type == -1) return uri
        return runCatching { RingtoneManager.getActualDefaultRingtoneUri(context, type) }.getOrNull() ?: uri
    }
}
