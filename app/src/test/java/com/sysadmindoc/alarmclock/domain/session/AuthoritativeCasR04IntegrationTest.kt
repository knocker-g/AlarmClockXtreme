package com.sysadmindoc.alarmclock.domain.session

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.sysadmindoc.alarmclock.data.backup.RestoreJournalCoordinator
import com.sysadmindoc.alarmclock.data.local.AlarmDatabase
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
import com.sysadmindoc.alarmclock.domain.AlarmScheduler
import com.sysadmindoc.alarmclock.domain.CanonicalSnoozeRecoveryClass
import com.sysadmindoc.alarmclock.domain.CanonicalSnoozeRecoverySweepOutcome
import com.sysadmindoc.alarmclock.domain.NextAlarmCalculator
import com.sysadmindoc.alarmclock.domain.ProductionSchedulingRouteAuthority
import com.sysadmindoc.alarmclock.domain.ScheduleAuthorityOwner
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

@RunWith(RobolectricTestRunner::class)
class AuthoritativeCasR04IntegrationTest {

    private lateinit var context: Context
    private lateinit var db: AlarmDatabase
    private lateinit var alarmRepo: AlarmRepository
    private lateinit var repository: AlarmSessionRepository
    private lateinit var engine: AlarmSessionTransitionEngine
    private lateinit var activeAuthority: SessionRuntimeBridgeAuthority
    private lateinit var inactiveAuthority: SessionRuntimeBridgeAuthority
    private lateinit var owner: ScheduleAuthorityOwner
    private lateinit var reconciler: AuthoritativeSessionCasReconciler
    private lateinit var scheduler: AlarmScheduler

    private val calculator: NextAlarmCalculator = mockk(relaxed = true)
    private val preferencesManager: PreferencesManager = mockk(relaxed = true)
    private val holidayRepository: HolidayRepository = mockk(relaxed = true)
    private val alarmIncidentRepository: AlarmIncidentRepository = mockk(relaxed = true)
    private val weatherRepository: WeatherRepository = mockk(relaxed = true)

    private val nowMs = 1_700_000_000_000L
    private val elapsedMs = 500_000L
    private val bootCount = 10L

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AlarmDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        db.openHelper.writableDatabase
        db.clearAllTables()

        every { preferencesManager.getCachedSettings() } returns AppSettings(showAlarmClockIcon = false)
        coEvery { preferencesManager.getCurrentSettings() } returns AppSettings(showAlarmClockIcon = false)

        alarmRepo = AlarmRepository(
            dao = db.alarmDao(),
            groupDao = db.alarmGroupDao(),
            database = db
        )

        repository = AlarmSessionRepository(db.alarmSessionDao())
        engine = AlarmSessionTransitionEngine(repository)
        runBlocking {
            db.scheduleAuthorityDao().insertMeta(ScheduleAuthorityMeta(id = 1, restoreEpoch = 1L, bootstrapState = "ENFORCED"))
        }
        activeAuthority = SessionRuntimeBridgeAuthority.createTestActiveAuthority()
        inactiveAuthority = SessionRuntimeBridgeAuthority()
        owner = ScheduleAuthorityOwner(db.scheduleAuthorityDao(), { true }, { true }, context)

        reconciler = AuthoritativeSessionCasReconciler(
            context = context,
            authority = activeAuthority,
            transitionEngine = engine,
            repository = repository,
            database = db,
            scheduleAuthorityOwnerProvider = { owner }
        )

        scheduler = AlarmScheduler(
            context = context,
            repository = alarmRepo,
            calculator = calculator,
            preferencesManager = preferencesManager,
            holidayRepository = holidayRepository,
            alarmIncidentRepository = alarmIncidentRepository,
            weatherRepository = weatherRepository,
            scheduleAuthorityOwnerProvider = { owner },
            routeAuthority = ProductionSchedulingRouteAuthority()
        )
    }

    @After
    fun tearDown() {
        try {
            db.clearAllTables()
            db.close()
        } catch (_: Exception) {}
    }

    private suspend fun admitTestSession(
        alarmId: Long = 1L,
        refireEpochMs: Long = nowMs + 600_000L
    ): AlarmSessionEntity {
        val alarm = buildAlarm(id = alarmId, generation = 1)
        try { db.alarmDao().insert(alarm) } catch (_: Exception) { db.alarmDao().update(alarm) }

        val outcome = engine.admitSession(
            AlarmSessionEvent.AdmitSession(
                alarm = alarm,
                settings = AppSettings(autoSilenceMinutes = 15),
                effectiveNormalAutoSilenceMinutes = 15,
                fireId = "fire_1",
                occurrenceKey = "occ_1",
                canonicalBaseTriggerMs = nowMs - 60_000L,
                scheduledTargetEpochMs = nowMs - 60_000L,
                nowEpochMs = nowMs - 60_000L,
                elapsedRealtimeMs = elapsedMs - 60_000L,
                bootCount = bootCount
            )
        )
        val admitted = (outcome as SessionTransitionOutcome.Success).session

        val snoozeOutcome = engine.transitionSession(
            sessionId = admitted.sessionId,
            event = AlarmSessionEvent.Snooze(nowMs - 30_000L, targetRefireEpochMs = refireEpochMs),
            expectedVersion = admitted.sessionVersion,
            expectedState = admitted.sessionState,
            expectedAdmissionKey = admitted.admissionKey,
            expectedGeneration = admitted.generation,
            expectedRevision = admitted.revision,
            currentWallClockMs = nowMs - 30_000L,
            currentElapsedRealtimeMs = elapsedMs - 30_000L,
            currentBootCount = bootCount
        )
        return (snoozeOutcome as SessionTransitionOutcome.Success).session
    }

    private fun buildAlarm(id: Long = 1L, generation: Int = 1) = Alarm(
        id = id,
        scheduleKind = Alarm.SCHEDULE_KIND_REPEATING,
        kind = Alarm.KIND_NORMAL,
        snoozeDurationMinutes = 10,
        generation = generation
    )

    private fun buildOccurrence(
        session: AlarmSessionEntity,
        token: String = "token_1"
    ) = IssuedOccurrence(
        issueToken = token,
        alarmId = session.alarmId,
        scheduledAt = session.refireEpochMs,
        fireId = "fire_1",
        generationId = 2L,
        status = IssuedOccurrence.STATUS_ISSUED,
        activatedAt = null,
        outcome = IssuedOccurrence.OUTCOME_PENDING,
        createdAt = nowMs,
        updatedAt = nowMs,
        baseTriggerTime = nowMs - 60_000L,
        alarmGeneration = session.generation,
        authorityInstanceToken = session.admissionKey,
        restoreEpoch = 1L,
        scheduleRevision = session.revision.toLong(),
        definitionRevision = 0L
    )

    private fun buildIntent(
        session: AlarmSessionEntity,
        token: String = "token_1"
    ) = DurableOperationIntent(
        operationToken = token,
        alarmId = session.alarmId,
        operationEpoch = nowMs,
        incarnationId = session.sessionId,
        operationKind = "SNOOZE",
        expectedOwnerToken = session.admissionKey,
        expectedScheduleRevision = session.revision.toLong(),
        expectedRestoreEpoch = 1L,
        phase = DurableOperationIntent.PHASE_COMPLETED,
        intentRevision = 1L,
        originalFireId = "fire_1",
        originalScheduledAt = nowMs - 60_000L,
        candidateSnoozeAt = session.refireEpochMs
    )

    // I01: Terminal CAS -> R04 convergence
    @Test
    fun testI01_terminalCas_r04Convergence() = runBlocking {
        val snoozeTarget = nowMs + 600_000L
        val session = admitTestSession(refireEpochMs = snoozeTarget)
        val token = "token_i01"
        val occ = buildOccurrence(session, token)
        val intent = buildIntent(session, token)

        db.issuedOccurrenceDao().insertOccurrence(occ)
        db.durableOperationIntentDao().insertValidatedIntent(intent)

        // Step 1: Reconciler executes CAS -> COMPLETED
        val casResult = reconciler.reconcileSessionCas(
            sessionId = session.sessionId,
            nowWallClockMs = nowMs + 20_000_000L,
            nowElapsedRealtimeMs = elapsedMs + 20_000_000L,
            currentBootCount = bootCount
        )
        assertTrue(casResult is ReconcileCasResult.CasSuccess)

        // Step 2: KNO162 Recovery sweep discovers terminal session witness -> R04 cleanup
        val recoveryOutcome = scheduler.recoverCanonicalSnoozeWitnesses(
            bridgeAuthority = activeAuthority,
            alarmIdFilter = session.alarmId
        )

        assertTrue(recoveryOutcome is CanonicalSnoozeRecoverySweepOutcome.Completed)
        val itemRes = (recoveryOutcome as CanonicalSnoozeRecoverySweepOutcome.Completed).items.firstOrNull()
        assertNotNull(itemRes)
        assertEquals(CanonicalSnoozeRecoveryClass.R04_TERMINAL_SESSION_LINGERING_TOKEN, itemRes?.classification)
        assertEquals(IssuedOccurrence.STATUS_REVOKED, db.issuedOccurrenceDao().getOccurrence(token)?.status)
    }

    // I02: Crash / Interruption after CAS -> next sweep recovers
    @Test
    fun testI02_crashAfterCas_nextSweepRecovers() = runBlocking {
        val snoozeTarget = nowMs + 600_000L
        val session = admitTestSession(refireEpochMs = snoozeTarget)
        val token = "token_i02"
        val occ = buildOccurrence(session, token)
        val intent = buildIntent(session, token)

        db.issuedOccurrenceDao().insertOccurrence(occ)
        db.durableOperationIntentDao().insertValidatedIntent(intent)

        // Reconciler completes CAS transition to COMPLETED
        reconciler.reconcileSessionCas(
            sessionId = session.sessionId,
            nowWallClockMs = nowMs + 20_000_000L,
            nowElapsedRealtimeMs = elapsedMs + 20_000_000L,
            currentBootCount = bootCount
        )

        // Verify persistent DB state at crash boundary right after CAS and before cleanup
        val sessionInDb = repository.getSessionById(session.sessionId)
        assertEquals(AlarmSessionState.COMPLETED.name, sessionInDb?.sessionState)
        assertEquals(IssuedOccurrence.STATUS_ISSUED, db.issuedOccurrenceDao().getOccurrence(token)?.status)

        // Simulated interruption recovery: Next sweep recovers lingering token witness
        val sweepOutcome = scheduler.recoverCanonicalSnoozeWitnesses(
            bridgeAuthority = activeAuthority,
            alarmIdFilter = session.alarmId
        )

        assertTrue(sweepOutcome is CanonicalSnoozeRecoverySweepOutcome.Completed)
        val itemRes = (sweepOutcome as CanonicalSnoozeRecoverySweepOutcome.Completed).items.firstOrNull()
        assertEquals(CanonicalSnoozeRecoveryClass.R04_TERMINAL_SESSION_LINGERING_TOKEN, itemRes?.classification)
        assertEquals(IssuedOccurrence.STATUS_REVOKED, db.issuedOccurrenceDao().getOccurrence(token)?.status)
    }

    // I03: OS cancel failure -> preserved retry
    @Test
    fun testI03_osCancelFailure_preservedRetry() = runBlocking {
        val snoozeTarget = nowMs + 600_000L
        val session = admitTestSession(refireEpochMs = snoozeTarget)
        val token = "token_i03"
        val occ = buildOccurrence(session, token)
        val intent = buildIntent(session, token)

        db.issuedOccurrenceDao().insertOccurrence(occ)
        db.durableOperationIntentDao().insertValidatedIntent(intent)

        reconciler.reconcileSessionCas(
            sessionId = session.sessionId,
            nowWallClockMs = nowMs + 20_000_000L,
            nowElapsedRealtimeMs = elapsedMs + 20_000_000L,
            currentBootCount = bootCount
        )

        // Simulated OS cancel exception
        val sweepOutcome = scheduler.recoverCanonicalSnoozeWitnesses(
            bridgeAuthority = activeAuthority,
            alarmIdFilter = session.alarmId,
            testOsCancelException = { RuntimeException("OS cancel simulated error") }
        )

        assertTrue(sweepOutcome is CanonicalSnoozeRecoverySweepOutcome.Completed)
        val itemRes = (sweepOutcome as CanonicalSnoozeRecoverySweepOutcome.Completed).items.firstOrNull()
        assertEquals(CanonicalSnoozeRecoveryClass.R04_TERMINAL_SESSION_LINGERING_TOKEN, itemRes?.classification)

        // Witness remains retryable in DB for next sweep
        val updatedOcc = db.issuedOccurrenceDao().getOccurrence(token)
        assertNotNull(updatedOcc)
        assertEquals(IssuedOccurrence.STATUS_ISSUED, updatedOcc?.status)

        // Next sweep without exception succeeds cleanly
        val retryOutcome = scheduler.recoverCanonicalSnoozeWitnesses(
            bridgeAuthority = activeAuthority,
            alarmIdFilter = session.alarmId
        )
        assertTrue(retryOutcome is CanonicalSnoozeRecoverySweepOutcome.Completed)
        assertEquals(IssuedOccurrence.STATUS_REVOKED, db.issuedOccurrenceDao().getOccurrence(token)?.status)
    }

    // I04: DB revoke failure -> retry convergence
    @Test
    fun testI04_dbRevokeFailure_retryConvergence() = runBlocking {
        val snoozeTarget = nowMs + 600_000L
        val session = admitTestSession(refireEpochMs = snoozeTarget)
        val token = "token_i04"
        val occ = buildOccurrence(session, token)
        val intent = buildIntent(session, token)

        db.issuedOccurrenceDao().insertOccurrence(occ)
        db.durableOperationIntentDao().insertValidatedIntent(intent)

        reconciler.reconcileSessionCas(
            sessionId = session.sessionId,
            nowWallClockMs = nowMs + 20_000_000L,
            nowElapsedRealtimeMs = elapsedMs + 20_000_000L,
            currentBootCount = bootCount
        )

        // First sweep with DB revoke exception
        scheduler.recoverCanonicalSnoozeWitnesses(
            bridgeAuthority = activeAuthority,
            alarmIdFilter = session.alarmId,
            testDbRevokeException = { RuntimeException("DB revoke error") }
        )

        // Verify DB state remains unmutated
        assertEquals(IssuedOccurrence.STATUS_ISSUED, db.issuedOccurrenceDao().getOccurrence(token)?.status)

        // Second sweep succeeds cleanly
        val res = scheduler.recoverCanonicalSnoozeWitnesses(
            bridgeAuthority = activeAuthority,
            alarmIdFilter = session.alarmId
        )

        assertTrue(res is CanonicalSnoozeRecoverySweepOutcome.Completed)
        assertEquals(IssuedOccurrence.STATUS_REVOKED, db.issuedOccurrenceDao().getOccurrence(token)?.status)
    }

    // I05: Repeated sweep -> R05 no-op
    @Test
    fun testI05_repeatedSweep_r05NoOp() = runBlocking {
        val snoozeTarget = nowMs + 600_000L
        val session = admitTestSession(refireEpochMs = snoozeTarget)
        val token = "token_i05"
        val occ = buildOccurrence(session, token)
        val intent = buildIntent(session, token)

        db.issuedOccurrenceDao().insertOccurrence(occ)
        db.durableOperationIntentDao().insertValidatedIntent(intent)

        reconciler.reconcileSessionCas(
            sessionId = session.sessionId,
            nowWallClockMs = nowMs + 20_000_000L,
            nowElapsedRealtimeMs = elapsedMs + 20_000_000L,
            currentBootCount = bootCount
        )

        // 1st recovery sweep: R04 cleanup
        val res1 = scheduler.recoverCanonicalSnoozeWitnesses(activeAuthority, alarmIdFilter = session.alarmId)
        assertEquals(1, (res1 as CanonicalSnoozeRecoverySweepOutcome.Completed).cleanedCount)

        // 2nd recovery sweep: R05 already cleaned no-op
        val res2 = scheduler.recoverCanonicalSnoozeWitnesses(activeAuthority, alarmIdFilter = session.alarmId)
        assertTrue(res2 is CanonicalSnoozeRecoverySweepOutcome.Completed)
        val completed2 = res2 as CanonicalSnoozeRecoverySweepOutcome.Completed
        assertEquals(1, completed2.alreadyCleanCount)
        assertEquals(0, completed2.cleanedCount)
    }

    // I06: Corrupt witness -> R06 zero effects
    @Test
    fun testI06_corruptWitness_r06ZeroEffects() = runBlocking {
        val snoozeTarget = nowMs + 600_000L
        val session = admitTestSession(refireEpochMs = snoozeTarget)
        val token = "token_i06"
        val corruptOcc = buildOccurrence(session, token).copy(alarmGeneration = session.generation + 10) // generation corrupt

        db.issuedOccurrenceDao().insertOccurrence(corruptOcc)

        val sweepOutcome = scheduler.recoverCanonicalSnoozeWitnesses(
            bridgeAuthority = activeAuthority,
            alarmIdFilter = session.alarmId
        )

        assertTrue(sweepOutcome is CanonicalSnoozeRecoverySweepOutcome.Completed)
        val completed = sweepOutcome as CanonicalSnoozeRecoverySweepOutcome.Completed
        assertEquals(1, completed.rejectedOrCorruptCount)

        // 0 Session mutation, 0 DB revoke
        val sessionInDb = repository.getSessionById(session.sessionId)
        assertEquals(AlarmSessionState.SNOOZED.name, sessionInDb?.sessionState)
        assertEquals(IssuedOccurrence.STATUS_ISSUED, db.issuedOccurrenceDao().getOccurrence(token)?.status)
    }

    // I07: Legacy Normal R isolation
    @Test
    fun testI07_legacyNormalRIsolation() = runBlocking {
        val sweepOutcome = scheduler.recoverCanonicalSnoozeWitnesses(
            bridgeAuthority = activeAuthority,
            alarmIdFilter = 999L
        )
        assertTrue(sweepOutcome is CanonicalSnoozeRecoverySweepOutcome.Completed)
        assertTrue((sweepOutcome as CanonicalSnoozeRecoverySweepOutcome.Completed).items.isEmpty())
    }

    // I08: Sibling snooze token isolation
    @Test
    fun testI08_siblingSnoozeTokenIsolation() = runBlocking {
        val session1 = admitTestSession(alarmId = 1L)
        val session2 = admitTestSession(alarmId = 2L)

        val occ1 = buildOccurrence(session1, "tok_s1")
        val intent1 = buildIntent(session1, "tok_s1")
        val occ2 = buildOccurrence(session2, "tok_s2")
        val intent2 = buildIntent(session2, "tok_s2")

        db.issuedOccurrenceDao().insertOccurrence(occ1)
        db.issuedOccurrenceDao().insertOccurrence(occ2)
        db.durableOperationIntentDao().insertValidatedIntent(intent1)
        db.durableOperationIntentDao().insertValidatedIntent(intent2)

        // CAS session 1 -> COMPLETED
        reconciler.reconcileSessionCas(
            sessionId = session1.sessionId,
            nowWallClockMs = nowMs + 20_000_000L,
            nowElapsedRealtimeMs = elapsedMs + 20_000_000L,
            currentBootCount = bootCount
        )

        // Sweep alarm 1 only
        scheduler.recoverCanonicalSnoozeWitnesses(activeAuthority, alarmIdFilter = session1.alarmId)

        // Verify session 2 witness remains unaffected
        val occ2InDb = db.issuedOccurrenceDao().getOccurrence("tok_s2")
        assertNotNull(occ2InDb)
        assertEquals(IssuedOccurrence.STATUS_ISSUED, occ2InDb?.status)
    }

    // I09: Disabled one-time terminal R04
    @Test
    fun testI09_disabledOneTimeTerminalR04() = runBlocking {
        val snoozeTarget = nowMs + 600_000L
        val session = admitTestSession(refireEpochMs = snoozeTarget)
        val token = "token_i09"
        val occ = buildOccurrence(session, token)
        val intent = buildIntent(session, token)

        db.issuedOccurrenceDao().insertOccurrence(occ)
        db.durableOperationIntentDao().insertValidatedIntent(intent)

        reconciler.reconcileSessionCas(
            sessionId = session.sessionId,
            nowWallClockMs = nowMs + 20_000_000L,
            nowElapsedRealtimeMs = elapsedMs + 20_000_000L,
            currentBootCount = bootCount
        )

        // Disable alarm in DB after session completed
        db.alarmDao().update(buildAlarm(id = session.alarmId, generation = session.generation).copy(isEnabled = false))

        val sweepOutcome = scheduler.recoverCanonicalSnoozeWitnesses(activeAuthority, alarmIdFilter = session.alarmId)
        assertTrue(sweepOutcome is CanonicalSnoozeRecoverySweepOutcome.Completed)
        val itemRes = (sweepOutcome as CanonicalSnoozeRecoverySweepOutcome.Completed).items.firstOrNull()
        assertEquals(CanonicalSnoozeRecoveryClass.R04_TERMINAL_SESSION_LINGERING_TOKEN, itemRes?.classification)
        assertEquals(IssuedOccurrence.STATUS_REVOKED, db.issuedOccurrenceDao().getOccurrence(token)?.status)
    }

    // I10: Restore PREPARED -> blocked
    @Test
    fun testI10_restorePrepared_blocked() = runBlocking {
        val journalFile = File(context.filesDir, RestoreJournalCoordinator.JOURNAL_FILENAME)
        journalFile.writeText("""{"formatVersion":1,"phase":"${RestoreJournalCoordinator.PHASE_PREPARED}","restoreEpoch":2,"createdAt":$nowMs,"transientTargetIds":[]}""")

        val sweepOutcome = scheduler.recoverCanonicalSnoozeWitnesses(activeAuthority)
        journalFile.delete()

        assertTrue(sweepOutcome is CanonicalSnoozeRecoverySweepOutcome.BlockedByRestoreFence)
    }

    // I11: Bridge OFF -> zero canonical IO
    @Test
    fun testI11_bridgeOff_zeroCanonicalIo() = runBlocking {
        val sweepOutcome = scheduler.recoverCanonicalSnoozeWitnesses(inactiveAuthority)
        assertEquals(CanonicalSnoozeRecoverySweepOutcome.BridgeInactive, sweepOutcome)
    }

    // I12: Concurrent recovery -> no deadlock
    @Test
    fun testI12_concurrentRecovery_noDeadlock() = runBlocking {
        val snoozeTarget = nowMs + 600_000L
        val session = admitTestSession(refireEpochMs = snoozeTarget)
        val token = "token_i12"
        val occ = buildOccurrence(session, token)
        val intent = buildIntent(session, token)

        db.issuedOccurrenceDao().insertOccurrence(occ)
        db.durableOperationIntentDao().insertValidatedIntent(intent)

        val task1 = async(Dispatchers.IO) {
            reconciler.reconcileSessionCas(
                sessionId = session.sessionId,
                nowWallClockMs = nowMs + 20_000_000L,
                nowElapsedRealtimeMs = elapsedMs + 20_000_000L,
                currentBootCount = bootCount
            )
        }
        val task2 = async(Dispatchers.IO) {
            scheduler.recoverCanonicalSnoozeWitnesses(activeAuthority, alarmIdFilter = session.alarmId)
        }

        val res1 = task1.await()
        val res2 = task2.await()

        assertNotNull(res1)
        assertNotNull(res2)
    }

    // I13: No new Session/Token admission
    @Test
    fun testI13_noNewSessionTokenAdmission() = runBlocking {
        val session = admitTestSession()
        val sessionBefore = repository.getSessionById(session.sessionId)
        scheduler.recoverCanonicalSnoozeWitnesses(activeAuthority)
        val sessionAfter = repository.getSessionById(session.sessionId)

        assertEquals(sessionBefore?.sessionVersion, sessionAfter?.sessionVersion) // Zero new session state changes
    }
}
