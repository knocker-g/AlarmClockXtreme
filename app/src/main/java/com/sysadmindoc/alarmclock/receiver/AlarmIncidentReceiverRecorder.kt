package com.sysadmindoc.alarmclock.receiver

import android.content.BroadcastReceiver
import android.content.Context
import com.sysadmindoc.alarmclock.AlarmClockApp
import com.sysadmindoc.alarmclock.data.local.entity.AlarmIncidentEvent
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

internal data class ReceiverAlarmIncident(
    val alarmId: Long,
    val fireId: String,
    val scheduledAt: Long,
    val type: String,
    val status: String,
    val reasonCode: String,
    val source: String
)

internal fun BroadcastReceiver.recordAlarmIncidentAsync(
    context: Context,
    alarmId: Long,
    fireId: String,
    scheduledAt: Long,
    type: String,
    status: String,
    reasonCode: String,
    source: String
) {
    recordAlarmIncidentsAsync(
        context = context,
        events = listOf(
            ReceiverAlarmIncident(
                alarmId = alarmId,
                fireId = fireId,
                scheduledAt = scheduledAt,
                type = type,
                status = status,
                reasonCode = reasonCode,
                source = source
            )
        )
    )
}

@org.jetbrains.annotations.VisibleForTesting
internal var testOnIncidentRecordedCompletion: ((List<ReceiverAlarmIncident>) -> Unit)? = null

@org.jetbrains.annotations.VisibleForTesting
internal var testIncidentRepository: com.sysadmindoc.alarmclock.data.repository.AlarmIncidentRepository? = null

internal suspend fun recordAlarmIncidentsDirect(
    context: Context,
    events: List<ReceiverAlarmIncident>
) {
    val repository = testIncidentRepository ?: EntryPointAccessors.fromApplication(
        context.applicationContext,
        AlarmClockApp.AppEntryPoint::class.java
    ).alarmIncidentRepository()

    events.forEach { event ->
        repository.record(
            alarmId = event.alarmId,
            fireId = event.fireId.ifBlank {
                AlarmIncidentEvent.fireIdFor(event.alarmId, event.scheduledAt)
            },
            scheduledAt = event.scheduledAt,
            type = event.type,
            status = event.status,
            reasonCode = event.reasonCode,
            source = event.source
        )
    }
    runCatching { testOnIncidentRecordedCompletion?.invoke(events) }
}

internal fun BroadcastReceiver.recordAlarmIncidentsAsync(
    context: Context,
    events: List<ReceiverAlarmIncident>
) {
    val pending = try { goAsync() } catch (_: Exception) { null }
    CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
        try {
            recordAlarmIncidentsDirect(context, events)
        } finally {
            pending?.finish()
        }
    }
}
