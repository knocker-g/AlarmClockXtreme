package com.sysadmindoc.alarmclock.directboot

import android.Manifest
import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.sysadmindoc.alarmclock.data.local.AlarmDatabase
import com.sysadmindoc.alarmclock.data.local.entity.AlarmEvent
import com.sysadmindoc.alarmclock.data.local.entity.ScheduleAuthorityMeta
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.data.model.AlarmKind
import com.sysadmindoc.alarmclock.data.preferences.AppSettings
import com.sysadmindoc.alarmclock.data.preferences.PreferencesManager
import com.sysadmindoc.alarmclock.data.repository.AlarmIncidentRepository
import com.sysadmindoc.alarmclock.data.repository.AlarmRepository
import com.sysadmindoc.alarmclock.data.repository.AlarmSessionRepository
import com.sysadmindoc.alarmclock.directboot.outputauthority.SharedOutputAuthorityGate
import com.sysadmindoc.alarmclock.domain.AlarmScheduler
import com.sysadmindoc.alarmclock.domain.QuickAlarmScheduler
import com.sysadmindoc.alarmclock.domain.session.AlarmSessionInactiveAdapter
import com.sysadmindoc.alarmclock.domain.session.AlarmSessionRuntimeBridge
import com.sysadmindoc.alarmclock.domain.session.AlarmSessionTransitionEngine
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class Kno166NaturalDeliveryLedgerR2BCTest {

    private lateinit var ceContext: Context
    private lateinit var deContext: Context
    private lateinit var database: AlarmDatabase
    private lateinit var gate: SharedOutputAuthorityGate
    private lateinit var activeAuthority: SessionRuntimeBridgeAuthority
    private lateinit var alarmRepo: AlarmRepository
    private lateinit var sessionRepo: AlarmSessionRepository
    private lateinit var bridge: AlarmSessionRuntimeBridge
    private lateinit var quickScheduler: QuickAlarmScheduler
    private val baseTime = 1_765_000_000_000L
    private val bootCount = 12L

    private class RecordingEditor(
        private val delegate: SharedPreferences.Editor,
        private val commitCount: AtomicInteger,
        private val recordedPutKeys: MutableList<String>
    ) : SharedPreferences.Editor by delegate {
        override fun putString(key: String?, value: String?): SharedPreferences.Editor {
            if (key != null) recordedPutKeys += key
            delegate.putString(key, value)
            return this
        }

        override fun commit(): Boolean {
            commitCount.incrementAndGet()
            return delegate.commit()
        }
    }

    private class RecordingSharedPreferences(
        private val delegate: SharedPreferences,
        private val commitCount: AtomicInteger,
        private val recordedPutKeys: MutableList<String>
    ) : SharedPreferences by delegate {
        override fun edit(): SharedPreferences.Editor =
            RecordingEditor(delegate.edit(), commitCount, recordedPutKeys)
    }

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
        activeAuthority = SessionRuntimeBridgeAuthority.createTestActiveAuthority()
        testCanonicalBridgeAuthorityOverride = activeAuthority
        testIncidentRepository = mockk<AlarmIncidentRepository>(relaxed = true)

        alarmRepo = AlarmRepository(database, database.alarmDao(), database.alarmGroupDao())
        sessionRepo = AlarmSessionRepository(database.alarmSessionDao())
        bridge = AlarmSessionRuntimeBridge(
            authority = activeAuthority,
            repository = sessionRepo,
            transitionEngine = AlarmSessionTransitionEngine(sessionRepo),
            inactiveAdapter = AlarmSessionInactiveAdapter,
            database = database
        )
        quickScheduler = object : QuickAlarmScheduler(ceContext, alarmRepo) {
            override fun currentBootCount(): Long = bootCount
        }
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

    private fun dePrefs(): SharedPreferences =
        deContext.getSharedPreferences(DirectBootLegacyClaimStore.PREFS_NAME, Context.MODE_PRIVATE)

    private fun captureServiceStartContext(
        deCtxOverride: Context = deContext
    ): Pair<Context, MutableList<Intent>> {
        val startedIntents = mutableListOf<Intent>()
        val wrapper = object : ContextWrapper(ceContext) {
            override fun getApplicationContext(): Context = ceContext.applicationContext
            override fun createDeviceProtectedStorageContext(): Context = deCtxOverride
            override fun startForegroundService(service: Intent?): ComponentName? {
                if (service != null) startedIntents += service
                return ComponentName(ceContext, AlarmService::class.java)
            }
        }
        return wrapper to startedIntents
    }

    private fun createAlarmService(
        autoSilenceMinutes: Int = 0
    ): AlarmService {
        val prefs = mockk<PreferencesManager>(relaxed = true).apply {
            every { isSettingsLoaded } returns true
            val settings = AppSettings(autoSilenceMinutes = autoSilenceMinutes, repeatMissedAlarms = false)
            every { getCachedSettings() } returns settings
            coEvery { getCurrentSettings() } returns settings
            every { enqueueActiveAlarmUpdate(any(), any(), any()) } answers {
                thirdArg<CompletableDeferred<PreferencesManager.ActiveAlarmUpdateResult>?>()
                    ?.complete(PreferencesManager.ActiveAlarmUpdateResult.COMMITTED)
                true
            }
        }
        val scheduler = mockk<AlarmScheduler>(relaxed = true)
        return Robolectric.buildService(AlarmService::class.java).get().apply {
            repository = alarmRepo
            alarmScheduler = scheduler
            quickAlarmScheduler = this@Kno166NaturalDeliveryLedgerR2BCTest.quickScheduler
            eventRepository = com.sysadmindoc.alarmclock.data.repository.AlarmEventRepository(database.alarmEventDao())
            alarmIncidentRepository = AlarmIncidentRepository(database.alarmIncidentEventDao(), ceContext)
            preferencesManager = prefs
            webhookService = mockk(relaxed = true)
            wearNextAlarmBridge = mockk(relaxed = true)
            dismissActionExecutor = mockk(relaxed = true)
            weatherRepository = mockk(relaxed = true)
            calendarRepository = mockk(relaxed = true)
            outputAuthorityGate = gate
            roomReceiptCheckerSeam = { _, _ -> false }
            testCanonicalBridgeProvider = { bridge }
            testClockAndBootProvider = { Triple(baseTime + 1_000L, 50_000L, bootCount) }
        }
    }

    private fun insertQuickAlarm(alarmId: Long, scheduledAt: Long) = runBlocking {
        database.alarmDao().insert(
            Alarm(
                id = alarmId,
                hour = 7,
                minute = 15,
                label = "Quick $alarmId",
                isEnabled = true,
                kind = AlarmKind.QUICK.name,
                nextTriggerTime = scheduledAt,
                ringtoneUri = "silent",
                vibrationEnabled = false,
                volume = 80
            )
        )
    }

    private fun startAndAwaitService(service: AlarmService, intent: Intent, startId: Int = 1) = runBlocking {
        val latch = CompletableDeferred<Unit>()
        service.testStartAlarmCompletionLatch = latch
        service.onStartCommand(intent, 0, startId)
        withTimeout(5_000L) {
            while (!latch.isCompleted) {
                ShadowLooper.idleMainLooper()
                delay(10L)
            }
        }
        ShadowLooper.idleMainLooper()
    }

    private fun dismissAndAwaitService(service: AlarmService, startIntent: Intent, startId: Int = 2) = runBlocking {
        val latch = CompletableDeferred<Unit>()
        service.testOnDismissActionCompletionLatch = latch
        service.testOnStopSelfCalled = { latch.complete(Unit) }
        val alarmId = startIntent.getLongExtra(AlarmScheduler.EXTRA_ALARM_ID, -1L)
        val scheduledAt = startIntent.getLongExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, 0L)
        val fireId = startIntent.getStringExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID)
            ?: com.sysadmindoc.alarmclock.data.local.entity.AlarmIncidentEvent.fireIdFor(alarmId, scheduledAt)
        service.onStartCommand(Intent(ceContext, AlarmService::class.java).apply {
            action = AlarmService.ACTION_DISMISS
            putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarmId)
            putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, scheduledAt)
            putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, fireId)
        }, 0, startId)
        withTimeout(5_000L) {
            while (!latch.isCompleted) {
                ShadowLooper.idleMainLooper()
                delay(10L)
            }
        }
        ShadowLooper.idleMainLooper()
    }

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
        // Seed bare PROVENANCE_LEGACY_DELIVERY records in DE and CE with NO LegacyClaimRecord and NO Room AlarmEvent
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

        // Occurrence 1 has TERMINAL claim proof; Occurrence 2 of SAME alarmId is UNKNOWN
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
        // Positive Room AlarmEvent terminal proof (claim already retired)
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

        // Pending V2 BOOT occurrence (7502) -> must cleanly take over into CE and commit Room 38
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

    // =========================================================================
    // Task 3: Quick-only continuous deliveries, single-commit retirement,
    //         16 unresolved fail-closed, duplicate Quick, Quick + V2 coexistence
    // =========================================================================

    @Test
    fun t3_01_quickOnly17SequentialDeliveries_unlockedCleanDismiss_noCapacityExhaustion() {
        gate.isEnabled = false
        val (ctx, startedIntents) = captureServiceStartContext()

        for (i in 1..17) {
            val alarmId = 9000L + i
            val trig = baseTime + i * 60_000L
            insertQuickAlarm(alarmId, trig)

            AlarmReceiver().onReceive(ctx, Intent("com.sysadmindoc.alarmclock.ALARM_FIRED").apply {
                putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarmId)
                putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, trig)
                putExtra(AlarmScheduler.EXTRA_QUICK_ALARM, true)
            })
            assertEquals("Quick delivery #$i must invoke startForegroundService", i, startedIntents.size)

            val svc = createAlarmService()
            val startIntent = startedIntents.last()
            startAndAwaitService(svc, startIntent, startId = i)
            assertTrue("Quick delivery #$i must start audio", svc.testAudioStarted.get())
            dismissAndAwaitService(svc, startIntent, startId = 100 + i)
            svc.onDestroy()

            val ledgerAfter = DirectBootDeliveryLedger.readUnacknowledgedRecords(deContext)
            assertTrue(
                "Quick ledger slot #$i must retire cleanly on dismiss (got $ledgerAfter)",
                ledgerAfter is LedgerStorageState.ValidEmpty || ledgerAfter is LedgerStorageState.Absent
            )
            val unlockedAfter = DirectBootLegacyClaimStore.inspectUnlockedStorageState(deContext)
            assertTrue(
                "Quick unlocked claim #$i must retire cleanly on dismiss (got $unlockedAfter)",
                unlockedAfter is LegacyClaimStorageState.ValidEmpty || unlockedAfter is LegacyClaimStorageState.Absent
            )
        }
    }

    @Test
    fun t3_02_quickOnly33SequentialDeliveries_gatedSingleCommitRetirement_noCapacityExhaustion() {
        gate.isEnabled = true
        val commitCount = AtomicInteger(0)
        val recordedPutKeys = mutableListOf<String>()
        val realPrefs = dePrefs()
        val wrappedPrefs = RecordingSharedPreferences(realPrefs, commitCount, recordedPutKeys)
        val wrappedDeCtx = object : ContextWrapper(deContext) {
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
                if (name == DirectBootLegacyClaimStore.PREFS_NAME) wrappedPrefs else super.getSharedPreferences(name, mode)
        }
        val (ctx, startedIntents) = captureServiceStartContext(wrappedDeCtx)

        for (i in 1..33) {
            val alarmId = 9100L + i
            val trig = baseTime + i * 60_000L
            insertQuickAlarm(alarmId, trig)

            commitCount.set(0)
            recordedPutKeys.clear()
            AlarmReceiver().onReceive(ctx, Intent("com.sysadmindoc.alarmclock.ALARM_FIRED").apply {
                putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarmId)
                putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, trig)
                putExtra(AlarmScheduler.EXTRA_QUICK_ALARM, true)
            })
            assertEquals("Quick delivery #$i (up to 33rd) must start service", i, startedIntents.size)
            assertEquals("Quick receive #$i must use 1 commit", 1, commitCount.get())

            val svc = createAlarmService()
            val startIntent = startedIntents.last()
            startAndAwaitService(svc, startIntent, startId = i)
            assertTrue("Quick delivery #$i must start audio", svc.testAudioStarted.get())

            // Measure single-commit retirement via RecordingSharedPreferences on a clean key verification
            val gatedKey = DirectBootLegacyClaimStore.KEY_LEGACY_CLAIM_STORE_PAYLOAD
            val key = OutputOccurrenceKey(alarmId, trig, 0)
            if (i % 5 == 0) {
                // Verify gated abortClaim + retireCompletedLegacyClaim path also retires Quick ledger in 1 commit
                val activeNonce = svc.currentActiveNonce
                assertNotNull(activeNonce)
                val aborted = gate.abortClaim(wrappedDeCtx, key, activeNonce!!, LegacyTerminalOutcome.REJECTED_NO_OUTPUT)
                assertTrue(aborted)
                commitCount.set(0)
                recordedPutKeys.clear()
                val retired = DirectBootLegacyClaimStore.retireCompletedLegacyClaim(wrappedDeCtx, key, gatedKey)
                assertTrue("Gated Quick retirement #$i must succeed: $retired", retired is LegacyClaimRetirementResult.Retired)
                assertEquals("Quick retirement must execute in ONE commit()", 1, commitCount.get())
                assertTrue(recordedPutKeys.contains(gatedKey))
                assertTrue(recordedPutKeys.contains(DirectBootDeliveryLedger.KEY_DELIVERY_LEDGER_PAYLOAD))
                svc.currentActiveNonce = null
                svc.currentClaimNonce = null
                svc.onDestroy()
            } else {
                dismissAndAwaitService(svc, startIntent, startId = 200 + i)
                svc.onDestroy()
            }

            val ledgerAfter = DirectBootDeliveryLedger.readUnacknowledgedRecords(deContext)
            assertTrue(
                "Quick ledger slot #$i must be empty after terminal retirement (got $ledgerAfter)",
                ledgerAfter is LedgerStorageState.ValidEmpty || ledgerAfter is LedgerStorageState.Absent
            )
            val gatedAfter = DirectBootLegacyClaimStore.inspectStorageState(deContext)
            assertTrue(
                "Quick gated claim #$i must be empty after terminal retirement (got $gatedAfter)",
                gatedAfter is LegacyClaimStorageState.ValidEmpty || gatedAfter is LegacyClaimStorageState.Absent
            )
        }
    }

    @Test
    fun t3_03_quick16UnresolvedClaims_failClosedBlocks17th_preservingAll16AndPreservingUnknownOnDestroy() {
        gate.isEnabled = false
        val (ctx, startedIntents) = captureServiceStartContext()

        for (i in 1..16) {
            val alarmId = 9200L + i
            val trig = baseTime + i * 60_000L
            AlarmReceiver().onReceive(ctx, Intent("com.sysadmindoc.alarmclock.ALARM_FIRED").apply {
                putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarmId)
                putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, trig)
                putExtra(AlarmScheduler.EXTRA_QUICK_ALARM, true)
            })
        }
        assertEquals(16, startedIntents.size)

        // 17th unresolved Quick alarm MUST be rejected fail-closed without deleting any of the 16
        AlarmReceiver().onReceive(ctx, Intent("com.sysadmindoc.alarmclock.ALARM_FIRED").apply {
            putExtra(AlarmScheduler.EXTRA_ALARM_ID, 9217L)
            putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, baseTime + 17 * 60_000L)
            putExtra(AlarmScheduler.EXTRA_QUICK_ALARM, true)
        })
        assertEquals("17th unresolved Quick delivery MUST fail closed", 16, startedIntents.size)

        val ledgerState = DirectBootDeliveryLedger.readUnacknowledgedRecords(deContext) as? LedgerStorageState.ValidWithRecords
        assertNotNull(ledgerState)
        assertEquals(16, ledgerState!!.records.size)
        val unlockedState = DirectBootLegacyClaimStore.inspectUnlockedStorageState(deContext) as? LegacyClaimStorageState.ValidWithRecords
        assertNotNull(unlockedState)
        assertEquals(16, unlockedState!!.records.size)

        // Part B: onDestroy while ringing transitions Quick claim -> UNKNOWN and retains Quick ledger record
        clearAllStorageAndSeams()
        outputAuthorityGateSeam = gate
        testCanonicalBridgeAuthorityOverride = activeAuthority
        testAlarmRepository = alarmRepo
        val idDestroy = 9250L
        val trigDestroy = baseTime + 50 * 60_000L
        insertQuickAlarm(idDestroy, trigDestroy)
        val (ctx2, intents2) = captureServiceStartContext()
        AlarmReceiver().onReceive(ctx2, Intent("com.sysadmindoc.alarmclock.ALARM_FIRED").apply {
            putExtra(AlarmScheduler.EXTRA_ALARM_ID, idDestroy)
            putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, trigDestroy)
            putExtra(AlarmScheduler.EXTRA_QUICK_ALARM, true)
        })
        assertEquals(1, intents2.size)
        val svc = createAlarmService()
        startAndAwaitService(svc, intents2.last(), startId = 1)
        assertTrue(svc.testAudioStarted.get())
        svc.onDestroy()

        val afterDestroyClaim = DirectBootLegacyClaimStore.inspectUnlockedStorageState(deContext) as? LegacyClaimStorageState.ValidWithRecords
        assertNotNull(afterDestroyClaim)
        assertEquals(LegacyClaimState.UNKNOWN, afterDestroyClaim!!.records.single().state)
        val afterDestroyLedger = DirectBootDeliveryLedger.readUnacknowledgedRecords(deContext) as? LedgerStorageState.ValidWithRecords
        assertNotNull("onDestroy UNKNOWN Quick claim must retain Quick DeliveryLedger record", afterDestroyLedger)
        assertEquals(1, afterDestroyLedger!!.records.size)
    }

    @Test
    fun t3_04_quickDuplicateBroadcasts_preOutput_outputObserved_andPostTerminal_rejectedCleanlyWithoutOrphanLedger() {
        gate.isEnabled = false
        val alarmId = 9301L
        val trig = baseTime + 60_000L
        insertQuickAlarm(alarmId, trig)
        val (ctx, startedIntents) = captureServiceStartContext()

        val fireIntent = Intent("com.sysadmindoc.alarmclock.ALARM_FIRED").apply {
            putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarmId)
            putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, trig)
            putExtra(AlarmScheduler.EXTRA_QUICK_ALARM, true)
        }

        // 1. Pre-output duplicate (while START_REQUESTED)
        AlarmReceiver().onReceive(ctx, fireIntent)
        AlarmReceiver().onReceive(ctx, fireIntent)
        assertEquals("Pre-output duplicate Quick broadcast must be rejected", 1, startedIntents.size)

        // 2. OUTPUT_OBSERVED duplicate (while ringing)
        val svc1 = createAlarmService()
        startAndAwaitService(svc1, startedIntents.last(), startId = 1)
        assertTrue(svc1.testAudioStarted.get())
        AlarmReceiver().onReceive(ctx, fireIntent)
        assertEquals("OUTPUT_OBSERVED duplicate Quick broadcast must be rejected", 1, startedIntents.size)

        // 3. Clean terminal dismiss -> Quick deleted + claim & ledger retired
        dismissAndAwaitService(svc1, startedIntents.last(), startId = 2)
        svc1.onDestroy()
        assertTrue(
            DirectBootDeliveryLedger.readUnacknowledgedRecords(deContext) is LedgerStorageState.ValidEmpty ||
                DirectBootDeliveryLedger.readUnacknowledgedRecords(deContext) is LedgerStorageState.Absent
        )

        // 4. Post-terminal duplicate broadcast: AlarmService rejects ALARM_ROW_MISSING and aborts transient claim+ledger
        AlarmReceiver().onReceive(ctx, fireIntent)
        assertEquals(2, startedIntents.size)
        val svcDup = createAlarmService()
        startAndAwaitService(svcDup, startedIntents.last(), startId = 3)
        assertFalse("Post-terminal duplicate Quick broadcast MUST NOT play audio", svcDup.testAudioStarted.get())
        svcDup.onDestroy()

        val ledgerAfterDup = DirectBootDeliveryLedger.readUnacknowledgedRecords(deContext)
        assertTrue(
            "Rejected post-terminal duplicate Quick must NOT leave orphan Quick ledger record (got $ledgerAfterDup)",
            ledgerAfterDup is LedgerStorageState.ValidEmpty || ledgerAfterDup is LedgerStorageState.Absent
        )
        val claimAfterDup = DirectBootLegacyClaimStore.inspectUnlockedStorageState(deContext)
        assertTrue(
            "Rejected post-terminal duplicate Quick must NOT leave orphan Quick claim (got $claimAfterDup)",
            claimAfterDup is LegacyClaimStorageState.ValidEmpty || claimAfterDup is LegacyClaimStorageState.Absent
        )
    }

    @Test
    fun t3_05_quickAndV2BootMixedCoexistence_quickRetirementPreservesV2BootAndNonLegacyQuickWitness() {
        val v2Boot1 = DirectBootDeliveryRecord.createNormal(
            alarmId = 9401L,
            triggerTime = baseTime + 60_000L,
            deliveredAt = baseTime + 60_010L,
            generation = 1,
            instanceToken = "v2_boot_1",
            provenance = "BOOT",
            restoreEpoch = 2L
        )
        val v2Boot2 = DirectBootDeliveryRecord.createNormal(
            alarmId = 9402L,
            triggerTime = baseTime + 120_000L,
            deliveredAt = baseTime + 120_010L,
            generation = 1,
            instanceToken = "v2_boot_2",
            provenance = "BOOT",
            restoreEpoch = 2L
        )
        val directBootQuickWitness = DirectBootDeliveryRecord.createQuick(
            alarmId = 9403L,
            triggerTime = baseTime + 180_000L,
            deliveredAt = baseTime + 180_010L,
            provenance = "DIRECT_BOOT"
        )
        assertTrue(DirectBootDeliveryLedger.appendRecord(deContext, v2Boot1) is DeliveryAppendResult.Appended)
        assertTrue(DirectBootDeliveryLedger.appendRecord(deContext, v2Boot2) is DeliveryAppendResult.Appended)
        assertTrue(DirectBootDeliveryLedger.appendRecord(deContext, directBootQuickWitness) is DeliveryAppendResult.Appended)

        gate.isEnabled = false
        val (ctx, startedIntents) = captureServiceStartContext()

        // Run 14 Quick alarms (14 + 3 = 17 > 16 if not retired!)
        for (i in 1..14) {
            val alarmId = 9500L + i
            val trig = baseTime + 300_000L + i * 60_000L
            insertQuickAlarm(alarmId, trig)
            AlarmReceiver().onReceive(ctx, Intent("com.sysadmindoc.alarmclock.ALARM_FIRED").apply {
                putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarmId)
                putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, trig)
                putExtra(AlarmScheduler.EXTRA_QUICK_ALARM, true)
            })
            assertEquals("Mixed Quick #$i must fire", i, startedIntents.size)
            val svc = createAlarmService()
            startAndAwaitService(svc, startedIntents.last(), startId = i)
            assertTrue(svc.testAudioStarted.get())
            dismissAndAwaitService(svc, startedIntents.last(), startId = 100 + i)
            svc.onDestroy()
        }

        val ledgerAfter = DirectBootDeliveryLedger.readUnacknowledgedRecords(deContext) as? LedgerStorageState.ValidWithRecords
        assertNotNull(ledgerAfter)
        assertEquals("Only the 2 V2 BOOT + 1 DirectBoot Quick witness must remain", 3, ledgerAfter!!.records.size)
        assertTrue(ledgerAfter.records.any { it == v2Boot1 })
        assertTrue(ledgerAfter.records.any { it == v2Boot2 })
        assertTrue(ledgerAfter.records.any { it == directBootQuickWitness })
    }
}
