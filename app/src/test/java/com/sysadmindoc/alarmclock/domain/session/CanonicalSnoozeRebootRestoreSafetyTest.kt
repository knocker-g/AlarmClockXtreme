package com.sysadmindoc.alarmclock.domain.session

import android.app.AlarmManager
import android.app.Application
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.WorkManager
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.squareup.moshi.Moshi
import com.sysadmindoc.alarmclock.data.backup.RecoveryOutcome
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
import com.sysadmindoc.alarmclock.domain.AlarmScheduler
import com.sysadmindoc.alarmclock.domain.CanonicalSnoozeArmOutcome
import com.sysadmindoc.alarmclock.domain.CanonicalSnoozeRecoveryClass
import com.sysadmindoc.alarmclock.domain.CanonicalSnoozeRecoverySweepOutcome
import com.sysadmindoc.alarmclock.domain.CanonicalSnoozeScheduleRequest
import com.sysadmindoc.alarmclock.domain.MainSlotApplier
import com.sysadmindoc.alarmclock.domain.NextAlarmCalculator
import com.sysadmindoc.alarmclock.domain.ProductionSchedulingRoute
import com.sysadmindoc.alarmclock.domain.ProductionSchedulingRouteAuthority
import com.sysadmindoc.alarmclock.domain.ScheduleAuthorityOwner
import com.sysadmindoc.alarmclock.domain.ScheduleOutcome
import com.sysadmindoc.alarmclock.receiver.AlarmReceiver
import com.sysadmindoc.alarmclock.worker.BootRescheduleWorker
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.spyk
import io.mockk.unmockkStatic
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
import org.robolectric.shadows.ShadowAlarmManager
import java.io.File
import java.time.DayOfWeek
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class CanonicalSnoozeRebootRestoreSafetyTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var dbFile: File
    private var fileDb: AlarmDatabase? = null

    private lateinit var inactiveAuthority: SessionRuntimeBridgeAuthority
    private lateinit var activeAuthority: SessionRuntimeBridgeAuthority

    private val baseWallMs = 1_860_000_000_000L
    private val baseElapsedMs = 800_000L
    private val baseBootCount = 11L

    private data class FileDbHandle(
        val db: AlarmDatabase,
        val alarmRepo: AlarmRepository,
        val sessionRepo: AlarmSessionRepository,
        val issuedDao: IssuedOccurrenceDao,
        val durableDao: DurableOperationIntentDao,
        val incidentRepo: AlarmIncidentRepository,
        val activeBridge: AlarmSessionRuntimeBridge,
        val calculator: NextAlarmCalculator,
        val prefs: PreferencesManager,
        val scheduler: AlarmScheduler
    )

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        clearJournalFiles()
        clearScheduledAlarms()
        dbFile = tempFolder.newFile("x1_test.db")
        inactiveAuthority = SessionRuntimeBridgeAuthority()
        activeAuthority = SessionRuntimeBridgeAuthority.createTestActiveAuthority()
    }

    @After
    fun tearDown() {
        runCatching { unmockkStatic(PendingIntent::class) }
        runCatching { unmockkStatic(WorkManager::class) }
        clearJournalFiles()
        clearScheduledAlarms()
        fileDb?.let { if (it.isOpen) it.close() }
        fileDb = null
    }

    private fun openFreshFileHandle(
        calculator: NextAlarmCalculator = mockk(relaxed = true)
    ): FileDbHandle {
        fileDb?.let { if (it.isOpen) it.close() }
        val db = Room.databaseBuilder(context, AlarmDatabase::class.java, dbFile.absolutePath)
            .allowMainThreadQueries()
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
            every { isSettingsLoaded } returns true
            every { getCachedSettings() } returns AppSettings(showAlarmClockIcon = false)
            coEvery { getCurrentSettings() } returns AppSettings(showAlarmClockIcon = false)
            coEvery { update(any()) } returns Unit
        }
        val owner = ScheduleAuthorityOwner(
            authorityDao = db.scheduleAuthorityDao(),
            mainSlotApplier = MainSlotApplier { true },
            exactPermissionChecker = { true },
            context = context
        )
        val scheduler = AlarmScheduler(
            context = context,
            repository = alarmRepo,
            calculator = calculator,
            preferencesManager = prefs,
            holidayRepository = mockk<HolidayRepository>(relaxed = true),
            alarmIncidentRepository = incidentRepo,
            weatherRepository = mockk<WeatherRepository>(relaxed = true),
            scheduleAuthorityOwnerProvider = javax.inject.Provider { owner },
            routeAuthority = ProductionSchedulingRouteAuthority()
        )
        return FileDbHandle(
            db = db,
            alarmRepo = alarmRepo,
            sessionRepo = sessionRepo,
            issuedDao = issuedDao,
            durableDao = durableDao,
            incidentRepo = incidentRepo,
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
        return openFreshFileHandle(calculator)
    }

    private fun clearJournalFiles() {
        File(context.filesDir, RestoreJournalCoordinator.JOURNAL_FILENAME).delete()
        File(context.filesDir, "${RestoreJournalCoordinator.JOURNAL_FILENAME}.bak").delete()
    }

    @Suppress("DEPRECATION")
    private fun clearScheduledAlarms() {
        val shadowAm = shadowOf(context.getSystemService(Context.ALARM_SERVICE) as AlarmManager)
        while (shadowAm.peekNextScheduledAlarm() != null) {
            shadowAm.getNextScheduledAlarm()
        }
    }

    private fun shadowAlarmManager(): ShadowAlarmManager =
        shadowOf(context.getSystemService(Context.ALARM_SERVICE) as AlarmManager)

    private fun lookupSnoozePiNoCreate(alarmId: Long, token: String): PendingIntent? {
        val intent = Intent(context, AlarmReceiver::class.java).apply {
            action = "com.sysadmindoc.alarmclock.ALARM_FIRE"
            data = android.net.Uri.parse(
                "alarmclock://alarm/issue?alarmId=$alarmId&token=${android.net.Uri.encode(token)}"
            )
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

    private fun initTestWorkManager(
        executor: Executor,
        schedulerProvider: () -> AlarmScheduler,
        authorityProvider: () -> SessionRuntimeBridgeAuthority?,
        onWorkerConstructed: ((BootRescheduleWorker) -> Unit)? = null
    ) {
        val factory = object : WorkerFactory() {
            override fun createWorker(
                appContext: Context,
                workerClassName: String,
                workerParameters: WorkerParameters
            ): ListenableWorker? {
                if (workerClassName != BootRescheduleWorker::class.java.name) return null
                val auth = authorityProvider()
                return BootRescheduleWorker(
                    context = appContext,
                    workerParams = workerParameters,
                    alarmScheduler = schedulerProvider(),
                    routeAuthority = ProductionSchedulingRouteAuthority(),
                    sessionRuntimeBridgeAuthority = auth
                ).also { worker ->
                    worker.allowPartialCanonicalTestHarness = (auth?.isBridgeActive() == true)
                    onWorkerConstructed?.invoke(worker)
                }
            }
        }
        val config = Configuration.Builder()
            .setExecutor(executor)
            .setTaskExecutor(executor)
            .setWorkerFactory(factory)
            .build()
        WorkManagerTestInitHelper.initializeTestWorkManager(context, config)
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
            repeatDays = if (repeating) DayOfWeek.entries.toSet() else emptySet(),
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

    private suspend fun armAndTransitionToSnoozed(
        handle: FileDbHandle,
        alarm: Alarm,
        snoozeAt: Long,
        token: String
    ): AlarmSessionEntity {
        val session = admitFiringSession(handle.activeBridge, alarm)
        val armOutcome = handle.scheduler.scheduleCanonicalSnoozeTokenized(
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
        assertTrue("Expected Armed, got $armOutcome", armOutcome is CanonicalSnoozeArmOutcome.Armed)
        val snoozeOutcome = handle.activeBridge.onSnooze(
            BridgeSnoozeRequest(
                sessionId = session.sessionId,
                expectedVersion = session.sessionVersion,
                expectedState = session.sessionState,
                expectedAdmissionKey = session.admissionKey,
                expectedGeneration = alarm.generation,
                expectedRevision = session.revision,
                nowWallClockMs = baseWallMs + 2_500L,
                elapsedRealtimeMs = baseElapsedMs + 2_500L,
                bootCount = baseBootCount,
                targetRefireEpochMs = snoozeAt,
                osRegistrationProof = OsSnoozeRegistrationProof.Proven(snoozeAt, token)
            )
        )
        return ((snoozeOutcome as SessionBridgeOutcome.CanonicalResult).outcome as SessionTransitionOutcome.Success).session
    }

    private suspend fun insertR02Witness(
        handle: FileDbHandle,
        alarm: Alarm,
        snoozeAt: Long,
        token: String
    ): AlarmSessionEntity {
        val session = admitFiringSession(handle.activeBridge, alarm)
        val armOutcome = handle.scheduler.scheduleCanonicalSnoozeTokenized(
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
        assertTrue("Expected Armed, got $armOutcome", armOutcome is CanonicalSnoozeArmOutcome.Armed)
        return session
    }

    private fun buildCoordinator(
        handle: FileDbHandle,
        authority: SessionRuntimeBridgeAuthority
    ): RestoreJournalCoordinator {
        // Test helper uses existing RestoreJournalCoordinator constructor + test authority hook
        return RestoreJournalCoordinator(
            context = context,
            database = handle.db,
            preferencesManager = handle.prefs,
            alarmScheduler = handle.scheduler,
            moshi = Moshi.Builder().build()
        ).also { coord ->
            // In production/test-active integration, authority determines whether post-restore canonical recovery triggers
            coord.javaClass.declaredFields.firstOrNull {
                it.name == "testSessionRuntimeBridgeAuthorityOverride"
            }?.let { f ->
                f.isAccessible = true
                f.set(coord, authority)
            }
        }
    }

    // X01: R03 + exact OS PI exists -> RETAINED_VALID_SNOOZE
    @Test
    fun X01_r03_exactOsPiExists_retainedValidSnooze() = runBlocking {
        val h1 = openFreshFileHandle()
        val alarm = insertNormalAlarm(h1.db, id = 201L)
        val snoozeAt = baseWallMs + 600_000L
        val token = "tok-x01-${UUID.randomUUID()}"
        val snoozed = armAndTransitionToSnoozed(h1, alarm, snoozeAt, token)

        val h2 = simulateProcessDeathAndReopen()
        assertNotNull(lookupSnoozePiNoCreate(alarm.id, token))

        val sweep = h2.scheduler.recoverCanonicalSnoozeWitnesses(activeAuthority)
            as CanonicalSnoozeRecoverySweepOutcome.Completed

        assertEquals(1, sweep.retainedCount)
        assertEquals(1, sweep.items.size)
        val item = sweep.items.single()
        assertEquals(CanonicalSnoozeRecoveryClass.R03_VALID_SNOOZED_RETAINED, item.classification)
        assertEquals("RETAINED_VALID_SNOOZE", item.action.name)
        assertNotNull(lookupSnoozePiNoCreate(alarm.id, token))
        assertEquals(AlarmSessionState.SNOOZED.name, h2.sessionRepo.getSessionById(snoozed.sessionId)?.sessionState)
        assertEquals(IssuedOccurrence.STATUS_ISSUED, h2.issuedDao.getOccurrence(token)?.status)
        assertEquals(DurableOperationIntent.PHASE_COMPLETED, h2.durableDao.getIntentByToken(token)?.phase)
    }

    // X02: R03 + OS PI absent (wiped by reboot/force-stop) -> OS_REGISTRATION_MISSING
    @Test
    fun X02_r03_osPiAbsent_classifiedAsOsRegistrationMissing() = runBlocking {
        val h1 = openFreshFileHandle()
        val alarm = insertNormalAlarm(h1.db, id = 202L)
        val snoozeAt = baseWallMs + 600_000L
        val token = "tok-x02-${UUID.randomUUID()}"
        armAndTransitionToSnoozed(h1, alarm, snoozeAt, token)

        // Simulate reboot / force-stop wiping OS AlarmManager & PendingIntents
        clearScheduledAlarms()
        lookupSnoozePiNoCreate(alarm.id, token)?.cancel()
        assertNull(lookupSnoozePiNoCreate(alarm.id, token))

        val h2 = simulateProcessDeathAndReopen()
        val sweep = h2.scheduler.recoverCanonicalSnoozeWitnesses(activeAuthority)
            as CanonicalSnoozeRecoverySweepOutcome.Completed

        assertEquals(0, sweep.retainedCount)
        assertEquals(1, sweep.items.size)
        val item = sweep.items.single()
        assertEquals(CanonicalSnoozeRecoveryClass.R03_VALID_SNOOZED_RETAINED, item.classification)
        assertEquals("OS_REGISTRATION_MISSING", item.action.name)

        val incidents = h2.db.alarmIncidentEventDao().getRecent(20)
            .filter { it.alarmId == alarm.id && it.reasonCode == "CANONICAL_SNOOZE_OS_REGISTRATION_MISSING" }
        assertTrue("Expected KNO-163 diagnostic incident for missing OS registration", incidents.isNotEmpty())
        assertEquals(AlarmIncidentEvent.STATUS_FAILED, incidents.first().status)
    }

    // X03: OS PI lookup throws -> OS_PRESENCE_UNKNOWN (distinct from MISSING and RETAINED)
    @Test
    fun X03_r03_osPiLookupThrows_classifiedAsOsPresenceUnknown() = runBlocking {
        val h1 = openFreshFileHandle()
        val alarm = insertNormalAlarm(h1.db, id = 203L)
        val snoozeAt = baseWallMs + 600_000L
        val token = "tok-x03-${UUID.randomUUID()}"
        val snoozed = armAndTransitionToSnoozed(h1, alarm, snoozeAt, token)

        val h2 = simulateProcessDeathAndReopen()
        mockkStatic(PendingIntent::class)
        try {
            every {
                PendingIntent.getBroadcast(any(), eq(80001), any(), any())
            } throws SecurityException("Simulated PendingIntent IPC lookup failure")

            val sweep = h2.scheduler.recoverCanonicalSnoozeWitnesses(activeAuthority)
                as CanonicalSnoozeRecoverySweepOutcome.Completed

            assertEquals(0, sweep.retainedCount)
            assertEquals(1, sweep.items.size)
            val item = sweep.items.single()
            assertEquals(CanonicalSnoozeRecoveryClass.R03_VALID_SNOOZED_RETAINED, item.classification)
            assertEquals("OS_PRESENCE_UNKNOWN", item.action.name)
            assertEquals(AlarmSessionState.SNOOZED.name, h2.sessionRepo.getSessionById(snoozed.sessionId)?.sessionState)
            assertEquals(IssuedOccurrence.STATUS_ISSUED, h2.issuedDao.getOccurrence(token)?.status)
            assertEquals(DurableOperationIntent.PHASE_COMPLETED, h2.durableDao.getIntentByToken(token)?.phase)

            val incidents = h2.db.alarmIncidentEventDao().getRecent(20)
                .filter { it.alarmId == alarm.id && it.reasonCode == "CANONICAL_SNOOZE_OS_PRESENCE_UNKNOWN" }
            assertTrue("Expected KNO-163 diagnostic incident for unknown OS presence", incidents.isNotEmpty())
            assertEquals(AlarmIncidentEvent.STATUS_UNKNOWN, incidents.first().status)
        } finally {
            unmockkStatic(PendingIntent::class)
        }
    }

    // X04: Missing OS PI result preserves Room witness without creating a new session
    @Test
    fun X04_missingResult_preservesRoomWitnessAndNoNewSession() = runBlocking {
        val h1 = openFreshFileHandle()
        val alarm = insertNormalAlarm(h1.db, id = 204L)
        val snoozeAt = baseWallMs + 600_000L
        val token = "tok-x04-${UUID.randomUUID()}"
        val snoozed = armAndTransitionToSnoozed(h1, alarm, snoozeAt, token)

        clearScheduledAlarms()
        lookupSnoozePiNoCreate(alarm.id, token)?.cancel()

        val h2 = simulateProcessDeathAndReopen()
        val sessionsBefore = h2.db.alarmSessionDao().getActiveSessionsForAlarm(alarm.id)
        val sweep = h2.scheduler.recoverCanonicalSnoozeWitnesses(activeAuthority)
            as CanonicalSnoozeRecoverySweepOutcome.Completed

        assertEquals("OS_REGISTRATION_MISSING", sweep.items.single().action.name)
        assertEquals(0, sweep.retainedCount)
        assertEquals(0, sweep.cleanedCount)

        val sessionsAfter = h2.db.alarmSessionDao().getActiveSessionsForAlarm(alarm.id)
        assertEquals(sessionsBefore.size, sessionsAfter.size)
        val reloaded = h2.sessionRepo.getSessionById(snoozed.sessionId)!!
        assertEquals(AlarmSessionState.SNOOZED.name, reloaded.sessionState)
        assertEquals(snoozeAt, reloaded.refireEpochMs)
        assertEquals(IssuedOccurrence.STATUS_ISSUED, h2.issuedDao.getOccurrence(token)?.status)
        assertEquals(DurableOperationIntent.PHASE_COMPLETED, h2.durableDao.getIntentByToken(token)?.phase)
    }

    // X05: Missing OS PI result preserves Legacy R and sibling S2
    @Test
    fun X05_missingResult_preservesLegacyNormalAndSiblingSnooze() = runBlocking {
        val h1 = openFreshFileHandle()
        val alarmR = insertNormalAlarm(h1.db, id = 205L, nextTriggerTime = baseWallMs + 86_400_000L)
        val alarmS1 = insertNormalAlarm(h1.db, id = 206L)
        val alarmS2 = insertNormalAlarm(h1.db, id = 207L)

        every { h1.calculator.calculate(match { it.id == alarmR.id }, any()) } returns alarmR.nextTriggerTime
        every { h1.calculator.calculate(match { it.id == alarmR.id }) } returns alarmR.nextTriggerTime
        assertTrue(h1.scheduler.schedule(alarmR, requestWidgetUpdate = false) is ScheduleOutcome.Armed)

        val tokS1 = "tok-x05-s1-${UUID.randomUUID()}"
        val tokS2 = "tok-x05-s2-${UUID.randomUUID()}"
        val s1 = armAndTransitionToSnoozed(h1, alarmS1, baseWallMs + 600_000L, tokS1)
        val s2 = armAndTransitionToSnoozed(h1, alarmS2, baseWallMs + 660_000L, tokS2)

        // Wipe ONLY S1's OS PI; leave Legacy R and S2 PIs intact
        lookupSnoozePiNoCreate(alarmS1.id, tokS1)?.cancel()
        assertNull(lookupSnoozePiNoCreate(alarmS1.id, tokS1))
        assertNotNull(lookupLegacyNormalPiNoCreate(alarmR.id))
        assertNotNull(lookupSnoozePiNoCreate(alarmS2.id, tokS2))

        val h2 = simulateProcessDeathAndReopen()
        val sweep = h2.scheduler.recoverCanonicalSnoozeWitnesses(activeAuthority)
            as CanonicalSnoozeRecoverySweepOutcome.Completed

        val byToken = sweep.items.associateBy { it.snoozeIssueToken }
        assertEquals("OS_REGISTRATION_MISSING", byToken.getValue(tokS1).action.name)
        assertEquals("RETAINED_VALID_SNOOZE", byToken.getValue(tokS2).action.name)
        assertEquals(1, sweep.retainedCount)

        assertNotNull("Legacy R PI must be preserved", lookupLegacyNormalPiNoCreate(alarmR.id))
        assertNotNull("Sibling S2 PI must be preserved", lookupSnoozePiNoCreate(alarmS2.id, tokS2))
        assertEquals(AlarmSessionState.SNOOZED.name, h2.sessionRepo.getSessionById(s1.sessionId)?.sessionState)
        assertEquals(AlarmSessionState.SNOOZED.name, h2.sessionRepo.getSessionById(s2.sessionId)?.sessionState)
    }

    // X06: Restore PREPARED -> Recovery blocked without mutating OS or Room
    @Test
    fun X06_restorePrepared_blocksRecoveryWithoutMutating() = runBlocking {
        val h1 = openFreshFileHandle()
        val alarm = insertNormalAlarm(h1.db, id = 208L)
        val snoozeAt = baseWallMs + 600_000L
        val token = "tok-x06-${UUID.randomUUID()}"
        insertR02Witness(h1, alarm, snoozeAt, token)

        val coordinator = buildCoordinator(h1, activeAuthority)
        coordinator.prepareTransaction(AppSettings(), listOf(alarm), emptyList())

        val workerParams = mockk<WorkerParameters>(relaxed = true).apply {
            every { inputData } returns androidx.work.Data.EMPTY
        }
        val worker = BootRescheduleWorker(
            context = context,
            workerParams = workerParams,
            alarmScheduler = h1.scheduler,
            routeAuthority = ProductionSchedulingRouteAuthority(),
            sessionRuntimeBridgeAuthority = activeAuthority
        )

        val result = worker.doWork()
        assertEquals(ListenableWorker.Result.success(), result)
        assertTrue(
            "Expected BlockedByRestoreFence, got ${worker.lastCanonicalSnoozeRecoveryOutcome}",
            worker.lastCanonicalSnoozeRecoveryOutcome is CanonicalSnoozeRecoverySweepOutcome.BlockedByRestoreFence
        )
        assertFalse(worker.lastCanonicalSnoozeRecoveryOutcome is CanonicalSnoozeRecoverySweepOutcome.Completed)
        assertNotNull(lookupSnoozePiNoCreate(alarm.id, token))
        assertEquals(IssuedOccurrence.STATUS_ISSUED, h1.issuedDao.getOccurrence(token)?.status)
        assertEquals(DurableOperationIntent.PHASE_PENDING, h1.durableDao.getIntentByToken(token)?.phase)
    }

    // X07: Restore finalized (PHASE_COMMITTED -> RECOVERED_NEW) -> Recovery re-enqueued & executed after journal delete
    @Test
    fun X07_restoreFinalized_committed_reEnqueuesAndExecutesCanonicalRecovery() = runBlocking {
        val h1 = openFreshFileHandle()
        val alarm = insertNormalAlarm(h1.db, id = 209L)
        val snoozeAt = baseWallMs + 600_000L
        val token = "tok-x07-${UUID.randomUUID()}"
        insertR02Witness(h1, alarm, snoozeAt, token)
        assertNotNull(lookupSnoozePiNoCreate(alarm.id, token))

        val workerOutcomes = CopyOnWriteArrayList<Pair<Boolean, CanonicalSnoozeRecoverySweepOutcome?>>()
        lateinit var coordinator: RestoreJournalCoordinator
        initTestWorkManager(
            executor = SynchronousExecutor(),
            schedulerProvider = { h1.scheduler },
            authorityProvider = { activeAuthority },
            onWorkerConstructed = { worker ->
                worker.onCanonicalSnoozeRecoveryOutcome = { sweep ->
                    workerOutcomes.add(coordinator.hasUnresolvedJournal() to sweep)
                }
            }
        )

        coordinator = buildCoordinator(h1, activeAuthority)
        coordinator.prepareTransaction(AppSettings(), listOf(alarm), emptyList())
        coordinator.markCommitted()

        val outcome = coordinator.checkAndRecover()
        assertEquals(RecoveryOutcome.RECOVERED_NEW, outcome)
        assertEquals(BootRescheduleWorker.PostRestoreEnqueueOutcome.Enqueued, coordinator.lastPostRestoreEnqueueOutcome)
        assertFalse(coordinator.hasUnresolvedJournal())
        withTimeout(5_000L) {
            while (workerOutcomes.isEmpty()) {
                delay(10L)
            }
        }
        val (journalStillPresentAtWorkerRun, sweep) = workerOutcomes.last()
        assertFalse("Journal must be deleted before post-restore recovery runs", journalStillPresentAtWorkerRun)
        val completed = sweep as CanonicalSnoozeRecoverySweepOutcome.Completed
        assertEquals(1, completed.cleanedCount)
        assertNull(lookupSnoozePiNoCreate(alarm.id, token))
        assertEquals(IssuedOccurrence.STATUS_REVOKED, h1.issuedDao.getOccurrence(token)?.status)
    }

    // X08: Restore rollback (PHASE_PREPARED -> RESTORED_OLD) -> Recovery re-enqueued & executed after journal delete
    @Test
    fun X08_restoreRollback_prepared_reEnqueuesAndExecutesCanonicalRecovery() = runBlocking {
        val h1 = openFreshFileHandle()
        val alarm = insertNormalAlarm(h1.db, id = 210L)
        val snoozeAt = baseWallMs + 600_000L
        val token = "tok-x08-${UUID.randomUUID()}"
        insertR02Witness(h1, alarm, snoozeAt, token)

        val workerOutcomes = CopyOnWriteArrayList<Pair<Boolean, CanonicalSnoozeRecoverySweepOutcome?>>()
        lateinit var coordinator: RestoreJournalCoordinator
        initTestWorkManager(
            executor = SynchronousExecutor(),
            schedulerProvider = { h1.scheduler },
            authorityProvider = { activeAuthority },
            onWorkerConstructed = { worker ->
                worker.onCanonicalSnoozeRecoveryOutcome = { sweep ->
                    workerOutcomes.add(coordinator.hasUnresolvedJournal() to sweep)
                }
            }
        )

        coordinator = buildCoordinator(h1, activeAuthority)
        coordinator.prepareTransaction(AppSettings(), listOf(alarm), emptyList())

        val outcome = coordinator.checkAndRecover()
        assertEquals(RecoveryOutcome.RESTORED_OLD, outcome)
        assertEquals(BootRescheduleWorker.PostRestoreEnqueueOutcome.Enqueued, coordinator.lastPostRestoreEnqueueOutcome)
        assertFalse(coordinator.hasUnresolvedJournal())
        withTimeout(5_000L) {
            while (workerOutcomes.isEmpty()) {
                delay(10L)
            }
        }
        val (journalStillPresentAtWorkerRun, sweep) = workerOutcomes.last()
        assertFalse("Journal must be deleted before post-restore recovery runs", journalStillPresentAtWorkerRun)
        assertTrue(
            "Post-restore worker must not stay blocked by restore fence, was $sweep",
            sweep is CanonicalSnoozeRecoverySweepOutcome.Completed
        )
    }

    // X09: Repeated finalize -> no harmful duplication & idempotent recovery
    @Test
    fun X09_repeatedFinalize_noHarmfulDuplicationAndIdempotent() = runBlocking {
        val h1 = openFreshFileHandle()
        val alarm = insertNormalAlarm(h1.db, id = 211L)
        val snoozeAt = baseWallMs + 600_000L
        val token = "tok-x09-${UUID.randomUUID()}"
        insertR02Witness(h1, alarm, snoozeAt, token)

        val workerRunCount = AtomicInteger(0)
        val completedSweeps = CopyOnWriteArrayList<CanonicalSnoozeRecoverySweepOutcome.Completed>()
        initTestWorkManager(
            executor = SynchronousExecutor(),
            schedulerProvider = { h1.scheduler },
            authorityProvider = { activeAuthority },
            onWorkerConstructed = { worker ->
                worker.onCanonicalSnoozeRecoveryOutcome = { sweep ->
                    if (sweep is CanonicalSnoozeRecoverySweepOutcome.Completed) {
                        completedSweeps.add(sweep)
                    }
                    workerRunCount.incrementAndGet()
                }
            }
        )

        val coordinator = buildCoordinator(h1, activeAuthority)
        coordinator.prepareTransaction(AppSettings(), listOf(alarm), emptyList())
        coordinator.markCommitted()
        assertEquals(RecoveryOutcome.RECOVERED_NEW, coordinator.checkAndRecover())
        withTimeout(5_000L) {
            while (workerRunCount.get() < 1) {
                delay(10L)
            }
        }
        assertEquals(1, workerRunCount.get())

        // Second checkAndRecover() with no journal returns NONE and MUST NOT duplicate enqueue
        coordinator.lastPostRestoreEnqueueOutcome = null
        assertEquals(RecoveryOutcome.NONE, coordinator.checkAndRecover())
        assertNull(coordinator.lastPostRestoreEnqueueOutcome)
        delay(100L)
        assertEquals(1, workerRunCount.get())

        // A second separate restore finalize runs idempotently with R05_ALREADY_CLEANED_UP
        coordinator.prepareTransaction(AppSettings(), listOf(alarm), emptyList())
        coordinator.markCommitted()
        assertEquals(RecoveryOutcome.RECOVERED_NEW, coordinator.checkAndRecover())
        withTimeout(5_000L) {
            while (workerRunCount.get() < 2) {
                delay(10L)
            }
        }
        assertEquals(2, workerRunCount.get())
        assertEquals(1, completedSweeps[0].cleanedCount)
        assertEquals(0, completedSweeps[1].cleanedCount)
        assertEquals(1, completedSweeps[1].alreadyCleanCount)
        assertEquals(0, completedSweeps[1].rejectedOrCorruptCount)
    }

    // X10: Worker and Restore race -> APPEND_OR_REPLACE prevents lost wake without cancelling active worker
    @Test
    fun X10_workerAndRestoreRace_noLostWakeAndActiveWorkerNotCancelled() = runBlocking {
        val h1 = openFreshFileHandle()
        val alarm = insertNormalAlarm(h1.db, id = 212L)
        val snoozeAt = baseWallMs + 600_000L
        val token = "tok-x10-${UUID.randomUUID()}"
        insertR02Witness(h1, alarm, snoozeAt, token)

        val coordinator = buildCoordinator(h1, activeAuthority)
        coordinator.prepareTransaction(AppSettings(), listOf(alarm), emptyList())

        val w1HitFence = CountDownLatch(1)
        val allowW1Finish = CountDownLatch(1)
        val w2Completed = CountDownLatch(1)
        val outcomes = CopyOnWriteArrayList<CanonicalSnoozeRecoverySweepOutcome>()
        val workerSeq = AtomicInteger(0)

        val singleThreadExecutor = Executors.newSingleThreadExecutor()
        try {
            initTestWorkManager(
                executor = singleThreadExecutor,
                schedulerProvider = { h1.scheduler },
                authorityProvider = { activeAuthority },
                onWorkerConstructed = { worker ->
                    val index = workerSeq.incrementAndGet()
                    worker.onCanonicalSnoozeRecoveryOutcome = { sweep ->
                        outcomes.add(sweep)
                        if (index == 1) {
                            w1HitFence.countDown()
                            allowW1Finish.await(5, TimeUnit.SECONDS)
                        } else {
                            w2Completed.countDown()
                        }
                    }
                }
            )

            // W1 starts on BOOT_COMPLETED while journal is PREPARED
            BootRescheduleWorker.enqueue(context, Intent.ACTION_BOOT_COMPLETED, forceRecalculate = false)
            assertTrue("W1 did not reach BlockedByRestoreFence in time", w1HitFence.await(5, TimeUnit.SECONDS))

            // While W1 is still RUNNING, Restore finalizes & deletes journal -> enqueues post-restore W2
            assertEquals(RecoveryOutcome.RESTORED_OLD, coordinator.checkAndRecover())
            assertFalse(coordinator.hasUnresolvedJournal())

            // Allow W1 to finish normally; W2 must execute afterwards without being dropped
            allowW1Finish.countDown()
            assertTrue("W2 post-restore worker wake was lost!", w2Completed.await(5, TimeUnit.SECONDS))
            withTimeout(5_000L) {
                while (outcomes.size < 2) {
                    delay(10L)
                }
            }
            assertTrue(outcomes[0] is CanonicalSnoozeRecoverySweepOutcome.BlockedByRestoreFence)
            assertTrue(outcomes[1] is CanonicalSnoozeRecoverySweepOutcome.Completed)
        } finally {
            allowW1Finish.countDown()
            singleThreadExecutor.shutdownNow()
        }
    }

    // X11: No deadlock across Restore recoveryMutex and Scheduler recovery gate under SynchronousExecutor
    //      + failed post-restore enqueue leaves diagnosable incident without corrupting finalized restore
    @Test
    fun X11_noDeadlockAcrossRestoreAndSchedulerLocks() = runBlocking {
        val h1 = openFreshFileHandle()
        val alarm = insertNormalAlarm(h1.db, id = 213L)
        val snoozeAt = baseWallMs + 600_000L
        val token = "tok-x11-${UUID.randomUUID()}"
        insertR02Witness(h1, alarm, snoozeAt, token)

        val executedSyncCount = AtomicInteger(0)
        initTestWorkManager(
            executor = SynchronousExecutor(),
            schedulerProvider = { h1.scheduler },
            authorityProvider = { activeAuthority },
            onWorkerConstructed = { worker ->
                worker.onCanonicalSnoozeRecoveryOutcome = { sweep ->
                    if (sweep is CanonicalSnoozeRecoverySweepOutcome.Completed) {
                        executedSyncCount.incrementAndGet()
                    }
                }
            }
        )

        val coordinator = buildCoordinator(h1, activeAuthority)
        coordinator.prepareTransaction(AppSettings(), listOf(alarm), emptyList())
        coordinator.markCommitted()

        val outcome = withTimeout(5_000L) {
            coordinator.checkAndRecover()
        }
        assertEquals(RecoveryOutcome.RECOVERED_NEW, outcome)
        assertEquals(BootRescheduleWorker.PostRestoreEnqueueOutcome.Enqueued, coordinator.lastPostRestoreEnqueueOutcome)
        withTimeout(5_000L) {
            while (executedSyncCount.get() < 1) {
                delay(10L)
            }
        }
        assertEquals(1, executedSyncCount.get())
        assertFalse(coordinator.hasUnresolvedJournal())
        assertEquals(IssuedOccurrence.STATUS_REVOKED, h1.issuedDao.getOccurrence(token)?.status)

        // Verify post-restore enqueue failure is diagnosable without losing finalized restore outcome
        coordinator.postRestoreEnqueueOverrideForTest = {
            BootRescheduleWorker.PostRestoreEnqueueOutcome.EnqueueFailed(
                IllegalStateException("Simulated WorkManager enqueue failure")
            )
        }
        coordinator.prepareTransaction(AppSettings(), listOf(alarm), emptyList())
        coordinator.markCommitted()
        assertEquals(RecoveryOutcome.RECOVERED_NEW, coordinator.checkAndRecover())
        assertTrue(coordinator.lastPostRestoreEnqueueOutcome is BootRescheduleWorker.PostRestoreEnqueueOutcome.EnqueueFailed)
        assertFalse(coordinator.hasUnresolvedJournal())
        val enqueueFailedIncidents = h1.db.alarmIncidentEventDao().getRecent(20)
            .filter { it.reasonCode == "CANONICAL_SNOOZE_POST_RESTORE_ENQUEUE_FAILED" }
        assertTrue("Expected diagnostic incident on post-restore enqueue failure", enqueueFailedIncidents.isNotEmpty())
        assertEquals(AlarmIncidentEvent.STATUS_FAILED, enqueueFailedIncidents.first().status)
    }

    // X12: Production OFF (SessionRuntimeBridgeAuthority = false) -> zero canonical IO & zero post-restore canonical enqueue
    @Test
    fun X12_productionOff_zeroCanonicalIoAndLegacyOnly() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AlarmDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            ensureMeta(db, restoreEpoch = 7L)
            val alarm = insertNormalAlarm(db, id = 214L)
            val spyIssued = spyk(db.issuedOccurrenceDao())
            val spyDurable = spyk(db.durableOperationIntentDao())
            val spySession = spyk(db.alarmSessionDao())
            val spyDb = spyk(db)
            every { spyDb.issuedOccurrenceDao() } returns spyIssued
            every { spyDb.durableOperationIntentDao() } returns spyDurable
            every { spyDb.alarmSessionDao() } returns spySession

            val alarmRepo = AlarmRepository(spyDb, spyDb.alarmDao(), spyDb.alarmGroupDao())
            val prefs = mockk<PreferencesManager>(relaxed = true).apply {
                every { isSettingsLoaded } returns true
                every { getCachedSettings() } returns AppSettings(showAlarmClockIcon = false)
                coEvery { getCurrentSettings() } returns AppSettings(showAlarmClockIcon = false)
                coEvery { update(any()) } returns Unit
            }
            val scheduler = AlarmScheduler(
                context = context,
                repository = alarmRepo,
                calculator = mockk(relaxed = true),
                preferencesManager = prefs,
                holidayRepository = mockk(relaxed = true),
                alarmIncidentRepository = AlarmIncidentRepository(db.alarmIncidentEventDao(), context),
                weatherRepository = mockk(relaxed = true),
                routeAuthority = ProductionSchedulingRouteAuthority()
            )

            mockkStatic(WorkManager::class)
            val mockWm = mockk<WorkManager>(relaxed = true)
            every { WorkManager.getInstance(any<Context>()) } returns mockWm

            val coordinator = RestoreJournalCoordinator(
                context = context,
                database = spyDb,
                preferencesManager = prefs,
                alarmScheduler = scheduler,
                moshi = Moshi.Builder().build()
            )
            coordinator.prepareTransaction(AppSettings(), listOf(alarm), emptyList())
            coordinator.markCommitted()
            assertEquals(RecoveryOutcome.RECOVERED_NEW, coordinator.checkAndRecover())

            // Under Production OFF, RestoreJournalCoordinator must NOT enqueue post-restore WorkManager work
            io.mockk.verify(exactly = 0) {
                mockWm.enqueueUniqueWork(
                    eq(BootRescheduleWorker.WORK_NAME),
                    any(),
                    any<androidx.work.OneTimeWorkRequest>()
                )
            }

            // And BootRescheduleWorker with inactive authority does zero canonical IO
            val params = mockk<WorkerParameters>(relaxed = true).apply {
                every { inputData } returns androidx.work.Data.EMPTY
            }
            val worker = BootRescheduleWorker(
                context = context,
                workerParams = params,
                alarmScheduler = scheduler,
                routeAuthority = ProductionSchedulingRouteAuthority(),
                sessionRuntimeBridgeAuthority = inactiveAuthority
            )
            assertEquals(ListenableWorker.Result.success(), worker.doWork())
            assertEquals(
                CanonicalSnoozeRecoverySweepOutcome.BridgeInactive,
                worker.lastCanonicalSnoozeRecoveryOutcome
            )
            assertEquals(ProductionSchedulingRoute.LEGACY_ONLY, ProductionSchedulingRouteAuthority().currentRoute)
            assertFalse(inactiveAuthority.isBridgeActive())
            coVerify(exactly = 0) { spyIssued.getActiveCanonicalSnoozeCandidateOccurrences() }
            coVerify(exactly = 0) { spyDurable.getSnoozeIntents() }
            coVerify(exactly = 0) { spySession.getSessionById(any()) }
        } finally {
            db.close()
        }
    }

    // X13: Generation / RestoreEpoch mismatch -> R06 Fail-closed (even when OS PI absent)
    @Test
    fun X13_generationAndRestoreEpochMismatch_r06FailClosed() = runBlocking {
        // Case A: Generation mismatch
        val h1 = openFreshFileHandle()
        val alarmGen = insertNormalAlarm(h1.db, id = 215L, generation = 1, restoreEpoch = 7L)
        val tokenGen = "tok-x13-gen-${UUID.randomUUID()}"
        val sGen = armAndTransitionToSnoozed(h1, alarmGen, baseWallMs + 600_000L, tokenGen)
        lookupSnoozePiNoCreate(alarmGen.id, tokenGen)?.cancel()
        h1.db.alarmDao().update(alarmGen.copy(generation = 2))

        val sweepGen = h1.scheduler.recoverCanonicalSnoozeWitnesses(activeAuthority)
            as CanonicalSnoozeRecoverySweepOutcome.Completed
        val itemGen = sweepGen.items.single { it.snoozeIssueToken == tokenGen }
        assertEquals(CanonicalSnoozeRecoveryClass.R06_CORRUPT_OR_MISMATCHED_WITNESS, itemGen.classification)
        assertEquals("FAILED_CLOSED_WITNESS_CORRUPT", itemGen.action.name)
        assertEquals(0, sweepGen.retainedCount)
        assertEquals(AlarmSessionState.SNOOZED.name, h1.sessionRepo.getSessionById(sGen.sessionId)?.sessionState)

        // Case B: RestoreEpoch mismatch
        val alarmEpoch = insertNormalAlarm(h1.db, id = 216L, generation = 1, restoreEpoch = 7L)
        val tokenEpoch = "tok-x13-ep-${UUID.randomUUID()}"
        armAndTransitionToSnoozed(h1, alarmEpoch, baseWallMs + 660_000L, tokenEpoch)
        ensureMeta(h1.db, restoreEpoch = 8L)

        val sweepEpoch = h1.scheduler.recoverCanonicalSnoozeWitnesses(activeAuthority)
            as CanonicalSnoozeRecoverySweepOutcome.Completed
        val itemEpoch = sweepEpoch.items.single { it.snoozeIssueToken == tokenEpoch }
        assertEquals(CanonicalSnoozeRecoveryClass.R06_CORRUPT_OR_MISMATCHED_WITNESS, itemEpoch.classification)
        assertEquals("FAILED_CLOSED_WITNESS_CORRUPT", itemEpoch.action.name)
        assertNotNull("R06 must not unverified-cancel OS PI", lookupSnoozePiNoCreate(alarmEpoch.id, tokenEpoch))
    }

    // X14: Existing R01/R02/R04/R05 behavior unchanged alongside X1-A R03 presence checks
    @Test
    fun X14_existingR01R02R04R05_unchangedAlongsideX1aR03Checks() = runBlocking {
        val h1 = openFreshFileHandle()
        val aR01 = insertNormalAlarm(h1.db, id = 217L)
        val aR02 = insertNormalAlarm(h1.db, id = 218L)
        val aR03Present = insertNormalAlarm(h1.db, id = 219L)
        val aR03Missing = insertNormalAlarm(h1.db, id = 220L)
        val aR04 = insertNormalAlarm(h1.db, id = 221L)
        val aR05 = insertNormalAlarm(h1.db, id = 222L)

        // R01: FIRING + PREPARED + PENDING
        val sR01 = admitFiringSession(h1.activeBridge, aR01)
        val tokR01 = "tok-x14-r01-${UUID.randomUUID()}"
        h1.issuedDao.insertSlotInitial(IssueSlot(aR01.id, null, 1L))
        h1.issuedDao.insertOccurrence(
            IssuedOccurrence(
                issueToken = tokR01,
                alarmId = aR01.id,
                scheduledAt = baseWallMs + 600_000L,
                fireId = AlarmIncidentEvent.fireIdFor(aR01.id, baseWallMs + 600_000L),
                generationId = 2L,
                status = IssuedOccurrence.STATUS_PREPARED,
                outcome = IssuedOccurrence.OUTCOME_PENDING,
                alarmGeneration = aR01.generation,
                authorityInstanceToken = sR01.admissionKey,
                restoreEpoch = 7L,
                scheduleRevision = sR01.revision.toLong(),
                definitionRevision = 0L,
                createdAt = baseWallMs + 2_000L,
                updatedAt = baseWallMs + 2_000L
            )
        )
        h1.durableDao.insertValidatedIntent(
            DurableOperationIntent(
                operationToken = tokR01,
                alarmId = aR01.id,
                operationEpoch = baseWallMs + 2_000L,
                incarnationId = sR01.sessionId,
                operationKind = "SNOOZE",
                expectedOwnerToken = sR01.admissionKey,
                expectedScheduleRevision = sR01.revision.toLong(),
                expectedRestoreEpoch = 7L,
                phase = DurableOperationIntent.PHASE_PENDING,
                intentRevision = 1L,
                originalFireId = sR01.fireId,
                originalScheduledAt = sR01.canonicalBaseTriggerMs,
                candidateSnoozeAt = baseWallMs + 600_000L
            )
        )

        // R02: FIRING + ISSUED + PENDING
        val tokR02 = "tok-x14-r02-${UUID.randomUUID()}"
        insertR02Witness(h1, aR02, baseWallMs + 610_000L, tokR02)

        // R03 Present: SNOOZED + ISSUED + COMPLETED + OS PI present
        val tokR03Present = "tok-x14-r03p-${UUID.randomUUID()}"
        armAndTransitionToSnoozed(h1, aR03Present, baseWallMs + 620_000L, tokR03Present)

        // R03 Missing: SNOOZED + ISSUED + COMPLETED + OS PI wiped
        val tokR03Missing = "tok-x14-r03m-${UUID.randomUUID()}"
        armAndTransitionToSnoozed(h1, aR03Missing, baseWallMs + 630_000L, tokR03Missing)
        lookupSnoozePiNoCreate(aR03Missing.id, tokR03Missing)?.cancel()

        // R04: COMPLETED session + lingering ISSUED snooze
        val tokR04 = "tok-x14-r04-${UUID.randomUUID()}"
        val sR04 = armAndTransitionToSnoozed(h1, aR04, baseWallMs + 640_000L, tokR04)
        h1.activeBridge.onStop(
            BridgeTerminalRequest(
                sessionId = sR04.sessionId,
                expectedVersion = sR04.sessionVersion,
                expectedState = sR04.sessionState,
                expectedAdmissionKey = sR04.admissionKey,
                expectedGeneration = sR04.generation,
                expectedRevision = sR04.revision,
                nowWallClockMs = baseWallMs + 3_000L,
                elapsedRealtimeMs = baseElapsedMs + 3_000L,
                bootCount = baseBootCount
            )
        )

        // R05: REVOKED + ABORTED
        val sR05 = admitFiringSession(h1.activeBridge, aR05)
        val tokR05 = "tok-x14-r05-${UUID.randomUUID()}"
        h1.issuedDao.insertSlotInitial(IssueSlot(aR05.id, null, 1L))
        h1.issuedDao.insertOccurrence(
            IssuedOccurrence(
                issueToken = tokR05,
                alarmId = aR05.id,
                scheduledAt = baseWallMs + 650_000L,
                fireId = AlarmIncidentEvent.fireIdFor(aR05.id, baseWallMs + 650_000L),
                generationId = 2L,
                status = IssuedOccurrence.STATUS_REVOKED,
                outcome = IssuedOccurrence.OUTCOME_PENDING,
                alarmGeneration = aR05.generation,
                authorityInstanceToken = sR05.admissionKey,
                restoreEpoch = 7L,
                scheduleRevision = sR05.revision.toLong(),
                definitionRevision = 0L,
                createdAt = baseWallMs + 2_000L,
                updatedAt = baseWallMs + 2_000L
            )
        )
        h1.durableDao.insertValidatedIntent(
            DurableOperationIntent(
                operationToken = tokR05,
                alarmId = aR05.id,
                operationEpoch = baseWallMs + 2_000L,
                incarnationId = sR05.sessionId,
                operationKind = "SNOOZE",
                expectedOwnerToken = sR05.admissionKey,
                expectedScheduleRevision = sR05.revision.toLong(),
                expectedRestoreEpoch = 7L,
                phase = DurableOperationIntent.PHASE_ABORTED,
                intentRevision = 1L,
                originalFireId = sR05.fireId,
                originalScheduledAt = sR05.canonicalBaseTriggerMs,
                candidateSnoozeAt = baseWallMs + 650_000L
            )
        )

        val h2 = simulateProcessDeathAndReopen()
        val sweep = h2.scheduler.recoverCanonicalSnoozeWitnesses(activeAuthority)
            as CanonicalSnoozeRecoverySweepOutcome.Completed

        val byToken = sweep.items.associateBy { it.snoozeIssueToken }
        assertEquals("COMPENSATED_AND_REVOKED", byToken.getValue(tokR01).action.name)
        assertEquals("COMPENSATED_AND_REVOKED", byToken.getValue(tokR02).action.name)
        assertEquals("RETAINED_VALID_SNOOZE", byToken.getValue(tokR03Present).action.name)
        assertEquals("OS_REGISTRATION_MISSING", byToken.getValue(tokR03Missing).action.name)
        assertEquals("COMPENSATED_AND_REVOKED", byToken.getValue(tokR04).action.name)
        assertEquals("NO_OP_ALREADY_CLEAN", byToken.getValue(tokR05).action.name)
        assertEquals(3, sweep.cleanedCount)
        assertEquals(1, sweep.retainedCount)
        assertEquals(1, sweep.alreadyCleanCount)
        assertEquals(0, sweep.rejectedOrCorruptCount)
    }

    // X15: KNO-163 deferred -> zero blind OS re-arm on OS_REGISTRATION_MISSING, diagnostic evidence preserved
    @Test
    fun X15_kno163Deferred_noBlindOsReArmOnMissingRegistration() = runBlocking {
        val h1 = openFreshFileHandle()
        val alarm = insertNormalAlarm(h1.db, id = 223L)
        val snoozeAt = baseWallMs + 600_000L
        val token = "tok-x15-${UUID.randomUUID()}"
        val snoozed = armAndTransitionToSnoozed(h1, alarm, snoozeAt, token)

        clearScheduledAlarms()
        lookupSnoozePiNoCreate(alarm.id, token)?.cancel()
        assertEquals(0, shadowAlarmManager().scheduledAlarms.size)

        val h2 = simulateProcessDeathAndReopen()
        val sweep = h2.scheduler.recoverCanonicalSnoozeWitnesses(activeAuthority)
            as CanonicalSnoozeRecoverySweepOutcome.Completed

        assertEquals(1, sweep.items.size)
        assertEquals("OS_REGISTRATION_MISSING", sweep.items.single().action.name)
        assertEquals(0, sweep.retainedCount)
        assertNull("KNO-163 deferred: must NOT blindly re-arm snooze PI", lookupSnoozePiNoCreate(alarm.id, token))
        assertEquals("KNO-163 deferred: must NOT schedule any OS alarm", 0, shadowAlarmManager().scheduledAlarms.size)
        assertEquals(AlarmSessionState.SNOOZED.name, h2.sessionRepo.getSessionById(snoozed.sessionId)?.sessionState)
        assertEquals(IssuedOccurrence.STATUS_ISSUED, h2.issuedDao.getOccurrence(token)?.status)
        assertEquals(DurableOperationIntent.PHASE_COMPLETED, h2.durableDao.getIntentByToken(token)?.phase)
    }
}
