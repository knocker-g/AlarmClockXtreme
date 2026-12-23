package com.sysadmindoc.alarmclock.domain

import com.sysadmindoc.alarmclock.data.local.entity.ScheduleAuthority

/**
 * Supported supporting Work types for alarm schedule lifecycle.
 */
enum class SupportingWorkType(val id: String, val legacyPrefix: String) {
    HUE_SUNRISE("hue_sunrise", "hue_sunrise_"),
    FIRE_WATCHDOG("fire_watchdog", "fire_watchdog_"),
    GUARDIAN("guardian", "guardian_"),
    WAKE_CONFIRM("wake_confirm", "wake_confirm_");

    fun legacyUniqueName(alarmId: Long): String = "$legacyPrefix$alarmId"
}

/**
 * Immutable value object representing a generation-qualified Work identity
 * under OWNER_EXCLUSIVE scheduling route.
 *
 * Guarantees:
 * - Fail-closed validation for nonpositive alarmId, blank instanceToken, negative restoreEpoch, nonpositive scheduleRevision.
 * - Deterministic, collision-safe unique work name serialization.
 * - Pure model without external side effects or dependencies.
 */
data class OwnerWorkIdentity(
    val alarmId: Long,
    val instanceToken: String,
    val restoreEpoch: Long,
    val scheduleRevision: Long,
    val workType: SupportingWorkType
) {
    init {
        require(alarmId > 0L) { "alarmId must be positive, was: $alarmId" }
        require(instanceToken.isNotBlank()) { "instanceToken must not be blank" }
        require(restoreEpoch >= 0L) { "restoreEpoch must be non-negative, was: $restoreEpoch" }
        require(scheduleRevision > 0L) { "scheduleRevision must be positive, was: $scheduleRevision" }
    }

    /**
     * Serialized unique work name under OWNER_EXCLUSIVE route.
     * Format: "acx_owner_${workType.id}_${alarmId}_${instanceToken}_${restoreEpoch}_rev${scheduleRevision}"
     */
    fun ownerUniqueName(): String =
        "acx_owner_${workType.id}_${alarmId}_${instanceToken}_${restoreEpoch}_rev${scheduleRevision}"

    fun forWorkType(type: SupportingWorkType): OwnerWorkIdentity = copy(workType = type)

    fun matchesLiveGuardian(authority: ScheduleAuthority?, metaEpoch: Long?): Boolean {
        if (authority == null || metaEpoch == null || metaEpoch <= 0L) return false
        return metaEpoch == restoreEpoch &&
            authority.alarmId == alarmId &&
            authority.instanceToken == instanceToken &&
            authority.restoreEpoch == restoreEpoch &&
            authority.scheduleRevision == scheduleRevision &&
            authority.lifecycle == "LIVE" &&
            authority.reconcileState != "QUARANTINE"
    }

    fun matchesWakeConfirm(
        authority: ScheduleAuthority?,
        metaEpoch: Long?,
        isOneShot: Boolean,
        scheduledAt: Long
    ): Boolean {
        if (authority == null || metaEpoch == null || metaEpoch <= 0L) return false
        if (metaEpoch != restoreEpoch ||
            authority.alarmId != alarmId ||
            authority.instanceToken != instanceToken ||
            authority.restoreEpoch != restoreEpoch ||
            authority.reconcileState == "QUARANTINE" ||
            authority.scheduleRevision < scheduleRevision
        ) {
            return false
        }
        if (authority.scheduleRevision == scheduleRevision) {
            return isOneShot || authority.lifecycle != "DISABLED"
        }
        // scheduleRevision advanced strictly after dismiss: allow ONLY the exact
        // post-fire transition produced by handleAlarmFired() for this same occurrence.
        return if (isOneShot) {
            authority.lifecycle == "DISABLED" && authority.desiredOperation == "CANCEL"
        } else {
            authority.lifecycle == "LIVE" &&
                authority.desiredOperation == "SET" &&
                (authority.desiredTriggerMillis ?: 0L) > scheduledAt
        }
    }

    companion object {
        const val KEY_OWNER_WORK = "acx_owner_work"
        const val KEY_OWNER_INSTANCE_TOKEN = "acx_owner_instance_token"
        const val KEY_OWNER_SCHEDULE_REVISION = "acx_owner_schedule_revision"
        const val KEY_OWNER_RESTORE_EPOCH = "acx_owner_restore_epoch"

        const val EXTRA_OWNER_INSTANCE_TOKEN = "com.sysadmindoc.alarmclock.extra.OWNER_INSTANCE_TOKEN"
        const val EXTRA_OWNER_SCHEDULE_REVISION = "com.sysadmindoc.alarmclock.extra.OWNER_SCHEDULE_REVISION"

        fun ownerWorkTag(ownerUniqueName: String): String = "acx_owner_tag_$ownerUniqueName"

        fun fromInputData(
            data: androidx.work.Data,
            expectedWorkType: SupportingWorkType,
            alarmIdKey: String = "alarm_id"
        ): OwnerWorkIdentity? {
            val ownerWorkName = data.getString(KEY_OWNER_WORK)?.trim().orEmpty()
            val alarmId = data.getLong(alarmIdKey, -1L)
            val instanceToken = data.getString(KEY_OWNER_INSTANCE_TOKEN)?.trim().orEmpty()
            val restoreEpoch = data.getLong(KEY_OWNER_RESTORE_EPOCH, -1L)
            val scheduleRevision = data.getLong(KEY_OWNER_SCHEDULE_REVISION, -1L)
            if (ownerWorkName.isBlank() || alarmId <= 0L || instanceToken.isBlank() ||
                restoreEpoch <= 0L || scheduleRevision <= 0L
            ) {
                return null
            }
            val constructed = try {
                OwnerWorkIdentity(
                    alarmId = alarmId,
                    instanceToken = instanceToken,
                    restoreEpoch = restoreEpoch,
                    scheduleRevision = scheduleRevision,
                    workType = expectedWorkType
                )
            } catch (_: IllegalArgumentException) {
                return null
            }
            return constructed.takeIf { it.ownerUniqueName() == ownerWorkName }
        }

        fun settledWatchdog(
            authority: ScheduleAuthority?, id: Long, trigger: Long, epoch: Long?
        ): OwnerWorkIdentity? {
            if (authority == null || id <= 0L || trigger <= 0L || epoch == null || epoch <= 0L ||
                authority.alarmId != id || authority.restoreEpoch != epoch ||
                authority.instanceToken.isBlank() || authority.scheduleRevision <= 0L ||
                authority.lifecycle != "LIVE" || authority.reconcileState != "SETTLED" ||
                authority.desiredOperation != "SET" || authority.desiredTriggerMillis != trigger) return null
            return fromAuthority(authority, SupportingWorkType.FIRE_WATCHDOG)
        }


        fun fromAuthority(authority: ScheduleAuthority, workType: SupportingWorkType): OwnerWorkIdentity {
            return OwnerWorkIdentity(
                alarmId = authority.alarmId,
                instanceToken = authority.instanceToken,
                restoreEpoch = authority.restoreEpoch,
                scheduleRevision = authority.scheduleRevision,
                workType = workType
            )
        }

        /**
         * Serialized unique work name under LEGACY_ONLY route (occurrence-bound).
         * Format: "acx_occ_${workType.id}_${alarmId}_${scheduledAt}"
         */
        fun occurrenceUniqueName(alarmId: Long, scheduledAt: Long, workType: SupportingWorkType): String {
            require(alarmId > 0L) { "alarmId must be positive, was: $alarmId" }
            require(scheduledAt > 0L) { "scheduledAt must be positive, was: $scheduledAt" }
            return "acx_occ_${workType.id}_${alarmId}_${scheduledAt}"
        }

        /**
         * Legacy unique work name matching main codebase 100%.
         */
        fun legacyUniqueName(alarmId: Long, workType: SupportingWorkType): String {
            require(alarmId > 0L) { "alarmId must be positive, was: $alarmId" }
            return workType.legacyUniqueName(alarmId)
        }
    }
}
