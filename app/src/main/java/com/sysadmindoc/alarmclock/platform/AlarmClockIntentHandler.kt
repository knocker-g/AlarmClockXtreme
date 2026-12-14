package com.sysadmindoc.alarmclock.platform

import android.content.Context
import android.content.Intent
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.data.repository.AlarmRepository
import com.sysadmindoc.alarmclock.domain.AlarmScheduler
import com.sysadmindoc.alarmclock.domain.NextAlarmCalculator
import com.sysadmindoc.alarmclock.service.AlarmFireDismissContract
import com.sysadmindoc.alarmclock.service.AlarmService
import com.sysadmindoc.alarmclock.ui.timer.TimerAlarmScheduler
import com.sysadmindoc.alarmclock.ui.timer.TimerNotifications
import com.sysadmindoc.alarmclock.ui.timer.TimerStore
import dagger.hilt.android.qualifiers.ApplicationContext
import java.time.Instant
import java.time.ZoneId
import javax.inject.Inject
import javax.inject.Singleton

sealed interface AlarmClockHandleResult {
    data class Handled(
        val route: String? = null,
        /**
         * An alarm was created with no screen shown, because the caller
         * asked for EXTRA_SKIP_UI. The caller only needs SET_ALARM, a
         * normal permission, so the proxy activity says so instead of
         * leaving a new enabled alarm to be discovered later.
         */
        val createdSilently: Boolean = false,
        /** The row the caller created, so the notice can point at it. */
        val createdAlarmId: Long? = null
    ) : AlarmClockHandleResult
    data object Invalid : AlarmClockHandleResult
    data object Duplicate : AlarmClockHandleResult
    data object Unsupported : AlarmClockHandleResult
    data class CancelFailed(val alarmId: Long) : AlarmClockHandleResult
}

@Singleton
class AlarmClockIntentHandler @Inject constructor(
    @ApplicationContext private val context: Context,
    private val repository: AlarmRepository,
    private val scheduler: AlarmScheduler,
    private val calculator: NextAlarmCalculator,
    private val timerStore: TimerStore,
    private val deliveryGuard: AlarmClockIntentDeliveryGuard
) {

    @androidx.annotation.VisibleForTesting
    internal var testCanonicalBridgeProvider: (() -> com.sysadmindoc.alarmclock.domain.session.AlarmSessionRuntimeBridge?)? = null

    @androidx.annotation.VisibleForTesting
    internal var testCanonicalBridgeResolutionOverride: (() -> com.sysadmindoc.alarmclock.domain.session.CanonicalBridgeResolution)? = null

    @androidx.annotation.VisibleForTesting
    internal var testClockAndBootProvider: (() -> Triple<Long, Long, Long>)? = null

    private fun resolveCanonicalClockAndBoot(): Triple<Long, Long, Long> {
        testClockAndBootProvider?.let { return it() }
        val nowWall = System.currentTimeMillis()
        val elapsed = android.os.SystemClock.elapsedRealtime()
        val bootCount = try {
            android.provider.Settings.Global.getLong(
                context.contentResolver,
                android.provider.Settings.Global.BOOT_COUNT,
                0L
            )
        } catch (_: Throwable) {
            0L
        }
        return Triple(nowWall, elapsed, bootCount)
    }

    private suspend fun electCanonicalForeground(
        activeBridge: com.sysadmindoc.alarmclock.domain.session.AlarmSessionRuntimeBridge
    ): com.sysadmindoc.alarmclock.domain.session.LifoForegroundElectionResult {
        val (nowWallMs, elapsedMs, bootCount) = resolveCanonicalClockAndBoot()
        return activeBridge.electForegroundOwner(
            nowWallClockMs = nowWallMs,
            elapsedRealtimeMs = elapsedMs,
            bootCount = bootCount
        )
    }

    suspend fun handle(intent: Intent?): AlarmClockHandleResult {
        val command = when (val parsed = AlarmClockIntentParser.parse(intent)) {
            is AlarmClockParseResult.Valid -> parsed.command
            AlarmClockParseResult.Invalid -> return AlarmClockHandleResult.Invalid
            AlarmClockParseResult.Unsupported -> return AlarmClockHandleResult.Unsupported
        }
        if (!deliveryGuard.claim(command.fingerprint)) return AlarmClockHandleResult.Duplicate

        return when (command) {
            is AlarmClockCommand.OpenAlarmEditor ->
                AlarmClockHandleResult.Handled(ROUTE_NEW_ALARM)
            is AlarmClockCommand.SetAlarm -> setAlarm(command)
            is AlarmClockCommand.DismissAlarm -> dismissAlarm(command.search)
            is AlarmClockCommand.SnoozeAlarm -> snoozeAlarm(command.durationMinutes)
            is AlarmClockCommand.OpenTimer -> AlarmClockHandleResult.Handled(ROUTE_TIMER)
            is AlarmClockCommand.SetTimer -> setTimer(command)
        }
    }

    private suspend fun setAlarm(command: AlarmClockCommand.SetAlarm): AlarmClockHandleResult {
        val draft = Alarm(
            hour = command.hour,
            minute = command.minute,
            label = command.label,
            repeatDays = command.repeatDays,
            ringtoneUri = command.ringtoneUri,
            vibrationEnabled = command.vibrate,
            isEnabled = true
        ).sanitized()
        val existing = repository.getEnabled().firstOrNull { alarm ->
            !alarm.isQuickAlarm &&
                alarm.hour == draft.hour &&
                alarm.minute == draft.minute &&
                alarm.label == draft.label &&
                alarm.repeatDays == draft.repeatDays &&
                alarm.ringtoneUri == draft.ringtoneUri &&
                alarm.vibrationEnabled == draft.vibrationEnabled
        }
        val saved = if (existing != null) {
            existing
        } else {
            val id = repository.save(draft)
            val withId = draft.copy(id = id)
            val trigger = calculator.calculate(withId)
            repository.updateNextTrigger(id, trigger)
            val scheduled = withId.copy(nextTriggerTime = trigger)
            val outcome = scheduler.schedule(scheduled)
            if (outcome is com.sysadmindoc.alarmclock.domain.ScheduleOutcome.RegistrationFailed) {
                android.util.Log.w("AlarmClockIntentHandler", "SET_ALARM saved alarm $id in DB, but OS registration failed; pending background recovery")
            }
            scheduled
        }
        return AlarmClockHandleResult.Handled(
            route = if (command.skipUi) null else "acx://navigate/alarm_edit/${saved.id}",
            // Only a new alarm is worth announcing; matching an existing
            // one changes nothing the user can see.
            createdSilently = command.skipUi && existing == null,
            createdAlarmId = saved.id
        )
    }

    private fun setTimer(command: AlarmClockCommand.SetTimer): AlarmClockHandleResult {
        val label = command.label.ifBlank { timerLabel(command.lengthSeconds) }
        val result = timerStore.startOrReuse(command.lengthSeconds.toLong(), label)
        when (result.status) {
            com.sysadmindoc.alarmclock.ui.timer.TimerStartStatus.CREATED -> {
                val outcome = TimerAlarmScheduler.schedule(context, result.record.id, result.record.endElapsedRealtime)
                if (outcome is com.sysadmindoc.alarmclock.ui.timer.TimerScheduleOutcome.RegistrationFailed) {
                    android.util.Log.w("AlarmClockIntentHandler", "SET_TIMER created timer ${result.record.id}, but OS registration failed ($outcome)")
                }
                TimerNotifications.postRunning(context, result.record)
            }
            com.sysadmindoc.alarmclock.ui.timer.TimerStartStatus.REUSED -> {
                android.util.Log.i("AlarmClockIntentHandler", "SET_TIMER reused existing running timer ${result.record.id}")
            }
            com.sysadmindoc.alarmclock.ui.timer.TimerStartStatus.COMMIT_FAILED -> {
                android.util.Log.e("AlarmClockIntentHandler", "SET_TIMER failed to durably commit new timer")
            }
        }
        return AlarmClockHandleResult.Handled(if (command.skipUi) null else ROUTE_TIMER)
    }

    private suspend fun snoozeAlarm(durationMinutes: Int?): AlarmClockHandleResult {
        when (
            val resolution = com.sysadmindoc.alarmclock.domain.session.resolveCanonicalBridge(
                context = context,
                testBridgeProvider = testCanonicalBridgeProvider,
                testResolutionOverride = testCanonicalBridgeResolutionOverride
            )
        ) {
            is com.sysadmindoc.alarmclock.domain.session.CanonicalBridgeResolution.DependencyFailure -> {
                android.util.Log.w("AlarmClockIntentHandler", "Canonical bridge dependency failure during SNOOZE_ALARM: ${resolution.reason}")
                return AlarmClockHandleResult.Handled()
            }

            is com.sysadmindoc.alarmclock.domain.session.CanonicalBridgeResolution.Active -> {
                val election = electCanonicalForeground(resolution.bridge)
                val fgOwner = (election as? com.sysadmindoc.alarmclock.domain.session.LifoForegroundElectionResult.ForegroundOwner)
                    ?.takeIf { it.isRingingEligible }
                    ?: return AlarmClockHandleResult.Handled()
                val fgSession = fgOwner.session
                context.startService(
                    AlarmFireDismissContract.snoozeServiceIntent(
                        context = context,
                        alarmId = fgSession.alarmId,
                        scheduledAt = fgSession.canonicalBaseTriggerMs,
                        fireId = fgSession.fireId,
                        customMinutes = durationMinutes,
                        canonicalEnvelope = AlarmFireDismissContract.CanonicalEnvelope.fromSession(
                            fgSession,
                            fgOwner.ownerLease
                        )
                    )
                )
                return AlarmClockHandleResult.Handled()
            }

            is com.sysadmindoc.alarmclock.domain.session.CanonicalBridgeResolution.Inactive -> Unit
        }
        val active = AlarmService.activeAlarm.get() ?: return AlarmClockHandleResult.Handled()
        context.startService(
            AlarmFireDismissContract.snoozeServiceIntent(
                context = context,
                alarmId = active.alarmId,
                scheduledAt = active.scheduledAt,
                fireId = active.fireId,
                customMinutes = durationMinutes
            )
        )
        return AlarmClockHandleResult.Handled()
    }

    private suspend fun dismissAlarm(search: AlarmSearch): AlarmClockHandleResult {
        when (
            val resolution = com.sysadmindoc.alarmclock.domain.session.resolveCanonicalBridge(
                context = context,
                testBridgeProvider = testCanonicalBridgeProvider,
                testResolutionOverride = testCanonicalBridgeResolutionOverride
            )
        ) {
            is com.sysadmindoc.alarmclock.domain.session.CanonicalBridgeResolution.DependencyFailure -> {
                android.util.Log.w("AlarmClockIntentHandler", "Canonical bridge dependency failure during DISMISS_ALARM: ${resolution.reason}")
                return AlarmClockHandleResult.Handled()
            }

            is com.sysadmindoc.alarmclock.domain.session.CanonicalBridgeResolution.Active -> {
                val election = electCanonicalForeground(resolution.bridge)
                if (election is com.sysadmindoc.alarmclock.domain.session.LifoForegroundElectionResult.BlockedByUnknownOrQuarantine) {
                    android.util.Log.w("AlarmClockIntentHandler", "Canonical bridge blocked during DISMISS_ALARM: ${election.reason}")
                    return AlarmClockHandleResult.Handled()
                }
                val fgOwner = (election as? com.sysadmindoc.alarmclock.domain.session.LifoForegroundElectionResult.ForegroundOwner)
                    ?.takeIf { it.isRingingEligible }
                val fgSession = fgOwner?.session
                val targets = resolveDismissTargets(search, fgSession?.alarmId)
                if (targets.ringingTarget != null && fgSession != null) {
                    context.startService(
                        AlarmFireDismissContract.dismissServiceIntent(
                            context = context,
                            alarmId = fgSession.alarmId,
                            scheduledAt = fgSession.canonicalBaseTriggerMs,
                            fireId = fgSession.fireId,
                            canonicalEnvelope = AlarmFireDismissContract.CanonicalEnvelope.fromSession(
                                fgSession,
                                fgOwner.ownerLease
                            )
                        )
                    )
                }
                if (targets.needsSelectionUi) {
                    return AlarmClockHandleResult.Handled(ROUTE_ALARMS)
                }
                var firstFailedAlarmId: Long? = null
                targets.alarms
                    .filterNot { it.id == targets.ringingTarget }
                    .forEach { alarm ->
                        val hasActiveSession = resolution.bridge.getActiveSessionsForAlarm(alarm.id).isNotEmpty()
                        if (hasActiveSession) {
                            android.util.Log.w("AlarmClockIntentHandler", "DISMISS_ALARM skipped alarm ${alarm.id}: active canonical session")
                            if (firstFailedAlarmId == null) {
                                firstFailedAlarmId = alarm.id
                            }
                        } else if (!dismissScheduledAlarm(alarm) && firstFailedAlarmId == null) {
                            firstFailedAlarmId = alarm.id
                        }
                    }
                if (firstFailedAlarmId != null) {
                    return AlarmClockHandleResult.CancelFailed(firstFailedAlarmId!!)
                }
                return AlarmClockHandleResult.Handled()
            }

            is com.sysadmindoc.alarmclock.domain.session.CanonicalBridgeResolution.Inactive -> Unit
        }

        val active = AlarmService.activeAlarm.get()
        val resolution = resolveDismissTargets(search, active?.alarmId)

        // Whatever is ringing gets silenced whether or not the rest of the
        // request needs confirming. The person is standing over a ringing
        // phone: there is nothing hidden about stopping it, and making them
        // confirm through the alarm list first would be worse than useless.
        if (resolution.ringingTarget != null && active != null) {
            context.startService(
                AlarmFireDismissContract.dismissServiceIntent(
                    context = context,
                    alarmId = active.alarmId,
                    scheduledAt = active.scheduledAt,
                    fireId = active.fireId
                )
            )
        }
        if (resolution.needsSelectionUi) {
            return AlarmClockHandleResult.Handled(ROUTE_ALARMS)
        }
        var firstFailedAlarmId: Long? = null
        resolution.alarms
            .filterNot { it.id == resolution.ringingTarget }
            .forEach { alarm ->
                if (!dismissScheduledAlarm(alarm) && firstFailedAlarmId == null) {
                    firstFailedAlarmId = alarm.id
                }
            }
        if (firstFailedAlarmId != null) {
            return AlarmClockHandleResult.CancelFailed(firstFailedAlarmId!!)
        }
        return AlarmClockHandleResult.Handled()
    }

    private suspend fun resolveDismissTargets(
        search: AlarmSearch,
        activeAlarmId: Long?
    ): DismissResolution {
        val enabled = repository.getEnabled()
        val activeAlarm = activeAlarmId?.let { id -> repository.getById(id) }
        val candidates = (enabled + listOfNotNull(activeAlarm)).distinctBy(Alarm::id)
        val matches = when (search) {
            is AlarmSearch.ById -> listOfNotNull(repository.getById(search.id))
            AlarmSearch.Active -> activeAlarm?.let(::listOf) ?: enabled
            AlarmSearch.Next -> activeAlarm?.let(::listOf)
                ?: listOfNotNull(repository.getNextAlarm())
            AlarmSearch.All -> candidates
            is AlarmSearch.Label -> candidates.filter { alarm ->
                alarm.label.contains(search.query, ignoreCase = true)
            }
            is AlarmSearch.Time -> candidates.filter { alarm ->
                (search.hour == null || alarm.hour == search.hour) &&
                    (search.minute == null || alarm.minute == search.minute)
            }
        }
        // A dismiss that names an id, or asks for everything, arrives from any
        // app holding SET_ALARM, which is a normal permission. Turning off an
        // alarm that is not currently ringing is not something a caller should
        // be able to do unseen, so those two go through the alarm list and let
        // the person decide. A single unambiguous match by time or label stays
        // immediate, as it always was.
        //
        // The ringing alarm is reported separately and is always dismissed:
        // gating that behind a confirmation would leave the phone ringing
        // while a screen asks permission to stop it.
        val ringingTarget = activeAlarmId?.takeIf { id -> matches.any { it.id == id } }
        val onlyTargetsRingingAlarm = ringingTarget != null && matches.size == 1
        val needsConfirmation = !onlyTargetsRingingAlarm &&
            (search is AlarmSearch.ById || search is AlarmSearch.All)
        val needsSelection = needsConfirmation ||
            (search !is AlarmSearch.All && matches.size > 1)
        return DismissResolution(
            alarms = if (needsSelection) emptyList() else matches,
            needsSelectionUi = needsSelection,
            ringingTarget = ringingTarget
        )
    }

    private suspend fun dismissScheduledAlarm(alarm: Alarm): Boolean {
        if (!scheduler.cancelSuspending(alarm.id)) {
            android.util.Log.w("AlarmClockIntentHandler", "DISMISS_ALARM cancelSuspending failed for alarm ${alarm.id}")
            return false
        }
        if (!alarm.isRecurringSchedule) {
            return try {
                repository.setEnabled(alarm.id, enabled = false, nextTrigger = 0L)
                true
            } catch (_: com.sysadmindoc.alarmclock.data.repository.ActiveSessionMutationBlockedException) {
                android.util.Log.w("AlarmClockIntentHandler", "DISMISS_ALARM blocked for alarm ${alarm.id}: active canonical session")
                val latest = repository.getById(alarm.id)
                if (latest != null && latest.isEnabled && latest.nextTriggerTime > System.currentTimeMillis()) {
                    scheduler.schedule(latest)
                }
                false
            }
        }
        val notBefore = System.currentTimeMillis() + 60_000L
        val outcome = scheduler.schedule(alarm, notBeforeMillis = notBefore)
        if (outcome is com.sysadmindoc.alarmclock.domain.ScheduleOutcome.RegistrationFailed) {
            android.util.Log.w("AlarmClockIntentHandler", "DISMISS_ALARM scheduled next occurrence for alarm ${alarm.id}, but OS registration failed; pending background recovery")
        }
        return true
    }

    private fun timerLabel(totalSeconds: Int): String = buildString {
        val hours = totalSeconds / 3_600
        val minutes = totalSeconds % 3_600 / 60
        val seconds = totalSeconds % 60
        if (hours > 0) append("${hours}h ")
        if (minutes > 0) append("${minutes}m ")
        if (seconds > 0) append("${seconds}s")
    }.trim()

    private data class DismissResolution(
        val alarms: List<Alarm>,
        val needsSelectionUi: Boolean,
        /** The id of the alarm ringing right now, when the request names it. */
        val ringingTarget: Long? = null
    )

    companion object {
        const val ROUTE_ALARMS = "acx://navigate/alarm_list"
        const val ROUTE_NEW_ALARM = "acx://navigate/alarm_edit/0"
        const val ROUTE_TIMER = "acx://navigate/timer"
    }
}
