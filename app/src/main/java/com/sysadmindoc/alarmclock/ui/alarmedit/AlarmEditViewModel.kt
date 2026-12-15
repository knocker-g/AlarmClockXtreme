package com.sysadmindoc.alarmclock.ui.alarmedit

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.sysadmindoc.alarmclock.R
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.data.model.ShiftPattern
import com.sysadmindoc.alarmclock.data.repository.ActiveSessionMutationBlockedException
import com.sysadmindoc.alarmclock.data.repository.AlarmRepository
import com.sysadmindoc.alarmclock.domain.AlarmScheduler
import com.sysadmindoc.alarmclock.domain.LocationDismissPolicy
import com.sysadmindoc.alarmclock.domain.NextAlarmCalculator
import com.sysadmindoc.alarmclock.domain.session.SessionRuntimeBridgeAuthority
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import javax.inject.Inject

data class AlarmEditUiState(
    val hour: Int = 9,
    val minute: Int = 0,
    val label: String = "",
    val repeatDays: Set<DayOfWeek> = emptySet(),
    val ringtoneUri: String = "",
    val vibrationEnabled: Boolean = true,
    val vibrationIntensity: Int = 2,
    val volume: Int = 100,
    val overrideSystemVolume: Boolean = true,
    val gradualVolumeSeconds: Int = 60,
    val snoozeDurationMinutes: Int = 10,
    val maxSnoozeCount: Int = 3,
    val showOnLockScreen: Boolean = true,
    val challengeType: String = "NONE",
    val group: String = "",
    val flashWake: Boolean = false,
    val vibrationPattern: String = "default",
    val isEditing: Boolean = false,
    val isSaving: Boolean = false,
    val saveError: String? = null,
    val isEnabled: Boolean = true,
    val createdAt: Long = 0,
    val is24HourFormat: Boolean = false,
    val notFound: Boolean = false,
    // F3: TTS morning announcement
    val ttsEnabled: Boolean = false,
    // F4: Walk-steps challenge
    val walkStepsRequired: Int = 30,
    // Squat challenge
    val requiredSquats: Int = 10,
    // F5: Wake confirmation
    val wakeConfirmEnabled: Boolean = false,
    val wakeConfirmDelayMinutes: Int = 10,
    // F6: Smart alarm (light-sleep detection)
    val smartAlarmEnabled: Boolean = false,
    val smartAlarmWindowMinutes: Int = 30,
    // F13: Holiday skip and policy
    val holidayPolicy: String = Alarm.HOLIDAY_POLICY_FOLLOW_BASE,
    val skipOnHolidays: Boolean = false,
    // F7: NFC tag challenge
    val nfcTagId: String = "",
    // F8: Barcode challenge
    val barcodeValue: String = "",
    // F14: Spotify ringtone
    val spotifyUri: String = "",
    // Fires once the alarm is dismissed: NONE, WEBHOOK, HUE_SCENE or BROADCAST.
    val dismissActionType: String = "NONE",
    val dismissActionPayload: String = "",
    // F15: Philips Hue sunrise
    val hueEnabled: Boolean = false,
    val huePreWakeMinutes: Int = 30,
    // F16: Photo match challenge
    val photoMatchUri: String = "",
    // v1.2.0 new features
    val challengeChain: String = "",
    val progressiveSnooze: Boolean = false,
    val backupSoundEnabled: Boolean = false,
    val backupSoundDelaySec: Int = 40,
    val sunriseSimulation: Boolean = false,
    val sunriseMinutes: Int = 15,
    val specificDate: String = "",
    val profileName: String = "",
    val earlyDismissMinutes: Int = 0,
    val guardianEnabled: Boolean = false,
    val guardianPhone: String = "",
    val guardianDelaySec: Int = 300,
    val locationDismissEnabled: Boolean = false,
    val locationDismissLat: Double = 0.0,
    val locationDismissLng: Double = 0.0,
    val locationDismissRadius: Int = 100,
    val wifiDismissSsid: String = "",
    val internetRadioUrl: String = "",
    val flashlightStrobe: Boolean = false,
    val morningRoutine: String = "",
    // v1.4.0: Hardware button action during firing (NONE/SNOOZE/DISMISS)
    val hardwareButtonAction: String = "NONE",
    // v1.4.0: Auto-dismiss when the chosen ringtone finishes naturally
    val dismissAtRingtoneEnd: Boolean = false,
    // v1.10.3: Require a deliberate hold before dismiss on the firing screen
    val holdToDismissEnabled: Boolean = false,
    // v1.4.0: Random ringtone pool (comma-separated URIs)
    val ringtonePool: String = "",
    // v1.5.0: Sunrise/sunset-relative firing (minutes offset; 0 = use fixed time)
    val solarOffsetMinutes: Int = 0,
    // v1.5.0: Solar-offset anchor: "SUNRISE" or "SUNSET"
    val solarAnchor: String = "SUNRISE",
    // v1.12.0 (roadmap N7): pre-vibration delay in seconds (pairs with
    // gradualVolumeSeconds for a "gentle wake" preset).
    val vibrationDelaySeconds: Int = 0,
    val weatherEarlyMinutes: Int = 0,
    val firingBackgroundImageEnabled: Boolean = false,
    val firingBackgroundImageUri: String = "",
    val firingBackgroundBlurEnabled: Boolean = true,
    val shiftPattern: String = "",
    val shiftPatternStartDate: String = "",
    val timezonePolicy: String = Alarm.TIMEZONE_POLICY_LOCAL,
    val fixedTimezoneId: String = "",
    val forecastDates: List<ForecastEntry> = emptyList(),
    val allGroups: List<String> = emptyList(),
    val hasUnsavedChanges: Boolean = false,
    val isLoaded: Boolean = true,
    val activeOverrideType: String? = null,
    val activeOverrideTriggerTime: Long = 0L,
    val activeOverrideBaseTriggerTime: Long = 0L,
    val isActiveSessionLocked: Boolean = false
)

internal fun AlarmEditUiState.hasDraftChangesFrom(original: AlarmEditUiState): Boolean {
    fun AlarmEditUiState.comparableDraft() = copy(
        isSaving = false,
        saveError = null,
        notFound = false,
        forecastDates = emptyList(),
        hasUnsavedChanges = false,
        isLoaded = true,
        activeOverrideType = null,
        activeOverrideTriggerTime = 0L,
        activeOverrideBaseTriggerTime = 0L,
        isActiveSessionLocked = false
    )
    return comparableDraft() != original.comparableDraft()
}

internal fun AlarmEditUiState.hasScheduleAffectingChangesFrom(original: AlarmEditUiState?): Boolean {
    if (original == null) return false
    return hour != original.hour ||
        minute != original.minute ||
        repeatDays != original.repeatDays ||
        specificDate != original.specificDate ||
        shiftPattern != original.shiftPattern ||
        shiftPatternStartDate != original.shiftPatternStartDate ||
        timezonePolicy != original.timezonePolicy ||
        fixedTimezoneId != original.fixedTimezoneId ||
        holidayPolicy != original.holidayPolicy ||
        solarOffsetMinutes != original.solarOffsetMinutes ||
        solarAnchor != original.solarAnchor
}

data class ForecastEntry(
    val timeMillis: Long,
    val skippedByVacation: Boolean = false
)

@HiltViewModel
class AlarmEditViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    @ApplicationContext private val context: Context,
    private val repository: AlarmRepository,
    private val scheduler: AlarmScheduler,
    private val calculator: NextAlarmCalculator,
    private val preferencesManager: com.sysadmindoc.alarmclock.data.preferences.PreferencesManager,
    private val sessionBridgeAuthority: SessionRuntimeBridgeAuthority? = null
) : ViewModel() {

    private val alarmId: Long = savedStateHandle.get<Long>("alarmId") ?: -1

    private var loadedDraft: AlarmEditUiState? = null
    private var initialAlarm: Alarm? = null

    private val activeSessionLockedFlow: Flow<Boolean> = if (alarmId > 0L && sessionBridgeAuthority?.isBridgeActive() == true) {
        val sessionDao = runCatching { repository.database.alarmSessionDao() }.getOrNull()
        if (sessionDao != null) {
            sessionDao.observeActiveAlarmIds()
                .map { activeIds -> (alarmId in activeIds) && sessionBridgeAuthority.isBridgeActive() }
                .onStart {
                    emit(
                        runCatching {
                            sessionDao.getActiveSessionsForAlarm(alarmId).isNotEmpty()
                        }.getOrDefault(false)
                    )
                }
        } else {
            flowOf(false)
        }
    } else {
        flowOf(false)
    }

    private val _uiState = MutableStateFlow(AlarmEditUiState(isLoaded = false))
    val uiState: StateFlow<AlarmEditUiState> = combine(
        _uiState,
        repository.observeGroups(),
        activeSessionLockedFlow
    ) { state, groups, isActiveSessionLocked ->
        state.copy(
            allGroups = groups,
            hasUnsavedChanges = loadedDraft?.let { state.hasDraftChangesFrom(it) } == true,
            isActiveSessionLocked = isActiveSessionLocked
        )
    }
    .stateIn(viewModelScope, SharingStarted.Eagerly, _uiState.value)

    init {
        viewModelScope.launch {
            val settings = preferencesManager.getCurrentSettings()
            val is24h = settings.is24HourFormat

            if (alarmId > 0) {
                val alarm = repository.getById(alarmId)
                if (alarm != null && !alarm.isQuickAlarm) {
                    initialAlarm = alarm
                    _uiState.value = AlarmEditUiState(
                        hour = alarm.hour,
                        minute = alarm.minute,
                        label = alarm.label,
                        repeatDays = alarm.repeatDays,
                        ringtoneUri = alarm.ringtoneUri,
                        vibrationEnabled = alarm.vibrationEnabled,
                        vibrationIntensity = alarm.vibrationIntensity,
                        volume = alarm.volume,
                        overrideSystemVolume = alarm.overrideSystemVolume,
                        gradualVolumeSeconds = alarm.gradualVolumeSeconds,
                        snoozeDurationMinutes = alarm.snoozeDurationMinutes,
                        maxSnoozeCount = alarm.maxSnoozeCount,
                        showOnLockScreen = alarm.showOnLockScreen,
                        challengeType = alarm.challengeType,
                        group = alarm.group,
                        flashWake = alarm.flashWake,
                        vibrationPattern = alarm.vibrationPattern,
                        isEditing = true,
                        isEnabled = alarm.isEnabled,
                        createdAt = alarm.createdAt,
                        is24HourFormat = is24h,
                        ttsEnabled = alarm.ttsEnabled,
                        walkStepsRequired = alarm.walkStepsRequired,
                        requiredSquats = alarm.requiredSquats,
                        wakeConfirmEnabled = alarm.wakeConfirmEnabled,
                        wakeConfirmDelayMinutes = alarm.wakeConfirmDelayMinutes,
                        smartAlarmEnabled = alarm.smartAlarmEnabled,
                        smartAlarmWindowMinutes = alarm.smartAlarmWindowMinutes,
                        holidayPolicy = alarm.canonicalHolidayPolicy().name,
                        skipOnHolidays = (alarm.canonicalHolidayPolicy() == com.sysadmindoc.alarmclock.domain.evaluator.HolidayPolicy.EXCLUDE),
                        nfcTagId = alarm.nfcTagId,
                        barcodeValue = alarm.barcodeValue,
                        spotifyUri = alarm.spotifyUri,
                        dismissActionType = alarm.dismissActionType,
                        dismissActionPayload = alarm.dismissActionPayload,
                        hueEnabled = alarm.hueEnabled,
                        huePreWakeMinutes = alarm.huePreWakeMinutes,
                        photoMatchUri = alarm.photoMatchUri,
                        challengeChain = alarm.challengeChain,
                        progressiveSnooze = alarm.progressiveSnooze,
                        backupSoundEnabled = alarm.backupSoundEnabled,
                        backupSoundDelaySec = alarm.backupSoundDelaySec,
                        sunriseSimulation = alarm.sunriseSimulation,
                        sunriseMinutes = alarm.sunriseMinutes,
                        specificDate = alarm.specificDate,
                        profileName = alarm.profileName,
                        earlyDismissMinutes = alarm.earlyDismissMinutes,
                        guardianEnabled = alarm.guardianEnabled,
                        guardianPhone = alarm.guardianPhone,
                        guardianDelaySec = alarm.guardianDelaySec,
                        locationDismissEnabled = alarm.locationDismissEnabled,
                        locationDismissLat = alarm.locationDismissLat,
                        locationDismissLng = alarm.locationDismissLng,
                        locationDismissRadius = alarm.locationDismissRadius,
                        wifiDismissSsid = alarm.wifiDismissSsid,
                        internetRadioUrl = alarm.internetRadioUrl,
                        flashlightStrobe = alarm.flashlightStrobe,
                        morningRoutine = alarm.morningRoutine,
                        hardwareButtonAction = alarm.hardwareButtonAction,
                        dismissAtRingtoneEnd = alarm.dismissAtRingtoneEnd,
                        holdToDismissEnabled = alarm.holdToDismissEnabled,
                        ringtonePool = alarm.ringtonePool,
                        solarOffsetMinutes = alarm.solarOffsetMinutes,
                        solarAnchor = alarm.solarAnchor,
                        vibrationDelaySeconds = alarm.vibrationDelaySeconds,
                        weatherEarlyMinutes = alarm.weatherEarlyMinutes,
                        firingBackgroundImageEnabled = alarm.firingBackgroundImageEnabled,
                        firingBackgroundImageUri = alarm.firingBackgroundImageUri,
                        firingBackgroundBlurEnabled = alarm.firingBackgroundBlurEnabled,
                        shiftPattern = alarm.shiftPattern,
                        shiftPatternStartDate = alarm.shiftPatternStartDate,
                        timezonePolicy = alarm.timezonePolicy,
                        fixedTimezoneId = alarm.fixedTimezoneId,
                        activeOverrideType = runCatching {
                            repository.database.scheduleExceptionDao().getExceptionsForAlarmGeneration(alarm.id, alarm.generation).firstOrNull()?.exceptionType
                        }.getOrNull(),
                        activeOverrideTriggerTime = runCatching {
                            repository.database.scheduleExceptionDao().getExceptionsForAlarmGeneration(alarm.id, alarm.generation).firstOrNull()?.overrideTriggerTime ?: 0L
                        }.getOrDefault(0L),
                        activeOverrideBaseTriggerTime = runCatching {
                            repository.database.scheduleExceptionDao().getExceptionsForAlarmGeneration(alarm.id, alarm.generation).firstOrNull()?.baseTriggerTime ?: 0L
                        }.getOrDefault(0L)
                    )
                    loadedDraft = _uiState.value
                } else {
                    _uiState.value = _uiState.value.copy(notFound = true, is24HourFormat = is24h, isLoaded = true)
                }
            } else {
                // New alarm: default to current time rounded up to next 5 minutes
                val now = nowTimeProvider()
                val roundedMinute = ((now.minute / 5) + 1) * 5
                val adjustedHour = if (roundedMinute >= 60) (now.hour + 1) % 24 else now.hour
                // Settings > Defaults promises these apply to new alarms; the
                // editor used to ignore them and hardcode 10 min / 60 s.
                _uiState.value = AlarmEditUiState(
                    hour = adjustedHour,
                    minute = roundedMinute % 60,
                    is24HourFormat = is24h,
                    snoozeDurationMinutes = settings.defaultSnoozeDuration,
                    gradualVolumeSeconds = settings.defaultGradualVolume,
                    isLoaded = true
                )
                loadedDraft = _uiState.value
            }
        }
    }

    fun updateTime(hour: Int, minute: Int) {
        val normalizedHour = hour.coerceIn(0, 23)
        val normalizedMinute = minute.coerceIn(0, 59)
        if (_uiState.value.hour == normalizedHour && _uiState.value.minute == normalizedMinute) return
        _uiState.value = _uiState.value.copy(hour = normalizedHour, minute = normalizedMinute)
    }

    companion object {
        @androidx.annotation.VisibleForTesting
        internal var nowTimeProvider: () -> LocalTime = { LocalTime.now() }
    }

    fun updateLabel(label: String) {
        _uiState.value = _uiState.value.copy(label = label)
    }

    fun toggleDay(day: DayOfWeek) {
        val current = _uiState.value.repeatDays
        _uiState.value = _uiState.value.copy(
            repeatDays = if (day in current) current - day else current + day
        )
    }

    fun updateVibration(enabled: Boolean) {
        _uiState.value = _uiState.value.copy(vibrationEnabled = enabled)
    }

    fun updateVibrationIntensity(intensity: Int) {
        _uiState.value = _uiState.value.copy(vibrationIntensity = intensity.coerceIn(1, 2))
    }

    fun updateVolume(volume: Int) {
        _uiState.value = _uiState.value.copy(volume = volume.coerceIn(0, 100))
    }

    fun updateGradualVolume(seconds: Int) {
        _uiState.value = _uiState.value.copy(gradualVolumeSeconds = seconds)
    }

    /** v1.12.0 (roadmap N7): set per-alarm vibration start-delay (seconds). */
    fun updateVibrationDelay(seconds: Int) {
        _uiState.value = _uiState.value.copy(vibrationDelaySeconds = seconds.coerceIn(0, 600))
    }

    fun updateWeatherEarlyMinutes(minutes: Int) {
        _uiState.value = _uiState.value.copy(weatherEarlyMinutes = minutes.coerceIn(0, 60))
    }

    fun updateOverrideVolume(override: Boolean) {
        _uiState.value = _uiState.value.copy(overrideSystemVolume = override)
    }

    fun applyDontWakePartnerProfile() {
        _uiState.value = _uiState.value.copy(
            ringtoneUri = "",
            overrideSystemVolume = true,
            volume = 0,
            gradualVolumeSeconds = 0,
            vibrationEnabled = true,
            vibrationIntensity = 1,
            vibrationPattern = "default",
            backupSoundEnabled = false
        )
    }

    fun updateSnoozeDuration(minutes: Int) {
        _uiState.value = _uiState.value.copy(snoozeDurationMinutes = minutes)
    }

    /** 0 means unlimited. */
    fun updateMaxSnoozeCount(count: Int) {
        _uiState.value = _uiState.value.copy(maxSnoozeCount = count.coerceAtLeast(0))
    }

    fun updateChallengeType(type: String) {
        _uiState.value = _uiState.value.copy(challengeType = type)
    }

    fun updateRingtoneUri(uri: String) {
        _uiState.value = _uiState.value.copy(ringtoneUri = uri)
    }

    fun updateGroup(group: String) {
        _uiState.value = _uiState.value.copy(group = group)
    }

    fun addGroup(name: String) {
        if (name.isBlank()) return
        viewModelScope.launch {
            repository.addGroup(name)
            updateGroup(name)
        }
    }

    suspend fun countAlarmsInGroup(name: String): Int {
        return repository.countAlarmsByGroup(name, alarmId)
    }

    fun deleteGroup(name: String) {
        viewModelScope.launch {
            try {
                repository.deleteGroupWithAlarms(name)

                // If the deleted group was selected for this alarm, clear it locally.
                if (_uiState.value.group == name) {
                    updateGroup("")
                }
                // Sync loadedDraft ONLY if it matches the deleted group.
                if (loadedDraft?.group == name) {
                    loadedDraft = loadedDraft?.copy(group = "")
                }
            } catch (_: ActiveSessionMutationBlockedException) {
                _uiState.value = _uiState.value.copy(
                    saveError = context.getString(R.string.active_session_mutation_blocked)
                )
            }
        }
    }

    fun updateFlashWake(enabled: Boolean) {
        _uiState.value = _uiState.value.copy(flashWake = enabled)
    }

    fun updateVibrationPattern(pattern: String) {
        _uiState.value = _uiState.value.copy(vibrationPattern = pattern)
    }

    fun updateTtsEnabled(enabled: Boolean) {
        _uiState.value = _uiState.value.copy(ttsEnabled = enabled)
    }

    fun updateWalkSteps(steps: Int) {
        _uiState.value = _uiState.value.copy(walkStepsRequired = steps)
    }

    fun updateRequiredSquats(count: Int) {
        _uiState.value = _uiState.value.copy(requiredSquats = count)
    }

    fun updateWakeConfirm(enabled: Boolean, delayMinutes: Int? = null) {
        _uiState.value = _uiState.value.copy(
            wakeConfirmEnabled = enabled,
            wakeConfirmDelayMinutes = delayMinutes ?: _uiState.value.wakeConfirmDelayMinutes
        )
    }

    fun updateSmartAlarm(enabled: Boolean, windowMinutes: Int? = null) {
        _uiState.value = _uiState.value.copy(
            smartAlarmEnabled = enabled,
            smartAlarmWindowMinutes = (windowMinutes ?: _uiState.value.smartAlarmWindowMinutes)
                .coerceIn(0, Alarm.MAX_SMART_ALARM_WINDOW_MINUTES)
        )
    }

    fun updateHolidayPolicy(policy: String) {
        val normalized = when (policy.trim().uppercase()) {
            Alarm.HOLIDAY_POLICY_EXCLUDE -> Alarm.HOLIDAY_POLICY_EXCLUDE
            Alarm.HOLIDAY_POLICY_INCLUDE -> Alarm.HOLIDAY_POLICY_INCLUDE
            else -> Alarm.HOLIDAY_POLICY_FOLLOW_BASE
        }
        _uiState.value = _uiState.value.copy(
            holidayPolicy = normalized,
            skipOnHolidays = (normalized == Alarm.HOLIDAY_POLICY_EXCLUDE)
        )
    }

    fun updateSkipOnHolidays(skip: Boolean) {
        val policy = if (skip) Alarm.HOLIDAY_POLICY_EXCLUDE else Alarm.HOLIDAY_POLICY_FOLLOW_BASE
        _uiState.value = _uiState.value.copy(
            skipOnHolidays = skip,
            holidayPolicy = policy
        )
    }

    fun updateNfcTagId(tagId: String) {
        _uiState.value = _uiState.value.copy(nfcTagId = tagId)
    }

    fun updateBarcodeValue(value: String) {
        _uiState.value = _uiState.value.copy(barcodeValue = value)
    }

    fun updateSpotifyUri(uri: String) {
        _uiState.value = _uiState.value.copy(spotifyUri = uri)
    }

    fun updateDismissAction(type: String, payload: String? = null) {
        _uiState.value = _uiState.value.copy(
            dismissActionType = type,
            dismissActionPayload = if (type == "NONE") {
                ""
            } else {
                payload ?: _uiState.value.dismissActionPayload
            }
        )
    }

    fun updateHue(enabled: Boolean, preWakeMinutes: Int? = null) {
        _uiState.value = _uiState.value.copy(
            hueEnabled = enabled,
            huePreWakeMinutes = preWakeMinutes ?: _uiState.value.huePreWakeMinutes
        )
    }

    fun updatePhotoMatchUri(uri: String) {
        _uiState.value = _uiState.value.copy(photoMatchUri = uri)
    }

    fun updateChallengeChain(chain: String) { _uiState.value = _uiState.value.copy(challengeChain = chain) }
    fun updateProgressiveSnooze(enabled: Boolean) { _uiState.value = _uiState.value.copy(progressiveSnooze = enabled) }
    fun updateBackupSound(enabled: Boolean, delaySec: Int? = null) {
        _uiState.value = _uiState.value.copy(backupSoundEnabled = enabled, backupSoundDelaySec = delaySec ?: _uiState.value.backupSoundDelaySec)
    }
    fun updateSunriseSimulation(enabled: Boolean, minutes: Int? = null) {
        _uiState.value = _uiState.value.copy(sunriseSimulation = enabled, sunriseMinutes = minutes ?: _uiState.value.sunriseMinutes)
    }
    fun updateFiringBackgroundImage(uri: String) {
        val trimmed = uri.trim()
        _uiState.value = _uiState.value.copy(
            firingBackgroundImageUri = trimmed,
            firingBackgroundImageEnabled = trimmed.isNotBlank()
        )
    }
    fun updateFiringBackgroundImageEnabled(enabled: Boolean) {
        _uiState.value = _uiState.value.copy(
            firingBackgroundImageEnabled = enabled && _uiState.value.firingBackgroundImageUri.isNotBlank()
        )
    }
    fun updateFiringBackgroundBlur(enabled: Boolean) {
        _uiState.value = _uiState.value.copy(firingBackgroundBlurEnabled = enabled)
    }
    fun clearFiringBackgroundImage() {
        _uiState.value = _uiState.value.copy(
            firingBackgroundImageEnabled = false,
            firingBackgroundImageUri = "",
            firingBackgroundBlurEnabled = true
        )
    }
    fun updateSpecificDate(date: String) { _uiState.value = _uiState.value.copy(specificDate = date) }
    fun updateProfileName(name: String) { _uiState.value = _uiState.value.copy(profileName = name) }
    fun updateShiftPattern(pattern: String) {
        val sanitized = ShiftPattern.normalizedKey(pattern)
        _uiState.value = if (sanitized.isBlank()) {
            _uiState.value.copy(shiftPattern = "", shiftPatternStartDate = "")
        } else {
            _uiState.value.copy(
                shiftPattern = sanitized,
                shiftPatternStartDate = _uiState.value.shiftPatternStartDate.ifBlank {
                    LocalDate.now().toString()
                }
            )
        }
    }
    fun updateShiftPatternStartDate(date: String) {
        _uiState.value = _uiState.value.copy(shiftPatternStartDate = date)
    }
    fun updateTimezonePolicy(policy: String) {
        val fixed = policy == Alarm.TIMEZONE_POLICY_FIXED
        _uiState.value = _uiState.value.copy(
            timezonePolicy = if (fixed) Alarm.TIMEZONE_POLICY_FIXED else Alarm.TIMEZONE_POLICY_LOCAL,
            fixedTimezoneId = if (fixed) {
                _uiState.value.fixedTimezoneId.ifBlank { ZoneId.systemDefault().id }
            } else {
                ""
            }
        )
    }
    fun updateFixedTimezoneId(zoneId: String) {
        _uiState.value = _uiState.value.copy(fixedTimezoneId = zoneId)
    }
    fun updateEarlyDismiss(minutes: Int) { _uiState.value = _uiState.value.copy(earlyDismissMinutes = minutes) }
    fun updateGuardian(enabled: Boolean, phone: String? = null, delaySec: Int? = null) {
        _uiState.value = _uiState.value.copy(
            guardianEnabled = enabled,
            guardianPhone = phone ?: _uiState.value.guardianPhone,
            guardianDelaySec = delaySec ?: _uiState.value.guardianDelaySec
        )
    }
    fun updateLocationDismiss(enabled: Boolean) { _uiState.value = _uiState.value.copy(locationDismissEnabled = enabled) }
    fun updateLocationDismissTarget(latitude: Double, longitude: Double) {
        if (!LocationDismissPolicy.hasTarget(latitude, longitude)) return
        _uiState.value = _uiState.value.copy(
            locationDismissEnabled = true,
            locationDismissLat = latitude,
            locationDismissLng = longitude
        )
    }
    fun updateLocationDismissRadius(radiusMeters: Int) {
        _uiState.value = _uiState.value.copy(
            locationDismissRadius = LocationDismissPolicy.coerceRadius(radiusMeters)
        )
    }
    fun updateWifiDismissSsid(ssid: String) { _uiState.value = _uiState.value.copy(wifiDismissSsid = ssid) }
    fun updateInternetRadioUrl(url: String) { _uiState.value = _uiState.value.copy(internetRadioUrl = url) }
    fun updateFlashlightStrobe(enabled: Boolean) { _uiState.value = _uiState.value.copy(flashlightStrobe = enabled) }
    fun updateMorningRoutine(routine: String) { _uiState.value = _uiState.value.copy(morningRoutine = routine) }
    // v1.4.0 setters
    fun updateHardwareButtonAction(action: String) {
        val sanitized = when (action.uppercase()) {
            "SNOOZE", "DISMISS" -> action.uppercase()
            else -> "NONE"
        }
        _uiState.value = _uiState.value.copy(hardwareButtonAction = sanitized)
    }
    fun updateDismissAtRingtoneEnd(enabled: Boolean) {
        _uiState.value = _uiState.value.copy(dismissAtRingtoneEnd = enabled)
    }
    fun updateHoldToDismiss(enabled: Boolean) {
        _uiState.value = _uiState.value.copy(holdToDismissEnabled = enabled)
    }
    fun updateRingtonePool(pool: String) {
        // Normalise: trim each URI, drop blanks, dedupe while preserving order.
        val cleaned = pool.split(",")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .joinToString(",")
        _uiState.value = _uiState.value.copy(ringtonePool = cleaned)
    }
    // v1.5.0 setters
    fun updateSolarOffset(minutes: Int) {
        // Clamp ±12h so a typo can't strand an alarm off the day grid.
        _uiState.value = _uiState.value.copy(solarOffsetMinutes = minutes.coerceIn(-720, 720))
    }
    fun updateSolarAnchor(anchor: String) {
        val sanitized = if (anchor.uppercase() == "SUNSET") "SUNSET" else "SUNRISE"
        _uiState.value = _uiState.value.copy(solarAnchor = sanitized)
    }

    fun clearSaveError() {
        _uiState.value = _uiState.value.copy(saveError = null)
    }

    fun computeForecast() {
        viewModelScope.launch {
            val s = _uiState.value
            val probe = Alarm(
                hour = s.hour,
                minute = s.minute,
                repeatDays = s.repeatDays,
                specificDate = s.specificDate,
                solarOffsetMinutes = s.solarOffsetMinutes,
                solarAnchor = s.solarAnchor,
                shiftPattern = s.shiftPattern,
                shiftPatternStartDate = s.shiftPatternStartDate,
                timezonePolicy = s.timezonePolicy,
                fixedTimezoneId = s.fixedTimezoneId,
                holidayPolicy = s.holidayPolicy,
                skipOnHolidays = s.skipOnHolidays,
                isEnabled = true
            )
            val settings = preferencesManager.getCurrentSettings()
            val zone = java.time.ZoneId.systemDefault()
            val entries = mutableListOf<ForecastEntry>()
            var cursor = java.time.ZonedDateTime.now()
            repeat(7) {
                val raw = calculator.calculate(probe, cursor)
                if (raw <= 0L) return@repeat
                val adj = com.sysadmindoc.alarmclock.domain.VacationAlarmPolicy
                    .adjustTrigger(probe, raw, settings, zone) { a, from ->
                        calculator.calculate(a, from)
                    }
                entries.add(ForecastEntry(adj.triggerTime, adj.skippedByVacation))
                cursor = java.time.Instant.ofEpochMilli(raw)
                    .atZone(zone)
                    .plusMinutes(1)
            }
            _uiState.value = _uiState.value.copy(forecastDates = entries)
        }
    }

    private fun String.toChallengeReferenceLabel(): String = context.getString(
        when (this) {
            "NFC_SCAN" -> R.string.alarm_edit_challenge_ref_nfc
            "BARCODE_SCAN" -> R.string.alarm_edit_challenge_ref_barcode
            "PHOTO_MATCH" -> R.string.alarm_edit_challenge_ref_photo
            "WIFI_CONNECT" -> R.string.alarm_edit_challenge_ref_wifi
            else -> R.string.alarm_edit_challenge_ref_generic
        }
    )

    fun save(onComplete: () -> Unit) {
        // Re-entrancy guard: a fast double-tap on the Save button would otherwise
        // create two alarm rows. The state flag still updates, but races against
        // recomposition; this synchronous check is reliable.
        if (_uiState.value.isSaving) return

        // v1.11.3 (ALA-88) / F57: Block saving an alarm with an active canonical session or active legacy session.
        // A save would re-calculate the next trigger and overwrite the active session.
        val isBridgeActive = sessionBridgeAuthority?.isBridgeActive() == true
        if (alarmId != -1L && (
                uiState.value.isActiveSessionLocked ||
                preferencesManager.getCachedSettings().activeAlarmId == alarmId
            )
        ) {
            val msgRes = if (isBridgeActive) {
                R.string.active_session_mutation_blocked
            } else {
                R.string.alarmlist_cannot_modify_active_alarm
            }
            _uiState.value = _uiState.value.copy(
                isSaving = false,
                saveError = context.getString(msgRes)
            )
            return
        }

        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isSaving = true, saveError = null)
            if (alarmId != -1L && isBridgeActive) {
                val hasActiveCanonicalSession = runCatching {
                    repository.database.alarmSessionDao().getActiveSessionsForAlarm(alarmId).isNotEmpty()
                }.getOrDefault(false)
                if (hasActiveCanonicalSession) {
                    _uiState.value = _uiState.value.copy(
                        isSaving = false,
                        saveError = context.getString(R.string.active_session_mutation_blocked)
                    )
                    return@launch
                }
            }
            val s = _uiState.value

            // Physical-challenge readiness preflight: refuse to save an alarm whose
            // dismiss challenge has no registered reference, because it could never
            // be dismissed. Hardware/permission gaps only warn (handled in the UI);
            // missing references are a hard block.
            val missingReferences = missingChallengeReferences(
                challengeType = s.challengeType,
                challengeChain = s.challengeChain,
                references = ChallengeReferences(
                    nfcTagId = s.nfcTagId,
                    barcodeValue = s.barcodeValue,
                    photoMatchUri = s.photoMatchUri,
                    wifiDismissSsid = s.wifiDismissSsid
                )
            )
            if (missingReferences.isNotEmpty()) {
                val labels = missingReferences.joinToString(", ") { it.toChallengeReferenceLabel() }
                _uiState.value = _uiState.value.copy(
                    isSaving = false,
                    saveError = context.getString(R.string.alarm_edit_save_error_missing_refs, labels)
                )
                return@launch
            }
            if (
                s.locationDismissEnabled &&
                !LocationDismissPolicy.hasTarget(s.locationDismissLat, s.locationDismissLng)
            ) {
                _uiState.value = _uiState.value.copy(
                    isSaving = false,
                    saveError = context.getString(R.string.alarm_edit_save_error_location)
                )
                return@launch
            }

            val hasChanges = loadedDraft?.let { s.hasDraftChangesFrom(it) } == true

            val alarm = Alarm(
                id = if (s.isEditing) alarmId else 0,
                hour = s.hour,
                minute = s.minute,
                label = s.label,
                isEnabled = if (s.isEditing) {
                    if (hasChanges) true else s.isEnabled
                } else true,
                repeatDays = s.repeatDays,
                ringtoneUri = s.ringtoneUri,
                vibrationEnabled = s.vibrationEnabled,
                vibrationIntensity = s.vibrationIntensity,
                volume = s.volume,
                overrideSystemVolume = s.overrideSystemVolume,
                gradualVolumeSeconds = s.gradualVolumeSeconds,
                snoozeDurationMinutes = s.snoozeDurationMinutes,
                maxSnoozeCount = s.maxSnoozeCount,
                showOnLockScreen = s.showOnLockScreen,
                challengeType = s.challengeType,
                group = s.group,
                flashWake = s.flashWake,
                vibrationPattern = s.vibrationPattern,
                createdAt = if (s.isEditing && s.createdAt > 0) s.createdAt else System.currentTimeMillis(),
                ttsEnabled = s.ttsEnabled,
                walkStepsRequired = s.walkStepsRequired,
                requiredSquats = s.requiredSquats,
                wakeConfirmEnabled = s.wakeConfirmEnabled,
                wakeConfirmDelayMinutes = s.wakeConfirmDelayMinutes,
                smartAlarmEnabled = s.smartAlarmEnabled,
                smartAlarmWindowMinutes = s.smartAlarmWindowMinutes,
                skipOnHolidays = (s.holidayPolicy == Alarm.HOLIDAY_POLICY_EXCLUDE),
                holidayPolicy = s.holidayPolicy,
                nfcTagId = s.nfcTagId,
                barcodeValue = s.barcodeValue,
                spotifyUri = s.spotifyUri,
                dismissActionType = s.dismissActionType,
                dismissActionPayload = s.dismissActionPayload,
                hueEnabled = s.hueEnabled,
                huePreWakeMinutes = s.huePreWakeMinutes,
                photoMatchUri = s.photoMatchUri,
                challengeChain = s.challengeChain,
                progressiveSnooze = s.progressiveSnooze,
                backupSoundEnabled = s.backupSoundEnabled,
                backupSoundDelaySec = s.backupSoundDelaySec,
                sunriseSimulation = s.sunriseSimulation,
                sunriseMinutes = s.sunriseMinutes,
                specificDate = s.specificDate,
                profileName = s.profileName,
                earlyDismissMinutes = s.earlyDismissMinutes,
                guardianEnabled = s.guardianEnabled,
                guardianPhone = s.guardianPhone,
                guardianDelaySec = s.guardianDelaySec,
                locationDismissEnabled = s.locationDismissEnabled,
                locationDismissLat = s.locationDismissLat,
                locationDismissLng = s.locationDismissLng,
                locationDismissRadius = s.locationDismissRadius,
                wifiDismissSsid = s.wifiDismissSsid,
                internetRadioUrl = s.internetRadioUrl,
                flashlightStrobe = s.flashlightStrobe,
                morningRoutine = s.morningRoutine,
                hardwareButtonAction = s.hardwareButtonAction,
                dismissAtRingtoneEnd = s.dismissAtRingtoneEnd,
                holdToDismissEnabled = s.holdToDismissEnabled,
                ringtonePool = s.ringtonePool,
                solarOffsetMinutes = s.solarOffsetMinutes,
                solarAnchor = s.solarAnchor,
                vibrationDelaySeconds = s.vibrationDelaySeconds,
                weatherEarlyMinutes = s.weatherEarlyMinutes,
                firingBackgroundImageEnabled = s.firingBackgroundImageEnabled,
                firingBackgroundImageUri = s.firingBackgroundImageUri,
                firingBackgroundBlurEnabled = s.firingBackgroundBlurEnabled,
                shiftPattern = s.shiftPattern,
                shiftPatternStartDate = s.shiftPatternStartDate,
                timezonePolicy = s.timezonePolicy,
                fixedTimezoneId = s.fixedTimezoneId,
                generation = initialAlarm?.generation ?: 1,
                revision = initialAlarm?.revision ?: 1,
                scheduleKind = if (s.repeatDays.isNotEmpty() || s.shiftPattern.isNotBlank() || s.holidayPolicy == Alarm.HOLIDAY_POLICY_INCLUDE) {
                    Alarm.SCHEDULE_KIND_REPEATING
                } else if (initialAlarm != null && initialAlarm?.scheduleKind == Alarm.SCHEDULE_KIND_REPEATING) {
                    if (loadedDraft?.repeatDays?.isNotEmpty() == true && s.repeatDays.isEmpty()) {
                        Alarm.SCHEDULE_KIND_ONE_TIME
                    } else {
                        Alarm.SCHEDULE_KIND_REPEATING
                    }
                } else {
                    initialAlarm?.scheduleKind ?: Alarm.SCHEDULE_KIND_ONE_TIME
                }
            ).sanitized()

            try {
                if (s.isEditing && !alarm.isEnabled) {
                    when (val persistResult = repository.updateDisabledWithLegacyV1CancelWitness(alarm)) {
                        is com.sysadmindoc.alarmclock.data.repository.AlarmRepository.LegacyV1CancelWitnessPersistResult.Committed -> {
                            val cancelled = scheduler.cancelSuspending(alarmId)
                            if (!cancelled) {
                                runCatching {
                                    com.sysadmindoc.alarmclock.worker.BootRescheduleWorker.enqueue(
                                        context = context,
                                        sourceAction = "ALARM_EDIT_DISABLE_CANCEL_FAILED",
                                        forceRecalculate = false
                                    )
                                }
                                _uiState.value = _uiState.value.copy(
                                    isSaving = false,
                                    saveError = context.getString(R.string.alarm_edit_save_error_generic)
                                )
                                return@launch
                            }
                            val settled = AlarmScheduler.completePendingLegacyV1CancelWitness(
                                repository,
                                persistResult.witnessToken
                            )
                            if (!settled) {
                                android.util.Log.w(
                                    "AlarmEditViewModel",
                                    "Edit-disable post-cancel witness settlement failed for alarm $alarmId (${persistResult.witnessToken}); enqueuing BootRescheduleWorker"
                                )
                                runCatching {
                                    com.sysadmindoc.alarmclock.worker.BootRescheduleWorker.enqueue(
                                        context = context,
                                        sourceAction = "ALARM_EDIT_WITNESS_SETTLE_FAILED",
                                        forceRecalculate = false
                                    )
                                }
                            }
                            scheduler.syncBedtimeDndRule()
                            onComplete()
                        }
                        is com.sysadmindoc.alarmclock.data.repository.AlarmRepository.LegacyV1CancelWitnessPersistResult.RejectedByExistingNonLegacyIntent,
                        com.sysadmindoc.alarmclock.data.repository.AlarmRepository.LegacyV1CancelWitnessPersistResult.CasRejected -> {
                            _uiState.value = _uiState.value.copy(
                                isSaving = false,
                                saveError = context.getString(R.string.alarm_edit_save_error_generic)
                            )
                            return@launch
                        }
                    }
                } else {
                    val targetId = if (s.isEditing) {
                        repository.update(alarm)
                        alarmId
                    } else {
                        repository.save(alarm)
                    }
                    val savedAlarm = repository.getById(targetId) ?: alarm.copy(id = targetId)
                    if (savedAlarm.isEnabled) {
                        val outcome = scheduler.schedule(savedAlarm)
                        if (outcome is com.sysadmindoc.alarmclock.domain.ScheduleOutcome.PermissionBlocked) {
                            android.util.Log.w("AlarmEditViewModel", "Alarm $targetId saved in DB, but exact alarm permission is revoked (${outcome.reason})")
                        } else if (outcome is com.sysadmindoc.alarmclock.domain.ScheduleOutcome.RegistrationFailed) {
                            android.util.Log.w("AlarmEditViewModel", "Alarm $targetId saved in DB; OS registration failed, pending background recovery")
                        }
                    } else {
                        scheduler.syncBedtimeDndRule()
                    }
                    onComplete()
                }
            } catch (e: ActiveSessionMutationBlockedException) {
                _uiState.value = _uiState.value.copy(
                    isSaving = false,
                    saveError = context.getString(R.string.active_session_mutation_blocked)
                )
            } catch (e: com.sysadmindoc.alarmclock.data.repository.StaleAlarmException) {
                _uiState.value = _uiState.value.copy(
                    isSaving = false,
                    saveError = context.getString(R.string.alarm_edit_save_error_stale)
                )
            } catch (e: Exception) {
                e.printStackTrace()
                _uiState.value = _uiState.value.copy(
                    isSaving = false,
                    saveError = context.getString(R.string.alarm_edit_save_error_generic)
                )
            }
        }
    }
}
