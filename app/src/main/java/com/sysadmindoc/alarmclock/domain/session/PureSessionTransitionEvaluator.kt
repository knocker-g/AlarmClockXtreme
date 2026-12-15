package com.sysadmindoc.alarmclock.domain.session

import com.squareup.moshi.Moshi
import com.sysadmindoc.alarmclock.data.local.entity.AlarmConfigurationSnapshot
import com.sysadmindoc.alarmclock.data.local.entity.AlarmSessionEntity

data class TransitionDecision(
    val newState: String,
    val snoozeCount: Int,
    val refireEpochMs: Long,
    val challengeUnlocked: Boolean,
    val updatedAtEpochMs: Long,
    val completedAtEpochMs: Long?,
    val terminalReason: String?,
    val postCommitIntent: PostCommitIntent,
    val errorOutcome: SessionTransitionOutcome? = null,
    val fgAccumulatedElapsedMs: Long = 0L,
    val fgSegmentStartElapsedMs: Long = -1L,
    val fgSegmentBootCount: Long = -1L,
    val fgTimerState: String = "UNINITIALIZED",
    val wakeCheckDeadlineElapsedMs: Long = -1L,
    val wakeCheckDeadlineEpochMs: Long = 0L,
    val wakeCheckBootCount: Long = -1L,
    val newConfigurationSnapshotJson: String? = null
)

object PureSessionTransitionEvaluator {

    const val WAKE_CHECK_ANSWER_GRACE_MS = 60_000L

    private val moshi = Moshi.Builder().build()
    private val snapshotAdapter = moshi.adapter(AlarmConfigurationSnapshot::class.java)

    /**
     * Approved Canonical progressive snooze calculation:
     * - First snooze (priorSnoozeCount == 0): full configured baseDurationMinutes (no shortening)
     * - Subsequent snoozes: (base - priorSnoozeCount * decreaseMinutes).coerceAtLeast(minMinutes)
     * - Legacy path does NOT call this helper.
     */
    fun calculateCanonicalSnoozeDurationMinutes(
        baseDurationMinutes: Int,
        priorSnoozeCount: Int,
        progressiveEnabled: Boolean,
        decreaseMinutes: Int = 1,
        minMinutes: Int = 1
    ): Int {
        val base = baseDurationMinutes.coerceAtLeast(1)
        if (!progressiveEnabled) return base
        val dec = decreaseMinutes.coerceAtLeast(0)
        val min = minMinutes.coerceAtLeast(1)
        return (base - (priorSnoozeCount.coerceAtLeast(0) * dec)).coerceAtLeast(min)
    }

    private fun rejectDecision(
        session: AlarmSessionEntity,
        outcome: SessionTransitionOutcome
    ): TransitionDecision = TransitionDecision(
        newState = session.sessionState,
        snoozeCount = session.snoozeCount,
        refireEpochMs = session.refireEpochMs,
        challengeUnlocked = session.challengeUnlocked,
        updatedAtEpochMs = session.updatedAtEpochMs,
        completedAtEpochMs = session.completedAtEpochMs,
        terminalReason = session.terminalReason,
        postCommitIntent = PostCommitIntent.None,
        errorOutcome = outcome,
        fgAccumulatedElapsedMs = session.fgAccumulatedElapsedMs,
        fgSegmentStartElapsedMs = session.fgSegmentStartElapsedMs,
        fgSegmentBootCount = session.fgSegmentBootCount,
        fgTimerState = session.fgTimerState,
        wakeCheckDeadlineElapsedMs = session.wakeCheckDeadlineElapsedMs,
        wakeCheckDeadlineEpochMs = session.wakeCheckDeadlineEpochMs,
        wakeCheckBootCount = session.wakeCheckBootCount
    )

    private fun foldElapsedIfRunning(
        session: AlarmSessionEntity,
        elapsedRealtimeMs: Long,
        bootCount: Long
    ): Pair<Long, Boolean> {
        if (session.fgTimerState != "RUNNING") {
            return session.fgAccumulatedElapsedMs to true
        }
        val segmentValid = session.fgSegmentStartElapsedMs >= 0L &&
            bootCount > 0L &&
            session.fgSegmentBootCount == bootCount &&
            elapsedRealtimeMs >= session.fgSegmentStartElapsedMs
        return if (segmentValid) {
            (session.fgAccumulatedElapsedMs + (elapsedRealtimeMs - session.fgSegmentStartElapsedMs)) to true
        } else {
            session.fgAccumulatedElapsedMs to false
        }
    }

    fun evaluate(
        session: AlarmSessionEntity,
        event: AlarmSessionEvent,
        elapsedRealtimeMs: Long = session.createdElapsedRealtimeMs,
        bootCount: Long = session.bootCount,
        isForegroundOwner: Boolean = true
    ): TransitionDecision {
        // 1. Absorbing Terminal State Guard
        if (session.sessionState == AlarmSessionState.COMPLETED.name) {
            return rejectDecision(
                session = session,
                outcome = SessionTransitionOutcome.TerminalImmutable(session.sessionId, session.terminalReason)
            )
        }

        val snapshot = try {
            snapshotAdapter.fromJson(session.configurationSnapshotJson)
        } catch (_: Exception) {
            null
        }

        val isQuick = session.originKind.equals("QUICK", ignoreCase = true) || snapshot?.kind == "QUICK"

        when (event) {
            is AlarmSessionEvent.Stop -> {
                if (snapshot == null) {
                    return rejectDecision(
                        session,
                        SessionTransitionOutcome.StaleEventRejected(session.sessionId, "MISSING_CONFIGURATION_SNAPSHOT")
                    )
                }
                val timestamp = event.timestampEpochMs
                val wakeCheckEnabled = !isQuick && snapshot.wakeConfirmEnabled
                val (foldedElapsed, segmentValid) = foldElapsedIfRunning(session, elapsedRealtimeMs, bootCount)

                return if (wakeCheckEnabled) {
                    val delayMinutes = snapshot.wakeConfirmDelayMinutes
                    val wakeCheckDeadlineMs = timestamp + (delayMinutes * 60_000L)
                    TransitionDecision(
                        newState = AlarmSessionState.WAKE_CHECK_WAITING.name,
                        snoozeCount = session.snoozeCount,
                        refireEpochMs = wakeCheckDeadlineMs,
                        challengeUnlocked = session.challengeUnlocked,
                        updatedAtEpochMs = timestamp,
                        completedAtEpochMs = null,
                        terminalReason = null,
                        postCommitIntent = PostCommitIntent.ScheduleWakeCheck(session.sessionId, wakeCheckDeadlineMs),
                        fgAccumulatedElapsedMs = foldedElapsed,
                        fgSegmentStartElapsedMs = -1L,
                        fgSegmentBootCount = -1L,
                        fgTimerState = if (segmentValid && session.fgTimerState != "UNCERTAIN") "PAUSED_BG" else "UNCERTAIN",
                        wakeCheckDeadlineElapsedMs = -1L,
                        wakeCheckDeadlineEpochMs = 0L,
                        wakeCheckBootCount = -1L
                    )
                } else {
                    TransitionDecision(
                        newState = AlarmSessionState.COMPLETED.name,
                        snoozeCount = session.snoozeCount,
                        refireEpochMs = 0L,
                        challengeUnlocked = session.challengeUnlocked,
                        updatedAtEpochMs = timestamp,
                        completedAtEpochMs = timestamp,
                        terminalReason = "DISMISSED",
                        postCommitIntent = PostCommitIntent.SessionTerminated(session.sessionId, "DISMISSED"),
                        fgAccumulatedElapsedMs = foldedElapsed,
                        fgSegmentStartElapsedMs = -1L,
                        fgSegmentBootCount = -1L,
                        fgTimerState = "TERMINAL",
                        wakeCheckDeadlineElapsedMs = -1L,
                        wakeCheckDeadlineEpochMs = 0L,
                        wakeCheckBootCount = -1L
                    )
                }
            }

            is AlarmSessionEvent.Snooze -> {
                if (session.sessionState == AlarmSessionState.SNOOZED.name) {
                    return rejectDecision(
                        session,
                        SessionTransitionOutcome.StaleEventRejected(session.sessionId, "EVENT_ALREADY_APPLIED")
                    )
                }

                if (snapshot == null) {
                    return rejectDecision(
                        session,
                        SessionTransitionOutcome.StaleEventRejected(session.sessionId, "MISSING_CONFIGURATION_SNAPSHOT")
                    )
                }

                if (isQuick || !snapshot.snoozeEnabled || session.sessionState != AlarmSessionState.FIRING.name) {
                    return rejectDecision(
                        session,
                        SessionTransitionOutcome.InvalidStateTransition(session.sessionState, "Snooze")
                    )
                }

                val maxSnoozes = snapshot.maxSnoozeCount
                if (maxSnoozes > 0 && session.snoozeCount >= maxSnoozes) {
                    return rejectDecision(
                        session,
                        SessionTransitionOutcome.SnoozeCapExceeded(session.sessionId, maxSnoozes)
                    )
                }

                val timestamp = event.timestampEpochMs
                if (timestamp <= 0L) {
                    return rejectDecision(
                        session,
                        SessionTransitionOutcome.StaleEventRejected(session.sessionId, "INVALID_SNOOZE_TIMESTAMP")
                    )
                }

                if (event.customMinutes != null && event.customMinutes <= 0) {
                    return rejectDecision(
                        session,
                        SessionTransitionOutcome.StaleEventRejected(session.sessionId, "INVALID_SNOOZE_DURATION")
                    )
                }

                if (event.targetRefireEpochMs != null && event.targetRefireEpochMs <= timestamp) {
                    return rejectDecision(
                        session,
                        SessionTransitionOutcome.StaleEventRejected(session.sessionId, "INVALID_SNOOZE_REFIRE_TARGET")
                    )
                }

                val priorSnoozeCount = session.snoozeCount
                val nextSnoozeCount = priorSnoozeCount + 1
                val refireMs = if (event.targetRefireEpochMs != null) {
                    event.targetRefireEpochMs
                } else {
                    val effectiveDuration = if (event.customMinutes != null) {
                        event.customMinutes
                    } else {
                        val baseDuration = (snapshot?.snoozeDurationMinutes ?: 10).coerceAtLeast(1)
                        calculateCanonicalSnoozeDurationMinutes(
                            baseDurationMinutes = baseDuration,
                            priorSnoozeCount = priorSnoozeCount,
                            progressiveEnabled = snapshot?.progressiveSnoozeEnabled == true,
                            decreaseMinutes = snapshot?.progressiveSnoozeDecreaseMinutes ?: 1,
                            minMinutes = snapshot?.progressiveSnoozeMinMinutes ?: 1
                        )
                    }
                    timestamp + (effectiveDuration * 60_000L)
                }

                return TransitionDecision(
                    newState = AlarmSessionState.SNOOZED.name,
                    snoozeCount = nextSnoozeCount,
                    refireEpochMs = refireMs,
                    challengeUnlocked = session.challengeUnlocked,
                    updatedAtEpochMs = timestamp,
                    completedAtEpochMs = null,
                    terminalReason = null,
                    postCommitIntent = PostCommitIntent.ScheduleSnoozeRefire(session.sessionId, refireMs),
                    fgAccumulatedElapsedMs = 0L,
                    fgSegmentStartElapsedMs = -1L,
                    fgSegmentBootCount = -1L,
                    fgTimerState = "PAUSED_SNOOZED",
                    wakeCheckDeadlineElapsedMs = -1L,
                    wakeCheckDeadlineEpochMs = 0L,
                    wakeCheckBootCount = -1L
                )
            }

            is AlarmSessionEvent.SnoozeRefire -> {
                if (session.sessionState != AlarmSessionState.SNOOZED.name) {
                    return rejectDecision(
                        session,
                        SessionTransitionOutcome.InvalidStateTransition(session.sessionState, "SnoozeRefire")
                    )
                }

                val timestamp = event.timestampEpochMs
                // Timed Gate: reject premature refire before refireEpochMs
                if (session.refireEpochMs > 0L && timestamp < session.refireEpochMs) {
                    return rejectDecision(
                        session,
                        SessionTransitionOutcome.StaleEventRejected(session.sessionId, "PREMATURE_SNOOZE_REFIRE")
                    )
                }

                val newSnapshotJson = if (event.newClaimBinding != null) {
                    if (snapshot == null) {
                        return rejectDecision(
                            session,
                            SessionTransitionOutcome.StaleEventRejected(session.sessionId, "MISSING_CONFIGURATION_SNAPSHOT")
                        )
                    }
                    val b = event.newClaimBinding
                    val updatedBindings = snapshot.unlockedClaimBindings.orEmpty()
                        .filterNot {
                            it.alarmId == b.alarmId &&
                                it.scheduledAtMs == b.scheduledAtMs &&
                                it.refireCount == b.refireCount
                        } + b
                    snapshotAdapter.toJson(snapshot.copy(unlockedClaimBindings = updatedBindings))
                } else {
                    null
                }

                val validClock = elapsedRealtimeMs > 0L && bootCount > 0L
                val runImmediately = validClock && isForegroundOwner && !event.deferFgTimerStartUntilElection
                return TransitionDecision(
                    newState = AlarmSessionState.FIRING.name,
                    snoozeCount = session.snoozeCount,
                    refireEpochMs = 0L,
                    challengeUnlocked = session.challengeUnlocked,
                    updatedAtEpochMs = timestamp,
                    completedAtEpochMs = null,
                    terminalReason = null,
                    postCommitIntent = PostCommitIntent.None,
                    fgAccumulatedElapsedMs = 0L,
                    fgSegmentStartElapsedMs = if (runImmediately) elapsedRealtimeMs else -1L,
                    fgSegmentBootCount = if (runImmediately) bootCount else -1L,
                    fgTimerState = when {
                        !validClock -> "UNCERTAIN"
                        runImmediately -> "RUNNING"
                        else -> "PAUSED_BG"
                    },
                    wakeCheckDeadlineElapsedMs = -1L,
                    wakeCheckDeadlineEpochMs = 0L,
                    wakeCheckBootCount = -1L,
                    newConfigurationSnapshotJson = newSnapshotJson
                )
            }

            is AlarmSessionEvent.ChallengeAttemptPause -> {
                if (session.sessionState != AlarmSessionState.FIRING.name || isQuick) {
                    return rejectDecision(
                        session,
                        SessionTransitionOutcome.InvalidStateTransition(session.sessionState, "ChallengeAttemptPause")
                    )
                }
                if (session.challengeUnlocked) {
                    return rejectDecision(
                        session,
                        SessionTransitionOutcome.StaleEventRejected(session.sessionId, "CHALLENGE_ALREADY_UNLOCKED")
                    )
                }
                if (session.fgTimerState == "PAUSED_CHALLENGE") {
                    return rejectDecision(
                        session,
                        SessionTransitionOutcome.StaleEventRejected(session.sessionId, "EVENT_ALREADY_APPLIED")
                    )
                }
                if (session.fgTimerState != "RUNNING") {
                    return rejectDecision(
                        session,
                        SessionTransitionOutcome.StaleEventRejected(session.sessionId, "AUTO_END_TIMER_NOT_RUNNING")
                    )
                }
                val (foldedElapsed, segmentValid) = foldElapsedIfRunning(session, elapsedRealtimeMs, bootCount)
                val timestamp = event.timestampEpochMs
                return TransitionDecision(
                    newState = session.sessionState,
                    snoozeCount = session.snoozeCount,
                    refireEpochMs = session.refireEpochMs,
                    challengeUnlocked = session.challengeUnlocked,
                    updatedAtEpochMs = timestamp,
                    completedAtEpochMs = null,
                    terminalReason = null,
                    postCommitIntent = PostCommitIntent.None,
                    fgAccumulatedElapsedMs = foldedElapsed,
                    fgSegmentStartElapsedMs = -1L,
                    fgSegmentBootCount = -1L,
                    fgTimerState = if (segmentValid) "PAUSED_CHALLENGE" else "UNCERTAIN",
                    wakeCheckDeadlineElapsedMs = session.wakeCheckDeadlineElapsedMs,
                    wakeCheckDeadlineEpochMs = session.wakeCheckDeadlineEpochMs,
                    wakeCheckBootCount = session.wakeCheckBootCount
                )
            }

            is AlarmSessionEvent.ChallengeAttemptResume -> {
                if (session.sessionState != AlarmSessionState.FIRING.name || isQuick) {
                    return rejectDecision(
                        session,
                        SessionTransitionOutcome.InvalidStateTransition(session.sessionState, "ChallengeAttemptResume")
                    )
                }
                if (session.fgTimerState == "RUNNING") {
                    return rejectDecision(
                        session,
                        SessionTransitionOutcome.StaleEventRejected(session.sessionId, "EVENT_ALREADY_APPLIED")
                    )
                }
                if (session.fgTimerState != "PAUSED_CHALLENGE") {
                    return rejectDecision(
                        session,
                        SessionTransitionOutcome.StaleEventRejected(session.sessionId, "AUTO_END_TIMER_NOT_PAUSED_CHALLENGE")
                    )
                }
                val validClock = elapsedRealtimeMs > 0L && bootCount > 0L
                val timestamp = event.timestampEpochMs
                return TransitionDecision(
                    newState = session.sessionState,
                    snoozeCount = session.snoozeCount,
                    refireEpochMs = session.refireEpochMs,
                    challengeUnlocked = session.challengeUnlocked,
                    updatedAtEpochMs = timestamp,
                    completedAtEpochMs = null,
                    terminalReason = null,
                    postCommitIntent = PostCommitIntent.None,
                    fgAccumulatedElapsedMs = session.fgAccumulatedElapsedMs,
                    fgSegmentStartElapsedMs = if (validClock) elapsedRealtimeMs else -1L,
                    fgSegmentBootCount = if (validClock) bootCount else -1L,
                    fgTimerState = if (validClock) "RUNNING" else "UNCERTAIN",
                    wakeCheckDeadlineElapsedMs = session.wakeCheckDeadlineElapsedMs,
                    wakeCheckDeadlineEpochMs = session.wakeCheckDeadlineEpochMs,
                    wakeCheckBootCount = session.wakeCheckBootCount
                )
            }

            is AlarmSessionEvent.ChallengeUnlock -> {
                if (session.sessionState != AlarmSessionState.FIRING.name || isQuick) {
                    return rejectDecision(
                        session,
                        SessionTransitionOutcome.InvalidStateTransition(session.sessionState, "ChallengeUnlock")
                    )
                }
                if (session.challengeUnlocked) {
                    return rejectDecision(
                        session,
                        SessionTransitionOutcome.StaleEventRejected(session.sessionId, "EVENT_ALREADY_APPLIED")
                    )
                }
                val validClock = elapsedRealtimeMs > 0L && bootCount > 0L
                val timestamp = event.timestampEpochMs
                return TransitionDecision(
                    newState = session.sessionState,
                    snoozeCount = session.snoozeCount,
                    refireEpochMs = session.refireEpochMs,
                    challengeUnlocked = true,
                    updatedAtEpochMs = timestamp,
                    completedAtEpochMs = null,
                    terminalReason = null,
                    postCommitIntent = PostCommitIntent.None,
                    fgAccumulatedElapsedMs = 0L,
                    fgSegmentStartElapsedMs = if (validClock) elapsedRealtimeMs else -1L,
                    fgSegmentBootCount = if (validClock) bootCount else -1L,
                    fgTimerState = if (validClock) "RUNNING" else "UNCERTAIN",
                    wakeCheckDeadlineElapsedMs = session.wakeCheckDeadlineElapsedMs,
                    wakeCheckDeadlineEpochMs = session.wakeCheckDeadlineEpochMs,
                    wakeCheckBootCount = session.wakeCheckBootCount
                )
            }

            is AlarmSessionEvent.ActivateWakeCheck -> {
                if (session.sessionState != AlarmSessionState.WAKE_CHECK_WAITING.name) {
                    return rejectDecision(
                        session,
                        SessionTransitionOutcome.InvalidStateTransition(session.sessionState, "ActivateWakeCheck")
                    )
                }

                val timestamp = event.timestampEpochMs
                // Timed Gate: reject premature activation before checkAt (refireEpochMs)
                if (session.refireEpochMs > 0L && timestamp < session.refireEpochMs) {
                    return rejectDecision(
                        session,
                        SessionTransitionOutcome.StaleEventRejected(session.sessionId, "PREMATURE_WAKE_CHECK_ACTIVATION")
                    )
                }

                val validClock = elapsedRealtimeMs > 0L && bootCount > 0L
                return TransitionDecision(
                    newState = AlarmSessionState.WAKE_CHECK_ACTIVE.name,
                    snoozeCount = session.snoozeCount,
                    refireEpochMs = session.refireEpochMs,
                    challengeUnlocked = session.challengeUnlocked,
                    updatedAtEpochMs = timestamp,
                    completedAtEpochMs = null,
                    terminalReason = null,
                    postCommitIntent = PostCommitIntent.None,
                    fgAccumulatedElapsedMs = session.fgAccumulatedElapsedMs,
                    fgSegmentStartElapsedMs = -1L,
                    fgSegmentBootCount = -1L,
                    fgTimerState = session.fgTimerState,
                    wakeCheckDeadlineElapsedMs = if (validClock) elapsedRealtimeMs + WAKE_CHECK_ANSWER_GRACE_MS else -1L,
                    wakeCheckDeadlineEpochMs = timestamp + WAKE_CHECK_ANSWER_GRACE_MS,
                    wakeCheckBootCount = if (validClock) bootCount else -1L
                )
            }

            is AlarmSessionEvent.WakeCheckPassed -> {
                if (session.sessionState != AlarmSessionState.WAKE_CHECK_ACTIVE.name) {
                    return rejectDecision(
                        session,
                        SessionTransitionOutcome.InvalidStateTransition(session.sessionState, "WakeCheckPassed")
                    )
                }

                val timestamp = event.timestampEpochMs
                return TransitionDecision(
                    newState = AlarmSessionState.COMPLETED.name,
                    snoozeCount = session.snoozeCount,
                    refireEpochMs = 0L,
                    challengeUnlocked = session.challengeUnlocked,
                    updatedAtEpochMs = timestamp,
                    completedAtEpochMs = timestamp,
                    terminalReason = "DISMISSED",
                    postCommitIntent = PostCommitIntent.SessionTerminated(session.sessionId, "DISMISSED"),
                    fgAccumulatedElapsedMs = session.fgAccumulatedElapsedMs,
                    fgSegmentStartElapsedMs = -1L,
                    fgSegmentBootCount = -1L,
                    fgTimerState = "TERMINAL",
                    wakeCheckDeadlineElapsedMs = -1L,
                    wakeCheckDeadlineEpochMs = 0L,
                    wakeCheckBootCount = -1L
                )
            }

            is AlarmSessionEvent.WakeCheckTimeout -> {
                if (session.sessionState != AlarmSessionState.WAKE_CHECK_ACTIVE.name) {
                    return rejectDecision(
                        session,
                        SessionTransitionOutcome.InvalidStateTransition(session.sessionState, "WakeCheckTimeout")
                    )
                }

                val timestamp = event.timestampEpochMs
                // Timed Gate: 60-second answer grace for WakeCheck
                val hasValidMonotonicDeadline = session.wakeCheckDeadlineElapsedMs > 0L &&
                    session.wakeCheckBootCount > 0L &&
                    bootCount == session.wakeCheckBootCount &&
                    elapsedRealtimeMs >= 0L
                val timedOut = if (hasValidMonotonicDeadline) {
                    elapsedRealtimeMs >= session.wakeCheckDeadlineElapsedMs
                } else {
                    val deadlineEpoch = if (session.wakeCheckDeadlineEpochMs > 0L) {
                        session.wakeCheckDeadlineEpochMs
                    } else {
                        session.updatedAtEpochMs + WAKE_CHECK_ANSWER_GRACE_MS
                    }
                    timestamp >= deadlineEpoch
                }
                if (!timedOut) {
                    return rejectDecision(
                        session,
                        SessionTransitionOutcome.StaleEventRejected(session.sessionId, "PREMATURE_WAKE_CHECK_TIMEOUT")
                    )
                }

                val validClock = elapsedRealtimeMs > 0L && bootCount > 0L
                val runImmediately = validClock && isForegroundOwner && !event.deferFgTimerStartUntilElection
                return TransitionDecision(
                    newState = AlarmSessionState.FIRING.name,
                    snoozeCount = session.snoozeCount,
                    refireEpochMs = 0L,
                    challengeUnlocked = session.challengeUnlocked, // Preserve challengeUnlocked!
                    updatedAtEpochMs = timestamp,
                    completedAtEpochMs = null,
                    terminalReason = null,
                    postCommitIntent = PostCommitIntent.ReTriggerAlarmSound(session.sessionId),
                    fgAccumulatedElapsedMs = 0L,
                    fgSegmentStartElapsedMs = if (runImmediately) elapsedRealtimeMs else -1L,
                    fgSegmentBootCount = if (runImmediately) bootCount else -1L,
                    fgTimerState = when {
                        !validClock -> "UNCERTAIN"
                        runImmediately -> "RUNNING"
                        else -> "PAUSED_BG"
                    },
                    wakeCheckDeadlineElapsedMs = -1L,
                    wakeCheckDeadlineEpochMs = 0L,
                    wakeCheckBootCount = -1L
                )
            }

            is AlarmSessionEvent.AutoEndTimeout -> {
                if (session.sessionState != AlarmSessionState.FIRING.name) {
                    return rejectDecision(
                        session,
                        SessionTransitionOutcome.InvalidStateTransition(session.sessionState, "AutoEndTimeout")
                    )
                }

                if (snapshot == null) {
                    return rejectDecision(
                        session,
                        SessionTransitionOutcome.StaleEventRejected(session.sessionId, "MISSING_CONFIGURATION_SNAPSHOT")
                    )
                }

                val budgetMinutes = if (isQuick) snapshot.quickAutoSilenceMinutes else snapshot.autoSilenceMinutes
                if (budgetMinutes < 0) {
                    return rejectDecision(
                        session,
                        SessionTransitionOutcome.StaleEventRejected(session.sessionId, "INVALID_AUTO_END_BUDGET")
                    )
                }
                if (budgetMinutes == 0) {
                    return rejectDecision(
                        session,
                        SessionTransitionOutcome.StaleEventRejected(session.sessionId, "AUTO_END_DISABLED")
                    )
                }

                when (session.fgTimerState) {
                    "PAUSED_CHALLENGE" -> return rejectDecision(
                        session,
                        SessionTransitionOutcome.StaleEventRejected(session.sessionId, "AUTO_END_PAUSED_FOR_CHALLENGE")
                    )
                    "PAUSED_BG", "PAUSED_SNOOZED" -> return rejectDecision(
                        session,
                        SessionTransitionOutcome.StaleEventRejected(session.sessionId, "AUTO_END_NOT_FOREGROUND_RUNNING")
                    )
                    "RUNNING" -> Unit
                    else -> return rejectDecision(
                        session,
                        SessionTransitionOutcome.StaleEventRejected(session.sessionId, "AUTO_END_UNVERIFIED_PERSISTENCE_BOUNDARY")
                    )
                }

                if (bootCount <= 0L ||
                    session.fgSegmentBootCount != bootCount ||
                    session.fgSegmentStartElapsedMs < 0L ||
                    elapsedRealtimeMs < session.fgSegmentStartElapsedMs
                ) {
                    return rejectDecision(
                        session,
                        SessionTransitionOutcome.StaleEventRejected(session.sessionId, "AUTO_END_TIME_PROVENANCE_UNVERIFIED")
                    )
                }

                val totalFgElapsedMs = session.fgAccumulatedElapsedMs + (elapsedRealtimeMs - session.fgSegmentStartElapsedMs)
                val budgetMs = budgetMinutes.toLong() * 60_000L
                if (totalFgElapsedMs < budgetMs) {
                    return rejectDecision(
                        session,
                        SessionTransitionOutcome.StaleEventRejected(session.sessionId, "PREMATURE_AUTO_END")
                    )
                }

                val timestamp = event.timestampEpochMs
                return TransitionDecision(
                    newState = AlarmSessionState.COMPLETED.name,
                    snoozeCount = session.snoozeCount,
                    refireEpochMs = 0L,
                    challengeUnlocked = session.challengeUnlocked,
                    updatedAtEpochMs = timestamp,
                    completedAtEpochMs = timestamp,
                    terminalReason = "AUTO_END",
                    postCommitIntent = PostCommitIntent.SessionTerminated(session.sessionId, "AUTO_END"),
                    fgAccumulatedElapsedMs = totalFgElapsedMs,
                    fgSegmentStartElapsedMs = -1L,
                    fgSegmentBootCount = -1L,
                    fgTimerState = "TERMINAL",
                    wakeCheckDeadlineElapsedMs = -1L,
                    wakeCheckDeadlineEpochMs = 0L,
                    wakeCheckBootCount = -1L
                )
            }

            is AlarmSessionEvent.AbsoluteTimeout -> {
                val timestamp = event.timestampEpochMs
                val reason = event.reason.ifBlank { "ABSOLUTE_TIMEOUT" }
                val (foldedElapsed, _) = foldElapsedIfRunning(session, elapsedRealtimeMs, bootCount)
                return TransitionDecision(
                    newState = AlarmSessionState.COMPLETED.name,
                    snoozeCount = session.snoozeCount,
                    refireEpochMs = 0L,
                    challengeUnlocked = session.challengeUnlocked,
                    updatedAtEpochMs = timestamp,
                    completedAtEpochMs = timestamp,
                    terminalReason = reason,
                    postCommitIntent = PostCommitIntent.SessionTerminated(session.sessionId, reason),
                    fgAccumulatedElapsedMs = foldedElapsed,
                    fgSegmentStartElapsedMs = -1L,
                    fgSegmentBootCount = -1L,
                    fgTimerState = "TERMINAL",
                    wakeCheckDeadlineElapsedMs = -1L,
                    wakeCheckDeadlineEpochMs = 0L,
                    wakeCheckBootCount = -1L
                )
            }

            is AlarmSessionEvent.Supersede -> {
                val timestamp = event.timestampEpochMs
                val (foldedElapsed, _) = foldElapsedIfRunning(session, elapsedRealtimeMs, bootCount)
                return TransitionDecision(
                    newState = AlarmSessionState.COMPLETED.name,
                    snoozeCount = session.snoozeCount,
                    refireEpochMs = 0L,
                    challengeUnlocked = session.challengeUnlocked,
                    updatedAtEpochMs = timestamp,
                    completedAtEpochMs = timestamp,
                    terminalReason = "SUPERSEDED",
                    postCommitIntent = PostCommitIntent.SessionTerminated(session.sessionId, "SUPERSEDED"),
                    fgAccumulatedElapsedMs = foldedElapsed,
                    fgSegmentStartElapsedMs = -1L,
                    fgSegmentBootCount = -1L,
                    fgTimerState = "TERMINAL",
                    wakeCheckDeadlineElapsedMs = -1L,
                    wakeCheckDeadlineEpochMs = 0L,
                    wakeCheckBootCount = -1L
                )
            }

            is AlarmSessionEvent.Abort -> {
                val timestamp = event.timestampEpochMs
                val (foldedElapsed, _) = foldElapsedIfRunning(session, elapsedRealtimeMs, bootCount)
                return TransitionDecision(
                    newState = AlarmSessionState.COMPLETED.name,
                    snoozeCount = session.snoozeCount,
                    refireEpochMs = 0L,
                    challengeUnlocked = session.challengeUnlocked,
                    updatedAtEpochMs = timestamp,
                    completedAtEpochMs = timestamp,
                    terminalReason = "ABORTED",
                    postCommitIntent = PostCommitIntent.SessionTerminated(session.sessionId, "ABORTED"),
                    fgAccumulatedElapsedMs = foldedElapsed,
                    fgSegmentStartElapsedMs = -1L,
                    fgSegmentBootCount = -1L,
                    fgTimerState = "TERMINAL",
                    wakeCheckDeadlineElapsedMs = -1L,
                    wakeCheckDeadlineEpochMs = 0L,
                    wakeCheckBootCount = -1L
                )
            }

            is AlarmSessionEvent.EmergencyDismiss -> {
                val timestamp = event.timestampEpochMs
                val (foldedElapsed, _) = foldElapsedIfRunning(session, elapsedRealtimeMs, bootCount)
                return TransitionDecision(
                    newState = AlarmSessionState.COMPLETED.name,
                    snoozeCount = session.snoozeCount,
                    refireEpochMs = 0L,
                    challengeUnlocked = session.challengeUnlocked,
                    updatedAtEpochMs = timestamp,
                    completedAtEpochMs = timestamp,
                    terminalReason = "EMERGENCY_DISMISSED",
                    postCommitIntent = PostCommitIntent.SessionTerminated(session.sessionId, "EMERGENCY_DISMISSED"),
                    fgAccumulatedElapsedMs = foldedElapsed,
                    fgSegmentStartElapsedMs = -1L,
                    fgSegmentBootCount = -1L,
                    fgTimerState = "TERMINAL",
                    wakeCheckDeadlineElapsedMs = -1L,
                    wakeCheckDeadlineEpochMs = 0L,
                    wakeCheckBootCount = -1L
                )
            }

            is AlarmSessionEvent.AdmitSession -> {
                return rejectDecision(
                    session,
                    SessionTransitionOutcome.InvalidStateTransition(session.sessionState, "AdmitSession")
                )
            }
        }
    }
}
