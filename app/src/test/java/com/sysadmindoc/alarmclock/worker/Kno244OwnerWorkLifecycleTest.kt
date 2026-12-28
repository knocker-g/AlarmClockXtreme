package com.sysadmindoc.alarmclock.worker

import android.Manifest
import android.app.Application
import android.content.Context
import android.os.UserManager
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.testing.WorkManagerTestInitHelper
import androidx.work.workDataOf
import com.sysadmindoc.alarmclock.data.local.AlarmDatabase
import com.sysadmindoc.alarmclock.data.local.entity.AlarmIncidentEvent
import com.sysadmindoc.alarmclock.data.local.entity.ScheduleAuthority
import com.sysadmindoc.alarmclock.data.local.entity.ScheduleAuthorityMeta
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.data.preferences.AppSettings
import com.sysadmindoc.alarmclock.data.preferences.PreferencesManager
import com.sysadmindoc.alarmclock.data.repository.AlarmIncidentRepository
import com.sysadmindoc.alarmclock.data.repository.AlarmRepository
import com.sysadmindoc.alarmclock.data.repository.HolidayRepository
import com.sysadmindoc.alarmclock.data.repository.WeatherRepository
import com.sysadmindoc.alarmclock.directboot.LegacyTerminalOutcome
import com.sysadmindoc.alarmclock.directboot.OutputOccurrenceKey
import com.sysadmindoc.alarmclock.directboot.outputauthority.OutputAuthorizationResult
import com.sysadmindoc.alarmclock.directboot.outputauthority.SharedOutputAuthorityGate
import com.sysadmindoc.alarmclock.domain.AlarmScheduler
import com.sysadmindoc.alarmclock.domain.MainSlotApplier
import com.sysadmindoc.alarmclock.domain.NextAlarmCalculator
import com.sysadmindoc.alarmclock.domain.OwnerWorkIdentity
import com.sysadmindoc.alarmclock.domain.ProductionSchedulingRoute
import com.sysadmindoc.alarmclock.domain.ProductionSchedulingRouteAuthority
import com.sysadmindoc.alarmclock.domain.ScheduleAuthorityOwner
import com.sysadmindoc.alarmclock.domain.ScheduleAuthorityReconciler
import com.sysadmindoc.alarmclock.domain.ScheduleOutcome
import com.sysadmindoc.alarmclock.domain.SupportingWorkType
import com.sysadmindoc.alarmclock.service.AlarmPostDismissController
import com.sysadmindoc.alarmclock.data.local.entity.AlarmEvent
import java.time.DayOfWeek
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit
import javax.inject.Provider

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class Kno244OwnerWorkLifecycleTest {

    private lateinit var context: Context
    private lateinit var db: AlarmDatabase
    private lateinit var alarmRepository: AlarmRepository
    private lateinit var incidentRepository: AlarmIncidentRepository
    private lateinit var preferencesManager: PreferencesManager
    private lateinit var ownerRoute: ProductionSchedulingRouteAuthority

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        val app = context as Application
        shadowOf(app).grantPermissions(
            Manifest.permission.POST_NOTIFICATIONS,
            Manifest.permission.SEND_SMS
        )
        shadowOf(context.getSystemService(UserManager::class.java)).setUserUnlocked(true)
        org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(true)
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        shadowOf(app).clearStartedServices()
        outputAuthorityGateSeam = null
        beforeWatchdogSlotLockBarrierSeam = null

        ownerRoute = mockk<ProductionSchedulingRouteAuthority>(relaxed = true).apply {
            every { isOwnerRouteActive() } returns true
            every { currentRoute } returns ProductionSchedulingRoute.OWNER_EXCLUSIVE
        }

        db = Room.inMemoryDatabaseBuilder(context, AlarmDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        runBlocking {
            db.scheduleAuthorityDao().insertMeta(
                ScheduleAuthorityMeta(id = 1, restoreEpoch = 7L, bootstrapState = "INITIALIZED")
            )
        }
        alarmRepository = AlarmRepository(db, db.alarmDao(), db.alarmGroupDao())
        incidentRepository = AlarmIncidentRepository(db.alarmIncidentEventDao(), context)
        preferencesManager = mockk(relaxed = true)
        coEvery { preferencesManager.getCurrentSettings() } returns AppSettings(repeatMissedAlarms = true)
        every { preferencesManager.getCachedSettings() } returns AppSettings(repeatMissedAlarms = true)
    }

    @After
    fun tearDown() {
        outputAuthorityGateSeam = null
        beforeWatchdogSlotLockBarrierSeam = null
        unmockkAll()
        db.close()
    }

    @Test
    fun red_fireWatchdog_dbReadException_failsClosedWithoutThrowing() = runBlocking {
        val scheduledAt = System.currentTimeMillis() - 120_000L
        val identity = OwnerWorkIdentity(42L, "tok-42", 7L, 3L, SupportingWorkType.FIRE_WATCHDOG)
        val brokenRepo = spyk(alarmRepository)
        coEvery { brokenRepo.getAuthorityByAlarmId(42L) } throws IllegalStateException("simulated DB read error")

        val wp = mockk<WorkerParameters>(relaxed = true)
        every { wp.inputData } returns workDataOf(
            FireWatchdogWorker.KEY_ALARM_ID to 42L,
            FireWatchdogWorker.KEY_SCHEDULED_AT to scheduledAt,
            FireWatchdogWorker.KEY_EXPECTED_GENERATION to 1,
            FireWatchdogWorker.KEY_EXPECTED_RESTORE_EPOCH to 7L,
            OwnerWorkIdentity.KEY_OWNER_WORK to identity.ownerUniqueName()
        )
        val worker = FireWatchdogWorker(
            context = context,
            workerParams = wp,
            alarmRepository = brokenRepo,
            preferencesManager = preferencesManager,
            alarmIncidentRepository = incidentRepository,
            routeAuthority = ownerRoute
        )

        val result = worker.doWork()
        assertEquals(ListenableWorker.Result.success(), result)
        assertTrue(shadowOf(context as Application).nextStartedService == null)
    }

    @Test
    fun red_fireWatchdog_claimAbortedWhenExpiredAfterReserve() = runBlocking {
        val scheduledAt = System.currentTimeMillis() - 120_000L
        val alarm = Alarm(id = 42L, hour = 7, minute = 0, isEnabled = true, generation = 1, revision = 1, nextTriggerTime = scheduledAt)
        db.alarmDao().insert(alarm)
        val auth = ScheduleAuthority(
            alarmId = 42L,
            instanceToken = "tok-42",
            definitionRevision = 1L,
            scheduleRevision = 3L,
            lifecycle = "LIVE",
            desiredOperation = "SET",
            desiredTriggerMillis = scheduledAt,
            reconcileState = "SETTLED",
            restoreEpoch = 7L,
            actionKey = "act-1"
        )
        db.scheduleAuthorityDao().insertAuthority(auth)
        val identity = OwnerWorkIdentity.fromAuthority(auth, SupportingWorkType.FIRE_WATCHDOG)

        val occKey = OutputOccurrenceKey(42L, scheduledAt, 0)
        val gate = mockk<SharedOutputAuthorityGate>(relaxed = true)
        every { gate.isEnabled } returns true
        every { gate.reserveForServiceStart(any(), any(), any()) } answers {
            runBlocking {
                db.scheduleAuthorityDao().insertAuthority(auth.copy(scheduleRevision = 4L))
            }
            OutputAuthorizationResult.Authorized(key = occKey, activeNonce = "nonce-123")
        }
        every { gate.abortClaim(any(), any(), any(), any()) } returns true
        outputAuthorityGateSeam = gate

        val wp = mockk<WorkerParameters>(relaxed = true)
        every { wp.inputData } returns workDataOf(
            FireWatchdogWorker.KEY_ALARM_ID to 42L,
            FireWatchdogWorker.KEY_SCHEDULED_AT to scheduledAt,
            FireWatchdogWorker.KEY_EXPECTED_GENERATION to 1,
            FireWatchdogWorker.KEY_EXPECTED_RESTORE_EPOCH to 7L,
            OwnerWorkIdentity.KEY_OWNER_WORK to identity.ownerUniqueName()
        )
        val worker = FireWatchdogWorker(
            context = context,
            workerParams = wp,
            alarmRepository = alarmRepository,
            preferencesManager = preferencesManager,
            alarmIncidentRepository = incidentRepository,
            routeAuthority = ownerRoute
        )

        val result = worker.doWork()
        assertEquals(ListenableWorker.Result.success(), result)
        assertTrue(shadowOf(context as Application).nextStartedService == null)
        verify(exactly = 1) {
            gate.abortClaim(
                context,
                occKey,
                "nonce-123",
                LegacyTerminalOutcome.REJECTED_NO_OUTPUT
            )
        }
    }

    @Test
    fun red_bootRescheduleWorker_ownerRoute_reconstructsMissingFireWatchdog() = runBlocking {
        val futureTrigger = System.currentTimeMillis() + 3_600_000L
        val alarm = Alarm(id = 42L, hour = 7, minute = 0, isEnabled = true, generation = 2, revision = 1, nextTriggerTime = futureTrigger)
        db.alarmDao().insert(alarm)
        val auth = ScheduleAuthority(
            alarmId = 42L,
            instanceToken = "tok-boot",
            definitionRevision = 1L,
            scheduleRevision = 5L,
            lifecycle = "LIVE",
            desiredOperation = "SET",
            desiredTriggerMillis = futureTrigger,
            reconcileState = "SETTLED",
            restoreEpoch = 7L,
            actionKey = "act-boot"
        )
        db.scheduleAuthorityDao().insertAuthority(auth)

        val owner = ScheduleAuthorityOwner(
            authorityDao = db.scheduleAuthorityDao(),
            mainSlotApplier = object : MainSlotApplier {
                override suspend fun applySlotOperation(authority: ScheduleAuthority): Boolean = true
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
            holidayRepository = mockk<HolidayRepository>(relaxed = true),
            alarmIncidentRepository = incidentRepository,
            weatherRepository = mockk<WeatherRepository>(relaxed = true),
            scheduleAuthorityOwnerProvider = Provider { owner },
            routeAuthority = ownerRoute
        )

        val wp = mockk<WorkerParameters>(relaxed = true)
        every { wp.inputData } returns workDataOf("source_action" to "android.intent.action.BOOT_COMPLETED")
        val bootWorker = BootRescheduleWorker(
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

        // This device has already evaluated its alarms in this zone; without that record the first run evaluates all.
        context.getSharedPreferences("app_prefs", 0).edit().putString("schedule_zone_applied", java.time.ZoneId.systemDefault().id).commit()
        // Pre-unlock fallbacks armed at LOCKED_BOOT: 42's own, a newer generation, and another alarm
        val am = context.getSystemService(Context.ALARM_SERVICE) as android.app.AlarmManager
        fun fallback(id: Long, gen: Int, flag: Int) = com.sysadmindoc.alarmclock.directboot.DirectBootAlarmReceiver.pendingIntent(
            context,
            com.sysadmindoc.alarmclock.directboot.DirectBootAlarmSnapshot(
                alarmId = id, triggerTime = futureTrigger, label = "", timeLabel = "",
                playDefaultSound = true, vibrationEnabled = true, updatedAt = 1L, generation = gen
            ),
            flag or android.app.PendingIntent.FLAG_IMMUTABLE
        )
        fun isArmed(id: Long, gen: Int) = fallback(id, gen, android.app.PendingIntent.FLAG_NO_CREATE) != null
        for ((id, gen) in listOf(42L to 2, 42L to 3, 43L to 1)) {
            am.setExact(
                android.app.AlarmManager.RTC_WAKEUP, futureTrigger,
                fallback(id, gen, android.app.PendingIntent.FLAG_UPDATE_CURRENT)!!
            )
            assertTrue(isArmed(id, gen))
        }

        val res = bootWorker.doWork()
        assertEquals(ListenableWorker.Result.success(), res)

        assertTrue("Accepted Owner boot SET must cancel its own V1 fallback (double ring)", !isArmed(42L, 2))
        assertTrue("Newer generation fallback must survive", isArmed(42L, 3))
        assertTrue("Other alarm fallback must survive", isArmed(43L, 1))

        val expectedName = OwnerWorkIdentity.fromAuthority(auth, SupportingWorkType.FIRE_WATCHDOG).ownerUniqueName()
        val infos = WorkManager.getInstance(context).getWorkInfosForUniqueWork(expectedName).get()
        assertTrue("Expected reconstructed Owner FireWatchdog $expectedName", infos.any { it.state == WorkInfo.State.ENQUEUED })
    }

    @Test
    fun red_alarmSchedulerCancel_ownerRoute_doesNotTagSweepNewB_guardianOrWakeConfirm() = runBlocking {
        val futureTrigger = System.currentTimeMillis() + 3_600_000L
        val alarm = Alarm(id = 42L, hour = 7, minute = 0, isEnabled = true, generation = 1, revision = 1, nextTriggerTime = futureTrigger)
        db.alarmDao().insert(alarm)
        val authA = ScheduleAuthority(
            alarmId = 42L,
            instanceToken = "tok-A",
            definitionRevision = 1L,
            scheduleRevision = 1L,
            lifecycle = "LIVE",
            desiredOperation = "SET",
            desiredTriggerMillis = futureTrigger,
            reconcileState = "SETTLED",
            restoreEpoch = 7L,
            actionKey = "act-A"
        )
        db.scheduleAuthorityDao().insertAuthority(authA)

        val owner = ScheduleAuthorityOwner(
            authorityDao = db.scheduleAuthorityDao(),
            mainSlotApplier = object : MainSlotApplier {
                override suspend fun applySlotOperation(authority: ScheduleAuthority): Boolean = true
            },
            exactPermissionChecker = { true },
            context = context
        )
        val scheduler = AlarmScheduler(
            context = context,
            repository = alarmRepository,
            calculator = NextAlarmCalculator(),
            preferencesManager = preferencesManager,
            holidayRepository = mockk<HolidayRepository>(relaxed = true),
            alarmIncidentRepository = incidentRepository,
            weatherRepository = mockk<WeatherRepository>(relaxed = true),
            scheduleAuthorityOwnerProvider = Provider { owner },
            routeAuthority = ownerRoute
        )

        val wm = WorkManager.getInstance(context)
        val guardianA = OwnerWorkIdentity(42L, "tok-A", 7L, 1L, SupportingWorkType.GUARDIAN).ownerUniqueName()
        val guardianB = OwnerWorkIdentity(42L, "tok-B", 7L, 2L, SupportingWorkType.GUARDIAN).ownerUniqueName()
        val wakeA = OwnerWorkIdentity(42L, "tok-A", 7L, 1L, SupportingWorkType.WAKE_CONFIRM).ownerUniqueName()
        val wakeB = OwnerWorkIdentity(42L, "tok-B", 7L, 2L, SupportingWorkType.WAKE_CONFIRM).ownerUniqueName()

        wm.enqueueUniqueWork(
            guardianA, ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<GuardianWorker>().setInitialDelay(10, TimeUnit.MINUTES).addTag(GuardianWorker.alarmTag(42L)).build()
        ).result.get()
        wm.enqueueUniqueWork(
            guardianB, ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<GuardianWorker>().setInitialDelay(10, TimeUnit.MINUTES).addTag(GuardianWorker.alarmTag(42L)).build()
        ).result.get()
        wm.enqueueUniqueWork(
            wakeA, ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<WakeConfirmWorker>().setInitialDelay(10, TimeUnit.MINUTES).addTag("wake_confirm_42").build()
        ).result.get()
        wm.enqueueUniqueWork(
            wakeB, ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<WakeConfirmWorker>().setInitialDelay(10, TimeUnit.MINUTES).addTag("wake_confirm_42").build()
        ).result.get()

        val cancelled = scheduler.cancelScheduledEntriesSuspending(
            alarmId = 42L,
            includeFollowUpWorkers = true,
            expectedRevision = 1L
        )
        assertTrue(cancelled)

        assertEquals(WorkInfo.State.CANCELLED, wm.getWorkInfosForUniqueWork(guardianA).get().first().state)
        assertEquals(WorkInfo.State.ENQUEUED, wm.getWorkInfosForUniqueWork(guardianB).get().first().state)
        assertEquals(WorkInfo.State.CANCELLED, wm.getWorkInfosForUniqueWork(wakeA).get().first().state)
        assertEquals(WorkInfo.State.ENQUEUED, wm.getWorkInfosForUniqueWork(wakeB).get().first().state)
    }

    @Test
    fun red_guardianWorker_rejectsOwnerWorkOnLegacyRoute() = runBlocking {
        val scheduledAt = 1_700_000_000_000L
        val fireId = AlarmIncidentEvent.fireIdFor(42L, scheduledAt)
        val alarm = Alarm(
            id = 42L, hour = 7, minute = 0, isEnabled = true, generation = 1, revision = 1,
            guardianEnabled = true, guardianPhone = "+15550100", guardianDelaySec = 60
        )
        db.alarmDao().insert(alarm)
        coEvery { preferencesManager.getCurrentSettings() } returns AppSettings(
            activeAlarmId = 42L,
            activeAlarmScheduledAt = scheduledAt,
            activeAlarmFireId = fireId,
            activeAlarmState = "FIRING"
        )

        val ownerWorkName = OwnerWorkIdentity(42L, "tok-42", 7L, 1L, SupportingWorkType.GUARDIAN).ownerUniqueName()
        val wp = mockk<WorkerParameters>(relaxed = true)
        every { wp.inputData } returns workDataOf(
            GuardianWorker.KEY_ALARM_ID to 42L,
            GuardianWorker.KEY_SCHEDULED_AT to scheduledAt,
            GuardianWorker.KEY_ALARM_FIRE_ID to fireId,
            GuardianWorker.KEY_EXPECTED_GENERATION to 1,
            GuardianWorker.KEY_EXPECTED_RESTORE_EPOCH to 7L,
            GuardianWorker.KEY_GUARDIAN_PHONE to "+15550100",
            GuardianWorker.KEY_ALARM_LABEL to "Morning",
            OwnerWorkIdentity.KEY_OWNER_WORK to ownerWorkName
        )
        var smsSent = 0
        val worker = GuardianWorker(
            context = context,
            workerParams = wp,
            alarmRepository = alarmRepository,
            preferencesManager = preferencesManager,
            alarmIncidentRepository = incidentRepository
        ).apply {
            smsSenderOverride = { _, _ -> smsSent++; true }
        }

        val result = worker.doWork()
        assertEquals(ListenableWorker.Result.success(), result)
        assertEquals("Owner work must be rejected on Legacy route", 0, smsSent)
    }

    @Test
    fun ownerRoute_duplicateIgnored_preservesExistingFireWatchdogWork() = runBlocking {
        val alarm = Alarm(id = 42L, hour = 7, minute = 0, isEnabled = true, generation = 1, revision = 1)
        db.alarmDao().insert(alarm)
        val calc = NextAlarmCalculator()
        val futureTrigger = calc.calculate(alarm)
        val auth = ScheduleAuthority(
            alarmId = 42L,
            instanceToken = "tok-dup",
            definitionRevision = 1L,
            scheduleRevision = 3L,
            lifecycle = "LIVE",
            desiredOperation = "SET",
            desiredTriggerMillis = futureTrigger,
            reconcileState = "SETTLED",
            restoreEpoch = 7L,
            actionKey = "act-dup"
        )
        db.scheduleAuthorityDao().insertAuthority(auth)

        val owner = ScheduleAuthorityOwner(
            authorityDao = db.scheduleAuthorityDao(),
            mainSlotApplier = object : MainSlotApplier {
                override suspend fun applySlotOperation(authority: ScheduleAuthority): Boolean = true
            },
            exactPermissionChecker = { true },
            context = context
        )
        val scheduler = AlarmScheduler(
            context = context,
            repository = alarmRepository,
            calculator = calc,
            preferencesManager = preferencesManager,
            holidayRepository = mockk<HolidayRepository>(relaxed = true),
            alarmIncidentRepository = incidentRepository,
            weatherRepository = mockk<WeatherRepository>(relaxed = true),
            scheduleAuthorityOwnerProvider = Provider { owner },
            routeAuthority = ownerRoute
        )

        val expectedIdentity = OwnerWorkIdentity(42L, "tok-dup", 7L, 3L, SupportingWorkType.FIRE_WATCHDOG)
        val expectedName = expectedIdentity.ownerUniqueName()
        val wm = WorkManager.getInstance(context)
        val preExisting = OneTimeWorkRequestBuilder<FireWatchdogWorker>()
            .setInitialDelay(15, TimeUnit.MINUTES)
            .addTag(OwnerWorkIdentity.ownerWorkTag(expectedName))
            .build()
        wm.enqueueUniqueWork(expectedName, ExistingWorkPolicy.REPLACE, preExisting).result.get()

        // The settled SET left its reservation with the OS; without one a duplicate is a failed registration.
        android.app.PendingIntent.getBroadcast(
            context, 42, android.content.Intent(context, com.sysadmindoc.alarmclock.receiver.AlarmReceiver::class.java)
                .setAction("com.sysadmindoc.alarmclock.ALARM_FIRE"), android.app.PendingIntent.FLAG_IMMUTABLE
        )
        // Same desiredTriggerMillis on already-SETTLED authority triggers OwnerResult.DuplicateIgnored
        val outcome = scheduler.schedule(alarm)
        assertTrue("Expected Armed outcome on DuplicateIgnored, got $outcome", outcome is ScheduleOutcome.Armed)

        val infos = wm.getWorkInfosForUniqueWork(expectedName).get()
        assertEquals(1, infos.size)
        assertEquals("DuplicateIgnored must preserve existing Owner FireWatchdog Work ID", preExisting.id, infos.first().id)
        assertEquals(WorkInfo.State.ENQUEUED, infos.first().state)
    }

    @Test
    fun ownerRoute_guardianWorker_liveSendsOnce_staleQuarantineAndDbErrorFailClosed() = runBlocking {
        val scheduledAt = 1_700_000_000_000L
        val fireId = AlarmIncidentEvent.fireIdFor(42L, scheduledAt)
        val alarm = Alarm(
            id = 42L, hour = 7, minute = 0, isEnabled = true, generation = 1, revision = 1,
            guardianEnabled = true, guardianPhone = "+15550100", guardianDelaySec = 60
        )
        db.alarmDao().insert(alarm)
        val liveAuth = ScheduleAuthority(
            alarmId = 42L,
            instanceToken = "tok-guard",
            definitionRevision = 1L,
            scheduleRevision = 2L,
            lifecycle = "LIVE",
            desiredOperation = "SET",
            desiredTriggerMillis = scheduledAt,
            reconcileState = "SETTLED",
            restoreEpoch = 7L,
            actionKey = "act-guard"
        )
        db.scheduleAuthorityDao().insertAuthority(liveAuth)
        coEvery { preferencesManager.getCurrentSettings() } returns AppSettings(
            activeAlarmId = 42L,
            activeAlarmScheduledAt = scheduledAt,
            activeAlarmFireId = fireId,
            activeAlarmState = "FIRING"
        )

        fun buildGuardian(ownerIdentity: OwnerWorkIdentity?, repo: AlarmRepository = alarmRepository, onSms: () -> Unit): GuardianWorker {
            val wp = mockk<WorkerParameters>(relaxed = true)
            val data = androidx.work.Data.Builder()
                .putLong(GuardianWorker.KEY_ALARM_ID, 42L)
                .putLong(GuardianWorker.KEY_SCHEDULED_AT, scheduledAt)
                .putString(GuardianWorker.KEY_ALARM_FIRE_ID, fireId)
                .putInt(GuardianWorker.KEY_EXPECTED_GENERATION, 1)
                .putLong(GuardianWorker.KEY_EXPECTED_RESTORE_EPOCH, 7L)
                .putString(GuardianWorker.KEY_GUARDIAN_PHONE, "+15550100")
                .putString(GuardianWorker.KEY_ALARM_LABEL, "Morning")
                .apply {
                    if (ownerIdentity != null) {
                        putString(OwnerWorkIdentity.KEY_OWNER_WORK, ownerIdentity.ownerUniqueName())
                        putString(OwnerWorkIdentity.KEY_OWNER_INSTANCE_TOKEN, ownerIdentity.instanceToken)
                        putLong(OwnerWorkIdentity.KEY_OWNER_SCHEDULE_REVISION, ownerIdentity.scheduleRevision)
                        putLong(OwnerWorkIdentity.KEY_OWNER_RESTORE_EPOCH, ownerIdentity.restoreEpoch)
                    }
                }
                .build()
            every { wp.inputData } returns data
            return GuardianWorker(
                context = context,
                workerParams = wp,
                alarmRepository = repo,
                preferencesManager = preferencesManager,
                alarmIncidentRepository = incidentRepository,
                routeAuthority = ownerRoute
            ).apply {
                smsSenderOverride = { _, _ -> onSms(); true }
            }
        }

        // 1. Stale revision -> 0 SMS
        var smsCount = 0
        val staleIdentity = OwnerWorkIdentity(42L, "tok-guard", 7L, 1L, SupportingWorkType.GUARDIAN)
        assertEquals(ListenableWorker.Result.success(), buildGuardian(staleIdentity) { smsCount++ }.doWork())
        assertEquals("Stale revision Guardian must not send SMS", 0, smsCount)

        // 2. Missing owner identity on Owner route -> 0 SMS
        assertEquals(ListenableWorker.Result.success(), buildGuardian(null) { smsCount++ }.doWork())
        assertEquals("Unproven Guardian on Owner route must not send SMS", 0, smsCount)

        // 3. DB read exception -> fail-closed, 0 SMS
        val brokenRepo = spyk(alarmRepository)
        coEvery { brokenRepo.getAuthorityByAlarmId(42L) } throws IllegalStateException("DB read error")
        val validIdentity = OwnerWorkIdentity(42L, "tok-guard", 7L, 2L, SupportingWorkType.GUARDIAN)
        assertEquals(ListenableWorker.Result.success(), buildGuardian(validIdentity, brokenRepo) { smsCount++ }.doWork())
        assertEquals("DB exception must fail closed without sending SMS", 0, smsCount)

        // 4. Valid live Owner authority -> sends fake SMS once
        assertEquals(ListenableWorker.Result.success(), buildGuardian(validIdentity) { smsCount++ }.doWork())
        assertEquals("Valid live Owner Guardian must send fake SMS once", 1, smsCount)

        // 5. QUARANTINE authority -> 0 SMS
        db.scheduleAuthorityDao().insertAuthority(liveAuth.copy(lifecycle = "QUARANTINE"))
        assertEquals(ListenableWorker.Result.success(), buildGuardian(validIdentity) { smsCount++ }.doWork())
        assertEquals("QUARANTINE Guardian must not send SMS", 1, smsCount)
    }

    private fun clearWakeConfirmStores() {
        context.createDeviceProtectedStorageContext()
            .getSharedPreferences(WakeConfirmOccurrenceStore.DE_PREFS_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()
        context.getSharedPreferences(WakeConfirmOccurrenceStore.CE_PREFS_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    @Test
    fun ownerRoute_wakeConfirmStore_planEnqueueReuseRecoveryAndScopedCancel() = runBlocking {
        clearWakeConfirmStores()
        val now = System.currentTimeMillis()
        val schedA = now - 60_000L
        val schedB = now - 30_000L
        val fireA = AlarmIncidentEvent.fireIdFor(42L, schedA)
        val fireB = AlarmIncidentEvent.fireIdFor(42L, schedB)
        val alarm = Alarm(
            id = 42L, hour = 7, minute = 0, isEnabled = false, generation = 2, revision = 2,
            wakeConfirmEnabled = true, wakeConfirmDelayMinutes = 5
        )
        db.alarmDao().insert(alarm)
        db.alarmEventDao().insert(AlarmEvent(alarmId = 42L, scheduledTime = schedA, firedAt = schedA, action = "DISMISSED"))
        db.alarmEventDao().insert(AlarmEvent(alarmId = 42L, scheduledTime = schedB, firedAt = schedB, action = "DISMISSED"))

        val ownerA = OwnerWorkIdentity(42L, "tok-A", 7L, 1L, SupportingWorkType.WAKE_CONFIRM)
        val ownerB = OwnerWorkIdentity(42L, "tok-B", 7L, 2L, SupportingWorkType.WAKE_CONFIRM)

        // Authority is now B (one-shot auto-disabled after dismiss)
        db.scheduleAuthorityDao().insertAuthority(
            ScheduleAuthority(
                alarmId = 42L,
                instanceToken = "tok-B",
                definitionRevision = 2L,
                scheduleRevision = 2L,
                lifecycle = "DISABLED",
                desiredOperation = "CANCEL",
                desiredTriggerMillis = 0L,
                reconcileState = "SETTLED",
                restoreEpoch = 7L,
                actionKey = "act-B"
            )
        )

        val commitA = WakeConfirmOccurrenceStore.commitDismissLineage(
            context = context, alarmId = 42L, scheduledAt = schedA, fireId = fireA,
            wakeConfirmEnabled = true, isRecurringSchedule = false, refireCount = 0,
            scheduledDueAtMillis = now + 300_000L, expectedGeneration = 1, restoreEpoch = 7L,
            ownerInstanceToken = ownerA.instanceToken, ownerScheduleRevision = ownerA.scheduleRevision,
            ownerWorkName = ownerA.ownerUniqueName()
        ) as WakeConfirmOccurrenceStore.CommitResult.Committed

        val commitB = WakeConfirmOccurrenceStore.commitDismissLineage(
            context = context, alarmId = 42L, scheduledAt = schedB, fireId = fireB,
            wakeConfirmEnabled = true, isRecurringSchedule = false, refireCount = 0,
            scheduledDueAtMillis = now + 300_000L, expectedGeneration = 2, restoreEpoch = 7L,
            ownerInstanceToken = ownerB.instanceToken, ownerScheduleRevision = ownerB.scheduleRevision,
            ownerWorkName = ownerB.ownerUniqueName()
        ) as WakeConfirmOccurrenceStore.CommitResult.Committed

        // Plan carries Owner unique work name and inputData
        val planB = AlarmPostDismissController.wakeConfirmationPlan(
            alarm = alarm, fireId = fireB, scheduledAt = schedB, refireCount = 0,
            stepToken = commitB.record.stepToken, ownerWorkIdentity = ownerB
        )
        assertEquals(ownerB.ownerUniqueName(), planB.uniqueWorkName)
        assertEquals(ownerB.ownerUniqueName(), planB.inputData.getString(OwnerWorkIdentity.KEY_OWNER_WORK))

        // Recovery under Owner route recovers valid pending B and skips stale A (never rebinding A to B)
        val recovered = WakeConfirmOccurrenceStore.recoverPendingEnqueues(
            context = context,
            alarmRepository = alarmRepository,
            trigger = WakeConfirmOccurrenceStore.RecoveryTrigger.HEALTH_CHECK,
            alarmIncidentRepository = incidentRepository,
            routeAuthority = ownerRoute
        )
        assertEquals(1, recovered.enqueuedCount)

        val wm = WorkManager.getInstance(context)
        val infosB = wm.getWorkInfosForUniqueWork(ownerB.ownerUniqueName()).get()
        assertEquals(1, infosB.size)
        assertEquals(WorkInfo.State.ENQUEUED, infosB.first().state)
        assertTrue(infosB.first().tags.contains(OwnerWorkIdentity.ownerWorkTag(ownerB.ownerUniqueName())))
        assertTrue(wm.getWorkInfosForUniqueWork(ownerA.ownerUniqueName()).get().isEmpty())

        // Reuse check verifies ownerWorkTag
        val reuseRes = WakeConfirmOccurrenceStore.enqueueAndVerifyWakeConfirmWork(
            context = context, alarmId = 42L, scheduledAt = schedB, plan = planB,
            initialDelayMs = 60_000L, policy = ExistingWorkPolicy.KEEP, reuseExistingIfPresent = true
        )
        assertTrue("Expected Reused for matching Owner WakeConfirm work, got $reuseRes", reuseRes is WakeConfirmOccurrenceStore.EnqueueVerificationResult.Reused)

        // Refire B has no Owner extras: origin is B's own live lineage, never A's and never guessed
        fun refireOwner(scheduledAt: Long, refire: Int, id: Long = 42L) =
            WakeConfirmOccurrenceStore.ownerIdentityForRefire(context, id, scheduledAt, refire)
        assertEquals(ownerB, refireOwner(schedB, 1))
        assertEquals(ownerA, refireOwner(schedA, 1))
        assertNull("primary fire must prove origin from its intent", refireOwner(schedB, 0))
        assertNull(refireOwner(schedB, WakeConfirmWorker.MAX_REFIRES + 1))
        assertNull("other occurrence", refireOwner(schedB + 1L, 1))
        assertNull("other alarm", refireOwner(schedB, 1, id = 43L))
        val refireCommit = WakeConfirmOccurrenceStore.commitDismissLineage(
            context = context, alarmId = 42L, scheduledAt = schedB, fireId = fireB,
            wakeConfirmEnabled = true, isRecurringSchedule = false, refireCount = 1,
            scheduledDueAtMillis = now + 600_000L, expectedGeneration = 2, restoreEpoch = 7L,
            ownerInstanceToken = ownerB.instanceToken, ownerScheduleRevision = ownerB.scheduleRevision,
            ownerWorkName = ownerB.ownerUniqueName()
        ) as WakeConfirmOccurrenceStore.CommitResult.Committed
        assertEquals(1, refireCommit.record.highestClaimedRefire)
        assertEquals(ownerB, refireOwner(schedB, 2))

        // Scoped cancel for ownerA leaves ownerB untouched
        val cancelledA = WakeConfirmOccurrenceStore.cancelForOwnerIdentity(context, 42L, ownerA.ownerUniqueName())
        assertEquals(1, cancelledA.size)
        assertEquals(schedA, cancelledA.first().scheduledAt)
        val postCancelState = WakeConfirmOccurrenceStore.inspectDeStorageState(context) as WakeConfirmOccurrenceStore.StorageState.Valid
        val recB = postCancelState.records.first { it.scheduledAt == schedB }
        assertTrue("Cancelling ownerA must not cancel ownerB", !recB.cancelled)
        assertNull("cancelled lineage must not authorize a refire", refireOwner(schedA, 1))
    }

    @Test
    fun ownerRoute_wakeConfirmWorker_validPassesAndStaleReenabledDbErrorLegacyFailClosed() = runBlocking {
        clearWakeConfirmStores()
        val now = System.currentTimeMillis()
        val sched = now - 60_000L
        val fireId = AlarmIncidentEvent.fireIdFor(42L, sched)
        val oneShotAlarm = Alarm(
            id = 42L, hour = 7, minute = 0, isEnabled = false, generation = 1, revision = 1,
            scheduleKind = Alarm.SCHEDULE_KIND_ONE_TIME,
            wakeConfirmEnabled = true, wakeConfirmDelayMinutes = 5
        )
        db.alarmDao().insert(oneShotAlarm)

        val ownerIdentity = OwnerWorkIdentity(42L, "tok-wc", 7L, 2L, SupportingWorkType.WAKE_CONFIRM)
        val validDisabledAuth = ScheduleAuthority(
            alarmId = 42L,
            instanceToken = "tok-wc",
            definitionRevision = 1L,
            scheduleRevision = 2L,
            lifecycle = "DISABLED",
            desiredOperation = "CANCEL",
            desiredTriggerMillis = 0L,
            reconcileState = "SETTLED",
            restoreEpoch = 7L,
            actionKey = "act-wc"
        )
        db.scheduleAuthorityDao().insertAuthority(validDisabledAuth)

        val commit = WakeConfirmOccurrenceStore.commitDismissLineage(
            context = context, alarmId = 42L, scheduledAt = sched, fireId = fireId,
            wakeConfirmEnabled = true, isRecurringSchedule = false, refireCount = 0,
            scheduledDueAtMillis = now - 1_000L, expectedGeneration = 1, restoreEpoch = 7L,
            ownerInstanceToken = ownerIdentity.instanceToken,
            ownerScheduleRevision = ownerIdentity.scheduleRevision,
            ownerWorkName = ownerIdentity.ownerUniqueName()
        ) as WakeConfirmOccurrenceStore.CommitResult.Committed
        WakeConfirmOccurrenceStore.markEnqueueConfirmed(context, 42L, sched, commit.record.stepToken)

        fun buildWakeWorker(
            identity: OwnerWorkIdentity?,
            route: ProductionSchedulingRouteAuthority = ownerRoute,
            repo: AlarmRepository = alarmRepository
        ): WakeConfirmWorker {
            val wp = mockk<WorkerParameters>(relaxed = true)
            val data = androidx.work.Data.Builder()
                .putLong(WakeConfirmWorker.KEY_ALARM_ID, 42L)
                .putLong(WakeConfirmWorker.KEY_SCHEDULED_AT, sched)
                .putString(WakeConfirmWorker.KEY_ALARM_FIRE_ID, fireId)
                .putInt(WakeConfirmWorker.KEY_REFIRE_COUNT, 0)
                .putString(WakeConfirmWorker.KEY_STEP_TOKEN, commit.record.stepToken)
                .apply {
                    if (identity != null) {
                        putString(OwnerWorkIdentity.KEY_OWNER_WORK, identity.ownerUniqueName())
                        putString(OwnerWorkIdentity.KEY_OWNER_INSTANCE_TOKEN, identity.instanceToken)
                        putLong(OwnerWorkIdentity.KEY_OWNER_SCHEDULE_REVISION, identity.scheduleRevision)
                        putLong(OwnerWorkIdentity.KEY_OWNER_RESTORE_EPOCH, identity.restoreEpoch)
                    }
                }
                .build()
            every { wp.inputData } returns data
            return WakeConfirmWorker(
                context = context,
                workerParams = wp,
                alarmRepository = repo,
                preferencesManager = preferencesManager,
                alarmIncidentRepository = incidentRepository,
                routeAuthority = route
            ).apply {
                confirmWaitMsOverride = 10L
                pollIntervalMsOverride = 5L
            }
        }

        val notifManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager

        // 1. Owner work on Legacy route -> rejected, no prompt
        val legacyRoute = ProductionSchedulingRouteAuthority()
        assertEquals(ListenableWorker.Result.success(), buildWakeWorker(ownerIdentity, route = legacyRoute).doWork())
        assertEquals(0, shadowOf(notifManager).allNotifications.size)

        // 2. Stale revision -> rejected, no prompt
        val staleIdentity = OwnerWorkIdentity(42L, "tok-wc", 7L, 1L, SupportingWorkType.WAKE_CONFIRM)
        assertEquals(ListenableWorker.Result.success(), buildWakeWorker(staleIdentity).doWork())
        assertEquals(0, shadowOf(notifManager).allNotifications.size)

        // 3. DB exception -> fail-closed, no prompt
        val brokenRepo = spyk(alarmRepository)
        coEvery { brokenRepo.getAuthorityByAlarmId(42L) } throws IllegalStateException("DB read error")
        assertEquals(ListenableWorker.Result.success(), buildWakeWorker(ownerIdentity, repo = brokenRepo).doWork())
        assertEquals(0, shadowOf(notifManager).allNotifications.size)

        // 4. Re-enabled one-shot B (LIVE) -> rejected, no prompt
        db.scheduleAuthorityDao().insertAuthority(validDisabledAuth.copy(lifecycle = "LIVE", desiredOperation = "SET", desiredTriggerMillis = now + 3_600_000L))
        assertEquals(ListenableWorker.Result.success(), buildWakeWorker(ownerIdentity).doWork())
        assertEquals(0, shadowOf(notifManager).allNotifications.size)

        // 5. Valid disabled one-shot authority + user already confirms during wait -> posts prompt cleanly and completes
        db.scheduleAuthorityDao().insertAuthority(validDisabledAuth)
        WakeConfirmOccurrenceStore.confirmOccurrence(context, 42L, sched)
        // Confirm marks occurrence confirmed; verify a fresh unconfirmed repeating alarm re-armed for next day passes verification
        clearWakeConfirmStores()
        val repeatingAlarm = oneShotAlarm.copy(
            id = 43L, isEnabled = true, scheduleKind = Alarm.SCHEDULE_KIND_REPEATING, repeatDays = DayOfWeek.entries.toSet()
        )
        db.alarmDao().insert(repeatingAlarm)
        val repOwner = OwnerWorkIdentity(43L, "tok-rep", 7L, 4L, SupportingWorkType.WAKE_CONFIRM)
        db.scheduleAuthorityDao().insertAuthority(
            ScheduleAuthority(
                alarmId = 43L,
                instanceToken = "tok-rep",
                definitionRevision = 1L,
                scheduleRevision = 4L,
                lifecycle = "LIVE",
                desiredOperation = "SET",
                desiredTriggerMillis = sched + 86_400_000L,
                reconcileState = "SETTLED",
                restoreEpoch = 7L,
                actionKey = "act-rep"
            )
        )
        val repCommit = WakeConfirmOccurrenceStore.commitDismissLineage(
            context = context, alarmId = 43L, scheduledAt = sched,
            fireId = AlarmIncidentEvent.fireIdFor(43L, sched),
            wakeConfirmEnabled = true, isRecurringSchedule = true, refireCount = 0,
            scheduledDueAtMillis = now - 1_000L, expectedGeneration = 1, restoreEpoch = 7L,
            ownerInstanceToken = repOwner.instanceToken, ownerScheduleRevision = repOwner.scheduleRevision,
            ownerWorkName = repOwner.ownerUniqueName()
        ) as WakeConfirmOccurrenceStore.CommitResult.Committed
        WakeConfirmOccurrenceStore.markEnqueueConfirmed(context, 43L, sched, repCommit.record.stepToken)

        val repWp = mockk<WorkerParameters>(relaxed = true)
        every { repWp.inputData } returns workDataOf(
            WakeConfirmWorker.KEY_ALARM_ID to 43L,
            WakeConfirmWorker.KEY_SCHEDULED_AT to sched,
            WakeConfirmWorker.KEY_ALARM_FIRE_ID to AlarmIncidentEvent.fireIdFor(43L, sched),
            WakeConfirmWorker.KEY_REFIRE_COUNT to 0,
            WakeConfirmWorker.KEY_STEP_TOKEN to repCommit.record.stepToken,
            OwnerWorkIdentity.KEY_OWNER_WORK to repOwner.ownerUniqueName(),
            OwnerWorkIdentity.KEY_OWNER_INSTANCE_TOKEN to repOwner.instanceToken,
            OwnerWorkIdentity.KEY_OWNER_SCHEDULE_REVISION to repOwner.scheduleRevision,
            OwnerWorkIdentity.KEY_OWNER_RESTORE_EPOCH to repOwner.restoreEpoch
        )
        var refireScheduledOrStarted = 0
        val repWorker = WakeConfirmWorker(
            context = context,
            workerParams = repWp,
            alarmRepository = alarmRepository,
            preferencesManager = preferencesManager,
            alarmIncidentRepository = incidentRepository,
            routeAuthority = ownerRoute
        ).apply {
            confirmWaitMsOverride = 10L
            pollIntervalMsOverride = 5L
            testStartForegroundServiceOverride = { refireScheduledOrStarted++ }
        }
        val repRes = repWorker.doWork()
        assertEquals(ListenableWorker.Result.success(), repRes)
        val stateAfter = WakeConfirmOccurrenceStore.inspectDeStorageState(context) as WakeConfirmOccurrenceStore.StorageState.Valid
        val repRecAfter = stateAfter.records.first { it.alarmId == 43L }
        assertEquals("Valid repeating Owner WakeConfirm must advance refire once", 1, repRecAfter.highestClaimedRefire)
    }
}
