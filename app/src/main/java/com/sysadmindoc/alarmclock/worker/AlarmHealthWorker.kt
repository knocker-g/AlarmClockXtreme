package com.sysadmindoc.alarmclock.worker

import android.Manifest
import android.app.ActivityManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import androidx.annotation.StringRes
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.os.UserManagerCompat
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.sysadmindoc.alarmclock.MainActivity
import com.sysadmindoc.alarmclock.R
import com.sysadmindoc.alarmclock.data.repository.AlarmRepository
import com.sysadmindoc.alarmclock.directboot.DirectBootEventConsumerEngine
import com.sysadmindoc.alarmclock.directboot.DirectBootUnlockReceiver
import com.sysadmindoc.alarmclock.domain.AlarmScheduler
import com.sysadmindoc.alarmclock.domain.ScheduleAuthorityReconciler
import com.sysadmindoc.alarmclock.domain.fencing
import com.sysadmindoc.alarmclock.service.AlarmService
import com.sysadmindoc.alarmclock.util.ManufacturerCompat
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.CancellationException

@HiltWorker
class AlarmHealthWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted workerParams: WorkerParameters,
    private val alarmRepository: AlarmRepository,
    private val alarmScheduler: AlarmScheduler,
    private val scheduleAuthorityReconciler: ScheduleAuthorityReconciler,
    private val routeAuthority: com.sysadmindoc.alarmclock.domain.ProductionSchedulingRouteAuthority = com.sysadmindoc.alarmclock.domain.ProductionSchedulingRouteAuthority(),
    private val cutoverAssessor: com.sysadmindoc.alarmclock.domain.ScheduleAuthorityPreflightAssessor? = null
) : CoroutineWorker(context, workerParams) {

    override suspend fun doWork(): Result =
        checkHealth().also {
            if (it == Result.failure()) ReservationAlertNotifier.announce(applicationContext)
            com.sysadmindoc.alarmclock.domain.OwnerRouteAdmission.review(applicationContext, routeAuthority, cutoverAssessor)
        }

    private suspend fun checkHealth(): Result {
        val skipReschedule = inputData.getBoolean(KEY_SKIP_RESCHEDULE, false)
        val ownerBatch = try {
            if (routeAuthority.isOwnerRouteActive()) {
                val admission = alarmScheduler.bootstrapMissingOwnerAuthorities(moveStaleTargets = !skipReschedule)
                val replayed = scheduleAuthorityReconciler.reconcilePendingBatch(
                    repairSettled = !skipReschedule,
                    alarmLookup = admission.fencing(alarmRepository)
                )
                replayed.withAdmissionOutcomes(admission)
                    .also { alarmScheduler.reconstructOwnerFireWatchdogs(it) }
            } else null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.e("AlarmHealthWorker", "ScheduleAuthority reconciliation failed", e)
            alarmScheduler.reportRecoveryInterrupted(e)
            return if (runAttemptCount < MAX_ATTEMPTS) Result.retry() else Result.failure()
        }

        try {
            alarmScheduler.alignDirectBootLane()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w("AlarmHealthWorker", "DirectBoot lane could not be checked; the next run repeats it", e)
        }

        val wakeConfirmRecoveryResult = try {
            val incidentRepo = runCatching {
                com.sysadmindoc.alarmclock.data.repository.AlarmIncidentRepository(
                    alarmRepository.database.alarmIncidentEventDao(),
                    applicationContext
                )
            }.getOrNull()
            WakeConfirmOccurrenceStore.recoverPendingEnqueues(
                context = applicationContext,
                alarmRepository = alarmRepository,
                trigger = WakeConfirmOccurrenceStore.RecoveryTrigger.HEALTH_CHECK,
                alarmIncidentRepository = incidentRepo,
                routeAuthority = routeAuthority
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w("AlarmHealthWorker", "Pending WakeConfirm recovery failed", e)
            alarmScheduler.reportIfAlarmsUnreadable()
            if (runAttemptCount < MAX_ATTEMPTS) {
                return Result.retry()
            }
            return Result.failure()
        }
        if (wakeConfirmRecoveryResult.refireRetryNeededCount > 0) {
            if (runAttemptCount < MAX_ATTEMPTS) {
                android.util.Log.w(
                    "AlarmHealthWorker",
                    "Pending WakeConfirm refire recovery incomplete (retryNeeded=${wakeConfirmRecoveryResult.refireRetryNeededCount}, " +
                        "failed=${wakeConfirmRecoveryResult.refireFailedCount}); requesting retry"
                )
                return Result.retry()
            } else {
                android.util.Log.e(
                    "AlarmHealthWorker",
                    "Pending WakeConfirm refire recovery exhausted MAX_ATTEMPTS ($MAX_ATTEMPTS); returning failure"
                )
                return Result.failure()
            }
        } else if (wakeConfirmRecoveryResult.refireFailedCount > 0) {
            android.util.Log.e(
                "AlarmHealthWorker",
                "Pending WakeConfirm refire recovery permanently failed (failed=${wakeConfirmRecoveryResult.refireFailedCount}); returning failure"
            )
            return Result.failure()
        }

        try {
            if (UserManagerCompat.isUserUnlocked(applicationContext)) {
                val deContext = applicationContext.createDeviceProtectedStorageContext()
                if (DirectBootUnlockReceiver.hasPendingTakeoverRecords(deContext, applicationContext)) {
                    val recoveryResult = DirectBootUnlockReceiver.runUnlockedRecovery(applicationContext)
                    android.util.Log.i("AlarmHealthWorker", "DirectBoot takeover recovery executed: $recoveryResult")
                    if (recoveryResult is DirectBootEventConsumerEngine.ConsumerExecutionResult.IncompleteRetirement ||
                        DirectBootUnlockReceiver.hasPendingTakeoverRecords(deContext, applicationContext)
                    ) {
                        if (runAttemptCount < MAX_ATTEMPTS) {
                            return Result.retry()
                        } else {
                            android.util.Log.w(
                                "AlarmHealthWorker",
                                "DirectBoot takeover recovery reached MAX_ATTEMPTS ($MAX_ATTEMPTS); settling to preserve evidence for periodic sweep"
                            )
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w("AlarmHealthWorker", "DirectBoot takeover recovery attempt failed", e)
            if (runAttemptCount < MAX_ATTEMPTS) {
                return Result.retry()
            }
        }

        if (ownerBatch != null && ownerBatch.failedCount > 0) {
            return if (runAttemptCount < MAX_ATTEMPTS) Result.retry() else Result.failure()
        }
        var completed = if (ownerBatch != null && ownerBatch.blockedCount > 0) Result.failure() else Result.success()
        val hasEnabledAlarms = try {
            alarmRepository.getEnabled().isNotEmpty()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.e("AlarmHealthWorker", "Enabled alarms could not be read", e)
            alarmScheduler.reportIfAlarmsUnreadable()
            return if (runAttemptCount < MAX_ATTEMPTS) Result.retry() else Result.failure()
        }
        if (!hasEnabledAlarms) {
            cancelWarningNotification()
            return completed
        }

        val powerManager = applicationContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val activityManager = applicationContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val notificationsAllowed = Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(
                applicationContext, Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        val exactAlarmsAllowed = if (Build.VERSION.SDK_INT >= 31) {
            val alarmManager = applicationContext.getSystemService(
                Context.ALARM_SERVICE
            ) as? android.app.AlarmManager
            alarmManager?.canScheduleExactAlarms() != false
        } else true

        if (ownerBatch == null && exactAlarmsAllowed && !skipReschedule) {
            val reserved = try {
                alarmScheduler.rescheduleAllInBatches(forceRecalculate = false).failedCount == 0
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.e("AlarmHealthWorker", "Periodic health reschedule failed", e)
                false
            }
            if (!reserved) completed = if (runAttemptCount < MAX_ATTEMPTS) Result.retry() else Result.failure()
        }

        val issues = alarmHealthIssues(
            AlarmHealthSignals(
                batteryOptimizationActive = powerManager?.isIgnoringBatteryOptimizations(
                    applicationContext.packageName
                ) == false,
                backgroundRestricted = Build.VERSION.SDK_INT >= 28 &&
                    activityManager?.isBackgroundRestricted == true,
                notificationsAllowed = notificationsAllowed,
                exactAlarmsAllowed = exactAlarmsAllowed,
                manufacturer = ManufacturerCompat.getManufacturer()
            )
        )

        if (issues.isEmpty()) {
            cancelWarningNotification()
            return completed
        }

        postWarningNotification(issues)
        return completed
    }

    private fun postWarningNotification(issues: List<AlarmHealthIssue>) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(
                applicationContext, Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }

        val nm = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return

        val sentences = issues.map { issue ->
            issue.manufacturer
                ?.let { applicationContext.getString(issue.messageRes, it) }
                ?: applicationContext.getString(issue.messageRes)
        }
        val text = sentences.joinToString(" ")

        val notification = NotificationCompat.Builder(applicationContext, AlarmService.CHANNEL_UPCOMING)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle(applicationContext.getString(R.string.notif_alarm_health_title))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            // Reliability reminder, not a firing alert — categorize it so Android 16
            // Notification Cooldown treats it correctly and never groups it with the
            // wake-critical alarm-category notifications (which stay CATEGORY_ALARM).
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setAutoCancel(true)
            .setContentIntent(
                android.app.PendingIntent.getActivity(
                    applicationContext,
                    0,
                    Intent(applicationContext, MainActivity::class.java).apply {
                        data = Uri.parse("acx://navigate/settings")
                        addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    },
                    android.app.PendingIntent.FLAG_UPDATE_CURRENT or
                        android.app.PendingIntent.FLAG_IMMUTABLE
                )
            )
            .build()

        nm.notify(NOTIFICATION_ID, notification)
    }

    private fun cancelWarningNotification() {
        val nm = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        nm?.cancel(NOTIFICATION_ID)
    }

    companion object {
        // Outside the open-ended 7000+timerId notification band (the old 9001
        // collided with a running timer's notification at timer id 2001).
        const val NOTIFICATION_ID = 6_503
        const val IMMEDIATE_WORK_NAME = "alarm_health_check_now"
        const val KEY_SKIP_RESCHEDULE = "skip_reschedule"
        const val MAX_ATTEMPTS = 3

        fun enqueueImmediate(context: Context) {
            val request = OneTimeWorkRequestBuilder<AlarmHealthWorker>()
                .setInputData(
                    androidx.work.Data.Builder()
                        .putBoolean(KEY_SKIP_RESCHEDULE, true)
                        .build()
                )
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                IMMEDIATE_WORK_NAME,
                ExistingWorkPolicy.REPLACE,
                request
            )
        }
    }
}

internal data class AlarmHealthSignals(
    val batteryOptimizationActive: Boolean,
    val backgroundRestricted: Boolean,
    val notificationsAllowed: Boolean,
    val exactAlarmsAllowed: Boolean,
    val manufacturer: String
)

/**
 * One reliability problem worth telling the user about.
 *
 * A resource id rather than a sentence: this list used to be built as English
 * and the worker's own test asserted on substrings of it, which is the pattern
 * that quietly breaks on the first translation.
 */
internal data class AlarmHealthIssue(
    @StringRes val messageRes: Int,
    val manufacturer: String? = null
)

internal fun alarmHealthIssues(signals: AlarmHealthSignals): List<AlarmHealthIssue> = buildList {
    if (signals.backgroundRestricted) {
        add(AlarmHealthIssue(R.string.health_background_restricted))
    }
    if (signals.batteryOptimizationActive) {
        val guidance = ManufacturerCompat.getGuidance(signals.manufacturer)
        add(
            guidance?.let {
                AlarmHealthIssue(
                    R.string.health_battery_optimization_manufacturer,
                    it.manufacturer
                )
            } ?: AlarmHealthIssue(R.string.health_battery_optimization)
        )
    }
    if (!signals.notificationsAllowed) {
        add(AlarmHealthIssue(R.string.health_notifications_denied))
    }
    if (!signals.exactAlarmsAllowed) {
        add(AlarmHealthIssue(R.string.health_exact_alarms_revoked))
    }
}
