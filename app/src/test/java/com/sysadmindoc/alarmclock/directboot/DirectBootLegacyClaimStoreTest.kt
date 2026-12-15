package com.sysadmindoc.alarmclock.directboot

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class DirectBootLegacyClaimStoreTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        DirectBootLegacyClaimStore.resetSeamsForTesting()
        clearStorage()
    }

    @After
    fun tearDown() {
        DirectBootLegacyClaimStore.resetSeamsForTesting()
        clearStorage()
    }

    private fun clearStorage() {
        context.getSharedPreferences(DirectBootLegacyClaimStore.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()
        context.getSharedPreferences(DirectBootFiredWitnessLedger.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    private fun sampleClaim(
        alarmId: Long = 100L,
        scheduledAt: Long = 1_700_000_000_000L,
        refireCount: Int = 0,
        source: LegacyClaimSource = LegacyClaimSource.ALARM_RECEIVER,
        nonce: String = "n1",
        proc: String = "proc-1",
        boot: Long = 10L,
        state: LegacyClaimState = LegacyClaimState.CLAIMED_RECEIVER,
        terminalOutcome: LegacyTerminalOutcome? = null
    ) = LegacyClaimRecord(
        alarmId = alarmId,
        scheduledAt = scheduledAt,
        refireCount = refireCount,
        source = source,
        claimNonce = nonce,
        processSessionToken = proc,
        bootCount = boot,
        state = state,
        terminalOutcome = terminalOutcome
    )

    // =========================================================================
    // 1. Initial State & Basic Lifecycle
    // =========================================================================

    @Test
    fun testInspectStorageState_whenAbsent_returnsAbsent() {
        val state = DirectBootLegacyClaimStore.inspectStorageState(context)
        assertTrue(state is LegacyClaimStorageState.Absent)
    }

    @Test
    fun testMonotonicLifecycleTransitions_succeedInOrder() {
        val claim = sampleClaim()
        val writeRes = DirectBootLegacyClaimStore.writeInitialClaim(context, claim)
        assertTrue(writeRes is LegacyClaimWriteResult.Committed)
        assertEquals(1, (writeRes as LegacyClaimWriteResult.Committed).activeCount)

        val t1 = DirectBootLegacyClaimStore.transition(
            context = context,
            key = claim.key,
            expectedFrom = LegacyClaimState.CLAIMED_RECEIVER,
            toState = LegacyClaimState.START_REQUESTED,
            expectedNonce = "n1",
            newNonce = "n2",
            processSessionToken = "proc-1",
            bootCount = 10L
        )
        assertTrue(t1 is LegacyClaimWriteResult.Committed)

        val t2 = DirectBootLegacyClaimStore.transition(
            context = context,
            key = claim.key,
            expectedFrom = LegacyClaimState.START_REQUESTED,
            toState = LegacyClaimState.SERVICE_ACCEPTED,
            expectedNonce = "n2",
            newNonce = "n3",
            processSessionToken = "proc-1",
            bootCount = 10L
        )
        assertTrue(t2 is LegacyClaimWriteResult.Committed)

        val t3 = DirectBootLegacyClaimStore.transition(
            context = context,
            key = claim.key,
            expectedFrom = LegacyClaimState.SERVICE_ACCEPTED,
            toState = LegacyClaimState.OUTPUT_CLAIMING,
            expectedNonce = "n3",
            newNonce = "n4",
            processSessionToken = "proc-1",
            bootCount = 10L
        )
        assertTrue(t3 is LegacyClaimWriteResult.Committed)

        val t4 = DirectBootLegacyClaimStore.transition(
            context = context,
            key = claim.key,
            expectedFrom = LegacyClaimState.OUTPUT_CLAIMING,
            toState = LegacyClaimState.OUTPUT_OBSERVED,
            expectedNonce = "n4",
            newNonce = "n5",
            processSessionToken = "proc-1",
            bootCount = 10L
        )
        assertTrue(t4 is LegacyClaimWriteResult.Committed)

        val t5 = DirectBootLegacyClaimStore.transition(
            context = context,
            key = claim.key,
            expectedFrom = LegacyClaimState.OUTPUT_OBSERVED,
            toState = LegacyClaimState.TERMINAL,
            expectedNonce = "n5",
            newNonce = "n6",
            processSessionToken = "proc-1",
            bootCount = 10L,
            terminalOutcome = LegacyTerminalOutcome.CONSUMED_DISMISSED
        )
        assertTrue(t5 is LegacyClaimWriteResult.Committed)
    }

    // =========================================================================
    // 2. Monotonicity & Nonce Verification
    // =========================================================================

    @Test
    fun testNonMonotonicRegressionAndTerminalReopen_areRejected() {
        val claim = sampleClaim()
        DirectBootLegacyClaimStore.writeInitialClaim(context, claim)
        DirectBootLegacyClaimStore.transition(context, claim.key, LegacyClaimState.CLAIMED_RECEIVER, LegacyClaimState.START_REQUESTED, "n1", "n2", "proc-1", 10L)
        DirectBootLegacyClaimStore.transition(context, claim.key, LegacyClaimState.START_REQUESTED, LegacyClaimState.OUTPUT_OBSERVED, "n2", "n3", "proc-1", 10L)

        // Attempt regression OUTPUT_OBSERVED -> CLAIMED_RECEIVER
        val regress = DirectBootLegacyClaimStore.transition(context, claim.key, LegacyClaimState.OUTPUT_OBSERVED, LegacyClaimState.CLAIMED_RECEIVER, "n3", "n4", "proc-1", 10L)
        assertTrue(regress is LegacyClaimWriteResult.RejectedInvalidTransition)

        DirectBootLegacyClaimStore.transition(
            context,
            claim.key,
            LegacyClaimState.OUTPUT_OBSERVED,
            LegacyClaimState.TERMINAL,
            "n3",
            "n4",
            "proc-1",
            10L,
            terminalOutcome = LegacyTerminalOutcome.CONSUMED_DISMISSED
        )

        // Attempt reopen TERMINAL -> START_REQUESTED
        val reopen = DirectBootLegacyClaimStore.transition(context, claim.key, LegacyClaimState.TERMINAL, LegacyClaimState.START_REQUESTED, "n4", "n5", "proc-1", 10L)
        assertTrue(reopen is LegacyClaimWriteResult.RejectedInvalidTransition)
    }

    @Test
    fun testTransitionWithNonceMismatch_isRejected() {
        val claim = sampleClaim()
        DirectBootLegacyClaimStore.writeInitialClaim(context, claim)
        val mismatch = DirectBootLegacyClaimStore.transition(
            context,
            claim.key,
            LegacyClaimState.CLAIMED_RECEIVER,
            LegacyClaimState.START_REQUESTED,
            expectedNonce = "wrong-nonce",
            newNonce = "n2",
            processSessionToken = "proc-1",
            bootCount = 10L
        )
        assertTrue(mismatch is LegacyClaimWriteResult.RejectedInvalidTransition)
    }

    // =========================================================================
    // 3. UNKNOWN State Preservation
    // =========================================================================

    @Test
    fun testUnknownState_neverSilentlyRecoversToActiveOrTerminalWithoutCeProof() {
        val claim = sampleClaim(state = LegacyClaimState.START_REQUESTED)
        DirectBootLegacyClaimStore.writeInitialClaim(context, claim)
        DirectBootLegacyClaimStore.transition(context, claim.key, LegacyClaimState.START_REQUESTED, LegacyClaimState.UNKNOWN, "n1", "n2", "proc-1", 10L)

        val silentRecover = DirectBootLegacyClaimStore.transition(context, claim.key, LegacyClaimState.UNKNOWN, LegacyClaimState.OUTPUT_OBSERVED, "n2", "n3", "proc-1", 10L)
        assertTrue(silentRecover is LegacyClaimWriteResult.RejectedInvalidTransition)

        val retireUnknown = DirectBootLegacyClaimStore.retireQualifiedTerminal(
            context,
            claim.key,
            hasCeDurableProof = true,
            isAbsentFromV2QueueAndOwner = true
        )
        assertTrue(retireUnknown is LegacyClaimRetirementResult.Rejected)
    }

    // =========================================================================
    // 4. Capacity Management: 31 -> 32 Succeeds, 33 Fails Closed
    // =========================================================================

    @Test
    fun testCapacity31to32Succeeds_and33rdFailsClosedWhenUnresolved() {
        for (i in 1L..31L) {
            val r = DirectBootLegacyClaimStore.writeInitialClaim(
                context,
                sampleClaim(alarmId = i, scheduledAt = 1_700_000_000_000L + i, nonce = "n-$i")
            )
            assertTrue(r is LegacyClaimWriteResult.Committed)
        }
        val r32 = DirectBootLegacyClaimStore.writeInitialClaim(
            context,
            sampleClaim(alarmId = 32L, scheduledAt = 1_700_000_000_032L, nonce = "n-32")
        )
        assertTrue(r32 is LegacyClaimWriteResult.Committed)
        assertEquals(32, (r32 as LegacyClaimWriteResult.Committed).activeCount)

        val r33 = DirectBootLegacyClaimStore.writeInitialClaim(
            context,
            sampleClaim(alarmId = 33L, scheduledAt = 1_700_000_000_033L, nonce = "n-33")
        )
        assertTrue(r33 is LegacyClaimWriteResult.RejectedCapacityExhausted)
    }

    // =========================================================================
    // 5. Retirement Verification & Slot Reclaim
    // =========================================================================

    @Test
    fun testRetirement_rejectsAgeOnly_andAllows33rdOnlyAfterQualifiedTerminalRetirement() {
        for (i in 1L..32L) {
            val claim = sampleClaim(alarmId = i, scheduledAt = 1_700_000_000_000L + i, nonce = "n-$i")
            DirectBootLegacyClaimStore.writeInitialClaim(context, claim)
            if (i == 1L) {
                DirectBootLegacyClaimStore.transition(context, claim.key, LegacyClaimState.CLAIMED_RECEIVER, LegacyClaimState.START_REQUESTED, "n-1", "n-1b", "proc-1", 10L)
                DirectBootLegacyClaimStore.transition(context, claim.key, LegacyClaimState.START_REQUESTED, LegacyClaimState.OUTPUT_OBSERVED, "n-1b", "n-1c", "proc-1", 10L)
                DirectBootLegacyClaimStore.transition(
                    context,
                    claim.key,
                    LegacyClaimState.OUTPUT_OBSERVED,
                    LegacyClaimState.TERMINAL,
                    "n-1c",
                    "n-1d",
                    "proc-1",
                    10L,
                    terminalOutcome = LegacyTerminalOutcome.CONSUMED_DISMISSED
                )
            }
        }

        val key1 = OutputOccurrenceKey(1L, 1_700_000_000_001L, 0)

        // Age-only retirement must be rejected
        assertTrue(
            DirectBootLegacyClaimStore.retireQualifiedTerminal(
                context, key1, hasCeDurableProof = false, isAbsentFromV2QueueAndOwner = true, ageMsOnly = true
            ) is LegacyClaimRetirementResult.Rejected
        )

        // Missing CE proof or present in V2 queue must be rejected
        assertTrue(
            DirectBootLegacyClaimStore.retireQualifiedTerminal(
                context, key1, hasCeDurableProof = false, isAbsentFromV2QueueAndOwner = true
            ) is LegacyClaimRetirementResult.Rejected
        )
        assertTrue(
            DirectBootLegacyClaimStore.retireQualifiedTerminal(
                context, key1, hasCeDurableProof = true, isAbsentFromV2QueueAndOwner = false
            ) is LegacyClaimRetirementResult.Rejected
        )

        // Qualified retirement frees slot 32 -> 31, allowing 33rd claim
        val retired = DirectBootLegacyClaimStore.retireQualifiedTerminal(
            context, key1, hasCeDurableProof = true, isAbsentFromV2QueueAndOwner = true
        )
        assertTrue(retired is LegacyClaimRetirementResult.Retired)
        assertEquals(31, (retired as LegacyClaimRetirementResult.Retired).remainingCount)

        val r33 = DirectBootLegacyClaimStore.writeInitialClaim(
            context,
            sampleClaim(alarmId = 33L, scheduledAt = 1_700_000_000_033L, nonce = "n-33")
        )
        assertTrue(r33 is LegacyClaimWriteResult.Committed)
    }

    // =========================================================================
    // 6. Fail-Closed on Corrupt / Unsupported Schema
    // =========================================================================

    @Test
    fun testCorruptAndUnsupportedSchema_failClosedWithoutClearingRawPayload() {
        val prefs = DirectBootLegacyClaimStore.prefs(context)
        val corruptRaw = "{corrupt-json!!"
        prefs.edit().putString(DirectBootLegacyClaimStore.KEY_LEGACY_CLAIM_STORE_PAYLOAD, corruptRaw).commit()

        assertTrue(DirectBootLegacyClaimStore.inspectStorageState(context) is LegacyClaimStorageState.Corrupt)
        val writeResult = DirectBootLegacyClaimStore.writeInitialClaim(context, sampleClaim())
        assertTrue(writeResult is LegacyClaimWriteResult.RejectedStorageCorrupt)
        assertEquals(corruptRaw, prefs.getString(DirectBootLegacyClaimStore.KEY_LEGACY_CLAIM_STORE_PAYLOAD, null))

        val unsupportedRaw = """{"schemaVersion":99,"records":[]}"""
        prefs.edit().putString(DirectBootLegacyClaimStore.KEY_LEGACY_CLAIM_STORE_PAYLOAD, unsupportedRaw).commit()

        assertTrue(DirectBootLegacyClaimStore.inspectStorageState(context) is LegacyClaimStorageState.UnsupportedSchema)
        val writeResult2 = DirectBootLegacyClaimStore.writeInitialClaim(context, sampleClaim())
        assertTrue(writeResult2 is LegacyClaimWriteResult.RejectedUnsupportedSchema)
        assertEquals(unsupportedRaw, prefs.getString(DirectBootLegacyClaimStore.KEY_LEGACY_CLAIM_STORE_PAYLOAD, null))
    }

    // =========================================================================
    // 7. Commit False / Exception / Readback Mismatch Distinction
    // =========================================================================

    @Test
    fun testCommitSeamFailure_returnsPersistenceFailedAndRestoresPreviousPayload() {
        DirectBootLegacyClaimStore.commitSeam = { _, _ -> false }
        val res = DirectBootLegacyClaimStore.writeInitialClaim(context, sampleClaim())
        assertTrue(res is LegacyClaimWriteResult.RejectedPersistenceFailed)
        assertFalse((res as LegacyClaimWriteResult.RejectedPersistenceFailed).isReadbackMismatch)
    }

    @Test
    fun testCommitSeamException_returnsPersistenceFailed() {
        DirectBootLegacyClaimStore.commitSeam = { _, _ -> throw RuntimeException("Disk full") }
        val res = DirectBootLegacyClaimStore.writeInitialClaim(context, sampleClaim())
        assertTrue(res is LegacyClaimWriteResult.RejectedPersistenceFailed)
        assertFalse((res as LegacyClaimWriteResult.RejectedPersistenceFailed).isReadbackMismatch)
    }

    @Test
    fun testReadbackMismatch_returnsPersistenceFailedWithReadbackMismatchTrue() {
        var reads = 0
        DirectBootLegacyClaimStore.readbackSeam = { prefs ->
            reads++
            if (reads == 1) {
                prefs.getString(DirectBootLegacyClaimStore.KEY_LEGACY_CLAIM_STORE_PAYLOAD, null)
            } else {
                "tampered-payload"
            }
        }
        val res = DirectBootLegacyClaimStore.writeInitialClaim(context, sampleClaim())
        assertTrue(res is LegacyClaimWriteResult.RejectedPersistenceFailed)
        assertTrue((res as LegacyClaimWriteResult.RejectedPersistenceFailed).isReadbackMismatch)
    }

    // =========================================================================
    // 8. Idempotency & Duplicate Rejection
    // =========================================================================

    @Test
    fun testWriteInitialClaim_whenDuplicateKey_returnsDuplicateRejected() {
        val claim = sampleClaim()
        val r1 = DirectBootLegacyClaimStore.writeInitialClaim(context, claim)
        assertTrue(r1 is LegacyClaimWriteResult.Committed)

        val r2 = DirectBootLegacyClaimStore.writeInitialClaim(context, claim.copy(claimNonce = "different-nonce"))
        assertTrue(r2 is LegacyClaimWriteResult.RejectedDuplicate)
    }

    // =========================================================================
    // 9. Old Ledger Migration Contract (Isolated)
    // =========================================================================

    @Test
    fun testOldLedgerMigration_migratesViaCopyReadbackAndScopedRetire() {
        val oldLegacy = LegacyLedgerMigrationRecord(
            recordId = "delivery_NORMAL_77_gen1_legacy_claim_77_trig1700000000777",
            kind = "NORMAL",
            alarmId = 77L,
            triggerTime = 1_700_000_000_777L,
            deliveredAt = 1_700_000_000_780L,
            generation = 1,
            instanceToken = "legacy_claim_77",
            provenance = "LEGACY_DELIVERY",
            restoreEpoch = 1L
        )
        var retiredId: String? = null
        val res = DirectBootLegacyClaimStore.migrateOldLedgerLegacyClaim(
            context = context,
            ledgerRecord = oldLegacy,
            hasCeTerminalProof = false,
            isAbsentFromV2QueueAndOwner = true,
            retireFromOldLedger = { id ->
                retiredId = id
                true
            }
        )
        assertTrue(res is LegacyMigrationResult.MigratedAndRetired)
        assertEquals(oldLegacy.recordId, retiredId)
        val state = DirectBootLegacyClaimStore.inspectStorageState(context)
        val stored = (state as LegacyClaimStorageState.ValidWithRecords).records.single()
        assertEquals(LegacyClaimState.UNKNOWN, stored.state)
        assertEquals(oldLegacy.recordId, stored.migratedFromLedgerRecordId)

        // Non-legacy record is untouched
        val v2Record = oldLegacy.copy(
            recordId = "delivery_NORMAL_88_gen2_tok_abc_trig1700000000888",
            alarmId = 88L,
            generation = 2,
            instanceToken = "tok_abc",
            provenance = "BOOT"
        )
        val resNonLegacy = DirectBootLegacyClaimStore.migrateOldLedgerLegacyClaim(
            context = context,
            ledgerRecord = v2Record,
            hasCeTerminalProof = true,
            isAbsentFromV2QueueAndOwner = true,
            retireFromOldLedger = { true }
        )
        assertTrue(resNonLegacy is LegacyMigrationResult.IgnoredNonLegacy)
    }

    @Test
    fun testOldLedgerMigration_idempotentOnCrashMidMigration() {
        val oldLegacy = LegacyLedgerMigrationRecord(
            recordId = "delivery_NORMAL_77_gen1_legacy_claim_77_trig1700000000777",
            kind = "NORMAL",
            alarmId = 77L,
            triggerTime = 1_700_000_000_777L,
            deliveredAt = 1_700_000_000_780L,
            generation = 1,
            instanceToken = "legacy_claim_77",
            provenance = "LEGACY_DELIVERY",
            restoreEpoch = 1L
        )
        // First run: old ledger retirement fails (crash/power cut)
        val res1 = DirectBootLegacyClaimStore.migrateOldLedgerLegacyClaim(
            context = context,
            ledgerRecord = oldLegacy,
            hasCeTerminalProof = false,
            isAbsentFromV2QueueAndOwner = true,
            retireFromOldLedger = { false }
        )
        assertTrue(res1 is LegacyMigrationResult.CopiedPendingRetire)

        // Second run: retry succeeds in retiring old ledger without creating duplicate in LegacyClaimStore
        var retired = false
        val res2 = DirectBootLegacyClaimStore.migrateOldLedgerLegacyClaim(
            context = context,
            ledgerRecord = oldLegacy,
            hasCeTerminalProof = false,
            isAbsentFromV2QueueAndOwner = true,
            retireFromOldLedger = {
                retired = true
                true
            }
        )
        assertTrue(res2 is LegacyMigrationResult.MigratedAndRetired)
        assertTrue(retired)
        val state = DirectBootLegacyClaimStore.inspectStorageState(context)
        assertEquals(1, (state as LegacyClaimStorageState.ValidWithRecords).records.size)
    }

    // =========================================================================
    // 9. S5-A Nonce and Provenance Strict Enforcement (RED -> GREEN)
    // =========================================================================

    @Test
    fun testTransition_rejectsNullOrBlankExpectedNonce() {
        val claim = sampleClaim(nonce = "nonce-valid")
        DirectBootLegacyClaimStore.writeInitialClaim(context, claim)

        // Passing null expectedNonce must be rejected fail-closed
        val resNull = DirectBootLegacyClaimStore.transition(
            context = context,
            key = claim.key,
            expectedFrom = LegacyClaimState.CLAIMED_RECEIVER,
            toState = LegacyClaimState.START_REQUESTED,
            expectedNonce = null,
            newNonce = "nonce-next",
            processSessionToken = "proc-1",
            bootCount = 10L
        )
        assertTrue("Null expectedNonce must be rejected", resNull is LegacyClaimWriteResult.RejectedInvalidTransition)

        // Passing blank expectedNonce must be rejected fail-closed
        val resBlank = DirectBootLegacyClaimStore.transition(
            context = context,
            key = claim.key,
            expectedFrom = LegacyClaimState.CLAIMED_RECEIVER,
            toState = LegacyClaimState.START_REQUESTED,
            expectedNonce = "   ",
            newNonce = "nonce-next",
            processSessionToken = "proc-1",
            bootCount = 10L
        )
        assertTrue("Blank expectedNonce must be rejected", resBlank is LegacyClaimWriteResult.RejectedInvalidTransition)
    }

    @Test
    fun testTransition_rejectsProvenanceMismatch_whenNotTransitioningToUnknown() {
        val claim = sampleClaim(proc = "proc-1", boot = 10L, nonce = "n1")
        DirectBootLegacyClaimStore.writeInitialClaim(context, claim)

        // Process token mismatch must be rejected
        val resProcMismatch = DirectBootLegacyClaimStore.transition(
            context = context,
            key = claim.key,
            expectedFrom = LegacyClaimState.CLAIMED_RECEIVER,
            toState = LegacyClaimState.START_REQUESTED,
            expectedNonce = "n1",
            newNonce = "n2",
            processSessionToken = "proc-2-rogue",
            bootCount = 10L
        )
        assertTrue("Process session token mismatch must be rejected", resProcMismatch is LegacyClaimWriteResult.RejectedInvalidTransition)

        // Boot count mismatch must be rejected
        val resBootMismatch = DirectBootLegacyClaimStore.transition(
            context = context,
            key = claim.key,
            expectedFrom = LegacyClaimState.CLAIMED_RECEIVER,
            toState = LegacyClaimState.START_REQUESTED,
            expectedNonce = "n1",
            newNonce = "n2",
            processSessionToken = "proc-1",
            bootCount = 11L
        )
        assertTrue("Boot count mismatch must be rejected", resBootMismatch is LegacyClaimWriteResult.RejectedInvalidTransition)
    }

    @Test
    fun testRetireWithEvidence_rejectsExpiredEvidence() {
        val claim = sampleClaim(state = LegacyClaimState.TERMINAL, terminalOutcome = LegacyTerminalOutcome.CONSUMED_DISMISSED)
        DirectBootLegacyClaimStore.writeInitialClaim(context, claim)

        val expiredEvidence = com.sysadmindoc.alarmclock.directboot.outputauthority.VerifiedRetirementEvidence(
            key = claim.key,
            receiptId = "rec-1",
            occurrenceKey = "occ_${claim.alarmId}_${claim.scheduledAt}",
            payloadHash = "hash1",
            restoreEpoch = 10L,
            consumerOutcome = "CONSUMED_DELIVERED",
            verifiedAt = System.currentTimeMillis() - 60_000L
        )
        val result = DirectBootLegacyClaimStore.retireWithEvidence(context, expiredEvidence, evidenceMaxAgeMs = 10_000L)
        assertTrue("Expired evidence must be rejected", result is LegacyClaimRetirementResult.Rejected)
        assertTrue((result as LegacyClaimRetirementResult.Rejected).reason.contains("expired"))
    }

    // =========================================================================
    // 10. KNO-166 Canonical Witness Unlocked Claim Retirement
    // =========================================================================

    private fun sampleWitness(
        alarmId: Long = 200L,
        scheduledAt: Long = 1_700_000_100_000L,
        generation: Int = 1,
        snoozeTriggers: Set<Long> = emptySet(),
        isTerminalCompleted: Boolean = true,
        isSnoozedSession: Boolean = false,
        isOccurrenceRearmedPending: Boolean = false,
        hasNoOtherActiveSessionForAlarm: Boolean = true,
        expectedClaimNonce: String? = "n-witness-1",
        expectedRestoreEpoch: Long? = 7L,
        expectedClaimGeneration: Int? = 1,
        liveCeAuthorityFence: (() -> Boolean)? = null
    ) = DirectBootLegacyClaimStore.CanonicalUnlockedClaimWitness(
        sessionId = "sess-$alarmId-$scheduledAt",
        admissionKey = "adm-$alarmId-$scheduledAt",
        fireId = "fire-$alarmId-$scheduledAt",
        alarmId = alarmId,
        generation = generation,
        revision = 1,
        canonicalBaseTriggerMs = scheduledAt,
        provenSnoozeRefireTimestamps = snoozeTriggers,
        isTerminalCompleted = isTerminalCompleted,
        isSnoozedSession = isSnoozedSession,
        isOccurrenceRearmedPending = isOccurrenceRearmedPending,
        hasNoOtherActiveSessionForAlarm = hasNoOtherActiveSessionForAlarm,
        expectedClaimNonce = expectedClaimNonce,
        expectedRestoreEpoch = expectedRestoreEpoch,
        expectedClaimGeneration = expectedClaimGeneration,
        liveCeAuthorityFence = liveCeAuthorityFence
    )

    @Test
    fun testCompleteAndRetireRecoveredUnlockedTerminalWithCanonicalWitness_retiresNormalClaim() {
        val scheduledAt = 1_700_000_100_000L
        val reserveRes = DirectBootLegacyClaimStore.reserveUnlockedNormalClaim(
            context = context,
            alarmId = 200L,
            scheduledAt = scheduledAt,
            source = LegacyClaimSource.ALARM_RECEIVER,
            claimNonce = "n-witness-1",
            processSessionToken = "proc-1",
            bootCount = 10L,
            restoreEpoch = 7L,
            expectedGeneration = 1
        )
        assertTrue(reserveRes is UnlockedNormalReserveResult.Reserved)
        val key = OutputOccurrenceKey(200L, scheduledAt, 0)
        DirectBootLegacyClaimStore.transitionUnlockedClaim(
            context = context,
            key = key,
            expectedFrom = LegacyClaimState.START_REQUESTED,
            toState = LegacyClaimState.OUTPUT_OBSERVED,
            expectedNonce = "n-witness-1",
            newNonce = "n-witness-1",
            processSessionToken = "proc-1",
            bootCount = 10L
        )

        val retired = DirectBootLegacyClaimStore.completeAndRetireRecoveredUnlockedTerminalWithCanonicalWitness(
            context = context,
            key = key,
            witness = sampleWitness(
                alarmId = 200L,
                scheduledAt = scheduledAt,
                expectedClaimNonce = "n-witness-1",
                expectedRestoreEpoch = 7L,
                expectedClaimGeneration = 1
            ),
            outcome = LegacyTerminalOutcome.CONSUMED_DISMISSED
        )
        assertTrue(retired)
        val state = DirectBootLegacyClaimStore.inspectUnlockedStorageState(context)
        assertTrue(state is LegacyClaimStorageState.Absent || state is LegacyClaimStorageState.ValidEmpty)
    }

    @Test
    fun testCompleteAndRetireRecoveredUnlockedTerminalWithCanonicalWitness_retiresQuickClaimAndLegacyLedgerAtomically() {
        val scheduledAt = 1_700_000_200_000L
        val commitRes = DirectBootLegacyClaimStore.commitQuickLegacyClaimAndLedgerAtomically(
            context = context,
            alarmId = 201L,
            scheduledAt = scheduledAt,
            source = LegacyClaimSource.ALARM_RECEIVER,
            claimNonce = "n-quick-w1",
            processSessionToken = "proc-1",
            bootCount = 10L,
            restoreEpoch = 7L,
            gateEnabled = false,
            expectedGeneration = 0,
            claimRestoreEpoch = 7L
        )
        assertTrue(commitRes is QuickAtomicCommitResult.Committed)
        val key = OutputOccurrenceKey(201L, scheduledAt, 0)
        DirectBootLegacyClaimStore.transitionUnlockedClaim(
            context = context,
            key = key,
            expectedFrom = LegacyClaimState.START_REQUESTED,
            toState = LegacyClaimState.OUTPUT_OBSERVED,
            expectedNonce = "n-quick-w1",
            newNonce = "n-quick-w1",
            processSessionToken = "proc-1",
            bootCount = 10L
        )

        val retired = DirectBootLegacyClaimStore.completeAndRetireRecoveredUnlockedTerminalWithCanonicalWitness(
            context = context,
            key = key,
            witness = sampleWitness(
                alarmId = 201L,
                scheduledAt = scheduledAt,
                generation = 0,
                expectedClaimNonce = "n-quick-w1",
                expectedRestoreEpoch = 7L,
                expectedClaimGeneration = 0
            ),
            outcome = LegacyTerminalOutcome.CONSUMED_DISMISSED
        )
        assertTrue(retired)
        val claimState = DirectBootLegacyClaimStore.inspectUnlockedStorageState(context)
        assertTrue(claimState is LegacyClaimStorageState.Absent || claimState is LegacyClaimStorageState.ValidEmpty)
        val ledgerState = DirectBootDeliveryLedger.inspectStorageState(context)
        assertTrue(ledgerState is LedgerStorageState.Absent || ledgerState is LedgerStorageState.ValidEmpty)
    }

    @Test
    fun testCompleteAndRetireRecoveredUnlockedTerminalWithCanonicalWitness_rejectsNonTerminalRearmedActiveAndMismatchedTrigger() {
        val scheduledAt = 1_700_000_300_000L
        DirectBootLegacyClaimStore.reserveUnlockedNormalClaim(
            context = context,
            alarmId = 202L,
            scheduledAt = scheduledAt,
            source = LegacyClaimSource.ALARM_RECEIVER,
            claimNonce = "n-w-reject",
            processSessionToken = "proc-1",
            bootCount = 10L,
            restoreEpoch = 7L,
            expectedGeneration = 1
        )
        val key = OutputOccurrenceKey(202L, scheduledAt, 0)

        assertFalse(
            DirectBootLegacyClaimStore.completeAndRetireRecoveredUnlockedTerminalWithCanonicalWitness(
                context = context,
                key = key,
                witness = sampleWitness(
                    alarmId = 202L,
                    scheduledAt = scheduledAt,
                    isTerminalCompleted = false,
                    expectedClaimNonce = "n-w-reject"
                ),
                outcome = LegacyTerminalOutcome.CONSUMED_DISMISSED
            )
        )
        assertFalse(
            DirectBootLegacyClaimStore.completeAndRetireRecoveredUnlockedTerminalWithCanonicalWitness(
                context = context,
                key = key,
                witness = sampleWitness(
                    alarmId = 202L,
                    scheduledAt = scheduledAt,
                    isSnoozedSession = true,
                    isTerminalCompleted = false,
                    expectedClaimNonce = "n-w-reject"
                ),
                outcome = LegacyTerminalOutcome.CONSUMED_DISMISSED
            )
        )
        assertFalse(
            DirectBootLegacyClaimStore.completeAndRetireRecoveredUnlockedTerminalWithCanonicalWitness(
                context = context,
                key = key,
                witness = sampleWitness(
                    alarmId = 202L,
                    scheduledAt = scheduledAt,
                    isOccurrenceRearmedPending = true,
                    expectedClaimNonce = "n-w-reject"
                ),
                outcome = LegacyTerminalOutcome.CONSUMED_DISMISSED
            )
        )
        assertFalse(
            DirectBootLegacyClaimStore.completeAndRetireRecoveredUnlockedTerminalWithCanonicalWitness(
                context = context,
                key = key,
                witness = sampleWitness(
                    alarmId = 202L,
                    scheduledAt = scheduledAt,
                    hasNoOtherActiveSessionForAlarm = false,
                    expectedClaimNonce = "n-w-reject"
                ),
                outcome = LegacyTerminalOutcome.CONSUMED_DISMISSED
            )
        )
        assertFalse(
            DirectBootLegacyClaimStore.completeAndRetireRecoveredUnlockedTerminalWithCanonicalWitness(
                context = context,
                key = key,
                witness = sampleWitness(
                    alarmId = 202L,
                    scheduledAt = scheduledAt + 60_000L,
                    expectedClaimNonce = "n-w-reject"
                ),
                outcome = LegacyTerminalOutcome.CONSUMED_DISMISSED
            )
        )

        val state = DirectBootLegacyClaimStore.inspectUnlockedStorageState(context)
        assertTrue(state is LegacyClaimStorageState.ValidWithRecords && state.records.size == 1)

        // Snoozed session with CONSUMED_SNOOZED is eligible
        assertTrue(
            DirectBootLegacyClaimStore.completeAndRetireRecoveredUnlockedTerminalWithCanonicalWitness(
                context = context,
                key = key,
                witness = sampleWitness(
                    alarmId = 202L,
                    scheduledAt = scheduledAt,
                    isTerminalCompleted = false,
                    isSnoozedSession = true,
                    expectedClaimNonce = "n-w-reject"
                ),
                outcome = LegacyTerminalOutcome.CONSUMED_SNOOZED
            )
        )
    }

    @Test
    fun testCompleteAndRetireRecoveredUnlockedTerminalWithCanonicalWitness_preservesUnknownAndGatedStoreAndBlocksOnV2AndCorrupt() {
        val scheduledAt = 1_700_000_400_000L
        // 1. UNKNOWN unlocked claim must remain untouched
        DirectBootLegacyClaimStore.reserveUnlockedNormalClaim(
            context = context,
            alarmId = 203L,
            scheduledAt = scheduledAt,
            source = LegacyClaimSource.ALARM_RECEIVER,
            claimNonce = "n-unk",
            processSessionToken = "proc-1",
            bootCount = 10L,
            restoreEpoch = 7L,
            expectedGeneration = 1
        )
        val unkKey = OutputOccurrenceKey(203L, scheduledAt, 0)
        DirectBootLegacyClaimStore.transitionUnlockedClaim(
            context = context,
            key = unkKey,
            expectedFrom = LegacyClaimState.START_REQUESTED,
            toState = LegacyClaimState.UNKNOWN,
            expectedNonce = "n-unk",
            newNonce = "n-unk",
            processSessionToken = "proc-1",
            bootCount = 10L
        )
        assertFalse(
            DirectBootLegacyClaimStore.completeAndRetireRecoveredUnlockedTerminalWithCanonicalWitness(
                context = context,
                key = unkKey,
                witness = sampleWitness(alarmId = 203L, scheduledAt = scheduledAt, expectedClaimNonce = "n-unk"),
                outcome = LegacyTerminalOutcome.CONSUMED_DISMISSED
            )
        )

        // 2. Gated KEY_LEGACY_CLAIM_STORE_PAYLOAD must remain isolated
        val gatedWrite = DirectBootLegacyClaimStore.writeInitialClaim(
            context,
            sampleClaim(alarmId = 204L, scheduledAt = scheduledAt, nonce = "n-gated", state = LegacyClaimState.START_REQUESTED)
        )
        assertTrue(gatedWrite is LegacyClaimWriteResult.Committed)
        assertFalse(
            DirectBootLegacyClaimStore.completeAndRetireRecoveredUnlockedTerminalWithCanonicalWitness(
                context = context,
                key = OutputOccurrenceKey(204L, scheduledAt, 0),
                witness = sampleWitness(alarmId = 204L, scheduledAt = scheduledAt, expectedClaimNonce = "n-gated"),
                outcome = LegacyTerminalOutcome.CONSUMED_DISMISSED
            )
        )
        val gatedState = DirectBootLegacyClaimStore.inspectStorageState(context)
        assertTrue(gatedState is LegacyClaimStorageState.ValidWithRecords && gatedState.records.size == 1)

        // 3. V2 DurableOwner presence blocks retirement
        DirectBootLegacyClaimStore.reserveUnlockedNormalClaim(
            context = context,
            alarmId = 205L,
            scheduledAt = scheduledAt,
            source = LegacyClaimSource.ALARM_RECEIVER,
            claimNonce = "n-v2",
            processSessionToken = "proc-1",
            bootCount = 10L,
            restoreEpoch = 7L,
            expectedGeneration = 1
        )
        DirectBootDurableOwnerStore.write(
            context,
            DirectBootDurableOwner(
                state = OwnerState.V2_ACTIVE,
                ownerSeq = 0L,
                activeSession = ActiveOwnerSession(
                    alarmId = 205L,
                    triggerTime = scheduledAt,
                    generation = 1,
                    instanceToken = "v2-tok",
                    restoreEpoch = 7L
                ),
                updatedAtEpochMs = scheduledAt
            )
        )
        assertFalse(
            DirectBootLegacyClaimStore.completeAndRetireRecoveredUnlockedTerminalWithCanonicalWitness(
                context = context,
                key = OutputOccurrenceKey(205L, scheduledAt, 0),
                witness = sampleWitness(alarmId = 205L, scheduledAt = scheduledAt, expectedClaimNonce = "n-v2"),
                outcome = LegacyTerminalOutcome.CONSUMED_DISMISSED
            )
        )

        // 4. Corrupt unlocked store fails closed without clearing raw payload
        DirectBootLegacyClaimStore.prefs(context).edit()
            .putString(DirectBootLegacyClaimStore.KEY_UNLOCKED_LEGACY_CLAIM, "{corrupt")
            .commit()
        assertFalse(
            DirectBootLegacyClaimStore.completeAndRetireRecoveredUnlockedTerminalWithCanonicalWitness(
                context = context,
                key = OutputOccurrenceKey(205L, scheduledAt, 0),
                witness = sampleWitness(alarmId = 205L, scheduledAt = scheduledAt, expectedClaimNonce = "n-v2"),
                outcome = LegacyTerminalOutcome.CONSUMED_DISMISSED
            )
        )
        assertEquals(
            "{corrupt",
            DirectBootLegacyClaimStore.prefs(context).getString(DirectBootLegacyClaimStore.KEY_UNLOCKED_LEGACY_CLAIM, null)
        )
    }

    @Test
    fun testOptionC_rejectsMissingOrMismatchedBindingAndLiveFenceAndBeforeLockSwap() {
        val scheduledAt = 1_700_000_500_000L
        val key = OutputOccurrenceKey(206L, scheduledAt, 0)
        DirectBootLegacyClaimStore.reserveUnlockedNormalClaim(
            context = context,
            alarmId = 206L,
            scheduledAt = scheduledAt,
            source = LegacyClaimSource.ALARM_RECEIVER,
            claimNonce = "n-optc-1",
            processSessionToken = "proc-1",
            bootCount = 10L,
            restoreEpoch = 7L,
            expectedGeneration = 1
        )

        // Reject missing/blank nonce, missing/mismatched epoch, missing/mismatched generation, false liveFence
        assertFalse(
            DirectBootLegacyClaimStore.completeAndRetireRecoveredUnlockedTerminalWithCanonicalWitness(
                context, key, sampleWitness(206L, scheduledAt, expectedClaimNonce = null), LegacyTerminalOutcome.CONSUMED_DISMISSED
            )
        )
        assertFalse(
            DirectBootLegacyClaimStore.completeAndRetireRecoveredUnlockedTerminalWithCanonicalWitness(
                context, key, sampleWitness(206L, scheduledAt, expectedClaimNonce = "n-wrong"), LegacyTerminalOutcome.CONSUMED_DISMISSED
            )
        )
        assertFalse(
            DirectBootLegacyClaimStore.completeAndRetireRecoveredUnlockedTerminalWithCanonicalWitness(
                context, key, sampleWitness(206L, scheduledAt, expectedClaimNonce = "n-optc-1", expectedRestoreEpoch = 8L), LegacyTerminalOutcome.CONSUMED_DISMISSED
            )
        )
        assertFalse(
            DirectBootLegacyClaimStore.completeAndRetireRecoveredUnlockedTerminalWithCanonicalWitness(
                context, key, sampleWitness(206L, scheduledAt, expectedClaimNonce = "n-optc-1", expectedRestoreEpoch = null), LegacyTerminalOutcome.CONSUMED_DISMISSED
            )
        )
        assertFalse(
            DirectBootLegacyClaimStore.completeAndRetireRecoveredUnlockedTerminalWithCanonicalWitness(
                context, key, sampleWitness(206L, scheduledAt, expectedClaimNonce = "n-optc-1", expectedClaimGeneration = 2), LegacyTerminalOutcome.CONSUMED_DISMISSED
            )
        )
        assertFalse(
            DirectBootLegacyClaimStore.completeAndRetireRecoveredUnlockedTerminalWithCanonicalWitness(
                context,
                key,
                sampleWitness(206L, scheduledAt, expectedClaimNonce = "n-optc-1", liveCeAuthorityFence = { false }),
                LegacyTerminalOutcome.CONSUMED_DISMISSED
            )
        )

        // Pre-Option-C claim without restoreEpoch / expectedGeneration also rejected fail-closed
        val legacyKey = OutputOccurrenceKey(207L, scheduledAt, 0)
        DirectBootLegacyClaimStore.reserveUnlockedNormalClaim(
            context = context,
            alarmId = 207L,
            scheduledAt = scheduledAt,
            source = LegacyClaimSource.ALARM_RECEIVER,
            claimNonce = "n-legacy-nobinding",
            processSessionToken = "proc-1",
            bootCount = 10L
        )
        assertFalse(
            DirectBootLegacyClaimStore.completeAndRetireRecoveredUnlockedTerminalWithCanonicalWitness(
                context,
                legacyKey,
                sampleWitness(207L, scheduledAt, expectedClaimNonce = "n-legacy-nobinding", expectedRestoreEpoch = 7L, expectedClaimGeneration = 1),
                LegacyTerminalOutcome.CONSUMED_DISMISSED
            )
        )

        // Race hook swaps DE claim to n-optc-2 after witness assembly before storageLock -> rejected, n-optc-2 preserved
        try {
            DirectBootLegacyClaimStore.testBeforeRecoveredRetirementLockHook = {
                DirectBootLegacyClaimStore.prefs(context).edit()
                    .putString(
                        DirectBootLegacyClaimStore.KEY_UNLOCKED_LEGACY_CLAIM,
                        DirectBootLegacyClaimStore.serializeRecordsToJson(
                            listOf(
                                sampleClaim(206L, scheduledAt, nonce = "n-optc-2", state = LegacyClaimState.START_REQUESTED)
                                    .copy(restoreEpoch = 7L, expectedGeneration = 1)
                            )
                        )
                    )
                    .commit()
            }
            assertFalse(
                DirectBootLegacyClaimStore.completeAndRetireRecoveredUnlockedTerminalWithCanonicalWitness(
                    context,
                    key,
                    sampleWitness(206L, scheduledAt, expectedClaimNonce = "n-optc-1", liveCeAuthorityFence = { true }),
                    LegacyTerminalOutcome.CONSUMED_DISMISSED
                )
            )
        } finally {
            DirectBootLegacyClaimStore.resetSeamsForTesting()
        }
        val postRace = (DirectBootLegacyClaimStore.inspectUnlockedStorageState(context) as LegacyClaimStorageState.ValidWithRecords)
            .records.firstOrNull { it.key == key }
        assertEquals("n-optc-2", postRace?.claimNonce)
    }

    @Test
    fun testOptionC_quickLedgerExactRestoreEpochIsolation_andValidationBounds() {
        val scheduledAt = 1_700_000_600_000L
        val invalidEpochRes = DirectBootLegacyClaimStore.reserveUnlockedNormalClaim(
            context = context,
            alarmId = 208L,
            scheduledAt = scheduledAt,
            source = LegacyClaimSource.ALARM_RECEIVER,
            claimNonce = "n-inv-epoch",
            processSessionToken = "proc-1",
            bootCount = 10L,
            restoreEpoch = 0L,
            expectedGeneration = 1
        )
        assertTrue(invalidEpochRes is UnlockedNormalReserveResult.Rejected)
        val invalidGenRes = DirectBootLegacyClaimStore.reserveUnlockedNormalClaim(
            context = context,
            alarmId = 208L,
            scheduledAt = scheduledAt,
            source = LegacyClaimSource.ALARM_RECEIVER,
            claimNonce = "n-inv-gen",
            processSessionToken = "proc-1",
            bootCount = 10L,
            restoreEpoch = 7L,
            expectedGeneration = -1
        )
        assertTrue(invalidGenRes is UnlockedNormalReserveResult.Rejected)

        // Seed stale Quick ledger record from epoch 6L, then commit active Quick claim & ledger in epoch 7L
        val staleLedgerWrite = DirectBootDeliveryLedger.appendRecord(
            context = context,
            record = DirectBootDeliveryRecord.createQuick(
                alarmId = 209L,
                triggerTime = scheduledAt,
                deliveredAt = scheduledAt - 60_000L,
                provenance = DirectBootDeliveryRecord.PROVENANCE_LEGACY_DELIVERY,
                restoreEpoch = 6L
            )
        )
        assertTrue(staleLedgerWrite is com.sysadmindoc.alarmclock.directboot.DeliveryAppendResult.Appended)

        val commitRes = DirectBootLegacyClaimStore.commitQuickLegacyClaimAndLedgerAtomically(
            context = context,
            alarmId = 209L,
            scheduledAt = scheduledAt,
            source = LegacyClaimSource.ALARM_RECEIVER,
            claimNonce = "n-quick-ep7",
            processSessionToken = "proc-1",
            bootCount = 10L,
            restoreEpoch = 7L,
            gateEnabled = false,
            expectedGeneration = 0,
            claimRestoreEpoch = 7L
        )
        assertTrue(commitRes is QuickAtomicCommitResult.Committed)
        val key = OutputOccurrenceKey(209L, scheduledAt, 0)
        assertTrue(
            DirectBootLegacyClaimStore.completeAndRetireRecoveredUnlockedTerminalWithCanonicalWitness(
                context = context,
                key = key,
                witness = sampleWitness(
                    alarmId = 209L,
                    scheduledAt = scheduledAt,
                    generation = 0,
                    expectedClaimNonce = "n-quick-ep7",
                    expectedRestoreEpoch = 7L,
                    expectedClaimGeneration = 0
                ),
                outcome = LegacyTerminalOutcome.CONSUMED_DISMISSED
            )
        )
        val remainingLedger = (DirectBootDeliveryLedger.inspectStorageState(context) as LedgerStorageState.ValidWithRecords).records
        assertEquals(listOf(6L), remainingLedger.map { it.restoreEpoch })
    }
}

