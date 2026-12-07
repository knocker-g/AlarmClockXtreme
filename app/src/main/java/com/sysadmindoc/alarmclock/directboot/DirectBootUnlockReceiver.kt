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
            if (activeOwner == null || activeOwner.state == OwnerState.IDLE) {
                false
            } else {
                val claim = activeOwner.handoverClaim
                val session = activeOwner.activeSession
                (claim != null && claim.alarmId == alarmId && claim.triggerTime == triggerTime) ||
                    (session != null && session.alarmId == alarmId && session.triggerTime == triggerTime)
            }
        }

        val normalDelivered = deliveredRecords.filter {
            it.kind == DirectBootDeliveryRecord.KIND_NORMAL &&
                it.provenance != DirectBootDeliveryRecord.PROVENANCE_LEGACY_DELIVERY
        }
        for (delRecord in normalDelivered) {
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
                is LedgerStorageState.ValidWithRecords -> s.records.any { it.kind == DirectBootDeliveryRecord.KIND_NORMAL }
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

        private suspend fun repairLegacyDeAndCeOrphans(
            deContext: Context,
            ceContext: Context,
            database: AlarmDatabase
        ): LegacyRepairResult {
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

            // Query Room 38 receipts and terminal AlarmEvents strictly outside DirectBootStorageLock.lock
            val receiptDao = database.directBootOccurrenceReceiptDao()
            val alarmEventDao = database.alarmEventDao()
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
            val terminalEventCounts = HashMap<Pair<Long, Long>, Int>()
            for (occurrence in candidateOccurrences) {
                try {
                    terminalEventCounts[occurrence] = alarmEventDao.countTerminalByOccurrence(
                        alarmId = occurrence.first,
                        scheduledAt = occurrence.second
                    )
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    return LegacyRepairResult.Rejected(
                        "Room AlarmEvent terminal query failed for (${occurrence.first}, ${occurrence.second}): ${e.message}"
                    )
                }
            }

            var evacuatedDeCount = 0
            val qualifiedCeOccurrenceKeys = HashSet<String>()
            lateinit var snapshotQueue: List<DirectBootQueueItem>
            lateinit var snapshotMissed: List<DirectBootMissedRecord>
            lateinit var snapshotWitness: List<DirectBootFiredWitnessRecord>
            var snapshotOwner: DirectBootDurableOwner? = null

            fun hasPositiveLegacyTerminalProofLocked(
                allClaims: List<LegacyClaimRecord>,
                alarmId: Long,
                triggerTime: Long,
                sourceRecordId: String?
            ): Boolean {
                val matchingClaims = allClaims.filter { it.alarmId == alarmId && it.scheduledAt == triggerTime }
                // Active (CLAIMED_RECEIVER..OUTPUT_OBSERVED) or UNKNOWN claims must NEVER be evacuated/released.
                if (matchingClaims.any { it.state != LegacyClaimState.TERMINAL }) {
                    return false
                }
                if (sourceRecordId != null &&
                    allClaims.any { it.migratedFromLedgerRecordId == sourceRecordId && it.state != LegacyClaimState.TERMINAL }
                ) {
                    return false
                }
                val hasTerminalClaimProof = matchingClaims.any {
                    it.refireCount == 0 &&
                        it.state == LegacyClaimState.TERMINAL &&
                        it.terminalOutcome != null &&
                        it.claimNonce.isNotBlank() &&
                        (it.migratedFromLedgerRecordId == null ||
                            sourceRecordId == null ||
                            it.migratedFromLedgerRecordId == sourceRecordId)
                }
                val hasTerminalRoomEventProof = matchingClaims.isEmpty() &&
                    (terminalEventCounts[alarmId to triggerTime] ?: 0) > 0
                return hasTerminalClaimProof || hasTerminalRoomEventProof
            }

            fun isBlockedByV2Snapshots(alarmId: Long, triggerTime: Long): Boolean {
                val inQueue = snapshotQueue.any { it.alarmId == alarmId && it.triggerTime == triggerTime }
                val inOwner = snapshotOwner?.let { owner ->
                    (owner.handoverClaim?.let { it.alarmId == alarmId && it.triggerTime == triggerTime } ?: false) ||
                        (owner.activeSession?.let { it.alarmId == alarmId && it.triggerTime == triggerTime } ?: false)
                } ?: false
                val inMissed = snapshotMissed.any { it.alarmId == alarmId && it.triggerTime == triggerTime }
                val inWitness = snapshotWitness.any { it.alarmId == alarmId && it.triggerTime == triggerTime }
                return inQueue || inOwner || inMissed || inWitness
            }

            synchronized(DirectBootStorageLock.lock) {
                val gatedClaims = when (val gatedState = DirectBootLegacyClaimStore.inspectStorageState(deContext)) {
                    is LegacyClaimStorageState.Corrupt ->
                        return LegacyRepairResult.Rejected("DE LegacyClaimStore is corrupt: ${gatedState.reason}")
                    is LegacyClaimStorageState.UnsupportedSchema ->
                        return LegacyRepairResult.Rejected("DE LegacyClaimStore unsupported schema version ${gatedState.foundVersion}")
                    is LegacyClaimStorageState.Absent,
                    is LegacyClaimStorageState.ValidEmpty -> emptyList()
                    is LegacyClaimStorageState.ValidWithRecords -> gatedState.records
                }
                val unlockedClaims = when (val unlockedState = DirectBootLegacyClaimStore.inspectUnlockedStorageState(deContext)) {
                    is LegacyClaimStorageState.Corrupt ->
                        return LegacyRepairResult.Rejected("DE UnlockedLegacyClaimStore is corrupt: ${unlockedState.reason}")
                    is LegacyClaimStorageState.UnsupportedSchema ->
                        return LegacyRepairResult.Rejected("DE UnlockedLegacyClaimStore unsupported schema version ${unlockedState.foundVersion}")
                    is LegacyClaimStorageState.Absent,
                    is LegacyClaimStorageState.ValidEmpty -> emptyList()
                    is LegacyClaimStorageState.ValidWithRecords -> unlockedState.records
                }
                val allClaims = gatedClaims + unlockedClaims

                snapshotQueue = when (val queueState = DirectBootAlarmCache.inspectQueueStorageState(deContext)) {
                    is QueueStorageState.Absent,
                    is QueueStorageState.ValidEmpty -> emptyList()
                    is QueueStorageState.ValidWithItems -> queueState.items
                    is QueueStorageState.Corrupt ->
                        return LegacyRepairResult.Rejected("DE Queue is corrupt: ${queueState.reason}")
                    is QueueStorageState.UnsupportedSchema ->
                        return LegacyRepairResult.Rejected("DE Queue unsupported schema version ${queueState.foundVersion}")
                }

                snapshotOwner = when (val ownerState = DirectBootDurableOwnerStore.read(deContext)) {
                    is OwnerReadResult.Absent -> null
                    is OwnerReadResult.Success -> ownerState.owner
                    is OwnerReadResult.Corrupt ->
                        return LegacyRepairResult.Rejected("DE DurableOwnerStore is corrupt: ${ownerState.reason}")
                    is OwnerReadResult.UnsupportedSchema ->
                        return LegacyRepairResult.Rejected("DE DurableOwnerStore unsupported schema version ${ownerState.foundVersion}")
                }

                snapshotMissed = when (val missedState = DirectBootMissedStore.readUnacknowledgedRecords(deContext)) {
                    is MissedStoreStorageState.Absent,
                    is MissedStoreStorageState.ValidEmpty -> emptyList()
                    is MissedStoreStorageState.ValidWithRecords -> missedState.records
                    is MissedStoreStorageState.Corrupt ->
                        return LegacyRepairResult.Rejected("DE MissedStore is corrupt: ${missedState.reason}")
                    is MissedStoreStorageState.UnsupportedSchema ->
                        return LegacyRepairResult.Rejected("DE MissedStore unsupported schema version ${missedState.foundVersion}")
                    is MissedStoreStorageState.PersistenceUncertain ->
                        return LegacyRepairResult.Rejected("DE MissedStore persistence uncertain: ${missedState.reason}")
                }

                snapshotWitness = when (val witnessState = DirectBootFiredWitnessLedger.readWitnesses(deContext)) {
                    is WitnessLedgerState.Absent,
                    is WitnessLedgerState.ValidEmpty -> emptyList()
                    is WitnessLedgerState.ValidWithRecords -> witnessState.records
                    is WitnessLedgerState.Corrupt ->
                        return LegacyRepairResult.Rejected("DE FiredWitnessLedger is corrupt: ${witnessState.reason}")
                    is WitnessLedgerState.UnsupportedSchema ->
                        return LegacyRepairResult.Rejected("DE FiredWitnessLedger unsupported schema version ${witnessState.foundVersion}")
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
                        !isBlockedByV2Snapshots(rec.alarmId, rec.triggerTime) &&
                            !inRoom &&
                            hasPositiveLegacyTerminalProofLocked(
                                allClaims = allClaims,
                                alarmId = rec.alarmId,
                                triggerTime = rec.triggerTime,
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
                    if (!isBlockedByV2Snapshots(ceRec.alarmId, ceRec.triggerTime) &&
                        hasPositiveLegacyTerminalProofLocked(
                            allClaims = allClaims,
                            alarmId = ceRec.alarmId,
                            triggerTime = ceRec.triggerTime,
                            sourceRecordId = ceRec.sourceRecordId
                        )
                    ) {
                        qualifiedCeOccurrenceKeys.add(ceRec.occurrenceKey)
                    }
                }
            }

            // Outside DirectBootStorageLock.lock: clean up ONLY positively proven PROVENANCE_LEGACY_DELIVERY CE orphans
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
                val existingReceipt = try {
                    receiptDao.findByOccurrenceKey(ceRec.occurrenceKey)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    return LegacyRepairResult.Rejected("Room 38 readback failed during CE orphan check: ${e.message}")
                }
                if (existingReceipt != null) {
                    continue
                }
                // Re-verify under DE lock right before releasing CE slot that no new active/UNKNOWN claim or V2 record appeared
                val stillSafeToRelease = synchronized(DirectBootStorageLock.lock) {
                    val gatedRecs = when (val gs = DirectBootLegacyClaimStore.inspectStorageState(deContext)) {
                        is LegacyClaimStorageState.Corrupt ->
                            return LegacyRepairResult.Rejected("DE LegacyClaimStore is corrupt: ${gs.reason}")
                        is LegacyClaimStorageState.UnsupportedSchema ->
                            return LegacyRepairResult.Rejected("DE LegacyClaimStore unsupported schema ${gs.foundVersion}")
                        is LegacyClaimStorageState.ValidWithRecords -> gs.records
                        else -> emptyList()
                    }
                    val unlockedRecs = when (val us = DirectBootLegacyClaimStore.inspectUnlockedStorageState(deContext)) {
                        is LegacyClaimStorageState.Corrupt ->
                            return LegacyRepairResult.Rejected("DE UnlockedLegacyClaimStore is corrupt: ${us.reason}")
                        is LegacyClaimStorageState.UnsupportedSchema ->
                            return LegacyRepairResult.Rejected("DE UnlockedLegacyClaimStore unsupported schema ${us.foundVersion}")
                        is LegacyClaimStorageState.ValidWithRecords -> us.records
                        else -> emptyList()
                    }
                    !isBlockedByV2Snapshots(ceRec.alarmId, ceRec.triggerTime) &&
                        hasPositiveLegacyTerminalProofLocked(
                            allClaims = gatedRecs + unlockedRecs,
                            alarmId = ceRec.alarmId,
                            triggerTime = ceRec.triggerTime,
                            sourceRecordId = ceRec.sourceRecordId
                        )
                }
                if (stillSafeToRelease) {
                    when (val rel = DirectBootCeTakeoverStore.releaseSlotWithResult(ceContext, ceRec.occurrenceKey)) {
                        is CeSlotReleaseResult.Released -> cleanedCeOrphanCount++
                        is CeSlotReleaseResult.AlreadyAbsent -> Unit
                        else -> {
                            return LegacyRepairResult.Rejected("Failed to release CE legacy orphan ${ceRec.occurrenceKey}: $rel")
                        }
                    }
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
                val expectedRecordId = DirectBootDeliveryRecord.computeRecordId(
                    kind = DirectBootDeliveryRecord.KIND_QUICK,
                    alarmId = alarmId,
                    triggerTime = triggerTime,
                    generation = 0,
                    instanceToken = ""
                )
                val matchingDeRecord = when (val ledgerState = DirectBootDeliveryLedger.readUnacknowledgedRecords(deContext)) {
                    is LedgerStorageState.Absent,
                    is LedgerStorageState.ValidEmpty -> return@withLock QuickDeWitnessSettlementResult.NoMatchingWitness
                    is LedgerStorageState.ValidWithRecords -> {
                        ledgerState.records.firstOrNull {
                            it.kind == DirectBootDeliveryRecord.KIND_QUICK &&
                                it.alarmId == alarmId &&
                                it.triggerTime == triggerTime &&
                                it.generation == 0 &&
                                it.instanceToken.isEmpty() &&
                                it.provenance != DirectBootDeliveryRecord.PROVENANCE_LEGACY_DELIVERY &&
                                it.recordId == expectedRecordId
                        } ?: return@withLock QuickDeWitnessSettlementResult.NoMatchingWitness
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

                val occurrenceKey = "quick_${alarmId}_trig_${triggerTime}"
                val payloadHash = com.sysadmindoc.alarmclock.data.local.entity.DirectBootOccurrenceReceipt.calculateCanonicalPayloadHash(
                    sourceRecordId = matchingDeRecord.recordId,
                    recordType = "QUICK_DELIVERED",
                    alarmId = alarmId,
                    triggerTime = triggerTime,
                    generation = 0,
                    instanceToken = "",
                    restoreEpoch = matchingDeRecord.restoreEpoch
                )

                val receiptDao = database.directBootOccurrenceReceiptDao()
                val committedReceipt = try {
                    database.withTransaction {
                        val existing = receiptDao.findByOccurrenceKey(occurrenceKey)
                        if (existing != null) {
                            val sameIdentity = existing.sourceRecordId == matchingDeRecord.recordId &&
                                existing.recordType == "QUICK_DELIVERED" &&
                                existing.alarmId == alarmId &&
                                existing.triggerTime == triggerTime &&
                                existing.generation == 0 &&
                                existing.instanceToken.isEmpty() &&
                                existing.restoreEpoch == matchingDeRecord.restoreEpoch &&
                                existing.sourcePayloadHash == payloadHash &&
                                existing.consumerOutcome == "CONSUMED_DELIVERED_QUICK"
                            if (!sameIdentity) {
                                return@withTransaction null
                            }
                            existing
                        } else {
                            val newReceipt = com.sysadmindoc.alarmclock.data.local.entity.DirectBootOccurrenceReceipt(
                                occurrenceKey = occurrenceKey,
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
                    "Room Quick receipt payload conflict for $occurrenceKey"
                )

                val readback = try {
                    receiptDao.findByOccurrenceKey(occurrenceKey)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    return@withLock QuickDeWitnessSettlementResult.BlockedFailClosed(
                        "Room Quick receipt readback threw: ${e.message}"
                    )
                }
                if (readback == null || readback != committedReceipt) {
                    return@withLock QuickDeWitnessSettlementResult.BlockedFailClosed(
                        "Room Quick receipt readback mismatch for $occurrenceKey"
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
