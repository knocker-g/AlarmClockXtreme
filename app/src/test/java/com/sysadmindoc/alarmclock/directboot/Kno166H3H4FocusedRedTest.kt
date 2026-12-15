package com.sysadmindoc.alarmclock.directboot

import android.Manifest
import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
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
import com.sysadmindoc.alarmclock.domain.AlarmScheduler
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
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import kotlinx.coroutines.runBlocking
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

/**
 * Packet A curated H3/H4 Focused Tests (Room 38 / LEGACY_ONLY; h3_02 Quick restore collision deferred to Packet B).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class Kno166H3H4FocusedRedTest {

    private lateinit var ceContext: Context
    private lateinit var deContext: Context
    private lateinit var database: AlarmDatabase
    private lateinit var gate: SharedOutputAuthorityGate
    private lateinit var activeAuthority: SessionRuntimeBridgeAuthority
    private lateinit var alarmRepo: AlarmRepository
    private val baseTime = 1_765_000_000_000L
    private val bootCount = 12L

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
        gate = SharedOutputAuthorityGate(bootCount = bootCount, processSessionToken = "proc-h3h4")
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
    }

    private fun captureServiceStartContext(): Pair<Context, MutableList<Intent>> {
        val startedIntents = mutableListOf<Intent>()
        val wrapper = object : ContextWrapper(ceContext) {
            override fun getApplicationContext(): Context = ceContext.applicationContext
            override fun createDeviceProtectedStorageContext(): Context = deContext
            override fun startForegroundService(service: Intent?): ComponentName? {
                if (service != null) startedIntents += service
                return ComponentName(ceContext, AlarmService::class.java)
            }
        }
        return wrapper to startedIntents
    }

    // =========================================================================
    // Target 1 (H3-01): Multi-Snooze (T1 -> T2 -> T3 -> DISMISSED)
    // =========================================================================
    @Test
    fun h3_01_multiSnoozeFinalDismiss_bridgeOnAnchorMismatch_evacuatesAndReleasesFinalSnoozeOccurrence() = runBlocking {
        val alarmId = 8101L
        val t1 = baseTime + 60_000L
        val t2 = t1 + 300_000L
        val t3 = t2 + 300_000L

        val session = AlarmSessionEntity(
            sessionId = "sess-8101",
            admissionKey = "adm-8101-t1",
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
        database.alarmSessionDao().allocateSequenceAndInsertSession(
            session = session,
            tombstone = AlarmAdmissionTombstoneEntity(
                admissionKey = session.admissionKey,
                alarmId = alarmId,
                sessionId = session.sessionId,
                occurrenceKey = session.occurrenceKey,
                createdAtEpochMs = t1,
                horizonEpochMs = t1 + 86_400_000L
            )
        )
        database.alarmEventDao().insert(
            AlarmEvent(
                alarmId = alarmId,
                alarmLabel = "Snoozed Twice",
                scheduledTime = t1,
                firedAt = t3 + 10L,
                action = AlarmEvent.ACTION_DISMISSED,
                actionAt = t3 + 5_000L,
                snoozeCount = 2,
                dayOfWeek = 1
            )
        )
        database.alarmIncidentEventDao().insert(
            AlarmIncidentEvent(
                fireId = AlarmIncidentEvent.fireIdFor(alarmId, t3),
                alarmId = alarmId,
                scheduledAt = t3,
                eventAt = t3 + 5_000L,
                elapsedMs = 15_000L,
                type = AlarmIncidentEvent.TYPE_USER_ACTION,
                status = AlarmIncidentEvent.STATUS_SUCCEEDED,
                reasonCode = "DISMISSED",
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

        val recT3 = DirectBootDeliveryRecord.createNormal(
            alarmId = alarmId,
            triggerTime = t3,
            deliveredAt = t3 + 10L,
            generation = 1,
            instanceToken = "legacy_claim_$alarmId",
            provenance = DirectBootDeliveryRecord.PROVENANCE_LEGACY_DELIVERY,
            restoreEpoch = 1L
        )
        assertTrue(DirectBootDeliveryLedger.appendRecord(deContext, recT3) is DeliveryAppendResult.Appended)
        assertTrue(DirectBootCeTakeoverStore.recordDelivered(ceContext, recT3, t3 + 20L) is CeTakeoverIntakeResult.RecordedConfirmed)

        val unproven = DirectBootDeliveryRecord.createNormal(
            alarmId = 8102L,
            triggerTime = t1,
            deliveredAt = t1 + 10L,
            generation = 1,
            instanceToken = "legacy_claim_8102",
            provenance = DirectBootDeliveryRecord.PROVENANCE_LEGACY_DELIVERY,
            restoreEpoch = 1L
        )
        assertTrue(DirectBootDeliveryLedger.appendRecord(deContext, unproven) is DeliveryAppendResult.Appended)

        val res = DirectBootUnlockReceiver.runUnlockedRecovery(ceContext, deContext, ceContext, database)
        assertTrue("Recovery must not fail closed (got $res)", res !is DirectBootEventConsumerEngine.ConsumerExecutionResult.Rejected)

        val ledgerAfter = DirectBootDeliveryLedger.readUnacknowledgedRecords(deContext) as? LedgerStorageState.ValidWithRecords
        assertNotNull(ledgerAfter)
        assertFalse(
            "Proven multi-snooze final occurrence T3 (session COMPLETED + incident DISMISSED + event at T1) must be evacuated from DE",
            ledgerAfter!!.records.any { it.recordId == recT3.recordId }
        )
        assertTrue("Unproven 8102 must remain in DE", ledgerAfter.records.any { it.recordId == unproven.recordId })

        val ceAfter = DirectBootCeTakeoverStore.inspectStorageState(ceContext)
        val ceStillHasT3 = (ceAfter as? CeTakeoverStorageState.ValidWithRecords)
            ?.records?.any { it.alarmId == alarmId && it.triggerTime == t3 } == true
        assertFalse("Proven multi-snooze final occurrence T3 must be released from CE", ceStillHasT3)
        assertTrue("Must NOT forge Room 38 receipt", database.directBootOccurrenceReceiptDao().findByAlarmId(alarmId).isEmpty())
    }

    // =========================================================================
    // Target 2 (H3-02): Quick ID / Record ID Collision Across Restore
    // =========================================================================
    @Test
    fun h3_02_quickRestoreCollision_staleEpochReceiptAndRecordId_blocksFreshPostRestoreQuick() = runBlocking {
        val quickId = 1L
        val triggerTime = baseTime + 120_000L

        // Pre-restore (restoreEpoch = 1L) Quick occurrence settled in Room receipt table
        val staleRecordId = DirectBootDeliveryRecord.computeRecordId(
            kind = DirectBootDeliveryRecord.KIND_QUICK,
            alarmId = quickId,
            triggerTime = triggerTime,
            generation = 0,
            instanceToken = ""
        )
        database.directBootOccurrenceReceiptDao().insert(
            DirectBootOccurrenceReceipt(
                occurrenceKey = "quick_${quickId}_trig_$triggerTime",
                sourceRecordId = staleRecordId,
                recordType = "QUICK_DELIVERED",
                alarmId = quickId,
                triggerTime = triggerTime,
                generation = 0,
                instanceToken = "",
                restoreEpoch = 1L,
                sourcePayloadHash = DirectBootOccurrenceReceipt.calculateCanonicalPayloadHash(
                    sourceRecordId = staleRecordId,
                    recordType = "QUICK_DELIVERED",
                    alarmId = quickId,
                    triggerTime = triggerTime,
                    generation = 0,
                    instanceToken = "",
                    restoreEpoch = 1L
                ),
                consumerOutcome = "CONSUMED_DELIVERED",
                completionSequence = 1L,
                completedAt = baseTime + 1_000L
            )
        )

        // Post-restore DB (ScheduleAuthorityMeta.restoreEpoch = 2L from setUp) schedules a fresh Quick alarm reusing id = 1L
        database.alarmDao().insert(
            Alarm(
                id = quickId,
                hour = 7,
                minute = 15,
                label = "Post-Restore Quick",
                isEnabled = true,
                kind = AlarmKind.QUICK.name,
                nextTriggerTime = triggerTime,
                ringtoneUri = "silent",
                vibrationEnabled = false,
                volume = 80
            )
        )

        val (ctx, startedIntents) = captureServiceStartContext()
        AlarmReceiver().onReceive(ctx, Intent("com.sysadmindoc.alarmclock.ALARM_FIRED").apply {
            putExtra(AlarmScheduler.EXTRA_ALARM_ID, quickId)
            putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, triggerTime)
            putExtra(AlarmScheduler.EXTRA_QUICK_ALARM, true)
        })

        assertEquals(
            "Fresh post-restore Quick alarm (restoreEpoch=2) MUST NOT be dropped by stale restoreEpoch=1 receipt",
            1,
            startedIntents.size
        )

        // RecordId identity itself also lacks restoreEpoch separation across restores
        val epoch2Record = DirectBootDeliveryRecord.createQuick(
            alarmId = quickId,
            triggerTime = triggerTime,
            deliveredAt = triggerTime + 10L,
            provenance = "POST_RESTORE",
            restoreEpoch = 2L
        )
        assertNotEquals(
            "Quick recordId across restore epochs 1 vs 2 must not collide on identical key",
            staleRecordId,
            epoch2Record.recordId
        )
    }

    // =========================================================================
    // Target 3 (H3-03): Mid-flight Mutation of ACTIVE / UNKNOWN Claim
    //                   during unlocked gap before CE slot release
    // =========================================================================
    @Test
    fun h3_03_midFlightUnknownClaimDuringCeOrphanRelease_preservesCeRecordFailClosed() = runBlocking {
        val alarmId = 8301L
        val trig = baseTime + 180_000L
        val rec = DirectBootDeliveryRecord.createNormal(
            alarmId = alarmId,
            triggerTime = trig,
            deliveredAt = trig + 10L,
            generation = 1,
            instanceToken = "legacy_claim_$alarmId",
            provenance = DirectBootDeliveryRecord.PROVENANCE_LEGACY_DELIVERY,
            restoreEpoch = 1L
        )
        assertTrue(DirectBootDeliveryLedger.appendRecord(deContext, rec) is DeliveryAppendResult.Appended)
        assertTrue(DirectBootCeTakeoverStore.recordDelivered(ceContext, rec, trig + 20L) is CeTakeoverIntakeResult.RecordedConfirmed)

        database.alarmEventDao().insert(
            AlarmEvent(
                alarmId = alarmId,
                alarmLabel = "Race 8301",
                scheduledTime = trig,
                firedAt = trig + 5L,
                action = AlarmEvent.ACTION_DISMISSED,
                actionAt = trig + 5_000L,
                dayOfWeek = 1
            )
        )

        val dePrefs = deContext.getSharedPreferences(DirectBootLegacyClaimStore.PREFS_NAME, Context.MODE_PRIVATE)
        var injected = false
        DirectBootCeTakeoverStore.readbackSeam = { prefs ->
            val stackHasReleaseSlot = Thread.currentThread().stackTrace.any { it.methodName.contains("releaseSlotWithResult") }
            if (stackHasReleaseSlot && !injected) {
                injected = true
                val unknownJson = DirectBootLegacyClaimStore.serializeRecordsToJson(
                    listOf(
                        LegacyClaimRecord(
                            alarmId = alarmId,
                            scheduledAt = trig,
                            refireCount = 0,
                            source = LegacyClaimSource.ALARM_RECEIVER,
                            claimNonce = "midflight-unknown-8301",
                            processSessionToken = "proc-h3h4",
                            bootCount = bootCount,
                            state = LegacyClaimState.UNKNOWN
                        )
                    )
                )
                assertTrue(
                    dePrefs.edit().putString(DirectBootLegacyClaimStore.KEY_UNLOCKED_LEGACY_CLAIM, unknownJson).commit()
                )
            }
            prefs.getString(DirectBootCeTakeoverStore.KEY_CE_TAKEOVER_PAYLOAD, null)
        }

        DirectBootUnlockReceiver.runUnlockedRecovery(ceContext, deContext, ceContext, database)
        assertTrue("Seam must have injected mid-flight UNKNOWN claim during releaseSlotWithResult", injected)

        val ceAfter = DirectBootCeTakeoverStore.inspectStorageState(ceContext) as? CeTakeoverStorageState.ValidWithRecords
        assertNotNull("CE Takeover record MUST be preserved fail-closed when UNKNOWN claim appears concurrently", ceAfter)
        assertTrue(
            "CE Takeover record for alarmId=$alarmId MUST NOT be deleted while UNKNOWN claim is active",
            ceAfter!!.records.any { it.alarmId == alarmId && it.triggerTime == trig }
        )
    }

    // =========================================================================
    // Target 4 (H4-01): V2 Queue / Owner / Witness Snapshot Race
    // =========================================================================
    @Test
    fun h4_01_v2OwnerBecomesActiveDuringRecoverySnapshotWindow_defersDeAndWitnessRetirement() = runBlocking {
        val alarmId = 8401L
        val trig = baseTime + 240_000L
        val token = "v2_race_$alarmId"
        val bootProv = BootProvenance(bootCount = bootCount.toInt(), lastElapsedRealtime = 50_000L, bootEpochEstimateMs = baseTime - 50_000L)

        val idleRes = DirectBootDurableOwnerStore.write(
            deContext,
            DirectBootDurableOwnerStore.createInitialIdle(bootProv, nowEpochMs = trig),
            expectedOwnerSeq = 0L
        )
        assertTrue("Initial IDLE owner write must succeed (got $idleRes)", idleRes is OwnerWriteResult.Success)
        val idleOwner = (idleRes as OwnerWriteResult.Success).owner

        assertTrue(
            DirectBootAlarmCache.writeQueue(
                deContext,
                listOf(
                    DirectBootQueueItem(
                        kind = DirectBootQueueItem.KIND_NORMAL,
                        alarmId = alarmId,
                        triggerTime = trig,
                        generation = 1,
                        instanceToken = token,
                        restoreEpoch = 2L
                    )
                ),
                now = baseTime
            )
        )
        val v2De = DirectBootDeliveryRecord.createNormal(
            alarmId = alarmId,
            triggerTime = trig,
            deliveredAt = trig + 10L,
            generation = 1,
            instanceToken = token,
            provenance = "BOOT",
            restoreEpoch = 2L
        )
        val v2Witness = DirectBootFiredWitnessRecord.createNormal(
            alarmId = alarmId,
            triggerTime = trig,
            generation = 1,
            instanceToken = token,
            restoreEpoch = 2L,
            deliveryMode = DirectBootFiredWitnessRecord.MODE_SOUND_AND_VIBRATION,
            deliveryOutcome = DirectBootFiredWitnessRecord.OUTCOME_OUTPUT_START_ACCEPTED,
            observedAtEpochMs = trig + 15L
        )
        assertTrue(DirectBootDeliveryLedger.appendRecord(deContext, v2De) is DeliveryAppendResult.Appended)
        assertTrue(DirectBootFiredWitnessLedger.appendWitness(deContext, v2Witness) is WitnessAppendResult.Appended)

        DirectBootUnlockReceiver.preConsumerHookSeam = {
            val activeOwner = DirectBootDurableOwner(
                state = OwnerState.V2_ACTIVE,
                ownerSeq = idleOwner.ownerSeq,
                bootProvenance = bootProv,
                handoverClaim = null,
                activeSession = ActiveOwnerSession(
                    alarmId = alarmId,
                    triggerTime = trig,
                    generation = 1,
                    instanceToken = token,
                    restoreEpoch = 2L
                ),
                updatedAtEpochMs = trig + 20L
            )
            val promoRes = DirectBootDurableOwnerStore.write(deContext, activeOwner, expectedOwnerSeq = idleOwner.ownerSeq)
            assertTrue("V2_ACTIVE owner promotion must succeed (got $promoRes)", promoRes is OwnerWriteResult.Success)
        }

        DirectBootUnlockReceiver.runUnlockedRecovery(ceContext, deContext, ceContext, database)

        val deAfter = DirectBootDeliveryLedger.readUnacknowledgedRecords(deContext) as? LedgerStorageState.ValidWithRecords
        assertNotNull("Active V2_ACTIVE owner must defer retirement and preserve DE DeliveryLedger record", deAfter)
        assertTrue(deAfter!!.records.any { it.recordId == v2De.recordId })

        val witnessAfter = DirectBootFiredWitnessLedger.readWitnesses(deContext) as? WitnessLedgerState.ValidWithRecords
        assertNotNull("Active V2_ACTIVE owner must preserve DE FiredWitnessLedger record", witnessAfter)
        assertTrue(witnessAfter!!.records.any { it.recordId == v2Witness.recordId })
    }

    // =========================================================================
    // Target 5 (H4-02): Ambiguous Terminal Proof After Room History Trim
    // =========================================================================
    @Test
    fun h4_02_ambiguousSnoozedEventAfterRoomHistoryTrim_nonTerminalSession_preservesDeAndCeOrphans() = runBlocking {
        val alarmId = 8501L
        val t1 = baseTime + 300_000L

        val activeSnoozedSession = AlarmSessionEntity(
            sessionId = "sess-8501",
            admissionKey = "adm-8501-t1",
            alarmId = alarmId,
            originKind = Alarm.KIND_NORMAL,
            originScheduleKind = "ONE_TIME",
            generation = 1,
            revision = 1,
            fireId = AlarmIncidentEvent.fireIdFor(alarmId, t1),
            occurrenceKey = "normal_${alarmId}_$t1",
            canonicalBaseTriggerMs = t1,
            scheduledTargetEpochMs = t1,
            sessionState = "SNOOZED",
            sessionVersion = 2L,
            creationSequence = 1L,
            snoozeCount = 1,
            refireEpochMs = t1 + 300_000L,
            createdAtEpochMs = t1,
            createdElapsedRealtimeMs = 20_000L,
            bootCount = bootCount,
            updatedAtEpochMs = t1 + 10_000L,
            absoluteDeadlineEpochMs = t1 + 18_000_000L,
            configurationSnapshotJson = "{}",
            terminalReason = null,
            completedAtEpochMs = null,
            fgTimerState = "PAUSED_SNOOZED"
        )
        database.alarmSessionDao().allocateSequenceAndInsertSession(
            session = activeSnoozedSession,
            tombstone = AlarmAdmissionTombstoneEntity(
                admissionKey = activeSnoozedSession.admissionKey,
                alarmId = alarmId,
                sessionId = activeSnoozedSession.sessionId,
                occurrenceKey = activeSnoozedSession.occurrenceKey,
                createdAtEpochMs = t1,
                horizonEpochMs = t1 + 86_400_000L
            )
        )

        for (oldIdx in 1..4) {
            database.alarmEventDao().insert(
                AlarmEvent(
                    alarmId = 8590L + oldIdx,
                    alarmLabel = "Old $oldIdx",
                    scheduledTime = baseTime - oldIdx * 60_000L,
                    firedAt = baseTime - oldIdx * 60_000L,
                    action = AlarmEvent.ACTION_DISMISSED,
                    actionAt = baseTime - oldIdx * 60_000L + 1_000L,
                    dayOfWeek = 1
                )
            )
        }
        database.alarmEventDao().insert(
            AlarmEvent(
                alarmId = alarmId,
                alarmLabel = "Active Snoozed",
                scheduledTime = t1,
                firedAt = t1 + 5L,
                action = AlarmEvent.ACTION_SNOOZED,
                actionAt = t1 + 5_000L,
                snoozeCount = 1,
                dayOfWeek = 1
            )
        )
        database.alarmEventDao().trimToLatest(2)

        val rec = DirectBootDeliveryRecord.createNormal(
            alarmId = alarmId,
            triggerTime = t1,
            deliveredAt = t1 + 10L,
            generation = 1,
            instanceToken = "legacy_claim_$alarmId",
            provenance = DirectBootDeliveryRecord.PROVENANCE_LEGACY_DELIVERY,
            restoreEpoch = 1L
        )
        assertTrue(DirectBootDeliveryLedger.appendRecord(deContext, rec) is DeliveryAppendResult.Appended)
        assertTrue(DirectBootCeTakeoverStore.recordDelivered(ceContext, rec, t1 + 20L) is CeTakeoverIntakeResult.RecordedConfirmed)

        DirectBootUnlockReceiver.runUnlockedRecovery(ceContext, deContext, ceContext, database)

        val ledgerAfter = DirectBootDeliveryLedger.readUnacknowledgedRecords(deContext) as? LedgerStorageState.ValidWithRecords
        assertNotNull(
            "Ambiguous ACTION_SNOOZED after trimToLatest while session is non-terminal SNOOZED MUST preserve DE record",
            ledgerAfter
        )
        assertTrue(ledgerAfter!!.records.any { it.recordId == rec.recordId })

        val ceAfter = DirectBootCeTakeoverStore.inspectStorageState(ceContext) as? CeTakeoverStorageState.ValidWithRecords
        assertNotNull(
            "Ambiguous ACTION_SNOOZED after trimToLatest while session is non-terminal SNOOZED MUST preserve CE record",
            ceAfter
        )
        assertTrue(ceAfter!!.records.any { it.alarmId == alarmId && it.triggerTime == t1 })
    }

    // =========================================================================
    // Target 6 (H4-03): DAO Read Failure Must Leave DE & CE Completely Unchanged
    // =========================================================================
    @Test
    fun h4_03_daoReadFailureDuringCeOrphanCheck_leavesDeAndCeCompletelyUnchanged() = runBlocking {
        val alarmId = 8601L
        val trig = baseTime + 360_000L
        val rec = DirectBootDeliveryRecord.createNormal(
            alarmId = alarmId,
            triggerTime = trig,
            deliveredAt = trig + 10L,
            generation = 1,
            instanceToken = "legacy_claim_$alarmId",
            provenance = DirectBootDeliveryRecord.PROVENANCE_LEGACY_DELIVERY,
            restoreEpoch = 1L
        )
        assertTrue(DirectBootDeliveryLedger.appendRecord(deContext, rec) is DeliveryAppendResult.Appended)
        assertTrue(DirectBootCeTakeoverStore.recordDelivered(ceContext, rec, trig + 20L) is CeTakeoverIntakeResult.RecordedConfirmed)
        database.alarmEventDao().insert(
            AlarmEvent(
                alarmId = alarmId,
                alarmLabel = "DaoFailure 8601",
                scheduledTime = trig,
                firedAt = trig + 5L,
                action = AlarmEvent.ACTION_DISMISSED,
                actionAt = trig + 5_000L,
                dayOfWeek = 1
            )
        )

        val deRawBefore = DirectBootDeliveryLedger.getRawPayload(deContext)
        val ceRawBefore = ceContext.getSharedPreferences(DirectBootCeTakeoverStore.PREFS_NAME, Context.MODE_PRIVATE)
            .getString(DirectBootCeTakeoverStore.KEY_CE_TAKEOVER_PAYLOAD, null)
        assertNotNull(deRawBefore)
        assertNotNull(ceRawBefore)

        val realReceiptDao = database.directBootOccurrenceReceiptDao()
        val failingReceiptDao = spyk(realReceiptDao) {
            every { findByOccurrenceKey(any()) } throws RuntimeException("Simulated SQLite I/O error during CE orphan read")
        }
        val spyDb = spyk(database) {
            every { directBootOccurrenceReceiptDao() } returns failingReceiptDao
        }

        val res = DirectBootUnlockReceiver.runUnlockedRecovery(ceContext, deContext, ceContext, spyDb)
        assertTrue("DAO read failure must reject fail-closed (got $res)", res is DirectBootEventConsumerEngine.ConsumerExecutionResult.Rejected)

        val deRawAfter = DirectBootDeliveryLedger.getRawPayload(deContext)
        val ceRawAfter = ceContext.getSharedPreferences(DirectBootCeTakeoverStore.PREFS_NAME, Context.MODE_PRIVATE)
            .getString(DirectBootCeTakeoverStore.KEY_CE_TAKEOVER_PAYLOAD, null)

        assertEquals("DE DeliveryLedger MUST remain byte-unchanged when DAO read fails", deRawBefore, deRawAfter)
        assertEquals("CE TakeoverStore MUST remain byte-unchanged when DAO read fails", ceRawBefore, ceRawAfter)
    }
}
