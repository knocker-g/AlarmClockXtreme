package com.sysadmindoc.alarmclock.ui.components

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.work.WorkManager
import com.sysadmindoc.alarmclock.R
import com.sysadmindoc.alarmclock.domain.ReservationAlertState
import com.sysadmindoc.alarmclock.domain.ReservationAlerts
import com.sysadmindoc.alarmclock.ui.theme.AccentRed
import com.sysadmindoc.alarmclock.worker.BootRescheduleWorker
import com.sysadmindoc.alarmclock.worker.ReservationAlertNotifier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/** Shows alarms that are not reserved, also when notifications are off. Takes no space when there is nothing to say. */
@Composable
fun ReservationAlertCard(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val state by ReservationAlerts.state.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { withContext(Dispatchers.IO) { ReservationAlerts.load(context) } }
    val shown = state?.takeUnless { it.isEmpty } ?: return
    val retrying by remember(context) { retryPending(context) }.collectAsStateWithLifecycle(false)
    ReservationAlertContent(
        state = shown,
        retrying = retrying,
        onRetry = {
            try {
                BootRescheduleWorker.enqueueReservationRetry(context, startNow = true)
            } catch (e: Exception) {
                Log.e("ReservationAlert", "Retry could not be enqueued", e)
            }
        },
        onOpenPermission = { openPermissionSettings(context) },
        modifier = modifier
    )
}

@Composable
internal fun ReservationAlertContent(
    state: ReservationAlertState,
    retrying: Boolean,
    onRetry: () -> Unit,
    onOpenPermission: () -> Unit,
    modifier: Modifier = Modifier
) {
    AppSurfaceCard(modifier = modifier.fillMaxWidth().testTag("reservation-alert")) {
        AppInlineNotice(
            title = stringResource(R.string.reservation_alert_title),
            message = ReservationAlertNotifier.message(LocalContext.current, state, retrying),
            icon = Icons.Default.Warning,
            color = AccentRed,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
        )
        Button(
            onClick = if (state.canRetry) onRetry else onOpenPermission,
            enabled = !state.canRetry || !retrying,
            modifier = Modifier.fillMaxWidth().padding(top = 12.dp)
        ) {
            Text(
                stringResource(
                    when {
                        !state.canRetry -> R.string.reservation_alert_open_permission
                        retrying -> R.string.reservation_alert_retry_running
                        else -> R.string.reservation_alert_retry_now
                    }
                )
            )
        }
    }
}

private fun retryPending(context: Context): Flow<Boolean> = try {
    WorkManager.getInstance(context).getWorkInfosForUniqueWorkFlow(BootRescheduleWorker.RESERVATION_RETRY_WORK_NAME)
        .map { infos -> infos.any { !it.state.isFinished } }
        .catch { emit(false) }
} catch (e: Exception) {
    Log.w("ReservationAlert", "Retry state is not available", e)
    flowOf(false)
}

private fun openPermissionSettings(context: Context) {
    val uri = Uri.parse("package:${context.packageName}")
    val screens = listOfNotNull(
        Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM.takeIf { Build.VERSION.SDK_INT >= 31 },
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS
    )
    for (action in screens) {
        try {
            return context.startActivity(Intent(action, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            Log.w("ReservationAlert", "$action is not available", e)
        }
    }
}
