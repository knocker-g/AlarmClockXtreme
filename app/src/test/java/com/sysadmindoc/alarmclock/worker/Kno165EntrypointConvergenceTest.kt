package com.sysadmindoc.alarmclock.worker

import android.app.AlarmManager
import android.app.Application
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.os.UserManager
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import androidx.work.workDataOf
import com.sysadmindoc.alarmclock.AlarmClockApp
import com.sysadmindoc.alarmclock.data.backup.RecoveryOutcome
import com.sysadmindoc.alarmclock.data.backup.RestoreJournalCoordinator
import com.sysadmindoc.alarmclock.data.local.AlarmDatabase
import com.sysadmindoc.alarmclock.data.local.DurableOperationIntentDao
import com.sysadmindoc.alarmclock.data.local.IssuedOccurrenceDao
import com.sysadmindoc.alarmclock.data.local.entity.AlarmIncidentEvent
import com.sysadmindoc.alarmclock.data.local.entity.AlarmSessionEntity
import com.sysadmindoc.alarmclock.data.local.entity.IssuedOccurrence
import com.sysadmindoc.alarmclock.data.local.entity.ScheduleAuthorityMeta
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.data.preferences.AppSettings
import com.sysadmindoc.alarmclock.data.preferences.PreferencesManager
import com.sysadmindoc.alarmclock.data.repository.AlarmIncidentRepository
import com.sysadmindoc.alarmclock.data.repository.AlarmRepository
import com.sysadmindoc.alarmclock.data.repository.AlarmSessionRepository
import com.sysadmindoc.alarmclock.data.repository.HolidayReconcileCoordinator
import com.sysadmindoc.alarmclock.data.repository.HolidayReconcileResult
import com.sysadmindoc.alarmclock.data.repository.HolidayRepository
import com.sysadmindoc.alarmclock.data.repository.WeatherRepository
import com.sysadmindoc.alarmclock.directboot.DirectBootDeliveryLedger
import com.sysadmindoc.alarmclock.domain.AlarmScheduler
import com.sysadmindoc.alarmclock.domain.CanonicalSnoozeArmOutcome
import com.sysadmindoc.alarmclock.domain.CanonicalSnoozeRecoverySweepOutcome
import com.sysadmindoc.alarmclock.domain.CanonicalSnoozeScheduleRequest
import com.sysadmindoc.alarmclock.domain.NextAlarmCalculator
import com.sysadmindoc.alarmclock.domain.ProductionSchedulingRoute
import com.sysadmindoc.alarmclock.domain.ProductionSchedulingRouteAuthority
import com.sysadmindoc.alarmclock.domain.QuickAlarmScheduler
import com.sysadmindoc.alarmclock.domain.QuickReconcileReport
import com.sysadmindoc.alarmclock.domain.ScheduleAuthorityOwner
import com.sysadmindoc.alarmclock.domain.ScheduleOutcome
import com.sysadmindoc.alarmclock.domain.projection.UpcomingScheduleReconcileCoordinator
import com.sysadmindoc.alarmclock.domain.session.AlarmSessionInactiveAdapter
import com.sysadmindoc.alarmclock.domain.session.AlarmSessionRuntimeBridge
import com.sysadmindoc.alarmclock.domain.session.AlarmSessionState
import com.sysadmindoc.alarmclock.domain.session.AlarmSessionTransitionEngine
import com.sysadmindoc.alarmclock.domain.session.AuthoritativeSessionCasReconciler
import com.sysadmindoc.alarmclock.domain.session.BridgeAction
import com.sysadmindoc.alarmclock.domain.session.BridgeSnoozeRequest
import com.sysadmindoc.alarmclock.domain.session.BridgeStartRequest
import com.sysadmindoc.alarmclock.domain.session.BridgeTerminalRequest
import com.sysadmindoc.alarmclock.domain.session.LifoForegroundElectionResult
import com.sysadmindoc.alarmclock.domain.session.OsSnoozeRegistrationProof
import com.sysadmindoc.alarmclock.domain.session.ReconcileCasResult
import com.sysadmindoc.alarmclock.domain.session.SessionBridgeOutcome
import com.sysadmindoc.alarmclock.domain.session.SessionRuntimeBridgeAuthority
import com.sysadmindoc.alarmclock.domain.session.SessionTransitionOutcome
import com.sysadmindoc.alarmclock.receiver.AlarmReceiver
import com.sysadmindoc.alarmclock.receiver.BootReceiver
import com.sysadmindoc.alarmclock.receiver.MissedAlarmReplayPolicy
import com.sysadmindoc.alarmclock.receiver.MissedAlarmUnlockReceiver
import com.sysadmindoc.alarmclock.receiver.missedAlarmCanonicalBridgeAuthoritySeam
import com.sysadmindoc.alarmclock.receiver.missedAlarmCanonicalSessionRepositorySeam
import com.sysadmindoc.alarmclock.receiver.missedAlarmOutputAuthorityGateSeam
import com.sysadmindoc.alarmclock.receiver.missedAlarmRoomReceiptCheckerSeam
import com.sysadmindoc.alarmclock.receiver.missedAlarmTestAlarmRepository
import com.sysadmindoc.alarmclock.receiver.missedAlarmTestIncidentRepository
import com.sysadmindoc.alarmclock.receiver.missedAlarmTestPreferencesManager
import com.sysadmindoc.alarmclock.service.AlarmFullScreenFallback
import com.sysadmindoc.alarmclock.service.AlarmService
import com.sysadmindoc.alarmclock.service.AlarmServiceCallbackPolicy
import com.sysadmindoc.alarmclock.worker.BootRescheduleWorker.CanonicalRecoveryStep
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.io.File
import java.security.MessageDigest
import java.time.DayOfWeek
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class Kno165EntrypointConvergenceTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var app: Application
    private lateinit var dbFile: File
    private var openDb: AlarmDatabase? = null

    private lateinit var inactiveAuthority: SessionRuntimeBridgeAuthority
    private lateinit var activeAuthority: SessionRuntimeBridgeAuthority

    private val baseWallMs = 1_880_000_000_000L
    private val baseElapsedMs = 100_000_000L
    private val baseBootCount = 15L

    private data class Harness(
        val db: AlarmDatabase,
        val alarmRepo: AlarmRepository,
        val sessionRepo: AlarmSessionRepository,
        val issuedDao: IssuedOccurrenceDao,
        val durableDao: DurableOperationIntentDao,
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
        dbFile = tempFolder.newFile("kno165_convergence.db")
        (app as? AlarmClockApp)?.onTerminate()
        clearJournalFiles()
        clearDePrefs()
        clearMissedPrefs()
        clearDbPath("alarm_clock.db")
        clearScheduledAlarms()
        resetMissedSeams()
        AlarmService.activeAlarm.set(null)
        AlarmService.clearUiGuardsForTesting()
        AlarmServiceCallbackPolicy.defaultTracker.resetState()
        AlarmFullScreenFallback.clearForTesting()
        (app as? AlarmClockApp)?.testCanonicalBridgeAuthorityOverride = null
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
        resetMissedSeams()
        clearJournalFiles()
        clearDePrefs()
        clearMissedPrefs()
        clearDbPath("alarm_clock.db")
        clearScheduledAlarms()
        openDb?.let { if (it.isOpen) it.close() }
        openDb = null
        AlarmService.activeAlarm.set(null)
        AlarmService.clearUiGuardsForTesting()
        AlarmServiceCallbackPolicy.defaultTracker.resetState()
        AlarmFullScreenFallback.clearForTesting()
        context.getSystemService(NotificationManager::class.java).cancelAll()
        (app as? AlarmClockApp)?.testCanonicalBridgeAuthorityOverride = null
        (app as? AlarmClockApp)?.onTerminate()
        drainStartedIntents()
    }

    private fun resetMissedSeams() {
        missedAlarmOutputAuthorityGateSeam = null
        missedAlarmRoomReceiptCheckerSeam = null
        missedAlarmTestAlarmRepository = null
        missedAlarmTestIncidentRepository = null
        missedAlarmTestPreferencesManager = null
        missedAlarmCanonicalBridgeAuthoritySeam = null
        missedAlarmCanonicalSessionRepositorySeam = null
    }

    private fun openHarness(
        authority: SessionRuntimeBridgeAuthority = activeAuthority,
        calculator: NextAlarmCalculator = mockk(relaxed = true),
        useSpies: Boolean = false
    ): Harness {
        openDb?.let { if (it.isOpen) it.close() }
        val rawDb = Room.databaseBuilder(context, AlarmDatabase::class.java, dbFile.absolutePath)
            .allowMainThreadQueries()
            .setJournalMode(androidx.room.RoomDatabase.JournalMode.TRUNCATE)
            .build()
        val db = if (useSpies) {
            val spySession = spyk(rawDb.alarmSessionDao())
            val spyIssued = spyk(rawDb.issuedOccurrenceDao())
            val spyDurable = spyk(rawDb.durableOperationIntentDao())
            spyk(rawDb).apply {
                every { alarmSessionDao() } returns spySession
                every { issuedOccurrenceDao() } returns spyIssued
                every { durableOperationIntentDao() } returns spyDurable
            }
        } else {
            rawDb
        }
        openDb = rawDb
        val alarmRepo = AlarmRepository(db, db.alarmDao(), db.alarmGroupDao())
        val sessionRepo = AlarmSessionRepository(db.alarmSessionDao())
        val issuedDao = db.issuedOccurrenceDao()
        val durableDao = db.durableOperationIntentDao()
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
            every { getCachedSettings() } returns AppSettings(autoSilenceMinutes = 10, showAlarmClockIcon = false)
            coEvery { getCurrentSettings() } returns AppSettings(autoSilenceMinutes = 10, showAlarmClockIcon = false)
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
        val quickScheduler = QuickAlarmScheduler(context, alarmRepo)
        return Harness(
            db = db,
            alarmRepo = alarmRepo,
            sessionRepo = sessionRepo,
            issuedDao = issuedDao,
            durableDao = durableDao,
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
        forceRecalculate: Boolean = false,
        runAttemptCount: Int = 0,
        quickAlarmScheduler: QuickAlarmScheduler? = h.quickScheduler,
        preferencesManager: PreferencesManager? = h.prefs,
        holidayReconcileCoordinator: HolidayReconcileCoordinator? = null,
        upcomingCoordinator: UpcomingScheduleReconcileCoordinator? = null,
        directBootNormalProjector: com.sysadmindoc.alarmclock.directboot.DirectBootNormalProjector? = null,
        routeAuthority: ProductionSchedulingRouteAuthority = ProductionSchedulingRouteAuthority(),
        scheduleAuthorityOwnerProvider: javax.inject.Provider<ScheduleAuthorityOwner>? = javax.inject.Provider {
            ScheduleAuthorityOwner(
                authorityDao = h.db.scheduleAuthorityDao(),
                mainSlotApplier = mockk(relaxed = true),
                exactPermissionChecker = { true }
            )
        },
        restoreJournalCoordinator: RestoreJournalCoordinator? = null
    ): BootRescheduleWorker {
        val params = mockk<WorkerParameters>(relaxed = true).apply {
            every { inputData } returns workDataOf(
                "source_action" to sourceAction,
                "force_recalculate" to forceRecalculate
            )
            every { this@apply.runAttemptCount } returns runAttemptCount
        }
        return BootRescheduleWorker(
            context = context,
            workerParams = params,
            alarmScheduler = h.scheduler,
            routeAuthority = routeAuthority,
            quickAlarmScheduler = quickAlarmScheduler,
            holidayReconcileCoordinator = holidayReconcileCoordinator,
            upcomingCoordinator = upcomingCoordinator,
            alarmRepository = h.alarmRepo,
            directBootNormalProjectorProvider = directBootNormalProjector?.let { javax.inject.Provider { it } },
            sessionRuntimeBridgeAuthority = authority,
            alarmSessionRepository = h.sessionRepo,
            alarmSessionTransitionEngine = h.engine,
            alarmSessionRuntimeBridge = h.bridge,
            scheduleAuthorityOwnerProvider = scheduleAuthorityOwnerProvider,
            restoreJournalCoordinator = restoreJournalCoordinator,
            preferencesManager = preferencesManager
        ).apply {
            canonicalWallClockProvider = { baseWallMs }
            canonicalElapsedRealtimeProvider = { baseElapsedMs }
            canonicalBootCountProvider = { baseBootCount }
        }
    }

    private suspend fun ensureMeta(db: AlarmDatabase, restoreEpoch: Long = 7L) {
        db.scheduleAuthorityDao().insertMeta(
            ScheduleAuthorityMeta(
                id = 1,
                restoreEpoch = restoreEpoch,
                bootstrapState = "INITIALIZED"
            )
        )
    }

    private suspend fun insertNormalAlarm(
        db: AlarmDatabase,
        id: Long,
        generation: Int = 1,
        revision: Int = 1,
        nextTriggerTime: Long = baseWallMs + 86_400_000L,
        repeating: Boolean = true,
        enabled: Boolean = true,
        restoreEpoch: Long = 7L
    ): Alarm {
        ensureMeta(db, restoreEpoch)
        val alarm = Alarm(
            id = id,
            hour = 7,
            minute = 30,
            repeatDays = if (repeating) DayOfWeek.entries.toSet() else emptySet(),
            scheduleKind = if (repeating) Alarm.SCHEDULE_KIND_REPEATING else Alarm.SCHEDULE_KIND_ONE_TIME,
            isEnabled = enabled,
            label = "Alarm-$id",
            kind = Alarm.KIND_NORMAL,
            nextTriggerTime = nextTriggerTime,
            generation = generation,
            revision = revision,
            snoozeDurationMinutes = 10,
            maxSnoozeCount = 3,
            wakeConfirmEnabled = false
        )
        db.alarmDao().insert(alarm)
        return alarm
    }

    private suspend fun admitFiringSession(
        h: Harness,
        alarm: Alarm,
        scheduledAt: Long = baseWallMs - 10_000L,
        nowWall: Long = baseWallMs - 10_000L,
        elapsedMs: Long = baseElapsedMs - 10_000L
    ): AlarmSessionEntity {
        val out = h.bridge.onStart(
            BridgeStartRequest(
                alarm = alarm,
                settings = AppSettings(autoSilenceMinutes = 15),
                effectiveNormalAutoSilenceMinutes = 15,
                fireId = AlarmIncidentEvent.fireIdFor(alarm.id, scheduledAt),
                canonicalBaseTriggerMs = scheduledAt,
                scheduledTargetEpochMs = scheduledAt,
                nowWallClockMs = nowWall,
                elapsedRealtimeMs = elapsedMs,
                bootCount = baseBootCount,
                incomingExpectedGeneration = alarm.generation
            )
        ) as SessionBridgeOutcome.CanonicalResult
        return (out.outcome as SessionTransitionOutcome.Success).session
    }

    private suspend fun armAndTransitionToSnoozed(
        h: Harness,
        alarm: Alarm,
        snoozeTargetMs: Long,
        snoozeToken: String,
        snoozeWallMs: Long = baseWallMs - 5_000L,
        snoozeElapsedMs: Long = baseElapsedMs - 5_000L,
        sessionBootCount: Long = baseBootCount,
        electBeforeSnooze: Boolean = true
    ): AlarmSessionEntity {
        val out = h.bridge.onStart(
            BridgeStartRequest(
                alarm = alarm,
                settings = AppSettings(autoSilenceMinutes = 15),
                effectiveNormalAutoSilenceMinutes = 15,
                fireId = AlarmIncidentEvent.fireIdFor(alarm.id, snoozeWallMs - 5_000L),
                canonicalBaseTriggerMs = snoozeWallMs - 5_000L,
                scheduledTargetEpochMs = snoozeWallMs - 5_000L,
                nowWallClockMs = snoozeWallMs - 5_000L,
                elapsedRealtimeMs = snoozeElapsedMs - 5_000L,
                bootCount = sessionBootCount,
                incomingExpectedGeneration = alarm.generation
            )
        ) as SessionBridgeOutcome.CanonicalResult
        val firing = (out.outcome as SessionTransitionOutcome.Success).session
        val armOutcome = h.scheduler.scheduleCanonicalSnoozeTokenized(
            bridgeAuthority = activeAuthority,
            request = CanonicalSnoozeScheduleRequest(
                sessionId = firing.sessionId,
                sessionAdmissionKey = firing.admissionKey,
                alarmId = alarm.id,
                snoozeAtMillis = snoozeTargetMs,
                snoozeIssueToken = snoozeToken,
                originalFireId = firing.fireId,
                originalScheduledAt = firing.canonicalBaseTriggerMs,
                expectedAlarmGeneration = alarm.generation,
                expectedSessionRevision = firing.revision,
                nowMs = snoozeWallMs - 1_000L
            )
        )
        assertTrue("Expected Armed snooze PI, got $armOutcome", armOutcome is CanonicalSnoozeArmOutcome.Armed)

        val lease = if (electBeforeSnooze) {
            (h.bridge.electForegroundOwner(
                nowWallClockMs = snoozeWallMs,
                elapsedRealtimeMs = snoozeElapsedMs,
                bootCount = sessionBootCount
            ) as LifoForegroundElectionResult.ForegroundOwner).ownerLease
        } else {
            null
        }

        val res = h.bridge.onSnooze(
            BridgeSnoozeRequest(
                sessionId = firing.sessionId,
                expectedVersion = firing.sessionVersion,
                expectedState = AlarmSessionState.FIRING.name,
                expectedAdmissionKey = firing.admissionKey,
                expectedGeneration = alarm.generation,
                expectedRevision = firing.revision,
                nowWallClockMs = snoozeWallMs,
                elapsedRealtimeMs = snoozeElapsedMs,
                bootCount = sessionBootCount,
                targetRefireEpochMs = snoozeTargetMs,
                osRegistrationProof = OsSnoozeRegistrationProof.Proven(snoozeTargetMs, snoozeToken),
                expectedOwnerLease = lease
            )
        ) as SessionBridgeOutcome.CanonicalResult
        return (res.outcome as SessionTransitionOutcome.Success).session
    }

    private fun lookupSnoozePi(alarmId: Long, token: String): PendingIntent? {
        val intent = Intent(context, AlarmReceiver::class.java).apply {
            action = "com.sysadmindoc.alarmclock.ALARM_FIRE"
            data = Uri.parse("alarmclock://alarm/issue?alarmId=$alarmId&token=${Uri.encode(token)}")
        }
        return PendingIntent.getBroadcast(
            context,
            80001,
            intent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun writeJournal(phase: String) {
        val snapshotJson = """{"settings":{},"alarms":[],"groups":[]}"""
        val formatVersion = RestoreJournalCoordinator.CURRENT_FORMAT_VERSION
        val payloadToHash = "$formatVersion:$phase:$snapshotJson"
        val checksum = MessageDigest.getInstance("SHA-256")
            .digest(payloadToHash.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        val json = JSONObject().apply {
            put("formatVersion", formatVersion)
            put("transactionId", UUID.randomUUID().toString())
            put("phase", phase)
            put("createdAt", System.currentTimeMillis())
            put("snapshotJson", snapshotJson)
            put("checksum", checksum)
        }
        File(context.filesDir, RestoreJournalCoordinator.JOURNAL_FILENAME).writeText(json.toString())
    }

    private fun writePreparedJournal() {
        writeJournal(RestoreJournalCoordinator.PHASE_PREPARED)
    }

    private fun writeCommittedJournal() {
        writeJournal(RestoreJournalCoordinator.PHASE_COMMITTED)
    }

    private fun writeCorruptJournal() {
        File(context.filesDir, RestoreJournalCoordinator.JOURNAL_FILENAME).writeText("{corrupt-journal")
    }

    private fun clearJournalFiles() {
        File(context.filesDir, RestoreJournalCoordinator.JOURNAL_FILENAME).delete()
        File(context.filesDir, "${RestoreJournalCoordinator.JOURNAL_FILENAME}.bak").delete()
    }

    private fun clearDePrefs() {
        context.createDeviceProtectedStorageContext()
            .getSharedPreferences(DirectBootDeliveryLedger.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    private fun clearMissedPrefs() {
        context.getSharedPreferences("missed_alarm_state", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    private fun clearDbPath(name: String) {
        val f = context.getDatabasePath(name)
        if (f.exists()) f.delete()
        File("${f.absolutePath}-wal").delete()
        File("${f.absolutePath}-shm").delete()
    }

    @Suppress("DEPRECATION")
    private fun clearScheduledAlarms() {
        val shadowAm = shadowOf(context.getSystemService(Context.ALARM_SERVICE) as AlarmManager)
        while (shadowAm.peekNextScheduledAlarm() != null) {
            shadowAm.getNextScheduledAlarm()
        }
    }

    private fun drainStartedIntents() {
        val shadowApp = shadowOf(app)
        while (shadowApp.nextStartedActivity != null) Unit
        while (shadowApp.nextStartedService != null) Unit
    }

    private fun initTestWorkManager(
        executor: Executor,
        factoryOverride: (Context, WorkerParameters) -> BootRescheduleWorker?
    ) {
        val wmFactory = object : WorkerFactory() {
            override fun createWorker(
                appContext: Context,
                workerClassName: String,
                workerParameters: WorkerParameters
            ): ListenableWorker? {
                if (workerClassName != BootRescheduleWorker::class.java.name) return null
                return factoryOverride(appContext, workerParameters)
            }
        }
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration.Builder()
                .setExecutor(executor)
                .setTaskExecutor(executor)
                .setWorkerFactory(wmFactory)
                .build()
        )
    }

    // ------------------------------------------------------------------------
    // T01: Canonical 6-step order & all system entrypoints converge
    // ------------------------------------------------------------------------
    @Test
    fun T01_canonicalSixStepOrder_and_allSystemEntrypointsConverge() = runBlocking {
        val h = openHarness(activeAuthority)
        val entryActions = listOf(
            BootRescheduleWorker.ACTION_PROCESS_START,
            Intent.ACTION_USER_UNLOCKED,
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED,
            BootRescheduleWorker.ACTION_RESTORE_FINALIZED
        )
        val expectedOrder = listOf(
            CanonicalRecoveryStep.STEP_1_CE_DB_RESTORE_GATE,
            CanonicalRecoveryStep.STEP_2_DE_CE_HEALTH_HANDOFF,
            CanonicalRecoveryStep.STEP_3_SESSION_RECOVERY,
            CanonicalRecoveryStep.STEP_4_LIFO_OWNERSHIP,
            CanonicalRecoveryStep.STEP_5_NORMAL_QUICK_PROJECTION,
            CanonicalRecoveryStep.STEP_6_OUTCOME_AGGREGATION
        )

        for (action in entryActions) {
            val observedSteps = mutableListOf<CanonicalRecoveryStep>()
            val worker = buildWorker(
                h = h,
                authority = activeAuthority,
                sourceAction = action,
                forceRecalculate = (action == Intent.ACTION_TIME_CHANGED || action == Intent.ACTION_TIMEZONE_CHANGED)
            ).apply {
                onCanonicalRecoveryStep = { observedSteps.add(it) }
            }
            val result = worker.doWork()
            assertEquals("Action $action must succeed", ListenableWorker.Result.success(), result)
            assertEquals("Action $action must execute canonical 6 steps in order", expectedOrder, observedSteps)
            assertEquals(expectedOrder, worker.lastCanonicalRecoverySummary?.executedSteps)
        }

        val enqueuedRequests = CopyOnWriteArrayList<Pair<String, Boolean>>()
        initTestWorkManager(
            executor = SynchronousExecutor(),
            factoryOverride = { appContext, params ->
                enqueuedRequests.add(
                    params.inputData.getString("source_action").orEmpty() to
                        params.inputData.getBoolean("force_recalculate", false)
                )
                BootRescheduleWorker(
                    context = appContext,
                    workerParams = params,
                    alarmScheduler = mockk<AlarmScheduler>(relaxed = true).also {
                        coEvery { it.rescheduleAllInBatches(any(), any()) } returns ScheduleOutcome.BatchResult(0, 0, 0, 0, emptyMap())
                    },
                    sessionRuntimeBridgeAuthority = activeAuthority
                ).apply {
                    allowPartialCanonicalTestHarness = true
                }
            }
        )

        val receiver = BootReceiver().apply { testScope = CoroutineScope(Dispatchers.Unconfined) }
        receiver.onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        receiver.onReceive(context, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
        receiver.onReceive(context, Intent(Intent.ACTION_TIME_CHANGED))
        receiver.onReceive(context, Intent(Intent.ACTION_TIMEZONE_CHANGED))
        // LOCKED_BOOT_COMPLETED delegates to DirectBoot and MUST NOT enqueue BootRescheduleWorker
        receiver.onReceive(context, Intent(Intent.ACTION_LOCKED_BOOT_COMPLETED))

        val realApp = app as AlarmClockApp
        realApp.dispatchCanonicalStartupRecovery(
            WakeConfirmOccurrenceStore.RecoveryTrigger.PROCESS_DEATH,
            RecoveryOutcome.NONE,
            activeAuthority
        )
        realApp.dispatchCanonicalStartupRecovery(
            WakeConfirmOccurrenceStore.RecoveryTrigger.UNLOCK,
            RecoveryOutcome.NONE,
            activeAuthority
        )
        // If restore already recovered/enqueued POST_RESTORE_WORK_NAME, skip duplicate startup enqueue
        realApp.dispatchCanonicalStartupRecovery(
            WakeConfirmOccurrenceStore.RecoveryTrigger.PROCESS_DEATH,
            RecoveryOutcome.RECOVERED_NEW,
            activeAuthority
        )
        // Production OFF: AlarmClockApp does NOT dispatch canonical startup enqueue
        realApp.dispatchCanonicalStartupRecovery(
            WakeConfirmOccurrenceStore.RecoveryTrigger.PROCESS_DEATH,
            RecoveryOutcome.NONE,
            inactiveAuthority
        )

        withTimeout(5_000L) {
            while (enqueuedRequests.size < 6) delay(10L)
        }
        delay(50L)

        assertEquals(
            listOf(
                Intent.ACTION_BOOT_COMPLETED to false,
                Intent.ACTION_MY_PACKAGE_REPLACED to false,
                Intent.ACTION_TIME_CHANGED to true,
                Intent.ACTION_TIMEZONE_CHANGED to true,
                BootRescheduleWorker.ACTION_PROCESS_START to false,
                Intent.ACTION_USER_UNLOCKED to false
            ),
            enqueuedRequests.toList()
        )
    }

    // ------------------------------------------------------------------------
    // T02: Duplicate/concurrent entrypoint enqueue serializes on canonical path (APPEND_OR_REPLACE)
    //      and preserves legacy REPLACE on Bridge OFF + isolated POST_RESTORE_WORK_NAME chain (F30)
    // ------------------------------------------------------------------------
    @Test
    fun T02_duplicateAndConcurrentEnqueue_doesNotCancelInFlightWorker() = runBlocking {
        val h = openHarness(activeAuthority)
        val firstStarted = CountDownLatch(1)
        val allowFirstFinish = CountDownLatch(1)
        val completedActions = CopyOnWriteArrayList<String>()
        val singleThreadExecutor = Executors.newSingleThreadExecutor()

        try {
            (app as? AlarmClockApp)?.testCanonicalBridgeAuthorityOverride = activeAuthority
            initTestWorkManager(
                executor = singleThreadExecutor,
                factoryOverride = { appContext, params ->
                    val action = params.inputData.getString("source_action").orEmpty()
                    BootRescheduleWorker(
                        context = appContext,
                        workerParams = params,
                        alarmScheduler = h.scheduler,
                        quickAlarmScheduler = QuickAlarmScheduler(appContext, h.alarmRepo),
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
                        preferencesManager = h.prefs
                    ).apply {
                        canonicalWallClockProvider = { baseWallMs }
                        canonicalElapsedRealtimeProvider = { baseElapsedMs }
                        canonicalBootCountProvider = { baseBootCount }
                        onCanonicalRecoveryStep = { step ->
                            if (action == Intent.ACTION_BOOT_COMPLETED &&
                                step == CanonicalRecoveryStep.STEP_3_SESSION_RECOVERY
                            ) {
                                firstStarted.countDown()
                                allowFirstFinish.await(5, TimeUnit.SECONDS)
                            }
                            if (step == CanonicalRecoveryStep.STEP_6_OUTCOME_AGGREGATION) {
                                completedActions.add(action)
                            }
                        }
                    }
                }
            )

            BootRescheduleWorker.enqueue(context, Intent.ACTION_BOOT_COMPLETED, forceRecalculate = false)
            assertTrue("First worker must enter Step 3", firstStarted.await(5, TimeUnit.SECONDS))

            // Duplicate / concurrent entrypoint arrives mid-execution under active Bridge -> APPEND_OR_REPLACE
            BootRescheduleWorker.enqueue(context, Intent.ACTION_TIME_CHANGED, forceRecalculate = true)

            val infosMidFlight = WorkManager.getInstance(context)
                .getWorkInfosForUniqueWork(BootRescheduleWorker.WORK_NAME)
                .get()
            assertTrue(
                "In-flight worker MUST NOT be cancelled on duplicate enqueue (APPEND_OR_REPLACE)",
                infosMidFlight.none { it.state == WorkInfo.State.CANCELLED }
            )

            allowFirstFinish.countDown()
            withTimeout(5_000L) {
                while (completedActions.size < 2) delay(10L)
            }
            assertEquals(
                listOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_TIME_CHANGED),
                completedActions.toList()
            )

            // Part B (F30): Bridge OFF uses legacy REPLACE on WORK_NAME while POST_RESTORE_WORK_NAME stays isolated
            val legacyFirstStarted = CountDownLatch(1)
            val allowLegacyFinish = CountDownLatch(1)
            val postRestoreFinished = CountDownLatch(1)
            val legacyCompleted = CopyOnWriteArrayList<String>()
            val legacyExecutor = Executors.newSingleThreadExecutor()
            try {
                (app as? AlarmClockApp)?.testCanonicalBridgeAuthorityOverride = inactiveAuthority
                initTestWorkManager(
                    executor = legacyExecutor,
                    factoryOverride = { appContext, params ->
                        val action = params.inputData.getString("source_action").orEmpty()
                        val workerAuth = if (action == BootRescheduleWorker.ACTION_RESTORE_FINALIZED) {
                            activeAuthority
                        } else {
                            inactiveAuthority
                        }
                        BootRescheduleWorker(
                            context = appContext,
                            workerParams = params,
                            alarmScheduler = h.scheduler,
                            quickAlarmScheduler = QuickAlarmScheduler(appContext, h.alarmRepo),
                            alarmRepository = h.alarmRepo,
                            sessionRuntimeBridgeAuthority = workerAuth,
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
                            preferencesManager = h.prefs
                        ).apply {
                            canonicalWallClockProvider = { baseWallMs }
                            canonicalElapsedRealtimeProvider = { baseElapsedMs }
                            canonicalBootCountProvider = { baseBootCount }
                            if (action == Intent.ACTION_BOOT_COMPLETED) {
                                legacyFirstStarted.countDown()
                                allowLegacyFinish.await(5, TimeUnit.SECONDS)
                            }
                            onCanonicalRecoveryStep = { step ->
                                if (action == BootRescheduleWorker.ACTION_RESTORE_FINALIZED &&
                                    step == CanonicalRecoveryStep.STEP_6_OUTCOME_AGGREGATION
                                ) {
                                    postRestoreFinished.countDown()
                                }
                            }
                            legacyCompleted.add(action)
                        }
                    }
                )

                BootRescheduleWorker.enqueue(context, Intent.ACTION_BOOT_COMPLETED, forceRecalculate = false)
                assertTrue("Bridge OFF worker must start", legacyFirstStarted.await(5, TimeUnit.SECONDS))
                val firstLegacyWork = WorkManager.getInstance(context)
                    .getWorkInfosForUniqueWork(BootRescheduleWorker.WORK_NAME)
                    .get()
                    .single()

                // Post-restore isolated chain enqueued before WORK_NAME REPLACE
                val postOutcome = BootRescheduleWorker.enqueuePostRestoreRecovery(context)
                assertEquals(BootRescheduleWorker.PostRestoreEnqueueOutcome.Enqueued, postOutcome)

                // Bridge OFF duplicate enqueue MUST use ExistingWorkPolicy.REPLACE (cancelling prior WORK_NAME item)
                BootRescheduleWorker.enqueue(context, Intent.ACTION_TIME_CHANGED, forceRecalculate = true)

                val replacedLegacyWork = WorkManager.getInstance(context)
                    .getWorkInfoById(firstLegacyWork.id)
                    .get()
                assertTrue(
                    "Bridge OFF enqueue MUST use REPLACE and cancel/replace existing WORK_NAME work (state=${replacedLegacyWork?.state})",
                    replacedLegacyWork == null || replacedLegacyWork.state == WorkInfo.State.CANCELLED
                )
                val workInfosLegacy = WorkManager.getInstance(context)
                    .getWorkInfosForUniqueWork(BootRescheduleWorker.WORK_NAME)
                    .get()
                assertTrue(
                    "Active WORK_NAME queue MUST point only to replacement work after REPLACE",
                    workInfosLegacy.size == 1 && workInfosLegacy.none { it.id == firstLegacyWork.id }
                )

                val postRestoreInfos = WorkManager.getInstance(context)
                    .getWorkInfosForUniqueWork(BootRescheduleWorker.POST_RESTORE_WORK_NAME)
                    .get()
                assertTrue(
                    "POST_RESTORE_WORK_NAME chain MUST remain isolated and uncancelled by WORK_NAME REPLACE",
                    postRestoreInfos.isNotEmpty() && postRestoreInfos.none { it.state == WorkInfo.State.CANCELLED }
                )

                allowLegacyFinish.countDown()
                assertTrue("Post-restore work must still run", postRestoreFinished.await(5, TimeUnit.SECONDS))
                assertTrue(legacyCompleted.contains(BootRescheduleWorker.ACTION_RESTORE_FINALIZED))
                withTimeout(5_000L) {
                    while (
                        WorkManager.getInstance(context)
                            .getWorkInfosForUniqueWork(BootRescheduleWorker.POST_RESTORE_WORK_NAME)
                            .get()
                            .any { !it.state.isFinished } ||
                        WorkManager.getInstance(context)
                            .getWorkInfosForUniqueWork(BootRescheduleWorker.WORK_NAME)
                            .get()
                            .any { !it.state.isFinished }
                    ) {
                        delay(10L)
                    }
                }
            } finally {
                allowLegacyFinish.countDown()
                legacyExecutor.shutdownNow()
                legacyExecutor.awaitTermination(2, TimeUnit.SECONDS)
            }
        } finally {
            (app as? AlarmClockApp)?.testCanonicalBridgeAuthorityOverride = null
            allowFirstFinish.countDown()
            WorkManagerTestInitHelper.initializeTestWorkManager(
                context,
                Configuration.Builder()
                    .setExecutor(SynchronousExecutor())
                    .setTaskExecutor(SynchronousExecutor())
                    .build()
            )
            singleThreadExecutor.shutdownNow()
            singleThreadExecutor.awaitTermination(2, TimeUnit.SECONDS)
        }
    }

    // ------------------------------------------------------------------------
    // T03: Step 1 gates — CE locked retries boundedly; newer DB schema fails immediately
    // ------------------------------------------------------------------------
    @Test
    fun T03_step1Gates_ceLockedRetries_and_incompatibleSchemaFailsImmediately() = runBlocking {
        val h = openHarness(activeAuthority)

        // Part A: CE locked
        shadowOf(context.getSystemService(UserManager::class.java)).setUserUnlocked(false)
        val lockedRetryWorker = buildWorker(h, activeAuthority, runAttemptCount = 0)
        assertEquals(ListenableWorker.Result.retry(), lockedRetryWorker.doWork())
        assertEquals(
            listOf(CanonicalRecoveryStep.STEP_1_CE_DB_RESTORE_GATE),
            lockedRetryWorker.lastCanonicalRecoverySummary?.executedSteps
        )
        assertEquals(false, lockedRetryWorker.lastCanonicalRecoverySummary?.ceUnlocked)

        val lockedExhaustedWorker = buildWorker(h, activeAuthority, runAttemptCount = 3)
        assertEquals(ListenableWorker.Result.failure(), lockedExhaustedWorker.doWork())

        // Part B: Incompatible newer DB schema
        shadowOf(context.getSystemService(UserManager::class.java)).setUserUnlocked(true)
        (app as? AlarmClockApp)?.onTerminate()
        runCatching {
            dagger.hilt.android.EntryPointAccessors
                .fromApplication(app, AlarmClockApp.AppEntryPoint::class.java)
                .alarmDatabase()
                .close()
        }
        clearDbPath("alarm_clock.db")
        val dbPath = context.getDatabasePath("alarm_clock.db")
        dbPath.parentFile?.mkdirs()
        SQLiteDatabase.openOrCreateDatabase(dbPath, null).use { sqlDb ->
            sqlDb.version = AlarmDatabase.VERSION + 1
        }
        val schemaWorker = buildWorker(h, activeAuthority, runAttemptCount = 0)
        assertEquals(ListenableWorker.Result.failure(), schemaWorker.doWork())
        assertEquals(
            listOf(CanonicalRecoveryStep.STEP_1_CE_DB_RESTORE_GATE),
            schemaWorker.lastCanonicalRecoverySummary?.executedSteps
        )
        assertEquals(false, schemaWorker.lastCanonicalRecoverySummary?.dbCompatible)
    }

    // ------------------------------------------------------------------------
    // T04: Step 1 Restore Fence (PHASE_PREPARED) gates all steps with 0 mutations
    // ------------------------------------------------------------------------
    @Test
    fun T04_step1RestorePreparedFence_gatesAllLaterStepsWithZeroMutations() = runBlocking {
        val h = openHarness(activeAuthority)
        val alarm = insertNormalAlarm(h.db, id = 901L)
        val token = "tok-fence-${UUID.randomUUID()}"
        val snoozed = armAndTransitionToSnoozed(h, alarm, baseWallMs + 600_000L, token)
        writePreparedJournal()

        val worker = buildWorker(h, activeAuthority)
        val res = worker.doWork()

        assertEquals(ListenableWorker.Result.success(), res)
        assertTrue(worker.lastCanonicalRecoverySummary?.blockedByRestoreFence == true)
        assertFalse(
            "Restore Fence MUST NOT be reported as clean completion",
            worker.lastCanonicalRecoverySummary?.isCleanCompletion == true
        )
        assertEquals(
            listOf(CanonicalRecoveryStep.STEP_1_CE_DB_RESTORE_GATE),
            worker.lastCanonicalRecoverySummary?.executedSteps
        )
        assertEquals(
            CanonicalSnoozeRecoverySweepOutcome.BlockedByRestoreFence("RESTORE_PREPARED_FENCE"),
            worker.lastCanonicalSnoozeRecoveryOutcome
        )
        // Session & OS witness completely untouched
        assertEquals(AlarmSessionState.SNOOZED.name, h.sessionRepo.getSessionById(snoozed.sessionId)?.sessionState)
        assertNotNull(lookupSnoozePi(alarm.id, token))
    }

    // ------------------------------------------------------------------------
    // T05: Step 2 DE/CE corrupt delivery ledger fails closed, blocks DE/CE-dependent effects,
    //      denies LIFO owner lease, allows independently safe CE work, and retries boundedly (F31)
    // ------------------------------------------------------------------------
    @Test
    fun T05_step2DeCeCorruptLedger_surfacesFailureAndAggregatesBoundedRetry() = runBlocking {
        val h = openHarness(activeAuthority)
        val alarm = insertNormalAlarm(h.db, id = 909L)
        admitFiringSession(h, alarm)

        context.createDeviceProtectedStorageContext()
            .getSharedPreferences(DirectBootDeliveryLedger.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(DirectBootDeliveryLedger.KEY_DELIVERY_LEDGER_PAYLOAD, "{corrupt-json")
            .commit()

        val ownerRoute = mockk<ProductionSchedulingRouteAuthority>().apply {
            every { isOwnerRouteActive() } returns true
        }
        val mockProjector = mockk<com.sysadmindoc.alarmclock.directboot.DirectBootNormalProjector>(relaxed = true).apply {
            coEvery { project(any<Long>()) } returns
                mockk<com.sysadmindoc.alarmclock.directboot.DirectBootNormalProjectionResult.Success>(relaxed = true)
        }
        val mockQuick = mockk<QuickAlarmScheduler>(relaxed = true).apply {
            coEvery { reconcileQuickAlarms(any(), any(), any()) } returns QuickReconcileReport()
        }
        val mockHoliday = mockk<HolidayReconcileCoordinator>(relaxed = true).apply {
            every { clockMillis } returns { baseWallMs }
            coEvery { reconcile(any(), any(), any(), any()) } returns HolidayReconcileResult.Success(0, isNoOp = true)
        }
        val mockUpcoming = mockk<UpcomingScheduleReconcileCoordinator>(relaxed = true)

        val workerAttempt0 = buildWorker(
            h = h,
            authority = activeAuthority,
            runAttemptCount = 0,
            quickAlarmScheduler = mockQuick,
            holidayReconcileCoordinator = mockHoliday,
            upcomingCoordinator = mockUpcoming,
            directBootNormalProjector = mockProjector,
            routeAuthority = ownerRoute
        )
        assertEquals(ListenableWorker.Result.retry(), workerAttempt0.doWork())
        val summary0 = workerAttempt0.lastCanonicalRecoverySummary!!
        assertNotNull("Expected deCeHandoffError, summary=$summary0", summary0.deCeHandoffError)
        assertTrue("DE/CE-dependent effects MUST be blocked when DE/CE evidence is corrupt", summary0.deCeDependentEffectsBlocked)
        assertNull("Quick report MUST be null (deferred) when DE/CE is corrupt", summary0.quickReport)
        assertNull("Normal batch result MUST be null (deferred) when DE/CE is corrupt", summary0.batchResult)
        assertNull("Projection outcome MUST be null (skipped) when DE/CE is corrupt", summary0.projectionOutcome)
        assertFalse(summary0.isCleanCompletion)
        assertTrue(
            "LIFO owner lease MUST NOT be granted when DE/CE witness is corrupt, was ${summary0.lifoElectionResult}",
            summary0.lifoElectionResult is LifoForegroundElectionResult.BlockedByUnknownOrQuarantine
        )
        // DE/CE-dependent OS registrations/cancellations/Quick reconcile/projection MUST NOT execute
        coVerify(exactly = 0) { mockQuick.reconcileQuickAlarms(any(), any(), any()) }
        coVerify(exactly = 0) { mockProjector.project(any<Long>()) }
        coVerify(exactly = 0) { mockUpcoming.reconcileAll(any(), any(), any(), any(), any(), any(), any(), any()) }
        // Independently safe CE work MUST continue
        coVerify(exactly = 1) { mockUpcoming.invalidateAll(any()) }
        coVerify(exactly = 1) { mockHoliday.reconcile(any(), any(), any(), any()) }

        val workerAttempt3 = buildWorker(h, activeAuthority, runAttemptCount = 3)
        assertEquals(ListenableWorker.Result.failure(), workerAttempt3.doWork())
        assertNotNull(workerAttempt3.lastCanonicalRecoverySummary?.deCeHandoffError)
        assertFalse(workerAttempt3.lastCanonicalRecoverySummary!!.isCleanCompletion)
    }

    // ------------------------------------------------------------------------
    // T06: KNO-164 residual integration risk — process-recreation Lease/ABA rejection
    // ------------------------------------------------------------------------
    @Test
    fun T06_processRecreation_rejectsStaleProcessLeaseEvenAtMatchingEpoch1() = runBlocking {
        val h1 = openHarness(activeAuthority)
        val alarm = insertNormalAlarm(h1.db, id = 902L)
        val session = admitFiringSession(h1, alarm, nowWall = baseWallMs - 10_000L)

        // Process 1 elects owner -> lease has ownerEpoch = 1L and bridgeInstanceToken = token1
        val election1 = h1.bridge.electForegroundOwner(baseWallMs - 5_000L, baseElapsedMs - 5_000L, baseBootCount)
            as LifoForegroundElectionResult.ForegroundOwner
        val staleProcess1Lease = election1.ownerLease
        assertEquals(1L, staleProcess1Lease.ownerEpoch)
        assertTrue(staleProcess1Lease.bridgeInstanceToken.isNotBlank())

        // Process 2 starts fresh AlarmSessionRuntimeBridge instance (ownerEpoch also starts at 1L!)
        val h2 = openHarness(activeAuthority)
        assertFalse(
            "Lease from previous process MUST be invalid on new Bridge instance",
            h2.bridge.isOwnerLeaseCurrent(staleProcess1Lease)
        )

        // Pre-election operation with stale Process-1 lease fails closed (does not bypass via epoch 1 match)
        val preElectionRejected = h2.bridge.onStop(
            BridgeTerminalRequest(
                sessionId = session.sessionId,
                expectedVersion = session.sessionVersion,
                expectedState = AlarmSessionState.FIRING.name,
                expectedAdmissionKey = session.admissionKey,
                expectedGeneration = alarm.generation,
                expectedRevision = alarm.revision,
                nowWallClockMs = baseWallMs,
                elapsedRealtimeMs = baseElapsedMs,
                bootCount = baseBootCount,
                expectedOwnerLease = staleProcess1Lease
            )
        )
        assertTrue(
            "Process 1 lease MUST be rejected as STALE_OR_INVALID_OWNER_LEASE, got $preElectionRejected",
            preElectionRejected is SessionBridgeOutcome.FailClosedRejected
        )

        // BootRescheduleWorker Step 4 elects new Process-2 owner (ownerEpoch is ALSO 1L!)
        val worker = buildWorker(h2, activeAuthority, sourceAction = BootRescheduleWorker.ACTION_PROCESS_START)
        assertEquals(ListenableWorker.Result.success(), worker.doWork())
        val process2Owner = worker.lastCanonicalRecoverySummary?.lifoElectionResult
            as LifoForegroundElectionResult.ForegroundOwner
        assertEquals(1L, process2Owner.ownerLease.ownerEpoch)
        assertTrue(process2Owner.ownerLease.bridgeInstanceToken != staleProcess1Lease.bridgeInstanceToken)

        // Old Process-1 lease STILL rejected after Process-2 election even though epoch == 1L & sessionId matches!
        assertFalse(h2.bridge.isOwnerLeaseCurrent(staleProcess1Lease))
        val stalePostElection = h2.bridge.onStop(
            BridgeTerminalRequest(
                sessionId = session.sessionId,
                expectedVersion = session.sessionVersion,
                expectedState = AlarmSessionState.FIRING.name,
                expectedAdmissionKey = session.admissionKey,
                expectedGeneration = alarm.generation,
                expectedRevision = alarm.revision,
                nowWallClockMs = baseWallMs,
                elapsedRealtimeMs = baseElapsedMs,
                bootCount = baseBootCount,
                expectedOwnerLease = staleProcess1Lease
            )
        )
        assertTrue(stalePostElection is SessionBridgeOutcome.FailClosedRejected)

        // Fresh Process-2 lease succeeds
        val freshDismiss = h2.bridge.onStop(
            BridgeTerminalRequest(
                sessionId = session.sessionId,
                expectedVersion = session.sessionVersion,
                expectedState = AlarmSessionState.FIRING.name,
                expectedAdmissionKey = session.admissionKey,
                expectedGeneration = alarm.generation,
                expectedRevision = alarm.revision,
                nowWallClockMs = baseWallMs,
                elapsedRealtimeMs = baseElapsedMs,
                bootCount = baseBootCount,
                expectedOwnerLease = process2Owner.ownerLease
            )
        ) as SessionBridgeOutcome.CanonicalResult
        assertEquals(BridgeAction.STOP, freshDismiss.action)
        assertTrue(freshDismiss.outcome is SessionTransitionOutcome.Success)
    }

    // ------------------------------------------------------------------------
    // T07: KNO-163/164 unfinished commit/effect recovery & F32 Exact OS Recovery:
    //      A) missing OS snooze PI re-armed in Step 3
    //      B) PendingIntent PRESENT (FLAG_NO_CREATE != null) + AlarmManager OS slot MISSING
    //         still triggers KNO-163 EXACT_OS_REARM preserving token/target with 0 duplicate admissions
    // ------------------------------------------------------------------------
    @Test
    fun T07_unfinishedEffectRecovery_missingSnoozePiRearmedInStep3_andElectedSnoozedInStep4() = runBlocking {
        val h = openHarness(activeAuthority)
        val alarm = insertNormalAlarm(h.db, id = 903L, generation = 1, revision = 1, restoreEpoch = 7L)
        val targetSnoozeMs = baseWallMs + 600_000L
        val token = "tok-rearm-${UUID.randomUUID()}"
        val snoozed = armAndTransitionToSnoozed(h, alarm, targetSnoozeMs, token)

        // Part A: Simulate crash between DB SNOOZED commit and OS PendingIntent registration (PI missing)
        lookupSnoozePi(alarm.id, token)?.cancel()
        assertNull("Precondition: OS snooze PI must be absent", lookupSnoozePi(alarm.id, token))

        val owner = ScheduleAuthorityOwner(
            authorityDao = h.db.scheduleAuthorityDao(),
            mainSlotApplier = mockk(relaxed = true),
            exactPermissionChecker = { true }
        )
        val worker = buildWorker(
            h = h,
            authority = activeAuthority,
            sourceAction = BootRescheduleWorker.ACTION_PROCESS_START,
            scheduleAuthorityOwnerProvider = javax.inject.Provider { owner }
        )
        val res = worker.doWork()
        assertEquals(ListenableWorker.Result.success(), res)

        // Step 3a re-armed the missing tokenized snooze PI; Step 3b retained it cleanly
        assertNotNull("Step 3 MUST re-arm missing tokenized snooze PI", lookupSnoozePi(alarm.id, token))
        val summary = worker.lastCanonicalRecoverySummary!!
        assertEquals(1, summary.sessionCasSucceededCount)
        assertEquals(0, summary.sessionCasFailedCount)
        val sweep = summary.snoozeWitnessOutcome as CanonicalSnoozeRecoverySweepOutcome.Completed
        assertEquals(1, sweep.retainedCount)
        assertEquals(0, sweep.osRegistrationMissingCount)

        // Step 4 elects the SNOOZED session as LIFO foreground owner with isRingingEligible = false (F27)
        val elected = summary.lifoElectionResult as LifoForegroundElectionResult.ForegroundOwner
        assertEquals(snoozed.sessionId, elected.session.sessionId)
        assertEquals(AlarmSessionState.SNOOZED.name, elected.session.sessionState)
        assertFalse(elected.isRingingEligible)

        // Part B (F32): PendingIntent PRESENT (FLAG_NO_CREATE != null) + OS AlarmManager slot MISSING
        // Clean up alarm 903 session & witness rows so Part B evaluates alarm2 cleanly
        h.db.openHelper.writableDatabase.execSQL("DELETE FROM alarm_sessions")
        h.db.openHelper.writableDatabase.execSQL("DELETE FROM issued_occurrences")
        h.db.openHelper.writableDatabase.execSQL("DELETE FROM durable_operation_intent")
        clearScheduledAlarms()

        val alarm2 = insertNormalAlarm(h.db, id = 913L, generation = 1, revision = 1, restoreEpoch = 7L)
        val targetSnoozeMs2 = baseWallMs + 900_000L
        val token2 = "tok-rearm-slot-missing-${UUID.randomUUID()}"
        val snoozed2 = armAndTransitionToSnoozed(h, alarm2, targetSnoozeMs2, token2)

        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val shadowAm = shadowOf(alarmManager)
        val existingPi = lookupSnoozePi(alarm2.id, token2)
        assertNotNull("Precondition: tokenized PendingIntent must exist", existingPi)
        assertTrue(
            "Precondition: AlarmManager OS slot initially armed",
            shadowAm.scheduledAlarms.any { it.operation == existingPi }
        )

        // Evict ONLY the AlarmManager OS registration without calling existingPi.cancel()
        alarmManager.cancel(existingPi!!)
        assertNotNull(
            "Precondition (F32): PendingIntent MUST STILL EXIST (FLAG_NO_CREATE != null)",
            lookupSnoozePi(alarm2.id, token2)
        )
        assertTrue(
            "Precondition (F32): AlarmManager OS slot MUST BE MISSING",
            shadowAm.scheduledAlarms.none { it.operation == existingPi }
        )

        val sessionsBefore = h.sessionRepo.getActiveSessionsForAlarm(alarm2.id).size
        val occBefore = h.issuedDao.getOccurrencesByAlarmAndScheduledAt(alarm2.id, targetSnoozeMs2).size
        val intentsBefore = h.durableDao.getIntentsByAlarmId(alarm2.id).size

        val worker2 = buildWorker(
            h = h,
            authority = activeAuthority,
            sourceAction = BootRescheduleWorker.ACTION_PROCESS_START,
            scheduleAuthorityOwnerProvider = javax.inject.Provider { owner }
        )
        val res2 = worker2.doWork()
        assertEquals(ListenableWorker.Result.success(), res2)

        val summary2 = worker2.lastCanonicalRecoverySummary!!
        assertTrue(summary2.isCleanCompletion)
        assertEquals(
            "F32: PI presence alone MUST NOT skip EXACT_OS_REARM",
            1,
            summary2.sessionCasSucceededCount
        )
        assertEquals(0, summary2.sessionCasFailedCount)

        val rearmedPi = lookupSnoozePi(alarm2.id, token2)
        assertNotNull(rearmedPi)
        val rearmedSlot = shadowAm.scheduledAlarms.firstOrNull { it.operation == rearmedPi }
        assertNotNull("F32: AlarmManager OS slot MUST be re-armed even when PI existed", rearmedSlot)
        assertEquals("F32: Refire target timestamp MUST be preserved", targetSnoozeMs2, rearmedSlot!!.triggerAtTime)
        assertEquals("F32: Snooze issue token MUST be preserved", token2, h.bridge.findActiveSnoozeTokenForSession(snoozed2))

        val reloadedSession2 = h.sessionRepo.getSessionById(snoozed2.sessionId)!!
        assertEquals(AlarmSessionState.SNOOZED.name, reloadedSession2.sessionState)
        assertEquals(targetSnoozeMs2, reloadedSession2.refireEpochMs)
        assertEquals(snoozed2.sessionVersion, reloadedSession2.sessionVersion)

        // Zero duplicate admissions
        assertEquals(sessionsBefore, h.sessionRepo.getActiveSessionsForAlarm(alarm2.id).size)
        assertEquals(occBefore, h.issuedDao.getOccurrencesByAlarmAndScheduledAt(alarm2.id, targetSnoozeMs2).size)
        assertEquals(intentsBefore, h.durableDao.getIntentsByAlarmId(alarm2.id).size)
    }

    // ------------------------------------------------------------------------
    // T08: Terminal expired session cleans up exact snooze witness (R04) & promotes next LIFO session
    // ------------------------------------------------------------------------
    @Test
    fun T08_terminalExpiredSession_cleansUpExactWitnessInStep3_andPromotesNextLifoSessionInStep4() = runBlocking {
        val h = openHarness(activeAuthority)
        val alarmA = insertNormalAlarm(h.db, id = 904L)
        val alarmB = insertNormalAlarm(h.db, id = 905L)

        // Older Session A: FIRING (valid on current boot)
        val sessionA = admitFiringSession(
            h = h,
            alarm = alarmA,
            scheduledAt = baseWallMs - 10_000L,
            nowWall = baseWallMs - 10_000L,
            elapsedMs = baseElapsedMs - 10_000L
        )

        // Newer Session B (higher creationSequence): SNOOZED from prior boot (bootCount = baseBootCount - 1) -> CROSS_BOOT_UNCERTAIN_TIME
        val sessionB = armAndTransitionToSnoozed(
            h = h,
            alarm = alarmB,
            snoozeTargetMs = baseWallMs + 600_000L,
            snoozeToken = "tok-expired-b-${UUID.randomUUID()}",
            snoozeWallMs = baseWallMs - 5_000L,
            snoozeElapsedMs = baseElapsedMs - 5_000L,
            sessionBootCount = baseBootCount - 1L,
            electBeforeSnooze = false
        )
        val tokenB = h.bridge.findActiveSnoozeTokenForSession(sessionB)!!
        assertNotNull("Precondition: Session B PI must exist before recovery", lookupSnoozePi(alarmB.id, tokenB))

        val worker = buildWorker(h, activeAuthority, sourceAction = Intent.ACTION_BOOT_COMPLETED)
        val res = worker.doWork()
        assertEquals(ListenableWorker.Result.success(), res)

        // Step 3a terminated Session B -> COMPLETED; Step 3b R04 cancelled PI & revoked occurrence
        assertEquals(
            AlarmSessionState.COMPLETED.name,
            h.sessionRepo.getSessionById(sessionB.sessionId)?.sessionState
        )
        assertNull("R04 terminal cleanup MUST cancel lingering snooze PI", lookupSnoozePi(alarmB.id, tokenB))
        assertEquals(IssuedOccurrence.STATUS_REVOKED, h.issuedDao.getOccurrence(tokenB)?.status)

        // Step 4 promoted older valid Session A as LIFO owner
        val elected = worker.lastCanonicalRecoverySummary?.lifoElectionResult
            as LifoForegroundElectionResult.ForegroundOwner
        assertEquals(sessionA.sessionId, elected.session.sessionId)
        assertTrue(elected.isRingingEligible)
    }

    // ------------------------------------------------------------------------
    // T09: Step 6 Outcome aggregation retries boundedly (Quick, Batch, Projection, Holiday, CAS)
    // ------------------------------------------------------------------------
    @Test
    fun T09_step6OutcomeAggregation_retriesBoundedlyOnSubReportFailures() = runBlocking {
        val h = openHarness(activeAuthority)
        val upcomingOk = mockk<UpcomingScheduleReconcileCoordinator>(relaxed = true)

        // 1. QuickReconcileReport.failedAlarms non-empty -> retry (<3), failure (==3)
        val quickFail = mockk<QuickAlarmScheduler>(relaxed = true).apply {
            coEvery { reconcileQuickAlarms(any(), any(), any()) } returns QuickReconcileReport(
                failedAlarms = listOf(Alarm(id = 910L, kind = Alarm.KIND_QUICK))
            )
        }
        assertEquals(
            ListenableWorker.Result.retry(),
            buildWorker(h, activeAuthority, runAttemptCount = 1, quickAlarmScheduler = quickFail, upcomingCoordinator = upcomingOk).doWork()
        )
        assertEquals(
            ListenableWorker.Result.failure(),
            buildWorker(h, activeAuthority, runAttemptCount = 3, quickAlarmScheduler = quickFail, upcomingCoordinator = upcomingOk).doWork()
        )
        coVerify(exactly = 0) { upcomingOk.reconcileAll(any(), any(), any(), any(), any(), any(), any(), any()) }

        // 2. DirectBootNormalProjector failure -> retry (<3)
        val ownerRoute = mockk<ProductionSchedulingRouteAuthority>().apply {
            every { isOwnerRouteActive() } returns true
        }
        val failingProjector = mockk<com.sysadmindoc.alarmclock.directboot.DirectBootNormalProjector>().apply {
            coEvery { project(any<Long>()) } returns
                com.sysadmindoc.alarmclock.directboot.DirectBootNormalProjectionResult.DeCommitFailed("io error")
        }
        val workerProjRetry = buildWorker(
            h = h,
            authority = activeAuthority,
            runAttemptCount = 0,
            directBootNormalProjector = failingProjector,
            routeAuthority = ownerRoute
        )
        assertEquals(ListenableWorker.Result.retry(), workerProjRetry.doWork())

        // 3. Holiday PendingRetry -> retry (<3), failure (==3)
        val pendingHoliday = mockk<HolidayReconcileCoordinator>().apply {
            every { clockMillis } returns { baseWallMs }
            coEvery { reconcile(any(), any(), any(), any()) } returns
                HolidayReconcileResult.PendingRetry(1, IllegalStateException("holiday"))
        }
        val holidayRetryWorker = buildWorker(h, activeAuthority, runAttemptCount = 2, holidayReconcileCoordinator = pendingHoliday)
        assertEquals(ListenableWorker.Result.retry(), holidayRetryWorker.doWork())
        assertTrue(holidayRetryWorker.lastCanonicalRecoverySummary?.holidayResult is HolidayReconcileResult.PendingRetry)
        assertEquals(
            ListenableWorker.Result.failure(),
            buildWorker(h, activeAuthority, runAttemptCount = 3, holidayReconcileCoordinator = pendingHoliday).doWork()
        )

        // 4. CAS Failed in Step 3 -> retry
        val alarm = insertNormalAlarm(h.db, id = 911L)
        admitFiringSession(h, alarm)
        val failingCas = mockk<AuthoritativeSessionCasReconciler>().apply {
            coEvery {
                reconcileSessionCas(any(), any(), any(), any(), any(), any(), any(), any())
            } returns ReconcileCasResult.CasFailed("cas write error")
        }
        val workerCas = buildWorker(h, activeAuthority, runAttemptCount = 0).apply {
            testAuthoritativeSessionCasReconciler = failingCas
        }
        assertEquals(ListenableWorker.Result.retry(), workerCas.doWork())
        assertEquals(1, workerCas.lastCanonicalRecoverySummary?.sessionCasFailedCount)

        // 5. All clean -> Result.success() and calls upcomingCoordinator.reconcileAll()
        val cleanQuick = mockk<QuickAlarmScheduler>(relaxed = true).apply {
            coEvery { reconcileQuickAlarms(any(), any(), any()) } returns QuickReconcileReport()
        }
        val cleanWorker = buildWorker(h, activeAuthority, quickAlarmScheduler = cleanQuick, upcomingCoordinator = upcomingOk)
        assertEquals(ListenableWorker.Result.success(), cleanWorker.doWork())
        assertTrue(cleanWorker.lastCanonicalRecoverySummary!!.isCleanCompletion)
        coVerify(exactly = 1) { upcomingOk.reconcileAll(any(), any(), any(), any(), any(), any(), any(), any()) }

        // Clear session 911 for F31 Gate / Quarantine / Missing Dependency checks
        h.db.openHelper.writableDatabase.execSQL("DELETE FROM alarm_sessions")

        // 6. PHASE_COMMITTED without RestoreJournalCoordinator -> missing required dep, bounded retry, NOT success
        writeCommittedJournal()
        val committedMissingCoord0 = buildWorker(
            h,
            activeAuthority,
            runAttemptCount = 0,
            restoreJournalCoordinator = null,
            upcomingCoordinator = upcomingOk
        )
        assertEquals(ListenableWorker.Result.retry(), committedMissingCoord0.doWork())
        assertTrue(committedMissingCoord0.lastCanonicalRecoverySummary!!.blockedByRestoreFence)
        assertFalse(committedMissingCoord0.lastCanonicalRecoverySummary!!.isCleanCompletion)
        assertEquals(listOf("restoreJournalCoordinator"), committedMissingCoord0.lastCanonicalRecoverySummary!!.missingRequiredDependencies)

        // 7. PHASE_COMMITTED with RestoreJournalCoordinator:
        //    7a) PENDING_RETRY -> bounded retry (does NOT proceed to Steps 2-6)
        val pendingRestoreCoord = mockk<RestoreJournalCoordinator>().apply {
            coEvery { checkAndRecover() } returns RecoveryOutcome.PENDING_RETRY
        }
        val committedPending = buildWorker(
            h,
            activeAuthority,
            runAttemptCount = 0,
            restoreJournalCoordinator = pendingRestoreCoord,
            upcomingCoordinator = upcomingOk
        )
        assertEquals(ListenableWorker.Result.retry(), committedPending.doWork())
        assertEquals(RecoveryOutcome.PENDING_RETRY, committedPending.lastCanonicalRecoverySummary!!.restoreOutcome)
        assertFalse(committedPending.lastCanonicalRecoverySummary!!.isCleanCompletion)

        //    7b) RECOVERED_NEW but Gate not cleared (journal still on disk) -> bounded retry
        val staleGateCoord = mockk<RestoreJournalCoordinator>().apply {
            coEvery { checkAndRecover() } returns RecoveryOutcome.RECOVERED_NEW
        }
        val committedUncleanGate = buildWorker(
            h,
            activeAuthority,
            runAttemptCount = 0,
            restoreJournalCoordinator = staleGateCoord,
            upcomingCoordinator = upcomingOk
        )
        assertEquals(ListenableWorker.Result.retry(), committedUncleanGate.doWork())
        assertTrue(committedUncleanGate.lastCanonicalRecoverySummary!!.blockedByRestoreFence)
        assertFalse(committedUncleanGate.lastCanonicalRecoverySummary!!.isCleanCompletion)

        //    7c) RECOVERED_NEW and Gate cleared (JournalDiskState.Absent) -> proceeds cleanly and records outcome
        val clearingRestoreCoord = mockk<RestoreJournalCoordinator>().apply {
            coEvery { checkAndRecover() } answers {
                clearJournalFiles()
                RecoveryOutcome.RECOVERED_NEW
            }
        }
        val committedCleared = buildWorker(
            h,
            activeAuthority,
            runAttemptCount = 0,
            restoreJournalCoordinator = clearingRestoreCoord,
            quickAlarmScheduler = cleanQuick,
            upcomingCoordinator = upcomingOk
        )
        assertEquals(ListenableWorker.Result.success(), committedCleared.doWork())
        assertEquals(RecoveryOutcome.RECOVERED_NEW, committedCleared.lastCanonicalRecoverySummary!!.restoreOutcome)
        assertTrue(committedCleared.lastCanonicalRecoverySummary!!.isCleanCompletion)

        // 8. Corrupt Restore Journal (InvalidOrBlocked) -> NEVER Result.success(), bounded retry -> failure
        writeCorruptJournal()
        val corruptJournalWorker0 = buildWorker(h, activeAuthority, runAttemptCount = 0, upcomingCoordinator = upcomingOk)
        assertEquals(ListenableWorker.Result.retry(), corruptJournalWorker0.doWork())
        assertTrue(corruptJournalWorker0.lastCanonicalRecoverySummary!!.blockedByRestoreFence)
        assertFalse(corruptJournalWorker0.lastCanonicalRecoverySummary!!.isCleanCompletion)
        val corruptJournalWorker3 = buildWorker(h, activeAuthority, runAttemptCount = 3, upcomingCoordinator = upcomingOk)
        assertEquals(ListenableWorker.Result.failure(), corruptJournalWorker3.doWork())
        clearJournalFiles()

        // 9. Missing required canonical dependency (ProjectorUnavailable under active owner route) -> Result.failure(), NOT success
        val upcomingBeforeMissing = mockk<UpcomingScheduleReconcileCoordinator>(relaxed = true)
        val missingProjWorker = buildWorker(
            h = h,
            authority = activeAuthority,
            routeAuthority = ownerRoute,
            directBootNormalProjector = null,
            quickAlarmScheduler = cleanQuick,
            upcomingCoordinator = upcomingBeforeMissing
        )
        assertEquals(ListenableWorker.Result.failure(), missingProjWorker.doWork())
        assertFalse(missingProjWorker.lastCanonicalRecoverySummary!!.isCleanCompletion)
        assertTrue(
            missingProjWorker.lastCanonicalRecoverySummary!!.missingRequiredDependencies
                .contains("directBootNormalProjectorProvider")
        )
        coVerify(exactly = 0) { upcomingBeforeMissing.reconcileAll(any(), any(), any(), any(), any(), any(), any(), any()) }

        // 10. Quarantine under full canonical graph (e.g. R06 corrupt snooze witness) -> Result.failure(), NOT success
        val qAlarm = insertNormalAlarm(h.db, id = 912L)
        val qToken = "tok-quarantine-${UUID.randomUUID()}"
        val qSnoozed = armAndTransitionToSnoozed(h, qAlarm, baseWallMs + 600_000L, qToken)
        // Corrupt alarm generation so R06 triggers Quarantine in Step 3a, Step 3b, & Step 4
        h.db.alarmDao().update(qAlarm.copy(generation = qAlarm.generation + 1))
        val upcomingBeforeQuarantine = mockk<UpcomingScheduleReconcileCoordinator>(relaxed = true)
        val quarantineWorker = buildWorker(
            h = h,
            authority = activeAuthority,
            quickAlarmScheduler = cleanQuick,
            upcomingCoordinator = upcomingBeforeQuarantine
        )
        assertEquals(ListenableWorker.Result.failure(), quarantineWorker.doWork())
        val qSummary = quarantineWorker.lastCanonicalRecoverySummary!!
        assertFalse("Quarantine MUST NOT be reported as clean completion", qSummary.isCleanCompletion)
        assertTrue(qSummary.sessionCasQuarantinedCount >= 1)
        assertTrue(qSummary.lifoElectionResult is LifoForegroundElectionResult.BlockedByUnknownOrQuarantine)
        coVerify(exactly = 0) { upcomingBeforeQuarantine.reconcileAll(any(), any(), any(), any(), any(), any(), any(), any()) }
        assertNotNull(qSnoozed.sessionId)
    }

    // ------------------------------------------------------------------------
    // T10: MissedAlarmUnlockReceiver checks persisted Room sessions instead of Service memory
    // ------------------------------------------------------------------------
    @Test
    fun T10_missedAlarmUnlockReceiver_checksPersistedSessionsWhenBridgeActive() = runBlocking {
        val h = openHarness(activeAuthority)
        val missedAlarm = insertNormalAlarm(h.db, id = 920L, repeating = false, enabled = true)
        val activeOtherAlarm = insertNormalAlarm(h.db, id = 921L)
        val missedAt = System.currentTimeMillis() - 60_000L

        val prefs = mockk<PreferencesManager>(relaxed = true).apply {
            coEvery { getCurrentSettings() } returns AppSettings(repeatMissedAlarms = true)
        }
        missedAlarmTestPreferencesManager = prefs
        missedAlarmTestAlarmRepository = h.alarmRepo
        missedAlarmTestIncidentRepository = h.incidentRepo
        missedAlarmCanonicalBridgeAuthoritySeam = activeAuthority
        missedAlarmCanonicalSessionRepositorySeam = h.sessionRepo
        missedAlarmOutputAuthorityGateSeam =
            com.sysadmindoc.alarmclock.directboot.outputauthority.SharedOutputAuthorityGate.getInstance(context).apply {
                isEnabled = false
            }

        val store = context.getSharedPreferences("missed_alarm_state", Context.MODE_PRIVATE)

        // Case A: AlarmService.activeAlarmId == -1L (fresh process memory), persisted SNOOZED session exists -> DROP
        AlarmService.activeAlarm.set(null)
        assertEquals(-1L, AlarmService.activeAlarmId)
        armAndTransitionToSnoozed(
            h = h,
            alarm = activeOtherAlarm,
            snoozeTargetMs = baseWallMs + 600_000L,
            snoozeToken = "tok-missed-block-${UUID.randomUUID()}"
        )
        MissedAlarmReplayPolicy.recordMissedAlarmMarker(store, missedAlarm.id, missedAt, "fire-920")

        MissedAlarmUnlockReceiver().onReceive(context, Intent(Intent.ACTION_USER_PRESENT))
        withTimeout(3_000L) {
            while (store.getLong("last_missed_id", -1L) != -1L) delay(20L)
        }
        assertNull(
            "Replay MUST NOT start service when a persisted canonical session exists (even with activeAlarmId == -1)",
            shadowOf(app).nextStartedService
        )

        // Case B: Clear persisted sessions, put STALE in-memory snapshot in AlarmService -> Bridge active ignores memory and REPLAYS
        h.db.openHelper.writableDatabase.execSQL("DELETE FROM alarm_sessions")
        AlarmService.activeAlarm.set(
            AlarmService.Companion.ActiveAlarmSnapshot(
                alarmId = 999L,
                scheduledAt = baseWallMs,
                fireId = "stale-mem",
                firedAt = baseWallMs,
                state = "FIRING"
            )
        )
        MissedAlarmReplayPolicy.recordMissedAlarmMarker(store, missedAlarm.id, missedAt, "fire-920b")

        MissedAlarmUnlockReceiver().onReceive(context, Intent(Intent.ACTION_USER_PRESENT))
        var started: Intent? = null
        withTimeout(3_000L) {
            while (started == null) {
                started = shadowOf(app).nextStartedService
                if (started == null) delay(20L)
            }
        }
        assertNotNull("With no persisted canonical session, replay MUST proceed despite stale Service memory", started)
        delay(200L)
    }

    // ------------------------------------------------------------------------
    // T11: Production OFF (LEGACY_ONLY / Bridge OFF) preserves legacy path, REPLACE enqueue, & zero canonical IO
    // ------------------------------------------------------------------------
    @Test
    fun T11_productionOff_preservesLegacyPathAndZeroCanonicalIo() = runBlocking {
        val h = openHarness(inactiveAuthority, useSpies = true)
        val spySessionDao = h.db.alarmSessionDao()
        val spyIssuedDao = h.db.issuedOccurrenceDao()
        val spyDurableDao = h.db.durableOperationIntentDao()

        val worker = buildWorker(h, authority = inactiveAuthority, sourceAction = Intent.ACTION_BOOT_COMPLETED)
        val res = worker.doWork()

        assertEquals(ListenableWorker.Result.success(), res)
        assertNull("Legacy path must NOT produce CanonicalRecoverySummary", worker.lastCanonicalRecoverySummary)
        assertEquals(
            CanonicalSnoozeRecoverySweepOutcome.BridgeInactive,
            worker.lastCanonicalSnoozeRecoveryOutcome
        )
        assertEquals(ProductionSchedulingRoute.LEGACY_ONLY, ProductionSchedulingRouteAuthority().currentRoute)
        assertFalse(inactiveAuthority.isBridgeActive())
        coVerify(exactly = 0) { spySessionDao.getNonCompletedSessionsDesc() }
        coVerify(exactly = 0) { spyIssuedDao.getActiveCanonicalSnoozeCandidateOccurrences() }
        coVerify(exactly = 0) { spyDurableDao.getSnoozeIntents() }

        // F30: With Production OFF (testCanonicalBridgeAuthorityOverride = null), BootRescheduleWorker.enqueue uses REPLACE
        val startedLatch = CountDownLatch(1)
        val releaseLatch = CountDownLatch(1)
        val singleExecutor = Executors.newSingleThreadExecutor()
        try {
            (app as? AlarmClockApp)?.testCanonicalBridgeAuthorityOverride = null
            initTestWorkManager(
                executor = singleExecutor,
                factoryOverride = { appContext, params ->
                    val action = params.inputData.getString("source_action").orEmpty()
                    if (action == Intent.ACTION_BOOT_COMPLETED) {
                        startedLatch.countDown()
                        releaseLatch.await(5, TimeUnit.SECONDS)
                    }
                    BootRescheduleWorker(
                        context = appContext,
                        workerParams = params,
                        alarmScheduler = h.scheduler,
                        sessionRuntimeBridgeAuthority = inactiveAuthority
                    )
                }
            )
            BootRescheduleWorker.enqueue(context, Intent.ACTION_BOOT_COMPLETED, forceRecalculate = false)
            assertTrue(startedLatch.await(5, TimeUnit.SECONDS))
            val firstWork = WorkManager.getInstance(context)
                .getWorkInfosForUniqueWork(BootRescheduleWorker.WORK_NAME)
                .get()
                .single()
            BootRescheduleWorker.enqueue(context, Intent.ACTION_MY_PACKAGE_REPLACED, forceRecalculate = false)
            val replacedWork = WorkManager.getInstance(context)
                .getWorkInfoById(firstWork.id)
                .get()
            assertTrue(
                "Production OFF MUST enqueue BootRescheduleWorker with ExistingWorkPolicy.REPLACE (state=${replacedWork?.state})",
                replacedWork == null || replacedWork.state == WorkInfo.State.CANCELLED
            )
            val currentWorks = WorkManager.getInstance(context)
                .getWorkInfosForUniqueWork(BootRescheduleWorker.WORK_NAME)
                .get()
            assertTrue(
                "Production OFF REPLACE queue must contain only the replacement work",
                currentWorks.size == 1 && currentWorks.none { it.id == firstWork.id }
            )
        } finally {
            releaseLatch.countDown()
            // The app of the next test starts before its set-up and would still use this executor.
            WorkManagerTestInitHelper.initializeTestWorkManager(
                context,
                Configuration.Builder().setExecutor(SynchronousExecutor()).setTaskExecutor(SynchronousExecutor()).build()
            )
            singleExecutor.shutdownNow()
        }
    }

    // ------------------------------------------------------------------------
    // F49: Live vs Orphaned PAUSED_CHALLENGE recovery in BootRescheduleWorker
    // ------------------------------------------------------------------------
    @Test
    fun F49_normalBootRescheduleWorkerPreservesLiveInProcessPausedChallenge() = runBlocking {
        val h = openHarness(activeAuthority)
        val alarm = insertNormalAlarm(h.db, id = 930L)
        val tAdmit = baseWallMs - 30_000L
        val eAdmit = baseElapsedMs - 30_000L
        val sStart = admitFiringSession(h, alarm, scheduledAt = tAdmit, nowWall = tAdmit, elapsedMs = eAdmit)
        val elected = h.bridge.electForegroundOwner(tAdmit, eAdmit, baseBootCount)
            as LifoForegroundElectionResult.ForegroundOwner

        // Pause challenge after 30s of FG ringing -> live lease held on h.bridge
        val pauseOutcome = h.bridge.onChallengeAttemptPause(
            BridgeTerminalRequest(
                sessionId = sStart.sessionId,
                expectedVersion = elected.session.sessionVersion,
                expectedState = elected.session.sessionState,
                expectedAdmissionKey = elected.session.admissionKey,
                expectedGeneration = elected.session.generation,
                expectedRevision = elected.session.revision,
                nowWallClockMs = baseWallMs,
                elapsedRealtimeMs = baseElapsedMs,
                bootCount = baseBootCount,
                expectedOwnerLease = elected.ownerLease
            )
        ) as SessionBridgeOutcome.CanonicalResult
        val pausedSession = (pauseOutcome.outcome as SessionTransitionOutcome.Success).session
        assertEquals("PAUSED_CHALLENGE", pausedSession.fgTimerState)
        assertEquals(30_000L, pausedSession.fgAccumulatedElapsedMs)
        assertEquals(-1L, pausedSession.fgSegmentStartElapsedMs)
        val liveLeaseAfterPause = h.bridge.currentOwnerLeaseOrNull()
        assertNotNull(liveLeaseAfterPause)
        assertTrue(h.bridge.isOwnerLeaseCurrent(liveLeaseAfterPause))

        // Normal in-process BootRescheduleWorker (e.g. TIME_CHANGED / schedule reconcile) runs 60s later
        val worker = buildWorker(
            h = h,
            authority = activeAuthority,
            sourceAction = Intent.ACTION_TIME_CHANGED
        ).apply {
            canonicalWallClockProvider = { baseWallMs + 60_000L }
            canonicalElapsedRealtimeProvider = { baseElapsedMs + 60_000L }
            canonicalBootCountProvider = { baseBootCount }
        }
        assertEquals(ListenableWorker.Result.success(), worker.doWork())

        val reloaded = h.sessionRepo.getSessionById(sStart.sessionId)!!
        assertEquals("PAUSED_CHALLENGE", reloaded.fgTimerState)
        assertEquals(30_000L, reloaded.fgAccumulatedElapsedMs)
        assertEquals(-1L, reloaded.fgSegmentStartElapsedMs)
        assertEquals(liveLeaseAfterPause, h.bridge.currentOwnerLeaseOrNull())
        assertTrue(h.bridge.isOwnerLeaseCurrent(liveLeaseAfterPause))
    }

    @Test
    fun F49_bootRescheduleWorkerResumesOrphanedPausedChallengePreservingElapsed() = runBlocking {
        // Process 1 admits, elects, and pauses challenge after 30s
        val h1 = openHarness(activeAuthority)
        val alarm = insertNormalAlarm(h1.db, id = 931L)
        val tAdmit = baseWallMs - 60_000L
        val eAdmit = baseElapsedMs - 60_000L
        val sStart = admitFiringSession(h1, alarm, scheduledAt = tAdmit, nowWall = tAdmit, elapsedMs = eAdmit)
        val elected1 = h1.bridge.electForegroundOwner(tAdmit, eAdmit, baseBootCount)
            as LifoForegroundElectionResult.ForegroundOwner

        val pauseOutcome = h1.bridge.onChallengeAttemptPause(
            BridgeTerminalRequest(
                sessionId = sStart.sessionId,
                expectedVersion = elected1.session.sessionVersion,
                expectedState = elected1.session.sessionState,
                expectedAdmissionKey = elected1.session.admissionKey,
                expectedGeneration = elected1.session.generation,
                expectedRevision = elected1.session.revision,
                nowWallClockMs = tAdmit + 30_000L,
                elapsedRealtimeMs = eAdmit + 30_000L,
                bootCount = baseBootCount,
                expectedOwnerLease = elected1.ownerLease
            )
        ) as SessionBridgeOutcome.CanonicalResult
        assertTrue(pauseOutcome.outcome is SessionTransitionOutcome.Success)

        // Process 2 starts fresh Bridge/Worker (new bridgeInstanceToken, empty leasedSessionIds)
        val h2 = openHarness(activeAuthority)
        val worker2 = buildWorker(
            h = h2,
            authority = activeAuthority,
            sourceAction = BootRescheduleWorker.ACTION_PROCESS_START
        ).apply {
            canonicalWallClockProvider = { baseWallMs + 30_000L }
            canonicalElapsedRealtimeProvider = { baseElapsedMs + 30_000L }
            canonicalBootCountProvider = { baseBootCount }
        }
        assertEquals(ListenableWorker.Result.success(), worker2.doWork())

        val reloaded = h2.sessionRepo.getSessionById(sStart.sessionId)!!
        assertEquals("RUNNING", reloaded.fgTimerState)
        assertEquals(30_000L, reloaded.fgAccumulatedElapsedMs)
        assertEquals(baseElapsedMs + 30_000L, reloaded.fgSegmentStartElapsedMs)
        val newLease = h2.bridge.currentOwnerLeaseOrNull()
        assertNotNull(newLease)
        assertTrue(newLease!!.bridgeInstanceToken != elected1.ownerLease.bridgeInstanceToken)

        // Verify Step 4 STALE_ELECTION_* conflict triggers bounded retry cleanly
        val alarm2 = insertNormalAlarm(h2.db, id = 932L)
        var hookFired = false
        h2.bridge.testBeforeReconcileHook = {
            if (!hookFired) {
                hookFired = true
                val otherEngine = AlarmSessionTransitionEngine(h2.sessionRepo)
                otherEngine.admitSession(
                    AlarmSessionInactiveAdapter.createAdmitEvent(
                        alarm = alarm2,
                        settings = AppSettings(autoSilenceMinutes = 10),
                        effectiveNormalAutoSilenceMinutes = 10,
                        fireId = "fire_f49_race_932",
                        occurrenceKey = com.sysadmindoc.alarmclock.data.model.AlarmOccurrenceId.fromAlarm(alarm2, baseWallMs + 35_000L).key,
                        canonicalBaseTriggerMs = baseWallMs + 35_000L,
                        scheduledTargetEpochMs = baseWallMs + 35_000L,
                        nowEpochMs = baseWallMs + 35_000L,
                        elapsedRealtimeMs = baseElapsedMs + 35_000L,
                        bootCount = baseBootCount
                    )
                )
            }
        }
        val staleRetryWorker = buildWorker(
            h = h2,
            authority = activeAuthority,
            sourceAction = BootRescheduleWorker.ACTION_PROCESS_START,
            runAttemptCount = 0
        ).apply {
            canonicalWallClockProvider = { baseWallMs + 35_000L }
            canonicalElapsedRealtimeProvider = { baseElapsedMs + 35_000L }
            canonicalBootCountProvider = { baseBootCount }
        }
        assertEquals(ListenableWorker.Result.retry(), staleRetryWorker.doWork())
        h2.bridge.testBeforeReconcileHook = null
    }
}
