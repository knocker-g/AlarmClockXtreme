package com.sysadmindoc.alarmclock.worker

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.provider.Settings
import androidx.annotation.VisibleForTesting
import androidx.core.app.NotificationCompat
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.Operation
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.sysadmindoc.alarmclock.AlarmClockApp
import com.sysadmindoc.alarmclock.R
import com.sysadmindoc.alarmclock.data.local.entity.AlarmIncidentEvent
import com.sysadmindoc.alarmclock.data.local.entity.AlarmSessionEntity
import com.sysadmindoc.alarmclock.data.preferences.PreferencesManager
import com.sysadmindoc.alarmclock.data.repository.AlarmIncidentRepository
import com.sysadmindoc.alarmclock.data.repository.AlarmRepository
import com.sysadmindoc.alarmclock.di.CanonicalSessionEntryPoint
import com.sysadmindoc.alarmclock.directboot.LegacyTerminalOutcome
import com.sysadmindoc.alarmclock.directboot.OutputOccurrenceKey
import com.sysadmindoc.alarmclock.directboot.outputauthority.OutputAuthorizationResult
import com.sysadmindoc.alarmclock.directboot.outputauthority.SharedOutputAuthorityGate
import com.sysadmindoc.alarmclock.domain.AlarmScheduler
import com.sysadmindoc.alarmclock.domain.session.AlarmSessionRuntimeBridge
import com.sysadmindoc.alarmclock.domain.session.AlarmSessionState
import com.sysadmindoc.alarmclock.domain.session.BridgeTerminalRequest
import com.sysadmindoc.alarmclock.domain.session.CanonicalBridgeResolution
import com.sysadmindoc.alarmclock.domain.session.LifoForegroundElectionResult
import com.sysadmindoc.alarmclock.domain.session.SessionBridgeOutcome
import com.sysadmindoc.alarmclock.domain.session.SessionTransitionOutcome
import com.sysadmindoc.alarmclock.domain.session.resolveCanonicalBridge
import com.sysadmindoc.alarmclock.service.AlarmFireDismissContract
import com.sysadmindoc.alarmclock.service.AlarmFullScreenFallback
import com.sysadmindoc.alarmclock.service.AlarmGeneration
import com.sysadmindoc.alarmclock.service.AlarmService
import com.sysadmindoc.alarmclock.ui.alarmfiring.WakeConfirmActivity
import dagger.hilt.android.EntryPointAccessors
import com.sysadmindoc.alarmclock.util.AlarmPublicText
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/**
 * F5: Post-alarm wake confirmation worker.
 *
 * Fires `wakeConfirmDelayMinutes` after alarm dismiss. Posts a high-priority
 * notification with a full-screen intent that opens [WakeConfirmActivity].
 * Waits up to [CONFIRM_WAIT_MS] for the user to confirm via the activity
 * (which writes occurrence-scoped `confirmed_<id>_<scheduledAt>=true`).
 * If still unconfirmed when the wait expires, re-fires the alarm (1..3).
 */
@HiltWorker
class WakeConfirmWorker @AssistedInject constructor(
    @Assisted private val context: Context,
    @Assisted workerParams: WorkerParameters,
    private val alarmRepository: AlarmRepository,
    private val preferencesManager: PreferencesManager,
    private val alarmIncidentRepository: AlarmIncidentRepository,
    private val routeAuthority: com.sysadmindoc.alarmclock.domain.ProductionSchedulingRouteAuthority =
        com.sysadmindoc.alarmclock.domain.ProductionSchedulingRouteAuthority()
) : CoroutineWorker(context, workerParams) {

    @VisibleForTesting
    internal var confirmWaitMsOverride: Long? = null

    @VisibleForTesting
    internal var pollIntervalMsOverride: Long? = null

    @VisibleForTesting
    internal var authorityGateOverride: SharedOutputAuthorityGate? = null

    @VisibleForTesting
    internal var testCanonicalBridgeProvider: (() -> AlarmSessionRuntimeBridge?)? = null

    @VisibleForTesting
    internal var testCanonicalBridgeResolutionOverride: CanonicalBridgeResolution? = null

    @VisibleForTesting
    internal var testClockAndBootProvider: (() -> Triple<Long, Long, Long>)? = null

    @VisibleForTesting
    internal var testStartForegroundServiceOverride: ((Intent) -> Unit)? = null

    internal sealed class CanonicalEnqueueOutcome {
        data class Enqueued(
            val workRequestId: java.util.UUID,
            val uniqueWorkName: String
        ) : CanonicalEnqueueOutcome()

        data class RecoveryRegistered(
            val uniqueWorkName: String
        ) : CanonicalEnqueueOutcome()

        data class Failed(
            val reason: String,
            val isTransient: Boolean
        ) : CanonicalEnqueueOutcome()

        data class Blocked(
            val reason: String
        ) : CanonicalEnqueueOutcome()
    }

    companion object {
        const val KEY_ALARM_ID = "alarm_id"
        const val KEY_ALARM_FIRE_ID = "alarm_fire_id"
        const val KEY_SCHEDULED_AT = "scheduled_at"
        const val KEY_REFIRE_COUNT = "refire_count"
        const val KEY_STEP_TOKEN = "step_token"
        const val KEY_CANONICAL_SESSION_ID = "canonical_session_id"
        const val KEY_CANONICAL_PHASE = "canonical_phase"
        const val KEY_CANONICAL_VERSION = "canonical_version"
        const val PHASE_ACTIVATE = "ACTIVATE"
        const val PHASE_TIMEOUT = "TIMEOUT"
        const val CHANNEL_WAKE_CONFIRM = "wake_confirm_channel"
        // Far above the other per-id notification ranges (TimerFinished is
        // 7000 + timerId, also unbounded) so a long-lived install with alarm
        // ids past 2000 can't collide wake-confirm and timer notifications.
        const val NOTIF_ID_BASE = 500_000

        /**
         * Width of the wake-confirm band. Without it the id grew with the alarm
         * id and eventually reached the Hue sunrise band at 800000.
         */
        private const val NOTIF_ID_RANGE = 100_000L

        internal fun notificationId(alarmId: Long, scheduledAt: Long = 0L): Int {
            if (scheduledAt <= 0L) {
                val mod = ((alarmId % NOTIF_ID_RANGE) + NOTIF_ID_RANGE) % NOTIF_ID_RANGE
                return (NOTIF_ID_BASE + mod).toInt()
            }
            val hash = (alarmId * 31L) xor scheduledAt xor (scheduledAt ushr 32)
            val offset = (hash and 0x7FFF_FFFFL) % NOTIF_ID_RANGE
            return (NOTIF_ID_BASE + offset).toInt()
        }

        internal fun notificationTag(alarmId: Long, scheduledAt: Long): String? {
            if (scheduledAt <= 0L) return null
            return buildString {
                append("wake_confirm_")
                append(alarmId)
                append('_')
                append(scheduledAt)
            }
        }

        internal fun canonicalCycleKey(sessionId: String, cycleVersion: Long): String =
            "wake_confirm_${sessionId}_c${cycleVersion}"

        internal fun canonicalSessionTag(sessionId: String): String =
            "wake_confirm_session_${sessionId}"

        internal fun canonicalNotificationId(sessionId: String, cycleVersion: Long): Int {
            val hash = sessionId.hashCode().toLong() * 31L xor cycleVersion xor (cycleVersion ushr 32)
            val offset = (hash and 0x7FFF_FFFFL) % NOTIF_ID_RANGE
            return (NOTIF_ID_BASE + offset).toInt()
        }

        internal fun canonicalNotificationTag(sessionId: String, cycleVersion: Long): String =
            canonicalCycleKey(sessionId, cycleVersion)

        private suspend fun enqueueAndVerifyUniqueWork(
            context: Context,
            uniqueWorkName: String,
            request: OneTimeWorkRequest
        ): CanonicalEnqueueOutcome = withContext(Dispatchers.IO) {
            val wm = try {
                WorkManager.getInstance(context.applicationContext)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return@withContext CanonicalEnqueueOutcome.Failed(
                    reason = "WORK_MANAGER_UNAVAILABLE_${e.javaClass.simpleName}",
                    isTransient = true
                )
            }
            val opState = try {
                val operation = wm.enqueueUniqueWork(uniqueWorkName, ExistingWorkPolicy.REPLACE, request)
                operation.result.get()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return@withContext CanonicalEnqueueOutcome.Failed(
                    reason = "WORK_MANAGER_ENQUEUE_FAILED_${e.javaClass.simpleName}",
                    isTransient = true
                )
            }
            if (opState !is Operation.State.SUCCESS) {
                return@withContext CanonicalEnqueueOutcome.Failed(
                    reason = "WORK_MANAGER_NON_SUCCESS_${opState?.javaClass?.simpleName ?: "NULL"}",
                    isTransient = true
                )
            }
            CanonicalEnqueueOutcome.Enqueued(request.id, uniqueWorkName)
        }

        internal suspend fun enqueueCanonicalWakeCheckWait(
            context: Context,
            session: AlarmSessionEntity,
            nowWallMs: Long
        ): CanonicalEnqueueOutcome {
            if (session.sessionId.isBlank() || session.sessionVersion <= 0L) {
                return CanonicalEnqueueOutcome.Failed("INVALID_SESSION_IDENTITY", isTransient = false)
            }
            if (session.refireEpochMs <= 0L) {
                return CanonicalEnqueueOutcome.Failed("MISSING_DURABLE_WAIT_DEADLINE", isTransient = false)
            }
            val delayMs = (session.refireEpochMs - nowWallMs).coerceAtLeast(0L)
            val request = OneTimeWorkRequestBuilder<WakeConfirmWorker>()
                .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
                .setInputData(
                    workDataOf(
                        KEY_ALARM_ID to session.alarmId,
                        KEY_SCHEDULED_AT to session.canonicalBaseTriggerMs,
                        KEY_ALARM_FIRE_ID to session.fireId,
                        KEY_CANONICAL_SESSION_ID to session.sessionId,
                        KEY_CANONICAL_PHASE to PHASE_ACTIVATE,
                        KEY_CANONICAL_VERSION to session.sessionVersion
                    )
                )
                .addTag(canonicalSessionTag(session.sessionId))
                .addTag(canonicalCycleKey(session.sessionId, session.sessionVersion))
                .build()
            val uniqueName = "${canonicalCycleKey(session.sessionId, session.sessionVersion)}_activate"
            return enqueueAndVerifyUniqueWork(context, uniqueName, request)
        }

        internal suspend fun enqueueCanonicalWakeCheckTimeout(
            context: Context,
            session: AlarmSessionEntity,
            nowWallMs: Long,
            remainingDelayMs: Long? = null
        ): CanonicalEnqueueOutcome {
            if (session.sessionId.isBlank() || session.sessionVersion <= 0L) {
                return CanonicalEnqueueOutcome.Failed("INVALID_SESSION_IDENTITY", isTransient = false)
            }
            if (session.wakeCheckDeadlineEpochMs <= 0L) {
                return CanonicalEnqueueOutcome.Failed("MISSING_DURABLE_WAKE_CHECK_DEADLINE", isTransient = false)
            }
            val delayMs = remainingDelayMs ?: (session.wakeCheckDeadlineEpochMs - nowWallMs).coerceAtLeast(0L)
            val request = OneTimeWorkRequestBuilder<WakeConfirmWorker>()
                .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
                .setInputData(
                    workDataOf(
                        KEY_ALARM_ID to session.alarmId,
                        KEY_SCHEDULED_AT to session.canonicalBaseTriggerMs,
                        KEY_ALARM_FIRE_ID to session.fireId,
                        KEY_CANONICAL_SESSION_ID to session.sessionId,
                        KEY_CANONICAL_PHASE to PHASE_TIMEOUT,
                        KEY_CANONICAL_VERSION to session.sessionVersion
                    )
                )
                .addTag(canonicalSessionTag(session.sessionId))
                .addTag(canonicalCycleKey(session.sessionId, session.sessionVersion))
                .build()
            val uniqueName = "${canonicalCycleKey(session.sessionId, session.sessionVersion)}_timeout"
            return enqueueAndVerifyUniqueWork(context, uniqueName, request)
        }

        internal suspend fun recoverCanonicalWakeCheckWait(
            context: Context,
            session: AlarmSessionEntity,
            nowWallMs: Long,
            bridgeAuthority: com.sysadmindoc.alarmclock.domain.session.SessionRuntimeBridgeAuthority? = null
        ): CanonicalEnqueueOutcome {
            if (session.sessionId.isBlank() || session.sessionVersion <= 0L) {
                return CanonicalEnqueueOutcome.Blocked("INVALID_SESSION_IDENTITY")
            }
            if (session.sessionState != AlarmSessionState.WAKE_CHECK_WAITING.name) {
                return CanonicalEnqueueOutcome.Blocked("SESSION_NOT_IN_WAITING_STATE")
            }
            if (session.refireEpochMs <= 0L) {
                return CanonicalEnqueueOutcome.Blocked("MISSING_DURABLE_WAIT_DEADLINE")
            }

            val resolvedAuthority = bridgeAuthority
                ?: (context.applicationContext as? AlarmClockApp)?.testCanonicalBridgeAuthorityOverride
                ?: runCatching {
                    EntryPointAccessors.fromApplication(
                        context.applicationContext,
                        CanonicalSessionEntryPoint::class.java
                    ).sessionRuntimeBridgeAuthority()
                }.getOrNull()

            if (resolvedAuthority == null || !resolvedAuthority.isBridgeActive()) {
                return CanonicalEnqueueOutcome.Blocked("BRIDGE_INACTIVE_NO_RECOVERY_TRIGGER")
            }

            // Primary attempt: direct enqueue of wake check wait worker
            val primaryEnqueue = enqueueCanonicalWakeCheckWait(context, session, nowWallMs)
            if (primaryEnqueue is CanonicalEnqueueOutcome.Enqueued || primaryEnqueue is CanonicalEnqueueOutcome.RecoveryRegistered) {
                return primaryEnqueue
            }

            // If primary enqueue failed, engage KNO-162 / KNO-165 BootRescheduleWorker recovery
            return try {
                val operation = BootRescheduleWorker.enqueue(
                    context = context,
                    sourceAction = "WAKE_CHECK_WAIT_RECOVERY",
                    forceRecalculate = false,
                    bridgeAuthority = resolvedAuthority
                )
                val state = operation.result.get()
                if (state is Operation.State.SUCCESS) {
                    CanonicalEnqueueOutcome.RecoveryRegistered(BootRescheduleWorker.WORK_NAME)
                } else {
                    CanonicalEnqueueOutcome.Blocked("RECOVERY_OPERATION_NON_SUCCESS_${state?.javaClass?.simpleName ?: "NULL"}")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                CanonicalEnqueueOutcome.Blocked("RECOVERY_TRIGGER_UNAVAILABLE_${e.javaClass.simpleName}")
            }
        }

        internal fun cancelCanonicalWork(
            context: Context,
            sessionId: String,
            cycleVersion: Long = 0L,
            session: AlarmSessionEntity? = null
        ) {
            if (sessionId.isBlank()) return
            runCatching {
                val wm = WorkManager.getInstance(context.applicationContext)
                if (cycleVersion > 0L) {
                    wm.cancelUniqueWork("${canonicalCycleKey(sessionId, cycleVersion)}_activate")
                    wm.cancelUniqueWork("${canonicalCycleKey(sessionId, cycleVersion)}_timeout")
                } else {
                    wm.cancelAllWorkByTag(canonicalSessionTag(sessionId))
                }
            }
            if (session != null) {
                runCatching {
                    AlarmScheduler.cancelWakeCheckRefireExactAlarm(context.applicationContext, session)
                }
            }
        }

        internal fun cancelCanonicalPrompt(
            context: Context,
            sessionId: String,
            cycleVersion: Long
        ) {
            if (sessionId.isBlank() || cycleVersion <= 0L) return
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            nm.cancel(canonicalNotificationTag(sessionId, cycleVersion), canonicalNotificationId(sessionId, cycleVersion))
        }

        // Time the user has to tap "I'm awake" before the alarm re-fires.
        const val CONFIRM_WAIT_SECONDS = 60
        private const val CONFIRM_WAIT_MS = CONFIRM_WAIT_SECONDS * 1_000L
        private const val POLL_INTERVAL_MS = 1_000L
        const val MAX_REFIRES = 3
        const val MAX_REFIRE_SCHEDULE_RETRIES = 3

        internal fun ensureChannel(context: Context) {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            if (nm.getNotificationChannel(CHANNEL_WAKE_CONFIRM) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_WAKE_CONFIRM,
                        context.getString(R.string.notif_wake_confirm_channel_name),
                        NotificationManager.IMPORTANCE_HIGH
                    ).apply {
                        description = context.getString(R.string.notif_wake_confirm_channel_description)
                        enableVibration(true)
                        setBypassDnd(true)
                    }
                )
            }
        }

        internal fun postPrompt(
            context: Context,
            alarmId: Long,
            label: String,
            hideLabel: Boolean,
            fireId: String,
            scheduledAt: Long,
            refireCount: Int,
            deadlineMillis: Long
        ): Boolean {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return false
            val notifId = notificationId(alarmId, scheduledAt)
            val notifTag = notificationTag(alarmId, scheduledAt)
            val activityIntent = Intent(context, WakeConfirmActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                data = Uri.parse("acx://wake-confirm/$alarmId/$scheduledAt")
                putExtra(WakeConfirmActivity.EXTRA_ALARM_ID, alarmId)
                putExtra(WakeConfirmActivity.EXTRA_ALARM_FIRE_ID, fireId)
                putExtra(WakeConfirmActivity.EXTRA_SCHEDULED_AT, scheduledAt)
                putExtra(WakeConfirmActivity.EXTRA_COUNTDOWN_SECONDS, CONFIRM_WAIT_SECONDS)
                putExtra(WakeConfirmActivity.EXTRA_DEADLINE_MILLIS, deadlineMillis)
                putExtra(WakeConfirmActivity.EXTRA_REFIRE_COUNT, refireCount)
            }
            val fullScreenPi = PendingIntent.getActivity(
                context,
                notifId,
                activityIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val title = AlarmPublicText.wakeConfirmTitle(label, hideLabel)
            val remainingAttempts = MAX_REFIRES - refireCount
            val contentText = if (remainingAttempts > 0) {
                "Confirm within ${CONFIRM_WAIT_SECONDS}s or the alarm rings again ($remainingAttempts left)."
            } else {
                "Final check — confirm within ${CONFIRM_WAIT_SECONDS}s."
            }
            val publicNotification = NotificationCompat.Builder(context, CHANNEL_WAKE_CONFIRM)
                .setSmallIcon(R.drawable.ic_alarm)
                .setContentTitle(AlarmPublicText.GENERIC_ALARM_LABEL)
                .setContentText(AlarmPublicText.GENERIC_ALARM_LABEL)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_ALARM)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .build()

            val notification = NotificationCompat.Builder(context, CHANNEL_WAKE_CONFIRM)
                .setSmallIcon(R.drawable.ic_alarm)
                .setContentTitle(title)
                .setContentText(contentText)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_ALARM)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setPublicVersion(publicNotification)
                .setFullScreenIntent(fullScreenPi, true)
                .setContentIntent(fullScreenPi)
                .setAutoCancel(true)
                .setOngoing(true)
                .build()

            nm.notify(notifTag, notifId, notification)
            return true
        }

        internal fun cancelPrompt(context: Context, alarmId: Long, scheduledAt: Long, cancelLegacyUntagged: Boolean = false) {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            nm.cancel(notificationTag(alarmId, scheduledAt), notificationId(alarmId, scheduledAt))
            if (cancelLegacyUntagged) {
                nm.cancel(notificationId(alarmId, 0L))
            }
        }
    }

    override suspend fun doWork(): Result {
        val bridgeResolution = resolveCanonicalBridge(
            context = context.applicationContext,
            testBridgeProvider = testCanonicalBridgeProvider,
            testResolutionOverride = testCanonicalBridgeResolutionOverride?.let { override -> { override } }
        )
        when (bridgeResolution) {
            is CanonicalBridgeResolution.Active -> {
                val canonicalSessionId = inputData.getString(KEY_CANONICAL_SESSION_ID).orEmpty().trim()
                val canonicalPhase = inputData.getString(KEY_CANONICAL_PHASE).orEmpty().trim()
                val canonicalVersion = inputData.getLong(KEY_CANONICAL_VERSION, 0L)
                if (canonicalSessionId.isNotBlank() && canonicalPhase.isNotBlank() && canonicalVersion > 0L) {
                    return executeCanonicalWakeCheckWork(
                        activeBridge = bridgeResolution.bridge,
                        sessionId = canonicalSessionId,
                        phase = canonicalPhase,
                        expectedVersion = canonicalVersion
                    )
                }
                // Canonical mode forbids touching legacy WakeConfirmOccurrenceStore.
                return Result.success()
            }
            is CanonicalBridgeResolution.DependencyFailure -> {
                val canonicalSessionId = inputData.getString(KEY_CANONICAL_SESSION_ID).orEmpty().trim()
                if (canonicalSessionId.isNotBlank()) {
                    return Result.retry()
                }
                return Result.failure()
            }
            CanonicalBridgeResolution.Inactive -> Unit
        }
        val alarmId = inputData.getLong(KEY_ALARM_ID, -1L)
        if (alarmId <= 0L) {
            return Result.success()
        }

        val rawScheduledAt = inputData.getLong(KEY_SCHEDULED_AT, 0L)
        val rawFireId = inputData.getString(KEY_ALARM_FIRE_ID).orEmpty().trim()
        val stepToken = inputData.getString(KEY_STEP_TOKEN).orEmpty()
        val wasLegacyMissingScheduledAt = rawScheduledAt <= 0L

        val scheduledAt: Long
        val fireId: String
        if (wasLegacyMissingScheduledAt) {
            val db = alarmRepository.database
            val resolution = try {
                WakeConfirmOccurrenceStore.resolveLegacyMissingScheduledAt(
                    context = context,
                    alarmId = alarmId,
                    workerFireId = rawFireId,
                    workerStepToken = stepToken,
                    roomDismissedTimesFetcher = { aid ->
                        (db.alarmEventDao().findRecentDismissedScheduledTimes(aid) +
                            db.alarmIncidentEventDao().findRecentDismissedScheduledTimes(aid))
                            .filter { it > 0L }
                            .distinct()
                    }
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                recordIncident(
                    alarmId = alarmId,
                    fireId = rawFireId.ifBlank { AlarmIncidentEvent.fireIdFor(alarmId, 0L) },
                    scheduledAt = 0L,
                    status = AlarmIncidentEvent.STATUS_FAILED,
                    reasonCode = "WAKE_CONFIRM_TRANSIENT_RESOLVE_ERROR_${e.javaClass.simpleName}"
                )
                return if (runAttemptCount + 1 < MAX_REFIRE_SCHEDULE_RETRIES) Result.retry() else Result.failure()
            }
            if (resolution !is WakeConfirmOccurrenceStore.LegacyOccurrenceResolution.Resolved) {
                recordIncident(
                    alarmId = alarmId,
                    fireId = rawFireId.ifBlank { AlarmIncidentEvent.fireIdFor(alarmId, 0L) },
                    scheduledAt = 0L,
                    status = AlarmIncidentEvent.STATUS_SKIPPED,
                    reasonCode = "WAKE_CONFIRM_INVALID_OCCURRENCE"
                )
                return Result.success()
            }
            scheduledAt = resolution.scheduledAt
            fireId = resolution.fireId
        } else {
            scheduledAt = rawScheduledAt
            fireId = rawFireId.takeIf { it.isNotBlank() }
                ?: AlarmIncidentEvent.fireIdFor(alarmId, scheduledAt)
        }

        val refireCount = inputData.getInt(KEY_REFIRE_COUNT, 0)
        if (refireCount !in 0..MAX_REFIRES) {
            recordIncident(
                alarmId = alarmId,
                fireId = fireId,
                scheduledAt = scheduledAt,
                status = AlarmIncidentEvent.STATUS_SKIPPED,
                reasonCode = "WAKE_CONFIRM_REFIRE_OUT_OF_BOUNDS"
            )
            return Result.success()
        }

        val pendingOsRefireRecovery = WakeConfirmOccurrenceStore.findPendingLegacyRefireRecovery(
            context = context,
            alarmId = alarmId,
            scheduledAt = scheduledAt,
            currentRefireCount = refireCount,
            workerStepToken = stepToken
        )
        val pendingPreConsumeRecovery = if (pendingOsRefireRecovery == null) {
            WakeConfirmOccurrenceStore.findPendingPreConsumeTimeoutRecovery(
                context = context,
                alarmId = alarmId,
                scheduledAt = scheduledAt,
                currentRefireCount = refireCount,
                workerStepToken = stepToken
            )
        } else {
            null
        }

        val alarm = try {
            alarmRepository.getById(alarmId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val nextAttempt = if (pendingOsRefireRecovery != null) {
                WakeConfirmOccurrenceStore.recordLegacyRefireOsScheduleFailureAttempt(
                    context = context,
                    alarmId = alarmId,
                    scheduledAt = scheduledAt,
                    refireCount = pendingOsRefireRecovery.pendingRefireOsScheduleCount,
                    permanent = false,
                    maxAttempts = MAX_REFIRE_SCHEDULE_RETRIES,
                    reasonCode = "WAKE_CONFIRM_REFIRE_TRANSIENT_DB_ERROR"
                )
            } else {
                WakeConfirmOccurrenceStore.recordPreConsumeRefireFailureAttempt(
                    context = context,
                    alarmId = alarmId,
                    scheduledAt = scheduledAt,
                    workerStepToken = stepToken,
                    maxAttempts = MAX_REFIRE_SCHEDULE_RETRIES,
                    reasonCode = "WAKE_CONFIRM_REFIRE_TRANSIENT_DB_ERROR"
                )
            }
            val exhausted = if (pendingOsRefireRecovery != null || WakeConfirmOccurrenceStore.findRecord(context, alarmId, scheduledAt) != null) {
                nextAttempt !in 1 until MAX_REFIRE_SCHEDULE_RETRIES
            } else {
                runAttemptCount + 1 >= MAX_REFIRE_SCHEDULE_RETRIES
            }
            recordIncident(
                alarmId = alarmId,
                fireId = fireId,
                scheduledAt = scheduledAt,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = if (exhausted) {
                    "WAKE_CONFIRM_REFIRE_RETRY_EXHAUSTED"
                } else {
                    "WAKE_CONFIRM_TRANSIENT_DB_ERROR_${e.javaClass.simpleName}"
                }
            )
            return if (exhausted) Result.failure() else Result.retry()
        }

        if (alarm == null) {
            if (pendingOsRefireRecovery != null) {
                WakeConfirmOccurrenceStore.recordLegacyRefireOsScheduleFailureAttempt(
                    context = context,
                    alarmId = alarmId,
                    scheduledAt = scheduledAt,
                    refireCount = pendingOsRefireRecovery.pendingRefireOsScheduleCount,
                    permanent = true,
                    maxAttempts = MAX_REFIRE_SCHEDULE_RETRIES,
                    reasonCode = "WAKE_CONFIRM_ALARM_ROW_MISSING"
                )
            } else {
                WakeConfirmOccurrenceStore.cancelOccurrenceWithReason(
                    context = context,
                    alarmId = alarmId,
                    scheduledAt = scheduledAt,
                    reasonCode = "WAKE_CONFIRM_ALARM_ROW_MISSING"
                )
            }
            recordIncident(
                alarmId = alarmId,
                fireId = fireId,
                scheduledAt = scheduledAt,
                status = AlarmIncidentEvent.STATUS_SKIPPED,
                reasonCode = "WAKE_CONFIRM_ALARM_ROW_MISSING"
            )
            return Result.success()
        }
        // Skip only if a repeating alarm was manually disabled by the user.
        // One-shot alarms are auto-disabled by handleAlarmFired() before
        // this worker runs, so checking isEnabled on them would always
        // skip — defeating wake confirmation for the exact use case where
        // users need it most.
        val isOneShot = !alarm.isRecurringSchedule
        verifyOwnerWorkIdentity(alarmId, scheduledAt, isOneShot)?.let { rejectReason ->
            recordIncident(
                alarmId = alarmId,
                fireId = fireId,
                scheduledAt = scheduledAt,
                status = AlarmIncidentEvent.STATUS_SKIPPED,
                reasonCode = rejectReason
            )
            return Result.success()
        }
        if (!alarm.isEnabled && !isOneShot) {
            if (pendingOsRefireRecovery != null) {
                WakeConfirmOccurrenceStore.recordLegacyRefireOsScheduleFailureAttempt(
                    context = context,
                    alarmId = alarmId,
                    scheduledAt = scheduledAt,
                    refireCount = pendingOsRefireRecovery.pendingRefireOsScheduleCount,
                    permanent = true,
                    maxAttempts = MAX_REFIRE_SCHEDULE_RETRIES,
                    reasonCode = "WAKE_CONFIRM_ALARM_DISABLED"
                )
            } else {
                WakeConfirmOccurrenceStore.cancelOccurrenceWithReason(
                    context = context,
                    alarmId = alarmId,
                    scheduledAt = scheduledAt,
                    reasonCode = "WAKE_CONFIRM_ALARM_DISABLED"
                )
            }
            recordIncident(
                alarmId = alarmId,
                fireId = fireId,
                scheduledAt = scheduledAt,
                status = AlarmIncidentEvent.STATUS_SKIPPED,
                reasonCode = "WAKE_CONFIRM_ALARM_DISABLED"
            )
            return Result.success()
        }

        val roomDismissChecker: suspend () -> Boolean = {
            val db = alarmRepository.database
            val eventCount = db.alarmEventDao().countDismissedByOccurrence(alarmId, scheduledAt)
            val incidentCount = db.alarmIncidentEventDao().countDismissedIncidentsByOccurrence(alarmId, scheduledAt)
            eventCount > 0 || incidentCount > 0
        }

        if (pendingOsRefireRecovery != null) {
            when (
                WakeConfirmOccurrenceStore.checkAndMigrateConfirmation(
                    context = context,
                    alarmId = alarmId,
                    scheduledAt = scheduledAt,
                    roomDismissChecker = roomDismissChecker
                )
            ) {
                is WakeConfirmOccurrenceStore.ConfirmationStatus.Confirmed -> {
                    cancelPrompt(alarmId, scheduledAt, wasLegacyMissingScheduledAt)
                    recordIncident(
                        alarmId = alarmId,
                        fireId = fireId,
                        scheduledAt = scheduledAt,
                        status = AlarmIncidentEvent.STATUS_SUCCEEDED,
                        reasonCode = "WAKE_CONFIRM_CONFIRMED"
                    )
                    return Result.success()
                }
                is WakeConfirmOccurrenceStore.ConfirmationStatus.StorageUnverifiable -> {
                    cancelPrompt(alarmId, scheduledAt, wasLegacyMissingScheduledAt)
                    recordIncident(
                        alarmId = alarmId,
                        fireId = fireId,
                        scheduledAt = scheduledAt,
                        status = AlarmIncidentEvent.STATUS_FAILED,
                        reasonCode = "WAKE_CONFIRM_STORAGE_UNVERIFIABLE"
                    )
                    return Result.failure()
                }
                is WakeConfirmOccurrenceStore.ConfirmationStatus.Unconfirmed -> Unit
            }
            cancelPrompt(alarmId, scheduledAt, wasLegacyMissingScheduledAt)
            return scheduleLegacyWakeCheckRefireExactAlarmAndFinalize(
                alarm = alarm,
                scheduledAt = scheduledAt,
                fireId = pendingOsRefireRecovery.fireId.ifBlank { fireId },
                nextRefire = pendingOsRefireRecovery.pendingRefireOsScheduleCount,
                recordedLineage = pendingOsRefireRecovery
            )
        }

        if (pendingPreConsumeRecovery != null) {
            when (
                WakeConfirmOccurrenceStore.checkAndMigrateConfirmation(
                    context = context,
                    alarmId = alarmId,
                    scheduledAt = scheduledAt,
                    roomDismissChecker = roomDismissChecker
                )
            ) {
                is WakeConfirmOccurrenceStore.ConfirmationStatus.Confirmed -> {
                    cancelPrompt(alarmId, scheduledAt, wasLegacyMissingScheduledAt)
                    recordIncident(
                        alarmId = alarmId,
                        fireId = fireId,
                        scheduledAt = scheduledAt,
                        status = AlarmIncidentEvent.STATUS_SUCCEEDED,
                        reasonCode = "WAKE_CONFIRM_CONFIRMED"
                    )
                    return Result.success()
                }
                is WakeConfirmOccurrenceStore.ConfirmationStatus.StorageUnverifiable -> {
                    cancelPrompt(alarmId, scheduledAt, wasLegacyMissingScheduledAt)
                    recordIncident(
                        alarmId = alarmId,
                        fireId = fireId,
                        scheduledAt = scheduledAt,
                        status = AlarmIncidentEvent.STATUS_FAILED,
                        reasonCode = "WAKE_CONFIRM_STORAGE_UNVERIFIABLE"
                    )
                    return Result.failure()
                }
                is WakeConfirmOccurrenceStore.ConfirmationStatus.Unconfirmed -> Unit
            }
            cancelPrompt(alarmId, scheduledAt, wasLegacyMissingScheduledAt)
            if (!AlarmScheduler.canScheduleExactAlarms(context)) {
                WakeConfirmOccurrenceStore.cancelOccurrenceWithReason(
                    context = context,
                    alarmId = alarmId,
                    scheduledAt = scheduledAt,
                    reasonCode = "WAKE_CONFIRM_REFIRE_EXACT_ALARM_PERMISSION_DENIED"
                )
                recordIncident(
                    alarmId = alarmId,
                    fireId = fireId,
                    scheduledAt = scheduledAt,
                    type = AlarmIncidentEvent.TYPE_SCHEDULE,
                    status = AlarmIncidentEvent.STATUS_FAILED,
                    reasonCode = "WAKE_CONFIRM_REFIRE_EXACT_ALARM_PERMISSION_DENIED"
                )
                return Result.failure()
            }
            val epochResult = WakeConfirmOccurrenceStore.readRestoreEpoch(alarmRepository.database)
            if (epochResult is WakeConfirmOccurrenceStore.RestoreEpochReadResult.ReadError) {
                val nextAttempt = WakeConfirmOccurrenceStore.recordPreConsumeRefireFailureAttempt(
                    context = context,
                    alarmId = alarmId,
                    scheduledAt = scheduledAt,
                    workerStepToken = stepToken,
                    maxAttempts = MAX_REFIRE_SCHEDULE_RETRIES,
                    reasonCode = "WAKE_CONFIRM_REFIRE_TRANSIENT_EPOCH_READ_ERROR"
                )
                val exhausted = nextAttempt !in 1 until MAX_REFIRE_SCHEDULE_RETRIES
                recordIncident(
                    alarmId = alarmId,
                    fireId = fireId,
                    scheduledAt = scheduledAt,
                    status = AlarmIncidentEvent.STATUS_FAILED,
                    reasonCode = if (exhausted) {
                        "WAKE_CONFIRM_REFIRE_RETRY_EXHAUSTED"
                    } else {
                        "WAKE_CONFIRM_REFIRE_TRANSIENT_EPOCH_READ_ERROR"
                    }
                )
                return if (exhausted) Result.failure() else Result.retry()
            }
            val dbEpoch = (epochResult as? WakeConfirmOccurrenceStore.RestoreEpochReadResult.Present)?.epoch ?: 0L
            val staleGen = !alarm.isQuickAlarm && (
                (pendingPreConsumeRecovery.expectedGeneration > 0 && alarm.generation != pendingPreConsumeRecovery.expectedGeneration) ||
                    (pendingPreConsumeRecovery.expectedGeneration == 0 && alarm.generation > 0)
                )
            val staleEpoch = pendingPreConsumeRecovery.restoreEpoch >= 0L && pendingPreConsumeRecovery.restoreEpoch != dbEpoch
            if (staleGen || staleEpoch) {
                val staleReason = if (staleEpoch) {
                    "WAKE_CONFIRM_REFIRE_CANCELLED_STALE_RESTORE_EPOCH"
                } else {
                    "WAKE_CONFIRM_REFIRE_CANCELLED_STALE_GENERATION"
                }
                WakeConfirmOccurrenceStore.cancelOccurrenceWithReason(
                    context = context,
                    alarmId = alarmId,
                    scheduledAt = scheduledAt,
                    reasonCode = staleReason
                )
                recordIncident(
                    alarmId = alarmId,
                    fireId = fireId,
                    scheduledAt = scheduledAt,
                    type = AlarmIncidentEvent.TYPE_SCHEDULE,
                    status = AlarmIncidentEvent.STATUS_SKIPPED,
                    reasonCode = staleReason
                )
                return Result.failure()
            }
            val alarmGeneration = alarm.generation.takeIf { !alarm.isQuickAlarm && it > 0 } ?: 0
            val consumeResult = WakeConfirmOccurrenceStore.consumeRefireStep(
                context = context,
                alarmId = alarmId,
                scheduledAt = scheduledAt,
                currentRefireCount = refireCount,
                workerStepToken = stepToken,
                expectedGeneration = alarmGeneration,
                restoreEpoch = dbEpoch
            )
            if (consumeResult !is WakeConfirmOccurrenceStore.RefireConsumeResult.Consumed) {
                recordIncident(
                    alarmId = alarmId,
                    fireId = fireId,
                    scheduledAt = scheduledAt,
                    status = AlarmIncidentEvent.STATUS_SKIPPED,
                    reasonCode = "WAKE_CONFIRM_REFIRE_STEP_REJECTED"
                )
                return Result.success()
            }
            return scheduleLegacyWakeCheckRefireExactAlarmAndFinalize(
                alarm = alarm,
                scheduledAt = scheduledAt,
                fireId = consumeResult.record.fireId.ifBlank { fireId },
                nextRefire = consumeResult.nextRefireCount,
                recordedLineage = consumeResult.record
            )
        }

        // Fail-closed authorization against DE WakeConfirm lineage (or Room dismiss proof for pre-S5-D workers)
        val authResult = WakeConfirmOccurrenceStore.authorizeWorkerExecution(
            context = context,
            alarmId = alarmId,
            scheduledAt = scheduledAt,
            refireCount = refireCount,
            workerStepToken = stepToken,
            roomDismissChecker = roomDismissChecker
        )
        if (authResult !is WakeConfirmOccurrenceStore.WorkerAuthResult.Authorized) {
            recordIncident(
                alarmId = alarmId,
                fireId = fireId,
                scheduledAt = scheduledAt,
                status = AlarmIncidentEvent.STATUS_SKIPPED,
                reasonCode = "WAKE_CONFIRM_UNAUTHORIZED"
            )
            return Result.success()
        }

        // Check confirmation (including 4-proof legacy migration) BEFORE posting prompt
        when (
            WakeConfirmOccurrenceStore.checkAndMigrateConfirmation(
                context = context,
                alarmId = alarmId,
                scheduledAt = scheduledAt,
                roomDismissChecker = roomDismissChecker
            )
        ) {
            is WakeConfirmOccurrenceStore.ConfirmationStatus.Confirmed -> {
                recordIncident(
                    alarmId = alarmId,
                    fireId = fireId,
                    scheduledAt = scheduledAt,
                    status = AlarmIncidentEvent.STATUS_SUCCEEDED,
                    reasonCode = "WAKE_CONFIRM_CONFIRMED"
                )
                return Result.success()
            }
            is WakeConfirmOccurrenceStore.ConfirmationStatus.StorageUnverifiable -> {
                recordIncident(
                    alarmId = alarmId,
                    fireId = fireId,
                    scheduledAt = scheduledAt,
                    status = AlarmIncidentEvent.STATUS_FAILED,
                    reasonCode = "WAKE_CONFIRM_STORAGE_UNVERIFIABLE"
                )
                return Result.failure()
            }
            is WakeConfirmOccurrenceStore.ConfirmationStatus.Unconfirmed -> Unit
        }

        val waitMs = confirmWaitMsOverride ?: CONFIRM_WAIT_MS
        val pollMs = (pollIntervalMsOverride ?: POLL_INTERVAL_MS).coerceAtLeast(10L)
        val deadline = System.currentTimeMillis() + waitMs

        val activationClaim = WakeConfirmOccurrenceStore.tryClaimLegacyPromptActivation(
            context = context,
            alarmId = alarmId,
            scheduledAt = scheduledAt,
            refireCount = refireCount,
            workerOrBroadcastStepToken = stepToken,
            incomingFireId = fireId,
            deadlineMillis = deadline
        )
        if (activationClaim is WakeConfirmOccurrenceStore.LegacyPromptActivationClaimResult.Rejected) {
            if (activationClaim.isDuplicate) {
                return Result.success()
            }
            recordIncident(
                alarmId = alarmId,
                fireId = fireId,
                scheduledAt = scheduledAt,
                status = AlarmIncidentEvent.STATUS_SKIPPED,
                reasonCode = "WAKE_CONFIRM_UNAUTHORIZED"
            )
            return Result.success()
        }

        verifyOwnerWorkIdentity(alarmId, scheduledAt, isOneShot)?.let { rejectReason ->
            recordIncident(
                alarmId = alarmId,
                fireId = fireId,
                scheduledAt = scheduledAt,
                status = AlarmIncidentEvent.STATUS_SKIPPED,
                reasonCode = rejectReason
            )
            return Result.success()
        }

        ensureChannel()
        recordIncident(
            alarmId = alarmId,
            fireId = fireId,
            scheduledAt = scheduledAt,
            status = AlarmIncidentEvent.STATUS_REQUESTED,
            reasonCode = "WAKE_CONFIRM_PROMPT_REQUESTED"
        )
        // One deadline, shared with the screen. Without it the countdown
        // restarted whenever the activity happened to open, so a user who
        // tapped the notification 40 seconds in was told they had a full minute
        // while the alarm was 20 seconds from re-firing.
        val promptPosted = postPrompt(
            alarmId = alarmId,
            label = alarm.label,
            hideLabel = preferencesManager.getCurrentSettings().hideAlarmLabelsOnPublicSurfaces,
            fireId = fireId,
            scheduledAt = scheduledAt,
            refireCount = refireCount,
            deadlineMillis = deadline
        )
        recordIncident(
            alarmId = alarmId,
            fireId = fireId,
            scheduledAt = scheduledAt,
            status = if (promptPosted) AlarmIncidentEvent.STATUS_SUCCEEDED else AlarmIncidentEvent.STATUS_FAILED,
            reasonCode = if (promptPosted) "WAKE_CONFIRM_PROMPT_POSTED" else "WAKE_CONFIRM_PROMPT_NO_NOTIFICATION_MANAGER"
        )

        // Poll for confirmation up to the shared deadline.
        while (System.currentTimeMillis() < deadline) {
            if (isStopped) {
                cancelPrompt(alarmId, scheduledAt, wasLegacyMissingScheduledAt)
                recordIncident(
                    alarmId = alarmId,
                    fireId = fireId,
                    scheduledAt = scheduledAt,
                    status = AlarmIncidentEvent.STATUS_FAILED,
                    reasonCode = "WAKE_CONFIRM_WORKER_CANCELLED"
                )
                return Result.failure()
            }
            when (
                WakeConfirmOccurrenceStore.checkAndMigrateConfirmation(
                    context = context,
                    alarmId = alarmId,
                    scheduledAt = scheduledAt,
                    roomDismissChecker = roomDismissChecker
                )
            ) {
                is WakeConfirmOccurrenceStore.ConfirmationStatus.Confirmed -> {
                    cancelPrompt(alarmId, scheduledAt, wasLegacyMissingScheduledAt)
                    recordIncident(
                        alarmId = alarmId,
                        fireId = fireId,
                        scheduledAt = scheduledAt,
                        status = AlarmIncidentEvent.STATUS_SUCCEEDED,
                        reasonCode = "WAKE_CONFIRM_CONFIRMED"
                    )
                    return Result.success()
                }
                is WakeConfirmOccurrenceStore.ConfirmationStatus.StorageUnverifiable -> {
                    cancelPrompt(alarmId, scheduledAt, wasLegacyMissingScheduledAt)
                    recordIncident(
                        alarmId = alarmId,
                        fireId = fireId,
                        scheduledAt = scheduledAt,
                        status = AlarmIncidentEvent.STATUS_FAILED,
                        reasonCode = "WAKE_CONFIRM_STORAGE_UNVERIFIABLE"
                    )
                    return Result.failure()
                }
                is WakeConfirmOccurrenceStore.ConfirmationStatus.Unconfirmed -> Unit
            }

            val latestRec = WakeConfirmOccurrenceStore.findRecord(context, alarmId, scheduledAt)
            if (latestRec?.cancelled == true) {
                cancelPrompt(alarmId, scheduledAt, wasLegacyMissingScheduledAt)
                recordIncident(
                    alarmId = alarmId,
                    fireId = fireId,
                    scheduledAt = scheduledAt,
                    status = AlarmIncidentEvent.STATUS_SKIPPED,
                    reasonCode = "WAKE_CONFIRM_CANCELLED_BY_OCCURRENCE_STATE"
                )
                return Result.success()
            }
            if (latestRec != null && latestRec.timeoutClaimedRefireCount >= refireCount + 1) {
                return Result.success()
            }

            delay(pollMs)
        }

        // Final confirmation check right on the deadline before timing out
        when (
            WakeConfirmOccurrenceStore.checkAndMigrateConfirmation(
                context = context,
                alarmId = alarmId,
                scheduledAt = scheduledAt,
                roomDismissChecker = roomDismissChecker
            )
        ) {
            is WakeConfirmOccurrenceStore.ConfirmationStatus.Confirmed -> {
                cancelPrompt(alarmId, scheduledAt, wasLegacyMissingScheduledAt)
                recordIncident(
                    alarmId = alarmId,
                    fireId = fireId,
                    scheduledAt = scheduledAt,
                    status = AlarmIncidentEvent.STATUS_SUCCEEDED,
                    reasonCode = "WAKE_CONFIRM_CONFIRMED"
                )
                return Result.success()
            }
            is WakeConfirmOccurrenceStore.ConfirmationStatus.StorageUnverifiable -> {
                cancelPrompt(alarmId, scheduledAt, wasLegacyMissingScheduledAt)
                recordIncident(
                    alarmId = alarmId,
                    fireId = fireId,
                    scheduledAt = scheduledAt,
                    status = AlarmIncidentEvent.STATUS_FAILED,
                    reasonCode = "WAKE_CONFIRM_STORAGE_UNVERIFIABLE"
                )
                return Result.failure()
            }
            is WakeConfirmOccurrenceStore.ConfirmationStatus.Unconfirmed -> Unit
        }

        val timeoutClaim = WakeConfirmOccurrenceStore.tryClaimLegacyPromptTimeout(
            context = context,
            alarmId = alarmId,
            scheduledAt = scheduledAt,
            refireCount = refireCount,
            broadcastStepToken = stepToken,
            incomingFireId = fireId,
            nowMillis = System.currentTimeMillis().coerceAtLeast(deadline)
        )
        if (timeoutClaim is WakeConfirmOccurrenceStore.LegacyPromptTimeoutClaimResult.Rejected) {
            if (!timeoutClaim.isDuplicate) {
                cancelPrompt(alarmId, scheduledAt, wasLegacyMissingScheduledAt)
            }
            return Result.success()
        }

        // No confirmation in time: clear the prompt and re-fire the alarm
        // unless the repeat cap has been reached.
        cancelPrompt(alarmId, scheduledAt, wasLegacyMissingScheduledAt)
        recordIncident(
            alarmId = alarmId,
            fireId = fireId,
            scheduledAt = scheduledAt,
            status = AlarmIncidentEvent.STATUS_FAILED,
            reasonCode = "WAKE_CONFIRM_TIMED_OUT"
        )

        if (refireCount >= MAX_REFIRES) {
            recordIncident(
                alarmId = alarmId,
                fireId = fireId,
                scheduledAt = scheduledAt,
                status = AlarmIncidentEvent.STATUS_SKIPPED,
                reasonCode = "WAKE_CONFIRM_REFIRE_CAP_REACHED"
            )
            return Result.success()
        }

        val latestAlarmBeforeRefire = try {
            alarmRepository.getById(alarmId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val nextAttempt = WakeConfirmOccurrenceStore.recordPreConsumeRefireFailureAttempt(
                context = context,
                alarmId = alarmId,
                scheduledAt = scheduledAt,
                workerStepToken = stepToken,
                maxAttempts = MAX_REFIRE_SCHEDULE_RETRIES,
                reasonCode = "WAKE_CONFIRM_REFIRE_TRANSIENT_DB_ERROR"
            )
            val exhausted = nextAttempt !in 1 until MAX_REFIRE_SCHEDULE_RETRIES
            recordIncident(
                alarmId = alarmId,
                fireId = fireId,
                scheduledAt = scheduledAt,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = if (exhausted) {
                    "WAKE_CONFIRM_REFIRE_RETRY_EXHAUSTED"
                } else {
                    "WAKE_CONFIRM_REFIRE_TRANSIENT_DB_ERROR_${e.javaClass.simpleName}"
                }
            )
            return if (exhausted) Result.failure() else Result.retry()
        }
        val stillEligible = latestAlarmBeforeRefire != null &&
            (latestAlarmBeforeRefire.isEnabled || !latestAlarmBeforeRefire.isRecurringSchedule)
        if (!stillEligible) {
            val reason = if (latestAlarmBeforeRefire == null) {
                "WAKE_CONFIRM_ALARM_ROW_MISSING"
            } else {
                "WAKE_CONFIRM_ALARM_DISABLED"
            }
            WakeConfirmOccurrenceStore.cancelOccurrenceWithReason(
                context = context,
                alarmId = alarmId,
                scheduledAt = scheduledAt,
                reasonCode = reason
            )
            recordIncident(
                alarmId = alarmId,
                fireId = fireId,
                scheduledAt = scheduledAt,
                status = AlarmIncidentEvent.STATUS_SKIPPED,
                reasonCode = reason
            )
            return Result.success()
        }

        val epochBeforeConsumeResult = WakeConfirmOccurrenceStore.readRestoreEpoch(alarmRepository.database)
        if (epochBeforeConsumeResult is WakeConfirmOccurrenceStore.RestoreEpochReadResult.ReadError) {
            val nextAttempt = WakeConfirmOccurrenceStore.recordPreConsumeRefireFailureAttempt(
                context = context,
                alarmId = alarmId,
                scheduledAt = scheduledAt,
                workerStepToken = stepToken,
                maxAttempts = MAX_REFIRE_SCHEDULE_RETRIES,
                reasonCode = "WAKE_CONFIRM_REFIRE_TRANSIENT_EPOCH_READ_ERROR"
            )
            val exhausted = nextAttempt !in 1 until MAX_REFIRE_SCHEDULE_RETRIES
            recordIncident(
                alarmId = alarmId,
                fireId = fireId,
                scheduledAt = scheduledAt,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = if (exhausted) {
                    "WAKE_CONFIRM_REFIRE_RETRY_EXHAUSTED"
                } else {
                    "WAKE_CONFIRM_REFIRE_TRANSIENT_EPOCH_READ_ERROR"
                }
            )
            return if (exhausted) Result.failure() else Result.retry()
        }
        val dbEpochBeforeConsume = (epochBeforeConsumeResult as? WakeConfirmOccurrenceStore.RestoreEpochReadResult.Present)?.epoch ?: 0L
        val alarmGenerationBeforeConsume = latestAlarmBeforeRefire!!.generation.takeIf { !latestAlarmBeforeRefire.isQuickAlarm && it > 0 } ?: 0

        if (!AlarmScheduler.canScheduleExactAlarms(context)) {
            recordIncident(
                alarmId = alarmId,
                fireId = fireId,
                scheduledAt = scheduledAt,
                type = AlarmIncidentEvent.TYPE_SCHEDULE,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "WAKE_CONFIRM_REFIRE_EXACT_ALARM_PERMISSION_DENIED"
            )
            return Result.failure()
        }

        val consumeResult = WakeConfirmOccurrenceStore.consumeRefireStep(
            context = context,
            alarmId = alarmId,
            scheduledAt = scheduledAt,
            currentRefireCount = refireCount,
            workerStepToken = stepToken,
            expectedGeneration = alarmGenerationBeforeConsume,
            restoreEpoch = dbEpochBeforeConsume
        )
        if (consumeResult !is WakeConfirmOccurrenceStore.RefireConsumeResult.Consumed) {
            recordIncident(
                alarmId = alarmId,
                fireId = fireId,
                scheduledAt = scheduledAt,
                status = AlarmIncidentEvent.STATUS_SKIPPED,
                reasonCode = "WAKE_CONFIRM_REFIRE_STEP_REJECTED"
            )
            return Result.success()
        }
        val nextRefire = consumeResult.nextRefireCount

        return scheduleLegacyWakeCheckRefireExactAlarmAndFinalize(
            alarm = latestAlarmBeforeRefire,
            scheduledAt = scheduledAt,
            fireId = consumeResult.record.fireId.ifBlank { fireId },
            nextRefire = nextRefire,
            recordedLineage = consumeResult.record
        )
    }

    private suspend fun verifyOwnerWorkIdentity(
        alarmId: Long,
        scheduledAt: Long,
        isOneShot: Boolean
    ): String? {
        val hasAnyOwnerField = !inputData.getString(com.sysadmindoc.alarmclock.domain.OwnerWorkIdentity.KEY_OWNER_WORK).isNullOrBlank() ||
            !inputData.getString(com.sysadmindoc.alarmclock.domain.OwnerWorkIdentity.KEY_OWNER_INSTANCE_TOKEN).isNullOrBlank() ||
            inputData.getLong(com.sysadmindoc.alarmclock.domain.OwnerWorkIdentity.KEY_OWNER_SCHEDULE_REVISION, 0L) > 0L ||
            inputData.getLong(com.sysadmindoc.alarmclock.domain.OwnerWorkIdentity.KEY_OWNER_RESTORE_EPOCH, 0L) > 0L
        if (!routeAuthority.isOwnerRouteActive()) {
            return if (hasAnyOwnerField) "WAKE_CONFIRM_OWNER_WORK_ON_LEGACY_ROUTE" else null
        }
        val identity = com.sysadmindoc.alarmclock.domain.OwnerWorkIdentity.fromInputData(
            data = inputData,
            expectedWorkType = com.sysadmindoc.alarmclock.domain.SupportingWorkType.WAKE_CONFIRM,
            alarmIdKey = KEY_ALARM_ID
        ) ?: return "WAKE_CONFIRM_OWNER_IDENTITY_INVALID"
        if (identity.alarmId != alarmId) {
            return "WAKE_CONFIRM_OWNER_IDENTITY_MISMATCH"
        }
        val rec = WakeConfirmOccurrenceStore.findRecord(context, alarmId, scheduledAt)
        if (rec != null && (rec.cancelled || rec.confirmed || rec.ownerWorkName != identity.ownerUniqueName())) {
            return "WAKE_CONFIRM_OWNER_LINEAGE_MISMATCH"
        }
        val (authority, metaEpoch) = try {
            alarmRepository.getAuthorityByAlarmId(alarmId) to
                alarmRepository.database.scheduleAuthorityDao().getMetaById(1)?.restoreEpoch
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            return "WAKE_CONFIRM_OWNER_DB_READ_FAILED"
        }
        return if (identity.matchesWakeConfirm(authority, metaEpoch, isOneShot, scheduledAt)) {
            null
        } else {
            "WAKE_CONFIRM_OWNER_IDENTITY_STALE"
        }
    }

    private suspend fun scheduleLegacyWakeCheckRefireExactAlarmAndFinalize(
        alarm: com.sysadmindoc.alarmclock.data.model.Alarm,
        scheduledAt: Long,
        fireId: String,
        nextRefire: Int,
        recordedLineage: WakeConfirmOccurrenceStore.Record? = null
    ): Result {
        val alarmId = alarm.id
        verifyOwnerWorkIdentity(alarmId, scheduledAt, !alarm.isRecurringSchedule)?.let { rejectReason ->
            recordIncident(
                alarmId = alarmId,
                fireId = fireId,
                scheduledAt = scheduledAt,
                status = AlarmIncidentEvent.STATUS_SKIPPED,
                reasonCode = rejectReason
            )
            return Result.success()
        }
        if (isStopped) {
            val nextAttempt = WakeConfirmOccurrenceStore.recordLegacyRefireOsScheduleFailureAttempt(
                context = context,
                alarmId = alarmId,
                scheduledAt = scheduledAt,
                refireCount = nextRefire,
                permanent = false,
                maxAttempts = MAX_REFIRE_SCHEDULE_RETRIES,
                reasonCode = "WAKE_CONFIRM_REFIRE_WORKER_STOPPED_BEFORE_OS_SCHEDULE"
            )
            val exhausted = nextAttempt !in 1 until MAX_REFIRE_SCHEDULE_RETRIES
            recordIncident(
                alarmId = alarmId,
                fireId = fireId,
                scheduledAt = scheduledAt,
                type = AlarmIncidentEvent.TYPE_SCHEDULE,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = if (exhausted) {
                    "WAKE_CONFIRM_REFIRE_RETRY_EXHAUSTED"
                } else {
                    "WAKE_CONFIRM_REFIRE_WORKER_STOPPED_BEFORE_OS_SCHEDULE"
                }
            )
            return if (exhausted) Result.failure() else Result.retry()
        }
        if (!AlarmScheduler.canScheduleExactAlarms(context)) {
            WakeConfirmOccurrenceStore.recordLegacyRefireOsScheduleFailureAttempt(
                context = context,
                alarmId = alarmId,
                scheduledAt = scheduledAt,
                refireCount = nextRefire,
                permanent = true,
                maxAttempts = MAX_REFIRE_SCHEDULE_RETRIES,
                reasonCode = "WAKE_CONFIRM_REFIRE_EXACT_ALARM_PERMISSION_DENIED"
            )
            recordIncident(
                alarmId = alarmId,
                fireId = fireId,
                scheduledAt = scheduledAt,
                type = AlarmIncidentEvent.TYPE_SCHEDULE,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "WAKE_CONFIRM_REFIRE_EXACT_ALARM_PERMISSION_DENIED"
            )
            return Result.failure()
        }

        val epochResult = WakeConfirmOccurrenceStore.readRestoreEpoch(alarmRepository.database)
        if (epochResult is WakeConfirmOccurrenceStore.RestoreEpochReadResult.ReadError) {
            val nextAttempt = WakeConfirmOccurrenceStore.recordLegacyRefireOsScheduleFailureAttempt(
                context = context,
                alarmId = alarmId,
                scheduledAt = scheduledAt,
                refireCount = nextRefire,
                permanent = false,
                maxAttempts = MAX_REFIRE_SCHEDULE_RETRIES,
                reasonCode = "WAKE_CONFIRM_REFIRE_TRANSIENT_EPOCH_READ_ERROR"
            )
            val exhausted = nextAttempt !in 1 until MAX_REFIRE_SCHEDULE_RETRIES
            recordIncident(
                alarmId = alarmId,
                fireId = fireId,
                scheduledAt = scheduledAt,
                type = AlarmIncidentEvent.TYPE_SCHEDULE,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = if (exhausted) {
                    "WAKE_CONFIRM_REFIRE_RETRY_EXHAUSTED"
                } else {
                    "WAKE_CONFIRM_REFIRE_TRANSIENT_EPOCH_READ_ERROR"
                }
            )
            return if (exhausted) Result.failure() else Result.retry()
        }
        val dbEpoch = (epochResult as? WakeConfirmOccurrenceStore.RestoreEpochReadResult.Present)?.epoch ?: 0L

        val rec = recordedLineage ?: WakeConfirmOccurrenceStore.findRecord(context, alarmId, scheduledAt)
        val staleGeneration = rec != null && !alarm.isQuickAlarm && (
            (rec.expectedGeneration > 0 && alarm.generation != rec.expectedGeneration) ||
                (rec.expectedGeneration == 0 && alarm.generation > 0)
            )
        val staleEpoch = rec != null && rec.restoreEpoch >= 0L && rec.restoreEpoch != dbEpoch
        if (staleGeneration || staleEpoch) {
            val staleReason = if (staleEpoch) {
                "WAKE_CONFIRM_REFIRE_CANCELLED_STALE_RESTORE_EPOCH"
            } else {
                "WAKE_CONFIRM_REFIRE_CANCELLED_STALE_GENERATION"
            }
            WakeConfirmOccurrenceStore.recordLegacyRefireOsScheduleFailureAttempt(
                context = context,
                alarmId = alarmId,
                scheduledAt = scheduledAt,
                refireCount = nextRefire,
                permanent = true,
                maxAttempts = MAX_REFIRE_SCHEDULE_RETRIES,
                reasonCode = staleReason
            )
            recordIncident(
                alarmId = alarmId,
                fireId = fireId,
                scheduledAt = scheduledAt,
                type = AlarmIncidentEvent.TYPE_SCHEDULE,
                status = AlarmIncidentEvent.STATUS_SKIPPED,
                reasonCode = staleReason
            )
            return Result.failure()
        }

        val showAlarmClockIcon = preferencesManager.getCurrentSettings().showAlarmClockIcon
        val restoreEpoch = if (rec != null && rec.restoreEpoch >= 0L) rec.restoreEpoch else dbEpoch
        val expectedGeneration = if (rec != null && rec.expectedGeneration >= 0) {
            rec.expectedGeneration
        } else {
            alarm.generation.takeIf { !alarm.isQuickAlarm && it > 0 } ?: 0
        }
        val effectiveFireId = rec?.fireId?.takeIf { it.isNotBlank() } ?: fireId

        return try {
            val scheduled = AlarmScheduler.scheduleLegacyWakeCheckRefireExactAlarm(
                context = context,
                alarmId = alarmId,
                scheduledAt = scheduledAt,
                fireId = effectiveFireId,
                refireCount = nextRefire,
                triggerAtMs = System.currentTimeMillis(),
                showAlarmClockIcon = showAlarmClockIcon,
                expectedGeneration = expectedGeneration,
                restoreEpoch = restoreEpoch
            )
            if (!scheduled) {
                WakeConfirmOccurrenceStore.recordLegacyRefireOsScheduleFailureAttempt(
                    context = context,
                    alarmId = alarmId,
                    scheduledAt = scheduledAt,
                    refireCount = nextRefire,
                    permanent = true,
                    maxAttempts = MAX_REFIRE_SCHEDULE_RETRIES,
                    reasonCode = "WAKE_CONFIRM_REFIRE_EXACT_ALARM_UNAVAILABLE"
                )
                recordIncident(
                    alarmId = alarmId,
                    fireId = effectiveFireId,
                    scheduledAt = scheduledAt,
                    type = AlarmIncidentEvent.TYPE_SCHEDULE,
                    status = AlarmIncidentEvent.STATUS_FAILED,
                    reasonCode = "WAKE_CONFIRM_REFIRE_EXACT_ALARM_UNAVAILABLE"
                )
                return Result.failure()
            }
            WakeConfirmOccurrenceStore.markLegacyRefireOsScheduled(
                context = context,
                alarmId = alarmId,
                scheduledAt = scheduledAt,
                refireCount = nextRefire
            )
            recordIncident(
                alarmId = alarmId,
                fireId = effectiveFireId,
                scheduledAt = scheduledAt,
                type = AlarmIncidentEvent.TYPE_SCHEDULE,
                status = AlarmIncidentEvent.STATUS_SUCCEEDED,
                reasonCode = if (showAlarmClockIcon) {
                    "WAKE_CHECK_REFIRE_SET_ALARM_CLOCK"
                } else {
                    "WAKE_CHECK_REFIRE_SET_EXACT_ALLOW_WHILE_IDLE"
                }
            )
            Result.success()
        } catch (se: SecurityException) {
            WakeConfirmOccurrenceStore.recordLegacyRefireOsScheduleFailureAttempt(
                context = context,
                alarmId = alarmId,
                scheduledAt = scheduledAt,
                refireCount = nextRefire,
                permanent = true,
                maxAttempts = MAX_REFIRE_SCHEDULE_RETRIES,
                reasonCode = "WAKE_CONFIRM_REFIRE_OS_SECURITY_EXCEPTION"
            )
            recordIncident(
                alarmId = alarmId,
                fireId = effectiveFireId,
                scheduledAt = scheduledAt,
                type = AlarmIncidentEvent.TYPE_SCHEDULE,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "WAKE_CONFIRM_REFIRE_OS_SECURITY_EXCEPTION"
            )
            Result.failure()
        } catch (e: Exception) {
            val nextAttempt = WakeConfirmOccurrenceStore.recordLegacyRefireOsScheduleFailureAttempt(
                context = context,
                alarmId = alarmId,
                scheduledAt = scheduledAt,
                refireCount = nextRefire,
                permanent = false,
                maxAttempts = MAX_REFIRE_SCHEDULE_RETRIES,
                reasonCode = "WAKE_CONFIRM_REFIRE_OS_SCHEDULE_FAILED_${e.javaClass.simpleName}"
            )
            val exhausted = nextAttempt !in 1 until MAX_REFIRE_SCHEDULE_RETRIES
            recordIncident(
                alarmId = alarmId,
                fireId = effectiveFireId,
                scheduledAt = scheduledAt,
                type = AlarmIncidentEvent.TYPE_SCHEDULE,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = if (exhausted) {
                    "WAKE_CONFIRM_REFIRE_RETRY_EXHAUSTED"
                } else {
                    "WAKE_CONFIRM_REFIRE_OS_SCHEDULE_FAILED_${e.javaClass.simpleName}"
                }
            )
            if (exhausted) Result.failure() else Result.retry()
        }
    }

    private fun ensureChannel() = ensureChannel(context)

    private fun postPrompt(
        alarmId: Long,
        label: String,
        hideLabel: Boolean,
        fireId: String,
        scheduledAt: Long,
        refireCount: Int,
        deadlineMillis: Long
    ): Boolean = postPrompt(
        context = context,
        alarmId = alarmId,
        label = label,
        hideLabel = hideLabel,
        fireId = fireId,
        scheduledAt = scheduledAt,
        refireCount = refireCount,
        deadlineMillis = deadlineMillis
    )

    private fun resolveCanonicalClockAndBoot(): Triple<Long, Long, Long> {
        testClockAndBootProvider?.invoke()?.let { return it }
        val wall = System.currentTimeMillis()
        val elapsed = SystemClock.elapsedRealtime()
        val bootCount = runCatching {
            Settings.Global.getLong(context.contentResolver, Settings.Global.BOOT_COUNT, -1L)
        }.getOrDefault(-1L)
        return Triple(wall, elapsed, bootCount)
    }

    private suspend fun executeCanonicalWakeCheckWork(
        activeBridge: AlarmSessionRuntimeBridge,
        sessionId: String,
        phase: String,
        expectedVersion: Long
    ): Result {
        if (sessionId.isBlank() || expectedVersion <= 0L) {
            return Result.success()
        }
        val (nowWallMs, elapsedMs, bootCount) = resolveCanonicalClockAndBoot()
        if (nowWallMs <= 0L || elapsedMs < 0L || bootCount <= 0L) {
            return Result.retry()
        }

        // Let election reconcile 5h absolute timeout / clock anomalies before phase transition.
        val preElection = activeBridge.electForegroundOwner(
            nowWallClockMs = nowWallMs,
            elapsedRealtimeMs = elapsedMs,
            bootCount = bootCount
        )
        if (preElection is LifoForegroundElectionResult.BlockedByUnknownOrQuarantine) {
            val isTransientConflict = preElection.reason.startsWith("STALE_ELECTION_") ||
                preElection.reason == "EXPIRED_SESSION_TERMINATION_CONFLICT" ||
                preElection.reason == "POST_RECONCILE_WATERMARK_ABA_DRIFT" ||
                preElection.reason == "POST_RECONCILE_FG_CHANGED"
            if (isTransientConflict) {
                return Result.retry()
            }
            cancelCanonicalPrompt(context, sessionId, expectedVersion)
            return Result.success()
        }

        val currentSession = activeBridge.getSessionById(sessionId) ?: run {
            cancelCanonicalPrompt(context, sessionId, expectedVersion)
            return Result.success()
        }
        if (currentSession.sessionState == AlarmSessionState.COMPLETED.name) {
            cancelCanonicalPrompt(context, sessionId, expectedVersion)
            return Result.success()
        }

        when (phase) {
            PHASE_ACTIVATE -> {
                val isPostActivateRecovery =
                    currentSession.sessionState == AlarmSessionState.WAKE_CHECK_ACTIVE.name &&
                        currentSession.sessionVersion == expectedVersion + 1L
                val activeSession = if (isPostActivateRecovery) {
                    // F58: ACTIVATE already committed; recover timeout/prompt strictly from persisted state
                    // without re-calling onActivateWakeCheck or resetting wakeCheckDeadlineEpochMs.
                    currentSession
                } else {
                    if (currentSession.sessionVersion != expectedVersion ||
                        currentSession.sessionState != AlarmSessionState.WAKE_CHECK_WAITING.name
                    ) {
                        return Result.success()
                    }
                    if (currentSession.refireEpochMs <= 0L) {
                        recordIncident(
                            alarmId = currentSession.alarmId,
                            fireId = currentSession.fireId,
                            scheduledAt = currentSession.canonicalBaseTriggerMs,
                            status = AlarmIncidentEvent.STATUS_FAILED,
                            reasonCode = "WAKE_CHECK_MISSING_WAIT_DEADLINE"
                        )
                        return Result.failure()
                    }
                    // F58: Early wakeup while still WAKE_CHECK_WAITING — do not activate early;
                    // re-enqueue for remaining duration against durable refireEpochMs.
                    if (nowWallMs < currentSession.refireEpochMs) {
                        return when (
                            val reEnqueue = enqueueCanonicalWakeCheckWait(
                                context = context.applicationContext,
                                session = currentSession,
                                nowWallMs = nowWallMs
                            )
                        ) {
                            is CanonicalEnqueueOutcome.Enqueued,
                            is CanonicalEnqueueOutcome.RecoveryRegistered -> Result.success()
                            is CanonicalEnqueueOutcome.Failed -> {
                                recordIncident(
                                    alarmId = currentSession.alarmId,
                                    fireId = currentSession.fireId,
                                    scheduledAt = currentSession.canonicalBaseTriggerMs,
                                    status = AlarmIncidentEvent.STATUS_FAILED,
                                    reasonCode = "WAKE_CHECK_WAIT_REENQUEUE_FAILED_${reEnqueue.reason}"
                                )
                                if (reEnqueue.isTransient) Result.retry() else Result.failure()
                            }
                            is CanonicalEnqueueOutcome.Blocked -> {
                                recordIncident(
                                    alarmId = currentSession.alarmId,
                                    fireId = currentSession.fireId,
                                    scheduledAt = currentSession.canonicalBaseTriggerMs,
                                    status = AlarmIncidentEvent.STATUS_FAILED,
                                    reasonCode = "WAKE_CHECK_WAIT_REENQUEUE_BLOCKED_${reEnqueue.reason}"
                                )
                                Result.failure()
                            }
                        }
                    }
                    val activateOutcome = activeBridge.onActivateWakeCheck(
                        BridgeTerminalRequest(
                            sessionId = currentSession.sessionId,
                            expectedVersion = currentSession.sessionVersion,
                            expectedState = currentSession.sessionState,
                            expectedAdmissionKey = currentSession.admissionKey,
                            expectedGeneration = currentSession.generation,
                            expectedRevision = currentSession.revision,
                            nowWallClockMs = nowWallMs,
                            elapsedRealtimeMs = elapsedMs,
                            bootCount = bootCount
                        )
                    )
                    when (activateOutcome) {
                        is SessionBridgeOutcome.CanonicalResult -> when (val tOutcome = activateOutcome.outcome) {
                            is SessionTransitionOutcome.Success -> tOutcome.session
                            is SessionTransitionOutcome.RepositoryWriteFailed -> return Result.retry()
                            else -> return Result.success()
                        }
                        is SessionBridgeOutcome.FailClosedRejected -> return Result.retry()
                        else -> return Result.success()
                    }
                }

                if (activeSession.wakeCheckDeadlineEpochMs <= 0L) {
                    recordIncident(
                        alarmId = activeSession.alarmId,
                        fireId = activeSession.fireId,
                        scheduledAt = activeSession.canonicalBaseTriggerMs,
                        status = AlarmIncidentEvent.STATUS_FAILED,
                        reasonCode = "WAKE_CHECK_MISSING_DURABLE_DEADLINE"
                    )
                    return Result.failure()
                }
                val timeoutEnqueueOutcome = enqueueCanonicalWakeCheckTimeout(
                    context = context.applicationContext,
                    session = activeSession,
                    nowWallMs = nowWallMs
                )
                if (timeoutEnqueueOutcome is CanonicalEnqueueOutcome.Failed) {
                    recordIncident(
                        alarmId = activeSession.alarmId,
                        fireId = activeSession.fireId,
                        scheduledAt = activeSession.canonicalBaseTriggerMs,
                        status = AlarmIncidentEvent.STATUS_FAILED,
                        reasonCode = "WAKE_CHECK_TIMEOUT_ENQUEUE_FAILED_${timeoutEnqueueOutcome.reason}"
                    )
                    return if (timeoutEnqueueOutcome.isTransient) Result.retry() else Result.failure()
                }

                val postElection = activeBridge.electForegroundOwner(
                    nowWallClockMs = nowWallMs,
                    elapsedRealtimeMs = elapsedMs,
                    bootCount = bootCount
                )
                if (postElection is LifoForegroundElectionResult.ForegroundOwner &&
                    postElection.session.sessionId == activeSession.sessionId &&
                    postElection.session.sessionVersion == activeSession.sessionVersion &&
                    postElection.session.sessionState == AlarmSessionState.WAKE_CHECK_ACTIVE.name
                ) {
                    val fgSession = postElection.session
                    val alarm = alarmRepository.getById(fgSession.alarmId)?.sanitized()
                    val hideLabel = preferencesManager.getCurrentSettings().hideAlarmLabelsOnPublicSurfaces
                    // F61: Re-verify FG owner, cycle, and lease immediately before publishing/posting prompt.
                    val latestSession = activeBridge.getSessionById(fgSession.sessionId)
                    val stillAuthorized = latestSession != null &&
                        latestSession.sessionVersion == fgSession.sessionVersion &&
                        latestSession.sessionState == AlarmSessionState.WAKE_CHECK_ACTIVE.name &&
                        activeBridge.verifyCanonicalForegroundOwnerStillCurrent(
                            expectedSessionId = fgSession.sessionId,
                            expectedLease = postElection.ownerLease,
                            allowWakeCheckActiveForeground = true
                        )
                    if (stillAuthorized) {
                        AlarmService.clearUiSuppressionForNewStart(
                            AlarmGeneration(
                                fgSession.alarmId,
                                fgSession.canonicalBaseTriggerMs,
                                fgSession.fireId
                            )
                        )
                        AlarmService.publishExternalCanonicalEnvelope(fgSession, postElection.ownerLease)
                        ensureChannel()
                        val preNotifyStillAuthorized = activeBridge.verifyCanonicalForegroundOwnerStillCurrent(
                            expectedSessionId = fgSession.sessionId,
                            expectedLease = postElection.ownerLease,
                            allowWakeCheckActiveForeground = true
                        )
                        if (preNotifyStillAuthorized) {
                            postCanonicalPrompt(
                                session = fgSession,
                                label = alarm?.label.orEmpty(),
                                hideLabel = hideLabel
                            )
                        } else {
                            cancelCanonicalPrompt(context, fgSession.sessionId, fgSession.sessionVersion)
                            AlarmService.clearExternalCanonicalEnvelopeIfMatching(fgSession.sessionId)
                        }
                    }
                }
                return Result.success()
            }

            PHASE_TIMEOUT -> {
                val isPostTimeoutRecovery =
                    currentSession.sessionState == AlarmSessionState.FIRING.name &&
                        currentSession.sessionVersion == expectedVersion + 1L
                if (!isPostTimeoutRecovery) {
                    if (currentSession.sessionVersion != expectedVersion ||
                        currentSession.sessionState != AlarmSessionState.WAKE_CHECK_ACTIVE.name
                    ) {
                        cancelCanonicalPrompt(context, sessionId, expectedVersion)
                        return Result.success()
                    }
                    if (currentSession.wakeCheckDeadlineEpochMs <= 0L) {
                        recordIncident(
                            alarmId = currentSession.alarmId,
                            fireId = currentSession.fireId,
                            scheduledAt = currentSession.canonicalBaseTriggerMs,
                            status = AlarmIncidentEvent.STATUS_FAILED,
                            reasonCode = "WAKE_CHECK_MISSING_DURABLE_DEADLINE"
                        )
                        return Result.failure()
                    }
                    val hasValidMonotonicDeadline = currentSession.wakeCheckDeadlineElapsedMs > 0L &&
                        currentSession.wakeCheckBootCount > 0L &&
                        bootCount == currentSession.wakeCheckBootCount &&
                        elapsedMs >= 0L
                    val isEarly = if (hasValidMonotonicDeadline) {
                        elapsedMs < currentSession.wakeCheckDeadlineElapsedMs
                    } else {
                        nowWallMs < currentSession.wakeCheckDeadlineEpochMs
                    }
                    // F58: Early timeout callback — preserve the prompt and re-enqueue for remaining time!
                    if (isEarly) {
                        val remainingDelayMs = if (hasValidMonotonicDeadline) {
                            (currentSession.wakeCheckDeadlineElapsedMs - elapsedMs).coerceAtLeast(0L)
                        } else {
                            (currentSession.wakeCheckDeadlineEpochMs - nowWallMs).coerceAtLeast(0L)
                        }
                        return when (
                            val reEnqueue = enqueueCanonicalWakeCheckTimeout(
                                context = context.applicationContext,
                                session = currentSession,
                                nowWallMs = nowWallMs,
                                remainingDelayMs = remainingDelayMs
                            )
                        ) {
                            is CanonicalEnqueueOutcome.Enqueued,
                            is CanonicalEnqueueOutcome.RecoveryRegistered -> Result.success()
                            is CanonicalEnqueueOutcome.Failed -> {
                                recordIncident(
                                    alarmId = currentSession.alarmId,
                                    fireId = currentSession.fireId,
                                    scheduledAt = currentSession.canonicalBaseTriggerMs,
                                    status = AlarmIncidentEvent.STATUS_FAILED,
                                    reasonCode = "WAKE_CHECK_TIMEOUT_REENQUEUE_FAILED_${reEnqueue.reason}"
                                )
                                if (reEnqueue.isTransient) Result.retry() else Result.failure()
                            }
                            is CanonicalEnqueueOutcome.Blocked -> {
                                recordIncident(
                                    alarmId = currentSession.alarmId,
                                    fireId = currentSession.fireId,
                                    scheduledAt = currentSession.canonicalBaseTriggerMs,
                                    status = AlarmIncidentEvent.STATUS_FAILED,
                                    reasonCode = "WAKE_CHECK_TIMEOUT_REENQUEUE_BLOCKED_${reEnqueue.reason}"
                                )
                                Result.failure()
                            }
                        }
                    }
                }
                if (!AlarmScheduler.canScheduleExactAlarms(context)) {
                    cancelCanonicalPrompt(context, sessionId, expectedVersion)
                    AlarmService.clearExternalCanonicalEnvelopeIfMatching(currentSession.sessionId)
                    terminateWakeCheckRefireFailure(
                        activeBridge = activeBridge,
                        session = currentSession,
                        reason = "WAKE_CHECK_REFIRE_EXACT_ALARM_PERMISSION_DENIED",
                        nowWallMs = nowWallMs,
                        elapsedMs = elapsedMs,
                        bootCount = bootCount
                    )
                    recordIncident(
                        alarmId = currentSession.alarmId,
                        fireId = currentSession.fireId,
                        scheduledAt = currentSession.canonicalBaseTriggerMs,
                        status = AlarmIncidentEvent.STATUS_FAILED,
                        reasonCode = "WAKE_CHECK_REFIRE_EXACT_ALARM_PERMISSION_DENIED"
                    )
                    return Result.failure()
                }
                val refiredSession = if (isPostTimeoutRecovery) {
                    // P3-C: Timeout CAS already committed FIRING; recover exact-alarm refire registration
                    // strictly from persisted state without re-executing onWakeCheckTimeout.
                    currentSession
                } else {
                    val timeoutOutcome = activeBridge.onWakeCheckTimeout(
                        BridgeTerminalRequest(
                            sessionId = currentSession.sessionId,
                            expectedVersion = currentSession.sessionVersion,
                            expectedState = currentSession.sessionState,
                            expectedAdmissionKey = currentSession.admissionKey,
                            expectedGeneration = currentSession.generation,
                            expectedRevision = currentSession.revision,
                            nowWallClockMs = nowWallMs,
                            elapsedRealtimeMs = elapsedMs,
                            bootCount = bootCount
                        )
                    )
                    when (timeoutOutcome) {
                        is SessionBridgeOutcome.CanonicalResult -> when (val tOutcome = timeoutOutcome.outcome) {
                            is SessionTransitionOutcome.Success -> tOutcome.session
                            is SessionTransitionOutcome.RepositoryWriteFailed -> return Result.retry()
                            else -> {
                                val latest = activeBridge.getSessionById(sessionId)
                                if (latest != null &&
                                    latest.sessionState == AlarmSessionState.FIRING.name &&
                                    latest.sessionVersion == expectedVersion + 1L
                                ) {
                                    // P3-C: Another recovery path (e.g., BootRescheduleWorker CAS) committed
                                    // WakeCheckTimeout -> FIRING concurrently; recover exact-alarm refire registration.
                                    latest
                                } else if (latest == null ||
                                    latest.sessionState != AlarmSessionState.WAKE_CHECK_ACTIVE.name ||
                                    latest.sessionVersion != expectedVersion
                                ) {
                                    cancelCanonicalPrompt(context, sessionId, expectedVersion)
                                    return Result.success()
                                } else {
                                    return Result.retry()
                                }
                            }
                        }
                        is SessionBridgeOutcome.FailClosedRejected -> return Result.retry()
                        else -> return Result.success()
                    }
                }
                cancelCanonicalPrompt(context, sessionId, expectedVersion)
                AlarmService.clearExternalCanonicalEnvelopeIfMatching(refiredSession.sessionId)
                if (refiredSession.sessionState != AlarmSessionState.FIRING.name) {
                    return Result.success()
                }
                val postElection = activeBridge.electForegroundOwner(
                    nowWallClockMs = nowWallMs,
                    elapsedRealtimeMs = elapsedMs,
                    bootCount = bootCount
                )
                if (postElection is LifoForegroundElectionResult.ForegroundOwner &&
                    postElection.isRingingEligible &&
                    postElection.session.sessionId == refiredSession.sessionId &&
                    postElection.session.sessionVersion == refiredSession.sessionVersion
                ) {
                    // F61: Re-verify FG owner, cycle, and lease immediately before scheduling exact alarm refire.
                    val latestBeforeStart = activeBridge.getSessionById(refiredSession.sessionId)
                    val startAuthorized = latestBeforeStart != null &&
                        latestBeforeStart.sessionVersion == refiredSession.sessionVersion &&
                        latestBeforeStart.sessionState == AlarmSessionState.FIRING.name &&
                        activeBridge.verifyCanonicalForegroundOwnerStillCurrent(
                            expectedSessionId = refiredSession.sessionId,
                            expectedLease = postElection.ownerLease
                        )
                    if (!startAuthorized) {
                        return Result.success()
                    }
                    val showAlarmClockIcon = preferencesManager.getCurrentSettings().showAlarmClockIcon
                    try {
                        val scheduled = AlarmScheduler.scheduleWakeCheckRefireExactAlarm(
                            context = context,
                            session = refiredSession,
                            triggerAtMs = nowWallMs,
                            showAlarmClockIcon = showAlarmClockIcon
                        )
                        if (!scheduled) {
                            terminateWakeCheckRefireFailure(
                                activeBridge = activeBridge,
                                session = refiredSession,
                                reason = "WAKE_CHECK_REFIRE_EXACT_ALARM_UNAVAILABLE",
                                nowWallMs = nowWallMs,
                                elapsedMs = elapsedMs,
                                bootCount = bootCount
                            )
                            recordIncident(
                                alarmId = refiredSession.alarmId,
                                fireId = refiredSession.fireId,
                                scheduledAt = refiredSession.canonicalBaseTriggerMs,
                                status = AlarmIncidentEvent.STATUS_FAILED,
                                reasonCode = "WAKE_CHECK_REFIRE_EXACT_ALARM_UNAVAILABLE"
                            )
                            return Result.failure()
                        }
                        recordIncident(
                            alarmId = refiredSession.alarmId,
                            fireId = refiredSession.fireId,
                            scheduledAt = refiredSession.canonicalBaseTriggerMs,
                            type = AlarmIncidentEvent.TYPE_SCHEDULE,
                            status = AlarmIncidentEvent.STATUS_SUCCEEDED,
                            reasonCode = if (showAlarmClockIcon) {
                                "WAKE_CHECK_REFIRE_SET_ALARM_CLOCK"
                            } else {
                                "WAKE_CHECK_REFIRE_SET_EXACT_ALLOW_WHILE_IDLE"
                            }
                        )
                    } catch (se: SecurityException) {
                        terminateWakeCheckRefireFailure(
                            activeBridge = activeBridge,
                            session = refiredSession,
                            reason = "WAKE_CHECK_REFIRE_OS_SECURITY_EXCEPTION",
                            nowWallMs = nowWallMs,
                            elapsedMs = elapsedMs,
                            bootCount = bootCount
                        )
                        recordIncident(
                            alarmId = refiredSession.alarmId,
                            fireId = refiredSession.fireId,
                            scheduledAt = refiredSession.canonicalBaseTriggerMs,
                            status = AlarmIncidentEvent.STATUS_FAILED,
                            reasonCode = "WAKE_CHECK_REFIRE_OS_SECURITY_EXCEPTION"
                        )
                        return Result.failure()
                    } catch (e: Exception) {
                        recordIncident(
                            alarmId = refiredSession.alarmId,
                            fireId = refiredSession.fireId,
                            scheduledAt = refiredSession.canonicalBaseTriggerMs,
                            status = AlarmIncidentEvent.STATUS_FAILED,
                            reasonCode = "WAKE_CHECK_REFIRE_OS_SCHEDULE_FAILED_${e.javaClass.simpleName}"
                        )
                        if (runAttemptCount < MAX_REFIRE_SCHEDULE_RETRIES) {
                            return Result.retry()
                        }
                        terminateWakeCheckRefireFailure(
                            activeBridge = activeBridge,
                            session = refiredSession,
                            reason = "WAKE_CHECK_REFIRE_OS_SCHEDULE_RETRY_EXHAUSTED",
                            nowWallMs = nowWallMs,
                            elapsedMs = elapsedMs,
                            bootCount = bootCount
                        )
                        return Result.failure()
                    }
                }
                return Result.success()
            }

            else -> return Result.success()
        }
    }

    private fun postCanonicalPrompt(
        session: AlarmSessionEntity,
        label: String,
        hideLabel: Boolean
    ): Boolean {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return false
        val notifId = canonicalNotificationId(session.sessionId, session.sessionVersion)
        val notifTag = canonicalNotificationTag(session.sessionId, session.sessionVersion)
        val readOnlyEnvelope = AlarmFireDismissContract.CanonicalEnvelope.fromSession(session)
        val fullScreenPi = AlarmFireDismissContract.firingFullScreenPendingIntent(
            context = context,
            alarmId = session.alarmId,
            scheduledAt = session.canonicalBaseTriggerMs,
            fireId = session.fireId,
            kind = "wake_confirm_${session.sessionId}_c${session.sessionVersion}",
            canonicalEnvelope = readOnlyEnvelope,
            alarmState = AlarmSessionState.WAKE_CHECK_ACTIVE.name,
            refireAt = session.wakeCheckDeadlineEpochMs
        )
        val title = AlarmPublicText.wakeConfirmTitle(label, hideLabel)
        val contentText = context.getString(R.string.wake_check_notification_body, CONFIRM_WAIT_SECONDS)
        val publicNotification = NotificationCompat.Builder(context, CHANNEL_WAKE_CONFIRM)
            .setSmallIcon(R.drawable.ic_alarm)
            .setContentTitle(AlarmPublicText.GENERIC_ALARM_LABEL)
            .setContentText(AlarmPublicText.GENERIC_ALARM_LABEL)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .build()

        val notification = NotificationCompat.Builder(context, CHANNEL_WAKE_CONFIRM)
            .setSmallIcon(R.drawable.ic_alarm)
            .setContentTitle(title)
            .setContentText(contentText)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicNotification)
            .setFullScreenIntent(fullScreenPi, true)
            .setContentIntent(fullScreenPi)
            .setAutoCancel(false)
            .setOngoing(true)
            .build()
        nm.notify(notifTag, notifId, notification)
        return true
    }

    private fun cancelPrompt(alarmId: Long, scheduledAt: Long, cancelLegacyUntagged: Boolean = false) =
        cancelPrompt(context, alarmId, scheduledAt, cancelLegacyUntagged)

    private suspend fun terminateWakeCheckRefireFailure(
        activeBridge: AlarmSessionRuntimeBridge,
        session: AlarmSessionEntity,
        reason: String,
        nowWallMs: Long,
        elapsedMs: Long,
        bootCount: Long
    ) {
        val outcome = activeBridge.onAbsoluteTimeout(
            request = BridgeTerminalRequest(
                sessionId = session.sessionId,
                expectedVersion = session.sessionVersion,
                expectedState = session.sessionState,
                expectedAdmissionKey = session.admissionKey,
                expectedGeneration = session.generation,
                expectedRevision = session.revision,
                nowWallClockMs = nowWallMs,
                elapsedRealtimeMs = elapsedMs,
                bootCount = bootCount
            ),
            reason = reason
        )
        if (outcome is SessionBridgeOutcome.CanonicalResult &&
            outcome.outcome is SessionTransitionOutcome.Success
        ) {
            activeBridge.electForegroundOwner(
                nowWallClockMs = nowWallMs,
                elapsedRealtimeMs = elapsedMs,
                bootCount = bootCount
            )
        }
    }

    private suspend fun recordIncident(
        alarmId: Long,
        fireId: String,
        scheduledAt: Long,
        status: String,
        reasonCode: String,
        type: String = AlarmIncidentEvent.TYPE_WAKE_CONFIRM
    ) {
        alarmIncidentRepository.record(
            alarmId = alarmId,
            fireId = fireId,
            scheduledAt = scheduledAt,
            type = type,
            status = status,
            reasonCode = reasonCode,
            source = "WakeConfirmWorker"
        )
    }
}
