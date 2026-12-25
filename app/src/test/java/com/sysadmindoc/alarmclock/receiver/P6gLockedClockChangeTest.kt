package com.sysadmindoc.alarmclock.receiver

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.UserManager
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import com.sysadmindoc.alarmclock.worker.BootRescheduleWorker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * P6-G, found on API 37: the clock or the zone changes before the first unlock. WorkManager keeps its database in
 * storage that is still closed, and its background thread ended the app, with any alarm that was ringing in it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class P6gLockedClockChangeTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() = WorkManagerTestInitHelper.initializeTestWorkManager(context)

    @After
    fun tearDown() = locked(false)

    private fun locked(on: Boolean) = shadowOf(context.getSystemService(UserManager::class.java)).setUserUnlocked(!on)

    private fun workAfter(action: String): Int {
        BootReceiver().apply { testScope = CoroutineScope(Dispatchers.Unconfined) }.onReceive(context, Intent(action))
        return WorkManager.getInstance(context).getWorkInfosForUniqueWork(BootRescheduleWorker.WORK_NAME).get().size
    }

    @Test
    fun beforeTheFirstUnlock_noWorkIsStarted() {
        locked(true)
        for (action in listOf(Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED, Intent.ACTION_MY_PACKAGE_REPLACED)) {
            assertEquals(action, 0, workAfter(action))
        }
    }

    @Test
    fun afterTheUnlock_theAlarmsAreCheckedAsBefore() {
        for (action in listOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED)) {
            WorkManager.getInstance(context).cancelAllWork().result.get()
            WorkManager.getInstance(context).pruneWork().result.get()
            assertEquals(action, 1, workAfter(action))
        }
    }
}
