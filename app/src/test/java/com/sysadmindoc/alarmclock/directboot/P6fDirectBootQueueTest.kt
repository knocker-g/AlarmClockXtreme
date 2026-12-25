package com.sysadmindoc.alarmclock.directboot

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.Looper
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.directboot.outputauthority.OutputAuthorizationResult
import com.sysadmindoc.alarmclock.directboot.outputauthority.SharedOutputAuthorityGate
import com.sysadmindoc.alarmclock.domain.P6eRig
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config

/**
 * P6-F, residual risk R5: several alarms before the first unlock, with V2 enabled for the test only.
 * The queue, the reconciler, the receiver and the service are the real ones. The device is simulated: its clock, its
 * boots, and AlarmManager, which forgets everything at a boot. All times lie in the past of the real clock, because
 * the receiver and the service read that one.
 * The real application is left out: its first start saves a default alarm in the background, which has the ID 1 and
 * therefore rightly takes the queue entry of alarm 1 away.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class P6fDirectBootQueueTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val de = context.createDeviceProtectedStorageContext()
    private val six = System.currentTimeMillis() - 3_600_000L
    private var now = six - 600_000L
    private var bootAt = now - 3_600_000L
    private var bootCount = 7
    private val os = linkedMapOf<String, DirectBootV2NormalIntentIdentity>()
    /** Reservations that the OS delivers after the time of the alarm. */
    private val later = mutableMapOf<String, Long>()
    private fun osTime(identity: DirectBootV2NormalIntentIdentity) = later[identity.toUriString()] ?: identity.triggerTime
    private val rang = mutableListOf<Long>()
    private lateinit var service: ServiceController<DirectBootAlarmService>
    private lateinit var gate: SharedOutputAuthorityGate

    private val boundary = object : DirectBootExactAlarmManagerBoundary {
        override fun canScheduleExactAlarms() = true
        override fun registerExactAlarm(identity: DirectBootV2NormalIntentIdentity): ExactRegistrationResult {
            os[identity.toUriString()] = identity
            later.remove(identity.toUriString())
            return ExactRegistrationResult.Accepted(identity)
        }
        override fun registerExactAlarmAt(identity: DirectBootV2NormalIntentIdentity, atEpochMs: Long): ExactRegistrationResult =
            registerExactAlarm(identity).also { later[identity.toUriString()] = atEpochMs }
        override fun cancelExactAlarm(identity: DirectBootV2NormalIntentIdentity): ExactCancellationResult {
            os.remove(identity.toUriString())
            return ExactCancellationResult.Accepted(identity)
        }
    }

    private inner class Phone(val startFails: Boolean = false, val processEnds: Boolean = false) : ContextWrapper(context) {
        override fun getApplicationContext(): Context = this
        override fun startForegroundService(intent: Intent): ComponentName {
            if (startFails) throw IllegalStateException("not allowed")
            if (!processEnds) {
                service.get().onStartCommand(intent, 0, 1)
                shadowOf(Looper.getMainLooper()).idle()
                val id = DirectBootServiceTestFixture.currentAlarmId(service.get())
                if (id == intent.getLongExtra(DirectBootAlarmReceiver.EXTRA_ALARM_ID, -1L)) rang += id
            }
            return ComponentName(packageName, DirectBootAlarmService::class.java.name)
        }
    }

    @Before
    fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        DirectBootServiceTestFixture.clearAllDirectBootPrefs(de)
        de.getSharedPreferences(DirectBootDeliveryLedger.PREFS_NAME, 0).edit().clear().commit()
        DirectBootServiceTestFixture.configureAudioAndVibrationEnvironment(context)
        gate = SharedOutputAuthorityGate.getInstance(context).apply { isEnabled = true; arbiter.clearForTesting() }
        DirectBootAlarmReceiver.outputAuthorityGateSeam = gate
        DirectBootAlarmReceiver.v2DeliveryCapableProvider = { true }
        DirectBootAlarmReceiver.reconcilerSeam = { reconciler() }
        startService()
        Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, bootCount)
    }

    @After
    fun tearDown() {
        service.destroy()
        DirectBootAlarmReceiver.resetSeamsForTesting()
        gate.isEnabled = false
        gate.arbiter.clearForTesting()
        DirectBootServiceTestFixture.clearAllDirectBootPrefs(de)
        de.getSharedPreferences(DirectBootDeliveryLedger.PREFS_NAME, 0).edit().clear().commit()
    }

    private fun startService() {
        service = Robolectric.buildService(DirectBootAlarmService::class.java).create()
        service.get().outputAuthorityGate = gate
        service.get().v2DeliveryCapableProvider = { true }
    }

    private fun reconciler() = DirectBootRegistrationReconciler.createForTesting(
        context = de, osBoundary = boundary, clock = { now },
        bootProvenanceProvider = { BootProvenance(bootCount, now - bootAt, bootAt) }
    )

    private fun reconcile() = reconciler().reconcile(RegistrationRequest(requestId = "test", reason = "test"))

    private fun item(id: Long, at: Long, generation: Int = 1, kind: String = DirectBootQueueItem.KIND_NORMAL) = DirectBootQueueItem(
        kind = kind, alarmId = id, triggerTime = at, generation = generation, instanceToken = "token-$id", restoreEpoch = 9L
    )

    private fun queue(vararg items: DirectBootQueueItem) = assertTrue(DirectBootAlarmCache.writeQueue(de, items.toList(), now = 1L))

    private fun queued() = DirectBootAlarmCache.readQueue(de).map { it.alarmId }

    private fun reserved() = os.values.map { it.alarmId }.toSet()

    private fun missed() = (DirectBootMissedStore.readUnacknowledgedRecords(de) as? MissedStoreStorageState.ValidWithRecords)
        ?.records.orEmpty().map { it.alarmId }

    private fun endProcess() {
        service.destroy()
        gate.arbiter.clearForTesting()
        startService()
    }

    /** The device is off until [at]; the first thing that runs is the reconciler of LOCKED_BOOT_COMPLETED. */
    private fun reboot(at: Long, reconcile: Boolean = true) {
        endProcess()
        os.clear()
        bootAt = at - 30_000L
        now = at
        bootCount++
        Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, bootCount)
        if (reconcile) reconcile()
    }

    /** AlarmManager delivers whatever is due, in order, until [until]. */
    private fun sleepUntil(until: Long, phone: Phone = Phone()) {
        while (true) {
            val next = os.values.filter { osTime(it) <= until }.minWithOrNull(compareBy({ osTime(it) }, { it.alarmId })) ?: break
            os.remove(next.toUriString())
            now = maxOf(now, osTime(next)) + 20L
            deliver(next, phone)
        }
        now = maxOf(now, until)
    }

    private fun deliver(identity: DirectBootV2NormalIntentIdentity, phone: Phone = Phone()) =
        DirectBootAlarmReceiver().onReceive(phone, identity.createIntent(context))

    private fun stop() {
        val s = service.get()
        s.onStartCommand(Intent(context, DirectBootAlarmService::class.java).apply {
            action = DirectBootAlarmService.ACTION_STOP
            putExtra(DirectBootAlarmReceiver.EXTRA_ALARM_ID, DirectBootServiceTestFixture.currentAlarmId(s))
            putExtra(DirectBootAlarmReceiver.EXTRA_TRIGGER_TIME, DirectBootServiceTestFixture.currentTriggerTime(s))
            putExtra(DirectBootV2NormalIntentIdentity.EXTRA_GENERATION, DirectBootServiceTestFixture.currentGeneration(s))
            putExtra(DirectBootV2NormalIntentIdentity.EXTRA_INSTANCE_TOKEN, DirectBootServiceTestFixture.currentInstanceToken(s))
            putExtra(DirectBootV2NormalIntentIdentity.EXTRA_RESTORE_EPOCH, DirectBootServiceTestFixture.currentRestoreEpoch(s))
        }, 0, 9)
        endProcess()
    }

    private val a get() = item(1L, six)
    private val b get() = item(2L, six + 600_000L)
    private val c get() = item(3L, six + 1_800_000L)

    @Test
    fun threeAlarms_noUnlock_eachRingsOnce() {
        queue(a, b, c)
        reboot(six - 60_000L)
        sleepUntil(six + 7_200_000L)
        assertEquals(listOf(1L, 2L, 3L), rang)
        assertEquals(emptyList<Long>(), queued())
        assertEquals(emptyList<Long>(), missed())
    }

    @Test
    fun firstStopped_rebootsAgainAndAgain_laterAlarmsStay_firstDoesNotReturn() {
        queue(a, b, c)
        reboot(six - 60_000L)
        sleepUntil(six + 60_000L)
        stop()
        reboot(six + 120_000L)
        reboot(six + 180_000L)
        assertEquals(setOf(2L), reserved())
        sleepUntil(six + 7_200_000L)
        assertEquals(listOf(1L, 2L, 3L), rang)
    }

    private fun sameMinute_processEndsAfterTheFirstIsStored(vararg items: DirectBootQueueItem) {
        queue(*items)
        reboot(six - 60_000L)
        DirectBootAlarmReceiver.reconcilerSeam = { reconciler().also { if (queued().firstOrNull() == 2L) throw IllegalStateException("process ends") } }
        sleepUntil(six + 1_000L, Phone(processEnds = true))
        DirectBootAlarmReceiver.reconcilerSeam = { reconciler() }
        endProcess()
    }

    @Test
    fun twoOfOneMinute_processEndsAfterTheFirstIsStored_theSecondRingsWithoutARestart() {
        sameMinute_processEndsAfterTheFirstIsStored(a, item(2L, six))
        assertEquals(emptyList<Long>(), rang)
        sleepUntil(six + 60_000L)
        assertEquals(listOf(2L), rang)
        assertEquals(emptyList<Long>(), queued())
    }

    @Test
    fun threeOfOneMinute_andALaterOne_processEndsAfterTheFirstIsStored() {
        sameMinute_processEndsAfterTheFirstIsStored(a, item(2L, six), item(3L, six), item(4L, six + 600_000L))
        sleepUntil(six + 7_200_000L)
        assertEquals(listOf(2L, 3L, 4L), rang)
    }

    @Test
    fun threeOfOneMinute_eachRingsOnce_atOnce() {
        queue(a, item(2L, six), item(3L, six))
        reboot(six - 60_000L)
        sleepUntil(six + 5_000L)
        assertEquals("The later reservations are replaced, not waited for", listOf(1L, 2L, 3L), rang)
        sleepUntil(six + 7_200_000L)
        assertEquals(listOf(1L, 2L, 3L), rang)
    }

    @Test
    fun twoOfOneMinute_restartBeforeTheSecond_itRingsLateOrIsMissed_neverBoth() {
        sameMinute_processEndsAfterTheFirstIsStored(a, item(2L, six))
        reboot(six + 45_000L)
        sleepUntil(six + 7_200_000L)
        assertEquals(emptyList<Long>(), rang)
        assertEquals("Due before this boot: KNO-75 records it as missed", listOf(2L), missed())
    }

    @Test
    fun offWhileTheFirstWasDue_itIsMissed_andTheOthersRing() {
        queue(a, b, c)
        reboot(six + 60_000L)
        assertEquals(listOf(1L), missed())
        sleepUntil(six + 7_200_000L)
        assertEquals(listOf(2L, 3L), rang)
    }

    @Test
    fun offWhileAllWereDue_allAreMissed_noneRings() {
        queue(a, b, c)
        reboot(six + 7_000_000L)
        assertEquals(setOf(1L, 2L, 3L), missed().toSet())
        sleepUntil(six + 7_200_000L)
        assertEquals(emptyList<Long>(), rang)
    }

    @Test
    fun processEndsRightAfterTheDeliveryIsStored_theNextIsAlreadyReserved() {
        queue(a, b, c)
        reboot(six - 60_000L)
        var reservedAtStore = emptySet<Long>()
        DirectBootAlarmReceiver.reconcilerSeam = { reconciler().also { if (queued().firstOrNull() == 2L) { reservedAtStore = reserved(); throw IllegalStateException("process ends") } } }
        sleepUntil(six + 1_000L, Phone(processEnds = true))
        assertEquals("Reserved before anything runs after the commit", setOf(2L), reservedAtStore)
        DirectBootAlarmReceiver.reconcilerSeam = { reconciler() }
        endProcess()
        sleepUntil(six + 7_200_000L)
        assertEquals(listOf(2L, 3L), rang)
    }

    @Test
    fun serviceCannotStart_theOthersStillRing() {
        queue(a, b, c)
        reboot(six - 60_000L)
        sleepUntil(six + 1_000L, Phone(startFails = true))
        sleepUntil(six + 7_200_000L)
        assertEquals(listOf(2L, 3L), rang)
        assertEquals(listOf(1L), missed())
    }

    @Test
    fun sameMinute_eachGetsItsOwnDelivery() {
        // The handover is measured against the real clock, so this minute has to be the present one.
        val at = System.currentTimeMillis() - 1_000L
        now = at - 600_000L
        queue(item(1L, at), item(2L, at), item(3L, at))
        reboot(at - 60_000L)
        sleepUntil(at + 60_000L)
        assertEquals(listOf(1L, 2L, 3L), rang)
        assertEquals(emptyList<Long>(), missed())
    }

    @Test
    fun delayedWithinThisBoot_shortDelayRings_longDelayIsMissed() {
        queue(a, b)
        reboot(six - 60_000L)
        os.clear() // The reservation got lost; the next run is late.
        now = six + 200_000L
        reconcile()
        sleepUntil(now)
        assertEquals(listOf(1L), rang)
        os.clear()
        now = six + 600_000L + 301_000L
        reconcile()
        sleepUntil(now)
        assertEquals(listOf(1L), rang)
        assertEquals(listOf(2L), missed())
    }

    @Test
    fun oldIntentOfADeliveredAlarm_neitherRingsNorTouchesTheNext() {
        queue(a, b, c)
        val old = DirectBootV2NormalIntentIdentity.fromQueueItem(a)
        reboot(six - 60_000L)
        sleepUntil(six + 1_000L)
        deliver(old)
        deliver(DirectBootV2NormalIntentIdentity.fromQueueItem(a.copy(generation = 2)))
        deliver(DirectBootV2NormalIntentIdentity.fromQueueItem(b.copy(restoreEpoch = 8L)))
        assertEquals(listOf(2L, 3L), queued())
        assertEquals(setOf(2L), reserved())
        sleepUntil(six + 7_200_000L)
        assertEquals(listOf(1L, 2L, 3L), rang)
    }

    @Test
    fun moreThanTheQueueHolds_theFirstFiveRing() {
        queue(*(1L..7L).map { item(it, six + it * 60_000L) }.toTypedArray())
        reboot(six)
        sleepUntil(six + 7_200_000L)
        assertEquals(listOf(1L, 2L, 3L, 4L, 5L), rang)
    }

    @Test
    fun unreadableQueue_isLeftAlone() {
        queue(a, b)
        val prefs = de.getSharedPreferences(DirectBootDeliveryLedger.PREFS_NAME, 0)
        prefs.edit().putString(DirectBootAlarmCache.KEY_QUEUE_PAYLOAD, "{broken").commit()
        reboot(six + 60_000L)
        assertEquals("{broken", prefs.getString(DirectBootAlarmCache.KEY_QUEUE_PAYLOAD, null))
        assertEquals(emptySet<Long>(), reserved())
        assertEquals(emptyList<Long>(), missed())
    }

    @Test
    fun clockSetBack_nothingIsDecided() {
        queue(a, b)
        reboot(six - 60_000L)
        now = six + 400_000L
        bootAt += 5_000L
        os.clear()
        val marker = (DirectBootRegistrationMarker.read(de) as MarkerReadResult.Success).marker
        now = marker.updatedAtEpochMs - 1_000L
        reconcile()
        assertEquals(listOf(1L, 2L), queued())
        assertEquals(emptyList<Long>(), missed())
    }

    @Test
    fun quickAlarmInFront_blocksAsBefore() {
        queue(item(9L, six, kind = DirectBootQueueItem.KIND_QUICK), b)
        reboot(six - 60_000L)
        assertEquals(emptySet<Long>(), reserved())
        assertEquals(listOf(9L, 2L), queued())
    }

    // After the unlock

    private fun claim(id: Long, at: Long, locked: Boolean = false) =
        gate.reserveForServiceStart(context, OutputOccurrenceKey(id, at, 0), LegacyClaimSource.ALARM_RECEIVER, directBootModeOnly = locked)

    @Test
    fun ordinaryDeliveryAfterTheUnlock_isNotRefusedForAQueueEntry_andV2StaysSilentThen() {
        queue(a, b)
        reboot(six - 60_000L, reconcile = false)
        assertTrue(claim(1L, six) is OutputAuthorizationResult.Authorized)
        os[DirectBootV2NormalIntentIdentity.fromQueueItem(a).toUriString()] = DirectBootV2NormalIntentIdentity.fromQueueItem(a)
        sleepUntil(six + 1_000L)
        assertEquals(emptyList<Long>(), rang)
    }

    @Test
    fun v2RangFirst_theOrdinaryDeliveryIsRefused() {
        queue(a, b)
        reboot(six - 60_000L)
        sleepUntil(six + 1_000L)
        assertEquals(listOf(1L), rang)
        assertTrue(claim(1L, six) !is OutputAuthorizationResult.Authorized)
    }

    @Test
    fun lockedV1_isRefusedOnlyWhenV2HoldsTheReservation() {
        queue(a, b)
        reboot(six - 60_000L)
        assertTrue(claim(1L, six, locked = true) !is OutputAuthorizationResult.Authorized)
        assertTrue(claim(2L, b.triggerTime, locked = true) is OutputAuthorizationResult.Authorized)
    }

    @Test
    fun changedSwitchedOffAndDeletedAlarms_leaveQueueAndReservation() = runBlocking {
        val rig = P6eRig(context)
        try {
            rig.scheduler.v2RegistrationCapableProvider = { true }
            rig.scheduler.testDirectBootReconcilerHook = { reconcile() }
            val ids = (1..3).map { rig.create(rig.definition(hours = it.toLong())) }
            val soon = System.currentTimeMillis() + 60_000L
            fun entry(alarm: Alarm, at: Long) = DirectBootQueueItem(
                kind = DirectBootQueueItem.KIND_NORMAL, alarmId = alarm.id, triggerTime = at,
                generation = alarm.generation, instanceToken = "token-${alarm.id}", restoreEpoch = 9L
            )
            now = System.currentTimeMillis()
            bootAt = now - 600_000L
            queue(entry(rig.alarm(ids[0]), soon), entry(rig.alarm(ids[1]), soon + 1L), entry(rig.alarm(ids[2]), soon + 2L))
            reconcile()
            assertEquals(setOf(ids[0]), reserved())
            rig.scheduler.schedule(rig.alarm(ids[0])) // Its time is another one than in the queue.
            assertEquals(listOf(ids[1], ids[2]), queued())
            assertEquals(setOf(ids[1]), reserved())
            rig.scheduler.cancelSuspending(ids[1])
            assertEquals(listOf(ids[2]), queued())
            assertEquals(setOf(ids[2]), reserved())
        } finally {
            rig.db.close()
        }
    }
}
