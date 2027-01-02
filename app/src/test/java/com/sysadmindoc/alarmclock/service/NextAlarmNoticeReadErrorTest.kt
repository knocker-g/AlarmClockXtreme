package com.sysadmindoc.alarmclock.service

import android.app.Application
import android.content.Context
import android.database.sqlite.SQLiteException
import androidx.test.core.app.ApplicationProvider
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.data.preferences.AppSettings
import com.sysadmindoc.alarmclock.data.preferences.PreferencesManager
import com.sysadmindoc.alarmclock.data.repository.AlarmRepository
import com.sysadmindoc.alarmclock.domain.NextAlarmCalculator
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The notice of the next alarm is a side matter: a failed read must not end the process that has to ring. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class NextAlarmNoticeReadErrorTest {
    @Test
    fun aFailedRead_doesNotEndTheProcess_andIsTriedAgain() {
        val reads = AtomicInteger()
        val readAgain = CountDownLatch(1)
        val repository = mockk<AlarmRepository>(relaxed = true) {
            every { observeEnabled() } returns flow {
                if (reads.incrementAndGet() == 1) throw SQLiteException("disk I/O error")
                emit(emptyList<Alarm>())
                readAgain.countDown()
            }
            every { database.alarmSessionDao().observeActiveAlarmIds() } returns flowOf(emptyList())
            coEvery { database.alarmSessionDao().getActiveSessions() } returns emptyList()
        }
        val preferences = mockk<PreferencesManager> { every { settings } returns flowOf(AppSettings()) }
        val notifier = NextAlarmNotifier(ApplicationProvider.getApplicationContext<Context>(), repository, NextAlarmCalculator(), preferences)
        notifier.retryDelayMillis = 10

        val uncaught = CopyOnWriteArrayList<Throwable>()
        val before = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, error -> uncaught += error }
        try {
            notifier.startObserving()
            val again = readAgain.await(10, TimeUnit.SECONDS)
            assertEquals(emptyList<Throwable>(), uncaught.toList())
            assertTrue("The alarms were not read again", again)
        } finally {
            notifier.stopObserving()
            Thread.setDefaultUncaughtExceptionHandler(before)
        }
    }
}
