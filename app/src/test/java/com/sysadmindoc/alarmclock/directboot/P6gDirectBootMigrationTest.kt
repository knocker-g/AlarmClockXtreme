package com.sysadmindoc.alarmclock.directboot

import android.app.AlarmManager
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.directboot.outputauthority.SharedOutputAuthorityGate
import com.sysadmindoc.alarmclock.domain.AlarmScheduler.DirectBootLane
import com.sysadmindoc.alarmclock.domain.AlarmScheduler.DirectBootProjectionHookOutcome
import com.sysadmindoc.alarmclock.domain.P6eRig
import kotlinx.coroutines.runBlocking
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
import org.robolectric.shadows.ShadowAlarmManager

/**
 * P6-G: the way from the single V1 slot to the V2 queue and back. V2 is enabled for the test only. The scheduler, the
 * ledger, the projection, the reconciler and AlarmManager's record of reservations are the real ones.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class P6gDirectBootMigrationTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val de = context.createDeviceProtectedStorageContext()
    private val rig = P6eRig(context, ownerActive = true, projects = true)
    private val gate = SharedOutputAuthorityGate.getInstance(context)
    private var cancelFails = false
    /** Robolectric keeps the reservations of each context apart, so all calls go through this one. */
    private val onePhone = object : ContextWrapper(context) {
        override fun getApplicationContext(): Context = this
        override fun createDeviceProtectedStorageContext(): Context = de
    }
    private val real = AndroidDirectBootExactAlarmManager(onePhone)
    private val boundary = object : DirectBootExactAlarmManagerBoundary by real {
        override fun cancelExactAlarm(identity: DirectBootV2NormalIntentIdentity) =
            if (cancelFails) ExactCancellationResult.CancellationFailure("test") else real.cancelExactAlarm(identity)
    }
    private val reconciler = DirectBootRegistrationReconciler.createForTesting(de, boundary)

    @Before
    fun setUp() {
        clear()
        androidx.work.testing.WorkManagerTestInitHelper.initializeTestWorkManager(context)
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, 7)
        rig.scheduler.testDirectBootReconciler = reconciler
        rig.scheduler.testDirectBootReconcilerHook = { reconciler.reconcile() }
    }

    @After
    fun tearDown() {
        v2(false)
        DirectBootAlarmReceiver.resetSeamsForTesting()
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        clear()
        rig.db.close()
    }

    private fun clear() {
        gate.arbiter.clearForTesting()
        DirectBootServiceTestFixture.clearAllDirectBootPrefs(de)
        DirectBootAlarmCache.clearQueue(de)
        de.getSharedPreferences(DirectBootDeliveryLedger.PREFS_NAME, 0).edit().clear().commit()
        DirectBootAlarmCache.clear(context)
    }

    private fun v2(on: Boolean) {
        gate.isEnabled = on
        rig.scheduler.v2RegistrationCapableProvider = { on }
        DirectBootAlarmReceiver.v2DeliveryCapableProvider = { on }
    }

    private fun align() = runBlocking { rig.scheduler.alignDirectBootLane() }
    private fun project() = runBlocking { rig.scheduler.runDirectBootProjectionHook("TEST") }
    private fun state() = runBlocking { rig.db.scheduleAuthorityDao().getMetaById(1)!!.bootstrapState }
    private fun setState(value: String) = rig.db.openHelper.writableDatabase.execSQL("UPDATE schedule_authority_meta SET bootstrapState = '$value'")
    private fun queued() = DirectBootAlarmCache.readQueue(de).map { it.alarmId }.takeIf {
        DirectBootAlarmCache.inspectQueueStorageState(de) is QueueStorageState.ValidWithItems
    }.orEmpty()
    private fun slot() = DirectBootAlarmCache.read(context)?.alarmId
    private fun reservedV2() = shadowOf(de.getSystemService(AlarmManager::class.java)).scheduledAlarms.map { shadowOf(it.operation!!).savedIntent }
        .filter { it.action == DirectBootV2NormalIntentIdentity.ACTION_FIRE_V2_NORMAL_ALARM }
        .map { it.getLongExtra(DirectBootV2NormalIntentIdentity.EXTRA_ALARM_ID, -1L) }
    private fun create(hours: Long) = rig.create(rig.definition(hours))

    @Test
    fun everyAlarmReady_movesToV2_keepsTheV1Slot() {
        val (b, a, c) = listOf(create(6), create(5), create(7))
        v2(true)
        assertEquals(DirectBootLane.V2, align())
        assertEquals("ENFORCED", state())
        assertEquals(listOf(a, b, c), queued())
        assertEquals(listOf(a), reservedV2())
        assertEquals("V1 still rings if the queue cannot be used at the next boot", a, slot())
        assertEquals("The ordinary reservations are untouched", setOf(a, b, c), rig.os().keys - (-1L))
    }

    @Test
    fun repeatedCheck_changesNothing() {
        val a = create(5)
        v2(true)
        align()
        val before = de.getSharedPreferences("direct_boot_next_alarm", 0).all.toString()
        repeat(3) { assertEquals(DirectBootLane.V2, align()) }
        assertEquals(before, de.getSharedPreferences("direct_boot_next_alarm", 0).all.toString())
        assertEquals(listOf(a), reservedV2())
    }

    @Test
    fun production_neverTouchesDeviceStorageOrReservations() {
        create(5)
        create(6)
        val slotBefore = DirectBootAlarmCache.read(context)
        for (owner in listOf(false, true)) {
            rig.ownerActive = owner
            assertEquals(DirectBootLane.V1, align())
        }
        assertEquals("INITIALIZED", state())
        assertTrue(DirectBootAlarmCache.inspectQueueStorageState(de) is QueueStorageState.Absent)
        assertTrue(DirectBootRegistrationMarker.read(de) is MarkerReadResult.Absent)
        assertEquals(slotBefore, DirectBootAlarmCache.read(context))
        assertEquals(emptyList<Long>(), reservedV2())
    }

    @Test
    fun oneMissingPartOfV2_isNotV2() {
        create(5)
        for (missing in 0..3) {
            v2(true)
            when (missing) {
                0 -> gate.isEnabled = false
                1 -> rig.scheduler.v2RegistrationCapableProvider = { false }
                2 -> DirectBootAlarmReceiver.v2DeliveryCapableProvider = { false }
                3 -> rig.ownerActive = false
            }
            assertEquals("part $missing", DirectBootLane.V1, align())
            assertEquals("INITIALIZED", state())
            assertEquals(emptyList<Long>(), queued())
            rig.ownerActive = true
        }
    }

    @Test
    fun oneAlarmNotSettled_orWithoutLedgerRow_everythingStaysOnV1() {
        val a = create(5)
        val b = create(6)
        v2(true)
        rig.db.openHelper.writableDatabase.execSQL("UPDATE schedule_authority SET reconcileState = 'RECONCILING' WHERE alarmId = $b")
        assertEquals(DirectBootLane.WAITING_FOR_V2, align())
        rig.db.openHelper.writableDatabase.execSQL("DELETE FROM schedule_authority WHERE alarmId = $b")
        assertEquals(DirectBootLane.WAITING_FOR_V2, align())
        assertEquals("INITIALIZED", state())
        assertEquals(emptyList<Long>(), queued())
        assertEquals(a, slot())
    }

    @Test
    fun reservationRefused_theMoveIsTakenBack_andRepeatedLater() {
        val a = create(5)
        v2(true)
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        assertEquals(DirectBootLane.WAITING_FOR_V2, align())
        assertEquals("INITIALIZED", state())
        assertEquals(emptyList<Long>(), queued())
        assertEquals(a, slot())
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        assertEquals(DirectBootLane.V2, align())
        assertEquals(listOf(a), reservedV2())
    }

    @Test
    fun interruptedAfterTheStateWasSet_theBootUsesV1_andTheNextRunFinishes() {
        val a = create(5)
        val b = create(6)
        v2(true)
        setState("ENFORCED")
        assertTrue("No queue yet: V1 rings", DirectBootAlarmCache.slotIsOutsideQueue(context))
        assertTrue(DirectBootAlarmCache.scheduleCachedAlarmWithResult(context).isArmed)
        assertEquals(DirectBootLane.V2, align())
        assertEquals(listOf(a, b), queued())
        assertEquals(listOf(a), reservedV2())
    }

    @Test
    fun interruptedAfterTheQueueWasWritten_theBootArmsTheQueueOnce() {
        val a = create(5)
        v2(true)
        align()
        rig.loseOsReservations()
        de.getSystemService(AlarmManager::class.java).run { shadowOf(this).scheduledAlarms.toList().forEach { cancel(it.operation!!) } }
        assertEquals(emptyList<Long>(), reservedV2())
        Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, 8)
        reconciler.reconcile()
        assertEquals(listOf(a), reservedV2())
        assertFalse("V1 must not ring the same alarm", DirectBootAlarmCache.slotIsOutsideQueue(context))
    }

    @Test
    fun disabledAgain_returnsToV1_andLateV2EventsStaySilent() {
        val a = create(5)
        val b = create(6)
        v2(true)
        align()
        val late = DirectBootV2NormalIntentIdentity.fromQueueItem(DirectBootAlarmCache.readQueue(de).first()).createIntent(context)
        DirectBootAlarmCache.clear(context)
        v2(false)
        assertEquals(DirectBootLane.V1, align())
        assertEquals("INITIALIZED", state())
        assertEquals(emptyList<Long>(), queued())
        assertEquals(emptyList<Long>(), reservedV2())
        assertEquals("The earliest alarm is back in the slot", a, slot())
        assertEquals(setOf(a, b), rig.os().keys - (-1L))
        var started = false
        val phone = object : ContextWrapper(context) {
            override fun startForegroundService(service: Intent) = null.also { started = true }
        }
        DirectBootAlarmReceiver().onReceive(phone, late)
        v2(true)
        DirectBootAlarmReceiver().onReceive(phone, late)
        assertFalse(started)
    }

    @Test
    fun ownerRouteOffToo_returnsToV1() {
        val a = create(5)
        v2(true)
        align()
        rig.ownerActive = false
        assertEquals(DirectBootLane.V1, align())
        assertEquals(emptyList<Long>(), reservedV2())
        assertEquals(a, slot())
        assertEquals(DirectBootProjectionHookOutcome.SkippedLegacyOnly, project())
    }

    @Test
    fun returnInterrupted_isRepeatedUntilNothingIsLeft() {
        val a = create(5)
        v2(true)
        align()
        v2(false)
        cancelFails = true
        assertEquals(DirectBootLane.WAITING_FOR_V1, align())
        assertEquals("ENFORCED", state())
        assertEquals("The queue still names what has to be taken back", listOf(a), queued())
        assertEquals(a, slot())
        cancelFails = false
        assertEquals(DirectBootLane.V1, align())
        assertEquals(emptyList<Long>(), reservedV2())
    }

    @Test
    fun damagedQueue_doesNotBlockTheReturn() {
        val a = create(5)
        v2(true)
        align()
        de.getSharedPreferences("direct_boot_next_alarm", 0).run {
            val key = all.entries.single { (it.value as? String)?.contains("\"items\"") == true }.key
            edit().putString(key, "{broken").commit()
        }
        val broken = de.getSharedPreferences("direct_boot_next_alarm", 0).all.toString()
        assertEquals("V2 cannot write into it", 0, queued().size)
        assertTrue(broken.contains("{broken"))
        assertEquals("While V2 is on, V1 takes over", DirectBootLane.V1, align())
        assertEquals(a, slot())
        assertEquals(emptyList<Long>(), reservedV2())
        assertEquals("The next run moves again", DirectBootLane.V2, align())
        assertEquals(listOf(a), queued())
    }

    @Test
    fun damagedQueue_andV2Disabled_returnsToV1() {
        val a = create(5)
        v2(true)
        align()
        de.getSharedPreferences("direct_boot_next_alarm", 0).run {
            val key = all.entries.single { (it.value as? String)?.contains("\"items\"") == true }.key
            edit().putString(key, "{broken").commit()
        }
        v2(false)
        assertEquals(DirectBootLane.V1, align())
        assertEquals(a, slot())
        assertEquals(emptyList<Long>(), reservedV2())
    }

    @Test
    fun thereAndBackAndThere_withChangesInBetween() {
        val a = create(5)
        val b = create(6)
        v2(true)
        assertEquals(DirectBootLane.V2, align())
        v2(false)
        assertEquals(DirectBootLane.V1, align())
        runBlocking { rig.scheduler.cancelSuspending(a); rig.repository.deleteById(a) }
        val c = create(4)
        v2(true)
        assertEquals(DirectBootLane.V2, align())
        assertEquals(listOf(c, b), queued())
        assertEquals(listOf(c), reservedV2())
    }

    @Test
    fun onV2_newDeletedAndSwitchedOffAlarmsAreFollowed() {
        val a = create(5)
        val b = create(6)
        v2(true)
        align()
        val c = create(4)
        assertEquals(listOf(c, a, b), queued())
        runBlocking { rig.scheduler.cancelSuspending(c); rig.repository.deleteById(c) }
        assertEquals(listOf(a, b), queued())
        runBlocking { rig.repository.setEnabled(a, false, 0L); rig.scheduler.cancelSuspending(a) }
        project()
        assertEquals(listOf(b), queued())
        assertEquals(listOf(b), reservedV2())
    }

    @Test
    fun bootWork_makesTheMove_andTheReturn() {
        val a = create(5)
        v2(true)
        rig.boot(Intent.ACTION_MY_PACKAGE_REPLACED)
        assertEquals("ENFORCED", state())
        assertEquals(listOf(a), queued())
        v2(false)
        rig.health()
        assertEquals("INITIALIZED", state())
        assertEquals(emptyList<Long>(), reservedV2())
    }

    @Test
    fun moreThanFive_theLaterOnesAreReported_sameTimeByTheOrderOfCreation() {
        val ids = (1..4).map { create(it.toLong()) } + (1..3).map { rig.create(rig.definition(9, label = "same$it")) }
        v2(true)
        align()
        val result = (project() as DirectBootProjectionHookOutcome.Succeeded).result
        assertEquals(ids.take(5), queued())
        assertEquals(ids.drop(5).toSet(), result.beyondCapacity)
        runBlocking { rig.scheduler.cancelSuspending(ids[0]); rig.repository.deleteById(ids[0]) }
        assertEquals(ids.subList(1, 6), queued())
    }

    @Test
    fun exactlyFive_nothingIsLeftOut() {
        val ids = (1..5).map { create(it.toLong()) }
        v2(true)
        align()
        assertEquals(ids, queued())
        assertEquals(emptySet<Long>(), (project() as DirectBootProjectionHookOutcome.Succeeded).result.beyondCapacity)
    }

    @Test
    fun snoozedQuickAlarm_keepsTheV1Slot_whileV2HasTheOrdinaryOnes() {
        val a = create(5)
        v2(true)
        align()
        val until = System.currentTimeMillis() + 600_000L
        val q = runBlocking {
            rig.repository.save(Alarm(id = 0, hour = 1, minute = 1, label = "q", isEnabled = true, kind = Alarm.KIND_QUICK, quickTriggerEpochMs = until - 900_000L))
        }
        val snoozed = runBlocking { rig.scheduler.scheduleSnoozeAt(rig.alarm(q), until) }
        assertTrue("$snoozed", snoozed is com.sysadmindoc.alarmclock.domain.ScheduleOutcome.Armed)
        assertEquals(q, slot())
        val b = create(0L + 1)
        assertEquals("An ordinary alarm does not push it out", q, slot())
        assertEquals(listOf(b, a), queued())
        assertTrue(DirectBootAlarmCache.slotIsOutsideQueue(context))
        assertEquals("The deadline of the snooze is unchanged", until, DirectBootAlarmCache.read(context)!!.triggerTime)
        assertEquals(listOf(until), rig.os()[q])
        assertTrue(runBlocking { rig.scheduler.cancelSuspending(q) })
        assertNull("It can be cancelled again", rig.os()[q])
        assertEquals("The slot goes back to the earliest ordinary alarm", b, slot())
    }

    /** What deleted, switched-off and imported alarms leave in the ledger. None of it can ring, so none of it blocks V2. */
    @Test
    fun leftoverRowsDoNotStopTheOtherAlarms() {
        val a = create(5)
        val (deletedBefore, off, imported) = listOf(create(1), create(2), create(3))
        rig.ownerActive = false
        runBlocking {
            rig.scheduler.cancelSuspending(deletedBefore); rig.repository.deleteById(deletedBefore)
            rig.scheduler.cancelSuspending(off); rig.repository.setEnabled(off, false, 0L)
            rig.repository.importDisabledAtomically(listOf(rig.definition(4)))
        }
        rig.db.openHelper.writableDatabase.execSQL("UPDATE schedule_authority SET lifecycle = 'DISABLED', reconcileState = 'RECONCILING', desiredOperation = 'CANCEL', desiredTriggerMillis = NULL WHERE alarmId = $imported")
        rig.db.openHelper.writableDatabase.execSQL("UPDATE alarms SET isEnabled = 0 WHERE id = $imported")
        rig.ownerActive = true
        v2(true)
        assertEquals(DirectBootLane.V2, align())
        assertEquals(listOf(a), queued())
    }

    @Test
    fun snoozedOrdinaryAlarm_isInTheQueueWithItsOwnDeadline_andNotMovedWithTheZone() {
        val a = create(5)
        val b = create(6)
        v2(true)
        align()
        val until = System.currentTimeMillis() + 540_000L
        runBlocking { rig.scheduler.scheduleSnoozeAt(rig.alarm(b), until) }
        val items = DirectBootAlarmCache.readQueue(de)
        assertEquals(listOf(b, a), items.map { it.alarmId })
        assertEquals(until, items[0].triggerTime)
        assertEquals("", items[0].localTrigger)
        assertTrue(items[1].localTrigger.isNotBlank())
    }

    @Test
    fun v1ReservationOfTheLastBoot_isTakenBackByTheMove() {
        val a = create(5)
        assertTrue(DirectBootAlarmCache.scheduleCachedAlarmWithResult(context).isArmed)
        assertEquals(a, DirectBootAlarmCache.readArmedFallback(context)?.alarmId)
        v2(true)
        align()
        assertNull(DirectBootAlarmCache.readArmedFallback(context))
        assertEquals(listOf(a), reservedV2())
    }

    /** Due three seconds ago, with the V2 reservation that the phone delivers now. */
    private fun dueNow(): Pair<Long, Intent> {
        val id = create(5)
        v2(true)
        align()
        val due = System.currentTimeMillis() - 3_000L
        val item = DirectBootAlarmCache.readQueue(de).single().copy(triggerTime = due)
        DirectBootAlarmCache.clearQueue(de)
        val payload = org.json.JSONObject().put("schemaVersion", 3).put("items", org.json.JSONArray().put(item.toJson()))
        de.getSharedPreferences("direct_boot_next_alarm", 0).edit().putString(DirectBootAlarmCache.KEY_QUEUE_PAYLOAD, payload.toString()).commit()
        de.getSystemService(AlarmManager::class.java).let { am -> shadowOf(am).scheduledAlarms.toList().forEach { am.cancel(it.operation!!) } }
        DirectBootAlarmReceiver.reconcilerSeam = { reconciler }
        return id to DirectBootV2NormalIntentIdentity.fromQueueItem(item).createIntent(context)
    }

    private fun started() = shadowOf(context as Application).nextStartedService?.component?.className?.substringAfterLast('.')
    private fun v2Times() = shadowOf(de.getSystemService(AlarmManager::class.java)).scheduledAlarms
        .filter { shadowOf(it.operation!!).savedIntent.action == DirectBootV2NormalIntentIdentity.ACTION_FIRE_V2_NORMAL_ALARM }.map { it.triggerAtMs }

    /** Found on API 37: both rang for the same time, and V2 has neither Snooze nor the alarm's own sound. */
    @Test
    fun unlocked_theOrdinaryAlarmGoesFirst_andV2WaitsBehindIt() {
        val (_, fire) = dueNow()
        val due = fire.getLongExtra(DirectBootV2NormalIntentIdentity.EXTRA_TRIGGER_TIME, 0L)
        DirectBootAlarmReceiver().onReceive(context, fire)
        assertNull(started())
        assertEquals("V2 comes back in case the ordinary one does not ring", listOf(due + 15_000L), v2Times())
        assertEquals("Still in the queue", 1, queued().size)
    }

    @Test
    fun beforeTheUnlock_orWithoutAnOrdinaryReservation_v2RingsAtOnce() {
        for (locked in listOf(true, false)) {
            val (id, fire) = dueNow()
            if (locked) shadowOf(context.getSystemService(android.os.UserManager::class.java)).setUserUnlocked(false)
            else android.app.PendingIntent.getBroadcast(
                context, id.toInt(),
                Intent(context, com.sysadmindoc.alarmclock.receiver.AlarmReceiver::class.java).setAction("com.sysadmindoc.alarmclock.ALARM_FIRE"),
                android.app.PendingIntent.FLAG_NO_CREATE or android.app.PendingIntent.FLAG_IMMUTABLE
            ).cancel()
            try {
                DirectBootAlarmReceiver().onReceive(context, fire)
                assertEquals("locked: $locked", "DirectBootAlarmService", started())
            } finally {
                shadowOf(context.getSystemService(android.os.UserManager::class.java)).setUserUnlocked(true)
            }
            v2(false); clear(); runBlocking { rig.db.alarmDao().getById(id)?.let { rig.db.alarmDao().delete(it) } }; setState("INITIALIZED")
        }
    }
}
