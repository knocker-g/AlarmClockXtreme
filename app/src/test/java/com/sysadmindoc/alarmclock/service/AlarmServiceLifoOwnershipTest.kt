package com.sysadmindoc.alarmclock.service

import android.Manifest
import android.app.AlarmManager
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.sysadmindoc.alarmclock.AlarmClockApp
import com.sysadmindoc.alarmclock.data.local.AlarmDatabase
import com.sysadmindoc.alarmclock.data.local.DurableOperationIntentDao
import com.sysadmindoc.alarmclock.data.local.IssuedOccurrenceDao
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
import com.sysadmindoc.alarmclock.domain.session.SessionRuntimeBridgeAuthority
import com.sysadmindoc.alarmclock.domain.session.SessionTransitionOutcome
import com.sysadmindoc.alarmclock.receiver.SnoozeCountdownReceiver
import dagger.hilt.android.EntryPointAccessors
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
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
            assertTrue(
                incidentRepository.getRecent(20).any {
                    it.alarmId == alarmA.id && it.reasonCode == "EFFECT_ABORTED_OWNER_CHANGED_BEFORE_EFFECT"
                }
            )
        } finally {
            setFieldIfPresent(service, "testBeforeAudioStartHook", null)
            controller.destroy()
        }
    }

    // L10 (F49): AlarmService.onDestroy releases live lease so same-process election resumes orphaned PAUSED_CHALLENGE
    @Test
    fun L10_f49_alarmServiceOnDestroyReleasesLiveLeaseSoSameProcessRecoveryResumesOrphanedChallenge() = runBlocking {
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
}
