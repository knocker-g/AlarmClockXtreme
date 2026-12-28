package com.sysadmindoc.alarmclock.data.repository

import androidx.room.withTransaction
import com.sysadmindoc.alarmclock.data.local.AlarmDao
import com.sysadmindoc.alarmclock.data.local.AlarmDatabase
import com.sysadmindoc.alarmclock.data.local.AlarmGroupDao
import com.sysadmindoc.alarmclock.data.local.entity.AlarmGroup
import com.sysadmindoc.alarmclock.data.local.entity.ScheduleException
import com.sysadmindoc.alarmclock.data.model.Alarm
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import com.sysadmindoc.alarmclock.domain.OwnerRouteAdmission
import com.sysadmindoc.alarmclock.domain.projection.InvalidationReason
import com.sysadmindoc.alarmclock.domain.projection.UpcomingScheduleReconcileCoordinator
import com.sysadmindoc.alarmclock.domain.session.SessionRuntimeBridgeAuthority
import javax.inject.Inject
import javax.inject.Singleton

class StaleAlarmException(message: String) : IllegalStateException(message)

class ActiveSessionMutationBlockedException(
    val alarmId: Long,
    message: String = "Cannot modify alarm $alarmId while a canonical session is active"
) : IllegalStateException(message)

@Singleton
class AlarmRepository @Inject constructor(
    val database: AlarmDatabase,
    private val dao: AlarmDao,
    private val groupDao: AlarmGroupDao,
    private val coordinator: UpcomingScheduleReconcileCoordinator? = null,
    private val sessionBridgeAuthority: SessionRuntimeBridgeAuthority? = null
) {
    /** Saved alarms change here, before anything is scheduled for them. A check for the Owner route does not outlive that. */
    private suspend fun <R> change(block: suspend () -> R): R {
        OwnerRouteAdmission.withdraw()
        return try {
            database.withTransaction(block)
        } finally {
            OwnerRouteAdmission.withdraw()
        }
    }

    private suspend fun ensureNoActiveCanonicalSessionInTx(alarmId: Long, operation: String) {
        if (sessionBridgeAuthority?.isBridgeActive() == true && alarmId > 0L) {
            val active = database.alarmSessionDao().getActiveSessionsForAlarm(alarmId)
            if (active.isNotEmpty()) {
                throw ActiveSessionMutationBlockedException(
                    alarmId = alarmId,
                    message = "Cannot $operation alarm $alarmId while canonical session ${active.first().sessionId} is active (${active.first().sessionState})"
                )
            }
        }
    }
    var clockMillis: () -> Long = { System.currentTimeMillis() }
    fun observeAll(): Flow<List<Alarm>> = dao.observeAll()
    fun observeEnabled(): Flow<List<Alarm>> = dao.observeEnabled()
    fun observeNextAlarm(
        clock: () -> Long = { System.currentTimeMillis() },
        refreshIntervalMs: Long = 30_000L
    ): Flow<Alarm?> = combine(
        dao.observeEnabled(),
        flow {
            emit(Unit)
            while (true) {
                delay(refreshIntervalMs)
                emit(Unit)
            }
        }
    ) { list, _ ->
        val now = clock()
        list.filter { it.nextTriggerTime > now }.minByOrNull { it.nextTriggerTime }
    }.distinctUntilChanged()

    suspend fun getById(id: Long): Alarm? = dao.getById(id)
    suspend fun getEnabled(): List<Alarm> = dao.getEnabled()
    suspend fun getEnabledNormalAlarms(): List<Alarm> = dao.getEnabled().filter { it.isNormalAlarm }
    suspend fun getNextAlarm(nowEpochMs: Long = System.currentTimeMillis()): Alarm? =
        dao.getEnabled().filter { it.nextTriggerTime > nowEpochMs }.minByOrNull { it.nextTriggerTime }
    suspend fun getAll(): List<Alarm> = dao.getAll()
    suspend fun getAllNormalAlarms(): List<Alarm> = dao.getAll().filter { it.kind == Alarm.KIND_NORMAL || it.kind.isBlank() }
    suspend fun getPendingQuickAlarms(): List<Alarm> = dao.getPendingQuickAlarms()
    suspend fun disableQuickIfIdentityMatches(id: Long, expectedTriggerEpochMs: Long): Int =
        dao.disableQuickIfIdentityMatches(id, expectedTriggerEpochMs)

    suspend fun deleteQuickIfIdentityMatches(id: Long, expectedTriggerEpochMs: Long): Int {
        if (id <= 0L || expectedTriggerEpochMs <= 0L) return 0
        val deletedRows = change {
            val rows = dao.deleteQuickIfIdentityMatches(id, expectedTriggerEpochMs)
            if (rows > 0) {
                database.scheduleExceptionDao().deleteForAlarm(id)
            }
            rows
        }
        if (deletedRows > 0) {
            coordinator?.invalidateAlarm(id, InvalidationReason.ALARM_DEFINITION_CHANGED)
        }
        return deletedRows
    }
    suspend fun getAuthorityByAlarmId(alarmId: Long) = database.scheduleAuthorityDao().getAuthorityByAlarmId(alarmId)
    fun issuedOccurrenceDao(): com.sysadmindoc.alarmclock.data.local.IssuedOccurrenceDao = database.issuedOccurrenceDao()
    fun durableOperationIntentDao(): com.sysadmindoc.alarmclock.data.local.DurableOperationIntentDao = database.durableOperationIntentDao()

    suspend fun save(alarm: Alarm): Long {
        alarm.requireValidHolidayPolicy()
        val savedId = change {
            val isTrueNewAlarm = (alarm.id == 0L)
            if (!isTrueNewAlarm && alarm.id > 0L) {
                ensureNoActiveCanonicalSessionInTx(alarm.id, "save")
            }
            val existing = if (!isTrueNewAlarm) dao.getById(alarm.id) else null
            val versioned = prepareVersionedAlarmForSave(alarm, existing)
            val sanitized = versioned.sanitized()
            if (sanitized.group.isNotBlank()) {
                groupDao.insert(AlarmGroup(sanitized.group))
            }
            val ordered = if (sanitized.id == 0L && sanitized.sortOrder == 0) {
                sanitized.copy(sortOrder = dao.maxSortOrder() + AlarmDao.SORT_ORDER_STEP)
            } else {
                sanitized
            }
            // Saving over an existing alarm is an edit, and its ledger row must follow it.
            val savedId = if (existing != null) updateInTx(existing, ordered).id else dao.insert(ordered)

            // When a brand-new Normal Alarm (id == 0) is created, admit V35 ScheduleAuthority & IssueSlot
            if (isTrueNewAlarm && !sanitized.isQuickAlarm) {
                val authorityDao = database.scheduleAuthorityDao()
                val issuedDao = database.issuedOccurrenceDao()

                val meta = authorityDao.getMetaById(1)
                    ?: throw IllegalStateException("Cannot admit ScheduleAuthority: ScheduleAuthorityMeta missing")

                val currentDefRev = com.sysadmindoc.alarmclock.domain.ScheduleAuthorityBootstrapAdapter.computeDefinitionRevision(sanitized.copy(id = savedId))
                val authority = com.sysadmindoc.alarmclock.data.local.entity.ScheduleAuthority(
                    alarmId = savedId,
                    instanceToken = "auth_${savedId}_gen_${sanitized.generation}_${java.util.UUID.randomUUID()}",
                    definitionRevision = currentDefRev,
                    scheduleRevision = sanitized.revision.toLong(),
                    lifecycle = if (sanitized.isEnabled) "LIVE" else "DISABLED",
                    desiredOperation = if (sanitized.isEnabled) "SET" else "CANCEL",
                    desiredTriggerMillis = if (sanitized.isEnabled) sanitized.nextTriggerTime else null,
                    reconcileState = "SETTLED",
                    restoreEpoch = meta.restoreEpoch,
                    actionKey = null
                )
                authorityDao.insertAuthority(authority)

                if (issuedDao.getSlot(savedId) == null) {
                    val slot = com.sysadmindoc.alarmclock.data.local.entity.IssueSlot(
                        alarmId = savedId,
                        generationId = sanitized.generation.toLong(),
                        currentIssueToken = null
                    )
                    issuedDao.insertSlotInitial(slot)
                }
            }

            if (existing != null) {
                val isScheduleChanged = existing.hour != sanitized.hour ||
                        existing.minute != sanitized.minute ||
                        existing.repeatDays != sanitized.repeatDays ||
                        existing.specificDate != sanitized.specificDate ||
                        existing.shiftPattern != sanitized.shiftPattern ||
                        existing.shiftPatternStartDate != sanitized.shiftPatternStartDate ||
                        existing.timezonePolicy != sanitized.timezonePolicy ||
                        existing.fixedTimezoneId != sanitized.fixedTimezoneId ||
                        existing.scheduleKind != sanitized.scheduleKind ||
                        existing.canonicalHolidayPolicy() != sanitized.canonicalHolidayPolicy() ||
                        existing.skipOnHolidays != sanitized.skipOnHolidays ||
                        existing.solarOffsetMinutes != sanitized.solarOffsetMinutes ||
                        existing.solarAnchor != sanitized.solarAnchor

                if (isScheduleChanged || !sanitized.isEnabled) {
                    database.scheduleExceptionDao().deleteForAlarm(sanitized.id)
                }
            }

            savedId
        }
        coordinator?.invalidateAlarm(savedId, InvalidationReason.ALARM_DEFINITION_CHANGED)
        return savedId
    }

    sealed interface LegacyV1CancelWitnessPersistResult {
        data class Committed(
            val witnessToken: String,
            val updatedAlarm: Alarm
        ) : LegacyV1CancelWitnessPersistResult

        data object CasRejected : LegacyV1CancelWitnessPersistResult

        data class RejectedByExistingNonLegacyIntent(
            val existingTokens: List<String>
        ) : LegacyV1CancelWitnessPersistResult
    }

    suspend fun update(alarm: Alarm) {
        alarm.requireValidHolidayPolicy()
        change {
            ensureNoActiveCanonicalSessionInTx(alarm.id, "update")
            val existing = if (alarm.id != 0L) dao.getById(alarm.id) else null
            val versioned = prepareVersionedAlarmForUpdate(alarm, existing)
            val sanitized = versioned.sanitized()
            updateInTx(existing, sanitized)
        }
        coordinator?.invalidateAlarm(alarm.id, InvalidationReason.ALARM_DEFINITION_CHANGED)
    }

    suspend fun updateDisabledWithLegacyV1CancelWitness(
        alarm: Alarm
    ): LegacyV1CancelWitnessPersistResult {
        alarm.requireValidHolidayPolicy()
        val result = change {
            ensureNoActiveCanonicalSessionInTx(alarm.id, "disable")
            val existing = if (alarm.id != 0L) dao.getById(alarm.id) else null
            val versioned = prepareVersionedAlarmForUpdate(alarm, existing)
            val sanitized = versioned.sanitized()
            require(!sanitized.isEnabled) {
                "updateDisabledWithLegacyV1CancelWitness requires disabled alarm (id=${sanitized.id})"
            }
            if (sanitized.id <= 0L || sanitized.isQuickAlarm || sanitized.generation <= 0) {
                throw IllegalStateException(
                    "Cannot persist Legacy V1 cancel witness for invalid/quick alarm ${sanitized.id}"
                )
            }
            val intentDao = database.durableOperationIntentDao()
            val nonLegacyUnresolved = intentDao.getUnresolvedIntentsByAlarmId(sanitized.id)
                .filter {
                    !it.operationToken.startsWith(
                        com.sysadmindoc.alarmclock.domain.AlarmScheduler.LEGACY_V1_CANCEL_TOKEN_PREFIX
                    )
                }
            if (nonLegacyUnresolved.isNotEmpty()) {
                return@change LegacyV1CancelWitnessPersistResult.RejectedByExistingNonLegacyIntent(
                    nonLegacyUnresolved.map { it.operationToken }
                )
            }
            val updatedAlarm = updateInTx(existing, sanitized)
            val expectedScheduledAt = existing?.nextTriggerTime?.takeIf { it > 0L }
                ?: updatedAlarm.nextTriggerTime
            val witnessToken = persistLegacyV1CancelWitnessInTx(
                alarm = updatedAlarm,
                expectedScheduledAt = expectedScheduledAt
            )
            LegacyV1CancelWitnessPersistResult.Committed(
                witnessToken = witnessToken,
                updatedAlarm = updatedAlarm
            )
        }
        if (result is LegacyV1CancelWitnessPersistResult.Committed) {
            coordinator?.invalidateAlarm(alarm.id, InvalidationReason.ALARM_DEFINITION_CHANGED)
        }
        return result
    }

    suspend fun casDisableOneShotWithLegacyV1CancelWitness(
        id: Long,
        expectedTrigger: Long
    ): LegacyV1CancelWitnessPersistResult {
        if (id <= 0L || expectedTrigger <= 0L) {
            return LegacyV1CancelWitnessPersistResult.CasRejected
        }
        val result = change {
            val existing = dao.getById(id)
                ?: return@change LegacyV1CancelWitnessPersistResult.CasRejected
            if (existing.isQuickAlarm || existing.generation <= 0) {
                throw IllegalStateException(
                    "Cannot persist Legacy V1 cancel witness for invalid/quick alarm $id"
                )
            }
            val intentDao = database.durableOperationIntentDao()
            val nonLegacyUnresolved = intentDao.getUnresolvedIntentsByAlarmId(id)
                .filter {
                    !it.operationToken.startsWith(
                        com.sysadmindoc.alarmclock.domain.AlarmScheduler.LEGACY_V1_CANCEL_TOKEN_PREFIX
                    )
                }
            if (nonLegacyUnresolved.isNotEmpty()) {
                return@change LegacyV1CancelWitnessPersistResult.RejectedByExistingNonLegacyIntent(
                    nonLegacyUnresolved.map { it.operationToken }
                )
            }
            val rowsUpdated = dao.casDisableOneShot(id, expectedTrigger = expectedTrigger)
            if (rowsUpdated <= 0) {
                return@change LegacyV1CancelWitnessPersistResult.CasRejected
            }
            val updatedAlarm = dao.getById(id)
                ?: throw IllegalStateException("Alarm $id missing after casDisableOneShot")
            val witnessToken = persistLegacyV1CancelWitnessInTx(
                alarm = updatedAlarm,
                expectedScheduledAt = expectedTrigger
            )
            LegacyV1CancelWitnessPersistResult.Committed(
                witnessToken = witnessToken,
                updatedAlarm = updatedAlarm
            )
        }
        if (result is LegacyV1CancelWitnessPersistResult.Committed) {
            coordinator?.invalidateAlarm(id, InvalidationReason.ALARM_TOGGLED)
        }
        return result
    }

    private suspend fun updateInTx(existing: Alarm?, sanitized: Alarm): Alarm {
        val authorityDao = database.scheduleAuthorityDao()
        val issuedDao = database.issuedOccurrenceDao()
        dao.update(sanitized)

        // KNO-30 P2 / KNO-159 P2: Fenced CAS update for ScheduleAuthority and revoke obsolete occurrences on schedule change
        val existingAuthority = authorityDao.getAuthorityByAlarmId(sanitized.id)
        if (existingAuthority != null && !sanitized.isQuickAlarm) {
            val isScheduleChanged = existing != null && (
                existing.hour != sanitized.hour ||
                existing.minute != sanitized.minute ||
                existing.repeatDays != sanitized.repeatDays ||
                existing.specificDate != sanitized.specificDate ||
                existing.scheduleKind != sanitized.scheduleKind ||
                existing.canonicalHolidayPolicy() != sanitized.canonicalHolidayPolicy() ||
                existing.skipOnHolidays != sanitized.skipOnHolidays ||
                existing.solarOffsetMinutes != sanitized.solarOffsetMinutes ||
                existing.solarAnchor != sanitized.solarAnchor ||
                existing.timezonePolicy != sanitized.timezonePolicy ||
                existing.fixedTimezoneId != sanitized.fixedTimezoneId ||
                existing.shiftPattern != sanitized.shiftPattern ||
                existing.shiftPatternStartDate != sanitized.shiftPatternStartDate
            )

            val newDefRev = com.sysadmindoc.alarmclock.domain.ScheduleAuthorityBootstrapAdapter.computeDefinitionRevision(sanitized)
            val newLifecycle = if (sanitized.isEnabled) "LIVE" else "DISABLED"
            val newDesiredOperation = if (sanitized.isEnabled) "SET" else "CANCEL"
            val newDesiredTriggerMillis = if (sanitized.isEnabled) sanitized.nextTriggerTime else null

            val rows = if (isScheduleChanged) {
                authorityDao.casUpdateScheduleAuthority(
                    alarmId = sanitized.id,
                    instanceToken = existingAuthority.instanceToken,
                    restoreEpoch = existingAuthority.restoreEpoch,
                    expectedRevision = existingAuthority.scheduleRevision,
                    newDefinitionRevision = newDefRev,
                    newLifecycle = newLifecycle,
                    desiredOperation = newDesiredOperation,
                    desiredTriggerMillis = newDesiredTriggerMillis
                )
            } else {
                authorityDao.casUpdateNonScheduleAuthority(
                    alarmId = sanitized.id,
                    instanceToken = existingAuthority.instanceToken,
                    restoreEpoch = existingAuthority.restoreEpoch,
                    expectedRevision = existingAuthority.scheduleRevision,
                    newDefinitionRevision = newDefRev,
                    newLifecycle = newLifecycle,
                    desiredOperation = newDesiredOperation,
                    desiredTriggerMillis = newDesiredTriggerMillis
                )
            }

            if (rows == 0) {
                throw StaleAlarmException("ScheduleAuthority CAS update failed for alarm ${sanitized.id}: stale token, revision, or epoch")
            }

            if (isScheduleChanged) {
                issuedDao.revokePendingOccurrencesForAlarm(sanitized.id, System.currentTimeMillis())
            }
            if (isScheduleChanged || !sanitized.isEnabled) {
                database.scheduleExceptionDao().deleteForAlarm(sanitized.id)
            } else {
                // KNO-33: Non-schedule edit preserves existing exceptions ONLY if the target
                // remains the exact same canonical current-next occurrence.
                val adapter = com.sysadmindoc.alarmclock.domain.evaluator.DurableOneTimeOverrideAdapter(database)
                adapter.invalidateOverridesIfTargetChanged(sanitized.id, nowEpochMs = clockMillis())
            }
        }
        return sanitized
    }

    private suspend fun persistLegacyV1CancelWitnessInTx(
        alarm: Alarm,
        expectedScheduledAt: Long
    ): String {
        if (alarm.id <= 0L || alarm.isQuickAlarm || alarm.generation <= 0) {
            throw IllegalStateException("Cannot persist Legacy V1 cancel witness for invalid/quick alarm ${alarm.id}")
        }
        val intentDao = database.durableOperationIntentDao()
        val unresolved = intentDao.getUnresolvedIntentsByAlarmId(alarm.id)
        val nonLegacy = unresolved.filter {
            !it.operationToken.startsWith(
                com.sysadmindoc.alarmclock.domain.AlarmScheduler.LEGACY_V1_CANCEL_TOKEN_PREFIX
            )
        }
        if (nonLegacy.isNotEmpty()) {
            throw IllegalStateException(
                "Unresolved non-Legacy intent(s) block Legacy V1 cancel witness for alarm ${alarm.id}: ${nonLegacy.map { it.operationToken }}"
            )
        }
        unresolved.forEach { prior ->
            val abortedRows = intentDao.updateIntentPhase(
                prior.operationToken,
                com.sysadmindoc.alarmclock.data.local.entity.DurableOperationIntent.PHASE_ABORTED
            )
            if (abortedRows != 1) {
                throw IllegalStateException(
                    "Failed to supersede prior Legacy V1 cancel witness ${prior.operationToken} (rows=$abortedRows)"
                )
            }
        }
        val expectedRestoreEpoch = database.scheduleAuthorityDao().getMetaById(1)
            ?.restoreEpoch
            ?.takeIf { it > 0L }
        val authority = database.scheduleAuthorityDao().getAuthorityByAlarmId(alarm.id)
        val token = "${com.sysadmindoc.alarmclock.domain.AlarmScheduler.LEGACY_V1_CANCEL_TOKEN_PREFIX}${alarm.id}:${alarm.generation}:${java.util.UUID.randomUUID()}"
        val now = System.currentTimeMillis().coerceAtLeast(1L)
        val safeScheduledAt = expectedScheduledAt.coerceAtLeast(0L)
        val fallbackFireId = "legacy-cancel-" + alarm.id + "-" + alarm.generation
        val fireId = com.sysadmindoc.alarmclock.data.local.entity.AlarmIncidentEvent.fireIdFor(alarm.id, safeScheduledAt)
            .ifBlank { fallbackFireId }
        val intent = com.sysadmindoc.alarmclock.data.local.entity.DurableOperationIntent(
            operationToken = token,
            alarmId = alarm.id,
            operationEpoch = now,
            incarnationId = fireId,
            operationKind = "CANCEL",
            expectedOwnerToken = "gen:${alarm.generation}",
            expectedScheduleRevision = authority?.scheduleRevision ?: alarm.revision.toLong(),
            expectedRestoreEpoch = expectedRestoreEpoch,
            phase = com.sysadmindoc.alarmclock.data.local.entity.DurableOperationIntent.PHASE_PENDING,
            intentRevision = 1L,
            originalFireId = fireId,
            originalScheduledAt = expectedScheduledAt.takeIf { it > 0L }
        )
        intentDao.insertValidatedIntent(intent)
        intentDao.getIntentByToken(token)
            ?: throw IllegalStateException("Legacy V1 cancel witness readback missing for $token")
        return token
    }

    private fun prepareVersionedAlarmForSave(alarm: Alarm, existing: Alarm?): Alarm {
        return prepareVersionedAlarmInternal(alarm, existing, isUpdateCall = false)
    }

    private fun prepareVersionedAlarmForUpdate(alarm: Alarm, existing: Alarm?): Alarm {
        return prepareVersionedAlarmInternal(alarm, existing, isUpdateCall = true)
    }

    private fun prepareVersionedAlarmInternal(alarm: Alarm, existing: Alarm?, isUpdateCall: Boolean): Alarm {
        val withKind = alarm.withDerivedScheduleKind()
        if (isUpdateCall && !alarm.isQuickAlarm && alarm.id != 0L && existing == null) {
            throw StaleAlarmException("Alarm ${alarm.id} was deleted in another session and cannot be updated")
        }
        if (existing == null) {
            return withKind.copy(
                generation = if (withKind.generation > 0) withKind.generation else 1,
                revision = if (withKind.revision > 0) withKind.revision else 1
            )
        }

        // Optimistic Concurrency Control Check (Normal Alarms in update flows):
        // Enforce exact version match: reject drafts with outdated or invalid future versions.
        if (isUpdateCall && !existing.isQuickAlarm && !alarm.isQuickAlarm) {
            if (alarm.generation != existing.generation || alarm.revision != existing.revision) {
                throw StaleAlarmException(
                    "Alarm version mismatch: draft (gen ${alarm.generation}, rev ${alarm.revision}) does not match DB version (gen ${existing.generation}, rev ${existing.revision})"
                )
            }
        }

        val isScheduleChanged = existing.hour != withKind.hour ||
                existing.minute != withKind.minute ||
                existing.repeatDays != withKind.repeatDays ||
                existing.specificDate != withKind.specificDate ||
                existing.shiftPattern != withKind.shiftPattern ||
                existing.shiftPatternStartDate != withKind.shiftPatternStartDate ||
                existing.timezonePolicy != withKind.timezonePolicy ||
                existing.fixedTimezoneId != withKind.fixedTimezoneId ||
                existing.scheduleKind != withKind.scheduleKind ||
                existing.canonicalHolidayPolicy() != withKind.canonicalHolidayPolicy() ||
                existing.skipOnHolidays != withKind.skipOnHolidays ||
                existing.solarOffsetMinutes != withKind.solarOffsetMinutes ||
                existing.solarAnchor != withKind.solarAnchor

        val isSecondaryChanged = existing.label != withKind.label ||
                existing.ringtoneUri != withKind.ringtoneUri ||
                existing.vibrationEnabled != withKind.vibrationEnabled ||
                existing.volume != withKind.volume ||
                existing.group != withKind.group ||
                existing.snoozeDurationMinutes != withKind.snoozeDurationMinutes ||
                existing.maxSnoozeCount != withKind.maxSnoozeCount ||
                existing.vibrationPattern != withKind.vibrationPattern ||
                existing.challengeType != withKind.challengeType

        return when {
            isScheduleChanged -> withKind.copy(generation = existing.generation + 1, revision = 1)
            isSecondaryChanged -> withKind.copy(generation = existing.generation, revision = existing.revision + 1)
            else -> withKind.copy(generation = existing.generation, revision = existing.revision)
        }
    }

    suspend fun createGroupAndAlarm(groupName: String, alarm: Alarm): Long = save(alarm.copy(group = groupName))

    enum class ConfirmedAlarmAdmission { CREATED, ALREADY_PRESENT, CHANGED, BLOCKED }

    /**
     * Creates the ledger row of an alarm that is older than the ledger, after the user confirmed the alarm exactly as
     * [shown]. The row states that this content is adopted from now on; it proves nothing about the past. Id,
     * generation, definition and exceptions stay as they are, so what already rang or was skipped keeps counting.
     *
     * Everything the user saw is compared again inside the transaction, and an existing row is never replaced.
     */
    suspend fun admitConfirmedAlarm(
        shown: Alarm,
        shownExceptions: List<ScheduleException>,
        shownRestoreEpoch: Long
    ): ConfirmedAlarmAdmission = change {
        val authorityDao = database.scheduleAuthorityDao()
        val issuedDao = database.issuedOccurrenceDao()
        val current = dao.getById(shown.id)
        val epoch = authorityDao.getMetaById(1)?.restoreEpoch ?: 0L
        val slot = issuedDao.getSlot(shown.id)
        when {
            epoch <= 0L -> ConfirmedAlarmAdmission.BLOCKED
            current == null || current != shown || !current.isEnabled || current.isQuickAlarm || current.generation <= 0 ||
                epoch != shownRestoreEpoch ||
                database.scheduleExceptionDao().getExceptionsForAlarmGeneration(current.id, current.generation) != shownExceptions ->
                ConfirmedAlarmAdmission.CHANGED
            authorityDao.getAuthorityByAlarmId(current.id) != null -> ConfirmedAlarmAdmission.ALREADY_PRESENT
            database.durableOperationIntentDao().getUnresolvedIntentsByAlarmId(current.id).isNotEmpty() ||
                slot?.currentIssueToken != null || issuedDao.countActivatedOccurrencesForAlarm(current.id) > 0 ->
                ConfirmedAlarmAdmission.BLOCKED
            else -> {
                authorityDao.insertAuthority(
                    com.sysadmindoc.alarmclock.data.local.entity.ScheduleAuthority(
                        alarmId = current.id,
                        instanceToken = "auth_${current.id}_gen_${current.generation}_${java.util.UUID.randomUUID()}",
                        definitionRevision = com.sysadmindoc.alarmclock.domain.ScheduleAuthorityBootstrapAdapter
                            .computeDefinitionRevision(current.sanitized()),
                        scheduleRevision = current.revision.toLong().coerceAtLeast(1L),
                        lifecycle = "LIVE",
                        desiredOperation = "SET",
                        desiredTriggerMillis = current.nextTriggerTime,
                        reconcileState = "RECONCILING",
                        restoreEpoch = epoch,
                        actionKey = null
                    )
                )
                if (slot == null) {
                    issuedDao.insertSlotInitial(
                        com.sysadmindoc.alarmclock.data.local.entity.IssueSlot(
                            alarmId = current.id,
                            generationId = current.generation.toLong(),
                            currentIssueToken = null
                        )
                    )
                }
                ConfirmedAlarmAdmission.CREATED
            }
        }
    }

    fun observeGroups(): Flow<List<String>> =
        groupDao.observeAll().map { list -> list.map { it.name } }

    suspend fun getAllGroups(): List<String> =
        groupDao.getAll().map { it.name }

    suspend fun addGroup(name: String) {
        if (name.isNotBlank()) {
            groupDao.insert(AlarmGroup(name))
        }
    }

    suspend fun countAlarmsByGroup(groupName: String, excludedId: Long): Int =
        dao.countAlarmsByGroup(groupName, excludedId)

    suspend fun deleteGroupWithAlarms(groupName: String) {
        change {
            dao.getAlarmsByGroup(groupName).forEach { alarm ->
                ensureNoActiveCanonicalSessionInTx(alarm.id, "delete group")
            }
            dao.clearGroupFromAlarms(groupName)
            groupDao.delete(AlarmGroup(groupName))
        }
        coordinator?.invalidateAll(InvalidationReason.ALARM_DEFINITION_CHANGED)
    }

    suspend fun importDisabledAtomically(alarms: List<Alarm>): List<Long> {
        alarms.forEach { it.requireValidHolidayPolicy() }
        val ids = change {
            val authorityDao = database.scheduleAuthorityDao()
            val issuedDao = database.issuedOccurrenceDao()

            val meta = authorityDao.getMetaById(1)
                ?: throw IllegalStateException("Cannot import alarms: ScheduleAuthorityMeta missing")

            val savedIds = mutableListOf<Long>()
            for (alarm in alarms) {
                val disabledAlarm = alarm.copy(id = 0L, isEnabled = false, nextTriggerTime = 0L).sanitized()
                val savedId = dao.insert(disabledAlarm)
                savedIds.add(savedId)

                if (!disabledAlarm.isQuickAlarm) {
                    val currentDefRev = com.sysadmindoc.alarmclock.domain.ScheduleAuthorityBootstrapAdapter.computeDefinitionRevision(disabledAlarm.copy(id = savedId))
                    val authority = com.sysadmindoc.alarmclock.data.local.entity.ScheduleAuthority(
                        alarmId = savedId,
                        instanceToken = "auth_${savedId}_gen_${disabledAlarm.generation}_${java.util.UUID.randomUUID()}",
                        definitionRevision = currentDefRev,
                        scheduleRevision = disabledAlarm.revision.toLong(),
                        lifecycle = "DISABLED",
                        desiredOperation = "CANCEL",
                        desiredTriggerMillis = null,
                        reconcileState = "RECONCILING",
                        restoreEpoch = meta.restoreEpoch,
                        actionKey = null
                    )
                    authorityDao.insertAuthority(authority)

                    if (issuedDao.getSlot(savedId) == null) {
                        val slot = com.sysadmindoc.alarmclock.data.local.entity.IssueSlot(
                            alarmId = savedId,
                            generationId = disabledAlarm.generation.toLong(),
                            currentIssueToken = null
                        )
                        issuedDao.insertSlotInitial(slot)
                    }
                }
            }
            savedIds
        }
        coordinator?.invalidateAll(InvalidationReason.ALARM_DEFINITION_CHANGED)
        return ids
    }
    suspend fun delete(alarm: Alarm) {
        change {
            ensureNoActiveCanonicalSessionInTx(alarm.id, "delete")
            database.scheduleExceptionDao().deleteForAlarm(alarm.id)
            dao.delete(alarm)
        }
        coordinator?.invalidateAlarm(alarm.id, InvalidationReason.ALARM_DEFINITION_CHANGED)
    }

    suspend fun deleteById(id: Long) {
        change {
            ensureNoActiveCanonicalSessionInTx(id, "delete")
            database.scheduleExceptionDao().deleteForAlarm(id)
            dao.deleteById(id)
        }
        coordinator?.invalidateAlarm(id, InvalidationReason.ALARM_DEFINITION_CHANGED)
    }

    suspend fun deleteWithCleanup(alarm: Alarm) {
        change {
            ensureNoActiveCanonicalSessionInTx(alarm.id, "delete")
            database.scheduleExceptionDao().deleteForAlarm(alarm.id)
            dao.delete(alarm)
            val groupName = alarm.group
            if (groupName.isNotBlank() && dao.countAlarmsByGroup(groupName, alarm.id) == 0) {
                groupDao.delete(AlarmGroup(groupName))
            }
        }
        coordinator?.invalidateAlarm(alarm.id, InvalidationReason.ALARM_DEFINITION_CHANGED)
    }

    suspend fun setEnabled(id: Long, enabled: Boolean, nextTrigger: Long) {
        change {
            ensureNoActiveCanonicalSessionInTx(id, if (enabled) "enable" else "disable")
            dao.setEnabled(id, enabled, nextTrigger)

            val authorityDao = database.scheduleAuthorityDao()
            val existingAuthority = authorityDao.getAuthorityByAlarmId(id)
            if (existingAuthority != null) {
                val rows = authorityDao.casUpdateToggleAuthority(
                    alarmId = id,
                    instanceToken = existingAuthority.instanceToken,
                    restoreEpoch = existingAuthority.restoreEpoch,
                    expectedRevision = existingAuthority.scheduleRevision,
                    newLifecycle = if (enabled) "LIVE" else "DISABLED",
                    desiredOperation = if (enabled) "SET" else "CANCEL",
                    desiredTriggerMillis = if (enabled) nextTrigger else null
                )
                if (rows == 0) {
                    throw StaleAlarmException("ScheduleAuthority CAS toggle failed for alarm $id: stale token, revision, or epoch")
                }
            }
            if (!enabled) {
                database.scheduleExceptionDao().deleteForAlarm(id)
            }
        }
        coordinator?.invalidateAlarm(id, InvalidationReason.ALARM_TOGGLED)
    }

    suspend fun updateAlarmsEnabledTransaction(alarmIds: List<Long>, enabled: Boolean, triggerTimeCalculator: (Alarm) -> Long) {
        change {
            val authorityDao = database.scheduleAuthorityDao()
            val alarms = alarmIds.mapNotNull { dao.getById(it) }
            for (alarm in alarms) {
                if (alarm.isQuickAlarm) continue
                ensureNoActiveCanonicalSessionInTx(alarm.id, if (enabled) "enable" else "disable")
                val nextTrigger = if (enabled) triggerTimeCalculator(alarm) else 0L
                val updatedAlarm = alarm.copy(isEnabled = enabled, nextTriggerTime = nextTrigger)
                dao.update(updatedAlarm)

                val existingAuthority = authorityDao.getAuthorityByAlarmId(alarm.id)
                if (existingAuthority != null) {
                    val rows = authorityDao.casUpdateToggleAuthority(
                        alarmId = alarm.id,
                        instanceToken = existingAuthority.instanceToken,
                        restoreEpoch = existingAuthority.restoreEpoch,
                        expectedRevision = existingAuthority.scheduleRevision,
                        newLifecycle = if (enabled) "LIVE" else "DISABLED",
                        desiredOperation = if (enabled) "SET" else "CANCEL",
                        desiredTriggerMillis = if (enabled) nextTrigger else null
                    )
                    if (rows == 0) {
                        throw StaleAlarmException("ScheduleAuthority CAS group toggle failed for alarm ${alarm.id}: stale token, revision, or epoch")
                    }
                }
                if (!enabled) {
                    database.scheduleExceptionDao().deleteForAlarm(alarm.id)
                }
            }
        }
        alarmIds.forEach { coordinator?.invalidateAlarm(it, InvalidationReason.ALARM_TOGGLED) }
    }

    suspend fun updateNextTrigger(id: Long, nextTrigger: Long) =
        dao.updateNextTrigger(id, nextTrigger)

    suspend fun casUpdateNextTrigger(id: Long, expectedTrigger: Long, newTrigger: Long): Int =
        dao.casUpdateNextTrigger(id, expectedTrigger, newTrigger)

    suspend fun casDisableOneShot(id: Long, expectedTrigger: Long): Int =
        dao.casDisableOneShot(id, expectedTrigger)

    suspend fun casUpdateNextTriggerWithStrictAuthority(
        id: Long,
        expectedTrigger: Long,
        newTrigger: Long,
        expectedRevision: Long?,
        instanceToken: String?,
        restoreEpoch: Long?,
        definitionRevision: Long?
    ): Int {
        return if (expectedRevision != null && instanceToken != null && restoreEpoch != null && definitionRevision != null) {
            dao.casUpdateNextTriggerWithStrictAuthority(
                id = id,
                expectedTrigger = expectedTrigger,
                newTrigger = newTrigger,
                expectedRevision = expectedRevision,
                instanceToken = instanceToken,
                restoreEpoch = restoreEpoch,
                definitionRevision = definitionRevision
            )
        } else {
            0
        }
    }

    suspend fun casUpdateNextTriggerInitialWithAuthority(
        id: Long,
        newTrigger: Long,
        expectedRevision: Long?,
        instanceToken: String?,
        restoreEpoch: Long?,
        definitionRevision: Long?
    ): Int {
        return if (expectedRevision != null && instanceToken != null && restoreEpoch != null && definitionRevision != null) {
            dao.casUpdateNextTriggerInitialWithAuthority(
                id = id,
                newTrigger = newTrigger,
                expectedRevision = expectedRevision,
                instanceToken = instanceToken,
                restoreEpoch = restoreEpoch,
                definitionRevision = definitionRevision
            )
        } else {
            0
        }
    }

    suspend fun casSetEnabledWithStrictAuthority(
        id: Long,
        enabled: Boolean,
        nextTrigger: Long,
        expectedRevision: Long?,
        instanceToken: String?,
        restoreEpoch: Long?,
        definitionRevision: Long?
    ): Int {
        return if (expectedRevision != null && instanceToken != null && restoreEpoch != null && definitionRevision != null) {
            dao.casSetEnabledWithStrictAuthority(
                id = id,
                enabled = enabled,
                nextTrigger = nextTrigger,
                expectedRevision = expectedRevision,
                instanceToken = instanceToken,
                restoreEpoch = restoreEpoch,
                definitionRevision = definitionRevision
            )
        } else {
            0
        }
    }

    suspend fun nextSortOrder(): Int = dao.maxSortOrder() + AlarmDao.SORT_ORDER_STEP

    suspend fun getAlarmsByGroup(groupName: String): List<Alarm> =
        dao.getAlarmsByGroup(groupName)

    suspend fun updateAlarmsEnabledTransaction(alarms: List<Alarm>) {
        change {
            alarms.forEach { alarm ->
                ensureNoActiveCanonicalSessionInTx(alarm.id, if (alarm.isEnabled) "enable" else "disable")
            }
            dao.updateAlarmsEnabled(alarms)
        }
    }

    suspend fun updateSortOrders(idsInOrder: List<Long>) =
        dao.updateSortOrders(idsInOrder)

    suspend fun restoreAlarmsTransaction(
        alarms: List<Alarm>,
        isReplace: Boolean
    ): List<Long> {
        alarms.forEach { it.requireValidHolidayPolicy() }
        return change {
            val authorityDao = database.scheduleAuthorityDao()
            val issuedDao = database.issuedOccurrenceDao()

            val meta = if (isReplace) {
                val existingMeta = authorityDao.getMetaById(1)
                    ?: throw IllegalStateException("Cannot restore alarms: ScheduleAuthorityMeta missing")
                if (existingMeta.restoreEpoch <= 0L || existingMeta.restoreEpoch == Long.MAX_VALUE) {
                    throw IllegalStateException("Cannot restore alarms: invalid or overflow restoreEpoch ${existingMeta.restoreEpoch}")
                }
                val bumpedRows = authorityDao.incrementRestoreEpoch()
                if (bumpedRows != 1) {
                    throw IllegalStateException("Cannot restore alarms: failed to increment ScheduleAuthorityMeta restoreEpoch (rows=$bumpedRows)")
                }
                val updatedMeta = authorityDao.getMetaById(1)
                    ?: throw IllegalStateException("Cannot restore alarms: ScheduleAuthorityMeta missing after increment")
                if (updatedMeta.restoreEpoch <= 0L) {
                    throw IllegalStateException("Cannot restore alarms: invalid post-increment restoreEpoch ${updatedMeta.restoreEpoch}")
                }
                dao.deleteAll()
                authorityDao.getAllAuthorities().forEach { authorityDao.deleteAuthorityByAlarmId(it.alarmId) }
                issuedDao.deleteAllSlots()
                updatedMeta
            } else {
                val existingMeta = authorityDao.getMetaById(1)
                    ?: throw IllegalStateException("Cannot restore alarms: ScheduleAuthorityMeta missing")
                if (existingMeta.restoreEpoch <= 0L) {
                    throw IllegalStateException("Cannot restore alarms: invalid restoreEpoch ${existingMeta.restoreEpoch}")
                }
                existingMeta
            }

            val savedIds = mutableListOf<Long>()
            for (alarm in alarms) {
                val sanitized = alarm.sanitized()
                if (sanitized.group.isNotBlank()) {
                    groupDao.insert(AlarmGroup(sanitized.group))
                }
                val prepared = if (isReplace) sanitized else sanitized.copy(id = 0L)
                val savedId = dao.insert(prepared)
                savedIds.add(savedId)

                if (!prepared.isQuickAlarm) {
                    issuedDao.deleteSlotByAlarmId(savedId)
                    val currentDefRev = com.sysadmindoc.alarmclock.domain.ScheduleAuthorityBootstrapAdapter.computeDefinitionRevision(prepared.copy(id = savedId))
                    val authority = com.sysadmindoc.alarmclock.data.local.entity.ScheduleAuthority(
                        alarmId = savedId,
                        instanceToken = "auth_${savedId}_gen_${prepared.generation}_${java.util.UUID.randomUUID()}",
                        definitionRevision = currentDefRev,
                        scheduleRevision = prepared.revision.toLong(),
                        lifecycle = if (prepared.isEnabled) "LIVE" else "DISABLED",
                        desiredOperation = if (prepared.isEnabled) "SET" else "CANCEL",
                        desiredTriggerMillis = if (prepared.isEnabled) prepared.nextTriggerTime else null,
                        reconcileState = "RECONCILING",
                        restoreEpoch = meta.restoreEpoch,
                        actionKey = null
                    )
                    authorityDao.insertAuthority(authority)

                    val slot = com.sysadmindoc.alarmclock.data.local.entity.IssueSlot(
                        alarmId = savedId,
                        generationId = prepared.generation.toLong(),
                        currentIssueToken = null
                    )
                    issuedDao.insertSlotInitial(slot)
                }
            }
            savedIds
        }
    }
}
