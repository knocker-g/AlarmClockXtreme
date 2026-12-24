package com.sysadmindoc.alarmclock.domain

import com.sysadmindoc.alarmclock.domain.evaluator.ScheduleAuthorityFingerprint

/**
 * Compact, truthful scheduler outcome contract for alarm scheduling and rescheduling.
 */
sealed interface ScheduleOutcome {
    /**
     * AlarmManager registration successfully completed and confirmed.
     * @param alarmId The ID of the scheduled alarm.
     * @param triggerTime The exact epoch timestamp (ms) scheduled in AlarmManager.
     */
    data class Armed(
        val alarmId: Long,
        val triggerTime: Long
    ) : ScheduleOutcome

    /**
     * Scheduling was blocked by system permissions or exact-alarm capabilities.
     * @param alarmId The ID of the alarm.
     * @param reason Failure code (e.g. "EXACT_ALARM_PERMISSION_REVOKED", "PAUSED").
     * @param staleAuthority See [RegistrationFailed.staleAuthority].
     */
    data class PermissionBlocked(
        val alarmId: Long,
        val reason: String,
        val staleAuthority: ScheduleAuthorityFingerprint? = null
    ) : ScheduleOutcome

    /**
     * AlarmManager registration failed due to an OS exception or transient error.
     * @param alarmId The ID of the alarm.
     * @param cause Throwable or description of the registration failure.
     * @param staleAuthority The ledger state that a time or zone change made obsolete and that could not be
     * evaluated again. See [fencing].
     */
    data class RegistrationFailed(
        val alarmId: Long,
        val cause: Throwable? = null,
        val staleAuthority: ScheduleAuthorityFingerprint? = null
    ) : ScheduleOutcome

    /**
     * Intentional no-arm (e.g. alarm is disabled, paused, vacation/holiday skipped, or no future trigger time).
     * @param alarmId The ID of the alarm.
     * @param reason Reason code (e.g. "DISABLED", "PAUSED", "NO_NEXT_OCCURRENCE", "HOLIDAY_SKIPPED").
     */
    data class NoArm(
        val alarmId: Long,
        val reason: String
    ) : ScheduleOutcome

    /**
     * Batch rescheduling result containing successes and failures.
     * @param armedCount Number of alarms successfully armed.
     * @param blockedCount Number of alarms blocked by permissions/capabilities.
     * @param failedCount Number of alarms with registration failures.
     * @param noArmCount Number of alarms intentionally not armed.
     * @param outcomes Map of alarmId to its individual ScheduleOutcome.
     */
    data class BatchResult(
        val armedCount: Int,
        val blockedCount: Int,
        val failedCount: Int,
        val noArmCount: Int,
        val outcomes: Map<Long, ScheduleOutcome>
    ) : ScheduleOutcome {
        val totalProcessed: Int get() = outcomes.size
        val isFullSuccess: Boolean get() = failedCount == 0 && blockedCount == 0

        /** Adds what the Owner admission step reported. An alarm that this batch armed stays armed. */
        fun withAdmissionOutcomes(admission: Map<Long, ScheduleOutcome>): BatchResult {
            if (admission.isEmpty()) return this
            val merged = outcomes + admission.filterKeys { outcomes[it] !is Armed }
            return BatchResult(
                armedCount = merged.values.count { it is Armed },
                blockedCount = merged.values.count { it is PermissionBlocked },
                failedCount = merged.values.count { it is RegistrationFailed },
                noArmCount = merged.values.count { it is NoArm },
                outcomes = merged
            )
        }
    }

    val isArmed: Boolean get() = this is Armed
}

/**
 * Alarm lookup for the Owner replay that follows an admission step. It refuses the ledger state whose
 * re-evaluation failed, so its old time is neither armed again nor reported as armed. A newer revision passes, and
 * so does a row of another instance, restore or definition that happens to carry the same revision number.
 */
internal fun Map<Long, ScheduleOutcome>.fencing(
    repository: com.sysadmindoc.alarmclock.data.repository.AlarmRepository
): suspend (Long) -> com.sysadmindoc.alarmclock.data.model.Alarm? = { id ->
    val outcome = this[id]
    val stale = (outcome as? ScheduleOutcome.RegistrationFailed)?.staleAuthority
        ?: (outcome as? ScheduleOutcome.PermissionBlocked)?.staleAuthority
    check(stale == null || repository.getAuthorityByAlarmId(id)?.let(ScheduleAuthorityFingerprint::fromAuthority) != stale) {
        "Alarm $id was not evaluated after a time or zone change"
    }
    repository.getById(id)
}
