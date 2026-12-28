package com.sysadmindoc.alarmclock.domain

import android.app.AlarmManager
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import android.util.Log
import com.sysadmindoc.alarmclock.data.backup.RestoreJournalCoordinator
import com.sysadmindoc.alarmclock.data.local.AlarmDatabase
import com.sysadmindoc.alarmclock.data.local.DurableOperationIntentDao
import com.sysadmindoc.alarmclock.data.local.LocalEvidenceReadResult
import com.sysadmindoc.alarmclock.data.local.LocalIncarnationEvidenceReader
import com.sysadmindoc.alarmclock.data.local.ScheduleAuthorityDao
import com.sysadmindoc.alarmclock.data.local.entity.AlarmEvent
import com.sysadmindoc.alarmclock.data.local.entity.ScheduleAuthority
import com.sysadmindoc.alarmclock.data.local.entity.ScheduleAuthorityMeta
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.data.preferences.AppSettings
import com.sysadmindoc.alarmclock.data.preferences.PreferencesManager
import com.sysadmindoc.alarmclock.data.preferences.isPaused
import com.sysadmindoc.alarmclock.data.repository.AlarmRepository
import com.sysadmindoc.alarmclock.data.repository.HolidayRepository
import com.sysadmindoc.alarmclock.directboot.DirectBootAlarmCache
import com.sysadmindoc.alarmclock.directboot.DirectBootAlarmService
import com.sysadmindoc.alarmclock.directboot.DirectBootUnlockReceiver
import com.sysadmindoc.alarmclock.directboot.QueueStorageState
import com.sysadmindoc.alarmclock.domain.evaluator.HolidayPolicy
import com.sysadmindoc.alarmclock.domain.evaluator.MAX_HOLIDAY_EVALUATION_WINDOW_DAYS
import com.sysadmindoc.alarmclock.domain.evaluator.OccurrenceDecision
import com.sysadmindoc.alarmclock.domain.evaluator.ScheduleOccurrenceEvaluator
import com.sysadmindoc.alarmclock.domain.evaluator.asLocalHolidayClassifier
import com.sysadmindoc.alarmclock.service.AlarmService
import com.sysadmindoc.alarmclock.worker.WakeConfirmOccurrenceStore
import dagger.hilt.android.qualifiers.ApplicationContext
import java.time.Instant
import java.time.ZoneId
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException

enum class AlarmCohortClassification {
    OWNER_READY,
    ACTIVE_SESSION_OWNED,
    EXPLICITLY_DISABLED,
    QUARANTINED,
    UNKNOWN
}

/** Why an enabled alarm needs the user before the Owner route may take over. */
enum class CutoverAlarmIssue(val repairableInAlarmEdit: Boolean) {
    /** A smart alarm window is still stored; it can be cleared in the alarm editor. */
    SMART_TIMING(true),

    /** The alarm is older than the ledger and nothing durable proves its origin; only the user can adopt it. */
    NO_AUTHORITY_EVIDENCE(false)
}

/** [schedulable]: false when the Owner could not arm this alarm at all, true when only the listed feature is unsupported. */
data class CutoverAlarmFinding(val issues: Set<CutoverAlarmIssue>, val schedulable: Boolean)

/** What an enabled alarm still needs before the Owner route could take it over. */
enum class AlarmReviewNeed {
    /** Older than the ledger: the user looks at it and decides to keep it. */
    CONFIRM,

    /** Uses a setting that is not supported; it is cleared in the alarm editor first. */
    EDIT,

    /** Known, but its registration has not been completed. */
    RETRY,

    /** Ringing, snoozed or in the middle of another operation. */
    WAIT,

    /** The stored state contradicts itself and must not be repaired by guessing. */
    RECREATE
}

/** An alarm as it was read for the user; a confirmation is valid only for exactly this content. */
data class AlarmReview(
    val alarm: com.sysadmindoc.alarmclock.data.model.Alarm,
    val exceptions: List<com.sysadmindoc.alarmclock.data.local.entity.ScheduleException>,
    val restoreEpoch: Long,
    val need: AlarmReviewNeed
)

/** What is known about one alarm and its reservation at the moment of the check. */
enum class CutoverAlarmState(internal val blocker: String?) {
    /** The ledger, the alarm and the evidence of the reservation agree on one future time. */
    RESERVED(null),

    /** Paused, or no day is left to ring on; the ledger says so as well. */
    NO_RESERVATION_NEEDED(null),
    DISABLED(null),

    /** A Quick alarm; it has its own scheduler on both routes. */
    INDEPENDENT(null),
    UNCONFIRMED(ScheduleAuthorityPreflightAssessor.BLOCKER_UNEXPOSED_AUTHORITY),
    RESTORE_PENDING(ScheduleAuthorityPreflightAssessor.BLOCKER_RESTORE_UNRESOLVED),
    RECONCILING(ScheduleAuthorityPreflightAssessor.BLOCKER_PENDING_RECONCILIATION),
    QUARANTINED(ScheduleAuthorityPreflightAssessor.BLOCKER_UNEXPOSED_AUTHORITY),

    /** Another instance, definition or lifecycle than the alarm has now, for example after the id was used again. */
    LEDGER_MISMATCH(ScheduleAuthorityPreflightAssessor.BLOCKER_UNEXPOSED_AUTHORITY),
    UNSUPPORTED_SETTING(ScheduleAuthorityPreflightAssessor.BLOCKER_UNSUPPORTED_SCHEDULING_POLICY),
    PERMISSION_MISSING(ScheduleAuthorityPreflightAssessor.BLOCKER_PERMISSION_MISSING),
    ACTIVE_SESSION(ScheduleAuthorityPreflightAssessor.BLOCKER_ACTIVE_SESSION_PROTECTED),
    SNOOZED(ScheduleAuthorityPreflightAssessor.BLOCKER_ACTIVE_SESSION_PROTECTED),
    OPERATION_PENDING(ScheduleAuthorityPreflightAssessor.BLOCKER_UNRESOLVED_DURABLE_INTENT),

    /** Rings too soon to change the route before it. */
    DUE_SOON(ScheduleAuthorityPreflightAssessor.BLOCKER_RESERVATION_TOO_CLOSE),
    REGISTRATION_FAILED(ScheduleAuthorityPreflightAssessor.BLOCKER_OS_REGISTRATION_UNPROVEN),
    UNKNOWN(ScheduleAuthorityPreflightAssessor.BLOCKER_UNEXPOSED_AUTHORITY)
}

/** What the app cannot prove about itself. It is part of every report and has to be shown from outside before a cutover. */
enum class CutoverExternalEvidence {
    /** Android has no way to list the reservations of an app: `dumpsys alarm` shows exactly one for each time. */
    ONE_OS_RESERVATION_PER_ALARM,
    BACKUP_SAVED,
    ROLLBACK_BUILD_VERIFIED,
    APPROVAL_OF_A_PERSON
}

/** Everything a report was derived from. A report counts only while this is unchanged. */
internal data class CutoverSnapshot(
    val alarms: List<Alarm>,
    val authorities: List<ScheduleAuthority>,
    val meta: ScheduleAuthorityMeta?,
    val pendingOperations: Set<Long>,
    val issuedOccurrences: Set<Long>,
    val settings: AppSettings,
    val unreserved: ReservationAlertState
)

/**
 * [cutoverReady] says that everything the app can prove about this phone was in order at [assessedAt]. It neither
 * changes the route nor replaces [externalEvidence].
 */
data class CutoverReadinessReport internal constructor(
    val totalAlarmCount: Int,
    val enabledAlarmCount: Int,
    val ownerReadyCount: Int,
    val activeSessionCount: Int,
    val quarantinedCount: Int,
    val unknownCount: Int,
    val legacyBypassesReachable: Boolean,
    val cutoverReady: Boolean,
    val blockerReasons: List<String>,
    val classifications: Map<Long, AlarmCohortClassification>,
    val findings: Map<Long, CutoverAlarmFinding> = emptyMap(),
    /** Empty means that every enabled alarm is in order. It never means that the route may be switched. */
    val reviews: List<AlarmReview> = emptyList(),
    val states: Map<Long, CutoverAlarmState> = emptyMap(),
    val assessedAt: Long = 0L,
    /** False when something could not be read; then nothing else in the report means anything. */
    val evidenceReadable: Boolean = true,
    val externalEvidence: Set<CutoverExternalEvidence> = CutoverExternalEvidence.entries.toSet(),
    internal val snapshot: CutoverSnapshot? = null
)

/**
 * Read-only cutover readiness assessor for the current Alarm cohort.
 * Does NOT change OS alarms, Authority states, or production routing.
 */
@Singleton
class ScheduleAuthorityPreflightAssessor @Inject constructor(
    private val alarmRepository: AlarmRepository,
    private val authorityDao: ScheduleAuthorityDao,
    private val durableIntentDao: DurableOperationIntentDao,
    private val localReader: LocalIncarnationEvidenceReader,
    private val preferencesManager: PreferencesManager,
    private val exceptionDao: com.sysadmindoc.alarmclock.data.local.ScheduleExceptionDao,
    private val scheduleAuthorityOwnerProvider: javax.inject.Provider<ScheduleAuthorityOwner>? = null,
    @ApplicationContext private val context: Context,
    private val database: AlarmDatabase,
    private val holidayRepository: HolidayRepository
) {

    companion object {
        private const val TAG = "ScheduleAuthorityPreflightAssessor"

        private val SAVED_TOKEN = Regex("auth_(\\d+)_gen_(\\d+)_[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")

        /** The full form that saving, restoring and the user's confirmation write; a matching prefix alone proves nothing. */
        internal fun isSavedWithAlarm(token: String, alarm: com.sysadmindoc.alarmclock.data.model.Alarm): Boolean {
            val (id, generation) = SAVED_TOKEN.matchEntire(token)?.destructured ?: return false
            return id.toLongOrNull() == alarm.id && (generation.toIntOrNull() ?: 0) in 1..alarm.generation
        }

        const val BLOCKER_LEGACY_WRITER_REACHABLE = "LEGACY_WRITER_REACHABLE"
        const val BLOCKER_OS_REGISTRATION_UNPROVEN = "OS_REGISTRATION_UNPROVEN"
        const val BLOCKER_PENDING_RECONCILIATION = "PENDING_RECONCILING"
        const val BLOCKER_DIRECT_BOOT_ORDER_UNSAFE = "DIRECT_BOOT_ORDER_UNSAFE"
        const val BLOCKER_DUPLICATE_NOT_OS_PROOF = "DUPLICATE_NOT_OS_PROOF"
        const val BLOCKER_ACTIVE_SESSION_PROTECTED = "ACTIVE_SESSION_PROTECTED"
        const val BLOCKER_UNRESOLVED_DURABLE_INTENT = "UNRESOLVED_DURABLE_INTENT"
        const val BLOCKER_UNSUPPORTED_SCHEDULING_POLICY = "UNSUPPORTED_SCHEDULING_POLICY"
        const val BLOCKER_UNEXPOSED_AUTHORITY = "UNEXPOSED_AUTHORITY"
        const val BLOCKER_RESTORE_UNRESOLVED = "RESTORE_UNRESOLVED"
        const val BLOCKER_PERMISSION_MISSING = "PERMISSION_MISSING"
        const val BLOCKER_RESERVATION_TOO_CLOSE = "RESERVATION_TOO_CLOSE"
        const val BLOCKER_ZONE_CHANGE_PENDING = "ZONE_CHANGE_PENDING"
        const val BLOCKER_CHANGED_DURING_CHECK = "CHANGED_DURING_CHECK"
        const val BLOCKER_EVIDENCE_UNREADABLE = "EVIDENCE_UNREADABLE"
        const val BLOCKER_NO_ALARMS = "NO_ALARMS"

        /** No reservation may be closer than this. Longer than [OwnerRouteAdmission.READY_VALID_MILLIS]. */
        const val MIN_LEAD_MILLIS = 20 * 60_000L
        private const val MAX_SNOOZE_MILLIS = 180 * 60_000L
        private const val DIRECT_BOOT_V1 = "INITIALIZED"
    }

    /** A failed read is a report as well: it is never taken for a phone without open questions. */
    suspend fun assessCutoverReadiness(): CutoverReadinessReport = try {
        assess()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.e(TAG, "Cutover readiness could not be read", e)
        CutoverReadinessReport(
            totalAlarmCount = 0, enabledAlarmCount = 0, ownerReadyCount = 0, activeSessionCount = 0, quarantinedCount = 0,
            unknownCount = 0, legacyBypassesReachable = true, cutoverReady = false,
            blockerReasons = listOf(BLOCKER_EVIDENCE_UNREADABLE), classifications = emptyMap(),
            assessedAt = System.currentTimeMillis(), evidenceReadable = false
        )
    }

    /** True while nothing that [report] was derived from has changed. */
    suspend fun isCurrent(report: CutoverReadinessReport): Boolean = try {
        report.snapshot != null && report.snapshot == readSnapshot()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.e(TAG, "Cutover readiness could not be read again", e)
        false
    }

    private suspend fun readSnapshot(): CutoverSnapshot {
        val alarms = alarmRepository.getAll()
        val settings = preferencesManager.getCurrentSettings()
        // DataStore answers a failed read with the default settings, which know no session and no pause.
        check(!preferencesManager.hasSettingsReadError) { "Settings could not be read" }
        return CutoverSnapshot(
            alarms = alarms,
            authorities = authorityDao.getAllAuthorities(),
            meta = authorityDao.getMetaById(1),
            pendingOperations = alarms.map { it.id }.filter { durableIntentDao.getUnresolvedIntentsByAlarmId(it).isNotEmpty() }.toSet(),
            issuedOccurrences = database.issuedOccurrenceDao().getAlarmIdsWithActiveOccurrences().toSet(),
            settings = settings,
            unreserved = ReservationAlerts.load(context)
        )
    }

    private suspend fun assess(): CutoverReadinessReport {
        val now = System.currentTimeMillis()
        val snapshot = readSnapshot()
        val allAlarms = snapshot.alarms
        val classifications = mutableMapOf<Long, AlarmCohortClassification>()
        val blockerReasons = mutableSetOf<String>()
        val findings = mutableMapOf<Long, CutoverAlarmFinding>()

        var enabledCount = 0
        var ownerReadyCount = 0
        var activeSessionCount = 0
        var quarantinedCount = 0
        var unknownCount = 0

        val meta = snapshot.meta
        val verifiedRestoreEpoch = meta?.restoreEpoch

        val localRead = localReader.readLocalEvidence()
        val currentLocalId = if (localRead is LocalEvidenceReadResult.Success) localRead.localId else null

        val currentSettings = snapshot.settings
        val persistedActiveId = currentSettings.activeAlarmId
        val persistedState = currentSettings.activeAlarmState
        val memoryActiveSnapshot = AlarmService.activeAlarm.get()

        for (alarm in allAlarms) {
            if (!alarm.isEnabled) {
                classifications[alarm.id] = AlarmCohortClassification.EXPLICITLY_DISABLED
                continue
            }

            enabledCount++
            // Quick alarms have their own scheduler on both routes and never enter the ledger.
            if (alarm.isQuickAlarm) continue

            val authority = authorityDao.getAuthorityByAlarmId(alarm.id)
            // A row saved together with its alarm proves the alarm by itself; only later rows rely on the marker.
            val createdWithAlarm = authority != null && verifiedRestoreEpoch != null && verifiedRestoreEpoch > 0L &&
                authority.restoreEpoch == verifiedRestoreEpoch && isSavedWithAlarm(authority.instanceToken, alarm)
            val issues = buildSet {
                if (alarm.smartAlarmEnabled) add(CutoverAlarmIssue.SMART_TIMING)
                if (authority == null && currentLocalId.isNullOrBlank()) add(CutoverAlarmIssue.NO_AUTHORITY_EVIDENCE)
            }
            if (issues.isNotEmpty()) findings[alarm.id] = CutoverAlarmFinding(issues, schedulable = authority != null)

            // Check active session
            val isFiring = (persistedActiveId == alarm.id && persistedState == "FIRING") ||
                           (memoryActiveSnapshot != null && memoryActiveSnapshot.alarmId == alarm.id && memoryActiveSnapshot.state == "FIRING")
            val isSnoozed = (persistedActiveId == alarm.id && persistedState == "SNOOZED") ||
                            (memoryActiveSnapshot != null && memoryActiveSnapshot.alarmId == alarm.id && memoryActiveSnapshot.state == "SNOOZED")

            if (isFiring || isSnoozed) {
                classifications[alarm.id] = AlarmCohortClassification.ACTIVE_SESSION_OWNED
                activeSessionCount++
                blockerReasons.add(BLOCKER_ACTIVE_SESSION_PROTECTED)
                continue
            }

            // Check missing evidence / restore epoch / incarnation
            if (verifiedRestoreEpoch == null || (currentLocalId.isNullOrBlank() && !createdWithAlarm)) {
                classifications[alarm.id] = AlarmCohortClassification.UNKNOWN
                unknownCount++
                blockerReasons.add(BLOCKER_UNEXPOSED_AUTHORITY)
                continue
            }

            // Check authority row in DB
            if (authority == null) {
                classifications[alarm.id] = AlarmCohortClassification.UNKNOWN
                unknownCount++
                blockerReasons.add(BLOCKER_UNEXPOSED_AUTHORITY)
                continue
            }

            val expectedLifecycle = "LIVE"

            // Check unresolved DurableOperationIntents
            val unresolvedIntents = durableIntentDao.getUnresolvedIntentsByAlarmId(alarm.id)
            if (unresolvedIntents.isNotEmpty()) {
                classifications[alarm.id] = AlarmCohortClassification.QUARANTINED
                quarantinedCount++
                blockerReasons.add(BLOCKER_UNRESOLVED_DURABLE_INTENT)
                continue
            }

            // Check policy unsupported features
            if (ScheduleAuthorityBootstrapAdapter.hasUnsupportedTiming(alarm)) {
                classifications[alarm.id] = AlarmCohortClassification.QUARANTINED
                quarantinedCount++
                blockerReasons.add(BLOCKER_UNSUPPORTED_SCHEDULING_POLICY)
                continue
            }

            // Validate authority identity
            if ((!createdWithAlarm && authority.instanceToken != currentLocalId) ||
                authority.restoreEpoch != verifiedRestoreEpoch ||
                !ScheduleAuthorityBootstrapAdapter.isDefinitionRevisionOf(alarm, authority.definitionRevision) ||
                authority.lifecycle != expectedLifecycle ||
                authority.reconcileState == "QUARANTINE") {
                classifications[alarm.id] = AlarmCohortClassification.QUARANTINED
                quarantinedCount++
                blockerReasons.add(BLOCKER_UNEXPOSED_AUTHORITY)
                continue
            }

            if (authority.reconcileState == "RECONCILING") {
                classifications[alarm.id] = AlarmCohortClassification.QUARANTINED
                quarantinedCount++
                blockerReasons.add(BLOCKER_PENDING_RECONCILIATION)
            } else if (authority.reconcileState == "SETTLED") {
                classifications[alarm.id] = AlarmCohortClassification.OWNER_READY
                ownerReadyCount++
            } else {
                classifications[alarm.id] = AlarmCohortClassification.QUARANTINED
                quarantinedCount++
                blockerReasons.add(BLOCKER_UNEXPOSED_AUTHORITY)
            }
        }

        val reviews = allAlarms
            .filter { it.isEnabled && !it.isQuickAlarm && classifications[it.id] != AlarmCohortClassification.OWNER_READY }
            .map { alarm ->
                val authority = authorityDao.getAuthorityByAlarmId(alarm.id)
                val need = when {
                    classifications[alarm.id] == AlarmCohortClassification.ACTIVE_SESSION_OWNED ||
                        durableIntentDao.getUnresolvedIntentsByAlarmId(alarm.id).isNotEmpty() -> AlarmReviewNeed.WAIT
                    ScheduleAuthorityBootstrapAdapter.hasUnsupportedTiming(alarm) -> AlarmReviewNeed.EDIT
                    verifiedRestoreEpoch == null || verifiedRestoreEpoch <= 0L -> AlarmReviewNeed.RECREATE
                    authority == null -> AlarmReviewNeed.CONFIRM
                    authority.reconcileState == "RECONCILING" && authority.restoreEpoch == verifiedRestoreEpoch &&
                        authority.lifecycle == "LIVE" &&
                        ScheduleAuthorityBootstrapAdapter.isDefinitionRevisionOf(alarm, authority.definitionRevision) -> AlarmReviewNeed.RETRY
                    else -> AlarmReviewNeed.RECREATE
                }
                AlarmReview(
                    alarm = alarm,
                    exceptions = exceptionDao.getExceptionsForAlarmGeneration(alarm.id, alarm.generation),
                    restoreEpoch = verifiedRestoreEpoch ?: 0L,
                    need = need
                )
            }

        val states = allAlarms.associate { it.id to stateOf(it, snapshot, classifications[it.id], now) }.toMutableMap()
        // The one question that AlarmManager answers: a later "next alarm clock" than ours proves that ours is gone.
        if (currentSettings.showAlarmClockIcon) {
            val first = allAlarms.filter { states[it.id] == CutoverAlarmState.RESERVED || states[it.id] == CutoverAlarmState.DUE_SOON }
                .minByOrNull { it.nextTriggerTime }
            val next = context.getSystemService(AlarmManager::class.java).nextAlarmClock
            if (first != null && (next == null || next.triggerTime > first.nextTriggerTime)) {
                states[first.id] = CutoverAlarmState.REGISTRATION_FAILED
            }
        }
        states.values.mapNotNullTo(blockerReasons) { it.blocker }
        // The ledger settled this SET, and still nothing shows that the OS holds it: "already done" would be no proof.
        val settledOnly = snapshot.authorities.any {
            states[it.alarmId] == CutoverAlarmState.REGISTRATION_FAILED && it.reconcileState == "SETTLED" && it.desiredOperation == "SET"
        }
        if (settledOnly) blockerReasons.add(BLOCKER_DUPLICATE_NOT_OS_PROOF)

        // The Legacy route is the normal state now. What counts is whether anything could still reserve or cancel an
        // ordinary alarm without the Owner afterwards: a missing Owner, or a second reservation with its own token.
        val legacyBypassesReachable = !isOwnerAvailable() || snapshot.issuedOccurrences.isNotEmpty()
        if (legacyBypassesReachable) blockerReasons.add(BLOCKER_LEGACY_WRITER_REACHABLE)
        if (!isDirectBootV1InOrder(snapshot, now)) blockerReasons.add(BLOCKER_DIRECT_BOOT_ORDER_UNSAFE)
        if (hasOpenSession(currentSettings)) blockerReasons.add(BLOCKER_ACTIVE_SESSION_PROTECTED)
        if (RestoreJournalCoordinator.hasUnresolvedJournalFile(context)) blockerReasons.add(BLOCKER_RESTORE_UNRESOLVED)
        if (snapshot.unreserved.unknown) blockerReasons.add(BLOCKER_OS_REGISTRATION_UNPROVEN)
        if (!hasPermissions()) blockerReasons.add(BLOCKER_PERMISSION_MISSING)
        if (AlarmScheduler.isZoneChangePending(context)) blockerReasons.add(BLOCKER_ZONE_CHANGE_PENDING)
        // Nothing was checked, so nothing is proven. A new installation starts on the Legacy route.
        if (allAlarms.isEmpty()) blockerReasons.add(BLOCKER_NO_ALARMS)
        if (snapshot != readSnapshot()) blockerReasons.add(BLOCKER_CHANGED_DURING_CHECK)

        val isReady = blockerReasons.isEmpty()

        // Read from outside by the preflight script: counts and codes only, never a label or a time.
        Log.i(TAG, "CUTOVER_READINESS ready=$isReady total=${allAlarms.size} enabled=$enabledCount " +
            "states=${states.values.groupingBy { it }.eachCount().toSortedMap()} blockers=${blockerReasons.sorted()}")

        return CutoverReadinessReport(
            totalAlarmCount = allAlarms.size,
            enabledAlarmCount = enabledCount,
            ownerReadyCount = ownerReadyCount,
            activeSessionCount = activeSessionCount,
            quarantinedCount = quarantinedCount,
            unknownCount = unknownCount,
            legacyBypassesReachable = legacyBypassesReachable,
            cutoverReady = isReady,
            blockerReasons = blockerReasons.toList().sorted(),
            classifications = classifications,
            findings = findings,
            reviews = reviews,
            states = states,
            assessedAt = now,
            snapshot = snapshot
        )
    }

    private suspend fun stateOf(
        alarm: Alarm,
        snapshot: CutoverSnapshot,
        classification: AlarmCohortClassification?,
        now: Long
    ): CutoverAlarmState {
        if (!alarm.isEnabled) return CutoverAlarmState.DISABLED
        if (alarm.isQuickAlarm) return CutoverAlarmState.INDEPENDENT
        val authority = snapshot.authorities.firstOrNull { it.alarmId == alarm.id }
        val epoch = snapshot.meta?.restoreEpoch ?: 0L
        val unreserved = snapshot.unreserved.alarms.firstOrNull { it.alarmId == alarm.id }
        return when {
            classification == AlarmCohortClassification.ACTIVE_SESSION_OWNED ->
                if (snapshot.settings.activeAlarmId == alarm.id && snapshot.settings.activeAlarmState == "SNOOZED") CutoverAlarmState.SNOOZED
                else CutoverAlarmState.ACTIVE_SESSION
            epoch <= 0L -> CutoverAlarmState.UNKNOWN
            authority == null -> CutoverAlarmState.UNCONFIRMED
            alarm.id in snapshot.pendingOperations -> CutoverAlarmState.OPERATION_PENDING
            ScheduleAuthorityBootstrapAdapter.hasUnsupportedTiming(alarm) -> CutoverAlarmState.UNSUPPORTED_SETTING
            authority.restoreEpoch != epoch -> CutoverAlarmState.RESTORE_PENDING
            authority.reconcileState == "QUARANTINE" -> CutoverAlarmState.QUARANTINED
            unreserved != null ->
                if (unreserved.needsPermission) CutoverAlarmState.PERMISSION_MISSING else CutoverAlarmState.REGISTRATION_FAILED
            authority.reconcileState == "RECONCILING" -> CutoverAlarmState.RECONCILING
            classification != AlarmCohortClassification.OWNER_READY -> CutoverAlarmState.LEDGER_MISMATCH
            else -> reservationStateOf(alarm, authority, snapshot.settings, now)
        }
    }

    /** The row belongs to this alarm and is settled. What remains is whether its reservation is the right one. */
    private suspend fun reservationStateOf(
        alarm: Alarm,
        authority: ScheduleAuthority,
        settings: AppSettings,
        now: Long
    ): CutoverAlarmState {
        val at = alarm.nextTriggerTime
        return when {
            authority.desiredOperation == "CANCEL" ->
                if (at <= 0L && authority.desiredTriggerMillis == null && (settings.isPaused() || !hasNextOccurrence(alarm, settings, now))) {
                    CutoverAlarmState.NO_RESERVATION_NEEDED
                } else CutoverAlarmState.REGISTRATION_FAILED
            authority.desiredOperation != "SET" -> CutoverAlarmState.UNKNOWN
            settings.isPaused() || at <= 0L || authority.desiredTriggerMillis != at -> CutoverAlarmState.REGISTRATION_FAILED
            // The time has passed and its ring, or the end of it, has not been recorded yet.
            at <= now -> CutoverAlarmState.DUE_SOON
            isSnoozeOf(alarm) -> CutoverAlarmState.SNOOZED
            !AlarmScheduler.hasOrdinaryReservation(context, alarm.id) -> CutoverAlarmState.REGISTRATION_FAILED
            at - now < MIN_LEAD_MILLIS -> CutoverAlarmState.DUE_SOON
            else -> CutoverAlarmState.RESERVED
        }
    }

    /** The active-alarm record holds one alarm only; the history also knows a snooze that another alarm displaced. */
    private suspend fun isSnoozeOf(alarm: Alarm): Boolean {
        val latest = database.alarmEventDao().findLatestForAlarm(alarm.id) ?: return false
        return latest.action == AlarmEvent.ACTION_SNOOZED && latest.actionAt >= alarm.createdAt &&
            alarm.nextTriggerTime - latest.actionAt in 1..MAX_SNOOZE_MILLIS
    }

    /** The same rules as [AlarmScheduler]. A pause that has ended must not pass for an alarm without a next day. */
    private suspend fun hasNextOccurrence(alarm: Alarm, settings: AppSettings, now: Long): Boolean {
        val sanitized = alarm.sanitized()
        val zone = sanitized.schedulingZone(ZoneId.systemDefault())
        val calculator = NextAlarmCalculator()
        if (sanitized.scheduleKind == Alarm.SCHEDULE_KIND_REPEATING) {
            val exceptions = exceptionDao.getExceptionsForAlarmGeneration(sanitized.id, sanitized.generation)
            if (sanitized.canonicalHolidayPolicy() != HolidayPolicy.FOLLOW_BASE || exceptions.isNotEmpty()) {
                val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
                val window = holidayRepository.captureAuthorityWindow(today, today.plusDays(MAX_HOLIDAY_EVALUATION_WINDOW_DAYS - 1L))
                val next = ScheduleOccurrenceEvaluator(calculator).evaluateWithHolidayClassifier(
                    alarm = sanitized, fromEpochMs = now, holidayClassifier = window.asLocalHolidayClassifier(), exceptions = exceptions,
                    evaluationZoneId = zone, allowHidePersonalRuntimeFeatures = true
                )
                return next?.decision == OccurrenceDecision.NORMAL_TRIGGER || next?.decision == OccurrenceDecision.TIME_OVERRIDDEN
            }
            return calculator.calculate(sanitized) > now
        }
        val next = calculator.calculate(sanitized)
        if (next <= now) return false
        val holiday = sanitized.skipOnHolidays && settings.holidayAutoSkipEnabled &&
            holidayRepository.isHoliday(Instant.ofEpochMilli(next).atZone(zone).toLocalDate())
        return !holiday
    }

    private fun isOwnerAvailable(): Boolean = try {
        scheduleAuthorityOwnerProvider?.get() != null
    } catch (e: Exception) {
        Log.e(TAG, "Owner is not available", e)
        false
    }

    /** An alarm of any kind that rings or snoozes, or a wake-up check that still has to be delivered. */
    private fun hasOpenSession(settings: AppSettings): Boolean =
        AlarmService.activeAlarm.get() != null || (settings.activeAlarmId ?: 0L) > 0L && settings.activeAlarmState in setOf("FIRING", "SNOOZED") ||
            WakeConfirmOccurrenceStore.getPendingRetryableEnqueues(context).isNotEmpty() ||
            WakeConfirmOccurrenceStore.hasPendingLegacyRefireRecovery(context)

    /**
     * The Owner starts with the V1 slot. Before the first unlock that slot alone rings, and the Owner takes over after it:
     * so V2 must not be in force, nothing that happened before the unlock may be waiting, and the slot must hold the
     * alarm that rings first. That V2 is disabled is the expected state and no blocker.
     */
    private fun isDirectBootV1InOrder(snapshot: CutoverSnapshot, now: Long): Boolean {
        if (snapshot.meta?.bootstrapState != DIRECT_BOOT_V1) return false
        val queue = DirectBootAlarmCache.inspectQueueStorageState(context)
        if (queue !is QueueStorageState.Absent && queue !is QueueStorageState.ValidEmpty) return false
        if (DirectBootAlarmService.getActiveV1OutputSnapshot() != null) return false
        if (DirectBootUnlockReceiver.hasPendingTakeoverRecords(context.createDeviceProtectedStorageContext(), context)) return false
        val slot = DirectBootAlarmCache.read(context)?.takeIf { it.isSchedulable(now) }
        val first = snapshot.alarms.filter { it.isEnabled && !it.isQuickAlarm && it.nextTriggerTime > now }.minOfOrNull { it.nextTriggerTime }
        if (slot == null) return first == null
        val alarm = snapshot.alarms.firstOrNull { it.id == slot.alarmId && it.isEnabled } ?: return false
        return if (alarm.isQuickAlarm) first == null || slot.triggerTime <= first
        else slot.triggerTime == first && alarm.nextTriggerTime == first && slot.generation == alarm.generation
    }

    /** Without one of these an alarm would stay silent or hidden, whichever route reserved it. */
    private fun hasPermissions(): Boolean {
        val notifications = context.getSystemService(NotificationManager::class.java)
        return AlarmScheduler.canScheduleExactAlarms(context, context.getSystemService(AlarmManager::class.java)) &&
            notifications.areNotificationsEnabled() &&
            (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE || notifications.canUseFullScreenIntent())
    }
}
