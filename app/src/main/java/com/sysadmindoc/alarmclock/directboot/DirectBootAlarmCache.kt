package com.sysadmindoc.alarmclock.directboot

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.text.format.DateFormat
import android.util.Log
import androidx.annotation.VisibleForTesting
import com.sysadmindoc.alarmclock.BuildConfig
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.util.AlarmTimeFormatter
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject

object DirectBootAlarmCache {
    private const val TAG = "DirectBootAlarmCache"
    private const val PREFS_NAME = "direct_boot_next_alarm"
    private const val KEY_SCHEMA_VERSION = "schema_version"
    private const val KEY_ALARM_ID = "alarm_id"
    private const val KEY_TRIGGER_TIME = "trigger_time"
    private const val KEY_LABEL = "label"
    private const val KEY_TIME_LABEL = "time_label"
    private const val KEY_PLAY_DEFAULT_SOUND = "play_default_sound"
    private const val KEY_VIBRATION_ENABLED = "vibration_enabled"
    private const val KEY_V1_GENERATION = "v1_alarm_generation"
    private const val KEY_V1_ARMED_OCCURRENCE = "v1_armed_occurrence"
    private const val KEY_UPDATED_AT = "updated_at"
    private const val KEY_TIMEZONE_POLICY = "timezone_policy"
    private const val KEY_FIXED_TIMEZONE_ID = "fixed_timezone_id"
    private const val KEY_FIRED_ALARM_ID = "fired_alarm_id"
    private const val KEY_FIRED_TRIGGER_TIME = "fired_trigger_time"
    private const val KEY_FIRED_AT = "fired_at"
    private const val KEY_FIRED_OUTPUT_STATUS = "fired_output_status"
    private const val DIRECT_BOOT_SHOW_REQUEST_CODE = 91_700

    internal const val OUTPUT_STATUS_UNKNOWN = "OUTPUT_STATUS_UNKNOWN"
    internal const val OUTPUT_START_ACCEPTED = "OUTPUT_START_ACCEPTED"
    internal const val PARTIAL_OUTPUT_ACCEPTED = "PARTIAL_OUTPUT_ACCEPTED"
    internal const val OUTPUT_NO_OUTPUT_REQUESTED = "NO_OUTPUT_REQUESTED"
    internal const val OUTPUT_START_FAILED = "OUTPUT_START_FAILED"
    private val APPROVED_OUTPUT_STATUSES = setOf(
        OUTPUT_STATUS_UNKNOWN,
        OUTPUT_START_ACCEPTED,
        PARTIAL_OUTPUT_ACCEPTED,
        OUTPUT_NO_OUTPUT_REQUESTED,
        OUTPUT_START_FAILED
    )

    @Volatile
    private var pendingUncertainFiredMarkerClear: FiredOneShotMarkerMatch? = null

    @VisibleForTesting
    internal var firedMarkerCommitSeam: (SharedPreferences.Editor) -> Boolean = { editor ->
        editor.commit()
    }

    @VisibleForTesting
    internal var firedMarkerPrefsReadSeam: ((Context) -> SharedPreferences)? = null

    @VisibleForTesting
    internal fun resetFiredMarkerSeamsForTesting() {
        synchronized(DirectBootStorageLock.lock) {
            pendingUncertainFiredMarkerClear = null
        }
        firedMarkerCommitSeam = { editor -> editor.commit() }
        firedMarkerPrefsReadSeam = null
    }

    const val KEY_QUEUE_PAYLOAD = "direct_boot_queue_payload"
    const val QUEUE_MAX_CAPACITY = 5

    const val KEY_D4_ISOLATED_CAPABILITY = "d4_isolated_capability_grant"
    private const val D4_SCHEMA_VERSION = 1
    private const val D4_TEST_SUITE_TAG = "D4_REAL_OS_FBE"
    private const val D4_ALARM_ID_1 = 9996L
    private const val D4_ALARM_ID_2 = 9999L
    private const val D4_MAX_TTL_MS = 30L * 60_000L

    @VisibleForTesting
    internal var bootCountProvider: (Context) -> Int? = { ctx ->
        try {
            Settings.Global.getInt(ctx.contentResolver, Settings.Global.BOOT_COUNT)
        } catch (_: Throwable) {
            null
        }
    }

    private val defaultD4Clock: () -> Long = { System.currentTimeMillis() }

    @VisibleForTesting
    internal var d4ClockProvider: () -> Long = defaultD4Clock

    @VisibleForTesting
    internal var d4DebugBuildProvider: () -> Boolean = { BuildConfig.DEBUG }

    @VisibleForTesting
    internal fun resetD4TestingSeams() {
        bootCountProvider = { ctx ->
            try {
                Settings.Global.getInt(ctx.contentResolver, Settings.Global.BOOT_COUNT)
            } catch (_: Throwable) {
                null
            }
        }
        d4ClockProvider = defaultD4Clock
        d4DebugBuildProvider = { BuildConfig.DEBUG }
    }

    fun saveIfEarlier(
        context: Context,
        alarm: Alarm,
        triggerTime: Long,
        now: Long = System.currentTimeMillis()
    ) {
        if (triggerTime <= now || alarm.id <= 0L) return

        val snapshot = DirectBootAlarmSnapshot.fromAlarm(
            alarm = alarm,
            triggerTime = triggerTime,
            timeLabel = formatTriggerTime(context, triggerTime),
            now = now
        )
        val protectedContext = protectedContext(context)
        synchronized(DirectBootStorageLock.lock) {
            val current = readLocked(protectedContext)
            if (current == null ||
                !current.isSchedulable(now) ||
                current.alarmId == snapshot.alarmId ||
                snapshot.triggerTime < current.triggerTime
            ) {
                writeLocked(protectedContext, snapshot)
            }
        }
    }

    fun clear(context: Context) {
        synchronized(DirectBootStorageLock.lock) {
            clearLocked(context)
            prefs(context).edit().remove(KEY_V1_ARMED_OCCURRENCE).commit()
        }
    }

    /**
     * Identity of the V1 fallback handed to AlarmManager. It is kept apart from the single snapshot
     * slot because that slot is rewritten, for another alarm or for the next occurrence, while this
     * reservation may still be the only one that will ring. Cancelling or firing it removes it.
     */
    internal fun readArmedFallback(context: Context): DirectBootAlarmSnapshot? =
        synchronized(DirectBootStorageLock.lock) { readArmedFallbackLocked(context) }

    private fun readArmedFallbackLocked(context: Context): DirectBootAlarmSnapshot? {
        val stored = try {
            prefs(context).getString(KEY_V1_ARMED_OCCURRENCE, null)
        } catch (_: ClassCastException) {
            null
        } ?: return null
        val parts = stored.split(':')
        val alarmId = parts.getOrNull(0)?.toLongOrNull()?.takeIf { it > 0L } ?: return null
        val triggerTime = parts.getOrNull(1)?.toLongOrNull()?.takeIf { it > 0L } ?: return null
        val generation = parts.getOrNull(2)?.toIntOrNull()?.takeIf { it >= 0 } ?: return null
        return occurrenceIdentity(alarmId, triggerTime, generation).takeIf { parts.size == 3 }
    }

    private fun armedValue(snapshot: DirectBootAlarmSnapshot): String =
        "${snapshot.alarmId}:${snapshot.triggerTime}:${snapshot.generation}"

    private fun occurrenceIdentity(alarmId: Long, triggerTime: Long, generation: Int) = DirectBootAlarmSnapshot(
        alarmId = alarmId,
        triggerTime = triggerTime,
        label = "",
        timeLabel = "",
        playDefaultSound = false,
        vibrationEnabled = false,
        updatedAt = 0L,
        generation = generation
    )

    /** True only for the exact fallback this app armed, unless the slot already holds a newer generation of it. */
    internal fun isArmedFallback(context: Context, alarmId: Long, triggerTime: Long, occurrence: Uri?): Boolean =
        synchronized(DirectBootStorageLock.lock) {
            val armed = readArmedFallbackLocked(context) ?: return@synchronized false
            val slot = readLocked(context)
            armed.alarmId == alarmId && armed.triggerTime == triggerTime &&
                DirectBootAlarmReceiver.occurrenceUri(armed) == occurrence &&
                (slot == null || slot.alarmId != alarmId || slot.generation <= armed.generation)
        }

    private fun clearLocked(context: Context) {
        prefs(context).edit()
            .remove(KEY_SCHEMA_VERSION)
            .remove(KEY_ALARM_ID)
            .remove(KEY_TRIGGER_TIME)
            .remove(KEY_LABEL)
            .remove(KEY_TIME_LABEL)
            .remove(KEY_PLAY_DEFAULT_SOUND)
            .remove(KEY_VIBRATION_ENABLED)
            .remove(KEY_UPDATED_AT).remove(KEY_V1_GENERATION)
            .remove(KEY_TIMEZONE_POLICY)
            .remove(KEY_FIXED_TIMEZONE_ID)
            .commit()
    }

    internal enum class DirectBootV1RemoveStatus {
        CLEARED,
        NOT_MATCHED,
        FAILED_UNKNOWN,
        PRESERVED_CONCURRENT_DRIFT
    }

    internal data class DirectBootV1RemoveOutcome(
        val status: DirectBootV1RemoveStatus,
        val cancelResult: DirectBootFallbackCancelResult
    )

    internal enum class DirectBootV1SaveStatus {
        SAVED,
        ALREADY_PRESENT,
        INVALID_INPUT,
        PERSIST_FAILED
    }

    internal fun saveIfSnapshotAbsent(
        context: Context,
        alarm: Alarm,
        triggerTime: Long,
        now: Long = System.currentTimeMillis()
    ): Boolean = saveIfSnapshotAbsentWithStatus(
        context = context,
        alarm = alarm,
        triggerTime = triggerTime,
        now = now
    ) == DirectBootV1SaveStatus.SAVED

    internal fun saveIfSnapshotAbsentWithStatus(
        context: Context,
        alarm: Alarm,
        triggerTime: Long,
        now: Long = System.currentTimeMillis()
    ): DirectBootV1SaveStatus {
        if (triggerTime <= now || alarm.id <= 0L) return DirectBootV1SaveStatus.INVALID_INPUT

        val snapshot = DirectBootAlarmSnapshot.fromAlarm(
            alarm = alarm,
            triggerTime = triggerTime,
            timeLabel = formatTriggerTime(context, triggerTime),
            now = now
        )
        val protectedContext = protectedContext(context)
        return synchronized(DirectBootStorageLock.lock) {
            if (readLocked(protectedContext) != null) {
                DirectBootV1SaveStatus.ALREADY_PRESENT
            } else if (writeLocked(protectedContext, snapshot)) {
                DirectBootV1SaveStatus.SAVED
            } else {
                Log.w(
                    TAG,
                    "Direct-Boot V1 snapshot persistence failed (SharedPreferences.commit() returned false) for alarm ${alarm.id}"
                )
                DirectBootV1SaveStatus.PERSIST_FAILED
            }
        }
    }

    fun removeIfMatches(context: Context, alarmId: Long) {
        removeIfMatchesWithResult(context, alarmId)
    }

    /**
     * C7-R1 Slice 0 cancellation persistence & snapshot-drift containment.
     *
     * - Preserves V1 Snapshot, Fired Witness, and V2 Stores when OS cancellation returns
     *   [DirectBootFallbackCancelResult.CancelFailedUnknown].
     * - After OS cancellation confirms [DirectBootFallbackCancelResult.isCancelledOrAbsent],
     *   re-reads under [DirectBootStorageLock.lock] and clears ONLY when the full
     *   [DirectBootAlarmSnapshot] equals the pre-IPC snapshot (not merely matching alarmId).
     * - Bind cancellation to the snapshot captured before IPC, including same-time replacements.
     */
    fun removeIfMatchesWithResult(
        context: Context,
        alarmId: Long
    ): DirectBootFallbackCancelResult = removeIfMatchesWithOutcome(context, alarmId).cancelResult

    internal fun removeIfMatchesWithOutcome(
        context: Context,
        alarmId: Long,
        expected: DirectBootAlarmSnapshot? = read(context)?.takeIf { it.alarmId == alarmId }
    ): DirectBootV1RemoveOutcome {
        val protectedContext = protectedContext(context)
        val preSnapshot = synchronized(DirectBootStorageLock.lock) {
            readLocked(protectedContext)?.takeIf { it.alarmId == alarmId && it == expected }
        } ?: return DirectBootV1RemoveOutcome(
            status = DirectBootV1RemoveStatus.NOT_MATCHED,
            cancelResult = DirectBootFallbackCancelResult.NoExistingPendingIntent(alarmId)
        )

        val cancelResult = cancelSnapshot(protectedContext, preSnapshot)
        if (cancelResult is DirectBootFallbackCancelResult.CancelFailedUnknown) {
            Log.w(
                TAG,
                "Preserving Direct-Boot snapshot for alarm $alarmId after CancelFailedUnknown (OS state UNKNOWN)",
                cancelResult.cause
            )
            return DirectBootV1RemoveOutcome(
                status = DirectBootV1RemoveStatus.FAILED_UNKNOWN,
                cancelResult = cancelResult
            )
        }

        val status = synchronized(DirectBootStorageLock.lock) {
            val postSnapshot = readLocked(protectedContext)
            when {
                postSnapshot == preSnapshot -> {
                    clearLocked(protectedContext)
                    DirectBootV1RemoveStatus.CLEARED
                }
                postSnapshot != null -> {
                    Log.i(
                        TAG,
                        "Preserving updated Direct-Boot snapshot for alarm $alarmId after concurrent drift during removal"
                    )
                    DirectBootV1RemoveStatus.PRESERVED_CONCURRENT_DRIFT
                }
                else -> DirectBootV1RemoveStatus.NOT_MATCHED
            }
        }
        return DirectBootV1RemoveOutcome(status = status, cancelResult = cancelResult)
    }

    /**
     * Legacy compatibility entrypoint. Returns `true` ONLY when OS exact registration
     * (`setAlarmClock` or post-`SecurityException` `setExactAndAllowWhileIdle`) succeeded and
     * post-OS recheck confirmed snapshot/witness consistency.
     */
    fun scheduleCachedAlarm(context: Context, now: Long = System.currentTimeMillis()): Boolean =
        scheduleCachedAlarmWithResult(context, now).isArmed

    /**
     * Authoritative C7-R1 typed fallback registration entrypoint.
     * Production runtime strictly enforces `V2_OUTPUT = DEFAULT_DENY` (`isV2DeliveryCapable = false`).
     */
    fun scheduleCachedAlarmWithResult(
        context: Context,
        now: Long = System.currentTimeMillis()
    ): DirectBootFallbackScheduleResult =
        scheduleCachedAlarmWithResultInternal(
            context = context,
            now = now,
            v2DeliveryCapable = false
        )

    @VisibleForTesting
    internal fun scheduleCachedAlarmWithResultInternal(
        context: Context,
        now: Long = System.currentTimeMillis(),
        v2DeliveryCapable: Boolean = false,
        alarmManagerProvider: (Context) -> AlarmManager? = { ctx ->
            ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        },
        canScheduleExactAlarms: (AlarmManager) -> Boolean = { am ->
            Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()
        },
        operationPendingIntentProvider: (Context, DirectBootAlarmSnapshot) -> PendingIntent? = { ctx, snap ->
            DirectBootAlarmReceiver.pendingIntent(ctx, snap)
        },
        showPendingIntentProvider: (Context, DirectBootAlarmSnapshot) -> PendingIntent? = { ctx, snap ->
            showIntent(ctx, snap)
        },
        alarmClockRegistrar: (AlarmManager, AlarmManager.AlarmClockInfo, PendingIntent) -> Unit = { am, info, op ->
            am.setAlarmClock(info, op)
        },
        exactIdleRegistrar: (AlarmManager, Long, PendingIntent) -> Unit = { am, triggerAt, op ->
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, op)
        },
        onAfterOsRegistrationBeforeRecheck: (() -> Unit)? = null
    ): DirectBootFallbackScheduleResult {
        val protectedContext = protectedContext(context)
        val preCheck = synchronized(DirectBootStorageLock.lock) {
            val snapshot = readLocked(protectedContext)
            evaluatePreOsStateLocked(
                protectedContext = protectedContext,
                snapshot = snapshot,
                now = now,
                v2DeliveryCapable = v2DeliveryCapable
            )
        }

        val ready = when (preCheck) {
            is PreOsDecision.Blocked -> return preCheck.result
            is PreOsDecision.Ready -> preCheck
        }
        // Before the OS call: a crash in between must not leave a reservation nobody can identify.
        synchronized(DirectBootStorageLock.lock) {
            prefs(protectedContext).edit().putString(KEY_V1_ARMED_OCCURRENCE, armedValue(ready.snapshot)).commit()
        }

        val osResult = scheduleFallback(
            context = protectedContext,
            snapshot = ready.snapshot,
            v2Diagnostics = ready.v2Diagnostics,
            alarmManagerProvider = alarmManagerProvider,
            canScheduleExactAlarms = canScheduleExactAlarms,
            operationPendingIntentProvider = operationPendingIntentProvider,
            showPendingIntentProvider = showPendingIntentProvider,
            alarmClockRegistrar = alarmClockRegistrar,
            exactIdleRegistrar = exactIdleRegistrar
        )

        if (!osResult.isArmed) {
            return osResult
        }

        onAfterOsRegistrationBeforeRecheck?.invoke()

        // Drift is not proof that the OS accepted the successor. Keep the conservative outcome.
        return synchronized(DirectBootStorageLock.lock) {
            val postSnapshot = readLocked(protectedContext)
            val firedWitness = hasFiredWitnessLocked(
                protectedContext,
                ready.snapshot.alarmId,
                ready.snapshot.triggerTime
            )
            when {
                firedWitness -> DirectBootFallbackScheduleResult.RegistrationOutcomeUnknown(
                    alarmId = ready.snapshot.alarmId,
                    triggerTime = ready.snapshot.triggerTime,
                    reason = PostOsUnknownReason.FIRED_WITNESS_DURING_REGISTRATION_COMPENSATION_WITHHELD,
                    observedSnapshot = postSnapshot,
                    compensationAttempted = false
                )
                postSnapshot != ready.snapshot -> DirectBootFallbackScheduleResult.RegistrationOutcomeUnknown(
                    alarmId = ready.snapshot.alarmId,
                    triggerTime = ready.snapshot.triggerTime,
                    reason = PostOsUnknownReason.SNAPSHOT_SUPERSEDED_DURING_REGISTRATION,
                    observedSnapshot = postSnapshot,
                    compensationAttempted = false
                )
                else -> osResult
            }
        }
    }

    internal fun cancelSnapshot(context: Context, expected: DirectBootAlarmSnapshot): DirectBootFallbackCancelResult =
        cancelScheduledFallbackWithResultInternal(context, expected.alarmId, pendingIntentLookup = { ctx, _ ->
            DirectBootAlarmReceiver.pendingIntent(ctx, expected, PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE)
        }).also { result ->
            if (result.isCancelledOrAbsent) {
                synchronized(DirectBootStorageLock.lock) {
                    val prefs = prefs(context)
                    if (readArmedFallbackLocked(context)?.let(::armedValue) == armedValue(expected)) {
                        prefs.edit().remove(KEY_V1_ARMED_OCCURRENCE).commit()
                    }
                }
            } else {
                Log.w(TAG, "Direct-Boot fallback of alarm ${expected.alarmId} may still be armed (OS state UNKNOWN)")
            }
        }

    /** Retires this alarm's armed fallback when the slot no longer describes it. */
    internal fun cancelArmedFallback(context: Context, alarmId: Long, maxGeneration: Int? = null) {
        val armed = readArmedFallback(context)?.takeIf { it.alarmId == alarmId } ?: return
        if (maxGeneration != null && maxGeneration > 0 && armed.generation > maxGeneration) return
        cancelSnapshot(context, armed)
    }

    /**
     * Cancels the fallbacks superseded by an accepted main SET for exactly
     * ([alarmId], [triggerTime], [generation]): the armed one, the snapshot captured before the SET,
     * that same occurrence, and its pre-generation data-less form. The single DE slot may already
     * belong to another alarm, so [captured] alone can leave this alarm's armed fallback behind.
     * Other alarms and newer generations use different PendingIntents and are never touched.
     *
     * An occurrence of the same generation that is already due is not superseded by a SET for a later
     * one: AlarmManager may be delivering it right now, and nothing else would ring for it.
     */
    internal fun cancelSupersededFallbacks(
        context: Context,
        captured: DirectBootAlarmSnapshot?,
        alarmId: Long,
        triggerTime: Long,
        generation: Int
    ) {
        val now = System.currentTimeMillis()
        val accepted = occurrenceIdentity(alarmId, triggerTime, generation)
        val armed = readArmedFallback(context)?.takeIf { it.alarmId == alarmId }
        listOfNotNull(armed, captured, accepted, accepted.copy(generation = 0))
            .filterNot { it.generation == generation && it.triggerTime <= now && it.triggerTime < triggerTime }
            .distinctBy { DirectBootAlarmReceiver.occurrenceUri(it) }
            .forEach { cancelSnapshot(context, it) }
    }

    fun cancelScheduledFallback(context: Context, alarmId: Long) {
        val result = cancelScheduledFallbackWithResult(context, alarmId)
        if (result is DirectBootFallbackCancelResult.CancelFailedUnknown) {
            Log.w(TAG, "Direct-Boot fallback cancellation failed (OS state UNKNOWN) for alarm $alarmId", result.cause)
        }
    }

    fun cancelScheduledFallbackWithResult(
        context: Context,
        alarmId: Long
    ): DirectBootFallbackCancelResult = cancelScheduledFallbackWithResultInternal(context, alarmId)

    @VisibleForTesting
    internal fun cancelScheduledFallbackWithResultInternal(
        context: Context,
        alarmId: Long,
        pendingIntentLookup: (Context, Long) -> PendingIntent? = { ctx, id ->
            DirectBootAlarmReceiver.pendingIntent(
                context = ctx,
                snapshot = read(ctx)?.takeIf { it.alarmId == id } ?: DirectBootAlarmSnapshot(
                    alarmId = id,
                    triggerTime = 1L,
                    label = "",
                    timeLabel = "",
                    playDefaultSound = true,
                    vibrationEnabled = true,
                    updatedAt = 0L
                ),
                flags = PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
            )
        },
        alarmManagerProvider: (Context) -> AlarmManager? = { ctx ->
            ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        },
        alarmCanceller: (AlarmManager, PendingIntent) -> Unit = { am, pi ->
            am.cancel(pi)
            pi.cancel()
        }
    ): DirectBootFallbackCancelResult {
        if (alarmId <= 0L) {
            return DirectBootFallbackCancelResult.NoExistingPendingIntent(alarmId)
        }
        val protectedContext = protectedContext(context)
        return try {
            val pendingIntent = pendingIntentLookup(protectedContext, alarmId)
                ?: return DirectBootFallbackCancelResult.NoExistingPendingIntent(alarmId)
            val alarmManager = alarmManagerProvider(protectedContext)
                ?: return DirectBootFallbackCancelResult.CancelFailedUnknown(
                    alarmId = alarmId,
                    cause = IllegalStateException("AlarmManager service unavailable")
                )
            alarmCanceller(alarmManager, pendingIntent)
            DirectBootFallbackCancelResult.Cancelled(alarmId)
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to cancel direct-boot fallback alarm $alarmId", t)
            DirectBootFallbackCancelResult.CancelFailedUnknown(alarmId, t)
        }
    }

    internal sealed interface DirectBootV1FiredEvidenceStatus {
        data class DeliveredConsumed(
            val alarmId: Long,
            val triggerTime: Long,
            val firedAt: Long,
            val outputStatus: String
        ) : DirectBootV1FiredEvidenceStatus

        data class OutputUnknown(
            val alarmId: Long,
            val triggerTime: Long,
            val firedAt: Long,
            val detail: String
        ) : DirectBootV1FiredEvidenceStatus

        data class OutputStartFailed(
            val alarmId: Long,
            val triggerTime: Long,
            val firedAt: Long
        ) : DirectBootV1FiredEvidenceStatus

        data object AbsentOrOtherOccurrence : DirectBootV1FiredEvidenceStatus

        data class ReadFailed(
            val reason: String,
            val cause: Throwable? = null
        ) : DirectBootV1FiredEvidenceStatus
    }

    internal data class FiredOneShotMarkerMatch(
        val alarmId: Long,
        val firedTriggerTime: Long,
        val firedAt: Long,
        val outputStatus: String
    )

    internal sealed interface FiredOneShotMarkerInspection {
        data class Matched(val match: FiredOneShotMarkerMatch) : FiredOneShotMarkerInspection
        data object NotMatched : FiredOneShotMarkerInspection
        data class ReadFailed(val cause: Throwable) : FiredOneShotMarkerInspection
    }

    internal sealed interface ResidualFiredMarkerInspection {
        data object Absent : ResidualFiredMarkerInspection
        data class Present(val match: FiredOneShotMarkerMatch) : ResidualFiredMarkerInspection
        data class ReadFailed(val cause: Throwable) : ResidualFiredMarkerInspection
    }

    internal sealed interface FiredOneShotMarkerClearResult {
        data object Cleared : FiredOneShotMarkerClearResult
        data object AlreadyAbsent : FiredOneShotMarkerClearResult
        data class ConcurrentDrift(
            val observedAlarmId: Long,
            val observedTriggerTime: Long,
            val observedFiredAt: Long
        ) : FiredOneShotMarkerClearResult
        data class ReadFailed(val cause: Throwable) : FiredOneShotMarkerClearResult
        data class PersistenceFailed(val reason: String) : FiredOneShotMarkerClearResult
    }

    internal enum class FiredMarkerSettlementEligibility {
        DELIVERED_CONSUMED,
        OUTPUT_START_FAILED,
        OUTPUT_STATUS_UNKNOWN
    }

    internal fun classifyFiredOutputStatus(outputStatus: String?): FiredMarkerSettlementEligibility =
        when (outputStatus) {
            OUTPUT_START_ACCEPTED,
            PARTIAL_OUTPUT_ACCEPTED,
            OUTPUT_NO_OUTPUT_REQUESTED -> FiredMarkerSettlementEligibility.DELIVERED_CONSUMED
            OUTPUT_START_FAILED -> FiredMarkerSettlementEligibility.OUTPUT_START_FAILED
            else -> FiredMarkerSettlementEligibility.OUTPUT_STATUS_UNKNOWN
        }

    private fun readFiredMarkerStateLocked(p: SharedPreferences): FiredOneShotMarkerMatch? {
        val firedAlarmId = p.getLong(KEY_FIRED_ALARM_ID, -1L)
        if (firedAlarmId > 0L) {
            return FiredOneShotMarkerMatch(
                alarmId = firedAlarmId,
                firedTriggerTime = p.getLong(KEY_FIRED_TRIGGER_TIME, 0L),
                firedAt = p.getLong(KEY_FIRED_AT, 0L),
                outputStatus = p.getString(KEY_FIRED_OUTPUT_STATUS, OUTPUT_STATUS_UNKNOWN)
                    ?: OUTPUT_STATUS_UNKNOWN
            )
        }
        return pendingUncertainFiredMarkerClear
    }

    private fun firedPrefs(context: Context): SharedPreferences =
        firedMarkerPrefsReadSeam?.invoke(protectedContext(context)) ?: prefs(context)

    fun recordFired(context: Context, alarmId: Long, triggerTime: Long, firedAt: Long) {
        synchronized(DirectBootStorageLock.lock) {
            pendingUncertainFiredMarkerClear = null
            val edit = firedPrefs(context).edit()
                .putLong(KEY_FIRED_ALARM_ID, alarmId)
                .putLong(KEY_FIRED_TRIGGER_TIME, triggerTime)
                .putLong(KEY_FIRED_AT, firedAt)
                .putString(KEY_FIRED_OUTPUT_STATUS, OUTPUT_STATUS_UNKNOWN)
            if (readArmedFallbackLocked(context)?.let { it.alarmId == alarmId && it.triggerTime == triggerTime } == true) {
                edit.remove(KEY_V1_ARMED_OCCURRENCE)
            }
            readLocked(context)?.let { current ->
                if (current.alarmId == alarmId && current.triggerTime <= triggerTime) {
                    edit
                        .remove(KEY_SCHEMA_VERSION)
                        .remove(KEY_ALARM_ID)
                        .remove(KEY_TRIGGER_TIME)
                        .remove(KEY_LABEL)
                        .remove(KEY_TIME_LABEL)
                        .remove(KEY_PLAY_DEFAULT_SOUND)
                        .remove(KEY_VIBRATION_ENABLED)
                        .remove(KEY_UPDATED_AT).remove(KEY_V1_GENERATION)
                        .remove(KEY_TIMEZONE_POLICY)
                        .remove(KEY_FIXED_TIMEZONE_ID)
                }
            }
            firedMarkerCommitSeam(edit)
        }
    }

    internal fun recordFiredOutputOutcome(
        context: Context,
        alarmId: Long,
        triggerTime: Long,
        firedAt: Long,
        outputStatus: String
    ): Boolean {
        if (alarmId <= 0L || triggerTime <= 0L || outputStatus !in APPROVED_OUTPUT_STATUSES) {
            return false
        }
        return synchronized(DirectBootStorageLock.lock) {
            val p = firedPrefs(context)
            val currentId = p.getLong(KEY_FIRED_ALARM_ID, -1L)
            val currentTrigger = p.getLong(KEY_FIRED_TRIGGER_TIME, 0L)
            val currentFiredAt = p.getLong(KEY_FIRED_AT, 0L)
            if (currentId != alarmId || currentTrigger != triggerTime || currentFiredAt != firedAt) {
                false
            } else {
                firedMarkerCommitSeam(
                    p.edit().putString(KEY_FIRED_OUTPUT_STATUS, outputStatus)
                )
            }
        }
    }

    fun hasFiredWitness(context: Context, alarmId: Long, triggerTime: Long): Boolean =
        synchronized(DirectBootStorageLock.lock) {
            hasFiredWitnessLocked(context, alarmId, triggerTime)
        }

    private fun hasFiredWitnessLocked(context: Context, alarmId: Long, triggerTime: Long): Boolean {
        val state = readFiredMarkerStateLocked(firedPrefs(context)) ?: return false
        return state.alarmId == alarmId && (triggerTime <= 0L || state.firedTriggerTime == triggerTime)
    }

    internal fun inspectFiredEvidenceForOccurrence(
        context: Context,
        alarmId: Long,
        scheduledAt: Long,
        nowMs: Long = System.currentTimeMillis()
    ): DirectBootV1FiredEvidenceStatus {
        if (alarmId <= 0L || scheduledAt <= 0L) {
            return DirectBootV1FiredEvidenceStatus.AbsentOrOtherOccurrence
        }
        return synchronized(DirectBootStorageLock.lock) {
            try {
                val state = readFiredMarkerStateLocked(firedPrefs(context))
                    ?: return@synchronized DirectBootV1FiredEvidenceStatus.AbsentOrOtherOccurrence
                if (state.alarmId != alarmId) {
                    return@synchronized DirectBootV1FiredEvidenceStatus.AbsentOrOtherOccurrence
                }
                if (state.firedTriggerTime <= 0L) {
                    return@synchronized DirectBootV1FiredEvidenceStatus.ReadFailed(
                        "Malformed DE fired triggerTime=${state.firedTriggerTime} for alarm $alarmId"
                    )
                }
                if (state.firedTriggerTime != scheduledAt) {
                    return@synchronized DirectBootV1FiredEvidenceStatus.AbsentOrOtherOccurrence
                }
                if (state.firedAt <= 0L) {
                    return@synchronized DirectBootV1FiredEvidenceStatus.ReadFailed(
                        "Malformed DE firedAt=${state.firedAt} for alarm $alarmId @ $scheduledAt"
                    )
                }
                if (state.firedAt > nowMs + 60_000L || (nowMs - state.firedAt) > 16L * 60_000L) {
                    return@synchronized DirectBootV1FiredEvidenceStatus.OutputUnknown(
                        alarmId = alarmId,
                        triggerTime = state.firedTriggerTime,
                        firedAt = state.firedAt,
                        detail = "DE firedAt=${state.firedAt} outside bounded occurrence window for nowMs=$nowMs"
                    )
                }
                when (classifyFiredOutputStatus(state.outputStatus)) {
                    FiredMarkerSettlementEligibility.DELIVERED_CONSUMED ->
                        DirectBootV1FiredEvidenceStatus.DeliveredConsumed(
                            alarmId = alarmId,
                            triggerTime = state.firedTriggerTime,
                            firedAt = state.firedAt,
                            outputStatus = state.outputStatus
                        )
                    FiredMarkerSettlementEligibility.OUTPUT_START_FAILED ->
                        DirectBootV1FiredEvidenceStatus.OutputStartFailed(
                            alarmId = alarmId,
                            triggerTime = state.firedTriggerTime,
                            firedAt = state.firedAt
                        )
                    FiredMarkerSettlementEligibility.OUTPUT_STATUS_UNKNOWN ->
                        DirectBootV1FiredEvidenceStatus.OutputUnknown(
                            alarmId = alarmId,
                            triggerTime = state.firedTriggerTime,
                            firedAt = state.firedAt,
                            detail = "Unverified DE output status: ${state.outputStatus}"
                        )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                DirectBootV1FiredEvidenceStatus.ReadFailed(
                    reason = "Failed reading DE fired evidence for alarm $alarmId: ${t.message}",
                    cause = t
                )
            }
        }
    }

    internal fun inspectFiredOneShotMarker(
        context: Context,
        alarm: Alarm,
        now: Long
    ): FiredOneShotMarkerInspection {
        if (alarm.isRecurringSchedule) return FiredOneShotMarkerInspection.NotMatched

        return synchronized(DirectBootStorageLock.lock) {
            try {
                val state = readFiredMarkerStateLocked(firedPrefs(context))
                    ?: return@synchronized FiredOneShotMarkerInspection.NotMatched
                if (state.alarmId != alarm.id || state.firedTriggerTime <= 0L || state.firedTriggerTime > now) {
                    return@synchronized FiredOneShotMarkerInspection.NotMatched
                }

                val matchesPersistedTrigger = alarm.nextTriggerTime <= 0L ||
                    alarm.nextTriggerTime == state.firedTriggerTime ||
                    alarm.nextTriggerTime <= now
                if (!matchesPersistedTrigger) {
                    return@synchronized FiredOneShotMarkerInspection.NotMatched
                }

                FiredOneShotMarkerInspection.Matched(state)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                FiredOneShotMarkerInspection.ReadFailed(t)
            }
        }
    }

    internal fun inspectResidualFiredOneShotMarker(
        context: Context,
        now: Long
    ): ResidualFiredMarkerInspection {
        return synchronized(DirectBootStorageLock.lock) {
            try {
                val state = readFiredMarkerStateLocked(firedPrefs(context))
                    ?: return@synchronized ResidualFiredMarkerInspection.Absent
                if (state.firedTriggerTime <= 0L) {
                    return@synchronized ResidualFiredMarkerInspection.ReadFailed(
                        IllegalStateException("Malformed residual firedTriggerTime=${state.firedTriggerTime} for alarm ${state.alarmId}")
                    )
                }
                if (state.firedTriggerTime > now) {
                    return@synchronized ResidualFiredMarkerInspection.Absent
                }
                ResidualFiredMarkerInspection.Present(state)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                ResidualFiredMarkerInspection.ReadFailed(t)
            }
        }
    }

    internal fun clearFiredOneShotMarkerIfMatches(
        context: Context,
        expected: FiredOneShotMarkerMatch
    ): FiredOneShotMarkerClearResult {
        return synchronized(DirectBootStorageLock.lock) {
            try {
                val p = firedPrefs(context)
                val currentAlarmId = p.getLong(KEY_FIRED_ALARM_ID, -1L)
                val observed = if (currentAlarmId > 0L) {
                    FiredOneShotMarkerMatch(
                        alarmId = currentAlarmId,
                        firedTriggerTime = p.getLong(KEY_FIRED_TRIGGER_TIME, 0L),
                        firedAt = p.getLong(KEY_FIRED_AT, 0L),
                        outputStatus = p.getString(KEY_FIRED_OUTPUT_STATUS, OUTPUT_STATUS_UNKNOWN)
                            ?: OUTPUT_STATUS_UNKNOWN
                    )
                } else {
                    pendingUncertainFiredMarkerClear
                }
                when {
                    observed == null -> FiredOneShotMarkerClearResult.AlreadyAbsent
                    observed.alarmId != expected.alarmId ||
                        observed.firedTriggerTime != expected.firedTriggerTime ||
                        observed.firedAt != expected.firedAt -> {
                        if (currentAlarmId > 0L) {
                            pendingUncertainFiredMarkerClear = null
                        }
                        FiredOneShotMarkerClearResult.ConcurrentDrift(
                            observedAlarmId = observed.alarmId,
                            observedTriggerTime = observed.firedTriggerTime,
                            observedFiredAt = observed.firedAt
                        )
                    }
                    else -> {
                        // If a previous failed commit removed KEY_FIRED_* from SharedPreferences mMap
                        // in memory, re-prime in-memory entries first so remove().commit() marks
                        // changesMade=true and actually attempts disk persistence rather than
                        // short-circuiting as a no-op.
                        if (currentAlarmId <= 0L) {
                            try {
                                p.edit()
                                    .putLong(KEY_FIRED_ALARM_ID, observed.alarmId)
                                    .putLong(KEY_FIRED_TRIGGER_TIME, observed.firedTriggerTime)
                                    .putLong(KEY_FIRED_AT, observed.firedAt)
                                    .putString(KEY_FIRED_OUTPUT_STATUS, observed.outputStatus)
                                    .commit()
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Throwable) {
                            }
                        }

                        val committed = try {
                            firedMarkerCommitSeam(
                                p.edit()
                                    .remove(KEY_FIRED_ALARM_ID)
                                    .remove(KEY_FIRED_TRIGGER_TIME)
                                    .remove(KEY_FIRED_AT)
                                    .remove(KEY_FIRED_OUTPUT_STATUS)
                            )
                        } catch (e: CancellationException) {
                            throw e
                        } catch (t: Throwable) {
                            val postAlarmId = p.getLong(KEY_FIRED_ALARM_ID, -1L)
                            if (postAlarmId <= 0L) {
                                pendingUncertainFiredMarkerClear = observed
                            }
                            return@synchronized FiredOneShotMarkerClearResult.ReadFailed(t)
                        }

                        if (committed) {
                            pendingUncertainFiredMarkerClear = null
                            FiredOneShotMarkerClearResult.Cleared
                        } else {
                            val postAlarmId = p.getLong(KEY_FIRED_ALARM_ID, -1L)
                            val postTriggerTime = p.getLong(KEY_FIRED_TRIGGER_TIME, 0L)
                            val postFiredAt = p.getLong(KEY_FIRED_AT, 0L)
                            if (postAlarmId > 0L &&
                                (postAlarmId != expected.alarmId ||
                                    postTriggerTime != expected.firedTriggerTime ||
                                    postFiredAt != expected.firedAt)
                            ) {
                                pendingUncertainFiredMarkerClear = null
                                FiredOneShotMarkerClearResult.ConcurrentDrift(
                                    observedAlarmId = postAlarmId,
                                    observedTriggerTime = postTriggerTime,
                                    observedFiredAt = postFiredAt
                                )
                            } else {
                                pendingUncertainFiredMarkerClear = observed
                                if (postAlarmId <= 0L) {
                                    // Best-effort in-memory evidence restore; never treated as disk success.
                                    try {
                                        p.edit()
                                            .putLong(KEY_FIRED_ALARM_ID, observed.alarmId)
                                            .putLong(KEY_FIRED_TRIGGER_TIME, observed.firedTriggerTime)
                                            .putLong(KEY_FIRED_AT, observed.firedAt)
                                            .putString(KEY_FIRED_OUTPUT_STATUS, observed.outputStatus)
                                            .commit()
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (_: Throwable) {
                                    }
                                }
                                FiredOneShotMarkerClearResult.PersistenceFailed(
                                    "SharedPreferences.commit() returned false clearing DE fired marker for alarm ${expected.alarmId}"
                                )
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                FiredOneShotMarkerClearResult.ReadFailed(t)
            }
        }
    }

    fun consumeFiredOneShotMarker(context: Context, alarm: Alarm, now: Long): Boolean {
        if (alarm.isRecurringSchedule) return false

        synchronized(DirectBootStorageLock.lock) {
            val p = firedPrefs(context)
            val firedAlarmId = p.getLong(KEY_FIRED_ALARM_ID, -1L)
            val firedTriggerTime = p.getLong(KEY_FIRED_TRIGGER_TIME, 0L)
            if (firedAlarmId != alarm.id || firedTriggerTime <= 0L || firedTriggerTime > now) {
                return false
            }

            val matchesPersistedTrigger = alarm.nextTriggerTime <= 0L ||
                alarm.nextTriggerTime == firedTriggerTime ||
                alarm.nextTriggerTime <= now
            if (!matchesPersistedTrigger) return false

            return firedMarkerCommitSeam(
                p.edit()
                    .remove(KEY_FIRED_ALARM_ID)
                    .remove(KEY_FIRED_TRIGGER_TIME)
                    .remove(KEY_FIRED_AT)
                    .remove(KEY_FIRED_OUTPUT_STATUS)
            )
        }
    }

    fun read(context: Context): DirectBootAlarmSnapshot? =
        synchronized(DirectBootStorageLock.lock) {
            readLocked(context)
        }

    private fun readLocked(context: Context): DirectBootAlarmSnapshot? {
        return try {
            val prefs = prefs(context)
            val alarmId = prefs.getLong(KEY_ALARM_ID, -1L)
            val triggerTime = prefs.getLong(KEY_TRIGGER_TIME, 0L)
            if (alarmId <= 0L || triggerTime <= 0L) return null
            val generation = prefs.getInt(KEY_V1_GENERATION, 0).takeIf { it >= 0 } ?: return null

            DirectBootAlarmSnapshot(
                alarmId = alarmId,
                triggerTime = triggerTime,
                label = prefs.getString(KEY_LABEL, "").orEmpty(),
                timeLabel = prefs.getString(KEY_TIME_LABEL, "").orEmpty(),
                playDefaultSound = prefs.getBoolean(KEY_PLAY_DEFAULT_SOUND, true),
                vibrationEnabled = prefs.getBoolean(KEY_VIBRATION_ENABLED, true),
                updatedAt = prefs.getLong(KEY_UPDATED_AT, 0L),
                generation = generation,
                timezonePolicy = prefs.getString(
                    KEY_TIMEZONE_POLICY,
                    Alarm.TIMEZONE_POLICY_LOCAL
                ).orEmpty(),
                fixedTimezoneId = prefs.getString(KEY_FIXED_TIMEZONE_ID, "").orEmpty(),
                schemaVersion = prefs.getInt(
                    KEY_SCHEMA_VERSION,
                    DirectBootAlarmSnapshot.CURRENT_SCHEMA_VERSION
                )
            )
        } catch (_: ClassCastException) {
            null
        }
    }

    // =========================================================================
    // KNO-75 Phase 4 Inactive Versioned DE Queue Storage APIs
    // =========================================================================

    internal val queueLock: Any get() = DirectBootStorageLock.lock

    /**
     * Inspects the current storage state of the V2 queue.
     * Evaluates structural integrity without discarding expired items.
     */
    fun inspectQueueStorageState(context: Context): QueueStorageState {
        val rawPayload = prefs(context).getString(KEY_QUEUE_PAYLOAD, null)
        return parseQueueStorageState(rawPayload)
    }

    /**
     * Exposes the explicit classification of the V2 queue storage.
     */
    fun classifyQueueStorage(context: Context): QueueStorageClassification {
        return inspectQueueStorageState(context).classification
    }

    /**
     * Reads the V2 queue storage state.
     */
    fun readQueueStorage(context: Context): QueueStorageState {
        return inspectQueueStorageState(context)
    }

    /**
     * Diagnostic helper: returns the raw serialized V2 queue payload string.
     */
    fun getRawQueuePayload(context: Context): String? {
        return prefs(context).getString(KEY_QUEUE_PAYLOAD, null)
    }

    /**
     * Parses the raw string payload and classifies the V2 queue storage state.
     * Enforces fail-closed rules:
     * - More than [QUEUE_MAX_CAPACITY] (5) items is CORRUPT.
     * - Duplicate logical IDs is CORRUPT.
     * - Duplicate normal instance tokens is CORRUPT.
     * - Any structurally malformed item is CORRUPT (no silent partial salvage).
     * - Unsupported schema version is UNSUPPORTED_SCHEMA.
     * - Missing schemaVersion or items array is CORRUPT.
     */
    fun parseQueueStorageState(rawPayload: String?): QueueStorageState {
        if (rawPayload == null) {
            return QueueStorageState.Absent
        }
        if (rawPayload.isBlank()) {
            return QueueStorageState.Corrupt("Blank payload string")
        }
        return try {
            val root = JSONObject(rawPayload)
            if (!root.has("schemaVersion")) {
                return QueueStorageState.Corrupt("Missing schemaVersion field")
            }
            val schemaVersion = root.optInt("schemaVersion", -1)
            if (schemaVersion != DirectBootQueueItem.CURRENT_SCHEMA_VERSION && schemaVersion != 2) {
                return QueueStorageState.UnsupportedSchema(
                    foundVersion = schemaVersion,
                    expectedVersion = DirectBootQueueItem.CURRENT_SCHEMA_VERSION
                )
            }
            if (!root.has("items")) {
                return QueueStorageState.Corrupt("Missing items array")
            }
            val itemsArray = root.optJSONArray("items")
                ?: return QueueStorageState.Corrupt("items is not a JSON array")

            if (itemsArray.length() == 0) {
                return QueueStorageState.ValidEmpty
            }

            // Payload integrity: stored items exceeding QUEUE_MAX_CAPACITY is strictly CORRUPT
            if (itemsArray.length() > QUEUE_MAX_CAPACITY) {
                return QueueStorageState.Corrupt(
                    "Stored items count (${itemsArray.length()}) exceeds QUEUE_MAX_CAPACITY ($QUEUE_MAX_CAPACITY)"
                )
            }

            val list = ArrayList<DirectBootQueueItem>(itemsArray.length())
            val seenLogicalIds = HashSet<QueueLogicalId>(itemsArray.length())
            val seenTokens = HashSet<String>(itemsArray.length())

            for (i in 0 until itemsArray.length()) {
                val itemObj = itemsArray.optJSONObject(i)
                    ?: return QueueStorageState.Corrupt("Item at index $i is not a JSON object")
                val item = try {
                    DirectBootQueueItem.fromJson(itemObj)
                } catch (e: Exception) {
                    return QueueStorageState.Corrupt("Failed to parse item at index $i: ${e.message}")
                }

                // Structural validity: now = 0L validates structure without expiring by current time
                val eligibility = item.evaluateEligibility(now = 0L, allowLegacyV1 = false)
                if (eligibility != QueueCandidateStatus.ELIGIBLE) {
                    return QueueStorageState.Corrupt("Item at index $i is structurally invalid: $eligibility")
                }

                // Payload integrity: duplicate logicalId in storage is strictly CORRUPT
                if (!seenLogicalIds.add(item.logicalId)) {
                    return QueueStorageState.Corrupt("Duplicate logicalId in storage: ${item.logicalId}")
                }

                // Payload integrity: duplicate non-blank instanceToken for Normal is strictly CORRUPT
                if (item.kind == DirectBootQueueItem.KIND_NORMAL && item.instanceToken.isNotBlank()) {
                    if (!seenTokens.add(item.instanceToken)) {
                        return QueueStorageState.Corrupt("Duplicate instanceToken in storage: ${item.instanceToken}")
                    }
                }

                list.add(item)
            }

            QueueStorageState.ValidWithItems(list.sortedWith(DirectBootQueueItem.QUEUE_COMPARATOR))
        } catch (e: Exception) {
            QueueStorageState.Corrupt("JSON parsing failed: ${e.message}")
        }
    }

    /**
     * Reads the active Direct Boot Queue from device-protected storage.
     *
     * Fallback behavior:
     * 1. If V2 queue payload is ValidWithItems, returns active items (filtered by [now] if now > 0L).
     * 2. If V2 queue payload is ValidEmpty, returns empty list (V2 is canonically empty).
     * 3. If V2 queue payload is Absent, Corrupt, or UnsupportedSchema, falls back to legacy V1 scalar prefs.
     * 4. If V1 scalar prefs represent an active schedulable alarm, converts and returns single-item queue.
     * 5. Otherwise returns empty list.
     */
    fun readQueue(context: Context, now: Long = 0L): List<DirectBootQueueItem> {
        val state = inspectQueueStorageState(context)
        when (state) {
            is QueueStorageState.ValidWithItems -> {
                return if (now > 0L) {
                    state.items.filter { it.triggerTime > now }
                } else {
                    state.items
                }
            }
            is QueueStorageState.ValidEmpty -> {
                return emptyList()
            }
            is QueueStorageState.Absent -> {
                val v1Snapshot = read(context)
                if (v1Snapshot != null && v1Snapshot.isSchedulable(now)) {
                    return listOf(DirectBootQueueItem.fromV1Snapshot(v1Snapshot))
                }
                return emptyList()
            }
            is QueueStorageState.Corrupt -> {
                Log.w(TAG, "Queue payload is corrupt (${state.reason}); checking legacy fallback")
                val v1Snapshot = read(context)
                if (v1Snapshot != null && v1Snapshot.isSchedulable(now)) {
                    return listOf(DirectBootQueueItem.fromV1Snapshot(v1Snapshot))
                }
                return emptyList()
            }
            is QueueStorageState.UnsupportedSchema -> {
                Log.w(TAG, "Queue payload has unsupported schema version ${state.foundVersion}; checking legacy fallback")
                val v1Snapshot = read(context)
                if (v1Snapshot != null && v1Snapshot.isSchedulable(now)) {
                    return listOf(DirectBootQueueItem.fromV1Snapshot(v1Snapshot))
                }
                return emptyList()
            }
        }
    }

    /**
     * Returns the earliest active queue candidate, or null if the queue is empty.
     */
    fun readQueueHead(context: Context, now: Long = 0L): DirectBootQueueItem? {
        return readQueue(context, now).firstOrNull()
    }

    /**
     * Persists the provided list of candidates into device-protected storage as a V2 envelope.
     * Sorts deterministically using [DirectBootQueueItem.QUEUE_COMPARATOR] BEFORE truncating to [QUEUE_MAX_CAPACITY].
     *
     * Invariants:
     * - Validates candidate eligibility prior to persistence.
     * - Rejects candidates with duplicate logical identities or duplicate normal instance tokens.
     * - Discards ineligible, stale, or malformed candidates without modifying storage.
     * - Fail-closed: rejects write if existing storage is CORRUPT or UNSUPPORTED_SCHEMA, preserving raw bytes.
     * - Synchronized via in-process [queueLock] with synchronous commit.
     * - Non-destructive: leaves V1 scalar keys intact to preserve legacy fallback until approved migration.
     */
    fun writeQueue(context: Context, items: List<DirectBootQueueItem>, now: Long = 0L): Boolean {
        // Reject duplicate logical identities
        val distinctLogicalIds = items.map { it.logicalId }.toSet()
        if (distinctLogicalIds.size != items.size) {
            Log.w(TAG, "writeQueue rejected: duplicate logical identities found in candidate list")
            return false
        }

        // Reject duplicate non-blank instanceTokens for Normal alarms
        val normalTokens = items
            .filter { it.kind == DirectBootQueueItem.KIND_NORMAL && it.instanceToken.isNotBlank() }
            .map { it.instanceToken }
        if (normalTokens.toSet().size != normalTokens.size) {
            Log.w(TAG, "writeQueue rejected: duplicate instanceTokens found in candidate list")
            return false
        }

        // Validate eligibility for each item (must be valid modern V2 candidate)
        for (item in items) {
            val eligibility = item.evaluateEligibility(now = now, allowLegacyV1 = false)
            if (eligibility != QueueCandidateStatus.ELIGIBLE) {
                Log.w(TAG, "writeQueue rejected: candidate ${item.logicalId} is ineligible: $eligibility")
                return false
            }
        }

        val sanitized = items
            .sortedWith(DirectBootQueueItem.QUEUE_COMPARATOR)
            .take(QUEUE_MAX_CAPACITY)

        synchronized(queueLock) {
            val state = inspectQueueStorageState(context)
            if (state is QueueStorageState.Corrupt) {
                Log.w(TAG, "writeQueue rejected: storage is corrupt (${state.reason}); fail-closed")
                return false
            }
            if (state is QueueStorageState.UnsupportedSchema) {
                Log.w(TAG, "writeQueue rejected: storage has unsupported schema ${state.foundVersion}; fail-closed")
                return false
            }

            return writeQueueInternal(context, sanitized)
        }
    }

    private fun writeQueueInternal(context: Context, sanitized: List<DirectBootQueueItem>): Boolean {
        val root = JSONObject().apply {
            put("schemaVersion", DirectBootQueueItem.CURRENT_SCHEMA_VERSION)
            val array = JSONArray()
            sanitized.forEach { array.put(it.toJson()) }
            put("items", array)
        }

        return try {
            prefs(context).edit()
                .putString(KEY_QUEUE_PAYLOAD, root.toString())
                .commit()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to persist direct boot queue payload", e)
            false
        }
    }

    /**
     * Enqueues a candidate into the inactive versioned DE Queue.
     *
     * Invariants:
     * - Validates eligibility (returns [QueueEnqueueResult.RejectedIneligible] if missing required identity).
     * - Rejects mutation fail-closed if storage is CORRUPT or UNSUPPORTED_SCHEMA, preserving raw payload.
     * - Deduplicates by logical identity ([QueueLogicalId]):
     *   - Replaces older generation or same generation candidate with updated state.
     *   - Rejects stale candidates with older generation than currently stored.
     * - Limits queue to nearest [QUEUE_MAX_CAPACITY] (5) items sorted by [DirectBootQueueItem.QUEUE_COMPARATOR].
     * - If candidate falls outside nearest 5, returns [QueueEnqueueResult.DroppedByCapacity].
     * - Synchronized via in-process [queueLock] with synchronous commit.
     */
    fun enqueueCandidate(
        context: Context,
        candidate: DirectBootQueueItem,
        now: Long = System.currentTimeMillis()
    ): QueueEnqueueResult {
        val eligibility = candidate.evaluateEligibility(now)
        if (eligibility != QueueCandidateStatus.ELIGIBLE) {
            return QueueEnqueueResult.RejectedIneligible(eligibility)
        }

        synchronized(queueLock) {
            val state = inspectQueueStorageState(context)
            val currentItems: MutableList<DirectBootQueueItem> = when (state) {
                is QueueStorageState.Absent -> mutableListOf()
                is QueueStorageState.ValidEmpty -> mutableListOf()
                is QueueStorageState.ValidWithItems -> state.items.toMutableList()
                is QueueStorageState.Corrupt -> {
                    Log.w(TAG, "enqueueCandidate rejected: storage is corrupt (${state.reason}); fail-closed")
                    return QueueEnqueueResult.StorageCorrupt(state.reason)
                }
                is QueueStorageState.UnsupportedSchema -> {
                    Log.w(TAG, "enqueueCandidate rejected: unsupported schema version ${state.foundVersion}; fail-closed")
                    return QueueEnqueueResult.UnsupportedSchema(
                        foundVersion = state.foundVersion,
                        expectedVersion = state.expectedVersion
                    )
                }
            }

            val existingIndex = currentItems.indexOfFirst { it.logicalId == candidate.logicalId }
            if (existingIndex >= 0) {
                val existing = currentItems[existingIndex]
                if (candidate.generation < existing.generation) {
                    return QueueEnqueueResult.RejectedStaleGeneration(existing.generation)
                }
                currentItems[existingIndex] = candidate
            } else {
                currentItems.add(candidate)
            }

            currentItems.sortWith(DirectBootQueueItem.QUEUE_COMPARATOR)

            val isCandidateRetained = currentItems.take(QUEUE_MAX_CAPACITY).any {
                it.logicalId == candidate.logicalId && it.triggerTime == candidate.triggerTime
            }

            val retained = currentItems.take(QUEUE_MAX_CAPACITY)
            if (!isCandidateRetained) {
                return QueueEnqueueResult.DroppedByCapacity(retained.size)
            }

            val persisted = writeQueueInternal(context, retained)
            return if (persisted) {
                QueueEnqueueResult.Enqueued(head = retained.first(), queueSize = retained.size)
            } else {
                QueueEnqueueResult.PersistenceFailed("SharedPreferences commit returned false")
            }
        }
    }

    /**
     * Removes an entry matching the logical identity ([kind], [alarmId]) from the DE queue.
     * Returns true if an entry was removed and queue persisted, false otherwise.
     * Rejects mutation fail-closed if storage is CORRUPT or UNSUPPORTED_SCHEMA.
     */
    fun removeCandidate(context: Context, kind: String, alarmId: Long): Boolean {
        synchronized(queueLock) {
            val state = inspectQueueStorageState(context)
            val currentItems: MutableList<DirectBootQueueItem> = when (state) {
                is QueueStorageState.Absent, is QueueStorageState.ValidEmpty -> return false
                is QueueStorageState.ValidWithItems -> state.items.toMutableList()
                is QueueStorageState.Corrupt -> {
                    Log.w(TAG, "removeCandidate rejected: storage is corrupt (${state.reason}); fail-closed")
                    return false
                }
                is QueueStorageState.UnsupportedSchema -> {
                    Log.w(TAG, "removeCandidate rejected: unsupported schema version ${state.foundVersion}; fail-closed")
                    return false
                }
            }

            val initialSize = currentItems.size
            currentItems.removeAll { it.kind == kind && it.alarmId == alarmId }
            if (currentItems.size == initialSize) {
                return false
            }
            return writeQueueInternal(context, currentItems)
        }
    }

    /**
     * Takes entries of [alarmId] out of the V2 queue that its new reservation replaces, or all of them when the alarm
     * was switched off, deleted or cancelled ([triggerTime] null). An occurrence of the same [generation] that is
     * already due stays: it may be on its way right now. Returns true when the queue changed.
     */
    internal fun retireQueueEntries(context: Context, alarmId: Long, triggerTime: Long? = null, generation: Int = 0): Boolean =
        synchronized(queueLock) {
            val items = (inspectQueueStorageState(context) as? QueueStorageState.ValidWithItems)?.items ?: return false
            val now = System.currentTimeMillis()
            val kept = items.filterNot {
                it.kind == DirectBootQueueItem.KIND_NORMAL && it.alarmId == alarmId && when {
                    triggerTime == null -> generation <= 0 || it.generation <= generation
                    it.generation > generation -> false
                    it.generation < generation -> true
                    else -> it.triggerTime != triggerTime && it.triggerTime > now
                }
            }
            kept.size != items.size && writeQueueInternal(context, kept)
        }

    /**
     * Before the first unlock nobody else can move the alarms to a new device zone. One write replaces the whole queue,
     * so an interruption leaves either the old or the new times. A failed write keeps the old instants.
     * The V1 slot moves first when it holds the same occurrence: otherwise a later boot could ring it at the old instant
     * after V2 has rung it at the new one.
     */
    internal fun moveQueueToZone(context: Context, zone: java.time.ZoneId): Boolean = synchronized(queueLock) {
        val items = (inspectQueueStorageState(context) as? QueueStorageState.ValidWithItems)?.items ?: return false
        val moved = items.map { it.inZone(zone) }
        if (moved == items) return false
        val slot = readLocked(protectedContext(context))
        items.indices.firstOrNull { i ->
            slot != null && items[i].alarmId == slot.alarmId && items[i].generation == slot.generation && items[i].triggerTime == slot.triggerTime
        }?.let { writeLocked(protectedContext(context), slot!!.copy(triggerTime = moved[it].triggerTime)) }
        writeQueueInternal(context, moved.sortedWith(DirectBootQueueItem.QUEUE_COMPARATOR))
    }

    /** The V1 slot holds an alarm that V2 does not have, such as a snoozed Quick alarm. V2 cannot ring that one. */
    internal fun slotIsOutsideQueue(context: Context, now: Long = System.currentTimeMillis()): Boolean =
        synchronized(DirectBootStorageLock.lock) {
            val slot = readLocked(protectedContext(context))?.takeIf { it.isSchedulable(now) } ?: return false
            when (val queue = inspectQueueStorageState(context)) {
                is QueueStorageState.ValidWithItems -> queue.items.none { it.alarmId == slot.alarmId }
                is QueueStorageState.Absent, is QueueStorageState.ValidEmpty -> true
                else -> false
            }
        }

    /**
     * Clears only the V2 queue payload from device-protected storage.
     */
    fun clearQueue(context: Context): Boolean {
        synchronized(queueLock) {
            return try {
                prefs(context).edit().remove(KEY_QUEUE_PAYLOAD).commit()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to clear queue payload", e)
                false
            }
        }
    }

    /**
     * Atomically reconciles the Normal projection in the versioned DE Queue while preserving
     * existing non-Normal (e.g. Quick) queue entries.
     *
     * Invariants:
     * - Only modifies Normal entries; existing non-Normal entries retain their state and positions.
     * - Replaces all existing Normal entries with the authoritative [normalCandidates] (or clears them if empty).
     * - Sorts the merged queue using [DirectBootQueueItem.QUEUE_COMPARATOR] and truncates to [QUEUE_MAX_CAPACITY] (5).
     * - Fail-closed: rejects write if existing storage is CORRUPT or UNSUPPORTED_SCHEMA, preserving raw bytes.
     * - Non-destructive: leaves V1 scalar keys untouched.
     * - Synchronized via in-process [queueLock] with synchronous commit.
     */
    fun updateNormalQueue(
        context: Context,
        normalCandidates: List<DirectBootQueueItem>,
        now: Long = 0L
    ): NormalQueueUpdateResult {
        for (item in normalCandidates) {
            if (item.kind != DirectBootQueueItem.KIND_NORMAL) {
                return NormalQueueUpdateResult.RejectedIneligible(
                    "Candidate ${item.logicalId} has non-normal kind '${item.kind}'"
                )
            }
            val eligibility = item.evaluateEligibility(now = now, allowLegacyV1 = false)
            if (eligibility != QueueCandidateStatus.ELIGIBLE) {
                return NormalQueueUpdateResult.RejectedIneligible(
                    "Candidate ${item.logicalId} is ineligible: $eligibility"
                )
            }
        }

        val distinctLogicalIds = normalCandidates.map { it.logicalId }.toSet()
        if (distinctLogicalIds.size != normalCandidates.size) {
            return NormalQueueUpdateResult.RejectedIneligible(
                "Duplicate logical identities in normal candidate list"
            )
        }

        val normalTokens = normalCandidates
            .filter { it.instanceToken.isNotBlank() }
            .map { it.instanceToken }
        if (normalTokens.toSet().size != normalTokens.size) {
            return NormalQueueUpdateResult.RejectedIneligible(
                "Duplicate instanceTokens in normal candidate list"
            )
        }

        synchronized(queueLock) {
            val state = inspectQueueStorageState(context)
            val preservedNonNormal: List<DirectBootQueueItem> = when (state) {
                is QueueStorageState.Absent, is QueueStorageState.ValidEmpty -> emptyList()
                is QueueStorageState.ValidWithItems -> {
                    state.items.filter { it.kind != DirectBootQueueItem.KIND_NORMAL }
                }
                is QueueStorageState.Corrupt -> {
                    Log.w(TAG, "updateNormalQueue rejected: storage is corrupt (${state.reason}); fail-closed")
                    return NormalQueueUpdateResult.StorageCorrupt(state.reason)
                }
                is QueueStorageState.UnsupportedSchema -> {
                    Log.w(TAG, "updateNormalQueue rejected: storage has unsupported schema ${state.foundVersion}; fail-closed")
                    return NormalQueueUpdateResult.UnsupportedSchema(
                        foundVersion = state.foundVersion,
                        expectedVersion = state.expectedVersion
                    )
                }
            }

            val merged = ArrayList<DirectBootQueueItem>(preservedNonNormal.size + normalCandidates.size)
            merged.addAll(preservedNonNormal)
            merged.addAll(normalCandidates)

            merged.sortWith(DirectBootQueueItem.QUEUE_COMPARATOR)

            val retained = merged.take(QUEUE_MAX_CAPACITY)
            val retainedNormal = normalCandidates.filter { candidate ->
                retained.any { it.logicalId == candidate.logicalId && it.triggerTime == candidate.triggerTime }
            }

            val persisted = try {
                writeQueueInternal(context, retained)
            } catch (e: Exception) {
                Log.e(TAG, "Exception during writeQueueInternal in updateNormalQueue", e)
                return NormalQueueUpdateResult.PersistenceFailed(
                    details = "Exception during queue persistence: ${e.message}",
                    cause = e
                )
            }

            return if (persisted) {
                NormalQueueUpdateResult.Success(
                    completeQueue = retained,
                    retainedNormalCandidates = retainedNormal
                )
            } else {
                NormalQueueUpdateResult.PersistenceFailed("SharedPreferences commit returned false")
            }
        }
    }

    // =========================================================================
    // Legacy internal helpers
    // =========================================================================

    private sealed interface PreOsDecision {
        data class Ready(
            val snapshot: DirectBootAlarmSnapshot,
            val v2Diagnostics: Set<V2DiagnosticFlag>
        ) : PreOsDecision

        data class Blocked(val result: DirectBootFallbackScheduleResult) : PreOsDecision
    }

    private fun evaluatePreOsStateLocked(
        protectedContext: Context,
        snapshot: DirectBootAlarmSnapshot?,
        now: Long,
        v2DeliveryCapable: Boolean
    ): PreOsDecision {
        val diagnostics = LinkedHashSet<V2DiagnosticFlag>()

        val queueState = inspectQueueStorageState(protectedContext)
        val ownerResult = DirectBootDurableOwnerStore.read(protectedContext)
        val markerResult = DirectBootRegistrationMarker.read(protectedContext)

        val queueMatchesOccurrence = snapshot != null &&
            queueState is QueueStorageState.ValidWithItems &&
            queueState.items.any {
                it.kind == DirectBootQueueItem.KIND_NORMAL &&
                    it.alarmId == snapshot.alarmId &&
                    it.triggerTime == snapshot.triggerTime
            }

        when (queueState) {
            is QueueStorageState.Absent, is QueueStorageState.ValidEmpty -> Unit
            is QueueStorageState.ValidWithItems -> {
                if (queueMatchesOccurrence) {
                    if (!v2DeliveryCapable) {
                        diagnostics += V2DiagnosticFlag.QUEUE_MATCHING_OCCURRENCE_WHILE_DEFAULT_DENY
                    }
                } else {
                    diagnostics += V2DiagnosticFlag.QUEUE_UNRELATED_OCCURRENCE
                }
            }
            is QueueStorageState.Corrupt -> diagnostics += V2DiagnosticFlag.QUEUE_CORRUPT
            is QueueStorageState.UnsupportedSchema -> diagnostics += V2DiagnosticFlag.QUEUE_UNSUPPORTED_SCHEMA
        }

        when (markerResult) {
            is MarkerReadResult.Absent -> Unit
            is MarkerReadResult.Success -> {
                when (markerResult.marker.mainState) {
                    RegistrationMainState.IDLE -> Unit
                    RegistrationMainState.IN_FLIGHT -> {
                        if (!v2DeliveryCapable) {
                            diagnostics += V2DiagnosticFlag.MARKER_IN_FLIGHT_WHILE_DEFAULT_DENY
                        }
                    }
                    RegistrationMainState.FAILED_BLOCKED -> {
                        diagnostics += V2DiagnosticFlag.MARKER_FAILED_BLOCKED
                    }
                }
            }
            is MarkerReadResult.Corrupt -> diagnostics += V2DiagnosticFlag.MARKER_CORRUPT
            is MarkerReadResult.UnsupportedSchema -> diagnostics += V2DiagnosticFlag.MARKER_UNSUPPORTED_SCHEMA
        }

        var ownerMatchingHandover = false
        var ownerMatchingV2Active = false
        when (ownerResult) {
            is OwnerReadResult.Absent -> Unit
            is OwnerReadResult.Success -> {
                val owner = ownerResult.owner
                when (owner.state) {
                    OwnerState.IDLE -> Unit
                    OwnerState.HANDOVER_PENDING -> {
                        val claim = owner.handoverClaim
                        if (snapshot != null &&
                            claim != null &&
                            claim.alarmId == snapshot.alarmId &&
                            claim.triggerTime == snapshot.triggerTime
                        ) {
                            ownerMatchingHandover = true
                        } else {
                            diagnostics += V2DiagnosticFlag.OWNER_UNRELATED_OCCURRENCE_ACTIVE
                        }
                    }
                    OwnerState.V2_ACTIVE -> {
                        val session = owner.activeSession
                        if (snapshot != null &&
                            session != null &&
                            session.alarmId == snapshot.alarmId &&
                            session.triggerTime == snapshot.triggerTime
                        ) {
                            ownerMatchingV2Active = true
                        } else {
                            diagnostics += V2DiagnosticFlag.OWNER_UNRELATED_OCCURRENCE_ACTIVE
                        }
                    }
                }
            }
            is OwnerReadResult.Corrupt -> if (!v2DeliveryCapable) {
                diagnostics += V2DiagnosticFlag.OWNER_CORRUPT_WHILE_DEFAULT_DENY
            }
            is OwnerReadResult.UnsupportedSchema -> if (!v2DeliveryCapable) {
                diagnostics += V2DiagnosticFlag.OWNER_UNSUPPORTED_WHILE_DEFAULT_DENY
            }
        }

        // Snapshot target validation (strictly non-destructive: NEVER calls clear() on failure/overdue)
        if (snapshot == null) {
            return PreOsDecision.Blocked(
                DirectBootFallbackScheduleResult.NoSchedulableTarget(
                    reason = NoTargetReason.SNAPSHOT_ABSENT,
                    v2Diagnostics = diagnostics
                )
            )
        }

        if (snapshot.schemaVersion != DirectBootAlarmSnapshot.CURRENT_SCHEMA_VERSION ||
            snapshot.alarmId <= 0L ||
            snapshot.triggerTime <= 0L
        ) {
            return PreOsDecision.Blocked(
                DirectBootFallbackScheduleResult.NoSchedulableTarget(
                    reason = NoTargetReason.INVALID_SNAPSHOT,
                    alarmId = snapshot.alarmId,
                    triggerTime = snapshot.triggerTime,
                    v2Diagnostics = diagnostics
                )
            )
        }

        if (now <= 0L) {
            return PreOsDecision.Blocked(
                DirectBootFallbackScheduleResult.NoSchedulableTarget(
                    reason = NoTargetReason.INVALID_CLOCK_NOW,
                    alarmId = snapshot.alarmId,
                    triggerTime = snapshot.triggerTime,
                    v2Diagnostics = diagnostics
                )
            )
        }

        if (snapshot.updatedAt > 0L && now < snapshot.updatedAt) {
            diagnostics += V2DiagnosticFlag.CLOCK_ROLLBACK_DETECTED
            Log.w(
                TAG,
                "Clock rollback observed for alarm ${snapshot.alarmId}: now=$now < updatedAt=${snapshot.updatedAt}"
            )
        }

        if (snapshot.triggerTime <= now) {
            return PreOsDecision.Blocked(
                DirectBootFallbackScheduleResult.NoSchedulableTarget(
                    reason = NoTargetReason.TRIGGER_NOT_IN_FUTURE_PRESERVED,
                    alarmId = snapshot.alarmId,
                    triggerTime = snapshot.triggerTime,
                    v2Diagnostics = diagnostics
                )
            )
        }

        if (hasFiredWitnessLocked(protectedContext, snapshot.alarmId, snapshot.triggerTime)) {
            return PreOsDecision.Blocked(
                DirectBootFallbackScheduleResult.NoSchedulableTarget(
                    reason = NoTargetReason.ALREADY_FIRED_WITNESS,
                    alarmId = snapshot.alarmId,
                    triggerTime = snapshot.triggerTime,
                    v2Diagnostics = diagnostics
                )
            )
        }

        // Same-occurrence anomalous DurableOwner always fails closed as UNKNOWN
        if (ownerMatchingHandover) {
            return PreOsDecision.Blocked(
                DirectBootFallbackScheduleResult.AuthorityUnknown(
                    alarmId = snapshot.alarmId,
                    triggerTime = snapshot.triggerTime,
                    reason = AuthorityUnknownReason.DURABLE_OWNER_SAME_OCCURRENCE_HANDOVER_PENDING,
                    detail = "Same-occurrence DurableOwner HANDOVER_PENDING present"
                )
            )
        }
        if (ownerMatchingV2Active) {
            return if (v2DeliveryCapable) {
                PreOsDecision.Blocked(
                    DirectBootFallbackScheduleResult.AuthorityRejected(
                        alarmId = snapshot.alarmId,
                        triggerTime = snapshot.triggerTime,
                        detail = "Same-occurrence V2_ACTIVE already owns delivery"
                    )
                )
            } else {
                PreOsDecision.Blocked(
                    DirectBootFallbackScheduleResult.AuthorityUnknown(
                        alarmId = snapshot.alarmId,
                        triggerTime = snapshot.triggerTime,
                        reason = AuthorityUnknownReason.DURABLE_OWNER_SAME_OCCURRENCE_V2_ACTIVE,
                        detail = "Same-occurrence DurableOwner V2_ACTIVE present under DEFAULT_DENY"
                    )
                )
            }
        }

        // Additional authority checks ONLY when V2 delivery is genuinely capable (unreachable in R1 production)
        if (v2DeliveryCapable) {
            when (ownerResult) {
                is OwnerReadResult.Corrupt -> return PreOsDecision.Blocked(
                    DirectBootFallbackScheduleResult.AuthorityUnknown(
                        snapshot.alarmId,
                        snapshot.triggerTime,
                        AuthorityUnknownReason.DURABLE_OWNER_CORRUPT_WHILE_V2_CAPABLE,
                        ownerResult.reason
                    )
                )
                is OwnerReadResult.UnsupportedSchema -> return PreOsDecision.Blocked(
                    DirectBootFallbackScheduleResult.AuthorityUnknown(
                        snapshot.alarmId,
                        snapshot.triggerTime,
                        AuthorityUnknownReason.DURABLE_OWNER_UNSUPPORTED_WHILE_V2_CAPABLE,
                        "Unsupported owner schema ${ownerResult.foundVersion}"
                    )
                )
                else -> Unit
            }

            if (queueState is QueueStorageState.Corrupt || queueState is QueueStorageState.UnsupportedSchema) {
                return PreOsDecision.Blocked(
                    DirectBootFallbackScheduleResult.AuthorityUnknown(
                        snapshot.alarmId,
                        snapshot.triggerTime,
                        AuthorityUnknownReason.V2_QUEUE_CORRUPT_OR_UNSUPPORTED_WHILE_V2_CAPABLE,
                        "V2 queue unverifiable while V2 delivery capable"
                    )
                )
            }

            if (markerResult is MarkerReadResult.Success &&
                markerResult.marker.mainState == RegistrationMainState.IN_FLIGHT
            ) {
                return PreOsDecision.Blocked(
                    DirectBootFallbackScheduleResult.AuthorityUnknown(
                        snapshot.alarmId,
                        snapshot.triggerTime,
                        AuthorityUnknownReason.V2_MARKER_IN_FLIGHT_WHILE_V2_CAPABLE,
                        "V2 registration marker IN_FLIGHT"
                    )
                )
            }

            if (queueMatchesOccurrence) {
                val activeId = (markerResult as? MarkerReadResult.Success)?.marker?.activeIdentity
                val v2Confirmed = activeId != null &&
                    activeId.alarmId == snapshot.alarmId &&
                    activeId.triggerTime == snapshot.triggerTime
                return if (v2Confirmed) {
                    PreOsDecision.Blocked(
                        DirectBootFallbackScheduleResult.AuthorityRejected(
                            alarmId = snapshot.alarmId,
                            triggerTime = snapshot.triggerTime,
                            detail = "Verified V2 activeIdentity owns same occurrence"
                        )
                    )
                } else {
                    PreOsDecision.Blocked(
                        DirectBootFallbackScheduleResult.AuthorityUnknown(
                            alarmId = snapshot.alarmId,
                            triggerTime = snapshot.triggerTime,
                            reason = AuthorityUnknownReason.V2_QUEUE_MARKER_MISMATCH_WHILE_V2_CAPABLE,
                            detail = "V2 queue matches occurrence without confirmed activeIdentity"
                        )
                    )
                }
            }

            // B-C7-02: When V2 delivery IS genuinely capable, suppress V1 dual-registration even for a distinct alarmId
            val activeId = (markerResult as? MarkerReadResult.Success)?.marker?.activeIdentity
            if (activeId != null) {
                return PreOsDecision.Blocked(
                    DirectBootFallbackScheduleResult.AuthorityRejected(
                        alarmId = snapshot.alarmId,
                        triggerTime = snapshot.triggerTime,
                        detail = "Verified V2 activeIdentity already owns DirectBoot delivery"
                    )
                )
            }
            if (queueState is QueueStorageState.ValidWithItems &&
                queueState.items.any { it.triggerTime > now }
            ) {
                return PreOsDecision.Blocked(
                    DirectBootFallbackScheduleResult.AuthorityUnknown(
                        alarmId = snapshot.alarmId,
                        triggerTime = snapshot.triggerTime,
                        reason = AuthorityUnknownReason.V2_QUEUE_MARKER_MISMATCH_WHILE_V2_CAPABLE,
                        detail = "Active V2 queue items present while V2 delivery capable"
                    )
                )
            }
        }

        return PreOsDecision.Ready(snapshot = snapshot, v2Diagnostics = diagnostics)
    }

    private fun writeLocked(context: Context, snapshot: DirectBootAlarmSnapshot): Boolean =
        prefs(context).edit()
            .putInt(KEY_SCHEMA_VERSION, snapshot.schemaVersion)
            .putLong(KEY_ALARM_ID, snapshot.alarmId)
            .putLong(KEY_TRIGGER_TIME, snapshot.triggerTime)
            .putString(KEY_LABEL, snapshot.label)
            .putString(KEY_TIME_LABEL, snapshot.timeLabel)
            .putBoolean(KEY_PLAY_DEFAULT_SOUND, snapshot.playDefaultSound)
            .putBoolean(KEY_VIBRATION_ENABLED, snapshot.vibrationEnabled)
            .putLong(KEY_UPDATED_AT, snapshot.updatedAt)
            .putInt(KEY_V1_GENERATION, snapshot.generation)
            .putString(KEY_TIMEZONE_POLICY, snapshot.timezonePolicy)
            .putString(KEY_FIXED_TIMEZONE_ID, snapshot.fixedTimezoneId)
            .commit()

    @VisibleForTesting
    internal fun scheduleFallback(
        context: Context,
        snapshot: DirectBootAlarmSnapshot,
        v2Diagnostics: Set<V2DiagnosticFlag> = emptySet(),
        alarmManagerProvider: (Context) -> AlarmManager? = { ctx ->
            ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        },
        canScheduleExactAlarms: (AlarmManager) -> Boolean = { am ->
            Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()
        },
        operationPendingIntentProvider: (Context, DirectBootAlarmSnapshot) -> PendingIntent? = { ctx, snap ->
            DirectBootAlarmReceiver.pendingIntent(ctx, snap)
        },
        showPendingIntentProvider: (Context, DirectBootAlarmSnapshot) -> PendingIntent? = { ctx, snap ->
            showIntent(ctx, snap)
        },
        alarmClockRegistrar: (AlarmManager, AlarmManager.AlarmClockInfo, PendingIntent) -> Unit = { am, info, op ->
            am.setAlarmClock(info, op)
        },
        exactIdleRegistrar: (AlarmManager, Long, PendingIntent) -> Unit = { am, triggerAt, op ->
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, op)
        }
    ): DirectBootFallbackScheduleResult {
        val protectedContext = protectedContext(context)
        val alarmManager = alarmManagerProvider(protectedContext)
            ?: return DirectBootFallbackScheduleResult.RegistrationFailed(
                alarmId = snapshot.alarmId,
                triggerTime = snapshot.triggerTime,
                stage = FallbackFailureStage.ALARM_MANAGER_UNAVAILABLE,
                cause = IllegalStateException("AlarmManager service unavailable")
            )

        if (!canScheduleExactAlarms(alarmManager)) {
            Log.w(TAG, "Exact alarm permission denied during Direct Boot for alarm ${snapshot.alarmId}")
            return DirectBootFallbackScheduleResult.PermissionDenied(
                alarmId = snapshot.alarmId,
                triggerTime = snapshot.triggerTime,
                reason = "AlarmManager.canScheduleExactAlarms() returned false"
            )
        }

        val operation = operationPendingIntentProvider(protectedContext, snapshot)
            ?: return DirectBootFallbackScheduleResult.PendingIntentUnavailable(
                alarmId = snapshot.alarmId,
                triggerTime = snapshot.triggerTime,
                stage = FallbackFailureStage.OPERATION_INTENT_UNAVAILABLE
            )

        val showPendingIntent = showPendingIntentProvider(protectedContext, snapshot)
            ?: return DirectBootFallbackScheduleResult.PendingIntentUnavailable(
                alarmId = snapshot.alarmId,
                triggerTime = snapshot.triggerTime,
                stage = FallbackFailureStage.SHOW_INTENT_UNAVAILABLE
            )

        return try {
            alarmClockRegistrar(
                alarmManager,
                AlarmManager.AlarmClockInfo(snapshot.triggerTime, showPendingIntent),
                operation
            )
            DirectBootFallbackScheduleResult.ArmedAlarmClock(
                alarmId = snapshot.alarmId,
                triggerTime = snapshot.triggerTime,
                v2Diagnostics = v2Diagnostics
            )
        } catch (primarySe: SecurityException) {
            Log.w(TAG, "setAlarmClock denied during Direct Boot; attempting exact-idle fallback", primarySe)
            try {
                exactIdleRegistrar(alarmManager, snapshot.triggerTime, operation)
                DirectBootFallbackScheduleResult.ArmedExactIdleFallback(
                    alarmId = snapshot.alarmId,
                    triggerTime = snapshot.triggerTime,
                    primarySecurityException = primarySe,
                    v2Diagnostics = v2Diagnostics
                )
            } catch (fallbackSe: SecurityException) {
                Log.e(TAG, "Direct-Boot exact-idle fallback blocked by SecurityException", fallbackSe)
                DirectBootFallbackScheduleResult.SecurityBlocked(
                    alarmId = snapshot.alarmId,
                    triggerTime = snapshot.triggerTime,
                    primaryCause = primarySe,
                    fallbackCause = fallbackSe
                )
            } catch (fallbackEx: Throwable) {
                Log.e(TAG, "Direct-Boot exact-idle fallback failed", fallbackEx)
                DirectBootFallbackScheduleResult.RegistrationFailed(
                    alarmId = snapshot.alarmId,
                    triggerTime = snapshot.triggerTime,
                    stage = FallbackFailureStage.EXACT_IDLE_FALLBACK_SET,
                    cause = fallbackEx,
                    primarySecurityException = primarySe
                )
            }
        } catch (primaryEx: Throwable) {
            Log.e(TAG, "Direct-Boot alarm registration failed", primaryEx)
            DirectBootFallbackScheduleResult.RegistrationFailed(
                alarmId = snapshot.alarmId,
                triggerTime = snapshot.triggerTime,
                stage = FallbackFailureStage.ALARM_CLOCK_SET,
                cause = primaryEx
            )
        }
    }

    private fun showIntent(context: Context, snapshot: DirectBootAlarmSnapshot): PendingIntent? {
        val launch = DirectBootAlarmActivity.intent(
            context = context,
            alarmId = snapshot.alarmId,
            timeLabel = snapshot.timeLabel,
            generation = 0,
            instanceToken = "",
            restoreEpoch = 0L,
            triggerTime = snapshot.triggerTime
        )
        return PendingIntent.getActivity(
            context,
            DIRECT_BOOT_SHOW_REQUEST_CODE,
            launch,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun prefs(context: Context) = protectedContext(context).getSharedPreferences(
        PREFS_NAME,
        Context.MODE_PRIVATE
    )

    private fun protectedContext(context: Context): Context {
        return if (context.isDeviceProtectedStorage) context else context.createDeviceProtectedStorageContext()
    }

    private fun formatTriggerTime(context: Context, triggerTime: Long): String =
        AlarmTimeFormatter.format(triggerTime, DateFormat.is24HourFormat(context))

    // =========================================================================
    // KNO-75 G4-STEP9-D4 Debug-Only Isolated DE Capability Grant
    // =========================================================================

    private fun isD4CapabilityAllowed(): Boolean = BuildConfig.DEBUG && d4DebugBuildProvider()

    internal fun writeD4IsolatedCapability(
        context: Context,
        grant: D4IsolatedCapabilityGrant
    ): Boolean {
        if (!isD4CapabilityAllowed()) return false
        val protectedContext = protectedContext(context)
        val json = serializeD4GrantIfValid(grant) ?: return false
        return synchronized(DirectBootStorageLock.lock) {
            try {
                prefs(protectedContext).edit()
                    .putString(KEY_D4_ISOLATED_CAPABILITY, json)
                    .commit()
            } catch (e: Exception) {
                Log.w(TAG, "Failed to persist D4 isolated capability grant", e)
                false
            }
        }
    }

    internal fun readD4IsolatedCapability(context: Context): D4IsolatedCapabilityGrant? {
        if (!isD4CapabilityAllowed()) return null
        val protectedContext = protectedContext(context)
        return synchronized(DirectBootStorageLock.lock) {
            parseD4GrantLocked(prefs(protectedContext).getString(KEY_D4_ISOLATED_CAPABILITY, null))
        }
    }

    internal fun revokeD4IsolatedCapability(context: Context): Boolean {
        if (!isD4CapabilityAllowed()) return false
        val protectedContext = protectedContext(context)
        return synchronized(DirectBootStorageLock.lock) {
            try {
                val prefStore = prefs(protectedContext)
                val raw = prefStore.getString(KEY_D4_ISOLATED_CAPABILITY, null) ?: return@synchronized true
                val parsed = parseD4GrantLocked(raw)
                if (parsed == null) {
                    prefStore.edit().remove(KEY_D4_ISOLATED_CAPABILITY).commit()
                } else {
                    val revokedJson = serializeD4GrantUnchecked(parsed.copy(revoked = true))
                    prefStore.edit().putString(KEY_D4_ISOLATED_CAPABILITY, revokedJson).commit()
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to revoke D4 isolated capability grant", e)
                false
            }
        }
    }

    internal fun hasValidD4CapabilityForBoot(
        context: Context,
        nowEpochMs: Long = d4ClockProvider()
    ): Boolean {
        if (!isD4CapabilityAllowed()) return false
        val protectedContext = protectedContext(context)
        return synchronized(DirectBootStorageLock.lock) {
            val grant = parseD4GrantLocked(
                prefs(protectedContext).getString(KEY_D4_ISOLATED_CAPABILITY, null)
            ) ?: return@synchronized false
            if (!isD4GrantActiveAtBootAndTimeLocked(protectedContext, grant, nowEpochMs)) {
                return@synchronized false
            }
            val queueState = inspectQueueStorageState(protectedContext)
            if (queueState !is QueueStorageState.ValidWithItems) {
                return@synchronized false
            }
            val head = queueState.items.firstOrNull() ?: return@synchronized false
            if (head.kind != DirectBootQueueItem.KIND_NORMAL) {
                return@synchronized false
            }
            grant.allowedOccurrences.any { occ ->
                !occ.admitted &&
                    occ.alarmId == head.alarmId &&
                    occ.generation == head.generation &&
                    occ.instanceToken == head.instanceToken &&
                    occ.triggerTime == head.triggerTime &&
                    occ.restoreEpoch == head.restoreEpoch &&
                    head.instanceToken.contains(grant.sessionToken)
            }
        }
    }

    internal fun isD4OccurrenceAdmissible(
        context: Context,
        identity: DirectBootV2NormalIntentIdentity,
        nowEpochMs: Long = d4ClockProvider()
    ): Boolean {
        if (!isD4CapabilityAllowed()) return false
        if (identity.kind != DirectBootV2NormalIntentIdentity.KIND_NORMAL) return false
        val protectedContext = protectedContext(context)
        return synchronized(DirectBootStorageLock.lock) {
            val grant = parseD4GrantLocked(
                prefs(protectedContext).getString(KEY_D4_ISOLATED_CAPABILITY, null)
            ) ?: return@synchronized false
            if (!isD4GrantActiveAtBootAndTimeLocked(protectedContext, grant, nowEpochMs)) {
                return@synchronized false
            }
            grant.allowedOccurrences.any { occ ->
                !occ.admitted &&
                    occ.alarmId == identity.alarmId &&
                    occ.generation == identity.generation &&
                    occ.instanceToken == identity.instanceToken &&
                    occ.triggerTime == identity.triggerTime &&
                    occ.restoreEpoch == identity.restoreEpoch &&
                    identity.instanceToken.contains(grant.sessionToken)
            }
        }
    }

    internal fun isD4OccurrenceAuthorizedForService(
        context: Context,
        candidate: IncomingStartCandidate,
        nowEpochMs: Long = d4ClockProvider()
    ): Boolean {
        if (!isD4CapabilityAllowed()) return false
        if (candidate.kind != DirectBootV2NormalIntentIdentity.KIND_NORMAL) return false
        val protectedContext = protectedContext(context)
        return synchronized(DirectBootStorageLock.lock) {
            val grant = parseD4GrantLocked(
                prefs(protectedContext).getString(KEY_D4_ISOLATED_CAPABILITY, null)
            ) ?: return@synchronized false
            if (!isD4GrantActiveAtBootAndTimeLocked(protectedContext, grant, nowEpochMs)) {
                return@synchronized false
            }
            grant.allowedOccurrences.any { occ ->
                occ.admitted &&
                    occ.alarmId == candidate.alarmId &&
                    occ.generation == candidate.generation &&
                    occ.instanceToken == candidate.instanceToken &&
                    occ.triggerTime == candidate.triggerTime &&
                    occ.restoreEpoch == candidate.restoreEpoch &&
                    candidate.instanceToken.contains(grant.sessionToken)
            }
        }
    }

    internal fun isD4ScopedOccurrence(identity: FiredOccurrenceIdentity): Boolean {
        return identity.alarmId == D4_ALARM_ID_1 ||
            identity.alarmId == D4_ALARM_ID_2 ||
            identity.instanceToken.startsWith("d4-v2-token-") ||
            identity.provenance == "D4_TEST"
    }

    internal fun prepareD4TransitionAdmissionLocked(
        context: Context,
        identity: FiredOccurrenceIdentity,
        nowEpochMs: Long = d4ClockProvider()
    ): D4TransitionAdmissionPrepResult {
        if (!isD4ScopedOccurrence(identity)) {
            return D4TransitionAdmissionPrepResult.NotD4Route
        }
        if (!isD4CapabilityAllowed()) {
            return D4TransitionAdmissionPrepResult.Rejected("D4 capability disabled in non-Debug build")
        }
        if (identity.kind != DirectBootDeliveryRecord.KIND_NORMAL) {
            return D4TransitionAdmissionPrepResult.Rejected("D4 transition requires NORMAL kind")
        }
        val protectedContext = protectedContext(context)
        val raw = prefs(protectedContext).getString(KEY_D4_ISOLATED_CAPABILITY, null)
            ?: return D4TransitionAdmissionPrepResult.Rejected("D4 capability grant absent")
        val grant = parseD4GrantLocked(raw)
            ?: return D4TransitionAdmissionPrepResult.Rejected("D4 capability grant corrupt or invalid schema")
        if (grant.revoked) {
            return D4TransitionAdmissionPrepResult.Rejected("D4 capability grant revoked")
        }
        if (nowEpochMs <= 0L || nowEpochMs < grant.issuedAtEpochMs || nowEpochMs > grant.expiryEpochMs) {
            return D4TransitionAdmissionPrepResult.Rejected("D4 capability grant expired or clock invalid (now=$nowEpochMs)")
        }
        if (d4ClockProvider !== defaultD4Clock) {
            val clockNow = d4ClockProvider()
            if (clockNow <= 0L || clockNow < grant.issuedAtEpochMs || clockNow > grant.expiryEpochMs) {
                return D4TransitionAdmissionPrepResult.Rejected("D4 capability clock outside valid TTL window (clock=$clockNow)")
            }
        }
        val currentBootCount = bootCountProvider(protectedContext)
            ?: return D4TransitionAdmissionPrepResult.Rejected("D4 BOOT_COUNT unavailable")
        if (currentBootCount < 0 || currentBootCount != grant.targetBootCount) {
            return D4TransitionAdmissionPrepResult.Rejected(
                "D4 BOOT_COUNT mismatch (current=$currentBootCount, target=${grant.targetBootCount})"
            )
        }
        val matchIndex = grant.allowedOccurrences.indexOfFirst { occ ->
            occ.alarmId == identity.alarmId &&
                occ.generation == identity.generation &&
                occ.instanceToken == identity.instanceToken &&
                occ.triggerTime == identity.triggerTime &&
                occ.restoreEpoch == identity.restoreEpoch &&
                identity.instanceToken.contains(grant.sessionToken)
        }
        if (matchIndex < 0) {
            return D4TransitionAdmissionPrepResult.Rejected("D4 exact occurrence or sessionToken mismatch")
        }
        if (grant.allowedOccurrences[matchIndex].admitted) {
            return D4TransitionAdmissionPrepResult.Rejected("D4 occurrence already admitted (replay/resend forbidden)")
        }
        val updatedOccurrences = grant.allowedOccurrences.mapIndexed { idx, occ ->
            if (idx == matchIndex) occ.copy(admitted = true) else occ
        }
        val updatedJson = serializeD4GrantUnchecked(grant.copy(allowedOccurrences = updatedOccurrences))
        if (parseD4GrantLocked(updatedJson) == null) {
            return D4TransitionAdmissionPrepResult.Rejected("D4 updated grant failed structural verification")
        }
        return D4TransitionAdmissionPrepResult.Authorized(updatedJson)
    }

    internal fun prepareD4OccurrenceAdmittedJsonIfMatching(
        context: Context,
        identity: FiredOccurrenceIdentity,
        nowEpochMs: Long = d4ClockProvider()
    ): String? {
        return (prepareD4TransitionAdmissionLocked(context, identity, nowEpochMs) as? D4TransitionAdmissionPrepResult.Authorized)
            ?.updatedGrantJson
    }

    internal fun removeD4QueueItemsExact(context: Context): D4ExactCleanupResult {
        if (!isD4CapabilityAllowed()) {
            return D4ExactCleanupResult.Blocked("D4 capability disabled in non-Debug build")
        }
        val protectedContext = protectedContext(context)
        return synchronized(DirectBootStorageLock.lock) {
            val rawGrant = prefs(protectedContext).getString(KEY_D4_ISOLATED_CAPABILITY, null)
            val parsedGrant = if (rawGrant != null) {
                parseD4GrantLocked(rawGrant)
                    ?: return@synchronized D4ExactCleanupResult.Blocked(
                        "D4 isolated capability grant is corrupt or unsupported schema"
                    )
            } else {
                null
            }

            when (val queueState = inspectQueueStorageState(protectedContext)) {
                is QueueStorageState.Corrupt -> {
                    D4ExactCleanupResult.Blocked("DE Queue storage is corrupt: ${queueState.reason}")
                }
                is QueueStorageState.UnsupportedSchema -> {
                    D4ExactCleanupResult.Blocked("DE Queue unsupported schema version ${queueState.foundVersion}")
                }
                is QueueStorageState.Absent, is QueueStorageState.ValidEmpty -> {
                    D4ExactCleanupResult.NothingToRemove(preservedCount = 0)
                }
                is QueueStorageState.ValidWithItems -> {
                    val items = queueState.items
                    val d4MarkerItems = items.filter {
                        it.alarmId == D4_ALARM_ID_1 ||
                            it.alarmId == D4_ALARM_ID_2 ||
                            it.instanceToken.startsWith("d4-v2-token-")
                    }
                    if (d4MarkerItems.isEmpty()) {
                        return@synchronized D4ExactCleanupResult.NothingToRemove(preservedCount = items.size)
                    }
                    if (parsedGrant == null) {
                        return@synchronized D4ExactCleanupResult.Blocked(
                            "D4 Queue contains D4-scoped item(s) but D4 capability grant is absent"
                        )
                    }
                    if (parsedGrant.revoked ||
                        parsedGrant.testSuiteTag != D4_TEST_SUITE_TAG ||
                        parsedGrant.sessionToken.isBlank()
                    ) {
                        return@synchronized D4ExactCleanupResult.Blocked(
                            "D4 capability grant is revoked or lacks D4 test ownership"
                        )
                    }

                    val toRemove = HashSet<DirectBootQueueItem>(d4MarkerItems.size)
                    for (item in d4MarkerItems) {
                        val exactMatch = item.kind == DirectBootQueueItem.KIND_NORMAL &&
                            parsedGrant.allowedOccurrences.any { occ ->
                                occ.alarmId == item.alarmId &&
                                    occ.generation == item.generation &&
                                    occ.instanceToken == item.instanceToken &&
                                    occ.triggerTime == item.triggerTime &&
                                    occ.restoreEpoch == item.restoreEpoch &&
                                    item.instanceToken.contains(parsedGrant.sessionToken) &&
                                    parsedGrant.testSuiteTag == D4_TEST_SUITE_TAG
                            }
                        if (!exactMatch) {
                            return@synchronized D4ExactCleanupResult.Blocked(
                                "Mixed or unmatchable D4 queue item detected (alarmId=${item.alarmId}, token=${item.instanceToken}); zero queue mutation performed"
                            )
                        }
                        toRemove.add(item)
                    }

                    val preserved = items.filterNot { it in toRemove }
                    if (toRemove.isEmpty()) {
                        D4ExactCleanupResult.NothingToRemove(preservedCount = preserved.size)
                    } else if (writeQueueInternal(protectedContext, preserved)) {
                        D4ExactCleanupResult.Removed(
                            removedCount = toRemove.size,
                            preservedCount = preserved.size
                        )
                    } else {
                        D4ExactCleanupResult.PersistenceFailed("SharedPreferences commit returned false")
                    }
                }
            }
        }
    }

    internal fun isCeAlarmOwnedByD4Grant(
        context: Context,
        alarm: Alarm,
        expectedLabel: String
    ): Boolean {
        if (!isD4CapabilityAllowed()) return false
        if (expectedLabel.isBlank() || alarm.label != expectedLabel) return false
        val grant = readD4IsolatedCapability(context) ?: return false
        if (grant.revoked || grant.testSuiteTag != D4_TEST_SUITE_TAG || grant.sessionToken.isBlank()) {
            return false
        }
        return grant.allowedOccurrences.any { occ ->
            occ.alarmId == alarm.id &&
                occ.triggerTime == alarm.nextTriggerTime &&
                occ.instanceToken == "d4-v2-token-${alarm.id}-${grant.sessionToken}"
        }
    }

    private fun isD4GrantActiveAtBootAndTimeLocked(
        protectedContext: Context,
        grant: D4IsolatedCapabilityGrant,
        nowEpochMs: Long
    ): Boolean {
        if (grant.revoked) return false
        if (nowEpochMs <= 0L || nowEpochMs < grant.issuedAtEpochMs || nowEpochMs > grant.expiryEpochMs) {
            return false
        }
        val currentBootCount = bootCountProvider(protectedContext) ?: return false
        if (currentBootCount < 0 || currentBootCount != grant.targetBootCount) {
            return false
        }
        return true
    }

    private fun parseD4GrantLocked(raw: String?): D4IsolatedCapabilityGrant? {
        if (raw.isNullOrBlank()) return null
        return try {
            val root = JSONObject(raw)
            if (root.optInt("schemaVersion", -1) != D4_SCHEMA_VERSION) return null
            if (root.optString("testSuiteTag", "") != D4_TEST_SUITE_TAG) return null
            val sessionToken = root.optString("sessionToken", "")
            if (sessionToken.isBlank()) return null
            val issuedAtEpochMs = root.optLong("issuedAtEpochMs", -1L)
            val expiryEpochMs = root.optLong("expiryEpochMs", -1L)
            if (issuedAtEpochMs <= 0L || expiryEpochMs <= issuedAtEpochMs) return null
            if ((expiryEpochMs - issuedAtEpochMs) > D4_MAX_TTL_MS) return null
            if (!root.has("targetBootCount")) return null
            val targetBootCount = root.optInt("targetBootCount", -1)
            if (targetBootCount < 0) return null
            val revoked = root.optBoolean("revoked", false)
            val arr = root.optJSONArray("allowedOccurrences") ?: return null
            if (arr.length() == 0 || arr.length() > 2) return null

            val occurrences = ArrayList<D4IsolatedOccurrenceGrant>(arr.length())
            val seenAlarmIds = HashSet<Long>(arr.length())
            val seenTokens = HashSet<String>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: return null
                val alarmId = obj.optLong("alarmId", -1L)
                if (alarmId != D4_ALARM_ID_1 && alarmId != D4_ALARM_ID_2) return null
                val generation = obj.optInt("generation", 0)
                if (generation < 1) return null
                val instanceToken = obj.optString("instanceToken", "")
                if (instanceToken.isBlank() || !instanceToken.contains(sessionToken)) return null
                val triggerTime = obj.optLong("triggerTime", -1L)
                if (triggerTime <= 0L) return null
                val restoreEpoch = obj.optLong("restoreEpoch", -1L)
                if (restoreEpoch <= 0L) return null
                val admitted = obj.optBoolean("admitted", false)
                if (!seenAlarmIds.add(alarmId) || !seenTokens.add(instanceToken)) return null
                occurrences.add(
                    D4IsolatedOccurrenceGrant(
                        alarmId = alarmId,
                        generation = generation,
                        instanceToken = instanceToken,
                        triggerTime = triggerTime,
                        restoreEpoch = restoreEpoch,
                        admitted = admitted
                    )
                )
            }
            D4IsolatedCapabilityGrant(
                schemaVersion = D4_SCHEMA_VERSION,
                testSuiteTag = D4_TEST_SUITE_TAG,
                sessionToken = sessionToken,
                issuedAtEpochMs = issuedAtEpochMs,
                expiryEpochMs = expiryEpochMs,
                targetBootCount = targetBootCount,
                allowedOccurrences = occurrences,
                revoked = revoked
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun serializeD4GrantIfValid(grant: D4IsolatedCapabilityGrant): String? {
        if (grant.schemaVersion != D4_SCHEMA_VERSION ||
            grant.testSuiteTag != D4_TEST_SUITE_TAG ||
            grant.sessionToken.isBlank() ||
            grant.issuedAtEpochMs <= 0L ||
            grant.expiryEpochMs <= grant.issuedAtEpochMs ||
            (grant.expiryEpochMs - grant.issuedAtEpochMs) > D4_MAX_TTL_MS ||
            grant.targetBootCount < 0 ||
            grant.allowedOccurrences.isEmpty() ||
            grant.allowedOccurrences.size > 2
        ) {
            return null
        }
        val seenAlarmIds = HashSet<Long>(grant.allowedOccurrences.size)
        val seenTokens = HashSet<String>(grant.allowedOccurrences.size)
        for (occ in grant.allowedOccurrences) {
            if ((occ.alarmId != D4_ALARM_ID_1 && occ.alarmId != D4_ALARM_ID_2) ||
                occ.generation < 1 ||
                occ.instanceToken.isBlank() ||
                !occ.instanceToken.contains(grant.sessionToken) ||
                occ.triggerTime <= 0L ||
                occ.restoreEpoch <= 0L ||
                !seenAlarmIds.add(occ.alarmId) ||
                !seenTokens.add(occ.instanceToken)
            ) {
                return null
            }
        }
        return serializeD4GrantUnchecked(grant)
    }

    private fun serializeD4GrantUnchecked(grant: D4IsolatedCapabilityGrant): String {
        val arr = JSONArray()
        grant.allowedOccurrences.forEach { occ ->
            arr.put(
                JSONObject().apply {
                    put("alarmId", occ.alarmId)
                    put("generation", occ.generation)
                    put("instanceToken", occ.instanceToken)
                    put("triggerTime", occ.triggerTime)
                    put("restoreEpoch", occ.restoreEpoch)
                    put("admitted", occ.admitted)
                }
            )
        }
        return JSONObject().apply {
            put("schemaVersion", grant.schemaVersion)
            put("testSuiteTag", grant.testSuiteTag)
            put("sessionToken", grant.sessionToken)
            put("issuedAtEpochMs", grant.issuedAtEpochMs)
            put("expiryEpochMs", grant.expiryEpochMs)
            put("targetBootCount", grant.targetBootCount)
            put("allowedOccurrences", arr)
            put("revoked", grant.revoked)
        }.toString()
    }
}

internal sealed interface D4TransitionAdmissionPrepResult {
    data object NotD4Route : D4TransitionAdmissionPrepResult
    data class Authorized(val updatedGrantJson: String) : D4TransitionAdmissionPrepResult
    data class Rejected(val reason: String) : D4TransitionAdmissionPrepResult
}

internal sealed interface D4ExactCleanupResult {
    data class Removed(val removedCount: Int, val preservedCount: Int) : D4ExactCleanupResult
    data class NothingToRemove(val preservedCount: Int) : D4ExactCleanupResult
    data class Blocked(val reason: String) : D4ExactCleanupResult
    data class PersistenceFailed(val reason: String) : D4ExactCleanupResult
}

internal data class D4IsolatedOccurrenceGrant(
    val alarmId: Long,
    val generation: Int,
    val instanceToken: String,
    val triggerTime: Long,
    val restoreEpoch: Long,
    val admitted: Boolean = false
)

internal data class D4IsolatedCapabilityGrant(
    val schemaVersion: Int = 1,
    val testSuiteTag: String = "D4_REAL_OS_FBE",
    val sessionToken: String,
    val issuedAtEpochMs: Long,
    val expiryEpochMs: Long,
    val targetBootCount: Int,
    val allowedOccurrences: List<D4IsolatedOccurrenceGrant>,
    val revoked: Boolean = false
)

enum class OsRegistrationState {
    ARMED_CONFIRMED,
    NOT_ARMED,
    UNKNOWN
}

enum class NoTargetReason {
    SNAPSHOT_ABSENT,
    INVALID_SNAPSHOT,
    INVALID_CLOCK_NOW,
    TRIGGER_NOT_IN_FUTURE_PRESERVED,
    ALREADY_FIRED_WITNESS
}

enum class FallbackFailureStage {
    ALARM_MANAGER_UNAVAILABLE,
    OPERATION_INTENT_UNAVAILABLE,
    SHOW_INTENT_UNAVAILABLE,
    ALARM_CLOCK_SET,
    EXACT_IDLE_FALLBACK_SET
}

enum class AuthorityUnknownReason {
    DURABLE_OWNER_SAME_OCCURRENCE_HANDOVER_PENDING,
    DURABLE_OWNER_SAME_OCCURRENCE_V2_ACTIVE,
    DURABLE_OWNER_CORRUPT_WHILE_V2_CAPABLE,
    DURABLE_OWNER_UNSUPPORTED_WHILE_V2_CAPABLE,
    V2_MARKER_IN_FLIGHT_WHILE_V2_CAPABLE,
    V2_QUEUE_CORRUPT_OR_UNSUPPORTED_WHILE_V2_CAPABLE,
    V2_QUEUE_MARKER_MISMATCH_WHILE_V2_CAPABLE
}

enum class PostOsUnknownReason {
    FIRED_WITNESS_DURING_REGISTRATION_COMPENSATION_WITHHELD,
    SNAPSHOT_SUPERSEDED_DURING_REGISTRATION
}

enum class V2DiagnosticFlag {
    QUEUE_MATCHING_OCCURRENCE_WHILE_DEFAULT_DENY,
    QUEUE_UNRELATED_OCCURRENCE,
    QUEUE_CORRUPT,
    QUEUE_UNSUPPORTED_SCHEMA,
    MARKER_IN_FLIGHT_WHILE_DEFAULT_DENY,
    MARKER_FAILED_BLOCKED,
    MARKER_CORRUPT,
    MARKER_UNSUPPORTED_SCHEMA,
    OWNER_UNRELATED_OCCURRENCE_ACTIVE,
    OWNER_CORRUPT_WHILE_DEFAULT_DENY,
    OWNER_UNSUPPORTED_WHILE_DEFAULT_DENY,
    CLOCK_ROLLBACK_DETECTED
}

sealed interface DirectBootFallbackScheduleResult {
    val isArmed: Boolean
        get() = this is ArmedAlarmClock || this is ArmedExactIdleFallback
    val osState: OsRegistrationState
    val isRetryEligible: Boolean
        get() = this is RegistrationFailed

    data class ArmedAlarmClock(
        val alarmId: Long,
        val triggerTime: Long,
        val v2Diagnostics: Set<V2DiagnosticFlag> = emptySet()
    ) : DirectBootFallbackScheduleResult {
        override val osState: OsRegistrationState = OsRegistrationState.ARMED_CONFIRMED
    }

    data class ArmedExactIdleFallback(
        val alarmId: Long,
        val triggerTime: Long,
        val primarySecurityException: SecurityException,
        val v2Diagnostics: Set<V2DiagnosticFlag> = emptySet()
    ) : DirectBootFallbackScheduleResult {
        override val osState: OsRegistrationState = OsRegistrationState.ARMED_CONFIRMED
    }

    data class PermissionDenied(
        val alarmId: Long,
        val triggerTime: Long,
        val reason: String
    ) : DirectBootFallbackScheduleResult {
        override val osState: OsRegistrationState = OsRegistrationState.NOT_ARMED
    }

    data class PendingIntentUnavailable(
        val alarmId: Long,
        val triggerTime: Long,
        val stage: FallbackFailureStage
    ) : DirectBootFallbackScheduleResult {
        override val osState: OsRegistrationState = OsRegistrationState.NOT_ARMED
    }

    data class SecurityBlocked(
        val alarmId: Long,
        val triggerTime: Long,
        val primaryCause: SecurityException,
        val fallbackCause: SecurityException
    ) : DirectBootFallbackScheduleResult {
        override val osState: OsRegistrationState = OsRegistrationState.NOT_ARMED
    }

    data class RegistrationFailed(
        val alarmId: Long,
        val triggerTime: Long,
        val stage: FallbackFailureStage,
        val cause: Throwable?,
        val primarySecurityException: SecurityException? = null
    ) : DirectBootFallbackScheduleResult {
        override val osState: OsRegistrationState = OsRegistrationState.NOT_ARMED
    }

    data class NoSchedulableTarget(
        val reason: NoTargetReason,
        val alarmId: Long? = null,
        val triggerTime: Long? = null,
        val v2Diagnostics: Set<V2DiagnosticFlag> = emptySet()
    ) : DirectBootFallbackScheduleResult {
        override val osState: OsRegistrationState = OsRegistrationState.NOT_ARMED
    }

    data class AuthorityUnknown(
        val alarmId: Long,
        val triggerTime: Long,
        val reason: AuthorityUnknownReason,
        val detail: String
    ) : DirectBootFallbackScheduleResult {
        override val osState: OsRegistrationState = OsRegistrationState.UNKNOWN
    }

    data class AuthorityRejected(
        val alarmId: Long,
        val triggerTime: Long,
        val detail: String
    ) : DirectBootFallbackScheduleResult {
        override val osState: OsRegistrationState = OsRegistrationState.NOT_ARMED
    }

    data class RegistrationOutcomeUnknown(
        val alarmId: Long,
        val triggerTime: Long,
        val reason: PostOsUnknownReason,
        val observedSnapshot: DirectBootAlarmSnapshot? = null,
        val compensationAttempted: Boolean = false
    ) : DirectBootFallbackScheduleResult {
        override val osState: OsRegistrationState = OsRegistrationState.UNKNOWN
    }
}

sealed interface DirectBootFallbackCancelResult {
    val isCancelledOrAbsent: Boolean
        get() = this is Cancelled || this is NoExistingPendingIntent
    val osState: OsRegistrationState

    data class Cancelled(val alarmId: Long) : DirectBootFallbackCancelResult {
        override val osState: OsRegistrationState = OsRegistrationState.NOT_ARMED
    }

    data class NoExistingPendingIntent(val alarmId: Long) : DirectBootFallbackCancelResult {
        override val osState: OsRegistrationState = OsRegistrationState.NOT_ARMED
    }

    data class CancelFailedUnknown(
        val alarmId: Long,
        val cause: Throwable
    ) : DirectBootFallbackCancelResult {
        override val osState: OsRegistrationState = OsRegistrationState.UNKNOWN
    }
}

enum class QueueStorageClassification {
    ABSENT,
    VALID_EMPTY,
    VALID_WITH_ITEMS,
    CORRUPT,
    UNSUPPORTED_SCHEMA
}

sealed class QueueStorageState {
    abstract val classification: QueueStorageClassification

    object Absent : QueueStorageState() {
        override val classification = QueueStorageClassification.ABSENT
    }

    object ValidEmpty : QueueStorageState() {
        override val classification = QueueStorageClassification.VALID_EMPTY
    }

    data class ValidWithItems(val items: List<DirectBootQueueItem>) : QueueStorageState() {
        override val classification = QueueStorageClassification.VALID_WITH_ITEMS
    }

    data class Corrupt(val reason: String) : QueueStorageState() {
        override val classification = QueueStorageClassification.CORRUPT
    }

    data class UnsupportedSchema(val foundVersion: Int, val expectedVersion: Int) : QueueStorageState() {
        override val classification = QueueStorageClassification.UNSUPPORTED_SCHEMA
    }
}

sealed class NormalQueueUpdateResult {
    data class Success(
        val completeQueue: List<DirectBootQueueItem>,
        val retainedNormalCandidates: List<DirectBootQueueItem>
    ) : NormalQueueUpdateResult()

    data class StorageCorrupt(val reason: String) : NormalQueueUpdateResult()
    data class UnsupportedSchema(val foundVersion: Int, val expectedVersion: Int) : NormalQueueUpdateResult()
    data class RejectedIneligible(val reason: String) : NormalQueueUpdateResult()
    data class PersistenceFailed(val details: String, val cause: Throwable? = null) : NormalQueueUpdateResult()
}
