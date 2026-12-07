package com.sysadmindoc.alarmclock.directboot

import android.Manifest
import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.sysadmindoc.alarmclock.data.local.AlarmDatabase
import com.sysadmindoc.alarmclock.data.local.entity.AlarmEvent
import com.sysadmindoc.alarmclock.data.local.entity.ScheduleAuthority
import com.sysadmindoc.alarmclock.data.local.entity.ScheduleAuthorityMeta
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.data.preferences.AppSettings
import com.sysadmindoc.alarmclock.data.preferences.PreferencesManager
import com.sysadmindoc.alarmclock.data.repository.AlarmIncidentRepository
import com.sysadmindoc.alarmclock.data.repository.AlarmRepository
import com.sysadmindoc.alarmclock.directboot.outputauthority.OutputAuthorizationResult
import com.sysadmindoc.alarmclock.directboot.outputauthority.SharedOutputAuthorityGate
import com.sysadmindoc.alarmclock.domain.AlarmScheduler
import com.sysadmindoc.alarmclock.domain.ScheduleAuthorityBootstrapAdapter
import com.sysadmindoc.alarmclock.domain.ScheduleOutcome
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
import io.mockk.verify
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class Kno166NaturalDeliveryLedgerR2BTest {

    private lateinit var ceContext: Context
    private lateinit var deContext: Context
    private lateinit var database: AlarmDatabase
    private lateinit var gate: SharedOutputAuthorityGate
    private val baseTime = 1_765_000_000_000L

    companion object {
        private const val KEY_UNLOCKED_LEGACY_CLAIM = "direct_boot_unlocked_legacy_claim_store_payload"
    }

    @Before
    fun setUp() {
        ceContext = ApplicationProvider.getApplicationContext()
        shadowOf(ceContext as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        deContext = ceContext.createDeviceProtectedStorageContext()
        database = Room.inMemoryDatabaseBuilder(ceContext, AlarmDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        runBlocking {
            database.scheduleAuthorityDao().insertMeta(
                ScheduleAuthorityMeta(id = 1, restoreEpoch = 2L, bootstrapState = "ENFORCED")
            )
        }

        clearAllStorageAndSeams()
        gate = SharedOutputAuthorityGate(bootCount = 12L, processSessionToken = "proc-r2b")
        gate.isEnabled = false
        outputAuthorityGateSeam = gate
        testCanonicalBridgeAuthorityOverride = mockk<SessionRuntimeBridgeAuthority> {
            every { isBridgeActive() } returns false
        }
        testIncidentRepository = mockk<AlarmIncidentRepository>(relaxed = true)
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

    private fun spyServiceStartContext(): Pair<Context, MutableList<Intent>> {
        val startedIntents = mutableListOf<Intent>()
        val spyCtx = spyk(ceContext) {
            every { applicationContext } returns ceContext.applicationContext
            every { createDeviceProtectedStorageContext() } returns deContext
            every { startForegroundService(any()) } answers {
                startedIntents += firstArg<Intent>()
                ComponentName(ceContext, AlarmService::class.java)
            }
        }
        return spyCtx to startedIntents
    }

    private fun createAlarmService(
        alarmRepo: AlarmRepository,
        alarmScheduler: AlarmScheduler,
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
        return Robolectric.buildService(AlarmService::class.java).get().apply {
            repository = alarmRepo
            this.alarmScheduler = alarmScheduler
            eventRepository = mockk(relaxed = true)
            alarmIncidentRepository = mockk(relaxed = true)
            preferencesManager = prefs
            webhookService = mockk(relaxed = true)
            wearNextAlarmBridge = mockk(relaxed = true)
            dismissActionExecutor = mockk(relaxed = true)
            weatherRepository = mockk(relaxed = true)
            calendarRepository = mockk(relaxed = true)
            outputAuthorityGate = gate
            roomReceiptCheckerSeam = { _, _ -> false }
        }
    }

    private fun buildAlarmRepoForIds(ids: LongRange): AlarmRepository = mockk<AlarmRepository>(relaxed = true).apply {
        every { database } returns this@Kno166NaturalDeliveryLedgerR2BTest.database
        for (id in ids) {
            coEvery { getById(id) } returns Alarm(
                id = id,
                hour = 7,
                minute = 0,
                label = "Alarm $id",
                isEnabled = true,
                ringtoneUri = "silent",
                vibrationEnabled = false,
                volume = 80
            )
        }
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

    private fun snoozeAndAwaitService(service: AlarmService, startIntent: Intent, startId: Int = 2) = runBlocking {
        val latch = CompletableDeferred<Unit>()
        service.testOnSnoozeActionCompletionLatch = latch
        service.testOnStopSelfCalled = { latch.complete(Unit) }
        val alarmId = startIntent.getLongExtra(AlarmScheduler.EXTRA_ALARM_ID, -1L)
        val scheduledAt = startIntent.getLongExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, 0L)
        val fireId = startIntent.getStringExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID)
            ?: com.sysadmindoc.alarmclock.data.local.entity.AlarmIncidentEvent.fireIdFor(alarmId, scheduledAt)
        service.onStartCommand(Intent(ceContext, AlarmService::class.java).apply {
            action = AlarmService.ACTION_SNOOZE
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

    private fun seedV2QueueItem(alarmId: Long, triggerTime: Long, restoreEpoch: Long = 2L): DirectBootQueueItem {
        val item = DirectBootQueueItem(
            kind = DirectBootQueueItem.KIND_NORMAL,
            alarmId = alarmId,
            triggerTime = triggerTime,
            generation = 1,
            instanceToken = "v2_tok_$alarmId",
            restoreEpoch = restoreEpoch
        )
        assertTrue(DirectBootAlarmCache.writeQueue(deContext, listOf(item), now = baseTime))
        return item
    }

    private fun defaultOverdueFacts() = OverdueQualifiedFacts.of(
        rebootDetected = false,
        clockRollbackDetected = false,
        isCancelled = false
    )

    private fun defaultOverdueProvenance(): OverdueTriggerProvenance = OverdueTriggerProvenance.NormalOsDispatch

    // =========================================================================
    // r2b01: Real Robolectric AlarmReceiver + AlarmService 17th / 33rd / 64th
    // =========================================================================
    @Test
    fun r2b01_realServiceAndReceiver_17th_33rd_64th_naturalDeliveries_withTerminalLifecyclesAndZeroLedgerPollution() {
        gate.isEnabled = false
        val alarmRepo = buildAlarmRepoForIds(1001L..1064L)
        val alarmScheduler = mockk<AlarmScheduler>(relaxed = true).apply {
            coEvery { scheduleSnoozeAt(any(), any(), any()) } returns ScheduleOutcome.Armed(
                alarmId = 0L,
                triggerTime = baseTime + 300_000L
            )
        }
        testAlarmRepository = alarmRepo

        val (spyCtx, startedIntents) = spyServiceStartContext()
        val throwingCtx = spyk(ceContext) {
            every { applicationContext } returns ceContext.applicationContext
            every { createDeviceProtectedStorageContext() } returns deContext
            every { startForegroundService(any()) } throws IllegalStateException("FGS restricted")
        }

        // 1..20: Dismiss
        for (i in 1..20) {
            val id = 1000L + i
            val ts = baseTime + (i * 60_000L)
            AlarmReceiver().onReceive(spyCtx, Intent("com.sysadmindoc.alarmclock.ALARM_FIRED").apply {
                putExtra(AlarmScheduler.EXTRA_ALARM_ID, id)
                putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, ts)
            })
            assertEquals("Delivery #$i must reach startForegroundService", i, startedIntents.size)
            val startIntent = startedIntents.last()
            val svc = createAlarmService(alarmRepo, alarmScheduler)
            startAndAwaitService(svc, startIntent, startId = i)
            assertTrue("Delivery #$i audio must start", svc.testAudioStarted.get())
            dismissAndAwaitService(svc, startIntent)
            svc.onDestroy()
        }

        // 21..40 (includes 33rd): Snooze
        for (i in 21..40) {
            val id = 1000L + i
            val ts = baseTime + (i * 60_000L)
            AlarmReceiver().onReceive(spyCtx, Intent("com.sysadmindoc.alarmclock.ALARM_FIRED").apply {
                putExtra(AlarmScheduler.EXTRA_ALARM_ID, id)
                putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, ts)
            })
            assertEquals("Delivery #$i (incl 33rd) must reach startForegroundService", i, startedIntents.size)
            val startIntent = startedIntents.last()
            val svc = createAlarmService(alarmRepo, alarmScheduler)
            startAndAwaitService(svc, startIntent, startId = i)
            assertTrue("Delivery #$i audio must start", svc.testAudioStarted.get())
            snoozeAndAwaitService(svc, startIntent)
            svc.onDestroy()
        }

        // 41..56: FGS start failure (with missing deps -> clean fallback abort, no permanent slot leak)
        testAlarmRepository = null
        testIncidentRepository = null
        for (i in 41..56) {
            val id = 1000L + i
            val ts = baseTime + (i * 60_000L)
            AlarmReceiver().onReceive(throwingCtx, Intent("com.sysadmindoc.alarmclock.ALARM_FIRED").apply {
                putExtra(AlarmScheduler.EXTRA_ALARM_ID, id)
                putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, ts)
            })
        }
        // Allow async fallback IO coroutine to retire aborted claims
        Thread.sleep(250L)
        testAlarmRepository = alarmRepo
        testIncidentRepository = mockk(relaxed = true)

        // 57..64: Pre-IPC corrupt gate check is NOT poisoned; 64th natural delivery succeeds + dismisses cleanly
        for (i in 57..64) {
            val id = 1000L + i
            val ts = baseTime + (i * 60_000L)
            AlarmReceiver().onReceive(spyCtx, Intent("com.sysadmindoc.alarmclock.ALARM_FIRED").apply {
                putExtra(AlarmScheduler.EXTRA_ALARM_ID, id)
                putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, ts)
            })
            val expectedCount = 40 + (i - 56)
            assertEquals("Delivery #$i (up to 64th) must reach startForegroundService", expectedCount, startedIntents.size)
            val startIntent = startedIntents.last()
            val svc = createAlarmService(alarmRepo, alarmScheduler)
            startAndAwaitService(svc, startIntent, startId = i)
            assertTrue("Delivery #$i audio must start", svc.testAudioStarted.get())
            dismissAndAwaitService(svc, startIntent)
            svc.onDestroy()
        }

        // Zero PROVENANCE_LEGACY_DELIVERY pollution in DirectBootDeliveryLedger
        val ledgerState = DirectBootDeliveryLedger.readUnacknowledgedRecords(deContext)
        assertTrue(
            "Normal legacy deliveries must NOT pollute DirectBootDeliveryLedger (got $ledgerState)",
            ledgerState is LedgerStorageState.Absent || ledgerState is LedgerStorageState.ValidEmpty
        )
        // Gated claim store must remain clean under gate=OFF
        val gatedState = DirectBootLegacyClaimStore.inspectStorageState(deContext)
        assertTrue(
            "Gated claim store must remain empty when gate=OFF (got $gatedState)",
            gatedState is LegacyClaimStorageState.Absent || gatedState is LegacyClaimStorageState.ValidEmpty
        )
    }

    // =========================================================================
    // r2b02: 32 unresolved Legacy claims block 33rd; resolving 1 frees capacity
    // =========================================================================
    @Test
    fun r2b02_32UnresolvedLegacyClaims_block33rdFailClosed_andResolvingOneFreesCapacity() {
        gate.isEnabled = true
        val alarmRepo = buildAlarmRepoForIds(2001L..2033L)
        val alarmScheduler = mockk<AlarmScheduler>(relaxed = true)
        val (spyCtx, startedIntents) = spyServiceStartContext()

        for (i in 1..32) {
            AlarmReceiver().onReceive(spyCtx, Intent("com.sysadmindoc.alarmclock.ALARM_FIRED").apply {
                putExtra(AlarmScheduler.EXTRA_ALARM_ID, 2000L + i)
                putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, baseTime + (i * 60_000L))
            })
        }
        assertEquals("All 32 unresolved claims must be admitted", 32, startedIntents.size)

        // 33rd must fail closed when 32 are unresolved
        AlarmReceiver().onReceive(spyCtx, Intent("com.sysadmindoc.alarmclock.ALARM_FIRED").apply {
            putExtra(AlarmScheduler.EXTRA_ALARM_ID, 2033L)
            putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, baseTime + (33 * 60_000L))
        })
        assertEquals("33rd unresolved claim must be blocked fail-closed", 32, startedIntents.size)

        // Resolve #1 via real AlarmService -> ACTION_DISMISS
        val firstIntent = startedIntents.first()
        val svc1 = createAlarmService(alarmRepo, alarmScheduler)
        startAndAwaitService(svc1, firstIntent, startId = 1)
        assertTrue(svc1.testAudioStarted.get())
        dismissAndAwaitService(svc1, firstIntent)
        svc1.onDestroy()

        // 33rd must now succeed after 1 resolved claim retired
        AlarmReceiver().onReceive(spyCtx, Intent("com.sysadmindoc.alarmclock.ALARM_FIRED").apply {
            putExtra(AlarmScheduler.EXTRA_ALARM_ID, 2033L)
            putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, baseTime + (33 * 60_000L))
        })
        assertEquals("33rd delivery must succeed once 1 unresolved claim retires", 33, startedIntents.size)
    }

    // =========================================================================
    // r2b03: observePhysicalOutput strictly AFTER startAudio; audio failure ->
    //        REJECTED_NO_OUTPUT; onDestroy -> UNKNOWN retained on disk
    // =========================================================================
    @Test
    fun r2b03_observeStrictlyAfterStartAudio_audioFailureAbortsNoOutput_andOnDestroyRetainsUnknown() {
        val alarmRepo = buildAlarmRepoForIds(3001L..3003L)
        val alarmScheduler = mockk<AlarmScheduler>(relaxed = true)

        // Part A: gated mode — observePhysicalOutput MUST execute strictly AFTER startAudio
        gate.isEnabled = true
        val (spyCtx, startedIntents) = spyServiceStartContext()
        AlarmReceiver().onReceive(spyCtx, Intent("com.sysadmindoc.alarmclock.ALARM_FIRED").apply {
            putExtra(AlarmScheduler.EXTRA_ALARM_ID, 3001L)
            putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, baseTime + 60_000L)
        })
        assertEquals(1, startedIntents.size)

        val svc1 = createAlarmService(alarmRepo, alarmScheduler)
        var stateBeforeAudio: LegacyClaimState? = null
        var stopSelfCalled = false
        svc1.testOnStopSelfCalled = { stopSelfCalled = true }
        svc1.testBeforeAudioStartHook = {
            val st = DirectBootLegacyClaimStore.inspectStorageState(deContext) as? LegacyClaimStorageState.ValidWithRecords
            stateBeforeAudio = st?.records?.firstOrNull { it.alarmId == 3001L }?.state
            // Force post-audio observePhysicalOutput to reject (simulating receipt collision / no output confirmation)
            svc1.roomReceiptCheckerSeam = { _, _ -> true }
        }

        startAndAwaitService(svc1, startedIntents.last(), startId = 1)
        assertEquals(
            "Before startAudio, claim state MUST still be OUTPUT_CLAIMING (never pre-observed)",
            LegacyClaimState.OUTPUT_CLAIMING,
            stateBeforeAudio
        )
        assertFalse(
            "When post-audio observePhysicalOutput fails, playback must be stopped (testAudioStarted=false)",
            svc1.testAudioStarted.get()
        )
        assertTrue("Service must stop itself when authority rejects post-audio", stopSelfCalled)
        val stateAfterFailure = DirectBootLegacyClaimStore.inspectStorageState(deContext)
        val recordAfterFailure = (stateAfterFailure as? LegacyClaimStorageState.ValidWithRecords)
            ?.records?.firstOrNull { it.alarmId == 3001L }
        assertTrue(
            "Failed post-audio claim must not remain OUTPUT_OBSERVED (got $stateAfterFailure)",
            recordAfterFailure == null ||
                (recordAfterFailure.state == LegacyClaimState.TERMINAL &&
                    recordAfterFailure.terminalOutcome == LegacyTerminalOutcome.REJECTED_NO_OUTPUT)
        )
        svc1.onDestroy()

        // Part B: gated mode — onDestroy during active firing transitions claim -> UNKNOWN and retains on disk
        AlarmReceiver().onReceive(spyCtx, Intent("com.sysadmindoc.alarmclock.ALARM_FIRED").apply {
            putExtra(AlarmScheduler.EXTRA_ALARM_ID, 3002L)
            putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, baseTime + 120_000L)
        })
        val svc2 = createAlarmService(alarmRepo, alarmScheduler)
        startAndAwaitService(svc2, startedIntents.last(), startId = 2)
        assertTrue(svc2.testAudioStarted.get())
        svc2.onDestroy()

        val afterDestroyGated = DirectBootLegacyClaimStore.inspectStorageState(deContext) as? LegacyClaimStorageState.ValidWithRecords
        val rec3002 = afterDestroyGated?.records?.firstOrNull { it.alarmId == 3002L }
        assertNotNull("onDestroy must retain unresolved claim on disk", rec3002)
        assertEquals("onDestroy must transition active gated claim to UNKNOWN", LegacyClaimState.UNKNOWN, rec3002?.state)

        // Part C: unlocked mode (gate.isEnabled = false) — onDestroy retains UNKNOWN in unlocked claim store
        gate.isEnabled = false
        AlarmReceiver().onReceive(spyCtx, Intent("com.sysadmindoc.alarmclock.ALARM_FIRED").apply {
            putExtra(AlarmScheduler.EXTRA_ALARM_ID, 3003L)
            putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, baseTime + 180_000L)
        })
        val svc3 = createAlarmService(alarmRepo, alarmScheduler)
        startAndAwaitService(svc3, startedIntents.last(), startId = 3)
        assertTrue(svc3.testAudioStarted.get())
        svc3.onDestroy()

        val unlockedRaw = dePrefs().getString(KEY_UNLOCKED_LEGACY_CLAIM, null)
        assertNotNull("Unlocked claim must be persisted in DE unlocked key", unlockedRaw)
        assertTrue(
            "onDestroy must retain UNKNOWN state in unlocked claim store (got $unlockedRaw)",
            unlockedRaw!!.contains("3003") && unlockedRaw.contains("\"UNKNOWN\"")
        )
    }

    // =========================================================================
    // r2b04: Cross-lane mutual exclusion (Legacy <-> V2) & single-lock atomicity
    // =========================================================================
    @Test
    fun r2b04_crossLaneMutualExclusion_andSingleLockAtomicity_includingQuickSingleCommit() = runBlocking {
        // 1. Unlocked Legacy-first blocks all V2 entrypoints
        gate.isEnabled = false
        val occ1Id = 4001L
        val occ1Trigger = baseTime + 60_000L
        val (spyCtx, startedIntents) = spyServiceStartContext()
        AlarmReceiver().onReceive(spyCtx, Intent("com.sysadmindoc.alarmclock.ALARM_FIRED").apply {
            putExtra(AlarmScheduler.EXTRA_ALARM_ID, occ1Id)
            putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, occ1Trigger)
        })
        assertEquals(1, startedIntents.size)

        val item1 = seedV2QueueItem(occ1Id, occ1Trigger)
        val identity1 = DirectBootV2NormalIntentIdentity.fromQueueItem(item1)

        val preQual1 = DirectBootDeliveryAuthorizer().preQualify(deContext, identity1, nowEpochMs = occ1Trigger)
        assertTrue("Legacy-first MUST block V2 preQualify (got $preQual1)", preQual1 is DeliveryPrequalificationResult.DuplicateDelivery)

        val trans1 = DirectBootDeliveryTransitionEngine.transitionNormal(
            context = deContext,
            firingIdentity = FiredOccurrenceIdentity(
                kind = DirectBootDeliveryRecord.KIND_NORMAL,
                alarmId = occ1Id,
                triggerTime = occ1Trigger,
                generation = 1,
                instanceToken = item1.instanceToken,
                restoreEpoch = 2L,
                provenance = "BOOT"
            ),
            deliveredAt = occ1Trigger + 10L
        )
        assertTrue(
            "Legacy-first MUST reject V2 transitionNormal fail-closed (got $trans1)",
            trans1 is DeliveryTransitionResult.Rejected
        )

        val missed1 = DirectBootMissedTransitionEngine.transitionMissed(
            context = deContext,
            identity = identity1,
            missedAt = occ1Trigger + 120_000L,
            facts = defaultOverdueFacts(),
            provenance = defaultOverdueProvenance()
        )
        assertTrue(
            "Legacy-first MUST reject V2 transitionMissed fail-closed (got $missed1)",
            missed1 is MissedTransitionResult.Rejected
        )

        // Projector must exclude Legacy-claimed occurrence
        val alarm4001 = Alarm(
            id = occ1Id,
            hour = 7,
            minute = 0,
            isEnabled = true,
            kind = Alarm.KIND_NORMAL,
            nextTriggerTime = occ1Trigger,
            generation = 1,
            revision = 1
        )
        database.alarmDao().insert(alarm4001)
        database.scheduleAuthorityDao().insertAuthority(
            ScheduleAuthority(
                alarmId = occ1Id,
                instanceToken = item1.instanceToken,
                definitionRevision = ScheduleAuthorityBootstrapAdapter.computeDefinitionRevision(alarm4001),
                scheduleRevision = 1L,
                lifecycle = "LIVE",
                desiredOperation = "SET",
                desiredTriggerMillis = occ1Trigger,
                reconcileState = "SETTLED",
                restoreEpoch = 2L,
                actionKey = null
            )
        )
        val projector = DirectBootNormalProjector(
            context = deContext,
            database = database,
            coordinator = DirectBootNormalProjectionCoordinator(
                DirectBootNormalSnapshotReader(database = database, unlockGate = { true })
            )
        )
        val projRes = projector.project(now = occ1Trigger - 10_000L)
        assertTrue("Projector must succeed without writing excluded Legacy occurrence (got $projRes)", projRes is DirectBootNormalProjectionResult.Success)
        val successProj = projRes as DirectBootNormalProjectionResult.Success
        assertFalse(
            "NormalProjector MUST exclude occurrence claimed by Legacy",
            successProj.enqueuedNormalCandidates.any { it.alarmId == occ1Id && it.triggerTime == occ1Trigger }
        )

        // 2. V2-first (Queue item only, even before DeliveryLedger append) blocks AlarmReceiver & Gate
        val occ2Id = 4002L
        val occ2Trigger = baseTime + 180_000L
        DirectBootAlarmCache.writeQueue(
            deContext,
            listOf(
                DirectBootQueueItem(
                    kind = DirectBootQueueItem.KIND_NORMAL,
                    alarmId = occ2Id,
                    triggerTime = occ2Trigger,
                    generation = 1,
                    instanceToken = "v2_q_4002",
                    restoreEpoch = 2L
                )
            ),
            now = baseTime
        )
        AlarmReceiver().onReceive(spyCtx, Intent("com.sysadmindoc.alarmclock.ALARM_FIRED").apply {
            putExtra(AlarmScheduler.EXTRA_ALARM_ID, occ2Id)
            putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, occ2Trigger)
        })
        assertEquals("V2 Queue-first MUST block AlarmReceiver", 1, startedIntents.size)

        val resGate = gate.reserveForServiceStart(
            deContext,
            OutputOccurrenceKey(occ2Id, occ2Trigger, 0),
            LegacyClaimSource.ALARM_RECEIVER
        )
        assertFalse("V2 Queue-first MUST block SharedOutputAuthorityGate", resGate is OutputAuthorizationResult.Authorized)

        // 3. Concurrent race: AlarmReceiver vs V2 Authorizer+TransitionEngine across 16 trials -> never both succeed
        for (trial in 1..16) {
            val raceId = 4500L + trial
            val raceTrigger = baseTime + 5_000_000L + (trial * 60_000L)
            val raceItem = seedV2QueueItem(raceId, raceTrigger)
            val barrier = CyclicBarrier(2)
            val legacyWon = AtomicInteger(0)
            val v2Won = AtomicInteger(0)
            val done = CountDownLatch(2)

            val (raceSpyCtx, raceIntents) = spyServiceStartContext()
            val t1 = Thread {
                try {
                    barrier.await(3, TimeUnit.SECONDS)
                    AlarmReceiver().onReceive(raceSpyCtx, Intent("com.sysadmindoc.alarmclock.ALARM_FIRED").apply {
                        putExtra(AlarmScheduler.EXTRA_ALARM_ID, raceId)
                        putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, raceTrigger)
                    })
                    if (raceIntents.isNotEmpty()) legacyWon.incrementAndGet()
                } finally {
                    done.countDown()
                }
            }
            val t2 = Thread {
                try {
                    barrier.await(3, TimeUnit.SECONDS)
                    val res = DirectBootDeliveryTransitionEngine.transitionNormal(
                        context = deContext,
                        firingIdentity = FiredOccurrenceIdentity(
                            kind = DirectBootDeliveryRecord.KIND_NORMAL,
                            alarmId = raceId,
                            triggerTime = raceTrigger,
                            generation = 1,
                            instanceToken = raceItem.instanceToken,
                            restoreEpoch = 2L,
                            provenance = "BOOT"
                        ),
                        deliveredAt = raceTrigger + 5L
                    )
                    if (res is DeliveryTransitionResult.Confirmed) v2Won.incrementAndGet()
                } finally {
                    done.countDown()
                }
            }
            t1.start()
            t2.start()
            assertTrue(done.await(5, TimeUnit.SECONDS))
            assertTrue(
                "Cross-lane race trial $trial MUST award at most one lane (legacy=${legacyWon.get()}, v2=${v2Won.get()})",
                legacyWon.get() + v2Won.get() <= 1
            )
        }

        // 4. KIND_QUICK single-commit atomicity check (must execute AT MOST 1 commit() for ledger+claim)
        clearAllStorageAndSeams()
        gate = SharedOutputAuthorityGate(bootCount = 12L, processSessionToken = "proc-r2b-quick")
        gate.isEnabled = true
        outputAuthorityGateSeam = gate
        testCanonicalBridgeAuthorityOverride = SessionRuntimeBridgeAuthority.createTestActiveAuthority()

        val commitCount = AtomicInteger(0)
        val recordedPutKeys = mutableListOf<String>()
        val realPrefs = dePrefs()
        val failNextCommitForPartialKey = AtomicInteger(0)
        val wrappedPrefs = object : android.content.SharedPreferences by realPrefs {
            override fun edit(): android.content.SharedPreferences.Editor {
                val realEditor = realPrefs.edit()
                return object : android.content.SharedPreferences.Editor by realEditor {
                    override fun putString(key: String?, value: String?): android.content.SharedPreferences.Editor {
                        if (key != null) recordedPutKeys += key
                        if (failNextCommitForPartialKey.get() == 1 &&
                            key == DirectBootLegacyClaimStore.KEY_LEGACY_CLAIM_STORE_PAYLOAD
                        ) {
                            // Drop second key write to simulate partial single-key write failure
                            return this
                        }
                        realEditor.putString(key, value)
                        return this
                    }

                    override fun commit(): Boolean {
                        commitCount.incrementAndGet()
                        return realEditor.commit()
                    }
                }
            }
        }
        val wrappedDeCtx = object : android.content.ContextWrapper(deContext) {
            override fun getSharedPreferences(name: String?, mode: Int): android.content.SharedPreferences =
                if (name == DirectBootLegacyClaimStore.PREFS_NAME) wrappedPrefs else super.getSharedPreferences(name, mode)
        }
        val quickSpyCtx = object : android.content.ContextWrapper(ceContext) {
            override fun getApplicationContext(): Context = ceContext.applicationContext
            override fun createDeviceProtectedStorageContext(): Context = wrappedDeCtx
            override fun startForegroundService(service: Intent?): ComponentName? {
                startedIntents += service!!
                return ComponentName(ceContext, AlarmService::class.java)
            }
        }
        val quickStartCountBefore = startedIntents.size
        val quickTrigger4901 = baseTime + 9_000_000L
        AlarmReceiver().onReceive(quickSpyCtx, Intent("com.sysadmindoc.alarmclock.ALARM_FIRED").apply {
            putExtra(AlarmScheduler.EXTRA_ALARM_ID, 4901L)
            putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, quickTrigger4901)
            putExtra(AlarmScheduler.EXTRA_QUICK_ALARM, true)
        })
        assertEquals(
            "KIND_QUICK cross-lane claim (Ledger + ClaimStore) MUST persist in ONE single SharedPreferences.Editor.commit()",
            1,
            commitCount.get()
        )
        assertEquals(
            "KIND_QUICK atomic commit must start AlarmService",
            quickStartCountBefore + 1,
            startedIntents.size
        )
        assertTrue(
            "Single commit must write DeliveryLedger key",
            recordedPutKeys.contains(DirectBootDeliveryLedger.KEY_DELIVERY_LEDGER_PAYLOAD)
        )
        assertTrue(
            "Single commit must write LegacyClaimStore key",
            recordedPutKeys.contains(DirectBootLegacyClaimStore.KEY_LEGACY_CLAIM_STORE_PAYLOAD)
        )
        val ledgerAfterQuick = DirectBootDeliveryLedger.readUnacknowledgedRecords(deContext) as? LedgerStorageState.ValidWithRecords
        assertNotNull("DeliveryLedger readback must contain Quick record", ledgerAfterQuick)
        assertTrue(ledgerAfterQuick!!.records.any { it.alarmId == 4901L && it.kind == DirectBootDeliveryRecord.KIND_QUICK })
        val claimAfterQuick = DirectBootLegacyClaimStore.inspectStorageState(deContext) as? LegacyClaimStorageState.ValidWithRecords
        assertNotNull("LegacyClaimStore readback must contain Quick claim", claimAfterQuick)
        assertTrue(claimAfterQuick!!.records.any { it.alarmId == 4901L && it.scheduledAt == quickTrigger4901 })

        // Duplicate Quick occurrence rejection (must reject before commit)
        val commitsBeforeDup = commitCount.get()
        AlarmReceiver().onReceive(quickSpyCtx, Intent("com.sysadmindoc.alarmclock.ALARM_FIRED").apply {
            putExtra(AlarmScheduler.EXTRA_ALARM_ID, 4901L)
            putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, quickTrigger4901)
            putExtra(AlarmScheduler.EXTRA_QUICK_ALARM, true)
        })
        assertEquals("Duplicate Quick occurrence MUST NOT start AlarmService", quickStartCountBefore + 1, startedIntents.size)
        assertEquals("Duplicate Quick occurrence MUST NOT commit", commitsBeforeDup, commitCount.get())

        // Partial single-key failure rejection (readback mismatch fails closed without starting service)
        failNextCommitForPartialKey.set(1)
        AlarmReceiver().onReceive(quickSpyCtx, Intent("com.sysadmindoc.alarmclock.ALARM_FIRED").apply {
            putExtra(AlarmScheduler.EXTRA_ALARM_ID, 4902L)
            putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, baseTime + 9_060_000L)
            putExtra(AlarmScheduler.EXTRA_QUICK_ALARM, true)
        })
        failNextCommitForPartialKey.set(0)
        assertEquals("Partial single-key failure MUST fail closed without starting AlarmService", quickStartCountBefore + 1, startedIntents.size)
    }

    // =========================================================================
    // r2b05: 14 Legacy + 2 V2 BOOT does not starve 3rd V2; mixed > 16 succeeds
    // =========================================================================
    @Test
    fun r2b05_14LegacyPlus2V2Boot_allows3rdV2Delivery_andMixedNormalQuickRepeatingSnoozeExceeds16() {
        gate.isEnabled = false
        testCanonicalBridgeAuthorityOverride = SessionRuntimeBridgeAuthority.createTestActiveAuthority()
        val (spyCtx, startedIntents) = spyServiceStartContext()

        for (i in 1..14) {
            AlarmReceiver().onReceive(spyCtx, Intent("com.sysadmindoc.alarmclock.ALARM_FIRED").apply {
                putExtra(AlarmScheduler.EXTRA_ALARM_ID, 5000L + i)
                putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, baseTime + (i * 60_000L))
            })
        }
        assertEquals(14, startedIntents.size)

        for (j in 1..2) {
            val rec = DirectBootDeliveryRecord.createNormal(
                alarmId = 5100L + j,
                triggerTime = baseTime + 2_000_000L + (j * 60_000L),
                deliveredAt = baseTime + 2_000_010L + (j * 60_000L),
                generation = 1,
                instanceToken = "v2_boot_$j",
                provenance = "BOOT",
                restoreEpoch = 2L
            )
            assertTrue(DirectBootDeliveryLedger.appendRecord(deContext, rec) is DeliveryAppendResult.Appended)
        }

        val thirdItem = seedV2QueueItem(5103L, baseTime + 3_000_000L)
        val identity3 = DirectBootV2NormalIntentIdentity.fromQueueItem(thirdItem)
        val preQual = DirectBootDeliveryAuthorizer().preQualify(deContext, identity3, nowEpochMs = baseTime + 3_000_005L)
        assertTrue("3rd V2 preQualify must succeed (got $preQual)", preQual is DeliveryPrequalificationResult.Eligible)

        val trans3 = DirectBootDeliveryTransitionEngine.transitionNormal(
            context = deContext,
            firingIdentity = FiredOccurrenceIdentity(
                kind = DirectBootDeliveryRecord.KIND_NORMAL,
                alarmId = 5103L,
                triggerTime = baseTime + 3_000_000L,
                generation = 1,
                instanceToken = thirdItem.instanceToken,
                restoreEpoch = 2L,
                provenance = "BOOT"
            ),
            deliveredAt = baseTime + 3_000_010L
        )
        assertTrue("3rd V2 transitionNormal must succeed (got $trans3)", trans3 is DeliveryTransitionResult.Confirmed)

        // Mixed Normal + Repeating + Snooze + Quick > 16
        for (c in 1..4) {
            AlarmReceiver().onReceive(spyCtx, Intent("com.sysadmindoc.alarmclock.ALARM_FIRED").apply {
                putExtra(AlarmScheduler.EXTRA_ALARM_ID, 5200L)
                putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, baseTime + 4_000_000L + (c * 86_400_000L))
            })
        }
        for (q in 1..4) {
            AlarmReceiver().onReceive(spyCtx, Intent("com.sysadmindoc.alarmclock.ALARM_FIRED").apply {
                putExtra(AlarmScheduler.EXTRA_ALARM_ID, 5300L + q)
                putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, baseTime + 5_000_000L + (q * 60_000L))
                putExtra(AlarmScheduler.EXTRA_QUICK_ALARM, true)
            })
        }
        assertEquals(22, startedIntents.size)
    }

    // =========================================================================
    // r2b06: DE pre-saturated 16/16 and 14+2 recovery retains unproven/UNKNOWN
    //        Legacy, evacuates only proven TERMINAL/AlarmEvent, preserves V2 BOOT
    // =========================================================================
    @Test
    fun r2b06_dePreSaturatedRecovery_retainsUnprovenLegacyAndEvacuatesOnlyProvenTerminal_preservesV2Boot() = runBlocking {
        // Scenario 1: 16/16 bare unproven PROVENANCE_LEGACY_DELIVERY saturation -> retained with exact Record Identity
        val expected16 = mutableListOf<DirectBootDeliveryRecord>()
        for (i in 1..16) {
            val legacyRec = DirectBootDeliveryRecord.createNormal(
                alarmId = 6000L + i,
                triggerTime = baseTime + (i * 60_000L),
                deliveredAt = baseTime + (i * 60_000L) + 10L,
                generation = 1,
                instanceToken = "legacy_claim_${6000L + i}",
                provenance = DirectBootDeliveryRecord.PROVENANCE_LEGACY_DELIVERY,
                restoreEpoch = 1L
            )
            assertTrue(DirectBootDeliveryLedger.appendRecord(deContext, legacyRec) is DeliveryAppendResult.Appended)
            expected16 += legacyRec
        }

        val res1 = DirectBootUnlockReceiver.runUnlockedRecovery(ceContext, deContext, ceContext, database)
        assertTrue(
            "Unlock recovery on 16/16 unproven legacy ledger must not reject (got $res1)",
            res1 is DirectBootEventConsumerEngine.ConsumerExecutionResult.NoPendingRecords
        )
        val after1 = DirectBootDeliveryLedger.readUnacknowledgedRecords(deContext) as? LedgerStorageState.ValidWithRecords
        assertNotNull("Unproven 16/16 LEGACY_DELIVERY records MUST remain in DE DeliveryLedger", after1)
        assertEquals(16, after1!!.records.size)
        assertEquals("Exact Record Identity of all 16 unproven records must be preserved", expected16, after1.records)

        // Never forcibly evict unproven records to make room for another record
        val extra17th = DirectBootDeliveryRecord.createNormal(
            alarmId = 6099L,
            triggerTime = baseTime + 99 * 60_000L,
            deliveredAt = baseTime + 99 * 60_000L + 10L,
            generation = 1,
            instanceToken = "legacy_claim_6099",
            provenance = DirectBootDeliveryRecord.PROVENANCE_LEGACY_DELIVERY,
            restoreEpoch = 1L
        )
        assertTrue(
            "Capacity must remain saturated without evicting unproven legacy records",
            DirectBootDeliveryLedger.appendRecord(deContext, extra17th) is DeliveryAppendResult.CapacityExhausted
        )
        for (id in 6001L..6016L) {
            assertTrue("Must NOT forge Room 38 receipt for $id", database.directBootOccurrenceReceiptDao().findByAlarmId(id).isEmpty())
        }

        // Scenario 2: 14 bare unproven LEGACY_DELIVERY + 2 V2 BOOT -> all 16 preserved unchanged
        DirectBootDeliveryLedger.resetSeamsForTesting()
        dePrefs().edit().clear().commit()
        val expectedUnproven14 = mutableListOf<DirectBootDeliveryRecord>()
        val expectedV2Boot2 = mutableListOf<DirectBootDeliveryRecord>()
        for (i in 1..14) {
            val legacyRec = DirectBootDeliveryRecord.createNormal(
                alarmId = 6100L + i,
                triggerTime = baseTime + 1_000_000L + (i * 60_000L),
                deliveredAt = baseTime + 1_000_000L + (i * 60_000L) + 10L,
                generation = 1,
                instanceToken = "legacy_claim_${6100L + i}",
                provenance = DirectBootDeliveryRecord.PROVENANCE_LEGACY_DELIVERY,
                restoreEpoch = 1L
            )
            assertTrue(DirectBootDeliveryLedger.appendRecord(deContext, legacyRec) is DeliveryAppendResult.Appended)
            expectedUnproven14 += legacyRec
        }
        for (j in 1..2) {
            val v2Boot = DirectBootDeliveryRecord.createNormal(
                alarmId = 6200L + j,
                triggerTime = baseTime + 2_000_000L + (j * 60_000L),
                deliveredAt = baseTime + 2_000_000L + (j * 60_000L) + 10L,
                generation = 1,
                instanceToken = "v2_boot_keep_$j",
                provenance = "BOOT",
                restoreEpoch = 2L
            )
            assertTrue(DirectBootDeliveryLedger.appendRecord(deContext, v2Boot) is DeliveryAppendResult.Appended)
            expectedV2Boot2 += v2Boot
        }

        val res2 = DirectBootUnlockReceiver.runUnlockedRecovery(ceContext, deContext, ceContext, database)
        assertTrue("Mixed unproven 14+2 recovery must succeed (got $res2)", res2 is DirectBootEventConsumerEngine.ConsumerExecutionResult.Success)
        assertEquals(2, (res2 as DirectBootEventConsumerEngine.ConsumerExecutionResult.Success).processedCount)
        assertEquals(0, res2.receiptsCommitted)
        val after2 = DirectBootDeliveryLedger.readUnacknowledgedRecords(deContext) as? LedgerStorageState.ValidWithRecords
        assertNotNull("Unproven legacy + V2 BOOT records must remain in DeliveryLedger", after2)
        assertEquals(16, after2!!.records.size)
        assertEquals(expectedUnproven14 + expectedV2Boot2, after2.records)
        val ceAfter2 = DirectBootCeTakeoverStore.inspectStorageState(ceContext) as? CeTakeoverStorageState.ValidWithRecords
        assertNotNull("V2 BOOT records must hand off to CE while legacy records are excluded", ceAfter2)
        assertEquals(2, ceAfter2!!.records.size)
        assertTrue(ceAfter2.records.all { it.alarmId in 6201L..6202L })

        // Scenario 3: Selective retirement with positive terminal proof (12 TERMINAL claims + 1 Room AlarmEvent)
        //             while preserving separate UNKNOWN occurrence of same alarmId and 2 V2 BOOT records
        DirectBootDeliveryLedger.resetSeamsForTesting()
        DirectBootCeTakeoverStore.clear(ceContext)
        dePrefs().edit().clear().commit()
        val gatedClaims = mutableListOf<LegacyClaimRecord>()
        val unlockedClaims = mutableListOf<LegacyClaimRecord>()
        val retiredRecordIds = mutableSetOf<String>()

        for (i in 1..12) {
            val alarmId = 6300L + i
            val trig = baseTime + 3_000_000L + (i * 60_000L)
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
            retiredRecordIds += rec.recordId
            val claim = LegacyClaimRecord(
                alarmId = alarmId,
                scheduledAt = trig,
                refireCount = 0,
                source = LegacyClaimSource.ALARM_RECEIVER,
                claimNonce = "term-nonce-$i",
                processSessionToken = "proc-r2b",
                bootCount = 12L,
                state = LegacyClaimState.TERMINAL,
                terminalOutcome = LegacyTerminalOutcome.CONSUMED_DISMISSED,
                migratedFromLedgerRecordId = rec.recordId
            )
            if (i <= 6) gatedClaims += claim else unlockedClaims += claim
        }

        // Occurrence 1 of alarmId=6313 has positive Room AlarmEvent terminal proof (claim already retired)
        val trig6313Proven = baseTime + 4_000_000L
        val rec6313Proven = DirectBootDeliveryRecord.createNormal(
            alarmId = 6313L,
            triggerTime = trig6313Proven,
            deliveredAt = trig6313Proven + 10L,
            generation = 1,
            instanceToken = "legacy_claim_6313_1",
            provenance = DirectBootDeliveryRecord.PROVENANCE_LEGACY_DELIVERY,
            restoreEpoch = 1L
        )
        assertTrue(DirectBootDeliveryLedger.appendRecord(deContext, rec6313Proven) is DeliveryAppendResult.Appended)
        retiredRecordIds += rec6313Proven.recordId
        database.alarmEventDao().insert(
            AlarmEvent(
                alarmId = 6313L,
                alarmLabel = "Legacy 6313",
                scheduledTime = trig6313Proven,
                firedAt = trig6313Proven + 5L,
                action = AlarmEvent.ACTION_DISMISSED,
                actionAt = trig6313Proven + 5_000L,
                dayOfWeek = 1
            )
        )

        // Separate occurrence of SAME alarmId=6313 has UNKNOWN claim -> must NOT be retired
        val trig6313Unknown = baseTime + 4_120_000L
        val rec6313Unknown = DirectBootDeliveryRecord.createNormal(
            alarmId = 6313L,
            triggerTime = trig6313Unknown,
            deliveredAt = trig6313Unknown + 10L,
            generation = 1,
            instanceToken = "legacy_claim_6313_2",
            provenance = DirectBootDeliveryRecord.PROVENANCE_LEGACY_DELIVERY,
            restoreEpoch = 1L
        )
        assertTrue(DirectBootDeliveryLedger.appendRecord(deContext, rec6313Unknown) is DeliveryAppendResult.Appended)
        unlockedClaims += LegacyClaimRecord(
            alarmId = 6313L,
            scheduledAt = trig6313Unknown,
            refireCount = 0,
            source = LegacyClaimSource.ALARM_RECEIVER,
            claimNonce = "unk-nonce-6313-2",
            processSessionToken = "proc-r2b",
            bootCount = 12L,
            state = LegacyClaimState.UNKNOWN
        )

        assertTrue(
            dePrefs().edit()
                .putString(DirectBootLegacyClaimStore.KEY_LEGACY_CLAIM_STORE_PAYLOAD, DirectBootLegacyClaimStore.serializeRecordsToJson(gatedClaims))
                .putString(KEY_UNLOCKED_LEGACY_CLAIM, DirectBootLegacyClaimStore.serializeRecordsToJson(unlockedClaims))
                .commit()
        )

        val expectedKeptV2 = mutableListOf<DirectBootDeliveryRecord>()
        for (j in 1..2) {
            val v2Boot = DirectBootDeliveryRecord.createNormal(
                alarmId = 6400L + j,
                triggerTime = baseTime + 5_000_000L + (j * 60_000L),
                deliveredAt = baseTime + 5_000_000L + (j * 60_000L) + 10L,
                generation = 1,
                instanceToken = "v2_boot_keep_s3_$j",
                provenance = "BOOT",
                restoreEpoch = 2L
            )
            assertTrue(DirectBootDeliveryLedger.appendRecord(deContext, v2Boot) is DeliveryAppendResult.Appended)
            expectedKeptV2 += v2Boot
        }

        val res3 = DirectBootUnlockReceiver.runUnlockedRecovery(ceContext, deContext, ceContext, database)
        assertTrue("Proven terminal recovery must succeed (got $res3)", res3 is DirectBootEventConsumerEngine.ConsumerExecutionResult.Success)
        assertEquals(2, (res3 as DirectBootEventConsumerEngine.ConsumerExecutionResult.Success).processedCount)
        assertEquals(0, res3.receiptsCommitted)

        val after3 = DirectBootDeliveryLedger.readUnacknowledgedRecords(deContext) as? LedgerStorageState.ValidWithRecords
        assertNotNull("UNKNOWN occurrence + 2 V2 BOOT records must remain in DeliveryLedger", after3)
        assertEquals(3, after3!!.records.size)
        assertTrue("All 13 proven terminal occurrences must be retired", after3.records.none { it.recordId in retiredRecordIds })
        assertTrue("UNKNOWN separate occurrence must be preserved exact", after3.records.any { it == rec6313Unknown })
        assertTrue("Both V2 BOOT records must be preserved unchanged", expectedKeptV2.all { v2 -> after3.records.any { it == v2 } })
        val ceAfter3 = DirectBootCeTakeoverStore.inspectStorageState(ceContext) as? CeTakeoverStorageState.ValidWithRecords
        assertNotNull("V2 BOOT records must hand off to CE while legacy records are excluded", ceAfter3)
        assertEquals(2, ceAfter3!!.records.size)
        assertTrue(ceAfter3.records.all { it.alarmId in 6401L..6402L })
        for (id in 6301L..6313L) {
            assertTrue("Must NOT forge Room 38 receipt for legacy alarm $id", database.directBootOccurrenceReceiptDao().findByAlarmId(id).isEmpty())
        }
    }

    // =========================================================================
    // r2b07: CE PROVENANCE_LEGACY_DELIVERY exclusion & orphan recovery:
    //        retain unproven/Active/UNKNOWN & V2 CE Takeover; release only proven
    //        terminal Legacy without forging Room 38 or destroying next occurrence
    // =========================================================================
    @Test
    fun r2b07_ceOrphanCleanup_retainsUnprovenActiveUnknownAndV2_releasesOnlyProvenTerminalWithoutForgingRoom38() = runBlocking {
        // Case 1: Unproven, Active, and UNKNOWN Legacy CE records retained;
        //         fresh DE Legacy excluded from handoff; V2 BOOT consumed & V2 CE Takeover preserved
        val trig7001 = baseTime + 700_000L
        val bareLegacy = DirectBootDeliveryRecord.createNormal(
            alarmId = 7001L,
            triggerTime = trig7001,
            deliveredAt = trig7001 + 10L,
            generation = 1,
            instanceToken = "legacy_claim_7001",
            provenance = DirectBootDeliveryRecord.PROVENANCE_LEGACY_DELIVERY,
            restoreEpoch = 1L
        )
        assertTrue(DirectBootDeliveryLedger.appendRecord(deContext, bareLegacy) is DeliveryAppendResult.Appended)
        assertTrue(DirectBootCeTakeoverStore.recordDelivered(ceContext, bareLegacy, trig7001 + 20L) is CeTakeoverIntakeResult.RecordedConfirmed)

        val trig7004 = baseTime + 740_000L
        val activeLegacy = DirectBootDeliveryRecord.createNormal(
            alarmId = 7004L,
            triggerTime = trig7004,
            deliveredAt = trig7004 + 10L,
            generation = 1,
            instanceToken = "legacy_claim_7004",
            provenance = DirectBootDeliveryRecord.PROVENANCE_LEGACY_DELIVERY,
            restoreEpoch = 1L
        )
        assertTrue(DirectBootDeliveryLedger.appendRecord(deContext, activeLegacy) is DeliveryAppendResult.Appended)
        assertTrue(DirectBootCeTakeoverStore.recordDelivered(ceContext, activeLegacy, trig7004 + 20L) is CeTakeoverIntakeResult.RecordedConfirmed)

        val trig7005 = baseTime + 750_000L
        val unknownLegacy = DirectBootDeliveryRecord.createNormal(
            alarmId = 7005L,
            triggerTime = trig7005,
            deliveredAt = trig7005 + 10L,
            generation = 1,
            instanceToken = "legacy_claim_7005",
            provenance = DirectBootDeliveryRecord.PROVENANCE_LEGACY_DELIVERY,
            restoreEpoch = 1L
        )
        assertTrue(DirectBootDeliveryLedger.appendRecord(deContext, unknownLegacy) is DeliveryAppendResult.Appended)
        assertTrue(DirectBootCeTakeoverStore.recordDelivered(ceContext, unknownLegacy, trig7005 + 20L) is CeTakeoverIntakeResult.RecordedConfirmed)

        assertTrue(
            dePrefs().edit()
                .putString(
                    DirectBootLegacyClaimStore.KEY_LEGACY_CLAIM_STORE_PAYLOAD,
                    DirectBootLegacyClaimStore.serializeRecordsToJson(
                        listOf(
                            LegacyClaimRecord(
                                alarmId = 7004L,
                                scheduledAt = trig7004,
                                refireCount = 0,
                                source = LegacyClaimSource.ALARM_RECEIVER,
                                claimNonce = "active-nonce-7004",
                                processSessionToken = "proc-r2b",
                                bootCount = 12L,
                                state = LegacyClaimState.OUTPUT_OBSERVED
                            )
                        )
                    )
                )
                .putString(
                    KEY_UNLOCKED_LEGACY_CLAIM,
                    DirectBootLegacyClaimStore.serializeRecordsToJson(
                        listOf(
                            LegacyClaimRecord(
                                alarmId = 7005L,
                                scheduledAt = trig7005,
                                refireCount = 0,
                                source = LegacyClaimSource.ALARM_RECEIVER,
                                claimNonce = "unknown-nonce-7005",
                                processSessionToken = "proc-old",
                                bootCount = 11L,
                                state = LegacyClaimState.UNKNOWN
                            )
                        )
                    )
                )
                .commit()
        )

        // Legitimate V2 BOOT DE + Witness -> handed off to CE and consumed into Room 38 ACX_RECEIPT_V2
        val trig7002 = baseTime + 800_000L
        val v2De = DirectBootDeliveryRecord.createNormal(
            alarmId = 7002L,
            triggerTime = trig7002,
            deliveredAt = trig7002 + 10L,
            generation = 1,
            instanceToken = "v2_boot_7002",
            provenance = "BOOT",
            restoreEpoch = 2L
        )
        val v2Witness = DirectBootFiredWitnessRecord.createNormal(
            alarmId = 7002L,
            triggerTime = trig7002,
            generation = 1,
            instanceToken = "v2_boot_7002",
            restoreEpoch = 2L,
            deliveryMode = DirectBootFiredWitnessRecord.MODE_SOUND_AND_VIBRATION,
            deliveryOutcome = DirectBootFiredWitnessRecord.OUTCOME_OUTPUT_START_ACCEPTED,
            observedAtEpochMs = trig7002 + 15L
        )
        assertTrue(DirectBootDeliveryLedger.appendRecord(deContext, v2De) is DeliveryAppendResult.Appended)
        assertTrue(DirectBootFiredWitnessLedger.appendWitness(deContext, v2Witness) is WitnessAppendResult.Appended)

        // Legitimate pending V2 BOOT record already in CE (deferred pending witness) -> must be preserved in CE
        val trig7006 = baseTime + 860_000L
        val v2CePending = DirectBootDeliveryRecord.createNormal(
            alarmId = 7006L,
            triggerTime = trig7006,
            deliveredAt = trig7006 + 10L,
            generation = 1,
            instanceToken = "v2_boot_ce_pending_7006",
            provenance = "BOOT",
            restoreEpoch = 2L
        )
        assertTrue(DirectBootCeTakeoverStore.recordDelivered(ceContext, v2CePending, trig7006 + 20L) is CeTakeoverIntakeResult.RecordedConfirmed)

        // Fresh DE PROVENANCE_LEGACY_DELIVERY record (7003) -> must NOT enter CE during handoff
        val trig7003 = baseTime + 900_000L
        val legacyDeOnly = DirectBootDeliveryRecord.createNormal(
            alarmId = 7003L,
            triggerTime = trig7003,
            deliveredAt = trig7003 + 10L,
            generation = 1,
            instanceToken = "legacy_claim_7003",
            provenance = DirectBootDeliveryRecord.PROVENANCE_LEGACY_DELIVERY,
            restoreEpoch = 1L
        )
        assertTrue(DirectBootDeliveryLedger.appendRecord(deContext, legacyDeOnly) is DeliveryAppendResult.Appended)

        val recoveryRes1 = DirectBootUnlockReceiver.runUnlockedRecovery(ceContext, deContext, ceContext, database)
        assertTrue("Unlock recovery must succeed cleanly (got $recoveryRes1)", recoveryRes1 is DirectBootEventConsumerEngine.ConsumerExecutionResult.Success)

        val ceAfter1 = DirectBootCeTakeoverStore.inspectStorageState(ceContext) as? CeTakeoverStorageState.ValidWithRecords
        assertNotNull("Unproven, Active, UNKNOWN Legacy CE records and pending V2 CE takeover must remain", ceAfter1)
        assertEquals(4, ceAfter1!!.records.size)
        assertTrue("Bare unproven 7001 must remain in CE", ceAfter1.records.any { it.alarmId == 7001L && it.triggerTime == trig7001 })
        assertTrue("Active claim 7004 must remain in CE", ceAfter1.records.any { it.alarmId == 7004L && it.triggerTime == trig7004 })
        assertTrue("UNKNOWN claim 7005 must remain in CE", ceAfter1.records.any { it.alarmId == 7005L && it.triggerTime == trig7005 })
        assertTrue("Legitimate V2 CE Takeover 7006 must remain preserved", ceAfter1.records.any { it.alarmId == 7006L && it.triggerTime == trig7006 })
        assertFalse("Fresh DE Legacy 7003 must NOT enter CE during handoff", ceAfter1.records.any { it.alarmId == 7003L })
        assertFalse("Consumed V2 7002 must be released from CE", ceAfter1.records.any { it.alarmId == 7002L })

        val deAfter1 = DirectBootDeliveryLedger.readUnacknowledgedRecords(deContext) as? LedgerStorageState.ValidWithRecords
        assertNotNull(deAfter1)
        assertTrue("Bare/Active/UNKNOWN/fresh DE Legacy records must remain in DE", listOf(7001L, 7003L, 7004L, 7005L).all { id -> deAfter1!!.records.any { it.alarmId == id } })
        assertFalse("Consumed V2 7002 must be retired from DE", deAfter1!!.records.any { it.alarmId == 7002L })
        assertTrue("hasPendingTakeoverRecords must remain true when unproven/V2-pending CE records remain", DirectBootUnlockReceiver.hasPendingTakeoverRecords(deContext, ceContext))

        // Must NOT forge Room 38 receipt for any Legacy record; only V2 7002 gets ACX_RECEIPT_V2
        for (legacyId in listOf(7001L, 7003L, 7004L, 7005L)) {
            assertTrue("Must NOT forge Room 38 receipt for $legacyId", database.directBootOccurrenceReceiptDao().findByAlarmId(legacyId).isEmpty())
        }
        val receipt7002 = database.directBootOccurrenceReceiptDao().findByAlarmId(7002L).single()
        assertEquals("CONSUMED_DELIVERED", receipt7002.consumerOutcome)
        assertEquals(
            DirectBootEventConsumerEngine.calculateCanonicalPayloadHashV2(
                sourceRecordId = v2De.recordId,
                recordType = "DELIVERED",
                alarmId = 7002L,
                triggerTime = trig7002,
                eventTimestamp = v2De.deliveredAt,
                generation = 1,
                instanceToken = "v2_boot_7002",
                restoreEpoch = 2L,
                metadataString = "BOOT"
            ),
            receipt7002.sourcePayloadHash
        )

        // Case 2: Proven TERMINAL Claim & Room AlarmEvent release ONLY matching occurrence,
        //         preserving subsequent occurrence of same alarmId and committing V2 BOOT Room 38
        clearAllStorageAndSeams()

        val trig7101Proven = baseTime + 1_000_000L
        val trig7101Next = baseTime + 1_120_000L
        val rec7101Proven = DirectBootDeliveryRecord.createNormal(
            alarmId = 7101L,
            triggerTime = trig7101Proven,
            deliveredAt = trig7101Proven + 10L,
            generation = 1,
            instanceToken = "legacy_claim_7101_1",
            provenance = DirectBootDeliveryRecord.PROVENANCE_LEGACY_DELIVERY,
            restoreEpoch = 1L
        )
        val rec7101Next = DirectBootDeliveryRecord.createNormal(
            alarmId = 7101L,
            triggerTime = trig7101Next,
            deliveredAt = trig7101Next + 10L,
            generation = 1,
            instanceToken = "legacy_claim_7101_2",
            provenance = DirectBootDeliveryRecord.PROVENANCE_LEGACY_DELIVERY,
            restoreEpoch = 1L
        )
        assertTrue(DirectBootDeliveryLedger.appendRecord(deContext, rec7101Proven) is DeliveryAppendResult.Appended)
        assertTrue(DirectBootDeliveryLedger.appendRecord(deContext, rec7101Next) is DeliveryAppendResult.Appended)
        assertTrue(DirectBootCeTakeoverStore.recordDelivered(ceContext, rec7101Proven, trig7101Proven + 20L) is CeTakeoverIntakeResult.RecordedConfirmed)
        assertTrue(DirectBootCeTakeoverStore.recordDelivered(ceContext, rec7101Next, trig7101Next + 20L) is CeTakeoverIntakeResult.RecordedConfirmed)

        assertTrue(
            dePrefs().edit()
                .putString(
                    DirectBootLegacyClaimStore.KEY_LEGACY_CLAIM_STORE_PAYLOAD,
                    DirectBootLegacyClaimStore.serializeRecordsToJson(
                        listOf(
                            LegacyClaimRecord(
                                alarmId = 7101L,
                                scheduledAt = trig7101Proven,
                                refireCount = 0,
                                source = LegacyClaimSource.ALARM_RECEIVER,
                                claimNonce = "term-nonce-7101-1",
                                processSessionToken = "proc-r2b",
                                bootCount = 12L,
                                state = LegacyClaimState.TERMINAL,
                                terminalOutcome = LegacyTerminalOutcome.CONSUMED_DISMISSED,
                                migratedFromLedgerRecordId = rec7101Proven.recordId
                            )
                        )
                    )
                )
                .commit()
        )

        val trig7102Proven = baseTime + 1_200_000L
        val rec7102Proven = DirectBootDeliveryRecord.createNormal(
            alarmId = 7102L,
            triggerTime = trig7102Proven,
            deliveredAt = trig7102Proven + 10L,
            generation = 1,
            instanceToken = "legacy_claim_7102",
            provenance = DirectBootDeliveryRecord.PROVENANCE_LEGACY_DELIVERY,
            restoreEpoch = 1L
        )
        assertTrue(DirectBootDeliveryLedger.appendRecord(deContext, rec7102Proven) is DeliveryAppendResult.Appended)
        assertTrue(DirectBootCeTakeoverStore.recordDelivered(ceContext, rec7102Proven, trig7102Proven + 20L) is CeTakeoverIntakeResult.RecordedConfirmed)
        database.alarmEventDao().insert(
            AlarmEvent(
                alarmId = 7102L,
                alarmLabel = "Legacy 7102",
                scheduledTime = trig7102Proven,
                firedAt = trig7102Proven + 5L,
                action = AlarmEvent.ACTION_DISMISSED,
                actionAt = trig7102Proven + 5_000L,
                dayOfWeek = 1
            )
        )

        val trig7103V2 = baseTime + 1_300_000L
        val v2De7103 = DirectBootDeliveryRecord.createNormal(
            alarmId = 7103L,
            triggerTime = trig7103V2,
            deliveredAt = trig7103V2 + 10L,
            generation = 1,
            instanceToken = "v2_boot_7103",
            provenance = "BOOT",
            restoreEpoch = 2L
        )
        val v2Witness7103 = DirectBootFiredWitnessRecord.createNormal(
            alarmId = 7103L,
            triggerTime = trig7103V2,
            generation = 1,
            instanceToken = "v2_boot_7103",
            restoreEpoch = 2L,
            deliveryMode = DirectBootFiredWitnessRecord.MODE_SOUND_AND_VIBRATION,
            deliveryOutcome = DirectBootFiredWitnessRecord.OUTCOME_OUTPUT_START_ACCEPTED,
            observedAtEpochMs = trig7103V2 + 15L
        )
        assertTrue(DirectBootDeliveryLedger.appendRecord(deContext, v2De7103) is DeliveryAppendResult.Appended)
        assertTrue(DirectBootFiredWitnessLedger.appendWitness(deContext, v2Witness7103) is WitnessAppendResult.Appended)

        val recoveryRes2 = DirectBootUnlockReceiver.runUnlockedRecovery(ceContext, deContext, ceContext, database)
        assertTrue("Proven terminal CE orphan release must succeed (got $recoveryRes2)", recoveryRes2 is DirectBootEventConsumerEngine.ConsumerExecutionResult.Success)

        val ceAfter2 = DirectBootCeTakeoverStore.inspectStorageState(ceContext) as? CeTakeoverStorageState.ValidWithRecords
        assertNotNull("Subsequent occurrence (7101, trig7101Next) must remain in CE", ceAfter2)
        assertEquals(1, ceAfter2!!.records.size)
        assertEquals(7101L, ceAfter2.records.single().alarmId)
        assertEquals(trig7101Next, ceAfter2.records.single().triggerTime)

        val deAfter2 = DirectBootDeliveryLedger.readUnacknowledgedRecords(deContext) as? LedgerStorageState.ValidWithRecords
        assertNotNull("Subsequent occurrence (7101, trig7101Next) must remain in DE", deAfter2)
        assertEquals(listOf(rec7101Next), deAfter2!!.records)

        assertTrue("Must NOT forge Room 38 receipt for proven legacy 7101", database.directBootOccurrenceReceiptDao().findByAlarmId(7101L).isEmpty())
        assertTrue("Must NOT forge Room 38 receipt for proven legacy 7102", database.directBootOccurrenceReceiptDao().findByAlarmId(7102L).isEmpty())
        assertEquals("V2 BOOT 7103 must commit authentic Room 38 receipt", 1, database.directBootOccurrenceReceiptDao().findByAlarmId(7103L).size)
    }

    // =========================================================================
    // r2b08: Corrupt & UnsupportedSchema fail-closed preserving exact raw bytes
    // =========================================================================
    @Test
    fun r2b08_corruptAndUnsupportedSchema_failClosedAcrossAllStoresPreservingRawBytes() = runBlocking {
        val corruptJson = "{broken_json"
        val futureSchemaJson = """{"schemaVersion":99,"records":[]}"""
        val (spyCtx, startedIntents) = spyServiceStartContext()

        // 1. Corrupt unlocked legacy claim store -> AlarmReceiver & V2 Authorizer/Engines fail closed, raw bytes preserved
        dePrefs().edit().putString(KEY_UNLOCKED_LEGACY_CLAIM, corruptJson).commit()
        AlarmReceiver().onReceive(spyCtx, Intent("com.sysadmindoc.alarmclock.ALARM_FIRED").apply {
            putExtra(AlarmScheduler.EXTRA_ALARM_ID, 8001L)
            putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, baseTime + 60_000L)
        })
        assertEquals(0, startedIntents.size)
        val item8001 = seedV2QueueItem(8001L, baseTime + 60_000L)
        val id8001 = DirectBootV2NormalIntentIdentity.fromQueueItem(item8001)
        assertTrue(DirectBootDeliveryAuthorizer().preQualify(deContext, id8001, baseTime + 60_000L) is DeliveryPrequalificationResult.StorageUnverifiable)
        assertTrue(
            DirectBootDeliveryTransitionEngine.transitionNormal(
                deContext,
                FiredOccurrenceIdentity(DirectBootDeliveryRecord.KIND_NORMAL, 8001L, baseTime + 60_000L, 1, item8001.instanceToken, 2L, "BOOT"),
                baseTime + 60_005L
            ) is DeliveryTransitionResult.Rejected
        )
        assertTrue(
            DirectBootMissedTransitionEngine.transitionMissed(
                deContext,
                id8001,
                baseTime + 180_000L,
                defaultOverdueFacts(),
                defaultOverdueProvenance()
            ) is MissedTransitionResult.Rejected
        )
        assertEquals(corruptJson, dePrefs().getString(KEY_UNLOCKED_LEGACY_CLAIM, null))

        // 2. UnsupportedSchema in gated legacy claim store -> V2 Authorizer & UnlockRecovery fail closed, raw bytes preserved
        dePrefs().edit().clear().commit()
        DirectBootAlarmCache.clearQueue(deContext)
        dePrefs().edit().putString(DirectBootLegacyClaimStore.KEY_LEGACY_CLAIM_STORE_PAYLOAD, futureSchemaJson).commit()
        val item8002 = seedV2QueueItem(8002L, baseTime + 120_000L)
        val id8002 = DirectBootV2NormalIntentIdentity.fromQueueItem(item8002)
        assertTrue(DirectBootDeliveryAuthorizer().preQualify(deContext, id8002, baseTime + 120_000L) is DeliveryPrequalificationResult.StorageUnverifiable)
        val recRes = DirectBootUnlockReceiver.runUnlockedRecovery(ceContext, deContext, ceContext, database)
        assertFalse("Unlock recovery must fail closed on unsupported legacy claim schema", recRes is DirectBootEventConsumerEngine.ConsumerExecutionResult.Success)
        assertEquals(futureSchemaJson, dePrefs().getString(DirectBootLegacyClaimStore.KEY_LEGACY_CLAIM_STORE_PAYLOAD, null))

        // 3. Corrupt DirectBootDeliveryLedger -> UnlockRecovery & AlarmReceiver fail closed, raw bytes preserved
        dePrefs().edit().clear().commit()
        dePrefs().edit().putString(DirectBootDeliveryLedger.KEY_DELIVERY_LEDGER_PAYLOAD, corruptJson).commit()
        AlarmReceiver().onReceive(spyCtx, Intent("com.sysadmindoc.alarmclock.ALARM_FIRED").apply {
            putExtra(AlarmScheduler.EXTRA_ALARM_ID, 8003L)
            putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, baseTime + 180_000L)
        })
        assertEquals(0, startedIntents.size)
        val recCorruptLedger = DirectBootUnlockReceiver.runUnlockedRecovery(ceContext, deContext, ceContext, database)
        assertFalse("Unlock recovery must fail closed on corrupt DeliveryLedger", recCorruptLedger is DirectBootEventConsumerEngine.ConsumerExecutionResult.Success)
        assertEquals(corruptJson, dePrefs().getString(DirectBootDeliveryLedger.KEY_DELIVERY_LEDGER_PAYLOAD, null))

        // 4. Corrupt CeTakeoverStore -> UnlockRecovery fails closed, raw bytes preserved
        dePrefs().edit().clear().commit()
        val cePrefs = ceContext.getSharedPreferences(DirectBootCeTakeoverStore.PREFS_NAME, Context.MODE_PRIVATE)
        cePrefs.edit()
            .putString(DirectBootCeTakeoverStore.KEY_CE_TAKEOVER_PAYLOAD, corruptJson)
            .commit()
        val recCorruptCe = DirectBootUnlockReceiver.runUnlockedRecovery(ceContext, deContext, ceContext, database)
        assertFalse("Unlock recovery must fail closed on corrupt CE store", recCorruptCe is DirectBootEventConsumerEngine.ConsumerExecutionResult.Success)
        assertEquals(
            corruptJson,
            cePrefs.getString(DirectBootCeTakeoverStore.KEY_CE_TAKEOVER_PAYLOAD, null)
        )
    }
}
