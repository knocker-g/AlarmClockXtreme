package com.sysadmindoc.alarmclock.domain.session

import android.app.AlarmManager
import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.sysadmindoc.alarmclock.data.backup.RestoreJournalCoordinator
import com.sysadmindoc.alarmclock.data.local.AlarmDatabase
import com.sysadmindoc.alarmclock.data.local.DurableOperationIntentDao
import com.sysadmindoc.alarmclock.data.local.IssuedOccurrenceDao
import com.sysadmindoc.alarmclock.data.local.entity.AlarmIncidentEvent
import com.sysadmindoc.alarmclock.data.local.entity.AlarmSessionEntity
import com.sysadmindoc.alarmclock.data.local.entity.DurableOperationIntent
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
import com.sysadmindoc.alarmclock.domain.AlarmScheduler
import com.sysadmindoc.alarmclock.domain.CanonicalSnoozeArmOutcome
import com.sysadmindoc.alarmclock.domain.CanonicalSnoozeRecoveryAction
import com.sysadmindoc.alarmclock.domain.CanonicalSnoozeRecoveryClass
import com.sysadmindoc.alarmclock.domain.CanonicalSnoozeRecoverySweepOutcome
import com.sysadmindoc.alarmclock.domain.CanonicalSnoozeScheduleRequest
import com.sysadmindoc.alarmclock.domain.NextAlarmCalculator
import com.sysadmindoc.alarmclock.domain.ProductionSchedulingRoute
import com.sysadmindoc.alarmclock.domain.ProductionSchedulingRouteAuthority
import com.sysadmindoc.alarmclock.domain.ScheduleOutcome
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.CancellationException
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
import org.robolectric.shadows.ShadowAlarmManager
import java.io.File
import java.security.MessageDigest
import java.time.DayOfWeek
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class CanonicalSnoozeWitnessRecoveryTest {

    private lateinit var context: Context
    private lateinit var db: AlarmDatabase
    private lateinit var alarmRepo: AlarmRepository
    private lateinit var sessionRepo: AlarmSessionRepository
    private lateinit var issuedDao: IssuedOccurrenceDao
    private lateinit var durableDao: DurableOperationIntentDao
    private lateinit var transitionEngine: AlarmSessionTransitionEngine
    private lateinit var inactiveAuthority: SessionRuntimeBridgeAuthority
    private lateinit var activeAuthority: SessionRuntimeBridgeAuthority
    private lateinit var activeBridge: AlarmSessionRuntimeBridge
    private lateinit var scheduler: AlarmScheduler

    private val calculator: NextAlarmCalculator = mockk(relaxed = true)
    private val preferencesManager: PreferencesManager = mockk(relaxed = true)
    private val holidayRepository: HolidayRepository = mockk(relaxed = true)
    private val alarmIncidentRepository: AlarmIncidentRepository = mockk(relaxed = true)
    private val weatherRepository: WeatherRepository = mockk(relaxed = true)

    private val baseWallMs = 1_800_000_000_000L
    private val baseElapsedMs = 500_000L
    private val baseBootCount = 5L

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        clearJournalFiles()

        mockkStatic(androidx.work.WorkManager::class)
        val mockWorkManager = mockk<androidx.work.WorkManager>(relaxed = true)
        every { androidx.work.WorkManager.getInstance(any<Context>()) } returns mockWorkManager

        db = Room.inMemoryDatabaseBuilder(context, AlarmDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        alarmRepo = AlarmRepository(
            dao = db.alarmDao(),
            groupDao = db.alarmGroupDao(),
            database = db
        )
        sessionRepo = AlarmSessionRepository(db.alarmSessionDao())
        issuedDao = db.issuedOccurrenceDao()
        durableDao = db.durableOperationIntentDao()
        transitionEngine = AlarmSessionTransitionEngine(sessionRepo)

        inactiveAuthority = SessionRuntimeBridgeAuthority()
        activeAuthority = SessionRuntimeBridgeAuthority.createTestActiveAuthority()
        activeBridge = AlarmSessionRuntimeBridge(
            authority = activeAuthority,
            repository = sessionRepo,
            transitionEngine = transitionEngine,
            inactiveAdapter = AlarmSessionInactiveAdapter,
            issuedOccurrenceDao = issuedDao,
            durableOperationIntentDao = durableDao
        )

        every { preferencesManager.getCachedSettings() } returns AppSettings(showAlarmClockIcon = false)
        coEvery { preferencesManager.getCurrentSettings() } returns AppSettings(showAlarmClockIcon = false)

        scheduler = AlarmScheduler(
            context = context,
            repository = alarmRepo,
            calculator = calculator,
            preferencesManager = preferencesManager,
            holidayRepository = holidayRepository,
            alarmIncidentRepository = alarmIncidentRepository,
            weatherRepository = weatherRepository,
            routeAuthority = ProductionSchedulingRouteAuthority()
        )
    }

    @After
    fun tearDown() {
        clearJournalFiles()
        scheduler.testAlarmManager = null
        scheduler.testCanonicalSnoozeIssuedCasOverride = null
        scheduler.testCanonicalSnoozeOsCancelException = null
        scheduler.testCanonicalSnoozeDbRevokeException = null
        unmockkStatic(androidx.work.WorkManager::class)
        db.close()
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
        val json = org.json.JSONObject().apply {
            put("formatVersion", formatVersion)
            put("transactionId", UUID.randomUUID().toString())
            put("phase", phase)
            put("createdAt", System.currentTimeMillis())
            put("snapshotJson", snapshotJson)
            put("checksum", checksum)
        }
        File(context.filesDir, RestoreJournalCoordinator.JOURNAL_FILENAME).writeText(json.toString())
    }

    private fun shadowAlarmManager(): ShadowAlarmManager =
        shadowOf(context.getSystemService(Context.ALARM_SERVICE) as AlarmManager)

    private suspend fun ensureMeta(restoreEpoch: Long = 7L) {
        db.scheduleAuthorityDao().insertMeta(
            ScheduleAuthorityMeta(
                id = 1,
                restoreEpoch = restoreEpoch,
                bootstrapState = "INITIALIZED"
            )
        )
    }

    private suspend fun insertNormalAlarm(
        id: Long,
        generation: Int = 1,
        revision: Int = 1,
        nextTriggerTime: Long = baseWallMs + 86_400_000L,
        repeating: Boolean = true,
        enabled: Boolean = true,
        restoreEpoch: Long = 7L
    ): Alarm {
        ensureMeta(restoreEpoch)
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

    private suspend fun armLegacyNormal(alarm: Alarm, triggerMs: Long) {
        every { calculator.calculate(match { it.id == alarm.id }, any()) } returns triggerMs
        every { calculator.calculate(match { it.id == alarm.id }) } returns triggerMs
        val outcome = scheduler.schedule(alarm, requestWidgetUpdate = false)
        assertTrue("Expected legacy schedule Armed, got $outcome", outcome is ScheduleOutcome.Armed)
    }

    private suspend fun admitFiringSession(
        alarm: Alarm,
        scheduledAt: Long = baseWallMs,
        nowMs: Long = baseWallMs + 1_000L
    ): AlarmSessionEntity {
        val outcome = activeBridge.onStart(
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

    private suspend fun armSnoozeOnly(
        alarm: Alarm,
        firingSession: AlarmSessionEntity,
        snoozeAt: Long,
        token: String = UUID.randomUUID().toString(),
        nowMs: Long = baseWallMs + 5_000L
    ): String {
        val arm = scheduler.scheduleCanonicalSnoozeTokenized(
            bridgeAuthority = activeAuthority,
            request = CanonicalSnoozeScheduleRequest(
                sessionId = firingSession.sessionId,
                sessionAdmissionKey = firingSession.admissionKey,
                alarmId = alarm.id,
                snoozeAtMillis = snoozeAt,
                snoozeIssueToken = token,
                originalFireId = firingSession.fireId,
                originalScheduledAt = firingSession.canonicalBaseTriggerMs,
                expectedAlarmGeneration = alarm.generation,
                expectedSessionRevision = firingSession.revision,
                nowMs = nowMs
            )
        )
        assertTrue("Expected Armed, got $arm", arm is CanonicalSnoozeArmOutcome.Armed)
        return token
    }

    private suspend fun commitSnoozeSession(
        session: AlarmSessionEntity,
        snoozeAt: Long,
        token: String,
        nowMs: Long = baseWallMs + 6_000L
    ): AlarmSessionEntity {
        val res = activeBridge.onSnooze(
            BridgeSnoozeRequest(
                sessionId = session.sessionId,
                expectedVersion = session.sessionVersion,
                expectedState = session.sessionState,
                expectedAdmissionKey = session.admissionKey,
                expectedGeneration = session.generation,
                expectedRevision = session.revision,
                nowWallClockMs = nowMs,
                elapsedRealtimeMs = baseElapsedMs + 6_000L,
                bootCount = baseBootCount,
                targetRefireEpochMs = snoozeAt,
                osRegistrationProof = OsSnoozeRegistrationProof.Proven(
                    armedTriggerEpochMs = snoozeAt,
                    snoozeIssueToken = token
                )
            )
        )
        return ((res as SessionBridgeOutcome.CanonicalResult).outcome as SessionTransitionOutcome.Success).session
    }

    private suspend fun terminateSessionViaStop(
        session: AlarmSessionEntity,
        nowMs: Long = baseWallMs + 10_000L
    ): AlarmSessionEntity {
        val res = activeBridge.onStop(
            BridgeTerminalRequest(
                sessionId = session.sessionId,
                expectedVersion = session.sessionVersion,
                expectedState = session.sessionState,
                expectedAdmissionKey = session.admissionKey,
                expectedGeneration = session.generation,
                expectedRevision = session.revision,
                nowWallClockMs = nowMs,
                elapsedRealtimeMs = baseElapsedMs + 10_000L,
                bootCount = baseBootCount
            )
        )
        return ((res as SessionBridgeOutcome.CanonicalResult).outcome as SessionTransitionOutcome.Success).session
    }

    @Test
    fun C1_01_r01WindowAPreparedPendingCompensatedSafely() = runBlocking {
        val alarm = insertNormalAlarm(id = 401L, generation = 2, revision = 1, restoreEpoch = 7L)
        armLegacyNormal(alarm, baseWallMs + 86_400_000L)
        val firing = admitFiringSession(alarm)
        val snoozeAt = baseWallMs + 600_000L
        val tokenA = UUID.randomUUID().toString()

        val crashResult = runCatching {
            scheduler.scheduleCanonicalSnoozeTokenized(
                bridgeAuthority = activeAuthority,
                request = CanonicalSnoozeScheduleRequest(
                    sessionId = firing.sessionId,
                    sessionAdmissionKey = firing.admissionKey,
                    alarmId = alarm.id,
                    snoozeAtMillis = snoozeAt,
                    snoozeIssueToken = tokenA,
                    originalFireId = firing.fireId,
                    originalScheduledAt = firing.canonicalBaseTriggerMs,
                    expectedAlarmGeneration = alarm.generation,
                    expectedSessionRevision = firing.revision,
                    nowMs = baseWallMs + 5_000L
                ),
                onPreOsRegistrationBarrier = { throw IllegalStateException("SIMULATED_WINDOW_A_CRASH") }
            )
        }
        assertTrue(crashResult.isFailure)
        assertNull(scheduler.lookupTokenizedPendingIntentForCancel(alarm.id, tokenA))
        assertEquals(1, shadowAlarmManager().scheduledAlarms.size)
        assertEquals(
            CanonicalSnoozeRecoveryClass.R01_WINDOW_A_PREPARED_PENDING,
            scheduler.classifyCanonicalSnoozeWitness(activeAuthority, tokenA)
        )

        val sweep = scheduler.recoverCanonicalSnoozeWitnesses(activeAuthority)
        assertTrue("Expected Completed sweep, got $sweep", sweep is CanonicalSnoozeRecoverySweepOutcome.Completed)
        val completed = sweep as CanonicalSnoozeRecoverySweepOutcome.Completed
        assertEquals(1, completed.cleanedCount)
        val item = completed.items.single()
        assertEquals(CanonicalSnoozeRecoveryClass.R01_WINDOW_A_PREPARED_PENDING, item.classification)
        assertEquals(CanonicalSnoozeRecoveryAction.COMPENSATED_AND_REVOKED, item.action)
        assertEquals(IssuedOccurrence.STATUS_REVOKED, issuedDao.getOccurrence(tokenA)?.status)
        assertEquals(DurableOperationIntent.PHASE_ABORTED, durableDao.getIntentByToken(tokenA)?.phase)
        assertEquals(AlarmSessionState.FIRING.name, sessionRepo.getSessionById(firing.sessionId)?.sessionState)
        assertEquals(1, shadowAlarmManager().scheduledAlarms.size)
        assertNull(shadowOf(shadowAlarmManager().scheduledAlarms.single().operation).savedIntent.data)

        // Variant B: crash after OS set but while IssuedOccurrence is still PREPARED + PENDING
        val alarmB = insertNormalAlarm(id = 4012L, generation = 2, revision = 1, restoreEpoch = 7L)
        armLegacyNormal(alarmB, baseWallMs + 86_400_000L)
        val firingB = admitFiringSession(alarmB)
        val tokenB = UUID.randomUUID().toString()
        val piB = scheduler.createTokenizedPendingIntent(alarmB.id, snoozeAt, "fire-win-a-b", tokenB, 7L, alarmB.generation)
        (context.getSystemService(Context.ALARM_SERVICE) as AlarmManager).setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, snoozeAt, piB)
        db.openHelper.writableDatabase.execSQL(
            """
            INSERT INTO issued_occurrences (
                issueToken, alarmId, scheduledAt, fireId, generationId, status, activatedAt,
                outcome, createdAt, updatedAt, baseTriggerTime, alarmGeneration,
                authorityInstanceToken, restoreEpoch, scheduleRevision, definitionRevision
            ) VALUES (?, ?, ?, ?, 1, 'PREPARED', NULL, 'PENDING', ?, ?, ?, ?, ?, 7, ?, 0)
            """.trimIndent(),
            arrayOf<Any>(
                tokenB, alarmB.id, snoozeAt, "fire-win-a-b", baseWallMs, baseWallMs,
                firingB.canonicalBaseTriggerMs, alarmB.generation, firingB.admissionKey, firingB.revision.toLong()
            )
        )
        durableDao.insertValidatedIntent(
            DurableOperationIntent(
                operationToken = tokenB,
                alarmId = alarmB.id,
                operationEpoch = baseWallMs + 5_000L,
                incarnationId = firingB.sessionId,
                operationKind = "SNOOZE",
                expectedOwnerToken = firingB.admissionKey,
                expectedScheduleRevision = firingB.revision.toLong(),
                expectedRestoreEpoch = 7L,
                phase = DurableOperationIntent.PHASE_PENDING,
                intentRevision = 1L,
                originalFireId = firingB.fireId,
                originalScheduledAt = firingB.canonicalBaseTriggerMs,
                candidateSnoozeAt = snoozeAt
            )
        )
        val sweepB = scheduler.recoverCanonicalSnoozeWitnesses(activeAuthority, alarmIdFilter = alarmB.id)
            as CanonicalSnoozeRecoverySweepOutcome.Completed
        assertEquals(1, sweepB.cleanedCount)
        assertNull(scheduler.lookupTokenizedPendingIntentForCancel(alarmB.id, tokenB))
        assertEquals(IssuedOccurrence.STATUS_REVOKED, issuedDao.getOccurrence(tokenB)?.status)
        assertEquals(DurableOperationIntent.PHASE_ABORTED, durableDao.getIntentByToken(tokenB)?.phase)
    }

    @Test
    fun C1_02_r02FiringIssuedPendingCleanedWithoutSnoozed() = runBlocking {
        val alarm = insertNormalAlarm(id = 402L, generation = 3, revision = 1, restoreEpoch = 7L)
        armLegacyNormal(alarm, baseWallMs + 86_400_000L)
        val firing = admitFiringSession(alarm)
        val snoozeAt = baseWallMs + 600_000L
        val tokenR02 = armSnoozeOnly(alarm, firing, snoozeAt)

        // R02: OS set succeeded (ISSUED), DurableOperationIntent still PENDING, Session still FIRING
        assertNotNull(scheduler.lookupTokenizedPendingIntentForCancel(alarm.id, tokenR02))
        assertEquals(2, shadowAlarmManager().scheduledAlarms.size)
        assertEquals(
            CanonicalSnoozeRecoveryClass.R02_FIRING_ISSUED_PENDING,
            scheduler.classifyCanonicalSnoozeWitness(activeAuthority, tokenR02)
        )

        val sweep = scheduler.recoverCanonicalSnoozeWitnesses(activeAuthority)
        assertTrue(sweep is CanonicalSnoozeRecoverySweepOutcome.Completed)
        val completed = sweep as CanonicalSnoozeRecoverySweepOutcome.Completed
        assertEquals(1, completed.cleanedCount)
        assertEquals(CanonicalSnoozeRecoveryClass.R02_FIRING_ISSUED_PENDING, completed.items.single().classification)
        assertEquals(CanonicalSnoozeRecoveryAction.COMPENSATED_AND_REVOKED, completed.items.single().action)

        assertNull(scheduler.lookupTokenizedPendingIntentForCancel(alarm.id, tokenR02))
        assertEquals(IssuedOccurrence.STATUS_REVOKED, issuedDao.getOccurrence(tokenR02)?.status)
        assertEquals(DurableOperationIntent.PHASE_ABORTED, durableDao.getIntentByToken(tokenR02)?.phase)
        val sessionAfter = sessionRepo.getSessionById(firing.sessionId)!!
        assertEquals(AlarmSessionState.FIRING.name, sessionAfter.sessionState)
        assertEquals(1, sessionRepo.getActiveSessionsForAlarm(alarm.id).size)
        assertEquals(1, shadowAlarmManager().scheduledAlarms.size)
        assertNull(shadowOf(shadowAlarmManager().scheduledAlarms.single().operation).savedIntent.data)
    }

    @Test
    fun C1_03_r03ValidSnoozedIssuedCompletedRetained() = runBlocking {
        val alarm = insertNormalAlarm(id = 403L, generation = 2, revision = 1, restoreEpoch = 7L)
        val firing = admitFiringSession(alarm)
        val snoozeAt = baseWallMs + 600_000L
        val tokenS = armSnoozeOnly(alarm, firing, snoozeAt)
        val snoozed = commitSnoozeSession(firing, snoozeAt, tokenS)

        assertEquals(AlarmSessionState.SNOOZED.name, snoozed.sessionState)
        assertEquals(
            CanonicalSnoozeRecoveryClass.R03_VALID_SNOOZED_RETAINED,
            scheduler.classifyCanonicalSnoozeWitness(activeAuthority, tokenS)
        )

        val sweep = scheduler.recoverCanonicalSnoozeWitnesses(activeAuthority)
        assertTrue(sweep is CanonicalSnoozeRecoverySweepOutcome.Completed)
        val completed = sweep as CanonicalSnoozeRecoverySweepOutcome.Completed
        assertEquals(0, completed.cleanedCount)
        assertEquals(1, completed.retainedCount)
        assertEquals(CanonicalSnoozeRecoveryAction.RETAINED_VALID_SNOOZE, completed.items.single().action)
        assertNotNull(scheduler.lookupTokenizedPendingIntentForCancel(alarm.id, tokenS))
        assertEquals(1, shadowAlarmManager().scheduledAlarms.size)
        assertEquals(IssuedOccurrence.STATUS_ISSUED, issuedDao.getOccurrence(tokenS)?.status)
        assertEquals(DurableOperationIntent.PHASE_COMPLETED, durableDao.getIntentByToken(tokenS)?.phase)
        assertEquals(AlarmSessionState.SNOOZED.name, sessionRepo.getSessionById(snoozed.sessionId)?.sessionState)
    }

    @Test
    fun C1_04_r04TerminalSessionLingeringTokenCleaned() = runBlocking {
        val alarm = insertNormalAlarm(id = 404L, generation = 4, revision = 1, restoreEpoch = 7L)
        armLegacyNormal(alarm, baseWallMs + 86_400_000L)
        val firing = admitFiringSession(alarm)
        val snoozeAt = baseWallMs + 600_000L
        val tokenLingering = armSnoozeOnly(alarm, firing, snoozeAt)
        val snoozed = commitSnoozeSession(firing, snoozeAt, tokenLingering)
        val terminal = terminateSessionViaStop(snoozed)

        assertEquals(AlarmSessionState.COMPLETED.name, terminal.sessionState)
        assertEquals(IssuedOccurrence.STATUS_ISSUED, issuedDao.getOccurrence(tokenLingering)?.status)
        assertNotNull(scheduler.lookupTokenizedPendingIntentForCancel(alarm.id, tokenLingering))
        assertEquals(
            CanonicalSnoozeRecoveryClass.R04_TERMINAL_SESSION_LINGERING_TOKEN,
            scheduler.classifyCanonicalSnoozeWitness(activeAuthority, tokenLingering)
        )

        val sweep = scheduler.recoverCanonicalSnoozeWitnesses(activeAuthority)
        assertTrue(sweep is CanonicalSnoozeRecoverySweepOutcome.Completed)
        val completed = sweep as CanonicalSnoozeRecoverySweepOutcome.Completed
        assertEquals(1, completed.cleanedCount)
        assertEquals(CanonicalSnoozeRecoveryClass.R04_TERMINAL_SESSION_LINGERING_TOKEN, completed.items.single().classification)
        assertEquals(CanonicalSnoozeRecoveryAction.COMPENSATED_AND_REVOKED, completed.items.single().action)
        assertNull(scheduler.lookupTokenizedPendingIntentForCancel(alarm.id, tokenLingering))
        assertEquals(IssuedOccurrence.STATUS_REVOKED, issuedDao.getOccurrence(tokenLingering)?.status)
        assertEquals(DurableOperationIntent.PHASE_COMPLETED, durableDao.getIntentByToken(tokenLingering)?.phase)
        assertEquals(1, shadowAlarmManager().scheduledAlarms.size)
        assertNull(shadowOf(shadowAlarmManager().scheduledAlarms.single().operation).savedIntent.data)

        // Also verify COMPLETED / SUPERSEDED (P5-B1) and COMPLETED / ABSOLUTE_TIMEOUT (P5-B2)
        val alarmSup = insertNormalAlarm(id = 4042L, generation = 4, revision = 1, restoreEpoch = 7L)
        val fSup = admitFiringSession(alarmSup)
        val tSup = armSnoozeOnly(alarmSup, fSup, snoozeAt)
        val sSup = commitSnoozeSession(fSup, snoozeAt, tSup)
        val resSup = activeBridge.onSupersede(
            BridgeTerminalRequest(
                sessionId = sSup.sessionId,
                expectedVersion = sSup.sessionVersion,
                expectedState = sSup.sessionState,
                expectedAdmissionKey = sSup.admissionKey,
                expectedGeneration = sSup.generation,
                expectedRevision = sSup.revision,
                nowWallClockMs = baseWallMs + 15_000L,
                elapsedRealtimeMs = baseElapsedMs + 15_000L,
                bootCount = baseBootCount
            )
        )
        assertEquals(
            "SUPERSEDED",
            ((resSup as SessionBridgeOutcome.CanonicalResult).outcome as SessionTransitionOutcome.Success).session.terminalReason
        )
        val alarmTimeout = insertNormalAlarm(id = 4043L, generation = 4, revision = 1, restoreEpoch = 7L)
        val fTo = admitFiringSession(alarmTimeout)
        val tTo = armSnoozeOnly(alarmTimeout, fTo, snoozeAt)
        val sTo = commitSnoozeSession(fTo, snoozeAt, tTo)
        val resTo = activeBridge.onSupersede(
            BridgeTerminalRequest(
                sessionId = sTo.sessionId,
                expectedVersion = sTo.sessionVersion,
                expectedState = sTo.sessionState,
                expectedAdmissionKey = sTo.admissionKey,
                expectedGeneration = sTo.generation,
                expectedRevision = sTo.revision,
                nowWallClockMs = baseWallMs + 6L * 3600L * 1000L,
                elapsedRealtimeMs = baseElapsedMs + 6L * 3600L * 1000L,
                bootCount = baseBootCount
            )
        )
        assertEquals(
            "ABSOLUTE_TIMEOUT",
            ((resTo as SessionBridgeOutcome.CanonicalResult).outcome as SessionTransitionOutcome.Success).session.terminalReason
        )
        val sweep2 = scheduler.recoverCanonicalSnoozeWitnesses(activeAuthority) as CanonicalSnoozeRecoverySweepOutcome.Completed
        assertEquals(2, sweep2.cleanedCount)
        assertNull(scheduler.lookupTokenizedPendingIntentForCancel(alarmSup.id, tSup))
        assertNull(scheduler.lookupTokenizedPendingIntentForCancel(alarmTimeout.id, tTo))
        assertEquals(IssuedOccurrence.STATUS_REVOKED, issuedDao.getOccurrence(tSup)?.status)
        assertEquals(IssuedOccurrence.STATUS_REVOKED, issuedDao.getOccurrence(tTo)?.status)
    }

    @Test
    fun C1_05_r05AlreadyCleanedUpIsIdempotentNoOp() = runBlocking {
        val alarm = insertNormalAlarm(id = 405L, generation = 1, revision = 1, restoreEpoch = 7L)
        val firing = admitFiringSession(alarm)
        val snoozeAt = baseWallMs + 600_000L
        val tokenClean = armSnoozeOnly(alarm, firing, snoozeAt)
        val snoozed = commitSnoozeSession(firing, snoozeAt, tokenClean)
        terminateSessionViaStop(snoozed)
        scheduler.cancelCanonicalSnoozeTokenized(
            bridgeAuthority = activeAuthority,
            alarmId = alarm.id,
            snoozeIssueToken = tokenClean,
            expectedAlarmGeneration = alarm.generation,
            expectedSessionRevision = snoozed.revision,
            expectedScheduledAt = snoozeAt
        )
        val occBefore = issuedDao.getOccurrence(tokenClean)!!
        val intentBefore = durableDao.getIntentByToken(tokenClean)!!
        assertEquals(IssuedOccurrence.STATUS_REVOKED, occBefore.status)

        val mockAm = mockk<AlarmManager>(relaxed = true)
        every { mockAm.canScheduleExactAlarms() } returns true
        scheduler.testAlarmManager = mockAm

        assertEquals(
            CanonicalSnoozeRecoveryClass.R05_ALREADY_CLEANED_UP,
            scheduler.classifyCanonicalSnoozeWitness(activeAuthority, tokenClean)
        )
        val sweep = scheduler.recoverCanonicalSnoozeWitnesses(activeAuthority)
        assertTrue(sweep is CanonicalSnoozeRecoverySweepOutcome.Completed)
        val completed = sweep as CanonicalSnoozeRecoverySweepOutcome.Completed
        assertEquals(0, completed.cleanedCount)
        assertEquals(1, completed.alreadyCleanCount)
        assertEquals(CanonicalSnoozeRecoveryAction.NO_OP_ALREADY_CLEAN, completed.items.single().action)
        io.mockk.verify(exactly = 0) { mockAm.cancel(any<android.app.PendingIntent>()) }
        assertEquals(occBefore, issuedDao.getOccurrence(tokenClean))
        assertEquals(intentBefore, durableDao.getIntentByToken(tokenClean))
    }

    @Test
    fun C1_06_osCancelFailurePreservesWitnessThenRetries() = runBlocking {
        val alarm = insertNormalAlarm(id = 406L, generation = 2, revision = 1, restoreEpoch = 7L)
        armLegacyNormal(alarm, baseWallMs + 86_400_000L)
        val firing = admitFiringSession(alarm)
        val snoozeAt = baseWallMs + 600_000L
        val tokenS = armSnoozeOnly(alarm, firing, snoozeAt)
        val snoozed = commitSnoozeSession(firing, snoozeAt, tokenS)
        terminateSessionViaStop(snoozed)

        val firstSweep = scheduler.recoverCanonicalSnoozeWitnesses(
            bridgeAuthority = activeAuthority,
            testOsCancelException = { RuntimeException("IPC_CANCEL_FAILURE") }
        )
        assertTrue(firstSweep is CanonicalSnoozeRecoverySweepOutcome.Completed)
        val firstCompleted = firstSweep as CanonicalSnoozeRecoverySweepOutcome.Completed
        assertEquals(0, firstCompleted.cleanedCount)
        assertEquals(1, firstCompleted.partialFailureCount)
        assertEquals(CanonicalSnoozeRecoveryAction.OS_CANCEL_UNCERTAIN_PRESERVED, firstCompleted.items.single().action)
        assertEquals(IssuedOccurrence.STATUS_ISSUED, issuedDao.getOccurrence(tokenS)?.status)
        assertNotNull(scheduler.lookupTokenizedPendingIntentForCancel(alarm.id, tokenS))

        // Retry once OS IPC recovers
        val retrySweep = scheduler.recoverCanonicalSnoozeWitnesses(activeAuthority)
        assertTrue(retrySweep is CanonicalSnoozeRecoverySweepOutcome.Completed)
        val retryCompleted = retrySweep as CanonicalSnoozeRecoverySweepOutcome.Completed
        assertEquals(1, retryCompleted.cleanedCount)
        assertEquals(0, retryCompleted.partialFailureCount)
        assertEquals(IssuedOccurrence.STATUS_REVOKED, issuedDao.getOccurrence(tokenS)?.status)
        assertNull(scheduler.lookupTokenizedPendingIntentForCancel(alarm.id, tokenS))
        assertEquals(1, shadowAlarmManager().scheduledAlarms.size)
        assertNull(shadowOf(shadowAlarmManager().scheduledAlarms.single().operation).savedIntent.data)
    }

    @Test
    fun C1_07_dbRevokeFailureNoFalseSuccessThenRetries() = runBlocking {
        val alarm = insertNormalAlarm(id = 407L, generation = 2, revision = 1, restoreEpoch = 7L)
        armLegacyNormal(alarm, baseWallMs + 86_400_000L)
        val firing = admitFiringSession(alarm)
        val snoozeAt = baseWallMs + 600_000L
        val tokenS = armSnoozeOnly(alarm, firing, snoozeAt)

        // R02 state: OS cancel succeeds, DB revoke throws -> must NOT return COMPENSATED_AND_REVOKED
        val firstSweep = scheduler.recoverCanonicalSnoozeWitnesses(
            bridgeAuthority = activeAuthority,
            testDbRevokeException = { IllegalStateException("SIMULATED_ROOM_WRITE_FAILURE") }
        )
        assertTrue(firstSweep is CanonicalSnoozeRecoverySweepOutcome.Completed)
        val firstCompleted = firstSweep as CanonicalSnoozeRecoverySweepOutcome.Completed
        assertEquals(0, firstCompleted.cleanedCount)
        assertEquals(1, firstCompleted.partialFailureCount)
        assertEquals(CanonicalSnoozeRecoveryAction.DB_REVOKE_FAILED_PRESERVED, firstCompleted.items.single().action)
        assertEquals(IssuedOccurrence.STATUS_ISSUED, issuedDao.getOccurrence(tokenS)?.status)
        assertEquals(DurableOperationIntent.PHASE_PENDING, durableDao.getIntentByToken(tokenS)?.phase)
        assertNull(scheduler.lookupTokenizedPendingIntentForCancel(alarm.id, tokenS))

        // Retry after Room recovers -> completes DB revoke cleanly even though OS PI is already absent
        val retrySweep = scheduler.recoverCanonicalSnoozeWitnesses(activeAuthority)
        assertTrue(retrySweep is CanonicalSnoozeRecoverySweepOutcome.Completed)
        val retryCompleted = retrySweep as CanonicalSnoozeRecoverySweepOutcome.Completed
        assertEquals(1, retryCompleted.cleanedCount)
        assertEquals(0, retryCompleted.partialFailureCount)
        assertEquals(IssuedOccurrence.STATUS_REVOKED, issuedDao.getOccurrence(tokenS)?.status)
        assertEquals(DurableOperationIntent.PHASE_ABORTED, durableDao.getIntentByToken(tokenS)?.phase)
        assertEquals(1, shadowAlarmManager().scheduledAlarms.size)
    }

    @Test
    fun C1_08_mixedSweepRunTwiceIsIdempotent() = runBlocking {
        // R01 on alarm 4081
        val a1 = insertNormalAlarm(id = 4081L, generation = 1, revision = 1)
        val f1 = admitFiringSession(a1)
        val tR01 = UUID.randomUUID().toString()
        runCatching {
            scheduler.scheduleCanonicalSnoozeTokenized(
                bridgeAuthority = activeAuthority,
                request = CanonicalSnoozeScheduleRequest(
                    sessionId = f1.sessionId,
                    sessionAdmissionKey = f1.admissionKey,
                    alarmId = a1.id,
                    snoozeAtMillis = baseWallMs + 600_000L,
                    snoozeIssueToken = tR01,
                    originalFireId = f1.fireId,
                    originalScheduledAt = f1.canonicalBaseTriggerMs,
                    expectedAlarmGeneration = a1.generation,
                    expectedSessionRevision = f1.revision,
                    nowMs = baseWallMs + 5_000L
                ),
                onPreOsRegistrationBarrier = { throw IllegalStateException("WINDOW_A") }
            )
        }

        // R02 on alarm 4082
        val a2 = insertNormalAlarm(id = 4082L, generation = 1, revision = 1)
        val f2 = admitFiringSession(a2)
        val tR02 = armSnoozeOnly(a2, f2, baseWallMs + 600_000L)

        // R03 on alarm 4083
        val a3 = insertNormalAlarm(id = 4083L, generation = 1, revision = 1)
        val f3 = admitFiringSession(a3)
        val tR03 = armSnoozeOnly(a3, f3, baseWallMs + 700_000L)
        commitSnoozeSession(f3, baseWallMs + 700_000L, tR03)

        // R04 on alarm 4084
        val a4 = insertNormalAlarm(id = 4084L, generation = 1, revision = 1)
        val f4 = admitFiringSession(a4)
        val s4At = baseWallMs + 800_000L
        val tR04 = armSnoozeOnly(a4, f4, s4At)
        val s4 = commitSnoozeSession(f4, s4At, tR04)
        terminateSessionViaStop(s4)

        // R05 on alarm 4085
        val a5 = insertNormalAlarm(id = 4085L, generation = 1, revision = 1)
        val f5 = admitFiringSession(a5)
        val s5At = baseWallMs + 900_000L
        val tR05 = armSnoozeOnly(a5, f5, s5At)
        val s5 = commitSnoozeSession(f5, s5At, tR05)
        terminateSessionViaStop(s5)
        scheduler.cancelCanonicalSnoozeTokenized(activeAuthority, a5.id, tR05, a5.generation, s5.revision, s5At)

        val sweep1 = scheduler.recoverCanonicalSnoozeWitnesses(activeAuthority) as CanonicalSnoozeRecoverySweepOutcome.Completed
        assertEquals(3, sweep1.cleanedCount)
        assertEquals(1, sweep1.retainedCount)
        assertEquals(1, sweep1.alreadyCleanCount)
        assertEquals(0, sweep1.rejectedOrCorruptCount)
        assertEquals(IssuedOccurrence.STATUS_REVOKED, issuedDao.getOccurrence(tR02)?.status)

        val sweep2 = scheduler.recoverCanonicalSnoozeWitnesses(activeAuthority) as CanonicalSnoozeRecoverySweepOutcome.Completed
        assertEquals(0, sweep2.cleanedCount)
        assertEquals(1, sweep2.retainedCount)
        assertEquals(4, sweep2.alreadyCleanCount)
        assertEquals(0, sweep2.rejectedOrCorruptCount)
        assertNotNull(scheduler.lookupTokenizedPendingIntentForCancel(a3.id, tR03))
    }

    @Test
    fun C1_09_r06CorruptOrMissingProvenanceFailsClosed() = runBlocking {
        val alarm = insertNormalAlarm(id = 409L, generation = 2, revision = 1, restoreEpoch = 7L)
        val firing = admitFiringSession(alarm)
        val snoozeAt = baseWallMs + 600_000L

        // 1. Missing authority provenance (both occ.authorityInstanceToken and intent.expectedOwnerToken null)
        val tokenMissingAuth = UUID.randomUUID().toString()
        armSnoozeOnly(alarm, firing, snoozeAt, tokenMissingAuth)
        val s1 = commitSnoozeSession(firing, snoozeAt, tokenMissingAuth)
        terminateSessionViaStop(s1)
        db.openHelper.writableDatabase.execSQL(
            "UPDATE issued_occurrences SET authorityInstanceToken = NULL WHERE issueToken = ?",
            arrayOf(tokenMissingAuth)
        )
        db.openHelper.writableDatabase.execSQL(
            "UPDATE durable_operation_intent SET expectedOwnerToken = NULL WHERE operationToken = ?",
            arrayOf(tokenMissingAuth)
        )

        // 2. Missing DurableOperationIntent (orphaned active occurrence) on alarm 4092
        val alarm2 = insertNormalAlarm(id = 4092L, generation = 2, revision = 1, restoreEpoch = 7L)
        val firing2 = admitFiringSession(alarm2)
        val tokenMissingIntent = UUID.randomUUID().toString()
        scheduler.createTokenizedPendingIntent(alarm2.id, snoozeAt, "fire-orphan", tokenMissingIntent, 7L, 2)
        db.openHelper.writableDatabase.execSQL(
            """
            INSERT INTO issued_occurrences (
                issueToken, alarmId, scheduledAt, fireId, generationId, status, activatedAt,
                outcome, createdAt, updatedAt, baseTriggerTime, alarmGeneration,
                authorityInstanceToken, restoreEpoch, scheduleRevision, definitionRevision
            ) VALUES (?, ?, ?, ?, 1, 'ISSUED', NULL, 'PENDING', ?, ?, ?, 2, ?, 7, 1, 0)
            """.trimIndent(),
            arrayOf<Any>(
                tokenMissingIntent, alarm2.id, snoozeAt, "fire-orphan",
                baseWallMs, baseWallMs, firing2.canonicalBaseTriggerMs, firing2.admissionKey
            )
        )

        // 3. Mismatched authority provenance between occ and intent on alarm 4093
        val alarm3 = insertNormalAlarm(id = 4093L, generation = 2, revision = 1, restoreEpoch = 7L)
        val firing3 = admitFiringSession(alarm3)
        val tokenMismatchAuth = armSnoozeOnly(alarm3, firing3, snoozeAt)
        val s3 = commitSnoozeSession(firing3, snoozeAt, tokenMismatchAuth)
        terminateSessionViaStop(s3)
        db.openHelper.writableDatabase.execSQL(
            "UPDATE issued_occurrences SET authorityInstanceToken = 'forged-owner' WHERE issueToken = ?",
            arrayOf(tokenMismatchAuth)
        )

        // 4. Token conflated with session.admissionKey on alarm 4094
        val alarm4 = insertNormalAlarm(id = 4094L, generation = 2, revision = 1, restoreEpoch = 7L)
        val firing4 = admitFiringSession(alarm4)
        val tokenConflated = firing4.admissionKey
        scheduler.createTokenizedPendingIntent(alarm4.id, snoozeAt, "fire-conflated", tokenConflated, 7L, 2)
        db.openHelper.writableDatabase.execSQL(
            """
            INSERT INTO issued_occurrences (
                issueToken, alarmId, scheduledAt, fireId, generationId, status, activatedAt,
                outcome, createdAt, updatedAt, baseTriggerTime, alarmGeneration,
                authorityInstanceToken, restoreEpoch, scheduleRevision, definitionRevision
            ) VALUES (?, ?, ?, ?, 1, 'ISSUED', NULL, 'PENDING', ?, ?, ?, 2, ?, 7, 1, 0)
            """.trimIndent(),
            arrayOf<Any>(
                tokenConflated, alarm4.id, snoozeAt, "fire-conflated",
                baseWallMs, baseWallMs, firing4.canonicalBaseTriggerMs, firing4.admissionKey
            )
        )
        durableDao.insertValidatedIntent(
            DurableOperationIntent(
                operationToken = tokenConflated,
                alarmId = alarm4.id,
                operationEpoch = baseWallMs + 5_000L,
                incarnationId = firing4.sessionId,
                operationKind = "SNOOZE",
                expectedOwnerToken = firing4.admissionKey,
                expectedScheduleRevision = firing4.revision.toLong(),
                expectedRestoreEpoch = 7L,
                phase = DurableOperationIntent.PHASE_PENDING,
                intentRevision = 1L,
                originalFireId = firing4.fireId,
                originalScheduledAt = firing4.canonicalBaseTriggerMs,
                candidateSnoozeAt = snoozeAt
            )
        )

        val sweep = scheduler.recoverCanonicalSnoozeWitnesses(activeAuthority) as CanonicalSnoozeRecoverySweepOutcome.Completed
        assertEquals(0, sweep.cleanedCount)
        assertEquals(4, sweep.rejectedOrCorruptCount)
        assertTrue(sweep.items.all { it.classification == CanonicalSnoozeRecoveryClass.R06_CORRUPT_OR_MISMATCHED_WITNESS })
        assertTrue(sweep.items.all { it.action == CanonicalSnoozeRecoveryAction.FAILED_CLOSED_WITNESS_CORRUPT })

        // ZERO OS cancellations & ZERO DB revocations on R06
        assertNotNull(scheduler.lookupTokenizedPendingIntentForCancel(alarm.id, tokenMissingAuth))
        assertNotNull(scheduler.lookupTokenizedPendingIntentForCancel(alarm2.id, tokenMissingIntent))
        assertNotNull(scheduler.lookupTokenizedPendingIntentForCancel(alarm3.id, tokenMismatchAuth))
        assertNotNull(scheduler.lookupTokenizedPendingIntentForCancel(alarm4.id, tokenConflated))
        assertEquals(IssuedOccurrence.STATUS_ISSUED, issuedDao.getOccurrence(tokenMissingAuth)?.status)
        assertEquals(IssuedOccurrence.STATUS_ISSUED, issuedDao.getOccurrence(tokenMissingIntent)?.status)
        assertEquals(IssuedOccurrence.STATUS_ISSUED, issuedDao.getOccurrence(tokenMismatchAuth)?.status)
        assertEquals(IssuedOccurrence.STATUS_ISSUED, issuedDao.getOccurrence(tokenConflated)?.status)
    }

    @Test
    fun C1_10_r06GenerationOrRevisionMismatchFailsClosed() = runBlocking {
        // Generation mismatch: alarm bumped generation 2 -> 3
        val alarmGen = insertNormalAlarm(id = 4101L, generation = 2, revision = 1, restoreEpoch = 7L)
        val firingGen = admitFiringSession(alarmGen)
        val snoozeAt = baseWallMs + 600_000L
        val tokenGenMismatch = armSnoozeOnly(alarmGen, firingGen, snoozeAt)
        val sGen = commitSnoozeSession(firingGen, snoozeAt, tokenGenMismatch)
        terminateSessionViaStop(sGen)
        db.openHelper.writableDatabase.execSQL("UPDATE alarms SET generation = 3 WHERE id = ?", arrayOf(alarmGen.id))

        // Revision mismatch: intent.expectedScheduleRevision tampered
        val alarmRev = insertNormalAlarm(id = 4102L, generation = 2, revision = 1, restoreEpoch = 7L)
        val firingRev = admitFiringSession(alarmRev)
        val tokenRevMismatch = armSnoozeOnly(alarmRev, firingRev, snoozeAt)
        val sRev = commitSnoozeSession(firingRev, snoozeAt, tokenRevMismatch)
        terminateSessionViaStop(sRev)
        db.openHelper.writableDatabase.execSQL(
            "UPDATE durable_operation_intent SET expectedScheduleRevision = 99 WHERE operationToken = ?",
            arrayOf(tokenRevMismatch)
        )

        val sweep = scheduler.recoverCanonicalSnoozeWitnesses(activeAuthority) as CanonicalSnoozeRecoverySweepOutcome.Completed
        assertEquals(0, sweep.cleanedCount)
        assertEquals(2, sweep.rejectedOrCorruptCount)
        assertTrue(sweep.items.all { it.classification == CanonicalSnoozeRecoveryClass.R06_CORRUPT_OR_MISMATCHED_WITNESS })
        assertNotNull(scheduler.lookupTokenizedPendingIntentForCancel(alarmGen.id, tokenGenMismatch))
        assertNotNull(scheduler.lookupTokenizedPendingIntentForCancel(alarmRev.id, tokenRevMismatch))
        assertEquals(IssuedOccurrence.STATUS_ISSUED, issuedDao.getOccurrence(tokenGenMismatch)?.status)
        assertEquals(IssuedOccurrence.STATUS_ISSUED, issuedDao.getOccurrence(tokenRevMismatch)?.status)
    }

    @Test
    fun C1_11_r06RestoreEpochMismatchFailsClosed() = runBlocking {
        val alarm = insertNormalAlarm(id = 411L, generation = 2, revision = 1, restoreEpoch = 7L)
        val firing = admitFiringSession(alarm)
        val snoozeAt = baseWallMs + 600_000L
        val tokenS = armSnoozeOnly(alarm, firing, snoozeAt)
        val snoozed = commitSnoozeSession(firing, snoozeAt, tokenS)
        terminateSessionViaStop(snoozed)

        // Advance ScheduleAuthorityMeta.restoreEpoch from 7 -> 8 (stale pre-restore witness)
        ensureMeta(restoreEpoch = 8L)

        assertEquals(
            CanonicalSnoozeRecoveryClass.R06_CORRUPT_OR_MISMATCHED_WITNESS,
            scheduler.classifyCanonicalSnoozeWitness(activeAuthority, tokenS)
        )
        val sweep = scheduler.recoverCanonicalSnoozeWitnesses(activeAuthority) as CanonicalSnoozeRecoverySweepOutcome.Completed
        assertEquals(0, sweep.cleanedCount)
        assertEquals(1, sweep.rejectedOrCorruptCount)
        assertEquals(CanonicalSnoozeRecoveryAction.FAILED_CLOSED_WITNESS_CORRUPT, sweep.items.single().action)
        assertNotNull(scheduler.lookupTokenizedPendingIntentForCancel(alarm.id, tokenS))
        assertEquals(IssuedOccurrence.STATUS_ISSUED, issuedDao.getOccurrence(tokenS)?.status)
    }

    @Test
    fun C1_12_coexistencePreservesLegacyRAndSiblingTokens() = runBlocking {
        // Alarm 4121: Legacy R + terminal lingering token S1_lingering + new valid session/snooze on alarm 4122
        val alarm1 = insertNormalAlarm(id = 4121L, generation = 2, revision = 1, nextTriggerTime = baseWallMs + 86_400_000L)
        armLegacyNormal(alarm1, baseWallMs + 86_400_000L)
        val f1 = admitFiringSession(alarm1, scheduledAt = baseWallMs)
        val s1At = baseWallMs + 600_000L
        val tokenS1Lingering = armSnoozeOnly(alarm1, f1, s1At)
        val s1Snoozed = commitSnoozeSession(f1, s1At, tokenS1Lingering)
        terminateSessionViaStop(s1Snoozed)

        // Alarm 4122: Legacy R2 + active valid snooze S2_valid (R03)
        val alarm2 = insertNormalAlarm(id = 4122L, generation = 3, revision = 1, nextTriggerTime = baseWallMs + 90_000_000L)
        armLegacyNormal(alarm2, baseWallMs + 90_000_000L)
        val f2 = admitFiringSession(alarm2, scheduledAt = baseWallMs)
        val s2At = baseWallMs + 700_000L
        val tokenS2Valid = armSnoozeOnly(alarm2, f2, s2At)
        commitSnoozeSession(f2, s2At, tokenS2Valid)

        assertEquals(4, shadowAlarmManager().scheduledAlarms.size)

        val sweep = scheduler.recoverCanonicalSnoozeWitnesses(activeAuthority) as CanonicalSnoozeRecoverySweepOutcome.Completed
        assertEquals(1, sweep.cleanedCount)
        assertEquals(1, sweep.retainedCount)

        // Only S1_lingering was cancelled & revoked; R1, R2, and S2_valid remain armed!
        assertNull(scheduler.lookupTokenizedPendingIntentForCancel(alarm1.id, tokenS1Lingering))
        assertEquals(IssuedOccurrence.STATUS_REVOKED, issuedDao.getOccurrence(tokenS1Lingering)?.status)

        assertNotNull(scheduler.lookupTokenizedPendingIntentForCancel(alarm2.id, tokenS2Valid))
        assertEquals(IssuedOccurrence.STATUS_ISSUED, issuedDao.getOccurrence(tokenS2Valid)?.status)

        val remainingAlarms = shadowAlarmManager().scheduledAlarms
        assertEquals(3, remainingAlarms.size)
        val legacyScheduled = remainingAlarms.filter { shadowOf(it.operation).savedIntent.data == null }
        assertEquals(2, legacyScheduled.size)
    }

    @Test
    fun C1_13_restorePreparedFenceBlocksRecoverySafely() = runBlocking {
        val alarm = insertNormalAlarm(id = 413L, generation = 2, revision = 1, restoreEpoch = 7L)
        val firing = admitFiringSession(alarm)
        val snoozeAt = baseWallMs + 600_000L
        val tokenS = armSnoozeOnly(alarm, firing, snoozeAt)
        val snoozed = commitSnoozeSession(firing, snoozeAt, tokenS)
        terminateSessionViaStop(snoozed)

        writeRawPreparedJournal()

        val blocked = scheduler.recoverCanonicalSnoozeWitnesses(activeAuthority)
        assertTrue("Expected BlockedByRestoreFence, got $blocked", blocked is CanonicalSnoozeRecoverySweepOutcome.BlockedByRestoreFence)
        assertNotNull(scheduler.lookupTokenizedPendingIntentForCancel(alarm.id, tokenS))
        assertEquals(IssuedOccurrence.STATUS_ISSUED, issuedDao.getOccurrence(tokenS)?.status)

        clearJournalFiles()
        val unblocked = scheduler.recoverCanonicalSnoozeWitnesses(activeAuthority) as CanonicalSnoozeRecoverySweepOutcome.Completed
        assertEquals(1, unblocked.cleanedCount)
        assertNull(scheduler.lookupTokenizedPendingIntentForCancel(alarm.id, tokenS))
        assertEquals(IssuedOccurrence.STATUS_REVOKED, issuedDao.getOccurrence(tokenS)?.status)
    }

    @Test
    fun C1_14_cancellationExceptionPropagatesNeverSwallowed() = runBlocking {
        val alarm = insertNormalAlarm(id = 414L, generation = 2, revision = 1, restoreEpoch = 7L)
        val firing = admitFiringSession(alarm)
        val snoozeAt = baseWallMs + 600_000L
        val tokenS = armSnoozeOnly(alarm, firing, snoozeAt)

        var osCancelCePropagated = false
        try {
            scheduler.recoverCanonicalSnoozeWitnesses(
                bridgeAuthority = activeAuthority,
                testOsCancelException = { CancellationException("SIMULATED_COROUTINE_CANCEL_OS") }
            )
        } catch (_: CancellationException) {
            osCancelCePropagated = true
        }
        assertTrue("CancellationException during OS cancel MUST propagate", osCancelCePropagated)
        assertEquals(IssuedOccurrence.STATUS_ISSUED, issuedDao.getOccurrence(tokenS)?.status)
        assertNotNull(scheduler.lookupTokenizedPendingIntentForCancel(alarm.id, tokenS))

        var dbRevokeCePropagated = false
        try {
            scheduler.recoverCanonicalSnoozeWitnesses(
                bridgeAuthority = activeAuthority,
                testDbRevokeException = { CancellationException("SIMULATED_COROUTINE_CANCEL_DB") }
            )
        } catch (_: CancellationException) {
            dbRevokeCePropagated = true
        }
        assertTrue("CancellationException during DB revoke MUST propagate", dbRevokeCePropagated)
        assertEquals(IssuedOccurrence.STATUS_ISSUED, issuedDao.getOccurrence(tokenS)?.status)
    }

    @Test
    fun C1_15_productionOffReturnsBridgeInactiveZeroIo() = runBlocking {
        val alarm = insertNormalAlarm(id = 415L, generation = 2, revision = 1, restoreEpoch = 7L)
        val firing = admitFiringSession(alarm)
        val snoozeAt = baseWallMs + 600_000L
        val tokenS = armSnoozeOnly(alarm, firing, snoozeAt)

        assertFalse(inactiveAuthority.isBridgeActive())
        assertEquals(ProductionSchedulingRoute.LEGACY_ONLY, ProductionSchedulingRouteAuthority().currentRoute)
        assertFalse(SharedOutputAuthorityGate.getInstance(context).isEnabled)
        assertFalse(scheduler.v2RegistrationCapableProvider())

        assertNull(scheduler.classifyCanonicalSnoozeWitness(inactiveAuthority, tokenS))
        val sweep = scheduler.recoverCanonicalSnoozeWitnesses(inactiveAuthority)
        assertTrue(sweep is CanonicalSnoozeRecoverySweepOutcome.BridgeInactive)
        assertNotNull(scheduler.lookupTokenizedPendingIntentForCancel(alarm.id, tokenS))
        assertEquals(IssuedOccurrence.STATUS_ISSUED, issuedDao.getOccurrence(tokenS)?.status)
        assertEquals(DurableOperationIntent.PHASE_PENDING, durableDao.getIntentByToken(tokenS)?.phase)
    }

    @Test
    fun C1_16_deletedAlarmFailClosedGuards_preservedAcrossActiveUnresolvedUnretiredEpochMismatch() = runBlocking {
        val snoozeAt = baseWallMs + 600_000L

        suspend fun setupDeletedAlarmCase(
            id: Long,
            revokeOccurrence: Boolean = true,
            completeSession: Boolean = true,
            abortOrCompleteIntent: Boolean = true,
            tamperOccGeneration: Int? = null,
            tamperIntentRevision: Long? = null,
            tamperRestoreEpoch: Long? = null
        ): String {
            val alarm = insertNormalAlarm(id = id, generation = 1, revision = 1, restoreEpoch = 7L)
            val firing = admitFiringSession(alarm)
            val token = armSnoozeOnly(alarm, firing, snoozeAt, token = "tok-del-$id-${UUID.randomUUID()}")
            val snoozed = commitSnoozeSession(firing, snoozeAt, token)
            if (completeSession) {
                terminateSessionViaStop(snoozed)
            }
            if (revokeOccurrence) {
                scheduler.cancelCanonicalSnoozeTokenized(
                    bridgeAuthority = activeAuthority,
                    alarmId = alarm.id,
                    snoozeIssueToken = token,
                    expectedAlarmGeneration = alarm.generation,
                    expectedSessionRevision = snoozed.revision,
                    expectedScheduledAt = snoozeAt
                )
            }
            if (!abortOrCompleteIntent) {
                db.openHelper.writableDatabase.execSQL(
                    "UPDATE durable_operation_intent SET phase = ? WHERE operationToken = ?",
                    arrayOf(DurableOperationIntent.PHASE_PENDING, token)
                )
            }
            if (tamperOccGeneration != null) {
                db.openHelper.writableDatabase.execSQL(
                    "UPDATE issued_occurrences SET alarmGeneration = ? WHERE issueToken = ?",
                    arrayOf(tamperOccGeneration, token)
                )
            }
            if (tamperIntentRevision != null) {
                db.openHelper.writableDatabase.execSQL(
                    "UPDATE durable_operation_intent SET expectedScheduleRevision = ? WHERE operationToken = ?",
                    arrayOf(tamperIntentRevision, token)
                )
            }
            if (tamperRestoreEpoch != null) {
                db.openHelper.writableDatabase.execSQL(
                    "UPDATE issued_occurrences SET restoreEpoch = ? WHERE issueToken = ?",
                    arrayOf(tamperRestoreEpoch, token)
                )
            }
            db.alarmDao().deleteById(alarm.id)
            return token
        }

        // 1. Deleted alarm + REVOKED occurrence + COMPLETED session + UNRESOLVED intent -> R06
        val tokUnresolvedIntent = setupDeletedAlarmCase(id = 4161L, abortOrCompleteIntent = false)
        // 2. Deleted alarm + UNRETIRED (ISSUED) occurrence + COMPLETED session -> R06 (no OS cancel)
        val tokUnretiredOcc = setupDeletedAlarmCase(id = 4162L, revokeOccurrence = false)
        // 3. Deleted alarm + REVOKED + COMPLETED + ACTIVE (SNOOZED) session -> R06
        val tokActiveSession = setupDeletedAlarmCase(id = 4163L, completeSession = false)
        // 4. Deleted alarm + REVOKED + COMPLETED + RESTORE EPOCH mismatch -> R06
        val tokEpochMismatch = setupDeletedAlarmCase(id = 4164L, tamperRestoreEpoch = 6L)
        // 5. Deleted alarm + REVOKED + COMPLETED + GENERATION mismatch -> R06
        val tokGenMismatch = setupDeletedAlarmCase(id = 4165L, tamperOccGeneration = 9)
        // 6. Deleted alarm + REVOKED + COMPLETED + REVISION mismatch -> R06
        val tokRevMismatch = setupDeletedAlarmCase(id = 4166L, tamperIntentRevision = 99L)

        val sweep = scheduler.recoverCanonicalSnoozeWitnesses(activeAuthority)
            as CanonicalSnoozeRecoverySweepOutcome.Completed
        assertEquals(0, sweep.cleanedCount)
        assertEquals(0, sweep.alreadyCleanCount)
        assertEquals(6, sweep.rejectedOrCorruptCount)
        assertTrue(sweep.items.all { it.classification == CanonicalSnoozeRecoveryClass.R06_CORRUPT_OR_MISMATCHED_WITNESS })
        assertTrue(sweep.items.all { it.action == CanonicalSnoozeRecoveryAction.FAILED_CLOSED_WITNESS_CORRUPT })
        assertNotNull(
            "Unretired ISSUED occurrence on deleted alarm MUST NOT be cancelled",
            scheduler.lookupTokenizedPendingIntentForCancel(4162L, tokUnretiredOcc)
        )
        assertEquals(IssuedOccurrence.STATUS_ISSUED, issuedDao.getOccurrence(tokUnretiredOcc)?.status)
        listOf(
            tokUnresolvedIntent,
            tokActiveSession,
            tokEpochMismatch,
            tokGenMismatch,
            tokRevMismatch
        ).forEach { tok ->
            assertEquals(
                CanonicalSnoozeRecoveryClass.R06_CORRUPT_OR_MISMATCHED_WITNESS,
                scheduler.classifyCanonicalSnoozeWitness(activeAuthority, tok)
            )
        }
    }
}
