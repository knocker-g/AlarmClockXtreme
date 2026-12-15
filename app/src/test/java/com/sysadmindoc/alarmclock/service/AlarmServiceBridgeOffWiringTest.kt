package com.sysadmindoc.alarmclock.service

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.sysadmindoc.alarmclock.AlarmClockApp
import com.sysadmindoc.alarmclock.MainActivity
import com.sysadmindoc.alarmclock.data.local.AlarmDatabase
import com.sysadmindoc.alarmclock.data.local.entity.AlarmEvent
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.data.preferences.AppSettings
import com.sysadmindoc.alarmclock.data.preferences.PreferencesManager
import com.sysadmindoc.alarmclock.data.repository.AlarmEventRepository
import com.sysadmindoc.alarmclock.data.repository.AlarmIncidentRepository
import com.sysadmindoc.alarmclock.data.repository.AlarmRepository
import com.sysadmindoc.alarmclock.di.CanonicalSessionEntryPoint
import com.sysadmindoc.alarmclock.directboot.outputauthority.SharedOutputAuthorityGate
import com.sysadmindoc.alarmclock.domain.AlarmScheduler
import com.sysadmindoc.alarmclock.domain.ProductionSchedulingRoute
import com.sysadmindoc.alarmclock.domain.ProductionSchedulingRouteAuthority
import com.sysadmindoc.alarmclock.domain.QuickAlarmScheduler
import com.sysadmindoc.alarmclock.domain.ScheduleOutcome
import com.sysadmindoc.alarmclock.domain.session.AlarmSessionInactiveAdapter
import com.sysadmindoc.alarmclock.domain.session.AlarmSessionRuntimeBridge
import com.sysadmindoc.alarmclock.domain.session.AlarmSessionTransitionEngine
import com.sysadmindoc.alarmclock.domain.session.BridgeAction
import com.sysadmindoc.alarmclock.domain.session.NormalAlarmAdmissionFactory
import com.sysadmindoc.alarmclock.domain.session.SessionRuntimeBridgeAuthority
import com.sysadmindoc.alarmclock.receiver.AlarmReceiver
import com.sysadmindoc.alarmclock.worker.FireWatchdogWorker
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.internal.GeneratedComponentManager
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
import org.junit.Assert.assertSame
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
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AlarmServiceBridgeOffWiringTest {

    private lateinit var context: Context
    private lateinit var app: Application
    private lateinit var appEntryPoint: AlarmClockApp.AppEntryPoint
    private lateinit var sessionEntryPoint: CanonicalSessionEntryPoint
    private lateinit var db: AlarmDatabase
    private lateinit var alarmRepository: AlarmRepository
    private lateinit var incidentRepository: AlarmIncidentRepository
    private lateinit var eventRepository: AlarmEventRepository

    private val createdAlarmIds = mutableListOf<Long>()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        app = context.applicationContext as Application
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        ShadowAlarmManager.setCanScheduleExactAlarms(true)

        appEntryPoint = EntryPointAccessors.fromApplication(app, AlarmClockApp.AppEntryPoint::class.java)
        sessionEntryPoint = EntryPointAccessors.fromApplication(app, CanonicalSessionEntryPoint::class.java)
        db = appEntryPoint.alarmDatabase()
        alarmRepository = appEntryPoint.alarmRepository()
        incidentRepository = AlarmIncidentRepository(db.alarmIncidentEventDao(), context)
        eventRepository = AlarmEventRepository(db.alarmEventDao())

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
        AlarmService.activeAlarm.set(null)
        AlarmService.clearUiGuardsForTesting()
        AlarmServiceCallbackPolicy.defaultTracker.resetState()
        AlarmFullScreenFallback.clearForTesting()
        context.getSystemService(NotificationManager::class.java).cancelAll()
        drainStartedIntents()
    }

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

    private fun buildPreferencesMock(): PreferencesManager = mockk<PreferencesManager>(relaxed = true).apply {
        every { isSettingsLoaded } returns true
        every { getCachedSettings() } returns AppSettings(autoSilenceMinutes = 0, repeatMissedAlarms = false)
        coEvery { getCurrentSettings() } returns AppSettings(autoSilenceMinutes = 0, repeatMissedAlarms = false)
        every { enqueueActiveAlarmUpdate(any(), any(), any()) } answers {
            thirdArg<CompletableDeferred<PreferencesManager.ActiveAlarmUpdateResult>?>()
                ?.complete(PreferencesManager.ActiveAlarmUpdateResult.COMMITTED)
            true
        }
    }

    private fun buildHiltService(
        repoOverride: AlarmRepository = alarmRepository,
        schedulerOverride: AlarmScheduler = mockk<AlarmScheduler>(relaxed = true).apply {
            coEvery { canScheduleExactAlarms() } returns true
            coEvery { scheduleSnoozeAt(any(), any(), any(), any(), any()) } returns ScheduleOutcome.Armed(901L, 0L)
        },
        prefsOverride: PreferencesManager = buildPreferencesMock()
    ): Pair<ServiceController<AlarmService>, AlarmService> {
        val controller = Robolectric.buildService(AlarmService::class.java).create()
        val svc = controller.get()
        svc.repository = repoOverride
        svc.alarmScheduler = schedulerOverride
        svc.alarmIncidentRepository = incidentRepository
        svc.eventRepository = eventRepository
        svc.preferencesManager = prefsOverride
        svc.outputAuthorityGate = SharedOutputAuthorityGate(
            bootCount = 10L,
            processSessionToken = "p3b-off-wiring-test"
        ).apply { isEnabled = false }
        svc.webhookService = mockk(relaxed = true)
        svc.wearNextAlarmBridge = mockk(relaxed = true)
        svc.dismissActionExecutor = mockk(relaxed = true)
        svc.weatherRepository = mockk(relaxed = true)
        svc.calendarRepository = mockk(relaxed = true)
        return controller to svc
    }

    private fun attachBridgeBoundaryObserver(
        service: AlarmService,
        sink: MutableList<Pair<BridgeAction, Boolean>>
    ) {
        val field = AlarmService::class.java.declaredFields.firstOrNull {
            it.name == "testOnBridgeBoundaryChecked"
        } ?: throw AssertionError("AlarmService must expose testOnBridgeBoundaryChecked passive boundary hook")
        field.isAccessible = true
        val callback: (BridgeAction, Boolean) -> Unit = { action, active ->
            sink.add(action to active)
        }
        field.set(service, callback)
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

    private suspend fun waitUntil(predicate: suspend () -> Boolean) {
        withTimeout(5_000L) {
            while (!predicate()) {
                ShadowLooper.idleMainLooper()
                delay(10L)
            }
        }
        ShadowLooper.idleMainLooper()
    }

    private fun saveTestAlarm(
        alarmId: Long,
        label: String = "Bridge Off Wiring",
        generation: Int = 1,
        snoozeMinutes: Int = 5,
        nextTriggerTime: Long = System.currentTimeMillis() + 60_000L
    ): Alarm {
        createdAlarmIds.add(alarmId)
        val alarm = Alarm(
            id = alarmId,
            hour = 7,
            minute = 30,
            label = label,
            isEnabled = true,
            ringtoneUri = "silent",
            vibrationEnabled = false,
            generation = generation,
            snoozeDurationMinutes = snoozeMinutes,
            maxSnoozeCount = 3,
            wakeConfirmEnabled = false,
            nextTriggerTime = nextTriggerTime
        )
        runBlocking { alarmRepository.save(alarm) }
        return alarm
    }

    // T01: Production authority immutable OFF & zero mutable activation APIs
    @Test
    fun T01_authorityImmutableOffAndZeroMutableActivationPath() {
        val auth = sessionEntryPoint.sessionRuntimeBridgeAuthority()
        assertFalse("Production authority MUST be immutable OFF", auth.isBridgeActive())

        val publicMethods = SessionRuntimeBridgeAuthority::class.java.declaredMethods
            .filter { Modifier.isPublic(it.modifiers) }
            .map { it.name }
        assertTrue(
            "Authority must expose no public setter/toggle; found $publicMethods",
            publicMethods.none {
                it.startsWith("set") || it.contains("enable", ignoreCase = true) ||
                    it.contains("activate", ignoreCase = true) || it.contains("toggle", ignoreCase = true)
            }
        )

        val serviceActivationHooks = AlarmService::class.java.declaredMethods
            .map { it.name }
            .filter {
                (it.contains("SessionRuntimeBridge", ignoreCase = true) ||
                    it.contains("BridgeAuthority", ignoreCase = true)) &&
                    (it.startsWith("set") || it.contains("Activate", ignoreCase = true) || it.contains("Override", ignoreCase = true))
            }
        assertTrue(
            "AlarmService must NOT expose any bridge activation override; found $serviceActivationHooks",
            serviceActivationHooks.isEmpty()
        )
    }

    // T02: Lazy Resolution prevents Bridge & canonical Room initialization when OFF
    @Test
    fun T02_offModeSkipsBridgeInstantiationAndCanonicalRoomQueries() = runBlocking {
        val singletonC = (app as GeneratedComponentManager<*>).generatedComponent()
        val bridgeProviderField = singletonC.javaClass.getDeclaredField("alarmSessionRuntimeBridgeProvider")
            .apply { isAccessible = true }
        val bridgeProvider = bridgeProviderField.get(singletonC)!!
        val doubleCheckInstanceField = bridgeProvider.javaClass.getDeclaredField("instance")
            .apply { isAccessible = true }

        assertFalse(
            "Precondition: AlarmSessionRuntimeBridge must not be instantiated before AlarmService runs",
            doubleCheckInstanceField.get(bridgeProvider) is AlarmSessionRuntimeBridge
        )

        val scheduledAt = System.currentTimeMillis() + 60_000L
        val alarm = Alarm(
            id = 91_002L,
            hour = 7,
            minute = 0,
            label = "Lazy OFF",
            isEnabled = true,
            ringtoneUri = "silent",
            vibrationEnabled = false,
            generation = 1,
            nextTriggerTime = scheduledAt
        )
        val mockRepo = mockk<AlarmRepository>(relaxed = true).apply {
            coEvery { getById(alarm.id) } returns alarm
        }

        val (controller, service) = buildHiltService(repoOverride = mockRepo)
        val observed = CopyOnWriteArrayList<Pair<BridgeAction, Boolean>>()
        attachBridgeBoundaryObserver(service, observed)

        try {
            val latch = CompletableDeferred<Unit>()
            service.testStartAlarmCompletionLatch = latch
            service.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(
                    context = context,
                    alarmId = alarm.id,
                    scheduledAt = scheduledAt,
                    expectedGeneration = 1
                ),
                0,
                1
            )
            awaitLatch(latch)

            assertTrue(observed.contains(BridgeAction.ADMIT to false))
            assertFalse(
                "When OFF, AlarmSessionRuntimeBridge MUST stay uninstantiated in SingletonC DoubleCheck",
                doubleCheckInstanceField.get(bridgeProvider) is AlarmSessionRuntimeBridge
            )
            assertEquals(0, countTableRows("alarm_sessions"))
            assertEquals(0, countTableRows("alarm_admission_tombstones"))
        } finally {
            controller.destroy()
        }
    }

    // T03: START boundary wired OFF preserves Legacy start and 0 canonical writes
    @Test
    fun T03_startBoundaryOffWiringPreservesLegacyStartWithZeroCanonicalWrites() = runBlocking {
        val scheduledAt = System.currentTimeMillis() + 60_000L
        val alarm = saveTestAlarm(alarmId = 91_003L, nextTriggerTime = scheduledAt)
        val fireId = AlarmFireDismissContract.fireId(alarm.id, scheduledAt)

        val (controller, service) = buildHiltService()
        val observed = CopyOnWriteArrayList<Pair<BridgeAction, Boolean>>()
        attachBridgeBoundaryObserver(service, observed)

        try {
            val latch = CompletableDeferred<Unit>()
            service.testStartAlarmCompletionLatch = latch

            val startResult = service.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(
                    context = context,
                    alarmId = alarm.id,
                    scheduledAt = scheduledAt,
                    fireId = fireId,
                    expectedGeneration = alarm.generation
                ),
                0,
                1
            )
            assertEquals(android.app.Service.START_NOT_STICKY, startResult)
            awaitLatch(latch)

            assertEquals(listOf(BridgeAction.ADMIT to false), observed.toList())
            assertEquals("FIRING", AlarmService.activeAlarm.get()?.state)
            assertEquals(alarm.id, AlarmService.activeAlarm.get()?.alarmId)
            assertEquals(0, countTableRows("alarm_sessions"))
            assertEquals(0, countTableRows("alarm_admission_tombstones"))
            val incidents = incidentRepository.getRecent(20)
            assertTrue(incidents.any { it.alarmId == alarm.id && it.reasonCode == "ALARM_NOTIFICATION_POSTED" })
        } finally {
            controller.destroy()
        }
    }

    // T04: SNOOZE boundary wired OFF preserves Legacy snooze and skips when OS registration fails
    @Test
    fun T04_snoozeBoundaryOffWiringPreservesLegacySnoozeAndFailClosedOnOsFailure() = runBlocking {
        val scheduledAt = System.currentTimeMillis() + 60_000L
        val alarm = saveTestAlarm(alarmId = 91_004L, snoozeMinutes = 7, nextTriggerTime = scheduledAt)
        val fireId = AlarmFireDismissContract.fireId(alarm.id, scheduledAt)

        var osShouldFail = true
        val scheduler = mockk<AlarmScheduler>(relaxed = true).apply {
            coEvery { canScheduleExactAlarms() } returns true
            coEvery { scheduleSnoozeAt(any(), any(), any(), any(), any()) } answers {
                if (osShouldFail) {
                    ScheduleOutcome.RegistrationFailed(alarm.id)
                } else {
                    ScheduleOutcome.Armed(alarm.id, secondArg())
                }
            }
        }

        val (controller, service) = buildHiltService(schedulerOverride = scheduler)
        val observed = CopyOnWriteArrayList<Pair<BridgeAction, Boolean>>()
        attachBridgeBoundaryObserver(service, observed)

        try {
            val startLatch = CompletableDeferred<Unit>()
            service.testStartAlarmCompletionLatch = startLatch
            service.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(
                    context = context,
                    alarmId = alarm.id,
                    scheduledAt = scheduledAt,
                    fireId = fireId,
                    expectedGeneration = alarm.generation
                ),
                0,
                1
            )
            awaitLatch(startLatch)

            // 1. OS snooze failure must keep FIRING active and NOT hit SNOOZE boundary
            val failedSnoozeLatch = CompletableDeferred<Unit>()
            service.testOnSnoozeActionCompletionLatch = failedSnoozeLatch
            service.onStartCommand(
                AlarmFireDismissContract.snoozeServiceIntent(
                    context = context,
                    alarmId = alarm.id,
                    scheduledAt = scheduledAt,
                    fireId = fireId
                ),
                0,
                2
            )
            awaitLatch(failedSnoozeLatch)

            assertFalse(
                "OS snooze registration failure must NOT reach BridgeAction.SNOOZE",
                observed.any { it.first == BridgeAction.SNOOZE }
            )
            assertEquals("FIRING", AlarmService.activeAlarm.get()?.state)

            // 2. OS snooze success hits SNOOZE boundary (active=false), commits SNOOZED snapshot, stops service
            AlarmService.clearUiGuardsForTesting()
            osShouldFail = false
            val snoozeLatch = CompletableDeferred<Unit>()
            service.testOnSnoozeActionCompletionLatch = snoozeLatch
            service.onStartCommand(
                AlarmFireDismissContract.snoozeServiceIntent(
                    context = context,
                    alarmId = alarm.id,
                    scheduledAt = scheduledAt,
                    fireId = fireId
                ),
                0,
                3
            )
            awaitLatch(snoozeLatch)

            assertTrue(observed.contains(BridgeAction.ADMIT to false))
            assertTrue(observed.contains(BridgeAction.SNOOZE to false))
            assertEquals("SNOOZED", AlarmService.activeAlarm.get()?.state)
            assertTrue((AlarmService.activeAlarm.get()?.refireAt ?: 0L) > scheduledAt)
            assertTrue(shadowOf(service).isStoppedBySelf)
            assertEquals(0, countTableRows("alarm_sessions"))
            assertEquals(0, countTableRows("alarm_admission_tombstones"))
        } finally {
            controller.destroy()
        }
    }

    // T05: SNOOZE REFIRE boundary distinguishes refire from fresh START when OFF
    @Test
    fun T05_snoozeRefireBoundaryOffWiringClassifiesRefireWithZeroCanonicalWrites() = runBlocking {
        val originalScheduledAt = System.currentTimeMillis() + 60_000L
        val snoozeRefireAt = originalScheduledAt + 300_000L
        val alarm = saveTestAlarm(alarmId = 91_005L, nextTriggerTime = originalScheduledAt)
        val originalFireId = AlarmFireDismissContract.fireId(alarm.id, originalScheduledAt)

        // Simulate state persisted after an earlier snooze
        AlarmRuntimeState.setSnoozeCount(context, alarm.id, 1)
        AlarmService.activeAlarm.set(
            AlarmService.Companion.ActiveAlarmSnapshot(
                alarmId = alarm.id,
                scheduledAt = originalScheduledAt,
                fireId = originalFireId,
                firedAt = originalScheduledAt,
                state = "SNOOZED",
                refireAt = snoozeRefireAt
            )
        )

        val (controller, service) = buildHiltService()
        val observed = CopyOnWriteArrayList<Pair<BridgeAction, Boolean>>()
        attachBridgeBoundaryObserver(service, observed)

        try {
            val startLatch = CompletableDeferred<Unit>()
            service.testStartAlarmCompletionLatch = startLatch
            service.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(
                    context = context,
                    alarmId = alarm.id,
                    scheduledAt = snoozeRefireAt,
                    fireId = AlarmFireDismissContract.fireId(alarm.id, snoozeRefireAt),
                    expectedGeneration = alarm.generation
                ),
                0,
                1
            )
            awaitLatch(startLatch)

            assertEquals(listOf(BridgeAction.SNOOZE_REFIRE to false), observed.toList())
            assertEquals(1, service.currentSnoozeCount)
            assertEquals("FIRING", AlarmService.activeAlarm.get()?.state)
            assertEquals(0, countTableRows("alarm_sessions"))
            assertEquals(0, countTableRows("alarm_admission_tombstones"))
        } finally {
            controller.destroy()
        }
    }

    // T06: DISMISS boundary wired OFF preserves Legacy dismiss & terminal clear
    @Test
    fun T06_dismissBoundaryOffWiringPreservesLegacyDismissWithZeroCanonicalWrites() = runBlocking {
        val scheduledAt = System.currentTimeMillis() + 60_000L
        val alarm = saveTestAlarm(alarmId = 91_006L, nextTriggerTime = scheduledAt)
        val fireId = AlarmFireDismissContract.fireId(alarm.id, scheduledAt)

        val (controller, service) = buildHiltService()
        val observed = CopyOnWriteArrayList<Pair<BridgeAction, Boolean>>()
        attachBridgeBoundaryObserver(service, observed)

        try {
            val startLatch = CompletableDeferred<Unit>()
            service.testStartAlarmCompletionLatch = startLatch
            service.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(
                    context = context,
                    alarmId = alarm.id,
                    scheduledAt = scheduledAt,
                    fireId = fireId,
                    expectedGeneration = alarm.generation
                ),
                0,
                1
            )
            awaitLatch(startLatch)

            val stopCalled = CompletableDeferred<Unit>()
            service.testOnStopSelfCalled = { stopCalled.complete(Unit) }
            service.onStartCommand(
                AlarmFireDismissContract.dismissServiceIntent(
                    context = context,
                    alarmId = alarm.id,
                    scheduledAt = scheduledAt,
                    fireId = fireId
                ),
                0,
                2
            )
            awaitLatch(stopCalled)

            assertTrue(observed.contains(BridgeAction.ADMIT to false))
            assertTrue(observed.contains(BridgeAction.STOP to false))
            assertNull(AlarmService.activeAlarm.get())
            assertTrue(shadowOf(service).isStoppedBySelf)
            assertEquals(0, countTableRows("alarm_sessions"))
            assertEquals(0, countTableRows("alarm_admission_tombstones"))
        } finally {
            controller.destroy()
        }
    }

    // T07: PREEMPTION boundary wired OFF triggers SUPERSEDE check & preserves Legacy preemption
    @Test
    fun T07_preemptionBoundaryOffWiringTriggersSupersedeWithZeroCanonicalWrites() = runBlocking {
        val t1 = System.currentTimeMillis() + 60_000L
        val t2 = System.currentTimeMillis() + 70_000L
        val firstAlarm = saveTestAlarm(alarmId = 91_007L, label = "First", nextTriggerTime = t1)
        val secondAlarm = saveTestAlarm(alarmId = 91_008L, label = "Second", nextTriggerTime = t2)

        val (controller, service) = buildHiltService()
        val observed = CopyOnWriteArrayList<Pair<BridgeAction, Boolean>>()
        attachBridgeBoundaryObserver(service, observed)

        try {
            val firstLatch = CompletableDeferred<Unit>()
            service.testStartAlarmCompletionLatch = firstLatch
            service.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(
                    context = context,
                    alarmId = firstAlarm.id,
                    scheduledAt = t1,
                    expectedGeneration = firstAlarm.generation
                ),
                0,
                1
            )
            awaitLatch(firstLatch)

            val secondLatch = CompletableDeferred<Unit>()
            service.testStartAlarmCompletionLatch = secondLatch
            service.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(
                    context = context,
                    alarmId = secondAlarm.id,
                    scheduledAt = t2,
                    expectedGeneration = secondAlarm.generation
                ),
                0,
                2
            )
            awaitLatch(secondLatch)
            waitUntil { observed.any { it.first == BridgeAction.SUPERSEDE } }

            assertTrue(observed.contains(BridgeAction.SUPERSEDE to false))
            assertEquals(2, observed.count { it.first == BridgeAction.ADMIT && !it.second })
            assertEquals(secondAlarm.id, AlarmService.activeAlarm.get()?.alarmId)

            waitUntil {
                incidentRepository.getRecent(20).any {
                    it.alarmId == firstAlarm.id && it.reasonCode == "PREEMPTED_BY_OVERLAPPING_ALARM"
                }
            }
            assertEquals(0, countTableRows("alarm_sessions"))
            assertEquals(0, countTableRows("alarm_admission_tombstones"))
        } finally {
            controller.destroy()
        }
    }

    // T08: Stale generation START_ALARM rejected BEFORE Bridge boundary check
    @Test
    fun T08_staleGenerationRejectedBeforeBridgeBoundary() = runBlocking {
        val scheduledAt = System.currentTimeMillis() + 60_000L
        val alarm = saveTestAlarm(alarmId = 91_009L, generation = 3, nextTriggerTime = scheduledAt)

        val (controller, service) = buildHiltService()
        val observed = CopyOnWriteArrayList<Pair<BridgeAction, Boolean>>()
        attachBridgeBoundaryObserver(service, observed)

        try {
            val latch = CompletableDeferred<Unit>()
            service.testStartAlarmCompletionLatch = latch
            service.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(
                    context = context,
                    alarmId = alarm.id,
                    scheduledAt = scheduledAt,
                    expectedGeneration = 2 // stale!
                ),
                0,
                1
            )
            awaitLatch(latch)

            assertTrue("Stale generation MUST reject before reaching any Bridge boundary", observed.isEmpty())
            assertFalse(service.testAudioStarted.get())
            assertNull(AlarmService.activeAlarm.get())
            assertTrue(
                incidentRepository.getRecent(20).any {
                    it.alarmId == alarm.id && it.reasonCode == "STALE_FIRE_REJECTED_STALE_GENERATION"
                }
            )
            assertEquals(0, countTableRows("alarm_sessions"))
        } finally {
            controller.destroy()
        }
    }

    // T09: Overlapping invalid START_ALARM does NOT preempt active alarm or trigger SUPERSEDE
    @Test
    fun T09_invalidOverlappingStartDoesNotPreemptOrTriggerSupersede() = runBlocking {
        val t1 = System.currentTimeMillis() + 60_000L
        val t2 = System.currentTimeMillis() + 70_000L
        val activeAlarm = saveTestAlarm(alarmId = 91_010L, label = "Active", generation = 1, nextTriggerTime = t1)
        val staleSecondAlarm = saveTestAlarm(alarmId = 91_011L, label = "StaleSecond", generation = 4, nextTriggerTime = t2)

        val (controller, service) = buildHiltService()
        val observed = CopyOnWriteArrayList<Pair<BridgeAction, Boolean>>()
        attachBridgeBoundaryObserver(service, observed)

        try {
            val firstLatch = CompletableDeferred<Unit>()
            service.testStartAlarmCompletionLatch = firstLatch
            service.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(
                    context = context,
                    alarmId = activeAlarm.id,
                    scheduledAt = t1,
                    expectedGeneration = 1
                ),
                0,
                1
            )
            awaitLatch(firstLatch)

            val secondLatch = CompletableDeferred<Unit>()
            service.testStartAlarmCompletionLatch = secondLatch
            service.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(
                    context = context,
                    alarmId = staleSecondAlarm.id,
                    scheduledAt = t2,
                    expectedGeneration = 3 // stale!
                ),
                0,
                2
            )
            awaitLatch(secondLatch)

            assertEquals(listOf(BridgeAction.ADMIT to false), observed.toList())
            assertEquals(activeAlarm.id, AlarmService.activeAlarm.get()?.alarmId)
            assertEquals(0, countTableRows("alarm_sessions"))
            assertEquals(0, countTableRows("alarm_admission_tombstones"))
        } finally {
            controller.destroy()
        }
    }

    // T10: Hilt EntryPoint integrity + Non-Hilt Service safety (no UninitializedPropertyAccessException)
    @Test
    fun T10_hiltGraphAndNonHiltServiceLifecycleFailClosedOffSafely() = runBlocking {
        // 1. Real Hilt SingletonComponent singletons & legacy authorities
        assertSame(
            sessionEntryPoint.sessionRuntimeBridgeAuthority(),
            sessionEntryPoint.sessionRuntimeBridgeAuthority()
        )
        assertFalse(sessionEntryPoint.sessionRuntimeBridgeAuthority().isBridgeActive())
        assertEquals(ProductionSchedulingRoute.LEGACY_ONLY, ProductionSchedulingRouteAuthority().currentRoute)
        assertFalse(SharedOutputAuthorityGate(bootCount = 1L, processSessionToken = "p3b").isEnabled)

        // 2. Other runtime classes remain untouched / disconnected
        val canonicalOrBridgeTypes = setOf(
            com.sysadmindoc.alarmclock.data.local.AlarmSessionDao::class.java,
            com.sysadmindoc.alarmclock.data.repository.AlarmSessionRepository::class.java,
            AlarmSessionTransitionEngine::class.java,
            NormalAlarmAdmissionFactory::class.java,
            AlarmSessionInactiveAdapter::class.java,
            AlarmSessionRuntimeBridge::class.java,
            SessionRuntimeBridgeAuthority::class.java
        )
        listOf(
            AlarmReceiver::class.java,
            AlarmScheduler::class.java,
            QuickAlarmScheduler::class.java,
            FireWatchdogWorker::class.java,
            MainActivity::class.java
        ).forEach { runtimeClass ->
            val leaked = runtimeClass.declaredFields.firstOrNull { it.type in canonicalOrBridgeTypes }
            assertNull("${runtimeClass.simpleName} must not hold bridge/canonical fields", leaked)
        }

        // 3. Direct non-Hilt unattached Service boundary check fails closed OFF cleanly
        val unattachedService = Robolectric.buildService(AlarmService::class.java).get()
        val observed = CopyOnWriteArrayList<Pair<BridgeAction, Boolean>>()
        attachBridgeBoundaryObserver(unattachedService, observed)
        val helper: Method = AlarmService::class.java.getDeclaredMethod(
            "checkCanonicalSessionBridgeBoundary",
            BridgeAction::class.java
        ).apply { isAccessible = true }
        val result = helper.invoke(unattachedService, BridgeAction.ADMIT)
        assertNull("Unattached/non-Hilt service must fail closed OFF returning null bridge", result)
        assertEquals(listOf(BridgeAction.ADMIT to false), observed.toList())
    }

    // T11: Multi-step lifecycle (START -> SNOOZE -> SNOOZE_REFIRE -> DISMISS) + onDestroy leaves 0 canonical rows & Schema 38
    @Test
    fun T11_fullLifecycleOffWiringLeavesZeroCanonicalRowsAndSchema38() = runBlocking {
        val t1 = System.currentTimeMillis() + 60_000L
        val tSnooze = t1 + 300_000L
        val alarm = saveTestAlarm(alarmId = 91_012L, snoozeMinutes = 5, nextTriggerTime = t1)
        val fireId1 = AlarmFireDismissContract.fireId(alarm.id, t1)

        val scheduler = mockk<AlarmScheduler>(relaxed = true).apply {
            coEvery { canScheduleExactAlarms() } returns true
            coEvery { scheduleSnoozeAt(any(), any(), any(), any(), any()) } answers {
                ScheduleOutcome.Armed(alarm.id, tSnooze)
            }
        }

        val (controller1, service1) = buildHiltService(schedulerOverride = scheduler)
        val observed = CopyOnWriteArrayList<Pair<BridgeAction, Boolean>>()
        attachBridgeBoundaryObserver(service1, observed)

        try {
            val l1 = CompletableDeferred<Unit>()
            service1.testStartAlarmCompletionLatch = l1
            service1.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarm.id, t1, fireId1, expectedGeneration = alarm.generation),
                0, 1
            )
            awaitLatch(l1)

            val l2 = CompletableDeferred<Unit>()
            service1.testOnSnoozeActionCompletionLatch = l2
            service1.onStartCommand(
                AlarmFireDismissContract.snoozeServiceIntent(context, alarm.id, t1, fireId1, snoozeAtMillis = tSnooze),
                0, 2
            )
            awaitLatch(l2)
        } finally {
            controller1.destroy()
        }

        AlarmService.clearUiGuardsForTesting()
        val (controller2, service2) = buildHiltService(schedulerOverride = scheduler)
        attachBridgeBoundaryObserver(service2, observed)
        val fireId2 = AlarmFireDismissContract.fireId(alarm.id, tSnooze)

        try {
            val l3 = CompletableDeferred<Unit>()
            service2.testStartAlarmCompletionLatch = l3
            service2.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarm.id, tSnooze, fireId2, expectedGeneration = alarm.generation),
                0, 3
            )
            awaitLatch(l3)

            val stopCalled = CompletableDeferred<Unit>()
            service2.testOnStopSelfCalled = { stopCalled.complete(Unit) }
            service2.onStartCommand(
                AlarmFireDismissContract.dismissServiceIntent(context, alarm.id, tSnooze, fireId2),
                0, 4
            )
            awaitLatch(stopCalled)
        } finally {
            controller2.destroy()
        }

        assertEquals(
            listOf(
                BridgeAction.ADMIT to false,
                BridgeAction.SNOOZE to false,
                BridgeAction.SNOOZE_REFIRE to false,
                BridgeAction.STOP to false
            ),
            observed.toList()
        )
        assertNull(AlarmService.activeAlarm.get())
        assertEquals(0, countTableRows("alarm_sessions"))
        assertEquals(0, countTableRows("alarm_admission_tombstones"))
        waitUntil {
            val events = db.alarmEventDao().getRecent(20).filter { it.alarmId == alarm.id }
            events.any { it.action == AlarmEvent.ACTION_SNOOZED } &&
                events.any { it.action == AlarmEvent.ACTION_DISMISSED }
        }
        val legacyEvents = db.alarmEventDao().getRecent(20).filter { it.alarmId == alarm.id }
        assertEquals(t1, legacyEvents.single { it.action == AlarmEvent.ACTION_SNOOZED }.scheduledTime)
        assertEquals(tSnooze, legacyEvents.single { it.action == AlarmEvent.ACTION_DISMISSED }.scheduledTime)
        assertEquals(1, db.alarmEventDao().countDismissedByOccurrence(alarm.id, tSnooze))
        assertEquals(0, db.alarmEventDao().countDismissedByOccurrence(alarm.id, t1))
        db.openHelper.readableDatabase.query("PRAGMA user_version").use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals(AlarmDatabase.VERSION, cursor.getInt(0))
        }
    }
}
