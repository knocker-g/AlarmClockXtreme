package com.sysadmindoc.alarmclock.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import com.sysadmindoc.alarmclock.MainActivity
import com.sysadmindoc.alarmclock.R
import com.sysadmindoc.alarmclock.data.local.entity.IssuedOccurrence
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.data.preferences.PreferencesManager
import com.sysadmindoc.alarmclock.data.repository.AlarmRepository
import com.sysadmindoc.alarmclock.domain.NextAlarmCalculator
import com.sysadmindoc.alarmclock.receiver.SkipNextReceiver
import com.sysadmindoc.alarmclock.util.AlarmPublicText
import com.sysadmindoc.alarmclock.util.AlarmTimeFormatter
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Manages the persistent notification showing the next scheduled alarm.
 * Uses IMPORTANCE_LOW so it's silent and sits in the shade without sound/vibration.
 */
@Singleton
class NextAlarmNotifier @Inject constructor(
    @ApplicationContext private val context: Context,
    private val repository: AlarmRepository,
    private val calculator: NextAlarmCalculator,
    private val preferencesManager: PreferencesManager
) {
    companion object {
        const val CHANNEL_PERSISTENT = "persistent_alarm_channel"
        const val NOTIFICATION_ID_PERSISTENT = 2004
        private const val ANDROID_16_API = 36
        private const val TAG = "NextAlarmNotifier"
    }

    private val notificationManager = context.getSystemService(NotificationManager::class.java)
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var observeJob: kotlinx.coroutines.Job? = null

    @androidx.annotation.VisibleForTesting
    internal var retryDelayMillis = 30_000L

    init {
        createChannel()
    }

    private fun createChannel() {
        val channel = NotificationChannel(
            CHANNEL_PERSISTENT,
            context.getString(R.string.notif_next_alarm_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = context.getString(R.string.notif_next_alarm_channel_description)
            setShowBadge(false)
            enableLights(false)
            enableVibration(false)
        }
        notificationManager.createNotificationChannel(channel)
    }

    private fun observeNextNormalAlarm(): Flow<Alarm?> = combine(
        repository.observeEnabled(),
        repository.database.alarmSessionDao().observeActiveAlarmIds(),
        flow {
            emit(Unit)
            while (true) {
                delay(30_000L)
                emit(Unit)
            }
        }
    ) { list, activeAlarmIds, _ ->
        val now = System.currentTimeMillis()
        list.filter { it.isNormalAlarm && it.nextTriggerTime > now && !activeAlarmIds.contains(it.id) }
            .minByOrNull { it.nextTriggerTime }
    }.distinctUntilChanged()

    private suspend fun getNextNormalAlarm(now: Long, activeAlarmId: Long?): Alarm? {
        val activeIds = repository.database.alarmSessionDao().getActiveSessions().map { it.alarmId }.toSet()
        return repository.getEnabledNormalAlarms()
            .filter { it.nextTriggerTime > now && it.id != activeAlarmId && !activeIds.contains(it.id) }
            .minByOrNull { it.nextTriggerTime }
    }

    /**
     * Start observing the next alarm and update notification reactively.
     * Called once from Application.onCreate().
     */
    fun startObserving() {
        observeJob?.cancel()
        observeJob = scope.launch {
            // Nobody else catches it here, and it would end the process that has to ring.
            while (true) try {
                follow()
                return@launch
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "The next alarm could not be read; it is tried again", e)
                delay(retryDelayMillis)
            }
        }
    }

    private suspend fun follow() {
        observeNextNormalAlarm()
            .combine(
                preferencesManager.settings
                    .map {
                        NextAlarmNotificationSettings(
                            is24HourFormat = it.is24HourFormat,
                            hideAlarmLabelsOnPublicSurfaces = it.hideAlarmLabelsOnPublicSurfaces,
                            activeAlarmId = it.activeAlarmId
                        )
                    }
                    .distinctUntilChanged()
            ) { alarm, settings ->
                alarm to settings
            }
            .collectLatest { (alarm, settings) ->
                val activeSessionIds = repository.database.alarmSessionDao().getActiveSessions().map { it.alarmId }.toSet()
                val isSessionActive = alarm != null && (alarm.id == settings.activeAlarmId || activeSessionIds.contains(alarm.id))
                if (alarm != null && alarm.nextTriggerTime > System.currentTimeMillis() && !isSessionActive) {
                    refreshNotificationUntilInvalid(alarm, settings)
                } else {
                    dismiss()
                }
            }
    }

    fun stopObserving() {
        val job = observeJob
        observeJob = null
        if (job != null) {
            runBlocking { job.cancelAndJoin() }
        }
    }

    private suspend fun refreshNotificationUntilInvalid(
        initialAlarm: Alarm,
        settings: NextAlarmNotificationSettings
    ) {
        var alarm = initialAlarm
        while (true) {
            val now = System.currentTimeMillis()
            if (!alarm.isEnabled || !alarm.isNormalAlarm || alarm.nextTriggerTime <= now || alarm.id == settings.activeAlarmId) {
                val nextAlarm = getNextNormalAlarm(now, settings.activeAlarmId)
                if (nextAlarm != null) {
                    alarm = nextAlarm
                    continue
                } else {
                    dismiss()
                    return
                }
            }

            showNotification(alarm, settings)
            delay(NextAlarmNotificationTiming.millisUntilNextRefresh(now, alarm.nextTriggerTime))
            val nowAfterDelay = System.currentTimeMillis()
            alarm = repository.getById(alarm.id)?.takeIf { it.isNormalAlarm && it.isEnabled && it.id != settings.activeAlarmId && it.nextTriggerTime > nowAfterDelay }
                ?: getNextNormalAlarm(nowAfterDelay, settings.activeAlarmId) ?: run {
                    dismiss()
                    return
                }
        }
    }

    private suspend fun showNotification(alarm: Alarm, settings: NextAlarmNotificationSettings) {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            context, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val isEligibleForSkip = alarm.isNormalAlarm &&
            alarm.repeatDays.isNotEmpty() &&
            alarm.scheduleKind != Alarm.SCHEDULE_KIND_ONE_TIME &&
            alarm.isRecurringSchedule

        val baseTriggerTime = runCatching {
            repository.database.scheduleExceptionDao()
                .getExceptionsForAlarmGeneration(alarm.id, alarm.generation)
                .firstOrNull { it.overrideTriggerTime == alarm.nextTriggerTime }
                ?.baseTriggerTime
        }.getOrNull() ?: alarm.nextTriggerTime

        val isUnhandedOff = runCatching {
            val issued = repository.database.issuedOccurrenceDao()
                .getOccurrencesByAlarmAndScheduledAt(alarm.id, alarm.nextTriggerTime)
            issued.none { it.status == IssuedOccurrence.STATUS_ADMITTED || it.activatedAt != null }
        }.getOrDefault(false)

        val showsSkip = isEligibleForSkip && isUnhandedOff && NextAlarmNotificationTiming.showsSkipAction(
            earlyDismissMinutes = alarm.earlyDismissMinutes,
            nowMillis = System.currentTimeMillis(),
            triggerTimeMillis = alarm.nextTriggerTime
        )

        val restoreEpoch = runCatching {
            repository.database.scheduleAuthorityDao().getAuthorityByAlarmId(alarm.id)?.restoreEpoch
                ?: repository.database.scheduleAuthorityDao().getMetaById(1)?.restoreEpoch
        }.getOrNull() ?: 0L

        // Skip next occurrence action — routes through SkipNextReceiver
        // F64: Bind full occurrence identity (base occurrence, generation, revision, restore epoch) to PI data and extras
        val skipIntent = Intent(context, SkipNextReceiver::class.java).apply {
            data = android.net.Uri.parse("acx://skip_alarm/${alarm.id}/$baseTriggerTime?gen=${alarm.generation}&rev=${alarm.revision}&epoch=$restoreEpoch")
            putExtra(com.sysadmindoc.alarmclock.domain.AlarmScheduler.EXTRA_ALARM_ID, alarm.id)
            putExtra(com.sysadmindoc.alarmclock.domain.AlarmScheduler.EXTRA_SCHEDULED_AT, alarm.nextTriggerTime)
            putExtra(SkipNextReceiver.EXTRA_BASE_TRIGGER_TIME, baseTriggerTime)
            putExtra(SkipNextReceiver.EXTRA_GENERATION, alarm.generation)
            putExtra(SkipNextReceiver.EXTRA_REVISION, alarm.revision)
            putExtra(SkipNextReceiver.EXTRA_RESTORE_EPOCH, restoreEpoch)
        }
        val requestCode = (java.util.Objects.hash(alarm.id, baseTriggerTime, alarm.generation, alarm.revision, restoreEpoch) and 0x7FFFFFFF)
        val skipPi = PendingIntent.getBroadcast(
            context, requestCode, skipIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        // Format time
        val triggerInstant = Instant.ofEpochMilli(alarm.nextTriggerTime)
        val localDateTime = triggerInstant.atZone(ZoneId.systemDefault()).toLocalDateTime()
        val timePattern = "EEE " + AlarmTimeFormatter.pattern(settings.is24HourFormat)
        val timeStr = localDateTime.format(DateTimeFormatter.ofPattern(timePattern))
        val remaining = calculator.formatRemaining(context, alarm.nextTriggerTime)

        val title = AlarmPublicText.requiredAlarmLabel(
            label = alarm.label,
            hideLabel = settings.hideAlarmLabelsOnPublicSurfaces
        )

        val now = System.currentTimeMillis()
        val notification = if (
            Build.VERSION.SDK_INT >= ANDROID_16_API &&
            NextAlarmNotificationTiming.shouldUseLiveUpdate(now, alarm.nextTriggerTime)
        ) {
            buildLiveUpdateNotification(
                alarm = alarm,
                title = title,
                timeStr = timeStr,
                remaining = remaining,
                pendingIntent = pendingIntent,
                skipPi = skipPi.takeIf { showsSkip },
                now = now
            )
        } else {
            buildCompatNotification(
                title = title,
                timeStr = timeStr,
                remaining = remaining,
                pendingIntent = pendingIntent,
                skipPi = skipPi.takeIf { showsSkip }
            )
        }

        notificationManager.notify(NOTIFICATION_ID_PERSISTENT, notification)
    }

    private fun buildCompatNotification(
        title: String,
        timeStr: String,
        remaining: String,
        pendingIntent: PendingIntent,
        skipPi: PendingIntent?
    ): Notification {
        val publicNotification = NotificationCompat.Builder(context, CHANNEL_PERSISTENT)
            .setSmallIcon(R.drawable.ic_alarm)
            .setContentTitle(AlarmPublicText.GENERIC_ALARM_LABEL)
            .setContentText(AlarmPublicText.GENERIC_ALARM_LABEL)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .build()

        return NotificationCompat.Builder(context, CHANNEL_PERSISTENT)
            .setSmallIcon(R.drawable.ic_alarm)
            .setContentTitle(context.getString(R.string.notif_next_alarm_title, timeStr))
            .setContentText(context.getString(R.string.notif_next_alarm_body, title, remaining))
            .setOngoing(true)
            .setAutoCancel(false)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicNotification)
            .setContentIntent(pendingIntent)
            .apply {
                if (skipPi != null) {
                    addAction(
                        R.drawable.ic_alarm,
                        context.getString(R.string.notif_skip_action),
                        skipPi
                    )
                }
            }
            .build()
    }

    @RequiresApi(ANDROID_16_API)
    private fun buildLiveUpdateNotification(
        alarm: Alarm,
        title: String,
        timeStr: String,
        remaining: String,
        pendingIntent: PendingIntent,
        skipPi: PendingIntent?,
        now: Long
    ): Notification {
        val progressStyle = Notification.ProgressStyle()
            .setStyledByProgress(true)
            .setProgress(NextAlarmNotificationTiming.liveUpdateProgress(now, alarm.nextTriggerTime))
            .setProgressSegments(
                listOf(
                    Notification.ProgressStyle.Segment(
                        NextAlarmNotificationTiming.LIVE_UPDATE_PROGRESS_MAX
                    )
                )
            )
            .setProgressTrackerIcon(Icon.createWithResource(context, R.drawable.ic_alarm))

        val publicNotification = Notification.Builder(context, CHANNEL_PERSISTENT)
            .setSmallIcon(R.drawable.ic_alarm)
            .setContentTitle(AlarmPublicText.GENERIC_ALARM_LABEL)
            .setContentText(AlarmPublicText.GENERIC_ALARM_LABEL)
            .setCategory(Notification.CATEGORY_STATUS)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .build()

        val notification = Notification.Builder(context, CHANNEL_PERSISTENT)
            .setSmallIcon(R.drawable.ic_alarm)
            .setContentTitle(context.getString(R.string.notif_next_alarm_title, timeStr))
            .setContentText(context.getString(R.string.notif_next_alarm_body, title, remaining))
            .setSubText(context.getString(R.string.notif_next_alarm_subtext))
            .setOngoing(true)
            .setAutoCancel(false)
            .setOnlyAlertOnce(true)
            .setShowWhen(true)
            .setWhen(alarm.nextTriggerTime)
            .setUsesChronometer(true)
            .setChronometerCountDown(true)
            .setCategory(Notification.CATEGORY_STATUS)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(publicNotification)
            .setContentIntent(pendingIntent)
            .setStyle(progressStyle)
            .apply {
                if (skipPi != null) {
                    addAction(
                        Notification.Action.Builder(
                            Icon.createWithResource(context, R.drawable.ic_alarm),
                            context.getString(R.string.notif_skip_action),
                            skipPi
                        ).build()
                    )
                }
            }

        PromotedOngoingNotification.request(notification)
        return notification.build()
    }

    fun dismiss() {
        notificationManager.cancel(NOTIFICATION_ID_PERSISTENT)
    }
}

private data class NextAlarmNotificationSettings(
    val is24HourFormat: Boolean,
    val hideAlarmLabelsOnPublicSurfaces: Boolean,
    val activeAlarmId: Long?
)
