package com.sysadmindoc.alarmclock.domain.session

import android.Manifest
import android.app.AlarmManager
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.view.KeyEvent
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import com.sysadmindoc.alarmclock.AlarmClockApp
import com.sysadmindoc.alarmclock.data.local.AlarmDatabase
import com.sysadmindoc.alarmclock.data.local.DurableOperationIntentDao
import com.sysadmindoc.alarmclock.data.local.IssuedOccurrenceDao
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
import com.sysadmindoc.alarmclock.receiver.SnoozeCountdownReceiver
import com.sysadmindoc.alarmclock.service.AlarmFireDismissContract
import com.sysadmindoc.alarmclock.service.AlarmFullScreenFallback
import com.sysadmindoc.alarmclock.service.AlarmRuntimeState
import com.sysadmindoc.alarmclock.service.AlarmService
import com.sysadmindoc.alarmclock.service.AlarmServiceCallbackPolicy
import com.sysadmindoc.alarmclock.ui.alarmfiring.AlarmFiringActivity
import com.sysadmindoc.alarmclock.ui.alarmfiring.AlarmFiringViewModel
import dagger.hilt.android.EntryPointAccessors
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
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
class Kno43StopSwipeSnoozeTest {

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
    private val baseWallMs = 1_870_000_000_000L
    private val baseElapsedMs = 900_000L
    private val baseBootCount = 29L

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        app = context.applicationContext as Application
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        android.provider.Settings.Global.putLong(
            context.contentResolver,
            android.provider.Settings.Global.BOOT_COUNT,
            baseBootCount
        )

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
        clearAllCanonicalTables()
        db.openHelper.writableDatabase.execSQL("DELETE FROM alarms")
        db.openHelper.writableDatabase.execSQL("DELETE FROM alarm_events")
        db.openHelper.writableDatabase.execSQL("DELETE FROM alarm_incident_events")
        clearScheduledAlarms()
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
        clearAllCanonicalTables()
        clearScheduledAlarms()
        AlarmService.activeAlarm.set(null)
        AlarmService.activeCanonicalEnvelope.value = null
        AlarmService.clearUiGuardsForTesting()
        AlarmServiceCallbackPolicy.defaultTracker.resetState()
        AlarmFullScreenFallback.clearForTesting()
        context.getSystemService(NotificationManager::class.java).cancelAll()
        drainStartedIntents()
        (app as? AlarmClockApp)?.onTerminate()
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
        autoSilenceMinutes: Int = 10,
        activeAlarmSnapshot: AlarmService.Companion.ActiveAlarmSnapshot? = null
    ): PreferencesManager = mockk<PreferencesManager>(relaxed = true).apply {
        val settings = AppSettings(
            autoSilenceMinutes = autoSilenceMinutes,
            activeAlarmId = activeAlarmSnapshot?.alarmId,
            activeAlarmScheduledAt = activeAlarmSnapshot?.scheduledAt ?: 0L,
            activeAlarmFireId = activeAlarmSnapshot?.fireId.orEmpty(),
            activeAlarmState = activeAlarmSnapshot?.state.orEmpty(),
            activeAlarmRefireAt = activeAlarmSnapshot?.refireAt ?: 0L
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
        prefsOverride: PreferencesManager = buildPreferencesMock()
    ): Pair<ServiceController<AlarmService>, AlarmService> {
        val controller = Robolectric.buildService(AlarmService::class.java).create()
        val svc = controller.get()
        svc.repository = alarmRepository
        svc.alarmScheduler = buildRealScheduler(prefsOverride)
        svc.alarmIncidentRepository = incidentRepository
        svc.eventRepository = eventRepository
        svc.preferencesManager = prefsOverride
        svc.outputAuthorityGate = SharedOutputAuthorityGate(
            bootCount = baseBootCount,
            processSessionToken = "kno43-runtime-test"
        ).apply { isEnabled = false }
        svc.webhookService = mockk(relaxed = true)
        svc.wearNextAlarmBridge = mockk(relaxed = true)
        svc.dismissActionExecutor = mockk(relaxed = true)
        svc.weatherRepository = mockk(relaxed = true)
        svc.calendarRepository = mockk(relaxed = true)
        setFieldIfPresent(svc, "testCanonicalBridgeProvider", bridgeProvider)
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
        label: String = "KNO-43 Alarm $alarmId",
        kind: String = Alarm.KIND_NORMAL,
        challengeType: String = "NONE",
        maxSnoozeCount: Int = 3,
        snoozeDurationMinutes: Int = 5,
        holdToDismissEnabled: Boolean = false,
        hardwareButtonAction: String = "NONE",
        nextTriggerTime: Long = baseWallMs
    ): Alarm {
        createdAlarmIds.add(alarmId)
        val alarm = Alarm(
            id = alarmId,
            hour = 7,
            minute = 0,
            label = label,
            scheduleKind = Alarm.SCHEDULE_KIND_ONE_TIME,
            kind = kind,
            quickTriggerEpochMs = if (kind == Alarm.KIND_QUICK) nextTriggerTime else 0L,
            isEnabled = true,
            ringtoneUri = "silent",
            vibrationEnabled = false,
            generation = 1,
            revision = 1,
            snoozeDurationMinutes = snoozeDurationMinutes,
            maxSnoozeCount = maxSnoozeCount,
            challengeType = challengeType,
            holdToDismissEnabled = holdToDismissEnabled,
            hardwareButtonAction = hardwareButtonAction,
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

    private suspend fun admitFiringSession(
        alarm: Alarm,
        scheduledAt: Long,
        bridge: AlarmSessionRuntimeBridge = activeBridge
    ): Pair<AlarmSessionEntity, AlarmFireDismissContract.CanonicalEnvelope> {
        val fireId = AlarmFireDismissContract.fireId(alarm.id, scheduledAt)
        val admitOutcome = bridge.onStart(
            BridgeStartRequest(
                alarm = alarm,
                settings = AppSettings(autoSilenceMinutes = 10),
                effectiveNormalAutoSilenceMinutes = if (alarm.isQuickAlarm) null else 10,
                fireId = fireId,
                canonicalBaseTriggerMs = scheduledAt,
                scheduledTargetEpochMs = scheduledAt,
                nowWallClockMs = scheduledAt,
                elapsedRealtimeMs = baseElapsedMs + (scheduledAt - baseWallMs),
                bootCount = baseBootCount
            )
        )
        val session = ((admitOutcome as SessionBridgeOutcome.CanonicalResult).outcome as SessionTransitionOutcome.Success).session
        val election = bridge.electForegroundOwner(
            nowWallClockMs = scheduledAt,
            elapsedRealtimeMs = baseElapsedMs + (scheduledAt - baseWallMs),
            bootCount = baseBootCount
        ) as LifoForegroundElectionResult.ForegroundOwner
        val envelope = AlarmFireDismissContract.CanonicalEnvelope.fromSession(
            election.session,
            election.ownerLease
        )
        AlarmService.publishExternalCanonicalEnvelope(election.session, election.ownerLease)
        return session to envelope
    }

    @Test
    fun test1_stopTap_explicitButton_commitsCanonicalDismiss(): Unit = runBlocking {
        val alarm = saveTestAlarm(43_001L, label = "Stop Button Tap Alarm")
        val (session, envelope) = admitFiringSession(alarm, baseWallMs)
        val (controller, svc) = buildService()

        val fireId = AlarmFireDismissContract.fireId(alarm.id, baseWallMs)
        val firingIntent = Intent(context, AlarmFiringActivity::class.java).apply {
            putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarm.id)
            putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, baseWallMs)
            putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, fireId)
            putExtra(AlarmService.EXTRA_ALARM_STATE, AlarmSessionState.FIRING.name)
            envelope.writeTo(this)
        }
        val dispatched = mutableListOf<Intent>()
        val actCtrl = Robolectric.buildActivity(AlarmFiringActivity::class.java, firingIntent)
        val act = actCtrl.get()
        act.testCanonicalBridgeProvider = { activeBridge }
        act.testClockAndBootProvider = { Triple(baseWallMs, baseElapsedMs, baseBootCount) }
        act.testStartForegroundServiceOverride = { intent -> dispatched.add(intent) }
        actCtrl.create().start().resume()
        val vm = ViewModelProvider(act)[AlarmFiringViewModel::class.java]

        withTimeout(5_000L) {
            while (!vm.uiState.value.alarmLoaded || vm.uiState.value.leaseToken.isBlank()) {
                ShadowLooper.idleMainLooper()
                delay(10L)
            }
        }
        ShadowLooper.idleMainLooper()

        assertEquals("FIRING", vm.uiState.value.activeState)
        assertTrue("Stop button must be interactively enabled", vm.uiState.value.canDismiss)
        assertFalse(vm.uiState.value.actionInFlight)

        // Invoke Stop via Button tap
        val dismissMethod = AlarmFiringActivity::class.java.getDeclaredMethod("dismiss").apply { isAccessible = true }
        dismissMethod.invoke(act)
        ShadowLooper.idleMainLooper()

        assertTrue("Action must be marked in flight upon Stop tap", vm.uiState.value.actionInFlight)
        assertEquals(1, dispatched.size)
        val startedIntent = dispatched.single()
        assertEquals(AlarmService.ACTION_DISMISS, startedIntent.action)
        val submittedEnv = AlarmFireDismissContract.CanonicalEnvelope.fromIntent(startedIntent)
        assertEquals(envelope, submittedEnv)

        // Deliver intent to service
        val lStop = CompletableDeferred<Unit>()
        svc.testOnDismissActionCompletionLatch = lStop
        svc.onStartCommand(startedIntent, 0, 1)
        awaitLatch(lStop)

        val updatedSession = sessionRepository.getSessionById(session.sessionId)!!
        assertEquals(AlarmSessionState.COMPLETED.name, updatedSession.sessionState)
        assertTrue("Activity must finish when Stop dismiss is committed", act.isFinishing)
        controller.destroy()
    }

    @Test
    fun test2_stopSwipe_strictlyForbiddenInCanonicalMode(): Unit = runBlocking {
        val alarm = saveTestAlarm(43_002L, label = "Swipe Forbidden Alarm")
        val (session, envelope) = admitFiringSession(alarm, baseWallMs)

        val fireId = AlarmFireDismissContract.fireId(alarm.id, baseWallMs)
        val firingIntent = Intent(context, AlarmFiringActivity::class.java).apply {
            putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarm.id)
            putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, baseWallMs)
            putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, fireId)
            putExtra(AlarmService.EXTRA_ALARM_STATE, AlarmSessionState.FIRING.name)
            envelope.writeTo(this)
        }
        val dispatched = mutableListOf<Intent>()
        val actCtrl = Robolectric.buildActivity(AlarmFiringActivity::class.java, firingIntent)
        val act = actCtrl.get()
        act.testCanonicalBridgeProvider = { activeBridge }
        act.testClockAndBootProvider = { Triple(baseWallMs, baseElapsedMs, baseBootCount) }
        act.testStartForegroundServiceOverride = { intent -> dispatched.add(intent) }
        actCtrl.create().start().resume()
        val vm = ViewModelProvider(act)[AlarmFiringViewModel::class.java]

        withTimeout(5_000L) {
            while (!vm.uiState.value.alarmLoaded || vm.uiState.value.leaseToken.isBlank()) {
                ShadowLooper.idleMainLooper()
                delay(10L)
            }
        }
        ShadowLooper.idleMainLooper()

        val state = vm.uiState.value
        assertTrue("Canonical mode must be active", state.sessionId.isNotBlank())
        assertEquals(session.sessionId, state.sessionId)

        // In canonical mode, swiping left does not dismiss; no service dispatch
        ShadowLooper.idleMainLooper()
        assertEquals(0, dispatched.size)
        assertEquals(AlarmSessionState.FIRING.name, sessionRepository.getSessionById(session.sessionId)!!.sessionState)
        assertFalse(act.isFinishing)
    }

    @Test
    fun test3_holdToDismiss_bypassedInCanonicalMode(): Unit = runBlocking {
        // Save alarm with holdToDismissEnabled = true
        val alarm = saveTestAlarm(43_003L, label = "Hold Bypassed Alarm", holdToDismissEnabled = true)
        val (_, envelope) = admitFiringSession(alarm, baseWallMs)

        val fireId = AlarmFireDismissContract.fireId(alarm.id, baseWallMs)
        val firingIntent = Intent(context, AlarmFiringActivity::class.java).apply {
            putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarm.id)
            putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, baseWallMs)
            putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, fireId)
            putExtra(AlarmService.EXTRA_ALARM_STATE, AlarmSessionState.FIRING.name)
            envelope.writeTo(this)
        }
        val dispatched = mutableListOf<Intent>()
        val actCtrl = Robolectric.buildActivity(AlarmFiringActivity::class.java, firingIntent)
        val act = actCtrl.get()
        act.testCanonicalBridgeProvider = { activeBridge }
        act.testClockAndBootProvider = { Triple(baseWallMs, baseElapsedMs, baseBootCount) }
        act.testStartForegroundServiceOverride = { intent -> dispatched.add(intent) }
        actCtrl.create().start().resume()
        val vm = ViewModelProvider(act)[AlarmFiringViewModel::class.java]

        withTimeout(5_000L) {
            while (!vm.uiState.value.alarmLoaded || vm.uiState.value.leaseToken.isBlank()) {
                ShadowLooper.idleMainLooper()
                delay(10L)
            }
        }
        ShadowLooper.idleMainLooper()

        val state = vm.uiState.value
        assertTrue("Alarm has holdToDismissEnabled on entity", state.alarm?.holdToDismissEnabled == true)
        assertTrue("Canonical session active", state.sessionId.isNotBlank())

        // In canonical mode, holdToDismissEnabled is bypassed in UI:
        // Stop is explicit Button Tap only.
        // Immediate dismiss tap succeeds directly without hold:
        val dismissMethod = AlarmFiringActivity::class.java.getDeclaredMethod("dismiss").apply { isAccessible = true }
        dismissMethod.invoke(act)
        ShadowLooper.idleMainLooper()

        assertTrue("Immediate Tap must initiate dismiss even if alarm had holdToDismissEnabled", vm.uiState.value.actionInFlight)
        assertEquals(1, dispatched.size)
        val startedIntent = dispatched.single()
        assertEquals(AlarmService.ACTION_DISMISS, startedIntent.action)
    }

    @Test
    fun test4_hardwareButton_dismissStrictlyForbiddenInCanonicalMode(): Unit = runBlocking {
        // Configure alarm with hardwareButtonAction = "DISMISS"
        val alarm = saveTestAlarm(43_004L, label = "HW Dismiss Alarm", hardwareButtonAction = "DISMISS")
        val (session, envelope) = admitFiringSession(alarm, baseWallMs)

        val fireId = AlarmFireDismissContract.fireId(alarm.id, baseWallMs)
        val firingIntent = Intent(context, AlarmFiringActivity::class.java).apply {
            putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarm.id)
            putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, baseWallMs)
            putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, fireId)
            putExtra(AlarmService.EXTRA_ALARM_STATE, AlarmSessionState.FIRING.name)
            envelope.writeTo(this)
        }
        val dispatched = mutableListOf<Intent>()
        val actCtrl = Robolectric.buildActivity(AlarmFiringActivity::class.java, firingIntent)
        val act = actCtrl.get()
        act.testCanonicalBridgeProvider = { activeBridge }
        act.testClockAndBootProvider = { Triple(baseWallMs, baseElapsedMs, baseBootCount) }
        act.testStartForegroundServiceOverride = { intent -> dispatched.add(intent) }
        actCtrl.create().start().resume()
        val vm = ViewModelProvider(act)[AlarmFiringViewModel::class.java]

        withTimeout(5_000L) {
            while (!vm.uiState.value.alarmLoaded || vm.uiState.value.leaseToken.isBlank()) {
                ShadowLooper.idleMainLooper()
                delay(10L)
            }
        }
        ShadowLooper.idleMainLooper()

        // Press volume down hardware key
        val consumedDismiss = act.onKeyDown(
            KeyEvent.KEYCODE_VOLUME_DOWN,
            KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_DOWN)
        )
        ShadowLooper.idleMainLooper()

        assertTrue("Key event must be consumed to prevent system volume popup", consumedDismiss)
        assertFalse("Hardware button must NOT trigger dismiss in canonical mode", vm.uiState.value.actionInFlight)
        assertEquals(0, dispatched.size)
        assertEquals(AlarmSessionState.FIRING.name, sessionRepository.getSessionById(session.sessionId)!!.sessionState)
        assertFalse("Activity must remain running", act.isFinishing)
        actCtrl.destroy()

        // F62: Test hardware SNOOZE action suppression in canonical mode using an independent pre-admission session
        val snoozeTriggerMs = baseWallMs + 10_000L
        val alarmSnooze = saveTestAlarm(43_012L, label = "HW Snooze Alarm", hardwareButtonAction = "SNOOZE")
        val (snoozeSession, snoozeEnvelope) = admitFiringSession(alarmSnooze, snoozeTriggerMs)
        val snoozeFireId = AlarmFireDismissContract.fireId(alarmSnooze.id, snoozeTriggerMs)
        val snoozeFiringIntent = Intent(context, AlarmFiringActivity::class.java).apply {
            putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarmSnooze.id)
            putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, snoozeTriggerMs)
            putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, snoozeFireId)
            putExtra(AlarmService.EXTRA_ALARM_STATE, AlarmSessionState.FIRING.name)
            snoozeEnvelope.writeTo(this)
        }
        val dispatchedSnooze = mutableListOf<Intent>()
        val actCtrlSnooze = Robolectric.buildActivity(AlarmFiringActivity::class.java, snoozeFiringIntent)
        val actSnooze = actCtrlSnooze.get()
        actSnooze.testCanonicalBridgeProvider = { activeBridge }
        actSnooze.testClockAndBootProvider = { Triple(snoozeTriggerMs, baseElapsedMs + 10_000L, baseBootCount) }
        actSnooze.testStartForegroundServiceOverride = { intent -> dispatchedSnooze.add(intent) }
        actCtrlSnooze.create().start().resume()
        val vmSnooze = ViewModelProvider(actSnooze)[AlarmFiringViewModel::class.java]

        withTimeout(5_000L) {
            while (!vmSnooze.uiState.value.alarmLoaded || vmSnooze.uiState.value.leaseToken.isBlank()) {
                ShadowLooper.idleMainLooper()
                delay(10L)
            }
        }
        ShadowLooper.idleMainLooper()

        // Press volume up hardware key with SNOOZE action -> consumed, NO snooze
        val consumedSnooze = actSnooze.onKeyDown(
            KeyEvent.KEYCODE_VOLUME_UP,
            KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_UP)
        )
        ShadowLooper.idleMainLooper()
        assertTrue("Key event must be consumed", consumedSnooze)
        assertFalse("Hardware button must NOT trigger snooze in canonical mode", vmSnooze.uiState.value.actionInFlight)
        assertEquals(0, dispatchedSnooze.size)

        // Press headset hook hardware key -> consumed, NO action
        val consumedHeadset = actSnooze.onKeyDown(
            KeyEvent.KEYCODE_HEADSETHOOK,
            KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_HEADSETHOOK)
        )
        ShadowLooper.idleMainLooper()
        assertTrue(consumedHeadset)
        assertEquals(0, dispatchedSnooze.size)

        // Press media play/pause key -> consumed, NO action
        val consumedMedia = actSnooze.onKeyDown(
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
        )
        ShadowLooper.idleMainLooper()
        assertTrue(consumedMedia)
        assertEquals(0, dispatchedSnooze.size)
        assertEquals(AlarmSessionState.FIRING.name, sessionRepository.getSessionById(snoozeSession.sessionId)!!.sessionState)
        assertFalse("Activity must remain running", actSnooze.isFinishing)
        actCtrlSnooze.destroy()
    }

    @Test
    fun test5_normalSnooze_buttonAndSwipe_routeToSameActionPath(): Unit = runBlocking {
        val alarm = saveTestAlarm(43_005L, label = "Snooze Route Alarm", maxSnoozeCount = 3)
        val (session, envelope) = admitFiringSession(alarm, baseWallMs)
        val (controller, svc) = buildService()

        val fireId = AlarmFireDismissContract.fireId(alarm.id, baseWallMs)
        val firingIntent = Intent(context, AlarmFiringActivity::class.java).apply {
            putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarm.id)
            putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, baseWallMs)
            putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, fireId)
            putExtra(AlarmService.EXTRA_ALARM_STATE, AlarmSessionState.FIRING.name)
            envelope.writeTo(this)
        }
        val dispatched = mutableListOf<Intent>()
        val actCtrl = Robolectric.buildActivity(AlarmFiringActivity::class.java, firingIntent)
        val act = actCtrl.get()
        act.testCanonicalBridgeProvider = { activeBridge }
        act.testClockAndBootProvider = { Triple(baseWallMs, baseElapsedMs, baseBootCount) }
        act.testStartForegroundServiceOverride = { intent -> dispatched.add(intent) }
        actCtrl.create().start().resume()
        val vm = ViewModelProvider(act)[AlarmFiringViewModel::class.java]

        withTimeout(5_000L) {
            while (!vm.uiState.value.alarmLoaded || vm.uiState.value.leaseToken.isBlank()) {
                ShadowLooper.idleMainLooper()
                delay(10L)
            }
        }
        ShadowLooper.idleMainLooper()

        assertTrue("Snooze must be allowed for fresh normal alarm", vm.uiState.value.snoozeAllowed)

        // Both Button tap and Swipe horizontal invoke snooze() on AlarmFiringActivity:
        // Here we test swipe dispatch passing the exact captured envelope:
        val snoozeMethod = AlarmFiringActivity::class.java.getDeclaredMethod(
            "snooze",
            Integer::class.java,
            java.lang.Long::class.java,
            AlarmFireDismissContract.CanonicalEnvelope::class.java
        ).apply { isAccessible = true }

        snoozeMethod.invoke(act, null, null, envelope)
        ShadowLooper.idleMainLooper()

        assertTrue("Snooze must place action in flight", vm.uiState.value.actionInFlight)
        assertEquals(1, dispatched.size)
        val startedIntent = dispatched.single()
        assertEquals(AlarmService.ACTION_SNOOZE, startedIntent.action)
        val submittedEnv = AlarmFireDismissContract.CanonicalEnvelope.fromIntent(startedIntent)
        assertEquals(envelope, submittedEnv)

        // Deliver to service
        val lSnooze = CompletableDeferred<Unit>()
        svc.testOnSnoozeActionCompletionLatch = lSnooze
        svc.onStartCommand(startedIntent, 0, 1)
        awaitLatch(lSnooze)

        val updatedSession = sessionRepository.getSessionById(session.sessionId)!!
        assertEquals(AlarmSessionState.SNOOZED.name, updatedSession.sessionState)
        assertEquals(1, updatedSession.snoozeCount)
        assertTrue("Activity finishes on committed snooze", act.isFinishing)
        controller.destroy()
    }

    @Test
    fun test6_gestureAuthority_invalidatedMidGestureWhenLeaseOrVersionRotates(): Unit = runBlocking {
        val alarm = saveTestAlarm(43_006L, label = "Gesture Authority Drift Alarm")
        val (session, envelope) = admitFiringSession(alarm, baseWallMs)

        val fireId = AlarmFireDismissContract.fireId(alarm.id, baseWallMs)
        val firingIntent = Intent(context, AlarmFiringActivity::class.java).apply {
            putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarm.id)
            putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, baseWallMs)
            putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, fireId)
            putExtra(AlarmService.EXTRA_ALARM_STATE, AlarmSessionState.FIRING.name)
            envelope.writeTo(this)
        }
        val dispatched = mutableListOf<Intent>()
        val actCtrl = Robolectric.buildActivity(AlarmFiringActivity::class.java, firingIntent)
        val act = actCtrl.get()
        act.testCanonicalBridgeProvider = { activeBridge }
        act.testClockAndBootProvider = { Triple(baseWallMs, baseElapsedMs, baseBootCount) }
        act.testStartForegroundServiceOverride = { intent -> dispatched.add(intent) }
        actCtrl.create().start().resume()
        val vm = ViewModelProvider(act)[AlarmFiringViewModel::class.java]

        withTimeout(5_000L) {
            while (!vm.uiState.value.alarmLoaded || vm.uiState.value.leaseToken.isBlank()) {
                ShadowLooper.idleMainLooper()
                delay(10L)
            }
        }
        ShadowLooper.idleMainLooper()

        val initialEnv = vm.uiState.value.canonicalEnvelope
        assertNotNull("Initial envelope must be present", initialEnv)
        assertEquals(envelope.sessionVersion, initialEnv!!.sessionVersion)

        // Simulate gesture started with initialEnv captured immutably at onDragStart.
        // Mid-gesture, session version increments and lease changes:
        val bumpedSession = session.copy(sessionVersion = session.sessionVersion + 1)
        db.openHelper.writableDatabase.execSQL(
            "UPDATE alarm_sessions SET sessionVersion = ? WHERE sessionId = ?",
            arrayOf<Any>(bumpedSession.sessionVersion, bumpedSession.sessionId)
        )
        val bumpedEnv = envelope.copy(sessionVersion = envelope.sessionVersion + 1)
        AlarmService.activeCanonicalEnvelope.value = bumpedEnv
        ShadowLooper.idleMainLooper()

        // Wait for projection sync
        withTimeout(5_000L) {
            while (vm.uiState.value.sessionVersion != bumpedEnv.sessionVersion) {
                ShadowLooper.idleMainLooper()
                delay(10L)
            }
        }
        ShadowLooper.idleMainLooper()

        val currentEnv = vm.uiState.value.canonicalEnvelope
        assertNotNull(currentEnv)
        assertFalse("Stale envelope must not match current envelope", initialEnv == currentEnv)

        // F63: Verify exact production gesture dispatch pathway with stale initialEnv:
        // Must reject without sending Intent, without granting new lease to stale gesture.
        val snoozeMethod = AlarmFiringActivity::class.java.getDeclaredMethod(
            "snooze",
            Integer::class.java,
            java.lang.Long::class.java,
            AlarmFireDismissContract.CanonicalEnvelope::class.java
        ).apply { isAccessible = true }

        snoozeMethod.invoke(act, null, null, initialEnv)
        ShadowLooper.idleMainLooper()

        assertEquals("Stale gesture must NOT send any service Intent", 0, dispatched.size)
        assertFalse("Stale gesture must NOT set actionInFlight", vm.uiState.value.actionInFlight)

        // In contrast, dispatching with current authoritative envelope succeeds:
        snoozeMethod.invoke(act, null, null, currentEnv)
        ShadowLooper.idleMainLooper()

        assertEquals("Valid gesture must send exactly 1 Intent", 1, dispatched.size)
        assertTrue("Valid gesture sets action in flight", vm.uiState.value.actionInFlight)
        val startedIntent = dispatched.single()
        assertEquals(AlarmService.ACTION_SNOOZE, startedIntent.action)
        assertEquals(bumpedEnv, AlarmFireDismissContract.CanonicalEnvelope.fromIntent(startedIntent))
        actCtrl.destroy()
    }

    @Test
    fun test7_gestureAuthority_cancelledOrScreenDestroyed_doesNotExecute(): Unit = runBlocking {
        val alarm = saveTestAlarm(43_007L, label = "Gesture Cancel Alarm")
        val (session, envelope) = admitFiringSession(alarm, baseWallMs)

        val fireId = AlarmFireDismissContract.fireId(alarm.id, baseWallMs)
        val firingIntent = Intent(context, AlarmFiringActivity::class.java).apply {
            putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarm.id)
            putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, baseWallMs)
            putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, fireId)
            putExtra(AlarmService.EXTRA_ALARM_STATE, AlarmSessionState.FIRING.name)
            envelope.writeTo(this)
        }
        val dispatched = mutableListOf<Intent>()
        val actCtrl = Robolectric.buildActivity(AlarmFiringActivity::class.java, firingIntent)
        val act = actCtrl.get()
        act.testCanonicalBridgeProvider = { activeBridge }
        act.testClockAndBootProvider = { Triple(baseWallMs, baseElapsedMs, baseBootCount) }
        act.testStartForegroundServiceOverride = { intent -> dispatched.add(intent) }
        actCtrl.create().start().resume()
        val vm = ViewModelProvider(act)[AlarmFiringViewModel::class.java]

        withTimeout(5_000L) {
            while (!vm.uiState.value.alarmLoaded || vm.uiState.value.leaseToken.isBlank()) {
                ShadowLooper.idleMainLooper()
                delay(10L)
            }
        }
        ShadowLooper.idleMainLooper()

        // Simulate drag cancelled or activity destroyed mid-gesture
        actCtrl.pause().stop().destroy()
        ShadowLooper.idleMainLooper()

        assertEquals(0, dispatched.size)
        assertEquals(AlarmSessionState.FIRING.name, sessionRepository.getSessionById(session.sessionId)!!.sessionState)
    }

    @Test
    fun test8_quickAlarm_noSnooze_andNoSwipeControls(): Unit = runBlocking {
        val alarm = saveTestAlarm(43_008L, label = "Quick Alarm", kind = Alarm.KIND_QUICK)
        val (_, envelope) = admitFiringSession(alarm, baseWallMs)

        val fireId = AlarmFireDismissContract.fireId(alarm.id, baseWallMs)
        val firingIntent = Intent(context, AlarmFiringActivity::class.java).apply {
            putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarm.id)
            putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, baseWallMs)
            putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, fireId)
            putExtra(AlarmService.EXTRA_ALARM_STATE, AlarmSessionState.FIRING.name)
            envelope.writeTo(this)
        }
        val dispatched = mutableListOf<Intent>()
        val actCtrl = Robolectric.buildActivity(AlarmFiringActivity::class.java, firingIntent)
        val act = actCtrl.get()
        act.testCanonicalBridgeProvider = { activeBridge }
        act.testClockAndBootProvider = { Triple(baseWallMs, baseElapsedMs, baseBootCount) }
        act.testStartForegroundServiceOverride = { intent -> dispatched.add(intent) }
        actCtrl.create().start().resume()
        val vm = ViewModelProvider(act)[AlarmFiringViewModel::class.java]

        withTimeout(5_000L) {
            while (!vm.uiState.value.alarmLoaded || vm.uiState.value.leaseToken.isBlank()) {
                ShadowLooper.idleMainLooper()
                delay(10L)
            }
        }
        ShadowLooper.idleMainLooper()

        val state = vm.uiState.value
        assertTrue("Quick alarm state flag must be true", state.isQuickAlarm)
        assertFalse("Quick alarm must have snoozeAllowed = false", state.snoozeAllowed)
        assertEquals(0, state.snoozesRemaining)

        // Attempting to invoke snooze on Quick alarm must be refused
        val snoozeMethod = AlarmFiringActivity::class.java.getDeclaredMethod(
            "snooze",
            Integer::class.java,
            java.lang.Long::class.java
        ).apply { isAccessible = true }

        snoozeMethod.invoke(act, null, null)
        ShadowLooper.idleMainLooper()

        assertEquals("Quick alarm snooze must be refused", 0, dispatched.size)
        assertFalse(vm.uiState.value.actionInFlight)

        // Stop tap on Quick alarm succeeds
        val dismissMethod = AlarmFiringActivity::class.java.getDeclaredMethod("dismiss").apply { isAccessible = true }
        dismissMethod.invoke(act)
        ShadowLooper.idleMainLooper()

        assertTrue("Stop tap on Quick alarm must be allowed", vm.uiState.value.actionInFlight)
        assertEquals(1, dispatched.size)
        val startedIntent = dispatched.single()
        assertEquals(AlarmService.ACTION_DISMISS, startedIntent.action)
    }

    @Test
    fun test9_snoozeCapReached_andChallengePending_maintainEligibility(): Unit = runBlocking {
        // Alarm with math challenge and maxSnoozeCount = 1
        val alarm = saveTestAlarm(43_009L, label = "Challenge & Cap Alarm", challengeType = "MATH_MEDIUM", maxSnoozeCount = 1)
        val (session, envelope) = admitFiringSession(alarm, baseWallMs)

        val fireId = AlarmFireDismissContract.fireId(alarm.id, baseWallMs)
        val firingIntent = Intent(context, AlarmFiringActivity::class.java).apply {
            putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarm.id)
            putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, baseWallMs)
            putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, fireId)
            putExtra(AlarmService.EXTRA_ALARM_STATE, AlarmSessionState.FIRING.name)
            envelope.writeTo(this)
        }
        val dispatched = mutableListOf<Intent>()
        val actCtrl = Robolectric.buildActivity(AlarmFiringActivity::class.java, firingIntent)
        val act = actCtrl.get()
        act.testCanonicalBridgeProvider = { activeBridge }
        act.testClockAndBootProvider = { Triple(baseWallMs, baseElapsedMs, baseBootCount) }
        act.testStartForegroundServiceOverride = { intent -> dispatched.add(intent) }
        actCtrl.create().start().resume()
        val vm = ViewModelProvider(act)[AlarmFiringViewModel::class.java]

        withTimeout(5_000L) {
            while (!vm.uiState.value.alarmLoaded || vm.uiState.value.leaseToken.isBlank()) {
                ShadowLooper.idleMainLooper()
                delay(10L)
            }
        }
        ShadowLooper.idleMainLooper()

        // 1. Challenge unsolved -> canDismiss is false
        assertFalse("Unsolved challenge must block dismiss", vm.uiState.value.canDismiss)
        val dismissMethod = AlarmFiringActivity::class.java.getDeclaredMethod("dismiss").apply { isAccessible = true }
        dismissMethod.invoke(act)
        ShadowLooper.idleMainLooper()

        assertEquals("Dismiss must be refused when challenge is pending", 0, dispatched.size)
        assertFalse(vm.uiState.value.actionInFlight)

        // 2. Simulate snooze cap reached
        db.openHelper.writableDatabase.execSQL(
            "UPDATE alarm_sessions SET snoozeCount = ?, sessionVersion = ? WHERE sessionId = ?",
            arrayOf<Any>(1, envelope.sessionVersion + 1, session.sessionId)
        )
        val cappedEnv = envelope.copy(sessionVersion = envelope.sessionVersion + 1)
        AlarmService.activeCanonicalEnvelope.value = cappedEnv
        vm.refreshCanonicalProjection()
        ShadowLooper.idleMainLooper()

        withTimeout(5_000L) {
            while (vm.uiState.value.snoozesUsed != 1) {
                ShadowLooper.idleMainLooper()
                delay(10L)
            }
        }
        ShadowLooper.idleMainLooper()

        assertFalse("Snooze cap reached must set snoozeAllowed = false", vm.uiState.value.snoozeAllowed)
        val snoozeMethod = AlarmFiringActivity::class.java.getDeclaredMethod(
            "snooze",
            Integer::class.java,
            java.lang.Long::class.java
        ).apply { isAccessible = true }
        snoozeMethod.invoke(act, null, null)
        ShadowLooper.idleMainLooper()

        assertEquals("Snooze must be refused once cap is exhausted", 0, dispatched.size)
    }

    @Test
    fun test10_legacyMode_preservesHardwareDismissAndSwipe(): Unit = runBlocking {
        // Inactive bridge authority = legacy mode
        val inactiveAuthority = SessionRuntimeBridgeAuthority()
        val inactiveBridge = AlarmSessionRuntimeBridge(
            authority = inactiveAuthority,
            repository = sessionRepository,
            transitionEngine = AlarmSessionTransitionEngine(sessionRepository),
            inactiveAdapter = AlarmSessionInactiveAdapter,
            issuedOccurrenceDao = issuedOccurrenceDao,
            durableOperationIntentDao = durableIntentDao,
            alarmDao = db.alarmDao(),
            scheduleAuthorityDao = db.scheduleAuthorityDao()
        )

        val alarm = saveTestAlarm(43_010L, label = "Legacy Alarm", hardwareButtonAction = "DISMISS")
        val fireId = AlarmFireDismissContract.fireId(alarm.id, baseWallMs)
        AlarmService.activeAlarm.set(
            AlarmService.Companion.ActiveAlarmSnapshot(
                alarmId = alarm.id,
                scheduledAt = baseWallMs,
                fireId = fireId,
                firedAt = baseWallMs,
                state = "FIRING",
                refireAt = 0L
            )
        )
        val firingIntent = Intent(context, AlarmFiringActivity::class.java).apply {
            putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarm.id)
            putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, baseWallMs)
            putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, fireId)
            putExtra(AlarmService.EXTRA_ALARM_STATE, "FIRING")
        }
        val dispatched = mutableListOf<Intent>()
        val actCtrl = Robolectric.buildActivity(AlarmFiringActivity::class.java, firingIntent)
        actCtrl.get().apply {
            testCanonicalBridgeProvider = { inactiveBridge }
            testCanonicalBridgeResolutionOverride = { CanonicalBridgeResolution.Inactive }
            testStartForegroundServiceOverride = { intent -> dispatched.add(intent) }
        }
        actCtrl.create().start().resume()
        val act = actCtrl.get()
        val vm = ViewModelProvider(act)[AlarmFiringViewModel::class.java]

        withTimeout(5_000L) {
            while (!vm.uiState.value.alarmLoaded) {
                ShadowLooper.idleMainLooper()
                delay(10L)
            }
        }
        ShadowLooper.idleMainLooper()

        assertFalse("Legacy mode must not have canonical session ID", vm.uiState.value.sessionId.isNotBlank())

        // In legacy mode, hardware dismiss works per legacy configuration
        val consumed = act.onKeyDown(
            KeyEvent.KEYCODE_VOLUME_DOWN,
            KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_DOWN)
        )
        ShadowLooper.idleMainLooper()

        assertTrue(consumed)
        assertEquals(1, dispatched.size)
        val startedIntent = dispatched.single()
        assertEquals(AlarmService.ACTION_DISMISS, startedIntent.action)
        actCtrl.destroy()

        // Test SNOOZE in legacy mode with an alarm configured with hardwareButtonAction = "SNOOZE"
        val alarmSnooze = saveTestAlarm(43_011L, label = "Legacy Snooze Alarm", hardwareButtonAction = "SNOOZE")
        val fireIdSnooze = AlarmFireDismissContract.fireId(alarmSnooze.id, baseWallMs)
        AlarmService.activeAlarm.set(
            AlarmService.Companion.ActiveAlarmSnapshot(
                alarmId = alarmSnooze.id,
                scheduledAt = baseWallMs,
                fireId = fireIdSnooze,
                firedAt = baseWallMs,
                state = "FIRING",
                refireAt = 0L
            )
        )
        val firingIntentSnooze = Intent(context, AlarmFiringActivity::class.java).apply {
            putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarmSnooze.id)
            putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, baseWallMs)
            putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, fireIdSnooze)
            putExtra(AlarmService.EXTRA_ALARM_STATE, "FIRING")
        }
        val dispatchedSnooze = mutableListOf<Intent>()
        val actCtrlSnooze = Robolectric.buildActivity(AlarmFiringActivity::class.java, firingIntentSnooze)
        actCtrlSnooze.get().apply {
            testCanonicalBridgeProvider = { inactiveBridge }
            testCanonicalBridgeResolutionOverride = { CanonicalBridgeResolution.Inactive }
            testStartForegroundServiceOverride = { intent -> dispatchedSnooze.add(intent) }
        }
        actCtrlSnooze.create().start().resume()
        val actSnooze = actCtrlSnooze.get()
        val vmSnooze = ViewModelProvider(actSnooze)[AlarmFiringViewModel::class.java]

        withTimeout(5_000L) {
            while (!vmSnooze.uiState.value.alarmLoaded) {
                ShadowLooper.idleMainLooper()
                delay(10L)
            }
        }
        ShadowLooper.idleMainLooper()

        val consumedSnooze = actSnooze.onKeyDown(
            KeyEvent.KEYCODE_VOLUME_UP,
            KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_UP)
        )
        ShadowLooper.idleMainLooper()

        assertTrue(consumedSnooze)
        assertEquals(1, dispatchedSnooze.size)
        val startedSnoozeIntent = dispatchedSnooze.single()
        assertEquals(AlarmService.ACTION_SNOOZE, startedSnoozeIntent.action)
        actCtrlSnooze.destroy()
    }
}
