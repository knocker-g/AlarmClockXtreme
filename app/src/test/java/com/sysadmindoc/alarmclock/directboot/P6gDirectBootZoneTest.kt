package com.sysadmindoc.alarmclock.directboot

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.UserManager
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import com.sysadmindoc.alarmclock.data.local.entity.DirectBootOccurrenceReceipt
import com.sysadmindoc.alarmclock.data.local.entity.ScheduleException
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.directboot.outputauthority.SharedOutputAuthorityGate
import com.sysadmindoc.alarmclock.domain.P6eRig
import com.sysadmindoc.alarmclock.receiver.BootReceiver
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.TimeZone
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** P6-G, residual risk R4: the device zone changes before the first unlock. V2 is enabled for the test only. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class P6gDirectBootZoneTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val de = context.createDeviceProtectedStorageContext()
    private val home = TimeZone.getDefault()
    private val gate = SharedOutputAuthorityGate.getInstance(context)
    private var now = 0L
    private var bootAt = 0L
    private val os = linkedMapOf<String, DirectBootV2NormalIntentIdentity>()
    private val boundary = object : DirectBootExactAlarmManagerBoundary {
        override fun canScheduleExactAlarms() = true
        override fun registerExactAlarm(identity: DirectBootV2NormalIntentIdentity) =
            ExactRegistrationResult.Accepted(identity).also { os[identity.toUriString()] = identity }
        override fun cancelExactAlarm(identity: DirectBootV2NormalIntentIdentity) =
            ExactCancellationResult.Accepted(identity).also { os.remove(identity.toUriString()) }
    }

    @Before
    fun setUp() {
        androidx.work.testing.WorkManagerTestInitHelper.initializeTestWorkManager(context)
        clear()
        org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(true)
        zone("Asia/Tokyo")
        Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, 7)
    }

    @After
    fun tearDown() {
        locked(false)
        clear()
        gate.isEnabled = false
        TimeZone.setDefault(home)
    }

    private fun clear() {
        DirectBootServiceTestFixture.clearAllDirectBootPrefs(de)
        DirectBootAlarmCache.clearQueue(de)
        de.getSharedPreferences(DirectBootDeliveryLedger.PREFS_NAME, 0).edit().clear().commit()
        DirectBootAlarmCache.clear(context)
    }

    private fun zone(id: String) = TimeZone.setDefault(TimeZone.getTimeZone(id))
    private fun locked(on: Boolean) = shadowOf(context.getSystemService(UserManager::class.java)).setUserUnlocked(!on)
    private fun at(local: String, zone: String) = LocalDateTime.parse(local).atZone(ZoneId.of(zone)).toInstant().toEpochMilli()

    private fun item(id: Long, local: String, zone: String = "Asia/Tokyo") = DirectBootQueueItem(
        kind = DirectBootQueueItem.KIND_NORMAL, alarmId = id, triggerTime = at(local, zone), instanceToken = "token-$id", restoreEpoch = 9L,
        localTrigger = local, projectedZone = zone
    )

    private fun DirectBootQueueItem.moved(zone: String) = inZone(ZoneId.of(zone))
    private fun queue() = DirectBootAlarmCache.readQueue(de)
    private fun missed() = (DirectBootMissedStore.readUnacknowledgedRecords(de) as? MissedStoreStorageState.ValidWithRecords)
        ?.records.orEmpty().map { it.alarmId }

    private fun reconcile() = DirectBootRegistrationReconciler.createForTesting(
        context = de, osBoundary = boundary, clock = { now }, bootProvenanceProvider = { BootProvenance(7, now - bootAt, bootAt) }
    ).reconcile(RegistrationRequest(requestId = "test", reason = "test"))

    @Test
    fun theLocalTimeStays_inEveryDirection() {
        for ((from, to) in listOf("Asia/Tokyo" to "Europe/London", "Europe/London" to "Asia/Tokyo", "Asia/Tokyo" to "America/New_York",
            "Pacific/Apia" to "Pacific/Pago_Pago")) {
            val moved = item(1L, "2026-12-26T07:00", from).moved(to)
            assertEquals("$from to $to", at("2026-12-26T07:00", to), moved.triggerTime)
            assertEquals(to, moved.projectedZone)
        }
        val apia = item(1L, "2026-12-26T07:00", "Pacific/Apia")
        assertEquals("24 hours apart", 24 * 3_600_000L, apia.moved("Pacific/Pago_Pago").triggerTime - apia.triggerTime)
    }

    @Test
    fun skippedAndRepeatedHours_followTheRuleOfTheCeCalculation() {
        val gap = item(1L, "2027-03-14T02:30").moved("America/New_York")
        assertEquals("02:30 does not exist: the first existing moment", at("2027-03-14T03:00", "America/New_York"), gap.triggerTime)
        assertEquals("And 02:30 again in a zone that has it", at("2027-03-14T02:30", "Europe/London"), gap.moved("Europe/London").triggerTime)
        val overlap = item(1L, "2026-11-01T01:30").moved("America/New_York")
        assertEquals("01:30 comes twice: the first", ZonedDateTime.parse("2026-11-01T01:30-04:00[America/New_York]").toInstant().toEpochMilli(), overlap.triggerTime)
    }

    @Test
    fun severalChanges_endWhereOneChangeWouldEnd() {
        val start = item(1L, "2026-12-26T07:00")
        val several = start.moved("Europe/London").moved("America/New_York").moved("Pacific/Kiritimati").moved("Europe/London")
        assertEquals(start.moved("Europe/London"), several)
        assertEquals(start, several.moved("Asia/Tokyo"))
    }

    @Test
    fun withoutProof_theInstantStays() {
        val whole = item(1L, "2026-12-26T07:00")
        for (kept in listOf(
            whole.copy(localTrigger = "", projectedZone = ""), whole.copy(localTrigger = "nonsense"), whole.copy(projectedZone = "No/Where"),
            whole.copy(projectedZone = ""), whole.copy(localTrigger = "2026-12-26T08:00"), whole.copy(triggerTime = whole.triggerTime + 60_000L),
            whole.copy(timezonePolicy = Alarm.TIMEZONE_POLICY_FIXED, fixedTimezoneId = "Asia/Tokyo"), whole.copy(kind = DirectBootQueueItem.KIND_QUICK)
        )) assertSame(kept, kept.moved("Europe/London"))
    }

    @Test
    fun storage_oldItemsAreRead_andNewItemsStayReadableForTheOldVersion() {
        val old = item(1L, "2026-12-26T07:00").copy(localTrigger = "", projectedZone = "")
        val json = old.toJson()
        assertFalse(json.has("localTrigger") || json.has("projectedZone"))
        assertEquals("", DirectBootQueueItem.fromJson(JSONObject(json.toString())).localTrigger)
        val new = item(1L, "2026-12-26T07:00").toJson()
        assertEquals("The version that older builds accept", 3, new.getInt("schemaVersion"))
        assertEquals("Only these two are new", setOf("localTrigger", "projectedZone"),
            new.keys().asSequence().toSet() - json.keys().asSequence().toSet())
        assertTrue(DirectBootAlarmCache.writeQueue(de, listOf(item(1L, "2026-12-26T07:00"))))
        assertEquals("2026-12-26T07:00", queue().single().localTrigger)
    }

    @Test
    fun damagedOrUnknownStorage_isNotRewritten() {
        val prefs = de.getSharedPreferences("direct_boot_next_alarm", 0)
        assertTrue(DirectBootAlarmCache.writeQueue(de, listOf(item(1L, "2026-12-26T07:00"))))
        val key = prefs.all.entries.single { (it.value as? String)?.contains("\"items\"") == true }.key
        for (bad in listOf("{", "{\"schemaVersion\":99,\"items\":[]}")) {
            prefs.edit().putString(key, bad).commit()
            assertFalse(DirectBootAlarmCache.moveQueueToZone(de, ZoneId.of("Europe/London")))
            assertEquals(bad, prefs.getString(key, null))
        }
    }

    @Test
    fun whileLocked_theNextPassMovesTheQueue_sortsItAgain_andReplacesTheReservation() {
        val fixed = item(2L, "2026-12-26T09:00").copy(localTrigger = "", projectedZone = "")
        now = at("2026-12-26T05:00", "Asia/Tokyo"); bootAt = now - 60_000L
        assertTrue(DirectBootAlarmCache.writeQueue(de, listOf(item(1L, "2026-12-26T07:00"), fixed)))
        reconcile()
        assertEquals(listOf(1L), os.values.map { it.alarmId })
        zone("Europe/London")
        reconcile()
        assertEquals("Unlocked: the CE side decides", listOf(1L, 2L), queue().map { it.alarmId })
        locked(true)
        reconcile()
        assertEquals(listOf(2L, 1L), queue().map { it.alarmId })
        assertEquals(listOf(2L), os.values.map { it.alarmId })
        assertEquals(at("2026-12-26T07:00", "Europe/London"), queue().last().triggerTime)
        assertEquals("No label, note or definition", 16, queue().last().toJson().length())
    }

    /** V2 rings at 07:00 Tokyo instead of 07:00 London. After another restart V1 must not ring at 07:00 London as well. */
    @Test
    fun theV1Slot_movesWithTheSameOccurrence_andKeepsAnotherAlarm() {
        locked(true)
        val london = item(1L, "2026-12-26T07:00", "Europe/London")
        now = at("2026-12-25T07:00", "Asia/Tokyo"); bootAt = now - 60_000L
        for ((slotId, expected) in listOf(1L to at("2026-12-26T07:00", "Asia/Tokyo"), 2L to london.triggerTime)) {
            clear()
            DirectBootAlarmCache.saveIfEarlier(context, Alarm(id = slotId, hour = 7, minute = 0, isEnabled = true, generation = 1, revision = 1), london.triggerTime, now)
            assertTrue(DirectBootAlarmCache.writeQueue(de, listOf(london)))
            reconcile()
            assertEquals(expected, DirectBootAlarmCache.read(context)?.triggerTime)
        }
    }

    @Test
    fun theNewTimeHasJustPassed_ringsLate_andALongPassedOneIsMissed() {
        locked(true)
        now = at("2026-12-26T07:02", "Asia/Tokyo"); bootAt = now - 3_600_000L
        assertTrue(DirectBootAlarmCache.writeQueue(de, listOf(item(1L, "2026-12-26T07:00", "Europe/London"))))
        reconcile()
        assertEquals("Within 300 seconds of this boot: KNO-75 rings it", listOf(1L), os.values.map { it.alarmId })
        clear(); os.clear()
        now = at("2026-12-26T07:30", "Asia/Tokyo")
        assertTrue(DirectBootAlarmCache.writeQueue(de, listOf(item(2L, "2026-12-26T07:00", "Europe/London"))))
        reconcile()
        assertEquals(emptyList<Long>(), os.values.map { it.alarmId })
        assertEquals(listOf(2L), missed())
        assertEquals(emptyList<DirectBootQueueItem>(), queue())
    }

    @Test
    fun aRestartWhileTravelling_usesTheZoneOfTheNewBoot() {
        locked(true)
        now = at("2026-12-26T05:00", "Asia/Tokyo"); bootAt = now - 60_000L
        assertTrue(DirectBootAlarmCache.writeQueue(de, listOf(item(1L, "2026-12-26T07:00"))))
        reconcile()
        os.clear()
        zone("America/New_York")
        now += 1_800_000L; bootAt = now - 30_000L
        reconcile()
        assertEquals(at("2026-12-26T07:00", "America/New_York"), os.values.single().triggerTime)
    }

    @Test
    fun zoneBroadcastWhileLocked_onlyWithV2() {
        locked(true)
        var calls = 0
        val receiver = BootReceiver().apply {
            testScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined)
            reconcilerProvider = { calls++; DirectBootRegistrationReconciler.createForTesting(de, boundary) }
        }
        receiver.onReceive(context, Intent(Intent.ACTION_TIMEZONE_CHANGED))
        assertEquals("Production", 0, calls)
        receiver.v2DeliveryCapableProvider = { true }
        receiver.onReceive(context, Intent(Intent.ACTION_TIMEZONE_CHANGED))
        assertEquals(1, calls)
    }

    private fun projected(rig: P6eRig): Map<Long, DirectBootQueueItem> {
        gate.isEnabled = true
        rig.scheduler.v2RegistrationCapableProvider = { true }
        DirectBootAlarmReceiver.v2DeliveryCapableProvider = { true }
        try {
            rig.scheduler.testDirectBootReconcilerHook = { DirectBootRegistrationReconciler.createForTesting(de, boundary).reconcile() }
            runBlocking { rig.scheduler.alignDirectBootLane() }
            return queue().associateBy { it.alarmId }
        } finally {
            DirectBootAlarmReceiver.resetSeamsForTesting()
        }
    }

    @Test
    fun ceSide_releasesOnlyOrdinaryLocalTimes() {
        val rig = P6eRig(context, ownerActive = true, projects = true)
        val plain = rig.create(rig.definition(5))
        val fixed = rig.create(rig.definition(6).copy(timezonePolicy = Alarm.TIMEZONE_POLICY_FIXED, fixedTimezoneId = "Asia/Tokyo"))
        val changed = rig.create(rig.definition(7))
        runBlocking {
            val t = rig.alarm(changed).nextTriggerTime
            rig.db.scheduleExceptionDao().insert(ScheduleException(alarmId = changed, baseTriggerTime = t, exceptionType = ScheduleException.TYPE_TIME_OVERRIDE, generation = rig.alarm(changed).generation, overrideTriggerTime = t))
        }
        val items = projected(rig)
        assertEquals(setOf(plain, fixed, changed), items.keys)
        assertTrue(items.getValue(plain).localTrigger.isNotBlank())
        assertEquals("Asia/Tokyo", items.getValue(plain).projectedZone)
        assertEquals("", items.getValue(fixed).localTrigger)
        assertEquals("", items.getValue(changed).localTrigger)
        rig.db.close()
    }

    /** Planned for 07:00 in Tokyo, rang at 07:00 in Singapore (one hour later) before the unlock. */
    private fun rangElsewhere(repeating: Boolean): Pair<P6eRig, Long> {
        val rig = P6eRig(context, ownerActive = true, projects = true)
        rig.scheduler.v2RegistrationCapableProvider = { true }
        val local = ZonedDateTime.now(ZoneId.of("Asia/Singapore")).minusMinutes(5).withSecond(0).withNano(0).toLocalDateTime()
        val planned = local.atZone(ZoneId.of("Asia/Tokyo")).toInstant().toEpochMilli()
        val rang = local.atZone(ZoneId.of("Asia/Singapore")).toInstant().toEpochMilli()
        val base = rig.definition().copy(hour = local.hour, minute = local.minute)
        val id = rig.create(if (repeating) base else base.copy(repeatDays = emptySet(), scheduleKind = Alarm.SCHEDULE_KIND_ONE_TIME))
        rig.db.openHelper.writableDatabase.run {
            execSQL("UPDATE alarms SET nextTriggerTime = $planned WHERE id = $id")
            execSQL("UPDATE schedule_authority SET desiredTriggerMillis = $planned, desiredOperation = 'SET', reconcileState = 'SETTLED', actionKey = 'act-sched-$id-$planned' WHERE alarmId = $id")
        }
        rig.db.directBootOccurrenceReceiptDao().insert(
            DirectBootOccurrenceReceipt(
                occurrenceKey = "NORMAL_$id", sourceRecordId = "r$id", recordType = "DELIVERED", alarmId = id, triggerTime = rang,
                generation = rig.alarm(id).generation, instanceToken = rig.row(id)!!.instanceToken, restoreEpoch = 9L, sourcePayloadHash = "h",
                consumerOutcome = "CONSUMED_DELIVERED", completedAt = rang + 1_000L
            )
        )
        return rig to id
    }

    @Test
    fun oneTimeAlarm_rangInAnotherZone_isOverAfterTheUnlock() {
        val (rig, id) = rangElsewhere(repeating = false)
        zone("Asia/Singapore")
        rig.boot(Intent.ACTION_TIMEZONE_CHANGED, force = true)
        assertFalse("It must not come back tomorrow", rig.alarm(id).isEnabled)
        rig.db.close()
    }

    @Test
    fun repeatingAlarm_rangInAnotherZone_doesNotRingTheSameDateAgain() {
        val (rig, id) = rangElsewhere(repeating = true)
        val rangDate = ZonedDateTime.now(ZoneId.of("Asia/Singapore")).minusMinutes(5).toLocalDate()
        // Travelled on: the same local time is ahead again.
        zone("Asia/Dhaka")
        rig.boot(Intent.ACTION_TIMEZONE_CHANGED, force = true)
        val next = java.time.Instant.ofEpochMilli(rig.alarm(id).nextTriggerTime).atZone(ZoneId.of("Asia/Dhaka")).toLocalDate()
        assertEquals(rangDate.plusDays(1), next)
        rig.db.close()
    }
}
