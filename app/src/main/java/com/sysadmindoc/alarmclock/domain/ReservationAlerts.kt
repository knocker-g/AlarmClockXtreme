package com.sysadmindoc.alarmclock.domain

import android.content.Context
import com.sysadmindoc.alarmclock.data.model.Alarm
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** An enabled alarm that has no confirmed reservation. [hour] and [minute] let it be named without the database. */
data class UnreservedAlarm(val alarmId: Long, val hour: Int, val minute: Int, val needsPermission: Boolean)

/**
 * @param unknown the alarms could not even be read, so none of them can be confirmed
 * @param announced the user was already alerted with a sound about everything in this state
 * @param exhausted the automatic attempts for everything in this state are used up
 */
data class ReservationAlertState(
    val alarms: List<UnreservedAlarm> = emptyList(),
    val unknown: Boolean = false,
    val announced: Boolean = false,
    val exhausted: Boolean = false
) {
    val isEmpty: Boolean get() = alarms.isEmpty() && !unknown

    /** True when trying again can help. A missing permission needs the user first. */
    val canRetry: Boolean get() = unknown || alarms.any { !it.needsPermission }
}

/**
 * Remembers which enabled alarms could not be reserved, so that the app never shows them as set.
 *
 * The state lives in the preferences file that [com.sysadmindoc.alarmclock.util.ReliabilityDoctor] uses and not in
 * the alarm database: a failing database is the usual cause. An entry leaves only when its alarm was reserved, is
 * intentionally without a reservation, or is gone. Nothing personal is stored, only the id and the set time.
 */
object ReservationAlerts {
    private const val PREFS_NAME = "app_prefs"
    private const val KEY = "unreserved_alarms"
    private const val UNKNOWN = "?"
    private const val ANNOUNCED = "!"
    private const val EXHAUSTED = "#"

    /** Outcomes that say nothing about the reservation: the attempt was refused before it looked at the alarm. */
    private val UNDECIDED = setOf("RESTORE_PREPARED_FENCE")

    private val mutableState = MutableStateFlow<ReservationAlertState?>(null)

    /** Null until [load] or the first report of this process. */
    val state: StateFlow<ReservationAlertState?> = mutableState.asStateFlow()

    @Synchronized
    fun load(context: Context): ReservationAlertState = mutableState.value ?: read(context).also { mutableState.value = it }

    /**
     * @param alarms the alarms the outcomes are about, as far as they are known
     * @param enabledIds every enabled alarm after a complete run, or null when only some alarms were attempted
     */
    @Synchronized
    fun report(
        context: Context,
        outcomes: Map<Long, ScheduleOutcome>,
        alarms: Map<Long, Alarm>,
        enabledIds: Set<Long>? = null
    ): ReservationAlertState {
        val before = load(context)
        val kept = before.alarms.filter { enabledIds == null || it.alarmId in enabledIds }.associateBy { it.alarmId }.toMutableMap()
        for ((id, outcome) in outcomes) {
            if (id <= 0L) continue
            val permission = when (outcome) {
                is ScheduleOutcome.RegistrationFailed -> false
                is ScheduleOutcome.PermissionBlocked -> if (outcome.reason == "PAUSED") null else true
                is ScheduleOutcome.NoArm -> if (outcome.reason in UNDECIDED) continue else null
                is ScheduleOutcome.Armed, is ScheduleOutcome.BatchResult -> null
            }
            val alarm = alarms[id]
            when {
                permission == null -> kept.remove(id)
                alarm != null -> kept[id] = UnreservedAlarm(id, alarm.hour, alarm.minute, permission)
                else -> kept[id]?.let { kept[id] = it.copy(needsPermission = permission) }
            }
        }
        return store(context, before, before.copy(alarms = kept.values.sortedBy { it.alarmId }, unknown = before.unknown && enabledIds == null))
    }

    /** The alarms could not be read. Entries that are already known stay. */
    @Synchronized
    fun reportUnknown(context: Context): ReservationAlertState = load(context).let { store(context, it, it.copy(unknown = true)) }

    /** The alarm was switched off or deleted. */
    @Synchronized
    fun remove(context: Context, alarmId: Long): ReservationAlertState = load(context).let { before ->
        store(context, before, before.copy(alarms = before.alarms.filterNot { it.alarmId == alarmId }))
    }

    /** Everything in the current state was announced; only a new failure may sound again. */
    @Synchronized
    fun markAnnounced(context: Context): ReservationAlertState = load(context).let { before ->
        if (before.isEmpty) before else store(context, before, before.copy(announced = true))
    }

    /** The automatic attempts are used up. It counts until something new fails or everything is reserved. */
    @Synchronized
    fun markExhausted(context: Context): ReservationAlertState = load(context).let { before ->
        if (before.isEmpty) before else store(context, before, before.copy(exhausted = true))
    }

    private fun store(
        context: Context,
        before: ReservationAlertState,
        changed: ReservationAlertState
    ): ReservationAlertState {
        val known = before.alarms.map { it.alarmId }.toSet()
        val somethingNew = changed.unknown && !before.unknown || changed.alarms.any { it.alarmId !in known }
        val same = !changed.isEmpty && !somethingNew
        val after = changed.copy(announced = changed.announced && same, exhausted = changed.exhausted && same)
        if (after != before) {
            val raw = after.alarms.map { "${it.alarmId},${it.hour},${it.minute},${if (it.needsPermission) 1 else 0}" } +
                listOfNotNull(UNKNOWN.takeIf { after.unknown }, ANNOUNCED.takeIf { after.announced }, EXHAUSTED.takeIf { after.exhausted })
            // The in-memory state counts for this process even when the disk refuses the write.
            prefs(context).edit().apply { if (raw.isEmpty()) remove(KEY) else putString(KEY, raw.joinToString(";")) }.commit()
            mutableState.value = after
        }
        return after
    }

    private fun read(context: Context): ReservationAlertState {
        val parts = runCatching { prefs(context).getString(KEY, null) }.getOrNull().orEmpty().split(';').filter { it.isNotBlank() }
        val entries = parts.filter { it != ANNOUNCED && it != EXHAUSTED }
        val alarms = entries.mapNotNull { part ->
            val n = part.split(',').mapNotNull { it.toLongOrNull() }
            if (n.size == 4 && n[1] in 0..23 && n[2] in 0..59) UnreservedAlarm(n[0], n[1].toInt(), n[2].toInt(), n[3] == 1L) else null
        }
        // An entry that cannot be read still means that something was not reserved.
        return ReservationAlertState(alarms, unknown = alarms.size != entries.size, announced = ANNOUNCED in parts, exhausted = EXHAUSTED in parts)
    }

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @androidx.annotation.VisibleForTesting
    internal fun forgetProcessStateForTesting() { mutableState.value = null }
}
