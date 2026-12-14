package com.sysadmindoc.alarmclock.directboot

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.sysadmindoc.alarmclock.data.local.AlarmDatabase
import com.sysadmindoc.alarmclock.data.local.entity.AlarmEvent
import com.sysadmindoc.alarmclock.data.local.entity.ScheduleAuthorityMeta
import com.sysadmindoc.alarmclock.directboot.outputauthority.SharedOutputAuthorityGate
import com.sysadmindoc.alarmclock.receiver.outputAuthorityGateSeam
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Packet A curated NDL-R2BC tests (Task 2 legacy DE/CE protection & proven terminal retirement;
 * Task 3 Quick tests deferred to Packet B).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class Kno166NaturalDeliveryLedgerR2BCTest {

    private lateinit var ceContext: Context
    private lateinit var deContext: Context
    private lateinit var database: AlarmDatabase
    private lateinit var gate: SharedOutputAuthorityGate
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
        gate = SharedOutputAuthorityGate(bootCount = bootCount, processSessionToken = "proc-r2bc")
        gate.isEnabled = false
        outputAuthorityGateSeam = gate
    }

    @After
    fun tearDown() {
        clearAllStorageAndSeams()
        database.close()
    }

    private fun clearAllStorageAndSeams() {
        outputAuthorityGateSeam = null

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

    private fun dePrefs(): SharedPreferences =
        deContext.getSharedPreferences(DirectBootLegacyClaimStore.PREFS_NAME, Context.MODE_PRIVATE)

    private fun writeLegacyClaimsToKey(keyName: String, records: List<LegacyClaimRecord>) {
        val payload = DirectBootLegacyClaimStore.serializeRecordsToJson(records)
        assertTrue(dePrefs().edit().putString(keyName, payload).commit())
    }

    // =========================================================================
    // Task 2: Protect active, UNKNOWN, and unproven DE/CE Legacy records;
    //         evacuate/release ONLY with positive Legacy terminal proof.
    // =========================================================================

    @Test
    fun t2_01_deActiveClaimStates_protectDeAndCeLegacyRecords_neverEvacuatedOrReleased() = runBlocking {
        val activeStates = listOf(
            LegacyClaimState.CLAIMED_RECEIVER,
            LegacyClaimState.START_REQUESTED,
            LegacyClaimState.SERVICE_ACCEPTED,
            LegacyClaimState.OUTPUT_CLAIMING,
            LegacyClaimState.OUTPUT_OBSERVED
        )

        for ((idx, state) in activeStates.withIndex()) {
            clearAllStorageAndSeams()
            val alarmId = 7100L + idx
            val trig = baseTime + (idx + 1) * 60_000L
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
            assertTrue(
                DirectBootCeTakeoverStore.recordDelivered(ceContext, rec, trig + 20L)
                    is CeTakeoverIntakeResult.RecordedConfirmed
            )
            val claimKey = if (idx % 2 == 0) {
                DirectBootLegacyClaimStore.KEY_LEGACY_CLAIM_STORE_PAYLOAD
            } else {
                DirectBootLegacyClaimStore.KEY_UNLOCKED_LEGACY_CLAIM
            }
            writeLegacyClaimsToKey(
                claimKey,
                listOf(
                    LegacyClaimRecord(
                        alarmId = alarmId,
                        scheduledAt = trig,
                        refireCount = 0,
                        source = LegacyClaimSource.ALARM_RECEIVER,
                        claimNonce = "active-nonce-$idx",
                        processSessionToken = "proc-r2bc",
                        bootCount = bootCount,
                        state = state
                    )
                )
            )

            val res = DirectBootUnlockReceiver.runUnlockedRecovery(ceContext, deContext, ceContext, database)
            assertTrue("Recovery must complete cleanly without deleting active claim ($state): $res", res is DirectBootEventConsumerEngine.ConsumerExecutionResult.Success)

            val ledgerAfter = DirectBootDeliveryLedger.readUnacknowledgedRecords(deContext) as? LedgerStorageState.ValidWithRecords
            assertNotNull("Active claim ($state) must retain DE DeliveryLedger record", ledgerAfter)
            assertTrue(ledgerAfter!!.records.any { it.recordId == rec.recordId })

            val ceAfter = DirectBootCeTakeoverStore.inspectStorageState(ceContext) as? CeTakeoverStorageState.ValidWithRecords
            assertNotNull("Active claim ($state) must retain CE Takeover record", ceAfter)
            assertTrue(ceAfter!!.records.any { it.alarmId == alarmId && it.triggerTime == trig })
        }
    }

    @Test
    fun t2_02_deAndCeUnknownClaim_neverEvacuatedOrReleased() = runBlocking {
        val alarmId = 7201L
        val trig = baseTime + 120_000L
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
        assertTrue(
            DirectBootCeTakeoverStore.recordDelivered(ceContext, rec, trig + 20L)
                is CeTakeoverIntakeResult.RecordedConfirmed
        )
        writeLegacyClaimsToKey(
            DirectBootLegacyClaimStore.KEY_UNLOCKED_LEGACY_CLAIM,
            listOf(
                LegacyClaimRecord(
                    alarmId = alarmId,
                    scheduledAt = trig,
                    refireCount = 0,
                    source = LegacyClaimSource.ALARM_RECEIVER,
                    claimNonce = "unknown-nonce",
                    processSessionToken = "proc-old",
                    bootCount = 11L,
                    state = LegacyClaimState.UNKNOWN
                )
            )
        )

        val res = DirectBootUnlockReceiver.runUnlockedRecovery(ceContext, deContext, ceContext, database)
        assertTrue("Recovery must succeed without dropping UNKNOWN claim: $res", res is DirectBootEventConsumerEngine.ConsumerExecutionResult.Success)

        val ledgerAfter = DirectBootDeliveryLedger.readUnacknowledgedRecords(deContext) as? LedgerStorageState.ValidWithRecords
        assertNotNull("UNKNOWN claim must preserve DE DeliveryLedger record", ledgerAfter)
        assertEquals(1, ledgerAfter!!.records.size)

        val ceAfter = DirectBootCeTakeoverStore.inspectStorageState(ceContext) as? CeTakeoverStorageState.ValidWithRecords
        assertNotNull("UNKNOWN claim must preserve CE Takeover record", ceAfter)
        assertEquals(1, ceAfter!!.records.size)
    }

    @Test
    fun t2_03_unprovenHistoricalLegacyDeAndCeRecords_retainedSafely() = runBlocking {
        val alarmId = 7301L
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
        assertTrue(
            DirectBootCeTakeoverStore.recordDelivered(ceContext, rec, trig + 20L)
                is CeTakeoverIntakeResult.RecordedConfirmed
        )

        val res = DirectBootUnlockReceiver.runUnlockedRecovery(ceContext, deContext, ceContext, database)
        assertTrue("Recovery must succeed while safely retaining unproven records: $res", res is DirectBootEventConsumerEngine.ConsumerExecutionResult.Success)

        val ledgerAfter = DirectBootDeliveryLedger.readUnacknowledgedRecords(deContext) as? LedgerStorageState.ValidWithRecords
        assertNotNull("Unproven historical DE PROVENANCE_LEGACY_DELIVERY record MUST NOT be deleted", ledgerAfter)
        assertTrue(ledgerAfter!!.records.any { it.recordId == rec.recordId })

        val ceAfter = DirectBootCeTakeoverStore.inspectStorageState(ceContext) as? CeTakeoverStorageState.ValidWithRecords
        assertNotNull("Unproven historical CE PROVENANCE_LEGACY_DELIVERY record MUST NOT be released", ceAfter)
        assertTrue(ceAfter!!.records.any { it.alarmId == alarmId && it.triggerTime == trig })
    }

    @Test
    fun t2_04_provenTerminalLegacyClaim_evacuatesExactOccurrenceOnly_andPreservesSubsequentOccurrenceAndV2Boot() = runBlocking {
        val alarmId = 7401L
        val trig1 = baseTime + 60_000L
        val trig2 = baseTime + 120_000L
        val v2Trigger = baseTime + 240_000L

        val rec1 = DirectBootDeliveryRecord.createNormal(
            alarmId = alarmId,
            triggerTime = trig1,
            deliveredAt = trig1 + 10L,
            generation = 1,
            instanceToken = "legacy_claim_1",
            provenance = DirectBootDeliveryRecord.PROVENANCE_LEGACY_DELIVERY,
            restoreEpoch = 1L
        )
        val rec2 = DirectBootDeliveryRecord.createNormal(
            alarmId = alarmId,
            triggerTime = trig2,
            deliveredAt = trig2 + 10L,
            generation = 1,
            instanceToken = "legacy_claim_2",
            provenance = DirectBootDeliveryRecord.PROVENANCE_LEGACY_DELIVERY,
            restoreEpoch = 1L
        )
        val v2Boot = DirectBootDeliveryRecord.createNormal(
            alarmId = 7402L,
            triggerTime = v2Trigger,
            deliveredAt = v2Trigger + 10L,
            generation = 1,
            instanceToken = "v2_boot_preserve",
            provenance = "BOOT",
            restoreEpoch = 2L
        )
        assertTrue(DirectBootDeliveryLedger.appendRecord(deContext, rec1) is DeliveryAppendResult.Appended)
        assertTrue(DirectBootDeliveryLedger.appendRecord(deContext, rec2) is DeliveryAppendResult.Appended)
        assertTrue(DirectBootDeliveryLedger.appendRecord(deContext, v2Boot) is DeliveryAppendResult.Appended)

        assertTrue(
            DirectBootCeTakeoverStore.recordDelivered(ceContext, rec1, trig1 + 20L)
                is CeTakeoverIntakeResult.RecordedConfirmed
        )
        assertTrue(
            DirectBootCeTakeoverStore.recordDelivered(ceContext, rec2, trig2 + 20L)
                is CeTakeoverIntakeResult.RecordedConfirmed
        )

        writeLegacyClaimsToKey(
            DirectBootLegacyClaimStore.KEY_LEGACY_CLAIM_STORE_PAYLOAD,
            listOf(
                LegacyClaimRecord(
                    alarmId = alarmId,
                    scheduledAt = trig1,
                    refireCount = 0,
                    source = LegacyClaimSource.ALARM_RECEIVER,
                    claimNonce = "term-nonce-1",
                    processSessionToken = "proc-r2bc",
                    bootCount = bootCount,
                    state = LegacyClaimState.TERMINAL,
                    terminalOutcome = LegacyTerminalOutcome.CONSUMED_DISMISSED,
                    migratedFromLedgerRecordId = rec1.recordId
                ),
                LegacyClaimRecord(
                    alarmId = alarmId,
                    scheduledAt = trig2,
                    refireCount = 0,
                    source = LegacyClaimSource.ALARM_RECEIVER,
                    claimNonce = "unk-nonce-2",
                    processSessionToken = "proc-r2bc",
                    bootCount = bootCount,
                    state = LegacyClaimState.UNKNOWN
                )
            )
        )

        val res = DirectBootUnlockReceiver.runUnlockedRecovery(ceContext, deContext, ceContext, database)
        assertTrue("Recovery must succeed: $res", res is DirectBootEventConsumerEngine.ConsumerExecutionResult.Success)

        val ledgerAfter = DirectBootDeliveryLedger.readUnacknowledgedRecords(deContext) as? LedgerStorageState.ValidWithRecords
        assertNotNull(ledgerAfter)
        assertFalse("Proven TERMINAL occurrence 1 DE record must be evacuated", ledgerAfter!!.records.any { it.recordId == rec1.recordId })
        assertTrue("UNKNOWN occurrence 2 of same alarmId must be preserved in DE", ledgerAfter.records.any { it.recordId == rec2.recordId })
        assertTrue("V2 BOOT record must be preserved byte-for-field", ledgerAfter.records.any { it == v2Boot })

        val ceAfter = DirectBootCeTakeoverStore.inspectStorageState(ceContext) as? CeTakeoverStorageState.ValidWithRecords
        assertNotNull(ceAfter)
        assertFalse("Proven TERMINAL occurrence 1 CE orphan must be released", ceAfter!!.records.any { it.alarmId == alarmId && it.triggerTime == trig1 })
        assertTrue("UNKNOWN occurrence 2 CE record must be preserved", ceAfter.records.any { it.alarmId == alarmId && it.triggerTime == trig2 })
        assertTrue("Must NOT forge Room 38 receipt for evacuated legacy occurrence", database.directBootOccurrenceReceiptDao().findByAlarmId(alarmId).isEmpty())
    }

    @Test
    fun t2_05_provenTerminalRoomAlarmEvent_whenClaimAlreadyRetired_evacuatesDeAndReleasesCe_andAllowsSubsequentV2Takeover() = runBlocking {
        val legacyId = 7501L
        val legacyTrig = baseTime + 60_000L
        val legacyRec = DirectBootDeliveryRecord.createNormal(
            alarmId = legacyId,
            triggerTime = legacyTrig,
            deliveredAt = legacyTrig + 10L,
            generation = 1,
            instanceToken = "legacy_claim_$legacyId",
            provenance = DirectBootDeliveryRecord.PROVENANCE_LEGACY_DELIVERY,
            restoreEpoch = 1L
        )
        assertTrue(DirectBootDeliveryLedger.appendRecord(deContext, legacyRec) is DeliveryAppendResult.Appended)
        assertTrue(
            DirectBootCeTakeoverStore.recordDelivered(ceContext, legacyRec, legacyTrig + 20L)
                is CeTakeoverIntakeResult.RecordedConfirmed
        )
        database.alarmEventDao().insert(
            AlarmEvent(
                alarmId = legacyId,
                alarmLabel = "Legacy $legacyId",
                scheduledTime = legacyTrig,
                firedAt = legacyTrig + 5L,
                action = AlarmEvent.ACTION_DISMISSED,
                actionAt = legacyTrig + 5_000L,
                dayOfWeek = 1
            )
        )

        val v2Id = 7502L
        val v2Trig = baseTime + 120_000L
        val v2De = DirectBootDeliveryRecord.createNormal(
            alarmId = v2Id,
            triggerTime = v2Trig,
            deliveredAt = v2Trig + 10L,
            generation = 1,
            instanceToken = "v2_boot_$v2Id",
            provenance = "BOOT",
            restoreEpoch = 2L
        )
        val v2Witness = DirectBootFiredWitnessRecord.createNormal(
            alarmId = v2Id,
            triggerTime = v2Trig,
            generation = 1,
            instanceToken = "v2_boot_$v2Id",
            restoreEpoch = 2L,
            deliveryMode = DirectBootFiredWitnessRecord.MODE_SOUND_AND_VIBRATION,
            deliveryOutcome = DirectBootFiredWitnessRecord.OUTCOME_OUTPUT_START_ACCEPTED,
            observedAtEpochMs = v2Trig + 15L
        )
        assertTrue(DirectBootDeliveryLedger.appendRecord(deContext, v2De) is DeliveryAppendResult.Appended)
        assertTrue(DirectBootFiredWitnessLedger.appendWitness(deContext, v2Witness) is WitnessAppendResult.Appended)

        val res = DirectBootUnlockReceiver.runUnlockedRecovery(ceContext, deContext, ceContext, database)
        assertTrue("Recovery must succeed: $res", res is DirectBootEventConsumerEngine.ConsumerExecutionResult.Success)

        val ledgerAfter = DirectBootDeliveryLedger.readUnacknowledgedRecords(deContext)
        assertTrue("Proven legacy record and consumed V2 record must both be retired (got $ledgerAfter)", ledgerAfter is LedgerStorageState.ValidEmpty || ledgerAfter is LedgerStorageState.Absent)
        val ceAfter = DirectBootCeTakeoverStore.inspectStorageState(ceContext)
        assertTrue("CE takeover store must be empty after cleanup + V2 consumption (got $ceAfter)", ceAfter is CeTakeoverStorageState.ValidEmpty || ceAfter is CeTakeoverStorageState.Absent)
        assertTrue("Must NOT forge Room 38 receipt for legacy alarm", database.directBootOccurrenceReceiptDao().findByAlarmId(legacyId).isEmpty())
        assertEquals("V2 BOOT alarm must commit Room 38 receipt", 1, database.directBootOccurrenceReceiptDao().findByAlarmId(v2Id).size)
    }

    @Test
    fun t2_06_corruptAndUnsupportedClaim_failClosedPreservingRawBytes() = runBlocking {
        val corruptJson = "{corrupt_claim_json"
        val futureJson = """{"schemaVersion":99,"records":[]}"""

        dePrefs().edit().putString(DirectBootLegacyClaimStore.KEY_LEGACY_CLAIM_STORE_PAYLOAD, corruptJson).commit()
        val res1 = DirectBootUnlockReceiver.runUnlockedRecovery(ceContext, deContext, ceContext, database)
        assertFalse("Corrupt gated claim store must fail closed", res1 is DirectBootEventConsumerEngine.ConsumerExecutionResult.Success)
        assertEquals(corruptJson, dePrefs().getString(DirectBootLegacyClaimStore.KEY_LEGACY_CLAIM_STORE_PAYLOAD, null))

        dePrefs().edit().clear().commit()
        dePrefs().edit().putString(DirectBootLegacyClaimStore.KEY_UNLOCKED_LEGACY_CLAIM, futureJson).commit()
        val res2 = DirectBootUnlockReceiver.runUnlockedRecovery(ceContext, deContext, ceContext, database)
        assertFalse("Unsupported unlocked claim schema must fail closed", res2 is DirectBootEventConsumerEngine.ConsumerExecutionResult.Success)
        assertEquals(futureJson, dePrefs().getString(DirectBootLegacyClaimStore.KEY_UNLOCKED_LEGACY_CLAIM, null))
    }
}
