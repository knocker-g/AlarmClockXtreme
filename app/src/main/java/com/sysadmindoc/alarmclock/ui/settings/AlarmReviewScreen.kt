package com.sysadmindoc.alarmclock.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.sysadmindoc.alarmclock.R
import com.sysadmindoc.alarmclock.data.local.entity.ScheduleException
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.domain.AlarmReview
import com.sysadmindoc.alarmclock.domain.AlarmReviewNeed
import com.sysadmindoc.alarmclock.ui.alarmedit.toAlarmRepeatSummary
import com.sysadmindoc.alarmclock.ui.components.AlarmClockHeroHeader
import com.sysadmindoc.alarmclock.ui.components.AppEmptyState
import com.sysadmindoc.alarmclock.ui.components.AppInlineNotice
import com.sysadmindoc.alarmclock.ui.components.AppLoadingCard
import com.sysadmindoc.alarmclock.ui.components.AppSurfaceCard
import com.sysadmindoc.alarmclock.ui.theme.AccentRed
import com.sysadmindoc.alarmclock.ui.theme.SurfaceDark
import com.sysadmindoc.alarmclock.ui.theme.TextPrimary
import com.sysadmindoc.alarmclock.ui.theme.TextSecondary
import com.sysadmindoc.alarmclock.util.AlarmTimeFormatter
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/** The way into the review from the readiness settings; nothing is shown while no alarm needs it. */
@Composable
internal fun AlarmReviewEntry(onOpen: () -> Unit, viewModel: AlarmReviewViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { viewModel.refresh() }
    val count = state.reviews?.size ?: 0
    if (count == 0) return
    AppSurfaceCard(modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp).testTag("alarm-review-entry")) {
        AppInlineNotice(
            title = pluralStringResource(R.plurals.alarm_review_entry_title, count, count),
            message = stringResource(R.string.alarm_review_entry_message),
            icon = Icons.Default.Info,
            color = MaterialTheme.colorScheme.primary
        )
        Button(onClick = onOpen, modifier = Modifier.fillMaxWidth().padding(top = 12.dp)) {
            Text(stringResource(R.string.alarm_review_open))
        }
    }
}

@Composable
fun AlarmReviewScreen(
    onNavigateBack: () -> Unit,
    onEditAlarm: (Long) -> Unit,
    viewModel: AlarmReviewViewModel = hiltViewModel()
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { viewModel.refresh() }
    AlarmReviewContent(
        state = state,
        onNavigateBack = onNavigateBack,
        onConfirm = viewModel::confirm,
        onRetry = viewModel::retry,
        onTurnOff = viewModel::turnOff,
        onEditAlarm = onEditAlarm,
        onRefresh = { viewModel.refresh() }
    )
}

@Composable
internal fun AlarmReviewContent(
    state: AlarmReviewUiState,
    onNavigateBack: () -> Unit,
    onConfirm: (List<AlarmReview>) -> Unit,
    onRetry: (AlarmReview) -> Unit,
    onTurnOff: (AlarmReview) -> Unit,
    onEditAlarm: (Long) -> Unit,
    onRefresh: () -> Unit
) {
    // What the user is asked about stays fixed while the question is open, even if the list changes behind it.
    var confirming by remember { mutableStateOf<List<AlarmReview>?>(null) }
    val reviews = state.reviews
    val confirmable = reviews.orEmpty().filter { it.need == AlarmReviewNeed.CONFIRM }

    Scaffold(
        containerColor = SurfaceDark,
        topBar = {
            AlarmClockHeroHeader(
                title = stringResource(R.string.alarm_review_title),
                subtitle = "",
                actions = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(Icons.Default.Close, contentDescription = stringResource(R.string.settings_close))
                    }
                }
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding).testTag("alarm-review-list"),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (state.working && reviews != null) {
                item(key = "working") {
                    val label = stringResource(R.string.alarm_review_working)
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth().semantics {
                            contentDescription = label
                            liveRegion = LiveRegionMode.Polite
                        }
                    )
                }
            }
            if (state.loadFailed) {
                item(key = "load-failed") {
                    AppInlineNotice(
                        message = stringResource(R.string.alarm_review_load_failed),
                        icon = Icons.Default.ErrorOutline,
                        color = AccentRed
                    )
                    TextButton(onClick = onRefresh, enabled = !state.working) { Text(stringResource(R.string.alarm_review_retry)) }
                }
            }
            if (state.completed > 0 && !state.working) {
                item(key = "completed") {
                    AppInlineNotice(
                        message = pluralStringResource(R.plurals.alarm_review_completed, state.completed, state.completed),
                        icon = Icons.Default.CheckCircle,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
            when {
                reviews == null -> if (!state.loadFailed) {
                    item(key = "loading") { AppLoadingCard(label = stringResource(R.string.alarm_review_working)) }
                }
                reviews.isEmpty() -> item(key = "empty") {
                    AppEmptyState(
                        icon = Icons.Default.CheckCircle,
                        title = stringResource(R.string.alarm_review_empty_title),
                        description = stringResource(R.string.alarm_review_empty_message)
                    )
                }
                else -> {
                    item(key = "intro") {
                        Text(
                            stringResource(R.string.alarm_review_intro),
                            color = TextSecondary,
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                    items(reviews, key = { it.alarm.id }) { review ->
                        AlarmReviewCard(
                            review = review,
                            failure = state.failures[review.alarm.id],
                            is24Hour = state.is24Hour,
                            enabled = !state.working,
                            onConfirm = { onConfirm(listOf(review)) },
                            onRetry = { onRetry(review) },
                            onEdit = { onEditAlarm(review.alarm.id) },
                            onTurnOff = { onTurnOff(review) }
                        )
                    }
                    // Below the last card, so that every alarm has passed the user before the button appears.
                    if (confirmable.size > 1) {
                        item(key = "confirm-all") {
                            Button(
                                onClick = { confirming = confirmable },
                                enabled = !state.working,
                                modifier = Modifier.fillMaxWidth().testTag("alarm-review-all")
                            ) { Text(pluralStringResource(R.plurals.alarm_review_confirm_all, confirmable.size, confirmable.size)) }
                        }
                    }
                }
            }
        }
    }

    confirming?.let { shown ->
        AlertDialog(
            onDismissRequest = { confirming = null },
            title = { Text(pluralStringResource(R.plurals.alarm_review_confirm_all_question, shown.size, shown.size)) },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    shown.forEach { Text(alarmName(it.alarm, state.is24Hour) + "\n" + nextRing(it.alarm, state.is24Hour)) }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    confirming = null
                    onConfirm(shown)
                }) { Text(stringResource(R.string.alarm_review_keep)) }
            },
            dismissButton = { TextButton(onClick = { confirming = null }) { Text(stringResource(R.string.cancel)) } }
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AlarmReviewCard(
    review: AlarmReview,
    failure: Int?,
    is24Hour: Boolean,
    enabled: Boolean,
    onConfirm: () -> Unit,
    onRetry: () -> Unit,
    onEdit: () -> Unit,
    onTurnOff: () -> Unit
) {
    val alarm = review.alarm
    AppSurfaceCard(modifier = Modifier.fillMaxWidth().testTag("alarm-review-${alarm.id}")) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(modifier = Modifier.semantics(mergeDescendants = true) {}) {
                Text(
                    alarmName(alarm, is24Hour),
                    color = TextPrimary,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold
                )
                Text(scheduleSummary(alarm), color = TextSecondary, style = MaterialTheme.typography.bodyMedium)
                Text(nextRing(alarm, is24Hour), color = TextPrimary, style = MaterialTheme.typography.bodyMedium)
                review.exceptions.forEach {
                    Text(exceptionSummary(it, is24Hour), color = TextSecondary, style = MaterialTheme.typography.bodySmall)
                }
            }
            // Plain text: a notice announces itself, which would read out every card of the list.
            Text(
                stringResource(
                    when (review.need) {
                        AlarmReviewNeed.CONFIRM -> R.string.alarm_review_need_confirm
                        AlarmReviewNeed.EDIT -> R.string.alarm_review_need_edit
                        AlarmReviewNeed.RETRY -> R.string.alarm_review_need_retry
                        AlarmReviewNeed.WAIT -> R.string.alarm_review_result_busy
                        AlarmReviewNeed.RECREATE -> R.string.alarm_review_need_recreate
                    }
                ),
                color = TextSecondary,
                style = MaterialTheme.typography.bodyMedium
            )
            if (failure != null) {
                AppInlineNotice(message = stringResource(failure), icon = Icons.Default.ErrorOutline, color = AccentRed)
            }
            if (review.need == AlarmReviewNeed.WAIT) return@Column
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                when (review.need) {
                    AlarmReviewNeed.CONFIRM -> Button(onClick = onConfirm, enabled = enabled) { Text(stringResource(R.string.alarm_review_keep)) }
                    AlarmReviewNeed.RETRY -> Button(onClick = onRetry, enabled = enabled) { Text(stringResource(R.string.alarm_review_retry)) }
                    else -> Unit
                }
                if (review.need != AlarmReviewNeed.RECREATE) {
                    OutlinedButton(onClick = onEdit, enabled = enabled) { Text(stringResource(R.string.alarm_review_edit)) }
                }
                TextButton(onClick = onTurnOff, enabled = enabled) { Text(stringResource(R.string.alarm_review_turn_off)) }
            }
        }
    }
}

private fun alarmName(alarm: Alarm, is24Hour: Boolean): String =
    listOf(AlarmTimeFormatter.format(alarm.hour, alarm.minute, is24Hour), alarm.label).filter { it.isNotBlank() }.joinToString("  ")

@Composable
private fun scheduleSummary(alarm: Alarm): String = when {
    alarm.shiftPattern.isNotBlank() -> stringResource(R.string.alarm_review_shift)
    alarm.repeatDays.isEmpty() && alarm.specificDate.isNotBlank() -> alarm.specificDate
    else -> alarm.repeatDays.toAlarmRepeatSummary()
}

private fun dateTime(at: Long, is24Hour: Boolean): String {
    val local = Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault())
    return local.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.FULL)) + " " +
        AlarmTimeFormatter.format(local.hour, local.minute, is24Hour)
}

@Composable
private fun nextRing(alarm: Alarm, is24Hour: Boolean): String =
    if (alarm.nextTriggerTime > 0L) stringResource(R.string.alarm_review_next, dateTime(alarm.nextTriggerTime, is24Hour))
    else stringResource(R.string.alarm_review_no_next)

@Composable
private fun exceptionSummary(exception: ScheduleException, is24Hour: Boolean): String {
    val base = dateTime(exception.baseTriggerTime, is24Hour)
    return if (exception.exceptionType == ScheduleException.TYPE_TIME_OVERRIDE) {
        stringResource(R.string.alarm_review_exception_time, base, dateTime(exception.overrideTriggerTime, is24Hour))
    } else {
        stringResource(R.string.alarm_review_exception_skip, base)
    }
}
