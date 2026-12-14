package com.sysadmindoc.alarmclock.directboot

import android.Manifest
import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.sysadmindoc.alarmclock.data.local.AlarmDatabase
import com.sysadmindoc.alarmclock.data.local.entity.AlarmAdmissionTombstoneEntity
import com.sysadmindoc.alarmclock.data.local.entity.AlarmEvent
import com.sysadmindoc.alarmclock.data.local.entity.AlarmIncidentEvent
import com.sysadmindoc.alarmclock.data.local.entity.AlarmSessionEntity
import com.sysadmindoc.alarmclock.data.local.entity.DirectBootOccurrenceReceipt
import com.sysadmindoc.alarmclock.data.local.entity.ScheduleAuthorityMeta
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.data.model.AlarmKind
import com.sysadmindoc.alarmclock.data.repository.AlarmIncidentRepository
import com.sysadmindoc.alarmclock.data.repository.AlarmRepository
import com.sysadmindoc.alarmclock.directboot.outputauthority.SharedOutputAuthorityGate
import com.sysadmindoc.alarmclock.domain.session.SessionRuntimeBridgeAuthority
import com.sysadmindoc.alarmclock.receiver.AlarmReceiver
import com.sysadmindoc.alarmclock.receiver.outputAuthorityGateSeam
import com.sysadmindoc.alarmclock.receiver.roomReceiptCheckerSeam
import com.sysadmindoc.alarmclock.receiver.testAlarmRepository
import com.sysadmindoc.alarmclock.receiver.testCanonicalBridgeAuthorityOverride
import com.sysadmindoc.alarmclock.receiver.testIncidentRepository
import com.sysadmindoc.alarmclock.receiver.testIssuedOccurrenceDao
import com.sysadmindoc.alarmclock.receiver.testOnIncidentRecordedCompletion
import com.sysadmindoc.alarmclock.service.AlarmFullScreenFallback
import com.sysadmindoc.alarmclock.service.AlarmService
import com.sysadmindoc.alarmclock.service.AlarmServiceCallbackPolicy
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * KNO-166 Phase 4 (D2) — Consolidated H3/H4 Boundary Tests N1–N10
 * covering D1, D1-R (C1–C4), and D1-R2 Quick Persistence Compatibility.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class Kno166H3H4BoundaryN1N10Test {

    private lateinit var ceContext: Context
    private lateinit var deContext: Context
    private lateinit var database: AlarmDatabase
    private lateinit var gate: SharedOutputAuthorityGate
    private lateinit var activeAuthority: SessionRuntimeBridgeAuthority
    private lateinit var alarmRepo: AlarmRepository
    private val baseTime = 1_765_100_000_000L
    private val bootCount = 15L

    @Before
    fun setUp() {
        ceContext = ApplicationProvider.getApplicationContext()
        shadowOf(ceContext as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        deContext = ceContext.createDeviceProtectedStorageContext()
        runCatching {
            WorkManagerTestInitHelper.initializeTestWorkManager(
                ceContext,
                Configuration.Builder()
                    .setExecutor(SynchronousExecutor())
                    .setTaskExecutor(SynchronousExecutor())
                    .build()
            )
        }
        database = Room.inMemoryDatabaseBuilder(ceContext, AlarmDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        runBlocking {
            database.scheduleAuthorityDao().insertMeta(
                ScheduleAuthorityMeta(id = 1, restoreEpoch = 2L, bootstrapState = "ENFORCED")
            )
        }

        clearAllStorageAndSeams()
        gate = SharedOutputAuthorityGate(bootCount = bootCount, processSessionToken = "proc-n1n10")
        gate.isEnabled = false
        outputAuthorityGateSeam = gate
        activeAuthority = SessionRuntimeBridgeAuthority.createTestActiveAuthority()
        testCanonicalBridgeAuthorityOverride = activeAuthority
        testIncidentRepository = mockk<AlarmIncidentRepository>(relaxed = true)
        alarmRepo = AlarmRepository(database, database.alarmDao(), database.alarmGroupDao())
        testAlarmRepository = alarmRepo
    }

    @After
    fun tearDown() {
        clearAllStorageAndSeams()
        database.close()
    }

    private fun clearAllStorageAndSeams() {
        AlarmService.activeAlarm.set(null)
        AlarmService.clearUiGuardsForTesting()
        AlarmServiceCallbackPolicy.defaultTracker.resetState()
        AlarmFullScreenFallback.clearForTesting()

        testCanonicalBridgeAuthorityOverride = null
        testIncidentRepository = null
        testAlarmRepository = null
        testIssuedOccurrenceDao = null
        outputAuthorityGateSeam = null
        roomReceiptCheckerSeam = null
        testOnIncidentRecordedCompletion = null

        DirectBootEventConsumerEngine.preStep2HookSeam = {}
        DirectBootFiredWitnessLedger.commitSeam = { editor -> editor.commit() }
        DirectBootFiredWitnessLedger.readbackSeam = { prefs ->
            prefs.getString(DirectBootFiredWitnessLedger.KEY_WITNESS_PAYLOAD, null)
        }
        DirectBootUnlockReceiver.resetSeamsForTesting()
        DirectBootDeliveryLedger.resetSeamsForTesting()
        DirectBootLegacyClaimStore.resetSeamsForTesting()
        DirectBootMissedStore.resetSeamsForTesting()
        DirectBootCeTakeoverStore.resetSeamsForTesting()
        DirectBootCeTakeoverStore.unlockGateSeam = { true }
        DirectBootCeTakeoverStore.clear(ceContext)
        DirectBootAlarmCache.clearQueue(deContext)
        DirectBootServiceTestFixture.clearAllDirectBootPrefs(deContext)
        deContext.getSharedPreferences(DirectBootLegacyClaimStore.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()
        deContext.getSharedPreferences(DirectBootFiredWitnessLedger.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    private fun writeRawLedgerPayload(schemaVersion: Int, records: List<DirectBootDeliveryRecord>) {
        val arr = JSONArray()
        records.forEach { arr.put(it.toJson()) }
        val root = JSONObject().apply {
            put("schemaVersion", schemaVersion)
            put("records", arr)
        }
        val prefs = deContext.getSharedPreferences(DirectBootDeliveryLedger.PREFS_NAME, Context.MODE_PRIVATE)
        assertTrue(
            prefs.edit().putString(DirectBootDeliveryLedger.KEY_DELIVERY_LEDGER_PAYLOAD, root.toString()).commit()
        )
    }

    private fun insertSessionWithTombstone(session: AlarmSessionEntity) = runBlocking {
        database.alarmSessionDao().allocateSequenceAndInsertSession(
            session = session,
            tombstone = AlarmAdmissionTombstoneEntity(
                admissionKey = session.admissionKey,
                alarmId = session.alarmId,
                sessionId = session.sessionId,
                occurrenceKey = session.occurrenceKey,
                createdAtEpochMs = session.createdAtEpochMs,
                horizonEpochMs = session.createdAtEpochMs + 86_400_000L
            )
        )
    }

    private fun insertIncident(
        alarmId: Long,
        scheduledAt: Long,
        reasonCode: String,
        eventAt: Long = scheduledAt + 5_000L
    ) = runBlocking {
        database.alarmIncidentEventDao().insert(
            AlarmIncidentEvent(
                fireId = AlarmIncidentEvent.fireIdFor(alarmId, scheduledAt),
                alarmId = alarmId,
                scheduledAt = scheduledAt,
                eventAt = eventAt,
                elapsedMs = 15_000L,
                type = AlarmIncidentEvent.TYPE_USER_ACTION,
                status = AlarmIncidentEvent.STATUS_SUCCEEDED,
                reasonCode = reasonCode,
                source = "AlarmService",
                sdkInt = 33,
                standbyBucket = "ACTIVE",
                exactAlarmAllowed = "TRUE",
                notificationPermissionGranted = "TRUE",
                fullScreenIntentAllowed = "TRUE",
                batteryOptimizationsIgnored = "TRUE",
                algorithmVersion = "test"
            )
        )
    }

    // =========================================================================
    // N1 (H3-02a): Full 6-Row Quick Epoch Truth Table + C3-A PK Collision
    // =========================================================================
    @Test
    fun n1_h3_02a_quickEpochTruthTableAndC3ACollisionSettlement() = runBlocking {
        // 1. Exact 6-row truth table for isQuickEpochCompatible & matchesQuickReceiptForEpoch
        assertTrue("(0, null) must suppress", DirectBootOccurrenceReceipt.isQuickEpochCompatible(0L, null))
        assertTrue("(0, 1) must suppress", DirectBootOccurrenceReceipt.isQuickEpochCompatible(0L, 1L))
        assertFalse("(0, 2) must allow", DirectBootOccurrenceReceipt.isQuickEpochCompatible(0L, 2L))
        assertTrue("(1, 1) must suppress", DirectBootOccurrenceReceipt.isQuickEpochCompatible(1L, 1L))
        assertFalse("(1, 2) must allow", DirectBootOccurrenceReceipt.isQuickEpochCompatible(1L, 2L))
        assertTrue("(2, 2) must suppress", DirectBootOccurrenceReceipt.isQuickEpochCompatible(2L, 2L))

        val quickId = 9101L
        val trig = baseTime + 60_000L
        fun makeReceipt(epoch: Long) = DirectBootOccurrenceReceipt(
            occurrenceKey = DirectBootOccurrenceReceipt.quickOccurrenceKey(quickId, trig, epoch),
            sourceRecordId = DirectBootDeliveryRecord.computeRecordId(
                DirectBootDeliveryRecord.KIND_QUICK, quickId, trig, 0, "", epoch
            ),
            recordType = "QUICK_DELIVERED",
            alarmId = quickId,
            triggerTime = trig,
            generation = 0,
            instanceToken = "",
            restoreEpoch = epoch,
            sourcePayloadHash = "hash_$epoch",
            consumerOutcome = "CONSUMED_DELIVERED",
            completionSequence = 1L,
            completedAt = trig + 1_000L
        )

        val r0 = makeReceipt(0L)
        val r1 = makeReceipt(1L)
        val r2 = makeReceipt(2L)
        assertTrue(DirectBootOccurrenceReceipt.matchesQuickReceiptForEpoch(r0, quickId, trig, null))
        assertTrue(DirectBootOccurrenceReceipt.matchesQuickReceiptForEpoch(r0, quickId, trig, 1L))
        assertFalse(DirectBootOccurrenceReceipt.matchesQuickReceiptForEpoch(r0, quickId, trig, 2L))
        assertTrue(DirectBootOccurrenceReceipt.matchesQuickReceiptForEpoch(r1, quickId, trig, 1L))
        assertFalse(DirectBootOccurrenceReceipt.matchesQuickReceiptForEpoch(r1, quickId, trig, 2L))
        assertTrue(DirectBootOccurrenceReceipt.matchesQuickReceiptForEpoch(r2, quickId, trig, 2L))

        // 2. C3-A conflict-free settlement:
        //    First settle restoreEpoch = 1L -> uses legacy PK "quick_<id>_trig_<t>"
        database.scheduleAuthorityDao().insertMeta(
            ScheduleAuthorityMeta(id = 1, restoreEpoch = 1L, bootstrapState = "ENFORCED")
        )
        val deEpoch1 = DirectBootDeliveryRecord.createQuick(
            alarmId = quickId,
            triggerTime = trig,
            deliveredAt = trig + 10L,
            provenance = "BOOT",
            restoreEpoch = 1L
        )
        assertTrue(DirectBootDeliveryLedger.appendRecord(deContext, deEpoch1) is DeliveryAppendResult.Appended)

        val settle1 = DirectBootUnlockReceiver.settleQuickDeliveryWitnessWithRoomReceipt(
            deContext = deContext,
            database = database,
            alarmId = quickId,
            triggerTime = trig,
            nowWallClockMs = trig + 500L
        )
        assertTrue("Epoch 1 settlement must succeed (got $settle1)", settle1 is DirectBootUnlockReceiver.QuickDeWitnessSettlementResult.Settled)
        val legacyKey = "quick_${quickId}_trig_$trig"
        val epoch1Row = database.directBootOccurrenceReceiptDao().findByOccurrenceKey(legacyKey)
        assertNotNull("Fresh single-epoch settlement MUST preserve legacy PK $legacyKey", epoch1Row)
        assertEquals(1L, epoch1Row!!.restoreEpoch)

        // Verify AlarmReceiver.isOccurrenceDeliveredByDirectBoot suppresses under epoch=1 and allows under epoch=2
        assertTrue(
            "Epoch=1 receipt must suppress when current restoreEpoch=1",
            AlarmReceiver.isOccurrenceDeliveredByDirectBoot(ceContext, quickId, trig, DirectBootDeliveryRecord.KIND_QUICK)
        )
        database.scheduleAuthorityDao().insertMeta(
            ScheduleAuthorityMeta(id = 1, restoreEpoch = 2L, bootstrapState = "ENFORCED")
        )
        assertFalse(
            "Stale epoch=1 receipt must allow fresh post-restore Quick when current restoreEpoch=2",
            AlarmReceiver.isOccurrenceDeliveredByDirectBoot(ceContext, quickId, trig, DirectBootDeliveryRecord.KIND_QUICK)
        )

        // Now settle restoreEpoch = 2L for same (quickId, trig): C3-A must NOT collide with legacy PK
        val deEpoch2 = DirectBootDeliveryRecord.createQuick(
            alarmId = quickId,
            triggerTime = trig,
            deliveredAt = trig + 20L,
            provenance = "POST_RESTORE",
            restoreEpoch = 2L
        )
        assertTrue(DirectBootDeliveryLedger.appendRecord(deContext, deEpoch2) is DeliveryAppendResult.Appended)

        val settle2 = DirectBootUnlockReceiver.settleQuickDeliveryWitnessWithRoomReceipt(
            deContext = deContext,
            database = database,
            alarmId = quickId,
            triggerTime = trig,
            nowWallClockMs = trig + 900L
        )
        assertTrue("Epoch 2 settlement must succeed without PK collision (got $settle2)", settle2 is DirectBootUnlockReceiver.QuickDeWitnessSettlementResult.Settled)
        val epoch2Key = DirectBootOccurrenceReceipt.quickOccurrenceKey(quickId, trig, 2L)
        assertEquals("quick_${quickId}_epoch2_trig_$trig", epoch2Key)
        val epoch2Row = database.directBootOccurrenceReceiptDao().findByOccurrenceKey(epoch2Key)
        assertNotNull("Post-restore colliding epoch=2 must settle under $epoch2Key", epoch2Row)
        assertEquals(2L, epoch2Row!!.restoreEpoch)
        assertNotNull("Existing epoch=1 receipt under $legacyKey must remain intact", database.directBootOccurrenceReceiptDao().findByOccurrenceKey(legacyKey))

        // After epoch=2 settles, AlarmReceiver suppresses under epoch=2
        assertTrue(
            "Settled epoch=2 receipt must suppress when current restoreEpoch=2",
            AlarmReceiver.isOccurrenceDeliveredByDirectBoot(ceContext, quickId, trig, DirectBootDeliveryRecord.KIND_QUICK)
        )
    }

    // =========================================================================
    // N2 (H3-02b): Quick RecordId & D1-R2 Persistence Compatibility Matrix
    // =========================================================================
    @Test
    fun n2_h3_02b_quickRecordIdAndD1R2PersistenceCompatibilityMatrix() = runBlocking {
        val quickId = 9201L
        val trig = baseTime + 120_000L

        // 1. Canonical generation
        val idEpoch0 = DirectBootDeliveryRecord.computeRecordId(DirectBootDeliveryRecord.KIND_QUICK, quickId, trig, 0, "", 0L)
        val idEpoch1 = DirectBootDeliveryRecord.computeRecordId(DirectBootDeliveryRecord.KIND_QUICK, quickId, trig, 0, "", 1L)
        val idEpoch2 = DirectBootDeliveryRecord.computeRecordId(DirectBootDeliveryRecord.KIND_QUICK, quickId, trig, 0, "", 2L)
        assertEquals("delivery_QUICK_${quickId}_trig$trig", idEpoch0)
        assertEquals("delivery_QUICK_${quickId}_epoch1_trig$trig", idEpoch1)
        assertEquals("delivery_QUICK_${quickId}_epoch2_trig$trig", idEpoch2)
        assertNotEquals(idEpoch1, idEpoch2)

        // 2. Persisted pre-D2 (schemaVersion=2, restoreEpoch=7L, legacy recordId) -> ValidWithRecords + settles cleanly
        val preD2LegacyEpoch7 = DirectBootDeliveryRecord(
            recordId = "delivery_QUICK_${quickId}_trig$trig",
            kind = DirectBootDeliveryRecord.KIND_QUICK,
            alarmId = quickId,
            triggerTime = trig,
            deliveredAt = trig + 50L,
            generation = 0,
            instanceToken = "",
            provenance = "BOOT",
            restoreEpoch = 7L,
            schemaVersion = 2
        )
        writeRawLedgerPayload(2, listOf(preD2LegacyEpoch7))
        val statePreD2 = DirectBootDeliveryLedger.readUnacknowledgedRecords(deContext)
        assertTrue("Persisted (schemaVersion=2, restoreEpoch=7, legacy recordId) must parse as ValidWithRecords (got $statePreD2)", statePreD2 is LedgerStorageState.ValidWithRecords)

        database.scheduleAuthorityDao().insertMeta(
            ScheduleAuthorityMeta(id = 1, restoreEpoch = 7L, bootstrapState = "ENFORCED")
        )
        val settleLegacy = DirectBootUnlockReceiver.settleQuickDeliveryWitnessWithRoomReceipt(
            deContext = deContext,
            database = database,
            alarmId = quickId,
            triggerTime = trig,
            nowWallClockMs = trig + 100L
        )
        assertTrue("Pre-D2 persisted legacy Quick record must settle cleanly (got $settleLegacy)", settleLegacy is DirectBootUnlockReceiver.QuickDeWitnessSettlementResult.Settled)
        assertTrue(
            "Settled pre-D2 epoch=7 receipt must suppress under currentEpoch=7",
            AlarmReceiver.isOccurrenceDeliveredByDirectBoot(ceContext, quickId, trig, DirectBootDeliveryRecord.KIND_QUICK)
        )
        database.scheduleAuthorityDao().insertMeta(
            ScheduleAuthorityMeta(id = 1, restoreEpoch = 8L, bootstrapState = "ENFORCED")
        )
        assertFalse(
            "Settled pre-D2 epoch=7 receipt must allow under currentEpoch=8",
            AlarmReceiver.isOccurrenceDeliveredByDirectBoot(ceContext, quickId, trig, DirectBootDeliveryRecord.KIND_QUICK)
        )

        // 3. Persisted schemaVersion=1, restoreEpoch=0L, legacy recordId -> ValidWithRecords
        val v1Legacy = DirectBootDeliveryRecord(
            recordId = "delivery_QUICK_${quickId}_trig$trig",
            kind = DirectBootDeliveryRecord.KIND_QUICK,
            alarmId = quickId,
            triggerTime = trig,
            deliveredAt = trig + 50L,
            generation = 0,
            instanceToken = "",
            provenance = "BOOT",
            restoreEpoch = 0L,
            schemaVersion = 1
        )
        writeRawLedgerPayload(1, listOf(v1Legacy))
        assertTrue(DirectBootDeliveryLedger.readUnacknowledgedRecords(deContext) is LedgerStorageState.ValidWithRecords)

        // 4. Strict new-write enforcement: appendRecord rejects (schemaVersion=2, restoreEpoch=7L, legacy recordId)
        DirectBootServiceTestFixture.clearAllDirectBootPrefs(deContext)
        val appendReject = DirectBootDeliveryLedger.appendRecord(deContext, preD2LegacyEpoch7)
        assertTrue("New append of legacy recordId with restoreEpoch>0 must be rejected (got $appendReject)", appendReject is DeliveryAppendResult.RejectedIneligible)
        assertEquals(
            DeliveryValidationStatus.RECORD_ID_MISMATCH,
            (appendReject as DeliveryAppendResult.RejectedIneligible).status
        )

        // 5. Mismatched _epochX_ rejection (t14 class) & _epoch0_ rejection
        val mismatchedEpoch = preD2LegacyEpoch7.copy(
            recordId = "delivery_QUICK_${quickId}_epoch7_trig$trig",
            restoreEpoch = 99L
        )
        writeRawLedgerPayload(2, listOf(mismatchedEpoch))
        assertTrue("Mismatched _epoch7_ vs restoreEpoch=99 MUST be Corrupt", DirectBootDeliveryLedger.readUnacknowledgedRecords(deContext) is LedgerStorageState.Corrupt)

        val fakeEpoch0 = preD2LegacyEpoch7.copy(
            recordId = "delivery_QUICK_${quickId}_epoch0_trig$trig",
            restoreEpoch = 0L
        )
        writeRawLedgerPayload(2, listOf(fakeEpoch0))
        assertTrue("_epoch0_ recordId MUST be Corrupt", DirectBootDeliveryLedger.readUnacknowledgedRecords(deContext) is LedgerStorageState.Corrupt)

        // 6a. Same-epoch duplicate across legacy & epoched formats -> Corrupt
        val legacyEpoch1 = DirectBootDeliveryRecord(
            recordId = "delivery_QUICK_${quickId}_trig$trig",
            kind = DirectBootDeliveryRecord.KIND_QUICK,
            alarmId = quickId,
            triggerTime = trig,
            deliveredAt = trig + 50L,
            generation = 0,
            instanceToken = "",
            provenance = "BOOT",
            restoreEpoch = 1L,
            schemaVersion = 2
        )
        val canonicalEpoch1 = DirectBootDeliveryRecord.createQuick(
            alarmId = quickId,
            triggerTime = trig,
            deliveredAt = trig + 50L,
            provenance = "BOOT",
            restoreEpoch = 1L
        )
        val canonicalEpoch2 = DirectBootDeliveryRecord.createQuick(
            alarmId = quickId,
            triggerTime = trig,
            deliveredAt = trig + 60L,
            provenance = "POST_RESTORE",
            restoreEpoch = 2L
        )
        writeRawLedgerPayload(2, listOf(legacyEpoch1, canonicalEpoch1))
        assertTrue("Persisted same-epoch duplicate across legacy/epoched formats MUST be Corrupt", DirectBootDeliveryLedger.readUnacknowledgedRecords(deContext) is LedgerStorageState.Corrupt)

        // 6b. Cross-epoch coexistence (legacy epoch=1 + epoched epoch=2) -> ValidWithRecords
        writeRawLedgerPayload(2, listOf(legacyEpoch1, canonicalEpoch2))
        val coexist = DirectBootDeliveryLedger.readUnacknowledgedRecords(deContext) as? LedgerStorageState.ValidWithRecords
        assertNotNull("Cross-epoch coexistence MUST be ValidWithRecords", coexist)
        assertEquals(2, coexist!!.records.size)

        // 6c. appendRecord of canonical epoch=1 over persisted legacy epoch=1 -> DuplicateIgnored (same) / ContentConflict (different)
        writeRawLedgerPayload(2, listOf(legacyEpoch1))
        val dupRes = DirectBootDeliveryLedger.appendRecord(deContext, canonicalEpoch1)
        assertTrue("Same-payload epoched append over legacy record must be DuplicateIgnored (got $dupRes)", dupRes is DeliveryAppendResult.DuplicateIgnored)

        val conflictRes = DirectBootDeliveryLedger.appendRecord(
            deContext,
            canonicalEpoch1.copy(deliveredAt = trig + 999L)
        )
        assertTrue("Different-payload epoched append over legacy record must be ContentConflict (got $conflictRes)", conflictRes is DeliveryAppendResult.ContentConflict)
        val afterConflict = DirectBootDeliveryLedger.readUnacknowledgedRecords(deContext) as? LedgerStorageState.ValidWithRecords
        assertEquals("Never dual-persist same-epoch Quick record", 1, afterConflict!!.records.size)
    }

    // =========================================================================
    // N3 (H3-01b): COMPLETED Session with refireEpochMs = 0L Evacuates T3 & Retains T4
    // =========================================================================
    @Test
    fun n3_h3_01b_completedSessionWithClearedRefireEpochEvacuatesProvenAndRetainsUnproven() = runBlocking {
        val alarmId = 9301L
        val t1 = baseTime + 60_000L
        val t3 = t1 + 600_000L
        val t4 = t3 + 600_000L

        insertSessionWithTombstone(
            AlarmSessionEntity(
                sessionId = "sess-9301",
                admissionKey = "adm-9301-t1",
                alarmId = alarmId,
                originKind = Alarm.KIND_NORMAL,
                originScheduleKind = "ONE_TIME",
                generation = 1,
                revision = 1,
                fireId = AlarmIncidentEvent.fireIdFor(alarmId, t1),
                occurrenceKey = "normal_${alarmId}_$t1",
                canonicalBaseTriggerMs = t1,
                scheduledTargetEpochMs = t1,
                sessionState = "COMPLETED",
                sessionVersion = 5L,
                creationSequence = 1L,
                snoozeCount = 2,
                refireEpochMs = 0L, // PureSessionTransitionEvaluator clears refireEpochMs on COMPLETED
                createdAtEpochMs = t1,
                createdElapsedRealtimeMs = 10_000L,
                bootCount = bootCount,
                updatedAtEpochMs = t3 + 5_000L,
                absoluteDeadlineEpochMs = t1 + 18_000_000L,
                configurationSnapshotJson = "{}",
                terminalReason = "DISMISSED",
                completedAtEpochMs = t3 + 5_000L,
                fgTimerState = "TERMINAL"
            )
        )
        database.alarmEventDao().insert(
            AlarmEvent(
                alarmId = alarmId,
                alarmLabel = "Cleared Refire",
                scheduledTime = t1,
                firedAt = t3 + 10L,
                action = AlarmEvent.ACTION_DISMISSED,
                actionAt = t3 + 5_000L,
                snoozeCount = 2,
                dayOfWeek = 1
            )
        )
        insertIncident(alarmId, t3, "DISMISSED")

        val recT3 = DirectBootDeliveryRecord.createNormal(
            alarmId = alarmId, triggerTime = t3, deliveredAt = t3 + 10L,
            generation = 1, instanceToken = "legacy_claim_$alarmId",
            provenance = DirectBootDeliveryRecord.PROVENANCE_LEGACY_DELIVERY, restoreEpoch = 1L
        )
        val recT4 = DirectBootDeliveryRecord.createNormal(
            alarmId = alarmId, triggerTime = t4, deliveredAt = t4 + 10L,
            generation = 1, instanceToken = "legacy_claim_$alarmId",
            provenance = DirectBootDeliveryRecord.PROVENANCE_LEGACY_DELIVERY, restoreEpoch = 1L
        )
        assertTrue(DirectBootDeliveryLedger.appendRecord(deContext, recT3) is DeliveryAppendResult.Appended)
        assertTrue(DirectBootDeliveryLedger.appendRecord(deContext, recT4) is DeliveryAppendResult.Appended)
        assertTrue(DirectBootCeTakeoverStore.recordDelivered(ceContext, recT3, t3 + 20L) is CeTakeoverIntakeResult.RecordedConfirmed)
        assertTrue(DirectBootCeTakeoverStore.recordDelivered(ceContext, recT4, t4 + 20L) is CeTakeoverIntakeResult.RecordedConfirmed)

        val res = DirectBootUnlockReceiver.runUnlockedRecovery(ceContext, deContext, ceContext, database)
        assertTrue("Recovery must succeed (got $res)", res !is DirectBootEventConsumerEngine.ConsumerExecutionResult.Rejected)

        val deAfter = DirectBootDeliveryLedger.readUnacknowledgedRecords(deContext) as? LedgerStorageState.ValidWithRecords
        assertNotNull(deAfter)
        assertFalse("Proven T3 must be evacuated from DE even with refireEpochMs=0L", deAfter!!.records.any { it.recordId == recT3.recordId })
        assertTrue("Unproven T4 of same alarmId must stay in DE", deAfter.records.any { it.recordId == recT4.recordId })

        val ceAfter = DirectBootCeTakeoverStore.inspectStorageState(ceContext) as? CeTakeoverStorageState.ValidWithRecords
        assertNotNull(ceAfter)
        assertFalse("Proven T3 must be released from CE", ceAfter!!.records.any { it.triggerTime == t3 })
        assertTrue("Unproven T4 must remain in CE", ceAfter.records.any { it.triggerTime == t4 })
    }

    // =========================================================================
    // N4 (H4-02b): Trimmed AlarmEvent with COMPLETED Session Fails Closed
    // =========================================================================
    @Test
    fun n4_h4_02b_trimmedAlarmEventWithCompletedSessionFailsClosed() = runBlocking {
        val alarmId = 9401L
        val t1 = baseTime + 60_000L
        val t3 = t1 + 600_000L

        insertSessionWithTombstone(
            AlarmSessionEntity(
                sessionId = "sess-9401",
                admissionKey = "adm-9401-t1",
                alarmId = alarmId,
                originKind = Alarm.KIND_NORMAL,
                originScheduleKind = "ONE_TIME",
                generation = 1,
                revision = 1,
                fireId = AlarmIncidentEvent.fireIdFor(alarmId, t1),
                occurrenceKey = "normal_${alarmId}_$t1",
                canonicalBaseTriggerMs = t1,
                scheduledTargetEpochMs = t1,
                sessionState = "COMPLETED",
                sessionVersion = 5L,
                creationSequence = 1L,
                snoozeCount = 2,
                refireEpochMs = t3,
                createdAtEpochMs = t1,
                createdElapsedRealtimeMs = 10_000L,
                bootCount = bootCount,
                updatedAtEpochMs = t3 + 5_000L,
                absoluteDeadlineEpochMs = t1 + 18_000_000L,
                configurationSnapshotJson = "{}",
                terminalReason = "DISMISSED",
                completedAtEpochMs = t3 + 5_000L,
                fgTimerState = "TERMINAL"
            )
        )
        insertIncident(alarmId, t3, "DISMISSED")
        // Insert AlarmEvent for alarmId then trim it away via newer unrelated events
        database.alarmEventDao().insert(
            AlarmEvent(
                alarmId = alarmId, alarmLabel = "Trimmed", scheduledTime = t1,
                firedAt = t3, action = AlarmEvent.ACTION_DISMISSED, actionAt = t3 + 1_000L,
                snoozeCount = 2, dayOfWeek = 1
            )
        )
        for (i in 1..3) {
            database.alarmEventDao().insert(
                AlarmEvent(
                    alarmId = 9490L + i, alarmLabel = "Newer $i", scheduledTime = t3 + i * 60_000L,
                    firedAt = t3 + i * 60_000L, action = AlarmEvent.ACTION_DISMISSED,
                    actionAt = t3 + i * 60_000L + 1_000L, dayOfWeek = 1
                )
            )
        }
        database.alarmEventDao().trimToLatest(2)
        assertTrue(database.alarmEventDao().findFinalTerminalEventsForAlarm(alarmId).isEmpty())

        val rec = DirectBootDeliveryRecord.createNormal(
            alarmId = alarmId, triggerTime = t3, deliveredAt = t3 + 10L,
            generation = 1, instanceToken = "legacy_claim_$alarmId",
            provenance = DirectBootDeliveryRecord.PROVENANCE_LEGACY_DELIVERY, restoreEpoch = 1L
        )
        assertTrue(DirectBootDeliveryLedger.appendRecord(deContext, rec) is DeliveryAppendResult.Appended)
        assertTrue(DirectBootCeTakeoverStore.recordDelivered(ceContext, rec, t3 + 20L) is CeTakeoverIntakeResult.RecordedConfirmed)

        DirectBootUnlockReceiver.runUnlockedRecovery(ceContext, deContext, ceContext, database)

        val deAfter = DirectBootDeliveryLedger.readUnacknowledgedRecords(deContext) as? LedgerStorageState.ValidWithRecords
        assertNotNull("Trimmed AlarmEvent MUST fail closed and retain DE", deAfter)
        assertTrue(deAfter!!.records.any { it.recordId == rec.recordId })

        val ceAfter = DirectBootCeTakeoverStore.inspectStorageState(ceContext) as? CeTakeoverStorageState.ValidWithRecords
        assertNotNull("Trimmed AlarmEvent MUST fail closed and retain CE", ceAfter)
        assertTrue(ceAfter!!.records.any { it.alarmId == alarmId && it.triggerTime == t3 })
    }

    // =========================================================================
    // N5 (H4-03b): Contract A (DAO Throw Zero Mutation) & Contract B (CE Retry)
    // =========================================================================
    @Test
    fun n5_h4_03b_contractADaoFailureZeroMutationAndContractBCeRetryConvergence() = runBlocking {
        val alarmId = 9501L
        val trig = baseTime + 180_000L
        val rec = DirectBootDeliveryRecord.createNormal(
            alarmId = alarmId, triggerTime = trig, deliveredAt = trig + 10L,
            generation = 1, instanceToken = "legacy_claim_$alarmId",
            provenance = DirectBootDeliveryRecord.PROVENANCE_LEGACY_DELIVERY, restoreEpoch = 1L
        )
        assertTrue(DirectBootDeliveryLedger.appendRecord(deContext, rec) is DeliveryAppendResult.Appended)
        assertTrue(DirectBootCeTakeoverStore.recordDelivered(ceContext, rec, trig + 20L) is CeTakeoverIntakeResult.RecordedConfirmed)
        database.alarmEventDao().insert(
            AlarmEvent(
                alarmId = alarmId, alarmLabel = "N5", scheduledTime = trig,
                firedAt = trig + 5L, action = AlarmEvent.ACTION_DISMISSED,
                actionAt = trig + 5_000L, dayOfWeek = 1
            )
        )

        val deBefore = DirectBootDeliveryLedger.getRawPayload(deContext)
        val ceBefore = ceContext.getSharedPreferences(DirectBootCeTakeoverStore.PREFS_NAME, Context.MODE_PRIVATE)
            .getString(DirectBootCeTakeoverStore.KEY_CE_TAKEOVER_PAYLOAD, null)

        // Contract A-1: AlarmSessionDao throws
        val failingSessionDao = spyk(database.alarmSessionDao()) {
            coEvery { getCompletedSessionsForAlarm(any()) } throws RuntimeException("Session DAO failure")
        }
        val spyDb1 = spyk(database) { every { alarmSessionDao() } returns failingSessionDao }
        val r1 = DirectBootUnlockReceiver.runUnlockedRecovery(ceContext, deContext, ceContext, spyDb1)
        assertTrue(r1 is DirectBootEventConsumerEngine.ConsumerExecutionResult.Rejected)
        assertEquals(deBefore, DirectBootDeliveryLedger.getRawPayload(deContext))
        assertEquals(ceBefore, ceContext.getSharedPreferences(DirectBootCeTakeoverStore.PREFS_NAME, Context.MODE_PRIVATE).getString(DirectBootCeTakeoverStore.KEY_CE_TAKEOVER_PAYLOAD, null))

        // Contract A-2: AlarmIncidentEventDao throws
        val failingIncidentDao = spyk(database.alarmIncidentEventDao()) {
            coEvery { findSucceededIncidentsByOccurrence(any(), any()) } throws RuntimeException("Incident DAO failure")
        }
        val spyDb2 = spyk(database) { every { alarmIncidentEventDao() } returns failingIncidentDao }
        val r2 = DirectBootUnlockReceiver.runUnlockedRecovery(ceContext, deContext, ceContext, spyDb2)
        assertTrue(r2 is DirectBootEventConsumerEngine.ConsumerExecutionResult.Rejected)
        assertEquals(deBefore, DirectBootDeliveryLedger.getRawPayload(deContext))
        assertEquals(ceBefore, ceContext.getSharedPreferences(DirectBootCeTakeoverStore.PREFS_NAME, Context.MODE_PRIVATE).getString(DirectBootCeTakeoverStore.KEY_CE_TAKEOVER_PAYLOAD, null))

        // Contract A-3: AlarmDao throws
        val failingAlarmDao = spyk(database.alarmDao()) {
            coEvery { getById(any()) } throws RuntimeException("AlarmDao failure")
        }
        val spyDb3 = spyk(database) { every { alarmDao() } returns failingAlarmDao }
        val r3 = DirectBootUnlockReceiver.runUnlockedRecovery(ceContext, deContext, ceContext, spyDb3)
        assertTrue(r3 is DirectBootEventConsumerEngine.ConsumerExecutionResult.Rejected)
        assertEquals(deBefore, DirectBootDeliveryLedger.getRawPayload(deContext))
        assertEquals(ceBefore, ceContext.getSharedPreferences(DirectBootCeTakeoverStore.PREFS_NAME, Context.MODE_PRIVATE).getString(DirectBootCeTakeoverStore.KEY_CE_TAKEOVER_PAYLOAD, null))

        // Contract B: Pass 1 evacuates DE, CE commitSeam fails -> Pass 2 independently re-discovers & releases CE
        DirectBootCeTakeoverStore.commitSeam = { _, _ -> false }
        val pass1 = DirectBootUnlockReceiver.runUnlockedRecovery(ceContext, deContext, ceContext, database)
        assertTrue("Pass 1 with CE commit failure must reject (got $pass1)", pass1 is DirectBootEventConsumerEngine.ConsumerExecutionResult.Rejected)
        val deAfterPass1 = DirectBootDeliveryLedger.readUnacknowledgedRecords(deContext)
        assertTrue("DE should have been evacuated in Phase 2 (got $deAfterPass1)", deAfterPass1 is LedgerStorageState.ValidEmpty || deAfterPass1 is LedgerStorageState.Absent)
        val ceAfterPass1 = DirectBootCeTakeoverStore.inspectStorageState(ceContext) as? CeTakeoverStorageState.ValidWithRecords
        assertNotNull("CE record must remain after Pass 1 commit failure", ceAfterPass1)
        assertEquals(1, ceAfterPass1!!.records.size)

        // Restore CE commitSeam and execute Pass 2
        DirectBootCeTakeoverStore.resetSeamsForTesting()
        DirectBootCeTakeoverStore.unlockGateSeam = { true }
        val pass2 = DirectBootUnlockReceiver.runUnlockedRecovery(ceContext, deContext, ceContext, database)
        assertTrue("Pass 2 must succeed and converge CE orphan (got $pass2)", pass2 !is DirectBootEventConsumerEngine.ConsumerExecutionResult.Rejected)
        val ceAfterPass2 = DirectBootCeTakeoverStore.inspectStorageState(ceContext)
        assertTrue("CE orphan must be independently re-discovered and released on Pass 2 (got $ceAfterPass2)", ceAfterPass2 is CeTakeoverStorageState.ValidEmpty || ceAfterPass2 is CeTakeoverStorageState.Absent)
    }

    // =========================================================================
    // N6 (H4-01b): HANDOVER_PENDING, Corrupt Owner & Mid-Consumer Promotion
    // =========================================================================
    @Test
    fun n6_h4_01b_handoverPendingCorruptAndMidConsumerOwnerPromotion() = runBlocking {
        val alarmId = 9601L
        val trig = baseTime + 240_000L
        val token = "v2_n6_$alarmId"
        val bootProv = BootProvenance(bootCount = bootCount.toInt(), lastElapsedRealtime = 50_000L, bootEpochEstimateMs = baseTime - 50_000L)

        // Seed IDLE owner -> seq 1
        val idleRes = DirectBootDurableOwnerStore.write(
            deContext,
            DirectBootDurableOwnerStore.createInitialIdle(bootProv, nowEpochMs = trig),
            expectedOwnerSeq = 0L
        ) as OwnerWriteResult.Success

        val v2De = DirectBootDeliveryRecord.createNormal(
            alarmId = alarmId, triggerTime = trig, deliveredAt = trig + 10L,
            generation = 1, instanceToken = token, provenance = "BOOT", restoreEpoch = 2L
        )
        val v2Witness = DirectBootFiredWitnessRecord.createNormal(
            alarmId = alarmId, triggerTime = trig, generation = 1, instanceToken = token,
            restoreEpoch = 2L, deliveryMode = DirectBootFiredWitnessRecord.MODE_SOUND_AND_VIBRATION,
            deliveryOutcome = DirectBootFiredWitnessRecord.OUTCOME_OUTPUT_START_ACCEPTED, observedAtEpochMs = trig + 15L
        )
        assertTrue(DirectBootDeliveryLedger.appendRecord(deContext, v2De) is DeliveryAppendResult.Appended)
        assertTrue(DirectBootFiredWitnessLedger.appendWitness(deContext, v2Witness) is WitnessAppendResult.Appended)
        assertTrue(DirectBootCeTakeoverStore.recordDelivered(ceContext, v2De, trig + 20L) is CeTakeoverIntakeResult.RecordedConfirmed)

        // Part A1: HANDOVER_PENDING protects (alarmId, trig)
        val handoverOwner = DirectBootDurableOwner(
            state = OwnerState.HANDOVER_PENDING,
            ownerSeq = idleRes.owner.ownerSeq,
            bootProvenance = bootProv,
            handoverClaim = HandoverClaim("ho-9601", alarmId, trig, 1, token, 2L),
            activeSession = null,
            updatedAtEpochMs = trig + 25L
        )
        val hoRes = DirectBootDurableOwnerStore.write(deContext, handoverOwner, expectedOwnerSeq = idleRes.owner.ownerSeq) as OwnerWriteResult.Success

        val resHandover = DirectBootEventConsumerEngine.consumePendingTakeoverRecords(ceContext, ceContext, database, gate)
        assertTrue("HANDOVER_PENDING must defer retirement (got $resHandover)", resHandover is DirectBootEventConsumerEngine.ConsumerExecutionResult.IncompleteRetirement)
        assertTrue((DirectBootDeliveryLedger.readUnacknowledgedRecords(deContext) as LedgerStorageState.ValidWithRecords).records.any { it.recordId == v2De.recordId })
        assertTrue((DirectBootFiredWitnessLedger.readWitnesses(deContext) as WitnessLedgerState.ValidWithRecords).records.any { it.recordId == v2Witness.recordId })
        assertTrue((DirectBootCeTakeoverStore.inspectStorageState(ceContext) as CeTakeoverStorageState.ValidWithRecords).records.any { it.sourceRecordId == v2De.recordId })

        // Part A2: Corrupt DurableOwnerStore rejects fail-closed
        val ownerPrefs = deContext.getSharedPreferences(DirectBootDurableOwnerStore.PREFS_NAME, Context.MODE_PRIVATE)
        val validOwnerRaw = ownerPrefs.getString(DirectBootDurableOwnerStore.KEY_DIRECT_BOOT_DURABLE_OWNER, null)
        assertTrue(ownerPrefs.edit().putString(DirectBootDurableOwnerStore.KEY_DIRECT_BOOT_DURABLE_OWNER, "{not-valid-json").commit())
        val resCorrupt = DirectBootEventConsumerEngine.consumePendingTakeoverRecords(ceContext, ceContext, database, gate)
        assertTrue("Corrupt owner store must reject fail-closed (got $resCorrupt)", resCorrupt is DirectBootEventConsumerEngine.ConsumerExecutionResult.Rejected)
        assertTrue((DirectBootDeliveryLedger.readUnacknowledgedRecords(deContext) as LedgerStorageState.ValidWithRecords).records.any { it.recordId == v2De.recordId })
        assertTrue((DirectBootFiredWitnessLedger.readWitnesses(deContext) as WitnessLedgerState.ValidWithRecords).records.any { it.recordId == v2Witness.recordId })

        // Restore valid owner & transition HANDOVER_PENDING -> IDLE
        assertTrue(ownerPrefs.edit().putString(DirectBootDurableOwnerStore.KEY_DIRECT_BOOT_DURABLE_OWNER, validOwnerRaw).commit())
        val idleAgain = DirectBootDurableOwnerStore.write(
            deContext,
            DirectBootDurableOwner(
                state = OwnerState.IDLE, ownerSeq = hoRes.owner.ownerSeq,
                bootProvenance = bootProv, handoverClaim = null, activeSession = null,
                updatedAtEpochMs = trig + 30L
            ),
            expectedOwnerSeq = hoRes.owner.ownerSeq
        ) as OwnerWriteResult.Success

        // Part B: Mid-consumer promotion between Step 1 and Step 2+3 via preStep2HookSeam
        var promotedMidConsumer = false
        var activeSeq = 0L
        DirectBootEventConsumerEngine.preStep2HookSeam = {
            if (!promotedMidConsumer) {
                promotedMidConsumer = true
                val promo = DirectBootDurableOwnerStore.write(
                    deContext,
                    DirectBootDurableOwner(
                        state = OwnerState.V2_ACTIVE,
                        ownerSeq = idleAgain.owner.ownerSeq,
                        bootProvenance = bootProv,
                        handoverClaim = null,
                        activeSession = ActiveOwnerSession(alarmId, trig, 1, token, 2L),
                        updatedAtEpochMs = trig + 40L
                    ),
                    expectedOwnerSeq = idleAgain.owner.ownerSeq
                ) as OwnerWriteResult.Success
                activeSeq = promo.owner.ownerSeq
            }
        }

        val resMid = DirectBootEventConsumerEngine.consumePendingTakeoverRecords(ceContext, ceContext, database, gate)
        assertTrue(promotedMidConsumer)
        assertTrue("Mid-consumer promotion must stop Step 2+3 atomically (got $resMid)", resMid is DirectBootEventConsumerEngine.ConsumerExecutionResult.IncompleteRetirement)
        assertTrue("BOTH DE DeliveryLedger preserved", (DirectBootDeliveryLedger.readUnacknowledgedRecords(deContext) as LedgerStorageState.ValidWithRecords).records.any { it.recordId == v2De.recordId })
        assertTrue("BOTH DE FiredWitnessLedger preserved", (DirectBootFiredWitnessLedger.readWitnesses(deContext) as WitnessLedgerState.ValidWithRecords).records.any { it.recordId == v2Witness.recordId })
        assertTrue("CE slot preserved", (DirectBootCeTakeoverStore.inspectStorageState(ceContext) as CeTakeoverStorageState.ValidWithRecords).records.any { it.sourceRecordId == v2De.recordId })

        // Transition V2_ACTIVE -> IDLE and retry -> full convergence
        DirectBootEventConsumerEngine.preStep2HookSeam = {}
        assertTrue(
            DirectBootDurableOwnerStore.write(
                deContext,
                DirectBootDurableOwner(
                    state = OwnerState.IDLE, ownerSeq = activeSeq,
                    bootProvenance = bootProv, handoverClaim = null, activeSession = null,
                    updatedAtEpochMs = trig + 50L
                ),
                expectedOwnerSeq = activeSeq
            ) is OwnerWriteResult.Success
        )

        val resFinal = DirectBootEventConsumerEngine.consumePendingTakeoverRecords(ceContext, ceContext, database, gate)
        assertTrue("Retry after IDLE must converge to Success (got $resFinal)", resFinal is DirectBootEventConsumerEngine.ConsumerExecutionResult.Success)
        assertTrue(DirectBootDeliveryLedger.readUnacknowledgedRecords(deContext) is LedgerStorageState.ValidEmpty)
        assertTrue(DirectBootFiredWitnessLedger.readWitnesses(deContext) is WitnessLedgerState.ValidEmpty)
        assertTrue(DirectBootCeTakeoverStore.inspectStorageState(ceContext) is CeTakeoverStorageState.ValidEmpty)
    }

    // =========================================================================
    // N7 (H3-03b): Live V2_ACTIVE Owner Injected During CE Orphan Release
    // =========================================================================
    @Test
    fun n7_h3_03b_midFlightV2ActiveOwnerDuringCeOrphanReleaseBlocksPreCommitGuard() = runBlocking {
        val alarmId = 9701L
        val trig = baseTime + 300_000L
        val bootProv = BootProvenance(bootCount = bootCount.toInt(), lastElapsedRealtime = 50_000L, bootEpochEstimateMs = baseTime - 50_000L)

        val idleRes = DirectBootDurableOwnerStore.write(
            deContext,
            DirectBootDurableOwnerStore.createInitialIdle(bootProv, nowEpochMs = trig),
            expectedOwnerSeq = 0L
        ) as OwnerWriteResult.Success

        val rec = DirectBootDeliveryRecord.createNormal(
            alarmId = alarmId, triggerTime = trig, deliveredAt = trig + 10L,
            generation = 1, instanceToken = "legacy_claim_$alarmId",
            provenance = DirectBootDeliveryRecord.PROVENANCE_LEGACY_DELIVERY, restoreEpoch = 1L
        )
        assertTrue(DirectBootDeliveryLedger.appendRecord(deContext, rec) is DeliveryAppendResult.Appended)
        assertTrue(DirectBootCeTakeoverStore.recordDelivered(ceContext, rec, trig + 20L) is CeTakeoverIntakeResult.RecordedConfirmed)
        database.alarmEventDao().insert(
            AlarmEvent(
                alarmId = alarmId, alarmLabel = "N7", scheduledTime = trig,
                firedAt = trig + 5L, action = AlarmEvent.ACTION_DISMISSED,
                actionAt = trig + 5_000L, dayOfWeek = 1
            )
        )

        var injected = false
        DirectBootCeTakeoverStore.readbackSeam = { prefs ->
            val inRelease = Thread.currentThread().stackTrace.any { it.methodName.contains("releaseSlotWithResult") }
            if (inRelease && !injected) {
                injected = true
                val activeOwner = DirectBootDurableOwner(
                    state = OwnerState.V2_ACTIVE,
                    ownerSeq = idleRes.owner.ownerSeq,
                    bootProvenance = bootProv,
                    handoverClaim = null,
                    activeSession = ActiveOwnerSession(alarmId, trig, 1, "v2_live_$alarmId", 2L),
                    updatedAtEpochMs = trig + 30L
                )
                assertTrue(
                    DirectBootDurableOwnerStore.write(deContext, activeOwner, expectedOwnerSeq = idleRes.owner.ownerSeq) is OwnerWriteResult.Success
                )
            }
            prefs.getString(DirectBootCeTakeoverStore.KEY_CE_TAKEOVER_PAYLOAD, null)
        }

        DirectBootUnlockReceiver.runUnlockedRecovery(ceContext, deContext, ceContext, database)
        assertTrue("Seam must have injected V2_ACTIVE owner inside releaseSlotWithResult", injected)

        val ceAfter = DirectBootCeTakeoverStore.inspectStorageState(ceContext) as? CeTakeoverStorageState.ValidWithRecords
        assertNotNull("preCommitGuard MUST preserve CE record when V2_ACTIVE owner appears mid-flight", ceAfter)
        assertTrue(ceAfter!!.records.any { it.alarmId == alarmId && it.triggerTime == trig })
    }

    // =========================================================================
    // N8 (C1-CrashRetry): Step 3 Witness Commit Failure -> Preserves CE -> Converges
    // =========================================================================
    @Test
    fun n8_c1_step3WitnessCommitFailurePreservesCeAndConvergesAfterIdle() = runBlocking {
        val alarmId = 9801L
        val trig = baseTime + 360_000L
        val token = "v2_n8_$alarmId"
        val bootProv = BootProvenance(bootCount = bootCount.toInt(), lastElapsedRealtime = 50_000L, bootEpochEstimateMs = baseTime - 50_000L)

        val idleRes = DirectBootDurableOwnerStore.write(
            deContext,
            DirectBootDurableOwnerStore.createInitialIdle(bootProv, nowEpochMs = trig),
            expectedOwnerSeq = 0L
        ) as OwnerWriteResult.Success

        val v2De = DirectBootDeliveryRecord.createNormal(
            alarmId = alarmId, triggerTime = trig, deliveredAt = trig + 10L,
            generation = 1, instanceToken = token, provenance = "BOOT", restoreEpoch = 2L
        )
        val v2Witness = DirectBootFiredWitnessRecord.createNormal(
            alarmId = alarmId, triggerTime = trig, generation = 1, instanceToken = token,
            restoreEpoch = 2L, deliveryMode = DirectBootFiredWitnessRecord.MODE_SOUND_AND_VIBRATION,
            deliveryOutcome = DirectBootFiredWitnessRecord.OUTCOME_OUTPUT_START_ACCEPTED, observedAtEpochMs = trig + 15L
        )
        assertTrue(DirectBootDeliveryLedger.appendRecord(deContext, v2De) is DeliveryAppendResult.Appended)
        assertTrue(DirectBootFiredWitnessLedger.appendWitness(deContext, v2Witness) is WitnessAppendResult.Appended)
        assertTrue(DirectBootCeTakeoverStore.recordDelivered(ceContext, v2De, trig + 20L) is CeTakeoverIntakeResult.RecordedConfirmed)

        // Pass 1: Fail Step 3 Witness commit after Step 2 DE Ledger commit succeeds
        DirectBootFiredWitnessLedger.commitSeam = { false }
        val pass1 = DirectBootEventConsumerEngine.consumePendingTakeoverRecords(ceContext, ceContext, database, gate)
        assertTrue("Pass 1 must return IncompleteRetirement (got $pass1)", pass1 is DirectBootEventConsumerEngine.ConsumerExecutionResult.IncompleteRetirement)
        val inc1 = pass1 as DirectBootEventConsumerEngine.ConsumerExecutionResult.IncompleteRetirement
        assertEquals(1, inc1.deAcknowledgedCount)
        assertEquals(0, inc1.witnessAcknowledgedCount)
        assertEquals(0, inc1.ceSlotsReleasedCount)

        // Verify CE slot is NOT released and Witness still intact
        assertTrue(DirectBootDeliveryLedger.readUnacknowledgedRecords(deContext) is LedgerStorageState.ValidEmpty)
        assertTrue((DirectBootFiredWitnessLedger.readWitnesses(deContext) as WitnessLedgerState.ValidWithRecords).records.any { it.recordId == v2Witness.recordId })
        assertTrue((DirectBootCeTakeoverStore.inspectStorageState(ceContext) as CeTakeoverStorageState.ValidWithRecords).records.any { it.sourceRecordId == v2De.recordId })

        // Pass 2: Restore commitSeam, but Owner becomes V2_ACTIVE -> must defer
        DirectBootFiredWitnessLedger.commitSeam = { editor -> editor.commit() }
        val activeRes = DirectBootDurableOwnerStore.write(
            deContext,
            DirectBootDurableOwner(
                state = OwnerState.V2_ACTIVE, ownerSeq = idleRes.owner.ownerSeq,
                bootProvenance = bootProv, handoverClaim = null,
                activeSession = ActiveOwnerSession(alarmId, trig, 1, token, 2L),
                updatedAtEpochMs = trig + 30L
            ),
            expectedOwnerSeq = idleRes.owner.ownerSeq
        ) as OwnerWriteResult.Success

        val pass2 = DirectBootEventConsumerEngine.consumePendingTakeoverRecords(ceContext, ceContext, database, gate)
        assertTrue("Pass 2 while V2_ACTIVE must defer (got $pass2)", pass2 is DirectBootEventConsumerEngine.ConsumerExecutionResult.IncompleteRetirement)
        assertTrue((DirectBootFiredWitnessLedger.readWitnesses(deContext) as WitnessLedgerState.ValidWithRecords).records.any { it.recordId == v2Witness.recordId })
        assertTrue((DirectBootCeTakeoverStore.inspectStorageState(ceContext) as CeTakeoverStorageState.ValidWithRecords).records.any { it.sourceRecordId == v2De.recordId })

        // Pass 3: Owner returns to IDLE -> converges cleanly (AlreadyConsumed -> AlreadyAcknowledgedConfirmed -> Witness ACK -> CE Released)
        assertTrue(
            DirectBootDurableOwnerStore.write(
                deContext,
                DirectBootDurableOwner(
                    state = OwnerState.IDLE, ownerSeq = activeRes.owner.ownerSeq,
                    bootProvenance = bootProv, handoverClaim = null, activeSession = null,
                    updatedAtEpochMs = trig + 40L
                ),
                expectedOwnerSeq = activeRes.owner.ownerSeq
            ) is OwnerWriteResult.Success
        )

        val pass3 = DirectBootEventConsumerEngine.consumePendingTakeoverRecords(ceContext, ceContext, database, gate)
        assertTrue("Pass 3 after IDLE must converge to Success (got $pass3)", pass3 is DirectBootEventConsumerEngine.ConsumerExecutionResult.Success)
        assertTrue(DirectBootDeliveryLedger.readUnacknowledgedRecords(deContext) is LedgerStorageState.ValidEmpty)
        assertTrue(DirectBootFiredWitnessLedger.readWitnesses(deContext) is WitnessLedgerState.ValidEmpty)
        assertTrue(DirectBootCeTakeoverStore.inspectStorageState(ceContext) is CeTakeoverStorageState.ValidEmpty)
    }

    // =========================================================================
    // N9 (C4-Adversarial): All 5 C4 Counterexamples Fail-Closed RETAIN
    // =========================================================================
    @Test
    fun n9_c4_adversarialLegacyTerminalProofCounterexamplesAllRetain() = runBlocking {
        // (a) Intermediate T2 (incident reasonCode="SNOOZED") must be RETAINED while T3 is DISMISSED
        run {
            val id = 9901L
            val t1 = baseTime + 10_000L
            val t2 = t1 + 300_000L
            val t3 = t2 + 300_000L
            insertSessionWithTombstone(
                AlarmSessionEntity(
                    sessionId = "sess-$id", admissionKey = "adm-$id", alarmId = id,
                    originKind = Alarm.KIND_NORMAL, originScheduleKind = "ONE_TIME",
                    generation = 1, revision = 1, fireId = AlarmIncidentEvent.fireIdFor(id, t1),
                    occurrenceKey = "normal_${id}_$t1", canonicalBaseTriggerMs = t1, scheduledTargetEpochMs = t1,
                    sessionState = "COMPLETED", sessionVersion = 5L, creationSequence = 1L, snoozeCount = 2,
                    refireEpochMs = t3, createdAtEpochMs = t1, createdElapsedRealtimeMs = 1L, bootCount = bootCount,
                    updatedAtEpochMs = t3 + 5_000L, absoluteDeadlineEpochMs = t1 + 18_000_000L,
                    configurationSnapshotJson = "{}", terminalReason = "DISMISSED",
                    completedAtEpochMs = t3 + 5_000L, fgTimerState = "TERMINAL"
                )
            )
            database.alarmEventDao().insert(
                AlarmEvent(alarmId = id, alarmLabel = "a", scheduledTime = t1, firedAt = t3, action = AlarmEvent.ACTION_DISMISSED, actionAt = t3 + 1_000L, snoozeCount = 2, dayOfWeek = 1)
            )
            insertIncident(id, t2, "SNOOZED")
            val recT2 = DirectBootDeliveryRecord.createNormal(id, t2, t2 + 5L, 1, "legacy_claim_$id", DirectBootDeliveryRecord.PROVENANCE_LEGACY_DELIVERY, 1L)
            assertTrue(DirectBootDeliveryLedger.appendRecord(deContext, recT2) is DeliveryAppendResult.Appended)
            assertTrue(DirectBootCeTakeoverStore.recordDelivered(ceContext, recT2, t2 + 10L) is CeTakeoverIntakeResult.RecordedConfirmed)

            DirectBootUnlockReceiver.runUnlockedRecovery(ceContext, deContext, ceContext, database)
            assertTrue("(a) Intermediate T2 with SNOOZED incident MUST stay in DE", (DirectBootDeliveryLedger.readUnacknowledgedRecords(deContext) as LedgerStorageState.ValidWithRecords).records.any { it.recordId == recT2.recordId })
            assertTrue("(a) Intermediate T2 MUST stay in CE", (DirectBootCeTakeoverStore.inspectStorageState(ceContext) as CeTakeoverStorageState.ValidWithRecords).records.any { it.alarmId == id && it.triggerTime == t2 })
        }

        // (b) Terminal Reason mismatch (Session=DISMISSED, Event=DISMISSED, Incident=MISSED) -> RETAIN
        run {
            val id = 9902L
            val t1 = baseTime + 20_000L
            val t3 = t1 + 600_000L
            insertSessionWithTombstone(
                AlarmSessionEntity(
                    sessionId = "sess-$id", admissionKey = "adm-$id", alarmId = id,
                    originKind = Alarm.KIND_NORMAL, originScheduleKind = "ONE_TIME",
                    generation = 1, revision = 1, fireId = AlarmIncidentEvent.fireIdFor(id, t1),
                    occurrenceKey = "normal_${id}_$t1", canonicalBaseTriggerMs = t1, scheduledTargetEpochMs = t1,
                    sessionState = "COMPLETED", sessionVersion = 5L, creationSequence = 2L, snoozeCount = 1,
                    refireEpochMs = t3, createdAtEpochMs = t1, createdElapsedRealtimeMs = 1L, bootCount = bootCount,
                    updatedAtEpochMs = t3 + 5_000L, absoluteDeadlineEpochMs = t1 + 18_000_000L,
                    configurationSnapshotJson = "{}", terminalReason = "DISMISSED",
                    completedAtEpochMs = t3 + 5_000L, fgTimerState = "TERMINAL"
                )
            )
            database.alarmEventDao().insert(
                AlarmEvent(alarmId = id, alarmLabel = "b", scheduledTime = t1, firedAt = t3, action = AlarmEvent.ACTION_DISMISSED, actionAt = t3 + 1_000L, snoozeCount = 1, dayOfWeek = 1)
            )
            insertIncident(id, t3, "MISSED") // Mismatched family vs DISMISSED!
            val rec = DirectBootDeliveryRecord.createNormal(id, t3, t3 + 5L, 1, "legacy_claim_$id", DirectBootDeliveryRecord.PROVENANCE_LEGACY_DELIVERY, 1L)
            assertTrue(DirectBootDeliveryLedger.appendRecord(deContext, rec) is DeliveryAppendResult.Appended)
            assertTrue(DirectBootCeTakeoverStore.recordDelivered(ceContext, rec, t3 + 10L) is CeTakeoverIntakeResult.RecordedConfirmed)

            DirectBootUnlockReceiver.runUnlockedRecovery(ceContext, deContext, ceContext, database)
            assertTrue("(b) Terminal reason mismatch MUST stay in DE", (DirectBootDeliveryLedger.readUnacknowledgedRecords(deContext) as LedgerStorageState.ValidWithRecords).records.any { it.recordId == rec.recordId })
            assertTrue("(b) Terminal reason mismatch MUST stay in CE", (DirectBootCeTakeoverStore.inspectStorageState(ceContext) as CeTakeoverStorageState.ValidWithRecords).records.any { it.alarmId == id && it.triggerTime == t3 })
        }

        // (c) Active Re-Arm Veto (alarm.isEnabled && nextTriggerTime == T3) -> RETAIN
        run {
            val id = 9903L
            val t3 = baseTime + 900_000L
            database.alarmDao().insert(
                Alarm(
                    id = id, hour = 8, minute = 0, label = "ReArmed",
                    isEnabled = true, kind = AlarmKind.NORMAL.name, nextTriggerTime = t3
                )
            )
            database.alarmEventDao().insert(
                AlarmEvent(alarmId = id, alarmLabel = "c", scheduledTime = t3, firedAt = t3, action = AlarmEvent.ACTION_DISMISSED, actionAt = t3 + 1_000L, dayOfWeek = 1)
            )
            val rec = DirectBootDeliveryRecord.createNormal(id, t3, t3 + 5L, 1, "legacy_claim_$id", DirectBootDeliveryRecord.PROVENANCE_LEGACY_DELIVERY, 1L)
            assertTrue(DirectBootDeliveryLedger.appendRecord(deContext, rec) is DeliveryAppendResult.Appended)
            assertTrue(DirectBootCeTakeoverStore.recordDelivered(ceContext, rec, t3 + 10L) is CeTakeoverIntakeResult.RecordedConfirmed)

            DirectBootUnlockReceiver.runUnlockedRecovery(ceContext, deContext, ceContext, database)
            assertTrue("(c) Active re-arm veto MUST stay in DE", (DirectBootDeliveryLedger.readUnacknowledgedRecords(deContext) as LedgerStorageState.ValidWithRecords).records.any { it.recordId == rec.recordId })
            assertTrue("(c) Active re-arm veto MUST stay in CE", (DirectBootCeTakeoverStore.inspectStorageState(ceContext) as CeTakeoverStorageState.ValidWithRecords).records.any { it.alarmId == id && it.triggerTime == t3 })
        }

        // (d) Generation mismatch (session.generation=1 vs rec.generation=2) -> RETAIN
        run {
            val id = 9904L
            val t1 = baseTime + 40_000L
            val t3 = t1 + 600_000L
            insertSessionWithTombstone(
                AlarmSessionEntity(
                    sessionId = "sess-$id", admissionKey = "adm-$id", alarmId = id,
                    originKind = Alarm.KIND_NORMAL, originScheduleKind = "ONE_TIME",
                    generation = 1, revision = 1, fireId = AlarmIncidentEvent.fireIdFor(id, t1),
                    occurrenceKey = "normal_${id}_$t1", canonicalBaseTriggerMs = t1, scheduledTargetEpochMs = t1,
                    sessionState = "COMPLETED", sessionVersion = 5L, creationSequence = 3L, snoozeCount = 1,
                    refireEpochMs = t3, createdAtEpochMs = t1, createdElapsedRealtimeMs = 1L, bootCount = bootCount,
                    updatedAtEpochMs = t3 + 5_000L, absoluteDeadlineEpochMs = t1 + 18_000_000L,
                    configurationSnapshotJson = "{}", terminalReason = "DISMISSED",
                    completedAtEpochMs = t3 + 5_000L, fgTimerState = "TERMINAL"
                )
            )
            database.alarmEventDao().insert(
                AlarmEvent(alarmId = id, alarmLabel = "d", scheduledTime = t3, firedAt = t3, action = AlarmEvent.ACTION_DISMISSED, actionAt = t3 + 1_000L, dayOfWeek = 1)
            )
            insertIncident(id, t3, "DISMISSED")
            val recGen2 = DirectBootDeliveryRecord.createNormal(id, t3, t3 + 5L, 2, "legacy_claim_$id", DirectBootDeliveryRecord.PROVENANCE_LEGACY_DELIVERY, 1L)
            assertTrue(DirectBootDeliveryLedger.appendRecord(deContext, recGen2) is DeliveryAppendResult.Appended)
            assertTrue(DirectBootCeTakeoverStore.recordDelivered(ceContext, recGen2, t3 + 10L) is CeTakeoverIntakeResult.RecordedConfirmed)

            DirectBootUnlockReceiver.runUnlockedRecovery(ceContext, deContext, ceContext, database)
            assertTrue("(d) Generation mismatch MUST stay in DE", (DirectBootDeliveryLedger.readUnacknowledgedRecords(deContext) as LedgerStorageState.ValidWithRecords).records.any { it.recordId == recGen2.recordId })
            assertTrue("(d) Generation mismatch MUST stay in CE", (DirectBootCeTakeoverStore.inspectStorageState(ceContext) as CeTakeoverStorageState.ValidWithRecords).records.any { it.alarmId == id && it.triggerTime == t3 })
        }

        // (e) Active non-terminal session conflict alongside older COMPLETED session -> RETAIN
        run {
            val id = 9905L
            val t1 = baseTime + 50_000L
            val t3 = t1 + 600_000L
            insertSessionWithTombstone(
                AlarmSessionEntity(
                    sessionId = "sess-$id-old", admissionKey = "adm-$id-old", alarmId = id,
                    originKind = Alarm.KIND_NORMAL, originScheduleKind = "ONE_TIME",
                    generation = 1, revision = 1, fireId = AlarmIncidentEvent.fireIdFor(id, t1),
                    occurrenceKey = "normal_${id}_$t1", canonicalBaseTriggerMs = t1, scheduledTargetEpochMs = t1,
                    sessionState = "COMPLETED", sessionVersion = 5L, creationSequence = 4L, snoozeCount = 1,
                    refireEpochMs = t3, createdAtEpochMs = t1, createdElapsedRealtimeMs = 1L, bootCount = bootCount,
                    updatedAtEpochMs = t3 + 5_000L, absoluteDeadlineEpochMs = t1 + 18_000_000L,
                    configurationSnapshotJson = "{}", terminalReason = "DISMISSED",
                    completedAtEpochMs = t3 + 5_000L, fgTimerState = "TERMINAL"
                )
            )
            insertSessionWithTombstone(
                AlarmSessionEntity(
                    sessionId = "sess-$id-active", admissionKey = "adm-$id-active", alarmId = id,
                    originKind = Alarm.KIND_NORMAL, originScheduleKind = "ONE_TIME",
                    generation = 1, revision = 1, fireId = AlarmIncidentEvent.fireIdFor(id, t3 + 10_000L),
                    occurrenceKey = "normal_${id}_${t3 + 10_000L}", canonicalBaseTriggerMs = t3 + 10_000L, scheduledTargetEpochMs = t3 + 10_000L,
                    sessionState = "RINGING", sessionVersion = 1L, creationSequence = 5L, snoozeCount = 0,
                    refireEpochMs = 0L, createdAtEpochMs = t3 + 10_000L, createdElapsedRealtimeMs = 2L, bootCount = bootCount,
                    updatedAtEpochMs = t3 + 11_000L, absoluteDeadlineEpochMs = t3 + 18_000_000L,
                    configurationSnapshotJson = "{}", terminalReason = null,
                    completedAtEpochMs = null, fgTimerState = "RINGING"
                )
            )
            database.alarmEventDao().insert(
                AlarmEvent(alarmId = id, alarmLabel = "e", scheduledTime = t1, firedAt = t3, action = AlarmEvent.ACTION_DISMISSED, actionAt = t3 + 1_000L, snoozeCount = 1, dayOfWeek = 1)
            )
            insertIncident(id, t3, "DISMISSED")
            val rec = DirectBootDeliveryRecord.createNormal(id, t3, t3 + 5L, 1, "legacy_claim_$id", DirectBootDeliveryRecord.PROVENANCE_LEGACY_DELIVERY, 1L)
            assertTrue(DirectBootDeliveryLedger.appendRecord(deContext, rec) is DeliveryAppendResult.Appended)
            assertTrue(DirectBootCeTakeoverStore.recordDelivered(ceContext, rec, t3 + 10L) is CeTakeoverIntakeResult.RecordedConfirmed)

            DirectBootUnlockReceiver.runUnlockedRecovery(ceContext, deContext, ceContext, database)
            assertTrue("(e) Active non-terminal session conflict MUST stay in DE", (DirectBootDeliveryLedger.readUnacknowledgedRecords(deContext) as LedgerStorageState.ValidWithRecords).records.any { it.recordId == rec.recordId })
            assertTrue("(e) Active non-terminal session conflict MUST stay in CE", (DirectBootCeTakeoverStore.inspectStorageState(ceContext) as CeTakeoverStorageState.ValidWithRecords).records.any { it.alarmId == id && it.triggerTime == t3 })
        }
    }

    // =========================================================================
    // N10 (C1-Concurrency): Multi-Threaded Race Proves Step 2+3 Lock Continuity
    // =========================================================================
    @Test
    fun n10_c1_concurrentConsumerAndOwnerPromotionZeroAsymmetricRetirement() {
        val executor = Executors.newFixedThreadPool(2)
        val trials = 20
        var asymmetricTrials = 0
        var ownerWonTrials = 0
        var consumerWonTrials = 0

        try {
            for (trial in 1..trials) {
                clearAllStorageAndSeams()
                val alarmId = 10_000L + trial
                val trig = baseTime + trial * 60_000L
                val token = "v2_race_t$trial"
                val bootProv = BootProvenance(bootCount = bootCount.toInt(), lastElapsedRealtime = 50_000L, bootEpochEstimateMs = baseTime - 50_000L)

                val idleRes = DirectBootDurableOwnerStore.write(
                    deContext,
                    DirectBootDurableOwnerStore.createInitialIdle(bootProv, nowEpochMs = trig),
                    expectedOwnerSeq = 0L
                ) as OwnerWriteResult.Success

                val v2De = DirectBootDeliveryRecord.createNormal(
                    alarmId = alarmId, triggerTime = trig, deliveredAt = trig + 10L,
                    generation = 1, instanceToken = token, provenance = "BOOT", restoreEpoch = 2L
                )
                val v2Witness = DirectBootFiredWitnessRecord.createNormal(
                    alarmId = alarmId, triggerTime = trig, generation = 1, instanceToken = token,
                    restoreEpoch = 2L, deliveryMode = DirectBootFiredWitnessRecord.MODE_SOUND_AND_VIBRATION,
                    deliveryOutcome = DirectBootFiredWitnessRecord.OUTCOME_OUTPUT_START_ACCEPTED, observedAtEpochMs = trig + 15L
                )
                assertTrue(DirectBootDeliveryLedger.appendRecord(deContext, v2De) is DeliveryAppendResult.Appended)
                assertTrue(DirectBootFiredWitnessLedger.appendWitness(deContext, v2Witness) is WitnessAppendResult.Appended)
                assertTrue(DirectBootCeTakeoverStore.recordDelivered(ceContext, v2De, trig + 20L) is CeTakeoverIntakeResult.RecordedConfirmed)

                val step1Done = CountDownLatch(1)
                val goGate = CountDownLatch(1)

                DirectBootEventConsumerEngine.preStep2HookSeam = {
                    step1Done.countDown()
                    goGate.await(2, TimeUnit.SECONDS)
                }

                val consumerFuture = executor.submit<DirectBootEventConsumerEngine.ConsumerExecutionResult> {
                    runBlocking {
                        DirectBootEventConsumerEngine.consumePendingTakeoverRecords(ceContext, ceContext, database, gate)
                    }
                }
                val ownerFuture = executor.submit<OwnerWriteResult> {
                    assertTrue(step1Done.await(5, TimeUnit.SECONDS))
                    goGate.countDown()
                    if (trial % 2 == 0) Thread.yield()
                    DirectBootDurableOwnerStore.write(
                        deContext,
                        DirectBootDurableOwner(
                            state = OwnerState.V2_ACTIVE,
                            ownerSeq = idleRes.owner.ownerSeq,
                            bootProvenance = bootProv,
                            handoverClaim = null,
                            activeSession = ActiveOwnerSession(alarmId, trig, 1, token, 2L),
                            updatedAtEpochMs = trig + 30L
                        ),
                        expectedOwnerSeq = idleRes.owner.ownerSeq
                    )
                }

                consumerFuture.get(10, TimeUnit.SECONDS)
                val ownerWrite = ownerFuture.get(10, TimeUnit.SECONDS)
                assertTrue("Owner promotion must succeed in trial $trial (got $ownerWrite)", ownerWrite is OwnerWriteResult.Success)

                val deHas = (DirectBootDeliveryLedger.readUnacknowledgedRecords(deContext) as? LedgerStorageState.ValidWithRecords)
                    ?.records?.any { it.recordId == v2De.recordId } == true
                val witnessHas = (DirectBootFiredWitnessLedger.readWitnesses(deContext) as? WitnessLedgerState.ValidWithRecords)
                    ?.records?.any { it.recordId == v2Witness.recordId } == true

                when {
                    !deHas && witnessHas -> asymmetricTrials++
                    deHas && witnessHas -> ownerWonTrials++
                    !deHas && !witnessHas -> consumerWonTrials++
                    else -> asymmetricTrials++
                }
            }
        } finally {
            executor.shutdownNow()
        }

        assertEquals(
            "ZERO asymmetric (DE Ledger retired, Witness retained) trials allowed under Step 2+3 lock continuity " +
                "(ownerWon=$ownerWonTrials, consumerWon=$consumerWonTrials, asymmetric=$asymmetricTrials)",
            0,
            asymmetricTrials
        )
        assertEquals(trials, ownerWonTrials + consumerWonTrials)
    }

    // =========================================================================
    // N11 (D3-C1 P3): Path A Conflicting Covering COMPLETED Sessions Fail-Closed
    // =========================================================================
    @Test
    fun n11_pathAConflictingCoveringCompletedSessionsFailClosed_andConsistentPass() = runBlocking {
        // (a) Exact AlarmEvent(DISMISSED) + conflicting covering COMPLETED session (AUTO_END) -> RETAIN
        run {
            val id = 9951L
            val trig = baseTime + 110_000L
            database.alarmEventDao().insert(
                AlarmEvent(
                    alarmId = id, alarmLabel = "n11a", scheduledTime = trig, firedAt = trig,
                    action = AlarmEvent.ACTION_DISMISSED, actionAt = trig + 1_000L, dayOfWeek = 1
                )
            )
            insertSessionWithTombstone(
                AlarmSessionEntity(
                    sessionId = "sess-$id-1", admissionKey = "adm-$id-1", alarmId = id,
                    originKind = Alarm.KIND_NORMAL, originScheduleKind = "ONE_TIME",
                    generation = 1, revision = 1, fireId = AlarmIncidentEvent.fireIdFor(id, trig),
                    occurrenceKey = "normal_${id}_$trig", canonicalBaseTriggerMs = trig, scheduledTargetEpochMs = trig,
                    sessionState = "COMPLETED", sessionVersion = 3L, creationSequence = 101L, snoozeCount = 0,
                    refireEpochMs = 0L, createdAtEpochMs = trig, createdElapsedRealtimeMs = 1L, bootCount = bootCount,
                    updatedAtEpochMs = trig + 5_000L, absoluteDeadlineEpochMs = trig + 18_000_000L,
                    configurationSnapshotJson = "{}", terminalReason = "DISMISSED",
                    completedAtEpochMs = trig + 5_000L, fgTimerState = "TERMINAL"
                )
            )
            insertSessionWithTombstone(
                AlarmSessionEntity(
                    sessionId = "sess-$id-2", admissionKey = "adm-$id-2", alarmId = id,
                    originKind = Alarm.KIND_NORMAL, originScheduleKind = "ONE_TIME",
                    generation = 1, revision = 1, fireId = AlarmIncidentEvent.fireIdFor(id, trig),
                    occurrenceKey = "normal_${id}_$trig", canonicalBaseTriggerMs = trig, scheduledTargetEpochMs = trig,
                    sessionState = "COMPLETED", sessionVersion = 3L, creationSequence = 102L, snoozeCount = 0,
                    refireEpochMs = 0L, createdAtEpochMs = trig, createdElapsedRealtimeMs = 2L, bootCount = bootCount,
                    updatedAtEpochMs = trig + 6_000L, absoluteDeadlineEpochMs = trig + 18_000_000L,
                    configurationSnapshotJson = "{}", terminalReason = "AUTO_END",
                    completedAtEpochMs = trig + 6_000L, fgTimerState = "TERMINAL"
                )
            )
            val rec = DirectBootDeliveryRecord.createNormal(
                id, trig, trig + 5L, 1, "legacy_claim_$id", DirectBootDeliveryRecord.PROVENANCE_LEGACY_DELIVERY, 1L
            )
            assertTrue(DirectBootDeliveryLedger.appendRecord(deContext, rec) is DeliveryAppendResult.Appended)
            assertTrue(DirectBootCeTakeoverStore.recordDelivered(ceContext, rec, trig + 10L) is CeTakeoverIntakeResult.RecordedConfirmed)

            DirectBootUnlockReceiver.runUnlockedRecovery(ceContext, deContext, ceContext, database)
            assertTrue(
                "N11-A: conflicting terminal family among covering COMPLETED sessions MUST retain DE",
                (DirectBootDeliveryLedger.readUnacknowledgedRecords(deContext) as? LedgerStorageState.ValidWithRecords)
                    ?.records?.any { it.recordId == rec.recordId } == true
            )
            assertTrue(
                "N11-A: conflicting terminal family among covering COMPLETED sessions MUST retain CE",
                (DirectBootCeTakeoverStore.inspectStorageState(ceContext) as? CeTakeoverStorageState.ValidWithRecords)
                    ?.records?.any { it.alarmId == id && it.triggerTime == trig } == true
            )
        }

        // (b) Exact AlarmEvent(DISMISSED) + conflicting generation covering COMPLETED session (gen=2) -> RETAIN
        run {
            clearAllStorageAndSeams()
            val id = 9952L
            val trig = baseTime + 120_000L
            database.alarmEventDao().insert(
                AlarmEvent(
                    alarmId = id, alarmLabel = "n11b", scheduledTime = trig, firedAt = trig,
                    action = AlarmEvent.ACTION_DISMISSED, actionAt = trig + 1_000L, dayOfWeek = 1
                )
            )
            insertSessionWithTombstone(
                AlarmSessionEntity(
                    sessionId = "sess-$id-1", admissionKey = "adm-$id-1", alarmId = id,
                    originKind = Alarm.KIND_NORMAL, originScheduleKind = "ONE_TIME",
                    generation = 1, revision = 1, fireId = AlarmIncidentEvent.fireIdFor(id, trig),
                    occurrenceKey = "normal_${id}_$trig", canonicalBaseTriggerMs = trig, scheduledTargetEpochMs = trig,
                    sessionState = "COMPLETED", sessionVersion = 3L, creationSequence = 103L, snoozeCount = 0,
                    refireEpochMs = 0L, createdAtEpochMs = trig, createdElapsedRealtimeMs = 1L, bootCount = bootCount,
                    updatedAtEpochMs = trig + 5_000L, absoluteDeadlineEpochMs = trig + 18_000_000L,
                    configurationSnapshotJson = "{}", terminalReason = "DISMISSED",
                    completedAtEpochMs = trig + 5_000L, fgTimerState = "TERMINAL"
                )
            )
            insertSessionWithTombstone(
                AlarmSessionEntity(
                    sessionId = "sess-$id-2", admissionKey = "adm-$id-2", alarmId = id,
                    originKind = Alarm.KIND_NORMAL, originScheduleKind = "ONE_TIME",
                    generation = 2, revision = 1, fireId = AlarmIncidentEvent.fireIdFor(id, trig),
                    occurrenceKey = "normal_${id}_$trig", canonicalBaseTriggerMs = trig, scheduledTargetEpochMs = trig,
                    sessionState = "COMPLETED", sessionVersion = 3L, creationSequence = 104L, snoozeCount = 0,
                    refireEpochMs = 0L, createdAtEpochMs = trig, createdElapsedRealtimeMs = 2L, bootCount = bootCount,
                    updatedAtEpochMs = trig + 6_000L, absoluteDeadlineEpochMs = trig + 18_000_000L,
                    configurationSnapshotJson = "{}", terminalReason = "DISMISSED",
                    completedAtEpochMs = trig + 6_000L, fgTimerState = "TERMINAL"
                )
            )
            val rec = DirectBootDeliveryRecord.createNormal(
                id, trig, trig + 5L, 1, "legacy_claim_$id", DirectBootDeliveryRecord.PROVENANCE_LEGACY_DELIVERY, 1L
            )
            assertTrue(DirectBootDeliveryLedger.appendRecord(deContext, rec) is DeliveryAppendResult.Appended)
            assertTrue(DirectBootCeTakeoverStore.recordDelivered(ceContext, rec, trig + 10L) is CeTakeoverIntakeResult.RecordedConfirmed)

            DirectBootUnlockReceiver.runUnlockedRecovery(ceContext, deContext, ceContext, database)
            assertTrue(
                "N11-B: conflicting generation among covering COMPLETED sessions MUST retain DE",
                (DirectBootDeliveryLedger.readUnacknowledgedRecords(deContext) as? LedgerStorageState.ValidWithRecords)
                    ?.records?.any { it.recordId == rec.recordId } == true
            )
            assertTrue(
                "N11-B: conflicting generation among covering COMPLETED sessions MUST retain CE",
                (DirectBootCeTakeoverStore.inspectStorageState(ceContext) as? CeTakeoverStorageState.ValidWithRecords)
                    ?.records?.any { it.alarmId == id && it.triggerTime == trig } == true
            )
        }

        // (c) Exact AlarmEvent(DISMISSED) + unknown terminalReason covering COMPLETED session -> RETAIN
        run {
            clearAllStorageAndSeams()
            val id = 9953L
            val trig = baseTime + 130_000L
            database.alarmEventDao().insert(
                AlarmEvent(
                    alarmId = id, alarmLabel = "n11c", scheduledTime = trig, firedAt = trig,
                    action = AlarmEvent.ACTION_DISMISSED, actionAt = trig + 1_000L, dayOfWeek = 1
                )
            )
            insertSessionWithTombstone(
                AlarmSessionEntity(
                    sessionId = "sess-$id-1", admissionKey = "adm-$id-1", alarmId = id,
                    originKind = Alarm.KIND_NORMAL, originScheduleKind = "ONE_TIME",
                    generation = 1, revision = 1, fireId = AlarmIncidentEvent.fireIdFor(id, trig),
                    occurrenceKey = "normal_${id}_$trig", canonicalBaseTriggerMs = trig, scheduledTargetEpochMs = trig,
                    sessionState = "COMPLETED", sessionVersion = 3L, creationSequence = 105L, snoozeCount = 0,
                    refireEpochMs = 0L, createdAtEpochMs = trig, createdElapsedRealtimeMs = 1L, bootCount = bootCount,
                    updatedAtEpochMs = trig + 5_000L, absoluteDeadlineEpochMs = trig + 18_000_000L,
                    configurationSnapshotJson = "{}", terminalReason = "DISMISSED",
                    completedAtEpochMs = trig + 5_000L, fgTimerState = "TERMINAL"
                )
            )
            insertSessionWithTombstone(
                AlarmSessionEntity(
                    sessionId = "sess-$id-2", admissionKey = "adm-$id-2", alarmId = id,
                    originKind = Alarm.KIND_NORMAL, originScheduleKind = "ONE_TIME",
                    generation = 1, revision = 1, fireId = AlarmIncidentEvent.fireIdFor(id, trig),
                    occurrenceKey = "normal_${id}_$trig", canonicalBaseTriggerMs = trig, scheduledTargetEpochMs = trig,
                    sessionState = "COMPLETED", sessionVersion = 3L, creationSequence = 106L, snoozeCount = 0,
                    refireEpochMs = 0L, createdAtEpochMs = trig, createdElapsedRealtimeMs = 2L, bootCount = bootCount,
                    updatedAtEpochMs = trig + 6_000L, absoluteDeadlineEpochMs = trig + 18_000_000L,
                    configurationSnapshotJson = "{}", terminalReason = "UNKNOWN_CUSTOM_REASON",
                    completedAtEpochMs = trig + 6_000L, fgTimerState = "TERMINAL"
                )
            )
            val rec = DirectBootDeliveryRecord.createNormal(
                id, trig, trig + 5L, 1, "legacy_claim_$id", DirectBootDeliveryRecord.PROVENANCE_LEGACY_DELIVERY, 1L
            )
            assertTrue(DirectBootDeliveryLedger.appendRecord(deContext, rec) is DeliveryAppendResult.Appended)
            assertTrue(DirectBootCeTakeoverStore.recordDelivered(ceContext, rec, trig + 10L) is CeTakeoverIntakeResult.RecordedConfirmed)

            DirectBootUnlockReceiver.runUnlockedRecovery(ceContext, deContext, ceContext, database)
            assertTrue(
                "N11-C: unknown terminalReason among covering COMPLETED sessions MUST retain DE",
                (DirectBootDeliveryLedger.readUnacknowledgedRecords(deContext) as? LedgerStorageState.ValidWithRecords)
                    ?.records?.any { it.recordId == rec.recordId } == true
            )
            assertTrue(
                "N11-C: unknown terminalReason among covering COMPLETED sessions MUST retain CE",
                (DirectBootCeTakeoverStore.inspectStorageState(ceContext) as? CeTakeoverStorageState.ValidWithRecords)
                    ?.records?.any { it.alarmId == id && it.triggerTime == trig } == true
            )
        }

        // (d) Controls: (d1) Bridge=OFF coveringCompleted.isEmpty() & (d2) all-consistent covering sessions -> RETIRE
        run {
            clearAllStorageAndSeams()
            val idNoSess = 9954L
            val trigNoSess = baseTime + 140_000L
            database.alarmEventDao().insert(
                AlarmEvent(
                    alarmId = idNoSess, alarmLabel = "n11d1", scheduledTime = trigNoSess, firedAt = trigNoSess,
                    action = AlarmEvent.ACTION_DISMISSED, actionAt = trigNoSess + 1_000L, dayOfWeek = 1
                )
            )
            val recNoSess = DirectBootDeliveryRecord.createNormal(
                idNoSess, trigNoSess, trigNoSess + 5L, 1, "legacy_claim_$idNoSess", DirectBootDeliveryRecord.PROVENANCE_LEGACY_DELIVERY, 1L
            )
            assertTrue(DirectBootDeliveryLedger.appendRecord(deContext, recNoSess) is DeliveryAppendResult.Appended)
            assertTrue(DirectBootCeTakeoverStore.recordDelivered(ceContext, recNoSess, trigNoSess + 10L) is CeTakeoverIntakeResult.RecordedConfirmed)

            val idConsistent = 9955L
            val trigConsistent = baseTime + 150_000L
            database.alarmEventDao().insert(
                AlarmEvent(
                    alarmId = idConsistent, alarmLabel = "n11d2", scheduledTime = trigConsistent, firedAt = trigConsistent,
                    action = AlarmEvent.ACTION_DISMISSED, actionAt = trigConsistent + 1_000L, dayOfWeek = 1
                )
            )
            insertSessionWithTombstone(
                AlarmSessionEntity(
                    sessionId = "sess-$idConsistent-1", admissionKey = "adm-$idConsistent-1", alarmId = idConsistent,
                    originKind = Alarm.KIND_NORMAL, originScheduleKind = "ONE_TIME",
                    generation = 1, revision = 1, fireId = AlarmIncidentEvent.fireIdFor(idConsistent, trigConsistent),
                    occurrenceKey = "normal_${idConsistent}_$trigConsistent", canonicalBaseTriggerMs = trigConsistent, scheduledTargetEpochMs = trigConsistent,
                    sessionState = "COMPLETED", sessionVersion = 3L, creationSequence = 107L, snoozeCount = 0,
                    refireEpochMs = 0L, createdAtEpochMs = trigConsistent, createdElapsedRealtimeMs = 1L, bootCount = bootCount,
                    updatedAtEpochMs = trigConsistent + 5_000L, absoluteDeadlineEpochMs = trigConsistent + 18_000_000L,
                    configurationSnapshotJson = "{}", terminalReason = "DISMISSED",
                    completedAtEpochMs = trigConsistent + 5_000L, fgTimerState = "TERMINAL"
                )
            )
            insertSessionWithTombstone(
                AlarmSessionEntity(
                    sessionId = "sess-$idConsistent-2", admissionKey = "adm-$idConsistent-2", alarmId = idConsistent,
                    originKind = Alarm.KIND_NORMAL, originScheduleKind = "ONE_TIME",
                    generation = 1, revision = 1, fireId = AlarmIncidentEvent.fireIdFor(idConsistent, trigConsistent),
                    occurrenceKey = "normal_${idConsistent}_$trigConsistent", canonicalBaseTriggerMs = trigConsistent, scheduledTargetEpochMs = trigConsistent,
                    sessionState = "COMPLETED", sessionVersion = 3L, creationSequence = 108L, snoozeCount = 0,
                    refireEpochMs = 0L, createdAtEpochMs = trigConsistent, createdElapsedRealtimeMs = 2L, bootCount = bootCount,
                    updatedAtEpochMs = trigConsistent + 6_000L, absoluteDeadlineEpochMs = trigConsistent + 18_000_000L,
                    configurationSnapshotJson = "{}", terminalReason = "EMERGENCY_DISMISSED",
                    completedAtEpochMs = trigConsistent + 6_000L, fgTimerState = "TERMINAL"
                )
            )
            val recConsistent = DirectBootDeliveryRecord.createNormal(
                idConsistent, trigConsistent, trigConsistent + 5L, 1, "legacy_claim_$idConsistent", DirectBootDeliveryRecord.PROVENANCE_LEGACY_DELIVERY, 1L
            )
            assertTrue(DirectBootDeliveryLedger.appendRecord(deContext, recConsistent) is DeliveryAppendResult.Appended)
            assertTrue(DirectBootCeTakeoverStore.recordDelivered(ceContext, recConsistent, trigConsistent + 10L) is CeTakeoverIntakeResult.RecordedConfirmed)

            DirectBootUnlockReceiver.runUnlockedRecovery(ceContext, deContext, ceContext, database)
            assertTrue(
                "N11-D: Bridge=OFF empty covering sessions and consistent covering sessions MUST retire DE",
                DirectBootDeliveryLedger.readUnacknowledgedRecords(deContext) is LedgerStorageState.ValidEmpty
            )
            assertTrue(
                "N11-D: Bridge=OFF empty covering sessions and consistent covering sessions MUST release CE",
                DirectBootCeTakeoverStore.inspectStorageState(ceContext) is CeTakeoverStorageState.ValidEmpty
            )
        }
    }
}
