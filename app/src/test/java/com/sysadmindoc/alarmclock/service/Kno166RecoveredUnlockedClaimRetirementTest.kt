package com.sysadmindoc.alarmclock.service

import android.Manifest
import android.app.AlarmManager
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.UserManager
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import androidx.work.workDataOf
import com.sysadmindoc.alarmclock.AlarmClockApp
import com.sysadmindoc.alarmclock.data.backup.RestoreJournalCoordinator
import com.sysadmindoc.alarmclock.data.local.AlarmDatabase
import com.sysadmindoc.alarmclock.data.local.DurableOperationIntentDao
import com.sysadmindoc.alarmclock.data.local.IssuedOccurrenceDao
import com.sysadmindoc.alarmclock.data.local.entity.AlarmAdmissionTombstoneEntity
import com.sysadmindoc.alarmclock.data.local.entity.AlarmConfigurationSnapshot
import com.sysadmindoc.alarmclock.data.local.entity.AlarmSessionEntity
import com.sysadmindoc.alarmclock.data.local.entity.IssuedOccurrence
import com.sysadmindoc.alarmclock.data.local.entity.ScheduleAuthorityMeta
import com.sysadmindoc.alarmclock.data.local.entity.UnlockedClaimBindingEntry
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.data.preferences.AppSettings
import com.sysadmindoc.alarmclock.data.preferences.PreferencesManager
import com.sysadmindoc.alarmclock.data.repository.AlarmEventRepository
import com.sysadmindoc.alarmclock.data.repository.AlarmIncidentRepository
import com.sysadmindoc.alarmclock.data.repository.AlarmRepository
import com.sysadmindoc.alarmclock.data.repository.AlarmSessionRepository
import com.sysadmindoc.alarmclock.data.repository.HolidayRepository
import com.sysadmindoc.alarmclock.data.repository.WeatherRepository
import com.sysadmindoc.alarmclock.directboot.ActiveOwnerSession
import com.sysadmindoc.alarmclock.directboot.DirectBootAlarmCache
import com.sysadmindoc.alarmclock.directboot.DirectBootDeliveryLedger
import com.sysadmindoc.alarmclock.directboot.DirectBootDeliveryRecord
import com.sysadmindoc.alarmclock.directboot.DirectBootDurableOwner
import com.sysadmindoc.alarmclock.directboot.DirectBootDurableOwnerStore
import com.sysadmindoc.alarmclock.directboot.DirectBootFiredWitnessLedger
import com.sysadmindoc.alarmclock.directboot.DirectBootLegacyClaimStore
import com.sysadmindoc.alarmclock.directboot.LegacyClaimRecord
import com.sysadmindoc.alarmclock.directboot.LegacyClaimSource
import com.sysadmindoc.alarmclock.directboot.LegacyClaimState
import com.sysadmindoc.alarmclock.directboot.LegacyClaimStorageState
import com.sysadmindoc.alarmclock.directboot.LegacyClaimWriteResult
import com.sysadmindoc.alarmclock.directboot.LedgerStorageState
import com.sysadmindoc.alarmclock.directboot.OutputOccurrenceKey
import com.sysadmindoc.alarmclock.directboot.OwnerState
import com.sysadmindoc.alarmclock.directboot.OwnerWriteResult
import com.sysadmindoc.alarmclock.directboot.QueueStorageState
import com.sysadmindoc.alarmclock.directboot.UnlockedNormalReserveResult
import com.sysadmindoc.alarmclock.directboot.outputauthority.SharedOutputAuthorityGate
import com.sysadmindoc.alarmclock.domain.AlarmScheduler
import com.sysadmindoc.alarmclock.domain.NextAlarmCalculator
import com.sysadmindoc.alarmclock.domain.ProductionSchedulingRouteAuthority
import com.sysadmindoc.alarmclock.domain.QuickAlarmScheduler
import com.sysadmindoc.alarmclock.domain.ScheduleAuthorityOwner
import com.sysadmindoc.alarmclock.domain.session.AlarmSessionInactiveAdapter
import com.sysadmindoc.alarmclock.domain.session.AlarmSessionRuntimeBridge
import com.sysadmindoc.alarmclock.domain.session.AlarmSessionState
import com.sysadmindoc.alarmclock.domain.session.AlarmSessionTransitionEngine
import com.sysadmindoc.alarmclock.domain.session.BridgeStartRequest
import com.sysadmindoc.alarmclock.domain.session.CanonicalBridgeResolution
import com.sysadmindoc.alarmclock.domain.session.LifoForegroundElectionResult
import com.sysadmindoc.alarmclock.domain.session.SessionBridgeOutcome
import com.sysadmindoc.alarmclock.domain.session.SessionRuntimeBridgeAuthority
import com.sysadmindoc.alarmclock.domain.session.SessionTransitionOutcome
import com.sysadmindoc.alarmclock.receiver.SnoozeCountdownReceiver
import com.sysadmindoc.alarmclock.worker.BootRescheduleWorker
import com.sysadmindoc.alarmclock.worker.WakeConfirmOccurrenceStore
import com.sysadmindoc.alarmclock.worker.WakeConfirmWorker
import dagger.hilt.android.EntryPointAccessors
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class Kno166RecoveredUnlockedClaimRetirementTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var deContext: Context
    private lateinit var app: Application
    private lateinit var dbFile: java.io.File
    private lateinit var db: AlarmDatabase
    private lateinit var alarmRepository: AlarmRepository
    private lateinit var sessionRepository: AlarmSessionRepository
    private lateinit var issuedOccurrenceDao: IssuedOccurrenceDao
    private lateinit var durableIntentDao: DurableOperationIntentDao
    private lateinit var incidentRepository: AlarmIncidentRepository
    private lateinit var eventRepository: AlarmEventRepository

    private lateinit var activeAuthority: SessionRuntimeBridgeAuthority
    private lateinit var activeBridge: AlarmSessionRuntimeBridge

    private val createdAlarmIds = mutableListOf<Long>()
    private val baseWallMs = 1_850_000_000_000L
    private val baseElapsedMs = 800_000L
    private val baseBootCount = 17L

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        deContext = context.createDeviceProtectedStorageContext()
        app = context.applicationContext as Application
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(context.getSystemService(UserManager::class.java)).setUserUnlocked(true)
        ShadowAlarmManager.setCanScheduleExactAlarms(true)

        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration.Builder()
                .setExecutor(SynchronousExecutor())
                .setTaskExecutor(SynchronousExecutor())
                .build()
        )

        mockkObject(SnoozeCountdownReceiver.Companion)
        every { SnoozeCountdownReceiver.schedule(any(), any(), any()) } returns Unit
        every { SnoozeCountdownReceiver.schedule(any(), any(), any(), any(), any(), any()) } returns Unit
        every { SnoozeCountdownReceiver.cancel(any()) } returns Unit
        every { SnoozeCountdownReceiver.cancel(any(), any(), any()) } returns Unit

        dbFile = tempFolder.newFile("kno166_recovered_claim_retirement.db")
        db = androidx.room.Room.databaseBuilder(context, AlarmDatabase::class.java, dbFile.absolutePath)
            .allowMainThreadQueries()
            .setJournalMode(androidx.room.RoomDatabase.JournalMode.TRUNCATE)
            .build()
        alarmRepository = AlarmRepository(db, db.alarmDao(), db.alarmGroupDao())
        sessionRepository = AlarmSessionRepository(db.alarmSessionDao())
        issuedOccurrenceDao = db.issuedOccurrenceDao()
        durableIntentDao = db.durableOperationIntentDao()
        incidentRepository = AlarmIncidentRepository(db.alarmIncidentEventDao(), context)
        eventRepository = AlarmEventRepository(db.alarmEventDao())

        activeAuthority = SessionRuntimeBridgeAuthority.createTestActiveAuthority()
        activeBridge = AlarmSessionRuntimeBridge(
            authority = activeAuthority,
            repository = sessionRepository,
            transitionEngine = AlarmSessionTransitionEngine(sessionRepository),
            inactiveAdapter = AlarmSessionInactiveAdapter,
            issuedOccurrenceDao = issuedOccurrenceDao,
            durableOperationIntentDao = durableIntentDao,
            alarmDao = db.alarmDao(),
            scheduleAuthorityDao = db.scheduleAuthorityDao()
        )

        (app as? AlarmClockApp)?.onTerminate()
        context.getSharedPreferences("app_prefs", Context.MODE_PRIVATE)
            .edit()
            .putBoolean("default_alarm_seeded", true)
            .commit()
        clearDeStores()
        clearAllCanonicalTables()
        db.openHelper.writableDatabase.execSQL("DELETE FROM alarms")
        clearScheduledAlarms()
        WakeConfirmOccurrenceStore.resetSeamsForTesting()
        AlarmService.activeAlarm.set(null)
        AlarmService.activeCanonicalEnvelope.value = null
        AlarmService.clearUiGuardsForTesting()
        AlarmServiceCallbackPolicy.defaultTracker.resetState()
        AlarmFullScreenFallback.clearForTesting()
        ShadowLooper.idleMainLooper()
        drainStartedIntents()
    }

    @After
    fun tearDown() {
        ShadowLooper.idleMainLooper()
        createdAlarmIds.forEach { alarmId ->
            AlarmRuntimeState.clear(context, alarmId)
            db.openHelper.writableDatabase.execSQL("DELETE FROM alarms WHERE id = ?", arrayOf(alarmId))
            db.openHelper.writableDatabase.execSQL("DELETE FROM alarm_events WHERE alarmId = ?", arrayOf(alarmId))
            db.openHelper.writableDatabase.execSQL("DELETE FROM alarm_incident_events WHERE alarmId = ?", arrayOf(alarmId))
        }
        createdAlarmIds.clear()
        clearDeStores()
        clearAllCanonicalTables()
        clearScheduledAlarms()
        WakeConfirmOccurrenceStore.resetSeamsForTesting()
        AlarmService.activeAlarm.set(null)
        AlarmService.activeCanonicalEnvelope.value = null
        AlarmService.clearUiGuardsForTesting()
        AlarmServiceCallbackPolicy.defaultTracker.resetState()
        AlarmFullScreenFallback.clearForTesting()
        context.getSystemService(NotificationManager::class.java).cancelAll()
        drainStartedIntents()
        (app as? AlarmClockApp)?.onTerminate()
        if (db.isOpen) db.close()
        unmockkObject(SnoozeCountdownReceiver.Companion)
    }

    private fun clearDeStores() {
        DirectBootLegacyClaimStore.resetSeamsForTesting()
        java.io.File(context.filesDir, RestoreJournalCoordinator.JOURNAL_FILENAME).delete()
        java.io.File(context.filesDir, "${RestoreJournalCoordinator.JOURNAL_FILENAME}.bak").delete()
        deContext.getSharedPreferences(DirectBootLegacyClaimStore.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        deContext.getSharedPreferences(DirectBootFiredWitnessLedger.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        context.getSharedPreferences("direct_boot_ce_takeover_store", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    private fun clearAllCanonicalTables() {
        db.openHelper.writableDatabase.execSQL("DELETE FROM durable_operation_intent")
        db.openHelper.writableDatabase.execSQL("DELETE FROM issued_occurrences")
        db.openHelper.writableDatabase.execSQL("DELETE FROM issue_slots")
        db.openHelper.writableDatabase.execSQL("DELETE FROM alarm_sessions")
        db.openHelper.writableDatabase.execSQL("DELETE FROM alarm_admission_tombstones")
    }

    @Suppress("DEPRECATION")
    private fun clearScheduledAlarms() {
        val shadowAm = shadowOf(context.getSystemService(AlarmManager::class.java))
        while (shadowAm.peekNextScheduledAlarm() != null) {
            shadowAm.getNextScheduledAlarm()
        }
    }

    private fun drainStartedIntents() {
        val shadowApp = shadowOf(app)
        @Suppress("ControlFlowWithEmptyBody")
        while (shadowApp.nextStartedActivity != null) {
        }
        @Suppress("ControlFlowWithEmptyBody")
        while (shadowApp.nextStartedService != null) {
        }
    }

    private fun setFieldIfPresent(target: Any, fieldName: String, value: Any?) {
        val field = target::class.java.declaredFields.firstOrNull { it.name == fieldName }
            ?: throw AssertionError("${target::class.java.simpleName} missing field '$fieldName'")
        field.isAccessible = true
        field.set(target, value)
    }

    private fun buildPreferencesMock(
        autoSilenceMinutes: Int = 10
    ): PreferencesManager {
        val settings = AppSettings(
            autoSilenceMinutes = autoSilenceMinutes,
            defaultSnoozeDuration = 5,
            repeatMissedAlarms = false,
            showAlarmClockIcon = false
        )
        val flow = MutableStateFlow(settings)
        return mockk<PreferencesManager>(relaxed = true).apply {
            every { isSettingsLoaded } returns true
            every { this@apply.settings } returns flow
            every { getCachedSettings() } returns settings
            coEvery { getCurrentSettings() } returns settings
            every { enqueueActiveAlarmUpdate(any(), any(), any()) } answers {
                thirdArg<CompletableDeferred<PreferencesManager.ActiveAlarmUpdateResult>?>()
                    ?.complete(PreferencesManager.ActiveAlarmUpdateResult.COMMITTED)
                true
            }
        }
    }

    private fun buildRealScheduler(
        prefs: PreferencesManager = buildPreferencesMock()
    ): AlarmScheduler = AlarmScheduler(
        context = context,
        repository = alarmRepository,
        calculator = mockk<NextAlarmCalculator>(relaxed = true),
        preferencesManager = prefs,
        holidayRepository = mockk<HolidayRepository>(relaxed = true),
        alarmIncidentRepository = incidentRepository,
        weatherRepository = mockk<WeatherRepository>(relaxed = true),
        routeAuthority = ProductionSchedulingRouteAuthority()
    )

    private fun buildService(
        bridgeProvider: (() -> AlarmSessionRuntimeBridge?)? = { activeBridge },
        clockProvider: () -> Triple<Long, Long, Long> = { Triple(baseWallMs, baseElapsedMs, baseBootCount) },
        schedulerOverride: AlarmScheduler = buildRealScheduler(),
        prefsOverride: PreferencesManager = buildPreferencesMock()
    ): Pair<ServiceController<AlarmService>, AlarmService> {
        val controller = Robolectric.buildService(AlarmService::class.java).create()
        val svc = controller.get()
        svc.repository = alarmRepository
        svc.alarmScheduler = schedulerOverride
        svc.quickAlarmScheduler = QuickAlarmScheduler(context, alarmRepository)
        svc.alarmIncidentRepository = incidentRepository
        svc.eventRepository = eventRepository
        svc.preferencesManager = prefsOverride
        svc.outputAuthorityGate = SharedOutputAuthorityGate(
            bootCount = baseBootCount,
            processSessionToken = "kno166-recovered-claim-test"
        ).apply { isEnabled = false }
        svc.webhookService = mockk(relaxed = true)
        svc.wearNextAlarmBridge = mockk(relaxed = true)
        svc.dismissActionExecutor = mockk(relaxed = true)
        svc.weatherRepository = mockk(relaxed = true)
        svc.calendarRepository = mockk(relaxed = true)
        setFieldIfPresent(svc, "testCanonicalBridgeProvider", bridgeProvider)
        setFieldIfPresent(
            svc,
            "testCanonicalBridgeResolutionOverride",
            { CanonicalBridgeResolution.Active(activeBridge) }
        )
        setFieldIfPresent(svc, "testClockAndBootProvider", clockProvider)
        return controller to svc
    }

    private suspend fun awaitLatch(latch: CompletableDeferred<Unit>) {
        withTimeout(5_000L) {
            while (!latch.isCompleted) {
                ShadowLooper.idleMainLooper()
                delay(10L)
            }
        }
        ShadowLooper.idleMainLooper()
    }

    private fun saveTestAlarm(
        alarmId: Long,
        nextTriggerTime: Long = baseWallMs,
        repeating: Boolean = false,
        wakeConfirmEnabled: Boolean = false,
        isQuickAlarm: Boolean = false,
        generation: Int = 1,
        revision: Int = 1
    ): Alarm {
        createdAlarmIds.add(alarmId)
        val alarm = Alarm(
            id = alarmId,
            hour = 7,
            minute = 0,
            label = "KNO-166 Claim $alarmId",
            repeatDays = if (repeating) java.time.DayOfWeek.entries.toSet() else emptySet(),
            scheduleKind = if (repeating) Alarm.SCHEDULE_KIND_REPEATING else Alarm.SCHEDULE_KIND_ONE_TIME,
            kind = if (isQuickAlarm) Alarm.KIND_QUICK else Alarm.KIND_NORMAL,
            quickTriggerEpochMs = if (isQuickAlarm) nextTriggerTime else 0L,
            isEnabled = true,
            ringtoneUri = "silent",
            vibrationEnabled = false,
            generation = generation,
            revision = revision,
            snoozeDurationMinutes = 5,
            maxSnoozeCount = 3,
            wakeConfirmEnabled = wakeConfirmEnabled,
            wakeConfirmDelayMinutes = 3,
            nextTriggerTime = nextTriggerTime
        )
        runBlocking {
            db.scheduleAuthorityDao().insertMeta(
                ScheduleAuthorityMeta(id = 1, restoreEpoch = 7L, bootstrapState = "INITIALIZED")
            )
            alarmRepository.save(alarm)
        }
        return alarm
    }

    private val snapshotJsonAdapter = com.squareup.moshi.Moshi.Builder().build()
        .adapter(AlarmConfigurationSnapshot::class.java)

    private fun buildSnapshotJsonWithBindings(
        alarm: Alarm,
        bindings: List<UnlockedClaimBindingEntry>?
    ): String = snapshotJsonAdapter.toJson(
        AlarmConfigurationSnapshot.from(
            alarm = alarm,
            settings = AppSettings(),
            effectiveNormalAutoSilenceMinutes = if (alarm.isQuickAlarm) null else 10
        ).copy(unlockedClaimBindings = bindings)
    )

    private fun reserveUnlockedNormalClaimOrThrow(
        alarmId: Long,
        scheduledAt: Long,
        nonce: String,
        restoreEpoch: Long = 7L,
        expectedGeneration: Int = 1
    ): String {
        val res = DirectBootLegacyClaimStore.reserveUnlockedNormalClaim(
            context = deContext,
            alarmId = alarmId,
            scheduledAt = scheduledAt,
            source = LegacyClaimSource.ALARM_RECEIVER,
            claimNonce = nonce,
            processSessionToken = "kno166-recovered-claim-test",
            bootCount = baseBootCount,
            restoreEpoch = restoreEpoch,
            expectedGeneration = expectedGeneration
        )
        assertTrue("Expected Reserved, got $res", res is UnlockedNormalReserveResult.Reserved)
        return (res as UnlockedNormalReserveResult.Reserved).claimNonce
    }

    private fun inspectUnlockedRecords(): List<LegacyClaimRecord> =
        when (val state = DirectBootLegacyClaimStore.inspectUnlockedStorageState(deContext)) {
            is LegacyClaimStorageState.Absent,
            is LegacyClaimStorageState.ValidEmpty -> emptyList()
            is LegacyClaimStorageState.ValidWithRecords -> state.records
            is LegacyClaimStorageState.Corrupt ->
                throw AssertionError("Unlocked store corrupt: ${state.reason}")
            is LegacyClaimStorageState.UnsupportedSchema ->
                throw AssertionError("Unlocked store unsupported schema: ${state.foundVersion}")
        }

    private fun buildBootWorker(
        nowWallProvider: () -> Long = { baseWallMs + 10_000L },
        nowElapsedProvider: () -> Long = { baseElapsedMs + 10_000L },
        bootCountProvider: () -> Long = { baseBootCount }
    ): BootRescheduleWorker {
        val prefs = buildPreferencesMock()
        val params = mockk<WorkerParameters>(relaxed = true).apply {
            every { inputData } returns workDataOf(
                "source_action" to Intent.ACTION_BOOT_COMPLETED,
                "force_recalculate" to false
            )
            every { runAttemptCount } returns 0
        }
        return BootRescheduleWorker(
            context = context,
            workerParams = params,
            alarmScheduler = buildRealScheduler(prefs),
            routeAuthority = ProductionSchedulingRouteAuthority(),
            quickAlarmScheduler = QuickAlarmScheduler(context, alarmRepository),
            alarmRepository = alarmRepository,
            sessionRuntimeBridgeAuthority = activeAuthority,
            alarmSessionRepository = sessionRepository,
            alarmSessionTransitionEngine = AlarmSessionTransitionEngine(sessionRepository),
            alarmSessionRuntimeBridge = activeBridge,
            scheduleAuthorityOwnerProvider = javax.inject.Provider {
                ScheduleAuthorityOwner(
                    authorityDao = db.scheduleAuthorityDao(),
                    mainSlotApplier = mockk(relaxed = true),
                    exactPermissionChecker = { true }
                )
            },
            preferencesManager = prefs
        ).apply {
            canonicalWallClockProvider = nowWallProvider
            canonicalElapsedRealtimeProvider = nowElapsedProvider
            canonicalBootCountProvider = bootCountProvider
        }
    }

    private fun buildWakeConfirmWorker(
        sessionId: String,
        phase: String,
        version: Long,
        wallClock: () -> Long,
        elapsedClock: () -> Long
    ): WakeConfirmWorker {
        val worker = androidx.work.testing.TestListenableWorkerBuilder<WakeConfirmWorker>(context)
            .setInputData(
                workDataOf(
                    WakeConfirmWorker.KEY_CANONICAL_SESSION_ID to sessionId,
                    WakeConfirmWorker.KEY_CANONICAL_PHASE to phase,
                    WakeConfirmWorker.KEY_CANONICAL_VERSION to version
                )
            )
            .setWorkerFactory(object : androidx.work.WorkerFactory() {
                override fun createWorker(
                    appContext: Context,
                    workerClassName: String,
                    workerParameters: WorkerParameters
                ): ListenableWorker = WakeConfirmWorker(
                    context = appContext,
                    workerParams = workerParameters,
                    alarmRepository = alarmRepository,
                    preferencesManager = buildPreferencesMock(),
                    alarmIncidentRepository = incidentRepository
                )
            })
            .build()
        worker.testCanonicalBridgeProvider = { activeBridge }
        worker.testCanonicalBridgeResolutionOverride = CanonicalBridgeResolution.Active(activeBridge)
        worker.testClockAndBootProvider = { Triple(wallClock(), elapsedClock(), baseBootCount) }
        worker.testStartForegroundServiceOverride = { }
        return worker
    }

    private fun simulateSameBootProcessDeath(bridge: AlarmSessionRuntimeBridge) {
        AlarmService.activeAlarm.set(null)
        AlarmService.activeCanonicalEnvelope.value = null
        AlarmService.clearUiGuardsForTesting()
        bridge.currentOwnerLeaseOrNull()?.let { lease ->
            bridge.releaseOwnerLeaseOnServiceDestroy(lease)
        }
    }

    // R01a: Same-boot process death loses currentUnlockedClaimNonce; Dismiss retires unlocked claim via canonical witness
    @Test
    fun R01a_sameBootProcessDeath_thenDismiss_retiresUnlockedNormalClaimWithoutNonce() = runBlocking {
        val tA = baseWallMs
        val alarmA = saveTestAlarm(98_001L, nextTriggerTime = tA, repeating = false)
        val fireA = AlarmFireDismissContract.fireId(alarmA.id, tA)
        val nonceA = reserveUnlockedNormalClaimOrThrow(alarmA.id, tA, "unlocked-r01a")

        val (_, svc1) = buildService()
        val lA = CompletableDeferred<Unit>()
        svc1.testStartAlarmCompletionLatch = lA
        svc1.onStartCommand(
            AlarmFireDismissContract.startServiceIntent(
                context, alarmA.id, tA, fireA, restoreEpoch = 7L, expectedGeneration = 1
            ).apply {
                putExtra(AlarmService.EXTRA_UNLOCKED_CLAIM_NONCE, nonceA)
            },
            0, 1
        )
        awaitLatch(lA)
        assertEquals(LegacyClaimState.OUTPUT_OBSERVED, inspectUnlockedRecords().single().state)

        // Simulate SIGKILL / same-boot process death (onDestroy does NOT run; nonce is lost)
        simulateSameBootProcessDeath(activeBridge)

        // Recover foreground lease in new process/service and dismiss without unlockedNonce
        val election = activeBridge.electForegroundOwner(
            nowWallClockMs = tA + 2_000L,
            elapsedRealtimeMs = baseElapsedMs + 2_000L,
            bootCount = baseBootCount
        ) as LifoForegroundElectionResult.ForegroundOwner

        val (controller2, svc2) = buildService(
            clockProvider = { Triple(tA + 3_000L, baseElapsedMs + 3_000L, baseBootCount) }
        )
        try {
            svc2.currentUnlockedClaimNonce = null
            val env = AlarmFireDismissContract.CanonicalEnvelope.fromSession(election.session, election.ownerLease)
            val dA = CompletableDeferred<Unit>()
            setFieldIfPresent(svc2, "testOnDismissActionCompletionLatch", dA)
            svc2.onStartCommand(
                AlarmFireDismissContract.dismissServiceIntent(context, alarmA.id, tA, fireA, canonicalEnvelope = env),
                0, 2
            )
            awaitLatch(dA)

            val session = sessionRepository.getSessionById(election.session.sessionId)!!
            assertEquals(AlarmSessionState.COMPLETED.name, session.sessionState)
            assertTrue(
                "R01a: Unlocked claim for recovered session must be retired on Dismiss without nonce",
                inspectUnlockedRecords().none { it.alarmId == alarmA.id && it.scheduledAt == tA }
            )
        } finally {
            controller2.destroy()
        }
    }

    // R01b: Same-boot process death + Snooze without unlockedNonce retires unlocked claim (CONSUMED_SNOOZED)
    @Test
    fun R01b_sameBootProcessDeath_thenSnooze_retiresUnlockedNormalClaimWithoutNonce() = runBlocking {
        val tA = baseWallMs
        val snoozeAt = tA + 300_000L
        val alarmA = saveTestAlarm(98_002L, nextTriggerTime = tA, repeating = false)
        val fireA = AlarmFireDismissContract.fireId(alarmA.id, tA)
        val nonceA = reserveUnlockedNormalClaimOrThrow(alarmA.id, tA, "unlocked-r01b")

        val (_, svc1) = buildService()
        val lA = CompletableDeferred<Unit>()
        svc1.testStartAlarmCompletionLatch = lA
        svc1.onStartCommand(
            AlarmFireDismissContract.startServiceIntent(
                context, alarmA.id, tA, fireA, restoreEpoch = 7L, expectedGeneration = 1
            ).apply {
                putExtra(AlarmService.EXTRA_UNLOCKED_CLAIM_NONCE, nonceA)
            },
            0, 1
        )
        awaitLatch(lA)
        assertEquals(LegacyClaimState.OUTPUT_OBSERVED, inspectUnlockedRecords().single().state)

        simulateSameBootProcessDeath(activeBridge)
        val election = activeBridge.electForegroundOwner(
            nowWallClockMs = tA + 2_000L,
            elapsedRealtimeMs = baseElapsedMs + 2_000L,
            bootCount = baseBootCount
        ) as LifoForegroundElectionResult.ForegroundOwner

        val (controller2, svc2) = buildService(
            clockProvider = { Triple(tA + 3_000L, baseElapsedMs + 3_000L, baseBootCount) }
        )
        try {
            val env = AlarmFireDismissContract.CanonicalEnvelope.fromSession(election.session, election.ownerLease)
            val sA = CompletableDeferred<Unit>()
            svc2.testOnSnoozeActionCompletionLatch = sA
            svc2.onStartCommand(
                AlarmFireDismissContract.snoozeServiceIntent(
                    context, alarmA.id, tA, fireA, snoozeAtMillis = snoozeAt, canonicalEnvelope = env
                ),
                0, 2
            )
            awaitLatch(sA)

            val session = sessionRepository.getSessionById(election.session.sessionId)!!
            assertEquals(AlarmSessionState.SNOOZED.name, session.sessionState)
            assertTrue(
                "R01b: Unlocked claim must be retired when recovered FIRING session transitions to SNOOZED",
                inspectUnlockedRecords().none { it.alarmId == alarmA.id && it.scheduledAt == tA }
            )
        } finally {
            controller2.destroy()
        }
    }

    // R01c: WakeCheck WAKE_CHECK_WAITING preserves claim -> ACTION_WAKE_UP retires claim without nonce
    @Test
    fun R01c_wakeCheckWaitingPreservesClaim_thenWakeUpRetiresClaimWithoutNonce() = runBlocking {
        var nowWall = baseWallMs
        var nowElapsed = baseElapsedMs
        val alarmA = saveTestAlarm(98_003L, nextTriggerTime = nowWall, repeating = false, wakeConfirmEnabled = true)
        val fireA = AlarmFireDismissContract.fireId(alarmA.id, nowWall)
        val nonceA = reserveUnlockedNormalClaimOrThrow(alarmA.id, nowWall, "unlocked-r01c")

        val (_, svc1) = buildService(clockProvider = { Triple(nowWall, nowElapsed, baseBootCount) })
        val lA = CompletableDeferred<Unit>()
        svc1.testStartAlarmCompletionLatch = lA
        svc1.onStartCommand(
            AlarmFireDismissContract.startServiceIntent(
                context, alarmA.id, nowWall, fireA, restoreEpoch = 7L, expectedGeneration = 1
            ).apply {
                putExtra(AlarmService.EXTRA_UNLOCKED_CLAIM_NONCE, nonceA)
            },
            0, 1
        )
        awaitLatch(lA)
        simulateSameBootProcessDeath(activeBridge)

        nowWall += 2_000L
        nowElapsed += 2_000L
        val election = activeBridge.electForegroundOwner(nowWall, nowElapsed, baseBootCount)
            as LifoForegroundElectionResult.ForegroundOwner
        val env = AlarmFireDismissContract.CanonicalEnvelope.fromSession(election.session, election.ownerLease)

        val (controller2, svc2) = buildService(clockProvider = { Triple(nowWall, nowElapsed, baseBootCount) })
        val dA = CompletableDeferred<Unit>()
        setFieldIfPresent(svc2, "testOnDismissActionCompletionLatch", dA)
        svc2.onStartCommand(
            AlarmFireDismissContract.dismissServiceIntent(context, alarmA.id, baseWallMs, fireA, canonicalEnvelope = env),
            0, 2
        )
        awaitLatch(dA)
        controller2.destroy()

        val waiting = sessionRepository.getSessionById(election.session.sessionId)!!
        assertEquals(AlarmSessionState.WAKE_CHECK_WAITING.name, waiting.sessionState)
        assertEquals(
            "Non-terminal WAKE_CHECK_WAITING must preserve unlocked claim",
            1,
            inspectUnlockedRecords().count { it.alarmId == alarmA.id && it.scheduledAt == baseWallMs }
        )

        nowWall += 180_000L
        nowElapsed += 180_000L
        val activateWorker = buildWakeConfirmWorker(
            sessionId = waiting.sessionId,
            phase = WakeConfirmWorker.PHASE_ACTIVATE,
            version = waiting.sessionVersion,
            wallClock = { nowWall },
            elapsedClock = { nowElapsed }
        )
        assertEquals(ListenableWorker.Result.success(), activateWorker.doWork())
        val activeEnv = AlarmService.activeCanonicalEnvelope.value!!

        nowWall += 5_000L
        nowElapsed += 5_000L
        val (controller3, svc3) = buildService(clockProvider = { Triple(nowWall, nowElapsed, baseBootCount) })
        try {
            val wLatch = CompletableDeferred<Unit>()
            svc3.testOnWakeUpActionCompletionLatch = wLatch
            svc3.onStartCommand(
                AlarmFireDismissContract.wakeUpServiceIntent(
                    context = context,
                    alarmId = alarmA.id,
                    scheduledAt = baseWallMs,
                    fireId = fireA,
                    canonicalEnvelope = activeEnv,
                    actionRequestId = "wake-r01c"
                ),
                0, 3
            )
            awaitLatch(wLatch)

            val completed = sessionRepository.getSessionById(waiting.sessionId)!!
            assertEquals(AlarmSessionState.COMPLETED.name, completed.sessionState)
            assertTrue(
                "R01c: ACTION_WAKE_UP reaching COMPLETED must retire unlocked claim without nonce",
                inspectUnlockedRecords().none { it.alarmId == alarmA.id && it.scheduledAt == baseWallMs }
            )
        } finally {
            controller3.destroy()
        }
    }

    // R01d: Snooze refire -> WAKE_CHECK_WAITING clears stale service nonce -> ACTION_WAKE_UP in same service retires snooze claim via canonical witness
    @Test
    fun R01d_snoozeRefireThenWakeCheckWaiting_clearsStaleNonce_andWakeUpInSameServiceRetiresClaim() = runBlocking {
        var nowWall = baseWallMs
        var nowElapsed = baseElapsedMs
        val alarmA = saveTestAlarm(
            alarmId = 98_093L,
            nextTriggerTime = nowWall,
            repeating = false,
            wakeConfirmEnabled = true
        )
        val fireA = AlarmFireDismissContract.fireId(alarmA.id, nowWall)
        val nonceInitial = reserveUnlockedNormalClaimOrThrow(alarmA.id, nowWall, "unlocked-r01d-init")

        val (controller1, svc1) = buildService(clockProvider = { Triple(nowWall, nowElapsed, baseBootCount) })
        val l1 = CompletableDeferred<Unit>()
        svc1.testStartAlarmCompletionLatch = l1
        svc1.onStartCommand(
            AlarmFireDismissContract.startServiceIntent(
                context, alarmA.id, nowWall, fireA, restoreEpoch = 7L, expectedGeneration = 1
            ).apply {
                putExtra(AlarmService.EXTRA_UNLOCKED_CLAIM_NONCE, nonceInitial)
            },
            0, 1
        )
        awaitLatch(l1)

        val firingEnv1 = AlarmService.activeCanonicalEnvelope.value!!
        nowWall += 2_000L
        nowElapsed += 2_000L
        val snoozeLatch = CompletableDeferred<Unit>()
        svc1.testOnSnoozeActionCompletionLatch = snoozeLatch
        svc1.onStartCommand(
            AlarmFireDismissContract.snoozeServiceIntent(
                context = context,
                alarmId = alarmA.id,
                scheduledAt = baseWallMs,
                fireId = fireA,
                snoozeAtMillis = nowWall + 300_000L,
                canonicalEnvelope = firingEnv1
            ),
            0, 2
        )
        awaitLatch(snoozeLatch)
        controller1.destroy()

        val snoozedSession = sessionRepository.getSessionById(firingEnv1.sessionId)!!
        assertEquals(AlarmSessionState.SNOOZED.name, snoozedSession.sessionState)
        val snoozeAt = snoozedSession.refireEpochMs
        assertTrue(snoozeAt > baseWallMs)

        // Advance to snooze refire and reserve snooze DE claim
        nowWall = snoozeAt
        nowElapsed = baseElapsedMs + (snoozeAt - baseWallMs)
        val snoozeIssueToken = activeBridge.findActiveSnoozeTokenForSession(snoozedSession)
        val nonceSnooze = reserveUnlockedNormalClaimOrThrow(alarmA.id, snoozeAt, "unlocked-r01d-snooze")
        val (controller2, svc2) = buildService(clockProvider = { Triple(nowWall, nowElapsed, baseBootCount) })
        try {
            val l2 = CompletableDeferred<Unit>()
            svc2.testStartAlarmCompletionLatch = l2
            svc2.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(
                    context,
                    alarmA.id,
                    snoozeAt,
                    fireA,
                    restoreEpoch = 7L,
                    expectedGeneration = 1,
                    issueToken = snoozeIssueToken
                ).apply {
                    putExtra(AlarmService.EXTRA_UNLOCKED_CLAIM_NONCE, nonceSnooze)
                },
                0, 3
            )
            awaitLatch(l2)

            val firingEnv2 = AlarmService.activeCanonicalEnvelope.value!!
            nowWall += 2_000L
            nowElapsed += 2_000L
            val dLatch = CompletableDeferred<Unit>()
            setFieldIfPresent(svc2, "testOnDismissActionCompletionLatch", dLatch)
            svc2.onStartCommand(
                AlarmFireDismissContract.dismissServiceIntent(
                    context = context,
                    alarmId = alarmA.id,
                    scheduledAt = baseWallMs,
                    fireId = fireA,
                    canonicalEnvelope = firingEnv2
                ),
                0, 4
            )
            awaitLatch(dLatch)

            val waiting = sessionRepository.getSessionById(firingEnv2.sessionId)!!
            assertEquals(AlarmSessionState.WAKE_CHECK_WAITING.name, waiting.sessionState)
            assertNull(
                "WAKE_CHECK_WAITING transition must clear stale in-memory unlocked claim nonce on AlarmService",
                svc2.currentUnlockedClaimNonce
            )

            nowWall += 180_000L
            nowElapsed += 180_000L
            val activateWorker = buildWakeConfirmWorker(
                sessionId = waiting.sessionId,
                phase = WakeConfirmWorker.PHASE_ACTIVATE,
                version = waiting.sessionVersion,
                wallClock = { nowWall },
                elapsedClock = { nowElapsed }
            )
            assertEquals(ListenableWorker.Result.success(), activateWorker.doWork())
            val activeEnv = AlarmService.activeCanonicalEnvelope.value!!

            // Dispatch ACTION_WAKE_UP into the SAME live service instance with baseWallMs
            nowWall += 5_000L
            nowElapsed += 5_000L
            val wLatch = CompletableDeferred<Unit>()
            svc2.testOnWakeUpActionCompletionLatch = wLatch
            svc2.onStartCommand(
                AlarmFireDismissContract.wakeUpServiceIntent(
                    context = context,
                    alarmId = alarmA.id,
                    scheduledAt = baseWallMs,
                    fireId = fireA,
                    canonicalEnvelope = activeEnv,
                    actionRequestId = "wake-r01d"
                ),
                0, 5
            )
            awaitLatch(wLatch)

            val completed = sessionRepository.getSessionById(waiting.sessionId)!!
            assertEquals(AlarmSessionState.COMPLETED.name, completed.sessionState)
            assertTrue(
                "R01d: ACTION_WAKE_UP in same service must retire snooze unlocked claim via canonical witness",
                inspectUnlockedRecords().none { it.alarmId == alarmA.id }
            )
        } finally {
            controller2.destroy()
        }
    }

    // R02: LIFO preemption & promotion resets currentUnlockedClaimNonce = null; dismissing B and A retires both claims
    @Test
    fun R02_lifoPreemptionAndPromotion_clearsNonceAndDismissRetiresBothClaims() = runBlocking {
        val tA = baseWallMs
        val tB = tA + 10_000L
        var clock = Triple(tA, baseElapsedMs, baseBootCount)
        val alarmA = saveTestAlarm(98_004L, nextTriggerTime = tA, repeating = false)
        val alarmB = saveTestAlarm(98_005L, nextTriggerTime = tB, repeating = false)
        val fireA = AlarmFireDismissContract.fireId(alarmA.id, tA)
        val fireB = AlarmFireDismissContract.fireId(alarmB.id, tB)
        val nonceA = reserveUnlockedNormalClaimOrThrow(alarmA.id, tA, "unlocked-r02-a")

        val (controller, svc) = buildService(clockProvider = { clock })
        try {
            val lA = CompletableDeferred<Unit>()
            svc.testStartAlarmCompletionLatch = lA
            svc.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(
                    context, alarmA.id, tA, fireA, restoreEpoch = 7L, expectedGeneration = 1
                ).apply {
                    putExtra(AlarmService.EXTRA_UNLOCKED_CLAIM_NONCE, nonceA)
                },
                0, 1
            )
            awaitLatch(lA)

            clock = Triple(tB, baseElapsedMs + 10_000L, baseBootCount)
            val nonceB = reserveUnlockedNormalClaimOrThrow(alarmB.id, tB, "unlocked-r02-b")
            val lB = CompletableDeferred<Unit>()
            svc.testStartAlarmCompletionLatch = lB
            svc.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(
                    context, alarmB.id, tB, fireB, restoreEpoch = 7L, expectedGeneration = 1
                ).apply {
                    putExtra(AlarmService.EXTRA_UNLOCKED_CLAIM_NONCE, nonceB)
                },
                0, 2
            )
            awaitLatch(lB)
            assertEquals(2, inspectUnlockedRecords().size)

            // Dismiss B -> B retires, A promotes (applyElectedForegroundOwnerLocked clears currentUnlockedClaimNonce = null)
            clock = Triple(tB + 2_000L, baseElapsedMs + 12_000L, baseBootCount)
            val dB = CompletableDeferred<Unit>()
            setFieldIfPresent(svc, "testOnDismissActionCompletionLatch", dB)
            svc.onStartCommand(AlarmFireDismissContract.dismissServiceIntent(context, alarmB.id, tB, fireB), 0, 3)
            awaitLatch(dB)

            assertNull(svc.currentUnlockedClaimNonce)
            assertEquals(listOf(alarmA.id), inspectUnlockedRecords().map { it.alarmId })

            // Dismiss promoted A (currentUnlockedClaimNonce is null) -> A must ALSO retire
            clock = Triple(tB + 5_000L, baseElapsedMs + 15_000L, baseBootCount)
            val dA = CompletableDeferred<Unit>()
            setFieldIfPresent(svc, "testOnDismissActionCompletionLatch", dA)
            svc.onStartCommand(AlarmFireDismissContract.dismissServiceIntent(context, alarmA.id, tA, fireA), 0, 4)
            awaitLatch(dA)

            assertTrue(
                "R02: Promoted A claim must retire when dismissed after LIFO promotion",
                inspectUnlockedRecords().isEmpty()
            )
        } finally {
            controller.destroy()
        }
    }

    // R02b: Exact Gate R flow: A fires -> same-boot process death -> B fires -> dismiss B promotes A -> dismiss A retires both
    @Test
    fun R02b_gateR_sameBootProcessDeathThenBPreempts_dismissBPromotesA_dismissARetiresBoth() = runBlocking {
        val tA = baseWallMs
        val tB = tA + 10_000L
        var clock = Triple(tA, baseElapsedMs, baseBootCount)
        val alarmA = saveTestAlarm(98_018L, nextTriggerTime = tA, repeating = false)
        val alarmB = saveTestAlarm(98_019L, nextTriggerTime = tB, repeating = false)
        val fireA = AlarmFireDismissContract.fireId(alarmA.id, tA)
        val fireB = AlarmFireDismissContract.fireId(alarmB.id, tB)
        val nonceA = reserveUnlockedNormalClaimOrThrow(alarmA.id, tA, "unlocked-r02b-a")

        val (_, svc1) = buildService(clockProvider = { clock })
        val lA = CompletableDeferred<Unit>()
        svc1.testStartAlarmCompletionLatch = lA
        svc1.onStartCommand(
            AlarmFireDismissContract.startServiceIntent(
                context, alarmA.id, tA, fireA, restoreEpoch = 7L, expectedGeneration = 1
            ).apply {
                putExtra(AlarmService.EXTRA_UNLOCKED_CLAIM_NONCE, nonceA)
            },
            0, 1
        )
        awaitLatch(lA)
        simulateSameBootProcessDeath(activeBridge)

        // Process 2 starts when B fires naturally (A is PAUSED_BG in canonical DB; nonceA is lost)
        clock = Triple(tB, baseElapsedMs + 10_000L, baseBootCount)
        val nonceB = reserveUnlockedNormalClaimOrThrow(alarmB.id, tB, "unlocked-r02b-b")
        val (controller2, svc2) = buildService(clockProvider = { clock })
        try {
            val lB = CompletableDeferred<Unit>()
            svc2.testStartAlarmCompletionLatch = lB
            svc2.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(
                    context, alarmB.id, tB, fireB, restoreEpoch = 7L, expectedGeneration = 1
                ).apply {
                    putExtra(AlarmService.EXTRA_UNLOCKED_CLAIM_NONCE, nonceB)
                },
                0, 2
            )
            awaitLatch(lB)
            assertEquals(2, inspectUnlockedRecords().size)

            clock = Triple(tB + 2_000L, baseElapsedMs + 12_000L, baseBootCount)
            val dB = CompletableDeferred<Unit>()
            setFieldIfPresent(svc2, "testOnDismissActionCompletionLatch", dB)
            svc2.onStartCommand(AlarmFireDismissContract.dismissServiceIntent(context, alarmB.id, tB, fireB), 0, 3)
            awaitLatch(dB)

            assertNull(svc2.currentUnlockedClaimNonce)
            assertEquals(listOf(alarmA.id), inspectUnlockedRecords().map { it.alarmId })

            clock = Triple(tB + 5_000L, baseElapsedMs + 15_000L, baseBootCount)
            val dA = CompletableDeferred<Unit>()
            setFieldIfPresent(svc2, "testOnDismissActionCompletionLatch", dA)
            svc2.onStartCommand(AlarmFireDismissContract.dismissServiceIntent(context, alarmA.id, tA, fireA), 0, 4)
            awaitLatch(dA)

            assertTrue(
                "R02b: Promoted A claim after process death must retire when dismissed",
                inspectUnlockedRecords().isEmpty()
            )
        } finally {
            controller2.destroy()
        }
    }

    // R03a: Process death after canonical COMPLETED CAS -> BootRescheduleWorker sweeps Normal unlocked claim
    @Test
    fun R03a_terminalCommitProcessDeath_bootRescheduleWorkerSweepsNormalUnlockedClaim() = runBlocking {
        val tA = baseWallMs
        val alarmA = saveTestAlarm(98_006L, nextTriggerTime = tA, repeating = false)
        val fireA = AlarmFireDismissContract.fireId(alarmA.id, tA)
        val nonceA = reserveUnlockedNormalClaimOrThrow(alarmA.id, tA, "unlocked-r03a")
        DirectBootLegacyClaimStore.transitionUnlockedClaim(
            context = deContext,
            key = com.sysadmindoc.alarmclock.directboot.OutputOccurrenceKey(alarmA.id, tA, 0),
            expectedFrom = LegacyClaimState.START_REQUESTED,
            toState = LegacyClaimState.OUTPUT_OBSERVED,
            expectedNonce = nonceA,
            newNonce = nonceA,
            processSessionToken = "proc-prev",
            bootCount = baseBootCount
        )

        val admitted = activeBridge.onStart(
            BridgeStartRequest(
                alarm = alarmA,
                settings = AppSettings(),
                effectiveNormalAutoSilenceMinutes = 10,
                fireId = fireA,
                canonicalBaseTriggerMs = tA,
                scheduledTargetEpochMs = tA,
                nowWallClockMs = tA,
                elapsedRealtimeMs = baseElapsedMs,
                bootCount = baseBootCount,
                incomingExpectedGeneration = 1,
                incomingRestoreEpoch = 7L,
                incomingUnlockedClaimNonce = nonceA
            )
        )
        assertTrue(admitted is SessionBridgeOutcome.CanonicalResult)
        val election = activeBridge.electForegroundOwner(tA + 100L, baseElapsedMs + 100L, baseBootCount)
            as LifoForegroundElectionResult.ForegroundOwner

        val stopRes = activeBridge.onStop(
            com.sysadmindoc.alarmclock.domain.session.BridgeTerminalRequest(
                sessionId = election.session.sessionId,
                expectedVersion = election.session.sessionVersion,
                expectedState = election.session.sessionState,
                expectedAdmissionKey = election.session.admissionKey,
                expectedGeneration = election.session.generation,
                expectedRevision = election.session.revision,
                nowWallClockMs = tA + 2_000L,
                elapsedRealtimeMs = baseElapsedMs + 2_000L,
                bootCount = baseBootCount,
                expectedOwnerLease = election.ownerLease
            )
        )
        assertTrue(stopRes is SessionBridgeOutcome.CanonicalResult)
        assertEquals(
            AlarmSessionState.COMPLETED.name,
            sessionRepository.getSessionById(election.session.sessionId)!!.sessionState
        )
        // Simulate crash before retireTerminalClaimOnAction & handleAlarmFired ran -> claim still in DE
        assertEquals(1, inspectUnlockedRecords().size)

        val worker = buildBootWorker(
            nowWallProvider = { tA + 10_000L },
            nowElapsedProvider = { baseElapsedMs + 10_000L }
        )
        val result = worker.doWork()
        assertEquals(ListenableWorker.Result.success(), result)
        assertTrue(
            "R03a: BootRescheduleWorker must sweep orphaned Normal unlocked claim backed by COMPLETED canonical session",
            inspectUnlockedRecords().none { it.alarmId == alarmA.id && it.scheduledAt == tA }
        )
    }

    // R03b: Process death after canonical COMPLETED CAS for Quick -> BootRescheduleWorker sweeps Quick claim + LEGACY_DELIVERY ledger
    @Test
    fun R03b_terminalCommitProcessDeath_bootRescheduleWorkerSweepsQuickUnlockedClaimAndLegacyLedger() = runBlocking {
        val tQ = baseWallMs
        val quickAlarm = saveTestAlarm(98_007L, nextTriggerTime = tQ, isQuickAlarm = true)
        val fireQ = AlarmFireDismissContract.fireId(quickAlarm.id, tQ)
        val commitRes = DirectBootLegacyClaimStore.commitQuickLegacyClaimAndLedgerAtomically(
            context = deContext,
            alarmId = quickAlarm.id,
            scheduledAt = tQ,
            source = LegacyClaimSource.ALARM_RECEIVER,
            claimNonce = "unlocked-r03b-quick",
            processSessionToken = "proc-prev",
            bootCount = baseBootCount,
            gateEnabled = false,
            restoreEpoch = 7L,
            expectedGeneration = 0,
            claimRestoreEpoch = 7L
        )
        assertTrue(commitRes is com.sysadmindoc.alarmclock.directboot.QuickAtomicCommitResult.Committed)
        DirectBootLegacyClaimStore.transitionUnlockedClaim(
            context = deContext,
            key = com.sysadmindoc.alarmclock.directboot.OutputOccurrenceKey(quickAlarm.id, tQ, 0),
            expectedFrom = LegacyClaimState.START_REQUESTED,
            toState = LegacyClaimState.OUTPUT_OBSERVED,
            expectedNonce = "unlocked-r03b-quick",
            newNonce = "unlocked-r03b-quick",
            processSessionToken = "proc-prev",
            bootCount = baseBootCount
        )

        activeBridge.onStart(
            BridgeStartRequest(
                alarm = quickAlarm,
                settings = AppSettings(),
                effectiveNormalAutoSilenceMinutes = null,
                fireId = fireQ,
                canonicalBaseTriggerMs = tQ,
                scheduledTargetEpochMs = tQ,
                nowWallClockMs = tQ,
                elapsedRealtimeMs = baseElapsedMs,
                bootCount = baseBootCount,
                incomingRestoreEpoch = 7L,
                incomingUnlockedClaimNonce = "unlocked-r03b-quick"
            )
        )
        val election = activeBridge.electForegroundOwner(tQ + 100L, baseElapsedMs + 100L, baseBootCount)
            as LifoForegroundElectionResult.ForegroundOwner
        activeBridge.onStop(
            com.sysadmindoc.alarmclock.domain.session.BridgeTerminalRequest(
                sessionId = election.session.sessionId,
                expectedVersion = election.session.sessionVersion,
                expectedState = election.session.sessionState,
                expectedAdmissionKey = election.session.admissionKey,
                expectedGeneration = election.session.generation,
                expectedRevision = election.session.revision,
                nowWallClockMs = tQ + 2_000L,
                elapsedRealtimeMs = baseElapsedMs + 2_000L,
                bootCount = baseBootCount,
                expectedOwnerLease = election.ownerLease
            )
        )
        assertEquals(
            AlarmSessionState.COMPLETED.name,
            sessionRepository.getSessionById(election.session.sessionId)!!.sessionState
        )

        val worker = buildBootWorker(
            nowWallProvider = { tQ + 70_000L },
            nowElapsedProvider = { baseElapsedMs + 70_000L }
        )
        assertEquals(ListenableWorker.Result.success(), worker.doWork())

        assertTrue(
            "R03b: Quick unlocked claim must be retired after COMPLETED recovery sweep",
            inspectUnlockedRecords().none { it.alarmId == quickAlarm.id && it.scheduledAt == tQ }
        )
        val ledgerAfter = DirectBootDeliveryLedger.inspectStorageState(deContext)
        val remainingQuickLegacy = (ledgerAfter as? LedgerStorageState.ValidWithRecords)
            ?.records
            ?.filter { it.alarmId == quickAlarm.id && it.triggerTime == tQ }
            ?: emptyList()
        assertTrue(
            "R03b: Quick LEGACY_DELIVERY ledger record must also be atomically retired",
            remainingQuickLegacy.isEmpty()
        )
    }

    // R04: Old COMPLETED session must NEVER retire successor claim, re-armed occurrence, or active-session alarm
    @Test
    fun R04_oldCompletedSession_doesNotRetireSuccessorClaimOrRearmedOrActiveSession() = runBlocking {
        val tOld = baseWallMs
        val tNew = baseWallMs + 86_400_000L
        val alarm = saveTestAlarm(98_008L, nextTriggerTime = tNew, repeating = true, generation = 2, revision = 1)

        // Old COMPLETED session at tOld (generation 1)
        val oldSession = AlarmSessionEntity(
            sessionId = "sess-r04-old",
            admissionKey = "adm-r04-old",
            alarmId = alarm.id,
            originKind = "NORMAL",
            originScheduleKind = "REPEATING",
            generation = 1,
            revision = 1,
            fireId = AlarmFireDismissContract.fireId(alarm.id, tOld),
            occurrenceKey = "occ-r04-old",
            canonicalBaseTriggerMs = tOld,
            scheduledTargetEpochMs = tOld,
            sessionState = AlarmSessionState.COMPLETED.name,
            sessionVersion = 2L,
            creationSequence = 1L,
            createdAtEpochMs = tOld,
            createdElapsedRealtimeMs = baseElapsedMs,
            bootCount = baseBootCount,
            updatedAtEpochMs = tOld + 5_000L,
            absoluteDeadlineEpochMs = tOld + 18_000_000L,
            configurationSnapshotJson = "{}",
            terminalReason = "DISMISSED",
            completedAtEpochMs = tOld + 5_000L
        )
        sessionRepository.admitSession(
            oldSession,
            AlarmAdmissionTombstoneEntity(
                admissionKey = "adm-r04-old",
                alarmId = alarm.id,
                sessionId = oldSession.sessionId,
                occurrenceKey = oldSession.occurrenceKey,
                createdAtEpochMs = tOld,
                horizonEpochMs = tOld + 18_000_000L
            )
        )

        // Case A: Successor unlocked claim at tNew != tOld
        reserveUnlockedNormalClaimOrThrow(alarm.id, tNew, "unlocked-r04-new")

        // Case B: Another alarm where Alarm row itself was edited/rearmed for same timestamp tRe (generation bumped 1 -> 2)
        val tRe = baseWallMs + 1_000L
        val alarmRearmed = saveTestAlarm(98_009L, nextTriggerTime = tRe, repeating = false, generation = 2, revision = 1)
        val oldSessRe = oldSession.copy(
            sessionId = "sess-r04-rearmed",
            admissionKey = "adm-r04-rearmed",
            alarmId = alarmRearmed.id,
            generation = 1,
            fireId = AlarmFireDismissContract.fireId(alarmRearmed.id, tRe),
            occurrenceKey = "occ-r04-rearmed",
            canonicalBaseTriggerMs = tRe,
            scheduledTargetEpochMs = tRe
        )
        sessionRepository.admitSession(
            oldSessRe,
            AlarmAdmissionTombstoneEntity(
                admissionKey = "adm-r04-rearmed",
                alarmId = alarmRearmed.id,
                sessionId = oldSessRe.sessionId,
                occurrenceKey = oldSessRe.occurrenceKey,
                createdAtEpochMs = tRe,
                horizonEpochMs = tRe + 18_000_000L
            )
        )
        reserveUnlockedNormalClaimOrThrow(alarmRearmed.id, tRe, "unlocked-r04-rearmed")

        // Case C: Same alarmId has a non-completed active session alongside an older COMPLETED session
        val tActOld = baseWallMs + 2_000L
        val tAct = baseWallMs + 86_402_000L
        val alarmActive = saveTestAlarm(98_010L, nextTriggerTime = tAct, repeating = true)
        val oldSessAct = oldSession.copy(
            sessionId = "sess-r04-comp",
            admissionKey = "adm-r04-comp",
            alarmId = alarmActive.id,
            fireId = AlarmFireDismissContract.fireId(alarmActive.id, tActOld),
            occurrenceKey = "occ-r04-comp",
            canonicalBaseTriggerMs = tActOld,
            scheduledTargetEpochMs = tActOld
        )
        sessionRepository.admitSession(
            oldSessAct,
            AlarmAdmissionTombstoneEntity(
                admissionKey = "adm-r04-comp",
                alarmId = alarmActive.id,
                sessionId = oldSessAct.sessionId,
                occurrenceKey = oldSessAct.occurrenceKey,
                createdAtEpochMs = tActOld,
                horizonEpochMs = tActOld + 18_000_000L
            )
        )
        val startActRes = activeBridge.onStart(
            BridgeStartRequest(
                alarm = alarmActive,
                settings = AppSettings(),
                effectiveNormalAutoSilenceMinutes = 10,
                fireId = AlarmFireDismissContract.fireId(alarmActive.id, tAct),
                canonicalBaseTriggerMs = tAct,
                scheduledTargetEpochMs = tAct,
                nowWallClockMs = baseWallMs + 3_000L,
                elapsedRealtimeMs = baseElapsedMs + 3_000L,
                bootCount = baseBootCount
            )
        )
        assertTrue(startActRes is SessionBridgeOutcome.CanonicalResult)
        reserveUnlockedNormalClaimOrThrow(alarmActive.id, tAct, "unlocked-r04-active")

        val worker = buildBootWorker(
            nowWallProvider = { baseWallMs + 10_000L },
            nowElapsedProvider = { baseElapsedMs + 10_000L }
        )
        assertEquals(ListenableWorker.Result.success(), worker.doWork())

        val remainingKeys = inspectUnlockedRecords().map { it.alarmId to it.scheduledAt }.toSet()
        assertTrue("Successor claim at tNew must be preserved", (alarm.id to tNew) in remainingKeys)
        assertTrue("Re-armed occurrence claim (gen 2 vs session gen 1) must be preserved", (alarmRearmed.id to tRe) in remainingKeys)
        assertTrue("Alarm with active non-terminal session must preserve claim", (alarmActive.id to tAct) in remainingKeys)
    }

    // R05: Fail-closed when V2 queue/owner/ledger/missed/witness exists or unlocked store is corrupt
    @Test
    fun R05_crossLaneV2PresenceAndCorruptPayload_failClosedWithoutRetiringClaim() = runBlocking {
        val tA = baseWallMs
        val alarmA = saveTestAlarm(98_011L, nextTriggerTime = tA, repeating = false)
        val completedSess = AlarmSessionEntity(
            sessionId = "sess-r05",
            admissionKey = "adm-r05",
            alarmId = alarmA.id,
            originKind = "NORMAL",
            originScheduleKind = "ONE_TIME",
            generation = 1,
            revision = 1,
            fireId = AlarmFireDismissContract.fireId(alarmA.id, tA),
            occurrenceKey = "occ-r05",
            canonicalBaseTriggerMs = tA,
            scheduledTargetEpochMs = tA,
            sessionState = AlarmSessionState.COMPLETED.name,
            sessionVersion = 2L,
            creationSequence = 1L,
            createdAtEpochMs = tA,
            createdElapsedRealtimeMs = baseElapsedMs,
            bootCount = baseBootCount,
            updatedAtEpochMs = tA + 2_000L,
            absoluteDeadlineEpochMs = tA + 18_000_000L,
            configurationSnapshotJson = buildSnapshotJsonWithBindings(
                alarmA,
                listOf(
                    UnlockedClaimBindingEntry(
                        alarmId = alarmA.id,
                        scheduledAtMs = tA,
                        refireCount = 0,
                        claimNonce = "unlocked-r05",
                        restoreEpoch = 7L,
                        generation = 1,
                        originKind = "NORMAL"
                    )
                )
            ),
            terminalReason = "DISMISSED",
            completedAtEpochMs = tA + 2_000L
        )
        sessionRepository.admitSession(
            completedSess,
            AlarmAdmissionTombstoneEntity(
                admissionKey = "adm-r05",
                alarmId = alarmA.id,
                sessionId = completedSess.sessionId,
                occurrenceKey = completedSess.occurrenceKey,
                createdAtEpochMs = tA,
                horizonEpochMs = tA + 18_000_000L
            )
        )
        reserveUnlockedNormalClaimOrThrow(alarmA.id, tA, "unlocked-r05")

        // Inject V2 DurableOwner on same occurrence
        val ownerWrite = DirectBootDurableOwnerStore.write(
            deContext,
            DirectBootDurableOwner(
                state = OwnerState.V2_ACTIVE,
                ownerSeq = 0L,
                activeSession = ActiveOwnerSession(
                    alarmId = alarmA.id,
                    triggerTime = tA,
                    generation = 1,
                    instanceToken = "v2-inst-r05",
                    restoreEpoch = 7L
                ),
                updatedAtEpochMs = tA + 1_000L
            )
        )
        assertTrue(ownerWrite is OwnerWriteResult.Success)

        val worker = buildBootWorker(nowWallProvider = { tA + 5_000L }, nowElapsedProvider = { baseElapsedMs + 5_000L })
        worker.doWork()
        assertEquals(
            "V2 DurableOwner cross-lane presence must fail-closed without retiring unlocked claim",
            1,
            inspectUnlockedRecords().count { it.alarmId == alarmA.id && it.scheduledAt == tA }
        )

        // Corrupt unlocked store must remain untouched (fail-closed)
        val rawCorrupt = "{not-valid-json"
        DirectBootLegacyClaimStore.prefs(deContext).edit()
            .putString(DirectBootLegacyClaimStore.KEY_UNLOCKED_LEGACY_CLAIM, rawCorrupt)
            .commit()
        worker.doWork()
        assertEquals(
            rawCorrupt,
            DirectBootLegacyClaimStore.prefs(deContext).getString(DirectBootLegacyClaimStore.KEY_UNLOCKED_LEGACY_CLAIM, null)
        )
    }

    // R06: Idempotent repeat BootRescheduleWorker sweep after claim already retired
    @Test
    fun R06_idempotentRepeatRecoveryAndCompletedClaimRetirement() = runBlocking {
        val tA = baseWallMs
        val alarmA = saveTestAlarm(98_012L, nextTriggerTime = tA, repeating = false)
        val completedSess = AlarmSessionEntity(
            sessionId = "sess-r06",
            admissionKey = "adm-r06",
            alarmId = alarmA.id,
            originKind = "NORMAL",
            originScheduleKind = "ONE_TIME",
            generation = 1,
            revision = 1,
            fireId = AlarmFireDismissContract.fireId(alarmA.id, tA),
            occurrenceKey = "occ-r06",
            canonicalBaseTriggerMs = tA,
            scheduledTargetEpochMs = tA,
            sessionState = AlarmSessionState.COMPLETED.name,
            sessionVersion = 2L,
            creationSequence = 1L,
            createdAtEpochMs = tA,
            createdElapsedRealtimeMs = baseElapsedMs,
            bootCount = baseBootCount,
            updatedAtEpochMs = tA + 2_000L,
            absoluteDeadlineEpochMs = tA + 18_000_000L,
            configurationSnapshotJson = buildSnapshotJsonWithBindings(
                alarmA,
                listOf(
                    UnlockedClaimBindingEntry(
                        alarmId = alarmA.id,
                        scheduledAtMs = tA,
                        refireCount = 0,
                        claimNonce = "unlocked-r06",
                        restoreEpoch = 7L,
                        generation = 1,
                        originKind = "NORMAL"
                    )
                )
            ),
            terminalReason = "DISMISSED",
            completedAtEpochMs = tA + 2_000L
        )
        sessionRepository.admitSession(
            completedSess,
            AlarmAdmissionTombstoneEntity(
                admissionKey = "adm-r06",
                alarmId = alarmA.id,
                sessionId = completedSess.sessionId,
                occurrenceKey = completedSess.occurrenceKey,
                createdAtEpochMs = tA,
                horizonEpochMs = tA + 18_000_000L
            )
        )
        reserveUnlockedNormalClaimOrThrow(alarmA.id, tA, "unlocked-r06")

        val worker1 = buildBootWorker(nowWallProvider = { tA + 5_000L }, nowElapsedProvider = { baseElapsedMs + 5_000L })
        assertEquals(ListenableWorker.Result.success(), worker1.doWork())
        assertTrue(inspectUnlockedRecords().isEmpty())
        val prunedSnapshot = snapshotJsonAdapter.fromJson(sessionRepository.getSessionById(completedSess.sessionId)!!.configurationSnapshotJson)!!
        assertTrue(
            "R06: CE binding must also be pruned after DE retirement",
            prunedSnapshot.unlockedClaimBindings.isNullOrEmpty()
        )

        // Repeat sweep must succeed cleanly and stay empty
        val worker2 = buildBootWorker(nowWallProvider = { tA + 6_000L }, nowElapsedProvider = { baseElapsedMs + 6_000L })
        assertEquals(ListenableWorker.Result.success(), worker2.doWork())
        assertTrue(inspectUnlockedRecords().isEmpty())
    }

    // R07: Normal nonce-bearing same-process dismiss still retires cleanly
    @Test
    fun R07_sameProcessNonceBearingDismiss_stillRetiresViaExistingPath() = runBlocking {
        val tA = baseWallMs
        val alarmA = saveTestAlarm(98_013L, nextTriggerTime = tA, repeating = false)
        val fireA = AlarmFireDismissContract.fireId(alarmA.id, tA)
        val nonceA = reserveUnlockedNormalClaimOrThrow(alarmA.id, tA, "unlocked-r07")

        val (controller, svc) = buildService()
        try {
            val lA = CompletableDeferred<Unit>()
            svc.testStartAlarmCompletionLatch = lA
            svc.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(
                    context, alarmA.id, tA, fireA, restoreEpoch = 7L, expectedGeneration = 1
                ).apply {
                    putExtra(AlarmService.EXTRA_UNLOCKED_CLAIM_NONCE, nonceA)
                },
                0, 1
            )
            awaitLatch(lA)
            assertEquals(nonceA, svc.currentUnlockedClaimNonce)

            val dA = CompletableDeferred<Unit>()
            setFieldIfPresent(svc, "testOnDismissActionCompletionLatch", dA)
            svc.onStartCommand(AlarmFireDismissContract.dismissServiceIntent(context, alarmA.id, tA, fireA), 0, 2)
            awaitLatch(dA)

            assertTrue(inspectUnlockedRecords().isEmpty())
        } finally {
            controller.destroy()
        }
    }

    // R08: Preserves non-terminal claims (FIRING/SNOOZED), UNKNOWN claims, gated BFU store, and V2 owner
    @Test
    fun R08_preservesNonTerminalSessionsUnknownClaimsGatedStoreAndV2Owner() = runBlocking {
        val tFiring = baseWallMs
        val tUnknown = baseWallMs + 1_000L
        val tGated = baseWallMs + 2_000L
        val alarmFiring = saveTestAlarm(98_014L, nextTriggerTime = tFiring, repeating = false)
        val alarmUnknown = saveTestAlarm(98_015L, nextTriggerTime = tUnknown, repeating = false)

        // 1. Non-terminal FIRING session & its unlocked claim (admitted via activeBridge for valid snapshot/seq)
        val startFiring = activeBridge.onStart(
            BridgeStartRequest(
                alarm = alarmFiring,
                settings = AppSettings(),
                effectiveNormalAutoSilenceMinutes = 10,
                fireId = AlarmFireDismissContract.fireId(alarmFiring.id, tFiring),
                canonicalBaseTriggerMs = tFiring,
                scheduledTargetEpochMs = tFiring,
                nowWallClockMs = tFiring,
                elapsedRealtimeMs = baseElapsedMs,
                bootCount = baseBootCount
            )
        )
        assertTrue(startFiring is SessionBridgeOutcome.CanonicalResult)
        reserveUnlockedNormalClaimOrThrow(alarmFiring.id, tFiring, "unlocked-r08-firing")

        // 2. UNKNOWN claim in unlocked store (even if session is COMPLETED) must NEVER be silently deleted
        val unknownCompletedSess = AlarmSessionEntity(
            sessionId = "sess-r08-unknown",
            admissionKey = "adm-r08-unknown",
            alarmId = alarmUnknown.id,
            originKind = "NORMAL",
            originScheduleKind = "ONE_TIME",
            generation = 1,
            revision = 1,
            fireId = AlarmFireDismissContract.fireId(alarmUnknown.id, tUnknown),
            occurrenceKey = "occ-r08-unknown",
            canonicalBaseTriggerMs = tUnknown,
            scheduledTargetEpochMs = tUnknown,
            sessionState = AlarmSessionState.COMPLETED.name,
            sessionVersion = 2L,
            creationSequence = 99L,
            createdAtEpochMs = tUnknown,
            createdElapsedRealtimeMs = baseElapsedMs,
            bootCount = baseBootCount,
            updatedAtEpochMs = tUnknown + 1_000L,
            absoluteDeadlineEpochMs = tUnknown + 18_000_000L,
            configurationSnapshotJson = "{}",
            terminalReason = "DISMISSED",
            completedAtEpochMs = tUnknown + 1_000L
        )
        sessionRepository.admitSession(
            unknownCompletedSess,
            AlarmAdmissionTombstoneEntity(
                admissionKey = "adm-r08-unknown",
                alarmId = alarmUnknown.id,
                sessionId = unknownCompletedSess.sessionId,
                occurrenceKey = unknownCompletedSess.occurrenceKey,
                createdAtEpochMs = tUnknown,
                horizonEpochMs = tUnknown + 18_000_000L
            )
        )
        val uNonce = reserveUnlockedNormalClaimOrThrow(alarmUnknown.id, tUnknown, "unlocked-r08-unknown")
        DirectBootLegacyClaimStore.transitionUnlockedClaim(
            context = deContext,
            key = com.sysadmindoc.alarmclock.directboot.OutputOccurrenceKey(alarmUnknown.id, tUnknown, 0),
            expectedFrom = LegacyClaimState.START_REQUESTED,
            toState = LegacyClaimState.UNKNOWN,
            expectedNonce = uNonce,
            newNonce = uNonce,
            processSessionToken = "proc-prev",
            bootCount = baseBootCount
        )

        // 3. Gated BFU claim in KEY_LEGACY_CLAIM_STORE_PAYLOAD must remain untouched
        val gatedRes = DirectBootLegacyClaimStore.writeInitialClaim(
            deContext,
            LegacyClaimRecord(
                alarmId = 98_016L,
                scheduledAt = tGated,
                refireCount = 0,
                source = LegacyClaimSource.DIRECT_BOOT_RECEIVER,
                claimNonce = "gated-r08",
                processSessionToken = "proc-bfu",
                bootCount = baseBootCount,
                state = LegacyClaimState.START_REQUESTED
            )
        )
        assertTrue(gatedRes is LegacyClaimWriteResult.Committed)

        // 4. V2 DurableOwner for separate alarm must remain untouched
        val ownerRes = DirectBootDurableOwnerStore.write(
            deContext,
            DirectBootDurableOwner(
                state = OwnerState.V2_ACTIVE,
                ownerSeq = 0L,
                activeSession = ActiveOwnerSession(
                    alarmId = 98_017L,
                    triggerTime = tGated + 5_000L,
                    generation = 1,
                    instanceToken = "v2-r08",
                    restoreEpoch = 7L
                ),
                updatedAtEpochMs = tGated + 5_000L
            )
        )
        assertTrue(ownerRes is OwnerWriteResult.Success)

        val worker = buildBootWorker(nowWallProvider = { baseWallMs + 10_000L }, nowElapsedProvider = { baseElapsedMs + 10_000L })
        assertEquals(ListenableWorker.Result.success(), worker.doWork())

        val unlockedRemaining = inspectUnlockedRecords()
        assertTrue("Non-terminal FIRING claim must be preserved", unlockedRemaining.any { it.alarmId == alarmFiring.id })
        assertTrue(
            "UNKNOWN claim must be preserved",
            unlockedRemaining.any { it.alarmId == alarmUnknown.id && it.state == LegacyClaimState.UNKNOWN }
        )
        val gatedState = DirectBootLegacyClaimStore.inspectStorageState(deContext)
        assertTrue(
            "Gated BFU claim must remain untouched",
            gatedState is LegacyClaimStorageState.ValidWithRecords && gatedState.records.any { it.alarmId == 98_016L }
        )
        val ownerRead = DirectBootDurableOwnerStore.read(deContext)
        assertTrue(
            "V2 DurableOwner must remain intact",
            ownerRead is com.sysadmindoc.alarmclock.directboot.OwnerReadResult.Success &&
                ownerRead.owner.activeSession?.alarmId == 98_017L
        )
    }

    // R09: 35 sequential recovered completions never exhaust MAX_CAPACITY=32 in KEY_UNLOCKED_LEGACY_CLAIM
    @Test
    fun R09_thirtyFiveSequentialRecoveredCompletions_neverExhaustCapacity32() = runBlocking {
        for (i in 1..35) {
            val t = baseWallMs + i * 60_000L
            val el = baseElapsedMs + i * 60_000L
            val alarm = saveTestAlarm(98_100L + i, nextTriggerTime = t, repeating = false)
            val fireId = AlarmFireDismissContract.fireId(alarm.id, t)
            val nonce = reserveUnlockedNormalClaimOrThrow(alarm.id, t, "unlocked-r09-$i")

            val (_, svc1) = buildService(clockProvider = { Triple(t, el, baseBootCount) })
            val lStart = CompletableDeferred<Unit>()
            svc1.testStartAlarmCompletionLatch = lStart
            svc1.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(
                    context, alarm.id, t, fireId, restoreEpoch = 7L, expectedGeneration = 1
                ).apply {
                    putExtra(AlarmService.EXTRA_UNLOCKED_CLAIM_NONCE, nonce)
                },
                0, i * 2 - 1
            )
            awaitLatch(lStart)
            simulateSameBootProcessDeath(activeBridge)

            val election = activeBridge.electForegroundOwner(t + 1_000L, el + 1_000L, baseBootCount)
                as LifoForegroundElectionResult.ForegroundOwner
            val env = AlarmFireDismissContract.CanonicalEnvelope.fromSession(election.session, election.ownerLease)
            val (c2, svc2) = buildService(clockProvider = { Triple(t + 2_000L, el + 2_000L, baseBootCount) })
            try {
                val dLatch = CompletableDeferred<Unit>()
                setFieldIfPresent(svc2, "testOnDismissActionCompletionLatch", dLatch)
                svc2.onStartCommand(
                    AlarmFireDismissContract.dismissServiceIntent(context, alarm.id, t, fireId, canonicalEnvelope = env),
                    0, i * 2
                )
                awaitLatch(dLatch)
            } finally {
                c2.destroy()
            }
            assertEquals(
                "R09: Iteration $i must leave 0 unlocked claims so capacity 32 is never exhausted",
                0,
                inspectUnlockedRecords().size
            )
        }
    }

    // A1: Revision-only edit (same alarmId, same scheduledAt, unchanged generation=1, revision bumped 1->2) preserves DE claim
    @Test
    fun A1_revisionOnlyEdit_preservesSuccessorUnlockedClaim() = runBlocking {
        val tA = baseWallMs
        val alarmV1 = saveTestAlarm(98_201L, nextTriggerTime = tA, repeating = false, generation = 1, revision = 1)
        val fireA = AlarmFireDismissContract.fireId(alarmV1.id, tA)
        val nonceOld = "unlocked-a1-old"

        // Completed canonical session at revision=1 with valid Option C binding
        val completedSess = AlarmSessionEntity(
            sessionId = "sess-a1",
            admissionKey = "adm-a1",
            alarmId = alarmV1.id,
            originKind = "NORMAL",
            originScheduleKind = "ONE_TIME",
            generation = 1,
            revision = 1,
            fireId = fireA,
            occurrenceKey = "occ-a1",
            canonicalBaseTriggerMs = tA,
            scheduledTargetEpochMs = tA,
            sessionState = AlarmSessionState.COMPLETED.name,
            sessionVersion = 2L,
            creationSequence = 1L,
            createdAtEpochMs = tA,
            createdElapsedRealtimeMs = baseElapsedMs,
            bootCount = baseBootCount,
            updatedAtEpochMs = tA + 2_000L,
            absoluteDeadlineEpochMs = tA + 18_000_000L,
            configurationSnapshotJson = buildSnapshotJsonWithBindings(
                alarmV1,
                listOf(
                    UnlockedClaimBindingEntry(
                        alarmId = alarmV1.id,
                        scheduledAtMs = tA,
                        refireCount = 0,
                        claimNonce = nonceOld,
                        restoreEpoch = 7L,
                        generation = 1,
                        originKind = "NORMAL"
                    )
                )
            ),
            terminalReason = "DISMISSED",
            completedAtEpochMs = tA + 2_000L
        )
        sessionRepository.admitSession(
            completedSess,
            AlarmAdmissionTombstoneEntity(
                admissionKey = "adm-a1",
                alarmId = alarmV1.id,
                sessionId = completedSess.sessionId,
                occurrenceKey = completedSess.occurrenceKey,
                createdAtEpochMs = tA,
                horizonEpochMs = tA + 18_000_000L
            )
        )

        // User edits alarm: ONLY secondary field (label) changes -> revision bumps 1 -> 2, generation stays 1, nextTriggerTime == tA
        alarmRepository.save(alarmV1.copy(label = "Updated Label Only", isEnabled = true, nextTriggerTime = tA))
        reserveUnlockedNormalClaimOrThrow(alarmV1.id, tA, nonceOld, restoreEpoch = 7L, expectedGeneration = 1)

        val worker = buildBootWorker(nowWallProvider = { tA + 5_000L }, nowElapsedProvider = { baseElapsedMs + 5_000L })
        assertEquals(ListenableWorker.Result.success(), worker.doWork())

        val remaining = inspectUnlockedRecords()
        assertEquals(1, remaining.size)
        assertEquals(nonceOld, remaining.single().claimNonce)
    }

    // A2: RestoreEpoch advance/mismatch & unresolved restore journal file fail closed and preserve DE claim
    @Test
    fun A2_restoreEpochMismatchAndUnresolvedJournal_failClosedWithoutRetiringClaim() = runBlocking {
        val tA = baseWallMs
        val alarmA = saveTestAlarm(98_202L, nextTriggerTime = tA, repeating = false)
        val fireA = AlarmFireDismissContract.fireId(alarmA.id, tA)
        val nonceA = reserveUnlockedNormalClaimOrThrow(alarmA.id, tA, "unlocked-a2", restoreEpoch = 7L, expectedGeneration = 1)

        activeBridge.onStart(
            BridgeStartRequest(
                alarm = alarmA,
                settings = AppSettings(),
                effectiveNormalAutoSilenceMinutes = 10,
                fireId = fireA,
                canonicalBaseTriggerMs = tA,
                scheduledTargetEpochMs = tA,
                nowWallClockMs = tA,
                elapsedRealtimeMs = baseElapsedMs,
                bootCount = baseBootCount,
                incomingExpectedGeneration = 1,
                incomingRestoreEpoch = 7L,
                incomingUnlockedClaimNonce = nonceA
            )
        )
        val election = activeBridge.electForegroundOwner(tA + 100L, baseElapsedMs + 100L, baseBootCount)
            as LifoForegroundElectionResult.ForegroundOwner
        activeBridge.onStop(
            com.sysadmindoc.alarmclock.domain.session.BridgeTerminalRequest(
                sessionId = election.session.sessionId,
                expectedVersion = election.session.sessionVersion,
                expectedState = election.session.sessionState,
                expectedAdmissionKey = election.session.admissionKey,
                expectedGeneration = election.session.generation,
                expectedRevision = election.session.revision,
                nowWallClockMs = tA + 2_000L,
                elapsedRealtimeMs = baseElapsedMs + 2_000L,
                bootCount = baseBootCount,
                expectedOwnerLease = election.ownerLease
            )
        )

        // 1) Unresolved restore journal file blocks BootRescheduleWorker sweep fail-closed (returns Result.retry())
        val journalFile = java.io.File(context.filesDir, RestoreJournalCoordinator.JOURNAL_FILENAME)
        journalFile.writeText("""{"formatVersion":1,"phase":"PREPARED"}""")
        val worker = buildBootWorker(nowWallProvider = { tA + 5_000L }, nowElapsedProvider = { baseElapsedMs + 5_000L })
        assertEquals(ListenableWorker.Result.retry(), worker.doWork())
        assertEquals("Unresolved restore journal must preserve DE claim", 1, inspectUnlockedRecords().size)
        journalFile.delete()

        // 2) Bumped ScheduleAuthorityMeta.restoreEpoch (7 -> 8) blocks retirement in both BootWorker and DE store
        db.scheduleAuthorityDao().insertMeta(
            ScheduleAuthorityMeta(id = 1, restoreEpoch = 8L, bootstrapState = "INITIALIZED")
        )
        assertEquals(ListenableWorker.Result.success(), worker.doWork())
        assertEquals("Bumped restoreEpoch must preserve DE claim", 1, inspectUnlockedRecords().size)

        // 3) Restoring meta epoch back to 7 allows retirement to complete cleanly
        db.scheduleAuthorityDao().insertMeta(
            ScheduleAuthorityMeta(id = 1, restoreEpoch = 7L, bootstrapState = "INITIALIZED")
        )
        assertEquals(ListenableWorker.Result.success(), worker.doWork())
        assertTrue("Matching restoreEpoch and clean journal must retire DE claim", inspectUnlockedRecords().isEmpty())
    }

    // A3: Same occurrence where DE holds replacement claimNonce "n2" while CE binds "n1" rejects retirement
    @Test
    fun A3_replacedDeClaimNonce_rejectsRetirementAndPreservesReplacement() = runBlocking {
        val tA = baseWallMs
        val alarmA = saveTestAlarm(98_203L, nextTriggerTime = tA, repeating = false)
        val fireA = AlarmFireDismissContract.fireId(alarmA.id, tA)
        val boundNonce = "unlocked-a3-n1"
        val liveReplacementNonce = "unlocked-a3-n2"

        val admitted = activeBridge.onStart(
            BridgeStartRequest(
                alarm = alarmA,
                settings = AppSettings(),
                effectiveNormalAutoSilenceMinutes = 10,
                fireId = fireA,
                canonicalBaseTriggerMs = tA,
                scheduledTargetEpochMs = tA,
                nowWallClockMs = tA,
                elapsedRealtimeMs = baseElapsedMs,
                bootCount = baseBootCount,
                incomingExpectedGeneration = 1,
                incomingRestoreEpoch = 7L,
                incomingUnlockedClaimNonce = boundNonce
            )
        )
        assertTrue(admitted is SessionBridgeOutcome.CanonicalResult)
        val election = activeBridge.electForegroundOwner(tA + 100L, baseElapsedMs + 100L, baseBootCount)
            as LifoForegroundElectionResult.ForegroundOwner
        activeBridge.onStop(
            com.sysadmindoc.alarmclock.domain.session.BridgeTerminalRequest(
                sessionId = election.session.sessionId,
                expectedVersion = election.session.sessionVersion,
                expectedState = election.session.sessionState,
                expectedAdmissionKey = election.session.admissionKey,
                expectedGeneration = election.session.generation,
                expectedRevision = election.session.revision,
                nowWallClockMs = tA + 2_000L,
                elapsedRealtimeMs = baseElapsedMs + 2_000L,
                bootCount = baseBootCount,
                expectedOwnerLease = election.ownerLease
            )
        )

        reserveUnlockedNormalClaimOrThrow(alarmA.id, tA, liveReplacementNonce, restoreEpoch = 7L, expectedGeneration = 1)
        val worker = buildBootWorker(nowWallProvider = { tA + 5_000L }, nowElapsedProvider = { baseElapsedMs + 5_000L })
        assertEquals(ListenableWorker.Result.success(), worker.doWork())

        val remaining = inspectUnlockedRecords()
        assertEquals(1, remaining.size)
        assertEquals(liveReplacementNonce, remaining.single().claimNonce)
    }

    // A4a: CE witness -> DE swap race before storageLock fails closed on claimNonce mismatch
    @Test
    fun A4a_ceToDeSwapRace_beforeStorageLock_preservesSwappedClaim() = runBlocking {
        val tA = baseWallMs
        val alarmA = saveTestAlarm(98_204L, nextTriggerTime = tA, repeating = false)
        val fireA = AlarmFireDismissContract.fireId(alarmA.id, tA)
        val nonceN1 = reserveUnlockedNormalClaimOrThrow(alarmA.id, tA, "unlocked-a4a-n1", restoreEpoch = 7L, expectedGeneration = 1)

        activeBridge.onStart(
            BridgeStartRequest(
                alarm = alarmA,
                settings = AppSettings(),
                effectiveNormalAutoSilenceMinutes = 10,
                fireId = fireA,
                canonicalBaseTriggerMs = tA,
                scheduledTargetEpochMs = tA,
                nowWallClockMs = tA,
                elapsedRealtimeMs = baseElapsedMs,
                bootCount = baseBootCount,
                incomingExpectedGeneration = 1,
                incomingRestoreEpoch = 7L,
                incomingUnlockedClaimNonce = nonceN1
            )
        )
        val election = activeBridge.electForegroundOwner(tA + 100L, baseElapsedMs + 100L, baseBootCount)
            as LifoForegroundElectionResult.ForegroundOwner
        activeBridge.onStop(
            com.sysadmindoc.alarmclock.domain.session.BridgeTerminalRequest(
                sessionId = election.session.sessionId,
                expectedVersion = election.session.sessionVersion,
                expectedState = election.session.sessionState,
                expectedAdmissionKey = election.session.admissionKey,
                expectedGeneration = election.session.generation,
                expectedRevision = election.session.revision,
                nowWallClockMs = tA + 2_000L,
                elapsedRealtimeMs = baseElapsedMs + 2_000L,
                bootCount = baseBootCount,
                expectedOwnerLease = election.ownerLease
            )
        )

        var hookFired = false
        DirectBootLegacyClaimStore.testBeforeRecoveredRetirementLockHook = {
            if (!hookFired) {
                hookFired = true
                assertTrue(
                    DirectBootLegacyClaimStore.completeAndRetireUnlockedTerminal(
                        deContext,
                        OutputOccurrenceKey(alarmA.id, tA, 0),
                        nonceN1,
                        com.sysadmindoc.alarmclock.directboot.LegacyTerminalOutcome.CONSUMED_DISMISSED
                    )
                )
                reserveUnlockedNormalClaimOrThrow(alarmA.id, tA, "unlocked-a4a-n2", restoreEpoch = 7L, expectedGeneration = 1)
            }
        }
        try {
            val worker = buildBootWorker(nowWallProvider = { tA + 5_000L }, nowElapsedProvider = { baseElapsedMs + 5_000L })
            assertEquals(ListenableWorker.Result.success(), worker.doWork())
            assertTrue(hookFired)
            val remaining = inspectUnlockedRecords()
            assertEquals(1, remaining.size)
            assertEquals("unlocked-a4a-n2", remaining.single().claimNonce)
        } finally {
            DirectBootLegacyClaimStore.testBeforeRecoveredRetirementLockHook = null
        }
    }

    // A4b: CE witness -> DE restoreEpoch advance race before storageLock fails closed via liveCeAuthorityFence
    @Test
    fun A4b_ceToDeRestoreEpochRace_failsLiveCeAuthorityFence() = runBlocking {
        val tA = baseWallMs
        val alarmA = saveTestAlarm(98_205L, nextTriggerTime = tA, repeating = false)
        val fireA = AlarmFireDismissContract.fireId(alarmA.id, tA)
        val nonceN1 = reserveUnlockedNormalClaimOrThrow(alarmA.id, tA, "unlocked-a4b-n1", restoreEpoch = 7L, expectedGeneration = 1)

        activeBridge.onStart(
            BridgeStartRequest(
                alarm = alarmA,
                settings = AppSettings(),
                effectiveNormalAutoSilenceMinutes = 10,
                fireId = fireA,
                canonicalBaseTriggerMs = tA,
                scheduledTargetEpochMs = tA,
                nowWallClockMs = tA,
                elapsedRealtimeMs = baseElapsedMs,
                bootCount = baseBootCount,
                incomingExpectedGeneration = 1,
                incomingRestoreEpoch = 7L,
                incomingUnlockedClaimNonce = nonceN1
            )
        )
        val election = activeBridge.electForegroundOwner(tA + 100L, baseElapsedMs + 100L, baseBootCount)
            as LifoForegroundElectionResult.ForegroundOwner
        activeBridge.onStop(
            com.sysadmindoc.alarmclock.domain.session.BridgeTerminalRequest(
                sessionId = election.session.sessionId,
                expectedVersion = election.session.sessionVersion,
                expectedState = election.session.sessionState,
                expectedAdmissionKey = election.session.admissionKey,
                expectedGeneration = election.session.generation,
                expectedRevision = election.session.revision,
                nowWallClockMs = tA + 2_000L,
                elapsedRealtimeMs = baseElapsedMs + 2_000L,
                bootCount = baseBootCount,
                expectedOwnerLease = election.ownerLease
            )
        )

        var hookFired = false
        DirectBootLegacyClaimStore.testBeforeRecoveredRetirementLockHook = {
            if (!hookFired) {
                hookFired = true
                runBlocking {
                    db.scheduleAuthorityDao().insertMeta(
                        ScheduleAuthorityMeta(id = 1, restoreEpoch = 8L, bootstrapState = "INITIALIZED")
                    )
                }
            }
        }
        try {
            val worker = buildBootWorker(nowWallProvider = { tA + 5_000L }, nowElapsedProvider = { baseElapsedMs + 5_000L })
            assertEquals(ListenableWorker.Result.success(), worker.doWork())
            assertTrue(hookFired)
            val remaining = inspectUnlockedRecords()
            assertEquals("liveCeAuthorityFence must block retirement when restoreEpoch advances mid-flight", 1, remaining.size)
            assertEquals(nonceN1, remaining.single().claimNonce)
        } finally {
            DirectBootLegacyClaimStore.testBeforeRecoveredRetirementLockHook = null
        }
    }

    // A5: Process death -> Snooze (config immutability) -> SnoozeRefire -> LIFO background/promotion -> clean retirement
    @Test
    fun A5_processDeath_snoozeRefire_andLifoBackgroundPromotion_retiresBoundClaimsWithoutLeak() = runBlocking {
        val tA = baseWallMs
        val tSnooze = tA + 300_000L
        val tB = tSnooze + 10_000L
        var clock = Triple(tA, baseElapsedMs, baseBootCount)
        val alarmA = saveTestAlarm(98_206L, nextTriggerTime = tA, repeating = false)
        val alarmB = saveTestAlarm(98_207L, nextTriggerTime = tB, repeating = false)
        val fireA = AlarmFireDismissContract.fireId(alarmA.id, tA)
        val fireB = AlarmFireDismissContract.fireId(alarmB.id, tB)
        val nonceA1 = reserveUnlockedNormalClaimOrThrow(alarmA.id, tA, "unlocked-a5-n1")

        // 1. Fire A in Process 1
        val (_, svc1) = buildService(clockProvider = { clock })
        val lA = CompletableDeferred<Unit>()
        svc1.testStartAlarmCompletionLatch = lA
        svc1.onStartCommand(
            AlarmFireDismissContract.startServiceIntent(
                context, alarmA.id, tA, fireA, restoreEpoch = 7L, expectedGeneration = 1
            ).apply {
                putExtra(AlarmService.EXTRA_UNLOCKED_CLAIM_NONCE, nonceA1)
            },
            0, 1
        )
        awaitLatch(lA)
        val initialSession = sessionRepository.getActiveSessionsForAlarm(alarmA.id).single()
        val initialSnap = snapshotJsonAdapter.fromJson(initialSession.configurationSnapshotJson)!!
        assertEquals(1, initialSnap.unlockedClaimBindings?.size)

        // 2. Process death, recover foreground, Snooze A (without memory nonce!) -> nonceA1 retired & pruned
        simulateSameBootProcessDeath(activeBridge)
        clock = Triple(tA + 2_000L, baseElapsedMs + 2_000L, baseBootCount)
        val elec1 = activeBridge.electForegroundOwner(clock.first, clock.second, baseBootCount)
            as LifoForegroundElectionResult.ForegroundOwner
        val env1 = AlarmFireDismissContract.CanonicalEnvelope.fromSession(elec1.session, elec1.ownerLease)
        val (c2, svc2) = buildService(clockProvider = { clock })
        try {
            val sLatch = CompletableDeferred<Unit>()
            svc2.testOnSnoozeActionCompletionLatch = sLatch
            svc2.onStartCommand(
                AlarmFireDismissContract.snoozeServiceIntent(
                    context, alarmA.id, tA, fireA, snoozeAtMillis = tSnooze, canonicalEnvelope = env1
                ),
                0, 2
            )
            awaitLatch(sLatch)
        } finally {
            c2.destroy()
        }
        assertTrue("Initial fire claim must be retired & pruned on Snooze", inspectUnlockedRecords().isEmpty())
        val snoozedSess = sessionRepository.getSessionById(initialSession.sessionId)!!
        val snoozedSnap = snapshotJsonAdapter.fromJson(snoozedSess.configurationSnapshotJson)!!
        assertTrue(snoozedSnap.unlockedClaimBindings.isNullOrEmpty())
        assertEquals(initialSnap.label, snoozedSnap.label)
        assertEquals(initialSnap.autoSilenceMinutes, snoozedSnap.autoSilenceMinutes)
        assertEquals(initialSnap.snoozeDurationMinutes, snoozedSnap.snoozeDurationMinutes)

        // 3. SnoozeRefire of A at tSnooze with new DE claim nonceA2 -> B preempts A to PAUSED_BG -> A's nonceA2 preserved
        clock = Triple(tSnooze, baseElapsedMs + 300_000L, baseBootCount)
        val snoozeIssueToken = activeBridge.findActiveSnoozeTokenForSession(snoozedSess)
        val nonceA2 = reserveUnlockedNormalClaimOrThrow(alarmA.id, tSnooze, "unlocked-a5-n2")
        val (c3, svc3) = buildService(clockProvider = { clock })
        try {
            val lRefire = CompletableDeferred<Unit>()
            svc3.testStartAlarmCompletionLatch = lRefire
            svc3.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(
                    context, alarmA.id, tSnooze, fireA,
                    restoreEpoch = 7L,
                    expectedGeneration = 1,
                    issueToken = snoozeIssueToken
                ).apply {
                    putExtra(AlarmService.EXTRA_UNLOCKED_CLAIM_NONCE, nonceA2)
                },
                0, 3
            )
            awaitLatch(lRefire)

            clock = Triple(tB, baseElapsedMs + 310_000L, baseBootCount)
            val nonceB = reserveUnlockedNormalClaimOrThrow(alarmB.id, tB, "unlocked-a5-b")
            val lB = CompletableDeferred<Unit>()
            svc3.testStartAlarmCompletionLatch = lB
            svc3.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(
                    context, alarmB.id, tB, fireB, restoreEpoch = 7L, expectedGeneration = 1
                ).apply {
                    putExtra(AlarmService.EXTRA_UNLOCKED_CLAIM_NONCE, nonceB)
                },
                0, 4
            )
            awaitLatch(lB)
            // Backgrounded A's SnoozeRefire claim MUST stay alive while B is active
            assertEquals(setOf(nonceA2, nonceB), inspectUnlockedRecords().map { it.claimNonce }.toSet())

            // Dismiss B -> promotes A (currentUnlockedClaimNonce = null), A's nonceA2 still preserved until A dismisses
            clock = Triple(tB + 2_000L, baseElapsedMs + 312_000L, baseBootCount)
            val dB = CompletableDeferred<Unit>()
            setFieldIfPresent(svc3, "testOnDismissActionCompletionLatch", dB)
            svc3.onStartCommand(AlarmFireDismissContract.dismissServiceIntent(context, alarmB.id, tB, fireB), 0, 5)
            awaitLatch(dB)
            assertEquals(listOf(nonceA2), inspectUnlockedRecords().map { it.claimNonce })

            // Dismiss promoted A -> retires nonceA2 cleanly using durable SnoozeRefire binding
            clock = Triple(tB + 4_000L, baseElapsedMs + 314_000L, baseBootCount)
            val dA = CompletableDeferred<Unit>()
            setFieldIfPresent(svc3, "testOnDismissActionCompletionLatch", dA)
            svc3.onStartCommand(AlarmFireDismissContract.dismissServiceIntent(context, alarmA.id, tSnooze, fireA), 0, 6)
            awaitLatch(dA)
            assertTrue("All claims must be retired after B and promoted SnoozeRefire A dismiss", inspectUnlockedRecords().isEmpty())
            val finalASnap = snapshotJsonAdapter.fromJson(sessionRepository.getSessionById(initialSession.sessionId)!!.configurationSnapshotJson)!!
            assertTrue(finalASnap.unlockedClaimBindings.isNullOrEmpty())
        } finally {
            c3.destroy()
        }
    }

    // A6: Pre-Option-C "{}" snapshot, corrupt snapshot JSON, UNKNOWN DE claim, and V2 stores fail closed
    @Test
    fun A6_preOptionCSnapshot_corruptJson_andUnknownClaim_failClosedPreserved() = runBlocking {
        val t1 = baseWallMs
        val t2 = baseWallMs + 1_000L
        val t3 = baseWallMs + 2_000L
        val a1 = saveTestAlarm(98_208L, nextTriggerTime = t1, repeating = false)
        val a2 = saveTestAlarm(98_209L, nextTriggerTime = t2, repeating = false)
        val a3 = saveTestAlarm(98_210L, nextTriggerTime = t3, repeating = false)

        // 1. Pre-Option-C "{}" (missing unlockedClaimBindings)
        sessionRepository.admitSession(
            AlarmSessionEntity(
                sessionId = "sess-a6-legacy",
                admissionKey = "adm-a6-legacy",
                alarmId = a1.id,
                originKind = "NORMAL",
                originScheduleKind = "ONE_TIME",
                generation = 1,
                revision = 1,
                fireId = AlarmFireDismissContract.fireId(a1.id, t1),
                occurrenceKey = "occ-a6-legacy",
                canonicalBaseTriggerMs = t1,
                scheduledTargetEpochMs = t1,
                sessionState = AlarmSessionState.COMPLETED.name,
                sessionVersion = 2L,
                creationSequence = 1L,
                createdAtEpochMs = t1,
                createdElapsedRealtimeMs = baseElapsedMs,
                bootCount = baseBootCount,
                updatedAtEpochMs = t1 + 1_000L,
                absoluteDeadlineEpochMs = t1 + 18_000_000L,
                configurationSnapshotJson = "{}",
                terminalReason = "DISMISSED",
                completedAtEpochMs = t1 + 1_000L
            ),
            AlarmAdmissionTombstoneEntity("adm-a6-legacy", a1.id, "sess-a6-legacy", "occ-a6-legacy", t1, t1 + 18_000_000L)
        )
        reserveUnlockedNormalClaimOrThrow(a1.id, t1, "unlocked-a6-legacy")

        // 2. Corrupt JSON
        sessionRepository.admitSession(
            AlarmSessionEntity(
                sessionId = "sess-a6-corrupt",
                admissionKey = "adm-a6-corrupt",
                alarmId = a2.id,
                originKind = "NORMAL",
                originScheduleKind = "ONE_TIME",
                generation = 1,
                revision = 1,
                fireId = AlarmFireDismissContract.fireId(a2.id, t2),
                occurrenceKey = "occ-a6-corrupt",
                canonicalBaseTriggerMs = t2,
                scheduledTargetEpochMs = t2,
                sessionState = AlarmSessionState.COMPLETED.name,
                sessionVersion = 2L,
                creationSequence = 2L,
                createdAtEpochMs = t2,
                createdElapsedRealtimeMs = baseElapsedMs,
                bootCount = baseBootCount,
                updatedAtEpochMs = t2 + 1_000L,
                absoluteDeadlineEpochMs = t2 + 18_000_000L,
                configurationSnapshotJson = "{corrupt-json",
                terminalReason = "DISMISSED",
                completedAtEpochMs = t2 + 1_000L
            ),
            AlarmAdmissionTombstoneEntity("adm-a6-corrupt", a2.id, "sess-a6-corrupt", "occ-a6-corrupt", t2, t2 + 18_000_000L)
        )
        reserveUnlockedNormalClaimOrThrow(a2.id, t2, "unlocked-a6-corrupt")

        // 3. Valid binding, but DE claim is UNKNOWN
        sessionRepository.admitSession(
            AlarmSessionEntity(
                sessionId = "sess-a6-unknown",
                admissionKey = "adm-a6-unknown",
                alarmId = a3.id,
                originKind = "NORMAL",
                originScheduleKind = "ONE_TIME",
                generation = 1,
                revision = 1,
                fireId = AlarmFireDismissContract.fireId(a3.id, t3),
                occurrenceKey = "occ-a6-unknown",
                canonicalBaseTriggerMs = t3,
                scheduledTargetEpochMs = t3,
                sessionState = AlarmSessionState.COMPLETED.name,
                sessionVersion = 2L,
                creationSequence = 3L,
                createdAtEpochMs = t3,
                createdElapsedRealtimeMs = baseElapsedMs,
                bootCount = baseBootCount,
                updatedAtEpochMs = t3 + 1_000L,
                absoluteDeadlineEpochMs = t3 + 18_000_000L,
                configurationSnapshotJson = buildSnapshotJsonWithBindings(
                    a3,
                    listOf(UnlockedClaimBindingEntry(a3.id, t3, 0, "unlocked-a6-unknown", 7L, 1, "NORMAL"))
                ),
                terminalReason = "DISMISSED",
                completedAtEpochMs = t3 + 1_000L
            ),
            AlarmAdmissionTombstoneEntity("adm-a6-unknown", a3.id, "sess-a6-unknown", "occ-a6-unknown", t3, t3 + 18_000_000L)
        )
        val uNonce = reserveUnlockedNormalClaimOrThrow(a3.id, t3, "unlocked-a6-unknown")
        DirectBootLegacyClaimStore.transitionUnlockedClaim(
            deContext,
            OutputOccurrenceKey(a3.id, t3, 0),
            LegacyClaimState.START_REQUESTED,
            LegacyClaimState.UNKNOWN,
            uNonce,
            uNonce,
            "proc-prev",
            baseBootCount
        )

        val worker = buildBootWorker(nowWallProvider = { baseWallMs + 10_000L }, nowElapsedProvider = { baseElapsedMs + 10_000L })
        assertEquals(ListenableWorker.Result.success(), worker.doWork())

        assertEquals(
            setOf("unlocked-a6-legacy", "unlocked-a6-corrupt", "unlocked-a6-unknown"),
            inspectUnlockedRecords().map { it.claimNonce }.toSet()
        )
    }

    // C1: Phase 2 crash-recovery prunes orphan CE unlockedClaimBindings on COMPLETED and SNOOZED sessions when DE store is Absent/Empty
    @Test
    fun C1_phase2CrashRecoveryPrune_cleansOrphanBindingsOnCompletedAndSnoozedEvenWhenDeStoreEmpty() = runBlocking {
        val t1 = baseWallMs
        val t2 = baseWallMs + 1_000L
        val a1 = saveTestAlarm(98_211L, nextTriggerTime = t1, repeating = false)
        val a2 = saveTestAlarm(98_212L, nextTriggerTime = t2, repeating = false)

        // Completed session still has stale binding after crash between DE retirement and CE prune
        sessionRepository.admitSession(
            AlarmSessionEntity(
                sessionId = "sess-c1-comp",
                admissionKey = "adm-c1-comp",
                alarmId = a1.id,
                originKind = "NORMAL",
                originScheduleKind = "ONE_TIME",
                generation = 1,
                revision = 1,
                fireId = AlarmFireDismissContract.fireId(a1.id, t1),
                occurrenceKey = "occ-c1-comp",
                canonicalBaseTriggerMs = t1,
                scheduledTargetEpochMs = t1,
                sessionState = AlarmSessionState.COMPLETED.name,
                sessionVersion = 2L,
                creationSequence = 1L,
                createdAtEpochMs = t1,
                createdElapsedRealtimeMs = baseElapsedMs,
                bootCount = baseBootCount,
                updatedAtEpochMs = t1 + 1_000L,
                absoluteDeadlineEpochMs = t1 + 18_000_000L,
                configurationSnapshotJson = buildSnapshotJsonWithBindings(
                    a1,
                    listOf(UnlockedClaimBindingEntry(a1.id, t1, 0, "orphan-c1-1", 7L, 1, "NORMAL"))
                ),
                terminalReason = "DISMISSED",
                completedAtEpochMs = t1 + 1_000L
            ),
            AlarmAdmissionTombstoneEntity("adm-c1-comp", a1.id, "sess-c1-comp", "occ-c1-comp", t1, t1 + 18_000_000L)
        )
        // SNOOZED session with valid snooze token/intent & OS slot still has initial-fire stale binding (simulating crash between DE retirement and CE prune)
        val t2Snooze = t2 + 300_000L
        val fire2 = AlarmFireDismissContract.fireId(a2.id, t2)
        val nonce2Initial = reserveUnlockedNormalClaimOrThrow(a2.id, t2, "orphan-c1-2", restoreEpoch = 7L, expectedGeneration = 1)
        activeBridge.onStart(
            BridgeStartRequest(
                alarm = a2,
                settings = AppSettings(),
                effectiveNormalAutoSilenceMinutes = 10,
                fireId = fire2,
                canonicalBaseTriggerMs = t2,
                scheduledTargetEpochMs = t2,
                nowWallClockMs = t2,
                elapsedRealtimeMs = baseElapsedMs,
                bootCount = baseBootCount,
                incomingExpectedGeneration = 1,
                incomingRestoreEpoch = 7L,
                incomingUnlockedClaimNonce = nonce2Initial
            )
        )
        val elec2 = activeBridge.electForegroundOwner(t2 + 100L, baseElapsedMs + 100L, baseBootCount)
            as LifoForegroundElectionResult.ForegroundOwner
        val snoozeScheduler = buildRealScheduler()
        val armOutcome = snoozeScheduler.scheduleCanonicalSnoozeTokenized(
            bridgeAuthority = activeAuthority,
            request = com.sysadmindoc.alarmclock.domain.CanonicalSnoozeScheduleRequest(
                sessionId = elec2.session.sessionId,
                sessionAdmissionKey = elec2.session.admissionKey,
                alarmId = a2.id,
                snoozeAtMillis = t2Snooze,
                snoozeIssueToken = java.util.UUID.randomUUID().toString(),
                originalFireId = fire2,
                originalScheduledAt = t2,
                expectedAlarmGeneration = a2.generation,
                expectedSessionRevision = a2.revision,
                nowMs = t2 + 500L
            )
        ) as com.sysadmindoc.alarmclock.domain.CanonicalSnoozeArmOutcome.Armed
        activeBridge.onSnooze(
            com.sysadmindoc.alarmclock.domain.session.BridgeSnoozeRequest(
                sessionId = elec2.session.sessionId,
                expectedVersion = elec2.session.sessionVersion,
                expectedState = elec2.session.sessionState,
                expectedAdmissionKey = elec2.session.admissionKey,
                expectedGeneration = elec2.session.generation,
                expectedRevision = elec2.session.revision,
                nowWallClockMs = t2 + 500L,
                elapsedRealtimeMs = baseElapsedMs + 500L,
                bootCount = baseBootCount,
                targetRefireEpochMs = t2Snooze,
                osRegistrationProof = com.sysadmindoc.alarmclock.domain.session.OsSnoozeRegistrationProof.Proven(
                    armedTriggerEpochMs = armOutcome.snoozeAtMillis,
                    snoozeIssueToken = armOutcome.snoozeIssueToken
                ),
                expectedOwnerLease = elec2.ownerLease
            )
        )
        // Simulate crash between DE claim retirement and CE snapshot prune (DE claim retired, CE SNOOZED binding left intact)
        assertTrue(
            DirectBootLegacyClaimStore.completeAndRetireUnlockedTerminal(
                deContext,
                OutputOccurrenceKey(a2.id, t2, 0),
                nonce2Initial,
                com.sysadmindoc.alarmclock.directboot.LegacyTerminalOutcome.CONSUMED_SNOOZED
            )
        )
        assertTrue(inspectUnlockedRecords().isEmpty())

        val worker = buildBootWorker(nowWallProvider = { baseWallMs + 10_000L }, nowElapsedProvider = { baseElapsedMs + 10_000L }).apply {
            canonicalSnoozeOsSlotVerifier = { _, _, _ -> true }
        }
        assertEquals(ListenableWorker.Result.success(), worker.doWork())

        val s1After = snapshotJsonAdapter.fromJson(sessionRepository.getSessionById("sess-c1-comp")!!.configurationSnapshotJson)!!
        val s2After = snapshotJsonAdapter.fromJson(sessionRepository.getSessionById(elec2.session.sessionId)!!.configurationSnapshotJson)!!
        assertTrue("COMPLETED session orphan binding must be pruned even when DE store is empty", s1After.unlockedClaimBindings.isNullOrEmpty())
        assertTrue("SNOOZED session orphan binding must be pruned even when DE store is empty", s2After.unlockedClaimBindings.isNullOrEmpty())
    }

    // C2: Quick exact-epoch ledger isolation in BootRescheduleWorker sweep preserves prior-epoch Quick ledger records
    @Test
    fun C2_quickExactRestoreEpochLedgerIsolation_preservesPriorEpochLedgerRecord() = runBlocking {
        val tQ = baseWallMs
        val quickAlarm = saveTestAlarm(98_213L, nextTriggerTime = tQ, isQuickAlarm = true)
        val fireQ = AlarmFireDismissContract.fireId(quickAlarm.id, tQ)

        // Prior restoreEpoch=6L Quick LEGACY_DELIVERY ledger record at same (alarmId, tQ)
        DirectBootDeliveryLedger.appendRecord(
            context = deContext,
            record = DirectBootDeliveryRecord.createQuick(
                alarmId = quickAlarm.id,
                triggerTime = tQ,
                deliveredAt = tQ - 60_000L,
                provenance = DirectBootDeliveryRecord.PROVENANCE_LEGACY_DELIVERY,
                restoreEpoch = 6L
            )
        )
        // Current restoreEpoch=7L Quick claim + ledger record
        val commitRes = DirectBootLegacyClaimStore.commitQuickLegacyClaimAndLedgerAtomically(
            context = deContext,
            alarmId = quickAlarm.id,
            scheduledAt = tQ,
            source = LegacyClaimSource.ALARM_RECEIVER,
            claimNonce = "unlocked-c2-quick",
            processSessionToken = "proc-prev",
            bootCount = baseBootCount,
            gateEnabled = false,
            restoreEpoch = 7L,
            expectedGeneration = 0,
            claimRestoreEpoch = 7L
        )
        assertTrue(commitRes is com.sysadmindoc.alarmclock.directboot.QuickAtomicCommitResult.Committed)

        activeBridge.onStart(
            BridgeStartRequest(
                alarm = quickAlarm,
                settings = AppSettings(),
                effectiveNormalAutoSilenceMinutes = null,
                fireId = fireQ,
                canonicalBaseTriggerMs = tQ,
                scheduledTargetEpochMs = tQ,
                nowWallClockMs = tQ,
                elapsedRealtimeMs = baseElapsedMs,
                bootCount = baseBootCount,
                incomingRestoreEpoch = 7L,
                incomingUnlockedClaimNonce = "unlocked-c2-quick"
            )
        )
        val election = activeBridge.electForegroundOwner(tQ + 100L, baseElapsedMs + 100L, baseBootCount)
            as LifoForegroundElectionResult.ForegroundOwner
        activeBridge.onStop(
            com.sysadmindoc.alarmclock.domain.session.BridgeTerminalRequest(
                sessionId = election.session.sessionId,
                expectedVersion = election.session.sessionVersion,
                expectedState = election.session.sessionState,
                expectedAdmissionKey = election.session.admissionKey,
                expectedGeneration = election.session.generation,
                expectedRevision = election.session.revision,
                nowWallClockMs = tQ + 2_000L,
                elapsedRealtimeMs = baseElapsedMs + 2_000L,
                bootCount = baseBootCount,
                expectedOwnerLease = election.ownerLease
            )
        )

        val worker = buildBootWorker(nowWallProvider = { tQ + 70_000L }, nowElapsedProvider = { baseElapsedMs + 70_000L })
        assertEquals(ListenableWorker.Result.success(), worker.doWork())

        assertTrue(inspectUnlockedRecords().isEmpty())
        val ledgerAfter = (DirectBootDeliveryLedger.inspectStorageState(deContext) as LedgerStorageState.ValidWithRecords).records
        assertEquals(listOf(6L), ledgerAfter.filter { it.alarmId == quickAlarm.id && it.triggerTime == tQ }.map { it.restoreEpoch })
    }
}
