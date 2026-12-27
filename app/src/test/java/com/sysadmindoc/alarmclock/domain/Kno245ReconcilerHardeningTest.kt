package com.sysadmindoc.alarmclock.domain

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.UserManager
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.WorkerParameters
import androidx.work.testing.WorkManagerTestInitHelper
import androidx.work.workDataOf
import com.sysadmindoc.alarmclock.data.local.AlarmDatabase
import com.sysadmindoc.alarmclock.data.local.LocalEvidenceReadResult
import com.sysadmindoc.alarmclock.data.local.LocalIncarnationEvidenceReader
import com.sysadmindoc.alarmclock.data.local.entity.ScheduleAuthority
import com.sysadmindoc.alarmclock.data.local.entity.ScheduleAuthorityMeta
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.data.preferences.AppSettings
import com.sysadmindoc.alarmclock.data.preferences.PreferencesManager
import com.sysadmindoc.alarmclock.data.repository.AlarmIncidentRepository
import com.sysadmindoc.alarmclock.data.repository.AlarmRepository
import com.sysadmindoc.alarmclock.data.repository.HolidayRepository
import com.sysadmindoc.alarmclock.data.repository.WeatherRepository
import com.sysadmindoc.alarmclock.directboot.DirectBootAlarmCache
import com.sysadmindoc.alarmclock.directboot.DirectBootFallbackScheduleResult
import com.sysadmindoc.alarmclock.receiver.BootReceiver
import com.sysadmindoc.alarmclock.worker.AlarmHealthWorker
import com.sysadmindoc.alarmclock.worker.BootRescheduleWorker
import com.sysadmindoc.alarmclock.worker.FireWatchdogWorker
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.unmockkAll
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Provider

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class Kno245ReconcilerHardeningTest {

    private lateinit var context: Context
    private lateinit var db: AlarmDatabase
    private lateinit var alarmRepository: AlarmRepository
    private lateinit var incidentRepository: AlarmIncidentRepository
    private lateinit var preferencesManager: PreferencesManager
    private lateinit var holidayRepository: HolidayRepository
    private lateinit var ownerRoute: ProductionSchedulingRouteAuthority

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        val app = context as Application
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(context.getSystemService(UserManager::class.java)).setUserUnlocked(true)
        org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(true)
        WorkManagerTestInitHelper.initializeTestWorkManager(context)

        ownerRoute = mockk<ProductionSchedulingRouteAuthority>(relaxed = true).apply {
            every { isOwnerRouteActive() } returns true
            every { currentRoute } returns ProductionSchedulingRoute.OWNER_EXCLUSIVE
        }
        db = Room.inMemoryDatabaseBuilder(context, AlarmDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        runBlocking {
            db.scheduleAuthorityDao().insertMeta(
                ScheduleAuthorityMeta(id = 1, restoreEpoch = 9L, bootstrapState = "INITIALIZED")
            )
        }
        alarmRepository = AlarmRepository(db, db.alarmDao(), db.alarmGroupDao())
        incidentRepository = AlarmIncidentRepository(db.alarmIncidentEventDao(), context)
        preferencesManager = mockk(relaxed = true)
        coEvery { preferencesManager.getCurrentSettings() } returns AppSettings()
        every { preferencesManager.getCachedSettings() } returns AppSettings()
        holidayRepository = mockk(relaxed = true)
        coEvery { holidayRepository.isHoliday(any()) } returns false
    }

    @After
    fun tearDown() {
        unmockkAll()
        db.close()
    }

    @Test
    fun red_alarmHealthWorker_reconcilerExceptionAtMaxAttempts_mustFailNotInfiniteRetry() = runBlocking {
        val failingReconciler = mockk<ScheduleAuthorityReconciler>()
        coEvery { failingReconciler.reconcilePendingBatch() } throws IllegalStateException("simulated DB failure")
        val scheduler = mockk<AlarmScheduler>(relaxed = true)

        val wp = mockk<WorkerParameters>(relaxed = true)
        every { wp.runAttemptCount } returns 5 // >= MAX_ATTEMPTS
        every { wp.inputData } returns workDataOf()

        val worker = AlarmHealthWorker(
            context = context,
            workerParams = wp,
            alarmRepository = alarmRepository,
            alarmScheduler = scheduler,
            scheduleAuthorityReconciler = failingReconciler,
            routeAuthority = ownerRoute
        )

        val res = worker.doWork()
        assertEquals(
            "AlarmHealthWorker must return Result.failure() at MAX_ATTEMPTS instead of infinite Result.retry()",
            ListenableWorker.Result.failure(),
            res
        )
    }

    @Test
    fun red_bootRescheduleWorker_ownerRoute_bootstrapsAndArmsMissingAuthority_andFailsClosedWithoutToken() = runBlocking {
        val alarm = Alarm(id = 77L, hour = 8, minute = 30, isEnabled = true, generation = 1, revision = 1)
        db.alarmDao().insert(alarm)

        val appliedOps = mutableListOf<String>()
        val owner = ScheduleAuthorityOwner(
            authorityDao = db.scheduleAuthorityDao(),
            mainSlotApplier = object : MainSlotApplier {
                override suspend fun applySlotOperation(authority: ScheduleAuthority): Boolean {
                    appliedOps.add("${authority.alarmId}:${authority.desiredOperation}:${authority.desiredTriggerMillis}")
                    return true
                }
            },
            exactPermissionChecker = { true },
            context = context
        )
        val reconciler = ScheduleAuthorityReconciler(db.scheduleAuthorityDao(), owner, ownerRoute)

        val calc = NextAlarmCalculator()
        var currentLocalEvidence: LocalEvidenceReadResult = LocalEvidenceReadResult.Success(
            localState = MarkerState.ABSENT,
            localId = null,
            localCompletion = CompletionState.UNKNOWN
        )
        val localReader = mockk<LocalIncarnationEvidenceReader>()
        every { localReader.readLocalEvidence() } answers { currentLocalEvidence }

        val bootstrapAdapter = ScheduleAuthorityBootstrapAdapter(
            database = db,
            authorityDao = db.scheduleAuthorityDao(),
            alarmRepository = alarmRepository,
            calculator = calc,
            localReader = localReader,
            preferencesManager = preferencesManager,
            holidayRepository = holidayRepository
        )

        val scheduler = AlarmScheduler(
            context = context,
            repository = alarmRepository,
            calculator = calc,
            preferencesManager = preferencesManager,
            holidayRepository = holidayRepository,
            alarmIncidentRepository = incidentRepository,
            weatherRepository = mockk<WeatherRepository>(relaxed = true),
            scheduleAuthorityOwnerProvider = Provider { owner },
            routeAuthority = ownerRoute
        ).apply {
            testLocalIncarnationEvidenceReaderProvider = { localReader }
            testBootstrapAdapterProvider = { bootstrapAdapter }
        }

        fun makeBootWorker(): BootRescheduleWorker {
            val wp = mockk<WorkerParameters>(relaxed = true)
            every { wp.runAttemptCount } returns 0
            every { wp.inputData } returns workDataOf("source_action" to Intent.ACTION_BOOT_COMPLETED)
            return BootRescheduleWorker(
                context = context,
                workerParams = wp,
                alarmScheduler = scheduler,
                holidayReconcileCoordinator = null,
                alarmRepository = alarmRepository,
                preferencesManager = preferencesManager,
                upcomingCoordinator = null,
                quickAlarmScheduler = null,
                alarmSessionRuntimeBridge = null,
                sessionRuntimeBridgeAuthority = null,
                scheduleAuthorityReconciler = reconciler,
                routeAuthority = ownerRoute
            )
        }

        // 1. Missing initial token -> must NOT falsely succeed and must NOT arm OS
        val missingTokenResult = makeBootWorker().doWork()
        assertEquals("Missing local incarnation token must fail closed (retry), never false success", ListenableWorker.Result.retry(), missingTokenResult)
        assertTrue("No OS operation may be applied when token is missing", appliedOps.isEmpty())

        // 2. Valid local token -> bootstraps missing authority and arms it cleanly
        currentLocalEvidence = LocalEvidenceReadResult.Success(
            localState = MarkerState.PRESENT_VALID,
            localId = "verified-local-token-77",
            localCompletion = CompletionState.COMPLETE
        )
        val validTokenResult = makeBootWorker().doWork()
        assertEquals("Valid token must bootstrap missing authority and succeed", ListenableWorker.Result.success(), validTokenResult)
        assertEquals("Missing-authority enabled alarm must be armed for one time only", 1, appliedOps.distinct().size)
        assertEquals(db.alarmDao().getById(77L)!!.nextTriggerTime, db.scheduleAuthorityDao().getAuthorityByAlarmId(77L)!!.desiredTriggerMillis)
        val bootstrappedAuth = db.scheduleAuthorityDao().getAuthorityByAlarmId(77L)
        assertNotNull(bootstrappedAuth)
        assertEquals("SETTLED", bootstrappedAuth!!.reconcileState)
    }

    @Test
    fun red_bootRescheduleWorker_ownerRoute_deletedAlarmWithLeftoverAuthority_mustNotArm() = runBlocking {
        val futureTrigger = System.currentTimeMillis() + 3_600_000L
        // Authority exists in DB, but alarm 88 was deleted from alarms table!
        db.scheduleAuthorityDao().insertAuthority(
            ScheduleAuthority(
                alarmId = 88L,
                instanceToken = "tok-del-88",
                definitionRevision = 1L,
                scheduleRevision = 2L,
                lifecycle = "LIVE",
                desiredOperation = "SET",
                desiredTriggerMillis = futureTrigger,
                reconcileState = "SETTLED",
                restoreEpoch = 9L,
                actionKey = "act-del-88"
            )
        )

        val setCount = AtomicInteger(0)
        val owner = ScheduleAuthorityOwner(
            authorityDao = db.scheduleAuthorityDao(),
            mainSlotApplier = object : MainSlotApplier {
                override suspend fun applySlotOperation(authority: ScheduleAuthority): Boolean {
                    if (authority.desiredOperation == "SET") setCount.incrementAndGet()
                    return true
                }
            },
            exactPermissionChecker = { true },
            context = context
        )
        val reconciler = ScheduleAuthorityReconciler(db.scheduleAuthorityDao(), owner, ownerRoute)
        val scheduler = AlarmScheduler(
            context = context,
            repository = alarmRepository,
            calculator = NextAlarmCalculator(),
            preferencesManager = preferencesManager,
            holidayRepository = holidayRepository,
            alarmIncidentRepository = incidentRepository,
            weatherRepository = mockk<WeatherRepository>(relaxed = true),
            scheduleAuthorityOwnerProvider = Provider { owner },
            routeAuthority = ownerRoute
        )

        val wp = mockk<WorkerParameters>(relaxed = true)
        every { wp.runAttemptCount } returns 0
        every { wp.inputData } returns workDataOf("source_action" to Intent.ACTION_BOOT_COMPLETED)
        val worker = BootRescheduleWorker(
            context = context,
            workerParams = wp,
            alarmScheduler = scheduler,
            holidayReconcileCoordinator = null,
            alarmRepository = alarmRepository,
            preferencesManager = preferencesManager,
            upcomingCoordinator = null,
            quickAlarmScheduler = null,
            alarmSessionRuntimeBridge = null,
            sessionRuntimeBridgeAuthority = null,
            scheduleAuthorityReconciler = reconciler,
            routeAuthority = ownerRoute
        )

        worker.doWork()
        assertEquals("Deleted alarm with leftover ScheduleAuthority row must NEVER be armed into OS AlarmManager", 0, setCount.get())
    }

    @Test
    fun lockedBootCompleted_doesNotAccessCeOrEnqueueBootRescheduleWorker() {
        shadowOf(context.getSystemService(UserManager::class.java)).setUserUnlocked(false)
        val receiver = BootReceiver().apply {
            testScope = CoroutineScope(Dispatchers.Unconfined)
            v2DeliveryCapableProvider = { false }
            legacyFallbackScheduler = {
                DirectBootFallbackScheduleResult.NoSchedulableTarget(com.sysadmindoc.alarmclock.directboot.NoTargetReason.SNAPSHOT_ABSENT)
            }
        }

        receiver.onReceive(context, Intent(Intent.ACTION_LOCKED_BOOT_COMPLETED))
        assertTrue(receiver.lastLegacyFallbackResult is DirectBootFallbackScheduleResult.NoSchedulableTarget)
        val wm = androidx.work.WorkManager.getInstance(context)
        val bootWorks = wm.getWorkInfosForUniqueWork("boot_reschedule_work").get()
        assertFalse(
            "LOCKED_BOOT_COMPLETED must NOT enqueue CE BootRescheduleWorker",
            bootWorks.any { it.state == androidx.work.WorkInfo.State.ENQUEUED || it.state == androidx.work.WorkInfo.State.RUNNING }
        )
    }

    @Test
    fun ownerReconciler_mixedBatch_quarantineExpiredCancelEpochMismatchAndDoubleBoot() = runBlocking {
        val futureTrigger = System.currentTimeMillis() + 3_600_000L
        val pastTrigger = System.currentTimeMillis() - 60_000L

        // 1. Live valid SET
        db.alarmDao().insert(Alarm(id = 101L, hour = 7, minute = 0, isEnabled = true, generation = 1, revision = 1, nextTriggerTime = futureTrigger))
        db.scheduleAuthorityDao().insertAuthority(
            ScheduleAuthority(101L, "tok-101", 1L, 3L, "LIVE", "SET", futureTrigger, "SETTLED", 9L, "act-101")
        )
        // 2. QUARANTINE
        db.alarmDao().insert(Alarm(id = 102L, hour = 7, minute = 5, isEnabled = true, generation = 1, revision = 1))
        db.scheduleAuthorityDao().insertAuthority(
            ScheduleAuthority(102L, "tok-102", 1L, 1L, "LIVE", "SET", futureTrigger, "QUARANTINE", 9L, "act-102")
        )
        // 3. Expired PAST_TRIGGER on boot
        db.alarmDao().insert(Alarm(id = 103L, hour = 7, minute = 10, isEnabled = true, generation = 1, revision = 1, nextTriggerTime = pastTrigger))
        db.scheduleAuthorityDao().insertAuthority(
            ScheduleAuthority(103L, "tok-103", 1L, 1L, "LIVE", "SET", pastTrigger, "SETTLED", 9L, "act-103")
        )
        // 4. Stale restoreEpoch mismatch
        db.alarmDao().insert(Alarm(id = 104L, hour = 7, minute = 15, isEnabled = true, generation = 1, revision = 1, nextTriggerTime = futureTrigger))
        db.scheduleAuthorityDao().insertAuthority(
            ScheduleAuthority(104L, "tok-104", 1L, 1L, "LIVE", "SET", futureTrigger, "SETTLED", 8L, "act-104")
        )
        // 5. Pending CANCEL (must NOT count as Armed!)
        db.alarmDao().insert(Alarm(id = 105L, hour = 7, minute = 20, isEnabled = true, generation = 1, revision = 1))
        db.scheduleAuthorityDao().insertAuthority(
            ScheduleAuthority(105L, "tok-105", 1L, 2L, "LIVE", "CANCEL", null, "RECONCILING", 9L, "act-105")
        )

        val osOps = mutableListOf<String>()
        val owner = ScheduleAuthorityOwner(
            authorityDao = db.scheduleAuthorityDao(),
            mainSlotApplier = object : MainSlotApplier {
                override suspend fun applySlotOperation(authority: ScheduleAuthority): Boolean {
                    osOps.add("${authority.alarmId}:${authority.desiredOperation}")
                    return true
                }
            },
            exactPermissionChecker = { true },
            context = context
        )
        val reconciler = ScheduleAuthorityReconciler(db.scheduleAuthorityDao(), owner, ownerRoute, alarmRepository)

        val batch1 = reconciler.reconcileBootBatch()
        assertEquals("Only alarm 101 may be Armed", 1, batch1.armedCount)
        assertEquals("QUARANTINE (102) + stale epoch (104) must fail", 2, batch1.failedCount)
        assertEquals("Expired (103) + CANCEL (105) must be NoArm", 2, batch1.noArmCount)
        assertEquals(0, batch1.blockedCount)
        assertTrue(batch1.outcomes[101L] is ScheduleOutcome.Armed)
        assertTrue(batch1.outcomes[102L] is ScheduleOutcome.RegistrationFailed)
        assertTrue(batch1.outcomes[103L] is ScheduleOutcome.NoArm)
        assertTrue(batch1.outcomes[104L] is ScheduleOutcome.RegistrationFailed)
        assertTrue(batch1.outcomes[105L] is ScheduleOutcome.NoArm)
        assertEquals(listOf("101:SET", "105:CANCEL"), osOps)

        // Double boot keeps alarm 101 revision & actionKey unchanged and does not arm expired/quarantine/epoch-mismatch
        val batch2 = reconciler.reconcileBootBatch()
        assertEquals(1, batch2.armedCount)
        val auth101 = db.scheduleAuthorityDao().getAuthorityByAlarmId(101L)!!
        assertEquals(3L, auth101.scheduleRevision)
        assertEquals("act-101", auth101.actionKey)
        assertEquals("SETTLED", db.scheduleAuthorityDao().getAuthorityByAlarmId(105L)!!.reconcileState)
    }

    /** Real Owner, real applier, real AlarmManager shadow: only the OS reservation is lost. */
    private inner class LostReservationRig(private val epoch: Long = 9L, state: String = "SETTLED", enabled: Boolean = true, trigger: Long? = null, daily: Boolean = false) {
        val target = trigger ?: (System.currentTimeMillis() / 60_000L * 60_000L + 7_200_000L)
        var exactAllowed = true
        private val at = java.time.Instant.ofEpochMilli(target).atZone(java.time.ZoneId.systemDefault())
        lateinit var scheduler: AlarmScheduler
        val owner: ScheduleAuthorityOwner = ScheduleAuthorityOwner(
            authorityDao = db.scheduleAuthorityDao(),
            mainSlotApplier = object : MainSlotApplier {
                override suspend fun applySlotOperation(authority: ScheduleAuthority) =
                    RealMainSlotApplier(scheduler).applySlotOperation(authority)
            },
            exactPermissionChecker = { exactAllowed },
            context = context
        )
        val reconciler = ScheduleAuthorityReconciler(db.scheduleAuthorityDao(), owner, ownerRoute, alarmRepository)

        init {
            runBlocking {
                db.alarmDao().insert(
                    Alarm(id = 201L, hour = at.hour, minute = at.minute, isEnabled = enabled, generation = 2, revision = 1, nextTriggerTime = target,
                        repeatDays = if (daily) java.time.DayOfWeek.entries.toSet() else emptySet(),
                        scheduleKind = if (daily) Alarm.SCHEDULE_KIND_REPEATING else Alarm.SCHEDULE_KIND_ONE_TIME)
                )
                db.scheduleAuthorityDao().insertAuthority(
                    ScheduleAuthority(201L, "tok-201", 1L, 4L, "LIVE", "SET", target, state, epoch, "act-sched-201-$target")
                )
            }
            scheduler = AlarmScheduler(
                context = context,
                repository = alarmRepository,
                calculator = NextAlarmCalculator(),
                preferencesManager = preferencesManager,
                holidayRepository = holidayRepository,
                alarmIncidentRepository = incidentRepository,
                weatherRepository = mockk<WeatherRepository>(relaxed = true),
                scheduleAuthorityOwnerProvider = Provider { owner },
                routeAuthority = ownerRoute
            )
        }

        fun health(skipReschedule: Boolean = false): ListenableWorker.Result = runBlocking {
            val wp = mockk<WorkerParameters>(relaxed = true)
            every { wp.runAttemptCount } returns 0
            every { wp.inputData } returns workDataOf(AlarmHealthWorker.KEY_SKIP_RESCHEDULE to skipReschedule)
            AlarmHealthWorker(context, wp, alarmRepository, scheduler, reconciler, ownerRoute).doWork()
        }

        /** The persisted check of the occurrence that this rig started with. */
        fun watchdog(): ListenableWorker.Result = runBlocking {
            val name = "acx_owner_fire_watchdog_201_tok-201_${epoch}_rev4"
            val wp = mockk<WorkerParameters>(relaxed = true)
            every { wp.runAttemptCount } returns 0
            every { wp.inputData } returns workDataOf(
                FireWatchdogWorker.KEY_ALARM_ID to 201L,
                FireWatchdogWorker.KEY_SCHEDULED_AT to target,
                FireWatchdogWorker.KEY_EXPECTED_GENERATION to 2,
                FireWatchdogWorker.KEY_EXPECTED_RESTORE_EPOCH to epoch,
                OwnerWorkIdentity.KEY_OWNER_WORK to name
            )
            if (authority().scheduleRevision == 4L) {
                assertEquals(name, OwnerWorkIdentity.settledWatchdog(authority(), 201L, target, epoch)!!.ownerUniqueName())
            }
            FireWatchdogWorker(
                context, wp, alarmRepository, preferencesManager, incidentRepository, ownerRoute, Provider { scheduler }
            ).doWork()
        }

        fun osTriggers(): List<Long> =
            shadowOf(context.getSystemService(android.app.AlarmManager::class.java)).scheduledAlarms.map { it.triggerAtMs }

        fun authority() = runBlocking { db.scheduleAuthorityDao().getAuthorityByAlarmId(201L)!! }
    }

    @Test
    fun ownerHealth_rearmsLostSettledReservationOnce_withoutAdvancingAuthority() {
        val rig = LostReservationRig()
        val before = rig.authority()
        assertEquals("Precondition: OS reservation lost", emptyList<Long>(), rig.osTriggers())

        repeat(2) { assertEquals(ListenableWorker.Result.success(), rig.health()) }

        assertEquals("Exactly one OS reservation after two runs", listOf(rig.target), rig.osTriggers())
        assertEquals("Repair must not create a new operation", before, rig.authority())
    }

    @Test
    fun ownerRestoreBatch_rearmsLostSettledReservationOnce_andKeepsWatchdogIdentity() = runBlocking {
        val rig = LostReservationRig()
        val before = rig.authority()

        repeat(2) {
            val batch = rig.scheduler.rescheduleAllInBatches()
            assertTrue("Got ${batch.outcomes}", batch.outcomes[201L] is ScheduleOutcome.Armed)
        }

        assertEquals("Exactly one OS reservation after two runs", listOf(rig.target), rig.osTriggers())
        assertEquals(before, rig.authority())
        val watchdog = OwnerWorkIdentity.settledWatchdog(before, 201L, rig.target, 9L)!!.ownerUniqueName()
        assertEquals(1, androidx.work.WorkManager.getInstance(context).getWorkInfosForUniqueWork(watchdog).get().size)
    }

    @Test
    fun ownerRestoreBatch_neverReportsArmedWhenTheOsRefusesTheReplay() = runBlocking {
        val rig = LostReservationRig().apply { exactAllowed = false }
        val batch = rig.scheduler.rescheduleAllInBatches()
        assertEquals("A settled duplicate is not an OS reservation: ${batch.outcomes}", 0, batch.armedCount)
        assertEquals(emptyList<Long>(), rig.osTriggers())
    }

    @Test
    fun ownerOrdinaryDuplicateSet_staysIgnored() = runBlocking {
        val rig = LostReservationRig()
        rig.scheduler.scheduleAt(
            alarm = db.alarmDao().getById(201L)!!, triggerTime = rig.target, requestWidgetUpdate = false,
            expectedRevision = 4L, expectedInstanceToken = "tok-201", expectedRestoreEpoch = 9L, expectedDefinitionRevision = 1L
        )
        assertEquals("Only recovery entrypoints replay a settled SET", emptyList<Long>(), rig.osTriggers())
    }

    private fun assertHealthHasNoOsEffect(rig: LostReservationRig) {
        val before = rig.authority()
        rig.health()
        assertEquals(emptyList<Long>(), rig.osTriggers())
        assertEquals(before, rig.authority())
    }

    @Test
    fun ownerHealth_ignoresDisabledAlarm() = assertHealthHasNoOsEffect(LostReservationRig(enabled = false))

    @Test
    fun ownerHealth_ignoresExpiredTrigger() = assertHealthHasNoOsEffect(LostReservationRig(trigger = System.currentTimeMillis() - 60_000L))

    @Test
    fun ownerHealth_ignoresOtherRestoreEpoch() = assertHealthHasNoOsEffect(LostReservationRig(epoch = 8L))

    @Test
    fun ownerHealth_ignoresQuarantine() = assertHealthHasNoOsEffect(LostReservationRig(state = "QUARANTINE"))

    @Test
    fun ownerHealth_withoutExactAlarmPermission_doesNotArm() = assertHealthHasNoOsEffect(LostReservationRig().apply { exactAllowed = false })

    private fun minutesAgo(minutes: Long) = System.currentTimeMillis() / 60_000L * 60_000L - minutes * 60_000L

    private fun startedService() = shadowOf(context as Application).nextStartedService

    /** The alarm rang before the first unlock (or was missed while powered off), so no main receiver advanced it. */
    @Test
    fun ownerWatchdog_registersTheNextOccurrenceOfARepeatingAlarmThatRangBeforeUnlock() = nextDayAfterARingBeforeUnlock(replayFirst = false)

    /** P6-G: the replay no longer leaves a proven ring to the watchdog, whose evidence another alarm can replace meanwhile. */
    @Test
    fun ownerReplay_registersIt_andTheWatchdogLeavesItAlone() = nextDayAfterARingBeforeUnlock(replayFirst = true)

    private fun nextDayAfterARingBeforeUnlock(replayFirst: Boolean) {
        val rig = LostReservationRig(trigger = minutesAgo(3), daily = true)
        DirectBootAlarmCache.recordFired(context, 201L, rig.target, rig.target)
        assertTrue(DirectBootAlarmCache.recordFiredOutputOutcome(context, 201L, rig.target, rig.target, "OUTPUT_START_ACCEPTED"))
        val next = java.time.Instant.ofEpochMilli(rig.target).atZone(java.time.ZoneId.systemDefault()).plusDays(1).toInstant().toEpochMilli()
        if (replayFirst) rig.health()
        assertEquals("Before the watchdog", if (replayFirst) listOf(next) else emptyList(), rig.osTriggers())

        repeat(2) { assertEquals(ListenableWorker.Result.success(), rig.watchdog()) }

        assertEquals("Exactly the next day's occurrence", listOf(next), rig.osTriggers())
        assertEquals(next, rig.authority().desiredTriggerMillis)
        assertEquals("SETTLED", rig.authority().reconcileState)
        assertEquals("The occurrence that rang must not ring again", null, startedService())
    }

    @Test
    fun ownerWatchdog_registersTheNextOccurrenceAfterALongPowerOff() {
        val rig = LostReservationRig(trigger = minutesAgo(120), daily = true)
        assertEquals(ListenableWorker.Result.success(), rig.watchdog())
        assertEquals(1, rig.osTriggers().size)
        assertTrue(rig.osTriggers().single() > System.currentTimeMillis())
        assertEquals(null, startedService())
    }

    @Test
    fun ownerWatchdog_leavesOtherElapsedAlarmsToTheirOwnCheck() = runBlocking {
        val rig = LostReservationRig(trigger = minutesAgo(120), daily = true)
        val other = ScheduleAuthority(202L, "tok-202", 1L, 1L, "LIVE", "SET", minutesAgo(0), "SETTLED", 9L, "act-202")
        db.alarmDao().insert(db.alarmDao().getById(201L)!!.copy(id = 202L, nextTriggerTime = minutesAgo(0)))
        db.scheduleAuthorityDao().insertAuthority(other)
        rig.watchdog()
        assertEquals(1, rig.osTriggers().size)
        assertEquals("An alarm that may be ringing now is not touched", other, db.scheduleAuthorityDao().getAuthorityByAlarmId(202L))
    }

    @Test
    fun ownerWatchdog_oneShotThatRangBeforeUnlock_isSettledNotRescheduled() = runBlocking {
        val rig = LostReservationRig(trigger = minutesAgo(3))
        DirectBootAlarmCache.recordFired(context, 201L, rig.target, rig.target)
        DirectBootAlarmCache.recordFiredOutputOutcome(context, 201L, rig.target, rig.target, "OUTPUT_START_ACCEPTED")
        rig.watchdog()
        assertEquals(emptyList<Long>(), rig.osTriggers())
        assertFalse(db.alarmDao().getById(201L)!!.isEnabled)
    }

    @Test
    fun ownerWatchdog_missedOccurrenceIsStillRescuedUnderItsOwnAuthority() {
        val rig = LostReservationRig(trigger = minutesAgo(3), daily = true)
        val before = rig.authority()
        rig.watchdog()
        assertNotNull("Missed-alarm rescue keeps priority", startedService())
        assertEquals("The service validates this authority", before, rig.authority())
    }

    private fun seedMorning(trigger: Long, authorityTrigger: Long = trigger, state: String = "SETTLED") = runBlocking {
        val alarm = db.alarmDao().getById(201L)!!.copy(id = 301L, nextTriggerTime = trigger)
        db.alarmDao().insert(alarm)
        db.scheduleAuthorityDao().insertAuthority(
            ScheduleAuthority(301L, "tok-301", 1L, 1L, "LIVE", "SET", authorityTrigger, state, 9L, "act-sched-301-$authorityTrigger")
        )
    }

    /** Evening rang and was dismissed; a reboot before the next unlock must still find tomorrow morning. */
    @Test
    fun ownerSlot_returnsToTheEarliestSettledAlarmAfterAnotherAlarmFired() = runBlocking {
        val rig = LostReservationRig(trigger = minutesAgo(0), daily = true)
        val morning = minutesAgo(0) + 28_800_000L
        // This device has already evaluated its alarms in this zone; without that record the first run evaluates all.
        context.getSharedPreferences("app_prefs", 0).edit().putString("schedule_zone_applied", java.time.ZoneId.systemDefault().id).commit()
        seedMorning(morning)
        rig.health()
        DirectBootAlarmCache.clear(context)

        assertTrue(rig.scheduler.handleAlarmFired(201L, rig.target) is ScheduleOutcome.Armed)

        assertEquals(301L, DirectBootAlarmCache.read(context)?.alarmId)
        assertEquals(morning, DirectBootAlarmCache.read(context)?.triggerTime)
    }

    @Test
    fun ownerHealth_refillsTheSlotConsumedBeforeTheFirstUnlock() {
        val rig = LostReservationRig()
        assertEquals("Precondition: slot consumed", null, DirectBootAlarmCache.read(context))
        rig.health()
        assertEquals(201L, DirectBootAlarmCache.read(context)?.alarmId)
        assertEquals(rig.target, DirectBootAlarmCache.read(context)?.triggerTime)
    }

    @Test
    fun ownerCancel_handsTheSlotToTheNextSettledAlarm() = runBlocking {
        val rig = LostReservationRig()
        seedMorning(rig.target + 3_600_000L)
        rig.health()
        assertEquals("Precondition", 201L, DirectBootAlarmCache.read(context)?.alarmId)
        alarmRepository.setEnabled(201L, false, 0L)

        assertTrue(rig.scheduler.cancelSuspending(201L))

        assertEquals(301L, DirectBootAlarmCache.read(context)?.alarmId)
    }

    @Test
    fun ownerSlot_isNeverGivenToAnUnsettledOrMismatchedAuthority() = runBlocking {
        val rig = LostReservationRig()
        rig.health()
        val early = rig.target - 3_600_000L
        seedMorning(early, authorityTrigger = early + 60_000L)
        rig.health()
        assertEquals("Health moves the mismatched row, which then owns the slot", 301L, DirectBootAlarmCache.read(context)?.alarmId)
        sql("UPDATE schedule_authority SET desiredTriggerMillis = ${early + 60_000L} WHERE alarmId = 301")
        DirectBootAlarmCache.clear(context)
        // The main PendingIntent exists, so only the authority can refuse this candidate.
        rig.scheduler.rescheduleAllInBatches(onlyAlarmId = 201L)
        assertEquals(201L, DirectBootAlarmCache.read(context)?.alarmId)
    }

    private fun moveAuthority(revision: Long, state: String) = db.openHelper.writableDatabase.execSQL(
        "UPDATE schedule_authority SET scheduleRevision = $revision, reconcileState = '$state' WHERE alarmId = 201"
    )

    /**
     * Replay reports only (id, trigger). If generation 3 replaces generation 2 at the same time before the
     * watchdog rebuild takes the slot lock, the rebuild must act on what is settled then, not on the old report.
     */
    @Test
    fun ownerWatchdogRebuild_afterSameTimeSuccessor_neverRetiresAFallbackThatIsStillNeeded() = runBlocking {
        val rig = LostReservationRig()
        val stale = rig.reconciler.reconcilePendingBatch(repairSettled = true)
        assertEquals(1, stale.armedCount)
        val successor = db.alarmDao().getById(201L)!!.copy(generation = 3, revision = 2)
        db.alarmDao().update(successor)
        moveAuthority(5L, "RECONCILING")
        DirectBootAlarmCache.saveIfEarlier(context, successor, rig.target)
        assertTrue(DirectBootAlarmCache.scheduleCachedAlarm(context))
        val fallback = DirectBootAlarmCache.read(context)!!
        fun fallbackArmed() = com.sysadmindoc.alarmclock.directboot.DirectBootAlarmReceiver.pendingIntent(
            context.createDeviceProtectedStorageContext(), fallback,
            android.app.PendingIntent.FLAG_NO_CREATE or android.app.PendingIntent.FLAG_IMMUTABLE
        ) != null
        fun works(revision: Long) = androidx.work.WorkManager.getInstance(context)
            .getWorkInfosForUniqueWork("acx_owner_fire_watchdog_201_tok-201_9_rev$revision").get().size

        rig.scheduler.reconstructOwnerFireWatchdogs(stale)

        assertEquals(3, fallback.generation)
        assertTrue("The successor's main SET is not accepted yet, so its fallback must stay", fallbackArmed())
        assertEquals("No work for either generation", listOf(0, 0), listOf(works(4L), works(5L)))

        // The successor's SET is accepted by the OS: only now may its fallback be retired.
        moveAuthority(5L, "SETTLED")
        assertTrue(rig.owner.replayBootOsOperation(201L) is OwnerResult.OsAccepted)
        repeat(2) { rig.scheduler.reconstructOwnerFireWatchdogs(stale) }

        assertFalse("Main and fallback must not both ring", fallbackArmed())
        assertEquals("Exactly the main reservation remains", listOf(rig.target), rig.osTriggers())
        assertEquals(listOf(0, 1), listOf(works(4L), works(5L)))
    }

    private fun sql(statement: String) = db.openHelper.writableDatabase.execSQL(statement)

    private fun alarm201() = runBlocking { db.alarmDao().getById(201L)!! }

    private fun LostReservationRig.boot(): ListenableWorker.Result = runBlocking {
        val wp = mockk<WorkerParameters>(relaxed = true)
        every { wp.runAttemptCount } returns 0
        every { wp.inputData } returns workDataOf("source_action" to Intent.ACTION_BOOT_COMPLETED)
        BootRescheduleWorker(
            context = context, workerParams = wp, alarmScheduler = scheduler, holidayReconcileCoordinator = null,
            alarmRepository = alarmRepository, preferencesManager = preferencesManager, upcomingCoordinator = null,
            quickAlarmScheduler = null, alarmSessionRuntimeBridge = null, sessionRuntimeBridgeAuthority = null,
            scheduleAuthorityReconciler = reconciler, routeAuthority = ownerRoute
        ).doWork()
    }

    private fun assertMovedOnce(rig: LostReservationRig, expected: Long = rig.target) {
        assertEquals("Exactly one OS reservation at the alarm's own next time", listOf(expected), rig.osTriggers())
        assertEquals(expected, alarm201().nextTriggerTime)
        val moved = rig.authority()
        assertEquals(listOf("SET", expected, "SETTLED"), listOf(moved.desiredOperation, moved.desiredTriggerMillis, moved.reconcileState))
        assertNotNull(OwnerWorkIdentity.settledWatchdog(moved, 201L, expected, 9L))
        repeat(2) {
            assertEquals(ListenableWorker.Result.success(), rig.boot())
            assertEquals(ListenableWorker.Result.success(), rig.health())
        }
        assertEquals("Repeating the recovery starts no new operation", moved, rig.authority())
        assertEquals(listOf(expected), rig.osTriggers())
    }

    /** Legacy advances only the alarm row: a ledger left at 0, in the past, or at a wrong future time. */
    @Test
    fun legacyLedger_isMovedToTheAlarmsNextTimeAtBoot() {
        val rig = LostReservationRig(daily = true)
        var revision = 4L
        for (stale in listOf("0", "NULL", "${minutesAgo(1_440)}", "${rig.target + 86_400_000L}", "${rig.target - 3_600_000L}")) {
            for (state in listOf("SETTLED", "RECONCILING")) {
                shadowOf(context.getSystemService(android.app.AlarmManager::class.java)).scheduledAlarms.clear()
                sql("UPDATE schedule_authority SET desiredTriggerMillis = $stale, reconcileState = '$state', actionKey = NULL WHERE alarmId = 201")
                assertEquals("$stale $state", ListenableWorker.Result.success(), rig.boot())
                assertMovedOnce(rig)
                assertEquals("One new operation for $stale $state", ++revision, rig.authority().scheduleRevision)
            }
        }
    }

    @Test
    fun legacyLedger_isMovedByHealthButNotByTheSkipRescheduleRun() {
        val rig = LostReservationRig(daily = true)
        sql("UPDATE schedule_authority SET desiredTriggerMillis = 0, actionKey = NULL WHERE alarmId = 201")
        rig.health(skipReschedule = true)
        assertEquals(emptyList<Long>(), rig.osTriggers())
        assertEquals(ListenableWorker.Result.success(), rig.health())
        assertMovedOnce(rig)
    }

    /**
     * Alarms made before the ledger existed have no row. They are admitted only under a valid local marker;
     * P6-D removed its automatic creation, because an absent marker cannot be told from a lost one.
     */
    @Test
    fun legacyAlarmWithoutALedgerRow_isAdmittedAndKeepsItsOwnNextTime() {
        val rig = LostReservationRig(daily = true)
        // This device has already evaluated its alarms in this zone; without that record the first run evaluates all.
        context.getSharedPreferences("app_prefs", 0).edit().putString("schedule_zone_applied", java.time.ZoneId.systemDefault().id).commit()
        val skippedAhead = rig.target + 86_400_000L
        sql("DELETE FROM schedule_authority")
        sql("UPDATE alarms SET nextTriggerTime = $skippedAhead WHERE id = 201")
        assertEquals(ListenableWorker.Result.retry(), rig.boot())
        assertEquals("Without a marker nothing is armed", emptyList<Long>(), rig.osTriggers())
        val written = com.sysadmindoc.alarmclock.data.local.LocalIncarnationMarkerStore(context).writeMarker(
            com.sysadmindoc.alarmclock.data.local.LocalMarkerPayload(incarnationId = "known-incarnation", completionState = CompletionState.COMPLETE)
        )
        assertTrue(written is com.sysadmindoc.alarmclock.data.local.LocalMarkerWriteResult.Success)
        assertEquals(ListenableWorker.Result.success(), rig.boot())
        assertMovedOnce(rig, skippedAhead)
    }

    @Test
    fun missingLedgerRow_failsClosedWhenTheMarkerIsUnreadableOrWasLost() {
        val rig = LostReservationRig(daily = true)
        val marker = java.io.File(context.noBackupFilesDir, com.sysadmindoc.alarmclock.data.local.LocalIncarnationMarkerStore.MARKER_FILE_NAME)
        sql("DELETE FROM schedule_authority")
        marker.writeText("not json")
        assertEquals(ListenableWorker.Result.retry(), rig.boot())
        assertEquals("not json", marker.readText())

        // Another row was admitted under a marker that is gone now.
        marker.delete()
        runBlocking {
            db.scheduleAuthorityDao().insertAuthority(
                ScheduleAuthority(900L, "earlier-marker", 1L, 1L, "DISABLED", "CANCEL", null, "SETTLED", 9L, null)
            )
        }
        assertEquals(ListenableWorker.Result.retry(), rig.boot())
        assertFalse(marker.exists())
        assertEquals(emptyList<Long>(), rig.osTriggers())
    }

    @Test
    fun pausedAlarm_isLeftAloneUntilThePauseEnds_thenArmed() {
        val rig = LostReservationRig(daily = true)
        val paused = AppSettings(pauseUntilMillis = System.currentTimeMillis() + 600_000L)
        // Legacy pause clears only the alarm row; Owner pause records a CANCEL.
        for (ledger in listOf("desiredOperation = 'SET', desiredTriggerMillis = ${rig.target}", "desiredOperation = 'CANCEL', desiredTriggerMillis = NULL")) {
            shadowOf(context.getSystemService(android.app.AlarmManager::class.java)).scheduledAlarms.clear()
            sql("UPDATE alarms SET nextTriggerTime = 0 WHERE id = 201")
            sql("UPDATE schedule_authority SET $ledger, actionKey = 'act-cancel-201-1' WHERE alarmId = 201")
            coEvery { preferencesManager.getCurrentSettings() } returns paused
            val before = rig.authority()
            assertEquals(ListenableWorker.Result.success(), rig.boot())
            assertEquals(ListenableWorker.Result.success(), rig.health())
            assertEquals("Paused: $ledger", emptyList<Long>(), rig.osTriggers())
            assertEquals(before, rig.authority())
            coEvery { preferencesManager.getCurrentSettings() } returns AppSettings()
            assertEquals(ListenableWorker.Result.success(), rig.health())
            assertMovedOnce(rig)
        }
    }

    @Test
    fun legacyLedger_osFailureAndMissingPermissionAreReportedAndRecovered() {
        val rig = LostReservationRig(daily = true)
        sql("UPDATE schedule_authority SET desiredTriggerMillis = ${rig.target + 86_400_000L}, actionKey = NULL WHERE alarmId = 201")
        val stale = rig.authority()
        org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(false)
        assertEquals(ListenableWorker.Result.failure(), rig.boot())
        assertEquals("Without permission nothing is claimed", stale, rig.authority())
        assertEquals(rig.target, alarm201().nextTriggerTime)
        org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(true)

        rig.exactAllowed = false
        assertFalse(ListenableWorker.Result.success() == rig.boot())
        assertEquals("The stale time is never armed instead", emptyList<Long>(), rig.osTriggers())
        rig.exactAllowed = true
        assertEquals(ListenableWorker.Result.success(), rig.boot())
        assertMovedOnce(rig)
    }

    @Test
    fun legacyLedger_isNotMovedForDisabledOtherEpochQuarantinedOrPreparedRestore() {
        val rig = LostReservationRig(daily = true)
        sql("UPDATE schedule_authority SET desiredTriggerMillis = 0, actionKey = NULL WHERE alarmId = 201")
        for ((change, undo) in listOf(
            "alarms SET isEnabled = 0 WHERE id = 201" to "alarms SET isEnabled = 1 WHERE id = 201",
            "schedule_authority SET restoreEpoch = 8" to "schedule_authority SET restoreEpoch = 9",
            "schedule_authority SET lifecycle = 'DISABLED'" to "schedule_authority SET lifecycle = 'LIVE'",
            "schedule_authority SET reconcileState = 'QUARANTINE'" to "schedule_authority SET reconcileState = 'SETTLED'"
        )) {
            sql("UPDATE $change")
            val before = rig.authority() to alarm201()
            val result = rig.boot()
            assertEquals(change, emptyList<Long>(), rig.osTriggers())
            assertEquals(change, before, rig.authority() to alarm201())
            assertEquals("Only a disabled alarm is a clean result: $change", alarm201().isEnabled, result != ListenableWorker.Result.success())
            sql("UPDATE $undo")
        }
        assertEquals(ListenableWorker.Result.success(), rig.boot())
        assertMovedOnce(rig)
    }

    /** Legacy left an elapsed time and its own check never runs here; a ringing or snoozed alarm keeps its session. */
    @Test
    fun elapsedLegacyOccurrence_waitsForItsSession_thenMovesToTheNextOne() {
        val rig = LostReservationRig(trigger = minutesAgo(3), daily = true)
        sql("UPDATE schedule_authority SET desiredTriggerMillis = 0, actionKey = NULL WHERE alarmId = 201")
        val before = rig.authority()
        for (session in listOf("FIRING", "SNOOZED")) {
            coEvery { preferencesManager.getCurrentSettings() } returns AppSettings(activeAlarmId = 201L, activeAlarmState = session)
            assertEquals(session, ListenableWorker.Result.retry(), rig.boot())
            assertEquals(session, before, rig.authority())
            assertEquals(session, emptyList<Long>(), rig.osTriggers())
        }
        coEvery { preferencesManager.getCurrentSettings() } returns AppSettings()
        assertEquals(ListenableWorker.Result.success(), rig.boot())
        assertMovedOnce(rig, java.time.Instant.ofEpochMilli(rig.target).atZone(java.time.ZoneId.systemDefault()).plusDays(1).toInstant().toEpochMilli())
        assertEquals("The elapsed occurrence does not ring", null, startedService())
    }

    /** The ledger can match an elapsed time that only Legacy ever armed; no Owner check exists for it. */
    @Test
    fun matchingLedger_pastTheRescueWindow_movesToTheNextOccurrence() {
        val rig = LostReservationRig(trigger = minutesAgo(1_500), daily = true)
        assertEquals(ListenableWorker.Result.success(), rig.boot())
        assertTrue(rig.osTriggers().single() > System.currentTimeMillis())
        assertMovedOnce(rig, rig.osTriggers().single())
    }

    /** An edit lands after the move wrote its time but before it claimed the ledger: the edit wins. */
    @Test
    fun legacyLedger_moveLosesToAConcurrentEdit() {
        val rig = LostReservationRig(daily = true)
        sql("UPDATE schedule_authority SET desiredTriggerMillis = 0, actionKey = NULL WHERE alarmId = 201")
        val edited = rig.target + 60_000L
        val editedAt = java.time.Instant.ofEpochMilli(edited).atZone(java.time.ZoneId.systemDefault())
        rig.scheduler.testOnPreOsRegistrationBarrier = { _, _ ->
            rig.scheduler.testOnPreOsRegistrationBarrier = null
            runBlocking { alarmRepository.update(alarm201().copy(hour = editedAt.hour, minute = editedAt.minute, nextTriggerTime = edited)) }
        }
        rig.boot()
        assertEquals(edited, alarm201().nextTriggerTime)
        assertTrue("The replaced time is never armed: ${rig.osTriggers()}", rig.osTriggers().all { it == edited })
        assertEquals(ListenableWorker.Result.success(), rig.boot())
        assertEquals(listOf(edited), rig.osTriggers())
        assertEquals(edited, rig.authority().desiredTriggerMillis)
    }
}
