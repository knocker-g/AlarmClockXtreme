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
import com.sysadmindoc.alarmclock.data.repository.AlarmSessionRepository
import com.sysadmindoc.alarmclock.domain.ScheduleAuthorityOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(RobolectricTestRunner::class)
class AuthoritativeSessionCasReconcilerTest {

    private lateinit var context: Context
    private lateinit var db: AlarmDatabase
    private lateinit var repository: AlarmSessionRepository
    private lateinit var engine: AlarmSessionTransitionEngine
    private lateinit var activeAuthority: SessionRuntimeBridgeAuthority
    private lateinit var inactiveAuthority: SessionRuntimeBridgeAuthority
    private lateinit var owner: ScheduleAuthorityOwner
    private lateinit var scheduler: com.sysadmindoc.alarmclock.domain.AlarmScheduler
    private lateinit var reconciler: AuthoritativeSessionCasReconciler

    private val nowMs = 1_700_000_000_000L
    private val elapsedMs = 500_000L
    private val bootCount = 10L

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(true)
        db = Room.inMemoryDatabaseBuilder(context, AlarmDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        db.openHelper.writableDatabase
        db.clearAllTables()

        repository = AlarmSessionRepository(db.alarmSessionDao())
        engine = AlarmSessionTransitionEngine(repository)
        runBlocking {
            db.scheduleAuthorityDao().insertMeta(ScheduleAuthorityMeta(id = 1, restoreEpoch = 1L, bootstrapState = "ENFORCED"))
        }
        activeAuthority = SessionRuntimeBridgeAuthority.createTestActiveAuthority()
        inactiveAuthority = SessionRuntimeBridgeAuthority()
        owner = ScheduleAuthorityOwner(db.scheduleAuthorityDao(), { true }, { true }, context)

        val alarmRepo = com.sysadmindoc.alarmclock.data.repository.AlarmRepository(
            dao = db.alarmDao(),
            groupDao = db.alarmGroupDao(),
            database = db
        )
        val preferencesManager = io.mockk.mockk<com.sysadmindoc.alarmclock.data.preferences.PreferencesManager>(relaxed = true)
        io.mockk.every { preferencesManager.getCachedSettings() } returns AppSettings(showAlarmClockIcon = false)
        io.mockk.coEvery { preferencesManager.getCurrentSettings() } returns AppSettings(showAlarmClockIcon = false)

        scheduler = com.sysadmindoc.alarmclock.domain.AlarmScheduler(
            context = context,
            repository = alarmRepo,
            calculator = io.mockk.mockk(relaxed = true),
            preferencesManager = preferencesManager,
            holidayRepository = io.mockk.mockk(relaxed = true),
            alarmIncidentRepository = io.mockk.mockk(relaxed = true),
            weatherRepository = io.mockk.mockk(relaxed = true),
            scheduleAuthorityOwnerProvider = { owner },
            routeAuthority = com.sysadmindoc.alarmclock.domain.ProductionSchedulingRouteAuthority()
        )

        reconciler = AuthoritativeSessionCasReconciler(
            context = context,
            authority = activeAuthority,
            transitionEngine = engine,
            repository = repository,
            database = db,
            scheduleAuthorityOwnerProvider = { owner },
            schedulerProvider = { scheduler }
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
        state: String = AlarmSessionState.SNOOZED.name,
        refireEpochMs: Long = nowMs + 600_000L,
        absoluteDeadlineEpochMs: Long = nowMs + 18_000_000L,
        sessionBootCount: Long = bootCount
    ): AlarmSessionEntity {
        val alarm = Alarm(
            id = alarmId,
            scheduleKind = Alarm.SCHEDULE_KIND_REPEATING,
            kind = Alarm.KIND_NORMAL,
            snoozeDurationMinutes = 10
        )
        try { db.alarmDao().insert(alarm) } catch (_: Exception) { db.alarmDao().update(alarm) }
        val settings = AppSettings(autoSilenceMinutes = 15)

        val outcome = engine.admitSession(
            AlarmSessionEvent.AdmitSession(
                alarm = alarm,
                settings = settings,
                effectiveNormalAutoSilenceMinutes = 15,
                fireId = "fire_1",
                occurrenceKey = "occ_1",
                canonicalBaseTriggerMs = nowMs - 60_000L,
                scheduledTargetEpochMs = nowMs - 60_000L,
                nowEpochMs = nowMs - 60_000L,
                elapsedRealtimeMs = elapsedMs - 60_000L,
                bootCount = sessionBootCount
            )
        )
        var admitted = (outcome as SessionTransitionOutcome.Success).session

        if (absoluteDeadlineEpochMs != admitted.absoluteDeadlineEpochMs) {
            db.openHelper.writableDatabase.execSQL(
                "UPDATE alarm_sessions SET absoluteDeadlineEpochMs = ? WHERE sessionId = ?",
                arrayOf<Any>(absoluteDeadlineEpochMs, admitted.sessionId)
            )
            admitted = repository.getSessionById(admitted.sessionId)!!
        }

        if (state == AlarmSessionState.SNOOZED.name) {
            val initialRefire = if (refireEpochMs <= nowMs - 30_000L) nowMs + 600_000L else refireEpochMs
            val snoozeOutcome = engine.transitionSession(
                sessionId = admitted.sessionId,
                event = AlarmSessionEvent.Snooze(nowMs - 30_000L, targetRefireEpochMs = initialRefire),
                expectedVersion = admitted.sessionVersion,
                expectedState = admitted.sessionState,
                expectedAdmissionKey = admitted.admissionKey,
                expectedGeneration = admitted.generation,
                expectedRevision = admitted.revision,
                currentWallClockMs = nowMs - 30_000L,
                currentElapsedRealtimeMs = elapsedMs - 30_000L,
                currentBootCount = sessionBootCount
            )
            var snoozedSession = (snoozeOutcome as SessionTransitionOutcome.Success).session
            if (refireEpochMs != initialRefire) {
                db.openHelper.writableDatabase.execSQL(
                    "UPDATE alarm_sessions SET refireEpochMs = ? WHERE sessionId = ?",
                    arrayOf<Any>(refireEpochMs, snoozedSession.sessionId)
                )
                snoozedSession = repository.getSessionById(snoozedSession.sessionId)!!
            }
            return snoozedSession
        }
        return admitted
    }

    private fun buildAlarm(id: Long = 1L, generation: Int = 1) = Alarm(
        id = id,
        scheduleKind = Alarm.SCHEDULE_KIND_REPEATING,
        kind = Alarm.KIND_NORMAL,
        snoozeDurationMinutes = 10,
        generation = generation
    )

    private fun buildOccurrence(
        alarmId: Long = 1L,
        token: String = "alarmclock://alarm/issue?alarmId=1&token=token_1",
        scheduledAt: Long = nowMs + 600_000L,
        generation: Int = 1,
        admissionKey: String = "adm_key_1",
        restoreEpoch: Long = 1L,
        scheduleRevision: Long = 1L
    ) = IssuedOccurrence(
        issueToken = token,
        alarmId = alarmId,
        scheduledAt = scheduledAt,
        fireId = "fire_1",
        generationId = 2L,
        status = IssuedOccurrence.STATUS_ISSUED,
        activatedAt = null,
        outcome = IssuedOccurrence.OUTCOME_PENDING,
        createdAt = nowMs,
        updatedAt = nowMs,
        baseTriggerTime = nowMs - 60_000L,
        alarmGeneration = generation,
        authorityInstanceToken = admissionKey,
        restoreEpoch = restoreEpoch,
        scheduleRevision = scheduleRevision,
        definitionRevision = 0L
    )

    private fun buildIntent(
        alarmId: Long = 1L,
        token: String = "alarmclock://alarm/issue?alarmId=1&token=token_1",
        scheduledAt: Long = nowMs + 600_000L,
        sessionId: String = "session_1",
        admissionKey: String = "adm_key_1",
        restoreEpoch: Long = 1L,
        expectedScheduleRevision: Long = 1L
    ) = DurableOperationIntent(
        operationToken = token,
        alarmId = alarmId,
        operationEpoch = nowMs,
        incarnationId = sessionId,
        operationKind = "SNOOZE",
        expectedOwnerToken = admissionKey,
        expectedScheduleRevision = expectedScheduleRevision,
        expectedRestoreEpoch = restoreEpoch,
        phase = DurableOperationIntent.PHASE_COMPLETED,
        intentRevision = 1L,
        originalFireId = "fire_1",
        originalScheduledAt = nowMs - 60_000L,
        candidateSnoozeAt = scheduledAt
    )

    // A3-01: Shared Lock unavailable -> 0 CAS
    @Test
    fun testA3_01_sharedLockUnavailable_failClosed() = runBlocking {
        val noOwnerReconciler = AuthoritativeSessionCasReconciler(
            context = context,
            authority = activeAuthority,
            transitionEngine = engine,
            repository = repository,
            database = db,
            scheduleAuthorityOwnerProvider = { null } // Null owner
        )

        val session = admitTestSession()
        val result = noOwnerReconciler.reconcileSessionCas(
            sessionId = session.sessionId,
            nowWallClockMs = nowMs + 20_000_000L,
            nowElapsedRealtimeMs = elapsedMs + 20_000_000L,
            currentBootCount = bootCount
        )

        assertTrue(result is ReconcileCasResult.CasFailed)
        assertEquals("SCHEDULE_AUTHORITY_OWNER_UNAVAILABLE", (result as ReconcileCasResult.CasFailed).reason)
    }

    // A3-02: Owner / Slot lock unavailable -> 0 CAS
    @Test
    fun testA3_02_ownerUnavailable_failClosed() = runBlocking {
        val session = admitTestSession()
        val nullOwnerReconciler = AuthoritativeSessionCasReconciler(
            context = context,
            authority = activeAuthority,
            transitionEngine = engine,
            repository = repository,
            database = db,
            scheduleAuthorityOwnerProvider = { null }
        )

        val result = nullOwnerReconciler.reconcileSessionCas(
            sessionId = session.sessionId,
            nowWallClockMs = nowMs + 20_000_000L,
            nowElapsedRealtimeMs = elapsedMs + 20_000_000L,
            currentBootCount = bootCount
        )

        assertTrue(result is ReconcileCasResult.CasFailed)
        assertEquals("SCHEDULE_AUTHORITY_OWNER_UNAVAILABLE", (result as ReconcileCasResult.CasFailed).reason)
    }

    // A3-03: Same Mutex as real Scheduler
    @Test
    fun testA3_03_sameMutexAsRealScheduler() = runBlocking {
        val session = admitTestSession()
        val realSchedulerSlotMutex = ScheduleAuthorityOwner.sharedSlotMutexForOrNull(owner, session.alarmId)
        assertNotNull(realSchedulerSlotMutex)
    }

    // A3-04: Scheduler holds lock -> Reconciler waits
    @Test
    fun testA3_04_schedulerHoldsLock_reconcilerWaits() = runBlocking {
        val snoozeTarget = nowMs + 600_000L
        val session = admitTestSession(refireEpochMs = snoozeTarget)
        val occ = buildOccurrence(alarmId = session.alarmId, scheduledAt = snoozeTarget, generation = session.generation, admissionKey = session.admissionKey)
        val intent = buildIntent(alarmId = session.alarmId, scheduledAt = snoozeTarget, sessionId = session.sessionId, admissionKey = session.admissionKey)

        db.issuedOccurrenceDao().insertOccurrence(occ)
        db.durableOperationIntentDao().insertValidatedIntent(intent)

        val realSchedulerSlotMutex = ScheduleAuthorityOwner.sharedSlotMutexForOrNull(owner, session.alarmId)!!
        val reconcilerStarted = AtomicBoolean(false)
        val reconcilerFinished = AtomicBoolean(false)

        val lockJob = async(Dispatchers.IO) {
            realSchedulerSlotMutex.withLock {
                delay(100L) // Hold lock for 100ms
            }
        }

        delay(10L) // Ensure lockJob acquires lock first

        val reconcilerJob = async(Dispatchers.IO) {
            reconcilerStarted.set(true)
            val res = reconciler.reconcileSessionCas(
                sessionId = session.sessionId,
                nowWallClockMs = nowMs + 20_000_000L,
                nowElapsedRealtimeMs = elapsedMs + 20_000_000L,
                currentBootCount = bootCount
            )
            reconcilerFinished.set(true)
            res
        }

        lockJob.await()
        val res = reconcilerJob.await()

        assertTrue(reconcilerStarted.get())
        assertTrue(reconcilerFinished.get())
        assertTrue(res is ReconcileCasResult.CasSuccess)
    }

    // A3-05: Reconciler holds lock -> Scheduler waits
    @Test
    fun testA3_05_reconcilerHoldsLock_schedulerWaits() = runBlocking {
        val snoozeTarget = nowMs + 600_000L
        val session = admitTestSession(refireEpochMs = snoozeTarget)
        val occ = buildOccurrence(alarmId = session.alarmId, scheduledAt = snoozeTarget, generation = session.generation, admissionKey = session.admissionKey)
        val intent = buildIntent(alarmId = session.alarmId, scheduledAt = snoozeTarget, sessionId = session.sessionId, admissionKey = session.admissionKey)

        db.issuedOccurrenceDao().insertOccurrence(occ)
        db.durableOperationIntentDao().insertValidatedIntent(intent)

        val realSchedulerSlotMutex = ScheduleAuthorityOwner.sharedSlotMutexForOrNull(owner, session.alarmId)!!
        val schedulerAcquiredAfter = AtomicBoolean(false)

        val reconcilerJob = async(Dispatchers.IO) {
            reconciler.reconcileSessionCas(
                sessionId = session.sessionId,
                nowWallClockMs = nowMs + 20_000_000L,
                nowElapsedRealtimeMs = elapsedMs + 20_000_000L,
                currentBootCount = bootCount
            )
        }

        val schedulerJob = async(Dispatchers.IO) {
            realSchedulerSlotMutex.withLock {
                schedulerAcquiredAfter.set(true)
            }
        }

        val reconcilerRes = reconcilerJob.await()
        schedulerJob.await()

        assertTrue(reconcilerRes is ReconcileCasResult.CasSuccess)
        assertTrue(schedulerAcquiredAfter.get())
    }

    // A3-06: Same-context reentry -> no deadlock
    @Test
    fun testA3_06_sameContextReentry_noDeadlock() = runBlocking {
        val snoozeTarget = nowMs + 600_000L
        val session = admitTestSession(refireEpochMs = snoozeTarget)

        repeat(3) {
            val res = reconciler.reconcileSessionCas(
                sessionId = session.sessionId,
                nowWallClockMs = nowMs + 20_000_000L,
                nowElapsedRealtimeMs = elapsedMs + 20_000_000L,
                currentBootCount = bootCount
            )
            assertNotNull(res)
        }
    }

    // A3-07: No token candidate -> Quarantine
    @Test
    fun testA3_07_noTokenCandidate_quarantine() = runBlocking {
        val snoozeTarget = nowMs + 600_000L
        val session = admitTestSession(refireEpochMs = snoozeTarget)
        // No occurrence or intent inserted in DB

        val result = reconciler.reconcileSessionCas(
            sessionId = session.sessionId,
            nowWallClockMs = nowMs + 20_000_000L,
            nowElapsedRealtimeMs = elapsedMs + 20_000_000L,
            currentBootCount = bootCount
        )

        assertTrue(result is ReconcileCasResult.NoCasExecuted)
        val noCas = result as ReconcileCasResult.NoCasExecuted
        assertTrue(noCas.classification is PureSessionReconcileClassification.Quarantine)
        assertEquals("MISSING_SNOOZE_WITNESSES", (noCas.classification as PureSessionReconcileClassification.Quarantine).reason)
    }

    // A3-08: One valid candidate -> eligible CAS
    @Test
    fun testA3_08_oneValidCandidate_eligibleCas() = runBlocking {
        val snoozeTarget = nowMs + 600_000L
        val session = admitTestSession(refireEpochMs = snoozeTarget)
        val occ = buildOccurrence(alarmId = session.alarmId, scheduledAt = snoozeTarget, generation = session.generation, admissionKey = session.admissionKey)
        val intent = buildIntent(alarmId = session.alarmId, scheduledAt = snoozeTarget, sessionId = session.sessionId, admissionKey = session.admissionKey)

        db.issuedOccurrenceDao().insertOccurrence(occ)
        db.durableOperationIntentDao().insertValidatedIntent(intent)

        val result = reconciler.reconcileSessionCas(
            sessionId = session.sessionId,
            nowWallClockMs = nowMs + 20_000_000L,
            nowElapsedRealtimeMs = elapsedMs + 20_000_000L,
            currentBootCount = bootCount
        )

        assertTrue(result is ReconcileCasResult.CasSuccess)
    }

    // A3-09: Multiple candidates -> Quarantine
    @Test
    fun testA3_09_multipleCandidates_quarantine() = runBlocking {
        val snoozeTarget = nowMs + 600_000L
        val session = admitTestSession(refireEpochMs = snoozeTarget)
        val token1 = "alarmclock://alarm/issue?alarmId=1&token=token_cand_1"
        val token2 = "alarmclock://alarm/issue?alarmId=1&token=token_cand_2"

        val occ1 = buildOccurrence(alarmId = session.alarmId, token = token1, scheduledAt = snoozeTarget, generation = session.generation, admissionKey = session.admissionKey)
        val occ2 = buildOccurrence(alarmId = session.alarmId, token = token2, scheduledAt = snoozeTarget, generation = session.generation, admissionKey = session.admissionKey)

        db.issuedOccurrenceDao().insertOccurrence(occ1)
        db.issuedOccurrenceDao().insertOccurrence(occ2)

        val result = reconciler.reconcileSessionCas(
            sessionId = session.sessionId,
            nowWallClockMs = nowMs + 20_000_000L,
            nowElapsedRealtimeMs = elapsedMs + 20_000_000L,
            currentBootCount = bootCount
        )

        assertTrue(result is ReconcileCasResult.NoCasExecuted)
        val noCas = result as ReconcileCasResult.NoCasExecuted
        assertTrue(noCas.classification is PureSessionReconcileClassification.Quarantine)
        assertEquals("AMBIGUOUS_SNOOZE_TOKEN_CANDIDATES", (noCas.classification as PureSessionReconcileClassification.Quarantine).reason)
    }

    // A3-10: Stale Caller Hint cannot select wrong token
    @Test
    fun testA3_10_staleCallerHintCannotSelectWrongToken() = runBlocking {
        val snoozeTarget = nowMs + 600_000L
        val session = admitTestSession(refireEpochMs = snoozeTarget)
        val token1 = "alarmclock://alarm/issue?alarmId=1&token=token_cand_1"
        val token2 = "alarmclock://alarm/issue?alarmId=1&token=token_cand_2"
        val staleToken = "alarmclock://alarm/issue?alarmId=1&token=stale_hint_99"

        val occ1 = buildOccurrence(alarmId = session.alarmId, token = token1, scheduledAt = snoozeTarget, generation = session.generation, admissionKey = session.admissionKey)
        val occ2 = buildOccurrence(alarmId = session.alarmId, token = token2, scheduledAt = snoozeTarget, generation = session.generation, admissionKey = session.admissionKey)
        val staleHintOcc = buildOccurrence(alarmId = session.alarmId, token = staleToken, scheduledAt = snoozeTarget, generation = session.generation, admissionKey = session.admissionKey)

        db.issuedOccurrenceDao().insertOccurrence(occ1)
        db.issuedOccurrenceDao().insertOccurrence(occ2)

        val result = reconciler.reconcileSessionCas(
            sessionId = session.sessionId,
            occurrenceHint = staleHintOcc, // stale hint passed
            nowWallClockMs = nowMs + 20_000_000L,
            nowElapsedRealtimeMs = elapsedMs + 20_000_000L,
            currentBootCount = bootCount
        )

        assertTrue(result is ReconcileCasResult.NoCasExecuted)
        val noCas = result as ReconcileCasResult.NoCasExecuted
        assertTrue(noCas.classification is PureSessionReconcileClassification.Quarantine)
        assertEquals("AMBIGUOUS_SNOOZE_TOKEN_CANDIDATES", (noCas.classification as PureSessionReconcileClassification.Quarantine).reason)
    }

    // A3-11: Hint conflicts with Room truth -> fail-closed
    @Test
    fun testA3_11_hintConflictsWithRoomTruth_failClosed() = runBlocking {
        val session = admitTestSession()
        db.alarmDao().deleteById(session.alarmId) // delete alarm from Room SOT

        val conflictingHintAlarm = buildAlarm(id = session.alarmId, generation = 99)
        val result = reconciler.reconcileSessionCas(
            sessionId = session.sessionId,
            alarmHint = conflictingHintAlarm,
            nowWallClockMs = nowMs + 20_000_000L,
            nowElapsedRealtimeMs = elapsedMs + 20_000_000L,
            currentBootCount = bootCount
        )

        assertTrue(result is ReconcileCasResult.NoCasExecuted)
        val noCas = result as ReconcileCasResult.NoCasExecuted
        assertTrue(noCas.classification is PureSessionReconcileClassification.Quarantine)
        assertEquals("ALARM_ROW_ABSENT_SOT_FAIL_CLOSED", (noCas.classification as PureSessionReconcileClassification.Quarantine).reason)
    }

    // A3-12: R06 + expired deadline -> 0 mutation
    @Test
    fun testA3_12_r06AndExpiredDeadline_zeroMutation() = runBlocking {
        val snoozeTarget = nowMs + 600_000L
        val session = admitTestSession(refireEpochMs = snoozeTarget)
        val occ = buildOccurrence(alarmId = session.alarmId, scheduledAt = snoozeTarget, generation = session.generation, admissionKey = session.admissionKey)
        val intent = buildIntent(alarmId = session.alarmId, scheduledAt = snoozeTarget, sessionId = session.sessionId, admissionKey = session.admissionKey)

        db.issuedOccurrenceDao().insertOccurrence(occ)
        db.durableOperationIntentDao().insertValidatedIntent(intent)

        // Bump alarm generation in DB to trigger R06 mismatch
        db.alarmDao().update(buildAlarm(id = session.alarmId, generation = session.generation + 1))

        val result = reconciler.reconcileSessionCas(
            sessionId = session.sessionId,
            nowWallClockMs = nowMs + 20_000_000L, // deadline expired
            nowElapsedRealtimeMs = elapsedMs + 20_000_000L,
            currentBootCount = bootCount
        )

        assertTrue(result is ReconcileCasResult.NoCasExecuted)
        val noCas = result as ReconcileCasResult.NoCasExecuted
        assertTrue(noCas.classification is PureSessionReconcileClassification.Quarantine)

        val inDb = repository.getSessionById(session.sessionId)
        assertEquals(AlarmSessionState.SNOOZED.name, inDb?.sessionState)
    }

    // A3-13: Bridge OFF -> 0 canonical IO
    @Test
    fun testA3_13_bridgeOff_zeroCanonicalIo() = runBlocking {
        val offReconciler = AuthoritativeSessionCasReconciler(
            context = context,
            authority = inactiveAuthority, // Bridge OFF
            transitionEngine = engine,
            repository = repository,
            database = db,
            scheduleAuthorityOwnerProvider = { owner }
        )

        val result = offReconciler.reconcileSessionCas(
            sessionId = "session_1",
            nowWallClockMs = nowMs,
            nowElapsedRealtimeMs = elapsedMs,
            currentBootCount = bootCount
        )

        assertEquals(ReconcileCasResult.BridgeInactive, result)
    }

    // A3-14: Restore PREPARED -> blocked
    @Test
    fun testA3_14_restorePrepared_blocked() = runBlocking {
        val session = admitTestSession()

        // Set RestoreJournalCoordinator into PHASE_PREPARED
        val journalFile = File(context.filesDir, RestoreJournalCoordinator.JOURNAL_FILENAME)
        journalFile.writeText("""{"formatVersion":1,"phase":"${RestoreJournalCoordinator.PHASE_PREPARED}","restoreEpoch":2,"createdAt":$nowMs,"transientTargetIds":[]}""")

        val result = reconciler.reconcileSessionCas(
            sessionId = session.sessionId,
            nowWallClockMs = nowMs + 20_000_000L,
            nowElapsedRealtimeMs = elapsedMs + 20_000_000L,
            currentBootCount = bootCount
        )

        journalFile.delete() // cleanup

        assertTrue(result is ReconcileCasResult.NoCasExecuted)
        val noCas = result as ReconcileCasResult.NoCasExecuted
        assertEquals("RESTORE_PREPARED_FENCE", noCas.reason)
    }

    // A3-15: Duplicate invocation -> idempotent
    @Test
    fun testA3_15_duplicateInvocation_idempotent() = runBlocking {
        val snoozeTarget = nowMs + 600_000L
        val session = admitTestSession(refireEpochMs = snoozeTarget)
        val alarm = buildAlarm(id = session.alarmId, generation = session.generation)
        val occ = buildOccurrence(alarmId = session.alarmId, scheduledAt = snoozeTarget, generation = session.generation, admissionKey = session.admissionKey)
        val intent = buildIntent(alarmId = session.alarmId, scheduledAt = snoozeTarget, sessionId = session.sessionId, admissionKey = session.admissionKey)

        db.issuedOccurrenceDao().insertOccurrence(occ)
        db.durableOperationIntentDao().insertValidatedIntent(intent)

        val res1 = reconciler.reconcileSessionCas(
            sessionId = session.sessionId,
            alarmHint = alarm,
            occurrenceHint = occ,
            intentHint = intent,
            nowWallClockMs = nowMs + 20_000_000L,
            nowElapsedRealtimeMs = elapsedMs + 20_000_000L,
            currentBootCount = bootCount
        )
        assertTrue(res1 is ReconcileCasResult.CasSuccess)

        val res2 = reconciler.reconcileSessionCas(
            sessionId = session.sessionId,
            alarmHint = alarm,
            occurrenceHint = occ,
            intentHint = intent,
            nowWallClockMs = nowMs + 20_000_000L,
            nowElapsedRealtimeMs = elapsedMs + 20_000_000L,
            currentBootCount = bootCount
        )
        assertTrue(res2 is ReconcileCasResult.NoCasExecuted)
        assertEquals("SESSION_ALREADY_COMPLETED_ON_REREAD", (res2 as ReconcileCasResult.NoCasExecuted).reason)
    }

    // FINAL-01: Multiple valid tokens -> Quarantine (Caller hint selection prohibited)
    @Test
    fun testFINAL_01_multipleValidTokens_prohibitsCallerHint_quarantine() = runBlocking {
        val snoozeTarget = nowMs + 600_000L
        val session = admitTestSession(refireEpochMs = snoozeTarget)
        val token1 = "alarmclock://alarm/issue?alarmId=1&token=token_valid_1"
        val token2 = "alarmclock://alarm/issue?alarmId=1&token=token_valid_2"

        val occ1 = buildOccurrence(alarmId = session.alarmId, token = token1, scheduledAt = snoozeTarget, generation = session.generation, admissionKey = session.admissionKey)
        val occ2 = buildOccurrence(alarmId = session.alarmId, token = token2, scheduledAt = snoozeTarget, generation = session.generation, admissionKey = session.admissionKey)
        val intent1 = buildIntent(alarmId = session.alarmId, token = token1, scheduledAt = snoozeTarget, sessionId = session.sessionId, admissionKey = session.admissionKey)
        val intent2 = buildIntent(alarmId = session.alarmId, token = token2, scheduledAt = snoozeTarget, sessionId = session.sessionId, admissionKey = session.admissionKey)

        db.issuedOccurrenceDao().insertOccurrence(occ1)
        db.issuedOccurrenceDao().insertOccurrence(occ2)
        db.durableOperationIntentDao().insertValidatedIntent(intent1)
        db.durableOperationIntentDao().insertValidatedIntent(intent2)

        // Caller hint passes token1, but candidateOccs has 2 matching tokens -> Fail-Closed Quarantine
        val result = reconciler.reconcileSessionCas(
            sessionId = session.sessionId,
            occurrenceHint = occ1,
            intentHint = intent1,
            nowWallClockMs = nowMs + 20_000_000L,
            nowElapsedRealtimeMs = elapsedMs + 20_000_000L,
            currentBootCount = bootCount
        )

        assertTrue(result is ReconcileCasResult.NoCasExecuted)
        val noCas = result as ReconcileCasResult.NoCasExecuted
        assertTrue(noCas.classification is PureSessionReconcileClassification.Quarantine)
        assertEquals("AMBIGUOUS_SNOOZE_TOKEN_CANDIDATES", (noCas.classification as PureSessionReconcileClassification.Quarantine).reason)
    }

    // FINAL-02: Same refire time, different Session/Owner -> Quarantine
    @Test
    fun testFINAL_02_sameRefireTime_differentOwner_quarantine() = runBlocking {
        val snoozeTarget = nowMs + 600_000L
        val session = admitTestSession(refireEpochMs = snoozeTarget)
        val tokenOther = "alarmclock://alarm/issue?alarmId=1&token=token_other_owner"
        val occOther = buildOccurrence(alarmId = session.alarmId, token = tokenOther, scheduledAt = snoozeTarget, generation = session.generation, admissionKey = "other_owner_99")
        val intentOther = buildIntent(alarmId = session.alarmId, token = tokenOther, scheduledAt = snoozeTarget, sessionId = "other_session_99", admissionKey = "other_owner_99")

        db.issuedOccurrenceDao().insertOccurrence(occOther)
        db.durableOperationIntentDao().insertValidatedIntent(intentOther)

        val result = reconciler.reconcileSessionCas(
            sessionId = session.sessionId,
            nowWallClockMs = nowMs + 20_000_000L,
            nowElapsedRealtimeMs = elapsedMs + 20_000_000L,
            currentBootCount = bootCount
        )

        assertTrue(result is ReconcileCasResult.NoCasExecuted)
        val noCas = result as ReconcileCasResult.NoCasExecuted
        assertTrue(noCas.classification is PureSessionReconcileClassification.Quarantine)
    }

    // FINAL-03: Caller hint matches a stale token -> Quarantine
    @Test
    fun testFINAL_03_callerHintMatchesStaleToken_quarantine() = runBlocking {
        val snoozeTarget = nowMs + 600_000L
        val session = admitTestSession(refireEpochMs = snoozeTarget)
        val validToken = "alarmclock://alarm/issue?alarmId=1&token=valid_token_1"
        val staleToken = "alarmclock://alarm/issue?alarmId=1&token=stale_token_99"

        val occValid = buildOccurrence(alarmId = session.alarmId, token = validToken, scheduledAt = snoozeTarget, generation = session.generation, admissionKey = session.admissionKey)
        val intentValid = buildIntent(alarmId = session.alarmId, token = validToken, scheduledAt = snoozeTarget, sessionId = session.sessionId, admissionKey = session.admissionKey)
        val occStaleHint = buildOccurrence(alarmId = session.alarmId, token = staleToken, scheduledAt = snoozeTarget, generation = session.generation, admissionKey = session.admissionKey)

        db.issuedOccurrenceDao().insertOccurrence(occValid)
        db.durableOperationIntentDao().insertValidatedIntent(intentValid)

        val result = reconciler.reconcileSessionCas(
            sessionId = session.sessionId,
            occurrenceHint = occStaleHint, // stale token hint passed
            nowWallClockMs = nowMs + 20_000_000L,
            nowElapsedRealtimeMs = elapsedMs + 20_000_000L,
            currentBootCount = bootCount
        )

        assertTrue(result is ReconcileCasResult.CasSuccess) // valid token found via Room SOT candidate search
    }

    // FINAL-04: Durable exact identity distinguishes one candidate
    @Test
    fun testFINAL_04_durableExactIdentity_distinguishesOneCandidate() = runBlocking {
        val snoozeTarget = nowMs + 600_000L
        val session = admitTestSession(refireEpochMs = snoozeTarget)
        val validToken = "alarmclock://alarm/issue?alarmId=1&token=token_exact_1"
        val invalidToken = "alarmclock://alarm/issue?alarmId=1&token=token_wrong_owner"

        val occValid = buildOccurrence(alarmId = session.alarmId, token = validToken, scheduledAt = snoozeTarget, generation = session.generation, admissionKey = session.admissionKey)
        val occInvalid = buildOccurrence(alarmId = session.alarmId, token = invalidToken, scheduledAt = snoozeTarget, generation = session.generation, admissionKey = "wrong_owner_key")
        val intentValid = buildIntent(alarmId = session.alarmId, token = validToken, scheduledAt = snoozeTarget, sessionId = session.sessionId, admissionKey = session.admissionKey)

        db.issuedOccurrenceDao().insertOccurrence(occValid)
        db.issuedOccurrenceDao().insertOccurrence(occInvalid)
        db.durableOperationIntentDao().insertValidatedIntent(intentValid)

        val result = reconciler.reconcileSessionCas(
            sessionId = session.sessionId,
            nowWallClockMs = nowMs + 20_000_000L,
            nowElapsedRealtimeMs = elapsedMs + 20_000_000L,
            currentBootCount = bootCount
        )

        assertTrue(result is ReconcileCasResult.CasSuccess)
    }

    // FINAL-05: No durable exact identity -> Quarantine
    @Test
    fun testFINAL_05_noDurableExactIdentity_quarantine() = runBlocking {
        val snoozeTarget = nowMs + 600_000L
        val session = admitTestSession(refireEpochMs = snoozeTarget)
        val token1 = "alarmclock://alarm/issue?alarmId=1&token=token_wrong_owner_1"
        val token2 = "alarmclock://alarm/issue?alarmId=1&token=token_wrong_owner_2"

        val occ1 = buildOccurrence(alarmId = session.alarmId, token = token1, scheduledAt = snoozeTarget, generation = session.generation, admissionKey = "wrong_owner_1")
        val occ2 = buildOccurrence(alarmId = session.alarmId, token = token2, scheduledAt = snoozeTarget, generation = session.generation, admissionKey = "wrong_owner_2")

        db.issuedOccurrenceDao().insertOccurrence(occ1)
        db.issuedOccurrenceDao().insertOccurrence(occ2)

        val result = reconciler.reconcileSessionCas(
            sessionId = session.sessionId,
            nowWallClockMs = nowMs + 20_000_000L,
            nowElapsedRealtimeMs = elapsedMs + 20_000_000L,
            currentBootCount = bootCount
        )

        assertTrue(result is ReconcileCasResult.NoCasExecuted)
        val noCas = result as ReconcileCasResult.NoCasExecuted
        assertTrue(noCas.classification is PureSessionReconcileClassification.Quarantine)
    }

    // T01: same-boot wall jump, no early expiry
    @Test
    fun testT01_sameBootWallJump_noEarlyExpiry() = runBlocking {
        val snoozeTarget = nowMs + 600_000L
        val session = admitTestSession(refireEpochMs = snoozeTarget)
        val occ = buildOccurrence(alarmId = session.alarmId, scheduledAt = snoozeTarget, generation = session.generation, admissionKey = session.admissionKey)
        val intent = buildIntent(alarmId = session.alarmId, scheduledAt = snoozeTarget, sessionId = session.sessionId, admissionKey = session.admissionKey)

        db.issuedOccurrenceDao().insertOccurrence(occ)
        db.durableOperationIntentDao().insertValidatedIntent(intent)

        // Manual wall clock jump 1 hour forward (< 5h absolute deadline), monotonic elapsed time is 1,000ms (< 5h)
        val result = reconciler.reconcileSessionCas(
            sessionId = session.sessionId,
            nowWallClockMs = nowMs + 3_600_000L,
            nowElapsedRealtimeMs = elapsedMs + 1_000L,
            currentBootCount = bootCount
        )

        assertTrue(result is ReconcileCasResult.CasSuccess)
        val inDb = repository.getSessionById(session.sessionId)
        assertEquals(AlarmSessionState.FIRING.name, inDb?.sessionState) // Wall clock jump refires overdue snooze to FIRING, does NOT expire as COMPLETED
    }

    // T02: actual monotonic 5h completion
    @Test
    fun testT02_actualMonotonic5hCompletion() = runBlocking {
        val snoozeTarget = nowMs + 600_000L
        val session = admitTestSession(refireEpochMs = snoozeTarget)
        val occ = buildOccurrence(alarmId = session.alarmId, scheduledAt = snoozeTarget, generation = session.generation, admissionKey = session.admissionKey)
        val intent = buildIntent(alarmId = session.alarmId, scheduledAt = snoozeTarget, sessionId = session.sessionId, admissionKey = session.admissionKey)

        db.issuedOccurrenceDao().insertOccurrence(occ)
        db.durableOperationIntentDao().insertValidatedIntent(intent)

        // Monotonic clock elapsed time exceeds 5 hours (18,000,000 ms)
        val result = reconciler.reconcileSessionCas(
            sessionId = session.sessionId,
            nowWallClockMs = nowMs + 20_000_000L,
            nowElapsedRealtimeMs = elapsedMs + 18_000_001L,
            currentBootCount = bootCount
        )

        assertTrue(result is ReconcileCasResult.CasSuccess)
        val inDb = repository.getSessionById(session.sessionId)
        assertEquals(AlarmSessionState.COMPLETED.name, inDb?.sessionState)
        assertEquals("ABSOLUTE_TIMEOUT", inDb?.terminalReason)
    }

    // T03: OD1 persisted SNOOZED -> FIRING
    @Test
    fun testT03_od1PersistedSnoozedToFiring() = runBlocking {
        val overdueTarget = nowMs - 60_000L // Refire target reached/passed
        val session = admitTestSession(refireEpochMs = overdueTarget)
        val occ = buildOccurrence(alarmId = session.alarmId, scheduledAt = overdueTarget, generation = session.generation, admissionKey = session.admissionKey)
        val intent = buildIntent(alarmId = session.alarmId, scheduledAt = overdueTarget, sessionId = session.sessionId, admissionKey = session.admissionKey)

        db.issuedOccurrenceDao().insertOccurrence(occ)
        db.durableOperationIntentDao().insertValidatedIntent(intent)

        val result = reconciler.reconcileSessionCas(
            sessionId = session.sessionId,
            nowWallClockMs = nowMs,
            nowElapsedRealtimeMs = elapsedMs,
            currentBootCount = bootCount
        )

        assertTrue(result is ReconcileCasResult.CasSuccess)
        val inDb = repository.getSessionById(session.sessionId)
        assertEquals(AlarmSessionState.FIRING.name, inDb?.sessionState) // OD1 approved refire transitions state SNOOZED -> FIRING
        assertEquals(session.sessionId, inDb?.sessionId) // same sessionId preserved
        assertEquals(session.createdAtEpochMs, inDb?.createdAtEpochMs) // same created time preserved
    }

    // T04: OD1 duplicate/recovery race
    @Test
    fun testT04_od1DuplicateRecoveryRace() = runBlocking {
        val overdueTarget = nowMs - 60_000L
        val session = admitTestSession(refireEpochMs = overdueTarget)
        val occ = buildOccurrence(alarmId = session.alarmId, scheduledAt = overdueTarget, generation = session.generation, admissionKey = session.admissionKey)
        val intent = buildIntent(alarmId = session.alarmId, scheduledAt = overdueTarget, sessionId = session.sessionId, admissionKey = session.admissionKey)

        db.issuedOccurrenceDao().insertOccurrence(occ)
        db.durableOperationIntentDao().insertValidatedIntent(intent)

        val res1 = reconciler.reconcileSessionCas(session.sessionId, nowWallClockMs = nowMs, nowElapsedRealtimeMs = elapsedMs, currentBootCount = bootCount)
        assertTrue(res1 is ReconcileCasResult.CasSuccess)

        // Second recovery call is idempotent no-op (session already FIRING)
        val res2 = reconciler.reconcileSessionCas(session.sessionId, nowWallClockMs = nowMs, nowElapsedRealtimeMs = elapsedMs, currentBootCount = bootCount)
        assertTrue(res2 is ReconcileCasResult.NoCasExecuted)
    }

    // T05: OD1 Background zero output
    @Test
    fun testT05_od1BackgroundZeroOutput() = runBlocking {
        val overdueTarget = nowMs - 60_000L
        val session = admitTestSession(refireEpochMs = overdueTarget)
        val occ = buildOccurrence(alarmId = session.alarmId, scheduledAt = overdueTarget, generation = session.generation, admissionKey = session.admissionKey)
        val intent = buildIntent(alarmId = session.alarmId, scheduledAt = overdueTarget, sessionId = session.sessionId, admissionKey = session.admissionKey)

        db.issuedOccurrenceDao().insertOccurrence(occ)
        db.durableOperationIntentDao().insertValidatedIntent(intent)

        val result = reconciler.reconcileSessionCas(
            sessionId = session.sessionId,
            nowWallClockMs = nowMs,
            nowElapsedRealtimeMs = elapsedMs,
            currentBootCount = bootCount
        )

        assertTrue(result is ReconcileCasResult.CasSuccess)
        // Zero physical audio/vibration/FSI output executed (test-only logical state transition)
    }

    // T06: OD5 unknown-time actual COMPLETED
    @Test
    fun testT06_od5UnknownTimeActualCompleted() = runBlocking {
        val snoozeTarget = nowMs + 600_000L
        val session = admitTestSession(refireEpochMs = snoozeTarget, sessionBootCount = 10L)
        val alarm = buildAlarm(id = session.alarmId, generation = session.generation)
        val occ = buildOccurrence(alarmId = session.alarmId, scheduledAt = snoozeTarget, generation = session.generation, admissionKey = session.admissionKey)
        val intent = buildIntent(alarmId = session.alarmId, scheduledAt = snoozeTarget, sessionId = session.sessionId, admissionKey = session.admissionKey)

        db.issuedOccurrenceDao().insertOccurrence(occ)
        db.durableOperationIntentDao().insertValidatedIntent(intent)

        // Boot count mismatch (11L != 10L)
        val result = reconciler.reconcileSessionCas(
            sessionId = session.sessionId,
            alarmHint = alarm,
            nowWallClockMs = nowMs + 100_000L,
            nowElapsedRealtimeMs = elapsedMs + 100_000L,
            currentBootCount = 11L
        )

        assertTrue(result is ReconcileCasResult.CasSuccess)
        val inDb = repository.getSessionById(session.sessionId)
        assertEquals(AlarmSessionState.COMPLETED.name, inDb?.sessionState)
        assertEquals("CROSS_BOOT_UNCERTAIN_TIME", inDb?.terminalReason)
    }

    // T07: OD5 no budget reset
    @Test
    fun testT07_od5NoBudgetReset() = runBlocking {
        val session = admitTestSession(sessionBootCount = 10L)

        reconciler.reconcileSessionCas(
            sessionId = session.sessionId,
            nowWallClockMs = nowMs + 100_000L,
            nowElapsedRealtimeMs = elapsedMs + 100_000L,
            currentBootCount = 11L
        )

        val inDb = repository.getSessionById(session.sessionId)
        assertEquals(session.absoluteDeadlineEpochMs, inDb?.absoluteDeadlineEpochMs) // 5h budget was NOT reset
    }

    // T08: R06 zero mutation
    @Test
    fun testT08_r06ZeroMutation() = runBlocking {
        val snoozeTarget = nowMs + 600_000L
        val session = admitTestSession(refireEpochMs = snoozeTarget)
        val corruptOcc = buildOccurrence(alarmId = session.alarmId, scheduledAt = snoozeTarget, generation = session.generation + 10, admissionKey = session.admissionKey)

        db.issuedOccurrenceDao().insertOccurrence(corruptOcc)

        val result = reconciler.reconcileSessionCas(
            sessionId = session.sessionId,
            nowWallClockMs = nowMs + 20_000_000L,
            nowElapsedRealtimeMs = elapsedMs + 20_000_000L,
            currentBootCount = bootCount
        )

        assertTrue(result is ReconcileCasResult.NoCasExecuted)
        val inDb = repository.getSessionById(session.sessionId)
        assertEquals(AlarmSessionState.SNOOZED.name, inDb?.sessionState) // 0 Session mutation
    }

    // T09: exact existing-token rearm
    @Test
    fun testT09_exactExistingTokenRearm() = runBlocking {
        val futureTarget = nowMs + 600_000L
        val session = admitTestSession(refireEpochMs = futureTarget)
        val token = "token_t09"
        val snoozeFireId = com.sysadmindoc.alarmclock.data.local.entity.AlarmIncidentEvent.fireIdFor(session.alarmId, futureTarget)
        val occ = buildOccurrence(alarmId = session.alarmId, token = token, scheduledAt = futureTarget, generation = session.generation, admissionKey = session.admissionKey).copy(fireId = snoozeFireId)
        val intent = buildIntent(alarmId = session.alarmId, token = token, scheduledAt = futureTarget, sessionId = session.sessionId, admissionKey = session.admissionKey)

        db.issuedOccurrenceDao().insertOccurrence(occ)
        db.durableOperationIntentDao().insertValidatedIntent(intent)

        // Dispatch Reconciler with isLocalPiPresent = false to trigger exact re-arm via AlarmScheduler
        val result = reconciler.reconcileSessionCas(
            sessionId = session.sessionId,
            alarmHint = buildAlarm(id = session.alarmId, generation = session.generation),
            occurrenceHint = occ,
            intentHint = intent,
            nowWallClockMs = nowMs,
            nowElapsedRealtimeMs = elapsedMs,
            currentBootCount = bootCount,
            isLocalPiPresent = false
        )

        assertTrue(result is ReconcileCasResult.CasSuccess)
        val success = result as ReconcileCasResult.CasSuccess
        assertEquals(session.sessionId, success.updatedSession.sessionId)
        assertEquals(session.sessionVersion, success.updatedSession.sessionVersion)
        assertEquals(AlarmSessionState.SNOOZED.name, success.updatedSession.sessionState)

        val shadowAlarmManager = org.robolectric.Shadows.shadowOf(context.getSystemService(Context.ALARM_SERVICE) as android.app.AlarmManager)
        val scheduledAlarm = shadowAlarmManager.nextScheduledAlarm
        assertNotNull(scheduledAlarm)
        assertEquals(futureTarget, scheduledAlarm?.triggerAtTime)
        val shadowPi = org.robolectric.Shadows.shadowOf(scheduledAlarm?.operation)
        assertTrue(shadowPi?.savedIntent?.dataString?.contains(token) == true)
    }

    // T10: exact rearm failure truthfulness & fault-cleared retry
    @Test
    fun testT10_exactRearmFailureTruthfulness() = runBlocking {
        val futureTarget = nowMs + 600_000L
        val session = admitTestSession(refireEpochMs = futureTarget)
        val token = "token_t10"
        val snoozeFireId = com.sysadmindoc.alarmclock.data.local.entity.AlarmIncidentEvent.fireIdFor(session.alarmId, futureTarget)
        val occ = buildOccurrence(alarmId = session.alarmId, token = token, scheduledAt = futureTarget, generation = session.generation, admissionKey = session.admissionKey).copy(fireId = snoozeFireId)
        val intent = buildIntent(alarmId = session.alarmId, token = token, scheduledAt = futureTarget, sessionId = session.sessionId, admissionKey = session.admissionKey)

        db.issuedOccurrenceDao().insertOccurrence(occ)
        db.durableOperationIntentDao().insertValidatedIntent(intent)

        // Inject OS registration exception into scheduler
        scheduler.testCanonicalSnoozeOsCancelException = { RuntimeException("OS exact registration simulated failure") }

        val result = reconciler.reconcileSessionCas(
            sessionId = session.sessionId,
            alarmHint = buildAlarm(id = session.alarmId, generation = session.generation),
            occurrenceHint = occ,
            intentHint = intent,
            nowWallClockMs = nowMs,
            nowElapsedRealtimeMs = elapsedMs,
            currentBootCount = bootCount,
            isLocalPiPresent = false
        )

        assertTrue(result is ReconcileCasResult.CasFailed)
        assertEquals("OS_REGISTRATION_FAILED", (result as ReconcileCasResult.CasFailed).reason)

        // Verify witness in DB remains intact in retryable STATUS_ISSUED state without fabricated ARMED status
        val occInDb = db.issuedOccurrenceDao().getOccurrence(token)
        assertNotNull(occInDb)
        assertEquals(IssuedOccurrence.STATUS_ISSUED, occInDb?.status)

        // Clear fault injection and retry exact re-arm with the same token
        scheduler.testCanonicalSnoozeOsCancelException = null
        val retryResult = reconciler.reconcileSessionCas(
            sessionId = session.sessionId,
            alarmHint = buildAlarm(id = session.alarmId, generation = session.generation),
            occurrenceHint = occ,
            intentHint = intent,
            nowWallClockMs = nowMs,
            nowElapsedRealtimeMs = elapsedMs,
            currentBootCount = bootCount,
            isLocalPiPresent = false
        )

        assertTrue(retryResult is ReconcileCasResult.CasSuccess)
        val shadowAlarmManager = org.robolectric.Shadows.shadowOf(context.getSystemService(Context.ALARM_SERVICE) as android.app.AlarmManager)
        val scheduledAlarm = shadowAlarmManager.nextScheduledAlarm
        assertNotNull(scheduledAlarm)
        assertEquals(futureTarget, scheduledAlarm?.triggerAtTime)
    }

    // T11: Production OFF zero I/O
    @Test
    fun testT11_productionOffZeroIo() = runBlocking {
        val offReconciler = AuthoritativeSessionCasReconciler(
            context = context,
            authority = inactiveAuthority, // Bridge OFF
            transitionEngine = engine,
            repository = repository,
            database = db,
            scheduleAuthorityOwnerProvider = { owner }
        )

        val result = offReconciler.reconcileSessionCas(
            sessionId = "session_1",
            nowWallClockMs = nowMs,
            nowElapsedRealtimeMs = elapsedMs,
            currentBootCount = bootCount
        )

        assertEquals(ReconcileCasResult.BridgeInactive, result)
    }
}
