package com.sysadmindoc.alarmclock.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.sysadmindoc.alarmclock.BuildConfig
import com.sysadmindoc.alarmclock.directboot.DirectBootAlarmCache
import com.sysadmindoc.alarmclock.directboot.DirectBootFallbackScheduleResult
import com.sysadmindoc.alarmclock.directboot.DirectBootRegistrationPlan
import com.sysadmindoc.alarmclock.directboot.DirectBootRegistrationReconciler
import com.sysadmindoc.alarmclock.directboot.ExactRegistrationResult
import com.sysadmindoc.alarmclock.directboot.ReconcilerResult
import com.sysadmindoc.alarmclock.directboot.RegistrationRequest
import com.sysadmindoc.alarmclock.ui.timer.TimerNotifications
import com.sysadmindoc.alarmclock.ui.timer.TimerStore
import com.sysadmindoc.alarmclock.util.ReliabilityDoctor
import com.sysadmindoc.alarmclock.worker.BootRescheduleWorker
import com.sysadmindoc.alarmclock.worker.AlarmHealthWorker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Reschedules all enabled alarms after device boot, app update, or a clock
 * change (TIME_SET / TIMEZONE_CHANGED). AlarmManager intents are lost on
 * reboot, so this is essential. DATE_CHANGED was dropped: it is not an
 * exempt implicit broadcast, so the manifest registration never delivered
 * it — manual date changes also raise TIME_SET, which does arrive.
 *
 * v1.5.1 additions:
 * - Clears the `missed_alarm_state` prefs on BOOT_COMPLETED so a stale
 *   "last missed at" timestamp from before the reboot doesn't trigger
 *   [MissedAlarmUnlockReceiver] on the user's first unlock.
 * - Wraps [AlarmScheduler.rescheduleAll] in a `withTimeout` so a
 *   corrupt DB or storage lock can't pin the PendingResult forever.
 *
 * v1.5.4: Ceiling tightened from 30s → 8s. `goAsync()` extends the
 * BroadcastReceiver ANR window but only up to ~10 seconds on most
 * Android versions — a 30-second timeout could trip ANR before the
 * timeout fires. 8 seconds leaves headroom while still comfortably
 * covering realistic schedules.
 *
 * v1.10.0: Receiver work is now limited to quick state cleanup and enqueueing
 * [BootRescheduleWorker]. The actual alarm batch runs in WorkManager, outside
 * the receiver ANR window, so users with large alarm libraries are not racing
 * an 8-second broadcast timeout at boot.
 *
 * v1.13.5: LOCKED_BOOT_COMPLETED only uses the tiny device-protected alarm
 * snapshot. Room, DataStore, Hilt workers, custom ringtone URIs, and user
 * secrets remain credential-encrypted until the normal BOOT_COMPLETED path.
 */
class BootReceiver : BroadcastReceiver() {

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    internal var testScope: CoroutineScope? = null

    @androidx.annotation.VisibleForTesting
    internal var reconcilerProvider: (Context) -> DirectBootRegistrationReconciler = { ctx ->
        DirectBootRegistrationReconciler.getInstance(ctx)
    }

    @androidx.annotation.VisibleForTesting
    internal var v2DeliveryCapableProvider: () -> Boolean = { false }

    @androidx.annotation.VisibleForTesting
    internal var legacyFallbackScheduler: (Context) -> DirectBootFallbackScheduleResult = { ctx ->
        DirectBootAlarmCache.scheduleCachedAlarmWithResult(ctx)
    }

    @androidx.annotation.VisibleForTesting
    internal var lastReconcileResult: ReconcilerResult? = null

    @androidx.annotation.VisibleForTesting
    internal var lastLegacyFallbackResult: DirectBootFallbackScheduleResult? = null

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != Intent.ACTION_LOCKED_BOOT_COMPLETED &&
            action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED &&
            action != Intent.ACTION_TIME_CHANGED &&
            action != Intent.ACTION_TIMEZONE_CHANGED) return

        val appContext = context.applicationContext
        val pendingResult = goAsync()
        val activeScope = testScope ?: scope
        activeScope.launch {
            try {
                if (action == Intent.ACTION_LOCKED_BOOT_COMPLETED) {
                    val isV2Capable = v2DeliveryCapableProvider() ||
                        (BuildConfig.DEBUG && DirectBootAlarmCache.hasValidD4CapabilityForBoot(appContext))
                    val reconcileResult = if (isV2Capable) {
                        reconcilerProvider(context).reconcile(
                            RegistrationRequest(
                                requestId = "LOCKED_BOOT_COMPLETED",
                                reason = "LOCKED_BOOT_COMPLETED"
                            )
                        )
                    } else {
                        null
                    }
                    lastReconcileResult = reconcileResult
                    val v2ArmedAndCapable = isV2Capable &&
                        reconcileResult is ReconcilerResult.StableSuccess &&
                        (reconcileResult.plan is DirectBootRegistrationPlan.ArmNormal ||
                            reconcileResult.plan is DirectBootRegistrationPlan.AlreadyArmed) &&
                        (reconcileResult.registrationResult == null ||
                            reconcileResult.registrationResult is ExactRegistrationResult.Accepted)
                    if (v2ArmedAndCapable) {
                        // V2 has the ordinary alarms only; the V1 slot rings what is not in its queue.
                        lastLegacyFallbackResult = if (DirectBootAlarmCache.slotIsOutsideQueue(appContext)) {
                            legacyFallbackScheduler(appContext)
                        } else null
                        Log.i("BootReceiver", "V2 DirectBoot reconciler armed and capable; V1 fallback: $lastLegacyFallbackResult")
                    } else {
                        val fallbackResult = legacyFallbackScheduler(appContext)
                        lastLegacyFallbackResult = fallbackResult
                        if (!fallbackResult.isArmed &&
                            fallbackResult !is DirectBootFallbackScheduleResult.NoSchedulableTarget
                        ) {
                            Log.w("BootReceiver", "DirectBoot fallback not armed: $fallbackResult")
                        }
                    }
                    return@launch
                }

                // Before the first unlock the work below cannot run: WorkManager would end the process on a thread of its
                // own, and an alarm that rings in it. BOOT_COMPLETED does all of it after the unlock. Only the V2 queue
                // can follow a new zone already now.
                if (!androidx.core.os.UserManagerCompat.isUserUnlocked(appContext)) {
                    if (action == Intent.ACTION_TIMEZONE_CHANGED && v2DeliveryCapableProvider()) {
                        lastReconcileResult = reconcilerProvider(context).reconcile(
                            RegistrationRequest(requestId = "TIMEZONE_CHANGED", reason = "TIMEZONE_CHANGED")
                        )
                    }
                    return@launch
                }

                // v1.5.1: A reboot invalidates the "user will unlock any second now"
                // semantics of repeat-missed-alarm. Clear the state so the receiver
                // doesn't fire a stale miss after the user pressed the power button
                // deliberately.
                if (action == Intent.ACTION_BOOT_COMPLETED) {
                    ReliabilityDoctor.recordCurrentBuildFingerprint(appContext)
                    try {
                        val store = appContext.getSharedPreferences("missed_alarm_state", Context.MODE_PRIVATE)
                        MissedAlarmReplayPolicy.clearMissedAlarmMarkerUnconditional(store)
                    } catch (_: Exception) {
                        // Prefs backup failure isn't fatal — continue to reschedule.
                    }
                    val canceledTimers = TimerStore(appContext).removeRunningTimersForReboot()
                    if (canceledTimers.isNotEmpty()) {
                        TimerNotifications.postTimersCanceledAfterRestart(appContext, canceledTimers.size)
                    }
                } else if (action == Intent.ACTION_MY_PACKAGE_REPLACED) {
                    ReliabilityDoctor.recordCurrentBuildFingerprint(appContext)
                    val timerStore = TimerStore(appContext)
                    val snapshot = timerStore.restoreSnapshot()
                    val newlyFinishedIds = snapshot.newlyFinished.mapTo(mutableSetOf()) { it.id }
                    val pendingFinished = snapshot.newlyFinished + snapshot.records.filter {
                        it.state == com.sysadmindoc.alarmclock.ui.timer.TimerState.FINISHED &&
                            it.alertPending &&
                            it.id !in newlyFinishedIds
                    }
                    pendingFinished.forEach { finished ->
                        com.sysadmindoc.alarmclock.ui.timer.TimerAlarmService.fire(appContext, finished.id, finished.label)
                    }
                    snapshot.records.filter { it.state == com.sysadmindoc.alarmclock.ui.timer.TimerState.RUNNING }.forEach { record ->
                        com.sysadmindoc.alarmclock.ui.timer.TimerAlarmScheduler.schedule(appContext, record.id, record.endElapsedRealtime)
                        TimerNotifications.postRunning(appContext, record)
                    }
                }

                val forceRecalculate = action == Intent.ACTION_TIME_CHANGED ||
                    action == Intent.ACTION_TIMEZONE_CHANGED
                BootRescheduleWorker.enqueue(
                    context = appContext,
                    sourceAction = action,
                    forceRecalculate = forceRecalculate
                )
                if (shouldCheckAlarmHealthAfter(action)) {
                    AlarmHealthWorker.enqueueImmediate(appContext)
                }
            } catch (e: Exception) {
                Log.e("BootReceiver", "Failed to enqueue alarm reschedule", e)
            } finally {
                pendingResult?.finish()
            }
        }
    }
}

internal fun shouldCheckAlarmHealthAfter(action: String): Boolean =
    action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_MY_PACKAGE_REPLACED
