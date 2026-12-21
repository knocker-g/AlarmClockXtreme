package com.sysadmindoc.alarmclock.worker

import android.app.AlarmManager
import android.app.Application
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.UserManager
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import androidx.work.workDataOf
import com.squareup.moshi.Moshi
import com.sysadmindoc.alarmclock.AlarmClockApp
import com.sysadmindoc.alarmclock.data.backup.BackupData
import com.sysadmindoc.alarmclock.data.backup.BackupManager
import com.sysadmindoc.alarmclock.data.backup.RecoveryOutcome
import com.sysadmindoc.alarmclock.data.backup.RestoreJournalCoordinator
import com.sysadmindoc.alarmclock.data.backup.toAlarmOrNull
import com.sysadmindoc.alarmclock.data.local.AlarmDatabase
import com.sysadmindoc.alarmclock.data.local.entity.AlarmIncidentEvent
import com.sysadmindoc.alarmclock.data.local.entity.DirectBootOccurrenceReceipt
import com.sysadmindoc.alarmclock.data.local.entity.ScheduleAuthorityMeta
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.data.model.AlarmKind
import com.sysadmindoc.alarmclock.data.model.AlarmOccurrenceId
import com.sysadmindoc.alarmclock.data.preferences.AppSettings
import com.sysadmindoc.alarmclock.data.preferences.PreferencesManager
import com.sysadmindoc.alarmclock.data.repository.AlarmIncidentRepository
import com.sysadmindoc.alarmclock.data.repository.AlarmRepository
import com.sysadmindoc.alarmclock.data.repository.AlarmSessionRepository
import com.sysadmindoc.alarmclock.data.repository.HolidayReconcileCoordinator
import com.sysadmindoc.alarmclock.data.repository.HolidayReconcileResult
import com.sysadmindoc.alarmclock.data.repository.HolidayRepository
import com.sysadmindoc.alarmclock.data.repository.WeatherRepository
import com.sysadmindoc.alarmclock.directboot.CeTakeoverIntakeResult
import com.sysadmindoc.alarmclock.directboot.DeliveryAppendResult
import com.sysadmindoc.alarmclock.directboot.DirectBootCeTakeoverStore
import com.sysadmindoc.alarmclock.directboot.DirectBootDeliveryLedger
import com.sysadmindoc.alarmclock.directboot.DirectBootDeliveryRecord
import com.sysadmindoc.alarmclock.directboot.DirectBootFiredWitnessLedger
import com.sysadmindoc.alarmclock.directboot.DirectBootFiredWitnessRecord
import com.sysadmindoc.alarmclock.directboot.DirectBootLegacyClaimStore
import com.sysadmindoc.alarmclock.directboot.DirectBootUnlockReceiver
import com.sysadmindoc.alarmclock.directboot.LedgerStorageState
import com.sysadmindoc.alarmclock.directboot.LegacyClaimRecord
import com.sysadmindoc.alarmclock.directboot.LegacyClaimSource
import com.sysadmindoc.alarmclock.directboot.LegacyClaimState
import com.sysadmindoc.alarmclock.directboot.LegacyClaimStorageState
import com.sysadmindoc.alarmclock.directboot.LegacyClaimWriteResult
import com.sysadmindoc.alarmclock.directboot.WitnessAppendResult
import com.sysadmindoc.alarmclock.directboot.outputauthority.SharedOutputAuthorityGate
import com.sysadmindoc.alarmclock.domain.AlarmScheduler
import com.sysadmindoc.alarmclock.domain.CanonicalSnoozeArmOutcome
import com.sysadmindoc.alarmclock.domain.CanonicalSnoozeRecoveryAction
import com.sysadmindoc.alarmclock.domain.CanonicalSnoozeRecoverySweepOutcome
import com.sysadmindoc.alarmclock.domain.CanonicalSnoozeScheduleRequest
import com.sysadmindoc.alarmclock.domain.NextAlarmCalculator
import com.sysadmindoc.alarmclock.domain.ProductionSchedulingRouteAuthority
import com.sysadmindoc.alarmclock.domain.QuickAlarmScheduler
import com.sysadmindoc.alarmclock.domain.ScheduleAuthorityOwner
import com.sysadmindoc.alarmclock.domain.ScheduleOutcome
import com.sysadmindoc.alarmclock.domain.projection.UpcomingScheduleReconcileCoordinator
import com.sysadmindoc.alarmclock.domain.session.AlarmSessionInactiveAdapter
import com.sysadmindoc.alarmclock.domain.session.AlarmSessionRuntimeBridge
import com.sysadmindoc.alarmclock.domain.session.AlarmSessionState
import com.sysadmindoc.alarmclock.domain.session.AlarmSessionTransitionEngine
import com.sysadmindoc.alarmclock.domain.session.BridgeSnoozeRequest
import com.sysadmindoc.alarmclock.domain.session.BridgeStartRequest
import com.sysadmindoc.alarmclock.domain.session.BridgeTerminalRequest
import com.sysadmindoc.alarmclock.domain.session.LifoForegroundElectionResult
import com.sysadmindoc.alarmclock.domain.session.OsSnoozeRegistrationProof
import com.sysadmindoc.alarmclock.domain.session.SessionBridgeOutcome
import com.sysadmindoc.alarmclock.domain.session.SessionRuntimeBridgeAuthority
import com.sysadmindoc.alarmclock.domain.session.SessionTransitionOutcome
import com.sysadmindoc.alarmclock.receiver.AlarmReceiver
import com.sysadmindoc.alarmclock.service.AlarmFireDismissContract
import com.sysadmindoc.alarmclock.service.AlarmFullScreenFallback
import com.sysadmindoc.alarmclock.service.AlarmService
import com.sysadmindoc.alarmclock.service.AlarmServiceCallbackPolicy
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.spyk
import java.io.File
import java.io.IOException
import java.time.DayOfWeek
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class Kno166QuickDirectBootHandoffTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var app: Application
    private lateinit var dbFile: File
    private var openDb: AlarmDatabase? = null

    private lateinit var inactiveAuthority: SessionRuntimeBridgeAuthority
    private lateinit var activeAuthority: SessionRuntimeBridgeAuthority

    private val baseWallMs = 1_890_000_000_000L
    private val baseElapsedMs = 200_000_000L
    private val baseBootCount = 21L

    private data class Harness(
        val db: AlarmDatabase,
        val alarmRepo: AlarmRepository,
        val sessionRepo: AlarmSessionRepository,
        val incidentRepo: AlarmIncidentRepository,
        val engine: AlarmSessionTransitionEngine,
        val bridge: AlarmSessionRuntimeBridge,
        val prefs: PreferencesManager,
        val scheduler: AlarmScheduler,
        val quickScheduler: QuickAlarmScheduler
    )

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        app = context.applicationContext as Application
        org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(true)
        shadowOf(context.getSystemService(UserManager::class.java)).setUserUnlocked(true)
        inactiveAuthority = SessionRuntimeBridgeAuthority()
        activeAuthority = SessionRuntimeBridgeAuthority.createTestActiveAuthority()
        dbFile = tempFolder.newFile("kno166_quick_handoff.db")
        (app as? AlarmClockApp)?.onTerminate()
        clearAllStoresAndAlarms()
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration.Builder()
                .setExecutor(SynchronousExecutor())
                .setTaskExecutor(SynchronousExecutor())
                .build()
        )
        ShadowLooper.idleMainLooper()
        drainStartedIntents()
    }

    @After
    fun tearDown() {
        ShadowLooper.idleMainLooper()
        clearAllStoresAndAlarms()
        openDb?.let { if (it.isOpen) it.close() }
        openDb = null
        context.getSystemService(NotificationManager::class.java).cancelAll()
        (app as? AlarmClockApp)?.onTerminate()
        drainStartedIntents()
    }

    private fun clearAllStoresAndAlarms() {
        DirectBootDeliveryLedger.resetSeamsForTesting()
        DirectBootCeTakeoverStore.resetSeamsForTesting()
        DirectBootFiredWitnessLedger.resetSeamsForTesting()
        DirectBootLegacyClaimStore.resetSeamsForTesting()
        DirectBootUnlockReceiver.resetSeamsForTesting()
        QuickBoundedLateOutputStore.resetSeamsForTesting()

        File(context.filesDir, RestoreJournalCoordinator.JOURNAL_FILENAME).delete()
        File(context.filesDir, "${RestoreJournalCoordinator.JOURNAL_FILENAME}.bak").delete()

        val deContext = context.createDeviceProtectedStorageContext()
        deContext.getSharedPreferences(DirectBootDeliveryLedger.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()
        deContext.getSharedPreferences(DirectBootFiredWitnessLedger.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()
        DirectBootLegacyClaimStore.prefs(context).edit().clear().commit()
        context.getSharedPreferences(DirectBootCeTakeoverStore.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()
        context.getSharedPreferences("missed_alarm_state", Context.MODE_PRIVATE)
            .edit().clear().commit()
        context.getSharedPreferences("quick_bounded_late_output_store", Context.MODE_PRIVATE)
            .edit().clear().commit()

        val defaultDb = context.getDatabasePath("alarm_clock.db")
        if (defaultDb.exists()) defaultDb.delete()
        File("${defaultDb.absolutePath}-wal").delete()
        File("${defaultDb.absolutePath}-shm").delete()

        context.getSharedPreferences("app_prefs", Context.MODE_PRIVATE)
            .edit().putBoolean("default_alarm_seeded", true).commit()

        val shadowAm = shadowOf(context.getSystemService(Context.ALARM_SERVICE) as AlarmManager)
        shadowAm.scheduledAlarms.clear()
        @Suppress("DEPRECATION")
        while (shadowAm.peekNextScheduledAlarm() != null) {
            shadowAm.getNextScheduledAlarm()
        }
        AlarmService.activeAlarm.set(null)
        AlarmService.clearUiGuardsForTesting()
        AlarmServiceCallbackPolicy.defaultTracker.resetState()
        AlarmFullScreenFallback.clearForTesting()
        (app as? AlarmClockApp)?.testCanonicalBridgeAuthorityOverride = null

        com.sysadmindoc.alarmclock.receiver.testOnIncidentRecordedCompletion = null
        com.sysadmindoc.alarmclock.receiver.testAlarmRepository = null
        com.sysadmindoc.alarmclock.receiver.testIncidentRepository = null
        com.sysadmindoc.alarmclock.receiver.testIssuedOccurrenceDao = null
        com.sysadmindoc.alarmclock.receiver.outputAuthorityGateSeam = null
        com.sysadmindoc.alarmclock.receiver.roomReceiptCheckerSeam = null
        com.sysadmindoc.alarmclock.receiver.testCanonicalBridgeAuthorityOverride = null

        PreferencesManager.defaultInitialLoadLatch?.complete(Unit)
        PreferencesManager.defaultInitialLoadLatch = null
    }

    private fun openHarness(
        authority: SessionRuntimeBridgeAuthority = activeAuthority,
        bootCountProvider: () -> Long = { baseBootCount },
        calculator: NextAlarmCalculator = mockk<NextAlarmCalculator>(relaxed = true),
        autoSilenceMinutes: Int = 10
    ): Harness {
        openDb?.let { if (it.isOpen) it.close() }
        val db = Room.databaseBuilder(context, AlarmDatabase::class.java, dbFile.absolutePath)
            .allowMainThreadQueries()
            .setJournalMode(androidx.room.RoomDatabase.JournalMode.TRUNCATE)
            .build()
        openDb = db
        val alarmRepo = AlarmRepository(db, db.alarmDao(), db.alarmGroupDao())
        val sessionRepo = AlarmSessionRepository(db.alarmSessionDao())
        val incidentRepo = AlarmIncidentRepository(db.alarmIncidentEventDao(), context)
        val engine = AlarmSessionTransitionEngine(sessionRepo)
        val bridge = AlarmSessionRuntimeBridge(
            authority = authority,
            repository = sessionRepo,
            transitionEngine = engine,
            inactiveAdapter = AlarmSessionInactiveAdapter,
            database = db
        )
        val prefs = mockk<PreferencesManager>(relaxed = true).apply {
            every { isSettingsLoaded } returns true
            every { getCachedSettings() } returns AppSettings(autoSilenceMinutes = autoSilenceMinutes, showAlarmClockIcon = false)
            coEvery { getCurrentSettings() } returns AppSettings(autoSilenceMinutes = autoSilenceMinutes, showAlarmClockIcon = false)
            every { enqueueActiveAlarmUpdate(any(), any(), any()) } answers {
                thirdArg<CompletableDeferred<PreferencesManager.ActiveAlarmUpdateResult>?>()
                    ?.complete(PreferencesManager.ActiveAlarmUpdateResult.COMMITTED)
                true
            }
        }
        val scheduler = AlarmScheduler(
            context = context,
            repository = alarmRepo,
            calculator = calculator,
            preferencesManager = prefs,
            holidayRepository = mockk<HolidayRepository>(relaxed = true),
            alarmIncidentRepository = incidentRepo,
            weatherRepository = mockk<WeatherRepository>(relaxed = true),
            routeAuthority = ProductionSchedulingRouteAuthority()
        )
        val quickScheduler = object : QuickAlarmScheduler(context, alarmRepo) {
            override fun currentBootCount(): Long = bootCountProvider()
        }
        return Harness(
            db = db,
            alarmRepo = alarmRepo,
            sessionRepo = sessionRepo,
            incidentRepo = incidentRepo,
            engine = engine,
            bridge = bridge,
            prefs = prefs,
            scheduler = scheduler,
            quickScheduler = quickScheduler
        )
    }

    private fun buildWorker(
        h: Harness,
        authority: SessionRuntimeBridgeAuthority? = activeAuthority,
        sourceAction: String = Intent.ACTION_BOOT_COMPLETED,
        runAttemptCount: Int = 0,
        nowWallProvider: () -> Long = { baseWallMs },
        nowElapsedProvider: () -> Long = { baseElapsedMs },
        bootCountProvider: () -> Long = { baseBootCount },
        alarmRepoOverride: AlarmRepository? = h.alarmRepo,
        bridgeOverride: AlarmSessionRuntimeBridge? = h.bridge,
        quickSchedulerOverride: QuickAlarmScheduler? = h.quickScheduler,
        holidayReconcileCoordinator: HolidayReconcileCoordinator? = null,
        upcomingCoordinator: UpcomingScheduleReconcileCoordinator? = null,
        restoreJournalCoordinator: RestoreJournalCoordinator? = null,
        preferencesManagerOverride: PreferencesManager? = h.prefs
    ): BootRescheduleWorker {
        val params = mockk<androidx.work.WorkerParameters>(relaxed = true).apply {
            every { inputData } returns workDataOf(
                "source_action" to sourceAction,
                "force_recalculate" to false
            )
            every { this@apply.runAttemptCount } returns runAttemptCount
        }
        return BootRescheduleWorker(
            context = context,
            workerParams = params,
            alarmScheduler = h.scheduler,
            routeAuthority = ProductionSchedulingRouteAuthority(),
            quickAlarmScheduler = quickSchedulerOverride,
            holidayReconcileCoordinator = holidayReconcileCoordinator,
            upcomingCoordinator = upcomingCoordinator,
            alarmRepository = alarmRepoOverride,
            sessionRuntimeBridgeAuthority = authority,
            alarmSessionRepository = h.sessionRepo,
            alarmSessionTransitionEngine = h.engine,
            alarmSessionRuntimeBridge = bridgeOverride,
            scheduleAuthorityOwnerProvider = javax.inject.Provider {
                ScheduleAuthorityOwner(
                    authorityDao = h.db.scheduleAuthorityDao(),
                    mainSlotApplier = mockk(relaxed = true),
                    exactPermissionChecker = { true }
                )
            },
            restoreJournalCoordinator = restoreJournalCoordinator,
            preferencesManager = preferencesManagerOverride
        ).apply {
            canonicalWallClockProvider = nowWallProvider
            canonicalElapsedRealtimeProvider = nowElapsedProvider
            canonicalBootCountProvider = bootCountProvider
        }
    }

    private suspend fun ensureMeta(db: AlarmDatabase, restoreEpoch: Long = 7L) {
        if (db.scheduleAuthorityDao().getMetaById(1) == null) {
            db.scheduleAuthorityDao().insertMeta(
                ScheduleAuthorityMeta(
                    id = 1,
                    restoreEpoch = restoreEpoch,
                    bootstrapState = "INITIALIZED"
                )
            )
        }
    }

    private suspend fun insertQuickAlarm(
        db: AlarmDatabase,
        id: Long,
        triggerEpochMs: Long,
        relativeElapsedMs: Long = 0L,
        quickBootCount: Long = -1L,
        enabled: Boolean = true,
        label: String = "Quick-$id"
    ): Alarm {
        ensureMeta(db)
        val alarm = Alarm(
            id = id,
            hour = 8,
            minute = 0,
            label = label,
            isEnabled = enabled,
            kind = AlarmKind.QUICK.name,
            scheduleKind = Alarm.SCHEDULE_KIND_ONE_TIME,
            quickTriggerEpochMs = triggerEpochMs,
            quickRelativeElapsedMs = relativeElapsedMs,
            quickBootCount = quickBootCount,
            snoozeDurationMinutes = 5,
            maxSnoozeCount = 1
        )
        db.alarmDao().insert(alarm)
        return alarm
    }

    private suspend fun insertNormalAlarm(
        db: AlarmDatabase,
        id: Long,
        nextTriggerTime: Long = baseWallMs + 3_600_000L,
        enabled: Boolean = true,
        label: String = "Normal-$id"
    ): Alarm {
        ensureMeta(db)
        val alarm = Alarm(
            id = id,
            hour = 7,
            minute = 30,
            label = label,
            isEnabled = enabled,
            repeatDays = setOf(DayOfWeek.MONDAY, DayOfWeek.WEDNESDAY),
            scheduleKind = Alarm.SCHEDULE_KIND_REPEATING,
            kind = Alarm.KIND_NORMAL,
            nextTriggerTime = nextTriggerTime,
            generation = 1,
            revision = 1
        )
        db.alarmDao().insert(alarm)
        return alarm
    }

    private fun lookupQuickPi(alarmId: Long): PendingIntent? {
        val intent = Intent(context, AlarmReceiver::class.java)
        return PendingIntent.getBroadcast(
            context,
            (QuickAlarmScheduler.REQUEST_CODE_QUICK_BASE + alarmId).toInt(),
            intent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun lookupNormalPi(alarmId: Long): PendingIntent? {
        val intent = Intent(context, AlarmReceiver::class.java).apply {
            action = "com.sysadmindoc.alarmclock.ALARM_FIRE"
        }
        return PendingIntent.getBroadcast(
            context,
            alarmId.toInt(),
            intent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun drainStartedIntents() {
        val shadowApp = shadowOf(app)
        while (shadowApp.nextStartedActivity != null) {
            // drain
        }
        while (shadowApp.nextStartedService != null) {
            // drain
        }
    }

    // ------------------------------------------------------------------------
    // T01: KNO-165 Residual F31 Recovery Gate Closure
    //  A) Corrupt DE witness defers Quick reconcile/deletion/admission & Normal OS reschedule,
    //     while allowing safe CE work (invalidateAll, holiday.reconcile), returning bounded retry.
    //  B) Missing required canonical dependencies MUST return Result.failure(), never success.
    //  C) Restore Fence (PHASE_PREPARED) defers -> PHASE_COMMITTED + RestoreJournalCoordinator
    //     clears journal and guarantees POST_RESTORE_WORK_NAME re-execution.
    // ------------------------------------------------------------------------
    @Test
    fun t01_f31RecoveryGate_deCeCorruptDefersQuickAndNormal_missingDepsFails_restoreFenceReexecutes() = runBlocking {
        // Part A: Corrupt DE ledger
        val h = openHarness(activeAuthority)
        val lateQuick = insertQuickAlarm(h.db, id = 101L, triggerEpochMs = baseWallMs - 120_000L, quickBootCount = baseBootCount - 1L)
        val expiredQuick = insertQuickAlarm(h.db, id = 102L, triggerEpochMs = baseWallMs - 700_000L, quickBootCount = baseBootCount - 1L)
        val normalAlarm = insertNormalAlarm(h.db, id = 103L, nextTriggerTime = baseWallMs + 3_600_000L)

        // Pre-arm expiredQuick OS PI so we prove corrupt DE does NOT cancel or delete it
        assertTrue(h.quickScheduler.scheduleQuickAlarm(expiredQuick) is ScheduleOutcome.Armed)
        assertNotNull(lookupQuickPi(expiredQuick.id))

        val corruptPayload = "{corrupt-quick-de-ledger"
        val dePrefs = context.createDeviceProtectedStorageContext()
            .getSharedPreferences(DirectBootDeliveryLedger.PREFS_NAME, Context.MODE_PRIVATE)
        dePrefs.edit().putString(DirectBootDeliveryLedger.KEY_DELIVERY_LEDGER_PAYLOAD, corruptPayload).commit()

        val mockHoliday = mockk<HolidayReconcileCoordinator>(relaxed = true).apply {
            every { clockMillis } returns { baseWallMs }
            coEvery { reconcile(any(), any(), any(), any()) } returns HolidayReconcileResult.Success(0, isNoOp = true)
        }
        val mockUpcoming = mockk<UpcomingScheduleReconcileCoordinator>(relaxed = true)

        val workerA = buildWorker(
            h = h,
            holidayReconcileCoordinator = mockHoliday,
            upcomingCoordinator = mockUpcoming
        )
        assertEquals(ListenableWorker.Result.retry(), workerA.doWork())
        val sumA = workerA.lastCanonicalRecoverySummary!!
        assertTrue(sumA.deCeDependentEffectsBlocked)
        assertNull(sumA.quickReport)
        assertNull(sumA.batchResult)
        assertNull(sumA.projectionOutcome)
        assertFalse(sumA.isCleanCompletion)

        // Real OS & DB state preserved (no deletion, no admission, no Normal arming, corrupt DE untouched)
        assertTrue(h.alarmRepo.getById(lateQuick.id)?.isEnabled == true)
        assertNotNull(h.alarmRepo.getById(expiredQuick.id))
        assertNotNull(lookupQuickPi(expiredQuick.id))
        assertNull(lookupNormalPi(normalAlarm.id))
        assertTrue(h.sessionRepo.getNonCompletedSessionsDesc().isEmpty())
        assertEquals(corruptPayload, dePrefs.getString(DirectBootDeliveryLedger.KEY_DELIVERY_LEDGER_PAYLOAD, null))
        coVerify(exactly = 1) { mockUpcoming.invalidateAll(any()) }
        coVerify(exactly = 1) { mockHoliday.reconcile(any(), any(), any(), any()) }

        // Clear corrupt DE for Part B & C
        dePrefs.edit().clear().commit()

        // Part B: Missing required canonical dependency must NEVER return Result.success()
        // and F36/F31 requires aborting BEFORE Steps 2-5 produce side effects.
        val mockQuickMissingDep = mockk<QuickAlarmScheduler>(relaxed = true)
        val mockUpcomingMissingDep = mockk<UpcomingScheduleReconcileCoordinator>(relaxed = true)
        val workerMissingDep = buildWorker(
            h = h,
            alarmRepoOverride = null,
            quickSchedulerOverride = mockQuickMissingDep,
            upcomingCoordinator = mockUpcomingMissingDep
        )
        assertEquals(ListenableWorker.Result.failure(), workerMissingDep.doWork())
        val sumMissing = workerMissingDep.lastCanonicalRecoverySummary!!
        assertFalse(sumMissing.isCleanCompletion)
        assertTrue(sumMissing.missingRequiredDependencies.contains("alarmRepository"))
        assertEquals(
            listOf(BootRescheduleWorker.CanonicalRecoveryStep.STEP_1_CE_DB_RESTORE_GATE),
            sumMissing.executedSteps
        )
        coVerify(exactly = 0) { mockQuickMissingDep.reconcileQuickAlarms(any(), any(), any()) }
        coVerify(exactly = 0) { mockUpcomingMissingDep.invalidateAll(any()) }

        // Part C: Restore Fence deferral -> PHASE_COMMITTED -> checkAndRecover() enqueues POST_RESTORE_WORK_NAME
        val coordinator = RestoreJournalCoordinator(
            context = context,
            database = h.db,
            preferencesManager = h.prefs,
            alarmScheduler = h.scheduler,
            moshi = Moshi.Builder().build(),
            quickAlarmScheduler = h.quickScheduler,
            sessionRuntimeBridgeAuthority = activeAuthority
        ).apply {
            testSessionRuntimeBridgeAuthorityOverride = activeAuthority
        }
        coordinator.prepareTransaction(
            settings = AppSettings(),
            alarms = listOf(normalAlarm, lateQuick),
            groups = emptyList()
        )
        val workerFenced = buildWorker(h = h, restoreJournalCoordinator = coordinator)
        assertEquals(ListenableWorker.Result.success(), workerFenced.doWork())
        assertTrue(workerFenced.lastCanonicalRecoverySummary?.blockedByRestoreFence == true)
        assertFalse(workerFenced.lastCanonicalRecoverySummary!!.isCleanCompletion)
        assertTrue(h.sessionRepo.getNonCompletedSessionsDesc().isEmpty())

        val postRestoreWorkers = mutableListOf<BootRescheduleWorker>()
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration.Builder()
                .setExecutor(SynchronousExecutor())
                .setTaskExecutor(SynchronousExecutor())
                .setWorkerFactory(
                    object : androidx.work.WorkerFactory() {
                        override fun createWorker(
                            appContext: Context,
                            workerClassName: String,
                            workerParameters: androidx.work.WorkerParameters
                        ): ListenableWorker? {
                            if (workerClassName != BootRescheduleWorker::class.java.name) return null
                            return BootRescheduleWorker(
                                context = appContext,
                                workerParams = workerParameters,
                                alarmScheduler = h.scheduler,
                                routeAuthority = ProductionSchedulingRouteAuthority(),
                                quickAlarmScheduler = h.quickScheduler,
                                alarmRepository = h.alarmRepo,
                                sessionRuntimeBridgeAuthority = activeAuthority,
                                alarmSessionRepository = h.sessionRepo,
                                alarmSessionTransitionEngine = h.engine,
                                alarmSessionRuntimeBridge = h.bridge,
                                scheduleAuthorityOwnerProvider = javax.inject.Provider {
                                    ScheduleAuthorityOwner(
                                        authorityDao = h.db.scheduleAuthorityDao(),
                                        mainSlotApplier = mockk(relaxed = true),
                                        exactPermissionChecker = { true }
                                    )
                                },
                                restoreJournalCoordinator = coordinator,
                                preferencesManager = h.prefs
                            ).apply {
                                testCanonicalBridgeAuthorityOverride = activeAuthority
                                canonicalWallClockProvider = { baseWallMs }
                                canonicalElapsedRealtimeProvider = { baseElapsedMs }
                                canonicalBootCountProvider = { baseBootCount }
                                postRestoreWorkers.add(this)
                            }
                        }
                    }
                )
                .build()
        )

        coordinator.markCommitted()
        assertEquals(RecoveryOutcome.RECOVERED_NEW, coordinator.checkAndRecover())
        assertFalse("Journal must be cleared after committed recovery", coordinator.hasUnresolvedJournal())
        assertEquals(
            BootRescheduleWorker.PostRestoreEnqueueOutcome.Enqueued,
            coordinator.lastPostRestoreEnqueueOutcome
        )

        val workInfos = withTimeout(5_000L) {
            var latest: List<WorkInfo>
            while (true) {
                latest = WorkManager.getInstance(context)
                    .getWorkInfosForUniqueWork(BootRescheduleWorker.POST_RESTORE_WORK_NAME)
                    .get(5, TimeUnit.SECONDS)
                if (latest.any { it.state.isFinished } &&
                    postRestoreWorkers.lastOrNull()?.lastCanonicalRecoverySummary != null
                ) {
                    break
                }
                delay(10)
            }
            latest
        }
        assertTrue("POST_RESTORE_WORK_NAME must be enqueued after committed restore", workInfos.isNotEmpty())
        assertTrue(
            "Expected POST_RESTORE_WORK_NAME to finish SUCCEEDED, got states=${workInfos.map { it.state }}",
            workInfos.any { it.state == WorkInfo.State.SUCCEEDED }
        )
        assertTrue("POST_RESTORE_WORK_NAME must actually construct and run BootRescheduleWorker", postRestoreWorkers.isNotEmpty())
        val sumPost = postRestoreWorkers.last().lastCanonicalRecoverySummary!!
        assertEquals(BootRescheduleWorker.ACTION_RESTORE_FINALIZED, sumPost.sourceAction)
        assertTrue(sumPost.isCleanCompletion)
        assertEquals(1, sumPost.quickBoundedLateAdmittedCount)
        assertEquals(1, h.sessionRepo.getNonCompletedSessionsDesc().size)
    }

    // ------------------------------------------------------------------------
    // T02: Future Quick Alarms (Cross-Boot RTC_WAKEUP & Same-Boot ELAPSED_REALTIME_WAKEUP)
    // ------------------------------------------------------------------------
    @Test
    @Suppress("DEPRECATION")
    fun t02_futureQuick_crossBootRtcAndSameBootElapsed_reRegisteredInAlarmManager() = runBlocking {
        val h = openHarness(activeAuthority)
        val crossBootTargetMs = baseWallMs + 900_000L
        val sameBootElapsedMs = baseElapsedMs + 1_200_000L

        val crossBootQuick = insertQuickAlarm(
            db = h.db,
            id = 201L,
            triggerEpochMs = crossBootTargetMs,
            relativeElapsedMs = baseElapsedMs + 900_000L,
            quickBootCount = baseBootCount - 1L
        )
        val sameBootQuick = insertQuickAlarm(
            db = h.db,
            id = 202L,
            triggerEpochMs = baseWallMs + 1_200_000L,
            relativeElapsedMs = sameBootElapsedMs,
            quickBootCount = baseBootCount
        )

        val worker = buildWorker(h = h)
        assertEquals(ListenableWorker.Result.success(), worker.doWork())

        val summary = worker.lastCanonicalRecoverySummary!!
        assertTrue(summary.isCleanCompletion)
        val armedIds = summary.quickReport!!.armedFutureAlarms.map { it.id }.toSet()
        assertEquals(setOf(crossBootQuick.id, sameBootQuick.id), armedIds)
        assertTrue(h.sessionRepo.getNonCompletedSessionsDesc().isEmpty())

        val piCross = lookupQuickPi(crossBootQuick.id)
        val piSame = lookupQuickPi(sameBootQuick.id)
        assertNotNull(piCross)
        assertNotNull(piSame)

        val shadowAm = shadowOf(context.getSystemService(Context.ALARM_SERVICE) as AlarmManager)
        val scheduledCross = shadowAm.scheduledAlarms.firstOrNull { it.operation == piCross }
        val scheduledSame = shadowAm.scheduledAlarms.firstOrNull { it.operation == piSame }
        assertNotNull("Cross-boot Quick alarm must be registered in AlarmManager", scheduledCross)
        assertNotNull("Same-boot Quick alarm must be registered in AlarmManager", scheduledSame)
        assertEquals(AlarmManager.RTC_WAKEUP, scheduledCross!!.type)
        assertEquals(crossBootTargetMs, scheduledCross.triggerAtTime)
        assertEquals(AlarmManager.ELAPSED_REALTIME_WAKEUP, scheduledSame!!.type)
        assertEquals(sameBootElapsedMs, scheduledSame.triggerAtTime)
    }

    // ------------------------------------------------------------------------
    // T03: <= 10 min Bounded-Late Quick Recovery -> Session Admission Exactly-Once + LIFO Owner
    // ------------------------------------------------------------------------
    @Test
    @Suppress("DEPRECATION")
    fun t03_boundedLateQuick_within10Min_admitsSessionOnceElectsLifoDisablesQuickAndCancelsPi() = runBlocking {
        val h = openHarness(activeAuthority)
        val triggerEpoch = baseWallMs - 240_000L // 4 minutes late
        val quick = insertQuickAlarm(
            db = h.db,
            id = 301L,
            triggerEpochMs = triggerEpoch,
            relativeElapsedMs = baseElapsedMs - 240_000L,
            quickBootCount = baseBootCount - 1L
        )
        // Pre-arm OS PI to prove admission cancels lingering OS slot
        assertTrue(h.quickScheduler.scheduleQuickAlarm(quick) is ScheduleOutcome.Armed)
        assertNotNull(lookupQuickPi(quick.id))

        val worker1 = buildWorker(h = h)
        assertEquals(ListenableWorker.Result.success(), worker1.doWork())

        val summary1 = worker1.lastCanonicalRecoverySummary!!
        assertTrue(summary1.isCleanCompletion)
        assertEquals(1, summary1.quickBoundedLateEligibleCount)
        assertEquals(1, summary1.quickBoundedLateAdmittedCount)
        assertEquals(0, summary1.quickDuplicateSuppressedCount)

        // Verify real canonical session + tombstone + LIFO owner
        val sessions = h.sessionRepo.getNonCompletedSessionsDesc()
        assertEquals(1, sessions.size)
        val session = sessions.single()
        assertEquals(quick.id, session.alarmId)
        assertEquals(Alarm.KIND_QUICK, session.originKind)
        assertEquals(Alarm.SCHEDULE_KIND_ONE_TIME, session.originScheduleKind)
        assertEquals(AlarmSessionState.FIRING.name, session.sessionState)
        assertEquals(triggerEpoch, session.canonicalBaseTriggerMs)

        val occKey = AlarmOccurrenceId.fromAlarm(quick, triggerEpoch).key
        val tombstone = h.sessionRepo.getTombstoneByAdmissionKey("admission_${quick.id}_$occKey")
        assertNotNull("Admission tombstone must be persisted", tombstone)
        assertEquals(session.sessionId, tombstone!!.sessionId)

        val lifo = summary1.lifoElectionResult as? LifoForegroundElectionResult.ForegroundOwner
        assertNotNull("Quick FIRING session must be elected LIFO ForegroundOwner, was ${summary1.lifoElectionResult}", lifo)
        assertEquals(session.sessionId, lifo!!.session.sessionId)

        // Verify Quick DB disabled & OS PI cancelled
        val updatedQuick = h.alarmRepo.getById(quick.id)!!
        assertFalse(updatedQuick.isEnabled)
        assertEquals(0L, updatedQuick.nextTriggerTime)
        assertNull("Quick OS PendingIntent must be cancelled after session admission", lookupQuickPi(quick.id))
        val shadowAm = shadowOf(context.getSystemService(Context.ALARM_SERVICE) as AlarmManager)
        // P3-G: bounded-late Quick recovery schedules 1 ACTION_WAKE_CHECK_REFIRE exact alarm
        // for the admitted canonical session (and no duplicate Quick pre-boot alarm).
        val scheduledRefires = shadowAm.scheduledAlarms.filter { s ->
            shadowOf(s.operation).savedIntent?.action ==
                com.sysadmindoc.alarmclock.service.AlarmService.ACTION_WAKE_CHECK_REFIRE
        }
        assertEquals(
            "Expected 1 bounded-late Quick ACTION_WAKE_CHECK_REFIRE exact alarm, got: " +
                shadowAm.scheduledAlarms.map { s ->
                    val spi = shadowOf(s.operation)
                    "type=${s.type}@${s.triggerAtTime},rc=${spi.requestCode},action=${spi.savedIntent?.action},cls=${spi.savedIntent?.component?.className}"
                },
            1,
            scheduledRefires.size
        )
        assertEquals(
            session.sessionId,
            shadowOf(scheduledRefires.single().operation).savedIntent
                ?.getStringExtra(com.sysadmindoc.alarmclock.service.AlarmFireDismissContract.EXTRA_CANONICAL_SESSION_ID)
        )

        // Second recovery run must NOT duplicate session or re-schedule output
        val worker2 = buildWorker(h = h)
        assertEquals(ListenableWorker.Result.success(), worker2.doWork())
        val summary2 = worker2.lastCanonicalRecoverySummary!!
        assertEquals(0, summary2.quickBoundedLateAdmittedCount)
        assertEquals(0, summary2.quickBoundedLateOutputScheduledCount)
        assertEquals(1, h.sessionRepo.getNonCompletedSessionsDesc().size)
    }

    // ------------------------------------------------------------------------
    // T04: > 10 min Expired Quick -> Cancels OS PI & Deletes DB Row when DE/CE healthy;
    //      Preserved when DE/CE corrupt
    // ------------------------------------------------------------------------
    @Test
    @Suppress("DEPRECATION")
    fun t04_expiredQuick_over10Min_cancelsPiAndDeletesDbWhenHealthy_preservedWhenDeCorrupt() = runBlocking {
        val h = openHarness(activeAuthority)
        val deContext = context.createDeviceProtectedStorageContext()
        val expiredTrigger = baseWallMs - 660_000L // 11 minutes late

        // Healthy case: expired Quick + matching DE witness
        val expiredHealthy = insertQuickAlarm(
            db = h.db,
            id = 401L,
            triggerEpochMs = expiredTrigger,
            quickBootCount = baseBootCount - 1L
        )
        assertTrue(h.quickScheduler.scheduleQuickAlarm(expiredHealthy) is ScheduleOutcome.Armed)
        val piHealthy = lookupQuickPi(expiredHealthy.id)
        assertNotNull(piHealthy)

        val deRecord = DirectBootDeliveryRecord.createQuick(
            alarmId = expiredHealthy.id,
            triggerTime = expiredTrigger,
            deliveredAt = expiredTrigger + 200L,
            provenance = "DIRECT_BOOT",
            restoreEpoch = 7L
        )
        assertTrue(DirectBootDeliveryLedger.appendRecord(deContext, deRecord) is DeliveryAppendResult.Appended)

        val workerHealthy = buildWorker(h = h)
        assertEquals(ListenableWorker.Result.success(), workerHealthy.doWork())

        val sumHealthy = workerHealthy.lastCanonicalRecoverySummary!!
        assertTrue(sumHealthy.isCleanCompletion)
        assertEquals(listOf(expiredHealthy.id), sumHealthy.quickReport!!.expiredAlarms.map { it.id })
        assertEquals(0, sumHealthy.quickBoundedLateAdmittedCount)
        assertEquals(1, sumHealthy.quickDeRecordsRetiredCount)
        assertNull("Expired Quick alarm must be deleted from DB when DE/CE healthy", h.alarmRepo.getById(expiredHealthy.id))
        assertNull("Expired Quick OS PI must be cancelled", lookupQuickPi(expiredHealthy.id))
        assertTrue(h.sessionRepo.getNonCompletedSessionsDesc().isEmpty())

        val receipt = h.db.directBootOccurrenceReceiptDao().findByOccurrenceKey("quick_401_trig_$expiredTrigger")
        assertNotNull(receipt)
        assertEquals("QUICK_DELIVERED", receipt!!.recordType)
        assertEquals("CONSUMED_DELIVERED_QUICK", receipt.consumerOutcome)
        assertTrue(DirectBootDeliveryLedger.readUnacknowledgedRecords(deContext) is LedgerStorageState.ValidEmpty)

        // Corrupt DE case: expired Quick must NOT be deleted or cancelled
        val expiredCorruptTrigger = baseWallMs - 720_000L
        val expiredCorrupt = insertQuickAlarm(
            db = h.db,
            id = 402L,
            triggerEpochMs = expiredCorruptTrigger,
            quickBootCount = baseBootCount - 1L
        )
        assertTrue(h.quickScheduler.scheduleQuickAlarm(expiredCorrupt) is ScheduleOutcome.Armed)
        assertNotNull(lookupQuickPi(expiredCorrupt.id))

        deContext.getSharedPreferences(DirectBootDeliveryLedger.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(DirectBootDeliveryLedger.KEY_DELIVERY_LEDGER_PAYLOAD, "{corrupt-expiry-test").commit()

        val workerCorrupt = buildWorker(h = h)
        assertEquals(ListenableWorker.Result.retry(), workerCorrupt.doWork())
        assertTrue(workerCorrupt.lastCanonicalRecoverySummary!!.deCeDependentEffectsBlocked)
        assertNotNull("Expired Quick DB row MUST NOT be deleted while DE is corrupt", h.alarmRepo.getById(expiredCorrupt.id))
        assertNotNull("Expired Quick OS PI MUST NOT be cancelled while DE is corrupt", lookupQuickPi(expiredCorrupt.id))
    }

    // ------------------------------------------------------------------------
    // T05: Exact KIND_QUICK DE Delivery Witness Suppresses Duplicate Admission,
    //      Writes Room 38 Receipt, and Retires ONLY that Quick Record (Normal Preserved)
    // ------------------------------------------------------------------------
    @Test
    fun t05_quickDeDeliveryWitness_suppressesAdmission_writesReceipt_retiresOnlyQuickPreservingNormal() = runBlocking {
        val h = openHarness(activeAuthority)
        val deContext = context.createDeviceProtectedStorageContext()
        val quickTrigger = baseWallMs - 120_000L
        val normalTrigger = baseWallMs + 3_600_000L

        val quick = insertQuickAlarm(
            db = h.db,
            id = 501L,
            triggerEpochMs = quickTrigger,
            quickBootCount = baseBootCount - 1L
        )
        // Normal alarm with same DB id isn't possible, so use Normal id 502L in DE ledger
        insertNormalAlarm(db = h.db, id = 502L, nextTriggerTime = normalTrigger)

        assertTrue(h.quickScheduler.scheduleQuickAlarm(quick) is ScheduleOutcome.Armed)
        assertNotNull(lookupQuickPi(quick.id))

        val quickDe = DirectBootDeliveryRecord.createQuick(
            alarmId = quick.id,
            triggerTime = quickTrigger,
            deliveredAt = quickTrigger + 1_000L,
            provenance = "DIRECT_BOOT",
            restoreEpoch = 7L
        )
        val normalDe = DirectBootDeliveryRecord.createNormal(
            alarmId = 502L,
            triggerTime = normalTrigger,
            deliveredAt = baseWallMs - 10_000L,
            generation = 1,
            instanceToken = "tok-keep-normal-502",
            provenance = "DIRECT_BOOT",
            restoreEpoch = 7L
        )
        assertTrue(DirectBootDeliveryLedger.appendRecord(deContext, quickDe) is DeliveryAppendResult.Appended)
        assertTrue(DirectBootDeliveryLedger.appendRecord(deContext, normalDe) is DeliveryAppendResult.Appended)

        // Verify DirectBootDeliveryLedger still exposes zero bulk clear APIs (L16 invariant)
        val bulkClearNames = setOf("clear", "resetForTesting", "clearDeliveryLedger")
        val forbiddenMethods = DirectBootDeliveryLedger::class.java.declaredMethods
            .filter { it.name in bulkClearNames }
        assertTrue("DirectBootDeliveryLedger must not add bulk clear APIs: $forbiddenMethods", forbiddenMethods.isEmpty())

        val worker = buildWorker(h = h)
        assertEquals(ListenableWorker.Result.success(), worker.doWork())

        val sum = worker.lastCanonicalRecoverySummary!!
        assertTrue(sum.isCleanCompletion)
        assertEquals(1, sum.quickBoundedLateEligibleCount)
        assertEquals(0, sum.quickBoundedLateAdmittedCount)
        assertEquals(1, sum.quickDuplicateSuppressedCount)
        assertEquals(1, sum.quickDeRecordsRetiredCount)

        // 0 duplicate sessions admitted
        assertTrue(h.sessionRepo.getNonCompletedSessionsDesc().isEmpty())
        assertFalse(h.alarmRepo.getById(quick.id)!!.isEnabled)
        assertNull(lookupQuickPi(quick.id))

        // Room 38 receipt committed
        val receipt = h.db.directBootOccurrenceReceiptDao().findByOccurrenceKey("quick_501_trig_$quickTrigger")
        assertNotNull(receipt)
        assertEquals("QUICK_DELIVERED", receipt!!.recordType)
        assertEquals("CONSUMED_DELIVERED_QUICK", receipt.consumerOutcome)
        assertEquals(quickDe.recordId, receipt.sourceRecordId)

        // Only KIND_QUICK DE record was retired; KIND_NORMAL DE record remains untouched
        val postLedger = DirectBootDeliveryLedger.readUnacknowledgedRecords(deContext)
        assertTrue("Normal DE record must be preserved after Quick DE retirement", postLedger is LedgerStorageState.ValidWithRecords)
        val remaining = (postLedger as LedgerStorageState.ValidWithRecords).records
        assertEquals(listOf(normalDe.recordId), remaining.map { it.recordId })
    }

    // ------------------------------------------------------------------------
    // T06: NORMAL-only Takeover, Fired Witness, Legacy Claim, & KIND_NORMAL Ledger Record
    //      Do NOT Suppress Quick Bounded-Late Admission or Quick AlarmReceiver Delivery Check
    // ------------------------------------------------------------------------
    @Test
    fun t06_normalOnlyTakeoverWitnessClaim_doNotSuppressQuickRecoveryOrReceiver() = runBlocking {
        val h = openHarness(activeAuthority)
        val deContext = context.createDeviceProtectedStorageContext()
        val ceContext = context.applicationContext
        val sharedAlarmId = 601L
        val sharedTrigger = baseWallMs - 180_000L

        val quick = insertQuickAlarm(
            db = h.db,
            id = sharedAlarmId,
            triggerEpochMs = sharedTrigger,
            quickBootCount = baseBootCount - 1L
        )

        // Populate all NORMAL/legacy evidence stores with the exact same alarmId & triggerTime
        val normalDeliveryForSameId = DirectBootDeliveryRecord.createNormal(
            alarmId = sharedAlarmId,
            triggerTime = sharedTrigger,
            deliveredAt = sharedTrigger + 500L,
            generation = 1,
            instanceToken = "norm-tok-601",
            provenance = "DIRECT_BOOT",
            restoreEpoch = 7L
        )
        assertTrue(DirectBootDeliveryLedger.appendRecord(deContext, normalDeliveryForSameId) is DeliveryAppendResult.Appended)

        val ceTakeoverRes = DirectBootCeTakeoverStore.recordDelivered(
            ceContext = ceContext,
            deliveryRecord = normalDeliveryForSameId,
            recordedAtEpochMs = baseWallMs - 60_000L
        )
        assertTrue("Expected NORMAL CE takeover record stored, got $ceTakeoverRes", ceTakeoverRes is CeTakeoverIntakeResult.RecordedConfirmed)

        val firedWitness = DirectBootFiredWitnessRecord.createNormal(
            alarmId = sharedAlarmId,
            triggerTime = sharedTrigger,
            generation = 1,
            instanceToken = "norm-tok-601",
            restoreEpoch = 7L,
            deliveryMode = DirectBootFiredWitnessRecord.MODE_SOUND_AND_VIBRATION,
            deliveryOutcome = DirectBootFiredWitnessRecord.OUTCOME_OUTPUT_START_ACCEPTED,
            observedAtEpochMs = sharedTrigger + 300L
        )
        assertTrue(DirectBootFiredWitnessLedger.reserveWitnessSlot(deContext, firedWitness) is WitnessAppendResult.Appended)

        val legacyClaim = LegacyClaimRecord(
            alarmId = sharedAlarmId,
            scheduledAt = sharedTrigger,
            refireCount = 0,
            source = LegacyClaimSource.ALARM_RECEIVER,
            claimNonce = "nonce-601",
            processSessionToken = "proc-601",
            bootCount = baseBootCount,
            state = LegacyClaimState.CLAIMED_RECEIVER
        )
        assertTrue(DirectBootLegacyClaimStore.writeInitialClaim(deContext, legacyClaim) is LegacyClaimWriteResult.Committed)

        // Direct receiver-level check: NORMAL evidence for same alarmId/triggerTime must block KIND_NORMAL,
        // NOT KIND_QUICK!
        assertTrue(AlarmReceiver.isOccurrenceDeliveredByDirectBoot(context, sharedAlarmId, sharedTrigger, Alarm.KIND_NORMAL))
        assertFalse(AlarmReceiver.isOccurrenceDeliveredByDirectBoot(context, sharedAlarmId, sharedTrigger, Alarm.KIND_QUICK))

        // Remove the KIND_NORMAL record from DirectBootDeliveryLedger (simulating it already moved to CE takeover store)
        // while keeping CE Takeover, Fired Witness, and Legacy Claim populated for (601L, sharedTrigger).
        deContext.getSharedPreferences(DirectBootDeliveryLedger.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()

        val worker = buildWorker(h = h)
        assertEquals(ListenableWorker.Result.success(), worker.doWork())

        val sum = worker.lastCanonicalRecoverySummary!!
        assertTrue(sum.isCleanCompletion)
        assertEquals(1, sum.quickBoundedLateEligibleCount)
        assertEquals(1, sum.quickBoundedLateAdmittedCount)
        assertEquals(0, sum.quickDuplicateSuppressedCount)

        val sessions = h.sessionRepo.getNonCompletedSessionsDesc()
        assertEquals(1, sessions.size)
        assertEquals(quick.id, sessions.single().alarmId)
        assertEquals(Alarm.KIND_QUICK, sessions.single().originKind)
    }

    // ------------------------------------------------------------------------
    // T07: Quick Trigger -> Session Exactly-Once, DE->CE Interruption Recovery,
    //      and DE commitSeam Fail-Closed Retry
    // ------------------------------------------------------------------------
    @Test
    fun t07_quickExactlyOnce_deToCeInterruptionRecovery_and_commitSeamFailClosed() = runBlocking {
        val h = openHarness(activeAuthority)
        val deContext = context.createDeviceProtectedStorageContext()

        // Part A: Quick trigger already admitted into canonical Session -> exactly-once suppression
        val trigger701 = baseWallMs - 60_000L
        val quick701 = insertQuickAlarm(
            db = h.db,
            id = 701L,
            triggerEpochMs = trigger701,
            quickBootCount = baseBootCount - 1L
        )
        val firstStart = h.bridge.onStart(
            BridgeStartRequest(
                alarm = quick701,
                settings = AppSettings(),
                effectiveNormalAutoSilenceMinutes = null,
                fireId = AlarmIncidentEvent.fireIdFor(quick701.id, trigger701),
                canonicalBaseTriggerMs = trigger701,
                scheduledTargetEpochMs = trigger701,
                nowWallClockMs = trigger701,
                elapsedRealtimeMs = baseElapsedMs - 60_000L,
                bootCount = baseBootCount
            )
        ) as SessionBridgeOutcome.CanonicalResult
        assertTrue(firstStart.outcome is SessionTransitionOutcome.Success)

        val duplicateStart = h.bridge.onStart(
            BridgeStartRequest(
                alarm = quick701,
                settings = AppSettings(),
                effectiveNormalAutoSilenceMinutes = null,
                fireId = AlarmIncidentEvent.fireIdFor(quick701.id, trigger701),
                canonicalBaseTriggerMs = trigger701,
                scheduledTargetEpochMs = trigger701,
                nowWallClockMs = baseWallMs,
                elapsedRealtimeMs = baseElapsedMs,
                bootCount = baseBootCount
            )
        )
        assertTrue(
            "Second admission for same Quick occurrence must be suppressed, got $duplicateStart",
            duplicateStart is SessionBridgeOutcome.DuplicateOccurrenceExisting ||
                (duplicateStart as? SessionBridgeOutcome.CanonicalResult)?.outcome is SessionTransitionOutcome.DuplicateAdmissionRejected
        )

        // Part B: DE->CE interruption after Room receipt commit -> re-execution idempotently finishes DE retire
        val trigger702 = baseWallMs - 90_000L
        val quick702 = insertQuickAlarm(
            db = h.db,
            id = 702L,
            triggerEpochMs = trigger702,
            quickBootCount = baseBootCount - 1L
        )
        val quickDe702 = DirectBootDeliveryRecord.createQuick(
            alarmId = quick702.id,
            triggerTime = trigger702,
            deliveredAt = trigger702 + 200L,
            provenance = "DIRECT_BOOT",
            restoreEpoch = 7L
        )
        assertTrue(DirectBootDeliveryLedger.appendRecord(deContext, quickDe702) is DeliveryAppendResult.Appended)

        DirectBootUnlockReceiver.quickPreDeRetireHookSeam = {
            throw RuntimeException("simulated-crash-between-ce-receipt-and-de-retire")
        }

        val workerInterrupted = buildWorker(h = h, runAttemptCount = 0)
        assertEquals(ListenableWorker.Result.retry(), workerInterrupted.doWork())
        val sumInterrupted = workerInterrupted.lastCanonicalRecoverySummary!!
        assertEquals(1, sumInterrupted.quickBoundedLateFailedCount)
        assertEquals(0, sumInterrupted.quickBoundedLateAdmittedCount)
        assertFalse(sumInterrupted.isCleanCompletion)

        // Room receipt committed, DE record still unretired, Quick still pending, still only 1 session (701)
        assertNotNull(h.db.directBootOccurrenceReceiptDao().findByOccurrenceKey("quick_702_trig_$trigger702"))
        assertTrue(DirectBootDeliveryLedger.readUnacknowledgedRecords(deContext) is LedgerStorageState.ValidWithRecords)
        assertTrue(h.alarmRepo.getById(quick702.id)!!.isEnabled)
        assertEquals(1, h.sessionRepo.getNonCompletedSessionsDesc().size)

        // Re-execute cleanly (or with DE commitSeam failing first, then succeeding)
        DirectBootUnlockReceiver.quickPreDeRetireHookSeam = null
        DirectBootDeliveryLedger.commitSeam = { _, _ -> false }
        val workerCommitFail = buildWorker(h = h, runAttemptCount = 1)
        assertEquals(ListenableWorker.Result.retry(), workerCommitFail.doWork())
        assertTrue(DirectBootDeliveryLedger.readUnacknowledgedRecords(deContext) is LedgerStorageState.ValidWithRecords)

        DirectBootDeliveryLedger.resetSeamsForTesting()
        val workerRecovered = buildWorker(h = h, runAttemptCount = 2)
        assertEquals(ListenableWorker.Result.success(), workerRecovered.doWork())
        val sumRecovered = workerRecovered.lastCanonicalRecoverySummary!!
        assertTrue(sumRecovered.isCleanCompletion)
        assertEquals(1, sumRecovered.quickDuplicateSuppressedCount)
        assertEquals(1, sumRecovered.quickDeRecordsRetiredCount)
        assertEquals(0, sumRecovered.quickBoundedLateAdmittedCount)
        assertTrue(DirectBootDeliveryLedger.readUnacknowledgedRecords(deContext) is LedgerStorageState.ValidEmpty)
        assertEquals(1, h.db.directBootOccurrenceReceiptDao().findByAlarmId(quick702.id).size)
        assertEquals(1, h.sessionRepo.getNonCompletedSessionsDesc().size)
    }

    // ------------------------------------------------------------------------
    // T08: Corrupt & UnsupportedSchema DE Ledger Fail-Closed in BootRescheduleWorker & AlarmReceiver
    // ------------------------------------------------------------------------
    @Test
    fun t08_corruptAndUnsupportedSchemaDeLedger_failClosedEverywhere() = runBlocking {
        val h = openHarness(activeAuthority)
        val dePrefs = context.createDeviceProtectedStorageContext()
            .getSharedPreferences(DirectBootDeliveryLedger.PREFS_NAME, Context.MODE_PRIVATE)
        val quick = insertQuickAlarm(
            db = h.db,
            id = 801L,
            triggerEpochMs = baseWallMs - 30_000L,
            quickBootCount = baseBootCount - 1L
        )

        val unsupportedPayload = """{"schemaVersion":99,"records":[]}"""
        dePrefs.edit().putString(DirectBootDeliveryLedger.KEY_DELIVERY_LEDGER_PAYLOAD, unsupportedPayload).commit()

        assertTrue(
            "UnsupportedSchema must fail-closed as delivered in AlarmReceiver",
            AlarmReceiver.isOccurrenceDeliveredByDirectBoot(context, quick.id, quick.quickTriggerEpochMs, Alarm.KIND_QUICK)
        )
        assertFalse(
            "UnsupportedSchema must reject claimLegacyDelivery fail-closed",
            AlarmReceiver.claimLegacyDelivery(context, quick.id, quick.quickTriggerEpochMs, Alarm.KIND_QUICK)
        )
        assertEquals(unsupportedPayload, dePrefs.getString(DirectBootDeliveryLedger.KEY_DELIVERY_LEDGER_PAYLOAD, null))

        val workerUnsupported = buildWorker(h = h)
        assertEquals(ListenableWorker.Result.retry(), workerUnsupported.doWork())
        assertTrue(workerUnsupported.lastCanonicalRecoverySummary!!.deCeDependentEffectsBlocked)
        assertEquals(unsupportedPayload, dePrefs.getString(DirectBootDeliveryLedger.KEY_DELIVERY_LEDGER_PAYLOAD, null))
        assertTrue(h.sessionRepo.getNonCompletedSessionsDesc().isEmpty())
    }

    // ------------------------------------------------------------------------
    // T09: 10-Min Quick Pending Expiry vs Active Session 5h Absolute / OD5 Cross-Boot
    // ------------------------------------------------------------------------
    @Test
    fun t09_quick10MinContract_vs_sessionOd5And5hAbsoluteTimeout_strictlySeparated() = runBlocking {
        // KNO-40 P2: autoSilenceMinutes = 0 disables Auto-end for admitted Quick sessions while 5h Absolute Timeout & Quick 10m pending expiry still apply
        val h = openHarness(activeAuthority, autoSilenceMinutes = 0)
        val trigger901 = baseWallMs - 120_000L
        insertQuickAlarm(
            db = h.db,
            id = 901L,
            triggerEpochMs = trigger901,
            relativeElapsedMs = baseElapsedMs - 120_000L,
            quickBootCount = baseBootCount - 1L
        )

        // Admit quick901 into canonical FIRING session at baseWallMs
        val workerAdmit = buildWorker(h = h)
        assertEquals(ListenableWorker.Result.success(), workerAdmit.doWork())
        val admittedSession = h.sessionRepo.getNonCompletedSessionsDesc().single()
        assertEquals(AlarmSessionState.FIRING.name, admittedSession.sessionState)
        assertEquals(baseWallMs + 18_000_000L, admittedSession.absoluteDeadlineEpochMs)

        // Un-admitted quick902 that is 10m + 1ms past trigger expires via Quick's 10m pending rule
        val laterWall15m = baseWallMs + 15 * 60_000L
        val laterElapsed15m = baseElapsedMs + 15 * 60_000L
        val pending902Trigger = laterWall15m - (QuickAlarmScheduler.BOUNDED_LATE_RECOVERY_WINDOW_MS + 1L)
        val pending902 = insertQuickAlarm(
            db = h.db,
            id = 902L,
            triggerEpochMs = pending902Trigger,
            relativeElapsedMs = laterElapsed15m - (QuickAlarmScheduler.BOUNDED_LATE_RECOVERY_WINDOW_MS + 1L),
            quickBootCount = baseBootCount
        )
        assertTrue(h.quickScheduler.scheduleQuickAlarm(pending902) is ScheduleOutcome.Armed)

        // Same boot + 15 minutes (> 10 min Quick pending window, < 5h Session absolute deadline):
        // Pending quick902 expires under Quick 10m rule, while already-admitted quick901 session stays FIRING!
        val workerAfter15mSameBoot = buildWorker(
            h = h,
            nowWallProvider = { laterWall15m },
            nowElapsedProvider = { laterElapsed15m },
            bootCountProvider = { baseBootCount }
        )
        assertEquals(ListenableWorker.Result.success(), workerAfter15mSameBoot.doWork())

        assertNull("Un-admitted pending Quick at >10m must expire and delete", h.alarmRepo.getById(pending902.id))
        assertNull(lookupQuickPi(pending902.id))
        val sessionAfter15m = h.sessionRepo.getSessionById(admittedSession.sessionId)!!
        assertEquals(
            "Admitted Quick session must NOT use Quick 10m pending expiry",
            AlarmSessionState.FIRING.name,
            sessionAfter15m.sessionState
        )
        assertNull(sessionAfter15m.terminalReason)

        // Same boot > 5 hours -> KNO-163 terminates Quick session with ABSOLUTE_TIMEOUT
        val after5hWall = admittedSession.absoluteDeadlineEpochMs + 1_000L
        val after5hElapsed = admittedSession.createdElapsedRealtimeMs + 18_001_000L
        val workerAfter5h = buildWorker(
            h = h,
            nowWallProvider = { after5hWall },
            nowElapsedProvider = { after5hElapsed },
            bootCountProvider = { baseBootCount }
        )
        assertEquals(ListenableWorker.Result.success(), workerAfter5h.doWork())
        val terminated5h = h.sessionRepo.getSessionById(admittedSession.sessionId)!!
        assertEquals(AlarmSessionState.COMPLETED.name, terminated5h.sessionState)
        assertEquals("ABSOLUTE_TIMEOUT", terminated5h.terminalReason)

        // Cross-boot check (OD5): admit another Quick session, then reboot (bootCount increments) ->
        // Session terminates via OD5 CROSS_BOOT_UNCERTAIN_TIME (NOT ABSOLUTE_TIMEOUT)
        val trigger903 = after5hWall - 60_000L
        insertQuickAlarm(
            db = h.db,
            id = 903L,
            triggerEpochMs = trigger903,
            relativeElapsedMs = after5hElapsed - 60_000L,
            quickBootCount = baseBootCount
        )
        val workerAdmit903 = buildWorker(
            h = h,
            nowWallProvider = { after5hWall },
            nowElapsedProvider = { after5hElapsed },
            bootCountProvider = { baseBootCount }
        )
        assertEquals(ListenableWorker.Result.success(), workerAdmit903.doWork())
        val session903 = h.sessionRepo.getNonCompletedSessionsDesc().single()

        val nextBoot = baseBootCount + 1L
        val workerReboot = buildWorker(
            h = h,
            nowWallProvider = { after5hWall + 120_000L },
            nowElapsedProvider = { 50_000L },
            bootCountProvider = { nextBoot },
            quickSchedulerOverride = object : QuickAlarmScheduler(context, h.alarmRepo) {
                override fun currentBootCount(): Long = nextBoot
            }
        )
        assertEquals(ListenableWorker.Result.success(), workerReboot.doWork())
        val rebooted903 = h.sessionRepo.getSessionById(session903.sessionId)!!
        assertEquals(AlarmSessionState.COMPLETED.name, rebooted903.sessionState)
        assertEquals("CROSS_BOOT_UNCERTAIN_TIME", rebooted903.terminalReason)
    }

    // ------------------------------------------------------------------------
    // T10: Backup & Restore Exclusion for Quick Alarms
    // ------------------------------------------------------------------------
    @Test
    @Suppress("DEPRECATION")
    fun t10_backupAndRestore_excludesQuickFromExportAndWarning_andIsolatesTransientQuick() = runBlocking {
        val h = openHarness(activeAuthority)
        val normalAlarm = insertNormalAlarm(
            db = h.db,
            id = 1001L,
            nextTriggerTime = baseWallMs + 3_600_000L,
            label = "Keep Normal"
        ).copy(guardianPhone = "+15550001111")
        h.alarmRepo.save(normalAlarm)

        val quickAlarm = insertQuickAlarm(
            db = h.db,
            id = 1002L,
            triggerEpochMs = baseWallMs + 600_000L,
            quickBootCount = baseBootCount,
            label = "Exclude Quick"
        ).copy(guardianPhone = "+15559998888", nfcTagId = "quick-nfc-secret")
        h.alarmRepo.save(quickAlarm)

        val moshi = Moshi.Builder().build()
        val coordinator = RestoreJournalCoordinator(
            context = context,
            database = h.db,
            preferencesManager = h.prefs,
            alarmScheduler = h.scheduler,
            moshi = moshi,
            quickAlarmScheduler = h.quickScheduler,
            sessionRuntimeBridgeAuthority = activeAuthority
        )
        val backupManager = BackupManager(
            context = context,
            repository = h.alarmRepo,
            preferencesManager = h.prefs,
            scheduler = h.scheduler,
            restoreJournalCoordinator = coordinator,
            database = h.db
        )

        val exportedJson = backupManager.export()
        val parsedBackup = moshi.adapter(BackupData::class.java).fromJson(exportedJson)!!
        assertEquals(1, parsedBackup.alarms.size)
        assertEquals("Keep Normal", parsedBackup.alarms.single().label)
        assertEquals(Alarm.KIND_NORMAL, parsedBackup.alarms.single().toAlarmOrNull()!!.kind)

        // Export warning must evaluate only Normal alarms (not Quick alarm's NFC tag)
        val warning = backupManager.inspectExportWarning()
        assertFalse(warning.categories.contains("NFC or barcode challenge values"))

        // RestoreJournalCoordinator isolates & cleans up old/transient Quick PIs without disturbing Normal
        val oldQuick = insertQuickAlarm(
            db = h.db,
            id = 1003L,
            triggerEpochMs = baseWallMs + 900_000L,
            quickBootCount = baseBootCount
        )
        assertTrue(h.quickScheduler.scheduleQuickAlarm(oldQuick) is ScheduleOutcome.Armed)
        assertNotNull(lookupQuickPi(oldQuick.id))

        coordinator.prepareTransaction(
            settings = AppSettings(),
            alarms = listOf(normalAlarm, oldQuick),
            groups = emptyList()
        )
        coordinator.markCommitted()

        // Delete oldQuick from DB as restore commit replaces alarms with backup (which had only Normal)
        h.alarmRepo.delete(oldQuick)

        assertEquals(RecoveryOutcome.RECOVERED_NEW, coordinator.checkAndRecover())
        assertNull("Old Quick OS PI must be cancelled during restore recovery", lookupQuickPi(oldQuick.id))
        assertNotNull("Normal alarm must survive restore recovery", h.alarmRepo.getById(normalAlarm.id))
    }

    // ------------------------------------------------------------------------
    // T11: QuickReconcileReport.boundedLateRecoveries is Eligibility, NOT Admission Success
    // ------------------------------------------------------------------------
    @Test
    fun t11_quickBoundedLateEligibility_notTreatedAsSuccessWhenBridgeRejects() = runBlocking {
        val h = openHarness(activeAuthority)
        val quick = insertQuickAlarm(
            db = h.db,
            id = 1101L,
            triggerEpochMs = baseWallMs - 120_000L,
            quickBootCount = baseBootCount - 1L
        )
        assertTrue(h.quickScheduler.scheduleQuickAlarm(quick) is ScheduleOutcome.Armed)

        val failingBridge = spyk(h.bridge).apply {
            coEvery { onStart(any()) } returns SessionBridgeOutcome.FailClosedRejected(
                "SIMULATED_START_REJECTED"
            )
        }

        val workerRetry = buildWorker(h = h, runAttemptCount = 0, bridgeOverride = failingBridge)
        assertEquals(ListenableWorker.Result.retry(), workerRetry.doWork())

        val sum = workerRetry.lastCanonicalRecoverySummary!!
        assertEquals(1, sum.quickBoundedLateEligibleCount)
        assertEquals(0, sum.quickBoundedLateAdmittedCount)
        assertEquals(1, sum.quickBoundedLateFailedCount)
        assertFalse(sum.isCleanCompletion)
        assertTrue("Quick must stay enabled for retry when admission fails", h.alarmRepo.getById(quick.id)!!.isEnabled)
        assertTrue(h.sessionRepo.getNonCompletedSessionsDesc().isEmpty())

        val workerMaxAttempt = buildWorker(h = h, runAttemptCount = 3, bridgeOverride = failingBridge)
        assertEquals(ListenableWorker.Result.failure(), workerMaxAttempt.doWork())
        assertNotEquals(ListenableWorker.Result.success(), workerMaxAttempt.lastCanonicalRecoverySummary!!.workerResult)
    }

    // ------------------------------------------------------------------------
    // T12: Production OFF / LEGACY_ONLY & V2 DEFAULT_DENY -> Zero Canonical Writes
    // ------------------------------------------------------------------------
    @Test
    fun t12_productionOffLegacyOnly_andV2DefaultDeny_preservesLegacyWithZeroCanonicalWrites() = runBlocking {
        val h = openHarness(inactiveAuthority)
        val legacyNowWall = System.currentTimeMillis()
        val futureQuick = insertQuickAlarm(
            db = h.db,
            id = 1201L,
            triggerEpochMs = legacyNowWall + 600_000L,
            quickBootCount = baseBootCount - 1L
        )
        val lateQuick = insertQuickAlarm(
            db = h.db,
            id = 1202L,
            triggerEpochMs = legacyNowWall - 120_000L,
            quickBootCount = baseBootCount - 1L
        )
        val expiredQuick = insertQuickAlarm(
            db = h.db,
            id = 1203L,
            triggerEpochMs = legacyNowWall - 700_000L,
            quickBootCount = baseBootCount - 1L
        )
        assertTrue(h.quickScheduler.scheduleQuickAlarm(expiredQuick) is ScheduleOutcome.Armed)

        val worker = buildWorker(h = h, authority = inactiveAuthority)
        assertEquals(ListenableWorker.Result.success(), worker.doWork())

        // Legacy path does not emit CanonicalRecoverySummary or touch canonical Session tables
        assertNull(worker.lastCanonicalRecoverySummary)
        assertTrue(h.sessionRepo.getNonCompletedSessionsDesc().isEmpty())
        assertTrue(h.db.directBootOccurrenceReceiptDao().findByAlarmId(lateQuick.id).isEmpty())

        // Legacy QuickScheduler still handled future re-arm and expired cleanup
        assertNotNull(lookupQuickPi(futureQuick.id))
        assertNull(h.alarmRepo.getById(expiredQuick.id))
        assertNull(lookupQuickPi(expiredQuick.id))
    }

    // ------------------------------------------------------------------------
    // T13: F33 + Phase 4 Delivery Provenance — Distinguish Pre-Output Legacy Claim
    //      from OUTPUT_OBSERVED Across AlarmReceiver, AlarmService, & BootRescheduleWorker
    // ------------------------------------------------------------------------
    @Test
    fun t13_f33LegacyDeliveryClaim_fgsStartFails_usesFallbackWithAuthorityGateAndSuppressesDuplicateOutputAndAdmissionOnObserved() = runBlocking {
        val h = openHarness(activeAuthority)
        shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val deContext = context.createDeviceProtectedStorageContext()

        // Part A: Pre-output claim (START_REQUESTED / PROVENANCE_LEGACY_DELIVERY) has NOT produced output ->
        // AlarmReceiver & BootRescheduleWorker still admit bounded-late Quick 1300 without fake QUICK_DELIVERED proof.
        val trigger1300 = baseWallMs - 150_000L
        val quick1300 = insertQuickAlarm(
            db = h.db,
            id = 1300L,
            triggerEpochMs = trigger1300,
            quickBootCount = baseBootCount - 1L
        )
        assertTrue(
            DirectBootLegacyClaimStore.writeInitialClaim(
                deContext,
                LegacyClaimRecord(
                    alarmId = quick1300.id,
                    scheduledAt = trigger1300,
                    refireCount = 0,
                    source = LegacyClaimSource.ALARM_RECEIVER,
                    claimNonce = "pre-output-nonce-1300",
                    processSessionToken = "proc-t13-pre",
                    bootCount = baseBootCount,
                    state = LegacyClaimState.START_REQUESTED
                )
            ) is LegacyClaimWriteResult.Committed
        )
        assertTrue(
            DirectBootDeliveryLedger.appendRecord(
                deContext,
                DirectBootDeliveryRecord.createQuick(
                    alarmId = quick1300.id,
                    triggerTime = trigger1300,
                    deliveredAt = trigger1300 + 25L,
                    provenance = DirectBootDeliveryRecord.PROVENANCE_LEGACY_DELIVERY
                )
            ) is DeliveryAppendResult.Appended
        )
        assertFalse(
            "Pre-output Legacy Claim must NOT block AlarmReceiver KIND_QUICK check",
            AlarmReceiver.isOccurrenceDeliveredByDirectBoot(context, quick1300.id, trigger1300, Alarm.KIND_QUICK)
        )
        val workerPreOutput = buildWorker(h = h)
        assertEquals(ListenableWorker.Result.success(), workerPreOutput.doWork())
        val sumPre = workerPreOutput.lastCanonicalRecoverySummary!!
        assertEquals(1, sumPre.quickBoundedLateAdmittedCount)
        assertEquals(0, sumPre.quickDuplicateSuppressedCount)
        assertEquals(0, sumPre.quickDeRecordsRetiredCount)
        assertEquals(1, h.sessionRepo.getNonCompletedSessionsDesc().count { it.alarmId == quick1300.id })

        // Part B: FGS start failure posts fallback notification via SharedOutputAuthorityGate (OUTPUT_OBSERVED) ->
        // PROVENANCE_LEGACY_DELIVERY still never creates a fake QUICK_DELIVERED Room receipt, AND OUTPUT_OBSERVED
        // blocks duplicate broadcast, duplicate AlarmService output, and duplicate BootRescheduleWorker Session admission.
        val trigger1301 = baseWallMs - 120_000L
        val quick1301 = insertQuickAlarm(
            db = h.db,
            id = 1301L,
            triggerEpochMs = trigger1301,
            quickBootCount = baseBootCount - 1L
        )

        val gate = SharedOutputAuthorityGate(
            bootCount = baseBootCount,
            processSessionToken = "proc-t13"
        ).apply { isEnabled = true }

        com.sysadmindoc.alarmclock.receiver.testCanonicalBridgeAuthorityOverride = activeAuthority
        com.sysadmindoc.alarmclock.receiver.testAlarmRepository = h.alarmRepo
        com.sysadmindoc.alarmclock.receiver.testIncidentRepository = h.incidentRepo
        com.sysadmindoc.alarmclock.receiver.testIssuedOccurrenceDao = h.db.issuedOccurrenceDao()
        com.sysadmindoc.alarmclock.receiver.outputAuthorityGateSeam = gate

        val latch = CountDownLatch(1)
        com.sysadmindoc.alarmclock.receiver.testOnIncidentRecordedCompletion = {
            latch.countDown()
        }

        val spyContext = spyk(context) {
            every { applicationContext } returns context.applicationContext
            every { startForegroundService(any()) } throws IllegalStateException("Background start restricted")
        }
        val fireIntent = Intent(context, AlarmReceiver::class.java).apply {
            putExtra(AlarmScheduler.EXTRA_ALARM_ID, quick1301.id)
            putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, trigger1301)
            putExtra(AlarmScheduler.EXTRA_QUICK_ALARM, true)
            putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, AlarmIncidentEvent.fireIdFor(quick1301.id, trigger1301))
        }

        AlarmReceiver().onReceive(spyContext, fireIntent)
        assertTrue("Fallback incident recording timed out", latch.await(5, TimeUnit.SECONDS))
        ShadowLooper.idleMainLooper()

        val incidents = h.incidentRepo.getRecent(20)
        assertTrue(
            incidents.any {
                it.alarmId == quick1301.id &&
                    it.type == AlarmIncidentEvent.TYPE_NOTIFICATION &&
                    it.status == AlarmIncidentEvent.STATUS_SUCCEEDED &&
                    it.reasonCode == "ALARM_NOTIFICATION_POSTED"
            }
        )
        val claimState = DirectBootLegacyClaimStore.inspectStorageState(deContext)
        assertTrue(claimState is LegacyClaimStorageState.ValidWithRecords)
        val claimRec = (claimState as LegacyClaimStorageState.ValidWithRecords).records
            .firstOrNull { it.alarmId == quick1301.id && it.scheduledAt == trigger1301 }
        assertNotNull(claimRec)
        assertEquals(LegacyClaimState.OUTPUT_OBSERVED, claimRec!!.state)

        // DE record written by AlarmReceiver remains tagged PROVENANCE_LEGACY_DELIVERY and NEVER
        // creates a fake QUICK_DELIVERED Room receipt.
        val ledgerState = DirectBootDeliveryLedger.readUnacknowledgedRecords(deContext) as LedgerStorageState.ValidWithRecords
        val legacyRec = ledgerState.records.single { it.alarmId == quick1301.id }
        assertEquals(DirectBootDeliveryRecord.PROVENANCE_LEGACY_DELIVERY, legacyRec.provenance)
        assertTrue(h.db.directBootOccurrenceReceiptDao().findByAlarmId(quick1301.id).isEmpty())
        assertEquals(
            DirectBootUnlockReceiver.QuickDeWitnessSettlementResult.NoMatchingWitness,
            DirectBootUnlockReceiver.settleQuickDeliveryWitnessWithRoomReceipt(
                deContext = deContext,
                database = h.db,
                alarmId = quick1301.id,
                triggerTime = trigger1301,
                nowWallClockMs = baseWallMs
            )
        )

        // OUTPUT_OBSERVED must block duplicate AlarmReceiver broadcast
        assertTrue(
            "OUTPUT_OBSERVED must suppress duplicate AlarmReceiver KIND_QUICK broadcast",
            AlarmReceiver.isOccurrenceDeliveredByDirectBoot(context, quick1301.id, trigger1301, Alarm.KIND_QUICK)
        )
        val dupReceiverCtx = spyk(context) {
            every { applicationContext } returns context.applicationContext
            every { startForegroundService(any()) } returns mockk()
        }
        AlarmReceiver().onReceive(dupReceiverCtx, fireIntent)
        io.mockk.verify(exactly = 0) { dupReceiverCtx.startForegroundService(any()) }

        // OUTPUT_OBSERVED must block duplicate AlarmService start & admission
        val svcCtrl = Robolectric.buildService(AlarmService::class.java).create()
        val svc = svcCtrl.get()
        try {
            svc.repository = h.alarmRepo
            svc.preferencesManager = h.prefs
            svc.alarmScheduler = h.scheduler
            svc.alarmIncidentRepository = h.incidentRepo
            svc.eventRepository = mockk(relaxed = true)
            svc.webhookService = mockk(relaxed = true)
            svc.wearNextAlarmBridge = mockk(relaxed = true)
            svc.testClockAndBootProvider = { Triple(baseWallMs, baseElapsedMs, baseBootCount) }
            svc.testCanonicalBridgeProvider = { h.bridge }

            val startLatch = CompletableDeferred<Unit>()
            svc.testStartAlarmCompletionLatch = startLatch
            svc.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(
                    context = context,
                    alarmId = quick1301.id,
                    scheduledAt = trigger1301,
                    fireId = AlarmIncidentEvent.fireIdFor(quick1301.id, trigger1301),
                    isQuickAlarm = true
                ),
                0,
                1
            )
            withTimeout(5_000L) {
                while (!startLatch.isCompleted) {
                    ShadowLooper.idleMainLooper()
                    delay(10)
                }
            }
            ShadowLooper.idleMainLooper()
            assertTrue(
                h.incidentRepo.getRecent(30).any {
                    it.alarmId == quick1301.id &&
                        it.status == AlarmIncidentEvent.STATUS_SKIPPED &&
                        it.reasonCode == "DUPLICATE_QUICK_OUTPUT_OBSERVED"
                }
            )
            assertTrue(h.sessionRepo.getNonCompletedSessionsDesc().none { it.alarmId == quick1301.id })
        } finally {
            svcCtrl.destroy()
        }

        // OUTPUT_OBSERVED must suppress duplicate BootRescheduleWorker Session admission and clean up Quick
        val workerObserved = buildWorker(h = h)
        assertEquals(ListenableWorker.Result.success(), workerObserved.doWork())
        val sumObserved = workerObserved.lastCanonicalRecoverySummary!!
        assertEquals(0, sumObserved.quickBoundedLateAdmittedCount)
        assertEquals(1, sumObserved.quickDuplicateSuppressedCount)
        assertEquals(0, sumObserved.quickDeRecordsRetiredCount)
        assertTrue(h.sessionRepo.getNonCompletedSessionsDesc().none { it.alarmId == quick1301.id })
        assertFalse(h.alarmRepo.getById(quick1301.id)!!.isEnabled)

        // Part C: LegacyClaimState.UNKNOWN fails closed across Receiver, Service, and Recovery
        val trigger1302 = baseWallMs - 90_000L
        val quick1302 = insertQuickAlarm(
            db = h.db,
            id = 1302L,
            triggerEpochMs = trigger1302,
            quickBootCount = baseBootCount - 1L
        )
        assertTrue(
            DirectBootLegacyClaimStore.writeInitialClaim(
                deContext,
                LegacyClaimRecord(
                    alarmId = quick1302.id,
                    scheduledAt = trigger1302,
                    refireCount = 0,
                    source = LegacyClaimSource.ALARM_RECEIVER,
                    claimNonce = "nonce-1302-init",
                    processSessionToken = "proc-t13-unk",
                    bootCount = baseBootCount,
                    state = LegacyClaimState.START_REQUESTED
                )
            ) is LegacyClaimWriteResult.Committed
        )
        assertTrue(
            DirectBootLegacyClaimStore.transition(
                context = deContext,
                key = com.sysadmindoc.alarmclock.directboot.OutputOccurrenceKey(quick1302.id, trigger1302, 0),
                expectedFrom = LegacyClaimState.START_REQUESTED,
                toState = LegacyClaimState.UNKNOWN,
                expectedNonce = "nonce-1302-init",
                newNonce = "nonce-1302-unk",
                processSessionToken = "proc-t13-unk",
                bootCount = baseBootCount
            ) is LegacyClaimWriteResult.Committed
        )
        assertTrue(
            AlarmReceiver.isOccurrenceDeliveredByDirectBoot(context, quick1302.id, trigger1302, Alarm.KIND_QUICK)
        )
        val workerUnknown = buildWorker(h = h)
        assertEquals(ListenableWorker.Result.retry(), workerUnknown.doWork())
        assertEquals(0, workerUnknown.lastCanonicalRecoverySummary!!.quickBoundedLateAdmittedCount)
        assertEquals(1, workerUnknown.lastCanonicalRecoverySummary!!.quickBoundedLateFailedCount)
        assertTrue(h.sessionRepo.getNonCompletedSessionsDesc().none { it.alarmId == quick1302.id })
    }

    // ------------------------------------------------------------------------
    // T14: F33 Pre-Retirement DE Payload Verification & Post-DE-Retirement CE Suppression
    //      Across BootRescheduleWorker, AlarmReceiver, and AlarmService
    // ------------------------------------------------------------------------
    @Test
    fun t14_f33PreRetirementPayloadMismatchFailsClosed_andPostRetirementCeReceiptSuppressesReceiverAndService() = runBlocking {
        val h = openHarness(activeAuthority)
        shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val deContext = context.createDeviceProtectedStorageContext()
        val dePrefs = deContext.getSharedPreferences(DirectBootDeliveryLedger.PREFS_NAME, Context.MODE_PRIVATE)

        // Part A1: Mutating live DE payload fields that preserve valid recordId (deliveredAt/provenance)
        // keeps ledger ValidWithRecords and fails closed on payload/receipt mismatch before DE retirement
        val trigger1401 = baseWallMs - 120_000L
        insertQuickAlarm(db = h.db, id = 1401L, triggerEpochMs = trigger1401, quickBootCount = baseBootCount - 1L)
        val de1401 = DirectBootDeliveryRecord.createQuick(
            alarmId = 1401L,
            triggerTime = trigger1401,
            deliveredAt = trigger1401 + 100L,
            provenance = "DIRECT_BOOT",
            restoreEpoch = 7L
        )
        assertTrue(DirectBootDeliveryLedger.appendRecord(deContext, de1401) is DeliveryAppendResult.Appended)

        DirectBootUnlockReceiver.quickPreDeRetireHookSeam = {
            val mutatedPayload = DirectBootDeliveryLedger.serializeRecordsToJson(
                listOf(de1401.copy(deliveredAt = trigger1401 + 999L, provenance = "TAMPERED_DIRECT_BOOT"))
            )
            dePrefs.edit().putString(DirectBootDeliveryLedger.KEY_DELIVERY_LEDGER_PAYLOAD, mutatedPayload).commit()
        }
        val settleMismatch = DirectBootUnlockReceiver.settleQuickDeliveryWitnessWithRoomReceipt(
            deContext = deContext,
            database = h.db,
            alarmId = 1401L,
            triggerTime = trigger1401,
            nowWallClockMs = baseWallMs
        )
        DirectBootUnlockReceiver.quickPreDeRetireHookSeam = null
        assertTrue(
            "Expected BlockedFailClosed on DE payload mismatch, got $settleMismatch",
            settleMismatch is DirectBootUnlockReceiver.QuickDeWitnessSettlementResult.BlockedFailClosed
        )
        assertTrue(
            "Expected ValidWithRecords when non-recordId payload fields mutated",
            DirectBootDeliveryLedger.readUnacknowledgedRecords(deContext) is LedgerStorageState.ValidWithRecords
        )
        dePrefs.edit().clear().commit()

        // Part A2 (D1-R2): Explicit _epoch7_ recordId vs restoreEpoch=99L mismatch MUST yield Corrupt + BlockedFailClosed
        val trigger1404 = baseWallMs - 110_000L
        insertQuickAlarm(db = h.db, id = 1404L, triggerEpochMs = trigger1404, quickBootCount = baseBootCount - 1L)
        val de1404 = DirectBootDeliveryRecord.createQuick(
            alarmId = 1404L,
            triggerTime = trigger1404,
            deliveredAt = trigger1404 + 100L,
            provenance = "DIRECT_BOOT",
            restoreEpoch = 7L
        )
        assertTrue(DirectBootDeliveryLedger.appendRecord(deContext, de1404) is DeliveryAppendResult.Appended)

        DirectBootUnlockReceiver.quickPreDeRetireHookSeam = {
            val epochTamperedPayload = DirectBootDeliveryLedger.serializeRecordsToJson(
                listOf(de1404.copy(restoreEpoch = 99L))
            )
            dePrefs.edit().putString(DirectBootDeliveryLedger.KEY_DELIVERY_LEDGER_PAYLOAD, epochTamperedPayload).commit()
        }
        val settleEpochMismatch = DirectBootUnlockReceiver.settleQuickDeliveryWitnessWithRoomReceipt(
            deContext = deContext,
            database = h.db,
            alarmId = 1404L,
            triggerTime = trigger1404,
            nowWallClockMs = baseWallMs
        )
        DirectBootUnlockReceiver.quickPreDeRetireHookSeam = null
        assertTrue(
            "Expected BlockedFailClosed on D1-R2 _epoch7_/99L mismatch, got $settleEpochMismatch",
            settleEpochMismatch is DirectBootUnlockReceiver.QuickDeWitnessSettlementResult.BlockedFailClosed
        )
        val corruptState = DirectBootDeliveryLedger.readUnacknowledgedRecords(deContext)
        assertTrue(
            "D1-R2: _epoch7_ recordId with restoreEpoch=99L MUST reject as LedgerStorageState.Corrupt, got $corruptState",
            corruptState is LedgerStorageState.Corrupt
        )
        assertTrue(
            "Expected RECORD_ID_MISMATCH reason in Corrupt state",
            (corruptState as LedgerStorageState.Corrupt).reason.contains("RECORD_ID_MISMATCH")
        )
        val preservedRawPayload = dePrefs.getString(DirectBootDeliveryLedger.KEY_DELIVERY_LEDGER_PAYLOAD, null)
        assertTrue(
            "Raw DE payload MUST be preserved on BlockedFailClosed/Corrupt",
            !preservedRawPayload.isNullOrBlank() && preservedRawPayload.contains(de1404.recordId)
        )
        dePrefs.edit().clear().commit()

        // Part B: Post-DE-retirement CE QUICK_DELIVERED receipt suppresses AlarmReceiver & AlarmService
        val trigger1402 = baseWallMs - 90_000L
        val quick1402 = insertQuickAlarm(
            db = h.db,
            id = 1402L,
            triggerEpochMs = trigger1402,
            quickBootCount = baseBootCount - 1L
        )
        val de1402 = DirectBootDeliveryRecord.createQuick(
            alarmId = 1402L,
            triggerTime = trigger1402,
            deliveredAt = trigger1402 + 100L,
            provenance = "DIRECT_BOOT",
            restoreEpoch = 7L
        )
        assertTrue(DirectBootDeliveryLedger.appendRecord(deContext, de1402) is DeliveryAppendResult.Appended)

        val workerSettle = buildWorker(h = h)
        assertEquals(ListenableWorker.Result.success(), workerSettle.doWork())
        assertTrue(DirectBootDeliveryLedger.readUnacknowledgedRecords(deContext) is LedgerStorageState.ValidEmpty)
        assertNotNull(h.db.directBootOccurrenceReceiptDao().findByOccurrenceKey("quick_1402_trig_$trigger1402"))

        // Re-enable 1402 in DB to test stale broadcast / service arrival AFTER DE retirement
        h.alarmRepo.save(quick1402.copy(isEnabled = true))

        com.sysadmindoc.alarmclock.receiver.testCanonicalBridgeAuthorityOverride = activeAuthority
        com.sysadmindoc.alarmclock.receiver.testAlarmRepository = h.alarmRepo
        com.sysadmindoc.alarmclock.receiver.testIncidentRepository = h.incidentRepo
        com.sysadmindoc.alarmclock.receiver.testIssuedOccurrenceDao = h.db.issuedOccurrenceDao()

        assertTrue(
            "CE QUICK_DELIVERED receipt must suppress AlarmReceiver even after DE retirement",
            AlarmReceiver.isOccurrenceDeliveredByDirectBoot(context, 1402L, trigger1402, Alarm.KIND_QUICK)
        )
        val spyReceiverCtx = spyk(context) {
            every { applicationContext } returns context.applicationContext
            every { startForegroundService(any()) } returns mockk()
        }
        AlarmReceiver().onReceive(
            spyReceiverCtx,
            Intent(context, AlarmReceiver::class.java).apply {
                putExtra(AlarmScheduler.EXTRA_ALARM_ID, 1402L)
                putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, trigger1402)
                putExtra(AlarmScheduler.EXTRA_QUICK_ALARM, true)
                putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, AlarmIncidentEvent.fireIdFor(1402L, trigger1402))
            }
        )
        io.mockk.verify(exactly = 0) { spyReceiverCtx.startForegroundService(any()) }

        // AlarmService must also reject start with DUPLICATE_QUICK_CE_RECEIPT_EXISTS and zero Session writes
        val serviceCtrl = Robolectric.buildService(AlarmService::class.java).create()
        val service = serviceCtrl.get()
        try {
            service.repository = h.alarmRepo
            service.preferencesManager = h.prefs
            service.alarmScheduler = h.scheduler
            service.alarmIncidentRepository = h.incidentRepo
            service.eventRepository = mockk(relaxed = true)
            service.webhookService = mockk(relaxed = true)
            service.wearNextAlarmBridge = mockk(relaxed = true)
            service.testClockAndBootProvider = { Triple(baseWallMs, baseElapsedMs, baseBootCount) }
            service.testCanonicalBridgeProvider = { h.bridge }

            val startLatch = CompletableDeferred<Unit>()
            service.testStartAlarmCompletionLatch = startLatch
            service.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(
                    context = context,
                    alarmId = 1402L,
                    scheduledAt = trigger1402,
                    fireId = AlarmIncidentEvent.fireIdFor(1402L, trigger1402),
                    isQuickAlarm = true
                ),
                0,
                1
            )
            withTimeout(5_000L) {
                while (!startLatch.isCompleted) {
                    ShadowLooper.idleMainLooper()
                    delay(10)
                }
            }
            ShadowLooper.idleMainLooper()

            val svcIncidents = h.incidentRepo.getRecent(20)
            assertTrue(
                svcIncidents.any {
                    it.alarmId == 1402L &&
                        it.status == AlarmIncidentEvent.STATUS_SKIPPED &&
                        it.reasonCode == "DUPLICATE_QUICK_CE_RECEIPT_EXISTS"
                }
            )
            assertTrue(h.sessionRepo.getNonCompletedSessionsDesc().isEmpty())
        } finally {
            serviceCtrl.destroy()
        }

        // Also test AlarmReceiver IO fallback rejection when CE QUICK_DELIVERED receipt appears
        // right before AlarmFullScreenFallback.post executes.
        val trigger1403 = baseWallMs - 60_000L
        val quick1403 = insertQuickAlarm(
            db = h.db,
            id = 1403L,
            triggerEpochMs = trigger1403,
            quickBootCount = baseBootCount - 1L
        )
        val gate1403 = SharedOutputAuthorityGate(
            bootCount = baseBootCount,
            processSessionToken = "proc-t14"
        ).apply { isEnabled = true }
        com.sysadmindoc.alarmclock.receiver.outputAuthorityGateSeam = gate1403

        val fallbackLatch = CountDownLatch(1)
        com.sysadmindoc.alarmclock.receiver.testOnIncidentRecordedCompletion = {
            fallbackLatch.countDown()
        }
        val spyFallbackCtx = spyk(context) {
            every { applicationContext } returns context.applicationContext
            every { startForegroundService(any()) } answers {
                runBlocking {
                    h.db.directBootOccurrenceReceiptDao().insert(
                        DirectBootOccurrenceReceipt(
                            occurrenceKey = "quick_1403_trig_$trigger1403",
                            sourceRecordId = "delivery_QUICK_1403_trig$trigger1403",
                            recordType = "QUICK_DELIVERED",
                            alarmId = 1403L,
                            triggerTime = trigger1403,
                            generation = 0,
                            instanceToken = "",
                            restoreEpoch = 7L,
                            sourcePayloadHash = "hash-1403",
                            consumerOutcome = "CONSUMED_DELIVERED_QUICK",
                            completionSequence = 0L,
                            completedAt = baseWallMs
                        )
                    )
                }
                throw IllegalStateException("Background start restricted")
            }
        }
        AlarmReceiver().onReceive(
            spyFallbackCtx,
            Intent(context, AlarmReceiver::class.java).apply {
                putExtra(AlarmScheduler.EXTRA_ALARM_ID, quick1403.id)
                putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, trigger1403)
                putExtra(AlarmScheduler.EXTRA_QUICK_ALARM, true)
                putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, AlarmIncidentEvent.fireIdFor(quick1403.id, trigger1403))
            }
        )
        assertTrue("Fallback rejection recording timed out", fallbackLatch.await(5, TimeUnit.SECONDS))
        ShadowLooper.idleMainLooper()

        val fallbackIncidents = h.incidentRepo.getRecent(30)
        assertTrue(
            fallbackIncidents.any {
                it.alarmId == 1403L &&
                    it.type == AlarmIncidentEvent.TYPE_NOTIFICATION &&
                    it.status == AlarmIncidentEvent.STATUS_SKIPPED &&
                    it.reasonCode == "FALLBACK_REJECTED_DIRECT_BOOT_RECEIPT"
            }
        )
        assertFalse(
            fallbackIncidents.any {
                it.alarmId == 1403L && it.status == AlarmIncidentEvent.STATUS_SUCCEEDED
            }
        )
    }

    // ------------------------------------------------------------------------
    // T15: F34 Configuration Snapshot — Persisted PreferencesManager Settings Flow Into
    //      Quick Admission, While Read Error / Load Timeout / Null Defers Admission
    // ------------------------------------------------------------------------
    @Test
    fun t15_f34ConfigurationSnapshot_usesPersistedSettings_andDefersWhenUncommittedOrFaulted() = runBlocking {
        val h = openHarness(activeAuthority)
        val realPrefs = PreferencesManager(context)
        try {
            realPrefs.update {
                it.copy(
                    hideAlarmLabelsOnPublicSurfaces = true,
                    defaultSnoozeDuration = 12,
                    autoSilenceMinutes = 15
                )
            }
            withTimeout(5_000L) {
                while (!realPrefs.isSettingsLoaded ||
                    !realPrefs.getCurrentSettings().hideAlarmLabelsOnPublicSurfaces
                ) {
                    delay(10)
                }
            }

            // Part A: Persisted settings passed verbatim to BridgeStartRequest
            val trigger1501 = baseWallMs - 120_000L
            insertQuickAlarm(
                db = h.db,
                id = 1501L,
                triggerEpochMs = trigger1501,
                quickBootCount = baseBootCount - 1L
            )
            val requestSlot = slot<BridgeStartRequest>()
            val bridgeSpy = spyk(h.bridge)
            coEvery { bridgeSpy.onStart(capture(requestSlot)) } coAnswers { callOriginal() }

            val workerCommitted = buildWorker(
                h = h,
                bridgeOverride = bridgeSpy,
                preferencesManagerOverride = realPrefs
            )
            assertEquals(ListenableWorker.Result.success(), workerCommitted.doWork())
            assertEquals(1, workerCommitted.lastCanonicalRecoverySummary!!.quickBoundedLateAdmittedCount)
            assertTrue(requestSlot.captured.settings.hideAlarmLabelsOnPublicSurfaces)
            assertEquals(12, requestSlot.captured.settings.defaultSnoozeDuration)
            assertEquals(15, requestSlot.captured.settings.autoSilenceMinutes)

            // Part B: DataStore IOException defers Quick admission
            val trigger1502 = baseWallMs - 90_000L
            val quick1502 = insertQuickAlarm(
                db = h.db,
                id = 1502L,
                triggerEpochMs = trigger1502,
                quickBootCount = baseBootCount - 1L
            )
            val faultPrefs = PreferencesManager(context).apply {
                testReadFaultInjector = { throw IOException("simulated-datastore-read-error") }
            }
            val workerFault = buildWorker(h = h, preferencesManagerOverride = faultPrefs)
            assertEquals(ListenableWorker.Result.retry(), workerFault.doWork())
            val sumFault = workerFault.lastCanonicalRecoverySummary!!
            assertTrue(faultPrefs.hasSettingsReadError)
            assertEquals(0, sumFault.quickBoundedLateAdmittedCount)
            assertEquals(1, sumFault.quickBoundedLateFailedCount)
            assertTrue(h.alarmRepo.getById(quick1502.id)!!.isEnabled)
            assertEquals(1, h.sessionRepo.getNonCompletedSessionsDesc().size) // only 1501

            // Part C: Cold initial-load latch timeout defers Quick admission
            val loadLatch = CompletableDeferred<Unit>()
            PreferencesManager.defaultInitialLoadLatch = loadLatch
            try {
                val coldPrefs = PreferencesManager(context)
                assertFalse(coldPrefs.isSettingsLoaded)
                val workerTimeout = buildWorker(h = h, preferencesManagerOverride = coldPrefs).apply {
                    settingsLoadTimeoutMs = 50L
                }
                assertEquals(ListenableWorker.Result.retry(), workerTimeout.doWork())
                val sumTimeout = workerTimeout.lastCanonicalRecoverySummary!!
                assertEquals(0, sumTimeout.quickBoundedLateAdmittedCount)
                assertEquals(1, sumTimeout.quickBoundedLateFailedCount)
                assertTrue(h.alarmRepo.getById(quick1502.id)!!.isEnabled)
                assertEquals(1, h.sessionRepo.getNonCompletedSessionsDesc().size)
            } finally {
                loadLatch.complete(Unit)
                PreferencesManager.defaultInitialLoadLatch = null
            }

            // Part D: Missing PreferencesManager fails preflight (Result.failure) BEFORE Steps 2-5
            val workerNullPrefs = buildWorker(h = h, preferencesManagerOverride = null)
            assertEquals(ListenableWorker.Result.failure(), workerNullPrefs.doWork())
            val sumNullPrefs = workerNullPrefs.lastCanonicalRecoverySummary!!
            assertFalse(sumNullPrefs.isCleanCompletion)
            assertEquals(listOf("preferencesManager"), sumNullPrefs.missingRequiredDependencies)
            assertEquals(
                listOf(BootRescheduleWorker.CanonicalRecoveryStep.STEP_1_CE_DB_RESTORE_GATE),
                sumNullPrefs.executedSteps
            )
            assertTrue(h.alarmRepo.getById(quick1502.id)!!.isEnabled)
        } finally {
            PreferencesManager.defaultInitialLoadLatch?.complete(Unit)
            PreferencesManager.defaultInitialLoadLatch = null
            realPrefs.update { AppSettings() }
        }
    }

    // ------------------------------------------------------------------------
    // T16: F35 Effect Truthfulness — Cancel Failure Preserves Session/Tombstone & Enabled Quick,
    //      Retry Executes Cleanup-Only Without Duplicate onStart, and Identity Mismatch Aborts
    // ------------------------------------------------------------------------
    @Test
    fun t16_f35EffectTruthfulness_cancelFailureRetriesCleanupOnly_andIdentityMismatchAbortsDisable() = runBlocking {
        val h = openHarness(activeAuthority)
        val trigger1601 = baseWallMs - 120_000L
        val quick1601 = insertQuickAlarm(
            db = h.db,
            id = 1601L,
            triggerEpochMs = trigger1601,
            quickBootCount = baseBootCount - 1L
        )
        assertTrue(h.quickScheduler.scheduleQuickAlarm(quick1601) is ScheduleOutcome.Armed)
        assertNotNull(lookupQuickPi(quick1601.id))

        var failOsCancel = true
        val quickSpy = object : QuickAlarmScheduler(context, h.alarmRepo) {
            override fun currentBootCount(): Long = baseBootCount
            override suspend fun cleanupQuickIfIdentityMatches(
                alarmId: Long,
                expectedTriggerEpochMs: Long
            ): Boolean {
                if (failOsCancel && alarmId == quick1601.id && expectedTriggerEpochMs == trigger1601) {
                    return false
                }
                return super.cleanupQuickIfIdentityMatches(alarmId, expectedTriggerEpochMs)
            }
        }
        var onStartInvocationCount = 0
        val bridgeSpy = spyk(h.bridge)
        coEvery { bridgeSpy.onStart(any()) } coAnswers {
            if (invocation.args.firstOrNull() != null) {
                onStartInvocationCount++
            }
            callOriginal()
        }

        // Attempt 1: admission succeeds, OS cancel fails -> Result.retry(), Session + Tombstone + enabled Quick preserved
        val worker1 = buildWorker(
            h = h,
            runAttemptCount = 0,
            quickSchedulerOverride = quickSpy,
            bridgeOverride = bridgeSpy
        )
        assertEquals(ListenableWorker.Result.retry(), worker1.doWork())
        val sum1 = worker1.lastCanonicalRecoverySummary!!
        assertEquals(1, sum1.quickBoundedLateAdmittedCount)
        assertEquals(1, sum1.quickBoundedLateFailedCount)
        assertFalse(sum1.isCleanCompletion)
        assertEquals(1, onStartInvocationCount)

        val sessionAfterFail = h.sessionRepo.getNonCompletedSessionsDesc().single { it.alarmId == quick1601.id }
        val occKey1601 = AlarmOccurrenceId.fromAlarm(quick1601, trigger1601).key
        val tombstoneAfterFail = h.sessionRepo.getTombstoneByAdmissionKey("admission_${quick1601.id}_$occKey1601")
        assertNotNull(tombstoneAfterFail)
        assertTrue("Quick must stay enabled until OS cancel succeeds", h.alarmRepo.getById(quick1601.id)!!.isEnabled)
        assertNotNull(lookupQuickPi(quick1601.id))

        // Attempt 2: OS cancel succeeds -> cleanup ONLY, zero duplicate onStart(), identical Session & Tombstone
        failOsCancel = false
        val worker2 = buildWorker(
            h = h,
            runAttemptCount = 1,
            quickSchedulerOverride = quickSpy,
            bridgeOverride = bridgeSpy
        )
        val res2 = worker2.doWork()
        assertEquals(
            "Expected worker2 success; summary=${worker2.lastCanonicalRecoverySummary}",
            ListenableWorker.Result.success(),
            res2
        )
        val sum2 = worker2.lastCanonicalRecoverySummary!!
        assertTrue(sum2.isCleanCompletion)
        assertEquals(0, sum2.quickBoundedLateAdmittedCount)
        assertEquals(1, sum2.quickDuplicateSuppressedCount)
        assertEquals(0, sum2.quickBoundedLateFailedCount)
        assertEquals(1, onStartInvocationCount)

        val sessionAfterRetry = h.sessionRepo.getNonCompletedSessionsDesc().single { it.alarmId == quick1601.id }
        assertEquals(sessionAfterFail.sessionId, sessionAfterRetry.sessionId)
        assertEquals(sessionAfterFail.sessionVersion, sessionAfterRetry.sessionVersion)
        val tombstoneAfterRetry = h.sessionRepo.getTombstoneByAdmissionKey("admission_${quick1601.id}_$occKey1601")
        assertEquals(tombstoneAfterFail!!.sessionId, tombstoneAfterRetry!!.sessionId)
        assertFalse(h.alarmRepo.getById(quick1601.id)!!.isEnabled)
        assertNull(lookupQuickPi(quick1601.id))

        // Part B: Identity mismatch between OS cancel and DB disable must NOT disable mismatched Quick row
        val trigger1602 = baseWallMs - 90_000L
        val quick1602 = insertQuickAlarm(
            db = h.db,
            id = 1602L,
            triggerEpochMs = trigger1602,
            quickBootCount = baseBootCount - 1L
        )
        assertTrue(h.quickScheduler.scheduleQuickAlarm(quick1602) is ScheduleOutcome.Armed)
        h.quickScheduler.onAfterCleanupOsCancelForTesting = { id, _ ->
            if (id == quick1602.id) {
                // Concurrent update re-arms Quick 1602 with a new triggerEpoch before DB disable
                h.alarmRepo.save(quick1602.copy(quickTriggerEpochMs = baseWallMs + 999_000L, isEnabled = true))
            }
        }
        try {
            val workerMismatch = buildWorker(h = h)
            assertEquals(ListenableWorker.Result.retry(), workerMismatch.doWork())
            assertEquals(1, workerMismatch.lastCanonicalRecoverySummary!!.quickBoundedLateFailedCount)
            val live1602 = h.alarmRepo.getById(quick1602.id)!!
            assertEquals(baseWallMs + 999_000L, live1602.quickTriggerEpochMs)
            assertTrue("Identity-mismatched Quick row must NOT be disabled", live1602.isEnabled)
        } finally {
            h.quickScheduler.onAfterCleanupOsCancelForTesting = null
        }
    }

    // ------------------------------------------------------------------------
    // T17: F36/F31 Authorization Order & LEGACY_ONLY Isolation
    //      - Step 3 OS effects deferred when DE/CE health fails
    //      - Pre-reconcile DE/CE exclusion keeps delivered/blocked Future Quicks out of AlarmManager
    //      - LEGACY_ONLY preserves legacy AlarmReceiver & QuickAlarmScheduler behavior
    // ------------------------------------------------------------------------
    @Test
    fun t17_f36AuthorizationOrder_defersStep3OsOnDeFailure_excludesBlockedFutureQuicks_andIsolatesLegacyOnly() = runBlocking {
        val h = openHarness(activeAuthority)
        val deContext = context.createDeviceProtectedStorageContext()
        val dePrefs = deContext.getSharedPreferences(DirectBootDeliveryLedger.PREFS_NAME, Context.MODE_PRIVATE)

        // Part A: DE/CE failure defers Step 3 EXACT_OS_REARM and R04 lingering snooze cancellation
        val alarmRearm = insertNormalAlarm(db = h.db, id = 1701L, nextTriggerTime = baseWallMs + 86_400_000L)
        val firingRearm = (
            (
                h.bridge.onStart(
                    BridgeStartRequest(
                        alarm = alarmRearm,
                        settings = AppSettings(autoSilenceMinutes = 15),
                        effectiveNormalAutoSilenceMinutes = 15,
                        fireId = AlarmIncidentEvent.fireIdFor(alarmRearm.id, baseWallMs),
                        canonicalBaseTriggerMs = baseWallMs,
                        scheduledTargetEpochMs = baseWallMs,
                        nowWallClockMs = baseWallMs + 1_000L,
                        elapsedRealtimeMs = baseElapsedMs + 1_000L,
                        bootCount = baseBootCount,
                        incomingExpectedGeneration = alarmRearm.generation
                    )
                ) as SessionBridgeOutcome.CanonicalResult
                ).outcome as SessionTransitionOutcome.Success
            ).session
        val snoozeAt1701 = baseWallMs + 600_000L
        val tokRearm = "tok-1701-${UUID.randomUUID()}"
        assertTrue(
            h.scheduler.scheduleCanonicalSnoozeTokenized(
                bridgeAuthority = activeAuthority,
                request = CanonicalSnoozeScheduleRequest(
                    sessionId = firingRearm.sessionId,
                    sessionAdmissionKey = firingRearm.admissionKey,
                    alarmId = alarmRearm.id,
                    snoozeAtMillis = snoozeAt1701,
                    snoozeIssueToken = tokRearm,
                    originalFireId = firingRearm.fireId,
                    originalScheduledAt = firingRearm.canonicalBaseTriggerMs,
                    expectedAlarmGeneration = alarmRearm.generation,
                    expectedSessionRevision = firingRearm.revision,
                    nowMs = baseWallMs + 2_000L
                )
            ) is CanonicalSnoozeArmOutcome.Armed
        )
        val snoozeRes = h.bridge.onSnooze(
            BridgeSnoozeRequest(
                sessionId = firingRearm.sessionId,
                expectedVersion = firingRearm.sessionVersion,
                expectedState = firingRearm.sessionState,
                expectedAdmissionKey = firingRearm.admissionKey,
                expectedGeneration = alarmRearm.generation,
                expectedRevision = firingRearm.revision,
                nowWallClockMs = baseWallMs + 2_500L,
                elapsedRealtimeMs = baseElapsedMs + 2_500L,
                bootCount = baseBootCount,
                targetRefireEpochMs = snoozeAt1701,
                osRegistrationProof = OsSnoozeRegistrationProof.Proven(snoozeAt1701, tokRearm)
            )
        ) as SessionBridgeOutcome.CanonicalResult
        assertTrue(snoozeRes.outcome is SessionTransitionOutcome.Success)
        // Drop OS PI only so Step 3 classifies 1701 as EXACT_OS_REARM when healthy
        val armedRearmPi = h.scheduler.lookupTokenizedPendingIntentForCancel(alarmRearm.id, tokRearm)!!
        (context.getSystemService(Context.ALARM_SERVICE) as AlarmManager).cancel(armedRearmPi)
        armedRearmPi.cancel()
        assertNull(h.scheduler.lookupTokenizedPendingIntentForCancel(alarmRearm.id, tokRearm))

        // Setup R04 lingering token on a COMPLETED session
        val alarmR04 = insertNormalAlarm(db = h.db, id = 1702L, nextTriggerTime = baseWallMs + 86_400_000L)
        val firingR04 = (
            (
                h.bridge.onStart(
                    BridgeStartRequest(
                        alarm = alarmR04,
                        settings = AppSettings(autoSilenceMinutes = 15),
                        effectiveNormalAutoSilenceMinutes = 15,
                        fireId = AlarmIncidentEvent.fireIdFor(alarmR04.id, baseWallMs),
                        canonicalBaseTriggerMs = baseWallMs,
                        scheduledTargetEpochMs = baseWallMs,
                        nowWallClockMs = baseWallMs + 3_000L,
                        elapsedRealtimeMs = baseElapsedMs + 3_000L,
                        bootCount = baseBootCount,
                        incomingExpectedGeneration = alarmR04.generation
                    )
                ) as SessionBridgeOutcome.CanonicalResult
                ).outcome as SessionTransitionOutcome.Success
            ).session
        val tokR04 = "tok-1702-${UUID.randomUUID()}"
        assertTrue(
            h.scheduler.scheduleCanonicalSnoozeTokenized(
                bridgeAuthority = activeAuthority,
                request = CanonicalSnoozeScheduleRequest(
                    sessionId = firingR04.sessionId,
                    sessionAdmissionKey = firingR04.admissionKey,
                    alarmId = alarmR04.id,
                    snoozeAtMillis = baseWallMs + 650_000L,
                    snoozeIssueToken = tokR04,
                    originalFireId = firingR04.fireId,
                    originalScheduledAt = firingR04.canonicalBaseTriggerMs,
                    expectedAlarmGeneration = alarmR04.generation,
                    expectedSessionRevision = firingR04.revision,
                    nowMs = baseWallMs + 3_500L
                )
            ) is CanonicalSnoozeArmOutcome.Armed
        )
        val stopRes = h.bridge.onStop(
            BridgeTerminalRequest(
                sessionId = firingR04.sessionId,
                expectedVersion = firingR04.sessionVersion,
                expectedState = firingR04.sessionState,
                expectedAdmissionKey = firingR04.admissionKey,
                expectedGeneration = alarmR04.generation,
                expectedRevision = firingR04.revision,
                nowWallClockMs = baseWallMs + 4_000L,
                elapsedRealtimeMs = baseElapsedMs + 4_000L,
                bootCount = baseBootCount
            )
        ) as SessionBridgeOutcome.CanonicalResult
        assertTrue(stopRes.outcome is SessionTransitionOutcome.Success)
        assertNotNull(h.scheduler.lookupTokenizedPendingIntentForCancel(alarmR04.id, tokR04))

        dePrefs.edit().putString(DirectBootDeliveryLedger.KEY_DELIVERY_LEDGER_PAYLOAD, "{corrupt-step3-test").commit()
        val workerDeFail = buildWorker(h = h).apply {
            canonicalSnoozeOsSlotVerifier = { _, _, _ -> false }
        }
        assertEquals(ListenableWorker.Result.retry(), workerDeFail.doWork())
        val sumDeFail = workerDeFail.lastCanonicalRecoverySummary!!
        assertTrue(sumDeFail.deCeDependentEffectsBlocked)
        assertNull(
            "EXACT_OS_REARM must be deferred while DE/CE is failed",
            h.scheduler.lookupTokenizedPendingIntentForCancel(alarmRearm.id, tokRearm)
        )
        assertNotNull(
            "R04 OS PI cancellation must be deferred while DE/CE is failed",
            h.scheduler.lookupTokenizedPendingIntentForCancel(alarmR04.id, tokR04)
        )
        val r04SweepItem = (sumDeFail.snoozeWitnessOutcome as CanonicalSnoozeRecoverySweepOutcome.Completed)
            .items.single { it.snoozeIssueToken == tokR04 }
        assertEquals(CanonicalSnoozeRecoveryAction.OS_CANCEL_UNCERTAIN_PRESERVED, r04SweepItem.action)
        assertTrue(r04SweepItem.reason?.startsWith("DEFERRED_DE_CE_FAILED:") == true)

        // Clean up Part A state before Part B
        dePrefs.edit().clear().commit()
        h.db.openHelper.writableDatabase.execSQL("DELETE FROM durable_operation_intent")
        h.db.openHelper.writableDatabase.execSQL("DELETE FROM issued_occurrences")
        h.db.openHelper.writableDatabase.execSQL("DELETE FROM alarm_sessions")
        h.db.openHelper.writableDatabase.execSQL("DELETE FROM alarms")
        val shadowAm = shadowOf(context.getSystemService(Context.ALARM_SERVICE) as AlarmManager)
        shadowAm.scheduledAlarms.clear()
        h.scheduler.lookupTokenizedPendingIntentForCancel(alarmR04.id, tokR04)?.cancel()

        // Part B: Pre-reconcile DE/CE authorization keeps delivered & BlockedFailClosed Future Quicks
        // out of AlarmManager while healthy Future Quicks still arm.
        val trigFutureDelivered = baseWallMs + 600_000L
        val futureDelivered = insertQuickAlarm(
            db = h.db,
            id = 1703L,
            triggerEpochMs = trigFutureDelivered,
            quickBootCount = baseBootCount - 1L
        )
        val de1703 = DirectBootDeliveryRecord.createQuick(
            alarmId = futureDelivered.id,
            triggerTime = trigFutureDelivered,
            deliveredAt = baseWallMs - 5_000L,
            provenance = "DIRECT_BOOT",
            restoreEpoch = 7L
        )
        assertTrue(DirectBootDeliveryLedger.appendRecord(deContext, de1703) is DeliveryAppendResult.Appended)

        val trigFutureBlocked = baseWallMs + 700_000L
        val futureBlocked = insertQuickAlarm(
            db = h.db,
            id = 1704L,
            triggerEpochMs = trigFutureBlocked,
            quickBootCount = baseBootCount - 1L
        )
        val de1704 = DirectBootDeliveryRecord.createQuick(
            alarmId = futureBlocked.id,
            triggerTime = trigFutureBlocked,
            deliveredAt = baseWallMs - 5_000L,
            provenance = "DIRECT_BOOT",
            restoreEpoch = 7L
        )
        assertTrue(DirectBootDeliveryLedger.appendRecord(deContext, de1704) is DeliveryAppendResult.Appended)
        h.db.directBootOccurrenceReceiptDao().insert(
            DirectBootOccurrenceReceipt(
                occurrenceKey = "quick_1704_trig_$trigFutureBlocked",
                sourceRecordId = de1704.recordId,
                recordType = "QUICK_DELIVERED",
                alarmId = futureBlocked.id,
                triggerTime = trigFutureBlocked,
                generation = 0,
                instanceToken = "",
                restoreEpoch = 7L,
                sourcePayloadHash = "conflicting-hash",
                consumerOutcome = "CONFLICT_OUTCOME",
                completionSequence = 0L,
                completedAt = baseWallMs
            )
        )

        val futureHealthy = insertQuickAlarm(
            db = h.db,
            id = 1705L,
            triggerEpochMs = baseWallMs + 800_000L,
            quickBootCount = baseBootCount - 1L
        )

        val workerFutureAuth = buildWorker(h = h)
        assertEquals(ListenableWorker.Result.retry(), workerFutureAuth.doWork())
        val sumFutureAuth = workerFutureAuth.lastCanonicalRecoverySummary!!
        assertEquals(1, sumFutureAuth.quickDuplicateSuppressedCount)
        assertEquals(1, sumFutureAuth.quickBoundedLateFailedCount)
        assertEquals(listOf(futureHealthy.id), sumFutureAuth.quickReport!!.armedFutureAlarms.map { it.id })

        assertNull("Already-delivered Future Quick must NEVER be armed in OS", lookupQuickPi(futureDelivered.id))
        assertFalse(h.alarmRepo.getById(futureDelivered.id)!!.isEnabled)
        assertNull("BlockedFailClosed Future Quick must NEVER be armed in OS", lookupQuickPi(futureBlocked.id))
        assertTrue(h.alarmRepo.getById(futureBlocked.id)!!.isEnabled)
        assertNotNull("Healthy Future Quick must be armed in OS", lookupQuickPi(futureHealthy.id))

        // Part C: LEGACY_ONLY isolation in AlarmReceiver & QuickAlarmScheduler
        val trig1706 = baseWallMs - 60_000L
        val quick1706 = insertQuickAlarm(db = h.db, id = 1706L, triggerEpochMs = trig1706, quickBootCount = baseBootCount - 1L)
        val quickBroadcast1706 = Intent(context, AlarmReceiver::class.java).apply {
            putExtra(AlarmScheduler.EXTRA_ALARM_ID, quick1706.id)
            putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, trig1706)
            putExtra(AlarmScheduler.EXTRA_QUICK_ALARM, true)
            putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, AlarmIncidentEvent.fireIdFor(quick1706.id, trig1706))
        }

        // Under LEGACY_ONLY (inactiveAuthority), AlarmReceiver fires Quick without switching to KIND_QUICK atomic ledger branch
        com.sysadmindoc.alarmclock.receiver.testCanonicalBridgeAuthorityOverride = inactiveAuthority
        val spyLegacyReceiverCtx = spyk(context) {
            every { applicationContext } returns context.applicationContext
            every { startForegroundService(any()) } returns mockk()
        }
        AlarmReceiver().onReceive(spyLegacyReceiverCtx, quickBroadcast1706)
        io.mockk.verify(exactly = 1) { spyLegacyReceiverCtx.startForegroundService(any()) }
        val legacyLedgerRecords = (DirectBootDeliveryLedger.readUnacknowledgedRecords(deContext) as? LedgerStorageState.ValidWithRecords)
            ?.records.orEmpty()
        assertFalse(
            "LEGACY_ONLY Quick broadcast must NOT write KIND_QUICK atomic ledger entry (got $legacyLedgerRecords)",
            legacyLedgerRecords.any { it.alarmId == quick1706.id }
        )

        // Under activeAuthority, fresh Quick switches to KIND_QUICK atomic ledger branch, and DirectBoot-delivered Quick is suppressed
        val trig1708 = baseWallMs - 30_000L
        val quick1708 = insertQuickAlarm(db = h.db, id = 1708L, triggerEpochMs = trig1708, quickBootCount = baseBootCount - 1L)
        val quickBroadcast1708 = Intent(context, AlarmReceiver::class.java).apply {
            putExtra(AlarmScheduler.EXTRA_ALARM_ID, quick1708.id)
            putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, trig1708)
            putExtra(AlarmScheduler.EXTRA_QUICK_ALARM, true)
            putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, AlarmIncidentEvent.fireIdFor(quick1708.id, trig1708))
        }
        com.sysadmindoc.alarmclock.receiver.testCanonicalBridgeAuthorityOverride = activeAuthority
        val spyActiveFreshCtx = spyk(context) {
            every { applicationContext } returns context.applicationContext
            every { startForegroundService(any()) } returns mockk()
        }
        AlarmReceiver().onReceive(spyActiveFreshCtx, quickBroadcast1708)
        io.mockk.verify(exactly = 1) { spyActiveFreshCtx.startForegroundService(any()) }
        val activeLedgerAfter = DirectBootDeliveryLedger.readUnacknowledgedRecords(deContext) as? LedgerStorageState.ValidWithRecords
        assertTrue(
            "Active Bridge Quick broadcast must commit KIND_QUICK ledger entry",
            activeLedgerAfter?.records?.any { it.alarmId == quick1708.id && it.kind == DirectBootDeliveryRecord.KIND_QUICK } == true
        )

        val trig1709 = baseWallMs - 15_000L
        val quick1709 = insertQuickAlarm(db = h.db, id = 1709L, triggerEpochMs = trig1709, quickBootCount = baseBootCount - 1L)
        val de1709 = DirectBootDeliveryRecord.createQuick(
            alarmId = quick1709.id,
            triggerTime = trig1709,
            deliveredAt = trig1709 + 50L,
            provenance = "DIRECT_BOOT",
            restoreEpoch = 7L
        )
        assertTrue(DirectBootDeliveryLedger.appendRecord(deContext, de1709) is DeliveryAppendResult.Appended)
        val quickBroadcast1709 = Intent(context, AlarmReceiver::class.java).apply {
            putExtra(AlarmScheduler.EXTRA_ALARM_ID, quick1709.id)
            putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, trig1709)
            putExtra(AlarmScheduler.EXTRA_QUICK_ALARM, true)
            putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, AlarmIncidentEvent.fireIdFor(quick1709.id, trig1709))
        }
        val spyActiveReceiverCtx = spyk(context) {
            every { applicationContext } returns context.applicationContext
            every { startForegroundService(any()) } returns mockk()
        }
        AlarmReceiver().onReceive(spyActiveReceiverCtx, quickBroadcast1709)
        io.mockk.verify(exactly = 0) { spyActiveReceiverCtx.startForegroundService(any()) }

        // Packet A NDL cross-lane fence also suppresses DirectBoot-delivered Quick under LEGACY_ONLY
        com.sysadmindoc.alarmclock.receiver.testCanonicalBridgeAuthorityOverride = inactiveAuthority
        val spyLegacyBlockedCtx = spyk(context) {
            every { applicationContext } returns context.applicationContext
            every { startForegroundService(any()) } returns mockk()
        }
        AlarmReceiver().onReceive(spyLegacyBlockedCtx, quickBroadcast1709)
        io.mockk.verify(exactly = 0) { spyLegacyBlockedCtx.startForegroundService(any()) }

        // QuickAlarmScheduler preserves legacy behavior when CanonicalQuickLifecycleContext is absent
        val disabledQuick1707 = insertQuickAlarm(
            db = h.db,
            id = 1707L,
            triggerEpochMs = baseWallMs + 900_000L,
            quickBootCount = baseBootCount - 1L,
            enabled = false
        )
        assertTrue(h.quickScheduler.scheduleQuickAlarm(disabledQuick1707) is ScheduleOutcome.Armed)
        val canonicalDisabledOutcome = withContext(QuickAlarmScheduler.CanonicalQuickLifecycleContext) {
            h.quickScheduler.scheduleQuickAlarm(disabledQuick1707)
        }
        assertTrue(canonicalDisabledOutcome is ScheduleOutcome.NoArm)
    }

    // ------------------------------------------------------------------------
    // T18: Phase 4 Residual Closure —
    //      - Quick identity check + OS cancel execute under same reconcileMutex lock boundary
    //      - Old cleanup never cancels reused/new Quick PI or disables new Quick row
    //      - Expiry (> 10m) deletion is conditional on Quick identity (kind + triggerEpoch)
    //      - Production Active missing required DI (including all-null / quickScheduler / prefs)
    //        fails rather than returning Result.success(), separated cleanly from partial test harnesses
    // ------------------------------------------------------------------------
    @Test
    fun t18_phase4ResidualClosure_lockBoundaryNewQuickReuse_identityConditionalExpiry_andRequiredDiSeparation() = runBlocking {
        val h = openHarness(activeAuthority)

        // Part A1: Cleanup holds reconcileMutex around identity check + OS cancel + DB disable,
        // serializing concurrent scheduleQuickAlarm for reused alarmId so old cleanup cannot race-cancel new PI.
        val triggerOld = baseWallMs - 120_000L
        val quick1801Old = insertQuickAlarm(
            db = h.db,
            id = 1801L,
            triggerEpochMs = triggerOld,
            quickBootCount = baseBootCount - 1L
        )
        assertTrue(h.quickScheduler.scheduleQuickAlarm(quick1801Old) is ScheduleOutcome.Armed)
        assertNotNull(lookupQuickPi(1801L))

        val enteredCleanupLock = CompletableDeferred<Unit>()
        val releaseCleanupLock = CompletableDeferred<Unit>()
        h.quickScheduler.onAfterCleanupOsCancelForTesting = { id, _ ->
            if (id == 1801L) {
                enteredCleanupLock.complete(Unit)
                releaseCleanupLock.await()
            }
        }
        try {
            val triggerNew = baseWallMs + 900_000L
            val quick1801New = quick1801Old.copy(quickTriggerEpochMs = triggerNew, isEnabled = true)

            val cleanupJob = async(Dispatchers.Default) {
                h.quickScheduler.cleanupQuickIfIdentityMatches(1801L, triggerOld)
            }
            enteredCleanupLock.await()

            val scheduleJob = async(Dispatchers.Default) {
                h.quickScheduler.scheduleQuickAlarm(quick1801New)
            }
            delay(50L)
            assertFalse(
                "scheduleQuickAlarm MUST wait on reconcileMutex while cleanupQuickIfIdentityMatches holds lock",
                scheduleJob.isCompleted
            )

            releaseCleanupLock.complete(Unit)
            assertTrue(cleanupJob.await())
            assertTrue(scheduleJob.await() is ScheduleOutcome.Armed)
            h.alarmRepo.save(quick1801New)

            // Part A2: If new Quick reused alarmId 1801 BEFORE stale cleanup runs, stale cleanup aborts
            // WITHOUT cancelling the new Quick's PendingIntent or disabling the new Quick row.
            val staleCleanupRes = h.quickScheduler.cleanupQuickIfIdentityMatches(1801L, triggerOld)
            assertFalse("Stale cleanup MUST abort when DB identity already holds triggerNew", staleCleanupRes)
            val newPiAfterStaleCleanup = lookupQuickPi(1801L)
            assertNotNull("New Quick PI MUST NOT be cancelled by stale cleanup", newPiAfterStaleCleanup)
            val savedNewIntent = shadowOf(newPiAfterStaleCleanup).savedIntent
            assertEquals(triggerNew, savedNewIntent.getLongExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, -1L))
            val live1801 = h.alarmRepo.getById(1801L)!!
            assertTrue(live1801.isEnabled)
            assertEquals(triggerNew, live1801.quickTriggerEpochMs)
        } finally {
            h.quickScheduler.onAfterCleanupOsCancelForTesting = null
        }

        // Part B: Expiry (> 10m) deletion is identity-conditional (kind='QUICK' & quickTriggerEpochMs).
        // Case B1: Identity mutates concurrently before DB delete -> deleteQuickIfIdentityMatches deletes 0 rows
        val expiredOld1802 = insertQuickAlarm(
            db = h.db,
            id = 1802L,
            triggerEpochMs = baseWallMs - 15L * 60_000L,
            quickBootCount = baseBootCount - 1L
        )
        assertTrue(h.quickScheduler.scheduleQuickAlarm(expiredOld1802) is ScheduleOutcome.Armed)
        val mutatedTrigger1802 = baseWallMs + 1_200_000L
        h.quickScheduler.onAfterCleanupOsCancelForTesting = { id, _ ->
            if (id == 1802L) {
                h.alarmRepo.save(expiredOld1802.copy(quickTriggerEpochMs = mutatedTrigger1802, isEnabled = true))
            }
        }
        try {
            val mismatchReport = withContext(QuickAlarmScheduler.CanonicalQuickLifecycleContext) {
                h.quickScheduler.reconcileQuickAlarms(
                    entrySource = com.sysadmindoc.alarmclock.domain.ReconcileEntrySource.SYSTEM_RECOVERY,
                    nowEpochMs = baseWallMs,
                    nowElapsedMs = baseElapsedMs
                )
            }
            assertTrue(mismatchReport.expiredAlarms.none { it.id == 1802L })
            assertTrue(mismatchReport.failedAlarms.any { it.id == 1802L })
            val preserved1802 = h.alarmRepo.getById(1802L)
            assertNotNull("Mismatched Quick row MUST NOT be deleted by expired cleanup", preserved1802)
            assertEquals(mutatedTrigger1802, preserved1802!!.quickTriggerEpochMs)
        } finally {
            h.quickScheduler.onAfterCleanupOsCancelForTesting = null
        }

        // Case B2: Direct deleteQuickIfIdentityMatches refuses when kind != QUICK or trigger mismatches,
        // and deletes cleanly when identity matches.
        val normalAlarm1803 = insertNormalAlarm(db = h.db, id = 1803L, nextTriggerTime = baseWallMs + 3_600_000L)
        assertEquals(0, h.alarmRepo.deleteQuickIfIdentityMatches(normalAlarm1803.id, normalAlarm1803.nextTriggerTime))
        assertNotNull(h.alarmRepo.getById(normalAlarm1803.id))

        val expired1804 = insertQuickAlarm(
            db = h.db,
            id = 1804L,
            triggerEpochMs = baseWallMs - 20L * 60_000L,
            quickBootCount = baseBootCount - 1L
        )
        assertTrue(h.quickScheduler.scheduleQuickAlarm(expired1804) is ScheduleOutcome.Armed)
        val cleanExpiryReport = withContext(QuickAlarmScheduler.CanonicalQuickLifecycleContext) {
            h.quickScheduler.reconcileQuickAlarms(
                entrySource = com.sysadmindoc.alarmclock.domain.ReconcileEntrySource.SYSTEM_RECOVERY,
                nowEpochMs = baseWallMs,
                nowElapsedMs = baseElapsedMs
            )
        }
        assertTrue(cleanExpiryReport.expiredAlarms.any { it.id == 1804L })
        assertNull(h.alarmRepo.getById(1804L))
        assertNull(lookupQuickPi(1804L))

        // Part C: Production Active missing required DI MUST fail (never Result.success()),
        // while explicit allowPartialCanonicalTestHarness separates partial snooze-only test harnesses.
        val mockScheduler = mockk<AlarmScheduler>(relaxed = true).also {
            coEvery { it.rescheduleAllInBatches(any(), any()) } returns ScheduleOutcome.BatchResult(0, 0, 0, 0, emptyMap())
        }
        val params = mockk<androidx.work.WorkerParameters>(relaxed = true).apply {
            every { inputData } returns workDataOf("source_action" to Intent.ACTION_BOOT_COMPLETED)
        }
        val allNullProductionWorker = BootRescheduleWorker(
            context = context,
            workerParams = params,
            alarmScheduler = mockScheduler,
            sessionRuntimeBridgeAuthority = activeAuthority
        )
        assertEquals(ListenableWorker.Result.failure(), allNullProductionWorker.doWork())
        val allNullSum = allNullProductionWorker.lastCanonicalRecoverySummary!!
        assertFalse(allNullSum.isCleanCompletion)
        assertEquals(
            listOf(BootRescheduleWorker.CanonicalRecoveryStep.STEP_1_CE_DB_RESTORE_GATE),
            allNullSum.executedSteps
        )
        assertTrue(
            allNullSum.missingRequiredDependencies.containsAll(
                listOf(
                    "alarmRepository",
                    "alarmSessionRepository",
                    "alarmSessionTransitionEngine",
                    "alarmSessionRuntimeBridge",
                    "scheduleAuthorityOwnerProvider",
                    "quickAlarmScheduler",
                    "preferencesManager"
                )
            )
        )
        coVerify(exactly = 0) { mockScheduler.rescheduleAllInBatches(any(), any()) }

        // Missing quickAlarmScheduler alone also fails before Steps 2-5
        val missingQuickWorker = buildWorker(h = h, quickSchedulerOverride = null)
        assertEquals(ListenableWorker.Result.failure(), missingQuickWorker.doWork())
        assertEquals(listOf("quickAlarmScheduler"), missingQuickWorker.lastCanonicalRecoverySummary!!.missingRequiredDependencies)
        assertFalse(missingQuickWorker.lastCanonicalRecoverySummary!!.isCleanCompletion)

        // Separated partial harness succeeds only when explicitly marked allowPartialCanonicalTestHarness = true
        val separatedHarnessWorker = BootRescheduleWorker(
            context = context,
            workerParams = params,
            alarmScheduler = mockScheduler,
            sessionRuntimeBridgeAuthority = activeAuthority
        ).apply {
            allowPartialCanonicalTestHarness = true
        }
        assertEquals(ListenableWorker.Result.success(), separatedHarnessWorker.doWork())
        assertTrue(separatedHarnessWorker.lastCanonicalRecoverySummary!!.missingRequiredDependencies.isEmpty())
    }
}
