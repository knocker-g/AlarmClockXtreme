package com.sysadmindoc.alarmclock.directboot

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.domain.OwnerWorkIdentity
import com.sysadmindoc.alarmclock.domain.P6eRig
import com.sysadmindoc.alarmclock.worker.FireWatchdogWorker
import java.time.ZonedDateTime
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** P6-G: the Owner route after DirectBoot V1, which keeps the evidence of one alarm only, rang an alarm before the unlock. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class P6gOwnerRungBeforeUnlockTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val de = context.createDeviceProtectedStorageContext()
    private val rig = P6eRig(context, ownerActive = true)
    private val rangAt = ZonedDateTime.now().minusMinutes(1).withSecond(0).withNano(0)
    private val due = rangAt.toInstant().toEpochMilli()
    private val tomorrow = rangAt.plusDays(1).toInstant().toEpochMilli()

    @Before
    fun setUp() {
        org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(true)
        clear()
    }

    @After
    fun tearDown() {
        clear()
        rig.db.close()
    }

    private fun clear() {
        DirectBootServiceTestFixture.clearAllDirectBootPrefs(de)
        de.getSharedPreferences("direct_boot_next_alarm", 0).edit().clear().commit()
    }

    /** An alarm whose time passed while the phone was locked, and the watchdog that waits for it. */
    private fun elapsed(repeating: Boolean = true): Pair<Long, OwnerWorkIdentity> {
        var alarm = rig.definition().copy(hour = rangAt.hour, minute = rangAt.minute)
        if (!repeating) alarm = alarm.copy(repeatDays = emptySet(), scheduleKind = Alarm.SCHEDULE_KIND_ONE_TIME)
        val id = rig.create(alarm)
        rig.db.openHelper.writableDatabase.run {
            execSQL("UPDATE alarms SET nextTriggerTime = $due WHERE id = $id")
            execSQL("UPDATE schedule_authority SET desiredTriggerMillis = $due, desiredOperation = 'SET', reconcileState = 'SETTLED', actionKey = 'act-sched-$id-$due' WHERE alarmId = $id")
        }
        rig.loseOsReservations()
        return id to checkNotNull(OwnerWorkIdentity.settledWatchdog(rig.row(id)!!, id, due, 9L))
    }

    private fun rang(id: Long, output: String = DirectBootAlarmCache.OUTPUT_START_ACCEPTED) {
        DirectBootAlarmCache.recordFired(de, id, due, due + 100L)
        assertEquals(true, DirectBootAlarmCache.recordFiredOutputOutcome(de, id, due, due + 100L, output))
    }

    private fun watchdog(id: Long, work: OwnerWorkIdentity) = rig.watchdog(
        FireWatchdogWorker.KEY_ALARM_ID to id, FireWatchdogWorker.KEY_SCHEDULED_AT to due,
        FireWatchdogWorker.KEY_EXPECTED_GENERATION to 1, FireWatchdogWorker.KEY_EXPECTED_RESTORE_EPOCH to 9L,
        OwnerWorkIdentity.KEY_OWNER_WORK to work.ownerUniqueName(),
        OwnerWorkIdentity.KEY_OWNER_INSTANCE_TOKEN to work.instanceToken,
        OwnerWorkIdentity.KEY_OWNER_SCHEDULE_REVISION to work.scheduleRevision
    )

    private fun startedAlarm() = shadowOf(context as Application).nextStartedService?.getLongExtra("alarm_id", -1L)

    private fun rungThenAnotherRings(settle: () -> Unit) {
        val (id, work) = elapsed()
        rang(id)
        settle()
        assertEquals("The next day is reserved with the unlock", listOf(tomorrow), rig.os()[id])
        assertEquals(tomorrow, rig.alarm(id).nextTriggerTime)
        // Restarted before the watchdog ran; another alarm rang before that unlock and took the only place for evidence.
        DirectBootAlarmCache.recordFired(de, 99L, due + 60_000L, due + 60_100L)
        watchdog(id, work)
        assertNull("It must not ring a second time", startedAlarm())
        assertEquals(listOf(tomorrow), rig.os()[id])
    }

    @Test
    fun rangBeforeTheUnlock_thenAnotherAlarmTakesTheEvidence_doesNotRingAgain() = rungThenAnotherRings { rig.boot() }

    @Test
    fun theSame_withTheHealthWork() = rungThenAnotherRings { rig.health() }

    @Test
    fun oneTimeAlarmThatRang_isOverWithTheUnlock() {
        val (id, work) = elapsed(repeating = false)
        rang(id)
        rig.boot()
        assertFalse(rig.alarm(id).isEnabled)
        assertNull(rig.os()[id])
        watchdog(id, work)
        assertNull(startedAlarm())
    }

    @Test
    fun withoutEvidence_orWhenItCouldNotSound_theWatchdogStillRescuesIt() {
        for (failed in listOf(false, true)) {
            val (id, work) = elapsed()
            if (failed) rang(id, DirectBootAlarmCache.OUTPUT_START_FAILED)
            rig.boot()
            assertEquals("failed output: $failed", due, rig.alarm(id).nextTriggerTime)
            watchdog(id, work)
            assertEquals("failed output: $failed", id, startedAlarm())
        }
    }

    @Test
    fun evidenceOfAnotherDay_changesNothing() {
        val (id, _) = elapsed()
        val yesterday = rangAt.minusDays(1).toInstant().toEpochMilli()
        DirectBootAlarmCache.recordFired(de, id, yesterday, yesterday + 100L)
        DirectBootAlarmCache.recordFiredOutputOutcome(de, id, yesterday, yesterday + 100L, DirectBootAlarmCache.OUTPUT_START_ACCEPTED)
        rig.boot()
        assertEquals(due, rig.alarm(id).nextTriggerTime)
    }
}
