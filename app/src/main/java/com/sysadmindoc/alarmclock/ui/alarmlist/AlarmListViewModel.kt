package com.sysadmindoc.alarmclock.ui.alarmlist

import android.content.Context
import com.sysadmindoc.alarmclock.R
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.sysadmindoc.alarmclock.data.local.entity.AlarmEvent
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.data.preferences.AppSettings
import com.sysadmindoc.alarmclock.data.preferences.PreferencesManager
import com.sysadmindoc.alarmclock.data.preferences.isPaused
import com.sysadmindoc.alarmclock.data.repository.ActiveSessionMutationBlockedException
import com.sysadmindoc.alarmclock.data.repository.AlarmEventRepository
import com.sysadmindoc.alarmclock.data.repository.AlarmRepository
import com.sysadmindoc.alarmclock.domain.session.SessionRuntimeBridgeAuthority
import com.sysadmindoc.alarmclock.domain.AlarmScheduler
import com.sysadmindoc.alarmclock.domain.GroupTabPosition
import com.sysadmindoc.alarmclock.domain.NextAlarmCalculator
import com.sysadmindoc.alarmclock.domain.QuickAlarmScheduler
import com.sysadmindoc.alarmclock.domain.QuickCreationResult
import com.sysadmindoc.alarmclock.domain.QuickTimeResolver
import com.sysadmindoc.alarmclock.domain.ScheduleOutcome
import com.sysadmindoc.alarmclock.domain.VacationAlarmPolicy
import com.sysadmindoc.alarmclock.ui.templates.AlarmTemplate
import com.sysadmindoc.alarmclock.util.AlarmTimeFormatter
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import javax.inject.Inject
import com.sysadmindoc.alarmclock.data.local.entity.ScheduleException
import com.sysadmindoc.alarmclock.domain.evaluator.DurableOneTimeOverrideAdapter
import com.sysadmindoc.alarmclock.domain.evaluator.OneTimeOverrideOutcome
import com.sysadmindoc.alarmclock.domain.evaluator.OneTimeOverrideResult
import com.sysadmindoc.alarmclock.ui.alarmlist.components.OneTimeOverrideTarget
import com.sysadmindoc.alarmclock.ui.alarmlist.components.isEligibleForOneTimeOverride

enum class AlarmSortOrder { TIME, MANUAL, CREATED, ENABLED_FIRST }

enum class GroupDerivedState {
    ALL_ON,
    ALL_OFF,
    MIXED,
    EMPTY
}

fun List<Alarm>.deriveGroupState(groupName: String): GroupDerivedState {
    val members = filter { !it.isQuickAlarm && it.group == groupName }
    if (members.isEmpty()) return GroupDerivedState.EMPTY
    val enabledCount = members.count { it.isEnabled }
    return when {
        enabledCount == members.size -> GroupDerivedState.ALL_ON
        enabledCount == 0 -> GroupDerivedState.ALL_OFF
        else -> GroupDerivedState.MIXED
    }
}

data class GroupBulkToggleResult(
    val groupName: String,
    val targetEnabled: Boolean,
    val changedCount: Int,
    val skippedCount: Int,
    val scheduleBlockedCount: Int = 0,
    val scheduleFailedCount: Int = 0
)

internal fun sortAlarmsForList(alarms: List<Alarm>, sort: AlarmSortOrder): List<Alarm> {
    return when (sort) {
        AlarmSortOrder.TIME -> alarms.sortedBy { it.hour * 60 + it.minute }
        AlarmSortOrder.MANUAL -> alarms.sortedWith(
            compareBy<Alarm> { it.sortOrder }
                .thenBy { it.hour * 60 + it.minute }
                .thenBy { it.id }
        )
        AlarmSortOrder.CREATED -> alarms.sortedByDescending { it.id }
        AlarmSortOrder.ENABLED_FIRST -> alarms.sortedWith(
            compareByDescending<Alarm> { it.isEnabled }
                .thenBy { it.hour * 60 + it.minute }
                .thenBy { it.id }
        )
    }
}

internal fun reorderAlarmIds(
    visibleIds: List<Long>,
    movedId: Long,
    targetId: Long
): List<Long> {
    val fromIndex = visibleIds.indexOf(movedId)
    val targetIndex = visibleIds.indexOf(targetId)
    if (fromIndex == -1 || targetIndex == -1 || fromIndex == targetIndex) {
        return visibleIds
    }
    return visibleIds.toMutableList().apply {
        val moved = removeAt(fromIndex)
        add(targetIndex, moved)
    }
}

internal fun mergeFilteredReorderDirect(
    globalIds: List<Long>,
    finalVisibleIds: List<Long>,
    initialVisibleIds: List<Long>
): List<Long> {
    if (finalVisibleIds == initialVisibleIds) return globalIds

    val occupiedIndices = globalIds.indices.filter { globalIds[it] in initialVisibleIds }
    if (occupiedIndices.size != finalVisibleIds.size) return globalIds

    val result = globalIds.toMutableList()
    occupiedIndices.forEachIndexed { idx, globalIdx ->
        result[globalIdx] = finalVisibleIds[idx]
    }
    return result
}

internal fun mergeFilteredReorder(
    globalIds: List<Long>,
    visibleIds: List<Long>,
    movedId: Long,
    targetId: Long
): List<Long> {
    val reorderedVisible = reorderAlarmIds(visibleIds, movedId, targetId)
    return mergeFilteredReorderDirect(globalIds, reorderedVisible, visibleIds)
}

private data class SelectionSnapshot(
    val selectedIds: Set<Long>,
    val isSelectionMode: Boolean,
    val undoAlarm: Alarm?,
    val selectedGroup: String?,
    val selectedProfile: String?
)

data class AlarmListUiState(
    val alarms: List<Alarm> = emptyList(),
    val nextAlarm: Alarm? = null,
    val remainingTime: String = "",
    val vacationActive: Boolean = false,
    val sortOrder: AlarmSortOrder = AlarmSortOrder.TIME,
    val is24HourFormat: Boolean = false,
    val groups: List<String> = emptyList(),
    val selectedGroup: String? = null,
    val profiles: List<String> = emptyList(),
    val selectedProfile: String? = null,
    val undoAlarm: Alarm? = null,
    val selectedIds: Set<Long> = emptySet(),
    val isSelectionMode: Boolean = false,
    val napDefaultMinutes: Int = 20,
    val latestEvents: Map<Long, AlarmEvent> = emptyMap(),
    val activeAlarmId: Long? = null,
    val activeAlarmIds: Set<Long> = emptySet(),
    val groupTabPosition: GroupTabPosition = GroupTabPosition.TOP,
    val quickDefaultRingtoneUri: String = "",
    val quickDefaultVibrationEnabled: Boolean = true,
    val quickDefaultVolume: Int = 100,
    // v1.5.2: Current vacation window bounds surfaced so the list card can
    // flag individual alarms whose next trigger falls inside it — before
    // this, the scheduler silently suppressed them while the UI still said
    // "Next alarm in 3 days". 0/0 = no active window.
    val vacationStartMillis: Long = 0L,
    val vacationEndMillis: Long = 0L,
    /**
     * When "Pause alarms for N days" is active, the moment it expires. 0 when
     * not paused. Without this the list only knew that every trigger was 0, so
     * each card claimed it had to be re-enabled by hand, which is untrue, and
     * the only Resume control was three screens away in Settings.
     */
    val pausedUntilMillis: Long = 0L,
    /**
     * v1.15.35: Explicit loading state for the first-run database sync.
     * Prevents the list from briefly rendering the "No Alarms" empty state
     * while Room is warming up.
     */
    val isInitialLoading: Boolean = true,
    val activeExceptions: Map<Long, ScheduleException> = emptyMap(),
    val overrideTarget: OneTimeOverrideTarget? = null
)

@HiltViewModel
class AlarmListViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val repository: AlarmRepository,
    private val scheduler: AlarmScheduler,
    private val calculator: NextAlarmCalculator,
    private val preferencesManager: PreferencesManager,
    private val eventRepository: AlarmEventRepository,
    private val quickAlarmScheduler: QuickAlarmScheduler? = null,
    private val database: com.sysadmindoc.alarmclock.data.local.AlarmDatabase? = null,
    private val scheduleExceptionRepository: com.sysadmindoc.alarmclock.data.repository.ScheduleExceptionRepository? = null,
    private val oneTimeOverrideAdapter: com.sysadmindoc.alarmclock.domain.evaluator.DurableOneTimeOverrideAdapter? = null,
    private val sessionBridgeAuthority: SessionRuntimeBridgeAuthority? = null
) : ViewModel() {

    /** One-shot events for polished list action feedback. */
    private val _feedback = MutableSharedFlow<String>(replay = 1, extraBufferCapacity = 1)
    val feedbackEvents: SharedFlow<String> = _feedback.asSharedFlow()

    private val _sortOrder = MutableStateFlow(AlarmSortOrder.TIME)
    private val _selectedGroup = MutableStateFlow<String?>(null)
    private val _selectedProfile = MutableStateFlow<String?>(null)
    private val _undoAlarm = MutableStateFlow<Alarm?>(null)
    private val _selectedIds = MutableStateFlow<Set<Long>>(emptySet())
    private val _isSelectionMode = MutableStateFlow(false)
    private var lastSortCycleMillis = 0L
    internal var nowEpochMsProvider: () -> Long = { System.currentTimeMillis() }

    private val effectiveOneTimeOverrideAdapter by lazy {
        oneTimeOverrideAdapter ?: database?.let {
            DurableOneTimeOverrideAdapter(
                it,
                alarmScheduler = scheduler,
                sessionBridgeAuthority = sessionBridgeAuthority
            )
        }
    }

    private val _overrideTarget = MutableStateFlow<OneTimeOverrideTarget?>(null)
    val overrideTarget: StateFlow<OneTimeOverrideTarget?> = _overrideTarget.asStateFlow()
    private val _isOverrideSubmitting = MutableStateFlow(false)

    private val activeExceptionsFlow: Flow<Map<Long, ScheduleException>> = if (scheduleExceptionRepository != null) {
        scheduleExceptionRepository.observeAll().map { list -> list.associateBy { it.alarmId } }
    } else if (database != null) {
        database.scheduleExceptionDao().observeAll().map { list -> list.associateBy { it.alarmId } }
    } else {
        flowOf(emptyMap())
    }

    private val activeAlarmIdsFlow: Flow<Set<Long>> = if (sessionBridgeAuthority?.isBridgeActive() == true) {
        val sessionDao = (database ?: runCatching { repository.database }.getOrNull())?.alarmSessionDao()
        if (sessionDao != null) {
            sessionDao.observeActiveAlarmIds()
                .map { ids -> if (sessionBridgeAuthority.isBridgeActive()) ids.toSet() else emptySet() }
                .onStart {
                    emit(
                        runCatching {
                            sessionDao.getActiveSessions().map { it.alarmId }.toSet()
                        }.getOrDefault(emptySet())
                    )
                }
        } else {
            flowOf(emptySet())
        }
    } else {
        flowOf(emptySet())
    }

    private val overrideStateFlow = combine(_overrideTarget, _isOverrideSubmitting) { target, isSubmitting ->
        target?.copy(isSubmitting = isSubmitting)
    }

    private val exceptionAndOverrideFlow = combine(
        activeExceptionsFlow,
        overrideStateFlow,
        activeAlarmIdsFlow
    ) { exceptions, target, activeIds ->
        Triple(exceptions, target, activeIds)
    }

    private val alarmsWithLatestEvents = combine(
        repository.observeAll(),
        eventRepository.observeLatestEventsPerAlarm()
    ) { alarms, events ->
        alarms to events.filter { it.firedAt > 0 }.associateBy { it.alarmId }
    }

    // Ticker emits every 30s so the remaining-time countdown stays fresh
    // Not a StateFlow: that drops a value equal to the one before, so only the first tick would arrive.
    private val ticker = flow {
        while (true) {
            emit(Unit)
            delay(30_000L)
        }
    }

    val uiState: StateFlow<AlarmListUiState> = combine(
        alarmsWithLatestEvents,
        repository.observeEnabled(),
        preferencesManager.settings,
        _sortOrder,
        combine(
            combine(ticker, _selectedIds, _isSelectionMode, _undoAlarm, combine(_selectedGroup, _selectedProfile) { g, p -> g to p }) { _, sel, mode, undo, gp ->
                SelectionSnapshot(sel, mode, undo, gp.first, gp.second)
            },
            exceptionAndOverrideFlow
        ) { snap, (exceptions, target, activeIds) ->
            Triple(snap, exceptions, target to activeIds)
        }
    ) { (alarms, latestEventsMap), enabledAlarms, settings, sort, (snap, exceptionsMap, targetAndActive) ->
        val (target, activeIds) = targetAndActive
        val now = System.currentTimeMillis()

        // Future-valid next alarm selection: earliest nextTriggerTime > now among enabled alarms
        val validNextAlarm = enabledAlarms.filter { it.nextTriggerTime > now }.minByOrNull { it.nextTriggerTime }

        // Hide disabled (completed/expired) Quick Alarms from list projection so no OFF Quick card state is exposed
        var filtered = alarms.filter { alarm ->
            !alarm.isQuickAlarm || alarm.isEnabled
        }

        // Extract unique groups from Normal alarms (Quick alarms do not participate in Groups)
        val groups = alarms.filter { !it.isQuickAlarm }
            .map { it.group.trim() }
            .filter { it.isNotBlank() }
            .distinct()
            .sorted()

        if (!snap.selectedGroup.isNullOrBlank()) {
            filtered = filtered.filter { it.group == snap.selectedGroup }
        }

        if (!snap.selectedProfile.isNullOrBlank()) {
            filtered = filtered.filter { it.profileName == snap.selectedProfile }
        }

        val sorted = sortAlarmsForList(filtered, sort)

        val profiles = alarms.map { it.profileName.trim() }
            .filter { it.isNotBlank() }
            .distinct()
            .sorted()

        AlarmListUiState(
            alarms = sorted,
            nextAlarm = validNextAlarm,
            remainingTime = if (validNextAlarm != null && validNextAlarm.nextTriggerTime > now) {
                calculator.formatRemaining(context, validNextAlarm.nextTriggerTime)
            } else "",
            vacationActive = VacationAlarmPolicy.isActive(settings, now),
            sortOrder = sort,
            is24HourFormat = settings.is24HourFormat,
            quickDefaultRingtoneUri = settings.quickDefaultRingtoneUri,
            quickDefaultVibrationEnabled = settings.quickDefaultVibrationEnabled,
            quickDefaultVolume = settings.quickDefaultVolume,
            groups = groups,
            selectedGroup = snap.selectedGroup,
            profiles = profiles,
            selectedProfile = snap.selectedProfile,
            undoAlarm = snap.undoAlarm,
            selectedIds = snap.selectedIds,
            isSelectionMode = snap.isSelectionMode,
            napDefaultMinutes = settings.napDefaultMinutes,
            latestEvents = latestEventsMap,
            activeAlarmId = settings.activeAlarmId,
            activeAlarmIds = activeIds,
            vacationStartMillis = if (VacationAlarmPolicy.hasConfiguredWindow(settings)) {
                settings.vacationStartMillis
            } else 0L,
            vacationEndMillis = if (VacationAlarmPolicy.hasConfiguredWindow(settings)) {
                settings.vacationEndMillis
            } else 0L,
            pausedUntilMillis = if (settings.isPaused(now)) settings.pauseUntilMillis else 0L,
            groupTabPosition = GroupTabPosition.fromKey(settings.groupTabPosition),
            activeExceptions = exceptionsMap,
            overrideTarget = target,
            isInitialLoading = false
        )
    }.stateIn(
        viewModelScope,
        SharingStarted.Eagerly,
        AlarmListUiState(isInitialLoading = true)
    )

    init {
        // v1.15.42 (ALA-7): Auto-clear group filter if the group no longer exists.
        // This ensures the internal state cleans up side-effect-free, and
        // prevents a ghost filter from reviving if a same-named group is re-added.
        repository.observeGroups()
            .onEach { groups ->
                val current = _selectedGroup.value
                if (current != null && current !in groups) {
                    _selectedGroup.value = null
                }
            }
            .launchIn(viewModelScope)

        viewModelScope.launch {
            delay(3000)
            val prefs = context.getSharedPreferences("snooze_suggest", Context.MODE_PRIVATE)
            val lastSuggestDay = prefs.getString("last_suggest_day", "")
            val today = LocalDate.now().toString()
            if (lastSuggestDay == today) return@launch
            val alarms = repository.getAll()
            for (alarm in alarms.filter { it.isEnabled }) {
                val avg = eventRepository.avgSnoozeCountForAlarm(alarm.id) ?: continue
                if (avg >= 3.0) {
                    val label = alarm.label.ifBlank { "%d:%02d".format(alarm.hour, alarm.minute) }
                    emitFeedback(context.getString(R.string.alarmlist_snooze_suggestion, label, avg.toInt()))
                    prefs.edit().putString("last_suggest_day", today).apply()
                    break
                }
            }
        }
    }

    fun cycleSortOrder() {
        val now = System.currentTimeMillis()
        if (now - lastSortCycleMillis < 1_200L) return
        lastSortCycleMillis = now
        _sortOrder.value = when (_sortOrder.value) {
            AlarmSortOrder.TIME -> AlarmSortOrder.MANUAL
            AlarmSortOrder.MANUAL -> AlarmSortOrder.CREATED
            AlarmSortOrder.CREATED -> AlarmSortOrder.ENABLED_FIRST
            AlarmSortOrder.ENABLED_FIRST -> AlarmSortOrder.TIME
        }
    }

    private val mutationMutex = Mutex()

    private fun isAlarmActiveCached(alarmId: Long, settings: AppSettings): Boolean {
        if (sessionBridgeAuthority?.isBridgeActive() == true) {
            return alarmId in uiState.value.activeAlarmIds
        }
        return settings.activeAlarmId == alarmId
    }

    private suspend fun isAlarmActiveInDb(alarmId: Long, settings: AppSettings): Boolean {
        if (sessionBridgeAuthority?.isBridgeActive() == true) {
            val sessionDao = (database ?: runCatching { repository.database }.getOrNull())?.alarmSessionDao()
            if (sessionDao != null) {
                return sessionDao.getActiveSessionsForAlarm(alarmId).isNotEmpty()
            }
            return alarmId in uiState.value.activeAlarmIds
        }
        return settings.activeAlarmId == alarmId
    }

    private fun activeSessionBlockedMessage(): String {
        val resId = if (sessionBridgeAuthority?.isBridgeActive() == true) {
            R.string.active_session_mutation_blocked
        } else {
            R.string.alarmlist_cannot_modify_active_alarm
        }
        return context.getString(resId)
    }

    suspend fun setGroupEnabled(groupName: String, targetEnabled: Boolean): GroupBulkToggleResult = mutationMutex.withLock {
        if (groupName.isBlank()) {
            return@withLock GroupBulkToggleResult(groupName, targetEnabled, 0, 0)
        }

        // 1. Read current Normal members for this group from DB (Quick Alarms excluded by identity)
        val groupMembers = repository.getAlarmsByGroup(groupName)
            .filter { !it.isQuickAlarm && it.group == groupName }

        if (groupMembers.isEmpty()) {
            return@withLock GroupBulkToggleResult(groupName, targetEnabled, 0, 0)
        }

        // 2. Identify active session owner at the mutation boundary
        val currentSettings = preferencesManager.getCurrentSettings()
        val activeId = currentSettings.activeAlarmId
        val isBridgeActive = sessionBridgeAuthority?.isBridgeActive() == true

        var changedCount = 0
        var skippedCount = 0
        val preparedAlarms = mutableListOf<Alarm>()
        val alarmsToSchedule = mutableListOf<Alarm>()
        var scheduleBlockedCount = 0
        var scheduleFailedCount = 0

        for (alarm in groupMembers) {
            // Guard against modifying active session (legacy: activeAlarmId; canonical: F57 all 4 active states)
            val isActive = if (isBridgeActive) {
                isAlarmActiveInDb(alarm.id, currentSettings)
            } else {
                activeId != null && activeId > 0L && alarm.id == activeId && !targetEnabled
            }
            if (isActive) {
                skippedCount++
                continue
            }

            if (alarm.isEnabled != targetEnabled) {
                val nextTrigger = if (targetEnabled) calculator.calculate(alarm) else 0L
                val updated = alarm.copy(
                    isEnabled = targetEnabled,
                    nextTriggerTime = nextTrigger
                )
                if (targetEnabled) {
                    preparedAlarms.add(updated)
                    alarmsToSchedule.add(updated)
                    changedCount++
                } else {
                    if (scheduler.cancelSuspending(alarm.id)) {
                        preparedAlarms.add(updated)
                        changedCount++
                    } else {
                        scheduleFailedCount++
                    }
                }
            }
        }

        if (preparedAlarms.isNotEmpty()) {
            // 3. Transactional DB update for eligible member definitions
            try {
                repository.updateAlarmsEnabledTransaction(preparedAlarms)
            } catch (_: ActiveSessionMutationBlockedException) {
                preparedAlarms.forEach { prepared ->
                    val current = repository.getById(prepared.id)
                    if (current != null && current.isEnabled && current.nextTriggerTime > System.currentTimeMillis()) {
                        scheduler.schedule(current)
                    }
                }
                emitFeedback(activeSessionBlockedMessage())
                return@withLock GroupBulkToggleResult(
                    groupName = groupName,
                    targetEnabled = targetEnabled,
                    changedCount = 0,
                    skippedCount = groupMembers.size
                )
            }

            // 4. Reconcile OS schedules after DB commit against current DB truth
            alarmsToSchedule.forEach { alarm ->
                val current = repository.getById(alarm.id)
                if (current != null && current.isEnabled) {
                    val outcome = scheduler.schedule(current)
                    when (outcome) {
                        is ScheduleOutcome.PermissionBlocked -> scheduleBlockedCount++
                        is ScheduleOutcome.RegistrationFailed -> scheduleFailedCount++
                        else -> {}
                    }
                } else if (current != null) {
                    scheduler.cancelSuspending(current.id)
                }
            }
            scheduler.syncBedtimeDndRule()
        }

        // 5. Emit feedback
        val localizedGroupName = com.sysadmindoc.alarmclock.util.AlarmPublicText.getLocalizedName(groupName, context)
        val message = if (targetEnabled) {
            when {
                scheduleBlockedCount > 0 || scheduleFailedCount > 0 -> {
                    context.getString(R.string.alarmlist_group_enabled_with_schedule_error, changedCount)
                }
                skippedCount > 0 -> {
                    context.getString(R.string.alarmlist_group_enabled_with_skipped, changedCount, skippedCount)
                }
                else -> {
                    context.resources.getQuantityString(R.plurals.alarmlist_group_enabled, changedCount, changedCount, localizedGroupName)
                }
            }
        } else {
            when {
                scheduleFailedCount > 0 -> {
                    context.getString(R.string.alarm_edit_save_error_generic)
                }
                skippedCount > 0 -> {
                    context.getString(R.string.alarmlist_group_disabled_with_skipped, changedCount, skippedCount)
                }
                else -> {
                    context.resources.getQuantityString(R.plurals.alarmlist_group_disabled, changedCount, changedCount, localizedGroupName)
                }
            }
        }
        emitFeedback(message)

        return@withLock GroupBulkToggleResult(
            groupName = groupName,
            targetEnabled = targetEnabled,
            changedCount = changedCount,
            skippedCount = skippedCount,
            scheduleBlockedCount = scheduleBlockedCount,
            scheduleFailedCount = scheduleFailedCount
        )
    }

    private val reorderMutex = Mutex()

    fun commitReorder(
        finalVisibleIds: List<Long>,
        initialVisibleIds: List<Long>
    ) {
        if (finalVisibleIds == initialVisibleIds || finalVisibleIds.size <= 1) return
        _sortOrder.value = AlarmSortOrder.MANUAL
        viewModelScope.launch {
            reorderMutex.withLock {
                val globalAlarms = repository.getAll()
                val globalIds = globalAlarms.map { it.id }

                val validFinal = finalVisibleIds.filter { it in globalIds }
                val validInitial = initialVisibleIds.filter { it in globalIds }
                if (validFinal.size <= 1 || validFinal.size != validInitial.size) return@withLock

                val completeOrder = mergeFilteredReorderDirect(globalIds, validFinal, validInitial)
                if (completeOrder != globalIds) {
                    repository.updateSortOrders(completeOrder)
                    emitFeedback(context.getString(R.string.alarmlist_manual_order_saved))
                }
            }
        }
    }

    fun moveAlarm(
        movedAlarmId: Long,
        targetAlarmId: Long,
        visibleAlarmIds: List<Long>
    ) {
        val reordered = reorderAlarmIds(visibleAlarmIds, movedAlarmId, targetAlarmId)
        commitReorder(reordered, visibleAlarmIds)
    }

    fun selectGroup(group: String?) {
        _selectedGroup.value = group
    }

    fun selectProfile(profile: String?) {
        _selectedProfile.value = profile
    }

    private val _alarmStats = MutableStateFlow<AlarmEventRepository.PerAlarmStats?>(null)
    val alarmStats: StateFlow<AlarmEventRepository.PerAlarmStats?> = _alarmStats.asStateFlow()

    fun loadAlarmStats(alarmId: Long) {
        viewModelScope.launch {
            _alarmStats.value = eventRepository.getPerAlarmStats(alarmId)
        }
    }

    fun clearAlarmStats() {
        _alarmStats.value = null
    }

    // -- Multi-select --

    fun toggleSelection(alarmId: Long) {
        val current = _selectedIds.value
        _selectedIds.value = if (alarmId in current) current - alarmId else current + alarmId
        _isSelectionMode.value = _selectedIds.value.isNotEmpty()
    }

    fun selectMany(alarmIds: Set<Long>) {
        _selectedIds.value = alarmIds
        _isSelectionMode.value = _selectedIds.value.isNotEmpty()
    }

    fun clearSelection() {
        _selectedIds.value = emptySet()
        _isSelectionMode.value = false
    }

    fun deleteSelected() {
        viewModelScope.launch {
            mutationMutex.withLock {
                val currentSettings = preferencesManager.getCurrentSettings()
                val ids = _selectedIds.value.toList().filterNot { isAlarmActiveInDb(it, currentSettings) }
                var deletedCount = 0
                var failedCount = 0
                ids.forEach { id ->
                    if (scheduler.cancelSuspending(id)) {
                        try {
                            repository.getById(id)?.let {
                                repository.delete(it)
                                deletedCount++
                            }
                        } catch (_: ActiveSessionMutationBlockedException) {
                            repository.getById(id)?.let { stillActive ->
                                if (stillActive.isEnabled && stillActive.nextTriggerTime > System.currentTimeMillis()) {
                                    scheduler.schedule(stillActive)
                                }
                            }
                            failedCount++
                        }
                    } else {
                        failedCount++
                    }
                }
                if (deletedCount > 0) {
                    scheduler.syncBedtimeDndRule()
                }
                clearSelection()
                if (failedCount > 0) {
                    emitFeedback(context.getString(R.string.alarm_edit_save_error_generic))
                } else if (deletedCount > 0) {
                    emitFeedback(
                        context.resources.getQuantityString(R.plurals.feedback_multialarm_deleted, deletedCount, deletedCount)
                    )
                }
            }
        }
    }

    fun enableSelected() {
        viewModelScope.launch {
            mutationMutex.withLock {
                val currentSettings = preferencesManager.getCurrentSettings()
                var enabledCount = 0
                var blockedCount = 0
                var failedCount = 0
                _selectedIds.value.forEach { id ->
                    if (isAlarmActiveInDb(id, currentSettings)) return@forEach
                    val alarm = repository.getById(id) ?: return@forEach
                    if (!alarm.isEnabled) {
                        val nextTrigger = calculator.calculate(alarm)
                        try {
                            repository.setEnabled(id, enabled = true, nextTrigger = nextTrigger)
                            val outcome = scheduler.schedule(alarm.copy(isEnabled = true, nextTriggerTime = nextTrigger))
                            when (outcome) {
                                is com.sysadmindoc.alarmclock.domain.ScheduleOutcome.PermissionBlocked -> blockedCount++
                                is com.sysadmindoc.alarmclock.domain.ScheduleOutcome.RegistrationFailed -> failedCount++
                                else -> enabledCount++
                            }
                        } catch (_: ActiveSessionMutationBlockedException) {
                            blockedCount++
                        }
                    }
                }
                clearSelection()
                val totalProcessed = enabledCount + blockedCount + failedCount
                if (totalProcessed > 0) {
                    val message = when {
                        blockedCount > 0 -> context.getString(R.string.feedback_multialarm_enabled_blocked, enabledCount, blockedCount)
                        failedCount > 0 -> context.getString(R.string.feedback_multialarm_enabled_failed, enabledCount, failedCount)
                        else -> context.resources.getQuantityString(R.plurals.feedback_multialarm_enabled, enabledCount, enabledCount)
                    }
                    emitFeedback(message)
                }
            }
        }
    }

    fun disableSelected() {
        viewModelScope.launch {
            mutationMutex.withLock {
                val currentSettings = preferencesManager.getCurrentSettings()
                val ids = _selectedIds.value.toList().filterNot { isAlarmActiveInDb(it, currentSettings) }
                var disabledCount = 0
                var failedCount = 0
                ids.forEach { id ->
                    if (scheduler.cancelSuspending(id)) {
                        try {
                            repository.setEnabled(id, enabled = false, nextTrigger = 0)
                            disabledCount++
                        } catch (_: ActiveSessionMutationBlockedException) {
                            repository.getById(id)?.let { stillActive ->
                                if (stillActive.isEnabled && stillActive.nextTriggerTime > System.currentTimeMillis()) {
                                    scheduler.schedule(stillActive)
                                }
                            }
                            failedCount++
                        }
                    } else {
                        failedCount++
                    }
                }
                if (disabledCount > 0) {
                    scheduler.syncBedtimeDndRule()
                }
                clearSelection()
                if (failedCount > 0) {
                    emitFeedback(context.getString(R.string.alarm_edit_save_error_generic))
                } else if (disabledCount > 0) {
                    emitFeedback(
                        context.resources.getQuantityString(R.plurals.feedback_multialarm_paused, disabledCount, disabledCount)
                    )
                }
            }
        }
    }

    /** Ends a "Pause alarms for N days" window early and re-arms everything. */
    fun resumeAlarms() {
        viewModelScope.launch {
            mutationMutex.withLock {
                preferencesManager.update { it.copy(pauseUntilMillis = 0L) }
                scheduler.rescheduleAll(forceRecalculate = true)
            }
        }
    }

    fun toggleAlarm(alarm: Alarm) {
        if (isAlarmActiveCached(alarm.id, preferencesManager.getCachedSettings())) {
            emitFeedback(activeSessionBlockedMessage())
            return
        }
        viewModelScope.launch {
            mutationMutex.withLock {
                val currentSettings = preferencesManager.getCurrentSettings()
                if (isAlarmActiveInDb(alarm.id, currentSettings)) {
                    emitFeedback(activeSessionBlockedMessage())
                    return@withLock
                }
                val current = repository.getById(alarm.id) ?: return@withLock
                val newEnabled = !current.isEnabled
                if (newEnabled) {
                    val nextTrigger = calculator.calculate(current)
                    try {
                        repository.setEnabled(current.id, enabled = true, nextTrigger = nextTrigger)
                    } catch (_: ActiveSessionMutationBlockedException) {
                        emitFeedback(activeSessionBlockedMessage())
                        return@withLock
                    }
                    val outcome = scheduler.schedule(current.copy(isEnabled = true, nextTriggerTime = nextTrigger))
                    val message = when (outcome) {
                        is com.sysadmindoc.alarmclock.domain.ScheduleOutcome.PermissionBlocked ->
                            context.getString(R.string.feedback_alarm_enabled_permission_blocked)
                        is com.sysadmindoc.alarmclock.domain.ScheduleOutcome.RegistrationFailed ->
                            context.getString(R.string.feedback_alarm_enabled_registration_failed)
                        else ->
                            context.getString(R.string.feedback_alarm_enabled_for, formatFeedbackTime(nextTrigger))
                    }
                    emitFeedback(message)
                } else {
                    val lockMinutes = preferencesManager.getCachedSettings().cancellationLockMinutes
                    if (lockMinutes > 0 && current.nextTriggerTime > 0) {
                        val minutesUntilFire = (current.nextTriggerTime - System.currentTimeMillis()) / 60_000
                        if (minutesUntilFire in 0..lockMinutes) {
                            emitFeedback(context.getString(R.string.alarmlist_cancellation_locked, minutesUntilFire.toInt()))
                            return@withLock
                        }
                    }
                    disableAlarm(current)
                }
            }
        }
    }

    fun forceDisableAlarm(alarm: Alarm) {
        viewModelScope.launch {
            mutationMutex.withLock {
                val currentSettings = preferencesManager.getCurrentSettings()
                if (isAlarmActiveInDb(alarm.id, currentSettings)) {
                    emitFeedback(activeSessionBlockedMessage())
                    return@withLock
                }
                val current = repository.getById(alarm.id) ?: return@withLock
                if (disableAlarm(current)) {
                    emitFeedback(context.getString(R.string.feedback_cancellation_lock_overridden_paused))
                }
            }
        }
    }

    private suspend fun disableAlarm(alarm: Alarm): Boolean {
        if (!scheduler.cancelSuspending(alarm.id)) {
            emitFeedback(context.getString(R.string.alarm_edit_save_error_generic))
            return false
        }
        try {
            repository.setEnabled(alarm.id, enabled = false, nextTrigger = 0)
        } catch (_: ActiveSessionMutationBlockedException) {
            repository.getById(alarm.id)?.let { stillActive ->
                if (stillActive.isEnabled && stillActive.nextTriggerTime > System.currentTimeMillis()) {
                    scheduler.schedule(stillActive)
                }
            }
            emitFeedback(activeSessionBlockedMessage())
            return false
        }
        scheduler.syncBedtimeDndRule()
        emitFeedback(context.getString(R.string.feedback_alarm_paused))
        return true
    }

    fun deleteAlarm(alarm: Alarm) {
        if (isAlarmActiveCached(alarm.id, preferencesManager.getCachedSettings())) {
            emitFeedback(activeSessionBlockedMessage())
            return
        }
        viewModelScope.launch {
            mutationMutex.withLock {
                val currentSettings = preferencesManager.getCurrentSettings()
                if (isAlarmActiveInDb(alarm.id, currentSettings)) {
                    emitFeedback(activeSessionBlockedMessage())
                    return@withLock
                }
                val current = repository.getById(alarm.id) ?: return@withLock
                if (!scheduler.cancelSuspending(current.id)) {
                    emitFeedback(context.getString(R.string.alarm_edit_save_error_generic))
                    return@withLock
                }
                try {
                    repository.delete(current)
                } catch (_: ActiveSessionMutationBlockedException) {
                    repository.getById(current.id)?.let { stillActive ->
                        if (stillActive.isEnabled && stillActive.nextTriggerTime > System.currentTimeMillis()) {
                            scheduler.schedule(stillActive)
                        }
                    }
                    emitFeedback(activeSessionBlockedMessage())
                    return@withLock
                }
                scheduler.syncBedtimeDndRule()
                _undoAlarm.value = current
            }
        }
    }

    fun undoDelete() {
        val alarm = _undoAlarm.value ?: return
        _undoAlarm.value = null
        viewModelScope.launch {
            val id = repository.save(alarm)
            val restored = alarm.copy(id = id)
            if (restored.isEnabled) {
                val outcome = if (restored.nextTriggerTime > System.currentTimeMillis()) {
                    scheduler.scheduleAt(restored, restored.nextTriggerTime)
                } else {
                    scheduler.schedule(restored)
                }
                if (outcome is com.sysadmindoc.alarmclock.domain.ScheduleOutcome.PermissionBlocked) {
                    emitFeedback(context.getString(R.string.feedback_alarm_restored_permission_blocked))
                } else if (outcome is com.sysadmindoc.alarmclock.domain.ScheduleOutcome.RegistrationFailed) {
                    emitFeedback(context.getString(R.string.feedback_alarm_restored_registration_failed))
                }
            }
        }
    }

    fun confirmDelete() {
        _undoAlarm.value = null
    }

    /**
     * Duplicate an alarm with a new ID, same settings, enabled by default.
     */
    fun duplicateAlarm(alarm: Alarm) {
        viewModelScope.launch {
            val duplicate = alarm.copy(
                id = 0,
                label = if (alarm.label.isBlank()) {
                    context.getString(R.string.alarmlist_copy)
                } else {
                    context.getString(R.string.alarmlist_copy_of, alarm.label)
                },
                isEnabled = true,
                createdAt = System.currentTimeMillis(),
                nextTriggerTime = 0,
                sortOrder = 0
            )
            val id = repository.save(duplicate)
            val saved = duplicate.copy(id = id)
            val nextTrigger = calculator.calculate(saved)
            repository.updateNextTrigger(id, nextTrigger)
            val outcome = scheduler.schedule(saved.copy(nextTriggerTime = nextTrigger))
            val message = when (outcome) {
                is com.sysadmindoc.alarmclock.domain.ScheduleOutcome.PermissionBlocked ->
                    context.getString(R.string.feedback_alarm_copied_permission_blocked)
                is com.sysadmindoc.alarmclock.domain.ScheduleOutcome.RegistrationFailed ->
                    context.getString(R.string.feedback_alarm_copied_registration_failed)
                else ->
                    if (duplicate.label.isBlank()) {
                        context.getString(R.string.alarmlist_duplicated)
                    } else {
                        context.getString(R.string.alarmlist_label_duplicated, duplicate.label)
                    }
            }
            emitFeedback(message)
        }
    }

    /**
     * Create a quick alarm X minutes from now.
     * One-shot, no repeat, default settings.
     */
    suspend fun createQuickAlarm(
        minutesFromNow: Int,
        ringtoneUri: String? = null,
        vibrationEnabled: Boolean? = null,
        volume: Int? = null,
        retryAlarmId: Long? = null
    ): QuickCreationResult {
        if (retryAlarmId != null && retryAlarmId > 0L) {
            val existing = repository.getById(retryAlarmId)
            if (existing == null || !existing.isQuickAlarm || !existing.isEnabled) {
                return QuickCreationResult.ValidationRejected
            }
            if (existing.quickTriggerEpochMs <= System.currentTimeMillis()) {
                return QuickCreationResult.ValidationRejected
            }
            val qScheduler = quickAlarmScheduler ?: QuickAlarmScheduler(context, repository)
            val outcome = qScheduler.scheduleQuickAlarm(existing)
            return when (outcome) {
                is ScheduleOutcome.Armed -> {
                    emitFeedback(context.getString(R.string.alarmlist_quick_alarm_set, formatFeedbackTime(existing.quickTriggerEpochMs)))
                    QuickCreationResult.CreatedAndArmed(existing.id, existing.quickTriggerEpochMs)
                }
                is ScheduleOutcome.PermissionBlocked -> {
                    emitFeedback("Exact alarm permission required for Quick Alarm")
                    QuickCreationResult.PermissionBlocked(existing.id, outcome.reason)
                }
                is ScheduleOutcome.RegistrationFailed -> {
                    emitFeedback("Failed to schedule Quick Alarm")
                    QuickCreationResult.RegistrationFailed(existing.id, outcome.cause)
                }
                else -> {
                    emitFeedback("Failed to schedule Quick Alarm")
                    QuickCreationResult.RegistrationFailed(existing.id, null)
                }
            }
        }

        if (minutesFromNow !in 1..180) return QuickCreationResult.ValidationRejected

        val nowEpoch = System.currentTimeMillis()
        val triggerTime = QuickTimeResolver.resolveRelative(minutesFromNow, nowEpoch)
            ?: return QuickCreationResult.ValidationRejected

        val nowElapsed = android.os.SystemClock.elapsedRealtime()
        val durationMs = minutesFromNow * 60 * 1000L
        val relativeElapsedMs = nowElapsed + durationMs
        val instant = Instant.ofEpochMilli(triggerTime)
        val localTime = instant.atZone(ZoneId.systemDefault()).toLocalTime()

        val currentSettings = preferencesManager.getCurrentSettings()
        val effectiveRingtone = ringtoneUri?.takeIf { it.isNotBlank() } ?: currentSettings.quickDefaultRingtoneUri
        val effectiveVibration = vibrationEnabled ?: currentSettings.quickDefaultVibrationEnabled
        val effectiveVolume = volume ?: currentSettings.quickDefaultVolume

        val quickAlarm = Alarm(
            hour = localTime.hour,
            minute = localTime.minute,
            label = context.getString(R.string.alarmlist_quick_alarm_label, minutesFromNow),
            ringtoneUri = effectiveRingtone,
            vibrationEnabled = effectiveVibration,
            volume = effectiveVolume,
            isEnabled = true,
            repeatDays = emptySet(),
            snoozeDurationMinutes = 0,
            maxSnoozeCount = 0,
            challengeType = "NONE",
            group = "",
            wakeConfirmEnabled = false,
            kind = Alarm.KIND_QUICK,
            quickTriggerEpochMs = triggerTime,
            quickRelativeElapsedMs = relativeElapsedMs,
            quickBootCount = quickAlarmScheduler?.currentBootCount() ?: -1L,
            nextTriggerTime = triggerTime
        )

        val id = repository.save(quickAlarm)
        val saved = quickAlarm.copy(id = id)

        val qScheduler = quickAlarmScheduler ?: QuickAlarmScheduler(context, repository)
        val outcome = qScheduler.scheduleQuickAlarm(saved)

        return when (outcome) {
            is ScheduleOutcome.Armed -> {
                preferencesManager.saveQuickDeliveryDefaults(
                    effectiveRingtone,
                    effectiveVibration,
                    effectiveVolume
                )
                emitFeedback(context.getString(R.string.alarmlist_quick_alarm_set, formatFeedbackTime(triggerTime)))
                QuickCreationResult.CreatedAndArmed(id, triggerTime)
            }
            is ScheduleOutcome.PermissionBlocked -> {
                emitFeedback("Exact alarm permission required for Quick Alarm")
                QuickCreationResult.PermissionBlocked(id, outcome.reason)
            }
            is ScheduleOutcome.RegistrationFailed -> {
                emitFeedback("Failed to schedule Quick Alarm")
                QuickCreationResult.RegistrationFailed(id, outcome.cause)
            }
            else -> {
                emitFeedback("Failed to schedule Quick Alarm")
                QuickCreationResult.RegistrationFailed(id, null)
            }
        }
    }

    /**
     * Create an absolute Quick alarm for the next occurrence of [hour]:[minute] (< 24h).
     */
    suspend fun createAbsoluteQuickAlarm(
        hour: Int,
        minute: Int,
        ringtoneUri: String? = null,
        vibrationEnabled: Boolean? = null,
        volume: Int? = null,
        retryAlarmId: Long? = null
    ): QuickCreationResult {
        if (retryAlarmId != null && retryAlarmId > 0L) {
            val existing = repository.getById(retryAlarmId)
            if (existing == null || !existing.isQuickAlarm || !existing.isEnabled) {
                return QuickCreationResult.ValidationRejected
            }
            if (existing.quickTriggerEpochMs <= System.currentTimeMillis()) {
                return QuickCreationResult.ValidationRejected
            }
            val qScheduler = quickAlarmScheduler ?: QuickAlarmScheduler(context, repository)
            val outcome = qScheduler.scheduleQuickAlarm(existing)
            return when (outcome) {
                is ScheduleOutcome.Armed -> {
                    emitFeedback(context.getString(R.string.alarmlist_quick_alarm_set, formatFeedbackTime(existing.quickTriggerEpochMs)))
                    QuickCreationResult.CreatedAndArmed(existing.id, existing.quickTriggerEpochMs)
                }
                is ScheduleOutcome.PermissionBlocked -> {
                    emitFeedback("Exact alarm permission required for Quick Alarm")
                    QuickCreationResult.PermissionBlocked(existing.id, outcome.reason)
                }
                is ScheduleOutcome.RegistrationFailed -> {
                    emitFeedback("Failed to schedule Quick Alarm")
                    QuickCreationResult.RegistrationFailed(existing.id, outcome.cause)
                }
                else -> {
                    emitFeedback("Failed to schedule Quick Alarm")
                    QuickCreationResult.RegistrationFailed(existing.id, null)
                }
            }
        }

        val nowEpoch = System.currentTimeMillis()
        val nowZone = ZoneId.systemDefault()
        val triggerEpochMs = QuickTimeResolver.resolveAbsolute(hour, minute, nowEpoch, nowZone)
            ?: return QuickCreationResult.ValidationRejected

        val durationMs = (triggerEpochMs - nowEpoch).coerceAtLeast(60_000L)
        val nowElapsed = android.os.SystemClock.elapsedRealtime()
        val relativeElapsedMs = nowElapsed + durationMs
        val instant = Instant.ofEpochMilli(triggerEpochMs)
        val targetDateTime = instant.atZone(nowZone)

        val currentSettings = preferencesManager.getCurrentSettings()
        val effectiveRingtone = ringtoneUri?.takeIf { it.isNotBlank() } ?: currentSettings.quickDefaultRingtoneUri
        val effectiveVibration = vibrationEnabled ?: currentSettings.quickDefaultVibrationEnabled
        val effectiveVolume = volume ?: currentSettings.quickDefaultVolume

        val quickAlarm = Alarm(
            hour = targetDateTime.hour,
            minute = targetDateTime.minute,
            label = context.getString(R.string.alarmlist_quick_alarm_label, (durationMs / 60_000L).toInt()),
            ringtoneUri = effectiveRingtone,
            vibrationEnabled = effectiveVibration,
            volume = effectiveVolume,
            isEnabled = true,
            repeatDays = emptySet(),
            snoozeDurationMinutes = 0,
            maxSnoozeCount = 0,
            challengeType = "NONE",
            group = "",
            wakeConfirmEnabled = false,
            kind = Alarm.KIND_QUICK,
            quickTriggerEpochMs = triggerEpochMs,
            quickRelativeElapsedMs = relativeElapsedMs,
            quickBootCount = quickAlarmScheduler?.currentBootCount() ?: -1L,
            nextTriggerTime = triggerEpochMs
        )

        val id = repository.save(quickAlarm)
        val saved = quickAlarm.copy(id = id)

        val qScheduler = quickAlarmScheduler ?: QuickAlarmScheduler(context, repository)
        val outcome = qScheduler.scheduleQuickAlarm(saved)

        return when (outcome) {
            is ScheduleOutcome.Armed -> {
                preferencesManager.saveQuickDeliveryDefaults(
                    effectiveRingtone,
                    effectiveVibration,
                    effectiveVolume
                )
                emitFeedback(context.getString(R.string.alarmlist_quick_alarm_set, formatFeedbackTime(triggerEpochMs)))
                QuickCreationResult.CreatedAndArmed(id, triggerEpochMs)
            }
            is ScheduleOutcome.PermissionBlocked -> {
                emitFeedback("Exact alarm permission required for Quick Alarm")
                QuickCreationResult.PermissionBlocked(id, outcome.reason)
            }
            is ScheduleOutcome.RegistrationFailed -> {
                emitFeedback("Failed to schedule Quick Alarm")
                QuickCreationResult.RegistrationFailed(id, outcome.cause)
            }
            else -> {
                emitFeedback("Failed to schedule Quick Alarm")
                QuickCreationResult.RegistrationFailed(id, null)
            }
        }
    }

    /**
     * Create an alarm from a predefined template.
     * Templates with hour=0 are treated as relative timers (minute field = minutes from now).
     */
    fun createFromTemplate(template: AlarmTemplate) {
        viewModelScope.launch {
            val isRelative = template.hour == 0 && template.minute > 0 && template.repeatDays.isEmpty()
            val templateName = context.getString(template.nameRes)

            // No defaults seeding here: a template states its own snooze,
            // gradual volume and vibration, which is the point of picking one.
            val alarm = if (isRelative) {
                val triggerTime = System.currentTimeMillis() + (template.minute * 60 * 1000L)
                val instant = Instant.ofEpochMilli(triggerTime)
                val localTime = instant.atZone(ZoneId.systemDefault()).toLocalTime()
                Alarm(
                    hour = localTime.hour,
                    minute = localTime.minute,
                    label = templateName,
                    isEnabled = true,
                    repeatDays = emptySet(),
                    gradualVolumeSeconds = template.gradualVolumeSeconds,
                    vibrationEnabled = template.vibrationEnabled,
                    vibrationIntensity = template.vibrationIntensity,
                    snoozeDurationMinutes = template.snoozeDurationMinutes,
                    challengeType = template.challengeType,
                    nextTriggerTime = triggerTime
                )
            } else {
                Alarm(
                    hour = template.hour,
                    minute = template.minute,
                    label = templateName,
                    isEnabled = true,
                    repeatDays = template.repeatDays,
                    gradualVolumeSeconds = template.gradualVolumeSeconds,
                    vibrationEnabled = template.vibrationEnabled,
                    vibrationIntensity = template.vibrationIntensity,
                    snoozeDurationMinutes = template.snoozeDurationMinutes,
                    challengeType = template.challengeType
                )
            }

            val id = repository.save(alarm)
            val saved = alarm.copy(id = id)
            if (isRelative) {
                scheduler.scheduleAt(saved, saved.nextTriggerTime)
            } else {
                scheduler.schedule(saved)
            }
            emitFeedback(
                if (isRelative) {
                    context.resources.getQuantityString(
                        R.plurals.alarmlist_template_starts_in,
                        template.minute,
                        templateName,
                        template.minute
                    )
                } else {
                    context.getString(
                        R.string.alarmlist_template_scheduled_for,
                        templateName,
                        formatTemplateTime(template)
                    )
                }
            )
        }
    }

    /**
     * Skip the next occurrence of a repeating alarm.
     * Cancels the current schedule and reschedules for the occurrence after next.
     */
    fun openOneTimeOverride(alarm: Alarm) {
        val cachedSettings = preferencesManager.getCachedSettings()
        val isActiveSession = if (sessionBridgeAuthority?.isBridgeActive() == true) {
            alarm.id in uiState.value.activeAlarmIds
        } else {
            alarm.id == cachedSettings.activeAlarmId &&
                (cachedSettings.activeAlarmState == "FIRING" || cachedSettings.activeAlarmState == "SNOOZED")
        }

        if (isActiveSession) {
            emitFeedback(activeSessionBlockedMessage())
            return
        }

        if (!alarm.isEligibleForOneTimeOverride(isActiveSession)) {
            emitFeedback(context.getString(R.string.one_time_override_ineligible))
            return
        }

        val currentEx = uiState.value.activeExceptions[alarm.id]
        val zone = ZoneId.systemDefault()
        val baseTrigger = currentEx?.baseTriggerTime ?: alarm.nextTriggerTime
        val targetDate = Instant.ofEpochMilli(alarm.nextTriggerTime).atZone(zone).toLocalDate()

        val initialTime = if (currentEx?.exceptionType == ScheduleException.TYPE_TIME_OVERRIDE && currentEx.overrideTriggerTime > 0L) {
            Instant.ofEpochMilli(currentEx.overrideTriggerTime).atZone(zone).toLocalTime()
        } else {
            LocalTime.of(alarm.hour, alarm.minute)
        }

        val repeatLabel = alarm.repeatLabel(context)

        _overrideTarget.value = OneTimeOverrideTarget(
            alarmId = alarm.id,
            expectedScheduledAt = alarm.nextTriggerTime,
            expectedBaseTriggerTime = baseTrigger,
            expectedGeneration = alarm.generation,
            expectedRevision = currentEx?.revision ?: 1,
            alarmLabel = alarm.label.ifBlank {
                AlarmTimeFormatter.format(alarm.hour, alarm.minute, preferencesManager.getCachedSettings().is24HourFormat)
            },
            baseHour = alarm.hour,
            baseMinute = alarm.minute,
            repeatSummary = repeatLabel,
            targetDate = targetDate,
            selectedHour = initialTime.hour,
            selectedMinute = initialTime.minute,
            activeException = currentEx
        )
    }

    fun updateOverrideSelectedTime(hour: Int, minute: Int) {
        _overrideTarget.update { target ->
            target?.copy(selectedHour = hour, selectedMinute = minute)
        }
    }

    fun closeOneTimeOverride() {
        _overrideTarget.value = null
    }

    fun applyChangeTimeOnce(hour: Int? = null, minute: Int? = null): Job {
        val currentTarget = _overrideTarget.value ?: return Job().apply { complete() }
        val selHour = hour ?: currentTarget.selectedHour
        val selMinute = minute ?: currentTarget.selectedMinute
        val target = currentTarget.copy(selectedHour = selHour, selectedMinute = selMinute)

        if (_isOverrideSubmitting.value) return Job().apply { complete() }
        _isOverrideSubmitting.value = true

        return viewModelScope.launch {
            try {
                val zone = ZoneId.systemDefault()
                val newTime = LocalTime.of(target.selectedHour, target.selectedMinute)
                val newZdt = ZonedDateTime.of(target.targetDate, newTime, zone)
                val newEpochMs = newZdt.toInstant().toEpochMilli()
                val nowMs = nowEpochMsProvider()

                // Reject past local datetime (Cover H)
                if (newEpochMs <= nowMs) {
                    emitFeedback(context.getString(R.string.one_time_override_error_past_time))
                    return@launch
                }

                // Cross-date rollover rejected (Cover I)
                if (newZdt.toLocalDate() != target.targetDate) {
                    emitFeedback(context.getString(R.string.one_time_override_error_cross_date))
                    return@launch
                }

                val currentSettings = preferencesManager.getCurrentSettings()
                val isBlocked = if (sessionBridgeAuthority?.isBridgeActive() == true) {
                    isAlarmActiveInDb(target.alarmId, currentSettings)
                } else {
                    target.alarmId == currentSettings.activeAlarmId &&
                        (currentSettings.activeAlarmState == "FIRING" || currentSettings.activeAlarmState == "SNOOZED")
                }
                if (isBlocked) {
                    emitFeedback(activeSessionBlockedMessage())
                    closeOneTimeOverride()
                    return@launch
                }

                val adapter = effectiveOneTimeOverrideAdapter ?: run {
                    android.util.Log.w("AlarmListViewModel", "OneTimeOverrideAdapter unavailable")
                    emitFeedback(context.getString(R.string.one_time_override_failed))
                    return@launch
                }

                val result = adapter.executeChangeTimeOnce(
                    alarmId = target.alarmId,
                    expectedScheduledAt = target.expectedScheduledAt,
                    newTime = newTime,
                    nowEpochMs = nowMs,
                    expectedBaseTriggerTimeEpochMs = target.expectedBaseTriggerTime
                )

                handleOverrideResult(result, isChangeTime = true, newTime = newTime)
                if (result.outcome == OneTimeOverrideOutcome.SUCCESS_COMMITTED ||
                    result.outcome == OneTimeOverrideOutcome.ALREADY_COMMITTED) {
                    closeOneTimeOverride()
                }
            } finally {
                _isOverrideSubmitting.value = false
            }
        }
    }

    fun applyChangeTimeOnce(alarm: Alarm, newTime: LocalTime): Job {
        return viewModelScope.launch {
            val currentEx = scheduleExceptionRepository?.getExceptionsForAlarm(alarm.id)?.firstOrNull()
                ?: database?.scheduleExceptionDao()?.getExceptionsForAlarm(alarm.id)?.firstOrNull()
                ?: uiState.value.activeExceptions[alarm.id]
            val zone = ZoneId.systemDefault()
            val baseTrigger = currentEx?.baseTriggerTime ?: alarm.nextTriggerTime
            val targetDate = Instant.ofEpochMilli(alarm.nextTriggerTime).atZone(zone).toLocalDate()

            val currentAuth = database?.scheduleAuthorityDao()?.getAuthorityByAlarmId(alarm.id)
            val expectedRev = currentEx?.revision ?: currentAuth?.scheduleRevision ?: alarm.revision.toLong()

            val target = OneTimeOverrideTarget(
                alarmId = alarm.id,
                expectedScheduledAt = alarm.nextTriggerTime,
                expectedBaseTriggerTime = baseTrigger,
                expectedGeneration = alarm.generation,
                expectedRevision = expectedRev.toInt(),
                alarmLabel = alarm.label,
                baseHour = alarm.hour,
                baseMinute = alarm.minute,
                repeatSummary = alarm.repeatLabel(context),
                targetDate = targetDate,
                selectedHour = newTime.hour,
                selectedMinute = newTime.minute,
                activeException = currentEx
            )
            _overrideTarget.value = target
            applyChangeTimeOnce(newTime.hour, newTime.minute).join()
        }
    }

    fun applySkipOnce(target: OneTimeOverrideTarget? = _overrideTarget.value): Job {
        val effectiveTarget = target ?: _overrideTarget.value ?: return Job().apply { complete() }
        if (_isOverrideSubmitting.value) return Job().apply { complete() }
        _isOverrideSubmitting.value = true

        return viewModelScope.launch {
            try {
                val currentSettings = preferencesManager.getCurrentSettings()
                val isBlocked = if (sessionBridgeAuthority?.isBridgeActive() == true) {
                    isAlarmActiveInDb(effectiveTarget.alarmId, currentSettings)
                } else {
                    effectiveTarget.alarmId == currentSettings.activeAlarmId &&
                        (currentSettings.activeAlarmState == "FIRING" || currentSettings.activeAlarmState == "SNOOZED")
                }
                if (isBlocked) {
                    emitFeedback(activeSessionBlockedMessage())
                    closeOneTimeOverride()
                    return@launch
                }

                val adapter = effectiveOneTimeOverrideAdapter ?: run {
                    android.util.Log.w("AlarmListViewModel", "OneTimeOverrideAdapter unavailable")
                    emitFeedback(context.getString(R.string.one_time_override_failed))
                    return@launch
                }

                val nowMs = nowEpochMsProvider()
                val result = adapter.executeSkipOnce(
                    alarmId = effectiveTarget.alarmId,
                    expectedScheduledAt = effectiveTarget.expectedScheduledAt,
                    nowEpochMs = nowMs
                )

                handleOverrideResult(result, isSkip = true)
                if (result.outcome == OneTimeOverrideOutcome.SUCCESS_COMMITTED ||
                    result.outcome == OneTimeOverrideOutcome.ALREADY_COMMITTED) {
                    closeOneTimeOverride()
                }
            } finally {
                _isOverrideSubmitting.value = false
            }
        }
    }

    fun skipNextOccurrence(alarm: Alarm): Job {
        return viewModelScope.launch {
            val currentEx = scheduleExceptionRepository?.getExceptionsForAlarm(alarm.id)?.firstOrNull()
                ?: database?.scheduleExceptionDao()?.getExceptionsForAlarm(alarm.id)?.firstOrNull()
                ?: uiState.value.activeExceptions[alarm.id]
            val zone = ZoneId.systemDefault()
            val baseTrigger = currentEx?.baseTriggerTime ?: alarm.nextTriggerTime
            val targetDate = Instant.ofEpochMilli(alarm.nextTriggerTime).atZone(zone).toLocalDate()

            val currentAuth = database?.scheduleAuthorityDao()?.getAuthorityByAlarmId(alarm.id)
            val expectedRev = currentEx?.revision ?: currentAuth?.scheduleRevision ?: alarm.revision.toLong()

            val target = OneTimeOverrideTarget(
                alarmId = alarm.id,
                expectedScheduledAt = alarm.nextTriggerTime,
                expectedBaseTriggerTime = baseTrigger,
                expectedGeneration = alarm.generation,
                expectedRevision = expectedRev.toInt(),
                alarmLabel = alarm.label,
                baseHour = alarm.hour,
                baseMinute = alarm.minute,
                repeatSummary = alarm.repeatLabel(context),
                targetDate = targetDate,
                selectedHour = alarm.hour,
                selectedMinute = alarm.minute,
                activeException = currentEx
            )
            applySkipOnce(target).join()
        }
    }

    fun cancelOneTimeOverride(target: OneTimeOverrideTarget? = _overrideTarget.value): Job {
        val effectiveTarget = target ?: _overrideTarget.value ?: return Job().apply { complete() }
        if (_isOverrideSubmitting.value) return Job().apply { complete() }
        _isOverrideSubmitting.value = true

        return viewModelScope.launch {
            try {
                val currentSettings = preferencesManager.getCurrentSettings()
                if (sessionBridgeAuthority?.isBridgeActive() == true &&
                    isAlarmActiveInDb(effectiveTarget.alarmId, currentSettings)
                ) {
                    emitFeedback(activeSessionBlockedMessage())
                    closeOneTimeOverride()
                    return@launch
                }
                val adapter = effectiveOneTimeOverrideAdapter ?: run {
                    android.util.Log.w("AlarmListViewModel", "OneTimeOverrideAdapter unavailable")
                    emitFeedback(context.getString(R.string.one_time_override_failed))
                    return@launch
                }

                val nowMs = nowEpochMsProvider()
                val result = adapter.cancelOverride(
                    alarmId = effectiveTarget.alarmId,
                    expectedScheduledAt = effectiveTarget.expectedScheduledAt,
                    nowEpochMs = nowMs,
                    expectedBaseTriggerTimeEpochMs = effectiveTarget.expectedBaseTriggerTime
                )

                handleOverrideResult(result, isCancel = true)
                if (result.outcome == OneTimeOverrideOutcome.SUCCESS_COMMITTED) {
                    closeOneTimeOverride()
                }
            } finally {
                _isOverrideSubmitting.value = false
            }
        }
    }

    fun cancelOverrideForAlarm(alarm: Alarm): Job {
        return viewModelScope.launch {
            val currentEx = scheduleExceptionRepository?.getExceptionsForAlarm(alarm.id)?.firstOrNull()
                ?: database?.scheduleExceptionDao()?.getExceptionsForAlarm(alarm.id)?.firstOrNull()
                ?: uiState.value.activeExceptions[alarm.id]
                ?: return@launch

            val zone = ZoneId.systemDefault()
            val target = OneTimeOverrideTarget(
                alarmId = alarm.id,
                expectedScheduledAt = alarm.nextTriggerTime,
                expectedBaseTriggerTime = currentEx.baseTriggerTime,
                expectedGeneration = alarm.generation,
                expectedRevision = currentEx.revision,
                alarmLabel = alarm.label,
                baseHour = alarm.hour,
                baseMinute = alarm.minute,
                repeatSummary = alarm.repeatLabel(context),
                targetDate = Instant.ofEpochMilli(alarm.nextTriggerTime).atZone(zone).toLocalDate(),
                selectedHour = alarm.hour,
                selectedMinute = alarm.minute,
                activeException = currentEx
            )
            cancelOneTimeOverride(target).join()
        }
    }

    private fun isConfirmedScheduleOutcome(schedOutcome: ScheduleOutcome?, isAlarmEnabled: Boolean): Boolean {
        return when (schedOutcome) {
            is ScheduleOutcome.Armed -> true
            is ScheduleOutcome.NoArm -> {
                val validReasons = if (isAlarmEnabled) {
                    setOf("PAUSED", "NO_NEXT_OCCURRENCE", "ONE_SHOT_CONSUMED", "HOLIDAY_SKIPPED", "NO_FUTURE_OCCURRENCE")
                } else {
                    setOf("DISABLED", "PAUSED", "NO_NEXT_OCCURRENCE", "ONE_SHOT_CONSUMED", "HOLIDAY_SKIPPED", "NO_FUTURE_OCCURRENCE")
                }
                schedOutcome.reason in validReasons
            }
            else -> false
        }
    }

    private suspend fun handleOverrideResult(
        result: OneTimeOverrideResult,
        isChangeTime: Boolean = false,
        newTime: LocalTime? = null,
        isSkip: Boolean = false,
        isCancel: Boolean = false
    ) {
        when (result.outcome) {
            OneTimeOverrideOutcome.SUCCESS_COMMITTED -> {
                val updatedAlarm = result.updatedAlarm ?: return
                if (isConfirmedScheduleOutcome(result.scheduleOutcome, updatedAlarm.isEnabled)) {
                    if (isChangeTime && newTime != null) {
                        val is24h = preferencesManager.getCachedSettings().is24HourFormat
                        val formattedTime = AlarmTimeFormatter.format(updatedAlarm.nextTriggerTime, is24h)
                        emitFeedback(context.getString(R.string.one_time_override_success_time, formattedTime))
                    } else if (isSkip) {
                        val locale = context.resources.configuration.locales[0]
                        val is24h = preferencesManager.getCachedSettings().is24HourFormat
                        val datePattern = context.getString(R.string.alarmlist_date_pattern)
                        val format = context.getString(R.string.alarmlist_next_occurrence_format)
                        val dateFormatted = Instant.ofEpochMilli(updatedAlarm.nextTriggerTime)
                            .atZone(ZoneId.systemDefault())
                            .format(DateTimeFormatter.ofPattern(datePattern, locale))
                        val timeFormatted = AlarmTimeFormatter.format(updatedAlarm.nextTriggerTime, is24h, locale = locale)
                        val skippedDate = format.format(dateFormatted, timeFormatted)
                        emitFeedback(context.getString(R.string.alarmlist_skip_next_feedback, skippedDate))
                    } else if (isCancel) {
                        emitFeedback(context.getString(R.string.one_time_override_success_cancel))
                    }
                } else if (result.scheduleOutcome is ScheduleOutcome.PermissionBlocked) {
                    emitFeedback(context.getString(R.string.feedback_alarm_enabled_permission_blocked))
                } else {
                    android.util.Log.w("AlarmListViewModel", "Registration or schedule outcome unconfirmed (${result.scheduleOutcome}) for alarm ${updatedAlarm.id}; enqueuing recovery")
                    try {
                        com.sysadmindoc.alarmclock.worker.BootRescheduleWorker.enqueue(
                            context = context,
                            sourceAction = "ONE_TIME_OVERRIDE_REGISTRATION_FAILED",
                            forceRecalculate = false
                        )
                    } catch (e: Exception) {
                        android.util.Log.e("AlarmListViewModel", "Failed to enqueue BootRescheduleWorker", e)
                    }
                    emitFeedback(context.getString(R.string.one_time_override_pending_reconcile))
                }

                val eventAction = when {
                    isSkip -> AlarmEvent.ACTION_SKIPPED
                    isChangeTime -> "TIME_OVERRIDE"
                    isCancel -> "OVERRIDE_CANCELLED"
                    else -> "OVERRIDE"
                }
                eventRepository.record(
                    AlarmEvent(
                        alarmId = updatedAlarm.id,
                        alarmLabel = updatedAlarm.label,
                        scheduledTime = result.originalScheduledAt,
                        firedAt = System.currentTimeMillis(),
                        action = eventAction,
                        actionAt = System.currentTimeMillis(),
                        dayOfWeek = Instant.ofEpochMilli(result.originalScheduledAt)
                            .atZone(ZoneId.systemDefault()).dayOfWeek.value
                    )
                )
            }
            OneTimeOverrideOutcome.ALREADY_COMMITTED -> {
                emitFeedback(context.getString(R.string.one_time_override_already_applied))
            }
            OneTimeOverrideOutcome.CONFLICT_REJECTED -> {
                emitFeedback(context.getString(R.string.one_time_override_error_conflict))
            }
            OneTimeOverrideOutcome.STALE_OCCURRENCE -> {
                emitFeedback(context.getString(R.string.one_time_override_stale_target))
                closeOneTimeOverride()
            }
            OneTimeOverrideOutcome.INVALID_TARGET_TIME -> {
                emitFeedback(context.getString(R.string.one_time_override_error_past_time))
            }
            OneTimeOverrideOutcome.ACTIVE_SESSION -> {
                emitFeedback(activeSessionBlockedMessage())
                closeOneTimeOverride()
            }
            OneTimeOverrideOutcome.UNSUPPORTED_SCHEDULE -> {
                emitFeedback(context.getString(R.string.one_time_override_ineligible))
                closeOneTimeOverride()
            }
            OneTimeOverrideOutcome.RECONCILE_FAILED -> {
                emitFeedback(context.getString(R.string.one_time_override_failed))
            }
        }
    }

    private fun emitFeedback(message: String) {
        _feedback.tryEmit(message)
    }

    private fun formatFeedbackTime(triggerTime: Long): String = AlarmTimeFormatter.format(
        triggerTime,
        preferencesManager.getCachedSettings().is24HourFormat
    )

    private fun formatTemplateTime(template: AlarmTemplate): String {
        return Instant.ofEpochMilli(
            System.currentTimeMillis()
        ).atZone(ZoneId.systemDefault()).withHour(template.hour).withMinute(template.minute)
            .withSecond(0)
            .withNano(0)
            .format(
                AlarmTimeFormatter.formatter(
                    preferencesManager.getCachedSettings().is24HourFormat
                )
            )
    }
}
