package com.sysadmindoc.alarmclock.receiver

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import com.sysadmindoc.alarmclock.AlarmClockApp
import com.sysadmindoc.alarmclock.MainActivity
import com.sysadmindoc.alarmclock.R
import com.sysadmindoc.alarmclock.data.local.entity.AlarmSessionEntity
import com.sysadmindoc.alarmclock.service.AlarmFireDismissContract
import com.sysadmindoc.alarmclock.service.LiveUpdateCountdown
import com.sysadmindoc.alarmclock.service.PromotedOngoingNotification
import com.sysadmindoc.alarmclock.service.SnoozeCountdownTiming
import com.sysadmindoc.alarmclock.util.AlarmPublicText
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Objects

/** Owns the persistent countdown surface for the currently snoozed alarm. */
class SnoozeCountdownReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_SNOOZE_COUNTDOWN_UPDATE =
            "com.sysadmindoc.alarmclock.SNOOZE_COUNTDOWN_UPDATE"
        const val CHANNEL_SNOOZE_COUNTDOWN = "snooze_countdown_channel"
        const val NOTIFICATION_ID = 3003

        const val EXTRA_SESSION_ID =
            "com.sysadmindoc.alarmclock.extra.SNOOZE_SESSION_ID"
        const val EXTRA_SESSION_VERSION =
            "com.sysadmindoc.alarmclock.extra.SNOOZE_SESSION_VERSION"

        private const val REQUEST_CODE = 10001
        private const val ANDROID_16_API = 36
        private const val PREFS_NAME = "snooze_countdown"
        private const val PREF_START_AT = "start_at_millis"
        private const val PREF_END_AT = "end_at_millis"
        private const val EXTRA_START_AT =
            "com.sysadmindoc.alarmclock.extra.SNOOZE_START_AT_MILLIS"
        private const val EXTRA_END_AT =
            "com.sysadmindoc.alarmclock.extra.SNOOZE_END_AT_MILLIS"

        internal var testCanonicalBridgeProvider: (() -> com.sysadmindoc.alarmclock.domain.session.AlarmSessionRuntimeBridge?)? = null
        internal var testCanonicalBridgeResolutionOverride: (() -> com.sysadmindoc.alarmclock.domain.session.CanonicalBridgeResolution)? = null

        fun schedule(
            context: Context,
            startAtMillis: Long,
            endAtMillis: Long
        ) {
            schedule(context, startAtMillis, endAtMillis, null, 0L, isCanonicalSessionActive(context))
        }

        fun schedule(
            context: Context,
            startAtMillis: Long,
            endAtMillis: Long,
            isCanonical: Boolean
        ) {
            schedule(context, startAtMillis, endAtMillis, null, 0L, isCanonical)
        }

        fun schedule(
            context: Context,
            startAtMillis: Long,
            endAtMillis: Long,
            sessionId: String?,
            sessionVersion: Long,
            isCanonical: Boolean = isCanonicalSessionActive(context)
        ) {
            runBlocking { scheduleAwait(context, startAtMillis, endAtMillis, sessionId, sessionVersion, isCanonical) }
        }

        internal suspend fun scheduleAwait(
            context: Context,
            startAtMillis: Long,
            endAtMillis: Long,
            sessionId: String?,
            sessionVersion: Long,
            isCanonical: Boolean = isCanonicalSessionActive(context)
        ) {
            val appContext = context.applicationContext
            val now = testClockProvider?.invoke()?.first ?: System.currentTimeMillis()
            when (val resolution = resolveBridge(appContext)) {
                is com.sysadmindoc.alarmclock.domain.session.CanonicalBridgeResolution.DependencyFailure -> {
                    // DependencyFailure: notify/cancel/prefs変更を禁止。
                    return
                }
                is com.sysadmindoc.alarmclock.domain.session.CanonicalBridgeResolution.Active -> {
                    if (sessionId.isNullOrBlank() || sessionVersion <= 0L) return
                    val activeBridge = resolution.bridge
                    when (val election = getCanonicalFgElection(appContext, activeBridge)) {
                        is com.sysadmindoc.alarmclock.domain.session.LifoForegroundElectionResult.BlockedByUnknownOrQuarantine,
                        is com.sysadmindoc.alarmclock.domain.session.LifoForegroundElectionResult.NoForegroundOwner,
                        is com.sysadmindoc.alarmclock.domain.session.LifoForegroundElectionResult.InactiveBridge -> {
                            // Quarantine/Unknown/NoOwner: notify/cancel/prefs変更を禁止。
                            return
                        }
                        is com.sysadmindoc.alarmclock.domain.session.LifoForegroundElectionResult.ForegroundOwner -> {
                            val fgSession = election.session
                            if (fgSession.sessionId != sessionId || fgSession.sessionVersion != sessionVersion) {
                                return
                            }
                            if (fgSession.sessionState != "SNOOZED" || fgSession.refireEpochMs <= now) {
                                return
                            }

                            val effectiveStart = fgSession.updatedAtEpochMs
                            val effectiveEnd = fgSession.refireEpochMs

                            createChannel(appContext)
                            appContext.getSystemService(NotificationManager::class.java)?.notify(
                                NOTIFICATION_ID,
                                buildNotification(appContext, effectiveStart, effectiveEnd, now, isCanonical = true, session = fgSession)
                            )
                        }
                    }
                }
                is com.sysadmindoc.alarmclock.domain.session.CanonicalBridgeResolution.Inactive -> {
                    val end = endAtMillis.coerceAtLeast(now + 1_000L)
                    val start = startAtMillis.coerceAtMost(now)

                    createChannel(appContext)
                    appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                        .edit()
                        .putLong(PREF_START_AT, start)
                        .putLong(PREF_END_AT, end)
                        .apply()

                    appContext.getSystemService(NotificationManager::class.java)?.notify(
                        NOTIFICATION_ID,
                        buildNotification(appContext, start, end, now, isCanonical = false)
                    )
                    scheduleNextUpdate(appContext, start, end, now, sessionId, sessionVersion)
                }
            }
        }

        fun cancel(context: Context) {
            cancel(context, null, 0L)
        }

        fun cancel(
            context: Context,
            targetSessionId: String? = null,
            targetSessionVersion: Long = 0L
        ) {
            runBlocking { cancelAwait(context, targetSessionId, targetSessionVersion) }
        }

        internal suspend fun cancelAwait(
            context: Context,
            targetSessionId: String? = null,
            targetSessionVersion: Long = 0L
        ) {
            val appContext = context.applicationContext
            val now = testClockProvider?.invoke()?.first ?: System.currentTimeMillis()
            when (val resolution = resolveBridge(appContext)) {
                is com.sysadmindoc.alarmclock.domain.session.CanonicalBridgeResolution.DependencyFailure -> {
                    // DependencyFailure: notify/cancel/prefs変更を禁止。
                    return
                }
                is com.sysadmindoc.alarmclock.domain.session.CanonicalBridgeResolution.Active -> {
                    if (targetSessionId.isNullOrBlank()) return
                    val activeBridge = resolution.bridge
                    when (val election = getCanonicalFgElection(appContext, activeBridge)) {
                        is com.sysadmindoc.alarmclock.domain.session.LifoForegroundElectionResult.BlockedByUnknownOrQuarantine -> {
                            // Unknown/Quarantine: notify/cancel/prefs変更を禁止。
                            return
                        }
                        is com.sysadmindoc.alarmclock.domain.session.LifoForegroundElectionResult.NoForegroundOwner -> {
                            if (targetSessionVersion > 0L) {
                                performCleanup(appContext, targetSessionId, targetSessionVersion)
                            }
                            return
                        }
                        is com.sysadmindoc.alarmclock.domain.session.LifoForegroundElectionResult.InactiveBridge -> return
                        is com.sysadmindoc.alarmclock.domain.session.LifoForegroundElectionResult.ForegroundOwner -> {
                            val currentFg = election.session
                            if (currentFg.sessionId != targetSessionId) {
                                if (currentFg.sessionState == "SNOOZED" && currentFg.refireEpochMs > now) {
                                    createChannel(appContext)
                                    appContext.getSystemService(NotificationManager::class.java)?.notify(
                                        NOTIFICATION_ID,
                                        buildNotification(appContext, currentFg.updatedAtEpochMs, currentFg.refireEpochMs, now, isCanonical = true, session = currentFg)
                                    )
                                    return
                                }
                            }

                            if (currentFg.sessionId == targetSessionId) {
                                if (targetSessionVersion <= 0L || targetSessionVersion != currentFg.sessionVersion) {
                                    return
                                }
                            }

                            if (targetSessionVersion <= 0L) {
                                return
                            }

                            performCleanup(appContext, targetSessionId, targetSessionVersion)
                        }
                    }
                }
                is com.sysadmindoc.alarmclock.domain.session.CanonicalBridgeResolution.Inactive -> {
                    performCleanup(appContext, targetSessionId, targetSessionVersion)
                }
            }
        }

        private fun performCleanup(
            appContext: Context,
            targetSessionId: String? = null,
            targetSessionVersion: Long = 0L
        ) {
            appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .clear()
                .apply()
            val alarmManager = appContext.getSystemService(AlarmManager::class.java)
            alarmManager?.cancel(pendingIntent(appContext, 0L, 0L, targetSessionId, targetSessionVersion))
            if (!targetSessionId.isNullOrEmpty()) {
                alarmManager?.cancel(pendingIntent(appContext, 0L, 0L))
            }
            appContext.getSystemService(NotificationManager::class.java)
                ?.cancel(NOTIFICATION_ID)
        }

        private fun resolveBridge(context: Context): com.sysadmindoc.alarmclock.domain.session.CanonicalBridgeResolution {
            val appContext = context.applicationContext
            return runCatching {
                testCanonicalBridgeResolutionOverride?.let { return it() }
                testCanonicalBridgeProvider?.let { provider ->
                    val b = provider()
                    return if (b != null && b.isBridgeActive()) {
                        com.sysadmindoc.alarmclock.domain.session.CanonicalBridgeResolution.Active(b)
                    } else {
                        com.sysadmindoc.alarmclock.domain.session.CanonicalBridgeResolution.Inactive
                    }
                }
                val app = appContext as? AlarmClockApp
                app?.testCanonicalBridgeAuthorityOverride?.let { auth ->
                    if (!auth.isBridgeActive()) {
                        return com.sysadmindoc.alarmclock.domain.session.CanonicalBridgeResolution.Inactive
                    }
                }
                com.sysadmindoc.alarmclock.domain.session.resolveCanonicalBridge(
                    context = appContext,
                    testBridgeProvider = testCanonicalBridgeProvider,
                    testResolutionOverride = testCanonicalBridgeResolutionOverride
                )
            }.getOrDefault(com.sysadmindoc.alarmclock.domain.session.CanonicalBridgeResolution.DependencyFailure("RESOLVE_BRIDGE_EXCEPTION"))
        }

        @androidx.annotation.VisibleForTesting
        internal var testClockProvider: (() -> Triple<Long, Long, Long>)? = null

        private suspend fun getCanonicalFgElection(
            context: Context,
            bridge: com.sysadmindoc.alarmclock.domain.session.AlarmSessionRuntimeBridge
        ): com.sysadmindoc.alarmclock.domain.session.LifoForegroundElectionResult {
            val (now, elapsed, bootCount) = testClockProvider?.invoke() ?: run {
                val wall = System.currentTimeMillis()
                val el = android.os.SystemClock.elapsedRealtime()
                val rawBoot = runCatching {
                    android.provider.Settings.Global.getLong(context.contentResolver, android.provider.Settings.Global.BOOT_COUNT, 0L)
                }.getOrDefault(0L)
                Triple(wall, el, rawBoot)
            }
            return bridge.projectForegroundOwnerReadOnly(now, elapsed, bootCount)
        }

        private fun isCanonicalSessionActive(context: Context): Boolean {
            val appContext = context.applicationContext
            return resolveBridge(appContext) is com.sysadmindoc.alarmclock.domain.session.CanonicalBridgeResolution.Active
        }

        private fun scheduleNextUpdate(
            context: Context,
            startAtMillis: Long,
            endAtMillis: Long,
            now: Long,
            sessionId: String? = null,
            sessionVersion: Long = 0L
        ) {
            val delay = if (Build.VERSION.SDK_INT >= ANDROID_16_API) {
                SnoozeCountdownTiming.millisUntilNextRefresh(now, endAtMillis)
            } else {
                (endAtMillis - now).coerceAtLeast(0L)
            }
            if (delay <= 0L) return

            val alarmManager = context.getSystemService(AlarmManager::class.java) ?: return
            val triggerAtMillis = now + delay
            val updateIntent = pendingIntent(context, startAtMillis, endAtMillis, sessionId, sessionVersion)
            try {
                if (canScheduleExactAlarms(alarmManager)) {
                    alarmManager.setExactAndAllowWhileIdle(
                        AlarmManager.RTC_WAKEUP,
                        triggerAtMillis,
                        updateIntent
                    )
                } else {
                    alarmManager.setAndAllowWhileIdle(
                        AlarmManager.RTC_WAKEUP,
                        triggerAtMillis,
                        updateIntent
                    )
                }
            } catch (_: Exception) {
                runCatching {
                    alarmManager.setAndAllowWhileIdle(
                        AlarmManager.RTC_WAKEUP,
                        triggerAtMillis,
                        updateIntent
                    )
                }
            }
        }

        private fun canScheduleExactAlarms(alarmManager: AlarmManager): Boolean =
            Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarmManager.canScheduleExactAlarms()

        private fun pendingIntent(
            context: Context,
            startAtMillis: Long,
            endAtMillis: Long,
            sessionId: String? = null,
            sessionVersion: Long = 0L
        ): PendingIntent {
            val intent = Intent(ACTION_SNOOZE_COUNTDOWN_UPDATE).apply {
                setPackage(context.packageName)
                putExtra(EXTRA_START_AT, startAtMillis)
                putExtra(EXTRA_END_AT, endAtMillis)
                if (!sessionId.isNullOrEmpty()) {
                    putExtra(EXTRA_SESSION_ID, sessionId)
                    putExtra(EXTRA_SESSION_VERSION, sessionVersion)
                    data = android.net.Uri.parse("acx://snooze_countdown/$sessionId?v=$sessionVersion")
                }
            }
            val requestCode = if (!sessionId.isNullOrEmpty()) {
                (Objects.hash(sessionId, sessionVersion) and 0x7FFFFFFF)
            } else {
                REQUEST_CODE
            }
            return PendingIntent.getBroadcast(
                context,
                requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        private fun createChannel(context: Context) {
            val channel = NotificationChannel(
                CHANNEL_SNOOZE_COUNTDOWN,
                context.getString(R.string.notif_channel_snooze_countdown),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = context.getString(R.string.notif_channel_snooze_countdown_desc)
                setShowBadge(false)
                enableLights(false)
                enableVibration(false)
                setSound(null, null)
            }
            context.getSystemService(NotificationManager::class.java)
                ?.createNotificationChannel(channel)
        }

        private fun buildNotification(
            context: Context,
            startAtMillis: Long,
            endAtMillis: Long,
            now: Long,
            isCanonical: Boolean = false,
            session: AlarmSessionEntity? = null
        ): Notification = if (Build.VERSION.SDK_INT >= ANDROID_16_API) {
            buildAndroid16Notification(context, startAtMillis, endAtMillis, now, isCanonical, session)
        } else {
            val publicNotification = NotificationCompat.Builder(context, CHANNEL_SNOOZE_COUNTDOWN)
                .setSmallIcon(R.drawable.ic_alarm)
                .setContentTitle(AlarmPublicText.GENERIC_ALARM_LABEL)
                .setContentText(AlarmPublicText.GENERIC_ALARM_LABEL)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setCategory(NotificationCompat.CATEGORY_PROGRESS)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .build()

            NotificationCompat.Builder(context, CHANNEL_SNOOZE_COUNTDOWN)
                .setSmallIcon(R.drawable.ic_alarm)
                .setContentTitle(context.getString(R.string.notif_snooze_countdown_title))
                .setContentText(
                    context.getString(
                        R.string.notif_snooze_countdown_text,
                        formatRemaining(context, endAtMillis - now)
                    )
                )
                .setSubText(context.getString(R.string.notif_snooze_countdown_subtext))
                .setOngoing(true)
                .setAutoCancel(false)
                .setOnlyAlertOnce(true)
                .setShowWhen(true)
                .setWhen(endAtMillis)
                .setUsesChronometer(true)
                .setChronometerCountDown(true)
                .setCategory(NotificationCompat.CATEGORY_PROGRESS)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setPublicVersion(publicNotification)
                .setContentIntent(openAppPendingIntent(context, session, isCanonical))
                .setSilent(true)
                .build()
        }

        @RequiresApi(ANDROID_16_API)
        private fun buildAndroid16Notification(
            context: Context,
            startAtMillis: Long,
            endAtMillis: Long,
            now: Long,
            isCanonical: Boolean = false,
            session: AlarmSessionEntity? = null
        ): Notification {
            val publicNotification = Notification.Builder(context, CHANNEL_SNOOZE_COUNTDOWN)
                .setSmallIcon(R.drawable.ic_alarm)
                .setContentTitle(AlarmPublicText.GENERIC_ALARM_LABEL)
                .setContentText(AlarmPublicText.GENERIC_ALARM_LABEL)
                .setCategory(Notification.CATEGORY_PROGRESS)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .build()

            val builder = Notification.Builder(context, CHANNEL_SNOOZE_COUNTDOWN)
                .setSmallIcon(R.drawable.ic_alarm)
                .setContentTitle(context.getString(R.string.notif_snooze_countdown_title))
                .setContentText(
                    context.getString(
                        R.string.notif_snooze_countdown_text,
                        formatRemaining(context, endAtMillis - now)
                    )
                )
                .setSubText(context.getString(R.string.notif_snooze_countdown_subtext))
                .setOngoing(true)
                .setAutoCancel(false)
                .setOnlyAlertOnce(true)
                .setShowWhen(true)
                .setWhen(endAtMillis)
                .setUsesChronometer(true)
                .setChronometerCountDown(true)
                .setCategory(Notification.CATEGORY_PROGRESS)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setPublicVersion(publicNotification)
                .setContentIntent(openAppPendingIntent(context, session, isCanonical))
                .setStyle(
                    LiveUpdateCountdown.progressStyle(
                        context = context,
                        progress = LiveUpdateCountdown.progress(startAtMillis, endAtMillis, now),
                        trackerIcon = R.drawable.ic_alarm
                    )
                )
            if (!isCanonical) {
                PromotedOngoingNotification.request(builder)
            }
            return builder.build()
        }

        private fun openAppPendingIntent(
            context: Context,
            session: AlarmSessionEntity? = null,
            isCanonical: Boolean = false
        ): PendingIntent {
            if (isCanonical) {
                // Use the exact owner used to render this notification. Never retarget on a second read.
                val target = session
                if (target != null) {
                    val envelope = AlarmFireDismissContract.CanonicalEnvelope.fromSession(target)
                    return AlarmFireDismissContract.firingFullScreenPendingIntent(
                        context = context,
                        alarmId = target.alarmId,
                        scheduledAt = target.scheduledTargetEpochMs,
                        fireId = target.fireId,
                        firedAt = target.createdAtEpochMs,
                        kind = "snooze_countdown",
                        canonicalEnvelope = envelope,
                        alarmState = target.sessionState,
                        refireAt = target.refireEpochMs
                    )
                }
            }
            val intent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            return PendingIntent.getActivity(
                context,
                0,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        private fun formatRemaining(context: Context, remainingMillis: Long): String {
            val minutes = ((remainingMillis + 59_999L) / 60_000L).coerceAtLeast(1L)
            return context.resources.getQuantityString(
                R.plurals.notif_snooze_countdown_minutes,
                minutes.toInt(),
                minutes
            )
        }
    }

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_SNOOZE_COUNTDOWN_UPDATE) return

        val appContext = context.applicationContext
        val pending = goAsync()
        CoroutineScope(Dispatchers.Main.immediate).launch {
            try {
                withTimeoutOrNull(8_000L) { handleUpdate(appContext, intent) }
                    ?: android.util.Log.w("SnoozeCountdown", "Countdown update timed out")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.e("SnoozeCountdown", "Countdown update failed", e)
            } finally {
                pending?.finish()
            }
        }
    }

    private suspend fun handleUpdate(appContext: Context, intent: Intent) {
        val now = testClockProvider?.invoke()?.first ?: System.currentTimeMillis()

        val incomingSessionId = intent.getStringExtra(EXTRA_SESSION_ID)
        val incomingSessionVersion = intent.getLongExtra(EXTRA_SESSION_VERSION, 0L)

        when (val resolution = resolveBridge(appContext)) {
            is com.sysadmindoc.alarmclock.domain.session.CanonicalBridgeResolution.DependencyFailure -> {
                // DependencyFailure: notify/cancel/prefs変更を禁止。
                return
            }
            is com.sysadmindoc.alarmclock.domain.session.CanonicalBridgeResolution.Active -> {
                val activeBridge = resolution.bridge
                if (incomingSessionId.isNullOrBlank() || incomingSessionVersion <= 0L) {
                    // Reject update if incoming identity is missing/invalid
                    return
                }
                when (val election = getCanonicalFgElection(appContext, activeBridge)) {
                    is com.sysadmindoc.alarmclock.domain.session.LifoForegroundElectionResult.BlockedByUnknownOrQuarantine,
                    is com.sysadmindoc.alarmclock.domain.session.LifoForegroundElectionResult.InactiveBridge -> {
                        // Unknown/Quarantine: notify/cancel/prefs変更を禁止。
                        return
                    }
                    is com.sysadmindoc.alarmclock.domain.session.LifoForegroundElectionResult.NoForegroundOwner -> {
                        cancelAwait(appContext, incomingSessionId, incomingSessionVersion)
                        return
                    }
                    is com.sysadmindoc.alarmclock.domain.session.LifoForegroundElectionResult.ForegroundOwner -> {
                        val canonicalSession = election.session
                        if (canonicalSession.sessionId != incomingSessionId || canonicalSession.sessionVersion != incomingSessionVersion) {
                            return
                        }
                        if (canonicalSession.sessionState != "SNOOZED" || canonicalSession.refireEpochMs <= now) {
                            cancelAwait(appContext, canonicalSession.sessionId, canonicalSession.sessionVersion)
                            return
                        }
                        val startAtMillis = canonicalSession.updatedAtEpochMs
                        val endAtMillis = canonicalSession.refireEpochMs
                        createChannel(appContext)
                        appContext.getSystemService(NotificationManager::class.java)?.notify(
                            NOTIFICATION_ID,
                            buildNotification(appContext, startAtMillis, endAtMillis, now, isCanonical = true, session = canonicalSession)
                        )
                    }
                }
            }
            is com.sysadmindoc.alarmclock.domain.session.CanonicalBridgeResolution.Inactive -> {
                val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val storedEnd = prefs.getLong(PREF_END_AT, 0L)
                val endAtMillis = intent.getLongExtra(EXTRA_END_AT, storedEnd)
                val storedStart = prefs.getLong(PREF_START_AT, 0L)
                val startAtMillis = intent.getLongExtra(EXTRA_START_AT, storedStart)
                if (endAtMillis <= 0L || storedEnd != endAtMillis) return

                if (endAtMillis <= now) {
                    cancel(appContext)
                    return
                }

                createChannel(appContext)
                appContext.getSystemService(NotificationManager::class.java)?.notify(
                    NOTIFICATION_ID,
                    buildNotification(appContext, startAtMillis, endAtMillis, now, isCanonical = false)
                )
                scheduleNextUpdate(appContext, startAtMillis, endAtMillis, now)
            }
        }
    }
}
