package com.sysadmindoc.alarmclock.domain.session

import android.app.AlarmManager
import android.app.Application
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.Data
import androidx.work.ListenableWorker
import androidx.work.WorkerParameters
import com.sysadmindoc.alarmclock.AlarmClockApp
import com.sysadmindoc.alarmclock.MainActivity
import com.sysadmindoc.alarmclock.data.backup.RestoreJournalCoordinator
import com.sysadmindoc.alarmclock.data.local.AlarmDatabase
import com.sysadmindoc.alarmclock.data.local.DurableOperationIntentDao
import com.sysadmindoc.alarmclock.data.local.IssuedOccurrenceDao
import com.sysadmindoc.alarmclock.data.local.entity.AlarmIncidentEvent
import com.sysadmindoc.alarmclock.data.local.entity.AlarmSessionEntity
import com.sysadmindoc.alarmclock.data.local.entity.DurableOperationIntent
import com.sysadmindoc.alarmclock.data.local.entity.IssueSlot
import com.sysadmindoc.alarmclock.data.local.entity.IssuedOccurrence
import com.sysadmindoc.alarmclock.data.local.entity.ScheduleAuthorityMeta
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.data.preferences.AppSettings
import com.sysadmindoc.alarmclock.data.preferences.PreferencesManager
import com.sysadmindoc.alarmclock.data.repository.AlarmIncidentRepository
import com.sysadmindoc.alarmclock.data.repository.AlarmRepository
import com.sysadmindoc.alarmclock.data.repository.AlarmSessionRepository
import com.sysadmindoc.alarmclock.data.repository.HolidayRepository
import com.sysadmindoc.alarmclock.data.repository.WeatherRepository
import com.sysadmindoc.alarmclock.directboot.outputauthority.SharedOutputAuthorityGate
import com.sysadmindoc.alarmclock.di.CanonicalSessionEntryPoint
import com.sysadmindoc.alarmclock.domain.AlarmScheduler
import com.sysadmindoc.alarmclock.domain.CanonicalSnoozeArmOutcome
import com.sysadmindoc.alarmclock.domain.CanonicalSnoozeCancelOutcome
import com.sysadmindoc.alarmclock.domain.CanonicalSnoozeRecoveryAction
import com.sysadmindoc.alarmclock.domain.CanonicalSnoozeRecoveryClass
import com.sysadmindoc.alarmclock.domain.CanonicalSnoozeRecoverySweepOutcome
import com.sysadmindoc.alarmclock.domain.CanonicalSnoozeScheduleRequest
import com.sysadmindoc.alarmclock.domain.NextAlarmCalculator
import com.sysadmindoc.alarmclock.domain.ProductionSchedulingRoute
import com.sysadmindoc.alarmclock.domain.ProductionSchedulingRouteAuthority
import com.sysadmindoc.alarmclock.domain.ScheduleOutcome
import com.sysadmindoc.alarmclock.receiver.AlarmReceiver
import com.sysadmindoc.alarmclock.service.AlarmFireDismissContract
import com.sysadmindoc.alarmclock.service.AlarmFullScreenFallback
import com.sysadmindoc.alarmclock.service.AlarmGeneration
import com.sysadmindoc.alarmclock.service.AlarmService
import com.sysadmindoc.alarmclock.service.AlarmServiceCallbackPolicy
import com.sysadmindoc.alarmclock.receiver.SnoozeCountdownReceiver
import com.sysadmindoc.alarmclock.ui.alarmfiring.AlarmFiringActivity
import com.sysadmindoc.alarmclock.worker.BootRescheduleWorker
import dagger.hilt.android.EntryPointAccessors
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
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
import org.robolectric.shadows.ShadowAlarmManager
import org.robolectric.shadows.ShadowLooper
import java.io.File
import java.security.MessageDigest
import java.time.DayOfWeek
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CanonicalSnoozeEntrypointIntegrationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var app: Application
    private lateinit var appEntryPoint: AlarmClockApp.AppEntryPoint
    private lateinit var sessionEntryPoint: CanonicalSessionEntryPoint

    private lateinit var hiltDb: AlarmDatabase
    private lateinit var dbFile: File
    private var fileDb: AlarmDatabase? = null

    private lateinit var inactiveAuthority: SessionRuntimeBridgeAuthority
    private lateinit var activeAuthority: SessionRuntimeBridgeAuthority

    private val baseWallMs = 1_850_000_000_000L
    private val baseElapsedMs = 700_000L
    private val baseBootCount = 9L

    private data class FileDbHandle(
        val db: AlarmDatabase,
        val alarmRepo: AlarmRepository,
        val sessionRepo: AlarmSessionRepository,
        val issuedDao: IssuedOccurrenceDao,
        val durableDao: DurableOperationIntentDao,
        val incidentRepo: AlarmIncidentRepository,
        val transitionEngine: AlarmSessionTransitionEngine,
        val activeBridge: AlarmSessionRuntimeBridge,
        val calculator: NextAlarmCalculator,
        val prefs: PreferencesManager,
        val scheduler: AlarmScheduler
    )

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        app = context.applicationContext as Application
        shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        clearJournalFiles()

        mockkStatic(androidx.work.WorkManager::class)
        val mockWorkManager = mockk<androidx.work.WorkManager>(relaxed = true)
        every { androidx.work.WorkManager.getInstance(any<Context>()) } returns mockWorkManager

        mockkObject(SnoozeCountdownReceiver.Companion)
        every { SnoozeCountdownReceiver.schedule(any(), any(), any()) } returns Unit
        every { SnoozeCountdownReceiver.cancel(any()) } returns Unit

        appEntryPoint = EntryPointAccessors.fromApplication(app, AlarmClockApp.AppEntryPoint::class.java)
        sessionEntryPoint = EntryPointAccessors.fromApplication(app, CanonicalSessionEntryPoint::class.java)
        hiltDb = appEntryPoint.alarmDatabase()

        dbFile = tempFolder.newFile("c2.db")

        inactiveAuthority = SessionRuntimeBridgeAuthority()
        activeAuthority = SessionRuntimeBridgeAuthority.createTestActiveAuthority()

        context.getSharedPreferences("app_prefs", Context.MODE_PRIVATE)
            .edit()
            .putBoolean("default_alarm_seeded", true)
            .commit()
        clearDbTables(hiltDb)
        clearScheduledAlarms()
        AlarmService.activeAlarm.set(null)
        AlarmService.clearUiGuardsForTesting()
        AlarmServiceCallbackPolicy.defaultTracker.resetState()
        AlarmFullScreenFallback.clearForTesting()
        ShadowLooper.idleMainLooper()
        drainStartedIntents()
    }

    @After
    fun tearDown() {
        ShadowLooper.idleMainLooper()
        clearJournalFiles()
        fileDb?.let {
            if (it.isOpen) it.close()
        }
        fileDb = null
        clearDbTables(hiltDb)
        clearScheduledAlarms()
        AlarmService.activeAlarm.set(null)
        AlarmService.clearUiGuardsForTesting()
        AlarmServiceCallbackPolicy.defaultTracker.resetState()
        AlarmFullScreenFallback.clearForTesting()
        context.getSystemService(NotificationManager::class.java).cancelAll()
        drainStartedIntents()
        unmockkObject(SnoozeCountdownReceiver.Companion)
        unmockkStatic(androidx.work.WorkManager::class)
    }

    private fun clearDbTables(targetDb: AlarmDatabase) {
        val sqlDb = targetDb.openHelper.writableDatabase
        sqlDb.execSQL("DELETE FROM durable_operation_intent")
        sqlDb.execSQL("DELETE FROM issued_occurrences")
        sqlDb.execSQL("DELETE FROM issue_slots")
        sqlDb.execSQL("DELETE FROM alarm_sessions")
        sqlDb.execSQL("DELETE FROM alarm_admission_tombstones")
        sqlDb.execSQL("DELETE FROM schedule_authority")
        sqlDb.execSQL("DELETE FROM schedule_authority_meta")
        sqlDb.execSQL("DELETE FROM alarms")
        sqlDb.execSQL("DELETE FROM alarm_events")
        sqlDb.execSQL("DELETE FROM alarm_incident_events")
    }

    private fun openFreshFileHandle(
        calculator: NextAlarmCalculator = mockk(relaxed = true)
    ): FileDbHandle {
        fileDb?.let { if (it.isOpen) it.close() }
        val db = Room.databaseBuilder(context, AlarmDatabase::class.java, dbFile.absolutePath)
            .allowMainThreadQueries()
            .setJournalMode(androidx.room.RoomDatabase.JournalMode.TRUNCATE)
            .addCallback(object : androidx.room.RoomDatabase.Callback() {
                override fun onOpen(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                    db.query("PRAGMA busy_timeout = 5000").close()
                }
            })
            .build()
        fileDb = db
        val alarmRepo = AlarmRepository(db, db.alarmDao(), db.alarmGroupDao())
        val sessionRepo = AlarmSessionRepository(db.alarmSessionDao())
        val issuedDao = db.issuedOccurrenceDao()
        val durableDao = db.durableOperationIntentDao()
        val incidentRepo = AlarmIncidentRepository(db.alarmIncidentEventDao(), context)
        val engine = AlarmSessionTransitionEngine(sessionRepo)
        val bridge = AlarmSessionRuntimeBridge(
            authority = activeAuthority,
            repository = sessionRepo,
            transitionEngine = engine,
            inactiveAdapter = AlarmSessionInactiveAdapter,
            issuedOccurrenceDao = issuedDao,
            durableOperationIntentDao = durableDao
        )
        val prefs = mockk<PreferencesManager>(relaxed = true).apply {
            every { getCachedSettings() } returns AppSettings(showAlarmClockIcon = false)
            coEvery { getCurrentSettings() } returns AppSettings(showAlarmClockIcon = false)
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
        return FileDbHandle(
            db = db,
            alarmRepo = alarmRepo,
            sessionRepo = sessionRepo,
            issuedDao = issuedDao,
            durableDao = durableDao,
            incidentRepo = incidentRepo,
            transitionEngine = engine,
            activeBridge = bridge,
            calculator = calculator,
            prefs = prefs,
            scheduler = scheduler
        )
    }

    private fun simulateProcessDeathAndReopen(
        calculator: NextAlarmCalculator = mockk(relaxed = true)
    ): FileDbHandle {
        fileDb?.let { if (it.isOpen) it.close() }
        fileDb = null
        AlarmService.activeAlarm.set(null)
        AlarmService.clearUiGuardsForTesting()
        AlarmServiceCallbackPolicy.defaultTracker.resetState()
        AlarmFullScreenFallback.clearForTesting()
        return openFreshFileHandle(calculator)
    }

    private fun buildBootWorker(
        scheduler: AlarmScheduler,
        authority: SessionRuntimeBridgeAuthority? = null,
        runAttemptCount: Int = 0
    ): BootRescheduleWorker {
        val params = mockk<WorkerParameters>(relaxed = true).apply {
            every { inputData } returns Data.EMPTY
            every { this@apply.runAttemptCount } returns runAttemptCount
        }
        return BootRescheduleWorker(
            context = context,
            workerParams = params,
            alarmScheduler = scheduler,
            routeAuthority = ProductionSchedulingRouteAuthority(),
            sessionRuntimeBridgeAuthority = authority
        ).apply {
            allowPartialCanonicalTestHarness = (authority?.isBridgeActive() == true)
        }
    }

    private fun clearJournalFiles() {
        File(context.filesDir, RestoreJournalCoordinator.JOURNAL_FILENAME).delete()
        File(context.filesDir, "${RestoreJournalCoordinator.JOURNAL_FILENAME}.bak").delete()
    }

    private fun writeRawPreparedJournal() {
        val phase = RestoreJournalCoordinator.PHASE_PREPARED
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

    @Suppress("DEPRECATION")
    private fun clearScheduledAlarms() {
        val shadowAm = shadowAlarmManager()
        while (shadowAm.peekNextScheduledAlarm() != null) {
            shadowAm.getNextScheduledAlarm()
        }
    }

    private fun shadowAlarmManager(): ShadowAlarmManager =
        shadowOf(context.getSystemService(Context.ALARM_SERVICE) as AlarmManager)

    private fun drainStartedIntents() {
        val shadowApp = shadowOf(app)
        while (shadowApp.nextStartedActivity != null) {
            // drain
        }
        while (shadowApp.nextStartedService != null) {
            // drain
        }
    }

    private fun buildPreferencesMock(
        settings: AppSettings = AppSettings(autoSilenceMinutes = 10, showAlarmClockIcon = false)
    ): PreferencesManager = mockk<PreferencesManager>(relaxed = true).apply {
        every { isSettingsLoaded } returns true
        every { getCachedSettings() } returns settings
        coEvery { getCurrentSettings() } returns settings
        every { enqueueActiveAlarmUpdate(any(), any(), any()) } answers {
            thirdArg<CompletableDeferred<PreferencesManager.ActiveAlarmUpdateResult>?>()
                ?.complete(PreferencesManager.ActiveAlarmUpdateResult.COMMITTED)
            true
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
            minute = 0,
            repeatDays = if (repeating) DayOfWeek.values().toSet() else emptySet(),
            scheduleKind = if (repeating) Alarm.SCHEDULE_KIND_REPEATING else Alarm.SCHEDULE_KIND_ONE_TIME,
            kind = Alarm.KIND_NORMAL,
            isEnabled = enabled,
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

    private suspend fun armLegacyNormal(
        handle: FileDbHandle,
        alarm: Alarm,
        triggerMs: Long
    ) {
        every { handle.calculator.calculate(match { it.id == alarm.id }, any()) } returns triggerMs
        every { handle.calculator.calculate(match { it.id == alarm.id }) } returns triggerMs
        val outcome = handle.scheduler.schedule(alarm, requestWidgetUpdate = false)
        assertTrue("Expected legacy schedule Armed, got $outcome", outcome is ScheduleOutcome.Armed)
    }

    private suspend fun admitFiringSession(
        bridge: AlarmSessionRuntimeBridge,
        alarm: Alarm,
        scheduledAt: Long = baseWallMs,
        nowMs: Long = baseWallMs + 1_000L
    ): AlarmSessionEntity {
        val outcome = bridge.onStart(
            BridgeStartRequest(
                alarm = alarm,
                settings = AppSettings(autoSilenceMinutes = 15),
                effectiveNormalAutoSilenceMinutes = 15,
                fireId = AlarmIncidentEvent.fireIdFor(alarm.id, scheduledAt),
                canonicalBaseTriggerMs = scheduledAt,
                scheduledTargetEpochMs = scheduledAt,
                nowWallClockMs = nowMs,
                elapsedRealtimeMs = baseElapsedMs,
                bootCount = baseBootCount,
                incomingExpectedGeneration = alarm.generation
            )
        )
        return ((outcome as SessionBridgeOutcome.CanonicalResult).outcome as SessionTransitionOutcome.Success).session
    }

    private fun lookupSnoozePiNoCreate(alarmId: Long, token: String): PendingIntent? {
        val intent = Intent(context, AlarmReceiver::class.java).apply {
            action = "com.sysadmindoc.alarmclock.ALARM_FIRE"
            data = android.net.Uri.parse("alarmclock://alarm/issue?alarmId=$alarmId&token=${android.net.Uri.encode(token)}")
        }
        return PendingIntent.getBroadcast(
            context,
            80001,
            intent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun lookupLegacyNormalPiNoCreate(alarmId: Long): PendingIntent? {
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

    private fun createAlarmServiceForTest(
        db: AlarmDatabase,
        prefs: PreferencesManager,
        scheduler: AlarmScheduler,
        bridge: AlarmSessionRuntimeBridge,
        nowMs: Long = baseWallMs + 2_000L
    ): AlarmService {
        val service = Robolectric.buildService(AlarmService::class.java).create().get()
        service.repository = AlarmRepository(db, db.alarmDao(), db.alarmGroupDao())
        service.preferencesManager = prefs
        service.alarmScheduler = scheduler
        service.alarmIncidentRepository = AlarmIncidentRepository(db.alarmIncidentEventDao(), context)
        service.eventRepository = mockk(relaxed = true)
        service.webhookService = mockk(relaxed = true)
        service.wearNextAlarmBridge = mockk(relaxed = true)
        service.testClockAndBootProvider = { Triple(nowMs, baseElapsedMs + 2_000L, baseBootCount) }
        service.testCanonicalBridgeProvider = { bridge }
        return service
    }

    private fun newHiltScheduler(db: AlarmDatabase, prefs: PreferencesManager): AlarmScheduler =
        AlarmScheduler(
            context = context,
            repository = AlarmRepository(db, db.alarmDao(), db.alarmGroupDao()),
            calculator = mockk(relaxed = true),
            preferencesManager = prefs,
            holidayRepository = mockk<HolidayRepository>(relaxed = true),
            alarmIncidentRepository = AlarmIncidentRepository(db.alarmIncidentEventDao(), context),
            weatherRepository = mockk<WeatherRepository>(relaxed = true),
            routeAuthority = ProductionSchedulingRouteAuthority()
        )

    private suspend fun awaitLatch(latch: CompletableDeferred<Unit>) {
        withTimeout(5_000L) {
            while (!latch.isCompleted) {
                ShadowLooper.idleMainLooper()
                delay(10L)
            }
        }
        ShadowLooper.idleMainLooper()
    }

    private suspend fun waitForIncidentMatching(
        db: AlarmDatabase,
        alarmId: Long,
        predicate: (AlarmIncidentEvent) -> Boolean
    ): AlarmIncidentEvent {
        return withTimeout(3_000L) {
            while (true) {
                ShadowLooper.idleMainLooper()
                val found = db.alarmIncidentEventDao().getRecent(50)
                    .firstOrNull { it.alarmId == alarmId && predicate(it) }
                if (found != null) return@withTimeout found
                delay(20L)
            }
            @Suppress("UNREACHABLE_CODE")
            error("unreachable")
        }
    }

    // E01: Production OFF (SessionRuntimeBridgeAuthority = false) leaves BootRescheduleWorker LEGACY_ONLY
    @Test
    fun E01_bootWorker_productionOff_skipsCanonicalRecovery() = runBlocking {
        val h1 = openFreshFileHandle()
        val normalNext = baseWallMs + 86_400_000L
        val alarm = insertNormalAlarm(h1.db, id = 101L, nextTriggerTime = normalNext)
        val session = admitFiringSession(h1.activeBridge, alarm)
        val snoozeAt = baseWallMs + 600_000L
        val token = "tok-e01-${UUID.randomUUID()}"
        h1.issuedDao.insertOccurrence(
            IssuedOccurrence(
                issueToken = token,
                alarmId = alarm.id,
                scheduledAt = snoozeAt,
                fireId = session.fireId,
                generationId = 1L,
                status = IssuedOccurrence.STATUS_ISSUED,
                outcome = IssuedOccurrence.OUTCOME_PENDING,
                alarmGeneration = alarm.generation,
                authorityInstanceToken = session.admissionKey,
                restoreEpoch = 7L,
                scheduleRevision = session.revision.toLong(),
                definitionRevision = 0L,
                createdAt = baseWallMs + 2_000L,
                updatedAt = baseWallMs + 2_000L
            )
        )
        h1.durableDao.insertValidatedIntent(
            DurableOperationIntent(
                operationToken = token,
                alarmId = alarm.id,
                operationEpoch = baseWallMs + 2_000L,
                incarnationId = session.sessionId,
                operationKind = "SNOOZE",
                expectedOwnerToken = session.admissionKey,
                expectedScheduleRevision = session.revision.toLong(),
                expectedRestoreEpoch = 7L,
                phase = DurableOperationIntent.PHASE_PENDING,
                intentRevision = 1L,
                originalFireId = session.fireId,
                originalScheduledAt = session.canonicalBaseTriggerMs,
                candidateSnoozeAt = snoozeAt
            )
        )

        val h2 = simulateProcessDeathAndReopen()
        every { h2.calculator.calculate(match { it.id == alarm.id }, any()) } returns normalNext
        every { h2.calculator.calculate(match { it.id == alarm.id }) } returns normalNext
        assertFalse(sessionEntryPoint.sessionRuntimeBridgeAuthority().isBridgeActive())
        assertEquals(ProductionSchedulingRoute.LEGACY_ONLY, ProductionSchedulingRouteAuthority().currentRoute)
        assertFalse(SharedOutputAuthorityGate.getInstance(context).isEnabled)

        val worker = buildBootWorker(h2.scheduler, authority = inactiveAuthority)
        val result = worker.doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        assertEquals(CanonicalSnoozeRecoverySweepOutcome.BridgeInactive, worker.lastCanonicalSnoozeRecoveryOutcome)
        assertEquals(IssuedOccurrence.STATUS_ISSUED, h2.issuedDao.getOccurrence(token)?.status)
        assertEquals(DurableOperationIntent.PHASE_PENDING, h2.durableDao.getIntentByToken(token)?.phase)
        assertNotNull(lookupLegacyNormalPiNoCreate(alarm.id))
    }

    // E02: BootRescheduleWorker cleans Window A (R01) across real DB close/reopen
    @Test
    fun E02_bootWorker_r01_windowA_revokesPreparedWitness() = runBlocking {
        val h1 = openFreshFileHandle()
        val normalNext = baseWallMs + 86_400_000L
        val alarm = insertNormalAlarm(h1.db, id = 102L, nextTriggerTime = normalNext)
        armLegacyNormal(h1, alarm, normalNext)
        val session = admitFiringSession(h1.activeBridge, alarm)
        val snoozeAt = baseWallMs + 600_000L
        val token = "tok-e02-${UUID.randomUUID()}"

        h1.issuedDao.insertOccurrence(
            IssuedOccurrence(
                issueToken = token,
                alarmId = alarm.id,
                scheduledAt = snoozeAt,
                fireId = session.fireId,
                generationId = 1L,
                status = IssuedOccurrence.STATUS_PREPARED,
                outcome = IssuedOccurrence.OUTCOME_PENDING,
                alarmGeneration = alarm.generation,
                authorityInstanceToken = session.admissionKey,
                restoreEpoch = 7L,
                scheduleRevision = session.revision.toLong(),
                definitionRevision = 0L,
                createdAt = baseWallMs + 2_000L,
                updatedAt = baseWallMs + 2_000L
            )
        )
        h1.durableDao.insertValidatedIntent(
            DurableOperationIntent(
                operationToken = token,
                alarmId = alarm.id,
                operationEpoch = baseWallMs + 2_000L,
                incarnationId = session.sessionId,
                operationKind = "SNOOZE",
                expectedOwnerToken = session.admissionKey,
                expectedScheduleRevision = session.revision.toLong(),
                expectedRestoreEpoch = 7L,
                phase = DurableOperationIntent.PHASE_PENDING,
                intentRevision = 1L,
                originalFireId = session.fireId,
                originalScheduledAt = session.canonicalBaseTriggerMs,
                candidateSnoozeAt = snoozeAt
            )
        )

        val h2 = simulateProcessDeathAndReopen()
        every { h2.calculator.calculate(match { it.id == alarm.id }, any()) } returns normalNext
        every { h2.calculator.calculate(match { it.id == alarm.id }) } returns normalNext
        val worker = buildBootWorker(h2.scheduler, authority = activeAuthority)
        val result = worker.doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        val sweep = worker.lastCanonicalSnoozeRecoveryOutcome as CanonicalSnoozeRecoverySweepOutcome.Completed
        assertEquals(1, sweep.cleanedCount)
        assertEquals(CanonicalSnoozeRecoveryClass.R01_WINDOW_A_PREPARED_PENDING, sweep.items.single().classification)
        assertEquals(IssuedOccurrence.STATUS_REVOKED, h2.issuedDao.getOccurrence(token)?.status)
        assertEquals(DurableOperationIntent.PHASE_ABORTED, h2.durableDao.getIntentByToken(token)?.phase)
        assertEquals(AlarmSessionState.FIRING.name, h2.sessionRepo.getSessionById(session.sessionId)?.sessionState)
        assertNotNull(lookupLegacyNormalPiNoCreate(alarm.id))
    }

    // E03: BootRescheduleWorker cleans Window B (R02) without promoting FIRING to SNOOZED
    @Test
    fun E03_bootWorker_r02_windowB_cancelsPiAndKeepsFiring() = runBlocking {
        val h1 = openFreshFileHandle()
        val normalNext = baseWallMs + 86_400_000L
        val alarm = insertNormalAlarm(h1.db, id = 103L, nextTriggerTime = normalNext)
        armLegacyNormal(h1, alarm, normalNext)
        val session = admitFiringSession(h1.activeBridge, alarm)
        val snoozeAt = baseWallMs + 600_000L
        val token = "tok-e03-${UUID.randomUUID()}"

        val armOutcome = h1.scheduler.scheduleCanonicalSnoozeTokenized(
            bridgeAuthority = activeAuthority,
            request = CanonicalSnoozeScheduleRequest(
                sessionId = session.sessionId,
                sessionAdmissionKey = session.admissionKey,
                alarmId = alarm.id,
                snoozeAtMillis = snoozeAt,
                snoozeIssueToken = token,
                originalFireId = session.fireId,
                originalScheduledAt = session.canonicalBaseTriggerMs,
                expectedAlarmGeneration = alarm.generation,
                expectedSessionRevision = session.revision,
                nowMs = baseWallMs + 2_000L
            )
        )
        assertTrue(armOutcome is CanonicalSnoozeArmOutcome.Armed)
        assertNotNull(lookupSnoozePiNoCreate(alarm.id, token))

        val h2 = simulateProcessDeathAndReopen()
        every { h2.calculator.calculate(match { it.id == alarm.id }, any()) } returns normalNext
        every { h2.calculator.calculate(match { it.id == alarm.id }) } returns normalNext
        val worker = buildBootWorker(h2.scheduler, authority = activeAuthority)
        val result = worker.doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        val sweep = worker.lastCanonicalSnoozeRecoveryOutcome as CanonicalSnoozeRecoverySweepOutcome.Completed
        assertEquals(1, sweep.cleanedCount)
        assertEquals(CanonicalSnoozeRecoveryClass.R02_FIRING_ISSUED_PENDING, sweep.items.single().classification)
        assertNull(lookupSnoozePiNoCreate(alarm.id, token))
        assertEquals(IssuedOccurrence.STATUS_REVOKED, h2.issuedDao.getOccurrence(token)?.status)
        assertEquals(DurableOperationIntent.PHASE_ABORTED, h2.durableDao.getIntentByToken(token)?.phase)
        assertEquals(AlarmSessionState.FIRING.name, h2.sessionRepo.getSessionById(session.sessionId)?.sessionState)
        assertNotNull(lookupLegacyNormalPiNoCreate(alarm.id))
    }

    // E04: BootRescheduleWorker retains valid R03 SNOOZED and allows later SNOOZE_REFIRE
    @Test
    fun E04_bootWorker_r03_retainsValidSnoozeAndRefires() = runBlocking {
        val h1 = openFreshFileHandle()
        val normalNext = baseWallMs + 86_400_000L
        val alarm = insertNormalAlarm(h1.db, id = 104L, nextTriggerTime = normalNext)
        val session = admitFiringSession(h1.activeBridge, alarm)
        val snoozeAt = baseWallMs + 600_000L
        val token = "tok-e04-${UUID.randomUUID()}"

        val armOutcome = h1.scheduler.scheduleCanonicalSnoozeTokenized(
            bridgeAuthority = activeAuthority,
            request = CanonicalSnoozeScheduleRequest(
                sessionId = session.sessionId,
                sessionAdmissionKey = session.admissionKey,
                alarmId = alarm.id,
                snoozeAtMillis = snoozeAt,
                snoozeIssueToken = token,
                originalFireId = session.fireId,
                originalScheduledAt = session.canonicalBaseTriggerMs,
                expectedAlarmGeneration = alarm.generation,
                expectedSessionRevision = session.revision,
                nowMs = baseWallMs + 2_000L
            )
        )
        assertTrue(armOutcome is CanonicalSnoozeArmOutcome.Armed)
        val snoozeOutcome = h1.activeBridge.onSnooze(
            BridgeSnoozeRequest(
                sessionId = session.sessionId,
                expectedVersion = session.sessionVersion,
                expectedState = session.sessionState,
                expectedAdmissionKey = session.admissionKey,
                expectedGeneration = session.generation,
                expectedRevision = session.revision,
                nowWallClockMs = baseWallMs + 2_500L,
                elapsedRealtimeMs = baseElapsedMs + 2_500L,
                bootCount = baseBootCount,
                targetRefireEpochMs = snoozeAt,
                osRegistrationProof = OsSnoozeRegistrationProof.Proven(snoozeAt, token)
            )
        )
        assertTrue((snoozeOutcome as SessionBridgeOutcome.CanonicalResult).outcome is SessionTransitionOutcome.Success)

        val h2 = simulateProcessDeathAndReopen()
        every { h2.calculator.calculate(match { it.id == alarm.id }, any()) } returns normalNext
        every { h2.calculator.calculate(match { it.id == alarm.id }) } returns normalNext
        val worker = buildBootWorker(h2.scheduler, authority = activeAuthority)
        val result = worker.doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        val sweep = worker.lastCanonicalSnoozeRecoveryOutcome as CanonicalSnoozeRecoverySweepOutcome.Completed
        assertEquals(1, sweep.retainedCount)
        assertEquals(CanonicalSnoozeRecoveryClass.R03_VALID_SNOOZED_RETAINED, sweep.items.single().classification)
        assertNotNull("Valid R03 snooze PI must remain armed", lookupSnoozePiNoCreate(alarm.id, token))
        assertEquals(IssuedOccurrence.STATUS_ISSUED, h2.issuedDao.getOccurrence(token)?.status)
        assertEquals(DurableOperationIntent.PHASE_COMPLETED, h2.durableDao.getIntentByToken(token)?.phase)

        // Later SnoozeRefire succeeds with the retained token
        val refireOutcome = h2.activeBridge.onStart(
            BridgeStartRequest(
                alarm = alarm,
                settings = AppSettings(autoSilenceMinutes = 15),
                effectiveNormalAutoSilenceMinutes = 15,
                fireId = "alarm-${alarm.id}-$token",
                canonicalBaseTriggerMs = snoozeAt,
                scheduledTargetEpochMs = snoozeAt,
                nowWallClockMs = snoozeAt + 100L,
                elapsedRealtimeMs = baseElapsedMs + 600_100L,
                bootCount = baseBootCount,
                incomingExpectedGeneration = alarm.generation,
                incomingIssueToken = token
            )
        )
        val refired = ((refireOutcome as SessionBridgeOutcome.CanonicalResult).outcome as SessionTransitionOutcome.Success).session
        assertEquals(AlarmSessionState.FIRING.name, refired.sessionState)
        assertEquals(IssuedOccurrence.STATUS_ADMITTED, h2.issuedDao.getOccurrence(token)?.status)
    }

    // E05: BootRescheduleWorker cleans R04 lingering token for COMPLETED session (even one-shot disabled)
    @Test
    fun E05_bootWorker_r04_cleansTerminalOneShotLingeringToken() = runBlocking {
        val h1 = openFreshFileHandle()
        val alarm = insertNormalAlarm(
            h1.db,
            id = 105L,
            repeating = false,
            enabled = true,
            nextTriggerTime = baseWallMs
        )
        val session = admitFiringSession(h1.activeBridge, alarm)
        val snoozeAt = baseWallMs + 600_000L
        val token = "tok-e05-${UUID.randomUUID()}"

        val armOutcome = h1.scheduler.scheduleCanonicalSnoozeTokenized(
            bridgeAuthority = activeAuthority,
            request = CanonicalSnoozeScheduleRequest(
                sessionId = session.sessionId,
                sessionAdmissionKey = session.admissionKey,
                alarmId = alarm.id,
                snoozeAtMillis = snoozeAt,
                snoozeIssueToken = token,
                originalFireId = session.fireId,
                originalScheduledAt = session.canonicalBaseTriggerMs,
                expectedAlarmGeneration = alarm.generation,
                expectedSessionRevision = session.revision,
                nowMs = baseWallMs + 2_000L
            )
        )
        assertTrue(armOutcome is CanonicalSnoozeArmOutcome.Armed)
        val snoozeRes = h1.activeBridge.onSnooze(
            BridgeSnoozeRequest(
                sessionId = session.sessionId,
                expectedVersion = session.sessionVersion,
                expectedState = session.sessionState,
                expectedAdmissionKey = session.admissionKey,
                expectedGeneration = session.generation,
                expectedRevision = session.revision,
                nowWallClockMs = baseWallMs + 2_500L,
                elapsedRealtimeMs = baseElapsedMs + 2_500L,
                bootCount = baseBootCount,
                targetRefireEpochMs = snoozeAt,
                osRegistrationProof = OsSnoozeRegistrationProof.Proven(snoozeAt, token)
            )
        )
        val snoozed = ((snoozeRes as SessionBridgeOutcome.CanonicalResult).outcome as SessionTransitionOutcome.Success).session
        val stopRes = h1.activeBridge.onStop(
            BridgeTerminalRequest(
                sessionId = snoozed.sessionId,
                expectedVersion = snoozed.sessionVersion,
                expectedState = snoozed.sessionState,
                expectedAdmissionKey = snoozed.admissionKey,
                expectedGeneration = snoozed.generation,
                expectedRevision = snoozed.revision,
                nowWallClockMs = baseWallMs + 3_000L,
                elapsedRealtimeMs = baseElapsedMs + 3_000L,
                bootCount = baseBootCount
            )
        )
        assertTrue((stopRes as SessionBridgeOutcome.CanonicalResult).outcome is SessionTransitionOutcome.Success)
        h1.scheduler.handleAlarmFired(alarm.id, baseWallMs)

        val h2 = simulateProcessDeathAndReopen()
        val worker = buildBootWorker(h2.scheduler, authority = activeAuthority)
        val result = worker.doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        val sweep = worker.lastCanonicalSnoozeRecoveryOutcome as CanonicalSnoozeRecoverySweepOutcome.Completed
        assertEquals(1, sweep.cleanedCount)
        assertEquals(CanonicalSnoozeRecoveryClass.R04_TERMINAL_SESSION_LINGERING_TOKEN, sweep.items.single().classification)
        assertNull(lookupSnoozePiNoCreate(alarm.id, token))
        assertEquals(IssuedOccurrence.STATUS_REVOKED, h2.issuedDao.getOccurrence(token)?.status)
        assertEquals(AlarmSessionState.COMPLETED.name, h2.sessionRepo.getSessionById(session.sessionId)?.sessionState)
    }

    // E06: BootRescheduleWorker respects RestoreJournalCoordinator PHASE_PREPARED fence
    @Test
    fun E06_bootWorker_restorePreparedFence_blocksWithoutMutating() = runBlocking {
        val h1 = openFreshFileHandle()
        val alarm = insertNormalAlarm(h1.db, id = 106L)
        val session = admitFiringSession(h1.activeBridge, alarm)
        val snoozeAt = baseWallMs + 600_000L
        val token = "tok-e06-${UUID.randomUUID()}"

        val armOutcome = h1.scheduler.scheduleCanonicalSnoozeTokenized(
            bridgeAuthority = activeAuthority,
            request = CanonicalSnoozeScheduleRequest(
                sessionId = session.sessionId,
                sessionAdmissionKey = session.admissionKey,
                alarmId = alarm.id,
                snoozeAtMillis = snoozeAt,
                snoozeIssueToken = token,
                originalFireId = session.fireId,
                originalScheduledAt = session.canonicalBaseTriggerMs,
                expectedAlarmGeneration = alarm.generation,
                expectedSessionRevision = session.revision,
                nowMs = baseWallMs + 2_000L
            )
        )
        assertTrue(armOutcome is CanonicalSnoozeArmOutcome.Armed)

        val h2 = simulateProcessDeathAndReopen()
        writeRawPreparedJournal()

        val worker = buildBootWorker(h2.scheduler, authority = activeAuthority)
        val result = worker.doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        assertTrue(worker.lastCanonicalSnoozeRecoveryOutcome is CanonicalSnoozeRecoverySweepOutcome.BlockedByRestoreFence)
        assertNotNull(lookupSnoozePiNoCreate(alarm.id, token))
        assertEquals(IssuedOccurrence.STATUS_ISSUED, h2.issuedDao.getOccurrence(token)?.status)
    }

    // E07: G01 Generation mismatch -> recovery R06 (no cancel) + stale PI in AlarmService fail-closed
    @Test
    fun E07_g01_generationMismatch_failsClosedAcrossRecoveryAndService() = runBlocking {
        clearDbTables(hiltDb)
        val prefs = buildPreferencesMock()
        val scheduler = newHiltScheduler(hiltDb, prefs)
        val sessionRepo = AlarmSessionRepository(hiltDb.alarmSessionDao())
        val bridge = AlarmSessionRuntimeBridge(
            authority = activeAuthority,
            repository = sessionRepo,
            transitionEngine = AlarmSessionTransitionEngine(sessionRepo),
            inactiveAdapter = AlarmSessionInactiveAdapter,
            issuedOccurrenceDao = hiltDb.issuedOccurrenceDao(),
            durableOperationIntentDao = hiltDb.durableOperationIntentDao()
        )
        val alarmGen1 = insertNormalAlarm(hiltDb, id = 107L, generation = 1, restoreEpoch = 7L)
        val session = admitFiringSession(bridge, alarmGen1)
        val snoozeAt = baseWallMs + 600_000L
        val token = "tok-e07-${UUID.randomUUID()}"
        val armOutcome = scheduler.scheduleCanonicalSnoozeTokenized(
            bridgeAuthority = activeAuthority,
            request = CanonicalSnoozeScheduleRequest(
                sessionId = session.sessionId,
                sessionAdmissionKey = session.admissionKey,
                alarmId = alarmGen1.id,
                snoozeAtMillis = snoozeAt,
                snoozeIssueToken = token,
                originalFireId = session.fireId,
                originalScheduledAt = session.canonicalBaseTriggerMs,
                expectedAlarmGeneration = 1,
                expectedSessionRevision = session.revision,
                nowMs = baseWallMs + 2_000L
            )
        )
        assertTrue(armOutcome is CanonicalSnoozeArmOutcome.Armed)
        val snoozeRes = bridge.onSnooze(
            BridgeSnoozeRequest(
                sessionId = session.sessionId,
                expectedVersion = session.sessionVersion,
                expectedState = session.sessionState,
                expectedAdmissionKey = session.admissionKey,
                expectedGeneration = 1,
                expectedRevision = session.revision,
                nowWallClockMs = baseWallMs + 2_500L,
                elapsedRealtimeMs = baseElapsedMs + 2_500L,
                bootCount = baseBootCount,
                targetRefireEpochMs = snoozeAt,
                osRegistrationProof = OsSnoozeRegistrationProof.Proven(snoozeAt, token)
            )
        )
        assertTrue((snoozeRes as SessionBridgeOutcome.CanonicalResult).outcome is SessionTransitionOutcome.Success)

        hiltDb.alarmDao().update(alarmGen1.copy(generation = 2))

        val worker = buildBootWorker(scheduler, authority = activeAuthority)
        assertEquals(ListenableWorker.Result.success(), worker.doWork())
        val sweep = worker.lastCanonicalSnoozeRecoveryOutcome as CanonicalSnoozeRecoverySweepOutcome.Completed
        assertEquals(CanonicalSnoozeRecoveryClass.R06_CORRUPT_OR_MISMATCHED_WITNESS, sweep.items.single().classification)
        assertEquals(CanonicalSnoozeRecoveryAction.FAILED_CLOSED_WITNESS_CORRUPT, sweep.items.single().action)
        assertNotNull("R06 must not unverified-cancel PI", lookupSnoozePiNoCreate(alarmGen1.id, token))

        val service = createAlarmServiceForTest(hiltDb, prefs, scheduler, bridge, nowMs = snoozeAt + 100L)
        val latch = CompletableDeferred<Unit>()
        service.testStartAlarmCompletionLatch = latch
        val staleIntent = AlarmFireDismissContract.startServiceIntent(
            context = context,
            alarmId = alarmGen1.id,
            scheduledAt = snoozeAt,
            fireId = "alarm-${alarmGen1.id}-$token",
            restoreEpoch = 7L,
            expectedGeneration = 1,
            issueToken = token
        )
        service.onStartCommand(staleIntent, 0, 1)
        awaitLatch(latch)
        ShadowLooper.idleMainLooper()

        val incident = waitForIncidentMatching(hiltDb, alarmGen1.id) {
            it.reasonCode == "STALE_FIRE_REJECTED_STALE_GENERATION"
        }
        assertEquals(AlarmIncidentEvent.STATUS_FAILED, incident.status)
        assertTrue(hiltDb.alarmSessionDao().getActiveSessionsForAlarm(alarmGen1.id).none {
            it.sessionState == AlarmSessionState.FIRING.name
        })
    }

    // E08: G02 RestoreEpoch mismatch -> recovery R06 (no cancel) + stale PI in AlarmService fail-closed
    @Test
    fun E08_g02_restoreEpochMismatch_failsClosedAcrossRecoveryAndService() = runBlocking {
        clearDbTables(hiltDb)
        val prefs = buildPreferencesMock()
        val scheduler = newHiltScheduler(hiltDb, prefs)
        val sessionRepo = AlarmSessionRepository(hiltDb.alarmSessionDao())
        val bridge = AlarmSessionRuntimeBridge(
            authority = activeAuthority,
            repository = sessionRepo,
            transitionEngine = AlarmSessionTransitionEngine(sessionRepo),
            inactiveAdapter = AlarmSessionInactiveAdapter,
            issuedOccurrenceDao = hiltDb.issuedOccurrenceDao(),
            durableOperationIntentDao = hiltDb.durableOperationIntentDao()
        )
        val alarm = insertNormalAlarm(hiltDb, id = 108L, generation = 1, restoreEpoch = 7L)
        val session = admitFiringSession(bridge, alarm)
        val snoozeAt = baseWallMs + 600_000L
        val token = "tok-e08-${UUID.randomUUID()}"
        assertTrue(
            scheduler.scheduleCanonicalSnoozeTokenized(
                bridgeAuthority = activeAuthority,
                request = CanonicalSnoozeScheduleRequest(
                    sessionId = session.sessionId,
                    sessionAdmissionKey = session.admissionKey,
                    alarmId = alarm.id,
                    snoozeAtMillis = snoozeAt,
                    snoozeIssueToken = token,
                    originalFireId = session.fireId,
                    originalScheduledAt = session.canonicalBaseTriggerMs,
                    expectedAlarmGeneration = 1,
                    expectedSessionRevision = session.revision,
                    nowMs = baseWallMs + 2_000L
                )
            ) is CanonicalSnoozeArmOutcome.Armed
        )
        assertTrue(
            (bridge.onSnooze(
                BridgeSnoozeRequest(
                    sessionId = session.sessionId,
                    expectedVersion = session.sessionVersion,
                    expectedState = session.sessionState,
                    expectedAdmissionKey = session.admissionKey,
                    expectedGeneration = 1,
                    expectedRevision = session.revision,
                    nowWallClockMs = baseWallMs + 2_500L,
                    elapsedRealtimeMs = baseElapsedMs + 2_500L,
                    bootCount = baseBootCount,
                    targetRefireEpochMs = snoozeAt,
                    osRegistrationProof = OsSnoozeRegistrationProof.Proven(snoozeAt, token)
                )
            ) as SessionBridgeOutcome.CanonicalResult).outcome is SessionTransitionOutcome.Success
        )

        ensureMeta(hiltDb, restoreEpoch = 8L)

        val worker = buildBootWorker(scheduler, authority = activeAuthority)
        assertEquals(ListenableWorker.Result.success(), worker.doWork())
        val sweep = worker.lastCanonicalSnoozeRecoveryOutcome as CanonicalSnoozeRecoverySweepOutcome.Completed
        assertEquals(CanonicalSnoozeRecoveryClass.R06_CORRUPT_OR_MISMATCHED_WITNESS, sweep.items.single().classification)
        assertNotNull(lookupSnoozePiNoCreate(alarm.id, token))

        val service = createAlarmServiceForTest(hiltDb, prefs, scheduler, bridge, nowMs = snoozeAt + 100L)
        val latch = CompletableDeferred<Unit>()
        service.testStartAlarmCompletionLatch = latch
        service.onStartCommand(
            AlarmFireDismissContract.startServiceIntent(
                context = context,
                alarmId = alarm.id,
                scheduledAt = snoozeAt,
                fireId = "alarm-${alarm.id}-$token",
                restoreEpoch = 7L,
                expectedGeneration = 1,
                issueToken = token
            ),
            0,
            1
        )
        awaitLatch(latch)
        ShadowLooper.idleMainLooper()

        val incident = waitForIncidentMatching(hiltDb, alarm.id) {
            it.reasonCode == "STALE_FIRE_REJECTED_STALE_RESTORE_EPOCH"
        }
        assertEquals(AlarmIncidentEvent.STATUS_FAILED, incident.status)
        assertTrue(hiltDb.alarmSessionDao().getActiveSessionsForAlarm(alarm.id).none {
            it.sessionState == AlarmSessionState.FIRING.name
        })
    }

    // E09: G03 Alarm deleted or disabled -> recovery R06 (no unverified cancel) & Service fail-closed
    @Test
    fun E09_g03_deletedOrDisabledAlarm_failsClosedWithoutCancelOrSession() = runBlocking {
        clearDbTables(hiltDb)
        val prefs = buildPreferencesMock()
        val scheduler = newHiltScheduler(hiltDb, prefs)
        val sessionRepo = AlarmSessionRepository(hiltDb.alarmSessionDao())
        val bridge = AlarmSessionRuntimeBridge(
            authority = activeAuthority,
            repository = sessionRepo,
            transitionEngine = AlarmSessionTransitionEngine(sessionRepo),
            inactiveAdapter = AlarmSessionInactiveAdapter,
            issuedOccurrenceDao = hiltDb.issuedOccurrenceDao(),
            durableOperationIntentDao = hiltDb.durableOperationIntentDao()
        )

        val alarmDisabled = insertNormalAlarm(hiltDb, id = 1091L, enabled = true, restoreEpoch = 7L)
        val s1 = admitFiringSession(bridge, alarmDisabled)
        val snoozeAt1 = baseWallMs + 600_000L
        val tokDisabled = "tok-e09-dis-${UUID.randomUUID()}"
        assertTrue(
            scheduler.scheduleCanonicalSnoozeTokenized(
                bridgeAuthority = activeAuthority,
                request = CanonicalSnoozeScheduleRequest(
                    sessionId = s1.sessionId,
                    sessionAdmissionKey = s1.admissionKey,
                    alarmId = alarmDisabled.id,
                    snoozeAtMillis = snoozeAt1,
                    snoozeIssueToken = tokDisabled,
                    originalFireId = s1.fireId,
                    originalScheduledAt = s1.canonicalBaseTriggerMs,
                    expectedAlarmGeneration = 1,
                    expectedSessionRevision = s1.revision,
                    nowMs = baseWallMs + 2_000L
                )
            ) is CanonicalSnoozeArmOutcome.Armed
        )
        bridge.onSnooze(
            BridgeSnoozeRequest(
                sessionId = s1.sessionId,
                expectedVersion = s1.sessionVersion,
                expectedState = s1.sessionState,
                expectedAdmissionKey = s1.admissionKey,
                expectedGeneration = 1,
                expectedRevision = s1.revision,
                nowWallClockMs = baseWallMs + 2_500L,
                elapsedRealtimeMs = baseElapsedMs + 2_500L,
                bootCount = baseBootCount,
                targetRefireEpochMs = snoozeAt1,
                osRegistrationProof = OsSnoozeRegistrationProof.Proven(snoozeAt1, tokDisabled)
            )
        )
        hiltDb.alarmDao().update(alarmDisabled.copy(isEnabled = false))

        val alarmDeleted = insertNormalAlarm(hiltDb, id = 1092L, enabled = true, restoreEpoch = 7L)
        val s2 = admitFiringSession(bridge, alarmDeleted)
        val snoozeAt2 = baseWallMs + 650_000L
        val tokDeleted = "tok-e09-del-${UUID.randomUUID()}"
        assertTrue(
            scheduler.scheduleCanonicalSnoozeTokenized(
                bridgeAuthority = activeAuthority,
                request = CanonicalSnoozeScheduleRequest(
                    sessionId = s2.sessionId,
                    sessionAdmissionKey = s2.admissionKey,
                    alarmId = alarmDeleted.id,
                    snoozeAtMillis = snoozeAt2,
                    snoozeIssueToken = tokDeleted,
                    originalFireId = s2.fireId,
                    originalScheduledAt = s2.canonicalBaseTriggerMs,
                    expectedAlarmGeneration = 1,
                    expectedSessionRevision = s2.revision,
                    nowMs = baseWallMs + 2_000L
                )
            ) is CanonicalSnoozeArmOutcome.Armed
        )
        bridge.onSnooze(
            BridgeSnoozeRequest(
                sessionId = s2.sessionId,
                expectedVersion = s2.sessionVersion,
                expectedState = s2.sessionState,
                expectedAdmissionKey = s2.admissionKey,
                expectedGeneration = 1,
                expectedRevision = s2.revision,
                nowWallClockMs = baseWallMs + 2_500L,
                elapsedRealtimeMs = baseElapsedMs + 2_500L,
                bootCount = baseBootCount,
                targetRefireEpochMs = snoozeAt2,
                osRegistrationProof = OsSnoozeRegistrationProof.Proven(snoozeAt2, tokDeleted)
            )
        )
        hiltDb.alarmDao().deleteById(alarmDeleted.id)

        val sweep = scheduler.recoverCanonicalSnoozeWitnesses(activeAuthority)
            as CanonicalSnoozeRecoverySweepOutcome.Completed
        assertEquals(2, sweep.rejectedOrCorruptCount)
        assertTrue(sweep.items.all { it.classification == CanonicalSnoozeRecoveryClass.R06_CORRUPT_OR_MISMATCHED_WITNESS })
        assertNotNull("Disabled alarm R06 must not unverified-cancel PI", lookupSnoozePiNoCreate(alarmDisabled.id, tokDisabled))
        assertNotNull("Deleted alarm R06 must not unverified-cancel PI", lookupSnoozePiNoCreate(alarmDeleted.id, tokDeleted))

        val svc1 = createAlarmServiceForTest(hiltDb, prefs, scheduler, bridge, nowMs = snoozeAt1 + 100L)
        val latch1 = CompletableDeferred<Unit>()
        svc1.testStartAlarmCompletionLatch = latch1
        svc1.onStartCommand(
            AlarmFireDismissContract.startServiceIntent(
                context, alarmDisabled.id, snoozeAt1, "alarm-${alarmDisabled.id}-$tokDisabled",
                restoreEpoch = 7L, expectedGeneration = 1, issueToken = tokDisabled
            ), 0, 1
        )
        awaitLatch(latch1)
        assertEquals("ALARM_DISABLED_START_REJECTED", waitForIncidentMatching(hiltDb, alarmDisabled.id) {
            it.reasonCode == "ALARM_DISABLED_START_REJECTED"
        }.reasonCode)
        assertTrue(hiltDb.alarmSessionDao().getActiveSessionsForAlarm(alarmDisabled.id).none {
            it.sessionState == AlarmSessionState.FIRING.name
        })

        val svc2 = createAlarmServiceForTest(hiltDb, prefs, scheduler, bridge, nowMs = snoozeAt2 + 100L)
        val latch2 = CompletableDeferred<Unit>()
        svc2.testStartAlarmCompletionLatch = latch2
        svc2.onStartCommand(
            AlarmFireDismissContract.startServiceIntent(
                context, alarmDeleted.id, snoozeAt2, "alarm-${alarmDeleted.id}-$tokDeleted",
                restoreEpoch = 7L, expectedGeneration = 1, issueToken = tokDeleted
            ), 0, 2
        )
        awaitLatch(latch2)
        assertEquals("ALARM_ROW_MISSING", waitForIncidentMatching(hiltDb, alarmDeleted.id) {
            it.reasonCode == "ALARM_ROW_MISSING"
        }.reasonCode)
    }

    // E10: G04 Stale snooze token arrival (revoked / completed) fails closed with diagnostic incident
    @Test
    fun E10_g04_staleSnoozeTokenArrival_failsClosedWithDiagnostics() = runBlocking {
        clearDbTables(hiltDb)
        val prefs = buildPreferencesMock()
        val scheduler = newHiltScheduler(hiltDb, prefs)
        val sessionRepo = AlarmSessionRepository(hiltDb.alarmSessionDao())
        val bridge = AlarmSessionRuntimeBridge(
            authority = activeAuthority,
            repository = sessionRepo,
            transitionEngine = AlarmSessionTransitionEngine(sessionRepo),
            inactiveAdapter = AlarmSessionInactiveAdapter,
            issuedOccurrenceDao = hiltDb.issuedOccurrenceDao(),
            durableOperationIntentDao = hiltDb.durableOperationIntentDao()
        )

        val alarm = insertNormalAlarm(hiltDb, id = 110L, generation = 1, restoreEpoch = 7L)
        val session = admitFiringSession(bridge, alarm)
        val snoozeAt = baseWallMs + 600_000L
        val staleToken = "tok-e10-${UUID.randomUUID()}"
        assertTrue(
            scheduler.scheduleCanonicalSnoozeTokenized(
                bridgeAuthority = activeAuthority,
                request = CanonicalSnoozeScheduleRequest(
                    sessionId = session.sessionId,
                    sessionAdmissionKey = session.admissionKey,
                    alarmId = alarm.id,
                    snoozeAtMillis = snoozeAt,
                    snoozeIssueToken = staleToken,
                    originalFireId = session.fireId,
                    originalScheduledAt = session.canonicalBaseTriggerMs,
                    expectedAlarmGeneration = 1,
                    expectedSessionRevision = session.revision,
                    nowMs = baseWallMs + 2_000L
                )
            ) is CanonicalSnoozeArmOutcome.Armed
        )
        val snoozeRes = bridge.onSnooze(
            BridgeSnoozeRequest(
                sessionId = session.sessionId,
                expectedVersion = session.sessionVersion,
                expectedState = session.sessionState,
                expectedAdmissionKey = session.admissionKey,
                expectedGeneration = 1,
                expectedRevision = session.revision,
                nowWallClockMs = baseWallMs + 2_500L,
                elapsedRealtimeMs = baseElapsedMs + 2_500L,
                bootCount = baseBootCount,
                targetRefireEpochMs = snoozeAt,
                osRegistrationProof = OsSnoozeRegistrationProof.Proven(snoozeAt, staleToken)
            )
        )
        val snoozed = ((snoozeRes as SessionBridgeOutcome.CanonicalResult).outcome as SessionTransitionOutcome.Success).session
        bridge.onStop(
            BridgeTerminalRequest(
                sessionId = snoozed.sessionId,
                expectedVersion = snoozed.sessionVersion,
                expectedState = snoozed.sessionState,
                expectedAdmissionKey = snoozed.admissionKey,
                expectedGeneration = snoozed.generation,
                expectedRevision = snoozed.revision,
                nowWallClockMs = baseWallMs + 3_000L,
                elapsedRealtimeMs = baseElapsedMs + 3_000L,
                bootCount = baseBootCount
            )
        )
        scheduler.recoverCanonicalSnoozeWitnesses(activeAuthority)
        assertEquals(IssuedOccurrence.STATUS_REVOKED, hiltDb.issuedOccurrenceDao().getOccurrence(staleToken)?.status)

        val service = createAlarmServiceForTest(hiltDb, prefs, scheduler, bridge, nowMs = snoozeAt + 100L)
        val latch = CompletableDeferred<Unit>()
        service.testStartAlarmCompletionLatch = latch
        service.onStartCommand(
            AlarmFireDismissContract.startServiceIntent(
                context = context,
                alarmId = alarm.id,
                scheduledAt = snoozeAt,
                fireId = "alarm-${alarm.id}-$staleToken",
                restoreEpoch = 7L,
                expectedGeneration = 1,
                issueToken = staleToken
            ),
            0,
            1
        )
        awaitLatch(latch)
        ShadowLooper.idleMainLooper()

        val incident = waitForIncidentMatching(hiltDb, alarm.id) {
            it.reasonCode.startsWith("CANONICAL_START_REJECTED")
        }
        assertEquals(AlarmIncidentEvent.STATUS_FAILED, incident.status)
        assertTrue(incident.reasonCode.contains("INACTIVE_OR_REVOKED_SNOOZE_TOKEN"))
        assertTrue(hiltDb.alarmSessionDao().getActiveSessionsForAlarm(alarm.id).isEmpty())
    }

    // E11: Cold Start MainActivity.onResume verifies Room session truth over stale DataStore
    @Test
    fun E11_coldStart_mainActivity_usesRoomTruthOverStaleDataStore() = runBlocking {
        clearDbTables(hiltDb)
        val alarm = insertNormalAlarm(hiltDb, id = 111L, nextTriggerTime = baseWallMs)
        val sessionRepo = AlarmSessionRepository(hiltDb.alarmSessionDao())
        val bridge = AlarmSessionRuntimeBridge(
            authority = activeAuthority,
            repository = sessionRepo,
            transitionEngine = AlarmSessionTransitionEngine(sessionRepo),
            inactiveAdapter = AlarmSessionInactiveAdapter,
            issuedOccurrenceDao = hiltDb.issuedOccurrenceDao(),
            durableOperationIntentDao = hiltDb.durableOperationIntentDao()
        )
        val prefs = appEntryPoint.preferencesManager()

        // Case A: DataStore falsely says FIRING, but Room has SNOOZED (must NOT launch zombie FiringActivity!)
        val session = admitFiringSession(bridge, alarm, scheduledAt = baseWallMs)
        val snoozeAt = baseWallMs + 600_000L
        val snoozedRes = bridge.onSnooze(
            BridgeSnoozeRequest(
                sessionId = session.sessionId,
                expectedVersion = session.sessionVersion,
                expectedState = session.sessionState,
                expectedAdmissionKey = session.admissionKey,
                expectedGeneration = 1,
                expectedRevision = session.revision,
                nowWallClockMs = baseWallMs + 2_000L,
                elapsedRealtimeMs = baseElapsedMs + 2_000L,
                bootCount = baseBootCount,
                targetRefireEpochMs = snoozeAt,
                osRegistrationProof = OsSnoozeRegistrationProof.Proven(snoozeAt)
            )
        )
        assertTrue((snoozedRes as SessionBridgeOutcome.CanonicalResult).outcome is SessionTransitionOutcome.Success)

        val gen = AlarmGeneration(alarm.id, baseWallMs, session.fireId)
        val fakeStaleFiring = AlarmService.Companion.ActiveAlarmSnapshot(
            alarmId = alarm.id,
            scheduledAt = baseWallMs,
            fireId = session.fireId,
            firedAt = baseWallMs,
            state = "FIRING"
        )
        val ack = CompletableDeferred<PreferencesManager.ActiveAlarmUpdateResult>()
        prefs.enqueueActiveAlarmUpdate(fakeStaleFiring, gen, ack)
        ack.await()
        AlarmService.activeAlarm.set(null)
        drainStartedIntents()

        val ctrlA = Robolectric.buildActivity(MainActivity::class.java)
        val actA = ctrlA.create().get()
        actA.testCanonicalBridgeProvider = { bridge }
        actA.testClockAndBootProvider = { Triple(baseWallMs + 3_000L, baseElapsedMs + 3_000L, baseBootCount) }
        ctrlA.start().resume()
        ShadowLooper.idleMainLooper()
        delay(100)
        ShadowLooper.idleMainLooper()
        val launchedA = shadowOf(app).nextStartedActivity
        assertNotEquals(
            "MainActivity must not launch zombie FiringActivity when Room session is SNOOZED",
            AlarmFiringActivity::class.java.name,
            launchedA?.component?.className
        )
        ctrlA.destroy()

        // Case B: Clear DataStore & activeAlarm, create FIRING Room session -> MainActivity restores from Room!
        clearDbTables(hiltDb)
        val alarmB = insertNormalAlarm(hiltDb, id = 112L, nextTriggerTime = baseWallMs + 10_000L)
        val firingB = admitFiringSession(bridge, alarmB, scheduledAt = baseWallMs + 10_000L)
        val ackClear = CompletableDeferred<PreferencesManager.ActiveAlarmUpdateResult>()
        prefs.enqueueActiveAlarmUpdate(null, gen, ackClear)
        ackClear.await()
        AlarmService.activeAlarm.set(null)
        drainStartedIntents()

        val ctrlB = Robolectric.buildActivity(MainActivity::class.java)
        val actB = ctrlB.create().get()
        actB.testCanonicalBridgeProvider = { bridge }
        actB.testClockAndBootProvider = { Triple(baseWallMs + 12_000L, baseElapsedMs + 12_000L, baseBootCount) }
        ctrlB.start().resume()
        ShadowLooper.idleMainLooper()
        val launchedB = withTimeout(3_000L) {
            while (true) {
                ShadowLooper.idleMainLooper()
                val next = shadowOf(app).nextStartedActivity
                if (next?.component?.className == AlarmFiringActivity::class.java.name) return@withTimeout next
                delay(20L)
            }
            @Suppress("UNREACHABLE_CODE")
            error("unreachable")
        }
        assertEquals(alarmB.id, launchedB.getLongExtra(AlarmScheduler.EXTRA_ALARM_ID, -1L))
        assertEquals(firingB.fireId, launchedB.getStringExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID))
        ctrlB.destroy()
        Unit
    }

    // E12: Cold Start AlarmService ACTION_DISMISS ignores stale DataStore SNOOZED when Room is FIRING
    @Test
    fun E12_coldStart_alarmService_dismissUsesRoomFiringOverStaleDataStore() = runBlocking {
        clearDbTables(hiltDb)
        val alarm = insertNormalAlarm(hiltDb, id = 113L, nextTriggerTime = baseWallMs)
        val sessionRepo = AlarmSessionRepository(hiltDb.alarmSessionDao())
        val bridge = AlarmSessionRuntimeBridge(
            authority = activeAuthority,
            repository = sessionRepo,
            transitionEngine = AlarmSessionTransitionEngine(sessionRepo),
            inactiveAdapter = AlarmSessionInactiveAdapter,
            issuedOccurrenceDao = hiltDb.issuedOccurrenceDao(),
            durableOperationIntentDao = hiltDb.durableOperationIntentDao()
        )
        val firingSession = admitFiringSession(bridge, alarm, scheduledAt = baseWallMs)

        val staleSettings = AppSettings(
            autoSilenceMinutes = 10,
            showAlarmClockIcon = false,
            activeAlarmId = alarm.id,
            activeAlarmScheduledAt = baseWallMs,
            activeAlarmFireId = firingSession.fireId,
            activeAlarmFiredAt = baseWallMs,
            activeAlarmState = "SNOOZED",
            activeAlarmRefireAt = baseWallMs + 600_000L
        )
        val prefs = buildPreferencesMock(staleSettings)
        val scheduler = newHiltScheduler(hiltDb, prefs)

        AlarmService.activeAlarm.set(null)
        val service = createAlarmServiceForTest(hiltDb, prefs, scheduler, bridge, nowMs = baseWallMs + 5_000L)
        val dismissLatch = CompletableDeferred<Unit>()
        service.testOnDismissActionCompletionLatch = dismissLatch

        service.onStartCommand(
            AlarmFireDismissContract.dismissServiceIntent(
                context = context,
                alarmId = alarm.id,
                scheduledAt = baseWallMs,
                fireId = firingSession.fireId
            ),
            0,
            1
        )
        awaitLatch(dismissLatch)
        ShadowLooper.idleMainLooper()

        val terminal = sessionRepo.getSessionById(firingSession.sessionId)!!
        assertEquals(AlarmSessionState.COMPLETED.name, terminal.sessionState)
        assertEquals("DISMISSED", terminal.terminalReason)
        assertTrue(hiltDb.alarmSessionDao().getActiveSessionsForAlarm(alarm.id).isEmpty())
    }

    // E13: Repeated Boot/Cold-Start Recovery sweeps are idempotent (R01/R02/R03/R04 -> R05 + R03)
    @Test
    fun E13_repeatedRecoverySweeps_areIdempotentAcrossProcessDeaths() = runBlocking {
        val h1 = openFreshFileHandle()
        val aR02 = insertNormalAlarm(h1.db, id = 114L)
        val aR03 = insertNormalAlarm(h1.db, id = 115L)
        val sR02 = admitFiringSession(h1.activeBridge, aR02)
        val sR03 = admitFiringSession(h1.activeBridge, aR03)

        val tokR02 = "tok-e13-r02-${UUID.randomUUID()}"
        val tokR03 = "tok-e13-r03-${UUID.randomUUID()}"
        h1.scheduler.scheduleCanonicalSnoozeTokenized(
            activeAuthority,
            CanonicalSnoozeScheduleRequest(
                sR02.sessionId, sR02.admissionKey, aR02.id, baseWallMs + 600_000L, tokR02,
                sR02.fireId, sR02.canonicalBaseTriggerMs, 1, sR02.revision, baseWallMs + 2_000L
            )
        )
        h1.scheduler.scheduleCanonicalSnoozeTokenized(
            activeAuthority,
            CanonicalSnoozeScheduleRequest(
                sR03.sessionId, sR03.admissionKey, aR03.id, baseWallMs + 650_000L, tokR03,
                sR03.fireId, sR03.canonicalBaseTriggerMs, 1, sR03.revision, baseWallMs + 2_000L
            )
        )
        h1.activeBridge.onSnooze(
            BridgeSnoozeRequest(
                sR03.sessionId, sR03.sessionVersion, sR03.sessionState, sR03.admissionKey,
                1, sR03.revision, baseWallMs + 2_500L, baseElapsedMs + 2_500L, baseBootCount,
                targetRefireEpochMs = baseWallMs + 650_000L,
                osRegistrationProof = OsSnoozeRegistrationProof.Proven(baseWallMs + 650_000L, tokR03)
            )
        )

        val h2 = simulateProcessDeathAndReopen()
        val w1 = buildBootWorker(h2.scheduler, authority = activeAuthority)
        assertEquals(ListenableWorker.Result.success(), w1.doWork())
        val sweep1 = w1.lastCanonicalSnoozeRecoveryOutcome as CanonicalSnoozeRecoverySweepOutcome.Completed
        assertEquals(1, sweep1.cleanedCount)
        assertEquals(1, sweep1.retainedCount)

        val h3 = simulateProcessDeathAndReopen()
        val w2 = buildBootWorker(h3.scheduler, authority = activeAuthority)
        assertEquals(ListenableWorker.Result.success(), w2.doWork())
        val sweep2 = w2.lastCanonicalSnoozeRecoveryOutcome as CanonicalSnoozeRecoverySweepOutcome.Completed
        assertEquals(0, sweep2.cleanedCount)
        assertEquals(1, sweep2.retainedCount)
        assertEquals(1, sweep2.alreadyCleanCount)
        assertNotNull(lookupSnoozePiNoCreate(aR03.id, tokR03))
        assertNull(lookupSnoozePiNoCreate(aR02.id, tokR02))

        val w3 = buildBootWorker(h3.scheduler, authority = activeAuthority)
        assertEquals(ListenableWorker.Result.success(), w3.doWork())
        val sweep3 = w3.lastCanonicalSnoozeRecoveryOutcome as CanonicalSnoozeRecoverySweepOutcome.Completed
        assertEquals(0, sweep3.cleanedCount)
        assertEquals(1, sweep3.retainedCount)
        assertEquals(1, sweep3.alreadyCleanCount)
    }

    // E14: Candidate scan excludes unrelated MAIN_V2 active occurrences (0 locks, 0 assessments, 0 R06)
    @Test
    fun E14_candidateScan_excludesMainV2ActiveOccurrencesZeroLockNoise() = runBlocking {
        val h1 = openFreshFileHandle()
        val mainAlarm1 = insertNormalAlarm(h1.db, id = 116L)
        val mainAlarm2 = insertNormalAlarm(h1.db, id = 117L)
        val snoozeAlarm = insertNormalAlarm(h1.db, id = 118L)

        h1.issuedDao.insertSlotInitial(IssueSlot(mainAlarm1.id, "main-tok-issued", 1L))
        h1.issuedDao.insertOccurrence(
            IssuedOccurrence(
                issueToken = "main-tok-issued",
                alarmId = mainAlarm1.id,
                scheduledAt = baseWallMs + 300_000L,
                fireId = "fire-main-1",
                generationId = 1L,
                status = IssuedOccurrence.STATUS_ISSUED,
                outcome = IssuedOccurrence.OUTCOME_PENDING,
                activatedAt = baseWallMs + 1_000L,
                alarmGeneration = 1,
                authorityInstanceToken = "auth-main-1",
                restoreEpoch = 7L,
                scheduleRevision = 1L,
                definitionRevision = 12345L,
                createdAt = baseWallMs,
                updatedAt = baseWallMs
            )
        )

        h1.issuedDao.insertSlotInitial(IssueSlot(mainAlarm2.id, "main-tok-prep", 1L))
        h1.issuedDao.insertOccurrence(
            IssuedOccurrence(
                issueToken = "main-tok-prep",
                alarmId = mainAlarm2.id,
                scheduledAt = baseWallMs + 400_000L,
                fireId = "fire-main-2",
                generationId = 1L,
                status = IssuedOccurrence.STATUS_PREPARED,
                outcome = IssuedOccurrence.OUTCOME_PENDING,
                activatedAt = null,
                alarmGeneration = 1,
                authorityInstanceToken = "auth-main-2",
                restoreEpoch = 7L,
                scheduleRevision = 1L,
                definitionRevision = 67890L,
                createdAt = baseWallMs,
                updatedAt = baseWallMs
            )
        )
        h1.durableDao.insertValidatedIntent(
            DurableOperationIntent(
                operationToken = "main-tok-prep",
                alarmId = mainAlarm2.id,
                operationEpoch = baseWallMs,
                incarnationId = "fire-main-2",
                operationKind = "CANCEL",
                expectedOwnerToken = "auth-main-2",
                expectedScheduleRevision = 1L,
                expectedRestoreEpoch = 7L,
                phase = DurableOperationIntent.PHASE_PENDING,
                intentRevision = 2L,
                originalFireId = "fire-main-2",
                originalScheduledAt = baseWallMs + 400_000L
            )
        )

        val sSnooze = admitFiringSession(h1.activeBridge, snoozeAlarm)
        val snoozeAt = baseWallMs + 600_000L
        val snoozeTok = "tok-e14-${UUID.randomUUID()}"
        h1.scheduler.scheduleCanonicalSnoozeTokenized(
            activeAuthority,
            CanonicalSnoozeScheduleRequest(
                sSnooze.sessionId, sSnooze.admissionKey, snoozeAlarm.id, snoozeAt, snoozeTok,
                sSnooze.fireId, sSnooze.canonicalBaseTriggerMs, 1, sSnooze.revision, baseWallMs + 2_000L
            )
        )
        h1.activeBridge.onSnooze(
            BridgeSnoozeRequest(
                sSnooze.sessionId, sSnooze.sessionVersion, sSnooze.sessionState, sSnooze.admissionKey,
                1, sSnooze.revision, baseWallMs + 2_500L, baseElapsedMs + 2_500L, baseBootCount,
                targetRefireEpochMs = snoozeAt,
                osRegistrationProof = OsSnoozeRegistrationProof.Proven(snoozeAt, snoozeTok)
            )
        )

        val h2 = simulateProcessDeathAndReopen()
        val lockedAlarmIds = mutableListOf<Long>()
        val assessedTokens = mutableListOf<String>()
        h2.scheduler.testOnCanonicalSnoozeSlotLockAcquired = { lockedAlarmIds.add(it) }
        h2.scheduler.testOnCanonicalSnoozeCandidateAssessed = { assessedTokens.add(it) }

        val sweep = h2.scheduler.recoverCanonicalSnoozeWitnesses(activeAuthority)
            as CanonicalSnoozeRecoverySweepOutcome.Completed

        assertEquals(0, sweep.rejectedOrCorruptCount)
        assertEquals(1, sweep.retainedCount)
        assertEquals(listOf(snoozeAlarm.id), lockedAlarmIds)
        assertEquals(listOf(snoozeTok), assessedTokens)
        assertEquals(IssuedOccurrence.STATUS_ISSUED, h2.issuedDao.getOccurrence("main-tok-issued")?.status)
        assertEquals(IssuedOccurrence.STATUS_PREPARED, h2.issuedDao.getOccurrence("main-tok-prep")?.status)
    }

    // E15: Partial failure in BootRescheduleWorker triggers Result.retry() and recovers on retry
    @Test
    fun E15_bootWorker_partialFailureRetriesAndRecoversOnNextAttempt() = runBlocking {
        val h1 = openFreshFileHandle()
        val alarm = insertNormalAlarm(h1.db, id = 119L)
        val session = admitFiringSession(h1.activeBridge, alarm)
        val snoozeAt = baseWallMs + 600_000L
        val token = "tok-e15-${UUID.randomUUID()}"
        h1.scheduler.scheduleCanonicalSnoozeTokenized(
            activeAuthority,
            CanonicalSnoozeScheduleRequest(
                session.sessionId, session.admissionKey, alarm.id, snoozeAt, token,
                session.fireId, session.canonicalBaseTriggerMs, 1, session.revision, baseWallMs + 2_000L
            )
        )

        val h2 = simulateProcessDeathAndReopen()
        h2.scheduler.testCanonicalSnoozeOsCancelException = { IllegalStateException("Transient IPC fault") }
        val wAttempt0 = buildBootWorker(h2.scheduler, authority = activeAuthority, runAttemptCount = 0)
        assertEquals(ListenableWorker.Result.retry(), wAttempt0.doWork())
        val sweep0 = wAttempt0.lastCanonicalSnoozeRecoveryOutcome as CanonicalSnoozeRecoverySweepOutcome.Completed
        assertEquals(1, sweep0.partialFailureCount)
        assertEquals(IssuedOccurrence.STATUS_ISSUED, h2.issuedDao.getOccurrence(token)?.status)
        assertNotNull(lookupSnoozePiNoCreate(alarm.id, token))

        h2.scheduler.testCanonicalSnoozeOsCancelException = null
        val wAttempt1 = buildBootWorker(h2.scheduler, authority = activeAuthority, runAttemptCount = 1)
        assertEquals(ListenableWorker.Result.success(), wAttempt1.doWork())
        val sweep1 = wAttempt1.lastCanonicalSnoozeRecoveryOutcome as CanonicalSnoozeRecoverySweepOutcome.Completed
        assertEquals(0, sweep1.partialFailureCount)
        assertEquals(1, sweep1.cleanedCount)
        assertEquals(IssuedOccurrence.STATUS_REVOKED, h2.issuedDao.getOccurrence(token)?.status)
        assertNull(lookupSnoozePiNoCreate(alarm.id, token))
    }

    // E16: Legitimately retired snooze witnesses whose Alarm definitions were deleted
    // (OS2 Alarms 3 & 5 DB parity) MUST classify as R05_ALREADY_CLEANED_UP so BootRescheduleWorker
    // returns Result.success() without mis-quarantining clean recovery.
    @Test
    fun E16_deletedRetiredSnoozeWitness_classifiedR05_bootWorkerSucceeds() = runBlocking {
        val os2RestoreEpoch = 1796704056677L
        val h1 = openFreshFileHandle()
        val liveAlarm1 = insertNormalAlarm(h1.db, id = 1L, generation = 1, revision = 1, restoreEpoch = os2RestoreEpoch)
        val alarm3 = insertNormalAlarm(h1.db, id = 3L, generation = 1, revision = 1, restoreEpoch = os2RestoreEpoch)
        val alarm5 = insertNormalAlarm(h1.db, id = 5L, generation = 1, revision = 1, restoreEpoch = os2RestoreEpoch)

        val tok3 = "980c88f9-afcb-4d79-89f3-798fef133674"
        val tok5 = "902bd036-794a-4f71-952a-9d489a5f6651"
        val snoozeAt3 = baseWallMs + 60_000L
        val snoozeAt5 = baseWallMs + 120_000L

        suspend fun createAndRetireSnoozeWitness(alarm: Alarm, token: String, snoozeAt: Long) {
            val firing = admitFiringSession(h1.activeBridge, alarm)
            assertTrue(
                h1.scheduler.scheduleCanonicalSnoozeTokenized(
                    bridgeAuthority = activeAuthority,
                    request = CanonicalSnoozeScheduleRequest(
                        sessionId = firing.sessionId,
                        sessionAdmissionKey = firing.admissionKey,
                        alarmId = alarm.id,
                        snoozeAtMillis = snoozeAt,
                        snoozeIssueToken = token,
                        originalFireId = firing.fireId,
                        originalScheduledAt = firing.canonicalBaseTriggerMs,
                        expectedAlarmGeneration = alarm.generation,
                        expectedSessionRevision = firing.revision,
                        nowMs = baseWallMs + 2_000L
                    )
                ) is CanonicalSnoozeArmOutcome.Armed
            )
            val snoozed = ((h1.activeBridge.onSnooze(
                BridgeSnoozeRequest(
                    sessionId = firing.sessionId,
                    expectedVersion = firing.sessionVersion,
                    expectedState = firing.sessionState,
                    expectedAdmissionKey = firing.admissionKey,
                    expectedGeneration = alarm.generation,
                    expectedRevision = firing.revision,
                    nowWallClockMs = baseWallMs + 2_500L,
                    elapsedRealtimeMs = baseElapsedMs + 2_500L,
                    bootCount = baseBootCount,
                    targetRefireEpochMs = snoozeAt,
                    osRegistrationProof = OsSnoozeRegistrationProof.Proven(snoozeAt, token)
                )
            ) as SessionBridgeOutcome.CanonicalResult).outcome as SessionTransitionOutcome.Success).session
            val stopped = ((h1.activeBridge.onStop(
                BridgeTerminalRequest(
                    sessionId = snoozed.sessionId,
                    expectedVersion = snoozed.sessionVersion,
                    expectedState = snoozed.sessionState,
                    expectedAdmissionKey = snoozed.admissionKey,
                    expectedGeneration = snoozed.generation,
                    expectedRevision = snoozed.revision,
                    nowWallClockMs = baseWallMs + 5_000L,
                    elapsedRealtimeMs = baseElapsedMs + 5_000L,
                    bootCount = baseBootCount
                )
            ) as SessionBridgeOutcome.CanonicalResult).outcome as SessionTransitionOutcome.Success).session
            assertEquals(AlarmSessionState.COMPLETED.name, stopped.sessionState)

            val cancelOutcome = h1.scheduler.cancelCanonicalSnoozeTokenized(
                bridgeAuthority = activeAuthority,
                alarmId = alarm.id,
                snoozeIssueToken = token,
                expectedAlarmGeneration = alarm.generation,
                expectedSessionRevision = snoozed.revision,
                expectedScheduledAt = snoozeAt
            )
            assertTrue("Expected CancelledAndRevoked, got $cancelOutcome", cancelOutcome is CanonicalSnoozeCancelOutcome.CancelledAndRevoked)
            assertEquals(IssuedOccurrence.STATUS_REVOKED, h1.issuedDao.getOccurrence(token)?.status)
            assertEquals(DurableOperationIntent.PHASE_COMPLETED, h1.durableDao.getIntentByToken(token)?.phase)
        }

        createAndRetireSnoozeWitness(alarm3, tok3, snoozeAt3)
        createAndRetireSnoozeWitness(alarm5, tok5, snoozeAt5)

        // Legitimately delete Alarms 3 & 5 while preserving live Alarm 1 and retired session/witness history
        h1.alarmRepo.deleteById(alarm3.id)
        h1.alarmRepo.deleteById(alarm5.id)
        assertNull(h1.alarmRepo.getById(alarm3.id))
        assertNull(h1.alarmRepo.getById(alarm5.id))
        assertNotNull(h1.alarmRepo.getById(liveAlarm1.id))

        val h2 = simulateProcessDeathAndReopen()
        every { h2.calculator.calculate(match { it.id == liveAlarm1.id }, any()) } returns (baseWallMs + 86_400_000L)
        every { h2.calculator.calculate(match { it.id == liveAlarm1.id }) } returns (baseWallMs + 86_400_000L)

        assertEquals(
            CanonicalSnoozeRecoveryClass.R05_ALREADY_CLEANED_UP,
            h2.scheduler.classifyCanonicalSnoozeWitness(activeAuthority, tok3)
        )
        assertEquals(
            CanonicalSnoozeRecoveryClass.R05_ALREADY_CLEANED_UP,
            h2.scheduler.classifyCanonicalSnoozeWitness(activeAuthority, tok5)
        )

        val workerParams = mockk<WorkerParameters>(relaxed = true).apply {
            every { inputData } returns Data.EMPTY
            every { runAttemptCount } returns 0
        }
        val fullGraphWorker = BootRescheduleWorker(
            context = context,
            workerParams = workerParams,
            alarmScheduler = h2.scheduler,
            routeAuthority = ProductionSchedulingRouteAuthority(),
            alarmRepository = h2.alarmRepo,
            sessionRuntimeBridgeAuthority = activeAuthority,
            alarmSessionRepository = h2.sessionRepo,
            alarmSessionTransitionEngine = h2.transitionEngine,
            alarmSessionRuntimeBridge = h2.activeBridge,
            preferencesManager = h2.prefs
        ).apply {
            allowPartialCanonicalTestHarness = true
            canonicalWallClockProvider = { baseWallMs + 10_000L }
            canonicalElapsedRealtimeProvider = { baseElapsedMs + 10_000L }
            canonicalBootCountProvider = { baseBootCount + 1L }
        }

        val result = fullGraphWorker.doWork()
        val summary = fullGraphWorker.lastCanonicalRecoverySummary
        assertEquals("Unexpected BootRescheduleWorker result; summary=$summary", ListenableWorker.Result.success(), result)
        requireNotNull(summary)
        assertTrue("Deleted retired witnesses must allow clean BootRescheduleWorker completion", summary.isCleanCompletion)
        val sweep = summary.snoozeWitnessOutcome as CanonicalSnoozeRecoverySweepOutcome.Completed
        assertEquals(2, sweep.alreadyCleanCount)
        assertEquals(0, sweep.rejectedOrCorruptCount)
        assertEquals(0, sweep.cleanedCount)
        assertTrue(sweep.items.all { it.action == CanonicalSnoozeRecoveryAction.NO_OP_ALREADY_CLEAN })
    }
}
