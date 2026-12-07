package com.sysadmindoc.alarmclock.domain.session

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.sysadmindoc.alarmclock.data.local.AlarmDatabase
import com.sysadmindoc.alarmclock.data.local.entity.AlarmSessionEntity
import com.sysadmindoc.alarmclock.data.local.entity.DurableOperationIntent
import com.sysadmindoc.alarmclock.data.local.entity.IssuedOccurrence
import com.sysadmindoc.alarmclock.data.local.entity.ScheduleAuthority
import com.sysadmindoc.alarmclock.data.local.entity.ScheduleAuthorityMeta
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.data.preferences.AppSettings
import com.sysadmindoc.alarmclock.data.repository.AlarmSessionRepository
import com.sysadmindoc.alarmclock.domain.evaluator.AtomicOccurrenceSuppressionCoordinator
import com.sysadmindoc.alarmclock.domain.evaluator.AtomicSuppressionOutcome
import com.sysadmindoc.alarmclock.domain.evaluator.AtomicSuppressionRequest
import com.sysadmindoc.alarmclock.domain.evaluator.ScheduleAuthorityFingerprint
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LifoSessionOwnershipBridgeTest {

    private lateinit var context: Context
    private lateinit var db: AlarmDatabase
    private lateinit var repository: AlarmSessionRepository
    private lateinit var engine: AlarmSessionTransitionEngine
    private lateinit var inactiveBridge: AlarmSessionRuntimeBridge
    private lateinit var activeBridge: AlarmSessionRuntimeBridge

    private val baseNowMs = 1_800_000_000_000L
    private val baseElapsedMs = 500_000L
    private val baseBootCount = 9L
    private val restoreEpoch = 7L

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AlarmDatabase::class.java)
            .allowMainThreadQueries()
            .addCallback(AlarmDatabase.DATABASE_CALLBACK)
            .build()

        repository = AlarmSessionRepository(db.alarmSessionDao())
        engine = AlarmSessionTransitionEngine(repository)
        inactiveBridge = AlarmSessionRuntimeBridge(
            authority = SessionRuntimeBridgeAuthority(),
            repository = repository,
            transitionEngine = engine,
            inactiveAdapter = AlarmSessionInactiveAdapter,
            issuedOccurrenceDao = db.issuedOccurrenceDao(),
            durableOperationIntentDao = db.durableOperationIntentDao(),
            alarmDao = db.alarmDao(),
            scheduleAuthorityDao = db.scheduleAuthorityDao()
        )
        activeBridge = AlarmSessionRuntimeBridge(
            authority = SessionRuntimeBridgeAuthority.createTestActiveAuthority(),
            repository = repository,
            transitionEngine = engine,
            inactiveAdapter = AlarmSessionInactiveAdapter,
            issuedOccurrenceDao = db.issuedOccurrenceDao(),
            durableOperationIntentDao = db.durableOperationIntentDao(),
            alarmDao = db.alarmDao(),
            scheduleAuthorityDao = db.scheduleAuthorityDao()
        )
        runBlocking {
            db.scheduleAuthorityDao().insertMeta(
                ScheduleAuthorityMeta(id = 1, restoreEpoch = restoreEpoch, bootstrapState = "INITIALIZED")
            )
        }
    }

    @After
    fun tearDown() {
        try {
            db.close()
        } catch (_: Exception) {
        }
    }

    private fun countTableRows(tableName: String): Int {
        db.openHelper.readableDatabase.query("SELECT COUNT(*) FROM $tableName").use { cursor ->
            return if (cursor.moveToFirst()) cursor.getInt(0) else 0
        }
    }

    private fun sampleAlarm(
        id: Long,
        wakeConfirmEnabled: Boolean = false
    ) = Alarm(
        id = id,
        hour = 7,
        minute = 0,
        scheduleKind = Alarm.SCHEDULE_KIND_REPEATING,
        kind = Alarm.KIND_NORMAL,
        isEnabled = true,
        generation = 1,
        revision = 1,
        snoozeDurationMinutes = 5,
        maxSnoozeCount = 3,
        wakeConfirmEnabled = wakeConfirmEnabled
    )

    private suspend fun admit(
        alarm: Alarm,
        triggerMs: Long = baseNowMs,
        nowMs: Long = triggerMs,
        elapsedMs: Long = baseElapsedMs,
        bootCount: Long = baseBootCount
    ): AlarmSessionEntity {
        db.alarmDao().insert(alarm)
        val res = activeBridge.onStart(
            BridgeStartRequest(
                alarm = alarm,
                settings = AppSettings(autoSilenceMinutes = 10),
                effectiveNormalAutoSilenceMinutes = 10,
                fireId = "fire_${alarm.id}_$triggerMs",
                canonicalBaseTriggerMs = triggerMs,
                scheduledTargetEpochMs = triggerMs,
                nowWallClockMs = nowMs,
                elapsedRealtimeMs = elapsedMs,
                bootCount = bootCount
            )
        ) as SessionBridgeOutcome.CanonicalResult
        return (res.outcome as SessionTransitionOutcome.Success).session
    }

    private suspend fun seedSnoozeWitness(
        session: AlarmSessionEntity,
        snoozeTargetMs: Long,
        snoozeToken: String = "snooze-token-${session.alarmId}-$snoozeTargetMs",
        nowMs: Long = session.createdAtEpochMs + 1_000L
    ): String {
        db.openHelper.writableDatabase.execSQL("DELETE FROM issued_occurrences WHERE issueToken = ?", arrayOf(snoozeToken))
        db.openHelper.writableDatabase.execSQL("DELETE FROM durable_operation_intent WHERE operationToken = ?", arrayOf(snoozeToken))
        db.issuedOccurrenceDao().insertOccurrence(
            IssuedOccurrence(
                issueToken = snoozeToken,
                alarmId = session.alarmId,
                scheduledAt = snoozeTargetMs,
                fireId = "fire_snooze_${session.alarmId}_$snoozeTargetMs",
                generationId = session.creationSequence + 100L,
                status = IssuedOccurrence.STATUS_ISSUED,
                activatedAt = null,
                outcome = IssuedOccurrence.OUTCOME_PENDING,
                createdAt = nowMs,
                updatedAt = nowMs,
                baseTriggerTime = session.canonicalBaseTriggerMs,
                alarmGeneration = session.generation,
                authorityInstanceToken = session.admissionKey,
                restoreEpoch = restoreEpoch,
                scheduleRevision = session.revision.toLong(),
                definitionRevision = 0L
            )
        )
        db.durableOperationIntentDao().insertValidatedIntent(
            DurableOperationIntent(
                operationToken = snoozeToken,
                alarmId = session.alarmId,
                operationEpoch = nowMs,
                incarnationId = session.sessionId,
                operationKind = "SNOOZE",
                expectedOwnerToken = session.admissionKey,
                expectedScheduleRevision = session.revision.toLong(),
                expectedRestoreEpoch = restoreEpoch,
                phase = DurableOperationIntent.PHASE_PENDING,
                intentRevision = 1L,
                originalFireId = session.fireId,
                originalScheduledAt = session.canonicalBaseTriggerMs,
                candidateSnoozeAt = snoozeTargetMs
            )
        )
        return snoozeToken
    }

    private suspend fun snoozeWithWitness(
        session: AlarmSessionEntity,
        nowMs: Long,
        elapsedMs: Long,
        snoozeTargetMs: Long,
        expectedOwnerLease: ForegroundOwnerLease? = null
    ): Pair<AlarmSessionEntity, String> {
        val token = seedSnoozeWitness(session = session, snoozeTargetMs = snoozeTargetMs, nowMs = nowMs)
        val snoozeOutcome = activeBridge.onSnooze(
            BridgeSnoozeRequest(
                sessionId = session.sessionId,
                expectedVersion = session.sessionVersion,
                expectedState = session.sessionState,
                expectedAdmissionKey = session.admissionKey,
                expectedGeneration = session.generation,
                expectedRevision = session.revision,
                nowWallClockMs = nowMs,
                elapsedRealtimeMs = elapsedMs,
                bootCount = session.bootCount,
                targetRefireEpochMs = snoozeTargetMs,
                osRegistrationProof = OsSnoozeRegistrationProof.Proven(
                    armedTriggerEpochMs = snoozeTargetMs,
                    snoozeIssueToken = token
                ),
                expectedOwnerLease = expectedOwnerLease
            )
        ) as SessionBridgeOutcome.CanonicalResult
        assertTrue("Expected Success snooze, got ${snoozeOutcome.outcome}", snoozeOutcome.outcome is SessionTransitionOutcome.Success)
        return (snoozeOutcome.outcome as SessionTransitionOutcome.Success).session to token
    }

    // L-B01 (F27): A -> B -> C LIFO election, SNOOZED retains FG (isRingingEligible=false), reverse promotion C -> B -> A on COMPLETED
    @Test
    fun LB01_lifoElectionAndReverseOrderPromotionNeverTerminatesPreemptedSessions() = runBlocking {
        val sA = admit(sampleAlarm(1001L), triggerMs = baseNowMs)
        val e1 = activeBridge.electForegroundOwner(baseNowMs, baseElapsedMs, baseBootCount)
            as LifoForegroundElectionResult.ForegroundOwner
        assertEquals(sA.sessionId, e1.session.sessionId)
        assertTrue(e1.isRingingEligible)
        assertTrue(activeBridge.isOwnerLeaseCurrent(e1.ownerLease))

        val sB = admit(sampleAlarm(1002L), triggerMs = baseNowMs + 10_000L)
        val e2 = activeBridge.electForegroundOwner(baseNowMs + 10_000L, baseElapsedMs + 10_000L, baseBootCount)
            as LifoForegroundElectionResult.ForegroundOwner
        assertEquals(sB.sessionId, e2.session.sessionId)
        assertTrue(e2.isRingingEligible)
        assertFalse("Preempted A's owner lease must become stale", activeBridge.isOwnerLeaseCurrent(e1.ownerLease))
        assertTrue(activeBridge.isOwnerLeaseCurrent(e2.ownerLease))
        assertEquals(AlarmSessionState.FIRING.name, repository.getSessionById(sA.sessionId)?.sessionState)

        val sC = admit(sampleAlarm(1003L), triggerMs = baseNowMs + 20_000L)
        val e3 = activeBridge.electForegroundOwner(baseNowMs + 20_000L, baseElapsedMs + 20_000L, baseBootCount)
            as LifoForegroundElectionResult.ForegroundOwner
        assertEquals(sC.sessionId, e3.session.sessionId)
        assertTrue(e3.isRingingEligible)
        assertFalse(activeBridge.isOwnerLeaseCurrent(e2.ownerLease))
        assertTrue(sA.creationSequence < sB.creationSequence && sB.creationSequence < sC.creationSequence)

        // All 3 remain FIRING in Room (max 1 Logical FG = C)
        val allActive = repository.getActiveSessions()
        assertEquals(3, allActive.size)
        assertTrue(allActive.all { it.sessionState == AlarmSessionState.FIRING.name })

        // Finish C -> reverse promote B
        val stopC = activeBridge.onStop(
            BridgeTerminalRequest(
                sessionId = sC.sessionId,
                expectedVersion = sC.sessionVersion,
                expectedState = sC.sessionState,
                expectedAdmissionKey = sC.admissionKey,
                expectedGeneration = sC.generation,
                expectedRevision = sC.revision,
                nowWallClockMs = baseNowMs + 30_000L,
                elapsedRealtimeMs = baseElapsedMs + 30_000L,
                bootCount = baseBootCount,
                expectedOwnerLease = e3.ownerLease
            )
        ) as SessionBridgeOutcome.CanonicalResult
        assertTrue(stopC.outcome is SessionTransitionOutcome.Success)
        assertFalse("Completed C lease invalidated immediately", activeBridge.isOwnerLeaseCurrent(e3.ownerLease))

        val eAfterC = activeBridge.electForegroundOwner(baseNowMs + 30_000L, baseElapsedMs + 30_000L, baseBootCount)
            as LifoForegroundElectionResult.ForegroundOwner
        assertEquals(sB.sessionId, eAfterC.session.sessionId)
        assertTrue(eAfterC.isRingingEligible)
        assertTrue(eAfterC.ownerLease.ownerEpoch > e3.ownerLease.ownerEpoch)

        // Snooze B -> F27: B stays Logical FG in SNOOZED (isRingingEligible = false), A MUST NOT promote yet!
        val snoozeTargetB = baseNowMs + 340_000L
        val (snoozedB, tokenB) = snoozeWithWitness(
            session = sB,
            nowMs = baseNowMs + 40_000L,
            elapsedMs = baseElapsedMs + 40_000L,
            snoozeTargetMs = snoozeTargetB,
            expectedOwnerLease = eAfterC.ownerLease
        )
        assertFalse(activeBridge.isOwnerLeaseCurrent(eAfterC.ownerLease))

        val eWhileBSnoozed = activeBridge.electForegroundOwner(baseNowMs + 40_000L, baseElapsedMs + 40_000L, baseBootCount)
            as LifoForegroundElectionResult.ForegroundOwner
        assertEquals("F27: SNOOZED B must retain Logical FG", snoozedB.sessionId, eWhileBSnoozed.session.sessionId)
        assertEquals(AlarmSessionState.SNOOZED.name, eWhileBSnoozed.session.sessionState)
        assertFalse("F27: SNOOZED FG must NOT be ringing-eligible", eWhileBSnoozed.isRingingEligible)
        assertEquals(AlarmSessionState.FIRING.name, repository.getSessionById(sA.sessionId)?.sessionState)

        // Refire B -> B resumes FIRING (isRingingEligible = true), then Stop B (COMPLETED) -> promotes A!
        val refireB = ((activeBridge.onSnoozeRefire(
            BridgeSnoozeRefireRequest(
                alarmId = snoozedB.alarmId,
                scheduledAtEpochMs = snoozeTargetB,
                expectedGeneration = snoozedB.generation,
                expectedRevision = snoozedB.revision,
                expectedVersion = snoozedB.sessionVersion,
                expectedSessionId = snoozedB.sessionId,
                nowWallClockMs = snoozeTargetB,
                elapsedRealtimeMs = baseElapsedMs + 340_000L,
                bootCount = baseBootCount,
                incomingIssueToken = tokenB
            )
        ) as SessionBridgeOutcome.CanonicalResult).outcome as SessionTransitionOutcome.Success).session
        val eRefiredB = activeBridge.electForegroundOwner(snoozeTargetB, baseElapsedMs + 340_000L, baseBootCount)
            as LifoForegroundElectionResult.ForegroundOwner
        assertEquals(refireB.sessionId, eRefiredB.session.sessionId)
        assertTrue(eRefiredB.isRingingEligible)

        val stopB = activeBridge.onStop(
            BridgeTerminalRequest(
                sessionId = refireB.sessionId,
                expectedVersion = refireB.sessionVersion,
                expectedState = refireB.sessionState,
                expectedAdmissionKey = refireB.admissionKey,
                expectedGeneration = refireB.generation,
                expectedRevision = refireB.revision,
                nowWallClockMs = snoozeTargetB + 5_000L,
                elapsedRealtimeMs = baseElapsedMs + 345_000L,
                bootCount = baseBootCount,
                expectedOwnerLease = eRefiredB.ownerLease
            )
        ) as SessionBridgeOutcome.CanonicalResult
        assertTrue(stopB.outcome is SessionTransitionOutcome.Success)

        val eAfterBCompleted = activeBridge.electForegroundOwner(snoozeTargetB + 5_000L, baseElapsedMs + 345_000L, baseBootCount)
            as LifoForegroundElectionResult.ForegroundOwner
        assertEquals(sA.sessionId, eAfterBCompleted.session.sessionId)
        assertEquals(sA.creationSequence, eAfterBCompleted.session.creationSequence)
        assertTrue(eAfterBCompleted.isRingingEligible)
        // Old pre-preemption lease e1 stays stale even after A re-promotes!
        assertFalse("Pre-preemption lease for A must remain stale after re-promotion", activeBridge.isOwnerLeaseCurrent(e1.ownerLease))
        assertTrue(activeBridge.isOwnerLeaseCurrent(eAfterBCompleted.ownerLease))

        // Finish A -> NoForegroundOwner
        val stopA = activeBridge.onStop(
            BridgeTerminalRequest(
                sessionId = sA.sessionId,
                expectedVersion = sA.sessionVersion,
                expectedState = sA.sessionState,
                expectedAdmissionKey = sA.admissionKey,
                expectedGeneration = sA.generation,
                expectedRevision = sA.revision,
                nowWallClockMs = snoozeTargetB + 10_000L,
                elapsedRealtimeMs = baseElapsedMs + 350_000L,
                bootCount = baseBootCount,
                expectedOwnerLease = eAfterBCompleted.ownerLease
            )
        ) as SessionBridgeOutcome.CanonicalResult
        assertTrue(stopA.outcome is SessionTransitionOutcome.Success)
        val eEmpty = activeBridge.electForegroundOwner(snoozeTargetB + 10_000L, baseElapsedMs + 350_000L, baseBootCount)
        assertEquals(LifoForegroundElectionResult.NoForegroundOwner, eEmpty)
        assertFalse(activeBridge.isOwnerLeaseCurrent(eAfterBCompleted.ownerLease))
    }

    // L-B02: Concurrent admission across different alarmIds serialized atomically with unique sequence & deterministic FG
    @Test
    fun LB02_concurrentCrossAlarmAdmissionsAreAtomicallySerializedWithUniqueSequenceAndSingleFg() = runBlocking {
        val alarmIds = (2001L..2008L).toList()
        alarmIds.forEach { db.alarmDao().insert(sampleAlarm(it)) }
        val outcomes = alarmIds.mapIndexed { idx, id ->
            async(Dispatchers.Default) {
                activeBridge.onStart(
                    BridgeStartRequest(
                        alarm = sampleAlarm(id),
                        settings = AppSettings(autoSilenceMinutes = 10),
                        effectiveNormalAutoSilenceMinutes = 10,
                        fireId = "fire_${id}_concurrent",
                        canonicalBaseTriggerMs = baseNowMs + idx * 1_000L,
                        scheduledTargetEpochMs = baseNowMs + idx * 1_000L,
                        nowWallClockMs = baseNowMs + idx * 1_000L,
                        elapsedRealtimeMs = baseElapsedMs + idx * 1_000L,
                        bootCount = baseBootCount
                    )
                )
            }
        }.awaitAll()

        val sessions = outcomes.map {
            ((it as SessionBridgeOutcome.CanonicalResult).outcome as SessionTransitionOutcome.Success).session
        }
        assertEquals(8, sessions.size)
        assertEquals("All creationSequence values must be strictly unique", 8, sessions.map { it.creationSequence }.toSet().size)
        val maxSeqSession = sessions.maxBy { it.creationSequence }

        val election = activeBridge.electForegroundOwner(baseNowMs + 10_000L, baseElapsedMs + 10_000L, baseBootCount)
            as LifoForegroundElectionResult.ForegroundOwner
        assertEquals(maxSeqSession.sessionId, election.session.sessionId)
        assertEquals(8, repository.getActiveSessions().count { it.sessionState == AlarmSessionState.FIRING.name })
    }

    // L-B03: Background SnoozeRefire & WakeCheckTimeout only update Room logically and preserve higher FG
    @Test
    fun LB03_backgroundRefireAndWakeCheckTimeoutUpdateLogicalStateWithoutStealingForeground() = runBlocking {
        // Admit A (seq=1) -> Snooze A
        val sA = admit(sampleAlarm(3001L), triggerMs = baseNowMs)
        val snoozeTargetA = baseNowMs + 300_000L
        val (snoozeA, tokenA) = snoozeWithWitness(
            session = sA,
            nowMs = baseNowMs + 5_000L,
            elapsedMs = baseElapsedMs + 5_000L,
            snoozeTargetMs = snoozeTargetA
        )

        // Admit B (wakeConfirmEnabled=true, seq=2) -> Stop B -> WAKE_CHECK_WAITING -> Activate -> WAKE_CHECK_ACTIVE
        val sB = admit(sampleAlarm(3002L, wakeConfirmEnabled = true), triggerMs = baseNowMs + 10_000L)
        val wcWaitB = ((activeBridge.onStop(
            BridgeTerminalRequest(
                sessionId = sB.sessionId,
                expectedVersion = sB.sessionVersion,
                expectedState = sB.sessionState,
                expectedAdmissionKey = sB.admissionKey,
                expectedGeneration = sB.generation,
                expectedRevision = sB.revision,
                nowWallClockMs = baseNowMs + 15_000L,
                elapsedRealtimeMs = baseElapsedMs + 15_000L,
                bootCount = baseBootCount
            )
        ) as SessionBridgeOutcome.CanonicalResult).outcome as SessionTransitionOutcome.Success).session
        assertEquals(AlarmSessionState.WAKE_CHECK_WAITING.name, wcWaitB.sessionState)
        val wcActivateTime = wcWaitB.refireEpochMs + 1_000L
        val wcActiveB = ((activeBridge.onActivateWakeCheck(
            BridgeTerminalRequest(
                sessionId = wcWaitB.sessionId,
                expectedVersion = wcWaitB.sessionVersion,
                expectedState = wcWaitB.sessionState,
                expectedAdmissionKey = wcWaitB.admissionKey,
                expectedGeneration = wcWaitB.generation,
                expectedRevision = wcWaitB.revision,
                nowWallClockMs = wcActivateTime,
                elapsedRealtimeMs = baseElapsedMs + (wcActivateTime - baseNowMs),
                bootCount = baseBootCount
            )
        ) as SessionBridgeOutcome.CanonicalResult).outcome as SessionTransitionOutcome.Success).session
        assertEquals(AlarmSessionState.WAKE_CHECK_ACTIVE.name, wcActiveB.sessionState)

        // Admit C (seq=3) -> C owns FG
        val cTrigger = wcActivateTime + 5_000L
        val sC = admit(sampleAlarm(3003L), triggerMs = cTrigger, elapsedMs = baseElapsedMs + (cTrigger - baseNowMs))
        val eC = activeBridge.electForegroundOwner(cTrigger, baseElapsedMs + (cTrigger - baseNowMs), baseBootCount)
            as LifoForegroundElectionResult.ForegroundOwner
        assertEquals(sC.sessionId, eC.session.sessionId)

        // Background SnoozeRefire of A (seq=1) -> A becomes FIRING in DB, C remains FG undisturbed!
        val aRefireTime = cTrigger + 10_000L
        val refireA = ((activeBridge.onSnoozeRefire(
            BridgeSnoozeRefireRequest(
                alarmId = 3001L,
                scheduledAtEpochMs = snoozeTargetA,
                expectedGeneration = snoozeA.generation,
                expectedRevision = snoozeA.revision,
                expectedVersion = snoozeA.sessionVersion,
                expectedSessionId = snoozeA.sessionId,
                nowWallClockMs = aRefireTime,
                elapsedRealtimeMs = baseElapsedMs + (aRefireTime - baseNowMs),
                bootCount = baseBootCount,
                incomingIssueToken = tokenA
            )
        ) as SessionBridgeOutcome.CanonicalResult).outcome as SessionTransitionOutcome.Success).session
        assertEquals(AlarmSessionState.FIRING.name, refireA.sessionState)
        assertEquals(sA.creationSequence, refireA.creationSequence)

        val eAfterARefire = activeBridge.electForegroundOwner(aRefireTime, baseElapsedMs + (aRefireTime - baseNowMs), baseBootCount)
            as LifoForegroundElectionResult.ForegroundOwner
        assertEquals(sC.sessionId, eAfterARefire.session.sessionId)
        assertEquals("C's owner lease must stay intact on background refire", eC.ownerLease, eAfterARefire.ownerLease)

        // Background WakeCheckTimeout of B (seq=2) -> B becomes FIRING in DB, C STILL remains FG!
        val wcTimeoutTime = wcActivateTime + 305_000L
        val wcTimeoutB = ((activeBridge.onWakeCheckTimeout(
            BridgeTerminalRequest(
                sessionId = wcActiveB.sessionId,
                expectedVersion = wcActiveB.sessionVersion,
                expectedState = wcActiveB.sessionState,
                expectedAdmissionKey = wcActiveB.admissionKey,
                expectedGeneration = wcActiveB.generation,
                expectedRevision = wcActiveB.revision,
                nowWallClockMs = wcTimeoutTime,
                elapsedRealtimeMs = baseElapsedMs + (wcTimeoutTime - baseNowMs),
                bootCount = baseBootCount
            )
        ) as SessionBridgeOutcome.CanonicalResult).outcome as SessionTransitionOutcome.Success).session
        assertEquals(AlarmSessionState.FIRING.name, wcTimeoutB.sessionState)
        assertEquals(sB.creationSequence, wcTimeoutB.creationSequence)

        val eAfterBTimeout = activeBridge.electForegroundOwner(wcTimeoutTime, baseElapsedMs + (wcTimeoutTime - baseNowMs), baseBootCount)
            as LifoForegroundElectionResult.ForegroundOwner
        assertEquals(sC.sessionId, eAfterBTimeout.session.sessionId)
        assertEquals(eC.ownerLease, eAfterBTimeout.ownerLease)

        // Stop C -> B (seq=2) promotes before A (seq=1)! Stop B -> A (seq=1) promotes!
        activeBridge.onStop(
            BridgeTerminalRequest(
                sessionId = sC.sessionId,
                expectedVersion = sC.sessionVersion,
                expectedState = sC.sessionState,
                expectedAdmissionKey = sC.admissionKey,
                expectedGeneration = sC.generation,
                expectedRevision = sC.revision,
                nowWallClockMs = wcTimeoutTime + 1_000L,
                elapsedRealtimeMs = baseElapsedMs + (wcTimeoutTime - baseNowMs) + 1_000L,
                bootCount = baseBootCount,
                expectedOwnerLease = eC.ownerLease
            )
        )
        val ePromoteB = activeBridge.electForegroundOwner(wcTimeoutTime + 1_000L, baseElapsedMs + (wcTimeoutTime - baseNowMs) + 1_000L, baseBootCount)
            as LifoForegroundElectionResult.ForegroundOwner
        assertEquals(sB.sessionId, ePromoteB.session.sessionId)

        // Stop B (wakeConfirmEnabled=true) -> B enters WAKE_CHECK_WAITING and retains Logical FG under F27!
        val stopBRes = ((activeBridge.onStop(
            BridgeTerminalRequest(
                sessionId = wcTimeoutB.sessionId,
                expectedVersion = wcTimeoutB.sessionVersion,
                expectedState = wcTimeoutB.sessionState,
                expectedAdmissionKey = wcTimeoutB.admissionKey,
                expectedGeneration = wcTimeoutB.generation,
                expectedRevision = wcTimeoutB.revision,
                nowWallClockMs = wcTimeoutTime + 2_000L,
                elapsedRealtimeMs = baseElapsedMs + (wcTimeoutTime - baseNowMs) + 2_000L,
                bootCount = baseBootCount,
                expectedOwnerLease = ePromoteB.ownerLease
            )
        ) as SessionBridgeOutcome.CanonicalResult).outcome as SessionTransitionOutcome.Success).session
        assertEquals(AlarmSessionState.WAKE_CHECK_WAITING.name, stopBRes.sessionState)
        val eWhileBWaitingAgain = activeBridge.electForegroundOwner(
            wcTimeoutTime + 2_000L,
            baseElapsedMs + (wcTimeoutTime - baseNowMs) + 2_000L,
            baseBootCount
        ) as LifoForegroundElectionResult.ForegroundOwner
        assertEquals("F27: WAKE_CHECK_WAITING B retains FG before WakeCheckPassed", sB.sessionId, eWhileBWaitingAgain.session.sessionId)
        assertFalse(eWhileBWaitingAgain.isRingingEligible)

        // Activate & pass wake check on B -> B reaches COMPLETED -> A (seq=1) now promotes!
        val bActivate2Time = stopBRes.refireEpochMs + 1_000L
        val bActive2 = ((activeBridge.onActivateWakeCheck(
            BridgeTerminalRequest(
                sessionId = stopBRes.sessionId,
                expectedVersion = stopBRes.sessionVersion,
                expectedState = stopBRes.sessionState,
                expectedAdmissionKey = stopBRes.admissionKey,
                expectedGeneration = stopBRes.generation,
                expectedRevision = stopBRes.revision,
                nowWallClockMs = bActivate2Time,
                elapsedRealtimeMs = baseElapsedMs + (bActivate2Time - baseNowMs),
                bootCount = baseBootCount
            )
        ) as SessionBridgeOutcome.CanonicalResult).outcome as SessionTransitionOutcome.Success).session
        val eWhileBActive2 = activeBridge.electForegroundOwner(
            bActivate2Time,
            baseElapsedMs + (bActivate2Time - baseNowMs),
            baseBootCount
        ) as LifoForegroundElectionResult.ForegroundOwner
        val passBRes = activeBridge.onWakeCheckPassed(
            BridgeTerminalRequest(
                sessionId = bActive2.sessionId,
                expectedVersion = bActive2.sessionVersion,
                expectedState = bActive2.sessionState,
                expectedAdmissionKey = bActive2.admissionKey,
                expectedGeneration = bActive2.generation,
                expectedRevision = bActive2.revision,
                nowWallClockMs = bActivate2Time + 5_000L,
                elapsedRealtimeMs = baseElapsedMs + (bActivate2Time - baseNowMs) + 5_000L,
                bootCount = baseBootCount,
                expectedOwnerLease = eWhileBActive2.ownerLease
            )
        ) as SessionBridgeOutcome.CanonicalResult
        assertTrue(passBRes.outcome is SessionTransitionOutcome.Success)

        val ePromoteA = activeBridge.electForegroundOwner(
            bActivate2Time + 5_000L,
            baseElapsedMs + (bActivate2Time - baseNowMs) + 5_000L,
            baseBootCount
        ) as LifoForegroundElectionResult.ForegroundOwner
        assertEquals(sA.sessionId, ePromoteA.session.sessionId)
        assertTrue(ePromoteA.isRingingEligible)
    }

    // L-B04: Duplicate admission rejected without altering FG or sequence; 5h Absolute Timeout & KNO-40 delegation preserved
    @Test
    fun LB04_duplicateAdmissionAndAbsoluteTimeoutBudgetAndKno40Delegation() = runBlocking {
        val alarmA = sampleAlarm(4001L)
        val alarmB = sampleAlarm(4002L)
        val sA = admit(alarmA, triggerMs = baseNowMs)
        val sB = admit(alarmB, triggerMs = baseNowMs + 100_000L)

        // Duplicate admission of background A & FG B
        val dupA = activeBridge.onStart(
            BridgeStartRequest(
                alarm = alarmA,
                settings = AppSettings(autoSilenceMinutes = 10),
                effectiveNormalAutoSilenceMinutes = 10,
                fireId = "fire_dup_a",
                canonicalBaseTriggerMs = baseNowMs,
                scheduledTargetEpochMs = baseNowMs,
                nowWallClockMs = baseNowMs + 120_000L,
                elapsedRealtimeMs = baseElapsedMs + 120_000L,
                bootCount = baseBootCount
            )
        )
        assertTrue(dupA is SessionBridgeOutcome.DuplicateOccurrenceExisting)
        assertEquals(2, countTableRows("alarm_sessions"))

        // Premature Auto-end timeout at 2 min fails closed via KNO-40 FG accounting (10m budget)
        val preAutoEndElection = activeBridge.electForegroundOwner(
            baseNowMs + 120_000L,
            baseElapsedMs + 120_000L,
            baseBootCount
        ) as LifoForegroundElectionResult.ForegroundOwner
        val autoEndOutcome = activeBridge.onAutoEndTimeout(
            BridgeTerminalRequest(
                sessionId = preAutoEndElection.session.sessionId,
                expectedVersion = preAutoEndElection.session.sessionVersion,
                expectedState = preAutoEndElection.session.sessionState,
                expectedAdmissionKey = preAutoEndElection.session.admissionKey,
                expectedGeneration = preAutoEndElection.session.generation,
                expectedRevision = preAutoEndElection.session.revision,
                nowWallClockMs = baseNowMs + 120_000L,
                elapsedRealtimeMs = baseElapsedMs + 120_000L,
                bootCount = baseBootCount,
                expectedOwnerLease = preAutoEndElection.ownerLease
            )
        ) as SessionBridgeOutcome.CanonicalResult
        assertEquals(
            SessionTransitionOutcome.StaleEventRejected(sB.sessionId, "PREMATURE_AUTO_END"),
            autoEndOutcome.outcome
        )

        // Force A's deadline still valid while B's deadline is expired (< now)
        val fiveHoursMs = 5L * 3600L * 1000L
        val checkWall = sA.absoluteDeadlineEpochMs - 60_000L
        val checkElapsed = sA.createdElapsedRealtimeMs + (fiveHoursMs - 60_000L)
        db.openHelper.writableDatabase.execSQL(
            "UPDATE alarm_sessions SET absoluteDeadlineEpochMs = ? WHERE sessionId = ?",
            arrayOf(checkWall, sB.sessionId)
        )
        val electionAfterBExpired = activeBridge.electForegroundOwner(checkWall, checkElapsed, baseBootCount)
            as LifoForegroundElectionResult.ForegroundOwner
        assertEquals(sA.sessionId, electionAfterBExpired.session.sessionId)
        val bAfter = repository.getSessionById(sB.sessionId)!!
        assertEquals(AlarmSessionState.COMPLETED.name, bAfter.sessionState)
        assertEquals("ABSOLUTE_TIMEOUT", bAfter.terminalReason)

        // When A also crosses 5h budget -> NoForegroundOwner, never extended
        val past5hWall = sA.absoluteDeadlineEpochMs + 1_000L
        val past5hElapsed = sA.createdElapsedRealtimeMs + fiveHoursMs + 1_000L
        val expiredElection = activeBridge.electForegroundOwner(past5hWall, past5hElapsed, baseBootCount)
        assertEquals(LifoForegroundElectionResult.NoForegroundOwner, expiredElection)
        val aAfter = repository.getSessionById(sA.sessionId)!!
        assertEquals(AlarmSessionState.COMPLETED.name, aAfter.sessionState)
        assertEquals("ABSOLUTE_TIMEOUT", aAfter.terminalReason)
    }

    // L-B05 (F28): Unknown / Quarantine / Corrupt / Clock Glitch / Backward Boot block lower session; Forward Reboot preserves OD5 CROSS_BOOT_UNCERTAIN_TIME
    @Test
    fun LB05_unknownOrQuarantineNeverGrantsOutputAuthorityAndForwardRebootUsesOd5() = runBlocking {
        val sA = admit(sampleAlarm(5001L), triggerMs = baseNowMs)
        val sB = admit(sampleAlarm(5002L), triggerMs = baseNowMs + 10_000L)

        // 1. Unknown/Quarantine sessionState on upper session blocks lower A
        db.openHelper.writableDatabase.execSQL(
            "UPDATE alarm_sessions SET sessionState = 'QUARANTINE' WHERE sessionId = ?",
            arrayOf(sB.sessionId)
        )
        val blockedQuarantine = activeBridge.electForegroundOwner(
            baseNowMs + 20_000L,
            baseElapsedMs + 20_000L,
            baseBootCount
        )
        assertTrue(
            "Quarantined upper B MUST block lower A from receiving output, got $blockedQuarantine",
            blockedQuarantine is LifoForegroundElectionResult.BlockedByUnknownOrQuarantine
        )
        assertNull(activeBridge.currentOwnerLeaseOrNull())

        // Restore B -> corrupt snapshot JSON -> MUST fail closed
        db.openHelper.writableDatabase.execSQL(
            "UPDATE alarm_sessions SET sessionState = 'FIRING', configurationSnapshotJson = '{corrupt' WHERE sessionId = ?",
            arrayOf(sB.sessionId)
        )
        val blockedCorrupt = activeBridge.electForegroundOwner(
            baseNowMs + 20_000L,
            baseElapsedMs + 20_000L,
            baseBootCount
        )
        assertTrue(blockedCorrupt is LifoForegroundElectionResult.BlockedByUnknownOrQuarantine)

        // Restore valid snapshot -> wall-clock backward jump / monotonic glitch / backward boot -> MUST fail closed
        db.openHelper.writableDatabase.execSQL(
            "UPDATE alarm_sessions SET configurationSnapshotJson = ? WHERE sessionId = ?",
            arrayOf(sB.configurationSnapshotJson, sB.sessionId)
        )
        val blockedWallJump = activeBridge.electForegroundOwner(
            baseNowMs + 5_000L, // before sB.createdAtEpochMs (baseNowMs + 10_000)
            baseElapsedMs + 20_000L,
            baseBootCount
        )
        assertTrue(blockedWallJump is LifoForegroundElectionResult.BlockedByUnknownOrQuarantine)

        val blockedBootMismatch = activeBridge.electForegroundOwner(
            baseNowMs + 20_000L,
            baseElapsedMs + 20_000L,
            baseBootCount - 1L // Backward boot counter MUST fail closed without electing lower A
        )
        assertTrue(blockedBootMismatch is LifoForegroundElectionResult.BlockedByUnknownOrQuarantine)

        val blockedExternalGate = activeBridge.electForegroundOwner(
            baseNowMs + 20_000L,
            baseElapsedMs + 20_000L,
            baseBootCount,
            externalOutputUnknownReason = "GATE_STORAGE_UNVERIFIABLE"
        )
        assertTrue(blockedExternalGate is LifoForegroundElectionResult.BlockedByUnknownOrQuarantine)

        // Ensure A was NEVER erroneously terminated or mutated while upper was blocked
        assertEquals(AlarmSessionState.FIRING.name, repository.getSessionById(sA.sessionId)?.sessionState)
        assertNotEquals(AlarmSessionState.COMPLETED.name, repository.getSessionById(sB.sessionId)?.sessionState)

        // Forward reboot (bootCount > pre-reboot sessions) completes pre-reboot sessions as OD5 CROSS_BOOT_UNCERTAIN_TIME
        val forwardRebootElection = activeBridge.electForegroundOwner(
            baseNowMs + 20_000L,
            baseElapsedMs + 20_000L,
            baseBootCount + 1L
        )
        assertEquals(LifoForegroundElectionResult.NoForegroundOwner, forwardRebootElection)
        assertEquals("CROSS_BOOT_UNCERTAIN_TIME", repository.getSessionById(sA.sessionId)?.terminalReason)
        assertEquals("CROSS_BOOT_UNCERTAIN_TIME", repository.getSessionById(sB.sessionId)?.terminalReason)
    }

    // L-B06: Production OFF returns InactiveBridge with zero DB reads/writes
    @Test
    fun LB06_productionOffReturnsInactiveBridgeWithZeroMutations() = runBlocking {
        admit(sampleAlarm(6001L), triggerMs = baseNowMs)
        val rowsBefore = countTableRows("alarm_sessions")

        val election = inactiveBridge.electForegroundOwner(baseNowMs, baseElapsedMs, baseBootCount)
        assertEquals(LifoForegroundElectionResult.InactiveBridge, election)
        assertFalse(inactiveBridge.isOwnerLeaseCurrent(null))
        assertEquals(rowsBefore, countTableRows("alarm_sessions"))
    }

    // F27: All 4 active states hold Logical FG (with isRingingEligible separated); background refire under SNOOZED keeps FG
    @Test
    fun F27_allFourActiveStatesHoldLogicalForegroundAndBackgroundRefireStaysLogicalOnly() = runBlocking {
        val sA = admit(sampleAlarm(7001L), triggerMs = baseNowMs)
        val snoozeTargetA = baseNowMs + 200_000L
        val (snoozedA, tokenA) = snoozeWithWitness(sA, baseNowMs + 2_000L, baseElapsedMs + 2_000L, snoozeTargetA)

        // 1. B in WAKE_CHECK_WAITING retains FG over A (FIRING after refire)
        val sB = admit(sampleAlarm(7002L, wakeConfirmEnabled = true), triggerMs = baseNowMs + 10_000L)
        val wcWaitB = ((activeBridge.onStop(
            BridgeTerminalRequest(
                sessionId = sB.sessionId,
                expectedVersion = sB.sessionVersion,
                expectedState = sB.sessionState,
                expectedAdmissionKey = sB.admissionKey,
                expectedGeneration = sB.generation,
                expectedRevision = sB.revision,
                nowWallClockMs = baseNowMs + 15_000L,
                elapsedRealtimeMs = baseElapsedMs + 15_000L,
                bootCount = baseBootCount
            )
        ) as SessionBridgeOutcome.CanonicalResult).outcome as SessionTransitionOutcome.Success).session
        assertEquals(AlarmSessionState.WAKE_CHECK_WAITING.name, wcWaitB.sessionState)

        // Background SnoozeRefire of A while B is WAKE_CHECK_WAITING
        val refireTime = snoozeTargetA + 1_000L
        val refiredA = ((activeBridge.onSnoozeRefire(
            BridgeSnoozeRefireRequest(
                alarmId = snoozedA.alarmId,
                scheduledAtEpochMs = snoozeTargetA,
                expectedGeneration = snoozedA.generation,
                expectedRevision = snoozedA.revision,
                expectedVersion = snoozedA.sessionVersion,
                expectedSessionId = snoozedA.sessionId,
                nowWallClockMs = refireTime,
                elapsedRealtimeMs = baseElapsedMs + (refireTime - baseNowMs),
                bootCount = baseBootCount,
                incomingIssueToken = tokenA
            )
        ) as SessionBridgeOutcome.CanonicalResult).outcome as SessionTransitionOutcome.Success).session
        assertEquals(AlarmSessionState.FIRING.name, refiredA.sessionState)

        val eWhileBWaiting = activeBridge.electForegroundOwner(
            refireTime,
            baseElapsedMs + (refireTime - baseNowMs),
            baseBootCount
        ) as LifoForegroundElectionResult.ForegroundOwner
        assertEquals(wcWaitB.sessionId, eWhileBWaiting.session.sessionId)
        assertEquals(AlarmSessionState.WAKE_CHECK_WAITING.name, eWhileBWaiting.session.sessionState)
        assertFalse(eWhileBWaiting.isRingingEligible)

        // 2. B in WAKE_CHECK_ACTIVE also retains FG (isRingingEligible=false)
        val wcActivateTime = wcWaitB.refireEpochMs + 1_000L
        val wcActiveB = ((activeBridge.onActivateWakeCheck(
            BridgeTerminalRequest(
                sessionId = wcWaitB.sessionId,
                expectedVersion = wcWaitB.sessionVersion,
                expectedState = wcWaitB.sessionState,
                expectedAdmissionKey = wcWaitB.admissionKey,
                expectedGeneration = wcWaitB.generation,
                expectedRevision = wcWaitB.revision,
                nowWallClockMs = wcActivateTime,
                elapsedRealtimeMs = baseElapsedMs + (wcActivateTime - baseNowMs),
                bootCount = baseBootCount
            )
        ) as SessionBridgeOutcome.CanonicalResult).outcome as SessionTransitionOutcome.Success).session
        val eWhileBActive = activeBridge.electForegroundOwner(
            wcActivateTime,
            baseElapsedMs + (wcActivateTime - baseNowMs),
            baseBootCount
        ) as LifoForegroundElectionResult.ForegroundOwner
        assertEquals(wcActiveB.sessionId, eWhileBActive.session.sessionId)
        assertEquals(AlarmSessionState.WAKE_CHECK_ACTIVE.name, eWhileBActive.session.sessionState)
        assertFalse(eWhileBActive.isRingingEligible)

        // 3. B completes via WakeCheckPassed -> A (FIRING) now promotes with isRingingEligible = true!
        val passOutcome = activeBridge.onWakeCheckPassed(
            BridgeTerminalRequest(
                sessionId = wcActiveB.sessionId,
                expectedVersion = wcActiveB.sessionVersion,
                expectedState = wcActiveB.sessionState,
                expectedAdmissionKey = wcActiveB.admissionKey,
                expectedGeneration = wcActiveB.generation,
                expectedRevision = wcActiveB.revision,
                nowWallClockMs = wcActivateTime + 5_000L,
                elapsedRealtimeMs = baseElapsedMs + (wcActivateTime - baseNowMs) + 5_000L,
                bootCount = baseBootCount,
                expectedOwnerLease = eWhileBActive.ownerLease
            )
        ) as SessionBridgeOutcome.CanonicalResult
        assertTrue(passOutcome.outcome is SessionTransitionOutcome.Success)

        val ePromotedA = activeBridge.electForegroundOwner(
            wcActivateTime + 5_000L,
            baseElapsedMs + (wcActivateTime - baseNowMs) + 5_000L,
            baseBootCount
        ) as LifoForegroundElectionResult.ForegroundOwner
        assertEquals(refiredA.sessionId, ePromotedA.session.sessionId)
        assertTrue(ePromotedA.isRingingEligible)
    }

    // F28: R06 precedes deadline expiry; OD5 forward reboot across all 4 active states; same-boot 5h -> ABSOLUTE_TIMEOUT across all 4 states
    @Test
    fun F28_r06PrecedesDeadlineAndOd5ForwardRebootVsSameBoot5hAcrossAllActiveStates() = runBlocking {
        // 1. R06 corrupt/missing snooze witness on B past 5h deadline MUST return Quarantine (BlockedByUnknownOrQuarantine) BEFORE deadline expiry!
        val sA = admit(sampleAlarm(8001L), triggerMs = baseNowMs)
        val sB = admit(sampleAlarm(8002L), triggerMs = baseNowMs + 5_000L)
        val snoozeTargetB = baseNowMs + 300_000L
        val (snoozedB, tokenB) = snoozeWithWitness(sB, baseNowMs + 10_000L, baseElapsedMs + 10_000L, snoozeTargetB)
        // Corrupt witness by removing IssuedOccurrence row
        db.openHelper.writableDatabase.execSQL("DELETE FROM issued_occurrences WHERE issueToken = ?", arrayOf(tokenB))

        val fiveHoursMs = 5L * 3600L * 1000L
        val past5hWall = sB.absoluteDeadlineEpochMs + 10_000L
        val past5hElapsed = sB.createdElapsedRealtimeMs + fiveHoursMs + 10_000L
        val r06OverDeadline = activeBridge.electForegroundOwner(past5hWall, past5hElapsed, baseBootCount)
        assertTrue("R06 must Quarantine BEFORE same-boot 5h expiry, got $r06OverDeadline", r06OverDeadline is LifoForegroundElectionResult.BlockedByUnknownOrQuarantine)
        assertEquals(AlarmSessionState.SNOOZED.name, repository.getSessionById(snoozedB.sessionId)?.sessionState)
        assertEquals(AlarmSessionState.FIRING.name, repository.getSessionById(sA.sessionId)?.sessionState)

        // Also R06 Quarantine precedes forward reboot!
        val r06OverReboot = activeBridge.electForegroundOwner(baseNowMs + 20_000L, baseElapsedMs + 20_000L, baseBootCount + 1L)
        assertTrue("R06 must Quarantine BEFORE OD5 forward reboot, got $r06OverReboot", r06OverReboot is LifoForegroundElectionResult.BlockedByUnknownOrQuarantine)
        assertEquals(AlarmSessionState.SNOOZED.name, repository.getSessionById(snoozedB.sessionId)?.sessionState)

        // Restore valid witness on B -> now forward reboot transitions BOTH SNOOZED B and FIRING A to CROSS_BOOT_UNCERTAIN_TIME
        seedSnoozeWitness(snoozedB, snoozeTargetB, tokenB, nowMs = baseNowMs + 10_000L)
        val od5Election = activeBridge.electForegroundOwner(baseNowMs + 20_000L, baseElapsedMs + 20_000L, baseBootCount + 1L)
        assertEquals(LifoForegroundElectionResult.NoForegroundOwner, od5Election)
        assertEquals("CROSS_BOOT_UNCERTAIN_TIME", repository.getSessionById(snoozedB.sessionId)?.terminalReason)
        assertEquals("CROSS_BOOT_UNCERTAIN_TIME", repository.getSessionById(sA.sessionId)?.terminalReason)

        // 2. Verify WAKE_CHECK_WAITING & WAKE_CHECK_ACTIVE: forward reboot -> CROSS_BOOT_UNCERTAIN_TIME; same-boot 5h -> ABSOLUTE_TIMEOUT
        val tBase2 = baseNowMs + 1_000_000L
        val sC = admit(sampleAlarm(8003L, wakeConfirmEnabled = true), triggerMs = tBase2, elapsedMs = baseElapsedMs + 1_000_000L)
        val wcWaitC = ((activeBridge.onStop(
            BridgeTerminalRequest(
                sessionId = sC.sessionId,
                expectedVersion = sC.sessionVersion,
                expectedState = sC.sessionState,
                expectedAdmissionKey = sC.admissionKey,
                expectedGeneration = sC.generation,
                expectedRevision = sC.revision,
                nowWallClockMs = tBase2 + 5_000L,
                elapsedRealtimeMs = baseElapsedMs + 1_005_000L,
                bootCount = baseBootCount
            )
        ) as SessionBridgeOutcome.CanonicalResult).outcome as SessionTransitionOutcome.Success).session
        val sD = admit(sampleAlarm(8004L, wakeConfirmEnabled = true), triggerMs = tBase2 + 10_000L, elapsedMs = baseElapsedMs + 1_010_000L)
        val wcWaitD = ((activeBridge.onStop(
            BridgeTerminalRequest(
                sessionId = sD.sessionId,
                expectedVersion = sD.sessionVersion,
                expectedState = sD.sessionState,
                expectedAdmissionKey = sD.admissionKey,
                expectedGeneration = sD.generation,
                expectedRevision = sD.revision,
                nowWallClockMs = tBase2 + 15_000L,
                elapsedRealtimeMs = baseElapsedMs + 1_015_000L,
                bootCount = baseBootCount
            )
        ) as SessionBridgeOutcome.CanonicalResult).outcome as SessionTransitionOutcome.Success).session
        val wcActiveD = ((activeBridge.onActivateWakeCheck(
            BridgeTerminalRequest(
                sessionId = wcWaitD.sessionId,
                expectedVersion = wcWaitD.sessionVersion,
                expectedState = wcWaitD.sessionState,
                expectedAdmissionKey = wcWaitD.admissionKey,
                expectedGeneration = wcWaitD.generation,
                expectedRevision = wcWaitD.revision,
                nowWallClockMs = wcWaitD.refireEpochMs + 1_000L,
                elapsedRealtimeMs = baseElapsedMs + 1_015_000L + (wcWaitD.refireEpochMs - tBase2),
                bootCount = baseBootCount
            )
        ) as SessionBridgeOutcome.CanonicalResult).outcome as SessionTransitionOutcome.Success).session

        // Same-boot 5h monotonic timeout expires both WAKE_CHECK_WAITING and WAKE_CHECK_ACTIVE as ABSOLUTE_TIMEOUT
        val sameBoot5hElection = activeBridge.electForegroundOwner(
            tBase2 + fiveHoursMs + 60_000L,
            baseElapsedMs + 1_000_000L + fiveHoursMs + 60_000L,
            baseBootCount
        )
        assertEquals(LifoForegroundElectionResult.NoForegroundOwner, sameBoot5hElection)
        assertEquals("ABSOLUTE_TIMEOUT", repository.getSessionById(wcWaitC.sessionId)?.terminalReason)
        assertEquals("ABSOLUTE_TIMEOUT", repository.getSessionById(wcActiveD.sessionId)?.terminalReason)

        // Forward reboot expires WAKE_CHECK_WAITING as CROSS_BOOT_UNCERTAIN_TIME
        val tBase3 = baseNowMs + 2_000_000L
        val sE = admit(sampleAlarm(8005L, wakeConfirmEnabled = true), triggerMs = tBase3, elapsedMs = baseElapsedMs + 2_000_000L)
        val wcWaitE = ((activeBridge.onStop(
            BridgeTerminalRequest(
                sessionId = sE.sessionId,
                expectedVersion = sE.sessionVersion,
                expectedState = sE.sessionState,
                expectedAdmissionKey = sE.admissionKey,
                expectedGeneration = sE.generation,
                expectedRevision = sE.revision,
                nowWallClockMs = tBase3 + 5_000L,
                elapsedRealtimeMs = baseElapsedMs + 2_005_000L,
                bootCount = baseBootCount
            )
        ) as SessionBridgeOutcome.CanonicalResult).outcome as SessionTransitionOutcome.Success).session
        val rebootWaitElection = activeBridge.electForegroundOwner(tBase3 + 10_000L, baseElapsedMs + 2_010_000L, baseBootCount + 1L)
        assertEquals(LifoForegroundElectionResult.NoForegroundOwner, rebootWaitElection)
        assertEquals("CROSS_BOOT_UNCERTAIN_TIME", repository.getSessionById(wcWaitE.sessionId)?.terminalReason)
    }

    // F29: Immediate rejection post-admit pre-election, multi-writer atomicity (bypassing lease cache), ABA replay, duplicate admission & KNO-37, background internal transitions
    @Test
    fun F29_atomicOwnershipEnforcementPreElectionMultiWriterAbaAndBackgroundTransitions() = runBlocking {
        // 1. Immediately after B admits (BEFORE electForegroundOwner), old owner A user ops are rejected!
        val alarmA = sampleAlarm(9001L)
        val alarmB = sampleAlarm(9002L)
        val sA = admit(alarmA, triggerMs = baseNowMs)
        val eA = activeBridge.electForegroundOwner(baseNowMs, baseElapsedMs, baseBootCount)
            as LifoForegroundElectionResult.ForegroundOwner
        val leaseA = eA.ownerLease

        val sB = admit(alarmB, triggerMs = baseNowMs + 5_000L)
        // Notice: electForegroundOwner has NOT been called yet after B admitted!
        assertNull("Admission must invalidate previous cached owner lease immediately", activeBridge.currentOwnerLeaseOrNull())
        assertFalse(activeBridge.isOwnerLeaseCurrent(leaseA))

        // Old owner A with old leaseA -> FailClosedRejected
        val oldSnoozeWithLease = activeBridge.onSnooze(
            BridgeSnoozeRequest(
                sessionId = sA.sessionId,
                expectedVersion = sA.sessionVersion,
                expectedState = sA.sessionState,
                expectedAdmissionKey = sA.admissionKey,
                expectedGeneration = sA.generation,
                expectedRevision = sA.revision,
                nowWallClockMs = baseNowMs + 6_000L,
                elapsedRealtimeMs = baseElapsedMs + 6_000L,
                bootCount = baseBootCount,
                targetRefireEpochMs = baseNowMs + 306_000L,
                osRegistrationProof = OsSnoozeRegistrationProof.Proven(baseNowMs + 306_000L),
                expectedOwnerLease = leaseA
            )
        )
        assertTrue(oldSnoozeWithLease is SessionBridgeOutcome.FailClosedRejected)

        // Old owner A WITHOUT lease hint (null) -> fail closed at Bridge for previously-leased session,
        // AND direct engine transition WITHOUT lease STILL atomically rejected inside Room SQLite TX!
        val oldStopWithoutLease = activeBridge.onStop(
            BridgeTerminalRequest(
                sessionId = sA.sessionId,
                expectedVersion = sA.sessionVersion,
                expectedState = sA.sessionState,
                expectedAdmissionKey = sA.admissionKey,
                expectedGeneration = sA.generation,
                expectedRevision = sA.revision,
                nowWallClockMs = baseNowMs + 6_000L,
                elapsedRealtimeMs = baseElapsedMs + 6_000L,
                bootCount = baseBootCount,
                expectedOwnerLease = null
            )
        )
        assertEquals(
            SessionBridgeOutcome.FailClosedRejected("MISSING_OR_NULL_OWNER_LEASE"),
            oldStopWithoutLease
        )
        val directEngineStopOldA = engine.transitionSession(
            sessionId = sA.sessionId,
            expectedVersion = sA.sessionVersion,
            expectedState = sA.sessionState,
            expectedAdmissionKey = sA.admissionKey,
            expectedGeneration = sA.generation,
            expectedRevision = sA.revision,
            currentWallClockMs = baseNowMs + 6_000L,
            currentElapsedRealtimeMs = baseElapsedMs + 6_000L,
            currentBootCount = baseBootCount,
            event = AlarmSessionEvent.Stop(baseNowMs + 6_000L),
            requireForegroundOwner = true
        )
        assertEquals(
            SessionTransitionOutcome.StaleEventRejected(sA.sessionId, "NON_FOREGROUND_OWNER_REJECTED"),
            directEngineStopOldA
        )

        // 2. Multi-writer safety: B is elected with leaseB, then a 2nd writer calls engine.admitSession(C) directly
        //    so bridge.currentOwnerLease STILL caches leaseB -> bridge.onStop(B, expectedOwnerLease = leaseB)
        //    MUST STILL reject atomically via Room check inside writerMutex (never trust cache alone)!
        val eB = activeBridge.electForegroundOwner(baseNowMs + 7_000L, baseElapsedMs + 7_000L, baseBootCount)
            as LifoForegroundElectionResult.ForegroundOwner
        val leaseB = eB.ownerLease
        assertTrue(activeBridge.isOwnerLeaseCurrent(leaseB))

        val alarmC = sampleAlarm(9003L)
        db.alarmDao().insert(alarmC)
        val directCAdmit = engine.admitSession(
            AlarmSessionInactiveAdapter.createAdmitEvent(
                alarm = alarmC,
                settings = AppSettings(autoSilenceMinutes = 10),
                effectiveNormalAutoSilenceMinutes = 10,
                fireId = "fire_direct_9003",
                occurrenceKey = com.sysadmindoc.alarmclock.data.model.AlarmOccurrenceId.fromAlarm(alarmC, baseNowMs + 8_000L).key,
                canonicalBaseTriggerMs = baseNowMs + 8_000L,
                scheduledTargetEpochMs = baseNowMs + 8_000L,
                nowEpochMs = baseNowMs + 8_000L,
                elapsedRealtimeMs = baseElapsedMs + 8_000L,
                bootCount = baseBootCount
            )
        ) as SessionTransitionOutcome.Success
        val sC = directCAdmit.session

        // Bridge lease cache still thinks B is owner, but TransitionEngine verifies Room FG inside writerMutex!
        val stopBStaleCache = activeBridge.onStop(
            BridgeTerminalRequest(
                sessionId = sB.sessionId,
                expectedVersion = sB.sessionVersion,
                expectedState = sB.sessionState,
                expectedAdmissionKey = sB.admissionKey,
                expectedGeneration = sB.generation,
                expectedRevision = sB.revision,
                nowWallClockMs = baseNowMs + 9_000L,
                elapsedRealtimeMs = baseElapsedMs + 9_000L,
                bootCount = baseBootCount,
                expectedOwnerLease = leaseB
            )
        ) as SessionBridgeOutcome.CanonicalResult
        assertEquals(
            SessionTransitionOutcome.StaleEventRejected(sB.sessionId, "NON_FOREGROUND_OWNER_REJECTED"),
            stopBStaleCache.outcome
        )
        assertNull("Bridge must clear stale cached lease after NON_FOREGROUND_OWNER_REJECTED", activeBridge.currentOwnerLeaseOrNull())

        // 3. ABA lease safety: elect C -> stop C -> elect B (leaseB2 != leaseB) -> replaying old leaseB fails!
        val eC = activeBridge.electForegroundOwner(baseNowMs + 9_000L, baseElapsedMs + 9_000L, baseBootCount)
            as LifoForegroundElectionResult.ForegroundOwner
        assertEquals(sC.sessionId, eC.session.sessionId)
        assertTrue((activeBridge.onStop(
            BridgeTerminalRequest(
                sessionId = sC.sessionId,
                expectedVersion = sC.sessionVersion,
                expectedState = sC.sessionState,
                expectedAdmissionKey = sC.admissionKey,
                expectedGeneration = sC.generation,
                expectedRevision = sC.revision,
                nowWallClockMs = baseNowMs + 10_000L,
                elapsedRealtimeMs = baseElapsedMs + 10_000L,
                bootCount = baseBootCount,
                expectedOwnerLease = eC.ownerLease
            )
        ) as SessionBridgeOutcome.CanonicalResult).outcome is SessionTransitionOutcome.Success)

        val eBRepromoted = activeBridge.electForegroundOwner(baseNowMs + 10_000L, baseElapsedMs + 10_000L, baseBootCount)
            as LifoForegroundElectionResult.ForegroundOwner
        assertEquals(sB.sessionId, eBRepromoted.session.sessionId)
        assertNotEquals(leaseB, eBRepromoted.ownerLease)
        val abaReplay = activeBridge.onStop(
            BridgeTerminalRequest(
                sessionId = sB.sessionId,
                expectedVersion = sB.sessionVersion,
                expectedState = sB.sessionState,
                expectedAdmissionKey = sB.admissionKey,
                expectedGeneration = sB.generation,
                expectedRevision = sB.revision,
                nowWallClockMs = baseNowMs + 11_000L,
                elapsedRealtimeMs = baseElapsedMs + 11_000L,
                bootCount = baseBootCount,
                expectedOwnerLease = leaseB // ABA replay of pre-preemption lease!
            )
        )
        assertTrue("ABA replay of old owner lease must fail closed", abaReplay is SessionBridgeOutcome.FailClosedRejected)

        // 4. Background internal event (Supersede / AbsoluteTimeout) allowed logically on non-FG A while B owns FG
        val supA = activeBridge.onSupersede(
            BridgeTerminalRequest(
                sessionId = sA.sessionId,
                expectedVersion = sA.sessionVersion,
                expectedState = sA.sessionState,
                expectedAdmissionKey = sA.admissionKey,
                expectedGeneration = sA.generation,
                expectedRevision = sA.revision,
                nowWallClockMs = baseNowMs + 12_000L,
                elapsedRealtimeMs = baseElapsedMs + 12_000L,
                bootCount = baseBootCount
            )
        ) as SessionBridgeOutcome.CanonicalResult
        assertTrue("Internal background event must succeed logically on non-FG session", supA.outcome is SessionTransitionOutcome.Success)

        // 5. Same-alarm duplicate admission blocked AND KNO-37 AtomicOccurrenceSuppressionCoordinator works while B is active
        val dupB = activeBridge.onStart(
            BridgeStartRequest(
                alarm = alarmB,
                settings = AppSettings(autoSilenceMinutes = 10),
                effectiveNormalAutoSilenceMinutes = 10,
                fireId = "fire_dup_9002",
                canonicalBaseTriggerMs = baseNowMs + 5_000L,
                scheduledTargetEpochMs = baseNowMs + 5_000L,
                nowWallClockMs = baseNowMs + 13_000L,
                elapsedRealtimeMs = baseElapsedMs + 13_000L,
                bootCount = baseBootCount
            )
        )
        assertTrue(dupB is SessionBridgeOutcome.DuplicateOccurrenceExisting)

        val authEntity = ScheduleAuthority(
            alarmId = alarmB.id,
            instanceToken = "inst-9002",
            definitionRevision = 1L,
            scheduleRevision = 1L,
            lifecycle = "LIVE",
            desiredOperation = "SCHEDULE",
            desiredTriggerMillis = baseNowMs + 86_400_000L,
            reconcileState = "SETTLED",
            restoreEpoch = restoreEpoch,
            actionKey = "action-9002"
        )
        db.scheduleAuthorityDao().insertAuthority(authEntity)
        val fp = ScheduleAuthorityFingerprint.fromAuthority(authEntity)
        val supToken = "kno37-sup-token-9002"
        val occSched = baseNowMs + 86_400_000L
        db.issuedOccurrenceDao().insertOccurrence(
            IssuedOccurrence(
                issueToken = supToken,
                alarmId = alarmB.id,
                scheduledAt = occSched,
                fireId = "fire_kno37_9002",
                generationId = 10L,
                status = IssuedOccurrence.STATUS_ISSUED,
                activatedAt = null,
                outcome = IssuedOccurrence.OUTCOME_PENDING,
                createdAt = baseNowMs,
                updatedAt = baseNowMs,
                baseTriggerTime = occSched,
                alarmGeneration = alarmB.generation,
                authorityInstanceToken = fp.instanceToken,
                restoreEpoch = fp.restoreEpoch,
                scheduleRevision = fp.scheduleRevision,
                definitionRevision = fp.definitionRevision
            )
        )
        db.issuedOccurrenceDao().insertSlotInitial(
            com.sysadmindoc.alarmclock.data.local.entity.IssueSlot(
                alarmId = alarmB.id,
                generationId = 10L,
                currentIssueToken = supToken
            )
        )
        val kno37Res = AtomicOccurrenceSuppressionCoordinator(db).suppressOccurrence(
            AtomicSuppressionRequest(
                issueToken = supToken,
                expectedAlarmId = alarmB.id,
                expectedFireId = "fire_kno37_9002",
                expectedScheduledAt = occSched,
                expectedBaseTriggerTime = occSched,
                expectedAlarmGeneration = alarmB.generation,
                expectedSlotGenerationId = 10L,
                expectedAuthorityFingerprint = fp,
                nowEpochMs = baseNowMs + 14_000L
            )
        )
        assertEquals(AtomicSuppressionOutcome.SUPPRESSED, kno37Res.outcome)
    }

    // P1-A2 F28: Optional DAO omission MUST fail closed (Quarantine) and NEVER fall back to SessionDeadlineEvaluator bypassing R06
    @Test
    fun P1A2_F28_missingWitnessDaosFailClosedWithoutBypassingR06() = runBlocking {
        val sA = admit(sampleAlarm(9101L), triggerMs = baseNowMs)
        val sB = admit(sampleAlarm(9102L), triggerMs = baseNowMs + 5_000L)
        val snoozeTargetB = baseNowMs + 300_000L
        val (snoozedB, _) = snoozeWithWitness(sB, baseNowMs + 10_000L, baseElapsedMs + 10_000L, snoozeTargetB)

        val bridgeWithoutWitnessDaos = AlarmSessionRuntimeBridge(
            authority = SessionRuntimeBridgeAuthority.createTestActiveAuthority(),
            repository = repository,
            transitionEngine = engine,
            inactiveAdapter = AlarmSessionInactiveAdapter
        )

        val blockedSameBoot = bridgeWithoutWitnessDaos.electForegroundOwner(
            baseNowMs + 20_000L,
            baseElapsedMs + 20_000L,
            baseBootCount
        )
        assertTrue(
            "SNOOZED session with null witness DAOs MUST fail closed as BlockedByUnknownOrQuarantine, got $blockedSameBoot",
            blockedSameBoot is LifoForegroundElectionResult.BlockedByUnknownOrQuarantine
        )
        assertEquals(
            "SNOOZE_WITNESS_DAOS_UNAVAILABLE_FAIL_CLOSED",
            (blockedSameBoot as LifoForegroundElectionResult.BlockedByUnknownOrQuarantine).reason
        )
        assertEquals(AlarmSessionState.SNOOZED.name, repository.getSessionById(snoozedB.sessionId)?.sessionState)
        assertEquals(AlarmSessionState.FIRING.name, repository.getSessionById(sA.sessionId)?.sessionState)

        // Even past 5h or on forward reboot, missing witness DAOs CANNOT bypass R06 to run Terminal Cleanup
        val fiveHoursMs = 5L * 3600L * 1000L
        val blockedOverDeadline = bridgeWithoutWitnessDaos.electForegroundOwner(
            snoozedB.absoluteDeadlineEpochMs + 10_000L,
            snoozedB.createdElapsedRealtimeMs + fiveHoursMs + 10_000L,
            baseBootCount
        )
        assertTrue(blockedOverDeadline is LifoForegroundElectionResult.BlockedByUnknownOrQuarantine)
        assertEquals(AlarmSessionState.SNOOZED.name, repository.getSessionById(snoozedB.sessionId)?.sessionState)

        val blockedForwardReboot = bridgeWithoutWitnessDaos.electForegroundOwner(
            baseNowMs + 20_000L,
            baseElapsedMs + 20_000L,
            baseBootCount + 1L
        )
        assertTrue(blockedForwardReboot is LifoForegroundElectionResult.BlockedByUnknownOrQuarantine)
        assertEquals(AlarmSessionState.SNOOZED.name, repository.getSessionById(snoozedB.sessionId)?.sessionState)
    }

    // P1-A2 F29 Barrier 1 & 2: Cross-engine admission between Owner check and CAS is atomically rejected via Room @Transaction
    @Test
    fun P1A2_F29_barrier1And2_crossWriterAdmissionBetweenOwnerCheckAndCasRejectedAtomically() = runBlocking {
        val alarmA = sampleAlarm(9201L)
        val alarmB = sampleAlarm(9202L)
        val alarmC = sampleAlarm(9203L)
        db.alarmDao().insert(alarmB)
        db.alarmDao().insert(alarmC)

        val sA = admit(alarmA, triggerMs = baseNowMs)
        val eA = activeBridge.electForegroundOwner(baseNowMs, baseElapsedMs, baseBootCount)
            as LifoForegroundElectionResult.ForegroundOwner

        // Barrier: pause engine1 AFTER Step 2.5 FG check and RIGHT BEFORE Step 5 Room @Transaction CAS!
        val enteredBeforeCas = CompletableDeferred<Unit>()
        val releaseCasBarrier = CompletableDeferred<Unit>()
        engine.testBeforeCasCommitHook = {
            enteredBeforeCas.complete(Unit)
            releaseCasBarrier.await()
        }

        val stopAJob = launch(Dispatchers.Default) {
            val stopOutcome = activeBridge.onStop(
                BridgeTerminalRequest(
                    sessionId = sA.sessionId,
                    expectedVersion = sA.sessionVersion,
                    expectedState = sA.sessionState,
                    expectedAdmissionKey = sA.admissionKey,
                    expectedGeneration = sA.generation,
                    expectedRevision = sA.revision,
                    nowWallClockMs = baseNowMs + 5_000L,
                    elapsedRealtimeMs = baseElapsedMs + 5_000L,
                    bootCount = baseBootCount,
                    expectedOwnerLease = eA.ownerLease
                )
            ) as SessionBridgeOutcome.CanonicalResult
            assertEquals(
                SessionTransitionOutcome.StaleEventRejected(sA.sessionId, "NON_FOREGROUND_OWNER_REJECTED"),
                stopOutcome.outcome
            )
        }

        withTimeout(5_000L) { enteredBeforeCas.await() }

        // Separate Writer path (brand-new AlarmSessionTransitionEngine instance, independent writerMutex) admits B!
        val secondEngine = AlarmSessionTransitionEngine(repository)
        val admitB = secondEngine.admitSession(
            AlarmSessionInactiveAdapter.createAdmitEvent(
                alarm = alarmB,
                settings = AppSettings(autoSilenceMinutes = 10),
                effectiveNormalAutoSilenceMinutes = 10,
                fireId = "fire_second_writer_9202",
                occurrenceKey = com.sysadmindoc.alarmclock.data.model.AlarmOccurrenceId.fromAlarm(alarmB, baseNowMs + 6_000L).key,
                canonicalBaseTriggerMs = baseNowMs + 6_000L,
                scheduledTargetEpochMs = baseNowMs + 6_000L,
                nowEpochMs = baseNowMs + 6_000L,
                elapsedRealtimeMs = baseElapsedMs + 6_000L,
                bootCount = baseBootCount
            )
        ) as SessionTransitionOutcome.Success
        val sB = admitB.session
        assertTrue(sB.creationSequence > sA.creationSequence)

        releaseCasBarrier.complete(Unit)
        withTimeout(5_000L) { stopAJob.join() }
        engine.testBeforeCasCommitHook = null

        // Verify A suffered ZERO mutations inside Room and B remains FIRING FG!
        val aAfter = repository.getSessionById(sA.sessionId)!!
        assertEquals(AlarmSessionState.FIRING.name, aAfter.sessionState)
        assertEquals(sA.sessionVersion, aAfter.sessionVersion)
        assertNull(aAfter.terminalReason)
        assertNull("Bridge cached lease must clear after NON_FOREGROUND_OWNER_REJECTED", activeBridge.currentOwnerLeaseOrNull())

        // Barrier 2: True concurrent race between engine1.transitionSession(onStop B) and engine2.admitSession(C)
        val eB = activeBridge.electForegroundOwner(baseNowMs + 7_000L, baseElapsedMs + 7_000L, baseBootCount)
            as LifoForegroundElectionResult.ForegroundOwner
        assertEquals(sB.sessionId, eB.session.sessionId)

        val startGate = CompletableDeferred<Unit>()
        val stopBDeferred = async(Dispatchers.Default) {
            startGate.await()
            activeBridge.onStop(
                BridgeTerminalRequest(
                    sessionId = sB.sessionId,
                    expectedVersion = sB.sessionVersion,
                    expectedState = sB.sessionState,
                    expectedAdmissionKey = sB.admissionKey,
                    expectedGeneration = sB.generation,
                    expectedRevision = sB.revision,
                    nowWallClockMs = baseNowMs + 8_000L,
                    elapsedRealtimeMs = baseElapsedMs + 8_000L,
                    bootCount = baseBootCount,
                    expectedOwnerLease = eB.ownerLease
                )
            ) as SessionBridgeOutcome.CanonicalResult
        }
        val admitCDeferred = async(Dispatchers.Default) {
            startGate.await()
            secondEngine.admitSession(
                AlarmSessionInactiveAdapter.createAdmitEvent(
                    alarm = alarmC,
                    settings = AppSettings(autoSilenceMinutes = 10),
                    effectiveNormalAutoSilenceMinutes = 10,
                    fireId = "fire_second_writer_9203",
                    occurrenceKey = com.sysadmindoc.alarmclock.data.model.AlarmOccurrenceId.fromAlarm(alarmC, baseNowMs + 8_000L).key,
                    canonicalBaseTriggerMs = baseNowMs + 8_000L,
                    scheduledTargetEpochMs = baseNowMs + 8_000L,
                    nowEpochMs = baseNowMs + 8_000L,
                    elapsedRealtimeMs = baseElapsedMs + 8_000L,
                    bootCount = baseBootCount
                )
            ) as SessionTransitionOutcome.Success
        }
        startGate.complete(Unit)
        val raceStopB = stopBDeferred.await()
        val raceAdmitC = admitCDeferred.await()

        val eFinal = activeBridge.electForegroundOwner(baseNowMs + 9_000L, baseElapsedMs + 9_000L, baseBootCount)
            as LifoForegroundElectionResult.ForegroundOwner
        assertEquals(raceAdmitC.session.sessionId, eFinal.session.sessionId)
        when (raceStopB.outcome) {
            is SessionTransitionOutcome.Success -> {
                assertEquals(AlarmSessionState.COMPLETED.name, repository.getSessionById(sB.sessionId)?.sessionState)
            }
            is SessionTransitionOutcome.StaleEventRejected -> {
                assertEquals("NON_FOREGROUND_OWNER_REJECTED", raceStopB.outcome.reason)
                assertEquals(AlarmSessionState.FIRING.name, repository.getSessionById(sB.sessionId)?.sessionState)
            }
            else -> throw AssertionError("Unexpected race outcome: ${raceStopB.outcome}")
        }
    }

    // P1-A2 F29 Barrier 3: Post-ABA old Lease AND null Lease user operations BOTH fail closed while background events stay allowed
    @Test
    fun P1A2_F29_barrier3_postAbaOldLeaseAndNullLeaseBothRejectedWhileBackgroundAllowed() = runBlocking {
        val alarmA = sampleAlarm(9301L)
        val alarmB = sampleAlarm(9302L)
        val alarmC = sampleAlarm(9303L)

        // A elected (leaseA1) -> B admitted & elected (leaseB) -> B completed -> A re-promoted (leaseA2)
        val sA = admit(alarmA, triggerMs = baseNowMs)
        val leaseA1 = (activeBridge.electForegroundOwner(baseNowMs, baseElapsedMs, baseBootCount)
            as LifoForegroundElectionResult.ForegroundOwner).ownerLease

        val sB = admit(alarmB, triggerMs = baseNowMs + 5_000L)
        val leaseB = (activeBridge.electForegroundOwner(baseNowMs + 5_000L, baseElapsedMs + 5_000L, baseBootCount)
            as LifoForegroundElectionResult.ForegroundOwner).ownerLease

        val stopB = activeBridge.onStop(
            BridgeTerminalRequest(
                sessionId = sB.sessionId,
                expectedVersion = sB.sessionVersion,
                expectedState = sB.sessionState,
                expectedAdmissionKey = sB.admissionKey,
                expectedGeneration = sB.generation,
                expectedRevision = sB.revision,
                nowWallClockMs = baseNowMs + 10_000L,
                elapsedRealtimeMs = baseElapsedMs + 10_000L,
                bootCount = baseBootCount,
                expectedOwnerLease = leaseB
            )
        ) as SessionBridgeOutcome.CanonicalResult
        assertTrue(stopB.outcome is SessionTransitionOutcome.Success)

        val leaseA2 = (activeBridge.electForegroundOwner(baseNowMs + 10_000L, baseElapsedMs + 10_000L, baseBootCount)
            as LifoForegroundElectionResult.ForegroundOwner).ownerLease
        assertNotEquals(leaseA1, leaseA2)
        assertTrue(leaseA2.ownerEpoch > leaseA1.ownerEpoch)

        // 1. Old pre-ABA leaseA1 MUST be rejected
        val oldLeaseStop = activeBridge.onStop(
            BridgeTerminalRequest(
                sessionId = sA.sessionId,
                expectedVersion = sA.sessionVersion,
                expectedState = sA.sessionState,
                expectedAdmissionKey = sA.admissionKey,
                expectedGeneration = sA.generation,
                expectedRevision = sA.revision,
                nowWallClockMs = baseNowMs + 11_000L,
                elapsedRealtimeMs = baseElapsedMs + 11_000L,
                bootCount = baseBootCount,
                expectedOwnerLease = leaseA1
            )
        )
        assertEquals(SessionBridgeOutcome.FailClosedRejected("STALE_OR_INVALID_OWNER_LEASE"), oldLeaseStop)

        // 2. null Lease after ABA MUST ALSO be rejected (for both STOP and SNOOZE)!
        val nullLeaseStop = activeBridge.onStop(
            BridgeTerminalRequest(
                sessionId = sA.sessionId,
                expectedVersion = sA.sessionVersion,
                expectedState = sA.sessionState,
                expectedAdmissionKey = sA.admissionKey,
                expectedGeneration = sA.generation,
                expectedRevision = sA.revision,
                nowWallClockMs = baseNowMs + 11_000L,
                elapsedRealtimeMs = baseElapsedMs + 11_000L,
                bootCount = baseBootCount,
                expectedOwnerLease = null
            )
        )
        assertEquals(SessionBridgeOutcome.FailClosedRejected("MISSING_OR_NULL_OWNER_LEASE"), nullLeaseStop)

        val snoozeTargetA = baseNowMs + 311_000L
        val tokenA = seedSnoozeWitness(sA, snoozeTargetA, nowMs = baseNowMs + 11_000L)
        val nullLeaseSnooze = activeBridge.onSnooze(
            BridgeSnoozeRequest(
                sessionId = sA.sessionId,
                expectedVersion = sA.sessionVersion,
                expectedState = sA.sessionState,
                expectedAdmissionKey = sA.admissionKey,
                expectedGeneration = sA.generation,
                expectedRevision = sA.revision,
                nowWallClockMs = baseNowMs + 11_000L,
                elapsedRealtimeMs = baseElapsedMs + 11_000L,
                bootCount = baseBootCount,
                targetRefireEpochMs = snoozeTargetA,
                osRegistrationProof = OsSnoozeRegistrationProof.Proven(
                    armedTriggerEpochMs = snoozeTargetA,
                    snoozeIssueToken = tokenA
                ),
                expectedOwnerLease = null
            )
        )
        assertEquals(SessionBridgeOutcome.FailClosedRejected("MISSING_OR_NULL_OWNER_LEASE"), nullLeaseSnooze)
        assertEquals(AlarmSessionState.FIRING.name, repository.getSessionById(sA.sessionId)?.sessionState)

        // 3. Admit C (clears currentOwnerLease = null): previously-leased A with null lease STILL rejected,
        //    while background internal event (onSupersede) STILL succeeds logically on A!
        val sC = admit(alarmC, triggerMs = baseNowMs + 12_000L)
        val preElectionNullLeaseStopA = activeBridge.onStop(
            BridgeTerminalRequest(
                sessionId = sA.sessionId,
                expectedVersion = sA.sessionVersion,
                expectedState = sA.sessionState,
                expectedAdmissionKey = sA.admissionKey,
                expectedGeneration = sA.generation,
                expectedRevision = sA.revision,
                nowWallClockMs = baseNowMs + 13_000L,
                elapsedRealtimeMs = baseElapsedMs + 13_000L,
                bootCount = baseBootCount,
                expectedOwnerLease = null
            )
        )
        assertEquals(SessionBridgeOutcome.FailClosedRejected("MISSING_OR_NULL_OWNER_LEASE"), preElectionNullLeaseStopA)

        val bgSupersedeA = activeBridge.onSupersede(
            BridgeTerminalRequest(
                sessionId = sA.sessionId,
                expectedVersion = sA.sessionVersion,
                expectedState = sA.sessionState,
                expectedAdmissionKey = sA.admissionKey,
                expectedGeneration = sA.generation,
                expectedRevision = sA.revision,
                nowWallClockMs = baseNowMs + 14_000L,
                elapsedRealtimeMs = baseElapsedMs + 14_000L,
                bootCount = baseBootCount
            )
        ) as SessionBridgeOutcome.CanonicalResult
        assertTrue(bgSupersedeA.outcome is SessionTransitionOutcome.Success)
        assertEquals(AlarmSessionState.FIRING.name, repository.getSessionById(sC.sessionId)?.sessionState)
    }

    @Test
    fun lifoPreemptionPausesLowerSessionAutoEndAndResumesAccountingOnPromotion() = runBlocking {
        // Admit A (autoSilence = 10 min) and elect A
        val sA = admit(sampleAlarm(9101L), triggerMs = baseNowMs)
        val eA = activeBridge.electForegroundOwner(baseNowMs, baseElapsedMs, baseBootCount)
            as LifoForegroundElectionResult.ForegroundOwner
        assertEquals(sA.sessionId, eA.session.sessionId)

        // After 6 minutes of FG ringing, B preempts A
        val tPreempt = baseNowMs + 360_000L
        val ePreempt = baseElapsedMs + 360_000L
        val sB = admit(sampleAlarm(9102L), triggerMs = tPreempt, elapsedMs = ePreempt)
        val eB = activeBridge.electForegroundOwner(tPreempt, ePreempt, baseBootCount)
            as LifoForegroundElectionResult.ForegroundOwner
        assertEquals(sB.sessionId, eB.session.sessionId)

        // A must now be PAUSED_BG with 360_000L accumulated
        val aPaused = repository.getSessionById(sA.sessionId)!!
        assertEquals("PAUSED_BG", aPaused.fgTimerState)
        assertEquals(360_000L, aPaused.fgAccumulatedElapsedMs)
        assertEquals(-1L, aPaused.fgSegmentStartElapsedMs)

        // Background A CANNOT AutoEnd while B owns foreground (even 20m later)
        val bgAutoEndA = activeBridge.onAutoEndTimeout(
            BridgeTerminalRequest(
                sessionId = aPaused.sessionId,
                expectedVersion = aPaused.sessionVersion,
                expectedState = aPaused.sessionState,
                expectedAdmissionKey = aPaused.admissionKey,
                expectedGeneration = aPaused.generation,
                expectedRevision = aPaused.revision,
                nowWallClockMs = tPreempt + 1_200_000L,
                elapsedRealtimeMs = ePreempt + 1_200_000L,
                bootCount = baseBootCount,
                expectedOwnerLease = eB.ownerLease
            )
        )
        assertEquals(SessionBridgeOutcome.FailClosedRejected("OWNER_LEASE_REQUEST_MISMATCH"), bgAutoEndA)

        // Dismiss B 12 minutes later -> A resumes FG with 360_000L preserved (NOT counting 12m in BG!)
        val tDismissB = tPreempt + 720_000L
        val eDismissB = ePreempt + 720_000L
        activeBridge.onStop(
            BridgeTerminalRequest(
                sessionId = eB.session.sessionId,
                expectedVersion = eB.session.sessionVersion,
                expectedState = eB.session.sessionState,
                expectedAdmissionKey = eB.session.admissionKey,
                expectedGeneration = eB.session.generation,
                expectedRevision = eB.session.revision,
                nowWallClockMs = tDismissB,
                elapsedRealtimeMs = eDismissB,
                bootCount = baseBootCount,
                expectedOwnerLease = eB.ownerLease
            )
        )
        val eAResumed = activeBridge.electForegroundOwner(tDismissB, eDismissB, baseBootCount)
            as LifoForegroundElectionResult.ForegroundOwner
        assertEquals(sA.sessionId, eAResumed.session.sessionId)
        assertEquals("RUNNING", eAResumed.session.fgTimerState)
        assertEquals(360_000L, eAResumed.session.fgAccumulatedElapsedMs)
        assertEquals(eDismissB, eAResumed.session.fgSegmentStartElapsedMs)

        // 3m59s after resume (total 9m59s) -> still premature!
        val prematureA = activeBridge.onAutoEndTimeout(
            BridgeTerminalRequest(
                sessionId = eAResumed.session.sessionId,
                expectedVersion = eAResumed.session.sessionVersion,
                expectedState = eAResumed.session.sessionState,
                expectedAdmissionKey = eAResumed.session.admissionKey,
                expectedGeneration = eAResumed.session.generation,
                expectedRevision = eAResumed.session.revision,
                nowWallClockMs = tDismissB + 239_000L,
                elapsedRealtimeMs = eDismissB + 239_000L,
                bootCount = baseBootCount,
                expectedOwnerLease = eAResumed.ownerLease
            )
        ) as SessionBridgeOutcome.CanonicalResult
        assertEquals(SessionTransitionOutcome.StaleEventRejected(sA.sessionId, "PREMATURE_AUTO_END"), prematureA.outcome)

        // 4m00s after resume (total 10m00s FG) -> commits COMPLETED / AUTO_END!
        val autoEndA = activeBridge.onAutoEndTimeout(
            BridgeTerminalRequest(
                sessionId = eAResumed.session.sessionId,
                expectedVersion = eAResumed.session.sessionVersion,
                expectedState = eAResumed.session.sessionState,
                expectedAdmissionKey = eAResumed.session.admissionKey,
                expectedGeneration = eAResumed.session.generation,
                expectedRevision = eAResumed.session.revision,
                nowWallClockMs = tDismissB + 240_000L,
                elapsedRealtimeMs = eDismissB + 240_000L,
                bootCount = baseBootCount,
                expectedOwnerLease = eAResumed.ownerLease
            )
        ) as SessionBridgeOutcome.CanonicalResult
        assertTrue(autoEndA.outcome is SessionTransitionOutcome.Success)
        assertEquals("AUTO_END", (autoEndA.outcome as SessionTransitionOutcome.Success).session.terminalReason)
    }

    @Test
    fun F43_admissionAtomicallyPausesPriorSessionAndDelayedElectionReAnchorsWithoutPreElectionDelay() = runBlocking {
        // 1. Admit and elect A at t0
        val sA = admit(sampleAlarm(9201L), triggerMs = baseNowMs, nowMs = baseNowMs, elapsedMs = baseElapsedMs)
        activeBridge.electForegroundOwner(baseNowMs, baseElapsedMs, baseBootCount)

        // 2. Admit B 60s later, WITHOUT calling electForegroundOwner yet!
        val tAdmitB = baseNowMs + 60_000L
        val eAdmitB = baseElapsedMs + 60_000L
        val sB = admit(sampleAlarm(9202L), triggerMs = tAdmitB, nowMs = tAdmitB, elapsedMs = eAdmitB)

        // Immediately after admission (before election!), A must ALREADY be PAUSED_BG at 60_000L
        val aAfterAdmitB = repository.getSessionById(sA.sessionId)!!
        assertEquals("PAUSED_BG", aAfterAdmitB.fgTimerState)
        assertEquals(60_000L, aAfterAdmitB.fgAccumulatedElapsedMs)
        assertEquals(-1L, aAfterAdmitB.fgSegmentStartElapsedMs)

        // 3. Delay election of B by 120s -> A MUST NOT accrue 120s, and B's FG timer MUST anchor at tElectB (0s elapsed)!
        val tElectB = tAdmitB + 120_000L
        val eElectB = eAdmitB + 120_000L
        val eB = activeBridge.electForegroundOwner(tElectB, eElectB, baseBootCount)
            as LifoForegroundElectionResult.ForegroundOwner
        assertEquals(sB.sessionId, eB.session.sessionId)
        assertEquals("RUNNING", eB.session.fgTimerState)
        assertEquals(0L, eB.session.fgAccumulatedElapsedMs)
        assertEquals(eElectB, eB.session.fgSegmentStartElapsedMs)

        val aAfterElectB = repository.getSessionById(sA.sessionId)!!
        assertEquals(60_000L, aAfterElectB.fgAccumulatedElapsedMs)
    }

    @Test
    fun F50_corruptNegativeAutoEndSnapshotQuarantinedFailClosedByBridge() = runBlocking {
        val s = admit(sampleAlarm(9203L), triggerMs = baseNowMs)
        val moshi = com.squareup.moshi.Moshi.Builder().build()
        val adapter = moshi.adapter(com.sysadmindoc.alarmclock.data.local.entity.AlarmConfigurationSnapshot::class.java)
        val badJson = adapter.toJson(
            com.sysadmindoc.alarmclock.data.local.entity.AlarmConfigurationSnapshot(
                alarmId = 9203L,
                kind = "NORMAL",
                autoSilenceMinutes = -3,
                quickAutoSilenceMinutes = 0
            )
        )
        db.openHelper.writableDatabase.execSQL(
            "UPDATE alarm_sessions SET configurationSnapshotJson = ? WHERE sessionId = ?",
            arrayOf(badJson, s.sessionId)
        )
        val election = activeBridge.electForegroundOwner(baseNowMs + 1_000L, baseElapsedMs + 1_000L, baseBootCount)
        assertTrue(election is LifoForegroundElectionResult.BlockedByUnknownOrQuarantine)
        assertEquals(
            "CORRUPT_CONFIGURATION_SNAPSHOT_AUTO_END",
            (election as LifoForegroundElectionResult.BlockedByUnknownOrQuarantine).reason
        )
    }

    // F43 Barrier 1: Concurrent writer admission between preElectionWatermark read and Room TX fails closed with zero timer mutations
    @Test
    fun F43_staleElectionBlockedByConcurrentWriterAdmission_zeroTimerMutations() = runBlocking {
        val alarmA = sampleAlarm(9401L)
        val alarmB = sampleAlarm(9402L)
        val alarmC = sampleAlarm(9403L)
        db.alarmDao().insert(alarmC)

        val sA = admit(alarmA, triggerMs = baseNowMs)
        activeBridge.electForegroundOwner(baseNowMs, baseElapsedMs, baseBootCount)
        val sB = admit(alarmB, triggerMs = baseNowMs + 5_000L, elapsedMs = baseElapsedMs + 5_000L)
        assertEquals("PAUSED_BG", repository.getSessionById(sB.sessionId)?.fgTimerState)

        val enteredReconcile = CompletableDeferred<Unit>()
        val releaseReconcile = CompletableDeferred<Unit>()
        activeBridge.testBeforeReconcileHook = {
            enteredReconcile.complete(Unit)
            releaseReconcile.await()
        }

        val electionDeferred = async(Dispatchers.Default) {
            activeBridge.electForegroundOwner(baseNowMs + 10_000L, baseElapsedMs + 10_000L, baseBootCount)
        }
        withTimeout(5_000L) { enteredReconcile.await() }

        // Independent Writer admits C while Bridge1 election is paused before Room TX!
        val secondEngine = AlarmSessionTransitionEngine(repository)
        val sC = (secondEngine.admitSession(
            AlarmSessionInactiveAdapter.createAdmitEvent(
                alarm = alarmC,
                settings = AppSettings(autoSilenceMinutes = 10),
                effectiveNormalAutoSilenceMinutes = 10,
                fireId = "fire_f43_c_9403",
                occurrenceKey = com.sysadmindoc.alarmclock.data.model.AlarmOccurrenceId.fromAlarm(alarmC, baseNowMs + 12_000L).key,
                canonicalBaseTriggerMs = baseNowMs + 12_000L,
                scheduledTargetEpochMs = baseNowMs + 12_000L,
                nowEpochMs = baseNowMs + 12_000L,
                elapsedRealtimeMs = baseElapsedMs + 12_000L,
                bootCount = baseBootCount
            ).copy(deferFgTimerStartUntilElection = true)
        ) as SessionTransitionOutcome.Success).session

        releaseReconcile.complete(Unit)
        val staleResult = withTimeout(5_000L) { electionDeferred.await() }
        activeBridge.testBeforeReconcileHook = null

        assertTrue("Expected stale election rejection, got $staleResult", staleResult is LifoForegroundElectionResult.BlockedByUnknownOrQuarantine)
        assertEquals(
            "STALE_ELECTION_WATERMARK_MISMATCH",
            (staleResult as LifoForegroundElectionResult.BlockedByUnknownOrQuarantine).reason
        )
        assertNull(activeBridge.currentOwnerLeaseOrNull())

        // Verify ZERO timer mutations occurred on B during the rejected election
        val bAfterRejected = repository.getSessionById(sB.sessionId)!!
        assertEquals("PAUSED_BG", bAfterRejected.fgTimerState)
        assertEquals(0L, bAfterRejected.fgAccumulatedElapsedMs)
        assertEquals(-1L, bAfterRejected.fgSegmentStartElapsedMs)
        assertEquals(5_000L, repository.getSessionById(sA.sessionId)?.fgAccumulatedElapsedMs)

        // Fresh election cleanly elects C at current elapsed without leaking pre-election delay
        val freshElection = activeBridge.electForegroundOwner(baseNowMs + 20_000L, baseElapsedMs + 20_000L, baseBootCount)
            as LifoForegroundElectionResult.ForegroundOwner
        assertEquals(sC.sessionId, freshElection.session.sessionId)
        assertEquals("RUNNING", freshElection.session.fgTimerState)
        assertEquals(0L, freshElection.session.fgAccumulatedElapsedMs)
        assertEquals(baseElapsedMs + 20_000L, freshElection.session.fgSegmentStartElapsedMs)
    }

    // F43 Barrier 2: Concurrent CAS transition during election pause is rejected inside Room TX without overwriting PAUSED_CHALLENGE
    @Test
    fun F43_staleElectionBlockedByConcurrentCas_zeroTimerMutations() = runBlocking {
        val alarmA = sampleAlarm(9411L)
        val sA = admit(alarmA, triggerMs = baseNowMs)
        val eA = activeBridge.electForegroundOwner(baseNowMs, baseElapsedMs, baseBootCount)
            as LifoForegroundElectionResult.ForegroundOwner
        assertEquals("RUNNING", eA.session.fgTimerState)

        val enteredReconcile = CompletableDeferred<Unit>()
        val releaseReconcile = CompletableDeferred<Unit>()
        activeBridge.testBeforeReconcileHook = {
            enteredReconcile.complete(Unit)
            releaseReconcile.await()
        }

        val staleElectionDeferred = async(Dispatchers.Default) {
            activeBridge.electForegroundOwner(baseNowMs + 30_000L, baseElapsedMs + 30_000L, baseBootCount)
        }
        withTimeout(5_000L) { enteredReconcile.await() }

        // Independent Writer pauses challenge on A (v1 -> v2, RUNNING -> PAUSED_CHALLENGE, 25s accumulated)
        val secondEngine = AlarmSessionTransitionEngine(repository)
        val pauseOutcome = secondEngine.transitionSession(
            sessionId = sA.sessionId,
            event = AlarmSessionEvent.ChallengeAttemptPause(baseNowMs + 25_000L),
            expectedVersion = eA.session.sessionVersion,
            expectedState = eA.session.sessionState,
            expectedAdmissionKey = eA.session.admissionKey,
            expectedGeneration = eA.session.generation,
            expectedRevision = eA.session.revision,
            currentWallClockMs = baseNowMs + 25_000L,
            currentElapsedRealtimeMs = baseElapsedMs + 25_000L,
            currentBootCount = baseBootCount,
            requireForegroundOwner = true
        )
        assertTrue("Expected ChallengeAttemptPause success, got $pauseOutcome", pauseOutcome is SessionTransitionOutcome.Success)

        releaseReconcile.complete(Unit)
        val staleResult = withTimeout(5_000L) { staleElectionDeferred.await() }
        activeBridge.testBeforeReconcileHook = null

        assertTrue(staleResult is LifoForegroundElectionResult.BlockedByUnknownOrQuarantine)
        assertEquals(
            "STALE_ELECTION_ELECTED_STATE_CONFLICT",
            (staleResult as LifoForegroundElectionResult.BlockedByUnknownOrQuarantine).reason
        )
        val aAfter = repository.getSessionById(sA.sessionId)!!
        assertEquals("PAUSED_CHALLENGE", aAfter.fgTimerState)
        assertEquals(25_000L, aAfter.fgAccumulatedElapsedMs)
        assertEquals(-1L, aAfter.fgSegmentStartElapsedMs)
        assertEquals(2L, aAfter.sessionVersion)
    }

    // F43 Barrier 3: Timer-only update vs old CAS conflict in both directions
    @Test
    fun F43_timerOnlyUpdateVsOldCasConflict_casFailsAtomicallyAndReverse() = runBlocking {
        // Direction 1: CAS reads sB (PAUSED_BG, v1) -> pauses before CAS commit -> timer-only election updates sB to RUNNING (v1) -> old CAS fails atomically!
        val alarmA = sampleAlarm(9421L)
        val alarmB = sampleAlarm(9422L)
        admit(alarmA, triggerMs = baseNowMs)
        val sB = admit(alarmB, triggerMs = baseNowMs + 5_000L, elapsedMs = baseElapsedMs + 5_000L)
        assertEquals("PAUSED_BG", sB.fgTimerState)

        val enteredCasHook = CompletableDeferred<Unit>()
        val releaseCasHook = CompletableDeferred<Unit>()
        engine.testBeforeCasCommitHook = {
            enteredCasHook.complete(Unit)
            releaseCasHook.await()
        }

        val staleCasDeferred = async(Dispatchers.Default) {
            engine.transitionSession(
                sessionId = sB.sessionId,
                event = AlarmSessionEvent.Stop(baseNowMs + 10_000L),
                expectedVersion = sB.sessionVersion,
                expectedState = sB.sessionState,
                expectedAdmissionKey = sB.admissionKey,
                expectedGeneration = sB.generation,
                expectedRevision = sB.revision,
                currentWallClockMs = baseNowMs + 10_000L,
                currentElapsedRealtimeMs = baseElapsedMs + 10_000L,
                currentBootCount = baseBootCount,
                requireForegroundOwner = true
            )
        }
        withTimeout(5_000L) { enteredCasHook.await() }

        // Timer-only update during election (no expired sessions -> does not touch engine.writerMutex)
        val eB = activeBridge.electForegroundOwner(baseNowMs + 15_000L, baseElapsedMs + 15_000L, baseBootCount)
            as LifoForegroundElectionResult.ForegroundOwner
        assertEquals("RUNNING", eB.session.fgTimerState)
        assertEquals(baseElapsedMs + 15_000L, eB.session.fgSegmentStartElapsedMs)
        assertEquals(1L, eB.session.sessionVersion)

        releaseCasHook.complete(Unit)
        val casOutcome = withTimeout(5_000L) { staleCasDeferred.await() }
        engine.testBeforeCasCommitHook = null

        assertTrue("Expected ConflictRejected when timer segment changed underneath CAS, got $casOutcome", casOutcome is SessionTransitionOutcome.ConflictRejected)
        val bRoom = repository.getSessionById(sB.sessionId)!!
        assertEquals(AlarmSessionState.FIRING.name, bRoom.sessionState)
        assertEquals("RUNNING", bRoom.fgTimerState)
        assertEquals(baseElapsedMs + 15_000L, bRoom.fgSegmentStartElapsedMs)

        // Direction 2 (Reverse): Election pauses before reconcile -> secondEngine Stop commits COMPLETED -> stale election rejects atomically
        val alarmC = sampleAlarm(9423L)
        val sC = admit(alarmC, triggerMs = baseNowMs + 20_000L, elapsedMs = baseElapsedMs + 20_000L)
        val enteredReconcile = CompletableDeferred<Unit>()
        val releaseReconcile = CompletableDeferred<Unit>()
        activeBridge.testBeforeReconcileHook = {
            enteredReconcile.complete(Unit)
            releaseReconcile.await()
        }
        val staleElectionDeferred = async(Dispatchers.Default) {
            activeBridge.electForegroundOwner(baseNowMs + 25_000L, baseElapsedMs + 25_000L, baseBootCount)
        }
        withTimeout(5_000L) { enteredReconcile.await() }

        val secondEngine = AlarmSessionTransitionEngine(repository)
        val stopC = secondEngine.transitionSession(
            sessionId = sC.sessionId,
            event = AlarmSessionEvent.Stop(baseNowMs + 22_000L),
            expectedVersion = sC.sessionVersion,
            expectedState = sC.sessionState,
            expectedAdmissionKey = sC.admissionKey,
            expectedGeneration = sC.generation,
            expectedRevision = sC.revision,
            currentWallClockMs = baseNowMs + 22_000L,
            currentElapsedRealtimeMs = baseElapsedMs + 22_000L,
            currentBootCount = baseBootCount,
            requireForegroundOwner = true
        )
        assertTrue(stopC is SessionTransitionOutcome.Success)

        releaseReconcile.complete(Unit)
        val staleElection = withTimeout(5_000L) { staleElectionDeferred.await() }
        activeBridge.testBeforeReconcileHook = null

        assertTrue(staleElection is LifoForegroundElectionResult.BlockedByUnknownOrQuarantine)
        assertEquals(
            "STALE_ELECTION_NON_FOREGROUND_OWNER_REJECTED",
            (staleElection as LifoForegroundElectionResult.BlockedByUnknownOrQuarantine).reason
        )
        assertEquals(AlarmSessionState.COMPLETED.name, repository.getSessionById(sC.sessionId)?.sessionState)
    }

    // F43 Regression: Cross-process admission & refire anchor cleanly without any process-local set
    @Test
    fun F43_crossProcessAdmissionAndRefireAnchorCleanlyWithoutProcessLocalState() = runBlocking {
        val alarmA = sampleAlarm(9431L)
        val alarmB = sampleAlarm(9432L)
        admit(alarmA, triggerMs = baseNowMs)
        activeBridge.electForegroundOwner(baseNowMs, baseElapsedMs, baseBootCount)

        // Bridge1 admits B at tAdmitB, never calls electForegroundOwner in Process 1
        val tAdmitB = baseNowMs + 10_000L
        val eAdmitB = baseElapsedMs + 10_000L
        val sB = admit(alarmB, triggerMs = tAdmitB, nowMs = tAdmitB, elapsedMs = eAdmitB)
        assertEquals("PAUSED_BG", sB.fgTimerState)

        // Fresh Bridge2 (simulating Process 2 restart, completely separate memory) elects B 120s later
        val bridge2 = AlarmSessionRuntimeBridge(
            authority = SessionRuntimeBridgeAuthority.createTestActiveAuthority(),
            repository = repository,
            transitionEngine = AlarmSessionTransitionEngine(repository),
            inactiveAdapter = AlarmSessionInactiveAdapter,
            issuedOccurrenceDao = db.issuedOccurrenceDao(),
            durableOperationIntentDao = db.durableOperationIntentDao(),
            alarmDao = db.alarmDao(),
            scheduleAuthorityDao = db.scheduleAuthorityDao()
        )
        val tElectB = tAdmitB + 120_000L
        val eElectB = eAdmitB + 120_000L
        val eB = bridge2.electForegroundOwner(tElectB, eElectB, baseBootCount)
            as LifoForegroundElectionResult.ForegroundOwner
        assertEquals(sB.sessionId, eB.session.sessionId)
        assertEquals("RUNNING", eB.session.fgTimerState)
        assertEquals(0L, eB.session.fgAccumulatedElapsedMs)
        assertEquals(eElectB, eB.session.fgSegmentStartElapsedMs)

        // Snooze B in Process 2, refire on Bridge2 without electing, then elect on Bridge3 45s later -> anchors at Bridge3 election time!
        val snoozeTarget = tElectB + 300_000L
        val token = seedSnoozeWitness(eB.session, snoozeTarget, nowMs = tElectB + 10_000L)
        val snoozeRes = bridge2.onSnooze(
            BridgeSnoozeRequest(
                sessionId = eB.session.sessionId,
                expectedVersion = eB.session.sessionVersion,
                expectedState = eB.session.sessionState,
                expectedAdmissionKey = eB.session.admissionKey,
                expectedGeneration = eB.session.generation,
                expectedRevision = eB.session.revision,
                nowWallClockMs = tElectB + 10_000L,
                elapsedRealtimeMs = eElectB + 10_000L,
                bootCount = baseBootCount,
                targetRefireEpochMs = snoozeTarget,
                osRegistrationProof = OsSnoozeRegistrationProof.Proven(snoozeTarget, token),
                expectedOwnerLease = eB.ownerLease
            )
        ) as SessionBridgeOutcome.CanonicalResult
        val sBSnoozed = (snoozeRes.outcome as SessionTransitionOutcome.Success).session

        val refireRes = bridge2.onSnoozeRefire(
            BridgeSnoozeRefireRequest(
                alarmId = alarmB.id,
                scheduledAtEpochMs = snoozeTarget,
                expectedGeneration = sBSnoozed.generation,
                expectedRevision = sBSnoozed.revision,
                expectedVersion = sBSnoozed.sessionVersion,
                expectedSessionId = sBSnoozed.sessionId,
                nowWallClockMs = snoozeTarget,
                elapsedRealtimeMs = eElectB + 300_000L,
                bootCount = baseBootCount,
                incomingIssueToken = token
            )
        ) as SessionBridgeOutcome.CanonicalResult
        val sBRefired = (refireRes.outcome as SessionTransitionOutcome.Success).session
        assertEquals("PAUSED_BG", sBRefired.fgTimerState)
        assertEquals(-1L, sBRefired.fgSegmentStartElapsedMs)

        val bridge3 = AlarmSessionRuntimeBridge(
            authority = SessionRuntimeBridgeAuthority.createTestActiveAuthority(),
            repository = repository,
            transitionEngine = AlarmSessionTransitionEngine(repository),
            inactiveAdapter = AlarmSessionInactiveAdapter,
            issuedOccurrenceDao = db.issuedOccurrenceDao(),
            durableOperationIntentDao = db.durableOperationIntentDao(),
            alarmDao = db.alarmDao(),
            scheduleAuthorityDao = db.scheduleAuthorityDao()
        )
        val tElectRefire = snoozeTarget + 45_000L
        val eElectRefire = eElectB + 345_000L
        val eB3 = bridge3.electForegroundOwner(tElectRefire, eElectRefire, baseBootCount)
            as LifoForegroundElectionResult.ForegroundOwner
        assertEquals("RUNNING", eB3.session.fgTimerState)
        assertEquals(0L, eB3.session.fgAccumulatedElapsedMs)
        assertEquals(eElectRefire, eB3.session.fgSegmentStartElapsedMs)
    }

    // F43 Regression: Background SnoozeRefire & WakeCheckTimeout (and concurrent admission race during non-deferred refire) do NOT accrue FG elapsed time
    @Test
    fun F43_backgroundSnoozeRefireAndWakeCheckTimeoutDoNotAccrueElapsedTime() = runBlocking {
        // 1. Background SnoozeRefire while B holds FIRING FG
        val alarmA = sampleAlarm(9441L, wakeConfirmEnabled = true)
        val alarmB = sampleAlarm(9442L)
        val sA = admit(alarmA, triggerMs = baseNowMs)
        val eA = activeBridge.electForegroundOwner(baseNowMs, baseElapsedMs, baseBootCount)
            as LifoForegroundElectionResult.ForegroundOwner

        val snoozeTargetA = baseNowMs + 300_000L
        val (sASnoozed, tokenA) = snoozeWithWitness(
            sA,
            nowMs = baseNowMs + 20_000L,
            elapsedMs = baseElapsedMs + 20_000L,
            snoozeTargetMs = snoozeTargetA,
            expectedOwnerLease = eA.ownerLease
        )

        val sB = admit(alarmB, triggerMs = baseNowMs + 50_000L, elapsedMs = baseElapsedMs + 50_000L)
        val eB = activeBridge.electForegroundOwner(baseNowMs + 50_000L, baseElapsedMs + 50_000L, baseBootCount)
            as LifoForegroundElectionResult.ForegroundOwner
        assertEquals(sB.sessionId, eB.session.sessionId)

        val refireA = activeBridge.onSnoozeRefire(
            BridgeSnoozeRefireRequest(
                alarmId = alarmA.id,
                scheduledAtEpochMs = snoozeTargetA,
                expectedGeneration = sASnoozed.generation,
                expectedRevision = sASnoozed.revision,
                expectedVersion = sASnoozed.sessionVersion,
                expectedSessionId = sASnoozed.sessionId,
                nowWallClockMs = snoozeTargetA,
                elapsedRealtimeMs = baseElapsedMs + 300_000L,
                bootCount = baseBootCount,
                incomingIssueToken = tokenA
            )
        ) as SessionBridgeOutcome.CanonicalResult
        val sARefired = (refireA.outcome as SessionTransitionOutcome.Success).session
        assertEquals("PAUSED_BG", sARefired.fgTimerState)
        assertEquals(0L, sARefired.fgAccumulatedElapsedMs)
        assertEquals(-1L, sARefired.fgSegmentStartElapsedMs)

        // Subsequent election 180s later while B still owns FG -> A stays PAUSED_BG with 0L elapsed
        activeBridge.electForegroundOwner(snoozeTargetA + 180_000L, baseElapsedMs + 480_000L, baseBootCount)
        val aRoom1 = repository.getSessionById(sA.sessionId)!!
        assertEquals("PAUSED_BG", aRoom1.fgTimerState)
        assertEquals(0L, aRoom1.fgAccumulatedElapsedMs)
        assertEquals(-1L, aRoom1.fgSegmentStartElapsedMs)

        // 2. Background WakeCheckTimeout while B holds SNOOZED Logical FG
        // Dismiss B temporarily? No, first transition A to WAKE_CHECK_ACTIVE while A is in background?
        // Stop B, put A into WAKE_CHECK_ACTIVE (as FG), then admit C & snooze C so C holds SNOOZED Logical FG above A!
        activeBridge.onStop(
            BridgeTerminalRequest(
                sessionId = eB.session.sessionId,
                expectedVersion = eB.session.sessionVersion,
                expectedState = eB.session.sessionState,
                expectedAdmissionKey = eB.session.admissionKey,
                expectedGeneration = eB.session.generation,
                expectedRevision = eB.session.revision,
                nowWallClockMs = snoozeTargetA + 190_000L,
                elapsedRealtimeMs = baseElapsedMs + 490_000L,
                bootCount = baseBootCount,
                expectedOwnerLease = eB.ownerLease
            )
        )
        val eAPromoted = activeBridge.electForegroundOwner(snoozeTargetA + 190_000L, baseElapsedMs + 490_000L, baseBootCount)
            as LifoForegroundElectionResult.ForegroundOwner
        assertEquals(sA.sessionId, eAPromoted.session.sessionId)
        assertEquals("RUNNING", eAPromoted.session.fgTimerState)
        assertEquals(0L, eAPromoted.session.fgAccumulatedElapsedMs)

        val stopToWcA = (activeBridge.onStop(
            BridgeTerminalRequest(
                sessionId = eAPromoted.session.sessionId,
                expectedVersion = eAPromoted.session.sessionVersion,
                expectedState = eAPromoted.session.sessionState,
                expectedAdmissionKey = eAPromoted.session.admissionKey,
                expectedGeneration = eAPromoted.session.generation,
                expectedRevision = eAPromoted.session.revision,
                nowWallClockMs = snoozeTargetA + 200_000L,
                elapsedRealtimeMs = baseElapsedMs + 500_000L,
                bootCount = baseBootCount,
                expectedOwnerLease = eAPromoted.ownerLease
            )
        ) as SessionBridgeOutcome.CanonicalResult).outcome as SessionTransitionOutcome.Success
        val wcActiveA = ((activeBridge.onActivateWakeCheck(
            BridgeTerminalRequest(
                sessionId = stopToWcA.session.sessionId,
                expectedVersion = stopToWcA.session.sessionVersion,
                expectedState = stopToWcA.session.sessionState,
                expectedAdmissionKey = stopToWcA.session.admissionKey,
                expectedGeneration = stopToWcA.session.generation,
                expectedRevision = stopToWcA.session.revision,
                nowWallClockMs = stopToWcA.session.refireEpochMs,
                elapsedRealtimeMs = baseElapsedMs + 500_000L + (stopToWcA.session.refireEpochMs - (snoozeTargetA + 200_000L)),
                bootCount = baseBootCount
            )
        ) as SessionBridgeOutcome.CanonicalResult).outcome as SessionTransitionOutcome.Success).session

        // Admit & Snooze C above A so C holds SNOOZED Logical FG
        val tC = wcActiveA.updatedAtEpochMs + 5_000L
        val eCBase = baseElapsedMs + (tC - baseNowMs)
        val sC = admit(sampleAlarm(9443L), triggerMs = tC, nowMs = tC, elapsedMs = eCBase)
        val eC = activeBridge.electForegroundOwner(tC, eCBase, baseBootCount)
            as LifoForegroundElectionResult.ForegroundOwner
        val (sCSnoozed, _) = snoozeWithWitness(
            sC,
            nowMs = tC + 5_000L,
            elapsedMs = eCBase + 5_000L,
            snoozeTargetMs = tC + 600_000L,
            expectedOwnerLease = eC.ownerLease
        )

        // Trigger WakeCheckTimeout on background A while C holds SNOOZED Logical FG
        val tWcTimeout = wcActiveA.wakeCheckDeadlineEpochMs + 1_000L
        val eWcTimeout = wcActiveA.wakeCheckDeadlineElapsedMs + 1_000L
        val wcTimeoutA = ((activeBridge.onWakeCheckTimeout(
            BridgeTerminalRequest(
                sessionId = wcActiveA.sessionId,
                expectedVersion = wcActiveA.sessionVersion,
                expectedState = wcActiveA.sessionState,
                expectedAdmissionKey = wcActiveA.admissionKey,
                expectedGeneration = wcActiveA.generation,
                expectedRevision = wcActiveA.revision,
                nowWallClockMs = tWcTimeout,
                elapsedRealtimeMs = eWcTimeout,
                bootCount = baseBootCount
            )
        ) as SessionBridgeOutcome.CanonicalResult).outcome as SessionTransitionOutcome.Success).session
        assertEquals(AlarmSessionState.FIRING.name, wcTimeoutA.sessionState)
        assertEquals("PAUSED_BG", wcTimeoutA.fgTimerState)
        assertEquals(0L, wcTimeoutA.fgAccumulatedElapsedMs)
        assertEquals(-1L, wcTimeoutA.fgSegmentStartElapsedMs)

        // Election 60s later keeps SNOOZED C as Logical FG and A stays PAUSED_BG with 0L elapsed
        val eWhileCSnoozed = activeBridge.electForegroundOwner(tWcTimeout + 60_000L, eWcTimeout + 60_000L, baseBootCount)
            as LifoForegroundElectionResult.ForegroundOwner
        assertEquals(sCSnoozed.sessionId, eWhileCSnoozed.session.sessionId)
        assertEquals("PAUSED_BG", repository.getSessionById(sA.sessionId)?.fgTimerState)
        assertEquals(0L, repository.getSessionById(sA.sessionId)?.fgAccumulatedElapsedMs)

        // 3. Direct engine non-deferred SnoozeRefire (deferFgTimerStartUntilElection = false) racing with concurrent D admission -> demotes to PAUSED_BG!
        activeBridge.onStop(
            BridgeTerminalRequest(
                sessionId = eWhileCSnoozed.session.sessionId,
                expectedVersion = eWhileCSnoozed.session.sessionVersion,
                expectedState = eWhileCSnoozed.session.sessionState,
                expectedAdmissionKey = eWhileCSnoozed.session.admissionKey,
                expectedGeneration = eWhileCSnoozed.session.generation,
                expectedRevision = eWhileCSnoozed.session.revision,
                nowWallClockMs = tWcTimeout + 70_000L,
                elapsedRealtimeMs = eWcTimeout + 70_000L,
                bootCount = baseBootCount,
                expectedOwnerLease = eWhileCSnoozed.ownerLease
            )
        )
        val eA3 = activeBridge.electForegroundOwner(tWcTimeout + 70_000L, eWcTimeout + 70_000L, baseBootCount)
            as LifoForegroundElectionResult.ForegroundOwner
        val snoozeTargetA2 = tWcTimeout + 370_000L
        val (sASnoozed2, _) = snoozeWithWitness(
            eA3.session,
            nowMs = tWcTimeout + 75_000L,
            elapsedMs = eWcTimeout + 75_000L,
            snoozeTargetMs = snoozeTargetA2,
            expectedOwnerLease = eA3.ownerLease
        )

        val alarmD = sampleAlarm(9444L)
        db.alarmDao().insert(alarmD)
        val enteredHook = CompletableDeferred<Unit>()
        val releaseHook = CompletableDeferred<Unit>()
        engine.testBeforeCasCommitHook = {
            enteredHook.complete(Unit)
            releaseHook.await()
        }
        val refireRaceDeferred = async(Dispatchers.Default) {
            engine.transitionSession(
                sessionId = sASnoozed2.sessionId,
                event = AlarmSessionEvent.SnoozeRefire(snoozeTargetA2, deferFgTimerStartUntilElection = false),
                expectedVersion = sASnoozed2.sessionVersion,
                expectedState = sASnoozed2.sessionState,
                expectedAdmissionKey = sASnoozed2.admissionKey,
                expectedGeneration = sASnoozed2.generation,
                expectedRevision = sASnoozed2.revision,
                currentWallClockMs = snoozeTargetA2,
                currentElapsedRealtimeMs = eWcTimeout + 370_000L,
                currentBootCount = baseBootCount
            )
        }
        withTimeout(5_000L) { enteredHook.await() }

        val secondEngine = AlarmSessionTransitionEngine(repository)
        val sD = (secondEngine.admitSession(
            AlarmSessionInactiveAdapter.createAdmitEvent(
                alarm = alarmD,
                settings = AppSettings(autoSilenceMinutes = 10),
                effectiveNormalAutoSilenceMinutes = 10,
                fireId = "fire_f43_d_9444",
                occurrenceKey = com.sysadmindoc.alarmclock.data.model.AlarmOccurrenceId.fromAlarm(alarmD, snoozeTargetA2 + 1_000L).key,
                canonicalBaseTriggerMs = snoozeTargetA2 + 1_000L,
                scheduledTargetEpochMs = snoozeTargetA2 + 1_000L,
                nowEpochMs = snoozeTargetA2 + 1_000L,
                elapsedRealtimeMs = eWcTimeout + 371_000L,
                bootCount = baseBootCount
            )
        ) as SessionTransitionOutcome.Success).session

        releaseHook.complete(Unit)
        val raceRes = withTimeout(5_000L) { refireRaceDeferred.await() } as SessionTransitionOutcome.Success
        engine.testBeforeCasCommitHook = null

        assertEquals(AlarmSessionState.FIRING.name, raceRes.session.sessionState)
        assertEquals("PAUSED_BG", raceRes.session.fgTimerState)
        assertEquals(0L, raceRes.session.fgAccumulatedElapsedMs)
        assertEquals(-1L, raceRes.session.fgSegmentStartElapsedMs)
        assertEquals(AlarmSessionState.FIRING.name, repository.getSessionById(sD.sessionId)?.sessionState)
    }
}

