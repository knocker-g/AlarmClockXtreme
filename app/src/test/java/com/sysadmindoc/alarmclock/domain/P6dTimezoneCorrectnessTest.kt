package com.sysadmindoc.alarmclock.domain

import android.app.AlarmManager
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.UserManager
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker.Result
import androidx.work.WorkerParameters
import androidx.work.testing.WorkManagerTestInitHelper
import androidx.work.workDataOf
import com.sysadmindoc.alarmclock.data.local.AlarmDatabase
import com.sysadmindoc.alarmclock.data.local.LocalIncarnationMarkerStore
import com.sysadmindoc.alarmclock.data.local.entity.AlarmEvent
import com.sysadmindoc.alarmclock.data.local.entity.AlarmIncidentEvent
import com.sysadmindoc.alarmclock.data.local.entity.ScheduleAuthority
import com.sysadmindoc.alarmclock.data.local.entity.ScheduleAuthorityMeta
import com.sysadmindoc.alarmclock.data.local.entity.ScheduleException
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.data.model.AlarmOccurrenceId
import com.sysadmindoc.alarmclock.data.preferences.AppSettings
import com.sysadmindoc.alarmclock.data.preferences.PreferencesManager
import com.sysadmindoc.alarmclock.data.remote.WeatherResponse
import com.sysadmindoc.alarmclock.data.repository.AlarmIncidentRepository
import com.sysadmindoc.alarmclock.data.repository.AlarmRepository
import com.sysadmindoc.alarmclock.data.repository.CapturedHolidayAuthorityWindow
import com.sysadmindoc.alarmclock.data.repository.HolidayRepository
import com.sysadmindoc.alarmclock.data.repository.ManualHolidayOverride
import com.sysadmindoc.alarmclock.data.repository.WeatherRepository
import com.sysadmindoc.alarmclock.directboot.DirectBootAlarmCache
import com.sysadmindoc.alarmclock.domain.evaluator.ScheduleAuthorityFingerprint
import com.sysadmindoc.alarmclock.service.AlarmRuntimeState
import com.sysadmindoc.alarmclock.worker.AlarmHealthWorker
import com.sysadmindoc.alarmclock.worker.BootRescheduleWorker
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.unmockkAll
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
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
import java.io.File
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.temporal.TemporalAdjusters
import java.util.TimeZone
import javax.inject.Provider

/** ACX Phase 4 P6-D: a LOCAL alarm keeps its wall-clock time across a zone change, on both scheduling routes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class P6dTimezoneCorrectnessTest {
    private lateinit var context: Context
    private lateinit var originalZone: TimeZone
    private val rigs = mutableListOf<Rig>()

    @Before
    fun setUp() {
        originalZone = TimeZone.getDefault()
        context = ApplicationProvider.getApplicationContext()
        shadowOf(context.getSystemService(UserManager::class.java)).setUserUnlocked(true)
        org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(true)
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
    }

    @After
    fun tearDown() {
        TimeZone.setDefault(originalZone)
        AlarmScheduler.zoneCommit = { it.commit() }
        rigs.forEach { it.db.close() }
        unmockkAll()
    }

    private fun zone(id: String): ZoneId = ZoneId.of(id).also { TimeZone.setDefault(TimeZone.getTimeZone(id)) }

    /** Next wall-clock time in [zone], computed without the product's calculator. */
    private fun expected(zone: ZoneId, time: LocalTime, days: Set<DayOfWeek> = ALL_DAYS, not: Set<LocalDate> = emptySet()): Long {
        val now = ZonedDateTime.now(zone)
        return generateSequence(now.toLocalDate()) { it.plusDays(1) }
            .filter { it.dayOfWeek in days && it !in not }
            .map { it.atTime(time).atZone(zone) }.first { it.isAfter(now) }.toInstant().toEpochMilli()
    }

    private inner class Rig(
        val ownerActive: Boolean,
        val time: LocalTime,
        zone: ZoneId,
        days: Set<DayOfWeek> = ALL_DAYS,
        edit: Alarm.() -> Alarm = { this }
    ) {
        val db = Room.inMemoryDatabaseBuilder(context, AlarmDatabase::class.java).allowMainThreadQueries().build()
        val repository = AlarmRepository(db, db.alarmDao(), db.alarmGroupDao())
        val prefs = mockk<PreferencesManager>(relaxed = true)
        val holidays = mockk<HolidayRepository>(relaxed = true)
        var holidayDates = emptySet<LocalDate>()
        var onHolidayWindow: suspend () -> Unit = {}
        var settings = AppSettings()
        val route = mockk<ProductionSchedulingRouteAuthority>(relaxed = true).also {
            every { it.isOwnerRouteActive() } returns ownerActive
            every { it.currentRoute } returns if (ownerActive) ProductionSchedulingRoute.OWNER_EXCLUSIVE else ProductionSchedulingRoute.LEGACY_ONLY
        }
        lateinit var scheduler: AlarmScheduler
        val weather = mockk<WeatherRepository>(relaxed = true)
        var osAccepts = true
        val owner: ScheduleAuthorityOwner = ScheduleAuthorityOwner(
            authorityDao = db.scheduleAuthorityDao(),
            mainSlotApplier = object : MainSlotApplier {
                override suspend fun applySlotOperation(authority: ScheduleAuthority) =
                    osAccepts && RealMainSlotApplier(scheduler).applySlotOperation(authority)
            },
            exactPermissionChecker = { true },
            context = context
        )
        val reconciler = ScheduleAuthorityReconciler(db.scheduleAuthorityDao(), owner, route, repository)

        init {
            rigs += this
            context.getSharedPreferences("app_prefs", 0).edit().clear().commit()
            DirectBootAlarmCache.clear(context)
            context.getSharedPreferences("alarm_runtime_state", 0).edit().clear().commit()
            loseOsReservations()
            coEvery { prefs.getCurrentSettings() } answers { settings }
            every { prefs.getCachedSettings() } answers { settings }
            coEvery { holidays.isHoliday(any()) } answers { firstArg<LocalDate>() in holidayDates }
            coEvery { holidays.captureAuthorityWindow(any(), any()) } coAnswers {
                onHolidayWindow()
                CapturedHolidayAuthorityWindow(
                    firstArg(), secondArg(), null, null, holidayDates.associateWith { ManualHolidayOverride.FORCE_HOLIDAY }, System.currentTimeMillis()
                )
            }
            val alarm = Alarm(
                id = ID, hour = time.hour, minute = time.minute, isEnabled = true, generation = 2, revision = 1, repeatDays = days,
                scheduleKind = Alarm.SCHEDULE_KIND_REPEATING, nextTriggerTime = expected(zone, time, days.ifEmpty { ALL_DAYS }),
                createdAt = 1_000L
            ).edit()
            runBlocking {
                db.scheduleAuthorityDao().insertMeta(ScheduleAuthorityMeta(id = 1, restoreEpoch = 9L, bootstrapState = "INITIALIZED"))
                db.alarmDao().insert(alarm)
                db.scheduleAuthorityDao().insertAuthority(
                    ScheduleAuthority(
                        ID, "auth_${ID}_gen_2_x", ScheduleAuthorityBootstrapAdapter.computeDefinitionRevision(alarm), 4L, "LIVE", "SET",
                        alarm.nextTriggerTime, "SETTLED", 9L, "act-sched-$ID-${alarm.nextTriggerTime}"
                    )
                )
            }
            scheduler = AlarmScheduler(
                context = context, repository = repository, calculator = NextAlarmCalculator(), preferencesManager = prefs,
                holidayRepository = holidays, alarmIncidentRepository = AlarmIncidentRepository(db.alarmIncidentEventDao(), context),
                weatherRepository = weather, scheduleAuthorityOwnerProvider = Provider { owner }, routeAuthority = route
            )
            assertEquals("Precondition: armed in the first zone", Result.success(), boot())
            assertArmed("precondition", alarm.nextTriggerTime)
        }

        fun params(vararg input: Pair<String, Any?>) = mockk<WorkerParameters>(relaxed = true).also {
            every { it.runAttemptCount } returns 0
            every { it.inputData } returns workDataOf(*input)
        }

        fun boot(action: String = Intent.ACTION_BOOT_COMPLETED, force: Boolean = false): Result = runBlocking {
            BootRescheduleWorker(
                context = context, workerParams = params("source_action" to action, "force_recalculate" to force), alarmScheduler = scheduler,
                holidayReconcileCoordinator = null, alarmRepository = repository, preferencesManager = prefs, upcomingCoordinator = null,
                quickAlarmScheduler = null, alarmSessionRuntimeBridge = null, sessionRuntimeBridgeAuthority = null,
                scheduleAuthorityReconciler = reconciler, routeAuthority = route
            ).doWork()
        }

        fun zoneChanged() = boot(Intent.ACTION_TIMEZONE_CHANGED, force = true)

        fun health(): Result = runBlocking { AlarmHealthWorker(context, params(), repository, scheduler, reconciler, route).doWork() }

        fun snowOn(days: List<LocalDate>) {
            val forecast = mockk<WeatherResponse>(relaxed = true)
            every { forecast.daily?.time } returns days.map { it.toString() }
            every { forecast.daily?.weatherCode } returns days.map { 75 }
            coEvery { weather.getCachedWeather(any(), any()) } returns forecast
        }

        fun loseOsReservations() {
            val manager = context.getSystemService(AlarmManager::class.java)
            shadowOf(manager).scheduledAlarms.toList().forEach { manager.cancel(it.operation!!) }
            assertEquals("Precondition: OS reservations lost", emptyList<Long>(), os())
        }
        fun os(): List<Long> = shadowOf(context.getSystemService(AlarmManager::class.java)).scheduledAlarms.map { it.triggerAtMs }
        fun alarm() = runBlocking { db.alarmDao().getById(ID)!! }
        fun authority() = runBlocking { db.scheduleAuthorityDao().getAuthorityByAlarmId(ID)!! }
        fun set(change: Alarm.() -> Alarm) = runBlocking { db.alarmDao().update(alarm().change()) }

        fun assertArmed(what: String, at: Long) {
            val name = "$what owner=$ownerActive"
            assertEquals("$name: alarm row", at(at), at(alarm().nextTriggerTime))
            assertEquals("$name: exactly one OS reservation, at the right time", listOf(at(at)), os().map(::at))
            assertEquals("$name: Direct Boot V1 slot", at(at), at(DirectBootAlarmCache.read(context)?.triggerTime ?: 0L))
            if (ownerActive) {
                val row = authority()
                assertEquals("$name: ledger", listOf("SET", at(at), "SETTLED"), listOf(row.desiredOperation, at(row.desiredTriggerMillis ?: 0L), row.reconcileState))
                assertNotNull("$name: watchdog identity", OwnerWorkIdentity.settledWatchdog(row, ID, at, 9L))
            }
        }

        private fun at(millis: Long) = Instant.ofEpochMilli(millis).toString()
    }

    /** A wall time [hours] ahead in [zone]: 2 makes the old instant earlier than the new one going west, 20 later. */
    private fun ahead(zone: ZoneId, hours: Long): LocalTime = ZonedDateTime.now(zone).plusHours(hours).toLocalTime().withSecond(0).withNano(0)

    /** Runs both routes even if the first fails, so that one report shows the state of each. */
    private fun onBothRoutes(block: (Boolean) -> Unit) {
        val failures = listOf(false, true).mapNotNull { owner -> runCatching { block(owner) }.exceptionOrNull()?.let { "[owner=$owner] ${it.message}" to it } }
        if (failures.isNotEmpty()) throw AssertionError(failures.joinToString(" || ") { it.first }, failures.first().second)
    }

    @Test
    fun zoneChange_movesTheAlarmToTheSameWallTime_inEveryDirection() = onBothRoutes { owner ->
        for ((from, to) in listOf(TOKYO to LONDON, LONDON to TOKYO, TOKYO to NEW_YORK, NEW_YORK to TOKYO)) for (hours in listOf(2L, 20L)) {
            val old = zone(from)
            val rig = Rig(owner, ahead(old, hours), old)
            val new = zone(to)
            assertEquals(Result.success(), rig.zoneChanged())
            val target = expected(new, rig.time)
            rig.assertArmed("$from->$to +${hours}h", target)
            val settled = rig.authority()
            repeat(2) { rig.boot(); rig.health(); rig.zoneChanged() }
            rig.assertArmed("$from->$to +${hours}h repeated", target)
            assertEquals("A repeated evaluation starts no new operation", settled, rig.authority())
        }
    }

    /** BOOT, TIME_SET, package replacement and a periodic health run can each replace or overtake the TIMEZONE_CHANGED work. */
    @Test
    fun zoneChange_isNotLostWhenAnotherRunTakesItsPlace() = onBothRoutes { owner ->
        val runs = listOf<Pair<String, Rig.() -> Unit>>(
            "BOOT" to { boot() },
            "TIME_SET" to { boot(Intent.ACTION_TIME_CHANGED, force = true) },
            "PACKAGE" to { boot(Intent.ACTION_MY_PACKAGE_REPLACED) },
            "HEALTH" to { health() },
            "REBOOT" to { loseOsReservations(); boot() }
        )
        for ((name, run) in runs) for (hours in listOf(2L, 20L)) {
            val tokyo = zone(TOKYO)
            val rig = Rig(owner, ahead(tokyo, hours), tokyo)
            val london = zone(LONDON)
            rig.run()
            rig.assertArmed("$name +${hours}h", expected(london, rig.time))
        }
    }

    /** Before the first run of this version no zone is on record; the broadcast itself must be enough. */
    @Test
    fun firstChangeWithoutARecordedZone_survivesTheReplacementOfItsWork() = onBothRoutes { owner ->
        for (hours in listOf(2L, 20L)) {
            val tokyo = zone(TOKYO)
            val rig = Rig(owner, ahead(tokyo, hours), tokyo)
            context.getSharedPreferences("app_prefs", 0).edit().clear().commit()
            val london = zone(LONDON)
            BootRescheduleWorker.enqueue(context, Intent.ACTION_TIMEZONE_CHANGED, forceRecalculate = true)
            rig.boot()
            rig.assertArmed("first change +${hours}h", expected(london, rig.time))
        }
    }

    @Test
    fun consecutiveChanges_useTheNewestZone_andGoingBackRestoresTheOriginal() = onBothRoutes { owner ->
        val tokyo = zone(TOKYO)
        val rig = Rig(owner, ahead(tokyo, 2), tokyo)
        zone(LONDON)
        val newYork = zone(NEW_YORK)
        rig.zoneChanged()
        rig.assertArmed("newest", expected(newYork, rig.time))
        zone(TOKYO)
        rig.health()
        rig.assertArmed("back", expected(tokyo, rig.time))
    }

    @Test
    fun weekdayAndDateLineAreEvaluatedInTheNewZone() = onBothRoutes { owner ->
        for (hours in listOf(2L, 20L)) {
            val tokyo = zone(TOKYO)
            val time = ahead(tokyo, hours)
            val day = Instant.ofEpochMilli(expected(tokyo, time)).atZone(tokyo).dayOfWeek
            val rig = Rig(owner, time, tokyo, setOf(day))
            val newYork = zone(NEW_YORK)
            rig.zoneChanged()
            rig.assertArmed("only $day", expected(newYork, time, setOf(day)))
        }
    }

    @Test
    fun datedAlarms_followDstGapAndOverlapOfTheNewZone() = onBothRoutes { owner ->
        val year = LocalDate.now().year + 1
        fun sunday(month: Int, which: Int) = LocalDate.of(year, month, 1).with(TemporalAdjusters.dayOfWeekInMonth(which, DayOfWeek.SUNDAY))
        val cases = listOf(
            // Skipped wall time: the first valid instant. Repeated wall time: the first of the two.
            Triple(LONDON, sunday(3, -1).atTime(1, 30), sunday(3, -1).atTime(1, 0)),
            Triple(LONDON, sunday(10, -1).atTime(1, 30), sunday(10, -1).atTime(0, 30)),
            Triple(NEW_YORK, sunday(3, 2).atTime(2, 30), sunday(3, 2).atTime(7, 0)),
            Triple(NEW_YORK, sunday(11, 1).atTime(1, 30), sunday(11, 1).atTime(5, 30))
        )
        for ((to, wall, utc) in cases) {
            val tokyo = zone(TOKYO)
            val rig = Rig(owner, wall.toLocalTime(), tokyo, emptySet()) {
                copy(scheduleKind = Alarm.SCHEDULE_KIND_ONE_TIME, specificDate = wall.toLocalDate().toString(), nextTriggerTime = wall.atZone(tokyo).toInstant().toEpochMilli())
            }
            zone(to)
            rig.zoneChanged()
            rig.assertArmed("$to $wall", utc.toInstant(java.time.ZoneOffset.UTC).toEpochMilli())
        }
    }

    @Test
    fun holidayIsCheckedOnTheNewLocalDate() = onBothRoutes { owner ->
        val tokyo = zone(TOKYO)
        val rig = Rig(owner, ahead(tokyo, 2), tokyo) { copy(skipOnHolidays = true, holidayPolicy = Alarm.HOLIDAY_POLICY_EXCLUDE) }
        val london = zone(LONDON)
        val holiday = Instant.ofEpochMilli(expected(london, rig.time)).atZone(london).toLocalDate()
        rig.holidayDates = setOf(holiday)
        rig.zoneChanged()
        rig.assertArmed("holiday $holiday", expected(london, rig.time, not = setOf(holiday)))
    }

    /** "Skip next" and "only next time" name a local date; that date must keep its exception after the change. */
    @Test
    fun nextOnlyExceptions_stayOnTheirLocalDate() = onBothRoutes { owner ->
        for (skip in listOf(true, false)) {
            val tokyo = zone(TOKYO)
            // Noon two days ahead stays a future occurrence in both zones.
            val rig = Rig(owner, LocalTime.NOON, tokyo)
            val date = LocalDate.now(tokyo).plusDays(2)
            fun noon(zone: ZoneId, plusMinutes: Long = 0) = date.atTime(LocalTime.NOON).plusMinutes(plusMinutes).atZone(zone).toInstant().toEpochMilli()
            runBlocking {
                rig.db.scheduleExceptionDao().insert(
                    ScheduleException(
                        alarmId = ID, baseTriggerTime = noon(tokyo), generation = 2,
                        exceptionType = if (skip) ScheduleException.TYPE_SKIP else ScheduleException.TYPE_TIME_OVERRIDE,
                        overrideTriggerTime = if (skip) 0L else noon(tokyo, 45)
                    )
                )
            }
            rig.set { copy(repeatDays = setOf(date.dayOfWeek)) }
            for (to in listOf(LONDON, NEW_YORK, TOKYO)) {
                val new = zone(to)
                assertEquals(Result.success(), rig.zoneChanged())
                rig.health()
                rig.assertArmed("$to skip=$skip", if (skip) date.plusWeeks(1).atTime(LocalTime.NOON).atZone(new).toInstant().toEpochMilli() else noon(new, 45))
            }
        }
    }

    @Test
    fun snoozedAlarm_keepsItsInstant_andAStaleSnoozeCountDoesNotHoldAnOrdinaryTime() = onBothRoutes { owner ->
        for (evidence in listOf("SESSION", "HISTORY")) {
            val tokyo = zone(TOKYO)
            val rig = Rig(owner, ahead(tokyo, 20), tokyo)
            runBlocking { assertTrue(rig.scheduler.scheduleSnooze(rig.alarm(), 10).isArmed) }
            val snoozedUntil = rig.alarm().nextTriggerTime
            if (evidence == "SESSION") rig.settings = AppSettings(activeAlarmId = ID, activeAlarmState = "SNOOZED", activeAlarmScheduledAt = snoozedUntil - 600_000L, activeAlarmRefireAt = snoozedUntil)
            else rig.rang(snoozedUntil - 600_000L, AlarmEvent.ACTION_SNOOZED)
            zone(LONDON)
            rig.zoneChanged()
            rig.health()
            rig.assertArmed("snoozed by $evidence", snoozedUntil)
        }
        val tokyo = zone(TOKYO)
        val rig = Rig(owner, ahead(tokyo, 2), tokyo)
        AlarmRuntimeState.setSnoozeCount(context, ID, 1)
        val london = zone(LONDON)
        rig.zoneChanged()
        rig.assertArmed("ordinary time", expected(london, rig.time))
    }

    /** Other recalculation reasons keep the rule that a live early fire is not pushed back. */
    @Test
    fun timeSetWithoutAZoneChange_keepsAnEarlierFire() = onBothRoutes { owner ->
        val tokyo = zone(TOKYO)
        val rig = Rig(owner, ahead(tokyo, 20), tokyo)
        val early = rig.alarm().nextTriggerTime - 15 * 60_000L
        rig.set { copy(nextTriggerTime = early) }
        rig.boot(Intent.ACTION_TIME_CHANGED, force = true)
        rig.assertArmed("early fire", early)
    }

    @Test
    fun fixedZoneAlarm_andQuickAlarm_keepTheirInstant() = onBothRoutes { owner ->
        val tokyo = zone(TOKYO)
        val rig = Rig(owner, ahead(tokyo, 2), tokyo) { copy(timezonePolicy = Alarm.TIMEZONE_POLICY_FIXED, fixedTimezoneId = TOKYO) }
        val quick = Alarm(id = 5L, hour = 1, minute = 1, isEnabled = true, kind = Alarm.KIND_QUICK, nextTriggerTime = 4_000_000_000_000L, quickTriggerEpochMs = 4_000_000_000_000L)
        runBlocking { rig.db.alarmDao().insert(quick) }
        val before = rig.alarm().nextTriggerTime
        val quickBefore = runBlocking { rig.db.alarmDao().getById(5L) }
        zone(LONDON)
        rig.zoneChanged()
        rig.assertArmed("fixed zone", before)
        assertEquals(quickBefore, runBlocking { rig.db.alarmDao().getById(5L) })
    }

    @Test
    fun pausedAlarm_staysSilentAcrossTheChange_andResumesInTheNewZone() = onBothRoutes { owner ->
        val tokyo = zone(TOKYO)
        val rig = Rig(owner, ahead(tokyo, 2), tokyo)
        rig.settings = AppSettings(pauseUntilMillis = System.currentTimeMillis() + 3_600_000L)
        val london = zone(LONDON)
        rig.zoneChanged()
        assertEquals("owner=$owner: paused", emptyList<Long>(), rig.os())
        rig.settings = AppSettings()
        rig.health()
        rig.assertArmed("resumed", expected(london, rig.time))
    }

    /** D4: the old time must be neither re-armed after a reboot nor reported as success when its re-evaluation failed. */
    @Test
    fun failedRecalculation_neitherRearmsNorReportsTheOldTime_andIsRetried() = onBothRoutes { owner ->
        for (viaHealth in listOf(false, true)) {
            val tokyo = zone(TOKYO)
            val rig = Rig(owner, ahead(tokyo, 2), tokyo) { copy(skipOnHolidays = true, holidayPolicy = Alarm.HOLIDAY_POLICY_EXCLUDE) }
            val london = zone(LONDON)
            rig.loseOsReservations()
            rig.onHolidayWindow = { error("calendar unavailable") }
            val result = if (viaHealth) rig.health() else rig.zoneChanged()
            // The Legacy health run reports nothing by contract; it must still not arm the old time.
            if (owner || !viaHealth) assertEquals("health=$viaHealth", Result.retry(), result)
            assertEquals("owner=$owner health=$viaHealth", emptyList<Long>(), rig.os())
            rig.onHolidayWindow = {}
            assertEquals(Result.success(), rig.boot())
            rig.assertArmed("recovered", expected(london, rig.time))
        }
    }

    /** Some alarms may already have moved when a run fails; returning to the first zone must still move them back. */
    @Test
    fun partlyFailedChange_isStillPendingAfterReturningToTheFirstZone() = onBothRoutes { owner ->
        val tokyo = zone(TOKYO)
        val rig = Rig(owner, ahead(tokyo, 20), tokyo)
        val broken = Alarm(
            id = 8L, hour = 12, minute = 0, isEnabled = true, generation = 1, revision = 1, repeatDays = ALL_DAYS, scheduleKind = Alarm.SCHEDULE_KIND_REPEATING,
            skipOnHolidays = true, holidayPolicy = Alarm.HOLIDAY_POLICY_EXCLUDE, nextTriggerTime = expected(tokyo, LocalTime.NOON)
        )
        runBlocking {
            rig.db.alarmDao().insert(broken)
            rig.db.scheduleAuthorityDao().insertAuthority(
                ScheduleAuthority(8L, "auth_8_x", ScheduleAuthorityBootstrapAdapter.computeDefinitionRevision(broken), 1L, "LIVE", "SET", broken.nextTriggerTime, "SETTLED", 9L, "act-sched-8-${broken.nextTriggerTime}")
            )
        }
        rig.onHolidayWindow = { error("calendar unavailable") }
        val london = zone(LONDON)
        assertEquals(Result.retry(), rig.zoneChanged())
        assertEquals(expected(london, rig.time), rig.alarm().nextTriggerTime)
        zone(TOKYO)
        rig.onHolidayWindow = {}
        rig.boot()
        assertEquals("owner=$owner", expected(tokyo, rig.time), rig.alarm().nextTriggerTime)
        assertEquals(setOf(expected(tokyo, rig.time), expected(tokyo, LocalTime.NOON)), rig.os().toSet())
        assertEquals(2, rig.os().size)
    }

    /** D4: an edit that lands during the failed evaluation is a newer revision; its success stays a success. */
    @Test
    fun editDuringAFailedRecalculation_isArmedAndReportedAsSuccess() {
        val tokyo = zone(TOKYO)
        val rig = Rig(true, ahead(tokyo, 2), tokyo) { copy(skipOnHolidays = true, holidayPolicy = Alarm.HOLIDAY_POLICY_EXCLUDE) }
        val london = zone(LONDON)
        val edited = rig.time.plusMinutes(7)
        rig.onHolidayWindow = {
            rig.onHolidayWindow = {}
            rig.repository.update(rig.alarm().copy(hour = edited.hour, minute = edited.minute, nextTriggerTime = expected(london, edited)))
            error("calendar unavailable")
        }
        assertEquals(Result.success(), rig.zoneChanged())
        // The editor refreshes the Direct Boot slot through schedule(); this bare row update does not.
        assertEquals(listOf(expected(london, edited)), rig.os())
        assertEquals(expected(london, edited), rig.alarm().nextTriggerTime)
        assertEquals(listOf(expected(london, edited), "SETTLED"), listOf(rig.authority().desiredTriggerMillis, rig.authority().reconcileState))
    }

    @Test
    fun ownerOsRejection_isReported_andTheOldTimeIsNotArmed() {
        val tokyo = zone(TOKYO)
        val rig = Rig(true, ahead(tokyo, 2), tokyo)
        val old = rig.alarm().nextTriggerTime
        val london = zone(LONDON)
        rig.loseOsReservations()
        rig.osAccepts = false
        assertFalse(Result.success() == rig.zoneChanged())
        assertFalse("old time re-armed", old in rig.os())
        rig.osAccepts = true
        assertEquals(Result.success(), rig.boot())
        rig.assertArmed("recovered", expected(london, rig.time))
    }

    @Test
    fun deletedOrDisabledAlarm_isNotRevivedByAZoneChange() = onBothRoutes { owner ->
        for (delete in listOf(true, false)) {
            val tokyo = zone(TOKYO)
            val rig = Rig(owner, ahead(tokyo, 2), tokyo)
            rig.loseOsReservations()
            runBlocking { if (delete) rig.db.alarmDao().delete(rig.alarm()) else rig.db.alarmDao().update(rig.alarm().copy(isEnabled = false)) }
            zone(LONDON)
            rig.zoneChanged()
            rig.health()
            assertEquals("owner=$owner delete=$delete", emptyList<Long>(), rig.os())
        }
    }

    @Test
    fun bootAndHealthRunningTogether_leaveOneReservationAtTheNewTime() = onBothRoutes { owner ->
        val tokyo = zone(TOKYO)
        val rig = Rig(owner, ahead(tokyo, 2), tokyo)
        val london = zone(LONDON)
        runBlocking(kotlinx.coroutines.Dispatchers.Default) { listOf(async { rig.zoneChanged() }, async { rig.health() }).awaitAll() }
        rig.boot()
        rig.assertArmed("concurrent", expected(london, rig.time))
    }

    /** D2: nothing durable proves a first run, so an alarm without a ledger row stays unscheduled and is reported. */
    @Test
    fun missingMarker_isNeverCreated_andTheAlarmIsReported() {
        val marker = File(context.noBackupFilesDir, LocalIncarnationMarkerStore.MARKER_FILE_NAME)
        for (content in listOf(null, "", "not json", "{\"incarnationId\":\"\"}")) {
            val tokyo = zone(TOKYO)
            val rig = Rig(true, ahead(tokyo, 2), tokyo)
            rig.loseOsReservations()
            rig.db.openHelper.writableDatabase.execSQL("DELETE FROM schedule_authority")
            marker.delete()
            content?.let(marker::writeText)
            val before = rig.alarm()
            runBlocking(kotlinx.coroutines.Dispatchers.Default) { listOf(async { rig.boot() }, async { rig.health() }).awaitAll() }
                .forEach { assertEquals("marker=$content", Result.retry(), it) }
            assertEquals("marker=$content", content, marker.takeIf { it.exists() }?.readText())
            assertEquals(emptyList<Long>(), rig.os())
            assertEquals("The definition and the enabled intent are kept", before, rig.alarm())
            assertNull(runBlocking { rig.db.scheduleAuthorityDao().getAuthorityByAlarmId(ID) })
        }
    }

    // ---- P6-D1R ----

    /** What the service leaves behind when [at] rang and was stopped or snoozed. */
    private fun Rig.rang(at: Long, action: String? = AlarmEvent.ACTION_DISMISSED) = runBlocking {
        AlarmIncidentRepository(db.alarmIncidentEventDao(), context).record(
            alarmId = ID, fireId = "f$at", scheduledAt = at, type = AlarmIncidentEvent.TYPE_AUDIO,
            status = AlarmIncidentEvent.STATUS_SUCCEEDED, reasonCode = "MEDIA3_PLAYER_STARTED", source = "test"
        )
        if (action != null) db.alarmEventDao().insert(AlarmEvent(alarmId = ID, scheduledTime = at, firedAt = at, action = action, actionAt = System.currentTimeMillis()))
    }

    private fun Rig.fired(at: Long) = runBlocking { scheduler.handleAlarmFired(ID, at) }

    private fun LocalDate.at(time: LocalTime, zone: ZoneId) = atTime(time).atZone(zone).toInstant().toEpochMilli()

    /** D1R-A: going west brings the same local date and time back; the occurrence that rang must not ring again. */
    @Test
    fun d1rA_aConsumedOccurrence_isNotScheduledAgainAfterGoingWest() = onBothRoutes { owner ->
        for (via in listOf("ZONE", "BOOT", "HEALTH", "REBOOT")) {
            val tokyo = zone(TOKYO)
            val rig = Rig(owner, ahead(tokyo, -1), tokyo)
            val rangAt = rig.alarm().nextTriggerTime - DAY
            val rangOn = Instant.ofEpochMilli(rangAt).atZone(tokyo).toLocalDate()
            rig.set { copy(nextTriggerTime = rangAt) }
            rig.rang(rangAt)
            assertTrue(rig.fired(rangAt).isArmed)
            for (id in listOf(LONDON, NEW_YORK, LONDON)) {
                val west = zone(id)
                when (via) { "ZONE" -> rig.zoneChanged(); "BOOT" -> rig.boot(); "HEALTH" -> rig.health(); else -> { rig.loseOsReservations(); rig.boot() } }
                rig.assertArmed("$via $id: the next day, not $rangOn again", rangOn.plusDays(1).at(rig.time, west))
            }
            zone(TOKYO)
            rig.zoneChanged()
            rig.assertArmed("$via back", rangOn.plusDays(1).at(rig.time, tokyo))
        }
    }

    /** The process died while the alarm rang: only the delivery evidence is left, and the alarm still points at it. */
    @Test
    fun d1rA_deliveryEvidenceAlone_isEnough_butAnUndeliveredOccurrenceStillRings() = onBothRoutes { owner ->
        for (delivered in listOf(true, false)) {
            val tokyo = zone(TOKYO)
            val rig = Rig(owner, ahead(tokyo, -1), tokyo)
            val passedAt = rig.alarm().nextTriggerTime - DAY
            val date = Instant.ofEpochMilli(passedAt).atZone(tokyo).toLocalDate()
            if (delivered) rig.rang(passedAt, action = null)
            rig.set { copy(nextTriggerTime = passedAt) }
            if (owner) runBlocking {
                rig.db.scheduleAuthorityDao().deleteAuthorityByAlarmId(ID)
                rig.db.scheduleAuthorityDao().insertAuthority(ScheduleAuthority(ID, "auth_${ID}_gen_2_x", ScheduleAuthorityBootstrapAdapter.computeDefinitionRevision(rig.alarm()), 4L, "LIVE", "SET", passedAt, "SETTLED", 9L, "act-sched-$ID-$passedAt"))
            }
            val london = zone(LONDON)
            rig.zoneChanged()
            rig.assertArmed("delivered=$delivered", (if (delivered) date.plusDays(1) else date).at(rig.time, london))
        }
    }

    /** The changed time rang; neither it nor the ordinary time of that date may come back. */
    @Test
    fun d1rA_afterATimeOverrideRang_theWholeDateIsConsumed() = onBothRoutes { owner ->
        for (minutes in listOf(-30L, 30L)) {
            val tokyo = zone(TOKYO)
            val rig = Rig(owner, ahead(tokyo, 3), tokyo)
            val base = rig.alarm().nextTriggerTime
            val date = Instant.ofEpochMilli(base).atZone(tokyo).toLocalDate()
            val changed = base + minutes * 60_000L
            if (Instant.ofEpochMilli(changed).atZone(tokyo).toLocalDate() != date) continue
            runBlocking {
                rig.db.scheduleExceptionDao().insert(ScheduleException(alarmId = ID, baseTriggerTime = base, generation = 2, exceptionType = ScheduleException.TYPE_TIME_OVERRIDE, overrideTriggerTime = changed))
                rig.scheduler.schedule(rig.alarm())
            }
            assertEquals(changed, rig.alarm().nextTriggerTime)
            rig.rang(changed)
            rig.fired(changed)
            for (id in listOf(LONDON, NEW_YORK)) {
                val west = zone(id)
                rig.zoneChanged()
                rig.assertArmed("override $minutes $id", date.plusDays(1).at(rig.time, west))
            }
        }
    }

    /** An edited definition is a new schedule, and a row that reuses the id is another alarm. */
    @Test
    fun d1rA_anotherGenerationOrAReusedId_isNotSuppressed() = onBothRoutes { owner ->
        for (kind in listOf("GENERATION", "REUSED_ID")) {
            val tokyo = zone(TOKYO)
            val rig = Rig(owner, ahead(tokyo, 3), tokyo)
            val at = rig.alarm().nextTriggerTime
            val date = Instant.ofEpochMilli(at).atZone(tokyo).toLocalDate()
            rig.rang(at)
            rig.fired(at)
            assertEquals("Precondition", date.plusDays(1).at(rig.time, tokyo), rig.alarm().nextTriggerTime)
            if (kind == "GENERATION") rig.set { copy(generation = generation + 1) }
            else runBlocking {
                rig.db.alarmEventDao().deleteAll()
                rig.db.alarmIncidentEventDao().deleteAll()
                rig.set { copy(createdAt = System.currentTimeMillis()) }
            }
            runBlocking { rig.scheduler.schedule(rig.alarm()) }
            rig.assertArmed(kind, at)
            val london = zone(LONDON)
            rig.zoneChanged()
            rig.assertArmed("$kind in London", date.at(rig.time, london))
        }
    }

    /** Going west a full day apart keeps the wall time but not the date, so the instant alone cannot tell the date. */
    @Test
    fun d1rA_theDateIsRememberedAcrossTheDateLine() = onBothRoutes { owner ->
        val line = zone("Pacific/Kiritimati")
        val rig = Rig(owner, ahead(line, -1), line)
        val at = rig.alarm().nextTriggerTime - DAY
        val date = Instant.ofEpochMilli(at).atZone(line).toLocalDate()
        rig.set { copy(nextTriggerTime = at) }
        AlarmRuntimeState.saveOccurrenceDates(context, rig.alarm(), AlarmRuntimeState.OccurrenceDates(at, date))
        rig.rang(at)
        val honolulu = zone("Pacific/Honolulu")
        rig.fired(at)
        rig.boot()
        // In Honolulu the instant that rang carries the previous date; the date that rang comes a day later.
        rig.assertArmed("Honolulu", date.plusDays(1).at(rig.time, honolulu))
    }

    /** The snooze belongs to the occurrence that rang; after it ends that occurrence stays consumed. */
    @Test
    fun d1rA_afterASnoozeEnds_theOrdinaryOccurrenceDoesNotReturn() = onBothRoutes { owner ->
        val tokyo = zone(TOKYO)
        val rig = Rig(owner, ahead(tokyo, -1), tokyo)
        val rangAt = rig.alarm().nextTriggerTime - DAY
        val date = Instant.ofEpochMilli(rangAt).atZone(tokyo).toLocalDate()
        rig.set { copy(nextTriggerTime = rangAt) }
        rig.rang(rangAt, AlarmEvent.ACTION_SNOOZED)
        runBlocking { assertTrue(rig.scheduler.scheduleSnooze(rig.alarm(), 10).isArmed) }
        val until = rig.alarm().nextTriggerTime
        rig.settings = AppSettings(activeAlarmId = ID, activeAlarmState = "SNOOZED", activeAlarmScheduledAt = rangAt, activeAlarmRefireAt = until)
        val london = zone(LONDON)
        rig.zoneChanged()
        rig.assertArmed("snoozed", until)
        rig.rang(until)
        rig.settings = AppSettings()
        rig.fired(until)
        rig.assertArmed("after the snooze", date.plusDays(1).at(rig.time, london))
        rig.zoneChanged()
        rig.health()
        rig.assertArmed("later", date.plusDays(1).at(rig.time, london))
    }

    /** D1R-A: a holiday rule sends the alarm through the other calculation path. */
    @Test
    fun d1rA_holidayPathAndVacationPath_respectTheConsumedDate() = onBothRoutes { owner ->
        for (path in listOf("HOLIDAY", "VACATION")) {
            val tokyo = zone(TOKYO)
            val rig = Rig(owner, ahead(tokyo, 3), tokyo) { if (path == "HOLIDAY") copy(skipOnHolidays = true, holidayPolicy = Alarm.HOLIDAY_POLICY_EXCLUDE) else this }
            val at = rig.alarm().nextTriggerTime
            val date = Instant.ofEpochMilli(at).atZone(tokyo).toLocalDate()
            rig.rang(at)
            rig.fired(at)
            val now = System.currentTimeMillis()
            if (path == "VACATION") rig.settings = AppSettings(vacationModeEnabled = true, vacationStartMillis = now - DAY, vacationEndMillis = at + 3_600_000L)
            val london = zone(LONDON)
            rig.zoneChanged()
            rig.assertArmed(path, date.plusDays(1).at(rig.time, london))
        }
    }

    /** D1R-B: an update repairs times that an older build left in another zone; no zone was ever recorded. */
    @Test
    fun d1rB_packageReplacement_repairsTimesOfAnUnknownZone() = onBothRoutes { owner ->
        for (hours in listOf(2L, 20L)) for (replacedByOther in listOf(false, true)) {
            val tokyo = zone(TOKYO)
            val rig = Rig(owner, ahead(tokyo, hours), tokyo)
            context.getSharedPreferences("app_prefs", 0).edit().clear().commit()
            context.getSharedPreferences("alarm_runtime_state", 0).edit().clear().commit()
            val london = zone(LONDON)
            BootRescheduleWorker.enqueue(context, Intent.ACTION_MY_PACKAGE_REPLACED, forceRecalculate = false)
            if (replacedByOther) rig.health() else assertEquals(Result.success(), rig.boot(Intent.ACTION_MY_PACKAGE_REPLACED))
            rig.assertArmed("update +${hours}h other=$replacedByOther", expected(london, rig.time))
            repeat(2) { rig.boot(Intent.ACTION_MY_PACKAGE_REPLACED); rig.health() }
            rig.assertArmed("again", expected(london, rig.time))
        }
    }

    /** The zone record may exist and match although an older time survived, for example after a downgrade. */
    @Test
    fun d1rB_packageReplacement_repairsAnEarlyTimeInTheSameZone_andKeepsASnooze() = onBothRoutes { owner ->
        for (snoozed in listOf(false, true)) {
            val tokyo = zone(TOKYO)
            val rig = Rig(owner, ahead(tokyo, 20), tokyo)
            val early = System.currentTimeMillis() / 60_000L * 60_000L + 40 * 60_000L
            runBlocking { assertTrue(rig.scheduler.reconcileRegistration(rig.alarm(), early).isArmed) }
            if (snoozed) rig.settings = AppSettings(activeAlarmId = ID, activeAlarmState = "SNOOZED", activeAlarmScheduledAt = early - 3_600_000L, activeAlarmRefireAt = early)
            BootRescheduleWorker.enqueue(context, Intent.ACTION_MY_PACKAGE_REPLACED, forceRecalculate = false)
            rig.boot(Intent.ACTION_MY_PACKAGE_REPLACED)
            rig.assertArmed("snoozed=$snoozed", if (snoozed) early else expected(tokyo, rig.time))
        }
    }

    /** An exception written by an older build in another zone keeps its local date when that zone can be inferred. */
    @Test
    fun d1rB_exceptionsOfAnUnknownZone_moveToTheSameLocalDate() = onBothRoutes { owner ->
        val tokyo = zone(TOKYO)
        val rig = Rig(owner, LocalTime.NOON, tokyo)
        val date = LocalDate.now(tokyo).plusDays(2)
        rig.set { copy(repeatDays = setOf(date.dayOfWeek)) }
        runBlocking { rig.db.scheduleExceptionDao().insert(ScheduleException(alarmId = ID, baseTriggerTime = date.at(LocalTime.NOON, tokyo), generation = 2, exceptionType = ScheduleException.TYPE_SKIP)) }
        context.getSharedPreferences("app_prefs", 0).edit().clear().commit()
        val london = zone(LONDON)
        BootRescheduleWorker.enqueue(context, Intent.ACTION_MY_PACKAGE_REPLACED, forceRecalculate = false)
        rig.boot(Intent.ACTION_MY_PACKAGE_REPLACED)
        rig.assertArmed("skip kept", date.plusWeeks(1).at(LocalTime.NOON, london))
    }

    /** D1R-C: a stored weather lead stays stored, but the alarm rings at its own time. */
    @Test
    fun d1rC_storedWeatherLead_neitherMovesNorBlocksTheAlarm() = onBothRoutes { owner ->
        val tokyo = zone(TOKYO)
        val rig = Rig(owner, ahead(tokyo, 20), tokyo) { copy(weatherEarlyMinutes = 30, hueEnabled = true) }
        val day = Instant.ofEpochMilli(rig.alarm().nextTriggerTime).atZone(tokyo).toLocalDate()
        rig.snowOn(listOf(day.minusDays(1), day, day.plusDays(1)))
        val definition = rig.alarm()
        runBlocking { rig.scheduler.schedule(rig.alarm()) }
        rig.assertArmed("schedule", expected(tokyo, rig.time))
        // The time an older build left behind.
        runBlocking { rig.scheduler.reconcileRegistration(rig.alarm(), definition.nextTriggerTime - 30 * 60_000L) }
        BootRescheduleWorker.enqueue(context, Intent.ACTION_MY_PACKAGE_REPLACED, forceRecalculate = false)
        rig.boot(Intent.ACTION_MY_PACKAGE_REPLACED)
        rig.assertArmed("update", expected(tokyo, rig.time))
        rig.fired(rig.alarm().nextTriggerTime)
        assertEquals(definition.copy(nextTriggerTime = 0L), rig.alarm().copy(nextTriggerTime = 0L))
        rig.assertArmed("after ringing", day.plusDays(1).at(rig.time, tokyo))
    }

    /** D-a: only the snooze that is really pending holds its instant. */
    @Test
    fun d1rDa_leftOverSnoozeState_doesNotHoldAnOrdinaryTime() = onBothRoutes { owner ->
        for (left in listOf("COUNT", "OTHER_REFIRE", "ENDED")) {
            val tokyo = zone(TOKYO)
            val rig = Rig(owner, ahead(tokyo, 20), tokyo)
            val early = System.currentTimeMillis() / 60_000L * 60_000L + 40 * 60_000L
            runBlocking { rig.scheduler.reconcileRegistration(rig.alarm(), early) }
            when (left) {
                "COUNT" -> AlarmRuntimeState.setSnoozeCount(context, ID, 1)
                "OTHER_REFIRE" -> rig.settings = AppSettings(activeAlarmId = ID, activeAlarmState = "SNOOZED", activeAlarmScheduledAt = early - 2 * DAY, activeAlarmRefireAt = early - 2 * DAY + 600_000L)
                else -> { rig.rang(early - 3_600_000L, AlarmEvent.ACTION_SNOOZED); rig.rang(early - 3_000_000L) }
            }
            val london = zone(LONDON)
            rig.zoneChanged()
            rig.assertArmed(left, expected(london, rig.time))
        }
    }

    /** D-a: another alarm rang meanwhile and took the single active-alarm record; the snooze itself is still in the history. */
    @Test
    fun d1rDa_aSnoozeWhoseActiveRecordWasTakenOver_keepsItsInstant() = onBothRoutes { owner ->
        val tokyo = zone(TOKYO)
        val rig = Rig(owner, ahead(tokyo, 20), tokyo)
        rig.rang(System.currentTimeMillis() - 60_000L, AlarmEvent.ACTION_SNOOZED)
        runBlocking { assertTrue(rig.scheduler.scheduleSnooze(rig.alarm(), 10).isArmed) }
        val until = rig.alarm().nextTriggerTime
        rig.settings = AppSettings(activeAlarmId = 999L, activeAlarmState = "FIRING")
        zone(LONDON)
        rig.zoneChanged()
        rig.assertArmed("snooze", until)
    }

    /** D-b: a change to the east can put the date in the past for a while; coming back must bring the exception back. */
    @Test
    fun d1rDb_anExceptionThatWasPastForAWhile_returnsWithTheZone() = onBothRoutes { owner ->
        for (skip in listOf(true, false)) {
            val ny = zone(NEW_YORK)
            val rig = Rig(owner, ahead(ny, 2), ny)
            val base = rig.alarm().nextTriggerTime
            val date = Instant.ofEpochMilli(base).atZone(ny).toLocalDate()
            runBlocking {
                rig.db.scheduleExceptionDao().insert(ScheduleException(alarmId = ID, baseTriggerTime = base, generation = 2, exceptionType = if (skip) ScheduleException.TYPE_SKIP else ScheduleException.TYPE_TIME_OVERRIDE, overrideTriggerTime = if (skip) 0L else base + 60_000L))
                rig.scheduler.schedule(rig.alarm())
            }
            zone(TOKYO); rig.zoneChanged()
            zone(NEW_YORK); rig.zoneChanged()
            rig.assertArmed("skip=$skip", if (skip) date.plusDays(1).at(rig.time, ny) else base + 60_000L)
            assertEquals(1, runBlocking { rig.db.scheduleExceptionDao().getAll() }.size)
        }
    }

    /** D-b: the user already chose something newer for the same date in the new zone. */
    @Test
    fun d1rDb_aNewerExceptionForTheSameDate_isNotOverwritten() = onBothRoutes { owner ->
        val tokyo = zone(TOKYO)
        val rig = Rig(owner, LocalTime.NOON, tokyo)
        val date = LocalDate.now(tokyo).plusDays(2)
        rig.set { copy(repeatDays = setOf(date.dayOfWeek)) }
        val london = ZoneId.of(LONDON)
        fun skip(base: Long, createdAt: Long) = ScheduleException(alarmId = ID, baseTriggerTime = base, generation = 2, exceptionType = ScheduleException.TYPE_SKIP, createdAt = createdAt)
        runBlocking {
            rig.db.scheduleExceptionDao().insert(skip(date.at(LocalTime.NOON, tokyo), 1_000L))
            rig.db.scheduleExceptionDao().insert(skip(date.at(LocalTime.NOON, london), 2_000L).copy(exceptionType = ScheduleException.TYPE_TIME_OVERRIDE, overrideTriggerTime = date.at(LocalTime.of(12, 40), london)))
        }
        zone(LONDON)
        assertEquals(Result.success(), rig.zoneChanged())
        rig.assertArmed("newer choice", date.at(LocalTime.of(12, 40), london))
        assertEquals(1, runBlocking { rig.db.scheduleExceptionDao().getAll() }.size)
    }

    /** The clock is set back, or the history is cleared afterwards: the date that rang stays consumed. */
    @Test
    fun d1rA_clockSetBack_andClearedHistory_keepTheDateConsumed() = onBothRoutes { owner ->
        val tokyo = zone(TOKYO)
        val rig = Rig(owner, ahead(tokyo, 3), tokyo)
        // Seen from now, the occurrence that already rang is again three hours ahead.
        val at = rig.alarm().nextTriggerTime
        val date = Instant.ofEpochMilli(at).atZone(tokyo).toLocalDate()
        rig.rang(at)
        rig.fired(at)
        runBlocking { rig.db.alarmEventDao().deleteAll(); rig.db.alarmIncidentEventDao().deleteAll() }
        rig.boot(Intent.ACTION_TIME_CHANGED, force = true)
        rig.assertArmed("clock set back", date.plusDays(1).at(rig.time, tokyo))
        val london = zone(LONDON)
        rig.zoneChanged()
        rig.assertArmed("and west", date.plusDays(1).at(rig.time, london))
        assertEquals(setOf(AlarmOccurrenceId(ID, date.at(rig.time, london), 2).key), AlarmScheduler.consumedOccurrenceKeys(context, listOf(rig.alarm()), london))
    }

    /** The alarm rang under a version that kept no dates; its history is enough to rebuild them on the update. */
    @Test
    fun d1rA_occurrenceThatRangBeforeTheUpdate_isRecognized() = onBothRoutes { owner ->
        for (lead in listOf(0L, 15L)) {
            val tokyo = zone(TOKYO)
            val rig = Rig(owner, ahead(tokyo, -1), tokyo) { copy(weatherEarlyMinutes = lead.toInt()) }
            val date = Instant.ofEpochMilli(rig.alarm().nextTriggerTime - DAY).atZone(tokyo).toLocalDate()
            rig.rang(date.at(rig.time, tokyo) - lead * 60_000L)
            context.getSharedPreferences("app_prefs", 0).edit().clear().commit()
            context.getSharedPreferences("alarm_runtime_state", 0).edit().clear().commit()
            BootRescheduleWorker.enqueue(context, Intent.ACTION_MY_PACKAGE_REPLACED, forceRecalculate = false)
            rig.boot(Intent.ACTION_MY_PACKAGE_REPLACED)
            val london = zone(LONDON)
            rig.zoneChanged()
            rig.assertArmed("lead=$lead", date.plusDays(1).at(rig.time, london))
        }
    }

    /** D-b: the process dies before or after the database transaction; the next run continues in yet another zone. */
    @Test
    fun d1rDb_interruptedExceptionMove_isNeitherLostNorAppliedTwice() = onBothRoutes { owner ->
        for (applied in listOf(false, true)) for (next in listOf(LONDON, TOKYO, NEW_YORK)) for (skip in listOf(true, false)) {
            val tokyo = zone(TOKYO)
            val rig = Rig(owner, LocalTime.NOON, tokyo)
            val date = LocalDate.now(tokyo).plusDays(2)
            rig.set { copy(repeatDays = setOf(date.dayOfWeek)) }
            runBlocking { rig.scheduler.schedule(rig.alarm()) }
            val london = ZoneId.of(LONDON)
            fun row(zone: ZoneId, id: Long) = ScheduleException(
                id = id, alarmId = ID, baseTriggerTime = date.at(LocalTime.NOON, zone), generation = 2, createdAt = 5L,
                exceptionType = if (skip) ScheduleException.TYPE_SKIP else ScheduleException.TYPE_TIME_OVERRIDE,
                overrideTriggerTime = if (skip) 0L else date.at(LocalTime.of(12, 45), zone)
            )
            val id = runBlocking { rig.db.scheduleExceptionDao().insert(row(if (applied) london else tokyo, 0L)) }
            context.getSharedPreferences("app_prefs", 0).edit()
                .putString("schedule_zone_exceptions", TOKYO)
                .putString("schedule_zone_exception_plan", "$LONDON|$id:${date.at(LocalTime.NOON, tokyo)}:${date.at(LocalTime.NOON, london)}").commit()
            val zone = zone(next)
            assertEquals(Result.success(), rig.zoneChanged())
            rig.boot()
            assertEquals("applied=$applied next=$next", listOf(row(zone, id)), runBlocking { rig.db.scheduleExceptionDao().getAll() })
            rig.assertArmed("applied=$applied next=$next skip=$skip", if (skip) date.plusWeeks(1).at(LocalTime.NOON, zone) else date.at(LocalTime.of(12, 45), zone))
        }
    }

    /** D-b, D-c: a write that does not reach the disk is reported, changes nothing by halves and is repeated. */
    @Test
    fun d1rDc_failedZoneRecords_areReportedAndRetried() = onBothRoutes { owner ->
        for (failing in listOf("schedule_zone_exception_plan", "schedule_zone_changes_done")) {
            val tokyo = zone(TOKYO)
            val rig = Rig(owner, LocalTime.NOON, tokyo)
            val date = LocalDate.now(tokyo).plusDays(2)
            rig.set { copy(repeatDays = setOf(date.dayOfWeek)) }
            val row = ScheduleException(alarmId = ID, baseTriggerTime = date.at(LocalTime.NOON, tokyo), generation = 2, exceptionType = ScheduleException.TYPE_SKIP)
            runBlocking { rig.db.scheduleExceptionDao().insert(row) }
            val london = zone(LONDON)
            val prefs = context.getSharedPreferences("app_prefs", 0)
            fun value() = prefs.all[failing]
            // Like a full disk: the values change in memory, but commit() answers false.
            AlarmScheduler.zoneCommit = { editor -> val before = value(); editor.commit(); value() == before }
            assertEquals("$failing is reported", Result.retry(), rig.zoneChanged())
            if (failing.endsWith("plan")) assertEquals("the transaction was undone", listOf(row.baseTriggerTime), runBlocking { rig.db.scheduleExceptionDao().getAll() }.map { it.baseTriggerTime })
            AlarmScheduler.zoneCommit = { it.commit() }
            assertEquals("the change is still pending", true, prefs.getInt("schedule_zone_changes_seen", 0) > prefs.getInt("schedule_zone_changes_done", 0))
            assertEquals(Result.success(), if (failing.endsWith("plan")) rig.boot() else rig.boot(Intent.ACTION_TIMEZONE_CHANGED, force = true))
            rig.assertArmed(failing, date.plusWeeks(1).at(LocalTime.NOON, london))
            assertEquals(prefs.getInt("schedule_zone_changes_seen", 0), prefs.getInt("schedule_zone_changes_done", 0))
        }
    }

    /** D-c: the broadcast could not write its record; the work request carries that on. */
    @Test
    fun d1rDc_unrecordedBroadcast_isRecordedByItsWork() {
        AlarmScheduler.zoneCommit = { false }
        assertFalse(AlarmScheduler.recordTimeZoneChange(context))
        AlarmScheduler.zoneCommit = { it.commit() }
        val rig = Rig(false, ahead(zone(TOKYO), 20), zone(TOKYO))
        val prefs = context.getSharedPreferences("app_prefs", 0)
        val before = prefs.getInt("schedule_zone_changes_done", 0)
        runBlocking {
            BootRescheduleWorker(
                context = context, workerParams = rig.params("source_action" to Intent.ACTION_TIMEZONE_CHANGED, "record_zone_change" to true), alarmScheduler = rig.scheduler,
                holidayReconcileCoordinator = null, alarmRepository = rig.repository, preferencesManager = rig.prefs, upcomingCoordinator = null,
                quickAlarmScheduler = null, alarmSessionRuntimeBridge = null, sessionRuntimeBridgeAuthority = null,
                scheduleAuthorityReconciler = rig.reconciler, routeAuthority = rig.route
            ).doWork()
        }
        assertEquals(before + 1, prefs.getInt("schedule_zone_changes_done", 0))
    }

    /** The first run without any record evaluates everything, but a skip has its own row and stays in force. */
    @Test
    fun d1rB_firstRunWithoutARecord_keepsASkip() = onBothRoutes { owner ->
        val tokyo = zone(TOKYO)
        val rig = Rig(owner, ahead(tokyo, 3), tokyo)
        val first = rig.alarm().nextTriggerTime
        val row = ScheduleException(alarmId = ID, baseTriggerTime = first, generation = 2, exceptionType = ScheduleException.TYPE_SKIP)
        runBlocking { rig.db.scheduleExceptionDao().insert(row) }
        runBlocking { rig.scheduler.schedule(rig.alarm()) }
        val next = rig.alarm().nextTriggerTime
        assertEquals(first + DAY, next)
        context.getSharedPreferences("app_prefs", 0).edit().clear().commit()
        rig.boot()
        rig.assertArmed("first run", next)
        BootRescheduleWorker.enqueue(context, Intent.ACTION_MY_PACKAGE_REPLACED, forceRecalculate = false)
        rig.boot(Intent.ACTION_MY_PACKAGE_REPLACED)
        rig.assertArmed("update", next)
    }

    /** D1R-B: two zones fit the stored instant, so the date is unknown: keep the row, ring, and say why. */
    @Test
    fun d1rB_exceptionOfAnAmbiguousZone_isKeptAndReported() = onBothRoutes { owner ->
        val line = zone("Pacific/Kiritimati")
        val rig = Rig(owner, LocalTime.NOON, line)
        val date = LocalDate.now(line).plusDays(2)
        val row = ScheduleException(alarmId = ID, baseTriggerTime = date.at(LocalTime.NOON, line), generation = 2, exceptionType = ScheduleException.TYPE_SKIP)
        runBlocking { rig.db.scheduleExceptionDao().insert(row) }
        context.getSharedPreferences("app_prefs", 0).edit().clear().commit()
        val london = zone(LONDON)
        BootRescheduleWorker.enqueue(context, Intent.ACTION_MY_PACKAGE_REPLACED, forceRecalculate = false)
        rig.boot(Intent.ACTION_MY_PACKAGE_REPLACED)
        assertEquals(listOf(row.baseTriggerTime), runBlocking { rig.db.scheduleExceptionDao().getAll() }.map { it.baseTriggerTime })
        rig.assertArmed("rings", expected(london, rig.time))
        fun reasons() = runBlocking { rig.db.alarmIncidentEventDao().getRecent(50) }.map { it.reasonCode }
        repeat(50) { if ("EXCEPTION_ZONE_AMBIGUOUS" !in reasons()) Thread.sleep(20) }
        assertTrue("${reasons()}", "EXCEPTION_ZONE_AMBIGUOUS" in reasons())
    }

    /** D-d: the same revision number of another ledger row is not the row that failed. */
    @Test
    fun d1rDd_fencingComparesTheWholeLedgerIdentity() = runBlocking {
        val tokyo = zone(TOKYO)
        val rig = Rig(true, ahead(tokyo, 2), tokyo)
        val failed = rig.authority()
        val outcomes = mapOf(ID to ScheduleOutcome.RegistrationFailed(ID, null, ScheduleAuthorityFingerprint.fromAuthority(failed)) as ScheduleOutcome)
        suspend fun refused(row: ScheduleAuthority): Boolean {
            rig.db.scheduleAuthorityDao().deleteAuthorityByAlarmId(ID)
            rig.db.scheduleAuthorityDao().insertAuthority(row)
            return runCatching { outcomes.fencing(rig.repository)(ID) }.isFailure
        }
        assertTrue("the failed row", refused(failed))
        assertFalse("another instance", refused(failed.copy(instanceToken = "auth_${ID}_gen_2_other")))
        assertFalse("another restore", refused(failed.copy(restoreEpoch = failed.restoreEpoch + 1)))
        assertFalse("another definition", refused(failed.copy(definitionRevision = failed.definitionRevision + 1)))
        assertFalse("a newer revision", refused(failed.copy(scheduleRevision = failed.scheduleRevision + 1)))
    }

    private companion object {
        const val ID = 301L
        const val TOKYO = "Asia/Tokyo"
        const val LONDON = "Europe/London"
        const val NEW_YORK = "America/New_York"
        const val DAY = 86_400_000L
        val ALL_DAYS = DayOfWeek.entries.toSet()
    }
}
