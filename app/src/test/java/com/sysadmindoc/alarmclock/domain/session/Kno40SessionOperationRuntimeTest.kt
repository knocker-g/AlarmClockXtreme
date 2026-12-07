package com.sysadmindoc.alarmclock.domain.session

import android.Manifest
import android.app.AlarmManager
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import com.sysadmindoc.alarmclock.AlarmClockApp
import com.sysadmindoc.alarmclock.data.local.AlarmDatabase
import com.sysadmindoc.alarmclock.data.local.DurableOperationIntentDao
import com.sysadmindoc.alarmclock.data.local.IssuedOccurrenceDao
import com.sysadmindoc.alarmclock.data.local.entity.AlarmEvent
import com.sysadmindoc.alarmclock.data.local.entity.AlarmSessionEntity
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
import com.sysadmindoc.alarmclock.directboot.outputauthority.SharedOutputAuthorityGate
import com.sysadmindoc.alarmclock.domain.AlarmScheduler
import com.sysadmindoc.alarmclock.domain.NextAlarmCalculator
import com.sysadmindoc.alarmclock.domain.ProductionSchedulingRouteAuthority
import com.sysadmindoc.alarmclock.domain.QuickAlarmScheduler
import com.sysadmindoc.alarmclock.receiver.MissedAlarmUnlockReceiver
import com.sysadmindoc.alarmclock.receiver.SnoozeCountdownReceiver
import com.sysadmindoc.alarmclock.receiver.missedAlarmCanonicalBridgeAuthoritySeam
import com.sysadmindoc.alarmclock.receiver.missedAlarmCanonicalSessionRepositorySeam
import com.sysadmindoc.alarmclock.receiver.missedAlarmTestAlarmRepository
import com.sysadmindoc.alarmclock.receiver.missedAlarmTestIncidentRepository
import com.sysadmindoc.alarmclock.receiver.missedAlarmTestPreferencesManager
import com.sysadmindoc.alarmclock.service.AlarmFireDismissContract
import com.sysadmindoc.alarmclock.service.AlarmFullScreenFallback
import com.sysadmindoc.alarmclock.service.AlarmGeneration
import com.sysadmindoc.alarmclock.service.AlarmRuntimeState
import com.sysadmindoc.alarmclock.service.AlarmService
import com.sysadmindoc.alarmclock.service.AlarmServiceCallbackPolicy
import com.sysadmindoc.alarmclock.ui.alarmfiring.AlarmFiringActivity
import com.sysadmindoc.alarmclock.ui.alarmfiring.AlarmFiringViewModel
import com.sysadmindoc.alarmclock.ui.alarmfiring.challenges.DigitalInkChallengeRecognizer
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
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
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager
import org.robolectric.shadows.ShadowLooper
import java.time.DayOfWeek

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class Kno40SessionOperationRuntimeTest {

    private lateinit var context: Context
    private lateinit var app: Application
    private lateinit var appEntryPoint: AlarmClockApp.AppEntryPoint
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
    private val baseWallMs = 1_860_000_000_000L
    private val baseElapsedMs = 800_000L
    private val baseBootCount = 23L

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        app = context.applicationContext as Application
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        ShadowAlarmManager.setCanScheduleExactAlarms(true)

        mockkStatic(androidx.work.WorkManager::class)
        every { androidx.work.WorkManager.getInstance(any<Context>()) } returns mockk(relaxed = true)

        mockkObject(SnoozeCountdownReceiver.Companion)
        every { SnoozeCountdownReceiver.schedule(any(), any(), any()) } returns Unit
        every { SnoozeCountdownReceiver.cancel(any()) } returns Unit

        appEntryPoint = EntryPointAccessors.fromApplication(app, AlarmClockApp.AppEntryPoint::class.java)
        db = appEntryPoint.alarmDatabase()
        alarmRepository = appEntryPoint.alarmRepository()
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
        runCatching { db.openHelper.setWriteAheadLoggingEnabled(false) }
        clearMissedAlarmPrefs()
        clearAllCanonicalTables()
        db.openHelper.writableDatabase.execSQL("DELETE FROM alarms")
        db.openHelper.writableDatabase.execSQL("DELETE FROM alarm_events")
        db.openHelper.writableDatabase.execSQL("DELETE FROM alarm_incident_events")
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
        missedAlarmCanonicalBridgeAuthoritySeam = null
        missedAlarmCanonicalSessionRepositorySeam = null
        missedAlarmTestAlarmRepository = null
        missedAlarmTestIncidentRepository = null
        missedAlarmTestPreferencesManager = null
        createdAlarmIds.forEach { alarmId ->
            AlarmRuntimeState.clear(context, alarmId)
            db.openHelper.writableDatabase.execSQL("DELETE FROM alarms WHERE id = ?", arrayOf(alarmId))
            db.openHelper.writableDatabase.execSQL("DELETE FROM alarm_events WHERE alarmId = ?", arrayOf(alarmId))
            db.openHelper.writableDatabase.execSQL("DELETE FROM alarm_incident_events WHERE alarmId = ?", arrayOf(alarmId))
        }
        createdAlarmIds.clear()
        clearMissedAlarmPrefs()
        clearAllCanonicalTables()
        clearScheduledAlarms()
        AlarmService.activeAlarm.set(null)
        AlarmService.clearUiGuardsForTesting()
        AlarmServiceCallbackPolicy.defaultTracker.resetState()
        AlarmFullScreenFallback.clearForTesting()
        context.getSystemService(NotificationManager::class.java).cancelAll()
        drainStartedIntents()
        (app as? AlarmClockApp)?.onTerminate()
        if (::db.isInitialized && db.isOpen) {
            runCatching { db.close() }
        }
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

    private fun clearMissedAlarmPrefs() {
        context.getSharedPreferences("missed_alarm_state", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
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

    private fun drainStartedServiceIntents(): List<Intent> {
        val shadowApp = shadowOf(app)
        val result = mutableListOf<Intent>()
        while (true) {
            val next = shadowApp.nextStartedService ?: break
            result.add(next)
        }
        return result
    }

    private fun setFieldIfPresent(target: Any, fieldName: String, value: Any?) {
        val field = target::class.java.declaredFields.firstOrNull { it.name == fieldName }
            ?: throw AssertionError("${target::class.java.simpleName} missing field '$fieldName'")
        field.isAccessible = true
        field.set(target, value)
    }

    private fun getAutoSilenceJob(target: AlarmService): Job? {
        val field = target::class.java.declaredFields.firstOrNull { it.name == "autoSilenceJob" }
            ?: throw AssertionError("AlarmService missing field 'autoSilenceJob'")
        field.isAccessible = true
        return field.get(target) as? Job
    }

    private fun buildPreferencesMock(
        autoSilenceMinutes: Int = 10,
        repeatMissedAlarms: Boolean = true,
        challengeBypassEnabled: Boolean = false
    ): PreferencesManager = mockk<PreferencesManager>(relaxed = true).apply {
        val settings = AppSettings(
            autoSilenceMinutes = autoSilenceMinutes,
            repeatMissedAlarms = repeatMissedAlarms,
            challengeBypassEnabled = challengeBypassEnabled,
            showAlarmClockIcon = false
        )
        every { isSettingsLoaded } returns true
        every { this@apply.settings } returns MutableStateFlow(settings)
        every { getCachedSettings() } returns settings
        coEvery { getCurrentSettings() } returns settings
        every { enqueueActiveAlarmUpdate(any(), any(), any()) } answers {
            thirdArg<CompletableDeferred<PreferencesManager.ActiveAlarmUpdateResult>?>()
                ?.complete(PreferencesManager.ActiveAlarmUpdateResult.COMMITTED)
            true
        }
    }

    private fun buildRealScheduler(
        prefs: PreferencesManager = buildPreferencesMock()
    ): AlarmScheduler = spyk(
        AlarmScheduler(
            context = context,
            repository = alarmRepository,
            calculator = mockk<NextAlarmCalculator>(relaxed = true),
            preferencesManager = prefs,
            holidayRepository = mockk<HolidayRepository>(relaxed = true),
            alarmIncidentRepository = incidentRepository,
            weatherRepository = mockk<WeatherRepository>(relaxed = true),
            routeAuthority = ProductionSchedulingRouteAuthority()
        )
    )

    private fun buildService(
        clockProvider: () -> Triple<Long, Long, Long> = { Triple(baseWallMs, baseElapsedMs, baseBootCount) },
        prefsOverride: PreferencesManager = buildPreferencesMock(),
        schedulerOverride: AlarmScheduler = buildRealScheduler(prefsOverride),
        quickSchedulerOverride: QuickAlarmScheduler = spyk(QuickAlarmScheduler(context, alarmRepository))
    ): Pair<ServiceController<AlarmService>, AlarmService> {
        val controller = Robolectric.buildService(AlarmService::class.java).create()
        val svc = controller.get()
        svc.repository = alarmRepository
        svc.alarmScheduler = schedulerOverride
        svc.quickAlarmScheduler = quickSchedulerOverride
        svc.alarmIncidentRepository = incidentRepository
        svc.eventRepository = eventRepository
        svc.preferencesManager = prefsOverride
        svc.outputAuthorityGate = SharedOutputAuthorityGate(
            bootCount = baseBootCount,
            processSessionToken = "kno40-runtime-test"
        ).apply { isEnabled = false }
        svc.webhookService = mockk(relaxed = true)
        svc.wearNextAlarmBridge = mockk(relaxed = true)
        svc.dismissActionExecutor = mockk(relaxed = true)
        svc.weatherRepository = mockk(relaxed = true)
        svc.calendarRepository = mockk(relaxed = true)
        setFieldIfPresent(svc, "testCanonicalBridgeProvider", { activeBridge })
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
        label: String = "KNO-40 Alarm $alarmId",
        generation: Int = 1,
        nextTriggerTime: Long = baseWallMs,
        repeating: Boolean = false,
        kind: String = Alarm.KIND_NORMAL,
        quickTriggerEpochMs: Long = 0L,
        snoozeDurationMinutes: Int = 5,
        maxSnoozeCount: Int = 3,
        progressiveSnooze: Boolean = false,
        challengeType: String = "NONE",
        challengeChain: String = "",
        wakeConfirmEnabled: Boolean = false
    ): Alarm {
        createdAlarmIds.add(alarmId)
        val alarm = Alarm(
            id = alarmId,
            hour = 7,
            minute = 0,
            label = label,
            repeatDays = if (repeating) DayOfWeek.entries.toSet() else emptySet(),
            scheduleKind = if (repeating) Alarm.SCHEDULE_KIND_REPEATING else Alarm.SCHEDULE_KIND_ONE_TIME,
            kind = kind,
            quickTriggerEpochMs = quickTriggerEpochMs,
            isEnabled = true,
            ringtoneUri = "silent",
            vibrationEnabled = false,
            generation = generation,
            revision = 1,
            snoozeDurationMinutes = snoozeDurationMinutes,
            maxSnoozeCount = maxSnoozeCount,
            progressiveSnooze = progressiveSnooze,
            challengeType = challengeType,
            challengeChain = challengeChain,
            wakeConfirmEnabled = wakeConfirmEnabled,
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

    private suspend fun startAlarmAndAwait(
        service: AlarmService,
        alarmId: Long,
        scheduledAt: Long,
        fireId: String,
        generation: Int = 1,
        issueToken: String? = null,
        startId: Int = 1
    ) {
        val latch = CompletableDeferred<Unit>()
        service.testStartAlarmCompletionLatch = latch
        val intent = AlarmFireDismissContract.startServiceIntent(
            context = context,
            alarmId = alarmId,
            scheduledAt = scheduledAt,
            fireId = fireId,
            expectedGeneration = generation
        ).apply {
            if (!issueToken.isNullOrBlank()) {
                putExtra(AlarmScheduler.EXTRA_ISSUE_TOKEN, issueToken)
            }
        }
        service.onStartCommand(intent, 0, startId)
        awaitLatch(latch)
    }

    private suspend fun refireSnoozeAndAwait(
        service: AlarmService,
        alarmId: Long,
        refireAt: Long,
        fireId: String,
        generation: Int = 1,
        startId: Int
    ) {
        val issueToken = issuedOccurrenceDao
            .getOccurrencesByAlarmAndScheduledAt(alarmId, refireAt)
            .firstOrNull { it.status == com.sysadmindoc.alarmclock.data.local.entity.IssuedOccurrence.STATUS_ISSUED }
            ?.issueToken
        assertNotNull("Expected ISSUED snooze token for alarm=$alarmId refireAt=$refireAt", issueToken)
        startAlarmAndAwait(
            service = service,
            alarmId = alarmId,
            scheduledAt = refireAt,
            fireId = fireId,
            generation = generation,
            issueToken = issueToken,
            startId = startId
        )
    }

    private suspend fun latestEnvelope(alarmId: Long): AlarmFireDismissContract.CanonicalEnvelope {
        val session = sessionRepository.getActiveSessionsForAlarm(alarmId).single()
        val lease = activeBridge.currentOwnerLeaseOrNull()
            ?: (activeBridge.electForegroundOwner(baseWallMs, baseElapsedMs, baseBootCount)
                as LifoForegroundElectionResult.ForegroundOwner).ownerLease
        return AlarmFireDismissContract.CanonicalEnvelope.fromSession(session, lease)
    }

    @Test
    fun canonicalSnoozeCap_refusesWithoutAutoDismiss_evenWhenNoChallenge_andNotificationHidesSnooze() = runBlocking {
        val t0 = baseWallMs
        var nowWall = t0
        var nowElapsed = baseElapsedMs
        val alarm = saveTestAlarm(
            alarmId = 40_001L,
            nextTriggerTime = t0,
            snoozeDurationMinutes = 5,
            maxSnoozeCount = 1,
            challengeType = "NONE"
        )
        val fireId = AlarmFireDismissContract.fireId(alarm.id, t0)
        val (controller, service) = buildService(
            clockProvider = { Triple(nowWall, nowElapsed, baseBootCount) }
        )
        try {
            startAlarmAndAwait(service, alarm.id, t0, fireId)
            val env1 = latestEnvelope(alarm.id)

            // 1st snooze succeeds -> SNOOZED
            val snooze1 = CompletableDeferred<Unit>()
            service.testOnSnoozeActionCompletionLatch = snooze1
            service.onStartCommand(
                AlarmFireDismissContract.snoozeServiceIntent(
                    context = context,
                    alarmId = alarm.id,
                    scheduledAt = t0,
                    fireId = fireId,
                    canonicalEnvelope = env1
                ),
                0,
                2
            )
            awaitLatch(snooze1)

            val snoozedSession = sessionRepository.getActiveSessionsForAlarm(alarm.id).single()
            assertEquals(AlarmSessionState.SNOOZED.name, snoozedSession.sessionState)
            assertEquals(1, snoozedSession.snoozeCount)
            val refireAt = snoozedSession.refireEpochMs

            // Refire -> FIRING with snoozeCount == 1 == maxSnoozeCount
            nowWall = refireAt
            nowElapsed += 5 * 60_000L
            refireSnoozeAndAwait(service, alarm.id, refireAt, fireId, startId = 3)

            // Notification must hide Snooze when canonical cap reached
            val notifManager = context.getSystemService(NotificationManager::class.java)
            val activeNotif = notifManager.activeNotifications.firstOrNull()?.notification
            assertNotNull("Firing notification should be posted", activeNotif)
            val hasSnoozeAction = activeNotif!!.actions.orEmpty().any {
                it.title.toString().contains("Snooze", ignoreCase = true)
            }
            assertFalse("Notification must NOT offer Snooze once canonical cap is spent", hasSnoozeAction)

            // 2nd snooze MUST be refused (keep FIRING, never auto-dismiss!)
            val env2 = latestEnvelope(alarm.id)
            val snooze2 = CompletableDeferred<Unit>()
            service.testOnSnoozeActionCompletionLatch = snooze2
            service.onStartCommand(
                AlarmFireDismissContract.snoozeServiceIntent(
                    context = context,
                    alarmId = alarm.id,
                    scheduledAt = refireAt,
                    fireId = fireId,
                    canonicalEnvelope = env2
                ),
                0,
                4
            )
            awaitLatch(snooze2)

            val sessionAfterRefusal = sessionRepository.getSessionById(snoozedSession.sessionId)!!
            assertEquals(AlarmSessionState.FIRING.name, sessionAfterRefusal.sessionState)
            assertEquals(1, sessionAfterRefusal.snoozeCount)
            assertNull(sessionAfterRefusal.terminalReason)

            val incidents = incidentRepository.getRecent(20)
            assertTrue(incidents.any { it.alarmId == alarm.id && it.reasonCode == "SNOOZE_CAP_REACHED" })
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun canonicalProgressiveSnooze_keepsFirstFullDuration_decrementsSubsequent_withMinOneMinute() = runBlocking {
        val t0 = baseWallMs
        var nowWall = t0
        var nowElapsed = baseElapsedMs
        val alarm = saveTestAlarm(
            alarmId = 40_002L,
            nextTriggerTime = t0,
            snoozeDurationMinutes = 2,
            maxSnoozeCount = 4,
            progressiveSnooze = true
        )
        val fireId = AlarmFireDismissContract.fireId(alarm.id, t0)
        val (controller, service) = buildService(
            clockProvider = { Triple(nowWall, nowElapsed, baseBootCount) }
        )
        try {
            // Start -> Snooze #1: MUST be full base = 2 min (120_000L ms), NOT shortened!
            startAlarmAndAwait(service, alarm.id, t0, fireId, startId = 1)
            val s1 = CompletableDeferred<Unit>()
            service.testOnSnoozeActionCompletionLatch = s1
            service.onStartCommand(
                AlarmFireDismissContract.snoozeServiceIntent(
                    context = context,
                    alarmId = alarm.id,
                    scheduledAt = t0,
                    fireId = fireId,
                    canonicalEnvelope = latestEnvelope(alarm.id)
                ),
                0,
                2
            )
            awaitLatch(s1)
            val after1 = sessionRepository.getActiveSessionsForAlarm(alarm.id).single()
            assertEquals(t0 + 2 * 60_000L, after1.refireEpochMs)

            // Refire #1 -> Snooze #2: decrements by 1 -> 1 min (60_000L ms)
            nowWall = after1.refireEpochMs
            nowElapsed += 2 * 60_000L
            refireSnoozeAndAwait(service, alarm.id, nowWall, fireId, startId = 3)
            val s2 = CompletableDeferred<Unit>()
            service.testOnSnoozeActionCompletionLatch = s2
            service.onStartCommand(
                AlarmFireDismissContract.snoozeServiceIntent(
                    context = context,
                    alarmId = alarm.id,
                    scheduledAt = nowWall,
                    fireId = fireId,
                    canonicalEnvelope = latestEnvelope(alarm.id)
                ),
                0,
                4
            )
            awaitLatch(s2)
            val after2 = sessionRepository.getSessionById(after1.sessionId)!!
            assertEquals(nowWall + 1 * 60_000L, after2.refireEpochMs)

            // Refire #2 -> Snooze #3: floor 1 min (60_000L ms)
            nowWall = after2.refireEpochMs
            nowElapsed += 1 * 60_000L
            refireSnoozeAndAwait(service, alarm.id, nowWall, fireId, startId = 5)
            val s3 = CompletableDeferred<Unit>()
            service.testOnSnoozeActionCompletionLatch = s3
            service.onStartCommand(
                AlarmFireDismissContract.snoozeServiceIntent(
                    context = context,
                    alarmId = alarm.id,
                    scheduledAt = nowWall,
                    fireId = fireId,
                    canonicalEnvelope = latestEnvelope(alarm.id)
                ),
                0,
                6
            )
            awaitLatch(s3)
            val after3 = sessionRepository.getSessionById(after1.sessionId)!!
            assertEquals(nowWall + 1 * 60_000L, after3.refireEpochMs)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun canonicalAutoEndZero_neverAutoEnds_andNonZeroAutoEndCommitsCompletedBeforeMissedEffects_skippingReplay() = runBlocking {
        // Part A: 0 = Never Auto-end
        val t0 = baseWallMs
        val alarmZero = saveTestAlarm(alarmId = 40_003L, nextTriggerTime = t0)
        val fireZero = AlarmFireDismissContract.fireId(alarmZero.id, t0)
        val (ctrlZero, svcZero) = buildService(
            clockProvider = { Triple(t0, baseElapsedMs, baseBootCount) },
            prefsOverride = buildPreferencesMock(autoSilenceMinutes = 0)
        )
        try {
            startAlarmAndAwait(svcZero, alarmZero.id, t0, fireZero, startId = 1)
            val job = getAutoSilenceJob(svcZero)
            assertNull("autoSilenceMinutes = 0 must NOT schedule autoSilenceJob", job)
        } finally {
            ctrlZero.destroy()
        }

        // Part B: non-zero Auto-end -> commits AUTO_END before missed effects and NEVER calls recordMissedAlarmForReplay
        clearAllCanonicalTables()
        clearMissedAlarmPrefs()
        var nowWall = t0 + 10_000L
        var nowElapsed = baseElapsedMs + 10_000L
        val alarmTimed = saveTestAlarm(
            alarmId = 40_004L,
            nextTriggerTime = nowWall,
            repeating = false,
            challengeType = "MATH_EASY"
        )
        val fireTimed = AlarmFireDismissContract.fireId(alarmTimed.id, nowWall)
        val boundaryEvents = mutableListOf<BridgeAction>()
        val (ctrlTimed, svcTimed) = buildService(
            clockProvider = { Triple(nowWall, nowElapsed, baseBootCount) },
            prefsOverride = buildPreferencesMock(autoSilenceMinutes = 1, repeatMissedAlarms = true)
        )
        svcTimed.testOnBridgeBoundaryChecked = { action, _ -> boundaryEvents.add(action) }
        try {
            startAlarmAndAwait(svcTimed, alarmTimed.id, nowWall, fireTimed, startId = 1)
            val sessionStart = sessionRepository.getActiveSessionsForAlarm(alarmTimed.id).single()

            // Advance 59_950ms and pause challenge so fgAccumulatedElapsedMs = 59_950L
            nowWall += 59_950L
            nowElapsed += 59_950L
            val pauseLatch = CompletableDeferred<Unit>()
            svcTimed.testOnChallengeActionCompletionLatch = pauseLatch
            svcTimed.onStartCommand(
                AlarmFireDismissContract.challengeAttemptPauseServiceIntent(
                    context = context,
                    alarmId = alarmTimed.id,
                    scheduledAt = sessionStart.canonicalBaseTriggerMs,
                    fireId = fireTimed,
                    canonicalEnvelope = latestEnvelope(alarmTimed.id)
                ),
                0,
                2
            )
            awaitLatch(pauseLatch)

            // Resume with 50ms remaining budget, then advance clock past 60_000ms so autoSilenceJob fires
            nowWall += 500L
            nowElapsed += 500L
            val resumeLatch = CompletableDeferred<Unit>()
            svcTimed.testOnChallengeActionCompletionLatch = resumeLatch
            svcTimed.onStartCommand(
                AlarmFireDismissContract.challengeAttemptResumeServiceIntent(
                    context = context,
                    alarmId = alarmTimed.id,
                    scheduledAt = sessionStart.canonicalBaseTriggerMs,
                    fireId = fireTimed,
                    canonicalEnvelope = latestEnvelope(alarmTimed.id)
                ),
                0,
                3
            )
            awaitLatch(resumeLatch)

            nowWall += 1_000L
            nowElapsed += 1_000L
            withTimeout(5_000L) {
                while (
                    sessionRepository.getSessionById(sessionStart.sessionId)?.sessionState != AlarmSessionState.COMPLETED.name ||
                    alarmRepository.getById(alarmTimed.id)?.isEnabled != false ||
                    eventRepository.observeRecent(20).first().none {
                        it.alarmId == alarmTimed.id && it.action == AlarmEvent.ACTION_MISSED
                    }
                ) {
                    ShadowLooper.idleMainLooper()
                    delay(20L)
                }
            }
            ShadowLooper.idleMainLooper()

            val completed = sessionRepository.getSessionById(sessionStart.sessionId)!!
            assertEquals(AlarmSessionState.COMPLETED.name, completed.sessionState)
            assertEquals("AUTO_END", completed.terminalReason)
            assertTrue(boundaryEvents.contains(BridgeAction.AUTO_END_TIMEOUT))

            val events = eventRepository.observeRecent(20).first()
            assertTrue(events.any { it.alarmId == alarmTimed.id && it.action == AlarmEvent.ACTION_MISSED })

            val missedPrefs = context.getSharedPreferences("missed_alarm_state", Context.MODE_PRIVATE)
            assertEquals(-1L, missedPrefs.getLong("last_missed_id", -1L))

            val dbAlarm = alarmRepository.getById(alarmTimed.id)!!
            assertFalse("One-time alarm must be disabled after canonical AUTO_END COMPLETED", dbAlarm.isEnabled)
        } finally {
            ctrlTimed.destroy()
        }
    }

    @Test
    fun missedAlarmUnlockReceiver_refusesReplayAfterCanonicalAutoEndAndAbsoluteTimeout() = runBlocking {
        val prefsMock = buildPreferencesMock(autoSilenceMinutes = 5, repeatMissedAlarms = true)
        missedAlarmCanonicalBridgeAuthoritySeam = activeAuthority
        missedAlarmCanonicalSessionRepositorySeam = sessionRepository
        missedAlarmTestAlarmRepository = alarmRepository
        missedAlarmTestIncidentRepository = incidentRepository
        missedAlarmTestPreferencesManager = prefsMock

        for ((idx, reason) in listOf("AUTO_END", "ABSOLUTE_TIMEOUT").withIndex()) {
            val alarmId = 40_010L + idx
            val t0 = baseWallMs + idx * 10_000L
            val fireId = AlarmFireDismissContract.fireId(alarmId, t0)
            saveTestAlarm(alarmId = alarmId, nextTriggerTime = t0)
            val entity = AlarmSessionEntity(
                sessionId = "sess-replay-$idx",
                admissionKey = "adm-replay-$idx",
                alarmId = alarmId,
                originKind = "NORMAL",
                originScheduleKind = "ONE_TIME",
                generation = 1,
                revision = 1,
                fireId = fireId,
                occurrenceKey = "occ-replay-$idx",
                canonicalBaseTriggerMs = t0,
                scheduledTargetEpochMs = t0,
                sessionState = AlarmSessionState.COMPLETED.name,
                sessionVersion = 2L,
                creationSequence = 1L + idx,
                createdAtEpochMs = t0,
                createdElapsedRealtimeMs = baseElapsedMs,
                bootCount = baseBootCount,
                updatedAtEpochMs = t0 + 60_000L,
                absoluteDeadlineEpochMs = t0 + 18_000_000L,
                configurationSnapshotJson = "{}",
                terminalReason = reason,
                completedAtEpochMs = t0 + 60_000L
            )
            db.alarmSessionDao().insertSession(entity)

            val store = context.getSharedPreferences("missed_alarm_state", Context.MODE_PRIVATE)
            store.edit()
                .putLong("last_missed_at", System.currentTimeMillis() - 1_000L)
                .putLong("last_missed_id", alarmId)
                .putString("last_missed_fire_id", fireId)
                .commit()

            drainStartedIntents()
            MissedAlarmUnlockReceiver().onReceive(context, Intent(Intent.ACTION_USER_PRESENT))
            withTimeout(5_000L) {
                while (store.getLong("last_missed_id", -1L) != -1L) {
                    ShadowLooper.idleMainLooper()
                    delay(10L)
                }
            }
            assertNull(
                "MissedAlarmUnlockReceiver must refuse replay after canonical $reason",
                shadowOf(app).nextStartedService
            )
        }
    }

    @Test
    fun canonicalChallengeLifecycle_pauseResumeAndUnlock_plusActivityOnPauseDoesNotPause() = runBlocking {
        val t0 = baseWallMs
        var nowWall = t0
        var nowElapsed = baseElapsedMs
        val alarm = saveTestAlarm(
            alarmId = 40_020L,
            nextTriggerTime = t0,
            challengeType = "MATH_EASY"
        )
        val fireId = AlarmFireDismissContract.fireId(alarm.id, t0)
        val (controller, service) = buildService(
            clockProvider = { Triple(nowWall, nowElapsed, baseBootCount) },
            prefsOverride = buildPreferencesMock(autoSilenceMinutes = 5)
        )
        try {
            startAlarmAndAwait(service, alarm.id, t0, fireId, startId = 1)
            val s0 = sessionRepository.getActiveSessionsForAlarm(alarm.id).single()
            assertEquals("RUNNING", s0.fgTimerState)

            // 1. Pause on challenge attempt -> PAUSED_CHALLENGE and cancels autoSilenceJob
            nowWall += 20_000L
            nowElapsed += 20_000L
            val pauseLatch = CompletableDeferred<Unit>()
            service.testOnChallengeActionCompletionLatch = pauseLatch
            service.onStartCommand(
                AlarmFireDismissContract.challengeAttemptPauseServiceIntent(
                    context = context,
                    alarmId = alarm.id,
                    scheduledAt = t0,
                    fireId = fireId,
                    canonicalEnvelope = latestEnvelope(alarm.id)
                ),
                0,
                2
            )
            awaitLatch(pauseLatch)
            val paused = sessionRepository.getSessionById(s0.sessionId)!!
            assertEquals("PAUSED_CHALLENGE", paused.fgTimerState)
            assertEquals(20_000L, paused.fgAccumulatedElapsedMs)
            assertNull("Auto-end job must cancel while challenge is paused", getAutoSilenceJob(service))

            // 2. Resume without solving (bypass / destroy) -> keeps accumulated elapsed time
            nowWall += 30_000L
            nowElapsed += 30_000L
            val resumeLatch = CompletableDeferred<Unit>()
            service.testOnChallengeActionCompletionLatch = resumeLatch
            service.onStartCommand(
                AlarmFireDismissContract.challengeAttemptResumeServiceIntent(
                    context = context,
                    alarmId = alarm.id,
                    scheduledAt = t0,
                    fireId = fireId,
                    canonicalEnvelope = latestEnvelope(alarm.id)
                ),
                0,
                3
            )
            awaitLatch(resumeLatch)
            val resumed = sessionRepository.getSessionById(s0.sessionId)!!
            assertEquals("RUNNING", resumed.fgTimerState)
            assertEquals(20_000L, resumed.fgAccumulatedElapsedMs)
            assertFalse(resumed.challengeUnlocked)
            assertNotNull("Auto-end job must reschedule on resume", getAutoSilenceJob(service))

            // 3. Full solve (ACTION_CHALLENGE_UNLOCK) -> challengeUnlocked = true and resets fgAccumulatedElapsedMs
            nowWall += 5_000L
            nowElapsed += 5_000L
            val unlockLatch = CompletableDeferred<Unit>()
            service.testOnChallengeActionCompletionLatch = unlockLatch
            service.onStartCommand(
                AlarmFireDismissContract.challengeUnlockServiceIntent(
                    context = context,
                    alarmId = alarm.id,
                    scheduledAt = t0,
                    fireId = fireId,
                    canonicalEnvelope = latestEnvelope(alarm.id)
                ),
                0,
                4
            )
            awaitLatch(unlockLatch)
            val unlocked = sessionRepository.getSessionById(s0.sessionId)!!
            assertEquals("RUNNING", unlocked.fgTimerState)
            assertEquals(0L, unlocked.fgAccumulatedElapsedMs)
            assertTrue(unlocked.challengeUnlocked)
        } finally {
            controller.destroy()
        }

        // Part B: AlarmFiringActivity -> Pause on challenge display; onPause/onStop do NOT pause/resume; onDestroy resumes if unsolved
        clearAllCanonicalTables()
        val tAct = baseWallMs + 100_000L
        val alarmAct = saveTestAlarm(alarmId = 40_021L, nextTriggerTime = tAct, challengeType = "MATH_EASY")
        val fireAct = AlarmFireDismissContract.fireId(alarmAct.id, tAct)
        val (ctrl2, svc2) = buildService(clockProvider = { Triple(tAct, baseElapsedMs + 100_000L, baseBootCount) })
        try {
            startAlarmAndAwait(svc2, alarmAct.id, tAct, fireAct, startId = 1)
            val envAct = latestEnvelope(alarmAct.id)
            drainStartedIntents()

            val actIntent = Intent(context, AlarmFiringActivity::class.java).apply {
                putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarmAct.id)
                putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, tAct)
                putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, fireAct)
                putExtra(AlarmService.EXTRA_ALARM_STATE, "FIRING")
                envAct.writeTo(this)
            }
            val actCtrl = Robolectric.buildActivity(AlarmFiringActivity::class.java, actIntent)
            val act = actCtrl.get()
            act.testCanonicalBridgeProvider = { activeBridge }
            actCtrl.create().start().resume()
            val vm = ViewModelProvider(act)[AlarmFiringViewModel::class.java].apply {
                testCanonicalBridgeProvider = { activeBridge }
                testClockAndBootProvider = { Triple(tAct, baseElapsedMs + 100_000L, baseBootCount) }
                reloadForTesting()
            }
            withTimeout(5_000L) {
                while (!vm.uiState.value.alarmLoaded) {
                    ShadowLooper.idleMainLooper()
                    delay(10L)
                }
            }
            ShadowLooper.idleMainLooper()

            val afterCreate = drainStartedServiceIntents()
            assertTrue(
                "Activity showing unsolved challenge must dispatch ACTION_CHALLENGE_ATTEMPT_PAUSE",
                afterCreate.any { it.action == AlarmService.ACTION_CHALLENGE_ATTEMPT_PAUSE }
            )

            // onPause / onStop MUST NOT emit any challenge pause/resume/unlock action
            actCtrl.pause().stop()
            ShadowLooper.idleMainLooper()
            val afterHide = drainStartedServiceIntents()
            assertFalse(afterHide.any {
                it.action == AlarmService.ACTION_CHALLENGE_ATTEMPT_PAUSE ||
                    it.action == AlarmService.ACTION_CHALLENGE_ATTEMPT_RESUME ||
                    it.action == AlarmService.ACTION_CHALLENGE_UNLOCK
            })

            // onDestroy without solving MUST emit ACTION_CHALLENGE_ATTEMPT_RESUME
            actCtrl.destroy()
            ShadowLooper.idleMainLooper()
            val afterDestroy = drainStartedServiceIntents()
            assertTrue(
                "Destroying unsolved challenge Activity must dispatch ACTION_CHALLENGE_ATTEMPT_RESUME",
                afterDestroy.any { it.action == AlarmService.ACTION_CHALLENGE_ATTEMPT_RESUME }
            )
        } finally {
            ctrl2.destroy()
        }
    }

    @Test
    fun canonicalActivitySolve_dispatchesChallengeUnlock_andOnDestroyDoesNotResume() = runBlocking {
        val tAct = baseWallMs + 200_000L
        val alarm = saveTestAlarm(alarmId = 40_022L, nextTriggerTime = tAct, challengeType = "MATH_EASY")
        val fireId = AlarmFireDismissContract.fireId(alarm.id, tAct)
        val (ctrl, svc) = buildService(clockProvider = { Triple(tAct, baseElapsedMs + 200_000L, baseBootCount) })
        try {
            startAlarmAndAwait(svc, alarm.id, tAct, fireId, startId = 1)
            val env = latestEnvelope(alarm.id)
            drainStartedIntents()

            val actIntent = Intent(context, AlarmFiringActivity::class.java).apply {
                putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarm.id)
                putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, tAct)
                putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, fireId)
                putExtra(AlarmService.EXTRA_ALARM_STATE, "FIRING")
                env.writeTo(this)
            }
            val actCtrl = Robolectric.buildActivity(AlarmFiringActivity::class.java, actIntent)
            val act = actCtrl.get()
            act.testCanonicalBridgeProvider = { activeBridge }
            actCtrl.create().start().resume()
            val vm = ViewModelProvider(act)[AlarmFiringViewModel::class.java].apply {
                testCanonicalBridgeProvider = { activeBridge }
                testClockAndBootProvider = { Triple(tAct, baseElapsedMs + 200_000L, baseBootCount) }
                reloadForTesting()
            }
            withTimeout(5_000L) {
                while (!vm.uiState.value.alarmLoaded) {
                    ShadowLooper.idleMainLooper()
                    delay(10L)
                }
            }
            ShadowLooper.idleMainLooper()
            drainStartedIntents()

            vm.submitMathAnswer(true)
            ShadowLooper.idleMainLooper()
            val afterSolve = drainStartedServiceIntents()
            assertTrue(
                "Solving challenge chain must dispatch ACTION_CHALLENGE_UNLOCK",
                afterSolve.any { it.action == AlarmService.ACTION_CHALLENGE_UNLOCK }
            )

            actCtrl.destroy()
            ShadowLooper.idleMainLooper()
            val afterDestroy = drainStartedServiceIntents()
            assertFalse(
                "Solved challenge Activity destroy must NOT dispatch ACTION_CHALLENGE_ATTEMPT_RESUME",
                afterDestroy.any { it.action == AlarmService.ACTION_CHALLENGE_ATTEMPT_RESUME }
            )
        } finally {
            ctrl.destroy()
        }
    }

    @Test
    fun canonicalDismiss_defersSchedulerCleanupUntilCompleted_andCleansQuickByIdentity() = runBlocking {
        // Part A: WakeCheck enabled -> WAKE_CHECK_WAITING -> handleAlarmFired MUST NOT be called yet
        val t0 = baseWallMs
        val alarmWc = saveTestAlarm(alarmId = 40_030L, nextTriggerTime = t0, wakeConfirmEnabled = true)
        val fireWc = AlarmFireDismissContract.fireId(alarmWc.id, t0)
        val schedulerWc = buildRealScheduler()
        val quickWc = spyk(QuickAlarmScheduler(context, alarmRepository))
        val (ctrlWc, svcWc) = buildService(
            clockProvider = { Triple(t0, baseElapsedMs, baseBootCount) },
            schedulerOverride = schedulerWc,
            quickSchedulerOverride = quickWc
        )
        try {
            startAlarmAndAwait(svcWc, alarmWc.id, t0, fireWc, startId = 1)
            val dismissLatch = CompletableDeferred<Unit>()
            svcWc.testOnDismissActionCompletionLatch = dismissLatch
            svcWc.onStartCommand(
                AlarmFireDismissContract.dismissServiceIntent(
                    context = context,
                    alarmId = alarmWc.id,
                    scheduledAt = t0,
                    fireId = fireWc,
                    canonicalEnvelope = latestEnvelope(alarmWc.id)
                ),
                0,
                2
            )
            awaitLatch(dismissLatch)
            val wcSession = sessionRepository.getActiveSessionsForAlarm(alarmWc.id).single()
            assertEquals(AlarmSessionState.WAKE_CHECK_WAITING.name, wcSession.sessionState)
            coVerify(exactly = 0) { schedulerWc.handleAlarmFired(alarmWc.id, t0) }
            assertTrue("One-time alarm must stay enabled during WAKE_CHECK_WAITING", alarmRepository.getById(alarmWc.id)!!.isEnabled)
        } finally {
            ctrlWc.destroy()
        }

        // Part B: Normal without WakeCheck -> COMPLETED -> handleAlarmFired IS called
        clearAllCanonicalTables()
        val t1 = t0 + 50_000L
        val alarmNorm = saveTestAlarm(alarmId = 40_031L, nextTriggerTime = t1, wakeConfirmEnabled = false)
        val fireNorm = AlarmFireDismissContract.fireId(alarmNorm.id, t1)
        val schedulerNorm = buildRealScheduler()
        val (ctrlNorm, svcNorm) = buildService(
            clockProvider = { Triple(t1, baseElapsedMs + 50_000L, baseBootCount) },
            schedulerOverride = schedulerNorm
        )
        try {
            startAlarmAndAwait(svcNorm, alarmNorm.id, t1, fireNorm, startId = 1)
            val envNorm = latestEnvelope(alarmNorm.id)
            val dismissLatch = CompletableDeferred<Unit>()
            svcNorm.testOnDismissActionCompletionLatch = dismissLatch
            svcNorm.onStartCommand(
                AlarmFireDismissContract.dismissServiceIntent(
                    context = context,
                    alarmId = alarmNorm.id,
                    scheduledAt = t1,
                    fireId = fireNorm,
                    canonicalEnvelope = envNorm
                ),
                0,
                2
            )
            awaitLatch(dismissLatch)
            assertEquals(AlarmSessionState.COMPLETED.name, sessionRepository.getSessionById(envNorm.sessionId)!!.sessionState)
            coVerify(exactly = 1) { schedulerNorm.handleAlarmFired(alarmNorm.id, t1) }
            assertFalse("One-time alarm must be disabled when COMPLETED", alarmRepository.getById(alarmNorm.id)!!.isEnabled)
        } finally {
            ctrlNorm.destroy()
        }

        // Part C: Quick alarm -> COMPLETED -> QuickAlarmScheduler.deleteCompletedQuickIfIdentityMatches IS called & deletes DB row
        clearAllCanonicalTables()
        val tQuick = t1 + 50_000L
        val alarmQuick = saveTestAlarm(
            alarmId = 40_032L,
            nextTriggerTime = tQuick,
            kind = Alarm.KIND_QUICK,
            quickTriggerEpochMs = tQuick
        )
        val fireQuick = AlarmFireDismissContract.fireId(alarmQuick.id, tQuick)
        val schedulerQuick = buildRealScheduler()
        val quickSpy = spyk(QuickAlarmScheduler(context, alarmRepository))
        val (ctrlQuick, svcQuick) = buildService(
            clockProvider = { Triple(tQuick, baseElapsedMs + 100_000L, baseBootCount) },
            schedulerOverride = schedulerQuick,
            quickSchedulerOverride = quickSpy
        )
        try {
            startAlarmAndAwait(svcQuick, alarmQuick.id, tQuick, fireQuick, startId = 1)
            val envQuick = latestEnvelope(alarmQuick.id)
            val dismissLatch = CompletableDeferred<Unit>()
            svcQuick.testOnDismissActionCompletionLatch = dismissLatch
            svcQuick.onStartCommand(
                AlarmFireDismissContract.dismissServiceIntent(
                    context = context,
                    alarmId = alarmQuick.id,
                    scheduledAt = tQuick,
                    fireId = fireQuick,
                    canonicalEnvelope = envQuick
                ),
                0,
                2
            )
            awaitLatch(dismissLatch)
            assertEquals(AlarmSessionState.COMPLETED.name, sessionRepository.getSessionById(envQuick.sessionId)!!.sessionState)
            coVerify(exactly = 1) { quickSpy.deleteCompletedQuickIfIdentityMatches(alarmQuick.id, tQuick) }
            assertNull("Completed Quick row must be deleted from alarms table", alarmRepository.getById(alarmQuick.id))
            coVerify(exactly = 0) { schedulerQuick.handleAlarmFired(alarmQuick.id, any()) }
        } finally {
            ctrlQuick.destroy()
        }
    }

    @Test
    fun wakeCheckTimeout_preservesChallengeUnlocked_andViewModelSkipsChallengeOnRefire() = runBlocking {
        val t0 = baseWallMs
        val alarm = saveTestAlarm(
            alarmId = 40_040L,
            nextTriggerTime = t0,
            challengeType = "MATH_MEDIUM",
            wakeConfirmEnabled = true
        )
        val fireId = AlarmFireDismissContract.fireId(alarm.id, t0)
        val (ctrl, svc) = buildService(clockProvider = { Triple(t0, baseElapsedMs, baseBootCount) })
        try {
            startAlarmAndAwait(svc, alarm.id, t0, fireId, startId = 1)

            // Unlock challenge
            val unlockLatch = CompletableDeferred<Unit>()
            svc.testOnChallengeActionCompletionLatch = unlockLatch
            svc.onStartCommand(
                AlarmFireDismissContract.challengeUnlockServiceIntent(
                    context = context,
                    alarmId = alarm.id,
                    scheduledAt = t0,
                    fireId = fireId,
                    canonicalEnvelope = latestEnvelope(alarm.id)
                ),
                0,
                2
            )
            awaitLatch(unlockLatch)

            // Dismiss -> WAKE_CHECK_WAITING (preserves challengeUnlocked = true)
            val envUnlocked = latestEnvelope(alarm.id)
            val dismissLatch = CompletableDeferred<Unit>()
            svc.testOnDismissActionCompletionLatch = dismissLatch
            svc.onStartCommand(
                AlarmFireDismissContract.dismissServiceIntent(
                    context = context,
                    alarmId = alarm.id,
                    scheduledAt = t0,
                    fireId = fireId,
                    canonicalEnvelope = envUnlocked
                ),
                0,
                3
            )
            awaitLatch(dismissLatch)

            val waiting = sessionRepository.getSessionById(envUnlocked.sessionId)!!
            assertEquals(AlarmSessionState.WAKE_CHECK_WAITING.name, waiting.sessionState)
            assertTrue(waiting.challengeUnlocked)

            val checkAt = maxOf(t0 + 300_000L, waiting.refireEpochMs)
            val checkElapsed = baseElapsedMs + (checkAt - t0)
            // Activate WakeCheck -> WAKE_CHECK_ACTIVE
            val activateOut = activeBridge.onActivateWakeCheck(
                BridgeTerminalRequest(
                    sessionId = waiting.sessionId,
                    expectedVersion = waiting.sessionVersion,
                    expectedState = waiting.sessionState,
                    expectedAdmissionKey = waiting.admissionKey,
                    expectedGeneration = waiting.generation,
                    expectedRevision = waiting.revision,
                    nowWallClockMs = checkAt,
                    elapsedRealtimeMs = checkElapsed,
                    bootCount = baseBootCount
                )
            )
            val activeSession = ((activateOut as SessionBridgeOutcome.CanonicalResult).outcome as SessionTransitionOutcome.Success).session
            assertEquals(AlarmSessionState.WAKE_CHECK_ACTIVE.name, activeSession.sessionState)

            // Timeout -> FIRING with challengeUnlocked == true & fgAccumulatedElapsedMs == 0L
            val timeoutAt = checkAt + 65_000L
            val timeoutElapsed = checkElapsed + 65_000L
            val timeoutOut = activeBridge.onWakeCheckTimeout(
                BridgeTerminalRequest(
                    sessionId = activeSession.sessionId,
                    expectedVersion = activeSession.sessionVersion,
                    expectedState = activeSession.sessionState,
                    expectedAdmissionKey = activeSession.admissionKey,
                    expectedGeneration = activeSession.generation,
                    expectedRevision = activeSession.revision,
                    nowWallClockMs = timeoutAt,
                    elapsedRealtimeMs = timeoutElapsed,
                    bootCount = baseBootCount
                )
            )
            val refired = ((timeoutOut as SessionBridgeOutcome.CanonicalResult).outcome as SessionTransitionOutcome.Success).session
            assertEquals(AlarmSessionState.FIRING.name, refired.sessionState)
            assertTrue(refired.challengeUnlocked)
            assertEquals(0L, refired.fgAccumulatedElapsedMs)

            // AlarmFiringViewModel on WakeCheck refire skips challenge (clear prior dismiss UI suppression as ACTION_START_ALARM does on refire)
            AlarmService.clearUiGuardsForTesting()
            AlarmServiceCallbackPolicy.defaultTracker.resetState()
            val lease = (activeBridge.electForegroundOwner(timeoutAt, timeoutElapsed, baseBootCount)
                as LifoForegroundElectionResult.ForegroundOwner).ownerLease
            val vm = AlarmFiringViewModel(
                appContext = context,
                savedStateHandle = SavedStateHandle(
                    mapOf(
                        AlarmScheduler.EXTRA_ALARM_ID to alarm.id,
                        AlarmScheduler.EXTRA_SCHEDULED_AT to refired.canonicalBaseTriggerMs,
                        AlarmScheduler.EXTRA_ALARM_FIRE_ID to refired.fireId,
                        AlarmService.EXTRA_ALARM_STATE to "FIRING",
                        AlarmFireDismissContract.EXTRA_CANONICAL_SESSION_ID to refired.sessionId,
                        AlarmFireDismissContract.EXTRA_CANONICAL_VERSION to refired.sessionVersion,
                        AlarmFireDismissContract.EXTRA_CANONICAL_GENERATION to refired.generation,
                        AlarmFireDismissContract.EXTRA_CANONICAL_REVISION to refired.revision,
                        AlarmFireDismissContract.EXTRA_CANONICAL_OCCURRENCE_KEY to refired.occurrenceKey,
                        AlarmFireDismissContract.EXTRA_CANONICAL_OWNER_EPOCH to lease.ownerEpoch,
                        AlarmFireDismissContract.EXTRA_CANONICAL_LEASE_WATERMARK to lease.observedSequenceWatermark,
                        AlarmFireDismissContract.EXTRA_CANONICAL_LEASE_TOKEN to lease.bridgeInstanceToken
                    )
                ),
                repository = alarmRepository,
                eventRepository = eventRepository,
                preferencesManager = buildPreferencesMock(),
                weatherRepository = mockk(relaxed = true),
                digitalInkChallengeRecognizer = mockk<DigitalInkChallengeRecognizer>(relaxed = true)
            ).apply {
                testCanonicalBridgeProvider = { activeBridge }
                testClockAndBootProvider = { Triple(timeoutAt, timeoutElapsed, baseBootCount) }
                reloadForTesting()
            }
            withTimeout(5_000L) {
                while (!vm.uiState.value.alarmLoaded) {
                    ShadowLooper.idleMainLooper()
                    delay(10L)
                }
            }
            assertNull("WakeCheck refire with challengeUnlocked=true must skip challenge", vm.uiState.value.challenge)
            assertTrue(vm.uiState.value.challengeSolved)
            assertTrue(vm.uiState.value.canDismiss)
        } finally {
            ctrl.destroy()
        }
    }

    @Test
    fun canonicalBootCountZeroOrNegative_rejectedFailClosed_inChallengeLifecycle() = runBlocking {
        val t0 = baseWallMs
        var bootCount = baseBootCount
        val alarm = saveTestAlarm(alarmId = 40_050L, nextTriggerTime = t0, challengeType = "MATH_EASY")
        val fireId = AlarmFireDismissContract.fireId(alarm.id, t0)
        val (ctrl, svc) = buildService(clockProvider = { Triple(t0 + 1_000L, baseElapsedMs + 1_000L, bootCount) })
        try {
            startAlarmAndAwait(svc, alarm.id, t0, fireId, startId = 1)
            val env = latestEnvelope(alarm.id)

            // Corrupt bootCount = 0 -> must reject fail-closed without pausing
            bootCount = 0L
            val latch = CompletableDeferred<Unit>()
            svc.testOnChallengeActionCompletionLatch = latch
            svc.onStartCommand(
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
            awaitLatch(latch)

            val session = sessionRepository.getSessionById(env.sessionId)!!
            assertEquals("RUNNING", session.fgTimerState)
            val incidents = incidentRepository.getRecent(10)
            assertTrue(incidents.any { it.alarmId == alarm.id && it.reasonCode == "CANONICAL_CLOCK_OR_BOOT_INVALID" })
        } finally {
            ctrl.destroy()
        }
    }

    @Test
    fun canonicalAbsoluteTimeout5h_commitsAbsoluteTimeout_evenWhenAutoEndIsZero() = runBlocking {
        val t0 = baseWallMs
        var nowWall = t0
        var nowElapsed = baseElapsedMs
        val alarm = saveTestAlarm(
            alarmId = 40_060L,
            nextTriggerTime = t0,
            snoozeDurationMinutes = 10,
            maxSnoozeCount = 3
        )
        val fireId = AlarmFireDismissContract.fireId(alarm.id, t0)
        val (ctrl, svc) = buildService(
            clockProvider = { Triple(nowWall, nowElapsed, baseBootCount) },
            prefsOverride = buildPreferencesMock(autoSilenceMinutes = 0, repeatMissedAlarms = true)
        )
        try {
            startAlarmAndAwait(svc, alarm.id, t0, fireId, startId = 1)
            val env1 = latestEnvelope(alarm.id)

            // Snooze with custom target 4h 59m 59.95s after start so refire occurs 50ms before 5h absolute cap
            val refireAt = t0 + 17_999_950L
            val snoozeLatch = CompletableDeferred<Unit>()
            svc.testOnSnoozeActionCompletionLatch = snoozeLatch
            svc.onStartCommand(
                AlarmFireDismissContract.snoozeServiceIntent(
                    context = context,
                    alarmId = alarm.id,
                    scheduledAt = t0,
                    fireId = fireId,
                    snoozeAtMillis = refireAt,
                    canonicalEnvelope = env1
                ),
                0,
                2
            )
            awaitLatch(snoozeLatch)

            // Refire 50ms before 5h absolute deadline, then advance past 5h
            nowWall = refireAt
            nowElapsed = baseElapsedMs + 17_999_950L
            refireSnoozeAndAwait(svc, alarm.id, refireAt, fireId, startId = 3)

            nowWall = t0 + 18_000_050L
            nowElapsed = baseElapsedMs + 18_000_050L
            withTimeout(5_000L) {
                while (
                    sessionRepository.getSessionById(env1.sessionId)?.sessionState != AlarmSessionState.COMPLETED.name ||
                    alarmRepository.getById(alarm.id)?.isEnabled != false ||
                    eventRepository.observeRecent(20).first().none {
                        it.alarmId == alarm.id && it.action == AlarmEvent.ACTION_MISSED
                    }
                ) {
                    ShadowLooper.idleMainLooper()
                    delay(20L)
                }
            }
            ShadowLooper.idleMainLooper()

            val completed = sessionRepository.getSessionById(env1.sessionId)!!
            assertEquals(AlarmSessionState.COMPLETED.name, completed.sessionState)
            assertEquals("ABSOLUTE_TIMEOUT", completed.terminalReason)

            val events = eventRepository.observeRecent(20).first()
            val missedEvent = events.single { it.alarmId == alarm.id && it.action == AlarmEvent.ACTION_MISSED }
            assertEquals(t0, missedEvent.scheduledTime)
            assertTrue(missedEvent.scheduledTime != refireAt)
            assertTrue(events.any { it.alarmId == alarm.id && it.action == AlarmEvent.ACTION_SNOOZED && it.scheduledTime == t0 })

            val missedPrefs = context.getSharedPreferences("missed_alarm_state", Context.MODE_PRIVATE)
            assertEquals(-1L, missedPrefs.getLong("last_missed_id", -1L))
        } finally {
            ctrl.destroy()
        }
    }

    @Test
    fun canonicalAutoEndAfterSnoozeRefire_anchorsMissedHistoryAtCanonicalBaseTriggerMs() = runBlocking {
        val t0 = baseWallMs
        var nowWall = t0
        var nowElapsed = baseElapsedMs
        val alarm = saveTestAlarm(
            alarmId = 40_075L,
            nextTriggerTime = t0,
            snoozeDurationMinutes = 5,
            maxSnoozeCount = 3,
            challengeType = "MATH_EASY"
        )
        val fireId = AlarmFireDismissContract.fireId(alarm.id, t0)
        val (ctrl, svc) = buildService(
            clockProvider = { Triple(nowWall, nowElapsed, baseBootCount) },
            prefsOverride = buildPreferencesMock(autoSilenceMinutes = 1, repeatMissedAlarms = false)
        )
        try {
            startAlarmAndAwait(svc, alarm.id, t0, fireId, startId = 1)
            val env1 = latestEnvelope(alarm.id)

            val snoozeLatch = CompletableDeferred<Unit>()
            svc.testOnSnoozeActionCompletionLatch = snoozeLatch
            svc.onStartCommand(
                AlarmFireDismissContract.snoozeServiceIntent(
                    context = context,
                    alarmId = alarm.id,
                    scheduledAt = t0,
                    fireId = fireId,
                    canonicalEnvelope = env1
                ),
                0,
                2
            )
            awaitLatch(snoozeLatch)
            val refireAt = sessionRepository.getSessionById(env1.sessionId)!!.refireEpochMs

            nowWall = refireAt
            nowElapsed += 5 * 60_000L
            val refireFireId = AlarmFireDismissContract.fireId(alarm.id, refireAt)
            refireSnoozeAndAwait(svc, alarm.id, refireAt, refireFireId, startId = 3)

            // Pause at 59_950ms, resume with 50ms remaining, then expire AutoEnd
            nowWall += 59_950L
            nowElapsed += 59_950L
            val pauseLatch = CompletableDeferred<Unit>()
            svc.testOnChallengeActionCompletionLatch = pauseLatch
            svc.onStartCommand(
                AlarmFireDismissContract.challengeAttemptPauseServiceIntent(
                    context = context,
                    alarmId = alarm.id,
                    scheduledAt = refireAt,
                    fireId = refireFireId,
                    canonicalEnvelope = latestEnvelope(alarm.id)
                ),
                0,
                4
            )
            awaitLatch(pauseLatch)

            nowWall += 500L
            nowElapsed += 500L
            val resumeLatch = CompletableDeferred<Unit>()
            svc.testOnChallengeActionCompletionLatch = resumeLatch
            svc.onStartCommand(
                AlarmFireDismissContract.challengeAttemptResumeServiceIntent(
                    context = context,
                    alarmId = alarm.id,
                    scheduledAt = refireAt,
                    fireId = refireFireId,
                    canonicalEnvelope = latestEnvelope(alarm.id)
                ),
                0,
                5
            )
            awaitLatch(resumeLatch)

            nowWall += 1_000L
            nowElapsed += 1_000L
            withTimeout(5_000L) {
                while (
                    sessionRepository.getSessionById(env1.sessionId)?.sessionState != AlarmSessionState.COMPLETED.name ||
                    eventRepository.observeRecent(20).first().none {
                        it.alarmId == alarm.id && it.action == AlarmEvent.ACTION_MISSED
                    }
                ) {
                    ShadowLooper.idleMainLooper()
                    delay(20L)
                }
            }
            ShadowLooper.idleMainLooper()

            val events = eventRepository.observeRecent(20).first().filter { it.alarmId == alarm.id }
            val missedEvent = events.single { it.action == AlarmEvent.ACTION_MISSED }
            assertEquals(t0, missedEvent.scheduledTime)
            assertTrue(missedEvent.scheduledTime != refireAt)
            assertEquals(refireAt, missedEvent.firedAt)
            assertTrue(events.any { it.action == AlarmEvent.ACTION_SNOOZED && it.scheduledTime == t0 })
        } finally {
            ctrl.destroy()
        }
    }

    @Test
    fun F49_pausedChallengeAcrossProcessDeathAndActivityRecreationResumesWithoutUnauthorizedReset() = runBlocking {
        // Part 1: Process death during PAUSED_CHALLENGE -> new Bridge + Service recovery resumes RUNNING keeping accumulated elapsed
        val t0 = baseWallMs
        var nowWall = t0
        var nowElapsed = baseElapsedMs
        val alarm = saveTestAlarm(alarmId = 40_070L, nextTriggerTime = t0, challengeType = "MATH_EASY")
        val fireId = AlarmFireDismissContract.fireId(alarm.id, t0)
        val (ctrl1, svc1) = buildService(
            clockProvider = { Triple(nowWall, nowElapsed, baseBootCount) },
            prefsOverride = buildPreferencesMock(autoSilenceMinutes = 5)
        )
        val sessionId: String
        try {
            startAlarmAndAwait(svc1, alarm.id, t0, fireId, startId = 1)
            val env0 = latestEnvelope(alarm.id)
            sessionId = env0.sessionId

            nowWall += 30_000L
            nowElapsed += 30_000L
            val pauseLatch = CompletableDeferred<Unit>()
            svc1.testOnChallengeActionCompletionLatch = pauseLatch
            svc1.onStartCommand(
                AlarmFireDismissContract.challengeAttemptPauseServiceIntent(
                    context = context,
                    alarmId = alarm.id,
                    scheduledAt = t0,
                    fireId = fireId,
                    canonicalEnvelope = env0
                ),
                0,
                2
            )
            awaitLatch(pauseLatch)
            assertEquals("PAUSED_CHALLENGE", sessionRepository.getSessionById(sessionId)!!.fgTimerState)
            assertEquals(30_000L, sessionRepository.getSessionById(sessionId)!!.fgAccumulatedElapsedMs)
        } finally {
            ctrl1.destroy()
        }

        // Simulate process death: brand new AlarmSessionRuntimeBridge instance + brand new AlarmService instance (same bootCount)
        nowWall += 60_000L
        nowElapsed += 60_000L
        val restartedBridge = AlarmSessionRuntimeBridge(
            authority = activeAuthority,
            repository = sessionRepository,
            transitionEngine = AlarmSessionTransitionEngine(sessionRepository),
            inactiveAdapter = AlarmSessionInactiveAdapter,
            issuedOccurrenceDao = issuedOccurrenceDao,
            durableOperationIntentDao = durableIntentDao,
            alarmDao = db.alarmDao(),
            scheduleAuthorityDao = db.scheduleAuthorityDao()
        )
        val (ctrl2, svc2) = buildService(
            clockProvider = { Triple(nowWall, nowElapsed, baseBootCount) },
            prefsOverride = buildPreferencesMock(autoSilenceMinutes = 5)
        )
        setFieldIfPresent(svc2, "testCanonicalBridgeProvider", { restartedBridge })
        try {
            assertTrue(svc2.recoverCanonicalForegroundState())
            val recovered = sessionRepository.getSessionById(sessionId)!!
            assertEquals("RUNNING", recovered.fgTimerState)
            assertEquals(30_000L, recovered.fgAccumulatedElapsedMs)
            assertEquals(nowElapsed, recovered.fgSegmentStartElapsedMs)
            assertFalse(recovered.challengeUnlocked)
            assertNotNull("Auto-end job must resume after process-death recovery", getAutoSilenceJob(svc2))
        } finally {
            ctrl2.destroy()
        }

        // Part 2: Activity config change (recreate) preserves canonicalChallengePaused without duplicate PAUSE and resumes on final destroy
        clearAllCanonicalTables()
        val tAct = baseWallMs + 300_000L
        val alarmAct = saveTestAlarm(alarmId = 40_071L, nextTriggerTime = tAct, challengeType = "MATH_EASY")
        val fireAct = AlarmFireDismissContract.fireId(alarmAct.id, tAct)
        val (ctrl3, svc3) = buildService(clockProvider = { Triple(tAct, baseElapsedMs + 300_000L, baseBootCount) })
        try {
            startAlarmAndAwait(svc3, alarmAct.id, tAct, fireAct, startId = 1)
            val envAct = latestEnvelope(alarmAct.id)
            drainStartedIntents()

            val actIntent = Intent(context, AlarmFiringActivity::class.java).apply {
                putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarmAct.id)
                putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, tAct)
                putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, fireAct)
                putExtra(AlarmService.EXTRA_ALARM_STATE, "FIRING")
                envAct.writeTo(this)
            }
            val actCtrl = Robolectric.buildActivity(AlarmFiringActivity::class.java, actIntent)
            val act = actCtrl.get()
            act.testCanonicalBridgeProvider = { activeBridge }
            actCtrl.create().start().resume()
            val vm = ViewModelProvider(act)[AlarmFiringViewModel::class.java].apply {
                testCanonicalBridgeProvider = { activeBridge }
                testClockAndBootProvider = { Triple(tAct, baseElapsedMs + 300_000L, baseBootCount) }
                reloadForTesting()
            }
            withTimeout(5_000L) {
                while (!vm.uiState.value.alarmLoaded) {
                    ShadowLooper.idleMainLooper()
                    delay(10L)
                }
            }
            ShadowLooper.idleMainLooper()
            val beforeRecreate = drainStartedServiceIntents()
            assertEquals(1, beforeRecreate.count { it.action == AlarmService.ACTION_CHALLENGE_ATTEMPT_PAUSE })

            // Simulate configuration change saveInstanceState -> destroy -> create(savedState) in same process
            val savedState = android.os.Bundle()
            actCtrl.saveInstanceState(savedState)
            act.testIsChangingConfigurationsOverride = true
            actCtrl.pause().stop().destroy()
            ShadowLooper.idleMainLooper()
            val duringDestroyForConfigChange = drainStartedServiceIntents()
            assertFalse(
                "Config change destroy must NOT dispatch RESUME",
                duringDestroyForConfigChange.any { it.action == AlarmService.ACTION_CHALLENGE_ATTEMPT_RESUME }
            )

            val actCtrl2 = Robolectric.buildActivity(AlarmFiringActivity::class.java, actIntent)
            val act2 = actCtrl2.get()
            act2.testCanonicalBridgeProvider = { activeBridge }
            actCtrl2.create(savedState).start().resume()
            val vm2 = ViewModelProvider(act2)[AlarmFiringViewModel::class.java].apply {
                testCanonicalBridgeProvider = { activeBridge }
                testClockAndBootProvider = { Triple(tAct, baseElapsedMs + 300_000L, baseBootCount) }
                reloadForTesting()
            }
            withTimeout(5_000L) {
                while (!vm2.uiState.value.alarmLoaded) {
                    ShadowLooper.idleMainLooper()
                    delay(10L)
                }
            }
            ShadowLooper.idleMainLooper()
            val duringRecreate = drainStartedServiceIntents()
            assertFalse(
                "Config change recreate must NOT dispatch RESUME",
                duringRecreate.any { it.action == AlarmService.ACTION_CHALLENGE_ATTEMPT_RESUME }
            )
            assertFalse(
                "Config change recreate must NOT duplicate PAUSE",
                duringRecreate.any { it.action == AlarmService.ACTION_CHALLENGE_ATTEMPT_PAUSE }
            )

            // Final destroy without solving MUST dispatch RESUME
            actCtrl2.destroy()
            ShadowLooper.idleMainLooper()
            val afterFinalDestroy = drainStartedServiceIntents()
            assertTrue(
                "Final destroy after recreate must still dispatch ACTION_CHALLENGE_ATTEMPT_RESUME",
                afterFinalDestroy.any { it.action == AlarmService.ACTION_CHALLENGE_ATTEMPT_RESUME }
            )

            // Part 3: Process-death savedState (stale process token) does NOT carry over stale paused flag -> re-arms PAUSE cleanly
            savedState.putString("acx_process_instance_token", "dead-process-token")
            val actCtrl3 = Robolectric.buildActivity(AlarmFiringActivity::class.java, actIntent)
            val act3 = actCtrl3.get()
            act3.testCanonicalBridgeProvider = { activeBridge }
            actCtrl3.create(savedState).start().resume()
            val vm3 = ViewModelProvider(act3)[AlarmFiringViewModel::class.java].apply {
                testCanonicalBridgeProvider = { activeBridge }
                testClockAndBootProvider = { Triple(tAct, baseElapsedMs + 300_000L, baseBootCount) }
                reloadForTesting()
            }
            withTimeout(5_000L) {
                while (!vm3.uiState.value.alarmLoaded) {
                    ShadowLooper.idleMainLooper()
                    delay(10L)
                }
            }
            ShadowLooper.idleMainLooper()
            val afterProcessDeathRecreate = drainStartedServiceIntents()
            assertTrue(
                "Process-death recreation with stale process token must re-arm PAUSE",
                afterProcessDeathRecreate.any { it.action == AlarmService.ACTION_CHALLENGE_ATTEMPT_PAUSE }
            )
            actCtrl3.destroy()
            Unit
        } finally {
            ctrl3.destroy()
        }
    }

    @Test
    fun F50_quickCompletedIdentityMismatchPreservesNewerQuickAndRecordsIncident() = runBlocking {
        val tQuick1 = baseWallMs
        val tQuick2 = tQuick1 + 120_000L
        val alarmQuick = saveTestAlarm(
            alarmId = 40_072L,
            nextTriggerTime = tQuick1,
            kind = Alarm.KIND_QUICK,
            quickTriggerEpochMs = tQuick1
        )
        val fireQuick = AlarmFireDismissContract.fireId(alarmQuick.id, tQuick1)
        val quickSpy = spyk(QuickAlarmScheduler(context, alarmRepository))
        val (ctrl, svc) = buildService(
            clockProvider = { Triple(tQuick1, baseElapsedMs, baseBootCount) },
            quickSchedulerOverride = quickSpy
        )
        try {
            startAlarmAndAwait(svc, alarmQuick.id, tQuick1, fireQuick, startId = 1)
            val env = latestEnvelope(alarmQuick.id)

            // F57 Active Definition Lock blocks mutating alarmQuick while FIRING.
            // Once terminal dismiss commits COMPLETED, F57 unlocks; simulate re-scheduling the
            // same alarmId with newer Quick identity (tQuick2) after OS cancel and before
            // identity-checked DB deletion.
            quickSpy.onAfterCleanupOsCancelForTesting = { id, _ ->
                if (id == alarmQuick.id) {
                    alarmRepository.save(alarmQuick.copy(quickTriggerEpochMs = tQuick2, nextTriggerTime = tQuick2))
                }
            }

            val dismissLatch = CompletableDeferred<Unit>()
            svc.testOnDismissActionCompletionLatch = dismissLatch
            svc.onStartCommand(
                AlarmFireDismissContract.dismissServiceIntent(
                    context = context,
                    alarmId = alarmQuick.id,
                    scheduledAt = tQuick1,
                    fireId = fireQuick,
                    canonicalEnvelope = env
                ),
                0,
                2
            )
            awaitLatch(dismissLatch)

            coVerify(exactly = 1) { quickSpy.deleteCompletedQuickIfIdentityMatches(alarmQuick.id, tQuick1) }
            val preserved = alarmRepository.getById(alarmQuick.id)
            assertNotNull("Newer Quick identity must NOT be deleted by stale COMPLETED cleanup", preserved)
            assertEquals(tQuick2, preserved?.quickTriggerEpochMs)

            val incidents = incidentRepository.getRecent(10)
            assertTrue(incidents.any { it.alarmId == alarmQuick.id && it.reasonCode == "QUICK_COMPLETED_CLEANUP_FAILED" })
        } finally {
            quickSpy.onAfterCleanupOsCancelForTesting = null
            ctrl.destroy()
        }
    }

    @Test
    fun F43_promotionAfterTerminalActionAnchorsAtPromotionClock() = runBlocking {
        val tA = baseWallMs
        val tB = tA + 10_000L
        var nowWall = tA
        var nowElapsed = baseElapsedMs
        val alarmA = saveTestAlarm(alarmId = 40_073L, nextTriggerTime = tA)
        val alarmB = saveTestAlarm(alarmId = 40_074L, nextTriggerTime = tB)
        val fireA = AlarmFireDismissContract.fireId(alarmA.id, tA)
        val fireB = AlarmFireDismissContract.fireId(alarmB.id, tB)
        val (ctrl, svc) = buildService(clockProvider = { Triple(nowWall, nowElapsed, baseBootCount) })
        try {
            startAlarmAndAwait(svc, alarmA.id, tA, fireA, startId = 1)
            nowWall = tB
            nowElapsed = baseElapsedMs + 10_000L
            startAlarmAndAwait(svc, alarmB.id, tB, fireB, startId = 2)
            val envB = latestEnvelope(alarmB.id)

            // Advance clock inside promotion hook (simulating cleanup latency before LIFO promotion)
            val ePromo = baseElapsedMs + 60_000L
            setFieldIfPresent(svc, "testBeforeLifoPromotionHook", suspend {
                nowWall = tB + 50_000L
                nowElapsed = ePromo
            })

            val dismissLatch = CompletableDeferred<Unit>()
            svc.testOnDismissActionCompletionLatch = dismissLatch
            svc.onStartCommand(
                AlarmFireDismissContract.dismissServiceIntent(
                    context = context,
                    alarmId = alarmB.id,
                    scheduledAt = tB,
                    fireId = fireB,
                    canonicalEnvelope = envB
                ),
                0,
                3
            )
            awaitLatch(dismissLatch)

            val promotedA = sessionRepository.getActiveSessionsForAlarm(alarmA.id).single()
            assertEquals("RUNNING", promotedA.fgTimerState)
            assertEquals(10_000L, promotedA.fgAccumulatedElapsedMs)
            assertEquals("Promoted session must anchor at promotion clock, not stale pre-hook clock", ePromo, promotedA.fgSegmentStartElapsedMs)
        } finally {
            setFieldIfPresent(svc, "testBeforeLifoPromotionHook", null)
            ctrl.destroy()
        }
    }
}
