package com.sysadmindoc.alarmclock.service

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.Uri
import android.os.*
import android.speech.tts.TextToSpeech
import android.telephony.PhoneStateListener
import android.telephony.TelephonyManager
import android.util.Log
import androidx.annotation.OptIn as AndroidXOptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.annotation.VisibleForTesting
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.*
import com.sysadmindoc.alarmclock.data.local.entity.AlarmIncidentEvent
import com.sysadmindoc.alarmclock.R
import com.sysadmindoc.alarmclock.data.local.entity.AlarmEvent
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.data.preferences.PreferencesManager
import com.sysadmindoc.alarmclock.data.remote.WeatherCodes
import com.sysadmindoc.alarmclock.data.repository.AlarmEventRepository
import com.sysadmindoc.alarmclock.data.repository.AlarmIncidentRepository
import com.sysadmindoc.alarmclock.data.repository.AlarmRepository
import com.sysadmindoc.alarmclock.data.repository.CalendarRepository
import com.sysadmindoc.alarmclock.data.repository.WeatherRepository
import com.sysadmindoc.alarmclock.domain.OnCallDndOverride
import com.sysadmindoc.alarmclock.directboot.LegacyTerminalOutcome
import com.sysadmindoc.alarmclock.directboot.OutputOccurrenceKey
import com.sysadmindoc.alarmclock.directboot.WakeConfirmLineage
import com.sysadmindoc.alarmclock.directboot.outputauthority.ActiveOutputHandle
import com.sysadmindoc.alarmclock.directboot.outputauthority.OutputAuthorizationResult
import com.sysadmindoc.alarmclock.directboot.outputauthority.OutputSinkType
import com.sysadmindoc.alarmclock.directboot.outputauthority.SharedOutputAuthorityGate
import com.sysadmindoc.alarmclock.domain.AlarmScheduler
import com.sysadmindoc.alarmclock.domain.OwnerWorkIdentity
import com.sysadmindoc.alarmclock.domain.SnoozeCapOutcome
import com.sysadmindoc.alarmclock.domain.SnoozeCapPolicy
import com.sysadmindoc.alarmclock.domain.SupportingWorkType
import com.sysadmindoc.alarmclock.receiver.DismissReceiver
import com.sysadmindoc.alarmclock.receiver.SnoozeCountdownReceiver
import com.sysadmindoc.alarmclock.receiver.SnoozeReceiver
import com.sysadmindoc.alarmclock.ui.alarmfiring.MorningBriefingActivity
import com.sysadmindoc.alarmclock.util.AlarmTimeFormatter
import com.sysadmindoc.alarmclock.util.AlarmPublicText
import com.sysadmindoc.alarmclock.wear.WearNextAlarmBridge
import com.sysadmindoc.alarmclock.di.CanonicalSessionEntryPoint
import com.sysadmindoc.alarmclock.data.local.entity.AlarmSessionEntity
import com.sysadmindoc.alarmclock.data.model.AlarmOccurrenceId
import com.sysadmindoc.alarmclock.data.preferences.AppSettings
import com.sysadmindoc.alarmclock.domain.CanonicalSnoozeArmOutcome
import com.sysadmindoc.alarmclock.domain.CanonicalSnoozeCancelOutcome
import com.sysadmindoc.alarmclock.domain.CanonicalSnoozeScheduleRequest
import com.sysadmindoc.alarmclock.domain.session.AlarmSessionRuntimeBridge
import com.sysadmindoc.alarmclock.domain.session.AlarmSessionState
import com.sysadmindoc.alarmclock.domain.session.BridgeAction
import com.sysadmindoc.alarmclock.domain.session.BridgeSnoozeRequest
import com.sysadmindoc.alarmclock.domain.session.BridgeStartRequest
import com.sysadmindoc.alarmclock.domain.session.BridgeTerminalRequest
import com.sysadmindoc.alarmclock.domain.session.OsSnoozeRegistrationProof
import com.sysadmindoc.alarmclock.domain.session.SessionBridgeOutcome
import com.sysadmindoc.alarmclock.domain.session.SessionTransitionOutcome
import com.sysadmindoc.alarmclock.worker.WakeConfirmOccurrenceStore
import com.sysadmindoc.alarmclock.worker.WakeConfirmWorker
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject

/**
 * Foreground service that handles alarm firing:
 * - Plays alarm sound with gradual volume increase
 * - Triggers vibration
 * - Shows full-screen notification + launches dismiss/snooze Activity
 * - Handles snooze and dismiss actions
 */
@AndroidEntryPoint
class AlarmService : Service() {

    @Inject lateinit var repository: AlarmRepository
    @Inject lateinit var alarmScheduler: AlarmScheduler
    @Inject lateinit var eventRepository: AlarmEventRepository
    @Inject lateinit var alarmIncidentRepository: AlarmIncidentRepository
    @Inject lateinit var preferencesManager: com.sysadmindoc.alarmclock.data.preferences.PreferencesManager
    @Inject lateinit var webhookService: WebhookService
    @Inject lateinit var wearNextAlarmBridge: WearNextAlarmBridge
    @Inject lateinit var dismissActionExecutor: DismissActionExecutor
    @Inject lateinit var weatherRepository: WeatherRepository
    @Inject lateinit var calendarRepository: CalendarRepository
    @Inject lateinit var quickAlarmScheduler: com.sysadmindoc.alarmclock.domain.QuickAlarmScheduler
    @Inject lateinit var routeAuthority: com.sysadmindoc.alarmclock.domain.ProductionSchedulingRouteAuthority

    private val activeOwnerOrigins = ConcurrentHashMap<AlarmGeneration, OwnerWorkIdentity>()

    private fun resolveQuickAlarmScheduler(): com.sysadmindoc.alarmclock.domain.QuickAlarmScheduler {
        return if (::quickAlarmScheduler.isInitialized) {
            quickAlarmScheduler
        } else {
            com.sysadmindoc.alarmclock.domain.QuickAlarmScheduler(this, repository)
        }
    }

    private fun resolveRouteAuthority(): com.sysadmindoc.alarmclock.domain.ProductionSchedulingRouteAuthority {
        return if (::routeAuthority.isInitialized) {
            routeAuthority
        } else {
            com.sysadmindoc.alarmclock.domain.ProductionSchedulingRouteAuthority()
        }
    }

    private fun recordIncomingOwnerOrigin(startGen: AlarmGeneration, intent: Intent) {
        if (activeOwnerOrigins.size > 64) {
            activeOwnerOrigins.clear()
        }
        val instanceToken = intent.getStringExtra(OwnerWorkIdentity.EXTRA_OWNER_INSTANCE_TOKEN)?.trim().orEmpty()
        val scheduleRevision = intent.getLongExtra(OwnerWorkIdentity.EXTRA_OWNER_SCHEDULE_REVISION, 0L)
        val restoreEpoch = intent.getLongExtra(AlarmScheduler.EXTRA_RESTORE_EPOCH, 0L)
        if (startGen.alarmId > 0L && instanceToken.isNotBlank() && scheduleRevision > 0L && restoreEpoch > 0L) {
            try {
                activeOwnerOrigins[startGen] = OwnerWorkIdentity(
                    alarmId = startGen.alarmId,
                    instanceToken = instanceToken,
                    restoreEpoch = restoreEpoch,
                    scheduleRevision = scheduleRevision,
                    workType = SupportingWorkType.FIRE_WATCHDOG
                )
            } catch (_: IllegalArgumentException) {
                activeOwnerOrigins.remove(startGen)
            }
        } else {
            activeOwnerOrigins.remove(startGen)
        }
    }

    private fun findOwnerOrigin(alarmId: Long, scheduledAt: Long, fireId: String = ""): OwnerWorkIdentity? {
        if (fireId.isNotBlank()) {
            activeOwnerOrigins[AlarmGeneration(alarmId, scheduledAt, fireId)]?.let { return it }
        }
        return activeOwnerOrigins.entries.firstOrNull { (gen, _) ->
            gen.alarmId == alarmId && gen.scheduledAt == scheduledAt
        }?.value
    }

    sealed class CanonicalUiActionEvent {
        data class Committed(
            val alarmId: Long,
            val sessionId: String,
            val action: String,
            val actionRequestId: String = "",
            val submittedVersion: Long = 0L
        ) : CanonicalUiActionEvent()

        data class Rejected(
            val alarmId: Long,
            val sessionId: String?,
            val reasonCode: String,
            val actionRequestId: String = "",
            val submittedVersion: Long = 0L,
            val action: String = ""
        ) : CanonicalUiActionEvent()
    }

    companion object {
        const val ACTION_START_ALARM = "com.sysadmindoc.alarmclock.START_ALARM"
        const val ACTION_SNOOZE = "com.sysadmindoc.alarmclock.SNOOZE"
        const val ACTION_DISMISS = "com.sysadmindoc.alarmclock.DISMISS"
        const val ACTION_WAKE_UP = "com.sysadmindoc.alarmclock.WAKE_UP"
        const val ACTION_WAKE_CHECK_REFIRE = "com.sysadmindoc.alarmclock.WAKE_CHECK_REFIRE"
        const val ACTION_LEGACY_WAKE_CHECK_REFIRE = "com.sysadmindoc.alarmclock.LEGACY_WAKE_CHECK_REFIRE"
        const val ACTION_LEGACY_WAKE_CONFIRM_START =
            "com.sysadmindoc.alarmclock.ACTION_LEGACY_WAKE_CONFIRM_START"
        const val ACTION_LEGACY_WAKE_CONFIRM_TIMEOUT =
            "com.sysadmindoc.alarmclock.ACTION_LEGACY_WAKE_CONFIRM_TIMEOUT"
        const val ACTION_SET_CHALLENGE_DUCKING =
            "com.sysadmindoc.alarmclock.SET_CHALLENGE_DUCKING"
        const val ACTION_CHALLENGE_ATTEMPT_PAUSE =
            "com.sysadmindoc.alarmclock.CHALLENGE_ATTEMPT_PAUSE"
        const val ACTION_CHALLENGE_ATTEMPT_RESUME =
            "com.sysadmindoc.alarmclock.CHALLENGE_ATTEMPT_RESUME"
        const val ACTION_CHALLENGE_UNLOCK =
            "com.sysadmindoc.alarmclock.CHALLENGE_UNLOCK"
        const val EXTRA_CLAIM_NONCE = "claim_nonce"
        const val EXTRA_UNLOCKED_CLAIM_NONCE = "unlocked_claim_nonce"
        const val EXTRA_CUSTOM_SNOOZE_MINUTES = "custom_snooze_minutes"
        const val EXTRA_SNOOZE_UNTIL_MILLIS = "snooze_until_millis"
        const val EXTRA_CHALLENGE_RETRY_COUNT = "challenge_retry_count"
        const val EXTRA_CHALLENGE_SOLVE_TIME_MS = "challenge_solve_time_ms"
        const val EXTRA_WAKE_CONFIRM_REFIRE_COUNT = "wake_confirm_refire_count"
        const val EXTRA_LEGACY_WAKE_CHECK_ENFORCE_GENERATION =
            "legacy_wake_check_enforce_generation"
        const val EXTRA_CHALLENGE_DUCKING_ACTIVE = "challenge_ducking_active"
        const val EXTRA_CHALLENGE_DUCK_PERCENT = "challenge_duck_percent"
        const val EXTRA_FIRED_AT = "fired_at"
        const val EXTRA_ALARM_STATE = "alarm_state"
        const val EXTRA_REFIRE_AT = "refire_at"
        private const val MIN_CUSTOM_SNOOZE_MINUTES = 1
        private const val MAX_CUSTOM_SNOOZE_MINUTES = 120

        const val CHANNEL_ALARM = "alarm_channel"
        const val CHANNEL_UPCOMING = "upcoming_alarm_channel"
        const val CHANNEL_MISSED = "missed_alarm_channel"
        // v1.12.1 (roadmap N8): dedicated channel for "your timer finished"
        // posts so the user can disable just timer pings without losing the
        // missed-alarm reliability path.
        const val CHANNEL_TIMER = "timer_finished_channel"
        const val NOTIFICATION_ID = 1001
        const val MISSED_NOTIFICATION_ID = 1003
        const val COMMAND_NOTIFICATION_ID = 1005
        const val DEFAULT_AUTO_SILENCE_MINUTES = 10L
        // Grace period for a Media3 player to actually start before we assume it
        // stalled and fall back to the default tone.
        private const val PLAYBACK_START_TIMEOUT_MS = 8_000L

        /** Leaves the foreground start well inside its limit when the recovery gate is busy. */
        private const val LEFT_ZONE_CHECK_TIMEOUT_MS = 4_000L
        private const val TAG = "AlarmService"

        data class ActiveAlarmSnapshot(
            val alarmId: Long,
            val scheduledAt: Long,
            val fireId: String,
            val firedAt: Long,
            val state: String = "FIRING",
            val refireAt: Long = 0L
        ) {
            internal fun matches(gen: AlarmGeneration?): Boolean =
                gen != null && alarmId == gen.alarmId && scheduledAt == gen.scheduledAt && fireId == gen.fireId
        }

        internal enum class FiringUiReadinessReason {
            READY,
            POST_NOTIFICATIONS_DENIED,
            NOTIFICATIONS_DISABLED,
            ALARM_CHANNEL_IMPORTANCE_LOW,
            FULL_SCREEN_INTENT_DENIED
        }

        internal fun assessFiringUiReadiness(
            context: Context,
            channelId: String = CHANNEL_ALARM,
            canUseFullScreenIntentOverride: Boolean? = null
        ): FiringUiReadinessReason {
            if (
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(context, android.Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                return FiringUiReadinessReason.POST_NOTIFICATIONS_DENIED
            }
            if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) {
                return FiringUiReadinessReason.NOTIFICATIONS_DISABLED
            }
            val nm = context.getSystemService(NotificationManager::class.java)
            val channel = nm?.getNotificationChannel(channelId)
            if (channel != null) {
                if (channel.importance == NotificationManager.IMPORTANCE_NONE) {
                    return FiringUiReadinessReason.NOTIFICATIONS_DISABLED
                }
                if (channel.importance < NotificationManager.IMPORTANCE_HIGH) {
                    return FiringUiReadinessReason.ALARM_CHANNEL_IMPORTANCE_LOW
                }
            }
            val fsiAllowed = canUseFullScreenIntentOverride
                ?: (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE ||
                    nm?.canUseFullScreenIntent() != false)
            if (!fsiAllowed) {
                return FiringUiReadinessReason.FULL_SCREEN_INTENT_DENIED
            }
            return FiringUiReadinessReason.READY
        }

        private val uiSuppressedGenerations = ConcurrentHashMap<AlarmGeneration, String>()
        private val activeFallbackGenerations = ConcurrentHashMap.newKeySet<AlarmGeneration>()

        /** Ticks when [firingUiStatus] may have changed; it carries no state of its own. */
        internal val firingUiChanges = kotlinx.coroutines.flow.MutableStateFlow(0L)

        private fun firingUiChanged() = firingUiChanges.update { it + 1L }

        internal sealed interface FiringUiStatus {
            /** The occurrence rings, or nothing is known yet: right after the process started, for example. */
            data object Open : FiringUiStatus
            data object Ended : FiringUiStatus
            /** Nothing is registered as ringing. It ended if it was registered before. */
            data object Unregistered : FiringUiStatus
            data class ReplacedBy(val ringing: ActiveAlarmSnapshot) : FiringUiStatus
        }

        /**
         * What the service has settled for one occurrence. A stop or snooze that is still being carried out
         * ("CLOSING_") may yet be refused, and the alarm then keeps ringing, so it does not count as an end.
         */
        internal fun firingUiStatus(gen: AlarmGeneration): FiringUiStatus {
            if (uiSuppressedGenerations[gen]?.startsWith("CLOSING_") == false) return FiringUiStatus.Ended
            val active = activeAlarm.get() ?: return FiringUiStatus.Unregistered
            return when {
                active.state != "FIRING" -> FiringUiStatus.Ended
                active.matches(gen) -> FiringUiStatus.Open
                else -> FiringUiStatus.ReplacedBy(active)
            }
        }

        internal fun markActionUiClosing(gen: AlarmGeneration?, reason: String) {
            if (gen == null || !gen.isValid) return
            uiSuppressedGenerations[gen] = reason
            firingUiChanged()
        }

        internal fun clearUiSuppressionForNewStart(gen: AlarmGeneration?) {
            if (gen == null || !gen.isValid) return
            uiSuppressedGenerations.remove(gen)
            activeFallbackGenerations.remove(gen)
        }

        internal fun clearUiSuppressionOnFailure(gen: AlarmGeneration?) {
            if (gen == null || !gen.isValid) return
            val current = uiSuppressedGenerations[gen]
            if (current != null && current.startsWith("CLOSING_")) {
                uiSuppressedGenerations.remove(gen, current)
            }
        }

        internal fun isUiSuppressedForGeneration(gen: AlarmGeneration?): Boolean {
            if (gen == null || !gen.isValid) return false
            return uiSuppressedGenerations.containsKey(gen)
        }

        internal fun isUiSuppressedAsSnoozed(gen: AlarmGeneration?): Boolean {
            if (gen == null || !gen.isValid) return false
            val reason = uiSuppressedGenerations[gen] ?: return false
            return reason == "SNOOZED" || reason == "CLOSING_SNOOZE"
        }

        internal fun markFallbackPosted(gen: AlarmGeneration?) {
            if (gen == null || !gen.isValid) return
            activeFallbackGenerations.add(gen)
        }

        internal fun clearFallbackPosted(gen: AlarmGeneration?) {
            if (gen == null || !gen.isValid) return
            activeFallbackGenerations.remove(gen)
        }

        internal fun isFallbackActiveFor(gen: AlarmGeneration?): Boolean {
            if (gen == null || !gen.isValid) return false
            return activeFallbackGenerations.contains(gen)
        }

        @VisibleForTesting
        internal fun clearUiGuardsForTesting() {
            uiSuppressedGenerations.clear()
            activeFallbackGenerations.clear()
        }

        internal fun isUiSuppressedAsTerminal(gen: AlarmGeneration?): Boolean {
            if (gen == null || !gen.isValid) return false
            val reason = uiSuppressedGenerations[gen] ?: return false
            return reason != "SNOOZED" &&
                reason != "CLOSING_SNOOZE" &&
                reason != "WAKE_CHECK_WAITING" &&
                reason != "WAKE_CHECK_ACTIVE"
        }

        internal fun shouldRejectFiringUiLaunch(
            alarmId: Long,
            scheduledAt: Long,
            fireId: String,
            incomingState: String?,
            ignoreLegacyActiveAlarm: Boolean = false,
            allowSnoozedState: Boolean = false,
            allowWakeCheckActiveState: Boolean = false
        ): String? {
            if (alarmId <= 0L) return "INVALID_ALARM_ID"
            if (!incomingState.isNullOrBlank()) {
                val allowed = incomingState == "FIRING" ||
                    (allowSnoozedState && incomingState == "SNOOZED") ||
                    (allowWakeCheckActiveState && incomingState == "WAKE_CHECK_ACTIVE")
                if (!allowed) {
                    return "NON_FIRING_INCOMING_STATE_$incomingState"
                }
            }
            val gen = if (scheduledAt > 0L && fireId.isNotBlank()) {
                AlarmGeneration(alarmId, scheduledAt, fireId)
            } else {
                null
            }
            if (gen != null) {
                val suppressed = when {
                    allowSnoozedState && incomingState == "SNOOZED" -> isUiSuppressedAsTerminal(gen)
                    allowWakeCheckActiveState && incomingState == "WAKE_CHECK_ACTIVE" -> isUiSuppressedAsTerminal(gen)
                    else -> isUiSuppressedForGeneration(gen)
                }
                if (suppressed) {
                    return "UI_SUPPRESSED_FOR_GENERATION"
                }
                if (AlarmServiceCallbackPolicy.defaultTracker.isFinalized(gen)) {
                    return "GENERATION_ALREADY_FINALIZED"
                }
            }
            if (!ignoreLegacyActiveAlarm) {
                val mem = activeAlarm.get()
                if (mem != null) {
                    if (mem.state != "FIRING") {
                        return "ACTIVE_ALARM_NOT_FIRING_${mem.state}"
                    }
                    if (gen != null && !mem.matches(gen)) {
                        return "ACTIVE_GENERATION_MISMATCH"
                    }
                    if (gen == null && mem.alarmId != alarmId) {
                        return "ACTIVE_ALARM_ID_MISMATCH"
                    }
                }
            }
            return null
        }

        internal fun publishExternalCanonicalEnvelope(
            session: AlarmSessionEntity,
            ownerLease: com.sysadmindoc.alarmclock.domain.session.ForegroundOwnerLease?
        ) {
            activeCanonicalEnvelope.value = AlarmFireDismissContract.CanonicalEnvelope.fromSession(
                session = session,
                ownerLease = ownerLease
            )
        }

        internal fun clearExternalCanonicalEnvelopeIfMatching(sessionId: String) {
            if (sessionId.isBlank()) return
            val current = activeCanonicalEnvelope.value
            if (current != null && current.sessionId == sessionId) {
                activeCanonicalEnvelope.value = null
            }
        }

        /**
         * v1.5.1: Live-alarm state surfaced to [MissedAlarmUnlockReceiver] and
         * [MainActivity] so they can detect a firing alarm. AtomicReference
         * ensures readers always see a consistent triplet — the previous three
         * separate @Volatile fields could tear across concurrent reads.
         */
        @JvmField
        internal val activeAlarm = AtomicReference<ActiveAlarmSnapshot?>(null)

        internal val activeCanonicalEnvelope =
            kotlinx.coroutines.flow.MutableStateFlow<AlarmFireDismissContract.CanonicalEnvelope?>(null)

        internal val canonicalUiActionEvents =
            kotlinx.coroutines.flow.MutableSharedFlow<CanonicalUiActionEvent>(extraBufferCapacity = 16)

        internal val activeAlarmId: Long get() = activeAlarm.get()?.alarmId ?: -1L

        fun createNotificationChannels(context: Context) {
            val nm = context.getSystemService(NotificationManager::class.java)

            val alarmChannel = NotificationChannel(
                CHANNEL_ALARM,
                context.getString(R.string.alarm_notification_channel),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = context.getString(R.string.notif_channel_alarm_desc)
                setBypassDnd(true)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                setSound(null, null)
                enableVibration(false)
            }
            nm.createNotificationChannel(alarmChannel)

            val upcomingChannel = NotificationChannel(
                CHANNEL_UPCOMING,
                context.getString(R.string.upcoming_notification_channel),
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = context.getString(R.string.notif_channel_upcoming_desc)
            }
            nm.createNotificationChannel(upcomingChannel)

            val missedChannel = NotificationChannel(
                CHANNEL_MISSED,
                context.getString(R.string.missed_notification_channel),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = context.getString(R.string.notif_channel_missed_desc)
            }

            // v1.12.1 (roadmap N8): timer-finished channel. IMPORTANCE_HIGH
            // so it heads-up and bypasses standard "minimised" treatment,
            // mirroring the missed-alarm class. Vibration is disabled at the
            // channel — the timer's own MediaPlayer + vibrator handle the
            // foreground experience; this notification is the
            // user-isn't-looking-at-the-app surface.
            val timerChannel = NotificationChannel(
                CHANNEL_TIMER,
                context.getString(R.string.notif_channel_timer_finished),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = context.getString(R.string.notif_channel_timer_finished_desc)
                setSound(null, null)
                enableVibration(false)
            }
            nm.createNotificationChannel(timerChannel)
            nm.createNotificationChannel(missedChannel)
        }
    }

    private var alarmPlayback: AlarmPlaybackPlayer? = null
    private var mediaSession: MediaSession? = null
    private var vibrator: Vibrator? = null
    private var volumeJob: Job? = null
    private var hapticOnlyJob: Job? = null
    // Fires the guaranteed default tone if the Media3 player never actually
    // starts (stuck buffering with no onPlayerError) so the alarm can't ring silently.
    private var playbackWatchdogJob: Job? = null
    @VisibleForTesting
    internal var currentAlarmId: Long = -1
    @Volatile
    private var currentAlarmVolume: Int = 100
    private var currentFireId: String = ""
    private var currentScheduledAt: Long = 0L
    @Volatile
    private var currentAlarmDbGeneration: Int = 0

    /** The definition generation each alarm last rang with; unlike [currentAlarmDbGeneration] it outlives the teardown. */
    private val rungDefinitions = java.util.concurrent.ConcurrentHashMap<Long, Pair<AlarmGeneration, Int>>()
    @Volatile
    private var isCurrentStartSnoozeRefire: Boolean = false
    private var alarmFiredAt: Long = 0
    private var lastForegroundFsiGen: AlarmGeneration? = null
    private var autoSilenceJob: Job? = null
    private var absoluteTimeoutJob: Job? = null
    private var backupSoundJob: Job? = null
    @Volatile
    private var backupSoundOriginalAlarmVolume: Int? = null
    @Volatile
    private var backupSoundOriginalGeneration: AlarmGeneration? = null
    private var flashlightJob: Job? = null
    internal var currentSnoozeCount: Int = 0
    private var currentWakeConfirmRefireCount: Int = 0
    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val preemptionPersistenceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @VisibleForTesting
    internal var testAutoSilenceDelayMs: Long? = null
    @VisibleForTesting
    internal var testColdStartAdmissionCompletionLatch: CompletableDeferred<Unit>? = null
    @VisibleForTesting
    internal var testColdStartAdmissionCompletionCallback: (() -> Unit)? = null
    @VisibleForTesting
    internal var testColdStartSnoozeBeforeWithContextBarrier: CompletableDeferred<Unit>? = null
    @VisibleForTesting
    internal var testColdStartSnoozeReachedBarrierLatch: CompletableDeferred<Unit>? = null
    @VisibleForTesting
    internal var testOnStopSelfCalled: (() -> Unit)? = null
    @VisibleForTesting
    internal var testOnDismissRetryFinishedCallback: (() -> Unit)? = null
    @VisibleForTesting
    internal var testOnSnoozeRetryFinishedCallback: (() -> Unit)? = null
    @VisibleForTesting
    internal var testOnSnoozeActionCompletionLatch: CompletableDeferred<Unit>? = null
    @VisibleForTesting
    internal val testColdStartSnoozeCount = java.util.concurrent.atomic.AtomicInteger(0)
    @VisibleForTesting
    internal val testColdStartDismissCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val coldStartClaimedGenerations = java.util.Collections.synchronizedSet(mutableSetOf<AlarmGeneration>())
    private var wakeLock: PowerManager.WakeLock? = null
    // v1.9.1: AtomicBoolean (was @Volatile Boolean). Multiple coroutines on
    // serviceScope's IO dispatcher can race the foreground stop path — e.g.
    // the auto-silence job firing at the same moment the user taps Dismiss.
    // The previous check-then-act on a volatile Boolean was non-atomic, so
    // both paths could pass the `if (isForeground)` guard and call
    // stopForeground() twice; some OEMs (Samsung One UI 6) treat the second
    // call as fatal. compareAndSet makes the transition single-fire.
    private val isForeground = AtomicBoolean(false)
    // v1.5.1: Guard against re-entering startAudio() from the internet-radio
    // error path — if both the radio and the default fallback fail, we could
    // otherwise leak orphaned playback instances.
    private val audioStarting = AtomicBoolean(false)

    @VisibleForTesting
    internal var testStartAlarmCompletionLatch: CompletableDeferred<Unit>? = null
    @VisibleForTesting
    internal var outputAuthorityGate: SharedOutputAuthorityGate? = null
    @VisibleForTesting
    internal var roomReceiptCheckerSeam: ((Long, Long) -> Boolean)? = null
    @VisibleForTesting
    internal var currentClaimNonce: String? = null
    @VisibleForTesting
    internal var currentActiveNonce: String? = null
    @VisibleForTesting
    internal var currentUnlockedClaimNonce: String? = null
    @VisibleForTesting
    internal val testAudioStarted = java.util.concurrent.atomic.AtomicBoolean(false)
    @VisibleForTesting
    internal val testVibrationStarted = java.util.concurrent.atomic.AtomicBoolean(false)

    enum class PlaybackLifecycleState {
        IDLE,
        START_REQUESTED,
        START_ACCEPTED,
        PLAYBACK_ACTIVE,
        STOP_REQUESTED,
        STOP_ACCEPTED,
        STOP_CONFIRMED
    }

    @VisibleForTesting
    internal val playbackStateHistory = java.util.concurrent.CopyOnWriteArrayList<PlaybackLifecycleState>()

    @VisibleForTesting
    internal fun clearPlaybackHistoryForTesting() {
        playbackStateHistory.clear()
    }

    internal fun recordPlaybackState(state: PlaybackLifecycleState) {
        playbackStateHistory.add(state)
    }

    @VisibleForTesting
    internal var testOnBridgeBoundaryChecked: ((BridgeAction, Boolean) -> Unit)? = null
    @VisibleForTesting
    internal var testCanonicalBridgeProvider: (() -> AlarmSessionRuntimeBridge?)? = null
    @VisibleForTesting
    internal var testCanonicalBridgeResolutionOverride: (() -> com.sysadmindoc.alarmclock.domain.session.CanonicalBridgeResolution)? = null
    @VisibleForTesting
    internal var testClockAndBootProvider: (() -> Triple<Long, Long, Long>)? = null
    @VisibleForTesting
    internal var testOnDismissActionCompletionLatch: CompletableDeferred<Unit>? = null
    @VisibleForTesting
    internal var lastCanonicalWakeCheckWaitOutcome: com.sysadmindoc.alarmclock.worker.WakeConfirmWorker.CanonicalEnqueueOutcome? = null
    @VisibleForTesting
    internal var testOnWakeUpActionCompletionLatch: CompletableDeferred<Unit>? = null
    @VisibleForTesting
    internal var testOnDuckingActionCompletionLatch: CompletableDeferred<Unit>? = null
    @VisibleForTesting
    internal var testOnChallengeActionCompletionLatch: CompletableDeferred<Unit>? = null
    @VisibleForTesting
    internal var testBeforeBridgeSnoozeHook: (suspend () -> Unit)? = null
    @VisibleForTesting
    internal var testBeforeBridgeSupersedeHook: (suspend () -> Unit)? = null
    @VisibleForTesting
    internal var testBeforeDeliverFiringEffectsHook: (suspend () -> Unit)? = null
    @VisibleForTesting
    internal var testBeforeAudioStartHook: (suspend () -> Unit)? = null
    @VisibleForTesting
    internal var testBeforeLifoPromotionHook: (suspend () -> Unit)? = null
    @VisibleForTesting
    internal var testTtsFactory: ((Context, TextToSpeech.OnInitListener) -> TextToSpeech?)? = null
    private val deliveryEpoch = java.util.concurrent.atomic.AtomicLong(0L)
    private val isServiceDestroyed = AtomicBoolean(false)
    private val serviceInstanceToken: String = java.util.UUID.randomUUID().toString()
    private val activeTtsShutdowns = java.util.concurrent.CopyOnWriteArraySet<() -> Unit>()
    private val activeServiceMutex = Mutex()
    private var currentCanonicalSession: AlarmSessionEntity? = null
    private var currentCanonicalOwnerLease: com.sysadmindoc.alarmclock.domain.session.ForegroundOwnerLease? = null

    private fun isDeliveryEpochCurrent(expectedEpoch: Long, startGen: AlarmGeneration): Boolean {
        return !isServiceDestroyed.get() &&
            deliveryEpoch.get() == expectedEpoch &&
            currentGeneration()?.matches(startGen) == true
    }

    private fun shutdownAllActiveTts() {
        val snapshot = activeTtsShutdowns.toList()
        activeTtsShutdowns.clear()
        snapshot.forEach { shutdown ->
            runCatching { shutdown() }
        }
    }

    @VisibleForTesting
    internal fun currentCanonicalOwnerLeaseForTesting(): com.sysadmindoc.alarmclock.domain.session.ForegroundOwnerLease? =
        currentCanonicalOwnerLease

    private fun currentCanonicalEnvelope(): AlarmFireDismissContract.CanonicalEnvelope? {
        val session = currentCanonicalSession ?: return null
        return AlarmFireDismissContract.CanonicalEnvelope.fromSession(session, currentCanonicalOwnerLease)
    }

    private fun publishCanonicalEnvelope() {
        activeCanonicalEnvelope.value = currentCanonicalEnvelope()
    }

    private fun resolveBridgeResolution(): com.sysadmindoc.alarmclock.domain.session.CanonicalBridgeResolution {
        return com.sysadmindoc.alarmclock.domain.session.resolveCanonicalBridge(
            context = this,
            testBridgeProvider = testCanonicalBridgeProvider,
            testResolutionOverride = testCanonicalBridgeResolutionOverride
        )
    }

    private fun resolveActiveSessionBridge(): AlarmSessionRuntimeBridge? {
        return (resolveBridgeResolution() as? com.sysadmindoc.alarmclock.domain.session.CanonicalBridgeResolution.Active)?.bridge
    }

    private fun isPlaybackOwnerStillCurrent(): Boolean {
        if (isServiceDestroyed.get()) return false
        if (currentGeneration() == null) return false
        val activeBridge = resolveActiveSessionBridge()
        if (activeBridge != null) {
            if (currentCanonicalSession == null) return false
            val lease = currentCanonicalOwnerLease ?: return false
            if (!activeBridge.isOwnerLeaseCurrent(lease)) return false
        }
        return true
    }

    private fun resolveCanonicalClockAndBoot(): Triple<Long, Long, Long> {
        testClockAndBootProvider?.let { return it() }
        val nowWall = System.currentTimeMillis()
        val elapsed = android.os.SystemClock.elapsedRealtime()
        val bootCount = try {
            android.provider.Settings.Global.getLong(
                contentResolver,
                android.provider.Settings.Global.BOOT_COUNT,
                0L
            )
        } catch (_: Throwable) {
            0L
        }
        return Triple(nowWall, elapsed, bootCount)
    }

    private fun checkCanonicalSessionBridgeBoundary(action: BridgeAction): AlarmSessionRuntimeBridge? {
        val activeBridge = resolveActiveSessionBridge()
        testOnBridgeBoundaryChecked?.invoke(action, activeBridge != null)
        return activeBridge
    }

    internal fun getGate(): SharedOutputAuthorityGate {
        return outputAuthorityGate ?: SharedOutputAuthorityGate.getInstance(this)
    }

    internal fun getRoomReceiptChecker(): ((Long, Long) -> Boolean)? {
        roomReceiptCheckerSeam?.let { return it }
        return try {
            val dao = repository.database.directBootOccurrenceReceiptDao()
            val checker: (Long, Long) -> Boolean = { alarmId, scheduledAt ->
                val receipts = dao.findByAlarmId(alarmId)
                receipts.any { it.triggerTime == scheduledAt }
            }
            checker
        } catch (_: Throwable) {
            null
        }
    }

    internal fun handlePreemptedOwner(handle: ActiveOutputHandle): Boolean {
        recordPlaybackState(PlaybackLifecycleState.STOP_REQUESTED)
        if (handle.activeNonce != currentActiveNonce || (currentAlarmId != -1L && handle.key.alarmId != currentAlarmId)) {
            Log.w(TAG, "Rejecting preemption stop: handle mismatch (handleNonce=${handle.activeNonce}, currentNonce=$currentActiveNonce, handleAlarmId=${handle.key.alarmId}, currentAlarmId=$currentAlarmId)")
            return false
        }

        val stopBlock = {
            if (handle.activeNonce == currentActiveNonce && (currentAlarmId == -1L || handle.key.alarmId == currentAlarmId)) {
                recordPlaybackState(PlaybackLifecycleState.STOP_ACCEPTED)
                val gen = currentGeneration()
                stopAlarmPlayback(gen)
                currentActiveNonce = null
                currentClaimNonce = null
                currentUnlockedClaimNonce = null
                recordPlaybackState(PlaybackLifecycleState.STOP_CONFIRMED)
                true
            } else {
                false
            }
        }

        val stopped = if (Looper.myLooper() == Looper.getMainLooper()) {
            stopBlock()
        } else {
            val latch = java.util.concurrent.CountDownLatch(1)
            var result = false
            val posted = Handler(Looper.getMainLooper()).post {
                try {
                    result = stopBlock()
                } finally {
                    latch.countDown()
                }
            }
            if (!posted) return false
            val completed = try {
                latch.await(2000, java.util.concurrent.TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                false
            }
            completed && result
        }

        if (!stopped) {
            Log.w(TAG, "Preemption stop failed or timed out for $handle")
            return false
        }

        val gate = getGate()
        gate.arbiter.releaseIfMatches(handle.key, handle.activeNonce)
        return true
    }

    // v1.11.3 (ALA-88): Execution guard for ACTION_SNOOZE to prevent race-induced
    // duplicate scheduling and state corruption.
    private val snoozeActionInFlight = AtomicBoolean(false)

    private val playbackAuthority = AlarmPlaybackAttemptAuthority()

    private fun nextPlaybackToken(generation: AlarmGeneration): PlaybackAttemptToken {
        return playbackAuthority.mintNextToken(generation)
    }

    private fun invalidatePlaybackTokens() {
        playbackAuthority.invalidateTokens()
    }

    // v1.11.2 (roadmap N2): Telephony-aware muting. When a call is OFFHOOK or
    // RINGING during alarm playback the player is muted (vibration and
    // the firing screen are intentionally kept so the user still has wake
    // cues that don't interrupt the call audio). On IDLE the player is
    // restored to full volume. We register on first startAudio() and
    // unregister in stopAlarmPlayback()/onDestroy() so the listener only
    // exists while the alarm is actually ringing — registering globally
    // would mean every passive call state change touched the player ref.
    @Volatile
    private var callMutedAudio: Boolean = false
    @Volatile
    private var challengeAudioDuckingActive: Boolean = false
    @Volatile
    private var challengeAudioDuckPercent: Int = 35
    @Volatile
    private var playbackRampGain: Float = 1f

    /** The backup sound has started for this ringing: full volume, whatever the alarm volume or a running fade-in says. */
    @Volatile
    private var backupSoundEscalated: Boolean = false
    private var callModeListener: AudioManager.OnModeChangedListener? = null
    @Suppress("DEPRECATION")
    private var legacyPhoneStateListener: PhoneStateListener? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        OnCallDndOverride.restoreStale(this)
        createNotificationChannels(this)

        // v1.5.4: Safe cast + defensive try around acquire(); rare OEM builds
        // throw SecurityException from newWakeLock() when the process is in a
        // restricted state.
        //
        // v1.11.4 (roadmap N4) Play wake-lock policy audit:
        //   This wake lock is held by AlarmService — a `mediaPlayback`
        //   foreground service playing AudioAttributes.USAGE_ALARM content.
        //   Both the FGS type and the alarm-audio activity are documented
        //   exempt categories under the Play Store March-2026 wake-lock
        //   technical-quality treatment, so the 30-minute ceiling does not
        //   count against the 2 h / 24 h non-exempt budget. The wake lock
        //   is released in onDestroy() as soon as the alarm is dismissed,
        //   snoozed, or auto-silenced — in practice the held time is the
        //   few seconds between alarm-fire and user-dismiss.
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        try {
            wakeLock = pm?.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "AlarmClockXtreme::AlarmWakeLock"
            )?.apply {
                acquire(30 * 60 * 1000L) // 30 minutes — covers max auto-silence; released in onDestroy()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Wake lock acquisition failed", e)
        }
    }

    internal fun currentGeneration(): AlarmGeneration? {
        if (currentAlarmId <= 0L || currentScheduledAt <= 0L || currentFireId.isBlank()) return null
        return AlarmGeneration(currentAlarmId, currentScheduledAt, currentFireId)
    }

    private fun releaseWakeLockSafely() {
        try {
            wakeLock?.let {
                if (it.isHeld) {
                    it.release()
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Wake lock release failed", e)
        } finally {
            wakeLock = null
        }
    }

    /** The start that was delivered last. Android keeps the service if a newer one is already on its way. */
    private var lastStartId = 0

    /** Starts that are still being looked up while another alarm rings. They need the service, whatever happens to that alarm. */
    private var startsBeingLookedUp = 0
    private var endWasPutOff = false

    /** Ends the service after an alarm has ended, unless another one rings or is about to. Main thread only. */
    private fun endServiceUnlessNeeded() {
        if (currentGeneration() != null) return
        if (startsBeingLookedUp > 0) {
            endWasPutOff = true
            return
        }
        endWasPutOff = false
        if (isForeground.compareAndSet(true, false)) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        }
        testOnStopSelfCalled?.invoke()
        stopSelfResult(lastStartId)
    }

    /** False once another alarm has taken the place of [ended]; what the service holds then belongs to that one. */
    private fun isNotReplaced(ended: AlarmGeneration): Boolean = currentGeneration()?.matches(ended) != false

    private fun forgetClaimsUnlessReplaced(ended: AlarmGeneration) {
        if (!isNotReplaced(ended)) return
        currentActiveNonce = null
        currentClaimNonce = null
        currentUnlockedClaimNonce = null
    }

    private fun forgetUnlessReplaced(ended: AlarmGeneration, snoozes: Int = 0) {
        if (!isNotReplaced(ended)) return
        currentWakeConfirmRefireCount = 0
        currentSnoozeCount = snoozes
        currentAlarmId = -1
        currentScheduledAt = 0L
        currentFireId = ""
        currentAlarmDbGeneration = 0
        isCurrentStartSnoozeRefire = false
        lastForegroundFsiGen = null
    }

    private fun stopSelfIfIdle(startId: Int) {
        if (!isForeground.get() && currentGeneration() == null) {
            testOnStopSelfCalled?.invoke()
            if (stopSelfResult(startId) && !isForeground.get() && currentGeneration() == null) {
                releaseWakeLockSafely()
            }
        }
    }

    private fun getPersistedActiveAlarmSnapshot(): ActiveAlarmSnapshot? {
        val memory = activeAlarm.get()
        if (memory != null && memory.alarmId > 0L && memory.scheduledAt > 0L && memory.fireId.isNotBlank()) {
            return memory
        }
        val settings = preferencesManager.getCachedSettings()
        val savedId = settings.activeAlarmId
        if (savedId != null && savedId > 0L && settings.activeAlarmScheduledAt > 0L && settings.activeAlarmFireId.isNotBlank()) {
            val gen = AlarmGeneration(savedId, settings.activeAlarmScheduledAt, settings.activeAlarmFireId)
            if (AlarmServiceCallbackPolicy.defaultTracker.isFinalized(gen)) {
                return null
            }
            return ActiveAlarmSnapshot(
                alarmId = savedId,
                scheduledAt = settings.activeAlarmScheduledAt,
                fireId = settings.activeAlarmFireId,
                firedAt = settings.activeAlarmFiredAt,
                state = settings.activeAlarmState,
                refireAt = settings.activeAlarmRefireAt
            )
        }
        return null
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        try {
        val bridgeResolution = resolveBridgeResolution()
        if (bridgeResolution is com.sysadmindoc.alarmclock.domain.session.CanonicalBridgeResolution.DependencyFailure) {
            val incomingGen = when (intent?.action) {
                ACTION_START_ALARM,
                ACTION_WAKE_CHECK_REFIRE -> AlarmGeneration.fromStartIntent(intent)
                ACTION_SNOOZE,
                ACTION_DISMISS,
                ACTION_WAKE_UP,
                ACTION_SET_CHALLENGE_DUCKING,
                ACTION_CHALLENGE_ATTEMPT_PAUSE,
                ACTION_CHALLENGE_ATTEMPT_RESUME,
                ACTION_CHALLENGE_UNLOCK -> AlarmGeneration.fromActionIntent(intent)
                else -> null
            }
            Log.e(TAG, "Canonical bridge dependency failure on ${intent?.action}: ${bridgeResolution.reason}")
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "BRIDGE_DEPENDENCY_FAILURE_${intent?.action ?: "UNKNOWN"}",
                source = "AlarmService",
                alarmId = incomingGen?.alarmId ?: -1L,
                fireId = incomingGen?.fireId ?: "",
                scheduledAt = incomingGen?.scheduledAt ?: 0L
            )
            when (intent?.action) {
                ACTION_START_ALARM,
                ACTION_WAKE_CHECK_REFIRE -> testStartAlarmCompletionLatch?.complete(Unit)
                ACTION_SNOOZE -> testOnSnoozeActionCompletionLatch?.complete(Unit)
                ACTION_DISMISS -> testOnDismissActionCompletionLatch?.complete(Unit)
                ACTION_WAKE_UP -> testOnWakeUpActionCompletionLatch?.complete(Unit)
                ACTION_SET_CHALLENGE_DUCKING -> testOnDuckingActionCompletionLatch?.complete(Unit)
                ACTION_CHALLENGE_ATTEMPT_PAUSE,
                ACTION_CHALLENGE_ATTEMPT_RESUME,
                ACTION_CHALLENGE_UNLOCK -> testOnChallengeActionCompletionLatch?.complete(Unit)
            }
            stopSelfIfIdle(startId)
            return START_NOT_STICKY
        }
        val activeBridge = (bridgeResolution as? com.sysadmindoc.alarmclock.domain.session.CanonicalBridgeResolution.Active)?.bridge
        when (intent?.action) {
            ACTION_START_ALARM -> {
                val incomingGen = AlarmGeneration.fromStartIntent(intent)
                val currentGen = currentGeneration()
                val decision = AlarmServiceAdmissionPolicy.classifyStart(currentGen, incomingGen)
                val incomingExpectedGeneration = intent.getIntExtra(AlarmScheduler.EXTRA_EXPECTED_GENERATION, 0)

                if (activeBridge != null && decision == StartAdmissionDecision.ADMIT_NEW) {
                    val startGen = incomingGen!!
                    val incomingWakeConfirmRefireCount = intent.getIntExtra(
                        EXTRA_WAKE_CONFIRM_REFIRE_COUNT, 0
                    )
                    val incomingClaimNonce = intent.getStringExtra(EXTRA_CLAIM_NONCE)
                    val incomingUnlockedClaimNonce = intent.getStringExtra(EXTRA_UNLOCKED_CLAIM_NONCE)
                    val incomingHasRestoreEpochExtra = intent.hasExtra(AlarmScheduler.EXTRA_RESTORE_EPOCH)
                    val incomingRestoreEpoch = intent.getLongExtra(AlarmScheduler.EXTRA_RESTORE_EPOCH, 0L)
                    val incomingIsQuick: Boolean? = if (intent.hasExtra(AlarmScheduler.EXTRA_QUICK_ALARM)) {
                        intent.getBooleanExtra(AlarmScheduler.EXTRA_QUICK_ALARM, false)
                    } else {
                        null
                    }
                    val incomingIssueToken = intent.getStringExtra(AlarmScheduler.EXTRA_ISSUE_TOKEN)
                        ?.takeIf { it.isNotBlank() }

                    if (currentGen == null) {
                        startForegroundWithPlaceholder(startGen, System.currentTimeMillis())
                    }
                    serviceScope.launch(Dispatchers.Main.immediate) {
                        try {
                            activeServiceMutex.withLock {
                                handleActiveBridgeStartCommand(
                                    activeBridge = activeBridge,
                                    startId = startId,
                                    startGen = startGen,
                                    incomingWakeConfirmRefireCount = incomingWakeConfirmRefireCount,
                                    incomingClaimNonce = incomingClaimNonce,
                                    incomingUnlockedClaimNonce = incomingUnlockedClaimNonce,
                                    incomingRestoreEpoch = incomingRestoreEpoch,
                                    incomingIsQuick = incomingIsQuick,
                                    incomingExpectedGeneration = incomingExpectedGeneration,
                                    incomingIssueToken = incomingIssueToken,
                                    incomingRestoreEpochExtra = if (incomingHasRestoreEpochExtra) incomingRestoreEpoch else null
                                )
                            }
                        } finally {
                            testStartAlarmCompletionLatch?.complete(Unit)
                        }
                    }
                    return START_NOT_STICKY
                }

                when (decision) {
                    StartAdmissionDecision.REJECT_INVALID -> {
                        val alarmId = intent.getLongExtra(AlarmScheduler.EXTRA_ALARM_ID, -1L)
                        Log.w(TAG, "Rejecting invalid/incomplete ACTION_START_ALARM for alarm $alarmId")
                        recordIncidentAsync(
                            type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                            status = AlarmIncidentEvent.STATUS_FAILED,
                            reasonCode = "INVALID_START_COMMAND_REJECTED",
                            source = "AlarmService"
                        )
                        stopSelfIfIdle(startId)
                        return START_NOT_STICKY
                    }
                    StartAdmissionDecision.DUPLICATE_IDEMPOTENT -> {
                        val alarmId = incomingGen!!.alarmId
                        if (incomingExpectedGeneration > 0 && currentAlarmDbGeneration > 0 && incomingExpectedGeneration != currentAlarmDbGeneration) {
                            Log.w(TAG, "Rejecting stale-generation duplicate ACTION_START_ALARM for alarm $alarmId (expectedGen=$incomingExpectedGeneration, activeDbGen=$currentAlarmDbGeneration)")
                            recordIncidentAsync(
                                type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                                status = AlarmIncidentEvent.STATUS_FAILED,
                                reasonCode = "STALE_FIRE_REJECTED_STALE_GENERATION",
                                source = "AlarmService",
                                alarmId = alarmId,
                                fireId = incomingGen.fireId,
                                scheduledAt = incomingGen.scheduledAt
                            )
                        } else {
                            Log.i(TAG, "Duplicate identical ACTION_START_ALARM received for alarm $alarmId. Idempotently ignoring.")
                            recordIncidentAsync(
                                type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                                status = AlarmIncidentEvent.STATUS_SUCCEEDED,
                                reasonCode = "DUPLICATE_START_COMMAND_IGNORED",
                                source = "AlarmService"
                            )
                        }
                        stopSelfIfIdle(startId)
                        return START_NOT_STICKY
                    }
                    StartAdmissionDecision.REJECT_STALE -> {
                        val alarmId = incomingGen!!.alarmId
                        val isStaleGen = incomingExpectedGeneration > 0 && currentAlarmDbGeneration > 0 && incomingExpectedGeneration != currentAlarmDbGeneration
                        Log.w(TAG, "Rejecting stale ACTION_START_ALARM for alarm $alarmId (isStaleGen=$isStaleGen)")
                        recordIncidentAsync(
                            type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                            status = AlarmIncidentEvent.STATUS_FAILED,
                            reasonCode = if (isStaleGen) "STALE_FIRE_REJECTED_STALE_GENERATION" else "STALE_START_COMMAND_REJECTED",
                            source = "AlarmService",
                            alarmId = alarmId,
                            fireId = incomingGen.fireId,
                            scheduledAt = incomingGen.scheduledAt
                        )
                        stopSelfIfIdle(startId)
                        return START_NOT_STICKY
                    }
                    StartAdmissionDecision.REJECT_CONFLICTING -> {
                        val alarmId = incomingGen!!.alarmId
                        Log.w(TAG, "Rejecting conflicting ACTION_START_ALARM for alarm $alarmId")
                        recordIncidentAsync(
                            type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                            status = AlarmIncidentEvent.STATUS_FAILED,
                            reasonCode = "CONFLICTING_START_COMMAND_REJECTED",
                            source = "AlarmService"
                        )
                        stopSelfIfIdle(startId)
                        return START_NOT_STICKY
                    }
                    StartAdmissionDecision.ADMIT_NEW -> {
                        val startGen = incomingGen!!
                        val incomingWakeConfirmRefireCount = intent.getIntExtra(
                            EXTRA_WAKE_CONFIRM_REFIRE_COUNT, 0
                        )
                        val incomingClaimNonce = intent.getStringExtra(EXTRA_CLAIM_NONCE)
                        val incomingUnlockedClaimNonce = intent.getStringExtra(EXTRA_UNLOCKED_CLAIM_NONCE)
                        val incomingRestoreEpoch = intent.getLongExtra(AlarmScheduler.EXTRA_RESTORE_EPOCH, 0L)
                        val incomingIsQuick: Boolean? = if (intent.hasExtra(AlarmScheduler.EXTRA_QUICK_ALARM)) {
                            intent.getBooleanExtra(AlarmScheduler.EXTRA_QUICK_ALARM, false)
                        } else {
                            null
                        }
                        val incomingEnforceWakeConfirmGenerationFence = intent.getBooleanExtra(
                            EXTRA_LEGACY_WAKE_CHECK_ENFORCE_GENERATION,
                            false
                        )

                        if (currentGen == null) {
                            recordIncomingOwnerOrigin(startGen, intent)
                            admitNewStartSync(
                                startGen = startGen,
                                incomingWakeConfirmRefireCount = incomingWakeConfirmRefireCount,
                                incomingClaimNonce = incomingClaimNonce,
                                incomingUnlockedClaimNonce = incomingUnlockedClaimNonce
                            )
                            serviceScope.launch(Dispatchers.Main.immediate) {
                                try {
                                    startAlarm(
                                        startGen = startGen,
                                        incomingRestoreEpoch = incomingRestoreEpoch,
                                        incomingIsQuick = incomingIsQuick,
                                        incomingExpectedGeneration = incomingExpectedGeneration,
                                        enforceWakeConfirmGenerationFence = incomingEnforceWakeConfirmGenerationFence
                                    )
                                } finally {
                                    testStartAlarmCompletionLatch?.complete(Unit)
                                }
                            }
                        } else {
                            // Another alarm is currently active: validate DB/generation/restoreEpoch
                            // BEFORE preempting currentGen, audio, FGS, or activeAlarm snapshot.
                            startsBeingLookedUp++
                            serviceScope.launch(Dispatchers.Main.immediate) {
                                try {
                                    when (val validation = validateIncomingStartCandidate(
                                        startGen = startGen,
                                        wakeConfirmRefireCount = incomingWakeConfirmRefireCount,
                                        incomingRestoreEpoch = incomingRestoreEpoch,
                                        incomingIsQuick = incomingIsQuick,
                                        incomingExpectedGeneration = incomingExpectedGeneration,
                                        enforceWakeConfirmGenerationFence = incomingEnforceWakeConfirmGenerationFence
                                    )) {
                                        is StartCandidateValidation.Rejected -> {
                                            abortPreAudioClaimIfPresent(
                                                key = OutputOccurrenceKey(
                                                    startGen.alarmId,
                                                    startGen.scheduledAt,
                                                    incomingWakeConfirmRefireCount
                                                ),
                                                activeNonce = incomingClaimNonce,
                                                unlockedNonce = incomingUnlockedClaimNonce,
                                                outcome = LegacyTerminalOutcome.REJECTED_NO_OUTPUT
                                            )
                                            Log.w(TAG, "Rejecting unvalidated ADMIT_NEW for $startGen while active: ${validation.reasonCode}")
                                            recordIncident(
                                                type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                                                status = AlarmIncidentEvent.STATUS_FAILED,
                                                reasonCode = validation.reasonCode,
                                                source = "AlarmService",
                                                alarmId = startGen.alarmId,
                                                fireId = startGen.fireId,
                                                scheduledAt = startGen.scheduledAt
                                            )
                                            stopSelfIfIdle(startId)
                                        }
                                        is StartCandidateValidation.Valid -> {
                                            val recheck = AlarmServiceAdmissionPolicy.classifyStart(currentGeneration(), startGen)
                                            if (recheck != StartAdmissionDecision.ADMIT_NEW) {
                                                abortPreAudioClaimIfPresent(
                                                    key = OutputOccurrenceKey(
                                                        startGen.alarmId,
                                                        startGen.scheduledAt,
                                                        incomingWakeConfirmRefireCount
                                                    ),
                                                    activeNonce = incomingClaimNonce,
                                                    unlockedNonce = incomingUnlockedClaimNonce,
                                                    outcome = LegacyTerminalOutcome.DUPLICATE_ABORTED
                                                )
                                                Log.i(TAG, "Aborting deferred ADMIT_NEW for $startGen: recheck=$recheck")
                                                return@launch
                                            }
                                            recordIncomingOwnerOrigin(startGen, intent)
                                            admitNewStartSync(
                                                startGen = startGen,
                                                incomingWakeConfirmRefireCount = incomingWakeConfirmRefireCount,
                                                incomingClaimNonce = incomingClaimNonce,
                                                incomingUnlockedClaimNonce = incomingUnlockedClaimNonce
                                            )
                                            startAlarm(
                                                startGen = startGen,
                                                incomingRestoreEpoch = incomingRestoreEpoch,
                                                incomingIsQuick = incomingIsQuick,
                                                incomingExpectedGeneration = incomingExpectedGeneration,
                                                enforceWakeConfirmGenerationFence = incomingEnforceWakeConfirmGenerationFence,
                                                preloadedAlarm = validation.alarm
                                            )
                                        }
                                    }
                                } finally {
                                    startsBeingLookedUp--
                                    if (endWasPutOff) endServiceUnlessNeeded()
                                    testStartAlarmCompletionLatch?.complete(Unit)
                                }
                            }
                        }
                    }
                }
            }
            ACTION_SNOOZE -> {
                val incomingGen = AlarmGeneration.fromActionIntent(intent)
                if (activeBridge != null) {
                    val incomingEnvelope = AlarmFireDismissContract.CanonicalEnvelope.fromIntent(intent)
                    val actionRequestId = intent.getStringExtra(AlarmFireDismissContract.EXTRA_ACTION_REQUEST_ID).orEmpty()
                    val submittedVersion = intent.getLongExtra(
                        AlarmFireDismissContract.EXTRA_SUBMITTED_VERSION,
                        incomingEnvelope?.sessionVersion ?: 0L
                    )
                    if (incomingGen == null || !incomingGen.isValid) {
                        Log.w(TAG, "Rejecting incomplete/invalid ACTION_SNOOZE intent")
                        recordIncidentAsync(
                            type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                            status = AlarmIncidentEvent.STATUS_FAILED,
                            reasonCode = "INCOMPLETE_SNOOZE_ACTION_REJECTED",
                            source = "AlarmService"
                        )
                        canonicalUiActionEvents.tryEmit(
                            CanonicalUiActionEvent.Rejected(
                                alarmId = intent.getLongExtra(AlarmScheduler.EXTRA_ALARM_ID, -1L),
                                sessionId = incomingEnvelope?.sessionId,
                                reasonCode = "INCOMPLETE_SNOOZE_ACTION_REJECTED",
                                actionRequestId = actionRequestId,
                                submittedVersion = submittedVersion,
                                action = ACTION_SNOOZE
                            )
                        )
                        testOnSnoozeActionCompletionLatch?.complete(Unit)
                        stopSelfIfIdle(startId)
                        return START_NOT_STICKY
                    }
                    if (currentGeneration() == null) {
                        startForegroundWithPlaceholder(
                            startGen = incomingGen,
                            firedAtMillis = System.currentTimeMillis(),
                            allowFullScreenIntent = false
                        )
                    }
                    val customMinutes = intent.getIntExtra(EXTRA_CUSTOM_SNOOZE_MINUTES, -1)
                        .takeIf { it > 0 }
                        ?.coerceIn(MIN_CUSTOM_SNOOZE_MINUTES, MAX_CUSTOM_SNOOZE_MINUTES)
                    val snoozeAtMillis = intent.getLongExtra(EXTRA_SNOOZE_UNTIL_MILLIS, -1L)
                        .takeIf { it > 0L }
                    val intentFiredAt = intent.getLongExtra(EXTRA_FIRED_AT, 0L)
                    serviceScope.launch(Dispatchers.Main.immediate) {
                        try {
                            activeServiceMutex.withLock {
                                handleActiveBridgeSnoozeCommand(
                                    activeBridge = activeBridge,
                                    startId = startId,
                                    incomingGen = incomingGen,
                                    intentFiredAt = intentFiredAt,
                                    customMinutes = customMinutes,
                                    snoozeAtMillis = snoozeAtMillis,
                                    incomingEnvelope = incomingEnvelope,
                                    actionRequestId = actionRequestId,
                                    submittedVersion = submittedVersion
                                )
                            }
                        } finally {
                            testOnSnoozeActionCompletionLatch?.complete(Unit)
                        }
                    }
                    return START_NOT_STICKY
                }
                answerForegroundStart()
                val currentGen = currentGeneration()
                val active = getPersistedActiveAlarmSnapshot()
                val isRestart = (currentAlarmId == -1L)
                val decision = AlarmServiceAdmissionPolicy.classifyAction(currentGen, incomingGen, isRestart, active)

                when (decision) {
                    ActionAdmissionDecision.REJECT_INCOMPLETE -> {
                        Log.w(TAG, "Rejecting incomplete/invalid ACTION_SNOOZE intent")
                        recordIncidentAsync(
                            type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                            status = AlarmIncidentEvent.STATUS_FAILED,
                            reasonCode = "INCOMPLETE_SNOOZE_ACTION_REJECTED",
                            source = "AlarmService"
                        )
                        stopSelfIfIdle(startId)
                        return START_NOT_STICKY
                    }
                    ActionAdmissionDecision.REJECT_STALE -> {
                        Log.w(TAG, "Rejecting stale ACTION_SNOOZE for $incomingGen")
                        recordIncidentAsync(
                            type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                            status = AlarmIncidentEvent.STATUS_FAILED,
                            reasonCode = "STALE_SNOOZE_GENERATION_MISMATCH",
                            source = "AlarmService"
                        )
                        stopSelfIfIdle(startId)
                        return START_NOT_STICKY
                    }
                    ActionAdmissionDecision.REJECT_RESTART_NO_EVIDENCE -> {
                        if (!preferencesManager.isSettingsLoaded) {
                            serviceScope.launch {
                                try {
                                    val loadedSettings = preferencesManager.getCurrentSettings()
                                    val savedId = loadedSettings.activeAlarmId
                                    val loadedActive = if (savedId != null && savedId > 0L && loadedSettings.activeAlarmScheduledAt > 0L && loadedSettings.activeAlarmFireId.isNotBlank()) {
                                        val gen = AlarmGeneration(savedId, loadedSettings.activeAlarmScheduledAt, loadedSettings.activeAlarmFireId)
                                        if (AlarmServiceCallbackPolicy.defaultTracker.isFinalized(gen)) null
                                        else ActiveAlarmSnapshot(
                                            alarmId = savedId,
                                            scheduledAt = loadedSettings.activeAlarmScheduledAt,
                                            fireId = loadedSettings.activeAlarmFireId,
                                            firedAt = loadedSettings.activeAlarmFiredAt,
                                            state = loadedSettings.activeAlarmState,
                                            refireAt = loadedSettings.activeAlarmRefireAt
                                        )
                                    } else null

                                    val asyncDecision = AlarmServiceAdmissionPolicy.classifyAction(
                                        current = null,
                                        incoming = incomingGen,
                                        isRestart = true,
                                        activeEvidence = loadedActive
                                    )

                                    if (asyncDecision == ActionAdmissionDecision.ADMIT_RESTART) {
                                        testColdStartSnoozeReachedBarrierLatch?.complete(Unit)
                                    }
                                    testColdStartSnoozeBeforeWithContextBarrier?.await()

                                    withContext(Dispatchers.Main.immediate) {
                                        if (currentGeneration() != null) {
                                            Log.i(TAG, "Aborting cold-start restart snooze for $incomingGen: generation changed")
                                            return@withContext
                                        }
                                        if (asyncDecision == ActionAdmissionDecision.ADMIT_RESTART && loadedActive != null && incomingGen != null) {
                                            if (!coldStartClaimedGenerations.add(incomingGen)) {
                                                Log.i(TAG, "Aborting cold-start restart snooze for $incomingGen: generation already claimed")
                                                return@withContext
                                            }
                                            val alarmId = incomingGen.alarmId
                                            currentAlarmId = loadedActive.alarmId
                                            currentScheduledAt = loadedActive.scheduledAt
                                            currentFireId = loadedActive.fireId
                                            activeAlarm.set(loadedActive)
                                            currentSnoozeCount = readPersistedSnoozeCount(alarmId)
                                            val intentFiredAt = intent.getLongExtra(EXTRA_FIRED_AT, 0L)
                                            alarmFiredAt = if (intentFiredAt > 0L) intentFiredAt else loadedActive.firedAt

                                            val customMinutes = intent.getIntExtra(EXTRA_CUSTOM_SNOOZE_MINUTES, -1)
                                                .takeIf { it > 0 }
                                                ?.coerceIn(MIN_CUSTOM_SNOOZE_MINUTES, MAX_CUSTOM_SNOOZE_MINUTES)
                                            val snoozeAtMillis = intent.getLongExtra(EXTRA_SNOOZE_UNTIL_MILLIS, -1L)
                                                .takeIf { it > System.currentTimeMillis() }

                                            if (snoozeActionInFlight.compareAndSet(false, true)) {
                                                try {
                                                    markActionUiClosing(incomingGen, "CLOSING_SNOOZE")
                                                    clearFallbackPosted(incomingGen)
                                                    testColdStartSnoozeCount.incrementAndGet()
                                                    snoozeAlarm(alarmId, incomingGen, customMinutes, snoozeAtMillis)
                                                } finally {
                                                    snoozeActionInFlight.set(false)
                                                }
                                            }
                                        } else {
                                            Log.w(TAG, "Rejecting ACTION_SNOOZE on cold-start restarted service after DataStore read for $incomingGen")
                                            recordIncidentAsync(
                                                type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                                                status = AlarmIncidentEvent.STATUS_FAILED,
                                                reasonCode = "RESTART_SNOOZE_REJECTED_NO_ACTIVE_EVIDENCE",
                                                source = "AlarmService"
                                            )
                                            stopSelfIfIdle(startId)
                                        }
                                    }
                                } catch (e: Exception) {
                                    Log.e(TAG, "Failed cold-start restart snooze for $incomingGen", e)
                                    stopSelfIfIdle(startId)
                                } finally {
                                    testColdStartAdmissionCompletionLatch?.complete(Unit)
                                    testColdStartAdmissionCompletionCallback?.invoke()
                                }
                            }
                            return START_STICKY
                        }
                        Log.w(TAG, "Rejecting ACTION_SNOOZE on restarted service for $incomingGen: no matching persisted active evidence.")
                        recordIncidentAsync(
                            type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                            status = AlarmIncidentEvent.STATUS_FAILED,
                            reasonCode = "RESTART_SNOOZE_REJECTED_NO_ACTIVE_EVIDENCE",
                            source = "AlarmService"
                        )
                        stopSelfIfIdle(startId)
                        return START_NOT_STICKY
                    }
                    ActionAdmissionDecision.ADMIT_RESTART -> {
                        val alarmId = incomingGen!!.alarmId
                        currentAlarmId = active!!.alarmId
                        currentScheduledAt = active.scheduledAt
                        currentFireId = active.fireId
                        currentSnoozeCount = readPersistedSnoozeCount(alarmId)
                        val intentFiredAt = intent.getLongExtra(EXTRA_FIRED_AT, 0L)
                        alarmFiredAt = if (intentFiredAt > 0L) intentFiredAt else active.firedAt

                        val customMinutes = intent.getIntExtra(EXTRA_CUSTOM_SNOOZE_MINUTES, -1)
                            .takeIf { it > 0 }
                            ?.coerceIn(MIN_CUSTOM_SNOOZE_MINUTES, MAX_CUSTOM_SNOOZE_MINUTES)
                        val snoozeAtMillis = intent.getLongExtra(EXTRA_SNOOZE_UNTIL_MILLIS, -1L)
                            .takeIf { it > System.currentTimeMillis() }

                        if (snoozeActionInFlight.compareAndSet(false, true)) {
                            val acceptedGen = incomingGen!!
                            markActionUiClosing(acceptedGen, "CLOSING_SNOOZE")
                            clearFallbackPosted(acceptedGen)
                            serviceScope.launch {
                                try {
                                    snoozeAlarm(alarmId, acceptedGen, customMinutes, snoozeAtMillis)
                                } finally {
                                    snoozeActionInFlight.set(false)
                                }
                            }
                        } else {
                            Log.i(TAG, "Rejecting duplicate ACTION_SNOOZE for alarm $alarmId (already in flight)")
                        }
                    }
                    ActionAdmissionDecision.ADMIT_EXACT_MATCH -> {
                        val acceptedGen = incomingGen!!
                        val alarmId = acceptedGen.alarmId
                        val customMinutes = intent.getIntExtra(EXTRA_CUSTOM_SNOOZE_MINUTES, -1)
                            .takeIf { it > 0 }
                            ?.coerceIn(MIN_CUSTOM_SNOOZE_MINUTES, MAX_CUSTOM_SNOOZE_MINUTES)
                        val snoozeAtMillis = intent.getLongExtra(EXTRA_SNOOZE_UNTIL_MILLIS, -1L)
                            .takeIf { it > System.currentTimeMillis() }
                        val intentFiredAt = intent.getLongExtra(EXTRA_FIRED_AT, 0L)
                        if (intentFiredAt > 0L) alarmFiredAt = intentFiredAt

                        if (snoozeActionInFlight.compareAndSet(false, true)) {
                            markActionUiClosing(acceptedGen, "CLOSING_SNOOZE")
                            clearFallbackPosted(acceptedGen)
                            serviceScope.launch {
                                try {
                                    snoozeAlarm(alarmId, acceptedGen, customMinutes, snoozeAtMillis)
                                } finally {
                                    snoozeActionInFlight.set(false)
                                    testOnSnoozeActionCompletionLatch?.complete(Unit)
                                }
                            }
                        } else {
                            Log.i(TAG, "Rejecting duplicate ACTION_SNOOZE for alarm $alarmId (already in flight)")
                        }
                    }
                }
            }
            ACTION_SET_CHALLENGE_DUCKING -> {
                val incomingGen = AlarmGeneration.fromActionIntent(intent)
                val incomingEnvelope = AlarmFireDismissContract.CanonicalEnvelope.fromIntent(intent)
                val duckActive = intent.getBooleanExtra(EXTRA_CHALLENGE_DUCKING_ACTIVE, false)
                val duckPercent = intent.getIntExtra(EXTRA_CHALLENGE_DUCK_PERCENT, 35).coerceIn(10, 80)

                if (activeBridge != null) {
                    if (incomingGen == null || !incomingGen.isValid || incomingEnvelope == null || !incomingEnvelope.hasOperationalLease) {
                        Log.i(TAG, "Rejecting ACTION_SET_CHALLENGE_DUCKING without valid generation or CanonicalEnvelope: gen=$incomingGen")
                        recordIncidentAsync(
                            type = AlarmIncidentEvent.TYPE_USER_ACTION,
                            status = AlarmIncidentEvent.STATUS_SKIPPED,
                            reasonCode = "CHALLENGE_DUCKING_REJECTED_INVALID_ENVELOPE",
                            source = "AlarmService",
                            alarmId = incomingGen?.alarmId ?: -1L,
                            fireId = incomingGen?.fireId ?: "",
                            scheduledAt = incomingGen?.scheduledAt ?: 0L
                        )
                        testOnDuckingActionCompletionLatch?.complete(Unit)
                        stopSelfIfIdle(startId)
                        return START_NOT_STICKY
                    }
                    serviceScope.launch(Dispatchers.Main.immediate) {
                        try {
                            activeServiceMutex.withLock {
                                val currentGen = currentGeneration()
                                val isTerminalOrSuppressed = AlarmServiceCallbackPolicy.defaultTracker.isFinalized(incomingGen) ||
                                    isUiSuppressedForGeneration(incomingGen)
                                val cachedSession = currentCanonicalSession
                                val cachedLease = currentCanonicalOwnerLease
                                val ownerCurrent = !isServiceDestroyed.get() &&
                                    currentGen?.matches(incomingGen) == true &&
                                    !isTerminalOrSuppressed &&
                                    cachedSession != null &&
                                    cachedSession.sessionState == AlarmSessionState.FIRING.name &&
                                    cachedLease != null &&
                                    incomingEnvelope.matches(cachedSession) &&
                                    activeBridge.verifyCanonicalForegroundOwnerStillCurrent(cachedSession.sessionId, cachedLease) &&
                                    incomingEnvelope.matchesOwnerAuthorization(
                                        cachedLease,
                                        activeBridge.observedSequenceWatermark()
                                    )
                                if (ownerCurrent) {
                                    challengeAudioDuckingActive = duckActive
                                    challengeAudioDuckPercent = duckPercent
                                    applyPlaybackGain()
                                } else {
                                    Log.i(
                                        TAG,
                                        "Rejecting ACTION_SET_CHALLENGE_DUCKING for $incomingGen (active=$currentGen, terminalOrSuppressed=$isTerminalOrSuppressed)"
                                    )
                                    recordIncidentAsync(
                                        type = AlarmIncidentEvent.TYPE_USER_ACTION,
                                        status = AlarmIncidentEvent.STATUS_SKIPPED,
                                        reasonCode = "CHALLENGE_DUCKING_REJECTED_AUTHORIZATION",
                                        source = "AlarmService",
                                        alarmId = incomingGen.alarmId,
                                        fireId = incomingGen.fireId,
                                        scheduledAt = incomingGen.scheduledAt
                                    )
                                    stopSelfIfIdle(startId)
                                }
                            }
                        } finally {
                            testOnDuckingActionCompletionLatch?.complete(Unit)
                        }
                    }
                    return START_NOT_STICKY
                }

                val currentGen = currentGeneration()
                val decision = AlarmServiceAdmissionPolicy.classifyAction(currentGen, incomingGen, false, null)
                val isTerminalOrSuppressed = incomingGen != null && (
                    AlarmServiceCallbackPolicy.defaultTracker.isFinalized(incomingGen) ||
                        isUiSuppressedForGeneration(incomingGen)
                    )
                if (decision == ActionAdmissionDecision.ADMIT_EXACT_MATCH && !isTerminalOrSuppressed) {
                    challengeAudioDuckingActive = duckActive
                    challengeAudioDuckPercent = duckPercent
                    applyPlaybackGain()
                    testOnDuckingActionCompletionLatch?.complete(Unit)
                } else {
                    Log.i(
                        TAG,
                        "Rejecting ACTION_SET_CHALLENGE_DUCKING for $incomingGen (active generation is $currentGen, terminalOrSuppressed=$isTerminalOrSuppressed)"
                    )
                    testOnDuckingActionCompletionLatch?.complete(Unit)
                    stopSelfIfIdle(startId)
                    return START_NOT_STICKY
                }
            }
            ACTION_CHALLENGE_ATTEMPT_PAUSE,
            ACTION_CHALLENGE_ATTEMPT_RESUME,
            ACTION_CHALLENGE_UNLOCK -> {
                if (activeBridge == null) {
                    testOnChallengeActionCompletionLatch?.complete(Unit)
                    stopSelfIfIdle(startId)
                    return START_NOT_STICKY
                }
                val incomingGen = AlarmGeneration.fromActionIntent(intent)
                val incomingEnvelope = AlarmFireDismissContract.CanonicalEnvelope.fromIntent(intent)
                if (incomingGen == null || !incomingGen.isValid || incomingEnvelope == null || !incomingEnvelope.hasOperationalLease) {
                    recordIncidentAsync(
                        type = AlarmIncidentEvent.TYPE_USER_ACTION,
                        status = AlarmIncidentEvent.STATUS_SKIPPED,
                        reasonCode = "CHALLENGE_ACTION_REJECTED_INVALID_ENVELOPE",
                        source = "AlarmService",
                        alarmId = incomingGen?.alarmId ?: -1L,
                        fireId = incomingGen?.fireId ?: "",
                        scheduledAt = incomingGen?.scheduledAt ?: 0L
                    )
                    testOnChallengeActionCompletionLatch?.complete(Unit)
                    stopSelfIfIdle(startId)
                    return START_NOT_STICKY
                }
                val actionName = intent.action
                serviceScope.launch(Dispatchers.Main.immediate) {
                    try {
                        activeServiceMutex.withLock {
                            handleActiveBridgeChallengeLifecycleCommand(
                                activeBridge = activeBridge,
                                actionName = actionName,
                                startId = startId,
                                incomingGen = incomingGen,
                                incomingEnvelope = incomingEnvelope
                            )
                        }
                    } finally {
                        testOnChallengeActionCompletionLatch?.complete(Unit)
                    }
                }
                return START_NOT_STICKY
            }
            ACTION_WAKE_UP -> {
                if (activeBridge == null) {
                    testOnWakeUpActionCompletionLatch?.complete(Unit)
                    stopSelfIfIdle(startId)
                    return START_NOT_STICKY
                }
                val incomingGen = AlarmGeneration.fromActionIntent(intent)
                val incomingEnvelope = AlarmFireDismissContract.CanonicalEnvelope.fromIntent(intent)
                val actionRequestId = intent.getStringExtra(AlarmFireDismissContract.EXTRA_ACTION_REQUEST_ID).orEmpty()
                val submittedVersion = intent.getLongExtra(
                    AlarmFireDismissContract.EXTRA_SUBMITTED_VERSION,
                    incomingEnvelope?.sessionVersion ?: 0L
                )
                if (incomingGen == null || !incomingGen.isValid) {
                    recordIncidentAsync(
                        type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                        status = AlarmIncidentEvent.STATUS_FAILED,
                        reasonCode = "INCOMPLETE_WAKE_UP_ACTION_REJECTED",
                        source = "AlarmService"
                    )
                    canonicalUiActionEvents.tryEmit(
                        CanonicalUiActionEvent.Rejected(
                            alarmId = intent.getLongExtra(AlarmScheduler.EXTRA_ALARM_ID, -1L),
                            sessionId = incomingEnvelope?.sessionId,
                            reasonCode = "INCOMPLETE_WAKE_UP_ACTION_REJECTED",
                            actionRequestId = actionRequestId,
                            submittedVersion = submittedVersion,
                            action = ACTION_WAKE_UP
                        )
                    )
                    testOnWakeUpActionCompletionLatch?.complete(Unit)
                    stopSelfIfIdle(startId)
                    return START_NOT_STICKY
                }
                if (currentGeneration() == null) {
                    startForegroundWithPlaceholder(
                        startGen = incomingGen,
                        firedAtMillis = System.currentTimeMillis(),
                        allowFullScreenIntent = false
                    )
                }
                val intentFiredAt = intent.getLongExtra(EXTRA_FIRED_AT, 0L)
                serviceScope.launch(Dispatchers.Main.immediate) {
                    try {
                        activeServiceMutex.withLock {
                            handleActiveBridgeWakeUpCommand(
                                activeBridge = activeBridge,
                                startId = startId,
                                incomingGen = incomingGen,
                                intentFiredAt = intentFiredAt,
                                incomingEnvelope = incomingEnvelope,
                                actionRequestId = actionRequestId,
                                submittedVersion = submittedVersion
                            )
                        }
                    } finally {
                        testOnWakeUpActionCompletionLatch?.complete(Unit)
                    }
                }
                return START_NOT_STICKY
            }
            ACTION_WAKE_CHECK_REFIRE -> {
                if (activeBridge == null) {
                    testStartAlarmCompletionLatch?.complete(Unit)
                    stopSelfIfIdle(startId)
                    return START_NOT_STICKY
                }
                val incomingGen = AlarmGeneration.fromStartIntent(intent)
                val expectedSessionId = intent.getStringExtra(AlarmFireDismissContract.EXTRA_CANONICAL_SESSION_ID).orEmpty()
                val expectedCycleVersion = intent.getLongExtra(AlarmFireDismissContract.EXTRA_CANONICAL_VERSION, -1L)
                val expectedGeneration = intent.getIntExtra(AlarmFireDismissContract.EXTRA_CANONICAL_GENERATION, -1)
                val expectedRevision = intent.getIntExtra(AlarmFireDismissContract.EXTRA_CANONICAL_REVISION, -1)
                val expectedOccurrenceKey = intent.getStringExtra(AlarmFireDismissContract.EXTRA_CANONICAL_OCCURRENCE_KEY).orEmpty()
                if (incomingGen == null ||
                    !incomingGen.isValid ||
                    expectedSessionId.isBlank() ||
                    expectedCycleVersion <= 0L ||
                    expectedGeneration < 0 ||
                    expectedRevision < 0 ||
                    expectedOccurrenceKey.isBlank()
                ) {
                    recordIncidentAsync(
                        type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                        status = AlarmIncidentEvent.STATUS_FAILED,
                        reasonCode = "INVALID_WAKE_CHECK_REFIRE_REJECTED",
                        source = "AlarmService",
                        alarmId = incomingGen?.alarmId ?: 0L,
                        fireId = incomingGen?.fireId.orEmpty(),
                        scheduledAt = incomingGen?.scheduledAt ?: 0L
                    )
                    testStartAlarmCompletionLatch?.complete(Unit)
                    stopSelfIfIdle(startId)
                    return START_NOT_STICKY
                }
                if (currentGeneration() == null) {
                    startForegroundWithPlaceholder(
                        startGen = incomingGen,
                        firedAtMillis = System.currentTimeMillis(),
                        allowFullScreenIntent = false
                    )
                }
                serviceScope.launch(Dispatchers.Main.immediate) {
                    try {
                        activeServiceMutex.withLock {
                            handleActiveBridgeWakeCheckRefireCommand(
                                activeBridge = activeBridge,
                                startId = startId,
                                incomingGen = incomingGen,
                                expectedSessionId = expectedSessionId,
                                expectedCycleVersion = expectedCycleVersion,
                                expectedGeneration = expectedGeneration,
                                expectedRevision = expectedRevision,
                                expectedOccurrenceKey = expectedOccurrenceKey
                            )
                        }
                    } finally {
                        testStartAlarmCompletionLatch?.complete(Unit)
                    }
                }
                return START_NOT_STICKY
            }
            ACTION_DISMISS -> {
                val incomingGen = AlarmGeneration.fromActionIntent(intent)
                if (activeBridge != null) {
                    val incomingEnvelope = AlarmFireDismissContract.CanonicalEnvelope.fromIntent(intent)
                    val actionRequestId = intent.getStringExtra(AlarmFireDismissContract.EXTRA_ACTION_REQUEST_ID).orEmpty()
                    val submittedVersion = intent.getLongExtra(
                        AlarmFireDismissContract.EXTRA_SUBMITTED_VERSION,
                        incomingEnvelope?.sessionVersion ?: 0L
                    )
                    if (incomingGen == null || !incomingGen.isValid) {
                        Log.w(TAG, "Rejecting incomplete/invalid ACTION_DISMISS intent")
                        recordIncidentAsync(
                            type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                            status = AlarmIncidentEvent.STATUS_FAILED,
                            reasonCode = "INCOMPLETE_DISMISS_ACTION_REJECTED",
                            source = "AlarmService"
                        )
                        canonicalUiActionEvents.tryEmit(
                            CanonicalUiActionEvent.Rejected(
                                alarmId = intent.getLongExtra(AlarmScheduler.EXTRA_ALARM_ID, -1L),
                                sessionId = incomingEnvelope?.sessionId,
                                reasonCode = "INCOMPLETE_DISMISS_ACTION_REJECTED",
                                actionRequestId = actionRequestId,
                                submittedVersion = submittedVersion,
                                action = ACTION_DISMISS
                            )
                        )
                        testOnDismissActionCompletionLatch?.complete(Unit)
                        stopSelfIfIdle(startId)
                        return START_NOT_STICKY
                    }
                    if (currentGeneration() == null) {
                        startForegroundWithPlaceholder(
                            startGen = incomingGen,
                            firedAtMillis = System.currentTimeMillis(),
                            allowFullScreenIntent = false
                        )
                    }
                    val challengeRetryCount = intent.getIntExtra(EXTRA_CHALLENGE_RETRY_COUNT, 0).coerceAtLeast(0)
                    val challengeSolveTimeMs = intent.getLongExtra(EXTRA_CHALLENGE_SOLVE_TIME_MS, 0L).coerceAtLeast(0L)
                    val intentFiredAt = intent.getLongExtra(EXTRA_FIRED_AT, 0L)
                    serviceScope.launch(Dispatchers.Main.immediate) {
                        var pendingWakeCheckWait: Pair<com.sysadmindoc.alarmclock.data.local.entity.AlarmSessionEntity, Long>? = null
                        try {
                            activeServiceMutex.withLock {
                                pendingWakeCheckWait = handleActiveBridgeDismissCommand(
                                    activeBridge = activeBridge,
                                    startId = startId,
                                    incomingGen = incomingGen,
                                    intentFiredAt = intentFiredAt,
                                    challengeRetryCount = challengeRetryCount,
                                    challengeSolveTimeMs = challengeSolveTimeMs,
                                    incomingEnvelope = incomingEnvelope,
                                    actionRequestId = actionRequestId,
                                    submittedVersion = submittedVersion
                                )
                            }
                            pendingWakeCheckWait?.let { (committedSession, waitNowWallMs) ->
                                val primaryEnqueue = com.sysadmindoc.alarmclock.worker.WakeConfirmWorker.enqueueCanonicalWakeCheckWait(
                                    context = applicationContext,
                                    session = committedSession,
                                    nowWallMs = waitNowWallMs
                                )
                                lastCanonicalWakeCheckWaitOutcome = primaryEnqueue
                                when (primaryEnqueue) {
                                    is com.sysadmindoc.alarmclock.worker.WakeConfirmWorker.CanonicalEnqueueOutcome.Enqueued,
                                    is com.sysadmindoc.alarmclock.worker.WakeConfirmWorker.CanonicalEnqueueOutcome.RecoveryRegistered -> {
                                        recordIncidentAsync(
                                            type = AlarmIncidentEvent.TYPE_WAKE_CONFIRM,
                                            status = AlarmIncidentEvent.STATUS_REQUESTED,
                                            reasonCode = "WAKE_CHECK_WAITING_ENQUEUED",
                                            source = "AlarmService",
                                            alarmId = committedSession.alarmId,
                                            fireId = committedSession.fireId,
                                            scheduledAt = committedSession.canonicalBaseTriggerMs
                                        )
                                    }
                                    is com.sysadmindoc.alarmclock.worker.WakeConfirmWorker.CanonicalEnqueueOutcome.Failed,
                                    is com.sysadmindoc.alarmclock.worker.WakeConfirmWorker.CanonicalEnqueueOutcome.Blocked -> {
                                        val failureReason = if (primaryEnqueue is com.sysadmindoc.alarmclock.worker.WakeConfirmWorker.CanonicalEnqueueOutcome.Failed) {
                                            primaryEnqueue.reason
                                        } else {
                                            (primaryEnqueue as com.sysadmindoc.alarmclock.worker.WakeConfirmWorker.CanonicalEnqueueOutcome.Blocked).reason
                                        }
                                        recordIncidentAsync(
                                            type = AlarmIncidentEvent.TYPE_WAKE_CONFIRM,
                                            status = AlarmIncidentEvent.STATUS_FAILED,
                                            reasonCode = "WAKE_CHECK_WAIT_ENQUEUE_FAILED_$failureReason",
                                            source = "AlarmService",
                                            alarmId = committedSession.alarmId,
                                            fireId = committedSession.fireId,
                                            scheduledAt = committedSession.canonicalBaseTriggerMs
                                        )

                                        // KNO-42 P1-A2: Recover registration from persistent session via KNO-162/165
                                        val recoveryOutcome = com.sysadmindoc.alarmclock.worker.WakeConfirmWorker.recoverCanonicalWakeCheckWait(
                                            context = applicationContext,
                                            session = committedSession,
                                            nowWallMs = waitNowWallMs,
                                            bridgeAuthority = activeBridge.activeAuthorityIfEnabled()
                                        )
                                        lastCanonicalWakeCheckWaitOutcome = recoveryOutcome
                                        when (recoveryOutcome) {
                                            is com.sysadmindoc.alarmclock.worker.WakeConfirmWorker.CanonicalEnqueueOutcome.Enqueued,
                                            is com.sysadmindoc.alarmclock.worker.WakeConfirmWorker.CanonicalEnqueueOutcome.RecoveryRegistered -> {
                                                recordIncidentAsync(
                                                    type = AlarmIncidentEvent.TYPE_WAKE_CONFIRM,
                                                    status = AlarmIncidentEvent.STATUS_REQUESTED,
                                                    reasonCode = "WAKE_CHECK_WAITING_RECOVERED",
                                                    source = "AlarmService",
                                                    alarmId = committedSession.alarmId,
                                                    fireId = committedSession.fireId,
                                                    scheduledAt = committedSession.canonicalBaseTriggerMs
                                                )
                                            }
                                            is com.sysadmindoc.alarmclock.worker.WakeConfirmWorker.CanonicalEnqueueOutcome.Blocked -> {
                                                recordIncidentAsync(
                                                    type = AlarmIncidentEvent.TYPE_WAKE_CONFIRM,
                                                    status = AlarmIncidentEvent.STATUS_FAILED,
                                                    reasonCode = "WAKE_CHECK_WAIT_RECOVERY_BLOCKED_${recoveryOutcome.reason}",
                                                    source = "AlarmService",
                                                    alarmId = committedSession.alarmId,
                                                    fireId = committedSession.fireId,
                                                    scheduledAt = committedSession.canonicalBaseTriggerMs
                                                )
                                            }
                                            is com.sysadmindoc.alarmclock.worker.WakeConfirmWorker.CanonicalEnqueueOutcome.Failed -> {
                                                recordIncidentAsync(
                                                    type = AlarmIncidentEvent.TYPE_WAKE_CONFIRM,
                                                    status = AlarmIncidentEvent.STATUS_FAILED,
                                                    reasonCode = "WAKE_CHECK_WAIT_RECOVERY_FAILED_${recoveryOutcome.reason}",
                                                    source = "AlarmService",
                                                    alarmId = committedSession.alarmId,
                                                    fireId = committedSession.fireId,
                                                    scheduledAt = committedSession.canonicalBaseTriggerMs
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        } finally {
                            testOnDismissActionCompletionLatch?.complete(Unit)
                        }
                    }
                    return START_NOT_STICKY
                }
                answerForegroundStart()
                val currentGen = currentGeneration()
                val active = getPersistedActiveAlarmSnapshot()
                val isRestart = (currentAlarmId == -1L)
                val decision = AlarmServiceAdmissionPolicy.classifyAction(currentGen, incomingGen, isRestart, active)

                when (decision) {
                    ActionAdmissionDecision.REJECT_INCOMPLETE -> {
                        Log.w(TAG, "Rejecting incomplete/invalid ACTION_DISMISS intent")
                        recordIncidentAsync(
                            type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                            status = AlarmIncidentEvent.STATUS_FAILED,
                            reasonCode = "INCOMPLETE_DISMISS_ACTION_REJECTED",
                            source = "AlarmService"
                        )
                        testOnDismissActionCompletionLatch?.complete(Unit)
                        stopSelfIfIdle(startId)
                        return START_NOT_STICKY
                    }
                    ActionAdmissionDecision.REJECT_STALE -> {
                        Log.w(TAG, "Rejecting stale ACTION_DISMISS for $incomingGen")
                        recordIncidentAsync(
                            type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                            status = AlarmIncidentEvent.STATUS_FAILED,
                            reasonCode = "STALE_DISMISS_GENERATION_MISMATCH",
                            source = "AlarmService"
                        )
                        testOnDismissActionCompletionLatch?.complete(Unit)
                        stopSelfIfIdle(startId)
                        return START_NOT_STICKY
                    }
                    ActionAdmissionDecision.REJECT_RESTART_NO_EVIDENCE -> {
                        if (!preferencesManager.isSettingsLoaded) {
                            serviceScope.launch {
                                try {
                                    val loadedSettings = preferencesManager.getCurrentSettings()
                                    val savedId = loadedSettings.activeAlarmId
                                    val loadedActive = if (savedId != null && savedId > 0L && loadedSettings.activeAlarmScheduledAt > 0L && loadedSettings.activeAlarmFireId.isNotBlank()) {
                                        val gen = AlarmGeneration(savedId, loadedSettings.activeAlarmScheduledAt, loadedSettings.activeAlarmFireId)
                                        if (AlarmServiceCallbackPolicy.defaultTracker.isFinalized(gen)) null
                                        else ActiveAlarmSnapshot(
                                            alarmId = savedId,
                                            scheduledAt = loadedSettings.activeAlarmScheduledAt,
                                            fireId = loadedSettings.activeAlarmFireId,
                                            firedAt = loadedSettings.activeAlarmFiredAt,
                                            state = loadedSettings.activeAlarmState,
                                            refireAt = loadedSettings.activeAlarmRefireAt
                                        )
                                    } else null

                                    val asyncDecision = AlarmServiceAdmissionPolicy.classifyAction(
                                        current = null,
                                        incoming = incomingGen,
                                        isRestart = true,
                                        activeEvidence = loadedActive
                                    )

                                    withContext(Dispatchers.Main.immediate) {
                                        if (currentGeneration() != null) {
                                            Log.i(TAG, "Aborting cold-start restart dismiss for $incomingGen: generation changed")
                                            return@withContext
                                        }
                                        if (asyncDecision == ActionAdmissionDecision.ADMIT_RESTART && loadedActive != null && incomingGen != null) {
                                            if (loadedActive.state == "SNOOZED" || isUiSuppressedAsSnoozed(incomingGen)) {
                                                Log.i(TAG, "Rejecting cold-start ACTION_DISMISS for already-SNOOZED $incomingGen")
                                                recordIncidentAsync(
                                                    type = AlarmIncidentEvent.TYPE_USER_ACTION,
                                                    status = AlarmIncidentEvent.STATUS_SKIPPED,
                                                    reasonCode = "DISMISS_REJECTED_ALREADY_SNOOZED",
                                                    source = "AlarmService",
                                                    alarmId = incomingGen.alarmId,
                                                    fireId = incomingGen.fireId,
                                                    scheduledAt = incomingGen.scheduledAt
                                                )
                                                stopSelfIfIdle(startId)
                                                return@withContext
                                            }
                                            if (!coldStartClaimedGenerations.add(incomingGen)) {
                                                Log.i(TAG, "Aborting cold-start restart dismiss for $incomingGen: generation already claimed")
                                                return@withContext
                                            }
                                            val acceptedGen = incomingGen
                                            markActionUiClosing(acceptedGen, "CLOSING_DISMISS")
                                            clearFallbackPosted(acceptedGen)
                                            val alarmId = acceptedGen.alarmId
                                            currentAlarmId = loadedActive.alarmId
                                            currentScheduledAt = loadedActive.scheduledAt
                                            currentFireId = loadedActive.fireId
                                            activeAlarm.set(loadedActive)
                                            currentSnoozeCount = readPersistedSnoozeCount(alarmId)
                                            val intentFiredAt = intent.getLongExtra(EXTRA_FIRED_AT, 0L)
                                            alarmFiredAt = if (intentFiredAt > 0L) intentFiredAt else loadedActive.firedAt

                                            val challengeRetryCount = intent.getIntExtra(EXTRA_CHALLENGE_RETRY_COUNT, 0).coerceAtLeast(0)
                                            val challengeSolveTimeMs = intent.getLongExtra(EXTRA_CHALLENGE_SOLVE_TIME_MS, 0L).coerceAtLeast(0L)

                                            testColdStartDismissCount.incrementAndGet()
                                            dismissAlarm(
                                                alarmId = alarmId,
                                                acceptedGen = acceptedGen,
                                                challengeRetryCount = challengeRetryCount,
                                                challengeSolveTimeMs = challengeSolveTimeMs
                                            )
                                        } else {
                                            Log.w(TAG, "Rejecting ACTION_DISMISS on cold-start restarted service after DataStore read for $incomingGen")
                                            recordIncidentAsync(
                                                type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                                                status = AlarmIncidentEvent.STATUS_FAILED,
                                                reasonCode = "RESTART_DISMISS_REJECTED_NO_ACTIVE_EVIDENCE",
                                                source = "AlarmService"
                                            )
                                            stopSelfIfIdle(startId)
                                        }
                                    }
                                } catch (e: Exception) {
                                    Log.e(TAG, "Failed cold-start restart dismiss for $incomingGen", e)
                                    stopSelfIfIdle(startId)
                                } finally {
                                    testColdStartAdmissionCompletionLatch?.complete(Unit)
                                    testColdStartAdmissionCompletionCallback?.invoke()
                                    testOnDismissActionCompletionLatch?.complete(Unit)
                                }
                            }
                            return START_STICKY
                        }
                        Log.w(TAG, "Rejecting ACTION_DISMISS on restarted service for $incomingGen: no matching persisted active evidence.")
                        recordIncidentAsync(
                            type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                            status = AlarmIncidentEvent.STATUS_FAILED,
                            reasonCode = "RESTART_DISMISS_REJECTED_NO_ACTIVE_EVIDENCE",
                            source = "AlarmService"
                        )
                        testOnDismissActionCompletionLatch?.complete(Unit)
                        stopSelfIfIdle(startId)
                        return START_NOT_STICKY
                    }
                    ActionAdmissionDecision.ADMIT_RESTART -> {
                        val acceptedGen = incomingGen!!
                        if (isAlreadySnoozedForDismiss(acceptedGen, active)) {
                            Log.i(TAG, "Rejecting ACTION_DISMISS on restart for already-SNOOZED $acceptedGen")
                            recordIncidentAsync(
                                type = AlarmIncidentEvent.TYPE_USER_ACTION,
                                status = AlarmIncidentEvent.STATUS_SKIPPED,
                                reasonCode = "DISMISS_REJECTED_ALREADY_SNOOZED",
                                source = "AlarmService",
                                alarmId = acceptedGen.alarmId,
                                fireId = acceptedGen.fireId,
                                scheduledAt = acceptedGen.scheduledAt
                            )
                            testOnDismissActionCompletionLatch?.complete(Unit)
                            stopSelfIfIdle(startId)
                            return START_NOT_STICKY
                        }
                        markActionUiClosing(acceptedGen, "CLOSING_DISMISS")
                        clearFallbackPosted(acceptedGen)
                        val alarmId = acceptedGen.alarmId
                        currentAlarmId = active!!.alarmId
                        currentScheduledAt = active.scheduledAt
                        currentFireId = active.fireId
                        currentSnoozeCount = readPersistedSnoozeCount(alarmId)
                        val intentFiredAt = intent.getLongExtra(EXTRA_FIRED_AT, 0L)
                        alarmFiredAt = if (intentFiredAt > 0L) intentFiredAt else active.firedAt

                        val challengeRetryCount = intent.getIntExtra(EXTRA_CHALLENGE_RETRY_COUNT, 0).coerceAtLeast(0)
                        val challengeSolveTimeMs = intent.getLongExtra(EXTRA_CHALLENGE_SOLVE_TIME_MS, 0L).coerceAtLeast(0L)

                        serviceScope.launch {
                            try {
                                dismissAlarm(
                                    alarmId = alarmId,
                                    acceptedGen = acceptedGen,
                                    challengeRetryCount = challengeRetryCount,
                                    challengeSolveTimeMs = challengeSolveTimeMs
                                )
                            } finally {
                                testOnDismissActionCompletionLatch?.complete(Unit)
                            }
                        }
                    }
                    ActionAdmissionDecision.ADMIT_EXACT_MATCH -> {
                        val acceptedGen = incomingGen!!
                        if (isAlreadySnoozedForDismiss(acceptedGen, active)) {
                            Log.i(TAG, "Rejecting ACTION_DISMISS for already-SNOOZED $acceptedGen")
                            recordIncidentAsync(
                                type = AlarmIncidentEvent.TYPE_USER_ACTION,
                                status = AlarmIncidentEvent.STATUS_SKIPPED,
                                reasonCode = "DISMISS_REJECTED_ALREADY_SNOOZED",
                                source = "AlarmService",
                                alarmId = acceptedGen.alarmId,
                                fireId = acceptedGen.fireId,
                                scheduledAt = acceptedGen.scheduledAt
                            )
                            testOnDismissActionCompletionLatch?.complete(Unit)
                            stopSelfIfIdle(startId)
                            return START_NOT_STICKY
                        }
                        markActionUiClosing(acceptedGen, "CLOSING_DISMISS")
                        clearFallbackPosted(acceptedGen)
                        val alarmId = acceptedGen.alarmId
                        val challengeRetryCount = intent.getIntExtra(EXTRA_CHALLENGE_RETRY_COUNT, 0).coerceAtLeast(0)
                        val challengeSolveTimeMs = intent.getLongExtra(EXTRA_CHALLENGE_SOLVE_TIME_MS, 0L).coerceAtLeast(0L)
                        val intentFiredAt = intent.getLongExtra(EXTRA_FIRED_AT, 0L)
                        if (intentFiredAt > 0L) alarmFiredAt = intentFiredAt

                        serviceScope.launch {
                            try {
                                dismissAlarm(
                                    alarmId = alarmId,
                                    acceptedGen = acceptedGen,
                                    challengeRetryCount = challengeRetryCount,
                                    challengeSolveTimeMs = challengeSolveTimeMs
                                )
                            } finally {
                                testOnDismissActionCompletionLatch?.complete(Unit)
                            }
                        }
                    }
                }
            }
        }
        stopSelfIfIdle(startId)
        return START_NOT_STICKY
        } catch (t: Throwable) {
            stopSelfIfIdle(startId)
            throw t
        }
    }

    private sealed interface StartCandidateValidation {
        data class Valid(val alarm: Alarm) : StartCandidateValidation
        data class Rejected(
            val reasonCode: String,
            val isStaleFireRejection: Boolean = false
        ) : StartCandidateValidation
    }

    private fun admitNewStartSync(
        startGen: AlarmGeneration,
        incomingWakeConfirmRefireCount: Int,
        incomingClaimNonce: String?,
        incomingUnlockedClaimNonce: String? = null
    ) {
        val alarmId = startGen.alarmId
        val scheduledAt = startGen.scheduledAt
        val fireId = startGen.fireId

        // A different alarm still mid-ring is being preempted
        val preemptedAlarmId = currentAlarmId
        val preemptedUnlockedNonce = currentUnlockedClaimNonce
        val preemptedUnlockedScheduledAt = currentScheduledAt
        val preemptedUnlockedRefireCount = currentWakeConfirmRefireCount
        if (preemptedAlarmId != -1L && preemptedAlarmId != alarmId) {
            val preemptedScheduledAt = currentScheduledAt
            val preemptedFiredAt = alarmFiredAt
            val preemptedSnoozeCount = currentSnoozeCount
            val preemptedFireId = currentFireId
            val preemptedGen = AlarmGeneration(preemptedAlarmId, preemptedScheduledAt, preemptedFireId)
            preemptionPersistenceScope.launch {
                if (!preemptedUnlockedNonce.isNullOrBlank() && preemptedUnlockedScheduledAt > 0L) {
                    withContext(Dispatchers.IO) {
                        com.sysadmindoc.alarmclock.directboot.DirectBootLegacyClaimStore.completeAndRetireUnlockedTerminal(
                            this@AlarmService,
                            OutputOccurrenceKey(preemptedAlarmId, preemptedUnlockedScheduledAt, preemptedUnlockedRefireCount),
                            preemptedUnlockedNonce,
                            LegacyTerminalOutcome.CONSUMED_PREEMPTED
                        )
                    }
                }
                finalizePreemptedAlarm(
                    preemptedGen = preemptedGen,
                    firedAt = preemptedFiredAt,
                    snoozeCount = preemptedSnoozeCount
                )
            }
        }
        // Cancel any prior auto-silence/fade jobs before starting new alarm
        val preemptedGen = currentGeneration()
        if (preemptedGen != null && preemptedGen.isValid && !preemptedGen.matches(startGen)) {
            cancelGuardianWork(preemptedGen.alarmId, preemptedGen.scheduledAt)
        }
        autoSilenceJob?.cancel()
        volumeJob?.cancel()
        stopAlarmPlayback(preemptedGen)
        val priorSnapshot = activeAlarm.get()
        val persistedSnoozeCount = readPersistedSnoozeCount(alarmId)
        isCurrentStartSnoozeRefire = (priorSnapshot != null &&
            priorSnapshot.alarmId == alarmId &&
            priorSnapshot.state == "SNOOZED" &&
            priorSnapshot.refireAt == scheduledAt) || persistedSnoozeCount > 0
        currentAlarmId = alarmId
        currentScheduledAt = scheduledAt
        currentFireId = fireId
        currentAlarmDbGeneration = 0
        alarmFiredAt = System.currentTimeMillis()
        clearUiSuppressionForNewStart(startGen)
        updateActiveAlarm(ActiveAlarmSnapshot(
            alarmId = alarmId,
            scheduledAt = scheduledAt,
            fireId = fireId,
            firedAt = alarmFiredAt,
            state = "FIRING"
        ), targetGen = startGen)
        currentSnoozeCount = persistedSnoozeCount
        currentWakeConfirmRefireCount = incomingWakeConfirmRefireCount
        currentClaimNonce = incomingClaimNonce
        currentUnlockedClaimNonce = incomingUnlockedClaimNonce
        recordIncidentAsync(
            type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
            status = AlarmIncidentEvent.STATUS_RECEIVED,
            reasonCode = "START_COMMAND_RECEIVED",
            source = "AlarmService"
        )
        activateAlarmMediaSession("START_COMMAND")
        startForegroundWithPlaceholder(startGen, alarmFiredAt)
    }

    private suspend fun validateIncomingStartCandidate(
        startGen: AlarmGeneration,
        wakeConfirmRefireCount: Int,
        incomingRestoreEpoch: Long,
        incomingIsQuick: Boolean?,
        incomingExpectedGeneration: Int,
        enforceWakeConfirmGenerationFence: Boolean = false
    ): StartCandidateValidation {
        val alarmId = startGen.alarmId
        val alarm = withContext(Dispatchers.IO) {
            repository.getById(alarmId)?.sanitized()
        } ?: return StartCandidateValidation.Rejected("ALARM_ROW_MISSING")

        if (wakeConfirmRefireCount !in 0..WakeConfirmWorker.MAX_REFIRES) {
            return StartCandidateValidation.Rejected("WAKE_CONFIRM_REFIRE_OUT_OF_BOUNDS")
        }

        if (!alarm.isEnabled) {
            val oneShotRefireAuthorized = !alarm.isRecurringSchedule &&
                wakeConfirmRefireCount in 1..WakeConfirmWorker.MAX_REFIRES &&
                withContext(Dispatchers.IO) {
                    WakeConfirmOccurrenceStore.isRefireServiceStartAuthorized(
                        context = this@AlarmService,
                        alarmId = alarmId,
                        scheduledAt = startGen.scheduledAt,
                        refireCount = wakeConfirmRefireCount,
                        isRecurringSchedule = alarm.isRecurringSchedule
                    )
                }
            if (!oneShotRefireAuthorized) {
                return StartCandidateValidation.Rejected("ALARM_DISABLED_START_REJECTED")
            }
        } else if (enforceWakeConfirmGenerationFence && wakeConfirmRefireCount in 1..WakeConfirmWorker.MAX_REFIRES) {
            val refireLineageAuthorized = withContext(Dispatchers.IO) {
                WakeConfirmOccurrenceStore.isRefireAuthorizedForGate(
                    context = this@AlarmService,
                    alarmId = alarmId,
                    scheduledAt = startGen.scheduledAt,
                    refireCount = wakeConfirmRefireCount
                )
            }
            if (!refireLineageAuthorized) {
                return StartCandidateValidation.Rejected("WAKE_CONFIRM_REFIRE_NOT_AUTHORIZED")
            }
        }

        if (wakeConfirmRefireCount in 1..WakeConfirmWorker.MAX_REFIRES &&
            (incomingRestoreEpoch > 0L || enforceWakeConfirmGenerationFence)
        ) {
            val staleRefireReason = withContext(Dispatchers.IO) {
                val epochResult = WakeConfirmOccurrenceStore.readRestoreEpoch(repository.database)
                if (epochResult is WakeConfirmOccurrenceStore.RestoreEpochReadResult.ReadError) {
                    return@withContext "RESTORE_EPOCH_UNREADABLE"
                }
                val metaEpoch = (epochResult as? WakeConfirmOccurrenceStore.RestoreEpochReadResult.Present)?.epoch ?: 0L
                val rec = WakeConfirmOccurrenceStore.findRecord(this@AlarmService, alarmId, startGen.scheduledAt)
                when {
                    WakeConfirmOccurrenceStore.isOccurrenceConfirmedInCe(this@AlarmService, alarmId, startGen.scheduledAt) ->
                        "WAKE_CONFIRM_ALREADY_CONFIRMED"
                    enforceWakeConfirmGenerationFence &&
                        (rec == null || !rec.parentDismissed || !rec.wakeConfirmEnabled || rec.confirmed || rec.cancelled) ->
                        "WAKE_CONFIRM_LINEAGE_TERMINAL"
                    enforceWakeConfirmGenerationFence &&
                        rec != null &&
                        rec.fireId.isNotBlank() &&
                        startGen.fireId.isNotBlank() &&
                        rec.fireId != startGen.fireId ->
                        "STALE_FIRE_ID"
                    enforceWakeConfirmGenerationFence &&
                        rec != null &&
                        rec.expectedGeneration > 0 &&
                        !alarm.isQuickAlarm &&
                        alarm.generation != rec.expectedGeneration ->
                        "STALE_GENERATION"
                    enforceWakeConfirmGenerationFence &&
                        rec != null &&
                        rec.restoreEpoch >= 0L &&
                        rec.restoreEpoch != metaEpoch ->
                        "STALE_RESTORE_EPOCH"
                    incomingRestoreEpoch > 0L &&
                        (epochResult is WakeConfirmOccurrenceStore.RestoreEpochReadResult.Absent ||
                            (metaEpoch > 0L && incomingRestoreEpoch != metaEpoch)) ->
                        "STALE_RESTORE_EPOCH"
                    enforceWakeConfirmGenerationFence &&
                        incomingExpectedGeneration > 0 &&
                        !alarm.isQuickAlarm &&
                        alarm.generation != incomingExpectedGeneration ->
                        "STALE_GENERATION"
                    else -> null
                }
            }
            if (staleRefireReason != null) {
                return StartCandidateValidation.Rejected(
                    reasonCode = "STALE_FIRE_REJECTED_$staleRefireReason",
                    isStaleFireRejection = true
                )
            }
        }

        if (wakeConfirmRefireCount == 0) {
            val staleFireReason = withContext(Dispatchers.IO) {
                val diskState = com.sysadmindoc.alarmclock.data.backup.RestoreJournalCoordinator.readVerifiedDiskState(this@AlarmService)
                val epochResult = WakeConfirmOccurrenceStore.readRestoreEpoch(repository.database)
                if (incomingRestoreEpoch > 0L &&
                    epochResult is WakeConfirmOccurrenceStore.RestoreEpochReadResult.ReadError
                ) {
                    return@withContext "RESTORE_EPOCH_UNREADABLE"
                }
                val metaEpoch = (epochResult as? WakeConfirmOccurrenceStore.RestoreEpochReadResult.Present)?.epoch ?: 0L
                when {
                    diskState is com.sysadmindoc.alarmclock.data.backup.JournalDiskState.InvalidOrBlocked ||
                        (diskState is com.sysadmindoc.alarmclock.data.backup.JournalDiskState.Verified &&
                            diskState.phase == com.sysadmindoc.alarmclock.data.backup.RestoreJournalCoordinator.PHASE_PREPARED) ->
                        "RESTORE_PREPARED_FENCE"
                    incomingIsQuick != null && incomingIsQuick != alarm.isQuickAlarm ->
                        "ALARM_KIND_MISMATCH"
                    incomingRestoreEpoch > 0L && metaEpoch > 0L && incomingRestoreEpoch != metaEpoch ->
                        "STALE_RESTORE_EPOCH"
                    incomingExpectedGeneration > 0 && !alarm.isQuickAlarm && alarm.generation != incomingExpectedGeneration ->
                        "STALE_GENERATION"
                    incomingRestoreEpoch <= 0L &&
                        !alarm.isQuickAlarm &&
                        diskState !is com.sysadmindoc.alarmclock.data.backup.JournalDiskState.Absent &&
                        alarm.nextTriggerTime > 0L &&
                        startGen.scheduledAt > 0L &&
                        alarm.nextTriggerTime != startGen.scheduledAt ->
                        "STALE_TRIGGER_DURING_PENDING_JOURNAL"
                    else -> null
                }
            }
            if (staleFireReason != null) {
                return StartCandidateValidation.Rejected(
                    reasonCode = "STALE_FIRE_REJECTED_$staleFireReason",
                    isStaleFireRejection = true
                )
            }
            if (currentSnoozeCount == 0 && firesInLeftZone(alarm, startGen.scheduledAt)) {
                return StartCandidateValidation.Rejected(
                    reasonCode = "STALE_FIRE_REJECTED_LEFT_TIME_ZONE",
                    isStaleFireRejection = true
                )
            }
        }

        return StartCandidateValidation.Valid(alarm)
    }

    /** Any doubt rings: silence needs a later reservation that is already in place. */
    private suspend fun firesInLeftZone(alarm: Alarm, scheduledAt: Long): Boolean = try {
        // A thread that waits for the database cannot be cancelled. The check runs in the scope of the service, so that
        // the limit ends the waiting here in any case; the cancelled check rolls back when it gets the database.
        val check = serviceScope.async(Dispatchers.IO) { alarmScheduler.replaceFireOfLeftZone(alarm, scheduledAt) }
        try {
            withTimeoutOrNull(LEFT_ZONE_CHECK_TIMEOUT_MS) { check.await() }
                ?: false.also { alarmScheduler.leftZoneFireRings(alarm.id, scheduledAt) }
        } finally {
            check.cancel()
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "Time zone check failed for alarm ${alarm.id}; ringing", e)
        false
    }

    /**
     * A one-time alarm is switched off after it rang. When its definition was replaced while it was ringing (the
     * calendar sync moves its alarm to the next day), the new definition has its own reservation and must stay on.
     */
    private suspend fun completeFiredOccurrence(alarmId: Long, firedGen: AlarmGeneration) {
        val rung = rungDefinitions[alarmId]?.takeIf { it.first.matches(firedGen) }?.second ?: 0
        if (rung > 0) {
            val current = repository.getById(alarmId)
            if (current != null && !current.isRecurringSchedule && current.generation > rung && current.isEnabled) {
                Log.i(TAG, "Alarm $alarmId was redefined while ringing; keeping its new schedule")
                return
            }
        }
        alarmScheduler.handleAlarmFired(alarmId, firedGen.scheduledAt)
    }

    private suspend fun retireTerminalClaimOnAction(
        key: OutputOccurrenceKey,
        outcome: LegacyTerminalOutcome,
        activeNonce: String?,
        unlockedNonce: String?,
        wakeConfirm: WakeConfirmLineage? = null,
        canonicalSessionWitness: AlarmSessionEntity? = null,
        priorTargetRefireEpochMs: Long = 0L
    ) {
        val activeBridge = resolveActiveSessionBridge()
        var retiredKey = key
        val retired: Boolean = withContext(NonCancellable + Dispatchers.IO) {
            val gate = getGate()
            if (gate.isEnabled && activeNonce != null) {
                val res = gate.completeTerminal(
                    context = this@AlarmService,
                    key = key,
                    activeNonce = activeNonce,
                    outcome = outcome,
                    wakeConfirm = wakeConfirm
                )
                if (res is OutputAuthorizationResult.Authorized && wakeConfirm == null) {
                    com.sysadmindoc.alarmclock.directboot.DirectBootLegacyClaimStore.retireCompletedLegacyClaim(
                        context = this@AlarmService,
                        key = key
                    ) is com.sysadmindoc.alarmclock.directboot.LegacyClaimRetirementResult.Retired
                } else {
                    false
                }
            } else if (!gate.isEnabled && !unlockedNonce.isNullOrBlank()) {
                com.sysadmindoc.alarmclock.directboot.DirectBootLegacyClaimStore.completeAndRetireUnlockedTerminal(
                    context = this@AlarmService,
                    key = key,
                    expectedNonce = unlockedNonce,
                    outcome = outcome
                )
            } else if (!gate.isEnabled && canonicalSessionWitness != null && wakeConfirm == null) {
                val directWitness = buildCanonicalUnlockedClaimWitness(
                    session = canonicalSessionWitness,
                    targetScheduledAt = key.scheduledAt,
                    refireCount = key.refireCount,
                    priorTargetRefireEpochMs = priorTargetRefireEpochMs,
                    expectedOutcome = outcome
                )
                val (targetKey, witness) = if (directWitness != null) {
                    key to directWitness
                } else if (canonicalSessionWitness.snoozeCount > 0) {
                    val snoozeBindings = parseSnapshotFromSession(canonicalSessionWitness)
                        ?.unlockedClaimBindings
                        .orEmpty()
                        .filter {
                            it.alarmId == key.alarmId &&
                                it.refireCount == key.refireCount &&
                                it.scheduledAtMs > canonicalSessionWitness.canonicalBaseTriggerMs
                        }
                    if (snoozeBindings.size == 1) {
                        val altKey = key.copy(scheduledAt = snoozeBindings.single().scheduledAtMs)
                        val altWitness = buildCanonicalUnlockedClaimWitness(
                            session = canonicalSessionWitness,
                            targetScheduledAt = altKey.scheduledAt,
                            refireCount = altKey.refireCount,
                            priorTargetRefireEpochMs = priorTargetRefireEpochMs,
                            expectedOutcome = outcome
                        )
                        altKey to altWitness
                    } else {
                        key to null
                    }
                } else {
                    key to null
                }
                if (witness != null) {
                    retiredKey = targetKey
                    com.sysadmindoc.alarmclock.directboot.DirectBootLegacyClaimStore
                        .completeAndRetireRecoveredUnlockedTerminalWithCanonicalWitness(
                            context = this@AlarmService,
                            key = targetKey,
                            witness = witness,
                            outcome = outcome
                        )
                } else {
                    false
                }
            } else {
                false
            }
        }
        if (retired && canonicalSessionWitness != null && activeBridge != null) {
            withContext(NonCancellable) {
                activeBridge.pruneRetiredUnlockedClaimBindings(
                    sessionId = canonicalSessionWitness.sessionId,
                    retiredKeys = setOf(retiredKey)
                )
            }
        }
    }

    private suspend fun resolveActiveOccurrenceScheduledAt(session: AlarmSessionEntity): Long {
        if (session.snoozeCount <= 0) {
            return session.canonicalBaseTriggerMs
        }
        val boundSnoozeTrigger = parseSnapshotFromSession(session)
            ?.unlockedClaimBindings
            .orEmpty()
            .lastOrNull {
                it.alarmId == session.alarmId &&
                    it.scheduledAtMs > session.canonicalBaseTriggerMs
            }
            ?.scheduledAtMs
        if (boundSnoozeTrigger != null && boundSnoozeTrigger > 0L) {
            return boundSnoozeTrigger
        }
        if (session.refireEpochMs > session.canonicalBaseTriggerMs) {
            return session.refireEpochMs
        }
        val intentSnoozeTrigger = try {
            repository.database.durableOperationIntentDao()
                .getIntentsByAlarmId(session.alarmId)
                .filter {
                    it.operationKind == "SNOOZE" &&
                        it.incarnationId == session.sessionId &&
                        (it.candidateSnoozeAt ?: 0L) > session.canonicalBaseTriggerMs
                }
                .maxByOrNull { it.operationEpoch }
                ?.candidateSnoozeAt
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }
        return intentSnoozeTrigger?.takeIf { it > 0L } ?: session.canonicalBaseTriggerMs
    }

    private suspend fun buildCanonicalUnlockedClaimWitness(
        session: AlarmSessionEntity,
        targetScheduledAt: Long,
        refireCount: Int = 0,
        priorTargetRefireEpochMs: Long = 0L,
        expectedOutcome: LegacyTerminalOutcome
    ): com.sysadmindoc.alarmclock.directboot.DirectBootLegacyClaimStore.CanonicalUnlockedClaimWitness? {
        if (session.sessionId.isBlank() ||
            session.admissionKey.isBlank() ||
            session.fireId.isBlank() ||
            session.alarmId <= 0L ||
            session.canonicalBaseTriggerMs <= 0L ||
            targetScheduledAt <= 0L ||
            refireCount !in 0..WakeConfirmWorker.MAX_REFIRES
        ) {
            return null
        }
        val isTerminalCompleted = session.sessionState == AlarmSessionState.COMPLETED.name
        val isSnoozedSession = session.sessionState == AlarmSessionState.SNOOZED.name &&
            expectedOutcome == LegacyTerminalOutcome.CONSUMED_SNOOZED
        if (!isTerminalCompleted && !isSnoozedSession) {
            return null
        }
        if (com.sysadmindoc.alarmclock.data.backup.RestoreJournalCoordinator.hasUnresolvedJournalFile(this@AlarmService)) {
            return null
        }
        val snapshot = parseSnapshotFromSession(session) ?: return null
        val isQuick = session.originKind.equals("QUICK", ignoreCase = true) ||
            snapshot.kind == "QUICK"
        val expectedOrigin = if (isQuick) "QUICK" else "NORMAL"
        val expectedBindingGeneration = if (isQuick) 0 else session.generation
        val matchingBindings = snapshot.unlockedClaimBindings.orEmpty().filter { binding ->
            binding.alarmId == session.alarmId &&
                binding.scheduledAtMs == targetScheduledAt &&
                binding.refireCount == refireCount &&
                binding.claimNonce.isNotBlank() &&
                binding.restoreEpoch > 0L &&
                binding.generation == expectedBindingGeneration &&
                binding.originKind.equals(expectedOrigin, ignoreCase = true)
        }
        if (matchingBindings.size != 1) {
            return null
        }
        val binding = matchingBindings.single()

        val authorityDao = repository.database.scheduleAuthorityDao()
        val metaEpoch = try {
            authorityDao.getMetaById(1)?.restoreEpoch
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (_: Throwable) {
            return null
        }
        if (metaEpoch == null || metaEpoch <= 0L || metaEpoch != binding.restoreEpoch) {
            return null
        }
        if (!isQuick) {
            val auth = try {
                authorityDao.getAuthorityByAlarmId(session.alarmId)
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (_: Throwable) {
                return null
            }
            if (auth != null && (
                    auth.restoreEpoch != metaEpoch ||
                        auth.reconcileState == "QUARANTINE" ||
                        auth.instanceToken.isBlank()
                    )
            ) {
                return null
            }
        }

        val hasNoOtherActiveSession = try {
            repository.database.alarmSessionDao()
                .getNonCompletedSessionsDesc()
                .none { it.alarmId == session.alarmId && it.sessionId != session.sessionId }
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (_: Throwable) {
            return null
        }
        if (!hasNoOtherActiveSession) {
            return null
        }
        val provenSnoozeTriggers = mutableSetOf<Long>().apply {
            if (priorTargetRefireEpochMs > 0L) add(priorTargetRefireEpochMs)
            if (session.refireEpochMs > 0L) add(session.refireEpochMs)
        }
        if (targetScheduledAt != session.canonicalBaseTriggerMs && targetScheduledAt !in provenSnoozeTriggers) {
            val intents = try {
                repository.database.durableOperationIntentDao().getIntentsByAlarmId(session.alarmId)
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (_: Throwable) {
                return null
            }
            for (intent in intents) {
                if (intent.operationKind == "SNOOZE" && intent.incarnationId == session.sessionId) {
                    intent.candidateSnoozeAt?.takeIf { it > 0L }?.let { provenSnoozeTriggers.add(it) }
                }
            }
        }
        if (targetScheduledAt != session.canonicalBaseTriggerMs && targetScheduledAt !in provenSnoozeTriggers) {
            return null
        }
        val alarm = repository.getById(session.alarmId)?.sanitized()
        val alarmRowRearmed = alarm != null && alarm.isEnabled && run {
            val currentTrigger = if (alarm.isQuickAlarm) alarm.quickTriggerEpochMs else alarm.nextTriggerTime
            (currentTrigger == targetScheduledAt &&
                (alarm.generation != session.generation || alarm.revision != session.revision)) ||
                (!isQuick && alarm.generation != session.generation)
        }
        val occRearmed = try {
            val sessionTerminalAnchor = session.completedAtEpochMs ?: session.updatedAtEpochMs
            repository.database.issuedOccurrenceDao()
                .getOccurrencesByAlarmAndScheduledAt(session.alarmId, targetScheduledAt)
                .any { occ ->
                    (occ.status == com.sysadmindoc.alarmclock.data.local.entity.IssuedOccurrence.STATUS_PREPARED ||
                        occ.status == com.sysadmindoc.alarmclock.data.local.entity.IssuedOccurrence.STATUS_ISSUED ||
                        occ.status == com.sysadmindoc.alarmclock.data.local.entity.IssuedOccurrence.STATUS_ADMITTED) &&
                        occ.authorityInstanceToken != session.admissionKey &&
                        (
                            (occ.alarmGeneration > 0 && occ.alarmGeneration != session.generation) ||
                                (occ.definitionRevision > 0L && occ.definitionRevision != session.revision.toLong()) ||
                                occ.createdAt > sessionTerminalAnchor
                            )
                }
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (_: Throwable) {
            return null
        }
        val boundRestoreEpoch = binding.restoreEpoch
        val boundAlarmId = session.alarmId
        val boundIsQuick = isQuick
        val liveCeAuthorityFence: () -> Boolean = {
            kotlinx.coroutines.runBlocking {
                try {
                    if (com.sysadmindoc.alarmclock.data.backup.RestoreJournalCoordinator.hasUnresolvedJournalFile(this@AlarmService)) {
                        return@runBlocking false
                    }
                    val liveMeta = authorityDao.getMetaById(1)?.restoreEpoch ?: return@runBlocking false
                    if (liveMeta <= 0L || liveMeta != boundRestoreEpoch) {
                        return@runBlocking false
                    }
                    if (!boundIsQuick) {
                        val liveAuth = authorityDao.getAuthorityByAlarmId(boundAlarmId)
                        if (liveAuth != null && (
                                liveAuth.restoreEpoch != liveMeta ||
                                    liveAuth.reconcileState == "QUARANTINE" ||
                                    liveAuth.instanceToken.isBlank()
                                )
                        ) {
                            return@runBlocking false
                        }
                    }
                    true
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    false
                }
            }
        }
        return com.sysadmindoc.alarmclock.directboot.DirectBootLegacyClaimStore.CanonicalUnlockedClaimWitness(
            sessionId = session.sessionId,
            admissionKey = session.admissionKey,
            fireId = session.fireId,
            alarmId = session.alarmId,
            generation = session.generation,
            revision = session.revision,
            canonicalBaseTriggerMs = session.canonicalBaseTriggerMs,
            provenSnoozeRefireTimestamps = provenSnoozeTriggers.toSet(),
            isTerminalCompleted = isTerminalCompleted,
            isSnoozedSession = isSnoozedSession,
            isOccurrenceRearmedPending = alarmRowRearmed || occRearmed,
            hasNoOtherActiveSessionForAlarm = true,
            expectedClaimNonce = binding.claimNonce,
            expectedRestoreEpoch = binding.restoreEpoch,
            expectedClaimGeneration = binding.generation,
            liveCeAuthorityFence = liveCeAuthorityFence
        )
    }

    private suspend fun abortPreAudioClaimIfPresent(
        key: OutputOccurrenceKey,
        activeNonce: String?,
        unlockedNonce: String?,
        outcome: LegacyTerminalOutcome = LegacyTerminalOutcome.REJECTED_NO_OUTPUT
    ) {
        withContext(NonCancellable + Dispatchers.IO) {
            val gate = getGate()
            if (gate.isEnabled && activeNonce != null) {
                val aborted = gate.abortClaim(this@AlarmService, key, activeNonce, outcome)
                if (aborted) {
                    com.sysadmindoc.alarmclock.directboot.DirectBootLegacyClaimStore.retireCompletedLegacyClaim(
                        context = this@AlarmService,
                        key = key
                    )
                }
            } else if (!gate.isEnabled && !unlockedNonce.isNullOrBlank()) {
                com.sysadmindoc.alarmclock.directboot.DirectBootLegacyClaimStore.abortAndRetireUnlockedClaim(
                    context = this@AlarmService,
                    key = key,
                    expectedNonce = unlockedNonce,
                    outcome = outcome
                )
            }
        }
        if (currentActiveNonce == activeNonce) {
            currentActiveNonce = null
            currentClaimNonce = null
        }
        if (currentUnlockedClaimNonce == unlockedNonce) {
            currentUnlockedClaimNonce = null
        }
    }

    private suspend fun stopServiceDueToAuthorityRejection(startGen: AlarmGeneration, reason: String) {
        recordIncident(
            type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
            status = AlarmIncidentEvent.STATUS_FAILED,
            reasonCode = "OUTPUT_AUTHORITY_REJECTED_$reason",
            source = "AlarmService",
            alarmId = startGen.alarmId,
            fireId = startGen.fireId,
            scheduledAt = startGen.scheduledAt
        )
        val current = currentGeneration()
        if (current != null && current.matches(startGen)) {
            val refireAtReject = currentWakeConfirmRefireCount
            val activeOrClaimNonce = currentActiveNonce ?: currentClaimNonce
            val unlockedNonce = currentUnlockedClaimNonce
            if (startGen.alarmId > 0L && startGen.scheduledAt > 0L) {
                val key = OutputOccurrenceKey(startGen.alarmId, startGen.scheduledAt, refireAtReject)
                if (getGate().isEnabled && !activeOrClaimNonce.isNullOrBlank()) {
                    withContext(NonCancellable + Dispatchers.IO) {
                        getGate().abortClaim(this@AlarmService, key, activeOrClaimNonce, LegacyTerminalOutcome.REJECTED_NO_OUTPUT)
                        com.sysadmindoc.alarmclock.directboot.DirectBootLegacyClaimStore.retireCompletedLegacyClaim(
                            context = this@AlarmService,
                            key = key
                        )
                    }
                } else if (!getGate().isEnabled && !unlockedNonce.isNullOrBlank()) {
                    withContext(NonCancellable + Dispatchers.IO) {
                        com.sysadmindoc.alarmclock.directboot.DirectBootLegacyClaimStore.abortAndRetireUnlockedClaim(
                            this@AlarmService,
                            key,
                            unlockedNonce,
                            LegacyTerminalOutcome.REJECTED_NO_OUTPUT
                        )
                    }
                }
            }
            clearFallbackPosted(startGen)
            clearAlarmRuntimeState(startGen.alarmId)
            currentWakeConfirmRefireCount = 0
            currentAlarmId = -1
            currentScheduledAt = 0L
            currentFireId = ""
            currentAlarmDbGeneration = 0
        isCurrentStartSnoozeRefire = false
            lastForegroundFsiGen = null
            currentActiveNonce = null
            currentClaimNonce = null
            currentUnlockedClaimNonce = null
            updateActiveAlarm(null, targetGen = startGen)
            releaseAlarmMediaSession()
            stopAlarmPlayback(startGen)
            endServiceUnlessNeeded()
        }
    }

    private suspend fun stopServiceForStaleFireRejection(startGen: AlarmGeneration, reason: String) {
        recordIncident(
            type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
            status = AlarmIncidentEvent.STATUS_FAILED,
            reasonCode = "STALE_FIRE_REJECTED_$reason",
            source = "AlarmService",
            alarmId = startGen.alarmId,
            fireId = startGen.fireId,
            scheduledAt = startGen.scheduledAt
        )
        val current = currentGeneration()
        if (current != null && current.matches(startGen)) {
            val refireAtReject = currentWakeConfirmRefireCount
            val activeOrClaimNonce = currentActiveNonce ?: currentClaimNonce
            val unlockedNonce = currentUnlockedClaimNonce
            if (startGen.alarmId > 0L && startGen.scheduledAt > 0L) {
                val key = OutputOccurrenceKey(startGen.alarmId, startGen.scheduledAt, refireAtReject)
                if (getGate().isEnabled && !activeOrClaimNonce.isNullOrBlank()) {
                    withContext(NonCancellable + Dispatchers.IO) {
                        getGate().abortClaim(this@AlarmService, key, activeOrClaimNonce, LegacyTerminalOutcome.REJECTED_NO_OUTPUT)
                        com.sysadmindoc.alarmclock.directboot.DirectBootLegacyClaimStore.retireCompletedLegacyClaim(
                            context = this@AlarmService,
                            key = key
                        )
                    }
                } else if (!getGate().isEnabled && !unlockedNonce.isNullOrBlank()) {
                    withContext(NonCancellable + Dispatchers.IO) {
                        com.sysadmindoc.alarmclock.directboot.DirectBootLegacyClaimStore.abortAndRetireUnlockedClaim(
                            this@AlarmService,
                            key,
                            unlockedNonce,
                            LegacyTerminalOutcome.REJECTED_NO_OUTPUT
                        )
                    }
                }
            }
            clearFallbackPosted(startGen)
            clearAlarmRuntimeState(startGen.alarmId)
            currentWakeConfirmRefireCount = 0
            currentAlarmId = -1
            currentScheduledAt = 0L
            currentFireId = ""
            currentAlarmDbGeneration = 0
        isCurrentStartSnoozeRefire = false
            lastForegroundFsiGen = null
            currentActiveNonce = null
            currentClaimNonce = null
            currentUnlockedClaimNonce = null
            updateActiveAlarm(null, targetGen = startGen)
            releaseAlarmMediaSession()
            stopAlarmPlayback(startGen)
            endServiceUnlessNeeded()
        }
    }

    private suspend fun startAlarm(
        startGen: AlarmGeneration,
        incomingRestoreEpoch: Long = 0L,
        incomingIsQuick: Boolean? = null,
        incomingExpectedGeneration: Int = 0,
        enforceWakeConfirmGenerationFence: Boolean = false,
        preloadedAlarm: Alarm? = null
    ) {
        val alarmId = startGen.alarmId
        if (currentGeneration()?.matches(startGen) != true) {
            Log.i(TAG, "Aborting startAlarm for $startGen: generation no longer current")
            return
        }

        val priorSessionForStart = currentCanonicalSession
        if (priorSessionForStart != null) {
            SnoozeCountdownReceiver.cancelAwait(this, targetSessionId = priorSessionForStart.sessionId, targetSessionVersion = priorSessionForStart.sessionVersion)
        } else {
            SnoozeCountdownReceiver.cancel(this)
        }
        val alarm = if (preloadedAlarm != null) {
            preloadedAlarm
        } else {
            when (val validation = validateIncomingStartCandidate(
                startGen = startGen,
                wakeConfirmRefireCount = currentWakeConfirmRefireCount,
                incomingRestoreEpoch = incomingRestoreEpoch,
                incomingIsQuick = incomingIsQuick,
                incomingExpectedGeneration = incomingExpectedGeneration,
                enforceWakeConfirmGenerationFence = enforceWakeConfirmGenerationFence
            )) {
                is StartCandidateValidation.Valid -> validation.alarm
                is StartCandidateValidation.Rejected -> {
                    if (currentGeneration()?.matches(startGen) != true) {
                        Log.i(TAG, "Aborting startAlarm rejection for $startGen: generation no longer current")
                        return
                    }
                    if (validation.isStaleFireRejection) {
                        val reason = validation.reasonCode.removePrefix("STALE_FIRE_REJECTED_")
                        Log.w(TAG, "Rejecting stale startAlarm for $startGen: $reason")
                        stopServiceForStaleFireRejection(startGen, reason)
                    } else {
                        recordIncident(
                            type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                            status = AlarmIncidentEvent.STATUS_FAILED,
                            reasonCode = validation.reasonCode,
                            source = "AlarmService"
                        )
                        val current = currentGeneration()
                        if (current != null && current.matches(startGen)) {
                            val refireAtReject = currentWakeConfirmRefireCount
                            val activeOrClaimNonce = currentActiveNonce ?: currentClaimNonce
                            val unlockedNonce = currentUnlockedClaimNonce
                            if (startGen.alarmId > 0L && startGen.scheduledAt > 0L) {
                                val key = OutputOccurrenceKey(startGen.alarmId, startGen.scheduledAt, refireAtReject)
                                if (getGate().isEnabled && !activeOrClaimNonce.isNullOrBlank()) {
                                    withContext(NonCancellable + Dispatchers.IO) {
                                        getGate().abortClaim(this@AlarmService, key, activeOrClaimNonce, LegacyTerminalOutcome.REJECTED_NO_OUTPUT)
                                        com.sysadmindoc.alarmclock.directboot.DirectBootLegacyClaimStore.retireCompletedLegacyClaim(
                                            context = this@AlarmService,
                                            key = key
                                        )
                                    }
                                } else if (!getGate().isEnabled && !unlockedNonce.isNullOrBlank()) {
                                    withContext(NonCancellable + Dispatchers.IO) {
                                        com.sysadmindoc.alarmclock.directboot.DirectBootLegacyClaimStore.abortAndRetireUnlockedClaim(
                                            this@AlarmService,
                                            key,
                                            unlockedNonce,
                                            LegacyTerminalOutcome.REJECTED_NO_OUTPUT
                                        )
                                    }
                                }
                            }
                            clearFallbackPosted(startGen)
                            clearAlarmRuntimeState(alarmId)
                            currentWakeConfirmRefireCount = 0
                            currentAlarmId = -1
                            currentScheduledAt = 0L
                            currentFireId = ""
                            currentAlarmDbGeneration = 0
        isCurrentStartSnoozeRefire = false
                            lastForegroundFsiGen = null
                            currentActiveNonce = null
                            currentClaimNonce = null
                            currentUnlockedClaimNonce = null
                            updateActiveAlarm(null, targetGen = startGen)
                            releaseAlarmMediaSession()
                            endServiceUnlessNeeded()
                        }
                    }
                    return
                }
            }
        }

        if (currentGeneration()?.matches(startGen) != true) {
            Log.i(TAG, "Aborting startAlarm before delivery side effects for $startGen: generation no longer current")
            return
        }

        currentAlarmDbGeneration = if (alarm.isQuickAlarm) 0 else alarm.generation
        rungDefinitions[alarmId] = startGen to currentAlarmDbGeneration
        // Canonical Session Bridge boundary (R3-P3-B): strictly OFF in production (no active writes)
        checkCanonicalSessionBridgeBoundary(
            if (isCurrentStartSnoozeRefire) BridgeAction.SNOOZE_REFIRE else BridgeAction.ADMIT
        )

        currentAlarmVolume = alarm.volume
        backupSoundEscalated = false
        val settings = preferencesManager.getCurrentSettings()
        if (currentGeneration()?.matches(startGen) != true) {
            Log.i(TAG, "Aborting startAlarm after settings fetch for $startGen: generation no longer current")
            return
        }

        deliverFiringSideEffects(alarm = alarm, startGen = startGen, settings = settings, activeBridge = null)
    }

    private suspend fun isActiveCanonicalOwner(
        startGen: AlarmGeneration,
        activeBridge: AlarmSessionRuntimeBridge?,
        expectedOwnerLease: com.sysadmindoc.alarmclock.domain.session.ForegroundOwnerLease?
    ): Boolean {
        if (isServiceDestroyed.get()) return false
        if (currentGeneration()?.matches(startGen) != true) return false
        if (activeBridge != null) {
            if (expectedOwnerLease == null) return false
            if (currentCanonicalOwnerLease != expectedOwnerLease ||
                !activeBridge.verifyCanonicalForegroundOwnerStillCurrent(
                    expectedSessionId = expectedOwnerLease.sessionId,
                    expectedLease = expectedOwnerLease
                )
            ) {
                return false
            }
        }
        return true
    }

    private suspend fun deliverFiringSideEffects(
        alarm: Alarm,
        startGen: AlarmGeneration,
        settings: AppSettings,
        activeBridge: AlarmSessionRuntimeBridge? = null,
        expectedOwnerLease: com.sysadmindoc.alarmclock.domain.session.ForegroundOwnerLease? = null
    ) {
        // Nothing before the sound may wait for the database: another writer can hold it for a long time. The records
        // are written in their order meanwhile, and this start is complete when they are.
        val records = mutableListOf<Job>()
        deliverFiringSideEffects(alarm, startGen, settings, activeBridge, expectedOwnerLease, records)
        records.joinAll()
    }

    private suspend fun deliverFiringSideEffects(
        alarm: Alarm,
        startGen: AlarmGeneration,
        settings: AppSettings,
        activeBridge: AlarmSessionRuntimeBridge?,
        expectedOwnerLease: com.sysadmindoc.alarmclock.domain.session.ForegroundOwnerLease?,
        records: MutableList<Job>
    ) {
        if (isServiceDestroyed.get()) return
        val alarmId = startGen.alarmId
        val expectedDeliveryEpoch = deliveryEpoch.incrementAndGet()
        shutdownAllActiveTts()

        val gate = getGate()
        val refireAtStart = currentWakeConfirmRefireCount
        val claimKey = OutputOccurrenceKey(
            alarmId = startGen.alarmId,
            scheduledAt = startGen.scheduledAt,
            refireCount = refireAtStart
        )
        val activeNonce: String?
        val unlockedNonce: String?
        if (gate.isEnabled) {
            recordPlaybackState(PlaybackLifecycleState.START_REQUESTED)
            val nonce = currentClaimNonce
            if (nonce.isNullOrBlank()) {
                Log.w(TAG, "Rejecting startAlarm: claimNonce is null or blank when gate is enabled")
                stopServiceDueToAuthorityRejection(startGen, "NULL_OR_BLANK_CLAIM_NONCE")
                return
            }
            val roomChecker = getRoomReceiptChecker()
            if (roomChecker == null) {
                Log.w(TAG, "Rejecting startAlarm: roomReceiptChecker is null when gate is enabled in CE mode")
                stopServiceDueToAuthorityRejection(startGen, "ROOM_CHECKER_NULL")
                return
            }
            val auth = withContext(Dispatchers.IO) {
                gate.claimOutput(
                    context = this@AlarmService,
                    key = claimKey,
                    incomingNonce = nonce,
                    sink = OutputSinkType.ALARM_SERVICE_1001,
                    directBootModeOnly = false,
                    roomReceiptChecker = roomChecker,
                    stopPreemptedOwner = { handlePreemptedOwner(it) }
                )
            }
            if (auth !is OutputAuthorizationResult.Authorized) {
                Log.w(TAG, "Rejecting startAlarm: authority gate denied claim: $auth")
                stopServiceDueToAuthorityRejection(startGen, "GATE_CLAIM_DENIED")
                return
            }
            currentActiveNonce = auth.activeNonce
            activeNonce = auth.activeNonce
            unlockedNonce = null
            recordPlaybackState(PlaybackLifecycleState.START_ACCEPTED)
        } else {
            activeNonce = null
            val uNonce = currentUnlockedClaimNonce
            if (!uNonce.isNullOrBlank()) {
                val bootCount = gate.resolveBootCount(this@AlarmService) ?: 0L
                val tr = withContext(Dispatchers.IO) {
                    com.sysadmindoc.alarmclock.directboot.DirectBootLegacyClaimStore.transitionUnlockedClaim(
                        context = this@AlarmService,
                        key = claimKey,
                        expectedFrom = com.sysadmindoc.alarmclock.directboot.LegacyClaimState.START_REQUESTED,
                        toState = com.sysadmindoc.alarmclock.directboot.LegacyClaimState.OUTPUT_CLAIMING,
                        expectedNonce = uNonce,
                        newNonce = uNonce,
                        processSessionToken = gate.processSessionToken,
                        bootCount = bootCount
                    )
                }
                if (tr !is com.sysadmindoc.alarmclock.directboot.LegacyClaimWriteResult.Committed) {
                    Log.w(TAG, "Rejecting startAlarm: unlocked claim transition failed: $tr")
                    withContext(NonCancellable + Dispatchers.IO) {
                        com.sysadmindoc.alarmclock.directboot.DirectBootLegacyClaimStore.abortAndRetireUnlockedClaim(
                            this@AlarmService,
                            claimKey,
                            uNonce,
                            LegacyTerminalOutcome.REJECTED_NO_OUTPUT
                        )
                    }
                    currentUnlockedClaimNonce = null
                    stopServiceDueToAuthorityRejection(startGen, "UNLOCKED_CLAIM_DENIED")
                    return
                }
                unlockedNonce = uNonce
            } else {
                unlockedNonce = null
            }
        }

        if (!isActiveCanonicalOwner(startGen, activeBridge, expectedOwnerLease)) {
            abortPreAudioClaimIfPresent(claimKey, activeNonce, unlockedNonce)
            return
        }

        OnCallDndOverride.begin(this, settings.onCallModeEnabled)

        // v1.5.4: startForeground() was already called synchronously in
        // onStartCommand with a placeholder to satisfy Android 14+ timing.
        // Update the notification in-place with the fully-labelled version.
        val notification = buildAlarmNotification(alarm)
        if (!isActiveCanonicalOwner(startGen, activeBridge, expectedOwnerLease)) {
            abortPreAudioClaimIfPresent(claimKey, activeNonce, unlockedNonce)
            return
        }

        wearNextAlarmBridge.publishAlarmFiring(alarm)
        try {
            if (isForeground.compareAndSet(false, true)) {
                startForeground(NOTIFICATION_ID, notification)
            } else {
                getSystemService(NotificationManager::class.java)
                    .notify(NOTIFICATION_ID, notification)
            }
            recordIncidentInOrder(
                records = records,
                type = AlarmIncidentEvent.TYPE_NOTIFICATION,
                status = AlarmIncidentEvent.STATUS_SUCCEEDED,
                reasonCode = "ALARM_NOTIFICATION_POSTED",
                source = "AlarmService"
            )
        } catch (e: Exception) {
            // Service may already be foregrounded or the system may reject
            // an update during teardown; neither is fatal — the alarm still
            // plays and the firing Activity is launched below.
            recordIncidentInOrder(
                records = records,
                type = AlarmIncidentEvent.TYPE_NOTIFICATION,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "ALARM_NOTIFICATION_FAILED_${e.javaClass.simpleName}",
                source = "AlarmService"
            )
        }

        if (!isActiveCanonicalOwner(startGen, activeBridge, expectedOwnerLease)) {
            abortPreAudioClaimIfPresent(claimKey, activeNonce, unlockedNonce)
            return
        }

        val readiness = assessFiringUiReadiness(this)
        if (readiness != FiringUiReadinessReason.READY) {
            recordIncidentInOrder(
                records = records,
                type = AlarmIncidentEvent.TYPE_ACTIVITY_LAUNCH,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "FIRING_UI_UNREACHABLE_${readiness.name}",
                source = "AlarmService"
            )
        } else if (canAttemptForegroundDirectActivityLaunch()) {
            val firingIntent = AlarmFireDismissContract.firingActivityIntent(
                context = this,
                alarmId = alarmId,
                scheduledAt = currentScheduledAt,
                fireId = currentFireId,
                firedAt = alarmFiredAt,
                canonicalEnvelope = currentCanonicalEnvelope()
            )
            try {
                startActivity(firingIntent)
                recordIncidentInOrder(
                    records = records,
                    type = AlarmIncidentEvent.TYPE_ACTIVITY_LAUNCH,
                    status = AlarmIncidentEvent.STATUS_SUCCEEDED,
                    reasonCode = "FIRING_ACTIVITY_LAUNCHED",
                    source = "AlarmService"
                )
            } catch (e: Exception) {
                recordIncidentInOrder(
                    records = records,
                    type = AlarmIncidentEvent.TYPE_ACTIVITY_LAUNCH,
                    status = AlarmIncidentEvent.STATUS_FAILED,
                    reasonCode = "FIRING_ACTIVITY_FAILED_${e.javaClass.simpleName}",
                    source = "AlarmService"
                )
            }
        } else {
            recordIncidentInOrder(
                records = records,
                type = AlarmIncidentEvent.TYPE_ACTIVITY_LAUNCH,
                status = AlarmIncidentEvent.STATUS_SUCCEEDED,
                reasonCode = "FIRING_ACTIVITY_FSI_POSTED",
                source = "AlarmService"
            )
        }

        if (activeBridge != null) {
            publishCanonicalEnvelope()
        }

        testBeforeAudioStartHook?.invoke()
        if (!isDeliveryEpochCurrent(expectedDeliveryEpoch, startGen) ||
            !isActiveCanonicalOwner(startGen, activeBridge, expectedOwnerLease)
        ) {
            abortPreAudioClaimIfPresent(claimKey, activeNonce, unlockedNonce)
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "EFFECT_ABORTED_OWNER_CHANGED_BEFORE_EFFECT",
                source = "AlarmService",
                alarmId = startGen.alarmId,
                fireId = startGen.fireId,
                scheduledAt = startGen.scheduledAt
            )
            return
        }
        if (gate.isEnabled && (activeNonce == null || gate.arbiter.activeHandle?.activeNonce != activeNonce)) {
            Log.w(TAG, "Aborting startAudio: preemption occurred before audio onset")
            abortPreAudioClaimIfPresent(claimKey, activeNonce, unlockedNonce, LegacyTerminalOutcome.CONSUMED_PREEMPTED)
            return
        }

        startAudio(alarm, startGen)

        if (gate.isEnabled && activeNonce != null) {
            val postAudioRoomChecker = getRoomReceiptChecker()
            val obs = if (
                !isServiceDestroyed.get() &&
                currentGeneration()?.matches(startGen) == true &&
                testAudioStarted.get() &&
                gate.arbiter.activeHandle?.activeNonce == activeNonce &&
                postAudioRoomChecker != null
            ) {
                withContext(Dispatchers.IO) {
                    gate.observePhysicalOutput(
                        context = this@AlarmService,
                        key = claimKey,
                        activeNonce = activeNonce,
                        sink = OutputSinkType.ALARM_SERVICE_1001,
                        roomReceiptChecker = postAudioRoomChecker
                    )
                }
            } else {
                OutputAuthorizationResult.StaleOrConflictRejected("Audio or authority state invalid after startAudio")
            }
            if (obs !is OutputAuthorizationResult.Authorized) {
                Log.w(TAG, "Rejecting startAlarm: post-audio observePhysicalOutput failed: $obs")
                stopAlarmPlayback(startGen)
                withContext(NonCancellable + Dispatchers.IO) {
                    gate.abortClaim(
                        this@AlarmService,
                        claimKey,
                        activeNonce,
                        LegacyTerminalOutcome.REJECTED_NO_OUTPUT
                    )
                    com.sysadmindoc.alarmclock.directboot.DirectBootLegacyClaimStore.retireCompletedLegacyClaim(
                        this@AlarmService,
                        claimKey
                    )
                }
                currentActiveNonce = null
                currentClaimNonce = null
                stopServiceDueToAuthorityRejection(startGen, "OBSERVE_OUTPUT_FAILED")
                return
            }
        } else if (!gate.isEnabled && unlockedNonce != null) {
            val unlockedObsOk = !isServiceDestroyed.get() &&
                currentGeneration()?.matches(startGen) == true &&
                testAudioStarted.get() &&
                withContext(Dispatchers.IO) {
                    val bootCount = gate.resolveBootCount(this@AlarmService) ?: 0L
                    com.sysadmindoc.alarmclock.directboot.DirectBootLegacyClaimStore.transitionUnlockedClaim(
                        context = this@AlarmService,
                        key = claimKey,
                        expectedFrom = com.sysadmindoc.alarmclock.directboot.LegacyClaimState.OUTPUT_CLAIMING,
                        toState = com.sysadmindoc.alarmclock.directboot.LegacyClaimState.OUTPUT_OBSERVED,
                        expectedNonce = unlockedNonce,
                        newNonce = unlockedNonce,
                        processSessionToken = gate.processSessionToken,
                        bootCount = bootCount
                    ) is com.sysadmindoc.alarmclock.directboot.LegacyClaimWriteResult.Committed
                }
            if (!unlockedObsOk) {
                Log.w(TAG, "Rejecting startAlarm: post-audio unlocked observation failed for $startGen")
                stopAlarmPlayback(startGen)
                withContext(NonCancellable + Dispatchers.IO) {
                    com.sysadmindoc.alarmclock.directboot.DirectBootLegacyClaimStore.abortAndRetireUnlockedClaim(
                        this@AlarmService,
                        claimKey,
                        unlockedNonce,
                        LegacyTerminalOutcome.REJECTED_NO_OUTPUT
                    )
                }
                currentUnlockedClaimNonce = null
                stopServiceDueToAuthorityRejection(startGen, "UNLOCKED_OBSERVE_OUTPUT_FAILED")
                return
            }
        }

        if (alarm.isQuickAlarm &&
            testAudioStarted.get() &&
            !isServiceDestroyed.get() &&
            currentGeneration()?.matches(startGen) == true
        ) {
            val activeSessionId = currentCanonicalSession?.sessionId
            val startedRes = withContext(Dispatchers.IO) {
                com.sysadmindoc.alarmclock.worker.QuickBoundedLateOutputStore.markOutputStartedIfPresent(
                    context = this@AlarmService,
                    alarmId = startGen.alarmId,
                    triggerEpochMs = startGen.scheduledAt,
                    fireId = startGen.fireId,
                    sessionId = activeSessionId,
                    nowWallMs = resolveCanonicalClockAndBoot().first
                )
            }
            when (startedRes) {
                is com.sysadmindoc.alarmclock.worker.QuickBoundedLateOutputStore.MutationResult.Committed -> Unit
                is com.sysadmindoc.alarmclock.worker.QuickBoundedLateOutputStore.MutationResult.Unchanged -> {
                    val existing = startedRes.existing
                    val clean = existing == null || (
                        (activeSessionId.isNullOrBlank() || existing.sessionId.isBlank() || existing.sessionId == activeSessionId) &&
                            existing.state in setOf(
                                com.sysadmindoc.alarmclock.worker.QuickBoundedLateOutputStore.State.OUTPUT_STARTED,
                                com.sysadmindoc.alarmclock.worker.QuickBoundedLateOutputStore.State.COMPLETED
                            )
                        )
                    if (!clean) {
                        recordIncident(
                            type = AlarmIncidentEvent.TYPE_AUDIO,
                            status = AlarmIncidentEvent.STATUS_FAILED,
                            reasonCode = "QUICK_BOUNDED_LATE_OUTPUT_STARTED_UNEXPECTED_STATE",
                            source = "AlarmService",
                            alarmId = startGen.alarmId,
                            fireId = startGen.fireId,
                            scheduledAt = startGen.scheduledAt
                        )
                    }
                }
                is com.sysadmindoc.alarmclock.worker.QuickBoundedLateOutputStore.MutationResult.BlockedCorrupt,
                is com.sysadmindoc.alarmclock.worker.QuickBoundedLateOutputStore.MutationResult.BlockedUnsupportedSchema,
                is com.sysadmindoc.alarmclock.worker.QuickBoundedLateOutputStore.MutationResult.PersistenceFailed -> {
                    recordIncident(
                        type = AlarmIncidentEvent.TYPE_AUDIO,
                        status = AlarmIncidentEvent.STATUS_FAILED,
                        reasonCode = "QUICK_BOUNDED_LATE_OUTPUT_STARTED_PERSIST_FAILED",
                        source = "AlarmService",
                        alarmId = startGen.alarmId,
                        fireId = startGen.fireId,
                        scheduledAt = startGen.scheduledAt
                    )
                }
            }
        }

        AlarmHapticController.vibrationDelayMillis(alarm)?.let { delayMillis ->
            // v1.12.0 (roadmap N7): optional pre-vibration delay. Defers haptic
            // onset for `vibrationDelaySeconds` so it can pair with a long
            // gradualVolumeSeconds fade-in ("audio first, vibration when the
            // fade is well underway"). The delay job is cancellable via
            // volumeJob's parent scope — snooze / dismiss / auto-silence all
            // cancel serviceScope, so a queued vibration never fires after the
            // alarm is gone.
            if (delayMillis > 0) {
                serviceScope.launch {
                    kotlinx.coroutines.delay(delayMillis)
                    if (isDeliveryEpochCurrent(expectedDeliveryEpoch, startGen) &&
                        isActiveCanonicalOwner(startGen, activeBridge, expectedOwnerLease)
                    ) {
                        if (gate.isEnabled && (activeNonce == null || gate.arbiter.activeHandle?.activeNonce != activeNonce)) {
                            Log.w(TAG, "Aborting delayed vibration: preemption occurred before vibration onset")
                            return@launch
                        }
                        startVibration(alarm, startGen, expectedDeliveryEpoch, activeBridge, expectedOwnerLease)
                    }
                }
            } else {
                if (gate.isEnabled && (activeNonce == null || gate.arbiter.activeHandle?.activeNonce != activeNonce)) {
                    Log.w(TAG, "Aborting vibration: preemption occurred before vibration onset")
                    return
                }
                if (isDeliveryEpochCurrent(expectedDeliveryEpoch, startGen) &&
                    isActiveCanonicalOwner(startGen, activeBridge, expectedOwnerLease)
                ) {
                    startVibration(alarm, startGen, expectedDeliveryEpoch, activeBridge, expectedOwnerLease)
                }
            }
        }

        // F8: Webhook on alarm fire (fire-and-forget on its own scope; see WebhookService)
        webhookService.fireAsync(
            event = WebhookEvent.AlarmFired,
            alarmId = alarm.id,
            label = alarm.label,
            timeFormatted = wireAlarmTime(alarm),
            scheduledForMillis = startGen.scheduledAt,
            fireId = startGen.fireId
        )
        AlarmBroadcastContract.send(
            this, AlarmBroadcastContract.ACTION_ALARM_FIRED,
            alarmId = alarm.id, label = alarm.label,
            displayTime = wireAlarmTime(alarm), fireId = startGen.fireId
        )

        if (activeBridge != null && expectedOwnerLease != null) {
            scheduleCanonicalAutoEndIfNeeded(
                alarm = alarm,
                startGen = startGen,
                activeBridge = activeBridge,
                expectedOwnerLease = expectedOwnerLease,
                session = currentCanonicalSession
            )
            scheduleCanonicalAbsoluteTimeoutIfNeeded(
                startGen = startGen,
                activeBridge = activeBridge,
                expectedOwnerLease = expectedOwnerLease,
                session = currentCanonicalSession
            )
        } else {
            // Auto-silence after timeout - records as missed
            val autoSilenceMinutes = settings.autoSilenceMinutes.toLong()
            if (autoSilenceMinutes > 0) {
                autoSilenceJob = serviceScope.launch {
                    kotlinx.coroutines.delay(testAutoSilenceDelayMs ?: (autoSilenceMinutes * 60 * 1000L))
                    if (!isActiveCanonicalOwner(startGen, activeBridge, expectedOwnerLease)) return@launch
                    // Nobody is there to stop it by hand: a failed read or write must not keep it from ending.
                    val missedAlarm = try {
                        repository.getById(alarmId)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "The alarm $startGen could not be read at its automatic stop", e)
                        alarm
                    }
                    if (missedAlarm != null) {
                        // Once the auto-silence delay elapses the outcome IS "missed".
                        // A dismiss arriving at this exact instant can cancel
                        // serviceScope (onDestroy -> serviceScope.cancel()) and drop
                        // these writes half-finished. NonCancellable guarantees the
                        // missed event, incident, webhook, broadcast, notification,
                        // and repeat-missed state all land atomically before teardown.
                        withContext(NonCancellable) {
                            if (!isActiveCanonicalOwner(startGen, activeBridge, expectedOwnerLease)) return@withContext
                            try {
                                recordEvent(missedAlarm, com.sysadmindoc.alarmclock.data.local.entity.AlarmEvent.ACTION_MISSED)
                            } catch (e: Exception) {
                                Log.w(TAG, "The missed alarm $startGen could not be recorded", e)
                            }
                            if (!isActiveCanonicalOwner(startGen, activeBridge, expectedOwnerLease)) return@withContext
                            recordIncident(
                                type = AlarmIncidentEvent.TYPE_AUTO_SILENCE,
                                status = AlarmIncidentEvent.STATUS_SUCCEEDED,
                                reasonCode = "AUTO_SILENCED_AFTER_${autoSilenceMinutes}_MINUTES",
                                source = "AlarmService",
                                alarmId = startGen.alarmId,
                                fireId = startGen.fireId,
                                scheduledAt = startGen.scheduledAt
                            )
                            if (!isActiveCanonicalOwner(startGen, activeBridge, expectedOwnerLease)) return@withContext
                            webhookService.fireAsync(
                                event = WebhookEvent.AlarmMissed,
                                alarmId = missedAlarm.id,
                                label = missedAlarm.label,
                                timeFormatted = wireAlarmTime(missedAlarm),
                                scheduledForMillis = startGen.scheduledAt,
                                fireId = startGen.fireId
                            )
                            AlarmBroadcastContract.send(
                                this@AlarmService, AlarmBroadcastContract.ACTION_ALARM_MISSED,
                                alarmId = missedAlarm.id, label = missedAlarm.label,
                                displayTime = wireAlarmTime(missedAlarm), fireId = startGen.fireId
                            )
                            showMissedNotification(missedAlarm, autoSilenceMinutes)
                            // v1.4.0/v1.15.20: Repeat missed alarms — record the alarm
                            // id / timestamp so MissedAlarmUnlockReceiver can re-fire
                            // when the user unlocks or unplugs soon after.
                            if (settings.repeatMissedAlarms) {
                                recordMissedAlarmForReplay(missedAlarm.id, startGen.fireId)
                            }
                        }
                    }
                    if (isActiveCanonicalOwner(startGen, activeBridge, expectedOwnerLease)) {
                        val refireAtSilence = currentWakeConfirmRefireCount
                        val activeNonceAtSilence = currentActiveNonce
                        val unlockedNonceAtSilence = currentUnlockedClaimNonce
                        markActionUiClosing(startGen, "AUTO_SILENCED")
                        clearFallbackPosted(startGen)
                        cancelGuardianWork(startGen.alarmId, startGen.scheduledAt)
                        clearAlarmRuntimeState(alarmId)
                        currentWakeConfirmRefireCount = 0
                        currentSnoozeCount = 0
                        currentAlarmId = -1
                        currentScheduledAt = 0L
                        currentFireId = ""
                        currentAlarmDbGeneration = 0
                        isCurrentStartSnoozeRefire = false
                        lastForegroundFsiGen = null
                        retireTerminalClaimOnAction(
                            key = OutputOccurrenceKey(startGen.alarmId, startGen.scheduledAt, refireAtSilence),
                            outcome = LegacyTerminalOutcome.CONSUMED_AUTO_SILENCED,
                            activeNonce = activeNonceAtSilence,
                            unlockedNonce = unlockedNonceAtSilence,
                            wakeConfirm = null
                        )
                        currentActiveNonce = null
                        currentClaimNonce = null
                        currentUnlockedClaimNonce = null
                        updateActiveAlarm(null, targetGen = startGen)
                        try {
                            completeFiredOccurrence(alarmId, startGen)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.w(TAG, "The next time of $startGen could not be stored; it is tried again", e)
                            com.sysadmindoc.alarmclock.worker.BootRescheduleWorker.enqueueReservationRetry(this@AlarmService)
                        }
                        // The playback may only be ended on the main thread; anywhere else it ends the process.
                        withContext(Dispatchers.Main.immediate) {
                            stopAlarmPlayback(startGen)
                            endServiceUnlessNeeded()
                        }
                    }
                }
            }
        }

        // v1.2.0: Backup sound escalation
        if (alarm.backupSoundEnabled && !AlarmHapticController.usesMutedAlarmAudio(alarm)) {
            backupSoundJob = serviceScope.launch(Dispatchers.Main.immediate) {
                delay(alarm.backupSoundDelaySec * 1000L)
                if (!isDeliveryEpochCurrent(expectedDeliveryEpoch, startGen)) return@launch
                if (!isActiveCanonicalOwner(startGen, activeBridge, expectedOwnerLease)) return@launch
                val audioManager = getSystemService(AUDIO_SERVICE) as? AudioManager ?: return@launch
                val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_ALARM)
                if (backupSoundOriginalAlarmVolume == null || backupSoundOriginalGeneration?.matches(startGen) != true) {
                    backupSoundOriginalAlarmVolume = AlarmPreviewVolume.takeOver(audioManager)
                    backupSoundOriginalGeneration = startGen
                }
                backupSoundEscalated = true
                backupSoundOriginalAlarmVolume?.let { AlarmVolumeRestore.remember(this@AlarmService, it, maxVol) }
                audioManager.setStreamVolume(AudioManager.STREAM_ALARM, maxVol, 0)
                recordIncidentAsync(
                    type = AlarmIncidentEvent.TYPE_AUDIO,
                    status = AlarmIncidentEvent.STATUS_SUCCEEDED,
                    reasonCode = "BACKUP_SOUND_ESCALATED",
                    source = "AlarmService",
                    alarmId = startGen.alarmId,
                    fireId = startGen.fireId,
                    scheduledAt = startGen.scheduledAt
                )
                applyPlaybackGain()
            }
        }

        // v1.2.0: Flashlight strobe
        val flashingAllowed = com.sysadmindoc.alarmclock.util.MotionPolicy.allowsMotion(
            this,
            settings.reduceMotionAndFlashing
        )
        AlarmFlashlightController.strobePlan(alarm, flashingAllowed)?.let { plan ->
            if (isDeliveryEpochCurrent(expectedDeliveryEpoch, startGen) &&
                isActiveCanonicalOwner(startGen, activeBridge, expectedOwnerLease)
            ) {
                startFlashlightStrobe(plan, startGen, expectedDeliveryEpoch, activeBridge, expectedOwnerLease)
            }
        }

        // v1.2.0: Guardian Angel — schedule emergency contact SMS if not dismissed.
        // Floor at 30 s so a misconfigured 0-second delay can't fire the guardian
        // before the user has any reasonable chance to interact with the alarm.
        if (alarm.guardianEnabled && alarm.guardianPhone.isNotBlank()) {
            val sanitisedGuardianPhone =
                com.sysadmindoc.alarmclock.worker.GuardianEscalationPolicy.sanitisePhone(
                    alarm.guardianPhone.trim()
                )
            val restoreEpoch = withContext(Dispatchers.IO) {
                try {
                    repository.database.scheduleAuthorityDao().getMetaById(1)?.restoreEpoch ?: 0L
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    0L
                }
            }
            val stillCurrent = currentGeneration()?.matches(startGen) == true
            val validGeneration = alarm.isQuickAlarm || alarm.generation > 0
            val ownerRouteActive = resolveRouteAuthority().isOwnerRouteActive()
            val guardianOwner = if (ownerRouteActive) {
                activeOwnerOrigins[startGen]
                    ?.takeIf { it.alarmId == alarm.id && it.restoreEpoch == restoreEpoch }
                    ?.forWorkType(SupportingWorkType.GUARDIAN)
            } else {
                null
            }
            val ownerIdentitySatisfied = !ownerRouteActive || guardianOwner != null
            if (stillCurrent &&
                startGen.isValid &&
                restoreEpoch > 0L &&
                validGeneration &&
                sanitisedGuardianPhone != null &&
                ownerIdentitySatisfied
            ) {
                val guardianDelay = alarm.guardianDelaySec.coerceAtLeast(30).toLong()
                val guardianDataBuilder = androidx.work.Data.Builder()
                    .putLong(com.sysadmindoc.alarmclock.worker.GuardianWorker.KEY_ALARM_ID, alarm.id)
                    .putLong(com.sysadmindoc.alarmclock.worker.GuardianWorker.KEY_SCHEDULED_AT, startGen.scheduledAt)
                    .putString(com.sysadmindoc.alarmclock.worker.GuardianWorker.KEY_ALARM_FIRE_ID, startGen.fireId)
                    .putInt(
                        com.sysadmindoc.alarmclock.worker.GuardianWorker.KEY_EXPECTED_GENERATION,
                        if (!alarm.isQuickAlarm && alarm.generation > 0) alarm.generation else 0
                    )
                    .putLong(com.sysadmindoc.alarmclock.worker.GuardianWorker.KEY_EXPECTED_RESTORE_EPOCH, restoreEpoch)
                    .putString(com.sysadmindoc.alarmclock.worker.GuardianWorker.KEY_GUARDIAN_PHONE, sanitisedGuardianPhone)
                    .putString(com.sysadmindoc.alarmclock.worker.GuardianWorker.KEY_ALARM_LABEL, alarm.label)
                val requestBuilder = OneTimeWorkRequestBuilder<com.sysadmindoc.alarmclock.worker.GuardianWorker>()
                    .setInitialDelay(guardianDelay, TimeUnit.SECONDS)
                val uniqueName = if (guardianOwner != null) {
                    guardianDataBuilder
                        .putString(OwnerWorkIdentity.KEY_OWNER_WORK, guardianOwner.ownerUniqueName())
                        .putString(OwnerWorkIdentity.KEY_OWNER_INSTANCE_TOKEN, guardianOwner.instanceToken)
                        .putLong(OwnerWorkIdentity.KEY_OWNER_SCHEDULE_REVISION, guardianOwner.scheduleRevision)
                        .putLong(OwnerWorkIdentity.KEY_OWNER_RESTORE_EPOCH, guardianOwner.restoreEpoch)
                    requestBuilder.addTag(OwnerWorkIdentity.ownerWorkTag(guardianOwner.ownerUniqueName()))
                    guardianOwner.ownerUniqueName()
                } else {
                    requestBuilder.addTag(com.sysadmindoc.alarmclock.worker.GuardianWorker.alarmTag(alarm.id))
                    OwnerWorkIdentity.occurrenceUniqueName(
                        alarm.id,
                        startGen.scheduledAt,
                        SupportingWorkType.GUARDIAN
                    )
                }
                val guardianRequest = requestBuilder
                    .setInputData(guardianDataBuilder.build())
                    .build()
                WorkManager.getInstance(applicationContext).enqueueUniqueWork(
                    uniqueName,
                    ExistingWorkPolicy.KEEP,
                    guardianRequest
                )
            } else if (stillCurrent) {
                recordIncidentAsync(
                    type = com.sysadmindoc.alarmclock.worker.GuardianWorker.INCIDENT_TYPE_GUARDIAN,
                    status = AlarmIncidentEvent.STATUS_SKIPPED,
                    reasonCode = "GUARDIAN_ENQUEUE_UNPROVABLE_IDENTITY",
                    source = "AlarmService",
                    alarmId = alarm.id,
                    fireId = startGen.fireId,
                    scheduledAt = startGen.scheduledAt
                )
            }
        }
    }

    private fun canAttemptForegroundDirectActivityLaunch(): Boolean {
        val powerManager = getSystemService(PowerManager::class.java)
        val keyguardManager = getSystemService(KeyguardManager::class.java)
        if (powerManager?.isInteractive != true) return false
        if (keyguardManager?.isKeyguardLocked != false) return false
        val appProcessInfo = ActivityManager.RunningAppProcessInfo()
        ActivityManager.getMyMemoryState(appProcessInfo)
        return appProcessInfo.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
    }

    private fun isAlreadySnoozedForDismiss(
        incomingGen: AlarmGeneration,
        evidence: ActiveAlarmSnapshot?
    ): Boolean {
        if (evidence != null && evidence.matches(incomingGen) && evidence.state == "SNOOZED") {
            return true
        }
        val mem = activeAlarm.get()
        if (mem != null && mem.matches(incomingGen) && mem.state == "SNOOZED") {
            return true
        }
        return isUiSuppressedAsSnoozed(incomingGen)
    }

    /**
     * v1.5.4: Synchronous foreground promotion with a minimal notification so
     * Android 14+'s 5-second startForeground() deadline is always met. The
     * real labelled notification replaces this via NotificationManager.notify()
     * once the alarm row has been fetched from Room.
     */
    private fun startForegroundWithPlaceholder(
        startGen: AlarmGeneration,
        firedAtMillis: Long,
        allowFullScreenIntent: Boolean = true
    ) {
        // compareAndSet ensures only one caller wins the foreground transition;
        // a concurrent ACTION_START_ALARM (rare but possible if the AlarmReceiver
        // re-fires while we're still tearing down) won't double-start.
        if (!isForeground.compareAndSet(false, true)) return
        try {
            val builder = NotificationCompat.Builder(this, CHANNEL_ALARM)
                .setSmallIcon(R.drawable.ic_alarm)
                .setContentTitle(getString(R.string.notif_alarm_title))
                .setContentText(getString(R.string.notif_alarm_ringing))
                .setCategory(NotificationCompat.CATEGORY_ALARM)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setOngoing(true)
                .setAutoCancel(false)
            if (currentCanonicalSession != null) {
                builder.setSilent(true)
            }
            if (allowFullScreenIntent) {
                val fullScreenPi = AlarmFireDismissContract.firingFullScreenPendingIntent(
                    context = this,
                    alarmId = startGen.alarmId,
                    scheduledAt = startGen.scheduledAt,
                    fireId = startGen.fireId,
                    firedAt = firedAtMillis,
                    kind = "fsi",
                    canonicalEnvelope = currentCanonicalEnvelope()
                )
                builder
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setFullScreenIntent(fullScreenPi, true)
                    .setContentIntent(fullScreenPi)
            } else {
                builder.setPriority(NotificationCompat.PRIORITY_LOW)
            }
            val placeholder = builder.build()
            startForeground(NOTIFICATION_ID, placeholder)
            if (allowFullScreenIntent) {
                lastForegroundFsiGen = startGen
            }
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_FOREGROUND_PROMOTION,
                status = AlarmIncidentEvent.STATUS_SUCCEEDED,
                reasonCode = "PLACEHOLDER_FOREGROUND_STARTED",
                source = "AlarmService"
            )
        } catch (e: Exception) {
            // Roll back the flag on failure so a subsequent retry can try again
            // (instead of pretending we already foregrounded).
            isForeground.set(false)
            // ForegroundServiceStartNotAllowedException can surface if the app
            // is background-restricted at fire time. The AlarmManager exact
            // alarm guarantee makes this very rare; log and continue.
            Log.w(TAG, "Failed to foreground service with placeholder", e)
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_FOREGROUND_PROMOTION,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "PLACEHOLDER_FOREGROUND_FAILED_${e.javaClass.simpleName}",
                source = "AlarmService"
            )
        }
    }

    /**
     * Stop and snooze come through startForegroundService. When nothing rings here any more, because the process ended
     * during the alarm, Android ends the process again unless startForeground follows. The command needs no lasting
     * foreground, so it is given up at once; no way out of the command can then leave a notification behind. The
     * notification has its own id, so that one of an alarm is never removed.
     */
    private fun answerForegroundStart() {
        if (isForeground.get()) return
        try {
            startForeground(
                COMMAND_NOTIFICATION_ID,
                NotificationCompat.Builder(this, CHANNEL_ALARM)
                    .setSmallIcon(R.drawable.ic_alarm)
                    .setContentTitle(getString(R.string.notif_alarm_title))
                    .setPriority(NotificationCompat.PRIORITY_LOW)
                    .setSilent(true)
                    .build()
            )
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (e: Exception) {
            Log.w(TAG, "The foreground start of a stop or snooze could not be answered", e)
        }
    }

    private fun buildAlarmNotification(alarm: Alarm): Notification {
        val canonicalEnvelope = currentCanonicalEnvelope()
        val fullScreenPi = AlarmFireDismissContract.firingFullScreenPendingIntent(
            context = this,
            alarmId = alarm.id,
            scheduledAt = currentScheduledAt,
            fireId = currentFireId,
            firedAt = alarmFiredAt,
            kind = "fsi",
            canonicalEnvelope = canonicalEnvelope
        )
        val snoozePi = AlarmFireDismissContract.snoozeActionPendingIntent(
            context = this,
            alarmId = alarm.id,
            scheduledAt = currentScheduledAt,
            fireId = currentFireId,
            firedAt = alarmFiredAt,
            canonicalEnvelope = canonicalEnvelope
        )
        val dismissPi = AlarmFireDismissContract.dismissActionPendingIntent(
            context = this,
            alarmId = alarm.id,
            scheduledAt = currentScheduledAt,
            fireId = currentFireId,
            firedAt = alarmFiredAt,
            canonicalEnvelope = canonicalEnvelope
        )

        val timeText = displayAlarmTime(alarm)
        val hideLabel = preferencesManager.shouldHideLabelsOnPublicSurfaces()
        val sameOccurrencePlaceholder = lastForegroundFsiGen?.matches(currentGeneration()) == true
        val isCanonical = currentCanonicalSession != null

        val publicNotification = NotificationCompat.Builder(this, CHANNEL_ALARM)
            .setSmallIcon(R.drawable.ic_alarm)
            .setContentTitle(getString(R.string.notif_alarm_title))
            .setContentText(getString(R.string.notif_alarm_ringing))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .build()

        return NotificationCompat.Builder(this, CHANNEL_ALARM)
            .setSmallIcon(R.drawable.ic_alarm)
            .setContentTitle(getString(R.string.notif_alarm_title))
            .setContentText(
                AlarmPublicText.firingNotificationText(
                    label = alarm.label,
                    fallbackTime = timeText,
                    hideLabel = hideLabel
                )
            )
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicNotification)
            .setFullScreenIntent(fullScreenPi, true)
            .setContentIntent(fullScreenPi)
            .setOnlyAlertOnce(sameOccurrencePlaceholder)
            .setOngoing(true)
            .setAutoCancel(false)
            .apply {
                if (isCanonical) {
                    setSilent(true)
                }
                if (!isCanonical) {
                    val canShowSnooze = SnoozeCapPolicy.canSnooze(alarm, currentSnoozeCount)
                    if (canShowSnooze) {
                        addAction(
                            R.drawable.ic_alarm,
                            getString(R.string.notif_snooze_action, alarm.snoozeDurationMinutes),
                            snoozePi
                        )
                    }
                    if (!SnoozeCapPolicy.hasDismissGate(alarm)) {
                        addAction(
                            R.drawable.ic_alarm,
                            getString(R.string.notif_dismiss_action),
                            dismissPi
                        )
                    }
                }
            }
            .build()
    }

    /**
     * Re-posts the ongoing alarm notification so its actions match the current
     * snooze state. The alarm keeps ringing throughout.
     */
    private fun refreshFiringNotification(alarm: Alarm) {
        runCatching {
            getSystemService(NotificationManager::class.java)
                .notify(NOTIFICATION_ID, buildAlarmNotification(alarm))
        }
    }

    private fun activateAlarmMediaSession(reasonCode: String) {
        val session = mediaSession ?: run {
            MediaSession(this, "AlarmClockXtremeAlarm").also { created ->
                mediaSession = created
            }
        }
        try {
            session.isActive = true
            updateAlarmMediaSessionState(PlaybackState.STATE_PLAYING)
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_AUDIO,
                status = AlarmIncidentEvent.STATUS_SUCCEEDED,
                reasonCode = "MEDIA_SESSION_ACTIVE_$reasonCode",
                source = "AlarmService"
            )
        } catch (e: Exception) {
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_AUDIO,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "MEDIA_SESSION_FAILED_${e.javaClass.simpleName}",
                source = "AlarmService"
            )
        }
    }

    private fun updateAlarmMediaSessionState(state: Int) {
        val session = mediaSession ?: return
        val speed = if (state == PlaybackState.STATE_PLAYING) 1f else 0f
        try {
            val playbackState = PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_STOP)
                .setState(state, PlaybackState.PLAYBACK_POSITION_UNKNOWN, speed)
                .build()
            session.setPlaybackState(playbackState)
        } catch (e: Exception) {
            Log.w(TAG, "MediaSession playback state update failed", e)
        }
    }

    private fun releaseAlarmMediaSession() {
        val session = mediaSession ?: return
        try {
            updateAlarmMediaSessionState(PlaybackState.STATE_STOPPED)
            session.isActive = false
            session.release()
        } catch (e: Exception) {
            Log.w(TAG, "MediaSession release failed", e)
        } finally {
            mediaSession = null
        }
    }

    private fun updateActiveAlarm(
        snapshot: ActiveAlarmSnapshot?,
        targetGen: AlarmGeneration? = null,
        ack: CompletableDeferred<com.sysadmindoc.alarmclock.data.preferences.PreferencesManager.ActiveAlarmUpdateResult>? = null
    ): Boolean {
        // Do NOT mutate activeAlarm in memory before DataStore ACK for Snooze state.
        // Memory update for SNOOZED occurs only upon confirmed COMMITTED result.
        if (snapshot == null) {
            if (targetGen != null) {
                activeAlarm.updateAndGet { current ->
                    if (current == null || current.matches(targetGen)) null else current
                }
            } else {
                activeAlarm.set(null)
            }
        } else if (snapshot.state == "FIRING") {
            activeAlarm.set(snapshot)
        }
        firingUiChanged()
        val enqueued = preferencesManager.enqueueActiveAlarmUpdate(snapshot, targetGen, ack)
        if (!enqueued) {
            Log.w(TAG, "Failed to enqueue active alarm update to PreferencesManager")
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "ACTIVE_ALARM_PERSISTENCE_ENQUEUE_FAILED",
                source = "AlarmService",
                alarmId = snapshot?.alarmId ?: targetGen?.alarmId ?: -1L,
                fireId = snapshot?.fireId ?: targetGen?.fireId ?: "",
                scheduledAt = snapshot?.scheduledAt ?: targetGen?.scheduledAt ?: 0L
            )
        }
        return enqueued
    }

    private fun restoreBackupSoundVolume(targetGen: AlarmGeneration? = null) {
        val originalVolume = backupSoundOriginalAlarmVolume ?: return
        val backupGen = backupSoundOriginalGeneration
        if (!playbackAuthority.shouldRestoreBackupVolume(backupGen, targetGen)) {
            return
        }
        backupSoundOriginalAlarmVolume = null
        backupSoundOriginalGeneration = null
        val audioManager = getSystemService(AUDIO_SERVICE) as? AudioManager ?: return
        try {
            val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_ALARM)
            audioManager.setStreamVolume(
                AudioManager.STREAM_ALARM,
                originalVolume.coerceIn(0, maxVol),
                0
            )
            AlarmVolumeRestore.finished(this)
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_AUDIO,
                status = AlarmIncidentEvent.STATUS_SUCCEEDED,
                reasonCode = "BACKUP_SOUND_VOLUME_RESTORED",
                source = "AlarmService"
            )
        } catch (e: Exception) {
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_AUDIO,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "BACKUP_SOUND_VOLUME_RESTORE_FAILED_${e.javaClass.simpleName}",
                source = "AlarmService"
            )
        }
    }

    private fun startAudio(alarm: Alarm, startGen: AlarmGeneration) {
        recordPlaybackState(PlaybackLifecycleState.PLAYBACK_ACTIVE)
        testAudioStarted.set(true)
        AlarmVolumeRestore.putBack(this)
        // Silent mode - skip audio entirely
        if (alarm.ringtoneUri == "silent" || AlarmHapticController.usesMutedAlarmAudio(alarm)) {
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_AUDIO,
                status = AlarmIncidentEvent.STATUS_SKIPPED,
                reasonCode = "SILENT_OR_HAPTIC_ONLY",
                source = "AlarmService",
                alarmId = startGen.alarmId,
                fireId = startGen.fireId,
                scheduledAt = startGen.scheduledAt
            )
            updateAlarmMediaSessionState(PlaybackState.STATE_PLAYING)
            return
        }

        // v1.11.2 (roadmap N2): Watch for in-progress / incoming calls so the
        // alarm audio can step out of the way without tearing down the rest
        // of the alarm. No-op on silent / haptic-only paths (we returned
        // above) and on tablets without telephony.
        registerCallObserver()

        // v1.5.1: Re-entry guard — the internet-radio error path re-calls
        // startAudio on serviceScope; without this, a transient failure
        // during the default-fallback path could recurse and leak
        // playback instances. The guard is released when the method returns.
        if (!audioStarting.compareAndSet(false, true)) {
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_AUDIO,
                status = AlarmIncidentEvent.STATUS_SKIPPED,
                reasonCode = "AUDIO_START_REENTRY_SKIPPED",
                source = "AlarmService",
                alarmId = startGen.alarmId,
                fireId = startGen.fireId,
                scheduledAt = startGen.scheduledAt
            )
            return
        }
        try {
            val pooledAlarm = alarm.ringtonePool.split(",")
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .takeIf { it.isNotEmpty() }
                ?.let { pool -> alarm.copy(ringtoneUri = pool.random()) }
                ?: alarm

            startAudioInternal(pooledAlarm, startGen)
        } finally {
            audioStarting.set(false)
        }
    }

    private fun startAudioInternal(alarm: Alarm, startGen: AlarmGeneration) {

        // F14: Spotify ringtone — open Spotify URI and skip in-app playback.
        // Only accept canonical Spotify schemes ("spotify:..." or
        // "https://open.spotify.com/...") so a typo'd setting can't accidentally
        // open the browser or another deep-linked app at alarm time.
        val spotifyUri = alarm.spotifyUri.trim()
        if (spotifyUri.isNotBlank() && (
                spotifyUri.startsWith("spotify:", ignoreCase = true) ||
                spotifyUri.startsWith("https://open.spotify.com/", ignoreCase = true)
            )
        ) {
            try {
                val parsed = Uri.parse(spotifyUri)
                val spotifyIntent = android.content.Intent(
                    android.content.Intent.ACTION_VIEW,
                    parsed
                ).apply {
                    setPackage("com.spotify.music")
                    addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                    putExtra("android.intent.extra.START_PLAYBACK", true)
                }
                // Verify Spotify is actually installed before launching; if not,
                // fall through to the default ringtone path so the alarm still
                // makes noise instead of silently no-oping.
                if (spotifyIntent.resolveActivity(packageManager) != null) {
                    val attemptToken = nextPlaybackToken(startGen)
                    startActivity(spotifyIntent)
                    updateAlarmMediaSessionState(PlaybackState.STATE_PLAYING)
                    recordIncidentAsync(
                        type = AlarmIncidentEvent.TYPE_AUDIO,
                        status = AlarmIncidentEvent.STATUS_SUCCEEDED,
                        reasonCode = "SPOTIFY_DELEGATED",
                        source = "AlarmService",
                        alarmId = startGen.alarmId,
                        fireId = startGen.fireId,
                        scheduledAt = startGen.scheduledAt
                    )
                    // Delegation is a promise, not proof. A background-activity
                    // start can be refused without throwing, and Spotify can
                    // open without playing (logged out, offline, free tier).
                    // Either way the alarm would be completely silent, so watch
                    // for real playback and fall back if none arrives.
                    armSpotifyPlaybackWatchdog(alarm, mediaStreamsBefore(), attemptToken)
                    return
                }
            } catch (_: Exception) {
                // Spotify not installed or URI invalid — fall through to default audio
            }
        }

        // Media3 is the only entry point. The MediaPlayer path below is not
        // dead: startMedia3DefaultFallback drops into it whenever Media3
        // cannot play, which is the safety net for the app's whole reason to
        // exist.
        startMedia3AudioInternal(alarm, startGen)
    }

    /**
     * commit(), not apply(): this marker has to outlive the process. The whole
     * point of it is that MissedAlarmUnlockReceiver finds it after this service
     * is gone, and a queued write that never flushed loses the missed alarm.
     */
    private fun recordMissedAlarmForReplay(missedAlarmId: Long, fireId: String = "") {
        val store = getSharedPreferences("missed_alarm_state", MODE_PRIVATE)
        runBlocking {
            com.sysadmindoc.alarmclock.receiver.MissedAlarmReplayPolicy.recordMissedAlarmMarker(
                store = store,
                alarmId = missedAlarmId,
                missedAtMs = System.currentTimeMillis(),
                fireId = fireId
            )
        }
    }

    private fun startMedia3AudioInternal(alarm: Alarm, startGen: AlarmGeneration) {
        val radioUrl = alarm.internetRadioUrl.trim()
        // https only: cleartext is blocked at this targetSdk, so an http stream
        // would stall until the watchdog escalated instead of failing fast.
        if (radioUrl.startsWith("https://", ignoreCase = true)) {
            if (startMedia3Radio(alarm, radioUrl, startGen)) {
                return
            }
        }

        val uri = if (alarm.ringtoneUri.isNotBlank()) {
            runCatching { Uri.parse(alarm.ringtoneUri) }.getOrNull()
        } else {
            RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
        } ?: run {
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_AUDIO,
                status = AlarmIncidentEvent.STATUS_SKIPPED,
                reasonCode = "NO_DEFAULT_TONE",
                source = "AlarmService",
                alarmId = startGen.alarmId,
                fireId = startGen.fireId,
                scheduledAt = startGen.scheduledAt
            )
            return
        }

        startMedia3Tone(alarm, SystemAlarmSound.whereItIs(this, uri), startGen)
    }

    private fun startMedia3Radio(alarm: Alarm, radioUrl: String, startGen: AlarmGeneration): Boolean {
        var playbackRef: AlarmPlaybackPlayer? = null
        val attemptToken = nextPlaybackToken(startGen)
        return try {
            val playbackStarted = AtomicBoolean(false)
            val playback = createMedia3Playback(
                mediaItem = MediaItem.fromUri(radioUrl),
                audioAttributes = AlarmAudioRouting.media3AlarmMusicAttributes(),
                repeatMode = Player.REPEAT_MODE_OFF,
                initialVolume = currentPlaybackGain(1f, alarm.volume),
                onReady = {
                    if (playbackAuthority.shouldProcessCallback(currentGeneration(), attemptToken, alarmPlayback, playbackRef)) {
                        playbackStarted.set(true)
                        cancelPlaybackWatchdog()
                        updateAlarmMediaSessionState(PlaybackState.STATE_PLAYING)
                        recordIncidentAsync(
                            type = AlarmIncidentEvent.TYPE_AUDIO,
                            status = AlarmIncidentEvent.STATUS_SUCCEEDED,
                            reasonCode = "MEDIA3_INTERNET_RADIO_STARTED",
                            source = "AlarmService",
                            alarmId = startGen.alarmId,
                            fireId = startGen.fireId,
                            scheduledAt = startGen.scheduledAt
                        )
                        if (alarm.overrideSystemVolume) {
                            setConfiguredAlarmStreamVolume(alarm, attemptToken)
                        }
                        playbackRampGain = 1f
                        applyPlaybackGain()
                    }
                },
                onEnded = {},
                onError = { error ->
                    val handoff = playbackAuthority.tryClaimFallbackHandoff(currentGeneration(), attemptToken)
                    if (handoff != null) {
                        cancelPlaybackWatchdog()
                        playbackRef?.let { releasePlaybackIfCurrent(it) }
                        recordIncidentAsync(
                            type = AlarmIncidentEvent.TYPE_AUDIO,
                            status = AlarmIncidentEvent.STATUS_FAILED,
                            reasonCode = "MEDIA3_INTERNET_RADIO_ERROR_${error.javaClass.simpleName}",
                            source = "AlarmService",
                            alarmId = startGen.alarmId,
                            fireId = startGen.fireId,
                            scheduledAt = startGen.scheduledAt
                        )
                        serviceScope.launch(Dispatchers.Main.immediate) { escalateMedia3PlaybackFailure(alarm, handoff) }
                    }
                }
            )
            playbackRef = playback
            alarmPlayback = playback
            armMedia3PlaybackWatchdog(alarm, playback, playbackStarted, attemptToken)
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_AUDIO,
                status = AlarmIncidentEvent.STATUS_REQUESTED,
                reasonCode = "MEDIA3_INTERNET_RADIO_PREPARING",
                source = "AlarmService",
                alarmId = startGen.alarmId,
                fireId = startGen.fireId,
                scheduledAt = startGen.scheduledAt
            )
            true
        } catch (e: Exception) {
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_AUDIO,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "MEDIA3_INTERNET_RADIO_SETUP_FAILED_${e.javaClass.simpleName}",
                source = "AlarmService",
                alarmId = startGen.alarmId,
                fireId = startGen.fireId,
                scheduledAt = startGen.scheduledAt
            )
            try { playbackRef?.stopAndRelease() } catch (_: Exception) {}
            val handoff = playbackAuthority.tryClaimFallbackHandoff(currentGeneration(), attemptToken)
            if (handoff != null) {
                if (playbackAuthority.shouldReleaseGlobalPlayback(currentGeneration(), attemptToken, alarmPlayback, playbackRef)) {
                    alarmPlayback = null
                }
            }
            false
        }
    }

    private fun startMedia3Tone(alarm: Alarm, uri: Uri, startGen: AlarmGeneration) {
        var playbackRef: AlarmPlaybackPlayer? = null
        val attemptToken = nextPlaybackToken(startGen)
        try {
            val fadeInMs = alarm.gradualVolumeSeconds * 1000L
            playbackRampGain = if (fadeInMs > 0) 0f else 1f
            val initialVolume = currentPlaybackGain(playbackRampGain, alarm.volume)
            val playbackStarted = AtomicBoolean(false)
            val playback = createMedia3Playback(
                mediaItem = MediaItem.fromUri(uri),
                audioAttributes = AlarmAudioRouting.media3AlarmSonificationAttributes(),
                repeatMode = if (alarm.dismissAtRingtoneEnd) Player.REPEAT_MODE_OFF else Player.REPEAT_MODE_ONE,
                initialVolume = initialVolume,
                onReady = {
                    if (playbackAuthority.shouldProcessCallback(currentGeneration(), attemptToken, alarmPlayback, playbackRef)) {
                        playbackStarted.set(true)
                        cancelPlaybackWatchdog()
                        seekToRandomPoolOffset(alarm, playbackRef)
                        if (alarm.overrideSystemVolume) {
                            setConfiguredAlarmStreamVolume(alarm, attemptToken)
                        }
                        applyPlaybackGain()
                        updateAlarmMediaSessionState(PlaybackState.STATE_PLAYING)
                        recordIncidentAsync(
                            type = AlarmIncidentEvent.TYPE_AUDIO,
                            status = AlarmIncidentEvent.STATUS_SUCCEEDED,
                            reasonCode = "MEDIA3_PLAYER_STARTED",
                            source = "AlarmService",
                            alarmId = startGen.alarmId,
                            fireId = startGen.fireId,
                            scheduledAt = startGen.scheduledAt
                        )
                    }
                },
                onEnded = {
                    if (alarm.dismissAtRingtoneEnd && playbackAuthority.shouldProcessCallback(currentGeneration(), attemptToken, alarmPlayback, playbackRef)) {
                        serviceScope.launch(Dispatchers.Main.immediate) { dismissAlarm(startGen.alarmId, startGen) }
                    }
                },
                onError = { error ->
                    val handoff = playbackAuthority.tryClaimFallbackHandoff(currentGeneration(), attemptToken)
                    if (handoff != null) {
                        cancelPlaybackWatchdog()
                        playbackRef?.let { releasePlaybackIfCurrent(it) }
                        recordIncidentAsync(
                            type = AlarmIncidentEvent.TYPE_AUDIO,
                            status = AlarmIncidentEvent.STATUS_FAILED,
                            reasonCode = "MEDIA3_PLAYER_FAILED_${error.javaClass.simpleName}",
                            source = "AlarmService",
                            alarmId = startGen.alarmId,
                            fireId = startGen.fireId,
                            scheduledAt = startGen.scheduledAt
                        )
                        escalateMedia3PlaybackFailure(alarm, handoff)
                    }
                }
            )
            playbackRef = playback
            alarmPlayback = playback
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_AUDIO,
                status = AlarmIncidentEvent.STATUS_REQUESTED,
                reasonCode = "MEDIA3_PLAYER_PREPARING",
                source = "AlarmService",
                alarmId = startGen.alarmId,
                fireId = startGen.fireId,
                scheduledAt = startGen.scheduledAt
            )

            // If the player never reaches READY (for example, a stream stuck
            // buffering with no onPlayerError), escalate before the delayed
            // backup-sound timer gets a chance to fire.
            armMedia3PlaybackWatchdog(alarm, playback, playbackStarted, attemptToken)

            if (fadeInMs > 0) {
                volumeJob = serviceScope.launch {
                    val steps = 50
                    val stepDelay = fadeInMs / steps
                    for (i in 1..steps) {
                        delay(stepDelay)
                        if (!playbackAuthority.shouldProcessCallback(currentGeneration(), attemptToken)) break
                        val volume = i.toFloat() / steps
                        playbackRampGain = volume
                        applyPlaybackGain()
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to start Media3 alarm sound; falling back to default tone", e)
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_AUDIO,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "MEDIA3_PLAYER_SETUP_FAILED_${e.javaClass.simpleName}",
                source = "AlarmService",
                alarmId = startGen.alarmId,
                fireId = startGen.fireId,
                scheduledAt = startGen.scheduledAt
            )
            try { playbackRef?.stopAndRelease() } catch (_: Exception) {}
            val handoff = playbackAuthority.tryClaimFallbackHandoff(currentGeneration(), attemptToken)
            if (handoff != null) {
                if (playbackAuthority.shouldReleaseGlobalPlayback(currentGeneration(), attemptToken, alarmPlayback, playbackRef)) {
                    alarmPlayback = null
                }
                escalateMedia3PlaybackFailure(alarm, handoff)
            }
        }
    }

    private fun armMedia3PlaybackWatchdog(
        alarm: Alarm,
        playback: AlarmPlaybackPlayer,
        playbackStarted: AtomicBoolean,
        attemptToken: PlaybackAttemptToken
    ) {
        cancelPlaybackWatchdog()
        playbackWatchdogJob = serviceScope.launch(Dispatchers.Main.immediate) {
            delay(PLAYBACK_START_TIMEOUT_MS)
            val isOwner = !playbackStarted.get() && playbackAuthority.shouldProcessCallback(currentGeneration(), attemptToken, alarmPlayback, playback)
            if (isOwner) {
                val handoff = playbackAuthority.tryClaimFallbackHandoff(currentGeneration(), attemptToken)
                if (handoff != null) {
                    recordIncidentAsync(
                        type = AlarmIncidentEvent.TYPE_AUDIO,
                        status = AlarmIncidentEvent.STATUS_FAILED,
                        reasonCode = "MEDIA3_PLAYER_STALL_TIMEOUT",
                        source = "AlarmService",
                        alarmId = attemptToken.generation.alarmId,
                        fireId = attemptToken.generation.fireId,
                        scheduledAt = attemptToken.generation.scheduledAt
                    )
                    releasePlaybackIfCurrent(playback)
                    escalateMedia3PlaybackFailure(alarm, handoff)
                }
            }
        }
    }

    /**
     * Falls back to the in-app tone when nothing is actually playing a few
     * seconds after Spotify was handed the alarm.
     */
    /**
     * How many media streams are playing right now.
     *
     * `isMusicActive` alone is not proof Spotify started: a podcast or
     * white-noise app the user fell asleep to keeps it true, and the alarm
     * would stay silent while the watchdog congratulated itself. Counting
     * active media configurations lets a *new* stream be distinguished from
     * one that was already running.
     */
    private fun mediaStreamsBefore(): Int {
        val audioManager = getSystemService(AUDIO_SERVICE) as? AudioManager ?: return 0
        return runCatching {
            audioManager.activePlaybackConfigurations.count {
                it.audioAttributes.usage == AudioAttributes.USAGE_MEDIA
            }
        }.getOrDefault(if (audioManager.isMusicActive) 1 else 0)
    }

    private fun armSpotifyPlaybackWatchdog(
        alarm: Alarm,
        mediaStreamsAtLaunch: Int,
        attemptToken: PlaybackAttemptToken
    ) {
        cancelPlaybackWatchdog()
        playbackWatchdogJob = serviceScope.launch(Dispatchers.Main.immediate) {
            delay(PLAYBACK_START_TIMEOUT_MS)
            if (!playbackAuthority.shouldProcessCallback(currentGeneration(), attemptToken) || alarmPlayback != null) return@launch
            val audioManager = getSystemService(AUDIO_SERVICE) as? AudioManager
            val started = audioManager != null && mediaStreamsBefore() > mediaStreamsAtLaunch
            if (started) {
                recordIncidentAsync(
                    type = AlarmIncidentEvent.TYPE_AUDIO,
                    status = AlarmIncidentEvent.STATUS_SUCCEEDED,
                    reasonCode = "SPOTIFY_PLAYBACK_CONFIRMED",
                    source = "AlarmService",
                    alarmId = attemptToken.generation.alarmId,
                    fireId = attemptToken.generation.fireId,
                    scheduledAt = attemptToken.generation.scheduledAt
                )
                return@launch
            }
            val activeBridge = resolveActiveSessionBridge()
            if (activeBridge != null && currentCanonicalSession != null) {
                val lease = currentCanonicalOwnerLease
                if (lease == null || !activeBridge.verifyCanonicalForegroundOwnerStillCurrent(lease.sessionId, lease)) {
                    return@launch
                }
            }
            val handoff = playbackAuthority.tryClaimFallbackHandoff(currentGeneration(), attemptToken)
            if (handoff != null) {
                recordIncidentAsync(
                    type = AlarmIncidentEvent.TYPE_AUDIO,
                    status = AlarmIncidentEvent.STATUS_FAILED,
                    reasonCode = "SPOTIFY_FALLBACK",
                    source = "AlarmService",
                    alarmId = attemptToken.generation.alarmId,
                    fireId = attemptToken.generation.fireId,
                    scheduledAt = attemptToken.generation.scheduledAt
                )
                startMedia3DefaultFallback(alarm, handoff)
            }
        }
    }

    private fun cancelPlaybackWatchdog(ownerToken: PlaybackAttemptToken? = null) {
        if (ownerToken != null && !playbackAuthority.shouldProcessCallback(currentGeneration(), ownerToken)) {
            return
        }
        playbackWatchdogJob?.cancel()
        playbackWatchdogJob = null
    }

    private fun escalateMedia3PlaybackFailure(
        alarm: Alarm,
        handoffToken: PlaybackAttemptToken
    ) {
        val fallbackToken = playbackAuthority.tryConsumeFallbackHandoffAndActivate(currentGeneration(), handoffToken)
            ?: return

        playbackAuthority.cancelWatchdogIfActive(currentGeneration(), fallbackToken) {
            cancelPlaybackWatchdog()
        }

        playbackAuthority.setRoutingAttemptToken(fallbackToken)
        if (alarm.overrideSystemVolume) {
            setConfiguredAlarmStreamVolume(alarm, fallbackToken)
        }
        playbackAuthority.executeIfActive(currentGeneration(), fallbackToken) {
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_AUDIO,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "MEDIA3_FALLBACK_ROUTING_FORCED",
                source = "AlarmService",
                alarmId = fallbackToken.generation.alarmId,
                fireId = fallbackToken.generation.fireId,
                scheduledAt = fallbackToken.generation.scheduledAt
            )
        }
        startMedia3DefaultFallbackInternal(alarm, fallbackToken)
    }

    private fun startMedia3DefaultFallback(
        alarm: Alarm,
        handoffToken: PlaybackAttemptToken
    ) {
        val fallbackToken = playbackAuthority.tryConsumeFallbackHandoffAndActivate(currentGeneration(), handoffToken)
            ?: return
        startMedia3DefaultFallbackInternal(alarm, fallbackToken)
    }

    private fun startMedia3DefaultFallbackInternal(
        alarm: Alarm,
        fallbackToken: PlaybackAttemptToken
    ) {
        playbackAuthority.cancelWatchdogIfActive(currentGeneration(), fallbackToken) {
            cancelPlaybackWatchdog()
        }
        playbackAuthority.executeIfActive(currentGeneration(), fallbackToken) {
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_AUDIO,
                status = AlarmIncidentEvent.STATUS_REQUESTED,
                reasonCode = "MEDIA3_DEFAULT_FALLBACK_TO_LEGACY",
                source = "AlarmService",
                alarmId = fallbackToken.generation.alarmId,
                fireId = fallbackToken.generation.fireId,
                scheduledAt = fallbackToken.generation.scheduledAt
            )
        }
        startMediaPlayerAudioInternal(
            alarm.copy(
                internetRadioUrl = "",
                spotifyUri = ""
            ),
            fallbackToken.generation,
            preActivatedToken = fallbackToken
        )
    }

    private fun startAudioWithToken(
        alarm: Alarm,
        token: PlaybackAttemptToken
    ) {
        if (!playbackAuthority.shouldProcessCallback(currentGeneration(), token)) return
        if (!isPlaybackOwnerStillCurrent()) return
        val pooledAlarm = alarm.ringtonePool.split(",")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .takeIf { it.isNotEmpty() }
            ?.let { pool -> alarm.copy(ringtoneUri = pool.random()) }
            ?: alarm
        startMediaPlayerAudioInternal(pooledAlarm, token.generation, preActivatedToken = token)
    }

    @AndroidXOptIn(UnstableApi::class)
    private fun createMedia3Playback(
        mediaItem: MediaItem,
        audioAttributes: androidx.media3.common.AudioAttributes,
        repeatMode: Int,
        initialVolume: Float,
        onReady: () -> Unit,
        onEnded: () -> Unit,
        onError: (PlaybackException) -> Unit
    ): AlarmPlaybackPlayer {
        return callOnPlaybackMainThread {
            var readyReported = false
            val player = ExoPlayer.Builder(this)
                .setLooper(Looper.getMainLooper())
                .build()
                .apply {
                    setAudioAttributes(audioAttributes, false)
                    setMediaItem(mediaItem)
                    this.repeatMode = repeatMode
                    volume = initialVolume.coerceIn(0f, 1f)
                    addListener(object : Player.Listener {
                        override fun onPlaybackStateChanged(playbackState: Int) {
                            when (playbackState) {
                                Player.STATE_READY -> {
                                    if (!readyReported) {
                                        readyReported = true
                                        onReady()
                                    }
                                }
                                Player.STATE_ENDED -> onEnded()
                                // Buffering and idle are transitions, not
                                // outcomes. The playback watchdog is what
                                // catches a ring that never leaves either.
                                Player.STATE_BUFFERING, Player.STATE_IDLE -> Unit
                            }
                        }

                        override fun onPlayerError(error: PlaybackException) {
                            onError(error)
                        }
                    })
                    prepare()
                    playWhenReady = true
                }
            forcedSpeakerDevice()?.let { runCatching { player.setPreferredAudioDevice(it) } }
            Media3AlarmPlaybackPlayer(player)
        }
    }

    /**
     * The built-in speaker to force alarm output to when the user enabled
     * "use phone speakers", or null to keep default routing. Never overrides
     * system-managed hearing-aid / BLE devices.
     */
    private fun forcedSpeakerDevice(): android.media.AudioDeviceInfo? {
        val attemptToken = playbackAuthority.activeAttemptToken()
        val usePhoneSpeakers = playbackAuthority.isRoutingActive(attemptToken) ||
            preferencesManager.getCachedSettings().usePhoneSpeakers
        if (!usePhoneSpeakers) return null
        val audioManager = getSystemService(AUDIO_SERVICE) as? AudioManager ?: return null
        val outputTypes = audioManager
            .getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .map { it.type }
        if (!AlarmAudioRouting.shouldForceBuiltInSpeaker(usePhoneSpeakers, outputTypes)) {
            return null
        }
        return AlarmAudioRouting.builtInSpeaker(audioManager)
    }

    private fun releasePlaybackIfCurrent(playback: AlarmPlaybackPlayer) {
        try { playback.stopAndRelease() } catch (_: Exception) {}
        if (alarmPlayback === playback) {
            alarmPlayback = null
        }
    }

    private fun setConfiguredAlarmStreamVolume(alarm: Alarm) {
        setConfiguredAlarmStreamVolume(alarm, null)
    }

    private fun setConfiguredAlarmStreamVolume(
        alarm: Alarm,
        token: PlaybackAttemptToken?
    ) {
        if (alarm.volume <= 0) return
        val targetGen = token?.generation ?: currentGeneration() ?: return
        if (token != null && !playbackAuthority.shouldMutateAudio(currentGeneration(), token)) {
            return
        }
        val audioManager = getSystemService(AUDIO_SERVICE) as? AudioManager ?: return
        runCatching {
            if (backupSoundOriginalAlarmVolume == null || backupSoundOriginalGeneration?.matches(targetGen) != true) {
                backupSoundOriginalAlarmVolume = AlarmPreviewVolume.takeOver(audioManager)
                backupSoundOriginalGeneration = targetGen
            }
            val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_ALARM)
            val targetVol = if (backupSoundEscalated) maxVol
                else alarmStreamStep(maxVol, alarm.volume)
            backupSoundOriginalAlarmVolume?.let { AlarmVolumeRestore.remember(this, it, targetVol) }
            audioManager.setStreamVolume(AudioManager.STREAM_ALARM, targetVol, 0)
        }.onFailure { error ->
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_AUDIO,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "CONFIGURED_ALARM_VOLUME_FAILED_${error.javaClass.simpleName}",
                source = "AlarmService",
                alarmId = targetGen.alarmId,
                fireId = targetGen.fireId,
                scheduledAt = targetGen.scheduledAt
            )
        }
    }

    private fun startMediaPlayerAudioInternal(
        alarm: Alarm,
        startGen: AlarmGeneration,
        preActivatedToken: PlaybackAttemptToken? = null
    ) {
        val attemptToken = preActivatedToken ?: nextPlaybackToken(startGen)
        if (!playbackAuthority.shouldProcessCallback(currentGeneration(), attemptToken)) return

        // v1.2.0: Internet radio stream. Defensive: only accept http(s) URLs so a
        // malformed setting can't crash MediaPlayer with an unknown scheme.
        val radioUrl = alarm.internetRadioUrl.trim()
        // https only: cleartext is blocked at this targetSdk, so an http stream
        // would stall until the watchdog escalated instead of failing fast.
        if (radioUrl.startsWith("https://", ignoreCase = true)) {
            var radioPlayback: AlarmPlaybackPlayer? = null
            try {
                val player = MediaPlayer()
                val playback = MediaPlayerAlarmPlaybackPlayer(player)
                if (!playbackAuthority.shouldProcessCallback(currentGeneration(), attemptToken)) {
                    try { playback.stopAndRelease() } catch (_: Exception) {}
                    return
                }
                radioPlayback = playback
                alarmPlayback = playback
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    forcedSpeakerDevice()?.let { runCatching { player.setPreferredDevice(it) } }
                }
                player.apply {
                    setAudioAttributes(AlarmAudioRouting.alarmMusicAttributes())
                    setDataSource(radioUrl)
                    isLooping = false  // Streams don't loop
                    setOnPreparedListener { mp ->
                        if (playbackAuthority.shouldProcessCallback(currentGeneration(), attemptToken, alarmPlayback, playback)) {
                            mp.start()
                            updateAlarmMediaSessionState(PlaybackState.STATE_PLAYING)
                            recordIncidentAsync(
                                type = AlarmIncidentEvent.TYPE_AUDIO,
                                status = AlarmIncidentEvent.STATUS_SUCCEEDED,
                                reasonCode = "INTERNET_RADIO_STARTED",
                                source = "AlarmService",
                                alarmId = startGen.alarmId,
                                fireId = startGen.fireId,
                                scheduledAt = startGen.scheduledAt
                            )
                            if (alarm.overrideSystemVolume) {
                                setConfiguredAlarmStreamVolume(alarm, attemptToken)
                            }
                            playbackRampGain = 1f
                            applyPlaybackGain()
                        }
                    }
                    // Without an OnErrorListener, a stream failure (DNS, 404, codec
                    // mismatch) results in a silent alarm — fall back to the device
                    // default ringtone via the standard path below.
                    setOnErrorListener { mp, _, _ ->
                        val handoff = playbackAuthority.tryClaimFallbackHandoff(currentGeneration(), attemptToken)
                        try { playback.stopAndRelease() } catch (_: Exception) {}
                        if (playbackAuthority.shouldReleaseGlobalPlayback(currentGeneration(), attemptToken, alarmPlayback, playback)) {
                            alarmPlayback = null
                        }
                        recordIncidentAsync(
                            type = AlarmIncidentEvent.TYPE_AUDIO,
                            status = AlarmIncidentEvent.STATUS_FAILED,
                            reasonCode = "INTERNET_RADIO_ERROR",
                            source = "AlarmService",
                            alarmId = startGen.alarmId,
                            fireId = startGen.fireId,
                            scheduledAt = startGen.scheduledAt
                        )
                        if (handoff != null) {
                            val fallbackToken = playbackAuthority.tryConsumeFallbackHandoffAndActivate(currentGeneration(), handoff)
                            if (fallbackToken != null) {
                                serviceScope.launch(Dispatchers.Main.immediate) {
                                    startAudioWithToken(alarm.copy(internetRadioUrl = ""), fallbackToken)
                                }
                            }
                        }
                        true
                    }
                    prepareAsync()
                }
                recordIncidentAsync(
                    type = AlarmIncidentEvent.TYPE_AUDIO,
                    status = AlarmIncidentEvent.STATUS_REQUESTED,
                    reasonCode = "INTERNET_RADIO_PREPARING",
                    source = "AlarmService",
                    alarmId = startGen.alarmId,
                    fireId = startGen.fireId,
                    scheduledAt = startGen.scheduledAt
                )
                return  // Radio handles playback
            } catch (e: Exception) {
                recordIncidentAsync(
                    type = AlarmIncidentEvent.TYPE_AUDIO,
                    status = AlarmIncidentEvent.STATUS_FAILED,
                    reasonCode = "INTERNET_RADIO_SETUP_FAILED_${e.javaClass.simpleName}",
                    source = "AlarmService",
                    alarmId = startGen.alarmId,
                    fireId = startGen.fireId,
                    scheduledAt = startGen.scheduledAt
                )
                try { radioPlayback?.stopAndRelease() } catch (_: Exception) {}
                if (playbackAuthority.shouldReleaseGlobalPlayback(currentGeneration(), attemptToken, alarmPlayback, radioPlayback)) {
                    alarmPlayback = null
                }
            }
        }

        val uri = if (alarm.ringtoneUri.isNotBlank()) {
            runCatching { Uri.parse(alarm.ringtoneUri) }.getOrNull()
        } else {
            RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
        } ?: run {
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_AUDIO,
                status = AlarmIncidentEvent.STATUS_SKIPPED,
                reasonCode = "NO_DEFAULT_TONE",
                source = "AlarmService",
                alarmId = startGen.alarmId,
                fireId = startGen.fireId,
                scheduledAt = startGen.scheduledAt
            )
            return
        }

        var configuredPlayback: AlarmPlaybackPlayer? = null
        try {
            val fadeInMs = alarm.gradualVolumeSeconds * 1000L
            val player = MediaPlayer()
            val playback = MediaPlayerAlarmPlaybackPlayer(player)
            if (!playbackAuthority.shouldProcessCallback(currentGeneration(), attemptToken)) {
                try { playback.stopAndRelease() } catch (_: Exception) {}
                return
            }
            configuredPlayback = playback
            val holder = PlayerCallbackStateHolder(attemptToken, playback, isDefaultFallbackStage = false)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                forcedSpeakerDevice()?.let { runCatching { player.setPreferredDevice(it) } }
            }
            player.apply {
                setAudioAttributes(AlarmAudioRouting.alarmSonificationAttributes())
                setDataSource(applicationContext, uri)
                isLooping = !alarm.dismissAtRingtoneEnd
                if (alarm.dismissAtRingtoneEnd) {
                    setOnCompletionListener {
                        if (playbackAuthority.shouldProcessCallback(currentGeneration(), attemptToken, alarmPlayback, playback)) {
                            serviceScope.launch(Dispatchers.Main.immediate) { dismissAlarm(startGen.alarmId, startGen) }
                        }
                    }
                }
                setOnPreparedListener { mp ->
                    AlarmPlayerCallbackSeam.handleOnPrepared(
                        authority = playbackAuthority,
                        currentGenSupplier = { currentGeneration() },
                        holder = holder,
                        mediaPlayerStartAction = {
                            seekToRandomPoolOffset(alarm, playback)
                            if (alarm.overrideSystemVolume) {
                                setConfiguredAlarmStreamVolume(alarm, attemptToken)
                            }
                            playbackRampGain = if (fadeInMs > 0) 0f else 1f
                            val initialGain = currentPlaybackGain(playbackRampGain, alarm.volume)
                            mp.setVolume(initialGain, initialGain)
                            mp.start()
                            updateAlarmMediaSessionState(PlaybackState.STATE_PLAYING)
                            recordIncidentAsync(
                                type = AlarmIncidentEvent.TYPE_AUDIO,
                                status = AlarmIncidentEvent.STATUS_SUCCEEDED,
                                reasonCode = "MEDIA_PLAYER_STARTED",
                                source = "AlarmService",
                                alarmId = startGen.alarmId,
                                fireId = startGen.fireId,
                                scheduledAt = startGen.scheduledAt
                            )
                            if (fadeInMs > 0) {
                                volumeJob = serviceScope.launch(Dispatchers.Main.immediate) {
                                    val steps = 50
                                    val stepDelay = fadeInMs / steps
                                    for (i in 1..steps) {
                                        delay(stepDelay)
                                        if (!playbackAuthority.shouldProcessCallback(currentGeneration(), attemptToken)) break
                                        val volume = i.toFloat() / steps
                                        playbackRampGain = volume
                                        applyPlaybackGain()
                                    }
                                }
                            }
                        },
                        currentPlaybackSupplier = { alarmPlayback },
                        publishPlaybackConsumer = { alarmPlayback = it },
                        clearPlaybackConsumer = { alarmPlayback = null },
                        triggerFallbackAction = { fallbackToken ->
                            serviceScope.launch(Dispatchers.Main.immediate) {
                                startDefaultFallbackAsync(alarm, startGen, fallbackToken)
                            }
                        }
                    )
                }
                setOnErrorListener { mp, _, _ ->
                    AlarmPlayerCallbackSeam.handleOnError(
                        authority = playbackAuthority,
                        currentGenSupplier = { currentGeneration() },
                        holder = holder,
                        currentPlaybackSupplier = { alarmPlayback },
                        clearPlaybackConsumer = { alarmPlayback = null },
                        triggerFallbackAction = { fallbackToken ->
                            serviceScope.launch(Dispatchers.Main.immediate) {
                                startDefaultFallbackAsync(alarm, startGen, fallbackToken)
                            }
                        }
                    )
                    true
                }
                prepareAsync()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to start configured alarm sound; falling back to default tone", e)
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_AUDIO,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "MEDIA_PLAYER_FAILED_${e.javaClass.simpleName}",
                source = "AlarmService",
                alarmId = startGen.alarmId,
                fireId = startGen.fireId,
                scheduledAt = startGen.scheduledAt
            )
            try { configuredPlayback?.stopAndRelease() } catch (_: Exception) {}
            val handoff = playbackAuthority.tryClaimFallbackHandoff(currentGeneration(), attemptToken)
            if (handoff != null) {
                if (playbackAuthority.shouldReleaseGlobalPlayback(currentGeneration(), attemptToken, alarmPlayback, configuredPlayback)) {
                    alarmPlayback = null
                }
                val fallbackToken = playbackAuthority.tryConsumeFallbackHandoffAndActivate(currentGeneration(), handoff)
                if (fallbackToken != null) {
                    serviceScope.launch(Dispatchers.Main.immediate) {
                        startDefaultFallbackAsync(alarm, startGen, fallbackToken)
                    }
                }
            }
        }
    }

    private fun startDefaultFallbackAsync(
        alarm: Alarm,
        startGen: AlarmGeneration,
        fallbackToken: PlaybackAttemptToken
    ) {
        if (!playbackAuthority.shouldProcessCallback(currentGeneration(), fallbackToken)) return
        if (!isPlaybackOwnerStillCurrent()) return
        var fallbackPlayback: AlarmPlaybackPlayer? = null
        var fallbackHolder: PlayerCallbackStateHolder? = null
        try {
            val fallbackUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            if (fallbackUri != null) {
                val player = MediaPlayer()
                val playback = MediaPlayerAlarmPlaybackPlayer(player)
                fallbackPlayback = playback
                val holder = PlayerCallbackStateHolder(fallbackToken, playback, isDefaultFallbackStage = true)
                fallbackHolder = holder
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    forcedSpeakerDevice()?.let { runCatching { player.setPreferredDevice(it) } }
                }
                player.apply {
                    setAudioAttributes(AlarmAudioRouting.alarmSonificationAttributes())
                    setDataSource(applicationContext, fallbackUri)
                    isLooping = true
                    setOnPreparedListener { mp ->
                        AlarmPlayerCallbackSeam.handleOnPrepared(
                            authority = playbackAuthority,
                            currentGenSupplier = { currentGeneration() },
                            holder = holder,
                            mediaPlayerStartAction = {
                                if (alarm.overrideSystemVolume) {
                                    setConfiguredAlarmStreamVolume(alarm, fallbackToken)
                                }
                                playbackRampGain = 1f
                                val gain = currentPlaybackGain(playbackRampGain, alarm.volume)
                                mp.setVolume(gain, gain)
                                mp.start()
                                updateAlarmMediaSessionState(PlaybackState.STATE_PLAYING)
                                recordIncidentAsync(
                                    type = AlarmIncidentEvent.TYPE_AUDIO,
                                    status = AlarmIncidentEvent.STATUS_SUCCEEDED,
                                    reasonCode = "DEFAULT_FALLBACK_STARTED",
                                    source = "AlarmService",
                                    alarmId = startGen.alarmId,
                                    fireId = startGen.fireId,
                                    scheduledAt = startGen.scheduledAt
                                )
                            },
                            currentPlaybackSupplier = { alarmPlayback },
                            publishPlaybackConsumer = { alarmPlayback = it },
                            clearPlaybackConsumer = { alarmPlayback = null },
                            triggerFallbackAction = {}
                        )
                    }
                    setOnErrorListener { mp, _, _ ->
                        AlarmPlayerCallbackSeam.handleOnError(
                            authority = playbackAuthority,
                            currentGenSupplier = { currentGeneration() },
                            holder = holder,
                            currentPlaybackSupplier = { alarmPlayback },
                            clearPlaybackConsumer = { alarmPlayback = null },
                            triggerFallbackAction = {}
                        )
                        recordIncidentAsync(
                            type = AlarmIncidentEvent.TYPE_AUDIO,
                            status = AlarmIncidentEvent.STATUS_FAILED,
                            reasonCode = "DEFAULT_FALLBACK_FAILED_ON_ERROR",
                            source = "AlarmService",
                            alarmId = startGen.alarmId,
                            fireId = startGen.fireId,
                            scheduledAt = startGen.scheduledAt
                        )
                        startBuiltInAlarmTone(alarm, startGen, fallbackToken)
                        true
                    }
                    prepareAsync()
                }
            }
        } catch (fallbackError: Exception) {
            Log.w(TAG, "Failed to initialize default fallback sound", fallbackError)
            if (fallbackHolder != null) {
                fallbackHolder.markTerminalAndRelease()
            } else {
                try { fallbackPlayback?.stopAndRelease() } catch (_: Exception) {}
            }
            if (playbackAuthority.shouldReleaseGlobalPlayback(currentGeneration(), fallbackToken, alarmPlayback, fallbackPlayback)) {
                alarmPlayback = null
            }
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_AUDIO,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "DEFAULT_FALLBACK_FAILED_${fallbackError.javaClass.simpleName}",
                source = "AlarmService",
                alarmId = startGen.alarmId,
                fireId = startGen.fireId,
                scheduledAt = startGen.scheduledAt
            )
            startBuiltInAlarmTone(alarm, startGen, fallbackToken)
        }
    }

    /**
     * Neither the configured nor the system sound could be opened, for example right after the first unlock,
     * before the media scan registered it. Published as the current player, so gain and stop work as usual.
     */
    private fun startBuiltInAlarmTone(alarm: Alarm, startGen: AlarmGeneration, token: PlaybackAttemptToken) {
        if (!isPlaybackOwnerStillCurrent() || !isBuiltInAlarmToneAllowed(contentResolver)) return
        val playback = ToneAlarmPlaybackPlayer()
        if (!playbackAuthority.publishPlaybackIfActive(currentGeneration(), token) { alarmPlayback = playback }) return
        try {
            if (alarm.overrideSystemVolume) {
                setConfiguredAlarmStreamVolume(alarm, token)
            }
            playbackRampGain = 1f
            applyPlaybackGain()
            updateAlarmMediaSessionState(PlaybackState.STATE_PLAYING)
            Log.w(TAG, "No alarm sound could be opened; using the built-in tone for alarm ${startGen.alarmId}")
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_AUDIO,
                status = AlarmIncidentEvent.STATUS_SUCCEEDED,
                reasonCode = "DEFAULT_FALLBACK_STARTED",
                source = "AlarmService",
                alarmId = startGen.alarmId,
                fireId = startGen.fireId,
                scheduledAt = startGen.scheduledAt
            )
        } catch (e: Exception) {
            Log.w(TAG, "Failed to start the built-in alarm tone", e)
            playback.stopAndRelease()
            if (alarmPlayback === playback) alarmPlayback = null
        }
    }

    private fun seekToRandomPoolOffset(alarm: Alarm, playback: AlarmPlaybackPlayer?) {
        if (alarm.ringtonePool.isBlank() || playback == null) return
        // Dismiss-at-ringtone-end auto-dismisses when the track finishes;
        // combined with a random start offset the guaranteed ring window
        // shrinks to the ~15 s seek tail — far too short to wake anyone.
        // A pool alarm with that mode always plays from the top.
        if (alarm.dismissAtRingtoneEnd) return
        val offset = randomRingtoneStartOffsetMs(
            durationMs = playback.durationMs(),
            randomUnit = kotlin.random.Random.nextDouble()
        )
        if (offset > 0L) {
            runCatching { playback.seekTo(offset) }
        }
    }

    private fun startVibration(
        alarm: Alarm,
        startGen: AlarmGeneration? = currentGeneration(),
        expectedDeliveryEpoch: Long = deliveryEpoch.get(),
        activeBridge: AlarmSessionRuntimeBridge? = null,
        expectedOwnerLease: com.sysadmindoc.alarmclock.domain.session.ForegroundOwnerLease? = null
    ) {
        if (startGen == null || !isDeliveryEpochCurrent(expectedDeliveryEpoch, startGen) || !isPlaybackOwnerStillCurrent()) {
            Log.w(TAG, "Aborting startVibration: generation or delivery epoch invalidated")
            return
        }
        if (activeBridge != null && (
                expectedOwnerLease == null ||
                    currentCanonicalOwnerLease != expectedOwnerLease ||
                    !activeBridge.isOwnerLeaseCurrent(expectedOwnerLease)
                )
        ) {
            Log.w(TAG, "Aborting startVibration: canonical owner lease invalidated")
            return
        }
        val gate = getGate()
        if (gate.isEnabled) {
            val activeNonce = currentActiveNonce
            if (activeNonce == null || gate.arbiter.activeHandle?.activeNonce != activeNonce) {
                Log.w(TAG, "Aborting startVibration: preemption occurred before vibration onset")
                return
            }
        }
        testVibrationStarted.set(true)
        vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
        // Devices without a vibrator (some tablets, Wear shells, emulators) — skip silently.
        if (vibrator == null || vibrator?.hasVibrator() != true) return

        if (Build.VERSION.SDK_INT >= 36 && startEscalatingEnvelope(alarm)) {
            return
        }

        if (
            alarm.vibrationPattern != "escalating" &&
            AlarmHapticController.usesHapticOnlyProfile(alarm) &&
            startHapticOnlyCompositionLoop(startGen, expectedDeliveryEpoch, activeBridge, expectedOwnerLease)
        ) {
            return
        }

        val waveform = AlarmHapticController.waveform(alarm)

        val vibrationAttributes = alarmVibrationAttributes()
        if (!isDeliveryEpochCurrent(expectedDeliveryEpoch, startGen) || !isPlaybackOwnerStillCurrent()) return
        if (vibrator?.hasAmplitudeControl() == true) {
            vibrator?.vibrate(
                VibrationEffect.createWaveform(waveform.pattern, waveform.amplitudes, 0),
                vibrationAttributes
            )
        } else {
            vibrator?.vibrate(VibrationEffect.createWaveform(waveform.pattern, 0), vibrationAttributes)
        }
    }

    @androidx.annotation.RequiresApi(36)
    private fun startEscalatingEnvelope(alarm: Alarm): Boolean {
        val activeVibrator = vibrator ?: return false
        val plan = AlarmHapticController.escalatingEnvelope(alarm) ?: return false
        return runCatching {
            if (!activeVibrator.areEnvelopeEffectsSupported()) return@runCatching false
            val builder = VibrationEffect.BasicEnvelopeBuilder()
                .setInitialSharpness(plan.initialSharpness)
            plan.points.forEach { point ->
                builder.addControlPoint(point.intensity, point.sharpness, point.durationMillis)
            }
            val repeatingEffect = VibrationEffect.createRepeatingEffect(builder.build())
            activeVibrator.vibrate(
                repeatingEffect,
                VibrationAttributes.createForUsage(VibrationAttributes.USAGE_ALARM)
            )
            true
        }.getOrDefault(false)
    }

    private fun startHapticOnlyCompositionLoop(
        startGen: AlarmGeneration,
        expectedDeliveryEpoch: Long,
        activeBridge: AlarmSessionRuntimeBridge? = null,
        expectedOwnerLease: com.sysadmindoc.alarmclock.domain.session.ForegroundOwnerLease? = null
    ): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        val activeVibrator = vibrator ?: return false
        if (!activeVibrator.areAllPrimitivesSupported(
                VibrationEffect.Composition.PRIMITIVE_TICK,
                VibrationEffect.Composition.PRIMITIVE_CLICK
            )
        ) {
            return false
        }

        val vibrationAttributes = alarmVibrationAttributes()
        hapticOnlyJob?.cancel()
        hapticOnlyJob = serviceScope.launch {
            while (
                isActive &&
                isDeliveryEpochCurrent(expectedDeliveryEpoch, startGen) &&
                isPlaybackOwnerStillCurrent() &&
                isActiveCanonicalOwner(startGen, activeBridge, expectedOwnerLease)
            ) {
                val effect = VibrationEffect.startComposition()
                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, 0.35f)
                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, 0.55f, 180)
                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, 0.78f, 620)
                    .compose()
                if (!isDeliveryEpochCurrent(expectedDeliveryEpoch, startGen) ||
                    !isPlaybackOwnerStillCurrent() ||
                    !isActiveCanonicalOwner(startGen, activeBridge, expectedOwnerLease)
                ) break
                activeVibrator.vibrate(effect, vibrationAttributes)
                delay(AlarmHapticController.HAPTIC_ONLY_COMPOSITION_INTERVAL_MS)
            }
        }
        return true
    }

    private fun alarmVibrationAttributes(): AudioAttributes {
        return AlarmAudioRouting.alarmSonificationAttributes()
    }

    private suspend fun performOwnerGuardedTeardown(acceptedGen: AlarmGeneration): Boolean {
        return withContext(Dispatchers.Main.immediate) {
            if (currentGeneration()?.matches(acceptedGen) != true) {
                Log.i(TAG, "Rejecting owner-guarded teardown for $acceptedGen: active generation is ${currentGeneration()}")
                recordIncidentAsync(
                    type = AlarmIncidentEvent.TYPE_USER_ACTION,
                    status = AlarmIncidentEvent.STATUS_SKIPPED,
                    reasonCode = "STALE_TEARDOWN_GENERATION_MISMATCH",
                    source = "AlarmService",
                    alarmId = acceptedGen.alarmId,
                    fireId = acceptedGen.fireId,
                    scheduledAt = acceptedGen.scheduledAt
                )
                return@withContext false
            }

            deliveryEpoch.incrementAndGet()
            val priorSessionForStop = currentCanonicalSession
            if (priorSessionForStop != null) {
                SnoozeCountdownReceiver.cancelAwait(this@AlarmService, targetSessionId = priorSessionForStop.sessionId, targetSessionVersion = priorSessionForStop.sessionVersion)
            } else {
                SnoozeCountdownReceiver.cancel(this@AlarmService)
            }
            autoSilenceJob?.cancel()
            autoSilenceJob = null
            absoluteTimeoutJob?.cancel()
            absoluteTimeoutJob = null
            backupSoundJob?.cancel()
            backupSoundJob = null
            flashlightJob?.cancel()
            flashlightJob = null
            volumeJob?.cancel()
            volumeJob = null
            hapticOnlyJob?.cancel()
            hapticOnlyJob = null
            stopAlarmPlayback(acceptedGen)
            true
        }
    }

    private suspend fun snoozeAlarm(
        alarmId: Long,
        acceptedGen: AlarmGeneration,
        customMinutes: Int? = null,
        snoozeAtMillis: Long? = null
    ) {
        // v1.11.3 (ALA-88): Block re-snooze if the session is already SNOOZED.
        // Prevents redundant scheduling and potential races or cap-exhaustion bugs.
        val snapshot = activeAlarm.get()
        if (snapshot?.alarmId == alarmId && snapshot.state == "SNOOZED") {
            Log.i(TAG, "Rejecting redundant snooze for alarm $alarmId (already SNOOZED)")
            markActionUiClosing(acceptedGen, "SNOOZED")
            return
        }

        // A challenge-protected alarm must not be talked out of its challenge
        // by tapping Snooze past the cap, so check before anything is torn
        // down: the alarm has to keep ringing exactly as it was.
        val capped = repository.getById(alarmId)?.sanitized()

        if (capped != null &&
            SnoozeCapPolicy.outcomeFor(capped, currentSnoozeCount) == SnoozeCapOutcome.REFUSE
        ) {
            clearUiSuppressionOnFailure(acceptedGen)
            if (currentGeneration()?.matches(acceptedGen) == true) {
                recordIncident(
                    type = AlarmIncidentEvent.TYPE_USER_ACTION,
                    status = AlarmIncidentEvent.STATUS_SKIPPED,
                    reasonCode = "SNOOZE_CAP_REACHED",
                    source = "AlarmService",
                    alarmId = capped.id
                )
                refreshFiringNotification(capped)
            }
            return
        }

        // KNO-127 Slice 2A: Exact capability preflight fail-closed check.
        // If exact alarm capability is revoked or unavailable, reject snooze BEFORE
        // owner-guarded teardown so audio playback stays active and audible.
        if (!alarmScheduler.canScheduleExactAlarms()) {
            clearUiSuppressionOnFailure(acceptedGen)
            if (currentGeneration()?.matches(acceptedGen) == true) {
                recordIncidentAsync(
                    type = AlarmIncidentEvent.TYPE_USER_ACTION,
                    status = AlarmIncidentEvent.STATUS_FAILED,
                    reasonCode = "SNOOZE_REGISTRATION_FAILED",
                    source = "AlarmService",
                    alarmId = alarmId,
                    fireId = acceptedGen.fireId,
                    scheduledAt = acceptedGen.scheduledAt
                )
                if (capped != null) {
                    refreshFiringNotification(capped)
                }
            }
            return
        }

        val alarm = repository.getById(alarmId)?.sanitized()
        if (alarm == null) {
            clearUiSuppressionOnFailure(acceptedGen)
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_USER_ACTION,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "SNOOZE_ALARM_ROW_MISSING",
                source = "AlarmService",
                alarmId = alarmId,
                fireId = acceptedGen.fireId,
                scheduledAt = acceptedGen.scheduledAt
            )
            return
        }

        // Check if cap policy dictates AUTO_DISMISS
        val isAutoDismiss = SnoozeCapPolicy.outcomeFor(alarm, currentSnoozeCount) == SnoozeCapOutcome.AUTO_DISMISS

        if (isAutoDismiss) {
            if (!performOwnerGuardedTeardown(acceptedGen)) {
                return
            }
            withContext(Dispatchers.Main.immediate) {
                if (currentGeneration()?.matches(acceptedGen) != true) {
                    return@withContext
                }
                val webhookScheduledAt = acceptedGen.scheduledAt
                val webhookFireId = acceptedGen.fireId
                val refireAtDismiss = currentWakeConfirmRefireCount
                val activeNonce = currentActiveNonce
                val unlockedNonce = currentUnlockedClaimNonce
                currentSnoozeCount = alarm.maxSnoozeCount
                val dismissEvent = AlarmFireDismissContract.alarmEvent(
                    alarm = alarm,
                    scheduledAt = acceptedGen.scheduledAt,
                    firedAt = alarmFiredAt,
                    action = AlarmEvent.ACTION_DISMISSED,
                    actionAt = System.currentTimeMillis(),
                    snoozeCount = currentSnoozeCount
                )
                val dismissPersisted = withContext(Dispatchers.IO) {
                    runCatching {
                        eventRepository.record(dismissEvent)
                        true
                    }.getOrElse { e ->
                        Log.w(TAG, "Failed to persist max-snooze dismiss event for $acceptedGen", e)
                        false
                    }
                }
                recordIncidentAsync(
                    type = AlarmIncidentEvent.TYPE_USER_ACTION,
                    status = AlarmIncidentEvent.STATUS_SUCCEEDED,
                    reasonCode = "MAX_SNOOZE_DISMISSED",
                    source = "AlarmService",
                    alarmId = alarm.id,
                    fireId = acceptedGen.fireId,
                    scheduledAt = acceptedGen.scheduledAt
                )
                if (acceptedGen.alarmId > 0L && acceptedGen.scheduledAt > 0L) {
                    AlarmScheduler.cancelLegacyWakeCheckRefireExactAlarmsForOccurrence(
                        context = applicationContext,
                        alarmId = acceptedGen.alarmId,
                        scheduledAt = acceptedGen.scheduledAt,
                        fireId = acceptedGen.fireId
                    )
                }
                if (AlarmPostDismissController.shouldScheduleWakeConfirmation(alarm)) {
                    if (dismissPersisted) {
                        scheduleWakeConfirmation(
                            alarm = alarm,
                            fireId = acceptedGen.fireId,
                            scheduledAt = acceptedGen.scheduledAt,
                            refireCount = refireAtDismiss
                        )
                    } else {
                        recordIncidentAsync(
                            type = AlarmIncidentEvent.TYPE_WAKE_CONFIRM,
                            status = AlarmIncidentEvent.STATUS_FAILED,
                            reasonCode = "WAKE_CONFIRM_ABORTED_DISMISS_COMMIT_FAILED",
                            source = "AlarmService",
                            alarmId = alarm.id,
                            fireId = acceptedGen.fireId,
                            scheduledAt = acceptedGen.scheduledAt
                        )
                    }
                }
                val wcLineage = if (getGate().isEnabled && activeNonce != null) {
                    withContext(Dispatchers.IO) {
                        WakeConfirmOccurrenceStore.findRecord(
                            this@AlarmService,
                            alarm.id,
                            acceptedGen.scheduledAt
                        )?.let { rec ->
                            WakeConfirmLineage(
                                parentDismissed = rec.parentDismissed,
                                wakeConfirmEnabled = rec.wakeConfirmEnabled,
                                nextAuthorizedRefire = rec.nextAuthorizedRefire,
                                highestClaimedRefire = rec.highestClaimedRefire,
                                confirmed = rec.confirmed,
                                stepToken = rec.stepToken,
                                oneShotDisabledAllowed = rec.oneShotDisabledAllowed
                            )
                        }
                    }
                } else {
                    null
                }
                retireTerminalClaimOnAction(
                    key = OutputOccurrenceKey(alarm.id, acceptedGen.scheduledAt, refireAtDismiss),
                    outcome = LegacyTerminalOutcome.CONSUMED_DISMISSED,
                    activeNonce = activeNonce,
                    unlockedNonce = unlockedNonce,
                    wakeConfirm = wcLineage
                )
                forgetClaimsUnlessReplaced(acceptedGen)
                cancelGuardianWork(acceptedGen.alarmId, acceptedGen.scheduledAt)
                markActionUiClosing(acceptedGen, "DISMISSED")
                clearFallbackPosted(acceptedGen)
                clearAlarmRuntimeState(alarmId)
                forgetUnlessReplaced(acceptedGen)

                val dismissAck = CompletableDeferred<com.sysadmindoc.alarmclock.data.preferences.PreferencesManager.ActiveAlarmUpdateResult>()
                val enqueued = updateActiveAlarm(null, targetGen = acceptedGen, ack = dismissAck)

                val clearResult = if (enqueued) {
                    try {
                        withTimeout(3000L) { dismissAck.await() }
                    } catch (_: TimeoutCancellationException) {
                        Log.w(TAG, "DataStore auto-dismiss clear timed out for $acceptedGen: commit outcome unconfirmed")
                        com.sysadmindoc.alarmclock.data.preferences.PreferencesManager.ActiveAlarmUpdateResult.FAILED_COMMIT
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "DataStore auto-dismiss clear failed for $acceptedGen", e)
                        com.sysadmindoc.alarmclock.data.preferences.PreferencesManager.ActiveAlarmUpdateResult.FAILED_COMMIT
                    }
                } else {
                    com.sysadmindoc.alarmclock.data.preferences.PreferencesManager.ActiveAlarmUpdateResult.FAILED_COMMIT
                }

                when (clearResult) {
                    com.sysadmindoc.alarmclock.data.preferences.PreferencesManager.ActiveAlarmUpdateResult.COMMITTED -> {
                        Log.i(TAG, "Successfully committed DataStore auto-dismiss clear for $acceptedGen")
                    }
                    com.sysadmindoc.alarmclock.data.preferences.PreferencesManager.ActiveAlarmUpdateResult.IDEMPOTENT_NOOP -> {
                        Log.i(TAG, "Auto-dismiss clear was idempotent no-op for $acceptedGen")
                    }
                    com.sysadmindoc.alarmclock.data.preferences.PreferencesManager.ActiveAlarmUpdateResult.REJECTED_STALE -> {
                        Log.i(TAG, "Auto-dismiss clear rejected for $acceptedGen: DataStore holds newer active generation")
                    }
                    com.sysadmindoc.alarmclock.data.preferences.PreferencesManager.ActiveAlarmUpdateResult.FAILED_COMMIT -> {
                        Log.w(TAG, "Failed to commit DataStore auto-dismiss clear for $acceptedGen: launching background retry")
                        recordIncidentAsync(
                            type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                            status = AlarmIncidentEvent.STATUS_FAILED,
                            reasonCode = "CAP_DISMISS_PERSISTENCE_FAILED",
                            source = "AlarmService",
                            alarmId = acceptedGen.alarmId,
                            fireId = acceptedGen.fireId,
                            scheduledAt = acceptedGen.scheduledAt
                        )
                        retryDismissTerminalClear(acceptedGen)
                    }
                }
                completeFiredOccurrence(alarmId, acceptedGen)
                webhookService.fireAsync(
                    event = WebhookEvent.AlarmDismissed,
                    alarmId = alarm.id,
                    label = alarm.label,
                    timeFormatted = wireAlarmTime(alarm),
                    scheduledForMillis = webhookScheduledAt.takeIf { it > 0L },
                    fireId = webhookFireId
                )
                AlarmBroadcastContract.send(
                    this@AlarmService, AlarmBroadcastContract.ACTION_ALARM_DISMISSED,
                    alarmId = alarm.id, label = alarm.label,
                    displayTime = wireAlarmTime(alarm), fireId = webhookFireId
                )
                wearNextAlarmBridge.publishAlarmIdle(alarm.id)
                endServiceUnlessNeeded()
            }
            return
        }

        // Ordinary Snooze Path: Attempt exact Snooze registration BEFORE audio/haptics teardown or Service stop!
        val nextSnoozeCount = currentSnoozeCount + 1
        val effectiveSnooze = if (alarm.progressiveSnooze && customMinutes == null && snoozeAtMillis == null) {
            (alarm.snoozeDurationMinutes - nextSnoozeCount).coerceAtLeast(1)
        } else customMinutes
        val snoozeStartedAt = System.currentTimeMillis()
        val defaultSnoozeEndAt = snoozeStartedAt +
            (effectiveSnooze ?: alarm.snoozeDurationMinutes).coerceAtLeast(1) * 60_000L
        val snoozeEndAt = (snoozeAtMillis ?: defaultSnoozeEndAt).coerceAtLeast(snoozeStartedAt + 1_000L)

        // Attempt exact OS registration
        val snoozeOutcome = try {
            alarmScheduler.scheduleSnoozeAt(alarm, snoozeEndAt, targetGen = acceptedGen)
        } catch (e: Exception) {
            Log.e(TAG, "OS AlarmManager registration threw exception for $acceptedGen", e)
            com.sysadmindoc.alarmclock.domain.ScheduleOutcome.RegistrationFailed(alarm.id, e)
        }

        if (!snoozeOutcome.isArmed) {
            // EXACT SNOOZE REGISTRATION FAILED:
            // Do NOT tear down audio/haptics! Do NOT stop Service! Do NOT increment snooze count or cancel Guardian!
            // Keep FIRING generation active and audible with functional controls!
            clearUiSuppressionOnFailure(acceptedGen)
            Log.w(TAG, "Exact Snooze registration failed for $acceptedGen; keeping FIRING generation active and audible")
            if (currentGeneration()?.matches(acceptedGen) == true) {
                recordIncidentAsync(
                    type = AlarmIncidentEvent.TYPE_USER_ACTION,
                    status = AlarmIncidentEvent.STATUS_FAILED,
                    reasonCode = "SNOOZE_REGISTRATION_FAILED",
                    source = "AlarmService",
                    alarmId = alarm.id,
                    fireId = acceptedGen.fireId,
                    scheduledAt = acceptedGen.scheduledAt
                )
                refreshFiringNotification(alarm)
            }
            return
        }

        // Canonical Session Bridge boundary (R3-P3-B): only after OS snooze registration succeeds; strictly OFF in production
        checkCanonicalSessionBridgeBoundary(BridgeAction.SNOOZE)

        // EXACT SNOOZE REGISTRATION SUCCEEDED: Enqueue DataStore snooze state update BEFORE teardown!
        val snoozeSnapshot = ActiveAlarmSnapshot(
            alarmId = alarm.id,
            scheduledAt = acceptedGen.scheduledAt,
            fireId = acceptedGen.fireId,
            firedAt = alarmFiredAt,
            state = "SNOOZED",
            refireAt = snoozeEndAt
        )
        val snoozeAck = CompletableDeferred<com.sysadmindoc.alarmclock.data.preferences.PreferencesManager.ActiveAlarmUpdateResult>()
        val enqueued = updateActiveAlarm(snoozeSnapshot, targetGen = acceptedGen, ack = snoozeAck)

        val snoozeResult = if (enqueued) {
            try {
                withTimeout(3000L) { snoozeAck.await() }
            } catch (_: TimeoutCancellationException) {
                Log.w(TAG, "DataStore snooze write timed out for $acceptedGen: commit outcome unconfirmed")
                com.sysadmindoc.alarmclock.data.preferences.PreferencesManager.ActiveAlarmUpdateResult.FAILED_COMMIT
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "DataStore snooze write failed for $acceptedGen", e)
                com.sysadmindoc.alarmclock.data.preferences.PreferencesManager.ActiveAlarmUpdateResult.FAILED_COMMIT
            }
        } else {
            com.sysadmindoc.alarmclock.data.preferences.PreferencesManager.ActiveAlarmUpdateResult.FAILED_COMMIT
        }

        when (snoozeResult) {
            com.sysadmindoc.alarmclock.data.preferences.PreferencesManager.ActiveAlarmUpdateResult.COMMITTED -> {
                // PERSISTENCE CONFIRMED COMMITTED: Verify generation on Main thread before teardown or memory update
                withContext(Dispatchers.Main.immediate) {
                    if (currentGeneration()?.matches(acceptedGen) != true) {
                        Log.i(TAG, "Aborting post-commit side effects for $acceptedGen: active generation is ${currentGeneration()}")
                        return@withContext
                    }

                    activeAlarm.set(snoozeSnapshot)
                    markActionUiClosing(acceptedGen, "SNOOZED")
                    clearFallbackPosted(acceptedGen)

                    if (!performOwnerGuardedTeardown(acceptedGen)) {
                        Log.i(TAG, "Post-commit teardown skipped for $acceptedGen: generation superseded")
                        return@withContext
                    }

                    cancelGuardianWork(acceptedGen.alarmId, acceptedGen.scheduledAt)
                    val refireAtSnooze = currentWakeConfirmRefireCount
                    val activeNonce = currentActiveNonce
                    val unlockedNonce = currentUnlockedClaimNonce
                    val firedAtOfThis = alarmFiredAt
                    currentWakeConfirmRefireCount = 0
                    if (acceptedGen.alarmId > 0L && acceptedGen.scheduledAt > 0L) {
                        if (resolveRouteAuthority().isOwnerRouteActive()) {
                            val ownerWakeWorkName = findOwnerOrigin(
                                acceptedGen.alarmId,
                                acceptedGen.scheduledAt,
                                acceptedGen.fireId
                            )?.forWorkType(SupportingWorkType.WAKE_CONFIRM)?.ownerUniqueName()
                                ?: withContext(Dispatchers.IO) {
                                    WakeConfirmOccurrenceStore.findRecord(
                                        this@AlarmService,
                                        acceptedGen.alarmId,
                                        acceptedGen.scheduledAt
                                    )?.ownerWorkName
                                }
                            if (!ownerWakeWorkName.isNullOrBlank()) {
                                WorkManager.getInstance(applicationContext).cancelUniqueWork(ownerWakeWorkName)
                            }
                        } else {
                            WorkManager.getInstance(applicationContext).cancelUniqueWork(
                                OwnerWorkIdentity.occurrenceUniqueName(
                                    acceptedGen.alarmId,
                                    acceptedGen.scheduledAt,
                                    SupportingWorkType.WAKE_CONFIRM
                                )
                            )
                        }
                        withContext(Dispatchers.IO) {
                            WakeConfirmOccurrenceStore.cancelOccurrence(
                                this@AlarmService,
                                acceptedGen.alarmId,
                                acceptedGen.scheduledAt
                            )
                        }
                        AlarmScheduler.cancelLegacyWakeCheckRefireExactAlarmsForOccurrence(
                            context = applicationContext,
                            alarmId = acceptedGen.alarmId,
                            scheduledAt = acceptedGen.scheduledAt,
                            fireId = acceptedGen.fireId
                        )
                    }
                    retireTerminalClaimOnAction(
                        key = OutputOccurrenceKey(alarm.id, acceptedGen.scheduledAt, refireAtSnooze),
                        outcome = LegacyTerminalOutcome.CONSUMED_SNOOZED,
                        activeNonce = activeNonce,
                        unlockedNonce = unlockedNonce,
                        wakeConfirm = null
                    )
                    forgetClaimsUnlessReplaced(acceptedGen)
                    if (isNotReplaced(acceptedGen)) currentSnoozeCount = nextSnoozeCount
                    persistSnoozeCount(alarmId, nextSnoozeCount)

                    SnoozeCountdownReceiver.schedule(
                        context = this@AlarmService,
                        startAtMillis = snoozeStartedAt,
                        endAtMillis = snoozeEndAt
                    )

                    Log.i(TAG, "Successfully committed DataStore snooze state for $acceptedGen")
                    recordEventAsync(
                        alarm = alarm,
                        scheduledAt = acceptedGen.scheduledAt,
                        firedAt = firedAtOfThis,
                        action = AlarmEvent.ACTION_SNOOZED,
                        snoozeCount = nextSnoozeCount
                    )
                    recordIncidentAsync(
                        type = AlarmIncidentEvent.TYPE_USER_ACTION,
                        status = AlarmIncidentEvent.STATUS_SUCCEEDED,
                        reasonCode = "SNOOZED",
                        source = "AlarmService",
                        alarmId = alarm.id,
                        fireId = acceptedGen.fireId,
                        scheduledAt = acceptedGen.scheduledAt
                    )
                    val webhookEvent = WebhookEvent.AlarmSnoozed
                    webhookService.fireAsync(
                        event = webhookEvent,
                        alarmId = alarm.id,
                        label = alarm.label,
                        timeFormatted = wireAlarmTime(alarm),
                        scheduledForMillis = acceptedGen.scheduledAt.takeIf { it > 0L },
                        fireId = acceptedGen.fireId
                    )
                    AlarmBroadcastContract.send(
                        this@AlarmService, AlarmBroadcastContract.ACTION_ALARM_SNOOZED,
                        alarmId = alarm.id, label = alarm.label,
                        displayTime = wireAlarmTime(alarm), fireId = acceptedGen.fireId
                    )
                    wearNextAlarmBridge.publishAlarmIdle(alarm.id)
                    forgetUnlessReplaced(acceptedGen, snoozes = nextSnoozeCount)
                    endServiceUnlessNeeded()
                }
            }
            com.sysadmindoc.alarmclock.data.preferences.PreferencesManager.ActiveAlarmUpdateResult.IDEMPOTENT_NOOP -> {
                Log.i(TAG, "Snooze state update was idempotent no-op for $acceptedGen")
            }
            com.sysadmindoc.alarmclock.data.preferences.PreferencesManager.ActiveAlarmUpdateResult.REJECTED_STALE -> {
                clearUiSuppressionOnFailure(acceptedGen)
                Log.i(TAG, "Snooze state write rejected for $acceptedGen: DataStore holds newer active generation")
            }
            com.sysadmindoc.alarmclock.data.preferences.PreferencesManager.ActiveAlarmUpdateResult.FAILED_COMMIT -> {
                clearUiSuppressionOnFailure(acceptedGen)
                Log.w(TAG, "Failed to commit DataStore snooze state for $acceptedGen: launching background retry")
                recordIncidentAsync(
                    type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                    status = AlarmIncidentEvent.STATUS_FAILED,
                    reasonCode = "SNOOZE_PERSISTENCE_FAILED",
                    source = "AlarmService",
                    alarmId = acceptedGen.alarmId,
                    fireId = acceptedGen.fireId,
                    scheduledAt = acceptedGen.scheduledAt
                )
                retrySnoozeActiveState(acceptedGen, snoozeSnapshot)
            }
        }
        testOnSnoozeActionCompletionLatch?.complete(Unit)
    }

    private suspend fun dismissAlarm(
        alarmId: Long,
        acceptedGen: AlarmGeneration,
        challengeRetryCount: Int = 0,
        challengeSolveTimeMs: Long = 0L
    ) {
        if (!performOwnerGuardedTeardown(acceptedGen)) {
            return
        }
        // Canonical Session Bridge boundary (R3-P3-B): strictly OFF in production (no active writes)
        checkCanonicalSessionBridgeBoundary(BridgeAction.STOP)

        val alarm = repository.getById(alarmId)?.sanitized()

        withContext(Dispatchers.Main.immediate) {
            if (currentGeneration()?.matches(acceptedGen) != true) {
                Log.i(TAG, "Aborting post-repository dismissAlarm for $acceptedGen: active generation is ${currentGeneration()}")
                return@withContext
            }

            val activeNonceAtDismiss = currentActiveNonce
            val unlockedNonceAtDismiss = currentUnlockedClaimNonce
            val refireAtDismissCaptured = currentWakeConfirmRefireCount

            if (alarm != null) {
                val wakeConfirmFireId = acceptedGen.fireId
                val wakeConfirmScheduledAt = acceptedGen.scheduledAt
                val refireAtDismiss = refireAtDismissCaptured
                val dismissEvent = AlarmFireDismissContract.alarmEvent(
                    alarm = alarm,
                    scheduledAt = acceptedGen.scheduledAt,
                    firedAt = alarmFiredAt,
                    action = AlarmEvent.ACTION_DISMISSED,
                    actionAt = System.currentTimeMillis(),
                    challengeRetryCount = challengeRetryCount,
                    challengeSolveTimeMs = challengeSolveTimeMs,
                    snoozeCount = currentSnoozeCount
                )
                val dismissPersisted = withContext(Dispatchers.IO) {
                    runCatching {
                        eventRepository.record(dismissEvent)
                        true
                    }.getOrElse { e ->
                        Log.w(TAG, "Failed to persist dismiss event for $acceptedGen", e)
                        false
                    }
                }
                recordIncidentAsync(
                    type = AlarmIncidentEvent.TYPE_USER_ACTION,
                    status = AlarmIncidentEvent.STATUS_SUCCEEDED,
                    reasonCode = "DISMISSED",
                    source = "AlarmService",
                    alarmId = alarm.id,
                    fireId = acceptedGen.fireId,
                    scheduledAt = acceptedGen.scheduledAt
                )
                cancelGuardianWork(acceptedGen.alarmId, acceptedGen.scheduledAt)
                markActionUiClosing(acceptedGen, "DISMISSED")
                clearFallbackPosted(acceptedGen)
                clearAlarmRuntimeState(alarmId)
                forgetUnlessReplaced(acceptedGen)

                val clearAck = CompletableDeferred<com.sysadmindoc.alarmclock.data.preferences.PreferencesManager.ActiveAlarmUpdateResult>()
                val enqueued = updateActiveAlarm(null, targetGen = acceptedGen, ack = clearAck)

                val clearResult = if (enqueued) {
                    try {
                        withTimeout(3000L) {
                            clearAck.await()
                        }
                    } catch (_: TimeoutCancellationException) {
                        Log.w(TAG, "DataStore active alarm clear timed out for $acceptedGen: commit outcome unconfirmed")
                        com.sysadmindoc.alarmclock.data.preferences.PreferencesManager.ActiveAlarmUpdateResult.FAILED_COMMIT
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "DataStore active alarm clear failed for $acceptedGen", e)
                        com.sysadmindoc.alarmclock.data.preferences.PreferencesManager.ActiveAlarmUpdateResult.FAILED_COMMIT
                    }
                } else {
                    com.sysadmindoc.alarmclock.data.preferences.PreferencesManager.ActiveAlarmUpdateResult.FAILED_COMMIT
                }

                when (clearResult) {
                    com.sysadmindoc.alarmclock.data.preferences.PreferencesManager.ActiveAlarmUpdateResult.COMMITTED -> {
                        Log.i(TAG, "Successfully committed DataStore active alarm clear for $acceptedGen")
                    }
                    com.sysadmindoc.alarmclock.data.preferences.PreferencesManager.ActiveAlarmUpdateResult.IDEMPOTENT_NOOP -> {
                        Log.i(TAG, "Active alarm clear was idempotent no-op for $acceptedGen")
                    }
                    com.sysadmindoc.alarmclock.data.preferences.PreferencesManager.ActiveAlarmUpdateResult.REJECTED_STALE -> {
                        Log.i(TAG, "Active alarm clear rejected for $acceptedGen: DataStore holds newer active generation")
                    }
                    com.sysadmindoc.alarmclock.data.preferences.PreferencesManager.ActiveAlarmUpdateResult.FAILED_COMMIT -> {
                        Log.w(TAG, "Failed to commit DataStore active alarm clear for $acceptedGen: launching background retry")
                        recordIncidentAsync(
                            type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                            status = AlarmIncidentEvent.STATUS_FAILED,
                            reasonCode = "DISMISS_PERSISTENCE_FAILED",
                            source = "AlarmService",
                            alarmId = acceptedGen.alarmId,
                            fireId = acceptedGen.fireId,
                            scheduledAt = acceptedGen.scheduledAt
                        )
                        retryDismissTerminalClear(acceptedGen)
                    }
                }

                // F8: Webhook on dismiss (fire-and-forget on its own scope)
                webhookService.fireAsync(
                    event = WebhookEvent.AlarmDismissed,
                    alarmId = alarm.id,
                    label = alarm.label,
                    timeFormatted = wireAlarmTime(alarm),
                    scheduledForMillis = wakeConfirmScheduledAt.takeIf { it > 0L },
                    fireId = wakeConfirmFireId
                )
                AlarmBroadcastContract.send(
                    this@AlarmService, AlarmBroadcastContract.ACTION_ALARM_DISMISSED,
                    alarmId = alarm.id, label = alarm.label,
                    displayTime = wireAlarmTime(alarm), fireId = wakeConfirmFireId
                )

                // v1.15.1: Per-alarm dismiss action (AlarmKit pattern)
                dismissActionExecutor.executeAsync(alarm)

                // F11: TTS morning announcement
                if (AlarmPostDismissController.shouldSpeakMorningAnnouncement(alarm)) {
                    speakMorningAnnouncement()
                }

                // F12: Morning briefing screen
                showMorningBriefing(alarm)

                // F5: Post-alarm wake confirmation (strictly ordered AFTER Room dismiss persistence)
                if (alarm.id > 0L && wakeConfirmScheduledAt > 0L) {
                    AlarmScheduler.cancelLegacyWakeCheckRefireExactAlarmsForOccurrence(
                        context = applicationContext,
                        alarmId = alarm.id,
                        scheduledAt = wakeConfirmScheduledAt,
                        fireId = wakeConfirmFireId
                    )
                }
                if (AlarmPostDismissController.shouldScheduleWakeConfirmation(alarm)) {
                    if (dismissPersisted) {
                        scheduleWakeConfirmation(
                            alarm = alarm,
                            fireId = wakeConfirmFireId,
                            scheduledAt = wakeConfirmScheduledAt,
                            refireCount = refireAtDismiss
                        )
                    } else {
                        recordIncidentAsync(
                            type = AlarmIncidentEvent.TYPE_WAKE_CONFIRM,
                            status = AlarmIncidentEvent.STATUS_FAILED,
                            reasonCode = "WAKE_CONFIRM_ABORTED_DISMISS_COMMIT_FAILED",
                            source = "AlarmService",
                            alarmId = alarm.id,
                            fireId = wakeConfirmFireId,
                            scheduledAt = wakeConfirmScheduledAt
                        )
                    }
                }

                val wcLineage = if (getGate().isEnabled && activeNonceAtDismiss != null) {
                    withContext(Dispatchers.IO) {
                        WakeConfirmOccurrenceStore.findRecord(
                            this@AlarmService,
                            alarm.id,
                            wakeConfirmScheduledAt
                        )?.let { rec ->
                            WakeConfirmLineage(
                                parentDismissed = rec.parentDismissed,
                                wakeConfirmEnabled = rec.wakeConfirmEnabled,
                                nextAuthorizedRefire = rec.nextAuthorizedRefire,
                                highestClaimedRefire = rec.highestClaimedRefire,
                                confirmed = rec.confirmed,
                                stepToken = rec.stepToken,
                                oneShotDisabledAllowed = rec.oneShotDisabledAllowed
                            )
                        }
                    }
                } else {
                    null
                }
                retireTerminalClaimOnAction(
                    key = OutputOccurrenceKey(alarm.id, wakeConfirmScheduledAt, refireAtDismiss),
                    outcome = LegacyTerminalOutcome.CONSUMED_DISMISSED,
                    activeNonce = activeNonceAtDismiss,
                    unlockedNonce = unlockedNonceAtDismiss,
                    wakeConfirm = wcLineage
                )
                forgetClaimsUnlessReplaced(acceptedGen)

            } else {
                recordIncident(
                    type = AlarmIncidentEvent.TYPE_USER_ACTION,
                    status = AlarmIncidentEvent.STATUS_FAILED,
                    reasonCode = "DISMISS_ALARM_ROW_MISSING",
                    source = "AlarmService",
                    alarmId = alarmId
                )
                cancelGuardianWork(acceptedGen.alarmId, acceptedGen.scheduledAt)
                markActionUiClosing(acceptedGen, "DISMISSED")
                clearFallbackPosted(acceptedGen)
                clearAlarmRuntimeState(alarmId)
                forgetUnlessReplaced(acceptedGen)
                retireTerminalClaimOnAction(
                    key = OutputOccurrenceKey(acceptedGen.alarmId, acceptedGen.scheduledAt, refireAtDismissCaptured),
                    outcome = LegacyTerminalOutcome.CONSUMED_DISMISSED,
                    activeNonce = activeNonceAtDismiss,
                    unlockedNonce = unlockedNonceAtDismiss,
                    wakeConfirm = null
                )
                forgetClaimsUnlessReplaced(acceptedGen)
                updateActiveAlarm(null, targetGen = acceptedGen)
            }
            completeFiredOccurrence(alarmId, acceptedGen)
            wearNextAlarmBridge.publishAlarmIdle(alarmId)
            endServiceUnlessNeeded()
        }
    }

    private fun retryDismissTerminalClear(acceptedGen: AlarmGeneration) {
        preemptionPersistenceScope.launch {
            try {
                val maxAttempts = 3
                var attempt = 0
                var committed = false
                var staleRejected = false
                while (attempt < maxAttempts && !committed) {
                    attempt++
                    delay(200L * attempt)
                    val retryAck = CompletableDeferred<com.sysadmindoc.alarmclock.data.preferences.PreferencesManager.ActiveAlarmUpdateResult>()
                    val enqueued = preferencesManager.enqueueActiveAlarmUpdate(null, targetGen = acceptedGen, ack = retryAck)
                    if (!enqueued) continue

                    val result = try {
                        withTimeout(2000L) {
                            retryAck.await()
                        }
                    } catch (_: TimeoutCancellationException) {
                        com.sysadmindoc.alarmclock.data.preferences.PreferencesManager.ActiveAlarmUpdateResult.FAILED_COMMIT
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        com.sysadmindoc.alarmclock.data.preferences.PreferencesManager.ActiveAlarmUpdateResult.FAILED_COMMIT
                    }

                    when (result) {
                        com.sysadmindoc.alarmclock.data.preferences.PreferencesManager.ActiveAlarmUpdateResult.COMMITTED -> {
                            Log.i(TAG, "Successfully committed DataStore active alarm clear on retry attempt $attempt for $acceptedGen")
                            recordIncidentAsync(
                                type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                                status = AlarmIncidentEvent.STATUS_SUCCEEDED,
                                reasonCode = "DISMISS_PERSISTENCE_RETRY_SUCCEEDED",
                                source = "AlarmService",
                                alarmId = acceptedGen.alarmId,
                                fireId = acceptedGen.fireId,
                                scheduledAt = acceptedGen.scheduledAt
                            )
                            committed = true
                        }
                        com.sysadmindoc.alarmclock.data.preferences.PreferencesManager.ActiveAlarmUpdateResult.IDEMPOTENT_NOOP -> {
                            Log.i(TAG, "Active alarm clear retry was idempotent no-op for $acceptedGen")
                            committed = true
                        }
                        com.sysadmindoc.alarmclock.data.preferences.PreferencesManager.ActiveAlarmUpdateResult.REJECTED_STALE -> {
                            Log.i(TAG, "Active alarm clear retry rejected for $acceptedGen: DataStore holds newer active generation")
                            staleRejected = true
                            break
                        }
                        com.sysadmindoc.alarmclock.data.preferences.PreferencesManager.ActiveAlarmUpdateResult.FAILED_COMMIT -> {
                            Log.w(TAG, "DataStore active alarm clear retry attempt $attempt failed for $acceptedGen")
                        }
                    }
                }

                if (!committed && !staleRejected) {
                    Log.e(TAG, "Exhausted all $maxAttempts retries for DataStore active alarm clear for $acceptedGen")
                    recordIncidentAsync(
                        type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                        status = AlarmIncidentEvent.STATUS_FAILED,
                        reasonCode = "DISMISS_PERSISTENCE_RETRY_EXHAUSTED",
                        source = "AlarmService",
                        alarmId = acceptedGen.alarmId,
                        fireId = acceptedGen.fireId,
                        scheduledAt = acceptedGen.scheduledAt
                    )
                }
            } finally {
                testOnDismissRetryFinishedCallback?.invoke()
            }
        }
    }

    private fun retrySnoozeActiveState(acceptedGen: AlarmGeneration, snoozeSnapshot: ActiveAlarmSnapshot) {
        preemptionPersistenceScope.launch {
            try {
                val maxAttempts = 3
                var attempt = 0
                var committed = false
                var staleRejected = false
                while (attempt < maxAttempts && !committed) {
                    attempt++
                    delay(200L * attempt)
                    val retryAck = CompletableDeferred<com.sysadmindoc.alarmclock.data.preferences.PreferencesManager.ActiveAlarmUpdateResult>()
                    val enqueued = preferencesManager.enqueueActiveAlarmUpdate(snoozeSnapshot, targetGen = acceptedGen, ack = retryAck)
                    if (!enqueued) continue

                    val result = try {
                        withTimeout(2000L) {
                            retryAck.await()
                        }
                    } catch (_: TimeoutCancellationException) {
                        com.sysadmindoc.alarmclock.data.preferences.PreferencesManager.ActiveAlarmUpdateResult.FAILED_COMMIT
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        com.sysadmindoc.alarmclock.data.preferences.PreferencesManager.ActiveAlarmUpdateResult.FAILED_COMMIT
                    }

                    when (result) {
                        com.sysadmindoc.alarmclock.data.preferences.PreferencesManager.ActiveAlarmUpdateResult.COMMITTED -> {
                            Log.i(TAG, "Successfully committed DataStore snooze state on retry attempt $attempt for $acceptedGen")
                            recordIncidentAsync(
                                type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                                status = AlarmIncidentEvent.STATUS_SUCCEEDED,
                                reasonCode = "SNOOZE_PERSISTENCE_RETRY_SUCCEEDED",
                                source = "AlarmService",
                                alarmId = acceptedGen.alarmId,
                                fireId = acceptedGen.fireId,
                                scheduledAt = acceptedGen.scheduledAt
                            )
                            committed = true
                        }
                        com.sysadmindoc.alarmclock.data.preferences.PreferencesManager.ActiveAlarmUpdateResult.IDEMPOTENT_NOOP -> {
                            Log.i(TAG, "Snooze state retry was idempotent no-op for $acceptedGen")
                            committed = true
                        }
                        com.sysadmindoc.alarmclock.data.preferences.PreferencesManager.ActiveAlarmUpdateResult.REJECTED_STALE -> {
                            Log.i(TAG, "Snooze state write retry rejected for $acceptedGen: DataStore holds newer active generation")
                            staleRejected = true
                            break
                        }
                        com.sysadmindoc.alarmclock.data.preferences.PreferencesManager.ActiveAlarmUpdateResult.FAILED_COMMIT -> {
                            Log.w(TAG, "DataStore snooze state write retry attempt $attempt failed for $acceptedGen")
                        }
                    }
                }

                if (!committed && !staleRejected) {
                    Log.e(TAG, "Exhausted all $maxAttempts retries for DataStore snooze state write for $acceptedGen")
                    recordIncidentAsync(
                        type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                        status = AlarmIncidentEvent.STATUS_FAILED,
                        reasonCode = "SNOOZE_PERSISTENCE_RETRY_EXHAUSTED",
                        source = "AlarmService",
                        alarmId = acceptedGen.alarmId,
                        fireId = acceptedGen.fireId,
                        scheduledAt = acceptedGen.scheduledAt
                    )
                }
            } finally {
                testOnSnoozeRetryFinishedCallback?.invoke()
            }
        }
    }

    // F11: TTS morning announcement
    //
    // Shutdown is driven by [UtteranceProgressListener] (onDone/onError/onStop)
    // rather than a serviceScope.delay-based timer. The previous approach
    // relied on a coroutine launched in serviceScope; when the service was
    // destroyed within 8 s of dismiss (which is the common case — dismiss
    // immediately stops the service) the cleanup coroutine was cancelled
    // before it could call `tts.shutdown()`, leaking the TTS engine.
    //
    // Hard 30 s safety net is scheduled via the AppContext-bound
    // ScheduledExecutorService below (independent of serviceScope) so a
    // pathological TTS backend never holds the engine forever.
    @VisibleForTesting
    internal fun speakMorningAnnouncement() {
        // The spoken clock stays 12-hour whatever the display setting says:
        // a text-to-speech engine reads "seven oh five" naturally and
        // "oh seven hundred" badly.
        val expectedTtsEpoch = deliveryEpoch.get()
        val now = java.time.LocalTime.now()
        val text = AlarmPostDismissController.morningAnnouncementText(
            template = getString(R.string.briefing_spoken_time_and_date),
            spokenTime = AlarmTimeFormatter.format(now.hour, now.minute, is24Hour = false),
            now = now
        )

        val ttsRef = java.util.concurrent.atomic.AtomicReference<TextToSpeech?>()
        val safetyCancel = java.util.concurrent.atomic.AtomicReference<java.util.concurrent.ScheduledFuture<*>?>()
        val safetyExecutor = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "AlarmTtsSafety").apply { isDaemon = true }
        }

        lateinit var shutdownHandle: () -> Unit
        shutdownHandle = {
            activeTtsShutdowns.remove(shutdownHandle)
            try { safetyCancel.getAndSet(null)?.cancel(false) } catch (_: Exception) {}
            try { ttsRef.getAndSet(null)?.shutdown() } catch (_: Exception) {}
            try { safetyExecutor.shutdownNow() } catch (_: Exception) {}
        }
        activeTtsShutdowns.add(shutdownHandle)

        fun isTtsStillAuthorized(): Boolean {
            return !isServiceDestroyed.get() &&
                deliveryEpoch.get() == expectedTtsEpoch &&
                currentGeneration() == null &&
                currentCanonicalSession == null
        }

        val listener = TextToSpeech.OnInitListener { status ->
            if (status != TextToSpeech.SUCCESS || !isTtsStillAuthorized()) {
                shutdownHandle()
                return@OnInitListener
            }
            val tts = ttsRef.get() ?: run {
                shutdownHandle()
                return@OnInitListener
            }
            tts.setOnUtteranceProgressListener(
                object : android.speech.tts.UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {}
                    override fun onDone(utteranceId: String?) { shutdownHandle() }
                    @Deprecated("legacy", ReplaceWith(""))
                    override fun onError(utteranceId: String?) { shutdownHandle() }
                    override fun onError(utteranceId: String?, errorCode: Int) { shutdownHandle() }
                    override fun onStop(utteranceId: String?, interrupted: Boolean) { shutdownHandle() }
                }
            )
            if (!isTtsStillAuthorized()) {
                shutdownHandle()
                return@OnInitListener
            }
            tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "morning_announcement")
            // Hard cap: even if the TTS engine never reports completion (some
            // OEM impls swallow callbacks) we won't leak past 30 s.
            safetyCancel.set(
                safetyExecutor.schedule({ shutdownHandle() }, 30, java.util.concurrent.TimeUnit.SECONDS)
            )
        }
        // v1.5.1: TextToSpeech constructor can throw on stripped-down AOSP or
        // managed-profile devices with no TTS engine installed. Don't crash
        // the service — the alarm is already dismissed, announcement is
        // best-effort.
        try {
            val created = testTtsFactory?.invoke(applicationContext, listener)
                ?: TextToSpeech(applicationContext, listener)
            ttsRef.set(created)
            if (!isTtsStillAuthorized()) {
                shutdownHandle()
            }
        } catch (_: Exception) {
            shutdownHandle()
        }
    }

    // F12: Launch morning briefing Activity
    private fun showMorningBriefing(alarm: Alarm) {
        val settings = preferencesManager.getCachedSettings()
        if (!AlarmPostDismissController.shouldShowMorningBriefing(settings)) return

        val hasLocation = settings.lastKnownLatitude != 0.0 || settings.lastKnownLongitude != 0.0
        val cachedWeather = if (settings.showWeatherOnDashboard) {
            weatherRepository.getCachedWeather(
                latitude = settings.lastKnownLatitude.takeIf { hasLocation },
                longitude = settings.lastKnownLongitude.takeIf { hasLocation }
            )
        } else {
            null
        }
        val events = if (settings.showCalendarOnDashboard) {
            calendarRepository.getTodayEvents().getOrDefault(emptyList())
        } else {
            emptyList()
        }
        val payload = AlarmPostDismissController.morningBriefingPayload(
            alarm = alarm,
            is24Hour = preferencesManager.getCachedSettings().is24HourFormat,
            weather = AlarmPostDismissController.cachedWeatherSummary(
                weather = cachedWeather,
                describeCode = { code -> getString(WeatherCodes.describeRes(code)) }
            ),
            nextEvent = AlarmPostDismissController.nextCalendarEventSummary(
                events = events,
                untitledLabel = getString(R.string.briefing_calendar_event),
                allDayTemplate = getString(R.string.briefing_calendar_all_day),
                atTemplate = getString(R.string.briefing_calendar_at),
                is24Hour = preferencesManager.getCachedSettings().is24HourFormat
            )
        )

        val intent = Intent(this, MorningBriefingActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra(MorningBriefingActivity.EXTRA_TIME, payload.time)
            putExtra(MorningBriefingActivity.EXTRA_DATE, payload.date)
            putExtra(MorningBriefingActivity.EXTRA_WEATHER, payload.weather)  // Weather cached separately
            putExtra(MorningBriefingActivity.EXTRA_NEXT_EVENT, payload.nextEvent)
            putExtra(MorningBriefingActivity.EXTRA_ROUTINE, payload.routine)
        }
        runCatching { startActivity(intent) }
            .onFailure { Log.w(TAG, "Post-dismiss summary could not be shown", it) }
    }

    // F5 / KNO-42: Schedule wake confirmation prompt start via AlarmScheduler exact alarm.
    // Clamp the configured delay to a sane minimum so a value of 0 (or a negative one
    // resulting from a corrupt setting) doesn't fire the prompt the same instant we
    // dismissed — which would race against the morning briefing animation.
    private suspend fun scheduleWakeConfirmation(
        alarm: Alarm,
        fireId: String,
        scheduledAt: Long,
        refireCount: Int = currentWakeConfirmRefireCount
    ) {
        val dismissNowMs = System.currentTimeMillis()
        val delayMinutes = alarm.wakeConfirmDelayMinutes.coerceAtLeast(1).toLong()
        val scheduledDueAtMillis = dismissNowMs + delayMinutes * 60_000L
        val ownerRouteActive = resolveRouteAuthority().isOwnerRouteActive()
        val wakeConfirmOwner = if (ownerRouteActive) {
            // A wake-check refire intent carries no Owner extras; its origin is the DE lineage
            // that this same occurrence committed on its first dismiss.
            val origin = findOwnerOrigin(alarm.id, scheduledAt, fireId)
                ?: withContext(Dispatchers.IO) {
                    WakeConfirmOccurrenceStore.ownerIdentityForRefire(
                        context = this@AlarmService,
                        alarmId = alarm.id,
                        scheduledAt = scheduledAt,
                        refireCount = refireCount
                    )
                }
            if (origin == null || origin.alarmId != alarm.id) {
                Log.w(TAG, "Aborting Owner WakeConfirm scheduling for alarm=${alarm.id} scheduledAt=$scheduledAt: unprovable owner origin")
                recordIncidentAsync(
                    type = AlarmIncidentEvent.TYPE_WAKE_CONFIRM,
                    status = AlarmIncidentEvent.STATUS_SKIPPED,
                    reasonCode = "WAKE_CONFIRM_ENQUEUE_UNPROVABLE_IDENTITY",
                    source = "AlarmService",
                    alarmId = alarm.id,
                    fireId = fireId,
                    scheduledAt = scheduledAt
                )
                return
            }
            origin.forWorkType(SupportingWorkType.WAKE_CONFIRM)
        } else {
            null
        }
        val commitResult = withContext(Dispatchers.IO) {
            val epochResult = WakeConfirmOccurrenceStore.readRestoreEpoch(repository.database)
            val restoreEpoch = when (epochResult) {
                is WakeConfirmOccurrenceStore.RestoreEpochReadResult.Present -> epochResult.epoch
                WakeConfirmOccurrenceStore.RestoreEpochReadResult.Absent -> 0L
                is WakeConfirmOccurrenceStore.RestoreEpochReadResult.ReadError -> -1L
            }
            if (wakeConfirmOwner != null && restoreEpoch != wakeConfirmOwner.restoreEpoch) {
                return@withContext WakeConfirmOccurrenceStore.CommitResult.Failed(
                    "Owner restoreEpoch mismatch ($restoreEpoch vs ${wakeConfirmOwner.restoreEpoch})"
                )
            }
            val expectedGeneration = alarm.generation.takeIf { !alarm.isQuickAlarm && it > 0 } ?: 0
            WakeConfirmOccurrenceStore.commitDismissLineage(
                context = this@AlarmService,
                alarmId = alarm.id,
                scheduledAt = scheduledAt,
                fireId = fireId,
                refireCount = refireCount,
                wakeConfirmEnabled = alarm.wakeConfirmEnabled,
                isRecurringSchedule = alarm.isRecurringSchedule,
                nowMillis = dismissNowMs,
                delayMinutes = delayMinutes,
                scheduledDueAtMillis = scheduledDueAtMillis,
                expectedGeneration = expectedGeneration,
                restoreEpoch = restoreEpoch,
                ownerInstanceToken = wakeConfirmOwner?.instanceToken.orEmpty(),
                ownerScheduleRevision = wakeConfirmOwner?.scheduleRevision ?: 0L,
                ownerWorkName = wakeConfirmOwner?.ownerUniqueName().orEmpty()
            )
        }
        if (commitResult !is WakeConfirmOccurrenceStore.CommitResult.Committed) {
            Log.w(
                TAG,
                "Aborting WakeConfirm scheduling for alarm=${alarm.id} scheduledAt=$scheduledAt: DE lineage commit failed ($commitResult)"
            )
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_WAKE_CONFIRM,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "WAKE_CONFIRM_DE_LINEAGE_COMMIT_FAILED",
                source = "AlarmService",
                alarmId = alarm.id,
                fireId = fireId,
                scheduledAt = scheduledAt
            )
            return
        }

        val committedRecord = commitResult.record
        val stepToken = committedRecord.stepToken
        val effectiveDueAtMs = WakeConfirmOccurrenceStore.resolveOriginalDueAtMillis(committedRecord, alarm)
            ?: scheduledDueAtMillis
        val effectiveFireId = committedRecord.fireId.ifBlank { fireId }

        if (wakeConfirmOwner != null) {
            val plan = AlarmPostDismissController.wakeConfirmationPlan(
                alarm = alarm,
                fireId = effectiveFireId,
                scheduledAt = scheduledAt,
                refireCount = refireCount,
                stepToken = stepToken,
                ownerWorkIdentity = wakeConfirmOwner
            )
            val delayMs = (effectiveDueAtMs - System.currentTimeMillis()).coerceAtLeast(0L)
            val enqRes = WakeConfirmOccurrenceStore.enqueueAndVerifyWakeConfirmWork(
                context = applicationContext,
                alarmId = alarm.id,
                scheduledAt = scheduledAt,
                plan = plan,
                initialDelayMs = delayMs,
                policy = ExistingWorkPolicy.KEEP,
                reuseExistingIfPresent = true,
                expectedWorkRequestIdString = committedRecord.workRequestId
            )
            val verifiedWorkId = when (enqRes) {
                is WakeConfirmOccurrenceStore.EnqueueVerificationResult.Enqueued -> enqRes.workRequestId
                is WakeConfirmOccurrenceStore.EnqueueVerificationResult.Reused -> enqRes.workRequestId
                is WakeConfirmOccurrenceStore.EnqueueVerificationResult.Failed -> {
                    Log.w(TAG, "Owner WakeConfirm WorkManager enqueue failed for (${alarm.id}, $scheduledAt): ${enqRes.reason}")
                    recordIncidentAsync(
                        type = AlarmIncidentEvent.TYPE_WAKE_CONFIRM,
                        status = AlarmIncidentEvent.STATUS_FAILED,
                        reasonCode = "WAKE_CONFIRM_OWNER_ENQUEUE_FAILED",
                        source = "AlarmService",
                        alarmId = alarm.id,
                        fireId = effectiveFireId,
                        scheduledAt = scheduledAt
                    )
                    return
                }
            }
            val confirmResult = withContext(Dispatchers.IO) {
                WakeConfirmOccurrenceStore.markEnqueueConfirmed(
                    context = this@AlarmService,
                    alarmId = alarm.id,
                    scheduledAt = scheduledAt,
                    stepToken = stepToken,
                    workRequestId = verifiedWorkId
                )
            }
            if (confirmResult !is WakeConfirmOccurrenceStore.CommitResult.Committed) {
                recordIncidentAsync(
                    type = AlarmIncidentEvent.TYPE_WAKE_CONFIRM,
                    status = AlarmIncidentEvent.STATUS_FAILED,
                    reasonCode = "WAKE_CONFIRM_ENQUEUE_CONFIRM_COMMIT_FAILED",
                    source = "AlarmService",
                    alarmId = alarm.id,
                    fireId = effectiveFireId,
                    scheduledAt = scheduledAt
                )
                return
            }
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_WAKE_CONFIRM,
                status = AlarmIncidentEvent.STATUS_REQUESTED,
                reasonCode = "WAKE_CONFIRM_SCHEDULED",
                source = "AlarmService",
                alarmId = alarm.id,
                fireId = effectiveFireId,
                scheduledAt = scheduledAt
            )
            return
        }

        if (!AlarmScheduler.canScheduleExactAlarms(this@AlarmService)) {
            Log.w(
                TAG,
                "Exact alarm permission denied for WakeConfirm start (${alarm.id}, $scheduledAt); DE lineage retained"
            )
            withContext(Dispatchers.IO) {
                WakeConfirmOccurrenceStore.markStartExactAlarmFailed(
                    context = this@AlarmService,
                    alarmId = alarm.id,
                    scheduledAt = scheduledAt,
                    stepToken = stepToken,
                    reasonCode = "WAKE_CONFIRM_START_EXACT_ALARM_PERMISSION_DENIED"
                )
            }
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_SCHEDULE,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "WAKE_CONFIRM_START_EXACT_ALARM_PERMISSION_DENIED",
                source = "AlarmService",
                alarmId = alarm.id,
                fireId = effectiveFireId,
                scheduledAt = scheduledAt
            )
            return
        }

        val showAlarmClockIcon = preferencesManager.getCurrentSettings().showAlarmClockIcon
        val expectedGeneration = committedRecord.expectedGeneration.coerceAtLeast(0)
        val restoreEpoch = committedRecord.restoreEpoch.coerceAtLeast(0L)
        val startScheduled = try {
            AlarmScheduler.scheduleLegacyWakeConfirmStartExactAlarm(
                context = applicationContext,
                alarmId = alarm.id,
                scheduledAt = scheduledAt,
                fireId = effectiveFireId,
                refireCount = refireCount,
                stepToken = stepToken,
                triggerAtMs = effectiveDueAtMs,
                showAlarmClockIcon = showAlarmClockIcon,
                expectedGeneration = expectedGeneration,
                restoreEpoch = restoreEpoch
            )
        } catch (se: SecurityException) {
            Log.w(TAG, "SecurityException scheduling WakeConfirm start for (${alarm.id}, $scheduledAt)", se)
            withContext(Dispatchers.IO) {
                WakeConfirmOccurrenceStore.markStartExactAlarmFailed(
                    context = this@AlarmService,
                    alarmId = alarm.id,
                    scheduledAt = scheduledAt,
                    stepToken = stepToken,
                    reasonCode = "WAKE_CONFIRM_START_OS_SECURITY_EXCEPTION"
                )
            }
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_SCHEDULE,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "WAKE_CONFIRM_START_OS_SECURITY_EXCEPTION",
                source = "AlarmService",
                alarmId = alarm.id,
                fireId = effectiveFireId,
                scheduledAt = scheduledAt
            )
            return
        } catch (e: Exception) {
            val reason = "WAKE_CONFIRM_START_OS_SCHEDULE_FAILED_${e.javaClass.simpleName}"
            Log.w(TAG, "Failed scheduling WakeConfirm start for (${alarm.id}, $scheduledAt): $reason", e)
            withContext(Dispatchers.IO) {
                WakeConfirmOccurrenceStore.markStartExactAlarmFailed(
                    context = this@AlarmService,
                    alarmId = alarm.id,
                    scheduledAt = scheduledAt,
                    stepToken = stepToken,
                    reasonCode = reason
                )
            }
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_SCHEDULE,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = reason,
                source = "AlarmService",
                alarmId = alarm.id,
                fireId = effectiveFireId,
                scheduledAt = scheduledAt
            )
            return
        }

        if (!startScheduled) {
            withContext(Dispatchers.IO) {
                WakeConfirmOccurrenceStore.markStartExactAlarmFailed(
                    context = this@AlarmService,
                    alarmId = alarm.id,
                    scheduledAt = scheduledAt,
                    stepToken = stepToken,
                    reasonCode = "WAKE_CONFIRM_START_EXACT_ALARM_UNAVAILABLE"
                )
            }
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_SCHEDULE,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "WAKE_CONFIRM_START_EXACT_ALARM_UNAVAILABLE",
                source = "AlarmService",
                alarmId = alarm.id,
                fireId = effectiveFireId,
                scheduledAt = scheduledAt
            )
            return
        }

        val confirmResult = withContext(Dispatchers.IO) {
            WakeConfirmOccurrenceStore.markStartExactAlarmConfirmed(
                context = this@AlarmService,
                alarmId = alarm.id,
                scheduledAt = scheduledAt,
                stepToken = stepToken
            )
        }
        if (confirmResult !is WakeConfirmOccurrenceStore.CommitResult.Committed) {
            Log.w(
                TAG,
                "Failed to confirm WakeConfirm DE start exact schedule for (${alarm.id}, $scheduledAt): $confirmResult"
            )
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_WAKE_CONFIRM,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "WAKE_CONFIRM_ENQUEUE_CONFIRM_COMMIT_FAILED",
                source = "AlarmService",
                alarmId = alarm.id,
                fireId = effectiveFireId,
                scheduledAt = scheduledAt
            )
            return
        }
        recordIncidentAsync(
            type = AlarmIncidentEvent.TYPE_WAKE_CONFIRM,
            status = AlarmIncidentEvent.STATUS_REQUESTED,
            reasonCode = "WAKE_CONFIRM_SCHEDULED",
            source = "AlarmService",
            alarmId = alarm.id,
            fireId = effectiveFireId,
            scheduledAt = scheduledAt
        )
        recordIncidentAsync(
            type = AlarmIncidentEvent.TYPE_SCHEDULE,
            status = AlarmIncidentEvent.STATUS_SUCCEEDED,
            reasonCode = if (showAlarmClockIcon) {
                "WAKE_CONFIRM_START_SET_ALARM_CLOCK"
            } else {
                "WAKE_CONFIRM_START_SET_EXACT_ALLOW_WHILE_IDLE"
            },
            source = "AlarmService",
            alarmId = alarm.id,
            fireId = effectiveFireId,
            scheduledAt = scheduledAt
        )
    }

    /**
     * The time as this phone shows it, for a notification a person reads.
     *
     * Follows the device locale, so a Japanese phone gets the Japanese
     * meridiem and the ringing notification matches the alarm card that
     * launched it. Deliberately not the same function as [wireAlarmTime].
     */
    private fun displayAlarmTime(alarm: Alarm): String = AlarmTimeFormatter.format(
        alarm.time.hour,
        alarm.time.minute,
        preferencesManager.getCachedSettings().is24HourFormat
    )

    /**
     * The time as it goes out over a webhook payload or a broadcast extra.
     *
     * Pinned to Locale.US on purpose: this is a value another system parses or
     * matches on, and it must not change shape when the phone's language does.
     * Anything a person reads should call [displayAlarmTime] instead.
     */
    private fun wireAlarmTime(alarm: Alarm): String {
        val time = alarm.time
        return if (preferencesManager.getCachedSettings().is24HourFormat) {
            String.format(Locale.US, "%02d:%02d", time.hour, time.minute)
        } else {
            val h = if (time.hour % 12 == 0) 12 else time.hour % 12
            val amPm = if (time.hour < 12) "AM" else "PM"
            String.format(Locale.US, "%d:%02d %s", h, time.minute, amPm)
        }
    }

    private fun cleanupRejectedActiveStart(startId: Int) {
        if (currentGeneration() != null) return
        lastForegroundFsiGen = null
        if (isForeground.compareAndSet(true, false)) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        }
        testOnStopSelfCalled?.invoke()
        if (stopSelfResult(startId) && !isForeground.get() && currentGeneration() == null) {
            releaseWakeLockSafely()
        }
    }

    private fun resolveMatchingFiringSession(
        activeSessions: List<AlarmSessionEntity>,
        incomingGen: AlarmGeneration,
        incomingEnvelope: AlarmFireDismissContract.CanonicalEnvelope? = null
    ): AlarmSessionEntity? {
        val firingSessions = activeSessions.filter {
            it.alarmId == incomingGen.alarmId && it.sessionState == AlarmSessionState.FIRING.name
        }
        if (firingSessions.isEmpty()) return null
        if (incomingEnvelope != null) {
            firingSessions.firstOrNull { it.sessionId == incomingEnvelope.sessionId }?.let { return it }
        }
        val exact = firingSessions.firstOrNull {
            it.fireId == incomingGen.fireId || it.canonicalBaseTriggerMs == incomingGen.scheduledAt
        }
        if (exact != null) return exact
        if (currentGeneration()?.matches(incomingGen) == true &&
            isCurrentStartSnoozeRefire &&
            firingSessions.size == 1
        ) {
            return firingSessions.single()
        }
        if (currentGeneration() == null &&
            firingSessions.size == 1 &&
            firingSessions.single().snoozeCount > 0 &&
            incomingGen.scheduledAt > firingSessions.single().canonicalBaseTriggerMs
        ) {
            return firingSessions.single()
        }
        return null
    }

    private suspend fun resolveCanonicalTargetSession(
        activeBridge: AlarmSessionRuntimeBridge,
        incomingGen: AlarmGeneration,
        incomingEnvelope: AlarmFireDismissContract.CanonicalEnvelope? = null
    ): AlarmSessionEntity? {
        val cached = currentCanonicalSession
        if (cached != null) {
            resolveMatchingFiringSession(listOf(cached), incomingGen, incomingEnvelope)?.let { return it }
        }
        return resolveMatchingFiringSession(
            activeBridge.getActiveSessionsForAlarm(incomingGen.alarmId),
            incomingGen,
            incomingEnvelope
        )
    }

    private suspend fun supersedeCanonicalSessionBeforeStart(
        activeBridge: AlarmSessionRuntimeBridge,
        authority: com.sysadmindoc.alarmclock.domain.session.SessionRuntimeBridgeAuthority?,
        target: AlarmSessionEntity,
        incomingAlarmId: Long,
        nowWallMs: Long,
        elapsedMs: Long,
        bootCount: Long
    ): Boolean {
        // 1. Read-only lookup of any active Snooze token BEFORE committing Room CAS;
        //    never mutate OS AlarmManager or stop A's audio/jobs before CAS succeeds.
        val activeSnoozeToken = if (target.sessionState == AlarmSessionState.SNOOZED.name) {
            activeBridge.findActiveSnoozeTokenForSession(target)?.also {
                if (authority == null) return false
            }
        } else {
            null
        }

        // 2. Commit canonical SUPERSEDE CAS in Room FIRST.
        testBeforeBridgeSupersedeHook?.invoke()
        testOnBridgeBoundaryChecked?.invoke(BridgeAction.SUPERSEDE, true)
        val outcome = activeBridge.onSupersede(
            BridgeTerminalRequest(
                sessionId = target.sessionId,
                expectedVersion = target.sessionVersion,
                expectedState = target.sessionState,
                expectedAdmissionKey = target.admissionKey,
                expectedGeneration = target.generation,
                expectedRevision = target.revision,
                nowWallClockMs = nowWallMs,
                elapsedRealtimeMs = elapsedMs,
                bootCount = bootCount
            )
        )
        if (outcome !is SessionBridgeOutcome.CanonicalResult ||
            outcome.outcome !is SessionTransitionOutcome.Success
        ) {
            return false
        }
        val committedSession = outcome.outcome.session
        if (currentCanonicalSession?.sessionId == target.sessionId) {
            currentCanonicalSession = null
        }
        com.sysadmindoc.alarmclock.worker.WakeConfirmWorker.cancelCanonicalWork(
            applicationContext,
            target.sessionId,
            target.sessionVersion,
            session = target
        )
        com.sysadmindoc.alarmclock.worker.WakeConfirmWorker.cancelCanonicalPrompt(
            applicationContext,
            target.sessionId,
            target.sessionVersion
        )

        // 3. ONLY after Room CAS succeeded: tear down A's audio/jobs.
        val currentGen = currentGeneration()
        if (currentGen != null && currentGen.alarmId == target.alarmId) {
            autoSilenceJob?.cancel()
            autoSilenceJob = null
            backupSoundJob?.cancel()
            backupSoundJob = null
            flashlightJob?.cancel()
            flashlightJob = null
            volumeJob?.cancel()
            volumeJob = null
            stopAlarmPlayback(currentGen)
        }

        // 4. ONLY after Room CAS succeeded: cancel exact Snooze OS PendingIntent (if any).
        //    If OS cancel fails/is rejected, keep A = COMPLETED/SUPERSEDED, keep IssuedOccurrence = ISSUED
        //    as persistent recovery target for P5-C, record incident, and proceed safely (Terminal Fence).
        if (activeSnoozeToken != null && authority != null) {
            val cancelOutcome = try {
                alarmScheduler.cancelCanonicalSnoozeTokenized(
                    bridgeAuthority = authority,
                    alarmId = target.alarmId,
                    snoozeIssueToken = activeSnoozeToken,
                    expectedAlarmGeneration = target.generation,
                    expectedSessionRevision = target.revision,
                    expectedScheduledAt = target.refireEpochMs
                )
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (t: Throwable) {
                CanonicalSnoozeCancelOutcome.OsCancelUncertain(
                    alarmId = target.alarmId,
                    snoozeIssueToken = activeSnoozeToken,
                    cause = t
                )
            }
            val cancelFireId = "alarm-${target.alarmId}-$activeSnoozeToken"
            when (cancelOutcome) {
                is CanonicalSnoozeCancelOutcome.OsCancelUncertain -> {
                    recordIncident(
                        type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                        status = AlarmIncidentEvent.STATUS_FAILED,
                        reasonCode = "SUPERSEDE_SNOOZE_CANCEL_UNCERTAIN",
                        source = "AlarmService",
                        alarmId = target.alarmId,
                        fireId = cancelFireId,
                        scheduledAt = target.refireEpochMs.coerceAtLeast(0L)
                    )
                }
                is CanonicalSnoozeCancelOutcome.DbRevokeFailed -> {
                    recordIncident(
                        type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                        status = AlarmIncidentEvent.STATUS_FAILED,
                        reasonCode = "SUPERSEDE_SNOOZE_DB_REVOKE_FAILED",
                        source = "AlarmService",
                        alarmId = target.alarmId,
                        fireId = cancelFireId,
                        scheduledAt = target.refireEpochMs.coerceAtLeast(0L)
                    )
                }
                is CanonicalSnoozeCancelOutcome.Rejected -> {
                    recordIncident(
                        type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                        status = AlarmIncidentEvent.STATUS_FAILED,
                        reasonCode = "SUPERSEDE_SNOOZE_CANCEL_REJECTED",
                        source = "AlarmService",
                        alarmId = target.alarmId,
                        fireId = cancelFireId,
                        scheduledAt = target.refireEpochMs.coerceAtLeast(0L)
                    )
                }
                CanonicalSnoozeCancelOutcome.BridgeInactive -> {
                    recordIncident(
                        type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                        status = AlarmIncidentEvent.STATUS_FAILED,
                        reasonCode = "SUPERSEDE_SNOOZE_CANCEL_BRIDGE_INACTIVE",
                        source = "AlarmService",
                        alarmId = target.alarmId,
                        fireId = cancelFireId,
                        scheduledAt = target.refireEpochMs.coerceAtLeast(0L)
                    )
                }
                is CanonicalSnoozeCancelOutcome.CancelledAndRevoked,
                is CanonicalSnoozeCancelOutcome.NoExistingRegistration -> Unit
            }
        }

        val targetGen = AlarmGeneration(target.alarmId, target.canonicalBaseTriggerMs, target.fireId)
        cancelGuardianWork(target.alarmId, target.canonicalBaseTriggerMs)
        clearAlarmRuntimeState(target.alarmId)

        if (target.alarmId != incomingAlarmId) {
            AlarmServiceCallbackPolicy.defaultTracker.markFinalized(targetGen)
            val preemptedAlarm = repository.getById(target.alarmId)?.sanitized()
            if (preemptedAlarm != null) {
                recordEventAsync(
                    alarm = preemptedAlarm,
                    scheduledAt = target.canonicalBaseTriggerMs,
                    firedAt = target.createdAtEpochMs,
                    action = AlarmEvent.ACTION_MISSED,
                    snoozeCount = target.snoozeCount
                )
            }
            alarmIncidentRepository.recordAsync(
                alarmId = target.alarmId,
                fireId = target.fireId.ifBlank { AlarmIncidentEvent.fireIdFor(target.alarmId, target.canonicalBaseTriggerMs) },
                scheduledAt = target.canonicalBaseTriggerMs,
                type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                status = AlarmIncidentEvent.STATUS_SUCCEEDED,
                reasonCode = "PREEMPTED_BY_OVERLAPPING_ALARM",
                source = "AlarmService"
            )
            alarmScheduler.handleAlarmFired(target.alarmId, target.canonicalBaseTriggerMs)
        }
        val matchesCurrentTarget = currentGen != null && currentGen.alarmId == target.alarmId
        val supersedeScheduledAt = if (matchesCurrentTarget) {
            currentGen!!.scheduledAt
        } else {
            target.canonicalBaseTriggerMs
        }
        val supersedeRefireCount = if (matchesCurrentTarget) currentWakeConfirmRefireCount else 0
        val activeNonceAtSupersede = if (matchesCurrentTarget) currentActiveNonce else null
        val unlockedNonceAtSupersede = if (matchesCurrentTarget) currentUnlockedClaimNonce else null
        retireTerminalClaimOnAction(
            key = OutputOccurrenceKey(target.alarmId, supersedeScheduledAt, supersedeRefireCount),
            outcome = LegacyTerminalOutcome.CONSUMED_PREEMPTED,
            activeNonce = activeNonceAtSupersede,
            unlockedNonce = unlockedNonceAtSupersede,
            wakeConfirm = null,
            canonicalSessionWitness = committedSession,
            priorTargetRefireEpochMs = target.refireEpochMs
        )
        if (matchesCurrentTarget) {
            currentActiveNonce = null
            currentClaimNonce = null
            currentUnlockedClaimNonce = null
        }
        return true
    }

    private suspend fun handleActiveBridgeStartCommand(
        activeBridge: AlarmSessionRuntimeBridge,
        startId: Int,
        startGen: AlarmGeneration,
        incomingWakeConfirmRefireCount: Int,
        incomingClaimNonce: String?,
        incomingUnlockedClaimNonce: String? = null,
        incomingRestoreEpoch: Long,
        incomingIsQuick: Boolean?,
        incomingExpectedGeneration: Int,
        incomingIssueToken: String?,
        incomingRestoreEpochExtra: Long? = null
    ) {
        suspend fun abortIncomingClaim(outcome: LegacyTerminalOutcome = LegacyTerminalOutcome.REJECTED_NO_OUTPUT) {
            if (startGen.alarmId <= 0L || startGen.scheduledAt <= 0L) return
            val key = OutputOccurrenceKey(startGen.alarmId, startGen.scheduledAt, incomingWakeConfirmRefireCount)
            if (getGate().isEnabled && !incomingClaimNonce.isNullOrBlank()) {
                withContext(NonCancellable + Dispatchers.IO) {
                    getGate().abortClaim(this@AlarmService, key, incomingClaimNonce, outcome)
                    com.sysadmindoc.alarmclock.directboot.DirectBootLegacyClaimStore.retireCompletedLegacyClaim(
                        context = this@AlarmService,
                        key = key
                    )
                }
            } else if (!getGate().isEnabled && !incomingUnlockedClaimNonce.isNullOrBlank()) {
                withContext(NonCancellable + Dispatchers.IO) {
                    com.sysadmindoc.alarmclock.directboot.DirectBootLegacyClaimStore.abortAndRetireUnlockedClaim(
                        this@AlarmService,
                        key,
                        incomingUnlockedClaimNonce,
                        outcome
                    )
                }
            }
        }
        when (AlarmServiceAdmissionPolicy.classifyStart(currentGeneration(), startGen)) {
            StartAdmissionDecision.REJECT_INVALID -> {
                recordIncident(
                    type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                    status = AlarmIncidentEvent.STATUS_FAILED,
                    reasonCode = "INVALID_START_COMMAND_REJECTED",
                    source = "AlarmService"
                )
                abortIncomingClaim()
                cleanupRejectedActiveStart(startId)
                return
            }
            StartAdmissionDecision.DUPLICATE_IDEMPOTENT -> {
                val isStaleGen = incomingExpectedGeneration > 0 &&
                    currentAlarmDbGeneration > 0 &&
                    incomingExpectedGeneration != currentAlarmDbGeneration
                recordIncident(
                    type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                    status = if (isStaleGen) AlarmIncidentEvent.STATUS_FAILED else AlarmIncidentEvent.STATUS_SUCCEEDED,
                    reasonCode = if (isStaleGen) "STALE_FIRE_REJECTED_STALE_GENERATION" else "DUPLICATE_START_COMMAND_IGNORED",
                    source = "AlarmService",
                    alarmId = startGen.alarmId,
                    fireId = startGen.fireId,
                    scheduledAt = startGen.scheduledAt
                )
                return
            }
            StartAdmissionDecision.REJECT_STALE -> {
                val isStaleGen = incomingExpectedGeneration > 0 &&
                    currentAlarmDbGeneration > 0 &&
                    incomingExpectedGeneration != currentAlarmDbGeneration
                recordIncident(
                    type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                    status = AlarmIncidentEvent.STATUS_FAILED,
                    reasonCode = if (isStaleGen) "STALE_FIRE_REJECTED_STALE_GENERATION" else "STALE_START_COMMAND_REJECTED",
                    source = "AlarmService",
                    alarmId = startGen.alarmId,
                    fireId = startGen.fireId,
                    scheduledAt = startGen.scheduledAt
                )
                abortIncomingClaim()
                cleanupRejectedActiveStart(startId)
                return
            }
            StartAdmissionDecision.REJECT_CONFLICTING -> {
                recordIncident(
                    type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                    status = AlarmIncidentEvent.STATUS_FAILED,
                    reasonCode = "CONFLICTING_START_COMMAND_REJECTED",
                    source = "AlarmService"
                )
                abortIncomingClaim()
                cleanupRejectedActiveStart(startId)
                return
            }
            StartAdmissionDecision.ADMIT_NEW -> Unit
        }

        val validation = validateIncomingStartCandidate(
            startGen = startGen,
            wakeConfirmRefireCount = incomingWakeConfirmRefireCount,
            incomingRestoreEpoch = incomingRestoreEpoch,
            incomingIsQuick = incomingIsQuick,
            incomingExpectedGeneration = incomingExpectedGeneration
        )
        if (validation is StartCandidateValidation.Rejected) {
            recordIncident(
                type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = validation.reasonCode,
                source = "AlarmService",
                alarmId = startGen.alarmId,
                fireId = startGen.fireId,
                scheduledAt = startGen.scheduledAt
            )
            abortIncomingClaim()
            cleanupRejectedActiveStart(startId)
            return
        }

        val alarm = (validation as StartCandidateValidation.Valid).alarm
        if (alarm.isQuickAlarm && startGen.scheduledAt > 0L) {
            val hasCeQuickReceipt = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                val currentRestoreEpoch = try {
                    repository.database.scheduleAuthorityDao().getMetaById(1)?.restoreEpoch
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    null
                }
                try {
                    val receiptDao = repository.database.directBootOccurrenceReceiptDao()
                    receiptDao.findByAlarmId(alarm.id).any {
                        com.sysadmindoc.alarmclock.data.local.entity.DirectBootOccurrenceReceipt
                            .matchesQuickReceiptForEpoch(it, alarm.id, startGen.scheduledAt, currentRestoreEpoch)
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    false
                }
            }
            if (hasCeQuickReceipt) {
                recordIncident(
                    type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                    status = AlarmIncidentEvent.STATUS_SKIPPED,
                    reasonCode = "DUPLICATE_QUICK_CE_RECEIPT_EXISTS",
                    source = "AlarmService",
                    alarmId = startGen.alarmId,
                    fireId = startGen.fireId,
                    scheduledAt = startGen.scheduledAt
                )
                abortIncomingClaim(LegacyTerminalOutcome.DUPLICATE_ABORTED)
                cleanupRejectedActiveStart(startId)
                return
            }
            val quickClaimOutputStatus = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                val deContext = if (isDeviceProtectedStorage) this@AlarmService else createDeviceProtectedStorageContext()
                com.sysadmindoc.alarmclock.directboot.DirectBootLegacyClaimStore.inspectQuickClaimOutputStatus(
                    deContext,
                    alarm.id,
                    startGen.scheduledAt
                )
            }
            when (quickClaimOutputStatus) {
                com.sysadmindoc.alarmclock.directboot.QuickClaimOutputStatus.OUTPUT_OBSERVED_OR_CONSUMED -> {
                    recordIncident(
                        type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                        status = AlarmIncidentEvent.STATUS_SKIPPED,
                        reasonCode = "DUPLICATE_QUICK_OUTPUT_OBSERVED",
                        source = "AlarmService",
                        alarmId = startGen.alarmId,
                        fireId = startGen.fireId,
                        scheduledAt = startGen.scheduledAt
                    )
                    abortIncomingClaim(LegacyTerminalOutcome.DUPLICATE_ABORTED)
                    cleanupRejectedActiveStart(startId)
                    return
                }
                com.sysadmindoc.alarmclock.directboot.QuickClaimOutputStatus.UNCERTAIN_OR_CORRUPT -> {
                    recordIncident(
                        type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                        status = AlarmIncidentEvent.STATUS_FAILED,
                        reasonCode = "QUICK_LEGACY_CLAIM_UNVERIFIABLE",
                        source = "AlarmService",
                        alarmId = startGen.alarmId,
                        fireId = startGen.fireId,
                        scheduledAt = startGen.scheduledAt
                    )
                    abortIncomingClaim()
                    cleanupRejectedActiveStart(startId)
                    return
                }
                com.sysadmindoc.alarmclock.directboot.QuickClaimOutputStatus.NONE_OR_PRE_OUTPUT -> Unit
            }
        }
        val (nowWallMs, elapsedMs, bootCount) = resolveCanonicalClockAndBoot()
        if (nowWallMs <= 0L || elapsedMs < 0L || bootCount <= 0L) {
            recordIncident(
                type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "CANONICAL_CLOCK_OR_BOOT_INVALID",
                source = "AlarmService",
                alarmId = startGen.alarmId,
                fireId = startGen.fireId,
                scheduledAt = startGen.scheduledAt
            )
            abortIncomingClaim()
            cleanupRejectedActiveStart(startId)
            return
        }

        val settings = preferencesManager.getCurrentSettings()
        val effectiveAutoSilence = if (alarm.isQuickAlarm) {
            null
        } else {
            settings.autoSilenceMinutes
        }

        val authority = activeBridge.activeAuthorityIfEnabled()
        val allActiveSessions = activeBridge.getActiveSessions()
        val incomingOccurrenceKey = AlarmOccurrenceId.fromAlarm(alarm, startGen.scheduledAt).key
        val isSnoozeRefireTarget: (AlarmSessionEntity) -> Boolean = { s ->
            s.alarmId == alarm.id &&
                s.sessionState == AlarmSessionState.SNOOZED.name &&
                s.refireEpochMs == startGen.scheduledAt
        }

        if (incomingIssueToken == null) {
            val cached = currentCanonicalSession
            val mergedActiveSessions = buildList {
                var replacedCached = false
                for (s in allActiveSessions) {
                    if (cached != null && cached.sessionId == s.sessionId) {
                        add(cached)
                        replacedCached = true
                    } else {
                        add(s)
                    }
                }
                if (cached != null && !replacedCached && cached.sessionState != AlarmSessionState.COMPLETED.name) {
                    add(cached)
                }
            }
            val sameOccurrenceConflict = mergedActiveSessions.any {
                it.alarmId == alarm.id &&
                    it.occurrenceKey == incomingOccurrenceKey &&
                    !isSnoozeRefireTarget(it)
            }
            if (!sameOccurrenceConflict) {
                val sessionsToSupersede = mergedActiveSessions.filter { s ->
                    s.alarmId == alarm.id &&
                        !isSnoozeRefireTarget(s) &&
                        s.occurrenceKey != incomingOccurrenceKey
                }
                for (target in sessionsToSupersede) {
                    val superseded = supersedeCanonicalSessionBeforeStart(
                        activeBridge = activeBridge,
                        authority = authority,
                        target = target,
                        incomingAlarmId = alarm.id,
                        nowWallMs = nowWallMs,
                        elapsedMs = elapsedMs,
                        bootCount = bootCount
                    )
                    if (!superseded) {
                        recordIncident(
                            type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                            status = AlarmIncidentEvent.STATUS_FAILED,
                            reasonCode = "CANONICAL_SUPERSEDE_FAILED",
                            source = "AlarmService",
                            alarmId = startGen.alarmId,
                            fireId = startGen.fireId,
                            scheduledAt = startGen.scheduledAt
                        )
                        abortIncomingClaim()
                        cleanupRejectedActiveStart(startId)
                        return
                    }
                }
            }
        }

        val priorGen = currentGeneration()
        val priorSession = currentCanonicalSession
        val isSnoozeRefire = allActiveSessions.any { isSnoozeRefireTarget(it) }
        testOnBridgeBoundaryChecked?.invoke(
            if (isSnoozeRefire) BridgeAction.SNOOZE_REFIRE else BridgeAction.ADMIT,
            true
        )
        val bridgeOutcome = activeBridge.onStart(
            BridgeStartRequest(
                alarm = alarm,
                settings = settings,
                effectiveNormalAutoSilenceMinutes = effectiveAutoSilence,
                fireId = startGen.fireId,
                canonicalBaseTriggerMs = startGen.scheduledAt,
                scheduledTargetEpochMs = startGen.scheduledAt,
                nowWallClockMs = nowWallMs,
                elapsedRealtimeMs = elapsedMs,
                bootCount = bootCount,
                incomingExpectedGeneration = incomingExpectedGeneration.takeIf { it > 0 },
                incomingIssueToken = incomingIssueToken,
                incomingRestoreEpoch = incomingRestoreEpochExtra,
                incomingUnlockedClaimNonce = incomingUnlockedClaimNonce,
                incomingWakeConfirmRefireCount = incomingWakeConfirmRefireCount
            )
        )
        if (bridgeOutcome is SessionBridgeOutcome.DuplicateOccurrenceExisting) {
            recordIncident(
                type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                status = AlarmIncidentEvent.STATUS_SKIPPED,
                reasonCode = "DUPLICATE_OCCURRENCE_EXISTING",
                source = "AlarmService",
                alarmId = startGen.alarmId,
                fireId = startGen.fireId,
                scheduledAt = startGen.scheduledAt
            )
            abortIncomingClaim(LegacyTerminalOutcome.DUPLICATE_ABORTED)
            cleanupRejectedActiveStart(startId)
            return
        }
        if (bridgeOutcome !is SessionBridgeOutcome.CanonicalResult ||
            bridgeOutcome.outcome !is SessionTransitionOutcome.Success
        ) {
            val rejectReason = when (bridgeOutcome) {
                is SessionBridgeOutcome.FailClosedRejected -> bridgeOutcome.reason
                is SessionBridgeOutcome.CanonicalResult -> when (val o = bridgeOutcome.outcome) {
                    is SessionTransitionOutcome.StaleEventRejected -> o.reason
                    is SessionTransitionOutcome.DeadlineExpired -> o.reason
                    is SessionTransitionOutcome.InvalidStateTransition -> "${o.currentState}_${o.requestedEvent}"
                    is SessionTransitionOutcome.ConflictRejected -> "CONFLICT"
                    is SessionTransitionOutcome.TerminalImmutable -> "TERMINAL_IMMUTABLE"
                    is SessionTransitionOutcome.DuplicateAdmissionRejected -> "DUPLICATE_ADMISSION"
                    else -> null
                }
                else -> null
            }
            val reasonCode = if (!rejectReason.isNullOrBlank()) {
                "CANONICAL_START_REJECTED_$rejectReason"
            } else {
                "CANONICAL_START_REJECTED"
            }
            recordIncident(
                type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = reasonCode,
                source = "AlarmService",
                alarmId = startGen.alarmId,
                fireId = startGen.fireId,
                scheduledAt = startGen.scheduledAt
            )
            abortIncomingClaim()
            cleanupRejectedActiveStart(startId)
            return
        }

        val admittedSession = bridgeOutcome.outcome.session
        val election = activeBridge.electForegroundOwnerForService(
            nowWallClockMs = nowWallMs,
            elapsedRealtimeMs = elapsedMs,
            bootCount = bootCount,
            serviceInstanceToken = serviceInstanceToken,
            isServiceAlive = { !isServiceDestroyed.get() }
        )
        if (isServiceDestroyed.get()) {
            handleDestroyedServiceElectionResult(
                activeBridge = activeBridge,
                election = election,
                nowWallClockMs = nowWallMs,
                elapsedRealtimeMs = elapsedMs,
                bootCount = bootCount,
                fallbackAlarmId = startGen.alarmId,
                fallbackFireId = startGen.fireId,
                fallbackScheduledAt = startGen.scheduledAt
            )
            return
        }
        when (election) {
            is com.sysadmindoc.alarmclock.domain.session.LifoForegroundElectionResult.BlockedByUnknownOrQuarantine -> {
                recordIncident(
                    type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                    status = AlarmIncidentEvent.STATUS_FAILED,
                    reasonCode = "LIFO_ELECTION_BLOCKED_${election.reason}",
                    source = "AlarmService",
                    alarmId = startGen.alarmId,
                    fireId = startGen.fireId,
                    scheduledAt = startGen.scheduledAt
                )
                abortIncomingClaim()
                if (priorGen != null) {
                    autoSilenceJob?.cancel()
                    autoSilenceJob = null
                    absoluteTimeoutJob?.cancel()
                    absoluteTimeoutJob = null
                    backupSoundJob?.cancel()
                    backupSoundJob = null
                    flashlightJob?.cancel()
                    flashlightJob = null
                    volumeJob?.cancel()
                    volumeJob = null
                    stopAlarmPlayback(priorGen)
                    currentCanonicalSession = null
                    currentCanonicalOwnerLease = null
                    publishCanonicalEnvelope()
                    currentAlarmId = -1
                    currentScheduledAt = 0L
                    currentFireId = ""
                    currentAlarmDbGeneration = 0
                    isCurrentStartSnoozeRefire = false
                    updateActiveAlarm(null, targetGen = priorGen)
                }
                cleanupRejectedActiveStart(startId)
                return
            }
            is com.sysadmindoc.alarmclock.domain.session.LifoForegroundElectionResult.NoForegroundOwner,
            is com.sysadmindoc.alarmclock.domain.session.LifoForegroundElectionResult.InactiveBridge -> {
                recordIncident(
                    type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                    status = AlarmIncidentEvent.STATUS_FAILED,
                    reasonCode = "LIFO_ELECTION_NO_OWNER",
                    source = "AlarmService",
                    alarmId = startGen.alarmId,
                    fireId = startGen.fireId,
                    scheduledAt = startGen.scheduledAt
                )
                abortIncomingClaim()
                cleanupRejectedActiveStart(startId)
                return
            }
            is com.sysadmindoc.alarmclock.domain.session.LifoForegroundElectionResult.ForegroundOwner -> {
                if (election.session.sessionId != admittedSession.sessionId || !election.isRingingEligible) {
                    if (election.session.sessionId != admittedSession.sessionId) {
                        recordIncidentAsync(
                            type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                            status = AlarmIncidentEvent.STATUS_SUCCEEDED,
                            reasonCode = "BACKGROUND_REFIRE_LOGICAL_ONLY",
                            source = "AlarmService",
                            alarmId = startGen.alarmId,
                            fireId = startGen.fireId,
                            scheduledAt = startGen.scheduledAt
                        )
                    }
                    if (priorGen != null &&
                        priorSession?.sessionId == election.session.sessionId &&
                        election.isRingingEligible
                    ) {
                        if (isServiceDestroyed.get()) {
                            releaseDestroyedServiceLeaseAndCompensate(
                                activeBridge = activeBridge,
                                expectedLease = election.ownerLease,
                                nowWallClockMs = nowWallMs,
                                elapsedRealtimeMs = elapsedMs,
                                bootCount = bootCount,
                                alarmId = election.session.alarmId,
                                fireId = election.session.fireId,
                                scheduledAt = election.session.canonicalBaseTriggerMs
                            )
                            return
                        }
                        currentCanonicalSession = election.session
                        currentCanonicalOwnerLease = election.ownerLease
                        publishCanonicalEnvelope()
                        return
                    }
                    val applied = applyElectedForegroundOwnerLocked(
                        activeBridge = activeBridge,
                        electedSession = election.session,
                        ownerLease = election.ownerLease,
                        nowWallMs = nowWallMs
                    )
                    if (!applied && !isServiceDestroyed.get() && currentGeneration() == null) {
                        abortIncomingClaim()
                        cleanupRejectedActiveStart(startId)
                    }
                    return
                }
            }
        }

        val electedSession = election.session
        val electedLease = election.ownerLease

        testBeforeDeliverFiringEffectsHook?.invoke()

        if (isServiceDestroyed.get()) {
            releaseDestroyedServiceLeaseAndCompensate(
                activeBridge = activeBridge,
                expectedLease = electedLease,
                nowWallClockMs = nowWallMs,
                elapsedRealtimeMs = elapsedMs,
                bootCount = bootCount,
                alarmId = electedSession.alarmId,
                fireId = electedSession.fireId,
                scheduledAt = electedSession.canonicalBaseTriggerMs
            )
            return
        }

        val verified = activeBridge.verifyCanonicalForegroundOwnerStillCurrent(electedSession.sessionId, electedLease)
        if (!verified) {
            recordIncident(
                type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "EFFECT_ABORTED_OWNER_CHANGED_BEFORE_EFFECT",
                source = "AlarmService",
                alarmId = startGen.alarmId,
                fireId = startGen.fireId,
                scheduledAt = startGen.scheduledAt
            )
            abortIncomingClaim()
            if (priorGen != null) {
                autoSilenceJob?.cancel()
                autoSilenceJob = null
                absoluteTimeoutJob?.cancel()
                absoluteTimeoutJob = null
                backupSoundJob?.cancel()
                backupSoundJob = null
                flashlightJob?.cancel()
                flashlightJob = null
                volumeJob?.cancel()
                volumeJob = null
                stopAlarmPlayback(priorGen)
                currentCanonicalSession = null
                currentCanonicalOwnerLease = null
                publishCanonicalEnvelope()
                currentAlarmId = -1
                currentScheduledAt = 0L
                currentFireId = ""
                currentAlarmDbGeneration = 0
                isCurrentStartSnoozeRefire = false
                lastForegroundFsiGen = null
                updateActiveAlarm(null, targetGen = priorGen)
            }
            cleanupRejectedActiveStart(startId)
            return
        }

        if (priorGen != null && !priorGen.matches(startGen)) {
            val preemptedUnlockedNonce = currentUnlockedClaimNonce
            val preemptedRefireCount = currentWakeConfirmRefireCount
            val priorSessionIsTerminal = priorSession == null ||
                activeBridge.getSessionById(priorSession.sessionId)?.sessionState == AlarmSessionState.COMPLETED.name
            if (!preemptedUnlockedNonce.isNullOrBlank() && !getGate().isEnabled && priorSessionIsTerminal) {
                val preemptedKey = OutputOccurrenceKey(priorGen.alarmId, priorGen.scheduledAt, preemptedRefireCount)
                val retired = withContext(NonCancellable + Dispatchers.IO) {
                    com.sysadmindoc.alarmclock.directboot.DirectBootLegacyClaimStore.completeAndRetireUnlockedTerminal(
                        this@AlarmService,
                        preemptedKey,
                        preemptedUnlockedNonce,
                        LegacyTerminalOutcome.CONSUMED_PREEMPTED
                    )
                }
                if (retired && priorSession != null) {
                    withContext(NonCancellable) {
                        activeBridge.pruneRetiredUnlockedClaimBindings(
                            sessionId = priorSession.sessionId,
                            retiredKeys = setOf(preemptedKey)
                        )
                    }
                }
            }
            autoSilenceJob?.cancel()
            autoSilenceJob = null
            absoluteTimeoutJob?.cancel()
            absoluteTimeoutJob = null
            backupSoundJob?.cancel()
            backupSoundJob = null
            flashlightJob?.cancel()
            flashlightJob = null
            volumeJob?.cancel()
            volumeJob = null
            stopAlarmPlayback(priorGen)
        }

        currentCanonicalSession = electedSession
        currentCanonicalOwnerLease = electedLease
        val priorSessionToCancel = priorSession ?: currentCanonicalSession
        if (priorSessionToCancel != null) {
            SnoozeCountdownReceiver.cancelAwait(this, targetSessionId = priorSessionToCancel.sessionId, targetSessionVersion = priorSessionToCancel.sessionVersion)
        } else {
            SnoozeCountdownReceiver.cancel(this)
        }
        currentAlarmId = startGen.alarmId
        currentScheduledAt = startGen.scheduledAt
        currentFireId = startGen.fireId
        currentAlarmDbGeneration = if (alarm.isQuickAlarm) 0 else alarm.generation
        isCurrentStartSnoozeRefire = (bridgeOutcome.action == BridgeAction.SNOOZE_REFIRE)
        alarmFiredAt = nowWallMs
        currentSnoozeCount = electedSession.snoozeCount
        currentWakeConfirmRefireCount = incomingWakeConfirmRefireCount
        currentClaimNonce = incomingClaimNonce
        currentUnlockedClaimNonce = incomingUnlockedClaimNonce
        currentAlarmVolume = alarm.volume
        backupSoundEscalated = false
        clearUiSuppressionForNewStart(startGen)
        recordIncidentAsync(
            type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
            status = AlarmIncidentEvent.STATUS_RECEIVED,
            reasonCode = "START_COMMAND_RECEIVED",
            source = "AlarmService"
        )
        activateAlarmMediaSession("START_COMMAND")
        startForegroundWithPlaceholder(startGen, alarmFiredAt)
        updateActiveAlarm(
            ActiveAlarmSnapshot(
                alarmId = startGen.alarmId,
                scheduledAt = startGen.scheduledAt,
                fireId = startGen.fireId,
                firedAt = alarmFiredAt,
                state = "FIRING"
            ),
            targetGen = startGen
        )
        deliverFiringSideEffects(
            alarm = alarm,
            startGen = startGen,
            settings = settings,
            activeBridge = activeBridge,
            expectedOwnerLease = electedLease
        )
    }

    @VisibleForTesting
    internal suspend fun recoverCanonicalForegroundState(): Boolean = activeServiceMutex.withLock {
        val activeBridge = resolveActiveSessionBridge() ?: return@withLock false
        val (nowWallMs, elapsedMs, bootCount) = resolveCanonicalClockAndBoot()
        if (nowWallMs <= 0L || elapsedMs < 0L || bootCount <= 0L) {
            return@withLock false
        }
        return@withLock promoteNextCanonicalForegroundOrStop(
            activeBridge = activeBridge,
            endedAlarmId = currentAlarmId,
            resumePausedChallenge = true
        )
    }

    private suspend fun promoteNextCanonicalForegroundOrStop(
        activeBridge: AlarmSessionRuntimeBridge,
        endedAlarmId: Long,
        resumePausedChallenge: Boolean = false
    ): Boolean {
        if (isServiceDestroyed.get()) return false

        testBeforeLifoPromotionHook?.invoke()

        if (isServiceDestroyed.get()) return false

        val (promoWallMs, promoElapsedMs, promoBootCount) = resolveCanonicalClockAndBoot()
        val election = activeBridge.electForegroundOwnerForService(
            nowWallClockMs = promoWallMs,
            elapsedRealtimeMs = promoElapsedMs,
            bootCount = promoBootCount,
            resumePausedChallenge = resumePausedChallenge,
            serviceInstanceToken = serviceInstanceToken,
            isServiceAlive = { !isServiceDestroyed.get() }
        )
        if (isServiceDestroyed.get()) {
            handleDestroyedServiceElectionResult(
                activeBridge = activeBridge,
                election = election,
                nowWallClockMs = promoWallMs,
                elapsedRealtimeMs = promoElapsedMs,
                bootCount = promoBootCount,
                fallbackAlarmId = endedAlarmId
            )
            return false
        }
        return when (election) {
            is com.sysadmindoc.alarmclock.domain.session.LifoForegroundElectionResult.ForegroundOwner -> {
                val applied = applyElectedForegroundOwnerLocked(
                    activeBridge = activeBridge,
                    electedSession = election.session,
                    ownerLease = election.ownerLease,
                    nowWallMs = promoWallMs
                )
                if (!applied) {
                    if (isServiceDestroyed.get()) return false
                    if (isForeground.compareAndSet(true, false)) {
                        stopForeground(STOP_FOREGROUND_REMOVE)
                    }
                    testOnStopSelfCalled?.invoke()
                    stopSelf()
                }
                applied
            }
            is com.sysadmindoc.alarmclock.domain.session.LifoForegroundElectionResult.BlockedByUnknownOrQuarantine -> {
                if (election.reason.contains("UNRESOLVED_COMPENSATION_")) {
                    val blockingSession = election.blockingSessionId?.let { activeBridge.getSessionById(it) }
                    val detail = election.reason.substringAfter("UNRESOLVED_COMPENSATION_")
                    recordIncidentAsync(
                        type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                        status = AlarmIncidentEvent.STATUS_FAILED,
                        reasonCode = "DESTROY_COMP_UNRESOLVED_$detail",
                        source = "AlarmService",
                        alarmId = blockingSession?.alarmId ?: endedAlarmId,
                        fireId = blockingSession?.fireId ?: "",
                        scheduledAt = blockingSession?.canonicalBaseTriggerMs ?: 0L
                    )
                } else {
                    recordIncident(
                        type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                        status = AlarmIncidentEvent.STATUS_FAILED,
                        reasonCode = "LIFO_PROMOTION_BLOCKED_UNKNOWN_OR_QUARANTINE",
                        source = "AlarmService",
                        alarmId = endedAlarmId
                    )
                }
                currentCanonicalSession = null
                currentCanonicalOwnerLease = null
                publishCanonicalEnvelope()
                currentAlarmId = -1
                currentScheduledAt = 0L
                currentFireId = ""
                currentAlarmDbGeneration = 0
                isCurrentStartSnoozeRefire = false
                lastForegroundFsiGen = null
                updateActiveAlarm(null)
                stopAlarmPlayback(null)
                if (isForeground.compareAndSet(true, false)) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                }
                testOnStopSelfCalled?.invoke()
                stopSelf()
                false
            }
            is com.sysadmindoc.alarmclock.domain.session.LifoForegroundElectionResult.NoForegroundOwner,
            is com.sysadmindoc.alarmclock.domain.session.LifoForegroundElectionResult.InactiveBridge -> {
                if (isForeground.compareAndSet(true, false)) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                }
                testOnStopSelfCalled?.invoke()
                stopSelf()
                false
            }
        }
    }

    private suspend fun handleDestroyedServiceElectionResult(
        activeBridge: AlarmSessionRuntimeBridge,
        election: com.sysadmindoc.alarmclock.domain.session.LifoForegroundElectionResult,
        nowWallClockMs: Long,
        elapsedRealtimeMs: Long,
        bootCount: Long,
        fallbackAlarmId: Long,
        fallbackFireId: String = "",
        fallbackScheduledAt: Long = 0L
    ) {
        when (election) {
            is com.sysadmindoc.alarmclock.domain.session.LifoForegroundElectionResult.ForegroundOwner -> {
                releaseDestroyedServiceLeaseAndCompensate(
                    activeBridge = activeBridge,
                    expectedLease = election.ownerLease,
                    nowWallClockMs = nowWallClockMs,
                    elapsedRealtimeMs = elapsedRealtimeMs,
                    bootCount = bootCount,
                    alarmId = election.session.alarmId,
                    fireId = election.session.fireId,
                    scheduledAt = election.session.canonicalBaseTriggerMs
                )
            }
            is com.sysadmindoc.alarmclock.domain.session.LifoForegroundElectionResult.BlockedByUnknownOrQuarantine -> {
                if (election.reason.contains("UNRESOLVED_COMPENSATION_")) {
                    withContext(NonCancellable) {
                        val blockingSession = election.blockingSessionId?.let { activeBridge.getSessionById(it) }
                        val detail = election.reason.substringAfter("UNRESOLVED_COMPENSATION_")
                        recordIncidentAsync(
                            type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                            status = AlarmIncidentEvent.STATUS_FAILED,
                            reasonCode = "DESTROY_COMP_UNRESOLVED_$detail",
                            source = "AlarmService",
                            alarmId = blockingSession?.alarmId ?: fallbackAlarmId,
                            fireId = blockingSession?.fireId ?: fallbackFireId,
                            scheduledAt = blockingSession?.canonicalBaseTriggerMs ?: fallbackScheduledAt
                        )
                    }
                }
            }
            else -> Unit
        }
    }

    private suspend fun releaseDestroyedServiceLeaseAndCompensate(
        activeBridge: AlarmSessionRuntimeBridge,
        expectedLease: com.sysadmindoc.alarmclock.domain.session.ForegroundOwnerLease,
        nowWallClockMs: Long,
        elapsedRealtimeMs: Long,
        bootCount: Long,
        alarmId: Long,
        fireId: String,
        scheduledAt: Long
    ) = withContext(NonCancellable) {
        val outcome = activeBridge.releaseOwnerLeaseAndPauseUnstartedForegroundOnDestroy(
            expectedLease = expectedLease,
            serviceInstanceToken = serviceInstanceToken,
            nowWallClockMs = nowWallClockMs,
            elapsedRealtimeMs = elapsedRealtimeMs,
            bootCount = bootCount
        )
        if (outcome is com.sysadmindoc.alarmclock.domain.session.AlarmSessionRuntimeBridge.DestroyCompensationOutcome.UnresolvedRunningSegment) {
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "DESTROY_COMP_UNRESOLVED_${outcome.reason}",
                source = "AlarmService",
                alarmId = alarmId,
                fireId = fireId,
                scheduledAt = scheduledAt
            )
        }
    }

    private suspend fun applyElectedForegroundOwnerLocked(
        activeBridge: AlarmSessionRuntimeBridge,
        electedSession: AlarmSessionEntity,
        ownerLease: com.sysadmindoc.alarmclock.domain.session.ForegroundOwnerLease,
        nowWallMs: Long
    ): Boolean {
        if (isServiceDestroyed.get()) {
            val (destroyWallMs, destroyElapsedMs, destroyBootCount) = resolveCanonicalClockAndBoot()
            releaseDestroyedServiceLeaseAndCompensate(
                activeBridge = activeBridge,
                expectedLease = ownerLease,
                nowWallClockMs = if (destroyWallMs > 0L) destroyWallMs else nowWallMs,
                elapsedRealtimeMs = destroyElapsedMs,
                bootCount = destroyBootCount,
                alarmId = electedSession.alarmId,
                fireId = electedSession.fireId,
                scheduledAt = electedSession.canonicalBaseTriggerMs
            )
            return false
        }
        val priorGen = currentGeneration()
        if (electedSession.sessionState != AlarmSessionState.FIRING.name) {
            if (isServiceDestroyed.get()) return false
            if (priorGen != null) {
                autoSilenceJob?.cancel()
                autoSilenceJob = null
                absoluteTimeoutJob?.cancel()
                absoluteTimeoutJob = null
                backupSoundJob?.cancel()
                backupSoundJob = null
                flashlightJob?.cancel()
                flashlightJob = null
                volumeJob?.cancel()
                volumeJob = null
                stopAlarmPlayback(priorGen)
                updateActiveAlarm(null, targetGen = priorGen)
            }
            currentCanonicalSession = null
            currentCanonicalOwnerLease = null
            publishCanonicalEnvelope()
            currentAlarmId = -1
            currentScheduledAt = 0L
            currentFireId = ""
            currentAlarmDbGeneration = 0
            isCurrentStartSnoozeRefire = false
            lastForegroundFsiGen = null
            return false
        }
        val alarm = repository.getById(electedSession.alarmId)?.sanitized()
        if (isServiceDestroyed.get()) {
            val (destroyWallMs, destroyElapsedMs, destroyBootCount) = resolveCanonicalClockAndBoot()
            releaseDestroyedServiceLeaseAndCompensate(
                activeBridge = activeBridge,
                expectedLease = ownerLease,
                nowWallClockMs = if (destroyWallMs > 0L) destroyWallMs else nowWallMs,
                elapsedRealtimeMs = destroyElapsedMs,
                bootCount = destroyBootCount,
                alarmId = electedSession.alarmId,
                fireId = electedSession.fireId,
                scheduledAt = electedSession.canonicalBaseTriggerMs
            )
            return false
        }
        if (alarm == null) {
            recordIncident(
                type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "PROMOTED_ALARM_ROW_MISSING",
                source = "AlarmService",
                alarmId = electedSession.alarmId,
                fireId = electedSession.fireId,
                scheduledAt = electedSession.canonicalBaseTriggerMs
            )
            return false
        }
        val settings = preferencesManager.getCurrentSettings()
        if (isServiceDestroyed.get()) {
            val (destroyWallMs, destroyElapsedMs, destroyBootCount) = resolveCanonicalClockAndBoot()
            releaseDestroyedServiceLeaseAndCompensate(
                activeBridge = activeBridge,
                expectedLease = ownerLease,
                nowWallClockMs = if (destroyWallMs > 0L) destroyWallMs else nowWallMs,
                elapsedRealtimeMs = destroyElapsedMs,
                bootCount = destroyBootCount,
                alarmId = electedSession.alarmId,
                fireId = electedSession.fireId,
                scheduledAt = electedSession.canonicalBaseTriggerMs
            )
            return false
        }
        val promotedScheduledAt = resolveActiveOccurrenceScheduledAt(electedSession)
        val promotedGen = AlarmGeneration(
            electedSession.alarmId,
            promotedScheduledAt,
            electedSession.fireId
        )
        if (!activeBridge.verifyCanonicalForegroundOwnerStillCurrent(electedSession.sessionId, ownerLease)) {
            recordIncident(
                type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "EFFECT_ABORTED_OWNER_CHANGED_BEFORE_EFFECT",
                source = "AlarmService",
                alarmId = promotedGen.alarmId,
                fireId = promotedGen.fireId,
                scheduledAt = promotedGen.scheduledAt
            )
            return false
        }
        if (isServiceDestroyed.get()) {
            val (destroyWallMs, destroyElapsedMs, destroyBootCount) = resolveCanonicalClockAndBoot()
            releaseDestroyedServiceLeaseAndCompensate(
                activeBridge = activeBridge,
                expectedLease = ownerLease,
                nowWallClockMs = if (destroyWallMs > 0L) destroyWallMs else nowWallMs,
                elapsedRealtimeMs = destroyElapsedMs,
                bootCount = destroyBootCount,
                alarmId = electedSession.alarmId,
                fireId = electedSession.fireId,
                scheduledAt = electedSession.canonicalBaseTriggerMs
            )
            return false
        }
        if (priorGen != null && !priorGen.matches(promotedGen)) {
            autoSilenceJob?.cancel()
            autoSilenceJob = null
            absoluteTimeoutJob?.cancel()
            absoluteTimeoutJob = null
            backupSoundJob?.cancel()
            backupSoundJob = null
            flashlightJob?.cancel()
            flashlightJob = null
            volumeJob?.cancel()
            volumeJob = null
            stopAlarmPlayback(priorGen)
        }
        if (currentCanonicalOwnerLease == ownerLease &&
            priorGen != null &&
            priorGen.matches(promotedGen) &&
            activeAlarm.get()?.let { it.matches(promotedGen) && it.state == "FIRING" } == true
        ) {
            currentCanonicalSession = electedSession
            publishCanonicalEnvelope()
            return true
        }

        val priorCanonical = currentCanonicalSession
        currentCanonicalSession = electedSession
        currentCanonicalOwnerLease = ownerLease
        if (priorCanonical != null) {
            SnoozeCountdownReceiver.cancelAwait(this, targetSessionId = priorCanonical.sessionId, targetSessionVersion = priorCanonical.sessionVersion)
        } else {
            SnoozeCountdownReceiver.cancel(this)
        }
        currentAlarmId = promotedGen.alarmId
        currentScheduledAt = promotedGen.scheduledAt
        currentFireId = promotedGen.fireId
        currentAlarmDbGeneration = if (alarm.isQuickAlarm) 0 else alarm.generation
        isCurrentStartSnoozeRefire = electedSession.snoozeCount > 0
        alarmFiredAt = nowWallMs
        currentSnoozeCount = electedSession.snoozeCount
        currentWakeConfirmRefireCount = 0
        currentClaimNonce = null
        currentUnlockedClaimNonce = null
        currentAlarmVolume = alarm.volume
        backupSoundEscalated = false
        clearUiSuppressionForNewStart(promotedGen)

        activateAlarmMediaSession("LIFO_PROMOTE")
        startForegroundWithPlaceholder(promotedGen, alarmFiredAt)
        updateActiveAlarm(
            ActiveAlarmSnapshot(
                alarmId = promotedGen.alarmId,
                scheduledAt = promotedGen.scheduledAt,
                fireId = promotedGen.fireId,
                firedAt = alarmFiredAt,
                state = "FIRING"
            ),
            targetGen = promotedGen
        )
        deliverFiringSideEffects(
            alarm = alarm,
            startGen = promotedGen,
            settings = settings,
            activeBridge = activeBridge,
            expectedOwnerLease = ownerLease
        )
        return true
    }

    private suspend fun handleActiveBridgeSnoozeCommand(
        activeBridge: AlarmSessionRuntimeBridge,
        startId: Int,
        incomingGen: AlarmGeneration,
        intentFiredAt: Long,
        customMinutes: Int?,
        snoozeAtMillis: Long?,
        incomingEnvelope: AlarmFireDismissContract.CanonicalEnvelope? = null,
        actionRequestId: String = "",
        submittedVersion: Long = 0L
    ) {
        if (incomingEnvelope != null && !incomingEnvelope.hasOperationalLease) {
            Log.w(TAG, "Rejecting invalid/partial active ACTION_SNOOZE envelope for $incomingGen")
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "STALE_SNOOZE_CANONICAL_ENVELOPE",
                source = "AlarmService",
                alarmId = incomingGen.alarmId,
                fireId = incomingGen.fireId,
                scheduledAt = incomingGen.scheduledAt
            )
            canonicalUiActionEvents.tryEmit(
                CanonicalUiActionEvent.Rejected(
                    incomingGen.alarmId,
                    incomingEnvelope.sessionId,
                    "STALE_SNOOZE_CANONICAL_ENVELOPE",
                    actionRequestId,
                    submittedVersion,
                    action = ACTION_SNOOZE
                )
            )
            cleanupRejectedActiveStart(startId)
            return
        }
        val currentGen = currentGeneration()
        val cachedSession = currentCanonicalSession
        if (incomingEnvelope != null && cachedSession != null && !incomingEnvelope.matches(cachedSession)) {
            Log.w(TAG, "Rejecting stale active ACTION_SNOOZE envelope for $incomingGen")
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "STALE_SNOOZE_CANONICAL_ENVELOPE",
                source = "AlarmService",
                alarmId = incomingGen.alarmId,
                fireId = incomingGen.fireId,
                scheduledAt = incomingGen.scheduledAt
            )
            canonicalUiActionEvents.tryEmit(
                CanonicalUiActionEvent.Rejected(
                    incomingGen.alarmId,
                    incomingEnvelope.sessionId,
                    "STALE_SNOOZE_CANONICAL_ENVELOPE",
                    actionRequestId,
                    submittedVersion,
                    action = ACTION_SNOOZE
                )
            )
            return
        }
        val envelopeMatchesCurrentCanonical = incomingEnvelope != null &&
            cachedSession != null &&
            incomingEnvelope.matches(cachedSession) &&
            incomingGen.alarmId == cachedSession.alarmId
        if (currentGen != null && !currentGen.matches(incomingGen) && !envelopeMatchesCurrentCanonical) {
            Log.w(TAG, "Rejecting stale active ACTION_SNOOZE for $incomingGen")
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "STALE_SNOOZE_GENERATION_MISMATCH",
                source = "AlarmService",
                alarmId = incomingGen.alarmId,
                fireId = incomingGen.fireId,
                scheduledAt = incomingGen.scheduledAt
            )
            canonicalUiActionEvents.tryEmit(
                CanonicalUiActionEvent.Rejected(
                    incomingGen.alarmId,
                    incomingEnvelope?.sessionId,
                    "STALE_SNOOZE_GENERATION_MISMATCH",
                    actionRequestId,
                    submittedVersion,
                    action = ACTION_SNOOZE
                )
            )
            return
        }

        val targetSession = resolveCanonicalTargetSession(
            activeBridge = activeBridge,
            incomingGen = incomingGen,
            incomingEnvelope = incomingEnvelope
        )
        if (targetSession == null) {
            val isSnoozed = activeBridge.getActiveSessionsForAlarm(incomingGen.alarmId).any {
                it.alarmId == incomingGen.alarmId &&
                    it.sessionState == AlarmSessionState.SNOOZED.name &&
                    (it.fireId == incomingGen.fireId ||
                        it.canonicalBaseTriggerMs == incomingGen.scheduledAt ||
                        (incomingEnvelope != null && incomingEnvelope.sessionId == it.sessionId))
            } || isUiSuppressedAsSnoozed(incomingGen)
            if (isSnoozed) {
                markActionUiClosing(incomingGen, "SNOOZED")
                recordIncidentAsync(
                    type = AlarmIncidentEvent.TYPE_USER_ACTION,
                    status = AlarmIncidentEvent.STATUS_SKIPPED,
                    reasonCode = "SNOOZE_REJECTED_ALREADY_SNOOZED",
                    source = "AlarmService",
                    alarmId = incomingGen.alarmId,
                    fireId = incomingGen.fireId,
                    scheduledAt = incomingGen.scheduledAt
                )
                canonicalUiActionEvents.tryEmit(
                    CanonicalUiActionEvent.Rejected(
                        incomingGen.alarmId,
                        incomingEnvelope?.sessionId,
                        "SNOOZE_REJECTED_ALREADY_SNOOZED",
                        actionRequestId,
                        submittedVersion
                    )
                )
                cleanupRejectedActiveStart(startId)
                return
            }
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "RESTART_SNOOZE_REJECTED_NO_ACTIVE_EVIDENCE",
                source = "AlarmService",
                alarmId = incomingGen.alarmId,
                fireId = incomingGen.fireId,
                scheduledAt = incomingGen.scheduledAt
            )
            canonicalUiActionEvents.tryEmit(
                CanonicalUiActionEvent.Rejected(
                    incomingGen.alarmId,
                    incomingEnvelope?.sessionId,
                    "RESTART_SNOOZE_REJECTED_NO_ACTIVE_EVIDENCE",
                    actionRequestId,
                    submittedVersion,
                    action = ACTION_SNOOZE
                )
            )
            cleanupRejectedActiveStart(startId)
            return
        }
        if (incomingEnvelope != null && !incomingEnvelope.matches(targetSession)) {
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_USER_ACTION,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "STALE_SNOOZE_CANONICAL_ENVELOPE",
                source = "AlarmService",
                alarmId = incomingGen.alarmId,
                fireId = incomingGen.fireId,
                scheduledAt = incomingGen.scheduledAt
            )
            canonicalUiActionEvents.tryEmit(
                CanonicalUiActionEvent.Rejected(
                    incomingGen.alarmId,
                    incomingEnvelope.sessionId,
                    "STALE_SNOOZE_CANONICAL_ENVELOPE",
                    actionRequestId,
                    submittedVersion,
                    action = ACTION_SNOOZE
                )
            )
            cleanupRejectedActiveStart(startId)
            return
        }

        val alarm = repository.getById(incomingGen.alarmId)?.sanitized()
        if (alarm == null) {
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_USER_ACTION,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "SNOOZE_ALARM_ROW_MISSING",
                source = "AlarmService",
                alarmId = incomingGen.alarmId,
                fireId = incomingGen.fireId,
                scheduledAt = incomingGen.scheduledAt
            )
            canonicalUiActionEvents.tryEmit(
                CanonicalUiActionEvent.Rejected(
                    incomingGen.alarmId,
                    incomingEnvelope?.sessionId ?: targetSession.sessionId,
                    "SNOOZE_ALARM_ROW_MISSING",
                    actionRequestId,
                    submittedVersion,
                    action = ACTION_SNOOZE
                )
            )
            cleanupRejectedActiveStart(startId)
            return
        }

        val (nowWallMs, elapsedMs, bootCount) = resolveCanonicalClockAndBoot()
        if (nowWallMs <= 0L || elapsedMs < 0L || bootCount <= 0L) {
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_USER_ACTION,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "CANONICAL_CLOCK_OR_BOOT_INVALID",
                source = "AlarmService",
                alarmId = alarm.id,
                fireId = incomingGen.fireId,
                scheduledAt = incomingGen.scheduledAt
            )
            canonicalUiActionEvents.tryEmit(
                CanonicalUiActionEvent.Rejected(
                    alarm.id,
                    incomingEnvelope?.sessionId ?: targetSession.sessionId,
                    "CANONICAL_CLOCK_OR_BOOT_INVALID",
                    actionRequestId,
                    submittedVersion,
                    action = ACTION_SNOOZE
                )
            )
            cleanupRejectedActiveStart(startId)
            return
        }

        val candidateLease = currentCanonicalOwnerLease ?: activeBridge.currentOwnerLeaseOrNull()
        if (incomingEnvelope != null) {
            val observedWatermark = activeBridge.observedSequenceWatermark()
            if (candidateLease == null || !incomingEnvelope.matchesOwnerAuthorization(candidateLease, observedWatermark)) {
                recordIncidentAsync(
                    type = AlarmIncidentEvent.TYPE_USER_ACTION,
                    status = AlarmIncidentEvent.STATUS_FAILED,
                    reasonCode = "STALE_SNOOZE_CANONICAL_ENVELOPE",
                    source = "AlarmService",
                    alarmId = alarm.id,
                    fireId = incomingGen.fireId,
                    scheduledAt = incomingGen.scheduledAt
                )
                canonicalUiActionEvents.tryEmit(
                    CanonicalUiActionEvent.Rejected(
                        alarm.id,
                        incomingEnvelope.sessionId,
                        "STALE_SNOOZE_CANONICAL_ENVELOPE",
                        actionRequestId,
                        submittedVersion,
                        action = ACTION_SNOOZE
                    )
                )
                cleanupRejectedActiveStart(startId)
                return
            }
            if (currentCanonicalOwnerLease == null) {
                currentCanonicalOwnerLease = candidateLease
            }
        }

        val canonicalSnoozeRefused = alarm.isQuickAlarm ||
            alarm.maxSnoozeCount < 0 ||
            (SnoozeCapPolicy.isCapped(alarm) && targetSession.snoozeCount >= alarm.maxSnoozeCount)
        if (canonicalSnoozeRefused) {
            recordIncident(
                type = AlarmIncidentEvent.TYPE_USER_ACTION,
                status = AlarmIncidentEvent.STATUS_SKIPPED,
                reasonCode = "SNOOZE_CAP_REACHED",
                source = "AlarmService",
                alarmId = alarm.id,
                fireId = incomingGen.fireId,
                scheduledAt = incomingGen.scheduledAt
            )
            canonicalUiActionEvents.tryEmit(
                CanonicalUiActionEvent.Rejected(
                    alarm.id,
                    incomingEnvelope?.sessionId ?: targetSession.sessionId,
                    "SNOOZE_CAP_REACHED",
                    actionRequestId,
                    submittedVersion,
                    action = ACTION_SNOOZE
                )
            )
            if (currentGeneration()?.matches(incomingGen) == true) {
                refreshFiringNotification(alarm)
            }
            return
        }

        val effectiveFiredAt = if (intentFiredAt > 0L) {
            intentFiredAt
        } else {
            targetSession.createdAtEpochMs
        }

        android.util.Log.i("ACX_S0_DIAG", "S0_SNOOZE_PRE_ELECTION: cachedOwnerEpoch=${currentCanonicalOwnerLease?.ownerEpoch} cachedSessionId=${currentCanonicalOwnerLease?.sessionId} cachedVersion=${currentCanonicalOwnerLease?.sessionVersion} targetSessionId=${targetSession.sessionId} targetVersion=${targetSession.sessionVersion}")

        val preElection = activeBridge.electForegroundOwnerForService(
            nowWallClockMs = nowWallMs,
            elapsedRealtimeMs = elapsedMs,
            bootCount = bootCount,
            serviceInstanceToken = serviceInstanceToken,
            isServiceAlive = { !isServiceDestroyed.get() }
        )
        if (isServiceDestroyed.get()) {
            handleDestroyedServiceElectionResult(
                activeBridge = activeBridge,
                election = preElection,
                nowWallClockMs = nowWallMs,
                elapsedRealtimeMs = elapsedMs,
                bootCount = bootCount,
                fallbackAlarmId = targetSession.alarmId,
                fallbackFireId = targetSession.fireId,
                fallbackScheduledAt = targetSession.canonicalBaseTriggerMs
            )
            return
        }

        val electionTypeName = preElection::class.java.simpleName
        if (preElection is com.sysadmindoc.alarmclock.domain.session.LifoForegroundElectionResult.ForegroundOwner) {
            android.util.Log.i("ACX_S0_DIAG", "S0_SNOOZE_ELECTION_RESULT: result=$electionTypeName electedSessionId=${preElection.session.sessionId} electedVersion=${preElection.session.sessionVersion} electedOwnerEpoch=${preElection.ownerLease.ownerEpoch} isRingingEligible=${preElection.isRingingEligible}")
        } else {
            android.util.Log.i("ACX_S0_DIAG", "S0_SNOOZE_ELECTION_RESULT: result=$electionTypeName")
        }

        if (preElection !is com.sysadmindoc.alarmclock.domain.session.LifoForegroundElectionResult.ForegroundOwner) {
            android.util.Log.i("ACX_S0_DIAG", "EXACT_REJECTION: R1_NOT_FOREGROUND_OWNER (result=$electionTypeName)")
        } else if (preElection.session.sessionId != targetSession.sessionId) {
            android.util.Log.i("ACX_S0_DIAG", "EXACT_REJECTION: R2_TARGET_SESSION_MISMATCH (target=${targetSession.sessionId}, elected=${preElection.session.sessionId})")
        } else if (!preElection.isRingingEligible) {
            android.util.Log.i("ACX_S0_DIAG", "EXACT_REJECTION: R3_NOT_RINGING_ELIGIBLE (sessionState=${preElection.session.sessionState})")
        }

        if (preElection !is com.sysadmindoc.alarmclock.domain.session.LifoForegroundElectionResult.ForegroundOwner ||
            preElection.session.sessionId != targetSession.sessionId ||
            !preElection.isRingingEligible
        ) {
            recordIncident(
                type = AlarmIncidentEvent.TYPE_USER_ACTION,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "SNOOZE_CANONICAL_CAS_FAILED",
                source = "AlarmService",
                alarmId = alarm.id,
                fireId = incomingGen.fireId,
                scheduledAt = incomingGen.scheduledAt
            )
            canonicalUiActionEvents.tryEmit(
                CanonicalUiActionEvent.Rejected(
                    alarm.id,
                    incomingEnvelope?.sessionId ?: targetSession.sessionId,
                    "SNOOZE_CANONICAL_CAS_FAILED",
                    actionRequestId,
                    submittedVersion,
                    action = ACTION_SNOOZE
                )
            )
            if (currentGeneration() == null) {
                cleanupRejectedActiveStart(startId)
            }
            return
        }
        val existingLease = currentCanonicalOwnerLease
        if (existingLease != null && existingLease != preElection.ownerLease) {
            android.util.Log.i("ACX_S0_DIAG", "EXACT_REJECTION: R4_EXISTING_LEASE_MISMATCH (existingEpoch=${existingLease.ownerEpoch}, electedEpoch=${preElection.ownerLease.ownerEpoch}, existingSession=${existingLease.sessionId}, electedSession=${preElection.ownerLease.sessionId}, existingVer=${existingLease.sessionVersion}, electedVer=${preElection.ownerLease.sessionVersion}, existingWatermark=${existingLease.observedSequenceWatermark}, electedWatermark=${preElection.ownerLease.observedSequenceWatermark})")
            recordIncident(
                type = AlarmIncidentEvent.TYPE_USER_ACTION,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "SNOOZE_CANONICAL_CAS_FAILED",
                source = "AlarmService",
                alarmId = alarm.id,
                fireId = incomingGen.fireId,
                scheduledAt = incomingGen.scheduledAt
            )
            canonicalUiActionEvents.tryEmit(
                CanonicalUiActionEvent.Rejected(
                    alarm.id,
                    incomingEnvelope?.sessionId ?: targetSession.sessionId,
                    "SNOOZE_CANONICAL_CAS_FAILED",
                    actionRequestId,
                    submittedVersion,
                    action = ACTION_SNOOZE
                )
            )
            cleanupRejectedActiveStart(startId)
            return
        }
        if (existingLease == null) {
            currentCanonicalOwnerLease = preElection.ownerLease
        }
        if (incomingEnvelope != null) {
            val observedWatermark = activeBridge.observedSequenceWatermark()
            if (!incomingEnvelope.matchesOwnerAuthorization(currentCanonicalOwnerLease, observedWatermark)) {
                recordIncidentAsync(
                    type = AlarmIncidentEvent.TYPE_USER_ACTION,
                    status = AlarmIncidentEvent.STATUS_FAILED,
                    reasonCode = "STALE_SNOOZE_CANONICAL_ENVELOPE",
                    source = "AlarmService",
                    alarmId = alarm.id,
                    fireId = incomingGen.fireId,
                    scheduledAt = incomingGen.scheduledAt
                )
                canonicalUiActionEvents.tryEmit(
                    CanonicalUiActionEvent.Rejected(
                        alarm.id,
                        incomingEnvelope.sessionId,
                        "STALE_SNOOZE_CANONICAL_ENVELOPE",
                        actionRequestId,
                        submittedVersion,
                        action = ACTION_SNOOZE
                    )
                )
                cleanupRejectedActiveStart(startId)
                return
            }
        }

        val exactCap = alarmScheduler.canScheduleExactAlarms()
        android.util.Log.i("ACX_S0_DIAG", "D1_EXACT_CAPABILITY: available=$exactCap")
        if (!exactCap) {
            android.util.Log.i("ACX_S0_DIAG", "EXACT_REJECTION: EXACT_ALARM_CAPABILITY_UNAVAILABLE")
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_USER_ACTION,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "SNOOZE_REGISTRATION_FAILED",
                source = "AlarmService",
                alarmId = alarm.id,
                fireId = incomingGen.fireId,
                scheduledAt = incomingGen.scheduledAt
            )
            canonicalUiActionEvents.tryEmit(
                CanonicalUiActionEvent.Rejected(
                    alarm.id,
                    incomingEnvelope?.sessionId ?: targetSession.sessionId,
                    "SNOOZE_REGISTRATION_FAILED",
                    actionRequestId,
                    submittedVersion,
                    action = ACTION_SNOOZE
                )
            )
            if (currentGeneration()?.matches(incomingGen) == true) {
                refreshFiringNotification(alarm)
            }
            cleanupRejectedActiveStart(startId)
            return
        }

        val authority = activeBridge.activeAuthorityIfEnabled()
        android.util.Log.i("ACX_S0_DIAG", "D2_ACTIVE_AUTHORITY: available=${authority != null}")
        if (authority == null) {
            cleanupRejectedActiveStart(startId)
            return
        }

        val baseSnoozeMinutes = if (alarm.snoozeDurationMinutes > 0) {
            alarm.snoozeDurationMinutes
        } else {
            preferencesManager.getCurrentSettings().defaultSnoozeDuration
        }.coerceAtLeast(1)
        val effectiveSnooze = if (alarm.progressiveSnooze && customMinutes == null && snoozeAtMillis == null) {
            com.sysadmindoc.alarmclock.domain.session.PureSessionTransitionEvaluator
                .calculateCanonicalSnoozeDurationMinutes(
                    baseDurationMinutes = baseSnoozeMinutes,
                    priorSnoozeCount = targetSession.snoozeCount,
                    progressiveEnabled = true
                )
        } else {
            customMinutes
        }
        val snoozeStartedAt = nowWallMs
        val defaultSnoozeEndAt = snoozeStartedAt +
            (effectiveSnooze ?: baseSnoozeMinutes).coerceAtLeast(1) * 60_000L
        val snoozeEndAt = (snoozeAtMillis?.takeIf { it > snoozeStartedAt } ?: defaultSnoozeEndAt)
            .coerceAtLeast(snoozeStartedAt + 1_000L)
        val snoozeIssueToken = java.util.UUID.randomUUID().toString()

        android.util.Log.i("ACX_S0_DIAG", "D3_OS_ARM_ATTEMPT: alarmId=${alarm.id} snoozeEndAt=$snoozeEndAt")

        val armOutcome = try {
            alarmScheduler.scheduleCanonicalSnoozeTokenized(
                bridgeAuthority = authority,
                request = CanonicalSnoozeScheduleRequest(
                    sessionId = targetSession.sessionId,
                    sessionAdmissionKey = targetSession.admissionKey,
                    alarmId = alarm.id,
                    snoozeAtMillis = snoozeEndAt,
                    snoozeIssueToken = snoozeIssueToken,
                    originalFireId = targetSession.fireId,
                    originalScheduledAt = targetSession.canonicalBaseTriggerMs,
                    expectedAlarmGeneration = targetSession.generation,
                    expectedSessionRevision = targetSession.revision,
                    nowMs = nowWallMs
                )
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            CanonicalSnoozeArmOutcome.OsRegistrationFailed(
                alarmId = alarm.id,
                snoozeIssueToken = snoozeIssueToken,
                cause = e
            )
        }

        val outcomeReason = when (armOutcome) {
            is CanonicalSnoozeArmOutcome.WitnessRejected -> armOutcome.reason
            is CanonicalSnoozeArmOutcome.PermissionBlocked -> armOutcome.reason
            is CanonicalSnoozeArmOutcome.OsRegistrationFailed -> armOutcome.cause?.toString() ?: "UNKNOWN_OS_EXCEPTION"
            is CanonicalSnoozeArmOutcome.CompensationUncertain -> armOutcome.cause?.toString() ?: "UNKNOWN_COMPENSATION_EXCEPTION"
            else -> "NONE"
        }
        android.util.Log.i("ACX_S0_DIAG", "D3_OS_ARM_RESULT: result=${armOutcome::class.java.simpleName} snoozeAtMillis=${(armOutcome as? CanonicalSnoozeArmOutcome.Armed)?.snoozeAtMillis} reason=$outcomeReason")
        if (armOutcome is CanonicalSnoozeArmOutcome.WitnessRejected) {
            android.util.Log.i("ACX_S0_DIAG", "D3_WITNESS_REJECTED: reason=${armOutcome.reason}")
        }

        if (armOutcome !is CanonicalSnoozeArmOutcome.Armed) {
            val failReason = if (armOutcome is CanonicalSnoozeArmOutcome.CompensationUncertain) {
                "SNOOZE_COMPENSATION_UNCERTAIN"
            } else {
                "SNOOZE_REGISTRATION_FAILED"
            }
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_USER_ACTION,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = failReason,
                source = "AlarmService",
                alarmId = alarm.id,
                fireId = incomingGen.fireId,
                scheduledAt = incomingGen.scheduledAt
            )
            canonicalUiActionEvents.tryEmit(
                CanonicalUiActionEvent.Rejected(
                    alarm.id,
                    incomingEnvelope?.sessionId ?: targetSession.sessionId,
                    failReason,
                    actionRequestId,
                    submittedVersion,
                    action = ACTION_SNOOZE
                )
            )
            if (currentGeneration()?.matches(incomingGen) == true) {
                refreshFiringNotification(alarm)
            }
            return
        }

        testBeforeBridgeSnoozeHook?.invoke()
        testOnBridgeBoundaryChecked?.invoke(BridgeAction.SNOOZE, true)

        android.util.Log.i("ACX_S0_DIAG", "D4_BRIDGE_REQUEST: sessionId=${targetSession.sessionId} version=${targetSession.sessionVersion} state=${targetSession.sessionState} leasePresent=${currentCanonicalOwnerLease != null} leaseEpoch=${currentCanonicalOwnerLease?.ownerEpoch}")

        val snoozeBridgeOutcome = activeBridge.onSnooze(
            BridgeSnoozeRequest(
                sessionId = targetSession.sessionId,
                expectedVersion = targetSession.sessionVersion,
                expectedState = targetSession.sessionState,
                expectedAdmissionKey = targetSession.admissionKey,
                expectedGeneration = targetSession.generation,
                expectedRevision = targetSession.revision,
                nowWallClockMs = nowWallMs,
                elapsedRealtimeMs = elapsedMs,
                bootCount = bootCount,
                customMinutes = effectiveSnooze,
                targetRefireEpochMs = armOutcome.snoozeAtMillis,
                osRegistrationProof = OsSnoozeRegistrationProof.Proven(
                    armedTriggerEpochMs = armOutcome.snoozeAtMillis,
                    snoozeIssueToken = armOutcome.snoozeIssueToken
                ),
                expectedOwnerLease = currentCanonicalOwnerLease
            )
        )

        android.util.Log.i("ACX_S0_DIAG", "D5_BRIDGE_OUTCOME: result=${snoozeBridgeOutcome::class.java.simpleName} detail=$snoozeBridgeOutcome")

        if (snoozeBridgeOutcome !is SessionBridgeOutcome.CanonicalResult ||
            snoozeBridgeOutcome.outcome !is SessionTransitionOutcome.Success
        ) {
            android.util.Log.i("ACX_S0_DIAG", "D6_COMPENSATION_START: canceling snooze token ${armOutcome.snoozeIssueToken}")
            val cancelOutcome = alarmScheduler.cancelCanonicalSnoozeTokenized(
                bridgeAuthority = authority,
                alarmId = alarm.id,
                snoozeIssueToken = armOutcome.snoozeIssueToken,
                expectedAlarmGeneration = targetSession.generation,
                expectedSessionRevision = targetSession.revision,
                expectedScheduledAt = armOutcome.snoozeAtMillis
            )
            android.util.Log.i("ACX_S0_DIAG", "D6_COMPENSATION_RESULT: result=${cancelOutcome::class.java.simpleName}")
            val failReason = if (cancelOutcome is CanonicalSnoozeCancelOutcome.OsCancelUncertain) {
                "SNOOZE_COMPENSATION_UNCERTAIN"
            } else {
                "SNOOZE_CANONICAL_CAS_FAILED"
            }
            recordIncident(
                type = AlarmIncidentEvent.TYPE_USER_ACTION,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = failReason,
                source = "AlarmService",
                alarmId = alarm.id,
                fireId = incomingGen.fireId,
                scheduledAt = incomingGen.scheduledAt
            )
            canonicalUiActionEvents.tryEmit(
                CanonicalUiActionEvent.Rejected(
                    alarm.id,
                    incomingEnvelope?.sessionId ?: targetSession.sessionId,
                    failReason,
                    actionRequestId,
                    submittedVersion,
                    action = ACTION_SNOOZE
                )
            )
            if (currentGeneration()?.matches(incomingGen) == true) {
                refreshFiringNotification(alarm)
            } else if (currentGeneration() == null) {
                currentCanonicalOwnerLease = null
                publishCanonicalEnvelope()
                cleanupRejectedActiveStart(startId)
            }
            return
        }

        val committedSession = snoozeBridgeOutcome.outcome.session
        if (currentGeneration() == null) {
            currentAlarmId = incomingGen.alarmId
            currentScheduledAt = incomingGen.scheduledAt
            currentFireId = incomingGen.fireId
        }
        alarmFiredAt = effectiveFiredAt

        val snoozeSnapshot = ActiveAlarmSnapshot(
            alarmId = alarm.id,
            scheduledAt = incomingGen.scheduledAt,
            fireId = incomingGen.fireId,
            firedAt = alarmFiredAt,
            state = "SNOOZED",
            refireAt = armOutcome.snoozeAtMillis
        )
        val snoozeAck = CompletableDeferred<PreferencesManager.ActiveAlarmUpdateResult>()
        val enqueued = updateActiveAlarm(snoozeSnapshot, targetGen = incomingGen, ack = snoozeAck)
        val snoozeResult = if (enqueued) {
            try {
                withTimeout(3000L) { snoozeAck.await() }
            } catch (_: TimeoutCancellationException) {
                PreferencesManager.ActiveAlarmUpdateResult.FAILED_COMMIT
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                PreferencesManager.ActiveAlarmUpdateResult.FAILED_COMMIT
            }
        } else {
            PreferencesManager.ActiveAlarmUpdateResult.FAILED_COMMIT
        }
        if (snoozeResult == PreferencesManager.ActiveAlarmUpdateResult.FAILED_COMMIT) {
            retrySnoozeActiveState(incomingGen, snoozeSnapshot)
        }

        activeAlarm.set(snoozeSnapshot)
        markActionUiClosing(incomingGen, "SNOOZED")
        clearFallbackPosted(incomingGen)
        performOwnerGuardedTeardown(incomingGen)

        cancelGuardianWork(incomingGen.alarmId, incomingGen.scheduledAt)
        val refireAtSnooze = currentWakeConfirmRefireCount
        currentWakeConfirmRefireCount = 0
        if (incomingGen.alarmId > 0L && incomingGen.scheduledAt > 0L) {
            if (resolveRouteAuthority().isOwnerRouteActive()) {
                val ownerWakeWorkName = findOwnerOrigin(
                    incomingGen.alarmId,
                    incomingGen.scheduledAt,
                    incomingGen.fireId
                )?.forWorkType(SupportingWorkType.WAKE_CONFIRM)?.ownerUniqueName()
                    ?: withContext(Dispatchers.IO) {
                        WakeConfirmOccurrenceStore.findRecord(
                            this@AlarmService,
                            incomingGen.alarmId,
                            incomingGen.scheduledAt
                        )?.ownerWorkName
                    }
                if (!ownerWakeWorkName.isNullOrBlank()) {
                    WorkManager.getInstance(applicationContext).cancelUniqueWork(ownerWakeWorkName)
                }
            } else {
                WorkManager.getInstance(applicationContext).cancelUniqueWork(
                    OwnerWorkIdentity.occurrenceUniqueName(
                        incomingGen.alarmId,
                        incomingGen.scheduledAt,
                        SupportingWorkType.WAKE_CONFIRM
                    )
                )
            }
            withContext(Dispatchers.IO) {
                WakeConfirmOccurrenceStore.cancelOccurrence(
                    this@AlarmService,
                    incomingGen.alarmId,
                    incomingGen.scheduledAt
                )
            }
            AlarmScheduler.cancelLegacyWakeCheckRefireExactAlarmsForOccurrence(
                context = applicationContext,
                alarmId = incomingGen.alarmId,
                scheduledAt = incomingGen.scheduledAt,
                fireId = incomingGen.fireId
            )
        }
        val activeNonce = currentActiveNonce
        val unlockedNonce = currentUnlockedClaimNonce
        retireTerminalClaimOnAction(
            key = OutputOccurrenceKey(alarm.id, incomingGen.scheduledAt, refireAtSnooze),
            outcome = LegacyTerminalOutcome.CONSUMED_SNOOZED,
            activeNonce = activeNonce,
            unlockedNonce = unlockedNonce,
            wakeConfirm = null,
            canonicalSessionWitness = committedSession,
            priorTargetRefireEpochMs = targetSession.refireEpochMs
        )
        currentActiveNonce = null
        currentClaimNonce = null
        currentUnlockedClaimNonce = null

        val effectiveSnoozeSessionVersion = withContext(NonCancellable) {
            activeBridge.getSessionById(committedSession.sessionId)?.sessionVersion
        } ?: committedSession.sessionVersion
        currentSnoozeCount = committedSession.snoozeCount
        persistSnoozeCount(alarm.id, currentSnoozeCount)
        SnoozeCountdownReceiver.scheduleAwait(
            context = this@AlarmService,
            startAtMillis = snoozeStartedAt,
            endAtMillis = armOutcome.snoozeAtMillis,
            sessionId = committedSession.sessionId,
            sessionVersion = effectiveSnoozeSessionVersion,
            isCanonical = true
        )
        recordEventAsync(
            alarm = alarm,
            scheduledAt = committedSession.canonicalBaseTriggerMs,
            firedAt = alarmFiredAt,
            action = AlarmEvent.ACTION_SNOOZED,
            snoozeCount = currentSnoozeCount
        )
        recordIncidentAsync(
            type = AlarmIncidentEvent.TYPE_USER_ACTION,
            status = AlarmIncidentEvent.STATUS_SUCCEEDED,
            reasonCode = "SNOOZED",
            source = "AlarmService",
            alarmId = alarm.id,
            fireId = incomingGen.fireId,
            scheduledAt = incomingGen.scheduledAt
        )
        webhookService.fireAsync(
            event = WebhookEvent.AlarmSnoozed,
            alarmId = alarm.id,
            label = alarm.label,
            timeFormatted = wireAlarmTime(alarm),
            scheduledForMillis = incomingGen.scheduledAt.takeIf { it > 0L },
            fireId = incomingGen.fireId
        )
        AlarmBroadcastContract.send(
            this@AlarmService,
            AlarmBroadcastContract.ACTION_ALARM_SNOOZED,
            alarmId = alarm.id,
            label = alarm.label,
            displayTime = wireAlarmTime(alarm),
            fireId = incomingGen.fireId
        )
        wearNextAlarmBridge.publishAlarmIdle(alarm.id)
        if (currentGeneration()?.matches(incomingGen) != false) {
            currentCanonicalSession = null
            currentCanonicalOwnerLease = null
            publishCanonicalEnvelope()
            currentAlarmId = -1
            currentScheduledAt = 0L
            currentFireId = ""
            currentAlarmDbGeneration = 0
            isCurrentStartSnoozeRefire = false
            lastForegroundFsiGen = null
        }
        canonicalUiActionEvents.tryEmit(
            CanonicalUiActionEvent.Committed(
                alarmId = alarm.id,
                sessionId = committedSession.sessionId,
                action = ACTION_SNOOZE,
                actionRequestId = actionRequestId,
                submittedVersion = submittedVersion
            )
        )
        promoteNextCanonicalForegroundOrStop(
            activeBridge = activeBridge,
            endedAlarmId = alarm.id
        )
    }

    private suspend fun handleActiveBridgeDismissCommand(
        activeBridge: AlarmSessionRuntimeBridge,
        startId: Int,
        incomingGen: AlarmGeneration,
        intentFiredAt: Long,
        challengeRetryCount: Int,
        challengeSolveTimeMs: Long,
        incomingEnvelope: AlarmFireDismissContract.CanonicalEnvelope? = null,
        actionRequestId: String = "",
        submittedVersion: Long = 0L
    ): Pair<com.sysadmindoc.alarmclock.data.local.entity.AlarmSessionEntity, Long>? {
        if (incomingEnvelope != null && !incomingEnvelope.hasOperationalLease) {
            Log.w(TAG, "Rejecting invalid/partial active ACTION_DISMISS envelope for $incomingGen")
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "STALE_DISMISS_CANONICAL_ENVELOPE",
                source = "AlarmService",
                alarmId = incomingGen.alarmId,
                fireId = incomingGen.fireId,
                scheduledAt = incomingGen.scheduledAt
            )
            canonicalUiActionEvents.tryEmit(
                CanonicalUiActionEvent.Rejected(
                    incomingGen.alarmId,
                    incomingEnvelope.sessionId,
                    "STALE_DISMISS_CANONICAL_ENVELOPE",
                    actionRequestId,
                    submittedVersion,
                    action = ACTION_DISMISS
                )
            )
            cleanupRejectedActiveStart(startId)
            return null
        }
        val currentGen = currentGeneration()
        val cachedSession = currentCanonicalSession
        if (incomingEnvelope != null && cachedSession != null && !incomingEnvelope.matches(cachedSession)) {
            Log.w(TAG, "Rejecting stale active ACTION_DISMISS envelope for $incomingGen")
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "STALE_DISMISS_CANONICAL_ENVELOPE",
                source = "AlarmService",
                alarmId = incomingGen.alarmId,
                fireId = incomingGen.fireId,
                scheduledAt = incomingGen.scheduledAt
            )
            canonicalUiActionEvents.tryEmit(
                CanonicalUiActionEvent.Rejected(
                    incomingGen.alarmId,
                    incomingEnvelope.sessionId,
                    "STALE_DISMISS_CANONICAL_ENVELOPE",
                    actionRequestId,
                    submittedVersion,
                    action = ACTION_DISMISS
                )
            )
            return null
        }
        val envelopeMatchesCurrentCanonical = incomingEnvelope != null &&
            cachedSession != null &&
            incomingEnvelope.matches(cachedSession) &&
            incomingGen.alarmId == cachedSession.alarmId
        if (currentGen != null && !currentGen.matches(incomingGen) && !envelopeMatchesCurrentCanonical) {
            Log.w(TAG, "Rejecting stale active ACTION_DISMISS for $incomingGen")
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "STALE_DISMISS_GENERATION_MISMATCH",
                source = "AlarmService",
                alarmId = incomingGen.alarmId,
                fireId = incomingGen.fireId,
                scheduledAt = incomingGen.scheduledAt
            )
            canonicalUiActionEvents.tryEmit(
                CanonicalUiActionEvent.Rejected(
                    incomingGen.alarmId,
                    incomingEnvelope?.sessionId,
                    "STALE_DISMISS_GENERATION_MISMATCH",
                    actionRequestId,
                    submittedVersion,
                    action = ACTION_DISMISS
                )
            )
            return null
        }

        val cachedTarget = cachedSession?.let { cached ->
            resolveMatchingFiringSession(listOf(cached), incomingGen, incomingEnvelope)
        }
        val activeSessions = if (cachedTarget == null) {
            activeBridge.getActiveSessionsForAlarm(incomingGen.alarmId)
        } else {
            emptyList()
        }
        val firingTarget = cachedTarget ?: resolveMatchingFiringSession(activeSessions, incomingGen, incomingEnvelope)
        val snoozedTarget = if (firingTarget == null && incomingEnvelope != null && incomingEnvelope.hasOperationalLease) {
            activeSessions.firstOrNull {
                it.alarmId == incomingGen.alarmId &&
                    it.sessionState == AlarmSessionState.SNOOZED.name &&
                    incomingEnvelope.matches(it)
            }
        } else {
            null
        }
        val targetSession = firingTarget ?: snoozedTarget
        if (targetSession == null) {
            val isSnoozed = activeSessions.any {
                it.alarmId == incomingGen.alarmId &&
                    it.sessionState == AlarmSessionState.SNOOZED.name &&
                    (it.fireId == incomingGen.fireId ||
                        it.canonicalBaseTriggerMs == incomingGen.scheduledAt ||
                        (incomingEnvelope != null && incomingEnvelope.sessionId == it.sessionId))
            } || isUiSuppressedAsSnoozed(incomingGen)
            val reasonCode = if (isSnoozed) {
                "DISMISS_REJECTED_ALREADY_SNOOZED"
            } else {
                "RESTART_DISMISS_REJECTED_NO_ACTIVE_EVIDENCE"
            }
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_USER_ACTION,
                status = if (isSnoozed) AlarmIncidentEvent.STATUS_SKIPPED else AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = reasonCode,
                source = "AlarmService",
                alarmId = incomingGen.alarmId,
                fireId = incomingGen.fireId,
                scheduledAt = incomingGen.scheduledAt
            )
            canonicalUiActionEvents.tryEmit(
                CanonicalUiActionEvent.Rejected(
                    incomingGen.alarmId,
                    incomingEnvelope?.sessionId,
                    reasonCode,
                    actionRequestId,
                    submittedVersion,
                    action = ACTION_DISMISS
                )
            )
            cleanupRejectedActiveStart(startId)
            return null
        }
        if (incomingEnvelope != null && !incomingEnvelope.matches(targetSession)) {
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_USER_ACTION,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "STALE_DISMISS_CANONICAL_ENVELOPE",
                source = "AlarmService",
                alarmId = incomingGen.alarmId,
                fireId = incomingGen.fireId,
                scheduledAt = incomingGen.scheduledAt
            )
            canonicalUiActionEvents.tryEmit(
                CanonicalUiActionEvent.Rejected(
                    incomingGen.alarmId,
                    incomingEnvelope.sessionId,
                    "STALE_DISMISS_CANONICAL_ENVELOPE",
                    actionRequestId,
                    submittedVersion,
                    action = ACTION_DISMISS
                )
            )
            cleanupRejectedActiveStart(startId)
            return null
        }

        val (nowWallMs, elapsedMs, bootCount) = resolveCanonicalClockAndBoot()
        if (nowWallMs <= 0L || elapsedMs < 0L || bootCount <= 0L) {
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_USER_ACTION,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "CANONICAL_CLOCK_OR_BOOT_INVALID",
                source = "AlarmService",
                alarmId = incomingGen.alarmId,
                fireId = incomingGen.fireId,
                scheduledAt = incomingGen.scheduledAt
            )
            canonicalUiActionEvents.tryEmit(
                CanonicalUiActionEvent.Rejected(
                    incomingGen.alarmId,
                    incomingEnvelope?.sessionId ?: targetSession.sessionId,
                    "CANONICAL_CLOCK_OR_BOOT_INVALID",
                    actionRequestId,
                    submittedVersion,
                    action = ACTION_DISMISS
                )
            )
            cleanupRejectedActiveStart(startId)
            return null
        }

        val candidateLease = currentCanonicalOwnerLease ?: activeBridge.currentOwnerLeaseOrNull()
        val isSnoozedTarget = targetSession.sessionState == AlarmSessionState.SNOOZED.name
        if (incomingEnvelope != null) {
            val observedWatermark = activeBridge.observedSequenceWatermark()
            if (candidateLease == null || !incomingEnvelope.matchesOwnerAuthorization(candidateLease, observedWatermark)) {
                recordIncidentAsync(
                    type = AlarmIncidentEvent.TYPE_USER_ACTION,
                    status = AlarmIncidentEvent.STATUS_FAILED,
                    reasonCode = "STALE_DISMISS_CANONICAL_ENVELOPE",
                    source = "AlarmService",
                    alarmId = incomingGen.alarmId,
                    fireId = incomingGen.fireId,
                    scheduledAt = incomingGen.scheduledAt
                )
                canonicalUiActionEvents.tryEmit(
                    CanonicalUiActionEvent.Rejected(
                        incomingGen.alarmId,
                        incomingEnvelope.sessionId,
                        "STALE_DISMISS_CANONICAL_ENVELOPE",
                        actionRequestId,
                        submittedVersion,
                        action = ACTION_DISMISS
                    )
                )
                cleanupRejectedActiveStart(startId)
                return null
            }
            if (!activeBridge.verifyCanonicalForegroundOwnerStillCurrent(
                    expectedSessionId = targetSession.sessionId,
                    expectedLease = candidateLease,
                    allowSnoozedForeground = isSnoozedTarget
                )
            ) {
                recordIncidentAsync(
                    type = AlarmIncidentEvent.TYPE_USER_ACTION,
                    status = AlarmIncidentEvent.STATUS_FAILED,
                    reasonCode = "STALE_DISMISS_CANONICAL_ENVELOPE",
                    source = "AlarmService",
                    alarmId = incomingGen.alarmId,
                    fireId = incomingGen.fireId,
                    scheduledAt = incomingGen.scheduledAt
                )
                canonicalUiActionEvents.tryEmit(
                    CanonicalUiActionEvent.Rejected(
                        incomingGen.alarmId,
                        incomingEnvelope.sessionId,
                        "STALE_DISMISS_CANONICAL_ENVELOPE",
                        actionRequestId,
                        submittedVersion,
                        action = ACTION_DISMISS
                    )
                )
                cleanupRejectedActiveStart(startId)
                return null
            }
            if (currentCanonicalOwnerLease == null) {
                currentCanonicalOwnerLease = candidateLease
            }
        } else if (currentCanonicalOwnerLease == null && currentGeneration() == null) {
            val preElection = activeBridge.electForegroundOwnerForService(
                nowWallClockMs = nowWallMs,
                elapsedRealtimeMs = elapsedMs,
                bootCount = bootCount,
                serviceInstanceToken = serviceInstanceToken,
                isServiceAlive = { !isServiceDestroyed.get() }
            )
            if (isServiceDestroyed.get()) {
                handleDestroyedServiceElectionResult(
                    activeBridge = activeBridge,
                    election = preElection,
                    nowWallClockMs = nowWallMs,
                    elapsedRealtimeMs = elapsedMs,
                    bootCount = bootCount,
                    fallbackAlarmId = targetSession.alarmId,
                    fallbackFireId = targetSession.fireId,
                    fallbackScheduledAt = targetSession.canonicalBaseTriggerMs
                )
                return null
            }
            if (preElection !is com.sysadmindoc.alarmclock.domain.session.LifoForegroundElectionResult.ForegroundOwner ||
                preElection.session.sessionId != targetSession.sessionId ||
                !preElection.isRingingEligible
            ) {
                recordIncident(
                    type = AlarmIncidentEvent.TYPE_USER_ACTION,
                    status = AlarmIncidentEvent.STATUS_FAILED,
                    reasonCode = "DISMISS_CANONICAL_CAS_FAILED",
                    source = "AlarmService",
                    alarmId = incomingGen.alarmId,
                    fireId = incomingGen.fireId,
                    scheduledAt = incomingGen.scheduledAt
                )
                canonicalUiActionEvents.tryEmit(
                    CanonicalUiActionEvent.Rejected(
                        incomingGen.alarmId,
                        targetSession.sessionId,
                        "DISMISS_CANONICAL_CAS_FAILED",
                        actionRequestId,
                        submittedVersion,
                        action = ACTION_DISMISS
                    )
                )
                cleanupRejectedActiveStart(startId)
                return null
            }
            currentCanonicalOwnerLease = preElection.ownerLease
        }

        val snoozedActiveToken = if (isSnoozedTarget) {
            activeBridge.findActiveSnoozeTokenForSession(targetSession)
        } else {
            null
        }
        val snoozedAuthority = if (snoozedActiveToken != null) {
            activeBridge.activeAuthorityIfEnabled() ?: run {
                recordIncidentAsync(
                    type = AlarmIncidentEvent.TYPE_USER_ACTION,
                    status = AlarmIncidentEvent.STATUS_FAILED,
                    reasonCode = "DISMISS_SNOOZED_AUTHORITY_MISSING",
                    source = "AlarmService",
                    alarmId = incomingGen.alarmId,
                    fireId = incomingGen.fireId,
                    scheduledAt = incomingGen.scheduledAt
                )
                canonicalUiActionEvents.tryEmit(
                    CanonicalUiActionEvent.Rejected(
                        incomingGen.alarmId,
                        incomingEnvelope?.sessionId ?: targetSession.sessionId,
                        "DISMISS_SNOOZED_AUTHORITY_MISSING",
                        actionRequestId,
                        submittedVersion,
                        action = ACTION_DISMISS
                    )
                )
                cleanupRejectedActiveStart(startId)
                return null
            }
        } else {
            null
        }

        testOnBridgeBoundaryChecked?.invoke(BridgeAction.STOP, true)
        val stopOutcome = activeBridge.onStop(
            BridgeTerminalRequest(
                sessionId = targetSession.sessionId,
                expectedVersion = targetSession.sessionVersion,
                expectedState = targetSession.sessionState,
                expectedAdmissionKey = targetSession.admissionKey,
                expectedGeneration = targetSession.generation,
                expectedRevision = targetSession.revision,
                nowWallClockMs = nowWallMs,
                elapsedRealtimeMs = elapsedMs,
                bootCount = bootCount,
                expectedOwnerLease = currentCanonicalOwnerLease
            )
        )
        if (stopOutcome !is SessionBridgeOutcome.CanonicalResult ||
            stopOutcome.outcome !is SessionTransitionOutcome.Success
        ) {
            recordIncident(
                type = AlarmIncidentEvent.TYPE_USER_ACTION,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "DISMISS_CANONICAL_CAS_FAILED",
                source = "AlarmService",
                alarmId = incomingGen.alarmId,
                fireId = incomingGen.fireId,
                scheduledAt = incomingGen.scheduledAt
            )
            canonicalUiActionEvents.tryEmit(
                CanonicalUiActionEvent.Rejected(
                    incomingGen.alarmId,
                    incomingEnvelope?.sessionId ?: targetSession.sessionId,
                    "DISMISS_CANONICAL_CAS_FAILED",
                    actionRequestId,
                    submittedVersion,
                    action = ACTION_DISMISS
                )
            )
            if (currentGeneration() == null) {
                currentCanonicalOwnerLease = null
                publishCanonicalEnvelope()
                cleanupRejectedActiveStart(startId)
            }
            return null
        }

        val committedSession = stopOutcome.outcome.session
        SnoozeCountdownReceiver.cancelAwait(
            context = this@AlarmService,
            targetSessionId = targetSession.sessionId,
            targetSessionVersion = targetSession.sessionVersion
        )
        if (snoozedActiveToken != null && snoozedAuthority != null) {
            alarmScheduler.cancelCanonicalSnoozeTokenized(
                bridgeAuthority = snoozedAuthority,
                alarmId = incomingGen.alarmId,
                snoozeIssueToken = snoozedActiveToken,
                expectedAlarmGeneration = targetSession.generation,
                expectedSessionRevision = targetSession.revision,
                expectedScheduledAt = targetSession.refireEpochMs
            )
        }

        if (currentGeneration() == null) {
            currentAlarmId = incomingGen.alarmId
            currentScheduledAt = incomingGen.scheduledAt
            currentFireId = incomingGen.fireId
        }
        val effectiveFiredAt = if (intentFiredAt > 0L) {
            intentFiredAt
        } else {
            targetSession.createdAtEpochMs
        }
        alarmFiredAt = effectiveFiredAt
        currentSnoozeCount = targetSession.snoozeCount

        performOwnerGuardedTeardown(incomingGen)

        if (committedSession.sessionState == AlarmSessionState.WAKE_CHECK_WAITING.name) {
            cancelGuardianWork(incomingGen.alarmId, incomingGen.scheduledAt)
            markActionUiClosing(incomingGen, "WAKE_CHECK_WAITING")
            clearFallbackPosted(incomingGen)
            clearAlarmRuntimeState(incomingGen.alarmId)
            currentCanonicalSession = null
            currentWakeConfirmRefireCount = 0
            currentSnoozeCount = 0
            currentAlarmId = -1
            currentScheduledAt = 0L
            currentFireId = ""
            currentAlarmDbGeneration = 0
            isCurrentStartSnoozeRefire = false
            lastForegroundFsiGen = null
            currentActiveNonce = null
            currentClaimNonce = null
            currentUnlockedClaimNonce = null

            val clearAck = CompletableDeferred<PreferencesManager.ActiveAlarmUpdateResult>()
            val enqueued = updateActiveAlarm(null, targetGen = incomingGen, ack = clearAck)
            val clearResult = if (enqueued) {
                try {
                    withTimeout(3000L) { clearAck.await() }
                } catch (_: TimeoutCancellationException) {
                    PreferencesManager.ActiveAlarmUpdateResult.FAILED_COMMIT
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    PreferencesManager.ActiveAlarmUpdateResult.FAILED_COMMIT
                }
            } else {
                PreferencesManager.ActiveAlarmUpdateResult.FAILED_COMMIT
            }
            if (clearResult == PreferencesManager.ActiveAlarmUpdateResult.FAILED_COMMIT) {
                retryDismissTerminalClear(incomingGen)
            }

            wearNextAlarmBridge.publishAlarmIdle(incomingGen.alarmId)
            if (currentGeneration()?.matches(incomingGen) != false) {
                currentCanonicalOwnerLease = null
            }
            publishCanonicalEnvelope()
            canonicalUiActionEvents.tryEmit(
                CanonicalUiActionEvent.Committed(
                    alarmId = incomingGen.alarmId,
                    sessionId = committedSession.sessionId,
                    action = ACTION_DISMISS,
                    actionRequestId = actionRequestId,
                    submittedVersion = submittedVersion
                )
            )
            promoteNextCanonicalForegroundOrStop(
                activeBridge = activeBridge,
                endedAlarmId = incomingGen.alarmId
            )
            return Pair(committedSession, nowWallMs)
        }

        val alarm = repository.getById(incomingGen.alarmId)?.sanitized()
        if (alarm != null) {
            val refireAtDismiss = currentWakeConfirmRefireCount
            val dismissEvent = AlarmFireDismissContract.alarmEvent(
                alarm = alarm,
                scheduledAt = committedSession.canonicalBaseTriggerMs,
                firedAt = alarmFiredAt,
                action = AlarmEvent.ACTION_DISMISSED,
                actionAt = nowWallMs,
                challengeRetryCount = challengeRetryCount,
                challengeSolveTimeMs = challengeSolveTimeMs,
                snoozeCount = currentSnoozeCount
            )
            withContext(Dispatchers.IO) {
                runCatching { eventRepository.record(dismissEvent) }
            }
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_USER_ACTION,
                status = AlarmIncidentEvent.STATUS_SUCCEEDED,
                reasonCode = "DISMISSED",
                source = "AlarmService",
                alarmId = alarm.id,
                fireId = incomingGen.fireId,
                scheduledAt = incomingGen.scheduledAt
            )
            cancelGuardianWork(incomingGen.alarmId, incomingGen.scheduledAt)
            markActionUiClosing(incomingGen, "DISMISSED")
            clearFallbackPosted(incomingGen)
            clearAlarmRuntimeState(alarm.id)
            currentCanonicalSession = null
            currentWakeConfirmRefireCount = 0
            currentSnoozeCount = 0
            currentAlarmId = -1
            currentScheduledAt = 0L
            currentFireId = ""
            currentAlarmDbGeneration = 0
            isCurrentStartSnoozeRefire = false
            lastForegroundFsiGen = null

            val clearAck = CompletableDeferred<PreferencesManager.ActiveAlarmUpdateResult>()
            val enqueued = updateActiveAlarm(null, targetGen = incomingGen, ack = clearAck)
            val clearResult = if (enqueued) {
                try {
                    withTimeout(3000L) { clearAck.await() }
                } catch (_: TimeoutCancellationException) {
                    PreferencesManager.ActiveAlarmUpdateResult.FAILED_COMMIT
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    PreferencesManager.ActiveAlarmUpdateResult.FAILED_COMMIT
                }
            } else {
                PreferencesManager.ActiveAlarmUpdateResult.FAILED_COMMIT
            }
            if (clearResult == PreferencesManager.ActiveAlarmUpdateResult.FAILED_COMMIT) {
                retryDismissTerminalClear(incomingGen)
            }

            webhookService.fireAsync(
                event = WebhookEvent.AlarmDismissed,
                alarmId = alarm.id,
                label = alarm.label,
                timeFormatted = wireAlarmTime(alarm),
                scheduledForMillis = incomingGen.scheduledAt.takeIf { it > 0L },
                fireId = incomingGen.fireId
            )
            AlarmBroadcastContract.send(
                this@AlarmService,
                AlarmBroadcastContract.ACTION_ALARM_DISMISSED,
                alarmId = alarm.id,
                label = alarm.label,
                displayTime = wireAlarmTime(alarm),
                fireId = incomingGen.fireId
            )
            dismissActionExecutor.executeAsync(alarm)
            if (AlarmPostDismissController.shouldSpeakMorningAnnouncement(alarm)) {
                speakMorningAnnouncement()
            }
            showMorningBriefing(alarm)
            val activeNonce = currentActiveNonce
            val unlockedNonce = currentUnlockedClaimNonce
            retireTerminalClaimOnAction(
                key = OutputOccurrenceKey(alarm.id, incomingGen.scheduledAt, refireAtDismiss),
                outcome = LegacyTerminalOutcome.CONSUMED_DISMISSED,
                activeNonce = activeNonce,
                unlockedNonce = unlockedNonce,
                wakeConfirm = null,
                canonicalSessionWitness = committedSession
            )
            currentActiveNonce = null
            currentClaimNonce = null
            currentUnlockedClaimNonce = null
        } else {
            val refireAtDismiss = currentWakeConfirmRefireCount
            val activeNonce = currentActiveNonce
            val unlockedNonce = currentUnlockedClaimNonce
            recordIncident(
                type = AlarmIncidentEvent.TYPE_USER_ACTION,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "DISMISS_ALARM_ROW_MISSING",
                source = "AlarmService",
                alarmId = incomingGen.alarmId
            )
            cancelGuardianWork(incomingGen.alarmId, incomingGen.scheduledAt)
            markActionUiClosing(incomingGen, "DISMISSED")
            clearFallbackPosted(incomingGen)
            clearAlarmRuntimeState(incomingGen.alarmId)
            currentCanonicalSession = null
            currentWakeConfirmRefireCount = 0
            currentSnoozeCount = 0
            currentAlarmId = -1
            currentScheduledAt = 0L
            currentFireId = ""
            currentAlarmDbGeneration = 0
            isCurrentStartSnoozeRefire = false
            lastForegroundFsiGen = null
            retireTerminalClaimOnAction(
                key = OutputOccurrenceKey(incomingGen.alarmId, incomingGen.scheduledAt, refireAtDismiss),
                outcome = LegacyTerminalOutcome.CONSUMED_DISMISSED,
                activeNonce = activeNonce,
                unlockedNonce = unlockedNonce,
                wakeConfirm = null,
                canonicalSessionWitness = committedSession
            )
            currentActiveNonce = null
            currentClaimNonce = null
            currentUnlockedClaimNonce = null
            updateActiveAlarm(null, targetGen = incomingGen)
        }

        if (committedSession.sessionState == AlarmSessionState.COMPLETED.name) {
            val isQuickTerminal = alarm?.isQuickAlarm ?: committedSession.originKind.equals("QUICK", ignoreCase = true)
            if (isQuickTerminal) {
                markCompletedQuickBoundedLateIfPresent(
                    alarmId = incomingGen.alarmId,
                    triggerEpochMs = incomingGen.scheduledAt,
                    fireId = incomingGen.fireId,
                    sessionId = committedSession.sessionId,
                    incidentType = AlarmIncidentEvent.TYPE_USER_ACTION
                )
                val quickDeleted = resolveQuickAlarmScheduler().deleteCompletedQuickIfIdentityMatches(
                    incomingGen.alarmId,
                    incomingGen.scheduledAt
                )
                if (!quickDeleted) {
                    recordIncident(
                        type = AlarmIncidentEvent.TYPE_USER_ACTION,
                        status = AlarmIncidentEvent.STATUS_FAILED,
                        reasonCode = "QUICK_COMPLETED_CLEANUP_FAILED",
                        source = "AlarmService",
                        alarmId = incomingGen.alarmId,
                        fireId = incomingGen.fireId,
                        scheduledAt = incomingGen.scheduledAt
                    )
                }
            } else {
                completeFiredOccurrence(incomingGen.alarmId, incomingGen)
            }
        }
        wearNextAlarmBridge.publishAlarmIdle(incomingGen.alarmId)
        if (currentGeneration()?.matches(incomingGen) != false) {
            currentCanonicalOwnerLease = null
        }
        publishCanonicalEnvelope()
        canonicalUiActionEvents.tryEmit(
            CanonicalUiActionEvent.Committed(
                alarmId = incomingGen.alarmId,
                sessionId = committedSession.sessionId,
                action = ACTION_DISMISS,
                actionRequestId = actionRequestId,
                submittedVersion = submittedVersion
            )
        )
        promoteNextCanonicalForegroundOrStop(
            activeBridge = activeBridge,
            endedAlarmId = incomingGen.alarmId
        )
        return null
    }

    private suspend fun handleActiveBridgeWakeUpCommand(
        activeBridge: AlarmSessionRuntimeBridge,
        startId: Int,
        incomingGen: AlarmGeneration,
        intentFiredAt: Long,
        incomingEnvelope: AlarmFireDismissContract.CanonicalEnvelope?,
        actionRequestId: String = "",
        submittedVersion: Long = 0L
    ) {
        if (incomingEnvelope == null || !incomingEnvelope.hasOperationalLease) {
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_USER_ACTION,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "STALE_WAKE_UP_CANONICAL_ENVELOPE",
                source = "AlarmService",
                alarmId = incomingGen.alarmId,
                fireId = incomingGen.fireId,
                scheduledAt = incomingGen.scheduledAt
            )
            canonicalUiActionEvents.tryEmit(
                CanonicalUiActionEvent.Rejected(
                    incomingGen.alarmId,
                    incomingEnvelope?.sessionId,
                    "STALE_WAKE_UP_CANONICAL_ENVELOPE",
                    actionRequestId,
                    submittedVersion,
                    action = ACTION_WAKE_UP
                )
            )
            cleanupRejectedActiveStart(startId)
            return
        }

        val activeSessions = activeBridge.getActiveSessionsForAlarm(incomingGen.alarmId)
        val targetSession = activeSessions.firstOrNull {
            it.sessionState == AlarmSessionState.WAKE_CHECK_ACTIVE.name &&
                incomingEnvelope.matches(it)
        }
        if (targetSession == null) {
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_USER_ACTION,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "STALE_WAKE_UP_CANONICAL_ENVELOPE",
                source = "AlarmService",
                alarmId = incomingGen.alarmId,
                fireId = incomingGen.fireId,
                scheduledAt = incomingGen.scheduledAt
            )
            canonicalUiActionEvents.tryEmit(
                CanonicalUiActionEvent.Rejected(
                    incomingGen.alarmId,
                    incomingEnvelope.sessionId,
                    "STALE_WAKE_UP_CANONICAL_ENVELOPE",
                    actionRequestId,
                    submittedVersion,
                    action = ACTION_WAKE_UP
                )
            )
            cleanupRejectedActiveStart(startId)
            return
        }

        val (nowWallMs, elapsedMs, bootCount) = resolveCanonicalClockAndBoot()
        if (nowWallMs <= 0L || elapsedMs < 0L || bootCount <= 0L) {
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_USER_ACTION,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "CANONICAL_CLOCK_OR_BOOT_INVALID",
                source = "AlarmService",
                alarmId = incomingGen.alarmId,
                fireId = incomingGen.fireId,
                scheduledAt = incomingGen.scheduledAt
            )
            canonicalUiActionEvents.tryEmit(
                CanonicalUiActionEvent.Rejected(
                    incomingGen.alarmId,
                    targetSession.sessionId,
                    "CANONICAL_CLOCK_OR_BOOT_INVALID",
                    actionRequestId,
                    submittedVersion,
                    action = ACTION_WAKE_UP
                )
            )
            cleanupRejectedActiveStart(startId)
            return
        }

        val candidateLease = currentCanonicalOwnerLease ?: activeBridge.currentOwnerLeaseOrNull()
        val observedWatermark = activeBridge.observedSequenceWatermark()
        if (candidateLease == null ||
            !incomingEnvelope.matchesOwnerAuthorization(candidateLease, observedWatermark) ||
            !activeBridge.verifyCanonicalForegroundOwnerStillCurrent(
                expectedSessionId = targetSession.sessionId,
                expectedLease = candidateLease,
                allowWakeCheckActiveForeground = true
            )
        ) {
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_USER_ACTION,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "STALE_WAKE_UP_CANONICAL_ENVELOPE",
                source = "AlarmService",
                alarmId = incomingGen.alarmId,
                fireId = incomingGen.fireId,
                scheduledAt = incomingGen.scheduledAt
            )
            canonicalUiActionEvents.tryEmit(
                CanonicalUiActionEvent.Rejected(
                    incomingGen.alarmId,
                    incomingEnvelope.sessionId,
                    "STALE_WAKE_UP_CANONICAL_ENVELOPE",
                    actionRequestId,
                    submittedVersion,
                    action = ACTION_WAKE_UP
                )
            )
            cleanupRejectedActiveStart(startId)
            return
        }

        val wakeUpOutcome = activeBridge.onWakeCheckPassed(
            BridgeTerminalRequest(
                sessionId = targetSession.sessionId,
                expectedVersion = targetSession.sessionVersion,
                expectedState = targetSession.sessionState,
                expectedAdmissionKey = targetSession.admissionKey,
                expectedGeneration = targetSession.generation,
                expectedRevision = targetSession.revision,
                nowWallClockMs = nowWallMs,
                elapsedRealtimeMs = elapsedMs,
                bootCount = bootCount,
                expectedOwnerLease = candidateLease
            )
        )
        if (wakeUpOutcome !is SessionBridgeOutcome.CanonicalResult ||
            wakeUpOutcome.outcome !is SessionTransitionOutcome.Success
        ) {
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_USER_ACTION,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "WAKE_UP_CANONICAL_CAS_FAILED",
                source = "AlarmService",
                alarmId = incomingGen.alarmId,
                fireId = incomingGen.fireId,
                scheduledAt = incomingGen.scheduledAt
            )
            canonicalUiActionEvents.tryEmit(
                CanonicalUiActionEvent.Rejected(
                    incomingGen.alarmId,
                    targetSession.sessionId,
                    "WAKE_UP_CANONICAL_CAS_FAILED",
                    actionRequestId,
                    submittedVersion,
                    action = ACTION_WAKE_UP
                )
            )
            cleanupRejectedActiveStart(startId)
            return
        }

        val committedSession = wakeUpOutcome.outcome.session
        com.sysadmindoc.alarmclock.worker.WakeConfirmWorker.cancelCanonicalWork(
            applicationContext,
            targetSession.sessionId,
            targetSession.sessionVersion,
            session = targetSession
        )
        com.sysadmindoc.alarmclock.worker.WakeConfirmWorker.cancelCanonicalPrompt(
            applicationContext,
            targetSession.sessionId,
            targetSession.sessionVersion
        )

        val effectiveFiredAt = if (intentFiredAt > 0L) intentFiredAt else targetSession.createdAtEpochMs
        val alarm = repository.getById(incomingGen.alarmId)?.sanitized()
        if (alarm != null) {
            val dismissEvent = AlarmFireDismissContract.alarmEvent(
                alarm = alarm,
                scheduledAt = committedSession.canonicalBaseTriggerMs,
                firedAt = effectiveFiredAt,
                action = AlarmEvent.ACTION_DISMISSED,
                actionAt = nowWallMs,
                snoozeCount = targetSession.snoozeCount
            )
            withContext(Dispatchers.IO) {
                runCatching { eventRepository.record(dismissEvent) }
            }
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_USER_ACTION,
                status = AlarmIncidentEvent.STATUS_SUCCEEDED,
                reasonCode = "WAKE_CHECK_PASSED",
                source = "AlarmService",
                alarmId = alarm.id,
                fireId = incomingGen.fireId,
                scheduledAt = incomingGen.scheduledAt
            )
            webhookService.fireAsync(
                event = WebhookEvent.AlarmDismissed,
                alarmId = alarm.id,
                label = alarm.label,
                timeFormatted = wireAlarmTime(alarm),
                scheduledForMillis = incomingGen.scheduledAt.takeIf { it > 0L },
                fireId = incomingGen.fireId
            )
            AlarmBroadcastContract.send(
                this@AlarmService,
                AlarmBroadcastContract.ACTION_ALARM_DISMISSED,
                alarmId = alarm.id,
                label = alarm.label,
                displayTime = wireAlarmTime(alarm),
                fireId = incomingGen.fireId
            )
            dismissActionExecutor.executeAsync(alarm)
            if (AlarmPostDismissController.shouldSpeakMorningAnnouncement(alarm)) {
                speakMorningAnnouncement()
            }
            showMorningBriefing(alarm)
        }

        val isQuickTerminal = alarm?.isQuickAlarm ?: committedSession.originKind.equals("QUICK", ignoreCase = true)
        if (isQuickTerminal) {
            markCompletedQuickBoundedLateIfPresent(
                alarmId = incomingGen.alarmId,
                triggerEpochMs = incomingGen.scheduledAt,
                fireId = incomingGen.fireId,
                sessionId = committedSession.sessionId,
                incidentType = AlarmIncidentEvent.TYPE_USER_ACTION
            )
            resolveQuickAlarmScheduler().deleteCompletedQuickIfIdentityMatches(
                incomingGen.alarmId,
                incomingGen.scheduledAt
            )
        } else {
            completeFiredOccurrence(incomingGen.alarmId, incomingGen)
        }

        val refireAtWakeUp = currentWakeConfirmRefireCount
        val activeNonceAtWakeUp = currentActiveNonce
        val unlockedNonceAtWakeUp = currentUnlockedClaimNonce
        markActionUiClosing(incomingGen, "DISMISSED")
        clearFallbackPosted(incomingGen)
        cancelGuardianWork(incomingGen.alarmId, incomingGen.scheduledAt)
        clearAlarmRuntimeState(incomingGen.alarmId)
        currentCanonicalSession = null
        currentCanonicalOwnerLease = null
        currentWakeConfirmRefireCount = 0
        currentSnoozeCount = 0
        currentAlarmId = -1
        currentScheduledAt = 0L
        currentFireId = ""
        currentAlarmDbGeneration = 0
        isCurrentStartSnoozeRefire = false
        lastForegroundFsiGen = null
        clearExternalCanonicalEnvelopeIfMatching(targetSession.sessionId)
        publishCanonicalEnvelope()
        retireTerminalClaimOnAction(
            key = OutputOccurrenceKey(incomingGen.alarmId, incomingGen.scheduledAt, refireAtWakeUp),
            outcome = LegacyTerminalOutcome.CONSUMED_DISMISSED,
            activeNonce = activeNonceAtWakeUp,
            unlockedNonce = unlockedNonceAtWakeUp,
            wakeConfirm = null,
            canonicalSessionWitness = committedSession
        )
        currentActiveNonce = null
        currentClaimNonce = null
        currentUnlockedClaimNonce = null
        updateActiveAlarm(null, targetGen = incomingGen)
        wearNextAlarmBridge.publishAlarmIdle(incomingGen.alarmId)
        canonicalUiActionEvents.tryEmit(
            CanonicalUiActionEvent.Committed(
                alarmId = incomingGen.alarmId,
                sessionId = committedSession.sessionId,
                action = ACTION_WAKE_UP,
                actionRequestId = actionRequestId,
                submittedVersion = submittedVersion
            )
        )
        promoteNextCanonicalForegroundOrStop(
            activeBridge = activeBridge,
            endedAlarmId = incomingGen.alarmId
        )
    }

    private suspend fun handleActiveBridgeWakeCheckRefireCommand(
        activeBridge: AlarmSessionRuntimeBridge,
        startId: Int,
        incomingGen: AlarmGeneration,
        expectedSessionId: String,
        expectedCycleVersion: Long,
        expectedGeneration: Int,
        expectedRevision: Int,
        expectedOccurrenceKey: String
    ) {
        val (nowWallMs, elapsedMs, bootCount) = resolveCanonicalClockAndBoot()
        if (nowWallMs <= 0L || elapsedMs < 0L || bootCount <= 0L) {
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "CANONICAL_CLOCK_OR_BOOT_INVALID",
                source = "AlarmService",
                alarmId = incomingGen.alarmId,
                fireId = incomingGen.fireId,
                scheduledAt = incomingGen.scheduledAt
            )
            cleanupRejectedActiveStart(startId)
            return
        }

        val election = activeBridge.electForegroundOwnerForService(
            nowWallClockMs = nowWallMs,
            elapsedRealtimeMs = elapsedMs,
            bootCount = bootCount,
            serviceInstanceToken = serviceInstanceToken,
            isServiceAlive = { !isServiceDestroyed.get() }
        )
        if (isServiceDestroyed.get()) {
            handleDestroyedServiceElectionResult(
                activeBridge = activeBridge,
                election = election,
                nowWallClockMs = nowWallMs,
                elapsedRealtimeMs = elapsedMs,
                bootCount = bootCount,
                fallbackAlarmId = incomingGen.alarmId,
                fallbackFireId = incomingGen.fireId,
                fallbackScheduledAt = incomingGen.scheduledAt
            )
            return
        }
        if (election !is com.sysadmindoc.alarmclock.domain.session.LifoForegroundElectionResult.ForegroundOwner ||
            !election.isRingingEligible
        ) {
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                status = AlarmIncidentEvent.STATUS_SKIPPED,
                reasonCode = "WAKE_CHECK_REFIRE_NOT_FOREGROUND_OR_STALE",
                source = "AlarmService",
                alarmId = incomingGen.alarmId,
                fireId = incomingGen.fireId,
                scheduledAt = incomingGen.scheduledAt
            )
            cleanupRejectedActiveStart(startId)
            return
        }
        val electedSession = election.session
        val electedGen = AlarmGeneration(
            electedSession.alarmId,
            electedSession.canonicalBaseTriggerMs,
            electedSession.fireId
        )
        val refireAuthorized = electedGen.matches(incomingGen) &&
            expectedSessionId.isNotBlank() &&
            electedSession.sessionId == expectedSessionId &&
            expectedCycleVersion > 0L &&
            electedSession.sessionVersion == expectedCycleVersion &&
            expectedGeneration >= 0 &&
            electedSession.generation == expectedGeneration &&
            expectedRevision >= 0 &&
            electedSession.revision == expectedRevision &&
            expectedOccurrenceKey.isNotBlank() &&
            electedSession.occurrenceKey == expectedOccurrenceKey &&
            activeBridge.verifyCanonicalForegroundOwnerStillCurrent(
                expectedSessionId = electedSession.sessionId,
                expectedLease = election.ownerLease
            )
        if (isServiceDestroyed.get()) {
            releaseDestroyedServiceLeaseAndCompensate(
                activeBridge = activeBridge,
                expectedLease = election.ownerLease,
                nowWallClockMs = nowWallMs,
                elapsedRealtimeMs = elapsedMs,
                bootCount = bootCount,
                alarmId = electedSession.alarmId,
                fireId = electedSession.fireId,
                scheduledAt = electedSession.canonicalBaseTriggerMs
            )
            return
        }
        if (!refireAuthorized) {
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                status = AlarmIncidentEvent.STATUS_SKIPPED,
                reasonCode = "WAKE_CHECK_REFIRE_NOT_FOREGROUND_OR_STALE",
                source = "AlarmService",
                alarmId = incomingGen.alarmId,
                fireId = incomingGen.fireId,
                scheduledAt = incomingGen.scheduledAt
            )
            cleanupRejectedActiveStart(startId)
            return
        }

        clearUiSuppressionForNewStart(electedGen)
        val applied = applyElectedForegroundOwnerLocked(
            activeBridge = activeBridge,
            electedSession = electedSession,
            ownerLease = election.ownerLease,
            nowWallMs = nowWallMs
        )
        if (!applied && !isServiceDestroyed.get() && currentGeneration() == null) {
            cleanupRejectedActiveStart(startId)
        }
    }

    private suspend fun handleActiveBridgeChallengeLifecycleCommand(
        activeBridge: AlarmSessionRuntimeBridge,
        actionName: String?,
        startId: Int,
        incomingGen: AlarmGeneration,
        incomingEnvelope: AlarmFireDismissContract.CanonicalEnvelope
    ) {
        val currentGen = currentGeneration()
        val isTerminalOrSuppressed = AlarmServiceCallbackPolicy.defaultTracker.isFinalized(incomingGen) ||
            isUiSuppressedForGeneration(incomingGen)
        val cachedSession = currentCanonicalSession
        val cachedLease = currentCanonicalOwnerLease
        val ownerCurrent = !isServiceDestroyed.get() &&
            currentGen?.matches(incomingGen) == true &&
            !isTerminalOrSuppressed &&
            cachedSession != null &&
            cachedSession.sessionState == AlarmSessionState.FIRING.name &&
            cachedLease != null &&
            incomingEnvelope.matches(cachedSession) &&
            activeBridge.verifyCanonicalForegroundOwnerStillCurrent(cachedSession.sessionId, cachedLease) &&
            incomingEnvelope.matchesOwnerAuthorization(
                cachedLease,
                activeBridge.observedSequenceWatermark()
            )
        if (!ownerCurrent) {
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_USER_ACTION,
                status = AlarmIncidentEvent.STATUS_SKIPPED,
                reasonCode = "CHALLENGE_ACTION_REJECTED_AUTHORIZATION",
                source = "AlarmService",
                alarmId = incomingGen.alarmId,
                fireId = incomingGen.fireId,
                scheduledAt = incomingGen.scheduledAt
            )
            if (currentGeneration() == null) {
                stopSelfIfIdle(startId)
            }
            return
        }

        val (nowWallMs, elapsedMs, bootCount) = resolveCanonicalClockAndBoot()
        if (nowWallMs <= 0L || elapsedMs < 0L || bootCount <= 0L) {
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_USER_ACTION,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "CANONICAL_CLOCK_OR_BOOT_INVALID",
                source = "AlarmService",
                alarmId = incomingGen.alarmId,
                fireId = incomingGen.fireId,
                scheduledAt = incomingGen.scheduledAt
            )
            return
        }

        val request = BridgeTerminalRequest(
            sessionId = cachedSession.sessionId,
            expectedVersion = cachedSession.sessionVersion,
            expectedState = cachedSession.sessionState,
            expectedAdmissionKey = cachedSession.admissionKey,
            expectedGeneration = cachedSession.generation,
            expectedRevision = cachedSession.revision,
            nowWallClockMs = nowWallMs,
            elapsedRealtimeMs = elapsedMs,
            bootCount = bootCount,
            expectedOwnerLease = cachedLease
        )

        val bridgeOutcome = when (actionName) {
            ACTION_CHALLENGE_ATTEMPT_PAUSE -> {
                testOnBridgeBoundaryChecked?.invoke(BridgeAction.CHALLENGE_ATTEMPT_PAUSE, true)
                activeBridge.onChallengeAttemptPause(request)
            }
            ACTION_CHALLENGE_ATTEMPT_RESUME -> {
                testOnBridgeBoundaryChecked?.invoke(BridgeAction.CHALLENGE_ATTEMPT_RESUME, true)
                activeBridge.onChallengeAttemptResume(request)
            }
            ACTION_CHALLENGE_UNLOCK -> {
                testOnBridgeBoundaryChecked?.invoke(BridgeAction.CHALLENGE_UNLOCK, true)
                activeBridge.onChallengeUnlock(request)
            }
            else -> return
        }

        if (bridgeOutcome is SessionBridgeOutcome.CanonicalResult &&
            bridgeOutcome.outcome is SessionTransitionOutcome.Success
        ) {
            val updatedSession = bridgeOutcome.outcome.session
            currentCanonicalSession = updatedSession
            currentCanonicalOwnerLease = activeBridge.currentOwnerLeaseOrNull()
            publishCanonicalEnvelope()

            val alarm = repository.getById(updatedSession.alarmId)?.sanitized()
            if (alarm != null) {
                refreshFiringNotification(alarm)
                if (actionName == ACTION_CHALLENGE_ATTEMPT_PAUSE) {
                    autoSilenceJob?.cancel()
                    autoSilenceJob = null
                } else {
                    val refreshedLease = currentCanonicalOwnerLease
                    if (refreshedLease != null) {
                        scheduleCanonicalAutoEndIfNeeded(
                            alarm = alarm,
                            startGen = incomingGen,
                            activeBridge = activeBridge,
                            expectedOwnerLease = refreshedLease,
                            session = updatedSession
                        )
                    }
                }
            }
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_USER_ACTION,
                status = AlarmIncidentEvent.STATUS_SUCCEEDED,
                reasonCode = "CHALLENGE_ACTION_${actionName.substringAfterLast('.')}",
                source = "AlarmService",
                alarmId = incomingGen.alarmId,
                fireId = incomingGen.fireId,
                scheduledAt = incomingGen.scheduledAt
            )
        } else {
            currentCanonicalOwnerLease = activeBridge.currentOwnerLeaseOrNull()
            publishCanonicalEnvelope()
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_USER_ACTION,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "CHALLENGE_ACTION_CAS_FAILED",
                source = "AlarmService",
                alarmId = incomingGen.alarmId,
                fireId = incomingGen.fireId,
                scheduledAt = incomingGen.scheduledAt
            )
        }
    }

    private fun parseSnapshotFromSession(
        session: AlarmSessionEntity
    ): com.sysadmindoc.alarmclock.data.local.entity.AlarmConfigurationSnapshot? {
        return runCatching {
            com.squareup.moshi.Moshi.Builder().build()
                .adapter(com.sysadmindoc.alarmclock.data.local.entity.AlarmConfigurationSnapshot::class.java)
                .fromJson(session.configurationSnapshotJson)
        }.getOrNull()
    }

    private suspend fun scheduleCanonicalAutoEndIfNeeded(
        alarm: Alarm,
        startGen: AlarmGeneration,
        activeBridge: AlarmSessionRuntimeBridge,
        expectedOwnerLease: com.sysadmindoc.alarmclock.domain.session.ForegroundOwnerLease,
        session: AlarmSessionEntity?
    ) {
        autoSilenceJob?.cancel()
        autoSilenceJob = null
        val targetSession = session ?: currentCanonicalSession ?: return
        if (targetSession.sessionState != AlarmSessionState.FIRING.name) return
        if (targetSession.fgTimerState != "RUNNING") return

        val snapshot = parseSnapshotFromSession(targetSession)
        val isQuick = alarm.isQuickAlarm ||
            targetSession.originKind.equals("QUICK", ignoreCase = true) ||
            snapshot?.kind == "QUICK"
        val budgetMinutes = if (snapshot != null) {
            if (isQuick) snapshot.quickAutoSilenceMinutes else snapshot.autoSilenceMinutes
        } else {
            preferencesManager.getCurrentSettings().autoSilenceMinutes
        }
        if (budgetMinutes <= 0) return

        val (_, nowElapsed, nowBoot) = resolveCanonicalClockAndBoot()
        if (nowBoot <= 0L ||
            targetSession.fgSegmentBootCount != nowBoot ||
            targetSession.fgSegmentStartElapsedMs < 0L ||
            nowElapsed < targetSession.fgSegmentStartElapsedMs
        ) {
            return
        }
        val budgetMs = budgetMinutes.toLong() * 60_000L
        val currentTotalElapsed = targetSession.fgAccumulatedElapsedMs +
            (nowElapsed - targetSession.fgSegmentStartElapsedMs)
        var remainingMs = (budgetMs - currentTotalElapsed).coerceAtLeast(0L)

        autoSilenceJob = serviceScope.launch {
            var prematureRetries = 0
            while (true) {
                if (remainingMs > 0L) {
                    kotlinx.coroutines.delay(remainingMs)
                }
                var shouldRetry = false
                activeServiceMutex.withLock {
                    if (currentCanonicalOwnerLease != expectedOwnerLease ||
                        !isActiveCanonicalOwner(startGen, activeBridge, expectedOwnerLease)
                    ) {
                        return@withLock
                    }
                    val activeSession = resolveCanonicalTargetSession(
                        activeBridge = activeBridge,
                        incomingGen = startGen
                    )?.takeIf { it.sessionId == expectedOwnerLease.sessionId } ?: return@withLock
                    if (activeSession.sessionState != AlarmSessionState.FIRING.name ||
                        activeSession.fgTimerState != "RUNNING"
                    ) {
                        return@withLock
                    }
                    val (nowWallMs, elapsedMs, bootCount) = resolveCanonicalClockAndBoot()
                    if (nowWallMs <= 0L || elapsedMs < 0L || bootCount <= 0L ||
                        activeSession.fgSegmentBootCount != bootCount ||
                        activeSession.fgSegmentStartElapsedMs < 0L ||
                        elapsedMs < activeSession.fgSegmentStartElapsedMs
                    ) {
                        return@withLock
                    }
                    val totalElapsed = activeSession.fgAccumulatedElapsedMs +
                        (elapsedMs - activeSession.fgSegmentStartElapsedMs)
                    if (totalElapsed < budgetMs) {
                        if (prematureRetries < 3) {
                            prematureRetries++
                            remainingMs = (budgetMs - totalElapsed).coerceAtLeast(50L)
                            shouldRetry = true
                        }
                        return@withLock
                    }

                    testOnBridgeBoundaryChecked?.invoke(BridgeAction.AUTO_END_TIMEOUT, true)
                    val timeoutOutcome = activeBridge.onAutoEndTimeout(
                        BridgeTerminalRequest(
                            sessionId = activeSession.sessionId,
                            expectedVersion = activeSession.sessionVersion,
                            expectedState = activeSession.sessionState,
                            expectedAdmissionKey = activeSession.admissionKey,
                            expectedGeneration = activeSession.generation,
                            expectedRevision = activeSession.revision,
                            nowWallClockMs = nowWallMs,
                            elapsedRealtimeMs = elapsedMs,
                            bootCount = bootCount,
                            expectedOwnerLease = expectedOwnerLease
                        )
                    )
                    if (timeoutOutcome is SessionBridgeOutcome.CanonicalResult &&
                        timeoutOutcome.outcome is SessionTransitionOutcome.Success
                    ) {
                        completeCanonicalAutoEndOrAbsoluteTimeoutLocked(
                            activeBridge = activeBridge,
                            startGen = startGen,
                            committedSession = timeoutOutcome.outcome.session,
                            autoSilenceMinutes = budgetMinutes.toLong(),
                            isAutoEnd = true,
                            nowWallMs = nowWallMs,
                            elapsedMs = elapsedMs,
                            bootCount = bootCount
                        )
                        return@launch
                    }
                    val rejectReason = (timeoutOutcome as? SessionBridgeOutcome.CanonicalResult)
                        ?.let { it.outcome as? SessionTransitionOutcome.StaleEventRejected }
                        ?.reason
                    if (rejectReason == "PREMATURE_AUTO_END" && prematureRetries < 3) {
                        prematureRetries++
                        remainingMs = 100L
                        shouldRetry = true
                    }
                }
                if (!shouldRetry) break
            }
        }
    }

    private fun scheduleCanonicalAbsoluteTimeoutIfNeeded(
        startGen: AlarmGeneration,
        activeBridge: AlarmSessionRuntimeBridge,
        expectedOwnerLease: com.sysadmindoc.alarmclock.domain.session.ForegroundOwnerLease,
        session: AlarmSessionEntity?
    ) {
        absoluteTimeoutJob?.cancel()
        absoluteTimeoutJob = null
        val targetSession = session ?: currentCanonicalSession ?: return
        if (targetSession.sessionState != AlarmSessionState.FIRING.name) return

        val (initialWall, initialElapsed, initialBoot) = resolveCanonicalClockAndBoot()
        val remainingElapsed = if (initialBoot > 0L &&
            targetSession.bootCount == initialBoot &&
            targetSession.createdElapsedRealtimeMs >= 0L &&
            initialElapsed >= targetSession.createdElapsedRealtimeMs
        ) {
            (targetSession.createdElapsedRealtimeMs + 18_000_000L - initialElapsed).coerceAtLeast(0L)
        } else {
            null
        }
        val remainingWall = if (targetSession.absoluteDeadlineEpochMs > 0L && initialWall > 0L) {
            (targetSession.absoluteDeadlineEpochMs - initialWall).coerceAtLeast(0L)
        } else {
            null
        }
        var waitMs = minOf(
            remainingElapsed ?: Long.MAX_VALUE,
            remainingWall ?: Long.MAX_VALUE
        ).let { if (it == Long.MAX_VALUE) 18_000_000L else it }

        absoluteTimeoutJob = serviceScope.launch {
            var prematureRetries = 0
            while (true) {
                if (waitMs > 0L) {
                    kotlinx.coroutines.delay(waitMs)
                }
                var shouldRetry = false
                activeServiceMutex.withLock {
                    if (currentCanonicalOwnerLease != expectedOwnerLease ||
                        !isActiveCanonicalOwner(startGen, activeBridge, expectedOwnerLease)
                    ) {
                        return@withLock
                    }
                    val activeSession = resolveCanonicalTargetSession(
                        activeBridge = activeBridge,
                        incomingGen = startGen
                    )?.takeIf { it.sessionId == expectedOwnerLease.sessionId } ?: return@withLock
                    if (activeSession.sessionState != AlarmSessionState.FIRING.name) {
                        return@withLock
                    }
                    val (nowWallMs, elapsedMs, bootCount) = resolveCanonicalClockAndBoot()
                    if (nowWallMs <= 0L || elapsedMs < 0L || bootCount <= 0L) {
                        return@withLock
                    }
                    val monotonicRem = if (activeSession.bootCount == bootCount &&
                        activeSession.createdElapsedRealtimeMs >= 0L &&
                        elapsedMs >= activeSession.createdElapsedRealtimeMs
                    ) {
                        (activeSession.createdElapsedRealtimeMs + 18_000_000L - elapsedMs).coerceAtLeast(0L)
                    } else {
                        Long.MAX_VALUE
                    }
                    val wallRem = if (activeSession.absoluteDeadlineEpochMs > 0L) {
                        (activeSession.absoluteDeadlineEpochMs - nowWallMs).coerceAtLeast(0L)
                    } else {
                        Long.MAX_VALUE
                    }
                    val minRem = minOf(monotonicRem, wallRem)
                    if (minRem > 0L && minRem != Long.MAX_VALUE) {
                        if (prematureRetries < 3) {
                            prematureRetries++
                            waitMs = minRem.coerceAtLeast(50L)
                            shouldRetry = true
                        }
                        return@withLock
                    }

                    testOnBridgeBoundaryChecked?.invoke(BridgeAction.ABSOLUTE_TIMEOUT, true)
                    val timeoutOutcome = activeBridge.onAbsoluteTimeout(
                        request = BridgeTerminalRequest(
                            sessionId = activeSession.sessionId,
                            expectedVersion = activeSession.sessionVersion,
                            expectedState = activeSession.sessionState,
                            expectedAdmissionKey = activeSession.admissionKey,
                            expectedGeneration = activeSession.generation,
                            expectedRevision = activeSession.revision,
                            nowWallClockMs = nowWallMs,
                            elapsedRealtimeMs = elapsedMs,
                            bootCount = bootCount,
                            expectedOwnerLease = expectedOwnerLease
                        ),
                        reason = "ABSOLUTE_TIMEOUT"
                    )
                    if (timeoutOutcome is SessionBridgeOutcome.CanonicalResult &&
                        timeoutOutcome.outcome is SessionTransitionOutcome.Success
                    ) {
                        completeCanonicalAutoEndOrAbsoluteTimeoutLocked(
                            activeBridge = activeBridge,
                            startGen = startGen,
                            committedSession = timeoutOutcome.outcome.session,
                            autoSilenceMinutes = 300L,
                            isAutoEnd = false,
                            nowWallMs = nowWallMs,
                            elapsedMs = elapsedMs,
                            bootCount = bootCount
                        )
                        return@launch
                    }
                }
                if (!shouldRetry) break
            }
        }
    }

    private suspend fun completeCanonicalAutoEndOrAbsoluteTimeoutLocked(
        activeBridge: AlarmSessionRuntimeBridge,
        startGen: AlarmGeneration,
        committedSession: AlarmSessionEntity,
        autoSilenceMinutes: Long,
        isAutoEnd: Boolean,
        nowWallMs: Long,
        elapsedMs: Long,
        bootCount: Long
    ) {
        withContext(NonCancellable) {
            if (isAutoEnd) {
                absoluteTimeoutJob?.cancel()
                absoluteTimeoutJob = null
            } else {
                autoSilenceJob?.cancel()
                autoSilenceJob = null
            }
            val missedAlarm = repository.getById(startGen.alarmId)?.sanitized()
            if (missedAlarm != null) {
                eventRepository.record(
                    AlarmFireDismissContract.alarmEvent(
                        alarm = missedAlarm,
                        scheduledAt = committedSession.canonicalBaseTriggerMs,
                        firedAt = alarmFiredAt,
                        action = com.sysadmindoc.alarmclock.data.local.entity.AlarmEvent.ACTION_MISSED,
                        actionAt = nowWallMs,
                        snoozeCount = currentSnoozeCount
                    )
                )
                recordIncident(
                    type = AlarmIncidentEvent.TYPE_AUTO_SILENCE,
                    status = AlarmIncidentEvent.STATUS_SUCCEEDED,
                    reasonCode = if (isAutoEnd) {
                        "AUTO_SILENCED_AFTER_${autoSilenceMinutes}_MINUTES"
                    } else {
                        "ABSOLUTE_TIMEOUT_5H"
                    },
                    source = "AlarmService",
                    alarmId = startGen.alarmId,
                    fireId = startGen.fireId,
                    scheduledAt = startGen.scheduledAt
                )
                webhookService.fireAsync(
                    event = WebhookEvent.AlarmMissed,
                    alarmId = missedAlarm.id,
                    label = missedAlarm.label,
                    timeFormatted = wireAlarmTime(missedAlarm),
                    scheduledForMillis = startGen.scheduledAt,
                    fireId = startGen.fireId
                )
                AlarmBroadcastContract.send(
                    this@AlarmService,
                    AlarmBroadcastContract.ACTION_ALARM_MISSED,
                    alarmId = missedAlarm.id,
                    label = missedAlarm.label,
                    displayTime = wireAlarmTime(missedAlarm),
                    fireId = startGen.fireId
                )
                showMissedNotification(missedAlarm, autoSilenceMinutes)
            }

            val priorCanonicalOriginKind = currentCanonicalSession?.originKind
            val refireAtSilence = currentWakeConfirmRefireCount
            markActionUiClosing(startGen, if (isAutoEnd) "AUTO_SILENCED" else "ABSOLUTE_TIMEOUT")
            clearFallbackPosted(startGen)
            cancelGuardianWork(startGen.alarmId, startGen.scheduledAt)
            clearAlarmRuntimeState(startGen.alarmId)
            currentCanonicalSession = null
            currentCanonicalOwnerLease = null
            publishCanonicalEnvelope()
            currentWakeConfirmRefireCount = 0
            currentSnoozeCount = 0
            currentAlarmId = -1
            currentScheduledAt = 0L
            currentFireId = ""
            currentAlarmDbGeneration = 0
            isCurrentStartSnoozeRefire = false
            lastForegroundFsiGen = null

            val activeNonceAtSilence = currentActiveNonce
            val unlockedNonceAtSilence = currentUnlockedClaimNonce
            retireTerminalClaimOnAction(
                key = OutputOccurrenceKey(startGen.alarmId, startGen.scheduledAt, refireAtSilence),
                outcome = LegacyTerminalOutcome.CONSUMED_AUTO_SILENCED,
                activeNonce = activeNonceAtSilence,
                unlockedNonce = unlockedNonceAtSilence,
                wakeConfirm = null,
                canonicalSessionWitness = committedSession
            )
            currentActiveNonce = null
            currentClaimNonce = null
            currentUnlockedClaimNonce = null
            updateActiveAlarm(null, targetGen = startGen)
            val isQuickTerminal = missedAlarm?.isQuickAlarm ?: priorCanonicalOriginKind.equals("QUICK", ignoreCase = true)
            if (isQuickTerminal) {
                markCompletedQuickBoundedLateIfPresent(
                    alarmId = startGen.alarmId,
                    triggerEpochMs = startGen.scheduledAt,
                    fireId = startGen.fireId,
                    sessionId = committedSession.sessionId,
                    incidentType = AlarmIncidentEvent.TYPE_AUTO_SILENCE
                )
                val quickDeleted = resolveQuickAlarmScheduler().deleteCompletedQuickIfIdentityMatches(
                    startGen.alarmId,
                    startGen.scheduledAt
                )
                if (!quickDeleted) {
                    recordIncident(
                        type = AlarmIncidentEvent.TYPE_AUTO_SILENCE,
                        status = AlarmIncidentEvent.STATUS_FAILED,
                        reasonCode = "QUICK_COMPLETED_CLEANUP_FAILED",
                        source = "AlarmService",
                        alarmId = startGen.alarmId,
                        fireId = startGen.fireId,
                        scheduledAt = startGen.scheduledAt
                    )
                }
            } else {
                completeFiredOccurrence(startGen.alarmId, startGen)
            }
            wearNextAlarmBridge.publishAlarmIdle(startGen.alarmId)
            withContext(Dispatchers.Main.immediate) {
                stopAlarmPlayback(startGen)
                promoteNextCanonicalForegroundOrStop(
                    activeBridge = activeBridge,
                    endedAlarmId = startGen.alarmId
                )
            }
        }
    }

    /**
     * Completes the lifecycle of an alarm that was still ringing when a
     * different alarm's ACTION_START_ALARM preempted it: records the missed
     * outcome with the *preempted* fire's identifiers (the service fields
     * already hold the new alarm's) and re-arms the next occurrence.
     */
    private suspend fun finalizePreemptedAlarm(
        preemptedGen: AlarmGeneration,
        firedAt: Long,
        snoozeCount: Int
    ) {
        try {
            val alarmId = preemptedGen.alarmId
            val scheduledAt = preemptedGen.scheduledAt
            val fireId = preemptedGen.fireId

            if (!AlarmServiceCallbackPolicy.defaultTracker.markFinalized(preemptedGen)) {
                Log.i(TAG, "Skipping duplicate preemption finalization for $preemptedGen")
                return
            }
            // Canonical Session Bridge boundary (R3-P3-B): strictly OFF in production (no active writes)
            checkCanonicalSessionBridgeBoundary(BridgeAction.SUPERSEDE)

            val alarm = repository.getById(alarmId)?.sanitized()
            if (alarm != null) {
                recordEventAsync(
                    alarm = alarm,
                    scheduledAt = scheduledAt,
                    firedAt = firedAt,
                    action = AlarmEvent.ACTION_MISSED,
                    snoozeCount = snoozeCount
                )
            }
            alarmIncidentRepository.recordAsync(
                alarmId = alarmId,
                fireId = fireId.ifBlank { AlarmIncidentEvent.fireIdFor(alarmId, scheduledAt) },
                scheduledAt = scheduledAt,
                type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                status = AlarmIncidentEvent.STATUS_SUCCEEDED,
                reasonCode = "PREEMPTED_BY_OVERLAPPING_ALARM",
                source = "AlarmService"
            )
            withContext(Dispatchers.Main.immediate) {
                cancelGuardianWork(alarmId, scheduledAt)
                clearAlarmRuntimeState(alarmId)
                completeFiredOccurrence(alarmId, preemptedGen)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to finalize preempted alarm ${preemptedGen.alarmId}", e)
        }
    }

    private fun recordEventAsync(
        alarm: Alarm,
        scheduledAt: Long,
        firedAt: Long,
        action: String,
        snoozeCount: Int,
        challengeRetryCount: Int = 0,
        challengeSolveTimeMs: Long = 0L
    ) {
        val event = AlarmFireDismissContract.alarmEvent(
            alarm = alarm,
            scheduledAt = scheduledAt,
            firedAt = firedAt,
            action = action,
            actionAt = System.currentTimeMillis(),
            challengeRetryCount = challengeRetryCount,
            challengeSolveTimeMs = challengeSolveTimeMs,
            snoozeCount = snoozeCount
        )
        eventRepository.recordAsync(event)
    }

    private suspend fun recordEvent(
        alarm: Alarm,
        action: String,
        challengeRetryCount: Int = 0,
        challengeSolveTimeMs: Long = 0L
    ) {
        eventRepository.record(
            AlarmFireDismissContract.alarmEvent(
                alarm = alarm,
                scheduledAt = currentScheduledAt,
                firedAt = alarmFiredAt,
                action = action,
                actionAt = System.currentTimeMillis(),
                challengeRetryCount = challengeRetryCount,
                challengeSolveTimeMs = challengeSolveTimeMs,
                snoozeCount = currentSnoozeCount
            )
        )
    }

    private fun recordIncidentAsync(
        type: String,
        status: String,
        reasonCode: String,
        source: String,
        alarmId: Long = currentAlarmId,
        fireId: String = currentFireId,
        scheduledAt: Long = currentScheduledAt
    ) {
        if (alarmId <= 0L) return
        // Repository-owned scope: records issued right before stopSelf()
        // must not race serviceScope.cancel() in onDestroy().
        alarmIncidentRepository.recordAsync(
            alarmId = alarmId,
            fireId = fireId.ifBlank { AlarmIncidentEvent.fireIdFor(alarmId, scheduledAt) },
            scheduledAt = scheduledAt,
            type = type,
            status = status,
            reasonCode = reasonCode,
            source = source
        )
    }

    private suspend fun markCompletedQuickBoundedLateIfPresent(
        alarmId: Long,
        triggerEpochMs: Long,
        fireId: String,
        sessionId: String?,
        incidentType: String
    ) {
        val completedRes = withContext(Dispatchers.IO) {
            com.sysadmindoc.alarmclock.worker.QuickBoundedLateOutputStore.markCompletedIfPresent(
                context = this@AlarmService,
                alarmId = alarmId,
                triggerEpochMs = triggerEpochMs,
                fireId = fireId,
                sessionId = sessionId,
                nowWallMs = resolveCanonicalClockAndBoot().first
            )
        }
        when (completedRes) {
            is com.sysadmindoc.alarmclock.worker.QuickBoundedLateOutputStore.MutationResult.Committed -> Unit
            is com.sysadmindoc.alarmclock.worker.QuickBoundedLateOutputStore.MutationResult.Unchanged -> {
                val existing = completedRes.existing
                val clean = existing == null || (
                    (sessionId.isNullOrBlank() || existing.sessionId.isBlank() || existing.sessionId == sessionId) &&
                        existing.state == com.sysadmindoc.alarmclock.worker.QuickBoundedLateOutputStore.State.COMPLETED
                    )
                if (!clean) {
                    recordIncident(
                        type = incidentType,
                        status = AlarmIncidentEvent.STATUS_FAILED,
                        reasonCode = "QUICK_BOUNDED_LATE_COMPLETED_UNEXPECTED_STATE",
                        source = "AlarmService",
                        alarmId = alarmId,
                        fireId = fireId,
                        scheduledAt = triggerEpochMs
                    )
                }
            }
            is com.sysadmindoc.alarmclock.worker.QuickBoundedLateOutputStore.MutationResult.BlockedCorrupt,
            is com.sysadmindoc.alarmclock.worker.QuickBoundedLateOutputStore.MutationResult.BlockedUnsupportedSchema,
            is com.sysadmindoc.alarmclock.worker.QuickBoundedLateOutputStore.MutationResult.PersistenceFailed -> {
                recordIncident(
                    type = incidentType,
                    status = AlarmIncidentEvent.STATUS_FAILED,
                    reasonCode = "QUICK_BOUNDED_LATE_COMPLETED_PERSIST_FAILED",
                    source = "AlarmService",
                    alarmId = alarmId,
                    fireId = fireId,
                    scheduledAt = triggerEpochMs
                )
            }
        }
    }

    /** Like [recordIncident], but without waiting. Each record follows the one before it in [records]. */
    private fun recordIncidentInOrder(records: MutableList<Job>, type: String, status: String, reasonCode: String, source: String) {
        val alarmId = currentAlarmId
        val fireId = currentFireId
        val scheduledAt = currentScheduledAt
        if (alarmId <= 0L) return
        val eventAt = System.currentTimeMillis()
        val previous = records.lastOrNull()
        records += serviceScope.launch {
            previous?.join()
            alarmIncidentRepository.record(
                alarmId = alarmId,
                fireId = fireId.ifBlank { AlarmIncidentEvent.fireIdFor(alarmId, scheduledAt) },
                scheduledAt = scheduledAt,
                eventAt = eventAt,
                type = type,
                status = status,
                reasonCode = reasonCode,
                source = source
            )
        }
    }

    private suspend fun recordIncident(
        type: String,
        status: String,
        reasonCode: String,
        source: String,
        alarmId: Long = currentAlarmId,
        fireId: String = currentFireId,
        scheduledAt: Long = currentScheduledAt
    ) {
        if (alarmId <= 0L) return
        alarmIncidentRepository.record(
            alarmId = alarmId,
            fireId = fireId.ifBlank { AlarmIncidentEvent.fireIdFor(alarmId, scheduledAt) },
            scheduledAt = scheduledAt,
            type = type,
            status = status,
            reasonCode = reasonCode,
            source = source
        )
    }

    private fun readPersistedSnoozeCount(alarmId: Long): Int =
        AlarmRuntimeState.snoozeCount(this, alarmId)

    private fun persistSnoozeCount(alarmId: Long, count: Int) =
        AlarmRuntimeState.setSnoozeCount(this, alarmId, count)

    private fun clearAlarmRuntimeState(alarmId: Long) =
        AlarmRuntimeState.clear(this, alarmId)

    /**
     * Occurrence-scoped Guardian cancellation. Cancels the occurrence-bound
     * unique work (when [scheduledAt] > 0) and any pre-containment legacy
     * `"guardian_$alarmId"` work, without using tag-wide sweeps so a newer
     * valid occurrence on the same [alarmId] is never cancelled.
     */
    private fun cancelGuardianWork(alarmId: Long, scheduledAt: Long) {
        if (alarmId <= 0L) return
        val wm = try {
            WorkManager.getInstance(applicationContext)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to obtain WorkManager for Guardian cancel (alarmId=$alarmId, scheduledAt=$scheduledAt)", e)
            recordIncidentAsync(
                type = com.sysadmindoc.alarmclock.worker.GuardianWorker.INCIDENT_TYPE_GUARDIAN,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "GUARDIAN_CANCEL_WORKMANAGER_UNAVAILABLE",
                source = "AlarmService",
                alarmId = alarmId,
                scheduledAt = scheduledAt.coerceAtLeast(0L)
            )
            return
        }
        if (resolveRouteAuthority().isOwnerRouteActive()) {
            val matchingKeys = activeOwnerOrigins.keys.filter { gen ->
                gen.alarmId == alarmId && (scheduledAt <= 0L || gen.scheduledAt == scheduledAt)
            }
            for (gen in matchingKeys) {
                val origin = activeOwnerOrigins[gen] ?: continue
                try {
                    wm.cancelUniqueWork(origin.forWorkType(SupportingWorkType.GUARDIAN).ownerUniqueName())
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to cancel Owner Guardian work for alarmId=$alarmId scheduledAt=${gen.scheduledAt}", e)
                    recordIncidentAsync(
                        type = com.sysadmindoc.alarmclock.worker.GuardianWorker.INCIDENT_TYPE_GUARDIAN,
                        status = AlarmIncidentEvent.STATUS_FAILED,
                        reasonCode = "GUARDIAN_OWNER_CANCEL_FAILED_${e.javaClass.simpleName}",
                        source = "AlarmService",
                        alarmId = alarmId,
                        scheduledAt = gen.scheduledAt
                    )
                }
            }
            return
        }
        if (scheduledAt > 0L) {
            try {
                wm.cancelUniqueWork(
                    OwnerWorkIdentity.occurrenceUniqueName(
                        alarmId,
                        scheduledAt,
                        SupportingWorkType.GUARDIAN
                    )
                )
            } catch (e: Exception) {
                Log.w(TAG, "Failed to cancel occurrence Guardian work for alarmId=$alarmId scheduledAt=$scheduledAt", e)
                recordIncidentAsync(
                    type = com.sysadmindoc.alarmclock.worker.GuardianWorker.INCIDENT_TYPE_GUARDIAN,
                    status = AlarmIncidentEvent.STATUS_FAILED,
                    reasonCode = "GUARDIAN_OCCURRENCE_CANCEL_FAILED_${e.javaClass.simpleName}",
                    source = "AlarmService",
                    alarmId = alarmId,
                    scheduledAt = scheduledAt
                )
            }
        }
        try {
            wm.cancelUniqueWork(
                OwnerWorkIdentity.legacyUniqueName(alarmId, SupportingWorkType.GUARDIAN)
            )
        } catch (e: Exception) {
            Log.w(TAG, "Failed to cancel legacy Guardian work for alarmId=$alarmId", e)
            recordIncidentAsync(
                type = com.sysadmindoc.alarmclock.worker.GuardianWorker.INCIDENT_TYPE_GUARDIAN,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "GUARDIAN_LEGACY_CANCEL_FAILED_${e.javaClass.simpleName}",
                source = "AlarmService",
                alarmId = alarmId,
                scheduledAt = scheduledAt.coerceAtLeast(0L)
            )
        }
    }

    private fun showMissedNotification(alarm: Alarm, autoSilenceMinutes: Long = DEFAULT_AUTO_SILENCE_MINUTES) {
        val nm = getSystemService(NotificationManager::class.java)
        val timeStr = displayAlarmTime(alarm)
        val label = AlarmPublicText.requiredAlarmLabel(
            label = alarm.label,
            hideLabel = preferencesManager.shouldHideLabelsOnPublicSurfaces()
        )

        val notification = NotificationCompat.Builder(this, CHANNEL_MISSED)
            .setSmallIcon(R.drawable.ic_alarm)
            .setContentTitle(getString(R.string.notif_missed_title))
            .setContentText(
                getString(
                    R.string.notif_missed_auto_silenced,
                    label,
                    timeStr,
                    autoSilenceMinutes
                )
            )
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .build()
        nm.notify(MISSED_NOTIFICATION_ID, notification)
    }

    private fun startFlashlightStrobe(
        plan: AlarmFlashlightStrobePlan,
        startGen: AlarmGeneration,
        expectedDeliveryEpoch: Long,
        activeBridge: AlarmSessionRuntimeBridge? = null,
        expectedOwnerLease: com.sysadmindoc.alarmclock.domain.session.ForegroundOwnerLease? = null
    ) {
        try {
            val cameraManager = getSystemService(Context.CAMERA_SERVICE) as android.hardware.camera2.CameraManager
            val cameraId = cameraManager.cameraIdList.firstOrNull() ?: return
            flashlightJob = serviceScope.launch {
                try {
                    while (
                        isActive &&
                        isDeliveryEpochCurrent(expectedDeliveryEpoch, startGen) &&
                        isPlaybackOwnerStillCurrent() &&
                        isActiveCanonicalOwner(startGen, activeBridge, expectedOwnerLease)
                    ) {
                        try {
                            if (!isDeliveryEpochCurrent(expectedDeliveryEpoch, startGen) ||
                                !isPlaybackOwnerStillCurrent() ||
                                !isActiveCanonicalOwner(startGen, activeBridge, expectedOwnerLease)
                            ) break
                            cameraManager.setTorchMode(cameraId, true)
                            delay(plan.onMillis)
                            if (!isDeliveryEpochCurrent(expectedDeliveryEpoch, startGen) ||
                                !isPlaybackOwnerStillCurrent() ||
                                !isActiveCanonicalOwner(startGen, activeBridge, expectedOwnerLease)
                            ) {
                                if (currentGeneration()?.matches(startGen) != false) {
                                    cameraManager.setTorchMode(cameraId, false)
                                }
                                break
                            }
                            cameraManager.setTorchMode(cameraId, false)
                            delay(plan.offMillis)
                        } catch (_: Exception) {
                            // Sensor access revoked mid-strobe (rare but possible
                            // when the user opens the Camera app during an alarm).
                            break
                        }
                    }
                } finally {
                    // v1.5.1: Always ensure the torch ends up OFF, even if the
                    // loop broke after a successful "on" call, unless a newer owner replaced us.
                    val activeGen = currentGeneration()
                    if (activeGen == null || activeGen.matches(startGen)) {
                        try { cameraManager.setTorchMode(cameraId, false) } catch (_: Exception) {}
                    }
                }
            }
        } catch (_: Exception) {}
    }

    private fun stopAlarmPlayback(targetGen: AlarmGeneration? = null) {
        val activeGen = currentGeneration()
        if (targetGen != null && activeGen != null && !activeGen.matches(targetGen)) {
            Log.i(TAG, "Ignoring stale stopAlarmPlayback for $targetGen; active generation is $activeGen")
            return
        }
        deliveryEpoch.incrementAndGet()
        shutdownAllActiveTts()
        testAudioStarted.set(false)
        testVibrationStarted.set(false)
        currentActiveNonce?.let { nonce ->
            val gen = targetGen ?: currentGeneration()
            if (gen != null) {
                val key = OutputOccurrenceKey(gen.alarmId, gen.scheduledAt, currentWakeConfirmRefireCount)
                getGate().arbiter.releaseIfMatches(key, nonce)
            }
        }
        invalidatePlaybackTokens()
        OnCallDndOverride.end(this)
        volumeJob?.cancel()
        volumeJob = null
        playbackWatchdogJob?.cancel()
        playbackWatchdogJob = null
        hapticOnlyJob?.cancel()
        hapticOnlyJob = null
        releaseAlarmMediaSession()
        restoreBackupSoundVolume(targetGen)
        flashlightJob?.cancel()
        flashlightJob = null
        try {
            val cm = getSystemService(Context.CAMERA_SERVICE) as android.hardware.camera2.CameraManager
            cm.cameraIdList.firstOrNull()?.let { cm.setTorchMode(it, false) }
        } catch (_: Exception) {}
        try {
            alarmPlayback?.stopAndRelease()
        } catch (_: Exception) { /* already released */ }
        alarmPlayback = null
        vibrator?.cancel()
        vibrator = null
        unregisterCallObserver()
        callMutedAudio = false
        challengeAudioDuckingActive = false
        challengeAudioDuckPercent = 35
        playbackRampGain = 1f
        backupSoundEscalated = false
    }

    /**
     * v1.11.2 (roadmap N2): Register the platform-appropriate call-state
     * observer so a ringing or in-progress phone call mutes the alarm audio
     * without tearing down the rest of the alarm session.
     *
     * Permission note: from Android 12 on, the telephony call state needs
     * `READ_PHONE_STATE`, which the app does not have. The audio mode tells
     * the same without a permission, except for an incoming call that makes
     * no ringing sound: that one mutes the alarm when it is answered.
     *
     * Failure modes (no TelephonyManager on tablets without telephony,
     * exceptions from stripped OEM builds, work-profile constraints)
     * are swallowed — the listener is best-effort and the alarm still rings.
     */
    private fun registerCallObserver() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (callModeListener != null) return
                val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                val listener = object : AudioManager.OnModeChangedListener {
                    override fun onModeChanged(mode: Int) {
                        // A late change must not reach the next alarm, which reads the mode itself.
                        if (callModeListener === this) applyCallStateMute(callStateOfAudioMode(mode))
                    }
                }
                callModeListener = listener
                audioManager.addOnModeChangedListener(mainExecutor, listener)
                applyCallStateMute(callStateOfAudioMode(audioManager.mode))
            } else {
                val telephony = getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager ?: return
                @Suppress("DEPRECATION")
                if (legacyPhoneStateListener != null) return
                @Suppress("DEPRECATION")
                val listener = object : PhoneStateListener() {
                    @Deprecated("Pre-API-31 fallback")
                    override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                        applyCallStateMute(state)
                    }
                }
                @Suppress("DEPRECATION")
                legacyPhoneStateListener = listener
                @Suppress("DEPRECATION")
                telephony.listen(listener, PhoneStateListener.LISTEN_CALL_STATE)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Call-state observer registration failed; alarm will not auto-mute on calls", e)
            callModeListener = null
            legacyPhoneStateListener = null
        }
    }

    private fun unregisterCallObserver() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            callModeListener?.let { listener ->
                try {
                    (getSystemService(Context.AUDIO_SERVICE) as AudioManager).removeOnModeChangedListener(listener)
                } catch (_: Exception) {}
            }
            callModeListener = null
        } else {
            val telephony = getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
            @Suppress("DEPRECATION")
            legacyPhoneStateListener?.let { listener ->
                try {
                    @Suppress("DEPRECATION")
                    telephony?.listen(listener, PhoneStateListener.LISTEN_NONE)
                } catch (_: Exception) {}
            }
            @Suppress("DEPRECATION")
            legacyPhoneStateListener = null
        }
    }

    /**
     * Phone calls only. `MODE_IN_COMMUNICATION` (app calls) is left out on purpose: an app that forgets to leave
     * that mode must not silence the alarm.
     */
    private fun callStateOfAudioMode(mode: Int): Int = when (mode) {
        AudioManager.MODE_RINGTONE -> TelephonyManager.CALL_STATE_RINGING
        AudioManager.MODE_IN_CALL -> TelephonyManager.CALL_STATE_OFFHOOK
        else -> TelephonyManager.CALL_STATE_IDLE
    }

    /**
     * Volume side-effect for a call-state change. Uses player-local volume
     * (per-player attenuation, 0..1) rather than touching the system
     * STREAM_ALARM volume so we don't fight the gradual-volume coroutine or
     * surprise the user post-call. Vibration is intentionally left alone —
     * tactile wake cues don't interrupt the call audio.
     * The state also counts while no player exists yet: every player start
     * reads it.
     */
    private fun applyCallStateMute(state: Int) {
        if (!isPlaybackOwnerStillCurrent()) return
        val onCall = state == TelephonyManager.CALL_STATE_OFFHOOK ||
            state == TelephonyManager.CALL_STATE_RINGING
        if (onCall && !callMutedAudio) {
            callMutedAudio = true
            applyPlaybackGain()
        } else if (!onCall && callMutedAudio) {
            callMutedAudio = false
            applyPlaybackGain()
        }
    }

    /** Muting during a call and ducking for a challenge also apply to the backup sound. */
    private fun currentPlaybackGain(rampGain: Float, alarmVolume: Int): Float = alarmPlaybackGain(
        callMuted = callMutedAudio,
        challengeDuckingActive = challengeAudioDuckingActive,
        challengeDuckPercent = challengeAudioDuckPercent,
        rampGain = if (backupSoundEscalated) 1f else rampGain,
        alarmVolume = if (backupSoundEscalated) 100 else alarmVolume
    )

    private fun applyPlaybackGain() {
        val gain = currentPlaybackGain(playbackRampGain, currentAlarmVolume)
        try { alarmPlayback?.setVolume(gain, gain) } catch (_: Exception) {}
    }

    override fun onDestroy() {
        isServiceDestroyed.set(true)
        deliveryEpoch.incrementAndGet()
        shutdownAllActiveTts()
        try {
            coldStartClaimedGenerations.clear()
            val destroyGen = currentGeneration()
            autoSilenceJob?.cancel()
            autoSilenceJob = null
            absoluteTimeoutJob?.cancel()
            absoluteTimeoutJob = null
            backupSoundJob?.cancel()
            flashlightJob?.cancel()
            val destroyLease = currentCanonicalOwnerLease
            if (currentAlarmId > 0L && currentScheduledAt > 0L) {
                val destroyKey = OutputOccurrenceKey(
                    alarmId = currentAlarmId,
                    scheduledAt = currentScheduledAt,
                    refireCount = currentWakeConfirmRefireCount
                )
                if (getGate().isEnabled || currentActiveNonce != null || currentClaimNonce != null) {
                    com.sysadmindoc.alarmclock.directboot.DirectBootLegacyClaimStore.markActiveClaimUnknownOnDestroy(
                        context = this,
                        key = destroyKey,
                        keyName = com.sysadmindoc.alarmclock.directboot.DirectBootLegacyClaimStore.KEY_LEGACY_CLAIM_STORE_PAYLOAD
                    )
                    currentActiveNonce?.let { nonce ->
                        getGate().arbiter.releaseIfMatches(destroyKey, nonce)
                    }
                    currentActiveNonce = null
                    currentClaimNonce = null
                }
                if (currentUnlockedClaimNonce != null) {
                    com.sysadmindoc.alarmclock.directboot.DirectBootLegacyClaimStore.markActiveClaimUnknownOnDestroy(
                        context = this,
                        key = destroyKey,
                        keyName = com.sysadmindoc.alarmclock.directboot.DirectBootLegacyClaimStore.KEY_UNLOCKED_LEGACY_CLAIM
                    )
                    currentUnlockedClaimNonce = null
                }
            }
            currentCanonicalSession = null
            currentCanonicalOwnerLease = null
            publishCanonicalEnvelope()
            resolveActiveSessionBridge()?.releaseOwnerLeaseOnServiceDestroy(destroyLease, serviceInstanceToken)
            stopAlarmPlayback(destroyGen)
        } finally {
            releaseWakeLockSafely()
            serviceScope.cancel()
            super.onDestroy()
        }
    }

}
