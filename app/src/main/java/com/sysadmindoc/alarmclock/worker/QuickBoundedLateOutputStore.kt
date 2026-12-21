package com.sysadmindoc.alarmclock.worker

import android.content.Context
import android.content.SharedPreferences
import androidx.annotation.VisibleForTesting
import org.json.JSONArray
import org.json.JSONObject

/**
 * CE-backed durable state machine tracking KNO-166 bounded-late Quick alarm recovery
 * across admission, OS exact-refire registration, output onset, and completion.
 *
 * Design & fail-closed invariants:
 * - Stored in CE SharedPreferences ([PREFS_NAME]); never uses [DirectBootStorageLock].
 * - Never holds [storageLock] across Room, Bridge, or AlarmManager calls.
 * - Corrupt or unsupported-schema payloads fail closed without erasing disk data.
 * - Synchronous [SharedPreferences.Editor.commit] + exact string readback verification.
 * - Once [State.OS_SCHEDULED] / [State.OUTPUT_STARTED] / [State.COMPLETED] / [State.TERMINAL_FAILED],
 *   records never regress, preventing duplicate bounded-late output across closely spaced
 *   `PROCESS_START` and `ACTION_MY_PACKAGE_REPLACED` runs.
 */
object QuickBoundedLateOutputStore {

    const val PREFS_NAME = "quick_bounded_late_output_store"
    const val KEY_PAYLOAD = "quick_bounded_late_output_payload"
    const val CURRENT_SCHEMA_VERSION = 1
    const val MAX_CAPACITY = 64
    private const val MALFORMED_JSON_FALLBACK = "Malformed JSON payload"

    private val storageLock = Any()

    @VisibleForTesting
    internal var testCommitOverride: ((SharedPreferences.Editor) -> Boolean)? = null

    @VisibleForTesting
    internal var testReadbackOverride: ((String) -> String?)? = null

    @VisibleForTesting
    internal fun resetSeamsForTesting() {
        testCommitOverride = null
        testReadbackOverride = null
    }

    enum class State {
        PENDING_ADMISSION,
        PENDING_OS_SCHEDULE,
        OS_SCHEDULED,
        OUTPUT_STARTED,
        COMPLETED,
        TERMINAL_FAILED
    }

    data class Record(
        val alarmId: Long,
        val triggerEpochMs: Long,
        val fireId: String,
        val state: State,
        val sessionId: String = "",
        val sessionVersion: Long = 0L,
        val entrySource: String = "",
        val admittedAtWallMs: Long = 0L,
        val osScheduledAtWallMs: Long = 0L,
        val outputStartedAtWallMs: Long = 0L,
        val completedAtWallMs: Long = 0L,
        val failureReason: String = "",
        val osScheduleAttempts: Int = 0
    ) {
        fun matchesOccurrence(alarmId: Long, triggerEpochMs: Long, fireId: String): Boolean =
            this.alarmId == alarmId &&
                this.triggerEpochMs == triggerEpochMs &&
                this.fireId == fireId

        fun toJson(): JSONObject = JSONObject().apply {
            put("alarmId", alarmId)
            put("triggerEpochMs", triggerEpochMs)
            put("fireId", fireId)
            put("state", state.name)
            if (sessionId.isNotBlank()) put("sessionId", sessionId)
            if (sessionVersion > 0L) put("sessionVersion", sessionVersion)
            if (entrySource.isNotBlank()) put("entrySource", entrySource)
            if (admittedAtWallMs > 0L) put("admittedAtWallMs", admittedAtWallMs)
            if (osScheduledAtWallMs > 0L) put("osScheduledAtWallMs", osScheduledAtWallMs)
            if (outputStartedAtWallMs > 0L) put("outputStartedAtWallMs", outputStartedAtWallMs)
            if (completedAtWallMs > 0L) put("completedAtWallMs", completedAtWallMs)
            if (failureReason.isNotBlank()) put("failureReason", failureReason)
            if (osScheduleAttempts > 0) put("osScheduleAttempts", osScheduleAttempts)
        }

        companion object {
            fun fromJson(json: JSONObject): Record {
                val alarmId = json.getLong("alarmId")
                val triggerEpochMs = json.getLong("triggerEpochMs")
                val fireId = json.getString("fireId")
                val state = State.valueOf(json.getString("state"))
                require(alarmId > 0L) { "alarmId must be positive" }
                require(triggerEpochMs > 0L) { "triggerEpochMs must be positive" }
                require(fireId.isNotBlank()) { "fireId must not be blank" }
                return Record(
                    alarmId = alarmId,
                    triggerEpochMs = triggerEpochMs,
                    fireId = fireId,
                    state = state,
                    sessionId = json.optString("sessionId", ""),
                    sessionVersion = json.optLong("sessionVersion", 0L),
                    entrySource = json.optString("entrySource", ""),
                    admittedAtWallMs = json.optLong("admittedAtWallMs", 0L),
                    osScheduledAtWallMs = json.optLong("osScheduledAtWallMs", 0L),
                    outputStartedAtWallMs = json.optLong("outputStartedAtWallMs", 0L),
                    completedAtWallMs = json.optLong("completedAtWallMs", 0L),
                    failureReason = json.optString("failureReason", ""),
                    osScheduleAttempts = json.optInt("osScheduleAttempts", 0)
                )
            }
        }
    }

    sealed class StorageState {
        data object Absent : StorageState()
        data object ValidEmpty : StorageState()
        data class ValidWithRecords(val records: List<Record>) : StorageState()
        data class Corrupt(val reason: String) : StorageState()
        data class UnsupportedSchema(val foundVersion: Int, val expectedVersion: Int) : StorageState()
    }

    sealed class MutationResult {
        data class Committed(val record: Record) : MutationResult()
        data class Unchanged(val existing: Record?) : MutationResult()
        data class BlockedCorrupt(val reason: String) : MutationResult()
        data class BlockedUnsupportedSchema(val foundVersion: Int, val expectedVersion: Int) : MutationResult()
        data class PersistenceFailed(val reason: String) : MutationResult()
    }

    fun inspectStorageState(context: Context): StorageState {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        synchronized(storageLock) {
            return readStateLocked(prefs)
        }
    }

    fun findMatchingRecord(
        context: Context,
        alarmId: Long,
        triggerEpochMs: Long,
        fireId: String
    ): Pair<StorageState, Record?> {
        val state = inspectStorageState(context)
        val match = when (state) {
            is StorageState.ValidWithRecords -> state.records.firstOrNull {
                it.matchesOccurrence(alarmId, triggerEpochMs, fireId)
            }
            else -> null
        }
        return state to match
    }

    fun recordPendingAdmission(
        context: Context,
        alarmId: Long,
        triggerEpochMs: Long,
        fireId: String,
        entrySource: String,
        nowWallMs: Long
    ): MutationResult {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        synchronized(storageLock) {
            val current = when (val state = readStateLocked(prefs)) {
                is StorageState.Absent, StorageState.ValidEmpty -> emptyList()
                is StorageState.ValidWithRecords -> state.records
                is StorageState.Corrupt -> return MutationResult.BlockedCorrupt(state.reason)
                is StorageState.UnsupportedSchema ->
                    return MutationResult.BlockedUnsupportedSchema(state.foundVersion, state.expectedVersion)
            }
            val existing = current.firstOrNull { it.matchesOccurrence(alarmId, triggerEpochMs, fireId) }
            if (existing != null) {
                return MutationResult.Unchanged(existing)
            }
            val record = Record(
                alarmId = alarmId,
                triggerEpochMs = triggerEpochMs,
                fireId = fireId,
                state = State.PENDING_ADMISSION,
                entrySource = entrySource,
                admittedAtWallMs = nowWallMs
            )
            val updated = trimIfNeeded(current + record)
                ?: return MutationResult.PersistenceFailed("QuickBoundedLateOutputStore capacity exhausted")
            return persistRecordsLocked(prefs, updated, record)
        }
    }

    fun clearPendingAdmissionIfUncommitted(
        context: Context,
        alarmId: Long,
        triggerEpochMs: Long,
        fireId: String
    ): Boolean {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        synchronized(storageLock) {
            val current = when (val state = readStateLocked(prefs)) {
                is StorageState.ValidWithRecords -> state.records
                else -> return false
            }
            val existing = current.firstOrNull { it.matchesOccurrence(alarmId, triggerEpochMs, fireId) }
                ?: return false
            if (existing.state != State.PENDING_ADMISSION) {
                return false
            }
            val updated = current.filterNot { it.matchesOccurrence(alarmId, triggerEpochMs, fireId) }
            return persistRecordsLocked(prefs, updated, existing) is MutationResult.Committed
        }
    }

    fun markPendingOsSchedule(
        context: Context,
        alarmId: Long,
        triggerEpochMs: Long,
        fireId: String,
        sessionId: String,
        sessionVersion: Long,
        entrySource: String,
        nowWallMs: Long
    ): MutationResult {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        synchronized(storageLock) {
            val current = when (val state = readStateLocked(prefs)) {
                is StorageState.Absent, StorageState.ValidEmpty -> emptyList()
                is StorageState.ValidWithRecords -> state.records
                is StorageState.Corrupt -> return MutationResult.BlockedCorrupt(state.reason)
                is StorageState.UnsupportedSchema ->
                    return MutationResult.BlockedUnsupportedSchema(state.foundVersion, state.expectedVersion)
            }
            val existing = current.firstOrNull { it.matchesOccurrence(alarmId, triggerEpochMs, fireId) }
            if (sessionId.isBlank() || sessionVersion <= 0L) {
                return MutationResult.Unchanged(existing)
            }
            if (existing != null) {
                if (existing.state !in setOf(State.PENDING_ADMISSION, State.PENDING_OS_SCHEDULE)) {
                    return MutationResult.Unchanged(existing)
                }
                if (existing.state == State.PENDING_OS_SCHEDULE) {
                    if (existing.sessionId.isNotBlank() &&
                        (existing.sessionId != sessionId || existing.sessionVersion != sessionVersion)
                    ) {
                        return MutationResult.Unchanged(existing)
                    }
                    if (existing.sessionId == sessionId &&
                        existing.sessionVersion == sessionVersion &&
                        existing.entrySource.isNotBlank()
                    ) {
                        return MutationResult.Unchanged(existing)
                    }
                }
            }
            val newRec = (existing ?: Record(
                alarmId = alarmId,
                triggerEpochMs = triggerEpochMs,
                fireId = fireId,
                state = State.PENDING_OS_SCHEDULE,
                entrySource = entrySource,
                admittedAtWallMs = nowWallMs
            )).copy(
                state = State.PENDING_OS_SCHEDULE,
                sessionId = sessionId,
                sessionVersion = sessionVersion,
                entrySource = existing?.entrySource?.takeIf { it.isNotBlank() } ?: entrySource,
                admittedAtWallMs = existing?.admittedAtWallMs?.takeIf { it > 0L } ?: nowWallMs
            )
            val without = current.filterNot { it.matchesOccurrence(alarmId, triggerEpochMs, fireId) }
            val updated = trimIfNeeded(without + newRec)
                ?: return MutationResult.PersistenceFailed("QuickBoundedLateOutputStore capacity exhausted")
            return persistRecordsLocked(prefs, updated, newRec)
        }
    }

    fun markOsScheduled(
        context: Context,
        alarmId: Long,
        triggerEpochMs: Long,
        fireId: String,
        sessionId: String,
        sessionVersion: Long,
        entrySource: String,
        nowWallMs: Long
    ): MutationResult {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        synchronized(storageLock) {
            val current = when (val state = readStateLocked(prefs)) {
                is StorageState.Absent, StorageState.ValidEmpty -> emptyList()
                is StorageState.ValidWithRecords -> state.records
                is StorageState.Corrupt -> return MutationResult.BlockedCorrupt(state.reason)
                is StorageState.UnsupportedSchema ->
                    return MutationResult.BlockedUnsupportedSchema(state.foundVersion, state.expectedVersion)
            }
            val existing = current.firstOrNull { it.matchesOccurrence(alarmId, triggerEpochMs, fireId) }
                ?: return MutationResult.Unchanged(null)
            if (sessionId.isBlank() || sessionVersion <= 0L) {
                return MutationResult.Unchanged(existing)
            }
            if (existing.state !in setOf(State.PENDING_ADMISSION, State.PENDING_OS_SCHEDULE)) {
                return MutationResult.Unchanged(existing)
            }
            if (existing.sessionId.isNotBlank() &&
                (existing.sessionId != sessionId || existing.sessionVersion != sessionVersion)
            ) {
                return MutationResult.Unchanged(existing)
            }
            val newRec = existing.copy(
                state = State.OS_SCHEDULED,
                sessionId = sessionId,
                sessionVersion = sessionVersion,
                entrySource = existing.entrySource.ifBlank { entrySource },
                osScheduledAtWallMs = nowWallMs,
                failureReason = ""
            )
            val updated = current.map {
                if (it.matchesOccurrence(alarmId, triggerEpochMs, fireId)) newRec else it
            }
            return persistRecordsLocked(prefs, updated, newRec)
        }
    }

    fun recordOsScheduleAttemptFailure(
        context: Context,
        alarmId: Long,
        triggerEpochMs: Long,
        fireId: String,
        sessionId: String,
        sessionVersion: Long,
        reason: String,
        terminal: Boolean,
        nowWallMs: Long
    ): MutationResult {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        synchronized(storageLock) {
            val current = when (val state = readStateLocked(prefs)) {
                is StorageState.ValidWithRecords -> state.records
                is StorageState.Absent, StorageState.ValidEmpty -> return MutationResult.Unchanged(null)
                is StorageState.Corrupt -> return MutationResult.BlockedCorrupt(state.reason)
                is StorageState.UnsupportedSchema ->
                    return MutationResult.BlockedUnsupportedSchema(state.foundVersion, state.expectedVersion)
            }
            val existing = current.firstOrNull { it.matchesOccurrence(alarmId, triggerEpochMs, fireId) }
                ?: return MutationResult.Unchanged(null)
            if (existing.state in setOf(State.OS_SCHEDULED, State.OUTPUT_STARTED, State.COMPLETED, State.TERMINAL_FAILED)) {
                return MutationResult.Unchanged(existing)
            }
            val newRec = existing.copy(
                state = if (terminal) State.TERMINAL_FAILED else State.PENDING_OS_SCHEDULE,
                sessionId = existing.sessionId.ifBlank { sessionId },
                sessionVersion = if (existing.sessionVersion > 0L) existing.sessionVersion else sessionVersion,
                osScheduleAttempts = existing.osScheduleAttempts + 1,
                failureReason = reason,
                completedAtWallMs = if (terminal) nowWallMs else existing.completedAtWallMs
            )
            val updated = current.map {
                if (it.matchesOccurrence(alarmId, triggerEpochMs, fireId)) newRec else it
            }
            return persistRecordsLocked(prefs, updated, newRec)
        }
    }

    fun markOutputStartedIfPresent(
        context: Context,
        alarmId: Long,
        triggerEpochMs: Long,
        fireId: String,
        sessionId: String?,
        nowWallMs: Long
    ): MutationResult {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        synchronized(storageLock) {
            val current = when (val state = readStateLocked(prefs)) {
                is StorageState.ValidWithRecords -> state.records
                is StorageState.Absent, StorageState.ValidEmpty -> return MutationResult.Unchanged(null)
                is StorageState.Corrupt -> return MutationResult.BlockedCorrupt(state.reason)
                is StorageState.UnsupportedSchema ->
                    return MutationResult.BlockedUnsupportedSchema(state.foundVersion, state.expectedVersion)
            }
            val existing = current.firstOrNull {
                it.matchesOccurrence(alarmId, triggerEpochMs, fireId) ||
                    (!sessionId.isNullOrBlank() && it.sessionId == sessionId)
            } ?: return MutationResult.Unchanged(null)
            if (existing.sessionId.isNotBlank() &&
                !sessionId.isNullOrBlank() &&
                existing.sessionId != sessionId
            ) {
                return MutationResult.Unchanged(existing)
            }
            if (existing.state !in setOf(State.PENDING_ADMISSION, State.PENDING_OS_SCHEDULE, State.OS_SCHEDULED)) {
                return MutationResult.Unchanged(existing)
            }
            val newRec = existing.copy(
                state = State.OUTPUT_STARTED,
                outputStartedAtWallMs = nowWallMs
            )
            val updated = current.map { if (it === existing) newRec else it }
            return persistRecordsLocked(prefs, updated, newRec)
        }
    }

    fun markCompletedIfPresent(
        context: Context,
        alarmId: Long,
        triggerEpochMs: Long,
        fireId: String,
        sessionId: String?,
        nowWallMs: Long
    ): MutationResult {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        synchronized(storageLock) {
            val current = when (val state = readStateLocked(prefs)) {
                is StorageState.ValidWithRecords -> state.records
                is StorageState.Absent, StorageState.ValidEmpty -> return MutationResult.Unchanged(null)
                is StorageState.Corrupt -> return MutationResult.BlockedCorrupt(state.reason)
                is StorageState.UnsupportedSchema ->
                    return MutationResult.BlockedUnsupportedSchema(state.foundVersion, state.expectedVersion)
            }
            val existing = current.firstOrNull {
                it.matchesOccurrence(alarmId, triggerEpochMs, fireId) ||
                    (!sessionId.isNullOrBlank() && it.sessionId == sessionId)
            } ?: return MutationResult.Unchanged(null)
            if (existing.sessionId.isNotBlank() &&
                !sessionId.isNullOrBlank() &&
                existing.sessionId != sessionId
            ) {
                return MutationResult.Unchanged(existing)
            }
            if (existing.state == State.COMPLETED) {
                return MutationResult.Unchanged(existing)
            }
            val newRec = existing.copy(
                state = State.COMPLETED,
                completedAtWallMs = nowWallMs
            )
            val updated = current.map { if (it === existing) newRec else it }
            return persistRecordsLocked(prefs, updated, newRec)
        }
    }

    private fun readStateLocked(prefs: SharedPreferences): StorageState {
        if (!prefs.contains(KEY_PAYLOAD)) {
            return StorageState.Absent
        }
        val raw = try {
            prefs.getString(KEY_PAYLOAD, null)
        } catch (e: ClassCastException) {
            return StorageState.Corrupt("Payload is not a string: ${e.message}")
        }
        if (raw.isNullOrBlank()) {
            return StorageState.Corrupt("Payload key exists but value is empty")
        }
        return try {
            val root = JSONObject(raw)
            if (!root.has("schemaVersion")) {
                return StorageState.Corrupt("Missing schemaVersion field")
            }
            val schemaVersion = root.getInt("schemaVersion")
            if (schemaVersion != CURRENT_SCHEMA_VERSION) {
                return StorageState.UnsupportedSchema(schemaVersion, CURRENT_SCHEMA_VERSION)
            }
            if (!root.has("records")) {
                return StorageState.Corrupt("Missing records array")
            }
            val arr = root.getJSONArray("records")
            if (arr.length() == 0) {
                return StorageState.ValidEmpty
            }
            val list = ArrayList<Record>(arr.length())
            for (i in 0 until arr.length()) {
                list.add(Record.fromJson(arr.getJSONObject(i)))
            }
            StorageState.ValidWithRecords(list)
        } catch (e: Exception) {
            StorageState.Corrupt(e.message ?: MALFORMED_JSON_FALLBACK)
        }
    }

    private fun trimIfNeeded(records: List<Record>): List<Record>? {
        if (records.size <= MAX_CAPACITY) return records
        val active = records.filter {
            it.state != State.COMPLETED && it.state != State.TERMINAL_FAILED
        }
        if (active.size > MAX_CAPACITY) {
            return null
        }
        val terminalKeepCount = MAX_CAPACITY - active.size
        val terminalKept = records
            .filter { it.state == State.COMPLETED || it.state == State.TERMINAL_FAILED }
            .takeLast(terminalKeepCount)
        return terminalKept + active
    }

    private fun persistRecordsLocked(
        prefs: SharedPreferences,
        records: List<Record>,
        targetRecord: Record
    ): MutationResult {
        val payload = JSONObject().apply {
            put("schemaVersion", CURRENT_SCHEMA_VERSION)
            val arr = JSONArray()
            records.forEach { arr.put(it.toJson()) }
            put("records", arr)
        }.toString()

        val editor = prefs.edit().putString(KEY_PAYLOAD, payload)
        val committed = try {
            testCommitOverride?.invoke(editor) ?: editor.commit()
        } catch (e: Exception) {
            return MutationResult.PersistenceFailed("commit threw ${e.javaClass.simpleName}: ${e.message}")
        }
        if (!committed) {
            return MutationResult.PersistenceFailed("SharedPreferences.Editor.commit() returned false")
        }
        val readback = testReadbackOverride?.invoke(payload) ?: prefs.getString(KEY_PAYLOAD, null)
        if (readback != payload) {
            return MutationResult.PersistenceFailed("Readback mismatch after commit")
        }
        return MutationResult.Committed(targetRecord)
    }
}
