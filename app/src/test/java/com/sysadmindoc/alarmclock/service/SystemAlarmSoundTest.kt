package com.sysadmindoc.alarmclock.service

import android.app.Application
import android.content.Context
import android.media.RingtoneManager
import android.net.Uri
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SystemAlarmSoundTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val reference = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)

    private fun chosen(uri: String?) = Settings.System.putString(context.contentResolver, Settings.System.ALARM_ALERT, uri)

    @Test
    fun theReferenceLeadsToTheSound_andToTheNextOneAfterAChange() {
        for (sound in listOf("content://media/internal/audio/media/9", "content://media/internal/audio/media/10")) {
            chosen(sound)
            assertEquals(Uri.parse(sound), SystemAlarmSound.whereItIs(context, reference))
        }
    }

    @Test
    fun everythingElseStaysAsItIs() {
        chosen("content://media/internal/audio/media/9")
        val file = Uri.parse("content://media/external/audio/media/1")
        assertEquals(file, SystemAlarmSound.whereItIs(context, file))
        chosen(null)
        assertEquals("the fallback still gets its chance", reference, SystemAlarmSound.whereItIs(context, reference))
    }
}
