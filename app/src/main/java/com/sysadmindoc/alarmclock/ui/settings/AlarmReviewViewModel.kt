package com.sysadmindoc.alarmclock.ui.settings

import android.util.Log
import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.sysadmindoc.alarmclock.R
import com.sysadmindoc.alarmclock.data.preferences.PreferencesManager
import com.sysadmindoc.alarmclock.data.repository.ActiveSessionMutationBlockedException
import com.sysadmindoc.alarmclock.data.repository.AlarmRepository
import com.sysadmindoc.alarmclock.domain.AlarmReview
import com.sysadmindoc.alarmclock.domain.AlarmReviewNeed
import com.sysadmindoc.alarmclock.domain.AlarmScheduler
import com.sysadmindoc.alarmclock.domain.AlarmScheduler.ConfirmAlarmResult
import com.sysadmindoc.alarmclock.domain.ScheduleAuthorityPreflightAssessor
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class AlarmReviewUiState(
    /** Null until the first check has finished. */
    val reviews: List<AlarmReview>? = null,
    val loadFailed: Boolean = false,
    val working: Boolean = false,
    /** The last failed action of an alarm, shown on its card. */
    @field:StringRes val failures: Map<Long, Int> = emptyMap(),
    val completed: Int = 0,
    val is24Hour: Boolean = false
)

/**
 * Alarms that are older than the ledger or whose registration is unfinished. The check only reads; an alarm changes
 * only through the action the user takes on it. An empty list does not mean that the scheduling route may be switched.
 */
@HiltViewModel
class AlarmReviewViewModel @Inject constructor(
    private val assessor: ScheduleAuthorityPreflightAssessor,
    private val scheduler: AlarmScheduler,
    private val repository: AlarmRepository,
    private val preferencesManager: PreferencesManager
) : ViewModel() {

    private val _state = MutableStateFlow(AlarmReviewUiState())
    val state: StateFlow<AlarmReviewUiState> = _state.asStateFlow()

    /** While an action runs, the list stays as the user saw it. */
    fun refresh() = runExclusively { load() }

    /** Confirms exactly the alarms the user was shown; each one is checked again on its own. */
    fun confirm(shown: List<AlarmReview>) = act(shown.filter { it.need == AlarmReviewNeed.CONFIRM }) { review ->
        failureOf(scheduler.confirmExistingAlarm(review.alarm, review.exceptions, review.restoreEpoch))
    }

    fun retry(review: AlarmReview) = act(listOf(review)) { failureOf(scheduler.retryPendingRegistration(it.alarm.id)) }

    fun turnOff(review: AlarmReview) = act(listOf(review)) { turnOff(it.alarm.id) }

    /** The same order as switching an alarm off in the alarm list. */
    private suspend fun turnOff(alarmId: Long): Int? {
        val current = repository.getById(alarmId)?.takeIf { it.isEnabled } ?: return null
        val settings = preferencesManager.getCurrentSettings()
        if (settings.activeAlarmId == alarmId) return R.string.alarm_review_result_busy
        val minutesLeft = (current.nextTriggerTime - System.currentTimeMillis()) / 60_000
        if (settings.cancellationLockMinutes > 0 && current.nextTriggerTime > 0 && minutesLeft in 0..settings.cancellationLockMinutes) {
            return R.string.alarm_review_result_locked
        }
        if (!scheduler.cancelSuspending(alarmId)) return R.string.alarm_review_result_failed
        try {
            repository.setEnabled(alarmId, enabled = false, nextTrigger = 0)
        } catch (_: ActiveSessionMutationBlockedException) {
            repository.getById(alarmId)?.takeIf { it.isEnabled && it.nextTriggerTime > System.currentTimeMillis() }
                ?.let { scheduler.schedule(it) }
            return R.string.alarm_review_result_busy
        }
        scheduler.syncBedtimeDndRule()
        return null
    }

    private fun act(targets: List<AlarmReview>, action: suspend (AlarmReview) -> Int?) {
        if (targets.isEmpty()) return
        runExclusively {
            _state.update { state -> state.copy(failures = state.failures - targets.map { it.alarm.id }.toSet(), completed = 0) }
            for (review in targets) {
                // Leaving the screen stops before the next alarm, never in the middle of one.
                val failure = withContext(NonCancellable) {
                    try {
                        action(review)
                    } catch (e: Exception) {
                        Log.e(TAG, "Alarm ${review.alarm.id} could not be processed", e)
                        R.string.alarm_review_result_failed
                    }
                }
                _state.update {
                    if (failure == null) it.copy(completed = it.completed + 1)
                    else it.copy(failures = it.failures + (review.alarm.id to failure))
                }
            }
            load()
        }
    }

    private fun failureOf(result: ConfirmAlarmResult): Int? = when (result) {
        ConfirmAlarmResult.CONFIRMED -> null
        ConfirmAlarmResult.CHANGED -> R.string.alarm_review_result_changed
        ConfirmAlarmResult.BUSY -> R.string.alarm_review_result_busy
        ConfirmAlarmResult.NEEDS_EDIT -> R.string.alarm_review_need_edit
        ConfirmAlarmResult.PERMISSION_MISSING -> R.string.alarm_review_result_permission
        ConfirmAlarmResult.NOT_REGISTERED -> R.string.alarm_review_result_failed
    }

    private suspend fun load() {
        try {
            val report = assessor.assessCutoverReadiness()
            check(report.evidenceReadable) { "The alarms could not be read" }
            val reviews = report.reviews
            val is24Hour = preferencesManager.getCurrentSettings().is24HourFormat
            _state.update { state ->
                state.copy(
                    reviews = reviews.sortedBy { it.alarm.nextTriggerTime },
                    loadFailed = false,
                    failures = state.failures.filterKeys { id -> reviews.any { it.alarm.id == id } },
                    is24Hour = is24Hour
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Alarms could not be checked", e)
            _state.update { it.copy(loadFailed = true) }
        }
    }

    /** All calls come from the main thread, so the flag alone keeps a double tap from starting a second run. */
    private fun runExclusively(block: suspend () -> Unit) {
        if (_state.value.working) return
        _state.update { it.copy(working = true) }
        viewModelScope.launch {
            try {
                block()
            } finally {
                _state.update { it.copy(working = false) }
            }
        }
    }

    private companion object {
        const val TAG = "AlarmReviewViewModel"
    }
}
