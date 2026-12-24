package com.sysadmindoc.alarmclock.directboot

import android.app.Application
import android.content.Context
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import com.sysadmindoc.alarmclock.data.local.entity.DirectBootOccurrenceReceipt
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.directboot.outputauthority.SharedOutputAuthorityGate
import com.sysadmindoc.alarmclock.domain.OwnerWorkIdentity
import com.sysadmindoc.alarmclock.domain.P6eRig
import com.sysadmindoc.alarmclock.worker.FireWatchdogWorker
import java.time.ZonedDateTime
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** P6-F, R5: what follows after the unlock for an alarm that V2 rang before it. V2 is enabled for the test only. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class P6fDirectBootNextDayTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val de = context.createDeviceProtectedStorageContext()
    private val rig = P6eRig(context, ownerActive = true)
    private val gate = SharedOutputAuthorityGate.getInstance(context)
    private val rangAt = ZonedDateTime.now().minusMinutes(3).withSecond(0).withNano(0)
    private val due = rangAt.toInstant().toEpochMilli()

    @Before
    fun setUp() {
        clear()
        org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(true)
        gate.isEnabled = true
        rig.scheduler.v2RegistrationCapableProvider = { true }
        Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, 7)
    }

    @After
    fun tearDown() {
        gate.isEnabled = false
        clear()
        rig.db.close()
    }

    private fun clear() {
        gate.arbiter.clearForTesting()
        DirectBootServiceTestFixture.clearAllDirectBootPrefs(de)
        de.getSharedPreferences(DirectBootDeliveryLedger.PREFS_NAME, 0).edit().clear().commit()
        listOf("direct_boot_next_alarm").forEach { de.getSharedPreferences(it, 0).edit().clear().commit() }
    }

    /** An alarm whose time passed three minutes ago, while the phone was locked. */
    private fun elapsed(repeating: Boolean): Long {
        var alarm = rig.definition().copy(hour = rangAt.hour, minute = rangAt.minute)
        if (!repeating) alarm = alarm.copy(repeatDays = emptySet(), scheduleKind = Alarm.SCHEDULE_KIND_ONE_TIME)
        val id = rig.create(alarm)
        rig.db.openHelper.writableDatabase.run {
            execSQL("UPDATE alarms SET nextTriggerTime = $due WHERE id = $id")
            execSQL("UPDATE schedule_authority SET desiredTriggerMillis = $due, desiredOperation = 'SET', reconcileState = 'SETTLED', actionKey = 'act-sched-$id-$due' WHERE alarmId = $id")
        }
        rig.loseOsReservations()
        return id
    }

    private fun receipt(id: Long, outcome: String = "CONSUMED_DELIVERED") {
        rig.db.directBootOccurrenceReceiptDao().insert(
            DirectBootOccurrenceReceipt(
                occurrenceKey = "NORMAL_$id", sourceRecordId = "r$id", recordType = "DELIVERED", alarmId = id, triggerTime = due,
                generation = 1, instanceToken = rig.row(id)!!.instanceToken, restoreEpoch = 9L, sourcePayloadHash = "h",
                consumerOutcome = outcome, completedAt = due + 1_000L
            )
        )
    }

    private fun deliveryNotYetHandedOver(id: Long) {
        val token = rig.row(id)!!.instanceToken
        val result = DirectBootDeliveryLedger.appendRecord(
            de, DirectBootDeliveryRecord.createNormal(id, due, deliveredAt = due + 100L, generation = 1, instanceToken = token, restoreEpoch = 9L)
        )
        assertTrue("$result", DirectBootUnlockReceiver.hasUnretiredDeRecords(de))
    }

    private fun watchdog(id: Long) {
        val row = rig.row(id)!!
        val work = checkNotNull(OwnerWorkIdentity.settledWatchdog(row, id, due, 9L)) { "$row" }
        rig.watchdog(
            FireWatchdogWorker.KEY_ALARM_ID to id, FireWatchdogWorker.KEY_SCHEDULED_AT to due,
            FireWatchdogWorker.KEY_EXPECTED_GENERATION to 1, FireWatchdogWorker.KEY_EXPECTED_RESTORE_EPOCH to 9L,
            OwnerWorkIdentity.KEY_OWNER_WORK to work.ownerUniqueName(),
            OwnerWorkIdentity.KEY_OWNER_INSTANCE_TOKEN to work.instanceToken,
            OwnerWorkIdentity.KEY_OWNER_SCHEDULE_REVISION to work.scheduleRevision
        )
    }

    private fun assertNextDayOnly(id: Long) {
        val tomorrow = rangAt.plusDays(1).toInstant().toEpochMilli()
        assertEquals(tomorrow, rig.alarm(id).nextTriggerTime)
        assertEquals(listOf(tomorrow), rig.os()[id])
        assertNull("Not again", shadowOf(context as Application).nextStartedService)
    }

    @Test
    fun rangBeforeTheUnlock_recordNotHandedOverYet_nextDayIsReserved() {
        val id = elapsed(repeating = true)
        deliveryNotYetHandedOver(id)
        watchdog(id)
        assertNextDayOnly(id)
    }

    @Test
    fun rangBeforeTheUnlock_recordHandedOver_nextDayIsReserved_andItDoesNotRingAgain() {
        val id = elapsed(repeating = true)
        receipt(id)
        watchdog(id)
        assertNextDayOnly(id)
    }

    @Test
    fun missedBeforeTheUnlock_isNotRungLate_nextDayIsReserved() {
        val id = elapsed(repeating = true)
        receipt(id, "CONSUMED_MISSED")
        watchdog(id)
        assertNextDayOnly(id)
    }

    @Test
    fun oneTimeAlarmThatRang_isOver() {
        for (handedOver in listOf(true, false)) {
            val id = elapsed(repeating = false)
            if (handedOver) receipt(id) else deliveryNotYetHandedOver(id)
            rig.boot()
            watchdog(id)
            assertFalse("handed over: $handedOver", rig.alarm(id).isEnabled)
            assertNull(rig.os()[id])
            assertNull(shadowOf(context as Application).nextStartedService)
        }
    }

    @Test
    fun withoutAnyEvidence_theWatchdogStillRescuesTheAlarm() {
        val id = elapsed(repeating = true)
        watchdog(id)
        assertEquals(id, shadowOf(context as Application).nextStartedService?.getLongExtra("alarm_id", -1L))
    }

    @Test
    fun oneTimeAlarmOfAnotherTime_staysOn() {
        val id = elapsed(repeating = false)
        rig.db.openHelper.writableDatabase.execSQL("UPDATE alarms SET nextTriggerTime = ${due + 60_000L} WHERE id = $id")
        receipt(id)
        rig.boot()
        assertTrue(rig.alarm(id).isEnabled)
    }
}
