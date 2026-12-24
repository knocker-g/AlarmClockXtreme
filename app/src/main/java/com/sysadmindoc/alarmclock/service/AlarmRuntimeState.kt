package com.sysadmindoc.alarmclock.service

import android.annotation.SuppressLint
import android.content.Context
import com.sysadmindoc.alarmclock.data.model.Alarm
import java.time.LocalDate

/**
 * Per-occurrence state that has to survive the service being killed and
 * restarted between a fire and the user's next tap.
 *
 * AlarmService owns the writes; the firing screen reads the snooze count so it
 * can show how many snoozes are left and stop offering one that will be
 * refused.
 */
object AlarmRuntimeState {
    private const val PREFS_NAME = "alarm_runtime_state"
    private const val MAX_CONSUMED_DATES = 8

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun snoozeCountKey(alarmId: Long) = "snooze_count_$alarmId"

    fun snoozeCount(context: Context, alarmId: Long): Int {
        if (alarmId <= 0L) return 0
        return prefs(context).getInt(snoozeCountKey(alarmId), 0).coerceAtLeast(0)
    }

    // commit(), not apply(): this is the snooze count of an alarm that is
    // ringing right now. apply() queues the write, and a process death between
    // the queue and the flush hands the user a snooze cap that is already spent
    // or one that never runs out. The file holds one int.
    @SuppressLint("ApplySharedPref")
    fun setSnoozeCount(context: Context, alarmId: Long, count: Int) {
        if (alarmId <= 0L) return
        prefs(context).edit()
            .putInt(snoozeCountKey(alarmId), count.coerceAtLeast(0))
            .commit()
    }

    @SuppressLint("ApplySharedPref")
    fun clear(context: Context, alarmId: Long) {
        if (alarmId <= 0L) return
        prefs(context).edit()
            .remove(snoozeCountKey(alarmId))
            .commit()
    }

    /**
     * Which local dates of a repeating alarm have already rung, and for which date the pending instant stands.
     * An instant alone does not tell its local date once the time zone has changed, and the fire history keeps
     * only instants, so the date is written down while it is still known.
     */
    data class OccurrenceDates(
        val plannedAt: Long = 0L,
        val plannedDate: LocalDate? = null,
        val consumed: Set<LocalDate> = emptySet(),
        /** Only what rang from this moment on belongs to this definition. */
        val since: Long = 0L
    )

    private fun occurrenceKey(alarmId: Long) = "occurrence_dates_$alarmId"

    /** Null when nothing was recorded for this definition: another generation or a reused id is another schedule. */
    fun occurrenceDates(context: Context, alarm: Alarm): OccurrenceDates? {
        val stored = prefs(context).getString(occurrenceKey(alarm.id), null) ?: return null
        return runCatching {
            val fields = stored.split('|')
            val (createdAt, generation, plannedAt, plannedDate, consumed) = fields
            if (createdAt.toLong() != alarm.createdAt || generation.toInt() != alarm.generation) return null
            OccurrenceDates(
                plannedAt.toLong(),
                plannedDate.takeIf { it.isNotEmpty() }?.let(LocalDate::parse),
                consumed.split(',').filter { it.isNotEmpty() }.mapTo(linkedSetOf(), LocalDate::parse),
                fields[5].toLong()
            )
        }.getOrNull()
    }

    /** True when some generation of this very alarm has a record, so older history belongs to another definition. */
    fun hasOccurrenceDates(context: Context, alarm: Alarm): Boolean =
        prefs(context).getString(occurrenceKey(alarm.id), null)?.startsWith("${alarm.createdAt}|") == true

    @SuppressLint("ApplySharedPref")
    fun saveOccurrenceDates(context: Context, alarm: Alarm, dates: OccurrenceDates): Boolean {
        if (alarm.id <= 0L) return false
        if (occurrenceDates(context, alarm) == dates) return true
        val consumed = dates.consumed.toList().takeLast(MAX_CONSUMED_DATES).joinToString(",")
        return prefs(context).edit()
            .putString(
                occurrenceKey(alarm.id),
                "${alarm.createdAt}|${alarm.generation}|${dates.plannedAt}|${dates.plannedDate ?: ""}|$consumed|${dates.since}"
            )
            .commit()
    }
}
