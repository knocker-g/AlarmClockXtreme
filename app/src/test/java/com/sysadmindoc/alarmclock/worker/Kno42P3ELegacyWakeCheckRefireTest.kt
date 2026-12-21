package com.sysadmindoc.alarmclock.worker

import android.Manifest
import android.app.AlarmManager
import android.app.Application
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.UserManager
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import androidx.work.workDataOf
import com.sysadmindoc.alarmclock.AlarmClockApp
import com.sysadmindoc.alarmclock.data.local.AlarmDatabase
import com.sysadmindoc.alarmclock.data.local.entity.AlarmIncidentEvent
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
import com.sysadmindoc.alarmclock.directboot.DirectBootLegacyClaimStore
import com.sysadmindoc.alarmclock.directboot.outputauthority.SharedOutputAuthorityGate
import com.sysadmindoc.alarmclock.domain.AlarmScheduler
import com.sysadmindoc.alarmclock.domain.NextAlarmCalculator
import com.sysadmindoc.alarmclock.domain.ProductionSchedulingRouteAuthority
import com.sysadmindoc.alarmclock.domain.session.AlarmSessionInactiveAdapter
import com.sysadmindoc.alarmclock.domain.session.AlarmSessionRuntimeBridge
import com.sysadmindoc.alarmclock.domain.session.AlarmSessionState
import com.sysadmindoc.alarmclock.domain.session.AlarmSessionTransitionEngine
import com.sysadmindoc.alarmclock.domain.session.CanonicalBridgeResolution
import com.sysadmindoc.alarmclock.domain.session.SessionRuntimeBridgeAuthority
import com.sysadmindoc.alarmclock.receiver.AlarmReceiver
import com.sysadmindoc.alarmclock.receiver.SnoozeCountdownReceiver
import com.sysadmindoc.alarmclock.receiver.outputAuthorityGateSeam
import com.sysadmindoc.alarmclock.receiver.testAlarmRepository
import com.sysadmindoc.alarmclock.receiver.testCanonicalBridgeAuthorityOverride
import com.sysadmindoc.alarmclock.receiver.testIncidentRepository
import com.sysadmindoc.alarmclock.receiver.testLegacyWakeCheckRefirePreferencesManager
import com.sysadmindoc.alarmclock.receiver.testLegacyWakeCheckRefireServiceStarter
import com.sysadmindoc.alarmclock.receiver.testOnIncidentRecordedCompletion
import com.sysadmindoc.alarmclock.service.AlarmFireDismissContract
import com.sysadmindoc.alarmclock.service.AlarmFullScreenFallback
import com.sysadmindoc.alarmclock.service.AlarmRuntimeState
import com.sysadmindoc.alarmclock.service.AlarmService
import com.sysadmindoc.alarmclock.service.AlarmServiceCallbackPolicy
import com.sysadmindoc.alarmclock.ui.alarmfiring.WakeConfirmActivity
import dagger.hilt.android.EntryPointAccessors
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.spyk
import io.mockk.unmockkObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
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
import java.time.DayOfWeek

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class Kno42P3ELegacyWakeCheckRefireTest {

    private lateinit var context: Context
    private lateinit var app: Application
    private lateinit var appEntryPoint: AlarmClockApp.AppEntryPoint
    private lateinit var db: AlarmDatabase
    private lateinit var alarmRepository: AlarmRepository
    private lateinit var incidentRepository: AlarmIncidentRepository
    private lateinit var eventRepository: AlarmEventRepository
    private lateinit var sessionRepository: AlarmSessionRepository

    private val createdAlarmIds = mutableListOf<Long>()
    private val serviceControllers = mutableListOf<ServiceController<AlarmService>>()
    private val trig1 = 1_890_000_000_000L
    private val trig2 = trig1 + 86_400_000L

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        app = context.applicationContext as Application
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        shadowOf(context.getSystemService(UserManager::class.java)).setUserUnlocked(true)
        Settings.Global.putLong(context.contentResolver, Settings.Global.BOOT_COUNT, 41L)
        WorkManagerTestInitHelper.initializeTestWorkManager(context)

        mockkObject(SnoozeCountdownReceiver.Companion)
        every { SnoozeCountdownReceiver.schedule(any(), any(), any()) } returns Unit
        every { SnoozeCountdownReceiver.cancel(any()) } returns Unit

        appEntryPoint = EntryPointAccessors.fromApplication(app, AlarmClockApp.AppEntryPoint::class.java)
        db = appEntryPoint.alarmDatabase()
        alarmRepository = appEntryPoint.alarmRepository()
        sessionRepository = AlarmSessionRepository(db.alarmSessionDao())
        incidentRepository = AlarmIncidentRepository(db.alarmIncidentEventDao(), context)
        eventRepository = AlarmEventRepository(db.alarmEventDao())

        (app as? AlarmClockApp)?.onTerminate()
        context.getSharedPreferences("app_prefs", Context.MODE_PRIVATE)
            .edit()
            .putBoolean("default_alarm_seeded", true)
            .commit()
        if (!db.isOpen) {
            runCatching { db.openHelper.setWriteAheadLoggingEnabled(false) }
        }
        clearDatabaseTables()
        clearScheduledAlarms()
        clearWakeConfirmStores()
        resetHooks()
        AlarmService.activeAlarm.set(null)
        AlarmService.activeCanonicalEnvelope.value = null
        AlarmService.clearUiGuardsForTesting()
        AlarmServiceCallbackPolicy.resetState()
        AlarmFullScreenFallback.clearForTesting()
        context.getSystemService(NotificationManager::class.java).cancelAll()
        ShadowLooper.idleMainLooper()
        drainStartedIntents()
    }

    @After
    fun tearDown() {
        ShadowLooper.idleMainLooper()
        serviceControllers.forEach { runCatching { it.destroy() } }
        serviceControllers.clear()
        createdAlarmIds.forEach { AlarmRuntimeState.clear(context, it) }
        createdAlarmIds.clear()
        clearDatabaseTables()
        clearScheduledAlarms()
        clearWakeConfirmStores()
        resetHooks()
        AlarmService.activeAlarm.set(null)
        AlarmService.activeCanonicalEnvelope.value = null
        AlarmService.clearUiGuardsForTesting()
        AlarmServiceCallbackPolicy.resetState()
        AlarmFullScreenFallback.clearForTesting()
        context.getSystemService(NotificationManager::class.java).cancelAll()
        drainStartedIntents()
        (app as? AlarmClockApp)?.onTerminate()
        unmockkObject(SnoozeCountdownReceiver.Companion)
    }

    private fun resetHooks() {
        WakeConfirmOccurrenceStore.resetSeamsForTesting()
        AlarmScheduler.testWakeCheckRefireOsScheduleOverride = null
        testLegacyWakeCheckRefireServiceStarter = null
        testLegacyWakeCheckRefirePreferencesManager = null
        testCanonicalBridgeAuthorityOverride = null
        testAlarmRepository = null
        testIncidentRepository = null
        outputAuthorityGateSeam = null
        testOnIncidentRecordedCompletion = null
    }

    private fun clearDatabaseTables() {
        db.openHelper.writableDatabase.execSQL("DELETE FROM durable_operation_intent")
        db.openHelper.writableDatabase.execSQL("DELETE FROM issued_occurrences")
        db.openHelper.writableDatabase.execSQL("DELETE FROM issue_slots")
        db.openHelper.writableDatabase.execSQL("DELETE FROM alarm_sessions")
        db.openHelper.writableDatabase.execSQL("DELETE FROM alarm_admission_tombstones")
        db.openHelper.writableDatabase.execSQL("DELETE FROM alarms")
        db.openHelper.writableDatabase.execSQL("DELETE FROM alarm_events")
        db.openHelper.writableDatabase.execSQL("DELETE FROM alarm_incident_events")
        db.openHelper.writableDatabase.execSQL("DELETE FROM schedule_authority_meta")
    }

    private fun clearWakeConfirmStores() {
        context.getSharedPreferences(WakeConfirmOccurrenceStore.CE_PREFS_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()
        DirectBootLegacyClaimStore.prefs(context).edit().clear().commit()
        context.createDeviceProtectedStorageContext()
            .getSharedPreferences(WakeConfirmOccurrenceStore.DE_PREFS_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    private fun clearScheduledAlarms() {
        val am = context.getSystemService(AlarmManager::class.java)
        val shadowAm = shadowOf(am)
        shadowAm.scheduledAlarms.forEach { scheduled ->
            scheduled.operation?.let { am.cancel(it) }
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

    private suspend fun ensureAuthorityMeta(restoreEpoch: Long = 9L) {
        db.scheduleAuthorityDao().insertMeta(
            ScheduleAuthorityMeta(id = 1, restoreEpoch = restoreEpoch, bootstrapState = "INITIALIZED")
        )
    }

    private suspend fun insertTestAlarm(
        id: Long,
        repeatDays: Set<DayOfWeek> = setOf(DayOfWeek.MONDAY),
        wakeConfirmEnabled: Boolean = true,
        wakeConfirmDelayMinutes: Int = 1,
        nextTriggerTime: Long = trig1,
        generation: Int = 2,
        isEnabled: Boolean = true,
        restoreEpoch: Long = 9L
    ): Alarm {
        ensureAuthorityMeta(restoreEpoch)
        val raw = Alarm(
            id = id,
            hour = 7,
            minute = 0,
            label = "P3E Legacy Alarm $id",
            isEnabled = isEnabled,
            repeatDays = repeatDays,
            ringtoneUri = "silent",
            vibrationEnabled = false,
            wakeConfirmEnabled = wakeConfirmEnabled,
            wakeConfirmDelayMinutes = wakeConfirmDelayMinutes,
            snoozeDurationMinutes = 5,
            maxSnoozeCount = 3,
            challengeType = "NONE",
            kind = Alarm.KIND_NORMAL,
            nextTriggerTime = nextTriggerTime,
            generation = generation,
            revision = 1,
            scheduleKind = if (repeatDays.isNotEmpty()) Alarm.SCHEDULE_KIND_REPEATING else Alarm.SCHEDULE_KIND_ONE_TIME
        )
        val savedId = alarmRepository.save(raw)
        createdAlarmIds.add(savedId)
        return alarmRepository.getById(savedId)!!
    }

    private fun createMockPreferences(
        showAlarmClockIcon: Boolean = true,
        hideAlarmLabelsOnPublicSurfaces: Boolean = false
    ): PreferencesManager {
        val settings = AppSettings(
            autoSilenceMinutes = 10,
            defaultSnoozeDuration = 5,
            showAlarmClockIcon = showAlarmClockIcon,
            hideAlarmLabelsOnPublicSurfaces = hideAlarmLabelsOnPublicSurfaces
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

    private fun buildRealScheduler(prefs: PreferencesManager = createMockPreferences()): AlarmScheduler =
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

    private fun createService(prefs: PreferencesManager = createMockPreferences()): AlarmService {
        val controller = Robolectric.buildService(AlarmService::class.java)
        serviceControllers.add(controller)
        val service = controller.get()
        service.repository = alarmRepository
        service.alarmScheduler = buildRealScheduler(prefs)
        service.alarmIncidentRepository = incidentRepository
        service.eventRepository = eventRepository
        service.preferencesManager = prefs
        service.webhookService = mockk(relaxed = true)
        service.wearNextAlarmBridge = mockk(relaxed = true)
        service.dismissActionExecutor = mockk(relaxed = true)
        service.weatherRepository = mockk(relaxed = true)
        service.calendarRepository = mockk(relaxed = true)
        service.outputAuthorityGate = SharedOutputAuthorityGate(bootCount = 41L, processSessionToken = "p3e-test").apply {
            isEnabled = false
        }
        service.testCanonicalBridgeResolutionOverride = { CanonicalBridgeResolution.Inactive }
        return service
    }

    private suspend fun awaitLatch(latch: CompletableDeferred<Unit>, timeoutMs: Long = 4000L) {
        withTimeout(timeoutMs) {
            while (!latch.isCompleted) {
                ShadowLooper.idleMainLooper()
                delay(10L)
            }
        }
        ShadowLooper.idleMainLooper()
    }

    private suspend fun startAndDismissLegacyAlarm(
        alarm: Alarm,
        scheduledAt: Long,
        refireCount: Int = 0,
        prefs: PreferencesManager = createMockPreferences()
    ): AlarmService {
        val fireId = AlarmIncidentEvent.fireIdFor(alarm.id, scheduledAt)
        val service = createService(prefs)
        val startDone = CompletableDeferred<Unit>()
        service.testStartAlarmCompletionLatch = startDone
        service.onStartCommand(
            Intent(context, AlarmService::class.java).apply {
                action = AlarmService.ACTION_START_ALARM
                putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarm.id)
                putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, scheduledAt)
                putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, fireId)
                if (refireCount > 0) {
                    putExtra(AlarmService.EXTRA_WAKE_CONFIRM_REFIRE_COUNT, refireCount)
                }
            },
            0,
            1
        )
        awaitLatch(startDone)
        assertTrue("Alarm ${alarm.id} must start audio on legacy path", service.testAudioStarted.get())

        val dismissDone = CompletableDeferred<Unit>()
        service.testOnStopSelfCalled = { dismissDone.complete(Unit) }
        service.onStartCommand(
            Intent(context, AlarmService::class.java).apply {
                action = AlarmService.ACTION_DISMISS
                putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarm.id)
                putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, scheduledAt)
                putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, fireId)
            },
            0,
            2
        )
        awaitLatch(dismissDone)
        return service
    }

    private fun buildWorker(
        alarmId: Long,
        scheduledAt: Long,
        fireId: String = AlarmIncidentEvent.fireIdFor(alarmId, scheduledAt),
        refireCount: Int = 0,
        stepToken: String? = null,
        prefs: PreferencesManager = createMockPreferences(),
        runAttemptCount: Int = 0
    ): WakeConfirmWorker {
        val resolvedToken = stepToken ?: WakeConfirmOccurrenceStore.findRecord(context, alarmId, scheduledAt)?.stepToken.orEmpty()
        return TestListenableWorkerBuilder<WakeConfirmWorker>(context)
            .setInputData(
                workDataOf(
                    WakeConfirmWorker.KEY_ALARM_ID to alarmId,
                    WakeConfirmWorker.KEY_ALARM_FIRE_ID to fireId,
                    WakeConfirmWorker.KEY_SCHEDULED_AT to scheduledAt,
                    WakeConfirmWorker.KEY_REFIRE_COUNT to refireCount,
                    WakeConfirmWorker.KEY_STEP_TOKEN to resolvedToken
                )
            )
            .setRunAttemptCount(runAttemptCount)
            .setWorkerFactory(object : WorkerFactory() {
                override fun createWorker(
                    appContext: Context,
                    workerClassName: String,
                    workerParameters: WorkerParameters
                ) = WakeConfirmWorker(
                    context = appContext,
                    workerParams = workerParameters,
                    alarmRepository = alarmRepository,
                    preferencesManager = prefs,
                    alarmIncidentRepository = incidentRepository
                ).apply {
                    confirmWaitMsOverride = 50L
                    pollIntervalMsOverride = 10L
                    authorityGateOverride = SharedOutputAuthorityGate(
                        bootCount = 41L,
                        processSessionToken = "p3e-worker-test"
                    ).apply { isEnabled = false }
                }
            })
            .build()
    }

    private fun deliverViaReceiver(intent: Intent, prefs: PreferencesManager = createMockPreferences()): Intent? {
        testAlarmRepository = alarmRepository
        testIncidentRepository = incidentRepository
        testLegacyWakeCheckRefirePreferencesManager = prefs
        try {
            AlarmReceiver().onReceive(context, intent)
        } finally {
            testAlarmRepository = null
            testIncidentRepository = null
            testLegacyWakeCheckRefirePreferencesManager = null
        }
        return shadowOf(app).nextStartedService
    }

    // 1. End-to-end Legacy WakeCheck background refire via AlarmManager.setAlarmClock -> AlarmReceiver -> AlarmService audio
    @Test
    fun `01 legacy wake check timeout schedules setAlarmClock and delivers via AlarmReceiver to AlarmService without canonical sessions`() = runBlocking {
        assertFalse("Production Bridge must default OFF", SessionRuntimeBridgeAuthority().isBridgeActive())
        val alarm = insertTestAlarm(id = 101L)
        val prefs = createMockPreferences(showAlarmClockIcon = true)

        startAndDismissLegacyAlarm(alarm, trig1, prefs = prefs)
        drainStartedIntents()

        val w0 = buildWorker(alarm.id, trig1, refireCount = 0, prefs = prefs)
        assertEquals(ListenableWorker.Result.success(), w0.doWork())

        // Worker must NOT directly call startForegroundService
        assertNull("Worker must not call startForegroundService directly", shadowOf(app).nextStartedService)

        val shadowAm = shadowOf(context.getSystemService(AlarmManager::class.java))
        val scheduled = shadowAm.nextScheduledAlarm
        assertNotNull("Worker must register exact alarm on OS AlarmManager", scheduled)
        assertNotNull("showAlarmClockIcon=true must use setAlarmClock", scheduled!!.showIntent)

        val piIntent = shadowOf(scheduled.operation).savedIntent
        assertEquals(AlarmService.ACTION_LEGACY_WAKE_CHECK_REFIRE, piIntent.action)
        assertEquals(alarm.id, piIntent.getLongExtra(AlarmScheduler.EXTRA_ALARM_ID, -1L))
        assertEquals(trig1, piIntent.getLongExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, -1L))
        assertEquals(1, piIntent.getIntExtra(AlarmService.EXTRA_WAKE_CONFIRM_REFIRE_COUNT, -1))
        assertEquals(alarm.generation, piIntent.getIntExtra(AlarmScheduler.EXTRA_EXPECTED_GENERATION, -1))
        assertEquals(9L, piIntent.getLongExtra(AlarmScheduler.EXTRA_RESTORE_EPOCH, -1L))

        shadowAm.scheduledAlarms.clear()
        val serviceIntent = deliverViaReceiver(piIntent, prefs)
        assertNotNull("AlarmReceiver must start AlarmService", serviceIntent)
        assertEquals(AlarmService.ACTION_START_ALARM, serviceIntent!!.action)
        assertEquals(1, serviceIntent.getIntExtra(AlarmService.EXTRA_WAKE_CONFIRM_REFIRE_COUNT, -1))

        val refireService = createService(prefs)
        val startDone = CompletableDeferred<Unit>()
        refireService.testStartAlarmCompletionLatch = startDone
        refireService.onStartCommand(serviceIntent, 0, 3)
        awaitLatch(startDone)

        assertTrue("Legacy refire must start actual audio in AlarmService", refireService.testAudioStarted.get())
        assertEquals("Legacy path must NOT create Canonical sessions", 0, db.alarmSessionDao().getNonCompletedSessionsDesc().size)
        assertNull("Legacy path must NOT create Canonical sessions", db.alarmSessionDao().getLatestSessionForAlarm(alarm.id))

        val recAfter = WakeConfirmOccurrenceStore.findRecord(context, alarm.id, trig1)!!
        assertEquals(1, recAfter.deliveredRefireCount)
        assertEquals(0, recAfter.pendingRefireOsScheduleCount)
    }

    // 2. showAlarmClockIcon=false uses setExactAndAllowWhileIdle and delivers cleanly
    @Test
    fun `02 showAlarmClockIcon false uses setExactAndAllowWhileIdle and starts AlarmService`() = runBlocking {
        val alarm = insertTestAlarm(id = 102L)
        val prefs = createMockPreferences(showAlarmClockIcon = false)
        startAndDismissLegacyAlarm(alarm, trig1, prefs = prefs)
        drainStartedIntents()

        assertEquals(ListenableWorker.Result.success(), buildWorker(alarm.id, trig1, prefs = prefs).doWork())
        val shadowAm = shadowOf(context.getSystemService(AlarmManager::class.java))
        val scheduled = shadowAm.nextScheduledAlarm
        assertNotNull(scheduled)
        assertNull("showAlarmClockIcon=false must use setExactAndAllowWhileIdle", scheduled!!.showIntent)

        val piIntent = shadowOf(scheduled.operation).savedIntent
        val serviceIntent = deliverViaReceiver(piIntent, prefs)
        assertNotNull(serviceIntent)
        assertEquals(AlarmService.ACTION_START_ALARM, serviceIntent!!.action)
    }

    // 3. PendingIntent uniqueness prevents collisions with normal alarm, canonical refire, or other steps/occurrences
    @Test
    fun `03 legacy wake check PendingIntent is strictly isolated from normal alarms canonical refires and siblings`() {
        val fire1 = AlarmIncidentEvent.fireIdFor(103L, trig1)
        val fire2 = AlarmIncidentEvent.fireIdFor(103L, trig2)

        val legacyR1 = AlarmFireDismissContract.legacyWakeCheckRefireBroadcastPendingIntent(
            context, 103L, trig1, fire1, refireCount = 1, expectedGeneration = 2, restoreEpoch = 9L
        )
        val legacyR2 = AlarmFireDismissContract.legacyWakeCheckRefireBroadcastPendingIntent(
            context, 103L, trig1, fire1, refireCount = 2, expectedGeneration = 2, restoreEpoch = 9L
        )
        val legacyOcc2 = AlarmFireDismissContract.legacyWakeCheckRefireBroadcastPendingIntent(
            context, 103L, trig2, fire2, refireCount = 1, expectedGeneration = 2, restoreEpoch = 9L
        )
        val normalIntent = Intent(context, AlarmReceiver::class.java).apply {
            putExtra(AlarmScheduler.EXTRA_ALARM_ID, 103L)
            putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, trig1)
            putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, fire1)
        }
        val normalAlarm = PendingIntent.getBroadcast(
            context,
            103,
            normalIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val canonicalRefire = AlarmFireDismissContract.wakeCheckRefireBroadcastPendingIntent(
            context, 103L, trig1, fire1, "sess-1", 1L, 2, 1, "103:$trig1"
        )

        val allPis = listOf(legacyR1, legacyR2, legacyOcc2, normalAlarm, canonicalRefire)
        assertEquals("All PendingIntent objects must be distinct", 5, allPis.distinct().size)

        // Cancelling legacyR1 must leave all others intact in PendingIntent lookup
        AlarmScheduler.cancelLegacyWakeCheckRefireExactAlarm(context, 103L, trig1, fire1, 1)
        assertNull(AlarmFireDismissContract.lookupLegacyWakeCheckRefireBroadcastPendingIntent(context, 103L, trig1, fire1, 1))
        assertNotNull(AlarmFireDismissContract.lookupLegacyWakeCheckRefireBroadcastPendingIntent(context, 103L, trig1, fire1, 2))
        assertNotNull(AlarmFireDismissContract.lookupLegacyWakeCheckRefireBroadcastPendingIntent(context, 103L, trig2, fire2, 1))
        assertNotNull(AlarmFireDismissContract.lookupWakeCheckRefireBroadcastPendingIntent(context, 103L, trig1, fire1, "sess-1", 1L, 2, 1, "103:$trig1"))
        val existingNormal = PendingIntent.getBroadcast(
            context,
            103,
            normalIntent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )
        assertNotNull("Cancelling legacy WakeCheck refire must not cancel normal alarm PendingIntent", existingNormal)
    }

    // 4. Duplicate broadcast delivery is rejected atomically (no double audio)
    @Test
    fun `04 duplicate AlarmManager broadcast delivery for same legacy refire step is rejected`() = runBlocking {
        val alarm = insertTestAlarm(id = 104L)
        startAndDismissLegacyAlarm(alarm, trig1)
        drainStartedIntents()

        assertEquals(ListenableWorker.Result.success(), buildWorker(alarm.id, trig1).doWork())
        val shadowAm = shadowOf(context.getSystemService(AlarmManager::class.java))
        val piIntent = shadowOf(shadowAm.nextScheduledAlarm!!.operation).savedIntent
        shadowAm.scheduledAlarms.clear()

        val firstStart = deliverViaReceiver(Intent(piIntent))
        assertNotNull("First broadcast delivery must start AlarmService", firstStart)

        val duplicateStart = deliverViaReceiver(Intent(piIntent))
        assertNull("Duplicate broadcast delivery for same refire step MUST be rejected", duplicateStart)
    }

    // 5. Confirm, Snooze, Disable/Cancel cancel pending exact alarms and reject late delivery while preserving siblings
    @Test
    fun `05 confirm snooze and cancel revoke pending exact alarms and reject late delivery without touching siblings`() = runBlocking {
        val alarmA = insertTestAlarm(id = 105L)
        val alarmB = insertTestAlarm(id = 106L)
        startAndDismissLegacyAlarm(alarmA, trig1)
        startAndDismissLegacyAlarm(alarmB, trig1)
        drainStartedIntents()

        assertEquals(ListenableWorker.Result.success(), buildWorker(alarmA.id, trig1).doWork())
        assertEquals(ListenableWorker.Result.success(), buildWorker(alarmB.id, trig1).doWork())

        val fireA = AlarmIncidentEvent.fireIdFor(alarmA.id, trig1)
        val fireB = AlarmIncidentEvent.fireIdFor(alarmB.id, trig1)
        val piA = AlarmFireDismissContract.lookupLegacyWakeCheckRefireBroadcastPendingIntent(context, alarmA.id, trig1, fireA, 1)!!
        val lateIntentA = Intent(shadowOf(piA).savedIntent)

        // User confirms Alarm A awake -> cancels ONLY Alarm A's pending refire exact alarm
        val confirmRes = WakeConfirmActivity.handleConfirmAwakeDetailed(context, alarmA.id, trig1)
        assertTrue(confirmRes is WakeConfirmOccurrenceStore.ConfirmOccurrenceResult.Confirmed)
        assertNull(
            "Confirmed Alarm A PendingIntent must be cancelled",
            AlarmFireDismissContract.lookupLegacyWakeCheckRefireBroadcastPendingIntent(context, alarmA.id, trig1, fireA, 1)
        )
        assertNotNull(
            "Sibling Alarm B PendingIntent must remain intact",
            AlarmFireDismissContract.lookupLegacyWakeCheckRefireBroadcastPendingIntent(context, alarmB.id, trig1, fireB, 1)
        )
        assertNull("Late Alarm A broadcast after confirm MUST be rejected", deliverViaReceiver(lateIntentA))

        // Delete / Disable Alarm B via AlarmScheduler.cancelSuspending -> cancels Alarm B refire exact alarm
        buildRealScheduler().cancelSuspending(alarmB.id)
        assertNull(
            "Cancelled Alarm B PendingIntent must be cancelled",
            AlarmFireDismissContract.lookupLegacyWakeCheckRefireBroadcastPendingIntent(context, alarmB.id, trig1, fireB, 1)
        )
        val lateIntentB = AlarmFireDismissContract.legacyWakeCheckRefireBroadcastIntent(
            context, alarmB.id, trig1, fireB, 1, alarmB.generation, 9L
        )
        assertNull("Late Alarm B broadcast after cancelSuspending MUST be rejected", deliverViaReceiver(lateIntentB))
    }

    // 6. Newer occurrence supersedes older occurrence and preserves successor
    @Test
    fun `06 newer occurrence trig2 supersedes trig1 and rejects late trig1 broadcast while keeping trig2`() = runBlocking {
        val alarm = insertTestAlarm(id = 107L)
        startAndDismissLegacyAlarm(alarm, trig1)
        drainStartedIntents()
        assertEquals(ListenableWorker.Result.success(), buildWorker(alarm.id, trig1).doWork())
        val fire1 = AlarmIncidentEvent.fireIdFor(alarm.id, trig1)
        val lateTrig1Intent = Intent(
            shadowOf(
                AlarmFireDismissContract.lookupLegacyWakeCheckRefireBroadcastPendingIntent(context, alarm.id, trig1, fire1, 1)!!
            ).savedIntent
        )
        clearScheduledAlarms()

        // New primary occurrence trig2 fires and enters WakeConfirm
        startAndDismissLegacyAlarm(alarm, trig2)
        drainStartedIntents()

        assertNull("Late trig1 broadcast superseded by trig2 MUST be rejected", deliverViaReceiver(lateTrig1Intent))

        // trig2 still times out, schedules, and delivers normally
        assertEquals(ListenableWorker.Result.success(), buildWorker(alarm.id, trig2).doWork())
        val fire2 = AlarmIncidentEvent.fireIdFor(alarm.id, trig2)
        val pi2 = AlarmFireDismissContract.lookupLegacyWakeCheckRefireBroadcastPendingIntent(context, alarm.id, trig2, fire2, 1)
        assertNotNull("Successor trig2 refire exact alarm MUST remain armed", pi2)
        val started2 = deliverViaReceiver(shadowOf(pi2!!).savedIntent)
        assertNotNull("Successor trig2 refire MUST deliver", started2)
    }

    // 7. Exact alarm permission denied fails closed WITHOUT consuming single-use stepToken
    @Test
    fun `07 exact alarm permission denied fails closed before consuming stepToken`() = runBlocking {
        val alarm = insertTestAlarm(id = 108L)
        startAndDismissLegacyAlarm(alarm, trig1)
        drainStartedIntents()
        val initialRec = WakeConfirmOccurrenceStore.findRecord(context, alarm.id, trig1)!!

        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        val result = buildWorker(alarm.id, trig1).doWork()
        assertEquals(ListenableWorker.Result.failure(), result)

        val afterRec = WakeConfirmOccurrenceStore.findRecord(context, alarm.id, trig1)!!
        assertEquals("stepToken must NOT be consumed when permission denied", initialRec.stepToken, afterRec.stepToken)
        assertEquals(0, afterRec.highestClaimedRefire)
        assertEquals(0, afterRec.pendingRefireOsScheduleCount)
        assertTrue(
            "Permission denied must NOT schedule ACTION_LEGACY_WAKE_CHECK_REFIRE",
            shadowOf(context.getSystemService(AlarmManager::class.java)).scheduledAlarms.none {
                shadowOf(it.operation).savedIntent.action == AlarmService.ACTION_LEGACY_WAKE_CHECK_REFIRE
            }
        )
    }

    // 8. Crash/retry AFTER consumeRefireStep and BEFORE OS registration recovers cleanly (WorkManager retry + Boot/Health recovery + bounded cap)
    @Test
    fun `08 transient OS schedule failure after consumeRefireStep recovers via worker retry and cold recovery and respects bounded cap`() = runBlocking {
        val alarm = insertTestAlarm(id = 109L)
        startAndDismissLegacyAlarm(alarm, trig1)
        drainStartedIntents()
        val originalToken = WakeConfirmOccurrenceStore.findRecord(context, alarm.id, trig1)!!.stepToken

        // Transient failure during initial timeout -> consumes stepToken, marks pending OS schedule, returns retry()
        AlarmScheduler.testWakeCheckRefireOsScheduleOverride = { _, _, _ ->
            throw IllegalStateException("Transient AlarmManager IPC error")
        }
        val attempt1 = buildWorker(alarm.id, trig1, stepToken = originalToken, runAttemptCount = 0).doWork()
        assertEquals(ListenableWorker.Result.retry(), attempt1)

        val pendingRec = WakeConfirmOccurrenceStore.findRecord(context, alarm.id, trig1)!!
        assertEquals(1, pendingRec.highestClaimedRefire)
        assertEquals(1, pendingRec.pendingRefireOsScheduleCount)
        assertEquals(1, pendingRec.pendingRefireScheduleAttempts)

        // Recovery Path A: WorkManager retry succeeds without re-posting 60s prompt or losing step
        AlarmScheduler.testWakeCheckRefireOsScheduleOverride = null
        val retryRes = buildWorker(alarm.id, trig1, stepToken = originalToken, runAttemptCount = 1).doWork()
        assertEquals(ListenableWorker.Result.success(), retryRes)
        val recoveredRec = WakeConfirmOccurrenceStore.findRecord(context, alarm.id, trig1)!!
        assertEquals(0, recoveredRec.pendingRefireOsScheduleCount)
        assertNotNull(shadowOf(context.getSystemService(AlarmManager::class.java)).nextScheduledAlarm)

        // Recovery Path B: Cold-start recoverPendingEnqueues recovers pending OS schedule directly
        clearWakeConfirmStores()
        clearScheduledAlarms()
        val alarmB = insertTestAlarm(id = 110L)
        startAndDismissLegacyAlarm(alarmB, trig1)
        val tokenB = WakeConfirmOccurrenceStore.findRecord(context, alarmB.id, trig1)!!.stepToken
        AlarmScheduler.testWakeCheckRefireOsScheduleOverride = { _, _, _ ->
            throw IllegalStateException("Simulated process death after consume")
        }
        assertEquals(ListenableWorker.Result.retry(), buildWorker(alarmB.id, trig1, stepToken = tokenB).doWork())
        AlarmScheduler.testWakeCheckRefireOsScheduleOverride = null

        val recoveredCount = WakeConfirmOccurrenceStore.recoverPendingLegacyRefireSchedules(
            context = context,
            alarmRepository = alarmRepository,
            trigger = WakeConfirmOccurrenceStore.RecoveryTrigger.PROCESS_DEATH,
            alarmIncidentRepository = incidentRepository,
            showAlarmClockIconOverride = true
        )
        assertEquals(1, recoveredCount)
        assertEquals(0, WakeConfirmOccurrenceStore.findRecord(context, alarmB.id, trig1)!!.pendingRefireOsScheduleCount)
        val piB = shadowOf(shadowOf(context.getSystemService(AlarmManager::class.java)).nextScheduledAlarm!!.operation).savedIntent
        assertNotNull(deliverViaReceiver(piB))

        // Bounded retry exhaustion cap (MAX_REFIRE_SCHEDULE_RETRIES = 3)
        clearWakeConfirmStores()
        clearScheduledAlarms()
        val alarmC = insertTestAlarm(id = 111L)
        startAndDismissLegacyAlarm(alarmC, trig1)
        val tokenC = WakeConfirmOccurrenceStore.findRecord(context, alarmC.id, trig1)!!.stepToken
        AlarmScheduler.testWakeCheckRefireOsScheduleOverride = { _, _, _ ->
            throw IllegalStateException("Persistent OS failure")
        }
        assertEquals(ListenableWorker.Result.retry(), buildWorker(alarmC.id, trig1, stepToken = tokenC, runAttemptCount = 0).doWork())
        assertEquals(ListenableWorker.Result.retry(), buildWorker(alarmC.id, trig1, stepToken = tokenC, runAttemptCount = 1).doWork())
        assertEquals(ListenableWorker.Result.failure(), buildWorker(alarmC.id, trig1, stepToken = tokenC, runAttemptCount = 2).doWork())
        val exhaustedRec = WakeConfirmOccurrenceStore.findRecord(context, alarmC.id, trig1)!!
        assertTrue("Exhausted retries must cancel lineage to avoid infinite retry", exhaustedRec.cancelled)
        assertEquals(0, exhaustedRec.pendingRefireOsScheduleCount)
    }

    // 9. Process death between OS AlarmManager registration and markLegacyRefireOsScheduled still delivers once
    @Test
    fun `09 process death after AlarmManager set and before markLegacyRefireOsScheduled delivers once cleanly`() = runBlocking {
        val alarm = insertTestAlarm(id = 112L)
        startAndDismissLegacyAlarm(alarm, trig1)
        val recBefore = WakeConfirmOccurrenceStore.findRecord(context, alarm.id, trig1)!!

        val consumed = WakeConfirmOccurrenceStore.consumeRefireStep(
            context, alarm.id, trig1, 0, recBefore.stepToken
        )
        assertTrue(consumed is WakeConfirmOccurrenceStore.RefireConsumeResult.Consumed)
        val fireId = AlarmIncidentEvent.fireIdFor(alarm.id, trig1)
        assertTrue(
            AlarmScheduler.scheduleLegacyWakeCheckRefireExactAlarm(
                context, alarm.id, trig1, fireId, 1, System.currentTimeMillis(), true, alarm.generation, 9L
            )
        )
        // Intentionally DO NOT call markLegacyRefireOsScheduled (simulating death right after setAlarmClock)
        assertEquals(1, WakeConfirmOccurrenceStore.findRecord(context, alarm.id, trig1)!!.pendingRefireOsScheduleCount)

        val piIntent = shadowOf(shadowOf(context.getSystemService(AlarmManager::class.java)).nextScheduledAlarm!!.operation).savedIntent
        assertNotNull("Broadcast must still deliver when pendingRefireOsScheduleCount==1", deliverViaReceiver(piIntent))
        val recAfter = WakeConfirmOccurrenceStore.findRecord(context, alarm.id, trig1)!!
        assertEquals(1, recAfter.deliveredRefireCount)
        assertEquals(0, recAfter.pendingRefireOsScheduleCount)
        assertNull("Duplicate after recovery delivery must still reject", deliverViaReceiver(piIntent))
    }

    // 10. SecurityException on OS schedule fails closed cleanly
    @Test
    fun `10 SecurityException during OS exact alarm scheduling fails closed permanently`() = runBlocking {
        val alarm = insertTestAlarm(id = 113L)
        startAndDismissLegacyAlarm(alarm, trig1)

        AlarmScheduler.testWakeCheckRefireOsScheduleOverride = { _, _, _ ->
            throw SecurityException("Revoked SCHEDULE_EXACT_ALARM mid-flight")
        }
        val res = buildWorker(alarm.id, trig1).doWork()
        assertEquals(ListenableWorker.Result.failure(), res)
        val rec = WakeConfirmOccurrenceStore.findRecord(context, alarm.id, trig1)!!
        assertTrue(rec.cancelled)
        assertEquals(0, rec.pendingRefireOsScheduleCount)
    }

    // 11. AlarmReceiver FGS failure posts fallback ONLY when eligible and non-stale, and rejects stale generation/epoch
    @Test
    fun `11 AlarmReceiver FGS failure posts fallback when eligible and skips fallback when stale generation or restoreEpoch`() = runBlocking {
        val alarm = insertTestAlarm(id = 114L, generation = 5, restoreEpoch = 9L)
        startAndDismissLegacyAlarm(alarm, trig1)
        buildWorker(alarm.id, trig1).doWork()

        val shadowAm = shadowOf(context.getSystemService(AlarmManager::class.java))
        val piIntent = shadowOf(shadowAm.nextScheduledAlarm!!.operation).savedIntent

        val nm = context.getSystemService(NotificationManager::class.java)
        nm.cancelAll()

        // Case A: Stale generation rejects fallback even when FGS fails
        val staleGenIntent = Intent(piIntent).apply {
            putExtra(AlarmScheduler.EXTRA_EXPECTED_GENERATION, 1) // Alarm has generation 5
        }
        val recordedStale = CompletableDeferred<Unit>()
        testLegacyWakeCheckRefireServiceStarter = { throw RuntimeException("Simulated FGS denial") }
        testOnIncidentRecordedCompletion = { recordedStale.complete(Unit) }
        deliverViaReceiver(staleGenIntent)
        awaitLatch(recordedStale)
        assertTrue("Stale generation MUST NOT post AlarmFullScreenFallback", shadowOf(nm).allNotifications.isEmpty())

        // Case B: Fresh eligible refire where FGS fails posts AlarmFullScreenFallback
        clearWakeConfirmStores()
        startAndDismissLegacyAlarm(alarm, trig2)
        buildWorker(alarm.id, trig2).doWork()
        val validIntent = shadowOf(shadowOf(context.getSystemService(AlarmManager::class.java)).nextScheduledAlarm!!.operation).savedIntent

        val recordedValid = CompletableDeferred<Unit>()
        testLegacyWakeCheckRefireServiceStarter = { throw RuntimeException("Simulated FGS denial") }
        testOnIncidentRecordedCompletion = { recordedValid.complete(Unit) }
        deliverViaReceiver(validIntent)
        awaitLatch(recordedValid)
        assertFalse("Eligible FGS failure MUST post AlarmFullScreenFallback", shadowOf(nm).allNotifications.isEmpty())
    }

    // 12. Strict Legacy/Canonical separation: Canonical Bridge active rejects ACTION_LEGACY_WAKE_CHECK_REFIRE
    @Test
    fun `12 active canonical bridge rejects ACTION_LEGACY_WAKE_CHECK_REFIRE`() = runBlocking {
        val alarm = insertTestAlarm(id = 115L)
        startAndDismissLegacyAlarm(alarm, trig1)
        buildWorker(alarm.id, trig1).doWork()
        val piIntent = shadowOf(shadowOf(context.getSystemService(AlarmManager::class.java)).nextScheduledAlarm!!.operation).savedIntent

        testCanonicalBridgeAuthorityOverride = SessionRuntimeBridgeAuthority.createTestActiveAuthority()
        assertNull(
            "Active Canonical Bridge MUST reject ACTION_LEGACY_WAKE_CHECK_REFIRE",
            deliverViaReceiver(piIntent)
        )
    }

    // =========================================================================
    // P3-F RED/GREEN Tests — Fix A & Fix B
    // =========================================================================

    private fun buildBootRescheduleWorker(
        repo: AlarmRepository,
        prefs: PreferencesManager = createMockPreferences(),
        runAttemptCount: Int = 0
    ): BootRescheduleWorker {
        val mockScheduler = mockk<AlarmScheduler>(relaxed = true).apply {
            coEvery { rescheduleAllInBatches(any(), any()) } returns
                com.sysadmindoc.alarmclock.domain.ScheduleOutcome.BatchResult(0, 0, 0, 0, emptyMap())
        }
        return TestListenableWorkerBuilder<BootRescheduleWorker>(context)
            .setInputData(workDataOf("source_action" to Intent.ACTION_BOOT_COMPLETED))
            .setRunAttemptCount(runAttemptCount)
            .setWorkerFactory(object : WorkerFactory() {
                override fun createWorker(
                    appContext: Context,
                    workerClassName: String,
                    workerParameters: WorkerParameters
                ) = BootRescheduleWorker(
                    context = appContext,
                    workerParams = workerParameters,
                    alarmScheduler = mockScheduler,
                    scheduleAuthorityReconciler = null,
                    routeAuthority = ProductionSchedulingRouteAuthority(),
                    alarmRepository = repo,
                    preferencesManager = prefs
                )
            })
            .build()
    }

    private fun buildHealthWorker(
        repo: AlarmRepository,
        prefs: PreferencesManager = createMockPreferences(),
        runAttemptCount: Int = 0
    ): AlarmHealthWorker {
        val mockScheduler = mockk<AlarmScheduler>(relaxed = true).apply {
            coEvery { rescheduleAllInBatches(any(), any()) } returns
                com.sysadmindoc.alarmclock.domain.ScheduleOutcome.BatchResult(0, 0, 0, 0, emptyMap())
        }
        return TestListenableWorkerBuilder<AlarmHealthWorker>(context)
            .setInputData(workDataOf(AlarmHealthWorker.KEY_SKIP_RESCHEDULE to true))
            .setRunAttemptCount(runAttemptCount)
            .setWorkerFactory(object : WorkerFactory() {
                override fun createWorker(
                    appContext: Context,
                    workerClassName: String,
                    workerParameters: WorkerParameters
                ) = AlarmHealthWorker(
                    context = appContext,
                    workerParams = workerParameters,
                    alarmRepository = repo,
                    alarmScheduler = mockScheduler,
                    scheduleAuthorityReconciler = mockk(relaxed = true),
                    routeAuthority = ProductionSchedulingRouteAuthority()
                )
            })
            .build()
    }

    private fun buildWorkerWithRepo(
        repo: AlarmRepository,
        alarmId: Long,
        scheduledAt: Long,
        fireId: String = AlarmIncidentEvent.fireIdFor(alarmId, scheduledAt),
        refireCount: Int = 0,
        stepToken: String? = null,
        prefs: PreferencesManager = createMockPreferences(),
        runAttemptCount: Int = 0
    ): WakeConfirmWorker {
        val resolvedToken = stepToken ?: WakeConfirmOccurrenceStore.findRecord(context, alarmId, scheduledAt)?.stepToken.orEmpty()
        return TestListenableWorkerBuilder<WakeConfirmWorker>(context)
            .setInputData(
                workDataOf(
                    WakeConfirmWorker.KEY_ALARM_ID to alarmId,
                    WakeConfirmWorker.KEY_ALARM_FIRE_ID to fireId,
                    WakeConfirmWorker.KEY_SCHEDULED_AT to scheduledAt,
                    WakeConfirmWorker.KEY_REFIRE_COUNT to refireCount,
                    WakeConfirmWorker.KEY_STEP_TOKEN to resolvedToken
                )
            )
            .setRunAttemptCount(runAttemptCount)
            .setWorkerFactory(object : WorkerFactory() {
                override fun createWorker(
                    appContext: Context,
                    workerClassName: String,
                    workerParameters: WorkerParameters
                ) = WakeConfirmWorker(
                    context = appContext,
                    workerParams = workerParameters,
                    alarmRepository = repo,
                    preferencesManager = prefs,
                    alarmIncidentRepository = incidentRepository
                ).apply {
                    confirmWaitMsOverride = 50L
                    pollIntervalMsOverride = 10L
                    authorityGateOverride = SharedOutputAuthorityGate(
                        bootCount = 41L,
                        processSessionToken = "p3f-worker-test"
                    ).apply { isEnabled = false }
                }
            })
            .build()
    }

    // 13. Fix A: Transient getById failure during cold recovery / WakeConfirmWorker does NOT cancel and recovers cleanly once readable
    @Test
    fun `13 fix A transient getById failure preserves pending state schedules bounded retry and recovers once readable`() = runBlocking {
        val alarm = insertTestAlarm(id = 116L)
        val prefs = createMockPreferences(showAlarmClockIcon = true)
        startAndDismissLegacyAlarm(alarm, trig1, prefs = prefs)
        drainStartedIntents()

        val token = WakeConfirmOccurrenceStore.findRecord(context, alarm.id, trig1)!!.stepToken
        // Simulate process death right after consumeRefireStep (before OS exact alarm scheduling)
        assertTrue(
            WakeConfirmOccurrenceStore.consumeRefireStep(context, alarm.id, trig1, 0, token)
                is WakeConfirmOccurrenceStore.RefireConsumeResult.Consumed
        )
        clearScheduledAlarms()

        val transientRepo = spyk(alarmRepository).apply {
            coEvery { getById(alarm.id) } throws IllegalStateException("Transient Room read I/O error")
        }

        // Cold recovery via BootRescheduleWorker encounters transient DB read error -> must NOT mark cancelled, must return retry()
        val bootRes = buildBootRescheduleWorker(transientRepo, prefs = prefs, runAttemptCount = 0).doWork()
        assertEquals("BootRescheduleWorker MUST return Result.retry() on transient getById failure", ListenableWorker.Result.retry(), bootRes)

        val recAfterTransient = WakeConfirmOccurrenceStore.findRecord(context, alarm.id, trig1)!!
        assertFalse("Transient getById failure MUST NOT mark occurrence cancelled=true", recAfterTransient.cancelled)
        assertEquals("Pending OS schedule count MUST remain 1 during transient failure", 1, recAfterTransient.pendingRefireOsScheduleCount)
        assertEquals("Retry attempt counter must advance to 1", 1, recAfterTransient.pendingRefireScheduleAttempts)
        assertNull("Transient failure must NOT schedule on AlarmManager", shadowOf(context.getSystemService(AlarmManager::class.java)).nextScheduledAlarm)

        // Now Room read recovers -> AlarmHealthWorker recovers cleanly and delivers EXACTLY ONCE
        val healthRes = buildHealthWorker(alarmRepository, prefs = prefs, runAttemptCount = 0).doWork()
        assertEquals(ListenableWorker.Result.success(), healthRes)
        val recRecovered = WakeConfirmOccurrenceStore.findRecord(context, alarm.id, trig1)!!
        assertFalse(recRecovered.cancelled)
        assertEquals(0, recRecovered.pendingRefireOsScheduleCount)

        val piIntent = shadowOf(shadowOf(context.getSystemService(AlarmManager::class.java)).nextScheduledAlarm!!.operation).savedIntent
        assertNotNull("Recovered exact alarm MUST deliver once", deliverViaReceiver(piIntent, prefs))
        assertNull("Duplicate after recovery MUST reject", deliverViaReceiver(piIntent, prefs))

        // Also verify WakeConfirmWorker itself returns Result.retry() without consuming stepToken on transient getById exception
        clearWakeConfirmStores()
        clearScheduledAlarms()
        val alarmB = insertTestAlarm(id = 1161L)
        startAndDismissLegacyAlarm(alarmB, trig1, prefs = prefs)
        clearScheduledAlarms()
        val tokenB = WakeConfirmOccurrenceStore.findRecord(context, alarmB.id, trig1)!!.stepToken
        val failingWorkerRepo = spyk(alarmRepository).apply {
            coEvery { getById(alarmB.id) } throws IllegalStateException("Transient Room read error in worker")
        }
        val workerAttempt1 = buildWorkerWithRepo(failingWorkerRepo, alarmB.id, trig1, stepToken = tokenB, prefs = prefs, runAttemptCount = 0).doWork()
        assertEquals("WakeConfirmWorker MUST return Result.retry() on transient getById failure", ListenableWorker.Result.retry(), workerAttempt1)
        val recBAfterFailure = WakeConfirmOccurrenceStore.findRecord(context, alarmB.id, trig1)!!
        assertEquals("stepToken must NOT be consumed on transient getById failure", tokenB, recBAfterFailure.stepToken)
        assertFalse(recBAfterFailure.cancelled)

        // Succeeds on subsequent readable run
        val workerAttempt2 = buildWorkerWithRepo(alarmRepository, alarmB.id, trig1, stepToken = tokenB, prefs = prefs, runAttemptCount = 1).doWork()
        assertEquals(ListenableWorker.Result.success(), workerAttempt2)
        val piIntentB = shadowOf(shadowOf(context.getSystemService(AlarmManager::class.java)).nextScheduledAlarm!!.operation).savedIntent
        assertNotNull(deliverViaReceiver(piIntentB, prefs))
    }

    // 14. Fix A: CancellationException on getById MUST propagate without consuming retry attempts or setting cancelled
    @Test
    fun `14 fix A CancellationException on getById rethrows without consuming retry attempt or setting cancelled`() = runBlocking {
        val alarm = insertTestAlarm(id = 117L)
        startAndDismissLegacyAlarm(alarm, trig1)
        val token = WakeConfirmOccurrenceStore.findRecord(context, alarm.id, trig1)!!.stepToken
        assertTrue(
            WakeConfirmOccurrenceStore.consumeRefireStep(context, alarm.id, trig1, 0, token)
                is WakeConfirmOccurrenceStore.RefireConsumeResult.Consumed
        )
        clearScheduledAlarms()

        val cancelledRepo = spyk(alarmRepository).apply {
            coEvery { getById(alarm.id) } throws CancellationException("Simulated coroutine cancellation")
        }

        var caughtCancellation = false
        try {
            WakeConfirmOccurrenceStore.recoverPendingLegacyRefireSchedules(
                context = context,
                alarmRepository = cancelledRepo,
                trigger = WakeConfirmOccurrenceStore.RecoveryTrigger.PROCESS_DEATH,
                alarmIncidentRepository = incidentRepository
            )
        } catch (_: CancellationException) {
            caughtCancellation = true
        }
        assertTrue("CancellationException MUST propagate out of recoverPendingLegacyRefireSchedules", caughtCancellation)

        val recAfter = WakeConfirmOccurrenceStore.findRecord(context, alarm.id, trig1)!!
        assertFalse("CancellationException MUST NOT set cancelled=true", recAfter.cancelled)
        assertEquals("CancellationException MUST NOT consume retry attempt", 0, recAfter.pendingRefireScheduleAttempts)
        assertEquals("Pending OS schedule count MUST remain 1", 1, recAfter.pendingRefireOsScheduleCount)
    }

    // 15. Fix A: Confirmed deleted cancels permanently; persistent transient failure exhausts cap with identifiable reason and stops retrying
    @Test
    fun `15 fix A confirmed missing cancels permanently while persistent transient errors exhaust cap with identifiable reason`() = runBlocking {
        // Part A: Confirmed missing (getById returns null) -> permanent cancel, no ring, identifiable reason
        val alarmMissing = insertTestAlarm(id = 118L)
        startAndDismissLegacyAlarm(alarmMissing, trig1)
        val tokenMissing = WakeConfirmOccurrenceStore.findRecord(context, alarmMissing.id, trig1)!!.stepToken
        assertTrue(
            WakeConfirmOccurrenceStore.consumeRefireStep(context, alarmMissing.id, trig1, 0, tokenMissing)
                is WakeConfirmOccurrenceStore.RefireConsumeResult.Consumed
        )
        clearScheduledAlarms()

        alarmRepository.deleteById(alarmMissing.id)
        val bootMissingRes = buildBootRescheduleWorker(alarmRepository, runAttemptCount = 0).doWork()
        assertEquals("Confirmed missing alarm is permanently resolved, no retry needed", ListenableWorker.Result.success(), bootMissingRes)
        val recMissing = WakeConfirmOccurrenceStore.findRecord(context, alarmMissing.id, trig1)!!
        assertTrue("Confirmed missing alarm MUST be permanently cancelled", recMissing.cancelled)
        assertEquals(0, recMissing.pendingRefireOsScheduleCount)
        assertNull(shadowOf(context.getSystemService(AlarmManager::class.java)).nextScheduledAlarm)

        // Part B: Persistent transient getById failure hits MAX_REFIRE_SCHEDULE_RETRIES (3) -> cancelled=true, identifiable exhaustion reason, stops retrying
        clearWakeConfirmStores()
        clearScheduledAlarms()
        val alarmExhaust = insertTestAlarm(id = 1181L)
        startAndDismissLegacyAlarm(alarmExhaust, trig1)
        val tokenExhaust = WakeConfirmOccurrenceStore.findRecord(context, alarmExhaust.id, trig1)!!.stepToken
        assertTrue(
            WakeConfirmOccurrenceStore.consumeRefireStep(context, alarmExhaust.id, trig1, 0, tokenExhaust)
                is WakeConfirmOccurrenceStore.RefireConsumeResult.Consumed
        )
        clearScheduledAlarms()

        val alwaysFailingRepo = spyk(alarmRepository).apply {
            coEvery { getById(alarmExhaust.id) } throws IllegalStateException("Persistent Room failure")
        }

        // Attempt 1 & 2 stay retryable
        assertEquals(ListenableWorker.Result.retry(), buildBootRescheduleWorker(alwaysFailingRepo, runAttemptCount = 0).doWork())
        assertFalse(WakeConfirmOccurrenceStore.findRecord(context, alarmExhaust.id, trig1)!!.cancelled)
        assertEquals(1, WakeConfirmOccurrenceStore.findRecord(context, alarmExhaust.id, trig1)!!.pendingRefireScheduleAttempts)

        assertEquals(ListenableWorker.Result.retry(), buildHealthWorker(alwaysFailingRepo, runAttemptCount = 1).doWork())
        assertFalse(WakeConfirmOccurrenceStore.findRecord(context, alarmExhaust.id, trig1)!!.cancelled)
        assertEquals(2, WakeConfirmOccurrenceStore.findRecord(context, alarmExhaust.id, trig1)!!.pendingRefireScheduleAttempts)

        // Attempt 3 reaches MAX_REFIRE_SCHEDULE_RETRIES (3) -> permanently cancelled with identifiable exhaustion reason and stops retrying
        val attempt3Res = buildBootRescheduleWorker(alwaysFailingRepo, runAttemptCount = 2).doWork()
        assertEquals(ListenableWorker.Result.failure(), attempt3Res)
        val exhaustedRec = WakeConfirmOccurrenceStore.findRecord(context, alarmExhaust.id, trig1)!!
        assertTrue("Exhausted retries must cancel lineage", exhaustedRec.cancelled)
        assertEquals(0, exhaustedRec.pendingRefireOsScheduleCount)
        assertEquals(WakeConfirmWorker.MAX_REFIRE_SCHEDULE_RETRIES, exhaustedRec.pendingRefireScheduleAttempts)
        val incidents = incidentRepository.getRecent(30)
        assertTrue(
            "Exhaustion must record identifiable WAKE_CONFIRM_REFIRE_RETRY_EXHAUSTED reason",
            incidents.any {
                it.alarmId == alarmExhaust.id &&
                    it.reasonCode.contains("WAKE_CONFIRM_REFIRE_RETRY_EXHAUSTED")
            }
        )
        // Subsequent sweep has nothing pending to retry -> Result.success()
        assertEquals(ListenableWorker.Result.success(), buildBootRescheduleWorker(alwaysFailingRepo, runAttemptCount = 0).doWork())
    }

    // 16. Fix B: Stale generation/epoch delivery on same (alarmId, scheduledAt, refireCount) does NOT consume current one-shot claim
    @Test
    fun `16 fix B stale generation or epoch broadcast does not consume claim allowing valid delivery once then duplicate reject`() = runBlocking {
        val alarm = insertTestAlarm(id = 119L, generation = 5, restoreEpoch = 9L)
        startAndDismissLegacyAlarm(alarm, trig1)
        drainStartedIntents()

        assertEquals(ListenableWorker.Result.success(), buildWorker(alarm.id, trig1).doWork())
        val validPiIntent = shadowOf(shadowOf(context.getSystemService(AlarmManager::class.java)).nextScheduledAlarm!!.operation).savedIntent

        // 1a: Stale expectedGeneration on identical (alarmId, scheduledAt, refireCount=1) WITHOUT clearing store or changing time
        val staleGenIntent = Intent(validPiIntent).apply {
            putExtra(AlarmScheduler.EXTRA_EXPECTED_GENERATION, 1)
        }
        assertNull("Stale generation delivery MUST be rejected", deliverViaReceiver(staleGenIntent))
        val recAfterStaleGen = WakeConfirmOccurrenceStore.findRecord(context, alarm.id, trig1)!!
        assertEquals("Stale generation MUST NOT increment deliveredRefireCount", 0, recAfterStaleGen.deliveredRefireCount)
        assertEquals("Stale generation MUST preserve highestClaimedRefire=1", 1, recAfterStaleGen.highestClaimedRefire)
        assertEquals("OS schedule count remains 0 after Worker scheduled PI", 0, recAfterStaleGen.pendingRefireOsScheduleCount)
        assertFalse(recAfterStaleGen.cancelled)

        // 1b: Stale restoreEpoch on identical (alarmId, scheduledAt, refireCount=1)
        val staleEpochIntent = Intent(validPiIntent).apply {
            putExtra(AlarmScheduler.EXTRA_RESTORE_EPOCH, 8L)
        }
        assertNull("Stale restoreEpoch delivery MUST be rejected", deliverViaReceiver(staleEpochIntent))
        val recAfterStaleEpoch = WakeConfirmOccurrenceStore.findRecord(context, alarm.id, trig1)!!
        assertEquals("Stale epoch MUST NOT increment deliveredRefireCount", 0, recAfterStaleEpoch.deliveredRefireCount)
        assertEquals("Stale epoch MUST preserve highestClaimedRefire=1", 1, recAfterStaleEpoch.highestClaimedRefire)
        assertFalse(recAfterStaleEpoch.cancelled)

        // 2: Valid delivery succeeds EXACTLY ONCE
        val validStart = deliverViaReceiver(Intent(validPiIntent))
        assertNotNull("Valid delivery AFTER stale deliveries MUST still be claimed and start service", validStart)
        val recAfterValid = WakeConfirmOccurrenceStore.findRecord(context, alarm.id, trig1)!!
        assertEquals(1, recAfterValid.deliveredRefireCount)
        assertEquals(0, recAfterValid.pendingRefireOsScheduleCount)

        // 3: Duplicate valid delivery is rejected with 0 extra output
        assertNull("Duplicate valid delivery MUST be rejected", deliverViaReceiver(Intent(validPiIntent)))
    }

    // 17. Fix B: restoreEpoch DB read error fails closed everywhere without treating failure as 0L, while legacy JSON without fields remains distinct
    @Test
    fun `17 fix B restoreEpoch DB read failure fails closed without matching 0L while legacy absent metadata remains distinct`() = runBlocking {
        val alarm = insertTestAlarm(id = 121L, generation = 5, restoreEpoch = 9L)
        startAndDismissLegacyAlarm(alarm, trig1)
        assertEquals(ListenableWorker.Result.success(), buildWorker(alarm.id, trig1).doWork())
        val validIntent = shadowOf(shadowOf(context.getSystemService(AlarmManager::class.java)).nextScheduledAlarm!!.operation).savedIntent

        val failingAuthDao = spyk(db.scheduleAuthorityDao()) {
            coEvery { getMetaById(any()) } throws IllegalStateException("Simulated authority meta DB read failure")
        }
        val failingDb = spyk(db) {
            every { scheduleAuthorityDao() } returns failingAuthDao
        }
        val failingEpochRepo = AlarmRepository(failingDb, db.alarmDao(), db.alarmGroupDao())

        // Subcase A: AlarmReceiver FGS failure fallback must FAIL CLOSED when getMetaById(1) throws
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.cancelAll()
        val recordedFallback = CompletableDeferred<Unit>()
        testAlarmRepository = failingEpochRepo
        testIncidentRepository = incidentRepository
        testLegacyWakeCheckRefirePreferencesManager = createMockPreferences()
        testLegacyWakeCheckRefireServiceStarter = { throw RuntimeException("Simulated FGS denial") }
        testOnIncidentRecordedCompletion = { if (!recordedFallback.isCompleted) recordedFallback.complete(Unit) }
        try {
            AlarmReceiver().onReceive(context, Intent(validIntent))
            awaitLatch(recordedFallback)
        } finally {
            testAlarmRepository = null
            testIncidentRepository = null
            testLegacyWakeCheckRefirePreferencesManager = null
            testLegacyWakeCheckRefireServiceStarter = null
            testOnIncidentRecordedCompletion = null
        }
        assertTrue("DB getMetaById failure in fallback MUST fail closed (no fallback notification)", shadowOf(nm).allNotifications.isEmpty())

        // Subcase B: AlarmService.validateIncomingStartCandidate must FAIL CLOSED when getMetaById(1) throws
        val svc = createService().apply { repository = failingEpochRepo }
        val startDone = CompletableDeferred<Unit>()
        svc.testStartAlarmCompletionLatch = startDone
        val serviceIntent = AlarmFireDismissContract.startServiceIntent(
            context = context,
            alarmId = alarm.id,
            scheduledAt = trig1,
            fireId = AlarmIncidentEvent.fireIdFor(alarm.id, trig1),
            restoreEpoch = 9L,
            expectedGeneration = 5
        ).apply {
            putExtra(AlarmService.EXTRA_WAKE_CONFIRM_REFIRE_COUNT, 1)
            putExtra(AlarmService.EXTRA_LEGACY_WAKE_CHECK_ENFORCE_GENERATION, true)
        }
        svc.onStartCommand(serviceIntent, 0, 1)
        awaitLatch(startDone)
        assertFalse("AlarmService MUST reject start when getMetaById(1) fails (not treat as 0L)", svc.testAudioStarted.get())
        assertTrue(
            incidentRepository.getRecent(20).any {
                it.alarmId == alarm.id && it.reasonCode == "STALE_FIRE_REJECTED_RESTORE_EPOCH_UNREADABLE"
            }
        )

        // Subcase C: Cold recovery must NOT stamp restoreEpoch=0L or permanently cancel when getMetaById(1) fails
        clearWakeConfirmStores()
        clearScheduledAlarms()
        val alarmC = insertTestAlarm(id = 122L, generation = 4, restoreEpoch = 9L)
        startAndDismissLegacyAlarm(alarmC, trig1)
        val tokenC = WakeConfirmOccurrenceStore.findRecord(context, alarmC.id, trig1)!!.stepToken
        AlarmScheduler.testWakeCheckRefireOsScheduleOverride = { _, _, _ ->
            throw IllegalStateException("Transient OS error")
        }
        assertEquals(ListenableWorker.Result.retry(), buildWorker(alarmC.id, trig1, stepToken = tokenC).doWork())
        AlarmScheduler.testWakeCheckRefireOsScheduleOverride = null
        clearScheduledAlarms()

        val failingEpochRecovery = WakeConfirmOccurrenceStore.recoverPendingLegacyRefireSchedules(
            context = context,
            alarmRepository = failingEpochRepo,
            trigger = WakeConfirmOccurrenceStore.RecoveryTrigger.PROCESS_DEATH,
            alarmIncidentRepository = incidentRepository
        )
        assertEquals(0, failingEpochRecovery)
        assertNull("Epoch DB read failure MUST NOT schedule intent with fallback 0L", shadowOf(context.getSystemService(AlarmManager::class.java)).nextScheduledAlarm)
        val recC = WakeConfirmOccurrenceStore.findRecord(context, alarmC.id, trig1)!!
        assertFalse("Epoch DB read failure MUST NOT permanently cancel occurrence", recC.cancelled)
        assertEquals(1, recC.pendingRefireOsScheduleCount)

        // Subcase D: Legacy JSON record without expectedGeneration/restoreEpoch + null meta row (absent, NOT error) remains distinct
        clearWakeConfirmStores()
        clearScheduledAlarms()
        db.openHelper.writableDatabase.execSQL("DELETE FROM schedule_authority_meta")
        val legacyJson = JSONObject().apply {
            put("schemaVersion", 1)
            put(
                "records",
                JSONArray().put(
                    JSONObject().apply {
                        put("alarmId", alarmC.id)
                        put("scheduledAt", trig1)
                        put("fireId", AlarmIncidentEvent.fireIdFor(alarmC.id, trig1))
                        put("parentDismissed", true)
                        put("dismissedAt", System.currentTimeMillis() - 70_000L)
                        put("wakeConfirmEnabled", true)
                        put("oneShotDisabledAllowed", true)
                        put("nextAuthorizedRefire", 2)
                        put("highestClaimedRefire", 1)
                        put("confirmed", false)
                        put("cancelled", false)
                        put("stepToken", "")
                        put("enqueueConfirmed", false)
                        put("legacyConfirmedKeyPreexistedAtDismiss", false)
                        put("pendingRefireOsScheduleCount", 1)
                    }
                )
            )
        }.toString()
        WakeConfirmOccurrenceStore.dePrefs(context).edit()
            .putString(WakeConfirmOccurrenceStore.KEY_LINEAGE_PAYLOAD, legacyJson)
            .commit()

        val legacyRecovered = WakeConfirmOccurrenceStore.recoverPendingLegacyRefireSchedules(
            context = context,
            alarmRepository = alarmRepository,
            trigger = WakeConfirmOccurrenceStore.RecoveryTrigger.PROCESS_DEATH,
            alarmIncidentRepository = incidentRepository,
            showAlarmClockIconOverride = true
        )
        assertEquals("Legacy JSON without epoch/generation + readable DB (null row) MUST still recover cleanly", 1, legacyRecovered)
        val legacyPi = shadowOf(shadowOf(context.getSystemService(AlarmManager::class.java)).nextScheduledAlarm!!.operation).savedIntent
        assertNotNull("Legacy recovered broadcast MUST deliver cleanly", deliverViaReceiver(legacyPi))
    }

    // 18. Fix B: Worker retry and cold recovery preserve original fireId/generation/epoch without re-tagging to newer DB values, and concurrent confirm suppresses fallback
    @Test
    fun `18 fix B worker retry and cold recovery never retag past pending to newer generation or epoch and concurrent confirm suppresses fallback`() = runBlocking {
        // Part A: Worker retry preserves original metadata & cancels stale pending instead of adopting newer DB gen/epoch
        val alarm = insertTestAlarm(id = 123L, generation = 5, restoreEpoch = 9L)
        startAndDismissLegacyAlarm(alarm, trig1)
        val token1 = WakeConfirmOccurrenceStore.findRecord(context, alarm.id, trig1)!!.stepToken

        AlarmScheduler.testWakeCheckRefireOsScheduleOverride = { _, _, _ ->
            throw IllegalStateException("Transient OS failure")
        }
        assertEquals(ListenableWorker.Result.retry(), buildWorker(alarm.id, trig1, stepToken = token1, runAttemptCount = 0).doWork())
        AlarmScheduler.testWakeCheckRefireOsScheduleOverride = null
        clearScheduledAlarms()

        // Mutate DB to newer generation=6 & restoreEpoch=10L while trig1 is pending
        db.scheduleAuthorityDao().insertMeta(ScheduleAuthorityMeta(id = 1, restoreEpoch = 10L, bootstrapState = "INITIALIZED"))
        alarmRepository.save(alarm.copy(hour = 8, isEnabled = true))
        assertEquals(6, alarmRepository.getById(alarm.id)!!.generation)

        // Worker retry MUST detect mismatch against preserved (gen=5, epoch=9) and permanently cancel WITHOUT scheduling gen=6/epoch=10!
        clearScheduledAlarms()
        val retryRes = buildWorker(alarm.id, trig1, stepToken = token1, runAttemptCount = 1).doWork()
        assertNotEquals(ListenableWorker.Result.success(), retryRes)
        assertNull("Worker retry MUST NOT schedule past pending with mutated generation=6/epoch=10", shadowOf(context.getSystemService(AlarmManager::class.java)).nextScheduledAlarm)
        assertTrue("Stale pending occurrence MUST be permanently cancelled", WakeConfirmOccurrenceStore.findRecord(context, alarm.id, trig1)!!.cancelled)

        // Same invariant on cold recovery (recoverPendingLegacyRefireSchedules)
        clearWakeConfirmStores()
        clearScheduledAlarms()
        val alarm2 = insertTestAlarm(id = 124L, generation = 3, restoreEpoch = 9L)
        startAndDismissLegacyAlarm(alarm2, trig1)
        val token2 = WakeConfirmOccurrenceStore.findRecord(context, alarm2.id, trig1)!!.stepToken
        AlarmScheduler.testWakeCheckRefireOsScheduleOverride = { _, _, _ ->
            throw IllegalStateException("Transient OS failure")
        }
        assertEquals(ListenableWorker.Result.retry(), buildWorker(alarm2.id, trig1, stepToken = token2, runAttemptCount = 0).doWork())
        AlarmScheduler.testWakeCheckRefireOsScheduleOverride = null
        clearScheduledAlarms()

        db.scheduleAuthorityDao().insertMeta(ScheduleAuthorityMeta(id = 1, restoreEpoch = 11L, bootstrapState = "INITIALIZED"))
        alarmRepository.save(alarm2.copy(hour = 9, isEnabled = true))

        val coldRecovered = WakeConfirmOccurrenceStore.recoverPendingLegacyRefireSchedules(
            context = context,
            alarmRepository = alarmRepository,
            trigger = WakeConfirmOccurrenceStore.RecoveryTrigger.PROCESS_DEATH,
            alarmIncidentRepository = incidentRepository
        )
        assertEquals(0, coldRecovered)
        assertNull("Cold recovery MUST NOT re-tag past pending to newer generation/epoch", shadowOf(context.getSystemService(AlarmManager::class.java)).nextScheduledAlarm)
        assertTrue(WakeConfirmOccurrenceStore.findRecord(context, alarm2.id, trig1)!!.cancelled)

        // Part B: Concurrent confirm during AlarmReceiver FGS failure fallback suppresses fallback notification
        clearWakeConfirmStores()
        clearScheduledAlarms()
        val alarm3 = insertTestAlarm(id = 125L, generation = 2, restoreEpoch = 11L)
        startAndDismissLegacyAlarm(alarm3, trig2)
        assertEquals(ListenableWorker.Result.success(), buildWorker(alarm3.id, trig2).doWork())
        val validIntent3 = shadowOf(shadowOf(context.getSystemService(AlarmManager::class.java)).nextScheduledAlarm!!.operation).savedIntent

        val nm = context.getSystemService(NotificationManager::class.java)
        nm.cancelAll()
        val fallbackDone = CompletableDeferred<Unit>()
        // Wrap preferencesManager so confirming races AFTER alarmEligible check and right BEFORE AlarmFullScreenFallback.post
        val racingPrefs = createMockPreferences().apply {
            coEvery { getCurrentSettings() } answers {
                WakeConfirmOccurrenceStore.confirmOccurrence(context, alarm3.id, trig2)
                AppSettings(
                    autoSilenceMinutes = 10,
                    defaultSnoozeDuration = 5,
                    showAlarmClockIcon = true,
                    hideAlarmLabelsOnPublicSurfaces = false
                )
            }
        }
        testAlarmRepository = alarmRepository
        testIncidentRepository = incidentRepository
        testLegacyWakeCheckRefirePreferencesManager = racingPrefs
        testLegacyWakeCheckRefireServiceStarter = { throw RuntimeException("Simulated FGS denial") }
        testOnIncidentRecordedCompletion = { if (!fallbackDone.isCompleted) fallbackDone.complete(Unit) }
        try {
            AlarmReceiver().onReceive(context, validIntent3)
            awaitLatch(fallbackDone)
        } finally {
            testAlarmRepository = null
            testIncidentRepository = null
            testLegacyWakeCheckRefirePreferencesManager = null
            testLegacyWakeCheckRefireServiceStarter = null
            testOnIncidentRecordedCompletion = null
        }
        assertTrue("Concurrent confirmation during fallback MUST leave zero active fallback notifications", shadowOf(nm).allNotifications.isEmpty())
    }
}
