package com.sysadmindoc.alarmclock.directboot

import android.app.ActivityManager
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.media.ToneGenerator
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.ResultReceiver
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.core.app.NotificationCompat
import androidx.core.os.UserManagerCompat
import com.sysadmindoc.alarmclock.BuildConfig
import com.sysadmindoc.alarmclock.R
import com.sysadmindoc.alarmclock.directboot.outputauthority.ActiveOutputHandle
import com.sysadmindoc.alarmclock.directboot.outputauthority.OutputAuthorizationResult
import com.sysadmindoc.alarmclock.directboot.outputauthority.OutputSinkType
import com.sysadmindoc.alarmclock.directboot.outputauthority.SharedOutputAuthorityGate
import com.sysadmindoc.alarmclock.service.AlarmAudioRouting
import com.sysadmindoc.alarmclock.service.isBuiltInAlarmToneAllowed
import com.sysadmindoc.alarmclock.service.releaseToneAsync
import com.sysadmindoc.alarmclock.service.AlarmService
import com.sysadmindoc.alarmclock.worker.AlarmHealthWorker
import kotlin.math.roundToInt

class DirectBootAlarmService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private var mediaPlayer: MediaPlayer? = null
    private var builtInTone: ToneGenerator? = null
    private var vibrator: Vibrator? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var currentAlarmId: Long = -1L
    private var currentTriggerTime: Long = 0L
    private var currentGeneration: Int = 0
    private var currentInstanceToken: String = ""
    private var currentRestoreEpoch: Long = 0L
    private var autoStopRunnable: Runnable? = null
    private var failSafeRunnable: Runnable? = null
    private var stopUiConfirmed: Boolean = false
    private var lastUiReadinessReason: AlarmService.Companion.FiringUiReadinessReason =
        AlarmService.Companion.FiringUiReadinessReason.READY
    private var originalAlarmStreamVolume: Int? = null
    private var currentActiveNonce: String? = null
    private var currentActiveOccurrenceKey: OutputOccurrenceKey? = null
    private var currentV2OwnerSeq: Long = 0L

    @VisibleForTesting
    internal var outputAuthorityGate: SharedOutputAuthorityGate? = null

    @VisibleForTesting
    internal var bootProvenanceProvider: ((Context) -> BootProvenance)? = null

    @VisibleForTesting
    internal var beforeV2OwnerPromoteHook: (() -> Unit)? = null

    @VisibleForTesting
    internal var v2DeliveryCapableProvider: () -> Boolean = { false }

    @VisibleForTesting
    internal var canUseFullScreenIntentProvider: (Context) -> Boolean = { ctx ->
        Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE ||
            ctx.getSystemService(NotificationManager::class.java)?.canUseFullScreenIntent() != false
    }

    @VisibleForTesting
    internal var alarmAudioManagerProvider: (Context) -> AudioManager? = { ctx ->
        ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    }

    @VisibleForTesting
    internal var builtInToneProvider: () -> ToneGenerator = {
        ToneGenerator(AudioManager.STREAM_ALARM, ToneGenerator.MAX_VOLUME)
    }

    internal fun getGate(): SharedOutputAuthorityGate =
        outputAuthorityGate ?: SharedOutputAuthorityGate.getInstance(this)

    private fun isV2OutputCapableAndAuthorized(
        deContext: Context,
        candidate: IncomingStartCandidate,
        gate: SharedOutputAuthorityGate
    ): Boolean {
        if (v2DeliveryCapableProvider() && gate.isEnabled) return true
        return BuildConfig.DEBUG &&
            DirectBootAlarmCache.isD4OccurrenceAuthorizedForService(deContext, candidate)
    }

    private fun isD4MinimalVolumeAuthorized(
        deContext: Context,
        candidate: IncomingStartCandidate
    ): Boolean {
        return BuildConfig.DEBUG &&
            DirectBootAlarmCache.isD4OccurrenceAuthorizedForService(deContext, candidate)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        acquireWakeLock()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CONFIRM_UI_VISIBLE -> {
                val windowFocused = intent.getBooleanExtra(EXTRA_UI_WINDOW_FOCUSED, false)
                val stopButtonVisible = intent.getBooleanExtra(EXTRA_STOP_BUTTON_VISIBLE, false)
                if (currentAlarmId > 0L &&
                    windowFocused &&
                    stopButtonVisible &&
                    matchesActiveOccurrence(intent, logRejections = false)
                ) {
                    stopUiConfirmed = true
                    Log.i(
                        TAG,
                        "[BFU_UI_CONFIRMED] alarmId=$currentAlarmId gen=$currentGeneration epoch=$currentRestoreEpoch " +
                            "windowFocused=$windowFocused stopButtonVisible=$stopButtonVisible"
                    )
                    if (lastUiReadinessReason == AlarmService.Companion.FiringUiReadinessReason.READY) {
                        failSafeRunnable?.let { handler.removeCallbacks(it) }
                        failSafeRunnable = null
                    }
                } else {
                    Log.w(
                        TAG,
                        "[BFU_UI_CONFIRM_IGNORED] alarmId=$currentAlarmId windowFocused=$windowFocused " +
                            "stopButtonVisible=$stopButtonVisible"
                    )
                }
                return START_NOT_STICKY
            }
            ACTION_STOP -> {
                val resultReceiver: ResultReceiver? = try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(EXTRA_STOP_RESULT_RECEIVER, ResultReceiver::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(EXTRA_STOP_RESULT_RECEIVER)
                    }
                } catch (_: Exception) {
                    null
                }

                if (currentAlarmId <= 0L) {
                    stopSelf()
                    resultReceiver?.send(STOP_RESULT_NO_ACTIVE_ALARM, null)
                    return START_NOT_STICKY
                }

                if (!matchesActiveOccurrence(intent, logRejections = true)) {
                    resultReceiver?.send(STOP_RESULT_REJECTED, null)
                    return START_NOT_STICKY
                }

                val ackBundle = Bundle().apply {
                    putLong(DirectBootAlarmReceiver.EXTRA_ALARM_ID, currentAlarmId)
                    putInt(DirectBootV2NormalIntentIdentity.EXTRA_GENERATION, currentGeneration)
                    putString(DirectBootV2NormalIntentIdentity.EXTRA_INSTANCE_TOKEN, currentInstanceToken)
                    putLong(DirectBootV2NormalIntentIdentity.EXTRA_RESTORE_EPOCH, currentRestoreEpoch)
                    putLong(DirectBootAlarmReceiver.EXTRA_TRIGGER_TIME, currentTriggerTime)
                }

                completeGateTerminalIfOwned(LegacyTerminalOutcome.CONSUMED_DISMISSED)
                stopAlarm()
                stopSelf()
                resultReceiver?.send(STOP_RESULT_ACCEPTED, ackBundle)
                return START_NOT_STICKY
            }
            ACTION_START -> startDirectBootAlarm(intent)
        }
        return START_NOT_STICKY
    }

    private fun matchesActiveOccurrence(intent: Intent, logRejections: Boolean): Boolean {
        val stopAlarmId = intent.getLongExtra(DirectBootAlarmReceiver.EXTRA_ALARM_ID, -1L)
        val stopTrig = intent.getLongExtra(DirectBootAlarmReceiver.EXTRA_TRIGGER_TIME, 0L)
        val stopGen = intent.getIntExtra(DirectBootV2NormalIntentIdentity.EXTRA_GENERATION, -1)
        val stopToken = intent.getStringExtra(DirectBootV2NormalIntentIdentity.EXTRA_INSTANCE_TOKEN)
        val stopEpoch = intent.getLongExtra(DirectBootV2NormalIntentIdentity.EXTRA_RESTORE_EPOCH, -1L)

        if (stopAlarmId != currentAlarmId) {
            if (logRejections) {
                Log.w(TAG, "Stale ACTION_STOP for alarm $stopAlarmId rejected: active alarm is $currentAlarmId")
            }
            return false
        }

        // Fail-closed Lineage Fencing: If active alarm is V2 managed, require ALL canonical fields to match
        val isV2Active = currentGeneration >= 1 && currentInstanceToken.isNotBlank()
        if (isV2Active) {
            val isValidV2Stop = stopGen == currentGeneration &&
                stopEpoch == currentRestoreEpoch &&
                stopTrig == currentTriggerTime &&
                !stopToken.isNullOrBlank() &&
                stopToken == currentInstanceToken

            if (!isValidV2Stop) {
                if (logRejections) {
                    Log.w(
                        TAG,
                        "Un-qualified or partial ACTION_STOP rejected for V2 active alarm $currentAlarmId " +
                            "(active gen=$currentGeneration, epoch=$currentRestoreEpoch, trig=$currentTriggerTime; " +
                            "stop gen=$stopGen, epoch=$stopEpoch, trig=$stopTrig, tokenPresent=${!stopToken.isNullOrBlank()})"
                    )
                }
                return false
            }
        } else {
            if (!stopToken.isNullOrBlank() || stopEpoch > 0L || stopGen > 0) {
                if (logRejections) {
                    Log.w(
                        TAG,
                        "Cross-lane V2 ACTION_STOP rejected for active Legacy V1 alarm $currentAlarmId"
                    )
                }
                return false
            }
            if (intent.hasExtra(DirectBootAlarmReceiver.EXTRA_TRIGGER_TIME) &&
                currentTriggerTime > 0L &&
                stopTrig != currentTriggerTime
            ) {
                if (logRejections) {
                    Log.w(
                        TAG,
                        "Stale Legacy V1 ACTION_STOP rejected for alarm $currentAlarmId: stopTrig=$stopTrig != active=$currentTriggerTime"
                    )
                }
                return false
            }
        }
        return true
    }

    override fun onDestroy() {
        stopAlarm()
        super.onDestroy()
    }

    private fun startDirectBootAlarm(intent: Intent) {
        val activeSnapshot = captureActiveSnapshot()
        val candidate = DirectBootServiceStartPolicy.extractCandidate(intent)

        // Stage A: Classify with neutral NOT_QUERIED storage to determine lane safely without reading V2-only DE stores.
        val stageAResult = DirectBootServiceStartPolicy.classify(
            ServiceStartClassificationInput(
                active = activeSnapshot,
                candidate = candidate,
                storage = StartStorageObservation()
            )
        )

        // Stage B: Never authorize V2 output from Stage A. Only genuine LEGACY_V1 avoids V2-only DE storage coupling.
        val decisionResult = if (stageAResult.lane == CandidateLane.LEGACY_V1) {
            stageAResult
        } else {
            val deContext = if (isDeviceProtectedStorage) this else createDeviceProtectedStorageContext()
            val storageObservation = observeStorageForCandidate(deContext, candidate)
            DirectBootServiceStartPolicy.classify(
                ServiceStartClassificationInput(
                    active = activeSnapshot,
                    candidate = candidate,
                    storage = storageObservation
                )
            )
        }

        when (decisionResult.decision) {
            ServiceStartDecision.REJECT_KEEP_OLD,
            ServiceStartDecision.UNKNOWN_KEEP_OLD,
            ServiceStartDecision.PREPARED_NEEDS_OWNER -> {
                Log.w(
                    TAG,
                    "DirectBoot ACTION_START blocked: decision=${decisionResult.decision}, " +
                        "reason=${decisionResult.reason}, lane=${decisionResult.lane}, " +
                        "candidateAlarmId=${candidate.alarmId}, activeAlarmId=${activeSnapshot.alarmId}"
                )
                if (!activeSnapshot.isActive) {
                    stopSelf()
                }
                return
            }
            ServiceStartDecision.DUPLICATE_KEEP_OLD -> {
                Log.i(
                    TAG,
                    "DirectBoot ACTION_START duplicate ignored: reason=${decisionResult.reason}, " +
                        "lane=${decisionResult.lane}, candidateAlarmId=${candidate.alarmId}, " +
                        "activeAlarmId=${activeSnapshot.alarmId}"
                )
                if (!activeSnapshot.isActive) {
                    stopSelf()
                }
                return
            }
            ServiceStartDecision.LEGACY_COMPATIBILITY_PENDING -> {
                if (decisionResult.lane != CandidateLane.LEGACY_V1 ||
                    candidate.instanceToken.isNotBlank() ||
                    candidate.restoreEpoch != 0L
                ) {
                    Log.e(
                        TAG,
                        "Fail-closed guard blocked unexpected non-legacy admission: " +
                            "lane=${decisionResult.lane}, candidateAlarmId=${candidate.alarmId}"
                    )
                    if (!activeSnapshot.isActive) {
                        stopSelf()
                    }
                    return
                }
            }
            ServiceStartDecision.V2_DURABLE_OWNER_AUTHORIZED -> {
                val gate = getGate()
                val deContext = if (isDeviceProtectedStorage) this else createDeviceProtectedStorageContext()
                if (!isV2OutputCapableAndAuthorized(deContext, candidate, gate)) {
                    Log.w(
                        TAG,
                        "V2 durable-owner output blocked by security boundary: " +
                            "v2Capable=${v2DeliveryCapableProvider()}, gateEnabled=${gate.isEnabled}"
                    )
                    val ownerRead = DirectBootDurableOwnerStore.read(deContext)
                    val handoverOwner = (ownerRead as? OwnerReadResult.Success)?.owner
                    if (handoverOwner != null) {
                        releaseHandoverPendingIfMatching(deContext, handoverOwner, candidate)
                    }
                    if (!activeSnapshot.isActive) {
                        stopSelf()
                    }
                    return
                }
                if (decisionResult.lane != CandidateLane.V2_QUALIFIED ||
                    candidate.alarmId <= 0L ||
                    candidate.triggerTime <= 0L ||
                    candidate.generation < 1 ||
                    candidate.instanceToken.isBlank() ||
                    candidate.restoreEpoch <= 0L
                ) {
                    Log.e(
                        TAG,
                        "Fail-closed guard blocked malformed V2 durable-owner admission: " +
                            "lane=${decisionResult.lane}, candidateAlarmId=${candidate.alarmId}"
                    )
                    if (!activeSnapshot.isActive) {
                        stopSelf()
                    }
                    return
                }
                startV2AuthorizedAlarm(
                    intent = intent,
                    candidate = candidate,
                    activeSnapshot = activeSnapshot
                )
                return
            }
        }

        val timeLabel = try {
            intent.getStringExtra(DirectBootAlarmReceiver.EXTRA_TIME_LABEL).orEmpty()
        } catch (_: Exception) {
            ""
        }

        val gate = getGate()
        var claimedKey: OutputOccurrenceKey? = null
        var claimedNonce: String? = null
        if (gate.isEnabled) {
            val incomingNonce = try {
                intent.getStringExtra(AlarmService.EXTRA_CLAIM_NONCE)
            } catch (_: Exception) {
                null
            }
            if (incomingNonce.isNullOrBlank()) {
                Log.w(TAG, "DirectBoot ACTION_START blocked: claimNonce missing while SharedOutputAuthorityGate is enabled")
                if (!activeSnapshot.isActive) {
                    stopSelf()
                }
                return
            }
            val key = OutputOccurrenceKey(
                alarmId = candidate.alarmId,
                scheduledAt = candidate.triggerTime,
                refireCount = 0
            )
            val auth = gate.claimOutput(
                context = this,
                key = key,
                incomingNonce = incomingNonce,
                sink = OutputSinkType.DIRECT_BOOT_SERVICE_1011,
                directBootModeOnly = true,
                roomReceiptChecker = null,
                stopPreemptedOwner = { handlePreemptedOwner(it) }
            )
            if (auth !is OutputAuthorizationResult.Authorized) {
                Log.w(TAG, "DirectBoot ACTION_START blocked by authority gate claim: $auth")
                if (!activeSnapshot.isActive) {
                    stopSelf()
                }
                return
            }
            val obs = gate.observePhysicalOutput(
                context = this,
                key = key,
                activeNonce = auth.activeNonce,
                sink = OutputSinkType.DIRECT_BOOT_SERVICE_1011,
                roomReceiptChecker = null
            )
            if (obs !is OutputAuthorizationResult.Authorized) {
                Log.w(TAG, "DirectBoot ACTION_START blocked by authority gate observePhysicalOutput: $obs")
                gate.abortClaim(this, key, auth.activeNonce, LegacyTerminalOutcome.REJECTED_NO_OUTPUT)
                if (!activeSnapshot.isActive) {
                    stopSelf()
                }
                return
            }
            claimedKey = key
            claimedNonce = auth.activeNonce
        }

        // Legacy V1 Handover Sequence: Clean up resource claims of active V1 alarm before taking over
        completeGateTerminalIfOwned(LegacyTerminalOutcome.CONSUMED_PREEMPTED)
        stopDefaultAlarmSoundInternal()
        stopVibrationInternal()
        autoStopRunnable?.let { handler.removeCallbacks(it) }
        failSafeRunnable?.let { handler.removeCallbacks(it) }
        failSafeRunnable = null
        stopUiConfirmed = false

        currentAlarmId = candidate.alarmId
        currentTriggerTime = candidate.triggerTime
        currentGeneration = candidate.generation
        currentInstanceToken = ""
        currentRestoreEpoch = 0L
        currentV2OwnerSeq = 0L
        currentActiveOccurrenceKey = claimedKey
        currentActiveNonce = claimedNonce

        val uiDispatch = dispatchUiAndDiagnose(timeLabel)
        if (!uiDispatch.foregroundPosted) {
            Log.e(TAG, "[BFU_FAIL_CLOSED] Aborting Legacy V1 audio onset because startForeground failed")
            completeGateTerminalIfOwned(LegacyTerminalOutcome.REJECTED_NO_OUTPUT)
            stopAlarm()
            stopSelf()
            return
        }

        val firedAt = System.currentTimeMillis()
        DirectBootAlarmCache.recordFired(
            context = this,
            alarmId = candidate.alarmId,
            triggerTime = candidate.triggerTime,
            firedAt = firedAt
        )

        val soundStarted = if (candidate.playDefaultSound) {
            startDefaultAlarmSound(d4MinVolumeMode = false)
        } else {
            restoreAlarmStreamVolume()
            false
        }
        val vibrationStarted = if (candidate.vibrationEnabled) startVibration() else false
        val anyRequested = candidate.playDefaultSound || candidate.vibrationEnabled
        val anyStarted = soundStarted || vibrationStarted
        val allRequestedStarted = (!candidate.playDefaultSound || soundStarted) &&
            (!candidate.vibrationEnabled || vibrationStarted)

        val outputStatus = when {
            !anyRequested -> DirectBootAlarmCache.OUTPUT_NO_OUTPUT_REQUESTED
            allRequestedStarted -> DirectBootAlarmCache.OUTPUT_START_ACCEPTED
            anyStarted -> DirectBootAlarmCache.PARTIAL_OUTPUT_ACCEPTED
            else -> DirectBootAlarmCache.OUTPUT_START_FAILED
        }
        val outputFailed = anyRequested && !anyStarted
        DirectBootAlarmCache.recordFiredOutputOutcome(
            context = this,
            alarmId = candidate.alarmId,
            triggerTime = candidate.triggerTime,
            firedAt = firedAt,
            outputStatus = outputStatus
        )
        activeV1OutputSnapshotRef.set(
            ActiveV1OutputSnapshot(
                alarmId = candidate.alarmId,
                triggerTime = candidate.triggerTime,
                firedAt = firedAt,
                playRequested = candidate.playDefaultSound,
                vibrationRequested = candidate.vibrationEnabled,
                isAudioPlaying = soundStarted,
                isVibrating = vibrationStarted,
                isForegroundServiceActive = true,
                outputFailed = outputFailed
            )
        )

        // Schedule AutoStop (normal alarm session timeout) and Fail-Safe timeout if Stop UI unconfirmed
        val targetId = currentAlarmId
        val targetTrig = currentTriggerTime
        val targetGen = currentGeneration
        val targetToken = currentInstanceToken
        val targetEpoch = currentRestoreEpoch
        armNormalAndFailSafeTimeouts(
            targetId = targetId,
            targetTrig = targetTrig,
            targetGen = targetGen,
            targetToken = targetToken,
            targetEpoch = targetEpoch,
            readiness = uiDispatch.readiness
        )
    }

    private fun startV2AuthorizedAlarm(
        intent: Intent,
        candidate: IncomingStartCandidate,
        activeSnapshot: ActiveServiceSnapshot
    ) {
        val deContext = if (isDeviceProtectedStorage) this else createDeviceProtectedStorageContext()
        val currentBoot = currentBootProvenance()

        // 1. Re-verify HANDOVER_PENDING owner & same-boot provenance right before Arbiter & CAS promotion
        val ownerRead = DirectBootDurableOwnerStore.read(deContext)
        val handoverOwner = (ownerRead as? OwnerReadResult.Success)?.owner
        val claim = handoverOwner?.handoverClaim
        val claimMatches = handoverOwner != null &&
            handoverOwner.state == OwnerState.HANDOVER_PENDING &&
            DirectBootDurableOwnerStore.isSameBootProvenance(handoverOwner.bootProvenance, currentBoot) &&
            claim != null &&
            claim.alarmId == candidate.alarmId &&
            claim.triggerTime == candidate.triggerTime &&
            claim.generation == candidate.generation &&
            claim.instanceToken == candidate.instanceToken &&
            claim.restoreEpoch == candidate.restoreEpoch

        if (!claimMatches) {
            Log.w(
                TAG,
                "V2 ACTION_START failed-closed: HANDOVER_PENDING claim missing, non-matching, or stale boot provenance (alarmId=${candidate.alarmId})"
            )
            if (!activeSnapshot.isActive) {
                stopSelf()
            }
            return
        }

        // 2. OutputResourceArbiter acquisition (MANDATORY for V2 output under S4), strictly OUTSIDE DirectBootStorageLock
        val gate = getGate()
        if (!isV2OutputCapableAndAuthorized(deContext, candidate, gate)) {
            Log.w(
                TAG,
                "V2 ACTION_START blocked by security boundary: v2Capable=${v2DeliveryCapableProvider()}, gateEnabled=${gate.isEnabled}"
            )
            releaseHandoverPendingIfMatching(deContext, handoverOwner, candidate)
            if (!activeSnapshot.isActive) {
                stopSelf()
            }
            return
        }

        val wasV2Owned = currentV2OwnerSeq > 0L
        val key = OutputOccurrenceKey(
            alarmId = candidate.alarmId,
            scheduledAt = candidate.triggerTime,
            refireCount = 0
        )
        val nonce = gate.nextNonce("v2")
        val (acquired, preempted) = gate.arbiter.acquirePending(
            key = key,
            sink = OutputSinkType.DIRECT_BOOT_SERVICE_1011,
            activeNonce = nonce,
            stopPreemptedOwner = { handlePreemptedOwner(it) }
        )
        if (!acquired) {
            Log.w(TAG, "V2 ACTION_START blocked: OutputResourceArbiter failed to acquire or confirm stop of prior owner for $key")
            releaseHandoverPendingIfMatching(deContext, handoverOwner, candidate)
            if (!activeSnapshot.isActive) {
                stopSelf()
            }
            return
        }
        if (gate.isEnabled && preempted != null && preempted.key != key && !wasV2Owned) {
            gate.completeTerminal(this, preempted.key, preempted.activeNonce, LegacyTerminalOutcome.CONSUMED_PREEMPTED)
        }
        val v2ArbiterKey = key
        val v2ArbiterNonce = nonce

        // 3. CAS Promote HANDOVER_PENDING -> V2_ACTIVE
        beforeV2OwnerPromoteHook?.invoke()
        val now = System.currentTimeMillis()
        val activeOwnerPayload = DirectBootDurableOwner(
            schemaVersion = DirectBootDurableOwnerStore.CURRENT_SCHEMA_VERSION,
            state = OwnerState.V2_ACTIVE,
            ownerSeq = handoverOwner.ownerSeq,
            bootProvenance = currentBoot,
            handoverClaim = null,
            activeSession = ActiveOwnerSession(
                alarmId = candidate.alarmId,
                triggerTime = candidate.triggerTime,
                generation = candidate.generation,
                instanceToken = candidate.instanceToken,
                restoreEpoch = candidate.restoreEpoch
            ),
            updatedAtEpochMs = now
        )
        val promoteRes = DirectBootDurableOwnerStore.write(
            context = deContext,
            owner = activeOwnerPayload,
            expectedOwnerSeq = handoverOwner.ownerSeq
        )
        if (promoteRes !is OwnerWriteResult.Success) {
            Log.w(TAG, "V2 ACTION_START blocked: CAS promotion HANDOVER_PENDING -> V2_ACTIVE failed: $promoteRes")
            if (v2ArbiterKey != null && v2ArbiterNonce != null) {
                gate.arbiter.releaseIfMatches(v2ArbiterKey, v2ArbiterNonce)
            }
            if (!activeSnapshot.isActive) {
                stopSelf()
            }
            return
        }
        val promotedOwner = promoteRes.owner
        // An alarm of the same minute waited for this handover; it takes the output over as its own delivery.
        handler.post { DirectBootAlarmReceiver.reconcileNext(deContext, "V2_ACTIVE") }

        // 4. Stop any prior local Alarm 1 playback/autoStop now that Alarm 2 owns V2_ACTIVE
        autoStopRunnable?.let { handler.removeCallbacks(it) }
        autoStopRunnable = null
        failSafeRunnable?.let { handler.removeCallbacks(it) }
        failSafeRunnable = null
        stopUiConfirmed = false
        stopDefaultAlarmSoundInternal()
        stopVibrationInternal()
        activeV1OutputSnapshotRef.set(null)

        // 5. Reserve Fired Witness slot (OUTCOME_OUTPUT_STATUS_UNKNOWN) before starting foreground/audio
        val deliveryMode = when {
            candidate.playDefaultSound && candidate.vibrationEnabled -> DirectBootFiredWitnessRecord.MODE_SOUND_AND_VIBRATION
            candidate.playDefaultSound -> DirectBootFiredWitnessRecord.MODE_SOUND_ONLY
            candidate.vibrationEnabled -> DirectBootFiredWitnessRecord.MODE_VIBRATION_ONLY
            else -> DirectBootFiredWitnessRecord.MODE_SILENT_NOTIFICATION
        }
        val reservationRecord = DirectBootFiredWitnessRecord.createNormal(
            alarmId = candidate.alarmId,
            triggerTime = candidate.triggerTime,
            generation = candidate.generation,
            instanceToken = candidate.instanceToken,
            restoreEpoch = candidate.restoreEpoch,
            deliveryMode = deliveryMode,
            deliveryOutcome = DirectBootFiredWitnessRecord.OUTCOME_OUTPUT_STATUS_UNKNOWN,
            observedAtEpochMs = now
        )
        val reserveRes = DirectBootFiredWitnessLedger.reserveWitnessSlot(deContext, reservationRecord)
        val reserveOk = reserveRes is WitnessAppendResult.Appended || reserveRes is WitnessAppendResult.DuplicateIgnored
        if (!reserveOk) {
            Log.w(TAG, "V2 ACTION_START witness reservation failed ($reserveRes); rolling back V2_ACTIVE -> IDLE")
            releaseV2ActiveOwnerIfMatching(deContext, promotedOwner.ownerSeq, candidate)
            DirectBootMissedStore.recordMissed(
                deContext,
                DirectBootMissedRecord.createNormal(
                    alarmId = candidate.alarmId,
                    triggerTime = candidate.triggerTime,
                    missedAt = now,
                    generation = candidate.generation,
                    instanceToken = candidate.instanceToken,
                    classification = DirectBootMissedRecord.CLASSIFICATION_SERVICE_START_FAILED,
                    restoreEpoch = candidate.restoreEpoch
                )
            )
            if (v2ArbiterKey != null && v2ArbiterNonce != null) {
                gate.arbiter.releaseIfMatches(v2ArbiterKey, v2ArbiterNonce)
            }
            restoreAlarmStreamVolume()
            clearActiveFields()
            stopSelf()
            return
        }

        // 6. Activate V2 identity, foreground notification, sound, and vibration
        val timeLabel = try {
            intent.getStringExtra(DirectBootAlarmReceiver.EXTRA_TIME_LABEL).orEmpty()
        } catch (_: Exception) {
            ""
        }

        currentAlarmId = candidate.alarmId
        currentTriggerTime = candidate.triggerTime
        currentGeneration = candidate.generation
        currentInstanceToken = candidate.instanceToken
        currentRestoreEpoch = candidate.restoreEpoch
        currentV2OwnerSeq = promotedOwner.ownerSeq
        currentActiveOccurrenceKey = v2ArbiterKey
        currentActiveNonce = v2ArbiterNonce

        val d4MinVolumeMode = isD4MinimalVolumeAuthorized(deContext, candidate)
        val uiDispatch = dispatchUiAndDiagnose(timeLabel)
        val soundStarted = if (uiDispatch.foregroundPosted && candidate.playDefaultSound) {
            startDefaultAlarmSound(d4MinVolumeMode = d4MinVolumeMode)
        } else {
            if (!candidate.playDefaultSound) restoreAlarmStreamVolume()
            false
        }
        val vibStarted = if (uiDispatch.foregroundPosted && candidate.vibrationEnabled) {
            startVibration()
        } else {
            false
        }

        val deliveryOutcome = when {
            !uiDispatch.foregroundPosted ->
                DirectBootFiredWitnessRecord.OUTCOME_OUTPUT_START_FAILED
            !candidate.playDefaultSound && !candidate.vibrationEnabled ->
                DirectBootFiredWitnessRecord.OUTCOME_NO_OUTPUT_REQUESTED
            candidate.playDefaultSound && candidate.vibrationEnabled -> when {
                soundStarted && vibStarted -> DirectBootFiredWitnessRecord.OUTCOME_OUTPUT_START_ACCEPTED
                soundStarted || vibStarted -> DirectBootFiredWitnessRecord.OUTCOME_PARTIAL_OUTPUT_ACCEPTED
                else -> DirectBootFiredWitnessRecord.OUTCOME_OUTPUT_START_FAILED
            }
            candidate.playDefaultSound ->
                if (soundStarted) DirectBootFiredWitnessRecord.OUTCOME_OUTPUT_START_ACCEPTED
                else DirectBootFiredWitnessRecord.OUTCOME_OUTPUT_START_FAILED
            else ->
                if (vibStarted) DirectBootFiredWitnessRecord.OUTCOME_OUTPUT_START_ACCEPTED
                else DirectBootFiredWitnessRecord.OUTCOME_OUTPUT_START_FAILED
        }

        val updateRes = DirectBootFiredWitnessLedger.updateWitnessOutcome(
            context = deContext,
            recordId = reservationRecord.recordId,
            deliveryMode = deliveryMode,
            deliveryOutcome = deliveryOutcome
        )
        if (updateRes !is WitnessUpdateResult.Updated) {
            Log.w(TAG, "V2 Witness outcome update failed ($updateRes); preserving UNKNOWN witness reservation")
        } else {
            if (UserManagerCompat.isUserUnlocked(this) &&
                DirectBootUnlockReceiver.hasUnretiredDeRecords(deContext)
            ) {
                AlarmHealthWorker.enqueueImmediate(this)
            }
        }

        if (deliveryOutcome == DirectBootFiredWitnessRecord.OUTCOME_OUTPUT_START_FAILED) {
            Log.w(TAG, "V2 total output failure for alarmId=${candidate.alarmId}; releasing V2_ACTIVE -> IDLE and stopping")
            stopAlarm()
            stopSelf()
            return
        }

        if (!gate.arbiter.confirmObserved(v2ArbiterKey, v2ArbiterNonce)) {
            Log.w(TAG, "V2 Arbiter confirmObserved failed for $v2ArbiterKey; stopping V2 alarm")
            stopAlarm()
            stopSelf()
            return
        }

        // 7. Schedule AutoStop (normal session timeout) + Fail-Safe timeout if Stop UI unconfirmed
        val targetId = currentAlarmId
        val targetTrig = currentTriggerTime
        val targetGen = currentGeneration
        val targetToken = currentInstanceToken
        val targetEpoch = currentRestoreEpoch
        armNormalAndFailSafeTimeouts(
            targetId = targetId,
            targetTrig = targetTrig,
            targetGen = targetGen,
            targetToken = targetToken,
            targetEpoch = targetEpoch,
            readiness = uiDispatch.readiness
        )
    }

    private fun currentBootProvenance(): BootProvenance {
        bootProvenanceProvider?.let { return it(this) }
        val bootCount = try {
            android.provider.Settings.Global.getInt(
                contentResolver,
                android.provider.Settings.Global.BOOT_COUNT
            )
        } catch (_: Throwable) {
            null
        }
        val elapsed = android.os.SystemClock.elapsedRealtime().coerceAtLeast(0L)
        val bootEpoch = (System.currentTimeMillis() - elapsed).coerceAtLeast(0L)
        return BootProvenance(
            bootCount = bootCount,
            lastElapsedRealtime = elapsed,
            bootEpochEstimateMs = bootEpoch
        )
    }

    private fun releaseHandoverPendingIfMatching(
        deContext: Context,
        expectedOwner: DirectBootDurableOwner,
        candidate: IncomingStartCandidate
    ) {
        val claim = expectedOwner.handoverClaim ?: return
        if (expectedOwner.state != OwnerState.HANDOVER_PENDING ||
            claim.alarmId != candidate.alarmId ||
            claim.triggerTime != candidate.triggerTime ||
            claim.generation != candidate.generation ||
            claim.instanceToken != candidate.instanceToken ||
            claim.restoreEpoch != candidate.restoreEpoch
        ) {
            return
        }
        val idleOwner = DirectBootDurableOwner(
            schemaVersion = DirectBootDurableOwnerStore.CURRENT_SCHEMA_VERSION,
            state = OwnerState.IDLE,
            ownerSeq = expectedOwner.ownerSeq,
            bootProvenance = expectedOwner.bootProvenance,
            handoverClaim = null,
            activeSession = null,
            updatedAtEpochMs = System.currentTimeMillis()
        )
        val writeRes = DirectBootDurableOwnerStore.write(deContext, idleOwner, expectedOwnerSeq = expectedOwner.ownerSeq)
        if (writeRes is OwnerWriteResult.Success) DirectBootAlarmReceiver.reconcileNext(deContext, "HANDOVER_RELEASED")
        if (writeRes is OwnerWriteResult.Success &&
            UserManagerCompat.isUserUnlocked(this) &&
            DirectBootUnlockReceiver.hasUnretiredDeRecords(deContext)
        ) {
            AlarmHealthWorker.enqueueImmediate(this)
        }
    }

    private fun releaseV2ActiveOwnerIfMatching(
        deContext: Context,
        expectedSeq: Long,
        candidate: IncomingStartCandidate
    ) {
        if (expectedSeq <= 0L) return
        val readRes = DirectBootDurableOwnerStore.read(deContext)
        val owner = (readRes as? OwnerReadResult.Success)?.owner ?: return
        val session = owner.activeSession ?: return
        if (owner.state == OwnerState.V2_ACTIVE &&
            owner.ownerSeq == expectedSeq &&
            session.alarmId == candidate.alarmId &&
            session.triggerTime == candidate.triggerTime &&
            session.generation == candidate.generation &&
            session.instanceToken == candidate.instanceToken &&
            session.restoreEpoch == candidate.restoreEpoch
        ) {
            val idleOwner = DirectBootDurableOwner(
                schemaVersion = DirectBootDurableOwnerStore.CURRENT_SCHEMA_VERSION,
                state = OwnerState.IDLE,
                ownerSeq = expectedSeq,
                bootProvenance = owner.bootProvenance,
                handoverClaim = null,
                activeSession = null,
                updatedAtEpochMs = System.currentTimeMillis()
            )
            val writeRes = DirectBootDurableOwnerStore.write(deContext, idleOwner, expectedOwnerSeq = expectedSeq)
            if (writeRes is OwnerWriteResult.Success &&
                UserManagerCompat.isUserUnlocked(this) &&
                DirectBootUnlockReceiver.hasUnretiredDeRecords(deContext)
            ) {
                AlarmHealthWorker.enqueueImmediate(this)
            }
        }
    }

    private fun publishRinging(timeLabel: String) {
        ringingOccurrence.value = RingingOccurrence(
            currentAlarmId, currentTriggerTime, currentGeneration, currentInstanceToken, currentRestoreEpoch, timeLabel
        )
    }

    private fun clearActiveFields() {
        ringingOccurrence.value = null
        activeV1OutputSnapshotRef.set(null)
        currentAlarmId = -1L
        currentTriggerTime = 0L
        currentGeneration = 0
        currentInstanceToken = ""
        currentRestoreEpoch = 0L
        currentV2OwnerSeq = 0L
    }

    private fun handlePreemptedOwner(handle: ActiveOutputHandle): Boolean {
        if (handle.activeNonce != currentActiveNonce ||
            (currentAlarmId > 0L && handle.key.alarmId != currentAlarmId)
        ) {
            return false
        }
        autoStopRunnable?.let { handler.removeCallbacks(it) }
        failSafeRunnable?.let { handler.removeCallbacks(it) }
        failSafeRunnable = null
        stopUiConfirmed = false
        stopDefaultAlarmSoundInternal()
        stopVibrationInternal()
        if (currentInstanceToken.isBlank()) {
            activeV1OutputSnapshotRef.set(null)
        }
        currentActiveNonce = null
        currentActiveOccurrenceKey = null
        return true
    }

    private fun completeGateTerminalIfOwned(outcome: LegacyTerminalOutcome) {
        val key = currentActiveOccurrenceKey ?: return
        val nonce = currentActiveNonce ?: return
        currentActiveOccurrenceKey = null
        currentActiveNonce = null
        val gate = getGate()
        if (currentV2OwnerSeq > 0L) {
            gate.arbiter.releaseIfMatches(key, nonce)
        } else if (gate.isEnabled) {
            gate.completeTerminal(this, key, nonce, outcome)
        }
    }

    private fun captureActiveSnapshot(): ActiveServiceSnapshot {
        val active = currentAlarmId > 0L
        val playing = try {
            mediaPlayer?.isPlaying == true
        } catch (_: Exception) {
            mediaPlayer != null
        }
        val vibrating = vibrator != null
        return ActiveServiceSnapshot(
            isActive = active,
            alarmId = currentAlarmId,
            triggerTime = currentTriggerTime,
            generation = currentGeneration,
            instanceToken = currentInstanceToken,
            restoreEpoch = currentRestoreEpoch,
            isV2Managed = active && currentGeneration >= 1 && currentInstanceToken.isNotBlank(),
            isAudibleOrVibrating = active && (playing || mediaPlayer != null || builtInTone != null || vibrating),
            autoStopArmed = active && autoStopRunnable != null
        )
    }

    private fun observeStorageForCandidate(
        deContext: Context,
        candidate: IncomingStartCandidate
    ): StartStorageObservation {
        return try {
            val witnessState = DirectBootFiredWitnessLedger.readWitnesses(deContext)
            var witnessOutcome = WitnessOutcomeObservation.NOT_APPLICABLE
            val witnessStatus = when (witnessState) {
                is WitnessLedgerState.Absent,
                is WitnessLedgerState.ValidEmpty -> WitnessObservationStatus.ABSENT_OR_EMPTY
                is WitnessLedgerState.Corrupt -> WitnessObservationStatus.CORRUPT
                is WitnessLedgerState.UnsupportedSchema -> WitnessObservationStatus.UNSUPPORTED_SCHEMA
                is WitnessLedgerState.ValidWithRecords -> {
                    if (candidate.alarmId > 0L &&
                        candidate.generation >= 1 &&
                        candidate.instanceToken.isNotBlank() &&
                        candidate.restoreEpoch > 0L
                    ) {
                        val expectedRecordId = DirectBootFiredWitnessRecord.computeRecordId(
                            kind = DirectBootFiredWitnessRecord.KIND_NORMAL,
                            alarmId = candidate.alarmId,
                            triggerTime = candidate.triggerTime,
                            generation = candidate.generation,
                            instanceToken = candidate.instanceToken,
                            restoreEpoch = candidate.restoreEpoch
                        )
                        val exact = witnessState.records.firstOrNull { it.recordId == expectedRecordId }
                        if (exact != null) {
                            val fieldsMatch = exact.kind == DirectBootFiredWitnessRecord.KIND_NORMAL &&
                                exact.alarmId == candidate.alarmId &&
                                exact.triggerTime == candidate.triggerTime &&
                                exact.generation == candidate.generation &&
                                exact.instanceToken == candidate.instanceToken &&
                                exact.restoreEpoch == candidate.restoreEpoch
                            if (fieldsMatch) {
                                witnessOutcome = mapWitnessOutcome(exact.deliveryOutcome)
                                WitnessObservationStatus.PRESENT_MATCHING_EXACT
                            } else {
                                WitnessObservationStatus.PRESENT_CONFLICTING
                            }
                        } else {
                            val conflicting = witnessState.records.any {
                                it.kind == DirectBootFiredWitnessRecord.KIND_NORMAL &&
                                    it.alarmId == candidate.alarmId &&
                                    it.generation == candidate.generation &&
                                    it.instanceToken == candidate.instanceToken &&
                                    (it.restoreEpoch != candidate.restoreEpoch || it.triggerTime != candidate.triggerTime)
                            }
                            if (conflicting) WitnessObservationStatus.PRESENT_CONFLICTING
                            else WitnessObservationStatus.ABSENT_OR_EMPTY
                        }
                    } else {
                        WitnessObservationStatus.ABSENT_OR_EMPTY
                    }
                }
            }

            val ledgerState = DirectBootDeliveryLedger.readUnacknowledgedRecords(deContext)
            val ledgerStatus = when (ledgerState) {
                is LedgerStorageState.Absent,
                is LedgerStorageState.ValidEmpty -> LedgerObservationStatus.ABSENT_OR_EMPTY
                is LedgerStorageState.Corrupt -> LedgerObservationStatus.CORRUPT
                is LedgerStorageState.UnsupportedSchema -> LedgerObservationStatus.UNSUPPORTED_SCHEMA
                is LedgerStorageState.ValidWithRecords -> {
                    if (candidate.alarmId > 0L && candidate.generation >= 1 && candidate.instanceToken.isNotBlank()) {
                        val expectedRecordId = DirectBootDeliveryRecord.computeRecordId(
                            kind = DirectBootDeliveryRecord.KIND_NORMAL,
                            alarmId = candidate.alarmId,
                            triggerTime = candidate.triggerTime,
                            generation = candidate.generation,
                            instanceToken = candidate.instanceToken
                        )
                        val matched = ledgerState.records.any {
                            it.recordId == expectedRecordId && it.restoreEpoch == candidate.restoreEpoch
                        }
                        when {
                            matched -> LedgerObservationStatus.PRESENT_RECORDED
                            ledgerState.records.size >= DirectBootDeliveryLedger.MAX_CAPACITY -> LedgerObservationStatus.CAPACITY_EXHAUSTED
                            else -> LedgerObservationStatus.ABSENT_OR_EMPTY
                        }
                    } else {
                        LedgerObservationStatus.ABSENT_OR_EMPTY
                    }
                }
            }

            val queueState = DirectBootAlarmCache.inspectQueueStorageState(deContext)
            val queueStatus = when (queueState) {
                is QueueStorageState.Absent,
                is QueueStorageState.ValidEmpty -> QueueObservationStatus.ABSENT_OR_EMPTY
                is QueueStorageState.Corrupt -> QueueObservationStatus.CORRUPT
                is QueueStorageState.UnsupportedSchema -> QueueObservationStatus.UNSUPPORTED_SCHEMA
                is QueueStorageState.ValidWithItems -> {
                    val head = queueState.items.firstOrNull()
                    if (head != null &&
                        head.kind == DirectBootQueueItem.KIND_NORMAL &&
                        head.alarmId == candidate.alarmId &&
                        head.triggerTime == candidate.triggerTime &&
                        head.generation == candidate.generation &&
                        head.instanceToken == candidate.instanceToken &&
                        head.restoreEpoch == candidate.restoreEpoch
                    ) {
                        QueueObservationStatus.MATCHES_HEAD
                    } else {
                        QueueObservationStatus.NOT_QUEUE_HEAD
                    }
                }
            }

            val ownerRead = DirectBootDurableOwnerStore.read(deContext)
            val currentBoot = currentBootProvenance()
            val ownerStatus = when (ownerRead) {
                is OwnerReadResult.Absent -> DurableOwnerObservation.UNAVAILABLE_NO_DURABLE_OWNER
                is OwnerReadResult.Corrupt,
                is OwnerReadResult.UnsupportedSchema -> DurableOwnerObservation.OWNER_UNVERIFIABLE
                is OwnerReadResult.Success -> {
                    val owner = ownerRead.owner
                    when (owner.state) {
                        OwnerState.IDLE -> DurableOwnerObservation.UNAVAILABLE_NO_DURABLE_OWNER
                        OwnerState.HANDOVER_PENDING -> {
                            if (!DirectBootDurableOwnerStore.isSameBootProvenance(owner.bootProvenance, currentBoot)) {
                                DurableOwnerObservation.OWNER_UNVERIFIABLE
                            } else {
                                val claim = owner.handoverClaim
                                if (claim != null &&
                                    claim.alarmId == candidate.alarmId &&
                                    claim.triggerTime == candidate.triggerTime &&
                                    claim.generation == candidate.generation &&
                                    claim.instanceToken == candidate.instanceToken &&
                                    claim.restoreEpoch == candidate.restoreEpoch
                                ) {
                                    DurableOwnerObservation.VERIFIED_OWNER_MATCH
                                } else {
                                    DurableOwnerObservation.OWNER_CONFLICT
                                }
                            }
                        }
                        OwnerState.V2_ACTIVE -> {
                            if (!DirectBootDurableOwnerStore.isSameBootProvenance(owner.bootProvenance, currentBoot)) {
                                DurableOwnerObservation.OWNER_UNVERIFIABLE
                            } else {
                                val session = owner.activeSession
                                if (session != null &&
                                    session.alarmId == candidate.alarmId &&
                                    session.triggerTime == candidate.triggerTime &&
                                    session.generation == candidate.generation &&
                                    session.instanceToken == candidate.instanceToken &&
                                    session.restoreEpoch == candidate.restoreEpoch
                                ) {
                                    DurableOwnerObservation.VERIFIED_OWNER_MATCH
                                } else {
                                    DurableOwnerObservation.OWNER_CONFLICT
                                }
                            }
                        }
                    }
                }
            }

            StartStorageObservation(
                witnessStorageStatus = witnessStatus,
                witnessOutcome = witnessOutcome,
                deliveryLedgerStatus = ledgerStatus,
                queueStorageStatus = queueStatus,
                ownerStatus = ownerStatus
            )
        } catch (_: Exception) {
            StartStorageObservation()
        }
    }

    private fun mapWitnessOutcome(deliveryOutcome: String): WitnessOutcomeObservation {
        return when (deliveryOutcome) {
            DirectBootFiredWitnessRecord.OUTCOME_OUTPUT_STATUS_UNKNOWN -> WitnessOutcomeObservation.OUTPUT_STATUS_UNKNOWN
            DirectBootFiredWitnessRecord.OUTCOME_OUTPUT_START_ACCEPTED -> WitnessOutcomeObservation.OUTPUT_START_ACCEPTED
            DirectBootFiredWitnessRecord.OUTCOME_PARTIAL_OUTPUT_ACCEPTED -> WitnessOutcomeObservation.PARTIAL_OUTPUT_ACCEPTED
            DirectBootFiredWitnessRecord.OUTCOME_OUTPUT_START_FAILED -> WitnessOutcomeObservation.OUTPUT_START_FAILED
            DirectBootFiredWitnessRecord.OUTCOME_NO_OUTPUT_REQUESTED -> WitnessOutcomeObservation.NO_OUTPUT_REQUESTED
            else -> WitnessOutcomeObservation.NOT_APPLICABLE
        }
    }

    private fun buildNotification(timeLabel: String): Notification {
        val stopUri = android.net.Uri.parse("acx-directboot-stop://alarm/$currentAlarmId/gen/$currentGeneration/epoch/$currentRestoreEpoch/trig/$currentTriggerTime/tok/$currentInstanceToken")
        val stopIntent = Intent(this, DirectBootAlarmService::class.java).apply {
            action = ACTION_STOP
            data = stopUri
            putExtra(DirectBootAlarmReceiver.EXTRA_ALARM_ID, currentAlarmId)
            putExtra(DirectBootAlarmReceiver.EXTRA_TRIGGER_TIME, currentTriggerTime)
            putExtra(DirectBootV2NormalIntentIdentity.EXTRA_GENERATION, currentGeneration)
            putExtra(DirectBootV2NormalIntentIdentity.EXTRA_INSTANCE_TOKEN, currentInstanceToken)
            putExtra(DirectBootV2NormalIntentIdentity.EXTRA_RESTORE_EPOCH, currentRestoreEpoch)
        }
        val requestCode = (stopUri.toString().hashCode() and 0x7FFFFFFF)
        val stopPendingIntent = PendingIntent.getService(
            this,
            requestCode,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val text = when {
            timeLabel.isNotBlank() -> timeLabel
            else -> getString(R.string.direct_boot_alarm_title)
        }

        val fullScreenIntent = DirectBootAlarmActivity.fullScreenIntent(
            context = this,
            alarmId = currentAlarmId,
            timeLabel = timeLabel,
            generation = currentGeneration,
            instanceToken = currentInstanceToken,
            restoreEpoch = currentRestoreEpoch,
            triggerTime = currentTriggerTime
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_alarm)
            .setContentTitle(getString(R.string.direct_boot_alarm_title))
            .setContentText(text)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setAutoCancel(false)
            .setContentIntent(fullScreenIntent)
            .setFullScreenIntent(fullScreenIntent, true)
            .addAction(R.drawable.ic_alarm, getString(R.string.direct_boot_alarm_stop), stopPendingIntent)
        return builder.build()
    }

    private data class UiDispatchResult(
        val foregroundPosted: Boolean,
        val readiness: AlarmService.Companion.FiringUiReadinessReason
    )

    private fun assessDirectBootUiReadiness(): AlarmService.Companion.FiringUiReadinessReason {
        return AlarmService.assessFiringUiReadiness(
            context = this,
            channelId = CHANNEL_ID,
            canUseFullScreenIntentOverride = canUseFullScreenIntentProvider(this)
        )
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

    private fun dispatchUiAndDiagnose(timeLabel: String): UiDispatchResult {
        val readiness = assessDirectBootUiReadiness()
        lastUiReadinessReason = readiness
        publishRinging(timeLabel)
        val pm = getSystemService(PowerManager::class.java)
        val km = getSystemService(KeyguardManager::class.java)
        Log.i(
            TAG,
            "[BFU_UI_READINESS] reason=${readiness.name} alarmId=$currentAlarmId " +
                "unlocked=${UserManagerCompat.isUserUnlocked(this)} " +
                "interactive=${pm?.isInteractive == true} " +
                "keyguardLocked=${km?.isKeyguardLocked != false}"
        )

        val foregroundPosted = try {
            startForeground(NOTIFICATION_ID, buildNotification(timeLabel))
            true
        } catch (e: Exception) {
            Log.e(TAG, "[BFU_FOREGROUND_FAILED] alarmId=$currentAlarmId error=${e.javaClass.simpleName}", e)
            false
        }

        if (foregroundPosted &&
            readiness == AlarmService.Companion.FiringUiReadinessReason.READY &&
            canAttemptForegroundDirectActivityLaunch()
        ) {
            // Respect OS BAL constraints; calling startActivity() alone NEVER marks stopUiConfirmed=true.
            val actIntent = DirectBootAlarmActivity.intent(
                context = this,
                alarmId = currentAlarmId,
                timeLabel = timeLabel,
                generation = currentGeneration,
                instanceToken = currentInstanceToken,
                restoreEpoch = currentRestoreEpoch,
                triggerTime = currentTriggerTime
            )
            try {
                startActivity(actIntent)
                Log.i(TAG, "[BFU_DIRECT_ACTIVITY_ATTEMPT] status=INVOKED alarmId=$currentAlarmId")
            } catch (e: Exception) {
                Log.w(
                    TAG,
                    "[BFU_DIRECT_ACTIVITY_ATTEMPT] status=FAILED alarmId=$currentAlarmId error=${e.javaClass.simpleName}",
                    e
                )
            }
        }

        return UiDispatchResult(foregroundPosted = foregroundPosted, readiness = readiness)
    }

    private fun armNormalAndFailSafeTimeouts(
        targetId: Long,
        targetTrig: Long,
        targetGen: Int,
        targetToken: String,
        targetEpoch: Long,
        readiness: AlarmService.Companion.FiringUiReadinessReason
    ) {
        autoStopRunnable = Runnable {
            if (currentAlarmId == targetId &&
                currentTriggerTime == targetTrig &&
                currentGeneration == targetGen &&
                currentInstanceToken == targetToken &&
                currentRestoreEpoch == targetEpoch
            ) {
                completeGateTerminalIfOwned(LegacyTerminalOutcome.CONSUMED_AUTO_SILENCED)
                stopAlarm()
                stopSelf()
            } else {
                Log.w(TAG, "Stale AutoStop runnable ignored for alarm $targetId gen $targetGen")
            }
        }
        handler.postDelayed(autoStopRunnable!!, AUTO_STOP_MS)

        if (readiness != AlarmService.Companion.FiringUiReadinessReason.READY || !stopUiConfirmed) {
            failSafeRunnable = Runnable {
                if (currentAlarmId == targetId &&
                    currentTriggerTime == targetTrig &&
                    currentGeneration == targetGen &&
                    currentInstanceToken == targetToken &&
                    currentRestoreEpoch == targetEpoch &&
                    (lastUiReadinessReason != AlarmService.Companion.FiringUiReadinessReason.READY || !stopUiConfirmed)
                ) {
                    Log.w(
                        TAG,
                        "[BFU_FAIL_SAFE_TIMEOUT] Stopping unconfirmed/UI-denied alarm $targetId " +
                            "(readiness=${lastUiReadinessReason.name}, stopUiConfirmed=$stopUiConfirmed)"
                    )
                    completeGateTerminalIfOwned(LegacyTerminalOutcome.CONSUMED_AUTO_SILENCED)
                    stopAlarm()
                    stopSelf()
                }
            }
            handler.postDelayed(failSafeRunnable!!, FAIL_SAFE_STOP_MS)
            Log.i(
                TAG,
                "[BFU_FAIL_SAFE_ARMED] alarmId=$targetId timeoutMs=$FAIL_SAFE_STOP_MS " +
                    "readiness=${readiness.name} stopUiConfirmed=$stopUiConfirmed"
            )
        }
    }

    private fun applyD4MinimumAudibleVolume(): Pair<Int, Int>? {
        val audioManager = alarmAudioManagerProvider(this) ?: run {
            Log.e(TAG, "[BFU_D4_VOLUME_FAIL_CLOSED] AudioManager unavailable; blocking D4 audio")
            return null
        }
        return try {
            val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_ALARM)
            if (maxVol < MIN_AUDIBLE_STREAM_VOLUME) {
                Log.e(TAG, "[BFU_D4_VOLUME_FAIL_CLOSED] Invalid STREAM_ALARM maxVol=$maxVol; blocking D4 audio")
                return null
            }
            val osMin = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                audioManager.getStreamMinVolume(AudioManager.STREAM_ALARM)
            } else {
                MIN_AUDIBLE_STREAM_VOLUME
            }
            val targetMinVol = osMin.coerceAtLeast(MIN_AUDIBLE_STREAM_VOLUME).coerceAtMost(maxVol)
            val currentVol = audioManager.getStreamVolume(AudioManager.STREAM_ALARM)
            if (originalAlarmStreamVolume == null) {
                originalAlarmStreamVolume = currentVol
            }
            if (currentVol != targetMinVol) {
                audioManager.setStreamVolume(AudioManager.STREAM_ALARM, targetMinVol, 0)
            }
            val verifiedVol = audioManager.getStreamVolume(AudioManager.STREAM_ALARM)
            if (verifiedVol < MIN_AUDIBLE_STREAM_VOLUME || verifiedVol > targetMinVol) {
                Log.e(
                    TAG,
                    "[BFU_D4_VOLUME_FAIL_CLOSED] STREAM_ALARM readback verification failed: " +
                        "verifiedVol=$verifiedVol expectedMin=$targetMinVol; blocking D4 audio"
                )
                restoreAlarmStreamVolume()
                return null
            }
            verifiedVol to maxVol
        } catch (e: Exception) {
            Log.e(TAG, "[BFU_D4_VOLUME_FAIL_CLOSED] STREAM_ALARM setup failed: ${e.javaClass.simpleName}", e)
            restoreAlarmStreamVolume()
            null
        }
    }

    private fun restoreAlarmStreamVolume() {
        val original = originalAlarmStreamVolume ?: return
        originalAlarmStreamVolume = null
        val audioManager = alarmAudioManagerProvider(this) ?: return
        try {
            audioManager.setStreamVolume(AudioManager.STREAM_ALARM, original, 0)
            Log.i(TAG, "[BFU_AUDIO_VOLUME_RESTORED] streamVol=$original")
        } catch (e: Exception) {
            Log.w(TAG, "[BFU_AUDIO_VOLUME_RESTORE_FAILED] ${e.javaClass.simpleName}", e)
        }
    }

    private fun startDefaultAlarmSound(d4MinVolumeMode: Boolean = false): Boolean {
        if (d4MinVolumeMode) {
            val applied = applyD4MinimumAudibleVolume() ?: return false
            val (appliedStreamVol, maxStreamVol) = applied
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
                ?: run {
                    restoreAlarmStreamVolume()
                    return false
                }
            return try {
                mediaPlayer = MediaPlayer().apply {
                    setAudioAttributes(AlarmAudioRouting.alarmSonificationAttributes())
                    setDataSource(applicationContext, uri)
                    isLooping = true
                    prepare()
                    setVolume(D4_FIXED_LOW_PLAYER_GAIN, D4_FIXED_LOW_PLAYER_GAIN)
                    start()
                }
                Log.i(
                    TAG,
                    "[BFU_D4_AUDIO_START] alarmId=$currentAlarmId streamVol=$appliedStreamVol maxVol=$maxStreamVol gain=$D4_FIXED_LOW_PLAYER_GAIN"
                )
                true
            } catch (e: Exception) {
                Log.w(TAG, "Failed to play D4 minimum-volume direct-boot alarm sound", e)
                try {
                    mediaPlayer?.release()
                } catch (_: Exception) {
                }
                mediaPlayer = null
                restoreAlarmStreamVolume()
                false
            }
        }

        // Preserve unmodified user volume behavior for normal non-D4 alarms
        restoreAlarmStreamVolume()
        val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            ?: return false
        return try {
            mediaPlayer = MediaPlayer().apply {
                setAudioAttributes(AlarmAudioRouting.alarmSonificationAttributes())
                setDataSource(applicationContext, uri)
                isLooping = true
                prepare()
                start()
            }
            true
        } catch (e: Exception) {
            Log.w(TAG, "Failed to play default direct-boot alarm sound", e)
            try {
                mediaPlayer?.release()
            } catch (_: Exception) {
            }
            mediaPlayer = null
            startBuiltInAlarmTone()
        }
    }

    private fun startVibration(): Boolean {
        vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)
                ?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
        if (vibrator?.hasVibrator() != true) return false

        return try {
            val effect = VibrationEffect.createWaveform(
                longArrayOf(0, 500, 500, 500, 500),
                intArrayOf(0, 255, 0, 255, 0),
                0
            )
            val attributes = AlarmAudioRouting.alarmSonificationAttributes()
            @Suppress("DEPRECATION")
            vibrator?.vibrate(effect, attributes)
            true
        } catch (e: Exception) {
            Log.w(TAG, "Failed to start vibration", e)
            false
        }
    }

    /**
     * Before the first unlock the system alarm sound may not exist yet: the first media scan registers
     * it, and that scan only runs after an unlock if the device was rebooted early. Its file can also be
     * unreadable. This tone needs no file and follows the user's alarm volume. An explicit "None" in the
     * system settings (registered, but empty) stays silent.
     */
    private fun startBuiltInAlarmTone(): Boolean {
        return try {
            if (!isBuiltInAlarmToneAllowed(contentResolver)) return false
            val tone = builtInToneProvider()
            builtInTone = tone
            val started = tone.startTone(ToneGenerator.TONE_SUP_BUSY)
            Log.i(TAG, "[BFU_BUILT_IN_TONE] alarmId=$currentAlarmId started=$started")
            if (!started) stopBuiltInAlarmTone()
            started
        } catch (e: Exception) {
            Log.w(TAG, "Failed to play built-in direct-boot alarm tone", e)
            stopBuiltInAlarmTone()
            false
        }
    }

    private fun stopBuiltInAlarmTone() {
        builtInTone?.let(::releaseToneAsync)
        builtInTone = null
    }

    private fun stopDefaultAlarmSoundInternal() {
        stopBuiltInAlarmTone()
        try {
            mediaPlayer?.stop()
        } catch (_: Exception) {
        }
        try {
            mediaPlayer?.release()
        } catch (_: Exception) {
        }
        mediaPlayer = null
    }

    private fun stopVibrationInternal() {
        try {
            vibrator?.cancel()
        } catch (_: Exception) {
        }
        vibrator = null
    }

    private fun stopAlarm() {
        autoStopRunnable?.let { handler.removeCallbacks(it) }
        autoStopRunnable = null
        failSafeRunnable?.let { handler.removeCallbacks(it) }
        failSafeRunnable = null
        stopUiConfirmed = false
        lastUiReadinessReason = AlarmService.Companion.FiringUiReadinessReason.READY
        stopDefaultAlarmSoundInternal()
        stopVibrationInternal()
        completeGateTerminalIfOwned(LegacyTerminalOutcome.CONSUMED_AUTO_SILENCED)
        if (currentV2OwnerSeq > 0L && currentAlarmId > 0L) {
            val deContext = if (isDeviceProtectedStorage) this else createDeviceProtectedStorageContext()
            val activeCandidate = IncomingStartCandidate(
                alarmId = currentAlarmId,
                triggerTime = currentTriggerTime,
                generation = currentGeneration,
                instanceToken = currentInstanceToken,
                restoreEpoch = currentRestoreEpoch
            )
            releaseV2ActiveOwnerIfMatching(deContext, currentV2OwnerSeq, activeCandidate)
        }
        restoreAlarmStreamVolume()
        clearActiveFields()
        try {
            wakeLock?.takeIf { it.isHeld }?.release()
        } catch (_: Exception) {
        }
        wakeLock = null
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    private fun acquireWakeLock() {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        try {
            wakeLock = pm?.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "AlarmClockXtreme::DirectBootAlarmWakeLock"
            )?.apply {
                acquire(AUTO_STOP_MS)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Direct-boot wake lock acquisition failed", e)
        }
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notif_direct_boot_channel_name),
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = getString(R.string.notif_direct_boot_channel_description)
            setBypassDnd(true)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            setSound(null, null)
            enableVibration(false)
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    companion object {
        const val ACTION_START = "com.sysadmindoc.alarmclock.directboot.START_ALARM"
        const val ACTION_STOP = "com.sysadmindoc.alarmclock.directboot.STOP_ALARM"
        const val ACTION_CONFIRM_UI_VISIBLE = "com.sysadmindoc.alarmclock.directboot.CONFIRM_UI_VISIBLE"
        const val EXTRA_STOP_RESULT_RECEIVER = "com.sysadmindoc.alarmclock.directboot.EXTRA_STOP_RESULT_RECEIVER"
        const val EXTRA_UI_WINDOW_FOCUSED = "com.sysadmindoc.alarmclock.directboot.EXTRA_UI_WINDOW_FOCUSED"
        const val EXTRA_STOP_BUTTON_VISIBLE = "com.sysadmindoc.alarmclock.directboot.EXTRA_STOP_BUTTON_VISIBLE"

        const val STOP_RESULT_ACCEPTED = 1
        const val STOP_RESULT_REJECTED = 2
        const val STOP_RESULT_NO_ACTIVE_ALARM = 3

        internal const val FAIL_SAFE_STOP_MS = 15_000L
        internal const val MIN_AUDIBLE_STREAM_VOLUME = 1
        internal const val D4_FIXED_LOW_PLAYER_GAIN = 0.10f

        private const val TAG = "DirectBootAlarmService"
        private const val CHANNEL_ID = "direct_boot_alarm_channel"
        private const val NOTIFICATION_ID = 1011
        private const val AUTO_STOP_MS = 10 * 60 * 1000L

        /** The occurrence this service rings for, so that its screen can follow it. */
        internal data class RingingOccurrence(
            val alarmId: Long,
            val triggerTime: Long,
            val generation: Int,
            val instanceToken: String,
            val restoreEpoch: Long,
            val timeLabel: String
        )

        internal val ringingOccurrence = kotlinx.coroutines.flow.MutableStateFlow<RingingOccurrence?>(null)

        internal data class ActiveV1OutputSnapshot(
            val alarmId: Long,
            val triggerTime: Long,
            val firedAt: Long,
            val playRequested: Boolean,
            val vibrationRequested: Boolean,
            val isAudioPlaying: Boolean,
            val isVibrating: Boolean,
            val isForegroundServiceActive: Boolean,
            val outputFailed: Boolean
        ) {
            fun ownsActiveOccurrence(targetAlarmId: Long, targetTriggerTime: Long): Boolean {
                if (alarmId != targetAlarmId || triggerTime != targetTriggerTime) return false
                if (outputFailed) return false
                if (isAudioPlaying || isVibrating) return true
                return !playRequested && !vibrationRequested && isForegroundServiceActive
            }
        }

        private val activeV1OutputSnapshotRef =
            java.util.concurrent.atomic.AtomicReference<ActiveV1OutputSnapshot?>(null)

        internal fun isActivelyFiringV1Occurrence(alarmId: Long, triggerTime: Long): Boolean {
            if (alarmId <= 0L || triggerTime <= 0L) return false
            return activeV1OutputSnapshotRef.get()?.ownsActiveOccurrence(alarmId, triggerTime) == true
        }

        @VisibleForTesting
        internal fun getActiveV1OutputSnapshot(): ActiveV1OutputSnapshot? = activeV1OutputSnapshotRef.get()

        @VisibleForTesting
        internal fun clearActiveV1OutputSnapshotForTesting() {
            activeV1OutputSnapshotRef.set(null)
        }
    }
}
