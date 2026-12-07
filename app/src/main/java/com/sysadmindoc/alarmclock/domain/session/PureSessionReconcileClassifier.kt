package com.sysadmindoc.alarmclock.domain.session

import com.squareup.moshi.Moshi
import com.sysadmindoc.alarmclock.data.local.entity.AlarmConfigurationSnapshot
import com.sysadmindoc.alarmclock.data.local.entity.AlarmSessionEntity
import com.sysadmindoc.alarmclock.data.local.entity.DurableOperationIntent
import com.sysadmindoc.alarmclock.data.local.entity.IssuedOccurrence
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.domain.DeadlineEvaluationResult
import com.sysadmindoc.alarmclock.domain.SessionDeadlineEvaluator

/**
 * Pure decision outcome produced by [PureSessionReconcileClassifier].
 * Contains zero side-effects (no Room writes, no AlarmManager/OS calls, no WorkManager calls).
 */
sealed class PureSessionReconcileClassification {
    /** Active session is valid and healthy; retain state without mutation or re-arm. */
    data class KeepCurrentSession(
        val sessionId: String,
        val state: String,
        val reason: String
    ) : PureSessionReconcileClassification()

    /** Session deadline expired or invalid; requires 6-fence CAS transition to COMPLETED. */
    data class TerminalRequired(
        val sessionId: String,
        val targetState: String = AlarmSessionState.COMPLETED.name,
        val terminalReason: String = "ABSOLUTE_TIMEOUT",
        val reason: String
    ) : PureSessionReconcileClassification()

    /** Overdue snooze session requires 6-fence CAS transition to FIRING under Owner Approval OD1. */
    data class RefireRequired(
        val sessionId: String,
        val targetState: String = AlarmSessionState.FIRING.name,
        val reason: String
    ) : PureSessionReconcileClassification()

    /** Session is valid but OS registration is missing or requires effect convergence. */
    data class EffectReconcileRequired(
        val sessionId: String,
        val effectKind: EffectKind,
        val isQualified: Boolean,
        val reason: String
    ) : PureSessionReconcileClassification() {
        enum class EffectKind {
            EXACT_OS_CANCEL,
            EXACT_OS_REARM
        }
    }

    /** Witness provenance / generation / restoreEpoch corrupt or mismatched (R06 fail-closed). 0 OS cancel, 0 DB revoke, 0 Session mutation. */
    data class Quarantine(
        val alarmId: Long,
        val snoozeIssueToken: String?,
        val reason: String
    ) : PureSessionReconcileClassification()

    /** Policy/business decision unresolved. Retain state provisionally. */
    data class PolicyUnresolved(
        val sessionId: String,
        val decisionId: String,
        val reason: String
    ) : PureSessionReconcileClassification()

    /** Conflict between SessionDeadlineEvaluator bootCount mismatch and Linear KNO-38 Cross-Boot Session Continuation. */
    data class CurrentEvaluatorExpiredProductConflict(
        val sessionId: String,
        val sessionBootCount: Long,
        val currentBootCount: Long,
        val reason: String
    ) : PureSessionReconcileClassification()
}

/**
 * Pure, side-effect-free Reconcile Classifier (KNO-163 P1-A / P3-B).
 *
 * Evaluates persisted session state, configuration snapshot, clock/boot facts, and witness provenance
 * to produce a [PureSessionReconcileClassification]. Performs ZERO Room writes, ZERO OS calls, ZERO ID generation.
 *
 * Precedence Order:
 * 1. COMPLETED Immutability Guard (Absorbing terminal)
 * 2. R06 Fail-Closed Provenance & Witness Audit (Precedes deadline checks so corrupt/missing witnesses return Quarantine with 0 mutations)
 * 3. Deadline / Monotonic / Boot Evaluation via [SessionDeadlineEvaluator]
 * 4. State-Specific Classification (SNOOZED / FIRING / WAKE_CHECK)
 */
object PureSessionReconcileClassifier {

    private val moshi = Moshi.Builder().build()
    private val snapshotAdapter = moshi.adapter(AlarmConfigurationSnapshot::class.java)

    fun classify(
        session: AlarmSessionEntity,
        alarm: Alarm? = null,
        occurrence: IssuedOccurrence? = null,
        intent: DurableOperationIntent? = null,
        nowWallClockMs: Long,
        nowElapsedRealtimeMs: Long,
        currentBootCount: Long,
        metaRestoreEpoch: Long = 1L,
        isLocalPiPresent: Boolean? = null
    ): PureSessionReconcileClassification {
        // 1. Terminal Immutability Guard (COMPLETED is absorbing)
        if (session.sessionState == AlarmSessionState.COMPLETED.name) {
            return PureSessionReconcileClassification.KeepCurrentSession(
                sessionId = session.sessionId,
                state = session.sessionState,
                reason = "TERMINAL_IMMUTABLE"
            )
        }

        // 2. R06 Fail-Closed Provenance & Witness Audit (Precedes deadline checks for active/pending sessions)
        if (session.sessionState == AlarmSessionState.SNOOZED.name) {
            val token = occurrence?.issueToken ?: intent?.operationToken
            val r06Reason = validateR06Provenance(
                session = session,
                alarm = alarm,
                occurrence = occurrence,
                intent = intent,
                metaRestoreEpoch = metaRestoreEpoch,
                snoozeToken = token
            )
            if (r06Reason != null) {
                return PureSessionReconcileClassification.Quarantine(
                    alarmId = session.alarmId,
                    snoozeIssueToken = token,
                    reason = r06Reason
                )
            }
        }

        // 3. Deadline / Clock / Boot Evaluation via SessionDeadlineEvaluator
        val deadlineResult = SessionDeadlineEvaluator.evaluate(
            session = session,
            currentWallClockMs = nowWallClockMs,
            currentElapsedRealtimeMs = nowElapsedRealtimeMs,
            currentBootCount = currentBootCount
        )

        if (deadlineResult is DeadlineEvaluationResult.ExpiredTimeout) {
            if (deadlineResult.reason == "REBOOT_BOOT_COUNT_INVALID_OR_MISMATCHED") {
                // Step D: OD5 Approved Cross-Boot Recovery -> Safe Terminal Completion (Uncertain time across reboot)
                return PureSessionReconcileClassification.TerminalRequired(
                    sessionId = session.sessionId,
                    targetState = AlarmSessionState.COMPLETED.name,
                    terminalReason = "CROSS_BOOT_UNCERTAIN_TIME",
                    reason = "CROSS_BOOT_UNCERTAIN_TIME_SAFE_COMPLETED"
                )
            }
            return PureSessionReconcileClassification.TerminalRequired(
                sessionId = session.sessionId,
                targetState = AlarmSessionState.COMPLETED.name,
                terminalReason = "ABSOLUTE_TIMEOUT",
                reason = deadlineResult.reason
            )
        }

        // 4. State-Specific Classification
        return when (session.sessionState) {
            AlarmSessionState.SNOOZED.name -> {
                val refireTime = session.refireEpochMs
                if (refireTime <= nowWallClockMs) {
                    // Step C: OD1 Approved Same-Boot Overdue Refire -> Transition to FIRING
                    PureSessionReconcileClassification.RefireRequired(
                        sessionId = session.sessionId,
                        targetState = AlarmSessionState.FIRING.name,
                        reason = "SAME_BOOT_OVERDUE_REFIRE_APPROVED"
                    )
                } else {
                    // Same-boot future snooze -> Qualified Exact Rearm Required if local PI missing
                    if (isLocalPiPresent == false) {
                        PureSessionReconcileClassification.EffectReconcileRequired(
                            sessionId = session.sessionId,
                            effectKind = PureSessionReconcileClassification.EffectReconcileRequired.EffectKind.EXACT_OS_REARM,
                            isQualified = true, // Qualified exact rearm under OD1/OD5 approval
                            reason = "OS_REGISTRATION_MISSING_EXACT_REARM_QUALIFIED"
                        )
                    } else {
                        PureSessionReconcileClassification.KeepCurrentSession(
                            sessionId = session.sessionId,
                            state = session.sessionState,
                            reason = "VALID_SNOOZE_RETAINED"
                        )
                    }
                }
            }

            AlarmSessionState.FIRING.name -> {
                val snapshot = try {
                    snapshotAdapter.fromJson(session.configurationSnapshotJson)
                } catch (_: Exception) {
                    null
                }
                val isQuick = session.originKind.equals("QUICK", ignoreCase = true) || snapshot?.kind == "QUICK"
                if (snapshot != null && (snapshot.autoSilenceMinutes < 0 || snapshot.quickAutoSilenceMinutes < 0)) {
                    return PureSessionReconcileClassification.Quarantine(
                        alarmId = session.alarmId,
                        snoozeIssueToken = null,
                        reason = "CORRUPT_AUTO_END_BUDGET"
                    )
                }
                val budgetMinutes = if (snapshot != null) {
                    if (isQuick) snapshot.quickAutoSilenceMinutes else snapshot.autoSilenceMinutes
                } else {
                    0
                }
                if (budgetMinutes > 0 &&
                    session.fgTimerState == "RUNNING" &&
                    session.fgSegmentStartElapsedMs >= 0L &&
                    session.fgSegmentBootCount == currentBootCount &&
                    nowElapsedRealtimeMs >= session.fgSegmentStartElapsedMs
                ) {
                    val totalFgElapsedMs = session.fgAccumulatedElapsedMs +
                        (nowElapsedRealtimeMs - session.fgSegmentStartElapsedMs)
                    val budgetMs = budgetMinutes.toLong() * 60_000L
                    if (totalFgElapsedMs >= budgetMs) {
                        return PureSessionReconcileClassification.TerminalRequired(
                            sessionId = session.sessionId,
                            targetState = AlarmSessionState.COMPLETED.name,
                            terminalReason = "AUTO_END",
                            reason = "SAME_BOOT_AUTO_END_ELAPSED"
                        )
                    }
                }
                PureSessionReconcileClassification.KeepCurrentSession(
                    sessionId = session.sessionId,
                    state = session.sessionState,
                    reason = "ACTIVE_SESSION_VALID"
                )
            }

            AlarmSessionState.WAKE_CHECK_WAITING.name -> {
                val reason = if (session.refireEpochMs > 0L && nowWallClockMs >= session.refireEpochMs) {
                    "WAKE_CHECK_ACTIVATION_DUE"
                } else {
                    "ACTIVE_SESSION_VALID"
                }
                PureSessionReconcileClassification.KeepCurrentSession(
                    sessionId = session.sessionId,
                    state = session.sessionState,
                    reason = reason
                )
            }

            AlarmSessionState.WAKE_CHECK_ACTIVE.name -> {
                val expired = if (currentBootCount > 0L &&
                    session.wakeCheckBootCount > 0L &&
                    session.wakeCheckBootCount == currentBootCount &&
                    session.wakeCheckDeadlineElapsedMs > 0L
                ) {
                    nowElapsedRealtimeMs >= session.wakeCheckDeadlineElapsedMs
                } else {
                    session.wakeCheckDeadlineEpochMs > 0L &&
                        nowWallClockMs >= session.wakeCheckDeadlineEpochMs
                }
                if (expired) {
                    PureSessionReconcileClassification.RefireRequired(
                        sessionId = session.sessionId,
                        reason = "WAKE_CHECK_TIMEOUT_REQUIRED"
                    )
                } else {
                    PureSessionReconcileClassification.KeepCurrentSession(
                        sessionId = session.sessionId,
                        state = session.sessionState,
                        reason = "ACTIVE_SESSION_VALID"
                    )
                }
            }

            else -> {
                PureSessionReconcileClassification.KeepCurrentSession(
                    sessionId = session.sessionId,
                    state = session.sessionState,
                    reason = "UNHANDLED_STATE_RETAINED"
                )
            }
        }
    }

    private fun validateR06Provenance(
        session: AlarmSessionEntity,
        alarm: Alarm?,
        occurrence: IssuedOccurrence?,
        intent: DurableOperationIntent?,
        metaRestoreEpoch: Long,
        snoozeToken: String?
    ): String? {
        if (alarm == null) return "ALARM_ROW_ABSENT_SOT_FAIL_CLOSED"
        if (!alarm.isEnabled) return "ALARM_DISABLED"
        if (alarm.generation != session.generation) return "GENERATION_MISMATCH"

        if (metaRestoreEpoch <= 0L) return "RESTORE_EPOCH_ABSENT_OR_INVALID_SOT_FAIL_CLOSED"

        if (occurrence == null && intent == null) return "MISSING_SNOOZE_WITNESSES"
        if (occurrence == null || intent == null) return "PARTIAL_SNOOZE_WITNESS_ABSENT"

        val occToken = occurrence.issueToken
        val intentToken = intent.operationToken
        if (occToken.isBlank() || intentToken.isBlank() || occToken != intentToken) {
            return "TOKEN_PROVENANCE_MISMATCH"
        }

        if (intent.operationKind != "SNOOZE") return "NON_SNOOZE_OPERATION_KIND"
        if (occurrence.activatedAt != null) return "UNEXPECTED_ACTIVATED_AT_ON_SNOOZE"

        if (occurrence.alarmId != session.alarmId || intent.alarmId != session.alarmId) {
            return "OCCURRENCE_ALARM_ID_MISMATCH"
        }
        if (occurrence.alarmGeneration != session.generation) {
            return "OCCURRENCE_GENERATION_MISMATCH"
        }
        if (occurrence.scheduleRevision > 0L && occurrence.scheduleRevision != session.revision.toLong()) {
            return "OCCURRENCE_REVISION_MISMATCH"
        }
        if (occurrence.restoreEpoch <= 0L || occurrence.restoreEpoch != metaRestoreEpoch) {
            return "RESTORE_EPOCH_MISMATCH"
        }
        if (occurrence.authorityInstanceToken != null && occurrence.authorityInstanceToken != session.admissionKey) {
            return "AUTHORITY_PROVENANCE_MISMATCH"
        }
        if (occurrence.scheduledAt != session.refireEpochMs || intent.candidateSnoozeAt != session.refireEpochMs) {
            return "SCHEDULED_AT_REFIRE_MISMATCH"
        }

        if (intent.incarnationId != session.sessionId) {
            return "INTENT_SESSION_MISMATCH"
        }
        if (intent.originalFireId.isNullOrBlank() || intent.originalFireId != session.fireId) {
            return "ORIGINAL_FIRE_ID_MISMATCH"
        }
        if (intent.originalScheduledAt == null || intent.originalScheduledAt <= 0L || intent.originalScheduledAt != session.canonicalBaseTriggerMs) {
            return "ORIGINAL_SCHEDULED_AT_MISMATCH"
        }
        if (intent.expectedOwnerToken != null && intent.expectedOwnerToken != session.admissionKey) {
            return "INTENT_OWNER_MISMATCH"
        }
        if (intent.expectedRestoreEpoch != null && intent.expectedRestoreEpoch != metaRestoreEpoch) {
            return "INTENT_RESTORE_EPOCH_MISMATCH"
        }
        if (intent.expectedScheduleRevision != null && intent.expectedScheduleRevision != session.revision.toLong()) {
            return "INTENT_REVISION_MISMATCH"
        }

        if (snoozeToken != null) {
            if (snoozeToken == session.sessionId || snoozeToken == session.admissionKey) {
                return "SNOOZE_TOKEN_CONFLATED_WITH_SESSION_IDENTITY"
            }
        }
        return null
    }
}
