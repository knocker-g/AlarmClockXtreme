package com.sysadmindoc.alarmclock.worker

import android.Manifest
import android.app.AlarmManager
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.UserManager
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import androidx.work.workDataOf
import com.sysadmindoc.alarmclock.AlarmClockApp
import com.sysadmindoc.alarmclock.data.local.AlarmDatabase
import com.sysadmindoc.alarmclock.data.local.entity.AlarmIncidentEvent
import com.sysadmindoc.alarmclock.data.local.entity.ScheduleAuthorityMeta
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.data.preferences.AppSettings
import com.sysadmindoc.alarmclock.data.preferences.PreferencesManager
import com.sysadmindoc.alarmclock.data.repository.AlarmEventRepository
import com.sysadmindoc.alarmclock.data.repository.AlarmIncidentRepository
import com.sysadmindoc.alarmclock.data.repository.AlarmRepository
import com.sysadmindoc.alarmclock.data.repository.HolidayRepository
import com.sysadmindoc.alarmclock.data.repository.WeatherRepository
import com.sysadmindoc.alarmclock.directboot.DirectBootLegacyClaimStore
import com.sysadmindoc.alarmclock.directboot.outputauthority.SharedOutputAuthorityGate
import com.sysadmindoc.alarmclock.domain.AlarmScheduler
import com.sysadmindoc.alarmclock.domain.NextAlarmCalculator
import com.sysadmindoc.alarmclock.domain.ProductionSchedulingRouteAuthority
import com.sysadmindoc.alarmclock.domain.session.CanonicalBridgeResolution
import com.sysadmindoc.alarmclock.receiver.AlarmReceiver
import com.sysadmindoc.alarmclock.receiver.SnoozeCountdownReceiver
import com.sysadmindoc.alarmclock.receiver.outputAuthorityGateSeam
import com.sysadmindoc.alarmclock.receiver.testAlarmRepository
import com.sysadmindoc.alarmclock.receiver.testCanonicalBridgeAuthorityOverride
import com.sysadmindoc.alarmclock.receiver.testIncidentRepository
import com.sysadmindoc.alarmclock.receiver.testLegacyWakeCheckRefirePreferencesManager
import com.sysadmindoc.alarmclock.receiver.testLegacyWakeCheckRefireServiceStarter
import com.sysadmindoc.alarmclock.receiver.testOnIncidentRecordedCompletion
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
import io.mockk.unmockkObject
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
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
class Kno42P3GLegacyWakeConfirmExactTest {

    companion object {
        private const val ACTION_LEGACY_WAKE_CONFIRM_START =
            "com.sysadmindoc.alarmclock.ACTION_LEGACY_WAKE_CONFIRM_START"
        private const val ACTION_LEGACY_WAKE_CONFIRM_TIMEOUT =
            "com.sysadmindoc.alarmclock.ACTION_LEGACY_WAKE_CONFIRM_TIMEOUT"
    }

    private lateinit var context: Context
    private lateinit var app: Application
    private lateinit var appEntryPoint: AlarmClockApp.AppEntryPoint
    private lateinit var db: AlarmDatabase
    private lateinit var alarmRepository: AlarmRepository
    private lateinit var incidentRepository: AlarmIncidentRepository
    private lateinit var eventRepository: AlarmEventRepository

    private val createdAlarmIds = mutableListOf<Long>()
    private val serviceControllers = mutableListOf<ServiceController<AlarmService>>()
    private val trig1 = 1_895_000_000_000L
    private val trig2 = trig1 + 86_400_000L

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        app = context.applicationContext as Application
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        shadowOf(context.getSystemService(UserManager::class.java)).setUserUnlocked(true)
        Settings.Global.putLong(context.contentResolver, Settings.Global.BOOT_COUNT, 51L)
        WorkManagerTestInitHelper.initializeTestWorkManager(context)

        mockkObject(SnoozeCountdownReceiver.Companion)
        every { SnoozeCountdownReceiver.schedule(any(), any(), any()) } returns Unit
        every { SnoozeCountdownReceiver.cancel(any()) } returns Unit

        appEntryPoint = EntryPointAccessors.fromApplication(app, AlarmClockApp.AppEntryPoint::class.java)
        db = appEntryPoint.alarmDatabase()
        alarmRepository = appEntryPoint.alarmRepository()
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
        com.sysadmindoc.alarmclock.receiver.testLegacyWakeConfirmNowMillisProvider = null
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
        wakeConfirmDelayMinutes: Int = 2,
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
            label = "P3G Legacy Alarm $id",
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
        service.outputAuthorityGate = SharedOutputAuthorityGate(bootCount = 51L, processSessionToken = "p3g-test").apply {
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

    private suspend fun deliverViaReceiverAndAwait(
        intent: Intent,
        prefs: PreferencesManager = createMockPreferences(),
        timeoutMs: Long = 2000L
    ): Intent? {
        val completion = CompletableDeferred<Unit>()
        testAlarmRepository = alarmRepository
        testIncidentRepository = incidentRepository
        testLegacyWakeCheckRefirePreferencesManager = prefs
        testOnIncidentRecordedCompletion = { completion.complete(Unit) }
        try {
            AlarmReceiver().onReceive(context, intent)
            withTimeoutOrNull(timeoutMs) {
                while (!completion.isCompleted) {
                    ShadowLooper.idleMainLooper()
                    delay(10L)
                }
            }
            ShadowLooper.idleMainLooper()
        } finally {
            testOnIncidentRecordedCompletion = null
            testAlarmRepository = null
            testIncidentRepository = null
            testLegacyWakeCheckRefirePreferencesManager = null
        }
        return shadowOf(app).nextStartedService
    }

    private fun buildRecoveryWorker(
        alarmId: Long,
        scheduledAt: Long,
        fireId: String = AlarmIncidentEvent.fireIdFor(alarmId, scheduledAt),
        refireCount: Int = 0,
        stepToken: String? = null,
        prefs: PreferencesManager = createMockPreferences()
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
                    confirmWaitMsOverride = 60L
                    pollIntervalMsOverride = 10L
                    authorityGateOverride = SharedOutputAuthorityGate(
                        bootCount = 51L,
                        processSessionToken = "p3g-worker"
                    ).apply { isEnabled = false }
                }
            })
            .build()
    }

    @Test
    fun `01 dismiss schedules exact WakeConfirm start alarm according to user delay instead of delayed WorkManager`() = runBlocking {
        val alarm = insertTestAlarm(id = 201L, wakeConfirmDelayMinutes = 3)
        val prefs = createMockPreferences(showAlarmClockIcon = true)
        val beforeDismiss = System.currentTimeMillis()
        startAndDismissLegacyAlarm(alarm, trig1, prefs = prefs)
        val afterDismiss = System.currentTimeMillis()
        drainStartedIntents()

        val shadowAm = shadowOf(context.getSystemService(AlarmManager::class.java))
        val startScheduled = shadowAm.scheduledAlarms.firstOrNull { scheduled ->
            shadowOf(scheduled.operation).savedIntent.action == ACTION_LEGACY_WAKE_CONFIRM_START
        }
        assertNotNull("Dismiss must schedule ACTION_LEGACY_WAKE_CONFIRM_START exact alarm", startScheduled)
        val expectedMinTrigger = beforeDismiss + 3 * 60_000L - 1_000L
        val expectedMaxTrigger = afterDismiss + 3 * 60_000L + 1_000L
        assertTrue(
            "Start alarm trigger ${startScheduled!!.triggerAtTime} must match wakeConfirmDelayMinutes=3 ($expectedMinTrigger..$expectedMaxTrigger)",
            startScheduled.triggerAtTime in expectedMinTrigger..expectedMaxTrigger
        )
        val savedIntent = shadowOf(startScheduled.operation).savedIntent
        assertEquals(alarm.id, savedIntent.getLongExtra(AlarmScheduler.EXTRA_ALARM_ID, -1L))
        assertEquals(trig1, savedIntent.getLongExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, -1L))

        val workInfos = WorkManager.getInstance(context).getWorkInfosByTag("wake_confirm_${alarm.id}").get()
        assertTrue(
            "Normal Dismiss with exact alarm granted MUST NOT enqueue delayed WakeConfirmWorker ($workInfos)",
            workInfos.none { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.RUNNING }
        )
    }

    @Test
    fun `02 start broadcast posts WakeConfirm prompt non-blockingly and arms 60s timeout exact alarm`() = runBlocking {
        val alarm = insertTestAlarm(id = 202L, wakeConfirmDelayMinutes = 2)
        val prefs = createMockPreferences(showAlarmClockIcon = true)
        startAndDismissLegacyAlarm(alarm, trig1, prefs = prefs)
        drainStartedIntents()

        val shadowAm = shadowOf(context.getSystemService(AlarmManager::class.java))
        val startScheduled = shadowAm.scheduledAlarms.firstOrNull {
            shadowOf(it.operation).savedIntent.action == ACTION_LEGACY_WAKE_CONFIRM_START
        }
        assertNotNull("Expected exact start alarm to be scheduled on Dismiss", startScheduled)
        val startIntent = Intent(shadowOf(startScheduled!!.operation).savedIntent)
        clearScheduledAlarms()

        var nowMs = System.currentTimeMillis()
        com.sysadmindoc.alarmclock.receiver.testLegacyWakeConfirmNowMillisProvider = { nowMs }
        val beforeStart = nowMs
        val startedService = deliverViaReceiverAndAwait(startIntent, prefs)
        val afterStart = nowMs

        assertNull("Start broadcast must NOT directly ring AlarmService before 60s wait", startedService)

        val nm = context.getSystemService(NotificationManager::class.java)
        val notifId = WakeConfirmWorker.notificationId(alarm.id, trig1)
        val notifTag = WakeConfirmWorker.notificationTag(alarm.id, trig1)
        val promptNotif = shadowOf(nm).getNotification(notifTag, notifId)
        assertNotNull("Start broadcast MUST post WakeConfirm prompt notification", promptNotif)

        val timeoutScheduled = shadowAm.scheduledAlarms.firstOrNull {
            shadowOf(it.operation).savedIntent.action == ACTION_LEGACY_WAKE_CONFIRM_TIMEOUT
        }
        assertNotNull("Start broadcast MUST arm exact ACTION_LEGACY_WAKE_CONFIRM_TIMEOUT alarm", timeoutScheduled)
        val expectedMinTimeout = beforeStart + WakeConfirmWorker.CONFIRM_WAIT_SECONDS * 1_000L - 1_500L
        val expectedMaxTimeout = afterStart + WakeConfirmWorker.CONFIRM_WAIT_SECONDS * 1_000L + 1_500L
        assertTrue(
            "Timeout exact alarm must preserve full 60s wait window (got ${timeoutScheduled!!.triggerAtTime}, expected $expectedMinTimeout..$expectedMaxTimeout)",
            timeoutScheduled.triggerAtTime in expectedMinTimeout..expectedMaxTimeout
        )

        val incidents = db.alarmIncidentEventDao().getRecent(50).map { it.reasonCode }
        assertTrue(incidents.contains("LEGACY_WAKE_CONFIRM_START_ALARM_DELIVERED"))
        assertTrue(incidents.contains("WAKE_CONFIRM_PROMPT_POSTED"))
        assertFalse("Timeout must NOT fire during start delivery", incidents.contains("WAKE_CONFIRM_TIMED_OUT"))
    }

    @Test
    fun `03 timeout broadcast cancels prompt records distinct timeout incident and arms refire exact alarm`() = runBlocking {
        val alarm = insertTestAlarm(id = 203L, wakeConfirmDelayMinutes = 1)
        val prefs = createMockPreferences(showAlarmClockIcon = true)
        startAndDismissLegacyAlarm(alarm, trig1, prefs = prefs)
        drainStartedIntents()

        val shadowAm = shadowOf(context.getSystemService(AlarmManager::class.java))
        val startIntent = Intent(
            shadowOf(
                shadowAm.scheduledAlarms.first {
                    shadowOf(it.operation).savedIntent.action == ACTION_LEGACY_WAKE_CONFIRM_START
                }.operation
            ).savedIntent
        )
        clearScheduledAlarms()

        var nowMs = System.currentTimeMillis()
        com.sysadmindoc.alarmclock.receiver.testLegacyWakeConfirmNowMillisProvider = { nowMs }
        deliverViaReceiverAndAwait(startIntent, prefs)
        val timeoutIntent = Intent(
            shadowOf(
                shadowAm.scheduledAlarms.first {
                    shadowOf(it.operation).savedIntent.action == ACTION_LEGACY_WAKE_CONFIRM_TIMEOUT
                }.operation
            ).savedIntent
        )
        clearScheduledAlarms()

        nowMs += 61_000L
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(61))
        deliverViaReceiverAndAwait(timeoutIntent, prefs)

        val nm = context.getSystemService(NotificationManager::class.java)
        val notifId = WakeConfirmWorker.notificationId(alarm.id, trig1)
        val notifTag = WakeConfirmWorker.notificationTag(alarm.id, trig1)
        assertNull("Timeout broadcast MUST cancel prompt notification", shadowOf(nm).getNotification(notifTag, notifId))

        val refireScheduled = shadowAm.scheduledAlarms.firstOrNull {
            shadowOf(it.operation).savedIntent.action == AlarmService.ACTION_LEGACY_WAKE_CHECK_REFIRE
        }
        assertNotNull("Timeout broadcast MUST schedule ACTION_LEGACY_WAKE_CHECK_REFIRE exact alarm", refireScheduled)
        val refireIntent = Intent(shadowOf(refireScheduled!!.operation).savedIntent)
        assertEquals(1, refireIntent.getIntExtra(AlarmService.EXTRA_WAKE_CONFIRM_REFIRE_COUNT, -1))

        val incidents = db.alarmIncidentEventDao().getRecent(50).map { it.reasonCode }
        assertTrue(incidents.contains("WAKE_CONFIRM_TIMED_OUT"))

        val refireServiceIntent = deliverViaReceiverAndAwait(refireIntent, prefs)
        assertNotNull("Refire broadcast MUST start AlarmService", refireServiceIntent)
        assertEquals(AlarmService.ACTION_START_ALARM, refireServiceIntent!!.action)
    }

    @Test
    fun `04 exact alarm permission denied on start or timeout records explicit failure without silent loss`() = runBlocking {
        val alarmA = insertTestAlarm(id = 204L, wakeConfirmDelayMinutes = 1)
        val prefs = createMockPreferences(showAlarmClockIcon = true)
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        startAndDismissLegacyAlarm(alarmA, trig1, prefs = prefs)
        drainStartedIntents()

        val incidentsA = db.alarmIncidentEventDao().getRecent(50).map { it.reasonCode }
        assertTrue(
            "Denied exact alarm on Dismiss MUST record WAKE_CONFIRM_START_EXACT_ALARM_PERMISSION_DENIED ($incidentsA)",
            incidentsA.contains("WAKE_CONFIRM_START_EXACT_ALARM_PERMISSION_DENIED")
        )

        // Now permission enabled for Dismiss+Start, denied before Timeout refire scheduling
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        val alarmB = insertTestAlarm(id = 205L, wakeConfirmDelayMinutes = 1)
        startAndDismissLegacyAlarm(alarmB, trig1, prefs = prefs)
        drainStartedIntents()
        val shadowAm = shadowOf(context.getSystemService(AlarmManager::class.java))
        val startIntent = Intent(
            shadowOf(
                shadowAm.scheduledAlarms.first {
                    shadowOf(it.operation).savedIntent.action == ACTION_LEGACY_WAKE_CONFIRM_START
                }.operation
            ).savedIntent
        )
        clearScheduledAlarms()
        var nowMs = System.currentTimeMillis()
        com.sysadmindoc.alarmclock.receiver.testLegacyWakeConfirmNowMillisProvider = { nowMs }
        deliverViaReceiverAndAwait(startIntent, prefs)
        val timeoutIntent = Intent(
            shadowOf(
                shadowAm.scheduledAlarms.first {
                    shadowOf(it.operation).savedIntent.action == ACTION_LEGACY_WAKE_CONFIRM_TIMEOUT
                }.operation
            ).savedIntent
        )
        clearScheduledAlarms()
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        nowMs += 61_000L
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(61))
        deliverViaReceiverAndAwait(timeoutIntent, prefs)

        val incidentsB = db.alarmIncidentEventDao().getRecent(60).map { it.reasonCode }
        assertTrue(
            "Denied exact alarm on Timeout MUST record WAKE_CONFIRM_REFIRE_EXACT_ALARM_PERMISSION_DENIED ($incidentsB)",
            incidentsB.contains("WAKE_CONFIRM_REFIRE_EXACT_ALARM_PERMISSION_DENIED")
        )
    }

    @Test
    fun `05 concurrent recovery worker and start broadcast never double prompt or double refire`() = runBlocking {
        val alarm = insertTestAlarm(id = 206L, wakeConfirmDelayMinutes = 1)
        val prefs = createMockPreferences(showAlarmClockIcon = true)
        startAndDismissLegacyAlarm(alarm, trig1, prefs = prefs)
        drainStartedIntents()

        val shadowAm = shadowOf(context.getSystemService(AlarmManager::class.java))
        val startIntent = Intent(
            shadowOf(
                shadowAm.scheduledAlarms.first {
                    shadowOf(it.operation).savedIntent.action == ACTION_LEGACY_WAKE_CONFIRM_START
                }.operation
            ).savedIntent
        )
        shadowAm.scheduledAlarms.clear()

        // Start broadcast claims prompt activation first
        deliverViaReceiverAndAwait(startIntent, prefs)
        // Duplicate start broadcast + concurrent recovery WakeConfirmWorker run
        deliverViaReceiverAndAwait(startIntent, prefs)
        val recWorkerRes = buildRecoveryWorker(alarm.id, trig1, prefs = prefs).doWork()
        assertEquals(ListenableWorker.Result.success(), recWorkerRes)

        val promptPostedCount = db.alarmIncidentEventDao().getRecent(100)
            .count { it.alarmId == alarm.id && it.reasonCode == "WAKE_CONFIRM_PROMPT_POSTED" }
        assertEquals("Only ONE WakeConfirm prompt must be posted across duplicate/concurrent arrivals", 1, promptPostedCount)
        assertNull("Neither duplicate start nor superseded worker may start AlarmService", shadowOf(app).nextStartedService)
    }

    @Test
    fun `06 delayed start or timeout after confirm delete disable or superseded occurrence prevents prompt and ring`() = runBlocking {
        // Case A: Confirmed before start broadcast arrives
        val alarmA = insertTestAlarm(id = 207L, wakeConfirmDelayMinutes = 1)
        val prefs = createMockPreferences()
        startAndDismissLegacyAlarm(alarmA, trig1, prefs = prefs)
        drainStartedIntents()
        val shadowAm = shadowOf(context.getSystemService(AlarmManager::class.java))
        val startIntentA = Intent(
            shadowOf(
                shadowAm.scheduledAlarms.first {
                    shadowOf(it.operation).savedIntent.action == ACTION_LEGACY_WAKE_CONFIRM_START
                }.operation
            ).savedIntent
        )
        assertTrue(WakeConfirmActivity.handleConfirmAwake(context, alarmA.id, trig1))
        shadowAm.scheduledAlarms.clear()
        deliverViaReceiverAndAwait(startIntentA, prefs)
        assertNull(shadowOf(context.getSystemService(NotificationManager::class.java)).getNotification(WakeConfirmWorker.notificationId(alarmA.id, trig1)))
        assertNull(shadowOf(app).nextStartedService)

        // Case B: Deleted alarm before start broadcast arrives
        val alarmB = insertTestAlarm(id = 208L, wakeConfirmDelayMinutes = 1)
        startAndDismissLegacyAlarm(alarmB, trig1, prefs = prefs)
        drainStartedIntents()
        val startIntentB = Intent(
            shadowOf(
                shadowAm.scheduledAlarms.first {
                    shadowOf(it.operation).savedIntent.action == ACTION_LEGACY_WAKE_CONFIRM_START
                }.operation
            ).savedIntent
        )
        db.alarmDao().deleteById(alarmB.id)
        shadowAm.scheduledAlarms.clear()
        deliverViaReceiverAndAwait(startIntentB, prefs)
        assertNull(shadowOf(context.getSystemService(NotificationManager::class.java)).getNotification(WakeConfirmWorker.notificationId(alarmB.id, trig1)))
        assertNull(shadowOf(app).nextStartedService)

        // Case C: Disabled repeating alarm before delayed start arrives
        val alarmC = insertTestAlarm(id = 209L, repeatDays = setOf(DayOfWeek.MONDAY), wakeConfirmDelayMinutes = 1)
        startAndDismissLegacyAlarm(alarmC, trig1, prefs = prefs)
        drainStartedIntents()
        val startIntentC = Intent(
            shadowOf(
                shadowAm.scheduledAlarms.first {
                    shadowOf(it.operation).savedIntent.action == ACTION_LEGACY_WAKE_CONFIRM_START
                }.operation
            ).savedIntent
        )
        alarmRepository.save(alarmC.copy(isEnabled = false))
        shadowAm.scheduledAlarms.clear()
        deliverViaReceiverAndAwait(startIntentC, prefs)
        assertNull(shadowOf(context.getSystemService(NotificationManager::class.java)).getNotification(WakeConfirmWorker.notificationId(alarmC.id, trig1)))
        assertNull(shadowOf(app).nextStartedService)

        // Case D: Superseded by newer occurrence trig2 -> delayed trig1 broadcast rejected without touching trig2
        val alarmD = insertTestAlarm(id = 210L, wakeConfirmDelayMinutes = 1)
        startAndDismissLegacyAlarm(alarmD, trig1, prefs = prefs)
        drainStartedIntents()
        val staleTrig1Start = Intent(
            shadowOf(
                shadowAm.scheduledAlarms.first {
                    shadowOf(it.operation).savedIntent.action == ACTION_LEGACY_WAKE_CONFIRM_START
                }.operation
            ).savedIntent
        )
        shadowAm.scheduledAlarms.clear()
        startAndDismissLegacyAlarm(alarmD, trig2, prefs = prefs)
        drainStartedIntents()

        deliverViaReceiverAndAwait(staleTrig1Start, prefs)
        assertNull(shadowOf(context.getSystemService(NotificationManager::class.java)).getNotification(WakeConfirmWorker.notificationId(alarmD.id, trig1)))
        val trig2StartStillArmed = shadowAm.scheduledAlarms.any {
            val i = shadowOf(it.operation).savedIntent
            i.action == ACTION_LEGACY_WAKE_CONFIRM_START && i.getLongExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, -1L) == trig2
        }
        assertTrue("Superseded stale delivery MUST preserve successor trig2 exact start alarm", trig2StartStillArmed)
    }

    @Test
    fun `07 transient ReadError after tryClaimLegacyPromptTimeout recovers via existing recovery entrypoint and respects retry cap`() = runBlocking {
        // Part A: Transient RestoreEpoch ReadError after timeout claim recovers once DB heals
        val alarm = insertTestAlarm(id = 211L, wakeConfirmDelayMinutes = 1, generation = 3, restoreEpoch = 9L)
        val prefs = createMockPreferences(showAlarmClockIcon = true)
        startAndDismissLegacyAlarm(alarm, trig1, prefs = prefs)
        drainStartedIntents()

        val originalToken = WakeConfirmOccurrenceStore.findRecord(context, alarm.id, trig1)!!.stepToken
        val shadowAm = shadowOf(context.getSystemService(AlarmManager::class.java))
        val startIntent = Intent(
            shadowOf(
                shadowAm.scheduledAlarms.first {
                    shadowOf(it.operation).savedIntent.action == ACTION_LEGACY_WAKE_CONFIRM_START
                }.operation
            ).savedIntent
        )
        clearScheduledAlarms()

        var nowMs = System.currentTimeMillis()
        com.sysadmindoc.alarmclock.receiver.testLegacyWakeConfirmNowMillisProvider = { nowMs }
        deliverViaReceiverAndAwait(startIntent, prefs)
        val timeoutIntent = Intent(
            shadowOf(
                shadowAm.scheduledAlarms.first {
                    shadowOf(it.operation).savedIntent.action == ACTION_LEGACY_WAKE_CONFIRM_TIMEOUT
                }.operation
            ).savedIntent
        )
        clearScheduledAlarms()

        val failingAuthDao = io.mockk.spyk(db.scheduleAuthorityDao()) {
            coEvery { getMetaById(any()) } throws IllegalStateException("Simulated transient ReadError")
        }
        val failingDb = io.mockk.spyk(db) {
            every { scheduleAuthorityDao() } returns failingAuthDao
        }
        val failingEpochRepo = AlarmRepository(failingDb, db.alarmDao(), db.alarmGroupDao())

        nowMs += 61_000L
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(61))

        val completion = CompletableDeferred<Unit>()
        testAlarmRepository = failingEpochRepo
        testIncidentRepository = incidentRepository
        testLegacyWakeCheckRefirePreferencesManager = prefs
        testOnIncidentRecordedCompletion = { completion.complete(Unit) }
        try {
            AlarmReceiver().onReceive(context, Intent(timeoutIntent))
            withTimeoutOrNull(2000L) {
                while (!completion.isCompleted) {
                    ShadowLooper.idleMainLooper()
                    delay(10L)
                }
            }
            ShadowLooper.idleMainLooper()
        } finally {
            testOnIncidentRecordedCompletion = null
            testAlarmRepository = null
            testIncidentRepository = null
            testLegacyWakeCheckRefirePreferencesManager = null
        }

        assertEquals(
            "ReadError must NOT schedule refire exact alarm with fallback epoch=0",
            0,
            shadowAm.scheduledAlarms.count {
                shadowOf(it.operation).savedIntent.action == AlarmService.ACTION_LEGACY_WAKE_CHECK_REFIRE
            }
        )
        val afterReadError = WakeConfirmOccurrenceStore.findRecord(context, alarm.id, trig1)!!
        assertEquals(1, afterReadError.timeoutClaimedRefireCount)
        assertFalse("Transient ReadError must NOT permanently cancel occurrence", afterReadError.cancelled)
        assertTrue(
            "ReadError after timeout claim must record bounded retry attempt >= 1",
            afterReadError.pendingRefireScheduleAttempts >= 1
        )

        // Recovery attempt while ReadError persists stays fail-closed
        val retryWhileFailing = WakeConfirmOccurrenceStore.recoverPendingEnqueues(
            context = context,
            alarmRepository = failingEpochRepo,
            trigger = WakeConfirmOccurrenceStore.RecoveryTrigger.HEALTH_CHECK,
            alarmIncidentRepository = incidentRepository
        )
        assertEquals(0, retryWhileFailing.refireRecoveredCount)
        assertEquals(1, retryWhileFailing.refireRetryNeededCount)
        assertEquals(
            0,
            shadowAm.scheduledAlarms.count {
                shadowOf(it.operation).savedIntent.action == AlarmService.ACTION_LEGACY_WAKE_CHECK_REFIRE
            }
        )

        // Now DB recovers -> existing recovery entrypoint delivers once
        val recovered = WakeConfirmOccurrenceStore.recoverPendingEnqueues(
            context = context,
            alarmRepository = alarmRepository,
            trigger = WakeConfirmOccurrenceStore.RecoveryTrigger.HEALTH_CHECK,
            alarmIncidentRepository = incidentRepository
        )
        assertEquals(1, recovered.refireRecoveredCount)
        assertEquals(0, recovered.refireRetryNeededCount)
        assertEquals(0, recovered.refireFailedCount)

        val refireAlarms = shadowAm.scheduledAlarms.filter {
            shadowOf(it.operation).savedIntent.action == AlarmService.ACTION_LEGACY_WAKE_CHECK_REFIRE
        }
        assertEquals("Recovered timeout must schedule exactly 1 refire alarm", 1, refireAlarms.size)
        val refireIntent = Intent(shadowOf(refireAlarms.single().operation).savedIntent)

        // Duplicate timeout broadcast and stale pre-claim worker must produce 0 extra output
        deliverViaReceiverAndAwait(Intent(timeoutIntent), prefs)
        assertNull("Duplicate timeout broadcast must not start service", shadowOf(app).nextStartedService)
        assertEquals(
            ListenableWorker.Result.success(),
            buildRecoveryWorker(alarm.id, trig1, refireCount = 0, stepToken = originalToken, prefs = prefs).doWork()
        )
        assertNull("Stale old WakeConfirmWorker must not start service", shadowOf(app).nextStartedService)

        // Valid recovered refire delivers once, duplicate rejected
        val firstService = deliverViaReceiverAndAwait(refireIntent, prefs)
        assertNotNull("Recovered refire must start AlarmService once", firstService)
        assertEquals(AlarmService.ACTION_START_ALARM, firstService!!.action)
        assertNull("Second delivery of recovered refire must be rejected", deliverViaReceiverAndAwait(Intent(refireIntent), prefs))
        assertEquals(1, WakeConfirmOccurrenceStore.findRecord(context, alarm.id, trig1)!!.deliveredRefireCount)

        // Part B: Persistent ReadError hits MAX_REFIRE_SCHEDULE_RETRIES (3) -> terminal cancelled, no infinite retry
        clearWakeConfirmStores()
        clearScheduledAlarms()
        val alarmCap = insertTestAlarm(id = 212L, wakeConfirmDelayMinutes = 1, generation = 3, restoreEpoch = 9L)
        startAndDismissLegacyAlarm(alarmCap, trig1, prefs = prefs)
        drainStartedIntents()
        val startIntentB = Intent(
            shadowOf(
                shadowAm.scheduledAlarms.first {
                    shadowOf(it.operation).savedIntent.action == ACTION_LEGACY_WAKE_CONFIRM_START
                }.operation
            ).savedIntent
        )
        clearScheduledAlarms()
        deliverViaReceiverAndAwait(startIntentB, prefs)
        val timeoutIntentB = Intent(
            shadowOf(
                shadowAm.scheduledAlarms.first {
                    shadowOf(it.operation).savedIntent.action == ACTION_LEGACY_WAKE_CONFIRM_TIMEOUT
                }.operation
            ).savedIntent
        )
        clearScheduledAlarms()
        nowMs += 61_000L
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(61))

        val completionB = CompletableDeferred<Unit>()
        testAlarmRepository = failingEpochRepo
        testIncidentRepository = incidentRepository
        testLegacyWakeCheckRefirePreferencesManager = prefs
        testOnIncidentRecordedCompletion = { completionB.complete(Unit) }
        try {
            AlarmReceiver().onReceive(context, Intent(timeoutIntentB))
            withTimeoutOrNull(2000L) {
                while (!completionB.isCompleted) {
                    ShadowLooper.idleMainLooper()
                    delay(10L)
                }
            }
            ShadowLooper.idleMainLooper()
        } finally {
            testOnIncidentRecordedCompletion = null
            testAlarmRepository = null
            testIncidentRepository = null
            testLegacyWakeCheckRefirePreferencesManager = null
        }

        // Attempts 2 and 3 exhaust MAX_REFIRE_SCHEDULE_RETRIES (3)
        val att2 = WakeConfirmOccurrenceStore.recoverPendingEnqueues(
            context, failingEpochRepo, WakeConfirmOccurrenceStore.RecoveryTrigger.HEALTH_CHECK, incidentRepository
        )
        assertEquals(1, att2.refireRetryNeededCount)
        val att3 = WakeConfirmOccurrenceStore.recoverPendingEnqueues(
            context, failingEpochRepo, WakeConfirmOccurrenceStore.RecoveryTrigger.HEALTH_CHECK, incidentRepository
        )
        assertEquals(0, att3.refireRetryNeededCount)
        assertEquals(1, att3.refireFailedCount)
        val exhaustedRec = WakeConfirmOccurrenceStore.findRecord(context, alarmCap.id, trig1)!!
        assertTrue("Exhausted retries must mark occurrence cancelled", exhaustedRec.cancelled)
        assertEquals("WAKE_CONFIRM_REFIRE_RETRY_EXHAUSTED", exhaustedRec.lastFailureReason)

        // 4th call must NOT retry infinitely even after DB heals
        val att4 = WakeConfirmOccurrenceStore.recoverPendingEnqueues(
            context, alarmRepository, WakeConfirmOccurrenceStore.RecoveryTrigger.HEALTH_CHECK, incidentRepository
        )
        assertEquals(0, att4.refireRecoveredCount)
        assertEquals(0, att4.refireRetryNeededCount)
    }

    @Test
    fun `08 process death right after tryClaimLegacyPromptTimeout recovers from DE state and blocks confirm delete disable superseded cap`() = runBlocking {
        val prefs = createMockPreferences(showAlarmClockIcon = true)
        val shadowAm = shadowOf(context.getSystemService(AlarmManager::class.java))

        suspend fun setupClaimedUnconsumedTimeout(alarmId: Long, repeatDays: Set<DayOfWeek> = setOf(DayOfWeek.MONDAY)): Alarm {
            val alarm = insertTestAlarm(id = alarmId, repeatDays = repeatDays, wakeConfirmDelayMinutes = 1, generation = 2, restoreEpoch = 9L)
            startAndDismissLegacyAlarm(alarm, trig1, prefs = prefs)
            drainStartedIntents()
            val startIntent = Intent(
                shadowOf(
                    shadowAm.scheduledAlarms.first {
                        shadowOf(it.operation).savedIntent.action == ACTION_LEGACY_WAKE_CONFIRM_START
                    }.operation
                ).savedIntent
            )
            clearScheduledAlarms()
            val nowMs = System.currentTimeMillis()
            com.sysadmindoc.alarmclock.receiver.testLegacyWakeConfirmNowMillisProvider = { nowMs }
            deliverViaReceiverAndAwait(startIntent, prefs)
            clearScheduledAlarms()

            val token = WakeConfirmOccurrenceStore.findRecord(context, alarm.id, trig1)!!.stepToken
            val claim = WakeConfirmOccurrenceStore.tryClaimLegacyPromptTimeout(
                context = context,
                alarmId = alarm.id,
                scheduledAt = trig1,
                refireCount = 0,
                broadcastStepToken = token,
                incomingFireId = AlarmIncidentEvent.fireIdFor(alarm.id, trig1),
                incomingExpectedGeneration = alarm.generation,
                incomingRestoreEpoch = 9L,
                nowMillis = nowMs + 61_000L
            )
            assertTrue("Expected Claimed timeout, got $claim", claim is WakeConfirmOccurrenceStore.LegacyPromptTimeoutClaimResult.Claimed)
            // Simulate process death BEFORE consumeRefireStep: timeoutClaimedRefireCount=1, pendingRefireOsScheduleCount=0
            val rec = WakeConfirmOccurrenceStore.findRecord(context, alarm.id, trig1)!!
            assertEquals(1, rec.timeoutClaimedRefireCount)
            assertEquals(0, rec.pendingRefireOsScheduleCount)
            return alarm
        }

        // Case A: Happy cold-start recovery from DE storage alone
        val alarmA = setupClaimedUnconsumedTimeout(213L)
        val recRes = WakeConfirmOccurrenceStore.recoverPendingEnqueues(
            context = context,
            alarmRepository = alarmRepository,
            trigger = WakeConfirmOccurrenceStore.RecoveryTrigger.PROCESS_DEATH,
            alarmIncidentRepository = incidentRepository
        )
        assertEquals(1, recRes.refireRecoveredCount)
        val refireIntent = Intent(
            shadowOf(
                shadowAm.scheduledAlarms.single {
                    shadowOf(it.operation).savedIntent.action == AlarmService.ACTION_LEGACY_WAKE_CHECK_REFIRE
                }.operation
            ).savedIntent
        )
        assertNotNull(deliverViaReceiverAndAwait(refireIntent, prefs))
        assertNull(deliverViaReceiverAndAwait(Intent(refireIntent), prefs))

        // Case B: Confirmed before recovery -> 0 refires
        clearWakeConfirmStores()
        clearScheduledAlarms()
        val alarmB = setupClaimedUnconsumedTimeout(214L)
        assertTrue(WakeConfirmActivity.handleConfirmAwake(context, alarmB.id, trig1))
        WakeConfirmOccurrenceStore.recoverPendingEnqueues(
            context, alarmRepository, WakeConfirmOccurrenceStore.RecoveryTrigger.PROCESS_DEATH, incidentRepository
        )
        assertEquals(0, shadowAm.scheduledAlarms.size)

        // Case C: Deleted before recovery -> 0 refires & cancelled
        clearWakeConfirmStores()
        clearScheduledAlarms()
        val alarmC = setupClaimedUnconsumedTimeout(215L)
        db.alarmDao().deleteById(alarmC.id)
        WakeConfirmOccurrenceStore.recoverPendingEnqueues(
            context, alarmRepository, WakeConfirmOccurrenceStore.RecoveryTrigger.PROCESS_DEATH, incidentRepository
        )
        assertEquals(0, shadowAm.scheduledAlarms.size)
        assertTrue(WakeConfirmOccurrenceStore.findRecord(context, alarmC.id, trig1)!!.cancelled)

        // Case D: Disabled repeating alarm before recovery -> 0 refires & cancelled
        clearWakeConfirmStores()
        clearScheduledAlarms()
        val alarmD = setupClaimedUnconsumedTimeout(216L, repeatDays = setOf(DayOfWeek.TUESDAY))
        alarmRepository.save(alarmD.copy(isEnabled = false))
        WakeConfirmOccurrenceStore.recoverPendingEnqueues(
            context, alarmRepository, WakeConfirmOccurrenceStore.RecoveryTrigger.PROCESS_DEATH, incidentRepository
        )
        assertEquals(0, shadowAm.scheduledAlarms.size)
        assertTrue(WakeConfirmOccurrenceStore.findRecord(context, alarmD.id, trig1)!!.cancelled)

        // Case E: Superseded by trig2 -> 0 refires for trig1, trig2 preserved
        clearWakeConfirmStores()
        clearScheduledAlarms()
        val alarmE = setupClaimedUnconsumedTimeout(217L)
        startAndDismissLegacyAlarm(alarmE, trig2, prefs = prefs)
        drainStartedIntents()
        WakeConfirmOccurrenceStore.recoverPendingEnqueues(
            context, alarmRepository, WakeConfirmOccurrenceStore.RecoveryTrigger.PROCESS_DEATH, incidentRepository
        )
        val trig1Refires = shadowAm.scheduledAlarms.filter {
            val i = shadowOf(it.operation).savedIntent
            i.action == AlarmService.ACTION_LEGACY_WAKE_CHECK_REFIRE &&
                i.getLongExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, -1L) == trig1
        }
        assertEquals(0, trig1Refires.size)
        assertTrue(
            shadowAm.scheduledAlarms.any {
                val i = shadowOf(it.operation).savedIntent
                i.action == ACTION_LEGACY_WAKE_CONFIRM_START &&
                    i.getLongExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, -1L) == trig2
            }
        )

        // Case F: Refire cap reached (highestClaimedRefire=3, timeoutClaimedRefireCount=4) -> 0 refires
        clearWakeConfirmStores()
        clearScheduledAlarms()
        val alarmF = insertTestAlarm(id = 218L, wakeConfirmDelayMinutes = 1, generation = 2, restoreEpoch = 9L)
        startAndDismissLegacyAlarm(alarmF, trig1, refireCount = WakeConfirmWorker.MAX_REFIRES, prefs = prefs)
        drainStartedIntents()
        val startF = Intent(
            shadowOf(
                shadowAm.scheduledAlarms.first {
                    shadowOf(it.operation).savedIntent.action == ACTION_LEGACY_WAKE_CONFIRM_START
                }.operation
            ).savedIntent
        )
        clearScheduledAlarms()
        deliverViaReceiverAndAwait(startF, prefs)
        val timeoutF = Intent(
            shadowOf(
                shadowAm.scheduledAlarms.first {
                    shadowOf(it.operation).savedIntent.action == ACTION_LEGACY_WAKE_CONFIRM_TIMEOUT
                }.operation
            ).savedIntent
        )
        clearScheduledAlarms()
        com.sysadmindoc.alarmclock.receiver.testLegacyWakeConfirmNowMillisProvider = { System.currentTimeMillis() + 61_000L }
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(61))
        deliverViaReceiverAndAwait(timeoutF, prefs)
        WakeConfirmOccurrenceStore.recoverPendingEnqueues(
            context, alarmRepository, WakeConfirmOccurrenceStore.RecoveryTrigger.PROCESS_DEATH, incidentRepository
        )
        assertEquals(0, shadowAm.scheduledAlarms.size)
    }
}
