package com.sysadmindoc.alarmclock.data.repository

import com.sysadmindoc.alarmclock.data.local.AlarmSessionDao
import com.sysadmindoc.alarmclock.data.local.ForegroundCasUpdateStatus
import com.sysadmindoc.alarmclock.data.local.ReconcileForegroundSegmentResult
import com.sysadmindoc.alarmclock.data.local.StaleReconcileRollbackException
import com.sysadmindoc.alarmclock.data.local.entity.AlarmAdmissionTombstoneEntity
import com.sysadmindoc.alarmclock.data.local.entity.AlarmSessionEntity
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class AlarmSessionRepository @Inject constructor(
    private val alarmSessionDao: AlarmSessionDao
) {
    suspend fun admitSession(
        session: AlarmSessionEntity,
        tombstone: AlarmAdmissionTombstoneEntity
    ): Long {
        return alarmSessionDao.allocateSequenceAndInsertSession(session, tombstone)
    }

    suspend fun getSessionById(sessionId: String): AlarmSessionEntity? {
        return alarmSessionDao.getSessionById(sessionId)
    }

    suspend fun getTombstoneByAdmissionKey(admissionKey: String): AlarmAdmissionTombstoneEntity? {
        return alarmSessionDao.getTombstoneByAdmissionKey(admissionKey)
    }

    suspend fun getActiveSessions(): List<AlarmSessionEntity> {
        return alarmSessionDao.getActiveSessions()
    }

    suspend fun getActiveSessionsDesc(): List<AlarmSessionEntity> {
        return alarmSessionDao.getActiveSessionsDesc()
    }

    suspend fun getNonCompletedSessionsDesc(): List<AlarmSessionEntity> {
        return alarmSessionDao.getNonCompletedSessionsDesc()
    }

    suspend fun getActiveSessionsForAlarm(alarmId: Long): List<AlarmSessionEntity> {
        return alarmSessionDao.getActiveSessionsForAlarm(alarmId)
    }

    suspend fun getLatestSessionForAlarm(alarmId: Long): AlarmSessionEntity? {
        return alarmSessionDao.getLatestSessionForAlarm(alarmId)
    }

    suspend fun getLatestSessionForFireId(fireId: String): AlarmSessionEntity? {
        return alarmSessionDao.getLatestSessionForFireId(fireId)
    }

    suspend fun getObservedSequenceWatermark(): Long {
        val lastSeq = alarmSessionDao.getLastSequence() ?: 0L
        val maxCreationSeq = alarmSessionDao.getMaxSessionCreationSequence() ?: 0L
        return maxOf(lastSeq, maxCreationSeq)
    }

    suspend fun casUpdateSessionState(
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
    ): Boolean {
        val updatedRows = alarmSessionDao.casUpdateSessionState(
            sessionId = sessionId,
            expectedVersion = expectedVersion,
            expectedState = expectedState,
            expectedAdmissionKey = expectedAdmissionKey,
            expectedGeneration = expectedGeneration,
            expectedRevision = expectedRevision,
            newState = newState,
            snoozeCount = snoozeCount,
            refireEpochMs = refireEpochMs,
            challengeUnlocked = challengeUnlocked,
            updatedAtEpochMs = updatedAtEpochMs,
            completedAtEpochMs = completedAtEpochMs,
            terminalReason = terminalReason
        )
        return updatedRows > 0
    }

    suspend fun casUpdateSessionStateWithTimer(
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
    ): Boolean {
        val updatedRows = alarmSessionDao.casUpdateSessionStateWithTimer(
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
        return updatedRows > 0
    }

    suspend fun casUpdateSessionStateIfForegroundOwner(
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
        return alarmSessionDao.casUpdateSessionStateIfForegroundOwner(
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
            wakeCheckBootCount = wakeCheckBootCount,
            expectedWatermark = expectedWatermark
        )
    }

    suspend fun casUpdateSessionStateWithTimerAndSnapshot(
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
    ): Boolean {
        val updatedRows = alarmSessionDao.casUpdateSessionStateWithTimerAndSnapshot(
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
        return updatedRows > 0
    }

    suspend fun casUpdateSessionStateIfForegroundOwnerWithSnapshot(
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
        return alarmSessionDao.casUpdateSessionStateIfForegroundOwnerWithSnapshot(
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
            newConfigurationSnapshotJson = newConfigurationSnapshotJson,
            expectedWatermark = expectedWatermark
        )
    }

    suspend fun casPruneUnlockedClaimBindings(
        sessionId: String,
        expectedVersion: Long,
        expectedState: String,
        expectedAdmissionKey: String,
        expectedGeneration: Int,
        expectedRevision: Int,
        expectedConfigurationSnapshotJson: String,
        newConfigurationSnapshotJson: String,
        updatedAtEpochMs: Long
    ): Boolean {
        return alarmSessionDao.casPruneUnlockedClaimBindings(
            sessionId = sessionId,
            expectedVersion = expectedVersion,
            expectedState = expectedState,
            expectedAdmissionKey = expectedAdmissionKey,
            expectedGeneration = expectedGeneration,
            expectedRevision = expectedRevision,
            expectedConfigurationSnapshotJson = expectedConfigurationSnapshotJson,
            newConfigurationSnapshotJson = newConfigurationSnapshotJson,
            updatedAtEpochMs = updatedAtEpochMs
        ) > 0
    }

    suspend fun reconcileForegroundSegmentOnElection(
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
        return try {
            alarmSessionDao.reconcileForegroundSegmentOnElection(
                electedSessionId = electedSessionId,
                elapsedRealtimeMs = elapsedRealtimeMs,
                bootCount = bootCount,
                wallClockMs = wallClockMs,
                resumePausedChallenge = resumePausedChallenge,
                expectedWatermark = expectedWatermark,
                expectedElectedVersion = expectedElectedVersion,
                expectedElectedState = expectedElectedState,
                expectedElectedFgTimerState = expectedElectedFgTimerState,
                expectedElectedAccumulatedElapsedMs = expectedElectedAccumulatedElapsedMs,
                expectedElectedSegmentStartElapsedMs = expectedElectedSegmentStartElapsedMs,
                expectedElectedSegmentBootCount = expectedElectedSegmentBootCount
            )
        } catch (e: StaleReconcileRollbackException) {
            ReconcileForegroundSegmentResult.Rejected(e.reason)
        }
    }
}
