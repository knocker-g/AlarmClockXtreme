package com.sysadmindoc.alarmclock.domain

import android.util.Log
import com.sysadmindoc.alarmclock.data.local.DurableOperationIntentDao
import com.sysadmindoc.alarmclock.data.local.LocalEvidenceReadResult
import com.sysadmindoc.alarmclock.data.local.LocalIncarnationEvidenceReader
import com.sysadmindoc.alarmclock.data.local.ScheduleAuthorityDao
import com.sysadmindoc.alarmclock.data.preferences.PreferencesManager
import com.sysadmindoc.alarmclock.data.repository.AlarmRepository
import com.sysadmindoc.alarmclock.service.AlarmService
import javax.inject.Inject
import javax.inject.Singleton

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

data class CutoverReadinessReport(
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
    val reviews: List<AlarmReview> = emptyList()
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
    private val scheduleAuthorityOwnerProvider: javax.inject.Provider<ScheduleAuthorityOwner>? = null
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
    }

    suspend fun assessCutoverReadiness(): CutoverReadinessReport {
        val allAlarms = alarmRepository.getAll()
        val classifications = mutableMapOf<Long, AlarmCohortClassification>()
        val blockerReasons = mutableSetOf<String>()
        val findings = mutableMapOf<Long, CutoverAlarmFinding>()

        var enabledCount = 0
        var ownerReadyCount = 0
        var activeSessionCount = 0
        var quarantinedCount = 0
        var unknownCount = 0

        val meta = authorityDao.getMetaById(1)
        val verifiedRestoreEpoch = meta?.restoreEpoch

        val localRead = localReader.readLocalEvidence()
        val currentLocalId = if (localRead is LocalEvidenceReadResult.Success) localRead.localId else null

        val currentSettings = preferencesManager.getCurrentSettings()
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

        // Hard-block cutover: legacy OS writers remain active in production AlarmScheduler/AlarmService
        val legacyBypassesReachable = true
        blockerReasons.add(BLOCKER_LEGACY_WRITER_REACHABLE)
        blockerReasons.add(BLOCKER_DIRECT_BOOT_ORDER_UNSAFE)
        blockerReasons.add(BLOCKER_DUPLICATE_NOT_OS_PROOF)
        blockerReasons.add(BLOCKER_OS_REGISTRATION_UNPROVEN)

        // Hard-blocked cutoverReady = false until Slice D exclusive owner cutover!
        val isReady = false

        Log.i(TAG, "Assessed cutover readiness: total=${allAlarms.size}, enabled=$enabledCount, ready=$ownerReadyCount, legacyBypassesReachable=$legacyBypassesReachable -> cutoverReady=$isReady, blockers=$blockerReasons")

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
            reviews = reviews
        )
    }
}
