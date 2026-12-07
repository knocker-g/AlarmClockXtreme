package com.sysadmindoc.alarmclock.ui.alarmfiring

import android.util.Log
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.data.repository.AlarmRepository
import com.sysadmindoc.alarmclock.domain.AlarmScheduler
import com.sysadmindoc.alarmclock.domain.LocationDismissPolicy
import com.sysadmindoc.alarmclock.domain.LongPressThreshold
import com.sysadmindoc.alarmclock.domain.SnoozeCapPolicy
import com.sysadmindoc.alarmclock.service.AlarmRuntimeState
import com.sysadmindoc.alarmclock.ui.alarmfiring.challenges.*
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import javax.inject.Inject
import com.sysadmindoc.alarmclock.R
import com.sysadmindoc.alarmclock.data.preferences.AppSettings
import com.sysadmindoc.alarmclock.service.AlarmGeneration
import com.sysadmindoc.alarmclock.service.AlarmService
import com.sysadmindoc.alarmclock.service.AlarmServiceCallbackPolicy

data class FiringUiState(
    val alarm: Alarm? = null,
    /**
     * False until [AlarmFiringViewModel.loadAlarm] has resolved the alarm row and
     * decided whether a challenge is required.
     *
     * Dismiss MUST stay locked while this is false. The initial state has
     * `challenge == null`, which reads as "no challenge configured" — so before
     * this flag existed, Dismiss was live during the whole load window (a Room
     * read plus DataStore, event-stats and weather-cache reads). Tapping Dismiss
     * the instant the ringing screen appeared — exactly what a person reaching
     * for a screaming phone does — turned the alarm off without ever showing the
     * challenge (issue #43).
     */
    val alarmLoaded: Boolean = false,
    val challenge: Challenge? = null,
    val challengeSolved: Boolean = false,
    val shakeCount: Int = 0,
    val sequenceTappedIndices: Set<Int> = emptySet(),
    val memoryPhase: MemoryPhase = MemoryPhase.SHOWING,
    val memoryTappedIndices: Set<Int> = emptySet(),
    val wrongAttempts: Int = 0,
    val totalWrongAttempts: Int = 0,
    val challengeStartedAtMillis: Long = 0L,
    // F3: Typing challenge
    val typingInput: String = "",
    // Voice phrase challenge
    val voiceTranscript: String = "",
    val voiceStatus: String = "",
    val voiceStatusTone: ChallengeNoticeTone = ChallengeNoticeTone.PROGRESS,
    // Handwriting challenge
    val handwritingStatus: String = "",
    val handwritingStatusTone: ChallengeNoticeTone = ChallengeNoticeTone.PROGRESS,
    val handwritingBusy: Boolean = false,
    // F4: Walk-steps challenge
    val currentSteps: Int = 0,
    val walkStatus: String = "",
    val walkFallbackAllowed: Boolean = false,
    // F2: NFC scan status
    val nfcScanStatus: String = "",
    // F1: Barcode scan status
    val barcodeScanStatus: String = "",
    // F16: Photo match status
    val photoMatchStatus: String = "",
    // v1.2.0: Mission chaining
    val currentChallengeIndex: Int = 0,
    val totalChallenges: Int = 1,
    // v1.2.0: Squat challenge
    val squatCount: Int = 0,
    // v1.2.0: Motivational quote
    val motivationalQuote: String = "",
    // v1.2.0: Maze challenge
    val mazeCurrentPos: Int = 0,
    // v1.2.0: Wi-Fi challenge
    val wifiCurrentSsid: String = "",
    val wifiStatus: String = "",
    // v1.4.0: Count-the-Sheep challenge
    val sheepTapped: Int = 0,
    val sheepWrongTaps: Int = 0,
    // v1.5.0: Simon-says state
    val simonPlayingIndex: Int = -1,       // -1 = idle; otherwise the lit pad
    val simonInputIndices: List<Int> = emptyList(),
    val simonErrorFlash: Boolean = false,
    // v1.5.0: Date-backwards input buffer
    val dateBackwardsInput: String = "",
    // v1.6.0: RPS challenge
    val rpsPlayerWins: Int = 0,
    val rpsComputerWins: Int = 0,
    val rpsRounds: List<RpsRoundResult> = emptyList(),
    // v1.6.0: Emoji memory challenge
    val emojiMemoryPhase: EmojiMemoryPhase = EmojiMemoryPhase.REVEALING,
    val emojiFlippedIndices: Set<Int> = emptySet(),
    val emojiMatchedIndices: Set<Int> = emptySet(),
    // v1.6.0: Typing speed challenge
    val typingSpeedInput: String = "",
    val typingSpeedStartTime: Long = 0L,
    // v1.6.0: Wordle challenge
    val wordleGuesses: List<String> = emptyList(),
    val wordleCurrentInput: String = "",
    val wordleGameOver: Boolean = false,
    // PVT challenge
    val pvtTrialIndex: Int = 0,
    val pvtReactionTimes: List<Long> = emptyList(),
    val pvtStimulusShown: Boolean = false,
    val pvtStimulusShownAt: Long = 0L,
    val pvtWaiting: Boolean = false,
    val pvtLastReaction: Long? = null,
    val pvtFailed: Boolean = false,
    // v1.15.0: Push-up challenge
    val pushUpCount: Int = 0,
    // v1.15.0: Plank hold challenge
    val plankHoldSeconds: Int = 0,
    val plankHoldActive: Boolean = false,
    // Sensor-backed exercise (squat/push-up) fallback when no accelerometer is present.
    val exerciseStatus: String = "",
    val exerciseFallbackAllowed: Boolean = false,
    val challengeBypassAvailable: Boolean = false,
    val challengeBypassRemainingSeconds: Int = -1,
    val locationDismissReady: Boolean = false,
    val locationDismissDistanceMeters: Float? = null,
    val locationDismissStatus: String = "",
    val weatherTemp: String? = null,
    val weatherDescription: String? = null,
    val firedEarlyForWeather: Boolean = false,
    // Snooze cap. snoozesRemaining is null when the alarm is uncapped.
    val snoozesUsed: Int = 0,
    val snoozesRemaining: Int? = null,
    val snoozeAllowed: Boolean = true,
    val activeState: String = "FIRING",
    val refireAt: Long = 0L,
    val originalSessionStartEpochMs: Long = 0L,
    val wakeCheckDeadlineEpochMs: Long = 0L,
    val sessionId: String = "",
    val sessionVersion: Long = 0L,
    val sessionGeneration: Int = 0,
    val sessionRevision: Int = 0,
    val occurrenceKey: String = "",
    val ownerLeaseEpoch: Long = 0L,
    val leaseWatermark: Long = 0L,
    val leaseToken: String = "",
    val backgroundWaitingCount: Int = 0,
    val actionInFlight: Boolean = false,
    val isQuickAlarm: Boolean = false,
    /** Set when a challenge was swapped out, so the screen can say why. */
    val challengeNotice: String = ""
) {
    val canonicalEnvelope: com.sysadmindoc.alarmclock.service.AlarmFireDismissContract.CanonicalEnvelope?
        get() = if (sessionId.isNotBlank() && sessionVersion > 0L && occurrenceKey.isNotBlank()) {
            com.sysadmindoc.alarmclock.service.AlarmFireDismissContract.CanonicalEnvelope(
                sessionId = sessionId,
                sessionVersion = sessionVersion,
                generation = sessionGeneration,
                revision = sessionRevision,
                occurrenceKey = occurrenceKey,
                ownerLeaseEpoch = ownerLeaseEpoch,
                leaseWatermark = leaseWatermark,
                leaseToken = leaseToken
            )
        } else {
            null
        }

    val requiresLocationDismiss: Boolean get() = alarm?.locationDismissEnabled == true
    val requiresChallenge: Boolean get() {
        val type = alarm?.challengeType ?: "NONE"
        return challenge != null ||
            alarm?.challengeChain?.isNotBlank() == true ||
            type != "NONE" ||
            requiresLocationDismiss
    }
    // The accessibility bypass is deliberately outside the alarmLoaded gate: its
    // timer only starts once a challenge exists, and it is the escape hatch that
    // guarantees an alarm can always eventually be turned off.
    val wakeChallengeReady: Boolean get() =
        challengeBypassAvailable || (alarmLoaded && (challengeSolved || challenge == null))
    val canDismiss: Boolean get() {
        val locationReady = !requiresLocationDismiss || locationDismissReady || challengeBypassAvailable
        return wakeChallengeReady && locationReady
    }
}

data class ChallengeAudioDuckingPreference(
    val enabled: Boolean = false,
    val volumePercent: Int = 35
)

/**
 * Builds the challenge for one chain step.
 *
 * Pure and top-level so the `customPhrases` wiring is directly testable — the
 * generator has always merged the user's phrases, but the firing path used to
 * call it without them, leaving `Settings → Custom typing phrases` inert (issue #43).
 */
internal fun buildChallenge(
    type: ChallengeType,
    alarm: Alarm,
    customPhrases: String
): Challenge? = when (type) {
    ChallengeType.NONE -> null
    ChallengeType.WALK_STEPS -> Challenge.WalkChallenge(requiredSteps = alarm.walkStepsRequired)
    // A reference-backed challenge with no reference matched anything, so it
    // was a no-op with a small grey hint. The editor blocks saving one, but a
    // backup or share import can still land it. Fall back to something the
    // user can actually solve instead of unlocking the alarm for free.
    ChallengeType.NFC_SCAN ->
        if (alarm.nfcTagId.isBlank()) substituteChallenge(customPhrases)
        else Challenge.NfcChallenge(registeredTagId = alarm.nfcTagId)
    ChallengeType.BARCODE_SCAN ->
        if (alarm.barcodeValue.isBlank()) substituteChallenge(customPhrases)
        else Challenge.BarcodeChallenge(registeredValue = alarm.barcodeValue)
    ChallengeType.PHOTO_MATCH ->
        if (alarm.photoMatchUri.isBlank()) substituteChallenge(customPhrases)
        else Challenge.PhotoMatchChallenge(referencePhotoUri = alarm.photoMatchUri)
    ChallengeType.SQUAT -> Challenge.SquatChallenge(requiredSquats = alarm.requiredSquats)
    ChallengeType.PUSH_UP -> Challenge.PushUpChallenge(requiredPushUps = 10)
    ChallengeType.PLANK_HOLD -> Challenge.PlankHoldChallenge(requiredSeconds = 30)
    // The editor forces an SSID and stores it on the alarm, but the generator
    // has no access to it and built the challenge with a blank requirement, so
    // any connected network dismissed the alarm.
    ChallengeType.WIFI_CONNECT ->
        if (alarm.wifiDismissSsid.isBlank()) substituteChallenge(customPhrases)
        else Challenge.WifiChallenge(requiredSsid = alarm.wifiDismissSsid)
    else -> ChallengeGenerator.generate(type, customPhrases)
}

/** Stand-in for a challenge whose saved reference is missing. */
internal fun substituteChallenge(customPhrases: String): Challenge? =
    ChallengeGenerator.generate(ChallengeType.MATH_MEDIUM, customPhrases)

/**
 * True when [type] needs a saved reference that [alarm] does not have, so
 * [buildChallenge] will substitute something solvable.
 */
internal fun challengeReferenceMissing(type: ChallengeType, alarm: Alarm): Boolean = when (type) {
    ChallengeType.NFC_SCAN -> alarm.nfcTagId.isBlank()
    ChallengeType.BARCODE_SCAN -> alarm.barcodeValue.isBlank()
    ChallengeType.PHOTO_MATCH -> alarm.photoMatchUri.isBlank()
    ChallengeType.WIFI_CONNECT -> alarm.wifiDismissSsid.isBlank()
    else -> false
}

@HiltViewModel
class AlarmFiringViewModel @Inject constructor(
    @dagger.hilt.android.qualifiers.ApplicationContext
    private val appContext: android.content.Context,
    savedStateHandle: SavedStateHandle,
    private val repository: AlarmRepository,
    private val eventRepository: com.sysadmindoc.alarmclock.data.repository.AlarmEventRepository,
    private val preferencesManager: com.sysadmindoc.alarmclock.data.preferences.PreferencesManager,
    private val weatherRepository: com.sysadmindoc.alarmclock.data.repository.WeatherRepository,
    private val digitalInkChallengeRecognizer: DigitalInkChallengeRecognizer
) : ViewModel() {

    private val alarmId: Long = savedStateHandle.get<Long>(AlarmScheduler.EXTRA_ALARM_ID) ?: -1
    private val scheduledAt: Long = savedStateHandle.get<Long>(AlarmScheduler.EXTRA_SCHEDULED_AT) ?: 0L
    private val fireId: String = savedStateHandle.get<String>(AlarmScheduler.EXTRA_ALARM_FIRE_ID).orEmpty()
    private val initialActiveState: String = savedStateHandle.get<String>(AlarmService.EXTRA_ALARM_STATE) ?: "FIRING"
    private val initialRefireAt: Long = savedStateHandle.get<Long>(AlarmService.EXTRA_REFIRE_AT) ?: 0L
    private val incomingEnvelope =
        com.sysadmindoc.alarmclock.service.AlarmFireDismissContract.CanonicalEnvelope.fromSavedStateHandle(savedStateHandle)

    internal var testCanonicalBridgeProvider: (() -> com.sysadmindoc.alarmclock.domain.session.AlarmSessionRuntimeBridge?)? = null

    internal var testCanonicalBridgeResolutionOverride: (() -> com.sysadmindoc.alarmclock.domain.session.CanonicalBridgeResolution)? = null

    @androidx.annotation.VisibleForTesting
    internal var testClockAndBootProvider: (() -> Triple<Long, Long, Long>)? = null

    private val _uiState = MutableStateFlow(
        FiringUiState(
            activeState = initialActiveState,
            refireAt = initialRefireAt,
            sessionId = incomingEnvelope?.sessionId.orEmpty(),
            sessionVersion = incomingEnvelope?.sessionVersion?.coerceAtLeast(0L) ?: 0L,
            sessionGeneration = incomingEnvelope?.generation?.coerceAtLeast(0) ?: 0,
            sessionRevision = incomingEnvelope?.revision?.coerceAtLeast(0) ?: 0,
            occurrenceKey = incomingEnvelope?.occurrenceKey.orEmpty(),
            ownerLeaseEpoch = incomingEnvelope?.ownerLeaseEpoch?.coerceAtLeast(0L) ?: 0L,
            leaseWatermark = incomingEnvelope?.leaseWatermark?.coerceAtLeast(0L) ?: 0L,
            leaseToken = incomingEnvelope?.leaseToken.orEmpty()
        )
    )
    val uiState: StateFlow<FiringUiState> = _uiState.asStateFlow()

    /**
     * v1.5.1: One-shot signal that the firing activity should close itself
     * (alarm row disappeared between schedule and fire — DB corruption,
     * manual row delete, etc.). Without this the activity would render a
     * blank firing screen with no user feedback and no way to clear it.
     */
    private val _finish = MutableSharedFlow<Unit>(replay = 1, extraBufferCapacity = 1)
    val finishEvents: SharedFlow<Unit> = _finish.asSharedFlow()

    /** Exposes the global flip-to-snooze preference so the Activity only registers
     *  the orientation listener when the user has actually opted in. */
    val flipToSnoozeEnabled: StateFlow<Boolean> = preferencesManager.settings
        .map { it.flipToSnoozeEnabled }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** Whether the user has opted into motivational quotes on the firing screen. */
    val showMotivationalQuotes: StateFlow<Boolean> = preferencesManager.settings
        .map { it.showMotivationalQuotes }
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)

    val reduceMotionAndFlashing: StateFlow<Boolean> = preferencesManager.settings
        .map { it.reduceMotionAndFlashing }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    val holdToDismissMillis: StateFlow<Int> = preferencesManager.settings
        .map { it.holdToDismissMillis }
        .stateIn(viewModelScope, SharingStarted.Eagerly, LongPressThreshold.DEFAULT_MILLIS)

    /** v1.4.0: Whether "cover the phone" snooze is enabled globally. */
    val coverToSnoozeEnabled: StateFlow<Boolean> = preferencesManager.settings
        .map { it.coverToSnoozeEnabled }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    val firingControlMode: StateFlow<String> = preferencesManager.settings
        .map { it.firingControlMode }
        .stateIn(viewModelScope, SharingStarted.Eagerly, "hybrid")

    val challengeAudioDucking: StateFlow<ChallengeAudioDuckingPreference> =
        preferencesManager.settings
            .map {
                ChallengeAudioDuckingPreference(
                    enabled = it.challengeAudioDuckingEnabled,
                    volumePercent = it.challengeAudioDuckPercent
                )
            }
            .stateIn(
                viewModelScope,
                SharingStarted.Eagerly,
                ChallengeAudioDuckingPreference()
            )

    // v1.2.0: Challenge chain list built from alarm config
    private var challengeChainTypes: List<ChallengeType> = emptyList()
    private var unsolvedAdaptedChain: List<ChallengeType> = emptyList()
    private var currentAlarm: Alarm? = null
    private var loadAlarmJob: kotlinx.coroutines.Job? = null
    private var pendingActionRequestId: String = ""
    private var pendingSubmittedVersion: Long = 0L
    private var pendingActionName: String = ""

    init {
        loadAlarm()
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @androidx.annotation.VisibleForTesting
    internal fun reloadForTesting() {
        _finish.resetReplayCache()
        _uiState.value = _uiState.value.copy(alarmLoaded = false)
        loadAlarm()
    }

    internal fun setActionInFlight(inFlight: Boolean) {
        if (_uiState.value.actionInFlight != inFlight) {
            _uiState.value = _uiState.value.copy(actionInFlight = inFlight)
        }
    }

    internal fun beginCanonicalAction(submittedVersion: Long, action: String): String {
        val requestId = java.util.UUID.randomUUID().toString()
        pendingActionRequestId = requestId
        pendingSubmittedVersion = submittedVersion
        pendingActionName = action
        setActionInFlight(true)
        return requestId
    }

    internal fun clearPendingCanonicalAction() {
        pendingActionRequestId = ""
        pendingSubmittedVersion = 0L
        pendingActionName = ""
        setActionInFlight(false)
    }

    internal fun matchesPendingCanonicalAction(
        event: AlarmService.CanonicalUiActionEvent,
        sessionId: String?,
        alarmId: Long
    ): Boolean {
        val cur = _uiState.value
        if (pendingActionRequestId.isBlank() || pendingSubmittedVersion <= 0L || pendingActionName.isBlank()) {
            return false
        }
        if (cur.sessionId.isBlank()) {
            return false
        }
        val eventSessionId = when (event) {
            is AlarmService.CanonicalUiActionEvent.Committed -> event.sessionId
            is AlarmService.CanonicalUiActionEvent.Rejected -> event.sessionId.orEmpty()
        }
        val eventAlarmId = when (event) {
            is AlarmService.CanonicalUiActionEvent.Committed -> event.alarmId
            is AlarmService.CanonicalUiActionEvent.Rejected -> event.alarmId
        }
        val eventReqId = when (event) {
            is AlarmService.CanonicalUiActionEvent.Committed -> event.actionRequestId
            is AlarmService.CanonicalUiActionEvent.Rejected -> event.actionRequestId
        }
        val eventVersion = when (event) {
            is AlarmService.CanonicalUiActionEvent.Committed -> event.submittedVersion
            is AlarmService.CanonicalUiActionEvent.Rejected -> event.submittedVersion
        }
        val eventAction = when (event) {
            is AlarmService.CanonicalUiActionEvent.Committed -> event.action
            is AlarmService.CanonicalUiActionEvent.Rejected -> event.action
        }
        if (eventReqId.isBlank() || eventReqId != pendingActionRequestId) return false
        if (eventVersion <= 0L || eventVersion != pendingSubmittedVersion) return false
        if (eventAction.isBlank() || eventAction != pendingActionName) return false
        if (eventSessionId.isBlank() || eventSessionId != cur.sessionId) return false
        if (sessionId != null && sessionId != cur.sessionId) return false
        if (eventAlarmId != alarmId || (this.alarmId > 0L && eventAlarmId != this.alarmId)) return false
        return true
    }

    internal fun syncCanonicalEnvelope(envelope: com.sysadmindoc.alarmclock.service.AlarmFireDismissContract.CanonicalEnvelope) {
        val cur = _uiState.value
        if (!envelope.hasOperationalLease) return
        if (cur.sessionId.isBlank() || cur.occurrenceKey.isBlank()) return
        if (envelope.sessionId != cur.sessionId ||
            envelope.occurrenceKey != cur.occurrenceKey ||
            envelope.generation != cur.sessionGeneration ||
            envelope.revision != cur.sessionRevision
        ) {
            return
        }
        val preserveInFlight = pendingActionRequestId.isNotBlank() &&
            pendingSubmittedVersion > 0L &&
            envelope.sessionVersion == pendingSubmittedVersion
        val isReadOnlyProjection = cur.leaseToken.isBlank() && cur.ownerLeaseEpoch <= 0L
        if (isReadOnlyProjection) {
            if (envelope.sessionVersion < cur.sessionVersion) {
                return
            }
            _uiState.value = cur.copy(
                sessionVersion = envelope.sessionVersion,
                ownerLeaseEpoch = envelope.ownerLeaseEpoch,
                leaseWatermark = envelope.leaseWatermark,
                leaseToken = envelope.leaseToken,
                actionInFlight = if (preserveInFlight) cur.actionInFlight else false
            )
            return
        }
        if (envelope.ownerLeaseEpoch != cur.ownerLeaseEpoch ||
            envelope.leaseToken != cur.leaseToken ||
            envelope.sessionVersion < cur.sessionVersion ||
            envelope.leaseWatermark < cur.leaseWatermark
        ) {
            return
        }
        _uiState.value = cur.copy(
            sessionVersion = envelope.sessionVersion,
            ownerLeaseEpoch = envelope.ownerLeaseEpoch,
            leaseWatermark = envelope.leaseWatermark,
            leaseToken = envelope.leaseToken,
            actionInFlight = if (preserveInFlight) cur.actionInFlight else false
        )
    }

    internal suspend fun rebindCanonicalLeaseFromAuthoritativeEnvelope(
        envelope: com.sysadmindoc.alarmclock.service.AlarmFireDismissContract.CanonicalEnvelope
    ): Boolean {
        if (!envelope.hasOperationalLease) return false
        val cur = _uiState.value
        if (cur.sessionId.isBlank() || cur.occurrenceKey.isBlank()) return false
        if (envelope.sessionId != cur.sessionId ||
            envelope.occurrenceKey != cur.occurrenceKey ||
            envelope.generation != cur.sessionGeneration ||
            envelope.revision != cur.sessionRevision
        ) {
            return false
        }
        if (envelope.sessionVersion < cur.sessionVersion || envelope.leaseWatermark < cur.leaseWatermark) {
            return false
        }
        val bridgeResolution = com.sysadmindoc.alarmclock.domain.session.resolveCanonicalBridge(
            context = appContext,
            testBridgeProvider = testCanonicalBridgeProvider,
            testResolutionOverride = testCanonicalBridgeResolutionOverride
        )
        if (bridgeResolution !is com.sysadmindoc.alarmclock.domain.session.CanonicalBridgeResolution.Active) {
            return false
        }
        val activeBridge = bridgeResolution.bridge
        val bridgeLease = activeBridge.currentOwnerLeaseOrNull() ?: return false
        val observedWatermark = activeBridge.observedSequenceWatermark()
        if (!envelope.matchesOwnerAuthorization(bridgeLease, observedWatermark)) {
            return false
        }
        val verified = activeBridge.verifyCanonicalForegroundOwnerStillCurrent(
            expectedSessionId = envelope.sessionId,
            expectedLease = bridgeLease,
            allowSnoozedForeground = true,
            allowWakeCheckActiveForeground = true
        )
        if (!verified) {
            return false
        }
        val preserveInFlight = pendingActionRequestId.isNotBlank() &&
            pendingSubmittedVersion > 0L &&
            envelope.sessionVersion == pendingSubmittedVersion
        if (!preserveInFlight && envelope.sessionVersion > cur.sessionVersion) {
            pendingActionRequestId = ""
            pendingSubmittedVersion = 0L
            pendingActionName = ""
        }
        _uiState.value = _uiState.value.copy(
            sessionVersion = envelope.sessionVersion,
            ownerLeaseEpoch = envelope.ownerLeaseEpoch,
            leaseWatermark = envelope.leaseWatermark,
            leaseToken = envelope.leaseToken,
            actionInFlight = if (preserveInFlight) cur.actionInFlight else false
        )
        return true
    }

    private fun resolveCanonicalClockAndBoot(): Triple<Long, Long, Long> {
        testClockAndBootProvider?.let { return it() }
        val nowWall = System.currentTimeMillis()
        val elapsed = android.os.SystemClock.elapsedRealtime()
        val bootCount = try {
            android.provider.Settings.Global.getLong(
                appContext.contentResolver,
                android.provider.Settings.Global.BOOT_COUNT,
                0L
            )
        } catch (_: Throwable) {
            0L
        }
        return Triple(nowWall, elapsed, bootCount)
    }

    private fun isCanonicalStateAllowedForProjection(sessionState: String): Boolean {
        if (sessionState == com.sysadmindoc.alarmclock.domain.session.AlarmSessionState.FIRING.name) {
            return true
        }
        if (sessionState == com.sysadmindoc.alarmclock.domain.session.AlarmSessionState.SNOOZED.name) {
            return initialActiveState == com.sysadmindoc.alarmclock.domain.session.AlarmSessionState.SNOOZED.name ||
                _uiState.value.activeState == com.sysadmindoc.alarmclock.domain.session.AlarmSessionState.SNOOZED.name
        }
        return sessionState == com.sysadmindoc.alarmclock.domain.session.AlarmSessionState.WAKE_CHECK_ACTIVE.name &&
            (initialActiveState == com.sysadmindoc.alarmclock.domain.session.AlarmSessionState.WAKE_CHECK_ACTIVE.name ||
                _uiState.value.activeState == com.sysadmindoc.alarmclock.domain.session.AlarmSessionState.WAKE_CHECK_ACTIVE.name)
    }

    private fun isSuppressedForCanonicalSession(
        gen: AlarmGeneration?,
        sessionState: String
    ): Boolean {
        if (gen == null) return false
        val suppressed = if (
            sessionState == com.sysadmindoc.alarmclock.domain.session.AlarmSessionState.SNOOZED.name ||
            sessionState == com.sysadmindoc.alarmclock.domain.session.AlarmSessionState.WAKE_CHECK_ACTIVE.name
        ) {
            AlarmService.isUiSuppressedAsTerminal(gen)
        } else {
            AlarmService.isUiSuppressedForGeneration(gen)
        }
        return suppressed || AlarmServiceCallbackPolicy.defaultTracker.isFinalized(gen)
    }

    private suspend fun resolveValidCanonicalForegroundOwner(
        activeBridge: com.sysadmindoc.alarmclock.domain.session.AlarmSessionRuntimeBridge
    ): com.sysadmindoc.alarmclock.domain.session.LifoForegroundElectionResult.ForegroundOwner? {
        if (initialActiveState != "FIRING" &&
            initialActiveState != "SNOOZED" &&
            initialActiveState != "WAKE_CHECK_ACTIVE"
        ) {
            return null
        }
        val envelope = incomingEnvelope ?: return null
        if (!envelope.isValid) return null
        val hasOccurrenceContext = scheduledAt > 0L && fireId.isNotBlank()
        val gen = if (hasOccurrenceContext) AlarmGeneration(alarmId, scheduledAt, fireId) else null
        val (nowWallMs, elapsedMs, bootCount) = resolveCanonicalClockAndBoot()
        val election = activeBridge.projectForegroundOwnerReadOnly(
            nowWallClockMs = nowWallMs,
            elapsedRealtimeMs = elapsedMs,
            bootCount = bootCount
        )
        if (election !is com.sysadmindoc.alarmclock.domain.session.LifoForegroundElectionResult.ForegroundOwner) {
            return null
        }
        val fgSession = election.session
        if (!isCanonicalStateAllowedForProjection(fgSession.sessionState)) return null
        if (isSuppressedForCanonicalSession(gen, fgSession.sessionState)) return null
        if (fgSession.alarmId != alarmId) return null
        val observedWatermark = activeBridge.observedSequenceWatermark()
        if (!envelope.matchesReadOnlyProjection(fgSession, election.ownerLease, observedWatermark)) return null
        return election
    }

    internal fun refreshCanonicalProjection() {
        viewModelScope.launch {
            refreshCanonicalProjectionInternal()
        }
    }

    private suspend fun refreshCanonicalProjectionInternal() {
        val bridgeResolution = com.sysadmindoc.alarmclock.domain.session.resolveCanonicalBridge(
            context = appContext,
            testBridgeProvider = testCanonicalBridgeProvider,
            testResolutionOverride = testCanonicalBridgeResolutionOverride
        )
        if (bridgeResolution is com.sysadmindoc.alarmclock.domain.session.CanonicalBridgeResolution.DependencyFailure) {
            _uiState.value = _uiState.value.copy(actionInFlight = false)
            _finish.tryEmit(Unit)
            return
        }
        if (bridgeResolution !is com.sysadmindoc.alarmclock.domain.session.CanonicalBridgeResolution.Active) {
            return
        }
        val cur = _uiState.value
        if (!cur.alarmLoaded || cur.sessionId.isBlank() || cur.occurrenceKey.isBlank()) {
            return
        }
        val (nowWallMs, elapsedMs, bootCount) = resolveCanonicalClockAndBoot()
        val election = bridgeResolution.bridge.projectForegroundOwnerReadOnly(
            nowWallClockMs = nowWallMs,
            elapsedRealtimeMs = elapsedMs,
            bootCount = bootCount
        )
        if (election !is com.sysadmindoc.alarmclock.domain.session.LifoForegroundElectionResult.ForegroundOwner) {
            _uiState.value = cur.copy(actionInFlight = false)
            _finish.tryEmit(Unit)
            return
        }
        val fgSession = election.session
        val hasOccurrenceContext = scheduledAt > 0L && fireId.isNotBlank()
        val gen = if (hasOccurrenceContext) AlarmGeneration(alarmId, scheduledAt, fireId) else null
        val sameSession = fgSession.alarmId == alarmId &&
            fgSession.sessionId == cur.sessionId &&
            fgSession.occurrenceKey == cur.occurrenceKey &&
            fgSession.generation == cur.sessionGeneration &&
            fgSession.revision == cur.sessionRevision &&
            fgSession.sessionVersion >= cur.sessionVersion
        if (!sameSession ||
            !isCanonicalStateAllowedForProjection(fgSession.sessionState) ||
            isSuppressedForCanonicalSession(gen, fgSession.sessionState)
        ) {
            _uiState.value = cur.copy(actionInFlight = false)
            _finish.tryEmit(Unit)
            return
        }
        val alarm = currentAlarm ?: cur.alarm
        val snoozesUsed = fgSession.snoozeCount
        val isQuick = fgSession.originKind.equals("QUICK", ignoreCase = true) ||
            alarm?.isQuickAlarm == true
        val canSnoozeByPolicy = if (alarm != null) {
            !isQuick &&
                alarm.maxSnoozeCount >= 0 &&
                !(SnoozeCapPolicy.isCapped(alarm) && snoozesUsed >= alarm.maxSnoozeCount)
        } else {
            false
        }
        val isSnoozedState = fgSession.sessionState == com.sysadmindoc.alarmclock.domain.session.AlarmSessionState.SNOOZED.name
        val isWakeCheckActiveState = fgSession.sessionState == com.sysadmindoc.alarmclock.domain.session.AlarmSessionState.WAKE_CHECK_ACTIVE.name
        val unlockedNow = fgSession.challengeUnlocked && !cur.challengeSolved
        if (unlockedNow || isWakeCheckActiveState) {
            challengeChainTypes = emptyList()
        }
        val restoredChallenge = if (
            fgSession.sessionState == com.sysadmindoc.alarmclock.domain.session.AlarmSessionState.FIRING.name &&
            !fgSession.challengeUnlocked &&
            cur.challenge == null &&
            alarm != null &&
            unsolvedAdaptedChain.isNotEmpty()
        ) {
            challengeChainTypes = unsolvedAdaptedChain
            buildChallengeForType(unsolvedAdaptedChain[0], alarm)
        } else if (unlockedNow || isWakeCheckActiveState) {
            null
        } else {
            cur.challenge
        }
        val restoredSolved = when {
            unlockedNow -> true
            restoredChallenge != null && cur.challenge == null -> false
            else -> cur.challengeSolved
        }
        if (fgSession.sessionVersion > cur.sessionVersion || fgSession.sessionState != cur.activeState) {
            pendingActionRequestId = ""
            pendingSubmittedVersion = 0L
            pendingActionName = ""
            _uiState.value = _uiState.value.copy(actionInFlight = false)
        }
        val nextUiState = _uiState.value
        _uiState.value = nextUiState.copy(
            sessionVersion = fgSession.sessionVersion,
            activeState = fgSession.sessionState,
            refireAt = if (isWakeCheckActiveState) fgSession.wakeCheckDeadlineEpochMs else fgSession.refireEpochMs,
            originalSessionStartEpochMs = fgSession.canonicalBaseTriggerMs,
            wakeCheckDeadlineEpochMs = fgSession.wakeCheckDeadlineEpochMs,
            snoozesUsed = snoozesUsed,
            snoozesRemaining = alarm?.let {
                if (isQuick) 0 else SnoozeCapPolicy.snoozesRemaining(it, snoozesUsed)
            },
            snoozeAllowed = canSnoozeByPolicy && !isSnoozedState && !isWakeCheckActiveState,
            isQuickAlarm = isQuick,
            backgroundWaitingCount = election.backgroundWaitingCount,
            challenge = restoredChallenge,
            challengeSolved = restoredSolved
        )
    }

    private fun mergeSnapshotOntoAlarm(
        repoAlarm: Alarm,
        snapshot: com.sysadmindoc.alarmclock.data.local.entity.AlarmConfigurationSnapshot,
        session: com.sysadmindoc.alarmclock.data.local.entity.AlarmSessionEntity
    ): Alarm {
        val isQuick = snapshot.kind.equals("QUICK", ignoreCase = true) ||
            session.originKind.equals("QUICK", ignoreCase = true)
        return repoAlarm.copy(
            kind = if (isQuick) Alarm.KIND_QUICK else Alarm.KIND_NORMAL,
            quickTriggerEpochMs = if (isQuick) snapshot.quickTriggerEpochMs else repoAlarm.quickTriggerEpochMs,
            label = snapshot.label,
            group = snapshot.group,
            ringtoneUri = snapshot.ringtoneUri,
            ringtonePool = snapshot.ringtonePool,
            vibrationEnabled = snapshot.vibrationEnabled,
            vibrationIntensity = snapshot.vibrationIntensity,
            vibrationPattern = snapshot.vibrationPattern,
            volume = snapshot.volume,
            overrideSystemVolume = snapshot.overrideSystemVolume,
            gradualVolumeSeconds = snapshot.gradualVolumeSeconds,
            snoozeDurationMinutes = if (isQuick) 0 else snapshot.snoozeDurationMinutes,
            maxSnoozeCount = if (isQuick || !snapshot.snoozeEnabled) -1 else snapshot.maxSnoozeCount,
            progressiveSnooze = if (isQuick) false else snapshot.progressiveSnoozeEnabled,
            wakeConfirmEnabled = if (isQuick) false else snapshot.wakeConfirmEnabled,
            wakeConfirmDelayMinutes = if (isQuick) 0 else snapshot.wakeConfirmDelayMinutes,
            challengeType = snapshot.challengeType,
            challengeChain = snapshot.challengeChain,
            walkStepsRequired = snapshot.walkStepsRequired,
            requiredSquats = snapshot.requiredSquats,
            holdToDismissEnabled = snapshot.holdToDismissEnabled,
            hardwareButtonAction = snapshot.hardwareButtonAction,
            dismissAtRingtoneEnd = snapshot.dismissAtRingtoneEnd,
            locationDismissEnabled = snapshot.locationDismissEnabled
        ).sanitized()
    }

    private fun synthesizeAlarmFromSnapshot(
        snapshot: com.sysadmindoc.alarmclock.data.local.entity.AlarmConfigurationSnapshot,
        session: com.sysadmindoc.alarmclock.data.local.entity.AlarmSessionEntity
    ): Alarm {
        val isQuick = snapshot.kind.equals("QUICK", ignoreCase = true) ||
            session.originKind.equals("QUICK", ignoreCase = true)
        val localTime = java.time.Instant.ofEpochMilli(
            session.scheduledTargetEpochMs.takeIf { it > 0L } ?: session.canonicalBaseTriggerMs
        ).atZone(java.time.ZoneId.systemDefault()).toLocalTime()
        return Alarm(
            id = session.alarmId,
            hour = localTime.hour,
            minute = localTime.minute,
            label = snapshot.label,
            isEnabled = true,
            ringtoneUri = snapshot.ringtoneUri,
            vibrationEnabled = snapshot.vibrationEnabled,
            vibrationIntensity = snapshot.vibrationIntensity,
            volume = snapshot.volume,
            overrideSystemVolume = snapshot.overrideSystemVolume,
            gradualVolumeSeconds = snapshot.gradualVolumeSeconds,
            snoozeDurationMinutes = if (isQuick) 0 else snapshot.snoozeDurationMinutes,
            maxSnoozeCount = if (isQuick || !snapshot.snoozeEnabled) -1 else snapshot.maxSnoozeCount,
            challengeType = snapshot.challengeType,
            group = snapshot.group,
            vibrationPattern = snapshot.vibrationPattern,
            nextTriggerTime = session.scheduledTargetEpochMs,
            walkStepsRequired = snapshot.walkStepsRequired,
            wakeConfirmEnabled = if (isQuick) false else snapshot.wakeConfirmEnabled,
            wakeConfirmDelayMinutes = if (isQuick) 0 else snapshot.wakeConfirmDelayMinutes,
            challengeChain = snapshot.challengeChain,
            progressiveSnooze = if (isQuick) false else snapshot.progressiveSnoozeEnabled,
            locationDismissEnabled = snapshot.locationDismissEnabled,
            hardwareButtonAction = snapshot.hardwareButtonAction,
            dismissAtRingtoneEnd = snapshot.dismissAtRingtoneEnd,
            holdToDismissEnabled = snapshot.holdToDismissEnabled,
            ringtonePool = snapshot.ringtonePool,
            requiredSquats = snapshot.requiredSquats,
            kind = if (isQuick) Alarm.KIND_QUICK else Alarm.KIND_NORMAL,
            quickTriggerEpochMs = if (isQuick) snapshot.quickTriggerEpochMs else 0L,
            generation = session.generation,
            revision = session.revision
        ).sanitized()
    }

    private fun hasValidActiveSession(firingSettings: AppSettings): Boolean {
        if (initialActiveState != "FIRING") return false
        val hasOccurrenceContext = scheduledAt > 0L && fireId.isNotBlank()
        val gen = if (hasOccurrenceContext) AlarmGeneration(alarmId, scheduledAt, fireId) else null
        if (gen != null) {
            if (AlarmService.isUiSuppressedForGeneration(gen)) return false
            if (AlarmServiceCallbackPolicy.defaultTracker.isFinalized(gen)) return false
        }

        val memory = AlarmService.activeAlarm.get()
        if (memory != null) {
            if (memory.state != "FIRING") return false
            if (gen != null) return memory.matches(gen)
            return memory.alarmId == alarmId
        }

        val savedId = firingSettings.activeAlarmId
        if (savedId != null && savedId > 0L) {
            if (firingSettings.activeAlarmState != "FIRING") return false
            if (gen != null) {
                return savedId == gen.alarmId &&
                    firingSettings.activeAlarmScheduledAt == gen.scheduledAt &&
                    firingSettings.activeAlarmFireId == gen.fireId
            }
            return savedId == alarmId
        }

        if (gen != null && AlarmService.isFallbackActiveFor(gen)) {
            return true
        }

        return !hasOccurrenceContext
    }

    private fun loadAlarm() {
        loadAlarmJob?.cancel()
        loadAlarmJob = viewModelScope.launch {
            // Dismiss is locked until alarmLoaded flips true, so any failure to
            // resolve the alarm MUST still unlock it. A ringing alarm the user
            // cannot turn off is far worse than a skipped challenge — fail open.
            try {
                loadAlarmInternal()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                android.util.Log.e("AlarmFiringViewModel", "Failed to load firing alarm", error)
                _uiState.value = _uiState.value.copy(alarmLoaded = true)
            }
        }
    }

    private suspend fun loadAlarmInternal() {
        val bridgeResolution = com.sysadmindoc.alarmclock.domain.session.resolveCanonicalBridge(
            context = appContext,
            testBridgeProvider = testCanonicalBridgeProvider,
            testResolutionOverride = testCanonicalBridgeResolutionOverride
        )
        val firingSettings = preferencesManager.getCurrentSettings()
        val canonicalOwner: com.sysadmindoc.alarmclock.domain.session.LifoForegroundElectionResult.ForegroundOwner?
        val alarm: Alarm
        when (bridgeResolution) {
            is com.sysadmindoc.alarmclock.domain.session.CanonicalBridgeResolution.DependencyFailure -> {
                _uiState.value = _uiState.value.copy(alarmLoaded = true)
                _finish.tryEmit(Unit)
                return
            }

            is com.sysadmindoc.alarmclock.domain.session.CanonicalBridgeResolution.Active -> {
                val owner = resolveValidCanonicalForegroundOwner(bridgeResolution.bridge) ?: run {
                    _uiState.value = _uiState.value.copy(alarmLoaded = true)
                    _finish.tryEmit(Unit)
                    return
                }
                canonicalOwner = owner
                val session = owner.session
                val snapshot = bridgeResolution.bridge.parseConfigurationSnapshot(session.configurationSnapshotJson)
                val repoAlarm = repository.getById(alarmId)?.sanitized()
                alarm = when {
                    repoAlarm != null && snapshot != null && snapshot.alarmId == alarmId ->
                        mergeSnapshotOntoAlarm(repoAlarm, snapshot, session)
                    repoAlarm == null && snapshot != null && snapshot.alarmId == alarmId ->
                        synthesizeAlarmFromSnapshot(snapshot, session)
                    repoAlarm != null -> repoAlarm
                    else -> {
                        _uiState.value = _uiState.value.copy(alarmLoaded = true)
                        _finish.tryEmit(Unit)
                        return
                    }
                }
            }

            is com.sysadmindoc.alarmclock.domain.session.CanonicalBridgeResolution.Inactive -> {
                canonicalOwner = null
                val repoAlarm = repository.getById(alarmId)?.sanitized() ?: run {
                    _uiState.value = _uiState.value.copy(alarmLoaded = true)
                    _finish.tryEmit(Unit)
                    return
                }
                if (!hasValidActiveSession(firingSettings)) {
                    _uiState.value = _uiState.value.copy(alarmLoaded = true)
                    _finish.tryEmit(Unit)
                    return
                }
                alarm = repoAlarm
            }
        }
        val canonicalSession = canonicalOwner?.session
        currentAlarm = alarm
        val challengeType = try {
            ChallengeType.valueOf(alarm.challengeType)
        } catch (_: Exception) {
            ChallengeType.NONE
        }

        // v1.2.0: Build challenge chain or single challenge
        val chainTypes = if (alarm.challengeChain.isNotBlank()) {
            alarm.challengeChain.split(",").mapNotNull { name ->
                try { ChallengeType.valueOf(name.trim()) } catch (_: Exception) { null }
            }
        } else if (challengeType != ChallengeType.NONE) {
            listOf(challengeType)
        } else {
            emptyList()
        }
        customPhrases = firingSettings.customTypingPhrases
        val adaptiveDifficultyEnabled = firingSettings.adaptiveDifficultyEnabled
        val adaptedChain = if (adaptiveDifficultyEnabled && chainTypes.isNotEmpty()) {
            try {
                val recentStats = eventRepository.getStats()
                if (recentStats.snoozeRate > 50) {
                    chainTypes.map { type ->
                        when (type) {
                            ChallengeType.MATH_EASY -> ChallengeType.MATH_MEDIUM
                            ChallengeType.MATH_MEDIUM -> ChallengeType.MATH_HARD
                            else -> type
                        }
                    }
                } else chainTypes
            } catch (_: Exception) { chainTypes }
        } else chainTypes
        unsolvedAdaptedChain = adaptedChain
        val isWakeCheckActiveInitial = canonicalSession?.sessionState ==
            com.sysadmindoc.alarmclock.domain.session.AlarmSessionState.WAKE_CHECK_ACTIVE.name
        val effectiveChain = if (canonicalSession?.challengeUnlocked == true || isWakeCheckActiveInitial) {
            emptyList()
        } else {
            adaptedChain
        }
        challengeChainTypes = effectiveChain

        val firstChallenge = if (effectiveChain.isNotEmpty()) {
            buildChallengeForType(effectiveChain[0], alarm)
        } else {
            null
        }
        val firstChallengeNotice = effectiveChain.firstOrNull()
            ?.takeIf { challengeReferenceMissing(it, alarm) }
            ?.let { appContext.getString(R.string.firing_challenge_reference_missing) }
            .orEmpty()
        val hasLocationDismissTarget = LocationDismissPolicy.hasTarget(
            alarm.locationDismissLat,
            alarm.locationDismissLng
        )
        val locationDismissActive = alarm.locationDismissEnabled && hasLocationDismissTarget

        // A translation supplies its own set rather than translating ours.
        val quotes = appContext.resources.getStringArray(R.array.motivational_quotes)
        val quote = quotes.randomOrNull().orEmpty()

        val weatherSettings = preferencesManager.getCachedSettings()
        val haveLocation = weatherSettings.lastKnownLatitude != 0.0 || weatherSettings.lastKnownLongitude != 0.0
        val cached = weatherRepository.getCachedWeather(
            latitude = weatherSettings.lastKnownLatitude.takeIf { haveLocation },
            longitude = weatherSettings.lastKnownLongitude.takeIf { haveLocation }
        )
        val weatherTemp = cached?.current?.temperature?.let { temp ->
            val unit = cached.currentUnits?.temperature ?: ""
            "${temp.toInt()}$unit"
        }
        val weatherDesc = cached?.current?.weatherCode?.let { code ->
            appContext.getString(
                com.sysadmindoc.alarmclock.data.remote.WeatherCodes.describeRes(code)
            )
        }

        val snoozesUsed = canonicalSession?.snoozeCount ?: AlarmRuntimeState.snoozeCount(appContext, alarm.id)
        val isQuick = canonicalSession?.originKind.equals("QUICK", ignoreCase = true) || alarm.isQuickAlarm
        val canSnoozeByPolicy = if (canonicalSession != null) {
            !isQuick &&
                alarm.maxSnoozeCount >= 0 &&
                !(SnoozeCapPolicy.isCapped(alarm) && snoozesUsed >= alarm.maxSnoozeCount)
        } else {
            SnoozeCapPolicy.canSnooze(alarm, snoozesUsed)
        }
        val effectiveActiveState = canonicalSession?.sessionState ?: _uiState.value.activeState
        val isWakeCheckActiveState = effectiveActiveState ==
            com.sysadmindoc.alarmclock.domain.session.AlarmSessionState.WAKE_CHECK_ACTIVE.name
        val effectiveRefireAt = when {
            canonicalSession == null -> _uiState.value.refireAt
            isWakeCheckActiveState -> canonicalSession.wakeCheckDeadlineEpochMs
            else -> canonicalSession.refireEpochMs
        }
        val isSnoozedState = effectiveActiveState == "SNOOZED"

        _uiState.value = FiringUiState(
            alarm = alarm,
            alarmLoaded = true,
            snoozesUsed = snoozesUsed,
            snoozesRemaining = if (isQuick) 0 else SnoozeCapPolicy.snoozesRemaining(alarm, snoozesUsed),
            snoozeAllowed = canSnoozeByPolicy && !isSnoozedState && !isWakeCheckActiveState,
            activeState = effectiveActiveState,
            refireAt = effectiveRefireAt,
            originalSessionStartEpochMs = canonicalSession?.canonicalBaseTriggerMs ?: 0L,
            wakeCheckDeadlineEpochMs = canonicalSession?.wakeCheckDeadlineEpochMs ?: 0L,
            sessionId = canonicalSession?.sessionId ?: _uiState.value.sessionId,
            sessionVersion = canonicalSession?.sessionVersion ?: _uiState.value.sessionVersion,
            sessionGeneration = canonicalSession?.generation ?: _uiState.value.sessionGeneration,
            sessionRevision = canonicalSession?.revision ?: _uiState.value.sessionRevision,
            occurrenceKey = canonicalSession?.occurrenceKey ?: _uiState.value.occurrenceKey,
            ownerLeaseEpoch = _uiState.value.ownerLeaseEpoch,
            leaseWatermark = _uiState.value.leaseWatermark,
            leaseToken = _uiState.value.leaseToken,
            backgroundWaitingCount = canonicalOwner?.backgroundWaitingCount ?: 0,
            actionInFlight = false,
            isQuickAlarm = isQuick,
            challengeNotice = firstChallengeNotice,
            challenge = firstChallenge,
            challengeSolved = effectiveChain.isEmpty(),
            challengeStartedAtMillis = if (firstChallenge != null) System.currentTimeMillis() else 0L,
            totalChallenges = maxOf(effectiveChain.size, 1),
            currentChallengeIndex = 0,
            motivationalQuote = quote,
            mazeCurrentPos = (firstChallenge as? Challenge.MazeChallenge)?.startPos ?: 0,
            locationDismissReady = !locationDismissActive,
            locationDismissStatus = when {
                !alarm.locationDismissEnabled -> ""
                !hasLocationDismissTarget -> appContext.getString(R.string.alarmfiring_no_saved_place_is_set_so)
                else -> appContext.getString(R.string.alarmfiring_waiting_for_a_location_fix_leave, LocationDismissPolicy.coerceRadius(alarm.locationDismissRadius))
            },
            weatherTemp = weatherTemp,
            weatherDescription = weatherDesc,
            firedEarlyForWeather = alarm.weatherEarlyMinutes > 0 && weatherDesc != null &&
                com.sysadmindoc.alarmclock.domain.AlarmScheduler.isSnowOrIceCode(
                    cached?.current?.weatherCode ?: 0
                )
        )
        // Start Simon sequence playback when Simon is the very first challenge.
        if (firstChallenge is Challenge.SimonSaysChallenge) {
            playSimonSequence(firstChallenge)
        }
        // Start emoji reveal when emoji memory is the very first challenge.
        if (firstChallenge is Challenge.EmojiMemoryChallenge) {
            startEmojiReveal(firstChallenge)
        }
        if (firstChallenge != null) {
            launchChallengeBypassTimer()
        } else if (locationDismissActive) {
            launchChallengeBypassTimer()
        }
    }

    private fun launchChallengeBypassTimer() {
        viewModelScope.launch {
            val settings = preferencesManager.getCachedSettings()
            if (!settings.challengeBypassEnabled) return@launch
            val delaySec = settings.challengeBypassDelaySeconds
            for (remaining in delaySec downTo 1) {
                _uiState.value = _uiState.value.copy(challengeBypassRemainingSeconds = remaining)
                kotlinx.coroutines.delay(1000)
                if (_uiState.value.canDismiss) return@launch
            }
            _uiState.value = _uiState.value.copy(
                challengeBypassAvailable = true,
                challengeBypassRemainingSeconds = 0
            )
        }
    }

    /**
     * Custom typing/voice phrases from Settings. Cached once per firing so the
     * DataStore read never lands on the alarm hot path. Before this was plumbed
     * through, `Settings → Custom typing phrases` was written to DataStore and
     * round-tripped through backup but never reached the generator, so TYPING /
     * VOICE_PHRASE always drew from the built-in list only (issue #43).
     */
    private var customPhrases: String = ""

    private fun buildChallengeForType(type: ChallengeType, alarm: Alarm): Challenge? =
        buildChallenge(type, alarm, customPhrases)

    fun proceedToNextChallenge() {
        val nextIndex = _uiState.value.currentChallengeIndex + 1
        val alarm = currentAlarm ?: return
        if (nextIndex >= challengeChainTypes.size) {
            // All challenges complete
            _uiState.value = _uiState.value.copy(challengeSolved = true)
            return
        }
        val nextType = challengeChainTypes[nextIndex]
        val nextChallenge = buildChallengeForType(nextType, alarm)
        _uiState.value = _uiState.value.copy(
            currentChallengeIndex = nextIndex,
            challenge = nextChallenge,
            challengeNotice = if (challengeReferenceMissing(nextType, alarm)) {
                appContext.getString(R.string.firing_challenge_reference_missing)
            } else {
                ""
            },
            challengeSolved = false,
            shakeCount = 0,
            squatCount = 0,
            pushUpCount = 0,
            plankHoldSeconds = 0,
            plankHoldActive = false,
            exerciseStatus = "",
            exerciseFallbackAllowed = false,
            currentSteps = 0,
            walkStatus = "",
            walkFallbackAllowed = false,
            sequenceTappedIndices = emptySet(),
            memoryPhase = MemoryPhase.SHOWING,
            memoryTappedIndices = emptySet(),
            typingInput = "",
            voiceTranscript = "",
            voiceStatus = "",
            handwritingStatus = "",
            handwritingBusy = false,
            wrongAttempts = 0,
            nfcScanStatus = "",
            barcodeScanStatus = "",
            photoMatchStatus = "",
            mazeCurrentPos = (nextChallenge as? Challenge.MazeChallenge)?.startPos ?: 0,
            wifiCurrentSsid = "",
            wifiStatus = "",
            sheepTapped = 0,
            sheepWrongTaps = 0,
            simonPlayingIndex = -1,
            simonInputIndices = emptyList(),
            simonErrorFlash = false,
            dateBackwardsInput = "",
            rpsPlayerWins = 0,
            rpsComputerWins = 0,
            rpsRounds = emptyList(),
            emojiMemoryPhase = EmojiMemoryPhase.REVEALING,
            emojiFlippedIndices = emptySet(),
            emojiMatchedIndices = emptySet(),
            typingSpeedInput = "",
            typingSpeedStartTime = 0L,
            wordleGuesses = emptyList(),
            wordleCurrentInput = "",
            wordleGameOver = false,
            pvtTrialIndex = 0,
            pvtReactionTimes = emptyList(),
            pvtStimulusShown = false,
            pvtStimulusShownAt = 0L,
            pvtWaiting = false,
            pvtLastReaction = null,
            pvtFailed = false
        )
        // Kick off Simon playback whenever the new challenge is Simon-says.
        if (nextChallenge is Challenge.SimonSaysChallenge) {
            playSimonSequence(nextChallenge)
        }
        // Kick off emoji reveal when the new challenge is emoji memory.
        if (nextChallenge is Challenge.EmojiMemoryChallenge) {
            startEmojiReveal(nextChallenge)
        }
    }

    // Math challenge - check answer
    fun submitMathAnswer(correct: Boolean) {
        if (correct) {
            proceedToNextChallenge()
        } else {
            _uiState.value = _uiState.value.copy(
                wrongAttempts = _uiState.value.wrongAttempts + 1,
                totalWrongAttempts = _uiState.value.totalWrongAttempts + 1
            )
        }
    }

    // Shake challenge - update count from sensor
    fun updateShakeCount(count: Int) {
        val challenge = _uiState.value.challenge as? Challenge.ShakeChallenge ?: return
        _uiState.value = _uiState.value.copy(shakeCount = count)
        if (count >= challenge.requiredShakes) {
            proceedToNextChallenge()
        }
    }

    // Sequence challenge - tap a number
    fun tapSequenceNumber(index: Int) {
        val challenge = _uiState.value.challenge as? Challenge.SequenceChallenge ?: return
        val tapped = _uiState.value.sequenceTappedIndices
        val nextExpectedIndex = tapped.size
        val tappedNumber = challenge.numbers[index]
        val expectedNumber = challenge.correctOrder[nextExpectedIndex]

        if (tappedNumber == expectedNumber) {
            val newTapped = tapped + index
            _uiState.value = _uiState.value.copy(sequenceTappedIndices = newTapped)
            if (newTapped.size == challenge.numbers.size) {
                proceedToNextChallenge()
            }
        } else {
            // Wrong - reset
            _uiState.value = _uiState.value.copy(
                sequenceTappedIndices = emptySet(),
                wrongAttempts = _uiState.value.wrongAttempts + 1,
                totalWrongAttempts = _uiState.value.totalWrongAttempts + 1
            )
        }
    }

    // F3: Typing challenge
    fun updateTypingInput(text: String) {
        _uiState.value = _uiState.value.copy(typingInput = text)
    }

    fun submitTyping() {
        val challenge = _uiState.value.challenge as? Challenge.TypingChallenge ?: return
        if (_uiState.value.typingInput.trim().equals(challenge.phrase, ignoreCase = true)) {
            proceedToNextChallenge()
        } else {
            _uiState.value = _uiState.value.copy(
                wrongAttempts = _uiState.value.wrongAttempts + 1,
                totalWrongAttempts = _uiState.value.totalWrongAttempts + 1
            )
        }
    }

    fun submitVoicePhrase(recognizedText: String) {
        val challenge = _uiState.value.challenge as? Challenge.VoicePhraseChallenge ?: return
        val cleanTranscript = recognizedText.trim()
        if (VoicePhraseMatcher.matches(challenge.phrase, cleanTranscript)) {
            _uiState.value = _uiState.value.copy(
                voiceTranscript = cleanTranscript,
                voiceStatus = appContext.getString(R.string.alarmfiring_voice_matched),
                voiceStatusTone = ChallengeNoticeTone.SUCCESS
            )
            proceedToNextChallenge()
        } else {
            _uiState.value = _uiState.value.copy(
                voiceTranscript = cleanTranscript,
                voiceStatus = if (cleanTranscript.isBlank()) {
                    appContext.getString(R.string.alarmfiring_voice_no_phrase)
                } else {
                    appContext.getString(R.string.alarmfiring_voice_heard, cleanTranscript)
                },
                voiceStatusTone = ChallengeNoticeTone.PROBLEM,
                wrongAttempts = _uiState.value.wrongAttempts + 1,
                totalWrongAttempts = _uiState.value.totalWrongAttempts + 1
            )
        }
    }

    fun submitHandwriting(strokes: List<InkStroke>, width: Float, height: Float) {
        val challenge = _uiState.value.challenge as? Challenge.HandwritingChallenge ?: return
        if (strokes.none { it.points.size >= 2 }) {
            markHandwritingWrong(appContext.getString(R.string.alarmfiring_handwriting_draw_first))
            return
        }
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(
                handwritingBusy = true,
                handwritingStatus = appContext.getString(R.string.alarmfiring_handwriting_checking),
                handwritingStatusTone = ChallengeNoticeTone.PROGRESS
            )
            val result = digitalInkChallengeRecognizer.recognize(
                DigitalInkRecognitionRequest(
                    strokes = strokes,
                    canvasWidth = width,
                    canvasHeight = height,
                    expectedText = challenge.targetText
                )
            )
            when {
                !result.isAvailable -> _uiState.value = _uiState.value.copy(
                    handwritingBusy = false,
                    handwritingStatus = result.unavailableReason
                        ?: appContext.getString(R.string.alarmfiring_handwriting_recognition_is_unavailable_type_the),
                    handwritingStatusTone = ChallengeNoticeTone.PROBLEM
                )
                HandwritingChallengeMatcher.matches(challenge.targetText, result.candidates) -> {
                    _uiState.value = _uiState.value.copy(
                        handwritingBusy = false,
                        handwritingStatus = appContext.getString(R.string.alarmfiring_handwriting_matched),
                        handwritingStatusTone = ChallengeNoticeTone.SUCCESS
                    )
                    proceedToNextChallenge()
                }
                else -> markHandwritingWrong(
                    message = result.candidates.firstOrNull()?.let { candidate ->
                        appContext.getString(R.string.alarmfiring_recognized_draw_again, candidate, challenge.targetText)
                    } ?: appContext.getString(R.string.alarmfiring_no_handwriting_match_draw_again, challenge.targetText)
                )
            }
        }
    }

    fun submitHandwritingFallback(text: String) {
        val challenge = _uiState.value.challenge as? Challenge.HandwritingChallenge ?: return
        val cleanText = text.trim()
        if (HandwritingChallengeMatcher.matches(challenge.targetText, listOf(cleanText))) {
            _uiState.value = _uiState.value.copy(
                handwritingStatus = appContext.getString(R.string.alarmfiring_handwriting_typed_matched),
                handwritingStatusTone = ChallengeNoticeTone.SUCCESS
            )
            proceedToNextChallenge()
        } else {
            markHandwritingWrong(
                if (cleanText.isBlank()) {
                    appContext.getString(R.string.alarmfiring_handwriting_type_or_draw)
                } else {
                    appContext.getString(
                        R.string.alarmfiring_handwriting_typed_mismatch,
                        cleanText,
                        challenge.targetText
                    )
                }
            )
        }
    }

    private fun markHandwritingWrong(message: String) {
        if (_uiState.value.challenge !is Challenge.HandwritingChallenge) return
        _uiState.value = _uiState.value.copy(
            handwritingBusy = false,
            handwritingStatus = message,
            handwritingStatusTone = ChallengeNoticeTone.PROBLEM,
            wrongAttempts = _uiState.value.wrongAttempts + 1,
            totalWrongAttempts = _uiState.value.totalWrongAttempts + 1
        )
    }

    // F4: Walk-steps challenge
    fun updateStepCount(steps: Int) {
        val challenge = _uiState.value.challenge as? Challenge.WalkChallenge ?: return
        _uiState.value = _uiState.value.copy(currentSteps = steps)
        if (steps >= challenge.requiredSteps) {
            proceedToNextChallenge()
        }
    }

    fun onWalkChallengeUnavailable(message: String) {
        if (_uiState.value.challenge !is Challenge.WalkChallenge) return
        _uiState.value = _uiState.value.copy(
            walkStatus = message,
            walkFallbackAllowed = true
        )
    }

    fun continueWalkChallengeWithoutSensor() {
        if (_uiState.value.challenge !is Challenge.WalkChallenge) return
        if (!_uiState.value.walkFallbackAllowed) return
        proceedToNextChallenge()
    }

    // F2: NFC scan challenge
    fun onNfcTagDetected(tagId: String) {
        val challenge = _uiState.value.challenge as? Challenge.NfcChallenge ?: return
        if (tagId.equals(challenge.registeredTagId, ignoreCase = true)) {
            proceedToNextChallenge()
        } else {
            _uiState.value = _uiState.value.copy(
                nfcScanStatus = appContext.getString(R.string.alarmfiring_nfc_wrong_tag),
                wrongAttempts = _uiState.value.wrongAttempts + 1,
                totalWrongAttempts = _uiState.value.totalWrongAttempts + 1
            )
        }
    }

    // F1: Barcode/QR scan challenge
    fun onBarcodeDetected(value: String) {
        val challenge = _uiState.value.challenge as? Challenge.BarcodeChallenge ?: return
        if (value == challenge.registeredValue) {
            proceedToNextChallenge()
        } else {
            _uiState.value = _uiState.value.copy(
                barcodeScanStatus = appContext.getString(R.string.alarmfiring_barcode_wrong_code),
                wrongAttempts = _uiState.value.wrongAttempts + 1,
                totalWrongAttempts = _uiState.value.totalWrongAttempts + 1
            )
        }
    }

    // v1.2.0: Maze challenge - move to adjacent cell
    fun tapMazeCell(cellIndex: Int) {
        val challenge = _uiState.value.challenge as? Challenge.MazeChallenge ?: return
        val currentPos = _uiState.value.mazeCurrentPos
        val size = challenge.gridSize

        // Check adjacency (up/down/left/right only)
        val currentRow = currentPos / size
        val currentCol = currentPos % size
        val targetRow = cellIndex / size
        val targetCol = cellIndex % size
        val isAdjacent = (kotlin.math.abs(currentRow - targetRow) + kotlin.math.abs(currentCol - targetCol)) == 1

        if (!isAdjacent || cellIndex in challenge.walls) return

        _uiState.value = _uiState.value.copy(mazeCurrentPos = cellIndex)
        if (cellIndex == challenge.endPos) {
            proceedToNextChallenge()
        }
    }

    // v1.2.0: Wi-Fi challenge - update current SSID
    fun updateWifiSsid(ssid: String) {
        val challenge = _uiState.value.challenge as? Challenge.WifiChallenge ?: return
        _uiState.value = _uiState.value.copy(
            wifiCurrentSsid = ssid,
            wifiStatus = "",
        )
        if (challenge.requiredSsid.isBlank() && ssid.isNotBlank()) {
            proceedToNextChallenge()
        } else if (ssid == challenge.requiredSsid) {
            proceedToNextChallenge()
        }
    }

    /**
     * Android only reveals the connected SSID to an app holding a location
     * permission, so the check can be impossible through no fault of the user.
     * Offering "continue anyway" turned the challenge into a one-tap bypass
     * from anywhere, so swap in a solvable challenge instead and say why.
     */
    fun onWifiChallengeUnavailable(message: String) {
        val alarm = currentAlarm ?: _uiState.value.alarm ?: return
        if (_uiState.value.challenge !is Challenge.WifiChallenge) return
        val substitute = buildChallengeForType(WIFI_SUBSTITUTE_CHALLENGE, alarm) ?: return
        _uiState.value = _uiState.value.copy(
            challenge = substitute,
            challengeSolved = false,
            challengeStartedAtMillis = System.currentTimeMillis(),
            wifiCurrentSsid = "",
            wifiStatus = message,
        )
    }

    fun onLocationDismissLocation(latitude: Double, longitude: Double) {
        val alarm = currentAlarm ?: _uiState.value.alarm ?: return
        if (!alarm.locationDismissEnabled) return
        val result = LocationDismissPolicy.check(
            targetLatitude = alarm.locationDismissLat,
            targetLongitude = alarm.locationDismissLng,
            radiusMeters = alarm.locationDismissRadius,
            currentLatitude = latitude,
            currentLongitude = longitude
        )
        if (result == null) {
            _uiState.value = _uiState.value.copy(
                locationDismissReady = true,
                locationDismissDistanceMeters = null,
                locationDismissStatus = appContext.getString(R.string.alarmfiring_location_not_locked)
            )
            return
        }

        val distance = result.distanceMeters.toInt()
        val remaining = (result.radiusMeters - distance).coerceAtLeast(0)
        _uiState.value = _uiState.value.copy(
            locationDismissReady = result.outsideFence,
            locationDismissDistanceMeters = result.distanceMeters,
            locationDismissStatus = if (result.outsideFence) {
                appContext.getString(R.string.location_dismiss_status_confirmed, distance)
            } else {
                appContext.getString(R.string.location_dismiss_status_inside, distance, remaining)
            }
        )
    }

    fun onLocationDismissUnavailable(message: String) {
        val alarm = currentAlarm ?: _uiState.value.alarm ?: return
        if (!alarm.locationDismissEnabled) return
        _uiState.value = _uiState.value.copy(
            locationDismissReady = false,
            locationDismissStatus = message
        )
    }

    /**
     * v1.11.2 (ALA-85): Generic entry point for technical hardware/service
     * failures (Shake watchdog, NFC adapter null). Swaps the active
     * challenge for MATH_MEDIUM for the remainder of this firing session.
     */
    fun handleTechnicalFailure(errorCode: String) {
        val alarm = currentAlarm ?: _uiState.value.alarm ?: return
        // Defensive: don't loop if math itself fails (unlikely as it has no dependencies).
        if (_uiState.value.challenge?.type == ChallengeType.MATH_MEDIUM) return

        val substitute = buildChallengeForType(ChallengeType.MATH_MEDIUM, alarm) ?: return
        _uiState.value = _uiState.value.copy(
            challenge = substitute,
            challengeSolved = false,
            challengeNotice = appContext.getString(R.string.firing_challenge_technical_failure),
            // Reset state related to sensor-backed progress
            shakeCount = 0,
            nfcScanStatus = ""
        )
        Log.w("AlarmFiringViewModel", "Technical failure ($errorCode); swapped to Math fallback")
    }

    // v1.2.0: Squat challenge
    fun updateSquatCount(count: Int) {
        val challenge = _uiState.value.challenge as? Challenge.SquatChallenge ?: return
        _uiState.value = _uiState.value.copy(squatCount = count)
        if (count >= challenge.requiredSquats) {
            proceedToNextChallenge()
        }
    }

    // v1.15.0: Push-up challenge
    fun updatePushUpCount(count: Int) {
        val challenge = _uiState.value.challenge as? Challenge.PushUpChallenge ?: return
        _uiState.value = _uiState.value.copy(pushUpCount = count)
        if (count >= challenge.requiredPushUps) {
            proceedToNextChallenge()
        }
    }

    /**
     * Sensor-backed exercise challenges (squat/push-up) have no accelerometer on
     * some devices. Without a fallback the alarm would be undismissable, so
     * surface a "Continue without sensor" affordance exactly like the walk/wifi
     * challenges do.
     */
    fun onExerciseChallengeUnavailable(message: String) {
        val challenge = _uiState.value.challenge
        if (challenge !is Challenge.SquatChallenge && challenge !is Challenge.PushUpChallenge) return
        _uiState.value = _uiState.value.copy(
            exerciseStatus = message,
            exerciseFallbackAllowed = true
        )
    }

    fun continueExerciseChallengeWithoutSensor() {
        val challenge = _uiState.value.challenge
        if (challenge !is Challenge.SquatChallenge && challenge !is Challenge.PushUpChallenge) return
        if (!_uiState.value.exerciseFallbackAllowed) return
        proceedToNextChallenge()
    }

    // v1.15.0: Plank hold challenge — accumulate seconds while the phone is held level
    private var plankJob: kotlinx.coroutines.Job? = null

    fun onPlankHoldStart() {
        if (_uiState.value.challenge !is Challenge.PlankHoldChallenge) return
        if (_uiState.value.plankHoldActive) return
        _uiState.value = _uiState.value.copy(plankHoldActive = true)
        plankJob?.cancel()
        plankJob = viewModelScope.launch {
            val challenge = _uiState.value.challenge as? Challenge.PlankHoldChallenge ?: return@launch
            var elapsed = _uiState.value.plankHoldSeconds
            while (elapsed < challenge.requiredSeconds) {
                kotlinx.coroutines.delay(1000)
                if (!_uiState.value.plankHoldActive) return@launch
                elapsed++
                _uiState.value = _uiState.value.copy(plankHoldSeconds = elapsed)
                if (elapsed >= challenge.requiredSeconds) {
                    proceedToNextChallenge()
                    return@launch
                }
            }
        }
    }

    fun onPlankHoldBreak() {
        plankJob?.cancel()
        _uiState.value = _uiState.value.copy(plankHoldActive = false)
    }

    // v1.5.0: Simon-says — play the sequence then accept taps
    private var simonJob: kotlinx.coroutines.Job? = null
    private fun playSimonSequence(challenge: Challenge.SimonSaysChallenge) {
        simonJob?.cancel()
        simonJob = viewModelScope.launch {
            kotlinx.coroutines.delay(500)
            for (idx in challenge.sequence) {
                _uiState.value = _uiState.value.copy(simonPlayingIndex = idx)
                kotlinx.coroutines.delay(challenge.showDurationMs)
                _uiState.value = _uiState.value.copy(simonPlayingIndex = -1)
                kotlinx.coroutines.delay(200)
            }
            // Playback done — state already idle (playingIndex = -1).
        }
    }

    // v1.6.0: Emoji memory — reveal all cards briefly then flip face-down
    private var emojiMemoryJob: kotlinx.coroutines.Job? = null
    private fun startEmojiReveal(challenge: Challenge.EmojiMemoryChallenge) {
        emojiMemoryJob?.cancel()
        emojiMemoryJob = viewModelScope.launch {
            _uiState.value = _uiState.value.copy(emojiMemoryPhase = EmojiMemoryPhase.REVEALING)
            kotlinx.coroutines.delay(challenge.revealDurationMs)
            _uiState.value = _uiState.value.copy(
                emojiMemoryPhase = EmojiMemoryPhase.INPUT,
                emojiFlippedIndices = emptySet()
            )
        }
    }

    fun onSimonPadTap(index: Int) {
        val challenge = _uiState.value.challenge as? Challenge.SimonSaysChallenge ?: return
        if (_uiState.value.simonPlayingIndex >= 0) return // ignore taps during playback
        val nextExpected = challenge.sequence.getOrNull(_uiState.value.simonInputIndices.size) ?: return
        if (index == nextExpected) {
            val updated = _uiState.value.simonInputIndices + index
            _uiState.value = _uiState.value.copy(simonInputIndices = updated)
            if (updated.size == challenge.sequence.size) {
                proceedToNextChallenge()
            }
        } else {
            _uiState.value = _uiState.value.copy(
                simonInputIndices = emptyList(),
                simonErrorFlash = true,
                wrongAttempts = _uiState.value.wrongAttempts + 1,
                totalWrongAttempts = _uiState.value.totalWrongAttempts + 1
            )
            // Flash briefly then replay the sequence from the start.
            viewModelScope.launch {
                kotlinx.coroutines.delay(700)
                _uiState.value = _uiState.value.copy(simonErrorFlash = false)
                playSimonSequence(challenge)
            }
        }
    }

    // v1.5.0: Date-backwards typing
    fun updateDateBackwardsInput(input: String) {
        _uiState.value = _uiState.value.copy(dateBackwardsInput = input)
    }
    fun submitDateBackwards() {
        val challenge = _uiState.value.challenge as? Challenge.DateBackwardsChallenge ?: return
        if (_uiState.value.dateBackwardsInput.trim() == challenge.expectedInput) {
            proceedToNextChallenge()
        } else {
            _uiState.value = _uiState.value.copy(
                wrongAttempts = _uiState.value.wrongAttempts + 1,
                totalWrongAttempts = _uiState.value.totalWrongAttempts + 1
            )
        }
    }

    // v1.5.0: Stroop color-word pick
    fun onStroopPick(index: Int) {
        val challenge = _uiState.value.challenge as? Challenge.StroopChallenge ?: return
        if (index == challenge.inkColorIndex) {
            proceedToNextChallenge()
        } else {
            _uiState.value = _uiState.value.copy(
                wrongAttempts = _uiState.value.wrongAttempts + 1,
                totalWrongAttempts = _uiState.value.totalWrongAttempts + 1
            )
        }
    }

    // v1.6.0: Rock-paper-scissors
    fun onRpsPick(choice: RpsChoice) {
        val challenge = _uiState.value.challenge as? Challenge.RockPaperScissorsChallenge ?: return
        val computerChoice = RpsChoice.entries.random()
        val outcome = when {
            choice == computerChoice -> RpsOutcome.DRAW
            (choice == RpsChoice.ROCK    && computerChoice == RpsChoice.SCISSORS) ||
            (choice == RpsChoice.SCISSORS && computerChoice == RpsChoice.PAPER)   ||
            (choice == RpsChoice.PAPER   && computerChoice == RpsChoice.ROCK)     -> RpsOutcome.WIN
            else -> RpsOutcome.LOSE
        }
        val newRound = RpsRoundResult(choice, computerChoice, outcome)
        val newPlayerWins   = _uiState.value.rpsPlayerWins   + if (outcome == RpsOutcome.WIN)  1 else 0
        val newComputerWins = _uiState.value.rpsComputerWins + if (outcome == RpsOutcome.LOSE) 1 else 0
        _uiState.value = _uiState.value.copy(
            rpsRounds       = _uiState.value.rpsRounds + newRound,
            rpsPlayerWins   = newPlayerWins,
            rpsComputerWins = newComputerWins
        )
        when {
            newPlayerWins >= challenge.requiredWins -> proceedToNextChallenge()
            newComputerWins >= challenge.requiredWins -> _uiState.value = _uiState.value.copy(
                rpsPlayerWins   = 0,
                rpsComputerWins = 0,
                rpsRounds       = emptyList(),
                wrongAttempts   = _uiState.value.wrongAttempts + 1,
                totalWrongAttempts = _uiState.value.totalWrongAttempts + 1
            )
        }
    }

    // v1.6.0: Emoji memory card flip
    fun onEmojiCardFlip(index: Int) {
        val challenge = _uiState.value.challenge as? Challenge.EmojiMemoryChallenge ?: return
        val state = _uiState.value
        if (state.emojiMemoryPhase != EmojiMemoryPhase.INPUT) return
        if (index in state.emojiMatchedIndices || index in state.emojiFlippedIndices) return
        // Only allow flipping if fewer than 2 cards are currently face-up
        if (state.emojiFlippedIndices.size >= 2) return
        val newFlipped = state.emojiFlippedIndices + index
        _uiState.value = state.copy(emojiFlippedIndices = newFlipped)
        if (newFlipped.size == 2) {
            val (a, b) = newFlipped.toList()
            if (challenge.cards[a] == challenge.cards[b]) {
                val newMatched = state.emojiMatchedIndices + a + b
                _uiState.value = _uiState.value.copy(
                    emojiFlippedIndices = emptySet(),
                    emojiMatchedIndices = newMatched
                )
                if (newMatched.size == challenge.cards.size) proceedToNextChallenge()
            } else {
                viewModelScope.launch {
                    kotlinx.coroutines.delay(1000)
                    _uiState.value = _uiState.value.copy(
                        emojiFlippedIndices = emptySet(),
                        wrongAttempts = _uiState.value.wrongAttempts + 1,
                        totalWrongAttempts = _uiState.value.totalWrongAttempts + 1
                    )
                }
            }
        }
    }

    // v1.6.0: Typing speed challenge
    fun onTypingSpeedInputChange(text: String) {
        val state = _uiState.value
        val newStart = if (state.typingSpeedStartTime == 0L && text.isNotEmpty()) {
            System.currentTimeMillis()
        } else {
            state.typingSpeedStartTime
        }
        _uiState.value = state.copy(typingSpeedInput = text, typingSpeedStartTime = newStart)
    }

    fun submitTypingSpeed() {
        val challenge = _uiState.value.challenge as? Challenge.TypingSpeedChallenge ?: return
        val state = _uiState.value
        val input = state.typingSpeedInput.trim()
        val targetWords = challenge.phrase.split(" ").map { it.lowercase().filter { c -> c.isLetter() } }
        val inputWords  = input.split(" ").map { it.lowercase().filter { c -> c.isLetter() } }
        // Count missing AND extra words as errors, and only credit words up to
        // the target length toward WPM — otherwise padding the input with junk
        // words inflates the numerator and defeats the speed gate.
        val errors = targetWords.zip(inputWords).count { (t, i) -> t != i } +
                kotlin.math.abs(targetWords.size - inputWords.size)
        val elapsedMs = maxOf(if (state.typingSpeedStartTime > 0L) System.currentTimeMillis() - state.typingSpeedStartTime else 1L, 1L)
        val countedWords = inputWords.size.coerceAtMost(targetWords.size)
        val wpm = (countedWords.toLong() * 60000L / elapsedMs).toInt()
        if (wpm >= challenge.minWpm && errors <= challenge.maxErrors) {
            proceedToNextChallenge()
        } else {
            _uiState.value = _uiState.value.copy(
                typingSpeedInput = "",
                typingSpeedStartTime = 0L,
                wrongAttempts = _uiState.value.wrongAttempts + 1,
                totalWrongAttempts = _uiState.value.totalWrongAttempts + 1
            )
        }
    }

    // v1.6.0: Wordle challenge
    fun updateWordleInput(text: String) {
        if (_uiState.value.wordleGameOver) return
        _uiState.value = _uiState.value.copy(
            wordleCurrentInput = text.uppercase().filter { it.isLetter() }.take(5)
        )
    }

    fun submitWordleGuess() {
        val challenge = _uiState.value.challenge as? Challenge.WordleChallenge ?: return
        val state = _uiState.value
        if (state.wordleGameOver) return
        val guess = state.wordleCurrentInput
        if (guess.length != 5) return
        val newGuesses = state.wordleGuesses + guess
        val won = guess == challenge.target
        val outOfGuesses = newGuesses.size >= challenge.maxGuesses && !won
        _uiState.value = state.copy(
            wordleGuesses = newGuesses,
            wordleCurrentInput = "",
            wordleGameOver = outOfGuesses
        )
        if (won) {
            proceedToNextChallenge()
        } else if (outOfGuesses) {
            // Reset with a fresh word after showing the answer briefly
            viewModelScope.launch {
                kotlinx.coroutines.delay(2500)
                val newChallenge = ChallengeGenerator.generate(ChallengeType.WORDLE)
                        as? Challenge.WordleChallenge ?: return@launch
                _uiState.value = _uiState.value.copy(
                    challenge = newChallenge,
                    wordleGuesses = emptyList(),
                    wordleCurrentInput = "",
                    wordleGameOver = false,
                    wrongAttempts = _uiState.value.wrongAttempts + 1,
                    totalWrongAttempts = _uiState.value.totalWrongAttempts + 1
                )
            }
        }
    }

    // v1.4.0: Count-the-Sheep challenge
    fun onSheepTapped() {
        val challenge = _uiState.value.challenge as? Challenge.CountSheepChallenge ?: return
        val next = _uiState.value.sheepTapped + 1
        _uiState.value = _uiState.value.copy(sheepTapped = next)
        if (next >= challenge.targetCount) {
            proceedToNextChallenge()
        }
    }

    fun onGoatTapped() {
        if (_uiState.value.challenge !is Challenge.CountSheepChallenge) return
        _uiState.value = _uiState.value.copy(
            sheepTapped = maxOf(0, _uiState.value.sheepTapped - 1),
            sheepWrongTaps = _uiState.value.sheepWrongTaps + 1,
            wrongAttempts = _uiState.value.wrongAttempts + 1,
            totalWrongAttempts = _uiState.value.totalWrongAttempts + 1
        )
    }

    // F16: Photo match challenge
    fun onPhotoTaken(similarityScore: Float) {
        // Score 0.0–1.0; fire solved if >= 0.65
        if (similarityScore >= 0.65f) {
            proceedToNextChallenge()
        } else {
            _uiState.value = _uiState.value.copy(
                photoMatchStatus = appContext.getString(
                    R.string.alarmfiring_photo_no_match,
                    (similarityScore * 100).toInt()
                ),
                wrongAttempts = _uiState.value.wrongAttempts + 1,
                totalWrongAttempts = _uiState.value.totalWrongAttempts + 1
            )
        }
    }

    fun onPhotoCaptureUnavailable(message: String) {
        if (_uiState.value.challenge !is Challenge.PhotoMatchChallenge) return
        _uiState.value = _uiState.value.copy(photoMatchStatus = message)
    }

    // Memory pattern challenge
    fun onMemoryShowComplete() {
        _uiState.value = _uiState.value.copy(memoryPhase = MemoryPhase.INPUT)
    }

    fun tapMemoryTile(index: Int) {
        val challenge = _uiState.value.challenge as? Challenge.MemoryPatternChallenge ?: return
        if (_uiState.value.memoryPhase != MemoryPhase.INPUT) return

        val tapped = _uiState.value.memoryTappedIndices
        val nextExpectedIndex = tapped.size

        // Validate the tile matches the next expected position in the pattern sequence
        if (nextExpectedIndex < challenge.pattern.size && index == challenge.pattern[nextExpectedIndex]) {
            val newTapped = tapped + index
            _uiState.value = _uiState.value.copy(memoryTappedIndices = newTapped)
            if (newTapped.size == challenge.pattern.size) {
                proceedToNextChallenge()
            }
        } else {
            // Wrong tile - show pattern again and reset
            _uiState.value = _uiState.value.copy(
                memoryPhase = MemoryPhase.WRONG,
                memoryTappedIndices = emptySet(),
                wrongAttempts = _uiState.value.wrongAttempts + 1,
                totalWrongAttempts = _uiState.value.totalWrongAttempts + 1
            )
            // After a delay the screen should transition back to SHOWING
            viewModelScope.launch {
                kotlinx.coroutines.delay(1500)
                _uiState.value = _uiState.value.copy(memoryPhase = MemoryPhase.SHOWING)
            }
        }
    }

    fun startPvtTrial() {
        _uiState.value = _uiState.value.copy(pvtWaiting = true, pvtStimulusShown = false, pvtLastReaction = null)
        viewModelScope.launch {
            val delayMs = (2000L..8000L).random()
            kotlinx.coroutines.delay(delayMs)
            if (_uiState.value.pvtWaiting) {
                _uiState.value = _uiState.value.copy(
                    pvtStimulusShown = true,
                    pvtStimulusShownAt = android.os.SystemClock.elapsedRealtime()
                )
            }
        }
    }

    fun onPvtReaction() {
        val state = _uiState.value
        val challenge = state.challenge as? Challenge.PvtChallenge ?: return
        if (!state.pvtStimulusShown) return
        val reactionMs = android.os.SystemClock.elapsedRealtime() - state.pvtStimulusShownAt
        val reactions = state.pvtReactionTimes + reactionMs
        val trialIndex = state.pvtTrialIndex + 1
        _uiState.value = state.copy(
            pvtReactionTimes = reactions,
            pvtTrialIndex = trialIndex,
            pvtStimulusShown = false,
            pvtWaiting = false,
            pvtLastReaction = reactionMs
        )
        if (trialIndex >= challenge.totalTrials) {
            val avg = reactions.average().toLong()
            if (avg <= challenge.maxAverageMs) {
                proceedToNextChallenge()
            } else {
                _uiState.value = _uiState.value.copy(
                    pvtFailed = true,
                    wrongAttempts = _uiState.value.wrongAttempts + 1,
                    totalWrongAttempts = _uiState.value.totalWrongAttempts + 1
                )
                viewModelScope.launch {
                    kotlinx.coroutines.delay(2500)
                    _uiState.value = _uiState.value.copy(
                        pvtTrialIndex = 0,
                        pvtReactionTimes = emptyList(),
                        pvtStimulusShown = false,
                        pvtWaiting = false,
                        pvtLastReaction = null,
                        pvtFailed = false
                    )
                }
            }
        }
    }

    fun onPvtFalseStart() {
        _uiState.value = _uiState.value.copy(
            pvtWaiting = false,
            pvtStimulusShown = false,
            pvtLastReaction = -1L,
            wrongAttempts = _uiState.value.wrongAttempts + 1,
            totalWrongAttempts = _uiState.value.totalWrongAttempts + 1
        )
    }

    fun onSpotDifferencePick(index: Int) {
        val challenge = _uiState.value.challenge as? Challenge.SpotDifferenceChallenge ?: return
        if (index == challenge.changedIndex) {
            proceedToNextChallenge()
        } else {
            _uiState.value = _uiState.value.copy(
                wrongAttempts = _uiState.value.wrongAttempts + 1,
                totalWrongAttempts = _uiState.value.totalWrongAttempts + 1
            )
        }
    }

    fun onChessMateMovePick(move: String) {
        val challenge = _uiState.value.challenge as? Challenge.ChessMateChallenge ?: return
        if (move == challenge.puzzle.answer) {
            proceedToNextChallenge()
        } else {
            _uiState.value = _uiState.value.copy(
                wrongAttempts = _uiState.value.wrongAttempts + 1,
                totalWrongAttempts = _uiState.value.totalWrongAttempts + 1
            )
        }
    }

    fun onRsvpReadingChoice(choice: String) {
        val challenge = _uiState.value.challenge as? Challenge.RsvpReadingChallenge ?: return
        if (choice.equals(challenge.answer, ignoreCase = true)) {
            proceedToNextChallenge()
        } else {
            _uiState.value = _uiState.value.copy(
                wrongAttempts = _uiState.value.wrongAttempts + 1,
                totalWrongAttempts = _uiState.value.totalWrongAttempts + 1
            )
        }
    }

    companion object {
        /** Stand-in when the Wi-Fi check cannot run at all. */
        private val WIFI_SUBSTITUTE_CHALLENGE = ChallengeType.MATH_MEDIUM

    }
}
