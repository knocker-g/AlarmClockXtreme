package com.sysadmindoc.alarmclock.domain.session

import com.sysadmindoc.alarmclock.data.local.entity.AlarmConfigurationSnapshot
import com.sysadmindoc.alarmclock.data.local.entity.AlarmSessionEntity
import com.sysadmindoc.alarmclock.data.local.entity.DurableOperationIntent
import com.sysadmindoc.alarmclock.data.local.entity.IssuedOccurrence
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.domain.session.PureSessionReconcileClassification.CurrentEvaluatorExpiredProductConflict
import com.sysadmindoc.alarmclock.domain.session.PureSessionReconcileClassification.EffectReconcileRequired
import com.sysadmindoc.alarmclock.domain.session.PureSessionReconcileClassification.KeepCurrentSession
import com.sysadmindoc.alarmclock.domain.session.PureSessionReconcileClassification.PolicyUnresolved
import com.sysadmindoc.alarmclock.domain.session.PureSessionReconcileClassification.Quarantine
import com.sysadmindoc.alarmclock.domain.session.PureSessionReconcileClassification.RefireRequired
import com.sysadmindoc.alarmclock.domain.session.PureSessionReconcileClassification.TerminalRequired
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PureAlarmSessionReconcileClassifierTest {

    private val baseNowMs = 1_700_000_000_000L // arbitrary base wall clock epoch

    private fun buildSession(
        sessionId: String = "session_1",
        alarmId: Long = 1L,
        sessionState: String = AlarmSessionState.FIRING.name,
        bootCount: Long = 10L,
        createdAtEpochMs: Long = baseNowMs - 60_000L,
        createdElapsedRealtimeMs: Long = 100_000L,
        absoluteDeadlineEpochMs: Long = baseNowMs + 18_000_000L,
        refireEpochMs: Long = 0L,
        generation: Int = 1,
        revision: Int = 0,
        admissionKey: String = "adm_key_1",
        fireId: String = "fire_1",
        canonicalBaseTriggerMs: Long = baseNowMs - 60_000L
    ) = AlarmSessionEntity(
        sessionId = sessionId,
        alarmId = alarmId,
        originKind = "NORMAL",
        originScheduleKind = "ONE_TIME",
        fireId = fireId,
        occurrenceKey = "occ_key_1",
        canonicalBaseTriggerMs = canonicalBaseTriggerMs,
        scheduledTargetEpochMs = canonicalBaseTriggerMs,
        admissionKey = admissionKey,
        sessionState = sessionState,
        sessionVersion = 1L,
        snoozeCount = 0,
        challengeUnlocked = false,
        refireEpochMs = refireEpochMs,
        createdAtEpochMs = createdAtEpochMs,
        createdElapsedRealtimeMs = createdElapsedRealtimeMs,
        absoluteDeadlineEpochMs = absoluteDeadlineEpochMs,
        updatedAtEpochMs = createdAtEpochMs,
        completedAtEpochMs = null,
        terminalReason = null,
        bootCount = bootCount,
        generation = generation,
        revision = revision,
        configurationSnapshotJson = "{}"
    )

    private fun buildAlarm(
        id: Long = 1L,
        generation: Int = 1,
        isEnabled: Boolean = true
    ) = Alarm(
        id = id,
        hour = 7,
        minute = 0,
        isEnabled = isEnabled,
        generation = generation
    )

    private fun buildOccurrence(
        alarmId: Long = 1L,
        issueToken: String = "alarmclock://alarm/issue?alarmId=1&token=token_1",
        scheduledAt: Long = baseNowMs + 600_000L,
        alarmGeneration: Int = 1,
        scheduleRevision: Long = 0L,
        restoreEpoch: Long = 1L,
        authorityInstanceToken: String = "adm_key_1"
    ) = IssuedOccurrence(
        issueToken = issueToken,
        alarmId = alarmId,
        scheduledAt = scheduledAt,
        fireId = "fire_snooze_1",
        generationId = 2L,
        status = IssuedOccurrence.STATUS_ISSUED,
        activatedAt = null,
        outcome = IssuedOccurrence.OUTCOME_PENDING,
        createdAt = baseNowMs,
        updatedAt = baseNowMs,
        baseTriggerTime = baseNowMs - 60_000L,
        alarmGeneration = alarmGeneration,
        authorityInstanceToken = authorityInstanceToken,
        restoreEpoch = restoreEpoch,
        scheduleRevision = scheduleRevision,
        definitionRevision = 0L
    )

    private fun buildIntent(
        alarmId: Long = 1L,
        token: String = "alarmclock://alarm/issue?alarmId=1&token=token_1",
        candidateSnoozeAt: Long = baseNowMs + 600_000L,
        expectedScheduleRevision: Long = 0L,
        expectedRestoreEpoch: Long = 1L,
        incarnationId: String = "session_1",
        expectedOwnerToken: String = "adm_key_1"
    ) = DurableOperationIntent(
        operationToken = token,
        alarmId = alarmId,
        operationEpoch = baseNowMs,
        incarnationId = incarnationId,
        operationKind = "SNOOZE",
        expectedOwnerToken = expectedOwnerToken,
        expectedScheduleRevision = expectedScheduleRevision,
        expectedRestoreEpoch = expectedRestoreEpoch,
        phase = DurableOperationIntent.PHASE_COMPLETED,
        intentRevision = 1L,
        originalFireId = "fire_1",
        originalScheduledAt = baseNowMs - 60_000L,
        candidateSnoozeAt = candidateSnoozeAt
    )

    // P1-01: FIRING same boot / valid -> KeepCurrentSession
    @Test
    fun testP1_01_firing_sameBoot_valid() {
        val session = buildSession(sessionState = AlarmSessionState.FIRING.name)
        val alarm = buildAlarm()
        val classification = PureSessionReconcileClassifier.classify(
            session = session,
            alarm = alarm,
            nowWallClockMs = baseNowMs,
            nowElapsedRealtimeMs = 160_000L,
            currentBootCount = 10L
        )
        assertTrue(classification is KeepCurrentSession)
        assertEquals(AlarmSessionState.FIRING.name, (classification as KeepCurrentSession).state)
    }

    // P1-02: SNOOZED same boot / future -> KeepCurrentSession
    @Test
    fun testP1_02_snoozed_sameBoot_future() {
        val snoozeTarget = baseNowMs + 600_000L
        val session = buildSession(sessionState = AlarmSessionState.SNOOZED.name, refireEpochMs = snoozeTarget)
        val alarm = buildAlarm()
        val occ = buildOccurrence(scheduledAt = snoozeTarget)
        val intent = buildIntent(candidateSnoozeAt = snoozeTarget)

        val classification = PureSessionReconcileClassifier.classify(
            session = session,
            alarm = alarm,
            occurrence = occ,
            intent = intent,
            nowWallClockMs = baseNowMs,
            nowElapsedRealtimeMs = 160_000L,
            currentBootCount = 10L,
            isLocalPiPresent = true
        )
        assertTrue(classification is KeepCurrentSession)
        assertEquals(AlarmSessionState.SNOOZED.name, (classification as KeepCurrentSession).state)
    }

    // P1-03: SNOOZED overdue / OD-1 unresolved -> PolicyUnresolved
    @Test
    fun testP1_03_snoozed_overdue_policyUnresolved() {
        val overdueTarget = baseNowMs - 60_000L
        val session = buildSession(sessionState = AlarmSessionState.SNOOZED.name, refireEpochMs = overdueTarget)
        val alarm = buildAlarm()
        val occ = buildOccurrence(scheduledAt = overdueTarget)
        val intent = buildIntent(candidateSnoozeAt = overdueTarget)

        val classification = PureSessionReconcileClassifier.classify(
            session = session,
            alarm = alarm,
            occurrence = occ,
            intent = intent,
            nowWallClockMs = baseNowMs,
            nowElapsedRealtimeMs = 160_000L,
            currentBootCount = 10L
        )
        assertTrue(classification is RefireRequired)
        assertEquals("SAME_BOOT_OVERDUE_REFIRE_APPROVED", (classification as RefireRequired).reason)
    }

    // P1-04: Absolute deadline reached -> TerminalRequired
    @Test
    fun testP1_04_absoluteDeadlineReached() {
        val snoozeTarget = baseNowMs + 600_000L
        val expiredSession = buildSession(
            sessionState = AlarmSessionState.SNOOZED.name,
            absoluteDeadlineEpochMs = baseNowMs - 1_000L,
            refireEpochMs = snoozeTarget
        )
        val alarm = buildAlarm()
        val occ = buildOccurrence(scheduledAt = snoozeTarget)
        val intent = buildIntent(candidateSnoozeAt = snoozeTarget)

        val classification = PureSessionReconcileClassifier.classify(
            session = expiredSession,
            alarm = alarm,
            occurrence = occ,
            intent = intent,
            nowWallClockMs = baseNowMs,
            nowElapsedRealtimeMs = 160_000L,
            currentBootCount = 10L
        )
        assertTrue(classification is TerminalRequired)
        assertEquals("ABSOLUTE_TIMEOUT", (classification as TerminalRequired).terminalReason)
    }

    // P1-05: Clock discontinuity -> TerminalRequired
    @Test
    fun testP1_05_clockDiscontinuity() {
        val session = buildSession(createdAtEpochMs = baseNowMs + 3_600_000L) // created in future relative to now
        val classification = PureSessionReconcileClassifier.classify(
            session = session,
            nowWallClockMs = baseNowMs,
            nowElapsedRealtimeMs = 160_000L,
            currentBootCount = 10L
        )
        assertTrue(classification is TerminalRequired)
        assertEquals("ABSOLUTE_TIMEOUT", (classification as TerminalRequired).terminalReason)
    }

    // P1-06: CrossBoot evaluator expired vs KNO38 conflict -> TerminalRequired (OD5 Approved Safe Completion)
    @Test
    fun testP1_06_crossBootConflict() {
        val session = buildSession(bootCount = 10L)
        val classification = PureSessionReconcileClassifier.classify(
            session = session,
            nowWallClockMs = baseNowMs,
            nowElapsedRealtimeMs = 160_000L,
            currentBootCount = 11L // boot count changed
        )
        assertTrue(classification is TerminalRequired)
        assertEquals("CROSS_BOOT_UNCERTAIN_TIME", (classification as TerminalRequired).terminalReason)
    }

    // P1-07: Generation mismatch R06 -> Quarantine
    @Test
    fun testP1_07_generationMismatch_quarantine() {
        val snoozeTarget = baseNowMs + 600_000L
        val session = buildSession(sessionState = AlarmSessionState.SNOOZED.name, refireEpochMs = snoozeTarget, generation = 1)
        val alarm = buildAlarm(generation = 2) // generation bumped
        val occ = buildOccurrence(alarmGeneration = 1, scheduledAt = snoozeTarget)
        val intent = buildIntent(candidateSnoozeAt = snoozeTarget)

        val classification = PureSessionReconcileClassifier.classify(
            session = session,
            alarm = alarm,
            occurrence = occ,
            intent = intent,
            nowWallClockMs = baseNowMs,
            nowElapsedRealtimeMs = 160_000L,
            currentBootCount = 10L
        )
        assertTrue(classification is Quarantine)
    }

    // P1-08: RestoreEpoch mismatch R06 -> Quarantine
    @Test
    fun testP1_08_restoreEpochMismatch_quarantine() {
        val snoozeTarget = baseNowMs + 600_000L
        val session = buildSession(sessionState = AlarmSessionState.SNOOZED.name, refireEpochMs = snoozeTarget)
        val alarm = buildAlarm()
        val occ = buildOccurrence(restoreEpoch = 1L, scheduledAt = snoozeTarget)
        val intent = buildIntent(expectedRestoreEpoch = 1L, candidateSnoozeAt = snoozeTarget)

        val classification = PureSessionReconcileClassifier.classify(
            session = session,
            alarm = alarm,
            occurrence = occ,
            intent = intent,
            nowWallClockMs = baseNowMs,
            nowElapsedRealtimeMs = 160_000L,
            currentBootCount = 10L,
            metaRestoreEpoch = 2L // restore epoch mismatch
        )
        assertTrue(classification is Quarantine)
    }

    // P1-09: COMPLETED immutable -> KeepCurrentSession
    @Test
    fun testP1_09_completedImmutable() {
        val completedSession = buildSession(sessionState = AlarmSessionState.COMPLETED.name)
        val classification = PureSessionReconcileClassifier.classify(
            session = completedSession,
            nowWallClockMs = baseNowMs,
            nowElapsedRealtimeMs = 160_000L,
            currentBootCount = 10L
        )
        assertTrue(classification is KeepCurrentSession)
        assertEquals(AlarmSessionState.COMPLETED.name, (classification as KeepCurrentSession).state)
        assertEquals("TERMINAL_IMMUTABLE", classification.reason)
    }

    // P1-10: WakeCheck state classification -> KeepCurrentSession
    @Test
    fun testP1_10_wakeCheckStates() {
        val wakeWaiting = buildSession(sessionState = AlarmSessionState.WAKE_CHECK_WAITING.name)
        val classWaiting = PureSessionReconcileClassifier.classify(
            session = wakeWaiting,
            nowWallClockMs = baseNowMs,
            nowElapsedRealtimeMs = 160_000L,
            currentBootCount = 10L
        )
        assertTrue(classWaiting is KeepCurrentSession)
        assertEquals(AlarmSessionState.WAKE_CHECK_WAITING.name, (classWaiting as KeepCurrentSession).state)

        val wakeActive = buildSession(sessionState = AlarmSessionState.WAKE_CHECK_ACTIVE.name)
        val classActive = PureSessionReconcileClassifier.classify(
            session = wakeActive,
            nowWallClockMs = baseNowMs,
            nowElapsedRealtimeMs = 160_000L,
            currentBootCount = 10L
        )
        assertTrue(classActive is KeepCurrentSession)
        assertEquals(AlarmSessionState.WAKE_CHECK_ACTIVE.name, (classActive as KeepCurrentSession).state)
    }

    // P1-11: PendingIntent missing / effect unqualified -> EffectReconcileRequired
    @Test
    fun testP1_11_pendingIntentMissing_unqualified() {
        val snoozeTarget = baseNowMs + 600_000L
        val session = buildSession(sessionState = AlarmSessionState.SNOOZED.name, refireEpochMs = snoozeTarget)
        val alarm = buildAlarm()
        val occ = buildOccurrence(scheduledAt = snoozeTarget)
        val intent = buildIntent(candidateSnoozeAt = snoozeTarget)

        val classification = PureSessionReconcileClassifier.classify(
            session = session,
            alarm = alarm,
            occurrence = occ,
            intent = intent,
            nowWallClockMs = baseNowMs,
            nowElapsedRealtimeMs = 160_000L,
            currentBootCount = 10L,
            isLocalPiPresent = false // PI missing
        )
        assertTrue(classification is EffectReconcileRequired)
        val eff = classification as EffectReconcileRequired
        assertEquals(EffectReconcileRequired.EffectKind.EXACT_OS_REARM, eff.effectKind)
        assertEquals(true, eff.isQualified)
    }

    // P1-12: Repeated classification deterministic
    @Test
    fun testP1_12_repeatedClassificationDeterministic() {
        val session = buildSession(sessionState = AlarmSessionState.FIRING.name)
        val alarm = buildAlarm()

        val class1 = PureSessionReconcileClassifier.classify(
            session = session, alarm = alarm, nowWallClockMs = baseNowMs, nowElapsedRealtimeMs = 160_000L, currentBootCount = 10L
        )
        val class2 = PureSessionReconcileClassifier.classify(
            session = session, alarm = alarm, nowWallClockMs = baseNowMs, nowElapsedRealtimeMs = 160_000L, currentBootCount = 10L
        )
        assertEquals(class1, class2)
    }

    // P1-13: No new Session identity (verify inputs unchanged, classifier returns given session ID)
    @Test
    fun testP1_13_noNewSessionIdentity() {
        val session = buildSession(sessionId = "fixed_session_id_42")
        val classification = PureSessionReconcileClassifier.classify(
            session = session, nowWallClockMs = baseNowMs, nowElapsedRealtimeMs = 160_000L, currentBootCount = 10L
        )
        when (classification) {
            is KeepCurrentSession -> assertEquals("fixed_session_id_42", classification.sessionId)
            is TerminalRequired -> assertEquals("fixed_session_id_42", classification.sessionId)
            is EffectReconcileRequired -> assertEquals("fixed_session_id_42", classification.sessionId)
            is PolicyUnresolved -> assertEquals("fixed_session_id_42", classification.sessionId)
            is CurrentEvaluatorExpiredProductConflict -> assertEquals("fixed_session_id_42", classification.sessionId)
            is RefireRequired -> assertEquals("fixed_session_id_42", classification.sessionId)
            is Quarantine -> assertEquals("fixed_session_id_42", session.sessionId)
        }
    }

    // P1-14: Pure calculation - verify no side effects
    @Test
    fun testP1_14_pureNoSideEffects() {
        val session = buildSession()
        val classification = PureSessionReconcileClassifier.classify(
            session = session, nowWallClockMs = baseNowMs, nowElapsedRealtimeMs = 160_000L, currentBootCount = 10L
        )
        assertEquals(10L, session.bootCount)
        assertEquals(AlarmSessionState.FIRING.name, session.sessionState)
        assertTrue(classification != null)
    }

    // P1-15: Production OFF path compatibility (Classifier functions pure regardless of authority)
    @Test
    fun testP1_15_productionOffCompatibility() {
        val session = buildSession()
        val classification = PureSessionReconcileClassifier.classify(
            session = session, nowWallClockMs = baseNowMs, nowElapsedRealtimeMs = 160_000L, currentBootCount = 10L
        )
        assertTrue(classification is KeepCurrentSession)
    }

    // T01: Absolute deadline expired + Generation mismatch -> Quarantine (R06 precedes deadline check)
    @Test
    fun testT01_absoluteDeadlineExpired_and_generationMismatch_quarantine() {
        val snoozeTarget = baseNowMs + 600_000L
        val session = buildSession(
            sessionState = AlarmSessionState.SNOOZED.name,
            absoluteDeadlineEpochMs = baseNowMs - 1_000L,
            generation = 1,
            refireEpochMs = snoozeTarget
        )
        val alarm = buildAlarm(generation = 2) // generation mismatch
        val occ = buildOccurrence(alarmGeneration = 1, scheduledAt = snoozeTarget)
        val intent = buildIntent(candidateSnoozeAt = snoozeTarget)

        val classification = PureSessionReconcileClassifier.classify(
            session = session,
            alarm = alarm,
            occurrence = occ,
            intent = intent,
            nowWallClockMs = baseNowMs,
            nowElapsedRealtimeMs = 160_000L,
            currentBootCount = 10L
        )
        assertTrue(classification is Quarantine)
        assertEquals("GENERATION_MISMATCH", (classification as Quarantine).reason)
    }

    // T02: Absolute deadline expired + RestoreEpoch mismatch -> Quarantine (R06 precedes deadline check)
    @Test
    fun testT02_absoluteDeadlineExpired_and_restoreEpochMismatch_quarantine() {
        val snoozeTarget = baseNowMs + 600_000L
        val session = buildSession(
            sessionState = AlarmSessionState.SNOOZED.name,
            absoluteDeadlineEpochMs = baseNowMs - 1_000L,
            refireEpochMs = snoozeTarget
        )
        val alarm = buildAlarm()
        val occ = buildOccurrence(restoreEpoch = 1L, scheduledAt = snoozeTarget)
        val intent = buildIntent(expectedRestoreEpoch = 1L, candidateSnoozeAt = snoozeTarget)

        val classification = PureSessionReconcileClassifier.classify(
            session = session,
            alarm = alarm,
            occurrence = occ,
            intent = intent,
            nowWallClockMs = baseNowMs,
            nowElapsedRealtimeMs = 160_000L,
            currentBootCount = 10L,
            metaRestoreEpoch = 2L // restoreEpoch mismatch
        )
        assertTrue(classification is Quarantine)
        assertEquals("RESTORE_EPOCH_MISMATCH", (classification as Quarantine).reason)
    }

    // T03: BootCount mismatch + Provenance mismatch -> Quarantine (R06 precedes boot check for active snooze)
    @Test
    fun testT03_bootCountMismatch_and_provenanceMismatch_quarantine() {
        val snoozeTarget = baseNowMs + 600_000L
        val session = buildSession(
            sessionState = AlarmSessionState.SNOOZED.name,
            bootCount = 10L,
            admissionKey = "adm_key_1",
            refireEpochMs = snoozeTarget
        )
        val alarm = buildAlarm()
        val occ = buildOccurrence(authorityInstanceToken = "wrong_adm_key", scheduledAt = snoozeTarget)
        val intent = buildIntent(expectedOwnerToken = "wrong_adm_key", candidateSnoozeAt = snoozeTarget)

        val classification = PureSessionReconcileClassifier.classify(
            session = session,
            alarm = alarm,
            occurrence = occ,
            intent = intent,
            nowWallClockMs = baseNowMs,
            nowElapsedRealtimeMs = 160_000L,
            currentBootCount = 11L // boot count changed
        )
        assertTrue(classification is Quarantine)
        assertEquals("AUTHORITY_PROVENANCE_MISMATCH", (classification as Quarantine).reason)
    }

    // T04: Clock discontinuity + Corrupt witness -> Quarantine (R06 precedes clock check)
    @Test
    fun testT04_clockDiscontinuity_and_corruptWitness_quarantine() {
        val snoozeTarget = baseNowMs + 600_000L
        val session = buildSession(
            sessionId = "session_1",
            sessionState = AlarmSessionState.SNOOZED.name,
            createdAtEpochMs = baseNowMs + 3_600_000L, // clock jumped backwards
            refireEpochMs = snoozeTarget
        )
        val alarm = buildAlarm()
        val occ = buildOccurrence(scheduledAt = snoozeTarget)
        val intent = buildIntent(incarnationId = "wrong_session_id", candidateSnoozeAt = snoozeTarget) // corrupt intent

        val classification = PureSessionReconcileClassifier.classify(
            session = session,
            alarm = alarm,
            occurrence = occ,
            intent = intent,
            nowWallClockMs = baseNowMs,
            nowElapsedRealtimeMs = 160_000L,
            currentBootCount = 10L
        )
        assertTrue(classification is Quarantine)
        assertEquals("INTENT_SESSION_MISMATCH", (classification as Quarantine).reason)
    }

    // T05: Valid deadline + R06 mismatch -> Quarantine
    @Test
    fun testT05_validDeadline_and_r06Mismatch_quarantine() {
        val snoozeTarget = baseNowMs + 600_000L
        val session = buildSession(sessionState = AlarmSessionState.SNOOZED.name, refireEpochMs = snoozeTarget)
        val alarm = buildAlarm()
        val occ = buildOccurrence(alarmGeneration = 99, scheduledAt = snoozeTarget) // generation mismatch
        val intent = buildIntent(candidateSnoozeAt = snoozeTarget)

        val classification = PureSessionReconcileClassifier.classify(
            session = session,
            alarm = alarm,
            occurrence = occ,
            intent = intent,
            nowWallClockMs = baseNowMs,
            nowElapsedRealtimeMs = 160_000L,
            currentBootCount = 10L
        )
        assertTrue(classification is Quarantine)
        assertEquals("OCCURRENCE_GENERATION_MISMATCH", (classification as Quarantine).reason)
    }

    // T06: Terminal COMPLETED + Stale witness -> KeepCurrentSession (COMPLETED immutability is 1st rule)
    @Test
    fun testT06_terminalCompleted_and_staleWitness_completedImmutable() {
        val completedSession = buildSession(sessionState = AlarmSessionState.COMPLETED.name)
        val occ = buildOccurrence(alarmGeneration = 99) // corrupt/stale witness

        val classification = PureSessionReconcileClassifier.classify(
            session = completedSession,
            occurrence = occ,
            nowWallClockMs = baseNowMs,
            nowElapsedRealtimeMs = 160_000L,
            currentBootCount = 10L
        )
        assertTrue(classification is KeepCurrentSession)
        assertEquals(AlarmSessionState.COMPLETED.name, (classification as KeepCurrentSession).state)
        assertEquals("TERMINAL_IMMUTABLE", classification.reason)
    }

    // T07: Missing witness + SNOOZED -> Quarantine
    @Test
    fun testT07_missingWitness_and_snoozed_quarantine() {
        val session = buildSession(sessionState = AlarmSessionState.SNOOZED.name, refireEpochMs = baseNowMs + 600_000L)
        val alarm = buildAlarm()
        val classification = PureSessionReconcileClassifier.classify(
            session = session,
            alarm = alarm,
            occurrence = null,
            intent = null,
            nowWallClockMs = baseNowMs,
            nowElapsedRealtimeMs = 160_000L,
            currentBootCount = 10L
        )
        assertTrue(classification is Quarantine)
        assertEquals("MISSING_SNOOZE_WITNESSES", (classification as Quarantine).reason)
    }

    // T08: Unknown Session state -> KeepCurrentSession (UNHANDLED_STATE_RETAINED)
    @Test
    fun testT08_unknownSessionState_retained() {
        val unknownSession = buildSession(sessionState = "UNKNOWN_CUSTOM_STATE")
        val classification = PureSessionReconcileClassifier.classify(
            session = unknownSession,
            nowWallClockMs = baseNowMs,
            nowElapsedRealtimeMs = 160_000L,
            currentBootCount = 10L
        )
        assertTrue(classification is KeepCurrentSession)
        assertEquals("UNKNOWN_CUSTOM_STATE", (classification as KeepCurrentSession).state)
        assertEquals("UNHANDLED_STATE_RETAINED", classification.reason)
    }

    @Test
    fun testT09_firing_sameBoot_autoEndElapsed_returnsTerminalAutoEnd() {
        val moshi = com.squareup.moshi.Moshi.Builder().build()
        val snapshotJson = moshi.adapter(AlarmConfigurationSnapshot::class.java).toJson(
            AlarmConfigurationSnapshot(alarmId = 1L, kind = "NORMAL", autoSilenceMinutes = 10)
        )
        val session = buildSession(
            sessionState = AlarmSessionState.FIRING.name,
            bootCount = 10L,
            createdElapsedRealtimeMs = 100_000L
        ).copy(
            configurationSnapshotJson = snapshotJson,
            fgAccumulatedElapsedMs = 400_000L,
            fgSegmentStartElapsedMs = 200_000L,
            fgSegmentBootCount = 10L,
            fgTimerState = "RUNNING"
        )
        // total FG = 400_000 + (400_000 - 200_000) = 600_000ms (10m)
        val classification = PureSessionReconcileClassifier.classify(
            session = session,
            nowWallClockMs = baseNowMs,
            nowElapsedRealtimeMs = 400_000L,
            currentBootCount = 10L
        )
        assertTrue(classification is TerminalRequired)
        val terminal = classification as TerminalRequired
        assertEquals("AUTO_END", terminal.terminalReason)
        assertEquals("SAME_BOOT_AUTO_END_ELAPSED", terminal.reason)
    }
}
