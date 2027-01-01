package com.sysadmindoc.alarmclock.domain

import android.app.AlarmManager
import android.app.Application
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.UserManager
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import com.sysadmindoc.alarmclock.data.local.entity.AlarmEvent
import com.sysadmindoc.alarmclock.data.local.entity.DurableOperationIntent
import com.sysadmindoc.alarmclock.data.local.entity.ScheduleException
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.data.preferences.AppSettings
import com.sysadmindoc.alarmclock.directboot.DirectBootAlarmCache
import com.sysadmindoc.alarmclock.receiver.AlarmReceiver
import com.sysadmindoc.alarmclock.data.repository.CapturedHolidayAuthorityWindow
import com.sysadmindoc.alarmclock.data.repository.ManualHolidayOverride
import io.mockk.coEvery
import io.mockk.every
import java.io.File
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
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
import org.robolectric.shadows.ShadowAlarmManager

/** Whether a phone may change to the Owner route: what has to be in order, and everything that has to stop it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class G8CutoverReadinessTest {
    private lateinit var context: Context
    private lateinit var rig: P6eRig

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        shadowOf(context.getSystemService(UserManager::class.java)).setUserUnlocked(true)
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        ReservationAlerts.forgetProcessStateForTesting()
        journal().delete()
        rig = P6eRig(context)
    }

    @After
    fun tearDown() {
        journal().delete()
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        rig.db.close()
    }

    private fun journal() = File(context.filesDir, "restore_transaction.journal")
    private fun sql(statement: String) = rig.db.openHelper.writableDatabase.execSQL(statement)

    private fun assertReady(what: String, vararg states: Pair<Long, CutoverAlarmState>): CutoverReadinessReport = rig.report().also {
        assertEquals("$what: ${it.states}", emptyList<String>(), it.blockerReasons)
        assertTrue(what, it.cutoverReady)
        states.forEach { (id, state) -> assertEquals(what, state, it.states[id]) }
    }

    private fun assertBlocked(what: String, blocker: String, vararg states: Pair<Long, CutoverAlarmState>): CutoverReadinessReport = rig.report().also {
        assertFalse(what, it.cutoverReady)
        assertTrue("$what: ${it.blockerReasons} ${it.states}", blocker in it.blockerReasons)
        states.forEach { (id, state) -> assertEquals(what, state, it.states[id]) }
    }

    private fun cancelInOs(id: Long) {
        PendingIntent.getBroadcast(context, id.toInt(), Intent(context, AlarmReceiver::class.java).setAction("com.sysadmindoc.alarmclock.ALARM_FIRE"),
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE)!!.let { context.getSystemService(AlarmManager::class.java).cancel(it); it.cancel() }
    }

    @Test
    fun c01_reservedAlarms_areReady_andTheOutsideEvidenceIsStillNamed() {
        val report = assertReady("new", rig.create() to CutoverAlarmState.RESERVED, rig.create(rig.definition(7)) to CutoverAlarmState.RESERVED)
        assertFalse(report.legacyBypassesReachable)
        assertEquals(CutoverExternalEvidence.entries.toSet(), report.externalEvidence)
    }

    @Test
    fun c02_oneUnconfirmedAlarmAmongGoodOnes_blocks_untilItIsConfirmed() {
        rig.create()
        val old = rig.createBeforeLedger(rig.definition(7))
        assertBlocked("old", ScheduleAuthorityPreflightAssessor.BLOCKER_UNEXPOSED_AUTHORITY, old to CutoverAlarmState.UNCONFIRMED)
        val review = rig.report().reviews.single()
        runBlocking { rig.scheduler.confirmExistingAlarm(review.alarm, review.exceptions, review.restoreEpoch) }
        assertReady("confirmed", old to CutoverAlarmState.RESERVED)
    }

    @Test
    fun c03_unreadableLedgerOrSettings_andAnEmptyList_areNeverReady() {
        assertBlocked("empty", ScheduleAuthorityPreflightAssessor.BLOCKER_NO_ALARMS)
        rig.create()
        every { rig.prefs.hasSettingsReadError } returns true
        assertFalse(assertBlocked("settings", ScheduleAuthorityPreflightAssessor.BLOCKER_EVIDENCE_UNREADABLE).evidenceReadable)
        every { rig.prefs.hasSettingsReadError } returns false
        assertReady("readable again")
        sql("DROP TABLE schedule_authority")
        assertFalse(assertBlocked("ledger", ScheduleAuthorityPreflightAssessor.BLOCKER_EVIDENCE_UNREADABLE).evidenceReadable)
    }

    @Test
    fun c04_unfinishedRestore_blocks() {
        val id = rig.create()
        journal().writeText("{}")
        assertBlocked("journal", ScheduleAuthorityPreflightAssessor.BLOCKER_RESTORE_UNRESOLVED)
        journal().delete()
        val restored = runBlocking { rig.repository.restoreAlarmsTransaction(listOf(rig.alarm(id)), isReplace = false) }.single()
        assertBlocked("restored, not scheduled", ScheduleAuthorityPreflightAssessor.BLOCKER_PENDING_RECONCILIATION, restored to CutoverAlarmState.RECONCILING)
    }

    @Test
    fun c05_ringingAlarmOfAnyKind_blocks() {
        val id = rig.create()
        rig.settings = AppSettings(activeAlarmId = id, activeAlarmState = "FIRING")
        assertBlocked("ringing", ScheduleAuthorityPreflightAssessor.BLOCKER_ACTIVE_SESSION_PROTECTED, id to CutoverAlarmState.ACTIVE_SESSION)
        rig.settings = AppSettings(activeAlarmId = 999L, activeAlarmState = "FIRING")
        assertBlocked("an alarm that is not in the list", ScheduleAuthorityPreflightAssessor.BLOCKER_ACTIVE_SESSION_PROTECTED)
    }

    @Test
    fun c06_snoozedAlarm_blocks_alsoWhenOnlyTheHistoryKnowsIt() {
        val id = rig.create(rig.definition(2))
        rig.settings = AppSettings(activeAlarmId = id, activeAlarmState = "SNOOZED")
        assertBlocked("active", ScheduleAuthorityPreflightAssessor.BLOCKER_ACTIVE_SESSION_PROTECTED, id to CutoverAlarmState.SNOOZED)
        rig.settings = AppSettings()
        assertReady("no snooze")
        val now = System.currentTimeMillis()
        runBlocking { rig.db.alarmEventDao().insert(AlarmEvent(alarmId = id, firedAt = now - 60_000L, scheduledTime = now - 60_000L, action = AlarmEvent.ACTION_SNOOZED, actionAt = now)) }
        assertBlocked("history", ScheduleAuthorityPreflightAssessor.BLOCKER_ACTIVE_SESSION_PROTECTED, id to CutoverAlarmState.SNOOZED)
    }

    @Test
    fun c07_rowOfAnotherDefinition_blocks() {
        val id = rig.create()
        sql("UPDATE alarms SET hour = (hour + 1) % 24 WHERE id = $id")
        assertBlocked("definition", ScheduleAuthorityPreflightAssessor.BLOCKER_UNEXPOSED_AUTHORITY, id to CutoverAlarmState.LEDGER_MISMATCH)
    }

    @Test
    fun c08_reusedId_blocks() {
        val id = rig.create()
        val token = rig.row(id)!!.instanceToken
        sql("UPDATE schedule_authority SET instanceToken = 'auth_${id}_gen_77_other' WHERE alarmId = $id")
        assertFalse(rig.report().cutoverReady)
        assertEquals(CutoverAlarmState.LEDGER_MISMATCH, rig.report().states[id])
        sql("UPDATE schedule_authority SET instanceToken = '$token' WHERE alarmId = $id")
        assertReady("own row")
    }

    @Test
    fun c09_rowOfAnEarlierRestore_blocks() {
        val id = rig.create()
        runBlocking { rig.db.scheduleAuthorityDao().incrementRestoreEpoch() }
        assertBlocked("epoch", ScheduleAuthorityPreflightAssessor.BLOCKER_RESTORE_UNRESOLVED, id to CutoverAlarmState.RESTORE_PENDING)
    }

    @Test
    fun c10_settledRowWithoutAReservation_blocks_andTheDuplicateIsNoProof() {
        val id = rig.create()
        cancelInOs(id)
        val report = assertBlocked("lost", ScheduleAuthorityPreflightAssessor.BLOCKER_OS_REGISTRATION_UNPROVEN, id to CutoverAlarmState.REGISTRATION_FAILED)
        assertTrue(ScheduleAuthorityPreflightAssessor.BLOCKER_DUPLICATE_NOT_OS_PROOF in report.blockerReasons)
    }

    @Test
    fun c10_reservationThatOnlyThePendingIntentRemembers_blocks() {
        val id = rig.create()
        rig.loseOsReservations()
        assertBlocked("no next alarm clock", ScheduleAuthorityPreflightAssessor.BLOCKER_OS_REGISTRATION_UNPROVEN, id to CutoverAlarmState.REGISTRATION_FAILED)
    }

    @Test
    fun c10_otherTimeInTheLedger_blocks() {
        val id = rig.create()
        sql("UPDATE schedule_authority SET desiredTriggerMillis = desiredTriggerMillis + 60000 WHERE alarmId = $id")
        assertBlocked("time", ScheduleAuthorityPreflightAssessor.BLOCKER_OS_REGISTRATION_UNPROVEN, id to CutoverAlarmState.REGISTRATION_FAILED)
    }

    @Test
    fun c10_onTheOwnerRoute_aDuplicateWithoutAReservation_isAFailure_andRecoveryReservesAgain() {
        val id = rig.create()
        rig.ownerActive = true
        runBlocking { rig.scheduler.schedule(rig.alarm(id)) }
        rig.loseOsReservations()
        PendingIntent.getBroadcast(context, id.toInt(), Intent(context, AlarmReceiver::class.java).setAction("com.sysadmindoc.alarmclock.ALARM_FIRE"),
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE)!!.cancel()
        assertTrue(runBlocking { rig.scheduler.schedule(rig.alarm(id)) } is ScheduleOutcome.RegistrationFailed)
        rig.boot()
        assertEquals(listOf(rig.alarm(id).nextTriggerTime), rig.os()[id])
    }

    @Test
    fun onTheOwnerRoute_nothingReservesOrCancelsAnAlarmThatTheOwnerRefuses() {
        val id = rig.create()
        sql("UPDATE schedule_authority SET reconcileState = 'QUARANTINE' WHERE alarmId = $id")
        rig.ownerActive = true
        val before = rig.os()
        runBlocking { rig.scheduler.schedule(rig.alarm(id)); rig.scheduler.rescheduleAllInBatches(forceRecalculate = true) }
        rig.boot(force = true)
        rig.health()
        assertEquals(before, rig.os())
        assertEquals("QUARANTINE", rig.row(id)!!.reconcileState)
    }

    @Test
    fun c11_missingPermission_blocks() {
        rig.create()
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        assertBlocked("permission", ScheduleAuthorityPreflightAssessor.BLOCKER_PERMISSION_MISSING)
    }

    @Test
    fun c12_disabledAlarms_needNoReservation() {
        val on = rig.create()
        val off = rig.create(rig.definition(7))
        runBlocking { rig.scheduler.cancelSuspending(off); rig.repository.setEnabled(off, false, 0L) }
        assertReady("one off", on to CutoverAlarmState.RESERVED, off to CutoverAlarmState.DISABLED)
    }

    @Test
    fun c13_pausedAlarm_isInOrder_butNotAfterThePause() {
        val id = rig.create()
        rig.settings = AppSettings(pauseUntilMillis = System.currentTimeMillis() + 90_000_000L)
        runBlocking { rig.scheduler.rescheduleAllInBatches(forceRecalculate = true) }
        assertReady("paused", id to CutoverAlarmState.NO_RESERVATION_NEEDED)
        rig.settings = AppSettings()
        assertBlocked("pause is over", ScheduleAuthorityPreflightAssessor.BLOCKER_OS_REGISTRATION_UNPROVEN, id to CutoverAlarmState.REGISTRATION_FAILED)
        runBlocking { rig.scheduler.rescheduleAllInBatches() }
        assertReady("scheduled again", id to CutoverAlarmState.RESERVED)
    }

    @Test
    fun c14_skippedAndMovedDays_areReady_withTheDayAfter() {
        fun exception(id: Long, type: String, to: Long = 0L): Long {
            val alarm = rig.alarm(id)
            runBlocking {
                rig.db.scheduleExceptionDao().insert(ScheduleException(alarmId = id, baseTriggerTime = alarm.nextTriggerTime, exceptionType = type,
                    overrideTriggerTime = to, generation = alarm.generation))
                rig.scheduler.schedule(alarm)
            }
            return alarm.nextTriggerTime
        }
        val skipped = rig.create()
        val day = exception(skipped, ScheduleException.TYPE_SKIP)
        assertTrue(rig.alarm(skipped).nextTriggerTime > day)
        val moved = rig.create(rig.definition(8))
        // A day is only moved within its date, so near midnight it is moved the other way.
        val base = rig.alarm(moved).nextTriggerTime
        fun dateOf(at: Long) = java.time.Instant.ofEpochMilli(at).atZone(java.time.ZoneId.systemDefault()).toLocalDate()
        val to = listOf(base + 3_600_000L, base - 3_600_000L).first { dateOf(it) == dateOf(base) }
        exception(moved, ScheduleException.TYPE_TIME_OVERRIDE, to)
        assertEquals(to, rig.alarm(moved).nextTriggerTime)
        assertReady("exceptions", skipped to CutoverAlarmState.RESERVED, moved to CutoverAlarmState.RESERVED)
    }

    @Test
    fun c14_holidays_moveOrEndTheReservation() {
        fun holidays(days: Long) = coEvery { rig.holidays.captureAuthorityWindow(any(), any()) } answers {
            val from = firstArg<LocalDate>()
            CapturedHolidayAuthorityWindow(from, secondArg(), null, null, (0L until days).associate { from.plusDays(it) to ManualHolidayOverride.FORCE_HOLIDAY }, System.currentTimeMillis())
        }
        holidays(2)
        val id = rig.create(rig.definition().copy(holidayPolicy = "EXCLUDE", skipOnHolidays = true))
        assertTrue("The holidays are left out", rig.alarm(id).nextTriggerTime > System.currentTimeMillis() + 86_400_000L)
        assertReady("holiday", id to CutoverAlarmState.RESERVED)
        holidays(1_000)
        runBlocking { rig.scheduler.schedule(rig.alarm(id)) }
        assertEquals(0L, rig.alarm(id).nextTriggerTime)
        assertReady("only holidays", id to CutoverAlarmState.NO_RESERVATION_NEEDED)
        holidays(0)
        assertBlocked("a workday again", ScheduleAuthorityPreflightAssessor.BLOCKER_OS_REGISTRATION_UNPROVEN, id to CutoverAlarmState.REGISTRATION_FAILED)
    }

    @Test
    fun c15to17_editDeleteAndRing_endAReport() {
        val edited = rig.create()
        val deleted = rig.create(rig.definition(7))
        val rung = rig.create(rig.definition(9))
        fun afterReport(change: suspend () -> Unit) {
            val report = assertReady("before")
            assertTrue("Nothing changed", runBlocking { rig.assessor.isCurrent(report) })
            runBlocking { change() }
            assertFalse("The report is of the past", runBlocking { rig.assessor.isCurrent(report) })
        }
        afterReport { rig.repository.update(rig.definition(11).copy(id = edited, nextTriggerTime = 0L)); rig.scheduler.schedule(rig.alarm(edited)) }
        afterReport { rig.scheduler.cancelSuspending(deleted); rig.repository.delete(rig.alarm(deleted)) }
        afterReport { rig.settings = AppSettings(activeAlarmId = rung, activeAlarmState = "FIRING") }
    }

    @Test
    fun c15_changeDuringTheCheck_blocks() {
        val id = rig.create()
        var reads = 0
        coEvery { rig.prefs.getCurrentSettings() } answers {
            if (++reads == 1) sql("UPDATE alarms SET label = 'changed' WHERE id = $id")
            rig.settings
        }
        assertBlocked("changed", ScheduleAuthorityPreflightAssessor.BLOCKER_CHANGED_DURING_CHECK)
    }

    @Test
    fun c20_checking_changesNothing() {
        rig.create()
        rig.createBeforeLedger(rig.definition(7))
        fun state() = Triple(rig.os(), runBlocking { rig.repository.getAll() to rig.db.scheduleAuthorityDao().getAllAuthorities() }, DirectBootAlarmCache.read(context))
        val before = state()
        repeat(3) { rig.report() }
        assertEquals(before, state())
    }

    @Test
    fun otherOpenQuestions_block() {
        val id = rig.create()
        val epoch = ScheduleAuthorityPreflightAssessor.BLOCKER_DIRECT_BOOT_ORDER_UNSAFE
        sql("UPDATE schedule_authority_meta SET bootstrapState = 'ENFORCED'")
        assertBlocked("V2 in force", epoch)
        sql("UPDATE schedule_authority_meta SET bootstrapState = 'INITIALIZED'")
        DirectBootAlarmCache.clear(context)
        assertBlocked("empty V1 slot", epoch)
        runBlocking { rig.scheduler.schedule(rig.alarm(id)) }
        assertReady("slot is back")
        runBlocking { rig.db.durableOperationIntentDao().insertValidatedIntent(DurableOperationIntent("op", id, 1L, rig.row(id)!!.instanceToken, "SNOOZE", null, null, null, "PENDING", 1L)) }
        assertBlocked("operation", ScheduleAuthorityPreflightAssessor.BLOCKER_UNRESOLVED_DURABLE_INTENT, id to CutoverAlarmState.OPERATION_PENDING)
        sql("DELETE FROM durable_operation_intent")
        val soon = rig.create(rig.definition(hours = 0).let { a -> java.time.ZonedDateTime.now().plusMinutes(10).let { t -> a.copy(hour = t.hour, minute = t.minute, nextTriggerTime = 0L) } })
        assertBlocked("soon", ScheduleAuthorityPreflightAssessor.BLOCKER_RESERVATION_TOO_CLOSE, soon to CutoverAlarmState.DUE_SOON)
    }
}
