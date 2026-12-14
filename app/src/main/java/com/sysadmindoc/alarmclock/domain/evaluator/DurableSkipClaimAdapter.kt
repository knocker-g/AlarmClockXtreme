package com.sysadmindoc.alarmclock.domain.evaluator

import androidx.room.withTransaction
import com.sysadmindoc.alarmclock.data.local.AlarmDatabase
import com.sysadmindoc.alarmclock.data.local.entity.DurableOperationIntent
import com.sysadmindoc.alarmclock.data.local.entity.IssuedOccurrence
import com.sysadmindoc.alarmclock.data.local.entity.ScheduleException
import com.sysadmindoc.alarmclock.data.model.Alarm
import java.time.LocalDate
import java.time.ZoneId

enum class DurableSkipClaimAdapterOutcome {
    SUCCESS_COMMITTED,
    ALREADY_COMMITTED,
    STALE_OCCURRENCE,
    ACTIVE_SESSION,
    UNSUPPORTED_SCHEDULE,
    RECONCILE_FAILED
}

data class DurableSkipClaimAdapterResult(
    val outcome: DurableSkipClaimAdapterOutcome,
    val alarmId: Long,
    val expectedScheduledAt: Long,
    val updatedAlarm: Alarm?,
    val issuedOccurrence: IssuedOccurrence?,
    val durableIntent: DurableOperationIntent?,
    val decisionReason: String = ""
)

/**
 * Single In-Transaction DB Writer Adapter for Skip-Next operations (KNO-154 Phase 0C-C2).
 * Encapsulates occurrence revalidation, [ScheduleException] insertion, [Alarm.nextTriggerTime] projection update,
 * V35 [IssuedOccurrence] generation, and [DurableOperationIntent] creation into a single atomic Room DB transaction.
 *
 * Prevents double DB writes, competing CAS queries, and stale occurrence identity updates between
 * receivers, viewmodels, and the domain scheduling pipeline.
 */
class DurableSkipClaimAdapter(
    private val database: AlarmDatabase,
    private val skipClaimCoordinator: DurableSkipClaimCoordinator = DurableSkipClaimCoordinator(database),
    private val reconcileProducer: DurableReconcileProducer = DurableReconcileProducer(database)
) {
    companion object {
        const val REASON_SUCCESS = "SKIP_CLAIM_AND_RECONCILE_COMMITTED"
        const val REASON_ALREADY_COMMITTED = "SKIP_EXCEPTION_ALREADY_COMMITTED"
        const val REASON_STALE_OCCURRENCE = "STALE_OCCURRENCE_IDENTITY_MISMATCH"
        const val REASON_ACTIVE_SESSION = "ACTIVE_FIRING_SESSION_BLOCKED"
        const val REASON_UNSUPPORTED_SCHEDULE = "UNSUPPORTED_SCHEDULE_OR_DISABLED"
        const val REASON_RECONCILE_FAILED = "RECONCILE_PRODUCER_FAILED"
    }

    /**
     * Atomically executes Skip-Next claim and reconciliation in a single Room DB transaction.
     */
    suspend fun executeSkipClaimAndReconcile(
        alarmId: Long,
        expectedScheduledAt: Long,
        nowEpochMs: Long,
        expectedBaseTriggerTimeEpochMs: Long? = null,
        expectedGeneration: Int? = null,
        expectedRevision: Int? = null,
        expectedRestoreEpoch: Long? = null,
        holidaySnapshotProvider: (LocalDate) -> HolidaySnapshot = { HolidaySnapshot() },
        holidayPolicyOverride: HolidayPolicy? = null,
        consumedOccurrenceKeys: Set<String> = emptySet(),
        activeFiringAlarmId: Long? = null,
        evaluationZoneId: ZoneId = ZoneId.systemDefault(),
        allowHidePersonalRuntimeFeatures: Boolean = false
    ): DurableSkipClaimAdapterResult {
        return database.withTransaction {
            val alarmDao = database.alarmDao()
            val authorityDao = database.scheduleAuthorityDao()
            val exceptionDao = database.scheduleExceptionDao()
            val issuedDao = database.issuedOccurrenceDao()
            val durableDao = database.durableOperationIntentDao()

            // 1. Re-read Alarm definition — reject null, disabled, quick, and non-recurring one-time
            val alarm = alarmDao.getById(alarmId)
            if (alarm == null || !alarm.isEnabled || alarm.isQuickAlarm || !alarm.isRecurringSchedule ||
                alarm.scheduleKind == Alarm.SCHEDULE_KIND_ONE_TIME || alarm.repeatDays.isEmpty()
            ) {
                return@withTransaction DurableSkipClaimAdapterResult(
                    outcome = DurableSkipClaimAdapterOutcome.UNSUPPORTED_SCHEDULE,
                    alarmId = alarmId,
                    expectedScheduledAt = expectedScheduledAt,
                    updatedAlarm = null,
                    issuedOccurrence = null,
                    durableIntent = null,
                    decisionReason = REASON_UNSUPPORTED_SCHEDULE
                )
            }

            // Reject if alarm has any active session across all active states (FIRING, SNOOZED, WAKE_CHECK_WAITING, WAKE_CHECK_ACTIVE)
            val activeSessions = database.alarmSessionDao().getActiveSessionsForAlarm(alarmId)
            if (activeSessions.isNotEmpty()) {
                return@withTransaction DurableSkipClaimAdapterResult(
                    outcome = DurableSkipClaimAdapterOutcome.ACTIVE_SESSION,
                    alarmId = alarmId,
                    expectedScheduledAt = expectedScheduledAt,
                    updatedAlarm = null,
                    issuedOccurrence = null,
                    durableIntent = null,
                    decisionReason = REASON_ACTIVE_SESSION
                )
            }

            // Reject already consumed/admitted/activated occurrences
            val existingOccurrences = issuedDao.getOccurrencesByAlarmAndScheduledAt(alarmId, expectedScheduledAt)
            if (existingOccurrences.any { it.status == IssuedOccurrence.STATUS_ADMITTED || it.activatedAt != null }) {
                return@withTransaction DurableSkipClaimAdapterResult(
                    outcome = DurableSkipClaimAdapterOutcome.STALE_OCCURRENCE,
                    alarmId = alarmId,
                    expectedScheduledAt = expectedScheduledAt,
                    updatedAlarm = null,
                    issuedOccurrence = null,
                    durableIntent = null,
                    decisionReason = "OCCURRENCE_ALREADY_CONSUMED"
                )
            }

            // Identity verification: reject generation or revision mismatch
            if (expectedGeneration != null && expectedGeneration != alarm.generation) {
                return@withTransaction DurableSkipClaimAdapterResult(
                    outcome = DurableSkipClaimAdapterOutcome.STALE_OCCURRENCE,
                    alarmId = alarmId,
                    expectedScheduledAt = expectedScheduledAt,
                    updatedAlarm = null,
                    issuedOccurrence = null,
                    durableIntent = null,
                    decisionReason = "GENERATION_MISMATCH"
                )
            }
            if (expectedRevision != null && expectedRevision != alarm.revision) {
                return@withTransaction DurableSkipClaimAdapterResult(
                    outcome = DurableSkipClaimAdapterOutcome.STALE_OCCURRENCE,
                    alarmId = alarmId,
                    expectedScheduledAt = expectedScheduledAt,
                    updatedAlarm = null,
                    issuedOccurrence = null,
                    durableIntent = null,
                    decisionReason = "REVISION_MISMATCH"
                )
            }

            // 2. Pre-check if a TYPE_SKIP ScheduleException is ALREADY committed for this occurrence identity
            // Forbid guessing base identity: validate base identity against known exceptions or expected target
            val baseCandidate = if (expectedBaseTriggerTimeEpochMs != null) {
                val overrideEx = exceptionDao.getExceptionsForAlarmGeneration(alarmId, alarm.generation)
                    .firstOrNull { it.overrideTriggerTime == expectedScheduledAt }
                if (overrideEx != null) {
                    if (expectedBaseTriggerTimeEpochMs != overrideEx.baseTriggerTime) {
                        return@withTransaction DurableSkipClaimAdapterResult(
                            outcome = DurableSkipClaimAdapterOutcome.STALE_OCCURRENCE,
                            alarmId = alarmId,
                            expectedScheduledAt = expectedScheduledAt,
                            updatedAlarm = null,
                            issuedOccurrence = null,
                            durableIntent = null,
                            decisionReason = "BASE_IDENTITY_MISMATCH"
                        )
                    }
                    overrideEx.baseTriggerTime
                } else {
                    if (expectedBaseTriggerTimeEpochMs != expectedScheduledAt) {
                        return@withTransaction DurableSkipClaimAdapterResult(
                            outcome = DurableSkipClaimAdapterOutcome.STALE_OCCURRENCE,
                            alarmId = alarmId,
                            expectedScheduledAt = expectedScheduledAt,
                            updatedAlarm = null,
                            issuedOccurrence = null,
                            durableIntent = null,
                            decisionReason = "BASE_IDENTITY_MISMATCH"
                        )
                    }
                    expectedScheduledAt
                }
            } else {
                exceptionDao.getExceptionForOccurrence(alarmId, expectedScheduledAt, alarm.generation)?.baseTriggerTime
                    ?: exceptionDao.getExceptionsForAlarmGeneration(alarmId, alarm.generation)
                        .firstOrNull { it.overrideTriggerTime == expectedScheduledAt }?.baseTriggerTime
                    ?: expectedScheduledAt
            }

            val existingException = exceptionDao.getExceptionForOccurrence(alarmId, baseCandidate, alarm.generation)
            if (existingException != null && existingException.exceptionType == ScheduleException.TYPE_SKIP) {
                val occurrences = issuedDao.getOccurrencesByAlarmAndScheduledAt(alarmId, alarm.nextTriggerTime)
                val latestOcc = occurrences.firstOrNull()
                val intents = durableDao.getIntentsByAlarmId(alarmId)
                val latestIntent = intents.lastOrNull { it.originalScheduledAt == alarm.nextTriggerTime }

                return@withTransaction DurableSkipClaimAdapterResult(
                    outcome = DurableSkipClaimAdapterOutcome.ALREADY_COMMITTED,
                    alarmId = alarmId,
                    expectedScheduledAt = expectedScheduledAt,
                    updatedAlarm = alarm,
                    issuedOccurrence = latestOcc,
                    durableIntent = latestIntent,
                    decisionReason = REASON_ALREADY_COMMITTED
                )
            }

            // 3. Re-read ScheduleAuthority — fail closed if authority record is missing or blank
            val storedAuthority = authorityDao.getAuthorityByAlarmId(alarmId)
            if (storedAuthority == null || storedAuthority.alarmId != alarmId || storedAuthority.instanceToken.isBlank()) {
                return@withTransaction DurableSkipClaimAdapterResult(
                    outcome = DurableSkipClaimAdapterOutcome.UNSUPPORTED_SCHEDULE,
                    alarmId = alarmId,
                    expectedScheduledAt = expectedScheduledAt,
                    updatedAlarm = null,
                    issuedOccurrence = null,
                    durableIntent = null,
                    decisionReason = REASON_UNSUPPORTED_SCHEDULE
                )
            }

            if (expectedRestoreEpoch != null && storedAuthority.restoreEpoch != expectedRestoreEpoch) {
                return@withTransaction DurableSkipClaimAdapterResult(
                    outcome = DurableSkipClaimAdapterOutcome.STALE_OCCURRENCE,
                    alarmId = alarmId,
                    expectedScheduledAt = expectedScheduledAt,
                    updatedAlarm = null,
                    issuedOccurrence = null,
                    durableIntent = null,
                    decisionReason = "RESTORE_EPOCH_MISMATCH"
                )
            }

            val fingerprint = ScheduleAuthorityFingerprint.fromAuthority(storedAuthority)

            // 4. Construct CurrentNextActionSnapshot for Skip-Once action
            val actionSnapshot = CurrentNextActionSnapshot(
                alarmId = alarmId,
                expectedScheduledTargetEpochMs = expectedScheduledAt,
                expectedBaseTriggerTimeEpochMs = baseCandidate,
                expectedGeneration = expectedGeneration ?: alarm.generation,
                authorityFingerprint = fingerprint
            )

            // 5. Claim Durable Skip in Coordinator
            val claimResult = skipClaimCoordinator.claimDurableSkip(
                actionSnapshot = actionSnapshot,
                nowEpochMs = nowEpochMs,
                holidaySnapshotProvider = holidaySnapshotProvider,
                holidayPolicyOverride = holidayPolicyOverride,
                consumedOccurrenceKeys = consumedOccurrenceKeys,
                activeFiringAlarmId = activeFiringAlarmId,
                evaluationZoneId = evaluationZoneId,
                allowHidePersonalRuntimeFeatures = allowHidePersonalRuntimeFeatures,
                overridePrecedence = true
            )

            if (claimResult.outcome == DurableSkipClaimOutcome.ALREADY_COMMITTED) {
                val updatedAlarm = alarmDao.getById(alarmId)
                val targetMs = updatedAlarm?.nextTriggerTime ?: expectedScheduledAt
                val occurrences = issuedDao.getOccurrencesByAlarmAndScheduledAt(alarmId, targetMs)
                val latestOcc = occurrences.firstOrNull()
                val intents = durableDao.getIntentsByAlarmId(alarmId)
                val latestIntent = intents.lastOrNull { it.originalScheduledAt == targetMs }

                return@withTransaction DurableSkipClaimAdapterResult(
                    outcome = DurableSkipClaimAdapterOutcome.ALREADY_COMMITTED,
                    alarmId = alarmId,
                    expectedScheduledAt = expectedScheduledAt,
                    updatedAlarm = updatedAlarm,
                    issuedOccurrence = latestOcc,
                    durableIntent = latestIntent,
                    decisionReason = REASON_ALREADY_COMMITTED
                )
            }

            if (claimResult.outcome != DurableSkipClaimOutcome.COMMITTED_PENDING_RECONCILE || claimResult.committedSkipException == null) {
                val mappedOutcome = when (claimResult.outcome) {
                    DurableSkipClaimOutcome.ACTIVE_SESSION -> DurableSkipClaimAdapterOutcome.ACTIVE_SESSION
                    DurableSkipClaimOutcome.ALREADY_CONSUMED -> DurableSkipClaimAdapterOutcome.STALE_OCCURRENCE
                    DurableSkipClaimOutcome.STALE_OCCURRENCE -> DurableSkipClaimAdapterOutcome.STALE_OCCURRENCE
                    DurableSkipClaimOutcome.NO_CURRENT_OCCURRENCE -> DurableSkipClaimAdapterOutcome.STALE_OCCURRENCE
                    else -> DurableSkipClaimAdapterOutcome.UNSUPPORTED_SCHEDULE
                }

                return@withTransaction DurableSkipClaimAdapterResult(
                    outcome = mappedOutcome,
                    alarmId = alarmId,
                    expectedScheduledAt = expectedScheduledAt,
                    updatedAlarm = null,
                    issuedOccurrence = null,
                    durableIntent = null,
                    decisionReason = claimResult.decision.decisionReason
                )
            }

            // Abort any prior unresolved intent for this alarm before producing new reconcile
            // Rev2 / unknown-revision CANCEL intents are strictly isolated from generic PHASE_ABORTED
            val unresolved = durableDao.getUnresolvedIntentsByAlarmId(alarmId)
            for (pending in unresolved) {
                if (!DurableCancelIntentValidator.isNonLegacyCancelIntent(pending)) {
                    durableDao.updateIntentPhase(pending.operationToken, com.sysadmindoc.alarmclock.data.local.entity.DurableOperationIntent.PHASE_ABORTED)
                }
            }

            // 6. Produce Reconcile
            val reconcileResult = reconcileProducer.produceReconcile(
                alarmId = alarmId,
                nowEpochMs = nowEpochMs,
                expectedAuthorityFingerprint = fingerprint,
                holidaySnapshotProvider = holidaySnapshotProvider,
                holidayPolicyOverride = holidayPolicyOverride,
                consumedOccurrenceKeys = consumedOccurrenceKeys,
                evaluationZoneId = evaluationZoneId,
                allowHidePersonalRuntimeFeatures = allowHidePersonalRuntimeFeatures
            )

            if (reconcileResult.outcome != DurableReconcileProducerOutcome.RECONCILE_COMMITTED_PENDING_OS || reconcileResult.updatedAlarm == null) {
                throw IllegalStateException("Reconcile producer failed inside skip claim transaction: ${reconcileResult.decisionReason}")
            }

            return@withTransaction DurableSkipClaimAdapterResult(
                outcome = DurableSkipClaimAdapterOutcome.SUCCESS_COMMITTED,
                alarmId = alarmId,
                expectedScheduledAt = expectedScheduledAt,
                updatedAlarm = reconcileResult.updatedAlarm,
                issuedOccurrence = reconcileResult.issuedOccurrence,
                durableIntent = reconcileResult.durableIntent,
                decisionReason = REASON_SUCCESS
            )
        }
    }
}
