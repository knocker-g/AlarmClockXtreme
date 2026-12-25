package com.sysadmindoc.alarmclock.ui.alarmfiring

import android.Manifest
import android.app.KeyguardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.sysadmindoc.alarmclock.R
import com.sysadmindoc.alarmclock.data.local.entity.AlarmIncidentEvent
import com.sysadmindoc.alarmclock.data.repository.AlarmIncidentRepository
import com.sysadmindoc.alarmclock.domain.AlarmScheduler
import com.sysadmindoc.alarmclock.service.AlarmFireDismissContract
import com.sysadmindoc.alarmclock.service.AlarmGeneration
import com.sysadmindoc.alarmclock.service.AlarmService
import com.sysadmindoc.alarmclock.ui.alarmfiring.challenges.Challenge
import com.sysadmindoc.alarmclock.ui.theme.AlarmClockXtremeTheme
import com.sysadmindoc.alarmclock.util.FlipDetector
import com.sysadmindoc.alarmclock.util.PhotoMatcher
import com.sysadmindoc.alarmclock.util.ProximityCoverDetector
import com.sysadmindoc.alarmclock.util.ShakeDetector
import com.sysadmindoc.alarmclock.util.SquatDetector
import com.sysadmindoc.alarmclock.util.PushUpDetector
import com.sysadmindoc.alarmclock.util.StepCounterListener
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

/**
 * Full-screen Activity shown when an alarm fires.
 * Shows on lock screen, turns screen on, handles dismiss challenges.
 */
@AndroidEntryPoint
class AlarmFiringActivity : ComponentActivity() {

    @Inject lateinit var alarmIncidentRepository: AlarmIncidentRepository

    private val viewModel: AlarmFiringViewModel by viewModels()
    private var shakeDetector: ShakeDetector? = null
    private var squatDetector: SquatDetector? = null
    private var pushUpDetector: PushUpDetector? = null
    private var stepCounterListener: StepCounterListener? = null
    private var flipDetector: FlipDetector? = null
    private var coverDetector: ProximityCoverDetector? = null
    private var nfcAdapter: NfcAdapter? = null
    private var nfcDispatchEnabled = false
    private var alarmId: Long = -1
    private var scheduledAt: Long = 0L
    private var fireId: String = ""
    private var firedAt: Long = 0L
    private var alarmState: String = "FIRING"
    private var refireAt: Long = 0L
    private var canonicalEnvelope: AlarmFireDismissContract.CanonicalEnvelope? = null
    private var terminalActionDispatched = false
    private var terminalCommitted = false
    private var canonicalChallengePaused = false
    private var canonicalChallengeUnlockedDispatched = false

    @androidx.annotation.VisibleForTesting
    internal var testCanonicalBridgeProvider: (() -> com.sysadmindoc.alarmclock.domain.session.AlarmSessionRuntimeBridge?)? = null

    @androidx.annotation.VisibleForTesting
    internal var testCanonicalBridgeResolutionOverride: (() -> com.sysadmindoc.alarmclock.domain.session.CanonicalBridgeResolution)? = null

    internal var testClockAndBootProvider: (() -> Triple<Long, Long, Long>)? = null

    @androidx.annotation.VisibleForTesting
    internal var testIsChangingConfigurationsOverride: Boolean? = null

    @androidx.annotation.VisibleForTesting
    internal var testStartForegroundServiceOverride: ((Intent) -> Unit)? = null

    private fun resolveBridgeResolution(): com.sysadmindoc.alarmclock.domain.session.CanonicalBridgeResolution {
        return com.sysadmindoc.alarmclock.domain.session.resolveCanonicalBridge(
            context = this,
            testBridgeProvider = testCanonicalBridgeProvider,
            testResolutionOverride = testCanonicalBridgeResolutionOverride
        )
    }

    private fun currentCanonicalEnvelope(): AlarmFireDismissContract.CanonicalEnvelope? {
        val state = viewModel.uiState.value
        if (state.sessionId.isNotBlank() && state.sessionVersion > 0L && state.occurrenceKey.isNotBlank()) {
            return AlarmFireDismissContract.CanonicalEnvelope(
                sessionId = state.sessionId,
                sessionVersion = state.sessionVersion,
                generation = state.sessionGeneration,
                revision = state.sessionRevision,
                occurrenceKey = state.occurrenceKey,
                ownerLeaseEpoch = state.ownerLeaseEpoch,
                leaseWatermark = state.leaseWatermark,
                leaseToken = state.leaseToken
            )
        }
        return canonicalEnvelope
    }
    private var wifiPollingJob: kotlinx.coroutines.Job? = null
    private var pendingCrossSessionRefreshJob: kotlinx.coroutines.Job? = null
    private var walkPermissionRequestInFlight = false
    private var wifiPermissionRequestInFlight = false
    private var locationDismissPermissionRequestInFlight = false
    private var locationDismissListener: LocationListener? = null

    // F16: Camera launcher for photo-match challenge
    private val photoLauncher = registerForActivityResult(ActivityResultContracts.TakePicturePreview()) { bitmap ->
        if (bitmap != null) {
            val challenge = viewModel.uiState.value.challenge as? Challenge.PhotoMatchChallenge ?: return@registerForActivityResult
            lifecycleScope.launch(Dispatchers.Default) {
                val score = PhotoMatcher.compare(this@AlarmFiringActivity, bitmap, challenge.referencePhotoUri)
                withContext(Dispatchers.Main) {
                    viewModel.onPhotoTaken(score)
                }
            }
        } else {
            viewModel.onPhotoCaptureUnavailable("No photo captured. Try again.")
        }
    }

    private val cameraPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            photoLauncher.launch(null)
        } else {
            viewModel.onPhotoCaptureUnavailable("Camera permission is required for photo match.")
        }
    }

    private val activityRecognitionPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        walkPermissionRequestInFlight = false
        if (granted) {
            startWalkSteps()
        } else {
            viewModel.onWalkChallengeUnavailable("Activity recognition permission is required to count steps on this device.")
        }
    }

    private val wifiLocationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        wifiPermissionRequestInFlight = false
        if (granted) {
            startWifiPolling()
        } else {
            viewModel.onWifiChallengeUnavailable("Location permission is required for Android to reveal the current Wi-Fi network name.")
        }
    }

    private val locationDismissPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        locationDismissPermissionRequestInFlight = false
        if (granted) {
            startLocationDismissMonitoring()
        } else {
            viewModel.onLocationDismissUnavailable(getString(R.string.location_dismiss_permission_required))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        alarmId = intent?.getLongExtra(AlarmScheduler.EXTRA_ALARM_ID, -1) ?: -1
        scheduledAt = intent?.getLongExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, 0L) ?: 0L
        fireId = intent?.getStringExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID).orEmpty()
        firedAt = intent?.getLongExtra(AlarmService.EXTRA_FIRED_AT, 0L) ?: 0L
        alarmState = intent?.getStringExtra(AlarmService.EXTRA_ALARM_STATE) ?: "FIRING"
        refireAt = intent?.getLongExtra(AlarmService.EXTRA_REFIRE_AT, 0L) ?: 0L
        val intentEnvelope = AlarmFireDismissContract.CanonicalEnvelope.fromIntent(intent)
        val savedEnvelope = savedInstanceState?.let { restoreCanonicalEnvelope(it) }
        canonicalEnvelope = selectPreferredCanonicalEnvelope(intentEnvelope, savedEnvelope)
        if (savedInstanceState != null && savedInstanceState.getString(KEY_PROCESS_TOKEN) == PROCESS_INSTANCE_TOKEN) {
            canonicalChallengePaused = savedInstanceState.getBoolean(KEY_CANONICAL_CHALLENGE_PAUSED, false)
            canonicalChallengeUnlockedDispatched = savedInstanceState.getBoolean(KEY_CANONICAL_CHALLENGE_UNLOCKED_DISPATCHED, false)
            terminalActionDispatched = savedInstanceState.getBoolean(KEY_TERMINAL_ACTION_DISPATCHED, false)
        }
        if (alarmId > 0L && fireId.isBlank()) {
            fireId = AlarmIncidentEvent.fireIdFor(alarmId, scheduledAt)
        }
        val bridgeResolution = resolveBridgeResolution()
        if (bridgeResolution is com.sysadmindoc.alarmclock.domain.session.CanonicalBridgeResolution.DependencyFailure) {
            if (alarmId > 0L) {
                recordIncidentAsync(
                    type = AlarmIncidentEvent.TYPE_ACTIVITY_LAUNCH,
                    status = AlarmIncidentEvent.STATUS_FAILED,
                    reasonCode = "FIRING_ACTIVITY_REJECTED_BRIDGE_DEPENDENCY_FAILURE"
                )
            }
            finish()
            return
        }
        val isBridgeActive = bridgeResolution is com.sysadmindoc.alarmclock.domain.session.CanonicalBridgeResolution.Active
        if (isBridgeActive && (canonicalEnvelope == null || !canonicalEnvelope!!.isValid)) {
            if (alarmId > 0L) {
                recordIncidentAsync(
                    type = AlarmIncidentEvent.TYPE_ACTIVITY_LAUNCH,
                    status = AlarmIncidentEvent.STATUS_SKIPPED,
                    reasonCode = "FIRING_ACTIVITY_REJECTED_MISSING_OR_INVALID_ENVELOPE"
                )
            }
            finish()
            return
        }
        val rejectReason = AlarmService.shouldRejectFiringUiLaunch(
            alarmId = alarmId,
            scheduledAt = scheduledAt,
            fireId = fireId,
            incomingState = alarmState,
            ignoreLegacyActiveAlarm = isBridgeActive,
            allowSnoozedState = isBridgeActive,
            allowWakeCheckActiveState = isBridgeActive
        )
        if (rejectReason != null) {
            if (alarmId > 0L) {
                recordIncidentAsync(
                    type = AlarmIncidentEvent.TYPE_ACTIVITY_LAUNCH,
                    status = AlarmIncidentEvent.STATUS_SKIPPED,
                    reasonCode = "FIRING_ACTIVITY_REJECTED_$rejectReason"
                )
            }
            finish()
            return
        }
        recordIncidentAsync(
            type = AlarmIncidentEvent.TYPE_ACTIVITY_LAUNCH,
            status = AlarmIncidentEvent.STATUS_RECEIVED,
            reasonCode = "FIRING_ACTIVITY_CREATED"
        )
        if (testCanonicalBridgeProvider != null ||
            testCanonicalBridgeResolutionOverride != null ||
            testClockAndBootProvider != null
        ) {
            testCanonicalBridgeProvider?.let { viewModel.testCanonicalBridgeProvider = it }
            testCanonicalBridgeResolutionOverride?.let { viewModel.testCanonicalBridgeResolutionOverride = it }
            testClockAndBootProvider?.let { viewModel.testClockAndBootProvider = it }
            viewModel.reloadForTesting()
        }
        val nfc = NfcAdapter.getDefaultAdapter(this)
        nfcAdapter = nfc

        // v1.11.2 (ALA-85): Early check for missing NFC hardware if the first challenge needs it.
        if (nfc == null) {
            val state = viewModel.uiState.value
            if (state.challenge is Challenge.NfcChallenge) {
                viewModel.handleTechnicalFailure("NFC_HARDWARE_MISSING")
            }
        }

        // Always shown over the lock screen. This is deliberately not
        // configurable: an alarm the user cannot reach without entering a PIN
        // at 6am is a broken alarm. Label privacy is handled separately by
        // "Hide alarm labels on public surfaces". Asking to dismiss the keyguard
        // here would bring the PIN page up over the stop button.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                        WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }

        // Prevent accidental dismiss via back button
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { /* Block back press during alarm */ }
        })

        @Suppress("DEPRECATION")
        window.addFlags(
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
            WindowManager.LayoutParams.FLAG_ALLOW_LOCK_WHILE_SCREEN_ON
        )

        // Observe challenge type and start/stop appropriate sensors
        lifecycleScope.launch {
            viewModel.uiState.collectLatest { state ->
                val challenge = state.challenge
                when {
                    challenge is Challenge.ShakeChallenge && !state.challengeSolved -> startShakeDetection()
                    else -> stopShakeDetection()
                }
                when {
                    challenge is Challenge.WalkChallenge && !state.challengeSolved -> startWalkSteps()
                    else -> stopWalkSteps()
                }
                when {
                    challenge is Challenge.SquatChallenge && !state.challengeSolved -> startSquatDetection()
                    else -> stopSquatDetection()
                }
                when {
                    challenge is Challenge.PushUpChallenge && !state.challengeSolved -> startPushUpDetection()
                    else -> stopPushUpDetection()
                }
                when {
                    challenge is Challenge.WifiChallenge && !state.challengeSolved -> startWifiPolling()
                    else -> stopWifiPolling()
                }
                when {
                    state.alarm?.locationDismissEnabled == true && !state.locationDismissReady -> startLocationDismissMonitoring()
                    else -> stopLocationDismissMonitoring()
                }
                when {
                    challenge is Challenge.NfcChallenge && !state.challengeSolved -> {
                        if (nfcAdapter == null) {
                            viewModel.handleTechnicalFailure("NFC_HARDWARE_MISSING")
                        } else {
                            enableNfcForegroundDispatch()
                        }
                    }
                    else -> disableNfcForegroundDispatch()
                }
            }
        }

        if (isBridgeActive) {
            lifecycleScope.launch {
                viewModel.uiState.collect { state ->
                    if (!state.actionInFlight && !terminalCommitted && terminalActionDispatched) {
                        terminalActionDispatched = false
                    }
                }
            }
            lifecycleScope.launch {
                var hadPublishedCanonicalEnvelope = false
                AlarmService.activeCanonicalEnvelope.collect { env ->
                    if (env != null) {
                        hadPublishedCanonicalEnvelope = true
                        val cur = canonicalEnvelope
                        val sameImmutableSession = cur != null &&
                            env.sessionId == cur.sessionId &&
                            env.occurrenceKey == cur.occurrenceKey &&
                            env.generation == cur.generation &&
                            env.revision == cur.revision
                        val attachFromReadOnly = sameImmutableSession &&
                            !cur.hasOperationalLease &&
                            env.hasOperationalLease &&
                            env.sessionVersion >= cur.sessionVersion
                        val advanceSameLease = sameImmutableSession &&
                            cur.hasOperationalLease &&
                            env.hasOperationalLease &&
                            env.ownerLeaseEpoch == cur.ownerLeaseEpoch &&
                            env.leaseToken == cur.leaseToken &&
                            env.sessionVersion >= cur.sessionVersion &&
                            env.leaseWatermark >= cur.leaseWatermark
                        val leaseRotatedForSameSession = sameImmutableSession &&
                            cur!!.hasOperationalLease &&
                            env.hasOperationalLease &&
                            (env.ownerLeaseEpoch != cur.ownerLeaseEpoch || env.leaseToken != cur.leaseToken) &&
                            env.sessionVersion >= cur.sessionVersion &&
                            env.leaseWatermark >= cur.leaseWatermark

                        if (attachFromReadOnly) {
                            pendingCrossSessionRefreshJob?.cancel()
                            pendingCrossSessionRefreshJob = null
                            viewModel.syncCanonicalEnvelope(env)
                            if (viewModel.uiState.value.leaseToken == env.leaseToken ||
                                viewModel.rebindCanonicalLeaseFromAuthoritativeEnvelope(env)
                            ) {
                                canonicalEnvelope = env
                            }
                        } else if (advanceSameLease) {
                            pendingCrossSessionRefreshJob?.cancel()
                            pendingCrossSessionRefreshJob = null
                            viewModel.syncCanonicalEnvelope(env)
                            canonicalEnvelope = env
                        } else if (leaseRotatedForSameSession) {
                            pendingCrossSessionRefreshJob?.cancel()
                            pendingCrossSessionRefreshJob = null
                            if (viewModel.rebindCanonicalLeaseFromAuthoritativeEnvelope(env)) {
                                canonicalEnvelope = env
                            }
                        } else if (cur != null && env.sessionId != cur.sessionId) {
                            if (env.hasOperationalLease &&
                                lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)
                            ) {
                                if (pendingCrossSessionRefreshJob?.isActive != true) {
                                    pendingCrossSessionRefreshJob = lifecycleScope.launch {
                                        delay(1_000L)
                                        viewModel.refreshCanonicalProjection()
                                    }
                                }
                            } else {
                                pendingCrossSessionRefreshJob?.cancel()
                                pendingCrossSessionRefreshJob = null
                                viewModel.refreshCanonicalProjection()
                            }
                        }
                    } else if (hadPublishedCanonicalEnvelope && !terminalCommitted) {
                        pendingCrossSessionRefreshJob?.cancel()
                        pendingCrossSessionRefreshJob = null
                        viewModel.refreshCanonicalProjection()
                    }
                }
            }
            lifecycleScope.launch {
                AlarmService.canonicalUiActionEvents.collect { event ->
                    val currentEnv = currentCanonicalEnvelope()
                    when (event) {
                        is AlarmService.CanonicalUiActionEvent.Committed -> {
                            if (viewModel.matchesPendingCanonicalAction(event, currentEnv?.sessionId, alarmId)) {
                                terminalCommitted = true
                                viewModel.clearPendingCanonicalAction()
                                finish()
                            }
                        }
                        is AlarmService.CanonicalUiActionEvent.Rejected -> {
                            if (viewModel.matchesPendingCanonicalAction(event, currentEnv?.sessionId, alarmId) &&
                                !terminalCommitted
                            ) {
                                terminalActionDispatched = false
                                viewModel.clearPendingCanonicalAction()
                                viewModel.refreshCanonicalProjection()
                            }
                        }
                    }
                }
            }
            lifecycleScope.launch {
                viewModel.uiState.collect { state ->
                    if (state.alarmLoaded &&
                        state.activeState == com.sysadmindoc.alarmclock.domain.session.AlarmSessionState.WAKE_CHECK_ACTIVE.name &&
                        state.leaseToken.isBlank() &&
                        AlarmService.activeCanonicalEnvelope.value == null
                    ) {
                        val activeBridge = (resolveBridgeResolution() as? com.sysadmindoc.alarmclock.domain.session.CanonicalBridgeResolution.Active)?.bridge
                            ?: return@collect
                        val (nowWallMs, elapsedMs, bootCount) = testClockAndBootProvider?.invoke() ?: Triple(
                            System.currentTimeMillis(),
                            android.os.SystemClock.elapsedRealtime(),
                            runCatching {
                                android.provider.Settings.Global.getLong(
                                    contentResolver,
                                    android.provider.Settings.Global.BOOT_COUNT,
                                    0L
                                )
                            }.getOrDefault(0L)
                        )
                        val elected = activeBridge.electForegroundOwner(
                            nowWallClockMs = nowWallMs,
                            elapsedRealtimeMs = elapsedMs,
                            bootCount = bootCount
                        )
                        if (elected is com.sysadmindoc.alarmclock.domain.session.LifoForegroundElectionResult.ForegroundOwner &&
                            elected.session.sessionId == state.sessionId &&
                            elected.session.sessionState == com.sysadmindoc.alarmclock.domain.session.AlarmSessionState.WAKE_CHECK_ACTIVE.name
                        ) {
                            AlarmService.publishExternalCanonicalEnvelope(elected.session, elected.ownerLease)
                        }
                    }
                }
            }
        }

        if (!isBridgeActive) followRingingOccurrence()

        lifecycleScope.launch {
            combine(viewModel.uiState, viewModel.challengeAudioDucking) { state, preference ->
                ChallengeAudioDuckingCommand(
                    active = shouldDuckAlarmForChallenge(
                        enabled = preference.enabled,
                        challengePresent = state.challenge != null,
                        challengeSolved = state.challengeSolved
                    ),
                    volumePercent = preference.volumePercent
                )
            }
                .distinctUntilChanged()
                .collect { command ->
                    updateChallengeAudioDucking(command)
                }
        }

        if (isBridgeActive) {
            lifecycleScope.launch {
                viewModel.uiState
                    .map { state ->
                        CanonicalChallengeLifecycleSnapshot(
                            alarmLoaded = state.alarmLoaded,
                            activeState = state.activeState,
                            hasChallenge = state.challenge != null,
                            challengeSolved = state.challengeSolved,
                            challengeBypassAvailable = state.challengeBypassAvailable,
                            hasOperationalLease = state.leaseToken.isNotBlank() && state.ownerLeaseEpoch > 0L
                        )
                    }
                    .distinctUntilChanged()
                    .collect { snap ->
                        if (terminalActionDispatched ||
                            !snap.alarmLoaded ||
                            snap.activeState != "FIRING" ||
                            !snap.hasOperationalLease
                        ) {
                            return@collect
                        }
                        if (snap.hasChallenge && snap.challengeSolved) {
                            if (!canonicalChallengeUnlockedDispatched) {
                                canonicalChallengeUnlockedDispatched = true
                                canonicalChallengePaused = false
                                dispatchCanonicalChallengeLifecycleIntent(AlarmService.ACTION_CHALLENGE_UNLOCK)
                            }
                        } else if (snap.hasChallenge && snap.challengeBypassAvailable) {
                            if (canonicalChallengePaused) {
                                canonicalChallengePaused = false
                                dispatchCanonicalChallengeLifecycleIntent(AlarmService.ACTION_CHALLENGE_ATTEMPT_RESUME)
                            }
                        } else if (snap.hasChallenge) {
                            if (!canonicalChallengePaused && !canonicalChallengeUnlockedDispatched) {
                                canonicalChallengePaused = true
                                dispatchCanonicalChallengeLifecycleIntent(AlarmService.ACTION_CHALLENGE_ATTEMPT_PAUSE)
                            }
                        }
                    }
            }
        }

        // F6: Flip-to-snooze — only register the sensor listener when:
        //   1) the alarm has loaded, AND
        //   2) the user has explicitly enabled the global flip-to-snooze setting.
        // (Previously the detector was registered unconditionally, which both wasted
        //  battery and could snooze alarms for users who never opted in.)
        lifecycleScope.launch {
            viewModel.flipToSnoozeEnabled.collectLatest { enabled ->
                if (enabled && viewModel.uiState.value.alarm != null) {
                    startFlipDetector()
                } else {
                    stopFlipDetector()
                }
            }
        }

        // v1.4.0: Cover-to-snooze — hold a hand over the proximity sensor to snooze.
        // Registered only when the user has opted in (shares the proximity sensor
        // with FlipDetector, so we don't double-register when both are active).
        lifecycleScope.launch {
            viewModel.coverToSnoozeEnabled.collectLatest { enabled ->
                if (enabled && viewModel.uiState.value.alarm != null) {
                    startCoverDetector()
                } else {
                    stopCoverDetector()
                }
            }
        }

        // v1.5.1: Kick off flash-wake + sunrise simulation exactly once, the
        // first time the alarm becomes non-null. The jobs themselves have
        // start-guards, but previously `collectLatest` re-evaluated on every
        // state emission and cancelled the coroutine body mid-check, which
        // thrashed the dispatcher without effect.
        lifecycleScope.launch {
            viewModel.uiState
                .map { it.alarm }
                .filterNotNull()
                .distinctUntilChanged { a, b -> a.id == b.id }
                .collect { alarm ->
                    if (alarm.flashWake && alarm.gradualVolumeSeconds > 0) {
                        startFlashWake(alarm.gradualVolumeSeconds)
                    }
                    if (alarm.sunriseSimulation && alarm.sunriseMinutes > 0) {
                        startSunriseSimulation(alarm.sunriseMinutes)
                    }
                }
        }

        // v1.5.1: If the alarm row disappeared between schedule and fire,
        // the view model signals finish so we don't render a blank screen.
        lifecycleScope.launch {
            viewModel.finishEvents.collect {
                recordIncidentAsync(
                    type = AlarmIncidentEvent.TYPE_ACTIVITY_LAUNCH,
                    status = AlarmIncidentEvent.STATUS_SKIPPED,
                    reasonCode = "FIRING_ACTIVITY_FINISHED_BY_VIEWMODEL"
                )
                finish()
            }
        }

        setContent {
            val reduceMotionAndFlashing by viewModel.reduceMotionAndFlashing.collectAsStateWithLifecycle()
            AlarmClockXtremeTheme(reduceMotionAndFlashing = reduceMotionAndFlashing) {
                AlarmFiringScreen(
                    onDismiss = { dismiss() },
                    onSnooze = { gestureEnv -> snooze(customMinutes = null, snoozeAtMillis = null, gestureEnvelope = gestureEnv) },
                    onSnoozeCustom = { minutes -> snooze(minutes) },
                    onSnoozeUntil = { snoozeAtMillis -> snooze(snoozeAtMillis = snoozeAtMillis) },
                    onWakeUp = { wakeUp() },
                    onTakePhoto = { launchPhotoCapture() },
                    viewModel = viewModel
                )
            }
        }
    }

    /**
     * The alarm can end without this screen: from the notification, by the automatic stop, or because another alarm
     * takes over. The service decides; this screen only follows what it has settled for exactly this occurrence.
     */
    private fun followRingingOccurrence() {
        val shown = AlarmGeneration(alarmId, scheduledAt, fireId)
        if (!shown.isValid) return
        lifecycleScope.launch {
            var wasRegistered = false
            AlarmService.firingUiChanges.collect {
                val ended = when (AlarmService.firingUiStatus(shown)) {
                    AlarmService.Companion.FiringUiStatus.Open -> false.also { wasRegistered = true }
                    AlarmService.Companion.FiringUiStatus.Ended -> true
                    AlarmService.Companion.FiringUiStatus.Unregistered -> wasRegistered
                    is AlarmService.Companion.FiringUiStatus.ReplacedBy -> false
                }
                if (ended && !isFinishing) finish()
            }
        }
        lifecycleScope.launch {
            // In the background the new alarm brings its own screen up, and onNewIntent replaces this one.
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                AlarmService.firingUiChanges.collect {
                    val status = AlarmService.firingUiStatus(shown)
                    if (status is AlarmService.Companion.FiringUiStatus.ReplacedBy && !isFinishing) {
                        finish()
                        startActivity(
                            AlarmFireDismissContract.firingActivityIntent(
                                context = this@AlarmFiringActivity,
                                alarmId = status.ringing.alarmId,
                                scheduledAt = status.ringing.scheduledAt,
                                fireId = status.ringing.fireId,
                                firedAt = status.ringing.firedAt
                            )
                        )
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // Enable NFC foreground dispatch for NFC_SCAN challenge
        val challenge = viewModel.uiState.value.challenge
        if (challenge is Challenge.NfcChallenge) {
            enableNfcForegroundDispatch()
        }
    }

    override fun onPause() {
        super.onPause()
        disableNfcForegroundDispatch()
    }

    /**
     * The camera and the permission dialogs are not shown over the lock screen. Only a step that opens one of them
     * asks for the unlock; stopping and snoozing never do.
     */
    private fun requestUnlockForOtherScreen() {
        val keyguard = getSystemService(KeyguardManager::class.java) ?: return
        if (keyguard.isKeyguardLocked) keyguard.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {})
    }

    private fun launchPhotoCapture() {
        requestUnlockForOtherScreen()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            photoLauncher.launch(null)
        } else {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        pendingCrossSessionRefreshJob?.cancel()
        pendingCrossSessionRefreshJob = null
        // Handle NFC tag tap
        if (intent.action in listOf(
                NfcAdapter.ACTION_TAG_DISCOVERED,
                NfcAdapter.ACTION_NDEF_DISCOVERED,
                NfcAdapter.ACTION_TECH_DISCOVERED
            )
        ) {
            val tag: Tag? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(NfcAdapter.EXTRA_TAG, Tag::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(NfcAdapter.EXTRA_TAG)
            }
            tag?.let {
                val tagId = it.id.joinToString("") { byte -> "%02x".format(byte) }
                viewModel.onNfcTagDetected(tagId)
            }
            return
        }

        // An overlapping alarm preempted the one on screen: this activity is
        // singleInstance, so the second alarm's launch lands here instead of
        // creating a new instance. The ViewModel binds its alarm id from
        // SavedStateHandle at construction, so relaunch cleanly for the new
        // alarm — leaving the old screen up would show (and dismiss) an alarm
        // the service has already finalized as missed.
        val incomingAlarmId = intent.getLongExtra(AlarmScheduler.EXTRA_ALARM_ID, -1L)
        val incomingScheduledAt = intent.getLongExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, 0L)
        val incomingFireId = intent.getStringExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID).orEmpty()
            .ifBlank { if (incomingAlarmId > 0L) AlarmIncidentEvent.fireIdFor(incomingAlarmId, incomingScheduledAt) else "" }
        val incomingState = intent.getStringExtra(AlarmService.EXTRA_ALARM_STATE) ?: "FIRING"
        val incomingEnvelope = AlarmFireDismissContract.CanonicalEnvelope.fromIntent(intent)
        val bridgeResolution = resolveBridgeResolution()
        if (bridgeResolution is com.sysadmindoc.alarmclock.domain.session.CanonicalBridgeResolution.DependencyFailure) {
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_ACTIVITY_LAUNCH,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "FIRING_ACTIVITY_NEW_INTENT_REJECTED_BRIDGE_DEPENDENCY_FAILURE"
            )
            finish()
            return
        }
        val isBridgeActive = bridgeResolution is com.sysadmindoc.alarmclock.domain.session.CanonicalBridgeResolution.Active
        if (isBridgeActive && (incomingEnvelope == null || !incomingEnvelope.isValid)) {
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_ACTIVITY_LAUNCH,
                status = AlarmIncidentEvent.STATUS_SKIPPED,
                reasonCode = "FIRING_ACTIVITY_NEW_INTENT_REJECTED_INVALID_ENVELOPE"
            )
            return
        }
        val envelopeChanged = incomingEnvelope != null && incomingEnvelope != canonicalEnvelope
        val stateChanged = incomingState != alarmState
        if (incomingAlarmId != -1L && (incomingAlarmId != alarmId || incomingScheduledAt != scheduledAt || incomingFireId != fireId || envelopeChanged || stateChanged)) {
            val rejectReason = AlarmService.shouldRejectFiringUiLaunch(
                alarmId = incomingAlarmId,
                scheduledAt = incomingScheduledAt,
                fireId = incomingFireId,
                incomingState = incomingState,
                ignoreLegacyActiveAlarm = isBridgeActive,
                allowSnoozedState = isBridgeActive,
                allowWakeCheckActiveState = isBridgeActive
            )
            if (rejectReason == null) {
                finish()
                startActivity(Intent(intent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } else {
                recordIncidentAsync(
                    type = AlarmIncidentEvent.TYPE_ACTIVITY_LAUNCH,
                    status = AlarmIncidentEvent.STATUS_SKIPPED,
                    reasonCode = "FIRING_ACTIVITY_NEW_INTENT_REJECTED_$rejectReason"
                )
            }
        }
    }

    private fun enableNfcForegroundDispatch() {
        if (nfcDispatchEnabled) return
        try {
            val intent = Intent(this, AlarmFiringActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            val pi = android.app.PendingIntent.getActivity(
                this, 0, intent,
                android.app.PendingIntent.FLAG_MUTABLE
            )
            nfcAdapter?.enableForegroundDispatch(this, pi, null, null)
            nfcDispatchEnabled = true
        } catch (_: Exception) {}
    }

    private fun disableNfcForegroundDispatch() {
        if (!nfcDispatchEnabled) return
        try {
            nfcAdapter?.disableForegroundDispatch(this)
        } catch (_: Exception) {
        } finally {
            nfcDispatchEnabled = false
        }
    }

    private fun startShakeDetection() {
        if (shakeDetector != null) return
        val detector = ShakeDetector(
            context = this,
            onSensorFailure = {
                viewModel.handleTechnicalFailure("SHAKE_SENSOR_WATCHDOG_TIMEOUT")
            },
            onShake = { count ->
                viewModel.updateShakeCount(count)
            }
        )
        if (!detector.start()) {
            viewModel.handleTechnicalFailure("SHAKE_SENSOR_REGISTRATION_FAILED")
            return
        }
        shakeDetector = detector
    }

    private fun stopShakeDetection() {
        shakeDetector?.stop()
        shakeDetector = null
    }

    private fun startWalkSteps() {
        if (stepCounterListener != null) return
        if (viewModel.uiState.value.walkFallbackAllowed) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACTIVITY_RECOGNITION) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            if (!walkPermissionRequestInFlight) {
                walkPermissionRequestInFlight = true
                requestUnlockForOtherScreen()
                activityRecognitionPermissionLauncher.launch(Manifest.permission.ACTIVITY_RECOGNITION)
            }
            return
        }

        val listener = StepCounterListener(this) { steps ->
            viewModel.updateStepCount(steps)
        }
        if (!listener.isAvailable()) {
            viewModel.onWalkChallengeUnavailable("This device does not expose a step sensor.")
            return
        }
        stepCounterListener = listener.also { it.start() }
    }

    private fun stopWalkSteps() {
        stepCounterListener?.stop()
        stepCounterListener = null
    }

    private fun startSquatDetection() {
        if (squatDetector != null) return
        val detector = SquatDetector(this) { count ->
            viewModel.updateSquatCount(count)
        }
        if (!detector.isAvailable()) {
            viewModel.onExerciseChallengeUnavailable("This device does not expose a motion sensor to count squats.")
            return
        }
        squatDetector = detector.also { it.start() }
    }

    private fun stopSquatDetection() {
        squatDetector?.stop()
        squatDetector = null
    }

    private fun startPushUpDetection() {
        if (pushUpDetector != null) return
        val detector = PushUpDetector(this) { count ->
            viewModel.updatePushUpCount(count)
        }
        if (!detector.isAvailable()) {
            viewModel.onExerciseChallengeUnavailable("This device does not expose a motion sensor to count push-ups.")
            return
        }
        pushUpDetector = detector.also { it.start() }
    }

    private fun stopPushUpDetection() {
        pushUpDetector?.stop()
        pushUpDetector = null
    }

    private fun startWifiPolling() {
        if (wifiPollingJob != null) return
        // The Wi-Fi challenge is swapped out entirely when the SSID cannot
        // be read, so there is nothing left to poll for once that happens.
        if (viewModel.uiState.value.challenge !is Challenge.WifiChallenge) return
        // Android 12+ requires ACCESS_FINE_LOCATION for WifiManager.connectionInfo to
        // return a real SSID. Coarse-only always yields "<unknown ssid>" on API 31+.
        val requiredPermission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Manifest.permission.ACCESS_FINE_LOCATION
        } else {
            Manifest.permission.ACCESS_COARSE_LOCATION
        }
        if (ContextCompat.checkSelfPermission(this, requiredPermission) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            if (!wifiPermissionRequestInFlight) {
                wifiPermissionRequestInFlight = true
                requestUnlockForOtherScreen()
                wifiLocationPermissionLauncher.launch(requiredPermission)
            }
            return
        }
        val wifiManager = applicationContext.getSystemService(android.net.wifi.WifiManager::class.java)
        if (wifiManager == null) {
            viewModel.onWifiChallengeUnavailable("This device does not expose Wi-Fi connection details.")
            return
        }
        wifiPollingJob = lifecycleScope.launch {
            var unknownSsidCount = 0
            while (isActive) {
                @Suppress("DEPRECATION")
                val info = try {
                    wifiManager.connectionInfo
                } catch (_: SecurityException) {
                    viewModel.onWifiChallengeUnavailable("Android blocked access to the current Wi-Fi network name.")
                    return@launch
                }
                @Suppress("DEPRECATION")
                val rawSsid = info?.ssid?.removeSurrounding("\"") ?: ""
                if (rawSsid.isNotBlank() && rawSsid != "<unknown ssid>") {
                    unknownSsidCount = 0
                    viewModel.updateWifiSsid(rawSsid)
                } else {
                    // After 5 consecutive unknown-SSID results (~10 s), trigger the
                    // fallback so the challenge doesn't hang silently. This covers the
                    // case where the user granted coarse-only location before API 31
                    // and then upgraded, or the device simply isn't on Wi-Fi.
                    unknownSsidCount++
                    if (unknownSsidCount >= 5) {
                        viewModel.onWifiChallengeUnavailable("Unable to read the current Wi-Fi network. Make sure location is enabled and you are connected to Wi-Fi.")
                        return@launch
                    }
                }
                kotlinx.coroutines.delay(2000)
            }
        }
    }

    private fun stopWifiPolling() {
        wifiPollingJob?.cancel()
        wifiPollingJob = null
    }

    private fun startLocationDismissMonitoring() {
        if (locationDismissListener != null) return
        val alarm = viewModel.uiState.value.alarm ?: return
        if (!alarm.locationDismissEnabled || viewModel.uiState.value.locationDismissReady) return
        if (
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) !=
            PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            if (!locationDismissPermissionRequestInFlight) {
                locationDismissPermissionRequestInFlight = true
                requestUnlockForOtherScreen()
                locationDismissPermissionLauncher.launch(Manifest.permission.ACCESS_FINE_LOCATION)
            }
            return
        }

        val locationManager = getSystemService(LocationManager::class.java)
        if (locationManager == null) {
            viewModel.onLocationDismissUnavailable(getString(R.string.location_dismiss_service_unavailable))
            return
        }

        val listener = LocationListener { location: Location ->
            viewModel.onLocationDismissLocation(location.latitude, location.longitude)
        }
        locationDismissListener = listener

        val providers = listOf(
            LocationManager.GPS_PROVIDER,
            LocationManager.NETWORK_PROVIDER,
            LocationManager.PASSIVE_PROVIDER
        )
        var requestedProvider = false
        try {
            providers.forEach { provider ->
                if (!locationManager.isProviderEnabled(provider)) return@forEach
                requestedProvider = true
                @Suppress("MissingPermission")
                locationManager.requestLocationUpdates(provider, 5_000L, 10f, listener)
                @Suppress("MissingPermission")
                locationManager.getLastKnownLocation(provider)?.let { lastKnown ->
                    viewModel.onLocationDismissLocation(lastKnown.latitude, lastKnown.longitude)
                }
            }
        } catch (_: SecurityException) {
            stopLocationDismissMonitoring()
            viewModel.onLocationDismissUnavailable(getString(R.string.location_dismiss_blocked_by_android))
            return
        } catch (_: IllegalArgumentException) {
            stopLocationDismissMonitoring()
            viewModel.onLocationDismissUnavailable(getString(R.string.location_dismiss_no_provider))
            return
        }

        if (!requestedProvider) {
            stopLocationDismissMonitoring()
            viewModel.onLocationDismissUnavailable(getString(R.string.location_dismiss_turn_on_location))
        }
    }

    private fun stopLocationDismissMonitoring() {
        val listener = locationDismissListener ?: return
        runCatching {
            getSystemService(LocationManager::class.java)?.removeUpdates(listener)
        }
        locationDismissListener = null
    }

    private fun startFlipDetector() {
        if (flipDetector != null) return
        flipDetector = FlipDetector(
            context = this,
            onFaceDown = { snooze() },
            onFaceUp = { /* face-up alone does not dismiss; user must use button or swipe */ }
        ).also { it.start() }
    }

    private fun stopFlipDetector() {
        flipDetector?.stop()
        flipDetector = null
    }

    private fun startCoverDetector() {
        if (coverDetector != null) return
        coverDetector = ProximityCoverDetector(
            context = this,
            onCovered = { snooze() }
        ).also { it.start() }
    }

    private fun stopCoverDetector() {
        coverDetector?.stop()
        coverDetector = null
    }

    // v1.4.0: Per-alarm hardware-button action. Volume keys intercepted so the
    // user can snooze or dismiss without looking at the screen. NONE falls
    // through to the system's volume control.
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (viewModel.uiState.value.activeState == com.sysadmindoc.alarmclock.domain.session.AlarmSessionState.WAKE_CHECK_ACTIVE.name) {
            return super.onKeyDown(keyCode, event)
        }
        val action = viewModel.uiState.value.alarm?.hardwareButtonAction ?: "NONE"
        if (action == "NONE" || (event?.repeatCount ?: 0) > 0) {
            return super.onKeyDown(keyCode, event)
        }
        val isBridgeActive = resolveBridgeResolution() is com.sysadmindoc.alarmclock.domain.session.CanonicalBridgeResolution.Active
        val isCanonical = isBridgeActive || currentCanonicalEnvelope() != null || viewModel.uiState.value.sessionId.isNotBlank()
        return when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP,
            KeyEvent.KEYCODE_VOLUME_DOWN,
            KeyEvent.KEYCODE_HEADSETHOOK,
            KeyEvent.KEYCODE_CAMERA,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            KeyEvent.KEYCODE_MEDIA_PLAY,
            KeyEvent.KEYCODE_MEDIA_PAUSE,
            KeyEvent.KEYCODE_MEDIA_STOP,
            KeyEvent.KEYCODE_MEDIA_NEXT,
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                if (isCanonical) {
                    // KNO-43 P1-A1 (F62): In canonical mode, hardware Stop and Snooze are strictly forbidden.
                    // Explicit Button Tap (Stop) or Button Tap/Swipe (Snooze) on the screen only.
                    // Consume hardware key events without executing any action.
                    true
                } else {
                    when (keyCode) {
                        KeyEvent.KEYCODE_VOLUME_UP,
                        KeyEvent.KEYCODE_VOLUME_DOWN,
                        KeyEvent.KEYCODE_HEADSETHOOK,
                        KeyEvent.KEYCODE_CAMERA -> {
                            when (action) {
                                "SNOOZE" -> snooze()
                                "DISMISS" -> {
                                    val state = viewModel.uiState.value
                                    if (state.canDismiss && state.alarm?.holdToDismissEnabled != true) {
                                        dismiss()
                                    } else {
                                        snooze()
                                    }
                                }
                            }
                            true
                        }
                        else -> super.onKeyDown(keyCode, event)
                    }
                }
            }
            else -> super.onKeyDown(keyCode, event)
        }
    }

    private fun snooze(
        customMinutes: Int? = null,
        snoozeAtMillis: Long? = null,
        gestureEnvelope: AlarmFireDismissContract.CanonicalEnvelope? = null
    ) {
        if (viewModel.uiState.value.activeState == com.sysadmindoc.alarmclock.domain.session.AlarmSessionState.WAKE_CHECK_ACTIVE.name) {
            return
        }
        // The service refuses a snooze once a challenge alarm has spent its cap.
        // Closing the screen anyway would leave the alarm ringing with no
        // challenge on display and no way back to it.
        if (!viewModel.uiState.value.snoozeAllowed) {
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_USER_ACTION,
                status = AlarmIncidentEvent.STATUS_SKIPPED,
                reasonCode = "UI_SNOOZE_REFUSED_CAP"
            )
            return
        }
        if (terminalActionDispatched) {
            return
        }
        val bridgeResolution = resolveBridgeResolution()
        if (bridgeResolution is com.sysadmindoc.alarmclock.domain.session.CanonicalBridgeResolution.DependencyFailure) {
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_USER_ACTION,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "UI_SNOOZE_REJECTED_BRIDGE_DEPENDENCY_FAILURE"
            )
            finish()
            return
        }
        val isBridgeActive = bridgeResolution is com.sysadmindoc.alarmclock.domain.session.CanonicalBridgeResolution.Active
        val outgoingEnvelope = if (isBridgeActive) {
            val env = currentCanonicalEnvelope()
            if (env == null || !env.hasOperationalLease) {
                recordIncidentAsync(
                    type = AlarmIncidentEvent.TYPE_USER_ACTION,
                    status = AlarmIncidentEvent.STATUS_SKIPPED,
                    reasonCode = "UI_SNOOZE_REJECTED_INVALID_ENVELOPE"
                )
                finish()
                return
            }
            if (gestureEnvelope != null) {
                // KNO-43 P1-A1 (F63): Exact Gesture Authority
                // Verify that the gesture's starting envelope exactly matches the current authoritative authorization.
                // If version, lease token, lease epoch, or watermark changed mid-gesture, reject without sending Intent.
                val exactMatch = gestureEnvelope == env &&
                    gestureEnvelope.sessionId == env.sessionId &&
                    gestureEnvelope.occurrenceKey == env.occurrenceKey &&
                    gestureEnvelope.sessionVersion == env.sessionVersion &&
                    gestureEnvelope.generation == env.generation &&
                    gestureEnvelope.revision == env.revision &&
                    gestureEnvelope.ownerLeaseEpoch == env.ownerLeaseEpoch &&
                    gestureEnvelope.leaseToken == env.leaseToken &&
                    gestureEnvelope.leaseWatermark == env.leaseWatermark &&
                    gestureEnvelope.hasOperationalLease
                if (!exactMatch) {
                    recordIncidentAsync(
                        type = AlarmIncidentEvent.TYPE_USER_ACTION,
                        status = AlarmIncidentEvent.STATUS_SKIPPED,
                        reasonCode = "UI_SNOOZE_REJECTED_STALE_GESTURE_ENVELOPE"
                    )
                    // Strict requirement: no Intent sent, no new lease granted to stale gesture
                    return
                }
            }
            env
        } else {
            null
        }
        val actionRequestId = if (isBridgeActive) {
            viewModel.beginCanonicalAction(outgoingEnvelope!!.sessionVersion, AlarmService.ACTION_SNOOZE)
        } else {
            AlarmService.markActionUiClosing(AlarmGeneration(alarmId, scheduledAt, fireId), "CLOSING_SNOOZE")
            null
        }
        terminalActionDispatched = true
        val intent = AlarmFireDismissContract.snoozeServiceIntent(
            context = this,
            alarmId = alarmId,
            scheduledAt = scheduledAt,
            fireId = fireId,
            firedAt = firedAt,
            customMinutes = customMinutes,
            snoozeAtMillis = snoozeAtMillis,
            canonicalEnvelope = outgoingEnvelope,
            actionRequestId = actionRequestId
        )
        try {
            (testStartForegroundServiceOverride ?: ::startForegroundService)(intent)
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_USER_ACTION,
                status = AlarmIncidentEvent.STATUS_REQUESTED,
                reasonCode = when {
                    snoozeAtMillis != null -> "UI_SNOOZE_UNTIL_REQUESTED"
                    customMinutes != null -> "UI_CUSTOM_SNOOZE_REQUESTED"
                    else -> "UI_SNOOZE_REQUESTED"
                }
            )
        } catch (e: Exception) {
            android.util.Log.e("AlarmFiringActivity", "startForegroundService(snooze) failed", e)
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_USER_ACTION,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "UI_SNOOZE_START_FAILED_${e.javaClass.simpleName}"
            )
            if (isBridgeActive) {
                terminalActionDispatched = false
                viewModel.clearPendingCanonicalAction()
                return
            }
        }
        if (!isBridgeActive) {
            finish()
        }
    }

    private fun snooze(customMinutes: Int?, snoozeAtMillis: Long?) {
        snooze(customMinutes, snoozeAtMillis, null)
    }

    private fun wakeUp() {
        if (terminalActionDispatched) {
            return
        }
        if (viewModel.uiState.value.activeState != com.sysadmindoc.alarmclock.domain.session.AlarmSessionState.WAKE_CHECK_ACTIVE.name) {
            return
        }
        val bridgeResolution = resolveBridgeResolution()
        if (bridgeResolution is com.sysadmindoc.alarmclock.domain.session.CanonicalBridgeResolution.DependencyFailure) {
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_USER_ACTION,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "UI_WAKE_UP_REJECTED_BRIDGE_DEPENDENCY_FAILURE"
            )
            finish()
            return
        }
        val isBridgeActive = bridgeResolution is com.sysadmindoc.alarmclock.domain.session.CanonicalBridgeResolution.Active
        if (!isBridgeActive) {
            return
        }
        val outgoingEnvelope = currentCanonicalEnvelope()
        if (outgoingEnvelope == null || !outgoingEnvelope.hasOperationalLease) {
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_USER_ACTION,
                status = AlarmIncidentEvent.STATUS_SKIPPED,
                reasonCode = "UI_WAKE_UP_REJECTED_INVALID_ENVELOPE"
            )
            finish()
            return
        }
        val actionRequestId = viewModel.beginCanonicalAction(
            outgoingEnvelope.sessionVersion,
            AlarmService.ACTION_WAKE_UP
        )
        terminalActionDispatched = true
        val intent = AlarmFireDismissContract.wakeUpServiceIntent(
            context = this,
            alarmId = alarmId,
            scheduledAt = scheduledAt,
            fireId = fireId,
            firedAt = firedAt,
            canonicalEnvelope = outgoingEnvelope,
            actionRequestId = actionRequestId
        )
        try {
            (testStartForegroundServiceOverride ?: ::startForegroundService)(intent)
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_USER_ACTION,
                status = AlarmIncidentEvent.STATUS_REQUESTED,
                reasonCode = "UI_WAKE_UP_REQUESTED"
            )
        } catch (e: Exception) {
            android.util.Log.e("AlarmFiringActivity", "startForegroundService(wakeUp) failed", e)
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_USER_ACTION,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "UI_WAKE_UP_START_FAILED_${e.javaClass.simpleName}"
            )
            terminalActionDispatched = false
            viewModel.clearPendingCanonicalAction()
        }
    }

    private fun dismiss() {
        if (viewModel.uiState.value.activeState == com.sysadmindoc.alarmclock.domain.session.AlarmSessionState.WAKE_CHECK_ACTIVE.name) {
            return
        }
        if (terminalActionDispatched) {
            return
        }
        val bridgeResolution = resolveBridgeResolution()
        if (bridgeResolution is com.sysadmindoc.alarmclock.domain.session.CanonicalBridgeResolution.DependencyFailure) {
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_USER_ACTION,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "UI_DISMISS_REJECTED_BRIDGE_DEPENDENCY_FAILURE"
            )
            finish()
            return
        }
        val isBridgeActive = bridgeResolution is com.sysadmindoc.alarmclock.domain.session.CanonicalBridgeResolution.Active
        val outgoingEnvelope = if (isBridgeActive) {
            val env = currentCanonicalEnvelope()
            if (env == null || !env.hasOperationalLease) {
                recordIncidentAsync(
                    type = AlarmIncidentEvent.TYPE_USER_ACTION,
                    status = AlarmIncidentEvent.STATUS_SKIPPED,
                    reasonCode = "UI_DISMISS_REJECTED_INVALID_ENVELOPE"
                )
                finish()
                return
            }
            val currentState = viewModel.uiState.value
            if (currentState.alarmLoaded && !currentState.canDismiss) {
                recordIncidentAsync(
                    type = AlarmIncidentEvent.TYPE_USER_ACTION,
                    status = AlarmIncidentEvent.STATUS_SKIPPED,
                    reasonCode = "UI_DISMISS_REFUSED_CHALLENGE"
                )
                return
            }
            env
        } else {
            null
        }
        val actionRequestId = if (isBridgeActive) {
            viewModel.beginCanonicalAction(outgoingEnvelope!!.sessionVersion, AlarmService.ACTION_DISMISS)
        } else {
            AlarmService.markActionUiClosing(AlarmGeneration(alarmId, scheduledAt, fireId), "CLOSING_DISMISS")
            null
        }
        terminalActionDispatched = true
        val state = viewModel.uiState.value
        val challengeSolveTimeMs = state.challengeStartedAtMillis
            .takeIf { it > 0L && state.requiresChallenge }
            ?.let { (System.currentTimeMillis() - it).coerceAtLeast(0L) }
            ?: 0L
        val intent = AlarmFireDismissContract.dismissServiceIntent(
            context = this,
            alarmId = alarmId,
            scheduledAt = scheduledAt,
            fireId = fireId,
            firedAt = firedAt,
            challengeRetryCount = state.totalWrongAttempts,
            challengeSolveTimeMs = challengeSolveTimeMs,
            canonicalEnvelope = outgoingEnvelope,
            actionRequestId = actionRequestId
        )
        try {
            (testStartForegroundServiceOverride ?: ::startForegroundService)(intent)
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_USER_ACTION,
                status = AlarmIncidentEvent.STATUS_REQUESTED,
                reasonCode = "UI_DISMISS_REQUESTED"
            )
        } catch (e: Exception) {
            android.util.Log.e("AlarmFiringActivity", "startForegroundService(dismiss) failed", e)
            recordIncidentAsync(
                type = AlarmIncidentEvent.TYPE_USER_ACTION,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "UI_DISMISS_START_FAILED_${e.javaClass.simpleName}"
            )
            if (isBridgeActive) {
                terminalActionDispatched = false
                viewModel.clearPendingCanonicalAction()
                return
            }
        }
        if (!isBridgeActive) {
            finish()
        }
    }

    private var sunriseJob: kotlinx.coroutines.Job? = null
    private var flashWakeJob: kotlinx.coroutines.Job? = null

    private fun startFlashWake(durationSeconds: Int) {
        if (flashWakeJob != null) return
        flashWakeJob = lifecycleScope.launch {
            val steps = 50
            val stepDelay = (durationSeconds * 1000L) / steps
            window.attributes = window.attributes.also {
                it.screenBrightness = 0.01f
            }
            for (i in 1..steps) {
                delay(stepDelay)
                val brightness = i.toFloat() / steps
                window.attributes = window.attributes.also {
                    it.screenBrightness = brightness
                }
            }
        }
    }

    /**
     * v1.2.0: Sunrise simulation — gradually tint the window background
     * from dark red (0xFF330000) to warm yellow (0xFFFFCC00) over [minutes].
     */
    private fun startSunriseSimulation(minutes: Int) {
        if (sunriseJob != null) return
        sunriseJob = lifecycleScope.launch {
            val steps = 100
            val stepDelay = (minutes * 60 * 1000L) / steps
            for (i in 0..steps) {
                val fraction = i.toFloat() / steps
                // Interpolate RGB: dark red (51,0,0) -> warm yellow (255,204,0)
                val r = (51 + (204 * fraction)).toInt().coerceIn(0, 255)
                val g = (0 + (204 * fraction)).toInt().coerceIn(0, 255)
                val b = 0
                val color = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                window.decorView.setBackgroundColor(color)
                delay(stepDelay)
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_PROCESS_TOKEN, PROCESS_INSTANCE_TOKEN)
        outState.putBoolean(KEY_CANONICAL_CHALLENGE_PAUSED, canonicalChallengePaused)
        outState.putBoolean(KEY_CANONICAL_CHALLENGE_UNLOCKED_DISPATCHED, canonicalChallengeUnlockedDispatched)
        outState.putBoolean(KEY_TERMINAL_ACTION_DISPATCHED, terminalActionDispatched)
        currentCanonicalEnvelope()?.let { env ->
            outState.putString(AlarmFireDismissContract.EXTRA_CANONICAL_SESSION_ID, env.sessionId)
            outState.putLong(AlarmFireDismissContract.EXTRA_CANONICAL_VERSION, env.sessionVersion)
            outState.putInt(AlarmFireDismissContract.EXTRA_CANONICAL_GENERATION, env.generation)
            outState.putInt(AlarmFireDismissContract.EXTRA_CANONICAL_REVISION, env.revision)
            outState.putString(AlarmFireDismissContract.EXTRA_CANONICAL_OCCURRENCE_KEY, env.occurrenceKey)
            outState.putLong(AlarmFireDismissContract.EXTRA_CANONICAL_OWNER_EPOCH, env.ownerLeaseEpoch)
            outState.putLong(AlarmFireDismissContract.EXTRA_CANONICAL_LEASE_WATERMARK, env.leaseWatermark)
            outState.putString(AlarmFireDismissContract.EXTRA_CANONICAL_LEASE_TOKEN, env.leaseToken)
        }
    }

    private fun restoreCanonicalEnvelope(savedState: Bundle): AlarmFireDismissContract.CanonicalEnvelope? {
        val sessionId = savedState.getString(AlarmFireDismissContract.EXTRA_CANONICAL_SESSION_ID) ?: return null
        val version = savedState.getLong(AlarmFireDismissContract.EXTRA_CANONICAL_VERSION, 0L)
        val generation = savedState.getInt(AlarmFireDismissContract.EXTRA_CANONICAL_GENERATION, -1)
        val revision = savedState.getInt(AlarmFireDismissContract.EXTRA_CANONICAL_REVISION, -1)
        val occurrenceKey = savedState.getString(AlarmFireDismissContract.EXTRA_CANONICAL_OCCURRENCE_KEY) ?: return null
        val ownerEpoch = savedState.getLong(AlarmFireDismissContract.EXTRA_CANONICAL_OWNER_EPOCH, 0L)
        val leaseWatermark = savedState.getLong(AlarmFireDismissContract.EXTRA_CANONICAL_LEASE_WATERMARK, 0L)
        val leaseToken = savedState.getString(AlarmFireDismissContract.EXTRA_CANONICAL_LEASE_TOKEN).orEmpty()
        return AlarmFireDismissContract.CanonicalEnvelope(
            sessionId = sessionId,
            sessionVersion = version,
            generation = generation,
            revision = revision,
            occurrenceKey = occurrenceKey,
            ownerLeaseEpoch = ownerEpoch,
            leaseWatermark = leaseWatermark,
            leaseToken = leaseToken
        ).takeIf { it.isValid }
    }

    private fun selectPreferredCanonicalEnvelope(
        fromIntent: AlarmFireDismissContract.CanonicalEnvelope?,
        fromSavedState: AlarmFireDismissContract.CanonicalEnvelope?
    ): AlarmFireDismissContract.CanonicalEnvelope? {
        if (fromSavedState == null) return fromIntent
        if (fromIntent == null) return fromSavedState
        if (fromSavedState.sessionId == fromIntent.sessionId &&
            fromSavedState.occurrenceKey == fromIntent.occurrenceKey &&
            fromSavedState.generation == fromIntent.generation &&
            fromSavedState.revision == fromIntent.revision &&
            fromSavedState.sessionVersion >= fromIntent.sessionVersion &&
            fromSavedState.leaseWatermark >= fromIntent.leaseWatermark
        ) {
            return fromSavedState
        }
        return fromIntent
    }

    override fun onDestroy() {
        val bridgeRes = resolveBridgeResolution()
        if (bridgeRes is com.sysadmindoc.alarmclock.domain.session.CanonicalBridgeResolution.Active &&
            canonicalChallengePaused &&
            !terminalCommitted &&
            !terminalActionDispatched &&
            !(testIsChangingConfigurationsOverride ?: isChangingConfigurations) &&
            !viewModel.uiState.value.challengeSolved
        ) {
            canonicalChallengePaused = false
            dispatchCanonicalChallengeLifecycleIntent(AlarmService.ACTION_CHALLENGE_ATTEMPT_RESUME)
        }
        updateChallengeAudioDucking(ChallengeAudioDuckingCommand(active = false, volumePercent = 100))
        pendingCrossSessionRefreshJob?.cancel()
        pendingCrossSessionRefreshJob = null
        flashWakeJob?.cancel()
        sunriseJob?.cancel()
        stopShakeDetection()
        stopSquatDetection()
        stopPushUpDetection()
        stopWalkSteps()
        stopWifiPolling()
        stopLocationDismissMonitoring()
        stopFlipDetector()
        stopCoverDetector()
        super.onDestroy()
    }

    private fun dispatchCanonicalChallengeLifecycleIntent(action: String) {
        if (alarmId <= 0L || scheduledAt <= 0L) return
        val effectiveFireId = fireId.ifBlank { AlarmIncidentEvent.fireIdFor(alarmId, scheduledAt) }
        val env = currentCanonicalEnvelope() ?: return
        if (!env.hasOperationalLease) return
        val intent = when (action) {
            AlarmService.ACTION_CHALLENGE_ATTEMPT_PAUSE ->
                AlarmFireDismissContract.challengeAttemptPauseServiceIntent(
                    context = this,
                    alarmId = alarmId,
                    scheduledAt = scheduledAt,
                    fireId = effectiveFireId,
                    canonicalEnvelope = env
                )
            AlarmService.ACTION_CHALLENGE_ATTEMPT_RESUME ->
                AlarmFireDismissContract.challengeAttemptResumeServiceIntent(
                    context = this,
                    alarmId = alarmId,
                    scheduledAt = scheduledAt,
                    fireId = effectiveFireId,
                    canonicalEnvelope = env
                )
            AlarmService.ACTION_CHALLENGE_UNLOCK ->
                AlarmFireDismissContract.challengeUnlockServiceIntent(
                    context = this,
                    alarmId = alarmId,
                    scheduledAt = scheduledAt,
                    fireId = effectiveFireId,
                    canonicalEnvelope = env
                )
            else -> return
        }
        runCatching { startService(intent) }
    }

    private fun updateChallengeAudioDucking(command: ChallengeAudioDuckingCommand) {
        if (alarmId <= 0L || scheduledAt <= 0L || terminalActionDispatched) return
        val effectiveFireId = fireId.ifBlank { AlarmIncidentEvent.fireIdFor(alarmId, scheduledAt) }
        val bridgeResolution = resolveBridgeResolution()
        if (bridgeResolution is com.sysadmindoc.alarmclock.domain.session.CanonicalBridgeResolution.DependencyFailure) {
            return
        }
        val isBridgeActive = bridgeResolution is com.sysadmindoc.alarmclock.domain.session.CanonicalBridgeResolution.Active
        if (
            com.sysadmindoc.alarmclock.service.AlarmService.shouldRejectFiringUiLaunch(
                alarmId = alarmId,
                scheduledAt = scheduledAt,
                fireId = effectiveFireId,
                incomingState = null,
                ignoreLegacyActiveAlarm = isBridgeActive
            ) != null
        ) {
            return
        }
        val activeEnvelope = if (isBridgeActive) {
            val uiState = viewModel.uiState.value
            if (uiState.activeState != "FIRING") return
            if (uiState.alarmLoaded && uiState.alarm?.id != alarmId) return
            val env = currentCanonicalEnvelope()
            if (env == null || !env.hasOperationalLease) return
            env
        } else {
            val active = com.sysadmindoc.alarmclock.service.AlarmService.activeAlarm.get()
            if (
                active == null ||
                active.state != "FIRING" ||
                !active.matches(
                    com.sysadmindoc.alarmclock.service.AlarmGeneration(alarmId, scheduledAt, effectiveFireId)
                )
            ) {
                return
            }
            null
        }
        runCatching {
            val duckIntent = Intent(this, com.sysadmindoc.alarmclock.service.AlarmService::class.java)
                .setAction(com.sysadmindoc.alarmclock.service.AlarmService.ACTION_SET_CHALLENGE_DUCKING)
                .putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarmId)
                .putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, scheduledAt)
                .putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, effectiveFireId)
                .putExtra(
                    com.sysadmindoc.alarmclock.service.AlarmService.EXTRA_CHALLENGE_DUCKING_ACTIVE,
                    command.active
                )
                .putExtra(
                    com.sysadmindoc.alarmclock.service.AlarmService.EXTRA_CHALLENGE_DUCK_PERCENT,
                    command.volumePercent
                )
            activeEnvelope?.writeTo(duckIntent)
            startService(duckIntent)
        }
    }

    private fun recordIncidentAsync(
        type: String,
        status: String,
        reasonCode: String
    ) {
        if (alarmId <= 0L) return
        // Repository-owned scope: most records here are immediately followed
        // by finish(), which would cancel lifecycleScope mid-write.
        alarmIncidentRepository.recordAsync(
            alarmId = alarmId,
            fireId = fireId.ifBlank { AlarmIncidentEvent.fireIdFor(alarmId, scheduledAt) },
            scheduledAt = scheduledAt,
            type = type,
            status = status,
            reasonCode = reasonCode,
            source = "AlarmFiringActivity"
        )
    }
}

private data class CanonicalChallengeLifecycleSnapshot(
    val alarmLoaded: Boolean,
    val activeState: String,
    val hasChallenge: Boolean,
    val challengeSolved: Boolean,
    val challengeBypassAvailable: Boolean,
    val hasOperationalLease: Boolean
)

internal data class ChallengeAudioDuckingCommand(
    val active: Boolean,
    val volumePercent: Int
)

internal fun shouldDuckAlarmForChallenge(
    enabled: Boolean,
    challengePresent: Boolean,
    challengeSolved: Boolean
): Boolean = enabled && challengePresent && !challengeSolved

private const val KEY_CANONICAL_CHALLENGE_PAUSED = "acx_canonical_challenge_paused"
private const val KEY_CANONICAL_CHALLENGE_UNLOCKED_DISPATCHED = "acx_canonical_challenge_unlocked_dispatched"
private const val KEY_TERMINAL_ACTION_DISPATCHED = "acx_terminal_action_dispatched"
private const val KEY_PROCESS_TOKEN = "acx_process_instance_token"
private val PROCESS_INSTANCE_TOKEN: String = java.util.UUID.randomUUID().toString()
