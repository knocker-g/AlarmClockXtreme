package com.sysadmindoc.alarmclock.ui.components

import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.provider.Settings
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.domain.ReservationAlertState
import com.sysadmindoc.alarmclock.domain.ReservationAlerts
import com.sysadmindoc.alarmclock.domain.ScheduleOutcome
import com.sysadmindoc.alarmclock.domain.UnreservedAlarm
import com.sysadmindoc.alarmclock.worker.BootRescheduleWorker
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** P6-F: the warning inside the app, which also has to work when notifications are off. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ReservationAlertCardTest {
    @get:Rule
    val compose = createComposeRule()
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val alarm = Alarm(id = 5L, hour = 6, minute = 30, isEnabled = true, generation = 1)

    @Before
    fun setUp() {
        context.getSharedPreferences("app_prefs", 0).edit().clear().commit()
        ReservationAlerts.forgetProcessStateForTesting()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        shadowOf(context.getSystemService(NotificationManager::class.java)).setNotificationsEnabled(false)
        Settings.System.putString(context.contentResolver, Settings.System.TIME_12_24, "24")
    }

    @After
    fun tearDown() = ReservationAlerts.forgetProcessStateForTesting()

    private fun fail() = ReservationAlerts.report(
        context, mapOf(5L to ScheduleOutcome.RegistrationFailed(5L, IllegalStateException("SQLITE_FULL"))), mapOf(5L to alarm)
    )

    @Test
    fun appearsWithTheFailure_retries_andLeavesWithTheRecovery() {
        compose.setContent { ReservationAlertCard() }
        compose.onNodeWithTag("reservation-alert").assertDoesNotExist()
        fail()
        compose.onNodeWithText("Not reserved, or not confirmed: 6:30.", substring = true).assertIsDisplayed()
        compose.onNodeWithText("SQLITE", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Try again now").assertIsEnabled().performClick()
        val work = WorkManager.getInstance(context).getWorkInfosForUniqueWork(BootRescheduleWorker.RESERVATION_RETRY_WORK_NAME).get()
        assertEquals(1, work.size)
        ReservationAlerts.report(context, mapOf(5L to ScheduleOutcome.Armed(5L, System.currentTimeMillis() + 1_000L)), mapOf(5L to alarm))
        compose.waitForIdle()
        compose.onNodeWithTag("reservation-alert").assertDoesNotExist()
    }

    /** Notifications are off here, so the card is the only place that can say it. */
    @Test
    fun saysWhenTheAutomaticAttemptsAreUsedUp_untilANewAttempt() {
        fail()
        compose.setContent { ReservationAlertCard() }
        compose.onNodeWithText("The app is trying again.", substring = true).assertIsDisplayed()
        com.sysadmindoc.alarmclock.worker.ReservationAlertNotifier.announce(context)
        ReservationAlerts.forgetProcessStateForTesting()
        ReservationAlerts.load(context)
        compose.waitForIdle()
        compose.onNodeWithText("Trying again automatically did not help.", substring = true).assertIsDisplayed()
        compose.onNodeWithText("The app is trying again.", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Try again now").assertIsEnabled()

        ReservationAlerts.report(context, mapOf(6L to ScheduleOutcome.RegistrationFailed(6L, IllegalStateException())), mapOf(6L to alarm.copy(id = 6L)))
        compose.waitForIdle()
        compose.onNodeWithText("The app is trying again.", substring = true).assertIsDisplayed()
    }

    @Test
    fun survivesTheProcess() {
        fail()
        ReservationAlerts.forgetProcessStateForTesting()
        compose.setContent { ReservationAlertCard() }
        compose.waitUntil(10_000L) { ReservationAlerts.state.value != null }
        compose.onNodeWithTag("reservation-alert").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "ja")
    fun japanese_whileRetrying() {
        compose.setContent {
            ReservationAlertContent(ReservationAlertState(listOf(UnreservedAlarm(5L, 6, 30, false), UnreservedAlarm(6L, 7, 0, false))), true, {}, {})
        }
        compose.onNodeWithText("鳴らない可能性のあるアラームがあります").assertIsDisplayed()
        compose.onNodeWithText("予約できていないか、確認できません：6:30、7:00。", substring = true).assertIsDisplayed()
        compose.onNodeWithText("再試行中…").assertIsNotEnabled()
    }

    @Test
    @Config(qualifiers = "ja")
    fun japanese_missingPermission_leadsToTheSettings() {
        var opened = 0
        compose.setContent {
            ReservationAlertContent(ReservationAlertState(listOf(UnreservedAlarm(5L, 6, 30, true))), false, { error("not a retry") }, { opened++ })
        }
        compose.onNodeWithText("「アラームとリマインダー」を許可してください", substring = true).assertIsDisplayed()
        compose.onNodeWithText("端末の設定を開く").assertIsEnabled().performClick()
        assertEquals(1, opened)
    }
}
