package com.sysadmindoc.alarmclock.directboot

import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ResultReceiver
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.os.UserManagerCompat
import com.sysadmindoc.alarmclock.R
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class DirectBootAlarmActivity : Activity() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var alarmId: Long = -1L
    private var incomingGeneration: Int = -1
    private var incomingInstanceToken: String? = null
    private var incomingRestoreEpoch: Long = -1L
    private var hasTriggerTimeExtra: Boolean = false
    private var incomingTriggerTime: Long = 0L

    private var stopButton: Button? = null
    private var stopStatusText: TextView? = null
    private var stopInFlight: Boolean = false
    private var stopConfirmTimeoutRunnable: Runnable? = null
    private var activeStopRequestSeq: Long = 0L
    private var isResumedState: Boolean = false
    private var hasWindowFocusState: Boolean = false
    private val uiScope = MainScope()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        configureLockScreenWindow()
        render(intent)
        Log.i(
            TAG,
            "[BFU_ACT_CREATE] alarmId=$alarmId gen=$incomingGeneration epoch=$incomingRestoreEpoch " +
                "trigPresent=$hasTriggerTimeExtra tokenPresent=${!incomingInstanceToken.isNullOrBlank()} " +
                "unlocked=${UserManagerCompat.isUserUnlocked(this)}"
        )
        uiScope.launch { followRingingOccurrence() }
    }

    /** The alarm can end without this screen: from the notification, by the automatic stop, or when the next one rings. */
    private suspend fun followRingingOccurrence() {
        var wasRinging = false
        DirectBootAlarmService.ringingOccurrence.collect { ringing ->
            when {
                ringing == null -> if (wasRinging && !isFinishing) finish()
                ringing.alarmId == alarmId && ringing.triggerTime == incomingTriggerTime &&
                    ringing.generation == incomingGeneration && ringing.instanceToken == incomingInstanceToken.orEmpty() &&
                    ringing.restoreEpoch == incomingRestoreEpoch.coerceAtLeast(0L) -> wasRinging = true
                else -> {
                    wasRinging = true
                    onNewIntent(
                        intent(
                            context = this,
                            alarmId = ringing.alarmId,
                            timeLabel = ringing.timeLabel,
                            generation = ringing.generation,
                            instanceToken = ringing.instanceToken,
                            restoreEpoch = ringing.restoreEpoch,
                            triggerTime = ringing.triggerTime
                        )
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        activeStopRequestSeq++
        cancelStopTimeout()
        stopInFlight = false
        render(intent)
        Log.i(
            TAG,
            "[BFU_ACT_NEW_INTENT] alarmId=$alarmId gen=$incomingGeneration epoch=$incomingRestoreEpoch " +
                "trigPresent=$hasTriggerTimeExtra tokenPresent=${!incomingInstanceToken.isNullOrBlank()}"
        )
        maybeConfirmUiVisible()
    }

    override fun onResume() {
        super.onResume()
        isResumedState = true
        Log.i(
            TAG,
            "[BFU_ACT_RESUME] alarmId=$alarmId gen=$incomingGeneration hasWindowFocus=$hasWindowFocusState"
        )
        maybeConfirmUiVisible()
    }

    override fun onPause() {
        isResumedState = false
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        hasWindowFocusState = hasFocus
        Log.i(
            TAG,
            "[BFU_ACT_WINDOW_FOCUS] hasFocus=$hasFocus alarmId=$alarmId gen=$incomingGeneration resumed=$isResumedState"
        )
        maybeConfirmUiVisible()
    }

    override fun onDestroy() {
        uiScope.cancel()
        activeStopRequestSeq++
        isResumedState = false
        hasWindowFocusState = false
        cancelStopTimeout()
        super.onDestroy()
    }

    private fun configureLockScreenWindow() {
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
        window.addFlags(
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_ALLOW_LOCK_WHILE_SCREEN_ON
        )
    }

    private fun render(intent: Intent) {
        alarmId = intent.getLongExtra(DirectBootAlarmReceiver.EXTRA_ALARM_ID, -1L)
        incomingGeneration = intent.getIntExtra(DirectBootV2NormalIntentIdentity.EXTRA_GENERATION, -1)
        incomingInstanceToken = intent.getStringExtra(DirectBootV2NormalIntentIdentity.EXTRA_INSTANCE_TOKEN)
        incomingRestoreEpoch = intent.getLongExtra(DirectBootV2NormalIntentIdentity.EXTRA_RESTORE_EPOCH, -1L)
        hasTriggerTimeExtra = intent.hasExtra(DirectBootAlarmReceiver.EXTRA_TRIGGER_TIME)
        incomingTriggerTime = if (hasTriggerTimeExtra) {
            intent.getLongExtra(DirectBootAlarmReceiver.EXTRA_TRIGGER_TIME, 0L)
        } else {
            0L
        }

        val timeLabel = intent.getStringExtra(DirectBootAlarmReceiver.EXTRA_TIME_LABEL).orEmpty()
        val title = when {
            timeLabel.isNotBlank() -> timeLabel
            else -> getString(R.string.direct_boot_alarm_title)
        }

        setContentView(
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(48, 48, 48, 48)
                setBackgroundColor(0xFF080B12.toInt())
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES

                addView(
                    TextView(context).apply {
                        text = title
                        setTextColor(0xFFFFFFFF.toInt())
                        textSize = 44f
                        gravity = Gravity.CENTER
                    },
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                )

                addView(
                    TextView(context).apply {
                        text = getString(R.string.direct_boot_alarm_message)
                        setTextColor(0xFFD4D8E5.toInt())
                        textSize = 18f
                        gravity = Gravity.CENTER
                    },
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        topMargin = 20
                    }
                )

                val statusView = TextView(context).apply {
                    text = ""
                    visibility = View.GONE
                    setTextColor(0xFFFFB4AB.toInt())
                    textSize = 15f
                    gravity = Gravity.CENTER
                }
                stopStatusText = statusView
                addView(
                    statusView,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        topMargin = 24
                    }
                )

                val buttonView = Button(context).apply {
                    text = getString(R.string.direct_boot_alarm_stop)
                    isAllCaps = false
                    setOnClickListener {
                        stopDirectBootAlarm()
                    }
                }
                stopButton = buttonView
                addView(
                    buttonView,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        topMargin = 48
                    }
                )
            }
        )
    }

    private fun maybeConfirmUiVisible() {
        if (!isResumedState || !hasWindowFocusState) return
        if (alarmId <= 0L || incomingGeneration < 0) return
        val buttonVisible = stopButton?.visibility == View.VISIBLE
        if (!buttonVisible) return

        val confirmIntent = Intent(this, DirectBootAlarmService::class.java).apply {
            action = DirectBootAlarmService.ACTION_CONFIRM_UI_VISIBLE
            putExtra(DirectBootAlarmReceiver.EXTRA_ALARM_ID, alarmId)
            putExtra(DirectBootV2NormalIntentIdentity.EXTRA_GENERATION, incomingGeneration)
            if (hasTriggerTimeExtra) {
                putExtra(DirectBootAlarmReceiver.EXTRA_TRIGGER_TIME, incomingTriggerTime)
            }
            if (incomingInstanceToken != null) {
                putExtra(DirectBootV2NormalIntentIdentity.EXTRA_INSTANCE_TOKEN, incomingInstanceToken)
            }
            if (incomingRestoreEpoch >= 0L) {
                putExtra(DirectBootV2NormalIntentIdentity.EXTRA_RESTORE_EPOCH, incomingRestoreEpoch)
            }
            putExtra(DirectBootAlarmService.EXTRA_UI_WINDOW_FOCUSED, true)
            putExtra(DirectBootAlarmService.EXTRA_STOP_BUTTON_VISIBLE, true)
        }
        try {
            startService(confirmIntent)
        } catch (e: Exception) {
            Log.w(TAG, "[BFU_ACT_UI_CONFIRM_FAILED] alarmId=$alarmId error=${e.javaClass.simpleName}", e)
        }
    }

    private fun stopDirectBootAlarm() {
        if (alarmId <= 0L || incomingGeneration < 0) {
            Log.w(
                TAG,
                "[BFU_ACT_STOP_REJECTED_LOCAL] Incomplete occurrence identity: alarmId=$alarmId gen=$incomingGeneration"
            )
            showStopFailure(getString(R.string.direct_boot_alarm_stop_rejected))
            return
        }
        if (stopInFlight) return

        val requestSeq = ++activeStopRequestSeq
        val targetAlarmId = alarmId
        val targetGeneration = incomingGeneration
        val targetInstanceToken = incomingInstanceToken
        val targetRestoreEpoch = incomingRestoreEpoch
        val targetTriggerTime = incomingTriggerTime

        stopInFlight = true
        stopButton?.isEnabled = false
        stopStatusText?.apply {
            text = getString(R.string.direct_boot_alarm_stopping)
            visibility = View.VISIBLE
        }

        val tokenForUri = targetInstanceToken.orEmpty()
        val stopUri = android.net.Uri.parse(
            "acx-directboot-stop://alarm/$targetAlarmId/gen/$targetGeneration/epoch/$targetRestoreEpoch/trig/$targetTriggerTime/tok/$tokenForUri"
        )
        val resultReceiver = object : ResultReceiver(mainHandler) {
            override fun onReceiveResult(resultCode: Int, resultData: Bundle?) {
                val stillCurrentOccurrence =
                    requestSeq == activeStopRequestSeq &&
                        !isFinishing &&
                        !isDestroyed &&
                        alarmId == targetAlarmId &&
                        incomingGeneration == targetGeneration &&
                        incomingInstanceToken == targetInstanceToken &&
                        incomingRestoreEpoch == targetRestoreEpoch &&
                        incomingTriggerTime == targetTriggerTime
                if (!stillCurrentOccurrence) {
                    Log.w(
                        TAG,
                        "[BFU_ACT_STALE_STOP_CALLBACK_IGNORED] req=$requestSeq activeReq=$activeStopRequestSeq " +
                            "targetAlarm=$targetAlarmId currentAlarm=$alarmId resultCode=$resultCode"
                    )
                    return
                }

                cancelStopTimeout()
                stopInFlight = false
                when (resultCode) {
                    DirectBootAlarmService.STOP_RESULT_ACCEPTED -> {
                        val ackMatchesTarget = if (resultData != null && resultData.containsKey(DirectBootAlarmReceiver.EXTRA_ALARM_ID)) {
                            resultData.getLong(DirectBootAlarmReceiver.EXTRA_ALARM_ID, -1L) == targetAlarmId &&
                                resultData.getInt(DirectBootV2NormalIntentIdentity.EXTRA_GENERATION, -1) == targetGeneration &&
                                resultData.getString(DirectBootV2NormalIntentIdentity.EXTRA_INSTANCE_TOKEN) == targetInstanceToken.orEmpty() &&
                                resultData.getLong(DirectBootV2NormalIntentIdentity.EXTRA_RESTORE_EPOCH, -1L) == targetRestoreEpoch.coerceAtLeast(0L) &&
                                resultData.getLong(DirectBootAlarmReceiver.EXTRA_TRIGGER_TIME, 0L) == targetTriggerTime
                        } else {
                            true
                        }
                        if (!ackMatchesTarget) {
                            Log.w(TAG, "[BFU_ACT_STOP_ACK_IDENTITY_MISMATCH] targetAlarm=$targetAlarmId gen=$targetGeneration")
                            showStopFailure(getString(R.string.direct_boot_alarm_stop_unconfirmed))
                            return
                        }
                        Log.i(TAG, "[BFU_ACT_STOP_CONFIRMED] alarmId=$targetAlarmId gen=$targetGeneration")
                        finish()
                    }
                    DirectBootAlarmService.STOP_RESULT_REJECTED -> {
                        Log.w(TAG, "[BFU_ACT_STOP_REJECTED_BY_SERVICE] alarmId=$targetAlarmId gen=$targetGeneration")
                        showStopFailure(getString(R.string.direct_boot_alarm_stop_rejected))
                    }
                    else -> {
                        Log.w(TAG, "[BFU_ACT_STOP_UNCONFIRMED] resultCode=$resultCode alarmId=$targetAlarmId")
                        showStopFailure(getString(R.string.direct_boot_alarm_stop_unconfirmed))
                    }
                }
            }
        }

        val stopIntent = Intent(this, DirectBootAlarmService::class.java).apply {
            action = DirectBootAlarmService.ACTION_STOP
            data = stopUri
            putExtra(DirectBootAlarmReceiver.EXTRA_ALARM_ID, targetAlarmId)
            if (hasTriggerTimeExtra) {
                putExtra(DirectBootAlarmReceiver.EXTRA_TRIGGER_TIME, targetTriggerTime)
            }
            putExtra(DirectBootV2NormalIntentIdentity.EXTRA_GENERATION, targetGeneration)
            if (targetInstanceToken != null) {
                putExtra(DirectBootV2NormalIntentIdentity.EXTRA_INSTANCE_TOKEN, targetInstanceToken)
            }
            if (targetRestoreEpoch >= 0L) {
                putExtra(DirectBootV2NormalIntentIdentity.EXTRA_RESTORE_EPOCH, targetRestoreEpoch)
            }
            putExtra(DirectBootAlarmService.EXTRA_STOP_RESULT_RECEIVER, resultReceiver)
        }

        cancelStopTimeout()
        val timeoutRunnable = Runnable {
            if (requestSeq == activeStopRequestSeq && stopInFlight && !isFinishing && !isDestroyed) {
                stopInFlight = false
                Log.w(TAG, "[BFU_ACT_STOP_TIMEOUT] Service confirmation timed out for alarmId=$targetAlarmId")
                showStopFailure(getString(R.string.direct_boot_alarm_stop_unconfirmed))
            }
        }
        stopConfirmTimeoutRunnable = timeoutRunnable
        mainHandler.postDelayed(timeoutRunnable, STOP_CONFIRM_TIMEOUT_MS)

        try {
            val component = startService(stopIntent)
            if (component == null) {
                cancelStopTimeout()
                stopInFlight = false
                Log.w(TAG, "[BFU_ACT_STOP_DISPATCH_NULL] startService returned null for alarmId=$targetAlarmId")
                showStopFailure(getString(R.string.direct_boot_alarm_stop_unconfirmed))
            }
        } catch (e: Exception) {
            cancelStopTimeout()
            stopInFlight = false
            Log.e(TAG, "[BFU_ACT_STOP_DISPATCH_FAILED] startService failed for alarmId=$targetAlarmId", e)
            showStopFailure(getString(R.string.direct_boot_alarm_stop_unconfirmed))
        }
    }

    private fun showStopFailure(message: String) {
        stopButton?.isEnabled = true
        stopStatusText?.apply {
            text = message
            visibility = View.VISIBLE
        }
    }

    private fun cancelStopTimeout() {
        stopConfirmTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        stopConfirmTimeoutRunnable = null
    }

    companion object {
        private const val TAG = "DirectBootAlarmActivity"
        private const val STOP_CONFIRM_TIMEOUT_MS = 3_000L

        fun intent(
            context: android.content.Context,
            alarmId: Long,
            timeLabel: String,
            generation: Int = -1,
            instanceToken: String = "",
            restoreEpoch: Long = -1L,
            triggerTime: Long = 0L
        ): Intent {
            val activityUri = android.net.Uri.parse(
                "acx-directboot-activity://alarm/$alarmId/gen/$generation/epoch/$restoreEpoch/trig/$triggerTime/tok/$instanceToken"
            )
            return Intent(context, DirectBootAlarmActivity::class.java).apply {
                data = activityUri
                putExtra(DirectBootAlarmReceiver.EXTRA_ALARM_ID, alarmId)
                putExtra(DirectBootAlarmReceiver.EXTRA_TIME_LABEL, timeLabel)
                putExtra(DirectBootAlarmReceiver.EXTRA_TRIGGER_TIME, triggerTime)
                putExtra(DirectBootV2NormalIntentIdentity.EXTRA_GENERATION, generation)
                putExtra(DirectBootV2NormalIntentIdentity.EXTRA_INSTANCE_TOKEN, instanceToken)
                putExtra(DirectBootV2NormalIntentIdentity.EXTRA_RESTORE_EPOCH, restoreEpoch)
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP
                )
            }
        }

        fun fullScreenIntent(
            context: android.content.Context,
            alarmId: Long,
            timeLabel: String,
            generation: Int = -1,
            instanceToken: String = "",
            restoreEpoch: Long = -1L,
            triggerTime: Long = 0L
        ): android.app.PendingIntent {
            val actIntent = intent(context, alarmId, timeLabel, generation, instanceToken, restoreEpoch, triggerTime)
            val requestCode = (actIntent.data.toString().hashCode() and 0x7FFFFFFF)
            return android.app.PendingIntent.getActivity(
                context,
                requestCode,
                actIntent,
                android.app.PendingIntent.FLAG_UPDATE_CURRENT or
                    android.app.PendingIntent.FLAG_IMMUTABLE
            )
        }
    }
}
