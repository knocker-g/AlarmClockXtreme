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
import android.telephony.TelephonyCallback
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
import com.sysadmindoc.alarmclock.worker.WakeConfirmOccurrenceStore
import com.sysadmindoc.alarmclock.worker.WakeConfirmWorker
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.*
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

    companion object {
        const val ACTION_START_ALARM = "com.sysadmindoc.alarmclock.START_ALARM"
        const val ACTION_SNOOZE = "com.sysadmindoc.alarmclock.SNOOZE"
        const val ACTION_DISMISS = "com.sysadmindoc.alarmclock.DISMISS"
        const val ACTION_SET_CHALLENGE_DUCKING =
            "com.sysadmindoc.alarmclock.SET_CHALLENGE_DUCKING"
        const val EXTRA_CLAIM_NONCE = "claim_nonce"
        const val EXTRA_UNLOCKED_CLAIM_NONCE = "unlocked_claim_nonce"
        const val EXTRA_CUSTOM_SNOOZE_MINUTES = "custom_snooze_minutes"
        const val EXTRA_SNOOZE_UNTIL_MILLIS = "snooze_until_millis"
        const val EXTRA_CHALLENGE_RETRY_COUNT = "challenge_retry_count"
        const val EXTRA_CHALLENGE_SOLVE_TIME_MS = "challenge_solve_time_ms"
        const val EXTRA_WAKE_CONFIRM_REFIRE_COUNT = "wake_confirm_refire_count"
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
        const val DEFAULT_AUTO_SILENCE_MINUTES = 10L
        // Grace period for a Media3 player to actually start before we assume it
        // stalled and fall back to the default tone.
        private const val PLAYBACK_START_TIMEOUT_MS = 8_000L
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

        internal fun markActionUiClosing(gen: AlarmGeneration?, reason: String) {
            if (gen == null || !gen.isValid) return
            uiSuppressedGenerations[gen] = reason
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

        internal fun shouldRejectFiringUiLaunch(
            alarmId: Long,
            scheduledAt: Long,
            fireId: String,
            incomingState: String?
        ): String? {
            if (alarmId <= 0L) return "INVALID_ALARM_ID"
            if (!incomingState.isNullOrBlank() && incomingState != "FIRING") {
                return "NON_FIRING_INCOMING_STATE_$incomingState"
            }
            val gen = if (scheduledAt > 0L && fireId.isNotBlank()) {
                AlarmGeneration(alarmId, scheduledAt, fireId)
            } else {
                null
            }
            if (gen != null) {
                if (isUiSuppressedForGeneration(gen)) {
                    return "UI_SUPPRESSED_FOR_GENERATION"
                }
                if (AlarmServiceCallbackPolicy.defaultTracker.isFinalized(gen)) {
                    return "GENERATION_ALREADY_FINALIZED"
                }
            }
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
            return null
        }

        /**
         * v1.5.1: Live-alarm state surfaced to [MissedAlarmUnlockReceiver] and
         * [MainActivity] so they can detect a firing alarm. AtomicReference
         * ensures readers always see a consistent triplet — the previous three
         * separate @Volatile fields could tear across concurrent reads.
         */
        @JvmField
        internal val activeAlarm = AtomicReference<ActiveAlarmSnapshot?>(null)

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
    private var alarmFiredAt: Long = 0
    private var lastForegroundFsiGen: AlarmGeneration? = null
    private var autoSilenceJob: Job? = null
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
    internal var testOnDismissActionCompletionLatch: CompletableDeferred<Unit>? = null
    @VisibleForTesting
    internal var testBeforeAudioStartHook: (suspend () -> Unit)? = null
    private val isServiceDestroyed = AtomicBoolean(false)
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
    private var telephonyCallback: TelephonyCallback? = null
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
        try {
        when (intent?.action) {
            ACTION_START_ALARM -> {
                val incomingGen = AlarmGeneration.fromStartIntent(intent)
                val currentGen = currentGeneration()
                val decision = AlarmServiceAdmissionPolicy.classifyStart(currentGen, incomingGen)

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
                        Log.i(TAG, "Duplicate identical ACTION_START_ALARM received for alarm $alarmId. Idempotently ignoring.")
                        recordIncidentAsync(
                            type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                            status = AlarmIncidentEvent.STATUS_SUCCEEDED,
                            reasonCode = "DUPLICATE_START_COMMAND_IGNORED",
                            source = "AlarmService"
                        )
                        stopSelfIfIdle(startId)
                        return START_NOT_STICKY
                    }
                    StartAdmissionDecision.REJECT_STALE -> {
                        val alarmId = incomingGen!!.alarmId
                        Log.w(TAG, "Rejecting stale ACTION_START_ALARM for alarm $alarmId")
                        recordIncidentAsync(
                            type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                            status = AlarmIncidentEvent.STATUS_FAILED,
                            reasonCode = "STALE_START_COMMAND_REJECTED",
                            source = "AlarmService"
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
                        currentAlarmId = alarmId
                        currentScheduledAt = scheduledAt
                        currentFireId = fireId
                        alarmFiredAt = System.currentTimeMillis()
                        clearUiSuppressionForNewStart(startGen)
                        updateActiveAlarm(ActiveAlarmSnapshot(
                            alarmId = alarmId,
                            scheduledAt = scheduledAt,
                            fireId = fireId,
                            firedAt = alarmFiredAt,
                            state = "FIRING"
                        ), targetGen = startGen)
                        currentSnoozeCount = readPersistedSnoozeCount(alarmId)
                        currentWakeConfirmRefireCount = intent.getIntExtra(
                            EXTRA_WAKE_CONFIRM_REFIRE_COUNT, 0
                        )
                        currentClaimNonce = intent.getStringExtra(EXTRA_CLAIM_NONCE)
                        currentUnlockedClaimNonce = intent.getStringExtra(EXTRA_UNLOCKED_CLAIM_NONCE)
                        val incomingRestoreEpoch = intent.getLongExtra(AlarmScheduler.EXTRA_RESTORE_EPOCH, 0L)
                        val incomingIsQuick: Boolean? = if (intent.hasExtra(AlarmScheduler.EXTRA_QUICK_ALARM)) {
                            intent.getBooleanExtra(AlarmScheduler.EXTRA_QUICK_ALARM, false)
                        } else {
                            null
                        }
                        recordIncidentAsync(
                            type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                            status = AlarmIncidentEvent.STATUS_RECEIVED,
                            reasonCode = "START_COMMAND_RECEIVED",
                            source = "AlarmService"
                        )
                        activateAlarmMediaSession("START_COMMAND")
                        startForegroundWithPlaceholder(startGen, alarmFiredAt)
                        serviceScope.launch(Dispatchers.Main.immediate) {
                            try {
                                startAlarm(startGen, incomingRestoreEpoch, incomingIsQuick)
                            } finally {
                                testStartAlarmCompletionLatch?.complete(Unit)
                            }
                        }
                    }
                }
            }
            ACTION_SNOOZE -> {
                val incomingGen = AlarmGeneration.fromActionIntent(intent)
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
                val currentGen = currentGeneration()
                val decision = AlarmServiceAdmissionPolicy.classifyAction(currentGen, incomingGen, false, null)
                val isTerminalOrSuppressed = incomingGen != null && (
                    AlarmServiceCallbackPolicy.defaultTracker.isFinalized(incomingGen) ||
                        isUiSuppressedForGeneration(incomingGen)
                    )
                if (decision == ActionAdmissionDecision.ADMIT_EXACT_MATCH && !isTerminalOrSuppressed) {
                    challengeAudioDuckingActive = intent.getBooleanExtra(
                        EXTRA_CHALLENGE_DUCKING_ACTIVE,
                        false
                    )
                    challengeAudioDuckPercent = intent.getIntExtra(
                        EXTRA_CHALLENGE_DUCK_PERCENT,
                        35
                    ).coerceIn(10, 80)
                    applyPlaybackGain()
                } else {
                    Log.i(
                        TAG,
                        "Rejecting ACTION_SET_CHALLENGE_DUCKING for $incomingGen (active generation is $currentGen, terminalOrSuppressed=$isTerminalOrSuppressed)"
                    )
                    stopSelfIfIdle(startId)
                    return START_NOT_STICKY
                }
            }
            ACTION_DISMISS -> {
                val incomingGen = AlarmGeneration.fromActionIntent(intent)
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

    private suspend fun retireTerminalClaimOnAction(
        key: OutputOccurrenceKey,
        outcome: LegacyTerminalOutcome,
        activeNonce: String?,
        unlockedNonce: String?,
        wakeConfirm: WakeConfirmLineage? = null
    ) {
        withContext(NonCancellable + Dispatchers.IO) {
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
                    )
                }
            } else if (!gate.isEnabled && !unlockedNonce.isNullOrBlank()) {
                com.sysadmindoc.alarmclock.directboot.DirectBootLegacyClaimStore.completeAndRetireUnlockedTerminal(
                    context = this@AlarmService,
                    key = key,
                    expectedNonce = unlockedNonce,
                    outcome = outcome
                )
            }
        }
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
            lastForegroundFsiGen = null
            currentActiveNonce = null
            currentClaimNonce = null
            currentUnlockedClaimNonce = null
            updateActiveAlarm(null, targetGen = startGen)
            releaseAlarmMediaSession()
            stopAlarmPlayback(startGen)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
            testOnStopSelfCalled?.invoke()
            stopSelf()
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
            lastForegroundFsiGen = null
            currentActiveNonce = null
            currentClaimNonce = null
            currentUnlockedClaimNonce = null
            updateActiveAlarm(null, targetGen = startGen)
            releaseAlarmMediaSession()
            stopAlarmPlayback(startGen)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
            testOnStopSelfCalled?.invoke()
            stopSelf()
        }
    }

    private suspend fun startAlarm(
        startGen: AlarmGeneration,
        incomingRestoreEpoch: Long = 0L,
        incomingIsQuick: Boolean? = null
    ) {
        val alarmId = startGen.alarmId
        if (currentGeneration()?.matches(startGen) != true) {
            Log.i(TAG, "Aborting startAlarm for $startGen: generation no longer current")
            return
        }

        SnoozeCountdownReceiver.cancel(this)
        // v1.5.1: Sanitise before any downstream logic touches the row. This
        // catches corrupt challengeType / vibrationPattern / specificDate /
        // ringtonePool entries so a bad backup restore or buggy older-version
        // write can't crash the firing path.
        val alarm = withContext(Dispatchers.IO) {
            repository.getById(alarmId)?.sanitized()
        } ?: run {
            recordIncident(
                type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "ALARM_ROW_MISSING",
                source = "AlarmService"
            )
            val current = currentGeneration()
            if (current != null && current.matches(startGen)) {
                val refireAtReject = currentWakeConfirmRefireCount
                val activeOrClaimNonce = currentActiveNonce ?: currentClaimNonce
                val unlockedNonce = currentUnlockedClaimNonce
                if (startGen.alarmId > 0L && startGen.scheduledAt > 0L) {
                    abortPreAudioClaimIfPresent(
                        key = OutputOccurrenceKey(startGen.alarmId, startGen.scheduledAt, refireAtReject),
                        activeNonce = activeOrClaimNonce,
                        unlockedNonce = unlockedNonce,
                        outcome = LegacyTerminalOutcome.REJECTED_NO_OUTPUT
                    )
                }
                clearFallbackPosted(startGen)
                clearAlarmRuntimeState(alarmId)
                currentWakeConfirmRefireCount = 0
                currentAlarmId = -1
                currentScheduledAt = 0L
                currentFireId = ""
                lastForegroundFsiGen = null
                currentActiveNonce = null
                currentClaimNonce = null
                currentUnlockedClaimNonce = null
                updateActiveAlarm(null, targetGen = startGen)
                releaseAlarmMediaSession()
                stopSelf()
            }
            return
        }

        if (currentGeneration()?.matches(startGen) != true) {
            Log.i(TAG, "Aborting startAlarm after DB fetch for $startGen: generation no longer current")
            return
        }

        if (currentWakeConfirmRefireCount !in 0..WakeConfirmWorker.MAX_REFIRES) {
            recordIncident(
                type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "WAKE_CONFIRM_REFIRE_OUT_OF_BOUNDS",
                source = "AlarmService"
            )
            val current = currentGeneration()
            if (current != null && current.matches(startGen)) {
                val refireAtReject = currentWakeConfirmRefireCount
                val activeOrClaimNonce = currentActiveNonce ?: currentClaimNonce
                val unlockedNonce = currentUnlockedClaimNonce
                if (startGen.alarmId > 0L && startGen.scheduledAt > 0L) {
                    abortPreAudioClaimIfPresent(
                        key = OutputOccurrenceKey(startGen.alarmId, startGen.scheduledAt, refireAtReject),
                        activeNonce = activeOrClaimNonce,
                        unlockedNonce = unlockedNonce,
                        outcome = LegacyTerminalOutcome.REJECTED_NO_OUTPUT
                    )
                }
                clearFallbackPosted(startGen)
                clearAlarmRuntimeState(alarmId)
                currentWakeConfirmRefireCount = 0
                currentAlarmId = -1
                currentScheduledAt = 0L
                currentFireId = ""
                lastForegroundFsiGen = null
                currentActiveNonce = null
                currentClaimNonce = null
                currentUnlockedClaimNonce = null
                updateActiveAlarm(null, targetGen = startGen)
                releaseAlarmMediaSession()
                stopSelf()
            }
            return
        }

        if (!alarm.isEnabled) {
            val oneShotRefireAuthorized = !alarm.isRecurringSchedule &&
                currentWakeConfirmRefireCount in 1..WakeConfirmWorker.MAX_REFIRES &&
                withContext(Dispatchers.IO) {
                    WakeConfirmOccurrenceStore.isRefireServiceStartAuthorized(
                        context = this@AlarmService,
                        alarmId = alarmId,
                        scheduledAt = startGen.scheduledAt,
                        refireCount = currentWakeConfirmRefireCount,
                        isRecurringSchedule = alarm.isRecurringSchedule
                    )
                }
            if (!oneShotRefireAuthorized) {
                recordIncident(
                    type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                    status = AlarmIncidentEvent.STATUS_FAILED,
                    reasonCode = "ALARM_DISABLED_START_REJECTED",
                    source = "AlarmService"
                )
                val current = currentGeneration()
                if (current != null && current.matches(startGen)) {
                    val refireAtReject = currentWakeConfirmRefireCount
                    val activeOrClaimNonce = currentActiveNonce ?: currentClaimNonce
                    val unlockedNonce = currentUnlockedClaimNonce
                    if (startGen.alarmId > 0L && startGen.scheduledAt > 0L) {
                        abortPreAudioClaimIfPresent(
                            key = OutputOccurrenceKey(startGen.alarmId, startGen.scheduledAt, refireAtReject),
                            activeNonce = activeOrClaimNonce,
                            unlockedNonce = unlockedNonce,
                            outcome = LegacyTerminalOutcome.REJECTED_NO_OUTPUT
                        )
                    }
                    clearFallbackPosted(startGen)
                    clearAlarmRuntimeState(alarmId)
                    currentWakeConfirmRefireCount = 0
                    currentAlarmId = -1
                    currentScheduledAt = 0L
                    currentFireId = ""
                    lastForegroundFsiGen = null
                    currentActiveNonce = null
                    currentClaimNonce = null
                    currentUnlockedClaimNonce = null
                    updateActiveAlarm(null, targetGen = startGen)
                    releaseAlarmMediaSession()
                    stopSelf()
                }
                return
            }
        }

        if (currentWakeConfirmRefireCount == 0) {
            val staleFireReason = withContext(Dispatchers.IO) {
                val diskState = com.sysadmindoc.alarmclock.data.backup.RestoreJournalCoordinator.readVerifiedDiskState(this@AlarmService)
                val metaEpoch = try {
                    repository.database.scheduleAuthorityDao().getMetaById(1)?.restoreEpoch ?: 0L
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    0L
                }
                when {
                    diskState is com.sysadmindoc.alarmclock.data.backup.JournalDiskState.InvalidOrBlocked ||
                        (diskState is com.sysadmindoc.alarmclock.data.backup.JournalDiskState.Verified &&
                            diskState.phase == com.sysadmindoc.alarmclock.data.backup.RestoreJournalCoordinator.PHASE_PREPARED) ->
                        "RESTORE_PREPARED_FENCE"
                    incomingIsQuick != null && incomingIsQuick != alarm.isQuickAlarm ->
                        "ALARM_KIND_MISMATCH"
                    incomingRestoreEpoch > 0L && metaEpoch > 0L && incomingRestoreEpoch != metaEpoch ->
                        "STALE_RESTORE_EPOCH"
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
            if (currentGeneration()?.matches(startGen) != true) {
                Log.i(TAG, "Aborting startAlarm after stale fire check for $startGen: generation no longer current")
                return
            }
            if (staleFireReason != null) {
                Log.w(TAG, "Rejecting stale startAlarm for $startGen: $staleFireReason")
                stopServiceForStaleFireRejection(startGen, staleFireReason)
                return
            }
        }

        if (currentGeneration()?.matches(startGen) != true) {
            Log.i(TAG, "Aborting startAlarm before delivery side effects for $startGen: generation no longer current")
            return
        }

        currentAlarmVolume = alarm.volume
        val settings = preferencesManager.getCurrentSettings()
        if (currentGeneration()?.matches(startGen) != true) {
            Log.i(TAG, "Aborting startAlarm after settings fetch for $startGen: generation no longer current")
            return
        }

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

        if (isServiceDestroyed.get() || currentGeneration()?.matches(startGen) != true) {
            abortPreAudioClaimIfPresent(claimKey, activeNonce, unlockedNonce)
            return
        }

        OnCallDndOverride.begin(this, settings.onCallModeEnabled)

        // v1.5.4: startForeground() was already called synchronously in
        // onStartCommand with a placeholder to satisfy Android 14+ timing.
        // Update the notification in-place with the fully-labelled version.
        val notification = buildAlarmNotification(alarm)
        if (isServiceDestroyed.get() || currentGeneration()?.matches(startGen) != true) {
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
            recordIncident(
                type = AlarmIncidentEvent.TYPE_NOTIFICATION,
                status = AlarmIncidentEvent.STATUS_SUCCEEDED,
                reasonCode = "ALARM_NOTIFICATION_POSTED",
                source = "AlarmService"
            )
        } catch (e: Exception) {
            // Service may already be foregrounded or the system may reject
            // an update during teardown; neither is fatal — the alarm still
            // plays and the firing Activity is launched below.
            recordIncident(
                type = AlarmIncidentEvent.TYPE_NOTIFICATION,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "ALARM_NOTIFICATION_FAILED_${e.javaClass.simpleName}",
                source = "AlarmService"
            )
        }

        if (isServiceDestroyed.get() || currentGeneration()?.matches(startGen) != true) {
            abortPreAudioClaimIfPresent(claimKey, activeNonce, unlockedNonce)
            return
        }

        val readiness = assessFiringUiReadiness(this)
        if (readiness != FiringUiReadinessReason.READY) {
            recordIncident(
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
                firedAt = alarmFiredAt
            )
            try {
                startActivity(firingIntent)
                recordIncident(
                    type = AlarmIncidentEvent.TYPE_ACTIVITY_LAUNCH,
                    status = AlarmIncidentEvent.STATUS_SUCCEEDED,
                    reasonCode = "FIRING_ACTIVITY_LAUNCHED",
                    source = "AlarmService"
                )
            } catch (e: Exception) {
                recordIncident(
                    type = AlarmIncidentEvent.TYPE_ACTIVITY_LAUNCH,
                    status = AlarmIncidentEvent.STATUS_FAILED,
                    reasonCode = "FIRING_ACTIVITY_FAILED_${e.javaClass.simpleName}",
                    source = "AlarmService"
                )
            }
        } else {
            recordIncident(
                type = AlarmIncidentEvent.TYPE_ACTIVITY_LAUNCH,
                status = AlarmIncidentEvent.STATUS_SUCCEEDED,
                reasonCode = "FIRING_ACTIVITY_FSI_POSTED",
                source = "AlarmService"
            )
        }

        testBeforeAudioStartHook?.invoke()
        if (isServiceDestroyed.get() || currentGeneration()?.matches(startGen) != true) {
            abortPreAudioClaimIfPresent(claimKey, activeNonce, unlockedNonce)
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
                    if (currentGeneration()?.matches(startGen) == true) {
                        if (gate.isEnabled && (activeNonce == null || gate.arbiter.activeHandle?.activeNonce != activeNonce)) {
                            Log.w(TAG, "Aborting delayed vibration: preemption occurred before vibration onset")
                            return@launch
                        }
                        startVibration(alarm)
                    }
                }
            } else {
                if (gate.isEnabled && (activeNonce == null || gate.arbiter.activeHandle?.activeNonce != activeNonce)) {
                    Log.w(TAG, "Aborting vibration: preemption occurred before vibration onset")
                    return
                }
                startVibration(alarm)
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

        // Auto-silence after timeout - records as missed
        val autoSilenceMinutes = settings.autoSilenceMinutes.toLong()
        if (autoSilenceMinutes > 0) {
            autoSilenceJob = serviceScope.launch {
                kotlinx.coroutines.delay(autoSilenceMinutes * 60 * 1000L)
                if (currentGeneration()?.matches(startGen) != true) return@launch
                val missedAlarm = repository.getById(alarmId)
                if (missedAlarm != null) {
                    // Once the auto-silence delay elapses the outcome IS "missed".
                    // A dismiss arriving at this exact instant can cancel
                    // serviceScope (onDestroy -> serviceScope.cancel()) and drop
                    // these writes half-finished. NonCancellable guarantees the
                    // missed event, incident, webhook, broadcast, notification,
                    // and repeat-missed state all land atomically before teardown.
                    withContext(NonCancellable) {
                        if (currentGeneration()?.matches(startGen) != true) return@withContext
                        recordEvent(missedAlarm, com.sysadmindoc.alarmclock.data.local.entity.AlarmEvent.ACTION_MISSED)
                        if (currentGeneration()?.matches(startGen) != true) return@withContext
                        recordIncident(
                            type = AlarmIncidentEvent.TYPE_AUTO_SILENCE,
                            status = AlarmIncidentEvent.STATUS_SUCCEEDED,
                            reasonCode = "AUTO_SILENCED_AFTER_${autoSilenceMinutes}_MINUTES",
                            source = "AlarmService",
                            alarmId = startGen.alarmId,
                            fireId = startGen.fireId,
                            scheduledAt = startGen.scheduledAt
                        )
                        if (currentGeneration()?.matches(startGen) != true) return@withContext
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
                if (currentGeneration()?.matches(startGen) == true) {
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
                    alarmScheduler.handleAlarmFired(alarmId, startGen.scheduledAt)
                    stopAlarmPlayback(startGen)
                    if (isForeground.compareAndSet(true, false)) {
                        stopForeground(STOP_FOREGROUND_REMOVE)
                    }
                    stopSelf()
                }
            }
        }

        // v1.2.0: Backup sound escalation
        if (alarm.backupSoundEnabled && !AlarmHapticController.usesMutedAlarmAudio(alarm)) {
            backupSoundJob = serviceScope.launch(Dispatchers.Main.immediate) {
                delay(alarm.backupSoundDelaySec * 1000L)
                if (currentGeneration()?.matches(startGen) != true) return@launch
                val audioManager = getSystemService(AUDIO_SERVICE) as? AudioManager ?: return@launch
                val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_ALARM)
                if (backupSoundOriginalAlarmVolume == null || backupSoundOriginalGeneration?.matches(startGen) != true) {
                    backupSoundOriginalAlarmVolume = audioManager.getStreamVolume(AudioManager.STREAM_ALARM)
                    backupSoundOriginalGeneration = startGen
                }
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
                playbackRampGain = 1f
                applyPlaybackGain()
            }
        }

        // v1.2.0: Flashlight strobe
        val flashingAllowed = com.sysadmindoc.alarmclock.util.MotionPolicy.allowsMotion(
            this,
            settings.reduceMotionAndFlashing
        )
        AlarmFlashlightController.strobePlan(alarm, flashingAllowed)?.let { plan ->
            startFlashlightStrobe(plan)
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
            if (stillCurrent &&
                startGen.isValid &&
                restoreEpoch > 0L &&
                validGeneration &&
                sanitisedGuardianPhone != null
            ) {
                val guardianDelay = alarm.guardianDelaySec.coerceAtLeast(30).toLong()
                val guardianData = workDataOf(
                    com.sysadmindoc.alarmclock.worker.GuardianWorker.KEY_ALARM_ID to alarm.id,
                    com.sysadmindoc.alarmclock.worker.GuardianWorker.KEY_SCHEDULED_AT to startGen.scheduledAt,
                    com.sysadmindoc.alarmclock.worker.GuardianWorker.KEY_ALARM_FIRE_ID to startGen.fireId,
                    com.sysadmindoc.alarmclock.worker.GuardianWorker.KEY_EXPECTED_GENERATION to (
                        if (!alarm.isQuickAlarm && alarm.generation > 0) alarm.generation else 0
                        ),
                    com.sysadmindoc.alarmclock.worker.GuardianWorker.KEY_EXPECTED_RESTORE_EPOCH to restoreEpoch,
                    com.sysadmindoc.alarmclock.worker.GuardianWorker.KEY_GUARDIAN_PHONE to sanitisedGuardianPhone,
                    com.sysadmindoc.alarmclock.worker.GuardianWorker.KEY_ALARM_LABEL to alarm.label
                )
                val guardianRequest = OneTimeWorkRequestBuilder<com.sysadmindoc.alarmclock.worker.GuardianWorker>()
                    .setInitialDelay(guardianDelay, TimeUnit.SECONDS)
                    .setInputData(guardianData)
                    .addTag(com.sysadmindoc.alarmclock.worker.GuardianWorker.alarmTag(alarm.id))
                    .build()
                WorkManager.getInstance(applicationContext).enqueueUniqueWork(
                    OwnerWorkIdentity.occurrenceUniqueName(
                        alarm.id,
                        startGen.scheduledAt,
                        SupportingWorkType.GUARDIAN
                    ),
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
    private fun startForegroundWithPlaceholder(startGen: AlarmGeneration, firedAtMillis: Long) {
        // compareAndSet ensures only one caller wins the foreground transition;
        // a concurrent ACTION_START_ALARM (rare but possible if the AlarmReceiver
        // re-fires while we're still tearing down) won't double-start.
        if (!isForeground.compareAndSet(false, true)) return
        try {
            val fullScreenPi = AlarmFireDismissContract.firingFullScreenPendingIntent(
                context = this,
                alarmId = startGen.alarmId,
                scheduledAt = startGen.scheduledAt,
                fireId = startGen.fireId,
                firedAt = firedAtMillis,
                kind = "fsi"
            )
            val placeholder = NotificationCompat.Builder(this, CHANNEL_ALARM)
                .setSmallIcon(R.drawable.ic_alarm)
                .setContentTitle(getString(R.string.notif_alarm_title))
                .setContentText(getString(R.string.notif_alarm_ringing))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_ALARM)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setFullScreenIntent(fullScreenPi, true)
                .setContentIntent(fullScreenPi)
                .setOngoing(true)
                .setAutoCancel(false)
                .build()
            startForeground(NOTIFICATION_ID, placeholder)
            lastForegroundFsiGen = startGen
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

    private fun buildAlarmNotification(alarm: Alarm): Notification {
        val fullScreenPi = AlarmFireDismissContract.firingFullScreenPendingIntent(
            context = this,
            alarmId = alarm.id,
            scheduledAt = currentScheduledAt,
            fireId = currentFireId,
            firedAt = alarmFiredAt,
            kind = "fsi"
        )
        val snoozePi = AlarmFireDismissContract.snoozeActionPendingIntent(
            context = this,
            alarmId = alarm.id,
            scheduledAt = currentScheduledAt,
            fireId = currentFireId,
            firedAt = alarmFiredAt
        )
        val dismissPi = AlarmFireDismissContract.dismissActionPendingIntent(
            context = this,
            alarmId = alarm.id,
            scheduledAt = currentScheduledAt,
            fireId = currentFireId,
            firedAt = alarmFiredAt
        )

        val timeText = displayAlarmTime(alarm)
        val hideLabel = preferencesManager.shouldHideLabelsOnPublicSurfaces()
        val sameOccurrencePlaceholder = lastForegroundFsiGen?.matches(currentGeneration()) == true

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
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setFullScreenIntent(fullScreenPi, true)
            .setContentIntent(fullScreenPi)
            .setOnlyAlertOnce(sameOccurrencePlaceholder)
            .setOngoing(true)
            .setAutoCancel(false)
            .apply {
                // Dropped once a challenge alarm has spent its snooze cap, so
                // the notification cannot offer a way out the screen refuses.
                if (SnoozeCapPolicy.canSnooze(alarm, currentSnoozeCount)) {
                    addAction(
                        R.drawable.ic_alarm,
                        getString(R.string.notif_snooze_action, alarm.snoozeDurationMinutes),
                        snoozePi
                    )
                }
                // An alarm that gates dismissal behind a challenge or a location
                // must not hand out a one-tap Dismiss from the shade: that
                // skipped the gate entirely. Tapping the notification opens the
                // firing screen, which is where the gate (and its accessibility
                // bypass timer) lives, so the alarm can always still be stopped.
                if (!SnoozeCapPolicy.hasDismissGate(alarm)) {
                    addAction(
                        R.drawable.ic_alarm,
                        getString(R.string.notif_dismiss_action),
                        dismissPi
                    )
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

        startMedia3Tone(alarm, uri, startGen)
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
                initialVolume = alarmPlaybackGain(
                    callMuted = callMutedAudio,
                    challengeDuckingActive = challengeAudioDuckingActive,
                    challengeDuckPercent = challengeAudioDuckPercent,
                    rampGain = 1f,
                    alarmVolume = alarm.volume
                ),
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
            val initialVolume = when {
                fadeInMs > 0 -> 0f
                else -> alarmPlaybackGain(
                    callMuted = callMutedAudio,
                    challengeDuckingActive = challengeAudioDuckingActive,
                    challengeDuckPercent = challengeAudioDuckPercent,
                    rampGain = 1f,
                    alarmVolume = alarm.volume
                )
            }
            playbackRampGain = if (fadeInMs > 0) 0f else 1f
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
                backupSoundOriginalAlarmVolume = audioManager.getStreamVolume(AudioManager.STREAM_ALARM)
                backupSoundOriginalGeneration = targetGen
            }
            val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_ALARM)
            val targetVol = (maxVol * alarm.volume / 100f).toInt().coerceIn(1, maxVol)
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
                            val initialGain = alarmPlaybackGain(
                                callMuted = callMutedAudio,
                                challengeDuckingActive = challengeAudioDuckingActive,
                                challengeDuckPercent = challengeAudioDuckPercent,
                                rampGain = playbackRampGain,
                                alarmVolume = alarm.volume
                            )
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
                                val gain = alarmPlaybackGain(
                                    callMuted = callMutedAudio,
                                    challengeDuckingActive = challengeAudioDuckingActive,
                                    challengeDuckPercent = challengeAudioDuckPercent,
                                    rampGain = playbackRampGain,
                                    alarmVolume = alarm.volume
                                )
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

    private fun startVibration(alarm: Alarm) {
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
            startHapticOnlyCompositionLoop()
        ) {
            return
        }

        val waveform = AlarmHapticController.waveform(alarm)

        val vibrationAttributes = alarmVibrationAttributes()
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

    private fun startHapticOnlyCompositionLoop(): Boolean {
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
            while (isActive) {
                val effect = VibrationEffect.startComposition()
                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, 0.35f)
                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, 0.55f, 180)
                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, 0.78f, 620)
                    .compose()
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

            SnoozeCountdownReceiver.cancel(this@AlarmService)
            autoSilenceJob?.cancel()
            autoSilenceJob = null
            backupSoundJob?.cancel()
            backupSoundJob = null
            flashlightJob?.cancel()
            flashlightJob = null
            volumeJob?.cancel()
            volumeJob = null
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
                val activeNonce = currentActiveNonce
                val unlockedNonce = currentUnlockedClaimNonce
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
                currentActiveNonce = null
                currentClaimNonce = null
                currentUnlockedClaimNonce = null
                cancelGuardianWork(acceptedGen.alarmId, acceptedGen.scheduledAt)
                markActionUiClosing(acceptedGen, "DISMISSED")
                clearFallbackPosted(acceptedGen)
                clearAlarmRuntimeState(alarmId)
                currentWakeConfirmRefireCount = 0
                currentSnoozeCount = 0
                currentAlarmId = -1
                currentScheduledAt = 0L
                currentFireId = ""
                lastForegroundFsiGen = null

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
                alarmScheduler.handleAlarmFired(alarmId, acceptedGen.scheduledAt)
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
                if (isForeground.compareAndSet(true, false)) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                }
                testOnStopSelfCalled?.invoke()
                stopSelf()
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
                    currentWakeConfirmRefireCount = 0
                    if (acceptedGen.alarmId > 0L && acceptedGen.scheduledAt > 0L) {
                        WorkManager.getInstance(applicationContext).cancelUniqueWork(
                            OwnerWorkIdentity.occurrenceUniqueName(
                                acceptedGen.alarmId,
                                acceptedGen.scheduledAt,
                                SupportingWorkType.WAKE_CONFIRM
                            )
                        )
                        withContext(Dispatchers.IO) {
                            WakeConfirmOccurrenceStore.cancelOccurrence(
                                this@AlarmService,
                                acceptedGen.alarmId,
                                acceptedGen.scheduledAt
                            )
                        }
                    }
                    val activeNonce = currentActiveNonce
                    val unlockedNonce = currentUnlockedClaimNonce
                    retireTerminalClaimOnAction(
                        key = OutputOccurrenceKey(alarm.id, acceptedGen.scheduledAt, refireAtSnooze),
                        outcome = LegacyTerminalOutcome.CONSUMED_SNOOZED,
                        activeNonce = activeNonce,
                        unlockedNonce = unlockedNonce,
                        wakeConfirm = null
                    )
                    currentActiveNonce = null
                    currentClaimNonce = null
                    currentUnlockedClaimNonce = null
                    currentSnoozeCount = nextSnoozeCount
                    persistSnoozeCount(alarmId, currentSnoozeCount)

                    SnoozeCountdownReceiver.schedule(
                        context = this@AlarmService,
                        startAtMillis = snoozeStartedAt,
                        endAtMillis = snoozeEndAt
                    )

                    Log.i(TAG, "Successfully committed DataStore snooze state for $acceptedGen")
                    recordEventAsync(
                        alarm = alarm,
                        scheduledAt = acceptedGen.scheduledAt,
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
                    currentAlarmId = -1
                    currentScheduledAt = 0L
                    currentFireId = ""
                    lastForegroundFsiGen = null
                    if (isForeground.compareAndSet(true, false)) {
                        stopForeground(STOP_FOREGROUND_REMOVE)
                    }
                    testOnStopSelfCalled?.invoke()
                    stopSelf()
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
                currentWakeConfirmRefireCount = 0
                currentSnoozeCount = 0
                currentAlarmId = -1
                currentScheduledAt = 0L
                currentFireId = ""
                lastForegroundFsiGen = null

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
                currentActiveNonce = null
                currentClaimNonce = null
                currentUnlockedClaimNonce = null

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
                currentWakeConfirmRefireCount = 0
                currentSnoozeCount = 0
                currentAlarmId = -1
                currentScheduledAt = 0L
                currentFireId = ""
                lastForegroundFsiGen = null
                retireTerminalClaimOnAction(
                    key = OutputOccurrenceKey(acceptedGen.alarmId, acceptedGen.scheduledAt, refireAtDismissCaptured),
                    outcome = LegacyTerminalOutcome.CONSUMED_DISMISSED,
                    activeNonce = activeNonceAtDismiss,
                    unlockedNonce = unlockedNonceAtDismiss,
                    wakeConfirm = null
                )
                currentActiveNonce = null
                currentClaimNonce = null
                currentUnlockedClaimNonce = null
                updateActiveAlarm(null, targetGen = acceptedGen)
            }
            alarmScheduler.handleAlarmFired(alarmId, acceptedGen.scheduledAt)
            wearNextAlarmBridge.publishAlarmIdle(alarmId)
            if (isForeground.compareAndSet(true, false)) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            }
            testOnStopSelfCalled?.invoke()
            stopSelf()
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
    private fun speakMorningAnnouncement() {
        // The spoken clock stays 12-hour whatever the display setting says:
        // a text-to-speech engine reads "seven oh five" naturally and
        // "oh seven hundred" badly.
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

        fun shutdownAll() {
            try { safetyCancel.getAndSet(null)?.cancel(false) } catch (_: Exception) {}
            try { ttsRef.getAndSet(null)?.shutdown() } catch (_: Exception) {}
            try { safetyExecutor.shutdownNow() } catch (_: Exception) {}
        }

        val listener = TextToSpeech.OnInitListener { status ->
            if (status != TextToSpeech.SUCCESS) {
                shutdownAll()
                return@OnInitListener
            }
            val tts = ttsRef.get() ?: return@OnInitListener
            tts.setOnUtteranceProgressListener(
                object : android.speech.tts.UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {}
                    override fun onDone(utteranceId: String?) { shutdownAll() }
                    @Deprecated("legacy", ReplaceWith(""))
                    override fun onError(utteranceId: String?) { shutdownAll() }
                    override fun onError(utteranceId: String?, errorCode: Int) { shutdownAll() }
                    override fun onStop(utteranceId: String?, interrupted: Boolean) { shutdownAll() }
                }
            )
            tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "morning_announcement")
            // Hard cap: even if the TTS engine never reports completion (some
            // OEM impls swallow callbacks) we won't leak past 30 s.
            safetyCancel.set(
                safetyExecutor.schedule({ shutdownAll() }, 30, java.util.concurrent.TimeUnit.SECONDS)
            )
        }
        // v1.5.1: TextToSpeech constructor can throw on stripped-down AOSP or
        // managed-profile devices with no TTS engine installed. Don't crash
        // the service — the alarm is already dismissed, announcement is
        // best-effort.
        try {
            ttsRef.set(TextToSpeech(applicationContext, listener))
        } catch (_: Exception) {
            shutdownAll()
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

    // F5: Schedule wake confirmation via WorkManager. Clamp the configured
    // delay to a sane minimum so a value of 0 (or a negative one resulting
    // from a corrupt setting) doesn't fire the worker the same instant we
    // dismissed — which would race the worker's prompt against the morning
    // briefing animation.
    private suspend fun scheduleWakeConfirmation(
        alarm: Alarm,
        fireId: String,
        scheduledAt: Long,
        refireCount: Int = currentWakeConfirmRefireCount
    ) {
        val dismissNowMs = System.currentTimeMillis()
        val delayMinutes = alarm.wakeConfirmDelayMinutes.coerceAtLeast(1).toLong()
        val scheduledDueAtMillis = dismissNowMs + delayMinutes * 60_000L
        val commitResult = withContext(Dispatchers.IO) {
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
                scheduledDueAtMillis = scheduledDueAtMillis
            )
        }
        if (commitResult !is WakeConfirmOccurrenceStore.CommitResult.Committed) {
            Log.w(
                TAG,
                "Aborting WakeConfirmWorker enqueue for alarm=${alarm.id} scheduledAt=$scheduledAt: DE lineage commit failed ($commitResult)"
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

        val stepToken = commitResult.record.stepToken
        // Strictly outside DE/Room locks: enqueue occurrence-scoped WorkManager job off Main thread
        // and verify both Operation completion and WorkInfo identity before confirming DE lineage.
        val plan = AlarmPostDismissController.wakeConfirmationPlan(
            alarm = alarm,
            fireId = fireId,
            scheduledAt = scheduledAt,
            refireCount = refireCount,
            stepToken = stepToken
        )
        val effectiveDueAtMs = WakeConfirmOccurrenceStore.resolveOriginalDueAtMillis(commitResult.record, alarm)
            ?: scheduledDueAtMillis
        val initialDelayMs = (effectiveDueAtMs - System.currentTimeMillis()).coerceAtLeast(0L)
        val enqueueResult = WakeConfirmOccurrenceStore.enqueueAndVerifyWakeConfirmWork(
            context = applicationContext,
            alarmId = alarm.id,
            scheduledAt = scheduledAt,
            plan = plan,
            initialDelayMs = initialDelayMs,
            policy = ExistingWorkPolicy.REPLACE,
            reuseExistingIfPresent = false
        )
        if (enqueueResult is WakeConfirmOccurrenceStore.EnqueueVerificationResult.Failed) {
            Log.w(
                TAG,
                "WorkManager enqueue failed for WakeConfirm (${alarm.id}, $scheduledAt): ${enqueueResult.reason}; DE lineage retained for retry"
            )
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_WAKE_CONFIRM,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "WAKE_CONFIRM_ENQUEUE_FAILED_PENDING_RETRY",
                source = "AlarmService",
                alarmId = alarm.id,
                fireId = fireId,
                scheduledAt = scheduledAt
            )
            return
        }
        val verifiedWorkRequestId = (enqueueResult as? WakeConfirmOccurrenceStore.EnqueueVerificationResult.Enqueued)
            ?.workRequestId
            .orEmpty()
        val confirmResult = withContext(Dispatchers.IO) {
            WakeConfirmOccurrenceStore.markEnqueueConfirmed(
                context = this@AlarmService,
                alarmId = alarm.id,
                scheduledAt = scheduledAt,
                stepToken = stepToken,
                workRequestId = verifiedWorkRequestId
            )
        }
        if (confirmResult !is WakeConfirmOccurrenceStore.CommitResult.Committed) {
            Log.w(
                TAG,
                "Failed to confirm WakeConfirm DE enqueue for (${alarm.id}, $scheduledAt): $confirmResult"
            )
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_WAKE_CONFIRM,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "WAKE_CONFIRM_ENQUEUE_CONFIRM_COMMIT_FAILED",
                source = "AlarmService",
                alarmId = alarm.id,
                fireId = fireId,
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
            fireId = fireId,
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
                alarmScheduler.handleAlarmFired(alarmId, scheduledAt)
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

    private fun startFlashlightStrobe(plan: AlarmFlashlightStrobePlan) {
        try {
            val cameraManager = getSystemService(Context.CAMERA_SERVICE) as android.hardware.camera2.CameraManager
            val cameraId = cameraManager.cameraIdList.firstOrNull() ?: return
            flashlightJob = serviceScope.launch {
                try {
                    while (isActive) {
                        try {
                            cameraManager.setTorchMode(cameraId, true)
                            delay(plan.onMillis)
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
                    // loop broke after a successful "on" call.
                    try { cameraManager.setTorchMode(cameraId, false) } catch (_: Exception) {}
                }
            }
        } catch (_: Exception) {}
    }

    private fun stopAlarmPlayback(targetGen: AlarmGeneration? = null) {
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
    }

    /**
     * v1.11.2 (roadmap N2): Register the platform-appropriate call-state
     * observer so a ringing or in-progress phone call mutes the alarm audio
     * without tearing down the rest of the alarm session.
     *
     * Permission note: `TelephonyCallback.CallStateListener` (API 31+) and
     * `PhoneStateListener.onCallStateChanged` (pre-31) both report the bare
     * state value with no permission needed. Only the optional incoming
     * number argument requires `READ_PHONE_STATE`, which we never read.
     *
     * Failure modes (no TelephonyManager on tablets without telephony,
     * `SecurityException` from stripped OEM builds, work-profile constraints)
     * are swallowed — the listener is best-effort and the alarm still rings.
     */
    private fun registerCallObserver() {
        val telephony = getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager ?: return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (telephonyCallback != null) return
                val callback = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
                    override fun onCallStateChanged(state: Int) {
                        applyCallStateMute(state)
                    }
                }
                telephonyCallback = callback
                telephony.registerTelephonyCallback(mainExecutor, callback)
            } else {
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
            telephonyCallback = null
            legacyPhoneStateListener = null
        }
    }

    private fun unregisterCallObserver() {
        val telephony = getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            telephonyCallback?.let { cb ->
                try { telephony?.unregisterTelephonyCallback(cb) } catch (_: Exception) {}
            }
            telephonyCallback = null
        } else {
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
     * Volume side-effect for a call-state change. Uses player-local volume
     * (per-player attenuation, 0..1) rather than touching the system
     * STREAM_ALARM volume so we don't fight the gradual-volume coroutine or
     * surprise the user post-call. Vibration is intentionally left alone —
     * tactile wake cues don't interrupt the call audio.
     */
    private fun applyCallStateMute(state: Int) {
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

    private fun applyPlaybackGain() {
        val gain = alarmPlaybackGain(
            callMuted = callMutedAudio,
            challengeDuckingActive = challengeAudioDuckingActive,
            challengeDuckPercent = challengeAudioDuckPercent,
            rampGain = playbackRampGain,
            alarmVolume = currentAlarmVolume
        )
        try { alarmPlayback?.setVolume(gain, gain) } catch (_: Exception) {}
    }

    override fun onDestroy() {
        isServiceDestroyed.set(true)
        try {
            coldStartClaimedGenerations.clear()
            val destroyGen = currentGeneration()
            autoSilenceJob?.cancel()
            autoSilenceJob = null
            backupSoundJob?.cancel()
            flashlightJob?.cancel()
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
            stopAlarmPlayback(destroyGen)
        } finally {
            releaseWakeLockSafely()
            serviceScope.cancel()
            super.onDestroy()
        }
    }

}
