package com.sysadmindoc.alarmclock.domain

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.room.withTransaction
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import com.sysadmindoc.alarmclock.data.backup.JournalDiskState
import com.sysadmindoc.alarmclock.data.backup.PreparedRestoreRecoveryContext
import com.sysadmindoc.alarmclock.data.backup.RestoreJournalCoordinator
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.data.preferences.isPaused
import com.sysadmindoc.alarmclock.data.local.entity.AlarmEvent
import com.sysadmindoc.alarmclock.data.local.entity.AlarmIncidentEvent
import com.sysadmindoc.alarmclock.data.local.entity.ScheduleException
import com.sysadmindoc.alarmclock.data.repository.AlarmIncidentRepository
import com.sysadmindoc.alarmclock.data.repository.AlarmRepository
import com.sysadmindoc.alarmclock.data.repository.HolidayRepository
import com.sysadmindoc.alarmclock.directboot.DirectBootAlarmCache
import com.sysadmindoc.alarmclock.receiver.AlarmReceiver
import com.sysadmindoc.alarmclock.service.BedtimeZenRuleManager
import com.sysadmindoc.alarmclock.service.SmartAlarmService
import com.sysadmindoc.alarmclock.service.AlarmRuntimeState
import com.sysadmindoc.alarmclock.widget.WidgetUpdater
import com.sysadmindoc.alarmclock.worker.FireWatchdogPolicy
import com.sysadmindoc.alarmclock.worker.FireWatchdogWorker
import com.sysadmindoc.alarmclock.worker.HueSunriseWorker
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.TimeUnit
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.coroutineContext
import com.sysadmindoc.alarmclock.domain.evaluator.HolidayPolicy
import com.sysadmindoc.alarmclock.domain.evaluator.MAX_HOLIDAY_EVALUATION_WINDOW_DAYS
import com.sysadmindoc.alarmclock.domain.evaluator.OccurrenceDecision
import com.sysadmindoc.alarmclock.domain.evaluator.ScheduleAuthorityFingerprint
import com.sysadmindoc.alarmclock.domain.evaluator.ScheduleOccurrenceEvaluator
import com.sysadmindoc.alarmclock.domain.evaluator.asLocalHolidayClassifier
import com.sysadmindoc.alarmclock.domain.session.SessionRuntimeBridgeAuthority

data class CanonicalSnoozeScheduleRequest(
    val sessionId: String,
    val sessionAdmissionKey: String,
    val alarmId: Long,
    val snoozeAtMillis: Long,
    val snoozeIssueToken: String,
    val originalFireId: String,
    val originalScheduledAt: Long,
    val expectedAlarmGeneration: Int,
    val expectedSessionRevision: Int,
    val nowMs: Long = System.currentTimeMillis()
)

sealed interface CanonicalSnoozeArmOutcome {
    data object BridgeInactive : CanonicalSnoozeArmOutcome
    data class PermissionBlocked(val alarmId: Long, val reason: String) : CanonicalSnoozeArmOutcome
    data class WitnessRejected(val alarmId: Long, val reason: String) : CanonicalSnoozeArmOutcome
    data class OsRegistrationFailed(
        val alarmId: Long,
        val snoozeIssueToken: String,
        val cause: Throwable?
    ) : CanonicalSnoozeArmOutcome

    data class CompensationCancelled(
        val alarmId: Long,
        val snoozeIssueToken: String,
        val reason: String
    ) : CanonicalSnoozeArmOutcome

    data class CompensationUncertain(
        val alarmId: Long,
        val snoozeIssueToken: String,
        val reason: String,
        val cause: Throwable? = null
    ) : CanonicalSnoozeArmOutcome

    data class Armed(
        val alarmId: Long,
        val snoozeAtMillis: Long,
        val snoozeIssueToken: String,
        val fireId: String,
        val restoreEpoch: Long,
        val expectedGeneration: Int,
        val identitySafety: CrossIdentitySafety.ExactCandidate
    ) : CanonicalSnoozeArmOutcome
}

sealed interface CanonicalSnoozeCancelOutcome {
    data object BridgeInactive : CanonicalSnoozeCancelOutcome
    data class Rejected(
        val alarmId: Long,
        val snoozeIssueToken: String,
        val reason: String
    ) : CanonicalSnoozeCancelOutcome

    data class NoExistingRegistration(
        val alarmId: Long,
        val snoozeIssueToken: String
    ) : CanonicalSnoozeCancelOutcome

    data class OsCancelUncertain(
        val alarmId: Long,
        val snoozeIssueToken: String,
        val cause: Throwable?
    ) : CanonicalSnoozeCancelOutcome

    data class DbRevokeFailed(
        val alarmId: Long,
        val snoozeIssueToken: String,
        val cause: Throwable?
    ) : CanonicalSnoozeCancelOutcome

    data class CancelledAndRevoked(
        val alarmId: Long,
        val snoozeIssueToken: String
    ) : CanonicalSnoozeCancelOutcome
}

enum class CanonicalSnoozeRecoveryClass {
    R01_WINDOW_A_PREPARED_PENDING,
    R02_FIRING_ISSUED_PENDING,
    R03_VALID_SNOOZED_RETAINED,
    R04_TERMINAL_SESSION_LINGERING_TOKEN,
    R05_ALREADY_CLEANED_UP,
    R06_CORRUPT_OR_MISMATCHED_WITNESS
}

enum class CanonicalSnoozeRecoveryAction {
    COMPENSATED_AND_REVOKED,
    RETAINED_VALID_SNOOZE,
    OS_REGISTRATION_MISSING,
    OS_PRESENCE_UNKNOWN,
    NO_OP_ALREADY_CLEAN,
    FAILED_CLOSED_WITNESS_CORRUPT,
    OS_CANCEL_UNCERTAIN_PRESERVED,
    DB_REVOKE_FAILED_PRESERVED
}

data class CanonicalSnoozeRecoveryItemResult(
    val snoozeIssueToken: String,
    val alarmId: Long,
    val classification: CanonicalSnoozeRecoveryClass,
    val action: CanonicalSnoozeRecoveryAction,
    val reason: String? = null,
    val cancelOutcome: CanonicalSnoozeCancelOutcome? = null
)

sealed interface CanonicalSnoozeRecoverySweepOutcome {
    data object BridgeInactive : CanonicalSnoozeRecoverySweepOutcome
    data class BlockedByRestoreFence(val reason: String) : CanonicalSnoozeRecoverySweepOutcome
    data class Completed(
        val items: List<CanonicalSnoozeRecoveryItemResult>
    ) : CanonicalSnoozeRecoverySweepOutcome {
        val cleanedCount: Int
            get() = items.count { it.action == CanonicalSnoozeRecoveryAction.COMPENSATED_AND_REVOKED }
        val retainedCount: Int
            get() = items.count { it.action == CanonicalSnoozeRecoveryAction.RETAINED_VALID_SNOOZE }
        val osRegistrationMissingCount: Int
            get() = items.count { it.action == CanonicalSnoozeRecoveryAction.OS_REGISTRATION_MISSING }
        val osPresenceUnknownCount: Int
            get() = items.count { it.action == CanonicalSnoozeRecoveryAction.OS_PRESENCE_UNKNOWN }
        val alreadyCleanCount: Int
            get() = items.count { it.action == CanonicalSnoozeRecoveryAction.NO_OP_ALREADY_CLEAN }
        val rejectedOrCorruptCount: Int
            get() = items.count { it.action == CanonicalSnoozeRecoveryAction.FAILED_CLOSED_WITNESS_CORRUPT }
        val partialFailureCount: Int
            get() = items.count {
                it.action == CanonicalSnoozeRecoveryAction.OS_CANCEL_UNCERTAIN_PRESERVED ||
                    it.action == CanonicalSnoozeRecoveryAction.DB_REVOKE_FAILED_PRESERVED
            }
    }
}

@Singleton
class AlarmScheduler @Inject constructor(
    @ApplicationContext private val context: Context,
    private val repository: AlarmRepository,
    private val calculator: NextAlarmCalculator,
    private val preferencesManager: com.sysadmindoc.alarmclock.data.preferences.PreferencesManager,
    private val holidayRepository: HolidayRepository,
    private val alarmIncidentRepository: AlarmIncidentRepository,
    @Suppress("UNUSED_PARAMETER") weatherRepository: com.sysadmindoc.alarmclock.data.repository.WeatherRepository,
    private val scheduleAuthorityOwnerProvider: javax.inject.Provider<ScheduleAuthorityOwner>? = null,
    private val routeAuthority: ProductionSchedulingRouteAuthority = ProductionSchedulingRouteAuthority(),
    private val directBootNormalProjectorProvider: javax.inject.Provider<com.sysadmindoc.alarmclock.directboot.DirectBootNormalProjector>? = null
) {
    @androidx.annotation.VisibleForTesting
    internal var testAlarmManager: AlarmManager? = null

    @androidx.annotation.VisibleForTesting
    internal var testBootstrapAdapterProvider: (() -> ScheduleAuthorityBootstrapAdapter)? = null

    @androidx.annotation.VisibleForTesting
    internal var testLocalIncarnationEvidenceReaderProvider: (() -> com.sysadmindoc.alarmclock.data.local.LocalIncarnationEvidenceReader)? = null

    private val alarmManager: AlarmManager
        get() = testAlarmManager ?: (context.getSystemService(Context.ALARM_SERVICE) as AlarmManager)

    @androidx.annotation.VisibleForTesting
    internal var testOccurrenceEvaluator: ScheduleOccurrenceEvaluator? = null

    private val occurrenceEvaluator: ScheduleOccurrenceEvaluator
        get() = testOccurrenceEvaluator ?: ScheduleOccurrenceEvaluator(calculator)

    private val mainSlotMutexMap = ConcurrentHashMap<Long, Mutex>()

    @androidx.annotation.VisibleForTesting
    internal var testOnPreOsRegistrationBarrier: (suspend (alarmId: Long, triggerTime: Long) -> Unit)? = null

    @androidx.annotation.VisibleForTesting
    internal var testBeforeResidualOsCancelBarrier: (suspend (alarmId: Long, triggerTime: Long) -> Unit)? = null

    @androidx.annotation.VisibleForTesting
    internal var testOnImmediatePreOsBarrier: (suspend (alarmId: Long, triggerTime: Long) -> Unit)? = null

    @androidx.annotation.VisibleForTesting
    internal var testCanonicalSnoozeIssuedCasOverride: (suspend () -> Int)? = null

    @androidx.annotation.VisibleForTesting
    internal var testCanonicalSnoozeOsCancelException: (() -> Throwable?)? = null

    @androidx.annotation.VisibleForTesting
    internal var testCanonicalSnoozeDbRevokeException: (() -> Throwable?)? = null

    @androidx.annotation.VisibleForTesting
    internal var testCanonicalSnoozePiLookupException: (() -> Throwable?)? = null

    @androidx.annotation.VisibleForTesting
    internal var testOnCanonicalSnoozeSlotLockAcquired: ((Long) -> Unit)? = null

    @androidx.annotation.VisibleForTesting
    internal var testOnCanonicalSnoozeCandidateAssessed: ((String) -> Unit)? = null

    sealed interface DirectBootProjectionHookOutcome {
        data object SkippedLegacyOnly : DirectBootProjectionHookOutcome
        data object ProjectorUnavailable : DirectBootProjectionHookOutcome
        data class Succeeded(
            val result: com.sysadmindoc.alarmclock.directboot.DirectBootNormalProjectionResult.Success
        ) : DirectBootProjectionHookOutcome
        data class Blocked(
            val result: com.sysadmindoc.alarmclock.directboot.DirectBootNormalProjectionResult
        ) : DirectBootProjectionHookOutcome
        data class Failed(
            val result: com.sysadmindoc.alarmclock.directboot.DirectBootNormalProjectionResult?,
            val cause: Throwable? = null
        ) : DirectBootProjectionHookOutcome
    }

    @androidx.annotation.VisibleForTesting
    internal var lastDirectBootProjectionOutcome: DirectBootProjectionHookOutcome? = null

    @androidx.annotation.VisibleForTesting
    internal var onDirectBootProjectionOutcome: ((DirectBootProjectionHookOutcome) -> Unit)? = null

    @androidx.annotation.VisibleForTesting
    internal var v2RegistrationCapableProvider: () -> Boolean = { false }

    @androidx.annotation.VisibleForTesting
    internal var testDirectBootReconcilerHook: ((Context) -> com.sysadmindoc.alarmclock.directboot.ReconcilerResult)? = null

    @androidx.annotation.VisibleForTesting
    internal var lastDirectBootReconcileResult: com.sysadmindoc.alarmclock.directboot.ReconcilerResult? = null

    /**
     * The V2 queue is only a projection, and the next one can be refused. What the alarm no longer has must not wait
     * for it. Without a V2 queue, as in production, this does nothing.
     */
    private fun retireDirectBootV2(alarmId: Long, triggerTime: Long?, generation: Int) {
        if (triggerTime != null && generation <= 0) return
        if (!DirectBootAlarmCache.retireQueueEntries(context, alarmId, triggerTime, generation) || !v2RegistrationCapableProvider()) return
        try {
            testDirectBootReconcilerHook?.invoke(context) ?: com.sysadmindoc.alarmclock.directboot.DirectBootRegistrationReconciler
                .getInstance(context)
                .reconcile(com.sysadmindoc.alarmclock.directboot.RegistrationRequest(requestId = "RETIRE_$alarmId", reason = "RETIRE"))
        } catch (e: Exception) {
            Log.w("AlarmScheduler", "V2 reservation of alarm $alarmId could not be replaced", e)
        }
    }

    /** Which way rings alarms before the first unlock, and whether that agrees with what this build can do. */
    enum class DirectBootLane { V1, V2, WAITING_FOR_V2, WAITING_FOR_V1 }

    /** Every part of V2 must be able to work; a queue that nobody may deliver would only hide the V1 slot. */
    private fun canUseDirectBootV2(): Boolean = routeAuthority.isOwnerRouteActive() && v2RegistrationCapableProvider() &&
        directBootNormalProjectorProvider != null &&
        com.sysadmindoc.alarmclock.directboot.DirectBootAlarmReceiver.v2DeliveryCapableProvider() &&
        com.sysadmindoc.alarmclock.directboot.outputauthority.SharedOutputAuthorityGate.getInstance(context).isEnabled

    private suspend fun isDirectBootV2InForce(): Boolean = canUseDirectBootV2() &&
        repository.database.scheduleAuthorityDao().getMetaById(1)?.bootstrapState == BOOTSTRAP_V2

    /**
     * Moves the alarms before the first unlock from V1 to V2 or back, so that they follow the abilities of this build.
     * The ledger state is the record of the move, and each step can be repeated:
     * - to V2: every alarm is checked against the ledger in the transaction that sets the state. The V1 slot stays, and
     *   a boot uses V2 only when its queue exists and its reservation was accepted. A move that fails is taken back.
     * - to V1: the slot is filled first, then the V2 reservations and the queue go, and the state is reset last.
     * With V2 disabled and never used, as in production, this is one read of the ledger state.
     */
    internal suspend fun alignDirectBootLane(): DirectBootLane {
        val state = repository.database.scheduleAuthorityDao().getMetaById(1)?.bootstrapState
        if (!canUseDirectBootV2()) return if (state == BOOTSTRAP_V2) returnToDirectBootV1() else DirectBootLane.V1
        if (state == BOOTSTRAP_V2) return when (DirectBootAlarmCache.inspectQueueStorageState(context)) {
            is com.sysadmindoc.alarmclock.directboot.QueueStorageState.ValidWithItems,
            is com.sysadmindoc.alarmclock.directboot.QueueStorageState.ValidEmpty -> DirectBootLane.V2
            // The process ended between the state and the queue: write the queue now.
            is com.sysadmindoc.alarmclock.directboot.QueueStorageState.Absent -> {
                runDirectBootProjectionHook("CONTINUE_MOVE_TO_V2")
                DirectBootLane.V2
            }
            // An unreadable queue is never overwritten in place. V1 takes over, and the next run moves again.
            else -> returnToDirectBootV1()
        }
        return withSchedulerRecoveryGate(onBlocked = { DirectBootLane.WAITING_FOR_V2 }) {
            val dao = repository.database.scheduleAuthorityDao()
            val admitted = repository.database.withTransaction {
                val meta = dao.getAllMeta()
                val plan = com.sysadmindoc.alarmclock.directboot.DirectBootNormalCandidatePlanner.planCandidates(
                    alarms = repository.database.alarmDao().getAll(),
                    authorities = dao.getAllAuthorities(),
                    metaRows = meta.map { if (it.bootstrapState == BOOTSTRAP_V1) it.copy(bootstrapState = BOOTSTRAP_V2) else it },
                    now = System.currentTimeMillis()
                )
                val complete = plan is com.sysadmindoc.alarmclock.directboot.NormalCandidatePlanResult.ValidWithCandidates ||
                    plan is com.sysadmindoc.alarmclock.directboot.NormalCandidatePlanResult.ValidEmpty
                if (!complete) Log.w("AlarmScheduler", "DirectBoot stays on V1: ${plan::class.simpleName}")
                complete && dao.casBootstrapState(BOOTSTRAP_V1, BOOTSTRAP_V2, meta.single().restoreEpoch) == 1
            }
            if (!admitted) return@withSchedulerRecoveryGate DirectBootLane.WAITING_FOR_V2
            val projected = runDirectBootProjectionHook("MOVE_TO_V2")
            val queue = DirectBootAlarmCache.inspectQueueStorageState(context)
            val reserved = when (val result = lastDirectBootReconcileResult) {
                is com.sysadmindoc.alarmclock.directboot.ReconcilerResult.StableSuccess ->
                    result.registrationResult?.isAccepted ?: (queue !is com.sysadmindoc.alarmclock.directboot.QueueStorageState.ValidWithItems)
                is com.sysadmindoc.alarmclock.directboot.ReconcilerResult.PlanningHalted ->
                    queue is com.sysadmindoc.alarmclock.directboot.QueueStorageState.ValidEmpty
                is com.sysadmindoc.alarmclock.directboot.ReconcilerResult.RecoveryRequired ->
                    result.plan is com.sysadmindoc.alarmclock.directboot.DirectBootRegistrationPlan.AlreadyArmed
                else -> false
            }
            if (projected !is DirectBootProjectionHookOutcome.Succeeded || !reserved) {
                Log.w("AlarmScheduler", "Move to DirectBoot V2 taken back: $projected / $lastDirectBootReconcileResult")
                return@withSchedulerRecoveryGate if (returnToDirectBootV1() == DirectBootLane.V1) DirectBootLane.WAITING_FOR_V2
                else DirectBootLane.WAITING_FOR_V1
            }
            // A V1 reservation made at the last boot must not be left for an alarm that V2 has now.
            (queue as? com.sysadmindoc.alarmclock.directboot.QueueStorageState.ValidWithItems)?.items
                ?.forEach { DirectBootAlarmCache.cancelArmedFallback(context, it.alarmId, it.generation) }
            Log.i("AlarmScheduler", "Alarms before the first unlock moved to DirectBoot V2")
            DirectBootLane.V2
        }
    }

    private suspend fun returnToDirectBootV1(): DirectBootLane = withSchedulerRecoveryGate(onBlocked = { DirectBootLane.WAITING_FOR_V1 }) {
        val dao = repository.database.scheduleAuthorityDao()
        replenishDirectBootV1Snapshot(replaceLater = true, leavingV2 = true)
        val epoch = dao.getMetaById(1)?.restoreEpoch ?: return@withSchedulerRecoveryGate DirectBootLane.WAITING_FOR_V1
        val retired = try {
            (testDirectBootReconciler ?: com.sysadmindoc.alarmclock.directboot.DirectBootRegistrationReconciler.getInstance(context)).retireAll()
        } catch (e: Exception) {
            Log.w("AlarmScheduler", "V2 reservations could not be taken back", e)
            false
        }
        if (!retired || dao.casBootstrapState(BOOTSTRAP_V2, BOOTSTRAP_V1, epoch) != 1) return@withSchedulerRecoveryGate DirectBootLane.WAITING_FOR_V1
        Log.i("AlarmScheduler", "Alarms before the first unlock returned to DirectBoot V1")
        DirectBootLane.V1
    }

    @androidx.annotation.VisibleForTesting
    internal var testDirectBootReconciler: com.sysadmindoc.alarmclock.directboot.DirectBootRegistrationReconciler? = null

    /**
     * The V1 slot holds one alarm. While V2 has the ordinary alarms, a snoozed Quick alarm has only this slot, so an
     * ordinary alarm does not push it out. Without V2 the earliest alarm takes the slot, as before.
     */
    private suspend fun saveDirectBootV1(alarm: Alarm, triggerTime: Long) {
        if (isDirectBootV2InForce()) {
            val quickHeld = isDirectBootV1HeldByQuick()
            if (!alarm.isQuickAlarm && quickHeld) return
            if (alarm.isQuickAlarm && !quickHeld) DirectBootAlarmCache.read(context)?.let { DirectBootAlarmCache.removeIfMatches(context, it.alarmId) }
        }
        DirectBootAlarmCache.saveIfEarlier(context, alarm, triggerTime)
    }

    private suspend fun isDirectBootV1HeldByQuick(): Boolean =
        DirectBootAlarmCache.read(context)?.takeIf { it.isSchedulable(System.currentTimeMillis()) }
            ?.let { repository.getById(it.alarmId)?.isQuickAlarm } == true

    internal suspend fun runDirectBootProjectionHook(
        reason: String = "CE_MUTATION",
        cancelledAlarmId: Long = 0L
    ): DirectBootProjectionHookOutcome {
        val outcome: DirectBootProjectionHookOutcome = if (!routeAuthority.isOwnerRouteActive()) {
            lastDirectBootReconcileResult = null
            DirectBootProjectionHookOutcome.SkippedLegacyOnly
        } else {
            val projector = directBootNormalProjectorProvider?.get()
            if (projector == null) {
                Log.w("AlarmScheduler", "DirectBootNormalProjector unavailable during $reason under active owner route")
                lastDirectBootReconcileResult = null
                DirectBootProjectionHookOutcome.ProjectorUnavailable
            } else {
                try {
                    when (val result = projector.project(cancelledAlarmId = cancelledAlarmId)) {
                        is com.sysadmindoc.alarmclock.directboot.DirectBootNormalProjectionResult.Success -> {
                            if (v2RegistrationCapableProvider()) {
                                if (result.beyondCapacity.isNotEmpty()) {
                                    Log.w("AlarmScheduler", "${result.beyondCapacity.size} alarms cannot ring before the first unlock: the queue is full")
                                }
                                val recResult = testDirectBootReconcilerHook?.invoke(context)
                                    ?: com.sysadmindoc.alarmclock.directboot.DirectBootRegistrationReconciler
                                        .getInstance(context)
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
                            DirectBootProjectionHookOutcome.Succeeded(result)
                        }
                        is com.sysadmindoc.alarmclock.directboot.DirectBootNormalProjectionResult.CoordinatorBlocked,
                        is com.sysadmindoc.alarmclock.directboot.DirectBootNormalProjectionResult.FingerprintMismatch -> {
                            lastDirectBootReconcileResult = null
                            Log.i("AlarmScheduler", "DirectBoot projection blocked during $reason: $result")
                            DirectBootProjectionHookOutcome.Blocked(result)
                        }
                        is com.sysadmindoc.alarmclock.directboot.DirectBootNormalProjectionResult.DeWriteRejected,
                        is com.sysadmindoc.alarmclock.directboot.DirectBootNormalProjectionResult.PreWriteFailure,
                        is com.sysadmindoc.alarmclock.directboot.DirectBootNormalProjectionResult.DeCommitFailed,
                        is com.sysadmindoc.alarmclock.directboot.DirectBootNormalProjectionResult.CancellationAfterWrite,
                        is com.sysadmindoc.alarmclock.directboot.DirectBootNormalProjectionResult.AmbiguousOutcome -> {
                            lastDirectBootReconcileResult = null
                            Log.e("AlarmScheduler", "DirectBoot projection failed during $reason: $result")
                            DirectBootProjectionHookOutcome.Failed(result)
                        }
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    lastDirectBootReconcileResult = null
                    Log.e("AlarmScheduler", "DirectBoot projection threw during $reason", e)
                    DirectBootProjectionHookOutcome.Failed(result = null, cause = e)
                }
            }
        }
        lastDirectBootProjectionOutcome = outcome
        onDirectBootProjectionOutcome?.invoke(outcome)
        return outcome
    }

    companion object {
        /** True once this app has reserved the ordinary alarm since the last boot. It stays true after the alarm fired. */
        internal fun hasOrdinaryReservation(context: Context, alarmId: Long): Boolean = PendingIntent.getBroadcast(
            context,
            alarmId.toInt(),
            Intent(context, AlarmReceiver::class.java).setAction("com.sysadmindoc.alarmclock.ALARM_FIRE"),
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        ) != null

        const val EXTRA_ALARM_ID = "alarm_id"
        const val EXTRA_ALARM_FIRE_ID = "alarm_fire_id"
        const val EXTRA_SCHEDULED_AT = "scheduled_at"
        const val EXTRA_ISSUE_TOKEN = "issue_token"
        const val EXTRA_RESTORE_EPOCH = "restore_epoch"
        const val EXTRA_EXPECTED_GENERATION = "expected_generation"
        const val EXTRA_QUICK_ALARM = "EXTRA_QUICK_ALARM"

        private const val REQUEST_CODE_ISSUED_OCCURRENCE = 80001
        /** Ledger state: the V1 slot, or the V2 queue, rings alarms before the first unlock. */
        private const val BOOTSTRAP_V1 = "INITIALIZED"
        private const val BOOTSTRAP_V2 = "ENFORCED"
        const val LEGACY_V1_CANCEL_TOKEN_PREFIX = "legacy-v1-cancel:"

        private const val ZONE_PREFS = "app_prefs"
        private const val KEY_ZONE_APPLIED = "schedule_zone_applied"
        private const val KEY_ZONE_EXCEPTIONS = "schedule_zone_exceptions"
        private const val KEY_ZONE_CHANGES_SEEN = "schedule_zone_changes_seen"
        private const val KEY_ZONE_CHANGES_DONE = "schedule_zone_changes_done"
        private const val KEY_ZONE_EXCEPTION_PLAN = "schedule_zone_exception_plan"
        private const val ZONE_RECORD_OUTCOME_ID = -1L
        private const val MAX_SNOOZE_MILLIS = 180L * 60_000L
        private const val RECENT_OCCURRENCE_MILLIS = 48L * 3_600_000L
        private val zoneLock = Any()
        private val exceptionMoveMutex = Mutex()

        /** commit() reports a failed write only through its return value, so every caller has to look at it. */
        @androidx.annotation.VisibleForTesting
        internal var zoneCommit: (android.content.SharedPreferences.Editor) -> Boolean = { it.commit() }

        private fun zonePrefs(context: Context) = context.getSharedPreferences(ZONE_PREFS, Context.MODE_PRIVATE)

        private fun storedZone(context: Context, key: String): ZoneId? =
            zonePrefs(context).getString(key, null)?.let { runCatching { ZoneId.of(it) }.getOrNull() }

        internal fun isZoneChangePending(context: Context): Boolean = synchronized(zoneLock) {
            val prefs = zonePrefs(context)
            prefs.getInt(KEY_ZONE_CHANGES_SEEN, 0) != prefs.getInt(KEY_ZONE_CHANGES_DONE, 0) ||
                storedZone(context, KEY_ZONE_APPLIED) != ZoneId.systemDefault()
        }

        private fun instantOf(date: LocalDate, time: java.time.LocalTime, zone: ZoneId): Long =
            com.sysadmindoc.alarmclock.domain.projection.UpcomingScheduleProjector
                .resolveZonedDateTime(date, time, zone).toInstant().toEpochMilli()

        /**
         * Remembers a time zone change or an app update outside its work request, which a later BOOT, TIME_SET
         * or package request may replace. The next complete reschedule on any path then evaluates every alarm
         * in the current zone. Returns false when the record did not reach the disk.
         */
        internal fun recordTimeZoneChange(context: Context): Boolean = synchronized(zoneLock) {
            val prefs = zonePrefs(context)
            val seen = prefs.getInt(KEY_ZONE_CHANGES_SEEN, 0) + 1
            (1..3).any { zoneCommit(prefs.edit().putInt(KEY_ZONE_CHANGES_SEEN, seen)) }
        }

        private fun consumedOccurrenceKeys(alarm: Alarm, consumed: Set<LocalDate>, zone: ZoneId): Set<String> =
            consumed.mapTo(mutableSetOf()) { date ->
                com.sysadmindoc.alarmclock.data.model.AlarmOccurrenceId
                    .fromAlarm(alarm, instantOf(date, alarm.time, alarm.schedulingZone(zone))).key
            }

        /** Occurrences that already rang, in the form that the occurrence evaluator and the upcoming list use. */
        internal fun consumedOccurrenceKeys(context: Context, alarms: List<Alarm>, zone: ZoneId): Set<String> =
            alarms.flatMapTo(mutableSetOf()) { alarm ->
                consumedOccurrenceKeys(alarm, AlarmRuntimeState.occurrenceDates(context, alarm)?.consumed.orEmpty(), zone)
            }

        /** [changed]: stored times may still belong to another zone; [previous] is that zone when it is known. */
        private data class ZonePass(val changed: Boolean, val zone: ZoneId, val previous: ZoneId?, val seen: Int)

        internal data class OwnerSetIdentity(
            val instanceToken: String?,
            val scheduleRevision: Long,
            val restoreEpoch: Long
        )

        private val pendingOwnerSetIdentity = ThreadLocal<OwnerSetIdentity?>()

        internal fun <T> withOwnerSetIdentity(
            instanceToken: String?,
            scheduleRevision: Long,
            restoreEpoch: Long,
            block: () -> T
        ): T {
            val previous = pendingOwnerSetIdentity.get()
            pendingOwnerSetIdentity.set(
                OwnerSetIdentity(
                    instanceToken = instanceToken,
                    scheduleRevision = scheduleRevision,
                    restoreEpoch = restoreEpoch
                )
            )
            return try {
                block()
            } finally {
                if (previous != null) {
                    pendingOwnerSetIdentity.set(previous)
                } else {
                    pendingOwnerSetIdentity.remove()
                }
            }
        }

        private val SNOW_ICE_CODES = setOf(56, 57, 66, 67, 71, 73, 75, 77, 85, 86)
        fun isSnowOrIceCode(code: Int): Boolean = code in SNOW_ICE_CODES

        suspend fun persistPendingLegacyV1CancelWitness(
            repository: AlarmRepository,
            alarm: Alarm,
            expectedScheduledAt: Long
        ): String {
            if (alarm.id <= 0L || alarm.isQuickAlarm || alarm.generation <= 0) {
                throw IllegalStateException("Invalid or non-versioned alarm for Legacy V1 cancel witness: id=${alarm.id}, gen=${alarm.generation}, quick=${alarm.isQuickAlarm}")
            }
            return repository.database.withTransaction {
                val dao = repository.durableOperationIntentDao()
                val unresolved = dao.getUnresolvedIntentsByAlarmId(alarm.id)
                val nonLegacy = unresolved.filter { !it.operationToken.startsWith(LEGACY_V1_CANCEL_TOKEN_PREFIX) }
                if (nonLegacy.isNotEmpty()) {
                    throw IllegalStateException(
                        "Unresolved non-Legacy intent(s) block Legacy V1 cancel witness for alarm ${alarm.id}: ${nonLegacy.map { it.operationToken }}"
                    )
                }
                unresolved.forEach { prior ->
                    val abortedRows = dao.updateIntentPhase(
                        prior.operationToken,
                        com.sysadmindoc.alarmclock.data.local.entity.DurableOperationIntent.PHASE_ABORTED
                    )
                    if (abortedRows != 1) {
                        throw IllegalStateException(
                            "Failed to abort prior Legacy V1 cancel witness ${prior.operationToken} (rows=$abortedRows)"
                        )
                    }
                }
                val expectedRestoreEpoch = repository.database.scheduleAuthorityDao()
                    .getMetaById(1)?.restoreEpoch?.takeIf { it > 0L }
                val authority = repository.getAuthorityByAlarmId(alarm.id)
                val token = "$LEGACY_V1_CANCEL_TOKEN_PREFIX${alarm.id}:${alarm.generation}:${java.util.UUID.randomUUID()}"
                val now = System.currentTimeMillis().coerceAtLeast(1L)
                val safeScheduledAt = expectedScheduledAt.coerceAtLeast(0L)
                val fallbackFireId = "legacy-cancel-" + alarm.id + "-" + alarm.generation
                val fireId = AlarmIncidentEvent.fireIdFor(alarm.id, safeScheduledAt)
                    .ifBlank { fallbackFireId }
                val intent = com.sysadmindoc.alarmclock.data.local.entity.DurableOperationIntent(
                    operationToken = token,
                    alarmId = alarm.id,
                    operationEpoch = now,
                    incarnationId = fireId,
                    operationKind = "CANCEL",
                    expectedOwnerToken = "gen:${alarm.generation}",
                    expectedScheduleRevision = authority?.scheduleRevision ?: alarm.revision.toLong(),
                    expectedRestoreEpoch = expectedRestoreEpoch,
                    phase = com.sysadmindoc.alarmclock.data.local.entity.DurableOperationIntent.PHASE_PENDING,
                    intentRevision = 1L,
                    originalFireId = fireId,
                    originalScheduledAt = expectedScheduledAt.takeIf { it > 0L }
                )
                dao.insertValidatedIntent(intent)
                dao.getIntentByToken(token)
                    ?: throw IllegalStateException("Legacy V1 cancel witness readback missing for $token")
                token
            }
        }

        suspend fun completePendingLegacyV1CancelWitness(
            repository: AlarmRepository,
            token: String?
        ): Boolean {
            if (token.isNullOrBlank()) return false
            return try {
                val rows = repository.durableOperationIntentDao().updateIntentPhase(
                    token,
                    com.sysadmindoc.alarmclock.data.local.entity.DurableOperationIntent.PHASE_COMPLETED
                )
                if (rows != 1) {
                    Log.w("AlarmScheduler", "Failed to complete Legacy V1 cancel witness $token (rows=$rows)")
                    false
                } else {
                    true
                }
            } catch (e: Exception) {
                Log.w("AlarmScheduler", "Exception completing Legacy V1 cancel witness $token", e)
                false
            }
        }

        suspend fun abortPendingLegacyV1CancelWitness(
            repository: AlarmRepository,
            token: String?
        ): Boolean {
            if (token.isNullOrBlank()) return false
            return try {
                val rows = repository.durableOperationIntentDao().updateIntentPhase(
                    token,
                    com.sysadmindoc.alarmclock.data.local.entity.DurableOperationIntent.PHASE_ABORTED
                )
                if (rows != 1) {
                    Log.w("AlarmScheduler", "Failed to abort Legacy V1 cancel witness $token (rows=$rows)")
                    false
                } else {
                    true
                }
            } catch (e: Exception) {
                Log.w("AlarmScheduler", "Exception aborting Legacy V1 cancel witness $token", e)
                false
            }
        }

        private class ActiveLegacyV1OccurrenceLockContext(
            private val heldMutexes: Set<Mutex> = emptySet()
        ) : kotlin.coroutines.AbstractCoroutineContextElement(Key) {
            companion object Key : kotlin.coroutines.CoroutineContext.Key<ActiveLegacyV1OccurrenceLockContext>

            fun isHeld(mutex: Mutex): Boolean = mutex in heldMutexes
            fun plus(mutex: Mutex): ActiveLegacyV1OccurrenceLockContext =
                ActiveLegacyV1OccurrenceLockContext(heldMutexes + mutex)
        }

        private val legacyV1OccurrenceSlotLocks = ConcurrentHashMap<Long, Mutex>()

        internal suspend fun <T> withLegacyV1OccurrenceLock(
            alarmId: Long,
            block: suspend () -> T
        ): T {
            if (alarmId <= 0L) return block()
            val mutex = legacyV1OccurrenceSlotLocks.computeIfAbsent(alarmId) { Mutex() }
            val activeLocks = kotlin.coroutines.coroutineContext[ActiveLegacyV1OccurrenceLockContext]
            if (activeLocks != null && activeLocks.isHeld(mutex)) {
                return block()
            }
            return mutex.withLock {
                val updated = (activeLocks ?: ActiveLegacyV1OccurrenceLockContext()).plus(mutex)
                kotlinx.coroutines.withContext(updated) {
                    block()
                }
            }
        }

        @org.jetbrains.annotations.VisibleForTesting
        internal var testWakeCheckRefireOsScheduleOverride: ((PendingIntent, Long, Boolean) -> Unit)? = null

        internal fun canScheduleExactAlarms(
            context: Context,
            alarmManagerOverride: AlarmManager? = null
        ): Boolean {
            val am = alarmManagerOverride ?: context.getSystemService(AlarmManager::class.java) ?: return false
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                am.canScheduleExactAlarms()
            } else {
                true
            }
        }

        internal fun createShowIntent(context: Context, alarmId: Long): PendingIntent {
            val launch = context.packageManager.getLaunchIntentForPackage(context.packageName)
                ?: Intent().setClassName(
                    context.packageName,
                    "com.sysadmindoc.alarmclock.MainActivity"
                ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
            return PendingIntent.getActivity(
                context,
                alarmId.toInt(),
                launch,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        internal fun scheduleWakeCheckRefireExactAlarm(
            context: Context,
            session: com.sysadmindoc.alarmclock.data.local.entity.AlarmSessionEntity,
            triggerAtMs: Long,
            showAlarmClockIcon: Boolean
        ): Boolean {
            if (session.sessionId.isBlank() ||
                session.sessionVersion <= 0L ||
                session.generation < 0 ||
                session.revision < 0 ||
                session.occurrenceKey.isBlank() ||
                session.alarmId <= 0L ||
                session.canonicalBaseTriggerMs <= 0L ||
                session.fireId.isBlank() ||
                triggerAtMs <= 0L
            ) {
                return false
            }
            if (!canScheduleExactAlarms(context)) {
                return false
            }
            val preExisting = com.sysadmindoc.alarmclock.service.AlarmFireDismissContract.lookupWakeCheckRefireBroadcastPendingIntent(
                context = context,
                alarmId = session.alarmId,
                scheduledAt = session.canonicalBaseTriggerMs,
                fireId = session.fireId,
                sessionId = session.sessionId,
                cycleVersion = session.sessionVersion,
                generation = session.generation,
                revision = session.revision,
                occurrenceKey = session.occurrenceKey
            )
            val pendingIntent = com.sysadmindoc.alarmclock.service.AlarmFireDismissContract.wakeCheckRefireBroadcastPendingIntent(
                context = context,
                alarmId = session.alarmId,
                scheduledAt = session.canonicalBaseTriggerMs,
                fireId = session.fireId,
                sessionId = session.sessionId,
                cycleVersion = session.sessionVersion,
                generation = session.generation,
                revision = session.revision,
                occurrenceKey = session.occurrenceKey
            )
            return try {
                val scheduled = scheduleExactBroadcastPendingIntent(
                    context = context,
                    alarmId = session.alarmId,
                    pendingIntent = pendingIntent,
                    triggerAtMs = triggerAtMs,
                    showAlarmClockIcon = showAlarmClockIcon
                )
                if (!scheduled && preExisting == null) {
                    pendingIntent.cancel()
                }
                scheduled
            } catch (t: Throwable) {
                if (preExisting == null) {
                    runCatching { pendingIntent.cancel() }
                }
                throw t
            }
        }

        internal fun scheduleLegacyWakeCheckRefireExactAlarm(
            context: Context,
            alarmId: Long,
            scheduledAt: Long,
            fireId: String,
            refireCount: Int,
            triggerAtMs: Long,
            showAlarmClockIcon: Boolean,
            expectedGeneration: Int = 0,
            restoreEpoch: Long = 0L
        ): Boolean {
            if (alarmId <= 0L ||
                scheduledAt <= 0L ||
                refireCount !in 1..com.sysadmindoc.alarmclock.worker.WakeConfirmWorker.MAX_REFIRES ||
                triggerAtMs <= 0L
            ) {
                return false
            }
            val resolvedFireId = fireId.ifBlank { AlarmIncidentEvent.fireIdFor(alarmId, scheduledAt) }
            val pendingIntent = com.sysadmindoc.alarmclock.service.AlarmFireDismissContract.legacyWakeCheckRefireBroadcastPendingIntent(
                context = context,
                alarmId = alarmId,
                scheduledAt = scheduledAt,
                fireId = resolvedFireId,
                refireCount = refireCount,
                expectedGeneration = expectedGeneration,
                restoreEpoch = restoreEpoch
            )
            return scheduleExactBroadcastPendingIntent(
                context = context,
                alarmId = alarmId,
                pendingIntent = pendingIntent,
                triggerAtMs = triggerAtMs,
                showAlarmClockIcon = showAlarmClockIcon
            )
        }

        private fun scheduleExactBroadcastPendingIntent(
            context: Context,
            alarmId: Long,
            pendingIntent: PendingIntent,
            triggerAtMs: Long,
            showAlarmClockIcon: Boolean
        ): Boolean {
            if (!canScheduleExactAlarms(context)) {
                return false
            }
            val override = testWakeCheckRefireOsScheduleOverride
            if (override != null) {
                override.invoke(pendingIntent, triggerAtMs, showAlarmClockIcon)
                return true
            }
            val am = context.getSystemService(AlarmManager::class.java) ?: return false
            if (showAlarmClockIcon) {
                am.setAlarmClock(
                    AlarmManager.AlarmClockInfo(triggerAtMs, createShowIntent(context, alarmId)),
                    pendingIntent
                )
            } else {
                am.setExactAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    triggerAtMs,
                    pendingIntent
                )
            }
            return true
        }

        internal fun cancelWakeCheckRefireExactAlarm(
            context: Context,
            session: com.sysadmindoc.alarmclock.data.local.entity.AlarmSessionEntity
        ): Boolean {
            if (session.sessionId.isBlank() ||
                session.sessionVersion <= 0L ||
                session.generation < 0 ||
                session.revision < 0 ||
                session.occurrenceKey.isBlank() ||
                session.alarmId <= 0L ||
                session.canonicalBaseTriggerMs <= 0L ||
                session.fireId.isBlank()
            ) {
                return true
            }
            val pendingIntent = com.sysadmindoc.alarmclock.service.AlarmFireDismissContract.lookupWakeCheckRefireBroadcastPendingIntent(
                context = context,
                alarmId = session.alarmId,
                scheduledAt = session.canonicalBaseTriggerMs,
                fireId = session.fireId,
                sessionId = session.sessionId,
                cycleVersion = session.sessionVersion,
                generation = session.generation,
                revision = session.revision,
                occurrenceKey = session.occurrenceKey
            ) ?: return true
            val am = context.getSystemService(AlarmManager::class.java) ?: return false
            return try {
                am.cancel(pendingIntent)
                pendingIntent.cancel()
                true
            } catch (e: Exception) {
                Log.e("AlarmScheduler", "cancelWakeCheckRefireExactAlarm failed for session ${session.sessionId}", e)
                false
            }
        }

        internal fun cancelLegacyWakeCheckRefireExactAlarm(
            context: Context,
            alarmId: Long,
            scheduledAt: Long,
            fireId: String,
            refireCount: Int
        ): Boolean {
            if (alarmId <= 0L ||
                scheduledAt <= 0L ||
                refireCount !in 1..com.sysadmindoc.alarmclock.worker.WakeConfirmWorker.MAX_REFIRES
            ) {
                return true
            }
            val resolvedFireId = fireId.ifBlank { AlarmIncidentEvent.fireIdFor(alarmId, scheduledAt) }
            val pendingIntent = com.sysadmindoc.alarmclock.service.AlarmFireDismissContract.lookupLegacyWakeCheckRefireBroadcastPendingIntent(
                context = context,
                alarmId = alarmId,
                scheduledAt = scheduledAt,
                fireId = resolvedFireId,
                refireCount = refireCount
            ) ?: return true
            val am = context.getSystemService(AlarmManager::class.java) ?: return false
            return try {
                am.cancel(pendingIntent)
                pendingIntent.cancel()
                true
            } catch (e: Exception) {
                Log.e(
                    "AlarmScheduler",
                    "cancelLegacyWakeCheckRefireExactAlarm failed for ($alarmId, $scheduledAt, r=$refireCount)",
                    e
                )
                false
            }
        }

        internal fun scheduleLegacyWakeConfirmStartExactAlarm(
            context: Context,
            alarmId: Long,
            scheduledAt: Long,
            fireId: String,
            refireCount: Int,
            stepToken: String,
            triggerAtMs: Long,
            showAlarmClockIcon: Boolean,
            expectedGeneration: Int = 0,
            restoreEpoch: Long = 0L
        ): Boolean {
            if (alarmId <= 0L ||
                scheduledAt <= 0L ||
                refireCount !in 0..com.sysadmindoc.alarmclock.worker.WakeConfirmWorker.MAX_REFIRES ||
                triggerAtMs <= 0L
            ) {
                return false
            }
            val resolvedFireId = fireId.ifBlank { AlarmIncidentEvent.fireIdFor(alarmId, scheduledAt) }
            val pendingIntent = com.sysadmindoc.alarmclock.service.AlarmFireDismissContract.legacyWakeConfirmStartBroadcastPendingIntent(
                context = context,
                alarmId = alarmId,
                scheduledAt = scheduledAt,
                fireId = resolvedFireId,
                refireCount = refireCount,
                stepToken = stepToken,
                expectedGeneration = expectedGeneration,
                restoreEpoch = restoreEpoch
            )
            return scheduleExactBroadcastPendingIntent(
                context = context,
                alarmId = alarmId,
                pendingIntent = pendingIntent,
                triggerAtMs = triggerAtMs,
                showAlarmClockIcon = showAlarmClockIcon
            )
        }

        internal fun scheduleLegacyWakeConfirmTimeoutExactAlarm(
            context: Context,
            alarmId: Long,
            scheduledAt: Long,
            fireId: String,
            refireCount: Int,
            stepToken: String,
            triggerAtMs: Long,
            showAlarmClockIcon: Boolean,
            expectedGeneration: Int = 0,
            restoreEpoch: Long = 0L
        ): Boolean {
            if (alarmId <= 0L ||
                scheduledAt <= 0L ||
                refireCount !in 0..com.sysadmindoc.alarmclock.worker.WakeConfirmWorker.MAX_REFIRES ||
                triggerAtMs <= 0L
            ) {
                return false
            }
            val resolvedFireId = fireId.ifBlank { AlarmIncidentEvent.fireIdFor(alarmId, scheduledAt) }
            val pendingIntent = com.sysadmindoc.alarmclock.service.AlarmFireDismissContract.legacyWakeConfirmTimeoutBroadcastPendingIntent(
                context = context,
                alarmId = alarmId,
                scheduledAt = scheduledAt,
                fireId = resolvedFireId,
                refireCount = refireCount,
                stepToken = stepToken,
                expectedGeneration = expectedGeneration,
                restoreEpoch = restoreEpoch
            )
            return scheduleExactBroadcastPendingIntent(
                context = context,
                alarmId = alarmId,
                pendingIntent = pendingIntent,
                triggerAtMs = triggerAtMs,
                showAlarmClockIcon = showAlarmClockIcon
            )
        }

        internal fun cancelLegacyWakeConfirmStartExactAlarm(
            context: Context,
            alarmId: Long,
            scheduledAt: Long,
            fireId: String,
            refireCount: Int
        ): Boolean {
            if (alarmId <= 0L ||
                scheduledAt <= 0L ||
                refireCount !in 0..com.sysadmindoc.alarmclock.worker.WakeConfirmWorker.MAX_REFIRES
            ) {
                return true
            }
            val resolvedFireId = fireId.ifBlank { AlarmIncidentEvent.fireIdFor(alarmId, scheduledAt) }
            val pendingIntent = com.sysadmindoc.alarmclock.service.AlarmFireDismissContract.lookupLegacyWakeConfirmStartBroadcastPendingIntent(
                context = context,
                alarmId = alarmId,
                scheduledAt = scheduledAt,
                fireId = resolvedFireId,
                refireCount = refireCount
            ) ?: return true
            val am = context.getSystemService(AlarmManager::class.java) ?: return false
            return try {
                am.cancel(pendingIntent)
                pendingIntent.cancel()
                true
            } catch (e: Exception) {
                Log.e(
                    "AlarmScheduler",
                    "cancelLegacyWakeConfirmStartExactAlarm failed for ($alarmId, $scheduledAt, r=$refireCount)",
                    e
                )
                false
            }
        }

        internal fun cancelLegacyWakeConfirmTimeoutExactAlarm(
            context: Context,
            alarmId: Long,
            scheduledAt: Long,
            fireId: String,
            refireCount: Int
        ): Boolean {
            if (alarmId <= 0L ||
                scheduledAt <= 0L ||
                refireCount !in 0..com.sysadmindoc.alarmclock.worker.WakeConfirmWorker.MAX_REFIRES
            ) {
                return true
            }
            val resolvedFireId = fireId.ifBlank { AlarmIncidentEvent.fireIdFor(alarmId, scheduledAt) }
            val pendingIntent = com.sysadmindoc.alarmclock.service.AlarmFireDismissContract.lookupLegacyWakeConfirmTimeoutBroadcastPendingIntent(
                context = context,
                alarmId = alarmId,
                scheduledAt = scheduledAt,
                fireId = resolvedFireId,
                refireCount = refireCount
            ) ?: return true
            val am = context.getSystemService(AlarmManager::class.java) ?: return false
            return try {
                am.cancel(pendingIntent)
                pendingIntent.cancel()
                true
            } catch (e: Exception) {
                Log.e(
                    "AlarmScheduler",
                    "cancelLegacyWakeConfirmTimeoutExactAlarm failed for ($alarmId, $scheduledAt, r=$refireCount)",
                    e
                )
                false
            }
        }

        internal fun cancelLegacyWakeCheckRefireExactAlarmsForOccurrence(
            context: Context,
            alarmId: Long,
            scheduledAt: Long,
            fireId: String = ""
        ): Boolean {
            if (alarmId <= 0L || scheduledAt <= 0L) return true
            val candidateFireIds = buildList {
                if (fireId.isNotBlank()) add(fireId)
                val defaultFireId = AlarmIncidentEvent.fireIdFor(alarmId, scheduledAt)
                if (defaultFireId !in this) add(defaultFireId)
            }
            var allOk = true
            for (candidateFireId in candidateFireIds) {
                for (step in 0..com.sysadmindoc.alarmclock.worker.WakeConfirmWorker.MAX_REFIRES) {
                    if (!cancelLegacyWakeConfirmStartExactAlarm(
                            context = context,
                            alarmId = alarmId,
                            scheduledAt = scheduledAt,
                            fireId = candidateFireId,
                            refireCount = step
                        )
                    ) {
                        allOk = false
                    }
                    if (!cancelLegacyWakeConfirmTimeoutExactAlarm(
                            context = context,
                            alarmId = alarmId,
                            scheduledAt = scheduledAt,
                            fireId = candidateFireId,
                            refireCount = step
                        )
                    ) {
                        allOk = false
                    }
                }
                for (step in 1..com.sysadmindoc.alarmclock.worker.WakeConfirmWorker.MAX_REFIRES) {
                    if (!cancelLegacyWakeCheckRefireExactAlarm(
                            context = context,
                            alarmId = alarmId,
                            scheduledAt = scheduledAt,
                            fireId = candidateFireId,
                            refireCount = step
                        )
                    ) {
                        allOk = false
                    }
                }
            }
            return allOk
        }

        internal fun cancelLegacyWakeCheckRefireExactAlarmsForAlarm(
            context: Context,
            alarmId: Long
        ): Boolean {
            if (alarmId <= 0L) return true
            val descriptors = com.sysadmindoc.alarmclock.worker.WakeConfirmOccurrenceStore
                .findLegacyRefireDescriptorsForAlarm(context, alarmId)
            var allOk = true
            for ((scheduledAt, fireId) in descriptors) {
                if (!cancelLegacyWakeCheckRefireExactAlarmsForOccurrence(
                        context = context,
                        alarmId = alarmId,
                        scheduledAt = scheduledAt,
                        fireId = fireId
                    )
                ) {
                    allOk = false
                }
            }
            return allOk
        }
    }

    /**
     * Schedule an alarm using setAlarmClock() for maximum reliability.
     * Checks vacation mode and holiday skip before scheduling.
     * Also starts SmartAlarmService window and enqueues HueSunriseWorker if enabled.
     *
     * @param notBeforeMillis Floor for the computed occurrence. Used after a
     * fire/dismiss/skip of a known occurrence so the recomputed trigger can
     * never land back on that same occurrence — a smart-wake early fire
     * dismissed at 06:45 for a 07:00 repeating alarm would otherwise
     * recompute "next" as today's still-future 07:00 and ring again.
     */
    private suspend fun <T> withSchedulerRecoveryGate(
        onBlocked: suspend () -> T,
        block: suspend () -> T
    ): T = ScheduleAuthorityOwner.withAuthenticatedRecoveryGate(
        context = context,
        onBlocked = onBlocked,
        block = {
            // A change after the check makes its result one of the past.
            OwnerRouteAdmission.withdraw(context)
            block()
        }
    )

    private fun mainSlotMutex(alarmId: Long): Mutex {
        val owner = scheduleAuthorityOwnerProvider?.get()
        return owner?.let { ScheduleAuthorityOwner.sharedSlotMutexForOrNull(it, alarmId) }
            ?: mainSlotMutexMap.computeIfAbsent(alarmId) { Mutex() }
    }

    /** With [onBusy], a slot held by another operation is not waited for: [onBusy] supplies the result instead of [block]. */
    private suspend fun <T> withMainSlotLock(
        alarmId: Long,
        onBusy: (() -> T)? = null,
        block: suspend () -> T
    ): T {
        val slotMutex = mainSlotMutex(alarmId)
        val activeLocks = coroutineContext[ScheduleAuthorityOwner.ActiveMainSlotLockContext]
        if (activeLocks != null && activeLocks.isHeld(slotMutex)) {
            return withLegacyV1OccurrenceLock(alarmId) {
                block()
            }
        }
        if (onBusy == null) slotMutex.lock() else if (!slotMutex.tryLock()) return onBusy()
        try {
            val updatedLocks = (activeLocks ?: ScheduleAuthorityOwner.ActiveMainSlotLockContext.empty()).plus(slotMutex)
            return kotlinx.coroutines.withContext(updatedLocks) {
                withLegacyV1OccurrenceLock(alarmId) {
                    block()
                }
            }
        } finally {
            slotMutex.unlock()
        }
    }

    suspend fun schedule(
        alarm: Alarm,
        requestWidgetUpdate: Boolean = true,
        notBeforeMillis: Long = 0L
    ): ScheduleOutcome = reportingReservation(alarm) {
        withSchedulerRecoveryGate(
            onBlocked = { ScheduleOutcome.NoArm(alarm.id, "RESTORE_PREPARED_FENCE") }
        ) {
            scheduleAssumingRecoveryLock(
                alarm = alarm,
                requestWidgetUpdate = requestWidgetUpdate,
                notBeforeMillis = notBeforeMillis
            )
        }
    }

    /** Reports what became of one alarm. A failure is attempted again in the background, a limited number of times. */
    private suspend fun reportingReservation(alarm: Alarm, register: suspend () -> ScheduleOutcome): ScheduleOutcome {
        val outcome = try {
            register()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            reportReservations(mapOf(alarm.id to ScheduleOutcome.RegistrationFailed(alarm.id, e)), listOf(alarm))
            retryReservations()
            throw e
        }
        reportReservations(mapOf(alarm.id to outcome), listOf(alarm))
        if (outcome is ScheduleOutcome.RegistrationFailed) retryReservations()
        return outcome
    }

    private fun retryReservations() {
        try {
            com.sysadmindoc.alarmclock.worker.BootRescheduleWorker.enqueueReservationRetry(context)
        } catch (e: Exception) {
            Log.e("AlarmScheduler", "Reservation retry could not be enqueued", e)
        }
    }

    /** A recovery run ended early, so nothing confirms the alarms it was about to reserve. */
    internal suspend fun reportRecoveryInterrupted(cause: Exception) {
        val enabled = readEnabledForReport() ?: return
        reportReservations(enabled.associate { it.id to ScheduleOutcome.RegistrationFailed(it.id, cause) }, enabled)
    }

    internal suspend fun reportIfAlarmsUnreadable() {
        readEnabledForReport()
    }

    private suspend fun readEnabledForReport(): List<Alarm>? = try {
        repository.getEnabledNormalAlarms()
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.e("AlarmScheduler", "Enabled alarms could not be read", e)
        updateReservationAlerts { ReservationAlerts.reportUnknown(context) }
        null
    }

    /**
     * Records which alarms are without a reservation and tells the user. Every route reports here.
     * @param complete [alarms] are all enabled alarms
     */
    private fun reportReservations(outcomes: Map<Long, ScheduleOutcome>, alarms: List<Alarm>, complete: Boolean = false) =
        updateReservationAlerts {
            val normal = alarms.filterNot { it.isQuickAlarm }.associateBy { it.id }
            ReservationAlerts.report(context, outcomes.filterKeys { it in normal || complete }, normal, if (complete) normal.keys else null)
        }

    private fun updateReservationAlerts(change: () -> ReservationAlertState) {
        try {
            val before = ReservationAlerts.load(context)
            com.sysadmindoc.alarmclock.worker.ReservationAlertNotifier.update(context, before, change())
        } catch (e: Exception) {
            Log.e("AlarmScheduler", "Missing reservations could not be reported", e)
        }
    }

    private suspend fun resolveOriginAuthorityForScheduling(
        alarm: Alarm
    ): com.sysadmindoc.alarmclock.data.local.entity.ScheduleAuthority? {
        val existing = repository.getAuthorityByAlarmId(alarm.id)
        if (existing != null || !routeAuthority.isOwnerRouteActive() || alarm.isQuickAlarm) {
            return existing
        }
        // No durable evidence tells a first run from a lost marker, so an absent marker is never created here.
        val localReader = localIncarnationReader()
        val localRead = localReader.readLocalEvidence()
        val localId = (localRead as? com.sysadmindoc.alarmclock.data.local.LocalEvidenceReadResult.Success)?.localId
        if (localId.isNullOrBlank()) {
            Log.w("AlarmScheduler", "Cannot bootstrap ScheduleAuthority for alarm ${alarm.id}: local incarnation evidence unavailable")
            return null
        }
        return when (authorityBootstrapAdapter(localReader).bootstrapAuthorityForAlarm(alarm.id, localId)) {
            BootstrapDecision.RECONCILE,
            BootstrapDecision.ADOPT -> repository.getAuthorityByAlarmId(alarm.id)
            BootstrapDecision.QUARANTINE -> {
                Log.w("AlarmScheduler", "ScheduleAuthority bootstrap quarantined alarm ${alarm.id}")
                null
            }
        }
    }

    private fun localIncarnationReader() = testLocalIncarnationEvidenceReaderProvider?.invoke()
        ?: com.sysadmindoc.alarmclock.data.local.LocalIncarnationEvidenceReader(
            com.sysadmindoc.alarmclock.data.local.LocalIncarnationMarkerStore(context)
        )

    private fun authorityBootstrapAdapter(
        localReader: com.sysadmindoc.alarmclock.data.local.LocalIncarnationEvidenceReader
    ) = testBootstrapAdapterProvider?.invoke()
        ?: ScheduleAuthorityBootstrapAdapter(
            database = repository.database,
            authorityDao = repository.database.scheduleAuthorityDao(),
            alarmRepository = repository,
            calculator = calculator,
            localReader = localReader,
            preferencesManager = preferencesManager,
            holidayRepository = holidayRepository
        )

    /**
     * KNO-245: Admits every enabled normal alarm to the Owner ledger before the boot/health replay.
     * A missing [ScheduleAuthority] row is bootstrapped through [ScheduleAuthorityBootstrapAdapter]; missing
     * or mismatched local incarnation evidence fails closed. With [moveStaleTargets], a row that does not
     * describe the alarm's own next time (see [ownerLedgerIsStale]) is moved through the normal recovery path,
     * and after a time or zone change a row that does describe it is evaluated again as well.
     *
     * Returns every alarm that this step did not arm, so the replay never reports false success for it.
     */
    internal suspend fun bootstrapMissingOwnerAuthorities(
        moveStaleTargets: Boolean = true,
        forceRecalculate: Boolean = false
    ): Map<Long, ScheduleOutcome> {
        if (!routeAuthority.isOwnerRouteActive()) return emptyMap()
        val zonePass = beginZonePass()
        val recalculate = moveStaleTargets && (forceRecalculate || zonePass.changed)
        val failures = linkedMapOf<Long, ScheduleOutcome>()
        val enabledAlarms = repository.getEnabledNormalAlarms()
        for (alarm in enabledAlarms) {
            if (alarm.id <= 0L || alarm.isQuickAlarm) continue
            val outcome = try {
                withSchedulerRecoveryGate<ScheduleOutcome?>(
                    onBlocked = { ScheduleOutcome.RegistrationFailed(alarm.id, IllegalStateException("RESTORE_PREPARED_FENCE")) }
                ) {
                    admitToOwnerLedgerAssumingRecoveryLock(alarm.id, moveStaleTargets, recalculate, zonePass)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("AlarmScheduler", "Bootstrap failed for alarm ${alarm.id}", e)
                ScheduleOutcome.RegistrationFailed(
                    alarm.id, e,
                    if (recalculate) repository.getAuthorityByAlarmId(alarm.id)?.let(ScheduleAuthorityFingerprint::fromAuthority) else null
                )
            }
            if (outcome != null && outcome !is ScheduleOutcome.Armed) failures[alarm.id] = outcome
        }
        if (moveStaleTargets) finishZonePass(zonePass, failures.values)?.let { failures[ZONE_RECORD_OUTCOME_ID] = it }
        return failures
    }

    /** Returns null when the row can be replayed as it is. */
    private suspend fun admitToOwnerLedgerAssumingRecoveryLock(
        alarmId: Long,
        moveStaleTargets: Boolean,
        recalculate: Boolean,
        zonePass: ZonePass
    ): ScheduleOutcome? {
        var staleAuthority: ScheduleAuthorityFingerprint? = null
        fun failed(reason: String) = ScheduleOutcome.RegistrationFailed(alarmId, IllegalStateException(reason), staleAuthority)
        val alarm = repository.getById(alarmId)?.takeIf { it.isEnabled && !it.isQuickAlarm } ?: return null
        val existing = repository.getAuthorityByAlarmId(alarmId)
        val authority = existing ?: resolveOriginAuthorityForScheduling(alarm.sanitized())
            ?: return failed("Owner authority bootstrap quarantined or token unavailable")
        val now = System.currentTimeMillis()
        if (existing != null && !moveStaleTargets) return null
        val recalculateFuture = recalculate && alarm.nextTriggerTime > now
        val evaluable = authority.desiredOperation == "SET" && authority.reconcileState != "QUARANTINE"
        // From here on a failure means that the revision read above must not be replayed as if it were current.
        if (recalculateFuture) staleAuthority = ScheduleAuthorityFingerprint.fromAuthority(authority)
        if (!ownerLedgerIsStale(alarm, authority, now) && !(recalculateFuture && evaluable)) {
            return if (recalculateFuture && zonePass.changed) failed("Not evaluated in the current time zone") else null
        }
        if (authority.lifecycle != "LIVE" || authority.restoreEpoch != currentRestoreEpochOrNull()) {
            return failed("Stale authority belongs to another lifecycle or restore epoch")
        }
        // A paused re-evaluation continues, so that the time it replaces is cancelled.
        if (!recalculateFuture && preferencesManager.getCurrentSettings().isPaused()) return ScheduleOutcome.NoArm(alarmId, "PAUSED")
        if (!canScheduleExactAlarms()) {
            return ScheduleOutcome.PermissionBlocked(alarmId, "EXACT_ALARM_PERMISSION_REVOKED", staleAuthority)
        }
        if (alarm.nextTriggerTime <= now &&
            authorityBootstrapAdapter(localIncarnationReader()).isSessionActiveOrUncertain(alarmId)
        ) {
            return failed("Elapsed occurrence still has a session")
        }
        val outcome = rescheduleAllInBatchesAssumingRecoveryLock(
            forceRecalculate = recalculate, onlyAlarmId = alarmId, zonePass = zonePass
        ).outcomes[alarmId]
        return when (outcome) {
            null -> failed("Alarm was not evaluated")
            is ScheduleOutcome.RegistrationFailed -> outcome.copy(staleAuthority = staleAuthority)
            is ScheduleOutcome.PermissionBlocked -> outcome.copy(staleAuthority = staleAuthority)
            else -> outcome
        }
    }

    private fun beginZonePass(): ZonePass = synchronized(zoneLock) {
        val prefs = zonePrefs(context)
        val zone = ZoneId.systemDefault()
        val previous = storedZone(context, KEY_ZONE_APPLIED)
        var seen = prefs.getInt(KEY_ZONE_CHANGES_SEEN, 0)
        val done = prefs.getInt(KEY_ZONE_CHANGES_DONE, 0)
        // Without a record nothing tells the zone of the stored times, so they are evaluated once as well.
        if (seen == done && previous != zone) {
            // Stays pending until a run succeeds for every alarm, even if the zone changes back before that.
            if (!zoneCommit(prefs.edit().putInt(KEY_ZONE_CHANGES_SEEN, ++seen))) {
                Log.w("AlarmScheduler", "Pending time zone change did not reach the disk; this run still evaluates it")
            }
        }
        ZonePass(changed = seen != done, zone = zone, previous = previous, seen = seen)
    }

    /**
     * A failed, blocked or paused alarm may still hold a time of the old zone, so the change stays pending for it.
     * Returns a failure when the change was handled but that could not be recorded; the caller then retries.
     */
    private fun finishZonePass(pass: ZonePass, outcomes: Collection<ScheduleOutcome>): ScheduleOutcome? = synchronized(zoneLock) {
        val prefs = zonePrefs(context)
        val complete = outcomes.none {
            it is ScheduleOutcome.RegistrationFailed || it is ScheduleOutcome.PermissionBlocked ||
                (it is ScheduleOutcome.NoArm && it.reason == "PAUSED")
        }
        if (!pass.changed || !complete || prefs.getInt(KEY_ZONE_CHANGES_SEEN, 0) != pass.seen || ZoneId.systemDefault() != pass.zone) {
            return@synchronized null
        }
        val done = prefs.getInt(KEY_ZONE_CHANGES_DONE, 0)
        if (zoneCommit(prefs.edit().putString(KEY_ZONE_APPLIED, pass.zone.id).putInt(KEY_ZONE_CHANGES_DONE, pass.seen))) {
            return@synchronized null
        }
        // A failed commit still changes the values in memory; put the pending state back so that the retry sees it.
        prefs.edit().putInt(KEY_ZONE_CHANGES_DONE, done).apply()
        ScheduleOutcome.RegistrationFailed(ZONE_RECORD_OUTCOME_ID, IllegalStateException("Time zone change could not be recorded as done"))
    }

    /**
     * A snooze ends at an instant, not at a wall-clock time. The active-alarm record proves it when it names this
     * very instant. That record holds one alarm only, so when another alarm has taken it over, the history decides:
     * the last thing that happened to this alarm must be the snooze. A left-over snooze count proves nothing.
     */
    private suspend fun holdsSnooze(alarm: Alarm, now: Long, previousZone: ZoneId?): Boolean {
        val until = alarm.nextTriggerTime
        if (until - now > MAX_SNOOZE_MILLIS) return false
        val settings = preferencesManager.getCurrentSettings()
        if (settings.activeAlarmId == alarm.id && settings.activeAlarmState == "SNOOZED" &&
            settings.activeAlarmRefireAt == until && settings.activeAlarmScheduledAt < until
        ) return true
        val latest = repository.database.alarmEventDao().findLatestForAlarm(alarm.id) ?: return false
        return latest.action == AlarmEvent.ACTION_SNOOZED && latest.actionAt >= alarm.createdAt &&
            until > latest.actionAt && until - latest.actionAt <= MAX_SNOOZE_MILLIS &&
            listOfNotNull(previousZone, ZoneId.systemDefault()).none {
                until == calculator.calculate(alarm.sanitized(), Instant.ofEpochMilli(now).atZone(it))
            }
    }

    /**
     * KNO-30: the local dates of [alarm] whose occurrence has rung. When the clock or the zone brings the same local
     * date and time back, that occurrence must not ring again. An occurrence counts only with evidence that it was
     * delivered, so one that was never delivered is still scheduled, and only its own date is left out.
     */
    private suspend fun occurrenceDates(
        alarm: Alarm,
        firedScheduledAt: Long,
        exceptions: List<ScheduleException>
    ): AlarmRuntimeState.OccurrenceDates {
        val now = System.currentTimeMillis()
        val notRungAt = replacedFires[alarm.id]
        val recorded = AlarmRuntimeState.occurrenceDates(context, alarm)
        // Without any record the alarm comes from an older version: all of its own history counts. A record of
        // another generation means that the definition was just changed.
        val since = recorded?.since ?: if (AlarmRuntimeState.hasOccurrenceDates(context, alarm)) now else alarm.createdAt
        val settings = preferencesManager.getCurrentSettings()
        val active = settings.activeAlarmScheduledAt.takeIf {
            it != notRungAt && settings.activeAlarmId == alarm.id && settings.activeAlarmState in setOf("FIRING", "SNOOZED")
        }
        val history = repository.database.alarmEventDao()
            .findRungScheduledTimes(alarm.id, now - RECENT_OCCURRENCE_MILLIS, now, since).filter { it != notRungAt }
        suspend fun rang(at: Long): Boolean = at != notRungAt && (at in history || at == active ||
            alarmIncidentRepository.occurrenceDeliveryCount(alarm.id, at) > 0 ||
            when (DirectBootAlarmCache.inspectFiredEvidenceForOccurrence(context, alarm.id, at, now)) {
                is DirectBootAlarmCache.DirectBootV1FiredEvidenceStatus.DeliveredConsumed -> true
                // Handed off before the unlock with an unclear result: it must not be handed off again.
                is DirectBootAlarmCache.DirectBootV1FiredEvidenceStatus.OutputUnknown,
                is DirectBootAlarmCache.DirectBootV1FiredEvidenceStatus.ReadFailed -> true
                is DirectBootAlarmCache.DirectBootV1FiredEvidenceStatus.OutputStartFailed,
                DirectBootAlarmCache.DirectBootV1FiredEvidenceStatus.AbsentOrOtherOccurrence -> false
            })

        if (!alarm.isRecurringSchedule && alarm.scheduleKind != Alarm.SCHEDULE_KIND_REPEATING) {
            // A one-time alarm is switched off after it rang; this covers only the moment before that.
            val at = alarm.nextTriggerTime
            return AlarmRuntimeState.OccurrenceDates(
                consumed = if (at in 1..now && rang(at)) setOfNotNull(localDateOf(at, alarm, exceptions)) else emptySet()
            )
        }
        val rung = buildSet {
            if (firedScheduledAt > 0L) add(firedScheduledAt)
            setOfNotNull(recorded?.plannedAt, alarm.nextTriggerTime).forEach { if (it > 0L && rungByDirectBootV2(alarm, it, now)) add(it) }
            // Whatever is still ahead has not rung, unless the caller has just said so.
            listOfNotNull(recorded?.plannedAt, alarm.nextTriggerTime, active).filter { it in 1..now }.forEach { if (rang(it)) add(it) }
            addAll(history)
        }
        return (recorded ?: AlarmRuntimeState.OccurrenceDates()).copy(
            consumed = recorded?.consumed.orEmpty() + rung.mapNotNull { at ->
                if (at == recorded?.plannedAt) recorded.plannedDate else localDateOf(at, alarm, exceptions)
            },
            since = since
        )
    }

    /** One alarm whose evidence cannot be read is reported and retried; it must not stop the others. */
    private suspend fun evaluateAfterZoneChange(alarm: Alarm, now: Long, previousZone: ZoneId?): ScheduleOutcome {
        val snoozed = try {
            holdsSnooze(alarm, now, previousZone)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("AlarmScheduler", "Snooze evidence of alarm ${alarm.id} could not be read", e)
            return ScheduleOutcome.RegistrationFailed(alarm.id, e)
        }
        if (!snoozed) {
            return scheduleAssumingRecoveryLock(alarm, requestWidgetUpdate = false, projectToDirectBoot = false, reassertSettled = true)
        }
        val held = scheduleExistingTriggerAssumingRecoveryLock(
            alarm = alarm,
            triggerTime = alarm.nextTriggerTime,
            requestWidgetUpdate = false,
            projectToDirectBoot = false,
            reassertSettled = true
        )
        return try {
            noteOccurrencesBehindSnooze(alarm.sanitized())
            held
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            // The snooze is armed; reporting the failure keeps the zone change pending until the date is noted.
            Log.w("AlarmScheduler", "Date behind the snooze of alarm ${alarm.id} could not be noted", e)
            ScheduleOutcome.RegistrationFailed(alarm.id, e)
        }
    }

    /** A snooze keeps its instant, but the date it came from must be noted while the zone it rang in is still known. */
    private suspend fun noteOccurrencesBehindSnooze(alarm: Alarm) {
        moveExceptionsToDeviceZone()
        val exceptions = repository.database.scheduleExceptionDao().getExceptionsForAlarmGeneration(alarm.id, alarm.generation)
        val dates = occurrenceDates(alarm, 0L, exceptions)
        check(AlarmRuntimeState.saveOccurrenceDates(context, alarm, dates)) { "Occurrence dates of alarm ${alarm.id} did not reach the disk" }
    }

    /** The date for which [at] was the ordinary, changed or (older versions) weather-advanced time; null for a snooze. */
    private fun localDateOf(at: Long, alarm: Alarm, exceptions: List<ScheduleException>): LocalDate? {
        val here = ZoneId.systemDefault()
        return listOfNotNull(storedZone(context, KEY_ZONE_APPLIED), here).map(alarm::schedulingZone).distinct().firstNotNullOfOrNull { zone ->
            val local = Instant.ofEpochMilli(at).atZone(zone).toLocalDateTime()
            val advanced = Instant.ofEpochMilli(at + alarm.weatherEarlyMinutes * 60_000L).atZone(zone).toLocalDate()
            when {
                instantOf(local.toLocalDate(), alarm.time, zone) == at -> local.toLocalDate()
                instantOf(advanced, alarm.time, zone) == at + alarm.weatherEarlyMinutes * 60_000L -> advanced
                else -> exceptions.firstOrNull {
                    it.overrideTriggerTime > 0L &&
                        Instant.ofEpochMilli(it.overrideTriggerTime).atZone(alarm.schedulingZone(here)).toLocalDateTime() == local
                }?.let { Instant.ofEpochMilli(it.baseTriggerTime).atZone(alarm.schedulingZone(here)).toLocalDate() }
            }
        }
    }

    /** Moves [trigger] past every date that has already rung. */
    private fun skipConsumed(alarm: Alarm, trigger: Long, consumed: Set<LocalDate>): Long {
        val zone = alarm.schedulingZone(ZoneId.systemDefault())
        var next = trigger
        repeat(consumed.size) {
            if (next <= 0L || Instant.ofEpochMilli(next).atZone(zone).toLocalDate() !in consumed) return next
            next = calculator.calculate(alarm, Instant.ofEpochMilli(next + 60_000L).atZone(ZoneId.systemDefault()))
        }
        return next
    }

    /**
     * Exceptions are keyed by the instant of their occurrence. After a zone change the occurrence of the same local
     * date has another instant, so an exception of a LOCAL alarm moves with it. The plan is written before the
     * database transaction: if the process dies in between, the rows themselves show whether it was applied, and a
     * change is neither applied twice nor lost. Recent rows move too, because the zone may change back.
     */
    private suspend fun moveExceptionsToDeviceZone() = exceptionMoveMutex.withLock {
        val prefs = zonePrefs(context)
        val dao = repository.database.scheduleExceptionDao()
        val to = ZoneId.systemDefault()
        prefs.getString(KEY_ZONE_EXCEPTION_PLAN, null)?.let { plan ->
            val rows = dao.getAll().associate { it.id to it.baseTriggerTime }
            val applied = plan.substringAfter('|').split(';').map { step -> step.split(':').map(String::toLong) }
                .any { (id, old, new) -> old != new && rows[id] == new }
            val editor = prefs.edit().remove(KEY_ZONE_EXCEPTION_PLAN)
            if (applied) editor.putString(KEY_ZONE_EXCEPTIONS, plan.substringBefore('|'))
            check(zoneCommit(editor)) { "Exception move could not be recorded" }
        }
        val from = storedZone(context, KEY_ZONE_EXCEPTIONS)
        if (from == to) return@withLock
        val now = System.currentTimeMillis()
        val unresolved = mutableListOf<ScheduleException>()
        val pending = dao.getAll().any { maxOf(it.baseTriggerTime, it.overrideTriggerTime) > now - RECENT_OCCURRENCE_MILLIS }
        if (pending) repository.database.withTransaction {
            val moved = dao.getAll().mapNotNull { exception ->
                val alarm = repository.getById(exception.alarmId)?.sanitized() ?: return@mapNotNull null
                val last = maxOf(exception.baseTriggerTime, exception.overrideTriggerTime)
                if (alarm.usesFixedTimezone || alarm.generation != exception.generation || last <= now - RECENT_OCCURRENCE_MILLIS) {
                    return@mapNotNull null
                }
                fun belongsTo(zone: ZoneId) =
                    instantOf(Instant.ofEpochMilli(exception.baseTriggerTime).atZone(zone).toLocalDate(), alarm.time, zone) == exception.baseTriggerTime
                val origin = when {
                    from != null && belongsTo(from) -> from
                    belongsTo(to) -> return@mapNotNull null
                    else -> offsetOf(exception.baseTriggerTime, alarm.time) ?: run {
                        if (last > now) unresolved += exception
                        return@mapNotNull null
                    }
                }
                fun move(at: Long) = Instant.ofEpochMilli(at).atZone(origin).let { instantOf(it.toLocalDate(), it.toLocalTime(), to) }
                exception to exception.copy(
                    baseTriggerTime = instantOf(Instant.ofEpochMilli(exception.baseTriggerTime).atZone(origin).toLocalDate(), alarm.time, to),
                    overrideTriggerTime = if (exception.overrideTriggerTime > 0L) move(exception.overrideTriggerTime) else exception.overrideTriggerTime
                )
            }.filter { (old, new) -> old != new }
            if (moved.isEmpty()) return@withTransaction
            val plan = moved.joinToString(";", prefix = "${to.id}|") { (old, new) -> "${old.id}:${old.baseTriggerTime}:${new.baseTriggerTime}" }
            check(zoneCommit(prefs.edit().putString(KEY_ZONE_EXCEPTION_PLAN, plan))) { "Exception move could not be recorded" }
            moved.forEach { (old, _) -> dao.deleteForOccurrence(old.alarmId, old.baseTriggerTime, old.generation) }
            moved.forEach { (_, new) ->
                val other = dao.getExceptionForOccurrence(new.alarmId, new.baseTriggerTime, new.generation)
                // Two choices for one local date: the one the user made last counts.
                if (other != null && other.createdAt >= new.createdAt) return@forEach
                if (other != null) dao.deleteForOccurrence(other.alarmId, other.baseTriggerTime, other.generation)
                dao.insert(new)
            }
        }
        if (!zoneCommit(prefs.edit().putString(KEY_ZONE_EXCEPTIONS, to.id).remove(KEY_ZONE_EXCEPTION_PLAN))) {
            Log.w("AlarmScheduler", "Exception move is applied but not recorded; the stored plan settles it after a restart")
        }
        unresolved.forEach {
            // The row stays as it is and the alarm rings at its ordinary time; the incident list shows why.
            Log.w("AlarmScheduler", "Time zone of the exception ${it.id} for alarm ${it.alarmId} is ambiguous; left unchanged")
            recordScheduleIncident(
                alarmId = it.alarmId,
                fireId = AlarmIncidentEvent.fireIdFor(it.alarmId, it.baseTriggerTime),
                triggerTime = it.baseTriggerTime,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "EXCEPTION_ZONE_AMBIGUOUS"
            )
        }
    }

    /** The only UTC offset in use on earth at which [at] shows [time]; null when there is none or more than one. */
    private fun offsetOf(at: Long, time: java.time.LocalTime): java.time.ZoneOffset? =
        (-48..56).map { java.time.ZoneOffset.ofTotalSeconds(it * 900) }
            .filter { Instant.ofEpochMilli(at).atOffset(it).toLocalTime() == time }.singleOrNull()

    /** True while stored times may still belong to a zone that the device has left; read-only form of [beginZonePass]. */
    private fun zoneChangePending(): Boolean = isZoneChangePending(context)

    /**
     * Until the recovery work has run after a zone change or an app update, AlarmManager may still deliver a time of
     * the zone the device has left. Returns true when [scheduledAt] is such a time and the alarm now holds a later
     * reservation instead, so that this delivery must stay silent. Whatever cannot be shown to be such a time (a
     * snooze, a changed time, a failed new reservation) returns false and rings.
     */
    internal suspend fun replaceFireOfLeftZone(alarm: Alarm, scheduledAt: Long): Boolean {
        if (alarm.isQuickAlarm || alarm.usesFixedTimezone || alarm.solarOffsetMinutes != 0 ||
            alarm.nextTriggerTime != scheduledAt || !zoneChangePending()
        ) return false
        val here = ZoneId.systemDefault()
        val left = storedZone(context, KEY_ZONE_APPLIED)?.takeIf { it != here }
        fun isTimeOf(zone: ZoneId) =
            instantOf(Instant.ofEpochMilli(scheduledAt).atZone(zone).toLocalDate(), alarm.time, zone) == scheduledAt
        val fromLeftZone = if (left != null) isTimeOf(left) else
            (-48..56).any { Instant.ofEpochMilli(scheduledAt).atOffset(java.time.ZoneOffset.ofTotalSeconds(it * 900)).toLocalTime() == alarm.time }
        if (isTimeOf(here) || !fromLeftZone) return false
        val changedTime = repository.database.scheduleExceptionDao().getExceptionsForAlarmGeneration(alarm.id, alarm.generation)
            .any { it.overrideTriggerTime == scheduledAt }
        val now = System.currentTimeMillis()
        // The clock may have been set back since the delivery, so a reservation has to be later than both.
        val after = maxOf(now, scheduledAt)
        if (changedTime || holdsSnooze(alarm, now, left) || calculator.calculate(alarm.sanitized()) <= after) return false
        replacedFires[alarm.id] = scheduledAt
        var replaced = false
        try {
            val outcome = withSchedulerRecoveryGate<ScheduleOutcome>(
                onBlocked = { ScheduleOutcome.NoArm(alarm.id, "RESTORE_PREPARED_FENCE") }
            ) { scheduleAssumingRecoveryLock(alarm) }
            replaced = outcome is ScheduleOutcome.Armed && outcome.triggerTime > after
            return replaced
        } finally {
            if (!replaced) replacedFires.remove(alarm.id, scheduledAt)
        }
    }

    /** Deliveries that were kept silent; the recovery work running at the same moment must not take them for rung. */
    private val replacedFires = java.util.concurrent.ConcurrentHashMap<Long, Long>()

    /** The caller stopped waiting for [replaceFireOfLeftZone], so this delivery counts as rung. */
    internal fun leftZoneFireRings(alarmId: Long, scheduledAt: Long) {
        replacedFires.remove(alarmId, scheduledAt)
    }

    /** Settles the ledger row that belongs to an operation AlarmManager has just accepted on the Legacy route. */
    private suspend fun settleLedgerAfterLegacy(
        alarmId: Long,
        revision: Long?,
        instanceToken: String?,
        restoreEpoch: Long?,
        definitionRevision: Long?,
        acceptedTrigger: Long?
    ) {
        if (routeAuthority.isOwnerRouteActive() || revision == null || instanceToken == null || restoreEpoch == null ||
            definitionRevision == null
        ) return
        try {
            repository.database.scheduleAuthorityDao().settleAcceptedLegacyOperation(
                alarmId = alarmId,
                instanceToken = instanceToken,
                restoreEpoch = restoreEpoch,
                scheduleRevision = revision,
                definitionRevision = definitionRevision,
                desiredOperation = if (acceptedTrigger != null) "SET" else "CANCEL",
                desiredTriggerMillis = acceptedTrigger
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            // The alarm itself is armed. The row stays pending, and the next recovery run settles it.
            Log.w("AlarmScheduler", "Ledger row of alarm $alarmId could not be settled", e)
        }
    }

    enum class ConfirmAlarmResult { CONFIRMED, CHANGED, BUSY, NEEDS_EDIT, PERMISSION_MISSING, NOT_REGISTERED }

    /**
     * Takes an alarm that is older than the ledger into the ledger, exactly as the user saw and confirmed it, and
     * registers it again. The reservation uses the same PendingIntent, so the old one is replaced and never doubled.
     * A second call for the same alarm only continues the first one.
     */
    internal suspend fun confirmExistingAlarm(
        shown: Alarm,
        shownExceptions: List<ScheduleException>,
        shownRestoreEpoch: Long
    ): ConfirmAlarmResult = withSchedulerRecoveryGate(onBlocked = { ConfirmAlarmResult.BUSY }) {
        if (ScheduleAuthorityBootstrapAdapter.hasUnsupportedTiming(shown)) return@withSchedulerRecoveryGate ConfirmAlarmResult.NEEDS_EDIT
        if (!canScheduleExactAlarms()) return@withSchedulerRecoveryGate ConfirmAlarmResult.PERMISSION_MISSING
        val admission = withMainSlotLock(shown.id) {
            if (zoneChangePending() || hasSession(shown.id)) AlarmRepository.ConfirmedAlarmAdmission.BLOCKED
            else repository.admitConfirmedAlarm(shown, shownExceptions, shownRestoreEpoch)
        }
        when (admission) {
            AlarmRepository.ConfirmedAlarmAdmission.CHANGED -> ConfirmAlarmResult.CHANGED
            AlarmRepository.ConfirmedAlarmAdmission.BLOCKED -> ConfirmAlarmResult.BUSY
            AlarmRepository.ConfirmedAlarmAdmission.CREATED,
            AlarmRepository.ConfirmedAlarmAdmission.ALREADY_PRESENT -> registerPendingLedgerRow(shown.id)
        }
    }

    /** Registers an alarm whose ledger row is still pending, for example after a missing permission or an interruption. */
    internal suspend fun retryPendingRegistration(alarmId: Long): ConfirmAlarmResult =
        withSchedulerRecoveryGate(onBlocked = { ConfirmAlarmResult.BUSY }) { registerPendingLedgerRow(alarmId) }

    private suspend fun registerPendingLedgerRow(alarmId: Long): ConfirmAlarmResult {
        val before = repository.getAuthorityByAlarmId(alarmId) ?: return ConfirmAlarmResult.CHANGED
        if (before.reconcileState == "SETTLED") return ConfirmAlarmResult.CONFIRMED
        val alarm = repository.getById(alarmId)?.takeIf { it.isEnabled && !it.isQuickAlarm } ?: return ConfirmAlarmResult.CHANGED
        if (before.reconcileState != "RECONCILING") return ConfirmAlarmResult.NOT_REGISTERED
        if (!canScheduleExactAlarms()) return ConfirmAlarmResult.PERMISSION_MISSING
        if (zoneChangePending() || hasSession(alarmId)) return ConfirmAlarmResult.BUSY
        val outcome = if (alarm.nextTriggerTime > System.currentTimeMillis() && !preferencesManager.getCurrentSettings().isPaused()) {
            scheduleExistingTriggerAssumingRecoveryLock(alarm, alarm.nextTriggerTime, reassertSettled = true)
        } else {
            scheduleAssumingRecoveryLock(alarm, reassertSettled = true)
        }
        reportReservations(mapOf(alarmId to outcome), listOf(alarm))
        // An accepted registration alone is not enough: the row itself must have been settled by it.
        val after = repository.getAuthorityByAlarmId(alarmId)
        return when {
            after?.instanceToken == before.instanceToken && after.restoreEpoch == before.restoreEpoch &&
                after.reconcileState == "SETTLED" -> ConfirmAlarmResult.CONFIRMED
            outcome is ScheduleOutcome.PermissionBlocked -> ConfirmAlarmResult.PERMISSION_MISSING
            else -> ConfirmAlarmResult.NOT_REGISTERED
        }
    }

    private suspend fun hasSession(alarmId: Long): Boolean =
        authorityBootstrapAdapter(localIncarnationReader()).isSessionActiveOrUncertain(alarmId)

    /**
     * The Owner writes the alarm's next time first and then claims the same time, so a SET with any other
     * time was left by the Legacy route (which advances only the alarm) or by a claim that never happened;
     * in both cases the alarm's own time is the valid one. A settled CANCEL on an enabled alarm records a
     * pause, holiday or permission block and is evaluated again under the current policy. A matching elapsed
     * time belongs to its fire watchdog until the rescue window ends.
     */
    private fun ownerLedgerIsStale(
        alarm: Alarm,
        authority: com.sysadmindoc.alarmclock.data.local.entity.ScheduleAuthority,
        now: Long
    ): Boolean = when {
        authority.reconcileState == "QUARANTINE" -> false
        authority.desiredOperation == "CANCEL" -> authority.reconcileState == "SETTLED"
        authority.desiredOperation != "SET" -> false
        else -> alarm.nextTriggerTime <= 0L || authority.desiredTriggerMillis != alarm.nextTriggerTime ||
            now - alarm.nextTriggerTime > FireWatchdogPolicy.MAX_AGE_MS
    }

    private suspend fun scheduleAssumingRecoveryLock(
        alarm: Alarm,
        requestWidgetUpdate: Boolean = true,
        notBeforeMillis: Long = 0L,
        projectToDirectBoot: Boolean = true,
        reassertSettled: Boolean = false,
        firedScheduledAt: Long = 0L
    ): ScheduleOutcome {
        val sanitizedAlarm = alarm.sanitized()
        val expectedGen = sanitizedAlarm.generation.takeIf { !sanitizedAlarm.isQuickAlarm && it > 0 }
        val originAuthority = resolveOriginAuthorityForScheduling(sanitizedAlarm)
        val originRevision = originAuthority?.scheduleRevision
        val originInstanceToken = originAuthority?.instanceToken
        val originRestoreEpoch = originAuthority?.restoreEpoch
        val originEpochFence = currentRestoreEpochOrNull()?.takeIf { it > 0L }
        val originDefinitionRevision = originAuthority?.definitionRevision
        suspend fun settleCancelled() = settleLedgerAfterLegacy(
            sanitizedAlarm.id, originRevision, originInstanceToken, originRestoreEpoch, originDefinitionRevision, null
        )

        if (routeAuthority.isOwnerRouteActive() && originAuthority == null) {
            Log.w("AlarmScheduler", "Aborting schedule() for alarm ${sanitizedAlarm.id}: Owner route active but authority record absent")
            return ScheduleOutcome.RegistrationFailed(sanitizedAlarm.id, IllegalStateException("Owner route active but authority record absent"))
        }

        if (!sanitizedAlarm.isEnabled) {
            val cancelled = cancelScheduledEntriesAssumingRecoveryLock(
                sanitizedAlarm.id,
                expectedRevision = originRevision,
                expectedGeneration = expectedGen,
                expectedRestoreEpoch = originEpochFence
            )
            if (!cancelled) {
                return ScheduleOutcome.RegistrationFailed(
                    sanitizedAlarm.id,
                    IllegalStateException("OS cancel failed")
                )
            }
            if (projectToDirectBoot) runDirectBootProjectionHook("SCHEDULE_DISABLED")
            return ScheduleOutcome.NoArm(sanitizedAlarm.id, "DISABLED")
        }

        if (!canScheduleExactAlarms()) {
            val cancelled = cancelScheduledEntriesAssumingRecoveryLock(
                sanitizedAlarm.id,
                expectedRevision = originRevision,
                expectedGeneration = expectedGen,
                expectedRestoreEpoch = originEpochFence
            )
            if (!cancelled) {
                return ScheduleOutcome.RegistrationFailed(
                    sanitizedAlarm.id,
                    IllegalStateException("OS cancel failed")
                )
            }
            if (routeAuthority.isOwnerRouteActive()) {
                if (originRevision != null && originInstanceToken != null && originRestoreEpoch != null && originDefinitionRevision != null) {
                    repository.casUpdateNextTriggerInitialWithAuthority(sanitizedAlarm.id, 0, originRevision, originInstanceToken, originRestoreEpoch, originDefinitionRevision)
                } else {
                    Log.w("AlarmScheduler", "Aborting zeroing for alarm ${sanitizedAlarm.id}: Owner route active but origin authority fingerprint incomplete")
                }
            } else {
                repository.updateNextTrigger(sanitizedAlarm.id, 0)
            }
            requestWidgetUpdateIfNeeded(requestWidgetUpdate)
            if (projectToDirectBoot) runDirectBootProjectionHook("SCHEDULE_PERMISSION_BLOCKED")
            return ScheduleOutcome.PermissionBlocked(sanitizedAlarm.id, "EXACT_ALARM_PERMISSION_REVOKED")
        }

        val currentSettings = preferencesManager.getCurrentSettings()
        if (currentSettings.isPaused()) {
            val cancelled = cancelScheduledEntriesAssumingRecoveryLock(
                sanitizedAlarm.id,
                expectedRevision = originRevision,
                expectedGeneration = expectedGen,
                expectedRestoreEpoch = originEpochFence
            )
            if (!cancelled) {
                return ScheduleOutcome.RegistrationFailed(
                    sanitizedAlarm.id,
                    IllegalStateException("OS cancel failed")
                )
            }
            if (routeAuthority.isOwnerRouteActive()) {
                if (originRevision != null && originInstanceToken != null && originRestoreEpoch != null && originDefinitionRevision != null) {
                    repository.casUpdateNextTriggerInitialWithAuthority(sanitizedAlarm.id, 0, originRevision, originInstanceToken, originRestoreEpoch, originDefinitionRevision)
                } else {
                    Log.w("AlarmScheduler", "Aborting zeroing for alarm ${sanitizedAlarm.id}: Owner route active but origin authority fingerprint incomplete")
                }
            } else {
                repository.updateNextTrigger(sanitizedAlarm.id, 0)
            }
            requestWidgetUpdateIfNeeded(requestWidgetUpdate)
            settleCancelled()
            if (projectToDirectBoot) runDirectBootProjectionHook("SCHEDULE_PAUSED")
            return ScheduleOutcome.NoArm(sanitizedAlarm.id, "PAUSED")
        }

        val isRepeatingNormalAlarm = !sanitizedAlarm.isQuickAlarm &&
            sanitizedAlarm.scheduleKind == Alarm.SCHEDULE_KIND_REPEATING

        val exceptions = if (isRepeatingNormalAlarm) {
            try {
                moveExceptionsToDeviceZone()
                repository.database.scheduleExceptionDao().getExceptionsForAlarmGeneration(
                    sanitizedAlarm.id,
                    sanitizedAlarm.generation
                )
            } catch (e: Exception) {
                Log.e("AlarmScheduler", "Failed to load schedule exceptions for alarm ${sanitizedAlarm.id}; aborting schedule to fail-closed", e)
                return ScheduleOutcome.RegistrationFailed(sanitizedAlarm.id, e)
            }
        } else {
            emptyList()
        }

        val occurrences = if (sanitizedAlarm.isQuickAlarm) AlarmRuntimeState.OccurrenceDates() else try {
            occurrenceDates(sanitizedAlarm, firedScheduledAt, exceptions)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("AlarmScheduler", "Failed to read fire evidence for alarm ${sanitizedAlarm.id}; aborting schedule to fail-closed", e)
            return ScheduleOutcome.RegistrationFailed(sanitizedAlarm.id, e)
        }
        val consumed = occurrences.consumed
        var plannedDate: LocalDate? = null

        val requiresHolidayOrExceptionEvaluation = isRepeatingNormalAlarm && (
            sanitizedAlarm.canonicalHolidayPolicy() != HolidayPolicy.FOLLOW_BASE ||
            exceptions.isNotEmpty()
        )

        var triggerTime = if (requiresHolidayOrExceptionEvaluation) {
            val schedulingZone = sanitizedAlarm.schedulingZone(ZoneId.systemDefault())
            val notBefore = if (notBeforeMillis > System.currentTimeMillis()) notBeforeMillis else System.currentTimeMillis()
            val notBeforeDate = Instant.ofEpochMilli(notBefore).atZone(schedulingZone).toLocalDate()
            val authorityWindow = try {
                holidayRepository.captureAuthorityWindow(
                    startDate = notBeforeDate,
                    endDateInclusive = notBeforeDate.plusDays(MAX_HOLIDAY_EVALUATION_WINDOW_DAYS - 1L)
                )
            } catch (e: Exception) {
                Log.e("AlarmScheduler", "Failed to capture holiday authority window for alarm ${sanitizedAlarm.id}; aborting schedule to fail-closed", e)
                return ScheduleOutcome.RegistrationFailed(sanitizedAlarm.id, e)
            }
            val classifier = authorityWindow.asLocalHolidayClassifier()
            val evaluated = occurrenceEvaluator.evaluateWithHolidayClassifier(
                alarm = sanitizedAlarm,
                fromEpochMs = notBefore,
                holidayClassifier = classifier,
                exceptions = exceptions,
                consumedOccurrenceKeys = consumedOccurrenceKeys(sanitizedAlarm, consumed, schedulingZone),
                evaluationZoneId = schedulingZone,
                allowHidePersonalRuntimeFeatures = true
            )
            if (evaluated != null && (evaluated.decision == OccurrenceDecision.NORMAL_TRIGGER || evaluated.decision == OccurrenceDecision.TIME_OVERRIDDEN)) {
                plannedDate = Instant.ofEpochMilli(evaluated.baseTriggerTimeEpochMs).atZone(schedulingZone).toLocalDate()
                evaluated.targetTriggerTimeEpochMs
            } else {
                0L
            }
        } else {
            val next = if (notBeforeMillis > System.currentTimeMillis()) {
                calculator.calculate(
                    sanitizedAlarm,
                    Instant.ofEpochMilli(notBeforeMillis).atZone(ZoneId.systemDefault())
                )
            } else {
                calculator.calculate(sanitizedAlarm)
            }
            skipConsumed(sanitizedAlarm, next, consumed)
        }
        if (triggerTime <= System.currentTimeMillis()) {
            val cancelled = cancelScheduledEntriesAssumingRecoveryLock(
                sanitizedAlarm.id,
                expectedRevision = originRevision,
                expectedGeneration = expectedGen,
                expectedRestoreEpoch = originEpochFence
            )
            if (!cancelled) {
                return ScheduleOutcome.RegistrationFailed(
                    sanitizedAlarm.id,
                    IllegalStateException("OS cancel failed")
                )
            }
            if (sanitizedAlarm.isRecurringSchedule) {
                if (routeAuthority.isOwnerRouteActive()) {
                    if (originRevision != null && originInstanceToken != null && originRestoreEpoch != null && originDefinitionRevision != null) {
                        repository.casUpdateNextTriggerInitialWithAuthority(sanitizedAlarm.id, 0, originRevision, originInstanceToken, originRestoreEpoch, originDefinitionRevision)
                    } else {
                        Log.w("AlarmScheduler", "Aborting zeroing for alarm ${sanitizedAlarm.id}: Owner route active but origin authority fingerprint incomplete")
                    }
                } else {
                    repository.updateNextTrigger(sanitizedAlarm.id, 0)
                }
            } else {
                if (routeAuthority.isOwnerRouteActive()) {
                    if (originRevision != null && originInstanceToken != null && originRestoreEpoch != null && originDefinitionRevision != null) {
                        repository.casSetEnabledWithStrictAuthority(sanitizedAlarm.id, enabled = false, nextTrigger = 0, originRevision, originInstanceToken, originRestoreEpoch, originDefinitionRevision)
                    } else {
                        Log.w("AlarmScheduler", "Aborting setEnabled(false) for alarm ${sanitizedAlarm.id}: Owner route active but origin authority fingerprint incomplete")
                    }
                } else {
                    repository.setEnabled(sanitizedAlarm.id, enabled = false, nextTrigger = 0)
                }
            }
            requestWidgetUpdateIfNeeded(requestWidgetUpdate)
            settleCancelled()
            if (projectToDirectBoot) runDirectBootProjectionHook("SCHEDULE_NO_NEXT_OCCURRENCE")
            return ScheduleOutcome.NoArm(sanitizedAlarm.id, "NO_NEXT_OCCURRENCE")
        }
        val settings = currentSettings

        val vacationAdjustment = VacationAlarmPolicy.adjustTrigger(
            alarm = sanitizedAlarm,
            initialTriggerTime = triggerTime,
            settings = settings,
            calculateFrom = { vacationing, from -> skipConsumed(vacationing, calculator.calculate(vacationing, from), consumed) }
        )
        triggerTime = vacationAdjustment.triggerTime
        if (sanitizedAlarm.isRecurringSchedule || isRepeatingNormalAlarm) {
            val date = plannedDate?.takeUnless { vacationAdjustment.skippedByVacation }
                ?: Instant.ofEpochMilli(triggerTime).atZone(sanitizedAlarm.schedulingZone(ZoneId.systemDefault())).toLocalDate()
            // The fire history can still rebuild this, so a failed write must not keep the alarm from being armed.
            if (!AlarmRuntimeState.saveOccurrenceDates(context, sanitizedAlarm, occurrences.copy(plannedAt = triggerTime, plannedDate = date))) {
                Log.w("AlarmScheduler", "Occurrence dates of alarm ${sanitizedAlarm.id} did not reach the disk")
            }
        }

        if (!isRepeatingNormalAlarm && sanitizedAlarm.skipOnHolidays && settings.holidayAutoSkipEnabled) {
            val holidayZone = sanitizedAlarm.schedulingZone(ZoneId.systemDefault())
            val triggerDate = Instant.ofEpochMilli(triggerTime)
                .atZone(holidayZone).toLocalDate()
            if (holidayRepository.isHoliday(triggerDate)) {
                val cancelled = cancelScheduledEntriesAssumingRecoveryLock(
                    sanitizedAlarm.id,
                    expectedRevision = originRevision,
                    expectedGeneration = expectedGen,
                    expectedRestoreEpoch = originEpochFence
                )
                if (!cancelled) {
                    return ScheduleOutcome.RegistrationFailed(
                        sanitizedAlarm.id,
                        IllegalStateException("OS cancel failed")
                    )
                }
                repository.updateNextTrigger(sanitizedAlarm.id, 0)
                requestWidgetUpdateIfNeeded(requestWidgetUpdate)
                settleCancelled()
                if (projectToDirectBoot) runDirectBootProjectionHook("SCHEDULE_HOLIDAY_SKIPPED")
                return ScheduleOutcome.NoArm(sanitizedAlarm.id, "HOLIDAY_SKIPPED")
            }
        }

        // The stored weather lead (KNO-76: not in this edition) is kept as data but never moves the time.
        return scheduleAtAssumingRecoveryLock(
            sanitizedAlarm,
            triggerTime,
            requestWidgetUpdate = requestWidgetUpdate,
            expectedRevision = originRevision,
            expectedInstanceToken = originInstanceToken,
            expectedRestoreEpoch = originRestoreEpoch,
            expectedDefinitionRevision = originDefinitionRevision,
            expectedMetaRestoreEpoch = originEpochFence,
            projectToDirectBoot = projectToDirectBoot,
            reassertSettled = reassertSettled
        )
    }

    suspend fun cancelSuspending(alarmId: Long): Boolean =
        withSchedulerRecoveryGate(
            onBlocked = { false }
        ) {
            val originAuthority = repository.getAuthorityByAlarmId(alarmId)
            val originRevision = originAuthority?.scheduleRevision
            val originEpochFence = currentRestoreEpochOrNull()?.takeIf { it > 0L }
            val cancelled = cancelScheduledEntriesAssumingRecoveryLock(
                alarmId = alarmId,
                includeFollowUpWorkers = true,
                expectedRevision = originRevision,
                expectedRestoreEpoch = originEpochFence
            )
            if (cancelled) {
                AlarmRuntimeState.clear(context, alarmId)
                WidgetUpdater.requestUpdate(context)
                runDirectBootProjectionHook("CANCEL_SUSPENDING", cancelledAlarmId = alarmId)
                updateReservationAlerts { ReservationAlerts.remove(context, alarmId) }
            }
            cancelled
        }

    fun cancel(alarmId: Long) {
        ScheduleAuthorityOwner.withAuthenticatedSyncRecoveryGate(
            context = context,
            onBlocked = { Unit }
        ) {
            val originAuthority = repository.getAuthorityByAlarmId(alarmId)
            val originRevision = originAuthority?.scheduleRevision
            val originEpochFence = currentRestoreEpochOrNull()?.takeIf { it > 0L }
            val cancelled = cancelScheduledEntriesAssumingRecoveryLock(
                alarmId = alarmId,
                includeFollowUpWorkers = true,
                expectedRevision = originRevision,
                expectedRestoreEpoch = originEpochFence
            )
            if (cancelled) {
                AlarmRuntimeState.clear(context, alarmId)
                WidgetUpdater.requestUpdate(context)
                runDirectBootProjectionHook("CANCEL", cancelledAlarmId = alarmId)
                updateReservationAlerts { ReservationAlerts.remove(context, alarmId) }
            }
        }
    }

    suspend fun scheduleSnooze(
        alarm: Alarm,
        customMinutes: Int? = null,
        expectedRevision: Long? = null,
        expectedInstanceToken: String? = null,
        expectedRestoreEpoch: Long? = null,
        expectedDefinitionRevision: Long? = null
    ): ScheduleOutcome =
        withSchedulerRecoveryGate(
            onBlocked = { ScheduleOutcome.NoArm(alarm.id, "RESTORE_PREPARED_FENCE") }
        ) {
            val sanitizedAlarm = alarm.sanitized()
            val originAuthority = if (!sanitizedAlarm.isQuickAlarm) repository.getAuthorityByAlarmId(sanitizedAlarm.id) else null
            val originEpochFence = currentRestoreEpochOrNull()?.takeIf { it > 0L }
            val minutes = customMinutes ?: alarm.snoozeDurationMinutes
            val snoozeTime = System.currentTimeMillis() + (minutes * 60 * 1000L)
            if (!canScheduleExactAlarms()) {
                val fireId = AlarmIncidentEvent.fireIdFor(sanitizedAlarm.id, snoozeTime)
                recordScheduleIncident(
                    alarmId = sanitizedAlarm.id,
                    fireId = fireId,
                    triggerTime = snoozeTime,
                    status = AlarmIncidentEvent.STATUS_FAILED,
                    reasonCode = "SNOOZE_EXACT_PERMISSION_REVOKED"
                )
                return@withSchedulerRecoveryGate ScheduleOutcome.PermissionBlocked(sanitizedAlarm.id, "SNOOZE_EXACT_PERMISSION_REVOKED")
            }
            scheduleAtAssumingRecoveryLock(
                alarm = alarm,
                triggerTime = snoozeTime,
                expectedRevision = expectedRevision ?: originAuthority?.scheduleRevision,
                expectedInstanceToken = expectedInstanceToken ?: originAuthority?.instanceToken,
                expectedRestoreEpoch = expectedRestoreEpoch ?: originAuthority?.restoreEpoch,
                expectedDefinitionRevision = expectedDefinitionRevision ?: originAuthority?.definitionRevision,
                expectedMetaRestoreEpoch = expectedRestoreEpoch?.takeIf { it > 0L } ?: originEpochFence
            )
        }

    internal suspend fun scheduleSnoozeAt(
        alarm: Alarm,
        snoozeAtMillis: Long,
        targetGen: com.sysadmindoc.alarmclock.service.AlarmGeneration? = null,
        expectedRevision: Long? = null,
        expectedInstanceToken: String? = null,
        expectedRestoreEpoch: Long? = null,
        expectedDefinitionRevision: Long? = null
    ): ScheduleOutcome = withSchedulerRecoveryGate(
        onBlocked = { ScheduleOutcome.NoArm(alarm.id, "RESTORE_PREPARED_FENCE") }
    ) {
        val sanitizedAlarm = alarm.sanitized()
        val originAuthority = if (!sanitizedAlarm.isQuickAlarm) repository.getAuthorityByAlarmId(sanitizedAlarm.id) else null
        val originEpochFence = currentRestoreEpochOrNull()?.takeIf { it > 0L }
        if (snoozeAtMillis <= System.currentTimeMillis()) {
            val fireId = AlarmIncidentEvent.fireIdFor(sanitizedAlarm.id, snoozeAtMillis)
            recordScheduleIncident(
                alarmId = sanitizedAlarm.id,
                fireId = fireId,
                triggerTime = snoozeAtMillis,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "SNOOZE_AT_INVALID_PAST_TARGET"
            )
            return@withSchedulerRecoveryGate ScheduleOutcome.NoArm(sanitizedAlarm.id, "SNOOZE_AT_INVALID_PAST_TARGET")
        }
        if (!canScheduleExactAlarms()) {
            val fireId = AlarmIncidentEvent.fireIdFor(sanitizedAlarm.id, snoozeAtMillis)
            recordScheduleIncident(
                alarmId = sanitizedAlarm.id,
                fireId = fireId,
                triggerTime = snoozeAtMillis,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "SNOOZE_AT_EXACT_PERMISSION_REVOKED"
            )
            return@withSchedulerRecoveryGate ScheduleOutcome.PermissionBlocked(sanitizedAlarm.id, "SNOOZE_AT_EXACT_PERMISSION_REVOKED")
        }
        scheduleAtAssumingRecoveryLock(
            alarm = alarm,
            triggerTime = snoozeAtMillis,
            targetGen = targetGen,
            expectedRevision = expectedRevision ?: originAuthority?.scheduleRevision,
            expectedInstanceToken = expectedInstanceToken ?: originAuthority?.instanceToken,
            expectedRestoreEpoch = expectedRestoreEpoch ?: originAuthority?.restoreEpoch,
            expectedDefinitionRevision = expectedDefinitionRevision ?: originAuthority?.definitionRevision,
            expectedMetaRestoreEpoch = expectedRestoreEpoch?.takeIf { it > 0L } ?: originEpochFence
        )
    }

    suspend fun reconcileRegistration(
        alarm: Alarm,
        targetTrigger: Long,
        isOsConfirmed: Boolean = false,
        expectedRevision: Long? = null,
        expectedInstanceToken: String? = null,
        expectedRestoreEpoch: Long? = null,
        expectedDefinitionRevision: Long? = null
    ): ScheduleOutcome = withSchedulerRecoveryGate(
        onBlocked = { ScheduleOutcome.NoArm(alarm.id, "RESTORE_PREPARED_FENCE") }
    ) {
        val sanitizedAlarm = alarm.sanitized()
        val originAuthority = if (!sanitizedAlarm.isQuickAlarm) repository.getAuthorityByAlarmId(sanitizedAlarm.id) else null
        val originEpochFence = currentRestoreEpochOrNull()?.takeIf { it > 0L }
        if (isOsConfirmed && sanitizedAlarm.nextTriggerTime == targetTrigger) {
            return@withSchedulerRecoveryGate ScheduleOutcome.Armed(sanitizedAlarm.id, targetTrigger)
        }
        scheduleAtAssumingRecoveryLock(
            alarm = sanitizedAlarm,
            triggerTime = targetTrigger,
            expectedRevision = expectedRevision ?: originAuthority?.scheduleRevision,
            expectedInstanceToken = expectedInstanceToken ?: originAuthority?.instanceToken,
            expectedRestoreEpoch = expectedRestoreEpoch ?: originAuthority?.restoreEpoch,
            expectedDefinitionRevision = expectedDefinitionRevision ?: originAuthority?.definitionRevision,
            expectedMetaRestoreEpoch = expectedRestoreEpoch?.takeIf { it > 0L } ?: originEpochFence
        )
    }

    internal suspend fun scheduleAt(
        alarm: Alarm,
        triggerTime: Long,
        requestWidgetUpdate: Boolean = true,
        targetGen: com.sysadmindoc.alarmclock.service.AlarmGeneration? = null,
        expectedRevision: Long? = null,
        expectedInstanceToken: String? = null,
        expectedRestoreEpoch: Long? = null,
        expectedDefinitionRevision: Long? = null
    ): ScheduleOutcome = reportingReservation(alarm) {
        withSchedulerRecoveryGate(
            onBlocked = { ScheduleOutcome.NoArm(alarm.id, "RESTORE_PREPARED_FENCE") }
        ) {
            scheduleAtAssumingRecoveryLock(
                alarm = alarm,
                triggerTime = triggerTime,
                requestWidgetUpdate = requestWidgetUpdate,
                targetGen = targetGen,
                expectedRevision = expectedRevision,
                expectedInstanceToken = expectedInstanceToken,
                expectedRestoreEpoch = expectedRestoreEpoch,
                expectedDefinitionRevision = expectedDefinitionRevision,
                expectedMetaRestoreEpoch = expectedRestoreEpoch?.takeIf { it > 0L }
            )
        }
    }

    private suspend fun scheduleAtAssumingRecoveryLock(
        alarm: Alarm,
        triggerTime: Long,
        requestWidgetUpdate: Boolean = true,
        targetGen: com.sysadmindoc.alarmclock.service.AlarmGeneration? = null,
        expectedRevision: Long? = null,
        expectedInstanceToken: String? = null,
        expectedRestoreEpoch: Long? = null,
        expectedDefinitionRevision: Long? = null,
        expectedMetaRestoreEpoch: Long? = null,
        requireDbPresence: Boolean = false,
        projectToDirectBoot: Boolean = true,
        reassertSettled: Boolean = false
    ): ScheduleOutcome {
        val sanitizedAlarm = alarm.sanitized()
        if (!canScheduleExactAlarms()) {
            requestWidgetUpdateIfNeeded(requestWidgetUpdate)
            return ScheduleOutcome.PermissionBlocked(sanitizedAlarm.id, "EXACT_ALARM_PERMISSION_REVOKED")
        }
        if (preferencesManager.getCurrentSettings().isPaused()) {
            requestWidgetUpdateIfNeeded(requestWidgetUpdate)
            return ScheduleOutcome.NoArm(sanitizedAlarm.id, "PAUSED")
        }

        val effectiveMetaRestoreEpoch = (expectedMetaRestoreEpoch
            ?: expectedRestoreEpoch?.takeIf { currentRestoreEpochOrNull() != null }
            ?: currentRestoreEpochOrNull())?.takeIf { it > 0L }

        val slotOutcome = withMainSlotLock(sanitizedAlarm.id) {
            val currentDbAlarm = repository.getById(sanitizedAlarm.id)
            if (currentDbAlarm == null && requireDbPresence && !sanitizedAlarm.isQuickAlarm) {
                Log.i("AlarmScheduler", "Aborting stale scheduleAt for alarm ${sanitizedAlarm.id}: alarm missing from DB")
                return@withMainSlotLock ScheduleOutcome.NoArm(sanitizedAlarm.id, "MISSING_ALARM")
            }
            if (currentDbAlarm != null && !sanitizedAlarm.isQuickAlarm) {
                if (!currentDbAlarm.isEnabled) {
                    Log.i("AlarmScheduler", "Aborting stale scheduleAt for alarm ${sanitizedAlarm.id}: alarm is disabled or deleted in DB")
                    return@withMainSlotLock ScheduleOutcome.NoArm(sanitizedAlarm.id, "DISABLED")
                }
                if (currentDbAlarm.generation > sanitizedAlarm.generation) {
                    Log.i("AlarmScheduler", "Aborting stale scheduleAt for alarm ${sanitizedAlarm.id}: current DB generation ${currentDbAlarm.generation} > requested generation ${sanitizedAlarm.generation}")
                    return@withMainSlotLock ScheduleOutcome.RegistrationFailed(sanitizedAlarm.id, IllegalStateException("Stale scheduleAt: generation mismatch"))
                }
                if (currentDbAlarm.generation == sanitizedAlarm.generation && currentDbAlarm.revision > sanitizedAlarm.revision) {
                    Log.i("AlarmScheduler", "Aborting stale scheduleAt for alarm ${sanitizedAlarm.id}: current DB revision ${currentDbAlarm.revision} > requested revision ${sanitizedAlarm.revision}")
                    return@withMainSlotLock ScheduleOutcome.RegistrationFailed(sanitizedAlarm.id, IllegalStateException("Stale scheduleAt: revision mismatch"))
                }
            }
            if (effectiveMetaRestoreEpoch != null) {
                val currentMetaEpoch = currentRestoreEpochOrNull()
                if (currentMetaEpoch == null || currentMetaEpoch != effectiveMetaRestoreEpoch) {
                    Log.i("AlarmScheduler", "Aborting stale scheduleAt for alarm ${sanitizedAlarm.id}: restoreEpoch $currentMetaEpoch != expected $effectiveMetaRestoreEpoch")
                    return@withMainSlotLock ScheduleOutcome.RegistrationFailed(sanitizedAlarm.id, IllegalStateException("Stale scheduleAt: restoreEpoch mismatch"))
                }
            }
            validateCallerAuthorityExpectationsIfLegacy(
                alarm = sanitizedAlarm,
                expectedRevision = expectedRevision,
                expectedInstanceToken = expectedInstanceToken,
                expectedRestoreEpoch = expectedRestoreEpoch,
                expectedDefinitionRevision = expectedDefinitionRevision
            )?.let { return@withMainSlotLock it }

            val previousTrigger = currentDbAlarm?.nextTriggerTime ?: 0L

            if (targetGen != null) {
                val currentDbTrigger = repository.getById(sanitizedAlarm.id)?.nextTriggerTime ?: 0L
                val activeSettings = preferencesManager.getCachedSettings()

                val isActiveFiringSession = activeSettings.activeAlarmId == targetGen.alarmId &&
                    activeSettings.activeAlarmScheduledAt == targetGen.scheduledAt &&
                    activeSettings.activeAlarmFireId == targetGen.fireId &&
                    activeSettings.activeAlarmState == "FIRING"

                if (!isActiveFiringSession && currentDbTrigger > 0L) {
                    if (currentDbTrigger > targetGen.scheduledAt) {
                        Log.i("AlarmScheduler", "Aborting stale scheduleAt for alarm ${sanitizedAlarm.id}: targetGen $targetGen is older than current DB trigger $currentDbTrigger")
                        return@withMainSlotLock ScheduleOutcome.RegistrationFailed(sanitizedAlarm.id, IllegalStateException("Stale scheduleAt: targetGen older than current DB trigger"))
                    }
                    if (currentDbTrigger == targetGen.scheduledAt) {
                        val currentFireId = AlarmIncidentEvent.fireIdFor(sanitizedAlarm.id, currentDbTrigger)
                        if (targetGen.fireId != currentFireId) {
                            Log.i("AlarmScheduler", "Aborting stale scheduleAt for alarm ${sanitizedAlarm.id}: targetGen fireId ${targetGen.fireId} does not match current DB fireId $currentFireId")
                            return@withMainSlotLock ScheduleOutcome.RegistrationFailed(sanitizedAlarm.id, IllegalStateException("Stale scheduleAt: fireId mismatch"))
                        }
                    }
                }
            }

            // A Quick alarm has no ledger row on any route; its snooze is written and registered as on the legacy route.
            val ledgerOwned = routeAuthority.isOwnerRouteActive() && !sanitizedAlarm.isQuickAlarm
            if (ledgerOwned) {
                val hasFullFingerprint = expectedRevision != null &&
                    expectedInstanceToken != null &&
                    expectedRestoreEpoch != null &&
                    expectedDefinitionRevision != null
                if (!hasFullFingerprint) {
                    Log.w("AlarmScheduler", "Aborting initial write for alarm ${sanitizedAlarm.id}: Owner route active but authority fingerprint incomplete")
                    return@withMainSlotLock ScheduleOutcome.RegistrationFailed(sanitizedAlarm.id, IllegalStateException("Authority fingerprint incomplete"))
                }
                val initialRows = repository.casUpdateNextTriggerInitialWithAuthority(
                    id = sanitizedAlarm.id,
                    newTrigger = triggerTime,
                    expectedRevision = expectedRevision,
                    instanceToken = expectedInstanceToken,
                    restoreEpoch = expectedRestoreEpoch,
                    definitionRevision = expectedDefinitionRevision
                )
                if (initialRows == 0) {
                    Log.i("AlarmScheduler", "Aborting initial write for alarm ${sanitizedAlarm.id}: authority fingerprint mismatch or successor B intervened")
                    return@withMainSlotLock ScheduleOutcome.RegistrationFailed(sanitizedAlarm.id, IllegalStateException("Authority fingerprint mismatch"))
                }
            } else {
                repository.updateNextTrigger(sanitizedAlarm.id, triggerTime)
            }

            val currentDbTrigger = repository.getById(sanitizedAlarm.id)?.nextTriggerTime
            if (currentDbTrigger != null && currentDbTrigger != triggerTime) {
                Log.i("AlarmScheduler", "Aborting OS registration for alarm ${sanitizedAlarm.id}: nextTriggerTime updated to $currentDbTrigger while operation for $triggerTime was in-flight")
                repository.casUpdateNextTrigger(id = sanitizedAlarm.id, expectedTrigger = triggerTime, newTrigger = previousTrigger)
                return@withMainSlotLock ScheduleOutcome.RegistrationFailed(sanitizedAlarm.id, IllegalStateException("nextTriggerTime updated while operation in-flight"))
            }

            testOnPreOsRegistrationBarrier?.invoke(sanitizedAlarm.id, triggerTime)

            val postBarrierAlarm = repository.getById(sanitizedAlarm.id)
            if (postBarrierAlarm == null && requireDbPresence && !sanitizedAlarm.isQuickAlarm) {
                Log.i("AlarmScheduler", "Aborting OS registration for alarm ${sanitizedAlarm.id}: DB alarm missing while operation was in-flight")
                return@withMainSlotLock ScheduleOutcome.NoArm(sanitizedAlarm.id, "MISSING_ALARM")
            }
            if (postBarrierAlarm != null && !sanitizedAlarm.isQuickAlarm) {
                if (!postBarrierAlarm.isEnabled) {
                    Log.i("AlarmScheduler", "Aborting OS registration for alarm ${sanitizedAlarm.id}: DB alarm became disabled while operation was in-flight")
                    return@withMainSlotLock ScheduleOutcome.RegistrationFailed(sanitizedAlarm.id, IllegalStateException("DB alarm disabled while operation in-flight"))
                }
                if (postBarrierAlarm.generation > sanitizedAlarm.generation) {
                    Log.i("AlarmScheduler", "Aborting OS registration for alarm ${sanitizedAlarm.id}: DB generation advanced to ${postBarrierAlarm.generation} while operation was in-flight")
                    return@withMainSlotLock ScheduleOutcome.RegistrationFailed(sanitizedAlarm.id, IllegalStateException("DB generation advanced while operation in-flight"))
                }
                if (postBarrierAlarm.generation == sanitizedAlarm.generation && postBarrierAlarm.revision > sanitizedAlarm.revision) {
                    Log.i("AlarmScheduler", "Aborting OS registration for alarm ${sanitizedAlarm.id}: DB revision advanced to ${postBarrierAlarm.revision} while operation was in-flight")
                    return@withMainSlotLock ScheduleOutcome.RegistrationFailed(sanitizedAlarm.id, IllegalStateException("DB revision advanced while operation in-flight"))
                }
            }
            if (effectiveMetaRestoreEpoch != null) {
                val postBarrierEpoch = currentRestoreEpochOrNull()
                if (postBarrierEpoch == null || postBarrierEpoch != effectiveMetaRestoreEpoch) {
                    Log.i("AlarmScheduler", "Aborting OS registration for alarm ${sanitizedAlarm.id}: restoreEpoch advanced from $effectiveMetaRestoreEpoch to $postBarrierEpoch")
                    if (!routeAuthority.isOwnerRouteActive()) {
                        repository.casUpdateNextTrigger(id = sanitizedAlarm.id, expectedTrigger = triggerTime, newTrigger = previousTrigger)
                    }
                    return@withMainSlotLock ScheduleOutcome.RegistrationFailed(sanitizedAlarm.id, IllegalStateException("restoreEpoch advanced while operation in-flight"))
                }
            }
            validateCallerAuthorityExpectationsIfLegacy(
                alarm = sanitizedAlarm,
                expectedRevision = expectedRevision,
                expectedInstanceToken = expectedInstanceToken,
                expectedRestoreEpoch = expectedRestoreEpoch,
                expectedDefinitionRevision = expectedDefinitionRevision
            )?.let { rejection ->
                if (!routeAuthority.isOwnerRouteActive()) {
                    repository.casUpdateNextTrigger(id = sanitizedAlarm.id, expectedTrigger = triggerTime, newTrigger = previousTrigger)
                }
                return@withMainSlotLock rejection
            }

            var acceptedRevision: Long? = null
            var registrationCause: Throwable? = null
            val success = try {
                scheduleAlarmClock(
                    alarmId = sanitizedAlarm.id,
                    triggerTime = triggerTime,
                    expectedRevision = expectedRevision,
                    expectedGeneration = sanitizedAlarm.generation,
                    expectedAlarmRevision = sanitizedAlarm.revision,
                    expectedRestoreEpoch = effectiveMetaRestoreEpoch,
                    reassertSettled = reassertSettled,
                    onAccepted = { acceptedRevision = it }
                )
            } catch (e: Exception) {
                Log.e("AlarmScheduler", "OS AlarmManager registration threw exception for alarm ${sanitizedAlarm.id}", e)
                registrationCause = e
                false
            }
            if (!success) {
                if (expectedRevision != null && expectedInstanceToken != null && expectedRestoreEpoch != null && expectedDefinitionRevision != null) {
                    val rowsUpdated = repository.casUpdateNextTriggerWithStrictAuthority(
                        id = sanitizedAlarm.id,
                        expectedTrigger = triggerTime,
                        newTrigger = previousTrigger,
                        expectedRevision = expectedRevision,
                        instanceToken = expectedInstanceToken,
                        restoreEpoch = expectedRestoreEpoch,
                        definitionRevision = expectedDefinitionRevision
                    )
                    if (rowsUpdated > 0) {
                        requestWidgetUpdateIfNeeded(requestWidgetUpdate)
                        try { syncBedtimeDndRule() } catch (e: Exception) { Log.w("AlarmScheduler", "Failed syncBedtimeDndRule for alarm ${sanitizedAlarm.id}", e) }
                    } else {
                        Log.i("AlarmScheduler", "Atomic CAS rollback rejected expected rev $expectedRevision for alarm ${sanitizedAlarm.id}: strict authority fingerprint mismatch or successor B intervened")
                    }
                } else if (!ledgerOwned) {
                    val rowsUpdated = repository.casUpdateNextTrigger(
                        id = sanitizedAlarm.id,
                        expectedTrigger = triggerTime,
                        newTrigger = previousTrigger
                    )
                    if (rowsUpdated > 0) {
                        requestWidgetUpdateIfNeeded(requestWidgetUpdate)
                        try { syncBedtimeDndRule() } catch (e: Exception) { Log.w("AlarmScheduler", "Failed syncBedtimeDndRule for alarm ${sanitizedAlarm.id}", e) }
                    } else {
                        Log.i("AlarmScheduler", "LEGACY_ONLY CAS rollback rejected for alarm ${sanitizedAlarm.id}: successor modified nextTriggerTime")
                    }
                } else {
                    Log.i("AlarmScheduler", "Incomplete authority fingerprint for alarm ${sanitizedAlarm.id}; suppressing destructive compensation")
                }
                return@withMainSlotLock if (registrationCause is SecurityException) {
                    ScheduleOutcome.PermissionBlocked(sanitizedAlarm.id, "EXACT_ALARM_PERMISSION_REVOKED")
                } else {
                    ScheduleOutcome.RegistrationFailed(
                        sanitizedAlarm.id,
                        registrationCause ?: IllegalStateException("OS AlarmManager registration unfulfilled")
                    )
                }
            }
            settleLedgerAfterLegacy(
                sanitizedAlarm.id, expectedRevision, expectedInstanceToken, expectedRestoreEpoch, expectedDefinitionRevision, triggerTime
            )
            val resolvedEpoch = effectiveMetaRestoreEpoch ?: (currentRestoreEpochOrNull() ?: 0L)
            val postOsAlarm = repository.getById(sanitizedAlarm.id)
            val stillValidForSupportingEffects = (postOsAlarm == null && !requireDbPresence) ||
                sanitizedAlarm.isQuickAlarm ||
                (postOsAlarm != null &&
                    postOsAlarm.isEnabled &&
                    postOsAlarm.generation == sanitizedAlarm.generation &&
                    postOsAlarm.revision == sanitizedAlarm.revision)
            if (stillValidForSupportingEffects) {
                saveDirectBootV1(sanitizedAlarm, triggerTime)
                try {
                    val watchdog = if (routeAuthority.isOwnerRouteActive()) {
                        val current = repository.getAuthorityByAlarmId(sanitizedAlarm.id)
                        OwnerWorkIdentity.settledWatchdog(current, sanitizedAlarm.id, triggerTime, resolvedEpoch)
                            ?.takeIf { it.scheduleRevision == acceptedRevision &&
                                it.instanceToken == expectedInstanceToken &&
                                current?.definitionRevision == expectedDefinitionRevision }
                    } else null
                    scheduleSupportingWork(
                        watchdog = watchdog,
                        alarm = sanitizedAlarm,
                        triggerTime = triggerTime,
                        restoreEpoch = resolvedEpoch,
                        expectedRevision = expectedRevision
                    )
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w("AlarmScheduler", "Failed scheduleSupportingWork for alarm ${sanitizedAlarm.id}", e)
                }
            } else {
                Log.i("AlarmScheduler", "Withholding supporting work & DirectBoot save for alarm ${sanitizedAlarm.id}: DB changed post-OS")
            }
            requestWidgetUpdateIfNeeded(requestWidgetUpdate)
            try { syncBedtimeDndRule() } catch (e: Exception) { Log.w("AlarmScheduler", "Failed syncBedtimeDndRule for alarm ${sanitizedAlarm.id}", e) }
            ScheduleOutcome.Armed(sanitizedAlarm.id, triggerTime)
        }
        if (projectToDirectBoot && slotOutcome is ScheduleOutcome.Armed) {
            replenishDirectBootV1Snapshot(replaceLater = true, skipBusy = true)
            runDirectBootProjectionHook("SCHEDULE_AT")
        }
        return slotOutcome
    }

    private suspend fun validateCallerAuthorityExpectationsIfLegacy(
        alarm: Alarm,
        expectedRevision: Long?,
        expectedInstanceToken: String?,
        expectedRestoreEpoch: Long?,
        expectedDefinitionRevision: Long?
    ): ScheduleOutcome.RegistrationFailed? {
        if (routeAuthority.isOwnerRouteActive() || alarm.isQuickAlarm) return null
        val hasAnyExpectation = expectedRevision != null ||
            expectedInstanceToken != null ||
            expectedRestoreEpoch != null ||
            expectedDefinitionRevision != null
        if (!hasAnyExpectation) return null

        val currentAuth = repository.getAuthorityByAlarmId(alarm.id)
        if (currentAuth == null) {
            if (expectedInstanceToken != null || expectedRevision != null || expectedDefinitionRevision != null) {
                Log.i("AlarmScheduler", "Aborting stale scheduleAt for alarm ${alarm.id}: ScheduleAuthority missing while authority expectations were supplied")
                return ScheduleOutcome.RegistrationFailed(alarm.id, IllegalStateException("Stale scheduleAt: authority missing"))
            }
            return null
        }
        if (expectedInstanceToken != null && currentAuth.instanceToken != expectedInstanceToken) {
            Log.i("AlarmScheduler", "Aborting stale scheduleAt for alarm ${alarm.id}: instanceToken mismatch")
            return ScheduleOutcome.RegistrationFailed(alarm.id, IllegalStateException("Stale scheduleAt: authority instanceToken mismatch"))
        }
        if (expectedRestoreEpoch != null && expectedRestoreEpoch > 0L && currentAuth.restoreEpoch != expectedRestoreEpoch) {
            Log.i("AlarmScheduler", "Aborting stale scheduleAt for alarm ${alarm.id}: authority restoreEpoch ${currentAuth.restoreEpoch} != expected $expectedRestoreEpoch")
            return ScheduleOutcome.RegistrationFailed(alarm.id, IllegalStateException("Stale scheduleAt: authority restoreEpoch mismatch"))
        }
        if (expectedRevision != null && currentAuth.scheduleRevision != expectedRevision) {
            Log.i("AlarmScheduler", "Aborting stale scheduleAt for alarm ${alarm.id}: scheduleRevision ${currentAuth.scheduleRevision} != expected $expectedRevision")
            return ScheduleOutcome.RegistrationFailed(alarm.id, IllegalStateException("Stale scheduleAt: authority revision mismatch"))
        }
        if (expectedDefinitionRevision != null && currentAuth.definitionRevision != expectedDefinitionRevision) {
            Log.i("AlarmScheduler", "Aborting stale scheduleAt for alarm ${alarm.id}: definitionRevision ${currentAuth.definitionRevision} != expected $expectedDefinitionRevision")
            return ScheduleOutcome.RegistrationFailed(alarm.id, IllegalStateException("Stale scheduleAt: authority definitionRevision mismatch"))
        }
        return null
    }

    suspend fun rescheduleAll(forceRecalculate: Boolean = false) {
        try {
            if (rescheduleAllInBatches(forceRecalculate = forceRecalculate).failedCount > 0) retryReservations()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            retryReservations()
            throw e
        }
    }

    suspend fun rescheduleAllInBatches(
        forceRecalculate: Boolean = false,
        batchSize: Int = 25,
        onlyAlarmId: Long? = null
    ): ScheduleOutcome.BatchResult {
        return withSchedulerRecoveryGate(
            onBlocked = {
                ScheduleOutcome.BatchResult(
                    armedCount = 0,
                    blockedCount = 1,
                    failedCount = 0,
                    noArmCount = 0,
                    outcomes = emptyMap()
                )
            }
        ) {
            val zonePass = beginZonePass()
            try { rescheduleAllInBatchesAssumingRecoveryLock(
                forceRecalculate = forceRecalculate || zonePass.changed,
                batchSize = batchSize,
                onlyAlarmId = onlyAlarmId,
                zonePass = zonePass
            ).let { result ->
                val unrecorded = if (onlyAlarmId == null) finishZonePass(zonePass, result.outcomes.values) else null
                if (unrecorded == null) result else result.withAdmissionOutcomes(mapOf(ZONE_RECORD_OUTCOME_ID to unrecorded))
            } } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                reportIfAlarmsUnreadable()
                throw e
            }
        }
    }

    private fun legacyV1OneShotCeSettlementReason(generation: Int, restoreEpoch: Long?): String =
        "LEGACY_V1_ONE_SHOT_CE_SETTLED_GEN_${generation}_EPOCH_${restoreEpoch ?: 0L}"

    private suspend fun recordLegacyV1OneShotCeSettlementWitness(
        alarm: Alarm,
        firedTriggerTime: Long,
        restoreEpoch: Long?
    ) {
        alarmIncidentRepository.record(
            alarmId = alarm.id,
            fireId = AlarmIncidentEvent.fireIdFor(alarm.id, firedTriggerTime),
            scheduledAt = firedTriggerTime,
            type = AlarmIncidentEvent.TYPE_SCHEDULE,
            status = AlarmIncidentEvent.STATUS_SUCCEEDED,
            reasonCode = legacyV1OneShotCeSettlementReason(alarm.generation, restoreEpoch),
            source = "AlarmScheduler"
        )
    }

    private suspend fun hasLegacyV1OneShotCeSettlementWitness(
        alarmId: Long,
        firedTriggerTime: Long,
        generation: Int,
        restoreEpoch: Long?
    ): Boolean {
        val expectedReason = legacyV1OneShotCeSettlementReason(generation, restoreEpoch)
        return try {
            val incidentDao = repository.database.alarmIncidentEventDao()
            incidentDao.findSucceededIncidentsByOccurrence(alarmId, firedTriggerTime).any { event ->
                event.type == AlarmIncidentEvent.TYPE_SCHEDULE &&
                    event.status == AlarmIncidentEvent.STATUS_SUCCEEDED &&
                    event.reasonCode == expectedReason
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Throwable) {
            try {
                alarmIncidentRepository.getRecent(100).any { event ->
                    event.alarmId == alarmId &&
                        event.scheduledAt == firedTriggerTime &&
                        event.type == AlarmIncidentEvent.TYPE_SCHEDULE &&
                        event.status == AlarmIncidentEvent.STATUS_SUCCEEDED &&
                        event.reasonCode == expectedReason
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Throwable) {
                false
            }
        }
    }

    /**
     * True when DirectBoot V2 rang the occurrence planned for [plannedAt]. Before the unlock V2 may have moved it to a
     * new device zone, so an ordinary time also counts when it rang at the same local date and time of another offset.
     */
    private suspend fun rungByDirectBootV2(alarm: Alarm, plannedAt: Long, now: Long): Boolean {
        if (!v2RegistrationCapableProvider()) return false
        val rung = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            repository.database.directBootOccurrenceReceiptDao().findByAlarmId(alarm.id)
        }.filter { it.generation == alarm.generation && it.consumerOutcome == "CONSUMED_DELIVERED" }.map { it.triggerTime } +
            (com.sysadmindoc.alarmclock.directboot.DirectBootDeliveryLedger.readUnacknowledgedRecords(context) as?
                com.sysadmindoc.alarmclock.directboot.LedgerStorageState.ValidWithRecords)?.records.orEmpty().filter {
                it.alarmId == alarm.id && it.generation == alarm.generation && it.kind == Alarm.KIND_NORMAL &&
                    it.provenance != com.sysadmindoc.alarmclock.directboot.DirectBootDeliveryRecord.PROVENANCE_LEGACY_DELIVERY
            }.map { it.triggerTime }
        if (plannedAt <= now && plannedAt in rung) return true
        if (alarm.usesFixedTimezone || alarm.solarOffsetMinutes != 0) return false
        val zone = storedZone(context, KEY_ZONE_APPLIED) ?: return false
        val local = Instant.ofEpochMilli(plannedAt).atZone(zone).toLocalDate().atTime(alarm.time)
        if (instantOf(local.toLocalDate(), alarm.time, zone) != plannedAt) return false
        return rung.any { at ->
            val offset = local.toInstant(java.time.ZoneOffset.UTC).toEpochMilli() - at
            at <= now && offset % (15 * 60_000L) == 0L && offset in -12 * 3_600_000L..14 * 3_600_000L
        }
    }

    /**
     * A one-time alarm that DirectBoot V2 rang before the unlock is over; otherwise its next time would be tomorrow.
     * The evidence is the handed-over receipt or, until then, the delivery record. Does nothing while V2 is disabled.
     */
    private suspend fun settleOneTimeRungByDirectBootV2(alarm: Alarm, now: Long): ScheduleOutcome? {
        if (!v2RegistrationCapableProvider()) return null
        val rangAt = alarm.nextTriggerTime
        if (alarm.isRecurringSchedule || alarm.isQuickAlarm || rangAt <= 0L) return null
        if (!rungByDirectBootV2(alarm, rangAt, now)) return null
        repository.setEnabled(alarm.id, enabled = false, nextTrigger = 0)
        val cancelled = cancelScheduledEntriesAssumingRecoveryLock(
            alarmId = alarm.id,
            expectedGeneration = alarm.generation.takeIf { it > 0 },
            expectedMaxNextTrigger = rangAt,
            expectedRestoreEpoch = currentRestoreEpochOrNull()
        )
        return if (cancelled) ScheduleOutcome.NoArm(alarm.id, "ONE_SHOT_CONSUMED")
        else ScheduleOutcome.RegistrationFailed(alarm.id, IllegalStateException("OS cancel failed for a one-time alarm that already rang"))
    }

    private suspend fun rescheduleAllInBatchesAssumingRecoveryLock(
        forceRecalculate: Boolean = false,
        batchSize: Int = 25,
        onlyAlarmId: Long? = null,
        zonePass: ZonePass
    ): ScheduleOutcome.BatchResult {
        val now = System.currentTimeMillis()
        val enabledAlarms = repository.getEnabledNormalAlarms()
        val safeBatchSize = batchSize.coerceAtLeast(1)
        val outcomesMap = mutableMapOf<Long, ScheduleOutcome>()
        var armed = 0
        var blocked = 0
        var failed = 0
        var noArm = 0

        val preBatchSnapshot = DirectBootAlarmCache.read(context)
        val enabledIds = enabledAlarms.map { it.id }.toSet()
        if (enabledAlarms.isEmpty() || (preBatchSnapshot != null && preBatchSnapshot.alarmId !in enabledIds)) {
            if (preBatchSnapshot != null) {
                DirectBootAlarmCache.removeIfMatchesWithOutcome(context, preBatchSnapshot.alarmId, preBatchSnapshot)
            } else {
                DirectBootAlarmCache.clear(context)
            }
        }
        DirectBootAlarmCache.readArmedFallback(context)?.takeIf { it.alarmId !in enabledIds }
            ?.let { DirectBootAlarmCache.cancelSnapshot(context, it) }
        enabledAlarms.filter { onlyAlarmId == null || it.id == onlyAlarmId }.chunked(safeBatchSize).forEach { batch ->
            batch.forEach { alarm -> try {
                val settlementOutcome: ScheduleOutcome? = withMainSlotLock(alarm.id) {
                    val freshAlarm = repository.getById(alarm.id)
                        ?: return@withMainSlotLock ScheduleOutcome.NoArm(alarm.id, "MISSING_ALARM")
                    if (!freshAlarm.isEnabled) {
                        return@withMainSlotLock ScheduleOutcome.NoArm(alarm.id, "ALREADY_DISABLED")
                    }
                    when (val markerInspection = DirectBootAlarmCache.inspectFiredOneShotMarker(context, freshAlarm, now)) {
                        is DirectBootAlarmCache.FiredOneShotMarkerInspection.NotMatched ->
                            settleOneTimeRungByDirectBootV2(freshAlarm, now)
                        is DirectBootAlarmCache.FiredOneShotMarkerInspection.ReadFailed -> {
                            Log.w(
                                "AlarmScheduler",
                                "Fail-closed reading DE fired one-shot marker for alarm ${freshAlarm.id}; preserving state for retry",
                                markerInspection.cause
                            )
                            ScheduleOutcome.RegistrationFailed(freshAlarm.id, markerInspection.cause)
                        }
                        is DirectBootAlarmCache.FiredOneShotMarkerInspection.Matched -> {
                            val marker = markerInspection.match
                            val eligibility = DirectBootAlarmCache.classifyFiredOutputStatus(marker.outputStatus)
                            val deferredOutcome: ScheduleOutcome? = when (eligibility) {
                                DirectBootAlarmCache.FiredMarkerSettlementEligibility.DELIVERED_CONSUMED -> null
                                DirectBootAlarmCache.FiredMarkerSettlementEligibility.OUTPUT_START_FAILED -> {
                                    val deliveryCount = alarmIncidentRepository.occurrenceDeliveryCount(
                                        freshAlarm.id,
                                        marker.firedTriggerTime
                                    )
                                    val repeatMissedEnabled = preferencesManager.getCurrentSettings().repeatMissedAlarms
                                    val age = now - marker.firedTriggerTime
                                    if (deliveryCount == 0 && repeatMissedEnabled && age <= FireWatchdogPolicy.MAX_AGE_MS) {
                                        Log.i(
                                            "AlarmScheduler",
                                            "Deferring one-shot settlement for alarm ${freshAlarm.id} @ ${marker.firedTriggerTime}: BFU OUTPUT_START_FAILED rescue pending"
                                        )
                                        ScheduleOutcome.NoArm(freshAlarm.id, "ONE_SHOT_OUTPUT_FAILED_RESCUE_PENDING")
                                    } else {
                                        null
                                    }
                                }
                                DirectBootAlarmCache.FiredMarkerSettlementEligibility.OUTPUT_STATUS_UNKNOWN -> {
                                    val deliveryCount = alarmIncidentRepository.occurrenceDeliveryCount(
                                        freshAlarm.id,
                                        marker.firedTriggerTime
                                    )
                                    if (deliveryCount == 0) {
                                        Log.i(
                                            "AlarmScheduler",
                                            "Deferring one-shot settlement for alarm ${freshAlarm.id} @ ${marker.firedTriggerTime}: BFU OUTPUT_STATUS_UNKNOWN retained (SAFE_DEFER_AND_RETAIN)"
                                        )
                                        ScheduleOutcome.NoArm(freshAlarm.id, "ONE_SHOT_OUTPUT_STATUS_UNKNOWN_DEFERRED")
                                    } else {
                                        null
                                    }
                                }
                            }
                            if (deferredOutcome != null) {
                                return@withMainSlotLock deferredOutcome
                            }
                            val settledInCe = try {
                                repository.setEnabled(freshAlarm.id, enabled = false, nextTrigger = 0)
                                true
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                throw e
                            } catch (t: Throwable) {
                                Log.w(
                                    "AlarmScheduler",
                                    "CE setEnabled(false) failed during DE fired one-shot settlement for alarm ${freshAlarm.id}; preserving DE fired marker for retry",
                                    t
                                )
                                false
                            }
                            if (!settledInCe) {
                                return@withMainSlotLock ScheduleOutcome.RegistrationFailed(
                                    freshAlarm.id,
                                    IllegalStateException("CE setEnabled(false) failed while settling DE fired one-shot marker")
                                )
                            }
                            val currentEpoch = currentRestoreEpochOrNull()
                            recordLegacyV1OneShotCeSettlementWitness(
                                alarm = freshAlarm,
                                firedTriggerTime = marker.firedTriggerTime,
                                restoreEpoch = currentEpoch
                            )
                            val osCancelled = cancelScheduledEntriesAssumingRecoveryLock(
                                alarmId = freshAlarm.id,
                                expectedGeneration = freshAlarm.generation.takeIf { it > 0 },
                                expectedMaxNextTrigger = marker.firedTriggerTime,
                                expectedRestoreEpoch = currentEpoch
                            )
                            if (!osCancelled) {
                                Log.w(
                                    "AlarmScheduler",
                                    "OS cancel failed during DE fired one-shot settlement for alarm ${freshAlarm.id}; preserving DE fired marker for retry"
                                )
                                return@withMainSlotLock ScheduleOutcome.RegistrationFailed(
                                    freshAlarm.id,
                                    IllegalStateException("OS cancel failed while settling DE fired one-shot marker")
                                )
                            }
                            when (val clearResult = DirectBootAlarmCache.clearFiredOneShotMarkerIfMatches(context, marker)) {
                                DirectBootAlarmCache.FiredOneShotMarkerClearResult.Cleared,
                                DirectBootAlarmCache.FiredOneShotMarkerClearResult.AlreadyAbsent ->
                                    ScheduleOutcome.NoArm(freshAlarm.id, "ONE_SHOT_CONSUMED")
                                is DirectBootAlarmCache.FiredOneShotMarkerClearResult.ConcurrentDrift -> {
                                    Log.i(
                                        "AlarmScheduler",
                                        "Preserved drifted DE fired marker during one-shot settlement for alarm ${freshAlarm.id}: $clearResult"
                                    )
                                    ScheduleOutcome.NoArm(freshAlarm.id, "ONE_SHOT_CONCURRENT_DRIFT_PRESERVED")
                                }
                                is DirectBootAlarmCache.FiredOneShotMarkerClearResult.ReadFailed -> {
                                    Log.w(
                                        "AlarmScheduler",
                                        "DE fired marker read failed during CAS clear for alarm ${freshAlarm.id}; preserving retryability",
                                        clearResult.cause
                                    )
                                    ScheduleOutcome.RegistrationFailed(freshAlarm.id, clearResult.cause)
                                }
                                is DirectBootAlarmCache.FiredOneShotMarkerClearResult.PersistenceFailed -> {
                                    Log.w(
                                        "AlarmScheduler",
                                        "DE fired marker commit failed during CAS clear for alarm ${freshAlarm.id}; preserving retryability: ${clearResult.reason}"
                                    )
                                    ScheduleOutcome.RegistrationFailed(
                                        freshAlarm.id,
                                        IllegalStateException(clearResult.reason)
                                    )
                                }
                            }
                        }
                    }
                }
                if (settlementOutcome != null) {
                    outcomesMap[alarm.id] = settlementOutcome
                    when (settlementOutcome) {
                        is ScheduleOutcome.NoArm -> noArm++
                        is ScheduleOutcome.RegistrationFailed -> failed++
                        else -> {}
                    }
                    return@forEach
                }
                val outcome = if (!forceRecalculate && alarm.nextTriggerTime > now) {
                    scheduleExistingTriggerAssumingRecoveryLock(
                        alarm = alarm,
                        triggerTime = alarm.nextTriggerTime,
                        requestWidgetUpdate = false,
                        projectToDirectBoot = false,
                        reassertSettled = true
                    )
                } else if (zonePass.changed && alarm.nextTriggerTime > now) {
                    // Being earlier proves nothing here: an old zone or an older version leaves earlier times too.
                    evaluateAfterZoneChange(alarm, now, zonePass.previous)
                } else if (forceRecalculate && alarm.nextTriggerTime > now &&
                    alarm.nextTriggerTime < calculator.calculate(alarm.sanitized())
                ) {
                    scheduleExistingTriggerAssumingRecoveryLock(
                        alarm = alarm,
                        triggerTime = alarm.nextTriggerTime,
                        requestWidgetUpdate = false,
                        projectToDirectBoot = false,
                        reassertSettled = true
                    )
                } else {
                    scheduleAssumingRecoveryLock(
                        alarm,
                        requestWidgetUpdate = false,
                        projectToDirectBoot = false,
                        reassertSettled = true
                    )
                }
                outcomesMap[alarm.id] = outcome
                when (outcome) {
                    is ScheduleOutcome.Armed -> armed++
                    is ScheduleOutcome.PermissionBlocked -> blocked++
                    is ScheduleOutcome.RegistrationFailed -> failed++
                    is ScheduleOutcome.NoArm -> noArm++
                    else -> {}
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // One alarm that cannot be stored must not keep the alarms after it from being reserved.
                Log.e("AlarmScheduler", "Alarm ${alarm.id} could not be rescheduled", e)
                outcomesMap[alarm.id] = ScheduleOutcome.RegistrationFailed(alarm.id, e)
                failed++
            } }
            yield()
        }
        reportReservations(outcomesMap, enabledAlarms, complete = onlyAlarmId == null)
        WidgetUpdater.requestUpdate(context)
        syncBedtimeDndRule()

        val issuedDao = repository.issuedOccurrenceDao()
        val activeDbAlarmIds = issuedDao.getAlarmIdsWithActiveOccurrences()
        activeDbAlarmIds.filter { it !in enabledIds }.forEach { disabledAlarmId ->
            val v2CancelOutcome = cancelTokenizedScheduledAlarmWithOutcome(disabledAlarmId)
            when (v2CancelOutcome) {
                TokenizedCancelOutcome.CANCELLED_AND_RETIRED -> {
                    // Targeted active occurrence & IssueSlot already retired atomically inside withMainV2SlotLock.
                }
                TokenizedCancelOutcome.NO_ACTIVE_SLOT_TOKEN -> {
                    // Slot has no active currentIssueToken and no non-legacy unresolved CANCEL intent;
                    // do not blanket-revoke uncancelled PREPARED/ADMITTED occurrences without OS cancel.
                }
                TokenizedCancelOutcome.OWNER_UNAVAILABLE,
                TokenizedCancelOutcome.ISOLATED_NON_LEGACY,
                TokenizedCancelOutcome.OS_OUTCOME_UNKNOWN -> {
                    Log.w(
                        "AlarmScheduler",
                        "Preserving V2 witnesses for disabled alarm $disabledAlarmId (v2CancelOutcome=$v2CancelOutcome)"
                    )
                }
            }
            // Under LEGACY_ONLY, cancelScheduledEntries cancels only disjoint Legacy V1 PI (data=null).
            cancelScheduledEntriesAssumingRecoveryLock(disabledAlarmId)
        }

        try {
            val durableIntentDao = repository.durableOperationIntentDao()
            val unresolvedCancelIntents = durableIntentDao.getUnresolvedCancellationIntents()
            unresolvedCancelIntents.forEach { cancelIntent ->
                when (com.sysadmindoc.alarmclock.domain.evaluator.DurableCancelIntentValidator.classifyCancelIntentRevision(cancelIntent)) {
                    com.sysadmindoc.alarmclock.domain.evaluator.DurableCancelIntentValidator.CancelIntentRevisionClass.LEGACY_REV1 -> {
                        if (cancelIntent.operationToken.startsWith(LEGACY_V1_CANCEL_TOKEN_PREFIX)) {
                            val expectedGeneration = cancelIntent.expectedOwnerToken
                                ?.removePrefix("gen:")
                                ?.toIntOrNull()
                            if (expectedGeneration == null || expectedGeneration <= 0) {
                                failed++
                                return@forEach
                            }
                            val currentAlarm = repository.getById(cancelIntent.alarmId)
                            if (currentAlarm == null) {
                                Log.w(
                                    "AlarmScheduler",
                                    "Fail-closed on Legacy V1 cancel witness ${cancelIntent.operationToken}: missing DB alarm ${cancelIntent.alarmId}"
                                )
                                failed++
                                return@forEach
                            }
                            if (cancelIntent.expectedRestoreEpoch != null) {
                                val currentEpoch = currentRestoreEpochOrNull()
                                if (currentEpoch == null || currentEpoch <= 0L) {
                                    failed++
                                    return@forEach
                                }
                                if (currentEpoch != cancelIntent.expectedRestoreEpoch) {
                                    if (!settleLegacyV1CancelWitnessPhase(
                                            durableIntentDao = durableIntentDao,
                                            operationToken = cancelIntent.operationToken,
                                            targetPhase = com.sysadmindoc.alarmclock.data.local.entity.DurableOperationIntent.PHASE_EXPIRED
                                        )
                                    ) {
                                        failed++
                                    }
                                    return@forEach
                                }
                            }
                            if (currentAlarm.isQuickAlarm) {
                                failed++
                                return@forEach
                            }
                            if (currentAlarm.generation != expectedGeneration || currentAlarm.isEnabled) {
                                if (!settleLegacyV1CancelWitnessPhase(
                                        durableIntentDao = durableIntentDao,
                                        operationToken = cancelIntent.operationToken,
                                        targetPhase = com.sysadmindoc.alarmclock.data.local.entity.DurableOperationIntent.PHASE_ABORTED
                                    )
                                ) {
                                    failed++
                                }
                                return@forEach
                            }
                            val retrySuccess = cancelScheduledEntriesAssumingRecoveryLock(
                                alarmId = cancelIntent.alarmId,
                                includeFollowUpWorkers = true,
                                expectedGeneration = expectedGeneration,
                                expectedRestoreEpoch = cancelIntent.expectedRestoreEpoch
                            )
                            if (retrySuccess) {
                                AlarmRuntimeState.clear(context, cancelIntent.alarmId)
                                WidgetUpdater.requestUpdate(context)
                                if (!settleLegacyV1CancelWitnessPhase(
                                        durableIntentDao = durableIntentDao,
                                        operationToken = cancelIntent.operationToken,
                                        targetPhase = com.sysadmindoc.alarmclock.data.local.entity.DurableOperationIntent.PHASE_COMPLETED
                                    )
                                ) {
                                    failed++
                                }
                            } else {
                                failed++
                            }
                        } else if (cancelIntent.originalScheduledAt != null) {
                            val pendingIntent = lookupTokenizedPendingIntentForCancel(cancelIntent.alarmId, cancelIntent.operationToken)
                            val retrySuccess = try {
                                if (pendingIntent != null) {
                                    alarmManager.cancel(pendingIntent)
                                    pendingIntent.cancel()
                                }
                                true
                            } catch (e: Exception) {
                                Log.e("AlarmScheduler", "Retry OS cancel failed for token ${cancelIntent.operationToken}", e)
                                false
                            }
                            if (retrySuccess) {
                                try {
                                    durableIntentDao.updateIntentPhase(cancelIntent.operationToken, com.sysadmindoc.alarmclock.data.local.entity.DurableOperationIntent.PHASE_COMPLETED)
                                } catch (_: Exception) {}
                            }
                        }
                    }
                    com.sysadmindoc.alarmclock.domain.evaluator.DurableCancelIntentValidator.CancelIntentRevisionClass.REV2_B_SPECIFIC -> {
                        Log.d(
                            "AlarmScheduler",
                            "Isolating Rev2 B-specific CANCEL intent ${cancelIntent.operationToken} from legacy rescheduleAllInBatches"
                        )
                    }
                    com.sysadmindoc.alarmclock.domain.evaluator.DurableCancelIntentValidator.CancelIntentRevisionClass.UNKNOWN_FAIL_CLOSED,
                    null -> {
                        Log.w(
                            "AlarmScheduler",
                            "Fail-closed on non-Rev1 CANCEL intent revision=${cancelIntent.intentRevision} kind=${cancelIntent.operationKind} token=${cancelIntent.operationToken}"
                        )
                    }
                }
            }
        } catch (e: Exception) {
            Log.w("AlarmScheduler", "Failed to reconcile unresolved cancellation intents during rescheduleAllInBatches", e)
            failed++
        }

        when (val residualInspection = DirectBootAlarmCache.inspectResidualFiredOneShotMarker(context, now)) {
            DirectBootAlarmCache.ResidualFiredMarkerInspection.Absent -> Unit
            is DirectBootAlarmCache.ResidualFiredMarkerInspection.ReadFailed -> {
                Log.w(
                    "AlarmScheduler",
                    "Fail-closed reading residual DE fired marker during rescheduleAllInBatches",
                    residualInspection.cause
                )
                failed++
            }
            is DirectBootAlarmCache.ResidualFiredMarkerInspection.Present -> {
                val initialMatch = residualInspection.match
                if (initialMatch.alarmId !in enabledIds) {
                    withMainSlotLock(initialMatch.alarmId) {
                        val reReadMatch = when (val reRead = DirectBootAlarmCache.inspectResidualFiredOneShotMarker(context, now)) {
                            DirectBootAlarmCache.ResidualFiredMarkerInspection.Absent -> return@withMainSlotLock
                            is DirectBootAlarmCache.ResidualFiredMarkerInspection.ReadFailed -> {
                                Log.w(
                                    "AlarmScheduler",
                                    "Fail-closed re-reading residual DE fired marker for alarm ${initialMatch.alarmId}",
                                    reRead.cause
                                )
                                failed++
                                return@withMainSlotLock
                            }
                            is DirectBootAlarmCache.ResidualFiredMarkerInspection.Present -> reRead.match
                        }
                        if (reReadMatch.alarmId != initialMatch.alarmId ||
                            reReadMatch.firedTriggerTime != initialMatch.firedTriggerTime ||
                            reReadMatch.firedAt != initialMatch.firedAt
                        ) {
                            Log.i(
                                "AlarmScheduler",
                                "Withholding residual DE recovery due to concurrent marker drift: initial=$initialMatch observed=$reReadMatch"
                            )
                            return@withMainSlotLock
                        }

                        val residualEligibility = DirectBootAlarmCache.classifyFiredOutputStatus(reReadMatch.outputStatus)
                        if (residualEligibility != DirectBootAlarmCache.FiredMarkerSettlementEligibility.DELIVERED_CONSUMED) {
                            val deliveryCount = alarmIncidentRepository.occurrenceDeliveryCount(
                                reReadMatch.alarmId,
                                reReadMatch.firedTriggerTime
                            )
                            if (deliveryCount == 0) {
                                val shouldDefer = when (residualEligibility) {
                                    DirectBootAlarmCache.FiredMarkerSettlementEligibility.OUTPUT_STATUS_UNKNOWN -> true
                                    DirectBootAlarmCache.FiredMarkerSettlementEligibility.OUTPUT_START_FAILED -> {
                                        val repeatMissedEnabled = preferencesManager.getCurrentSettings().repeatMissedAlarms
                                        val age = now - reReadMatch.firedTriggerTime
                                        repeatMissedEnabled && age <= FireWatchdogPolicy.MAX_AGE_MS
                                    }
                                    DirectBootAlarmCache.FiredMarkerSettlementEligibility.DELIVERED_CONSUMED -> false
                                }
                                if (shouldDefer) {
                                    Log.i(
                                        "AlarmScheduler",
                                        "Withholding residual OS cancel/clear for alarm ${reReadMatch.alarmId}: eligibility=$residualEligibility deliveryCount=0"
                                    )
                                    return@withMainSlotLock
                                }
                            }
                        }

                        val freshAlarm = repository.getById(reReadMatch.alarmId)
                        if (freshAlarm == null) {
                            Log.w(
                                "AlarmScheduler",
                                "Residual DE fired marker for deleted alarm ${reReadMatch.alarmId}; treating V1 identity as UNKNOWN and withholding OS cancel"
                            )
                            return@withMainSlotLock
                        }
                        if (freshAlarm.isEnabled ||
                            freshAlarm.isRecurringSchedule ||
                            freshAlarm.isQuickAlarm ||
                            freshAlarm.nextTriggerTime != 0L
                        ) {
                            Log.i(
                                "AlarmScheduler",
                                "Withholding residual OS cancel for alarm ${freshAlarm.id}: state not settled disabled one-shot"
                            )
                            return@withMainSlotLock
                        }

                        val currentEpoch = currentRestoreEpochOrNull()
                        val authority = try {
                            repository.getAuthorityByAlarmId(freshAlarm.id)
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (_: Throwable) {
                            null
                        }
                        if (authority != null && currentEpoch != null && authority.restoreEpoch != currentEpoch) {
                            Log.w(
                                "AlarmScheduler",
                                "Residual DE fired marker for alarm ${freshAlarm.id} has restoreEpoch mismatch (${authority.restoreEpoch} != $currentEpoch); treating V1 identity as UNKNOWN"
                            )
                            return@withMainSlotLock
                        }

                        val hasCeWitness = hasLegacyV1OneShotCeSettlementWitness(
                            alarmId = freshAlarm.id,
                            firedTriggerTime = reReadMatch.firedTriggerTime,
                            generation = freshAlarm.generation,
                            restoreEpoch = currentEpoch
                        )
                        if (!hasCeWitness) {
                            Log.w(
                                "AlarmScheduler",
                                "Residual DE fired marker for alarm ${freshAlarm.id} lacks matching CE one-shot settlement witness (gen=${freshAlarm.generation}, epoch=$currentEpoch); treating V1 identity as UNKNOWN and withholding OS cancel"
                            )
                            return@withMainSlotLock
                        }

                        testBeforeResidualOsCancelBarrier?.invoke(reReadMatch.alarmId, reReadMatch.firedTriggerTime)
                        val preCancelMatch = when (val preCancel = DirectBootAlarmCache.inspectResidualFiredOneShotMarker(context, now)) {
                            DirectBootAlarmCache.ResidualFiredMarkerInspection.Absent -> return@withMainSlotLock
                            is DirectBootAlarmCache.ResidualFiredMarkerInspection.ReadFailed -> {
                                Log.w(
                                    "AlarmScheduler",
                                    "Fail-closed re-reading residual DE fired marker right before OS cancel for alarm ${reReadMatch.alarmId}",
                                    preCancel.cause
                                )
                                failed++
                                return@withMainSlotLock
                            }
                            is DirectBootAlarmCache.ResidualFiredMarkerInspection.Present -> preCancel.match
                        }
                        if (preCancelMatch.alarmId != reReadMatch.alarmId ||
                            preCancelMatch.firedTriggerTime != reReadMatch.firedTriggerTime ||
                            preCancelMatch.firedAt != reReadMatch.firedAt
                        ) {
                            Log.i(
                                "AlarmScheduler",
                                "Withholding residual OS cancel due to pre-cancel concurrent marker drift: expected=$reReadMatch observed=$preCancelMatch"
                            )
                            return@withMainSlotLock
                        }

                        val osCancelled = cancelScheduledEntriesAssumingRecoveryLock(
                            alarmId = preCancelMatch.alarmId,
                            expectedGeneration = freshAlarm.generation.takeIf { it > 0 },
                            expectedMaxNextTrigger = preCancelMatch.firedTriggerTime,
                            expectedRestoreEpoch = currentEpoch
                        )
                        if (!osCancelled) {
                            Log.w(
                                "AlarmScheduler",
                                "Residual OS cancel failed for settled one-shot alarm ${preCancelMatch.alarmId}; preserving DE fired marker for retry"
                            )
                            failed++
                            return@withMainSlotLock
                        }
                        when (val clearResult = DirectBootAlarmCache.clearFiredOneShotMarkerIfMatches(context, preCancelMatch)) {
                            DirectBootAlarmCache.FiredOneShotMarkerClearResult.Cleared,
                            DirectBootAlarmCache.FiredOneShotMarkerClearResult.AlreadyAbsent -> Unit
                            is DirectBootAlarmCache.FiredOneShotMarkerClearResult.ConcurrentDrift -> {
                                Log.i(
                                    "AlarmScheduler",
                                    "Preserved drifted residual DE fired marker for alarm ${preCancelMatch.alarmId}: $clearResult"
                                )
                            }
                            is DirectBootAlarmCache.FiredOneShotMarkerClearResult.ReadFailed -> {
                                Log.w(
                                    "AlarmScheduler",
                                    "Residual DE fired marker read failed during CAS clear for alarm ${preCancelMatch.alarmId}",
                                    clearResult.cause
                                )
                                failed++
                            }
                            is DirectBootAlarmCache.FiredOneShotMarkerClearResult.PersistenceFailed -> {
                                Log.w(
                                    "AlarmScheduler",
                                    "Residual DE fired marker commit failed during CAS clear for alarm ${preCancelMatch.alarmId}: ${clearResult.reason}"
                                )
                                failed++
                            }
                        }
                    }
                }
            }
        }

        runCatching { reconcileOrphanPreparedOccurrences() }
        replenishDirectBootV1Snapshot(replaceLater = true)
        runDirectBootProjectionHook("RESCHEDULE_BATCH")

        return ScheduleOutcome.BatchResult(
            armedCount = armed,
            blockedCount = blocked,
            failedCount = failed,
            noArmCount = noArm,
            outcomes = outcomesMap
        )
    }

    /**
     * Reconciles orphan PREPARED occurrences (KNO-75 Step 6 D5 Option 1 Sweep).
     * Cancels orphan PendingIntents in OS AlarmManager for occurrences older than [thresholdMs]
     * whose issueToken does not match the active IssueSlot.currentIssueToken.
     */
    internal suspend fun reconcileOrphanPreparedOccurrences(thresholdMs: Long = 60_000L): Int {
        val issuedDao = repository.issuedOccurrenceDao()
        val owner = scheduleAuthorityOwnerProvider?.get() ?: run {
            Log.w("AlarmScheduler", "Skipping reconcileOrphanPreparedOccurrences: ScheduleAuthorityOwner unavailable")
            return 0
        }

        val cutoffTime = System.currentTimeMillis() - thresholdMs
        val orphanCandidates = issuedDao.getExpiredOrphanOccurrences(cutoffTime)
        var cleanedCount = 0

        orphanCandidates.forEach { candidate ->
            owner.withMainV2SlotLock(candidate.alarmId) {
                val freshOcc = issuedDao.getOccurrence(candidate.issueToken) ?: return@withMainV2SlotLock
                val slot = issuedDao.getSlot(candidate.alarmId)

                if ((freshOcc.status == com.sysadmindoc.alarmclock.data.local.entity.IssuedOccurrence.STATUS_PREPARED ||
                     freshOcc.status == com.sysadmindoc.alarmclock.data.local.entity.IssuedOccurrence.STATUS_SET_FAILED) &&
                    slot?.currentIssueToken != candidate.issueToken
                ) {
                    val piOrphan = lookupTokenizedPendingIntentForCancel(candidate.alarmId, candidate.issueToken)
                    val cancelSuccess = try {
                        if (piOrphan != null) {
                            alarmManager.cancel(piOrphan)
                            piOrphan.cancel()
                        }
                        true
                    } catch (e: Exception) {
                        Log.w("AlarmScheduler", "OS cancel exception for orphan token ${candidate.issueToken} in slot ${candidate.alarmId}", e)
                        false
                    }

                    if (cancelSuccess) {
                        val casUpdated = issuedDao.casUpdateOccurrenceStatus(
                            issueToken = candidate.issueToken,
                            expectedStatus = freshOcc.status,
                            newStatus = com.sysadmindoc.alarmclock.data.local.entity.IssuedOccurrence.STATUS_REVOKED,
                            updatedAt = System.currentTimeMillis()
                        )
                        if (casUpdated == 1) {
                            cleanedCount++
                        }
                    }
                }
            }
        }

        return cleanedCount
    }

    private suspend fun settleLegacyV1CancelWitnessPhase(
        durableIntentDao: com.sysadmindoc.alarmclock.data.local.DurableOperationIntentDao,
        operationToken: String,
        targetPhase: String
    ): Boolean {
        return try {
            val rows = durableIntentDao.updateIntentPhase(operationToken, targetPhase)
            if (rows != 1) {
                Log.w(
                    "AlarmScheduler",
                    "Failed to settle Legacy V1 cancel witness $operationToken to $targetPhase (rows=$rows)"
                )
                false
            } else {
                true
            }
        } catch (e: Exception) {
            Log.w(
                "AlarmScheduler",
                "Exception settling Legacy V1 cancel witness $operationToken to $targetPhase",
                e
            )
            false
        }
    }

    /**
     * Internal helper to schedule with AlarmManager at a specific time without recalculating.
     */
    private suspend fun scheduleExistingTriggerAssumingRecoveryLock(
        alarm: Alarm,
        triggerTime: Long,
        requestWidgetUpdate: Boolean = true,
        projectToDirectBoot: Boolean = true,
        reassertSettled: Boolean = false
    ): ScheduleOutcome {
        val sanitizedAlarm = alarm.sanitized()
        val originAuthority = resolveOriginAuthorityForScheduling(sanitizedAlarm)
        val originRevision = originAuthority?.scheduleRevision
        val originInstanceToken = originAuthority?.instanceToken
        val originRestoreEpoch = originAuthority?.restoreEpoch
        val originEpochFence = currentRestoreEpochOrNull()?.takeIf { it > 0L }
        val originDefinitionRevision = originAuthority?.definitionRevision
        val expectedGen = sanitizedAlarm.generation.takeIf { !sanitizedAlarm.isQuickAlarm && it > 0 }

        if (routeAuthority.isOwnerRouteActive() && originAuthority == null) {
            Log.w("AlarmScheduler", "Aborting scheduleExistingTrigger() for alarm ${sanitizedAlarm.id}: Owner route active but authority record absent")
            return ScheduleOutcome.RegistrationFailed(sanitizedAlarm.id, IllegalStateException("Owner route active but authority record absent"))
        }

        if (!canScheduleExactAlarms()) {
            val cancelled = cancelScheduledEntriesAssumingRecoveryLock(
                sanitizedAlarm.id,
                expectedRevision = originRevision,
                expectedGeneration = expectedGen,
                expectedRestoreEpoch = originEpochFence
            )
            if (!cancelled) {
                return ScheduleOutcome.RegistrationFailed(
                    sanitizedAlarm.id,
                    IllegalStateException("OS cancel failed")
                )
            }
            repository.updateNextTrigger(sanitizedAlarm.id, 0)
            requestWidgetUpdateIfNeeded(requestWidgetUpdate)
            if (projectToDirectBoot) runDirectBootProjectionHook("SCHEDULE_EXISTING_PERMISSION_BLOCKED")
            return ScheduleOutcome.PermissionBlocked(sanitizedAlarm.id, "EXACT_ALARM_PERMISSION_REVOKED")
        }

        val settings = preferencesManager.getCurrentSettings()
        val vacationAdjustment = VacationAlarmPolicy.adjustTrigger(
            alarm = sanitizedAlarm,
            initialTriggerTime = triggerTime,
            settings = settings,
            calculateFrom = calculator::calculate
        )
        val adjustedTrigger = vacationAdjustment.triggerTime

        return scheduleAtAssumingRecoveryLock(
            alarm = sanitizedAlarm,
            triggerTime = adjustedTrigger,
            requestWidgetUpdate = requestWidgetUpdate,
            expectedRevision = originRevision,
            expectedInstanceToken = originInstanceToken,
            expectedRestoreEpoch = originRestoreEpoch,
            expectedDefinitionRevision = originDefinitionRevision,
            expectedMetaRestoreEpoch = originEpochFence,
            requireDbPresence = true,
            projectToDirectBoot = projectToDirectBoot,
            reassertSettled = reassertSettled
        )
    }

    /**
     * After an alarm fires: if repeating, schedule next occurrence.
     * If one-shot, disable it.
     *
     * @param firedScheduledAt The occurrence that just completed (0 when
     * unknown). For repeating alarms the next occurrence is computed no
     * earlier than one minute past it: a smart-wake early fire dismissed
     * before the original minute would otherwise recompute "next" as the
     * same still-future occurrence and ring again minutes later.
     */
    suspend fun handleAlarmFired(alarmId: Long, firedScheduledAt: Long = 0L): ScheduleOutcome {
        return withSchedulerRecoveryGate(
            onBlocked = { ScheduleOutcome.NoArm(alarmId, "RESTORE_PREPARED_FENCE") }
        ) {
            val alarm = try {
                repository.getById(alarmId)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                updateReservationAlerts { ReservationAlerts.reportUnknown(context) }
                retryReservations()
                throw e
            } ?: return@withSchedulerRecoveryGate ScheduleOutcome.NoArm(alarmId, "MISSING_ALARM")

            if (!alarm.isRecurringSchedule) {
                // One-shot alarm: set enabled = false in Room DB first so process death cannot leave an enabled unarmed definition.
                repository.setEnabled(alarmId, enabled = false, nextTrigger = 0)
                cancelMainScheduledAlarmAssumingRecoveryLock(alarmId)
                syncBedtimeDndRule()
                replenishDirectBootV1Snapshot(replaceLater = true)
                runDirectBootProjectionHook("HANDLE_FIRED_ONE_SHOT")
                ScheduleOutcome.NoArm(alarmId, "ONE_SHOT_DISABLED")
            } else {
                // Repeating alarm: schedule next occurrence (FLAG_UPDATE_CURRENT
                // replaces any stale early-fire PendingIntent with the same requestCode).
                val outcome = try {
                    scheduleAssumingRecoveryLock(
                        alarm,
                        notBeforeMillis = if (firedScheduledAt > 0L) firedScheduledAt + 60_000L else 0L,
                        firedScheduledAt = firedScheduledAt
                    )
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    reportReservations(mapOf(alarmId to ScheduleOutcome.RegistrationFailed(alarmId, e)), listOf(alarm))
                    retryReservations()
                    throw e
                }
                reportReservations(mapOf(alarmId to outcome), listOf(alarm))
                if (outcome is ScheduleOutcome.RegistrationFailed) {
                    Log.w("AlarmScheduler", "Post-fire re-arm registration failed for alarm $alarmId; enqueuing BootRescheduleWorker for durable recovery")
                    try {
                        com.sysadmindoc.alarmclock.worker.BootRescheduleWorker.enqueue(
                            context = context,
                            sourceAction = "POST_FIRE_REGISTRATION_FAILED",
                            forceRecalculate = false
                        )
                    } catch (e: Exception) {
                        Log.e("AlarmScheduler", "Failed to enqueue BootRescheduleWorker after post-fire registration failure for alarm $alarmId", e)
                    }
                }
                outcome
            }
        }
    }

    /**
     * Cancels the main AlarmManager exact-alarm entry for [alarmId] without
     * touching the alarm row. Used by [SmartAlarmService] when it fires an alarm
     * early: the original exact alarm scheduled at the unmodified trigger time is
     * still armed and would otherwise fire a spurious second time. Safe no-op when
     * nothing is armed.
     *
     * Validates full generation fence ([expectedTriggerTime], [expectedInstanceToken],
     * [expectedRestoreEpoch], [expectedScheduleRevision]): if a newer occurrence is already
     * scheduled or incarnation/generation changed, stale SmartWake cancellation is rejected.
     */
    suspend fun cancelMainScheduledAlarm(
        alarmId: Long,
        expectedTriggerTime: Long = 0L,
        expectedInstanceToken: String? = null,
        expectedRestoreEpoch: Long? = null,
        expectedScheduleRevision: Long? = null,
        expectedIssueToken: String? = null,
        expectedGeneration: Int? = null
    ): Boolean = withSchedulerRecoveryGate(
        onBlocked = { false }
    ) {
        cancelMainScheduledAlarmAssumingRecoveryLock(
            alarmId = alarmId,
            expectedTriggerTime = expectedTriggerTime,
            expectedInstanceToken = expectedInstanceToken,
            expectedRestoreEpoch = expectedRestoreEpoch,
            expectedScheduleRevision = expectedScheduleRevision,
            expectedIssueToken = expectedIssueToken,
            expectedGeneration = expectedGeneration
        )
    }

    private suspend fun cancelMainScheduledAlarmAssumingRecoveryLock(
        alarmId: Long,
        expectedTriggerTime: Long = 0L,
        expectedInstanceToken: String? = null,
        expectedRestoreEpoch: Long? = null,
        expectedScheduleRevision: Long? = null,
        expectedIssueToken: String? = null,
        expectedGeneration: Int? = null
    ): Boolean {
        return withMainSlotLock(alarmId) {
            val alarm = repository.getById(alarmId)?.sanitized()
                ?: run {
                    Log.w("AlarmScheduler", "Alarm $alarmId missing; rejecting SmartWake cancellation")
                    return@withMainSlotLock false
                }

            if (expectedGeneration != null && !alarm.isQuickAlarm && alarm.generation > expectedGeneration) {
                Log.w("AlarmScheduler", "Stale SmartWake cancellation ignored for alarm $alarmId (generation mismatch: current ${alarm.generation} > expected $expectedGeneration)")
                return@withMainSlotLock false
            }

            val authority = repository.getAuthorityByAlarmId(alarmId)
            val activeSlotToken = repository.issuedOccurrenceDao().getSlotCurrentToken(alarmId)

            // If alarm has migrated to tokenized authority (activeSlotToken is present in issue_slots):
            // Cancellation requires an expectedIssueToken matching activeSlotToken.
            // A missing, blank, or mismatched expectedIssueToken fails closed to protect the active alarm.
            if (!activeSlotToken.isNullOrBlank()) {
                if (expectedIssueToken.isNullOrBlank() || expectedIssueToken != activeSlotToken) {
                    Log.w("AlarmScheduler", "SmartWake cancellation rejected for alarm $alarmId: active tokenized authority '$activeSlotToken' requires matching token (got '$expectedIssueToken')")
                    return@withMainSlotLock false
                }
            }

            // Generation Fence Verification
            if (expectedInstanceToken != null && authority != null && authority.instanceToken != expectedInstanceToken) {
                Log.w("AlarmScheduler", "Stale SmartWake cancellation ignored for alarm $alarmId (instanceToken mismatch)")
                return@withMainSlotLock false
            }

            if (expectedRestoreEpoch != null) {
                val currentEpoch = authority?.restoreEpoch ?: currentRestoreEpochOrNull()
                if (currentEpoch == null || currentEpoch <= 0L || currentEpoch != expectedRestoreEpoch) {
                    Log.w("AlarmScheduler", "Stale SmartWake cancellation ignored for alarm $alarmId (restoreEpoch mismatch: current=$currentEpoch expected=$expectedRestoreEpoch)")
                    return@withMainSlotLock false
                }
            }

            if (expectedScheduleRevision != null && authority != null && authority.scheduleRevision != expectedScheduleRevision) {
                Log.w("AlarmScheduler", "Stale SmartWake cancellation ignored for alarm $alarmId (scheduleRevision mismatch)")
                return@withMainSlotLock false
            }

            if (expectedTriggerTime > 0L) {
                if (alarm.nextTriggerTime != expectedTriggerTime ||
                    (authority != null && authority.desiredTriggerMillis != null && authority.desiredTriggerMillis != expectedTriggerTime)) {
                    Log.w("AlarmScheduler", "Stale SmartWake cancellation ignored for alarm $alarmId (current ${alarm.nextTriggerTime} != expected $expectedTriggerTime)")
                    return@withMainSlotLock false
                }
            }

            val pendingIntent = if (!activeSlotToken.isNullOrBlank()) {
                lookupTokenizedPendingIntentForCancel(alarmId, activeSlotToken)
                    ?: lookupPendingIntentForCancel(alarmId, expectedTriggerTime, "")
            } else {
                lookupPendingIntentForCancel(alarmId, expectedTriggerTime, "")
            }
            if (pendingIntent != null) {
                try {
                    alarmManager.cancel(pendingIntent)
                    pendingIntent.cancel()
                    true
                } catch (e: Exception) {
                    Log.e("AlarmScheduler", "cancelMainScheduledAlarm OS cancel failed for alarm $alarmId", e)
                    false
                }
            } else {
                true
            }
        }
    }

    /**
     * Keeps the app-owned bedtime DND condition aligned with whichever enabled
     * alarm currently wakes the user next. No-ops unless the user enabled the
     * Bedtime DND preference and granted notification policy access.
     */
    suspend fun syncBedtimeDndRule() {
        val settings = preferencesManager.getCurrentSettings()
        if (!settings.bedtimeDndEnabled &&
            !BedtimeZenRuleManager.isPolicyAccessGranted(context)) {
            return
        }
        val nextAlarmTrigger = repository.getNextAlarm()?.nextTriggerTime
        BedtimeZenRuleManager.syncRule(context, settings, nextAlarmTrigger)
    }



    internal fun canScheduleExactAlarms(): Boolean =
        Companion.canScheduleExactAlarms(context, alarmManager)

    private fun requestWidgetUpdateIfNeeded(requestWidgetUpdate: Boolean) {
        if (requestWidgetUpdate) {
            WidgetUpdater.requestUpdate(context)
        }
    }

    /**
     * Executes raw MAIN_ALARM_SLOT exact OS registration for [alarmId] at [triggerTime].
     * Isolated raw OS primitive used by [RealMainSlotApplier].
     * Excludes repository mutations, widget updates, DirectBoot cache writes, and WorkManager jobs.
     */
    private suspend fun currentRestoreEpochOrNull(): Long? = try {
        repository.database.scheduleAuthorityDao().getMetaById(1)?.restoreEpoch?.takeIf { it > 0L }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Throwable) {
        Log.w("AlarmScheduler", "Failed reading ScheduleAuthorityMeta restoreEpoch", e)
        null
    }

    internal fun applyRawOsSet(alarmId: Long, triggerTime: Long): Boolean {
        val ownerCtx = pendingOwnerSetIdentity.get()
        val restoreEpoch = ownerCtx?.restoreEpoch?.takeIf { it > 0L }
            ?: runBlocking { currentRestoreEpochOrNull() ?: 0L }
        return applyRawOsSetWithEpoch(
            alarmId = alarmId,
            triggerTime = triggerTime,
            restoreEpoch = restoreEpoch,
            expectedGeneration = 0,
            ownerInstanceToken = ownerCtx?.instanceToken,
            ownerScheduleRevision = ownerCtx?.scheduleRevision ?: 0L
        )
    }

    private fun applyRawOsSetWithEpoch(
        alarmId: Long,
        triggerTime: Long,
        restoreEpoch: Long
    ): Boolean = applyRawOsSetWithEpoch(
        alarmId = alarmId,
        triggerTime = triggerTime,
        restoreEpoch = restoreEpoch,
        expectedGeneration = 0
    )

    private fun applyRawOsSetWithEpoch(
        alarmId: Long,
        triggerTime: Long,
        restoreEpoch: Long,
        expectedGeneration: Int,
        ownerInstanceToken: String? = null,
        ownerScheduleRevision: Long = 0L
    ): Boolean {
        if (!canScheduleExactAlarms()) return false
        val fireId = AlarmIncidentEvent.fireIdFor(alarmId, triggerTime)
        val showAlarmClockIcon = preferencesManager.getCachedSettings().showAlarmClockIcon
        val pendingIntent = createPendingIntentWithEpoch(
            alarmId = alarmId,
            triggerTime = triggerTime,
            fireId = fireId,
            restoreEpoch = restoreEpoch,
            expectedGeneration = expectedGeneration,
            ownerInstanceToken = ownerInstanceToken,
            ownerScheduleRevision = ownerScheduleRevision
        )
        return try {
            if (showAlarmClockIcon) {
                alarmManager.setAlarmClock(
                    AlarmManager.AlarmClockInfo(triggerTime, createShowIntent(alarmId)),
                    pendingIntent
                )
            } else {
                alarmManager.setExactAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    triggerTime,
                    pendingIntent
                )
            }
            true
        } catch (e: Exception) {
            Log.e("AlarmScheduler", "applyRawOsSet failed for alarm $alarmId", e)
            recordScheduleIncident(
                alarmId = alarmId,
                fireId = fireId,
                triggerTime = triggerTime,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "EXACT_SCHEDULE_FAILED_${e.javaClass.simpleName}"
            )
            throw e
        }
    }

    /**
     * Executes raw MAIN_ALARM_SLOT OS cancellation for [alarmId].
     * Isolated raw OS primitive used by [RealMainSlotApplier].
     * Uses [lookupPendingIntentForCancel] (FLAG_NO_CREATE) to avoid mutating intent extras or creating stray intents.
     * Excludes repository mutations, widget updates, DirectBoot cache writes, and WorkManager jobs.
     */
    internal fun applyRawOsCancel(alarmId: Long): Boolean {
        val pendingIntent = lookupPendingIntentForCancel(alarmId) ?: return true
        return try {
            alarmManager.cancel(pendingIntent)
            pendingIntent.cancel()
            true
        } catch (e: Exception) {
            Log.e("AlarmScheduler", "applyRawOsCancel failed for alarm $alarmId", e)
            false
        }
    }

    /**
     * Performs a complete tokenized occurrence reservation, OS AlarmManager registration,
     * and atomic activation sequence for [alarmId] at [triggerTime].
     * DORMANT helper for P2B4 / inactive MAIN_V2 tokenized scheduling integration.
     */
    @androidx.annotation.VisibleForTesting
    internal suspend fun applyTokenizedOsSet(
        alarmId: Long,
        triggerTime: Long,
        issueToken: String = java.util.UUID.randomUUID().toString()
    ): Boolean {
        if (alarmId <= 0L || !routeAuthority.isOwnerRouteActive()) return false
        val owner = scheduleAuthorityOwnerProvider?.get() ?: run {
            Log.w(
                "AlarmScheduler",
                "Fail-closed applyTokenizedOsSet for alarm $alarmId: ScheduleAuthorityOwner unavailable"
            )
            return false
        }
        return owner.withMainV2SlotLock(alarmId) {
            applyTokenizedOsSetLocked(alarmId, triggerTime, issueToken)
        }
    }

    private suspend fun applyTokenizedOsSetLocked(
        alarmId: Long,
        triggerTime: Long,
        issueToken: String
    ): Boolean {
        if (!canScheduleExactAlarms()) return false
        if (alarmId <= 0L || triggerTime <= 0L || !isValidDormantMainV2IssueToken(issueToken)) return false
        if (!verifyMainV2UriParity(alarmId, issueToken)) return false

        val fireId = AlarmIncidentEvent.fireIdFor(alarmId, triggerTime)
        val issuedDao = repository.issuedOccurrenceDao()

        // Capture previous active slot token prior to reserving new occurrence
        val oldToken = issuedDao.getSlotCurrentToken(alarmId)

        // 1. Reserve occurrence in PREPARED status
        val occurrence = issuedDao.reserveIssuedOccurrence(
            issueToken = issueToken,
            alarmId = alarmId,
            scheduledAt = triggerTime,
            fireId = fireId
        ) ?: return false

        // 2. Create tokenized PendingIntent (MAIN_V2 only; zero Legacy V1 raw OS side effects)
        val restoreEpoch = currentRestoreEpochOrNull() ?: 0L
        val pendingIntent = createTokenizedPendingIntent(alarmId, triggerTime, fireId, issueToken, restoreEpoch)
        val showAlarmClockIcon = preferencesManager.getCachedSettings().showAlarmClockIcon

        // 3. Register with OS AlarmManager
        val osSuccess = try {
            if (showAlarmClockIcon) {
                alarmManager.setAlarmClock(
                    AlarmManager.AlarmClockInfo(triggerTime, createShowIntent(alarmId)),
                    pendingIntent
                )
            } else {
                alarmManager.setExactAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    triggerTime,
                    pendingIntent
                )
            }
            true
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("AlarmScheduler", "applyTokenizedOsSet registration failed for alarm $alarmId", e)
            issuedDao.casUpdateOccurrenceStatus(
                issueToken = issueToken,
                expectedStatus = com.sysadmindoc.alarmclock.data.local.entity.IssuedOccurrence.STATUS_PREPARED,
                newStatus = com.sysadmindoc.alarmclock.data.local.entity.IssuedOccurrence.STATUS_SET_FAILED,
                updatedAt = System.currentTimeMillis()
            )
            false
        }

        if (!osSuccess) return false

        // 4. On OS success, atomically activate replacement occurrence C and persist B cancel intent in single DB transaction
        val durableDao = repository.durableOperationIntentDao()
        var cancelIntentCreated = false

        val handoffTransactionOk = try {
            repository.database.withTransaction {
                val activated = issuedDao.activateIssuedOccurrence(issueToken)
                if (!activated) {
                    throw IllegalStateException("Slot activation returned false for token $issueToken in alarm $alarmId")
                }

                if (!oldToken.isNullOrBlank() && oldToken != issueToken) {
                    val oldOccurrence = issuedDao.getOccurrence(oldToken)
                    val cancelIntent = com.sysadmindoc.alarmclock.data.local.entity.DurableOperationIntent(
                        operationToken = oldToken,
                        alarmId = alarmId,
                        operationEpoch = System.currentTimeMillis(),
                        incarnationId = oldOccurrence?.fireId ?: fireId,
                        operationKind = "CANCEL",
                        expectedOwnerToken = null,
                        expectedScheduleRevision = null,
                        expectedRestoreEpoch = restoreEpoch,
                        phase = com.sysadmindoc.alarmclock.data.local.entity.DurableOperationIntent.PHASE_PENDING,
                        intentRevision = 1L,
                        originalFireId = oldOccurrence?.fireId ?: fireId,
                        originalScheduledAt = oldOccurrence?.scheduledAt ?: triggerTime
                    )
                    durableDao.insertValidatedIntent(cancelIntent)
                    cancelIntentCreated = true
                }
                true
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("AlarmScheduler", "Atomic handoff transaction failed for alarm $alarmId (token $issueToken)", e)
            false
        }

        if (!handoffTransactionOk) {
            // Clean up orphan C PendingIntent in OS AlarmManager without touching old B's PendingIntent
            try {
                alarmManager.cancel(pendingIntent)
                pendingIntent.cancel()
            } catch (e: Exception) {
                Log.w("AlarmScheduler", "Failed to cancel orphan PendingIntent for failed token $issueToken in alarm $alarmId", e)
            }
            issuedDao.casUpdateOccurrenceStatus(
                issueToken = issueToken,
                expectedStatus = com.sysadmindoc.alarmclock.data.local.entity.IssuedOccurrence.STATUS_PREPARED,
                newStatus = com.sysadmindoc.alarmclock.data.local.entity.IssuedOccurrence.STATUS_SET_FAILED,
                updatedAt = System.currentTimeMillis()
            )
            return false
        }

        // 5. After DB atomic handoff transaction succeeds, attempt physical OS cancellation for oldToken B
        if (!oldToken.isNullOrBlank() && oldToken != issueToken && cancelIntentCreated) {
            val oldPi = lookupTokenizedPendingIntentForCancel(alarmId, oldToken)
            if (oldPi != null) {
                try {
                    alarmManager.cancel(oldPi)
                    oldPi.cancel()
                    runCatching { durableDao.updateIntentPhase(oldToken, com.sysadmindoc.alarmclock.data.local.entity.DurableOperationIntent.PHASE_COMPLETED) }
                } catch (e: Exception) {
                    Log.w("AlarmScheduler", "Non-fatal OS cancel exception for replaced old token $oldToken in slot $alarmId", e)
                }
            } else {
                runCatching { durableDao.updateIntentPhase(oldToken, com.sysadmindoc.alarmclock.data.local.entity.DurableOperationIntent.PHASE_COMPLETED) }
            }
        }

        return true
    }

    private enum class TokenizedCancelOutcome {
        CANCELLED_AND_RETIRED,
        NO_ACTIVE_SLOT_TOKEN,
        OWNER_UNAVAILABLE,
        ISOLATED_NON_LEGACY,
        OS_OUTCOME_UNKNOWN
    }

    /**
     * Cancels a tokenized OS registration for [alarmId] and revokes ONLY the targeted occurrence
     * AFTER OS cancellation succeeds (never blanket-revoking unrelated PREPARED B/C occurrences
     * and never mutating Legacy V1 data=null PendingIntents via applyRawOsCancel).
     * DORMANT helper for P2B4 / inactive MAIN_V2 safety.
     */
    @androidx.annotation.VisibleForTesting
    internal suspend fun cancelTokenizedScheduledAlarm(
        alarmId: Long,
        expectedIssueToken: String? = null
    ): Boolean {
        return cancelTokenizedScheduledAlarmWithOutcome(alarmId, expectedIssueToken) ==
            TokenizedCancelOutcome.CANCELLED_AND_RETIRED
    }

    private suspend fun cancelTokenizedScheduledAlarmWithOutcome(
        alarmId: Long,
        expectedIssueToken: String? = null
    ): TokenizedCancelOutcome {
        if (alarmId <= 0L) return TokenizedCancelOutcome.OS_OUTCOME_UNKNOWN
        if (!routeAuthority.isOwnerRouteActive()) return TokenizedCancelOutcome.OWNER_UNAVAILABLE
        val owner = scheduleAuthorityOwnerProvider?.get() ?: run {
            Log.w(
                "AlarmScheduler",
                "Fail-closed cancelTokenizedScheduledAlarm for alarm $alarmId: ScheduleAuthorityOwner unavailable"
            )
            return TokenizedCancelOutcome.OWNER_UNAVAILABLE
        }
        return owner.withMainV2SlotLock(alarmId) {
            cancelTokenizedScheduledAlarmLocked(alarmId, expectedIssueToken)
        }
    }

    private suspend fun cancelTokenizedScheduledAlarmLocked(
        alarmId: Long,
        expectedIssueToken: String?
    ): TokenizedCancelOutcome {
        if (alarmId <= 0L) return TokenizedCancelOutcome.OS_OUTCOME_UNKNOWN
        val issuedDao = repository.issuedOccurrenceDao()
        val durableIntentDao = repository.durableOperationIntentDao()

        // Fail-closed isolation: NEVER let legacy tokenized cancel touch or settle an alarm
        // that has any unresolved Rev2 or Unknown CANCEL intent.
        val unresolvedForAlarm = durableIntentDao.getUnresolvedIntentsByAlarmId(alarmId)
        val nonLegacyUnresolved = unresolvedForAlarm.firstOrNull {
            com.sysadmindoc.alarmclock.domain.evaluator.DurableCancelIntentValidator.isNonLegacyCancelIntent(it)
        }
        if (nonLegacyUnresolved != null) {
            Log.w(
                "AlarmScheduler",
                "Isolating non-legacy CANCEL intent ${nonLegacyUnresolved.operationToken} (rev=${nonLegacyUnresolved.intentRevision}) from legacy cancelTokenizedScheduledAlarm"
            )
            return TokenizedCancelOutcome.ISOLATED_NON_LEGACY
        }

        val currentToken = issuedDao.getSlotCurrentToken(alarmId)
        if (currentToken.isNullOrBlank()) {
            return TokenizedCancelOutcome.NO_ACTIVE_SLOT_TOKEN
        }
        if (expectedIssueToken != null && currentToken != expectedIssueToken) {
            Log.w(
                "AlarmScheduler",
                "Target token mismatch in cancelTokenizedScheduledAlarm for alarm $alarmId: expected=$expectedIssueToken current=$currentToken"
            )
            return TokenizedCancelOutcome.OS_OUTCOME_UNKNOWN
        }

        val existingIntent = durableIntentDao.getIntentByToken(currentToken)
        if (existingIntent != null &&
            com.sysadmindoc.alarmclock.domain.evaluator.DurableCancelIntentValidator.isNonLegacyCancelIntent(existingIntent)
        ) {
            Log.w(
                "AlarmScheduler",
                "Isolating non-legacy CANCEL intent $currentToken (rev=${existingIntent.intentRevision}) from legacy cancelTokenizedScheduledAlarm"
            )
            return TokenizedCancelOutcome.ISOLATED_NON_LEGACY
        }

        val occurrence = issuedDao.getOccurrence(currentToken) ?: return TokenizedCancelOutcome.OS_OUTCOME_UNKNOWN

        val now = System.currentTimeMillis()
        if (existingIntent == null) {
            val cancelIntent = com.sysadmindoc.alarmclock.data.local.entity.DurableOperationIntent(
                operationToken = currentToken,
                alarmId = alarmId,
                operationEpoch = now,
                incarnationId = occurrence.fireId,
                operationKind = "CANCEL",
                expectedOwnerToken = null,
                expectedScheduleRevision = null,
                expectedRestoreEpoch = null,
                phase = com.sysadmindoc.alarmclock.data.local.entity.DurableOperationIntent.PHASE_PENDING,
                intentRevision = 1L,
                originalFireId = occurrence.fireId,
                originalScheduledAt = occurrence.scheduledAt
            )
            try {
                durableIntentDao.insertValidatedIntent(cancelIntent)
            } catch (_: Exception) {
                // Intent record already exists
            }
        }

        val pendingIntent = lookupTokenizedPendingIntentForCancel(alarmId, currentToken)
        val osCancelSuccess = try {
            if (pendingIntent != null) {
                alarmManager.cancel(pendingIntent)
                pendingIntent.cancel()
            }
            true
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("AlarmScheduler", "cancelTokenizedScheduledAlarm failed for alarm $alarmId", e)
            false
        }

        if (!osCancelSuccess) {
            // Preserve occurrence, slot, and intent when OS cancel outcome is uncertain/failed
            return TokenizedCancelOutcome.OS_OUTCOME_UNKNOWN
        }

        val latestIntent = durableIntentDao.getIntentByToken(currentToken)
        if (latestIntent != null &&
            com.sysadmindoc.alarmclock.domain.evaluator.DurableCancelIntentValidator.isLegacyRev1CancelIntent(latestIntent)
        ) {
            try {
                durableIntentDao.updateIntentPhase(
                    currentToken,
                    com.sysadmindoc.alarmclock.data.local.entity.DurableOperationIntent.PHASE_COMPLETED
                )
            } catch (_: Exception) {}
        }

        val slot = issuedDao.getSlot(alarmId)
        if (slot != null && slot.currentIssueToken == currentToken) {
            issuedDao.casIncrementSlotGeneration(
                alarmId = alarmId,
                expectedGenId = slot.generationId,
                expectedToken = currentToken,
                newToken = null
            )
        }
        val revokedStatus = occurrence.status
        if (revokedStatus == com.sysadmindoc.alarmclock.data.local.entity.IssuedOccurrence.STATUS_ISSUED ||
            revokedStatus == com.sysadmindoc.alarmclock.data.local.entity.IssuedOccurrence.STATUS_PREPARED ||
            revokedStatus == com.sysadmindoc.alarmclock.data.local.entity.IssuedOccurrence.STATUS_ADMITTED
        ) {
            issuedDao.casUpdateOccurrenceStatus(
                issueToken = currentToken,
                expectedStatus = revokedStatus,
                newStatus = com.sysadmindoc.alarmclock.data.local.entity.IssuedOccurrence.STATUS_REVOKED,
                updatedAt = System.currentTimeMillis()
            )
        }
        return TokenizedCancelOutcome.CANCELLED_AND_RETIRED
    }

    internal data class PreRestoreOccurrenceCleanupResult(
        val cancelledCount: Int = 0,
        val preservedUnknownCount: Int = 0,
        val isolatedCount: Int = 0,
        val failedCount: Int = 0
    )

    internal suspend fun cleanupStalePreRestoreOccurrences(
        currentRestoreEpoch: Long
    ): PreRestoreOccurrenceCleanupResult {
        if (currentRestoreEpoch <= 0L) {
            return PreRestoreOccurrenceCleanupResult(failedCount = 1)
        }
        val issuedDao = repository.issuedOccurrenceDao()
        val staleOccurrences = issuedDao.getActiveStaleRestoreOccurrences(currentRestoreEpoch)
        if (staleOccurrences.isEmpty()) {
            return PreRestoreOccurrenceCleanupResult()
        }
        val owner = scheduleAuthorityOwnerProvider?.get() ?: run {
            Log.w(
                "AlarmScheduler",
                "Fail-closed cleanupStalePreRestoreOccurrences: ScheduleAuthorityOwner unavailable for ${staleOccurrences.size} stale occurrences"
            )
            return PreRestoreOccurrenceCleanupResult(failedCount = staleOccurrences.size)
        }

        val durableIntentDao = repository.durableOperationIntentDao()
        var cancelledCount = 0
        var preservedUnknownCount = 0
        var isolatedCount = 0
        var failedCount = 0

        val grouped = staleOccurrences.groupBy { it.alarmId }
        for ((alarmId, occurrences) in grouped) {
            if (alarmId <= 0L) {
                failedCount += occurrences.size
                continue
            }
            owner.withMainV2SlotLock(alarmId) {
                val unresolvedForAlarm = durableIntentDao.getUnresolvedIntentsByAlarmId(alarmId)
                val alarmIsolated = unresolvedForAlarm.any {
                    it.phase == com.sysadmindoc.alarmclock.data.local.entity.DurableOperationIntent.PHASE_IN_FLIGHT ||
                        com.sysadmindoc.alarmclock.domain.evaluator.DurableCancelIntentValidator.isNonLegacyCancelIntent(it)
                }
                for (occ in occurrences) {
                    val fresh = issuedDao.getOccurrence(occ.issueToken) ?: continue
                    if (fresh.restoreEpoch >= currentRestoreEpoch) continue
                    val isActiveStatus = fresh.status == com.sysadmindoc.alarmclock.data.local.entity.IssuedOccurrence.STATUS_PREPARED ||
                        fresh.status == com.sysadmindoc.alarmclock.data.local.entity.IssuedOccurrence.STATUS_ISSUED ||
                        fresh.status == com.sysadmindoc.alarmclock.data.local.entity.IssuedOccurrence.STATUS_ADMITTED
                    if (!isActiveStatus) continue

                    val occCancelMatch = unresolvedForAlarm.any {
                        it.operationKind == "CANCEL" && it.operationToken == fresh.issueToken
                    }
                    if (alarmIsolated || occCancelMatch) {
                        Log.w(
                            "AlarmScheduler",
                            "Holding pre-restore stale occurrence ${fresh.issueToken} for alarm $alarmId under Rev2/IN_FLIGHT isolation"
                        )
                        isolatedCount++
                        continue
                    }

                    val pendingIntent = lookupTokenizedPendingIntentForCancel(alarmId, fresh.issueToken)
                    if (pendingIntent == null) {
                        preservedUnknownCount++
                        continue
                    }

                    val osCancelSuccess = try {
                        alarmManager.cancel(pendingIntent)
                        pendingIntent.cancel()
                        true
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.e(
                            "AlarmScheduler",
                            "cleanupStalePreRestoreOccurrences OS cancel failed for alarm $alarmId token ${fresh.issueToken}",
                            e
                        )
                        false
                    }
                    if (!osCancelSuccess) {
                        failedCount++
                        continue
                    }

                    val updatedRows = issuedDao.casRevokeStalePreRestoreOccurrence(
                        issueToken = fresh.issueToken,
                        expectedStatus = fresh.status,
                        currentRestoreEpoch = currentRestoreEpoch,
                        updatedAt = System.currentTimeMillis()
                    )
                    if (updatedRows == 1) {
                        cancelledCount++
                    } else {
                        failedCount++
                    }
                }
            }
        }

        return PreRestoreOccurrenceCleanupResult(
            cancelledCount = cancelledCount,
            preservedUnknownCount = preservedUnknownCount,
            isolatedCount = isolatedCount,
            failedCount = failedCount
        )
    }

    private suspend fun scheduleAlarmClock(
        alarmId: Long,
        triggerTime: Long,
        expectedRevision: Long? = null,
        expectedGeneration: Int? = null,
        expectedAlarmRevision: Int? = null,
        expectedRestoreEpoch: Long? = null,
        reassertSettled: Boolean = false,
        onAccepted: (Long) -> Unit = {}
    ): Boolean {
        val fallbackBeforeSet = DirectBootAlarmCache.read(context)?.takeIf { it.alarmId == alarmId }
        testOnImmediatePreOsBarrier?.invoke(alarmId, triggerTime)

        val currentAlarm = repository.getById(alarmId)
        if (currentAlarm != null && !currentAlarm.isQuickAlarm) {
            if (!currentAlarm.isEnabled) {
                Log.i("AlarmScheduler", "Aborting raw OS set for alarm $alarmId: DB alarm became disabled")
                return false
            }
            if (expectedGeneration != null && currentAlarm.generation > expectedGeneration) {
                Log.i("AlarmScheduler", "Aborting raw OS set for alarm $alarmId: DB generation advanced to ${currentAlarm.generation} > expected $expectedGeneration")
                return false
            }
            if (expectedGeneration != null && expectedAlarmRevision != null &&
                currentAlarm.generation == expectedGeneration && currentAlarm.revision > expectedAlarmRevision
            ) {
                Log.i("AlarmScheduler", "Aborting raw OS set for alarm $alarmId: DB revision advanced to ${currentAlarm.revision} > expected $expectedAlarmRevision")
                return false
            }
        }
        if (expectedRestoreEpoch != null && expectedRestoreEpoch > 0L) {
            val liveEpoch = currentRestoreEpochOrNull()
            if (liveEpoch == null || liveEpoch != expectedRestoreEpoch) {
                Log.i("AlarmScheduler", "Aborting raw OS set for alarm $alarmId: restoreEpoch $liveEpoch != expected $expectedRestoreEpoch")
                return false
            }
        }

        val fireId = AlarmIncidentEvent.fireIdFor(alarmId, triggerTime)
        val showAlarmClockIcon = preferencesManager.getCachedSettings().showAlarmClockIcon
        recordScheduleIncident(
            alarmId = alarmId,
            fireId = fireId,
            triggerTime = triggerTime,
            status = AlarmIncidentEvent.STATUS_REQUESTED,
            reasonCode = if (showAlarmClockIcon) "SET_ALARM_CLOCK" else "SET_EXACT_ALLOW_WHILE_IDLE"
        )
        val ledgerOwned = routeAuthority.isOwnerRouteActive() && currentAlarm?.isQuickAlarm != true
        val owner = if (ledgerOwned) scheduleAuthorityOwnerProvider?.get() else null
        if (ledgerOwned && owner == null) return false
        var freshOsRegistration = false
        val success = if (owner != null) {
            val actionKey = "act-sched-$alarmId-$triggerTime"
            var ownerRes = owner.executeOperation(
                alarmId = alarmId,
                desiredOperation = "SET",
                desiredTriggerMillis = triggerTime,
                actionKey = actionKey,
                expectedRevision = expectedRevision
            )
            val reasserting = reassertSettled && ownerRes is OwnerResult.DuplicateIgnored
            if (reasserting) {
                // The ledger settled this SET earlier; recovery must not assume the OS still holds it.
                ownerRes = owner.replayBootOsOperation(alarmId)
            }
            if (ownerRes is OwnerResult.OsAccepted && (!reasserting || ownerRes.actionKey == actionKey)) {
                onAccepted(ownerRes.revision)
                freshOsRegistration = true
                true
            } else if (!reasserting && ownerRes is OwnerResult.DuplicateIgnored) {
                // A duplicate only says that this SET was accepted once. Without the PendingIntent the OS cannot hold it
                // any more, so this is a failed registration: it is reported, and a recovery run applies the SET again.
                hasOrdinaryReservation(context, alarmId)
            } else {
                false
            }
        } else {
            val restoreEpoch = expectedRestoreEpoch ?: (currentRestoreEpochOrNull() ?: 0L)
            val resolvedGeneration = when {
                currentAlarm != null && currentAlarm.isQuickAlarm -> 0
                currentAlarm != null && currentAlarm.generation > 0 -> currentAlarm.generation
                expectedGeneration != null && expectedGeneration > 0 -> expectedGeneration
                else -> 0
            }
            val osSuccess = applyRawOsSetWithEpoch(alarmId, triggerTime, restoreEpoch, resolvedGeneration)
            if (osSuccess) freshOsRegistration = true
            osSuccess
        }

        if (success) {
            if (freshOsRegistration) {
                DirectBootAlarmCache.cancelSupersededFallbacks(
                    context = context,
                    captured = fallbackBeforeSet,
                    alarmId = alarmId,
                    triggerTime = triggerTime,
                    generation = expectedGeneration ?: 0
                )
                retireDirectBootV2(alarmId, triggerTime, expectedGeneration ?: 0)
            }
            recordScheduleIncident(
                alarmId = alarmId,
                fireId = fireId,
                triggerTime = triggerTime,
                status = AlarmIncidentEvent.STATUS_SUCCEEDED,
                reasonCode = if (showAlarmClockIcon) "SET_ALARM_CLOCK" else "SET_EXACT_ALLOW_WHILE_IDLE"
            )
        }
        return success
    }

    private fun recordScheduleIncident(
        alarmId: Long,
        fireId: String,
        triggerTime: Long,
        status: String,
        reasonCode: String
    ) {
        alarmIncidentRepository.recordAsync(
            alarmId = alarmId,
            fireId = fireId,
            scheduledAt = triggerTime,
            type = AlarmIncidentEvent.TYPE_SCHEDULE,
            status = status,
            reasonCode = reasonCode,
            source = "AlarmScheduler"
        )
    }

    private fun scheduleSupportingWork(
        watchdog: OwnerWorkIdentity?,
        alarm: Alarm,
        triggerTime: Long,
        restoreEpoch: Long = 0L,
        expectedRevision: Long? = null
    ) {
        scheduleSmartAlarmStart(alarm, triggerTime, restoreEpoch = restoreEpoch, expectedRevision = expectedRevision)
        scheduleHueSunrise(alarm, triggerTime, restoreEpoch = restoreEpoch)
        if (!routeAuthority.isOwnerRouteActive() || watchdog != null || alarm.isQuickAlarm) {
            scheduleFireWatchdog(alarm, triggerTime, restoreEpoch, watchdog)
        }
    }

    /**
     * Enqueue a proactive fire-verification check shortly after the scheduled
     * fire. [FireWatchdogWorker] re-fires the alarm if AlarmManager silently
     * failed to deliver it. The "repeat missed alarms" opt-in is checked at run
     * time by the worker, so toggling the setting needs no rescheduling.
     */
    private fun scheduleFireWatchdog(
        alarm: Alarm,
        triggerTime: Long,
        restoreEpoch: Long,
        watchdog: OwnerWorkIdentity?,
        policy: ExistingWorkPolicy = ExistingWorkPolicy.REPLACE
    ) {
        val workManager = WorkManager.getInstance(context)
        val checkAtMs = triggerTime + FireWatchdogPolicy.WATCHDOG_DELAY_MS
        val delayMs = (checkAtMs - System.currentTimeMillis()).coerceAtLeast(0)
        val dataBuilder = Data.Builder()
            .putLong(FireWatchdogWorker.KEY_ALARM_ID, alarm.id)
            .putLong(FireWatchdogWorker.KEY_SCHEDULED_AT, triggerTime)
        if (!alarm.isQuickAlarm && alarm.generation > 0) {
            dataBuilder.putInt(FireWatchdogWorker.KEY_EXPECTED_GENERATION, alarm.generation)
        }
        if (restoreEpoch > 0L) {
            dataBuilder.putLong(FireWatchdogWorker.KEY_EXPECTED_RESTORE_EPOCH, restoreEpoch)
        }
        val requestBuilder = OneTimeWorkRequestBuilder<FireWatchdogWorker>()
            .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
        if (watchdog != null) {
            dataBuilder.putString(OwnerWorkIdentity.KEY_OWNER_WORK, watchdog.ownerUniqueName())
            dataBuilder.putString(OwnerWorkIdentity.KEY_OWNER_INSTANCE_TOKEN, watchdog.instanceToken)
            dataBuilder.putLong(OwnerWorkIdentity.KEY_OWNER_SCHEDULE_REVISION, watchdog.scheduleRevision)
            dataBuilder.putLong(OwnerWorkIdentity.KEY_OWNER_RESTORE_EPOCH, watchdog.restoreEpoch)
            requestBuilder.addTag(OwnerWorkIdentity.ownerWorkTag(watchdog.ownerUniqueName()))
        }
        val workRequest = requestBuilder
            .setInputData(dataBuilder.build())
            .build()
        workManager.enqueueUniqueWork(
            watchdog?.ownerUniqueName() ?: FireWatchdogWorker.uniqueName(alarm.id),
            policy,
            workRequest
        )
    }

    internal suspend fun reconstructOwnerFireWatchdogs(batchResult: ScheduleOutcome.BatchResult) {
        if (!routeAuthority.isOwnerRouteActive()) return
        readEnabledForReport()?.let { reportReservations(batchResult.outcomes, it, complete = true) }
        val epoch = currentRestoreEpochOrNull() ?: return
        settleRungByDirectBootV1(epoch)
        for (outcome in batchResult.outcomes.values) {
            val armed = outcome as? ScheduleOutcome.Armed ?: continue
            // The replay result carries no generation, so a successor could be registered after it.
            // Under the slot lock no other SET or CANCEL of this alarm can run between these reads and effects.
            withMainSlotLock(armed.alarmId) {
                reconstructOwnerFireWatchdogLocked(armed, epoch)
            }
        }
        // The replay re-arms main reservations only; a fire before the first unlock consumed the DE slot.
        withSchedulerRecoveryGate(onBlocked = {}) { replenishDirectBootV1Snapshot(replaceLater = true) }
    }

    /**
     * The replay skips an elapsed SET and leaves it to the watchdog. V1 keeps the evidence of one ring only, though: after
     * another restart a second alarm can take its place before the watchdog runs, and the first one would ring again.
     * So whatever V1 has demonstrably rung gets its next time here, as on the legacy route.
     */
    private suspend fun settleRungByDirectBootV1(epoch: Long) {
        val now = System.currentTimeMillis()
        val rung = repository.getEnabledNormalAlarms().filter { alarm ->
            val at = alarm.nextTriggerTime
            at in 1..now &&
                DirectBootAlarmCache.inspectFiredEvidenceForOccurrence(context, alarm.id, at, now) is
                    DirectBootAlarmCache.DirectBootV1FiredEvidenceStatus.DeliveredConsumed &&
                !com.sysadmindoc.alarmclock.directboot.DirectBootAlarmService.isActivelyFiringV1Occurrence(alarm.id, at) &&
                OwnerWorkIdentity.settledWatchdog(repository.getAuthorityByAlarmId(alarm.id), alarm.id, at, epoch) != null
        }
        for (alarm in rung) {
            val outcome = rescheduleAllInBatches(onlyAlarmId = alarm.id).outcomes[alarm.id]
            // The watchdog still has this occurrence and tries again.
            if (outcome is ScheduleOutcome.RegistrationFailed) Log.w("AlarmScheduler", "Alarm ${alarm.id} rang before the unlock; its next time is not reserved yet", outcome.cause)
        }
    }

    private suspend fun reconstructOwnerFireWatchdogLocked(armed: ScheduleOutcome.Armed, epoch: Long) {
        val alarm = try {
            repository.getById(armed.alarmId)?.sanitized()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        } ?: return
        if (!alarm.isEnabled || alarm.isQuickAlarm || alarm.generation <= 0) return
        val authority = try {
            repository.getAuthorityByAlarmId(armed.alarmId)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
        val watchdog = OwnerWorkIdentity.settledWatchdog(
            authority = authority,
            id = armed.alarmId,
            trigger = armed.triggerTime,
            epoch = epoch
        ) ?: return
        // Replay re-arms the main slot without scheduleAlarmClock, so the fallback armed at
        // LOCKED_BOOT for this same occurrence would otherwise ring a second time.
        DirectBootAlarmCache.cancelSupersededFallbacks(
            context = context,
            captured = null,
            alarmId = armed.alarmId,
            triggerTime = armed.triggerTime,
            generation = alarm.generation
        )
        retireDirectBootV2(armed.alarmId, armed.triggerTime, alarm.generation)
        try {
            scheduleFireWatchdog(
                alarm = alarm,
                triggerTime = armed.triggerTime,
                restoreEpoch = epoch,
                watchdog = watchdog,
                policy = ExistingWorkPolicy.KEEP
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("AlarmScheduler", "Failed reconstructing Owner FireWatchdog for alarm ${armed.alarmId}", e)
        }
    }

    private fun scheduleSmartAlarmStart(
        alarm: Alarm,
        triggerTime: Long,
        restoreEpoch: Long = 0L,
        expectedRevision: Long? = null
    ) {
        // KNO-75 Step 6 / KNO-76: Personal edition retires Smart early-fire runtime.
        // Retire any pre-existing OS Smart PI for this alarmId without registering
        // new Smart exact alarms or calling startForegroundService(SmartAlarmService),
        // while keeping Main PI, triggerTime, DirectBoot, and FireWatchdog untouched.
        cancelSmartAlarmStart(alarm.id)
    }

    private enum class HueCancelRequestStatus {
        /**
         * WorkManager returned an asynchronous [androidx.work.Operation] for the cancel request.
         * This indicates only that cancellation was requested — NOT that WorkManager finished
         * durable SQLite cancellation. [HueSunriseWorker.doWork] enforces independent entry guard.
         */
        REQUESTED_ASYNC_OPERATION_OBTAINED,
        REQUEST_FAILED
    }

    private fun scheduleHueSunrise(alarm: Alarm, triggerTime: Long, restoreEpoch: Long = 0L) {
        // KNO-75 Step 6 / KNO-76: Personal edition retires Hue Sunrise runtime.
        // Submit a best-effort async WorkManager cancel request for any pre-existing
        // hue_sunrise_<alarmId> work without enqueuing new work or APPEND chains,
        // and without unconditionally cancelling HueSunriseNotifications because
        // notificationId (800_000 + alarmId % 100_000) can collide across alarmIds.
        cancelHueSunrise(alarm.id)
    }

    private fun cancelHueSunrise(alarmId: Long): HueCancelRequestStatus {
        return try {
            val operation: Any? = WorkManager.getInstance(context)
                .cancelUniqueWork(HueSunriseWorker.uniqueName(alarmId))
            if (operation == null) {
                Log.w(
                    "AlarmScheduler",
                    "Hue sunrise cancelUniqueWork returned null Operation for alarm $alarmId; relying on HueSunriseWorker fail-closed entry guard"
                )
                HueCancelRequestStatus.REQUEST_FAILED
            } else {
                HueCancelRequestStatus.REQUESTED_ASYNC_OPERATION_OBTAINED
            }
        } catch (e: Exception) {
            Log.e(
                "AlarmScheduler",
                "Failed to request Hue sunrise work cancel for alarm $alarmId; relying on HueSunriseWorker fail-closed entry guard",
                e
            )
            HueCancelRequestStatus.REQUEST_FAILED
        }
    }

    internal fun cancelScheduledEntries(
        alarmId: Long,
        includeFollowUpWorkers: Boolean = false,
        targetGen: com.sysadmindoc.alarmclock.service.AlarmGeneration? = null,
        expectedRevision: Long? = null,
        expectedGeneration: Int? = null
    ) {
        cancelScheduledEntriesWithResult(
            alarmId = alarmId,
            includeFollowUpWorkers = includeFollowUpWorkers,
            targetGen = targetGen,
            expectedRevision = expectedRevision,
            expectedGeneration = expectedGeneration
        )
    }

    internal suspend fun cancelScheduledEntriesSuspending(
        alarmId: Long,
        includeFollowUpWorkers: Boolean = false,
        targetGen: com.sysadmindoc.alarmclock.service.AlarmGeneration? = null,
        expectedRevision: Long? = null,
        expectedGeneration: Int? = null,
        expectedMaxNextTrigger: Long? = null,
        expectedRestoreEpoch: Long? = null
    ): Boolean = withSchedulerRecoveryGate(
        onBlocked = { false }
    ) {
        cancelScheduledEntriesAssumingRecoveryLock(
            alarmId = alarmId,
            includeFollowUpWorkers = includeFollowUpWorkers,
            targetGen = targetGen,
            expectedRevision = expectedRevision,
            expectedGeneration = expectedGeneration,
            expectedMaxNextTrigger = expectedMaxNextTrigger,
            expectedRestoreEpoch = expectedRestoreEpoch
        )
    }

    internal fun cancelScheduledEntriesWithResult(
        alarmId: Long,
        includeFollowUpWorkers: Boolean = false,
        targetGen: com.sysadmindoc.alarmclock.service.AlarmGeneration? = null,
        expectedRevision: Long? = null,
        expectedGeneration: Int? = null,
        expectedMaxNextTrigger: Long? = null,
        expectedRestoreEpoch: Long? = null
    ): Boolean = ScheduleAuthorityOwner.withAuthenticatedSyncRecoveryGate(
        context = context,
        onBlocked = { false }
    ) {
        cancelScheduledEntriesAssumingRecoveryLock(
            alarmId = alarmId,
            includeFollowUpWorkers = includeFollowUpWorkers,
            targetGen = targetGen,
            expectedRevision = expectedRevision,
            expectedGeneration = expectedGeneration,
            expectedMaxNextTrigger = expectedMaxNextTrigger,
            expectedRestoreEpoch = expectedRestoreEpoch
        )
    }

    private suspend fun cancelScheduledEntriesAssumingRecoveryLock(
        alarmId: Long,
        includeFollowUpWorkers: Boolean = false,
        targetGen: com.sysadmindoc.alarmclock.service.AlarmGeneration? = null,
        expectedRevision: Long? = null,
        expectedGeneration: Int? = null,
        expectedMaxNextTrigger: Long? = null,
        expectedRestoreEpoch: Long? = null
    ): Boolean {
        var shouldReplenishDirectBootV1 = false
        val cancelCompleted = withMainSlotLock(alarmId) {
            val fallbackBeforeCancel = DirectBootAlarmCache.read(context)?.takeIf { it.alarmId == alarmId }
            var isCancelAccepted = false
            val ownerBeforeCancel = if (routeAuthority.isOwnerRouteActive() && expectedRevision != null) {
                repository.getAuthorityByAlarmId(alarmId)?.takeIf {
                    it.scheduleRevision == expectedRevision && it.instanceToken.isNotBlank() &&
                        it.scheduleRevision > 0L && it.restoreEpoch > 0L && it.alarmId == alarmId
                }
            } else null
            var isStaleRejected = fallbackBeforeCancel != null && (
                (expectedGeneration != null && expectedGeneration > 0 && fallbackBeforeCancel.generation > expectedGeneration) ||
                (targetGen != null && fallbackBeforeCancel.triggerTime != targetGen.scheduledAt) ||
                (expectedMaxNextTrigger != null && fallbackBeforeCancel.triggerTime > expectedMaxNextTrigger)
            )
            var osCancelFailed = false
            if (expectedRestoreEpoch != null) {
                val currentMetaEpoch = currentRestoreEpochOrNull()
                if (currentMetaEpoch == null || currentMetaEpoch <= 0L || currentMetaEpoch != expectedRestoreEpoch) {
                    Log.i(
                        "AlarmScheduler",
                        "Aborting stale cancelScheduledEntries for alarm $alarmId: current restoreEpoch=$currentMetaEpoch != expected=$expectedRestoreEpoch"
                    )
                    isStaleRejected = true
                }
            }
            val currentAlarm = if (!isStaleRejected) repository.getById(alarmId) else null
            val ledgerOwned = routeAuthority.isOwnerRouteActive() && currentAlarm?.isQuickAlarm != true
            if (!isStaleRejected &&
                expectedMaxNextTrigger != null &&
                currentAlarm != null &&
                !currentAlarm.isQuickAlarm &&
                currentAlarm.isEnabled &&
                currentAlarm.nextTriggerTime > expectedMaxNextTrigger
            ) {
                Log.i(
                    "AlarmScheduler",
                    "Aborting stale cancelScheduledEntries for alarm $alarmId: current nextTriggerTime ${currentAlarm.nextTriggerTime} > expectedMaxNextTrigger $expectedMaxNextTrigger"
                )
                isStaleRejected = true
            }
            if (!isStaleRejected &&
                expectedGeneration != null &&
                currentAlarm != null &&
                !currentAlarm.isQuickAlarm &&
                currentAlarm.generation > expectedGeneration
            ) {
                Log.i("AlarmScheduler", "Aborting stale cancelScheduledEntries for alarm $alarmId: current DB generation ${currentAlarm.generation} > expected $expectedGeneration")
                isStaleRejected = true
            }
            if (!isStaleRejected &&
                !routeAuthority.isOwnerRouteActive() &&
                expectedRevision != null &&
                expectedRevision > 0L
            ) {
                val auth = repository.getAuthorityByAlarmId(alarmId)
                if (auth != null && auth.scheduleRevision != expectedRevision) {
                    Log.i(
                        "AlarmScheduler",
                        "Aborting stale cancelScheduledEntries for alarm $alarmId: scheduleRevision ${auth.scheduleRevision} != expected $expectedRevision"
                    )
                    isStaleRejected = true
                }
            }
            if (!isStaleRejected && targetGen != null) {
                if (currentAlarm != null && currentAlarm.nextTriggerTime > targetGen.scheduledAt) {
                    Log.i("AlarmScheduler", "Aborting stale cancelScheduledEntries for alarm $alarmId: targetGen $targetGen is older than current DB trigger ${currentAlarm.nextTriggerTime}")
                    isStaleRejected = true
                }
            }
            if (!isStaleRejected) {
                val owner = if (ledgerOwned) scheduleAuthorityOwnerProvider?.get() else null
                if (owner != null) {
                    val actionKey = "act-cancel-$alarmId-${System.currentTimeMillis()}"
                    val cancelResult = owner.executeOperation(
                        alarmId = alarmId,
                        desiredOperation = "CANCEL",
                        desiredTriggerMillis = null,
                        actionKey = actionKey,
                        expectedRevision = expectedRevision
                    )
                    isCancelAccepted = cancelResult is OwnerResult.OsAccepted || cancelResult is OwnerResult.DuplicateIgnored
                } else {
                    if (ledgerOwned) {
                        Log.w("AlarmScheduler", "Owner route active but scheduleAuthorityOwnerProvider is null for alarm $alarmId; aborting cancel")
                        isCancelAccepted = false
                    } else {
                        val osCancelOk = applyRawOsCancel(alarmId)
                        osCancelFailed = !osCancelOk
                        isCancelAccepted = osCancelOk
                    }
                }
            }

            if (isStaleRejected || !isCancelAccepted) {
                when {
                    routeAuthority.isOwnerRouteActive() ->
                        Log.w("AlarmScheduler", "Cancellation unfulfilled or rejected for alarm $alarmId under OWNER_EXCLUSIVE; skipping destructive side effects")
                    isStaleRejected ->
                        Log.w("AlarmScheduler", "Stale cancellation rejected for alarm $alarmId under LEGACY_ONLY; withholding DirectBoot and follow-up cleanup")
                    osCancelFailed ->
                        Log.w("AlarmScheduler", "Main OS cancellation failed (OS state UNKNOWN) for alarm $alarmId under LEGACY_ONLY; withholding DirectBoot and follow-up cleanup")
                    else ->
                        Log.w("AlarmScheduler", "Cancellation not accepted for alarm $alarmId; withholding DirectBoot and follow-up cleanup")
                }
                return@withMainSlotLock false
            }

            val removeOutcome = DirectBootAlarmCache.removeIfMatchesWithOutcome(
                context, alarmId, fallbackBeforeCancel
            )
            DirectBootAlarmCache.cancelArmedFallback(context, alarmId, maxGeneration = expectedGeneration)
            retireDirectBootV2(alarmId, triggerTime = null, generation = expectedGeneration ?: 0)
            shouldReplenishDirectBootV1 =
                removeOutcome.status == DirectBootAlarmCache.DirectBootV1RemoveStatus.CLEARED

            val smartCancelOk = cancelSmartAlarmStart(alarmId)
            val hueCancelStatus = cancelHueSunrise(alarmId)

            val workManager = WorkManager.getInstance(context)
            if (!ledgerOwned) {
                workManager.cancelUniqueWork(FireWatchdogWorker.uniqueName(alarmId))
            } else if (ownerBeforeCancel != null) {
                workManager.cancelUniqueWork(
                    OwnerWorkIdentity.fromAuthority(ownerBeforeCancel, SupportingWorkType.FIRE_WATCHDOG).ownerUniqueName()
                )
            }
            if (includeFollowUpWorkers) {
                if (!ledgerOwned) {
                    if (alarmId > 0L) {
                        workManager.cancelUniqueWork(
                            OwnerWorkIdentity.legacyUniqueName(alarmId, SupportingWorkType.GUARDIAN)
                        )
                        workManager.cancelAllWorkByTag(
                            com.sysadmindoc.alarmclock.worker.GuardianWorker.alarmTag(alarmId)
                        )
                    }
                    workManager.cancelUniqueWork("wake_confirm_$alarmId")
                    workManager.cancelAllWorkByTag("wake_confirm_$alarmId")
                    cancelLegacyWakeCheckRefireExactAlarmsForAlarm(context, alarmId)
                    com.sysadmindoc.alarmclock.worker.WakeConfirmOccurrenceStore.cancelAllForAlarm(context, alarmId)
                } else if (ownerBeforeCancel != null &&
                    ownerBeforeCancel.instanceToken.isNotBlank() &&
                    ownerBeforeCancel.scheduleRevision > 0L
                ) {
                    val guardianOwner = OwnerWorkIdentity.fromAuthority(ownerBeforeCancel, SupportingWorkType.GUARDIAN)
                    val wakeConfirmOwner = OwnerWorkIdentity.fromAuthority(ownerBeforeCancel, SupportingWorkType.WAKE_CONFIRM)
                    workManager.cancelUniqueWork(guardianOwner.ownerUniqueName())
                    workManager.cancelUniqueWork(wakeConfirmOwner.ownerUniqueName())
                    val cancelledRecords = com.sysadmindoc.alarmclock.worker.WakeConfirmOccurrenceStore.cancelForOwnerIdentity(
                        context = context,
                        alarmId = alarmId,
                        ownerWorkName = wakeConfirmOwner.ownerUniqueName()
                    )
                    for (rec in cancelledRecords) {
                        cancelLegacyWakeCheckRefireExactAlarmsForOccurrence(
                            context = context,
                            alarmId = alarmId,
                            scheduledAt = rec.scheduledAt,
                            fireId = rec.fireId
                        )
                    }
                }
            }
            smartCancelOk && hueCancelStatus == HueCancelRequestStatus.REQUESTED_ASYNC_OPERATION_OBTAINED
        }
        if (shouldReplenishDirectBootV1) {
            replenishDirectBootV1Snapshot(excludedAlarmId = alarmId)
        }
        return cancelCompleted
    }

    private sealed interface AuthorityReadResult<out T> {
        data object Absent : AuthorityReadResult<Nothing>
        data class Present<T>(val value: T) : AuthorityReadResult<T>
        data class ReadFailed(val cause: Throwable) : AuthorityReadResult<Nothing>
    }

    private inline fun <T : Any> readAuthorityState(block: () -> T?): AuthorityReadResult<T> =
        try {
            val value = block()
            if (value == null) AuthorityReadResult.Absent else AuthorityReadResult.Present(value)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (t: Throwable) {
            AuthorityReadResult.ReadFailed(t)
        }

    /**
     * The DE slot holds one alarm and a save only compares its own alarm with the slot. When the slot
     * owner fires, moves to a later time or goes away, the earliest remaining alarm must take the slot,
     * or it could not ring before the first unlock. Runs under the recovery gate, outside slot locks.
     *
     * @param replaceLater also takes the slot from an expired or later alarm. A cancellation fills an empty slot only.
     * @param skipBusy never waits for another alarm's slot operation. Boot and health wait, so they converge.
     *   It does wait for that alarm's short fire watchdog check, which would not refill the slot afterwards.
     */
    private suspend fun replenishDirectBootV1Snapshot(
        excludedAlarmId: Long = 0L,
        replaceLater: Boolean = false,
        skipBusy: Boolean = false,
        leavingV2: Boolean = false
    ) {
        if (coroutineContext[ScheduleAuthorityOwner.ActiveMainSlotLockContext] != null) return
        if (!canScheduleExactAlarms()) return
        if (!leavingV2 && isDirectBootV2InForce() && isDirectBootV1HeldByQuick()) return
        fun slotCovers(triggerTime: Long): Boolean = DirectBootAlarmCache.read(context)
            ?.let { !replaceLater || (it.isSchedulable(System.currentTimeMillis()) && it.triggerTime <= triggerTime) } == true

        try {
            val now = System.currentTimeMillis()
            val preliminaryCandidates = repository.getEnabledNormalAlarms()
                .asSequence()
                .filter { candidate ->
                    candidate.id > 0L &&
                        candidate.id != excludedAlarmId &&
                        candidate.isEnabled &&
                        candidate.isNormalAlarm &&
                        !candidate.isQuickAlarm &&
                        candidate.generation >= 1 &&
                        candidate.revision >= 1 &&
                        candidate.nextTriggerTime > now
                }
                .sortedBy { it.nextTriggerTime }
                .toList()

            if (preliminaryCandidates.isEmpty()) return

            for (candidate in preliminaryCandidates) {
                if (slotCovers(candidate.nextTriggerTime)) return

                val stopSearch = withMainSlotLock(candidate.id, onBusy = if (skipBusy) ({ false }) else null) {
                    val freshNow = System.currentTimeMillis()
                    if (!canScheduleExactAlarms()) return@withMainSlotLock true

                    val freshCandidate = repository.getById(candidate.id)?.sanitized()
                        ?: return@withMainSlotLock false
                    if (freshCandidate.id <= 0L ||
                        freshCandidate.id == excludedAlarmId ||
                        !freshCandidate.isEnabled ||
                        !freshCandidate.isNormalAlarm ||
                        freshCandidate.isQuickAlarm ||
                        freshCandidate.generation < 1 ||
                        freshCandidate.revision < 1 ||
                        freshCandidate.nextTriggerTime <= freshNow
                    ) {
                        return@withMainSlotLock false
                    }
                    if (slotCovers(freshCandidate.nextTriggerTime)) return@withMainSlotLock true

                    if (DirectBootAlarmCache.hasFiredWitness(
                            context,
                            freshCandidate.id,
                            freshCandidate.nextTriggerTime
                        )
                    ) {
                        return@withMainSlotLock false
                    }

                    // OS reservation proof boundary (matches BootRescheduleWorker):
                    // FLAG_NO_CREATE != null proves only that the Legacy V1 PendingIntent token
                    // (AlarmReceiver, ALARM_FIRE, requestCode=alarmId.toInt(), data=null) exists and
                    // was not cancelled; Android AlarmManager exposes no general queue query for
                    // setExactAndAllowWhileIdle, and Intent.filterEquals ignores triggerTime/fireId extras.
                    if (lookupPendingIntentForCancel(freshCandidate.id) == null) {
                        return@withMainSlotLock false
                    }

                    val meta = when (
                        val metaRead = readAuthorityState {
                            repository.database.scheduleAuthorityDao().getMetaById(1)
                        }
                    ) {
                        is AuthorityReadResult.ReadFailed -> {
                            Log.w(
                                "AlarmScheduler",
                                "Aborting DirectBoot V1 replenishment: failed reading ScheduleAuthorityMeta",
                                metaRead.cause
                            )
                            return@withMainSlotLock true
                        }
                        is AuthorityReadResult.Absent -> null
                        is AuthorityReadResult.Present -> metaRead.value
                    }
                    if (meta != null) {
                        val validBootstrapState = meta.bootstrapState == "INITIALIZED" ||
                            meta.bootstrapState == "ENFORCED"
                        if (meta.id != 1 || meta.restoreEpoch <= 0L || !validBootstrapState) {
                            return@withMainSlotLock true
                        }
                    }

                    // Fail-closed: distinguish clean LEGACY_ONLY absence from DB read failure.
                    val authority = when (
                        val authorityRead = readAuthorityState {
                            repository.getAuthorityByAlarmId(freshCandidate.id)
                        }
                    ) {
                        is AuthorityReadResult.ReadFailed -> {
                            Log.w(
                                "AlarmScheduler",
                                "Aborting DirectBoot V1 replenishment for candidate ${freshCandidate.id}: failed reading ScheduleAuthority",
                                authorityRead.cause
                            )
                            return@withMainSlotLock true
                        }
                        is AuthorityReadResult.Absent -> null
                        is AuthorityReadResult.Present -> authorityRead.value
                    }
                    if (routeAuthority.isOwnerRouteActive() &&
                        (authority?.reconcileState != "SETTLED" ||
                            authority.desiredTriggerMillis != freshCandidate.nextTriggerTime)
                    ) {
                        // The owner route trusts only an occurrence whose SET it has settled.
                        return@withMainSlotLock false
                    }
                    if (authority != null) {
                        // LEGACY_ONLY route contract: ScheduleAuthority may legitimately carry
                        // desiredTriggerMillis=0/stale, pre-ID definitionRevision, or
                        // reconcileState="RECONCILING" from edits/toggles/restores without an Owner
                        // reconciler. Enforce only LEGACY_ONLY safety fences; strict OWNER_EXCLUSIVE
                        // invariants remain isolated in DirectBootNormalCandidatePlanner.
                        val epochMatches = meta != null &&
                            meta.restoreEpoch > 0L &&
                            authority.restoreEpoch > 0L &&
                            authority.restoreEpoch == meta.restoreEpoch
                        val reconcileStateAllowed = authority.reconcileState == "SETTLED" ||
                            authority.reconcileState == "RECONCILING"
                        val authorityValid = authority.lifecycle == "LIVE" &&
                            authority.desiredOperation == "SET" &&
                            reconcileStateAllowed &&
                            authority.scheduleRevision > 0L &&
                            epochMatches
                        if (!authorityValid) {
                            return@withMainSlotLock false
                        }
                    }

                    if (DirectBootAlarmCache.read(context) != null) {
                        DirectBootAlarmCache.saveIfEarlier(context, freshCandidate, freshCandidate.nextTriggerTime, freshNow)
                        return@withMainSlotLock true
                    }
                    when (
                        DirectBootAlarmCache.saveIfSnapshotAbsentWithStatus(
                            context = context,
                            alarm = freshCandidate,
                            triggerTime = freshCandidate.nextTriggerTime,
                            now = freshNow
                        )
                    ) {
                        DirectBootAlarmCache.DirectBootV1SaveStatus.SAVED -> true
                        DirectBootAlarmCache.DirectBootV1SaveStatus.ALREADY_PRESENT -> true
                        DirectBootAlarmCache.DirectBootV1SaveStatus.PERSIST_FAILED -> {
                            Log.w(
                                "AlarmScheduler",
                                "DirectBoot V1 replenishment persistence failed (commit returned false) for candidate ${freshCandidate.id}"
                            )
                            true
                        }
                        DirectBootAlarmCache.DirectBootV1SaveStatus.INVALID_INPUT -> false
                    }
                }

                if (stopSearch) return
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.w("AlarmScheduler", "Failed replenishing DirectBoot V1 snapshot", e)
        }
    }

    private fun cancelSmartAlarmStart(alarmId: Long): Boolean {
        val smartIntent = Intent(context, SmartAlarmService::class.java).apply {
            action = SmartAlarmService.ACTION_START_SMART
        }
        val smartPending = PendingIntent.getForegroundService(
            context,
            (alarmId + 50000).toInt(),
            smartIntent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )
        if (smartPending != null) {
            return try {
                alarmManager.cancel(smartPending)
                smartPending.cancel()
                true
            } catch (e: Exception) {
                Log.e("AlarmScheduler", "Failed to cancel Smart-alarm PI for alarm $alarmId", e)
                false
            }
        }
        return true
    }

    private fun createPendingIntent(
        alarmId: Long,
        triggerTime: Long = 0L,
        fireId: String = ""
    ): PendingIntent = createPendingIntentWithEpoch(
        alarmId = alarmId,
        triggerTime = triggerTime,
        fireId = fireId,
        restoreEpoch = 0L
    )

    private fun createPendingIntentWithEpoch(
        alarmId: Long,
        triggerTime: Long = 0L,
        fireId: String = "",
        restoreEpoch: Long = 0L,
        expectedGeneration: Int = 0,
        ownerInstanceToken: String? = null,
        ownerScheduleRevision: Long = 0L
    ): PendingIntent {
        val intent = Intent(context, AlarmReceiver::class.java).apply {
            action = "com.sysadmindoc.alarmclock.ALARM_FIRE"
            putExtra(EXTRA_ALARM_ID, alarmId)
            putExtra(EXTRA_SCHEDULED_AT, triggerTime)
            putExtra(EXTRA_ALARM_FIRE_ID, fireId.ifBlank { AlarmIncidentEvent.fireIdFor(alarmId, triggerTime) })
            putExtra(EXTRA_QUICK_ALARM, false)
            if (restoreEpoch > 0L) {
                putExtra(EXTRA_RESTORE_EPOCH, restoreEpoch)
            }
            if (expectedGeneration > 0) {
                putExtra(EXTRA_EXPECTED_GENERATION, expectedGeneration)
            }
            if (!ownerInstanceToken.isNullOrBlank()) {
                putExtra(OwnerWorkIdentity.EXTRA_OWNER_INSTANCE_TOKEN, ownerInstanceToken)
            }
            if (ownerScheduleRevision > 0L) {
                putExtra(OwnerWorkIdentity.EXTRA_OWNER_SCHEDULE_REVISION, ownerScheduleRevision)
            }
        }
        return PendingIntent.getBroadcast(
            context,
            alarmId.toInt(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun lookupPendingIntentForCancel(alarmId: Long): PendingIntent? {
        val intent = Intent(context, AlarmReceiver::class.java).apply {
            action = "com.sysadmindoc.alarmclock.ALARM_FIRE"
        }
        return PendingIntent.getBroadcast(
            context,
            alarmId.toInt(),
            intent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun lookupPendingIntentForCancel(
        alarmId: Long,
        triggerTime: Long,
        fireId: String
    ): PendingIntent? {
        val intent = Intent(context, AlarmReceiver::class.java).apply {
            action = "com.sysadmindoc.alarmclock.ALARM_FIRE"
            putExtra(EXTRA_ALARM_ID, alarmId)
            if (triggerTime > 0L) {
                putExtra(EXTRA_SCHEDULED_AT, triggerTime)
                putExtra(EXTRA_ALARM_FIRE_ID, fireId.ifBlank { AlarmIncidentEvent.fireIdFor(alarmId, triggerTime) })
            }
        }
        return PendingIntent.getBroadcast(
            context,
            alarmId.toInt(),
            intent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )
    }

    @androidx.annotation.VisibleForTesting
    internal fun isValidDormantMainV2IssueToken(issueToken: String): Boolean {
        if (issueToken.isBlank()) return false
        if (issueToken.any { it.isWhitespace() || it.isISOControl() }) return false
        return issueToken.all { c ->
            (c in 'a'..'z') || (c in 'A'..'Z') || (c in '0'..'9') ||
                c == '-' || c == '_' || c == '.' || c == '~'
        }
    }

    @androidx.annotation.VisibleForTesting
    internal fun isCanonicalMainV2UuidToken(issueToken: String): Boolean {
        if (issueToken.length != 36) return false
        val uuidRegex = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
        if (!uuidRegex.matches(issueToken)) return false
        return android.net.Uri.encode(issueToken) == PendingIntentIdentityComparator.encodePercentUtf8(issueToken)
    }

    @androidx.annotation.VisibleForTesting
    internal fun buildTokenizedMainV2UriString(alarmId: Long, issueToken: String): String {
        val uriEncoded = android.net.Uri.encode(issueToken)
        val comparatorEncoded = PendingIntentIdentityComparator.encodePercentUtf8(issueToken)
        require(uriEncoded == comparatorEncoded) {
            "Token URI encoding mismatch between Uri.encode and PendingIntentIdentityComparator"
        }
        val uriString = "alarmclock://alarm/issue?alarmId=$alarmId&token=$uriEncoded"
        val parsed = PendingIntentIdentityComparator.parseAndValidateQueryParams(uriString)
        require(parsed != null && parsed["alarmId"] == alarmId.toString() && parsed["token"] == comparatorEncoded) {
            "Tokenized MAIN_V2 URI failed PendingIntentIdentityComparator validation"
        }
        return uriString
    }

    @androidx.annotation.VisibleForTesting
    internal fun verifyMainV2UriParity(alarmId: Long, issueToken: String): Boolean {
        if (alarmId <= 0L || issueToken.isBlank()) return false
        val uriEncoded = android.net.Uri.encode(issueToken)
        val comparatorEncoded = PendingIntentIdentityComparator.encodePercentUtf8(issueToken)
        if (uriEncoded != comparatorEncoded) return false
        val uriString = "alarmclock://alarm/issue?alarmId=$alarmId&token=$uriEncoded"
        val parsed = PendingIntentIdentityComparator.parseAndValidateQueryParams(uriString) ?: return false
        val decoded = PendingIntentIdentityComparator.decodePercentUtf8(parsed["token"] ?: return false) ?: return false
        return parsed["alarmId"] == alarmId.toString() && decoded == issueToken
    }

    /**
     * Creates a tokenized PendingIntent for a specific issued occurrence.
     * Uses filterEquals-distinct Intent.data URI ("alarmclock://alarm/issue?alarmId=$alarmId&token=$issueToken")
     * and a constant requestCode so that different issueTokens produce distinct PendingIntent slots
     * without alarmId.toInt() integer truncation collisions.
     */
    @JvmOverloads
    @androidx.annotation.VisibleForTesting
    internal fun createTokenizedPendingIntent(
        alarmId: Long,
        triggerTime: Long,
        fireId: String,
        issueToken: String,
        restoreEpoch: Long = 0L,
        expectedGeneration: Int = 0
    ): PendingIntent {
        require(issueToken.isNotBlank()) { "issueToken MUST NOT be blank for tokenized PendingIntent" }
        require(alarmId > 0L) { "alarmId MUST be positive for tokenized PendingIntent" }
        require(triggerTime > 0L) { "triggerTime MUST be positive for tokenized PendingIntent" }

        val uri = android.net.Uri.parse(buildTokenizedMainV2UriString(alarmId, issueToken))
        val intent = Intent(context, AlarmReceiver::class.java).apply {
            action = "com.sysadmindoc.alarmclock.ALARM_FIRE"
            data = uri
            putExtra(EXTRA_ALARM_ID, alarmId)
            putExtra(EXTRA_SCHEDULED_AT, triggerTime)
            putExtra(EXTRA_ALARM_FIRE_ID, fireId.ifBlank { AlarmIncidentEvent.fireIdFor(alarmId, triggerTime) })
            putExtra(EXTRA_ISSUE_TOKEN, issueToken)
            putExtra(EXTRA_QUICK_ALARM, false)
            if (restoreEpoch > 0L) {
                putExtra(EXTRA_RESTORE_EPOCH, restoreEpoch)
            }
            if (expectedGeneration > 0) {
                putExtra(EXTRA_EXPECTED_GENERATION, expectedGeneration)
            }
        }
        return PendingIntent.getBroadcast(
            context,
            REQUEST_CODE_ISSUED_OCCURRENCE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    /**
     * Performs a FLAG_NO_CREATE lookup for a tokenized PendingIntent matching [alarmId] and [issueToken].
     */
    @androidx.annotation.VisibleForTesting
    internal fun lookupTokenizedPendingIntentForCancel(alarmId: Long, issueToken: String): PendingIntent? {
        if (alarmId <= 0L || issueToken.isBlank()) return null
        if (!verifyMainV2UriParity(alarmId, issueToken)) return null
        val uri = android.net.Uri.parse(buildTokenizedMainV2UriString(alarmId, issueToken))
        val intent = Intent(context, AlarmReceiver::class.java).apply {
            action = "com.sysadmindoc.alarmclock.ALARM_FIRE"
            data = uri
        }
        return PendingIntent.getBroadcast(
            context,
            REQUEST_CODE_ISSUED_OCCURRENCE,
            intent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun evaluateCanonicalSnoozeSafety(
        alarmId: Long,
        snoozeIssueToken: String,
        scheduledTriggerMillis: Long,
        expectedGeneration: Int,
        expectedRevision: Int,
        instanceToken: String?,
        restoreEpoch: Long
    ): CrossIdentitySafety {
        val uri = buildTokenizedMainV2UriString(alarmId, snoozeIssueToken)
        val descriptor = PendingIntentIdentityDescriptor(
            operationType = PendingIntentOperationType.BROADCAST,
            creatorPackage = context.packageName,
            creatorUserScope = 0,
            targetComponent = AlarmReceiver::class.java.name,
            intentAction = "com.sysadmindoc.alarmclock.ALARM_FIRE",
            intentDataUri = uri,
            requestCode = REQUEST_CODE_ISSUED_OCCURRENCE,
            flags = PendingIntent.FLAG_IMMUTABLE
        )
        val lineage = OccurrenceLineageDescriptor(
            alarmId = alarmId,
            alarmKind = Alarm.KIND_NORMAL,
            scheduledTriggerMillis = scheduledTriggerMillis,
            generation = expectedGeneration,
            revision = expectedRevision.coerceAtLeast(1),
            issueToken = snoozeIssueToken,
            instanceToken = instanceToken,
            restoreEpoch = restoreEpoch
        )
        return PendingIntentIdentityComparator.evaluateSafety(
            descriptor,
            descriptor,
            lineage,
            lineage,
            expectedCreatorPackage = context.packageName
        )
    }

    /**
     * Canonical Snooze Token Lane (KNO-162 R3-P5-A / R3-P5-A1).
     *
     * Strictly gated on `bridgeAuthority.isBridgeActive()` (immutable false in production).
     * Reuses Schema 38 `IssuedOccurrence`, `IssueSlot`, `DurableOperationIntent`, `DurableIntentTriggers`,
     * and tokenized `alarmclock://alarm/issue?alarmId=...&token=...` PendingIntent identity so Legacy
     * Normal alarms (`data = null`) and Canonical Snooze occurrences coexist without red04 collision.
     */
    internal suspend fun scheduleCanonicalSnoozeTokenized(
        bridgeAuthority: SessionRuntimeBridgeAuthority,
        request: CanonicalSnoozeScheduleRequest,
        onPreOsRegistrationBarrier: (suspend (issueToken: String) -> Unit)? = null,
        testIssuedCasOverride: (suspend () -> Int)? = null,
        testOsCancelException: (() -> Throwable?)? = null
    ): CanonicalSnoozeArmOutcome {
        if (!bridgeAuthority.isBridgeActive()) {
            return CanonicalSnoozeArmOutcome.BridgeInactive
        }
        if (request.alarmId <= 0L) {
            return CanonicalSnoozeArmOutcome.WitnessRejected(request.alarmId, "INVALID_ALARM_ID")
        }
        if (request.sessionId.isBlank() || request.sessionAdmissionKey.isBlank()) {
            return CanonicalSnoozeArmOutcome.WitnessRejected(request.alarmId, "BLANK_SESSION_IDENTITY")
        }
        if (request.originalFireId.isBlank() || request.originalScheduledAt <= 0L) {
            return CanonicalSnoozeArmOutcome.WitnessRejected(request.alarmId, "INVALID_ORIGINAL_OCCURRENCE")
        }
        if (request.expectedAlarmGeneration <= 0 || request.expectedSessionRevision < 0) {
            return CanonicalSnoozeArmOutcome.WitnessRejected(request.alarmId, "INVALID_GENERATION_OR_REVISION")
        }
        if (request.nowMs <= 0L || request.snoozeAtMillis <= request.nowMs) {
            return CanonicalSnoozeArmOutcome.WitnessRejected(request.alarmId, "INVALID_SNOOZE_TRIGGER_TIME")
        }
        if (request.snoozeIssueToken == request.sessionId || request.snoozeIssueToken == request.sessionAdmissionKey) {
            return CanonicalSnoozeArmOutcome.WitnessRejected(request.alarmId, "SNOOZE_TOKEN_CONFLATED_WITH_SESSION_IDENTITY")
        }
        if (!isValidDormantMainV2IssueToken(request.snoozeIssueToken) ||
            !verifyMainV2UriParity(request.alarmId, request.snoozeIssueToken)
        ) {
            return CanonicalSnoozeArmOutcome.WitnessRejected(request.alarmId, "INVALID_SNOOZE_ISSUE_TOKEN")
        }
        if (!canScheduleExactAlarms()) {
            return CanonicalSnoozeArmOutcome.PermissionBlocked(request.alarmId, "SNOOZE_EXACT_PERMISSION_REVOKED")
        }

        return withSchedulerRecoveryGate(
            onBlocked = { CanonicalSnoozeArmOutcome.WitnessRejected(request.alarmId, "RESTORE_PREPARED_FENCE") }
        ) {
            withMainSlotLock(request.alarmId) {
                val issuedDao = repository.issuedOccurrenceDao()
                val durableDao = repository.durableOperationIntentDao()
                val sessionDao = repository.database.alarmSessionDao()
                val snoozeFireId = AlarmIncidentEvent.fireIdFor(request.alarmId, request.snoozeAtMillis)

                val witnessResult: Pair<Long, String>? = try {
                    repository.database.withTransaction {
                        val dbAlarm = repository.getById(request.alarmId)
                            ?: throw IllegalStateException("MISSING_ALARM")
                        if (dbAlarm.isQuickAlarm || !dbAlarm.isEnabled) {
                            throw IllegalStateException("ALARM_DISABLED_OR_QUICK")
                        }
                        if (dbAlarm.generation != request.expectedAlarmGeneration) {
                            throw IllegalStateException("ALARM_GENERATION_MISMATCH")
                        }
                        val dbSession = sessionDao.getSessionById(request.sessionId)
                            ?: throw IllegalStateException("MISSING_CANONICAL_SESSION")
                        if (dbSession.alarmId != request.alarmId ||
                            dbSession.admissionKey != request.sessionAdmissionKey ||
                            dbSession.generation != request.expectedAlarmGeneration ||
                            dbSession.revision != request.expectedSessionRevision ||
                            dbSession.fireId != request.originalFireId ||
                            dbSession.canonicalBaseTriggerMs != request.originalScheduledAt ||
                            (dbSession.sessionState != com.sysadmindoc.alarmclock.domain.session.AlarmSessionState.FIRING.name &&
                             dbSession.sessionState != com.sysadmindoc.alarmclock.domain.session.AlarmSessionState.SNOOZED.name)
                        ) {
                            throw IllegalStateException("CANONICAL_SESSION_WITNESS_MISMATCH")
                        }

                        val restoreEpoch = repository.database.scheduleAuthorityDao()
                            .getMetaById(1)?.restoreEpoch?.takeIf { it > 0L } ?: 0L

                        val existingOcc = issuedDao.getOccurrence(request.snoozeIssueToken)
                        val existingIntent = durableDao.getIntentByToken(request.snoozeIssueToken)
                        if (existingOcc != null || existingIntent != null) {
                            val otherUnresolved = durableDao.getUnresolvedIntentsByAlarmId(request.alarmId)
                                .any { it.operationToken != request.snoozeIssueToken }
                            val matchesIdempotentPrepared = !otherUnresolved &&
                                existingOcc != null &&
                                existingIntent != null &&
                                (existingOcc.status == com.sysadmindoc.alarmclock.data.local.entity.IssuedOccurrence.STATUS_PREPARED ||
                                 existingOcc.status == com.sysadmindoc.alarmclock.data.local.entity.IssuedOccurrence.STATUS_ISSUED) &&
                                existingOcc.outcome == com.sysadmindoc.alarmclock.data.local.entity.IssuedOccurrence.OUTCOME_PENDING &&
                                existingOcc.activatedAt == null &&
                                existingOcc.alarmId == request.alarmId &&
                                existingOcc.scheduledAt == request.snoozeAtMillis &&
                                existingOcc.fireId == snoozeFireId &&
                                existingOcc.baseTriggerTime == request.originalScheduledAt &&
                                existingOcc.alarmGeneration == request.expectedAlarmGeneration &&
                                existingIntent.operationKind == "SNOOZE" &&
                                (existingIntent.phase == com.sysadmindoc.alarmclock.data.local.entity.DurableOperationIntent.PHASE_PENDING ||
                                 existingIntent.phase == com.sysadmindoc.alarmclock.data.local.entity.DurableOperationIntent.PHASE_COMPLETED) &&
                                existingIntent.alarmId == request.alarmId &&
                                existingIntent.incarnationId == request.sessionId &&
                                existingIntent.expectedOwnerToken == request.sessionAdmissionKey &&
                                existingIntent.expectedScheduleRevision == request.expectedSessionRevision.toLong() &&
                                existingIntent.originalFireId == request.originalFireId &&
                                existingIntent.originalScheduledAt == request.originalScheduledAt &&
                                existingIntent.candidateSnoozeAt == request.snoozeAtMillis
                            if (!matchesIdempotentPrepared) {
                                throw IllegalStateException("EXISTING_SNOOZE_TOKEN_CONFLICT_OR_MISMATCH")
                            }
                            restoreEpoch to (existingOcc.authorityInstanceToken ?: request.sessionAdmissionKey)
                        } else {
                            val unresolved = durableDao.getUnresolvedIntentsByAlarmId(request.alarmId)
                            if (unresolved.isNotEmpty()) {
                                throw IllegalStateException("UNRESOLVED_DURABLE_INTENT_EXISTS")
                            }
                            var slot = issuedDao.getSlot(request.alarmId)
                            if (slot == null) {
                                issuedDao.insertSlotInitial(
                                    com.sysadmindoc.alarmclock.data.local.entity.IssueSlot(
                                        alarmId = request.alarmId,
                                        currentIssueToken = null,
                                        generationId = 1L
                                    )
                                )
                                slot = issuedDao.getSlot(request.alarmId)
                                    ?: throw IllegalStateException("ISSUE_SLOT_INIT_FAILED")
                            }
                            if (slot.generationId >= Long.MAX_VALUE - 100L) {
                                throw IllegalStateException("SLOT_GENERATION_OVERFLOW")
                            }
                            val nextSlotGenId = slot.generationId + 1L
                            val occurrence = com.sysadmindoc.alarmclock.data.local.entity.IssuedOccurrence(
                                issueToken = request.snoozeIssueToken,
                                alarmId = request.alarmId,
                                scheduledAt = request.snoozeAtMillis,
                                fireId = snoozeFireId,
                                generationId = nextSlotGenId,
                                status = com.sysadmindoc.alarmclock.data.local.entity.IssuedOccurrence.STATUS_PREPARED,
                                activatedAt = null,
                                outcome = com.sysadmindoc.alarmclock.data.local.entity.IssuedOccurrence.OUTCOME_PENDING,
                                createdAt = request.nowMs,
                                updatedAt = request.nowMs,
                                baseTriggerTime = request.originalScheduledAt,
                                alarmGeneration = request.expectedAlarmGeneration,
                                authorityInstanceToken = request.sessionAdmissionKey,
                                restoreEpoch = restoreEpoch,
                                scheduleRevision = request.expectedSessionRevision.toLong(),
                                definitionRevision = 0L
                            )
                            if (issuedDao.insertOccurrence(occurrence) <= 0L) {
                                throw IllegalStateException("INSERT_SNOOZE_OCCURRENCE_FAILED")
                            }
                            if (issuedDao.casIncrementSlotGeneration(
                                    alarmId = request.alarmId,
                                    expectedGenId = slot.generationId,
                                    expectedToken = slot.currentIssueToken,
                                    newToken = slot.currentIssueToken
                                ) != 1
                            ) {
                                throw IllegalStateException("SLOT_GENERATION_CAS_FAILED")
                            }
                            val intentWitness = com.sysadmindoc.alarmclock.data.local.entity.DurableOperationIntent(
                                operationToken = request.snoozeIssueToken,
                                alarmId = request.alarmId,
                                operationEpoch = request.nowMs,
                                incarnationId = request.sessionId,
                                operationKind = "SNOOZE",
                                expectedOwnerToken = request.sessionAdmissionKey,
                                expectedScheduleRevision = request.expectedSessionRevision.toLong(),
                                expectedRestoreEpoch = restoreEpoch.takeIf { it > 0L },
                                phase = com.sysadmindoc.alarmclock.data.local.entity.DurableOperationIntent.PHASE_PENDING,
                                intentRevision = 1L,
                                originalFireId = request.originalFireId,
                                originalScheduledAt = request.originalScheduledAt,
                                candidateSnoozeAt = request.snoozeAtMillis
                            )
                            durableDao.insertValidatedIntent(intentWitness)
                            issuedDao.getOccurrence(request.snoozeIssueToken)
                                ?: throw IllegalStateException("READBACK_OCCURRENCE_FAILED")
                            durableDao.getIntentByToken(request.snoozeIssueToken)
                                ?: throw IllegalStateException("READBACK_INTENT_FAILED")
                            restoreEpoch to request.sessionAdmissionKey
                        }
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    return@withMainSlotLock CanonicalSnoozeArmOutcome.WitnessRejected(
                        alarmId = request.alarmId,
                        reason = e.message ?: e.javaClass.simpleName
                    )
                }

                if (witnessResult == null) {
                    return@withMainSlotLock CanonicalSnoozeArmOutcome.WitnessRejected(
                        alarmId = request.alarmId,
                        reason = "WITNESS_CREATION_FAILED"
                    )
                }
                val (restoreEpoch, instanceToken) = witnessResult

                onPreOsRegistrationBarrier?.invoke(request.snoozeIssueToken)

                val identitySafety = evaluateCanonicalSnoozeSafety(
                    alarmId = request.alarmId,
                    snoozeIssueToken = request.snoozeIssueToken,
                    scheduledTriggerMillis = request.snoozeAtMillis,
                    expectedGeneration = request.expectedAlarmGeneration,
                    expectedRevision = request.expectedSessionRevision,
                    instanceToken = instanceToken,
                    restoreEpoch = restoreEpoch
                )
                if (identitySafety !is CrossIdentitySafety.ExactCandidate) {
                    markSnoozeWitnessAborted(
                        issuedDao = issuedDao,
                        durableDao = durableDao,
                        issueToken = request.snoozeIssueToken,
                        targetOccStatus = com.sysadmindoc.alarmclock.data.local.entity.IssuedOccurrence.STATUS_REVOKED
                    )
                    return@withMainSlotLock CanonicalSnoozeArmOutcome.WitnessRejected(
                        alarmId = request.alarmId,
                        reason = "IDENTITY_NOT_EXACT_CANDIDATE"
                    )
                }

                val postBarrierAlarm = repository.getById(request.alarmId)
                val postBarrierSession = sessionDao.getSessionById(request.sessionId)
                if (postBarrierAlarm == null ||
                    !postBarrierAlarm.isEnabled ||
                    postBarrierAlarm.generation != request.expectedAlarmGeneration ||
                    postBarrierSession == null ||
                    (postBarrierSession.sessionState != com.sysadmindoc.alarmclock.domain.session.AlarmSessionState.FIRING.name &&
                     postBarrierSession.sessionState != com.sysadmindoc.alarmclock.domain.session.AlarmSessionState.SNOOZED.name)
                ) {
                    markSnoozeWitnessAborted(
                        issuedDao = issuedDao,
                        durableDao = durableDao,
                        issueToken = request.snoozeIssueToken,
                        targetOccStatus = com.sysadmindoc.alarmclock.data.local.entity.IssuedOccurrence.STATUS_REVOKED
                    )
                    return@withMainSlotLock CanonicalSnoozeArmOutcome.WitnessRejected(
                        alarmId = request.alarmId,
                        reason = "STATE_DRIFT_BEFORE_OS_REGISTRATION"
                    )
                }

                val pendingIntent = createTokenizedPendingIntent(
                    alarmId = request.alarmId,
                    triggerTime = request.snoozeAtMillis,
                    fireId = snoozeFireId,
                    issueToken = request.snoozeIssueToken,
                    restoreEpoch = restoreEpoch,
                    expectedGeneration = request.expectedAlarmGeneration
                )
                val currentOccBeforeOsReg = issuedDao.getOccurrence(request.snoozeIssueToken)
                val effectiveIssuedCasOverride = testIssuedCasOverride ?: testCanonicalSnoozeIssuedCasOverride
                val effectiveOsCancelException = testOsCancelException ?: testCanonicalSnoozeOsCancelException
                val isExactRearmFaultInjection =
                    effectiveIssuedCasOverride == null &&
                        currentOccBeforeOsReg?.status == com.sysadmindoc.alarmclock.data.local.entity.IssuedOccurrence.STATUS_ISSUED
                val showAlarmClockIcon = preferencesManager.getCachedSettings().showAlarmClockIcon
                var registrationError: Throwable? = null
                val osRegistered = try {
                    if (isExactRearmFaultInjection) {
                        effectiveOsCancelException?.invoke()?.let { throw it }
                    }
                    if (showAlarmClockIcon) {
                        alarmManager.setAlarmClock(
                            AlarmManager.AlarmClockInfo(request.snoozeAtMillis, createShowIntent(request.alarmId)),
                            pendingIntent
                        )
                    } else {
                        alarmManager.setExactAndAllowWhileIdle(
                            AlarmManager.RTC_WAKEUP,
                            request.snoozeAtMillis,
                            pendingIntent
                        )
                    }
                    true
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    registrationError = e
                    false
                }

                if (!osRegistered) {
                    markSnoozeWitnessAborted(
                        issuedDao = issuedDao,
                        durableDao = durableDao,
                        issueToken = request.snoozeIssueToken,
                        targetOccStatus = com.sysadmindoc.alarmclock.data.local.entity.IssuedOccurrence.STATUS_SET_FAILED
                    )
                    return@withMainSlotLock if (registrationError is SecurityException) {
                        CanonicalSnoozeArmOutcome.PermissionBlocked(
                            alarmId = request.alarmId,
                            reason = "EXACT_ALARM_PERMISSION_REVOKED"
                        )
                    } else {
                        CanonicalSnoozeArmOutcome.OsRegistrationFailed(
                            alarmId = request.alarmId,
                            snoozeIssueToken = request.snoozeIssueToken,
                            cause = registrationError
                        )
                    }
                }

                val currentOcc = issuedDao.getOccurrence(request.snoozeIssueToken)
                val issuedRows = if (currentOcc?.status == com.sysadmindoc.alarmclock.data.local.entity.IssuedOccurrence.STATUS_ISSUED) {
                    1
                } else {
                    effectiveIssuedCasOverride?.invoke()
                        ?: issuedDao.casUpdateOccurrenceStatus(
                            issueToken = request.snoozeIssueToken,
                            expectedStatus = com.sysadmindoc.alarmclock.data.local.entity.IssuedOccurrence.STATUS_PREPARED,
                            newStatus = com.sysadmindoc.alarmclock.data.local.entity.IssuedOccurrence.STATUS_ISSUED,
                            updatedAt = System.currentTimeMillis()
                        )
                }
                if (issuedRows != 1) {
                    return@withMainSlotLock when (
                        val cancelOutcome = cancelCanonicalSnoozeTokenizedLocked(
                            alarmId = request.alarmId,
                            snoozeIssueToken = request.snoozeIssueToken,
                            expectedAlarmGeneration = request.expectedAlarmGeneration,
                            expectedSessionRevision = request.expectedSessionRevision,
                            expectedScheduledAt = request.snoozeAtMillis,
                            targetIntentPhaseOnCancel = com.sysadmindoc.alarmclock.data.local.entity.DurableOperationIntent.PHASE_ABORTED,
                            testOsCancelException = effectiveOsCancelException,
                            testDbRevokeException = testCanonicalSnoozeDbRevokeException
                        )
                    ) {
                        is CanonicalSnoozeCancelOutcome.CancelledAndRevoked ->
                            CanonicalSnoozeArmOutcome.CompensationCancelled(
                                alarmId = request.alarmId,
                                snoozeIssueToken = request.snoozeIssueToken,
                                reason = "FAILED_TRANSITION_PREPARED_TO_ISSUED_COMPENSATED"
                            )

                        is CanonicalSnoozeCancelOutcome.NoExistingRegistration ->
                            CanonicalSnoozeArmOutcome.CompensationCancelled(
                                alarmId = request.alarmId,
                                snoozeIssueToken = request.snoozeIssueToken,
                                reason = "FAILED_TRANSITION_PREPARED_TO_ISSUED_NO_EXISTING_REGISTRATION"
                            )

                        is CanonicalSnoozeCancelOutcome.OsCancelUncertain ->
                            CanonicalSnoozeArmOutcome.CompensationUncertain(
                                alarmId = request.alarmId,
                                snoozeIssueToken = request.snoozeIssueToken,
                                reason = "OS_CANCEL_UNCERTAIN_AFTER_ISSUED_CAS_FAILURE",
                                cause = cancelOutcome.cause
                            )

                        is CanonicalSnoozeCancelOutcome.DbRevokeFailed ->
                            CanonicalSnoozeArmOutcome.CompensationUncertain(
                                alarmId = request.alarmId,
                                snoozeIssueToken = request.snoozeIssueToken,
                                reason = "DB_REVOKE_FAILED_AFTER_ISSUED_CAS_FAILURE",
                                cause = cancelOutcome.cause
                            )

                        is CanonicalSnoozeCancelOutcome.Rejected ->
                            CanonicalSnoozeArmOutcome.CompensationUncertain(
                                alarmId = request.alarmId,
                                snoozeIssueToken = request.snoozeIssueToken,
                                reason = "COMPENSATION_CANCEL_REJECTED:${cancelOutcome.reason}"
                            )

                        is CanonicalSnoozeCancelOutcome.BridgeInactive ->
                            CanonicalSnoozeArmOutcome.CompensationUncertain(
                                alarmId = request.alarmId,
                                snoozeIssueToken = request.snoozeIssueToken,
                                reason = "COMPENSATION_CANCEL_BRIDGE_INACTIVE"
                            )
                    }
                }

                CanonicalSnoozeArmOutcome.Armed(
                    alarmId = request.alarmId,
                    snoozeAtMillis = request.snoozeAtMillis,
                    snoozeIssueToken = request.snoozeIssueToken,
                    fireId = snoozeFireId,
                    restoreEpoch = restoreEpoch,
                    expectedGeneration = request.expectedAlarmGeneration,
                    identitySafety = identitySafety
                )
            }
        }
    }

    private suspend fun markSnoozeWitnessAborted(
        issuedDao: com.sysadmindoc.alarmclock.data.local.IssuedOccurrenceDao,
        durableDao: com.sysadmindoc.alarmclock.data.local.DurableOperationIntentDao,
        issueToken: String,
        targetOccStatus: String
    ) {
        try {
            repository.database.withTransaction {
                issuedDao.casUpdateOccurrenceStatus(
                    issueToken = issueToken,
                    expectedStatus = com.sysadmindoc.alarmclock.data.local.entity.IssuedOccurrence.STATUS_PREPARED,
                    newStatus = targetOccStatus,
                    updatedAt = System.currentTimeMillis()
                )
                val currentIntent = durableDao.getIntentByToken(issueToken)
                if (currentIntent != null &&
                    com.sysadmindoc.alarmclock.data.local.entity.DurableOperationIntent.isUnresolvedPhase(currentIntent.phase)
                ) {
                    durableDao.updateIntentPhase(
                        issueToken,
                        com.sysadmindoc.alarmclock.data.local.entity.DurableOperationIntent.PHASE_ABORTED
                    )
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Throwable) {
            // Pre-OS failure cleanup best-effort; caller still returns non-Armed outcome.
        }
    }

    /**
     * Cancels ONLY the targeted Canonical Snooze tokenized PendingIntent (never touches Legacy V1
     * `data = null` PendingIntents or sibling snooze tokens). Preserves undetermined DB state if
     * OS cancellation fails and fails closed when persisted authority provenance is absent or mismatched.
     */
    internal suspend fun cancelCanonicalSnoozeTokenized(
        bridgeAuthority: SessionRuntimeBridgeAuthority,
        alarmId: Long,
        snoozeIssueToken: String,
        expectedAlarmGeneration: Int,
        expectedSessionRevision: Int,
        expectedScheduledAt: Long,
        targetIntentPhaseOnCancel: String = com.sysadmindoc.alarmclock.data.local.entity.DurableOperationIntent.PHASE_ABORTED,
        testOsCancelException: (() -> Throwable?)? = null,
        testDbRevokeException: (() -> Throwable?)? = null
    ): CanonicalSnoozeCancelOutcome {
        if (!bridgeAuthority.isBridgeActive()) {
            return CanonicalSnoozeCancelOutcome.BridgeInactive
        }
        if (alarmId <= 0L ||
            snoozeIssueToken.isBlank() ||
            expectedAlarmGeneration <= 0 ||
            expectedSessionRevision < 0 ||
            expectedScheduledAt <= 0L ||
            !isValidDormantMainV2IssueToken(snoozeIssueToken) ||
            !verifyMainV2UriParity(alarmId, snoozeIssueToken) ||
            targetIntentPhaseOnCancel !in setOf(
                com.sysadmindoc.alarmclock.data.local.entity.DurableOperationIntent.PHASE_ABORTED,
                com.sysadmindoc.alarmclock.data.local.entity.DurableOperationIntent.PHASE_COMPLETED
            )
        ) {
            return CanonicalSnoozeCancelOutcome.Rejected(alarmId, snoozeIssueToken, "INVALID_CANCEL_TARGET_ARGUMENTS")
        }

        return withSchedulerRecoveryGate(
            onBlocked = { CanonicalSnoozeCancelOutcome.Rejected(alarmId, snoozeIssueToken, "RESTORE_PREPARED_FENCE") }
        ) {
            withMainSlotLock(alarmId) {
                cancelCanonicalSnoozeTokenizedLocked(
                    alarmId = alarmId,
                    snoozeIssueToken = snoozeIssueToken,
                    expectedAlarmGeneration = expectedAlarmGeneration,
                    expectedSessionRevision = expectedSessionRevision,
                    expectedScheduledAt = expectedScheduledAt,
                    targetIntentPhaseOnCancel = targetIntentPhaseOnCancel,
                    testOsCancelException = testOsCancelException ?: testCanonicalSnoozeOsCancelException,
                    testDbRevokeException = testDbRevokeException ?: testCanonicalSnoozeDbRevokeException
                )
            }
        }
    }

    private suspend fun cancelCanonicalSnoozeTokenizedLocked(
        alarmId: Long,
        snoozeIssueToken: String,
        expectedAlarmGeneration: Int,
        expectedSessionRevision: Int,
        expectedScheduledAt: Long,
        targetIntentPhaseOnCancel: String,
        testOsCancelException: (() -> Throwable?)? = null,
        testDbRevokeException: (() -> Throwable?)? = null
    ): CanonicalSnoozeCancelOutcome {
        val issuedDao = repository.issuedOccurrenceDao()
        val durableDao = repository.durableOperationIntentDao()

        val occurrence = issuedDao.getOccurrence(snoozeIssueToken)
            ?: return CanonicalSnoozeCancelOutcome.Rejected(
                alarmId,
                snoozeIssueToken,
                "SNOOZE_OCCURRENCE_NOT_FOUND"
            )
        if (occurrence.alarmId != alarmId || occurrence.scheduledAt != expectedScheduledAt) {
            return CanonicalSnoozeCancelOutcome.Rejected(
                alarmId,
                snoozeIssueToken,
                "SNOOZE_OCCURRENCE_TARGET_MISMATCH"
            )
        }
        if (occurrence.alarmGeneration <= 0 || occurrence.alarmGeneration != expectedAlarmGeneration) {
            return CanonicalSnoozeCancelOutcome.Rejected(
                alarmId,
                snoozeIssueToken,
                "SNOOZE_OCCURRENCE_GENERATION_MISMATCH"
            )
        }
        if (occurrence.scheduleRevision > 0L && occurrence.scheduleRevision != expectedSessionRevision.toLong()) {
            return CanonicalSnoozeCancelOutcome.Rejected(
                alarmId,
                snoozeIssueToken,
                "SNOOZE_OCCURRENCE_REVISION_MISMATCH"
            )
        }

        val intent = durableDao.getIntentByToken(snoozeIssueToken)
        if (intent != null &&
            (intent.alarmId != alarmId ||
                intent.operationKind != "SNOOZE" ||
                intent.candidateSnoozeAt == null ||
                intent.candidateSnoozeAt != expectedScheduledAt ||
                (intent.expectedScheduleRevision != null &&
                    intent.expectedScheduleRevision != expectedSessionRevision.toLong()) ||
                (intent.expectedRestoreEpoch != null &&
                    intent.expectedRestoreEpoch != occurrence.restoreEpoch))
        ) {
            return CanonicalSnoozeCancelOutcome.Rejected(
                alarmId,
                snoozeIssueToken,
                "SNOOZE_DURABLE_INTENT_MISMATCH"
            )
        }

        val occAuthorityToken = occurrence.authorityInstanceToken?.takeIf { it.isNotBlank() }
        val intentOwnerToken = intent?.expectedOwnerToken?.takeIf { it.isNotBlank() }
        if (occAuthorityToken != null && intentOwnerToken != null && occAuthorityToken != intentOwnerToken) {
            return CanonicalSnoozeCancelOutcome.Rejected(
                alarmId,
                snoozeIssueToken,
                "SNOOZE_AUTHORITY_PROVENANCE_MISMATCH"
            )
        }
        val instanceToken: String? = occAuthorityToken ?: intentOwnerToken
        if (instanceToken.isNullOrBlank()) {
            return CanonicalSnoozeCancelOutcome.Rejected(
                alarmId,
                snoozeIssueToken,
                "MISSING_AUTHORITY_PROVENANCE"
            )
        }

        val safety = evaluateCanonicalSnoozeSafety(
            alarmId = alarmId,
            snoozeIssueToken = snoozeIssueToken,
            scheduledTriggerMillis = expectedScheduledAt,
            expectedGeneration = expectedAlarmGeneration,
            expectedRevision = expectedSessionRevision,
            instanceToken = instanceToken,
            restoreEpoch = occurrence.restoreEpoch
        )
        if (safety !is CrossIdentitySafety.ExactCandidate) {
            return CanonicalSnoozeCancelOutcome.Rejected(
                alarmId,
                snoozeIssueToken,
                "IDENTITY_NOT_EXACT_CANDIDATE"
            )
        }

        val pendingIntent = lookupTokenizedPendingIntentForCancel(alarmId, snoozeIssueToken)
        val osCancelError = try {
            testOsCancelException?.invoke()?.let { throw it }
            if (pendingIntent != null) {
                alarmManager.cancel(pendingIntent)
                pendingIntent.cancel()
            }
            null
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            e
        }

        if (osCancelError != null) {
            // Fail-closed: preserve undetermined recoverable DB witness on OS cancel failure
            return CanonicalSnoozeCancelOutcome.OsCancelUncertain(
                alarmId = alarmId,
                snoozeIssueToken = snoozeIssueToken,
                cause = osCancelError
            )
        }

        val isActiveOcc = occurrence.status in setOf(
            com.sysadmindoc.alarmclock.data.local.entity.IssuedOccurrence.STATUS_PREPARED,
            com.sysadmindoc.alarmclock.data.local.entity.IssuedOccurrence.STATUS_ISSUED,
            com.sysadmindoc.alarmclock.data.local.entity.IssuedOccurrence.STATUS_ADMITTED
        )
        if (!isActiveOcc && pendingIntent == null) {
            return CanonicalSnoozeCancelOutcome.NoExistingRegistration(
                alarmId = alarmId,
                snoozeIssueToken = snoozeIssueToken
            )
        }

        val dbRevokeError = try {
            repository.database.withTransaction {
                testDbRevokeException?.invoke()?.let { throw it }
                if (isActiveOcc) {
                    val revRows = issuedDao.casUpdateOccurrenceStatus(
                        issueToken = snoozeIssueToken,
                        expectedStatus = occurrence.status,
                        newStatus = com.sysadmindoc.alarmclock.data.local.entity.IssuedOccurrence.STATUS_REVOKED,
                        updatedAt = System.currentTimeMillis()
                    )
                    if (revRows != 1) {
                        throw IllegalStateException("SNOOZE_OCCURRENCE_REVOKE_CAS_FAILED")
                    }
                }
                val currentIntent = durableDao.getIntentByToken(snoozeIssueToken)
                if (currentIntent != null &&
                    com.sysadmindoc.alarmclock.data.local.entity.DurableOperationIntent.isUnresolvedPhase(currentIntent.phase)
                ) {
                    val intentRows = durableDao.updateIntentPhase(snoozeIssueToken, targetIntentPhaseOnCancel)
                    if (intentRows != 1) {
                        throw IllegalStateException("SNOOZE_INTENT_PHASE_UPDATE_FAILED")
                    }
                }
            }
            null
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            e
        }

        if (dbRevokeError != null) {
            return CanonicalSnoozeCancelOutcome.DbRevokeFailed(
                alarmId = alarmId,
                snoozeIssueToken = snoozeIssueToken,
                cause = dbRevokeError
            )
        }

        return CanonicalSnoozeCancelOutcome.CancelledAndRevoked(
            alarmId = alarmId,
            snoozeIssueToken = snoozeIssueToken
        )
    }

    private data class CanonicalSnoozeWitnessAssessment(
        val alarmId: Long,
        val classification: CanonicalSnoozeRecoveryClass,
        val reason: String? = null,
        val expectedAlarmGeneration: Int = 0,
        val expectedSessionRevision: Int = 0,
        val expectedScheduledAt: Long = 0L,
        val targetIntentPhaseOnCancel: String = com.sysadmindoc.alarmclock.data.local.entity.DurableOperationIntent.PHASE_ABORTED
    )

    /**
     * Read-only classification of a single Canonical Snooze witness (KNO-162 R3-P5-C1).
     * Never mutates DB or OS state; fails closed as R06 on any provenance/generation/restoreEpoch mismatch.
     */
    internal suspend fun classifyCanonicalSnoozeWitness(
        bridgeAuthority: SessionRuntimeBridgeAuthority,
        snoozeIssueToken: String
    ): CanonicalSnoozeRecoveryClass? {
        if (!bridgeAuthority.isBridgeActive()) return null
        val issuedDao = repository.issuedOccurrenceDao()
        val durableDao = repository.durableOperationIntentDao()
        val hintAlarmId = issuedDao.getOccurrence(snoozeIssueToken)?.alarmId
            ?: durableDao.getIntentByToken(snoozeIssueToken)?.alarmId
            ?: -1L
        return if (hintAlarmId > 0L) {
            withMainSlotLock(hintAlarmId) {
                assessCanonicalSnoozeWitnessLocked(snoozeIssueToken).classification
            }
        } else {
            assessCanonicalSnoozeWitnessLocked(snoozeIssueToken).classification
        }
    }

    /**
     * Canonical Snooze Witness Recovery (KNO-162 R3-P5-C1).
     *
     * Gated on `bridgeAuthority.isBridgeActive()` (Production OFF), `withSchedulerRecoveryGate`
     * (Restore PHASE_PREPARED fence), and per-alarm `withMainSlotLock(alarmId)`.
     * Discovers candidate tokens from the union of `DurableOperationIntent(SNOOZE)` and active
     * `IssuedOccurrence`, classifies each into R01..R06, retains valid R03 snoozes, skips R05
     * idempotently, fails closed on R06 with zero OS cancel, and executes exact-token cleanup
     * for R01/R02/R04 without disturbing Legacy V1 Normal alarms or sibling tokens.
     */
    internal suspend fun recoverCanonicalSnoozeWitnesses(
        bridgeAuthority: SessionRuntimeBridgeAuthority,
        alarmIdFilter: Long? = null,
        targetTokenFilter: String? = null,
        testOsCancelException: (() -> Throwable?)? = null,
        testDbRevokeException: (() -> Throwable?)? = null,
        testOsPiLookupException: (() -> Throwable?)? = null
    ): CanonicalSnoozeRecoverySweepOutcome {
        if (!bridgeAuthority.isBridgeActive()) {
            return CanonicalSnoozeRecoverySweepOutcome.BridgeInactive
        }

        return withSchedulerRecoveryGate(
            onBlocked = { CanonicalSnoozeRecoverySweepOutcome.BlockedByRestoreFence("RESTORE_PREPARED_FENCE") }
        ) {
            val issuedDao = repository.issuedOccurrenceDao()
            val durableDao = repository.durableOperationIntentDao()

            val candidateAlarmHintByToken = linkedMapOf<String, Long>()
            durableDao.getSnoozeIntents().forEach { intent ->
                if ((alarmIdFilter == null || intent.alarmId == alarmIdFilter) &&
                    (targetTokenFilter == null || intent.operationToken == targetTokenFilter)
                ) {
                    candidateAlarmHintByToken.putIfAbsent(intent.operationToken, intent.alarmId)
                }
            }
            issuedDao.getActiveCanonicalSnoozeCandidateOccurrences().forEach { occ ->
                if ((alarmIdFilter == null || occ.alarmId == alarmIdFilter) &&
                    (targetTokenFilter == null || occ.issueToken == targetTokenFilter)
                ) {
                    candidateAlarmHintByToken.putIfAbsent(occ.issueToken, occ.alarmId)
                }
            }
            if (targetTokenFilter != null && !candidateAlarmHintByToken.containsKey(targetTokenFilter)) {
                candidateAlarmHintByToken[targetTokenFilter] = alarmIdFilter ?: -1L
            }

            val results = mutableListOf<CanonicalSnoozeRecoveryItemResult>()
            val effectiveOsCancelEx = testOsCancelException ?: testCanonicalSnoozeOsCancelException
            val effectiveDbRevokeEx = testDbRevokeException ?: testCanonicalSnoozeDbRevokeException
            val effectiveOsPiLookupEx = testOsPiLookupException ?: testCanonicalSnoozePiLookupException

            for ((token, hintAlarmId) in candidateAlarmHintByToken) {
                val item = if (hintAlarmId > 0L) {
                    withMainSlotLock(hintAlarmId) {
                        testOnCanonicalSnoozeSlotLockAcquired?.invoke(hintAlarmId)
                        recoverSingleCanonicalSnoozeWitnessLocked(
                            snoozeIssueToken = token,
                            testOsCancelException = effectiveOsCancelEx,
                            testDbRevokeException = effectiveDbRevokeEx,
                            testOsPiLookupException = effectiveOsPiLookupEx
                        )
                    }
                } else {
                    recoverSingleCanonicalSnoozeWitnessLocked(
                        snoozeIssueToken = token,
                        testOsCancelException = effectiveOsCancelEx,
                        testDbRevokeException = effectiveDbRevokeEx,
                        testOsPiLookupException = effectiveOsPiLookupEx
                    )
                }
                results.add(item)
            }
            CanonicalSnoozeRecoverySweepOutcome.Completed(results)
        }
    }

    private suspend fun recoverSingleCanonicalSnoozeWitnessLocked(
        snoozeIssueToken: String,
        testOsCancelException: (() -> Throwable?)?,
        testDbRevokeException: (() -> Throwable?)?,
        testOsPiLookupException: (() -> Throwable?)?
    ): CanonicalSnoozeRecoveryItemResult {
        val assessment = assessCanonicalSnoozeWitnessLocked(snoozeIssueToken)
        return when (assessment.classification) {
            CanonicalSnoozeRecoveryClass.R03_VALID_SNOOZED_RETAINED -> {
                val (resolvedAction, resolvedReason) = try {
                    testOsPiLookupException?.invoke()?.let { throw it }
                    val existingPi = lookupTokenizedPendingIntentForCancel(assessment.alarmId, snoozeIssueToken)
                    if (existingPi != null) {
                        CanonicalSnoozeRecoveryAction.RETAINED_VALID_SNOOZE to assessment.reason
                    } else {
                        CanonicalSnoozeRecoveryAction.OS_REGISTRATION_MISSING to "R03_OS_SNOOZE_PI_MISSING"
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    CanonicalSnoozeRecoveryAction.OS_PRESENCE_UNKNOWN to
                        "R03_OS_SNOOZE_PI_LOOKUP_ERROR:${e.javaClass.simpleName}"
                }

                if (resolvedAction == CanonicalSnoozeRecoveryAction.OS_REGISTRATION_MISSING ||
                    resolvedAction == CanonicalSnoozeRecoveryAction.OS_PRESENCE_UNKNOWN
                ) {
                    val incidentStatus =
                        if (resolvedAction == CanonicalSnoozeRecoveryAction.OS_REGISTRATION_MISSING) {
                            AlarmIncidentEvent.STATUS_FAILED
                        } else {
                            AlarmIncidentEvent.STATUS_UNKNOWN
                        }
                    val incidentReason =
                        if (resolvedAction == CanonicalSnoozeRecoveryAction.OS_REGISTRATION_MISSING) {
                            "CANONICAL_SNOOZE_OS_REGISTRATION_MISSING"
                        } else {
                            "CANONICAL_SNOOZE_OS_PRESENCE_UNKNOWN"
                        }
                    try {
                        alarmIncidentRepository.record(
                            alarmId = assessment.alarmId,
                            fireId = AlarmIncidentEvent.fireIdFor(
                                assessment.alarmId,
                                assessment.expectedScheduledAt
                            ),
                            scheduledAt = assessment.expectedScheduledAt,
                            type = AlarmIncidentEvent.TYPE_SCHEDULE,
                            status = incidentStatus,
                            reasonCode = incidentReason,
                            source = "AlarmScheduler",
                            algorithmVersion = "CANONICAL_SNOOZE_RECOVERY_X1"
                        )
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                        // Diagnostic incident write is best-effort; classification remains authoritative.
                    }
                }

                CanonicalSnoozeRecoveryItemResult(
                    snoozeIssueToken = snoozeIssueToken,
                    alarmId = assessment.alarmId,
                    classification = assessment.classification,
                    action = resolvedAction,
                    reason = resolvedReason
                )
            }

            CanonicalSnoozeRecoveryClass.R05_ALREADY_CLEANED_UP -> CanonicalSnoozeRecoveryItemResult(
                snoozeIssueToken = snoozeIssueToken,
                alarmId = assessment.alarmId,
                classification = assessment.classification,
                action = CanonicalSnoozeRecoveryAction.NO_OP_ALREADY_CLEAN,
                reason = assessment.reason
            )

            CanonicalSnoozeRecoveryClass.R06_CORRUPT_OR_MISMATCHED_WITNESS -> CanonicalSnoozeRecoveryItemResult(
                snoozeIssueToken = snoozeIssueToken,
                alarmId = assessment.alarmId,
                classification = assessment.classification,
                action = CanonicalSnoozeRecoveryAction.FAILED_CLOSED_WITNESS_CORRUPT,
                reason = assessment.reason
            )

            CanonicalSnoozeRecoveryClass.R01_WINDOW_A_PREPARED_PENDING,
            CanonicalSnoozeRecoveryClass.R02_FIRING_ISSUED_PENDING,
            CanonicalSnoozeRecoveryClass.R04_TERMINAL_SESSION_LINGERING_TOKEN -> {
                if (kotlinx.coroutines.currentCoroutineContext()[com.sysadmindoc.alarmclock.domain.session.AuthoritativeSessionCasReconciler.DeferOsEffectsContext] != null) {
                    return CanonicalSnoozeRecoveryItemResult(
                        snoozeIssueToken = snoozeIssueToken,
                        alarmId = assessment.alarmId,
                        classification = assessment.classification,
                        action = CanonicalSnoozeRecoveryAction.OS_CANCEL_UNCERTAIN_PRESERVED,
                        reason = "DEFERRED_DE_CE_FAILED:${assessment.reason}"
                    )
                }
                val cancelOutcome = cancelCanonicalSnoozeTokenizedLocked(
                    alarmId = assessment.alarmId,
                    snoozeIssueToken = snoozeIssueToken,
                    expectedAlarmGeneration = assessment.expectedAlarmGeneration,
                    expectedSessionRevision = assessment.expectedSessionRevision,
                    expectedScheduledAt = assessment.expectedScheduledAt,
                    targetIntentPhaseOnCancel = assessment.targetIntentPhaseOnCancel,
                    testOsCancelException = testOsCancelException,
                    testDbRevokeException = testDbRevokeException
                )
                val action = when (cancelOutcome) {
                    is CanonicalSnoozeCancelOutcome.CancelledAndRevoked,
                    is CanonicalSnoozeCancelOutcome.NoExistingRegistration ->
                        CanonicalSnoozeRecoveryAction.COMPENSATED_AND_REVOKED

                    is CanonicalSnoozeCancelOutcome.OsCancelUncertain ->
                        CanonicalSnoozeRecoveryAction.OS_CANCEL_UNCERTAIN_PRESERVED

                    is CanonicalSnoozeCancelOutcome.DbRevokeFailed ->
                        CanonicalSnoozeRecoveryAction.DB_REVOKE_FAILED_PRESERVED

                    is CanonicalSnoozeCancelOutcome.Rejected,
                    is CanonicalSnoozeCancelOutcome.BridgeInactive ->
                        CanonicalSnoozeRecoveryAction.FAILED_CLOSED_WITNESS_CORRUPT
                }
                CanonicalSnoozeRecoveryItemResult(
                    snoozeIssueToken = snoozeIssueToken,
                    alarmId = assessment.alarmId,
                    classification = assessment.classification,
                    action = action,
                    reason = assessment.reason,
                    cancelOutcome = cancelOutcome
                )
            }
        }
    }

    private suspend fun assessCanonicalSnoozeWitnessLocked(
        snoozeIssueToken: String
    ): CanonicalSnoozeWitnessAssessment {
        testOnCanonicalSnoozeCandidateAssessed?.invoke(snoozeIssueToken)
        val issuedDao = repository.issuedOccurrenceDao()
        val durableDao = repository.durableOperationIntentDao()
        val sessionDao = repository.database.alarmSessionDao()

        val occ = issuedDao.getOccurrence(snoozeIssueToken)
        val intent = durableDao.getIntentByToken(snoozeIssueToken)
        val alarmId = occ?.alarmId ?: intent?.alarmId ?: -1L

        fun r06(reason: String) = CanonicalSnoozeWitnessAssessment(
            alarmId = alarmId,
            classification = CanonicalSnoozeRecoveryClass.R06_CORRUPT_OR_MISMATCHED_WITNESS,
            reason = reason
        )

        if (snoozeIssueToken.isBlank() || !isValidDormantMainV2IssueToken(snoozeIssueToken)) {
            return r06("INVALID_SNOOZE_ISSUE_TOKEN")
        }
        if (occ == null) return r06("MISSING_ISSUED_OCCURRENCE")
        if (intent == null) return r06("MISSING_SNOOZE_DURABLE_INTENT")
        if (occ.alarmId <= 0L || occ.alarmId != intent.alarmId) {
            return r06("SNOOZE_ALARM_ID_MISMATCH")
        }
        if (!verifyMainV2UriParity(occ.alarmId, snoozeIssueToken)) {
            return r06("MAIN_V2_URI_PARITY_FAILED")
        }
        if (intent.operationKind != "SNOOZE") {
            return r06("NON_SNOOZE_OPERATION_KIND")
        }
        if (occ.activatedAt != null) {
            return r06("UNEXPECTED_ACTIVATED_AT_ON_SNOOZE")
        }
        if (occ.scheduledAt <= 0L || intent.candidateSnoozeAt == null || intent.candidateSnoozeAt != occ.scheduledAt) {
            return r06("SNOOZE_SCHEDULED_AT_MISMATCH")
        }

        val session = sessionDao.getSessionById(intent.incarnationId)
            ?: return r06("MISSING_CANONICAL_SESSION")
        if (session.alarmId != occ.alarmId) {
            return r06("SESSION_ALARM_ID_MISMATCH")
        }
        if (snoozeIssueToken == session.sessionId || snoozeIssueToken == session.admissionKey) {
            return r06("SNOOZE_TOKEN_CONFLATED_WITH_SESSION_IDENTITY")
        }
        if (intent.originalFireId.isNullOrBlank() || intent.originalFireId != session.fireId) {
            return r06("ORIGINAL_FIRE_ID_MISMATCH")
        }
        if (intent.originalScheduledAt == null ||
            intent.originalScheduledAt <= 0L ||
            intent.originalScheduledAt != session.canonicalBaseTriggerMs
        ) {
            return r06("ORIGINAL_SCHEDULED_AT_MISMATCH")
        }

        val occAuth = occ.authorityInstanceToken?.takeIf { it.isNotBlank() }
        val intentAuth = intent.expectedOwnerToken?.takeIf { it.isNotBlank() }
        if (occAuth == null && intentAuth == null) {
            return r06("MISSING_AUTHORITY_PROVENANCE")
        }
        if (occAuth != null && intentAuth != null && occAuth != intentAuth) {
            return r06("AUTHORITY_PROVENANCE_MISMATCH")
        }
        val instanceToken = occAuth ?: intentAuth!!
        if (instanceToken != session.admissionKey) {
            return r06("AUTHORITY_SESSION_ADMISSION_MISMATCH")
        }

        val completedState = com.sysadmindoc.alarmclock.domain.session.AlarmSessionState.COMPLETED.name
        val isActiveOcc = occ.status in setOf(
            com.sysadmindoc.alarmclock.data.local.entity.IssuedOccurrence.STATUS_PREPARED,
            com.sysadmindoc.alarmclock.data.local.entity.IssuedOccurrence.STATUS_ISSUED,
            com.sysadmindoc.alarmclock.data.local.entity.IssuedOccurrence.STATUS_ADMITTED
        )
        val isSettledRevokedOcc = occ.status in setOf(
            com.sysadmindoc.alarmclock.data.local.entity.IssuedOccurrence.STATUS_REVOKED,
            com.sysadmindoc.alarmclock.data.local.entity.IssuedOccurrence.STATUS_SET_FAILED,
            com.sysadmindoc.alarmclock.data.local.entity.IssuedOccurrence.STATUS_SUPPRESSED
        )
        val isUnresolvedIntent = com.sysadmindoc.alarmclock.data.local.entity.DurableOperationIntent
            .isUnresolvedPhase(intent.phase)
        val isCompletedIntent = intent.phase ==
            com.sysadmindoc.alarmclock.data.local.entity.DurableOperationIntent.PHASE_COMPLETED

        val alarm = repository.getById(occ.alarmId)
        val canClassifyDeletedAlarmAsRetired = alarm == null &&
            session.sessionState == completedState &&
            isSettledRevokedOcc &&
            !isUnresolvedIntent
        if (alarm == null && !canClassifyDeletedAlarmAsRetired) {
            return r06("MISSING_ALARM")
        }
        if (alarm != null && !alarm.isEnabled && session.sessionState != completedState) {
            return r06("ALARM_DISABLED")
        }
        if (occ.alarmGeneration <= 0 ||
            session.generation != occ.alarmGeneration ||
            (alarm != null && (alarm.generation <= 0 || occ.alarmGeneration != alarm.generation))
        ) {
            return r06("GENERATION_MISMATCH")
        }
        if (occ.scheduleRevision > 0L && occ.scheduleRevision != session.revision.toLong()) {
            return r06("OCCURRENCE_REVISION_MISMATCH")
        }
        if (intent.expectedScheduleRevision != null && intent.expectedScheduleRevision != session.revision.toLong()) {
            return r06("INTENT_REVISION_MISMATCH")
        }

        val metaRestoreEpoch = repository.database.scheduleAuthorityDao()
            .getMetaById(1)?.restoreEpoch?.takeIf { it > 0L }
            ?: return r06("MISSING_META_RESTORE_EPOCH")
        if (occ.restoreEpoch <= 0L || occ.restoreEpoch != metaRestoreEpoch) {
            return r06("RESTORE_EPOCH_MISMATCH")
        }
        if (intent.expectedRestoreEpoch != null && intent.expectedRestoreEpoch != occ.restoreEpoch) {
            return r06("INTENT_RESTORE_EPOCH_MISMATCH")
        }

        val expectedGeneration = alarm?.generation ?: occ.alarmGeneration
        val safety = evaluateCanonicalSnoozeSafety(
            alarmId = occ.alarmId,
            snoozeIssueToken = snoozeIssueToken,
            scheduledTriggerMillis = occ.scheduledAt,
            expectedGeneration = expectedGeneration,
            expectedRevision = session.revision,
            instanceToken = instanceToken,
            restoreEpoch = occ.restoreEpoch
        )
        if (safety !is CrossIdentitySafety.ExactCandidate) {
            return r06("IDENTITY_NOT_EXACT_CANDIDATE")
        }

        if (isSettledRevokedOcc && !isUnresolvedIntent) {
            return CanonicalSnoozeWitnessAssessment(
                alarmId = occ.alarmId,
                classification = CanonicalSnoozeRecoveryClass.R05_ALREADY_CLEANED_UP,
                reason = "ALREADY_CLEANED_UP",
                expectedAlarmGeneration = expectedGeneration,
                expectedSessionRevision = session.revision,
                expectedScheduledAt = occ.scheduledAt
            )
        }
        if (alarm == null) {
            return r06("MISSING_ALARM")
        }
        if (!isActiveOcc) {
            return r06("INCONSISTENT_SETTLED_OCCURRENCE_UNRESOLVED_INTENT")
        }

        val firingState = com.sysadmindoc.alarmclock.domain.session.AlarmSessionState.FIRING.name
        val snoozedState = com.sysadmindoc.alarmclock.domain.session.AlarmSessionState.SNOOZED.name

        return when {
            session.sessionState == firingState &&
                occ.status == com.sysadmindoc.alarmclock.data.local.entity.IssuedOccurrence.STATUS_PREPARED &&
                isUnresolvedIntent ->
                CanonicalSnoozeWitnessAssessment(
                    alarmId = occ.alarmId,
                    classification = CanonicalSnoozeRecoveryClass.R01_WINDOW_A_PREPARED_PENDING,
                    reason = "WINDOW_A_PREPARED_PENDING",
                    expectedAlarmGeneration = alarm.generation,
                    expectedSessionRevision = session.revision,
                    expectedScheduledAt = occ.scheduledAt,
                    targetIntentPhaseOnCancel = com.sysadmindoc.alarmclock.data.local.entity.DurableOperationIntent.PHASE_ABORTED
                )

            session.sessionState == firingState &&
                occ.status == com.sysadmindoc.alarmclock.data.local.entity.IssuedOccurrence.STATUS_ISSUED &&
                isUnresolvedIntent ->
                CanonicalSnoozeWitnessAssessment(
                    alarmId = occ.alarmId,
                    classification = CanonicalSnoozeRecoveryClass.R02_FIRING_ISSUED_PENDING,
                    reason = "FIRING_ISSUED_PENDING",
                    expectedAlarmGeneration = alarm.generation,
                    expectedSessionRevision = session.revision,
                    expectedScheduledAt = occ.scheduledAt,
                    targetIntentPhaseOnCancel = com.sysadmindoc.alarmclock.data.local.entity.DurableOperationIntent.PHASE_ABORTED
                )

            session.sessionState == snoozedState &&
                (occ.status == com.sysadmindoc.alarmclock.data.local.entity.IssuedOccurrence.STATUS_ISSUED ||
                    occ.status == com.sysadmindoc.alarmclock.data.local.entity.IssuedOccurrence.STATUS_ADMITTED) &&
                isCompletedIntent -> {
                if (session.refireEpochMs != occ.scheduledAt) {
                    r06("SNOOZED_REFIRE_TIME_MISMATCH")
                } else {
                    CanonicalSnoozeWitnessAssessment(
                        alarmId = occ.alarmId,
                        classification = CanonicalSnoozeRecoveryClass.R03_VALID_SNOOZED_RETAINED,
                        reason = "VALID_ACTIVE_SNOOZE",
                        expectedAlarmGeneration = alarm.generation,
                        expectedSessionRevision = session.revision,
                        expectedScheduledAt = occ.scheduledAt
                    )
                }
            }

            session.sessionState == completedState &&
                (isCompletedIntent || isUnresolvedIntent) ->
                CanonicalSnoozeWitnessAssessment(
                    alarmId = occ.alarmId,
                    classification = CanonicalSnoozeRecoveryClass.R04_TERMINAL_SESSION_LINGERING_TOKEN,
                    reason = "TERMINAL_SESSION_LINGERING_TOKEN",
                    expectedAlarmGeneration = alarm.generation,
                    expectedSessionRevision = session.revision,
                    expectedScheduledAt = occ.scheduledAt,
                    targetIntentPhaseOnCancel = if (isCompletedIntent) {
                        com.sysadmindoc.alarmclock.data.local.entity.DurableOperationIntent.PHASE_COMPLETED
                    } else {
                        com.sysadmindoc.alarmclock.data.local.entity.DurableOperationIntent.PHASE_ABORTED
                    }
                )

            else -> r06("UNSUPPORTED_WITNESS_STATE:${session.sessionState}:${occ.status}:${intent.phase}")
        }
    }

    /**
     * The "tap the alarm icon in the status bar" intent used by AlarmClockInfo.
     * Falls back to an explicit MainActivity launch if the package launch intent
     * is unavailable (e.g., on devices that strip MAIN/LAUNCHER from system rebuilds).
     */
    private fun createShowIntent(alarmId: Long): PendingIntent = Companion.createShowIntent(context, alarmId)
}
