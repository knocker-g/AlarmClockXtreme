package com.sysadmindoc.alarmclock.directboot

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.core.os.UserManagerCompat
import androidx.room.withTransaction
import com.sysadmindoc.alarmclock.data.local.AlarmDatabase
import com.sysadmindoc.alarmclock.worker.AlarmHealthWorker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout

/**
 * Post-Unlock Receiver for Direct Boot takeover event consumption (KNO-75 Phase C7-I4 / P4).
 *
 * Listens for [Intent.ACTION_USER_UNLOCKED] with android:directBootAware="true".
 * Upon device unlock:
 * 1. Verifies CE unlock state and fail-closed health of DE/CE stores.
 * 2. Scans unacknowledged NORMAL records in [DirectBootDeliveryLedger] and [DirectBootMissedStore]
 *    and bridges them non-destructively into [DirectBootCeTakeoverStore] via [DirectBootCeHandoffCoordinator].
 * 3. Executes [DirectBootEventConsumerEngine.consumePendingTakeoverRecords] inside a background
 *    coroutine using [goAsync] and 8s timeout, safely committing Room 38 receipts and retiring
 *    DE Delivery/Missed, Witness, and CE active slots without blocking the main thread.
 */
class DirectBootUnlockReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_USER_UNLOCKED) return

        if (!UserManagerCompat.isUserUnlocked(context)) {
            Log.w(TAG, "Received USER_UNLOCKED but UserManager reports user is still locked")
            return
        }

        val pendingResult = goAsync()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        scope.launch {
            var terminalError: Throwable? = null
            try {
                withTimeout(timeoutMsSeam) {
                    val deContext = if (context.isDeviceProtectedStorage) {
                        context
                    } else {
                        context.createDeviceProtectedStorageContext()
                    }
                    val ceContext = context.applicationContext ?: context
                    val database = databaseSeam(ceContext)
                    val result = runUnlockedRecovery(
                        context = context,
                        deContext = deContext,
                        ceContext = ceContext,
                        database = database
                    )
                    if (result is DirectBootEventConsumerEngine.ConsumerExecutionResult.IncompleteRetirement ||
                        hasPendingTakeoverRecords(deContext, ceContext)
                    ) {
                        AlarmHealthWorker.enqueueImmediate(ceContext)
                    }
                }
            } catch (e: TimeoutCancellationException) {
                terminalError = e
                Log.e(TAG, "Direct Boot takeover consumption timed out after ${timeoutMsSeam}ms", e)
                val ceContext = context.applicationContext ?: context
                AlarmHealthWorker.enqueueImmediate(ceContext)
            } catch (t: Throwable) {
                terminalError = t
                Log.e(TAG, "Error consuming Direct Boot takeover records post-unlock", t)
            } finally {
                try {
                    pendingResult.finish()
                } finally {
                    onExecutionTerminatedSeam(terminalError)
                }
            }
        }
    }

    internal sealed class QuickDeWitnessSettlementResult {
        data object NoMatchingWitness : QuickDeWitnessSettlementResult()
        data class Settled(
            val receipt: com.sysadmindoc.alarmclock.data.local.entity.DirectBootOccurrenceReceipt,
            val deRecordRetired: Boolean
        ) : QuickDeWitnessSettlementResult()
        data class BlockedFailClosed(val reason: String) : QuickDeWitnessSettlementResult()
    }

    companion object {
        private const val TAG = "DirectBootUnlockReceiver"
        internal const val DEFAULT_UNLOCK_TIMEOUT_MS = 8_000L

        private val recoveryMutex = Mutex()

        @VisibleForTesting
        internal var timeoutMsSeam: Long = DEFAULT_UNLOCK_TIMEOUT_MS

        @VisibleForTesting
        internal var preConsumerHookSeam: suspend () -> Unit = {}

        @VisibleForTesting
        internal var databaseSeam: (Context) -> AlarmDatabase = { ctx ->
            androidx.room.Room.databaseBuilder(
                ctx,
                AlarmDatabase::class.java,
                "alarm_clock.db"
            ).addMigrations(*AlarmDatabase.ALL_MIGRATIONS).build()
        }

        @VisibleForTesting
        internal var onConsumerFinishedSeam: (DirectBootEventConsumerEngine.ConsumerExecutionResult) -> Unit = {}

        @VisibleForTesting
        internal var onExecutionTerminatedSeam: (Throwable?) -> Unit = {}

        private fun handoffBlockedReason(reason: String): String = reason

        internal fun performTargetedDeToCeHandoff(
        deContext: Context,
        ceContext: Context
    ): String? {
        val deliveredRecords = when (val ledgerState = DirectBootDeliveryLedger.readUnacknowledgedRecords(deContext)) {
            is LedgerStorageState.Absent,
            is LedgerStorageState.ValidEmpty -> emptyList()
            is LedgerStorageState.ValidWithRecords -> ledgerState.records
            is LedgerStorageState.Corrupt ->
                return handoffBlockedReason("DE DeliveryLedger is corrupt: ${ledgerState.reason}")
            is LedgerStorageState.UnsupportedSchema ->
                return handoffBlockedReason("DE DeliveryLedger unsupported schema version ${ledgerState.foundVersion}")
        }

        val missedRecords = when (val missedState = DirectBootMissedStore.readUnacknowledgedRecords(deContext)) {
            is MissedStoreStorageState.Absent,
            is MissedStoreStorageState.ValidEmpty -> emptyList()
            is MissedStoreStorageState.ValidWithRecords -> missedState.records
            is MissedStoreStorageState.Corrupt ->
                return handoffBlockedReason("DE MissedStore is corrupt: ${missedState.reason}")
            is MissedStoreStorageState.UnsupportedSchema ->
                return handoffBlockedReason("DE MissedStore unsupported schema version ${missedState.foundVersion}")
            is MissedStoreStorageState.PersistenceUncertain ->
                return handoffBlockedReason("DE MissedStore persistence uncertain: ${missedState.reason}")
        }

        when (val witnessState = DirectBootFiredWitnessLedger.readWitnesses(deContext)) {
            is WitnessLedgerState.Corrupt ->
                return handoffBlockedReason("DE FiredWitnessLedger is corrupt: ${witnessState.reason}")
            is WitnessLedgerState.UnsupportedSchema ->
                return handoffBlockedReason("DE FiredWitnessLedger unsupported schema version ${witnessState.foundVersion}")
            is WitnessLedgerState.Absent,
            is WitnessLedgerState.ValidEmpty,
            is WitnessLedgerState.ValidWithRecords -> Unit
        }

        val activeOwner = when (val ownerRead = DirectBootDurableOwnerStore.read(deContext)) {
            is OwnerReadResult.Absent -> null
            is OwnerReadResult.Success -> ownerRead.owner
            is OwnerReadResult.Corrupt ->
                return handoffBlockedReason("DE DurableOwnerStore is corrupt: ${ownerRead.reason}")
            is OwnerReadResult.UnsupportedSchema ->
                return handoffBlockedReason("DE DurableOwnerStore unsupported schema version ${ownerRead.foundVersion}")
        }

        val existingCeRecords = when (val ceState = DirectBootCeTakeoverStore.inspectStorageState(ceContext)) {
            is CeTakeoverStorageState.Absent,
            is CeTakeoverStorageState.ValidEmpty -> emptyList()
            is CeTakeoverStorageState.ValidWithRecords -> ceState.records
            is CeTakeoverStorageState.CeLocked ->
                return handoffBlockedReason("CE Storage is locked")
            is CeTakeoverStorageState.CeContextRejected ->
                return ceState.reason
            is CeTakeoverStorageState.Corrupt ->
                return handoffBlockedReason("CE Storage is corrupt: ${ceState.reason}")
            is CeTakeoverStorageState.UnsupportedSchema ->
                return handoffBlockedReason("CE Storage unsupported schema version ${ceState.foundVersion}")
        }

        if (deliveredRecords.isEmpty() && missedRecords.isEmpty()) {
            return null
        }

        val isOccurrenceBlockedByActiveOwner: (Long, Long) -> Boolean = { alarmId, triggerTime ->
            activeOwner != null &&
                DirectBootDurableOwnerStore.isOccurrenceProtectedByOwner(activeOwner, alarmId, triggerTime)
        }

        val normalDelivered = deliveredRecords.filter {
            it.kind == DirectBootDeliveryRecord.KIND_NORMAL &&
                it.provenance != DirectBootDeliveryRecord.PROVENANCE_LEGACY_DELIVERY
        }
        for (delRecord in normalDelivered) {
            when (
                val gate = DirectBootDurableOwnerStore.checkOccurrenceRetirementAllowed(
                    deContext,
                    delRecord.alarmId,
                    delRecord.triggerTime
                )
            ) {
                is DirectBootDurableOwnerStore.OwnerRetirementGate.Allowed -> Unit
                is DirectBootDurableOwnerStore.OwnerRetirementGate.BlockedByActiveOwner -> {
                    Log.i(TAG, "Deferring DE->CE handoff for active/handover-pending alarmId=${delRecord.alarmId}: ${gate.reason}")
                    continue
                }
                is DirectBootDurableOwnerStore.OwnerRetirementGate.FailClosedCorrupt ->
                    return handoffBlockedReason("DE DurableOwnerStore is corrupt: ${gate.reason}")
                is DirectBootDurableOwnerStore.OwnerRetirementGate.FailClosedUnsupportedSchema ->
                    return handoffBlockedReason("DE DurableOwnerStore unsupported schema version ${gate.foundVersion}")
            }
            if (isOccurrenceBlockedByActiveOwner(delRecord.alarmId, delRecord.triggerTime)) {
                Log.i(TAG, "Deferring DE->CE handoff for active/handover-pending alarmId=${delRecord.alarmId}")
                continue
            }

            val existingCeMissed = existingCeRecords.any {
                it is CeTakeoverRecord.Missed &&
                    it.alarmId == delRecord.alarmId &&
                    it.triggerTime == delRecord.triggerTime &&
                    it.generation == delRecord.generation &&
                    it.instanceToken == delRecord.instanceToken
            }
            if (existingCeMissed) {
                continue
            }

            when (val handoffRes = DirectBootCeHandoffCoordinator.handoffDelivered(deContext, ceContext, delRecord)) {
                is CeHandoffResult.Confirmed -> Unit
                is CeHandoffResult.Rejected.OwnerActive -> {
                    Log.i(TAG, "Deferring DE->CE delivered handoff (live owner active) for ${delRecord.recordId}: ${handoffRes.details}")
                }
                is CeHandoffResult.Rejected.CeLocked -> return handoffBlockedReason("CE Storage is locked")
                is CeHandoffResult.Rejected.CeContextInvalid -> return handoffRes.details
                is CeHandoffResult.Rejected.DeStorageCorrupt ->
                    return handoffBlockedReason("${handoffRes.storeDomain} is corrupt: ${handoffRes.reason}")
                is CeHandoffResult.Rejected.DeUnsupportedSchema ->
                    return handoffBlockedReason("${handoffRes.storeDomain} unsupported schema ${handoffRes.foundVersion}")
                is CeHandoffResult.Rejected.DeStorageUncertain ->
                    return handoffBlockedReason("${handoffRes.storeDomain} uncertain: ${handoffRes.reason}")
                is CeHandoffResult.Rejected.CeStorageCorrupt ->
                    return handoffBlockedReason("CE Storage is corrupt: ${handoffRes.reason}")
                is CeHandoffResult.Rejected.CeUnsupportedSchema ->
                    return handoffBlockedReason("CE Storage unsupported schema ${handoffRes.foundVersion}")
                is CeHandoffResult.Rejected,
                is CeHandoffResult.Uncertain,
                is CeHandoffResult.PostCommitFailure,
                is CeHandoffResult.CancellationAfterConfirm -> {
                    Log.w(TAG, "Per-record DE delivered handoff deferred/rejected for ${delRecord.recordId}: $handoffRes")
                }
            }
        }

        val normalMissed = missedRecords.filter { it.kind == DirectBootMissedRecord.KIND_NORMAL }
        for (missedRecord in normalMissed) {
            when (
                val gate = DirectBootDurableOwnerStore.checkOccurrenceRetirementAllowed(
                    deContext,
                    missedRecord.alarmId,
                    missedRecord.triggerTime
                )
            ) {
                is DirectBootDurableOwnerStore.OwnerRetirementGate.Allowed -> Unit
                is DirectBootDurableOwnerStore.OwnerRetirementGate.BlockedByActiveOwner -> {
                    Log.i(TAG, "Deferring DE->CE missed handoff for active/handover-pending alarmId=${missedRecord.alarmId}: ${gate.reason}")
                    continue
                }
                is DirectBootDurableOwnerStore.OwnerRetirementGate.FailClosedCorrupt ->
                    return handoffBlockedReason("DE DurableOwnerStore is corrupt: ${gate.reason}")
                is DirectBootDurableOwnerStore.OwnerRetirementGate.FailClosedUnsupportedSchema ->
                    return handoffBlockedReason("DE DurableOwnerStore unsupported schema version ${gate.foundVersion}")
            }
            if (isOccurrenceBlockedByActiveOwner(missedRecord.alarmId, missedRecord.triggerTime)) {
                Log.i(TAG, "Deferring DE->CE missed handoff for active/handover-pending alarmId=${missedRecord.alarmId}")
                continue
            }

            val pairedWithSameEpochDelivery =
                missedRecord.classification == DirectBootMissedRecord.CLASSIFICATION_SERVICE_START_FAILED &&
                    missedRecord.restoreEpoch > 0L &&
                    normalDelivered.any {
                        it.alarmId == missedRecord.alarmId &&
                            it.triggerTime == missedRecord.triggerTime &&
                            it.generation == missedRecord.generation &&
                            it.instanceToken == missedRecord.instanceToken &&
                            it.restoreEpoch == missedRecord.restoreEpoch
                    }
            if (pairedWithSameEpochDelivery) {
                continue
            }

            when (val handoffRes = DirectBootCeHandoffCoordinator.handoffMissed(deContext, ceContext, missedRecord)) {
                is CeHandoffResult.Confirmed -> Unit
                is CeHandoffResult.Rejected.OwnerActive -> {
                    Log.i(TAG, "Deferring DE->CE missed handoff (live owner active) for ${missedRecord.recordId}: ${handoffRes.details}")
                }
                is CeHandoffResult.Rejected.CeLocked -> return handoffBlockedReason("CE Storage is locked")
                is CeHandoffResult.Rejected.CeContextInvalid -> return handoffRes.details
                is CeHandoffResult.Rejected.DeStorageCorrupt ->
                    return handoffBlockedReason("${handoffRes.storeDomain} is corrupt: ${handoffRes.reason}")
                is CeHandoffResult.Rejected.DeUnsupportedSchema ->
                    return handoffBlockedReason("${handoffRes.storeDomain} unsupported schema ${handoffRes.foundVersion}")
                is CeHandoffResult.Rejected.DeStorageUncertain ->
                    return handoffBlockedReason("${handoffRes.storeDomain} uncertain: ${handoffRes.reason}")
                is CeHandoffResult.Rejected.CeStorageCorrupt ->
                    return handoffBlockedReason("CE Storage is corrupt: ${handoffRes.reason}")
                is CeHandoffResult.Rejected.CeUnsupportedSchema ->
                    return handoffBlockedReason("CE Storage unsupported schema ${handoffRes.foundVersion}")
                is CeHandoffResult.Rejected,
                is CeHandoffResult.Uncertain,
                is CeHandoffResult.PostCommitFailure,
                is CeHandoffResult.CancellationAfterConfirm -> {
                    Log.w(TAG, "Per-record DE missed handoff deferred/rejected for ${missedRecord.recordId}: $handoffRes")
                }
            }
        }

        return null
        }

        fun hasUnretiredDeRecords(deContext: Context): Boolean {
            val hasDel = when (val s = DirectBootDeliveryLedger.readUnacknowledgedRecords(deContext)) {
                is LedgerStorageState.ValidWithRecords -> s.records.any {
                    it.kind == DirectBootDeliveryRecord.KIND_NORMAL &&
                        it.provenance != DirectBootDeliveryRecord.PROVENANCE_LEGACY_DELIVERY
                }
                else -> false
            }
            val hasMissed = when (val s = DirectBootMissedStore.readUnacknowledgedRecords(deContext)) {
                is MissedStoreStorageState.ValidWithRecords -> s.records.any { it.kind == DirectBootMissedRecord.KIND_NORMAL }
                else -> false
            }
            return hasDel || hasMissed
        }

        fun hasPendingTakeoverRecords(deContext: Context, ceContext: Context): Boolean {
            if (hasUnretiredDeRecords(deContext)) return true
            return when (val s = DirectBootCeTakeoverStore.inspectStorageState(ceContext)) {
                is CeTakeoverStorageState.ValidWithRecords -> s.records.isNotEmpty()
                else -> false
            }
        }

        suspend fun runUnlockedRecovery(
            context: Context,
            deContext: Context = if (context.isDeviceProtectedStorage) context else context.createDeviceProtectedStorageContext(),
            ceContext: Context = context.applicationContext ?: context,
            database: AlarmDatabase = databaseSeam(ceContext)
        ): DirectBootEventConsumerEngine.ConsumerExecutionResult {
            if (!UserManagerCompat.isUserUnlocked(context)) {
                val lockedResult = DirectBootEventConsumerEngine.ConsumerExecutionResult.Rejected("User storage is locked")
                Log.w(TAG, "Direct Boot unlock recovery rejected fail-closed: $lockedResult")
                onConsumerFinishedSeam(lockedResult)
                return lockedResult
            }
            if (ceContext.isDeviceProtectedStorage || !DirectBootCeTakeoverStore.unlockGateSeam(ceContext)) {
                val lockedResult = DirectBootEventConsumerEngine.ConsumerExecutionResult.Rejected(
                    "User CE storage is locked or invalid CE context"
                )
                Log.w(TAG, "Direct Boot unlock recovery rejected fail-closed: $lockedResult")
                onConsumerFinishedSeam(lockedResult)
                return lockedResult
            }

            return recoveryMutex.withLock {
                val repairResult = repairLegacyDeAndCeOrphans(deContext, ceContext, database)
                if (repairResult is LegacyRepairResult.Rejected) {
                    val rejectedResult = DirectBootEventConsumerEngine.ConsumerExecutionResult.Rejected(
                        repairResult.reason
                    )
                    Log.w(TAG, "Direct Boot legacy DE/CE repair fail-closed during recovery: ${repairResult.reason}")
                    onConsumerFinishedSeam(rejectedResult)
                    return@withLock rejectedResult
                }
                val repaired = repairResult as LegacyRepairResult.Completed

                val handoffBlockedReason = performTargetedDeToCeHandoff(deContext, ceContext)
                if (handoffBlockedReason != null) {
                    val rejectedResult = DirectBootEventConsumerEngine.ConsumerExecutionResult.Rejected(
                        handoffBlockedReason
                    )
                    Log.w(TAG, "Direct Boot DE->CE handoff fail-closed during recovery: $handoffBlockedReason")
                    onConsumerFinishedSeam(rejectedResult)
                    return@withLock rejectedResult
                }

                preConsumerHookSeam()

                val rawResult = DirectBootEventConsumerEngine.consumePendingTakeoverRecords(
                    context = deContext,
                    ceContext = ceContext,
                    database = database
                )
                val result = if (rawResult is DirectBootEventConsumerEngine.ConsumerExecutionResult.NoPendingRecords &&
                    (repaired.evacuatedDeCount > 0 || repaired.cleanedCeOrphanCount > 0)
                ) {
                    DirectBootEventConsumerEngine.ConsumerExecutionResult.Success(
                        processedCount = repaired.evacuatedDeCount + repaired.cleanedCeOrphanCount,
                        receiptsCommitted = 0
                    )
                } else {
                    rawResult
                }
                Log.i(TAG, "Direct Boot takeover recovery completed: $result")
                onConsumerFinishedSeam(result)
                result
            }
        }

        private sealed class LegacyRepairResult {
            data class Completed(val evacuatedDeCount: Int, val cleanedCeOrphanCount: Int) : LegacyRepairResult()
            data class Rejected(val reason: String) : LegacyRepairResult()
        }

        private sealed class LiveDeGateReadResult {
            data class Snapshot(
                val allClaims: List<LegacyClaimRecord>,
                val queue: List<DirectBootQueueItem>,
                val owner: DirectBootDurableOwner?,
                val missed: List<DirectBootMissedRecord>,
                val witness: List<DirectBootFiredWitnessRecord>
            ) : LiveDeGateReadResult() {
                fun isBlockedByV2(alarmId: Long, triggerTime: Long): Boolean {
                    val inQueue = queue.any { it.alarmId == alarmId && it.triggerTime == triggerTime }
                    val inOwner = owner != null &&
                        DirectBootDurableOwnerStore.isOccurrenceProtectedByOwner(owner, alarmId, triggerTime)
                    val inMissed = missed.any { it.alarmId == alarmId && it.triggerTime == triggerTime }
                    val inWitness = witness.any { it.alarmId == alarmId && it.triggerTime == triggerTime }
                    return inQueue || inOwner || inMissed || inWitness
                }
            }
            data class Rejected(val reason: String) : LiveDeGateReadResult()
        }

        private fun readLiveLegacyRepairDeGateLocked(deContext: Context): LiveDeGateReadResult {
            val gatedClaims = when (val gatedState = DirectBootLegacyClaimStore.inspectStorageState(deContext)) {
                is LegacyClaimStorageState.Corrupt ->
                    return LiveDeGateReadResult.Rejected("DE LegacyClaimStore is corrupt: ${gatedState.reason}")
                is LegacyClaimStorageState.UnsupportedSchema ->
                    return LiveDeGateReadResult.Rejected("DE LegacyClaimStore unsupported schema version ${gatedState.foundVersion}")
                is LegacyClaimStorageState.Absent,
                is LegacyClaimStorageState.ValidEmpty -> emptyList()
                is LegacyClaimStorageState.ValidWithRecords -> gatedState.records
            }
            val unlockedClaims = when (val unlockedState = DirectBootLegacyClaimStore.inspectUnlockedStorageState(deContext)) {
                is LegacyClaimStorageState.Corrupt ->
                    return LiveDeGateReadResult.Rejected("DE UnlockedLegacyClaimStore is corrupt: ${unlockedState.reason}")
                is LegacyClaimStorageState.UnsupportedSchema ->
                    return LiveDeGateReadResult.Rejected("DE UnlockedLegacyClaimStore unsupported schema version ${unlockedState.foundVersion}")
                is LegacyClaimStorageState.Absent,
                is LegacyClaimStorageState.ValidEmpty -> emptyList()
                is LegacyClaimStorageState.ValidWithRecords -> unlockedState.records
            }
            val queue = when (val queueState = DirectBootAlarmCache.inspectQueueStorageState(deContext)) {
                is QueueStorageState.Absent,
                is QueueStorageState.ValidEmpty -> emptyList()
                is QueueStorageState.ValidWithItems -> queueState.items
                is QueueStorageState.Corrupt ->
                    return LiveDeGateReadResult.Rejected("DE Queue is corrupt: ${queueState.reason}")
                is QueueStorageState.UnsupportedSchema ->
                    return LiveDeGateReadResult.Rejected("DE Queue unsupported schema version ${queueState.foundVersion}")
            }
            val owner = when (val ownerState = DirectBootDurableOwnerStore.read(deContext)) {
                is OwnerReadResult.Absent -> null
                is OwnerReadResult.Success -> ownerState.owner
                is OwnerReadResult.Corrupt ->
                    return LiveDeGateReadResult.Rejected("DE DurableOwnerStore is corrupt: ${ownerState.reason}")
                is OwnerReadResult.UnsupportedSchema ->
                    return LiveDeGateReadResult.Rejected("DE DurableOwnerStore unsupported schema version ${ownerState.foundVersion}")
            }
            val missed = when (val missedState = DirectBootMissedStore.readUnacknowledgedRecords(deContext)) {
                is MissedStoreStorageState.Absent,
                is MissedStoreStorageState.ValidEmpty -> emptyList()
                is MissedStoreStorageState.ValidWithRecords -> missedState.records
                is MissedStoreStorageState.Corrupt ->
                    return LiveDeGateReadResult.Rejected("DE MissedStore is corrupt: ${missedState.reason}")
                is MissedStoreStorageState.UnsupportedSchema ->
                    return LiveDeGateReadResult.Rejected("DE MissedStore unsupported schema version ${missedState.foundVersion}")
                is MissedStoreStorageState.PersistenceUncertain ->
                    return LiveDeGateReadResult.Rejected("DE MissedStore persistence uncertain: ${missedState.reason}")
            }
            val witness = when (val witnessState = DirectBootFiredWitnessLedger.readWitnesses(deContext)) {
                is WitnessLedgerState.Absent,
                is WitnessLedgerState.ValidEmpty -> emptyList()
                is WitnessLedgerState.ValidWithRecords -> witnessState.records
                is WitnessLedgerState.Corrupt ->
                    return LiveDeGateReadResult.Rejected("DE FiredWitnessLedger is corrupt: ${witnessState.reason}")
                is WitnessLedgerState.UnsupportedSchema ->
                    return LiveDeGateReadResult.Rejected("DE FiredWitnessLedger unsupported schema version ${witnessState.foundVersion}")
            }
            return LiveDeGateReadResult.Snapshot(
                allClaims = gatedClaims + unlockedClaims,
                queue = queue,
                owner = owner,
                missed = missed,
                witness = witness
            )
        }

        private fun canonicalTerminalFamily(code: String?): String? = when (code) {
            "DISMISSED", "EMERGENCY_DISMISSED", "MAX_SNOOZE_DISMISSED" -> "DISMISSED"
            "AUTO_END", "AUTO_SILENCED", "ABSOLUTE_TIMEOUT", "MISSED" -> "MISSED_OR_AUTO_END"
            "SKIPPED" -> "SKIPPED"
            "ABORTED", "SUPERSEDED" -> "ABORTED_OR_SUPERSEDED"
            else -> null
        }

        private suspend fun repairLegacyDeAndCeOrphans(
            deContext: Context,
            ceContext: Context,
            database: AlarmDatabase
        ): LegacyRepairResult {
            // Phase 0 (Read-Only Pre-Scan): enumerate candidate legacy normal records in DE & CE
            val candidateAlarmIds = LinkedHashSet<Long>()
            val candidateOccurrences = LinkedHashSet<Pair<Long, Long>>()
            when (val ledgerPre = DirectBootDeliveryLedger.inspectStorageState(deContext)) {
                is LedgerStorageState.Corrupt ->
                    return LegacyRepairResult.Rejected("DE DeliveryLedger is corrupt: ${ledgerPre.reason}")
                is LedgerStorageState.UnsupportedSchema ->
                    return LegacyRepairResult.Rejected("DE DeliveryLedger unsupported schema version ${ledgerPre.foundVersion}")
                is LedgerStorageState.ValidWithRecords -> {
                    ledgerPre.records
                        .filter {
                            it.kind == DirectBootDeliveryRecord.KIND_NORMAL &&
                                it.provenance == DirectBootDeliveryRecord.PROVENANCE_LEGACY_DELIVERY
                        }
                        .forEach {
                            candidateAlarmIds.add(it.alarmId)
                            candidateOccurrences.add(it.alarmId to it.triggerTime)
                        }
                }
                is LedgerStorageState.Absent,
                is LedgerStorageState.ValidEmpty -> Unit
            }

            val preScannedCeRecords = when (val cePre = DirectBootCeTakeoverStore.inspectStorageState(ceContext)) {
                is CeTakeoverStorageState.CeLocked ->
                    return LegacyRepairResult.Rejected("CE Storage is locked")
                is CeTakeoverStorageState.CeContextRejected ->
                    return LegacyRepairResult.Rejected(cePre.reason)
                is CeTakeoverStorageState.Corrupt ->
                    return LegacyRepairResult.Rejected("CE Storage is corrupt: ${cePre.reason}")
                is CeTakeoverStorageState.UnsupportedSchema ->
                    return LegacyRepairResult.Rejected("CE Storage unsupported schema version ${cePre.foundVersion}")
                is CeTakeoverStorageState.ValidWithRecords -> {
                    cePre.records
                        .filterIsInstance<CeTakeoverRecord.Delivered>()
                        .filter { it.provenance == DirectBootDeliveryRecord.PROVENANCE_LEGACY_DELIVERY }
                        .also { list ->
                            list.forEach {
                                candidateAlarmIds.add(it.alarmId)
                                candidateOccurrences.add(it.alarmId to it.triggerTime)
                            }
                        }
                }
                is CeTakeoverStorageState.Absent,
                is CeTakeoverStorageState.ValidEmpty -> emptyList()
            }

            if (candidateAlarmIds.isEmpty() && preScannedCeRecords.isEmpty()) {
                return LegacyRepairResult.Completed(evacuatedDeCount = 0, cleanedCeOrphanCount = 0)
            }

            // Phase 1 (Contract A — Pre-Write Zero-Mutation): execute ALL 7 Room read-only queries
            // strictly outside DirectBootStorageLock.lock / ceStorageLock and BEFORE any DE or CE write.
            val receiptDao = database.directBootOccurrenceReceiptDao()
            val alarmEventDao = database.alarmEventDao()
            val alarmSessionDao = database.alarmSessionDao()
            val alarmIncidentEventDao = database.alarmIncidentEventDao()
            val alarmDao = database.alarmDao()

            val receiptsByAlarm = HashMap<Long, List<com.sysadmindoc.alarmclock.data.local.entity.DirectBootOccurrenceReceipt>>()
            for (alarmId in candidateAlarmIds) {
                try {
                    receiptsByAlarm[alarmId] = receiptDao.findByAlarmId(alarmId)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    return LegacyRepairResult.Rejected("Room 38 receipt query failed for alarmId=$alarmId: ${e.message}")
                }
            }

            val receiptsByOccurrenceKey = HashMap<String, com.sysadmindoc.alarmclock.data.local.entity.DirectBootOccurrenceReceipt?>()
            for (ceRec in preScannedCeRecords) {
                try {
                    receiptsByOccurrenceKey[ceRec.occurrenceKey] = receiptDao.findByOccurrenceKey(ceRec.occurrenceKey)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    return LegacyRepairResult.Rejected("Room 38 occurrenceKey query failed for ${ceRec.occurrenceKey}: ${e.message}")
                }
            }

            val finalTerminalEventsByAlarm = HashMap<Long, List<com.sysadmindoc.alarmclock.data.local.entity.AlarmEvent>>()
            for (alarmId in candidateAlarmIds) {
                try {
                    finalTerminalEventsByAlarm[alarmId] = alarmEventDao.findFinalTerminalEventsForAlarm(alarmId)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    return LegacyRepairResult.Rejected("Room AlarmEvent final-terminal query failed for alarmId=$alarmId: ${e.message}")
                }
            }

            val nonCompletedSessions = try {
                alarmSessionDao.getNonCompletedSessionsDesc()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                return LegacyRepairResult.Rejected("Room AlarmSession non-completed query failed: ${e.message}")
            }
            if (nonCompletedSessions.any { it.alarmId <= 0L }) {
                return LegacyRepairResult.Rejected("Corrupt non-completed AlarmSession row with invalid alarmId")
            }

            val completedSessionsByAlarm = HashMap<Long, List<com.sysadmindoc.alarmclock.data.local.entity.AlarmSessionEntity>>()
            for (alarmId in candidateAlarmIds) {
                try {
                    completedSessionsByAlarm[alarmId] = alarmSessionDao.getCompletedSessionsForAlarm(alarmId)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    return LegacyRepairResult.Rejected("Room AlarmSession completed query failed for alarmId=$alarmId: ${e.message}")
                }
            }

            val succeededIncidentsByOccurrence = HashMap<Pair<Long, Long>, List<com.sysadmindoc.alarmclock.data.local.entity.AlarmIncidentEvent>>()
            for (occurrence in candidateOccurrences) {
                try {
                    succeededIncidentsByOccurrence[occurrence] = alarmIncidentEventDao.findSucceededIncidentsByOccurrence(
                        alarmId = occurrence.first,
                        scheduledAt = occurrence.second
                    )
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    return LegacyRepairResult.Rejected(
                        "Room AlarmIncidentEvent query failed for (${occurrence.first}, ${occurrence.second}): ${e.message}"
                    )
                }
            }

            val alarmsById = HashMap<Long, com.sysadmindoc.alarmclock.data.model.Alarm?>()
            for (alarmId in candidateAlarmIds) {
                try {
                    alarmsById[alarmId] = alarmDao.getById(alarmId)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    return LegacyRepairResult.Rejected("Room Alarm query failed for alarmId=$alarmId: ${e.message}")
                }
            }

            fun hasPositiveLegacyTerminalProofLocked(
                allClaims: List<LegacyClaimRecord>,
                alarmId: Long,
                triggerTime: Long,
                generation: Int,
                sourceRecordId: String?
            ): Boolean {
                // Stage 0.1: Live non-terminal claim veto (CLAIMED_RECEIVER..OUTPUT_OBSERVED, UNKNOWN)
                val matchingClaims = allClaims.filter { it.alarmId == alarmId && it.scheduledAt == triggerTime }
                if (matchingClaims.any { it.state != LegacyClaimState.TERMINAL }) {
                    return false
                }
                if (sourceRecordId != null &&
                    allClaims.any { it.migratedFromLedgerRecordId == sourceRecordId && it.state != LegacyClaimState.TERMINAL }
                ) {
                    return false
                }

                // Stage 0.2: Active / non-terminal Room session veto (H4-02)
                if (nonCompletedSessions.any { it.alarmId == alarmId }) {
                    return false
                }

                // Stage 0.3: Active re-arm veto (C4)
                val alarm = alarmsById[alarmId]
                if (alarm != null && alarm.isEnabled && alarm.nextTriggerTime == triggerTime) {
                    return false
                }

                // Stage 1: Positive Path 0 — verified TERMINAL legacy claim (R2B06 / R2B07)
                val hasTerminalClaimProof = matchingClaims.any {
                    it.refireCount == 0 &&
                        it.state == LegacyClaimState.TERMINAL &&
                        it.terminalOutcome != null &&
                        it.claimNonce.isNotBlank() &&
                        (it.migratedFromLedgerRecordId == null ||
                            sourceRecordId == null ||
                            it.migratedFromLedgerRecordId == sourceRecordId)
                }
                if (hasTerminalClaimProof) {
                    return true
                }

                // Stage 2: Positive Room Historical Proof (only when matchingClaims is empty)
                if (matchingClaims.isNotEmpty()) {
                    return false
                }

                val finalEvents = finalTerminalEventsByAlarm[alarmId].orEmpty()
                val completedSessions = completedSessionsByAlarm[alarmId].orEmpty()

                // Path A: Exact-occurrence final terminal AlarmEvent (Bridge=OFF / single-occurrence)
                val exactEvents = finalEvents.filter { event ->
                    event.scheduledTime == triggerTime && canonicalTerminalFamily(event.action) != null
                }
                if (exactEvents.isNotEmpty()) {
                    val exactFamilies = exactEvents.mapNotNull { canonicalTerminalFamily(it.action) }.toSet()
                    if (exactFamilies.size != 1) {
                        return false
                    }
                    val eventFamily = exactFamilies.single()
                    val coveringCompleted = completedSessions.filter { session ->
                        session.canonicalBaseTriggerMs == triggerTime ||
                            session.refireEpochMs == triggerTime ||
                            (session.canonicalBaseTriggerMs > 0L &&
                                session.completedAtEpochMs != null &&
                                triggerTime >= session.canonicalBaseTriggerMs &&
                                triggerTime <= session.completedAtEpochMs)
                    }
                    if (coveringCompleted.isEmpty()) {
                        return true
                    }
                    val allCoveringConsistent = coveringCompleted.all { session ->
                        val sessionFamily = canonicalTerminalFamily(session.terminalReason)
                        session.generation == generation &&
                            sessionFamily != null &&
                            sessionFamily == eventFamily
                    }
                    return allCoveringConsistent
                }

                // Path B: Multi-Snooze Chain Proof (T1 -> ... -> Tk, Bridge=ON, H3-01 / C4)
                val coveringCompletedSessions = completedSessions.filter { session ->
                    session.sessionState == "COMPLETED" &&
                        session.generation == generation &&
                        session.canonicalBaseTriggerMs > 0L &&
                        session.completedAtEpochMs != null &&
                        triggerTime > session.canonicalBaseTriggerMs &&
                        triggerTime <= session.completedAtEpochMs
                }
                if (coveringCompletedSessions.isEmpty()) {
                    return false
                }

                val coveringFamilies = coveringCompletedSessions
                    .mapNotNull { canonicalTerminalFamily(it.terminalReason) }
                    .toSet()
                if (coveringFamilies.size != 1) {
                    return false
                }

                val incidentsAtTrigger = succeededIncidentsByOccurrence[alarmId to triggerTime].orEmpty()
                if (incidentsAtTrigger.isEmpty()) {
                    return false
                }
                val expectedFireId = com.sysadmindoc.alarmclock.data.local.entity.AlarmIncidentEvent.fireIdFor(
                    alarmId,
                    triggerTime
                )

                return coveringCompletedSessions.any { session ->
                    val sessionFamily = canonicalTerminalFamily(session.terminalReason) ?: return@any false
                    if (session.snoozeCount <= 0) return@any false
                    if (session.refireEpochMs != 0L && session.refireEpochMs != triggerTime) return@any false

                    val hasMatchingIncident = incidentsAtTrigger.any { incident ->
                        incident.alarmId == alarmId &&
                            incident.scheduledAt == triggerTime &&
                            incident.fireId == expectedFireId &&
                            incident.status == com.sysadmindoc.alarmclock.data.local.entity.AlarmIncidentEvent.STATUS_SUCCEEDED &&
                            canonicalTerminalFamily(incident.reasonCode) == sessionFamily
                    }
                    if (!hasMatchingIncident) return@any false

                    finalEvents.any { event ->
                        event.scheduledTime == session.canonicalBaseTriggerMs &&
                            event.snoozeCount == session.snoozeCount &&
                            canonicalTerminalFamily(event.action) == sessionFamily
                    }
                }
            }

            // Phase 2 (DE DeliveryLedger Evacuation — 0 Room DAO calls)
            var evacuatedDeCount = 0
            val qualifiedCeOccurrenceKeys = HashSet<String>()

            synchronized(DirectBootStorageLock.lock) {
                val liveGate = when (val g = readLiveLegacyRepairDeGateLocked(deContext)) {
                    is LiveDeGateReadResult.Rejected -> return LegacyRepairResult.Rejected(g.reason)
                    is LiveDeGateReadResult.Snapshot -> g
                }

                val ledgerRecords = when (val ledgerState = DirectBootDeliveryLedger.inspectStorageState(deContext)) {
                    is LedgerStorageState.Absent,
                    is LedgerStorageState.ValidEmpty -> emptyList()
                    is LedgerStorageState.ValidWithRecords -> ledgerState.records
                    is LedgerStorageState.Corrupt ->
                        return LegacyRepairResult.Rejected("DE DeliveryLedger is corrupt: ${ledgerState.reason}")
                    is LedgerStorageState.UnsupportedSchema ->
                        return LegacyRepairResult.Rejected("DE DeliveryLedger unsupported schema version ${ledgerState.foundVersion}")
                }

                val isQualifiedLegacyNormalForEvacuation: (DirectBootDeliveryRecord) -> Boolean = { rec ->
                    if (rec.kind != DirectBootDeliveryRecord.KIND_NORMAL ||
                        rec.provenance != DirectBootDeliveryRecord.PROVENANCE_LEGACY_DELIVERY
                    ) {
                        false
                    } else {
                        val inRoom = receiptsByAlarm[rec.alarmId].orEmpty().any {
                            it.triggerTime == rec.triggerTime || it.sourceRecordId == rec.recordId
                        }
                        !liveGate.isBlockedByV2(rec.alarmId, rec.triggerTime) &&
                            !inRoom &&
                            hasPositiveLegacyTerminalProofLocked(
                                allClaims = liveGate.allClaims,
                                alarmId = rec.alarmId,
                                triggerTime = rec.triggerTime,
                                generation = rec.generation,
                                sourceRecordId = rec.recordId
                            )
                    }
                }

                val toEvacuate = ledgerRecords.filter(isQualifiedLegacyNormalForEvacuation)
                if (toEvacuate.isNotEmpty()) {
                    val remaining = ledgerRecords.filterNot(isQualifiedLegacyNormalForEvacuation)
                    val newPayload = DirectBootDeliveryLedger.serializeRecordsToJson(remaining)
                    val committed = try {
                        DirectBootDeliveryLedger.commitSeam(
                            DirectBootDeliveryLedger.getDePrefs(deContext),
                            newPayload
                        )
                    } catch (_: Exception) {
                        false
                    }
                    if (!committed || DirectBootDeliveryLedger.getRawPayload(deContext) != newPayload) {
                        return LegacyRepairResult.Rejected("Failed to persist evacuated legacy normal records in DE DeliveryLedger")
                    }
                    evacuatedDeCount = toEvacuate.size
                }

                for (ceRec in preScannedCeRecords) {
                    if (receiptsByOccurrenceKey[ceRec.occurrenceKey] != null) {
                        continue
                    }
                    if (!liveGate.isBlockedByV2(ceRec.alarmId, ceRec.triggerTime) &&
                        hasPositiveLegacyTerminalProofLocked(
                            allClaims = liveGate.allClaims,
                            alarmId = ceRec.alarmId,
                            triggerTime = ceRec.triggerTime,
                            generation = ceRec.generation,
                            sourceRecordId = ceRec.sourceRecordId
                        )
                    ) {
                        qualifiedCeOccurrenceKeys.add(ceRec.occurrenceKey)
                    }
                }
            }

            // Phase 3 (Contract B & C — CE Legacy Orphan Release under DirectBootStorageLock.lock -> ceStorageLock, 0 Room calls)
            var cleanedCeOrphanCount = 0
            val ceRecords = when (val ceState = DirectBootCeTakeoverStore.inspectStorageState(ceContext)) {
                is CeTakeoverStorageState.Absent,
                is CeTakeoverStorageState.ValidEmpty -> emptyList()
                is CeTakeoverStorageState.ValidWithRecords -> ceState.records
                is CeTakeoverStorageState.CeLocked ->
                    return LegacyRepairResult.Rejected("CE Storage is locked")
                is CeTakeoverStorageState.CeContextRejected ->
                    return LegacyRepairResult.Rejected(ceState.reason)
                is CeTakeoverStorageState.Corrupt ->
                    return LegacyRepairResult.Rejected("CE Storage is corrupt: ${ceState.reason}")
                is CeTakeoverStorageState.UnsupportedSchema ->
                    return LegacyRepairResult.Rejected("CE Storage unsupported schema version ${ceState.foundVersion}")
            }

            for (ceRec in ceRecords) {
                if (ceRec !is CeTakeoverRecord.Delivered ||
                    ceRec.provenance != DirectBootDeliveryRecord.PROVENANCE_LEGACY_DELIVERY ||
                    ceRec.occurrenceKey !in qualifiedCeOccurrenceKeys
                ) {
                    continue
                }
                if (receiptsByOccurrenceKey[ceRec.occurrenceKey] != null) {
                    continue
                }

                // Hold DirectBootStorageLock.lock across live check AND CE releaseSlotWithResult (outer DE -> inner CE)
                // and re-evaluate live DE claims/V2 state inside preCommitGuard right before CE commitSeam (H3-03).
                var rejectedReason: String? = null
                synchronized(DirectBootStorageLock.lock) {
                    val liveGate = when (val g = readLiveLegacyRepairDeGateLocked(deContext)) {
                        is LiveDeGateReadResult.Rejected -> {
                            rejectedReason = g.reason
                            null
                        }
                        is LiveDeGateReadResult.Snapshot -> g
                    }
                    if (liveGate != null) {
                        val safeNow = !liveGate.isBlockedByV2(ceRec.alarmId, ceRec.triggerTime) &&
                            hasPositiveLegacyTerminalProofLocked(
                                allClaims = liveGate.allClaims,
                                alarmId = ceRec.alarmId,
                                triggerTime = ceRec.triggerTime,
                                generation = ceRec.generation,
                                sourceRecordId = ceRec.sourceRecordId
                            )
                        if (safeNow) {
                            val rel = DirectBootCeTakeoverStore.releaseSlotWithResultWithLiveGuard(
                                ceContext = ceContext,
                                occurrenceKey = ceRec.occurrenceKey,
                                preCommitGuard = {
                                    when (val guardGate = readLiveLegacyRepairDeGateLocked(deContext)) {
                                        is LiveDeGateReadResult.Rejected -> false
                                        is LiveDeGateReadResult.Snapshot ->
                                            !guardGate.isBlockedByV2(ceRec.alarmId, ceRec.triggerTime) &&
                                                hasPositiveLegacyTerminalProofLocked(
                                                    allClaims = guardGate.allClaims,
                                                    alarmId = ceRec.alarmId,
                                                    triggerTime = ceRec.triggerTime,
                                                    generation = ceRec.generation,
                                                    sourceRecordId = ceRec.sourceRecordId
                                                )
                                    }
                                }
                            )
                            when (rel) {
                                is CeSlotReleaseResult.Released -> cleanedCeOrphanCount++
                                is CeSlotReleaseResult.AlreadyAbsent -> Unit
                                is CeSlotReleaseResult.PreCommitGuardRejected -> {
                                    Log.w(TAG, "CE legacy orphan release blocked fail-closed by live preCommitGuard: ${rel.reason}")
                                }
                                else -> {
                                    rejectedReason = "Failed to release CE legacy orphan ${ceRec.occurrenceKey}: $rel"
                                }
                            }
                        }
                    }
                }
                if (rejectedReason != null) {
                    return LegacyRepairResult.Rejected(rejectedReason!!)
                }
            }

            return LegacyRepairResult.Completed(evacuatedDeCount, cleanedCeOrphanCount)
        }

        @VisibleForTesting
        internal var quickPreDeRetireHookSeam: (() -> Unit)? = null

        internal suspend fun settleQuickDeliveryWitnessWithRoomReceipt(
            deContext: Context,
            database: AlarmDatabase,
            alarmId: Long,
            triggerTime: Long,
            nowWallClockMs: Long
        ): QuickDeWitnessSettlementResult {
            if (alarmId <= 0L || triggerTime <= 0L) {
                return QuickDeWitnessSettlementResult.NoMatchingWitness
            }
            return recoveryMutex.withLock {
                val currentRestoreEpoch = runCatching {
                    database.scheduleAuthorityDao().getMetaById(1)?.restoreEpoch
                }.getOrNull()

                val matchingDeRecord = when (val ledgerState = DirectBootDeliveryLedger.readUnacknowledgedRecords(deContext)) {
                    is LedgerStorageState.Absent,
                    is LedgerStorageState.ValidEmpty -> return@withLock QuickDeWitnessSettlementResult.NoMatchingWitness
                    is LedgerStorageState.ValidWithRecords -> {
                        val candidates = ledgerState.records.filter {
                            it.kind == DirectBootDeliveryRecord.KIND_QUICK &&
                                it.alarmId == alarmId &&
                                it.triggerTime == triggerTime &&
                                it.generation == 0 &&
                                it.instanceToken.isEmpty() &&
                                it.provenance != DirectBootDeliveryRecord.PROVENANCE_LEGACY_DELIVERY &&
                                DirectBootDeliveryRecord.isValidQuickRecordId(
                                    recordId = it.recordId,
                                    alarmId = alarmId,
                                    triggerTime = triggerTime,
                                    restoreEpoch = it.restoreEpoch,
                                    schemaVersion = it.schemaVersion,
                                    allowLegacyRead = true
                                )
                        }
                        when {
                            candidates.isEmpty() ->
                                return@withLock QuickDeWitnessSettlementResult.NoMatchingWitness
                            candidates.size == 1 -> candidates.single()
                            else -> {
                                val epochFiltered = candidates.filter {
                                    com.sysadmindoc.alarmclock.data.local.entity.DirectBootOccurrenceReceipt
                                        .isQuickEpochCompatible(it.restoreEpoch, currentRestoreEpoch)
                                }
                                if (epochFiltered.size != 1) {
                                    return@withLock QuickDeWitnessSettlementResult.BlockedFailClosed(
                                        "Ambiguous multiple Quick DE records (${candidates.size}) for alarmId=$alarmId triggerTime=$triggerTime"
                                    )
                                }
                                epochFiltered.single()
                            }
                        }
                    }
                    is LedgerStorageState.Corrupt -> {
                        return@withLock QuickDeWitnessSettlementResult.BlockedFailClosed(
                            "DE DeliveryLedger is corrupt: ${ledgerState.reason}"
                        )
                    }
                    is LedgerStorageState.UnsupportedSchema -> {
                        return@withLock QuickDeWitnessSettlementResult.BlockedFailClosed(
                            "DE DeliveryLedger unsupported schema version ${ledgerState.foundVersion}"
                        )
                    }
                }

                val legacyOccurrenceKey = "quick_${alarmId}_trig_${triggerTime}"
                val epochOccurrenceKey = com.sysadmindoc.alarmclock.data.local.entity.DirectBootOccurrenceReceipt
                    .quickOccurrenceKey(alarmId, triggerTime, matchingDeRecord.restoreEpoch)
                val payloadHash = com.sysadmindoc.alarmclock.data.local.entity.DirectBootOccurrenceReceipt.calculateCanonicalPayloadHash(
                    sourceRecordId = matchingDeRecord.recordId,
                    recordType = "QUICK_DELIVERED",
                    alarmId = alarmId,
                    triggerTime = triggerTime,
                    generation = 0,
                    instanceToken = "",
                    restoreEpoch = matchingDeRecord.restoreEpoch
                )

                fun isSameQuickReceiptIdentity(
                    existing: com.sysadmindoc.alarmclock.data.local.entity.DirectBootOccurrenceReceipt
                ): Boolean {
                    return existing.sourceRecordId == matchingDeRecord.recordId &&
                        existing.recordType == "QUICK_DELIVERED" &&
                        existing.alarmId == alarmId &&
                        existing.triggerTime == triggerTime &&
                        existing.generation == 0 &&
                        existing.instanceToken.isEmpty() &&
                        existing.restoreEpoch == matchingDeRecord.restoreEpoch &&
                        existing.sourcePayloadHash == payloadHash &&
                        existing.consumerOutcome == "CONSUMED_DELIVERED_QUICK"
                }

                // Sub-option C3-A conflict-free PK resolution:
                // - Use legacyOccurrenceKey ("quick_<id>_trig_<t>") when unoccupied or occupied by the same restoreEpoch.
                // - Fall back to epochOccurrenceKey ("quick_<id>_epoch<e>_trig_<t>") when a different restoreEpoch occupies legacyOccurrenceKey.
                val receiptDao = database.directBootOccurrenceReceiptDao()
                val committedReceipt = try {
                    database.withTransaction {
                        val existingLegacy = receiptDao.findByOccurrenceKey(legacyOccurrenceKey)
                        val targetKey = when {
                            existingLegacy == null -> legacyOccurrenceKey
                            existingLegacy.restoreEpoch == matchingDeRecord.restoreEpoch -> legacyOccurrenceKey
                            epochOccurrenceKey != legacyOccurrenceKey -> epochOccurrenceKey
                            else -> return@withTransaction null
                        }
                        val existingAtTarget = if (targetKey == legacyOccurrenceKey) {
                            existingLegacy
                        } else {
                            receiptDao.findByOccurrenceKey(targetKey)
                        }
                        if (existingAtTarget != null) {
                            if (!isSameQuickReceiptIdentity(existingAtTarget)) {
                                return@withTransaction null
                            }
                            existingAtTarget
                        } else {
                            val newReceipt = com.sysadmindoc.alarmclock.data.local.entity.DirectBootOccurrenceReceipt(
                                occurrenceKey = targetKey,
                                sourceRecordId = matchingDeRecord.recordId,
                                recordType = "QUICK_DELIVERED",
                                alarmId = alarmId,
                                triggerTime = triggerTime,
                                generation = 0,
                                instanceToken = "",
                                restoreEpoch = matchingDeRecord.restoreEpoch,
                                sourcePayloadHash = payloadHash,
                                consumerOutcome = "CONSUMED_DELIVERED_QUICK",
                                completionSequence = 0L,
                                completedAt = nowWallClockMs
                            )
                            receiptDao.insert(newReceipt)
                            newReceipt
                        }
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    return@withLock QuickDeWitnessSettlementResult.BlockedFailClosed(
                        "Room Quick receipt commit failed: ${e.message}"
                    )
                } ?: return@withLock QuickDeWitnessSettlementResult.BlockedFailClosed(
                    "Room Quick receipt payload conflict for $legacyOccurrenceKey"
                )

                val readback = try {
                    receiptDao.findByOccurrenceKey(committedReceipt.occurrenceKey)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    return@withLock QuickDeWitnessSettlementResult.BlockedFailClosed(
                        "Room Quick receipt readback threw: ${e.message}"
                    )
                }
                if (readback == null || readback != committedReceipt) {
                    return@withLock QuickDeWitnessSettlementResult.BlockedFailClosed(
                        "Room Quick receipt readback mismatch for ${committedReceipt.occurrenceKey}"
                    )
                }

                try {
                    quickPreDeRetireHookSeam?.invoke()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    return@withLock QuickDeWitnessSettlementResult.BlockedFailClosed(
                        "Quick DE retirement interrupted after Room receipt: ${t.message}"
                    )
                }

                var payloadMismatchReason: String? = null
                val deRetired = synchronized(DirectBootDeliveryLedger.storageLock) {
                    when (val currentState = DirectBootDeliveryLedger.inspectStorageState(deContext)) {
                        is LedgerStorageState.Absent,
                        is LedgerStorageState.ValidEmpty -> true
                        is LedgerStorageState.Corrupt -> return@synchronized false
                        is LedgerStorageState.UnsupportedSchema -> return@synchronized false
                        is LedgerStorageState.ValidWithRecords -> {
                            val liveRecord = currentState.records.firstOrNull { it.recordId == matchingDeRecord.recordId }
                            if (liveRecord == null) {
                                true
                            } else {
                                val recomputedHash = com.sysadmindoc.alarmclock.data.local.entity.DirectBootOccurrenceReceipt.calculateCanonicalPayloadHash(
                                    sourceRecordId = liveRecord.recordId,
                                    recordType = "QUICK_DELIVERED",
                                    alarmId = liveRecord.alarmId,
                                    triggerTime = liveRecord.triggerTime,
                                    generation = liveRecord.generation,
                                    instanceToken = liveRecord.instanceToken,
                                    restoreEpoch = liveRecord.restoreEpoch
                                )
                                val matchesCommittedReceipt =
                                    liveRecord.kind == DirectBootDeliveryRecord.KIND_QUICK &&
                                        liveRecord.alarmId == readback.alarmId &&
                                        liveRecord.triggerTime == readback.triggerTime &&
                                        liveRecord.generation == readback.generation &&
                                        liveRecord.instanceToken == readback.instanceToken &&
                                        liveRecord.restoreEpoch == readback.restoreEpoch &&
                                        liveRecord.deliveredAt == matchingDeRecord.deliveredAt &&
                                        liveRecord.provenance == matchingDeRecord.provenance &&
                                        liveRecord.provenance != DirectBootDeliveryRecord.PROVENANCE_LEGACY_DELIVERY &&
                                        recomputedHash == readback.sourcePayloadHash
                                if (!matchesCommittedReceipt) {
                                    payloadMismatchReason =
                                        "Live DE Quick record ${liveRecord.recordId} payload changed before retirement"
                                    return@synchronized false
                                }
                                val remaining = currentState.records.filterNot { it.recordId == matchingDeRecord.recordId }
                                val newPayload = DirectBootDeliveryLedger.serializeRecordsToJson(remaining)
                                val committed = try {
                                    DirectBootDeliveryLedger.commitSeam(
                                        DirectBootDeliveryLedger.getDePrefs(deContext),
                                        newPayload
                                    )
                                } catch (_: Exception) {
                                    false
                                }
                                committed && DirectBootDeliveryLedger.getRawPayload(deContext) == newPayload
                            }
                        }
                    }
                }

                if (!deRetired) {
                    return@withLock QuickDeWitnessSettlementResult.BlockedFailClosed(
                        payloadMismatchReason
                            ?: "Quick DE record retirement failed after Room receipt commit for ${matchingDeRecord.recordId}"
                    )
                }

                QuickDeWitnessSettlementResult.Settled(
                    receipt = readback,
                    deRecordRetired = true
                )
            }
        }

        @VisibleForTesting
        internal fun resetSeamsForTesting() {
            timeoutMsSeam = DEFAULT_UNLOCK_TIMEOUT_MS
            preConsumerHookSeam = {}
            onConsumerFinishedSeam = {}
            onExecutionTerminatedSeam = {}
            quickPreDeRetireHookSeam = null
        }
    }
}
