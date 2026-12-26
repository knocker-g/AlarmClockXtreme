package com.sysadmindoc.alarmclock.data.preferences

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.UserManager
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

/**
 * After a reboot the app can start before the first unlock, when its settings file cannot be seen yet. It must not
 * keep the defaults it finds then: the process lives on after the unlock.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SettingsBeforeFirstUnlockTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val users = shadowOf(context.getSystemService(UserManager::class.java))
    private val hidden = File(context.filesDir, "locked/alarm_settings.preferences_pb")
    private val visible = File(context.filesDir, "datastore/alarm_settings.preferences_pb")

    @Before
    fun setUp() = runBlocking {
        forgetDataStore()
        val job = Job()
        PreferenceDataStoreFactory.create(scope = CoroutineScope(Dispatchers.IO + job)) { hidden }
            .edit { it[intPreferencesKey("auto_silence_minutes")] = 3 }
        job.cancelAndJoin()
        users.setUserUnlocked(false)
    }

    @After
    fun tearDown() {
        users.setUserUnlocked(true)
        forgetDataStore()
    }

    /** The store is one per process, as in the app. Each test plays a new process. */
    private fun forgetDataStore() {
        val delegate = Class.forName("com.sysadmindoc.alarmclock.data.preferences.PreferencesManagerKt")
            .getDeclaredField("dataStore\$delegate").apply { isAccessible = true }.get(null)!!
        delegate.javaClass.getDeclaredField("INSTANCE").apply { isAccessible = true }.set(delegate, null)
    }

    private fun unlock(broadcast: Boolean = true) {
        visible.parentFile!!.mkdirs()
        hidden.copyTo(visible)
        users.setUserUnlocked(true)
        if (broadcast) context.sendBroadcast(Intent(Intent.ACTION_USER_UNLOCKED))
        ShadowLooper.idleMainLooper()
    }

    private suspend fun giveTheStartUpReadTime() = delay(500L)

    @Test
    fun processFromBeforeTheUnlock_readsTheSavedSettingsAfterIt() = runBlocking {
        val manager = PreferencesManager(context)
        giveTheStartUpReadTime()
        assertEquals("Nothing else is known yet", 10, manager.getCurrentSettings().autoSilenceMinutes)
        assertFalse("Defaults are not loaded settings", manager.isSettingsLoaded)

        unlock(broadcast = false)

        assertEquals(3, manager.getCurrentSettings().autoSilenceMinutes)
        assertTrue(manager.isSettingsLoaded)
    }

    @Test
    fun theCachedSettings_followTheUnlockByThemselves() = runBlocking {
        val manager = PreferencesManager(context)
        giveTheStartUpReadTime()

        unlock()

        withTimeout(10_000L) {
            while (manager.getCachedSettings().autoSilenceMinutes != 3) {
                ShadowLooper.idleMainLooper()
                delay(10L)
            }
        }
    }

    @Test
    fun aWriteBeforeTheUnlock_failsAndLeavesTheSavedSettingsAlone() = runBlocking {
        val manager = PreferencesManager(context)
        giveTheStartUpReadTime()
        val failure = runCatching { manager.update { it.copy(autoSilenceMinutes = 7) } }.exceptionOrNull()
        assertTrue("$failure", failure is IOException)
        assertFalse(visible.exists())

        unlock()

        assertEquals(3, manager.getCurrentSettings().autoSilenceMinutes)
    }
}
