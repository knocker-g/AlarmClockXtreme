package com.sysadmindoc.alarmclock.domain

import android.app.AlarmManager
import android.app.Application
import android.content.Context
import android.os.UserManager
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.WorkerParameters
import androidx.work.testing.WorkManagerTestInitHelper
import androidx.work.workDataOf
import com.squareup.moshi.Moshi
import com.sysadmindoc.alarmclock.data.backup.RestoreJournalCoordinator
import com.sysadmindoc.alarmclock.data.local.AlarmDatabase
import com.sysadmindoc.alarmclock.data.local.entity.ScheduleAuthority
import com.sysadmindoc.alarmclock.data.local.entity.ScheduleAuthorityMeta
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.data.preferences.AppSettings
import com.sysadmindoc.alarmclock.data.preferences.PreferencesManager
import com.sysadmindoc.alarmclock.data.repository.AlarmIncidentRepository
import com.sysadmindoc.alarmclock.data.repository.AlarmRepository
import com.sysadmindoc.alarmclock.data.repository.HolidayRepository
import com.sysadmindoc.alarmclock.directboot.DirectBootAlarmCache
import com.sysadmindoc.alarmclock.worker.AlarmHealthWorker
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.unmockkAll
import java.time.DayOfWeek
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Provider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Registering alarm B refills the single Direct Boot slot. Alarm A is earlier, so B looks at A's slot lock.
 * These tests place another operation of A exactly between that look and the acquisition.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class DirectBootSlotRegistrationRaceTest {
    private lateinit var context: Context
    private lateinit var db: AlarmDatabase
    private lateinit var repository: AlarmRepository
    private lateinit var preferences: PreferencesManager
    private lateinit var owner: ScheduleAuthorityOwner
    private lateinit var scheduler: AlarmScheduler
    private lateinit var alarmA: Alarm
    private lateinit var alarmB: Alarm
    private val onSlotLookup = arrayOf<() -> Unit>({})

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        shadowOf(context.getSystemService(UserManager::class.java)).setUserUnlocked(true)
        org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(true)
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        db = Room.inMemoryDatabaseBuilder(context, AlarmDatabase::class.java).allowMainThreadQueries().build()
        repository = AlarmRepository(db, db.alarmDao(), db.alarmGroupDao())
        preferences = mockk(relaxed = true)
        coEvery { preferences.getCurrentSettings() } returns AppSettings()
        every { preferences.getCachedSettings() } returns AppSettings()
        val holidays = mockk<HolidayRepository>(relaxed = true)
        coEvery { holidays.isHoliday(any()) } returns false
        owner = ScheduleAuthorityOwner(
            authorityDao = db.scheduleAuthorityDao(),
            mainSlotApplier = MainSlotApplier { true },
            exactPermissionChecker = { true },
            context = context
        )
        // Default route authority: the production LEGACY_ONLY route.
        scheduler = AlarmScheduler(
            context = context,
            repository = repository,
            calculator = NextAlarmCalculator(),
            preferencesManager = preferences,
            holidayRepository = holidays,
            alarmIncidentRepository = AlarmIncidentRepository(db.alarmIncidentEventDao(), context),
            weatherRepository = mockk(relaxed = true),
            scheduleAuthorityOwnerProvider = Provider { onSlotLookup[0](); owner }
        )
        alarmA = daily(401L, hoursAhead = 2)
        alarmB = daily(402L, hoursAhead = 3)
    }

    @After
    fun tearDown() {
        db.close()
        unmockkAll()
    }

    private fun daily(id: Long, hoursAhead: Int): Alarm {
        val trigger = System.currentTimeMillis() / 60_000L * 60_000L + hoursAhead * 3_600_000L
        val at = Instant.ofEpochMilli(trigger).atZone(ZoneId.systemDefault())
        return Alarm(
            id = id, hour = at.hour, minute = at.minute, isEnabled = true, generation = 1, revision = 1,
            nextTriggerTime = trigger, repeatDays = DayOfWeek.entries.toSet(), scheduleKind = Alarm.SCHEDULE_KIND_REPEATING
        )
    }

    private fun osTriggers(): List<Long> =
        shadowOf(context.getSystemService(AlarmManager::class.java)).scheduledAlarms.map { it.triggerAtMs }.sorted()

    /** A is registered with the OS and the Direct Boot slot was consumed. */
    private suspend fun seedConsumedSlot() {
        db.clearAllTables()
        db.scheduleAuthorityDao().insertMeta(ScheduleAuthorityMeta(id = 1, restoreEpoch = 9L, bootstrapState = "INITIALIZED"))
        listOf(alarmA, alarmB).forEach {
            db.alarmDao().insert(it)
            db.scheduleAuthorityDao().insertAuthority(
                ScheduleAuthority(it.id, "tok-${it.id}", 1L, 1L, "LIVE", "SET", 0L, "SETTLED", 9L, null)
            )
        }
        scheduler.cancelSuspending(alarmB.id)
        assertTrue(scheduler.scheduleAt(alarmA, alarmA.nextTriggerTime, requestWidgetUpdate = false) is ScheduleOutcome.Armed)
        DirectBootAlarmCache.clear(context)
        assertNull("Precondition: slot consumed", DirectBootAlarmCache.read(context))
    }

    private suspend fun registerB() = scheduler.scheduleAt(alarmB, alarmB.nextTriggerTime, requestWidgetUpdate = false)

    private fun CoroutineScope.holdMainSlotOfA(entered: CompletableDeferred<Unit>, release: CompletableDeferred<Unit>): Job =
        launch(Dispatchers.Default) {
            owner.withMainV2SlotLock(alarmA.id) {
                entered.complete(Unit)
                release.await()
            }
        }

    private data class Interleaving(val lookup: Int, val held: Boolean, val osSetBeforeRelease: Boolean, val returnedBeforeRelease: Boolean)

    /** Starts an operation of A at the [lookup]-th slot lookup of B's registration; null when B makes fewer lookups. */
    private suspend fun CoroutineScope.interleave(lookup: Int): Interleaving? {
        seedConsumedSlot()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val lookups = AtomicInteger()
        var holder: Job? = null
        onSlotLookup[0] = {
            if (lookups.incrementAndGet() == lookup) {
                holder = holdMainSlotOfA(entered, release)
                runBlocking { withTimeoutOrNull(2_000L) { entered.await() } }
            }
        }
        val registration = async(Dispatchers.Default) { registerB() }
        val returned = withTimeoutOrNull(8_000L) { registration.join() } != null
        val osSet = alarmB.nextTriggerTime in osTriggers()
        val held = entered.isCompleted
        onSlotLookup[0] = {}
        release.complete(Unit)
        withTimeout(10_000L) {
            assertTrue(registration.await() is ScheduleOutcome.Armed)
            holder?.join()
        }
        return if (holder == null) null else Interleaving(lookup, held, osSet, returned)
    }

    @Test
    fun registration_neverWaitsForAnOperationThatTakesTheSlotAfterTheBusyCheck() = runBlocking {
        val seen = generateSequence(1) { it + 1 }.map { runBlocking { interleave(it) } }.takeWhile { it != null }.map { it!! }.toList()
        println("DE_SLOT_RACE $seen")

        assertTrue("B must look at its own slot and at A's: $seen", seen.size >= 2)
        assertTrue("A's operation must really hold the slot in every interleaving: $seen", seen.all { it.held })
        assertTrue("B's OS registration must not depend on A: $seen", seen.all { it.osSetBeforeRelease })
        assertEquals("B's caller must not wait for A", emptyList<Interleaving>(), seen.filterNot { it.returnedBeforeRelease })
    }

    @Test
    fun skippedSlot_convergesToTheEarliestAlarmAtBootAndHealth_withoutDuplicates() = runBlocking {
        for (converge in listOf<suspend () -> Unit>({ scheduler.rescheduleAllInBatches() }, { health() })) {
            seedConsumedSlot()
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val holder = holdMainSlotOfA(entered, release)
            entered.await()
            withTimeout(8_000L) { assertTrue(registerB() is ScheduleOutcome.Armed) }
            assertEquals("A is busy, so B keeps the slot for now", alarmB.id, DirectBootAlarmCache.read(context)?.alarmId)

            // Boot and Health keep their waiting contract: they may not finish around a busy earlier alarm.
            val pass = async(Dispatchers.Default) { converge() }
            assertNull("Must wait for A", withTimeoutOrNull(1_000L) { pass.join() })
            release.complete(Unit)
            withTimeout(10_000L) { pass.await(); holder.join() }

            assertEquals(alarmA.id, DirectBootAlarmCache.read(context)?.alarmId)
            assertEquals(alarmA.nextTriggerTime, DirectBootAlarmCache.read(context)?.triggerTime)
            assertEquals(listOf(alarmA.nextTriggerTime, alarmB.nextTriggerTime), osTriggers())
        }
    }

    /**
     * The fire watchdog holds only the inner occurrence lock and never registers a following slot owner, so skipping A here
     * would leave the slot on the later alarm until the next Health run. B waits for that short check instead.
     */
    @Test
    fun registration_waitsForTheFireWatchdogOfTheEarlierAlarm_soTheSlotIsNotLeftOnTheLaterOne() = runBlocking {
        seedConsumedSlot()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val watchdog = launch(Dispatchers.Default) {
            AlarmScheduler.withLegacyV1OccurrenceLock(alarmA.id) {
                entered.complete(Unit)
                release.await()
            }
        }
        entered.await()
        val registration = async(Dispatchers.Default) { registerB() }
        val returned = withTimeoutOrNull(1_500L) { registration.join() } != null
        println("DE_SLOT_WATCHDOG osSet=${alarmB.nextTriggerTime in osTriggers()} returnedBeforeRelease=$returned")
        assertTrue("B's OS registration precedes the wait", alarmB.nextTriggerTime in osTriggers())
        release.complete(Unit)
        withTimeout(10_000L) {
            assertTrue(registration.await() is ScheduleOutcome.Armed)
            watchdog.join()
        }
        assertEquals(alarmA.id, DirectBootAlarmCache.read(context)?.alarmId)
    }

    /** Rollback restore, the following day's registration and two Health runs act on the same slot and OS entries. */
    @Test
    fun restoreThenNextDayThenHealth_keepsOneReservationPerAlarm() = runBlocking {
        seedConsumedSlot()
        assertTrue(registerB() is ScheduleOutcome.Armed)
        val journal = RestoreJournalCoordinator(context, db, preferences, scheduler, Moshi.Builder().build())
        journal.prepareTransaction(AppSettings(), listOf(alarmA, alarmB), emptyList())
        journal.checkAndRecover()
        assertEquals("Restore must advance the epoch", 10L, db.scheduleAuthorityDao().getMetaById(1)!!.restoreEpoch)
        assertEquals(listOf(alarmA.nextTriggerTime, alarmB.nextTriggerTime), osTriggers())
        assertEquals(alarmA.id, DirectBootAlarmCache.read(context)?.alarmId)

        // A rings: its next occurrence is registered and the slot goes to B, now the earliest.
        val firedAt = System.currentTimeMillis() / 60_000L * 60_000L
        val at = Instant.ofEpochMilli(firedAt).atZone(ZoneId.systemDefault())
        db.alarmDao().update(db.alarmDao().getById(alarmA.id)!!.copy(hour = at.hour, minute = at.minute, nextTriggerTime = firedAt))
        assertTrue(scheduler.handleAlarmFired(alarmA.id, firedAt) is ScheduleOutcome.Armed)
        val nextA = db.alarmDao().getById(alarmA.id)!!.nextTriggerTime
        assertEquals(at.plusDays(1).toInstant().toEpochMilli(), nextA)
        repeat(2) {
            assertEquals(listOf(alarmB.nextTriggerTime, nextA), osTriggers())
            assertEquals(alarmB.id, DirectBootAlarmCache.read(context)?.alarmId)
            health()
        }
        assertEquals(listOf(alarmB.nextTriggerTime, nextA), osTriggers())
        assertEquals(alarmB.id, DirectBootAlarmCache.read(context)?.alarmId)
    }

    private suspend fun health() {
        val params = mockk<WorkerParameters>(relaxed = true)
        every { params.runAttemptCount } returns 0
        every { params.inputData } returns workDataOf()
        val result = AlarmHealthWorker(
            context, params, repository, scheduler, ScheduleAuthorityReconciler(db.scheduleAuthorityDao(), owner, ProductionSchedulingRouteAuthority(), repository)
        ).doWork()
        assertNotNull(result)
        assertEquals(ListenableWorker.Result.success(), result)
    }
}
