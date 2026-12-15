package com.sysadmindoc.alarmclock.domain.session

import androidx.annotation.VisibleForTesting
import com.sysadmindoc.alarmclock.data.local.ForegroundCasUpdateStatus
import com.sysadmindoc.alarmclock.data.local.entity.AlarmSessionEntity
import com.sysadmindoc.alarmclock.data.repository.AlarmSessionRepository
import com.sysadmindoc.alarmclock.domain.DeadlineEvaluationResult
import com.sysadmindoc.alarmclock.domain.SessionDeadlineEvaluator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Production-quality, inactive canonical Serialized Session Transition Core (KNO-161 / KNO-164).
 * Single canonical writer of active alarm session state via cross-alarm writer mutex + 6-fence Room CAS.
 */
class AlarmSessionTransitionEngine(
    private val repository: AlarmSessionRepository,
    private val deadlineEvaluator: SessionDeadlineEvaluator = SessionDeadlineEvaluator,
    private val admissionFactory: NormalAlarmAdmissionFactory = NormalAlarmAdmissionFactory()
) {
    private val writerMutex = Mutex()

    @VisibleForTesting
    internal var testBeforeCasCommitHook: (suspend () -> Unit)? = null

    suspend fun admitSession(event: AlarmSessionEvent.AdmitSession): SessionTransitionOutcome = writerMutex.withLock {
        val prepared = admissionFactory.prepareAdmission(event)
        val sessionEntity = prepared.session
        val tombstoneEntity = prepared.tombstone
        val sessionId = sessionEntity.sessionId
        val admissionKey = tombstoneEntity.admissionKey

        return@withLock try {
            repository.admitSession(sessionEntity, tombstoneEntity)
            val insertedSession = repository.getSessionById(sessionId) ?: sessionEntity
            SessionTransitionOutcome.Success(insertedSession, PostCommitIntent.None)
        } catch (e: CancellationException) {
            throw e
        } catch (_: android.database.sqlite.SQLiteConstraintException) {
            SessionTransitionOutcome.DuplicateAdmissionRejected(admissionKey)
        } catch (e: Exception) {
            SessionTransitionOutcome.RepositoryWriteFailed(sessionId, e)
        }
    }

    suspend fun transitionSession(
        sessionId: String,
        event: AlarmSessionEvent,
        expectedVersion: Long,
        expectedState: String,
        expectedAdmissionKey: String,
        expectedGeneration: Int,
        expectedRevision: Int,
        currentWallClockMs: Long,
        currentElapsedRealtimeMs: Long,
        currentBootCount: Long,
        requireForegroundOwner: Boolean = false,
        expectedWatermark: Long? = null
    ): SessionTransitionOutcome = writerMutex.withLock {
        // 1. Read canonical session from DB
        val session = try {
            repository.getSessionById(sessionId)
                ?: return@withLock SessionTransitionOutcome.SessionNotFound(sessionId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return@withLock SessionTransitionOutcome.RepositoryWriteFailed(sessionId, e)
        }

        // 2. Terminal State Immutability Guard
        if (session.sessionState == AlarmSessionState.COMPLETED.name) {
            return@withLock SessionTransitionOutcome.TerminalImmutable(sessionId, session.terminalReason)
        }

        // 2.5. Atomic Foreground Owner Verification inside writerMutex (F29)
        if (requireForegroundOwner) {
            val nonCompletedDesc = try {
                repository.getNonCompletedSessionsDesc()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return@withLock SessionTransitionOutcome.RepositoryWriteFailed(sessionId, e)
            }
            val seenSequences = HashSet<Long>(nonCompletedDesc.size)
            val integrityViolated = nonCompletedDesc.any { candidate ->
                candidate.creationSequence <= 0L ||
                    !seenSequences.add(candidate.creationSequence) ||
                    candidate.bootCount <= 0L ||
                    (candidate.creationSequence >= session.creationSequence &&
                        candidate.sessionState !in NON_TERMINAL_STATES)
            }
            if (integrityViolated) {
                return@withLock SessionTransitionOutcome.StaleEventRejected(
                    sessionId,
                    "UPPER_SESSION_UNKNOWN_OR_QUARANTINE"
                )
            }
            val foregroundSession = nonCompletedDesc.firstOrNull()
            if (foregroundSession == null || foregroundSession.sessionId != session.sessionId) {
                return@withLock SessionTransitionOutcome.StaleEventRejected(
                    sessionId,
                    "NON_FOREGROUND_OWNER_REJECTED"
                )
            }
        }

        // 3. Deadline / Monotonic 5h / BootCount Fail-Closed Check
        val deadlineResult = deadlineEvaluator.evaluate(
            session = session,
            currentWallClockMs = currentWallClockMs,
            currentElapsedRealtimeMs = currentElapsedRealtimeMs,
            currentBootCount = currentBootCount
        )

        if (deadlineResult is DeadlineEvaluationResult.ExpiredTimeout) {
            val defaultTimeoutReason = if (
                deadlineResult.reason == "REBOOT_BOOT_COUNT_INVALID_OR_MISMATCHED" &&
                session.bootCount > 0L &&
                currentBootCount > session.bootCount
            ) {
                "CROSS_BOOT_UNCERTAIN_TIME"
            } else {
                "ABSOLUTE_TIMEOUT"
            }
            val timeoutReason = (event as? AlarmSessionEvent.AbsoluteTimeout)?.reason?.takeIf { it.isNotBlank() }
                ?: defaultTimeoutReason
            val decision = PureSessionTransitionEvaluator.evaluate(
                session = session,
                event = AlarmSessionEvent.AbsoluteTimeout(currentWallClockMs, timeoutReason),
                elapsedRealtimeMs = currentElapsedRealtimeMs,
                bootCount = currentBootCount
            )
            return@withLock executeCasWriteLocked(
                session = session,
                sessionId = sessionId,
                expectedVersion = expectedVersion,
                expectedState = expectedState,
                expectedAdmissionKey = expectedAdmissionKey,
                expectedGeneration = expectedGeneration,
                expectedRevision = expectedRevision,
                event = event,
                decision = decision,
                requireForegroundOwner = requireForegroundOwner,
                expectedWatermark = expectedWatermark
            )
        }

        // 4. Pure Transition Decision Evaluation
        val isForegroundOwnerForRefire = if (event is AlarmSessionEvent.SnoozeRefire ||
            event is AlarmSessionEvent.WakeCheckTimeout
        ) {
            val nonCompletedDesc = try {
                repository.getNonCompletedSessionsDesc()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return@withLock SessionTransitionOutcome.RepositoryWriteFailed(sessionId, e)
            }
            nonCompletedDesc.firstOrNull()?.sessionId == session.sessionId
        } else {
            true
        }
        val decision = PureSessionTransitionEvaluator.evaluate(
            session = session,
            event = event,
            elapsedRealtimeMs = currentElapsedRealtimeMs,
            bootCount = currentBootCount,
            isForegroundOwner = isForegroundOwnerForRefire
        )
        if (decision.errorOutcome != null) {
            return@withLock decision.errorOutcome
        }

        // 5. Execute 6-fence Guarded CAS Update (atomic Room @Transaction FG check when requireForegroundOwner=true)
        return@withLock executeCasWriteLocked(
            session = session,
            sessionId = sessionId,
            expectedVersion = expectedVersion,
            expectedState = expectedState,
            expectedAdmissionKey = expectedAdmissionKey,
            expectedGeneration = expectedGeneration,
            expectedRevision = expectedRevision,
            event = event,
            decision = decision,
            requireForegroundOwner = requireForegroundOwner,
            expectedWatermark = expectedWatermark,
            currentElapsedRealtimeMs = currentElapsedRealtimeMs,
            currentBootCount = currentBootCount
        )
    }

    private suspend fun executeCasWriteLocked(
        session: AlarmSessionEntity,
        sessionId: String,
        expectedVersion: Long,
        expectedState: String,
        expectedAdmissionKey: String,
        expectedGeneration: Int,
        expectedRevision: Int,
        event: AlarmSessionEvent,
        decision: TransitionDecision,
        requireForegroundOwner: Boolean,
        expectedWatermark: Long? = null,
        currentElapsedRealtimeMs: Long = session.createdElapsedRealtimeMs,
        currentBootCount: Long = session.bootCount
    ): SessionTransitionOutcome {
        testBeforeCasCommitHook?.invoke()

        if (requireForegroundOwner) {
            val newSnapshotJson = decision.newConfigurationSnapshotJson
            val status = try {
                if (newSnapshotJson != null) {
                    repository.casUpdateSessionStateIfForegroundOwnerWithSnapshot(
                        sessionId = sessionId,
                        expectedVersion = expectedVersion,
                        expectedState = expectedState,
                        expectedAdmissionKey = expectedAdmissionKey,
                        expectedGeneration = expectedGeneration,
                        expectedRevision = expectedRevision,
                        expectedFgTimerState = session.fgTimerState,
                        expectedFgAccumulatedElapsedMs = session.fgAccumulatedElapsedMs,
                        expectedFgSegmentStartElapsedMs = session.fgSegmentStartElapsedMs,
                        expectedFgSegmentBootCount = session.fgSegmentBootCount,
                        expectedConfigurationSnapshotJson = session.configurationSnapshotJson,
                        newState = decision.newState,
                        snoozeCount = decision.snoozeCount,
                        refireEpochMs = decision.refireEpochMs,
                        challengeUnlocked = decision.challengeUnlocked,
                        updatedAtEpochMs = decision.updatedAtEpochMs,
                        completedAtEpochMs = decision.completedAtEpochMs,
                        terminalReason = decision.terminalReason,
                        fgAccumulatedElapsedMs = decision.fgAccumulatedElapsedMs,
                        fgSegmentStartElapsedMs = decision.fgSegmentStartElapsedMs,
                        fgSegmentBootCount = decision.fgSegmentBootCount,
                        fgTimerState = decision.fgTimerState,
                        wakeCheckDeadlineElapsedMs = decision.wakeCheckDeadlineElapsedMs,
                        wakeCheckDeadlineEpochMs = decision.wakeCheckDeadlineEpochMs,
                        wakeCheckBootCount = decision.wakeCheckBootCount,
                        newConfigurationSnapshotJson = newSnapshotJson,
                        expectedWatermark = expectedWatermark
                    )
                } else {
                    repository.casUpdateSessionStateIfForegroundOwner(
                        sessionId = sessionId,
                        expectedVersion = expectedVersion,
                        expectedState = expectedState,
                        expectedAdmissionKey = expectedAdmissionKey,
                        expectedGeneration = expectedGeneration,
                        expectedRevision = expectedRevision,
                        expectedFgTimerState = session.fgTimerState,
                        expectedFgAccumulatedElapsedMs = session.fgAccumulatedElapsedMs,
                        expectedFgSegmentStartElapsedMs = session.fgSegmentStartElapsedMs,
                        expectedFgSegmentBootCount = session.fgSegmentBootCount,
                        newState = decision.newState,
                        snoozeCount = decision.snoozeCount,
                        refireEpochMs = decision.refireEpochMs,
                        challengeUnlocked = decision.challengeUnlocked,
                        updatedAtEpochMs = decision.updatedAtEpochMs,
                        completedAtEpochMs = decision.completedAtEpochMs,
                        terminalReason = decision.terminalReason,
                        fgAccumulatedElapsedMs = decision.fgAccumulatedElapsedMs,
                        fgSegmentStartElapsedMs = decision.fgSegmentStartElapsedMs,
                        fgSegmentBootCount = decision.fgSegmentBootCount,
                        fgTimerState = decision.fgTimerState,
                        wakeCheckDeadlineElapsedMs = decision.wakeCheckDeadlineElapsedMs,
                        wakeCheckDeadlineEpochMs = decision.wakeCheckDeadlineEpochMs,
                        wakeCheckBootCount = decision.wakeCheckBootCount,
                        expectedWatermark = expectedWatermark
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return SessionTransitionOutcome.RepositoryWriteFailed(sessionId, e)
            }
            return when (status) {
                ForegroundCasUpdateStatus.UPDATED -> SessionTransitionOutcome.Success(
                    session = session.copy(
                        sessionState = decision.newState,
                        sessionVersion = expectedVersion + 1,
                        snoozeCount = decision.snoozeCount,
                        refireEpochMs = decision.refireEpochMs,
                        challengeUnlocked = decision.challengeUnlocked,
                        updatedAtEpochMs = decision.updatedAtEpochMs,
                        completedAtEpochMs = decision.completedAtEpochMs,
                        terminalReason = decision.terminalReason,
                        configurationSnapshotJson = newSnapshotJson ?: session.configurationSnapshotJson,
                        fgAccumulatedElapsedMs = decision.fgAccumulatedElapsedMs,
                        fgSegmentStartElapsedMs = decision.fgSegmentStartElapsedMs,
                        fgSegmentBootCount = decision.fgSegmentBootCount,
                        fgTimerState = decision.fgTimerState,
                        wakeCheckDeadlineElapsedMs = decision.wakeCheckDeadlineElapsedMs,
                        wakeCheckDeadlineEpochMs = decision.wakeCheckDeadlineEpochMs,
                        wakeCheckBootCount = decision.wakeCheckBootCount
                    ),
                    postCommitIntent = decision.postCommitIntent
                )
                ForegroundCasUpdateStatus.SESSION_NOT_FOUND -> SessionTransitionOutcome.SessionNotFound(sessionId)
                ForegroundCasUpdateStatus.UPPER_SESSION_UNKNOWN_OR_QUARANTINE -> SessionTransitionOutcome.StaleEventRejected(
                    sessionId,
                    "UPPER_SESSION_UNKNOWN_OR_QUARANTINE"
                )
                ForegroundCasUpdateStatus.NON_FOREGROUND_OWNER_REJECTED -> SessionTransitionOutcome.StaleEventRejected(
                    sessionId,
                    "NON_FOREGROUND_OWNER_REJECTED"
                )
                ForegroundCasUpdateStatus.WATERMARK_MISMATCH -> SessionTransitionOutcome.StaleEventRejected(
                    sessionId,
                    "WATERMARK_MISMATCH_OR_STALE_LEASE"
                )
                ForegroundCasUpdateStatus.TERMINAL_IMMUTABLE,
                ForegroundCasUpdateStatus.CAS_CONFLICT -> classifyCasFailure(sessionId, expectedVersion, expectedState, event)
            }
        }

        // For non-deferred refire events (SnoozeRefire / WakeCheckTimeout) that evaluated as RUNNING,
        // verify FG ownership atomically inside Room @Transaction so concurrent B admission demotes timer to PAUSED_BG.
        var effectiveDecision = decision
        if ((event is AlarmSessionEvent.SnoozeRefire || event is AlarmSessionEvent.WakeCheckTimeout) &&
            decision.fgTimerState == "RUNNING"
        ) {
            val newSnapshotJson = decision.newConfigurationSnapshotJson
            val fgStatus = try {
                if (newSnapshotJson != null) {
                    repository.casUpdateSessionStateIfForegroundOwnerWithSnapshot(
                        sessionId = sessionId,
                        expectedVersion = expectedVersion,
                        expectedState = expectedState,
                        expectedAdmissionKey = expectedAdmissionKey,
                        expectedGeneration = expectedGeneration,
                        expectedRevision = expectedRevision,
                        expectedFgTimerState = session.fgTimerState,
                        expectedFgAccumulatedElapsedMs = session.fgAccumulatedElapsedMs,
                        expectedFgSegmentStartElapsedMs = session.fgSegmentStartElapsedMs,
                        expectedFgSegmentBootCount = session.fgSegmentBootCount,
                        expectedConfigurationSnapshotJson = session.configurationSnapshotJson,
                        newState = decision.newState,
                        snoozeCount = decision.snoozeCount,
                        refireEpochMs = decision.refireEpochMs,
                        challengeUnlocked = decision.challengeUnlocked,
                        updatedAtEpochMs = decision.updatedAtEpochMs,
                        completedAtEpochMs = decision.completedAtEpochMs,
                        terminalReason = decision.terminalReason,
                        fgAccumulatedElapsedMs = decision.fgAccumulatedElapsedMs,
                        fgSegmentStartElapsedMs = decision.fgSegmentStartElapsedMs,
                        fgSegmentBootCount = decision.fgSegmentBootCount,
                        fgTimerState = decision.fgTimerState,
                        wakeCheckDeadlineElapsedMs = decision.wakeCheckDeadlineElapsedMs,
                        wakeCheckDeadlineEpochMs = decision.wakeCheckDeadlineEpochMs,
                        wakeCheckBootCount = decision.wakeCheckBootCount,
                        newConfigurationSnapshotJson = newSnapshotJson,
                        expectedWatermark = expectedWatermark
                    )
                } else {
                    repository.casUpdateSessionStateIfForegroundOwner(
                        sessionId = sessionId,
                        expectedVersion = expectedVersion,
                        expectedState = expectedState,
                        expectedAdmissionKey = expectedAdmissionKey,
                        expectedGeneration = expectedGeneration,
                        expectedRevision = expectedRevision,
                        expectedFgTimerState = session.fgTimerState,
                        expectedFgAccumulatedElapsedMs = session.fgAccumulatedElapsedMs,
                        expectedFgSegmentStartElapsedMs = session.fgSegmentStartElapsedMs,
                        expectedFgSegmentBootCount = session.fgSegmentBootCount,
                        newState = decision.newState,
                        snoozeCount = decision.snoozeCount,
                        refireEpochMs = decision.refireEpochMs,
                        challengeUnlocked = decision.challengeUnlocked,
                        updatedAtEpochMs = decision.updatedAtEpochMs,
                        completedAtEpochMs = decision.completedAtEpochMs,
                        terminalReason = decision.terminalReason,
                        fgAccumulatedElapsedMs = decision.fgAccumulatedElapsedMs,
                        fgSegmentStartElapsedMs = decision.fgSegmentStartElapsedMs,
                        fgSegmentBootCount = decision.fgSegmentBootCount,
                        fgTimerState = decision.fgTimerState,
                        wakeCheckDeadlineElapsedMs = decision.wakeCheckDeadlineElapsedMs,
                        wakeCheckDeadlineEpochMs = decision.wakeCheckDeadlineEpochMs,
                        wakeCheckBootCount = decision.wakeCheckBootCount,
                        expectedWatermark = expectedWatermark
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return SessionTransitionOutcome.RepositoryWriteFailed(sessionId, e)
            }
            when (fgStatus) {
                ForegroundCasUpdateStatus.UPDATED -> {
                    return SessionTransitionOutcome.Success(
                        session = session.copy(
                            sessionState = decision.newState,
                            sessionVersion = expectedVersion + 1,
                            snoozeCount = decision.snoozeCount,
                            refireEpochMs = decision.refireEpochMs,
                            challengeUnlocked = decision.challengeUnlocked,
                            updatedAtEpochMs = decision.updatedAtEpochMs,
                            completedAtEpochMs = decision.completedAtEpochMs,
                            terminalReason = decision.terminalReason,
                            configurationSnapshotJson = newSnapshotJson ?: session.configurationSnapshotJson,
                            fgAccumulatedElapsedMs = decision.fgAccumulatedElapsedMs,
                            fgSegmentStartElapsedMs = decision.fgSegmentStartElapsedMs,
                            fgSegmentBootCount = decision.fgSegmentBootCount,
                            fgTimerState = decision.fgTimerState,
                            wakeCheckDeadlineElapsedMs = decision.wakeCheckDeadlineElapsedMs,
                            wakeCheckDeadlineEpochMs = decision.wakeCheckDeadlineEpochMs,
                            wakeCheckBootCount = decision.wakeCheckBootCount
                        ),
                        postCommitIntent = decision.postCommitIntent
                    )
                }
                ForegroundCasUpdateStatus.NON_FOREGROUND_OWNER_REJECTED -> {
                    effectiveDecision = PureSessionTransitionEvaluator.evaluate(
                        session = session,
                        event = event,
                        elapsedRealtimeMs = currentElapsedRealtimeMs,
                        bootCount = currentBootCount,
                        isForegroundOwner = false
                    )
                    val err = effectiveDecision.errorOutcome
                    if (err != null) {
                        return err
                    }
                }
                ForegroundCasUpdateStatus.SESSION_NOT_FOUND -> return SessionTransitionOutcome.SessionNotFound(sessionId)
                ForegroundCasUpdateStatus.UPPER_SESSION_UNKNOWN_OR_QUARANTINE -> return SessionTransitionOutcome.StaleEventRejected(
                    sessionId,
                    "UPPER_SESSION_UNKNOWN_OR_QUARANTINE"
                )
                ForegroundCasUpdateStatus.WATERMARK_MISMATCH -> return SessionTransitionOutcome.StaleEventRejected(
                    sessionId,
                    "WATERMARK_MISMATCH_OR_STALE_LEASE"
                )
                ForegroundCasUpdateStatus.TERMINAL_IMMUTABLE,
                ForegroundCasUpdateStatus.CAS_CONFLICT -> return classifyCasFailure(sessionId, expectedVersion, expectedState, event)
            }
        }

        val effectiveNewSnapshotJson = effectiveDecision.newConfigurationSnapshotJson
        val casSuccess = try {
            if (effectiveNewSnapshotJson != null) {
                repository.casUpdateSessionStateWithTimerAndSnapshot(
                    sessionId = sessionId,
                    expectedVersion = expectedVersion,
                    expectedState = expectedState,
                    expectedAdmissionKey = expectedAdmissionKey,
                    expectedGeneration = expectedGeneration,
                    expectedRevision = expectedRevision,
                    expectedFgTimerState = session.fgTimerState,
                    expectedFgAccumulatedElapsedMs = session.fgAccumulatedElapsedMs,
                    expectedFgSegmentStartElapsedMs = session.fgSegmentStartElapsedMs,
                    expectedFgSegmentBootCount = session.fgSegmentBootCount,
                    expectedConfigurationSnapshotJson = session.configurationSnapshotJson,
                    newState = effectiveDecision.newState,
                    snoozeCount = effectiveDecision.snoozeCount,
                    refireEpochMs = effectiveDecision.refireEpochMs,
                    challengeUnlocked = effectiveDecision.challengeUnlocked,
                    updatedAtEpochMs = effectiveDecision.updatedAtEpochMs,
                    completedAtEpochMs = effectiveDecision.completedAtEpochMs,
                    terminalReason = effectiveDecision.terminalReason,
                    fgAccumulatedElapsedMs = effectiveDecision.fgAccumulatedElapsedMs,
                    fgSegmentStartElapsedMs = effectiveDecision.fgSegmentStartElapsedMs,
                    fgSegmentBootCount = effectiveDecision.fgSegmentBootCount,
                    fgTimerState = effectiveDecision.fgTimerState,
                    wakeCheckDeadlineElapsedMs = effectiveDecision.wakeCheckDeadlineElapsedMs,
                    wakeCheckDeadlineEpochMs = effectiveDecision.wakeCheckDeadlineEpochMs,
                    wakeCheckBootCount = effectiveDecision.wakeCheckBootCount,
                    newConfigurationSnapshotJson = effectiveNewSnapshotJson
                )
            } else {
                repository.casUpdateSessionStateWithTimer(
                    sessionId = sessionId,
                    expectedVersion = expectedVersion,
                    expectedState = expectedState,
                    expectedAdmissionKey = expectedAdmissionKey,
                    expectedGeneration = expectedGeneration,
                    expectedRevision = expectedRevision,
                    expectedFgTimerState = session.fgTimerState,
                    expectedFgAccumulatedElapsedMs = session.fgAccumulatedElapsedMs,
                    expectedFgSegmentStartElapsedMs = session.fgSegmentStartElapsedMs,
                    expectedFgSegmentBootCount = session.fgSegmentBootCount,
                    newState = effectiveDecision.newState,
                    snoozeCount = effectiveDecision.snoozeCount,
                    refireEpochMs = effectiveDecision.refireEpochMs,
                    challengeUnlocked = effectiveDecision.challengeUnlocked,
                    updatedAtEpochMs = effectiveDecision.updatedAtEpochMs,
                    completedAtEpochMs = effectiveDecision.completedAtEpochMs,
                    terminalReason = effectiveDecision.terminalReason,
                    fgAccumulatedElapsedMs = effectiveDecision.fgAccumulatedElapsedMs,
                    fgSegmentStartElapsedMs = effectiveDecision.fgSegmentStartElapsedMs,
                    fgSegmentBootCount = effectiveDecision.fgSegmentBootCount,
                    fgTimerState = effectiveDecision.fgTimerState,
                    wakeCheckDeadlineElapsedMs = effectiveDecision.wakeCheckDeadlineElapsedMs,
                    wakeCheckDeadlineEpochMs = effectiveDecision.wakeCheckDeadlineEpochMs,
                    wakeCheckBootCount = effectiveDecision.wakeCheckBootCount
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return SessionTransitionOutcome.RepositoryWriteFailed(sessionId, e)
        }

        if (casSuccess) {
            val updatedSession = session.copy(
                sessionState = effectiveDecision.newState,
                sessionVersion = expectedVersion + 1,
                snoozeCount = effectiveDecision.snoozeCount,
                refireEpochMs = effectiveDecision.refireEpochMs,
                challengeUnlocked = effectiveDecision.challengeUnlocked,
                updatedAtEpochMs = effectiveDecision.updatedAtEpochMs,
                completedAtEpochMs = effectiveDecision.completedAtEpochMs,
                terminalReason = effectiveDecision.terminalReason,
                configurationSnapshotJson = effectiveNewSnapshotJson ?: session.configurationSnapshotJson,
                fgAccumulatedElapsedMs = effectiveDecision.fgAccumulatedElapsedMs,
                fgSegmentStartElapsedMs = effectiveDecision.fgSegmentStartElapsedMs,
                fgSegmentBootCount = effectiveDecision.fgSegmentBootCount,
                fgTimerState = effectiveDecision.fgTimerState,
                wakeCheckDeadlineElapsedMs = effectiveDecision.wakeCheckDeadlineElapsedMs,
                wakeCheckDeadlineEpochMs = effectiveDecision.wakeCheckDeadlineEpochMs,
                wakeCheckBootCount = effectiveDecision.wakeCheckBootCount
            )
            return SessionTransitionOutcome.Success(updatedSession, effectiveDecision.postCommitIntent)
        }

        // 6. On CAS zero-row result: Re-read canonical Session from DB and classify
        return classifyCasFailure(sessionId, expectedVersion, expectedState, event)
    }

    private suspend fun classifyCasFailure(
        sessionId: String,
        expectedVersion: Long,
        expectedState: String,
        event: AlarmSessionEvent
    ): SessionTransitionOutcome {
        val freshSession = try {
            repository.getSessionById(sessionId)
                ?: return SessionTransitionOutcome.SessionNotFound(sessionId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return SessionTransitionOutcome.RepositoryWriteFailed(sessionId, e)
        }

        if (freshSession.sessionState == AlarmSessionState.COMPLETED.name) {
            return SessionTransitionOutcome.TerminalImmutable(sessionId, freshSession.terminalReason)
        }

        if (freshSession.sessionVersion > expectedVersion) {
            if (isEventAlreadyApplied(freshSession, event, expectedState)) {
                return SessionTransitionOutcome.StaleEventRejected(sessionId, "EVENT_ALREADY_APPLIED")
            }
            return SessionTransitionOutcome.ConflictRejected(expectedVersion, freshSession.sessionVersion)
        }

        return SessionTransitionOutcome.ConflictRejected(expectedVersion, freshSession.sessionVersion)
    }

    private fun isEventAlreadyApplied(
        session: AlarmSessionEntity,
        event: AlarmSessionEvent,
        priorState: String
    ): Boolean {
        return when (event) {
            is AlarmSessionEvent.Snooze -> session.sessionState == AlarmSessionState.SNOOZED.name
            is AlarmSessionEvent.Stop -> session.sessionState == AlarmSessionState.COMPLETED.name || session.sessionState == AlarmSessionState.WAKE_CHECK_WAITING.name
            is AlarmSessionEvent.SnoozeRefire -> session.sessionState == AlarmSessionState.FIRING.name && priorState == AlarmSessionState.SNOOZED.name
            is AlarmSessionEvent.ActivateWakeCheck -> session.sessionState == AlarmSessionState.WAKE_CHECK_ACTIVE.name
            is AlarmSessionEvent.WakeCheckTimeout -> session.sessionState == AlarmSessionState.FIRING.name && priorState == AlarmSessionState.WAKE_CHECK_ACTIVE.name
            else -> false
        }
    }

    companion object {
        private val NON_TERMINAL_STATES = setOf(
            AlarmSessionState.FIRING.name,
            AlarmSessionState.SNOOZED.name,
            AlarmSessionState.WAKE_CHECK_WAITING.name,
            AlarmSessionState.WAKE_CHECK_ACTIVE.name
        )
    }
}
