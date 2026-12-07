package com.sysadmindoc.alarmclock.domain.session

import android.content.Context
import androidx.annotation.VisibleForTesting
import com.squareup.moshi.Moshi
import com.sysadmindoc.alarmclock.data.local.AlarmDao
import com.sysadmindoc.alarmclock.data.local.AlarmDatabase
import com.sysadmindoc.alarmclock.data.local.DurableOperationIntentDao
import com.sysadmindoc.alarmclock.data.local.IssuedOccurrenceDao
import com.sysadmindoc.alarmclock.data.local.ReconcileForegroundSegmentResult
import com.sysadmindoc.alarmclock.data.local.ScheduleAuthorityDao
import com.sysadmindoc.alarmclock.data.local.entity.AlarmConfigurationSnapshot
import com.sysadmindoc.alarmclock.data.local.entity.AlarmSessionEntity
import com.sysadmindoc.alarmclock.data.local.entity.DurableOperationIntent
import com.sysadmindoc.alarmclock.data.local.entity.IssuedOccurrence
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.data.model.AlarmOccurrenceId
import com.sysadmindoc.alarmclock.data.preferences.AppSettings
import com.sysadmindoc.alarmclock.data.repository.AlarmSessionRepository
import com.sysadmindoc.alarmclock.di.CanonicalSessionEntryPoint
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.internal.GeneratedComponentManager
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

sealed class CanonicalBridgeResolution {
    data object Inactive : CanonicalBridgeResolution()
    data class Active(val bridge: AlarmSessionRuntimeBridge) : CanonicalBridgeResolution()
    data class DependencyFailure(
        val reason: String,
        val cause: Throwable? = null
    ) : CanonicalBridgeResolution()
}

internal fun resolveCanonicalBridge(
    context: Context?,
    testBridgeProvider: (() -> AlarmSessionRuntimeBridge?)? = null,
    testResolutionOverride: (() -> CanonicalBridgeResolution)? = null
): CanonicalBridgeResolution {
    testResolutionOverride?.let { return it() }
    if (testBridgeProvider != null) {
        return try {
            val bridge = testBridgeProvider()
            if (bridge != null && bridge.isBridgeActive()) {
                CanonicalBridgeResolution.Active(bridge)
            } else {
                CanonicalBridgeResolution.Inactive
            }
        } catch (t: Throwable) {
            CanonicalBridgeResolution.DependencyFailure(
                reason = "TEST_BRIDGE_PROVIDER_FAILED_${t.javaClass.simpleName}",
                cause = t
            )
        }
    }
    val appCtx = context?.applicationContext
        ?: return CanonicalBridgeResolution.DependencyFailure("APPLICATION_CONTEXT_MISSING")
    if (appCtx !is GeneratedComponentManager<*>) {
        return CanonicalBridgeResolution.Inactive
    }
    return try {
        val entryPoint = EntryPointAccessors.fromApplication(
            appCtx,
            CanonicalSessionEntryPoint::class.java
        )
        if (!entryPoint.sessionRuntimeBridgeAuthority().isBridgeActive()) {
            CanonicalBridgeResolution.Inactive
        } else {
            val bridge = entryPoint.alarmSessionRuntimeBridge()
            if (bridge.isBridgeActive()) {
                CanonicalBridgeResolution.Active(bridge)
            } else {
                CanonicalBridgeResolution.DependencyFailure("BRIDGE_ACTIVE_AUTHORITY_MISMATCH")
            }
        }
    } catch (t: Throwable) {
        CanonicalBridgeResolution.DependencyFailure(
            reason = "ENTRY_POINT_RESOLUTION_FAILED_${t.javaClass.simpleName}",
            cause = t
        )
    }
}

/**
 * Pure input proof contract verifying whether OS snooze scheduling succeeded
 * before canonical SNOOZED state commit (KNO-162 R3-P3-A / R3-P5-A).
 */
sealed class OsSnoozeRegistrationProof {
    /** OS snooze registration has not been proven; bridge must fail closed without returning SNOOZED. */
    data object Unproven : OsSnoozeRegistrationProof()

    /**
     * Caller proves OS snooze registration succeeded for [armedTriggerEpochMs].
     * When [snoozeIssueToken] is provided (Canonical Snooze Token Lane), it must be
     * distinct from sessionId/admissionKey and backed by a matching ISSUED occurrence
     * and SNOOZE durable witness.
     */
    data class Proven(
        val armedTriggerEpochMs: Long? = null,
        val snoozeIssueToken: String? = null
    ) : OsSnoozeRegistrationProof()
}

enum class BridgeAction {
    ADMIT,
    SNOOZE_REFIRE,
    SNOOZE,
    STOP,
    SUPERSEDE,
    ACTIVATE_WAKE_CHECK,
    WAKE_CHECK_PASSED,
    WAKE_CHECK_TIMEOUT,
    CHALLENGE_ATTEMPT_PAUSE,
    CHALLENGE_ATTEMPT_RESUME,
    CHALLENGE_UNLOCK,
    AUTO_END_TIMEOUT,
    ABSOLUTE_TIMEOUT
}

data class ForegroundOwnerLease(
    val ownerEpoch: Long,
    val sessionId: String,
    val sessionVersion: Long,
    val creationSequence: Long,
    val admissionKey: String,
    val generation: Int,
    val revision: Int,
    val bridgeInstanceToken: String = "",
    val observedSequenceWatermark: Long = creationSequence
)

sealed class LifoForegroundElectionResult {
    data object InactiveBridge : LifoForegroundElectionResult()
    data object NoForegroundOwner : LifoForegroundElectionResult()
    data class ForegroundOwner(
        val session: AlarmSessionEntity,
        val ownerLease: ForegroundOwnerLease,
        val isRingingEligible: Boolean = (session.sessionState == AlarmSessionState.FIRING.name),
        val backgroundWaitingCount: Int = 0
    ) : LifoForegroundElectionResult()

    data class BlockedByUnknownOrQuarantine(
        val reason: String,
        val blockingSessionId: String? = null
    ) : LifoForegroundElectionResult()
}

sealed class SessionBridgeOutcome {
    /** Authority is immutable OFF (production default); zero reads, zero writes, zero side effects. */
    data object InactiveBridge : SessionBridgeOutcome()

    /** Fail-closed rejection prior to Room mutation due to invalid identity, clock, bootCount, or unproven contract. */
    data class FailClosedRejected(val reason: String) : SessionBridgeOutcome()

    /** Existing non-terminal session for the same occurrenceKey was found before calling admitSession. */
    data class DuplicateOccurrenceExisting(
        val admissionKey: String,
        val existingSession: AlarmSessionEntity
    ) : SessionBridgeOutcome()

    /** Explicit canonical outcome returned directly from [AlarmSessionTransitionEngine] / Room CAS. */
    data class CanonicalResult(
        val action: BridgeAction,
        val outcome: SessionTransitionOutcome
    ) : SessionBridgeOutcome()
}

data class BridgeStartRequest(
    val alarm: Alarm,
    val settings: AppSettings,
    val effectiveNormalAutoSilenceMinutes: Int? = null,
    val fireId: String,
    val canonicalBaseTriggerMs: Long,
    val scheduledTargetEpochMs: Long,
    val nowWallClockMs: Long,
    val elapsedRealtimeMs: Long,
    val bootCount: Long,
    val incomingExpectedGeneration: Int? = null,
    val incomingIssueToken: String? = null
)

data class BridgeSnoozeRefireRequest(
    val alarmId: Long,
    val scheduledAtEpochMs: Long,
    val expectedGeneration: Int,
    val expectedRevision: Int? = null,
    val expectedVersion: Long? = null,
    val expectedSessionId: String? = null,
    val nowWallClockMs: Long,
    val elapsedRealtimeMs: Long,
    val bootCount: Long,
    val incomingIssueToken: String? = null
)

data class BridgeSnoozeRequest(
    val sessionId: String,
    val expectedVersion: Long,
    val expectedState: String,
    val expectedAdmissionKey: String,
    val expectedGeneration: Int,
    val expectedRevision: Int,
    val nowWallClockMs: Long,
    val elapsedRealtimeMs: Long,
    val bootCount: Long,
    val customMinutes: Int? = null,
    val targetRefireEpochMs: Long? = null,
    val osRegistrationProof: OsSnoozeRegistrationProof = OsSnoozeRegistrationProof.Unproven,
    val expectedOwnerLease: ForegroundOwnerLease? = null
)

data class BridgeTerminalRequest(
    val sessionId: String,
    val expectedVersion: Long,
    val expectedState: String,
    val expectedAdmissionKey: String,
    val expectedGeneration: Int,
    val expectedRevision: Int,
    val nowWallClockMs: Long,
    val elapsedRealtimeMs: Long,
    val bootCount: Long,
    val expectedOwnerLease: ForegroundOwnerLease? = null
)

/**
 * Single thin Canonical Session Runtime Bridge Core (KNO-162 R3-P3-A / R3-P5-A).
 *
 * Reuses existing [AlarmSessionInactiveAdapter], [AlarmSessionTransitionEngine],
 * [AlarmSessionRepository], [AlarmOccurrenceId], and Room 6-fence CAS.
 * Not wired to active runtime writers in AlarmService / Receivers / Workers while Production OFF.
 */
@Singleton
class AlarmSessionRuntimeBridge(
    private val authority: SessionRuntimeBridgeAuthority,
    private val repository: AlarmSessionRepository,
    private val transitionEngine: AlarmSessionTransitionEngine,
    private val inactiveAdapter: AlarmSessionInactiveAdapter,
    private val issuedOccurrenceDao: IssuedOccurrenceDao? = null,
    private val durableOperationIntentDao: DurableOperationIntentDao? = null,
    private val alarmDao: AlarmDao? = null,
    private val scheduleAuthorityDao: ScheduleAuthorityDao? = null
) {
    @Inject
    constructor(
        authority: SessionRuntimeBridgeAuthority,
        repository: AlarmSessionRepository,
        transitionEngine: AlarmSessionTransitionEngine,
        inactiveAdapter: AlarmSessionInactiveAdapter,
        database: AlarmDatabase
    ) : this(
        authority = authority,
        repository = repository,
        transitionEngine = transitionEngine,
        inactiveAdapter = inactiveAdapter,
        issuedOccurrenceDao = database.issuedOccurrenceDao(),
        durableOperationIntentDao = database.durableOperationIntentDao(),
        alarmDao = database.alarmDao(),
        scheduleAuthorityDao = database.scheduleAuthorityDao()
    )
    private val bridgeMutex = Mutex()
    private val snapshotAdapter = Moshi.Builder().build().adapter(AlarmConfigurationSnapshot::class.java)
    private val bridgeInstanceToken: String = java.util.UUID.randomUUID().toString()
    private val leasedSessionIds = HashSet<String>()
    private var ownerLeaseCounter: Long = 0L

    @VisibleForTesting
    internal var testBeforeReconcileHook: (suspend () -> Unit)? = null

    @VisibleForTesting
    internal var testAfterReconcileBeforeLeaseHook: (suspend () -> Unit)? = null

    @Volatile
    private var currentOwnerLease: ForegroundOwnerLease? = null

    fun isBridgeActive(): Boolean = authority.isBridgeActive()

    internal fun activeAuthorityIfEnabled(): SessionRuntimeBridgeAuthority? =
        authority.takeIf { it.isBridgeActive() }

    internal fun parseConfigurationSnapshot(json: String): AlarmConfigurationSnapshot? =
        runCatching { snapshotAdapter.fromJson(json)?.takeIf { it.alarmId > 0L } }.getOrNull()

    fun currentOwnerLeaseOrNull(): ForegroundOwnerLease? {
        if (!authority.isBridgeActive()) return null
        return currentOwnerLease
    }

    internal fun releaseOwnerLeaseOnServiceDestroy(expectedLease: ForegroundOwnerLease?) {
        if (expectedLease == null) return
        if (currentOwnerLease == expectedLease &&
            expectedLease.bridgeInstanceToken == bridgeInstanceToken
        ) {
            currentOwnerLease = null
        }
    }

    fun isOwnerLeaseCurrent(lease: ForegroundOwnerLease?): Boolean {
        if (!authority.isBridgeActive() || lease == null) return false
        return lease.bridgeInstanceToken == bridgeInstanceToken && currentOwnerLease == lease
    }

    suspend fun observedSequenceWatermark(): Long = repository.getObservedSequenceWatermark()

    suspend fun verifyCanonicalForegroundOwnerStillCurrent(
        expectedSessionId: String,
        expectedLease: ForegroundOwnerLease,
        allowSnoozedForeground: Boolean = false,
        allowWakeCheckActiveForeground: Boolean = false
    ): Boolean {
        if (!authority.isBridgeActive()) return false
        return bridgeMutex.withLock {
            if (expectedLease.bridgeInstanceToken != bridgeInstanceToken ||
                currentOwnerLease != expectedLease ||
                expectedLease.sessionId != expectedSessionId
            ) {
                return@withLock false
            }
            val observedWatermark = repository.getObservedSequenceWatermark()
            if (observedWatermark != expectedLease.observedSequenceWatermark) {
                currentOwnerLease = null
                return@withLock false
            }
            val nonCompleted = repository.getNonCompletedSessionsDesc()
            if (nonCompleted.isEmpty()) {
                currentOwnerLease = null
                return@withLock false
            }
            val seenSequences = HashSet<Long>(nonCompleted.size)
            for (session in nonCompleted) {
                if (validateNonCompletedSessionIntegrity(session, seenSequences) != null) {
                    currentOwnerLease = null
                    return@withLock false
                }
            }
            val foreground = nonCompleted.firstOrNull()
            val validState = foreground != null && (
                foreground.sessionState == AlarmSessionState.FIRING.name ||
                    (allowSnoozedForeground && foreground.sessionState == AlarmSessionState.SNOOZED.name) ||
                    (allowWakeCheckActiveForeground && foreground.sessionState == AlarmSessionState.WAKE_CHECK_ACTIVE.name)
                )
            val matches = validState &&
                foreground.sessionId == expectedSessionId &&
                foreground.sessionVersion == expectedLease.sessionVersion &&
                foreground.creationSequence == expectedLease.creationSequence &&
                foreground.admissionKey == expectedLease.admissionKey &&
                foreground.generation == expectedLease.generation &&
                foreground.revision == expectedLease.revision
            if (!matches) {
                currentOwnerLease = null
            }
            matches
        }
    }

    suspend fun electForegroundOwner(
        nowWallClockMs: Long,
        elapsedRealtimeMs: Long,
        bootCount: Long,
        externalOutputUnknownReason: String? = null,
        resumePausedChallenge: Boolean = false
    ): LifoForegroundElectionResult {
        if (!authority.isBridgeActive()) {
            return LifoForegroundElectionResult.InactiveBridge
        }
        return bridgeMutex.withLock {
            electForegroundOwnerLocked(
                nowWallClockMs = nowWallClockMs,
                elapsedRealtimeMs = elapsedRealtimeMs,
                bootCount = bootCount,
                externalOutputUnknownReason = externalOutputUnknownReason,
                resumePausedChallenge = resumePausedChallenge
            )
        }
    }

    suspend fun projectForegroundOwnerReadOnly(
        nowWallClockMs: Long,
        elapsedRealtimeMs: Long,
        bootCount: Long,
        externalOutputUnknownReason: String? = null
    ): LifoForegroundElectionResult {
        if (!authority.isBridgeActive()) {
            return LifoForegroundElectionResult.InactiveBridge
        }
        return bridgeMutex.withLock {
            projectForegroundOwnerReadOnlyLocked(
                nowWallClockMs = nowWallClockMs,
                elapsedRealtimeMs = elapsedRealtimeMs,
                bootCount = bootCount,
                externalOutputUnknownReason = externalOutputUnknownReason
            )
        }
    }

    suspend fun getActiveSessions(): List<AlarmSessionEntity> {
        if (!authority.isBridgeActive()) return emptyList()
        return bridgeMutex.withLock {
            repository.getActiveSessions()
        }
    }

    suspend fun getActiveSessionsForAlarm(alarmId: Long): List<AlarmSessionEntity> {
        if (!authority.isBridgeActive()) return emptyList()
        return bridgeMutex.withLock {
            if (alarmId <= 0L) emptyList() else repository.getActiveSessionsForAlarm(alarmId)
        }
    }

    suspend fun getSessionById(sessionId: String): AlarmSessionEntity? {
        if (!authority.isBridgeActive()) return null
        return bridgeMutex.withLock {
            if (sessionId.isBlank()) null else repository.getSessionById(sessionId)
        }
    }

    internal suspend fun findActiveSnoozeTokenForSession(session: AlarmSessionEntity): String? {
        if (!authority.isBridgeActive()) return null
        return bridgeMutex.withLock {
            findActiveSnoozeTokenLocked(
                session = session,
                allowedStatuses = setOf(
                    IssuedOccurrence.STATUS_ISSUED,
                    IssuedOccurrence.STATUS_ADMITTED,
                    IssuedOccurrence.STATUS_PREPARED
                )
            )
        }
    }

    suspend fun onStart(request: BridgeStartRequest): SessionBridgeOutcome {
        if (!authority.isBridgeActive()) {
            return SessionBridgeOutcome.InactiveBridge
        }

        return bridgeMutex.withLock {
            if (request.alarm.id <= 0L) {
                return@withLock SessionBridgeOutcome.FailClosedRejected("INVALID_ALARM_ID")
            }
            if (request.fireId.isBlank()) {
                return@withLock SessionBridgeOutcome.FailClosedRejected("BLANK_FIRE_ID")
            }
            if (request.canonicalBaseTriggerMs <= 0L || request.scheduledTargetEpochMs <= 0L) {
                return@withLock SessionBridgeOutcome.FailClosedRejected("INVALID_TRIGGER_TIMESTAMP")
            }
            validateClockAndBoot(
                nowWallClockMs = request.nowWallClockMs,
                elapsedRealtimeMs = request.elapsedRealtimeMs,
                bootCount = request.bootCount
            )?.let { return@withLock it }

            if (request.incomingExpectedGeneration != null && request.incomingExpectedGeneration < 0) {
                return@withLock SessionBridgeOutcome.FailClosedRejected("INVALID_GENERATION")
            }
            if (request.incomingIssueToken != null && request.incomingIssueToken.isBlank()) {
                return@withLock SessionBridgeOutcome.FailClosedRejected("BLANK_INCOMING_ISSUE_TOKEN")
            }

            val activeSessions = repository.getActiveSessionsForAlarm(request.alarm.id)

            // 1. Strict SnoozeRefire check: alarmId + state == SNOOZED + refireEpochMs == scheduledTargetEpochMs
            val snoozedMatches = activeSessions.filter {
                it.alarmId == request.alarm.id &&
                    it.sessionState == AlarmSessionState.SNOOZED.name &&
                    it.refireEpochMs == request.scheduledTargetEpochMs
            }
            if (snoozedMatches.size > 1) {
                return@withLock SessionBridgeOutcome.FailClosedRejected("AMBIGUOUS_SNOOZED_SESSION")
            }
            if (snoozedMatches.size == 1) {
                val matched = snoozedMatches.single()
                val callerGeneration = request.incomingExpectedGeneration ?: request.alarm.generation
                validateIncomingSnoozeTokenLocked(
                    issueToken = request.incomingIssueToken,
                    alarmId = request.alarm.id,
                    scheduledAtEpochMs = request.scheduledTargetEpochMs,
                    expectedGeneration = callerGeneration,
                    targetSession = matched
                )?.let { return@withLock it }
                return@withLock executeSnoozeRefireLocked(
                    targetSession = matched,
                    expectedGeneration = callerGeneration,
                    expectedRevision = matched.revision,
                    expectedVersion = matched.sessionVersion,
                    nowWallClockMs = request.nowWallClockMs,
                    elapsedRealtimeMs = request.elapsedRealtimeMs,
                    bootCount = request.bootCount,
                    incomingIssueToken = request.incomingIssueToken
                )
            }

            // If an explicit snooze issueToken arrived with no active SNOOZED match, fail closed;
            // NEVER fall through into admitting a brand-new Normal FIRING session from a stale snooze PI.
            if (request.incomingIssueToken != null) {
                val callerGeneration = request.incomingExpectedGeneration ?: request.alarm.generation
                validateIncomingSnoozeTokenLocked(
                    issueToken = request.incomingIssueToken,
                    alarmId = request.alarm.id,
                    scheduledAtEpochMs = request.scheduledTargetEpochMs,
                    expectedGeneration = callerGeneration,
                    targetSession = null
                )?.let { return@withLock it }
                return@withLock SessionBridgeOutcome.FailClosedRejected("NO_MATCHING_SNOOZED_SESSION")
            }

            // 2. Same-occurrence active duplicate prevention using AlarmOccurrenceId
            val occurrenceKey = AlarmOccurrenceId.fromAlarm(request.alarm, request.canonicalBaseTriggerMs).key
            val existingSameOccurrence = activeSessions.firstOrNull { it.occurrenceKey == occurrenceKey }
            if (existingSameOccurrence != null) {
                return@withLock SessionBridgeOutcome.DuplicateOccurrenceExisting(
                    admissionKey = existingSameOccurrence.admissionKey,
                    existingSession = existingSameOccurrence
                )
            }

            // 3. Admit new canonical session via existing Adapter + Factory + Engine
            val admitEvent = try {
                inactiveAdapter.createAdmitEvent(
                    alarm = request.alarm,
                    settings = request.settings,
                    effectiveNormalAutoSilenceMinutes = request.effectiveNormalAutoSilenceMinutes,
                    fireId = request.fireId,
                    occurrenceKey = occurrenceKey,
                    canonicalBaseTriggerMs = request.canonicalBaseTriggerMs,
                    scheduledTargetEpochMs = request.scheduledTargetEpochMs,
                    nowEpochMs = request.nowWallClockMs,
                    elapsedRealtimeMs = request.elapsedRealtimeMs,
                    bootCount = request.bootCount
                )
            } catch (e: IllegalArgumentException) {
                return@withLock SessionBridgeOutcome.FailClosedRejected(
                    e.message ?: "INVALID_ADMISSION_EVENT"
                )
            }

            val outcome = try {
                transitionEngine.admitSession(admitEvent.copy(deferFgTimerStartUntilElection = true))
            } catch (e: IllegalArgumentException) {
                return@withLock SessionBridgeOutcome.FailClosedRejected(
                    e.message ?: "INVALID_ADMISSION_CONFIGURATION"
                )
            }

            if (outcome is SessionTransitionOutcome.Success) {
                // F29: Immediately invalidate any prior cached owner lease on admission
                // BEFORE electForegroundOwner runs so old owner operations fail closed.
                currentOwnerLease = null
            }

            SessionBridgeOutcome.CanonicalResult(BridgeAction.ADMIT, outcome)
        }
    }

    suspend fun onSnoozeRefire(request: BridgeSnoozeRefireRequest): SessionBridgeOutcome {
        if (!authority.isBridgeActive()) {
            return SessionBridgeOutcome.InactiveBridge
        }

        return bridgeMutex.withLock {
            if (request.alarmId <= 0L) {
                return@withLock SessionBridgeOutcome.FailClosedRejected("INVALID_ALARM_ID")
            }
            if (request.scheduledAtEpochMs <= 0L) {
                return@withLock SessionBridgeOutcome.FailClosedRejected("INVALID_TRIGGER_TIMESTAMP")
            }
            if (request.expectedGeneration < 0) {
                return@withLock SessionBridgeOutcome.FailClosedRejected("INVALID_GENERATION")
            }
            if (request.expectedRevision != null && request.expectedRevision < 0) {
                return@withLock SessionBridgeOutcome.FailClosedRejected("INVALID_REVISION")
            }
            if (request.expectedVersion != null && request.expectedVersion <= 0L) {
                return@withLock SessionBridgeOutcome.FailClosedRejected("INVALID_VERSION")
            }
            if (request.incomingIssueToken != null && request.incomingIssueToken.isBlank()) {
                return@withLock SessionBridgeOutcome.FailClosedRejected("BLANK_INCOMING_ISSUE_TOKEN")
            }
            validateClockAndBoot(
                nowWallClockMs = request.nowWallClockMs,
                elapsedRealtimeMs = request.elapsedRealtimeMs,
                bootCount = request.bootCount
            )?.let { return@withLock it }

            val activeSessions = repository.getActiveSessionsForAlarm(request.alarmId)
            val snoozedMatches = activeSessions.filter {
                it.alarmId == request.alarmId &&
                    it.sessionState == AlarmSessionState.SNOOZED.name &&
                    it.refireEpochMs == request.scheduledAtEpochMs &&
                    (request.expectedSessionId == null || it.sessionId == request.expectedSessionId)
            }

            if (snoozedMatches.isEmpty()) {
                val targetId = request.expectedSessionId
                if (!targetId.isNullOrBlank()) {
                    val existing = repository.getSessionById(targetId)
                    if (existing != null && existing.alarmId == request.alarmId) {
                        if (existing.sessionState == AlarmSessionState.COMPLETED.name) {
                            return@withLock SessionBridgeOutcome.CanonicalResult(
                                BridgeAction.SNOOZE_REFIRE,
                                SessionTransitionOutcome.TerminalImmutable(existing.sessionId, existing.terminalReason)
                            )
                        }
                        validateIncomingSnoozeTokenLocked(
                            issueToken = request.incomingIssueToken,
                            alarmId = request.alarmId,
                            scheduledAtEpochMs = request.scheduledAtEpochMs,
                            expectedGeneration = request.expectedGeneration,
                            targetSession = existing
                        )?.let { return@withLock it }
                        return@withLock executeSnoozeRefireLocked(
                            targetSession = existing,
                            expectedGeneration = request.expectedGeneration,
                            expectedRevision = request.expectedRevision ?: existing.revision,
                            expectedVersion = request.expectedVersion ?: existing.sessionVersion,
                            nowWallClockMs = request.nowWallClockMs,
                            elapsedRealtimeMs = request.elapsedRealtimeMs,
                            bootCount = request.bootCount,
                            incomingIssueToken = request.incomingIssueToken
                        )
                    }
                }
                validateIncomingSnoozeTokenLocked(
                    issueToken = request.incomingIssueToken,
                    alarmId = request.alarmId,
                    scheduledAtEpochMs = request.scheduledAtEpochMs,
                    expectedGeneration = request.expectedGeneration,
                    targetSession = null
                )?.let { return@withLock it }
                return@withLock SessionBridgeOutcome.FailClosedRejected("NO_MATCHING_SNOOZED_SESSION")
            }

            if (snoozedMatches.size > 1) {
                return@withLock SessionBridgeOutcome.FailClosedRejected("AMBIGUOUS_SNOOZED_SESSION")
            }

            val matched = snoozedMatches.single()
            validateIncomingSnoozeTokenLocked(
                issueToken = request.incomingIssueToken,
                alarmId = request.alarmId,
                scheduledAtEpochMs = request.scheduledAtEpochMs,
                expectedGeneration = request.expectedGeneration,
                targetSession = matched
            )?.let { return@withLock it }
            executeSnoozeRefireLocked(
                targetSession = matched,
                expectedGeneration = request.expectedGeneration,
                expectedRevision = request.expectedRevision ?: matched.revision,
                expectedVersion = request.expectedVersion ?: matched.sessionVersion,
                nowWallClockMs = request.nowWallClockMs,
                elapsedRealtimeMs = request.elapsedRealtimeMs,
                bootCount = request.bootCount,
                incomingIssueToken = request.incomingIssueToken
            )
        }
    }

    suspend fun onSnooze(request: BridgeSnoozeRequest): SessionBridgeOutcome {
        if (!authority.isBridgeActive()) {
            return SessionBridgeOutcome.InactiveBridge
        }

        return bridgeMutex.withLock {
            validateEnvelopeAndClock(
                sessionId = request.sessionId,
                expectedVersion = request.expectedVersion,
                expectedState = request.expectedState,
                expectedAdmissionKey = request.expectedAdmissionKey,
                expectedGeneration = request.expectedGeneration,
                expectedRevision = request.expectedRevision,
                nowWallClockMs = request.nowWallClockMs,
                elapsedRealtimeMs = request.elapsedRealtimeMs,
                bootCount = request.bootCount
            )?.let { return@withLock it }

            validateExpectedOwnerLeaseLocked(
                expectedLease = request.expectedOwnerLease,
                sessionId = request.sessionId,
                expectedVersion = request.expectedVersion,
                expectedAdmissionKey = request.expectedAdmissionKey,
                expectedGeneration = request.expectedGeneration,
                expectedRevision = request.expectedRevision
            )?.let { return@withLock it }

            val proofSnoozeToken: String? = when (val proof = request.osRegistrationProof) {
                is OsSnoozeRegistrationProof.Unproven -> {
                    return@withLock SessionBridgeOutcome.FailClosedRejected("OS_SNOOZE_REGISTRATION_UNPROVEN")
                }

                is OsSnoozeRegistrationProof.Proven -> {
                    val armedTrigger = proof.armedTriggerEpochMs
                    if (armedTrigger != null && armedTrigger <= request.nowWallClockMs) {
                        return@withLock SessionBridgeOutcome.FailClosedRejected("INVALID_OS_SNOOZE_TRIGGER")
                    }
                    if (request.targetRefireEpochMs != null &&
                        armedTrigger != null &&
                        request.targetRefireEpochMs != armedTrigger
                    ) {
                        return@withLock SessionBridgeOutcome.FailClosedRejected("OS_SNOOZE_TARGET_MISMATCH")
                    }
                    val token = proof.snoozeIssueToken
                    if (token != null) {
                        validateSnoozeProofWitnessLocked(
                            snoozeIssueToken = token,
                            request = request,
                            expectedTargetEpochMs = request.targetRefireEpochMs ?: armedTrigger
                        )?.let { return@withLock it }
                    }
                    token
                }
            }

            val transitionRequest = inactiveAdapter.createTransitionRequest(
                sessionId = request.sessionId,
                expectedVersion = request.expectedVersion,
                expectedState = request.expectedState,
                expectedAdmissionKey = request.expectedAdmissionKey,
                expectedGeneration = request.expectedGeneration,
                expectedRevision = request.expectedRevision,
                currentWallClockMs = request.nowWallClockMs,
                currentElapsedRealtimeMs = request.elapsedRealtimeMs,
                currentBootCount = request.bootCount,
                event = AlarmSessionEvent.Snooze(
                    timestampEpochMs = request.nowWallClockMs,
                    customMinutes = request.customMinutes,
                    targetRefireEpochMs = request.targetRefireEpochMs
                )
            )
            val outcome = delegateTransition(
                request = transitionRequest,
                requireForegroundOwner = true,
                expectedWatermark = request.expectedOwnerLease?.observedSequenceWatermark
            )
            if (outcome is SessionTransitionOutcome.Success &&
                outcome.session.sessionState == AlarmSessionState.SNOOZED.name &&
                proofSnoozeToken != null &&
                durableOperationIntentDao != null
            ) {
                val intent = durableOperationIntentDao.getIntentByToken(proofSnoozeToken)
                if (intent != null && DurableOperationIntent.isUnresolvedPhase(intent.phase)) {
                    durableOperationIntentDao.updateIntentPhase(
                        proofSnoozeToken,
                        DurableOperationIntent.PHASE_COMPLETED
                    )
                }
            }
            if (outcome is SessionTransitionOutcome.Success &&
                currentOwnerLease?.sessionId == request.sessionId &&
                outcome.session.sessionState != AlarmSessionState.FIRING.name
            ) {
                currentOwnerLease = null
            } else if (outcome is SessionTransitionOutcome.StaleEventRejected &&
                outcome.reason in FOREGROUND_REJECTION_REASONS &&
                currentOwnerLease?.sessionId == request.sessionId
            ) {
                currentOwnerLease = null
            }
            SessionBridgeOutcome.CanonicalResult(BridgeAction.SNOOZE, outcome)
        }
    }

    suspend fun onStop(request: BridgeTerminalRequest): SessionBridgeOutcome {
        return executeTerminalTransition(
            action = BridgeAction.STOP,
            request = request,
            event = AlarmSessionEvent.Stop(request.nowWallClockMs),
            requireForegroundOwner = true
        )
    }

    suspend fun onSupersede(request: BridgeTerminalRequest): SessionBridgeOutcome {
        return executeTerminalTransition(
            action = BridgeAction.SUPERSEDE,
            request = request,
            event = AlarmSessionEvent.Supersede(request.nowWallClockMs),
            requireForegroundOwner = false
        )
    }

    suspend fun onActivateWakeCheck(request: BridgeTerminalRequest): SessionBridgeOutcome {
        return executeTerminalTransition(
            action = BridgeAction.ACTIVATE_WAKE_CHECK,
            request = request,
            event = AlarmSessionEvent.ActivateWakeCheck(request.nowWallClockMs),
            requireForegroundOwner = false
        )
    }

    suspend fun onWakeCheckPassed(request: BridgeTerminalRequest): SessionBridgeOutcome {
        return executeTerminalTransition(
            action = BridgeAction.WAKE_CHECK_PASSED,
            request = request,
            event = AlarmSessionEvent.WakeCheckPassed(request.nowWallClockMs),
            requireForegroundOwner = true
        )
    }

    suspend fun onWakeCheckTimeout(request: BridgeTerminalRequest): SessionBridgeOutcome {
        return executeTerminalTransition(
            action = BridgeAction.WAKE_CHECK_TIMEOUT,
            request = request,
            event = AlarmSessionEvent.WakeCheckTimeout(
                timestampEpochMs = request.nowWallClockMs,
                deferFgTimerStartUntilElection = true
            ),
            requireForegroundOwner = false
        )
    }

    suspend fun onChallengeAttemptPause(request: BridgeTerminalRequest): SessionBridgeOutcome {
        return executeTerminalTransition(
            action = BridgeAction.CHALLENGE_ATTEMPT_PAUSE,
            request = request,
            event = AlarmSessionEvent.ChallengeAttemptPause(request.nowWallClockMs),
            requireForegroundOwner = true
        )
    }

    suspend fun onChallengeAttemptResume(request: BridgeTerminalRequest): SessionBridgeOutcome {
        return executeTerminalTransition(
            action = BridgeAction.CHALLENGE_ATTEMPT_RESUME,
            request = request,
            event = AlarmSessionEvent.ChallengeAttemptResume(request.nowWallClockMs),
            requireForegroundOwner = true
        )
    }

    suspend fun onChallengeUnlock(request: BridgeTerminalRequest): SessionBridgeOutcome {
        return executeTerminalTransition(
            action = BridgeAction.CHALLENGE_UNLOCK,
            request = request,
            event = AlarmSessionEvent.ChallengeUnlock(request.nowWallClockMs),
            requireForegroundOwner = true
        )
    }

    suspend fun onAutoEndTimeout(request: BridgeTerminalRequest): SessionBridgeOutcome {
        return executeTerminalTransition(
            action = BridgeAction.AUTO_END_TIMEOUT,
            request = request,
            event = AlarmSessionEvent.AutoEndTimeout(request.nowWallClockMs),
            requireForegroundOwner = true
        )
    }

    suspend fun onAbsoluteTimeout(
        request: BridgeTerminalRequest,
        reason: String = "ABSOLUTE_TIMEOUT"
    ): SessionBridgeOutcome {
        return executeTerminalTransition(
            action = BridgeAction.ABSOLUTE_TIMEOUT,
            request = request,
            event = AlarmSessionEvent.AbsoluteTimeout(request.nowWallClockMs, reason),
            requireForegroundOwner = false
        )
    }

    private suspend fun executeTerminalTransition(
        action: BridgeAction,
        request: BridgeTerminalRequest,
        event: AlarmSessionEvent,
        requireForegroundOwner: Boolean
    ): SessionBridgeOutcome {
        if (!authority.isBridgeActive()) {
            return SessionBridgeOutcome.InactiveBridge
        }

        return bridgeMutex.withLock {
            validateEnvelopeAndClock(
                sessionId = request.sessionId,
                expectedVersion = request.expectedVersion,
                expectedState = request.expectedState,
                expectedAdmissionKey = request.expectedAdmissionKey,
                expectedGeneration = request.expectedGeneration,
                expectedRevision = request.expectedRevision,
                nowWallClockMs = request.nowWallClockMs,
                elapsedRealtimeMs = request.elapsedRealtimeMs,
                bootCount = request.bootCount
            )?.let { return@withLock it }

            if (requireForegroundOwner) {
                validateExpectedOwnerLeaseLocked(
                    expectedLease = request.expectedOwnerLease,
                    sessionId = request.sessionId,
                    expectedVersion = request.expectedVersion,
                    expectedAdmissionKey = request.expectedAdmissionKey,
                    expectedGeneration = request.expectedGeneration,
                    expectedRevision = request.expectedRevision
                )?.let { return@withLock it }
            }

            val transitionRequest = inactiveAdapter.createTransitionRequest(
                sessionId = request.sessionId,
                expectedVersion = request.expectedVersion,
                expectedState = request.expectedState,
                expectedAdmissionKey = request.expectedAdmissionKey,
                expectedGeneration = request.expectedGeneration,
                expectedRevision = request.expectedRevision,
                currentWallClockMs = request.nowWallClockMs,
                currentElapsedRealtimeMs = request.elapsedRealtimeMs,
                currentBootCount = request.bootCount,
                event = event
            )
            val outcome = delegateTransition(
                request = transitionRequest,
                requireForegroundOwner = requireForegroundOwner,
                expectedWatermark = if (requireForegroundOwner) {
                    request.expectedOwnerLease?.observedSequenceWatermark
                } else {
                    null
                }
            )
            if (outcome is SessionTransitionOutcome.Success &&
                currentOwnerLease?.sessionId == request.sessionId &&
                currentOwnerLease?.bridgeInstanceToken == bridgeInstanceToken
            ) {
                if (outcome.session.sessionState == AlarmSessionState.FIRING.name) {
                    val refreshedWatermark = repository.getObservedSequenceWatermark()
                    currentOwnerLease = currentOwnerLease?.copy(
                        sessionVersion = outcome.session.sessionVersion,
                        observedSequenceWatermark = refreshedWatermark
                    )
                } else {
                    currentOwnerLease = null
                }
            } else if (outcome is SessionTransitionOutcome.StaleEventRejected &&
                outcome.reason in FOREGROUND_REJECTION_REASONS &&
                currentOwnerLease?.sessionId == request.sessionId
            ) {
                currentOwnerLease = null
            }
            SessionBridgeOutcome.CanonicalResult(action, outcome)
        }
    }

    private suspend fun executeSnoozeRefireLocked(
        targetSession: AlarmSessionEntity,
        expectedGeneration: Int,
        expectedRevision: Int,
        expectedVersion: Long,
        nowWallClockMs: Long,
        elapsedRealtimeMs: Long,
        bootCount: Long,
        incomingIssueToken: String? = null
    ): SessionBridgeOutcome {
        val transitionRequest = inactiveAdapter.createTransitionRequest(
            sessionId = targetSession.sessionId,
            expectedVersion = expectedVersion,
            expectedState = targetSession.sessionState,
            expectedAdmissionKey = targetSession.admissionKey,
            expectedGeneration = expectedGeneration,
            expectedRevision = expectedRevision,
            currentWallClockMs = nowWallClockMs,
            currentElapsedRealtimeMs = elapsedRealtimeMs,
            currentBootCount = bootCount,
            event = AlarmSessionEvent.SnoozeRefire(
                timestampEpochMs = nowWallClockMs,
                deferFgTimerStartUntilElection = true
            )
        )
        val outcome = delegateTransition(transitionRequest, requireForegroundOwner = false)
        if (outcome is SessionTransitionOutcome.Success &&
            outcome.session.sessionState == AlarmSessionState.FIRING.name
        ) {
            if (currentOwnerLease?.sessionId == targetSession.sessionId) {
                currentOwnerLease = null
            }
            if (incomingIssueToken != null && issuedOccurrenceDao != null) {
                issuedOccurrenceDao.casUpdateOccurrenceStatus(
                    issueToken = incomingIssueToken,
                    expectedStatus = IssuedOccurrence.STATUS_ISSUED,
                    newStatus = IssuedOccurrence.STATUS_ADMITTED,
                    updatedAt = nowWallClockMs
                )
            }
        }
        return SessionBridgeOutcome.CanonicalResult(BridgeAction.SNOOZE_REFIRE, outcome)
    }

    private suspend fun validateSnoozeProofWitnessLocked(
        snoozeIssueToken: String,
        request: BridgeSnoozeRequest,
        expectedTargetEpochMs: Long?
    ): SessionBridgeOutcome.FailClosedRejected? {
        if (snoozeIssueToken.isBlank()) {
            return SessionBridgeOutcome.FailClosedRejected("BLANK_SNOOZE_ISSUE_TOKEN")
        }
        if (snoozeIssueToken == request.sessionId) {
            return SessionBridgeOutcome.FailClosedRejected("SNOOZE_TOKEN_CONFLATED_WITH_SESSION_ID")
        }
        if (snoozeIssueToken == request.expectedAdmissionKey) {
            return SessionBridgeOutcome.FailClosedRejected("SNOOZE_TOKEN_CONFLATED_WITH_ADMISSION_KEY")
        }
        val occDao = issuedOccurrenceDao ?: return null
        val intentDao = durableOperationIntentDao ?: return null

        val occ = occDao.getOccurrence(snoozeIssueToken)
            ?: return SessionBridgeOutcome.FailClosedRejected("MISSING_SNOOZE_OCCURRENCE_WITNESS")
        val intent = intentDao.getIntentByToken(snoozeIssueToken)
            ?: return SessionBridgeOutcome.FailClosedRejected("MISSING_SNOOZE_DURABLE_INTENT")

        if (occ.status != IssuedOccurrence.STATUS_ISSUED || occ.activatedAt != null) {
            return SessionBridgeOutcome.FailClosedRejected("INVALID_SNOOZE_OCCURRENCE_STATUS")
        }
        if (intent.operationKind != "SNOOZE" || !DurableOperationIntent.isUnresolvedPhase(intent.phase)) {
            return SessionBridgeOutcome.FailClosedRejected("INVALID_SNOOZE_DURABLE_INTENT_STATE")
        }
        if (intent.incarnationId != request.sessionId) {
            return SessionBridgeOutcome.FailClosedRejected("SNOOZE_WITNESS_SESSION_MISMATCH")
        }
        if (intent.expectedOwnerToken != null && intent.expectedOwnerToken != request.expectedAdmissionKey) {
            return SessionBridgeOutcome.FailClosedRejected("SNOOZE_WITNESS_ADMISSION_KEY_MISMATCH")
        }
        if (occ.alarmId != intent.alarmId) {
            return SessionBridgeOutcome.FailClosedRejected("SNOOZE_WITNESS_ALARM_ID_MISMATCH")
        }
        if (occ.alarmGeneration > 0 && occ.alarmGeneration != request.expectedGeneration) {
            return SessionBridgeOutcome.FailClosedRejected("SNOOZE_WITNESS_GENERATION_MISMATCH")
        }
        if (expectedTargetEpochMs != null &&
            (occ.scheduledAt != expectedTargetEpochMs || intent.candidateSnoozeAt != expectedTargetEpochMs)
        ) {
            return SessionBridgeOutcome.FailClosedRejected("SNOOZE_WITNESS_TARGET_MISMATCH")
        }
        val session = repository.getSessionById(request.sessionId)
        if (session != null) {
            if (occ.alarmId != session.alarmId ||
                intent.originalFireId != session.fireId ||
                intent.originalScheduledAt != session.canonicalBaseTriggerMs
            ) {
                return SessionBridgeOutcome.FailClosedRejected("SNOOZE_WITNESS_LINEAGE_MISMATCH")
            }
        }
        return null
    }

    private suspend fun findActiveSnoozeTokenLocked(
        session: AlarmSessionEntity,
        allowedStatuses: Set<String>
    ): String? {
        if (session.refireEpochMs <= 0L) return null
        val occDao = issuedOccurrenceDao ?: return null
        val intentDao = durableOperationIntentDao ?: return null
        val matching = occDao.getOccurrencesByAlarmAndScheduledAt(session.alarmId, session.refireEpochMs)
            .filter { occ ->
                occ.status in allowedStatuses &&
                    intentDao.getIntentByToken(occ.issueToken)?.let { intent ->
                        intent.operationKind == "SNOOZE" &&
                            intent.incarnationId == session.sessionId &&
                            intent.phase !in setOf(
                                DurableOperationIntent.PHASE_ABORTED,
                                DurableOperationIntent.PHASE_EXPIRED
                            )
                    } == true
            }
        return matching.firstOrNull { it.status == IssuedOccurrence.STATUS_ISSUED }?.issueToken
            ?: matching.firstOrNull { it.status == IssuedOccurrence.STATUS_ADMITTED }?.issueToken
            ?: matching.firstOrNull()?.issueToken
    }

    private suspend fun validateIncomingSnoozeTokenLocked(
        issueToken: String?,
        alarmId: Long,
        scheduledAtEpochMs: Long,
        expectedGeneration: Int,
        targetSession: AlarmSessionEntity?
    ): SessionBridgeOutcome.FailClosedRejected? {
        if (issueToken == null) {
            if (targetSession != null && targetSession.sessionState == AlarmSessionState.SNOOZED.name) {
                val activeToken = findActiveSnoozeTokenLocked(
                    session = targetSession,
                    allowedStatuses = setOf(IssuedOccurrence.STATUS_ISSUED)
                )
                if (activeToken != null) {
                    return SessionBridgeOutcome.FailClosedRejected("MISSING_SNOOZE_ISSUE_TOKEN")
                }
            }
            return null
        }
        if (issueToken.isBlank()) {
            return SessionBridgeOutcome.FailClosedRejected("BLANK_INCOMING_ISSUE_TOKEN")
        }
        if (targetSession != null && (issueToken == targetSession.sessionId || issueToken == targetSession.admissionKey)) {
            return SessionBridgeOutcome.FailClosedRejected("SNOOZE_TOKEN_CONFLATED_WITH_SESSION_IDENTITY")
        }
        val occDao = issuedOccurrenceDao ?: return null
        val occ = occDao.getOccurrence(issueToken)
            ?: return SessionBridgeOutcome.FailClosedRejected("UNKNOWN_SNOOZE_ISSUE_TOKEN")
        if (occ.alarmId != alarmId || occ.scheduledAt != scheduledAtEpochMs) {
            return SessionBridgeOutcome.FailClosedRejected("SNOOZE_TOKEN_TARGET_MISMATCH")
        }
        if (occ.alarmGeneration > 0 && occ.alarmGeneration != expectedGeneration) {
            return SessionBridgeOutcome.FailClosedRejected("SNOOZE_TOKEN_GENERATION_MISMATCH")
        }
        if (occ.status != IssuedOccurrence.STATUS_ISSUED && occ.status != IssuedOccurrence.STATUS_ADMITTED) {
            return SessionBridgeOutcome.FailClosedRejected("INACTIVE_OR_REVOKED_SNOOZE_TOKEN")
        }
        val intent = durableOperationIntentDao?.getIntentByToken(issueToken)
        if (intent != null && intent.operationKind == "SNOOZE") {
            if (intent.phase == DurableOperationIntent.PHASE_ABORTED ||
                intent.phase == DurableOperationIntent.PHASE_EXPIRED
            ) {
                return SessionBridgeOutcome.FailClosedRejected("ABORTED_SNOOZE_ISSUE_TOKEN")
            }
            if (targetSession != null && intent.incarnationId != targetSession.sessionId) {
                return SessionBridgeOutcome.FailClosedRejected("SNOOZE_TOKEN_SESSION_MISMATCH")
            }
        }
        return null
    }

    private suspend fun electForegroundOwnerLocked(
        nowWallClockMs: Long,
        elapsedRealtimeMs: Long,
        bootCount: Long,
        externalOutputUnknownReason: String?,
        resumePausedChallenge: Boolean = false
    ): LifoForegroundElectionResult {
        if (nowWallClockMs <= 0L || elapsedRealtimeMs < 0L || bootCount <= 0L) {
            currentOwnerLease = null
            return LifoForegroundElectionResult.BlockedByUnknownOrQuarantine(
                reason = "UNKNOWN_CLOCK_OR_BOOT"
            )
        }
        if (!externalOutputUnknownReason.isNullOrBlank()) {
            currentOwnerLease = null
            return LifoForegroundElectionResult.BlockedByUnknownOrQuarantine(
                reason = externalOutputUnknownReason
            )
        }

        val preElectionWatermark = repository.getObservedSequenceWatermark()
        val nonCompleted = repository.getNonCompletedSessionsDesc()
        if (nonCompleted.isEmpty()) {
            currentOwnerLease = null
            return LifoForegroundElectionResult.NoForegroundOwner
        }

        val seenSequences = HashSet<Long>(nonCompleted.size)
        for (session in nonCompleted) {
            val integrityFailure = validateNonCompletedSessionIntegrity(session, seenSequences)
            if (integrityFailure != null) {
                currentOwnerLease = null
                return LifoForegroundElectionResult.BlockedByUnknownOrQuarantine(
                    reason = integrityFailure,
                    blockingSessionId = session.sessionId
                )
            }
        }

        var firstValidCandidate: AlarmSessionEntity? = null
        val expiredCandidates = mutableListOf<Pair<AlarmSessionEntity, String>>()

        for (candidate in nonCompleted) {
            if (bootCount < candidate.bootCount) {
                currentOwnerLease = null
                return LifoForegroundElectionResult.BlockedByUnknownOrQuarantine(
                    reason = "REBOOT_BOOT_COUNT_INVALID_OR_MISMATCHED",
                    blockingSessionId = candidate.sessionId
                )
            }

            val classification = classifyCandidateForElectionLocked(
                candidate = candidate,
                nowWallClockMs = nowWallClockMs,
                elapsedRealtimeMs = elapsedRealtimeMs,
                bootCount = bootCount
            )

            when (classification) {
                is PureSessionReconcileClassification.Quarantine -> {
                    currentOwnerLease = null
                    return LifoForegroundElectionResult.BlockedByUnknownOrQuarantine(
                        reason = classification.reason,
                        blockingSessionId = candidate.sessionId
                    )
                }

                is PureSessionReconcileClassification.TerminalRequired -> {
                    if (classification.reason in UNKNOWN_OR_CLOCK_GLITCH_REASONS) {
                        currentOwnerLease = null
                        return LifoForegroundElectionResult.BlockedByUnknownOrQuarantine(
                            reason = classification.reason,
                            blockingSessionId = candidate.sessionId
                        )
                    }
                    expiredCandidates.add(candidate to classification.terminalReason)
                }

                is PureSessionReconcileClassification.KeepCurrentSession,
                is PureSessionReconcileClassification.RefireRequired,
                is PureSessionReconcileClassification.EffectReconcileRequired -> {
                    if (firstValidCandidate == null) {
                        firstValidCandidate = candidate
                    }
                }

                is PureSessionReconcileClassification.PolicyUnresolved,
                is PureSessionReconcileClassification.CurrentEvaluatorExpiredProductConflict -> {
                    currentOwnerLease = null
                    return LifoForegroundElectionResult.BlockedByUnknownOrQuarantine(
                        reason = "UNRESOLVED_CLASSIFICATION",
                        blockingSessionId = candidate.sessionId
                    )
                }
            }
        }

        for ((expired, terminalReason) in expiredCandidates) {
            val expireOutcome = AuthoritativeSessionCasReconciler.executeTerminalCleanup(
                transitionEngine = transitionEngine,
                session = expired,
                terminalReason = terminalReason,
                nowWallClockMs = nowWallClockMs,
                nowElapsedRealtimeMs = elapsedRealtimeMs,
                currentBootCount = bootCount
            )
            if (expireOutcome !is SessionTransitionOutcome.Success &&
                expireOutcome !is SessionTransitionOutcome.TerminalImmutable
            ) {
                currentOwnerLease = null
                return LifoForegroundElectionResult.BlockedByUnknownOrQuarantine(
                    reason = "EXPIRED_SESSION_TERMINATION_CONFLICT",
                    blockingSessionId = expired.sessionId
                )
            }
            if (currentOwnerLease?.sessionId == expired.sessionId) {
                currentOwnerLease = null
            }
        }

        if (firstValidCandidate != null) {
            val hasLiveOwnerLease = currentOwnerLease?.let { lease ->
                lease.bridgeInstanceToken == bridgeInstanceToken &&
                    lease.sessionId == firstValidCandidate.sessionId &&
                    lease.sessionVersion == firstValidCandidate.sessionVersion &&
                    lease.creationSequence == firstValidCandidate.creationSequence &&
                    lease.observedSequenceWatermark == preElectionWatermark
            } == true
            val shouldResumePausedChallenge = resumePausedChallenge ||
                (firstValidCandidate.fgTimerState == "PAUSED_CHALLENGE" &&
                    (firstValidCandidate.sessionId !in leasedSessionIds || !hasLiveOwnerLease))
            testBeforeReconcileHook?.invoke()
            when (
                val reconcileResult = repository.reconcileForegroundSegmentOnElection(
                    electedSessionId = firstValidCandidate.sessionId,
                    elapsedRealtimeMs = elapsedRealtimeMs,
                    bootCount = bootCount,
                    wallClockMs = nowWallClockMs,
                    resumePausedChallenge = shouldResumePausedChallenge,
                    expectedWatermark = preElectionWatermark,
                    expectedElectedVersion = firstValidCandidate.sessionVersion,
                    expectedElectedState = firstValidCandidate.sessionState,
                    expectedElectedFgTimerState = firstValidCandidate.fgTimerState,
                    expectedElectedAccumulatedElapsedMs = firstValidCandidate.fgAccumulatedElapsedMs,
                    expectedElectedSegmentStartElapsedMs = firstValidCandidate.fgSegmentStartElapsedMs,
                    expectedElectedSegmentBootCount = firstValidCandidate.fgSegmentBootCount
                )
            ) {
                is ReconcileForegroundSegmentResult.Applied -> {
                    firstValidCandidate = reconcileResult.session
                }
                is ReconcileForegroundSegmentResult.Rejected -> {
                    currentOwnerLease = null
                    return LifoForegroundElectionResult.BlockedByUnknownOrQuarantine(
                        reason = "STALE_ELECTION_${reconcileResult.reason}",
                        blockingSessionId = firstValidCandidate.sessionId
                    )
                }
            }
            testAfterReconcileBeforeLeaseHook?.invoke()
            val postReconcileWatermark = repository.getObservedSequenceWatermark()
            if (postReconcileWatermark != preElectionWatermark) {
                currentOwnerLease = null
                return LifoForegroundElectionResult.BlockedByUnknownOrQuarantine(
                    reason = "POST_RECONCILE_WATERMARK_ABA_DRIFT",
                    blockingSessionId = firstValidCandidate.sessionId
                )
            }
            val liveNonCompleted = repository.getNonCompletedSessionsDesc()
            val postReconcileFg = liveNonCompleted.firstOrNull()
            if (postReconcileFg == null ||
                postReconcileFg.sessionId != firstValidCandidate.sessionId ||
                postReconcileFg.sessionVersion != firstValidCandidate.sessionVersion ||
                postReconcileFg.creationSequence != firstValidCandidate.creationSequence ||
                postReconcileFg.admissionKey != firstValidCandidate.admissionKey ||
                postReconcileFg.generation != firstValidCandidate.generation ||
                postReconcileFg.revision != firstValidCandidate.revision
            ) {
                currentOwnerLease = null
                return LifoForegroundElectionResult.BlockedByUnknownOrQuarantine(
                    reason = "POST_RECONCILE_FG_CHANGED",
                    blockingSessionId = firstValidCandidate.sessionId
                )
            }
            leasedSessionIds.add(firstValidCandidate.sessionId)
            val existingLease = currentOwnerLease
            val effectiveLease = if (existingLease != null &&
                existingLease.bridgeInstanceToken == bridgeInstanceToken &&
                existingLease.sessionId == firstValidCandidate.sessionId &&
                existingLease.sessionVersion == firstValidCandidate.sessionVersion &&
                existingLease.creationSequence == firstValidCandidate.creationSequence &&
                existingLease.admissionKey == firstValidCandidate.admissionKey &&
                existingLease.generation == firstValidCandidate.generation &&
                existingLease.revision == firstValidCandidate.revision &&
                existingLease.observedSequenceWatermark == preElectionWatermark
            ) {
                existingLease
            } else {
                ownerLeaseCounter += 1L
                ForegroundOwnerLease(
                    ownerEpoch = ownerLeaseCounter,
                    sessionId = firstValidCandidate.sessionId,
                    sessionVersion = firstValidCandidate.sessionVersion,
                    creationSequence = firstValidCandidate.creationSequence,
                    admissionKey = firstValidCandidate.admissionKey,
                    generation = firstValidCandidate.generation,
                    revision = firstValidCandidate.revision,
                    bridgeInstanceToken = bridgeInstanceToken,
                    observedSequenceWatermark = preElectionWatermark
                ).also { currentOwnerLease = it }
            }
            return LifoForegroundElectionResult.ForegroundOwner(
                session = firstValidCandidate,
                ownerLease = effectiveLease,
                isRingingEligible = (firstValidCandidate.sessionState == AlarmSessionState.FIRING.name),
                backgroundWaitingCount = (liveNonCompleted.size - 1).coerceAtLeast(0)
            )
        }

        currentOwnerLease = null
        return LifoForegroundElectionResult.NoForegroundOwner
    }

    private suspend fun projectForegroundOwnerReadOnlyLocked(
        nowWallClockMs: Long,
        elapsedRealtimeMs: Long,
        bootCount: Long,
        externalOutputUnknownReason: String?
    ): LifoForegroundElectionResult {
        if (nowWallClockMs <= 0L || elapsedRealtimeMs < 0L || bootCount <= 0L) {
            return LifoForegroundElectionResult.BlockedByUnknownOrQuarantine(
                reason = "UNKNOWN_CLOCK_OR_BOOT"
            )
        }
        if (!externalOutputUnknownReason.isNullOrBlank()) {
            return LifoForegroundElectionResult.BlockedByUnknownOrQuarantine(
                reason = externalOutputUnknownReason
            )
        }

        val nonCompleted = repository.getNonCompletedSessionsDesc()
        if (nonCompleted.isEmpty()) {
            return LifoForegroundElectionResult.NoForegroundOwner
        }

        val seenSequences = HashSet<Long>(nonCompleted.size)
        for (session in nonCompleted) {
            val integrityFailure = validateNonCompletedSessionIntegrity(session, seenSequences)
            if (integrityFailure != null) {
                return LifoForegroundElectionResult.BlockedByUnknownOrQuarantine(
                    reason = integrityFailure,
                    blockingSessionId = session.sessionId
                )
            }
        }

        var firstValidCandidate: AlarmSessionEntity? = null
        var validCandidateCount = 0
        for (candidate in nonCompleted) {
            if (bootCount < candidate.bootCount) {
                return LifoForegroundElectionResult.BlockedByUnknownOrQuarantine(
                    reason = "REBOOT_BOOT_COUNT_INVALID_OR_MISMATCHED",
                    blockingSessionId = candidate.sessionId
                )
            }
            val classification = classifyCandidateForElectionLocked(
                candidate = candidate,
                nowWallClockMs = nowWallClockMs,
                elapsedRealtimeMs = elapsedRealtimeMs,
                bootCount = bootCount
            )
            when (classification) {
                is PureSessionReconcileClassification.Quarantine -> {
                    return LifoForegroundElectionResult.BlockedByUnknownOrQuarantine(
                        reason = classification.reason,
                        blockingSessionId = candidate.sessionId
                    )
                }
                is PureSessionReconcileClassification.TerminalRequired -> {
                    if (classification.reason in UNKNOWN_OR_CLOCK_GLITCH_REASONS) {
                        return LifoForegroundElectionResult.BlockedByUnknownOrQuarantine(
                            reason = classification.reason,
                            blockingSessionId = candidate.sessionId
                        )
                    }
                    // Read-only projection skips expired candidates without executing terminal CAS.
                }
                is PureSessionReconcileClassification.KeepCurrentSession,
                is PureSessionReconcileClassification.RefireRequired,
                is PureSessionReconcileClassification.EffectReconcileRequired -> {
                    validCandidateCount += 1
                    if (firstValidCandidate == null) {
                        firstValidCandidate = candidate
                    }
                }
                is PureSessionReconcileClassification.PolicyUnresolved,
                is PureSessionReconcileClassification.CurrentEvaluatorExpiredProductConflict -> {
                    return LifoForegroundElectionResult.BlockedByUnknownOrQuarantine(
                        reason = "UNRESOLVED_CLASSIFICATION",
                        blockingSessionId = candidate.sessionId
                    )
                }
            }
        }

        if (firstValidCandidate != null) {
            val observedWatermark = repository.getObservedSequenceWatermark()
            val existingLease = currentOwnerLease
            val projectedLease = if (existingLease != null &&
                existingLease.bridgeInstanceToken == bridgeInstanceToken &&
                existingLease.sessionId == firstValidCandidate.sessionId &&
                existingLease.sessionVersion == firstValidCandidate.sessionVersion &&
                existingLease.creationSequence == firstValidCandidate.creationSequence &&
                existingLease.admissionKey == firstValidCandidate.admissionKey &&
                existingLease.generation == firstValidCandidate.generation &&
                existingLease.revision == firstValidCandidate.revision &&
                existingLease.observedSequenceWatermark == observedWatermark
            ) {
                existingLease
            } else {
                ForegroundOwnerLease(
                    ownerEpoch = 0L,
                    sessionId = firstValidCandidate.sessionId,
                    sessionVersion = firstValidCandidate.sessionVersion,
                    creationSequence = firstValidCandidate.creationSequence,
                    admissionKey = firstValidCandidate.admissionKey,
                    generation = firstValidCandidate.generation,
                    revision = firstValidCandidate.revision,
                    bridgeInstanceToken = "",
                    observedSequenceWatermark = observedWatermark
                )
            }
            return LifoForegroundElectionResult.ForegroundOwner(
                session = firstValidCandidate,
                ownerLease = projectedLease,
                isRingingEligible = (firstValidCandidate.sessionState == AlarmSessionState.FIRING.name),
                backgroundWaitingCount = (validCandidateCount - 1).coerceAtLeast(0)
            )
        }

        return LifoForegroundElectionResult.NoForegroundOwner
    }

    private suspend fun classifyCandidateForElectionLocked(
        candidate: AlarmSessionEntity,
        nowWallClockMs: Long,
        elapsedRealtimeMs: Long,
        bootCount: Long
    ): PureSessionReconcileClassification {
        return AuthoritativeSessionCasReconciler.classifyCandidateWithR06Witnesses(
            session = candidate,
            alarmDao = alarmDao,
            scheduleAuthorityDao = scheduleAuthorityDao,
            issuedOccurrenceDao = issuedOccurrenceDao,
            durableOperationIntentDao = durableOperationIntentDao,
            nowWallClockMs = nowWallClockMs,
            nowElapsedRealtimeMs = elapsedRealtimeMs,
            currentBootCount = bootCount
        )
    }

    private suspend fun validateExpectedOwnerLeaseLocked(
        expectedLease: ForegroundOwnerLease?,
        sessionId: String,
        expectedVersion: Long,
        expectedAdmissionKey: String,
        expectedGeneration: Int,
        expectedRevision: Int
    ): SessionBridgeOutcome.FailClosedRejected? {
        if (expectedLease == null) {
            if (currentOwnerLease != null || sessionId in leasedSessionIds) {
                return SessionBridgeOutcome.FailClosedRejected("MISSING_OR_NULL_OWNER_LEASE")
            }
            return null
        }
        if (expectedLease.sessionId != sessionId ||
            expectedLease.sessionVersion != expectedVersion ||
            expectedLease.admissionKey != expectedAdmissionKey ||
            expectedLease.generation != expectedGeneration ||
            expectedLease.revision != expectedRevision
        ) {
            return SessionBridgeOutcome.FailClosedRejected("OWNER_LEASE_REQUEST_MISMATCH")
        }
        if (expectedLease.bridgeInstanceToken != bridgeInstanceToken || currentOwnerLease != expectedLease) {
            return SessionBridgeOutcome.FailClosedRejected("STALE_OR_INVALID_OWNER_LEASE")
        }
        val observedWatermark = repository.getObservedSequenceWatermark()
        if (observedWatermark != expectedLease.observedSequenceWatermark) {
            currentOwnerLease = null
            val currentFgInRoom = repository.getNonCompletedSessionsDesc().firstOrNull()
            if (currentFgInRoom?.sessionId == sessionId) {
                return SessionBridgeOutcome.FailClosedRejected("STALE_OR_INVALID_OWNER_LEASE")
            }
            return null
        }
        return null
    }

    private fun validateNonCompletedSessionIntegrity(
        session: AlarmSessionEntity,
        seenSequences: MutableSet<Long>
    ): String? {
        if (session.sessionId.isBlank() ||
            session.alarmId <= 0L ||
            session.admissionKey.isBlank() ||
            session.sessionVersion <= 0L ||
            session.creationSequence <= 0L ||
            session.generation < 0 ||
            session.revision < 0 ||
            session.bootCount <= 0L
        ) {
            return "CORRUPT_SESSION_IDENTITY_OR_SEQUENCE"
        }
        if (!seenSequences.add(session.creationSequence)) {
            return "DUPLICATE_CREATION_SEQUENCE"
        }
        if (session.sessionState !in NON_TERMINAL_ALLOWED_STATES) {
            return if (session.sessionState.equals("QUARANTINE", ignoreCase = true)) {
                "QUARANTINE_SESSION_STATE"
            } else {
                "UNKNOWN_SESSION_STATE_${session.sessionState}"
            }
        }
        val parsedSnapshot = try {
            snapshotAdapter.fromJson(session.configurationSnapshotJson)
        } catch (_: Exception) {
            null
        } ?: return "CORRUPT_CONFIGURATION_SNAPSHOT"
        if (parsedSnapshot.kind.isBlank()) {
            return "CORRUPT_CONFIGURATION_SNAPSHOT_KIND"
        }
        if (parsedSnapshot.autoSilenceMinutes < 0 || parsedSnapshot.quickAutoSilenceMinutes < 0) {
            return "CORRUPT_CONFIGURATION_SNAPSHOT_AUTO_END"
        }
        return null
    }

    private suspend fun delegateTransition(
        request: AlarmSessionTransitionRequest,
        requireForegroundOwner: Boolean = false,
        expectedWatermark: Long? = null
    ): SessionTransitionOutcome {
        return transitionEngine.transitionSession(
            sessionId = request.sessionId,
            event = request.event,
            expectedVersion = request.expectedVersion,
            expectedState = request.expectedState,
            expectedAdmissionKey = request.expectedAdmissionKey,
            expectedGeneration = request.expectedGeneration,
            expectedRevision = request.expectedRevision,
            currentWallClockMs = request.currentWallClockMs,
            currentElapsedRealtimeMs = request.currentElapsedRealtimeMs,
            currentBootCount = request.currentBootCount,
            requireForegroundOwner = requireForegroundOwner,
            expectedWatermark = expectedWatermark
        )
    }

    private fun validateClockAndBoot(
        nowWallClockMs: Long,
        elapsedRealtimeMs: Long,
        bootCount: Long
    ): SessionBridgeOutcome.FailClosedRejected? {
        if (nowWallClockMs <= 0L) {
            return SessionBridgeOutcome.FailClosedRejected("UNKNOWN_WALL_CLOCK")
        }
        if (elapsedRealtimeMs < 0L) {
            return SessionBridgeOutcome.FailClosedRejected("UNKNOWN_ELAPSED_REALTIME")
        }
        if (bootCount <= 0L) {
            return SessionBridgeOutcome.FailClosedRejected("UNKNOWN_BOOT_COUNT")
        }
        return null
    }

    private fun validateEnvelopeAndClock(
        sessionId: String,
        expectedVersion: Long,
        expectedState: String,
        expectedAdmissionKey: String,
        expectedGeneration: Int,
        expectedRevision: Int,
        nowWallClockMs: Long,
        elapsedRealtimeMs: Long,
        bootCount: Long
    ): SessionBridgeOutcome.FailClosedRejected? {
        if (sessionId.isBlank()) {
            return SessionBridgeOutcome.FailClosedRejected("BLANK_SESSION_ID")
        }
        if (expectedVersion <= 0L) {
            return SessionBridgeOutcome.FailClosedRejected("INVALID_EXPECTED_VERSION")
        }
        if (expectedState.isBlank()) {
            return SessionBridgeOutcome.FailClosedRejected("BLANK_EXPECTED_STATE")
        }
        if (expectedAdmissionKey.isBlank()) {
            return SessionBridgeOutcome.FailClosedRejected("BLANK_EXPECTED_ADMISSION_KEY")
        }
        if (expectedGeneration < 0) {
            return SessionBridgeOutcome.FailClosedRejected("INVALID_EXPECTED_GENERATION")
        }
        if (expectedRevision < 0) {
            return SessionBridgeOutcome.FailClosedRejected("INVALID_EXPECTED_REVISION")
        }
        return validateClockAndBoot(nowWallClockMs, elapsedRealtimeMs, bootCount)
    }

    companion object {
        private val NON_TERMINAL_ALLOWED_STATES = setOf(
            AlarmSessionState.FIRING.name,
            AlarmSessionState.SNOOZED.name,
            AlarmSessionState.WAKE_CHECK_WAITING.name,
            AlarmSessionState.WAKE_CHECK_ACTIVE.name
        )

        private val UNKNOWN_OR_CLOCK_GLITCH_REASONS = setOf(
            "MONOTONIC_CLOCK_GLITCH",
            "WALL_CLOCK_BACKWARD_JUMP"
        )

        private val FOREGROUND_REJECTION_REASONS = setOf(
            "NON_FOREGROUND_OWNER_REJECTED",
            "UPPER_SESSION_UNKNOWN_OR_QUARANTINE",
            "WATERMARK_MISMATCH_OR_STALE_LEASE"
        )
    }
}
