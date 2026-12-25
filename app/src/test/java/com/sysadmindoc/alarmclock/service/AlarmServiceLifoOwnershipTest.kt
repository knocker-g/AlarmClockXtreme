package com.sysadmindoc.alarmclock.service

import android.Manifest
import android.app.AlarmManager
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.database.sqlite.SQLiteException
import android.media.RingtoneManager
import androidx.test.core.app.ApplicationProvider
import com.sysadmindoc.alarmclock.AlarmClockApp
import com.sysadmindoc.alarmclock.data.local.AlarmDatabase
import com.sysadmindoc.alarmclock.data.local.DurableOperationIntentDao
import com.sysadmindoc.alarmclock.data.local.ForegroundCasUpdateStatus
import com.sysadmindoc.alarmclock.data.local.IssuedOccurrenceDao
import com.sysadmindoc.alarmclock.data.local.entity.AlarmIncidentEvent
import com.sysadmindoc.alarmclock.data.local.entity.ScheduleAuthorityMeta
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.data.preferences.AppSettings
import com.sysadmindoc.alarmclock.data.preferences.PreferencesManager
import com.sysadmindoc.alarmclock.data.repository.AlarmEventRepository
import com.sysadmindoc.alarmclock.data.repository.AlarmIncidentRepository
import com.sysadmindoc.alarmclock.data.repository.AlarmRepository
import com.sysadmindoc.alarmclock.data.repository.AlarmSessionRepository
import com.sysadmindoc.alarmclock.data.repository.HolidayRepository
import com.sysadmindoc.alarmclock.data.repository.WeatherRepository
import com.sysadmindoc.alarmclock.di.CanonicalSessionEntryPoint
import com.sysadmindoc.alarmclock.directboot.outputauthority.SharedOutputAuthorityGate
import com.sysadmindoc.alarmclock.domain.AlarmScheduler
import com.sysadmindoc.alarmclock.domain.NextAlarmCalculator
import com.sysadmindoc.alarmclock.domain.ProductionSchedulingRoute
import com.sysadmindoc.alarmclock.domain.ProductionSchedulingRouteAuthority
import com.sysadmindoc.alarmclock.domain.session.AlarmSessionInactiveAdapter
import com.sysadmindoc.alarmclock.domain.session.AlarmSessionRuntimeBridge
import com.sysadmindoc.alarmclock.domain.session.AlarmSessionState
import com.sysadmindoc.alarmclock.domain.session.AlarmSessionTransitionEngine
import com.sysadmindoc.alarmclock.domain.session.LifoForegroundElectionResult
import com.sysadmindoc.alarmclock.domain.session.SessionBridgeOutcome
import com.sysadmindoc.alarmclock.domain.session.SessionRuntimeBridgeAuthority
import com.sysadmindoc.alarmclock.domain.session.SessionTransitionOutcome
import com.sysadmindoc.alarmclock.receiver.SnoozeCountdownReceiver
import dagger.hilt.android.EntryPointAccessors
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.spyk
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.util.DataSource

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AlarmServiceLifoOwnershipTest {

    private lateinit var context: Context
    private lateinit var app: Application
    private lateinit var appEntryPoint: AlarmClockApp.AppEntryPoint
    private lateinit var sessionEntryPoint: CanonicalSessionEntryPoint
    private lateinit var db: AlarmDatabase
    private lateinit var alarmRepository: AlarmRepository
    private lateinit var sessionRepository: AlarmSessionRepository
    private lateinit var issuedOccurrenceDao: IssuedOccurrenceDao
    private lateinit var durableIntentDao: DurableOperationIntentDao
    private lateinit var incidentRepository: AlarmIncidentRepository
    private lateinit var eventRepository: AlarmEventRepository
    private lateinit var mockWorkManager: androidx.work.WorkManager

    private lateinit var activeAuthority: SessionRuntimeBridgeAuthority
    private lateinit var activeBridge: AlarmSessionRuntimeBridge

    private val createdAlarmIds = mutableListOf<Long>()
    private val baseWallMs = 1_800_000_000_000L
    private val baseElapsedMs = 500_000L
    private val baseBootCount = 11L

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        app = context.applicationContext as Application
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        ShadowAlarmManager.setCanScheduleExactAlarms(true)

        mockkStatic(androidx.work.WorkManager::class)
        mockWorkManager = mockk(relaxed = true)
        every { androidx.work.WorkManager.getInstance(any<Context>()) } returns mockWorkManager

        mockkObject(SnoozeCountdownReceiver.Companion)
        every { SnoozeCountdownReceiver.schedule(any(), any(), any()) } returns Unit
        every { SnoozeCountdownReceiver.cancel(any()) } returns Unit

        appEntryPoint = EntryPointAccessors.fromApplication(app, AlarmClockApp.AppEntryPoint::class.java)
        sessionEntryPoint = EntryPointAccessors.fromApplication(app, CanonicalSessionEntryPoint::class.java)
        db = appEntryPoint.alarmDatabase()
        alarmRepository = appEntryPoint.alarmRepository()
        sessionRepository = AlarmSessionRepository(db.alarmSessionDao())
        issuedOccurrenceDao = db.issuedOccurrenceDao()
        durableIntentDao = db.durableOperationIntentDao()
        incidentRepository = AlarmIncidentRepository(db.alarmIncidentEventDao(), context)
        eventRepository = AlarmEventRepository(db.alarmEventDao())

        activeAuthority = SessionRuntimeBridgeAuthority.createTestActiveAuthority()
        val transitionEngine = AlarmSessionTransitionEngine(sessionRepository)
        activeBridge = AlarmSessionRuntimeBridge(
            authority = activeAuthority,
            repository = sessionRepository,
            transitionEngine = transitionEngine,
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
        clearAllCanonicalTables()
        db.openHelper.writableDatabase.execSQL("DELETE FROM alarms")
        clearScheduledAlarms()
        AlarmService.activeAlarm.set(null)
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
        clearAllCanonicalTables()
        clearScheduledAlarms()
        AlarmService.activeAlarm.set(null)
        AlarmService.clearUiGuardsForTesting()
        AlarmServiceCallbackPolicy.defaultTracker.resetState()
        AlarmFullScreenFallback.clearForTesting()
        context.getSystemService(NotificationManager::class.java).cancelAll()
        drainStartedIntents()
        unmockkObject(SnoozeCountdownReceiver.Companion)
        unmockkStatic(androidx.work.WorkManager::class)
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
        while (shadowApp.nextStartedActivity != null) {}
        while (shadowApp.nextStartedService != null) {}
    }

    private fun countTableRows(tableName: String): Int {
        db.openHelper.readableDatabase.query("SELECT COUNT(*) FROM $tableName").use { cursor ->
            return if (cursor.moveToFirst()) cursor.getInt(0) else 0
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
    ): PreferencesManager = mockk<PreferencesManager>(relaxed = true).apply {
        every { isSettingsLoaded } returns true
        every { getCachedSettings() } returns AppSettings(
            autoSilenceMinutes = autoSilenceMinutes,
            repeatMissedAlarms = false,
            showAlarmClockIcon = false
        )
        coEvery { getCurrentSettings() } returns AppSettings(
            autoSilenceMinutes = autoSilenceMinutes,
            repeatMissedAlarms = false,
            showAlarmClockIcon = false
        )
        every { enqueueActiveAlarmUpdate(any(), any(), any()) } answers {
            thirdArg<CompletableDeferred<PreferencesManager.ActiveAlarmUpdateResult>?>()
                ?.complete(PreferencesManager.ActiveAlarmUpdateResult.COMMITTED)
            true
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
        prefsOverride: PreferencesManager = buildPreferencesMock(),
        useActiveBridgeHooks: Boolean = true
    ): Pair<ServiceController<AlarmService>, AlarmService> {
        val controller = Robolectric.buildService(AlarmService::class.java).create()
        val svc = controller.get()
        svc.repository = alarmRepository
        svc.alarmScheduler = schedulerOverride
        svc.alarmIncidentRepository = incidentRepository
        svc.eventRepository = eventRepository
        svc.preferencesManager = prefsOverride
        svc.outputAuthorityGate = SharedOutputAuthorityGate(
            bootCount = baseBootCount,
            processSessionToken = "kno164-service-test"
        ).apply { isEnabled = false }
        svc.webhookService = mockk(relaxed = true)
        svc.wearNextAlarmBridge = mockk(relaxed = true)
        svc.dismissActionExecutor = mockk(relaxed = true)
        svc.weatherRepository = mockk(relaxed = true)
        svc.calendarRepository = mockk(relaxed = true)
        if (useActiveBridgeHooks) {
            setFieldIfPresent(svc, "testCanonicalBridgeProvider", bridgeProvider)
            setFieldIfPresent(svc, "testClockAndBootProvider", clockProvider)
        }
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
        label: String = "KNO-164 Alarm $alarmId",
        generation: Int = 1,
        nextTriggerTime: Long = baseWallMs,
        repeating: Boolean = true
    ): Alarm {
        createdAlarmIds.add(alarmId)
        val alarm = Alarm(
            id = alarmId,
            hour = 7,
            minute = 0,
            label = label,
            repeatDays = if (repeating) java.time.DayOfWeek.entries.toSet() else emptySet(),
            scheduleKind = if (repeating) Alarm.SCHEDULE_KIND_REPEATING else Alarm.SCHEDULE_KIND_ONE_TIME,
            kind = Alarm.KIND_NORMAL,
            isEnabled = true,
            ringtoneUri = "silent",
            vibrationEnabled = false,
            generation = generation,
            revision = 1,
            snoozeDurationMinutes = 5,
            maxSnoozeCount = 3,
            wakeConfirmEnabled = false,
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

    // L01 (F27): A -> B -> C LIFO preemption, SNOOZED B retains FG (isRingingEligible=false) & stops FGS/audio without ringing A, B refires+dismisses -> promotes A
    @Test
    fun L01_abcLifoPreemptionAndReversePromotionKeepsFgsAliveUntilLastEnds() = runBlocking {
        val tA = baseWallMs
        val tB = tA + 10_000L
        val tC = tA + 20_000L
        val snoozeAtB = tC + 310_000L
        var currentClock = Triple(tA, baseElapsedMs, baseBootCount)
        val alarmA = saveTestAlarm(97_001L, nextTriggerTime = tA, repeating = false)
        val alarmB = saveTestAlarm(97_002L, nextTriggerTime = tB, repeating = false)
        val alarmC = saveTestAlarm(97_003L, nextTriggerTime = tC, repeating = false)
        val fireA = AlarmFireDismissContract.fireId(alarmA.id, tA)
        val fireB = AlarmFireDismissContract.fireId(alarmB.id, tB)
        val fireC = AlarmFireDismissContract.fireId(alarmC.id, tC)
        val scheduler = buildRealScheduler()

        val (controller, service) = buildService(clockProvider = { currentClock }, schedulerOverride = scheduler)
        try {
            // Start A -> FG = A
            val lA = CompletableDeferred<Unit>()
            service.testStartAlarmCompletionLatch = lA
            service.onStartCommand(AlarmFireDismissContract.startServiceIntent(context, alarmA.id, tA, fireA, expectedGeneration = 1), 0, 1)
            awaitLatch(lA)
            assertEquals(alarmA.id, AlarmService.activeAlarm.get()?.alarmId)

            // Start B -> FG = B, A remains FIRING in Room (NOT SUPERSEDED)
            currentClock = Triple(tB, baseElapsedMs + 10_000L, baseBootCount)
            val lB = CompletableDeferred<Unit>()
            service.testStartAlarmCompletionLatch = lB
            service.onStartCommand(AlarmFireDismissContract.startServiceIntent(context, alarmB.id, tB, fireB, expectedGeneration = 1), 0, 2)
            awaitLatch(lB)
            assertEquals(alarmB.id, AlarmService.activeAlarm.get()?.alarmId)
            assertEquals(AlarmSessionState.FIRING.name, sessionRepository.getActiveSessionsForAlarm(alarmA.id).single().sessionState)

            // Start C -> FG = C, A & B remain FIRING
            currentClock = Triple(tC, baseElapsedMs + 20_000L, baseBootCount)
            val lC = CompletableDeferred<Unit>()
            service.testStartAlarmCompletionLatch = lC
            service.onStartCommand(AlarmFireDismissContract.startServiceIntent(context, alarmC.id, tC, fireC, expectedGeneration = 1), 0, 3)
            awaitLatch(lC)
            assertEquals(alarmC.id, AlarmService.activeAlarm.get()?.alarmId)
            assertEquals(3, sessionRepository.getActiveSessions().count { it.sessionState == AlarmSessionState.FIRING.name })

            // Dismiss C -> B promotes to FG, FGS & Service stay alive!
            currentClock = Triple(tC + 5_000L, baseElapsedMs + 25_000L, baseBootCount)
            val dC = CompletableDeferred<Unit>()
            setFieldIfPresent(service, "testOnDismissActionCompletionLatch", dC)
            service.onStartCommand(AlarmFireDismissContract.dismissServiceIntent(context, alarmC.id, tC, fireC), 0, 4)
            awaitLatch(dC)
            assertEquals(alarmB.id, AlarmService.activeAlarm.get()?.alarmId)
            assertEquals("FIRING", AlarmService.activeAlarm.get()?.state)
            assertTrue(service.testAudioStarted.get())
            assertFalse("FGS must stay active when B promotes", shadowOf(service).isForegroundStopped)
            assertFalse("Service must NOT stopSelf when B promotes", shadowOf(service).isStoppedBySelf)

            // Snooze B -> F27: B stays Logical FG in SNOOZED (isRingingEligible=false), A stays background FIRING without audio/FGS!
            currentClock = Triple(tC + 10_000L, baseElapsedMs + 30_000L, baseBootCount)
            val sB = CompletableDeferred<Unit>()
            service.testOnSnoozeActionCompletionLatch = sB
            service.onStartCommand(
                AlarmFireDismissContract.snoozeServiceIntent(context, alarmB.id, tB, fireB, snoozeAtMillis = snoozeAtB),
                0, 5
            )
            awaitLatch(sB)
            assertEquals(alarmB.id, AlarmService.activeAlarm.get()?.alarmId)
            assertEquals("SNOOZED", AlarmService.activeAlarm.get()?.state)
            assertEquals(AlarmSessionState.SNOOZED.name, sessionRepository.getActiveSessionsForAlarm(alarmB.id).single().sessionState)
            assertEquals(AlarmSessionState.FIRING.name, sessionRepository.getActiveSessionsForAlarm(alarmA.id).single().sessionState)
            assertFalse("F27: Audio must stop when SNOOZED B is FG", service.testAudioStarted.get())
            assertTrue("F27: FGS must stop while SNOOZED B is FG", shadowOf(service).isForegroundStopped)
            assertTrue("F27: Service stops cleanly while SNOOZED B is FG", shadowOf(service).isStoppedBySelf)

            // B refires -> B rings again -> Dismiss B (COMPLETED) -> NOW A promotes to FG and rings!
            val tokenB = issuedOccurrenceDao.getOccurrencesByAlarmAndScheduledAt(alarmB.id, snoozeAtB).single().issueToken
            val refireFireB = AlarmFireDismissContract.fireId(alarmB.id, snoozeAtB)
            currentClock = Triple(snoozeAtB, baseElapsedMs + 330_000L, baseBootCount)
            val lRefireB = CompletableDeferred<Unit>()
            service.testStartAlarmCompletionLatch = lRefireB
            service.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(
                    context = context,
                    alarmId = alarmB.id,
                    scheduledAt = snoozeAtB,
                    fireId = refireFireB,
                    expectedGeneration = 1,
                    issueToken = tokenB
                ),
                0, 6
            )
            awaitLatch(lRefireB)
            assertEquals(alarmB.id, AlarmService.activeAlarm.get()?.alarmId)
            assertEquals("FIRING", AlarmService.activeAlarm.get()?.state)
            assertTrue(service.testAudioStarted.get())

            currentClock = Triple(snoozeAtB + 5_000L, baseElapsedMs + 335_000L, baseBootCount)
            val dB = CompletableDeferred<Unit>()
            setFieldIfPresent(service, "testOnDismissActionCompletionLatch", dB)
            service.onStartCommand(AlarmFireDismissContract.dismissServiceIntent(context, alarmB.id, snoozeAtB, refireFireB), 0, 7)
            awaitLatch(dB)
            assertEquals(alarmA.id, AlarmService.activeAlarm.get()?.alarmId)
            assertEquals("FIRING", AlarmService.activeAlarm.get()?.state)
            assertTrue("A must promote and ring once B reaches COMPLETED", service.testAudioStarted.get())

            // Dismiss A -> Stack empty, FGS stops and stopSelf called!
            currentClock = Triple(snoozeAtB + 10_000L, baseElapsedMs + 340_000L, baseBootCount)
            val dA = CompletableDeferred<Unit>()
            setFieldIfPresent(service, "testOnDismissActionCompletionLatch", dA)
            service.onStartCommand(AlarmFireDismissContract.dismissServiceIntent(context, alarmA.id, tA, fireA), 0, 8)
            awaitLatch(dA)
            assertNull(AlarmService.activeAlarm.get())
            assertTrue(shadowOf(service).isForegroundStopped)
            assertTrue(shadowOf(service).isStoppedBySelf)
        } finally {
            controller.destroy()
        }
    }

    // L02: Background SnoozeRefire of A while C is FG updates Room logically without disturbing C, then promotes A after C ends
    @Test
    fun L02_backgroundRefireUpdatesLogicalStateOnlyAndPromotesAfterFgEnds() = runBlocking {
        val tA = baseWallMs
        val snoozeAtA = tA + 300_000L
        val tC = tA + 100_000L
        var currentClock = Triple(tA, baseElapsedMs, baseBootCount)
        val alarmA = saveTestAlarm(97_004L, nextTriggerTime = tA, repeating = true)
        val alarmC = saveTestAlarm(97_005L, nextTriggerTime = tC, repeating = true)
        val fireA = AlarmFireDismissContract.fireId(alarmA.id, tA)
        val fireC = AlarmFireDismissContract.fireId(alarmC.id, tC)
        val scheduler = buildRealScheduler()

        val (c1, svc1) = buildService(clockProvider = { currentClock }, schedulerOverride = scheduler)
        val snoozeTokenA: String
        try {
            val lA = CompletableDeferred<Unit>()
            svc1.testStartAlarmCompletionLatch = lA
            svc1.onStartCommand(AlarmFireDismissContract.startServiceIntent(context, alarmA.id, tA, fireA, expectedGeneration = 1), 0, 1)
            awaitLatch(lA)

            val sA = CompletableDeferred<Unit>()
            svc1.testOnSnoozeActionCompletionLatch = sA
            svc1.onStartCommand(AlarmFireDismissContract.snoozeServiceIntent(context, alarmA.id, tA, fireA, snoozeAtMillis = snoozeAtA), 0, 2)
            awaitLatch(sA)
            snoozeTokenA = issuedOccurrenceDao.getOccurrencesByAlarmAndScheduledAt(alarmA.id, snoozeAtA).single().issueToken
        } finally {
            c1.destroy()
        }

        AlarmService.clearUiGuardsForTesting()
        currentClock = Triple(tC, baseElapsedMs + 100_000L, baseBootCount)
        val (c2, svc2) = buildService(clockProvider = { currentClock }, schedulerOverride = scheduler)
        try {
            // C becomes FG
            val lC = CompletableDeferred<Unit>()
            svc2.testStartAlarmCompletionLatch = lC
            svc2.onStartCommand(AlarmFireDismissContract.startServiceIntent(context, alarmC.id, tC, fireC, expectedGeneration = 1), 0, 3)
            awaitLatch(lC)
            val leaseC = svc2.currentCanonicalOwnerLeaseForTesting()
            assertNotNull(leaseC)
            val seqA = sessionRepository.getActiveSessionsForAlarm(alarmA.id).single().creationSequence

            // A snooze refires while C is FG -> logical update only, C undisturbed!
            currentClock = Triple(snoozeAtA, baseElapsedMs + 300_000L, baseBootCount)
            val lRefireA = CompletableDeferred<Unit>()
            svc2.testStartAlarmCompletionLatch = lRefireA
            svc2.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(
                    context = context,
                    alarmId = alarmA.id,
                    scheduledAt = snoozeAtA,
                    fireId = AlarmFireDismissContract.fireId(alarmA.id, snoozeAtA),
                    expectedGeneration = 1,
                    issueToken = snoozeTokenA
                ),
                0, 4
            )
            awaitLatch(lRefireA)

            val sessionA = sessionRepository.getActiveSessionsForAlarm(alarmA.id).single()
            assertEquals(AlarmSessionState.FIRING.name, sessionA.sessionState)
            assertEquals(seqA, sessionA.creationSequence)
            assertEquals(alarmC.id, AlarmService.activeAlarm.get()?.alarmId)
            assertEquals(leaseC, svc2.currentCanonicalOwnerLeaseForTesting())
            assertTrue(svc2.testAudioStarted.get())
            assertFalse(shadowOf(svc2).isStoppedBySelf)

            // Dismiss C -> A promotes to FG!
            val dC = CompletableDeferred<Unit>()
            setFieldIfPresent(svc2, "testOnDismissActionCompletionLatch", dC)
            svc2.onStartCommand(AlarmFireDismissContract.dismissServiceIntent(context, alarmC.id, tC, fireC), 0, 5)
            awaitLatch(dC)
            assertEquals(alarmA.id, AlarmService.activeAlarm.get()?.alarmId)
            assertEquals("FIRING", AlarmService.activeAlarm.get()?.state)
            assertTrue(svc2.testAudioStarted.get())
            assertFalse(shadowOf(svc2).isForegroundStopped)
        } finally {
            c2.destroy()
        }
    }

    // L03: Commit/effect interruption and recovery converge to Room's true LIFO FG without duplicate admissions
    @Test
    fun L03_commitEffectInterruptionRecoversCleanlyToTrueLifoForegroundWithoutDuplicates() = runBlocking {
        val tA = baseWallMs
        val tB = tA + 10_000L
        var currentClock = Triple(tA, baseElapsedMs, baseBootCount)
        val alarmA = saveTestAlarm(97_006L, nextTriggerTime = tA)
        val alarmB = saveTestAlarm(97_007L, nextTriggerTime = tB)
        val fireA = AlarmFireDismissContract.fireId(alarmA.id, tA)
        val fireB = AlarmFireDismissContract.fireId(alarmB.id, tB)

        val (controller, service) = buildService(clockProvider = { currentClock })
        try {
            val lA = CompletableDeferred<Unit>()
            service.testStartAlarmCompletionLatch = lA
            service.onStartCommand(AlarmFireDismissContract.startServiceIntent(context, alarmA.id, tA, fireA, expectedGeneration = 1), 0, 1)
            awaitLatch(lA)
            val preInterruptLeaseA = service.currentCanonicalOwnerLeaseForTesting()!!
            assertNotNull(preInterruptLeaseA)
            assertTrue(activeBridge.isOwnerLeaseCurrent(preInterruptLeaseA))

            // Inject CancellationException right between B DB commit and delivering B's effects!
            currentClock = Triple(tB, baseElapsedMs + 10_000L, baseBootCount)
            setFieldIfPresent(service, "testBeforeDeliverFiringEffectsHook", suspend {
                throw CancellationException("SIMULATED_EFFECT_INTERRUPTION")
            })
            val lB = CompletableDeferred<Unit>()
            service.testStartAlarmCompletionLatch = lB
            service.onStartCommand(AlarmFireDismissContract.startServiceIntent(context, alarmB.id, tB, fireB, expectedGeneration = 1), 0, 2)
            awaitLatch(lB)

            // B IS committed in DB, AlarmService hasn't switched effects yet -> recover!
            setFieldIfPresent(service, "testBeforeDeliverFiringEffectsHook", null)
            assertEquals(2, countTableRows("alarm_sessions"))
            val recoveredB = service.recoverCanonicalForegroundState()
            assertTrue(recoveredB)
            assertEquals(alarmB.id, AlarmService.activeAlarm.get()?.alarmId)
            assertEquals(2, countTableRows("alarm_sessions"))
            val recoveredLeaseB = service.currentCanonicalOwnerLeaseForTesting()!!
            assertNotEquals(preInterruptLeaseA, recoveredLeaseB)
            assertFalse(activeBridge.isOwnerLeaseCurrent(preInterruptLeaseA))
            assertTrue(activeBridge.isOwnerLeaseCurrent(recoveredLeaseB))

            // Interrupt between B Dismiss DB commit and A promotion -> recover promotes A cleanly!
            currentClock = Triple(tB + 5_000L, baseElapsedMs + 15_000L, baseBootCount)
            setFieldIfPresent(service, "testBeforeLifoPromotionHook", suspend {
                throw CancellationException("SIMULATED_PROMOTION_INTERRUPTION")
            })
            val dB = CompletableDeferred<Unit>()
            setFieldIfPresent(service, "testOnDismissActionCompletionLatch", dB)
            service.onStartCommand(AlarmFireDismissContract.dismissServiceIntent(context, alarmB.id, tB, fireB), 0, 3)
            awaitLatch(dB)

            setFieldIfPresent(service, "testBeforeLifoPromotionHook", null)
            val recoveredA = service.recoverCanonicalForegroundState()
            assertTrue(recoveredA)
            assertEquals(alarmA.id, AlarmService.activeAlarm.get()?.alarmId)
            assertEquals(2, countTableRows("alarm_sessions"))
            assertTrue(service.testAudioStarted.get())
            val rePromotedLeaseA = service.currentCanonicalOwnerLeaseForTesting()!!
            // Old lease minted before A was preempted must stay stale after recovery promotion!
            assertNotEquals(preInterruptLeaseA, rePromotedLeaseA)
            assertTrue(rePromotedLeaseA.ownerEpoch > preInterruptLeaseA.ownerEpoch)
            assertFalse(activeBridge.isOwnerLeaseCurrent(preInterruptLeaseA))
            assertFalse(activeBridge.isOwnerLeaseCurrent(recoveredLeaseB))
            assertTrue(activeBridge.isOwnerLeaseCurrent(rePromotedLeaseA))
        } finally {
            setFieldIfPresent(service, "testBeforeDeliverFiringEffectsHook", null)
            setFieldIfPresent(service, "testBeforeLifoPromotionHook", null)
            controller.destroy()
        }
    }

    // L04: Unknown/Quarantine upper session on Dismiss/Snooze fails closed and stops output rather than promoting A
    @Test
    fun L04_unknownOrQuarantineBlocksPromotionFailClosedWithZeroOutputGrantedToLowerSession() = runBlocking {
        val tA = baseWallMs
        val tB = tA + 10_000L
        val tC = tA + 20_000L
        var currentClock = Triple(tA, baseElapsedMs, baseBootCount)
        val alarmA = saveTestAlarm(97_008L, nextTriggerTime = tA)
        val alarmB = saveTestAlarm(97_009L, nextTriggerTime = tB)
        val alarmC = saveTestAlarm(97_010L, nextTriggerTime = tC)
        val fireA = AlarmFireDismissContract.fireId(alarmA.id, tA)
        val fireB = AlarmFireDismissContract.fireId(alarmB.id, tB)
        val fireC = AlarmFireDismissContract.fireId(alarmC.id, tC)

        val (controller, service) = buildService(clockProvider = { currentClock })
        try {
            val lA = CompletableDeferred<Unit>()
            service.testStartAlarmCompletionLatch = lA
            service.onStartCommand(AlarmFireDismissContract.startServiceIntent(context, alarmA.id, tA, fireA, expectedGeneration = 1), 0, 1)
            awaitLatch(lA)

            currentClock = Triple(tB, baseElapsedMs + 10_000L, baseBootCount)
            val lB = CompletableDeferred<Unit>()
            service.testStartAlarmCompletionLatch = lB
            service.onStartCommand(AlarmFireDismissContract.startServiceIntent(context, alarmB.id, tB, fireB, expectedGeneration = 1), 0, 2)
            awaitLatch(lB)
            val sessionBId = sessionRepository.getActiveSessionsForAlarm(alarmB.id).single().sessionId

            currentClock = Triple(tC, baseElapsedMs + 20_000L, baseBootCount)
            val lC = CompletableDeferred<Unit>()
            service.testStartAlarmCompletionLatch = lC
            service.onStartCommand(AlarmFireDismissContract.startServiceIntent(context, alarmC.id, tC, fireC, expectedGeneration = 1), 0, 3)
            awaitLatch(lC)

            // Corrupt/Quarantine B while C is FG; then Dismiss C -> MUST NOT promote A!
            db.openHelper.writableDatabase.execSQL(
                "UPDATE alarm_sessions SET sessionState = 'QUARANTINE' WHERE sessionId = ?",
                arrayOf(sessionBId)
            )
            val dC = CompletableDeferred<Unit>()
            setFieldIfPresent(service, "testOnDismissActionCompletionLatch", dC)
            service.onStartCommand(AlarmFireDismissContract.dismissServiceIntent(context, alarmC.id, tC, fireC), 0, 4)
            awaitLatch(dC)

            assertFalse("Lower A MUST NOT receive audio when B is QUARANTINE", service.testAudioStarted.get())
            assertTrue(shadowOf(service).isForegroundStopped)
            assertTrue(shadowOf(service).isStoppedBySelf)
            assertNull(AlarmService.activeAlarm.get())
            assertTrue(
                incidentRepository.getRecent(20).any {
                    it.reasonCode == "LIFO_PROMOTION_BLOCKED_UNKNOWN_OR_QUARANTINE"
                }
            )
        } finally {
            controller.destroy()
        }
    }

    // L05: Production OFF stays 100% legacy with zero canonical DB writes or LIFO promotions
    @Test
    fun L05_productionOffWritesZeroCanonicalRowsAndLeavesProductionGatesOff() = runBlocking {
        assertFalse(sessionEntryPoint.sessionRuntimeBridgeAuthority().isBridgeActive())
        assertEquals(ProductionSchedulingRoute.LEGACY_ONLY, ProductionSchedulingRouteAuthority().currentRoute)

        val alarm = saveTestAlarm(97_011L, nextTriggerTime = baseWallMs, repeating = false)
        val (controller, service) = buildService(bridgeProvider = null, useActiveBridgeHooks = false)
        try {
            val lStart = CompletableDeferred<Unit>()
            service.testStartAlarmCompletionLatch = lStart
            service.onStartCommand(AlarmFireDismissContract.startServiceIntent(context, alarm.id, baseWallMs), 0, 1)
            awaitLatch(lStart)

            assertEquals(0, countTableRows("alarm_sessions"))
            assertEquals(0, countTableRows("alarm_admission_tombstones"))
        } finally {
            controller.destroy()
        }
    }

    // L06 (F27): Background SnoozeRefire of lower A while higher B is SNOOZED updates DB logically, delivers 0 audio, and stops placeholder FGS
    @Test
    fun L06_f27_backgroundRefireUnderSnoozedFgStopsPlaceholderFgsWithZeroAudio() = runBlocking {
        val tA = baseWallMs
        val snoozeAtA = tA + 200_000L
        val tB = tA + 10_000L
        val snoozeAtB = tA + 500_000L
        var currentClock = Triple(tA, baseElapsedMs, baseBootCount)
        val alarmA = saveTestAlarm(97_012L, nextTriggerTime = tA, repeating = true)
        val alarmB = saveTestAlarm(97_013L, nextTriggerTime = tB, repeating = true)
        val fireA = AlarmFireDismissContract.fireId(alarmA.id, tA)
        val fireB = AlarmFireDismissContract.fireId(alarmB.id, tB)
        val scheduler = buildRealScheduler()

        val (c1, svc1) = buildService(clockProvider = { currentClock }, schedulerOverride = scheduler)
        val tokenA: String
        try {
            val lA = CompletableDeferred<Unit>()
            svc1.testStartAlarmCompletionLatch = lA
            svc1.onStartCommand(AlarmFireDismissContract.startServiceIntent(context, alarmA.id, tA, fireA, expectedGeneration = 1), 0, 1)
            awaitLatch(lA)
            val sA = CompletableDeferred<Unit>()
            svc1.testOnSnoozeActionCompletionLatch = sA
            svc1.onStartCommand(AlarmFireDismissContract.snoozeServiceIntent(context, alarmA.id, tA, fireA, snoozeAtMillis = snoozeAtA), 0, 2)
            awaitLatch(sA)
            tokenA = issuedOccurrenceDao.getOccurrencesByAlarmAndScheduledAt(alarmA.id, snoozeAtA).single().issueToken
        } finally {
            c1.destroy()
        }

        AlarmService.clearUiGuardsForTesting()
        currentClock = Triple(tB, baseElapsedMs + 10_000L, baseBootCount)
        val (c2, svc2) = buildService(clockProvider = { currentClock }, schedulerOverride = scheduler)
        try {
            val lB = CompletableDeferred<Unit>()
            svc2.testStartAlarmCompletionLatch = lB
            svc2.onStartCommand(AlarmFireDismissContract.startServiceIntent(context, alarmB.id, tB, fireB, expectedGeneration = 1), 0, 3)
            awaitLatch(lB)
            val sB = CompletableDeferred<Unit>()
            svc2.testOnSnoozeActionCompletionLatch = sB
            svc2.onStartCommand(AlarmFireDismissContract.snoozeServiceIntent(context, alarmB.id, tB, fireB, snoozeAtMillis = snoozeAtB), 0, 4)
            awaitLatch(sB)
        } finally {
            c2.destroy()
        }

        // Now A refires while B (seq=2) is SNOOZED Logical FG -> A becomes FIRING in DB, 0 audio, placeholder FGS stopped!
        AlarmService.clearUiGuardsForTesting()
        currentClock = Triple(snoozeAtA, baseElapsedMs + 200_000L, baseBootCount)
        val (c3, svc3) = buildService(clockProvider = { currentClock }, schedulerOverride = scheduler)
        try {
            val lRefireA = CompletableDeferred<Unit>()
            svc3.testStartAlarmCompletionLatch = lRefireA
            svc3.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(
                    context = context,
                    alarmId = alarmA.id,
                    scheduledAt = snoozeAtA,
                    fireId = AlarmFireDismissContract.fireId(alarmA.id, snoozeAtA),
                    expectedGeneration = 1,
                    issueToken = tokenA
                ),
                0, 5
            )
            awaitLatch(lRefireA)

            assertEquals(AlarmSessionState.FIRING.name, sessionRepository.getActiveSessionsForAlarm(alarmA.id).single().sessionState)
            assertEquals(AlarmSessionState.SNOOZED.name, sessionRepository.getActiveSessionsForAlarm(alarmB.id).single().sessionState)
            assertFalse("F27: Lower A refire under SNOOZED FG B must deliver zero audio", svc3.testAudioStarted.get())
            assertTrue("Placeholder FGS must stop when FG is not ringing-eligible", shadowOf(svc3).isForegroundStopped)
            assertTrue(shadowOf(svc3).isStoppedBySelf)
        } finally {
            c3.destroy()
        }
    }

    // L07 (F29): Second writer bypasses bridge lease cache -> AlarmService SNOOZE/DISMISS for preempted A rejected atomically
    @Test
    fun L07_f29_secondWriterAdmitsHigherSessionWhileServiceCachesOldLeaseRejectsOldOwnerActions() = runBlocking {
        val tA = baseWallMs
        val tB = tA + 10_000L
        var currentClock = Triple(tA, baseElapsedMs, baseBootCount)
        val alarmA = saveTestAlarm(97_014L, nextTriggerTime = tA)
        val alarmB = saveTestAlarm(97_015L, nextTriggerTime = tB)
        val fireA = AlarmFireDismissContract.fireId(alarmA.id, tA)
        val fireB = AlarmFireDismissContract.fireId(alarmB.id, tB)
        val scheduler = buildRealScheduler()

        val (controller, service) = buildService(clockProvider = { currentClock }, schedulerOverride = scheduler)
        try {
            val lA = CompletableDeferred<Unit>()
            service.testStartAlarmCompletionLatch = lA
            service.onStartCommand(AlarmFireDismissContract.startServiceIntent(context, alarmA.id, tA, fireA, expectedGeneration = 1), 0, 1)
            awaitLatch(lA)
            val cachedLeaseA = service.currentCanonicalOwnerLeaseForTesting()
            assertNotNull(cachedLeaseA)

            // Simulate 2nd writer admitting B directly via TransitionEngine (service & bridge cache still hold A!)
            val transitionEngine = AlarmSessionTransitionEngine(sessionRepository)
            val directB = transitionEngine.admitSession(
                AlarmSessionInactiveAdapter.createAdmitEvent(
                    alarm = alarmB,
                    settings = AppSettings(autoSilenceMinutes = 10),
                    effectiveNormalAutoSilenceMinutes = 10,
                    fireId = fireB,
                    occurrenceKey = com.sysadmindoc.alarmclock.data.model.AlarmOccurrenceId.fromAlarm(alarmB, tB).key,
                    canonicalBaseTriggerMs = tB,
                    scheduledTargetEpochMs = tB,
                    nowEpochMs = tB,
                    elapsedRealtimeMs = baseElapsedMs + 10_000L,
                    bootCount = baseBootCount
                )
            ) as SessionTransitionOutcome.Success
            assertEquals(AlarmSessionState.FIRING.name, directB.session.sessionState)

            // User clicks SNOOZE for A -> rejected atomically before arming/committing SNOOZED!
            currentClock = Triple(tB + 1_000L, baseElapsedMs + 11_000L, baseBootCount)
            val sA = CompletableDeferred<Unit>()
            service.testOnSnoozeActionCompletionLatch = sA
            service.onStartCommand(
                AlarmFireDismissContract.snoozeServiceIntent(context, alarmA.id, tA, fireA, snoozeAtMillis = tB + 301_000L),
                0, 2
            )
            awaitLatch(sA)
            assertEquals(AlarmSessionState.FIRING.name, sessionRepository.getActiveSessionsForAlarm(alarmA.id).single().sessionState)
            assertTrue(
                incidentRepository.getRecent(20).any { it.alarmId == alarmA.id && it.reasonCode == "SNOOZE_CANONICAL_CAS_FAILED" }
            )

            // User clicks DISMISS for A -> rejected atomically inside writerMutex without completing A!
            val dA = CompletableDeferred<Unit>()
            setFieldIfPresent(service, "testOnDismissActionCompletionLatch", dA)
            service.onStartCommand(AlarmFireDismissContract.dismissServiceIntent(context, alarmA.id, tA, fireA), 0, 3)
            awaitLatch(dA)
            assertEquals(AlarmSessionState.FIRING.name, sessionRepository.getActiveSessionsForAlarm(alarmA.id).single().sessionState)
            assertTrue(
                incidentRepository.getRecent(20).any { it.alarmId == alarmA.id && it.reasonCode == "DISMISS_CANONICAL_CAS_FAILED" }
            )
        } finally {
            controller.destroy()
        }
    }

    // L08 (F29 Barrier 4): Owner change after Election and immediately before Effect aborts stale A effects cleanly with 0 audio/projection
    @Test
    fun L08_f29_barrier4_ownerChangeAfterElectionImmediatelyBeforeEffectAbortsStaleEffects() = runBlocking {
        val tA = baseWallMs
        val tB = tA + 10_000L
        var currentClock = Triple(tA, baseElapsedMs, baseBootCount)
        val alarmA = saveTestAlarm(97_016L, nextTriggerTime = tA)
        val alarmB = saveTestAlarm(97_017L, nextTriggerTime = tB)
        val fireA = AlarmFireDismissContract.fireId(alarmA.id, tA)
        val fireB = AlarmFireDismissContract.fireId(alarmB.id, tB)

        val (controller, service) = buildService(clockProvider = { currentClock })
        try {
            val enteredEffectBarrier = CompletableDeferred<Unit>()
            val releaseEffectBarrier = CompletableDeferred<Unit>()
            setFieldIfPresent(service, "testBeforeDeliverFiringEffectsHook", suspend {
                enteredEffectBarrier.complete(Unit)
                releaseEffectBarrier.await()
            })

            val lA = CompletableDeferred<Unit>()
            service.testStartAlarmCompletionLatch = lA
            service.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarmA.id, tA, fireA, expectedGeneration = 1),
                0, 1
            )

            // Wait until Election completed for A and execution paused immediately before Effect delivery!
            awaitLatch(enteredEffectBarrier)
            val preEffectLeaseA = activeBridge.currentOwnerLeaseOrNull()
            assertNotNull("A was elected before barrier", preEffectLeaseA)

            // 2nd writer (separate TransitionEngine) admits B behind AlarmService's back!
            val secondEngine = AlarmSessionTransitionEngine(sessionRepository)
            val admitB = secondEngine.admitSession(
                AlarmSessionInactiveAdapter.createAdmitEvent(
                    alarm = alarmB,
                    settings = AppSettings(autoSilenceMinutes = 10),
                    effectiveNormalAutoSilenceMinutes = 10,
                    fireId = fireB,
                    occurrenceKey = com.sysadmindoc.alarmclock.data.model.AlarmOccurrenceId.fromAlarm(alarmB, tB).key,
                    canonicalBaseTriggerMs = tB,
                    scheduledTargetEpochMs = tB,
                    nowEpochMs = tB,
                    elapsedRealtimeMs = baseElapsedMs + 10_000L,
                    bootCount = baseBootCount
                )
            ) as SessionTransitionOutcome.Success
            assertEquals(AlarmSessionState.FIRING.name, admitB.session.sessionState)

            // Release barrier: A must abort effect delivery cleanly (0 audio, 0 activeAlarm projection)!
            releaseEffectBarrier.complete(Unit)
            awaitLatch(lA)

            assertFalse("Preempted A must deliver ZERO audio when owner changed before Effect", service.testAudioStarted.get())
            assertNull("Preempted A must NOT set activeAlarm projection", AlarmService.activeAlarm.get())
            assertNull(service.currentCanonicalOwnerLeaseForTesting())
            assertFalse(activeBridge.isOwnerLeaseCurrent(preEffectLeaseA))
            assertTrue(shadowOf(service).isForegroundStopped)
            assertTrue(shadowOf(service).isStoppedBySelf)
            assertTrue(
                incidentRepository.getRecent(20).any {
                    it.alarmId == alarmA.id && it.reasonCode == "EFFECT_ABORTED_OWNER_CHANGED_BEFORE_EFFECT"
                }
            )

            // Now recover / elect true FG B cleanly
            setFieldIfPresent(service, "testBeforeDeliverFiringEffectsHook", null)
            currentClock = Triple(tB + 1_000L, baseElapsedMs + 11_000L, baseBootCount)
            val recoveredB = service.recoverCanonicalForegroundState()
            assertTrue(recoveredB)
            assertEquals(alarmB.id, AlarmService.activeAlarm.get()?.alarmId)
            assertTrue(service.testAudioStarted.get())
        } finally {
            setFieldIfPresent(service, "testBeforeDeliverFiringEffectsHook", null)
            controller.destroy()
        }
    }

    // L09 (F29 Barrier 4b): Owner change inside deliverFiringSideEffects right before startAudio aborts audio onset
    @Test
    fun L09_f29_barrier4b_ownerChangeImmediatelyBeforeAudioOnsetAbortsAudio() = runBlocking {
        val tA = baseWallMs
        val tB = tA + 10_000L
        val currentClock = Triple(tA, baseElapsedMs, baseBootCount)
        val alarmA = saveTestAlarm(97_018L, nextTriggerTime = tA)
        val alarmB = saveTestAlarm(97_019L, nextTriggerTime = tB)
        val fireA = AlarmFireDismissContract.fireId(alarmA.id, tA)
        val fireB = AlarmFireDismissContract.fireId(alarmB.id, tB)

        val (controller, service) = buildService(clockProvider = { currentClock })
        try {
            val enteredAudioBarrier = CompletableDeferred<Unit>()
            val releaseAudioBarrier = CompletableDeferred<Unit>()
            setFieldIfPresent(service, "testBeforeAudioStartHook", suspend {
                enteredAudioBarrier.complete(Unit)
                releaseAudioBarrier.await()
            })

            val lA = CompletableDeferred<Unit>()
            service.testStartAlarmCompletionLatch = lA
            service.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarmA.id, tA, fireA, expectedGeneration = 1),
                0, 1
            )

            awaitLatch(enteredAudioBarrier)

            val secondEngine = AlarmSessionTransitionEngine(sessionRepository)
            secondEngine.admitSession(
                AlarmSessionInactiveAdapter.createAdmitEvent(
                    alarm = alarmB,
                    settings = AppSettings(autoSilenceMinutes = 10),
                    effectiveNormalAutoSilenceMinutes = 10,
                    fireId = fireB,
                    occurrenceKey = com.sysadmindoc.alarmclock.data.model.AlarmOccurrenceId.fromAlarm(alarmB, tB).key,
                    canonicalBaseTriggerMs = tB,
                    scheduledTargetEpochMs = tB,
                    nowEpochMs = tB,
                    elapsedRealtimeMs = baseElapsedMs + 10_000L,
                    bootCount = baseBootCount
                )
            ) as SessionTransitionOutcome.Success

            releaseAudioBarrier.complete(Unit)
            awaitLatch(lA)

            assertFalse("Audio MUST NOT start for preempted A", service.testAudioStarted.get())
            // The service writes this record in the background, so the start can complete before it is stored.
            withTimeout(30_000L) {
                while (incidentRepository.getRecent(20).none {
                        it.alarmId == alarmA.id && it.reasonCode == "EFFECT_ABORTED_OWNER_CHANGED_BEFORE_EFFECT"
                    }
                ) delay(10L)
            }
            assertFalse("Audio MUST NOT start for preempted A", service.testAudioStarted.get())
        } finally {
            setFieldIfPresent(service, "testBeforeAudioStartHook", null)
            controller.destroy()
        }
    }

    // L10 (F49): AlarmService.onDestroy releases live lease so same-process election resumes orphaned PAUSED_CHALLENGE
    @Test
    fun L10_f49_onDestroyReleasesLiveLeaseResumesChallenge() = runBlocking {
        val t0 = baseWallMs
        var currentClock = Triple(t0, baseElapsedMs, baseBootCount)
        val alarm = saveTestAlarm(97_020L, nextTriggerTime = t0, repeating = false)
        val fireId = AlarmFireDismissContract.fireId(alarm.id, t0)

        val (controller, service) = buildService(clockProvider = { currentClock })
        val pausedSessionId: String
        val leaseAfterPause: com.sysadmindoc.alarmclock.domain.session.ForegroundOwnerLease
        try {
            val lStart = CompletableDeferred<Unit>()
            service.testStartAlarmCompletionLatch = lStart
            service.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarm.id, t0, fireId, expectedGeneration = 1),
                0,
                1
            )
            awaitLatch(lStart)

            // Advance 25s and pause challenge via AlarmService (updates both activeBridge & service lease)
            currentClock = Triple(t0 + 25_000L, baseElapsedMs + 25_000L, baseBootCount)
            val sPrePause = sessionRepository.getActiveSessionsForAlarm(alarm.id).single()
            pausedSessionId = sPrePause.sessionId
            val leasePrePause = activeBridge.currentOwnerLeaseOrNull()!!
            val env = AlarmFireDismissContract.CanonicalEnvelope.fromSession(sPrePause, leasePrePause)

            val lPause = CompletableDeferred<Unit>()
            setFieldIfPresent(service, "testOnChallengeActionCompletionLatch", lPause)
            service.onStartCommand(
                AlarmFireDismissContract.challengeAttemptPauseServiceIntent(
                    context = context,
                    alarmId = alarm.id,
                    scheduledAt = t0,
                    fireId = fireId,
                    canonicalEnvelope = env
                ),
                0,
                2
            )
            awaitLatch(lPause)

            val paused = sessionRepository.getSessionById(pausedSessionId)!!
            assertEquals("PAUSED_CHALLENGE", paused.fgTimerState)
            assertEquals(25_000L, paused.fgAccumulatedElapsedMs)
            leaseAfterPause = service.currentCanonicalOwnerLeaseForTesting()!!
            assertTrue(activeBridge.isOwnerLeaseCurrent(leaseAfterPause))
        } finally {
            controller.destroy()
        }

        // After AlarmService.onDestroy(), activeBridge must have released the lease!
        assertFalse(activeBridge.isOwnerLeaseCurrent(leaseAfterPause))
        assertNull(activeBridge.currentOwnerLeaseOrNull())

        // Same-process recovery (even with resumePausedChallenge = false) sees !hasLiveOwnerLease and resumes PAUSED_CHALLENGE preserving 25s
        val recovered = activeBridge.electForegroundOwner(
            nowWallClockMs = t0 + 85_000L,
            elapsedRealtimeMs = baseElapsedMs + 85_000L,
            bootCount = baseBootCount,
            resumePausedChallenge = false
        ) as com.sysadmindoc.alarmclock.domain.session.LifoForegroundElectionResult.ForegroundOwner
        assertEquals(pausedSessionId, recovered.session.sessionId)
        assertEquals("RUNNING", recovered.session.fgTimerState)
        assertEquals(25_000L, recovered.session.fgAccumulatedElapsedMs)
        assertEquals(baseElapsedMs + 85_000L, recovered.session.fgSegmentStartElapsedMs)
    }

    private fun readServiceInstanceToken(service: AlarmService): String {
        val field = AlarmService::class.java.declaredFields.firstOrNull { it.name == "serviceInstanceToken" }
            ?: throw AssertionError("AlarmService missing field 'serviceInstanceToken'")
        field.isAccessible = true
        return field.get(service) as String
    }

    // E35 V1: Old Service destroy on same session MUST NOT release new Service's lease or pause its RUNNING timer
    @Test
    fun V1_sameSessionDifferentServiceInstanceDestroyDoesNotReleaseNewServiceLease() = runBlocking {
        val t0 = baseWallMs
        val alarm = saveTestAlarm(97_101L, nextTriggerTime = t0, repeating = false)
        val fireId = AlarmFireDismissContract.fireId(alarm.id, t0)

        val (controller1, service1) = buildService()
        val (controller2, service2) = buildService()
        var destroyed1 = false
        var destroyed2 = false
        try {
            val token1 = readServiceInstanceToken(service1)
            val token2 = readServiceInstanceToken(service2)
            assertNotEquals(token1, token2)

            val lStart1 = CompletableDeferred<Unit>()
            service1.testStartAlarmCompletionLatch = lStart1
            service1.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarm.id, t0, fireId, expectedGeneration = 1),
                0,
                1
            )
            awaitLatch(lStart1)

            val lease1 = service1.currentCanonicalOwnerLeaseForTesting()!!
            assertEquals(1L, lease1.ownerEpoch)
            assertTrue(activeBridge.isOwnerLeaseCurrent(lease1))

            // New Service instance elects the exact same session A
            val election2 = activeBridge.electForegroundOwnerForService(
                nowWallClockMs = t0 + 1_000L,
                elapsedRealtimeMs = baseElapsedMs + 1_000L,
                bootCount = baseBootCount,
                serviceInstanceToken = token2,
                isServiceAlive = { true }
            ) as LifoForegroundElectionResult.ForegroundOwner
            val lease2 = election2.ownerLease
            assertEquals(lease1.sessionId, lease2.sessionId)
            assertEquals(lease1.sessionVersion, lease2.sessionVersion)
            assertTrue("New Service instance must receive a higher ownerEpoch", lease2.ownerEpoch > lease1.ownerEpoch)
            assertEquals(lease2, activeBridge.currentOwnerLeaseOrNull())

            // Destroy old Service 1 after Service 2 acquired lease2 on the same session
            controller1.destroy()
            destroyed1 = true

            // Old Service 1 lease release & delayed compensation must both reject cleanly without touching lease2
            assertFalse(activeBridge.releaseOwnerLeaseOnServiceDestroy(lease1, token1))
            val compOutcome = activeBridge.releaseOwnerLeaseAndPauseUnstartedForegroundOnDestroy(
                expectedLease = lease1,
                serviceInstanceToken = token1,
                nowWallClockMs = t0 + 1_500L,
                elapsedRealtimeMs = baseElapsedMs + 1_500L,
                bootCount = baseBootCount
            )
            assertTrue(
                "Delayed old-Service compensation must be skipped: $compOutcome",
                compOutcome is AlarmSessionRuntimeBridge.DestroyCompensationOutcome.SkippedNewerOwnerOrWatermark &&
                    compOutcome.reason == "OWNER_LEASE_SUPERSEDED"
            )

            assertEquals(lease2, activeBridge.currentOwnerLeaseOrNull())
            assertTrue(activeBridge.isOwnerLeaseCurrent(lease2))
            assertFalse(activeBridge.isOwnerLeaseCurrent(lease1))

            // Confirm Service 2's serviceInstanceToken identity still owns lease2 (reuse preserves epoch, distinct token increments)
            val reElection2 = activeBridge.electForegroundOwnerForService(
                nowWallClockMs = t0 + 2_000L,
                elapsedRealtimeMs = baseElapsedMs + 2_000L,
                bootCount = baseBootCount,
                serviceInstanceToken = token2,
                isServiceAlive = { true }
            ) as LifoForegroundElectionResult.ForegroundOwner
            assertEquals(lease2, reElection2.ownerLease)

            val sessionInRoom = sessionRepository.getSessionById(lease1.sessionId)!!
            assertEquals(AlarmSessionState.FIRING.name, sessionInRoom.sessionState)
            assertEquals("RUNNING", sessionInRoom.fgTimerState)
            assertEquals(baseElapsedMs, sessionInRoom.fgSegmentStartElapsedMs)
            assertEquals(0L, sessionInRoom.fgAccumulatedElapsedMs)

            controller2.destroy()
            destroyed2 = true
        } finally {
            if (!destroyed1) controller1.destroy()
            if (!destroyed2) controller2.destroy()
        }
    }

    // E35 V2: Check-to-clear race between reading state and CAS clear does NOT clobber concurrent new Service lease and does NOT block Main on Mutex
    @Test
    fun V2_checkToClearRaceIsAtomicWithoutMainMutex() = runBlocking {
        val t0 = baseWallMs
        val alarm = saveTestAlarm(97_102L, nextTriggerTime = t0, repeating = false)
        val fireId = AlarmFireDismissContract.fireId(alarm.id, t0)

        val (controller1, service1) = buildService()
        val (controller2, service2) = buildService()
        try {
            val token1 = readServiceInstanceToken(service1)
            val token2 = readServiceInstanceToken(service2)

            val lStart1 = CompletableDeferred<Unit>()
            service1.testStartAlarmCompletionLatch = lStart1
            service1.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarm.id, t0, fireId, expectedGeneration = 1),
                0,
                1
            )
            awaitLatch(lStart1)
            val lease1 = service1.currentCanonicalOwnerLeaseForTesting()!!

            val enteredCheckWindow = CountDownLatch(1)
            val allowCasToProceed = CountDownLatch(1)
            val workerReleaseResult = AtomicBoolean(true)

            activeBridge.testBeforeReleaseOwnerLeaseCasHook = {
                if (enteredCheckWindow.count > 0) {
                    enteredCheckWindow.countDown()
                    assertTrue(
                        "Timed out waiting to resume check-to-clear CAS",
                        allowCasToProceed.await(5, TimeUnit.SECONDS)
                    )
                }
            }

            // Simulate old Service destroy entering releaseOwnerLeaseOnServiceDestroy and pausing right after check
            val releaseThread = thread(start = true, name = "e35-v2-release-race") {
                workerReleaseResult.set(activeBridge.releaseOwnerLeaseOnServiceDestroy(lease1, token1))
            }

            assertTrue(
                "Old Service must enter check-to-clear window",
                enteredCheckWindow.await(5, TimeUnit.SECONDS)
            )

            // Concurrently while old thread is paused inside releaseOwnerLeaseOnServiceDestroy, Service 2 elects on bridgeMutex
            // Proves releaseOwnerLeaseOnServiceDestroy holds NO Mutex and election issues lease2 cleanly
            val election2 = activeBridge.electForegroundOwnerForService(
                nowWallClockMs = t0 + 1_000L,
                elapsedRealtimeMs = baseElapsedMs + 1_000L,
                bootCount = baseBootCount,
                serviceInstanceToken = token2,
                isServiceAlive = { true }
            ) as LifoForegroundElectionResult.ForegroundOwner
            val lease2 = election2.ownerLease
            assertTrue(lease2.ownerEpoch > lease1.ownerEpoch)

            // Now resume old thread's CAS: AtomicReference.compareAndSet MUST fail and return false without clearing lease2
            allowCasToProceed.countDown()
            releaseThread.join(5_000L)
            assertFalse("Release thread must finish cleanly", releaseThread.isAlive)

            assertFalse("Stale check-to-clear race must return false", workerReleaseResult.get())
            assertEquals(lease2, activeBridge.currentOwnerLeaseOrNull())
            assertTrue(activeBridge.isOwnerLeaseCurrent(lease2))

            val sessionInRoom = sessionRepository.getSessionById(lease1.sessionId)!!
            assertEquals(AlarmSessionState.FIRING.name, sessionInRoom.sessionState)
            assertEquals("RUNNING", sessionInRoom.fgTimerState)
        } finally {
            activeBridge.testBeforeReleaseOwnerLeaseCasHook = null
            controller1.destroy()
            controller2.destroy()
        }
    }

    // E35 V3: Compensation conflict with newer owner (real Room NON_FOREGROUND_OWNER_REJECTED & CAS_CONFLICT_SUPERSEDED) does NOT stop newer owner's FG timer
    @Test
    fun V3_compensationConflictWithNewerOwnerDoesNotStopNewerOwnerTimer() = runBlocking {
        // Part A: Real AlarmService NonCancellable destroy fence during B->A promotion vs concurrent newer owner C admission (NON_FOREGROUND_OWNER_REJECTED)
        val tA = baseWallMs
        val tB = tA + 1_000L
        val tC = tA + 65_000L
        val alarmA = saveTestAlarm(97_103L, nextTriggerTime = tA, repeating = false)
        val alarmB = saveTestAlarm(97_104L, nextTriggerTime = tB, repeating = false)
        val alarmC = saveTestAlarm(97_108L, nextTriggerTime = tC, repeating = false)
        val fireIdA = AlarmFireDismissContract.fireId(alarmA.id, tA)
        val fireIdB = AlarmFireDismissContract.fireId(alarmB.id, tB)
        val fireIdC = AlarmFireDismissContract.fireId(alarmC.id, tC)

        val secondBridge = AlarmSessionRuntimeBridge(
            authority = activeAuthority,
            repository = sessionRepository,
            transitionEngine = AlarmSessionTransitionEngine(sessionRepository),
            inactiveAdapter = AlarmSessionInactiveAdapter,
            issuedOccurrenceDao = issuedOccurrenceDao,
            durableOperationIntentDao = durableIntentDao,
            alarmDao = db.alarmDao(),
            scheduleAuthorityDao = db.scheduleAuthorityDao()
        )

        var currentClock = Triple(tA, baseElapsedMs, baseBootCount)
        val prefs1Min = buildPreferencesMock(autoSilenceMinutes = 1)
        val (controller1, service1) = buildService(
            clockProvider = { currentClock },
            prefsOverride = prefs1Min
        )
        var destroyed1 = false
        try {
            val lStartA = CompletableDeferred<Unit>()
            service1.testStartAlarmCompletionLatch = lStartA
            service1.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarmA.id, tA, fireIdA, expectedGeneration = 1),
                0,
                1
            )
            awaitLatch(lStartA)

            currentClock = Triple(tB, baseElapsedMs + 1_000L, baseBootCount)
            service1.testBeforeAudioStartHook = {
                if (AlarmService.activeAlarm.get()?.alarmId == alarmB.id) {
                    // Advance clock before scheduleCanonicalAutoEndIfNeeded computes remainingMs so autoSilenceJob fires immediately (T05C pattern)
                    currentClock = Triple(tC, baseElapsedMs + 65_000L, baseBootCount)
                }
            }
            val lStartB = CompletableDeferred<Unit>()
            service1.testStartAlarmCompletionLatch = lStartB
            service1.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarmB.id, tB, fireIdB, expectedGeneration = 1),
                0,
                2
            )
            awaitLatch(lStartB)

            val reachedDestroyBoundary = CompletableDeferred<Unit>()
            val releaseDestroyBoundary = CompletableDeferred<Unit>()
            val compensationCasHookReached = CompletableDeferred<Unit>()
            var cSessionId = ""

            activeBridge.testAfterReconcileBeforeLeaseHook = {
                reachedDestroyBoundary.complete(Unit)
                releaseDestroyBoundary.await()
            }
            activeBridge.testBeforeCompensationCasHook = {
                // External/second owner bridge admits & elects C right before Service 1's compensation CAS executes
                val admitC = secondBridge.onStart(
                    com.sysadmindoc.alarmclock.domain.session.BridgeStartRequest(
                        alarm = alarmC,
                        settings = prefs1Min.getCachedSettings(),
                        effectiveNormalAutoSilenceMinutes = 1,
                        fireId = fireIdC,
                        canonicalBaseTriggerMs = tC,
                        scheduledTargetEpochMs = tC,
                        nowWallClockMs = tC,
                        elapsedRealtimeMs = baseElapsedMs + 65_000L,
                        bootCount = baseBootCount,
                        incomingExpectedGeneration = 1
                    )
                )
                val admitCanonical = admitC as SessionBridgeOutcome.CanonicalResult
                cSessionId = (admitCanonical.outcome as SessionTransitionOutcome.Success).session.sessionId
                val elecC = secondBridge.electForegroundOwnerForService(
                    nowWallClockMs = tC,
                    elapsedRealtimeMs = baseElapsedMs + 65_000L,
                    bootCount = baseBootCount,
                    serviceInstanceToken = "e35-v3-service2-c",
                    isServiceAlive = { true }
                )
                val elecOwner = elecC as LifoForegroundElectionResult.ForegroundOwner
                assertEquals(cSessionId, elecOwner.session.sessionId)
                compensationCasHookReached.complete(Unit)
            }

            awaitLatch(reachedDestroyBoundary)

            controller1.destroy()
            destroyed1 = true
            releaseDestroyBoundary.complete(Unit)

            withTimeout(5_000L) {
                while (!compensationCasHookReached.isCompleted) {
                    ShadowLooper.idleMainLooper()
                    delay(10L)
                }
            }
            // Allow post-hook Room CAS call in NonCancellable compensation to finish
            repeat(10) {
                ShadowLooper.idleMainLooper()
                delay(20L)
            }

            assertTrue("cSessionId must be populated", cSessionId.isNotEmpty())
            val cPersisted = sessionRepository.getSessionById(cSessionId)!!
            assertEquals(AlarmSessionState.FIRING.name, cPersisted.sessionState)
            assertEquals("RUNNING", cPersisted.fgTimerState)
            assertEquals(baseElapsedMs + 65_000L, cPersisted.fgSegmentStartElapsedMs)

            val unresolvedIncidents = incidentRepository.getRecent(20).filter {
                it.reasonCode.startsWith("DESTROY_COMP_UNRESOLVED")
            }
            assertTrue("Legitimate NON_FOREGROUND_OWNER_REJECTED must NOT emit unresolved incident", unresolvedIncidents.isEmpty())
        } finally {
            service1.testBeforeAudioStartHook = null
            activeBridge.testAfterReconcileBeforeLeaseHook = null
            activeBridge.testBeforeCompensationCasHook = null
            if (!destroyed1) controller1.destroy()
        }

        // Part B: Same-session CAS_CONFLICT superseded when newer owner updates segment before compensation CAS
        clearAllCanonicalTables()
        val tSame = tA + 10_000L
        val alarmSame = saveTestAlarm(97_105L, nextTriggerTime = tSame, repeating = false)
        val fireIdSame = AlarmFireDismissContract.fireId(alarmSame.id, tSame)
        val admitSame = activeBridge.onStart(
            com.sysadmindoc.alarmclock.domain.session.BridgeStartRequest(
                alarm = alarmSame,
                settings = buildPreferencesMock().getCachedSettings(),
                effectiveNormalAutoSilenceMinutes = 10,
                fireId = fireIdSame,
                canonicalBaseTriggerMs = tSame,
                scheduledTargetEpochMs = tSame,
                nowWallClockMs = tSame,
                elapsedRealtimeMs = baseElapsedMs + 10_000L,
                bootCount = baseBootCount,
                incomingExpectedGeneration = 1
            )
        ) as SessionBridgeOutcome.CanonicalResult
        val sameSessionId = (admitSame.outcome as SessionTransitionOutcome.Success).session.sessionId
        val leaseSame = (
            activeBridge.electForegroundOwnerForService(
                nowWallClockMs = tSame,
                elapsedRealtimeMs = baseElapsedMs + 10_000L,
                bootCount = baseBootCount,
                serviceInstanceToken = "e35-v3-service1-same",
                isServiceAlive = { true }
            ) as LifoForegroundElectionResult.ForegroundOwner
        ).ownerLease

        activeBridge.testBeforeCompensationCasHook = {
            // Simulate concurrent newer owner updating the RUNNING segment start on the same session
            val current = sessionRepository.getSessionById(sameSessionId)!!
            val updated = db.alarmSessionDao().updateForegroundTimerSegmentOnly(
                sessionId = current.sessionId,
                expectedVersion = current.sessionVersion,
                expectedState = current.sessionState,
                expectedFgTimerState = current.fgTimerState,
                expectedFgAccumulatedElapsedMs = current.fgAccumulatedElapsedMs,
                expectedFgSegmentStartElapsedMs = current.fgSegmentStartElapsedMs,
                expectedFgSegmentBootCount = current.fgSegmentBootCount,
                updatedAtEpochMs = tSame + 5_000L,
                fgAccumulatedElapsedMs = current.fgAccumulatedElapsedMs,
                fgSegmentStartElapsedMs = baseElapsedMs + 15_000L,
                fgSegmentBootCount = baseBootCount,
                fgTimerState = "RUNNING"
            )
            assertEquals(1, updated)
        }
        try {
            val outcomeSame = activeBridge.releaseOwnerLeaseAndPauseUnstartedForegroundOnDestroy(
                expectedLease = leaseSame,
                serviceInstanceToken = "e35-v3-service1-same",
                nowWallClockMs = tSame + 6_000L,
                elapsedRealtimeMs = baseElapsedMs + 16_000L,
                bootCount = baseBootCount
            )
            assertTrue(
                "Expected SkippedNewerOwnerOrWatermark(CAS_CONFLICT_SUPERSEDED, CAS_CONFLICT), got $outcomeSame",
                outcomeSame is AlarmSessionRuntimeBridge.DestroyCompensationOutcome.SkippedNewerOwnerOrWatermark &&
                    outcomeSame.reason == "CAS_CONFLICT_SUPERSEDED" &&
                    outcomeSame.casStatus == ForegroundCasUpdateStatus.CAS_CONFLICT
            )
            val persistedSame = sessionRepository.getSessionById(sameSessionId)!!
            assertEquals("RUNNING", persistedSame.fgTimerState)
            assertEquals(baseElapsedMs + 15_000L, persistedSame.fgSegmentStartElapsedMs)
        } finally {
            activeBridge.testBeforeCompensationCasHook = null
        }
    }

    // E35 V4: Unresolved compensation is NEVER treated as success, surfaces incident/blocked, and existing Recovery handles remaining RUNNING segment safely
    @Test
    fun V4_unresolvedCompensationIsSurfacedAndSafelyHandledByRecoveryContract() = runBlocking {
        // Part A: Real Room UPPER_SESSION_UNKNOWN_OR_QUARANTINE via AlarmService NonCancellable destroy fence emits FAILED incident
        val tA = baseWallMs
        val tB = tA + 1_000L
        val tTimeout = tA + 65_000L
        val alarmA = saveTestAlarm(97_106L, nextTriggerTime = tA, repeating = false)
        val alarmB = saveTestAlarm(97_109L, nextTriggerTime = tB, repeating = false)
        val fireIdA = AlarmFireDismissContract.fireId(alarmA.id, tA)
        val fireIdB = AlarmFireDismissContract.fireId(alarmB.id, tB)

        var currentClock = Triple(tA, baseElapsedMs, baseBootCount)
        val prefs1Min = buildPreferencesMock(autoSilenceMinutes = 1)
        val (controller1, service1) = buildService(
            clockProvider = { currentClock },
            prefsOverride = prefs1Min
        )
        var destroyed1 = false
        var quarantinedSessionId = ""
        try {
            val lStartA = CompletableDeferred<Unit>()
            service1.testStartAlarmCompletionLatch = lStartA
            service1.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarmA.id, tA, fireIdA, expectedGeneration = 1),
                0,
                1
            )
            awaitLatch(lStartA)

            currentClock = Triple(tB, baseElapsedMs + 1_000L, baseBootCount)
            service1.testBeforeAudioStartHook = {
                if (AlarmService.activeAlarm.get()?.alarmId == alarmB.id) {
                    currentClock = Triple(tTimeout, baseElapsedMs + 65_000L, baseBootCount)
                }
            }
            val lStartB = CompletableDeferred<Unit>()
            service1.testStartAlarmCompletionLatch = lStartB
            service1.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarmB.id, tB, fireIdB, expectedGeneration = 1),
                0,
                2
            )
            awaitLatch(lStartB)

            val reachedDestroyBoundary = CompletableDeferred<Unit>()
            val releaseDestroyBoundary = CompletableDeferred<Unit>()
            activeBridge.testAfterReconcileBeforeLeaseHook = {
                reachedDestroyBoundary.complete(Unit)
                releaseDestroyBoundary.await()
            }
            activeBridge.testBeforeCompensationCasHook = {
                val liveA = sessionRepository.getActiveSessionsForAlarm(alarmA.id).single()
                quarantinedSessionId = liveA.sessionId
                db.openHelper.writableDatabase.execSQL(
                    """
                    INSERT INTO alarm_sessions (
                        sessionId, admissionKey, alarmId, originKind, originScheduleKind,
                        generation, revision, fireId, occurrenceKey,
                        canonicalBaseTriggerMs, scheduledTargetEpochMs,
                        sessionState, sessionVersion, creationSequence,
                        snoozeCount, refireEpochMs, challengeUnlocked,
                        createdAtEpochMs, createdElapsedRealtimeMs, bootCount,
                        updatedAtEpochMs, absoluteDeadlineEpochMs,
                        configurationSnapshotJson, snapshotVersion,
                        terminalReason, completedAtEpochMs,
                        fgAccumulatedElapsedMs, fgSegmentStartElapsedMs, fgSegmentBootCount,
                        fgTimerState, wakeCheckDeadlineElapsedMs, wakeCheckDeadlineEpochMs, wakeCheckBootCount
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NULL, NULL, ?, ?, ?, ?, -1, 0, -1)
                    """.trimIndent(),
                    arrayOf<Any>(
                        "corrupt-upper-${alarmA.id}",
                        "corrupt-admit-${alarmA.id}",
                        alarmA.id + 5000L,
                        "NORMAL",
                        "ONE_TIME",
                        1,
                        1,
                        "corrupt-fire",
                        "corrupt-occ",
                        tTimeout + 100L,
                        tTimeout + 100L,
                        "QUARANTINE",
                        1L,
                        999L,
                        0,
                        0L,
                        0,
                        tTimeout + 100L,
                        baseElapsedMs + 65_100L,
                        baseBootCount,
                        tTimeout + 100L,
                        tTimeout + 18_000_100L,
                        liveA.configurationSnapshotJson,
                        1,
                        0L,
                        -1L,
                        -1L,
                        "PAUSED_BG"
                    )
                )
            }

            awaitLatch(reachedDestroyBoundary)

            controller1.destroy()
            destroyed1 = true
            releaseDestroyBoundary.complete(Unit)

            // Wait for repository-owned recordAsync scope to commit incident row
            withTimeout(5_000L) {
                while (
                    incidentRepository.getRecent(20).none {
                        it.alarmId == alarmA.id &&
                            it.reasonCode == "DESTROY_COMP_UNRESOLVED_UPPER_SESSION_UNKNOWN_OR_QUARANTINE"
                    }
                ) {
                    ShadowLooper.idleMainLooper()
                    delay(10L)
                }
            }

            val aAfterQuarantine = sessionRepository.getSessionById(quarantinedSessionId)!!
            assertEquals("RUNNING", aAfterQuarantine.fgTimerState)
            val unresolvedEvent = incidentRepository.getRecent(20).first {
                it.alarmId == alarmA.id &&
                    it.reasonCode == "DESTROY_COMP_UNRESOLVED_UPPER_SESSION_UNKNOWN_OR_QUARANTINE"
            }
            assertEquals(AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE, unresolvedEvent.type)
            assertEquals(AlarmIncidentEvent.STATUS_FAILED, unresolvedEvent.status)
        } finally {
            service1.testBeforeAudioStartHook = null
            activeBridge.testAfterReconcileBeforeLeaseHook = null
            activeBridge.testBeforeCompensationCasHook = null
            if (!destroyed1) controller1.destroy()
        }

        // Part B: CAS_CONFLICT with original RUNNING segment still remaining in clean DB + Recovery contract verification
        clearAllCanonicalTables()
        val tClean = baseWallMs + 20_000L
        val alarmClean = saveTestAlarm(97_107L, nextTriggerTime = tClean, repeating = false)
        val fireIdClean = AlarmFireDismissContract.fireId(alarmClean.id, tClean)
        val spyRepo = spyk(sessionRepository)
        val spyBridge = AlarmSessionRuntimeBridge(
            authority = activeAuthority,
            repository = spyRepo,
            transitionEngine = AlarmSessionTransitionEngine(spyRepo),
            inactiveAdapter = AlarmSessionInactiveAdapter,
            issuedOccurrenceDao = issuedOccurrenceDao,
            durableOperationIntentDao = durableIntentDao,
            alarmDao = db.alarmDao(),
            scheduleAuthorityDao = db.scheduleAuthorityDao()
        )
        val admitClean = spyBridge.onStart(
            com.sysadmindoc.alarmclock.domain.session.BridgeStartRequest(
                alarm = alarmClean,
                settings = buildPreferencesMock().getCachedSettings(),
                effectiveNormalAutoSilenceMinutes = 10,
                fireId = fireIdClean,
                canonicalBaseTriggerMs = tClean,
                scheduledTargetEpochMs = tClean,
                nowWallClockMs = tClean,
                elapsedRealtimeMs = baseElapsedMs + 20_000L,
                bootCount = baseBootCount,
                incomingExpectedGeneration = 1
            )
        ) as SessionBridgeOutcome.CanonicalResult
        val cleanSessionId = (admitClean.outcome as SessionTransitionOutcome.Success).session.sessionId
        val cleanLease = (
            spyBridge.electForegroundOwnerForService(
                nowWallClockMs = tClean,
                elapsedRealtimeMs = baseElapsedMs + 20_000L,
                bootCount = baseBootCount,
                serviceInstanceToken = "e35-v4-spy-service",
                isServiceAlive = { true }
            ) as LifoForegroundElectionResult.ForegroundOwner
        ).ownerLease

        coEvery {
            spyRepo.casUpdateSessionStateIfForegroundOwner(
                sessionId = cleanSessionId,
                expectedVersion = any(),
                expectedState = any(),
                expectedAdmissionKey = any(),
                expectedGeneration = any(),
                expectedRevision = any(),
                expectedFgTimerState = "RUNNING",
                expectedFgAccumulatedElapsedMs = any(),
                expectedFgSegmentStartElapsedMs = any(),
                expectedFgSegmentBootCount = any(),
                newState = any(),
                snoozeCount = any(),
                refireEpochMs = any(),
                challengeUnlocked = any(),
                updatedAtEpochMs = any(),
                completedAtEpochMs = any(),
                terminalReason = any(),
                fgAccumulatedElapsedMs = any(),
                fgSegmentStartElapsedMs = -1L,
                fgSegmentBootCount = -1L,
                fgTimerState = "PAUSED_BG",
                wakeCheckDeadlineElapsedMs = any(),
                wakeCheckDeadlineEpochMs = any(),
                wakeCheckBootCount = any(),
                expectedWatermark = any()
            )
        } returns ForegroundCasUpdateStatus.CAS_CONFLICT

        val unresolvedOutcome = spyBridge.releaseOwnerLeaseAndPauseUnstartedForegroundOnDestroy(
            expectedLease = cleanLease,
            serviceInstanceToken = "e35-v4-spy-service",
            nowWallClockMs = tClean + 1_000L,
            elapsedRealtimeMs = baseElapsedMs + 21_000L,
            bootCount = baseBootCount
        )
        assertTrue(
            "Unresolved CAS_CONFLICT with remaining RUNNING segment must return UnresolvedRunningSegment: $unresolvedOutcome",
            unresolvedOutcome is AlarmSessionRuntimeBridge.DestroyCompensationOutcome.UnresolvedRunningSegment &&
                unresolvedOutcome.reason == "CAS_CONFLICT_RUNNING_SEGMENT_REMAINS" &&
                unresolvedOutcome.casStatus == ForegroundCasUpdateStatus.CAS_CONFLICT
        )
        // Confirm NO unconditional retry loop
        coVerify(exactly = 1) {
            spyRepo.casUpdateSessionStateIfForegroundOwner(
                sessionId = cleanSessionId,
                expectedVersion = any(),
                expectedState = any(),
                expectedAdmissionKey = any(),
                expectedGeneration = any(),
                expectedRevision = any(),
                expectedFgTimerState = "RUNNING",
                expectedFgAccumulatedElapsedMs = any(),
                expectedFgSegmentStartElapsedMs = any(),
                expectedFgSegmentBootCount = any(),
                newState = any(),
                snoozeCount = any(),
                refireEpochMs = any(),
                challengeUnlocked = any(),
                updatedAtEpochMs = any(),
                completedAtEpochMs = any(),
                terminalReason = any(),
                fgAccumulatedElapsedMs = any(),
                fgSegmentStartElapsedMs = -1L,
                fgSegmentBootCount = -1L,
                fgTimerState = "PAUSED_BG",
                wakeCheckDeadlineElapsedMs = any(),
                wakeCheckDeadlineEpochMs = any(),
                wakeCheckBootCount = any(),
                expectedWatermark = any()
            )
        }

        val remainingClean = sessionRepository.getSessionById(cleanSessionId)!!
        assertEquals(AlarmSessionState.FIRING.name, remainingClean.sessionState)
        assertEquals("RUNNING", remainingClean.fgTimerState)
        assertEquals(baseElapsedMs + 20_000L, remainingClean.fgSegmentStartElapsedMs)

        // Existing Recovery contract (real activeBridge without spy) on remaining RUNNING segment:
        // 1) Within 10-min autoEnd budget (+10s): retained as FG owner
        val withinBudget = activeBridge.electForegroundOwner(
            nowWallClockMs = tClean + 10_000L,
            elapsedRealtimeMs = baseElapsedMs + 30_000L,
            bootCount = baseBootCount
        ) as LifoForegroundElectionResult.ForegroundOwner
        assertEquals(cleanSessionId, withinBudget.session.sessionId)
        assertEquals("RUNNING", withinBudget.session.fgTimerState)

        // 2) Beyond 10-min same-boot autoEnd budget (+605s): safely terminated via SAME_BOOT_AUTO_END_ELAPSED -> AUTO_END
        val afterBudget = activeBridge.electForegroundOwner(
            nowWallClockMs = tClean + 605_000L,
            elapsedRealtimeMs = baseElapsedMs + 625_000L,
            bootCount = baseBootCount
        )
        assertTrue("Expected NoForegroundOwner after SAME_BOOT_AUTO_END_ELAPSED, got $afterBudget", afterBudget is LifoForegroundElectionResult.NoForegroundOwner)
        val terminated = sessionRepository.getSessionById(cleanSessionId)!!
        assertEquals(AlarmSessionState.COMPLETED.name, terminated.sessionState)
        assertEquals("AUTO_END", terminated.terminalReason)
    }

    // E35 V5: Tokenless existing election caller and Service-bound election caller compatibility & lease upgrade/reuse
    @Test
    fun V5_existingTokenlessCallerAndServiceCallerCompatibility() = runBlocking {
        val t0 = baseWallMs
        val alarm = saveTestAlarm(97_110L, nextTriggerTime = t0, repeating = false)
        val fireId = AlarmFireDismissContract.fireId(alarm.id, t0)
        val admit = activeBridge.onStart(
            com.sysadmindoc.alarmclock.domain.session.BridgeStartRequest(
                alarm = alarm,
                settings = buildPreferencesMock().getCachedSettings(),
                effectiveNormalAutoSilenceMinutes = 10,
                fireId = fireId,
                canonicalBaseTriggerMs = t0,
                scheduledTargetEpochMs = t0,
                nowWallClockMs = t0,
                elapsedRealtimeMs = baseElapsedMs,
                bootCount = baseBootCount,
                incomingExpectedGeneration = 1
            )
        ) as SessionBridgeOutcome.CanonicalResult
        val sessionId = (admit.outcome as SessionTransitionOutcome.Success).session.sessionId

        // 1) Tokenless existing caller elects -> lease1 (epoch=1, serviceInstanceToken=null)
        val tokenless1 = activeBridge.electForegroundOwner(
            nowWallClockMs = t0,
            elapsedRealtimeMs = baseElapsedMs,
            bootCount = baseBootCount
        ) as LifoForegroundElectionResult.ForegroundOwner
        val lease1 = tokenless1.ownerLease
        assertEquals(sessionId, tokenless1.session.sessionId)
        assertEquals(1L, lease1.ownerEpoch)

        // 2) Service caller with token1 elects same session -> upgrades token atomically, reuses lease1 (epoch stays 1)
        val svc1 = activeBridge.electForegroundOwnerForService(
            nowWallClockMs = t0 + 1_000L,
            elapsedRealtimeMs = baseElapsedMs + 1_000L,
            bootCount = baseBootCount,
            serviceInstanceToken = "e35-v5-service-1",
            isServiceAlive = { true }
        ) as LifoForegroundElectionResult.ForegroundOwner
        assertEquals(lease1, svc1.ownerLease)

        // 3) Tokenless caller re-elects -> reuses lease1 WITHOUT erasing token1 binding
        val tokenless2 = activeBridge.electForegroundOwner(
            nowWallClockMs = t0 + 2_000L,
            elapsedRealtimeMs = baseElapsedMs + 2_000L,
            bootCount = baseBootCount
        ) as LifoForegroundElectionResult.ForegroundOwner
        assertEquals(lease1, tokenless2.ownerLease)

        // 4) Distinct Service caller token2 elects same session -> sees token1 != token2, bumps ownerEpoch to 2
        val svc2 = activeBridge.electForegroundOwnerForService(
            nowWallClockMs = t0 + 3_000L,
            elapsedRealtimeMs = baseElapsedMs + 3_000L,
            bootCount = baseBootCount,
            serviceInstanceToken = "e35-v5-service-2",
            isServiceAlive = { true }
        ) as LifoForegroundElectionResult.ForegroundOwner
        val lease2 = svc2.ownerLease
        assertEquals(sessionId, svc2.session.sessionId)
        assertTrue("Distinct Service caller must bump ownerEpoch", lease2.ownerEpoch > lease1.ownerEpoch)

        // 5) Old token1 release rejected; token2 release succeeds; subsequent tokenless caller recovers cleanly
        assertFalse(activeBridge.releaseOwnerLeaseOnServiceDestroy(lease1, "e35-v5-service-1"))
        assertEquals(lease2, activeBridge.currentOwnerLeaseOrNull())
        assertTrue(activeBridge.releaseOwnerLeaseOnServiceDestroy(lease2, "e35-v5-service-2"))
        assertNull(activeBridge.currentOwnerLeaseOrNull())

        val tokenlessRecovered = activeBridge.electForegroundOwner(
            nowWallClockMs = t0 + 4_000L,
            elapsedRealtimeMs = baseElapsedMs + 4_000L,
            bootCount = baseBootCount
        ) as LifoForegroundElectionResult.ForegroundOwner
        assertEquals(sessionId, tokenlessRecovered.session.sessionId)
        assertTrue(tokenlessRecovered.ownerLease.ownerEpoch > lease2.ownerEpoch)
    }

    // E36 C1 (V6): CAS_CONFLICT readback distinguishes FG read exception -> UnresolvedRunningSegment + DESTROY_COMP_UNRESOLVED_* incident,
    // watermark read exception -> UnresolvedRunningSegment, target gone -> CAS_CONFLICT_TARGET_GONE, newer owner -> CAS_CONFLICT_NEWER_OWNER
    @Test
    fun V6_c1CasReadbackClassifiesExceptionsAndEmitsIncident() = runBlocking {
        // Part A: Real AlarmService destroy fence + CAS_CONFLICT + FG readback exception -> UnresolvedRunningSegment + DESTROY_COMP_UNRESOLVED_* incident
        val tA = baseWallMs
        val tB = tA + 1_000L
        val tTimeout = tA + 65_000L
        val alarmA = saveTestAlarm(97_111L, nextTriggerTime = tA, repeating = false)
        val alarmB = saveTestAlarm(97_112L, nextTriggerTime = tB, repeating = false)
        val fireIdA = AlarmFireDismissContract.fireId(alarmA.id, tA)
        val fireIdB = AlarmFireDismissContract.fireId(alarmB.id, tB)

        val injectCasConflictAndFgReadFailure = AtomicBoolean(false)
        val casConflictAttempts = java.util.concurrent.atomic.AtomicInteger(0)
        val spyRepo = spyk(sessionRepository)
        coEvery {
            spyRepo.casUpdateSessionStateIfForegroundOwner(
                sessionId = any(),
                expectedVersion = any(),
                expectedState = any(),
                expectedAdmissionKey = any(),
                expectedGeneration = any(),
                expectedRevision = any(),
                expectedFgTimerState = any(),
                expectedFgAccumulatedElapsedMs = any(),
                expectedFgSegmentStartElapsedMs = any(),
                expectedFgSegmentBootCount = any(),
                newState = any(),
                snoozeCount = any(),
                refireEpochMs = any(),
                challengeUnlocked = any(),
                updatedAtEpochMs = any(),
                completedAtEpochMs = any(),
                terminalReason = any(),
                fgAccumulatedElapsedMs = any(),
                fgSegmentStartElapsedMs = any(),
                fgSegmentBootCount = any(),
                fgTimerState = any(),
                wakeCheckDeadlineElapsedMs = any(),
                wakeCheckDeadlineEpochMs = any(),
                wakeCheckBootCount = any(),
                expectedWatermark = any()
            )
        } coAnswers {
            if (injectCasConflictAndFgReadFailure.get()) {
                casConflictAttempts.incrementAndGet()
                ForegroundCasUpdateStatus.CAS_CONFLICT
            } else {
                sessionRepository.casUpdateSessionStateIfForegroundOwner(
                    sessionId = invocation.args[0] as String,
                    expectedVersion = invocation.args[1] as Long,
                    expectedState = invocation.args[2] as String,
                    expectedAdmissionKey = invocation.args[3] as String,
                    expectedGeneration = invocation.args[4] as Int,
                    expectedRevision = invocation.args[5] as Int,
                    expectedFgTimerState = invocation.args[6] as String,
                    expectedFgAccumulatedElapsedMs = invocation.args[7] as Long,
                    expectedFgSegmentStartElapsedMs = invocation.args[8] as Long,
                    expectedFgSegmentBootCount = invocation.args[9] as Long,
                    newState = invocation.args[10] as String,
                    snoozeCount = invocation.args[11] as Int,
                    refireEpochMs = invocation.args[12] as Long,
                    challengeUnlocked = invocation.args[13] as Boolean,
                    updatedAtEpochMs = invocation.args[14] as Long,
                    completedAtEpochMs = invocation.args[15] as Long?,
                    terminalReason = invocation.args[16] as String?,
                    fgAccumulatedElapsedMs = invocation.args[17] as Long,
                    fgSegmentStartElapsedMs = invocation.args[18] as Long,
                    fgSegmentBootCount = invocation.args[19] as Long,
                    fgTimerState = invocation.args[20] as String,
                    wakeCheckDeadlineElapsedMs = invocation.args[21] as Long,
                    wakeCheckDeadlineEpochMs = invocation.args[22] as Long,
                    wakeCheckBootCount = invocation.args[23] as Long,
                    expectedWatermark = invocation.args[24] as Long?
                )
            }
        }
        coEvery { spyRepo.getNonCompletedSessionsDesc() } coAnswers {
            if (injectCasConflictAndFgReadFailure.get()) {
                throw SQLiteException("FG_READBACK_IO_ERROR")
            } else {
                sessionRepository.getNonCompletedSessionsDesc()
            }
        }
        val spyBridge = AlarmSessionRuntimeBridge(
            authority = activeAuthority,
            repository = spyRepo,
            transitionEngine = AlarmSessionTransitionEngine(spyRepo),
            inactiveAdapter = AlarmSessionInactiveAdapter,
            issuedOccurrenceDao = issuedOccurrenceDao,
            durableOperationIntentDao = durableIntentDao,
            alarmDao = db.alarmDao(),
            scheduleAuthorityDao = db.scheduleAuthorityDao()
        )

        var currentClock = Triple(tA, baseElapsedMs, baseBootCount)
        val prefs1Min = buildPreferencesMock(autoSilenceMinutes = 1)
        val (controller1, service1) = buildService(
            bridgeProvider = { spyBridge },
            clockProvider = { currentClock },
            prefsOverride = prefs1Min
        )
        var destroyed1 = false
        var aSessionId = ""
        try {
            val lStartA = CompletableDeferred<Unit>()
            service1.testStartAlarmCompletionLatch = lStartA
            service1.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarmA.id, tA, fireIdA, expectedGeneration = 1),
                0,
                1
            )
            awaitLatch(lStartA)
            aSessionId = sessionRepository.getActiveSessionsForAlarm(alarmA.id).single().sessionId

            currentClock = Triple(tB, baseElapsedMs + 1_000L, baseBootCount)
            service1.testBeforeAudioStartHook = {
                if (AlarmService.activeAlarm.get()?.alarmId == alarmB.id) {
                    currentClock = Triple(tTimeout, baseElapsedMs + 65_000L, baseBootCount)
                }
            }
            val lStartB = CompletableDeferred<Unit>()
            service1.testStartAlarmCompletionLatch = lStartB
            service1.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarmB.id, tB, fireIdB, expectedGeneration = 1),
                0,
                2
            )
            awaitLatch(lStartB)

            val reachedDestroyBoundary = CompletableDeferred<Unit>()
            val releaseDestroyBoundary = CompletableDeferred<Unit>()
            spyBridge.testAfterReconcileBeforeLeaseHook = {
                reachedDestroyBoundary.complete(Unit)
                releaseDestroyBoundary.await()
            }
            spyBridge.testBeforeCompensationCasHook = {
                injectCasConflictAndFgReadFailure.set(true)
            }

            awaitLatch(reachedDestroyBoundary)

            controller1.destroy()
            destroyed1 = true
            releaseDestroyBoundary.complete(Unit)

            withTimeout(5_000L) {
                while (
                    incidentRepository.getRecent(20).none {
                        it.alarmId == alarmA.id &&
                            it.reasonCode == "DESTROY_COMP_UNRESOLVED_CAS_CONFLICT_FG_READ_SQLITEEXCEPTION"
                    }
                ) {
                    ShadowLooper.idleMainLooper()
                    delay(10L)
                }
            }

            val unresolvedIncident = incidentRepository.getRecent(20).first {
                it.alarmId == alarmA.id &&
                    it.reasonCode == "DESTROY_COMP_UNRESOLVED_CAS_CONFLICT_FG_READ_SQLITEEXCEPTION"
            }
            assertEquals(AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE, unresolvedIncident.type)
            assertEquals(AlarmIncidentEvent.STATUS_FAILED, unresolvedIncident.status)

            // Confirm NO unconditional retry loop
            assertEquals("Compensation CAS must be attempted exactly once", 1, casConflictAttempts.get())
            coVerify(exactly = 1) {
                spyRepo.casUpdateSessionStateIfForegroundOwner(
                    sessionId = aSessionId,
                    expectedVersion = any(),
                    expectedState = any(),
                    expectedAdmissionKey = any(),
                    expectedGeneration = any(),
                    expectedRevision = any(),
                    expectedFgTimerState = "RUNNING",
                    expectedFgAccumulatedElapsedMs = any(),
                    expectedFgSegmentStartElapsedMs = any(),
                    expectedFgSegmentBootCount = any(),
                    newState = any(),
                    snoozeCount = any(),
                    refireEpochMs = any(),
                    challengeUnlocked = any(),
                    updatedAtEpochMs = tTimeout,
                    completedAtEpochMs = any(),
                    terminalReason = any(),
                    fgAccumulatedElapsedMs = any(),
                    fgSegmentStartElapsedMs = -1L,
                    fgSegmentBootCount = -1L,
                    fgTimerState = any(),
                    wakeCheckDeadlineElapsedMs = any(),
                    wakeCheckDeadlineEpochMs = any(),
                    wakeCheckBootCount = any(),
                    expectedWatermark = any()
                )
            }

            val aPreserved = sessionRepository.getSessionById(aSessionId)!!
            assertEquals(AlarmSessionState.FIRING.name, aPreserved.sessionState)
            assertEquals("RUNNING", aPreserved.fgTimerState)
        } finally {
            injectCasConflictAndFgReadFailure.set(false)
            service1.testBeforeAudioStartHook = null
            spyBridge.testAfterReconcileBeforeLeaseHook = null
            spyBridge.testBeforeCompensationCasHook = null
            if (!destroyed1) controller1.destroy()
        }

        // Part B: Direct Bridge verification reusing spyk(sessionRepository) for:
        // (1) watermark read exception, (2) clean read target gone, (3) clean read newer owner
        suspend fun setupSpySession(alarmId: Long, wallMs: Long, elapsedMs: Long): Triple<AlarmSessionRepository, AlarmSessionRuntimeBridge, com.sysadmindoc.alarmclock.domain.session.ForegroundOwnerLease> {
            clearAllCanonicalTables()
            val alarm = saveTestAlarm(alarmId, nextTriggerTime = wallMs, repeating = false)
            val fireId = AlarmFireDismissContract.fireId(alarm.id, wallMs)
            val localSpyRepo = spyk(sessionRepository)
            val localSpyBridge = AlarmSessionRuntimeBridge(
                authority = activeAuthority,
                repository = localSpyRepo,
                transitionEngine = AlarmSessionTransitionEngine(localSpyRepo),
                inactiveAdapter = AlarmSessionInactiveAdapter,
                issuedOccurrenceDao = issuedOccurrenceDao,
                durableOperationIntentDao = durableIntentDao,
                alarmDao = db.alarmDao(),
                scheduleAuthorityDao = db.scheduleAuthorityDao()
            )
            localSpyBridge.onStart(
                com.sysadmindoc.alarmclock.domain.session.BridgeStartRequest(
                    alarm = alarm,
                    settings = buildPreferencesMock().getCachedSettings(),
                    effectiveNormalAutoSilenceMinutes = 10,
                    fireId = fireId,
                    canonicalBaseTriggerMs = wallMs,
                    scheduledTargetEpochMs = wallMs,
                    nowWallClockMs = wallMs,
                    elapsedRealtimeMs = elapsedMs,
                    bootCount = baseBootCount,
                    incomingExpectedGeneration = 1
                )
            )
            val lease = (
                localSpyBridge.electForegroundOwnerForService(
                    nowWallClockMs = wallMs,
                    elapsedRealtimeMs = elapsedMs,
                    bootCount = baseBootCount,
                    serviceInstanceToken = "e36-c1-spy-$alarmId",
                    isServiceAlive = { true }
                ) as LifoForegroundElectionResult.ForegroundOwner
            ).ownerLease
            return Triple(localSpyRepo, localSpyBridge, lease)
        }

        // (1) Watermark read exception after CAS_CONFLICT -> UnresolvedRunningSegment
        run {
            val t1 = baseWallMs + 100_000L
            val e1 = baseElapsedMs + 100_000L
            val (localRepo, localBridge, lease1) = setupSpySession(97_113L, t1, e1)
            val injectWmFailure = AtomicBoolean(false)
            coEvery {
                localRepo.casUpdateSessionStateIfForegroundOwner(
                    sessionId = lease1.sessionId,
                    expectedVersion = any(),
                    expectedState = any(),
                    expectedAdmissionKey = any(),
                    expectedGeneration = any(),
                    expectedRevision = any(),
                    expectedFgTimerState = "RUNNING",
                    expectedFgAccumulatedElapsedMs = any(),
                    expectedFgSegmentStartElapsedMs = any(),
                    expectedFgSegmentBootCount = any(),
                    newState = any(),
                    snoozeCount = any(),
                    refireEpochMs = any(),
                    challengeUnlocked = any(),
                    updatedAtEpochMs = any(),
                    completedAtEpochMs = any(),
                    terminalReason = any(),
                    fgAccumulatedElapsedMs = any(),
                    fgSegmentStartElapsedMs = -1L,
                    fgSegmentBootCount = -1L,
                    fgTimerState = "PAUSED_BG",
                    wakeCheckDeadlineElapsedMs = any(),
                    wakeCheckDeadlineEpochMs = any(),
                    wakeCheckBootCount = any(),
                    expectedWatermark = any()
                )
            } returns ForegroundCasUpdateStatus.CAS_CONFLICT
            coEvery { localRepo.getObservedSequenceWatermark() } coAnswers {
                if (injectWmFailure.get()) throw SQLiteException("WM_READBACK_IO_ERROR") else sessionRepository.getObservedSequenceWatermark()
            }
            localBridge.testBeforeCompensationCasHook = {
                injectWmFailure.set(true)
            }
            val wmFailOutcome = localBridge.releaseOwnerLeaseAndPauseUnstartedForegroundOnDestroy(
                expectedLease = lease1,
                serviceInstanceToken = "e36-c1-spy-97113",
                nowWallClockMs = t1 + 1_000L,
                elapsedRealtimeMs = e1 + 1_000L,
                bootCount = baseBootCount
            )
            assertTrue(
                "Expected UnresolvedRunningSegment(CAS_CONFLICT_WM_READ_SQLiteException), got $wmFailOutcome",
                wmFailOutcome is AlarmSessionRuntimeBridge.DestroyCompensationOutcome.UnresolvedRunningSegment &&
                    wmFailOutcome.reason == "CAS_CONFLICT_WM_READ_SQLiteException" &&
                    wmFailOutcome.casStatus == ForegroundCasUpdateStatus.CAS_CONFLICT
            )
        }

        // (2) Clean read + target session gone after CAS_CONFLICT -> SkippedNewerOwnerOrWatermark(CAS_CONFLICT_TARGET_GONE)
        run {
            val t2 = baseWallMs + 200_000L
            val e2 = baseElapsedMs + 200_000L
            val (localRepo, localBridge, lease2) = setupSpySession(97_114L, t2, e2)
            val injectGone = AtomicBoolean(false)
            coEvery {
                localRepo.casUpdateSessionStateIfForegroundOwner(
                    sessionId = lease2.sessionId,
                    expectedVersion = any(),
                    expectedState = any(),
                    expectedAdmissionKey = any(),
                    expectedGeneration = any(),
                    expectedRevision = any(),
                    expectedFgTimerState = "RUNNING",
                    expectedFgAccumulatedElapsedMs = any(),
                    expectedFgSegmentStartElapsedMs = any(),
                    expectedFgSegmentBootCount = any(),
                    newState = any(),
                    snoozeCount = any(),
                    refireEpochMs = any(),
                    challengeUnlocked = any(),
                    updatedAtEpochMs = any(),
                    completedAtEpochMs = any(),
                    terminalReason = any(),
                    fgAccumulatedElapsedMs = any(),
                    fgSegmentStartElapsedMs = -1L,
                    fgSegmentBootCount = -1L,
                    fgTimerState = "PAUSED_BG",
                    wakeCheckDeadlineElapsedMs = any(),
                    wakeCheckDeadlineEpochMs = any(),
                    wakeCheckBootCount = any(),
                    expectedWatermark = any()
                )
            } returns ForegroundCasUpdateStatus.CAS_CONFLICT
            coEvery { localRepo.getNonCompletedSessionsDesc() } coAnswers {
                if (injectGone.get()) emptyList() else sessionRepository.getNonCompletedSessionsDesc()
            }
            localBridge.testBeforeCompensationCasHook = {
                injectGone.set(true)
            }
            val goneOutcome = localBridge.releaseOwnerLeaseAndPauseUnstartedForegroundOnDestroy(
                expectedLease = lease2,
                serviceInstanceToken = "e36-c1-spy-97114",
                nowWallClockMs = t2 + 1_000L,
                elapsedRealtimeMs = e2 + 1_000L,
                bootCount = baseBootCount
            )
            assertTrue(
                "Expected SkippedNewerOwnerOrWatermark(CAS_CONFLICT_TARGET_GONE), got $goneOutcome",
                goneOutcome is AlarmSessionRuntimeBridge.DestroyCompensationOutcome.SkippedNewerOwnerOrWatermark &&
                    goneOutcome.reason == "CAS_CONFLICT_TARGET_GONE" &&
                    goneOutcome.casStatus == ForegroundCasUpdateStatus.CAS_CONFLICT
            )
        }

        // (3) Clean read + newer owner confirmed after CAS_CONFLICT -> SkippedNewerOwnerOrWatermark(CAS_CONFLICT_NEWER_OWNER)
        run {
            val t3 = baseWallMs + 300_000L
            val e3 = baseElapsedMs + 300_000L
            val (localRepo, localBridge, lease3) = setupSpySession(97_115L, t3, e3)
            val originalEntity = sessionRepository.getSessionById(lease3.sessionId)!!
            val newerEntity = originalEntity.copy(
                sessionId = "newer-owner-session-97116",
                admissionKey = "admission-97116",
                alarmId = 97_116L,
                fireId = AlarmFireDismissContract.fireId(97_116L, t3 + 500L),
                creationSequence = originalEntity.creationSequence + 1L
            )
            val injectNewerOwner = AtomicBoolean(false)
            coEvery {
                localRepo.casUpdateSessionStateIfForegroundOwner(
                    sessionId = lease3.sessionId,
                    expectedVersion = any(),
                    expectedState = any(),
                    expectedAdmissionKey = any(),
                    expectedGeneration = any(),
                    expectedRevision = any(),
                    expectedFgTimerState = "RUNNING",
                    expectedFgAccumulatedElapsedMs = any(),
                    expectedFgSegmentStartElapsedMs = any(),
                    expectedFgSegmentBootCount = any(),
                    newState = any(),
                    snoozeCount = any(),
                    refireEpochMs = any(),
                    challengeUnlocked = any(),
                    updatedAtEpochMs = any(),
                    completedAtEpochMs = any(),
                    terminalReason = any(),
                    fgAccumulatedElapsedMs = any(),
                    fgSegmentStartElapsedMs = -1L,
                    fgSegmentBootCount = -1L,
                    fgTimerState = "PAUSED_BG",
                    wakeCheckDeadlineElapsedMs = any(),
                    wakeCheckDeadlineEpochMs = any(),
                    wakeCheckBootCount = any(),
                    expectedWatermark = any()
                )
            } returns ForegroundCasUpdateStatus.CAS_CONFLICT
            coEvery { localRepo.getNonCompletedSessionsDesc() } coAnswers {
                if (injectNewerOwner.get()) listOf(newerEntity) else sessionRepository.getNonCompletedSessionsDesc()
            }
            localBridge.testBeforeCompensationCasHook = {
                injectNewerOwner.set(true)
            }
            val newerOutcome = localBridge.releaseOwnerLeaseAndPauseUnstartedForegroundOnDestroy(
                expectedLease = lease3,
                serviceInstanceToken = "e36-c1-spy-97115",
                nowWallClockMs = t3 + 1_000L,
                elapsedRealtimeMs = e3 + 1_000L,
                bootCount = baseBootCount
            )
            assertTrue(
                "Expected SkippedNewerOwnerOrWatermark(CAS_CONFLICT_NEWER_OWNER), got $newerOutcome",
                newerOutcome is AlarmSessionRuntimeBridge.DestroyCompensationOutcome.SkippedNewerOwnerOrWatermark &&
                    newerOutcome.reason == "CAS_CONFLICT_NEWER_OWNER" &&
                    newerOutcome.casStatus == ForegroundCasUpdateStatus.CAS_CONFLICT
            )
        }
    }

    // E36 C1 (V7): CancellationException in CAS update or CAS_CONFLICT readback MUST propagate, never swallowed
    @Test
    fun V7_c1CompensationDoesNotSwallowCancellationException() = runBlocking {
        suspend fun runCancellationCase(
            alarmId: Long,
            stubAfterCas: (AlarmSessionRepository, String) -> Unit
        ) {
            clearAllCanonicalTables()
            val wallMs = baseWallMs + alarmId
            val elapsedMs = baseElapsedMs + 10_000L
            val alarm = saveTestAlarm(alarmId, nextTriggerTime = wallMs, repeating = false)
            val fireId = AlarmFireDismissContract.fireId(alarm.id, wallMs)
            val spyRepo = spyk(sessionRepository)
            val spyBridge = AlarmSessionRuntimeBridge(
                authority = activeAuthority,
                repository = spyRepo,
                transitionEngine = AlarmSessionTransitionEngine(spyRepo),
                inactiveAdapter = AlarmSessionInactiveAdapter,
                issuedOccurrenceDao = issuedOccurrenceDao,
                durableOperationIntentDao = durableIntentDao,
                alarmDao = db.alarmDao(),
                scheduleAuthorityDao = db.scheduleAuthorityDao()
            )
            spyBridge.onStart(
                com.sysadmindoc.alarmclock.domain.session.BridgeStartRequest(
                    alarm = alarm,
                    settings = buildPreferencesMock().getCachedSettings(),
                    effectiveNormalAutoSilenceMinutes = 10,
                    fireId = fireId,
                    canonicalBaseTriggerMs = wallMs,
                    scheduledTargetEpochMs = wallMs,
                    nowWallClockMs = wallMs,
                    elapsedRealtimeMs = elapsedMs,
                    bootCount = baseBootCount,
                    incomingExpectedGeneration = 1
                )
            )
            val lease = (
                spyBridge.electForegroundOwnerForService(
                    nowWallClockMs = wallMs,
                    elapsedRealtimeMs = elapsedMs,
                    bootCount = baseBootCount,
                    serviceInstanceToken = "e36-v7-$alarmId",
                    isServiceAlive = { true }
                ) as LifoForegroundElectionResult.ForegroundOwner
            ).ownerLease

            spyBridge.testBeforeCompensationCasHook = {
                stubAfterCas(spyRepo, lease.sessionId)
            }

            var caughtCe: CancellationException? = null
            try {
                spyBridge.releaseOwnerLeaseAndPauseUnstartedForegroundOnDestroy(
                    expectedLease = lease,
                    serviceInstanceToken = "e36-v7-$alarmId",
                    nowWallClockMs = wallMs + 1_000L,
                    elapsedRealtimeMs = elapsedMs + 1_000L,
                    bootCount = baseBootCount
                )
            } catch (ce: CancellationException) {
                caughtCe = ce
            }
            assertNotNull("CancellationException MUST propagate for alarmId=$alarmId", caughtCe)
        }

        // Case 1: CAS update throws CancellationException
        runCancellationCase(97_117L) { repo, sid ->
            coEvery {
                repo.casUpdateSessionStateIfForegroundOwner(
                    sessionId = sid,
                    expectedVersion = any(),
                    expectedState = any(),
                    expectedAdmissionKey = any(),
                    expectedGeneration = any(),
                    expectedRevision = any(),
                    expectedFgTimerState = "RUNNING",
                    expectedFgAccumulatedElapsedMs = any(),
                    expectedFgSegmentStartElapsedMs = any(),
                    expectedFgSegmentBootCount = any(),
                    newState = any(),
                    snoozeCount = any(),
                    refireEpochMs = any(),
                    challengeUnlocked = any(),
                    updatedAtEpochMs = any(),
                    completedAtEpochMs = any(),
                    terminalReason = any(),
                    fgAccumulatedElapsedMs = any(),
                    fgSegmentStartElapsedMs = -1L,
                    fgSegmentBootCount = -1L,
                    fgTimerState = "PAUSED_BG",
                    wakeCheckDeadlineElapsedMs = any(),
                    wakeCheckDeadlineEpochMs = any(),
                    wakeCheckBootCount = any(),
                    expectedWatermark = any()
                )
            } throws CancellationException("CAS_CANCELLED")
        }

        // Case 2: CAS_CONFLICT + watermark readback throws CancellationException
        runCancellationCase(97_118L) { repo, sid ->
            coEvery {
                repo.casUpdateSessionStateIfForegroundOwner(
                    sessionId = sid,
                    expectedVersion = any(),
                    expectedState = any(),
                    expectedAdmissionKey = any(),
                    expectedGeneration = any(),
                    expectedRevision = any(),
                    expectedFgTimerState = "RUNNING",
                    expectedFgAccumulatedElapsedMs = any(),
                    expectedFgSegmentStartElapsedMs = any(),
                    expectedFgSegmentBootCount = any(),
                    newState = any(),
                    snoozeCount = any(),
                    refireEpochMs = any(),
                    challengeUnlocked = any(),
                    updatedAtEpochMs = any(),
                    completedAtEpochMs = any(),
                    terminalReason = any(),
                    fgAccumulatedElapsedMs = any(),
                    fgSegmentStartElapsedMs = -1L,
                    fgSegmentBootCount = -1L,
                    fgTimerState = "PAUSED_BG",
                    wakeCheckDeadlineElapsedMs = any(),
                    wakeCheckDeadlineEpochMs = any(),
                    wakeCheckBootCount = any(),
                    expectedWatermark = any()
                )
            } returns ForegroundCasUpdateStatus.CAS_CONFLICT
            coEvery { repo.getObservedSequenceWatermark() } throws CancellationException("WM_CANCELLED")
        }

        // Case 3: CAS_CONFLICT + FG readback throws CancellationException
        runCancellationCase(97_119L) { repo, sid ->
            coEvery {
                repo.casUpdateSessionStateIfForegroundOwner(
                    sessionId = sid,
                    expectedVersion = any(),
                    expectedState = any(),
                    expectedAdmissionKey = any(),
                    expectedGeneration = any(),
                    expectedRevision = any(),
                    expectedFgTimerState = "RUNNING",
                    expectedFgAccumulatedElapsedMs = any(),
                    expectedFgSegmentStartElapsedMs = any(),
                    expectedFgSegmentBootCount = any(),
                    newState = any(),
                    snoozeCount = any(),
                    refireEpochMs = any(),
                    challengeUnlocked = any(),
                    updatedAtEpochMs = any(),
                    completedAtEpochMs = any(),
                    terminalReason = any(),
                    fgAccumulatedElapsedMs = any(),
                    fgSegmentStartElapsedMs = -1L,
                    fgSegmentBootCount = -1L,
                    fgTimerState = "PAUSED_BG",
                    wakeCheckDeadlineElapsedMs = any(),
                    wakeCheckDeadlineEpochMs = any(),
                    wakeCheckBootCount = any(),
                    expectedWatermark = any()
                )
            } returns ForegroundCasUpdateStatus.CAS_CONFLICT
            coEvery { repo.getNonCompletedSessionsDesc() } throws CancellationException("FG_CANCELLED")
        }
    }

    // E36 Playback Token Protection: Non-silent real AlarmService preemption mints real PlaybackAttemptTokens via activeAttemptToken(),
    // verifies stale callback guard via AlarmPlayerCallbackSeam + playbackAuthority, preserves B's token/player, and verifies stopAlarmPlayback(genA) does not stop B
    @Test
    fun P01_nonSilentPreemptionProtectsPlaybackTokensAndOutput() = runBlocking {
        ShadowMediaPlayer.resetStaticState()
        val mediaInfo = ShadowMediaPlayer.MediaInfo(60_000, 0)
        listOf(
            RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM),
            RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
        ).filterNotNull().forEach { uri ->
            ShadowMediaPlayer.addMediaInfo(
                DataSource.toDataSource(context.applicationContext, uri),
                mediaInfo
            )
        }

        val tA = baseWallMs
        val tB = tA + 2_000L
        createdAlarmIds.add(97_130L)
        createdAlarmIds.add(97_131L)
        val alarmA = Alarm(
            id = 97_130L,
            hour = 7,
            minute = 0,
            label = "NonSilent A",
            repeatDays = emptySet(),
            scheduleKind = Alarm.SCHEDULE_KIND_ONE_TIME,
            kind = Alarm.KIND_NORMAL,
            isEnabled = true,
            ringtoneUri = "",
            vibrationEnabled = false,
            generation = 1,
            revision = 1,
            snoozeDurationMinutes = 5,
            maxSnoozeCount = 3,
            wakeConfirmEnabled = false,
            nextTriggerTime = tA
        )
        val alarmB = alarmA.copy(
            id = 97_131L,
            label = "NonSilent B",
            nextTriggerTime = tB
        )
        db.scheduleAuthorityDao().insertMeta(
            ScheduleAuthorityMeta(id = 1, restoreEpoch = 7L, bootstrapState = "INITIALIZED")
        )
        alarmRepository.save(alarmA)
        alarmRepository.save(alarmB)

        val fireIdA = AlarmFireDismissContract.fireId(alarmA.id, tA)
        val fireIdB = AlarmFireDismissContract.fireId(alarmB.id, tB)
        var currentClock = Triple(tA, baseElapsedMs, baseBootCount)
        val (controller, service) = buildService(clockProvider = { currentClock })
        try {
            val authorityField = AlarmService::class.java.getDeclaredField("playbackAuthority").apply { isAccessible = true }
            val authority = authorityField.get(service) as AlarmPlaybackAttemptAuthority
            val alarmPlaybackField = AlarmService::class.java.getDeclaredField("alarmPlayback").apply { isAccessible = true }

            // 1. Start non-silent A -> real Playback Attempt Token A minted
            val lStartA = CompletableDeferred<Unit>()
            service.testStartAlarmCompletionLatch = lStartA
            service.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarmA.id, tA, fireIdA, expectedGeneration = 1),
                0,
                1
            )
            awaitLatch(lStartA)

            val tokenA = authority.activeAttemptToken()
            assertNotNull("Non-silent A must mint real PlaybackAttemptToken", tokenA)
            assertEquals(alarmA.id, tokenA!!.generation.alarmId)
            val playerA = alarmPlaybackField.get(service) as? AlarmPlaybackPlayer
            assertNotNull("Non-silent A must create real AlarmPlaybackPlayer", playerA)

            // 2. Owner handoff to non-silent B -> new Playback Attempt Token B minted
            currentClock = Triple(tB, baseElapsedMs + 2_000L, baseBootCount)
            val lStartB = CompletableDeferred<Unit>()
            service.testStartAlarmCompletionLatch = lStartB
            service.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarmB.id, tB, fireIdB, expectedGeneration = 1),
                0,
                2
            )
            awaitLatch(lStartB)

            val tokenB = authority.activeAttemptToken()
            assertNotNull("Non-silent B must mint real PlaybackAttemptToken", tokenB)
            assertNotEquals("B must receive distinct PlaybackAttemptToken", tokenA, tokenB)
            assertEquals(alarmB.id, tokenB!!.generation.alarmId)
            assertTrue("B attemptSequence must advance past A", tokenB.attemptSequence > tokenA.attemptSequence)

            val playerB = alarmPlaybackField.get(service) as? AlarmPlaybackPlayer
            assertNotNull("Non-silent B must create real AlarmPlaybackPlayer", playerB)
            assertTrue("Old playerA must be released on preemption", playerA!!.isReleased())
            assertFalse("New playerB must remain active", playerB!!.isReleased())

            // 3. Old A stale callback hits real guard boundaries (AlarmPlaybackAttemptAuthority & AlarmPlayerCallbackSeam)
            assertFalse(
                "authority.shouldProcessCallback must reject stale tokenA",
                authority.shouldProcessCallback(service.currentGeneration(), tokenA, playerB, playerA)
            )
            assertNull(
                "authority.tryClaimFallbackHandoff must reject stale tokenA",
                authority.tryClaimFallbackHandoff(service.currentGeneration(), tokenA)
            )
            val staleHolderA = PlayerCallbackStateHolder(tokenA, playerA)
            var staleFallbackTriggered = false
            var clearedB = false
            val stalePreparedAccepted = AlarmPlayerCallbackSeam.handleOnPrepared(
                authority = authority,
                currentGenSupplier = { service.currentGeneration() },
                holder = staleHolderA,
                mediaPlayerStartAction = {},
                currentPlaybackSupplier = { alarmPlaybackField.get(service) as? AlarmPlaybackPlayer },
                publishPlaybackConsumer = {},
                clearPlaybackConsumer = { clearedB = true },
                triggerFallbackAction = { staleFallbackTriggered = true }
            )
            assertFalse("Stale onPrepared for A must be rejected", stalePreparedAccepted)
            AlarmPlayerCallbackSeam.handleOnError(
                authority = authority,
                currentGenSupplier = { service.currentGeneration() },
                holder = staleHolderA,
                currentPlaybackSupplier = { alarmPlaybackField.get(service) as? AlarmPlaybackPlayer },
                clearPlaybackConsumer = { clearedB = true },
                triggerFallbackAction = { staleFallbackTriggered = true }
            )
            assertFalse("Stale callback must NOT clear B's playback", clearedB)
            assertFalse("Stale callback must NOT trigger fallback for A", staleFallbackTriggered)

            // 4. B's token remains intact & B's legitimate callback is accepted by authority
            assertEquals(tokenB, authority.activeAttemptToken())
            assertTrue(
                "B's legitimate callback must be accepted",
                authority.shouldProcessCallback(service.currentGeneration(), tokenB, playerB, playerB)
            )
            var bSideEffectExecuted = false
            assertTrue(
                "B's executeIfActive must succeed",
                authority.executeIfActive(service.currentGeneration(), tokenB) {
                    bSideEffectExecuted = true
                }
            )
            assertTrue(bSideEffectExecuted)

            // 5. Old owner cleanup stopAlarmPlayback(genA) MUST NOT stop B's output or invalidate tokenB
            val stopPlaybackMethod = AlarmService::class.java.getDeclaredMethod(
                "stopAlarmPlayback",
                AlarmGeneration::class.java
            ).apply { isAccessible = true }
            stopPlaybackMethod.invoke(service, tokenA.generation)

            assertEquals("stopAlarmPlayback(genA) must preserve tokenB", tokenB, authority.activeAttemptToken())
            assertTrue("stopAlarmPlayback(genA) must preserve playerB", alarmPlaybackField.get(service) === playerB)
            assertFalse("playerB must remain un-released", playerB.isReleased())
            assertTrue("B testAudioStarted must remain true", service.testAudioStarted.get())
            assertEquals(alarmB.id, AlarmService.activeAlarm.get()?.alarmId)

            println(
                "ACX_E36_PLAYBACK_TOKEN: tokenA_seq=${tokenA.attemptSequence} tokenB_seq=${tokenB.attemptSequence} " +
                    "playerAClass=${playerA.javaClass.simpleName} playerBClass=${playerB.javaClass.simpleName} " +
                    "activeTokenAfterStaleAndCleanup=${authority.activeAttemptToken()?.attemptSequence}"
            )
        } finally {
            controller.destroy()
            ShadowMediaPlayer.resetStaticState()
        }
    }

    /** Rings one alarm while no sound can be opened, then stops it. Returns (tone while ringing, player after stop). */
    private fun ringWithUnopenableSounds(
        id: Long,
        volume: Int = 100,
        systemSoundIsNone: Boolean = false,
        decidedBy: String = "DEFAULT_FALLBACK_FAILED_"
    ) = runBlocking {
        ShadowMediaPlayer.resetStaticState()
        org.robolectric.shadows.ShadowToneGenerator.reset()
        val resolver = context.contentResolver
        android.provider.Settings.System.putString(resolver, "alarm_alert", null)
        android.provider.Settings.System.putString(resolver, "alarm_alert_set", if (systemSoundIsNone) "1" else null)
        listOf(RingtoneManager.TYPE_ALARM, RingtoneManager.TYPE_NOTIFICATION).mapNotNull(RingtoneManager::getDefaultUri).forEach {
            ShadowMediaPlayer.addException(
                DataSource.toDataSource(context.applicationContext, it), java.io.IOException("system sound not registered")
            )
        }
        createdAlarmIds.add(id)
        db.scheduleAuthorityDao().insertMeta(ScheduleAuthorityMeta(id = 1, restoreEpoch = 7L, bootstrapState = "INITIALIZED"))
        alarmRepository.save(
            Alarm(
                id = id, hour = 7, minute = 0, label = "No sound", scheduleKind = Alarm.SCHEDULE_KIND_ONE_TIME,
                kind = Alarm.KIND_NORMAL, isEnabled = true, vibrationEnabled = false, generation = 1, revision = 1,
                volume = volume, nextTriggerTime = baseWallMs
            )
        )
        val (controller, service) = buildService(clockProvider = { Triple(baseWallMs, baseElapsedMs, baseBootCount) })
        try {
            val started = CompletableDeferred<Unit>()
            service.testStartAlarmCompletionLatch = started
            service.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(
                    context, id, baseWallMs, AlarmFireDismissContract.fireId(id, baseWallMs), expectedGeneration = 1
                ), 0, 1
            )
            awaitLatch(started)
            // Media3 checks for load errors on a timer, so the paused clock must advance until the last
            // file-based fallback has failed (or silence was chosen). Otherwise the result depends on thread timing.
            withTimeout(10_000L) {
                while (incidentRepository.getRecent().none { it.alarmId == id && it.reasonCode.startsWith(decidedBy) }) {
                    ShadowLooper.idleMainLooper(10L, java.util.concurrent.TimeUnit.MILLISECONDS)
                    delay(10L)
                }
            }
            ShadowLooper.idleMainLooper()
            val field = AlarmService::class.java.getDeclaredField("alarmPlayback").apply { isAccessible = true }
            val player = field.get(service) as? AlarmPlaybackPlayer
            val tones = org.robolectric.shadows.ShadowToneGenerator.getPlayedTones().size
            AlarmService::class.java.getDeclaredMethod("stopAlarmPlayback", AlarmGeneration::class.java)
                .apply { isAccessible = true }.invoke(service, service.currentGeneration())
            Triple(tones, player, field.get(service))
        } finally {
            controller.destroy()
            ShadowMediaPlayer.resetStaticState()
        }
    }

    @Test
    fun kno241_unregisteredSystemSound_unlockedAlarmStillRingsAndStops() {
        val (tones, player, afterStop) = ringWithUnopenableSounds(97_140L)
        assertEquals("An alarm must not be silent because the system sound cannot be opened", 1, tones)
        assertTrue("Stop must release the tone", player!!.isReleased())
        assertNull(afterStop)
    }

    @Test
    fun kno241_systemSoundChosenAsNone_unlockedAlarmStaysSilent() {
        assertEquals(0, ringWithUnopenableSounds(97_141L, systemSoundIsNone = true).first)
    }

    @Test
    fun kno241_zeroAlarmVolume_unlockedAlarmStaysSilent() {
        assertEquals(0, ringWithUnopenableSounds(97_142L, volume = 0, decidedBy = "SILENT_OR_HAPTIC_ONLY").first)
    }

    /** ToneGenerator.release() can wait three seconds for its audio thread, so it must not run on the caller (main) thread. */
    @Test
    fun kno241_toneRelease_neverBlocksTheCallingThread() {
        val releasedOn = java.util.concurrent.LinkedBlockingQueue<Thread>()
        val player = ToneAlarmPlaybackPlayer {
            mockk<android.media.ToneGenerator> {
                every { startTone(any()) } returns true
                every { release() } answers { releasedOn.add(Thread.currentThread()) }
            }
        }
        player.setVolume(1f, 1f)
        player.setVolume(0.35f, 0.35f)
        player.stopAndRelease()
        repeat(2) {
            val thread = releasedOn.poll(5, java.util.concurrent.TimeUnit.SECONDS)
            assertNotNull("Every replaced or stopped tone must be released", thread)
            assertNotEquals(Thread.currentThread(), thread)
        }
        assertTrue(player.isReleased())
    }
}
