package com.sysadmindoc.alarmclock.domain.session

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.sysadmindoc.alarmclock.AlarmClockApp
import com.sysadmindoc.alarmclock.MainActivity
import com.sysadmindoc.alarmclock.data.local.AlarmDatabase
import com.sysadmindoc.alarmclock.data.local.entity.AlarmSessionEntity
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.data.model.AlarmOccurrenceId
import com.sysadmindoc.alarmclock.data.preferences.AppSettings
import com.sysadmindoc.alarmclock.data.repository.AlarmSessionRepository
import com.sysadmindoc.alarmclock.di.CanonicalSessionEntryPoint
import com.sysadmindoc.alarmclock.domain.AlarmScheduler
import com.sysadmindoc.alarmclock.domain.ProductionSchedulingRoute
import com.sysadmindoc.alarmclock.domain.ProductionSchedulingRouteAuthority
import com.sysadmindoc.alarmclock.receiver.AlarmReceiver
import com.sysadmindoc.alarmclock.service.AlarmService
import com.sysadmindoc.alarmclock.worker.FireWatchdogWorker
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AlarmSessionRuntimeBridgeTest {

    private lateinit var context: Context
    private lateinit var app: Application
    private lateinit var dbFile: File
    private lateinit var db: AlarmDatabase
    private lateinit var repository: AlarmSessionRepository
    private lateinit var engine: AlarmSessionTransitionEngine
    private lateinit var inactiveBridge: AlarmSessionRuntimeBridge
    private lateinit var activeBridge: AlarmSessionRuntimeBridge

    private val baseNowMs = 1_800_000_000_000L
    private val baseElapsedMs = 500_000L
    private val baseBootCount = 3L

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        app = context.applicationContext as Application
        dbFile = context.getDatabasePath("test_session_runtime_bridge.db")
        if (dbFile.exists()) dbFile.delete()
        dbFile.parentFile?.mkdirs()

        db = Room.databaseBuilder(context, AlarmDatabase::class.java, dbFile.absolutePath)
            .allowMainThreadQueries()
            .setJournalMode(androidx.room.RoomDatabase.JournalMode.TRUNCATE)
            .addCallback(AlarmDatabase.DATABASE_CALLBACK)
            .build()

        repository = AlarmSessionRepository(db.alarmSessionDao())
        engine = AlarmSessionTransitionEngine(repository)

        inactiveBridge = AlarmSessionRuntimeBridge(
            authority = SessionRuntimeBridgeAuthority(),
            repository = repository,
            transitionEngine = engine,
            inactiveAdapter = AlarmSessionInactiveAdapter
        )
        activeBridge = AlarmSessionRuntimeBridge(
            authority = SessionRuntimeBridgeAuthority.createTestActiveAuthority(),
            repository = repository,
            transitionEngine = engine,
            inactiveAdapter = AlarmSessionInactiveAdapter
        )
    }

    @After
    fun tearDown() {
        try {
            db.close()
        } catch (_: Exception) {
        }
        if (dbFile.exists()) dbFile.delete()
    }

    private fun countTableRows(tableName: String): Int {
        db.openHelper.readableDatabase.query("SELECT COUNT(*) FROM $tableName").use { cursor ->
            return if (cursor.moveToFirst()) cursor.getInt(0) else 0
        }
    }

    private fun sampleAlarm(
        id: Long = 101L,
        generation: Int = 1,
        revision: Int = 1,
        snoozeMinutes: Int = 10,
        maxSnoozeCount: Int = 3
    ) = Alarm(
        id = id,
        hour = 7,
        minute = 0,
        scheduleKind = Alarm.SCHEDULE_KIND_REPEATING,
        kind = Alarm.KIND_NORMAL,
        generation = generation,
        revision = revision,
        snoozeDurationMinutes = snoozeMinutes,
        maxSnoozeCount = maxSnoozeCount,
        wakeConfirmEnabled = false
    )

    private suspend fun admitViaActiveBridge(
        alarm: Alarm = sampleAlarm(),
        triggerMs: Long = baseNowMs,
        nowMs: Long = baseNowMs,
        elapsedMs: Long = baseElapsedMs,
        bootCount: Long = baseBootCount,
        fireId: String = "fire_${alarm.id}_$triggerMs"
    ): AlarmSessionEntity {
        val outcome = activeBridge.onStart(
            BridgeStartRequest(
                alarm = alarm,
                settings = AppSettings(autoSilenceMinutes = 15),
                effectiveNormalAutoSilenceMinutes = 15,
                fireId = fireId,
                canonicalBaseTriggerMs = triggerMs,
                scheduledTargetEpochMs = triggerMs,
                nowWallClockMs = nowMs,
                elapsedRealtimeMs = elapsedMs,
                bootCount = bootCount
            )
        )
        assertTrue("Expected CanonicalResult(Success), got $outcome", outcome is SessionBridgeOutcome.CanonicalResult)
        val canonical = outcome as SessionBridgeOutcome.CanonicalResult
        assertEquals(BridgeAction.ADMIT, canonical.action)
        assertTrue("Expected Success, got ${canonical.outcome}", canonical.outcome is SessionTransitionOutcome.Success)
        return (canonical.outcome as SessionTransitionOutcome.Success).session
    }

    // T01: Production OFFで副作用ゼロ
    @Test
    fun T01_productionOffAuthorityHasZeroSideEffects() = runBlocking {
        val defaultAuthority = SessionRuntimeBridgeAuthority()
        assertFalse(defaultAuthority.isBridgeActive())
        assertFalse(inactiveBridge.isBridgeActive())

        val alarm = sampleAlarm(id = 101L)
        val startOutcome = inactiveBridge.onStart(
            BridgeStartRequest(
                alarm = alarm,
                settings = AppSettings(autoSilenceMinutes = 15),
                effectiveNormalAutoSilenceMinutes = 15,
                fireId = "fire_101",
                canonicalBaseTriggerMs = baseNowMs,
                scheduledTargetEpochMs = baseNowMs,
                nowWallClockMs = baseNowMs,
                elapsedRealtimeMs = baseElapsedMs,
                bootCount = baseBootCount
            )
        )
        assertEquals(SessionBridgeOutcome.InactiveBridge, startOutcome)
        assertEquals(0, countTableRows("alarm_sessions"))
        assertEquals(0, countTableRows("alarm_admission_tombstones"))

        val snoozeOutcome = inactiveBridge.onSnooze(
            BridgeSnoozeRequest(
                sessionId = "s1",
                expectedVersion = 1L,
                expectedState = AlarmSessionState.FIRING.name,
                expectedAdmissionKey = "adm_1",
                expectedGeneration = 1,
                expectedRevision = 1,
                nowWallClockMs = baseNowMs + 10_000L,
                elapsedRealtimeMs = baseElapsedMs + 10_000L,
                bootCount = baseBootCount,
                osRegistrationProof = OsSnoozeRegistrationProof.Proven(baseNowMs + 600_000L)
            )
        )
        val refireOutcome = inactiveBridge.onSnoozeRefire(
            BridgeSnoozeRefireRequest(
                alarmId = 101L,
                scheduledAtEpochMs = baseNowMs + 600_000L,
                expectedGeneration = 1,
                nowWallClockMs = baseNowMs + 600_000L,
                elapsedRealtimeMs = baseElapsedMs + 600_000L,
                bootCount = baseBootCount
            )
        )
        val stopOutcome = inactiveBridge.onStop(
            BridgeTerminalRequest(
                sessionId = "s1",
                expectedVersion = 1L,
                expectedState = AlarmSessionState.FIRING.name,
                expectedAdmissionKey = "adm_1",
                expectedGeneration = 1,
                expectedRevision = 1,
                nowWallClockMs = baseNowMs + 20_000L,
                elapsedRealtimeMs = baseElapsedMs + 20_000L,
                bootCount = baseBootCount
            )
        )
        val supersedeOutcome = inactiveBridge.onSupersede(
            BridgeTerminalRequest(
                sessionId = "s1",
                expectedVersion = 1L,
                expectedState = AlarmSessionState.FIRING.name,
                expectedAdmissionKey = "adm_1",
                expectedGeneration = 1,
                expectedRevision = 1,
                nowWallClockMs = baseNowMs + 20_000L,
                elapsedRealtimeMs = baseElapsedMs + 20_000L,
                bootCount = baseBootCount
            )
        )
        assertEquals(SessionBridgeOutcome.InactiveBridge, snoozeOutcome)
        assertEquals(SessionBridgeOutcome.InactiveBridge, refireOutcome)
        assertEquals(SessionBridgeOutcome.InactiveBridge, stopOutcome)
        assertEquals(SessionBridgeOutcome.InactiveBridge, supersedeOutcome)
        assertTrue(inactiveBridge.getActiveSessionsForAlarm(101L).isEmpty())
        assertEquals(0, countTableRows("alarm_sessions"))
        assertEquals(0, countTableRows("alarm_admission_tombstones"))
    }

    // T02: Test-only ActiveでCanonical Admission (plus unproven OS snooze contract enforcement)
    @Test
    fun T02_testOnlyActiveAdmitsCanonicalSessionAndMatchesRoomRow() = runBlocking {
        assertTrue(activeBridge.isBridgeActive())
        val alarm = sampleAlarm(id = 102L, generation = 2, revision = 3)
        val admitted = admitViaActiveBridge(alarm = alarm)

        val expectedOccurrenceKey = AlarmOccurrenceId.fromAlarm(alarm, baseNowMs).key
        assertEquals(102L, admitted.alarmId)
        assertEquals(2, admitted.generation)
        assertEquals(3, admitted.revision)
        assertEquals(AlarmSessionState.FIRING.name, admitted.sessionState)
        assertEquals(1L, admitted.sessionVersion)
        assertEquals(expectedOccurrenceKey, admitted.occurrenceKey)

        val stored = repository.getSessionById(admitted.sessionId)
        assertEquals(stored, admitted)
        assertNotNull(repository.getTombstoneByAdmissionKey(admitted.admissionKey))

        // Unproven OS snooze registration MUST fail-closed and NEVER return SNOOZED success
        val unprovenSnooze = activeBridge.onSnooze(
            BridgeSnoozeRequest(
                sessionId = admitted.sessionId,
                expectedVersion = admitted.sessionVersion,
                expectedState = admitted.sessionState,
                expectedAdmissionKey = admitted.admissionKey,
                expectedGeneration = admitted.generation,
                expectedRevision = admitted.revision,
                nowWallClockMs = baseNowMs + 5_000L,
                elapsedRealtimeMs = baseElapsedMs + 5_000L,
                bootCount = baseBootCount,
                osRegistrationProof = OsSnoozeRegistrationProof.Unproven
            )
        )
        assertTrue(
            "Unproven OS registration must fail-closed, got $unprovenSnooze",
            unprovenSnooze is SessionBridgeOutcome.FailClosedRejected
        )
        assertEquals(AlarmSessionState.FIRING.name, repository.getSessionById(admitted.sessionId)?.sessionState)
        assertEquals(1L, repository.getSessionById(admitted.sessionId)?.sessionVersion)
    }

    // T03: 同一OccurrenceのDuplicate処理
    @Test
    fun T03_duplicateStartForSameOccurrencePreventsDuplicateAdmission() = runBlocking {
        val alarm = sampleAlarm(id = 103L, generation = 1)
        val first = admitViaActiveBridge(alarm = alarm)

        val secondOutcome = activeBridge.onStart(
            BridgeStartRequest(
                alarm = alarm,
                settings = AppSettings(autoSilenceMinutes = 15),
                effectiveNormalAutoSilenceMinutes = 15,
                fireId = "fire_103_redelivered",
                canonicalBaseTriggerMs = baseNowMs,
                scheduledTargetEpochMs = baseNowMs,
                nowWallClockMs = baseNowMs + 2_000L,
                elapsedRealtimeMs = baseElapsedMs + 2_000L,
                bootCount = baseBootCount
            )
        )

        assertTrue(
            "Same occurrence redelivery must return DuplicateOccurrenceExisting, got $secondOutcome",
            secondOutcome is SessionBridgeOutcome.DuplicateOccurrenceExisting
        )
        val dup = secondOutcome as SessionBridgeOutcome.DuplicateOccurrenceExisting
        assertEquals(first.admissionKey, dup.admissionKey)
        assertEquals(first.sessionId, dup.existingSession.sessionId)
        assertEquals(1, countTableRows("alarm_sessions"))
        assertEquals(1, countTableRows("alarm_admission_tombstones"))
    }

    // T04: 別Occurrenceを誤って再利用しない
    @Test
    fun T04_distinctOccurrenceForSameAlarmIsNeverConflatedOrReused() = runBlocking {
        val alarmGen1 = sampleAlarm(id = 104L, generation = 1)
        val session1 = admitViaActiveBridge(alarm = alarmGen1, triggerMs = baseNowMs)

        // Snooze session1 to T0 + 10m
        val snoozeTargetMs = baseNowMs + 600_000L
        val snoozeOutcome = activeBridge.onSnooze(
            BridgeSnoozeRequest(
                sessionId = session1.sessionId,
                expectedVersion = session1.sessionVersion,
                expectedState = session1.sessionState,
                expectedAdmissionKey = session1.admissionKey,
                expectedGeneration = session1.generation,
                expectedRevision = session1.revision,
                nowWallClockMs = baseNowMs + 5_000L,
                elapsedRealtimeMs = baseElapsedMs + 5_000L,
                bootCount = baseBootCount,
                targetRefireEpochMs = snoozeTargetMs,
                osRegistrationProof = OsSnoozeRegistrationProof.Proven(snoozeTargetMs)
            )
        ) as SessionBridgeOutcome.CanonicalResult
        assertTrue(snoozeOutcome.outcome is SessionTransitionOutcome.Success)

        // Distinct future repeating occurrence (T2 != snoozeTargetMs) for same alarmId
        val nextDayTriggerMs = baseNowMs + 86_400_000L
        val session2 = admitViaActiveBridge(
            alarm = alarmGen1,
            triggerMs = nextDayTriggerMs,
            nowMs = nextDayTriggerMs,
            elapsedMs = baseElapsedMs + 10_000L
        )
        assertNotEquals(session1.sessionId, session2.sessionId)
        assertNotEquals(session1.occurrenceKey, session2.occurrenceKey)
        assertNotEquals(session1.admissionKey, session2.admissionKey)

        // Distinct generation (gen = 2) at same timestamp is also a distinct occurrence
        val alarmGen2 = sampleAlarm(id = 104L, generation = 2)
        val session3 = admitViaActiveBridge(
            alarm = alarmGen2,
            triggerMs = nextDayTriggerMs,
            nowMs = nextDayTriggerMs + 1_000L,
            elapsedMs = baseElapsedMs + 11_000L
        )
        assertNotEquals(session2.sessionId, session3.sessionId)
        assertNotEquals(session2.occurrenceKey, session3.occurrenceKey)
        assertEquals(3, countTableRows("alarm_sessions"))
    }

    // T05: SnoozeRefireが元Sessionを維持
    @Test
    fun T05_snoozeRefireMatchesSnoozedSessionAndPreservesOriginalSessionId() = runBlocking {
        val alarm = sampleAlarm(id = 105L, generation = 4, revision = 2)
        val initial = admitViaActiveBridge(alarm = alarm)
        val snoozeAtMs = baseNowMs + 5_000L
        val targetRefireMs = snoozeAtMs + 600_000L

        val snoozedRes = activeBridge.onSnooze(
            BridgeSnoozeRequest(
                sessionId = initial.sessionId,
                expectedVersion = initial.sessionVersion,
                expectedState = initial.sessionState,
                expectedAdmissionKey = initial.admissionKey,
                expectedGeneration = initial.generation,
                expectedRevision = initial.revision,
                nowWallClockMs = snoozeAtMs,
                elapsedRealtimeMs = baseElapsedMs + 5_000L,
                bootCount = baseBootCount,
                osRegistrationProof = OsSnoozeRegistrationProof.Proven(targetRefireMs)
            )
        ) as SessionBridgeOutcome.CanonicalResult
        val snoozed = (snoozedRes.outcome as SessionTransitionOutcome.Success).session
        assertEquals(AlarmSessionState.SNOOZED.name, snoozed.sessionState)
        assertEquals(targetRefireMs, snoozed.refireEpochMs)

        // Trigger onStart with OS Snooze scheduledTargetEpochMs == refireEpochMs
        val refireRes = activeBridge.onStart(
            BridgeStartRequest(
                alarm = alarm,
                settings = AppSettings(autoSilenceMinutes = 15),
                effectiveNormalAutoSilenceMinutes = 15,
                fireId = "fire_snooze_105",
                canonicalBaseTriggerMs = targetRefireMs,
                scheduledTargetEpochMs = targetRefireMs,
                nowWallClockMs = targetRefireMs,
                elapsedRealtimeMs = baseElapsedMs + 605_000L,
                bootCount = baseBootCount
            )
        )
        assertTrue("Expected CanonicalResult, got $refireRes", refireRes is SessionBridgeOutcome.CanonicalResult)
        val canonical = refireRes as SessionBridgeOutcome.CanonicalResult
        assertEquals(BridgeAction.SNOOZE_REFIRE, canonical.action)
        assertTrue(canonical.outcome is SessionTransitionOutcome.Success)
        val refired = (canonical.outcome as SessionTransitionOutcome.Success).session

        assertEquals(initial.sessionId, refired.sessionId)
        assertEquals(AlarmSessionState.FIRING.name, refired.sessionState)
        assertEquals(3L, refired.sessionVersion)
        assertEquals(1, refired.snoozeCount)
        assertEquals(0L, refired.refireEpochMs)
        assertEquals(repository.getSessionById(initial.sessionId), refired)
        assertEquals(1, countTableRows("alarm_sessions"))
    }

    // T06: Premature Refireはfail-closed (no unconditional clock forward-clamping, no fallback admit)
    @Test
    fun T06_prematureSnoozeRefireFailsClosedWithoutClockClampOrFallbackAdmit() = runBlocking {
        val alarm = sampleAlarm(id = 106L)
        val initial = admitViaActiveBridge(alarm = alarm)
        val snoozeAtMs = baseNowMs + 5_000L
        val targetRefireMs = snoozeAtMs + 600_000L

        val snoozeOutcome = activeBridge.onSnooze(
            BridgeSnoozeRequest(
                sessionId = initial.sessionId,
                expectedVersion = initial.sessionVersion,
                expectedState = initial.sessionState,
                expectedAdmissionKey = initial.admissionKey,
                expectedGeneration = initial.generation,
                expectedRevision = initial.revision,
                nowWallClockMs = snoozeAtMs,
                elapsedRealtimeMs = baseElapsedMs + 5_000L,
                bootCount = baseBootCount,
                osRegistrationProof = OsSnoozeRegistrationProof.Proven(targetRefireMs)
            )
        ) as SessionBridgeOutcome.CanonicalResult
        val snoozed = (snoozeOutcome.outcome as SessionTransitionOutcome.Success).session

        val prematureWallMs = targetRefireMs - 1_500L
        val viaStartOutcome = activeBridge.onStart(
            BridgeStartRequest(
                alarm = alarm,
                settings = AppSettings(autoSilenceMinutes = 15),
                effectiveNormalAutoSilenceMinutes = 15,
                fireId = "fire_premature_106",
                canonicalBaseTriggerMs = targetRefireMs,
                scheduledTargetEpochMs = targetRefireMs,
                nowWallClockMs = prematureWallMs,
                elapsedRealtimeMs = baseElapsedMs + 603_500L,
                bootCount = baseBootCount
            )
        )
        assertTrue(viaStartOutcome is SessionBridgeOutcome.CanonicalResult)
        val canonicalStart = viaStartOutcome as SessionBridgeOutcome.CanonicalResult
        assertEquals(BridgeAction.SNOOZE_REFIRE, canonicalStart.action)
        assertTrue(canonicalStart.outcome is SessionTransitionOutcome.StaleEventRejected)
        assertEquals(
            "PREMATURE_SNOOZE_REFIRE",
            (canonicalStart.outcome as SessionTransitionOutcome.StaleEventRejected).reason
        )

        val viaExplicitRefire = activeBridge.onSnoozeRefire(
            BridgeSnoozeRefireRequest(
                alarmId = alarm.id,
                scheduledAtEpochMs = targetRefireMs,
                expectedGeneration = alarm.generation,
                nowWallClockMs = prematureWallMs,
                elapsedRealtimeMs = baseElapsedMs + 603_500L,
                bootCount = baseBootCount
            )
        ) as SessionBridgeOutcome.CanonicalResult
        assertTrue(viaExplicitRefire.outcome is SessionTransitionOutcome.StaleEventRejected)

        // Room remains untouched in SNOOZED and no new row was admitted
        assertEquals(snoozed, repository.getSessionById(initial.sessionId))
        assertEquals(1, countTableRows("alarm_sessions"))
    }

    // T07: Stale Version/Generation拒否
    @Test
    fun T07_staleVersionAndGenerationAreRejectedByCasWithoutMutation() = runBlocking {
        val alarm = sampleAlarm(id = 107L, generation = 2, revision = 3)
        val initial = admitViaActiveBridge(alarm = alarm)

        val snoozedRes = activeBridge.onSnooze(
            BridgeSnoozeRequest(
                sessionId = initial.sessionId,
                expectedVersion = initial.sessionVersion,
                expectedState = initial.sessionState,
                expectedAdmissionKey = initial.admissionKey,
                expectedGeneration = initial.generation,
                expectedRevision = initial.revision,
                nowWallClockMs = baseNowMs + 5_000L,
                elapsedRealtimeMs = baseElapsedMs + 5_000L,
                bootCount = baseBootCount,
                targetRefireEpochMs = baseNowMs + 605_000L,
                osRegistrationProof = OsSnoozeRegistrationProof.Proven(baseNowMs + 605_000L)
            )
        ) as SessionBridgeOutcome.CanonicalResult
        val snoozed = (snoozedRes.outcome as SessionTransitionOutcome.Success).session

        // 1. Stale version (expectedVersion = 1 while Room is at 2) on Stop
        val staleVersionStop = activeBridge.onStop(
            BridgeTerminalRequest(
                sessionId = snoozed.sessionId,
                expectedVersion = 1L,
                expectedState = snoozed.sessionState,
                expectedAdmissionKey = snoozed.admissionKey,
                expectedGeneration = snoozed.generation,
                expectedRevision = snoozed.revision,
                nowWallClockMs = baseNowMs + 10_000L,
                elapsedRealtimeMs = baseElapsedMs + 10_000L,
                bootCount = baseBootCount
            )
        ) as SessionBridgeOutcome.CanonicalResult
        assertTrue(
            "Expected ConflictRejected for stale version, got ${staleVersionStop.outcome}",
            staleVersionStop.outcome is SessionTransitionOutcome.ConflictRejected
        )

        // 2. Stale generation (expectedGeneration = 1 while Room is at 2) on Supersede
        val staleGenSupersede = activeBridge.onSupersede(
            BridgeTerminalRequest(
                sessionId = snoozed.sessionId,
                expectedVersion = snoozed.sessionVersion,
                expectedState = snoozed.sessionState,
                expectedAdmissionKey = snoozed.admissionKey,
                expectedGeneration = 1, // stale
                expectedRevision = snoozed.revision,
                nowWallClockMs = baseNowMs + 10_000L,
                elapsedRealtimeMs = baseElapsedMs + 10_000L,
                bootCount = baseBootCount
            )
        ) as SessionBridgeOutcome.CanonicalResult
        assertTrue(
            "Expected ConflictRejected for stale generation, got ${staleGenSupersede.outcome}",
            staleGenSupersede.outcome is SessionTransitionOutcome.ConflictRejected
        )

        // 3. Stale generation on SnoozeRefire
        val staleGenRefire = activeBridge.onSnoozeRefire(
            BridgeSnoozeRefireRequest(
                alarmId = alarm.id,
                scheduledAtEpochMs = baseNowMs + 605_000L,
                expectedGeneration = 1, // stale
                nowWallClockMs = baseNowMs + 605_000L,
                elapsedRealtimeMs = baseElapsedMs + 605_000L,
                bootCount = baseBootCount
            )
        ) as SessionBridgeOutcome.CanonicalResult
        assertTrue(
            "Expected ConflictRejected for stale refire generation, got ${staleGenRefire.outcome}",
            staleGenRefire.outcome is SessionTransitionOutcome.ConflictRejected
        )

        // 4. Stale revision on Stop
        val staleRevisionStop = activeBridge.onStop(
            BridgeTerminalRequest(
                sessionId = snoozed.sessionId,
                expectedVersion = snoozed.sessionVersion,
                expectedState = snoozed.sessionState,
                expectedAdmissionKey = snoozed.admissionKey,
                expectedGeneration = snoozed.generation,
                expectedRevision = 999, // stale
                nowWallClockMs = baseNowMs + 10_000L,
                elapsedRealtimeMs = baseElapsedMs + 10_000L,
                bootCount = baseBootCount
            )
        ) as SessionBridgeOutcome.CanonicalResult
        assertTrue(
            "Expected ConflictRejected for stale revision, got ${staleRevisionStop.outcome}",
            staleRevisionStop.outcome is SessionTransitionOutcome.ConflictRejected
        )

        assertEquals(snoozed, repository.getSessionById(snoozed.sessionId))
    }

    // T08: Concurrent Bridge callsの直列化
    @Test
    fun T08_concurrentBridgeCallsAreSerializedSafely() = runBlocking {
        val alarm = sampleAlarm(id = 108L)
        val req = BridgeStartRequest(
            alarm = alarm,
            settings = AppSettings(autoSilenceMinutes = 15),
            effectiveNormalAutoSilenceMinutes = 15,
            fireId = "fire_108_race",
            canonicalBaseTriggerMs = baseNowMs,
            scheduledTargetEpochMs = baseNowMs,
            nowWallClockMs = baseNowMs,
            elapsedRealtimeMs = baseElapsedMs,
            bootCount = baseBootCount
        )

        val admitOutcomes = (1..8).map {
            async(Dispatchers.Default) {
                activeBridge.onStart(req)
            }
        }.awaitAll()

        val admittedSuccesses = admitOutcomes.filterIsInstance<SessionBridgeOutcome.CanonicalResult>()
            .filter { it.outcome is SessionTransitionOutcome.Success }
        val duplicates = admitOutcomes.filterIsInstance<SessionBridgeOutcome.DuplicateOccurrenceExisting>()
        assertEquals(1, admittedSuccesses.size)
        assertEquals(7, duplicates.size)
        assertEquals(1, countTableRows("alarm_sessions"))

        val session = (admittedSuccesses.single().outcome as SessionTransitionOutcome.Success).session

        // Race Snooze vs Stop vs Supersede with same expectedVersion = 1L
        val snoozeDeferred = async(Dispatchers.Default) {
            activeBridge.onSnooze(
                BridgeSnoozeRequest(
                    sessionId = session.sessionId,
                    expectedVersion = 1L,
                    expectedState = AlarmSessionState.FIRING.name,
                    expectedAdmissionKey = session.admissionKey,
                    expectedGeneration = session.generation,
                    expectedRevision = session.revision,
                    nowWallClockMs = baseNowMs + 5_000L,
                    elapsedRealtimeMs = baseElapsedMs + 5_000L,
                    bootCount = baseBootCount,
                    osRegistrationProof = OsSnoozeRegistrationProof.Proven(baseNowMs + 605_000L)
                )
            )
        }
        val stopDeferred = async(Dispatchers.Default) {
            activeBridge.onStop(
                BridgeTerminalRequest(
                    sessionId = session.sessionId,
                    expectedVersion = 1L,
                    expectedState = AlarmSessionState.FIRING.name,
                    expectedAdmissionKey = session.admissionKey,
                    expectedGeneration = session.generation,
                    expectedRevision = session.revision,
                    nowWallClockMs = baseNowMs + 6_000L,
                    elapsedRealtimeMs = baseElapsedMs + 6_000L,
                    bootCount = baseBootCount
                )
            )
        }
        val supersedeDeferred = async(Dispatchers.Default) {
            activeBridge.onSupersede(
                BridgeTerminalRequest(
                    sessionId = session.sessionId,
                    expectedVersion = 1L,
                    expectedState = AlarmSessionState.FIRING.name,
                    expectedAdmissionKey = session.admissionKey,
                    expectedGeneration = session.generation,
                    expectedRevision = session.revision,
                    nowWallClockMs = baseNowMs + 7_000L,
                    elapsedRealtimeMs = baseElapsedMs + 7_000L,
                    bootCount = baseBootCount
                )
            )
        }

        val raceResults = listOf(snoozeDeferred.await(), stopDeferred.await(), supersedeDeferred.await())
            .filterIsInstance<SessionBridgeOutcome.CanonicalResult>()
        val winners = raceResults.filter { it.outcome is SessionTransitionOutcome.Success }
        val nonWinners = raceResults.filter { it.outcome !is SessionTransitionOutcome.Success }
        assertEquals("Exactly one serialized writer must win version 1 -> 2", 1, winners.size)
        assertEquals(2, nonWinners.size)

        val finalRow = repository.getSessionById(session.sessionId)!!
        assertEquals(2L, finalRow.sessionVersion)
        assertEquals(finalRow, (winners.single().outcome as SessionTransitionOutcome.Success).session)
    }

    // T09: Terminal Sessionの再活性化防止
    @Test
    fun T09_terminalSessionCannotBeReactivatedByTransitionsOrReAdmission() = runBlocking {
        val alarm = sampleAlarm(id = 109L)
        val initial = admitViaActiveBridge(alarm = alarm)

        val stopOutcome = activeBridge.onStop(
            BridgeTerminalRequest(
                sessionId = initial.sessionId,
                expectedVersion = initial.sessionVersion,
                expectedState = initial.sessionState,
                expectedAdmissionKey = initial.admissionKey,
                expectedGeneration = initial.generation,
                expectedRevision = initial.revision,
                nowWallClockMs = baseNowMs + 5_000L,
                elapsedRealtimeMs = baseElapsedMs + 5_000L,
                bootCount = baseBootCount
            )
        ) as SessionBridgeOutcome.CanonicalResult
        val completed = (stopOutcome.outcome as SessionTransitionOutcome.Success).session
        assertEquals(AlarmSessionState.COMPLETED.name, completed.sessionState)
        assertEquals("DISMISSED", completed.terminalReason)

        // Transition attempts after COMPLETED must return TerminalImmutable
        val postSnooze = activeBridge.onSnooze(
            BridgeSnoozeRequest(
                sessionId = completed.sessionId,
                expectedVersion = completed.sessionVersion,
                expectedState = completed.sessionState,
                expectedAdmissionKey = completed.admissionKey,
                expectedGeneration = completed.generation,
                expectedRevision = completed.revision,
                nowWallClockMs = baseNowMs + 10_000L,
                elapsedRealtimeMs = baseElapsedMs + 10_000L,
                bootCount = baseBootCount,
                osRegistrationProof = OsSnoozeRegistrationProof.Proven(baseNowMs + 610_000L)
            )
        ) as SessionBridgeOutcome.CanonicalResult
        assertTrue(postSnooze.outcome is SessionTransitionOutcome.TerminalImmutable)

        val postSupersede = activeBridge.onSupersede(
            BridgeTerminalRequest(
                sessionId = completed.sessionId,
                expectedVersion = completed.sessionVersion,
                expectedState = completed.sessionState,
                expectedAdmissionKey = completed.admissionKey,
                expectedGeneration = completed.generation,
                expectedRevision = completed.revision,
                nowWallClockMs = baseNowMs + 10_000L,
                elapsedRealtimeMs = baseElapsedMs + 10_000L,
                bootCount = baseBootCount
            )
        ) as SessionBridgeOutcome.CanonicalResult
        assertTrue(postSupersede.outcome is SessionTransitionOutcome.TerminalImmutable)

        val postRefire = activeBridge.onSnoozeRefire(
            BridgeSnoozeRefireRequest(
                alarmId = alarm.id,
                scheduledAtEpochMs = baseNowMs + 600_000L,
                expectedGeneration = completed.generation,
                expectedSessionId = completed.sessionId,
                nowWallClockMs = baseNowMs + 600_000L,
                elapsedRealtimeMs = baseElapsedMs + 600_000L,
                bootCount = baseBootCount
            )
        ) as SessionBridgeOutcome.CanonicalResult
        assertTrue(postRefire.outcome is SessionTransitionOutcome.TerminalImmutable)

        // Re-admission of the same occurrence must hit tombstone DuplicateAdmissionRejected
        val reAdmit = activeBridge.onStart(
            BridgeStartRequest(
                alarm = alarm,
                settings = AppSettings(autoSilenceMinutes = 15),
                effectiveNormalAutoSilenceMinutes = 15,
                fireId = "fire_109_replay",
                canonicalBaseTriggerMs = baseNowMs,
                scheduledTargetEpochMs = baseNowMs,
                nowWallClockMs = baseNowMs + 15_000L,
                elapsedRealtimeMs = baseElapsedMs + 15_000L,
                bootCount = baseBootCount
            )
        ) as SessionBridgeOutcome.CanonicalResult
        assertTrue(
            "Completed occurrence replay must be rejected via tombstone, got ${reAdmit.outcome}",
            reAdmit.outcome is SessionTransitionOutcome.DuplicateAdmissionRejected
        )
        assertEquals(completed, repository.getSessionById(completed.sessionId))
        assertEquals(1, countTableRows("alarm_sessions"))
    }

    // T10: 不明BootCount/Clockはfail-closed
    @Test
    fun T10_unknownBootCountAndInvalidClockFailClosedWithoutMutations() = runBlocking {
        val alarm = sampleAlarm(id = 110L)

        // Unknown bootCount (-1L / 0L), invalid wallClock (<= 0L), invalid elapsedRealtime (< 0L) on START
        val invalidStarts = listOf(
            Triple(baseNowMs, baseElapsedMs, -1L),
            Triple(baseNowMs, baseElapsedMs, 0L),
            Triple(0L, baseElapsedMs, baseBootCount),
            Triple(baseNowMs, -1L, baseBootCount)
        )
        invalidStarts.forEach { (wall, elapsed, boot) ->
            val res = activeBridge.onStart(
                BridgeStartRequest(
                    alarm = alarm,
                    settings = AppSettings(autoSilenceMinutes = 15),
                    effectiveNormalAutoSilenceMinutes = 15,
                    fireId = "fire_110",
                    canonicalBaseTriggerMs = baseNowMs,
                    scheduledTargetEpochMs = baseNowMs,
                    nowWallClockMs = wall,
                    elapsedRealtimeMs = elapsed,
                    bootCount = boot
                )
            )
            assertTrue("Expected FailClosedRejected for ($wall, $elapsed, $boot), got $res", res is SessionBridgeOutcome.FailClosedRejected)
        }
        assertEquals(0, countTableRows("alarm_sessions"))
        assertEquals(0, countTableRows("alarm_admission_tombstones"))

        // Also verify transition fail-closed without destroying an active valid session
        val validSession = admitViaActiveBridge(alarm = alarm)
        val badBootStop = activeBridge.onStop(
            BridgeTerminalRequest(
                sessionId = validSession.sessionId,
                expectedVersion = validSession.sessionVersion,
                expectedState = validSession.sessionState,
                expectedAdmissionKey = validSession.admissionKey,
                expectedGeneration = validSession.generation,
                expectedRevision = validSession.revision,
                nowWallClockMs = baseNowMs + 5_000L,
                elapsedRealtimeMs = baseElapsedMs + 5_000L,
                bootCount = -1L
            )
        )
        assertTrue(badBootStop is SessionBridgeOutcome.FailClosedRejected)
        assertEquals(validSession, repository.getSessionById(validSession.sessionId))
    }

    // T11: Hilt DI既存Bindingとの整合 (and production runtime still disconnected)
    @Test
    fun T11_hiltDiResolvesSingletonBridgeAndProductionRemainsOffAndDisconnected() {
        assertTrue("Must run against @HiltAndroidApp AlarmClockApp", app is AlarmClockApp)
        val entry1 = EntryPointAccessors.fromApplication(app, CanonicalSessionEntryPoint::class.java)
        val entry2 = EntryPointAccessors.fromApplication(app, CanonicalSessionEntryPoint::class.java)

        val auth1 = entry1.sessionRuntimeBridgeAuthority()
        val auth2 = entry2.sessionRuntimeBridgeAuthority()
        val bridge1 = entry1.alarmSessionRuntimeBridge()
        val bridge2 = entry2.alarmSessionRuntimeBridge()

        assertSame(auth1, auth2)
        assertSame(bridge1, bridge2)
        assertFalse("Hilt production authority must be immutable OFF", auth1.isBridgeActive())
        assertFalse("Hilt production bridge must be inactive", bridge1.isBridgeActive())

        // Verify Bridge holds the exact SingletonComponent instances of existing core dependencies
        val bridgeFields = AlarmSessionRuntimeBridge::class.java.declaredFields.onEach { it.isAccessible = true }
        assertSame(auth1, bridgeFields.first { it.type == SessionRuntimeBridgeAuthority::class.java }.get(bridge1))
        assertSame(entry1.alarmSessionRepository(), bridgeFields.first { it.type == AlarmSessionRepository::class.java }.get(bridge1))
        assertSame(entry1.alarmSessionTransitionEngine(), bridgeFields.first { it.type == AlarmSessionTransitionEngine::class.java }.get(bridge1))
        assertSame(entry1.alarmSessionInactiveAdapter(), bridgeFields.first { it.type == AlarmSessionInactiveAdapter::class.java }.get(bridge1))

        // Bridge holds zero OS / DataStore / Service / KNO-228 dependencies
        val forbiddenBridgeTypes = setOf(
            AlarmScheduler::class.java,
            android.app.AlarmManager::class.java,
            AlarmService::class.java,
            com.sysadmindoc.alarmclock.data.preferences.PreferencesManager::class.java,
            ProductionSchedulingRouteAuthority::class.java
        )
        assertTrue(bridgeFields.none { it.type in forbiddenBridgeTypes })

        // Separated from KNO-228 ProductionSchedulingRouteAuthority
        val routeAuthority = ProductionSchedulingRouteAuthority()
        assertEquals(ProductionSchedulingRoute.LEGACY_ONLY, routeAuthority.currentRoute)
        assertFalse(routeAuthority.isOwnerRouteActive())

        // Zero production runtime classes hold or reference the new bridge/authority
        val bridgeTypes = setOf(
            AlarmSessionRuntimeBridge::class.java,
            SessionRuntimeBridgeAuthority::class.java
        )
        listOf(
            AlarmService::class.java,
            AlarmReceiver::class.java,
            AlarmScheduler::class.java,
            FireWatchdogWorker::class.java,
            MainActivity::class.java
        ).forEach { runtimeClass ->
            val leakedField = runtimeClass.declaredFields.firstOrNull { it.type in bridgeTypes }
            assertEquals(
                "${runtimeClass.simpleName} must remain disconnected from Bridge/Authority",
                null,
                leakedField
            )
        }
    }
}
