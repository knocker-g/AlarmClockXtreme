package com.sysadmindoc.alarmclock.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import com.sysadmindoc.alarmclock.data.local.entity.IssueSlot
import com.sysadmindoc.alarmclock.data.local.entity.IssuedOccurrence

@Dao
abstract class IssuedOccurrenceDao {

    @Insert(onConflict = OnConflictStrategy.ABORT)
    abstract suspend fun insertOccurrence(occurrence: IssuedOccurrence): Long

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    abstract suspend fun insertSlotInitial(slot: IssueSlot): Long

    @Query("SELECT * FROM issue_slots WHERE alarmId = :alarmId")
    abstract suspend fun getSlot(alarmId: Long): IssueSlot?

    @Query("DELETE FROM issue_slots WHERE alarmId = :alarmId")
    abstract suspend fun deleteSlotByAlarmId(alarmId: Long)

    @Query("DELETE FROM issue_slots")
    abstract suspend fun deleteAllSlots()

    @Query("SELECT * FROM issued_occurrences WHERE issueToken = :issueToken")
    abstract suspend fun getOccurrence(issueToken: String): IssuedOccurrence?

    @Query("SELECT * FROM issued_occurrences WHERE alarmId = :alarmId AND scheduledAt = :scheduledAt")
    abstract suspend fun getOccurrencesByAlarmAndScheduledAt(alarmId: Long, scheduledAt: Long): List<IssuedOccurrence>

    @Query("SELECT COUNT(*) FROM issued_occurrences WHERE alarmId = :alarmId AND activatedAt IS NOT NULL")
    abstract suspend fun countActivatedOccurrencesForAlarm(alarmId: Long): Int

    @Query("SELECT DISTINCT alarmId FROM issued_occurrences WHERE status IN ('PREPARED', 'ISSUED', 'ADMITTED')")
    abstract suspend fun getAlarmIdsWithActiveOccurrences(): List<Long>

    @Query("SELECT * FROM issued_occurrences WHERE status IN ('PREPARED', 'ISSUED', 'ADMITTED') ORDER BY createdAt ASC")
    abstract suspend fun getActiveOccurrences(): List<IssuedOccurrence>

    /**
     * Narrowed candidate scan for Canonical Snooze Witness Recovery (KNO-162 R3-P5-C2).
     * Excludes activated MAIN_V2 occurrences (activatedAt IS NOT NULL), authority-reserved
     * MAIN_V2 occurrences (definitionRevision != 0), and non-SNOOZE durable intents (e.g. CANCEL),
     * while preserving orphaned SNOOZE witnesses missing their DurableOperationIntent (C1-09).
     */
    @Query(
        """
        SELECT o.* FROM issued_occurrences o
        WHERE o.status IN ('PREPARED', 'ISSUED', 'ADMITTED')
          AND o.activatedAt IS NULL
          AND o.definitionRevision = 0
          AND NOT EXISTS (
              SELECT 1 FROM durable_operation_intent d
              WHERE d.operationToken = o.issueToken
                AND d.operationKind != 'SNOOZE'
          )
        ORDER BY o.createdAt ASC
        """
    )
    abstract suspend fun getActiveCanonicalSnoozeCandidateOccurrences(): List<IssuedOccurrence>

    @Query(
        """
        SELECT * FROM issued_occurrences
        WHERE status IN ('PREPARED', 'ISSUED', 'ADMITTED')
          AND restoreEpoch < :currentRestoreEpoch
        ORDER BY alarmId ASC, generationId ASC
        """
    )
    abstract suspend fun getActiveStaleRestoreOccurrences(currentRestoreEpoch: Long): List<IssuedOccurrence>

    @Query(
        """
        UPDATE issued_occurrences
        SET status = 'REVOKED', updatedAt = :updatedAt
        WHERE issueToken = :issueToken
          AND status = :expectedStatus
          AND status IN ('PREPARED', 'ISSUED', 'ADMITTED')
          AND restoreEpoch < :currentRestoreEpoch
        """
    )
    abstract suspend fun casRevokeStalePreRestoreOccurrence(
        issueToken: String,
        expectedStatus: String,
        currentRestoreEpoch: Long,
        updatedAt: Long = System.currentTimeMillis()
    ): Int

    @Query("UPDATE issued_occurrences SET status = 'ISSUED', activatedAt = :now, updatedAt = :now WHERE issueToken = :issueToken AND status = 'PREPARED'")
    abstract suspend fun casActivateOccurrence(issueToken: String, now: Long): Int

    @Query("SELECT currentIssueToken FROM issue_slots WHERE alarmId = :alarmId")
    abstract suspend fun getSlotCurrentToken(alarmId: Long): String?

    @Query("SELECT instanceToken FROM schedule_authority WHERE alarmId = :alarmId")
    abstract suspend fun getAuthorityInstanceToken(alarmId: Long): String?

    @Query("SELECT restoreEpoch FROM schedule_authority WHERE alarmId = :alarmId")
    abstract suspend fun getAuthorityRestoreEpoch(alarmId: Long): Long?

    @Query("SELECT scheduleRevision FROM schedule_authority WHERE alarmId = :alarmId")
    abstract suspend fun getAuthorityScheduleRevision(alarmId: Long): Long?

    @Query("SELECT definitionRevision FROM schedule_authority WHERE alarmId = :alarmId")
    abstract suspend fun getAuthorityDefinitionRevision(alarmId: Long): Long?

    @Query("SELECT generation FROM alarms WHERE id = :alarmId")
    abstract suspend fun getAlarmGeneration(alarmId: Long): Int?

    @Query("UPDATE issued_occurrences SET status = :newStatus, updatedAt = :updatedAt WHERE issueToken = :issueToken AND status = :expectedStatus")
    abstract suspend fun casUpdateOccurrenceStatus(issueToken: String, expectedStatus: String, newStatus: String, updatedAt: Long): Int

    @Query(
        """
        UPDATE issued_occurrences
        SET status = :newStatus, updatedAt = :now
        WHERE issueToken = :issueToken
          AND status = :expectedStatus
          AND :expectedStatus = 'PREPARED'
          AND :newStatus IN ('REVOKED', 'SUPPRESSED')
          AND alarmId = :alarmId
          AND generationId = :expectedSlotGenId
          AND alarmId IN (
              SELECT alarmId FROM issue_slots
              WHERE alarmId = :alarmId
                AND generationId = :expectedSlotGenId
                AND (currentIssueToken = :expectedOwnerToken OR (currentIssueToken IS NULL AND :expectedOwnerToken IS NULL))
                AND (currentIssueToken IS NULL OR currentIssueToken != :issueToken)
          )
        """
    )
    abstract suspend fun casUpdateNonCurrentOccurrenceStatus(
        issueToken: String,
        expectedStatus: String,
        newStatus: String,
        alarmId: Long,
        expectedSlotGenId: Long,
        expectedOwnerToken: String?,
        now: Long = System.currentTimeMillis()
    ): Int

    @Query("SELECT * FROM issued_occurrences WHERE status IN ('PREPARED', 'SET_FAILED') AND createdAt < :thresholdMs ORDER BY createdAt ASC")
    abstract suspend fun getExpiredOrphanOccurrences(thresholdMs: Long): List<IssuedOccurrence>

    @Query(
        """
        UPDATE issue_slots
        SET currentIssueToken = :newToken, generationId = generationId + 1
        WHERE alarmId = :alarmId
          AND generationId = :expectedGenId
          AND generationId < 9223372036854775807
          AND (currentIssueToken = :expectedToken OR (currentIssueToken IS NULL AND :expectedToken IS NULL))
        """
    )
    abstract suspend fun casIncrementSlotGeneration(
        alarmId: Long,
        expectedGenId: Long,
        expectedToken: String?,
        newToken: String?
    ): Int

    @Query(
        """
        UPDATE issue_slots
        SET currentIssueToken = :newToken
        WHERE alarmId = :alarmId
          AND generationId = :expectedGenId
          AND (currentIssueToken = :expectedToken OR (currentIssueToken IS NULL AND :expectedToken IS NULL))
        """
    )
    abstract suspend fun casUpdateSlotCurrentTokenOnly(
        alarmId: Long,
        expectedGenId: Long,
        expectedToken: String?,
        newToken: String?
    ): Int

    @Query("UPDATE issued_occurrences SET status = 'REVOKED', updatedAt = :updatedAt WHERE alarmId = :alarmId AND status IN ('PREPARED', 'ISSUED')")
    abstract suspend fun revokePendingOccurrencesForAlarm(alarmId: Long, updatedAt: Long): Int

    @Transaction
    open suspend fun reserveIssuedOccurrenceTransaction(
        issueToken: String,
        alarmId: Long,
        scheduledAt: Long,
        fireId: String,
        now: Long = System.currentTimeMillis()
    ): IssuedOccurrence {
        var slot = getSlot(alarmId)
        if (slot == null) {
            insertSlotInitial(IssueSlot(alarmId = alarmId, currentIssueToken = null, generationId = 1L))
            slot = getSlot(alarmId) ?: throw IllegalStateException("Failed to initialize slot for alarm $alarmId")
        }

        if (slot.generationId >= Long.MAX_VALUE - 100L) {
            throw IllegalStateException("Generation ID overflow for alarm $alarmId")
        }

        val nextGenId = slot.generationId + 1L
        val occurrence = IssuedOccurrence(
            issueToken = issueToken,
            alarmId = alarmId,
            scheduledAt = scheduledAt,
            fireId = fireId,
            generationId = nextGenId,
            status = IssuedOccurrence.STATUS_PREPARED,
            outcome = IssuedOccurrence.OUTCOME_PENDING,
            createdAt = now,
            updatedAt = now
        )

        val insertResult = insertOccurrence(occurrence)
        if (insertResult <= 0L) {
            throw IllegalStateException("Failed to insert occurrence $issueToken")
        }

        val casResult = casIncrementSlotGeneration(
            alarmId = alarmId,
            expectedGenId = slot.generationId,
            expectedToken = slot.currentIssueToken,
            newToken = slot.currentIssueToken
        )

        if (casResult != 1) {
            throw IllegalStateException("Slot generation CAS increment failed for alarm $alarmId")
        }

        return occurrence
    }

    suspend fun reserveIssuedOccurrence(
        issueToken: String,
        alarmId: Long,
        scheduledAt: Long,
        fireId: String,
        now: Long = System.currentTimeMillis()
    ): IssuedOccurrence? {
        return try {
            reserveIssuedOccurrenceTransaction(issueToken, alarmId, scheduledAt, fireId, now)
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            null
        }
    }

    @Transaction
    open suspend fun reserveIssuedOccurrenceWithAuthorityTransaction(
        issueToken: String,
        alarmId: Long,
        scheduledAt: Long,
        fireId: String,
        authorityInstanceToken: String,
        restoreEpoch: Long,
        scheduleRevision: Long,
        definitionRevision: Long,
        alarmGeneration: Int,
        baseTriggerTime: Long = scheduledAt,
        now: Long = System.currentTimeMillis()
    ): IssuedOccurrence {
        val dbAuthToken = getAuthorityInstanceToken(alarmId)
            ?: throw IllegalStateException("ScheduleAuthority missing for alarm $alarmId")
        val dbRestoreEpoch = getAuthorityRestoreEpoch(alarmId)
            ?: throw IllegalStateException("ScheduleAuthority restoreEpoch missing for alarm $alarmId")
        val dbScheduleRevision = getAuthorityScheduleRevision(alarmId)
            ?: throw IllegalStateException("ScheduleAuthority scheduleRevision missing for alarm $alarmId")
        val dbDefRevision = getAuthorityDefinitionRevision(alarmId)
            ?: throw IllegalStateException("ScheduleAuthority definitionRevision missing for alarm $alarmId")
        val dbAlarmGeneration = getAlarmGeneration(alarmId)
            ?: throw IllegalStateException("Alarm missing for alarmId $alarmId")

        if (dbAuthToken != authorityInstanceToken ||
            dbRestoreEpoch != restoreEpoch ||
            dbScheduleRevision != scheduleRevision ||
            dbDefRevision != definitionRevision ||
            dbAlarmGeneration != alarmGeneration
        ) {
            throw IllegalStateException("Authority or Alarm witness mismatch with DB truth for alarm $alarmId")
        }

        var slot = getSlot(alarmId)
        if (slot == null) {
            insertSlotInitial(IssueSlot(alarmId = alarmId, currentIssueToken = null, generationId = 1L))
            slot = getSlot(alarmId) ?: throw IllegalStateException("Failed to initialize slot for alarm $alarmId")
        }

        if (slot.generationId >= Long.MAX_VALUE - 100L) {
            throw IllegalStateException("Generation ID overflow for alarm $alarmId")
        }

        val nextGenId = slot.generationId + 1L
        val occurrence = IssuedOccurrence(
            issueToken = issueToken,
            alarmId = alarmId,
            scheduledAt = scheduledAt,
            fireId = fireId,
            generationId = nextGenId,
            status = IssuedOccurrence.STATUS_PREPARED,
            outcome = IssuedOccurrence.OUTCOME_PENDING,
            createdAt = now,
            updatedAt = now,
            baseTriggerTime = baseTriggerTime,
            alarmGeneration = alarmGeneration,
            authorityInstanceToken = authorityInstanceToken,
            restoreEpoch = restoreEpoch,
            scheduleRevision = scheduleRevision,
            definitionRevision = definitionRevision
        )

        val insertResult = insertOccurrence(occurrence)
        if (insertResult <= 0L) {
            throw IllegalStateException("Failed to insert occurrence $issueToken")
        }

        val casResult = casIncrementSlotGeneration(
            alarmId = alarmId,
            expectedGenId = slot.generationId,
            expectedToken = slot.currentIssueToken,
            newToken = slot.currentIssueToken
        )

        if (casResult != 1) {
            throw IllegalStateException("Slot generation CAS increment failed for alarm $alarmId")
        }

        return occurrence
    }

    suspend fun reserveIssuedOccurrenceWithAuthority(
        issueToken: String,
        alarmId: Long,
        scheduledAt: Long,
        fireId: String,
        authorityInstanceToken: String,
        restoreEpoch: Long,
        scheduleRevision: Long,
        definitionRevision: Long,
        alarmGeneration: Int,
        baseTriggerTime: Long = scheduledAt,
        now: Long = System.currentTimeMillis()
    ): IssuedOccurrence? {
        return try {
            reserveIssuedOccurrenceWithAuthorityTransaction(
                issueToken = issueToken,
                alarmId = alarmId,
                scheduledAt = scheduledAt,
                fireId = fireId,
                authorityInstanceToken = authorityInstanceToken,
                restoreEpoch = restoreEpoch,
                scheduleRevision = scheduleRevision,
                definitionRevision = definitionRevision,
                alarmGeneration = alarmGeneration,
                baseTriggerTime = baseTriggerTime,
                now = now
            )
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            null
        }
    }

    @Query(
        """
        UPDATE issued_occurrences
        SET recoveryLeaseToken = :leaseToken, recoveryLeaseExpiresAt = :expiresAt, updatedAt = :now
        WHERE issueToken = :issueToken
          AND alarmId = :alarmId
          AND scheduledAt = :scheduledAt
          AND fireId = :fireId
          AND status = 'ISSUED'
          AND outcome = 'PENDING'
          AND activatedAt IS NOT NULL
          AND (recoveryLeaseToken IS NULL OR recoveryLeaseExpiresAt < :now)
          AND issueToken = (SELECT currentIssueToken FROM issue_slots WHERE alarmId = :alarmId)
        """
    )
    abstract suspend fun claimFallbackLease(
        issueToken: String,
        alarmId: Long,
        scheduledAt: Long,
        fireId: String,
        leaseToken: String,
        expiresAt: Long,
        now: Long = System.currentTimeMillis()
    ): Int

    @Query(
        """
        UPDATE issued_occurrences
        SET outcome = 'POSTED', status = 'ADMITTED', recoveryLeaseToken = NULL, recoveryLeaseExpiresAt = NULL, updatedAt = :now
        WHERE issueToken = :issueToken
          AND recoveryLeaseToken = :leaseToken
          AND status = 'ISSUED'
          AND activatedAt IS NOT NULL
          AND issueToken = (SELECT currentIssueToken FROM issue_slots WHERE alarmId = (SELECT alarmId FROM issued_occurrences WHERE issueToken = :issueToken))
        """
    )
    abstract suspend fun acknowledgeFallbackPosted(
        issueToken: String,
        leaseToken: String,
        now: Long = System.currentTimeMillis()
    ): Int

    @Query(
        """
        UPDATE issued_occurrences
        SET recoveryLeaseToken = NULL, recoveryLeaseExpiresAt = NULL, updatedAt = :now
        WHERE issueToken = :issueToken
          AND recoveryLeaseToken = :leaseToken
        """
    )
    abstract suspend fun releaseFallbackLeaseOnFailure(
        issueToken: String,
        leaseToken: String,
        now: Long = System.currentTimeMillis()
    ): Int

    @Query(
        """
        UPDATE issued_occurrences
        SET outcome = 'FAILED', recoveryLeaseToken = NULL, recoveryLeaseExpiresAt = NULL, updatedAt = :now
        WHERE issueToken = :issueToken
          AND recoveryLeaseToken = :leaseToken
        """
    )
    abstract suspend fun markFallbackFailed(
        issueToken: String,
        leaseToken: String,
        now: Long = System.currentTimeMillis()
    ): Int

    suspend fun evaluateActiveOccurrenceAdmission(
        issueToken: String,
        expectedAlarmId: Long = -1L,
        expectedScheduledAt: Long = -1L,
        expectedFireId: String = ""
    ): Boolean {
        val occurrence = getOccurrence(issueToken) ?: return false
        val slot = getSlot(occurrence.alarmId) ?: return false

        if (expectedAlarmId > 0L && occurrence.alarmId != expectedAlarmId) return false
        if (expectedScheduledAt > 0L && occurrence.scheduledAt != expectedScheduledAt) return false
        if (expectedFireId.isNotBlank() && occurrence.fireId != expectedFireId) return false

        return (occurrence.status == IssuedOccurrence.STATUS_ISSUED || occurrence.status == IssuedOccurrence.STATUS_ADMITTED) &&
            slot.currentIssueToken == issueToken &&
            occurrence.generationId <= slot.generationId
    }

    @Transaction
    open suspend fun activateIssuedOccurrenceTransaction(
        issueToken: String,
        now: Long = System.currentTimeMillis()
    ) {
        val occurrence = getOccurrence(issueToken)
            ?: throw IllegalStateException("Occurrence $issueToken not found")

        if (occurrence.status != IssuedOccurrence.STATUS_PREPARED) {
            throw IllegalStateException("Occurrence $issueToken status is ${occurrence.status}, expected PREPARED")
        }

        val slot = getSlot(occurrence.alarmId)
            ?: throw IllegalStateException("Slot for alarm ${occurrence.alarmId} not found")

        if (slot.generationId != occurrence.generationId) {
            throw IllegalStateException("Slot generation ${slot.generationId} mismatch with occurrence generation ${occurrence.generationId}")
        }

        val previousToken = slot.currentIssueToken

        // Step 1: Promote B PREPARED -> ISSUED and record immutable activatedAt
        val statusCas = casActivateOccurrence(
            issueToken = issueToken,
            now = now
        )
        if (statusCas != 1) {
            throw IllegalStateException("Occurrence status update CAS failed")
        }

        // Step 2: Revoke previous active occurrence A (if any and status is ISSUED)
        if (previousToken != null && previousToken != issueToken) {
            val previousOcc = getOccurrence(previousToken)
                ?: throw IllegalStateException("Previous active occurrence record $previousToken missing in DB")

            if (previousOcc.status == IssuedOccurrence.STATUS_ISSUED) {
                val revokeCas = casUpdateOccurrenceStatus(
                    issueToken = previousToken,
                    expectedStatus = IssuedOccurrence.STATUS_ISSUED,
                    newStatus = IssuedOccurrence.STATUS_REVOKED,
                    updatedAt = now
                )
                if (revokeCas != 1) {
                    throw IllegalStateException("Failed to revoke previous active occurrence $previousToken")
                }
            }
        }

        // Step 3: Update active slot token to issueToken_B
        val slotCas = casUpdateSlotCurrentTokenOnly(
            alarmId = occurrence.alarmId,
            expectedGenId = slot.generationId,
            expectedToken = previousToken,
            newToken = issueToken
        )
        if (slotCas != 1) {
            throw IllegalStateException("Slot token update CAS failed")
        }
    }

    suspend fun activateIssuedOccurrence(
        issueToken: String,
        now: Long = System.currentTimeMillis()
    ): Boolean {
        return try {
            activateIssuedOccurrenceTransaction(issueToken, now)
            true
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            false
        }
    }

    @Transaction
    open suspend fun revokeIssuedOccurrenceTransaction(
        alarmId: Long,
        now: Long = System.currentTimeMillis()
    ) {
        val slot = getSlot(alarmId) ?: throw IllegalStateException("Slot for alarm $alarmId not found")
        val currentToken = slot.currentIssueToken

        val slotCas = casIncrementSlotGeneration(
            alarmId = alarmId,
            expectedGenId = slot.generationId,
            expectedToken = currentToken,
            newToken = null
        )
        if (slotCas != 1) {
            throw IllegalStateException("Slot revocation CAS failed")
        }

        revokePendingOccurrencesForAlarm(alarmId = alarmId, updatedAt = now)
    }

    suspend fun revokeIssuedOccurrence(
        alarmId: Long,
        now: Long = System.currentTimeMillis()
    ): Boolean {
        return try {
            revokeIssuedOccurrenceTransaction(alarmId, now)
            true
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            false
        }
    }
}
