package com.sysadmindoc.alarmclock.worker

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.hilt.work.HiltWorker
import androidx.work.BackoffPolicy
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.Operation
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.sysadmindoc.alarmclock.AlarmClockApp
import com.sysadmindoc.alarmclock.data.backup.JournalDiskState
import com.sysadmindoc.alarmclock.data.backup.RecoveryOutcome
import com.sysadmindoc.alarmclock.data.backup.RestoreJournalCoordinator
import com.sysadmindoc.alarmclock.data.local.DatabaseCompatibilityGate
import com.sysadmindoc.alarmclock.data.local.DatabaseCompatibilityStatus
import com.sysadmindoc.alarmclock.data.local.entity.AlarmIncidentEvent
import com.sysadmindoc.alarmclock.data.local.entity.AlarmSessionEntity
import com.sysadmindoc.alarmclock.data.local.entity.DirectBootOccurrenceReceipt
import com.sysadmindoc.alarmclock.data.local.entity.DurableOperationIntent
import com.sysadmindoc.alarmclock.data.local.entity.IssuedOccurrence
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.data.preferences.AppSettings
import com.sysadmindoc.alarmclock.data.preferences.PreferencesManager
import com.sysadmindoc.alarmclock.data.repository.AlarmRepository
import com.sysadmindoc.alarmclock.data.repository.AlarmSessionRepository
import com.sysadmindoc.alarmclock.di.CanonicalSessionEntryPoint
import com.sysadmindoc.alarmclock.directboot.DirectBootDeliveryLedger
import com.sysadmindoc.alarmclock.directboot.DirectBootDeliveryRecord
import com.sysadmindoc.alarmclock.directboot.DirectBootEventConsumerEngine
import com.sysadmindoc.alarmclock.directboot.DirectBootLegacyClaimStore
import com.sysadmindoc.alarmclock.directboot.DirectBootUnlockReceiver
import com.sysadmindoc.alarmclock.directboot.LedgerStorageState
import com.sysadmindoc.alarmclock.directboot.QuickClaimOutputStatus
import com.sysadmindoc.alarmclock.domain.AlarmScheduler
import com.sysadmindoc.alarmclock.domain.fencing
import com.sysadmindoc.alarmclock.domain.CanonicalSnoozeRecoverySweepOutcome
import com.sysadmindoc.alarmclock.domain.QuickAlarmScheduler
import com.sysadmindoc.alarmclock.domain.QuickReconcileReport
import com.sysadmindoc.alarmclock.domain.ScheduleAuthorityOwner
import com.sysadmindoc.alarmclock.domain.ScheduleAuthorityReconciler
import com.sysadmindoc.alarmclock.domain.ScheduleOutcome
import com.sysadmindoc.alarmclock.domain.session.AlarmSessionRuntimeBridge
import com.sysadmindoc.alarmclock.domain.session.AlarmSessionState
import com.sysadmindoc.alarmclock.domain.session.AlarmSessionTransitionEngine
import com.sysadmindoc.alarmclock.domain.session.AuthoritativeSessionCasReconciler
import com.sysadmindoc.alarmclock.domain.session.BridgeTerminalRequest
import com.sysadmindoc.alarmclock.domain.session.LifoForegroundElectionResult
import com.sysadmindoc.alarmclock.domain.session.PostCommitIntent
import com.sysadmindoc.alarmclock.domain.session.PureSessionReconcileClassification
import com.sysadmindoc.alarmclock.domain.session.ReconcileCasResult
import com.sysadmindoc.alarmclock.domain.session.SessionBridgeOutcome
import com.sysadmindoc.alarmclock.domain.session.SessionRuntimeBridgeAuthority
import com.sysadmindoc.alarmclock.domain.session.SessionTransitionOutcome
import com.sysadmindoc.alarmclock.service.AlarmFireDismissContract
import com.sysadmindoc.alarmclock.service.AlarmService
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.time.Duration.Companion.milliseconds

/**
 * Re-registers enabled alarms after boot, package replacement, process start,
 * unlock, restore, or clock changes. Runs outside [android.content.BroadcastReceiver]
 * so large alarm libraries are not constrained by the broadcast ANR window.
 *
 * When [SessionRuntimeBridgeAuthority.isBridgeActive] is false (Production OFF /
 * LEGACY_ONLY), preserves the legacy execution order and outcome rules verbatim.
 * When active, executes the canonical 6-step recovery contract:
 * 1. CE Unlock / DB Compatibility / Restore Gate
 * 2. DE/CE witness health & authorization
 * 3. KNO-163 Session Recovery (CAS reconcile + R01..R06 snooze witness sweep)
 * 4. KNO-164 LIFO Ownership election
 * 5. Normal / Quick recovery & OS Projection (+ WakeConfirm / Holiday / Upcoming)
 * 6. Outcome aggregation & bounded retry
 */
@HiltWorker
class BootRescheduleWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted workerParams: WorkerParameters,
    private val alarmScheduler: AlarmScheduler,
    private val scheduleAuthorityReconciler: ScheduleAuthorityReconciler? = null,
    private val routeAuthority: com.sysadmindoc.alarmclock.domain.ProductionSchedulingRouteAuthority = com.sysadmindoc.alarmclock.domain.ProductionSchedulingRouteAuthority(),
    private val quickAlarmScheduler: QuickAlarmScheduler? = null,
    private val holidayReconcileCoordinator: com.sysadmindoc.alarmclock.data.repository.HolidayReconcileCoordinator? = null,
    private val upcomingCoordinator: com.sysadmindoc.alarmclock.domain.projection.UpcomingScheduleReconcileCoordinator? = null,
    private val alarmRepository: AlarmRepository? = null,
    private val directBootNormalProjectorProvider: javax.inject.Provider<com.sysadmindoc.alarmclock.directboot.DirectBootNormalProjector>? = null,
    private val sessionRuntimeBridgeAuthority: SessionRuntimeBridgeAuthority? = null,
    private val alarmSessionRepository: AlarmSessionRepository? = null,
    private val alarmSessionTransitionEngine: AlarmSessionTransitionEngine? = null,
    private val alarmSessionRuntimeBridge: AlarmSessionRuntimeBridge? = null,
    private val scheduleAuthorityOwnerProvider: javax.inject.Provider<ScheduleAuthorityOwner>? = null,
    private val restoreJournalCoordinator: RestoreJournalCoordinator? = null,
    private val preferencesManager: PreferencesManager? = null,
    private val cutoverAssessor: com.sysadmindoc.alarmclock.domain.ScheduleAuthorityPreflightAssessor? = null
) : CoroutineWorker(context, workerParams) {

    internal enum class CanonicalRecoveryStep {
        STEP_1_CE_DB_RESTORE_GATE,
        STEP_2_DE_CE_HEALTH_HANDOFF,
        STEP_3_SESSION_RECOVERY,
        STEP_4_LIFO_OWNERSHIP,
        STEP_5_NORMAL_QUICK_PROJECTION,
        STEP_6_OUTCOME_AGGREGATION
    }

    internal data class CanonicalRecoverySummary(
        val sourceAction: String,
        val executedSteps: List<CanonicalRecoveryStep>,
        val ceUnlocked: Boolean,
        val dbCompatible: Boolean,
        val blockedByRestoreFence: Boolean,
        val restoreOutcome: RecoveryOutcome? = null,
        val missingRequiredDependencies: List<String> = emptyList(),
        val deCeHandoffError: String? = null,
        val deCeConsumerResult: DirectBootEventConsumerEngine.ConsumerExecutionResult? = null,
        val deCeDependentEffectsBlocked: Boolean = false,
        val sessionCasSucceededCount: Int = 0,
        val sessionCasConflictCount: Int = 0,
        val sessionCasFailedCount: Int = 0,
        val sessionCasQuarantinedCount: Int = 0,
        val snoozeWitnessOutcome: CanonicalSnoozeRecoverySweepOutcome? = null,
        val lifoElectionResult: LifoForegroundElectionResult? = null,
        val quickReport: QuickReconcileReport? = null,
        val batchResult: ScheduleOutcome.BatchResult? = null,
        val projectionOutcome: AlarmScheduler.DirectBootProjectionHookOutcome? = null,
        val holidayResult: com.sysadmindoc.alarmclock.data.repository.HolidayReconcileResult? = null,
        val isCleanCompletion: Boolean = false,
        val workerResult: Result,
        val unexpectedError: String? = null,
        val quickBoundedLateEligibleCount: Int = 0,
        val quickBoundedLateAdmittedCount: Int = 0,
        val quickDuplicateSuppressedCount: Int = 0,
        val quickBoundedLateFailedCount: Int = 0,
        val quickDeRecordsRetiredCount: Int = 0,
        val quickBoundedLateOutputScheduledCount: Int = 0,
        val quickBoundedLateOutputSuppressedCount: Int = 0
    )

    @androidx.annotation.VisibleForTesting
    internal var lastDirectBootProjectionOutcome: AlarmScheduler.DirectBootProjectionHookOutcome? = null

    @androidx.annotation.VisibleForTesting
    internal var onDirectBootProjectionOutcome: ((AlarmScheduler.DirectBootProjectionHookOutcome) -> Unit)? = null

    @androidx.annotation.VisibleForTesting
    internal var lastCanonicalSnoozeRecoveryOutcome: CanonicalSnoozeRecoverySweepOutcome? = null

    @androidx.annotation.VisibleForTesting
    internal var onCanonicalSnoozeRecoveryOutcome: ((CanonicalSnoozeRecoverySweepOutcome) -> Unit)? = null

    @androidx.annotation.VisibleForTesting
    internal var testCanonicalBridgeAuthorityOverride: SessionRuntimeBridgeAuthority? = null

    @androidx.annotation.VisibleForTesting
    internal var testAuthoritativeSessionCasReconciler: AuthoritativeSessionCasReconciler? = null

    @androidx.annotation.VisibleForTesting
    internal var lastCanonicalRecoverySummary: CanonicalRecoverySummary? = null

    @androidx.annotation.VisibleForTesting
    internal var onCanonicalRecoveryStep: ((CanonicalRecoveryStep) -> Unit)? = null

    @androidx.annotation.VisibleForTesting
    internal var canonicalWallClockProvider: () -> Long = { System.currentTimeMillis() }

    @androidx.annotation.VisibleForTesting
    internal var canonicalElapsedRealtimeProvider: () -> Long = { SystemClock.elapsedRealtime() }

    @androidx.annotation.VisibleForTesting
    internal var canonicalBootCountProvider: () -> Long = {
        runCatching {
            Settings.Global.getLong(applicationContext.contentResolver, Settings.Global.BOOT_COUNT)
        }.getOrDefault(-1L)
    }

    @androidx.annotation.VisibleForTesting
    internal var testExternalOutputUnknownReasonProvider: () -> String? = { null }

    @androidx.annotation.VisibleForTesting
    internal var canonicalSnoozeOsSlotVerifier: ((AlarmSessionEntity, String, PendingIntent) -> Boolean)? = null

    @androidx.annotation.VisibleForTesting
    internal var v2RegistrationCapableProvider: () -> Boolean = { false }

    @androidx.annotation.VisibleForTesting
    internal var testDirectBootReconcilerHook: ((Context) -> com.sysadmindoc.alarmclock.directboot.ReconcilerResult)? = null

    @androidx.annotation.VisibleForTesting
    internal var lastDirectBootReconcileResult: com.sysadmindoc.alarmclock.directboot.ReconcilerResult? = null

    @androidx.annotation.VisibleForTesting
    internal var settingsLoadTimeoutMs: Long = 1_500L

    @androidx.annotation.VisibleForTesting
    internal var allowPartialCanonicalTestHarness: Boolean = false

    private suspend fun runDirectBootProjectionHook(
        sourceAction: String
    ): AlarmScheduler.DirectBootProjectionHookOutcome {
        val reason = if (sourceAction.isBlank()) "BOOT_RESCHEDULE" else "BOOT_RESCHEDULE_$sourceAction"
        try {
            alarmScheduler.alignDirectBootLane()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "DirectBoot lane could not be checked; the next run repeats it", e)
        }
        val outcome: AlarmScheduler.DirectBootProjectionHookOutcome = if (!routeAuthority.isOwnerRouteActive()) {
            lastDirectBootReconcileResult = null
            AlarmScheduler.DirectBootProjectionHookOutcome.SkippedLegacyOnly
        } else {
            val projector = directBootNormalProjectorProvider?.get()
            if (projector == null) {
                Log.w(TAG, "DirectBootNormalProjector unavailable during $reason under active owner route")
                lastDirectBootReconcileResult = null
                AlarmScheduler.DirectBootProjectionHookOutcome.ProjectorUnavailable
            } else {
                try {
                    when (val result = projector.project()) {
                        is com.sysadmindoc.alarmclock.directboot.DirectBootNormalProjectionResult.Success -> {
                            if (v2RegistrationCapableProvider()) {
                                val recResult = testDirectBootReconcilerHook?.invoke(applicationContext)
                                    ?: com.sysadmindoc.alarmclock.directboot.DirectBootRegistrationReconciler
                                        .getInstance(applicationContext)
                                        .reconcile(
                                            com.sysadmindoc.alarmclock.directboot.RegistrationRequest(
                                                requestId = "P1_$reason",
                                                reason = reason
                                            )
                                        )
                                lastDirectBootReconcileResult = recResult
                            } else {
                                lastDirectBootReconcileResult = null
                            }
                            AlarmScheduler.DirectBootProjectionHookOutcome.Succeeded(result)
                        }
                        is com.sysadmindoc.alarmclock.directboot.DirectBootNormalProjectionResult.CoordinatorBlocked,
                        is com.sysadmindoc.alarmclock.directboot.DirectBootNormalProjectionResult.FingerprintMismatch -> {
                            lastDirectBootReconcileResult = null
                            Log.i(TAG, "DirectBoot projection blocked during $reason: $result")
                            AlarmScheduler.DirectBootProjectionHookOutcome.Blocked(result)
                        }
                        is com.sysadmindoc.alarmclock.directboot.DirectBootNormalProjectionResult.DeWriteRejected,
                        is com.sysadmindoc.alarmclock.directboot.DirectBootNormalProjectionResult.PreWriteFailure,
                        is com.sysadmindoc.alarmclock.directboot.DirectBootNormalProjectionResult.DeCommitFailed,
                        is com.sysadmindoc.alarmclock.directboot.DirectBootNormalProjectionResult.CancellationAfterWrite,
                        is com.sysadmindoc.alarmclock.directboot.DirectBootNormalProjectionResult.AmbiguousOutcome -> {
                            lastDirectBootReconcileResult = null
                            Log.e(TAG, "DirectBoot projection failed during $reason: $result")
                            AlarmScheduler.DirectBootProjectionHookOutcome.Failed(result)
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    lastDirectBootReconcileResult = null
                    Log.e(TAG, "DirectBoot projection threw during $reason", e)
                    AlarmScheduler.DirectBootProjectionHookOutcome.Failed(result = null, cause = e)
                }
            }
        }
        lastDirectBootProjectionOutcome = outcome
        onDirectBootProjectionOutcome?.invoke(outcome)
        return outcome
    }

    private suspend fun runCanonicalSnoozeWitnessRecoveryHook(
        authority: SessionRuntimeBridgeAuthority?
    ): CanonicalSnoozeRecoverySweepOutcome {
        val outcome: CanonicalSnoozeRecoverySweepOutcome =
            if (authority == null || !authority.isBridgeActive()) {
                CanonicalSnoozeRecoverySweepOutcome.BridgeInactive
            } else {
                alarmScheduler.recoverCanonicalSnoozeWitnesses(bridgeAuthority = authority)
            }
        lastCanonicalSnoozeRecoveryOutcome = outcome
        onCanonicalSnoozeRecoveryOutcome?.invoke(outcome)
        return outcome
    }

    override suspend fun doWork(): Result {
        val sourceAction = inputData.getString(KEY_SOURCE_ACTION).orEmpty()
        val forceRecalculate = inputData.getBoolean(KEY_FORCE_RECALCULATE, false)
        // A write that fails again keeps the change pending in memory, and the run reports a failure and retries.
        if (inputData.getBoolean(KEY_RECORD_ZONE_CHANGE, false)) AlarmScheduler.recordTimeZoneChange(applicationContext)
        val authority = testCanonicalBridgeAuthorityOverride ?: sessionRuntimeBridgeAuthority
        if (authority == null || !authority.isBridgeActive()) {
            return doWorkLegacy(sourceAction, forceRecalculate, authority)
        }
        return canonicalRecoveryMutex.withLock {
            doWorkCanonical(sourceAction, forceRecalculate, authority)
        }
    }

    private suspend fun doWorkLegacy(
        sourceAction: String,
        forceRecalculate: Boolean,
        authority: SessionRuntimeBridgeAuthority?
    ): Result {
        var reservationsAttempted = false
        return try {
            upcomingCoordinator?.invalidateAll(com.sysadmindoc.alarmclock.domain.projection.InvalidationReason.SYSTEM_RECOVERY)
            quickAlarmScheduler?.reconcileQuickAlarms(
                entrySource = com.sysadmindoc.alarmclock.domain.ReconcileEntrySource.SYSTEM_RECOVERY
            )
            val batchResult = if (routeAuthority.isOwnerRouteActive()) {
                val admission = alarmScheduler.bootstrapMissingOwnerAuthorities(forceRecalculate = forceRecalculate)
                val replayed = checkNotNull(scheduleAuthorityReconciler).reconcileBootBatch(
                    alarmLookup = alarmRepository?.let { admission.fencing(it) }
                )
                replayed.withAdmissionOutcomes(admission)
                    .also { alarmScheduler.reconstructOwnerFireWatchdogs(it) }
            } else {
                reservationsAttempted = true // Reports its own failures.
                alarmScheduler.rescheduleAllInBatches(
                    forceRecalculate = forceRecalculate,
                    batchSize = RESCHEDULE_BATCH_SIZE
                ).also {
                    Log.i(
                        TAG,
                        "Rescheduled ${it.totalProcessed} enabled alarms after $sourceAction " +
                            "(armed: ${it.armedCount}, blocked: ${it.blockedCount}, failed: ${it.failedCount}, noArm: ${it.noArmCount})"
                    )
                }
            }
            reservationsAttempted = true

            runDirectBootProjectionHook(sourceAction)

            try {
                if (androidx.core.os.UserManagerCompat.isUserUnlocked(applicationContext)) {
                    val deContext = applicationContext.createDeviceProtectedStorageContext()
                    if (DirectBootUnlockReceiver.hasPendingTakeoverRecords(deContext, applicationContext)) {
                        val recoveryRes = DirectBootUnlockReceiver.runUnlockedRecovery(applicationContext)
                        Log.i(TAG, "BootRescheduleWorker executed DirectBoot takeover recovery: $recoveryRes")
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "DirectBoot takeover recovery failed in BootRescheduleWorker", e)
            }

            val reconcileResult = holidayReconcileCoordinator?.reconcile(isMaterialChange = false)

            val wakeConfirmRecoveryResult = alarmRepository?.let { repo ->
                val trigger = recoveryTriggerFor(sourceAction)
                val incidentRepo = runCatching {
                    com.sysadmindoc.alarmclock.data.repository.AlarmIncidentRepository(
                        repo.database.alarmIncidentEventDao(),
                        applicationContext
                    )
                }.getOrNull()
                WakeConfirmOccurrenceStore.recoverPendingEnqueues(
                    context = applicationContext,
                    alarmRepository = repo,
                    trigger = trigger,
                    alarmIncidentRepository = incidentRepo,
                    routeAuthority = routeAuthority
                )
            }

            val canonicalRecoveryOutcome = runCanonicalSnoozeWitnessRecoveryHook(authority)
            if (canonicalRecoveryOutcome is CanonicalSnoozeRecoverySweepOutcome.BlockedByRestoreFence) {
                Log.i(TAG, "Canonical snooze witness recovery blocked by restore fence: ${canonicalRecoveryOutcome.reason}")
            } else if (canonicalRecoveryOutcome is CanonicalSnoozeRecoverySweepOutcome.Completed) {
                if (canonicalRecoveryOutcome.osRegistrationMissingCount > 0 ||
                    canonicalRecoveryOutcome.osPresenceUnknownCount > 0
                ) {
                    Log.w(
                        TAG,
                        "Canonical snooze witness recovery completed with missing=${canonicalRecoveryOutcome.osRegistrationMissingCount}, " +
                            "unknown=${canonicalRecoveryOutcome.osPresenceUnknownCount}, retained=${canonicalRecoveryOutcome.retainedCount}"
                    )
                }
            }
            val canonicalPartialFailures = (canonicalRecoveryOutcome as? CanonicalSnoozeRecoverySweepOutcome.Completed)
                ?.partialFailureCount ?: 0

            val wakeConfirmRetryNeeded = (wakeConfirmRecoveryResult?.refireRetryNeededCount ?: 0) > 0
            val wakeConfirmHardFailed = ((wakeConfirmRecoveryResult?.refireFailedCount ?: 0) > 0 ||
                (wakeConfirmRecoveryResult?.failedCount ?: 0) > 0) && !wakeConfirmRetryNeeded

            if (reconcileResult is com.sysadmindoc.alarmclock.data.repository.HolidayReconcileResult.PendingRetry) {
                if (runAttemptCount < MAX_ATTEMPTS) {
                    Log.w(TAG, "Holiday reconciliation pending; requesting retry (attempt ${runAttemptCount + 1}/$MAX_ATTEMPTS)")
                    Result.retry()
                } else {
                    Log.e(TAG, "Holiday reconciliation exhausted max attempts ($MAX_ATTEMPTS) with pending work; returning failure")
                    Result.failure()
                }
            } else if (routeAuthority.isOwnerRouteActive() && batchResult.blockedCount > 0 && batchResult.failedCount == 0 && canonicalPartialFailures == 0 && !wakeConfirmRetryNeeded) {
                Result.failure()
            } else if (batchResult.failedCount > 0 || canonicalPartialFailures > 0 || wakeConfirmRetryNeeded) {
                if (runAttemptCount < MAX_ATTEMPTS) {
                    Log.w(
                        TAG,
                        "Reschedule/recovery completed with failures (batch=${batchResult.failedCount}, canonicalPartial=$canonicalPartialFailures, " +
                            "wakeConfirmRetry=${wakeConfirmRecoveryResult?.refireRetryNeededCount ?: 0}, " +
                            "wakeConfirmFailed=${wakeConfirmRecoveryResult?.refireFailedCount ?: 0}); requesting retry (attempt ${runAttemptCount + 1}/$MAX_ATTEMPTS)"
                    )
                    Result.retry()
                } else {
                    Log.e(
                        TAG,
                        "Reschedule/recovery exhausted max attempts ($MAX_ATTEMPTS) with failures (batch=${batchResult.failedCount}, canonicalPartial=$canonicalPartialFailures, " +
                            "wakeConfirmRetry=${wakeConfirmRecoveryResult?.refireRetryNeededCount ?: 0}, " +
                            "wakeConfirmFailed=${wakeConfirmRecoveryResult?.refireFailedCount ?: 0}); returning failure"
                    )
                    Result.failure()
                }
            } else if (wakeConfirmHardFailed) {
                Log.e(
                    TAG,
                    "WakeConfirm recovery exhausted retries or failed permanently " +
                        "(refireFailed=${wakeConfirmRecoveryResult?.refireFailedCount ?: 0}, " +
                        "enqueueFailed=${wakeConfirmRecoveryResult?.failedCount ?: 0}); returning failure"
                )
                Result.failure()
            } else {
                upcomingCoordinator?.reconcileAll()
                Result.success()
            }.also { com.sysadmindoc.alarmclock.domain.OwnerRouteAdmission.review(applicationContext, routeAuthority, cutoverAssessor) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Failed to reschedule alarms after $sourceAction", e)
            if (!reservationsAttempted) alarmScheduler.reportRecoveryInterrupted(e)
            if (runAttemptCount < MAX_ATTEMPTS) Result.retry() else Result.failure()
        }.also { if (it == Result.failure()) ReservationAlertNotifier.announce(applicationContext) }
    }

    private suspend fun doWorkCanonical(
        sourceAction: String,
        forceRecalculate: Boolean,
        authority: SessionRuntimeBridgeAuthority
    ): Result {
        val executedSteps = mutableListOf<CanonicalRecoveryStep>()
        fun recordStep(step: CanonicalRecoveryStep) {
            executedSteps.add(step)
            onCanonicalRecoveryStep?.invoke(step)
        }

        return try {
            // Step 1: CE Unlock / DB Compatibility / Restore Gate
            recordStep(CanonicalRecoveryStep.STEP_1_CE_DB_RESTORE_GATE)
            val ceUnlocked = androidx.core.os.UserManagerCompat.isUserUnlocked(applicationContext) &&
                !applicationContext.isDeviceProtectedStorage
            if (!ceUnlocked) {
                Log.w(TAG, "Canonical recovery deferred: CE storage locked for $sourceAction")
                val retryRes = boundedRetryResult()
                lastCanonicalRecoverySummary = CanonicalRecoverySummary(
                    sourceAction = sourceAction,
                    executedSteps = executedSteps.toList(),
                    ceUnlocked = false,
                    dbCompatible = false,
                    blockedByRestoreFence = false,
                    workerResult = retryRes
                )
                return retryRes
            }

            val dbCompat = DatabaseCompatibilityGate.preflight(applicationContext)
            if (dbCompat == DatabaseCompatibilityStatus.INCOMPATIBLE_NEWER_SCHEMA) {
                Log.e(TAG, "Canonical recovery aborted: incompatible newer DB schema")
                val failRes = Result.failure()
                lastCanonicalRecoverySummary = CanonicalRecoverySummary(
                    sourceAction = sourceAction,
                    executedSteps = executedSteps.toList(),
                    ceUnlocked = true,
                    dbCompatible = false,
                    blockedByRestoreFence = false,
                    workerResult = failRes
                )
                return failRes
            }

            var restoreOutcome: RecoveryOutcome? = null
            val diskState = RestoreJournalCoordinator.readVerifiedDiskState(applicationContext)
            if (diskState is JournalDiskState.Verified &&
                diskState.phase == RestoreJournalCoordinator.PHASE_COMMITTED
            ) {
                if (restoreJournalCoordinator == null) {
                    val blockedOutcome = CanonicalSnoozeRecoverySweepOutcome.BlockedByRestoreFence(
                        "RESTORE_COORDINATOR_UNAVAILABLE"
                    )
                    lastCanonicalSnoozeRecoveryOutcome = blockedOutcome
                    onCanonicalSnoozeRecoveryOutcome?.invoke(blockedOutcome)
                    val failRes = boundedRetryResult()
                    lastCanonicalRecoverySummary = CanonicalRecoverySummary(
                        sourceAction = sourceAction,
                        executedSteps = executedSteps.toList(),
                        ceUnlocked = true,
                        dbCompatible = true,
                        blockedByRestoreFence = true,
                        restoreOutcome = null,
                        missingRequiredDependencies = listOf("restoreJournalCoordinator"),
                        snoozeWitnessOutcome = blockedOutcome,
                        isCleanCompletion = false,
                        workerResult = failRes
                    )
                    Log.w(TAG, "Canonical recovery blocked: PHASE_COMMITTED without RestoreJournalCoordinator -> $failRes")
                    return failRes
                }
                val outcome = restoreJournalCoordinator.checkAndRecover()
                restoreOutcome = outcome
                val postRecoveryDiskState = RestoreJournalCoordinator.readVerifiedDiskState(applicationContext)
                if (outcome == RecoveryOutcome.PENDING_RETRY ||
                    postRecoveryDiskState !is JournalDiskState.Absent
                ) {
                    val fenceReason = when {
                        outcome == RecoveryOutcome.PENDING_RETRY -> "RESTORE_COMMITTED_PENDING_RETRY"
                        postRecoveryDiskState is JournalDiskState.InvalidOrBlocked -> "RESTORE_JOURNAL_INVALID_OR_BLOCKED"
                        else -> "RESTORE_GATE_NOT_CLEARED"
                    }
                    val blockedOutcome = CanonicalSnoozeRecoverySweepOutcome.BlockedByRestoreFence(fenceReason)
                    lastCanonicalSnoozeRecoveryOutcome = blockedOutcome
                    onCanonicalSnoozeRecoveryOutcome?.invoke(blockedOutcome)
                    val retryRes = boundedRetryResult()
                    lastCanonicalRecoverySummary = CanonicalRecoverySummary(
                        sourceAction = sourceAction,
                        executedSteps = executedSteps.toList(),
                        ceUnlocked = true,
                        dbCompatible = true,
                        blockedByRestoreFence = postRecoveryDiskState !is JournalDiskState.Absent,
                        restoreOutcome = outcome,
                        snoozeWitnessOutcome = blockedOutcome,
                        isCleanCompletion = false,
                        workerResult = retryRes
                    )
                    Log.w(TAG, "Canonical recovery deferred after PHASE_COMMITTED ($outcome, postDisk=$postRecoveryDiskState) -> $retryRes")
                    return retryRes
                }
            } else if (diskState is JournalDiskState.InvalidOrBlocked) {
                val blockedOutcome = CanonicalSnoozeRecoverySweepOutcome.BlockedByRestoreFence(
                    "RESTORE_JOURNAL_INVALID_OR_BLOCKED"
                )
                lastCanonicalSnoozeRecoveryOutcome = blockedOutcome
                onCanonicalSnoozeRecoveryOutcome?.invoke(blockedOutcome)
                val retryRes = boundedRetryResult()
                lastCanonicalRecoverySummary = CanonicalRecoverySummary(
                    sourceAction = sourceAction,
                    executedSteps = executedSteps.toList(),
                    ceUnlocked = true,
                    dbCompatible = true,
                    blockedByRestoreFence = true,
                    snoozeWitnessOutcome = blockedOutcome,
                    isCleanCompletion = false,
                    workerResult = retryRes
                )
                Log.w(TAG, "Canonical recovery blocked by corrupt/invalid Restore Journal during $sourceAction -> $retryRes")
                return retryRes
            } else if (diskState is JournalDiskState.Verified &&
                diskState.phase == RestoreJournalCoordinator.PHASE_PREPARED
            ) {
                val blockedOutcome = CanonicalSnoozeRecoverySweepOutcome.BlockedByRestoreFence("RESTORE_PREPARED_FENCE")
                lastCanonicalSnoozeRecoveryOutcome = blockedOutcome
                onCanonicalSnoozeRecoveryOutcome?.invoke(blockedOutcome)
                val fenceRes = Result.success()
                lastCanonicalRecoverySummary = CanonicalRecoverySummary(
                    sourceAction = sourceAction,
                    executedSteps = executedSteps.toList(),
                    ceUnlocked = true,
                    dbCompatible = true,
                    blockedByRestoreFence = true,
                    snoozeWitnessOutcome = blockedOutcome,
                    isCleanCompletion = false,
                    workerResult = fenceRes
                )
                Log.i(TAG, "Canonical recovery gated by active Restore Fence during $sourceAction")
                return fenceRes
            }

            // F36/F31 / Phase 4: Verify all required Production Active dependencies BEFORE Steps 2-5
            // produce side effects. Only explicitly marked partial snooze-witness test harnesses
            // bypass full canonical+quick wiring checks.
            val preflightMissingDependencies = buildList {
                if (!allowPartialCanonicalTestHarness) {
                    if (alarmRepository == null) add("alarmRepository")
                    if (alarmSessionRepository == null) add("alarmSessionRepository")
                    if (alarmSessionTransitionEngine == null && testAuthoritativeSessionCasReconciler == null) {
                        add("alarmSessionTransitionEngine")
                    }
                    if (alarmSessionRuntimeBridge == null) add("alarmSessionRuntimeBridge")
                    if (scheduleAuthorityOwnerProvider == null && testAuthoritativeSessionCasReconciler == null) {
                        add("scheduleAuthorityOwnerProvider")
                    }
                    if (quickAlarmScheduler == null) add("quickAlarmScheduler")
                    if (preferencesManager == null) add("preferencesManager")
                }
                if (routeAuthority.isOwnerRouteActive() && directBootNormalProjectorProvider == null) {
                    add("directBootNormalProjectorProvider")
                }
            }
            if (preflightMissingDependencies.isNotEmpty()) {
                val failRes = Result.failure()
                lastCanonicalRecoverySummary = CanonicalRecoverySummary(
                    sourceAction = sourceAction,
                    executedSteps = executedSteps.toList(),
                    ceUnlocked = true,
                    dbCompatible = true,
                    blockedByRestoreFence = false,
                    restoreOutcome = restoreOutcome,
                    missingRequiredDependencies = preflightMissingDependencies,
                    isCleanCompletion = false,
                    workerResult = failRes
                )
                Log.w(
                    TAG,
                    "Canonical recovery aborted before Steps 2-5 side effects due to missing required dependencies: $preflightMissingDependencies"
                )
                return failRes
            }

            // Step 2: DE/CE witness health & authorization
            recordStep(CanonicalRecoveryStep.STEP_2_DE_CE_HEALTH_HANDOFF)
            var deCeHandoffError: String? = null
            var deCeConsumerResult: DirectBootEventConsumerEngine.ConsumerExecutionResult? = null
            var deCeFailed = false
            try {
                val deContext = applicationContext.createDeviceProtectedStorageContext()
                if (DirectBootUnlockReceiver.hasPendingTakeoverRecords(deContext, applicationContext)) {
                    val db = alarmRepository?.database
                    val recoveryRes = if (db != null) {
                        DirectBootUnlockReceiver.runUnlockedRecovery(
                            context = applicationContext,
                            deContext = deContext,
                            ceContext = applicationContext,
                            database = db
                        )
                    } else {
                        DirectBootUnlockReceiver.runUnlockedRecovery(applicationContext)
                    }
                    deCeConsumerResult = recoveryRes
                    if (recoveryRes is DirectBootEventConsumerEngine.ConsumerExecutionResult.Rejected ||
                        recoveryRes is DirectBootEventConsumerEngine.ConsumerExecutionResult.IncompleteRetirement
                    ) {
                        deCeFailed = true
                    }
                    Log.i(TAG, "Canonical Step 2 DE/CE takeover recovery: $recoveryRes")
                } else {
                    val healthError = DirectBootUnlockReceiver.performTargetedDeToCeHandoff(
                        deContext = deContext,
                        ceContext = applicationContext
                    )
                    if (healthError != null) {
                        deCeHandoffError = healthError
                        deCeFailed = true
                        Log.w(TAG, "Canonical Step 2 DE/CE witness health check failed: $healthError")
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                deCeHandoffError = e.message ?: e.javaClass.simpleName
                deCeFailed = true
                Log.w(TAG, "Canonical Step 2 DE/CE witness check threw", e)
            }

            val deCeFailureReason = if (deCeFailed) {
                deCeHandoffError
                    ?: (deCeConsumerResult as? DirectBootEventConsumerEngine.ConsumerExecutionResult.Rejected)?.reason
                    ?: if (deCeConsumerResult is DirectBootEventConsumerEngine.ConsumerExecutionResult.IncompleteRetirement) {
                        "DE_CE_INCOMPLETE_RETIREMENT"
                    } else {
                        "DE_CE_HEALTH_HANDOFF_FAILED"
                    }
            } else {
                null
            }

            // Step 3: KNO-163 Session Recovery (CAS reconcile + R01..R06 witness sweep & R04 terminal cleanup)
            recordStep(CanonicalRecoveryStep.STEP_3_SESSION_RECOVERY)
            var sessionCasSucceeded = 0
            var sessionCasConflicts = 0
            var sessionCasFailed = 0
            var sessionCasQuarantined = 0
            val wakeCheckTimedOutRefireTargets = mutableListOf<Pair<Long, AlarmSessionEntity>>()

            val effectiveCasReconciler = testAuthoritativeSessionCasReconciler ?: run {
                val repo = alarmSessionRepository
                val engine = alarmSessionTransitionEngine
                val db = alarmRepository?.database
                if (repo != null && engine != null && db != null) {
                    AuthoritativeSessionCasReconciler(
                        context = applicationContext,
                        authority = authority,
                        transitionEngine = engine,
                        repository = repo,
                        database = db,
                        scheduleAuthorityOwnerProvider = scheduleAuthorityOwnerProvider,
                        schedulerProvider = { alarmScheduler }
                    )
                } else {
                    null
                }
            }

            val step3Context = if (deCeFailed) {
                AuthoritativeSessionCasReconciler.DeferOsEffectsContext
            } else {
                EmptyCoroutineContext
            }
            val canonicalRecoveryOutcome = withContext(step3Context) {
                val sessionRepo = alarmSessionRepository
                if (effectiveCasReconciler != null && sessionRepo != null) {
                    val nowWall = canonicalWallClockProvider()
                    val nowElapsed = canonicalElapsedRealtimeProvider()
                    val bootCount = canonicalBootCountProvider()
                    val nonCompleted = sessionRepo.getNonCompletedSessionsDesc()
                    for (session in nonCompleted) {
                        val isLocalPiPresent = resolveLocalSnoozePiPresence(session)
                        when (
                            val casRes = effectiveCasReconciler.reconcileSessionCas(
                                sessionId = session.sessionId,
                                nowWallClockMs = nowWall,
                                nowElapsedRealtimeMs = nowElapsed,
                                currentBootCount = bootCount,
                                isLocalPiPresent = isLocalPiPresent
                            )
                        ) {
                            is ReconcileCasResult.CasSuccess -> {
                                sessionCasSucceeded++
                                if (session.sessionState == AlarmSessionState.WAKE_CHECK_ACTIVE.name &&
                                    casRes.updatedSession.sessionState == AlarmSessionState.FIRING.name &&
                                    casRes.postCommitIntent is PostCommitIntent.ReTriggerAlarmSound
                                ) {
                                    wakeCheckTimedOutRefireTargets.add(session.sessionVersion to casRes.updatedSession)
                                }
                            }
                            is ReconcileCasResult.CasConflict -> sessionCasConflicts++
                            is ReconcileCasResult.CasFailed -> sessionCasFailed++
                            is ReconcileCasResult.NoCasExecuted -> {
                                if (casRes.classification is PureSessionReconcileClassification.Quarantine) {
                                    sessionCasQuarantined++
                                }
                            }
                            is ReconcileCasResult.BridgeInactive -> Unit
                        }
                        val latestSession = sessionRepo.getSessionById(session.sessionId)
                        if (latestSession != null && latestSession.sessionState == AlarmSessionState.WAKE_CHECK_WAITING.name) {
                            when (
                                val waitOutcome = WakeConfirmWorker.enqueueCanonicalWakeCheckWait(
                                    context = applicationContext,
                                    session = latestSession,
                                    nowWallMs = nowWall
                                )
                            ) {
                                is WakeConfirmWorker.CanonicalEnqueueOutcome.Enqueued,
                                is WakeConfirmWorker.CanonicalEnqueueOutcome.RecoveryRegistered -> {
                                    sessionCasSucceeded++
                                }
                                is WakeConfirmWorker.CanonicalEnqueueOutcome.Failed -> {
                                    if (waitOutcome.isTransient) {
                                        sessionCasFailed++
                                    } else {
                                        sessionCasQuarantined++
                                    }
                                }
                                is WakeConfirmWorker.CanonicalEnqueueOutcome.Blocked -> {
                                    sessionCasFailed++
                                }
                            }
                        } else if (latestSession != null && latestSession.sessionState == AlarmSessionState.WAKE_CHECK_ACTIVE.name) {
                            val remainingDelayMs = if (bootCount > 0L &&
                                latestSession.wakeCheckBootCount == bootCount &&
                                latestSession.wakeCheckDeadlineElapsedMs > 0L &&
                                nowElapsed >= 0L
                            ) {
                                (latestSession.wakeCheckDeadlineElapsedMs - nowElapsed).coerceAtLeast(0L)
                            } else {
                                (latestSession.wakeCheckDeadlineEpochMs - nowWall).coerceAtLeast(0L)
                            }
                            when (
                                val timeoutOutcome = WakeConfirmWorker.enqueueCanonicalWakeCheckTimeout(
                                    context = applicationContext,
                                    session = latestSession,
                                    nowWallMs = nowWall,
                                    remainingDelayMs = remainingDelayMs
                                )
                            ) {
                                is WakeConfirmWorker.CanonicalEnqueueOutcome.Enqueued,
                                is WakeConfirmWorker.CanonicalEnqueueOutcome.RecoveryRegistered -> {
                                    sessionCasSucceeded++
                                }
                                is WakeConfirmWorker.CanonicalEnqueueOutcome.Failed -> {
                                    if (timeoutOutcome.isTransient) {
                                        sessionCasFailed++
                                    } else {
                                        sessionCasQuarantined++
                                    }
                                }
                                is WakeConfirmWorker.CanonicalEnqueueOutcome.Blocked -> {
                                    sessionCasFailed++
                                }
                            }
                        }
                    }
                }

                runCanonicalSnoozeWitnessRecoveryHook(authority)
            }
            val sessionRepo = alarmSessionRepository
            if (canonicalRecoveryOutcome is CanonicalSnoozeRecoverySweepOutcome.BlockedByRestoreFence) {
                val currentDiskState = RestoreJournalCoordinator.readVerifiedDiskState(applicationContext)
                val fenceRes = if (currentDiskState is JournalDiskState.InvalidOrBlocked) {
                    boundedRetryResult()
                } else {
                    Result.success()
                }
                lastCanonicalRecoverySummary = CanonicalRecoverySummary(
                    sourceAction = sourceAction,
                    executedSteps = executedSteps.toList(),
                    ceUnlocked = true,
                    dbCompatible = true,
                    blockedByRestoreFence = true,
                    restoreOutcome = restoreOutcome,
                    deCeHandoffError = deCeHandoffError,
                    deCeConsumerResult = deCeConsumerResult,
                    sessionCasSucceededCount = sessionCasSucceeded,
                    sessionCasConflictCount = sessionCasConflicts,
                    sessionCasFailedCount = sessionCasFailed,
                    sessionCasQuarantinedCount = sessionCasQuarantined,
                    snoozeWitnessOutcome = canonicalRecoveryOutcome,
                    isCleanCompletion = false,
                    workerResult = fenceRes
                )
                return fenceRes
            }

            val canonicalPartialFailures = (canonicalRecoveryOutcome as? CanonicalSnoozeRecoverySweepOutcome.Completed)
                ?.partialFailureCount ?: 0

            if (!deCeFailed &&
                !com.sysadmindoc.alarmclock.directboot.outputauthority.SharedOutputAuthorityGate
                    .getInstance(applicationContext).isEnabled
            ) {
                sweepCompletedUnlockedLegacyClaims(
                    sessionRepo = sessionRepo,
                    nowWallClockMs = canonicalWallClockProvider()
                )
            }

            // Step 4: KNO-164 LIFO Ownership election
            recordStep(CanonicalRecoveryStep.STEP_4_LIFO_OWNERSHIP)
            val lifoElectionResult = alarmSessionRuntimeBridge?.electForegroundOwner(
                nowWallClockMs = canonicalWallClockProvider(),
                elapsedRealtimeMs = canonicalElapsedRealtimeProvider(),
                bootCount = canonicalBootCountProvider(),
                externalOutputUnknownReason = testExternalOutputUnknownReasonProvider() ?: deCeFailureReason,
                resumePausedChallenge = false
            )

            // Step 5: Normal / Quick recovery & OS Projection
            recordStep(CanonicalRecoveryStep.STEP_5_NORMAL_QUICK_PROJECTION)
            val deCeDependentEffectsBlocked = deCeFailed
            upcomingCoordinator?.invalidateAll(com.sysadmindoc.alarmclock.domain.projection.InvalidationReason.SYSTEM_RECOVERY)

            var quickReport: QuickReconcileReport? = null
            var quickBoundedLateAdmittedCount = 0
            var quickDuplicateSuppressedCount = 0
            var quickBoundedLateFailedCount = 0
            var quickDeRecordsRetiredCount = 0
            var quickBoundedLateOutputScheduledCount = 0
            var quickBoundedLateOutputSuppressedCount = 0
            var needLifoReElection = false
            val batchResult: ScheduleOutcome.BatchResult?
            val projectionOutcome: AlarmScheduler.DirectBootProjectionHookOutcome?

            if (deCeDependentEffectsBlocked) {
                Log.w(
                    TAG,
                    "Deferring OS registrations/cancellations, Quick reconcile/deletion/admission, DirectBoot projection, and WakeConfirm recovery during $sourceAction: DE/CE witness health failed ($deCeFailureReason)"
                )
                lastDirectBootReconcileResult = null
                batchResult = null
                projectionOutcome = null
            } else {
                val nowWallStep5 = canonicalWallClockProvider()
                val nowElapsedStep5 = canonicalElapsedRealtimeProvider()
                val bootCountStep5 = canonicalBootCountProvider()
                val deContext = applicationContext.createDeviceProtectedStorageContext()
                val db = alarmRepository?.database
                val blockedQuickIds = mutableSetOf<Long>()
                val preSettledQuickKeys = mutableSetOf<Pair<Long, Long>>()
                var deLedgerUnhealthy = false

                val quickDeLedgerState = com.sysadmindoc.alarmclock.directboot.DirectBootDeliveryLedger
                    .readUnacknowledgedRecords(deContext)
                when (quickDeLedgerState) {
                    is com.sysadmindoc.alarmclock.directboot.LedgerStorageState.Corrupt -> {
                        Log.w(TAG, "DE DeliveryLedger became corrupt before Quick handoff: ${quickDeLedgerState.reason}")
                        quickBoundedLateFailedCount++
                        deLedgerUnhealthy = true
                    }
                    is com.sysadmindoc.alarmclock.directboot.LedgerStorageState.UnsupportedSchema -> {
                        Log.w(TAG, "DE DeliveryLedger unsupported schema before Quick handoff: ${quickDeLedgerState.foundVersion}")
                        quickBoundedLateFailedCount++
                        deLedgerUnhealthy = true
                    }
                    is com.sysadmindoc.alarmclock.directboot.LedgerStorageState.Absent,
                    is com.sysadmindoc.alarmclock.directboot.LedgerStorageState.ValidEmpty,
                    is com.sysadmindoc.alarmclock.directboot.LedgerStorageState.ValidWithRecords -> Unit
                }

                // F36: Authorize per-record DE/CE evidence BEFORE Quick OS future arming or expired deletion.
                if (!deLedgerUnhealthy && db != null) {
                    val pendingQuicks = alarmRepository.getPendingQuickAlarms()
                    for (q in pendingQuicks) {
                        if (!q.isQuickAlarm || q.quickTriggerEpochMs <= 0L) continue
                        when (
                            val settleRes = withContext(kotlinx.coroutines.Dispatchers.IO) {
                                DirectBootUnlockReceiver.settleQuickDeliveryWitnessWithRoomReceipt(
                                    deContext = deContext,
                                    database = db,
                                    alarmId = q.id,
                                    triggerTime = q.quickTriggerEpochMs,
                                    nowWallClockMs = nowWallStep5
                                )
                            }
                        ) {
                            is DirectBootUnlockReceiver.QuickDeWitnessSettlementResult.Settled -> {
                                if (settleRes.deRecordRetired) quickDeRecordsRetiredCount++
                                preSettledQuickKeys.add(q.id to q.quickTriggerEpochMs)
                            }
                            is DirectBootUnlockReceiver.QuickDeWitnessSettlementResult.BlockedFailClosed -> {
                                Log.w(
                                    TAG,
                                    "Pre-reconcile DE/CE witness check failed for Quick ${q.id}; excluding from OS arm/delete: ${settleRes.reason}"
                                )
                                blockedQuickIds.add(q.id)
                                quickBoundedLateFailedCount++
                            }
                            is DirectBootUnlockReceiver.QuickDeWitnessSettlementResult.NoMatchingWitness -> Unit
                        }

                        val claimOutputStatus = com.sysadmindoc.alarmclock.directboot.DirectBootLegacyClaimStore
                            .inspectQuickClaimOutputStatus(deContext, q.id, q.quickTriggerEpochMs)
                        if (claimOutputStatus == com.sysadmindoc.alarmclock.directboot.QuickClaimOutputStatus.UNCERTAIN_OR_CORRUPT) {
                            Log.w(
                                TAG,
                                "Pre-reconcile LegacyClaimStore state unverifiable for Quick ${q.id}; excluding from OS arm/delete"
                            )
                            blockedQuickIds.add(q.id)
                            quickBoundedLateFailedCount++
                        }

                        if (q.id !in blockedQuickIds && q.isEnabled) {
                            val isSameBoot = q.quickBootCount > 0L &&
                                q.quickBootCount == bootCountStep5 &&
                                q.quickRelativeElapsedMs > 0L
                            val isFuture = if (isSameBoot) {
                                q.quickRelativeElapsedMs > nowElapsedStep5
                            } else {
                                q.quickTriggerEpochMs > nowWallStep5
                            }
                            if (isFuture && (
                                    (q.id to q.quickTriggerEpochMs) in preSettledQuickKeys ||
                                        hasQuickCeDeliveryOrSessionWitness(db, q) ||
                                        claimOutputStatus == com.sysadmindoc.alarmclock.directboot.QuickClaimOutputStatus.OUTPUT_OBSERVED_OR_CONSUMED
                                    )
                            ) {
                                // Already delivered or output-observed: exclude from OS future arming and clean up!
                                blockedQuickIds.add(q.id)
                                if (verifyAndCleanupQuick(q.id, q.quickTriggerEpochMs)) {
                                    quickDuplicateSuppressedCount++
                                } else {
                                    quickBoundedLateFailedCount++
                                }
                            }
                        }
                    }

                    if (quickDeLedgerState is com.sysadmindoc.alarmclock.directboot.LedgerStorageState.ValidWithRecords) {
                        for (deRec in quickDeLedgerState.records) {
                            if (deRec.kind == com.sysadmindoc.alarmclock.directboot.DirectBootDeliveryRecord.KIND_QUICK &&
                                deRec.generation == 0 &&
                                deRec.instanceToken.isEmpty() &&
                                deRec.provenance != com.sysadmindoc.alarmclock.directboot.DirectBootDeliveryRecord.PROVENANCE_LEGACY_DELIVERY &&
                                pendingQuicks.none { it.isQuickAlarm && it.id == deRec.alarmId && it.quickTriggerEpochMs == deRec.triggerTime }
                            ) {
                                when (
                                    val settleRes = withContext(kotlinx.coroutines.Dispatchers.IO) {
                                        DirectBootUnlockReceiver.settleQuickDeliveryWitnessWithRoomReceipt(
                                            deContext = deContext,
                                            database = db,
                                            alarmId = deRec.alarmId,
                                            triggerTime = deRec.triggerTime,
                                            nowWallClockMs = nowWallStep5
                                        )
                                    }
                                ) {
                                    is DirectBootUnlockReceiver.QuickDeWitnessSettlementResult.Settled -> {
                                        if (settleRes.deRecordRetired) quickDeRecordsRetiredCount++
                                    }
                                    is DirectBootUnlockReceiver.QuickDeWitnessSettlementResult.BlockedFailClosed -> {
                                        Log.w(TAG, "Failed settling dangling Quick DE witness for alarm ${deRec.alarmId}: ${settleRes.reason}")
                                        quickBoundedLateFailedCount++
                                    }
                                    is DirectBootUnlockReceiver.QuickDeWitnessSettlementResult.NoMatchingWitness -> Unit
                                }
                            }
                        }
                    }
                }

                if (!deLedgerUnhealthy) {
                    quickReport = quickAlarmScheduler?.let { scheduler ->
                        withContext(
                            QuickAlarmScheduler.CanonicalQuickLifecycleContext +
                                QuickAlarmScheduler.AuthorizedQuickExclusionContext(blockedQuickIds.toSet())
                        ) {
                            scheduler.reconcileQuickAlarms(
                                entrySource = com.sysadmindoc.alarmclock.domain.ReconcileEntrySource.SYSTEM_RECOVERY,
                                nowEpochMs = nowWallStep5,
                                nowElapsedMs = nowElapsedStep5
                            )
                        }
                    }
                }

                if (!deLedgerUnhealthy && db != null) {
                    quickBoundedLateFailedCount += reconcileCompletedQuickBoundedLateRecords(nowWallStep5)
                }

                if (!deLedgerUnhealthy && quickReport != null && db != null && alarmSessionRuntimeBridge != null) {
                    for (quickAlarm in quickReport.boundedLateRecoveries) {
                        if (quickAlarm.id in blockedQuickIds) continue
                        when (
                            processBoundedLateQuickRecovery(
                                sourceAction = sourceAction,
                                deContext = deContext,
                                db = db,
                                quickAlarm = quickAlarm,
                                alreadySettledDe = (quickAlarm.id to quickAlarm.quickTriggerEpochMs) in preSettledQuickKeys,
                                nowWallClockMs = nowWallStep5,
                                nowElapsedRealtimeMs = nowElapsedStep5,
                                bootCount = bootCountStep5
                            )
                        ) {
                            QuickBoundedLateOutcome.ADMITTED -> {
                                quickBoundedLateAdmittedCount++
                                needLifoReElection = true
                            }
                            QuickBoundedLateOutcome.ADMITTED_CLEANUP_FAILED -> {
                                quickBoundedLateAdmittedCount++
                                quickBoundedLateFailedCount++
                                needLifoReElection = true
                            }
                            QuickBoundedLateOutcome.DUPLICATE_SUPPRESSED_DE_RETIRED -> {
                                quickDuplicateSuppressedCount++
                                quickDeRecordsRetiredCount++
                            }
                            QuickBoundedLateOutcome.DE_RETIRED_CLEANUP_FAILED -> {
                                quickDeRecordsRetiredCount++
                                quickBoundedLateFailedCount++
                            }
                            QuickBoundedLateOutcome.DUPLICATE_SUPPRESSED -> {
                                quickDuplicateSuppressedCount++
                            }
                            QuickBoundedLateOutcome.FAILED -> {
                                quickBoundedLateFailedCount++
                            }
                        }
                    }
                }

                batchResult = if (routeAuthority.isOwnerRouteActive()) {
                    val admission = alarmScheduler.bootstrapMissingOwnerAuthorities(forceRecalculate = forceRecalculate)
                    val replayed = checkNotNull(scheduleAuthorityReconciler).reconcileBootBatch(
                        alarmLookup = alarmRepository?.let { admission.fencing(it) }
                    )
                    replayed.withAdmissionOutcomes(admission)
                        .also { alarmScheduler.reconstructOwnerFireWatchdogs(it) }
                } else {
                    alarmScheduler.rescheduleAllInBatches(
                        forceRecalculate = forceRecalculate,
                        batchSize = RESCHEDULE_BATCH_SIZE
                    ).also {
                        Log.i(
                            TAG,
                            "Rescheduled ${it.totalProcessed} enabled alarms after $sourceAction " +
                                "(armed: ${it.armedCount}, blocked: ${it.blockedCount}, failed: ${it.failedCount}, noArm: ${it.noArmCount})"
                        )
                    }
                }

                projectionOutcome = runDirectBootProjectionHook(sourceAction)
                if (alarmRepository != null) {
                    WakeConfirmOccurrenceStore.recoverPendingEnqueues(
                        context = applicationContext,
                        alarmRepository = alarmRepository,
                        trigger = recoveryTriggerFor(sourceAction),
                        routeAuthority = routeAuthority
                    )
                }
            }

            val effectiveLifoElectionResult = if (needLifoReElection && !deCeDependentEffectsBlocked) {
                alarmSessionRuntimeBridge?.electForegroundOwner(
                    nowWallClockMs = canonicalWallClockProvider(),
                    elapsedRealtimeMs = canonicalElapsedRealtimeProvider(),
                    bootCount = canonicalBootCountProvider(),
                    externalOutputUnknownReason = testExternalOutputUnknownReasonProvider() ?: deCeFailureReason,
                    resumePausedChallenge = false
                ) ?: lifoElectionResult
            } else {
                lifoElectionResult
            }

            if (!deCeDependentEffectsBlocked && wakeCheckTimedOutRefireTargets.isNotEmpty()) {
                val refireNowWall = canonicalWallClockProvider()
                val refireNowElapsed = canonicalElapsedRealtimeProvider()
                val refireBootCount = canonicalBootCountProvider()
                val showAlarmClockIcon = preferencesManager?.getCurrentSettings()?.showAlarmClockIcon ?: false
                for ((preCasVersion, refiredSession) in wakeCheckTimedOutRefireTargets) {
                    WakeConfirmWorker.cancelCanonicalPrompt(applicationContext, refiredSession.sessionId, preCasVersion)
                    AlarmService.clearExternalCanonicalEnvelopeIfMatching(refiredSession.sessionId)
                    if (effectiveLifoElectionResult is LifoForegroundElectionResult.ForegroundOwner &&
                        effectiveLifoElectionResult.isRingingEligible &&
                        effectiveLifoElectionResult.session.sessionId == refiredSession.sessionId &&
                        effectiveLifoElectionResult.session.sessionVersion == refiredSession.sessionVersion &&
                        alarmSessionRuntimeBridge?.verifyCanonicalForegroundOwnerStillCurrent(
                            expectedSessionId = refiredSession.sessionId,
                            expectedLease = effectiveLifoElectionResult.ownerLease
                        ) == true
                    ) {
                        if (!AlarmScheduler.canScheduleExactAlarms(applicationContext)) {
                            terminateWakeCheckRefireRecoveryFailure(
                                bridge = alarmSessionRuntimeBridge,
                                session = refiredSession,
                                reason = "WAKE_CHECK_REFIRE_EXACT_ALARM_PERMISSION_DENIED",
                                nowWallMs = refireNowWall,
                                elapsedMs = refireNowElapsed,
                                bootCount = refireBootCount
                            )
                            recordWakeCheckRefireIncidentBestEffort(
                                session = refiredSession,
                                nowWallMs = refireNowWall,
                                type = AlarmIncidentEvent.TYPE_WAKE_CONFIRM,
                                status = AlarmIncidentEvent.STATUS_FAILED,
                                reasonCode = "WAKE_CHECK_REFIRE_EXACT_ALARM_PERMISSION_DENIED"
                            )
                            sessionCasQuarantined++
                        } else {
                            try {
                                val scheduled = AlarmScheduler.scheduleWakeCheckRefireExactAlarm(
                                    context = applicationContext,
                                    session = refiredSession,
                                    triggerAtMs = refireNowWall,
                                    showAlarmClockIcon = showAlarmClockIcon
                                )
                                if (!scheduled) {
                                    terminateWakeCheckRefireRecoveryFailure(
                                        bridge = alarmSessionRuntimeBridge,
                                        session = refiredSession,
                                        reason = "WAKE_CHECK_REFIRE_EXACT_ALARM_UNAVAILABLE",
                                        nowWallMs = refireNowWall,
                                        elapsedMs = refireNowElapsed,
                                        bootCount = refireBootCount
                                    )
                                    recordWakeCheckRefireIncidentBestEffort(
                                        session = refiredSession,
                                        nowWallMs = refireNowWall,
                                        type = AlarmIncidentEvent.TYPE_WAKE_CONFIRM,
                                        status = AlarmIncidentEvent.STATUS_FAILED,
                                        reasonCode = "WAKE_CHECK_REFIRE_EXACT_ALARM_UNAVAILABLE"
                                    )
                                    sessionCasQuarantined++
                                } else {
                                    recordWakeCheckRefireIncidentBestEffort(
                                        session = refiredSession,
                                        nowWallMs = refireNowWall,
                                        type = AlarmIncidentEvent.TYPE_SCHEDULE,
                                        status = AlarmIncidentEvent.STATUS_SUCCEEDED,
                                        reasonCode = if (showAlarmClockIcon) {
                                            "WAKE_CHECK_REFIRE_SET_ALARM_CLOCK"
                                        } else {
                                            "WAKE_CHECK_REFIRE_SET_EXACT_ALLOW_WHILE_IDLE"
                                        }
                                    )
                                }
                            } catch (se: SecurityException) {
                                terminateWakeCheckRefireRecoveryFailure(
                                    bridge = alarmSessionRuntimeBridge,
                                    session = refiredSession,
                                    reason = "WAKE_CHECK_REFIRE_OS_SECURITY_EXCEPTION",
                                    nowWallMs = refireNowWall,
                                    elapsedMs = refireNowElapsed,
                                    bootCount = refireBootCount
                                )
                                recordWakeCheckRefireIncidentBestEffort(
                                    session = refiredSession,
                                    nowWallMs = refireNowWall,
                                    type = AlarmIncidentEvent.TYPE_WAKE_CONFIRM,
                                    status = AlarmIncidentEvent.STATUS_FAILED,
                                    reasonCode = "WAKE_CHECK_REFIRE_OS_SECURITY_EXCEPTION"
                                )
                                sessionCasQuarantined++
                            } catch (e: Exception) {
                                recordWakeCheckRefireIncidentBestEffort(
                                    session = refiredSession,
                                    nowWallMs = refireNowWall,
                                    type = AlarmIncidentEvent.TYPE_WAKE_CONFIRM,
                                    status = AlarmIncidentEvent.STATUS_FAILED,
                                    reasonCode = "WAKE_CHECK_REFIRE_OS_SCHEDULE_FAILED_${e.javaClass.simpleName}"
                                )
                                sessionCasFailed++
                            }
                        }
                    }
                }
            }

            if (!deCeDependentEffectsBlocked &&
                testExternalOutputUnknownReasonProvider() == null &&
                effectiveLifoElectionResult is LifoForegroundElectionResult.ForegroundOwner &&
                effectiveLifoElectionResult.isRingingEligible &&
                effectiveLifoElectionResult.session.originKind.equals(Alarm.KIND_QUICK, ignoreCase = true)
            ) {
                when (
                    dispatchBoundedLateQuickOutputIfElected(
                        sourceAction = sourceAction,
                        elected = effectiveLifoElectionResult
                    )
                ) {
                    QuickOutputDispatchOutcome.SCHEDULED -> quickBoundedLateOutputScheduledCount++
                    QuickOutputDispatchOutcome.SUPPRESSED_ALREADY_HANDLED -> quickBoundedLateOutputSuppressedCount++
                    QuickOutputDispatchOutcome.SKIPPED_NO_PENDING_STORE -> Unit
                    QuickOutputDispatchOutcome.FAILED_RETRYABLE -> quickBoundedLateFailedCount++
                    QuickOutputDispatchOutcome.FAILED_TERMINAL_QUARANTINE -> sessionCasQuarantined++
                }
            }

            val reconcileResult = holidayReconcileCoordinator?.reconcile(isMaterialChange = false)

            // Step 6: Outcome aggregation & bounded retry
            recordStep(CanonicalRecoveryStep.STEP_6_OUTCOME_AGGREGATION)
            val missingRequiredDependencies = buildList {
                if (!allowPartialCanonicalTestHarness) {
                    if (alarmRepository == null) add("alarmRepository")
                    if (alarmSessionRepository == null) add("alarmSessionRepository")
                    if (alarmSessionTransitionEngine == null && testAuthoritativeSessionCasReconciler == null) {
                        add("alarmSessionTransitionEngine")
                    }
                    if (alarmSessionRuntimeBridge == null) add("alarmSessionRuntimeBridge")
                    if (scheduleAuthorityOwnerProvider == null && testAuthoritativeSessionCasReconciler == null) {
                        add("scheduleAuthorityOwnerProvider")
                    }
                    if (quickAlarmScheduler == null) add("quickAlarmScheduler")
                    if (preferencesManager == null) add("preferencesManager")
                }
                if (routeAuthority.isOwnerRouteActive() &&
                    !deCeDependentEffectsBlocked &&
                    projectionOutcome is AlarmScheduler.DirectBootProjectionHookOutcome.ProjectorUnavailable
                ) {
                    add("directBootNormalProjectorProvider")
                }
            }
            val hasFullCanonicalGraph = effectiveCasReconciler != null &&
                sessionRepo != null &&
                alarmSessionRuntimeBridge != null
            val witnessCorruptCount = (canonicalRecoveryOutcome as? CanonicalSnoozeRecoverySweepOutcome.Completed)
                ?.rejectedOrCorruptCount ?: 0
            val hasQuarantine = hasFullCanonicalGraph && (
                sessionCasQuarantined > 0 ||
                    witnessCorruptCount > 0 ||
                    effectiveLifoElectionResult is LifoForegroundElectionResult.BlockedByUnknownOrQuarantine
                )

            val lifoConflict = effectiveLifoElectionResult is LifoForegroundElectionResult.BlockedByUnknownOrQuarantine &&
                (effectiveLifoElectionResult.reason == "EXPIRED_SESSION_TERMINATION_CONFLICT" ||
                    effectiveLifoElectionResult.reason.startsWith("STALE_ELECTION_"))
            val quickFailed = quickReport?.failedAlarms?.isNotEmpty() == true || quickBoundedLateFailedCount > 0
            val batchFailedCount = batchResult?.failedCount ?: 0
            val ownerBlocked = routeAuthority.isOwnerRouteActive() && (batchResult?.blockedCount ?: 0) > 0
            val projectionFailed = projectionOutcome is AlarmScheduler.DirectBootProjectionHookOutcome.Failed
            val projectionBlocked = projectionOutcome is AlarmScheduler.DirectBootProjectionHookOutcome.Blocked
            val holidayPending = reconcileResult is com.sysadmindoc.alarmclock.data.repository.HolidayReconcileResult.PendingRetry

            val hasRetryableFailure = deCeFailed ||
                sessionCasFailed > 0 ||
                sessionCasConflicts > 0 ||
                canonicalPartialFailures > 0 ||
                lifoConflict ||
                quickFailed ||
                batchFailedCount > 0 ||
                projectionFailed ||
                holidayPending

            val isCleanCompletion = !hasRetryableFailure && !ownerBlocked &&
                missingRequiredDependencies.isEmpty() &&
                !hasQuarantine &&
                !projectionBlocked &&
                !deCeDependentEffectsBlocked

            val finalResult = if (hasRetryableFailure) {
                boundedRetryResult().also { res ->
                    Log.w(
                        TAG,
                        "Canonical recovery aggregated failures for $sourceAction " +
                            "(deCe=$deCeFailed, casFail=$sessionCasFailed, casConflict=$sessionCasConflicts, " +
                            "witnessPartial=$canonicalPartialFailures, lifoConflict=$lifoConflict, quickFailed=$quickFailed, " +
                            "batchFailed=$batchFailedCount, projectionFailed=$projectionFailed, holidayPending=$holidayPending) -> $res"
                    )
                }
            } else if (ownerBlocked || missingRequiredDependencies.isNotEmpty() || hasQuarantine || projectionBlocked) {
                Log.w(
                    TAG,
                    "Canonical recovery non-clean fail-closed for $sourceAction " +
                        "(missingDeps=$missingRequiredDependencies, hasQuarantine=$hasQuarantine, " +
                        "projectionBlocked=$projectionBlocked) -> Result.failure()"
                )
                Result.failure()
            } else {
                upcomingCoordinator?.reconcileAll()
                Result.success()
            }

            lastCanonicalRecoverySummary = CanonicalRecoverySummary(
                sourceAction = sourceAction,
                executedSteps = executedSteps.toList(),
                ceUnlocked = true,
                dbCompatible = true,
                blockedByRestoreFence = false,
                restoreOutcome = restoreOutcome,
                missingRequiredDependencies = missingRequiredDependencies,
                deCeHandoffError = deCeHandoffError,
                deCeConsumerResult = deCeConsumerResult,
                deCeDependentEffectsBlocked = deCeDependentEffectsBlocked,
                sessionCasSucceededCount = sessionCasSucceeded,
                sessionCasConflictCount = sessionCasConflicts,
                sessionCasFailedCount = sessionCasFailed,
                sessionCasQuarantinedCount = sessionCasQuarantined,
                snoozeWitnessOutcome = canonicalRecoveryOutcome,
                lifoElectionResult = effectiveLifoElectionResult,
                quickReport = quickReport,
                batchResult = batchResult,
                projectionOutcome = projectionOutcome,
                holidayResult = reconcileResult,
                isCleanCompletion = isCleanCompletion,
                workerResult = finalResult,
                quickBoundedLateEligibleCount = quickReport?.boundedLateRecoveries?.size ?: 0,
                quickBoundedLateAdmittedCount = quickBoundedLateAdmittedCount,
                quickDuplicateSuppressedCount = quickDuplicateSuppressedCount,
                quickBoundedLateFailedCount = quickBoundedLateFailedCount,
                quickDeRecordsRetiredCount = quickDeRecordsRetiredCount,
                quickBoundedLateOutputScheduledCount = quickBoundedLateOutputScheduledCount,
                quickBoundedLateOutputSuppressedCount = quickBoundedLateOutputSuppressedCount
            )
            finalResult
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Canonical recovery failed after $sourceAction", e)
            val errRes = boundedRetryResult()
            lastCanonicalRecoverySummary = CanonicalRecoverySummary(
                sourceAction = sourceAction,
                executedSteps = executedSteps.toList(),
                ceUnlocked = true,
                dbCompatible = true,
                blockedByRestoreFence = false,
                isCleanCompletion = false,
                workerResult = errRes,
                unexpectedError = "${e.javaClass.name}: ${e.message}\n${e.stackTraceToString().take(800)}"
            )
            errRes
        }
    }

    private enum class QuickBoundedLateOutcome {
        ADMITTED,
        ADMITTED_CLEANUP_FAILED,
        DUPLICATE_SUPPRESSED_DE_RETIRED,
        DE_RETIRED_CLEANUP_FAILED,
        DUPLICATE_SUPPRESSED,
        FAILED
    }

    private suspend fun hasQuickCeDeliveryOrSessionWitness(
        db: com.sysadmindoc.alarmclock.data.local.AlarmDatabase,
        quickAlarm: com.sysadmindoc.alarmclock.data.model.Alarm
    ): Boolean {
        val triggerEpoch = quickAlarm.quickTriggerEpochMs
        val currentRestoreEpoch = db.scheduleAuthorityDao().getMetaById(1)?.restoreEpoch
        val receiptDao = db.directBootOccurrenceReceiptDao()
        val hasQuickReceipt = withContext(kotlinx.coroutines.Dispatchers.IO) {
            receiptDao.findByAlarmId(quickAlarm.id)
        }.any {
            com.sysadmindoc.alarmclock.data.local.entity.DirectBootOccurrenceReceipt
                .matchesQuickReceiptForEpoch(it, quickAlarm.id, triggerEpoch, currentRestoreEpoch)
        }

        val occKey = com.sysadmindoc.alarmclock.data.model.AlarmOccurrenceId.fromAlarm(quickAlarm, triggerEpoch).key
        val admissionKey = "admission_${quickAlarm.id}_$occKey"
        val hasTombstone = alarmSessionRepository?.getTombstoneByAdmissionKey(admissionKey) != null
        val hasExistingSession = alarmSessionRepository?.getNonCompletedSessionsDesc()
            ?.any { it.alarmId == quickAlarm.id && it.occurrenceKey == occKey } == true

        return hasQuickReceipt || hasTombstone || hasExistingSession
    }

    private suspend fun verifyAndCleanupQuick(
        alarmId: Long,
        expectedTriggerEpochMs: Long
    ): Boolean {
        val scheduler = quickAlarmScheduler ?: return false
        return scheduler.cleanupQuickIfIdentityMatches(alarmId, expectedTriggerEpochMs)
    }

    private suspend fun resolveCommittedSettingsForQuickAdmission(): AppSettings? {
        val prefs = preferencesManager ?: return null
        val loadedSettings = try {
            withTimeoutOrNull(settingsLoadTimeoutMs.milliseconds) {
                prefs.getCurrentSettings()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Failed loading committed AppSettings for Quick admission", e)
            return null
        }
        if (loadedSettings == null || !prefs.isSettingsLoaded || prefs.hasSettingsReadError) {
            Log.w(
                TAG,
                "Deferring Quick admission: settings uncommitted/unhealthy " +
                    "(loadedNull=${loadedSettings == null}, isSettingsLoaded=${prefs.isSettingsLoaded}, " +
                    "hasReadError=${prefs.hasSettingsReadError})"
            )
            return null
        }
        return loadedSettings
    }

    private enum class QuickOutputDispatchOutcome {
        SCHEDULED,
        SUPPRESSED_ALREADY_HANDLED,
        SKIPPED_NO_PENDING_STORE,
        FAILED_RETRYABLE,
        FAILED_TERMINAL_QUARANTINE
    }

    private suspend fun dispatchBoundedLateQuickOutputIfElected(
        sourceAction: String,
        elected: LifoForegroundElectionResult.ForegroundOwner
    ): QuickOutputDispatchOutcome {
        val session = elected.session
        val triggerEpoch = session.canonicalBaseTriggerMs
        val fireId = session.fireId
        val bridge = alarmSessionRuntimeBridge ?: return QuickOutputDispatchOutcome.FAILED_RETRYABLE
        val db = alarmRepository?.database ?: return QuickOutputDispatchOutcome.FAILED_RETRYABLE
        if (session.sessionVersion <= 0L || triggerEpoch <= 0L || fireId.isBlank()) {
            return QuickOutputDispatchOutcome.SKIPPED_NO_PENDING_STORE
        }

        val outNowWall = canonicalWallClockProvider()
        val outNowElapsed = canonicalElapsedRealtimeProvider()
        val outBootCount = canonicalBootCountProvider()
        val (storeState, storeRecord) = QuickBoundedLateOutputStore.findMatchingRecord(
            context = applicationContext,
            alarmId = session.alarmId,
            triggerEpochMs = triggerEpoch,
            fireId = fireId
        )
        when (storeState) {
            is QuickBoundedLateOutputStore.StorageState.Corrupt,
            is QuickBoundedLateOutputStore.StorageState.UnsupportedSchema -> {
                Log.w(TAG, "Quick bounded-late output blocked fail-closed by store state $storeState for session ${session.sessionId}")
                recordWakeCheckRefireIncidentBestEffort(
                    session = session,
                    nowWallMs = outNowWall,
                    type = AlarmIncidentEvent.TYPE_SCHEDULE,
                    status = AlarmIncidentEvent.STATUS_FAILED,
                    reasonCode = "QUICK_BOUNDED_LATE_STORE_PENDING_OS_PERSIST_FAILED"
                )
                return QuickOutputDispatchOutcome.FAILED_RETRYABLE
            }
            is QuickBoundedLateOutputStore.StorageState.Absent,
            is QuickBoundedLateOutputStore.StorageState.ValidEmpty,
            is QuickBoundedLateOutputStore.StorageState.ValidWithRecords -> Unit
        }
        val record = storeRecord ?: return QuickOutputDispatchOutcome.SKIPPED_NO_PENDING_STORE
        when (record.state) {
            QuickBoundedLateOutputStore.State.OS_SCHEDULED,
            QuickBoundedLateOutputStore.State.OUTPUT_STARTED,
            QuickBoundedLateOutputStore.State.COMPLETED,
            QuickBoundedLateOutputStore.State.TERMINAL_FAILED -> {
                return QuickOutputDispatchOutcome.SUPPRESSED_ALREADY_HANDLED
            }
            QuickBoundedLateOutputStore.State.PENDING_ADMISSION,
            QuickBoundedLateOutputStore.State.PENDING_OS_SCHEDULE -> Unit
        }

        if (record.state == QuickBoundedLateOutputStore.State.PENDING_OS_SCHEDULE &&
            (record.sessionId != session.sessionId || record.sessionVersion != session.sessionVersion)
        ) {
            Log.w(
                TAG,
                "Quick bounded-late store session mismatch for alarm ${session.alarmId}: " +
                    "store=(${record.sessionId}, v${record.sessionVersion}) vs elected=(${session.sessionId}, v${session.sessionVersion})"
            )
            recordWakeCheckRefireIncidentBestEffort(
                session = session,
                nowWallMs = outNowWall,
                type = AlarmIncidentEvent.TYPE_SCHEDULE,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "QUICK_BOUNDED_LATE_STORE_UNEXPECTED_STATE"
            )
            return QuickOutputDispatchOutcome.SKIPPED_NO_PENDING_STORE
        }

        if (!bridge.verifyCanonicalForegroundOwnerStillCurrent(session.sessionId, elected.ownerLease)) {
            return QuickOutputDispatchOutcome.SKIPPED_NO_PENDING_STORE
        }

        val deContext = applicationContext.createDeviceProtectedStorageContext()

        val priorEvidenceCount = db.alarmIncidentEventDao()
            .countQuickOutputOrScheduleEvidence(session.alarmId, triggerEpoch)
        val existingRefirePi = AlarmFireDismissContract.lookupWakeCheckRefireBroadcastPendingIntent(
            context = applicationContext,
            alarmId = session.alarmId,
            scheduledAt = triggerEpoch,
            fireId = fireId,
            sessionId = session.sessionId,
            cycleVersion = session.sessionVersion,
            generation = session.generation,
            revision = session.revision,
            occurrenceKey = session.occurrenceKey
        )
        if (priorEvidenceCount > 0 || existingRefirePi != null) {
            Log.i(
                TAG,
                "Suppressing bounded-late Quick OS schedule: priorEvidence=$priorEvidenceCount, existingPi=${existingRefirePi != null} for session ${session.sessionId}"
            )
            if (priorEvidenceCount == 0 && existingRefirePi != null) {
                recordWakeCheckRefireIncidentBestEffort(
                    session = session,
                    nowWallMs = outNowWall,
                    type = AlarmIncidentEvent.TYPE_SCHEDULE,
                    status = AlarmIncidentEvent.STATUS_SKIPPED,
                    reasonCode = "QUICK_BOUNDED_LATE_OS_ALARM_ALREADY_REGISTERED"
                )
            }
            val reconcileRes = QuickBoundedLateOutputStore.markOsScheduled(
                context = applicationContext,
                alarmId = session.alarmId,
                triggerEpochMs = triggerEpoch,
                fireId = fireId,
                sessionId = session.sessionId,
                sessionVersion = session.sessionVersion,
                entrySource = record.entrySource.ifBlank { sourceAction },
                nowWallMs = outNowWall
            )
            val reconciledClean = when (reconcileRes) {
                is QuickBoundedLateOutputStore.MutationResult.Committed -> true
                is QuickBoundedLateOutputStore.MutationResult.Unchanged -> {
                    val r = reconcileRes.existing
                    r != null &&
                        r.state in setOf(
                            QuickBoundedLateOutputStore.State.OS_SCHEDULED,
                            QuickBoundedLateOutputStore.State.OUTPUT_STARTED,
                            QuickBoundedLateOutputStore.State.COMPLETED
                        ) &&
                        (r.sessionId.isBlank() || (r.sessionId == session.sessionId && r.sessionVersion == session.sessionVersion))
                }
                is QuickBoundedLateOutputStore.MutationResult.BlockedCorrupt,
                is QuickBoundedLateOutputStore.MutationResult.BlockedUnsupportedSchema,
                is QuickBoundedLateOutputStore.MutationResult.PersistenceFailed -> false
            }
            if (!reconciledClean) {
                val failCode = if (reconcileRes is QuickBoundedLateOutputStore.MutationResult.Unchanged) {
                    "QUICK_BOUNDED_LATE_STORE_UNEXPECTED_STATE"
                } else {
                    "QUICK_BOUNDED_LATE_STORE_OS_SCHEDULED_PERSIST_FAILED"
                }
                recordWakeCheckRefireIncidentBestEffort(
                    session = session,
                    nowWallMs = outNowWall,
                    type = AlarmIncidentEvent.TYPE_SCHEDULE,
                    status = AlarmIncidentEvent.STATUS_FAILED,
                    reasonCode = failCode
                )
                return QuickOutputDispatchOutcome.FAILED_RETRYABLE
            }
            return QuickOutputDispatchOutcome.SUPPRESSED_ALREADY_HANDLED
        }

        val hasDeQuick = when (val deState = DirectBootDeliveryLedger.readUnacknowledgedRecords(deContext)) {
            is LedgerStorageState.ValidWithRecords -> deState.records.any {
                it.kind == DirectBootDeliveryRecord.KIND_QUICK &&
                    it.alarmId == session.alarmId &&
                    it.triggerTime == triggerEpoch
            }
            is LedgerStorageState.Absent,
            is LedgerStorageState.ValidEmpty -> false
            is LedgerStorageState.Corrupt,
            is LedgerStorageState.UnsupportedSchema -> {
                Log.w(TAG, "Quick bounded-late output blocked fail-closed by DE ledger state $deState")
                return QuickOutputDispatchOutcome.FAILED_RETRYABLE
            }
        }
        if (hasDeQuick) {
            return QuickOutputDispatchOutcome.SUPPRESSED_ALREADY_HANDLED
        }

        val currentRestoreEpoch = db.scheduleAuthorityDao().getMetaById(1)?.restoreEpoch
        val hasCeQuickReceipt = withContext(kotlinx.coroutines.Dispatchers.IO) {
            db.directBootOccurrenceReceiptDao().findByAlarmId(session.alarmId)
        }.any {
            DirectBootOccurrenceReceipt.matchesQuickReceiptForEpoch(
                it,
                session.alarmId,
                triggerEpoch,
                currentRestoreEpoch
            )
        }
        if (hasCeQuickReceipt) {
            return QuickOutputDispatchOutcome.SUPPRESSED_ALREADY_HANDLED
        }

        when (DirectBootLegacyClaimStore.inspectQuickClaimOutputStatus(deContext, session.alarmId, triggerEpoch)) {
            QuickClaimOutputStatus.OUTPUT_OBSERVED_OR_CONSUMED ->
                return QuickOutputDispatchOutcome.SUPPRESSED_ALREADY_HANDLED
            QuickClaimOutputStatus.UNCERTAIN_OR_CORRUPT ->
                return QuickOutputDispatchOutcome.FAILED_RETRYABLE
            QuickClaimOutputStatus.NONE_OR_PRE_OUTPUT -> Unit
        }

        if (record.state == QuickBoundedLateOutputStore.State.PENDING_ADMISSION) {
            val upgraded = QuickBoundedLateOutputStore.markPendingOsSchedule(
                context = applicationContext,
                alarmId = session.alarmId,
                triggerEpochMs = triggerEpoch,
                fireId = fireId,
                sessionId = session.sessionId,
                sessionVersion = session.sessionVersion,
                entrySource = record.entrySource.ifBlank { sourceAction },
                nowWallMs = outNowWall
            )
            val upgradeClean = when (upgraded) {
                is QuickBoundedLateOutputStore.MutationResult.Committed -> true
                is QuickBoundedLateOutputStore.MutationResult.Unchanged -> {
                    val r = upgraded.existing
                    r != null &&
                        r.state == QuickBoundedLateOutputStore.State.PENDING_OS_SCHEDULE &&
                        r.sessionId == session.sessionId &&
                        r.sessionVersion == session.sessionVersion
                }
                is QuickBoundedLateOutputStore.MutationResult.BlockedCorrupt,
                is QuickBoundedLateOutputStore.MutationResult.BlockedUnsupportedSchema,
                is QuickBoundedLateOutputStore.MutationResult.PersistenceFailed -> false
            }
            if (!upgradeClean) {
                val failCode = if (upgraded is QuickBoundedLateOutputStore.MutationResult.Unchanged) {
                    "QUICK_BOUNDED_LATE_STORE_UNEXPECTED_STATE"
                } else {
                    "QUICK_BOUNDED_LATE_STORE_PENDING_OS_PERSIST_FAILED"
                }
                recordWakeCheckRefireIncidentBestEffort(
                    session = session,
                    nowWallMs = outNowWall,
                    type = AlarmIncidentEvent.TYPE_SCHEDULE,
                    status = AlarmIncidentEvent.STATUS_FAILED,
                    reasonCode = failCode
                )
                return QuickOutputDispatchOutcome.FAILED_RETRYABLE
            }
        }

        if (!AlarmScheduler.canScheduleExactAlarms(applicationContext)) {
            QuickBoundedLateOutputStore.recordOsScheduleAttemptFailure(
                context = applicationContext,
                alarmId = session.alarmId,
                triggerEpochMs = triggerEpoch,
                fireId = fireId,
                sessionId = session.sessionId,
                sessionVersion = session.sessionVersion,
                reason = "QUICK_BOUNDED_LATE_REFIRE_EXACT_ALARM_PERMISSION_DENIED",
                terminal = true,
                nowWallMs = outNowWall
            )
            terminateWakeCheckRefireRecoveryFailure(
                bridge = bridge,
                session = session,
                reason = "QUICK_BOUNDED_LATE_REFIRE_EXACT_ALARM_PERMISSION_DENIED",
                nowWallMs = outNowWall,
                elapsedMs = outNowElapsed,
                bootCount = outBootCount
            )
            recordWakeCheckRefireIncidentBestEffort(
                session = session,
                nowWallMs = outNowWall,
                type = AlarmIncidentEvent.TYPE_SCHEDULE,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "QUICK_BOUNDED_LATE_REFIRE_EXACT_ALARM_PERMISSION_DENIED"
            )
            return QuickOutputDispatchOutcome.FAILED_TERMINAL_QUARANTINE
        }

        val showAlarmClockIcon = resolveCommittedSettingsForQuickAdmission()?.showAlarmClockIcon
            ?: preferencesManager?.getCachedSettings()?.showAlarmClockIcon
            ?: false

        return try {
            val scheduled = AlarmScheduler.scheduleWakeCheckRefireExactAlarm(
                context = applicationContext,
                session = session,
                triggerAtMs = outNowWall,
                showAlarmClockIcon = showAlarmClockIcon
            )
            if (!scheduled) {
                val exhausted = runAttemptCount >= MAX_ATTEMPTS
                val reason = if (exhausted) {
                    "QUICK_BOUNDED_LATE_REFIRE_OS_SCHEDULE_RETRY_EXHAUSTED"
                } else {
                    "QUICK_BOUNDED_LATE_REFIRE_EXACT_ALARM_UNAVAILABLE"
                }
                QuickBoundedLateOutputStore.recordOsScheduleAttemptFailure(
                    context = applicationContext,
                    alarmId = session.alarmId,
                    triggerEpochMs = triggerEpoch,
                    fireId = fireId,
                    sessionId = session.sessionId,
                    sessionVersion = session.sessionVersion,
                    reason = reason,
                    terminal = exhausted,
                    nowWallMs = outNowWall
                )
                recordWakeCheckRefireIncidentBestEffort(
                    session = session,
                    nowWallMs = outNowWall,
                    type = AlarmIncidentEvent.TYPE_SCHEDULE,
                    status = AlarmIncidentEvent.STATUS_FAILED,
                    reasonCode = reason
                )
                if (exhausted) {
                    terminateWakeCheckRefireRecoveryFailure(
                        bridge = bridge,
                        session = session,
                        reason = reason,
                        nowWallMs = outNowWall,
                        elapsedMs = outNowElapsed,
                        bootCount = outBootCount
                    )
                    QuickOutputDispatchOutcome.FAILED_TERMINAL_QUARANTINE
                } else {
                    QuickOutputDispatchOutcome.FAILED_RETRYABLE
                }
            } else {
                val reasonCode = if (showAlarmClockIcon) {
                    "QUICK_BOUNDED_LATE_REFIRE_SET_ALARM_CLOCK"
                } else {
                    "QUICK_BOUNDED_LATE_REFIRE_SET_EXACT_ALLOW_WHILE_IDLE"
                }
                recordWakeCheckRefireIncidentBestEffort(
                    session = session,
                    nowWallMs = outNowWall,
                    type = AlarmIncidentEvent.TYPE_SCHEDULE,
                    status = AlarmIncidentEvent.STATUS_SUCCEEDED,
                    reasonCode = reasonCode
                )
                val markOsRes = QuickBoundedLateOutputStore.markOsScheduled(
                    context = applicationContext,
                    alarmId = session.alarmId,
                    triggerEpochMs = triggerEpoch,
                    fireId = fireId,
                    sessionId = session.sessionId,
                    sessionVersion = session.sessionVersion,
                    entrySource = record.entrySource.ifBlank { sourceAction },
                    nowWallMs = outNowWall
                )
                val osPersistedClean = when (markOsRes) {
                    is QuickBoundedLateOutputStore.MutationResult.Committed -> true
                    is QuickBoundedLateOutputStore.MutationResult.Unchanged -> {
                        val r = markOsRes.existing
                        r != null &&
                            r.state in setOf(
                                QuickBoundedLateOutputStore.State.OS_SCHEDULED,
                                QuickBoundedLateOutputStore.State.OUTPUT_STARTED,
                                QuickBoundedLateOutputStore.State.COMPLETED
                            ) &&
                            r.sessionId == session.sessionId &&
                            r.sessionVersion == session.sessionVersion
                    }
                    is QuickBoundedLateOutputStore.MutationResult.BlockedCorrupt,
                    is QuickBoundedLateOutputStore.MutationResult.BlockedUnsupportedSchema,
                    is QuickBoundedLateOutputStore.MutationResult.PersistenceFailed -> false
                }
                if (!osPersistedClean) {
                    val persistFailCode = if (markOsRes is QuickBoundedLateOutputStore.MutationResult.Unchanged) {
                        "QUICK_BOUNDED_LATE_STORE_UNEXPECTED_STATE"
                    } else {
                        "QUICK_BOUNDED_LATE_STORE_OS_SCHEDULED_PERSIST_FAILED"
                    }
                    Log.w(
                        TAG,
                        "KNO-166 Quick OS refire registered ($reasonCode), but markOsScheduled failed ($persistFailCode): $markOsRes"
                    )
                    recordWakeCheckRefireIncidentBestEffort(
                        session = session,
                        nowWallMs = outNowWall,
                        type = AlarmIncidentEvent.TYPE_SCHEDULE,
                        status = AlarmIncidentEvent.STATUS_FAILED,
                        reasonCode = persistFailCode
                    )
                    QuickOutputDispatchOutcome.FAILED_RETRYABLE
                } else {
                    Log.i(
                        TAG,
                        "KNO-166 bounded-late Quick OS refire scheduled: " +
                            "admissionSource=${record.entrySource.ifBlank { sourceAction }}, " +
                            "dispatchSource=$sourceAction, " +
                            "alarmId=${session.alarmId}, scheduledAt=$triggerEpoch, fireId=$fireId, " +
                            "sessionId=${session.sessionId}, version=${session.sessionVersion}, method=$reasonCode"
                    )
                    QuickOutputDispatchOutcome.SCHEDULED
                }
            }
        } catch (se: SecurityException) {
            QuickBoundedLateOutputStore.recordOsScheduleAttemptFailure(
                context = applicationContext,
                alarmId = session.alarmId,
                triggerEpochMs = triggerEpoch,
                fireId = fireId,
                sessionId = session.sessionId,
                sessionVersion = session.sessionVersion,
                reason = "QUICK_BOUNDED_LATE_REFIRE_OS_SECURITY_EXCEPTION",
                terminal = true,
                nowWallMs = outNowWall
            )
            terminateWakeCheckRefireRecoveryFailure(
                bridge = bridge,
                session = session,
                reason = "QUICK_BOUNDED_LATE_REFIRE_OS_SECURITY_EXCEPTION",
                nowWallMs = outNowWall,
                elapsedMs = outNowElapsed,
                bootCount = outBootCount
            )
            recordWakeCheckRefireIncidentBestEffort(
                session = session,
                nowWallMs = outNowWall,
                type = AlarmIncidentEvent.TYPE_SCHEDULE,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "QUICK_BOUNDED_LATE_REFIRE_OS_SECURITY_EXCEPTION"
            )
            QuickOutputDispatchOutcome.FAILED_TERMINAL_QUARANTINE
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val exhausted = runAttemptCount >= MAX_ATTEMPTS
            val reason = if (exhausted) {
                "QUICK_BOUNDED_LATE_REFIRE_OS_SCHEDULE_RETRY_EXHAUSTED"
            } else {
                "QUICK_BOUNDED_LATE_REFIRE_OS_SCHEDULE_FAILED_${e.javaClass.simpleName}"
            }
            QuickBoundedLateOutputStore.recordOsScheduleAttemptFailure(
                context = applicationContext,
                alarmId = session.alarmId,
                triggerEpochMs = triggerEpoch,
                fireId = fireId,
                sessionId = session.sessionId,
                sessionVersion = session.sessionVersion,
                reason = reason,
                terminal = exhausted,
                nowWallMs = outNowWall
            )
            recordWakeCheckRefireIncidentBestEffort(
                session = session,
                nowWallMs = outNowWall,
                type = AlarmIncidentEvent.TYPE_SCHEDULE,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = reason
            )
            if (exhausted) {
                terminateWakeCheckRefireRecoveryFailure(
                    bridge = bridge,
                    session = session,
                    reason = reason,
                    nowWallMs = outNowWall,
                    elapsedMs = outNowElapsed,
                    bootCount = outBootCount
                )
                QuickOutputDispatchOutcome.FAILED_TERMINAL_QUARANTINE
            } else {
                QuickOutputDispatchOutcome.FAILED_RETRYABLE
            }
        }
    }

    private suspend fun processBoundedLateQuickRecovery(
        sourceAction: String,
        deContext: Context,
        db: com.sysadmindoc.alarmclock.data.local.AlarmDatabase,
        quickAlarm: com.sysadmindoc.alarmclock.data.model.Alarm,
        alreadySettledDe: Boolean,
        nowWallClockMs: Long,
        nowElapsedRealtimeMs: Long,
        bootCount: Long
    ): QuickBoundedLateOutcome {
        val triggerEpoch = quickAlarm.quickTriggerEpochMs
        if (!quickAlarm.isEnabled || !quickAlarm.isQuickAlarm || triggerEpoch <= 0L) {
            return QuickBoundedLateOutcome.FAILED
        }
        val fireId = AlarmIncidentEvent.fireIdFor(quickAlarm.id, triggerEpoch)

        // 1. Check exact KIND_QUICK DE delivery witness if not already settled in pre-reconcile step.
        // Never treats NORMAL-only takeover/witness/claim records or LEGACY_DELIVERY as Quick delivery proof.
        if (!alreadySettledDe) {
            when (
                val settleRes = withContext(kotlinx.coroutines.Dispatchers.IO) {
                    DirectBootUnlockReceiver.settleQuickDeliveryWitnessWithRoomReceipt(
                        deContext = deContext,
                        database = db,
                        alarmId = quickAlarm.id,
                        triggerTime = triggerEpoch,
                        nowWallClockMs = nowWallClockMs
                    )
                }
            ) {
                is DirectBootUnlockReceiver.QuickDeWitnessSettlementResult.Settled -> {
                    val cleaned = verifyAndCleanupQuick(quickAlarm.id, triggerEpoch)
                    return if (settleRes.deRecordRetired) {
                        if (cleaned) {
                            QuickBoundedLateOutcome.DUPLICATE_SUPPRESSED_DE_RETIRED
                        } else {
                            QuickBoundedLateOutcome.DE_RETIRED_CLEANUP_FAILED
                        }
                    } else {
                        QuickBoundedLateOutcome.FAILED
                    }
                }
                is DirectBootUnlockReceiver.QuickDeWitnessSettlementResult.BlockedFailClosed -> {
                    Log.w(TAG, "Quick bounded-late blocked fail-closed by DE/Room witness check for alarm ${quickAlarm.id}: ${settleRes.reason}")
                    return QuickBoundedLateOutcome.FAILED
                }
                is DirectBootUnlockReceiver.QuickDeWitnessSettlementResult.NoMatchingWitness -> Unit
            }
        }

        // 2. Check Quick-scoped CE Room duplicate witnesses (Quick receipt, Admission tombstone, Session).
        if (alreadySettledDe || hasQuickCeDeliveryOrSessionWitness(db, quickAlarm)) {
            return if (verifyAndCleanupQuick(quickAlarm.id, triggerEpoch)) {
                QuickBoundedLateOutcome.DUPLICATE_SUPPRESSED
            } else {
                QuickBoundedLateOutcome.FAILED
            }
        }

        // 2b. Distinguish pre-output Legacy Claim from OUTPUT_OBSERVED / consumed Terminal outcome.
        when (
            DirectBootLegacyClaimStore.inspectQuickClaimOutputStatus(
                deContext,
                quickAlarm.id,
                triggerEpoch
            )
        ) {
            QuickClaimOutputStatus.OUTPUT_OBSERVED_OR_CONSUMED -> {
                return if (verifyAndCleanupQuick(quickAlarm.id, triggerEpoch)) {
                    QuickBoundedLateOutcome.DUPLICATE_SUPPRESSED
                } else {
                    QuickBoundedLateOutcome.FAILED
                }
            }
            QuickClaimOutputStatus.UNCERTAIN_OR_CORRUPT -> {
                Log.w(TAG, "Quick bounded-late blocked fail-closed by LegacyClaimStore state for alarm ${quickAlarm.id}")
                return QuickBoundedLateOutcome.FAILED
            }
            QuickClaimOutputStatus.NONE_OR_PRE_OUTPUT -> Unit
        }

        // 2c. Inspect QuickBoundedLateOutputStore and prior incident evidence fail-closed before admission.
        val (existingStoreState, existingStoreRecord) = QuickBoundedLateOutputStore.findMatchingRecord(
            context = applicationContext,
            alarmId = quickAlarm.id,
            triggerEpochMs = triggerEpoch,
            fireId = fireId
        )
        when (existingStoreState) {
            is QuickBoundedLateOutputStore.StorageState.Corrupt,
            is QuickBoundedLateOutputStore.StorageState.UnsupportedSchema -> {
                Log.w(TAG, "Quick bounded-late blocked fail-closed by QuickBoundedLateOutputStore state $existingStoreState for alarm ${quickAlarm.id}")
                return QuickBoundedLateOutcome.FAILED
            }
            is QuickBoundedLateOutputStore.StorageState.Absent,
            is QuickBoundedLateOutputStore.StorageState.ValidEmpty,
            is QuickBoundedLateOutputStore.StorageState.ValidWithRecords -> Unit
        }
        if (existingStoreRecord != null &&
            existingStoreRecord.state in setOf(
                QuickBoundedLateOutputStore.State.OS_SCHEDULED,
                QuickBoundedLateOutputStore.State.OUTPUT_STARTED,
                QuickBoundedLateOutputStore.State.COMPLETED,
                QuickBoundedLateOutputStore.State.TERMINAL_FAILED
            )
        ) {
            return if (verifyAndCleanupQuick(quickAlarm.id, triggerEpoch)) {
                QuickBoundedLateOutcome.DUPLICATE_SUPPRESSED
            } else {
                QuickBoundedLateOutcome.FAILED
            }
        }
        if (db.alarmIncidentEventDao().countQuickOutputOrScheduleEvidence(quickAlarm.id, triggerEpoch) > 0) {
            Log.w(TAG, "Quick bounded-late blocked fail-closed for alarm ${quickAlarm.id}: prior output/schedule incident exists")
            return QuickBoundedLateOutcome.FAILED
        }

        // 3. F34: Require persisted committed AppSettings before admitting bounded-late Quick occurrence.
        val committedSettings = resolveCommittedSettingsForQuickAdmission()
            ?: return QuickBoundedLateOutcome.FAILED

        // 3b. Durably record PENDING_ADMISSION before bridge.onStart.
        when (
            val pendingRes = QuickBoundedLateOutputStore.recordPendingAdmission(
                context = applicationContext,
                alarmId = quickAlarm.id,
                triggerEpochMs = triggerEpoch,
                fireId = fireId,
                entrySource = sourceAction,
                nowWallMs = nowWallClockMs
            )
        ) {
            is QuickBoundedLateOutputStore.MutationResult.BlockedCorrupt,
            is QuickBoundedLateOutputStore.MutationResult.BlockedUnsupportedSchema,
            is QuickBoundedLateOutputStore.MutationResult.PersistenceFailed -> {
                Log.w(TAG, "Quick bounded-late blocked fail-closed writing PENDING_ADMISSION for alarm ${quickAlarm.id}: $pendingRes")
                return QuickBoundedLateOutcome.FAILED
            }
            is QuickBoundedLateOutputStore.MutationResult.Committed,
            is QuickBoundedLateOutputStore.MutationResult.Unchanged -> Unit
        }

        // 4. Admit bounded-late Quick occurrence into canonical AlarmSession exactly once.
        val bridge = alarmSessionRuntimeBridge ?: return QuickBoundedLateOutcome.FAILED
        val outcome = bridge.onStart(
            com.sysadmindoc.alarmclock.domain.session.BridgeStartRequest(
                alarm = quickAlarm,
                settings = committedSettings,
                effectiveNormalAutoSilenceMinutes = null,
                fireId = fireId,
                canonicalBaseTriggerMs = triggerEpoch,
                scheduledTargetEpochMs = triggerEpoch,
                nowWallClockMs = nowWallClockMs,
                elapsedRealtimeMs = nowElapsedRealtimeMs,
                bootCount = bootCount
            )
        )

        return when (outcome) {
            is com.sysadmindoc.alarmclock.domain.session.SessionBridgeOutcome.CanonicalResult -> {
                when (outcome.outcome) {
                    is com.sysadmindoc.alarmclock.domain.session.SessionTransitionOutcome.Success -> {
                        val admittedSession = outcome.outcome.session
                        val pendingOsRes = QuickBoundedLateOutputStore.markPendingOsSchedule(
                            context = applicationContext,
                            alarmId = quickAlarm.id,
                            triggerEpochMs = triggerEpoch,
                            fireId = fireId,
                            sessionId = admittedSession.sessionId,
                            sessionVersion = admittedSession.sessionVersion,
                            entrySource = sourceAction,
                            nowWallMs = nowWallClockMs
                        )
                        val pendingOsClean = when (pendingOsRes) {
                            is QuickBoundedLateOutputStore.MutationResult.Committed -> true
                            is QuickBoundedLateOutputStore.MutationResult.Unchanged -> {
                                val r = pendingOsRes.existing
                                r != null &&
                                    r.state == QuickBoundedLateOutputStore.State.PENDING_OS_SCHEDULE &&
                                    r.sessionId == admittedSession.sessionId &&
                                    r.sessionVersion == admittedSession.sessionVersion
                            }
                            is QuickBoundedLateOutputStore.MutationResult.BlockedCorrupt,
                            is QuickBoundedLateOutputStore.MutationResult.BlockedUnsupportedSchema,
                            is QuickBoundedLateOutputStore.MutationResult.PersistenceFailed -> false
                        }
                        if (!pendingOsClean) {
                            val failCode = if (pendingOsRes is QuickBoundedLateOutputStore.MutationResult.Unchanged) {
                                "QUICK_BOUNDED_LATE_STORE_UNEXPECTED_STATE"
                            } else {
                                "QUICK_BOUNDED_LATE_STORE_PENDING_OS_PERSIST_FAILED"
                            }
                            Log.w(
                                TAG,
                                "Quick bounded-late admitted session=${admittedSession.sessionId}, but markPendingOsSchedule failed ($failCode): $pendingOsRes"
                            )
                            recordWakeCheckRefireIncidentBestEffort(
                                session = admittedSession,
                                nowWallMs = nowWallClockMs,
                                type = AlarmIncidentEvent.TYPE_SCHEDULE,
                                status = AlarmIncidentEvent.STATUS_FAILED,
                                reasonCode = failCode
                            )
                            verifyAndCleanupQuick(quickAlarm.id, triggerEpoch)
                            return QuickBoundedLateOutcome.FAILED
                        }
                        Log.i(
                            TAG,
                            "KNO-166 bounded-late Quick admitted: entrySource=$sourceAction, " +
                                "alarmId=${quickAlarm.id}, scheduledAt=$triggerEpoch, fireId=$fireId, " +
                                "sessionId=${admittedSession.sessionId}, version=${admittedSession.sessionVersion}"
                        )
                        if (verifyAndCleanupQuick(quickAlarm.id, triggerEpoch)) {
                            QuickBoundedLateOutcome.ADMITTED
                        } else {
                            QuickBoundedLateOutcome.ADMITTED_CLEANUP_FAILED
                        }
                    }
                    is com.sysadmindoc.alarmclock.domain.session.SessionTransitionOutcome.DuplicateAdmissionRejected -> {
                        handleDuplicateQuickAdmission(
                            db = db,
                            quickAlarm = quickAlarm,
                            triggerEpoch = triggerEpoch,
                            fireId = fireId,
                            sourceAction = sourceAction,
                            nowWallClockMs = nowWallClockMs
                        )
                    }
                    else -> {
                        QuickBoundedLateOutputStore.clearPendingAdmissionIfUncommitted(
                            context = applicationContext,
                            alarmId = quickAlarm.id,
                            triggerEpochMs = triggerEpoch,
                            fireId = fireId
                        )
                        Log.w(TAG, "Quick bounded-late admission failed for alarm ${quickAlarm.id}: ${outcome.outcome}")
                        QuickBoundedLateOutcome.FAILED
                    }
                }
            }
            is com.sysadmindoc.alarmclock.domain.session.SessionBridgeOutcome.DuplicateOccurrenceExisting -> {
                handleDuplicateQuickAdmission(
                    db = db,
                    quickAlarm = quickAlarm,
                    triggerEpoch = triggerEpoch,
                    fireId = fireId,
                    sourceAction = sourceAction,
                    nowWallClockMs = nowWallClockMs
                )
            }
            is com.sysadmindoc.alarmclock.domain.session.SessionBridgeOutcome.FailClosedRejected,
            is com.sysadmindoc.alarmclock.domain.session.SessionBridgeOutcome.InactiveBridge -> {
                QuickBoundedLateOutputStore.clearPendingAdmissionIfUncommitted(
                    context = applicationContext,
                    alarmId = quickAlarm.id,
                    triggerEpochMs = triggerEpoch,
                    fireId = fireId
                )
                Log.w(TAG, "Quick bounded-late admission rejected for alarm ${quickAlarm.id}: $outcome")
                QuickBoundedLateOutcome.FAILED
            }
        }
    }

    private suspend fun handleDuplicateQuickAdmission(
        db: com.sysadmindoc.alarmclock.data.local.AlarmDatabase,
        quickAlarm: com.sysadmindoc.alarmclock.data.model.Alarm,
        triggerEpoch: Long,
        fireId: String,
        sourceAction: String,
        nowWallClockMs: Long
    ): QuickBoundedLateOutcome {
        val occKey = com.sysadmindoc.alarmclock.data.model.AlarmOccurrenceId.fromAlarm(quickAlarm, triggerEpoch).key
        val activeSession = alarmSessionRepository?.getNonCompletedSessionsDesc()
            ?.firstOrNull { it.alarmId == quickAlarm.id && it.occurrenceKey == occKey }
        if (activeSession != null) {
            val hasPriorEvidence = db.alarmIncidentEventDao()
                .countQuickOutputOrScheduleEvidence(quickAlarm.id, triggerEpoch) > 0 ||
                AlarmFireDismissContract.lookupWakeCheckRefireBroadcastPendingIntent(
                    context = applicationContext,
                    alarmId = quickAlarm.id,
                    scheduledAt = triggerEpoch,
                    fireId = fireId,
                    sessionId = activeSession.sessionId,
                    cycleVersion = activeSession.sessionVersion,
                    generation = activeSession.generation,
                    revision = activeSession.revision,
                    occurrenceKey = activeSession.occurrenceKey
                ) != null
            if (!hasPriorEvidence) {
                val pendingOsRes = QuickBoundedLateOutputStore.markPendingOsSchedule(
                    context = applicationContext,
                    alarmId = quickAlarm.id,
                    triggerEpochMs = triggerEpoch,
                    fireId = fireId,
                    sessionId = activeSession.sessionId,
                    sessionVersion = activeSession.sessionVersion,
                    entrySource = sourceAction,
                    nowWallMs = nowWallClockMs
                )
                val clean = when (pendingOsRes) {
                    is QuickBoundedLateOutputStore.MutationResult.Committed -> true
                    is QuickBoundedLateOutputStore.MutationResult.Unchanged -> {
                        val r = pendingOsRes.existing
                        r != null &&
                            r.state == QuickBoundedLateOutputStore.State.PENDING_OS_SCHEDULE &&
                            r.sessionId == activeSession.sessionId &&
                            r.sessionVersion == activeSession.sessionVersion
                    }
                    is QuickBoundedLateOutputStore.MutationResult.BlockedCorrupt,
                    is QuickBoundedLateOutputStore.MutationResult.BlockedUnsupportedSchema,
                    is QuickBoundedLateOutputStore.MutationResult.PersistenceFailed -> false
                }
                if (!clean) {
                    val failCode = if (pendingOsRes is QuickBoundedLateOutputStore.MutationResult.Unchanged) {
                        "QUICK_BOUNDED_LATE_STORE_UNEXPECTED_STATE"
                    } else {
                        "QUICK_BOUNDED_LATE_STORE_PENDING_OS_PERSIST_FAILED"
                    }
                    recordWakeCheckRefireIncidentBestEffort(
                        session = activeSession,
                        nowWallMs = nowWallClockMs,
                        type = AlarmIncidentEvent.TYPE_SCHEDULE,
                        status = AlarmIncidentEvent.STATUS_FAILED,
                        reasonCode = failCode
                    )
                    verifyAndCleanupQuick(quickAlarm.id, triggerEpoch)
                    return QuickBoundedLateOutcome.FAILED
                }
                return if (verifyAndCleanupQuick(quickAlarm.id, triggerEpoch)) {
                    QuickBoundedLateOutcome.ADMITTED
                } else {
                    QuickBoundedLateOutcome.ADMITTED_CLEANUP_FAILED
                }
            }
            return if (verifyAndCleanupQuick(quickAlarm.id, triggerEpoch)) {
                QuickBoundedLateOutcome.DUPLICATE_SUPPRESSED
            } else {
                QuickBoundedLateOutcome.FAILED
            }
        }
        QuickBoundedLateOutputStore.clearPendingAdmissionIfUncommitted(
            context = applicationContext,
            alarmId = quickAlarm.id,
            triggerEpochMs = triggerEpoch,
            fireId = fireId
        )
        return if (verifyAndCleanupQuick(quickAlarm.id, triggerEpoch)) {
            QuickBoundedLateOutcome.DUPLICATE_SUPPRESSED
        } else {
            QuickBoundedLateOutcome.FAILED
        }
    }

    private suspend fun reconcileCompletedQuickBoundedLateRecords(
        nowWallClockMs: Long
    ): Int {
        val state = QuickBoundedLateOutputStore.inspectStorageState(applicationContext)
        return when (state) {
            is QuickBoundedLateOutputStore.StorageState.Corrupt,
            is QuickBoundedLateOutputStore.StorageState.UnsupportedSchema -> {
                Log.w(TAG, "Quick bounded-late store unhealthy during completion reconciliation: $state")
                0
            }
            is QuickBoundedLateOutputStore.StorageState.Absent,
            is QuickBoundedLateOutputStore.StorageState.ValidEmpty -> 0
            is QuickBoundedLateOutputStore.StorageState.ValidWithRecords -> {
                val repo = alarmSessionRepository ?: return 0
                var failures = 0
                for (rec in state.records) {
                    if (rec.state == QuickBoundedLateOutputStore.State.COMPLETED ||
                        rec.state == QuickBoundedLateOutputStore.State.TERMINAL_FAILED
                    ) {
                        continue
                    }
                    val canonicalSession = try {
                        if (rec.sessionId.isNotBlank()) {
                            repo.getSessionById(rec.sessionId)
                        } else {
                            repo.getLatestSessionForFireId(rec.fireId)?.takeIf {
                                it.alarmId == rec.alarmId && it.canonicalBaseTriggerMs == rec.triggerEpochMs
                            }
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        Log.w(TAG, "Failed checking canonical session for Quick store record ${rec.alarmId}", t)
                        failures++
                        null
                    }
                    if (canonicalSession?.sessionState == AlarmSessionState.COMPLETED.name) {
                        val effectiveSessionId = rec.sessionId.ifBlank { canonicalSession.sessionId }
                        val res = QuickBoundedLateOutputStore.markCompletedIfPresent(
                            context = applicationContext,
                            alarmId = rec.alarmId,
                            triggerEpochMs = rec.triggerEpochMs,
                            fireId = rec.fireId,
                            sessionId = effectiveSessionId,
                            nowWallMs = nowWallClockMs
                        )
                        when (res) {
                            is QuickBoundedLateOutputStore.MutationResult.Committed -> Unit
                            is QuickBoundedLateOutputStore.MutationResult.Unchanged -> {
                                val ex = res.existing
                                val clean = ex == null || (
                                    (effectiveSessionId.isBlank() || ex.sessionId.isBlank() || ex.sessionId == effectiveSessionId) &&
                                        ex.state == QuickBoundedLateOutputStore.State.COMPLETED
                                    )
                                if (!clean) {
                                    failures++
                                }
                            }
                            is QuickBoundedLateOutputStore.MutationResult.BlockedCorrupt,
                            is QuickBoundedLateOutputStore.MutationResult.BlockedUnsupportedSchema,
                            is QuickBoundedLateOutputStore.MutationResult.PersistenceFailed -> {
                                failures++
                            }
                        }
                    }
                }
                failures
            }
        }
    }

    private suspend fun sweepCompletedUnlockedLegacyClaims(
        sessionRepo: AlarmSessionRepository?,
        nowWallClockMs: Long
    ) {
        val db = alarmRepository?.database ?: return
        val repo = sessionRepo ?: return
        if (RestoreJournalCoordinator.hasUnresolvedJournalFile(applicationContext)) return
        val deContext = applicationContext.createDeviceProtectedStorageContext()
        val initialClaimState = com.sysadmindoc.alarmclock.directboot.DirectBootLegacyClaimStore
            .inspectUnlockedStorageState(deContext)
        val initialClaimRecords = when (initialClaimState) {
            is com.sysadmindoc.alarmclock.directboot.LegacyClaimStorageState.ValidWithRecords -> initialClaimState.records
            is com.sysadmindoc.alarmclock.directboot.LegacyClaimStorageState.Absent,
            is com.sysadmindoc.alarmclock.directboot.LegacyClaimStorageState.ValidEmpty -> emptyList()
            is com.sysadmindoc.alarmclock.directboot.LegacyClaimStorageState.Corrupt,
            is com.sysadmindoc.alarmclock.directboot.LegacyClaimStorageState.UnsupportedSchema -> return
        }

        val sessionDao = db.alarmSessionDao()
        val intentDao = db.durableOperationIntentDao()
        val occDao = db.issuedOccurrenceDao()
        val authorityDao = db.scheduleAuthorityDao()
        val snapshotAdapter = com.squareup.moshi.Moshi.Builder().build()
            .adapter(com.sysadmindoc.alarmclock.data.local.entity.AlarmConfigurationSnapshot::class.java)

        val nonCompletedSessions = try {
            repo.getNonCompletedSessionsDesc()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            return
        }

        val candidates = initialClaimRecords.filter {
            it.state != com.sysadmindoc.alarmclock.directboot.LegacyClaimState.UNKNOWN &&
                it.state != com.sysadmindoc.alarmclock.directboot.LegacyClaimState.TERMINAL
        }
        if (candidates.isNotEmpty()) {
            val activeAlarmIds = nonCompletedSessions.mapTo(HashSet()) { it.alarmId }
            val metaEpoch = try {
                authorityDao.getMetaById(1)?.restoreEpoch
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                null
            }
            if (metaEpoch != null && metaEpoch > 0L) {
                for (rec in candidates) {
                    if (rec.alarmId <= 0L || rec.scheduledAt <= 0L || rec.refireCount !in 0..3) continue
                    if (rec.alarmId in activeAlarmIds) continue

                    val completedSessions = try {
                        sessionDao.getCompletedSessionsForAlarm(rec.alarmId)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        continue
                    }
                    if (completedSessions.isEmpty()) continue

                    val intents = try {
                        intentDao.getIntentsByAlarmId(rec.alarmId)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        continue
                    }

                    var matchedSession: AlarmSessionEntity? = null
                    var matchedBinding: com.sysadmindoc.alarmclock.data.local.entity.UnlockedClaimBindingEntry? = null
                    var matchedSnoozeTimestamps: Set<Long> = emptySet()
                    var matchedIsQuick = false
                    for (sess in completedSessions) {
                        if (sess.sessionState != AlarmSessionState.COMPLETED.name) continue
                        if (sess.sessionId.isBlank() ||
                            sess.admissionKey.isBlank() ||
                            sess.fireId.isBlank() ||
                            sess.canonicalBaseTriggerMs <= 0L
                        ) {
                            continue
                        }
                        val snapshot = runCatching {
                            snapshotAdapter.fromJson(sess.configurationSnapshotJson)?.takeIf { it.alarmId > 0L }
                        }.getOrNull() ?: continue
                        val isQuick = sess.originKind.equals("QUICK", ignoreCase = true) ||
                            snapshot.kind == "QUICK"
                        val expectedOrigin = if (isQuick) "QUICK" else "NORMAL"
                        val expectedBindingGeneration = if (isQuick) 0 else sess.generation
                        val matchingBindings = snapshot.unlockedClaimBindings.orEmpty().filter { binding ->
                            binding.alarmId == rec.alarmId &&
                                binding.scheduledAtMs == rec.scheduledAt &&
                                binding.refireCount == rec.refireCount &&
                                binding.claimNonce.isNotBlank() &&
                                binding.restoreEpoch == metaEpoch &&
                                binding.generation == expectedBindingGeneration &&
                                binding.originKind.equals(expectedOrigin, ignoreCase = true)
                        }
                        if (matchingBindings.size != 1) continue

                        val snoozeTriggers = buildSet {
                            if (sess.refireEpochMs > 0L) add(sess.refireEpochMs)
                            for (intent in intents) {
                                if (intent.operationKind == "SNOOZE" && intent.incarnationId == sess.sessionId) {
                                    intent.candidateSnoozeAt?.takeIf { it > 0L }?.let { add(it) }
                                }
                            }
                        }
                        if (rec.scheduledAt == sess.canonicalBaseTriggerMs || rec.scheduledAt in snoozeTriggers) {
                            matchedSession = sess
                            matchedBinding = matchingBindings.single()
                            matchedSnoozeTimestamps = snoozeTriggers
                            matchedIsQuick = isQuick
                            break
                        }
                    }
                    val session = matchedSession ?: continue
                    val binding = matchedBinding ?: continue

                    if (!matchedIsQuick) {
                        val auth = try {
                            authorityDao.getAuthorityByAlarmId(rec.alarmId)
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (_: Throwable) {
                            continue
                        }
                        if (auth != null && (
                                auth.restoreEpoch != metaEpoch ||
                                    auth.reconcileState == "QUARANTINE" ||
                                    auth.instanceToken.isBlank()
                                )
                        ) {
                            continue
                        }
                    }

                    val alarm = try {
                        alarmRepository.getById(rec.alarmId)?.sanitized()
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        continue
                    }
                    val alarmRowRearmed = alarm != null && alarm.isEnabled && run {
                        val currentTrigger = if (alarm.isQuickAlarm) alarm.quickTriggerEpochMs else alarm.nextTriggerTime
                        (currentTrigger == rec.scheduledAt &&
                            (alarm.generation != session.generation ||
                                alarm.revision != session.revision ||
                                rec.scheduledAt > nowWallClockMs)) ||
                            (!matchedIsQuick && alarm.generation != session.generation)
                    }
                    val occRearmed = try {
                        val sessionTerminalAnchor = session.completedAtEpochMs ?: session.updatedAtEpochMs
                        occDao.getOccurrencesByAlarmAndScheduledAt(rec.alarmId, rec.scheduledAt)
                            .any { occ ->
                                (occ.status == IssuedOccurrence.STATUS_PREPARED ||
                                    occ.status == IssuedOccurrence.STATUS_ISSUED ||
                                    occ.status == IssuedOccurrence.STATUS_ADMITTED) &&
                                    occ.authorityInstanceToken != session.admissionKey &&
                                    (
                                        (occ.alarmGeneration > 0 && occ.alarmGeneration != session.generation) ||
                                            (occ.definitionRevision > 0L && occ.definitionRevision != session.revision.toLong()) ||
                                            occ.createdAt > sessionTerminalAnchor
                                        )
                            }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        continue
                    }
                    if (alarmRowRearmed || occRearmed) continue

                    val outcome = when (session.terminalReason) {
                        "AUTO_END", "ABSOLUTE_TIMEOUT" ->
                            com.sysadmindoc.alarmclock.directboot.LegacyTerminalOutcome.CONSUMED_AUTO_SILENCED
                        "SUPERSEDED" ->
                            com.sysadmindoc.alarmclock.directboot.LegacyTerminalOutcome.CONSUMED_PREEMPTED
                        "ABORTED" ->
                            com.sysadmindoc.alarmclock.directboot.LegacyTerminalOutcome.REJECTED_NO_OUTPUT
                        else ->
                            com.sysadmindoc.alarmclock.directboot.LegacyTerminalOutcome.CONSUMED_DISMISSED
                    }
                    val boundEpoch = binding.restoreEpoch
                    val boundAlarmId = rec.alarmId
                    val boundIsQuick = matchedIsQuick
                    val liveCeAuthorityFence: () -> Boolean = {
                        kotlinx.coroutines.runBlocking {
                            try {
                                if (RestoreJournalCoordinator.hasUnresolvedJournalFile(applicationContext)) {
                                    return@runBlocking false
                                }
                                val liveMeta = authorityDao.getMetaById(1)?.restoreEpoch ?: return@runBlocking false
                                if (liveMeta <= 0L || liveMeta != boundEpoch) {
                                    return@runBlocking false
                                }
                                if (!boundIsQuick) {
                                    val liveAuth = authorityDao.getAuthorityByAlarmId(boundAlarmId)
                                    if (liveAuth != null && (
                                            liveAuth.restoreEpoch != liveMeta ||
                                                liveAuth.reconcileState == "QUARANTINE" ||
                                                liveAuth.instanceToken.isBlank()
                                            )
                                    ) {
                                        return@runBlocking false
                                    }
                                }
                                true
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (_: Throwable) {
                                false
                            }
                        }
                    }
                    val witness = com.sysadmindoc.alarmclock.directboot.DirectBootLegacyClaimStore
                        .CanonicalUnlockedClaimWitness(
                            sessionId = session.sessionId,
                            admissionKey = session.admissionKey,
                            fireId = session.fireId,
                            alarmId = session.alarmId,
                            generation = session.generation,
                            revision = session.revision,
                            canonicalBaseTriggerMs = session.canonicalBaseTriggerMs,
                            provenSnoozeRefireTimestamps = matchedSnoozeTimestamps,
                            isTerminalCompleted = true,
                            isSnoozedSession = false,
                            isOccurrenceRearmedPending = false,
                            hasNoOtherActiveSessionForAlarm = true,
                            expectedClaimNonce = binding.claimNonce,
                            expectedRestoreEpoch = binding.restoreEpoch,
                            expectedClaimGeneration = binding.generation,
                            liveCeAuthorityFence = liveCeAuthorityFence
                        )
                    com.sysadmindoc.alarmclock.directboot.DirectBootLegacyClaimStore
                        .completeAndRetireRecoveredUnlockedTerminalWithCanonicalWitness(
                            context = deContext,
                            key = rec.key,
                            witness = witness,
                            outcome = outcome
                        )
                }
            }
        }

        // Phase 2: Prune CE bindings whose corresponding DE claim has already been retired (crash-recovery cleanup).
        val postSweepDeRecords = when (
            val postState = com.sysadmindoc.alarmclock.directboot.DirectBootLegacyClaimStore
                .inspectUnlockedStorageState(deContext)
        ) {
            is com.sysadmindoc.alarmclock.directboot.LegacyClaimStorageState.Absent,
            is com.sysadmindoc.alarmclock.directboot.LegacyClaimStorageState.ValidEmpty -> emptyList()
            is com.sysadmindoc.alarmclock.directboot.LegacyClaimStorageState.ValidWithRecords -> postState.records
            is com.sysadmindoc.alarmclock.directboot.LegacyClaimStorageState.Corrupt,
            is com.sysadmindoc.alarmclock.directboot.LegacyClaimStorageState.UnsupportedSchema -> return
        }
        val liveDeKeys = postSweepDeRecords.mapTo(HashSet()) { it.key }
        val completedWithBindings = try {
            sessionDao.getCompletedSessionsWithUnlockedClaimBindings()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            emptyList()
        }
        val sessionsToPrune = (nonCompletedSessions + completedWithBindings).distinctBy { it.sessionId }
        for (sess in sessionsToPrune) {
            val snapshot = runCatching {
                snapshotAdapter.fromJson(sess.configurationSnapshotJson)?.takeIf { it.alarmId > 0L }
            }.getOrNull() ?: continue
            val currentBindings = snapshot.unlockedClaimBindings.orEmpty()
            if (currentBindings.isEmpty()) continue
            val retiredKeys = currentBindings.mapNotNullTo(HashSet()) { binding ->
                val key = com.sysadmindoc.alarmclock.directboot.OutputOccurrenceKey(
                    alarmId = binding.alarmId,
                    scheduledAt = binding.scheduledAtMs,
                    refireCount = binding.refireCount
                )
                if (key !in liveDeKeys) key else null
            }
            if (retiredKeys.isEmpty()) continue
            if (alarmSessionRuntimeBridge?.isBridgeActive() == true) {
                alarmSessionRuntimeBridge.pruneRetiredUnlockedClaimBindings(sess.sessionId, retiredKeys)
            } else {
                val filtered = currentBindings.filterNot { binding ->
                    com.sysadmindoc.alarmclock.directboot.OutputOccurrenceKey(
                        alarmId = binding.alarmId,
                        scheduledAt = binding.scheduledAtMs,
                        refireCount = binding.refireCount
                    ) in retiredKeys
                }
                val newJson = snapshotAdapter.toJson(
                    snapshot.copy(unlockedClaimBindings = filtered.ifEmpty { null })
                )
                repo.casPruneUnlockedClaimBindings(
                    sessionId = sess.sessionId,
                    expectedVersion = sess.sessionVersion,
                    expectedState = sess.sessionState,
                    expectedAdmissionKey = sess.admissionKey,
                    expectedGeneration = sess.generation,
                    expectedRevision = sess.revision,
                    expectedConfigurationSnapshotJson = sess.configurationSnapshotJson,
                    newConfigurationSnapshotJson = newJson,
                    updatedAtEpochMs = sess.updatedAtEpochMs
                )
            }
        }
    }

    private fun boundedRetryResult(): Result =
        if (runAttemptCount < MAX_ATTEMPTS) Result.retry() else Result.failure()

    private fun recoveryTriggerFor(sourceAction: String): WakeConfirmOccurrenceStore.RecoveryTrigger =
        when (sourceAction) {
            Intent.ACTION_USER_UNLOCKED -> WakeConfirmOccurrenceStore.RecoveryTrigger.UNLOCK
            ACTION_PROCESS_START -> WakeConfirmOccurrenceStore.RecoveryTrigger.PROCESS_DEATH
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED -> WakeConfirmOccurrenceStore.RecoveryTrigger.REBOOT
            else -> WakeConfirmOccurrenceStore.RecoveryTrigger.REBOOT
        }

    @Suppress("VisibleForTests")
    private suspend fun resolveLocalSnoozePiPresence(session: AlarmSessionEntity): Boolean? {
        if (session.sessionState != AlarmSessionState.SNOOZED.name || session.refireEpochMs <= 0L) {
            return null
        }
        val token = alarmSessionRuntimeBridge?.findActiveSnoozeTokenForSession(session)
            ?: findActiveSnoozeTokenFromDb(session)
            ?: return null
        return try {
            val pi = alarmScheduler.lookupTokenizedPendingIntentForCancel(session.alarmId, token)
                ?: return false
            // PendingIntent presence (FLAG_NO_CREATE != null) does NOT prove an active AlarmManager
            // OS slot registration. Require affirmative OS slot verification when available; otherwise
            // fail closed to false so KNO-163 EXACT_OS_REARM idempotently re-arms the slot.
            canonicalSnoozeOsSlotVerifier?.invoke(session, token, pi) == true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
    }

    private suspend fun findActiveSnoozeTokenFromDb(session: AlarmSessionEntity): String? {
        val db = alarmRepository?.database ?: return null
        val occDao = db.issuedOccurrenceDao()
        val intentDao = db.durableOperationIntentDao()
        val matching = occDao.getOccurrencesByAlarmAndScheduledAt(session.alarmId, session.refireEpochMs)
            .filter { occ ->
                (occ.status == IssuedOccurrence.STATUS_ISSUED || occ.status == IssuedOccurrence.STATUS_ADMITTED) &&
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
            ?: matching.firstOrNull()?.issueToken
    }

    private suspend fun terminateWakeCheckRefireRecoveryFailure(
        bridge: AlarmSessionRuntimeBridge?,
        session: AlarmSessionEntity,
        reason: String,
        nowWallMs: Long,
        elapsedMs: Long,
        bootCount: Long
    ) {
        if (bridge == null) return
        val outcome = bridge.onAbsoluteTimeout(
            request = BridgeTerminalRequest(
                sessionId = session.sessionId,
                expectedVersion = session.sessionVersion,
                expectedState = session.sessionState,
                expectedAdmissionKey = session.admissionKey,
                expectedGeneration = session.generation,
                expectedRevision = session.revision,
                nowWallClockMs = nowWallMs,
                elapsedRealtimeMs = elapsedMs,
                bootCount = bootCount
            ),
            reason = reason
        )
        if (outcome is SessionBridgeOutcome.CanonicalResult &&
            outcome.outcome is SessionTransitionOutcome.Success
        ) {
            bridge.electForegroundOwner(
                nowWallClockMs = nowWallMs,
                elapsedRealtimeMs = elapsedMs,
                bootCount = bootCount
            )
        }
    }

    private suspend fun recordWakeCheckRefireIncidentBestEffort(
        session: AlarmSessionEntity,
        nowWallMs: Long,
        type: String,
        status: String,
        reasonCode: String
    ) {
        val dao = alarmRepository?.database?.alarmIncidentEventDao() ?: return
        com.sysadmindoc.alarmclock.data.repository.AlarmIncidentRepository(dao, applicationContext)
            .record(
                alarmId = session.alarmId,
                fireId = session.fireId,
                scheduledAt = session.canonicalBaseTriggerMs,
                eventAt = nowWallMs,
                type = type,
                status = status,
                reasonCode = reasonCode,
                source = "BootRescheduleWorker"
            )
    }

    sealed interface PostRestoreEnqueueOutcome {
        data object Enqueued : PostRestoreEnqueueOutcome
        data class EnqueueFailed(val cause: Throwable) : PostRestoreEnqueueOutcome
    }

    companion object {
        const val WORK_NAME = "boot_reschedule_alarms"
        const val RESERVATION_RETRY_WORK_NAME = "reservation_retry"
        const val POST_RESTORE_WORK_NAME = "post_restore_boot_reschedule_alarms"
        const val ACTION_RESTORE_FINALIZED = "com.sysadmindoc.alarmclock.RESTORE_FINALIZED"
        const val ACTION_PROCESS_START = "com.sysadmindoc.alarmclock.PROCESS_START"

        private val canonicalRecoveryMutex = Mutex()

        private const val TAG = "BootRescheduleWorker"
        private const val KEY_FORCE_RECALCULATE = "force_recalculate"
        private const val KEY_SOURCE_ACTION = "source_action"
        private const val KEY_RECORD_ZONE_CHANGE = "record_zone_change"
        private const val MAX_ATTEMPTS = 3
        private const val RESCHEDULE_BATCH_SIZE = 25

        @Suppress("VisibleForTests")
        fun enqueue(
            context: Context,
            sourceAction: String,
            forceRecalculate: Boolean,
            bridgeAuthority: SessionRuntimeBridgeAuthority? = null
        ): Operation {
            val appContext = context.applicationContext
            // An update re-evaluates once as well: an older version may have left times of another zone or rule.
            val recorded = sourceAction != Intent.ACTION_TIMEZONE_CHANGED && sourceAction != Intent.ACTION_MY_PACKAGE_REPLACED ||
                runCatching { AlarmScheduler.recordTimeZoneChange(appContext) }.getOrDefault(false)
            if (!recorded) Log.w(TAG, "$sourceAction was not recorded; the worker records it again")
            val resolvedAuthority = bridgeAuthority
                ?: (appContext as? AlarmClockApp)?.testCanonicalBridgeAuthorityOverride
                ?: runCatching {
                    EntryPointAccessors.fromApplication(
                        appContext,
                        CanonicalSessionEntryPoint::class.java
                    ).sessionRuntimeBridgeAuthority()
                }.getOrNull()
            val policy = if (resolvedAuthority?.isBridgeActive() == true) {
                ExistingWorkPolicy.APPEND_OR_REPLACE
            } else {
                ExistingWorkPolicy.REPLACE
            }
            return enqueueWithPolicy(
                context = context,
                workName = WORK_NAME,
                sourceAction = sourceAction,
                forceRecalculate = forceRecalculate,
                existingWorkPolicy = policy,
                recordZoneChange = !recorded
            )
        }

        /** One bounded run for reservations that failed; while it is pending, further failures join it. */
        fun enqueueReservationRetry(context: Context, startNow: Boolean = false): Operation = enqueueWithPolicy(
            context = context,
            workName = RESERVATION_RETRY_WORK_NAME,
            sourceAction = "RESERVATION_RETRY",
            forceRecalculate = false,
            existingWorkPolicy = if (startNow) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP
        )

        internal suspend fun enqueuePostRestoreRecovery(context: Context): PostRestoreEnqueueOutcome {
            return try {
                val operation = enqueueWithPolicy(
                    context = context,
                    workName = POST_RESTORE_WORK_NAME,
                    sourceAction = ACTION_RESTORE_FINALIZED,
                    forceRecalculate = false,
                    existingWorkPolicy = ExistingWorkPolicy.APPEND_OR_REPLACE
                )
                awaitEnqueueCompletion(operation)
                PostRestoreEnqueueOutcome.Enqueued
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.e(TAG, "Failed to enqueue post-restore canonical snooze recovery", e)
                PostRestoreEnqueueOutcome.EnqueueFailed(e)
            }
        }

        private fun readCompletedFutureResult(
            future: com.google.common.util.concurrent.ListenableFuture<Operation.State.SUCCESS>
        ): Operation.State.SUCCESS = future.get()

        private suspend fun awaitEnqueueCompletion(operation: Operation) {
            val future = operation.result
            if (future.isDone) {
                try {
                    if (future.isCancelled) {
                        throw CancellationException("Post-restore WorkManager enqueue operation cancelled")
                    }
                    readCompletedFutureResult(future)
                    return
                } catch (e: ExecutionException) {
                    throw e.cause ?: e
                } catch (e: CancellationException) {
                    throw e
                }
            }
            suspendCancellableCoroutine { cont ->
                future.addListener(
                    {
                        if (!cont.isActive) return@addListener
                        try {
                            if (future.isCancelled) {
                                cont.cancel(CancellationException("Post-restore WorkManager enqueue operation cancelled"))
                            } else {
                                val state = readCompletedFutureResult(future)
                                cont.resume(state)
                            }
                        } catch (e: ExecutionException) {
                            cont.resumeWithException(e.cause ?: e)
                        } catch (e: CancellationException) {
                            cont.cancel(e)
                        } catch (e: Throwable) {
                            cont.resumeWithException(e)
                        }
                    },
                    Runnable::run
                )
            }
        }

        private fun enqueueWithPolicy(
            context: Context,
            workName: String,
            sourceAction: String,
            forceRecalculate: Boolean,
            existingWorkPolicy: ExistingWorkPolicy,
            recordZoneChange: Boolean = false
        ): Operation {
            val data = Data.Builder()
                .putString(KEY_SOURCE_ACTION, sourceAction)
                .putBoolean(KEY_FORCE_RECALCULATE, forceRecalculate)
                .putBoolean(KEY_RECORD_ZONE_CHANGE, recordZoneChange)
                .build()

            val request = OneTimeWorkRequestBuilder<BootRescheduleWorker>()
                .setInputData(data)
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.SECONDS)
                .build()

            return WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                workName,
                existingWorkPolicy,
                request
            )
        }
    }
}
