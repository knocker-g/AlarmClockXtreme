package com.sysadmindoc.alarmclock.worker

import android.Manifest
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.text.format.DateFormat
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.sysadmindoc.alarmclock.MainActivity
import com.sysadmindoc.alarmclock.R
import com.sysadmindoc.alarmclock.domain.ReservationAlertState
import com.sysadmindoc.alarmclock.domain.ReservationAlerts
import com.sysadmindoc.alarmclock.domain.UnreservedAlarm
import com.sysadmindoc.alarmclock.service.AlarmService
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/** Tells the user that alarms are not reserved. The home screen shows the same when notifications are off. */
internal object ReservationAlertNotifier {
    const val NOTIFICATION_ID = 6_504

    /** Shows a change at once, but silently: a short failure is usually repaired by the next attempt. */
    fun update(context: Context, before: ReservationAlertState, after: ReservationAlertState) {
        if (before.alarms != after.alarms || before.unknown != after.unknown) post(context, after, silent = true)
    }

    /** The attempts of a run are used up. Sounds once; a failure that was already announced is only shown again. */
    fun announce(context: Context) {
        if (!ReservationAlerts.load(context).canRetry) return
        val state = ReservationAlerts.markExhausted(context)
        if (post(context, state, silent = state.announced)) ReservationAlerts.markAnnounced(context)
    }

    private fun post(context: Context, after: ReservationAlertState, silent: Boolean): Boolean {
        try {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return false
            // A missing permission has its own notification in the periodic health check.
            if (!after.canRetry) {
                manager.cancel(NOTIFICATION_ID)
                return false
            }
            if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) return false
            val text = message(context, after)
            val open = PendingIntent.getActivity(
                context,
                NOTIFICATION_ID,
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            manager.notify(
                NOTIFICATION_ID,
                NotificationCompat.Builder(context, AlarmService.CHANNEL_MISSED)
                    .setSmallIcon(android.R.drawable.ic_dialog_alert)
                    .setContentTitle(context.getString(R.string.reservation_alert_title))
                    .setContentText(text)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setCategory(NotificationCompat.CATEGORY_ERROR)
                    .setSilent(silent)
                    .setContentIntent(open)
                    .build()
            )
            return true
        } catch (e: Exception) {
            Log.w("ReservationAlert", "Notification could not be updated", e)
            return false
        }
    }

    /** @param retrying a new attempt is waiting or running although the earlier ones were used up */
    fun message(context: Context, state: ReservationAlertState, retrying: Boolean = false): String {
        val retry = context.getString(
            if (state.exhausted && !retrying) R.string.reservation_alert_gave_up else R.string.reservation_alert_retrying
        )
        if (state.unknown) return context.getString(R.string.reservation_alert_unknown) + " " + retry
        return context.getString(R.string.reservation_alert_message, times(context, state.alarms)) + " " +
            if (state.canRetry) retry else context.getString(R.string.reservation_alert_permission)
    }

    private fun times(context: Context, alarms: List<UnreservedAlarm>): String {
        val format = DateTimeFormatter.ofPattern(if (DateFormat.is24HourFormat(context)) "H:mm" else "h:mm a")
        val shown = alarms.map { LocalTime.of(it.hour, it.minute) }.distinct().sorted()
        val text = shown.take(MAX_TIMES).joinToString(context.getString(R.string.reservation_alert_separator)) { it.format(format) }
        return if (shown.size > MAX_TIMES) context.getString(R.string.reservation_alert_more, text, shown.size - MAX_TIMES) else text
    }

    private const val MAX_TIMES = 5
}
