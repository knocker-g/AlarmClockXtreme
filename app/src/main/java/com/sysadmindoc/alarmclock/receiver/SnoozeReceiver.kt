package com.sysadmindoc.alarmclock.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.annotation.VisibleForTesting
import com.sysadmindoc.alarmclock.data.local.entity.AlarmIncidentEvent
import com.sysadmindoc.alarmclock.domain.AlarmScheduler
import com.sysadmindoc.alarmclock.domain.session.AlarmSessionRuntimeBridge
import com.sysadmindoc.alarmclock.domain.session.AlarmSessionState
import com.sysadmindoc.alarmclock.domain.session.CanonicalBridgeResolution
import com.sysadmindoc.alarmclock.domain.session.LifoForegroundElectionResult
import com.sysadmindoc.alarmclock.domain.session.resolveCanonicalBridge
import com.sysadmindoc.alarmclock.service.AlarmFireDismissContract
import com.sysadmindoc.alarmclock.service.AlarmGeneration
import com.sysadmindoc.alarmclock.service.AlarmService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Handles snooze action from notification button.
 */
class SnoozeReceiver : BroadcastReceiver() {

    @VisibleForTesting
    internal var testCanonicalBridgeProvider: (() -> AlarmSessionRuntimeBridge?)? = null

    @VisibleForTesting
    internal var testCanonicalBridgeResolutionOverride: (() -> CanonicalBridgeResolution)? = null

    @VisibleForTesting
    internal var testClockAndBootProvider: (() -> Triple<Long, Long, Long>)? = null

    @VisibleForTesting
    internal var testActionCompletionLatch: CompletableDeferred<Unit>? = null

    private fun resolveCanonicalClockAndBoot(context: Context): Triple<Long, Long, Long> {
        testClockAndBootProvider?.let { return it() }
        val nowWall = System.currentTimeMillis()
        val elapsed = SystemClock.elapsedRealtime()
        val bootCount = try {
            Settings.Global.getLong(context.contentResolver, Settings.Global.BOOT_COUNT, 0L)
        } catch (_: Throwable) {
            0L
        }
        return Triple(nowWall, elapsed, bootCount)
    }

    override fun onReceive(context: Context, intent: Intent) {
        val alarmId = intent.getLongExtra(AlarmScheduler.EXTRA_ALARM_ID, -1)
        if (alarmId == -1L) {
            testActionCompletionLatch?.complete(Unit)
            return
        }
        val scheduledAt = intent.getLongExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, 0L)
        val fireId = intent.getStringExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID)
            ?: AlarmIncidentEvent.fireIdFor(alarmId, scheduledAt)
        val firedAt = intent.getLongExtra(AlarmService.EXTRA_FIRED_AT, 0L)
        val incomingEnvelope = AlarmFireDismissContract.CanonicalEnvelope.fromIntent(intent)

        when (
            val bridgeResolution = resolveCanonicalBridge(
                context = context,
                testBridgeProvider = testCanonicalBridgeProvider,
                testResolutionOverride = testCanonicalBridgeResolutionOverride
            )
        ) {
            is CanonicalBridgeResolution.DependencyFailure -> {
                val pending = try { goAsync() } catch (_: Exception) { null }
                CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                    try {
                        recordAlarmIncidentsDirect(
                            context,
                            listOf(
                                ReceiverAlarmIncident(
                                    alarmId = alarmId,
                                    fireId = fireId,
                                    scheduledAt = scheduledAt,
                                    type = AlarmIncidentEvent.TYPE_BROADCAST,
                                    status = AlarmIncidentEvent.STATUS_FAILED,
                                    reasonCode = "SNOOZE_REJECTED_BRIDGE_DEPENDENCY_FAILURE",
                                    source = "SnoozeReceiver"
                                )
                            )
                        )
                    } finally {
                        testActionCompletionLatch?.complete(Unit)
                        pending?.finish()
                    }
                }
                return
            }

            is CanonicalBridgeResolution.Active -> {
                val activeBridge = bridgeResolution.bridge
                val pending = try { goAsync() } catch (_: Exception) { null }
                CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                    try {
                        if (incomingEnvelope == null || !incomingEnvelope.hasOperationalLease) {
                            recordAlarmIncidentsDirect(
                                context,
                                listOf(
                                    ReceiverAlarmIncident(
                                        alarmId = alarmId,
                                        fireId = fireId,
                                        scheduledAt = scheduledAt,
                                        type = AlarmIncidentEvent.TYPE_BROADCAST,
                                        status = AlarmIncidentEvent.STATUS_SKIPPED,
                                        reasonCode = "SNOOZE_REJECTED_MISSING_OR_INVALID_ENVELOPE",
                                        source = "SnoozeReceiver"
                                    )
                                )
                            )
                            return@launch
                        }

                        val (nowWallMs, elapsedMs, bootCount) = resolveCanonicalClockAndBoot(context)
                        val election = activeBridge.electForegroundOwner(
                            nowWallClockMs = nowWallMs,
                            elapsedRealtimeMs = elapsedMs,
                            bootCount = bootCount
                        )
                        if (election is LifoForegroundElectionResult.BlockedByUnknownOrQuarantine) {
                            recordAlarmIncidentsDirect(
                                context,
                                listOf(
                                    ReceiverAlarmIncident(
                                        alarmId = alarmId,
                                        fireId = fireId,
                                        scheduledAt = scheduledAt,
                                        type = AlarmIncidentEvent.TYPE_BROADCAST,
                                        status = AlarmIncidentEvent.STATUS_SKIPPED,
                                        reasonCode = "SNOOZE_REJECTED_BLOCKED_OR_QUARANTINE",
                                        source = "SnoozeReceiver"
                                    )
                                )
                            )
                            return@launch
                        }
                        if (election !is LifoForegroundElectionResult.ForegroundOwner) {
                            recordAlarmIncidentsDirect(
                                context,
                                listOf(
                                    ReceiverAlarmIncident(
                                        alarmId = alarmId,
                                        fireId = fireId,
                                        scheduledAt = scheduledAt,
                                        type = AlarmIncidentEvent.TYPE_BROADCAST,
                                        status = AlarmIncidentEvent.STATUS_SKIPPED,
                                        reasonCode = "SNOOZE_REJECTED_NO_CANONICAL_FG",
                                        source = "SnoozeReceiver"
                                    )
                                )
                            )
                            return@launch
                        }
                        val fgSession = election.session
                        if (fgSession.alarmId != alarmId) {
                            recordAlarmIncidentsDirect(
                                context,
                                listOf(
                                    ReceiverAlarmIncident(
                                        alarmId = alarmId,
                                        fireId = fireId,
                                        scheduledAt = scheduledAt,
                                        type = AlarmIncidentEvent.TYPE_BROADCAST,
                                        status = AlarmIncidentEvent.STATUS_SKIPPED,
                                        reasonCode = "SNOOZE_REJECTED_NON_FOREGROUND",
                                        source = "SnoozeReceiver"
                                    )
                                )
                            )
                            return@launch
                        }
                        if (!election.isRingingEligible) {
                            val reasonCode = if (fgSession.sessionState == AlarmSessionState.SNOOZED.name) {
                                "SNOOZE_REJECTED_ALREADY_SNOOZED"
                            } else {
                                "SNOOZE_REJECTED_NON_FIRING_STATE"
                            }
                            recordAlarmIncidentsDirect(
                                context,
                                listOf(
                                    ReceiverAlarmIncident(
                                        alarmId = alarmId,
                                        fireId = fireId,
                                        scheduledAt = scheduledAt,
                                        type = AlarmIncidentEvent.TYPE_BROADCAST,
                                        status = AlarmIncidentEvent.STATUS_SKIPPED,
                                        reasonCode = reasonCode,
                                        source = "SnoozeReceiver"
                                    )
                                )
                            )
                            return@launch
                        }
                        if (!incomingEnvelope.matches(fgSession)) {
                            recordAlarmIncidentsDirect(
                                context,
                                listOf(
                                    ReceiverAlarmIncident(
                                        alarmId = alarmId,
                                        fireId = fireId,
                                        scheduledAt = scheduledAt,
                                        type = AlarmIncidentEvent.TYPE_BROADCAST,
                                        status = AlarmIncidentEvent.STATUS_SKIPPED,
                                        reasonCode = "STALE_SNOOZE_CANONICAL_ENVELOPE",
                                        source = "SnoozeReceiver"
                                    )
                                )
                            )
                            return@launch
                        }
                        val observedWatermark = activeBridge.observedSequenceWatermark()
                        if (!incomingEnvelope.matchesOwnerAuthorization(election.ownerLease, observedWatermark)) {
                            recordAlarmIncidentsDirect(
                                context,
                                listOf(
                                    ReceiverAlarmIncident(
                                        alarmId = alarmId,
                                        fireId = fireId,
                                        scheduledAt = scheduledAt,
                                        type = AlarmIncidentEvent.TYPE_BROADCAST,
                                        status = AlarmIncidentEvent.STATUS_SKIPPED,
                                        reasonCode = "STALE_SNOOZE_OWNER_LEASE",
                                        source = "SnoozeReceiver"
                                    )
                                )
                            )
                            return@launch
                        }

                        val serviceIntent = AlarmFireDismissContract.snoozeServiceIntent(
                            context = context,
                            alarmId = alarmId,
                            scheduledAt = scheduledAt,
                            fireId = fireId,
                            firedAt = firedAt,
                            canonicalEnvelope = incomingEnvelope
                        )
                        try {
                            context.startForegroundService(serviceIntent)
                            recordAlarmIncidentsDirect(
                                context,
                                listOf(
                                    ReceiverAlarmIncident(
                                        alarmId = alarmId,
                                        fireId = fireId,
                                        scheduledAt = scheduledAt,
                                        type = AlarmIncidentEvent.TYPE_BROADCAST,
                                        status = AlarmIncidentEvent.STATUS_RECEIVED,
                                        reasonCode = "SNOOZE_ACTION_RECEIVED",
                                        source = "SnoozeReceiver"
                                    )
                                )
                            )
                        } catch (e: Exception) {
                            Log.e("SnoozeReceiver", "startForegroundService failed for alarm $alarmId", e)
                            recordAlarmIncidentsDirect(
                                context,
                                listOf(
                                    ReceiverAlarmIncident(
                                        alarmId = alarmId,
                                        fireId = fireId,
                                        scheduledAt = scheduledAt,
                                        type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                                        status = AlarmIncidentEvent.STATUS_FAILED,
                                        reasonCode = "SNOOZE_SERVICE_START_FAILED_${e.javaClass.simpleName}",
                                        source = "SnoozeReceiver"
                                    )
                                )
                            )
                        }
                    } finally {
                        testActionCompletionLatch?.complete(Unit)
                        pending?.finish()
                    }
                }
                return
            }

            is CanonicalBridgeResolution.Inactive -> Unit
        }

        val incomingGen = AlarmGeneration(alarmId, scheduledAt, fireId)
        val active = AlarmService.activeAlarm.get()
        if (
            (incomingGen.isValid && AlarmService.isUiSuppressedAsSnoozed(incomingGen)) ||
            (active != null && active.matches(incomingGen) && active.state == "SNOOZED")
        ) {
            recordAlarmIncidentsAsync(
                context,
                listOf(
                    ReceiverAlarmIncident(
                        alarmId = alarmId,
                        fireId = fireId,
                        scheduledAt = scheduledAt,
                        type = AlarmIncidentEvent.TYPE_BROADCAST,
                        status = AlarmIncidentEvent.STATUS_SKIPPED,
                        reasonCode = "SNOOZE_REJECTED_ALREADY_SNOOZED",
                        source = "SnoozeReceiver"
                    )
                )
            )
            return
        }

        val serviceIntent = AlarmFireDismissContract.snoozeServiceIntent(context, alarmId, scheduledAt, fireId, firedAt)
        try {
            context.startForegroundService(serviceIntent)
            recordAlarmIncidentsAsync(
                context,
                listOf(
                    ReceiverAlarmIncident(
                        alarmId = alarmId,
                        fireId = fireId,
                        scheduledAt = scheduledAt,
                        type = AlarmIncidentEvent.TYPE_BROADCAST,
                        status = AlarmIncidentEvent.STATUS_RECEIVED,
                        reasonCode = "SNOOZE_ACTION_RECEIVED",
                        source = "SnoozeReceiver"
                    )
                )
            )
        } catch (e: Exception) {
            Log.e("SnoozeReceiver", "startForegroundService failed for alarm $alarmId", e)
            recordAlarmIncidentsAsync(
                context,
                listOf(
                    ReceiverAlarmIncident(
                        alarmId = alarmId,
                        fireId = fireId,
                        scheduledAt = scheduledAt,
                        type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                        status = AlarmIncidentEvent.STATUS_FAILED,
                        reasonCode = "SNOOZE_SERVICE_START_FAILED_${e.javaClass.simpleName}",
                        source = "SnoozeReceiver"
                    )
                )
            )
        }
    }
}
