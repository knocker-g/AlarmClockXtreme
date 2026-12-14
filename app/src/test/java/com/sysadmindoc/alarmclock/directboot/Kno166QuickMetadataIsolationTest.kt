package com.sysadmindoc.alarmclock.directboot

import android.Manifest
import android.app.AlarmManager
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.UserManager
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.sysadmindoc.alarmclock.AlarmClockApp
import com.sysadmindoc.alarmclock.data.local.AlarmDatabase
import com.sysadmindoc.alarmclock.data.local.entity.AlarmIncidentEvent
import com.sysadmindoc.alarmclock.data.local.entity.DirectBootOccurrenceReceipt
import com.sysadmindoc.alarmclock.data.local.entity.ScheduleAuthorityMeta
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.data.model.AlarmKind
import com.sysadmindoc.alarmclock.data.preferences.AppSettings
import com.sysadmindoc.alarmclock.data.preferences.PreferencesManager
import com.sysadmindoc.alarmclock.data.repository.AlarmIncidentRepository
import com.sysadmindoc.alarmclock.data.repository.AlarmRepository
import com.sysadmindoc.alarmclock.data.repository.AlarmSessionRepository
import com.sysadmindoc.alarmclock.data.repository.HolidayRepository
import com.sysadmindoc.alarmclock.data.repository.WeatherRepository
import com.sysadmindoc.alarmclock.domain.AlarmScheduler
import com.sysadmindoc.alarmclock.domain.NextAlarmCalculator
import com.sysadmindoc.alarmclock.domain.ProductionSchedulingRouteAuthority
import com.sysadmindoc.alarmclock.domain.session.AlarmSessionInactiveAdapter
import com.sysadmindoc.alarmclock.domain.session.AlarmSessionRuntimeBridge
import com.sysadmindoc.alarmclock.domain.session.AlarmSessionTransitionEngine
import com.sysadmindoc.alarmclock.domain.session.SessionRuntimeBridgeAuthority
import com.sysadmindoc.alarmclock.receiver.AlarmReceiver
import com.sysadmindoc.alarmclock.service.AlarmFireDismissContract
import com.sysadmindoc.alarmclock.service.AlarmFullScreenFallback
import com.sysadmindoc.alarmclock.service.AlarmService
import com.sysadmindoc.alarmclock.service.AlarmServiceCallbackPolicy
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.verify
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

/**
 * KNO-166 Phase 4 (D3-C1 P4) — Quick metadata read failure isolation tests M1–M4.
 * Uses existing test seams (`testAlarmRepository`, `service.repository`, spied Room DB)
 * without introducing any new public Production test hooks.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class Kno166QuickMetadataIsolationTest {

    private lateinit var context: Context
    private lateinit var app: Application
    private lateinit var database: AlarmDatabase
    private lateinit var activeAuthority: SessionRuntimeBridgeAuthority
    private val baseWallMs = 1_891_000_000_000L
    private val baseElapsedMs = 210_000_000L
    private val baseBootCount = 31L

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        app = context.applicationContext as Application
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(true)
        shadowOf(context.getSystemService(UserManager::class.java)).setUserUnlocked(true)
        activeAuthority = SessionRuntimeBridgeAuthority.createTestActiveAuthority()
        (app as? AlarmClockApp)?.onTerminate()
        clearAllStoresAndSeams()
        runCatching {
            WorkManagerTestInitHelper.initializeTestWorkManager(
                context,
                Configuration.Builder()
                    .setExecutor(SynchronousExecutor())
                    .setTaskExecutor(SynchronousExecutor())
                    .build()
            )
        }
        database = Room.inMemoryDatabaseBuilder(context, AlarmDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        runBlocking {
            database.scheduleAuthorityDao().insertMeta(
                ScheduleAuthorityMeta(id = 1, restoreEpoch = 7L, bootstrapState = "INITIALIZED")
            )
        }
        ShadowLooper.idleMainLooper()
    }

    @After
    fun tearDown() {
        ShadowLooper.idleMainLooper()
        clearAllStoresAndSeams()
        if (database.isOpen) {
            database.close()
        }
        context.getSystemService(NotificationManager::class.java).cancelAll()
        (app as? AlarmClockApp)?.onTerminate()
    }

    private fun clearAllStoresAndSeams() {
        DirectBootDeliveryLedger.resetSeamsForTesting()
        DirectBootCeTakeoverStore.resetSeamsForTesting()
        DirectBootFiredWitnessLedger.resetSeamsForTesting()
        DirectBootLegacyClaimStore.resetSeamsForTesting()
        DirectBootUnlockReceiver.resetSeamsForTesting()

        val deContext = context.createDeviceProtectedStorageContext()
        deContext.getSharedPreferences(DirectBootDeliveryLedger.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()
        deContext.getSharedPreferences(DirectBootFiredWitnessLedger.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()
        DirectBootLegacyClaimStore.prefs(context).edit().clear().commit()
        context.getSharedPreferences(DirectBootCeTakeoverStore.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()
        context.getSharedPreferences("missed_alarm_state", Context.MODE_PRIVATE)
            .edit().clear().commit()

        val defaultDb = context.getDatabasePath("alarm_clock.db")
        if (defaultDb.exists()) defaultDb.delete()
        File("${defaultDb.absolutePath}-wal").delete()
        File("${defaultDb.absolutePath}-shm").delete()

        val shadowAm = shadowOf(context.getSystemService(Context.ALARM_SERVICE) as AlarmManager)
        shadowAm.scheduledAlarms.clear()

        AlarmService.activeAlarm.set(null)
        AlarmService.clearUiGuardsForTesting()
        AlarmServiceCallbackPolicy.defaultTracker.resetState()
        AlarmFullScreenFallback.clearForTesting()
        (app as? AlarmClockApp)?.testCanonicalBridgeAuthorityOverride = null

        com.sysadmindoc.alarmclock.receiver.testOnIncidentRecordedCompletion = null
        com.sysadmindoc.alarmclock.receiver.testAlarmRepository = null
        com.sysadmindoc.alarmclock.receiver.testIncidentRepository = null
        com.sysadmindoc.alarmclock.receiver.testIssuedOccurrenceDao = null
        com.sysadmindoc.alarmclock.receiver.outputAuthorityGateSeam = null
        com.sysadmindoc.alarmclock.receiver.roomReceiptCheckerSeam = null
        com.sysadmindoc.alarmclock.receiver.testCanonicalBridgeAuthorityOverride = null

        PreferencesManager.defaultInitialLoadLatch?.complete(Unit)
        PreferencesManager.defaultInitialLoadLatch = null
    }

    private suspend fun seedQuickAlarmAndReceipt(
        alarmId: Long,
        triggerTime: Long,
        restoreEpoch: Long = 7L,
        seedReceipt: Boolean = true
    ): Alarm {
        val quick = Alarm(
            id = alarmId,
            hour = 7,
            minute = 30,
            label = "Quick-$alarmId",
            isEnabled = true,
            kind = AlarmKind.QUICK.name,
            nextTriggerTime = triggerTime,
            quickBootCount = baseBootCount - 1L
        )
        database.alarmDao().insert(quick)
        if (seedReceipt) {
            database.directBootOccurrenceReceiptDao().insert(
                DirectBootOccurrenceReceipt(
                    occurrenceKey = DirectBootOccurrenceReceipt.quickOccurrenceKey(alarmId, triggerTime, restoreEpoch),
                    sourceRecordId = DirectBootDeliveryRecord.computeRecordId(
                        kind = DirectBootDeliveryRecord.KIND_QUICK,
                        alarmId = alarmId,
                        triggerTime = triggerTime,
                        generation = 0,
                        instanceToken = "",
                        restoreEpoch = restoreEpoch
                    ),
                    recordType = "QUICK_DELIVERED",
                    alarmId = alarmId,
                    triggerTime = triggerTime,
                    generation = 0,
                    instanceToken = "",
                    restoreEpoch = restoreEpoch,
                    sourcePayloadHash = DirectBootOccurrenceReceipt.calculateCanonicalPayloadHash(
                        sourceRecordId = DirectBootDeliveryRecord.computeRecordId(
                            kind = DirectBootDeliveryRecord.KIND_QUICK,
                            alarmId = alarmId,
                            triggerTime = triggerTime,
                            generation = 0,
                            instanceToken = "",
                            restoreEpoch = restoreEpoch
                        ),
                        recordType = "QUICK_DELIVERED",
                        alarmId = alarmId,
                        triggerTime = triggerTime,
                        generation = 0,
                        instanceToken = "",
                        restoreEpoch = restoreEpoch
                    ),
                    consumerOutcome = "CONSUMED_DELIVERED_QUICK",
                    completionSequence = 0L,
                    completedAt = baseWallMs
                )
            )
        }
        return quick
    }

    // M1: AlarmReceiver Quick metadata read failure still consults CE DirectBootOccurrenceReceipt and suppresses duplicate
    @Test
    fun m1_alarmReceiverQuickMetadataReadFailure_preservesReceiptLookupAndSuppressesDuplicate() = runBlocking {
        val alarmId = 8101L
        val trig = baseWallMs - 30_000L
        seedQuickAlarmAndReceipt(alarmId = alarmId, triggerTime = trig, restoreEpoch = 7L, seedReceipt = true)

        val failingAuthDao = spyk(database.scheduleAuthorityDao()) {
            coEvery { getMetaById(any()) } throws RuntimeException("Simulated schedule_authority_meta read failure")
        }
        val spyDb = spyk(database) {
            every { scheduleAuthorityDao() } returns failingAuthDao
        }
        val spyRepo = AlarmRepository(spyDb, spyDb.alarmDao(), spyDb.alarmGroupDao())
        com.sysadmindoc.alarmclock.receiver.testAlarmRepository = spyRepo
        com.sysadmindoc.alarmclock.receiver.testCanonicalBridgeAuthorityOverride = activeAuthority

        assertTrue(
            "M1: Quick CE receipt lookup MUST still suppress when scheduleAuthorityDao().getMetaById(1) throws RuntimeException",
            AlarmReceiver.isOccurrenceDeliveredByDirectBoot(context, alarmId, trig, Alarm.KIND_QUICK)
        )

        val spyReceiverCtx = spyk(context) {
            every { applicationContext } returns context.applicationContext
            every { startForegroundService(any()) } returns mockk()
        }
        AlarmReceiver().onReceive(
            spyReceiverCtx,
            Intent(context, AlarmReceiver::class.java).apply {
                putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarmId)
                putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, trig)
                putExtra(AlarmScheduler.EXTRA_QUICK_ALARM, true)
                putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, AlarmIncidentEvent.fireIdFor(alarmId, trig))
            }
        )
        verify(exactly = 0) { spyReceiverCtx.startForegroundService(any()) }

        // Control: when no receipt/ledger/claim exists and metadata read throws, must return false (no false suppression)
        val missingId = 8102L
        assertFalse(
            "M1 control: missing Quick receipt with metadata read failure must return false",
            AlarmReceiver.isOccurrenceDeliveredByDirectBoot(context, missingId, trig, Alarm.KIND_QUICK)
        )
    }

    // M2: AlarmService Quick metadata read failure still consults CE DirectBootOccurrenceReceipt and skips duplicate start
    @Test
    fun m2_alarmServiceQuickMetadataReadFailure_preservesReceiptLookupAndSkipsDuplicate() = runBlocking {
        val alarmId = 8201L
        val trig = baseWallMs - 40_000L
        seedQuickAlarmAndReceipt(alarmId = alarmId, triggerTime = trig, restoreEpoch = 7L, seedReceipt = true)

        val failingAuthDao = spyk(database.scheduleAuthorityDao()) {
            coEvery { getMetaById(any()) } throws RuntimeException("Simulated schedule_authority_meta read failure")
        }
        val spyDb = spyk(database) {
            every { scheduleAuthorityDao() } returns failingAuthDao
        }
        val spyRepo = AlarmRepository(spyDb, spyDb.alarmDao(), spyDb.alarmGroupDao())
        val sessionRepo = AlarmSessionRepository(database.alarmSessionDao())
        val incidentRepo = AlarmIncidentRepository(database.alarmIncidentEventDao(), context)
        val engine = AlarmSessionTransitionEngine(sessionRepo)
        val bridge = AlarmSessionRuntimeBridge(
            authority = activeAuthority,
            repository = sessionRepo,
            transitionEngine = engine,
            inactiveAdapter = AlarmSessionInactiveAdapter,
            database = database
        )
        val prefs = mockk<PreferencesManager>(relaxed = true).apply {
            every { isSettingsLoaded } returns true
            every { getCachedSettings() } returns AppSettings(autoSilenceMinutes = 10, showAlarmClockIcon = false)
            coEvery { getCurrentSettings() } returns AppSettings(autoSilenceMinutes = 10, showAlarmClockIcon = false)
            every { enqueueActiveAlarmUpdate(any(), any(), any()) } answers {
                thirdArg<CompletableDeferred<PreferencesManager.ActiveAlarmUpdateResult>?>()
                    ?.complete(PreferencesManager.ActiveAlarmUpdateResult.COMMITTED)
                true
            }
        }
        val scheduler = AlarmScheduler(
            context = context,
            repository = spyRepo,
            calculator = mockk<NextAlarmCalculator>(relaxed = true),
            preferencesManager = prefs,
            holidayRepository = mockk<HolidayRepository>(relaxed = true),
            alarmIncidentRepository = incidentRepo,
            weatherRepository = mockk<WeatherRepository>(relaxed = true),
            routeAuthority = ProductionSchedulingRouteAuthority()
        )

        val serviceCtrl = Robolectric.buildService(AlarmService::class.java).create()
        val service = serviceCtrl.get()
        try {
            service.repository = spyRepo
            service.preferencesManager = prefs
            service.alarmScheduler = scheduler
            service.alarmIncidentRepository = incidentRepo
            service.eventRepository = mockk(relaxed = true)
            service.webhookService = mockk(relaxed = true)
            service.wearNextAlarmBridge = mockk(relaxed = true)
            service.testClockAndBootProvider = { Triple(baseWallMs, baseElapsedMs, baseBootCount) }
            service.testCanonicalBridgeProvider = { bridge }

            val startLatch = CompletableDeferred<Unit>()
            service.testStartAlarmCompletionLatch = startLatch
            service.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(
                    context = context,
                    alarmId = alarmId,
                    scheduledAt = trig,
                    fireId = AlarmIncidentEvent.fireIdFor(alarmId, trig),
                    isQuickAlarm = true
                ),
                0,
                1
            )
            withTimeout(5_000L) {
                while (!startLatch.isCompleted) {
                    ShadowLooper.idleMainLooper()
                    delay(10)
                }
            }
            ShadowLooper.idleMainLooper()

            val incidents = incidentRepo.getRecent(20)
            assertTrue(
                "M2: AlarmService MUST skip Quick start with DUPLICATE_QUICK_CE_RECEIPT_EXISTS even when metadata read fails",
                incidents.any {
                    it.alarmId == alarmId &&
                        it.status == AlarmIncidentEvent.STATUS_SKIPPED &&
                        it.reasonCode == "DUPLICATE_QUICK_CE_RECEIPT_EXISTS"
                }
            )
            assertTrue(
                "M2: Zero sessions may be admitted when Quick CE receipt exists and metadata read fails",
                sessionRepo.getNonCompletedSessionsDesc().isEmpty()
            )
        } finally {
            serviceCtrl.destroy()
        }
    }

    // M3: CancellationException during AlarmReceiver Quick metadata read MUST be rethrown (never swallowed)
    @Test
    fun m3_alarmReceiverQuickMetadataReadCancellation_isRethrownAndNotSwallowed() = runBlocking {
        val alarmId = 8301L
        val trig = baseWallMs - 50_000L
        seedQuickAlarmAndReceipt(alarmId = alarmId, triggerTime = trig, restoreEpoch = 7L, seedReceipt = true)

        val cancelledAuthDao = spyk(database.scheduleAuthorityDao()) {
            coEvery { getMetaById(any()) } throws CancellationException("Simulated metadata read cancellation")
        }
        val spyReceiptDao = spyk(database.directBootOccurrenceReceiptDao())
        val spyDb = spyk(database) {
            every { scheduleAuthorityDao() } returns cancelledAuthDao
            every { directBootOccurrenceReceiptDao() } returns spyReceiptDao
        }
        com.sysadmindoc.alarmclock.receiver.testAlarmRepository =
            AlarmRepository(spyDb, spyDb.alarmDao(), spyDb.alarmGroupDao())

        try {
            AlarmReceiver.isOccurrenceDeliveredByDirectBoot(context, alarmId, trig, Alarm.KIND_QUICK)
            fail("M3: CancellationException thrown by scheduleAuthorityDao().getMetaById(1) MUST propagate, not be swallowed")
        } catch (_: CancellationException) {
            // expected
        }
        coVerify(exactly = 0) { spyReceiptDao.findByAlarmId(any()) }
    }

    // M4: CancellationException during AlarmService Quick receipt metadata read MUST be rethrown (no session creation)
    @Test
    fun m4_alarmServiceQuickMetadataReadCancellation_isRethrownAndPreventsStart() = runBlocking {
        val alarmId = 8401L
        val trig = baseWallMs - 60_000L
        seedQuickAlarmAndReceipt(alarmId = alarmId, triggerTime = trig, restoreEpoch = 7L, seedReceipt = false)

        val metaCalls = AtomicInteger(0)
        val cancelledOnReceiptAuthDao = spyk(database.scheduleAuthorityDao()) {
            coEvery { getMetaById(any()) } coAnswers {
                // 1st call happens in validateIncomingStartCandidate; 2nd call happens in Quick CE receipt check
                if (metaCalls.incrementAndGet() >= 2) {
                    throw CancellationException("Simulated cancellation in Quick CE receipt metadata read")
                }
                ScheduleAuthorityMeta(id = 1, restoreEpoch = 7L, bootstrapState = "INITIALIZED")
            }
        }
        val spyReceiptDao = spyk(database.directBootOccurrenceReceiptDao())
        val spyDb = spyk(database) {
            every { scheduleAuthorityDao() } returns cancelledOnReceiptAuthDao
            every { directBootOccurrenceReceiptDao() } returns spyReceiptDao
        }
        val spyRepo = AlarmRepository(spyDb, spyDb.alarmDao(), spyDb.alarmGroupDao())
        val sessionRepo = AlarmSessionRepository(database.alarmSessionDao())
        val incidentRepo = AlarmIncidentRepository(database.alarmIncidentEventDao(), context)
        val engine = AlarmSessionTransitionEngine(sessionRepo)
        val bridge = spyk(
            AlarmSessionRuntimeBridge(
                authority = activeAuthority,
                repository = sessionRepo,
                transitionEngine = engine,
                inactiveAdapter = AlarmSessionInactiveAdapter,
                database = database
            )
        )
        val prefs = mockk<PreferencesManager>(relaxed = true).apply {
            every { isSettingsLoaded } returns true
            every { getCachedSettings() } returns AppSettings(autoSilenceMinutes = 10, showAlarmClockIcon = false)
            coEvery { getCurrentSettings() } returns AppSettings(autoSilenceMinutes = 10, showAlarmClockIcon = false)
            every { enqueueActiveAlarmUpdate(any(), any(), any()) } answers {
                thirdArg<CompletableDeferred<PreferencesManager.ActiveAlarmUpdateResult>?>()
                    ?.complete(PreferencesManager.ActiveAlarmUpdateResult.COMMITTED)
                true
            }
        }
        val scheduler = AlarmScheduler(
            context = context,
            repository = spyRepo,
            calculator = mockk<NextAlarmCalculator>(relaxed = true),
            preferencesManager = prefs,
            holidayRepository = mockk<HolidayRepository>(relaxed = true),
            alarmIncidentRepository = incidentRepo,
            weatherRepository = mockk<WeatherRepository>(relaxed = true),
            routeAuthority = ProductionSchedulingRouteAuthority()
        )

        var bridgeBoundaryReached = false
        val serviceCtrl = Robolectric.buildService(AlarmService::class.java).create()
        val service = serviceCtrl.get()
        try {
            service.repository = spyRepo
            service.preferencesManager = prefs
            service.alarmScheduler = scheduler
            service.alarmIncidentRepository = incidentRepo
            service.eventRepository = mockk(relaxed = true)
            service.webhookService = mockk(relaxed = true)
            service.wearNextAlarmBridge = mockk(relaxed = true)
            service.testClockAndBootProvider = { Triple(baseWallMs, baseElapsedMs, baseBootCount) }
            service.testCanonicalBridgeProvider = { bridge }
            service.testOnBridgeBoundaryChecked = { _, _ -> bridgeBoundaryReached = true }

            val startLatch = CompletableDeferred<Unit>()
            service.testStartAlarmCompletionLatch = startLatch
            service.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(
                    context = context,
                    alarmId = alarmId,
                    scheduledAt = trig,
                    fireId = AlarmIncidentEvent.fireIdFor(alarmId, trig),
                    isQuickAlarm = true
                ),
                0,
                1
            )
            withTimeout(5_000L) {
                while (!startLatch.isCompleted) {
                    ShadowLooper.idleMainLooper()
                    delay(10)
                }
            }
            ShadowLooper.idleMainLooper()

            assertTrue("Expected metadata read to reach Quick CE receipt check (calls=${metaCalls.get()})", metaCalls.get() >= 2)
            assertFalse("M4: CancellationException MUST NOT be swallowed and reach bridge boundary", bridgeBoundaryReached)
            coVerify(exactly = 0) { bridge.onStart(any()) }
            coVerify(exactly = 0) { spyReceiptDao.findByAlarmId(any()) }
            assertTrue(
                "M4: CancellationException MUST cancel start before creating any canonical session",
                sessionRepo.getNonCompletedSessionsDesc().isEmpty()
            )
        } finally {
            serviceCtrl.destroy()
        }
    }
}
