package com.sysadmindoc.alarmclock.domain

import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.os.UserManager
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker.Result
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import com.sysadmindoc.alarmclock.R
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager

/**
 * ACX Phase 4 P6-F (R7): an alarm that could not be reserved is shown to the user, tried again a limited number of
 * times, and shown as repaired only after a reservation that AlarmManager accepted. Only what the user and the
 * system can see is checked, so the same tests run on the code before the change.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class P6fReservationWarningTest {
    private lateinit var context: Context
    private lateinit var rig: P6eRig
    private val manager get() = context.getSystemService(NotificationManager::class.java)

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        shadowOf(context as Application).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(context.getSystemService(UserManager::class.java)).setUserUnlocked(true)
        android.provider.Settings.System.putString(context.contentResolver, "time_12_24", "24")
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        resetProcess()
        rig = P6eRig(context)
    }

    @After
    fun tearDown() {
        resetProcess()
        rig.db.close()
    }

    /** What a new process starts with. */
    private fun resetProcess() = runCatching {
        Class.forName("com.sysadmindoc.alarmclock.domain.ReservationAlerts").run {
            getMethod("forgetProcessStateForTesting\$app_debug").invoke(getField("INSTANCE").get(null))
        }
    }

    private fun sql(statement: String) = rig.db.openHelper.writableDatabase.execSQL(statement)

    /** Every write to the alarms fails, as with a full disk. Reading still works. */
    private fun breakWrites(where: String = "1") =
        sql("CREATE TRIGGER p6f_fail BEFORE UPDATE ON alarms WHEN $where BEGIN SELECT RAISE(ABORT, 'disk full'); END")

    private fun repairWrites() = sql("DROP TRIGGER p6f_fail")

    private fun warning() = shadowOf(manager).getNotification(6_504)
    private fun text() = shadowOf(warning()!!).contentText.toString()
    private fun silent() = warning()!!.group == "silent"
    private fun retries() = WorkManager.getInstance(context).getWorkInfosForUniqueWork("reservation_retry").get()

    /** An alarm whose stored time is over, so that the next run has to write a new one. */
    private fun overdue(hours: Long): Long = rig.create(rig.definition(hours)).also {
        sql("UPDATE alarms SET nextTriggerTime = ${System.currentTimeMillis() - 3 * 86_400_000L} WHERE id = $it")
    }

    private fun clock(id: Long) = rig.alarm(id).let { "%d:%02d".format(it.hour, it.minute) }

    @Test
    fun legacyBoot_failure_isShown_soundsOnceWhenGivenUp_andEndsWithTheReservation() {
        val broken = overdue(5)
        val fine = rig.create(rig.definition(7))
        rig.loseOsReservations()
        breakWrites("NEW.id = $broken")

        assertEquals(Result.retry(), rig.boot())
        assertNotNull("Shown at the first failure", warning())
        assertTrue(text(), clock(broken) in text())
        assertFalse("The other alarm is reserved: ${text()}", clock(fine) in text())
        assertEquals("One failure does not stop the others", listOf(rig.alarm(fine).nextTriggerTime), rig.os()[fine])
        assertTrue("A short failure makes no sound", silent())

        rig.attempt = 3
        assertEquals(Result.failure(), rig.boot())
        assertFalse("Sounds when the attempts are used up", silent())
        rig.boot()
        assertTrue("The same failure does not sound again", silent())

        repairWrites()
        rig.attempt = 0
        assertEquals(Result.success(), rig.boot())
        assertNull("Gone after the reservation", warning())
        assertEquals(listOf(rig.alarm(broken).nextTriggerTime), rig.os()[broken])
    }

    @Test
    fun legacyHealthRun_failure_isRetried_andShown() {
        overdue(5)
        breakWrites()
        assertEquals(Result.retry(), rig.health())
        assertNotNull(warning())
        rig.attempt = 3
        assertEquals("Ends after a limited number of attempts", Result.failure(), rig.health())
        assertFalse(silent())
    }

    @Test
    fun ownerRoute_failure_isShown_andEndsWithTheReservation() {
        val id = overdue(5)
        rig.ownerActive = true
        breakWrites()
        assertEquals(Result.retry(), rig.boot())
        assertNotNull(warning())
        repairWrites()
        rig.boot()
        assertEquals(rig.row(id).toString(), "SETTLED", rig.row(id)!!.reconcileState)
        assertNull(warning())
    }

    @Test
    fun unreadableAlarms_areReportedWithoutTheDatabase_onBothWorkers() {
        rig.create()
        sql("ALTER TABLE alarms RENAME TO alarms_gone")
        assertEquals(Result.retry(), rig.boot())
        assertTrue(text(), context.getString(R.string.reservation_alert_unknown) in text())
        manager.cancelAll()
        context.getSharedPreferences("app_prefs", 0).edit().remove("unreserved_alarms").commit()
        resetProcess()
        assertEquals(Result.retry(), rig.health())
        assertTrue(text(), context.getString(R.string.reservation_alert_unknown) in text())
        sql("ALTER TABLE alarms_gone RENAME TO alarms")
        rig.boot()
        assertNull(warning())
    }

    @Test
    fun failureWhileSaving_andAfterRinging_startsOneBoundedRetry() = runBlocking {
        val id = rig.create()
        assertTrue(retries().isEmpty())
        breakWrites()
        repeat(3) { runCatching { rig.scheduler.schedule(rig.alarm(id).copy(nextTriggerTime = 0L)) } }
        assertNotNull(warning())
        assertEquals("Further failures join the pending retry", 1, retries().size)
        repairWrites()
        rig.scheduler.schedule(rig.alarm(id))
        assertNull(warning())

        breakWrites()
        runCatching { rig.scheduler.handleAlarmFired(id, rig.alarm(id).nextTriggerTime) }
        assertNotNull("The next day is not reserved", warning())
    }

    @Test
    fun warningSurvivesTheProcess_andIsNotClearedByAnotherAlarm() = runBlocking {
        val broken = overdue(5)
        val other = rig.create(rig.definition(7))
        breakWrites("NEW.id = $broken")
        rig.boot()
        resetProcess()
        manager.cancelAll()
        rig.scheduler.schedule(rig.alarm(other))
        assertNull("Nothing changed, so nothing new is said", warning())
        rig.attempt = 3
        rig.boot()
        assertTrue(text(), clock(broken) in text())
    }

    @Test
    fun switchedOff_deleted_paused_andWithoutNextTime_areNoFailures() = runBlocking {
        val off = overdue(5)
        val deleted = overdue(6)
        breakWrites()
        rig.boot()
        assertNotNull(warning())
        repairWrites()
        rig.scheduler.cancelSuspending(off)
        rig.repository.setEnabled(off, false, 0L)
        rig.scheduler.cancelSuspending(deleted)
        rig.repository.deleteById(deleted)
        assertNull("Both are gone on purpose", warning())

        rig.create(rig.definition(8))
        rig.settings = rig.settings.copy(pauseUntilMillis = System.currentTimeMillis() + 86_400_000L)
        rig.boot()
        assertNull("A pause is no failure", warning())
    }

    @Test
    fun missingPermission_isNotRetried_andHasNoSecondNotification() {
        rig.create()
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        rig.boot()
        assertNull("The health check has its own notification for this", warning())
        assertTrue(retries().isEmpty())
        val state = context.getSharedPreferences("app_prefs", 0).getString("unreserved_alarms", null)
        assertTrue("The app itself still shows it: $state", state?.endsWith(",1") == true)
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        rig.boot()
        assertNull(context.getSharedPreferences("app_prefs", 0).getString("unreserved_alarms", null))
    }

    @Test
    fun withoutNotificationPermission_theStateIsKeptForTheScreen() {
        shadowOf(context as Application).denyPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        overdue(5)
        breakWrites()
        rig.boot()
        assertNull(warning())
        assertNotNull(context.getSharedPreferences("app_prefs", 0).getString("unreserved_alarms", null))
    }
}
