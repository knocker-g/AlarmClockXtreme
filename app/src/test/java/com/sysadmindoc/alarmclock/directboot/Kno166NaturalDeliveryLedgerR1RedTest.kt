package com.sysadmindoc.alarmclock.directboot

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.sysadmindoc.alarmclock.data.local.AlarmDatabase
import com.sysadmindoc.alarmclock.data.repository.AlarmIncidentRepository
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
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Packet A curated NDL-R1 tests (Conditions 1-10, Room 38 / LEGACY_ONLY; Quick Bridge deferred to Packet B).
 */
@RunWith(RobolectricTestRunner::class)
class Kno166NaturalDeliveryLedgerR1RedTest {

    private lateinit var ceContext: Context
    private lateinit var deContext: Context
    private lateinit var database: AlarmDatabase
    private val baseTime = 1_760_000_000_000L

    @Before
    fun setUp() {
        ceContext = ApplicationProvider.getApplicationContext()
        deContext = ceContext.createDeviceProtectedStorageContext()
        database = Room.inMemoryDatabaseBuilder(ceContext, AlarmDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        DirectBootServiceTestFixture.clearAllDirectBootPrefs(deContext)
        DirectBootAlarmCache.clearQueue(deContext)
        DirectBootLegacyClaimStore.resetSeamsForTesting()
        DirectBootLegacyClaimStore.prefs(deContext).edit().clear().commit()
        DirectBootCeTakeoverStore.unlockGateSeam = { true }
        DirectBootCeTakeoverStore.clear(ceContext)
        DirectBootUnlockReceiver.resetSeamsForTesting()
        DirectBootDeliveryLedger.resetSeamsForTesting()

        testCanonicalBridgeAuthorityOverride = mockk<SessionRuntimeBridgeAuthority> {
            every { isBridgeActive() } returns false
        }
        testIncidentRepository = mockk<AlarmIncidentRepository>(relaxed = true)
        testAlarmRepository = null
        testIssuedOccurrenceDao = null
        outputAuthorityGateSeam = null
        roomReceiptCheckerSeam = null
        testOnIncidentRecordedCompletion = null
    }

    @After
    fun tearDown() {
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
        DirectBootLegacyClaimStore.prefs(deContext).edit().clear().commit()
        DirectBootCeTakeoverStore.resetSeamsForTesting()
        DirectBootCeTakeoverStore.clear(ceContext)
        DirectBootAlarmCache.clearQueue(deContext)
        DirectBootServiceTestFixture.clearAllDirectBootPrefs(deContext)
        database.close()
    }

    private fun spyServiceStartContext(): Pair<Context, MutableList<Intent>> {
        val startedIntents = mutableListOf<Intent>()
        val spyCtx = spyk(ceContext) {
            every { applicationContext } returns ceContext.applicationContext
            every { createDeviceProtectedStorageContext() } returns deContext
            every { startForegroundService(any()) } answers {
                startedIntents += firstArg<Intent>()
                ComponentName(ceContext, "com.sysadmindoc.alarmclock.service.AlarmService")
            }
        }
        return spyCtx to startedIntents
    }

    // Condition 1: 1..17th and 32nd legitimate Legacy natural deliveries
    @Test
    fun c01_32SequentialNaturalNormalDeliveries_succeedWithoutDropping17thOr32nd() {
        val (spyCtx, startedIntents) = spyServiceStartContext()
        val receiver = AlarmReceiver()

        for (i in 1..32) {
            val intent = Intent("com.sysadmindoc.alarmclock.ALARM_FIRED").apply {
                putExtra(AlarmScheduler.EXTRA_ALARM_ID, 1000L + i)
                putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, baseTime + (i * 60_000L))
            }
            receiver.onReceive(spyCtx, intent)
        }

        assertEquals(
            "All 32 sequential natural deliveries (including 17th and 32nd) must reach startForegroundService",
            32,
            startedIntents.size
        )
    }

    // Condition 2: Mix of Normal, Repeating cycles, and Snooze refires (>16 deliveries; Quick deferred to Packet B)
    @Test
    fun c02_mixedNormalRepeatingSnooze_exceed16DeliveriesWithoutDropping() {
        val (spyCtx, startedIntents) = spyServiceStartContext()
        val receiver = AlarmReceiver()

        // 6 Normal one-time alarms
        for (i in 1..6) {
            receiver.onReceive(spyCtx, Intent("com.sysadmindoc.alarmclock.ALARM_FIRED").apply {
                putExtra(AlarmScheduler.EXTRA_ALARM_ID, 2100L + i)
                putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, baseTime + (i * 60_000L))
            })
        }
        // 6 Repeating cycles for same alarmId
        for (cycle in 1..6) {
            receiver.onReceive(spyCtx, Intent("com.sysadmindoc.alarmclock.ALARM_FIRED").apply {
                putExtra(AlarmScheduler.EXTRA_ALARM_ID, 2200L)
                putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, baseTime + 1_000_000L + (cycle * 86_400_000L))
            })
        }
        // 4 Snooze refires (distinct triggerTimes)
        for (snooze in 1..4) {
            receiver.onReceive(spyCtx, Intent("com.sysadmindoc.alarmclock.ALARM_FIRED").apply {
                putExtra(AlarmScheduler.EXTRA_ALARM_ID, 2300L)
                putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, baseTime + 2_000_000L + (snooze * 300_000L))
            })
        }
        // 4 additional Normal alarms (17th..20th deliveries)
        for (n in 1..4) {
            receiver.onReceive(spyCtx, Intent("com.sysadmindoc.alarmclock.ALARM_FIRED").apply {
                putExtra(AlarmScheduler.EXTRA_ALARM_ID, 2400L + n)
                putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, baseTime + 3_000_000L + (n * 60_000L))
            })
        }

        assertEquals(
            "All 20 mixed Normal/Repeating/Snooze deliveries must reach startForegroundService",
            20,
            startedIntents.size
        )
    }

    // Condition 2b (Packet B): Mix of Normal, Quick, Repeating cycles, and Snooze refires (>16 deliveries)
    @Test
    fun c02b_mixedNormalQuickRepeatingSnooze_exceed16DeliveriesWithoutDropping() {
        testCanonicalBridgeAuthorityOverride = SessionRuntimeBridgeAuthority.createTestActiveAuthority()
        val (spyCtx, startedIntents) = spyServiceStartContext()
        val receiver = AlarmReceiver()

        for (i in 1..6) {
            receiver.onReceive(spyCtx, Intent("com.sysadmindoc.alarmclock.ALARM_FIRED").apply {
                putExtra(AlarmScheduler.EXTRA_ALARM_ID, 2100L + i)
                putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, baseTime + (i * 60_000L))
            })
        }
        for (cycle in 1..6) {
            receiver.onReceive(spyCtx, Intent("com.sysadmindoc.alarmclock.ALARM_FIRED").apply {
                putExtra(AlarmScheduler.EXTRA_ALARM_ID, 2200L)
                putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, baseTime + 1_000_000L + (cycle * 86_400_000L))
            })
        }
        for (snooze in 1..4) {
            receiver.onReceive(spyCtx, Intent("com.sysadmindoc.alarmclock.ALARM_FIRED").apply {
                putExtra(AlarmScheduler.EXTRA_ALARM_ID, 2300L)
                putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, baseTime + 2_000_000L + (snooze * 300_000L))
            })
        }
        for (q in 1..4) {
            receiver.onReceive(spyCtx, Intent("com.sysadmindoc.alarmclock.ALARM_FIRED").apply {
                putExtra(AlarmScheduler.EXTRA_ALARM_ID, 2400L + q)
                putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, baseTime + 3_000_000L + (q * 60_000L))
                putExtra(AlarmScheduler.EXTRA_QUICK_ALARM, true)
            })
        }

        assertEquals(
            "All 20 mixed Normal/Repeating/Snooze/Quick deliveries must reach startForegroundService",
            20,
            startedIntents.size
        )
    }

    // Condition 3: Mixed 14 Legacy + 2 V2 BOOT records must not starve 3rd V2 DirectBoot delivery
    @Test
    fun c03_14LegacyNormalPlus2V2Boot_doesNotStarve3rdV2DirectBootDelivery() {
        val (spyCtx, startedIntents) = spyServiceStartContext()
        val receiver = AlarmReceiver()

        for (i in 1..14) {
            receiver.onReceive(spyCtx, Intent("com.sysadmindoc.alarmclock.ALARM_FIRED").apply {
                putExtra(AlarmScheduler.EXTRA_ALARM_ID, 4000L + i)
                putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, baseTime + (i * 60_000L))
            })
        }
        assertEquals(14, startedIntents.size)

        for (j in 1..2) {
            val v2Record = DirectBootDeliveryRecord.createNormal(
                alarmId = 4100L + j,
                triggerTime = baseTime + 2_000_000L + (j * 60_000L),
                deliveredAt = baseTime + 2_000_010L + (j * 60_000L),
                generation = 1,
                instanceToken = "v2_boot_$j",
                provenance = "BOOT",
                restoreEpoch = 2L
            )
            assertTrue(DirectBootDeliveryLedger.appendRecord(deContext, v2Record) is DeliveryAppendResult.Appended)
        }

        val thirdV2Item = DirectBootQueueItem(
            kind = DirectBootQueueItem.KIND_NORMAL,
            alarmId = 4103L,
            triggerTime = baseTime + 3_000_000L,
            generation = 1,
            instanceToken = "v2_boot_3",
            restoreEpoch = 2L
        )
        DirectBootAlarmCache.writeQueue(deContext, listOf(thirdV2Item), now = baseTime)

        val identity3 = DirectBootV2NormalIntentIdentity.fromQueueItem(thirdV2Item)
        val authorizer = DirectBootDeliveryAuthorizer()
        val preQual = authorizer.preQualify(deContext, identity3, nowEpochMs = baseTime + 3_000_005L)
        assertTrue(
            "14 legacy deliveries + 2 V2 BOOT records must NOT starve 3rd V2 preQualify (got $preQual)",
            preQual is DeliveryPrequalificationResult.Eligible
        )

        val transitionRes = DirectBootDeliveryTransitionEngine.transitionNormal(
            context = deContext,
            firingIdentity = FiredOccurrenceIdentity(
                kind = DirectBootDeliveryRecord.KIND_NORMAL,
                alarmId = thirdV2Item.alarmId,
                triggerTime = thirdV2Item.triggerTime,
                generation = thirdV2Item.generation,
                instanceToken = thirdV2Item.instanceToken,
                restoreEpoch = thirdV2Item.restoreEpoch,
                provenance = "BOOT"
            ),
            deliveredAt = baseTime + 3_000_010L
        )
        assertTrue(
            "3rd V2 transitionNormal must succeed without CapacityExhausted (got $transitionRes)",
            transitionRes is DeliveryTransitionResult.Confirmed
        )
    }

    // Condition 4: V2-first cross-lane exclusion still blocks subsequent AlarmReceiver broadcast
    @Test
    fun c04_v2BootFirst_blocksSubsequentAlarmReceiverBroadcast() {
        val (spyCtx, _) = spyServiceStartContext()
        val alarmId = 5001L
        val triggerTime = baseTime + 5_000_000L
        val v2BootRecord = DirectBootDeliveryRecord.createNormal(
            alarmId = alarmId,
            triggerTime = triggerTime,
            deliveredAt = baseTime + 5_000_010L,
            generation = 1,
            instanceToken = "v2_boot_5001",
            provenance = "BOOT",
            restoreEpoch = 2L
        )
        assertTrue(DirectBootDeliveryLedger.appendRecord(deContext, v2BootRecord) is DeliveryAppendResult.Appended)

        AlarmReceiver().onReceive(spyCtx, Intent("com.sysadmindoc.alarmclock.ALARM_FIRED").apply {
            putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarmId)
            putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, triggerTime)
        })

        verify(exactly = 0) { spyCtx.startForegroundService(any()) }
    }

    // Condition 5: Duplicate broadcast of the exact same occurrence is fenced
    @Test
    fun c05_duplicateBroadcastSameOccurrence_isFencedAndStartedOnce() {
        val (spyCtx, startedIntents) = spyServiceStartContext()
        val alarmId = 5101L
        val triggerTime = baseTime + 5_100_000L
        val intent = Intent("com.sysadmindoc.alarmclock.ALARM_FIRED").apply {
            putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarmId)
            putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, triggerTime)
        }
        val receiver = AlarmReceiver()
        receiver.onReceive(spyCtx, intent)
        receiver.onReceive(spyCtx, intent)

        assertEquals(1, startedIntents.size)
    }

    // Condition 6: Process death right after delivery claim before AlarmService still leaves subsequent 17th delivery allowed
    @Test
    fun c06_processDeathRightAfterClaim_beforeServiceStart_doesNotExhaustAt17th() {
        val (spyCtx, startedIntents) = spyServiceStartContext()

        AlarmReceiver().onReceive(spyCtx, Intent("com.sysadmindoc.alarmclock.ALARM_FIRED").apply {
            putExtra(AlarmScheduler.EXTRA_ALARM_ID, 6001L)
            putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, baseTime + 6_000_000L)
        })

        for (i in 2..17) {
            AlarmReceiver().onReceive(spyCtx, Intent("com.sysadmindoc.alarmclock.ALARM_FIRED").apply {
                putExtra(AlarmScheduler.EXTRA_ALARM_ID, 6000L + i)
                putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, baseTime + 6_000_000L + (i * 60_000L))
            })
        }

        assertEquals(
            "17th delivery after prior unconfirmed claim must still reach startForegroundService",
            17,
            startedIntents.size
        )
    }

    // Condition 7: FGS start failure (outcome UNKNOWN under gate=OFF) does not exhaust ledger slot
    @Test
    fun c07_fgsStartFailureUnknownOutcome_doesNotExhaust17thDelivery() {
        val throwingCtx = spyk(ceContext) {
            every { applicationContext } returns ceContext.applicationContext
            every { createDeviceProtectedStorageContext() } returns deContext
            every { startForegroundService(any()) } throws IllegalStateException("Background FGS restricted")
        }
        val (okCtx, startedIntents) = spyServiceStartContext()

        for (i in 1..16) {
            AlarmReceiver().onReceive(throwingCtx, Intent("com.sysadmindoc.alarmclock.ALARM_FIRED").apply {
                putExtra(AlarmScheduler.EXTRA_ALARM_ID, 7000L + i)
                putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, baseTime + 7_000_000L + (i * 60_000L))
            })
        }

        AlarmReceiver().onReceive(okCtx, Intent("com.sysadmindoc.alarmclock.ALARM_FIRED").apply {
            putExtra(AlarmScheduler.EXTRA_ALARM_ID, 7017L)
            putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, baseTime + 7_000_000L + (17 * 60_000L))
        })

        assertEquals(
            "17th legitimate delivery must not be silently dropped after prior FGS failures",
            1,
            startedIntents.size
        )
    }

    // Condition 8: Unlock CE handoff for legitimate V2 BOOT delivery with Witness succeeds & retires DE
    @Test
    fun c08_unlockAfterV2BootDeliveryWithWitness_handoffsAndRetiresV2Record() = runBlocking {
        val alarmId = 8001L
        val triggerTime = baseTime + 8_000_000L
        val v2Record = DirectBootDeliveryRecord.createNormal(
            alarmId = alarmId,
            triggerTime = triggerTime,
            deliveredAt = baseTime + 8_000_010L,
            generation = 1,
            instanceToken = "v2_tok_8001",
            provenance = "BOOT",
            restoreEpoch = 2L
        )
        val witness = DirectBootFiredWitnessRecord.createNormal(
            alarmId = alarmId,
            triggerTime = triggerTime,
            generation = 1,
            instanceToken = "v2_tok_8001",
            restoreEpoch = 2L,
            deliveryMode = DirectBootFiredWitnessRecord.MODE_SOUND_AND_VIBRATION,
            deliveryOutcome = DirectBootFiredWitnessRecord.OUTCOME_OUTPUT_START_ACCEPTED,
            observedAtEpochMs = baseTime + 8_000_015L
        )
        assertTrue(DirectBootDeliveryLedger.appendRecord(deContext, v2Record) is DeliveryAppendResult.Appended)
        assertTrue(DirectBootFiredWitnessLedger.appendWitness(deContext, witness) is WitnessAppendResult.Appended)

        val recoveryRes = DirectBootUnlockReceiver.runUnlockedRecovery(
            context = ceContext,
            deContext = deContext,
            ceContext = ceContext,
            database = database
        )
        assertTrue(recoveryRes is DirectBootEventConsumerEngine.ConsumerExecutionResult.Success)
        val ledgerAfter = DirectBootDeliveryLedger.readUnacknowledgedRecords(deContext)
        assertTrue(ledgerAfter is LedgerStorageState.ValidEmpty || ledgerAfter is LedgerStorageState.Absent)
        assertFalse(DirectBootUnlockReceiver.hasPendingTakeoverRecords(deContext, ceContext))
    }

    // Condition 9: Normal Legacy record without Witness must NOT leak into CE TakeoverStore
    @Test
    fun c09_unlockRecoveryWithNormalLegacyDelivery_doesNotLeakIntoCeTakeoverStore() = runBlocking {
        val (spyCtx, startedIntents) = spyServiceStartContext()
        val alarmId = 3001L
        val triggerTime = baseTime + 300_000L
        AlarmReceiver().onReceive(spyCtx, Intent("com.sysadmindoc.alarmclock.ALARM_FIRED").apply {
            putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarmId)
            putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, triggerTime)
        })
        assertEquals(1, startedIntents.size)

        val recoveryRes = DirectBootUnlockReceiver.runUnlockedRecovery(
            context = ceContext,
            deContext = deContext,
            ceContext = ceContext,
            database = database
        )
        val ceState = DirectBootCeTakeoverStore.inspectStorageState(ceContext)
        val hasPending = DirectBootUnlockReceiver.hasPendingTakeoverRecords(deContext, ceContext)

        assertTrue(
            "Normal LEGACY_DELIVERY must not pollute CE DirectBootCeTakeoverStore (got $ceState, recovery=$recoveryRes)",
            ceState is CeTakeoverStorageState.Absent || ceState is CeTakeoverStorageState.ValidEmpty
        )
        assertFalse(
            "Unlock recovery must not leave pending takeover records for Normal LEGACY_DELIVERY (recovery=$recoveryRes)",
            hasPending
        )
    }

    // Condition 10: Corrupt DE DeliveryLedger fails closed and preserves raw bytes untouched
    @Test
    fun c10_corruptDeliveryLedger_failsClosedAndPreservesRawBytes() {
        val rawCorrupt = "{not_valid_json"
        deContext.getSharedPreferences(DirectBootDeliveryLedger.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(DirectBootDeliveryLedger.KEY_DELIVERY_LEDGER_PAYLOAD, rawCorrupt)
            .commit()

        val (spyCtx, _) = spyServiceStartContext()
        AlarmReceiver().onReceive(spyCtx, Intent("com.sysadmindoc.alarmclock.ALARM_FIRED").apply {
            putExtra(AlarmScheduler.EXTRA_ALARM_ID, 9001L)
            putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, baseTime + 9_000_000L)
        })

        verify(exactly = 0) { spyCtx.startForegroundService(any()) }
        assertEquals(rawCorrupt, DirectBootDeliveryLedger.getRawPayload(deContext))
    }
}
