package com.sysadmindoc.alarmclock.worker

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.sysadmindoc.alarmclock.data.local.entity.AlarmIncidentEvent
import com.sysadmindoc.alarmclock.data.preferences.PreferencesManager
import com.sysadmindoc.alarmclock.data.repository.AlarmIncidentRepository
import com.sysadmindoc.alarmclock.service.AlarmFullScreenFallback
import com.sysadmindoc.alarmclock.data.repository.AlarmRepository
import com.sysadmindoc.alarmclock.directboot.DirectBootAlarmCache
import com.sysadmindoc.alarmclock.directboot.DirectBootAlarmService
import com.sysadmindoc.alarmclock.domain.AlarmScheduler
import com.sysadmindoc.alarmclock.domain.OwnerWorkIdentity
import com.sysadmindoc.alarmclock.domain.ProductionSchedulingRouteAuthority
import com.sysadmindoc.alarmclock.domain.ScheduleOutcome
import com.sysadmindoc.alarmclock.service.AlarmService
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.CancellationException
import javax.inject.Provider

/**
 * Proactive fire watchdog. Enqueued [FireWatchdogPolicy.WATCHDOG_DELAY_MS] after
 * every scheduled alarm fire (see [AlarmScheduler.scheduleSupportingWork]). When
 * it runs it checks whether AlarmManager ever delivered the fire; if not — and
 * the alarm is still enabled, in-window, and the user opted into repeat-missed
 * recovery — it re-fires the alarm through the same `AlarmService` start path
 * `WakeConfirmWorker` uses.
 *
 * This catches the failure class where the alarm was silently suppressed (Pixel
 * "missed alarm — unknown reason", OEM Doze kills) — cases the reactive
 * on-unlock replay can't see, because no miss was ever recorded. It can never
 * double-fire a working alarm: a delivered fire always writes a `BROADCAST`
 * incident, which short-circuits the re-fire.
 */
@org.jetbrains.annotations.VisibleForTesting
internal var outputAuthorityGateSeam: com.sysadmindoc.alarmclock.directboot.outputauthority.SharedOutputAuthorityGate? = null

@org.jetbrains.annotations.VisibleForTesting
internal var roomReceiptCheckerSeam: ((Long, Long) -> Boolean)? = null

@org.jetbrains.annotations.VisibleForTesting
internal var beforeWatchdogSlotLockBarrierSeam: (suspend (Long, Long) -> Unit)? = null

@HiltWorker
class FireWatchdogWorker @AssistedInject constructor(
    @Assisted private val context: Context,
    @Assisted workerParams: WorkerParameters,
    private val alarmRepository: AlarmRepository,
    private val preferencesManager: PreferencesManager,
    private val alarmIncidentRepository: AlarmIncidentRepository,
    private val routeAuthority: ProductionSchedulingRouteAuthority = ProductionSchedulingRouteAuthority(),
    private val alarmSchedulerProvider: Provider<AlarmScheduler>? = null
) : CoroutineWorker(context, workerParams) {

    override suspend fun doWork(): Result {
        val alarmId = inputData.getLong(KEY_ALARM_ID, -1L)
        if (alarmId == -1L) return Result.success()
        val scheduledAt = inputData.getLong(KEY_SCHEDULED_AT, 0L)
        val expectedGeneration = inputData.getInt(KEY_EXPECTED_GENERATION, 0)
        val expectedRestoreEpoch = inputData.getLong(KEY_EXPECTED_RESTORE_EPOCH, 0L)
        val fireId = AlarmIncidentEvent.fireIdFor(alarmId, scheduledAt)

        val ownerName = inputData.getString(OwnerWorkIdentity.KEY_OWNER_WORK)
        val ownerInstanceToken = inputData.getString(OwnerWorkIdentity.KEY_OWNER_INSTANCE_TOKEN)
        val ownerScheduleRevision = inputData.getLong(OwnerWorkIdentity.KEY_OWNER_SCHEDULE_REVISION, 0L)
        suspend fun currentWork(): Boolean {
            if (!routeAuthority.isOwnerRouteActive()) return ownerName == null
            if (ownerName == null || expectedGeneration <= 0 || expectedRestoreEpoch <= 0L) return false
            return try {
                val authority = alarmRepository.getAuthorityByAlarmId(alarmId)
                val epoch = alarmRepository.database.scheduleAuthorityDao().getMetaById(1)?.restoreEpoch
                epoch == expectedRestoreEpoch &&
                    OwnerWorkIdentity.settledWatchdog(authority, alarmId, scheduledAt, epoch)?.ownerUniqueName() == ownerName
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                false
            }
        }
        if (!currentWork()) return Result.success()
        var refired = false

        // Pre-lock read (may become stale before entering per-alarm lock; re-verified below)
        alarmRepository.getById(alarmId)
        beforeWatchdogSlotLockBarrierSeam?.invoke(alarmId, scheduledAt)

        val result = AlarmScheduler.withLegacyV1OccurrenceLock(alarmId) {
            if (!currentWork()) return@withLegacyV1OccurrenceLock Result.success()
            val alarm = alarmRepository.getById(alarmId)
            if (expectedGeneration > 0 && alarm != null && !alarm.isQuickAlarm && alarm.generation != expectedGeneration) {
                recordIncident(
                    alarmId = alarmId,
                    fireId = fireId,
                    scheduledAt = scheduledAt,
                    type = AlarmIncidentEvent.TYPE_SCHEDULE,
                    status = AlarmIncidentEvent.STATUS_SKIPPED,
                    reasonCode = "FIRE_WATCHDOG_STALE_GENERATION"
                )
                return@withLegacyV1OccurrenceLock Result.success()
            }
            if (expectedRestoreEpoch > 0L) {
                val currentEpoch = try {
                    alarmRepository.database.scheduleAuthorityDao().getMetaById(1)?.restoreEpoch
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    null
                }
                if (currentEpoch == null || currentEpoch <= 0L || currentEpoch != expectedRestoreEpoch) {
                    recordIncident(
                        alarmId = alarmId,
                        fireId = fireId,
                        scheduledAt = scheduledAt,
                        type = AlarmIncidentEvent.TYPE_SCHEDULE,
                        status = AlarmIncidentEvent.STATUS_SKIPPED,
                        reasonCode = "FIRE_WATCHDOG_STALE_RESTORE_EPOCH"
                    )
                    return@withLegacyV1OccurrenceLock Result.success()
                }
            }
            val repeatMissedEnabled = preferencesManager.getCurrentSettings().repeatMissedAlarms
            val deliveryCount = alarmIncidentRepository.occurrenceDeliveryCount(alarmId, scheduledAt)
            val nowMs = System.currentTimeMillis()
            val bfuFiredEvidenceStatus = DirectBootAlarmCache.inspectFiredEvidenceForOccurrence(
                context = context,
                alarmId = alarmId,
                scheduledAt = scheduledAt,
                nowMs = nowMs
            )
            val bfuActiveOutputOwnsOccurrence = DirectBootAlarmService.isActivelyFiringV1Occurrence(
                alarmId = alarmId,
                triggerTime = scheduledAt
            )

            val decision = FireWatchdogPolicy.decide(
                repeatMissedEnabled = repeatMissedEnabled,
                alarmExists = alarm != null,
                isEnabled = alarm?.isEnabled == true,
                deliveryCount = deliveryCount,
                scheduledAtMs = scheduledAt,
                nowMs = nowMs,
                bfuFiredEvidenceStatus = bfuFiredEvidenceStatus,
                bfuActiveOutputOwnsOccurrence = bfuActiveOutputOwnsOccurrence
            )

            if (!decision.shouldRefire) {
                recordIncident(
                    alarmId = alarmId,
                    fireId = fireId,
                    scheduledAt = scheduledAt,
                    type = AlarmIncidentEvent.TYPE_SCHEDULE,
                    status = AlarmIncidentEvent.STATUS_SKIPPED,
                    reasonCode = decision.reasonCode
                )
                return@withLegacyV1OccurrenceLock Result.success()
            }

            val gate = outputAuthorityGateSeam ?: com.sysadmindoc.alarmclock.directboot.outputauthority.SharedOutputAuthorityGate.getInstance(context)
            var claimNonce: String? = null
            val occKey = if (gate.isEnabled) {
                if (alarmId <= 0L || scheduledAt <= 0L) {
                    recordIncident(
                        alarmId = alarmId,
                        fireId = fireId,
                        scheduledAt = scheduledAt,
                        type = AlarmIncidentEvent.TYPE_SCHEDULE,
                        status = AlarmIncidentEvent.STATUS_SKIPPED,
                        reasonCode = "FIRE_WATCHDOG_INVALID_KEY"
                    )
                    return@withLegacyV1OccurrenceLock Result.success()
                }
                // Rung or missed before the unlock, and already handed over: it is decided and does not ring again.
                if (alarmRepository.database.directBootOccurrenceReceiptDao().findByAlarmId(alarmId).any { it.triggerTime == scheduledAt }) {
                    recordIncident(
                        alarmId = alarmId,
                        fireId = fireId,
                        scheduledAt = scheduledAt,
                        type = AlarmIncidentEvent.TYPE_SCHEDULE,
                        status = AlarmIncidentEvent.STATUS_SKIPPED,
                        reasonCode = "FIRE_WATCHDOG_DECIDED_BEFORE_UNLOCK"
                    )
                    return@withLegacyV1OccurrenceLock Result.success()
                }
                val key = com.sysadmindoc.alarmclock.directboot.OutputOccurrenceKey(alarmId, scheduledAt, 0)
                val res = gate.reserveForServiceStart(context, key, com.sysadmindoc.alarmclock.directboot.LegacyClaimSource.FIRE_WATCHDOG)
                if (res !is com.sysadmindoc.alarmclock.directboot.outputauthority.OutputAuthorizationResult.Authorized) {
                    recordIncident(
                        alarmId = alarmId,
                        fireId = fireId,
                        scheduledAt = scheduledAt,
                        type = AlarmIncidentEvent.TYPE_SCHEDULE,
                        status = AlarmIncidentEvent.STATUS_SKIPPED,
                        reasonCode = "FIRE_WATCHDOG_AUTHORITY_REJECTED_${res.javaClass.simpleName}"
                    )
                    return@withLegacyV1OccurrenceLock Result.success()
                }
                claimNonce = res.activeNonce
                key
            } else {
                null
            }

            refired = true
            // Re-fire through the same path WakeConfirmWorker uses so behavior can't
            // diverge from a normal fire. This goes straight to the service (not via
            // AlarmReceiver), so it writes no BROADCAST incident and cannot trigger a
            // second watchdog.
            val startIntent = com.sysadmindoc.alarmclock.service.AlarmFireDismissContract.startServiceIntent(
                context = context,
                alarmId = alarmId,
                scheduledAt = scheduledAt,
                fireId = fireId,
                restoreEpoch = expectedRestoreEpoch,
                expectedGeneration = expectedGeneration,
                ownerInstanceToken = ownerInstanceToken,
                ownerScheduleRevision = ownerScheduleRevision
            ).apply {
                if (claimNonce != null) {
                    putExtra(AlarmService.EXTRA_CLAIM_NONCE, claimNonce)
                }
            }
            if (!currentWork()) {
                val abortOk = if (occKey != null && claimNonce != null) {
                    gate.abortClaim(
                        context,
                        occKey,
                        claimNonce,
                        com.sysadmindoc.alarmclock.directboot.LegacyTerminalOutcome.REJECTED_NO_OUTPUT
                    )
                } else {
                    true
                }
                return@withLegacyV1OccurrenceLock if (abortOk) Result.success() else Result.failure()
            }
            try {
                context.startForegroundService(startIntent)
                recordIncident(
                    alarmId = alarmId,
                    fireId = fireId,
                    scheduledAt = scheduledAt,
                    type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                    status = AlarmIncidentEvent.STATUS_REQUESTED,
                    reasonCode = decision.reasonCode
                )
                Result.success()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Without the battery-optimisation exemption the platform refuses
                // the foreground-service start, and the whole point of the watchdog
                // is that a missed alarm does not stay missed. Surface it as a
                // full-screen intent instead of failing quietly.
                val roomChecker = roomReceiptCheckerSeam ?: try {
                    val dao = alarmRepository.database.directBootOccurrenceReceiptDao()
                    val checker: (Long, Long) -> Boolean = { aId, sAt ->
                        dao.findByAlarmId(aId).any { it.triggerTime == sAt }
                    }
                    checker
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) { null }

                val fallbackPosted = try {
                    alarm != null && currentWork() && AlarmFullScreenFallback.post(
                        context = context,
                        alarmId = alarm.id,
                        scheduledAt = scheduledAt,
                        fireId = fireId,
                        hideLabel = preferencesManager.getCurrentSettings()
                            .hideAlarmLabelsOnPublicSurfaces,
                        label = alarm.label,
                        claimNonce = claimNonce,
                        refireCount = 0,
                        roomReceiptChecker = roomChecker,
                        authorityGate = if (gate.isEnabled) gate else null
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    false
                }
                val abortSucceeded = if (!fallbackPosted && occKey != null && claimNonce != null) {
                    gate.abortClaim(context, occKey, claimNonce, com.sysadmindoc.alarmclock.directboot.LegacyTerminalOutcome.REJECTED_NO_OUTPUT)
                } else {
                    true
                }
                if (!abortSucceeded) {
                    android.util.Log.e(SOURCE, "abortClaim failed for alarm $alarmId @ $scheduledAt; preserving fail-closed state")
                    recordIncident(
                        alarmId = alarmId,
                        fireId = fireId,
                        scheduledAt = scheduledAt,
                        type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                        status = AlarmIncidentEvent.STATUS_FAILED,
                        reasonCode = "FIRE_WATCHDOG_ABORT_CLAIM_FAILED"
                    )
                }
                recordIncident(
                    alarmId = alarmId,
                    fireId = fireId,
                    scheduledAt = scheduledAt,
                    type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                    status = if (fallbackPosted) AlarmIncidentEvent.STATUS_SUCCEEDED
                    else AlarmIncidentEvent.STATUS_FAILED,
                    reasonCode = if (fallbackPosted) "FIRE_WATCHDOG_FSI_FALLBACK"
                    else "FIRE_WATCHDOG_REFIRE_START_FAILED"
                )
                if (abortSucceeded) Result.success() else Result.failure()
            }
        }

        // Owner boot and health replays skip an elapsed SET. If this occurrence is still the current one
        // and will not ring again, nothing else would register the following occurrence.
        // A re-fire is left alone: its dismissal registers the next one.
        val scheduler = alarmSchedulerProvider
        if (refired || scheduler == null || !routeAuthority.isOwnerRouteActive() || !currentWork()) return result
        return when (scheduler.get().rescheduleAllInBatches(onlyAlarmId = alarmId).outcomes[alarmId]) {
            null, is ScheduleOutcome.RegistrationFailed ->
                if (runAttemptCount < MAX_ATTEMPTS) Result.retry() else Result.failure()
            else -> result
        }
    }

    private suspend fun recordIncident(
        alarmId: Long,
        fireId: String,
        scheduledAt: Long,
        type: String,
        status: String,
        reasonCode: String
    ) {
        alarmIncidentRepository.record(
            alarmId = alarmId,
            fireId = fireId,
            scheduledAt = scheduledAt,
            type = type,
            status = status,
            reasonCode = reasonCode,
            source = SOURCE
        )
    }

    companion object {
        const val KEY_ALARM_ID = "alarm_id"
        const val KEY_SCHEDULED_AT = "scheduled_at"
        const val KEY_EXPECTED_GENERATION = "expected_generation"
        const val KEY_EXPECTED_RESTORE_EPOCH = "expected_restore_epoch"
        const val SOURCE = "FireWatchdogWorker"
        private const val MAX_ATTEMPTS = 3

        fun uniqueName(alarmId: Long): String = "fire_watchdog_$alarmId"
    }
}
