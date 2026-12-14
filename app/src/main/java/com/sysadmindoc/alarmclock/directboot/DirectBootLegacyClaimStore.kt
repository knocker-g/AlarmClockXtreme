package com.sysadmindoc.alarmclock.directboot

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.annotation.VisibleForTesting
import org.json.JSONArray
import org.json.JSONObject

/**
 * Isolated Device-Encrypted (DE) Legacy Claim Store for KNO-75 C7-B1c S2.
 *
 * Responsibilities & Invariants:
 * 1. Maximum capacity bounded at 32 unresolved records ([MAX_CAPACITY]). Rejects 33rd unresolved claim fail-closed.
 * 2. Typed State and strictly monotonic state transitions:
 *    CLAIMED_RECEIVER -> START_REQUESTED -> SERVICE_ACCEPTED -> OUTPUT_CLAIMING -> OUTPUT_OBSERVED -> TERMINAL.
 *    Any regression or terminal reopen is rejected fail-closed.
 * 3. UNKNOWN state is pinned until explicit durable proof from CE resolves it.
 * 4. Corrupt and UnsupportedSchema payloads fail closed without clearing or modifying raw payload on disk.
 * 5. Commit false, exceptions, and readback mismatches are classified with typed persistence failure.
 * 6. Duplicate occurrence claims are rejected idempotently.
 * 7. Isolated migration contract for legacy delivery records from the old 16-slot DeliveryLedger.
 * 8. Rejects cross-lane duplicate claims and ineligible claim fields.
 * 9. Binds process and boot provenance to each claim state advancement.
 * 10. Elapsed time alone never authorizes deletion or retirement of unresolved claims.
 *
 * All mutations are synchronized under [DirectBootStorageLock.lock] and persist synchronously via
 * [SharedPreferences.Editor.commit].
 */

enum class LegacyClaimState {
    CLAIMED_RECEIVER,
    START_REQUESTED,
    SERVICE_ACCEPTED,
    OUTPUT_CLAIMING,
    OUTPUT_OBSERVED,
    TERMINAL,
    UNKNOWN
}

enum class LegacyTerminalOutcome {
    CONSUMED_DISMISSED,
    CONSUMED_SNOOZED,
    CONSUMED_AUTO_SILENCED,
    CONSUMED_PREEMPTED,
    DUPLICATE_ABORTED,
    REJECTED_NO_OUTPUT,
    ABORTED_PRE_IPC,
    RECONCILED_CE,
    MIGRATED_RETIRED
}

enum class LegacyClaimSource {
    ALARM_RECEIVER,
    DIRECT_BOOT_RECEIVER,
    FIRE_WATCHDOG,
    SMART_ALARM,
    MISSED_UNLOCK,
    WAKE_CONFIRM,
    LEGACY_LEDGER_MIGRATION
}

data class OutputOccurrenceKey(
    val alarmId: Long,
    val scheduledAt: Long,
    val refireCount: Int = 0
)

data class WakeConfirmLineage(
    val parentDismissed: Boolean,
    val wakeConfirmEnabled: Boolean,
    val nextAuthorizedRefire: Int,
    val highestClaimedRefire: Int,
    val confirmed: Boolean,
    val stepToken: String,
    val oneShotDisabledAllowed: Boolean = true
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("parentDismissed", parentDismissed)
        put("wakeConfirmEnabled", wakeConfirmEnabled)
        put("nextAuthorizedRefire", nextAuthorizedRefire)
        put("highestClaimedRefire", highestClaimedRefire)
        put("confirmed", confirmed)
        put("stepToken", stepToken)
        put("oneShotDisabledAllowed", oneShotDisabledAllowed)
    }

    companion object {
        fun fromJson(json: JSONObject): WakeConfirmLineage = WakeConfirmLineage(
            parentDismissed = json.optBoolean("parentDismissed", false),
            wakeConfirmEnabled = json.optBoolean("wakeConfirmEnabled", false),
            nextAuthorizedRefire = json.optInt("nextAuthorizedRefire", 0),
            highestClaimedRefire = json.optInt("highestClaimedRefire", 0),
            confirmed = json.optBoolean("confirmed", false),
            stepToken = json.optString("stepToken", ""),
            oneShotDisabledAllowed = json.optBoolean("oneShotDisabledAllowed", true)
        )
    }
}

data class LegacyClaimRecord(
    val alarmId: Long,
    val scheduledAt: Long,
    val refireCount: Int,
    val source: LegacyClaimSource,
    val claimNonce: String,
    val processSessionToken: String,
    val bootCount: Long,
    val state: LegacyClaimState,
    val terminalOutcome: LegacyTerminalOutcome? = null,
    val wakeConfirm: WakeConfirmLineage? = null,
    val migratedFromLedgerRecordId: String? = null,
    val restoreEpoch: Long? = null,
    val expectedGeneration: Int? = null
) {
    val key: OutputOccurrenceKey get() = OutputOccurrenceKey(alarmId, scheduledAt, refireCount)

    fun validate(): String? = when {
        alarmId <= 0L -> "alarmId must be positive: $alarmId"
        scheduledAt <= 0L -> "scheduledAt must be positive: $scheduledAt"
        refireCount !in 0..3 -> "refireCount must be in 0..3: $refireCount"
        claimNonce.isBlank() -> "claimNonce must not be blank"
        processSessionToken.isBlank() -> "processSessionToken must not be blank"
        bootCount < 0L -> "bootCount must be >= 0: $bootCount"
        restoreEpoch != null && restoreEpoch <= 0L -> "restoreEpoch must be positive when present: $restoreEpoch"
        expectedGeneration != null && expectedGeneration < 0 -> "expectedGeneration must be >= 0 when present: $expectedGeneration"
        state == LegacyClaimState.TERMINAL && terminalOutcome == null -> "TERMINAL requires terminalOutcome"
        state != LegacyClaimState.TERMINAL && terminalOutcome != null -> "Non-TERMINAL must not have terminalOutcome"
        else -> null
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("alarmId", alarmId)
        put("scheduledAt", scheduledAt)
        put("refireCount", refireCount)
        put("source", source.name)
        put("claimNonce", claimNonce)
        put("processSessionToken", processSessionToken)
        put("bootCount", bootCount)
        put("state", state.name)
        put("terminalOutcome", terminalOutcome?.name ?: JSONObject.NULL)
        put("wakeConfirm", wakeConfirm?.toJson() ?: JSONObject.NULL)
        put("migratedFromLedgerRecordId", migratedFromLedgerRecordId ?: JSONObject.NULL)
        if (restoreEpoch != null) put("restoreEpoch", restoreEpoch)
        if (expectedGeneration != null) put("expectedGeneration", expectedGeneration)
    }

    companion object {
        fun fromJson(json: JSONObject): LegacyClaimRecord {
            val sourceStr = json.getString("source")
            val stateStr = json.getString("state")
            val terminalOutcomeStr = if (json.has("terminalOutcome") && !json.isNull("terminalOutcome")) {
                json.getString("terminalOutcome")
            } else null
            val migratedFromLedgerRecordIdStr = if (json.has("migratedFromLedgerRecordId") && !json.isNull("migratedFromLedgerRecordId")) {
                json.getString("migratedFromLedgerRecordId")
            } else null
            val wakeConfirmLineage = if (json.has("wakeConfirm") && !json.isNull("wakeConfirm")) {
                WakeConfirmLineage.fromJson(json.getJSONObject("wakeConfirm"))
            } else null
            val restoreEpochVal = if (json.has("restoreEpoch") && !json.isNull("restoreEpoch")) {
                json.getLong("restoreEpoch")
            } else null
            val expectedGenerationVal = if (json.has("expectedGeneration") && !json.isNull("expectedGeneration")) {
                json.getInt("expectedGeneration")
            } else null

            return LegacyClaimRecord(
                alarmId = json.getLong("alarmId"),
                scheduledAt = json.getLong("scheduledAt"),
                refireCount = json.getInt("refireCount"),
                source = LegacyClaimSource.valueOf(sourceStr),
                claimNonce = json.getString("claimNonce"),
                processSessionToken = json.getString("processSessionToken"),
                bootCount = json.getLong("bootCount"),
                state = LegacyClaimState.valueOf(stateStr),
                terminalOutcome = terminalOutcomeStr?.let { LegacyTerminalOutcome.valueOf(it) },
                wakeConfirm = wakeConfirmLineage,
                migratedFromLedgerRecordId = migratedFromLedgerRecordIdStr,
                restoreEpoch = restoreEpochVal,
                expectedGeneration = expectedGenerationVal
            )
        }
    }
}

sealed class LegacyClaimStorageState {
    object Absent : LegacyClaimStorageState()
    object ValidEmpty : LegacyClaimStorageState()
    data class ValidWithRecords(val records: List<LegacyClaimRecord>) : LegacyClaimStorageState()
    data class Corrupt(val reason: String) : LegacyClaimStorageState()
    data class UnsupportedSchema(val foundVersion: Int, val expectedVersion: Int) : LegacyClaimStorageState()
}

sealed class LegacyClaimWriteResult {
    data class Committed(val record: LegacyClaimRecord, val activeCount: Int) : LegacyClaimWriteResult()
    data class RejectedInvalidTransition(val from: LegacyClaimState?, val to: LegacyClaimState, val reason: String) : LegacyClaimWriteResult()
    data class RejectedDuplicate(val existing: LegacyClaimRecord, val reason: String) : LegacyClaimWriteResult()
    data class RejectedCapacityExhausted(val currentSize: Int, val maxCapacity: Int) : LegacyClaimWriteResult()
    data class RejectedStorageCorrupt(val reason: String) : LegacyClaimWriteResult()
    data class RejectedUnsupportedSchema(val foundVersion: Int, val expectedVersion: Int) : LegacyClaimWriteResult()
    data class RejectedPersistenceFailed(val reason: String, val isReadbackMismatch: Boolean = false) : LegacyClaimWriteResult()
}

sealed class LegacyClaimRetirementResult {
    data class Retired(val key: OutputOccurrenceKey, val remainingCount: Int) : LegacyClaimRetirementResult()
    data class Rejected(val reason: String) : LegacyClaimRetirementResult()
}

data class LegacyLedgerMigrationRecord(
    val recordId: String,
    val kind: String,
    val alarmId: Long,
    val triggerTime: Long,
    val deliveredAt: Long,
    val generation: Int,
    val instanceToken: String,
    val provenance: String,
    val restoreEpoch: Long
)

sealed class LegacyMigrationResult {
    data class MigratedAndRetired(val migratedRecord: LegacyClaimRecord, val retiredLedgerId: String) : LegacyMigrationResult()
    data class CopiedPendingRetire(val migratedRecord: LegacyClaimRecord, val reason: String) : LegacyMigrationResult()
    data class IgnoredNonLegacy(val recordId: String) : LegacyMigrationResult()
    data class Rejected(val reason: String) : LegacyMigrationResult()
}

internal enum class QuickClaimOutputStatus {
    NONE_OR_PRE_OUTPUT,
    OUTPUT_OBSERVED_OR_CONSUMED,
    UNCERTAIN_OR_CORRUPT
}

internal sealed class CrossLaneLegacyClaimStatus {
    object Clear : CrossLaneLegacyClaimStatus()
    data class BlockedByClaim(val keyName: String, val record: LegacyClaimRecord) : CrossLaneLegacyClaimStatus()
    data class StorageUnverifiable(
        val storeDomain: String,
        val reason: String,
        val isUnsupportedSchema: Boolean = false,
        val foundVersion: Int = 0,
        val expectedVersion: Int = 0
    ) : CrossLaneLegacyClaimStatus()
}

internal sealed class UnlockedNormalReserveResult {
    data class Reserved(val claimNonce: String, val key: OutputOccurrenceKey) : UnlockedNormalReserveResult()
    data class Rejected(val reason: String) : UnlockedNormalReserveResult()
}

internal sealed class QuickAtomicCommitResult {
    data class Committed(val claimNonce: String, val recordId: String) : QuickAtomicCommitResult()
    data class Rejected(val reason: String) : QuickAtomicCommitResult()
}

object DirectBootLegacyClaimStore {
    private const val TAG = "DirectBootLegacyClaimStore"
    const val PREFS_NAME = "direct_boot_next_alarm"
    const val KEY_LEGACY_CLAIM_STORE_PAYLOAD = "direct_boot_legacy_claim_store_payload"
    const val KEY_UNLOCKED_LEGACY_CLAIM = "direct_boot_unlocked_legacy_claim_store_payload"
    const val MAX_CAPACITY = 32
    const val CURRENT_SCHEMA_VERSION = 1

    internal val storageLock: Any get() = DirectBootStorageLock.lock

    @VisibleForTesting
    internal var commitSeam: (SharedPreferences, String) -> Boolean = { prefs, payload ->
        prefs.edit().putString(KEY_LEGACY_CLAIM_STORE_PAYLOAD, payload).commit()
    }

    @VisibleForTesting
    internal var readbackSeam: (SharedPreferences) -> String? = { prefs ->
        prefs.getString(KEY_LEGACY_CLAIM_STORE_PAYLOAD, null)
    }

    @VisibleForTesting
    internal var testBeforeRecoveredRetirementLockHook: (() -> Unit)? = null

    @VisibleForTesting
    internal fun resetSeamsForTesting() {
        commitSeam = { prefs, payload ->
            prefs.edit().putString(KEY_LEGACY_CLAIM_STORE_PAYLOAD, payload).commit()
        }
        readbackSeam = { prefs ->
            prefs.getString(KEY_LEGACY_CLAIM_STORE_PAYLOAD, null)
        }
        testBeforeRecoveredRetirementLockHook = null
    }

    @VisibleForTesting
    internal fun prefs(context: Context): SharedPreferences {
        val storageContext = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N &&
            !context.isDeviceProtectedStorage
        ) {
            context.createDeviceProtectedStorageContext()
        } else {
            context
        }
        return storageContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    fun inspectStorageState(context: Context): LegacyClaimStorageState =
        inspectStorageStateForKey(context, KEY_LEGACY_CLAIM_STORE_PAYLOAD)

    fun inspectUnlockedStorageState(context: Context): LegacyClaimStorageState =
        inspectStorageStateForKey(context, KEY_UNLOCKED_LEGACY_CLAIM)

    internal fun inspectStorageStateForKey(context: Context, keyName: String): LegacyClaimStorageState {
        val raw = try {
            val p = prefs(context)
            if (keyName == KEY_LEGACY_CLAIM_STORE_PAYLOAD) readbackSeam(p) else p.getString(keyName, null)
        } catch (e: Exception) {
            return LegacyClaimStorageState.Corrupt("Readback failed: ${e.message}")
        } ?: return LegacyClaimStorageState.Absent

        if (raw.isBlank()) {
            return LegacyClaimStorageState.Corrupt("Blank payload")
        }

        return try {
            val root = JSONObject(raw)
            if (!root.has("schemaVersion")) {
                return LegacyClaimStorageState.Corrupt("Missing schemaVersion")
            }
            val schemaVersion = root.getInt("schemaVersion")
            if (schemaVersion != CURRENT_SCHEMA_VERSION) {
                return LegacyClaimStorageState.UnsupportedSchema(
                    foundVersion = schemaVersion,
                    expectedVersion = CURRENT_SCHEMA_VERSION
                )
            }
            if (!root.has("records")) {
                return LegacyClaimStorageState.Corrupt("Missing records array")
            }
            val arr = root.getJSONArray("records")
            val records = ArrayList<LegacyClaimRecord>(arr.length())
            val seenKeys = HashSet<OutputOccurrenceKey>()
            for (i in 0 until arr.length()) {
                val recJson = arr.getJSONObject(i)
                val rec = LegacyClaimRecord.fromJson(recJson)
                rec.validate()?.let { err ->
                    return LegacyClaimStorageState.Corrupt(err)
                }
                if (!seenKeys.add(rec.key)) {
                    return LegacyClaimStorageState.Corrupt("Duplicate occurrence key: ${rec.key}")
                }
                records.add(rec)
            }
            if (records.isEmpty()) {
                LegacyClaimStorageState.ValidEmpty
            } else {
                LegacyClaimStorageState.ValidWithRecords(records)
            }
        } catch (e: Exception) {
            LegacyClaimStorageState.Corrupt(e.message ?: "Malformed JSON payload")
        }
    }

    internal fun inspectQuickClaimOutputStatus(
        context: Context,
        alarmId: Long,
        scheduledAt: Long
    ): QuickClaimOutputStatus {
        if (alarmId <= 0L || scheduledAt <= 0L) {
            return QuickClaimOutputStatus.NONE_OR_PRE_OUTPUT
        }
        synchronized(storageLock) {
            var observed = false
            val keys = listOf(KEY_LEGACY_CLAIM_STORE_PAYLOAD, KEY_UNLOCKED_LEGACY_CLAIM)
            for (keyName in keys) {
                when (val state = inspectStorageStateForKey(context, keyName)) {
                    is LegacyClaimStorageState.Corrupt,
                    is LegacyClaimStorageState.UnsupportedSchema ->
                        return QuickClaimOutputStatus.UNCERTAIN_OR_CORRUPT
                    is LegacyClaimStorageState.Absent,
                    is LegacyClaimStorageState.ValidEmpty -> Unit
                    is LegacyClaimStorageState.ValidWithRecords -> {
                        val matching = state.records.filter {
                            it.alarmId == alarmId && it.scheduledAt == scheduledAt
                        }
                        if (matching.any { it.state == LegacyClaimState.UNKNOWN }) {
                            return QuickClaimOutputStatus.UNCERTAIN_OR_CORRUPT
                        }
                        if (matching.any { rec ->
                                rec.state == LegacyClaimState.OUTPUT_OBSERVED || (
                                    rec.state == LegacyClaimState.TERMINAL &&
                                        rec.terminalOutcome in setOf(
                                            LegacyTerminalOutcome.CONSUMED_DISMISSED,
                                            LegacyTerminalOutcome.CONSUMED_SNOOZED,
                                            LegacyTerminalOutcome.CONSUMED_AUTO_SILENCED,
                                            LegacyTerminalOutcome.CONSUMED_PREEMPTED,
                                            LegacyTerminalOutcome.RECONCILED_CE,
                                            LegacyTerminalOutcome.MIGRATED_RETIRED
                                        )
                                    )
                            }
                        ) {
                            observed = true
                        }
                    }
                }
            }
            return if (observed) {
                QuickClaimOutputStatus.OUTPUT_OBSERVED_OR_CONSUMED
            } else {
                QuickClaimOutputStatus.NONE_OR_PRE_OUTPUT
            }
        }
    }

    fun writeInitialClaim(context: Context, record: LegacyClaimRecord): LegacyClaimWriteResult {
        record.validate()?.let {
            return LegacyClaimWriteResult.RejectedInvalidTransition(null, record.state, it)
        }
        if (record.state !in setOf(LegacyClaimState.CLAIMED_RECEIVER, LegacyClaimState.START_REQUESTED)) {
            return LegacyClaimWriteResult.RejectedInvalidTransition(
                from = null,
                to = record.state,
                reason = "Initial claim must start at CLAIMED_RECEIVER or START_REQUESTED"
            )
        }

        synchronized(storageLock) {
            val currentRecords = when (val state = inspectStorageState(context)) {
                is LegacyClaimStorageState.Absent,
                is LegacyClaimStorageState.ValidEmpty -> emptyList()
                is LegacyClaimStorageState.ValidWithRecords -> state.records
                is LegacyClaimStorageState.Corrupt ->
                    return LegacyClaimWriteResult.RejectedStorageCorrupt(state.reason)
                is LegacyClaimStorageState.UnsupportedSchema ->
                    return LegacyClaimWriteResult.RejectedUnsupportedSchema(state.foundVersion, state.expectedVersion)
            }

            currentRecords.firstOrNull { it.key == record.key }?.let { existing ->
                return LegacyClaimWriteResult.RejectedDuplicate(existing, "Claim already exists for ${record.key}")
            }

            if (currentRecords.size >= MAX_CAPACITY) {
                return LegacyClaimWriteResult.RejectedCapacityExhausted(currentRecords.size, MAX_CAPACITY)
            }

            val updated = currentRecords + record
            commitAndVerify(context, updated)?.let { failure ->
                return failure
            }
            return LegacyClaimWriteResult.Committed(record, updated.size)
        }
    }

    fun transition(
        context: Context,
        key: OutputOccurrenceKey,
        expectedFrom: LegacyClaimState,
        toState: LegacyClaimState,
        expectedNonce: String?,
        newNonce: String,
        processSessionToken: String,
        bootCount: Long,
        terminalOutcome: LegacyTerminalOutcome? = null,
        wakeConfirm: WakeConfirmLineage? = null
    ): LegacyClaimWriteResult {
        if (newNonce.isBlank() || processSessionToken.isBlank() || bootCount < 0L) {
            return LegacyClaimWriteResult.RejectedInvalidTransition(expectedFrom, toState, "Invalid provenance/nonce")
        }

        synchronized(storageLock) {
            val currentRecords = when (val state = inspectStorageState(context)) {
                is LegacyClaimStorageState.Absent,
                is LegacyClaimStorageState.ValidEmpty ->
                    return LegacyClaimWriteResult.RejectedInvalidTransition(null, toState, "Store empty")
                is LegacyClaimStorageState.ValidWithRecords -> state.records
                is LegacyClaimStorageState.Corrupt ->
                    return LegacyClaimWriteResult.RejectedStorageCorrupt(state.reason)
                is LegacyClaimStorageState.UnsupportedSchema ->
                    return LegacyClaimWriteResult.RejectedUnsupportedSchema(state.foundVersion, state.expectedVersion)
            }

            val idx = currentRecords.indexOfFirst { it.key == key }
            if (idx < 0) {
                return LegacyClaimWriteResult.RejectedInvalidTransition(null, toState, "Missing claim for $key")
            }
            val existing = currentRecords[idx]
            if (existing.state != expectedFrom) {
                return LegacyClaimWriteResult.RejectedInvalidTransition(
                    from = existing.state,
                    to = toState,
                    reason = "Expected state $expectedFrom but found ${existing.state}"
                )
            }
            if (expectedNonce.isNullOrBlank() || existing.claimNonce != expectedNonce) {
                return LegacyClaimWriteResult.RejectedInvalidTransition(
                    from = existing.state,
                    to = toState,
                    reason = "ClaimNonce mismatch or null"
                )
            }
            val isCrossSessionCeReconcile =
                existing.state == LegacyClaimState.UNKNOWN &&
                    toState == LegacyClaimState.TERMINAL &&
                    terminalOutcome == LegacyTerminalOutcome.RECONCILED_CE
            if (toState != LegacyClaimState.UNKNOWN && !isCrossSessionCeReconcile &&
                (existing.processSessionToken != processSessionToken || existing.bootCount != bootCount)
            ) {
                return LegacyClaimWriteResult.RejectedInvalidTransition(
                    from = existing.state,
                    to = toState,
                    reason = "Provenance mismatch (processSessionToken or bootCount)"
                )
            }
            if (!isTransitionAllowed(existing.state, toState, terminalOutcome)) {
                return LegacyClaimWriteResult.RejectedInvalidTransition(
                    from = existing.state,
                    to = toState,
                    reason = "Disallowed state transition ${existing.state} -> $toState"
                )
            }

            val updatedRecord = existing.copy(
                claimNonce = newNonce,
                processSessionToken = processSessionToken,
                bootCount = bootCount,
                state = toState,
                terminalOutcome = terminalOutcome,
                wakeConfirm = wakeConfirm ?: existing.wakeConfirm
            )
            updatedRecord.validate()?.let { err ->
                return LegacyClaimWriteResult.RejectedInvalidTransition(existing.state, toState, err)
            }

            val updatedList = currentRecords.toMutableList().apply { set(idx, updatedRecord) }
            commitAndVerify(context, updatedList)?.let { failure ->
                return failure
            }
            return LegacyClaimWriteResult.Committed(updatedRecord, updatedList.size)
        }
    }

    fun retireQualifiedTerminal(
        context: Context,
        key: OutputOccurrenceKey,
        hasCeDurableProof: Boolean,
        isAbsentFromV2QueueAndOwner: Boolean,
        ageMsOnly: Boolean = false
    ): LegacyClaimRetirementResult {
        if (ageMsOnly) {
            return LegacyClaimRetirementResult.Rejected("Age-only retirement is strictly prohibited")
        }
        if (!hasCeDurableProof) {
            return LegacyClaimRetirementResult.Rejected("Missing CE durable proof")
        }
        if (!isAbsentFromV2QueueAndOwner) {
            return LegacyClaimRetirementResult.Rejected("Occurrence still present in V2 queue or owner")
        }

        synchronized(storageLock) {
            val currentRecords = when (val state = inspectStorageState(context)) {
                is LegacyClaimStorageState.Absent,
                is LegacyClaimStorageState.ValidEmpty ->
                    return LegacyClaimRetirementResult.Rejected("No records to retire")
                is LegacyClaimStorageState.ValidWithRecords -> state.records
                is LegacyClaimStorageState.Corrupt ->
                    return LegacyClaimRetirementResult.Rejected("Storage corrupt: ${state.reason}")
                is LegacyClaimStorageState.UnsupportedSchema ->
                    return LegacyClaimRetirementResult.Rejected("Unsupported schema: ${state.foundVersion}")
            }

            val existing = currentRecords.firstOrNull { it.key == key }
                ?: return LegacyClaimRetirementResult.Rejected("Record not found for $key")

            if (existing.state != LegacyClaimState.TERMINAL) {
                return LegacyClaimRetirementResult.Rejected("Only TERMINAL claims may retire; found ${existing.state}")
            }

            val remaining = currentRecords.filterNot { it.key == key }
            commitAndVerify(context, remaining)?.let { failure ->
                return LegacyClaimRetirementResult.Rejected("Persistence failed during retirement: $failure")
            }
            return LegacyClaimRetirementResult.Retired(key, remaining.size)
        }
    }

    fun retireWithEvidence(
        context: Context,
        evidence: com.sysadmindoc.alarmclock.directboot.outputauthority.VerifiedRetirementEvidence,
        evidenceMaxAgeMs: Long = 30_000L
    ): LegacyClaimRetirementResult {
        if (evidence.key.refireCount != 0) {
            return LegacyClaimRetirementResult.Rejected("Only primary occurrences (refireCount == 0) may retire with CE evidence")
        }
        if (evidence.receiptId.isBlank() || evidence.occurrenceKey.isBlank() || evidence.payloadHash.isBlank()) {
            return LegacyClaimRetirementResult.Rejected("Incomplete retirement evidence identity/hash")
        }
        if (evidence.consumerOutcome !in com.sysadmindoc.alarmclock.directboot.outputauthority.LegacyRetirementProofVerifier.VALID_CONSUMER_OUTCOMES) {
            return LegacyClaimRetirementResult.Rejected("Ineligible consumerOutcome in evidence: ${evidence.consumerOutcome}")
        }
        val now = System.currentTimeMillis()
        val ageMs = now - evidence.verifiedAt
        if (ageMs < 0L || ageMs > evidenceMaxAgeMs) {
            return LegacyClaimRetirementResult.Rejected("Retirement evidence expired or invalid timestamp (age=${ageMs}ms, max=$evidenceMaxAgeMs)")
        }
        if (evidence.restoreEpoch <= 0L) {
            return LegacyClaimRetirementResult.Rejected("Invalid restoreEpoch in evidence: ${evidence.restoreEpoch}")
        }

        synchronized(storageLock) {
            val currentRecords = when (val state = inspectStorageState(context)) {
                is LegacyClaimStorageState.Absent,
                is LegacyClaimStorageState.ValidEmpty ->
                    return LegacyClaimRetirementResult.Rejected("No records to retire")
                is LegacyClaimStorageState.ValidWithRecords -> state.records
                is LegacyClaimStorageState.Corrupt ->
                    return LegacyClaimRetirementResult.Rejected("Storage corrupt: ${state.reason}")
                is LegacyClaimStorageState.UnsupportedSchema ->
                    return LegacyClaimRetirementResult.Rejected("Unsupported schema: ${state.foundVersion}")
            }

            val existing = currentRecords.firstOrNull { it.key == evidence.key }
                ?: return LegacyClaimRetirementResult.Rejected("Record not found for ${evidence.key}")

            if (existing.state != LegacyClaimState.TERMINAL) {
                return LegacyClaimRetirementResult.Rejected("Only TERMINAL claims may retire; found ${existing.state}")
            }
            if (existing.source != evidence.source) {
                return LegacyClaimRetirementResult.Rejected("Source mismatch: expected ${existing.source}, found ${evidence.source}")
            }

            // Atomically re-verify V2 absence and store health under DE storageLock right before removal
            when (val cacheState = DirectBootAlarmCache.inspectQueueStorageState(context)) {
                is QueueStorageState.Absent,
                is QueueStorageState.ValidEmpty -> Unit
                is QueueStorageState.ValidWithItems -> {
                    if (cacheState.items.any { it.alarmId == evidence.key.alarmId && it.triggerTime == evidence.key.scheduledAt }) {
                        return LegacyClaimRetirementResult.Rejected("Occurrence re-appeared in V2 queue prior to retirement commit")
                    }
                }
                is QueueStorageState.Corrupt ->
                    return LegacyClaimRetirementResult.Rejected("V2 queue corrupt prior to retirement commit: ${cacheState.reason}")
                is QueueStorageState.UnsupportedSchema ->
                    return LegacyClaimRetirementResult.Rejected("V2 queue unsupported schema prior to retirement commit: ${cacheState.foundVersion}")
            }

            when (val ownerResult = DirectBootDurableOwnerStore.read(context)) {
                is OwnerReadResult.Absent -> Unit
                is OwnerReadResult.Success -> {
                    val owner = ownerResult.owner
                    val inClaim = owner.handoverClaim?.let { it.alarmId == evidence.key.alarmId && it.triggerTime == evidence.key.scheduledAt } ?: false
                    val inSession = owner.activeSession?.let { it.alarmId == evidence.key.alarmId && it.triggerTime == evidence.key.scheduledAt } ?: false
                    if (inClaim || inSession) {
                        return LegacyClaimRetirementResult.Rejected("Occurrence re-appeared in V2 durable owner prior to retirement commit")
                    }
                }
                is OwnerReadResult.Corrupt ->
                    return LegacyClaimRetirementResult.Rejected("V2 durable owner corrupt prior to retirement commit: ${ownerResult.reason}")
                is OwnerReadResult.UnsupportedSchema ->
                    return LegacyClaimRetirementResult.Rejected("V2 durable owner unsupported schema prior to retirement commit: ${ownerResult.foundVersion}")
            }

            when (val ledgerState = DirectBootDeliveryLedger.readUnacknowledgedRecords(context)) {
                is LedgerStorageState.Absent,
                is LedgerStorageState.ValidEmpty -> Unit
                is LedgerStorageState.ValidWithRecords -> {
                    if (ledgerState.records.any {
                            it.alarmId == evidence.key.alarmId && it.triggerTime == evidence.key.scheduledAt && it.provenance != "LEGACY_DELIVERY"
                        }
                    ) {
                        return LegacyClaimRetirementResult.Rejected("V2 delivery record re-appeared prior to retirement commit")
                    }
                }
                is LedgerStorageState.Corrupt ->
                    return LegacyClaimRetirementResult.Rejected("V2 delivery ledger corrupt prior to retirement commit: ${ledgerState.reason}")
                is LedgerStorageState.UnsupportedSchema ->
                    return LegacyClaimRetirementResult.Rejected("V2 delivery ledger unsupported schema prior to retirement commit: ${ledgerState.foundVersion}")
            }

            when (val missedState = DirectBootMissedStore.readUnacknowledgedRecords(context)) {
                is MissedStoreStorageState.Absent,
                is MissedStoreStorageState.ValidEmpty -> Unit
                is MissedStoreStorageState.ValidWithRecords -> {
                    if (missedState.records.any { it.alarmId == evidence.key.alarmId && it.triggerTime == evidence.key.scheduledAt }) {
                        return LegacyClaimRetirementResult.Rejected("V2 missed record re-appeared prior to retirement commit")
                    }
                }
                is MissedStoreStorageState.Corrupt ->
                    return LegacyClaimRetirementResult.Rejected("V2 missed store corrupt prior to retirement commit: ${missedState.reason}")
                is MissedStoreStorageState.UnsupportedSchema ->
                    return LegacyClaimRetirementResult.Rejected("V2 missed store unsupported schema prior to retirement commit: ${missedState.foundVersion}")
                is MissedStoreStorageState.PersistenceUncertain ->
                    return LegacyClaimRetirementResult.Rejected("V2 missed store uncertain prior to retirement commit: ${missedState.reason}")
            }

            when (val witnessState = DirectBootFiredWitnessLedger.readWitnesses(context)) {
                is WitnessLedgerState.Absent,
                is WitnessLedgerState.ValidEmpty -> Unit
                is WitnessLedgerState.ValidWithRecords -> {
                    if (witnessState.records.any { it.alarmId == evidence.key.alarmId && it.triggerTime == evidence.key.scheduledAt }) {
                        return LegacyClaimRetirementResult.Rejected("V2 witness record re-appeared prior to retirement commit")
                    }
                }
                is WitnessLedgerState.Corrupt ->
                    return LegacyClaimRetirementResult.Rejected("V2 witness ledger corrupt prior to retirement commit: ${witnessState.reason}")
                is WitnessLedgerState.UnsupportedSchema ->
                    return LegacyClaimRetirementResult.Rejected("V2 witness ledger unsupported schema prior to retirement commit: ${witnessState.foundVersion}")
            }

            val remaining = currentRecords.filterNot { it.key == evidence.key }
            commitAndVerify(context, remaining)?.let { failure ->
                return LegacyClaimRetirementResult.Rejected("Persistence failed during retirement: $failure")
            }
            return LegacyClaimRetirementResult.Retired(evidence.key, remaining.size)
        }
    }

    fun migrateOldLedgerLegacyClaim(
        context: Context,
        ledgerRecord: LegacyLedgerMigrationRecord,
        hasCeTerminalProof: Boolean,
        isAbsentFromV2QueueAndOwner: Boolean,
        retireFromOldLedger: (String) -> Boolean
    ): LegacyMigrationResult {
        if (ledgerRecord.provenance != "LEGACY_DELIVERY") {
            return LegacyMigrationResult.IgnoredNonLegacy(ledgerRecord.recordId)
        }
        if (ledgerRecord.alarmId <= 0L || ledgerRecord.triggerTime <= 0L || ledgerRecord.recordId.isBlank()) {
            return LegacyMigrationResult.Rejected("Invalid legacy ledger record fields")
        }

        synchronized(storageLock) {
            val currentRecords = when (val state = inspectStorageState(context)) {
                is LegacyClaimStorageState.Absent,
                is LegacyClaimStorageState.ValidEmpty -> emptyList()
                is LegacyClaimStorageState.ValidWithRecords -> state.records
                is LegacyClaimStorageState.Corrupt ->
                    return LegacyMigrationResult.Rejected("Storage corrupt: ${state.reason}")
                is LegacyClaimStorageState.UnsupportedSchema ->
                    return LegacyMigrationResult.Rejected("Unsupported schema: ${state.foundVersion}")
            }

            currentRecords.firstOrNull { it.migratedFromLedgerRecordId == ledgerRecord.recordId }?.let { alreadyCopied ->
                val retired = try {
                    retireFromOldLedger(ledgerRecord.recordId)
                } catch (_: Exception) {
                    false
                }
                return if (retired) {
                    LegacyMigrationResult.MigratedAndRetired(alreadyCopied, ledgerRecord.recordId)
                } else {
                    LegacyMigrationResult.CopiedPendingRetire(alreadyCopied, "Old ledger retirement failed on retry")
                }
            }

            val targetKey = OutputOccurrenceKey(ledgerRecord.alarmId, ledgerRecord.triggerTime, 0)
            if (currentRecords.any { it.key == targetKey }) {
                return LegacyMigrationResult.Rejected("Occurrence $targetKey already exists in LegacyClaimStore")
            }
            if (currentRecords.size >= MAX_CAPACITY) {
                return LegacyMigrationResult.Rejected("LegacyClaimStore at capacity ($MAX_CAPACITY)")
            }

            val migratedState = if (hasCeTerminalProof && isAbsentFromV2QueueAndOwner) {
                LegacyClaimState.TERMINAL
            } else {
                LegacyClaimState.UNKNOWN
            }
            val migratedOutcome = if (migratedState == LegacyClaimState.TERMINAL) {
                LegacyTerminalOutcome.MIGRATED_RETIRED
            } else {
                null
            }

            val migratedRecord = LegacyClaimRecord(
                alarmId = ledgerRecord.alarmId,
                scheduledAt = ledgerRecord.triggerTime,
                refireCount = 0,
                source = LegacyClaimSource.LEGACY_LEDGER_MIGRATION,
                claimNonce = "migrated-${ledgerRecord.recordId}",
                processSessionToken = "migration",
                bootCount = 0L,
                state = migratedState,
                terminalOutcome = migratedOutcome,
                wakeConfirm = null,
                migratedFromLedgerRecordId = ledgerRecord.recordId
            )

            commitAndVerify(context, currentRecords + migratedRecord)?.let { failure ->
                return LegacyMigrationResult.Rejected("Copy commit/readback failed: $failure")
            }

            val retired = try {
                retireFromOldLedger(ledgerRecord.recordId)
            } catch (_: Exception) {
                false
            }

            return if (retired) {
                LegacyMigrationResult.MigratedAndRetired(migratedRecord, ledgerRecord.recordId)
            } else {
                LegacyMigrationResult.CopiedPendingRetire(migratedRecord, "Copied with readback, pending old ledger retirement")
            }
        }
    }

    internal fun inspectCrossLaneLegacyClaimStatusLocked(
        context: Context,
        alarmId: Long,
        triggerTime: Long
    ): CrossLaneLegacyClaimStatus {
        synchronized(storageLock) {
            val stores = listOf(
                KEY_LEGACY_CLAIM_STORE_PAYLOAD to "LegacyClaim",
                KEY_UNLOCKED_LEGACY_CLAIM to "UnlockedLegacyClaim"
            )
            for ((keyName, domain) in stores) {
                when (val state = inspectStorageStateForKey(context, keyName)) {
                    is LegacyClaimStorageState.Corrupt ->
                        return CrossLaneLegacyClaimStatus.StorageUnverifiable(domain, state.reason)
                    is LegacyClaimStorageState.UnsupportedSchema ->
                        return CrossLaneLegacyClaimStatus.StorageUnverifiable(
                            storeDomain = domain,
                            reason = "Unsupported schema ${state.foundVersion}",
                            isUnsupportedSchema = true,
                            foundVersion = state.foundVersion,
                            expectedVersion = state.expectedVersion
                        )
                    is LegacyClaimStorageState.ValidWithRecords -> {
                        val blocking = state.records.firstOrNull {
                            it.alarmId == alarmId &&
                                it.scheduledAt == triggerTime &&
                                it.state != LegacyClaimState.TERMINAL
                        }
                        if (blocking != null) {
                            return CrossLaneLegacyClaimStatus.BlockedByClaim(keyName, blocking)
                        }
                    }
                    is LegacyClaimStorageState.Absent,
                    is LegacyClaimStorageState.ValidEmpty -> Unit
                }
            }
            return CrossLaneLegacyClaimStatus.Clear
        }
    }

    internal fun inspectV2CrossLaneBlockingLocked(
        context: Context,
        alarmId: Long,
        triggerTime: Long,
        deliveryKind: String = DirectBootDeliveryRecord.KIND_NORMAL,
        expectedRestoreEpoch: Long = 0L
    ): String? {
        synchronized(storageLock) {
            when (val queueState = DirectBootAlarmCache.inspectQueueStorageState(context)) {
                is QueueStorageState.Absent,
                is QueueStorageState.ValidEmpty -> Unit
                is QueueStorageState.Corrupt ->
                    return "V2 queue corrupt: ${queueState.reason}"
                is QueueStorageState.UnsupportedSchema ->
                    return "V2 queue unsupported schema: ${queueState.foundVersion}"
                is QueueStorageState.ValidWithItems -> {
                    if (queueState.items.any { it.alarmId == alarmId && it.triggerTime == triggerTime }) {
                        return "Occurrence present in V2 candidate queue"
                    }
                }
            }

            when (val ownerState = DirectBootDurableOwnerStore.read(context)) {
                is OwnerReadResult.Absent -> Unit
                is OwnerReadResult.Corrupt ->
                    return "V2 durable owner corrupt: ${ownerState.reason}"
                is OwnerReadResult.UnsupportedSchema ->
                    return "V2 durable owner unsupported schema: ${ownerState.foundVersion}"
                is OwnerReadResult.Success -> {
                    val owner = ownerState.owner
                    val inClaim = owner.handoverClaim?.let { it.alarmId == alarmId && it.triggerTime == triggerTime } ?: false
                    val inSession = owner.activeSession?.let { it.alarmId == alarmId && it.triggerTime == triggerTime } ?: false
                    if (inClaim || inSession) {
                        return "Occurrence owned by V2 DurableOwner"
                    }
                }
            }

            when (val ledgerState = DirectBootDeliveryLedger.inspectStorageState(context)) {
                is LedgerStorageState.Absent,
                is LedgerStorageState.ValidEmpty -> Unit
                is LedgerStorageState.Corrupt ->
                    return "DeliveryLedger corrupt: ${ledgerState.reason}"
                is LedgerStorageState.UnsupportedSchema ->
                    return "DeliveryLedger unsupported schema: ${ledgerState.foundVersion}"
                is LedgerStorageState.ValidWithRecords -> {
                    val blocked = if (deliveryKind == DirectBootDeliveryRecord.KIND_QUICK) {
                        ledgerState.records.any {
                            it.kind == DirectBootDeliveryRecord.KIND_QUICK &&
                                it.alarmId == alarmId &&
                                it.triggerTime == triggerTime &&
                                (
                                    it.provenance != DirectBootDeliveryRecord.PROVENANCE_LEGACY_DELIVERY ||
                                        expectedRestoreEpoch <= 0L ||
                                        it.restoreEpoch == expectedRestoreEpoch
                                    )
                        }
                    } else {
                        ledgerState.records.any {
                            it.alarmId == alarmId && it.triggerTime == triggerTime
                        }
                    }
                    if (blocked) {
                        return "Occurrence already recorded in DeliveryLedger"
                    }
                }
            }

            when (val missedState = DirectBootMissedStore.readUnacknowledgedRecords(context)) {
                is MissedStoreStorageState.Absent,
                is MissedStoreStorageState.ValidEmpty -> Unit
                is MissedStoreStorageState.Corrupt ->
                    return "V2 missed store corrupt: ${missedState.reason}"
                is MissedStoreStorageState.UnsupportedSchema ->
                    return "V2 missed store unsupported schema: ${missedState.foundVersion}"
                is MissedStoreStorageState.PersistenceUncertain ->
                    return "V2 missed store uncertain: ${missedState.reason}"
                is MissedStoreStorageState.ValidWithRecords -> {
                    if (missedState.records.any { it.alarmId == alarmId && it.triggerTime == triggerTime }) {
                        return "Occurrence recorded in V2 MissedStore"
                    }
                }
            }

            when (val witnessState = DirectBootFiredWitnessLedger.readWitnesses(context)) {
                is WitnessLedgerState.Absent,
                is WitnessLedgerState.ValidEmpty -> Unit
                is WitnessLedgerState.Corrupt ->
                    return "V2 witness ledger corrupt: ${witnessState.reason}"
                is WitnessLedgerState.UnsupportedSchema ->
                    return "V2 witness ledger unsupported schema: ${witnessState.foundVersion}"
                is WitnessLedgerState.ValidWithRecords -> {
                    if (witnessState.records.any { it.alarmId == alarmId && it.triggerTime == triggerTime }) {
                        return "Occurrence recorded in V2 FiredWitnessLedger"
                    }
                }
            }

            return null
        }
    }

    internal fun reserveUnlockedNormalClaim(
        context: Context,
        alarmId: Long,
        scheduledAt: Long,
        source: LegacyClaimSource,
        claimNonce: String,
        processSessionToken: String,
        bootCount: Long,
        restoreEpoch: Long? = null,
        expectedGeneration: Int? = null
    ): UnlockedNormalReserveResult {
        if (alarmId <= 0L || scheduledAt <= 0L || claimNonce.isBlank() || processSessionToken.isBlank() || bootCount < 0L) {
            return UnlockedNormalReserveResult.Rejected("Invalid occurrence or provenance")
        }
        if (restoreEpoch != null && restoreEpoch <= 0L) {
            return UnlockedNormalReserveResult.Rejected("Invalid restoreEpoch: $restoreEpoch")
        }
        if (expectedGeneration != null && expectedGeneration < 0) {
            return UnlockedNormalReserveResult.Rejected("Invalid expectedGeneration: $expectedGeneration")
        }
        val key = OutputOccurrenceKey(alarmId, scheduledAt, 0)
        synchronized(storageLock) {
            inspectV2CrossLaneBlockingLocked(context, alarmId, scheduledAt, DirectBootDeliveryRecord.KIND_NORMAL)?.let {
                return UnlockedNormalReserveResult.Rejected(it)
            }

            when (val gated = inspectStorageStateForKey(context, KEY_LEGACY_CLAIM_STORE_PAYLOAD)) {
                is LegacyClaimStorageState.Corrupt ->
                    return UnlockedNormalReserveResult.Rejected("Gated claim store corrupt: ${gated.reason}")
                is LegacyClaimStorageState.UnsupportedSchema ->
                    return UnlockedNormalReserveResult.Rejected("Gated claim store unsupported schema: ${gated.foundVersion}")
                is LegacyClaimStorageState.ValidWithRecords -> {
                    if (gated.records.any { it.key == key }) {
                        return UnlockedNormalReserveResult.Rejected("Occurrence $key already claimed in gated store")
                    }
                }
                is LegacyClaimStorageState.Absent,
                is LegacyClaimStorageState.ValidEmpty -> Unit
            }

            val currentUnlocked = when (val unlocked = inspectStorageStateForKey(context, KEY_UNLOCKED_LEGACY_CLAIM)) {
                is LegacyClaimStorageState.Absent,
                is LegacyClaimStorageState.ValidEmpty -> emptyList()
                is LegacyClaimStorageState.ValidWithRecords -> unlocked.records
                is LegacyClaimStorageState.Corrupt ->
                    return UnlockedNormalReserveResult.Rejected("Unlocked claim store corrupt: ${unlocked.reason}")
                is LegacyClaimStorageState.UnsupportedSchema ->
                    return UnlockedNormalReserveResult.Rejected("Unlocked claim store unsupported schema: ${unlocked.foundVersion}")
            }

            if (currentUnlocked.any { it.key == key }) {
                return UnlockedNormalReserveResult.Rejected("Occurrence $key already claimed in unlocked store")
            }
            if (currentUnlocked.size >= MAX_CAPACITY) {
                return UnlockedNormalReserveResult.Rejected("Unlocked claim store at capacity (${currentUnlocked.size}/$MAX_CAPACITY)")
            }

            val record = LegacyClaimRecord(
                alarmId = alarmId,
                scheduledAt = scheduledAt,
                refireCount = 0,
                source = source,
                claimNonce = claimNonce,
                processSessionToken = processSessionToken,
                bootCount = bootCount,
                state = LegacyClaimState.START_REQUESTED,
                restoreEpoch = restoreEpoch,
                expectedGeneration = expectedGeneration
            )
            commitAndVerifyKey(context, KEY_UNLOCKED_LEGACY_CLAIM, currentUnlocked + record)?.let { failure ->
                return UnlockedNormalReserveResult.Rejected("Persistence failed: ${failure.reason}")
            }
            return UnlockedNormalReserveResult.Reserved(claimNonce, key)
        }
    }

    internal fun transitionUnlockedClaim(
        context: Context,
        key: OutputOccurrenceKey,
        expectedFrom: LegacyClaimState,
        toState: LegacyClaimState,
        expectedNonce: String?,
        newNonce: String,
        processSessionToken: String,
        bootCount: Long,
        terminalOutcome: LegacyTerminalOutcome? = null
    ): LegacyClaimWriteResult {
        if (newNonce.isBlank() || processSessionToken.isBlank() || bootCount < 0L) {
            return LegacyClaimWriteResult.RejectedInvalidTransition(expectedFrom, toState, "Invalid provenance/nonce")
        }
        synchronized(storageLock) {
            val currentRecords = when (val state = inspectStorageStateForKey(context, KEY_UNLOCKED_LEGACY_CLAIM)) {
                is LegacyClaimStorageState.Absent,
                is LegacyClaimStorageState.ValidEmpty ->
                    return LegacyClaimWriteResult.RejectedInvalidTransition(null, toState, "Unlocked store empty")
                is LegacyClaimStorageState.ValidWithRecords -> state.records
                is LegacyClaimStorageState.Corrupt ->
                    return LegacyClaimWriteResult.RejectedStorageCorrupt(state.reason)
                is LegacyClaimStorageState.UnsupportedSchema ->
                    return LegacyClaimWriteResult.RejectedUnsupportedSchema(state.foundVersion, state.expectedVersion)
            }
            val idx = currentRecords.indexOfFirst { it.key == key }
            if (idx < 0) {
                return LegacyClaimWriteResult.RejectedInvalidTransition(null, toState, "Missing unlocked claim for $key")
            }
            val existing = currentRecords[idx]
            if (existing.state != expectedFrom) {
                return LegacyClaimWriteResult.RejectedInvalidTransition(
                    existing.state,
                    toState,
                    "Expected $expectedFrom but found ${existing.state}"
                )
            }
            if (expectedNonce.isNullOrBlank() || existing.claimNonce != expectedNonce) {
                return LegacyClaimWriteResult.RejectedInvalidTransition(existing.state, toState, "ClaimNonce mismatch")
            }
            if (!isTransitionAllowed(existing.state, toState, terminalOutcome)) {
                return LegacyClaimWriteResult.RejectedInvalidTransition(
                    existing.state,
                    toState,
                    "Disallowed state transition ${existing.state} -> $toState"
                )
            }
            val updatedRecord = existing.copy(
                claimNonce = newNonce,
                processSessionToken = processSessionToken,
                bootCount = bootCount,
                state = toState,
                terminalOutcome = terminalOutcome
            )
            updatedRecord.validate()?.let { err ->
                return LegacyClaimWriteResult.RejectedInvalidTransition(existing.state, toState, err)
            }
            val updatedList = currentRecords.toMutableList().apply { set(idx, updatedRecord) }
            commitAndVerifyKey(context, KEY_UNLOCKED_LEGACY_CLAIM, updatedList)?.let { failure ->
                return failure
            }
            return LegacyClaimWriteResult.Committed(updatedRecord, updatedList.size)
        }
    }

    internal data class CanonicalUnlockedClaimWitness(
        val sessionId: String,
        val admissionKey: String,
        val fireId: String,
        val alarmId: Long,
        val generation: Int,
        val revision: Int,
        val canonicalBaseTriggerMs: Long,
        val provenSnoozeRefireTimestamps: Set<Long> = emptySet(),
        val isTerminalCompleted: Boolean,
        val isSnoozedSession: Boolean,
        val isOccurrenceRearmedPending: Boolean,
        val hasNoOtherActiveSessionForAlarm: Boolean,
        val expectedClaimNonce: String? = null,
        val expectedRestoreEpoch: Long? = null,
        val expectedClaimGeneration: Int? = null,
        val liveCeAuthorityFence: (() -> Boolean)? = null
    ) {
        fun provesTrigger(scheduledAt: Long): Boolean {
            if (scheduledAt <= 0L) return false
            return scheduledAt == canonicalBaseTriggerMs || scheduledAt in provenSnoozeRefireTimestamps
        }
    }

    internal fun completeAndRetireUnlockedTerminal(
        context: Context,
        key: OutputOccurrenceKey,
        expectedNonce: String,
        outcome: LegacyTerminalOutcome
    ): Boolean {
        if (expectedNonce.isBlank()) return false
        synchronized(storageLock) {
            val currentRecords = when (val state = inspectStorageStateForKey(context, KEY_UNLOCKED_LEGACY_CLAIM)) {
                is LegacyClaimStorageState.ValidWithRecords -> state.records
                is LegacyClaimStorageState.Absent,
                is LegacyClaimStorageState.ValidEmpty,
                is LegacyClaimStorageState.Corrupt,
                is LegacyClaimStorageState.UnsupportedSchema -> return false
            }
            val existing = currentRecords.firstOrNull { it.key == key } ?: return false
            if (existing.state == LegacyClaimState.UNKNOWN || existing.state == LegacyClaimState.TERMINAL) {
                return false
            }
            if (existing.claimNonce != expectedNonce) {
                return false
            }
            val terminalCandidate = existing.copy(
                state = LegacyClaimState.TERMINAL,
                terminalOutcome = outcome
            )
            if (terminalCandidate.validate() != null) return false
            val remaining = currentRecords.filterNot { it.key == key }
            return retireClaimWithOptionalQuickLedgerLocked(
                context = context,
                keyName = KEY_UNLOCKED_LEGACY_CLAIM,
                key = key,
                remainingClaims = remaining,
                expectedRestoreEpoch = existing.restoreEpoch
            ) == null
        }
    }

    internal fun completeAndRetireRecoveredUnlockedTerminalWithCanonicalWitness(
        context: Context,
        key: OutputOccurrenceKey,
        witness: CanonicalUnlockedClaimWitness,
        outcome: LegacyTerminalOutcome
    ): Boolean {
        if (witness.sessionId.isBlank() ||
            witness.admissionKey.isBlank() ||
            witness.fireId.isBlank() ||
            witness.alarmId <= 0L ||
            witness.canonicalBaseTriggerMs <= 0L ||
            key.alarmId != witness.alarmId ||
            key.scheduledAt <= 0L
        ) {
            return false
        }
        val expectedClaimNonce = witness.expectedClaimNonce?.takeIf { it.isNotBlank() } ?: return false
        val expectedRestoreEpoch = witness.expectedRestoreEpoch?.takeIf { it > 0L } ?: return false
        val expectedClaimGeneration = witness.expectedClaimGeneration?.takeIf { it >= 0 } ?: return false
        val sessionEligible = when {
            witness.isTerminalCompleted -> true
            witness.isSnoozedSession && outcome == LegacyTerminalOutcome.CONSUMED_SNOOZED -> true
            else -> false
        }
        if (!sessionEligible ||
            witness.isOccurrenceRearmedPending ||
            !witness.hasNoOtherActiveSessionForAlarm ||
            !witness.provesTrigger(key.scheduledAt)
        ) {
            return false
        }
        if (com.sysadmindoc.alarmclock.data.backup.RestoreJournalCoordinator.hasUnresolvedJournalFile(context)) {
            return false
        }
        if (witness.liveCeAuthorityFence != null && !witness.liveCeAuthorityFence.invoke()) {
            return false
        }
        testBeforeRecoveredRetirementLockHook?.invoke()
        if (com.sysadmindoc.alarmclock.data.backup.RestoreJournalCoordinator.hasUnresolvedJournalFile(context)) {
            return false
        }
        if (witness.liveCeAuthorityFence != null && !witness.liveCeAuthorityFence.invoke()) {
            return false
        }

        synchronized(storageLock) {
            if (com.sysadmindoc.alarmclock.data.backup.RestoreJournalCoordinator.hasUnresolvedJournalFile(context)) {
                return false
            }
            when (val queueState = DirectBootAlarmCache.inspectQueueStorageState(context)) {
                is QueueStorageState.Absent,
                is QueueStorageState.ValidEmpty -> Unit
                is QueueStorageState.ValidWithItems -> {
                    if (queueState.items.any { it.alarmId == key.alarmId && it.triggerTime == key.scheduledAt }) {
                        return false
                    }
                }
                is QueueStorageState.Corrupt,
                is QueueStorageState.UnsupportedSchema -> return false
            }

            when (val ownerState = DirectBootDurableOwnerStore.read(context)) {
                is OwnerReadResult.Absent -> Unit
                is OwnerReadResult.Success -> {
                    if (DirectBootDurableOwnerStore.isOccurrenceProtectedByOwner(
                            owner = ownerState.owner,
                            alarmId = key.alarmId,
                            triggerTime = key.scheduledAt
                        )
                    ) {
                        return false
                    }
                }
                is OwnerReadResult.Corrupt,
                is OwnerReadResult.UnsupportedSchema -> return false
            }

            when (val ledgerState = DirectBootDeliveryLedger.readUnacknowledgedRecords(context)) {
                is LedgerStorageState.Absent,
                is LedgerStorageState.ValidEmpty -> Unit
                is LedgerStorageState.ValidWithRecords -> {
                    if (ledgerState.records.any {
                            it.alarmId == key.alarmId &&
                                it.triggerTime == key.scheduledAt &&
                                it.provenance != DirectBootDeliveryRecord.PROVENANCE_LEGACY_DELIVERY
                        }
                    ) {
                        return false
                    }
                }
                is LedgerStorageState.Corrupt,
                is LedgerStorageState.UnsupportedSchema -> return false
            }

            when (val missedState = DirectBootMissedStore.readUnacknowledgedRecords(context)) {
                is MissedStoreStorageState.Absent,
                is MissedStoreStorageState.ValidEmpty -> Unit
                is MissedStoreStorageState.ValidWithRecords -> {
                    if (missedState.records.any { it.alarmId == key.alarmId && it.triggerTime == key.scheduledAt }) {
                        return false
                    }
                }
                is MissedStoreStorageState.Corrupt,
                is MissedStoreStorageState.UnsupportedSchema,
                is MissedStoreStorageState.PersistenceUncertain -> return false
            }

            when (val witnessState = DirectBootFiredWitnessLedger.readWitnesses(context)) {
                is WitnessLedgerState.Absent,
                is WitnessLedgerState.ValidEmpty -> Unit
                is WitnessLedgerState.ValidWithRecords -> {
                    if (witnessState.records.any { it.alarmId == key.alarmId && it.triggerTime == key.scheduledAt }) {
                        return false
                    }
                }
                is WitnessLedgerState.Corrupt,
                is WitnessLedgerState.UnsupportedSchema -> return false
            }

            val currentRecords = when (val state = inspectStorageStateForKey(context, KEY_UNLOCKED_LEGACY_CLAIM)) {
                is LegacyClaimStorageState.ValidWithRecords -> state.records
                is LegacyClaimStorageState.Absent,
                is LegacyClaimStorageState.ValidEmpty,
                is LegacyClaimStorageState.Corrupt,
                is LegacyClaimStorageState.UnsupportedSchema -> return false
            }

            val matching = currentRecords.filter { it.key == key }
            if (matching.size != 1) return false
            val existing = matching.single()
            if (existing.state == LegacyClaimState.UNKNOWN || existing.state == LegacyClaimState.TERMINAL) {
                return false
            }
            if (existing.claimNonce.isBlank() || existing.claimNonce != expectedClaimNonce) {
                return false
            }
            if (existing.restoreEpoch == null || existing.restoreEpoch != expectedRestoreEpoch) {
                return false
            }
            if (existing.expectedGeneration == null || existing.expectedGeneration != expectedClaimGeneration) {
                return false
            }

            val terminalCandidate = existing.copy(
                state = LegacyClaimState.TERMINAL,
                terminalOutcome = outcome
            )
            if (terminalCandidate.validate() != null) return false

            val remaining = currentRecords.filterNot { it.key == key }
            return retireClaimWithOptionalQuickLedgerLocked(
                context = context,
                keyName = KEY_UNLOCKED_LEGACY_CLAIM,
                key = key,
                remainingClaims = remaining,
                expectedRestoreEpoch = expectedRestoreEpoch
            ) == null
        }
    }

    internal fun abortAndRetireUnlockedClaim(
        context: Context,
        key: OutputOccurrenceKey,
        expectedNonce: String,
        outcome: LegacyTerminalOutcome = LegacyTerminalOutcome.REJECTED_NO_OUTPUT
    ): Boolean = completeAndRetireUnlockedTerminal(context, key, expectedNonce, outcome)

    internal fun retireCompletedLegacyClaim(
        context: Context,
        key: OutputOccurrenceKey,
        keyName: String = KEY_LEGACY_CLAIM_STORE_PAYLOAD
    ): LegacyClaimRetirementResult {
        synchronized(storageLock) {
            val currentRecords = when (val state = inspectStorageStateForKey(context, keyName)) {
                is LegacyClaimStorageState.Absent,
                is LegacyClaimStorageState.ValidEmpty ->
                    return LegacyClaimRetirementResult.Rejected("No records to retire")
                is LegacyClaimStorageState.ValidWithRecords -> state.records
                is LegacyClaimStorageState.Corrupt ->
                    return LegacyClaimRetirementResult.Rejected("Storage corrupt: ${state.reason}")
                is LegacyClaimStorageState.UnsupportedSchema ->
                    return LegacyClaimRetirementResult.Rejected("Unsupported schema: ${state.foundVersion}")
            }
            val existing = currentRecords.firstOrNull { it.key == key }
                ?: return LegacyClaimRetirementResult.Rejected("Record not found for $key")
            if (existing.state != LegacyClaimState.TERMINAL) {
                return LegacyClaimRetirementResult.Rejected("Only TERMINAL claims may retire; found ${existing.state}")
            }
            val remaining = currentRecords.filterNot { it.key == key }
            retireClaimWithOptionalQuickLedgerLocked(
                context = context,
                keyName = keyName,
                key = key,
                remainingClaims = remaining,
                expectedRestoreEpoch = existing.restoreEpoch
            )?.let { failure ->
                return LegacyClaimRetirementResult.Rejected("Persistence failed during retirement: $failure")
            }
            return LegacyClaimRetirementResult.Retired(key, remaining.size)
        }
    }

    private fun retireClaimWithOptionalQuickLedgerLocked(
        context: Context,
        keyName: String,
        key: OutputOccurrenceKey,
        remainingClaims: List<LegacyClaimRecord>,
        expectedRestoreEpoch: Long? = null
    ): LegacyClaimWriteResult.RejectedPersistenceFailed? {
        if (key.refireCount == 0) {
            val ledgerRecords = when (val ledgerState = DirectBootDeliveryLedger.inspectStorageState(context)) {
                is LedgerStorageState.Absent,
                is LedgerStorageState.ValidEmpty -> emptyList()
                is LedgerStorageState.ValidWithRecords -> ledgerState.records
                is LedgerStorageState.Corrupt ->
                    return LegacyClaimWriteResult.RejectedPersistenceFailed("DeliveryLedger corrupt: ${ledgerState.reason}")
                is LedgerStorageState.UnsupportedSchema ->
                    return LegacyClaimWriteResult.RejectedPersistenceFailed("DeliveryLedger unsupported schema: ${ledgerState.foundVersion}")
            }
            val matchingQuickRecords = ledgerRecords.filter { rec ->
                rec.kind == DirectBootDeliveryRecord.KIND_QUICK &&
                    rec.alarmId == key.alarmId &&
                    rec.triggerTime == key.scheduledAt &&
                    rec.generation == 0 &&
                    rec.instanceToken.isEmpty() &&
                    rec.provenance == DirectBootDeliveryRecord.PROVENANCE_LEGACY_DELIVERY &&
                    (expectedRestoreEpoch == null || expectedRestoreEpoch <= 0L || rec.restoreEpoch == expectedRestoreEpoch) &&
                    DirectBootDeliveryRecord.isValidQuickRecordId(
                        recordId = rec.recordId,
                        alarmId = key.alarmId,
                        triggerTime = key.scheduledAt,
                        restoreEpoch = rec.restoreEpoch,
                        schemaVersion = rec.schemaVersion,
                        allowLegacyRead = true
                    )
            }
            if (matchingQuickRecords.size > 1) {
                return LegacyClaimWriteResult.RejectedPersistenceFailed(
                    "Ambiguous multiple Quick legacy ledger records (${matchingQuickRecords.size}) for $key"
                )
            }
            val matchingQuickLedger = matchingQuickRecords.singleOrNull()
            if (matchingQuickLedger != null) {
                val remainingLedger = ledgerRecords.filterNot { it.recordId == matchingQuickLedger.recordId }
                val claimPayload = serializeRecordsToJson(remainingClaims)
                val ledgerPayload = DirectBootDeliveryLedger.serializeRecordsToJson(remainingLedger)
                val p = prefs(context)
                val committed = try {
                    p.edit()
                        .putString(keyName, claimPayload)
                        .putString(DirectBootDeliveryLedger.KEY_DELIVERY_LEDGER_PAYLOAD, ledgerPayload)
                        .commit()
                } catch (e: Exception) {
                    return LegacyClaimWriteResult.RejectedPersistenceFailed("Atomic Quick retirement commit threw: ${e.message}")
                }
                if (!committed) {
                    return LegacyClaimWriteResult.RejectedPersistenceFailed("Atomic Quick retirement commit returned false")
                }
                val rbClaim = try {
                    if (keyName == KEY_LEGACY_CLAIM_STORE_PAYLOAD) readbackSeam(p) else p.getString(keyName, null)
                } catch (e: Exception) {
                    return LegacyClaimWriteResult.RejectedPersistenceFailed(
                        "Quick retirement claim readback threw: ${e.message}",
                        isReadbackMismatch = true
                    )
                }
                val rbLedger = try {
                    DirectBootDeliveryLedger.readbackSeam(p)
                } catch (e: Exception) {
                    return LegacyClaimWriteResult.RejectedPersistenceFailed(
                        "Quick retirement ledger readback threw: ${e.message}",
                        isReadbackMismatch = true
                    )
                }
                if (rbClaim != claimPayload || rbLedger != ledgerPayload) {
                    return LegacyClaimWriteResult.RejectedPersistenceFailed(
                        "Quick retirement dual-key readback mismatch",
                        isReadbackMismatch = true
                    )
                }
                return null
            }
        }
        return commitAndVerifyKey(context, keyName, remainingClaims)
    }

    internal fun markActiveClaimUnknownOnDestroy(
        context: Context,
        key: OutputOccurrenceKey,
        keyName: String
    ): Boolean {
        synchronized(storageLock) {
            val currentRecords = when (val state = inspectStorageStateForKey(context, keyName)) {
                is LegacyClaimStorageState.ValidWithRecords -> state.records
                is LegacyClaimStorageState.Absent,
                is LegacyClaimStorageState.ValidEmpty,
                is LegacyClaimStorageState.Corrupt,
                is LegacyClaimStorageState.UnsupportedSchema -> return false
            }
            val idx = currentRecords.indexOfFirst { it.key == key }
            if (idx < 0) return false
            val existing = currentRecords[idx]
            if (existing.state !in setOf(
                    LegacyClaimState.CLAIMED_RECEIVER,
                    LegacyClaimState.START_REQUESTED,
                    LegacyClaimState.SERVICE_ACCEPTED,
                    LegacyClaimState.OUTPUT_CLAIMING,
                    LegacyClaimState.OUTPUT_OBSERVED
                )
            ) {
                return false
            }
            val updatedRecord = existing.copy(
                state = LegacyClaimState.UNKNOWN,
                terminalOutcome = null
            )
            val updatedList = currentRecords.toMutableList().apply { set(idx, updatedRecord) }
            return commitAndVerifyKey(context, keyName, updatedList) == null
        }
    }

    internal fun commitQuickLegacyClaimAndLedgerAtomically(
        context: Context,
        alarmId: Long,
        scheduledAt: Long,
        source: LegacyClaimSource,
        claimNonce: String,
        processSessionToken: String,
        bootCount: Long,
        gateEnabled: Boolean,
        restoreEpoch: Long = 0L,
        expectedGeneration: Int? = null,
        claimRestoreEpoch: Long? = restoreEpoch.takeIf { it > 0L }
    ): QuickAtomicCommitResult {
        if (alarmId <= 0L || scheduledAt <= 0L || claimNonce.isBlank() || processSessionToken.isBlank() || bootCount < 0L) {
            return QuickAtomicCommitResult.Rejected("Invalid Quick occurrence or provenance")
        }
        if (claimRestoreEpoch != null && claimRestoreEpoch <= 0L) {
            return QuickAtomicCommitResult.Rejected("Invalid claimRestoreEpoch: $claimRestoreEpoch")
        }
        if (expectedGeneration != null && expectedGeneration < 0) {
            return QuickAtomicCommitResult.Rejected("Invalid expectedGeneration: $expectedGeneration")
        }
        val key = OutputOccurrenceKey(alarmId, scheduledAt, 0)
        synchronized(storageLock) {
            inspectV2CrossLaneBlockingLocked(
                context = context,
                alarmId = alarmId,
                triggerTime = scheduledAt,
                deliveryKind = DirectBootDeliveryRecord.KIND_QUICK,
                expectedRestoreEpoch = restoreEpoch
            )?.let {
                return QuickAtomicCommitResult.Rejected(it)
            }

            val ledgerRecords = when (val ledgerState = DirectBootDeliveryLedger.inspectStorageState(context)) {
                is LedgerStorageState.Absent,
                is LedgerStorageState.ValidEmpty -> emptyList()
                is LedgerStorageState.ValidWithRecords -> ledgerState.records
                is LedgerStorageState.Corrupt ->
                    return QuickAtomicCommitResult.Rejected("DeliveryLedger corrupt: ${ledgerState.reason}")
                is LedgerStorageState.UnsupportedSchema ->
                    return QuickAtomicCommitResult.Rejected("DeliveryLedger unsupported schema: ${ledgerState.foundVersion}")
            }
            if (ledgerRecords.size >= DirectBootDeliveryLedger.MAX_CAPACITY) {
                return QuickAtomicCommitResult.Rejected("DeliveryLedger capacity exhausted")
            }

            val gatedRecords = when (val gated = inspectStorageStateForKey(context, KEY_LEGACY_CLAIM_STORE_PAYLOAD)) {
                is LegacyClaimStorageState.Absent,
                is LegacyClaimStorageState.ValidEmpty -> emptyList()
                is LegacyClaimStorageState.ValidWithRecords -> gated.records
                is LegacyClaimStorageState.Corrupt ->
                    return QuickAtomicCommitResult.Rejected("Gated claim store corrupt: ${gated.reason}")
                is LegacyClaimStorageState.UnsupportedSchema ->
                    return QuickAtomicCommitResult.Rejected("Gated claim store unsupported schema: ${gated.foundVersion}")
            }
            val unlockedRecords = when (val unlocked = inspectStorageStateForKey(context, KEY_UNLOCKED_LEGACY_CLAIM)) {
                is LegacyClaimStorageState.Absent,
                is LegacyClaimStorageState.ValidEmpty -> emptyList()
                is LegacyClaimStorageState.ValidWithRecords -> unlocked.records
                is LegacyClaimStorageState.Corrupt ->
                    return QuickAtomicCommitResult.Rejected("Unlocked claim store corrupt: ${unlocked.reason}")
                is LegacyClaimStorageState.UnsupportedSchema ->
                    return QuickAtomicCommitResult.Rejected("Unlocked claim store unsupported schema: ${unlocked.foundVersion}")
            }
            if (gatedRecords.any { it.key == key } || unlockedRecords.any { it.key == key }) {
                return QuickAtomicCommitResult.Rejected("Quick occurrence $key already claimed")
            }

            val targetKey = if (gateEnabled) KEY_LEGACY_CLAIM_STORE_PAYLOAD else KEY_UNLOCKED_LEGACY_CLAIM
            val targetRecords = if (gateEnabled) gatedRecords else unlockedRecords
            if (targetRecords.size >= MAX_CAPACITY) {
                return QuickAtomicCommitResult.Rejected("Claim store at capacity ($MAX_CAPACITY)")
            }

            val ledgerRecord = DirectBootDeliveryRecord.createQuick(
                alarmId = alarmId,
                triggerTime = scheduledAt,
                deliveredAt = System.currentTimeMillis(),
                provenance = DirectBootDeliveryRecord.PROVENANCE_LEGACY_DELIVERY,
                restoreEpoch = restoreEpoch
            )
            if (ledgerRecords.any {
                    it.recordId == ledgerRecord.recordId ||
                        (it.kind == DirectBootDeliveryRecord.KIND_QUICK &&
                            it.alarmId == alarmId &&
                            it.triggerTime == scheduledAt &&
                            it.restoreEpoch == restoreEpoch)
                }
            ) {
                return QuickAtomicCommitResult.Rejected("Duplicate Quick ledger recordId ${ledgerRecord.recordId}")
            }
            val claimRecord = LegacyClaimRecord(
                alarmId = alarmId,
                scheduledAt = scheduledAt,
                refireCount = 0,
                source = source,
                claimNonce = claimNonce,
                processSessionToken = processSessionToken,
                bootCount = bootCount,
                state = LegacyClaimState.START_REQUESTED,
                restoreEpoch = claimRestoreEpoch,
                expectedGeneration = expectedGeneration
            )

            val ledgerPayload = DirectBootDeliveryLedger.serializeRecordsToJson(ledgerRecords + ledgerRecord)
            val claimPayload = serializeRecordsToJson(targetRecords + claimRecord)

            val p = prefs(context)
            val committed = try {
                p.edit()
                    .putString(DirectBootDeliveryLedger.KEY_DELIVERY_LEDGER_PAYLOAD, ledgerPayload)
                    .putString(targetKey, claimPayload)
                    .commit()
            } catch (e: Exception) {
                return QuickAtomicCommitResult.Rejected("Atomic Quick commit threw: ${e.message}")
            }
            if (!committed) {
                return QuickAtomicCommitResult.Rejected("Atomic Quick commit returned false")
            }
            val rbLedger = try {
                DirectBootDeliveryLedger.readbackSeam(p)
            } catch (e: Exception) {
                return QuickAtomicCommitResult.Rejected("Atomic Quick ledger readback threw: ${e.message}")
            }
            val rbClaim = try {
                if (targetKey == KEY_LEGACY_CLAIM_STORE_PAYLOAD) readbackSeam(p) else p.getString(targetKey, null)
            } catch (e: Exception) {
                return QuickAtomicCommitResult.Rejected("Atomic Quick claim readback threw: ${e.message}")
            }
            if (rbLedger != ledgerPayload || rbClaim != claimPayload) {
                return QuickAtomicCommitResult.Rejected("Atomic Quick commit readback mismatch")
            }
            return QuickAtomicCommitResult.Committed(claimNonce, ledgerRecord.recordId)
        }
    }

    internal fun serializeRecordsToJson(records: List<LegacyClaimRecord>): String {
        val root = JSONObject().apply {
            put("schemaVersion", CURRENT_SCHEMA_VERSION)
            val arr = JSONArray()
            records.forEach { arr.put(it.toJson()) }
            put("records", arr)
        }
        return root.toString()
    }

    private fun isTransitionAllowed(
        from: LegacyClaimState,
        to: LegacyClaimState,
        terminalOutcome: LegacyTerminalOutcome?
    ): Boolean {
        if (from == LegacyClaimState.TERMINAL) return false
        if (to == LegacyClaimState.TERMINAL) {
            if (terminalOutcome == null) return false
            if (from == LegacyClaimState.UNKNOWN) {
                return terminalOutcome == LegacyTerminalOutcome.RECONCILED_CE ||
                    terminalOutcome == LegacyTerminalOutcome.MIGRATED_RETIRED
            }
            return true
        }
        if (terminalOutcome != null) return false
        if (to == LegacyClaimState.UNKNOWN) return from != LegacyClaimState.UNKNOWN
        if (from == LegacyClaimState.UNKNOWN) return false

        fun rank(s: LegacyClaimState): Int = when (s) {
            LegacyClaimState.CLAIMED_RECEIVER -> 0
            LegacyClaimState.START_REQUESTED -> 1
            LegacyClaimState.SERVICE_ACCEPTED -> 2
            LegacyClaimState.OUTPUT_CLAIMING -> 3
            LegacyClaimState.OUTPUT_OBSERVED -> 4
            LegacyClaimState.TERMINAL, LegacyClaimState.UNKNOWN -> -1
        }
        return rank(to) > rank(from)
    }

    private fun commitAndVerify(
        context: Context,
        records: List<LegacyClaimRecord>
    ): LegacyClaimWriteResult.RejectedPersistenceFailed? =
        commitAndVerifyKey(context, KEY_LEGACY_CLAIM_STORE_PAYLOAD, records)

    private fun commitAndVerifyKey(
        context: Context,
        keyName: String,
        records: List<LegacyClaimRecord>
    ): LegacyClaimWriteResult.RejectedPersistenceFailed? {
        val encoded = serializeRecordsToJson(records)
        val prefs = prefs(context)
        val committed = try {
            if (keyName == KEY_LEGACY_CLAIM_STORE_PAYLOAD) {
                commitSeam(prefs, encoded)
            } else {
                prefs.edit().putString(keyName, encoded).commit()
            }
        } catch (e: Exception) {
            return LegacyClaimWriteResult.RejectedPersistenceFailed("commitSeam threw: ${e.message}")
        }
        if (!committed) {
            return LegacyClaimWriteResult.RejectedPersistenceFailed("commitSeam returned false")
        }
        val readback = try {
            if (keyName == KEY_LEGACY_CLAIM_STORE_PAYLOAD) {
                readbackSeam(prefs)
            } else {
                prefs.getString(keyName, null)
            }
        } catch (e: Exception) {
            return LegacyClaimWriteResult.RejectedPersistenceFailed("readbackSeam threw: ${e.message}", isReadbackMismatch = true)
        }
        if (readback != encoded) {
            return LegacyClaimWriteResult.RejectedPersistenceFailed("Readback mismatch after commit", isReadbackMismatch = true)
        }
        return null
    }
}
