package com.sysadmindoc.alarmclock.domain.session

import android.content.Context
import com.sysadmindoc.alarmclock.data.local.AlarmDao
import com.sysadmindoc.alarmclock.data.local.AlarmDatabase
import com.sysadmindoc.alarmclock.data.local.DurableOperationIntentDao
import com.sysadmindoc.alarmclock.data.local.IssuedOccurrenceDao
import com.sysadmindoc.alarmclock.data.local.ScheduleAuthorityDao
import com.sysadmindoc.alarmclock.data.local.entity.AlarmSessionEntity
import com.sysadmindoc.alarmclock.data.local.entity.DurableOperationIntent
import com.sysadmindoc.alarmclock.data.local.entity.IssuedOccurrence
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.data.repository.AlarmSessionRepository
import com.sysadmindoc.alarmclock.domain.AlarmScheduler
import com.sysadmindoc.alarmclock.domain.CanonicalSnoozeArmOutcome
import com.sysadmindoc.alarmclock.domain.CanonicalSnoozeScheduleRequest
import com.sysadmindoc.alarmclock.domain.ScheduleAuthorityOwner
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.coroutineContext
import javax.inject.Inject
import javax.inject.Singleton

sealed class ReconcileCasResult {
    data object BridgeInactive : ReconcileCasResult()

    data class CasSuccess(
        val updatedSession: AlarmSessionEntity,
        val postCommitIntent: PostCommitIntent
    ) : ReconcileCasResult()

    data class NoCasExecuted(
        val classification: PureSessionReconcileClassification,
        val reason: String
    ) : ReconcileCasResult()

    data class CasConflict(
        val outcome: SessionTransitionOutcome
    ) : ReconcileCasResult()

    data class CasFailed(
        val reason: String,
        val cause: Throwable? = null
    ) : ReconcileCasResult()
}

/**
 * Connects [PureSessionReconcileClassification] to authoritative Room 6-fence CAS transitions
 * via [AlarmSessionTransitionEngine] and [AlarmSessionRepository] (KNO-163 P3B-A3).
 *
 * Enforces:
 * 1. Production OFF Guard ([SessionRuntimeBridgeAuthority.isBridgeActive])
 * 2. Restore Fence Gate (L1 RestoreJournalCoordinator fence via ScheduleAuthorityOwner)
 * 3. Per-Alarm Shared Slot Lock (L2 per-alarm slot lock strictly via ScheduleAuthorityOwner; ZERO fallbacks to private mutex maps)
 * 4. Strict Source-of-Truth Fail-Closed (Zero fallbacks to caller hints for Alarm/restoreEpoch)
 * 5. Strict Token Authority & Witness Disambiguation (Zero candidateOccs.firstOrNull(); token authorized ONLY when exactly 1 candidate matches durable identity)
 * 6. Fresh Witness Re-Read (Session, Alarm, Occurrence, Intent, restoreEpoch)
 * 7. 6-Fence CAS Transition & Exact Rearm Dispatch:
 *    - TerminalRequired -> AbsoluteTimeout -> COMPLETED
 *    - RefireRequired -> SnoozeRefire -> FIRING
 *    - EffectReconcileRequired (EXACT_OS_REARM) -> scheduleCanonicalSnoozeTokenized -> Armed
 *
 * Performs ZERO OS AlarmManager calls, ZERO WorkManager enqueues, ZERO direct DAO writes.
 */
@Singleton
class AuthoritativeSessionCasReconciler @Inject constructor(
    private val context: Context,
    private val authority: SessionRuntimeBridgeAuthority,
    private val transitionEngine: AlarmSessionTransitionEngine,
    private val repository: AlarmSessionRepository,
    private val database: AlarmDatabase,
    private val scheduleAuthorityOwnerProvider: javax.inject.Provider<ScheduleAuthorityOwner>? = null,
    private val schedulerProvider: javax.inject.Provider<AlarmScheduler>? = null
) {

    suspend fun reconcileSessionCas(
        sessionId: String,
        alarmHint: Alarm? = null,
        occurrenceHint: IssuedOccurrence? = null,
        intentHint: DurableOperationIntent? = null,
        nowWallClockMs: Long,
        nowElapsedRealtimeMs: Long,
        currentBootCount: Long,
        isLocalPiPresent: Boolean? = null
    ): ReconcileCasResult {
        // 1. Production OFF Guard
        if (!authority.isBridgeActive()) {
            return ReconcileCasResult.BridgeInactive
        }

        // Read initial session from DB to find alarmId for slot locking
        val initialSession = repository.getSessionById(sessionId)
            ?: return ReconcileCasResult.CasFailed("SESSION_NOT_FOUND")

        // 2. Obtain Shared Slot Lock Authority from ScheduleAuthorityOwner (Strict: ZERO fallback to private mutex map)
        val owner = scheduleAuthorityOwnerProvider?.get()
            ?: return ReconcileCasResult.CasFailed("SCHEDULE_AUTHORITY_OWNER_UNAVAILABLE")

        val slotMutex = ScheduleAuthorityOwner.sharedSlotMutexForOrNull(owner, initialSession.alarmId)
            ?: return ReconcileCasResult.CasFailed("SHARED_SLOT_LOCK_UNAVAILABLE")

        // 3. L1 Restore Fence Gate & L2 Shared Per-Alarm Slot Locking
        return ScheduleAuthorityOwner.withAuthenticatedRecoveryGate(
            context = context,
            onBlocked = {
                ReconcileCasResult.NoCasExecuted(
                    PureSessionReconcileClassification.Quarantine(initialSession.alarmId, null, "RESTORE_PREPARED_FENCE"),
                    "RESTORE_PREPARED_FENCE"
                )
            }
        ) {
            val activeLocks = coroutineContext[ScheduleAuthorityOwner.ActiveMainSlotLockContext]

            val executeLocked: suspend () -> ReconcileCasResult = {
                executeAuthoritativeReconcileLocked(
                    sessionId = sessionId,
                    alarmHint = alarmHint,
                    occurrenceHint = occurrenceHint,
                    intentHint = intentHint,
                    nowWallClockMs = nowWallClockMs,
                    nowElapsedRealtimeMs = nowElapsedRealtimeMs,
                    currentBootCount = currentBootCount,
                    isLocalPiPresent = isLocalPiPresent
                )
            }

            if (activeLocks != null && activeLocks.isHeld(slotMutex)) {
                executeLocked()
            } else {
                slotMutex.withLock {
                    val updatedLocks = (activeLocks ?: ScheduleAuthorityOwner.ActiveMainSlotLockContext.empty()).plus(slotMutex)
                    kotlinx.coroutines.withContext(updatedLocks) {
                        executeLocked()
                    }
                }
            }
        }
    }

    private suspend fun executeAuthoritativeReconcileLocked(
        sessionId: String,
        alarmHint: Alarm?,
        occurrenceHint: IssuedOccurrence?,
        intentHint: DurableOperationIntent?,
        nowWallClockMs: Long,
        nowElapsedRealtimeMs: Long,
        currentBootCount: Long,
        isLocalPiPresent: Boolean?
    ): ReconcileCasResult {
        // 4. Strict Source-of-Truth DB Re-Read (Anti-ABA & Zero Unsafe Fallbacks)
        val freshSession = repository.getSessionById(sessionId)
            ?: return ReconcileCasResult.CasFailed("SESSION_NOT_FOUND_ON_REREAD")

        if (freshSession.sessionState == AlarmSessionState.COMPLETED.name) {
            return ReconcileCasResult.NoCasExecuted(
                PureSessionReconcileClassification.KeepCurrentSession(
                    sessionId = sessionId,
                    state = freshSession.sessionState,
                    reason = "TERMINAL_IMMUTABLE"
                ),
                "SESSION_ALREADY_COMPLETED_ON_REREAD"
            )
        }

        // Strict SOT: Alarm row MUST exist in DB (Zero fallback to alarmHint for mutation authority)
        val freshAlarm = database.alarmDao().getById(freshSession.alarmId)
            ?: return ReconcileCasResult.NoCasExecuted(
                PureSessionReconcileClassification.Quarantine(freshSession.alarmId, null, "ALARM_ROW_ABSENT_SOT_FAIL_CLOSED"),
                "ALARM_ROW_ABSENT_SOT_FAIL_CLOSED"
            )

        // Strict SOT: Meta restoreEpoch MUST exist and be valid > 0L in DB
        val metaEntity = database.scheduleAuthorityDao().getMetaById(1)
        val metaRestoreEpoch = metaEntity?.restoreEpoch?.takeIf { it > 0L }
            ?: return ReconcileCasResult.NoCasExecuted(
                PureSessionReconcileClassification.Quarantine(freshSession.alarmId, null, "RESTORE_EPOCH_ABSENT_OR_INVALID_SOT_FAIL_CLOSED"),
                "RESTORE_EPOCH_ABSENT_OR_INVALID_SOT_FAIL_CLOSED"
            )

        // 5 & 6. Strict Token Authority, Witness Disambiguation & Fresh Witness Pure Classification
        val (freshClassification, freshOcc, freshIntent) = resolveAndClassifyWithWitnesses(
            session = freshSession,
            freshAlarm = freshAlarm,
            metaRestoreEpoch = metaRestoreEpoch,
            issuedOccurrenceDao = database.issuedOccurrenceDao(),
            durableOperationIntentDao = database.durableOperationIntentDao(),
            nowWallClockMs = nowWallClockMs,
            nowElapsedRealtimeMs = nowElapsedRealtimeMs,
            currentBootCount = currentBootCount,
            occurrenceHint = occurrenceHint,
            intentHint = intentHint,
            isLocalPiPresent = isLocalPiPresent
        )

        // 7. Authoritative 6-Fence CAS Execution or Qualified Exact Rearm Dispatch
        return when (freshClassification) {
            is PureSessionReconcileClassification.TerminalRequired -> {
                val outcome = executeTerminalCleanup(
                    transitionEngine = transitionEngine,
                    session = freshSession,
                    terminalReason = freshClassification.terminalReason,
                    nowWallClockMs = nowWallClockMs,
                    nowElapsedRealtimeMs = nowElapsedRealtimeMs,
                    currentBootCount = currentBootCount
                )
                mapOutcomeToReconcileCasResult(outcome)
            }

            is PureSessionReconcileClassification.RefireRequired -> {
                val refireEvent = when (freshSession.sessionState) {
                    AlarmSessionState.WAKE_CHECK_ACTIVE.name -> AlarmSessionEvent.WakeCheckTimeout(
                        timestampEpochMs = nowWallClockMs,
                        deferFgTimerStartUntilElection = true
                    )
                    else -> AlarmSessionEvent.SnoozeRefire(
                        timestampEpochMs = nowWallClockMs,
                        deferFgTimerStartUntilElection = true
                    )
                }
                val outcome = transitionEngine.transitionSession(
                    sessionId = freshSession.sessionId,
                    event = refireEvent,
                    expectedVersion = freshSession.sessionVersion,
                    expectedState = freshSession.sessionState,
                    expectedAdmissionKey = freshSession.admissionKey,
                    expectedGeneration = freshSession.generation,
                    expectedRevision = freshSession.revision,
                    currentWallClockMs = nowWallClockMs,
                    currentElapsedRealtimeMs = nowElapsedRealtimeMs,
                    currentBootCount = currentBootCount
                )
                mapOutcomeToReconcileCasResult(outcome)
            }

            is PureSessionReconcileClassification.EffectReconcileRequired -> {
                if (kotlinx.coroutines.currentCoroutineContext()[DeferOsEffectsContext] != null) {
                    return ReconcileCasResult.NoCasExecuted(
                        freshClassification,
                        "OS_REARM_DEFERRED_DE_CE_FAILED"
                    )
                }
                if (freshClassification.isQualified &&
                    freshClassification.effectKind == PureSessionReconcileClassification.EffectReconcileRequired.EffectKind.EXACT_OS_REARM
                ) {
                    val token = freshOcc?.issueToken ?: freshIntent?.operationToken
                    val scheduler = schedulerProvider?.get()
                    if (token != null && scheduler != null) {
                        val armResult = scheduler.scheduleCanonicalSnoozeTokenized(
                            bridgeAuthority = authority,
                            request = CanonicalSnoozeScheduleRequest(
                                sessionId = freshSession.sessionId,
                                sessionAdmissionKey = freshSession.admissionKey,
                                alarmId = freshSession.alarmId,
                                snoozeAtMillis = freshSession.refireEpochMs,
                                snoozeIssueToken = token,
                                originalFireId = freshSession.fireId,
                                originalScheduledAt = freshSession.canonicalBaseTriggerMs,
                                expectedAlarmGeneration = freshSession.generation,
                                expectedSessionRevision = freshSession.revision,
                                nowMs = nowWallClockMs
                            )
                        )
                        return mapArmResultToReconcileCasResult(freshSession, armResult)
                    }
                }
                ReconcileCasResult.NoCasExecuted(freshClassification, "QUALIFIED_EXACT_REARM_EFFECT")
            }

            else -> ReconcileCasResult.NoCasExecuted(freshClassification, "NON_CAS_CLASSIFICATION")
        }
    }

    private fun mapOutcomeToReconcileCasResult(outcome: SessionTransitionOutcome): ReconcileCasResult {
        return when (outcome) {
            is SessionTransitionOutcome.Success -> ReconcileCasResult.CasSuccess(
                updatedSession = outcome.session,
                postCommitIntent = outcome.postCommitIntent
            )
            is SessionTransitionOutcome.ConflictRejected,
            is SessionTransitionOutcome.StaleEventRejected,
            is SessionTransitionOutcome.TerminalImmutable -> ReconcileCasResult.CasConflict(outcome)

            is SessionTransitionOutcome.RepositoryWriteFailed -> ReconcileCasResult.CasFailed("REPOSITORY_WRITE_FAILED", outcome.throwable)
            is SessionTransitionOutcome.SessionNotFound -> ReconcileCasResult.CasFailed("SESSION_NOT_FOUND_ON_CAS")
            is SessionTransitionOutcome.InvalidStateTransition -> ReconcileCasResult.CasFailed("INVALID_STATE_TRANSITION")
            is SessionTransitionOutcome.DuplicateAdmissionRejected -> ReconcileCasResult.CasFailed("DUPLICATE_ADMISSION_REJECTED")
            is SessionTransitionOutcome.SnoozeCapExceeded -> ReconcileCasResult.CasFailed("SNOOZE_CAP_EXCEEDED")
            is SessionTransitionOutcome.DeadlineExpired -> ReconcileCasResult.CasFailed("DEADLINE_EXPIRED")
        }
    }

    private fun mapArmResultToReconcileCasResult(
        session: AlarmSessionEntity,
        armOutcome: CanonicalSnoozeArmOutcome
    ): ReconcileCasResult {
        return when (armOutcome) {
            is CanonicalSnoozeArmOutcome.Armed -> ReconcileCasResult.CasSuccess(
                updatedSession = session,
                postCommitIntent = PostCommitIntent.None
            )
            is CanonicalSnoozeArmOutcome.BridgeInactive -> ReconcileCasResult.BridgeInactive
            is CanonicalSnoozeArmOutcome.WitnessRejected -> ReconcileCasResult.NoCasExecuted(
                PureSessionReconcileClassification.Quarantine(session.alarmId, null, armOutcome.reason),
                armOutcome.reason
            )
            is CanonicalSnoozeArmOutcome.PermissionBlocked -> ReconcileCasResult.CasFailed(armOutcome.reason)
            is CanonicalSnoozeArmOutcome.OsRegistrationFailed -> ReconcileCasResult.CasFailed(
                "OS_REGISTRATION_FAILED",
                armOutcome.cause
            )
            is CanonicalSnoozeArmOutcome.CompensationCancelled,
            is CanonicalSnoozeArmOutcome.CompensationUncertain -> ReconcileCasResult.CasFailed("EXACT_REARM_COMPENSATION_FAILED")
        }
    }

    internal object DeferOsEffectsContext : kotlin.coroutines.CoroutineContext.Element,
        kotlin.coroutines.CoroutineContext.Key<DeferOsEffectsContext> {
        override val key: kotlin.coroutines.CoroutineContext.Key<*> = this
    }

    companion object {
        internal data class WitnessClassificationResult(
            val classification: PureSessionReconcileClassification,
            val occurrence: IssuedOccurrence?,
            val intent: DurableOperationIntent?
        )

        /**
         * Shared KNO-163 R06 Witness Authorization + Deadline Classification helper reused by both
         * [AuthoritativeSessionCasReconciler] and [AlarmSessionRuntimeBridge].
         *
         * Fails closed to [PureSessionReconcileClassification.Quarantine] whenever a SNOOZED session
         * lacks required witness DAOs or valid provenance (ZERO optional-DAO fallback bypassing R06).
         */
        internal suspend fun classifyCandidateWithR06Witnesses(
            session: AlarmSessionEntity,
            alarmDao: AlarmDao?,
            scheduleAuthorityDao: ScheduleAuthorityDao?,
            issuedOccurrenceDao: IssuedOccurrenceDao?,
            durableOperationIntentDao: DurableOperationIntentDao?,
            nowWallClockMs: Long,
            nowElapsedRealtimeMs: Long,
            currentBootCount: Long,
            isLocalPiPresent: Boolean? = null
        ): PureSessionReconcileClassification {
            if (session.sessionState == AlarmSessionState.COMPLETED.name) {
                return PureSessionReconcileClassification.KeepCurrentSession(
                    sessionId = session.sessionId,
                    state = session.sessionState,
                    reason = "TERMINAL_IMMUTABLE"
                )
            }
            if (session.sessionState != AlarmSessionState.SNOOZED.name) {
                return PureSessionReconcileClassifier.classify(
                    session = session,
                    nowWallClockMs = nowWallClockMs,
                    nowElapsedRealtimeMs = nowElapsedRealtimeMs,
                    currentBootCount = currentBootCount,
                    isLocalPiPresent = isLocalPiPresent
                )
            }
            if (alarmDao == null ||
                scheduleAuthorityDao == null ||
                issuedOccurrenceDao == null ||
                durableOperationIntentDao == null
            ) {
                return PureSessionReconcileClassification.Quarantine(
                    alarmId = session.alarmId,
                    snoozeIssueToken = null,
                    reason = "SNOOZE_WITNESS_DAOS_UNAVAILABLE_FAIL_CLOSED"
                )
            }
            val freshAlarm = alarmDao.getById(session.alarmId)
                ?: return PureSessionReconcileClassification.Quarantine(
                    alarmId = session.alarmId,
                    snoozeIssueToken = null,
                    reason = "ALARM_ROW_ABSENT_SOT_FAIL_CLOSED"
                )
            val metaRestoreEpoch = scheduleAuthorityDao.getMetaById(1)?.restoreEpoch?.takeIf { it > 0L }
                ?: return PureSessionReconcileClassification.Quarantine(
                    alarmId = session.alarmId,
                    snoozeIssueToken = null,
                    reason = "RESTORE_EPOCH_ABSENT_OR_INVALID_SOT_FAIL_CLOSED"
                )
            return resolveAndClassifyWithWitnesses(
                session = session,
                freshAlarm = freshAlarm,
                metaRestoreEpoch = metaRestoreEpoch,
                issuedOccurrenceDao = issuedOccurrenceDao,
                durableOperationIntentDao = durableOperationIntentDao,
                nowWallClockMs = nowWallClockMs,
                nowElapsedRealtimeMs = nowElapsedRealtimeMs,
                currentBootCount = currentBootCount,
                isLocalPiPresent = isLocalPiPresent
            ).classification
        }

        private suspend fun resolveAndClassifyWithWitnesses(
            session: AlarmSessionEntity,
            freshAlarm: Alarm,
            metaRestoreEpoch: Long,
            issuedOccurrenceDao: IssuedOccurrenceDao,
            durableOperationIntentDao: DurableOperationIntentDao,
            nowWallClockMs: Long,
            nowElapsedRealtimeMs: Long,
            currentBootCount: Long,
            occurrenceHint: IssuedOccurrence? = null,
            intentHint: DurableOperationIntent? = null,
            isLocalPiPresent: Boolean? = null
        ): WitnessClassificationResult {
            val freshOcc: IssuedOccurrence?
            val freshIntent: DurableOperationIntent?

            if (session.sessionState == AlarmSessionState.SNOOZED.name) {
                val candidateOccs = issuedOccurrenceDao.getOccurrencesByAlarmAndScheduledAt(
                    session.alarmId,
                    session.refireEpochMs
                )
                val matchingOccs = candidateOccs.filter { occ ->
                    occ.alarmId == session.alarmId &&
                        occ.alarmGeneration == session.generation &&
                        occ.scheduledAt == session.refireEpochMs &&
                        occ.scheduleRevision == session.revision.toLong() &&
                        occ.authorityInstanceToken == session.admissionKey &&
                        occ.restoreEpoch > 0L &&
                        occ.restoreEpoch == metaRestoreEpoch
                }
                val selectedOcc = if (matchingOccs.size == 1) matchingOccs.single() else null
                if (selectedOcc == null) {
                    val quarantineReason = if (candidateOccs.size > 1 || matchingOccs.size > 1) {
                        "AMBIGUOUS_SNOOZE_TOKEN_CANDIDATES"
                    } else {
                        "MISSING_SNOOZE_WITNESSES"
                    }
                    return WitnessClassificationResult(
                        classification = PureSessionReconcileClassification.Quarantine(
                            alarmId = session.alarmId,
                            snoozeIssueToken = occurrenceHint?.issueToken ?: intentHint?.operationToken,
                            reason = quarantineReason
                        ),
                        occurrence = null,
                        intent = null
                    )
                }
                freshOcc = selectedOcc
                freshIntent = durableOperationIntentDao.getIntentByToken(selectedOcc.issueToken)
            } else {
                freshOcc = occurrenceHint
                freshIntent = intentHint
            }

            val classification = PureSessionReconcileClassifier.classify(
                session = session,
                alarm = freshAlarm,
                occurrence = freshOcc,
                intent = freshIntent,
                nowWallClockMs = nowWallClockMs,
                nowElapsedRealtimeMs = nowElapsedRealtimeMs,
                currentBootCount = currentBootCount,
                metaRestoreEpoch = metaRestoreEpoch,
                isLocalPiPresent = isLocalPiPresent
            )
            return WitnessClassificationResult(classification, freshOcc, freshIntent)
        }

        internal suspend fun executeTerminalCleanup(
            transitionEngine: AlarmSessionTransitionEngine,
            session: AlarmSessionEntity,
            terminalReason: String,
            nowWallClockMs: Long,
            nowElapsedRealtimeMs: Long,
            currentBootCount: Long
        ): SessionTransitionOutcome {
            return transitionEngine.transitionSession(
                sessionId = session.sessionId,
                event = AlarmSessionEvent.AbsoluteTimeout(nowWallClockMs, terminalReason),
                expectedVersion = session.sessionVersion,
                expectedState = session.sessionState,
                expectedAdmissionKey = session.admissionKey,
                expectedGeneration = session.generation,
                expectedRevision = session.revision,
                currentWallClockMs = nowWallClockMs,
                currentElapsedRealtimeMs = nowElapsedRealtimeMs,
                currentBootCount = currentBootCount
            )
        }
    }
}
