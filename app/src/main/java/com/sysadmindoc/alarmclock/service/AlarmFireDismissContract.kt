package com.sysadmindoc.alarmclock.service

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import com.sysadmindoc.alarmclock.data.local.entity.AlarmEvent
import com.sysadmindoc.alarmclock.data.local.entity.AlarmIncidentEvent
import com.sysadmindoc.alarmclock.data.local.entity.AlarmSessionEntity
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.domain.AlarmScheduler
import com.sysadmindoc.alarmclock.receiver.DismissReceiver
import com.sysadmindoc.alarmclock.receiver.SnoozeReceiver
import com.sysadmindoc.alarmclock.ui.alarmfiring.AlarmFiringActivity
import java.time.Instant
import java.time.ZoneId
import java.util.Objects

object AlarmFireDismissContract {

    const val EXTRA_CANONICAL_SESSION_ID = "canonical_session_id"
    const val EXTRA_CANONICAL_VERSION = "canonical_version"
    const val EXTRA_CANONICAL_GENERATION = "canonical_generation"
    const val EXTRA_CANONICAL_REVISION = "canonical_revision"
    const val EXTRA_CANONICAL_OCCURRENCE_KEY = "canonical_occurrence_key"
    const val EXTRA_CANONICAL_OWNER_EPOCH = "canonical_owner_epoch"
    const val EXTRA_CANONICAL_LEASE_WATERMARK = "canonical_lease_watermark"
    const val EXTRA_CANONICAL_LEASE_TOKEN = "canonical_lease_token"
    const val EXTRA_ACTION_REQUEST_ID = "canonical_action_request_id"
    const val EXTRA_SUBMITTED_VERSION = "canonical_submitted_version"

    data class CanonicalEnvelope(
        val sessionId: String,
        val sessionVersion: Long,
        val generation: Int,
        val revision: Int,
        val occurrenceKey: String,
        val ownerLeaseEpoch: Long = 0L,
        val leaseWatermark: Long = 0L,
        val leaseToken: String = ""
    ) {
        val isValid: Boolean
            get() = sessionId.isNotBlank() &&
                sessionVersion > 0L &&
                generation >= 0 &&
                revision >= 0 &&
                occurrenceKey.isNotBlank() &&
                ownerLeaseEpoch >= 0L &&
                leaseWatermark >= 0L

        val hasOperationalLease: Boolean
            get() = isValid &&
                ownerLeaseEpoch > 0L &&
                leaseWatermark > 0L &&
                leaseToken.isNotBlank()

        val hasAnyLeaseMetadata: Boolean
            get() = ownerLeaseEpoch > 0L || leaseWatermark > 0L || leaseToken.isNotEmpty()

        fun matches(session: AlarmSessionEntity): Boolean {
            if (!isValid) return false
            return session.sessionId == sessionId &&
                session.sessionVersion == sessionVersion &&
                session.generation == generation &&
                session.revision == revision &&
                session.occurrenceKey == occurrenceKey
        }

        fun matchesOwnerAuthorization(
            lease: com.sysadmindoc.alarmclock.domain.session.ForegroundOwnerLease?,
            observedWatermark: Long
        ): Boolean {
            if (!hasOperationalLease) return false
            if (lease == null) return false
            if (lease.ownerEpoch <= 0L ||
                lease.observedSequenceWatermark <= 0L ||
                lease.bridgeInstanceToken.isBlank()
            ) {
                return false
            }
            if (observedWatermark <= 0L ||
                observedWatermark != leaseWatermark ||
                observedWatermark != lease.observedSequenceWatermark
            ) {
                return false
            }
            if (lease.sessionId != sessionId ||
                lease.sessionVersion != sessionVersion ||
                lease.generation != generation ||
                lease.revision != revision
            ) {
                return false
            }
            if (ownerLeaseEpoch != lease.ownerEpoch) return false
            if (leaseToken != lease.bridgeInstanceToken) return false
            return true
        }

        fun matchesReadOnlyProjection(
            session: AlarmSessionEntity,
            lease: com.sysadmindoc.alarmclock.domain.session.ForegroundOwnerLease?,
            observedWatermark: Long
        ): Boolean {
            if (!matches(session)) return false
            if (!hasAnyLeaseMetadata) {
                return true
            }
            return matchesOwnerAuthorization(lease, observedWatermark)
        }

        fun writeTo(intent: Intent): Intent = intent.apply {
            putExtra(EXTRA_CANONICAL_SESSION_ID, sessionId)
            putExtra(EXTRA_CANONICAL_VERSION, sessionVersion)
            putExtra(EXTRA_CANONICAL_GENERATION, generation)
            putExtra(EXTRA_CANONICAL_REVISION, revision)
            putExtra(EXTRA_CANONICAL_OCCURRENCE_KEY, occurrenceKey)
            if (ownerLeaseEpoch > 0L) {
                putExtra(EXTRA_CANONICAL_OWNER_EPOCH, ownerLeaseEpoch)
            }
            if (leaseWatermark > 0L) {
                putExtra(EXTRA_CANONICAL_LEASE_WATERMARK, leaseWatermark)
            }
            if (leaseToken.isNotEmpty()) {
                putExtra(EXTRA_CANONICAL_LEASE_TOKEN, leaseToken)
            }
        }

        companion object {
            fun fromSession(session: AlarmSessionEntity): CanonicalEnvelope = fromSession(session, null)

            fun fromSession(
                session: AlarmSessionEntity,
                ownerLease: com.sysadmindoc.alarmclock.domain.session.ForegroundOwnerLease?
            ): CanonicalEnvelope {
                val boundLease = ownerLease?.takeIf {
                    it.ownerEpoch > 0L &&
                        it.sessionId == session.sessionId &&
                        it.sessionVersion == session.sessionVersion &&
                        it.generation == session.generation &&
                        it.revision == session.revision
                }
                return CanonicalEnvelope(
                    sessionId = session.sessionId,
                    sessionVersion = session.sessionVersion,
                    generation = session.generation,
                    revision = session.revision,
                    occurrenceKey = session.occurrenceKey,
                    ownerLeaseEpoch = boundLease?.ownerEpoch ?: 0L,
                    leaseWatermark = boundLease?.observedSequenceWatermark ?: 0L,
                    leaseToken = boundLease?.bridgeInstanceToken ?: ""
                )
            }

            fun hasAnyExtra(intent: Intent?): Boolean {
                if (intent == null) return false
                return intent.hasExtra(EXTRA_CANONICAL_SESSION_ID) ||
                    intent.hasExtra(EXTRA_CANONICAL_VERSION) ||
                    intent.hasExtra(EXTRA_CANONICAL_GENERATION) ||
                    intent.hasExtra(EXTRA_CANONICAL_REVISION) ||
                    intent.hasExtra(EXTRA_CANONICAL_OCCURRENCE_KEY) ||
                    intent.hasExtra(EXTRA_CANONICAL_OWNER_EPOCH) ||
                    intent.hasExtra(EXTRA_CANONICAL_LEASE_WATERMARK) ||
                    intent.hasExtra(EXTRA_CANONICAL_LEASE_TOKEN)
            }

            fun fromIntent(intent: Intent?): CanonicalEnvelope? {
                if (!hasAnyExtra(intent)) return null
                val safeIntent = intent!!
                return CanonicalEnvelope(
                    sessionId = safeIntent.getStringExtra(EXTRA_CANONICAL_SESSION_ID).orEmpty(),
                    sessionVersion = safeIntent.getLongExtra(EXTRA_CANONICAL_VERSION, -1L),
                    generation = safeIntent.getIntExtra(EXTRA_CANONICAL_GENERATION, -1),
                    revision = safeIntent.getIntExtra(EXTRA_CANONICAL_REVISION, -1),
                    occurrenceKey = safeIntent.getStringExtra(EXTRA_CANONICAL_OCCURRENCE_KEY).orEmpty(),
                    ownerLeaseEpoch = safeIntent.getLongExtra(EXTRA_CANONICAL_OWNER_EPOCH, 0L),
                    leaseWatermark = safeIntent.getLongExtra(EXTRA_CANONICAL_LEASE_WATERMARK, 0L),
                    leaseToken = safeIntent.getStringExtra(EXTRA_CANONICAL_LEASE_TOKEN).orEmpty()
                )
            }

            fun hasAnySavedState(savedStateHandle: SavedStateHandle): Boolean {
                return savedStateHandle.contains(EXTRA_CANONICAL_SESSION_ID) ||
                    savedStateHandle.contains(EXTRA_CANONICAL_VERSION) ||
                    savedStateHandle.contains(EXTRA_CANONICAL_GENERATION) ||
                    savedStateHandle.contains(EXTRA_CANONICAL_REVISION) ||
                    savedStateHandle.contains(EXTRA_CANONICAL_OCCURRENCE_KEY) ||
                    savedStateHandle.contains(EXTRA_CANONICAL_OWNER_EPOCH) ||
                    savedStateHandle.contains(EXTRA_CANONICAL_LEASE_WATERMARK) ||
                    savedStateHandle.contains(EXTRA_CANONICAL_LEASE_TOKEN)
            }

            fun fromSavedStateHandle(savedStateHandle: SavedStateHandle): CanonicalEnvelope? {
                if (!hasAnySavedState(savedStateHandle)) return null
                return CanonicalEnvelope(
                    sessionId = savedStateHandle.get<String>(EXTRA_CANONICAL_SESSION_ID).orEmpty(),
                    sessionVersion = savedStateHandle.get<Long>(EXTRA_CANONICAL_VERSION) ?: -1L,
                    generation = savedStateHandle.get<Int>(EXTRA_CANONICAL_GENERATION) ?: -1,
                    revision = savedStateHandle.get<Int>(EXTRA_CANONICAL_REVISION) ?: -1,
                    occurrenceKey = savedStateHandle.get<String>(EXTRA_CANONICAL_OCCURRENCE_KEY).orEmpty(),
                    ownerLeaseEpoch = savedStateHandle.get<Long>(EXTRA_CANONICAL_OWNER_EPOCH) ?: 0L,
                    leaseWatermark = savedStateHandle.get<Long>(EXTRA_CANONICAL_LEASE_WATERMARK) ?: 0L,
                    leaseToken = savedStateHandle.get<String>(EXTRA_CANONICAL_LEASE_TOKEN).orEmpty()
                )
            }
        }
    }

    fun fireId(alarmId: Long, scheduledAt: Long): String =
        AlarmIncidentEvent.fireIdFor(alarmId, scheduledAt)

    @JvmOverloads
    fun startServiceIntent(
        context: Context,
        alarmId: Long,
        scheduledAt: Long,
        fireId: String = fireId(alarmId, scheduledAt),
        restoreEpoch: Long = 0L,
        isQuickAlarm: Boolean? = null,
        expectedGeneration: Int = 0,
        issueToken: String? = null,
        ownerInstanceToken: String? = null,
        ownerScheduleRevision: Long = 0L
    ): Intent = Intent(context, AlarmService::class.java).apply {
        action = AlarmService.ACTION_START_ALARM
        putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarmId)
        putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, scheduledAt)
        putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, fireId)
        if (restoreEpoch > 0L) {
            putExtra(AlarmScheduler.EXTRA_RESTORE_EPOCH, restoreEpoch)
        }
        if (isQuickAlarm != null) {
            putExtra(AlarmScheduler.EXTRA_QUICK_ALARM, isQuickAlarm)
        }
        if (expectedGeneration > 0) {
            putExtra(AlarmScheduler.EXTRA_EXPECTED_GENERATION, expectedGeneration)
        }
        if (!issueToken.isNullOrBlank()) {
            putExtra(AlarmScheduler.EXTRA_ISSUE_TOKEN, issueToken)
        }
        if (!ownerInstanceToken.isNullOrBlank()) {
            putExtra(com.sysadmindoc.alarmclock.domain.OwnerWorkIdentity.EXTRA_OWNER_INSTANCE_TOKEN, ownerInstanceToken)
        }
        if (ownerScheduleRevision > 0L) {
            putExtra(com.sysadmindoc.alarmclock.domain.OwnerWorkIdentity.EXTRA_OWNER_SCHEDULE_REVISION, ownerScheduleRevision)
        }
    }

    fun snoozeServiceIntent(
        context: Context,
        alarmId: Long,
        scheduledAt: Long,
        fireId: String = fireId(alarmId, scheduledAt),
        firedAt: Long = 0L,
        customMinutes: Int? = null,
        snoozeAtMillis: Long? = null,
        canonicalEnvelope: CanonicalEnvelope? = null,
        actionRequestId: String? = null
    ): Intent = Intent(context, AlarmService::class.java).apply {
        action = AlarmService.ACTION_SNOOZE
        putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarmId)
        putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, scheduledAt)
        putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, fireId)
        if (firedAt > 0L) {
            putExtra(AlarmService.EXTRA_FIRED_AT, firedAt)
        }
        if (customMinutes != null) {
            putExtra(AlarmService.EXTRA_CUSTOM_SNOOZE_MINUTES, customMinutes)
        }
        if (snoozeAtMillis != null) {
            putExtra(AlarmService.EXTRA_SNOOZE_UNTIL_MILLIS, snoozeAtMillis)
        }
        canonicalEnvelope?.writeTo(this)
        if (!actionRequestId.isNullOrBlank()) {
            putExtra(EXTRA_ACTION_REQUEST_ID, actionRequestId)
        }
        if (canonicalEnvelope != null && canonicalEnvelope.sessionVersion > 0L) {
            putExtra(EXTRA_SUBMITTED_VERSION, canonicalEnvelope.sessionVersion)
        }
    }

    fun dismissServiceIntent(
        context: Context,
        alarmId: Long,
        scheduledAt: Long,
        fireId: String = fireId(alarmId, scheduledAt),
        firedAt: Long = 0L,
        challengeRetryCount: Int = 0,
        challengeSolveTimeMs: Long = 0L,
        canonicalEnvelope: CanonicalEnvelope? = null,
        actionRequestId: String? = null
    ): Intent = Intent(context, AlarmService::class.java).apply {
        action = AlarmService.ACTION_DISMISS
        putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarmId)
        putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, scheduledAt)
        putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, fireId)
        if (firedAt > 0L) {
            putExtra(AlarmService.EXTRA_FIRED_AT, firedAt)
        }
        putExtra(AlarmService.EXTRA_CHALLENGE_RETRY_COUNT, challengeRetryCount.coerceAtLeast(0))
        putExtra(AlarmService.EXTRA_CHALLENGE_SOLVE_TIME_MS, challengeSolveTimeMs.coerceAtLeast(0L))
        canonicalEnvelope?.writeTo(this)
        if (!actionRequestId.isNullOrBlank()) {
            putExtra(EXTRA_ACTION_REQUEST_ID, actionRequestId)
        }
        if (canonicalEnvelope != null && canonicalEnvelope.sessionVersion > 0L) {
            putExtra(EXTRA_SUBMITTED_VERSION, canonicalEnvelope.sessionVersion)
        }
    }

    fun wakeUpServiceIntent(
        context: Context,
        alarmId: Long,
        scheduledAt: Long,
        fireId: String = fireId(alarmId, scheduledAt),
        firedAt: Long = 0L,
        canonicalEnvelope: CanonicalEnvelope? = null,
        actionRequestId: String? = null
    ): Intent = Intent(context, AlarmService::class.java).apply {
        action = AlarmService.ACTION_WAKE_UP
        putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarmId)
        putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, scheduledAt)
        putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, fireId)
        if (firedAt > 0L) {
            putExtra(AlarmService.EXTRA_FIRED_AT, firedAt)
        }
        canonicalEnvelope?.writeTo(this)
        if (!actionRequestId.isNullOrBlank()) {
            putExtra(EXTRA_ACTION_REQUEST_ID, actionRequestId)
        }
        if (canonicalEnvelope != null && canonicalEnvelope.sessionVersion > 0L) {
            putExtra(EXTRA_SUBMITTED_VERSION, canonicalEnvelope.sessionVersion)
        }
    }

    fun wakeCheckRefireServiceIntent(
        context: Context,
        alarmId: Long,
        scheduledAt: Long,
        fireId: String = fireId(alarmId, scheduledAt),
        sessionId: String,
        cycleVersion: Long,
        generation: Int = -1,
        revision: Int = -1,
        occurrenceKey: String = ""
    ): Intent = Intent(context, AlarmService::class.java).apply {
        action = AlarmService.ACTION_WAKE_CHECK_REFIRE
        putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarmId)
        putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, scheduledAt)
        putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, fireId)
        putExtra(EXTRA_CANONICAL_SESSION_ID, sessionId)
        putExtra(EXTRA_CANONICAL_VERSION, cycleVersion)
        if (generation >= 0) {
            putExtra(EXTRA_CANONICAL_GENERATION, generation)
        }
        if (revision >= 0) {
            putExtra(EXTRA_CANONICAL_REVISION, revision)
        }
        if (occurrenceKey.isNotBlank()) {
            putExtra(EXTRA_CANONICAL_OCCURRENCE_KEY, occurrenceKey)
        }
    }

    fun wakeCheckRefireBroadcastIntent(
        context: Context,
        alarmId: Long,
        scheduledAt: Long,
        fireId: String = fireId(alarmId, scheduledAt),
        sessionId: String,
        cycleVersion: Long,
        generation: Int,
        revision: Int,
        occurrenceKey: String
    ): Intent {
        val envelope = CanonicalEnvelope(
            sessionId = sessionId,
            sessionVersion = cycleVersion,
            generation = generation,
            revision = revision,
            occurrenceKey = occurrenceKey
        )
        return Intent(context, com.sysadmindoc.alarmclock.receiver.AlarmReceiver::class.java).apply {
            action = AlarmService.ACTION_WAKE_CHECK_REFIRE
            data = occurrenceUri(
                kind = "wake_check_refire",
                alarmId = alarmId,
                scheduledAt = scheduledAt,
                fireId = fireId,
                canonicalEnvelope = envelope
            )
            putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarmId)
            putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, scheduledAt)
            putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, fireId)
            envelope.writeTo(this)
        }
    }

    fun wakeCheckRefireBroadcastPendingIntent(
        context: Context,
        alarmId: Long,
        scheduledAt: Long,
        fireId: String = fireId(alarmId, scheduledAt),
        sessionId: String,
        cycleVersion: Long,
        generation: Int,
        revision: Int,
        occurrenceKey: String
    ): PendingIntent {
        val envelope = CanonicalEnvelope(
            sessionId = sessionId,
            sessionVersion = cycleVersion,
            generation = generation,
            revision = revision,
            occurrenceKey = occurrenceKey
        )
        val intent = wakeCheckRefireBroadcastIntent(
            context = context,
            alarmId = alarmId,
            scheduledAt = scheduledAt,
            fireId = fireId,
            sessionId = sessionId,
            cycleVersion = cycleVersion,
            generation = generation,
            revision = revision,
            occurrenceKey = occurrenceKey
        )
        return PendingIntent.getBroadcast(
            context,
            occurrenceRequestCode(
                kind = "wake_check_refire",
                alarmId = alarmId,
                scheduledAt = scheduledAt,
                fireId = fireId,
                canonicalEnvelope = envelope
            ),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    fun lookupWakeCheckRefireBroadcastPendingIntent(
        context: Context,
        alarmId: Long,
        scheduledAt: Long,
        fireId: String = fireId(alarmId, scheduledAt),
        sessionId: String,
        cycleVersion: Long,
        generation: Int,
        revision: Int,
        occurrenceKey: String
    ): PendingIntent? {
        val envelope = CanonicalEnvelope(
            sessionId = sessionId,
            sessionVersion = cycleVersion,
            generation = generation,
            revision = revision,
            occurrenceKey = occurrenceKey
        )
        val intent = wakeCheckRefireBroadcastIntent(
            context = context,
            alarmId = alarmId,
            scheduledAt = scheduledAt,
            fireId = fireId,
            sessionId = sessionId,
            cycleVersion = cycleVersion,
            generation = generation,
            revision = revision,
            occurrenceKey = occurrenceKey
        )
        return PendingIntent.getBroadcast(
            context,
            occurrenceRequestCode(
                kind = "wake_check_refire",
                alarmId = alarmId,
                scheduledAt = scheduledAt,
                fireId = fireId,
                canonicalEnvelope = envelope
            ),
            intent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )
    }

    fun legacyWakeCheckRefireBroadcastIntent(
        context: Context,
        alarmId: Long,
        scheduledAt: Long,
        fireId: String = fireId(alarmId, scheduledAt),
        refireCount: Int,
        expectedGeneration: Int = 0,
        restoreEpoch: Long = 0L
    ): Intent {
        val resolvedFireId = fireId.ifBlank { fireId(alarmId, scheduledAt) }
        return Intent(context, com.sysadmindoc.alarmclock.receiver.AlarmReceiver::class.java).apply {
            action = AlarmService.ACTION_LEGACY_WAKE_CHECK_REFIRE
            data = occurrenceUri(
                kind = "legacy_wake_check_refire_r$refireCount",
                alarmId = alarmId,
                scheduledAt = scheduledAt,
                fireId = resolvedFireId
            )
            putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarmId)
            putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, scheduledAt)
            putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, resolvedFireId)
            putExtra(AlarmService.EXTRA_WAKE_CONFIRM_REFIRE_COUNT, refireCount)
            if (expectedGeneration > 0) {
                putExtra(AlarmScheduler.EXTRA_EXPECTED_GENERATION, expectedGeneration)
            }
            if (restoreEpoch > 0L) {
                putExtra(AlarmScheduler.EXTRA_RESTORE_EPOCH, restoreEpoch)
            }
        }
    }

    fun legacyWakeCheckRefireBroadcastPendingIntent(
        context: Context,
        alarmId: Long,
        scheduledAt: Long,
        fireId: String = fireId(alarmId, scheduledAt),
        refireCount: Int,
        expectedGeneration: Int = 0,
        restoreEpoch: Long = 0L
    ): PendingIntent {
        val resolvedFireId = fireId.ifBlank { fireId(alarmId, scheduledAt) }
        val intent = legacyWakeCheckRefireBroadcastIntent(
            context = context,
            alarmId = alarmId,
            scheduledAt = scheduledAt,
            fireId = resolvedFireId,
            refireCount = refireCount,
            expectedGeneration = expectedGeneration,
            restoreEpoch = restoreEpoch
        )
        return PendingIntent.getBroadcast(
            context,
            occurrenceRequestCode(
                kind = "legacy_wake_check_refire_r$refireCount",
                alarmId = alarmId,
                scheduledAt = scheduledAt,
                fireId = resolvedFireId
            ),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    fun lookupLegacyWakeCheckRefireBroadcastPendingIntent(
        context: Context,
        alarmId: Long,
        scheduledAt: Long,
        fireId: String = fireId(alarmId, scheduledAt),
        refireCount: Int
    ): PendingIntent? {
        val resolvedFireId = fireId.ifBlank { fireId(alarmId, scheduledAt) }
        val intent = legacyWakeCheckRefireBroadcastIntent(
            context = context,
            alarmId = alarmId,
            scheduledAt = scheduledAt,
            fireId = resolvedFireId,
            refireCount = refireCount
        )
        return PendingIntent.getBroadcast(
            context,
            occurrenceRequestCode(
                kind = "legacy_wake_check_refire_r$refireCount",
                alarmId = alarmId,
                scheduledAt = scheduledAt,
                fireId = resolvedFireId
            ),
            intent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )
    }

    fun legacyWakeConfirmStartBroadcastIntent(
        context: Context,
        alarmId: Long,
        scheduledAt: Long,
        fireId: String = fireId(alarmId, scheduledAt),
        refireCount: Int,
        stepToken: String = "",
        expectedGeneration: Int = 0,
        restoreEpoch: Long = 0L
    ): Intent {
        val resolvedFireId = fireId.ifBlank { fireId(alarmId, scheduledAt) }
        return Intent(context, com.sysadmindoc.alarmclock.receiver.AlarmReceiver::class.java).apply {
            action = AlarmService.ACTION_LEGACY_WAKE_CONFIRM_START
            data = occurrenceUri(
                kind = "legacy_wake_confirm_start_r$refireCount",
                alarmId = alarmId,
                scheduledAt = scheduledAt,
                fireId = resolvedFireId
            )
            putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarmId)
            putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, scheduledAt)
            putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, resolvedFireId)
            putExtra(AlarmService.EXTRA_WAKE_CONFIRM_REFIRE_COUNT, refireCount)
            if (stepToken.isNotBlank()) {
                putExtra(com.sysadmindoc.alarmclock.worker.WakeConfirmWorker.KEY_STEP_TOKEN, stepToken)
            }
            if (expectedGeneration > 0) {
                putExtra(AlarmScheduler.EXTRA_EXPECTED_GENERATION, expectedGeneration)
            }
            if (restoreEpoch > 0L) {
                putExtra(AlarmScheduler.EXTRA_RESTORE_EPOCH, restoreEpoch)
            }
        }
    }

    fun legacyWakeConfirmStartBroadcastPendingIntent(
        context: Context,
        alarmId: Long,
        scheduledAt: Long,
        fireId: String = fireId(alarmId, scheduledAt),
        refireCount: Int,
        stepToken: String = "",
        expectedGeneration: Int = 0,
        restoreEpoch: Long = 0L
    ): PendingIntent {
        val resolvedFireId = fireId.ifBlank { fireId(alarmId, scheduledAt) }
        val intent = legacyWakeConfirmStartBroadcastIntent(
            context = context,
            alarmId = alarmId,
            scheduledAt = scheduledAt,
            fireId = resolvedFireId,
            refireCount = refireCount,
            stepToken = stepToken,
            expectedGeneration = expectedGeneration,
            restoreEpoch = restoreEpoch
        )
        return PendingIntent.getBroadcast(
            context,
            occurrenceRequestCode(
                kind = "legacy_wake_confirm_start_r$refireCount",
                alarmId = alarmId,
                scheduledAt = scheduledAt,
                fireId = resolvedFireId
            ),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    fun lookupLegacyWakeConfirmStartBroadcastPendingIntent(
        context: Context,
        alarmId: Long,
        scheduledAt: Long,
        fireId: String = fireId(alarmId, scheduledAt),
        refireCount: Int
    ): PendingIntent? {
        val resolvedFireId = fireId.ifBlank { fireId(alarmId, scheduledAt) }
        val intent = legacyWakeConfirmStartBroadcastIntent(
            context = context,
            alarmId = alarmId,
            scheduledAt = scheduledAt,
            fireId = resolvedFireId,
            refireCount = refireCount
        )
        return PendingIntent.getBroadcast(
            context,
            occurrenceRequestCode(
                kind = "legacy_wake_confirm_start_r$refireCount",
                alarmId = alarmId,
                scheduledAt = scheduledAt,
                fireId = resolvedFireId
            ),
            intent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )
    }

    fun legacyWakeConfirmTimeoutBroadcastIntent(
        context: Context,
        alarmId: Long,
        scheduledAt: Long,
        fireId: String = fireId(alarmId, scheduledAt),
        refireCount: Int,
        stepToken: String = "",
        expectedGeneration: Int = 0,
        restoreEpoch: Long = 0L
    ): Intent {
        val resolvedFireId = fireId.ifBlank { fireId(alarmId, scheduledAt) }
        return Intent(context, com.sysadmindoc.alarmclock.receiver.AlarmReceiver::class.java).apply {
            action = AlarmService.ACTION_LEGACY_WAKE_CONFIRM_TIMEOUT
            data = occurrenceUri(
                kind = "legacy_wake_confirm_timeout_r$refireCount",
                alarmId = alarmId,
                scheduledAt = scheduledAt,
                fireId = resolvedFireId
            )
            putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarmId)
            putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, scheduledAt)
            putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, resolvedFireId)
            putExtra(AlarmService.EXTRA_WAKE_CONFIRM_REFIRE_COUNT, refireCount)
            if (stepToken.isNotBlank()) {
                putExtra(com.sysadmindoc.alarmclock.worker.WakeConfirmWorker.KEY_STEP_TOKEN, stepToken)
            }
            if (expectedGeneration > 0) {
                putExtra(AlarmScheduler.EXTRA_EXPECTED_GENERATION, expectedGeneration)
            }
            if (restoreEpoch > 0L) {
                putExtra(AlarmScheduler.EXTRA_RESTORE_EPOCH, restoreEpoch)
            }
        }
    }

    fun legacyWakeConfirmTimeoutBroadcastPendingIntent(
        context: Context,
        alarmId: Long,
        scheduledAt: Long,
        fireId: String = fireId(alarmId, scheduledAt),
        refireCount: Int,
        stepToken: String = "",
        expectedGeneration: Int = 0,
        restoreEpoch: Long = 0L
    ): PendingIntent {
        val resolvedFireId = fireId.ifBlank { fireId(alarmId, scheduledAt) }
        val intent = legacyWakeConfirmTimeoutBroadcastIntent(
            context = context,
            alarmId = alarmId,
            scheduledAt = scheduledAt,
            fireId = resolvedFireId,
            refireCount = refireCount,
            stepToken = stepToken,
            expectedGeneration = expectedGeneration,
            restoreEpoch = restoreEpoch
        )
        return PendingIntent.getBroadcast(
            context,
            occurrenceRequestCode(
                kind = "legacy_wake_confirm_timeout_r$refireCount",
                alarmId = alarmId,
                scheduledAt = scheduledAt,
                fireId = resolvedFireId
            ),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    fun lookupLegacyWakeConfirmTimeoutBroadcastPendingIntent(
        context: Context,
        alarmId: Long,
        scheduledAt: Long,
        fireId: String = fireId(alarmId, scheduledAt),
        refireCount: Int
    ): PendingIntent? {
        val resolvedFireId = fireId.ifBlank { fireId(alarmId, scheduledAt) }
        val intent = legacyWakeConfirmTimeoutBroadcastIntent(
            context = context,
            alarmId = alarmId,
            scheduledAt = scheduledAt,
            fireId = resolvedFireId,
            refireCount = refireCount
        )
        return PendingIntent.getBroadcast(
            context,
            occurrenceRequestCode(
                kind = "legacy_wake_confirm_timeout_r$refireCount",
                alarmId = alarmId,
                scheduledAt = scheduledAt,
                fireId = resolvedFireId
            ),
            intent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )
    }

    fun challengeAttemptPauseServiceIntent(
        context: Context,
        alarmId: Long,
        scheduledAt: Long,
        fireId: String = fireId(alarmId, scheduledAt),
        canonicalEnvelope: CanonicalEnvelope? = null
    ): Intent = Intent(context, AlarmService::class.java).apply {
        action = AlarmService.ACTION_CHALLENGE_ATTEMPT_PAUSE
        putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarmId)
        putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, scheduledAt)
        putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, fireId)
        canonicalEnvelope?.writeTo(this)
    }

    fun challengeAttemptResumeServiceIntent(
        context: Context,
        alarmId: Long,
        scheduledAt: Long,
        fireId: String = fireId(alarmId, scheduledAt),
        canonicalEnvelope: CanonicalEnvelope? = null
    ): Intent = Intent(context, AlarmService::class.java).apply {
        action = AlarmService.ACTION_CHALLENGE_ATTEMPT_RESUME
        putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarmId)
        putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, scheduledAt)
        putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, fireId)
        canonicalEnvelope?.writeTo(this)
    }

    fun challengeUnlockServiceIntent(
        context: Context,
        alarmId: Long,
        scheduledAt: Long,
        fireId: String = fireId(alarmId, scheduledAt),
        canonicalEnvelope: CanonicalEnvelope? = null
    ): Intent = Intent(context, AlarmService::class.java).apply {
        action = AlarmService.ACTION_CHALLENGE_UNLOCK
        putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarmId)
        putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, scheduledAt)
        putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, fireId)
        canonicalEnvelope?.writeTo(this)
    }

    fun firingActivityIntent(
        context: Context,
        alarmId: Long,
        scheduledAt: Long,
        fireId: String = fireId(alarmId, scheduledAt),
        firedAt: Long = 0L,
        canonicalEnvelope: CanonicalEnvelope? = null,
        alarmState: String? = null,
        refireAt: Long = 0L
    ): Intent = Intent(context, AlarmFiringActivity::class.java).apply {
        addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
        )
        putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarmId)
        putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, scheduledAt)
        putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, fireId)
        if (firedAt > 0L) {
            putExtra(AlarmService.EXTRA_FIRED_AT, firedAt)
        }
        if (!alarmState.isNullOrBlank()) {
            putExtra(AlarmService.EXTRA_ALARM_STATE, alarmState)
        }
        if (refireAt > 0L) {
            putExtra(AlarmService.EXTRA_REFIRE_AT, refireAt)
        }
        canonicalEnvelope?.writeTo(this)
    }

    fun occurrenceUri(
        kind: String,
        alarmId: Long,
        scheduledAt: Long,
        fireId: String,
        canonicalEnvelope: CanonicalEnvelope? = null
    ): Uri = Uri.Builder()
        .scheme("alarmclock")
        .authority("occurrence")
        .appendPath(kind)
        .appendPath(alarmId.toString())
        .appendPath(scheduledAt.toString())
        .appendQueryParameter("fireId", fireId)
        .apply {
            if (canonicalEnvelope != null) {
                appendQueryParameter("sessionId", canonicalEnvelope.sessionId)
                appendQueryParameter("sessionVersion", canonicalEnvelope.sessionVersion.toString())
                appendQueryParameter("generation", canonicalEnvelope.generation.toString())
                appendQueryParameter("revision", canonicalEnvelope.revision.toString())
                appendQueryParameter("occurrenceKey", canonicalEnvelope.occurrenceKey)
                if (canonicalEnvelope.ownerLeaseEpoch > 0L) {
                    appendQueryParameter("ownerLeaseEpoch", canonicalEnvelope.ownerLeaseEpoch.toString())
                }
                if (canonicalEnvelope.leaseWatermark > 0L) {
                    appendQueryParameter("leaseWatermark", canonicalEnvelope.leaseWatermark.toString())
                }
                if (canonicalEnvelope.leaseToken.isNotEmpty()) {
                    appendQueryParameter("leaseToken", canonicalEnvelope.leaseToken)
                }
            }
        }
        .build()

    fun occurrenceRequestCode(
        kind: String,
        alarmId: Long,
        scheduledAt: Long,
        fireId: String,
        canonicalEnvelope: CanonicalEnvelope? = null
    ): Int = if (canonicalEnvelope == null) {
        Objects.hash(kind, alarmId, scheduledAt, fireId)
    } else {
        Objects.hash(
            kind,
            alarmId,
            scheduledAt,
            fireId,
            canonicalEnvelope.sessionId,
            canonicalEnvelope.sessionVersion,
            canonicalEnvelope.generation,
            canonicalEnvelope.revision,
            canonicalEnvelope.occurrenceKey,
            canonicalEnvelope.ownerLeaseEpoch,
            canonicalEnvelope.leaseWatermark,
            canonicalEnvelope.leaseToken
        )
    }

    fun firingFullScreenPendingIntent(
        context: Context,
        alarmId: Long,
        scheduledAt: Long,
        fireId: String = fireId(alarmId, scheduledAt),
        firedAt: Long = 0L,
        kind: String = "fsi",
        canonicalEnvelope: CanonicalEnvelope? = null,
        alarmState: String? = null,
        refireAt: Long = 0L
    ): PendingIntent {
        val intent = firingActivityIntent(
            context = context,
            alarmId = alarmId,
            scheduledAt = scheduledAt,
            fireId = fireId,
            firedAt = firedAt,
            canonicalEnvelope = canonicalEnvelope,
            alarmState = alarmState,
            refireAt = refireAt
        ).apply {
            data = occurrenceUri(kind, alarmId, scheduledAt, fireId, canonicalEnvelope)
        }
        return PendingIntent.getActivity(
            context,
            occurrenceRequestCode(kind, alarmId, scheduledAt, fireId, canonicalEnvelope),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    fun snoozeActionPendingIntent(
        context: Context,
        alarmId: Long,
        scheduledAt: Long,
        fireId: String = fireId(alarmId, scheduledAt),
        firedAt: Long = 0L,
        canonicalEnvelope: CanonicalEnvelope? = null
    ): PendingIntent {
        val intent = Intent(context, SnoozeReceiver::class.java).apply {
            data = occurrenceUri("snooze", alarmId, scheduledAt, fireId, canonicalEnvelope)
            putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarmId)
            putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, scheduledAt)
            putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, fireId)
            putExtra(AlarmService.EXTRA_FIRED_AT, firedAt)
            canonicalEnvelope?.writeTo(this)
        }
        return PendingIntent.getBroadcast(
            context,
            occurrenceRequestCode("snooze", alarmId, scheduledAt, fireId, canonicalEnvelope),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    fun dismissActionPendingIntent(
        context: Context,
        alarmId: Long,
        scheduledAt: Long,
        fireId: String = fireId(alarmId, scheduledAt),
        firedAt: Long = 0L,
        canonicalEnvelope: CanonicalEnvelope? = null
    ): PendingIntent {
        val intent = Intent(context, DismissReceiver::class.java).apply {
            data = occurrenceUri("dismiss", alarmId, scheduledAt, fireId, canonicalEnvelope)
            putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarmId)
            putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, scheduledAt)
            putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, fireId)
            putExtra(AlarmService.EXTRA_FIRED_AT, firedAt)
            canonicalEnvelope?.writeTo(this)
        }
        return PendingIntent.getBroadcast(
            context,
            occurrenceRequestCode("dismiss", alarmId, scheduledAt, fireId, canonicalEnvelope),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    fun alarmEvent(
        alarm: Alarm,
        scheduledAt: Long,
        firedAt: Long,
        action: String,
        actionAt: Long,
        challengeRetryCount: Int = 0,
        challengeSolveTimeMs: Long = 0L,
        snoozeCount: Int = 0
    ): AlarmEvent {
        val dayOfWeek = Instant.ofEpochMilli(actionAt.coerceAtLeast(0L))
            .atZone(ZoneId.systemDefault())
            .dayOfWeek
            .value
        return AlarmEvent(
            alarmId = alarm.id,
            alarmLabel = alarm.label,
            scheduledTime = scheduledAt,
            firedAt = firedAt,
            action = action,
            actionAt = actionAt,
            challengeType = alarm.challengeType,
            challengeSolveTimeMs = challengeSolveTimeMs.coerceAtLeast(0L),
            challengeRetryCount = challengeRetryCount.coerceAtLeast(0),
            snoozeCount = snoozeCount.coerceAtLeast(0),
            dayOfWeek = dayOfWeek
        )
    }
}
