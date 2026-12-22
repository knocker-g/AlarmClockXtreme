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
import com.sysadmindoc.alarmclock.data.local.entity.DurableOperationIntent
import com.sysadmindoc.alarmclock.data.local.entity.IssuedOccurrence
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
import com.sysadmindoc.alarmclock.domain.CanonicalSnoozeCancelOutcome
import com.sysadmindoc.alarmclock.domain.NextAlarmCalculator
import com.sysadmindoc.alarmclock.domain.OwnerWorkIdentity
import com.sysadmindoc.alarmclock.domain.ProductionSchedulingRoute
import com.sysadmindoc.alarmclock.domain.ProductionSchedulingRouteAuthority
import com.sysadmindoc.alarmclock.domain.ScheduleOutcome
import com.sysadmindoc.alarmclock.domain.SupportingWorkType
import com.sysadmindoc.alarmclock.domain.session.AlarmSessionInactiveAdapter
import com.sysadmindoc.alarmclock.domain.session.AlarmSessionRuntimeBridge
import com.sysadmindoc.alarmclock.domain.session.AlarmSessionState
import com.sysadmindoc.alarmclock.domain.session.AlarmSessionTransitionEngine
import com.sysadmindoc.alarmclock.domain.session.BridgeAction
import com.sysadmindoc.alarmclock.domain.session.BridgeStartRequest
import com.sysadmindoc.alarmclock.domain.session.BridgeTerminalRequest
import com.sysadmindoc.alarmclock.domain.session.SessionBridgeOutcome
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
import io.mockk.verify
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
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AlarmServicePreemptionCasSafetyTest {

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
    private val baseBootCount = 7L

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
        every { SnoozeCountdownReceiver.schedule(any(), any(), any(), any(), any(), any()) } returns Unit
        coEvery { SnoozeCountdownReceiver.scheduleAwait(any(), any(), any(), any(), any(), any()) } returns Unit
        every { SnoozeCountdownReceiver.cancel(any()) } returns Unit
        every { SnoozeCountdownReceiver.cancel(any(), any(), any()) } returns Unit
        coEvery { SnoozeCountdownReceiver.cancelAwait(any(), any(), any()) } returns Unit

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

    private fun shadowAlarmManager(): ShadowAlarmManager =
        shadowOf(context.getSystemService(AlarmManager::class.java))

    private fun drainStartedIntents() {
        val shadowApp = shadowOf(app)
        while (shadowApp.nextStartedActivity != null) {
            // drain
        }
        while (shadowApp.nextStartedService != null) {
            // drain
        }
    }

    private fun countTableRows(tableName: String): Int {
        db.openHelper.readableDatabase.query("SELECT COUNT(*) FROM $tableName").use { cursor ->
            return if (cursor.moveToFirst()) cursor.getInt(0) else 0
        }
    }

    private fun setFieldIfPresent(target: Any, fieldName: String, value: Any?) {
        val field = target::class.java.declaredFields.firstOrNull { it.name == fieldName }
            ?: throw AssertionError("${target::class.java.simpleName} missing required @VisibleForTesting field '$fieldName'")
        field.isAccessible = true
        field.set(target, value)
    }

    private fun getFieldIfPresent(target: Any, fieldName: String): Any? {
        val field = target::class.java.declaredFields.firstOrNull { it.name == fieldName }
            ?: throw AssertionError("${target::class.java.simpleName} missing field '$fieldName'")
        field.isAccessible = true
        return field.get(target)
    }

    private fun buildPreferencesMock(
        autoSilenceMinutes: Int = 10,
        onActiveAlarmUpdate: ((AlarmService.Companion.ActiveAlarmSnapshot?, AlarmGeneration?) -> Unit)? = null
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
            val snap = firstArg<AlarmService.Companion.ActiveAlarmSnapshot?>()
            val gen = secondArg<AlarmGeneration?>()
            onActiveAlarmUpdate?.invoke(snap, gen)
            thirdArg<CompletableDeferred<PreferencesManager.ActiveAlarmUpdateResult>?>()
                ?.complete(PreferencesManager.ActiveAlarmUpdateResult.COMMITTED)
            true
        }
    }

    private fun buildRealScheduler(
        calculator: NextAlarmCalculator = mockk(relaxed = true),
        prefs: PreferencesManager = buildPreferencesMock()
    ): AlarmScheduler = AlarmScheduler(
        context = context,
        repository = alarmRepository,
        calculator = calculator,
        preferencesManager = prefs,
        holidayRepository = mockk<HolidayRepository>(relaxed = true),
        alarmIncidentRepository = incidentRepository,
        weatherRepository = mockk<WeatherRepository>(relaxed = true),
        routeAuthority = ProductionSchedulingRouteAuthority()
    )

    private fun buildService(
        bridgeProvider: (() -> AlarmSessionRuntimeBridge?)? = { activeBridge },
        clockAndBoot: Triple<Long, Long, Long> = Triple(baseWallMs, baseElapsedMs, baseBootCount),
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
            processSessionToken = "p5b1-cas-safety-test"
        ).apply { isEnabled = false }
        svc.webhookService = mockk(relaxed = true)
        svc.wearNextAlarmBridge = mockk(relaxed = true)
        svc.dismissActionExecutor = mockk(relaxed = true)
        svc.weatherRepository = mockk(relaxed = true)
        svc.calendarRepository = mockk(relaxed = true)
        if (useActiveBridgeHooks) {
            setFieldIfPresent(svc, "testCanonicalBridgeProvider", bridgeProvider)
            setFieldIfPresent(svc, "testClockAndBootProvider", { clockAndBoot })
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
        label: String = "P5-B1 CAS Safety",
        generation: Int = 1,
        revision: Int = 1,
        snoozeMinutes: Int = 5,
        repeating: Boolean = true,
        enabled: Boolean = true,
        nextTriggerTime: Long = baseWallMs,
        restoreEpoch: Long = 7L,
        guardianEnabled: Boolean = false,
        guardianPhone: String = ""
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
            isEnabled = enabled,
            ringtoneUri = "silent",
            vibrationEnabled = false,
            generation = generation,
            revision = revision,
            snoozeDurationMinutes = snoozeMinutes,
            maxSnoozeCount = 3,
            wakeConfirmEnabled = false,
            nextTriggerTime = nextTriggerTime,
            guardianEnabled = guardianEnabled,
            guardianPhone = guardianPhone
        )
        runBlocking {
            db.scheduleAuthorityDao().insertMeta(
                ScheduleAuthorityMeta(
                    id = 1,
                    restoreEpoch = restoreEpoch,
                    bootstrapState = "INITIALIZED"
                )
            )
            alarmRepository.save(alarm)
        }
        return alarm
    }

    // C01: FIRING A (T1) -> same-alarmId distinct-occurrence (T2) Supersede CAS Conflict -> A's Audio/Jobs/FGS/Room State preserved
    @Test
    fun C01_firingPreemptionCasConflictPreservesOldAlarmAudioJobsAndRoomState() = runBlocking {
        val t1 = baseWallMs
        val t2 = t1 + 30_000L
        val alarmA = saveTestAlarm(alarmId = 96_001L, label = "Firing A", nextTriggerTime = t1, repeating = true)
        val scheduler = buildRealScheduler()
        val (controller, service) = buildService(schedulerOverride = scheduler, prefsOverride = buildPreferencesMock(autoSilenceMinutes = 10))

        try {
            val lA = CompletableDeferred<Unit>()
            service.testStartAlarmCompletionLatch = lA
            service.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarmA.id, t1, expectedGeneration = alarmA.generation),
                0, 1
            )
            awaitLatch(lA)

            val sessionA = sessionRepository.getActiveSessionsForAlarm(alarmA.id).single()
            assertEquals(AlarmSessionState.FIRING.name, sessionA.sessionState)
            assertEquals(1L, sessionA.sessionVersion)
            assertTrue(service.testAudioStarted.get())
            val autoSilenceBefore = getFieldIfPresent(service, "autoSilenceJob") as? kotlinx.coroutines.Job
            assertNotNull(autoSilenceBefore)
            assertTrue(autoSilenceBefore!!.isActive)

            // Bump sessionVersion in Room so AlarmService's live currentCanonicalSession (version=1) triggers CAS ConflictRejected
            db.openHelper.writableDatabase.execSQL(
                "UPDATE alarm_sessions SET sessionVersion = sessionVersion + 1 WHERE sessionId = ?",
                arrayOf(sessionA.sessionId)
            )

            val lT2 = CompletableDeferred<Unit>()
            service.testStartAlarmCompletionLatch = lT2
            service.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarmA.id, t2, expectedGeneration = alarmA.generation),
                0, 2
            )
            awaitLatch(lT2)

            // CAS conflict MUST abort before destroying T1's Audio, Jobs, FGS, or admitting T2
            assertEquals("Only T1's session row must exist", 1, countTableRows("alarm_sessions"))
            val sessionAAfter = sessionRepository.getSessionById(sessionA.sessionId)!!
            assertEquals(AlarmSessionState.FIRING.name, sessionAAfter.sessionState)
            assertEquals(2L, sessionAAfter.sessionVersion)
            assertNull(sessionAAfter.terminalReason)

            assertTrue("T1 audio MUST remain active on supersede CAS failure", service.testAudioStarted.get())
            val autoSilenceAfter = getFieldIfPresent(service, "autoSilenceJob") as? kotlinx.coroutines.Job
            assertNotNull("T1 autoSilenceJob MUST remain intact", autoSilenceAfter)
            assertTrue("T1 autoSilenceJob MUST remain active", autoSilenceAfter!!.isActive)
            assertFalse("FGS MUST NOT stop on supersede CAS failure while T1 rings", shadowOf(service).isForegroundStopped)
            assertFalse("Service MUST NOT stopSelf while T1 rings", shadowOf(service).isStoppedBySelf)
            assertEquals(alarmA.id, AlarmService.activeAlarm.get()?.alarmId)
            assertEquals(t1, AlarmService.activeAlarm.get()?.scheduledAt)
            assertEquals("FIRING", AlarmService.activeAlarm.get()?.state)
            assertTrue(
                incidentRepository.getRecent(20).any {
                    it.alarmId == alarmA.id && it.reasonCode == "CANONICAL_SUPERSEDE_FAILED"
                }
            )
        } finally {
            controller.destroy()
        }
    }

    // C02: SNOOZED A -> Supersede CAS Conflict -> A's OS Snooze PI preserved
    @Test
    fun C02_snoozedPreemptionCasConflictPreservesSnoozeOsReservationAndWitness() = runBlocking {
        val t1 = baseWallMs
        val snoozeAt = t1 + 300_000L
        val t2 = t1 + 400_000L
        val alarm = saveTestAlarm(alarmId = 96_003L, generation = 2, nextTriggerTime = t1, repeating = true)
        val fireId1 = AlarmFireDismissContract.fireId(alarm.id, t1)
        val scheduler = buildRealScheduler()

        val (c1, s1) = buildService(schedulerOverride = scheduler)
        val session1Id: String
        val snoozeToken: String
        try {
            val l1 = CompletableDeferred<Unit>()
            s1.testStartAlarmCompletionLatch = l1
            s1.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarm.id, t1, fireId1, expectedGeneration = alarm.generation),
                0, 1
            )
            awaitLatch(l1)
            session1Id = sessionRepository.getActiveSessionsForAlarm(alarm.id).single().sessionId

            val lSnooze = CompletableDeferred<Unit>()
            s1.testOnSnoozeActionCompletionLatch = lSnooze
            s1.onStartCommand(
                AlarmFireDismissContract.snoozeServiceIntent(context, alarm.id, t1, fireId1, snoozeAtMillis = snoozeAt),
                0, 2
            )
            awaitLatch(lSnooze)

            snoozeToken = issuedOccurrenceDao.getOccurrencesByAlarmAndScheduledAt(alarm.id, snoozeAt).single().issueToken
            assertEquals(1, shadowAlarmManager().scheduledAlarms.size)
            assertEquals(IssuedOccurrence.STATUS_ISSUED, issuedOccurrenceDao.getOccurrence(snoozeToken)?.status)
        } finally {
            c1.destroy()
        }

        // Cold-start service receives T2, but concurrent DB version bump makes onSupersede CAS fail
        AlarmService.clearUiGuardsForTesting()
        val (c2, s2) = buildService(
            schedulerOverride = scheduler,
            clockAndBoot = Triple(t2, baseElapsedMs + 400_000L, baseBootCount)
        )
        setFieldIfPresent(s2, "testBeforeBridgeSupersedeHook", suspend {
            db.openHelper.writableDatabase.execSQL(
                "UPDATE alarm_sessions SET sessionVersion = sessionVersion + 1 WHERE sessionId = ?",
                arrayOf(session1Id)
            )
        })

        try {
            val l2 = CompletableDeferred<Unit>()
            s2.testStartAlarmCompletionLatch = l2
            s2.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarm.id, t2, expectedGeneration = alarm.generation),
                0, 3
            )
            awaitLatch(l2)

            // Exact S OS PI & ISSUED witness MUST remain untouched!
            assertEquals("Snooze PI MUST remain armed in OS AlarmManager on CAS conflict", 1, shadowAlarmManager().scheduledAlarms.size)
            val remainingIntent = shadowOf(shadowAlarmManager().scheduledAlarms.single().operation).savedIntent
            assertEquals(snoozeToken, remainingIntent.getStringExtra(AlarmScheduler.EXTRA_ISSUE_TOKEN))
            assertEquals(IssuedOccurrence.STATUS_ISSUED, issuedOccurrenceDao.getOccurrence(snoozeToken)?.status)
            assertEquals(AlarmSessionState.SNOOZED.name, sessionRepository.getSessionById(session1Id)?.sessionState)
            assertEquals("No new session admitted on supersede CAS failure", 1, countTableRows("alarm_sessions"))
            assertFalse(s2.testAudioStarted.get())
            assertTrue(shadowOf(s2).isStoppedBySelf)
        } finally {
            setFieldIfPresent(s2, "testBeforeBridgeSupersedeHook", null)
            c2.destroy()
        }
    }

    // C03: SNOOZED A -> CAS Success -> Exact Token S cancelled, Legacy R preserved, B admitted
    @Test
    fun C03_snoozedPreemptionCasSuccessCancelsOnlyExactTokenAndAdmitsB() = runBlocking {
        val t1 = baseWallMs
        val snoozeAt = t1 + 300_000L
        val t2 = t1 + 86_400_000L
        val calculator = mockk<NextAlarmCalculator>(relaxed = true).apply {
            every { calculate(any(), any()) } returns t2
        }
        val alarm = saveTestAlarm(alarmId = 96_004L, generation = 1, nextTriggerTime = t2, repeating = true)
        val fireId1 = AlarmFireDismissContract.fireId(alarm.id, t1)
        val scheduler = buildRealScheduler(calculator = calculator)

        // Arm Legacy Normal R (data=null) for T2
        assertTrue(scheduler.schedule(alarm, requestWidgetUpdate = false).isArmed)
        assertEquals(1, shadowAlarmManager().scheduledAlarms.size)

        val (c1, s1) = buildService(schedulerOverride = scheduler)
        val session1Id: String
        val snoozeToken: String
        try {
            val l1 = CompletableDeferred<Unit>()
            s1.testStartAlarmCompletionLatch = l1
            s1.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarm.id, t1, fireId1, expectedGeneration = alarm.generation),
                0, 1
            )
            awaitLatch(l1)
            session1Id = sessionRepository.getActiveSessionsForAlarm(alarm.id).single().sessionId

            val lSnooze = CompletableDeferred<Unit>()
            s1.testOnSnoozeActionCompletionLatch = lSnooze
            s1.onStartCommand(
                AlarmFireDismissContract.snoozeServiceIntent(context, alarm.id, t1, fireId1, snoozeAtMillis = snoozeAt),
                0, 2
            )
            awaitLatch(lSnooze)
            snoozeToken = issuedOccurrenceDao.getOccurrencesByAlarmAndScheduledAt(alarm.id, snoozeAt).single().issueToken
            assertEquals(2, shadowAlarmManager().scheduledAlarms.size)
        } finally {
            c1.destroy()
        }

        // Verify SUPERSEDE CAS commits BEFORE OS cancel of S, and only S is cancelled while R remains
        AlarmService.clearUiGuardsForTesting()
        val (c2, s2) = buildService(
            schedulerOverride = scheduler,
            clockAndBoot = Triple(t2, baseElapsedMs + 86_400_000L, baseBootCount)
        )
        var osCountAtBridgeBoundary = -1
        s2.testOnBridgeBoundaryChecked = { action, active ->
            if (active && action == BridgeAction.SUPERSEDE) {
                osCountAtBridgeBoundary = shadowAlarmManager().scheduledAlarms.size
            }
        }
        try {
            val l2 = CompletableDeferred<Unit>()
            s2.testStartAlarmCompletionLatch = l2
            s2.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarm.id, t2, expectedGeneration = alarm.generation),
                0, 3
            )
            awaitLatch(l2)

            assertEquals("At onSupersede boundary, both R and S must still exist (CAS before OS cancel)", 2, osCountAtBridgeBoundary)
            assertEquals("After supersede, exact token S is cancelled while Legacy R remains", 1, shadowAlarmManager().scheduledAlarms.size)
            assertNull(shadowOf(shadowAlarmManager().scheduledAlarms.single().operation).savedIntent.data)
            assertEquals(IssuedOccurrence.STATUS_REVOKED, issuedOccurrenceDao.getOccurrence(snoozeToken)?.status)

            val s1After = sessionRepository.getSessionById(session1Id)!!
            assertEquals(AlarmSessionState.COMPLETED.name, s1After.sessionState)
            assertEquals("ABSOLUTE_TIMEOUT", s1After.terminalReason)

            val s2Active = sessionRepository.getActiveSessionsForAlarm(alarm.id).single()
            assertEquals(AlarmSessionState.FIRING.name, s2Active.sessionState)
            assertEquals(t2, s2Active.canonicalBaseTriggerMs)
            assertTrue(s2.testAudioStarted.get())
        } finally {
            c2.destroy()
        }
    }

    // C04: Post-CAS OS cancel failure keeps SUPERSEDED + preserves recovery target + blocks stale S without hurting B
    @Test
    fun C04_postCasOsCancelFailurePreservesRecoveryTargetAndTerminalFenceBlocksStaleS() = runBlocking {
        val t1 = baseWallMs
        val t2 = t1 + 120_000L
        val snoozeAt = t1 + 300_000L
        val calculator = mockk<NextAlarmCalculator>(relaxed = true).apply {
            every { calculate(any(), any()) } returns t2
        }
        val alarm = saveTestAlarm(alarmId = 96_005L, generation = 3, nextTriggerTime = t2, repeating = true)
        val fireId1 = AlarmFireDismissContract.fireId(alarm.id, t1)
        val scheduler = buildRealScheduler(calculator = calculator)

        // Arm Legacy R for T2
        assertTrue(scheduler.schedule(alarm, requestWidgetUpdate = false).isArmed)

        val (c1, s1) = buildService(schedulerOverride = scheduler)
        val session1Id: String
        val snoozeToken: String
        try {
            val l1 = CompletableDeferred<Unit>()
            s1.testStartAlarmCompletionLatch = l1
            s1.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarm.id, t1, fireId1, expectedGeneration = alarm.generation),
                0, 1
            )
            awaitLatch(l1)
            session1Id = sessionRepository.getActiveSessionsForAlarm(alarm.id).single().sessionId

            val lSnooze = CompletableDeferred<Unit>()
            s1.testOnSnoozeActionCompletionLatch = lSnooze
            s1.onStartCommand(
                AlarmFireDismissContract.snoozeServiceIntent(context, alarm.id, t1, fireId1, snoozeAtMillis = snoozeAt),
                0, 2
            )
            awaitLatch(lSnooze)
            snoozeToken = issuedOccurrenceDao.getOccurrencesByAlarmAndScheduledAt(alarm.id, snoozeAt).single().issueToken
            assertEquals(2, shadowAlarmManager().scheduledAlarms.size)
        } finally {
            c1.destroy()
        }

        // Inject OS cancel failure during post-CAS supersede cleanup
        scheduler.testCanonicalSnoozeOsCancelException = { RuntimeException("IPC_CANCEL_FAILED") }
        AlarmService.clearUiGuardsForTesting()
        val (c2, s2) = buildService(
            schedulerOverride = scheduler,
            clockAndBoot = Triple(t2, baseElapsedMs + 120_000L, baseBootCount)
        )
        try {
            val l2 = CompletableDeferred<Unit>()
            s2.testStartAlarmCompletionLatch = l2
            s2.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarm.id, t2, expectedGeneration = alarm.generation),
                0, 3
            )
            awaitLatch(l2)

            // 1. A stays COMPLETED / SUPERSEDED, B is admitted safely, B's OS slot R untouched
            val s1After = sessionRepository.getSessionById(session1Id)!!
            assertEquals(AlarmSessionState.COMPLETED.name, s1After.sessionState)
            assertEquals("SUPERSEDED", s1After.terminalReason)
            val s2Active = sessionRepository.getActiveSessionsForAlarm(alarm.id).single()
            assertEquals(AlarmSessionState.FIRING.name, s2Active.sessionState)
            assertEquals(t2, s2Active.canonicalBaseTriggerMs)
            assertTrue(s2.testAudioStarted.get())
            assertEquals(2, shadowAlarmManager().scheduledAlarms.size)

            // 2. Cancel target token S is NOT marked REVOKED -> persistently identifiable for P5-C Recovery Sweeper
            val occ = issuedOccurrenceDao.getOccurrence(snoozeToken)!!
            assertEquals(IssuedOccurrence.STATUS_ISSUED, occ.status)
            val intent = durableIntentDao.getIntentByToken(snoozeToken)!!
            assertEquals(session1Id, intent.incarnationId)
            assertEquals(snoozeAt, intent.candidateSnoozeAt)
            assertTrue(
                incidentRepository.getRecent(20).any {
                    it.alarmId == alarm.id &&
                        it.scheduledAt == snoozeAt &&
                        it.fireId == "alarm-${alarm.id}-$snoozeToken" &&
                        it.reasonCode == "SUPERSEDE_SNOOZE_CANCEL_UNCERTAIN"
                }
            )

            // 3. Stale S fires late at snoozeAt (> t2, so classifyStart returns ADMIT_NEW!) while B is ringing:
            // Terminal Fence MUST reject S without admitting a new session and without stopping B's audio/jobs/FGS!
            scheduler.testCanonicalSnoozeOsCancelException = null
            setFieldIfPresent(s2, "testClockAndBootProvider", { Triple(snoozeAt, baseElapsedMs + 300_000L, baseBootCount) })
            val lStaleWhileB = CompletableDeferred<Unit>()
            s2.testStartAlarmCompletionLatch = lStaleWhileB
            s2.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(
                    context = context,
                    alarmId = alarm.id,
                    scheduledAt = snoozeAt,
                    fireId = AlarmFireDismissContract.fireId(alarm.id, snoozeAt),
                    expectedGeneration = alarm.generation,
                    issueToken = snoozeToken
                ),
                0, 4
            )
            awaitLatch(lStaleWhileB)

            assertEquals("Stale S must NOT create a 3rd session", 2, countTableRows("alarm_sessions"))
            assertEquals(s2Active.sessionId, sessionRepository.getActiveSessionsForAlarm(alarm.id).single().sessionId)
            assertTrue("Ringing B audio MUST stay active when stale S arrives", s2.testAudioStarted.get())
            assertFalse(shadowOf(s2).isForegroundStopped)
            assertFalse(shadowOf(s2).isStoppedBySelf)
            assertEquals(alarm.id, AlarmService.activeAlarm.get()?.alarmId)
            assertEquals("FIRING", AlarmService.activeAlarm.get()?.state)

            // 4. P5-C Recovery Sweeper can cancel exact stale S token later without touching Legacy R
            val p5cRecovery = scheduler.cancelCanonicalSnoozeTokenized(
                bridgeAuthority = activeAuthority,
                alarmId = occ.alarmId,
                snoozeIssueToken = occ.issueToken,
                expectedAlarmGeneration = occ.alarmGeneration,
                expectedSessionRevision = occ.scheduleRevision.toInt(),
                expectedScheduledAt = occ.scheduledAt
            )
            assertTrue(p5cRecovery is CanonicalSnoozeCancelOutcome.CancelledAndRevoked)
            assertEquals(IssuedOccurrence.STATUS_REVOKED, issuedOccurrenceDao.getOccurrence(snoozeToken)?.status)
            assertEquals(1, shadowAlarmManager().scheduledAlarms.size)
            assertNull(shadowOf(shadowAlarmManager().scheduledAlarms.single().operation).savedIntent.data)
        } finally {
            scheduler.testCanonicalSnoozeOsCancelException = null
            c2.destroy()
        }
    }

    // C05: Same alarmId different occurrence cleanup never deletes new session or its Guardian work
    @Test
    fun C05_sameAlarmIdDifferentOccurrenceCleanupNeverDeletesNewSessionOrGuardian() = runBlocking {
        val t1 = baseWallMs
        val t2 = t1 + 120_000L
        val t3 = t1 + 86_400_000L
        val calculator = mockk<NextAlarmCalculator>(relaxed = true).apply {
            every { calculate(any(), any()) } returns t3
        }
        val alarm = saveTestAlarm(
            alarmId = 96_006L,
            generation = 1,
            nextTriggerTime = t3,
            repeating = true,
            guardianEnabled = true,
            guardianPhone = "+15551234567"
        )
        val scheduler = buildRealScheduler(calculator = calculator)
        assertTrue(scheduler.schedule(alarm, requestWidgetUpdate = false).isArmed)
        val (controller, service) = buildService(schedulerOverride = scheduler)

        try {
            val l1 = CompletableDeferred<Unit>()
            service.testStartAlarmCompletionLatch = l1
            service.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarm.id, t1, expectedGeneration = alarm.generation),
                0, 1
            )
            awaitLatch(l1)
            val s1Id = sessionRepository.getActiveSessionsForAlarm(alarm.id).single().sessionId
            AlarmRuntimeState.setSnoozeCount(context, alarm.id, 1)

            // Same alarmId new occurrence T2 fires
            val l2 = CompletableDeferred<Unit>()
            service.testStartAlarmCompletionLatch = l2
            service.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarm.id, t2, expectedGeneration = alarm.generation),
                0, 2
            )
            awaitLatch(l2)

            val s1 = sessionRepository.getSessionById(s1Id)!!
            assertEquals(AlarmSessionState.COMPLETED.name, s1.sessionState)
            assertEquals("SUPERSEDED", s1.terminalReason)

            val s2 = sessionRepository.getActiveSessionsForAlarm(alarm.id).single()
            assertEquals(t2, s2.canonicalBaseTriggerMs)
            assertEquals(AlarmSessionState.FIRING.name, s2.sessionState)
            assertEquals(0, s2.snoozeCount)
            assertEquals(0, AlarmRuntimeState.snoozeCount(context, alarm.id))

            // T1's Guardian cancelled, T2's Guardian enqueued and NOT cancelled; Legacy R for T3 preserved
            val g1Name = OwnerWorkIdentity.occurrenceUniqueName(alarm.id, t1, SupportingWorkType.GUARDIAN)
            val g2Name = OwnerWorkIdentity.occurrenceUniqueName(alarm.id, t2, SupportingWorkType.GUARDIAN)
            verify { mockWorkManager.cancelUniqueWork(g1Name) }
            verify { mockWorkManager.enqueueUniqueWork(g2Name, any(), any<androidx.work.OneTimeWorkRequest>()) }
            verify(exactly = 0) { mockWorkManager.cancelUniqueWork(g2Name) }
            assertEquals(1, shadowAlarmManager().scheduledAlarms.size)
            assertEquals(t3, shadowOf(shadowAlarmManager().scheduledAlarms.single().operation).savedIntent.getLongExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, 0L))
        } finally {
            controller.destroy()
        }
    }

    // C06 (KNO-164): Cross alarmId preemption preserves A as FIRING, admits B via LIFO after commit, and promotes A when B dismisses
    @Test
    fun C06_crossAlarmIdPreemptionAdmitsBAfterAFinalized() = runBlocking {
        val t1 = baseWallMs
        val t2 = t1 + 20_000L
        val alarmA = saveTestAlarm(alarmId = 96_007L, label = "Cross A", nextTriggerTime = t1, repeating = false)
        val alarmB = saveTestAlarm(alarmId = 96_008L, label = "Cross B", nextTriggerTime = t2, repeating = false)

        val trace = CopyOnWriteArrayList<String>()
        val scheduler = mockk<AlarmScheduler>(relaxed = true).apply {
            coEvery { handleAlarmFired(alarmA.id, t1) } answers {
                trace.add("A_FINALIZED")
                ScheduleOutcome.NoArm(alarmA.id, "ONE_SHOT_DISABLED")
            }
            coEvery { handleAlarmFired(alarmB.id, t2) } answers {
                trace.add("B_FINALIZED")
                ScheduleOutcome.NoArm(alarmB.id, "ONE_SHOT_DISABLED")
            }
        }
        val prefs = buildPreferencesMock { snap, _ ->
            if (snap?.alarmId == alarmB.id && snap.state == "FIRING") {
                val bRows = runBlocking { sessionRepository.getActiveSessionsForAlarm(alarmB.id) }
                if (bRows.singleOrNull()?.sessionState == AlarmSessionState.FIRING.name) {
                    trace.add("B_PROJECTED_AFTER_B_COMMIT")
                }
            }
        }
        val (controller, service) = buildService(schedulerOverride = scheduler, prefsOverride = prefs)

        try {
            val lA = CompletableDeferred<Unit>()
            service.testStartAlarmCompletionLatch = lA
            service.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarmA.id, t1, expectedGeneration = alarmA.generation),
                0, 1
            )
            awaitLatch(lA)
            val sAId = sessionRepository.getActiveSessionsForAlarm(alarmA.id).single().sessionId

            val lB = CompletableDeferred<Unit>()
            service.testStartAlarmCompletionLatch = lB
            service.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarmB.id, t2, expectedGeneration = alarmB.generation),
                0, 2
            )
            awaitLatch(lB)

            val sA = sessionRepository.getSessionById(sAId)!!
            assertEquals(AlarmSessionState.FIRING.name, sA.sessionState)
            assertNull(sA.terminalReason)
            assertEquals(AlarmSessionState.FIRING.name, sessionRepository.getActiveSessionsForAlarm(alarmB.id).single().sessionState)
            assertEquals(listOf("B_PROJECTED_AFTER_B_COMMIT"), trace)
            assertTrue(service.testAudioStarted.get())

            // Dismiss B -> B finalizes, A promotes back to FG
            val dB = CompletableDeferred<Unit>()
            setFieldIfPresent(service, "testOnDismissActionCompletionLatch", dB)
            service.onStartCommand(
                AlarmFireDismissContract.dismissServiceIntent(context, alarmB.id, t2),
                0, 3
            )
            awaitLatch(dB)

            assertEquals(alarmA.id, AlarmService.activeAlarm.get()?.alarmId)
            assertTrue(trace.contains("B_FINALIZED"))
            assertFalse(trace.contains("A_FINALIZED"))
            assertTrue(service.testAudioStarted.get())
        } finally {
            controller.destroy()
        }
    }

    // C07: 5h Deadline boundary terminalReason audit against existing SessionDeadlineEvaluator spec vs P5-B onSupersede
    @Test
    fun C07_deadline5hBoundaryTerminalReasonAuditAgainstExistingSpec() = runBlocking {
        val fiveHoursMs = 5L * 3600L * 1000L

        // 1. Existing transitionEngine contract (onStop): <5h -> DISMISSED, >=5h -> ABSOLUTE_TIMEOUT
        val alarmStop = saveTestAlarm(alarmId = 96_009L, nextTriggerTime = baseWallMs)
        val stopBefore = (activeBridge.onStart(
            BridgeStartRequest(
                alarm = alarmStop,
                settings = AppSettings(autoSilenceMinutes = 10),
                effectiveNormalAutoSilenceMinutes = 10,
                fireId = "fire_c07_before",
                canonicalBaseTriggerMs = baseWallMs,
                scheduledTargetEpochMs = baseWallMs,
                nowWallClockMs = baseWallMs,
                elapsedRealtimeMs = baseElapsedMs,
                bootCount = baseBootCount
            )
        ) as SessionBridgeOutcome.CanonicalResult).outcome as SessionTransitionOutcome.Success
        val stopBeforeOutcome = (activeBridge.onStop(
            BridgeTerminalRequest(
                sessionId = stopBefore.session.sessionId,
                expectedVersion = stopBefore.session.sessionVersion,
                expectedState = stopBefore.session.sessionState,
                expectedAdmissionKey = stopBefore.session.admissionKey,
                expectedGeneration = stopBefore.session.generation,
                expectedRevision = stopBefore.session.revision,
                nowWallClockMs = baseWallMs + (fiveHoursMs - 1L),
                elapsedRealtimeMs = baseElapsedMs + (fiveHoursMs - 1L),
                bootCount = baseBootCount
            )
        ) as SessionBridgeOutcome.CanonicalResult).outcome as SessionTransitionOutcome.Success
        assertEquals("DISMISSED", stopBeforeOutcome.session.terminalReason)

        val alarmExpired = saveTestAlarm(alarmId = 96_010L, nextTriggerTime = baseWallMs)
        val stopAt5h = (activeBridge.onStart(
            BridgeStartRequest(
                alarm = alarmExpired,
                settings = AppSettings(autoSilenceMinutes = 10),
                effectiveNormalAutoSilenceMinutes = 10,
                fireId = "fire_c07_at5h",
                canonicalBaseTriggerMs = baseWallMs,
                scheduledTargetEpochMs = baseWallMs,
                nowWallClockMs = baseWallMs,
                elapsedRealtimeMs = baseElapsedMs,
                bootCount = baseBootCount
            )
        ) as SessionBridgeOutcome.CanonicalResult).outcome as SessionTransitionOutcome.Success
        val stopAt5hOutcome = (activeBridge.onStop(
            BridgeTerminalRequest(
                sessionId = stopAt5h.session.sessionId,
                expectedVersion = stopAt5h.session.sessionVersion,
                expectedState = stopAt5h.session.sessionState,
                expectedAdmissionKey = stopAt5h.session.admissionKey,
                expectedGeneration = stopAt5h.session.generation,
                expectedRevision = stopAt5h.session.revision,
                nowWallClockMs = baseWallMs + fiveHoursMs,
                elapsedRealtimeMs = baseElapsedMs + fiveHoursMs,
                bootCount = baseBootCount
            )
        ) as SessionBridgeOutcome.CanonicalResult).outcome as SessionTransitionOutcome.Success
        assertEquals("ABSOLUTE_TIMEOUT", stopAt5hOutcome.session.terminalReason)
        assertEquals(0L, stopAt5hOutcome.session.refireEpochMs)

        // 2. KNO-36 deadline precedence in onSupersede: at >=5h, SessionDeadlineEvaluator takes precedence -> ABSOLUTE_TIMEOUT
        val alarmSup = saveTestAlarm(alarmId = 96_011L, nextTriggerTime = baseWallMs)
        val supAt5h = (activeBridge.onStart(
            BridgeStartRequest(
                alarm = alarmSup,
                settings = AppSettings(autoSilenceMinutes = 10),
                effectiveNormalAutoSilenceMinutes = 10,
                fireId = "fire_c07_sup5h",
                canonicalBaseTriggerMs = baseWallMs,
                scheduledTargetEpochMs = baseWallMs,
                nowWallClockMs = baseWallMs,
                elapsedRealtimeMs = baseElapsedMs,
                bootCount = baseBootCount
            )
        ) as SessionBridgeOutcome.CanonicalResult).outcome as SessionTransitionOutcome.Success
        val supAt5hOutcome = (activeBridge.onSupersede(
            BridgeTerminalRequest(
                sessionId = supAt5h.session.sessionId,
                expectedVersion = supAt5h.session.sessionVersion,
                expectedState = supAt5h.session.sessionState,
                expectedAdmissionKey = supAt5h.session.admissionKey,
                expectedGeneration = supAt5h.session.generation,
                expectedRevision = supAt5h.session.revision,
                nowWallClockMs = baseWallMs + fiveHoursMs,
                elapsedRealtimeMs = baseElapsedMs + fiveHoursMs,
                bootCount = baseBootCount
            )
        ) as SessionBridgeOutcome.CanonicalResult).outcome as SessionTransitionOutcome.Success
        assertEquals("ABSOLUTE_TIMEOUT", supAt5hOutcome.session.terminalReason)
        assertEquals(0L, supAt5hOutcome.session.refireEpochMs)
    }

    // C08: Production OFF full compatibility (0 canonical DB writes, immutable production gates)
    @Test
    fun C08_productionOffFullCompatibilityWritesZeroCanonicalRows() = runBlocking {
        assertFalse(sessionEntryPoint.sessionRuntimeBridgeAuthority().isBridgeActive())
        assertEquals(ProductionSchedulingRoute.LEGACY_ONLY, ProductionSchedulingRouteAuthority().currentRoute)
        assertFalse(SharedOutputAuthorityGate(bootCount = baseBootCount, processSessionToken = "prod-check").isEnabled)

        val t1 = baseWallMs
        val t2 = t1 + 20_000L
        val alarmA = saveTestAlarm(alarmId = 96_012L, label = "Prod Off A", nextTriggerTime = t1, repeating = false)
        val alarmB = saveTestAlarm(alarmId = 96_013L, label = "Prod Off B", nextTriggerTime = t2, repeating = false)
        val scheduler = mockk<AlarmScheduler>(relaxed = true).apply {
            coEvery { handleAlarmFired(any(), any()) } returns ScheduleOutcome.NoArm(0L, "ONE_SHOT_DISABLED")
        }
        val (controller, service) = buildService(
            bridgeProvider = null,
            schedulerOverride = scheduler,
            useActiveBridgeHooks = false
        )

        try {
            val lA = CompletableDeferred<Unit>()
            service.testStartAlarmCompletionLatch = lA
            service.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarmA.id, t1, expectedGeneration = alarmA.generation),
                0, 1
            )
            awaitLatch(lA)
            assertEquals(alarmA.id, AlarmService.activeAlarm.get()?.alarmId)

            val lB = CompletableDeferred<Unit>()
            service.testStartAlarmCompletionLatch = lB
            service.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarmB.id, t2, expectedGeneration = alarmB.generation),
                0, 2
            )
            awaitLatch(lB)
            assertEquals(alarmB.id, AlarmService.activeAlarm.get()?.alarmId)

            val stopCalled = CompletableDeferred<Unit>()
            service.testOnStopSelfCalled = { stopCalled.complete(Unit) }
            service.onStartCommand(
                AlarmFireDismissContract.dismissServiceIntent(context, alarmB.id, t2),
                0, 3
            )
            awaitLatch(stopCalled)
            assertNull(AlarmService.activeAlarm.get())
        } finally {
            controller.destroy()
        }

        assertEquals(0, countTableRows("alarm_sessions"))
        assertEquals(0, countTableRows("alarm_admission_tombstones"))
        assertEquals(0, countTableRows("issued_occurrences"))
        assertEquals(0, countTableRows("durable_operation_intent"))
        assertEquals(0, countTableRows("issue_slots"))
    }
}
