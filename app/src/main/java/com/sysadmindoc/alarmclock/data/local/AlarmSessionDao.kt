package com.sysadmindoc.alarmclock.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import com.sysadmindoc.alarmclock.data.local.entity.AlarmAdmissionTombstoneEntity
import com.sysadmindoc.alarmclock.data.local.entity.AlarmSessionEntity
import com.sysadmindoc.alarmclock.data.local.entity.SessionSequenceGeneratorEntity

class SequenceOverflowException(message: String) : RuntimeException(message)

class StaleReconcileRollbackException(val reason: String) : RuntimeException(reason)

sealed class ReconcileForegroundSegmentResult {
    data class Applied(val session: AlarmSessionEntity) : ReconcileForegroundSegmentResult()
    data class Rejected(val reason: String) : ReconcileForegroundSegmentResult()
}

enum class ForegroundCasUpdateStatus {
    UPDATED,
    SESSION_NOT_FOUND,
    TERMINAL_IMMUTABLE,
    UPPER_SESSION_UNKNOWN_OR_QUARANTINE,
    NON_FOREGROUND_OWNER_REJECTED,
    WATERMARK_MISMATCH,
    CAS_CONFLICT
}

@Dao
abstract class AlarmSessionDao {

    @Insert(onConflict = OnConflictStrategy.ABORT)
    abstract suspend fun insertAdmissionTombstone(tombstone: AlarmAdmissionTombstoneEntity): Long

    @Insert(onConflict = OnConflictStrategy.ABORT)
    abstract suspend fun insertSession(session: AlarmSessionEntity): Long

    @Query("SELECT lastAllocatedSequence FROM session_sequence_generator WHERE id = 1")
    abstract suspend fun getLastSequence(): Long?

    @Query("SELECT MAX(creationSequence) FROM alarm_sessions")
    abstract suspend fun getMaxSessionCreationSequence(): Long?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun updateSequenceGenerator(generator: SessionSequenceGeneratorEntity)

    @Transaction
    open suspend fun allocateSequenceAndInsertSession(
        session: AlarmSessionEntity,
        tombstone: AlarmAdmissionTombstoneEntity
    ): Long {
        insertAdmissionTombstone(tombstone) // Throws SQLiteConstraintException on duplicate admissionKey
        val currentSeq = getLastSequence() ?: 0L
        if (currentSeq == Long.MAX_VALUE) {
            throw SequenceOverflowException("Session sequence counter overflow")
        }
        val nextSeq = currentSeq + 1L
        updateSequenceGenerator(SessionSequenceGeneratorEntity(1, nextSeq))
        if (session.sessionState == "FIRING") {
            val nonCompletedDesc = getNonCompletedSessionsDesc()
            for (other in nonCompletedDesc) {
                if (other.sessionId == session.sessionId) continue
                if (other.fgTimerState == "RUNNING" || other.fgTimerState == "PAUSED_CHALLENGE") {
                    val (newAccumulated, newTimerState) = if (other.fgTimerState == "RUNNING") {
                        if (session.bootCount > 0L &&
                            session.createdElapsedRealtimeMs >= 0L &&
                            other.fgSegmentStartElapsedMs >= 0L &&
                            other.fgSegmentBootCount == session.bootCount &&
                            session.createdElapsedRealtimeMs >= other.fgSegmentStartElapsedMs
                        ) {
                            val delta = (session.createdElapsedRealtimeMs - other.fgSegmentStartElapsedMs).coerceAtLeast(0L)
                            (other.fgAccumulatedElapsedMs + delta) to "PAUSED_BG"
                        } else {
                            other.fgAccumulatedElapsedMs to "UNCERTAIN"
                        }
                    } else {
                        other.fgAccumulatedElapsedMs to "PAUSED_BG"
                    }
                    updateForegroundTimerSegmentOnly(
                        sessionId = other.sessionId,
                        expectedVersion = other.sessionVersion,
                        expectedState = other.sessionState,
                        expectedFgTimerState = other.fgTimerState,
                        expectedFgAccumulatedElapsedMs = other.fgAccumulatedElapsedMs,
                        expectedFgSegmentStartElapsedMs = other.fgSegmentStartElapsedMs,
                        expectedFgSegmentBootCount = other.fgSegmentBootCount,
                        updatedAtEpochMs = session.createdAtEpochMs,
                        fgAccumulatedElapsedMs = newAccumulated,
                        fgSegmentStartElapsedMs = -1L,
                        fgSegmentBootCount = -1L,
                        fgTimerState = newTimerState
                    )
                }
            }
        }
        val sequencedSession = session.copy(creationSequence = nextSeq)
        return insertSession(sequencedSession)
    }

    @Query("SELECT * FROM alarm_sessions WHERE sessionId = :sessionId")
    abstract suspend fun getSessionById(sessionId: String): AlarmSessionEntity?

    @Query("SELECT * FROM alarm_admission_tombstones WHERE admissionKey = :admissionKey")
    abstract suspend fun getTombstoneByAdmissionKey(admissionKey: String): AlarmAdmissionTombstoneEntity?

    @Query("SELECT * FROM alarm_sessions WHERE sessionState IN ('FIRING', 'SNOOZED', 'WAKE_CHECK_WAITING', 'WAKE_CHECK_ACTIVE') ORDER BY creationSequence ASC")
    abstract suspend fun getActiveSessions(): List<AlarmSessionEntity>

    @Query("SELECT * FROM alarm_sessions WHERE sessionState IN ('FIRING', 'SNOOZED', 'WAKE_CHECK_WAITING', 'WAKE_CHECK_ACTIVE') ORDER BY creationSequence DESC")
    abstract suspend fun getActiveSessionsDesc(): List<AlarmSessionEntity>

    @Query("SELECT * FROM alarm_sessions WHERE sessionState != 'COMPLETED' ORDER BY creationSequence DESC")
    abstract suspend fun getNonCompletedSessionsDesc(): List<AlarmSessionEntity>

    @Query("SELECT * FROM alarm_sessions WHERE alarmId = :alarmId AND sessionState IN ('FIRING', 'SNOOZED', 'WAKE_CHECK_WAITING', 'WAKE_CHECK_ACTIVE') ORDER BY creationSequence ASC")
    abstract suspend fun getActiveSessionsForAlarm(alarmId: Long): List<AlarmSessionEntity>

    @Query("SELECT DISTINCT alarmId FROM alarm_sessions WHERE sessionState IN ('FIRING', 'SNOOZED', 'WAKE_CHECK_WAITING', 'WAKE_CHECK_ACTIVE')")
    abstract fun observeActiveAlarmIds(): kotlinx.coroutines.flow.Flow<List<Long>>

    @Query("SELECT * FROM alarm_sessions WHERE alarmId = :alarmId ORDER BY creationSequence DESC LIMIT 1")
    abstract suspend fun getLatestSessionForAlarm(alarmId: Long): AlarmSessionEntity?

    @Query("SELECT * FROM alarm_sessions WHERE fireId = :fireId ORDER BY creationSequence DESC LIMIT 1")
    abstract suspend fun getLatestSessionForFireId(fireId: String): AlarmSessionEntity?

    @Query("""
        UPDATE alarm_sessions
        SET sessionState = :newState,
            sessionVersion = sessionVersion + 1,
            snoozeCount = :snoozeCount,
            refireEpochMs = :refireEpochMs,
            challengeUnlocked = :challengeUnlocked,
            updatedAtEpochMs = :updatedAtEpochMs,
            completedAtEpochMs = :completedAtEpochMs,
            terminalReason = :terminalReason
        WHERE sessionId = :sessionId
          AND sessionVersion = :expectedVersion
          AND sessionState = :expectedState
          AND admissionKey = :expectedAdmissionKey
          AND generation = :expectedGeneration
          AND revision = :expectedRevision
          AND sessionState NOT IN ('COMPLETED')
    """)
    abstract suspend fun casUpdateSessionState(
        sessionId: String,
        expectedVersion: Long,
        expectedState: String,
        expectedAdmissionKey: String,
        expectedGeneration: Int,
        expectedRevision: Int,
        newState: String,
        snoozeCount: Int,
        refireEpochMs: Long,
        challengeUnlocked: Boolean,
        updatedAtEpochMs: Long,
        completedAtEpochMs: Long?,
        terminalReason: String?
    ): Int

    @Query("""
        UPDATE alarm_sessions
        SET sessionState = :newState,
            sessionVersion = sessionVersion + 1,
            snoozeCount = :snoozeCount,
            refireEpochMs = :refireEpochMs,
            challengeUnlocked = :challengeUnlocked,
            updatedAtEpochMs = :updatedAtEpochMs,
            completedAtEpochMs = :completedAtEpochMs,
            terminalReason = :terminalReason,
            fgAccumulatedElapsedMs = :fgAccumulatedElapsedMs,
            fgSegmentStartElapsedMs = :fgSegmentStartElapsedMs,
            fgSegmentBootCount = :fgSegmentBootCount,
            fgTimerState = :fgTimerState,
            wakeCheckDeadlineElapsedMs = :wakeCheckDeadlineElapsedMs,
            wakeCheckDeadlineEpochMs = :wakeCheckDeadlineEpochMs,
            wakeCheckBootCount = :wakeCheckBootCount
        WHERE sessionId = :sessionId
          AND sessionVersion = :expectedVersion
          AND sessionState = :expectedState
          AND admissionKey = :expectedAdmissionKey
          AND generation = :expectedGeneration
          AND revision = :expectedRevision
          AND fgTimerState = :expectedFgTimerState
          AND fgAccumulatedElapsedMs = :expectedFgAccumulatedElapsedMs
          AND fgSegmentStartElapsedMs = :expectedFgSegmentStartElapsedMs
          AND fgSegmentBootCount = :expectedFgSegmentBootCount
          AND sessionState NOT IN ('COMPLETED')
    """)
    abstract suspend fun casUpdateSessionStateWithTimer(
        sessionId: String,
        expectedVersion: Long,
        expectedState: String,
        expectedAdmissionKey: String,
        expectedGeneration: Int,
        expectedRevision: Int,
        expectedFgTimerState: String,
        expectedFgAccumulatedElapsedMs: Long,
        expectedFgSegmentStartElapsedMs: Long,
        expectedFgSegmentBootCount: Long,
        newState: String,
        snoozeCount: Int,
        refireEpochMs: Long,
        challengeUnlocked: Boolean,
        updatedAtEpochMs: Long,
        completedAtEpochMs: Long?,
        terminalReason: String?,
        fgAccumulatedElapsedMs: Long,
        fgSegmentStartElapsedMs: Long,
        fgSegmentBootCount: Long,
        fgTimerState: String,
        wakeCheckDeadlineElapsedMs: Long,
        wakeCheckDeadlineEpochMs: Long,
        wakeCheckBootCount: Long
    ): Int

    @Transaction
    open suspend fun casUpdateSessionStateIfForegroundOwner(
        sessionId: String,
        expectedVersion: Long,
        expectedState: String,
        expectedAdmissionKey: String,
        expectedGeneration: Int,
        expectedRevision: Int,
        expectedFgTimerState: String,
        expectedFgAccumulatedElapsedMs: Long,
        expectedFgSegmentStartElapsedMs: Long,
        expectedFgSegmentBootCount: Long,
        newState: String,
        snoozeCount: Int,
        refireEpochMs: Long,
        challengeUnlocked: Boolean,
        updatedAtEpochMs: Long,
        completedAtEpochMs: Long?,
        terminalReason: String?,
        fgAccumulatedElapsedMs: Long,
        fgSegmentStartElapsedMs: Long,
        fgSegmentBootCount: Long,
        fgTimerState: String,
        wakeCheckDeadlineElapsedMs: Long,
        wakeCheckDeadlineEpochMs: Long,
        wakeCheckBootCount: Long,
        expectedWatermark: Long? = null
    ): ForegroundCasUpdateStatus {
        val target = getSessionById(sessionId) ?: return ForegroundCasUpdateStatus.SESSION_NOT_FOUND
        if (target.sessionState == "COMPLETED") {
            return ForegroundCasUpdateStatus.TERMINAL_IMMUTABLE
        }
        val nonCompletedDesc = getNonCompletedSessionsDesc()
        val seenSequences = HashSet<Long>(nonCompletedDesc.size)
        for (candidate in nonCompletedDesc) {
            if (candidate.creationSequence <= 0L ||
                !seenSequences.add(candidate.creationSequence) ||
                candidate.bootCount <= 0L ||
                (candidate.creationSequence >= target.creationSequence &&
                    candidate.sessionState !in NON_TERMINAL_STATES)
            ) {
                return ForegroundCasUpdateStatus.UPPER_SESSION_UNKNOWN_OR_QUARANTINE
            }
        }
        val foregroundSession = nonCompletedDesc.firstOrNull()
        if (foregroundSession == null || foregroundSession.sessionId != target.sessionId) {
            return ForegroundCasUpdateStatus.NON_FOREGROUND_OWNER_REJECTED
        }
        if (expectedWatermark != null) {
            val lastSeq = getLastSequence() ?: 0L
            val maxCreationSeq = getMaxSessionCreationSequence() ?: 0L
            val currentWatermark = maxOf(lastSeq, maxCreationSeq)
            if (currentWatermark != expectedWatermark) {
                return ForegroundCasUpdateStatus.WATERMARK_MISMATCH
            }
        }
        val updatedRows = casUpdateSessionStateWithTimer(
            sessionId = sessionId,
            expectedVersion = expectedVersion,
            expectedState = expectedState,
            expectedAdmissionKey = expectedAdmissionKey,
            expectedGeneration = expectedGeneration,
            expectedRevision = expectedRevision,
            expectedFgTimerState = expectedFgTimerState,
            expectedFgAccumulatedElapsedMs = expectedFgAccumulatedElapsedMs,
            expectedFgSegmentStartElapsedMs = expectedFgSegmentStartElapsedMs,
            expectedFgSegmentBootCount = expectedFgSegmentBootCount,
            newState = newState,
            snoozeCount = snoozeCount,
            refireEpochMs = refireEpochMs,
            challengeUnlocked = challengeUnlocked,
            updatedAtEpochMs = updatedAtEpochMs,
            completedAtEpochMs = completedAtEpochMs,
            terminalReason = terminalReason,
            fgAccumulatedElapsedMs = fgAccumulatedElapsedMs,
            fgSegmentStartElapsedMs = fgSegmentStartElapsedMs,
            fgSegmentBootCount = fgSegmentBootCount,
            fgTimerState = fgTimerState,
            wakeCheckDeadlineElapsedMs = wakeCheckDeadlineElapsedMs,
            wakeCheckDeadlineEpochMs = wakeCheckDeadlineEpochMs,
            wakeCheckBootCount = wakeCheckBootCount
        )
        return if (updatedRows > 0) {
            ForegroundCasUpdateStatus.UPDATED
        } else {
            ForegroundCasUpdateStatus.CAS_CONFLICT
        }
    }

    @Query("""
        UPDATE alarm_sessions
        SET sessionState = :newState,
            sessionVersion = sessionVersion + 1,
            snoozeCount = :snoozeCount,
            refireEpochMs = :refireEpochMs,
            challengeUnlocked = :challengeUnlocked,
            updatedAtEpochMs = :updatedAtEpochMs,
            completedAtEpochMs = :completedAtEpochMs,
            terminalReason = :terminalReason,
            fgAccumulatedElapsedMs = :fgAccumulatedElapsedMs,
            fgSegmentStartElapsedMs = :fgSegmentStartElapsedMs,
            fgSegmentBootCount = :fgSegmentBootCount,
            fgTimerState = :fgTimerState,
            wakeCheckDeadlineElapsedMs = :wakeCheckDeadlineElapsedMs,
            wakeCheckDeadlineEpochMs = :wakeCheckDeadlineEpochMs,
            wakeCheckBootCount = :wakeCheckBootCount,
            configurationSnapshotJson = :newConfigurationSnapshotJson
        WHERE sessionId = :sessionId
          AND sessionVersion = :expectedVersion
          AND sessionState = :expectedState
          AND admissionKey = :expectedAdmissionKey
          AND generation = :expectedGeneration
          AND revision = :expectedRevision
          AND fgTimerState = :expectedFgTimerState
          AND fgAccumulatedElapsedMs = :expectedFgAccumulatedElapsedMs
          AND fgSegmentStartElapsedMs = :expectedFgSegmentStartElapsedMs
          AND fgSegmentBootCount = :expectedFgSegmentBootCount
          AND configurationSnapshotJson = :expectedConfigurationSnapshotJson
          AND sessionState NOT IN ('COMPLETED')
    """)
    abstract suspend fun casUpdateSessionStateWithTimerAndSnapshot(
        sessionId: String,
        expectedVersion: Long,
        expectedState: String,
        expectedAdmissionKey: String,
        expectedGeneration: Int,
        expectedRevision: Int,
        expectedFgTimerState: String,
        expectedFgAccumulatedElapsedMs: Long,
        expectedFgSegmentStartElapsedMs: Long,
        expectedFgSegmentBootCount: Long,
        expectedConfigurationSnapshotJson: String,
        newState: String,
        snoozeCount: Int,
        refireEpochMs: Long,
        challengeUnlocked: Boolean,
        updatedAtEpochMs: Long,
        completedAtEpochMs: Long?,
        terminalReason: String?,
        fgAccumulatedElapsedMs: Long,
        fgSegmentStartElapsedMs: Long,
        fgSegmentBootCount: Long,
        fgTimerState: String,
        wakeCheckDeadlineElapsedMs: Long,
        wakeCheckDeadlineEpochMs: Long,
        wakeCheckBootCount: Long,
        newConfigurationSnapshotJson: String
    ): Int

    @Transaction
    open suspend fun casUpdateSessionStateIfForegroundOwnerWithSnapshot(
        sessionId: String,
        expectedVersion: Long,
        expectedState: String,
        expectedAdmissionKey: String,
        expectedGeneration: Int,
        expectedRevision: Int,
        expectedFgTimerState: String,
        expectedFgAccumulatedElapsedMs: Long,
        expectedFgSegmentStartElapsedMs: Long,
        expectedFgSegmentBootCount: Long,
        expectedConfigurationSnapshotJson: String,
        newState: String,
        snoozeCount: Int,
        refireEpochMs: Long,
        challengeUnlocked: Boolean,
        updatedAtEpochMs: Long,
        completedAtEpochMs: Long?,
        terminalReason: String?,
        fgAccumulatedElapsedMs: Long,
        fgSegmentStartElapsedMs: Long,
        fgSegmentBootCount: Long,
        fgTimerState: String,
        wakeCheckDeadlineElapsedMs: Long,
        wakeCheckDeadlineEpochMs: Long,
        wakeCheckBootCount: Long,
        newConfigurationSnapshotJson: String,
        expectedWatermark: Long? = null
    ): ForegroundCasUpdateStatus {
        val target = getSessionById(sessionId) ?: return ForegroundCasUpdateStatus.SESSION_NOT_FOUND
        if (target.sessionState == "COMPLETED") {
            return ForegroundCasUpdateStatus.TERMINAL_IMMUTABLE
        }
        val nonCompletedDesc = getNonCompletedSessionsDesc()
        val seenSequences = HashSet<Long>(nonCompletedDesc.size)
        for (candidate in nonCompletedDesc) {
            if (candidate.creationSequence <= 0L ||
                !seenSequences.add(candidate.creationSequence) ||
                candidate.bootCount <= 0L ||
                (candidate.creationSequence >= target.creationSequence &&
                    candidate.sessionState !in NON_TERMINAL_STATES)
            ) {
                return ForegroundCasUpdateStatus.UPPER_SESSION_UNKNOWN_OR_QUARANTINE
            }
        }
        val foregroundSession = nonCompletedDesc.firstOrNull()
        if (foregroundSession == null || foregroundSession.sessionId != target.sessionId) {
            return ForegroundCasUpdateStatus.NON_FOREGROUND_OWNER_REJECTED
        }
        if (expectedWatermark != null) {
            val lastSeq = getLastSequence() ?: 0L
            val maxCreationSeq = getMaxSessionCreationSequence() ?: 0L
            val currentWatermark = maxOf(lastSeq, maxCreationSeq)
            if (currentWatermark != expectedWatermark) {
                return ForegroundCasUpdateStatus.WATERMARK_MISMATCH
            }
        }
        val updatedRows = casUpdateSessionStateWithTimerAndSnapshot(
            sessionId = sessionId,
            expectedVersion = expectedVersion,
            expectedState = expectedState,
            expectedAdmissionKey = expectedAdmissionKey,
            expectedGeneration = expectedGeneration,
            expectedRevision = expectedRevision,
            expectedFgTimerState = expectedFgTimerState,
            expectedFgAccumulatedElapsedMs = expectedFgAccumulatedElapsedMs,
            expectedFgSegmentStartElapsedMs = expectedFgSegmentStartElapsedMs,
            expectedFgSegmentBootCount = expectedFgSegmentBootCount,
            expectedConfigurationSnapshotJson = expectedConfigurationSnapshotJson,
            newState = newState,
            snoozeCount = snoozeCount,
            refireEpochMs = refireEpochMs,
            challengeUnlocked = challengeUnlocked,
            updatedAtEpochMs = updatedAtEpochMs,
            completedAtEpochMs = completedAtEpochMs,
            terminalReason = terminalReason,
            fgAccumulatedElapsedMs = fgAccumulatedElapsedMs,
            fgSegmentStartElapsedMs = fgSegmentStartElapsedMs,
            fgSegmentBootCount = fgSegmentBootCount,
            fgTimerState = fgTimerState,
            wakeCheckDeadlineElapsedMs = wakeCheckDeadlineElapsedMs,
            wakeCheckDeadlineEpochMs = wakeCheckDeadlineEpochMs,
            wakeCheckBootCount = wakeCheckBootCount,
            newConfigurationSnapshotJson = newConfigurationSnapshotJson
        )
        return if (updatedRows > 0) {
            ForegroundCasUpdateStatus.UPDATED
        } else {
            ForegroundCasUpdateStatus.CAS_CONFLICT
        }
    }

    @Query("""
        UPDATE alarm_sessions
        SET configurationSnapshotJson = :newConfigurationSnapshotJson,
            sessionVersion = sessionVersion + 1,
            updatedAtEpochMs = :updatedAtEpochMs
        WHERE sessionId = :sessionId
          AND sessionVersion = :expectedVersion
          AND sessionState = :expectedState
          AND admissionKey = :expectedAdmissionKey
          AND generation = :expectedGeneration
          AND revision = :expectedRevision
          AND configurationSnapshotJson = :expectedConfigurationSnapshotJson
    """)
    abstract suspend fun casPruneUnlockedClaimBindings(
        sessionId: String,
        expectedVersion: Long,
        expectedState: String,
        expectedAdmissionKey: String,
        expectedGeneration: Int,
        expectedRevision: Int,
        expectedConfigurationSnapshotJson: String,
        newConfigurationSnapshotJson: String,
        updatedAtEpochMs: Long
    ): Int

    @Query("""
        UPDATE alarm_sessions
        SET updatedAtEpochMs = :updatedAtEpochMs,
            fgAccumulatedElapsedMs = :fgAccumulatedElapsedMs,
            fgSegmentStartElapsedMs = :fgSegmentStartElapsedMs,
            fgSegmentBootCount = :fgSegmentBootCount,
            fgTimerState = :fgTimerState
        WHERE sessionId = :sessionId
          AND sessionVersion = :expectedVersion
          AND sessionState = :expectedState
          AND fgTimerState = :expectedFgTimerState
          AND fgAccumulatedElapsedMs = :expectedFgAccumulatedElapsedMs
          AND fgSegmentStartElapsedMs = :expectedFgSegmentStartElapsedMs
          AND fgSegmentBootCount = :expectedFgSegmentBootCount
          AND sessionState NOT IN ('COMPLETED')
    """)
    abstract suspend fun updateForegroundTimerSegmentOnly(
        sessionId: String,
        expectedVersion: Long,
        expectedState: String,
        expectedFgTimerState: String,
        expectedFgAccumulatedElapsedMs: Long,
        expectedFgSegmentStartElapsedMs: Long,
        expectedFgSegmentBootCount: Long,
        updatedAtEpochMs: Long,
        fgAccumulatedElapsedMs: Long,
        fgSegmentStartElapsedMs: Long,
        fgSegmentBootCount: Long,
        fgTimerState: String
    ): Int

    @Transaction
    open suspend fun reconcileForegroundSegmentOnElection(
        electedSessionId: String,
        elapsedRealtimeMs: Long,
        bootCount: Long,
        wallClockMs: Long,
        resumePausedChallenge: Boolean = false,
        expectedWatermark: Long? = null,
        expectedElectedVersion: Long? = null,
        expectedElectedState: String? = null,
        expectedElectedFgTimerState: String? = null,
        expectedElectedAccumulatedElapsedMs: Long? = null,
        expectedElectedSegmentStartElapsedMs: Long? = null,
        expectedElectedSegmentBootCount: Long? = null
    ): ReconcileForegroundSegmentResult {
        if (bootCount <= 0L || elapsedRealtimeMs < 0L) {
            return ReconcileForegroundSegmentResult.Rejected("UNKNOWN_CLOCK_OR_BOOT")
        }
        if (expectedWatermark != null) {
            val lastSeq = getLastSequence() ?: 0L
            val maxCreationSeq = getMaxSessionCreationSequence() ?: 0L
            val currentWatermark = maxOf(lastSeq, maxCreationSeq)
            if (currentWatermark != expectedWatermark) {
                return ReconcileForegroundSegmentResult.Rejected("WATERMARK_MISMATCH")
            }
        }
        val nonCompletedDesc = getNonCompletedSessionsDesc()
        val seenSequences = HashSet<Long>(nonCompletedDesc.size)
        for (candidate in nonCompletedDesc) {
            if (candidate.creationSequence <= 0L ||
                !seenSequences.add(candidate.creationSequence) ||
                candidate.bootCount <= 0L ||
                candidate.sessionState !in NON_TERMINAL_STATES
            ) {
                return ReconcileForegroundSegmentResult.Rejected("UPPER_SESSION_UNKNOWN_OR_QUARANTINE")
            }
        }
        val currentFg = nonCompletedDesc.firstOrNull()
        if (currentFg == null || currentFg.sessionId != electedSessionId) {
            return ReconcileForegroundSegmentResult.Rejected("NON_FOREGROUND_OWNER_REJECTED")
        }
        if ((expectedElectedVersion != null && currentFg.sessionVersion != expectedElectedVersion) ||
            (expectedElectedState != null && currentFg.sessionState != expectedElectedState) ||
            (expectedElectedFgTimerState != null && currentFg.fgTimerState != expectedElectedFgTimerState) ||
            (expectedElectedAccumulatedElapsedMs != null && currentFg.fgAccumulatedElapsedMs != expectedElectedAccumulatedElapsedMs) ||
            (expectedElectedSegmentStartElapsedMs != null && currentFg.fgSegmentStartElapsedMs != expectedElectedSegmentStartElapsedMs) ||
            (expectedElectedSegmentBootCount != null && currentFg.fgSegmentBootCount != expectedElectedSegmentBootCount)
        ) {
            return ReconcileForegroundSegmentResult.Rejected("ELECTED_STATE_CONFLICT")
        }

        for (other in nonCompletedDesc) {
            if (other.sessionId == electedSessionId) continue
            if (other.fgTimerState == "RUNNING" || other.fgTimerState == "PAUSED_CHALLENGE") {
                val (newAccumulated, newTimerState) = if (other.fgTimerState == "RUNNING") {
                    if (other.fgSegmentStartElapsedMs >= 0L &&
                        other.fgSegmentBootCount == bootCount &&
                        elapsedRealtimeMs >= other.fgSegmentStartElapsedMs
                    ) {
                        val delta = (elapsedRealtimeMs - other.fgSegmentStartElapsedMs).coerceAtLeast(0L)
                        (other.fgAccumulatedElapsedMs + delta) to "PAUSED_BG"
                    } else {
                        other.fgAccumulatedElapsedMs to "UNCERTAIN"
                    }
                } else {
                    other.fgAccumulatedElapsedMs to "PAUSED_BG"
                }
                val updatedOtherRows = updateForegroundTimerSegmentOnly(
                    sessionId = other.sessionId,
                    expectedVersion = other.sessionVersion,
                    expectedState = other.sessionState,
                    expectedFgTimerState = other.fgTimerState,
                    expectedFgAccumulatedElapsedMs = other.fgAccumulatedElapsedMs,
                    expectedFgSegmentStartElapsedMs = other.fgSegmentStartElapsedMs,
                    expectedFgSegmentBootCount = other.fgSegmentBootCount,
                    updatedAtEpochMs = wallClockMs,
                    fgAccumulatedElapsedMs = newAccumulated,
                    fgSegmentStartElapsedMs = -1L,
                    fgSegmentBootCount = -1L,
                    fgTimerState = newTimerState
                )
                if (updatedOtherRows <= 0) {
                    throw StaleReconcileRollbackException("OTHER_TIMER_CAS_CONFLICT")
                }
            }
        }

        if (currentFg.sessionState == "FIRING") {
            when (currentFg.fgTimerState) {
                "PAUSED_BG", "PAUSED_SNOOZED" -> {
                    val rows = updateForegroundTimerSegmentOnly(
                        sessionId = currentFg.sessionId,
                        expectedVersion = currentFg.sessionVersion,
                        expectedState = currentFg.sessionState,
                        expectedFgTimerState = currentFg.fgTimerState,
                        expectedFgAccumulatedElapsedMs = currentFg.fgAccumulatedElapsedMs,
                        expectedFgSegmentStartElapsedMs = currentFg.fgSegmentStartElapsedMs,
                        expectedFgSegmentBootCount = currentFg.fgSegmentBootCount,
                        updatedAtEpochMs = wallClockMs,
                        fgAccumulatedElapsedMs = currentFg.fgAccumulatedElapsedMs,
                        fgSegmentStartElapsedMs = elapsedRealtimeMs,
                        fgSegmentBootCount = bootCount,
                        fgTimerState = "RUNNING"
                    )
                    if (rows <= 0) {
                        throw StaleReconcileRollbackException("ELECTED_TIMER_CAS_CONFLICT")
                    }
                }
                "PAUSED_CHALLENGE" -> {
                    if (resumePausedChallenge) {
                        val rows = updateForegroundTimerSegmentOnly(
                            sessionId = currentFg.sessionId,
                            expectedVersion = currentFg.sessionVersion,
                            expectedState = currentFg.sessionState,
                            expectedFgTimerState = currentFg.fgTimerState,
                            expectedFgAccumulatedElapsedMs = currentFg.fgAccumulatedElapsedMs,
                            expectedFgSegmentStartElapsedMs = currentFg.fgSegmentStartElapsedMs,
                            expectedFgSegmentBootCount = currentFg.fgSegmentBootCount,
                            updatedAtEpochMs = wallClockMs,
                            fgAccumulatedElapsedMs = currentFg.fgAccumulatedElapsedMs,
                            fgSegmentStartElapsedMs = elapsedRealtimeMs,
                            fgSegmentBootCount = bootCount,
                            fgTimerState = "RUNNING"
                        )
                        if (rows <= 0) {
                            throw StaleReconcileRollbackException("ELECTED_TIMER_CAS_CONFLICT")
                        }
                    }
                }
                "RUNNING" -> {
                    val segmentValid = currentFg.fgSegmentStartElapsedMs >= 0L &&
                        currentFg.fgSegmentBootCount == bootCount &&
                        elapsedRealtimeMs >= currentFg.fgSegmentStartElapsedMs
                    if (!segmentValid) {
                        val rows = updateForegroundTimerSegmentOnly(
                            sessionId = currentFg.sessionId,
                            expectedVersion = currentFg.sessionVersion,
                            expectedState = currentFg.sessionState,
                            expectedFgTimerState = currentFg.fgTimerState,
                            expectedFgAccumulatedElapsedMs = currentFg.fgAccumulatedElapsedMs,
                            expectedFgSegmentStartElapsedMs = currentFg.fgSegmentStartElapsedMs,
                            expectedFgSegmentBootCount = currentFg.fgSegmentBootCount,
                            updatedAtEpochMs = wallClockMs,
                            fgAccumulatedElapsedMs = currentFg.fgAccumulatedElapsedMs,
                            fgSegmentStartElapsedMs = -1L,
                            fgSegmentBootCount = -1L,
                            fgTimerState = "UNCERTAIN"
                        )
                        if (rows <= 0) {
                            throw StaleReconcileRollbackException("ELECTED_TIMER_CAS_CONFLICT")
                        }
                    }
                }
            }
        }
        val refreshed = getSessionById(electedSessionId)
            ?: throw StaleReconcileRollbackException("SESSION_NOT_FOUND")
        return ReconcileForegroundSegmentResult.Applied(refreshed)
    }

    @Query("SELECT * FROM alarm_sessions WHERE alarmId = :alarmId AND sessionState = 'COMPLETED' ORDER BY completedAtEpochMs DESC, updatedAtEpochMs DESC")
    abstract suspend fun getCompletedSessionsForAlarm(alarmId: Long): List<AlarmSessionEntity>

    @Query("SELECT * FROM alarm_sessions WHERE sessionState = 'COMPLETED' AND configurationSnapshotJson LIKE '%\"unlockedClaimBindings\"%'")
    abstract suspend fun getCompletedSessionsWithUnlockedClaimBindings(): List<AlarmSessionEntity>

    @Query("DELETE FROM alarm_sessions WHERE completedAtEpochMs IS NOT NULL AND completedAtEpochMs < :thresholdEpochMs")
    abstract suspend fun deleteExpiredTerminalSessions(thresholdEpochMs: Long): Int

    companion object {
        private val NON_TERMINAL_STATES = setOf(
            "FIRING",
            "SNOOZED",
            "WAKE_CHECK_WAITING",
            "WAKE_CHECK_ACTIVE"
        )
    }
}
