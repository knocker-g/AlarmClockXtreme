package com.sysadmindoc.alarmclock.domain.session

import android.Manifest
import android.app.AlarmManager
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.provider.AlarmClock
import android.speech.tts.TextToSpeech
import android.telephony.TelephonyManager
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import com.sysadmindoc.alarmclock.AlarmClockApp
import com.sysadmindoc.alarmclock.MainActivity
import com.sysadmindoc.alarmclock.data.local.AlarmDatabase
import com.sysadmindoc.alarmclock.data.local.DurableOperationIntentDao
import com.sysadmindoc.alarmclock.data.local.IssuedOccurrenceDao
import com.sysadmindoc.alarmclock.data.local.entity.AlarmEvent
import com.sysadmindoc.alarmclock.data.local.entity.AlarmSessionEntity
import com.sysadmindoc.alarmclock.data.local.entity.DurableOperationIntent
import com.sysadmindoc.alarmclock.data.local.entity.IssuedOccurrence
import com.sysadmindoc.alarmclock.data.local.entity.ScheduleAuthorityMeta
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.data.model.AlarmOccurrenceId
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
import com.sysadmindoc.alarmclock.platform.AlarmClockHandleResult
import com.sysadmindoc.alarmclock.platform.AlarmClockIntentDeliveryGuard
import com.sysadmindoc.alarmclock.platform.AlarmClockIntentHandler
import com.sysadmindoc.alarmclock.receiver.DismissReceiver
import com.sysadmindoc.alarmclock.receiver.SnoozeCountdownReceiver
import com.sysadmindoc.alarmclock.receiver.SnoozeReceiver
import com.sysadmindoc.alarmclock.service.AlarmFireDismissContract
import com.sysadmindoc.alarmclock.service.AlarmFullScreenFallback
import com.sysadmindoc.alarmclock.service.AlarmGeneration
import com.sysadmindoc.alarmclock.service.AlarmRuntimeState
import com.sysadmindoc.alarmclock.service.AlarmService
import com.sysadmindoc.alarmclock.service.AlarmServiceCallbackPolicy
import com.sysadmindoc.alarmclock.ui.alarmfiring.AlarmFiringActivity
import com.sysadmindoc.alarmclock.ui.alarmfiring.AlarmFiringViewModel
import com.sysadmindoc.alarmclock.ui.alarmfiring.challenges.DigitalInkChallengeRecognizer
import com.sysadmindoc.alarmclock.ui.timer.TimerStore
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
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
import java.time.DayOfWeek
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class Kno39CanonicalRuntimeIntegrationTest {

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
    private val baseWallMs = 1_850_000_000_000L
    private val baseElapsedMs = 600_000L
    private val baseBootCount = 19L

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
        clearAllCanonicalTables()
        db.openHelper.writableDatabase.execSQL("DELETE FROM alarms")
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

    private fun getBooleanField(target: Any, fieldName: String): Boolean {
        val field = target::class.java.declaredFields.firstOrNull { it.name == fieldName }
            ?: throw AssertionError("${target::class.java.simpleName} missing field '$fieldName'")
        field.isAccessible = true
        return field.getBoolean(target)
    }

    private fun buildPreferencesMock(
        autoSilenceMinutes: Int = 10,
        activeAlarmSnapshot: AlarmService.Companion.ActiveAlarmSnapshot? = null
    ): PreferencesManager = mockk<PreferencesManager>(relaxed = true).apply {
        val settings = AppSettings(
            autoSilenceMinutes = autoSilenceMinutes,
            repeatMissedAlarms = false,
            showAlarmClockIcon = false,
            activeAlarmId = activeAlarmSnapshot?.alarmId,
            activeAlarmScheduledAt = activeAlarmSnapshot?.scheduledAt ?: 0L,
            activeAlarmFireId = activeAlarmSnapshot?.fireId.orEmpty(),
            activeAlarmFiredAt = activeAlarmSnapshot?.firedAt ?: 0L,
            activeAlarmState = activeAlarmSnapshot?.state ?: "FIRING",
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
        prefsOverride: PreferencesManager = buildPreferencesMock(),
        useActiveBridgeHooks: Boolean = true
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
            processSessionToken = "kno39-runtime-test"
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
        label: String = "KNO-39 Alarm $alarmId",
        generation: Int = 1,
        nextTriggerTime: Long = baseWallMs,
        repeating: Boolean = false,
        snoozeDurationMinutes: Int = 5,
        maxSnoozeCount: Int = 3,
        backupSoundEnabled: Boolean = false,
        backupSoundDelaySec: Int = 1
    ): Alarm {
        createdAlarmIds.add(alarmId)
        val alarm = Alarm(
            id = alarmId,
            hour = 7,
            minute = 0,
            label = label,
            repeatDays = if (repeating) DayOfWeek.entries.toSet() else emptySet(),
            scheduleKind = if (repeating) Alarm.SCHEDULE_KIND_REPEATING else Alarm.SCHEDULE_KIND_ONE_TIME,
            kind = Alarm.KIND_NORMAL,
            isEnabled = true,
            ringtoneUri = "silent",
            vibrationEnabled = false,
            generation = generation,
            revision = 1,
            snoozeDurationMinutes = snoozeDurationMinutes,
            maxSnoozeCount = maxSnoozeCount,
            wakeConfirmEnabled = false,
            backupSoundEnabled = backupSoundEnabled,
            backupSoundDelaySec = backupSoundDelaySec,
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
    ): AlarmSessionEntity {
        val fireId = AlarmFireDismissContract.fireId(alarm.id, scheduledAt)
        val admitOutcome = bridge.onStart(
            BridgeStartRequest(
                alarm = alarm,
                settings = AppSettings(autoSilenceMinutes = 10),
                effectiveNormalAutoSilenceMinutes = 10,
                fireId = fireId,
                canonicalBaseTriggerMs = scheduledAt,
                scheduledTargetEpochMs = scheduledAt,
                nowWallClockMs = scheduledAt,
                elapsedRealtimeMs = baseElapsedMs + (scheduledAt - baseWallMs),
                bootCount = baseBootCount
            )
        )
        return ((admitOutcome as SessionBridgeOutcome.CanonicalResult).outcome as SessionTransitionOutcome.Success).session
    }

    private suspend fun insertSnoozeWitnesses(
        session: AlarmSessionEntity,
        snoozeAt: Long,
        token: String = "snooze-witness-${session.alarmId}-$snoozeAt"
    ) {
        val occ = IssuedOccurrence(
            issueToken = token,
            alarmId = session.alarmId,
            scheduledAt = snoozeAt,
            fireId = AlarmFireDismissContract.fireId(session.alarmId, snoozeAt),
            generationId = 2L,
            status = IssuedOccurrence.STATUS_ISSUED,
            activatedAt = null,
            outcome = IssuedOccurrence.OUTCOME_PENDING,
            createdAt = baseWallMs,
            updatedAt = baseWallMs,
            baseTriggerTime = session.canonicalBaseTriggerMs,
            alarmGeneration = session.generation,
            authorityInstanceToken = session.admissionKey,
            restoreEpoch = 7L,
            scheduleRevision = session.revision.toLong(),
            definitionRevision = 0L
        )
        val intent = DurableOperationIntent(
            operationToken = token,
            alarmId = session.alarmId,
            operationEpoch = baseWallMs,
            incarnationId = session.sessionId,
            operationKind = "SNOOZE",
            expectedOwnerToken = session.admissionKey,
            expectedScheduleRevision = session.revision.toLong(),
            expectedRestoreEpoch = 7L,
            phase = DurableOperationIntent.PHASE_COMPLETED,
            intentRevision = 1L,
            originalFireId = session.fireId,
            originalScheduledAt = session.canonicalBaseTriggerMs,
            candidateSnoozeAt = snoozeAt
        )
        issuedOccurrenceDao.insertOccurrence(occ)
        durableIntentDao.insertValidatedIntent(intent)
    }

    // =========================================================================
    // PILLAR 1: CANONICAL EVENT INGRESS
    // =========================================================================

    @Test
    fun p1_receiversRejectStaleNonFgAndNonFiringAndForwardValidFg() = runBlocking {
        val tA = baseWallMs
        val tB = tA + 10_000L
        val alarmA = saveTestAlarm(39_001L, nextTriggerTime = tA)
        val alarmB = saveTestAlarm(39_002L, nextTriggerTime = tB)
        val sessionA = admitFiringSession(alarmA, tA)
        val sessionB = admitFiringSession(alarmB, tB) // LIFO FG

        // Contradictory legacy activeAlarm points to A
        AlarmService.activeAlarm.set(
            AlarmService.Companion.ActiveAlarmSnapshot(alarmA.id, tA, sessionA.fireId, tA, "FIRING")
        )
        drainStartedIntents()

        val electedB = activeBridge.electForegroundOwner(
            nowWallClockMs = tB + 500L,
            elapsedRealtimeMs = baseElapsedMs + 10_500L,
            bootCount = baseBootCount
        ) as LifoForegroundElectionResult.ForegroundOwner
        val validEnvelopeB = AlarmFireDismissContract.CanonicalEnvelope.fromSession(
            electedB.session,
            electedB.ownerLease
        )

        // 1. Stale CanonicalEnvelope on FG B (wrong sessionVersion, carrying lease metadata) -> rejected
        val staleEnvelopeB = validEnvelopeB.copy(sessionVersion = 99L)
        val dismissStaleLatch = CompletableDeferred<Unit>()
        DismissReceiver().apply {
            testCanonicalBridgeProvider = { activeBridge }
            testClockAndBootProvider = { Triple(tB + 1_000L, baseElapsedMs + 11_000L, baseBootCount) }
            testActionCompletionLatch = dismissStaleLatch
        }.onReceive(
            context,
            Intent(context, DismissReceiver::class.java).apply {
                putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarmB.id)
                putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, tB)
                putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, sessionB.fireId)
                staleEnvelopeB.writeTo(this)
            }
        )
        awaitLatch(dismissStaleLatch)
        assertNull("Stale CanonicalEnvelope must not start AlarmService", shadowOf(app).nextStartedService)

        // 2. Non-FG A (with operational lease metadata) -> rejected even though AlarmService.activeAlarm points to A
        val nonFgLatch = CompletableDeferred<Unit>()
        SnoozeReceiver().apply {
            testCanonicalBridgeProvider = { activeBridge }
            testClockAndBootProvider = { Triple(tB + 2_000L, baseElapsedMs + 12_000L, baseBootCount) }
            testActionCompletionLatch = nonFgLatch
        }.onReceive(
            context,
            Intent(context, SnoozeReceiver::class.java).apply {
                putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarmA.id)
                putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, tA)
                putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, sessionA.fireId)
                AlarmFireDismissContract.CanonicalEnvelope.fromSession(sessionA)
                    .copy(
                        ownerLeaseEpoch = 1L,
                        leaseWatermark = sessionA.creationSequence,
                        leaseToken = "lease-a"
                    )
                    .writeTo(this)
            }
        )
        awaitLatch(nonFgLatch)
        assertNull("Non-FG snooze must not start AlarmService", shadowOf(app).nextStartedService)

        // 3. Unleased envelope on FG B -> rejected; Valid FG B dismiss with operational lease -> forwards CanonicalEnvelope onto service intent
        val unleasedDismissLatch = CompletableDeferred<Unit>()
        DismissReceiver().apply {
            testCanonicalBridgeProvider = { activeBridge }
            testClockAndBootProvider = { Triple(tB + 2_500L, baseElapsedMs + 12_500L, baseBootCount) }
            testActionCompletionLatch = unleasedDismissLatch
        }.onReceive(
            context,
            Intent(context, DismissReceiver::class.java).apply {
                putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarmB.id)
                putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, tB)
                putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, sessionB.fireId)
                AlarmFireDismissContract.CanonicalEnvelope.fromSession(sessionB).writeTo(this)
            }
        )
        awaitLatch(unleasedDismissLatch)
        assertNull("Unleased CanonicalEnvelope must not start AlarmService", shadowOf(app).nextStartedService)

        val validDismissLatch = CompletableDeferred<Unit>()
        DismissReceiver().apply {
            testCanonicalBridgeProvider = { activeBridge }
            testClockAndBootProvider = { Triple(tB + 3_000L, baseElapsedMs + 13_000L, baseBootCount) }
            testActionCompletionLatch = validDismissLatch
        }.onReceive(
            context,
            Intent(context, DismissReceiver::class.java).apply {
                putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarmB.id)
                putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, tB)
                putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, sessionB.fireId)
                validEnvelopeB.writeTo(this)
            }
        )
        awaitLatch(validDismissLatch)
        val forwardedDismiss = shadowOf(app).nextStartedService
        assertNotNull("Valid FG dismiss must start AlarmService", forwardedDismiss)
        assertEquals(AlarmService.ACTION_DISMISS, forwardedDismiss!!.action)
        val forwardedEnvelope = AlarmFireDismissContract.CanonicalEnvelope.fromIntent(forwardedDismiss)
        assertEquals(validEnvelopeB, forwardedEnvelope)
        drainStartedIntents()

        // 4. Snooze FG B, then verify SnoozeReceiver rejects SNOOZED FG even while A is FIRING in background
        val snoozeAtB = tB + 300_000L
        val snoozeRes = activeBridge.onSnooze(
            BridgeSnoozeRequest(
                sessionId = sessionB.sessionId,
                expectedVersion = sessionB.sessionVersion,
                expectedState = sessionB.sessionState,
                expectedAdmissionKey = sessionB.admissionKey,
                expectedGeneration = sessionB.generation,
                expectedRevision = sessionB.revision,
                nowWallClockMs = tB + 4_000L,
                elapsedRealtimeMs = baseElapsedMs + 14_000L,
                bootCount = baseBootCount,
                targetRefireEpochMs = snoozeAtB,
                osRegistrationProof = OsSnoozeRegistrationProof.Proven(snoozeAtB),
                expectedOwnerLease = activeBridge.currentOwnerLeaseOrNull()
            )
        )
        assertTrue((snoozeRes as SessionBridgeOutcome.CanonicalResult).outcome is SessionTransitionOutcome.Success)
        insertSnoozeWitnesses(sessionRepository.getSessionById(sessionB.sessionId)!!, snoozeAtB)

        val snoozedB = sessionRepository.getSessionById(sessionB.sessionId)!!
        assertEquals(AlarmSessionState.SNOOZED.name, snoozedB.sessionState)
        val alreadySnoozedLatch = CompletableDeferred<Unit>()
        SnoozeReceiver().apply {
            testCanonicalBridgeProvider = { activeBridge }
            testClockAndBootProvider = { Triple(tB + 5_000L, baseElapsedMs + 15_000L, baseBootCount) }
            testActionCompletionLatch = alreadySnoozedLatch
        }.onReceive(
            context,
            Intent(context, SnoozeReceiver::class.java).apply {
                putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarmB.id)
                putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, tB)
                putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, sessionB.fireId)
                validEnvelopeB.writeTo(this)
            }
        )
        awaitLatch(alreadySnoozedLatch)
        assertNull("Already SNOOZED FG must not start AlarmService", shadowOf(app).nextStartedService)

        val incidents = db.alarmIncidentEventDao().getRecent(20)
        assertTrue(incidents.any { it.reasonCode == "STALE_DISMISS_CANONICAL_ENVELOPE" })
        assertTrue(incidents.any { it.reasonCode == "SNOOZE_REJECTED_NON_FOREGROUND" })
        assertTrue(incidents.any { it.reasonCode == "SNOOZE_REJECTED_ALREADY_SNOOZED" })
    }

    @Test
    fun p1_alarmClockIntentHandlerUsesCanonicalFgOverLegacyState() = runBlocking {
        val tA = baseWallMs
        val tB = tA + 10_000L
        val alarmA = saveTestAlarm(39_003L, nextTriggerTime = tA)
        val alarmB = saveTestAlarm(39_004L, nextTriggerTime = tB)
        val sessionA = admitFiringSession(alarmA, tA)
        val sessionB = admitFiringSession(alarmB, tB) // LIFO FG

        // Legacy activeAlarm falsely points to A
        AlarmService.activeAlarm.set(
            AlarmService.Companion.ActiveAlarmSnapshot(alarmA.id, tA, sessionA.fireId, tA, "FIRING")
        )
        drainStartedIntents()

        val guard = mockk<AlarmClockIntentDeliveryGuard>(relaxed = true).apply {
            every { claim(any(), any()) } returns true
        }
        val handler = AlarmClockIntentHandler(
            context = context,
            repository = alarmRepository,
            scheduler = buildRealScheduler(),
            calculator = mockk(relaxed = true),
            timerStore = mockk<TimerStore>(relaxed = true),
            deliveryGuard = guard
        ).apply {
            testCanonicalBridgeProvider = { activeBridge }
            testClockAndBootProvider = { Triple(tB + 1_000L, baseElapsedMs + 11_000L, baseBootCount) }
        }

        val snoozeResult = handler.handle(Intent(AlarmClock.ACTION_SNOOZE_ALARM))
        assertTrue(snoozeResult is AlarmClockHandleResult.Handled)
        val snoozeIntent = shadowOf(app).nextStartedService
        assertNotNull("ACTION_SNOOZE_ALARM must dispatch for canonical FG B", snoozeIntent)
        assertEquals(AlarmService.ACTION_SNOOZE, snoozeIntent!!.action)
        assertEquals(alarmB.id, snoozeIntent.getLongExtra(AlarmScheduler.EXTRA_ALARM_ID, -1L))
        assertEquals(
            AlarmFireDismissContract.CanonicalEnvelope.fromSession(sessionB, activeBridge.currentOwnerLeaseOrNull()),
            AlarmFireDismissContract.CanonicalEnvelope.fromIntent(snoozeIntent)
        )
        drainStartedIntents()

        val dismissResult = handler.handle(Intent(AlarmClock.ACTION_DISMISS_ALARM))
        assertTrue(dismissResult is AlarmClockHandleResult.Handled)
        val dismissIntent = shadowOf(app).nextStartedService
        assertNotNull("ACTION_DISMISS_ALARM must dispatch for canonical FG B", dismissIntent)
        assertEquals(AlarmService.ACTION_DISMISS, dismissIntent!!.action)
        assertEquals(alarmB.id, dismissIntent.getLongExtra(AlarmScheduler.EXTRA_ALARM_ID, -1L))
        assertEquals(
            AlarmFireDismissContract.CanonicalEnvelope.fromSession(sessionB, activeBridge.currentOwnerLeaseOrNull()),
            AlarmFireDismissContract.CanonicalEnvelope.fromIntent(dismissIntent)
        )
        drainStartedIntents()

        // Snooze B so FG is SNOOZED while A is FIRING -> ACTION_SNOOZE_ALARM must NOT dispatch even if activeAlarm says FIRING
        val snoozeOutcome = activeBridge.onSnooze(
            BridgeSnoozeRequest(
                sessionId = sessionB.sessionId,
                expectedVersion = sessionB.sessionVersion,
                expectedState = sessionB.sessionState,
                expectedAdmissionKey = sessionB.admissionKey,
                expectedGeneration = sessionB.generation,
                expectedRevision = sessionB.revision,
                nowWallClockMs = tB + 2_000L,
                elapsedRealtimeMs = baseElapsedMs + 12_000L,
                bootCount = baseBootCount,
                targetRefireEpochMs = tB + 300_000L,
                osRegistrationProof = OsSnoozeRegistrationProof.Proven(tB + 300_000L),
                expectedOwnerLease = activeBridge.currentOwnerLeaseOrNull()
            )
        )
        assertTrue((snoozeOutcome as SessionBridgeOutcome.CanonicalResult).outcome is SessionTransitionOutcome.Success)
        insertSnoozeWitnesses(sessionRepository.getSessionById(sessionB.sessionId)!!, tB + 300_000L)
        handler.handle(Intent(AlarmClock.ACTION_SNOOZE_ALARM))
        assertNull("Non-ringing SNOOZED FG must not dispatch snooze", shadowOf(app).nextStartedService)
    }

    @Test
    fun p1_alarmServiceRejectsStaleEnvelopeOnSnoozeDismissAndChallengeDucking() = runBlocking {
        val tA = baseWallMs
        val alarmA = saveTestAlarm(39_005L, nextTriggerTime = tA)
        val fireA = AlarmFireDismissContract.fireId(alarmA.id, tA)

        val (controller, service) = buildService(clockProvider = { Triple(tA, baseElapsedMs, baseBootCount) })
        try {
            val startLatch = CompletableDeferred<Unit>()
            service.testStartAlarmCompletionLatch = startLatch
            service.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarmA.id, tA, fireA, expectedGeneration = 1),
                0,
                1
            )
            awaitLatch(startLatch)

            val currentSession = sessionRepository.getActiveSessionsForAlarm(alarmA.id).single()
            val staleEnvelope = AlarmFireDismissContract.CanonicalEnvelope.fromSession(currentSession)
                .copy(sessionVersion = 99L)

            // 1. Stale ACTION_SET_CHALLENGE_DUCKING rejected
            service.onStartCommand(
                Intent(context, AlarmService::class.java).apply {
                    action = AlarmService.ACTION_SET_CHALLENGE_DUCKING
                    putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarmA.id)
                    putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, tA)
                    putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, fireA)
                    putExtra(AlarmService.EXTRA_CHALLENGE_DUCKING_ACTIVE, true)
                    staleEnvelope.writeTo(this)
                },
                0,
                2
            )
            ShadowLooper.idleMainLooper()
            assertFalse(
                "Stale ducking envelope must not enable ducking",
                getBooleanField(service, "challengeAudioDuckingActive")
            )

            // 2. Stale ACTION_SNOOZE rejected
            val snoozeLatch = CompletableDeferred<Unit>()
            service.testOnSnoozeActionCompletionLatch = snoozeLatch
            service.onStartCommand(
                AlarmFireDismissContract.snoozeServiceIntent(
                    context = context,
                    alarmId = alarmA.id,
                    scheduledAt = tA,
                    fireId = fireA,
                    snoozeAtMillis = tA + 300_000L,
                    canonicalEnvelope = staleEnvelope
                ),
                0,
                3
            )
            awaitLatch(snoozeLatch)
            assertEquals(
                AlarmSessionState.FIRING.name,
                sessionRepository.getActiveSessionsForAlarm(alarmA.id).single().sessionState
            )

            // 3. Stale ACTION_DISMISS rejected
            val dismissLatch = CompletableDeferred<Unit>()
            service.testOnDismissActionCompletionLatch = dismissLatch
            service.onStartCommand(
                AlarmFireDismissContract.dismissServiceIntent(
                    context = context,
                    alarmId = alarmA.id,
                    scheduledAt = tA,
                    fireId = fireA,
                    canonicalEnvelope = staleEnvelope
                ),
                0,
                4
            )
            awaitLatch(dismissLatch)
            assertEquals(
                AlarmSessionState.FIRING.name,
                sessionRepository.getActiveSessionsForAlarm(alarmA.id).single().sessionState
            )
            assertTrue("Audio must remain active when stale commands are rejected", service.testAudioStarted.get())
        } finally {
            controller.destroy()
        }
    }

    // =========================================================================
    // PILLAR 2: GENERIC DELIVERY GENERATION (OUTPUT SINK FENCING)
    // =========================================================================

    @Test
    fun p2_ttsOnInitPreemptedByNewAlarmOrDestroyNeverSpeaksAndShutsDown() = runBlocking {
        val tA = baseWallMs
        val alarmA = saveTestAlarm(39_006L, nextTriggerTime = tA)
        val fireA = AlarmFireDismissContract.fireId(alarmA.id, tA)
        val mockTts = mockk<TextToSpeech>(relaxed = true)
        var capturedListener: TextToSpeech.OnInitListener? = null

        val (controller, service) = buildService(clockProvider = { Triple(tA, baseElapsedMs, baseBootCount) })
        try {
            service.testTtsFactory = { _, listener ->
                capturedListener = listener
                mockTts
            }

            // Start morning announcement while idle
            service.speakMorningAnnouncement()
            assertNotNull("TTS listener must be registered", capturedListener)

            // New alarm preempts / increments deliveryEpoch and sets currentGeneration before TTS initializes
            val startLatch = CompletableDeferred<Unit>()
            service.testStartAlarmCompletionLatch = startLatch
            service.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarmA.id, tA, fireA, expectedGeneration = 1),
                0,
                1
            )
            awaitLatch(startLatch)

            // Now delayed TTS callback completes with SUCCESS -> must abort & shutdown without speaking
            capturedListener!!.onInit(TextToSpeech.SUCCESS)
            verify(exactly = 0) { mockTts.speak(any<CharSequence>(), any(), any(), any()) }
            verify(atLeast = 1) { mockTts.shutdown() }
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun p2_preemptionBeforeAudioStartAndDelayedCallMuteAreFencedByDeliveryEpoch() = runBlocking {
        val tA = baseWallMs
        val tB = tA + 5_000L
        val alarmA = saveTestAlarm(39_007L, nextTriggerTime = tA, backupSoundEnabled = true, backupSoundDelaySec = 1)
        val alarmB = saveTestAlarm(39_008L, nextTriggerTime = tB)
        val fireA = AlarmFireDismissContract.fireId(alarmA.id, tA)
        val fireB = AlarmFireDismissContract.fireId(alarmB.id, tB)

        val (controller, service) = buildService(clockProvider = { Triple(tA, baseElapsedMs, baseBootCount) })
        val preemptAttempted = AtomicBoolean(false)
        try {
            service.testBeforeAudioStartHook = {
                if (preemptAttempted.compareAndSet(false, true)) {
                    // Simulate another alarm starting / superseding while A is mid-delivery
                    service.onStartCommand(
                        AlarmFireDismissContract.startServiceIntent(context, alarmB.id, tB, fireB, expectedGeneration = 1),
                        0,
                        2
                    )
                }
            }
            val latchA = CompletableDeferred<Unit>()
            service.testStartAlarmCompletionLatch = latchA
            service.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarmA.id, tA, fireA, expectedGeneration = 1),
                0,
                1
            )
            awaitLatch(latchA)

            // Wait briefly for B's queued start to settle
            withTimeout(5_000L) {
                while (sessionRepository.getActiveSessionsForAlarm(alarmB.id).isEmpty()) {
                    ShadowLooper.idleMainLooper()
                    delay(10L)
                }
            }
            // Dismiss B and ensure service clears generation
            val dismissB = CompletableDeferred<Unit>()
            service.testOnDismissActionCompletionLatch = dismissB
            service.onStartCommand(AlarmFireDismissContract.dismissServiceIntent(context, alarmB.id, tB, fireB), 0, 3)
            awaitLatch(dismissB)

            // Dismiss A after promotion so no alarm is active
            val dismissA = CompletableDeferred<Unit>()
            service.testOnDismissActionCompletionLatch = dismissA
            service.onStartCommand(AlarmFireDismissContract.dismissServiceIntent(context, alarmA.id, tA, fireA), 0, 4)
            awaitLatch(dismissA)

            // Invoke private applyCallStateMute(CALL_STATE_OFFHOOK) when generation is cleared -> must NOT flip callMutedAudio
            val applyMuteMethod = AlarmService::class.java.getDeclaredMethod("applyCallStateMute", Int::class.javaPrimitiveType)
            applyMuteMethod.isAccessible = true
            applyMuteMethod.invoke(service, TelephonyManager.CALL_STATE_OFFHOOK)
            assertFalse(
                "Delayed call-state callback after stop must not set callMutedAudio",
                getBooleanField(service, "callMutedAudio")
            )
        } finally {
            controller.destroy()
        }
    }

    // =========================================================================
    // PILLAR 3 & 4: CANONICAL PROJECTION / NAVIGATION & LEGACY ISOLATION
    // =========================================================================

    @Test
    fun p3_p4_mainActivityUsesLifoFgElectionOverBackgroundFiringAndLegacyState() = runBlocking {
        val tA = baseWallMs
        val tB = tA + 10_000L
        val snoozeAtB = tB + 300_000L
        val alarmA = saveTestAlarm(39_009L, nextTriggerTime = tA)
        val alarmB = saveTestAlarm(39_010L, nextTriggerTime = tB)
        val sessionA = admitFiringSession(alarmA, tA) // older background FIRING
        val sessionB = admitFiringSession(alarmB, tB) // newer LIFO FG

        // Transition FG B to SNOOZED while A remains FIRING in Room
        val snoozeRes = activeBridge.onSnooze(
            BridgeSnoozeRequest(
                sessionId = sessionB.sessionId,
                expectedVersion = sessionB.sessionVersion,
                expectedState = sessionB.sessionState,
                expectedAdmissionKey = sessionB.admissionKey,
                expectedGeneration = sessionB.generation,
                expectedRevision = sessionB.revision,
                nowWallClockMs = tB + 2_000L,
                elapsedRealtimeMs = baseElapsedMs + 12_000L,
                bootCount = baseBootCount,
                targetRefireEpochMs = snoozeAtB,
                osRegistrationProof = OsSnoozeRegistrationProof.Proven(snoozeAtB),
                expectedOwnerLease = activeBridge.currentOwnerLeaseOrNull()
            )
        )
        assertTrue((snoozeRes as SessionBridgeOutcome.CanonicalResult).outcome is SessionTransitionOutcome.Success)
        insertSnoozeWitnesses(sessionRepository.getSessionById(sessionB.sessionId)!!, snoozeAtB)

        // Legacy activeAlarm falsely says FIRING on alarmA!
        AlarmService.activeAlarm.set(
            AlarmService.Companion.ActiveAlarmSnapshot(alarmA.id, tA, sessionA.fireId, tA, "FIRING")
        )
        drainStartedIntents()

        // Case A: FG is SNOOZED (B) while A is background FIRING -> MUST NOT launch AlarmFiringActivity
        val ctrlA = Robolectric.buildActivity(MainActivity::class.java)
        val actA = ctrlA.create().get()
        actA.testCanonicalBridgeProvider = { activeBridge }
        actA.testClockAndBootProvider = { Triple(tB + 3_000L, baseElapsedMs + 13_000L, baseBootCount) }
        ctrlA.start().resume()
        withTimeout(3_000L) {
            while (AlarmService.activeAlarm.get()?.alarmId != alarmB.id) {
                ShadowLooper.idleMainLooper()
                delay(15L)
            }
        }
        val launchedA = shadowOf(app).nextStartedActivity
        assertNotEquals(
            "MainActivity must NOT launch AlarmFiringActivity when FG is SNOOZED even if background session is FIRING",
            AlarmFiringActivity::class.java.name,
            launchedA?.component?.className
        )
        ctrlA.pause().stop().destroy()

        // Case B: Dismiss FG B so A promotes to FG FIRING -> MUST launch AlarmFiringActivity for A with CanonicalEnvelope
        val updatedB = sessionRepository.getSessionById(sessionB.sessionId)!!
        val stopRes = activeBridge.onStop(
            BridgeTerminalRequest(
                sessionId = updatedB.sessionId,
                expectedVersion = updatedB.sessionVersion,
                expectedState = updatedB.sessionState,
                expectedAdmissionKey = updatedB.admissionKey,
                expectedGeneration = updatedB.generation,
                expectedRevision = updatedB.revision,
                nowWallClockMs = tB + 4_000L,
                elapsedRealtimeMs = baseElapsedMs + 14_000L,
                bootCount = baseBootCount,
                expectedOwnerLease = activeBridge.currentOwnerLeaseOrNull()
            )
        )
        assertTrue((stopRes as SessionBridgeOutcome.CanonicalResult).outcome is SessionTransitionOutcome.Success)
        AlarmService.activeAlarm.set(null) // even with null legacy activeAlarm
        drainStartedIntents()

        val ctrlB = Robolectric.buildActivity(MainActivity::class.java)
        val actB = ctrlB.create().get()
        actB.testCanonicalBridgeProvider = { activeBridge }
        actB.testClockAndBootProvider = { Triple(tB + 5_000L, baseElapsedMs + 15_000L, baseBootCount) }
        ctrlB.start().resume()
        val launchedB = withTimeout(3_000L) {
            while (true) {
                ShadowLooper.idleMainLooper()
                val next = shadowOf(app).nextStartedActivity
                if (next?.component?.className == AlarmFiringActivity::class.java.name) return@withTimeout next
                delay(20L)
            }
            @Suppress("UNREACHABLE_CODE")
            error("unreachable")
        }
        assertEquals(alarmA.id, launchedB.getLongExtra(AlarmScheduler.EXTRA_ALARM_ID, -1L))
        assertEquals(
            AlarmFireDismissContract.CanonicalEnvelope.fromSession(sessionA),
            AlarmFireDismissContract.CanonicalEnvelope.fromIntent(launchedB)
        )
        ctrlB.pause().stop().destroy()
        Unit
    }

    @Test
    fun p3_p4_alarmFiringViewModelProjectsCanonicalSnoozeCountAndRejectsStaleOrNonFg() = runBlocking {
        val tA = baseWallMs
        val snooze1 = tA + 300_000L
        val snooze2 = snooze1 + 300_000L
        val alarmA = saveTestAlarm(39_011L, nextTriggerTime = tA)
        var sessionA = admitFiringSession(alarmA, tA)

        // Snooze + Refire twice so canonical snoozeCount == 2
        activeBridge.onSnooze(
            BridgeSnoozeRequest(
                sessionId = sessionA.sessionId,
                expectedVersion = sessionA.sessionVersion,
                expectedState = sessionA.sessionState,
                expectedAdmissionKey = sessionA.admissionKey,
                expectedGeneration = sessionA.generation,
                expectedRevision = sessionA.revision,
                nowWallClockMs = tA + 1_000L,
                elapsedRealtimeMs = baseElapsedMs + 1_000L,
                bootCount = baseBootCount,
                targetRefireEpochMs = snooze1,
                osRegistrationProof = OsSnoozeRegistrationProof.Proven(snooze1),
                expectedOwnerLease = activeBridge.currentOwnerLeaseOrNull()
            )
        )
        sessionA = sessionRepository.getSessionById(sessionA.sessionId)!!
        activeBridge.onSnoozeRefire(
            BridgeSnoozeRefireRequest(
                alarmId = alarmA.id,
                scheduledAtEpochMs = snooze1,
                expectedGeneration = sessionA.generation,
                expectedRevision = sessionA.revision,
                expectedVersion = sessionA.sessionVersion,
                expectedSessionId = sessionA.sessionId,
                nowWallClockMs = snooze1,
                elapsedRealtimeMs = baseElapsedMs + 300_000L,
                bootCount = baseBootCount
            )
        )
        sessionA = sessionRepository.getSessionById(sessionA.sessionId)!!
        activeBridge.onSnooze(
            BridgeSnoozeRequest(
                sessionId = sessionA.sessionId,
                expectedVersion = sessionA.sessionVersion,
                expectedState = sessionA.sessionState,
                expectedAdmissionKey = sessionA.admissionKey,
                expectedGeneration = sessionA.generation,
                expectedRevision = sessionA.revision,
                nowWallClockMs = snooze1 + 1_000L,
                elapsedRealtimeMs = baseElapsedMs + 301_000L,
                bootCount = baseBootCount,
                targetRefireEpochMs = snooze2,
                osRegistrationProof = OsSnoozeRegistrationProof.Proven(snooze2),
                expectedOwnerLease = activeBridge.currentOwnerLeaseOrNull()
            )
        )
        sessionA = sessionRepository.getSessionById(sessionA.sessionId)!!
        activeBridge.onSnoozeRefire(
            BridgeSnoozeRefireRequest(
                alarmId = alarmA.id,
                scheduledAtEpochMs = snooze2,
                expectedGeneration = sessionA.generation,
                expectedRevision = sessionA.revision,
                expectedVersion = sessionA.sessionVersion,
                expectedSessionId = sessionA.sessionId,
                nowWallClockMs = snooze2,
                elapsedRealtimeMs = baseElapsedMs + 600_000L,
                bootCount = baseBootCount
            )
        )
        val fgSession = sessionRepository.getSessionById(sessionA.sessionId)!!
        assertEquals(2, fgSession.snoozeCount)

        // Contradictory legacy AlarmRuntimeState / activeAlarm = null
        AlarmRuntimeState.clear(context, alarmA.id)
        AlarmService.activeAlarm.set(null)

        val validHandle = SavedStateHandle(
            mapOf(
                AlarmScheduler.EXTRA_ALARM_ID to alarmA.id,
                AlarmScheduler.EXTRA_SCHEDULED_AT to snooze2,
                AlarmScheduler.EXTRA_ALARM_FIRE_ID to AlarmFireDismissContract.fireId(alarmA.id, snooze2),
                AlarmService.EXTRA_ALARM_STATE to "FIRING",
                AlarmFireDismissContract.EXTRA_CANONICAL_SESSION_ID to fgSession.sessionId,
                AlarmFireDismissContract.EXTRA_CANONICAL_VERSION to fgSession.sessionVersion,
                AlarmFireDismissContract.EXTRA_CANONICAL_GENERATION to fgSession.generation,
                AlarmFireDismissContract.EXTRA_CANONICAL_REVISION to fgSession.revision,
                AlarmFireDismissContract.EXTRA_CANONICAL_OCCURRENCE_KEY to fgSession.occurrenceKey
            )
        )
        val prefs = buildPreferencesMock()
        val vm = AlarmFiringViewModel(
            appContext = context,
            savedStateHandle = validHandle,
            repository = alarmRepository,
            eventRepository = mockk(relaxed = true),
            preferencesManager = prefs,
            weatherRepository = mockk(relaxed = true),
            digitalInkChallengeRecognizer = mockk<DigitalInkChallengeRecognizer>(relaxed = true)
        ).apply {
            testCanonicalBridgeProvider = { activeBridge }
            testClockAndBootProvider = { Triple(snooze2 + 1_000L, baseElapsedMs + 601_000L, baseBootCount) }
        }
        vm.reloadForTesting()
        withTimeout(5_000L) {
            while (!vm.uiState.value.alarmLoaded) {
                ShadowLooper.idleMainLooper()
                delay(10L)
            }
        }

        val ui = vm.uiState.value
        assertTrue(ui.alarmLoaded)
        assertEquals(2, ui.snoozesUsed)
        assertEquals("FIRING", ui.activeState)
        assertEquals(fgSession.sessionId, ui.sessionId)
        assertEquals(fgSession.sessionVersion, ui.sessionVersion)
        assertEquals(fgSession.occurrenceKey, ui.occurrenceKey)

        // Launch guard with ignoreLegacyActiveAlarm=true allows valid FIRING activity even when legacy activeAlarm == null
        assertNull(
            AlarmService.shouldRejectFiringUiLaunch(
                alarmId = alarmA.id,
                scheduledAt = snooze2,
                fireId = AlarmFireDismissContract.fireId(alarmA.id, snooze2),
                incomingState = "FIRING",
                ignoreLegacyActiveAlarm = true
            )
        )

        // Stale envelope in SavedStateHandle emits finish event
        val staleHandle = SavedStateHandle(
            mapOf(
                AlarmScheduler.EXTRA_ALARM_ID to alarmA.id,
                AlarmScheduler.EXTRA_SCHEDULED_AT to snooze2,
                AlarmScheduler.EXTRA_ALARM_FIRE_ID to AlarmFireDismissContract.fireId(alarmA.id, snooze2),
                AlarmService.EXTRA_ALARM_STATE to "FIRING",
                AlarmFireDismissContract.EXTRA_CANONICAL_SESSION_ID to fgSession.sessionId,
                AlarmFireDismissContract.EXTRA_CANONICAL_VERSION to 999L,
                AlarmFireDismissContract.EXTRA_CANONICAL_GENERATION to fgSession.generation,
                AlarmFireDismissContract.EXTRA_CANONICAL_REVISION to fgSession.revision,
                AlarmFireDismissContract.EXTRA_CANONICAL_OCCURRENCE_KEY to fgSession.occurrenceKey
            )
        )
        val staleVm = AlarmFiringViewModel(
            appContext = context,
            savedStateHandle = staleHandle,
            repository = alarmRepository,
            eventRepository = mockk(relaxed = true),
            preferencesManager = prefs,
            weatherRepository = mockk(relaxed = true),
            digitalInkChallengeRecognizer = mockk<DigitalInkChallengeRecognizer>(relaxed = true)
        ).apply {
            testCanonicalBridgeProvider = { activeBridge }
            testClockAndBootProvider = { Triple(snooze2 + 1_000L, baseElapsedMs + 601_000L, baseBootCount) }
        }
        staleVm.reloadForTesting()
        withTimeout(5_000L) {
            while (staleVm.finishEvents.replayCache.isEmpty()) {
                ShadowLooper.idleMainLooper()
                delay(10L)
            }
        }
        assertEquals(Unit, staleVm.finishEvents.first())
    }

    @Test
    fun p4_bridgeOffLeavesZeroCanonicalDbRowsAcrossServiceReceiversAndHandlers() = runBlocking {
        val tA = baseWallMs
        val alarmA = saveTestAlarm(39_012L, nextTriggerTime = tA)
        val fireA = AlarmFireDismissContract.fireId(alarmA.id, tA)

        // Default Bridge OFF via ProductionSchedulingRouteAuthority / SessionRuntimeBridgeAuthority
        val offAuthority = SessionRuntimeBridgeAuthority()
        assertFalse(offAuthority.isBridgeActive())

        val (controller, service) = buildService(
            bridgeProvider = { null },
            useActiveBridgeHooks = false
        )
        try {
            val lStart = CompletableDeferred<Unit>()
            service.testStartAlarmCompletionLatch = lStart
            service.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarmA.id, tA, fireA, expectedGeneration = 1),
                0,
                1
            )
            awaitLatch(lStart)
            assertEquals(alarmA.id, AlarmService.activeAlarm.get()?.alarmId)

            val guard = mockk<AlarmClockIntentDeliveryGuard>(relaxed = true).apply {
                every { claim(any(), any()) } returns true
            }
            val handler = AlarmClockIntentHandler(
                context = context,
                repository = alarmRepository,
                scheduler = buildRealScheduler(),
                calculator = mockk(relaxed = true),
                timerStore = mockk<TimerStore>(relaxed = true),
                deliveryGuard = guard
            )
            handler.handle(Intent(AlarmClock.ACTION_DISMISS_ALARM))
            val handlerIntent = shadowOf(app).nextStartedService
            assertNotNull(handlerIntent)
            assertNull("Bridge OFF must not attach CanonicalEnvelope", AlarmFireDismissContract.CanonicalEnvelope.fromIntent(handlerIntent))

            service.onStartCommand(handlerIntent, 0, 2)
            withTimeout(5_000L) {
                while (AlarmService.activeAlarm.get() != null) {
                    ShadowLooper.idleMainLooper()
                    delay(10L)
                }
            }

            assertEquals(0, countTableRows("alarm_sessions"))
            assertEquals(0, countTableRows("alarm_admission_tombstones"))
        } finally {
            controller.destroy()
        }
    }

    // =========================================================================
    // KNO-39 P1-A1: RUNTIME AUTHORITY CLOSURE (F44-F47 + ADDITIONAL)
    // =========================================================================

    @Test
    fun p1a1_f44_receiversRejectNullAndPartialEnvelopeNoReissue() = runBlocking {
        val tB = baseWallMs + 10_000L
        val alarmB = saveTestAlarm(39_101L, nextTriggerTime = tB)
        val sessionB = admitFiringSession(alarmB, tB)
        drainStartedIntents()

        // 1. Null CanonicalEnvelope on DismissReceiver -> rejected, zero service start
        val dismissNullLatch = CompletableDeferred<Unit>()
        DismissReceiver().apply {
            testCanonicalBridgeProvider = { activeBridge }
            testClockAndBootProvider = { Triple(tB + 1_000L, baseElapsedMs + 11_000L, baseBootCount) }
            testActionCompletionLatch = dismissNullLatch
        }.onReceive(
            context,
            Intent(context, DismissReceiver::class.java).apply {
                putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarmB.id)
                putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, tB)
                putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, sessionB.fireId)
            }
        )
        awaitLatch(dismissNullLatch)
        assertNull("Null CanonicalEnvelope on DismissReceiver must not start AlarmService", shadowOf(app).nextStartedService)

        // 2. Partial CanonicalEnvelope on DismissReceiver -> rejected
        val dismissPartialLatch = CompletableDeferred<Unit>()
        DismissReceiver().apply {
            testCanonicalBridgeProvider = { activeBridge }
            testClockAndBootProvider = { Triple(tB + 1_500L, baseElapsedMs + 11_500L, baseBootCount) }
            testActionCompletionLatch = dismissPartialLatch
        }.onReceive(
            context,
            Intent(context, DismissReceiver::class.java).apply {
                putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarmB.id)
                putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, tB)
                putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, sessionB.fireId)
                putExtra(AlarmFireDismissContract.EXTRA_CANONICAL_SESSION_ID, sessionB.sessionId)
            }
        )
        awaitLatch(dismissPartialLatch)
        assertNull("Partial CanonicalEnvelope on DismissReceiver must not start AlarmService", shadowOf(app).nextStartedService)

        // 3. Null CanonicalEnvelope on SnoozeReceiver -> rejected
        val snoozeNullLatch = CompletableDeferred<Unit>()
        SnoozeReceiver().apply {
            testCanonicalBridgeProvider = { activeBridge }
            testClockAndBootProvider = { Triple(tB + 2_000L, baseElapsedMs + 12_000L, baseBootCount) }
            testActionCompletionLatch = snoozeNullLatch
        }.onReceive(
            context,
            Intent(context, SnoozeReceiver::class.java).apply {
                putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarmB.id)
                putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, tB)
                putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, sessionB.fireId)
            }
        )
        awaitLatch(snoozeNullLatch)
        assertNull("Null CanonicalEnvelope on SnoozeReceiver must not start AlarmService", shadowOf(app).nextStartedService)

        // 4. Partial CanonicalEnvelope on SnoozeReceiver -> rejected
        val snoozePartialLatch = CompletableDeferred<Unit>()
        SnoozeReceiver().apply {
            testCanonicalBridgeProvider = { activeBridge }
            testClockAndBootProvider = { Triple(tB + 2_500L, baseElapsedMs + 12_500L, baseBootCount) }
            testActionCompletionLatch = snoozePartialLatch
        }.onReceive(
            context,
            Intent(context, SnoozeReceiver::class.java).apply {
                putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarmB.id)
                putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, tB)
                putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, sessionB.fireId)
                putExtra(AlarmFireDismissContract.EXTRA_CANONICAL_SESSION_ID, sessionB.sessionId)
            }
        )
        awaitLatch(snoozePartialLatch)
        assertNull("Partial CanonicalEnvelope on SnoozeReceiver must not start AlarmService", shadowOf(app).nextStartedService)

        val incidents = db.alarmIncidentEventDao().getRecent(20)
        assertTrue(incidents.any { it.reasonCode == "DISMISS_REJECTED_MISSING_OR_INVALID_ENVELOPE" })
        assertTrue(incidents.any { it.reasonCode == "SNOOZE_REJECTED_MISSING_OR_INVALID_ENVELOPE" })
        assertEquals(
            AlarmSessionState.FIRING.name,
            sessionRepository.getSessionById(sessionB.sessionId)!!.sessionState
        )
    }

    @Test
    fun p1a1_f44_uiAndDuckingRejectNullPartialAndStaleEnvelope() = runBlocking {
        val tA = baseWallMs
        val alarmA = saveTestAlarm(39_102L, nextTriggerTime = tA)
        val fireA = AlarmFireDismissContract.fireId(alarmA.id, tA)

        val (controller, service) = buildService(clockProvider = { Triple(tA, baseElapsedMs, baseBootCount) })
        try {
            val startLatch = CompletableDeferred<Unit>()
            service.testStartAlarmCompletionLatch = startLatch
            service.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarmA.id, tA, fireA, expectedGeneration = 1),
                0,
                1
            )
            awaitLatch(startLatch)

            val sessionA = sessionRepository.getActiveSessionsForAlarm(alarmA.id).single()
            val validEnvelope = AlarmFireDismissContract.CanonicalEnvelope.fromSession(
                sessionA,
                activeBridge.currentOwnerLeaseOrNull()
            )

            // 1. AlarmFiringActivity with Bridge Active + null envelope -> finishes immediately
            val nullActivityIntent = Intent(context, AlarmFiringActivity::class.java).apply {
                putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarmA.id)
                putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, tA)
                putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, fireA)
                putExtra(AlarmService.EXTRA_ALARM_STATE, "FIRING")
            }
            val actNullCtrl = Robolectric.buildActivity(AlarmFiringActivity::class.java, nullActivityIntent)
            actNullCtrl.get().testCanonicalBridgeProvider = { activeBridge }
            val actNull = actNullCtrl.create().get()
            ShadowLooper.idleMainLooper()
            assertTrue("AlarmFiringActivity without CanonicalEnvelope must finish", actNull.isFinishing)
            actNullCtrl.destroy()

            // 2. AlarmFiringActivity with Bridge Active + partial envelope -> finishes immediately
            val partialActivityIntent = Intent(nullActivityIntent).apply {
                putExtra(AlarmFireDismissContract.EXTRA_CANONICAL_SESSION_ID, sessionA.sessionId)
            }
            val actPartialCtrl = Robolectric.buildActivity(AlarmFiringActivity::class.java, partialActivityIntent)
            actPartialCtrl.get().testCanonicalBridgeProvider = { activeBridge }
            val actPartial = actPartialCtrl.create().get()
            ShadowLooper.idleMainLooper()
            assertTrue("AlarmFiringActivity with partial CanonicalEnvelope must finish", actPartial.isFinishing)
            actPartialCtrl.destroy()

            // 3. AlarmFiringViewModel without CanonicalEnvelope -> emits finish event
            val prefs = buildPreferencesMock()
            val vmNull = AlarmFiringViewModel(
                appContext = context,
                savedStateHandle = SavedStateHandle(
                    mapOf(
                        AlarmScheduler.EXTRA_ALARM_ID to alarmA.id,
                        AlarmScheduler.EXTRA_SCHEDULED_AT to tA,
                        AlarmScheduler.EXTRA_ALARM_FIRE_ID to fireA,
                        AlarmService.EXTRA_ALARM_STATE to "FIRING"
                    )
                ),
                repository = alarmRepository,
                eventRepository = mockk(relaxed = true),
                preferencesManager = prefs,
                weatherRepository = mockk(relaxed = true),
                digitalInkChallengeRecognizer = mockk<DigitalInkChallengeRecognizer>(relaxed = true)
            ).apply {
                testCanonicalBridgeProvider = { activeBridge }
                testClockAndBootProvider = { Triple(tA + 1_000L, baseElapsedMs + 1_000L, baseBootCount) }
            }
            vmNull.reloadForTesting()
            withTimeout(5_000L) {
                while (vmNull.finishEvents.replayCache.isEmpty()) {
                    ShadowLooper.idleMainLooper()
                    delay(10L)
                }
            }
            assertEquals(Unit, vmNull.finishEvents.first())

            // 4. ACTION_SET_CHALLENGE_DUCKING with null envelope -> rejected
            val duckNullLatch = CompletableDeferred<Unit>()
            service.testOnDuckingActionCompletionLatch = duckNullLatch
            service.onStartCommand(
                Intent(context, AlarmService::class.java).apply {
                    action = AlarmService.ACTION_SET_CHALLENGE_DUCKING
                    putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarmA.id)
                    putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, tA)
                    putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, fireA)
                    putExtra(AlarmService.EXTRA_CHALLENGE_DUCKING_ACTIVE, true)
                },
                0,
                2
            )
            awaitLatch(duckNullLatch)
            assertFalse("Null envelope ducking must stay inactive", getBooleanField(service, "challengeAudioDuckingActive"))

            // 5. ACTION_SET_CHALLENGE_DUCKING with partial envelope -> rejected
            val duckPartialLatch = CompletableDeferred<Unit>()
            service.testOnDuckingActionCompletionLatch = duckPartialLatch
            service.onStartCommand(
                Intent(context, AlarmService::class.java).apply {
                    action = AlarmService.ACTION_SET_CHALLENGE_DUCKING
                    putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarmA.id)
                    putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, tA)
                    putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, fireA)
                    putExtra(AlarmService.EXTRA_CHALLENGE_DUCKING_ACTIVE, true)
                    putExtra(AlarmFireDismissContract.EXTRA_CANONICAL_SESSION_ID, sessionA.sessionId)
                },
                0,
                3
            )
            awaitLatch(duckPartialLatch)
            assertFalse("Partial envelope ducking must stay inactive", getBooleanField(service, "challengeAudioDuckingActive"))

            // 6. ACTION_SET_CHALLENGE_DUCKING with valid CanonicalEnvelope -> accepted
            val duckValidLatch = CompletableDeferred<Unit>()
            service.testOnDuckingActionCompletionLatch = duckValidLatch
            service.onStartCommand(
                Intent(context, AlarmService::class.java).apply {
                    action = AlarmService.ACTION_SET_CHALLENGE_DUCKING
                    putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarmA.id)
                    putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, tA)
                    putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, fireA)
                    putExtra(AlarmService.EXTRA_CHALLENGE_DUCKING_ACTIVE, true)
                    validEnvelope.writeTo(this)
                },
                0,
                4
            )
            awaitLatch(duckValidLatch)
            assertTrue("Valid CanonicalEnvelope must activate ducking", getBooleanField(service, "challengeAudioDuckingActive"))
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun p1a1_f45_abaAndUnobservedWriterWatermarkRejected() = runBlocking {
        val tA = baseWallMs
        val tB = tA + 10_000L
        val alarmA = saveTestAlarm(39_103L, nextTriggerTime = tA)
        val alarmB = saveTestAlarm(39_104L, nextTriggerTime = tB)
        val fireA = AlarmFireDismissContract.fireId(alarmA.id, tA)
        val fireB = AlarmFireDismissContract.fireId(alarmB.id, tB)

        val (controller, service) = buildService(clockProvider = { Triple(tA, baseElapsedMs, baseBootCount) })
        try {
            // Start A -> mints ownerLeaseA with observedSequenceWatermark W_A
            val startALatch = CompletableDeferred<Unit>()
            service.testStartAlarmCompletionLatch = startALatch
            service.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarmA.id, tA, fireA, expectedGeneration = 1),
                0,
                1
            )
            awaitLatch(startALatch)

            val sessionA = sessionRepository.getActiveSessionsForAlarm(alarmA.id).single()
            val leaseA = activeBridge.currentOwnerLeaseOrNull()
            assertNotNull("Starting A must establish ownerLeaseA", leaseA)
            val staleEnvA = AlarmFireDismissContract.CanonicalEnvelope.fromSession(sessionA, leaseA)
            assertTrue(staleEnvA.ownerLeaseEpoch > 0L && staleEnvA.leaseWatermark > 0L)

            // Unobserved second writer admits AND completes B directly in Room (bypassing activeBridge!)
            val secondWriter = AlarmSessionTransitionEngine(sessionRepository)
            val occKeyB = AlarmOccurrenceId.fromAlarm(alarmB, tB).key
            val admitB = secondWriter.admitSession(
                AlarmSessionInactiveAdapter.createAdmitEvent(
                    alarm = alarmB,
                    settings = AppSettings(autoSilenceMinutes = 10),
                    effectiveNormalAutoSilenceMinutes = 10,
                    fireId = fireB,
                    occurrenceKey = occKeyB,
                    canonicalBaseTriggerMs = tB,
                    scheduledTargetEpochMs = tB,
                    nowEpochMs = tB,
                    elapsedRealtimeMs = baseElapsedMs + 10_000L,
                    bootCount = baseBootCount
                )
            )
            val sessionB = (admitB as SessionTransitionOutcome.Success).session
            val stopB = secondWriter.transitionSession(
                sessionId = sessionB.sessionId,
                event = AlarmSessionEvent.Stop(tB + 1_000L),
                expectedVersion = sessionB.sessionVersion,
                expectedState = sessionB.sessionState,
                expectedAdmissionKey = sessionB.admissionKey,
                expectedGeneration = sessionB.generation,
                expectedRevision = sessionB.revision,
                currentWallClockMs = tB + 1_000L,
                currentElapsedRealtimeMs = baseElapsedMs + 11_000L,
                currentBootCount = baseBootCount,
                requireForegroundOwner = true
            )
            assertTrue(stopB is SessionTransitionOutcome.Success)
            assertTrue(
                "Observed watermark must advance past leaseA",
                activeBridge.observedSequenceWatermark() > leaseA!!.observedSequenceWatermark
            )
            drainStartedIntents()

            // A is once again top non-completed session in Room (A -> B -> A),
            // but pre-B envelope staleEnvA must be REJECTED across all runtime paths!

            // 1. DismissReceiver rejects staleEnvA
            val dismissLatch = CompletableDeferred<Unit>()
            DismissReceiver().apply {
                testCanonicalBridgeProvider = { activeBridge }
                testClockAndBootProvider = { Triple(tB + 2_000L, baseElapsedMs + 12_000L, baseBootCount) }
                testActionCompletionLatch = dismissLatch
            }.onReceive(
                context,
                Intent(context, DismissReceiver::class.java).apply {
                    putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarmA.id)
                    putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, tA)
                    putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, fireA)
                    staleEnvA.writeTo(this)
                }
            )
            awaitLatch(dismissLatch)
            assertNull("Pre-ABA DismissReceiver envelope must be rejected", shadowOf(app).nextStartedService)

            // 2. SnoozeReceiver rejects staleEnvA
            val snoozeLatch = CompletableDeferred<Unit>()
            SnoozeReceiver().apply {
                testCanonicalBridgeProvider = { activeBridge }
                testClockAndBootProvider = { Triple(tB + 2_500L, baseElapsedMs + 12_500L, baseBootCount) }
                testActionCompletionLatch = snoozeLatch
            }.onReceive(
                context,
                Intent(context, SnoozeReceiver::class.java).apply {
                    putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarmA.id)
                    putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, tA)
                    putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, fireA)
                    staleEnvA.writeTo(this)
                }
            )
            awaitLatch(snoozeLatch)
            assertNull("Pre-ABA SnoozeReceiver envelope must be rejected", shadowOf(app).nextStartedService)

            // 3. AlarmFiringViewModel rejects staleEnvA in SavedStateHandle
            val vmStale = AlarmFiringViewModel(
                appContext = context,
                savedStateHandle = SavedStateHandle(
                    mapOf(
                        AlarmScheduler.EXTRA_ALARM_ID to alarmA.id,
                        AlarmScheduler.EXTRA_SCHEDULED_AT to tA,
                        AlarmScheduler.EXTRA_ALARM_FIRE_ID to fireA,
                        AlarmService.EXTRA_ALARM_STATE to "FIRING",
                        AlarmFireDismissContract.EXTRA_CANONICAL_SESSION_ID to staleEnvA.sessionId,
                        AlarmFireDismissContract.EXTRA_CANONICAL_VERSION to staleEnvA.sessionVersion,
                        AlarmFireDismissContract.EXTRA_CANONICAL_GENERATION to staleEnvA.generation,
                        AlarmFireDismissContract.EXTRA_CANONICAL_REVISION to staleEnvA.revision,
                        AlarmFireDismissContract.EXTRA_CANONICAL_OCCURRENCE_KEY to staleEnvA.occurrenceKey,
                        AlarmFireDismissContract.EXTRA_CANONICAL_OWNER_EPOCH to staleEnvA.ownerLeaseEpoch,
                        AlarmFireDismissContract.EXTRA_CANONICAL_LEASE_WATERMARK to staleEnvA.leaseWatermark,
                        AlarmFireDismissContract.EXTRA_CANONICAL_LEASE_TOKEN to staleEnvA.leaseToken
                    )
                ),
                repository = alarmRepository,
                eventRepository = mockk(relaxed = true),
                preferencesManager = buildPreferencesMock(),
                weatherRepository = mockk(relaxed = true),
                digitalInkChallengeRecognizer = mockk<DigitalInkChallengeRecognizer>(relaxed = true)
            ).apply {
                testCanonicalBridgeProvider = { activeBridge }
                testClockAndBootProvider = { Triple(tB + 3_000L, baseElapsedMs + 13_000L, baseBootCount) }
            }
            vmStale.reloadForTesting()
            withTimeout(5_000L) {
                while (vmStale.finishEvents.replayCache.isEmpty()) {
                    ShadowLooper.idleMainLooper()
                    delay(10L)
                }
            }
            assertEquals(Unit, vmStale.finishEvents.first())

            // 4. AlarmService ACTION_SET_CHALLENGE_DUCKING & ACTION_DISMISS reject staleEnvA
            val duckLatch = CompletableDeferred<Unit>()
            service.testOnDuckingActionCompletionLatch = duckLatch
            service.onStartCommand(
                Intent(context, AlarmService::class.java).apply {
                    action = AlarmService.ACTION_SET_CHALLENGE_DUCKING
                    putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarmA.id)
                    putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, tA)
                    putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, fireA)
                    putExtra(AlarmService.EXTRA_CHALLENGE_DUCKING_ACTIVE, true)
                    staleEnvA.writeTo(this)
                },
                0,
                2
            )
            awaitLatch(duckLatch)
            assertFalse("Pre-ABA ducking must remain false", getBooleanField(service, "challengeAudioDuckingActive"))

            val svcDismissLatch = CompletableDeferred<Unit>()
            service.testOnDismissActionCompletionLatch = svcDismissLatch
            service.onStartCommand(
                AlarmFireDismissContract.dismissServiceIntent(
                    context = context,
                    alarmId = alarmA.id,
                    scheduledAt = tA,
                    fireId = fireA,
                    canonicalEnvelope = staleEnvA
                ),
                0,
                3
            )
            awaitLatch(svcDismissLatch)
            assertEquals(
                AlarmSessionState.FIRING.name,
                sessionRepository.getSessionById(sessionA.sessionId)!!.sessionState
            )
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun p1a1_f46_pendingIntentIdentityWithFlagUpdateCurrent() {
        val alarmId = 39_105L
        val tA = baseWallMs
        val fireA = AlarmFireDismissContract.fireId(alarmId, tA)

        val env1 = AlarmFireDismissContract.CanonicalEnvelope(
            sessionId = "sess-a",
            sessionVersion = 1L,
            generation = 1,
            revision = 1,
            occurrenceKey = "occ-a",
            ownerLeaseEpoch = 1L,
            leaseWatermark = 10L,
            leaseToken = "token-1"
        )
        val env2 = env1.copy(
            sessionVersion = 2L,
            ownerLeaseEpoch = 2L,
            leaseWatermark = 11L
        )

        val fsiPi1 = AlarmFireDismissContract.firingFullScreenPendingIntent(
            context, alarmId, tA, fireA, tA, "fsi", env1
        )
        val fsiPi2 = AlarmFireDismissContract.firingFullScreenPendingIntent(
            context, alarmId, tA, fireA, tA, "fsi", env2
        )
        assertNotEquals("Canonical FSI PIs must use distinct request codes", fsiPi1, fsiPi2)
        assertEquals(env1, AlarmFireDismissContract.CanonicalEnvelope.fromIntent(shadowOf(fsiPi1).savedIntent))
        assertEquals(env2, AlarmFireDismissContract.CanonicalEnvelope.fromIntent(shadowOf(fsiPi2).savedIntent))

        val snoozePi1 = AlarmFireDismissContract.snoozeActionPendingIntent(context, alarmId, tA, fireA, tA, env1)
        val snoozePi2 = AlarmFireDismissContract.snoozeActionPendingIntent(context, alarmId, tA, fireA, tA, env2)
        assertNotEquals("Canonical Snooze PIs must not overwrite older lease via FLAG_UPDATE_CURRENT", snoozePi1, snoozePi2)
        assertEquals(env1, AlarmFireDismissContract.CanonicalEnvelope.fromIntent(shadowOf(snoozePi1).savedIntent))
        assertEquals(env2, AlarmFireDismissContract.CanonicalEnvelope.fromIntent(shadowOf(snoozePi2).savedIntent))

        val dismissPi1 = AlarmFireDismissContract.dismissActionPendingIntent(context, alarmId, tA, fireA, tA, env1)
        val dismissPi2 = AlarmFireDismissContract.dismissActionPendingIntent(context, alarmId, tA, fireA, tA, env2)
        assertNotEquals("Canonical Dismiss PIs must not overwrite older lease via FLAG_UPDATE_CURRENT", dismissPi1, dismissPi2)
        assertEquals(env1, AlarmFireDismissContract.CanonicalEnvelope.fromIntent(shadowOf(dismissPi1).savedIntent))
        assertEquals(env2, AlarmFireDismissContract.CanonicalEnvelope.fromIntent(shadowOf(dismissPi2).savedIntent))

        // Legacy PI (canonicalEnvelope == null) keeps original occurrenceUri & requestCode
        val legacyPi = AlarmFireDismissContract.dismissActionPendingIntent(context, alarmId, tA, fireA, tA, null)
        assertNull(AlarmFireDismissContract.CanonicalEnvelope.fromIntent(shadowOf(legacyPi).savedIntent))
        assertEquals(
            AlarmFireDismissContract.occurrenceUri("dismiss", alarmId, tA, fireA, null),
            shadowOf(legacyPi).savedIntent.data
        )
    }

    @Test
    fun p1a1_f47_externalOwnerChangeFencesAudioAndTeardownHaptic() = runBlocking {
        val tA = baseWallMs
        val tB = tA + 5_000L
        val alarmA = saveTestAlarm(39_106L, nextTriggerTime = tA)
        val alarmB = saveTestAlarm(39_107L, nextTriggerTime = tB)
        val fireA = AlarmFireDismissContract.fireId(alarmA.id, tA)
        val fireB = AlarmFireDismissContract.fireId(alarmB.id, tB)

        val (controller, service) = buildService(clockProvider = { Triple(tA, baseElapsedMs, baseBootCount) })
        val externalPreemptDone = AtomicBoolean(false)
        try {
            service.testBeforeAudioStartHook = {
                if (externalPreemptDone.compareAndSet(false, true)) {
                    // External writer admits B directly in Room before A starts audio
                    val externalWriter = AlarmSessionTransitionEngine(sessionRepository)
                    runBlocking {
                        externalWriter.admitSession(
                            AlarmSessionInactiveAdapter.createAdmitEvent(
                                alarm = alarmB,
                                settings = AppSettings(autoSilenceMinutes = 10),
                                effectiveNormalAutoSilenceMinutes = 10,
                                fireId = fireB,
                                occurrenceKey = AlarmOccurrenceId.fromAlarm(alarmB, tB).key,
                                canonicalBaseTriggerMs = tB,
                                scheduledTargetEpochMs = tB,
                                nowEpochMs = tB,
                                elapsedRealtimeMs = baseElapsedMs + 5_000L,
                                bootCount = baseBootCount
                            )
                        )
                    }
                }
            }
            val latchA = CompletableDeferred<Unit>()
            service.testStartAlarmCompletionLatch = latchA
            service.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarmA.id, tA, fireA, expectedGeneration = 1),
                0,
                1
            )
            awaitLatch(latchA)
            assertFalse("Audio must NOT start when external writer changed FG owner", service.testAudioStarted.get())
        } finally {
            controller.destroy()
        }

        // Verify performOwnerGuardedTeardown cancels hapticOnlyJob on valid owner dismiss
        clearAllCanonicalTables()
        val tC = tB + 10_000L
        val alarmC = saveTestAlarm(39_112L, nextTriggerTime = tC)
        val fireC = AlarmFireDismissContract.fireId(alarmC.id, tC)
        val (controller2, service2) = buildService(clockProvider = { Triple(tC, baseElapsedMs + 15_000L, baseBootCount) })
        try {
            val latchC = CompletableDeferred<Unit>()
            service2.testStartAlarmCompletionLatch = latchC
            service2.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarmC.id, tC, fireC, expectedGeneration = 1),
                0,
                1
            )
            awaitLatch(latchC)

            val sessionC = sessionRepository.getActiveSessionsForAlarm(alarmC.id).single()
            val envC = AlarmFireDismissContract.CanonicalEnvelope.fromSession(
                sessionC,
                activeBridge.currentOwnerLeaseOrNull()
            )
            val hapticField = AlarmService::class.java.getDeclaredField("hapticOnlyJob")
            hapticField.isAccessible = true
            val fakeHapticJob = Job()
            hapticField.set(service2, fakeHapticJob)

            val dismissLatch = CompletableDeferred<Unit>()
            service2.testOnDismissActionCompletionLatch = dismissLatch
            service2.onStartCommand(
                AlarmFireDismissContract.dismissServiceIntent(
                    context = context,
                    alarmId = alarmC.id,
                    scheduledAt = tC,
                    fireId = fireC,
                    canonicalEnvelope = envC
                ),
                0,
                2
            )
            awaitLatch(dismissLatch)
            assertTrue("Teardown must cancel hapticOnlyJob", fakeHapticJob.isCancelled)
            assertNull("Teardown must null hapticOnlyJob", hapticField.get(service2))
        } finally {
            controller2.destroy()
        }
    }

    @Test
    fun p1a1_uiReadOnlyDoesNotExpireSessionsOrMutateLease() = runBlocking {
        val tA = baseWallMs
        val tB = tA + 10_000L
        val tCheck = tB + 6 * 3_600_000L // past 5h absolute deadline
        val alarmA = saveTestAlarm(39_108L, nextTriggerTime = tA)
        val alarmB = saveTestAlarm(39_109L, nextTriggerTime = tB)
        val sessionA = admitFiringSession(alarmA, tA)
        val sessionB = admitFiringSession(alarmB, tB)

        assertNull("Precondition: no lease minted yet", activeBridge.currentOwnerLeaseOrNull())

        // Call MainActivity read-only projection at tB + 1_000L (B is FG FIRING)
        val ctrl = Robolectric.buildActivity(MainActivity::class.java)
        val act = ctrl.create().get()
        act.testCanonicalBridgeProvider = { activeBridge }
        act.testClockAndBootProvider = { Triple(tB + 1_000L, baseElapsedMs + 11_000L, baseBootCount) }
        ctrl.start().resume()
        val launched = withTimeout(5_000L) {
            while (true) {
                ShadowLooper.idleMainLooper()
                val next = shadowOf(app).nextStartedActivity
                if (next?.component?.className == AlarmFiringActivity::class.java.name) return@withTimeout next
                delay(15L)
            }
            @Suppress("UNREACHABLE_CODE")
            error("unreachable")
        }
        assertEquals(alarmB.id, launched.getLongExtra(AlarmScheduler.EXTRA_ALARM_ID, -1L))
        assertNull("MainActivity read-only projection must NOT mint or mutate currentOwnerLease", activeBridge.currentOwnerLeaseOrNull())
        ctrl.pause().stop().destroy()

        // Now advance tCheck past 5h absolute deadline and project read-only:
        // Read-only projection must NOT terminate sessions in Room!
        val readOnlyResult = activeBridge.projectForegroundOwnerReadOnly(
            nowWallClockMs = tCheck,
            elapsedRealtimeMs = baseElapsedMs + (tCheck - baseWallMs),
            bootCount = baseBootCount
        )
        assertTrue(readOnlyResult is LifoForegroundElectionResult.NoForegroundOwner)
        assertEquals(
            "UI read-only projection must NOT transition expired sessionA to COMPLETED",
            AlarmSessionState.FIRING.name,
            sessionRepository.getSessionById(sessionA.sessionId)!!.sessionState
        )
        assertEquals(
            "UI read-only projection must NOT transition expired sessionB to COMPLETED",
            AlarmSessionState.FIRING.name,
            sessionRepository.getSessionById(sessionB.sessionId)!!.sessionState
        )
        assertNull(activeBridge.currentOwnerLeaseOrNull())
    }

    @Test
    fun p1a1_dependencyFailureFailsClosedAcrossAllComponents() = runBlocking {
        val tA = baseWallMs
        val alarmA = saveTestAlarm(39_110L, nextTriggerTime = tA)
        val fireA = AlarmFireDismissContract.fireId(alarmA.id, tA)
        val failureOverride: () -> CanonicalBridgeResolution = {
            CanonicalBridgeResolution.DependencyFailure("TEST_DI_FAILURE")
        }

        // Plant legacy activeAlarm so any Legacy fallback would fire immediately
        AlarmService.activeAlarm.set(
            AlarmService.Companion.ActiveAlarmSnapshot(alarmA.id, tA, fireA, tA, "FIRING")
        )
        drainStartedIntents()

        // 1. DismissReceiver fails closed
        val dismissLatch = CompletableDeferred<Unit>()
        DismissReceiver().apply {
            testCanonicalBridgeResolutionOverride = failureOverride
            testActionCompletionLatch = dismissLatch
        }.onReceive(
            context,
            Intent(context, DismissReceiver::class.java).apply {
                putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarmA.id)
                putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, tA)
                putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, fireA)
            }
        )
        awaitLatch(dismissLatch)
        assertNull("DependencyFailure DismissReceiver must not fall back to Legacy", shadowOf(app).nextStartedService)

        // 2. SnoozeReceiver fails closed
        val snoozeLatch = CompletableDeferred<Unit>()
        SnoozeReceiver().apply {
            testCanonicalBridgeResolutionOverride = failureOverride
            testActionCompletionLatch = snoozeLatch
        }.onReceive(
            context,
            Intent(context, SnoozeReceiver::class.java).apply {
                putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarmA.id)
                putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, tA)
                putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, fireA)
            }
        )
        awaitLatch(snoozeLatch)
        assertNull("DependencyFailure SnoozeReceiver must not fall back to Legacy", shadowOf(app).nextStartedService)

        // 3. AlarmClockIntentHandler fails closed
        val guard = mockk<AlarmClockIntentDeliveryGuard>(relaxed = true).apply {
            every { claim(any(), any()) } returns true
        }
        val handler = AlarmClockIntentHandler(
            context = context,
            repository = alarmRepository,
            scheduler = buildRealScheduler(),
            calculator = mockk(relaxed = true),
            timerStore = mockk<TimerStore>(relaxed = true),
            deliveryGuard = guard
        ).apply {
            testCanonicalBridgeResolutionOverride = failureOverride
        }
        handler.handle(Intent(AlarmClock.ACTION_SNOOZE_ALARM))
        assertNull("DependencyFailure handler SNOOZE must not start service", shadowOf(app).nextStartedService)
        handler.handle(Intent(AlarmClock.ACTION_DISMISS_ALARM))
        assertNull("DependencyFailure handler DISMISS must not start service", shadowOf(app).nextStartedService)

        // 4. MainActivity fails closed (never launches AlarmFiringActivity)
        val mainCtrl = Robolectric.buildActivity(MainActivity::class.java)
        val mainAct = mainCtrl.create().get()
        mainAct.testCanonicalBridgeResolutionOverride = failureOverride
        mainCtrl.start().resume()
        ShadowLooper.idleMainLooper()
        assertNotEquals(
            AlarmFiringActivity::class.java.name,
            shadowOf(app).nextStartedActivity?.component?.className
        )
        mainCtrl.pause().stop().destroy()

        // 5. AlarmFiringViewModel fails closed (emits finish)
        val vm = AlarmFiringViewModel(
            appContext = context,
            savedStateHandle = SavedStateHandle(
                mapOf(
                    AlarmScheduler.EXTRA_ALARM_ID to alarmA.id,
                    AlarmScheduler.EXTRA_SCHEDULED_AT to tA,
                    AlarmScheduler.EXTRA_ALARM_FIRE_ID to fireA,
                    AlarmService.EXTRA_ALARM_STATE to "FIRING"
                )
            ),
            repository = alarmRepository,
            eventRepository = mockk(relaxed = true),
            preferencesManager = buildPreferencesMock(),
            weatherRepository = mockk(relaxed = true),
            digitalInkChallengeRecognizer = mockk<DigitalInkChallengeRecognizer>(relaxed = true)
        ).apply {
            testCanonicalBridgeResolutionOverride = failureOverride
        }
        vm.reloadForTesting()
        withTimeout(5_000L) {
            while (vm.finishEvents.replayCache.isEmpty()) {
                ShadowLooper.idleMainLooper()
                delay(10L)
            }
        }
        assertEquals(Unit, vm.finishEvents.first())

        // 6. AlarmFiringActivity fails closed
        val actIntent = Intent(context, AlarmFiringActivity::class.java).apply {
            putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarmA.id)
            putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, tA)
            putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, fireA)
            putExtra(AlarmService.EXTRA_ALARM_STATE, "FIRING")
        }
        val firingCtrl = Robolectric.buildActivity(AlarmFiringActivity::class.java, actIntent)
        firingCtrl.get().testCanonicalBridgeResolutionOverride = failureOverride
        val firingAct = firingCtrl.create().get()
        ShadowLooper.idleMainLooper()
        assertTrue("DependencyFailure AlarmFiringActivity must finish", firingAct.isFinishing)
        firingCtrl.destroy()

        // 7. AlarmService fails closed on START, SNOOZE, DISMISS, CHALLENGE_DUCKING
        val (svcCtrl, service) = buildService()
        try {
            service.testCanonicalBridgeResolutionOverride = failureOverride
            val lStart = CompletableDeferred<Unit>()
            service.testStartAlarmCompletionLatch = lStart
            service.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarmA.id, tA, fireA, expectedGeneration = 1),
                0,
                1
            )
            awaitLatch(lStart)
            assertFalse("DependencyFailure AlarmService START must not start audio", service.testAudioStarted.get())
            assertEquals(0, countTableRows("alarm_sessions"))

            val lDuck = CompletableDeferred<Unit>()
            service.testOnDuckingActionCompletionLatch = lDuck
            service.onStartCommand(
                Intent(context, AlarmService::class.java).apply {
                    action = AlarmService.ACTION_SET_CHALLENGE_DUCKING
                    putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarmA.id)
                    putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, tA)
                    putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, fireA)
                    putExtra(AlarmService.EXTRA_CHALLENGE_DUCKING_ACTIVE, true)
                },
                0,
                2
            )
            awaitLatch(lDuck)
            assertFalse(getBooleanField(service, "challengeAudioDuckingActive"))
        } finally {
            svcCtrl.destroy()
        }

        // The service latch acknowledges dispatch. The repository commits on its own IO scope.
        val incidents = withTimeout(5_000L) {
            db.alarmIncidentEventDao().observeRecent(30).first { rows ->
                val current = rows.filter { it.alarmId == alarmA.id && it.scheduledAt == tA && it.fireId == fireA }
                current.any { it.reasonCode == "DISMISS_REJECTED_BRIDGE_DEPENDENCY_FAILURE" } &&
                    current.any { it.reasonCode == "SNOOZE_REJECTED_BRIDGE_DEPENDENCY_FAILURE" } &&
                    current.any { it.source == "AlarmService" && it.reasonCode.startsWith("BRIDGE_DEPENDENCY_FAILURE_") }
            }
        }
        assertTrue(incidents.any { it.reasonCode == "DISMISS_REJECTED_BRIDGE_DEPENDENCY_FAILURE" })
        assertTrue(incidents.any { it.reasonCode == "SNOOZE_REJECTED_BRIDGE_DEPENDENCY_FAILURE" })
        assertTrue(incidents.any { it.reasonCode.startsWith("BRIDGE_DEPENDENCY_FAILURE_") })
    }

    @Test
    fun p1a1_blockedQuarantineFailsClosedOnHandlerAndReceivers() = runBlocking {
        val tA = baseWallMs
        val alarmA = saveTestAlarm(39_111L, nextTriggerTime = tA)
        val sessionA = admitFiringSession(alarmA, tA)
        val electedA = activeBridge.electForegroundOwner(
            nowWallClockMs = tA + 500L,
            elapsedRealtimeMs = baseElapsedMs + 500L,
            bootCount = baseBootCount
        ) as LifoForegroundElectionResult.ForegroundOwner
        val envA = AlarmFireDismissContract.CanonicalEnvelope.fromSession(electedA.session, electedA.ownerLease)

        // Legacy activeAlarm falsely claims FIRING while bootCount = 0 forces BlockedByUnknownOrQuarantine
        AlarmService.activeAlarm.set(
            AlarmService.Companion.ActiveAlarmSnapshot(alarmA.id, tA, sessionA.fireId, tA, "FIRING")
        )
        drainStartedIntents()

        val guard = mockk<AlarmClockIntentDeliveryGuard>(relaxed = true).apply {
            every { claim(any(), any()) } returns true
        }
        val handler = AlarmClockIntentHandler(
            context = context,
            repository = alarmRepository,
            scheduler = buildRealScheduler(),
            calculator = mockk(relaxed = true),
            timerStore = mockk<TimerStore>(relaxed = true),
            deliveryGuard = guard
        ).apply {
            testCanonicalBridgeProvider = { activeBridge }
            testClockAndBootProvider = { Triple(tA + 1_000L, baseElapsedMs + 1_000L, 0L) }
        }
        handler.handle(Intent(AlarmClock.ACTION_SNOOZE_ALARM))
        assertNull("BlockedByUnknownOrQuarantine handler SNOOZE must fail closed", shadowOf(app).nextStartedService)
        handler.handle(Intent(AlarmClock.ACTION_DISMISS_ALARM))
        assertNull("BlockedByUnknownOrQuarantine handler DISMISS must fail closed", shadowOf(app).nextStartedService)

        val dismissLatch = CompletableDeferred<Unit>()
        DismissReceiver().apply {
            testCanonicalBridgeProvider = { activeBridge }
            testClockAndBootProvider = { Triple(tA + 1_000L, baseElapsedMs + 1_000L, 0L) }
            testActionCompletionLatch = dismissLatch
        }.onReceive(
            context,
            Intent(context, DismissReceiver::class.java).apply {
                putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarmA.id)
                putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, tA)
                putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, sessionA.fireId)
                envA.writeTo(this)
            }
        )
        awaitLatch(dismissLatch)
        assertNull("BlockedByUnknownOrQuarantine DismissReceiver must fail closed", shadowOf(app).nextStartedService)

        val snoozeLatch = CompletableDeferred<Unit>()
        SnoozeReceiver().apply {
            testCanonicalBridgeProvider = { activeBridge }
            testClockAndBootProvider = { Triple(tA + 1_000L, baseElapsedMs + 1_000L, 0L) }
            testActionCompletionLatch = snoozeLatch
        }.onReceive(
            context,
            Intent(context, SnoozeReceiver::class.java).apply {
                putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarmA.id)
                putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, tA)
                putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, sessionA.fireId)
                envA.writeTo(this)
            }
        )
        awaitLatch(snoozeLatch)
        assertNull("BlockedByUnknownOrQuarantine SnoozeReceiver must fail closed", shadowOf(app).nextStartedService)

        val incidents = db.alarmIncidentEventDao().getRecent(20)
        assertTrue(incidents.any { it.reasonCode == "DISMISS_REJECTED_BLOCKED_OR_QUARANTINE" })
        assertTrue(incidents.any { it.reasonCode == "SNOOZE_REJECTED_BLOCKED_OR_QUARANTINE" })
    }

    // =========================================================================
    // KNO-39 P1-A2 — EXACT AUTHORITY CLOSURE
    // =========================================================================

    @Test
    fun p1a2_1_canonicalEnvelopeRequiresOperationalLeaseSeparatesReadOnlyAndBlocksReissue() = runBlocking {
        val tA = baseWallMs
        val alarmA = saveTestAlarm(39_201L, nextTriggerTime = tA, maxSnoozeCount = 0)
        val sessionA = admitFiringSession(alarmA, tA)

        // 1. Envelope without operational lease metadata (read-only projection envelope)
        val readOnlyEnv = AlarmFireDismissContract.CanonicalEnvelope.fromSession(sessionA)
        assertTrue(readOnlyEnv.isValid)
        assertFalse(readOnlyEnv.hasAnyLeaseMetadata)
        assertFalse(readOnlyEnv.hasOperationalLease)

        // Partial lease metadata (epoch/watermark without leaseToken) is neither operational nor pure read-only
        val partialLeaseEnv = readOnlyEnv.copy(ownerLeaseEpoch = 1L, leaseWatermark = sessionA.creationSequence)
        assertFalse(partialLeaseEnv.hasOperationalLease)
        assertTrue(partialLeaseEnv.hasAnyLeaseMetadata)
        assertFalse(
            partialLeaseEnv.matchesReadOnlyProjection(
                session = sessionA,
                lease = null,
                observedWatermark = activeBridge.observedSequenceWatermark()
            )
        )

        // Read-only projection succeeds ONLY for pure projection envelope without lease metadata
        assertTrue(
            readOnlyEnv.matchesReadOnlyProjection(
                session = sessionA,
                lease = null,
                observedWatermark = activeBridge.observedSequenceWatermark()
            )
        )

        // Receivers reject unleased & mismatched leaseToken envelopes
        val snoozeLatch = CompletableDeferred<Unit>()
        SnoozeReceiver().apply {
            testCanonicalBridgeProvider = { activeBridge }
            testClockAndBootProvider = { Triple(tA + 1_000L, baseElapsedMs + 1_000L, baseBootCount) }
            testActionCompletionLatch = snoozeLatch
        }.onReceive(
            context,
            Intent(context, SnoozeReceiver::class.java).apply {
                putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarmA.id)
                putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, tA)
                putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, sessionA.fireId)
                readOnlyEnv.writeTo(this)
            }
        )
        awaitLatch(snoozeLatch)
        assertNull("SnoozeReceiver must reject unleased envelope", shadowOf(app).nextStartedService)

        // AlarmFiringViewModel projects read-only UI when launched from MainActivity without lease,
        // while AlarmFiringActivity MUST refuse operational snooze/dismiss/ducking without an operational lease.
        val vmReadOnly = AlarmFiringViewModel(
            appContext = context,
            savedStateHandle = SavedStateHandle(
                mapOf(
                    AlarmScheduler.EXTRA_ALARM_ID to alarmA.id,
                    AlarmScheduler.EXTRA_SCHEDULED_AT to tA,
                    AlarmScheduler.EXTRA_ALARM_FIRE_ID to sessionA.fireId,
                    AlarmService.EXTRA_ALARM_STATE to "FIRING",
                    AlarmFireDismissContract.EXTRA_CANONICAL_SESSION_ID to readOnlyEnv.sessionId,
                    AlarmFireDismissContract.EXTRA_CANONICAL_VERSION to readOnlyEnv.sessionVersion,
                    AlarmFireDismissContract.EXTRA_CANONICAL_GENERATION to readOnlyEnv.generation,
                    AlarmFireDismissContract.EXTRA_CANONICAL_REVISION to readOnlyEnv.revision,
                    AlarmFireDismissContract.EXTRA_CANONICAL_OCCURRENCE_KEY to readOnlyEnv.occurrenceKey
                )
            ),
            repository = alarmRepository,
            eventRepository = mockk(relaxed = true),
            preferencesManager = buildPreferencesMock(),
            weatherRepository = mockk(relaxed = true),
            digitalInkChallengeRecognizer = mockk<DigitalInkChallengeRecognizer>(relaxed = true)
        ).apply {
            testCanonicalBridgeProvider = { activeBridge }
            testClockAndBootProvider = { Triple(tA + 1_000L, baseElapsedMs + 1_000L, baseBootCount) }
        }
        vmReadOnly.reloadForTesting()
        withTimeout(5_000L) {
            while (!vmReadOnly.uiState.value.alarmLoaded) {
                ShadowLooper.idleMainLooper()
                delay(10L)
            }
        }
        assertEquals(alarmA.id, vmReadOnly.uiState.value.alarm?.id)
        assertTrue(vmReadOnly.finishEvents.replayCache.isEmpty())
        assertNull("Read-only ViewModel projection must NOT mint lease", activeBridge.currentOwnerLeaseOrNull())

        val firingIntent = Intent(context, AlarmFiringActivity::class.java).apply {
            putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarmA.id)
            putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, tA)
            putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, sessionA.fireId)
            putExtra(AlarmService.EXTRA_ALARM_STATE, "FIRING")
            readOnlyEnv.writeTo(this)
        }
        val actCtrl = Robolectric.buildActivity(AlarmFiringActivity::class.java, firingIntent)
        val act = actCtrl.get()
        act.testCanonicalBridgeProvider = { activeBridge }
        actCtrl.create().get()
        drainStartedIntents()

        val duckMethod = AlarmFiringActivity::class.java.getDeclaredMethod(
            "updateChallengeAudioDucking",
            Class.forName("com.sysadmindoc.alarmclock.ui.alarmfiring.ChallengeAudioDuckingCommand")
        ).apply { isAccessible = true }
        val duckCmd = Class.forName("com.sysadmindoc.alarmclock.ui.alarmfiring.ChallengeAudioDuckingCommand")
            .getConstructor(Boolean::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            .newInstance(true, 35)
        duckMethod.invoke(act, duckCmd)
        assertNull("Read-only projection must NOT dispatch ducking", shadowOf(app).nextStartedService)

        val dismissMethod = AlarmFiringActivity::class.java.getDeclaredMethod("dismiss").apply { isAccessible = true }
        dismissMethod.invoke(act)
        ShadowLooper.idleMainLooper()
        assertNull("Read-only projection must NOT dispatch dismiss", shadowOf(app).nextStartedService)
        assertTrue("Activity finishes on invalid operational envelope", act.isFinishing)
        assertNull("Read-only projection + rejected action must NOT mint lease", activeBridge.currentOwnerLeaseOrNull())
        actCtrl.destroy()

        // 2. Mismatched leaseToken & unleased/stale operation on fresh AlarmService (currentOwnerLease == null)
        //    must NEVER reissue a fresh lease (including capOutcome == AUTO_DISMISS path!).
        val validElected = activeBridge.electForegroundOwner(
            nowWallClockMs = tA + 2_000L,
            elapsedRealtimeMs = baseElapsedMs + 2_000L,
            bootCount = baseBootCount
        ) as LifoForegroundElectionResult.ForegroundOwner
        val validLease = validElected.ownerLease
        val mismatchedTokenEnv = AlarmFireDismissContract.CanonicalEnvelope.fromSession(sessionA, validLease)
            .copy(leaseToken = "wrong-process-token")
        assertFalse(
            mismatchedTokenEnv.matchesOwnerAuthorization(validLease, activeBridge.observedSequenceWatermark())
        )

        // Simulate process restart: new bridge instance with NO currentOwnerLease minted yet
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
        assertNull(restartedBridge.currentOwnerLeaseOrNull())
        val oldOperationalEnv = AlarmFireDismissContract.CanonicalEnvelope.fromSession(sessionA, validLease)

        val (svcCtrl, service) = buildService(
            bridgeProvider = { restartedBridge },
            clockProvider = { Triple(tA + 3_000L, baseElapsedMs + 3_000L, baseBootCount) }
        )
        try {
            // Snooze (which would enter AUTO_DISMISS because maxSnoozeCount = 0) with old lease must NOT reissue lease
            val lSnooze = CompletableDeferred<Unit>()
            service.testOnSnoozeActionCompletionLatch = lSnooze
            service.onStartCommand(
                AlarmFireDismissContract.snoozeServiceIntent(
                    context = context,
                    alarmId = alarmA.id,
                    scheduledAt = tA,
                    fireId = sessionA.fireId,
                    canonicalEnvelope = oldOperationalEnv
                ),
                0,
                1
            )
            awaitLatch(lSnooze)
            assertNull("Rejected snooze/auto-dismiss must NOT reissue owner lease", restartedBridge.currentOwnerLeaseOrNull())
            assertEquals(AlarmSessionState.FIRING.name, sessionRepository.getSessionById(sessionA.sessionId)!!.sessionState)

            // Dismiss with old lease must NOT reissue owner lease
            val lDismiss = CompletableDeferred<Unit>()
            service.testOnDismissActionCompletionLatch = lDismiss
            service.onStartCommand(
                AlarmFireDismissContract.dismissServiceIntent(
                    context = context,
                    alarmId = alarmA.id,
                    scheduledAt = tA,
                    fireId = sessionA.fireId,
                    canonicalEnvelope = oldOperationalEnv
                ),
                0,
                2
            )
            awaitLatch(lDismiss)
            assertNull("Rejected dismiss must NOT reissue owner lease", restartedBridge.currentOwnerLeaseOrNull())
            assertEquals(AlarmSessionState.FIRING.name, sessionRepository.getSessionById(sessionA.sessionId)!!.sessionState)

            // Ducking with mismatched leaseToken on active service rejected
            val lDuck = CompletableDeferred<Unit>()
            service.testOnDuckingActionCompletionLatch = lDuck
            service.onStartCommand(
                Intent(context, AlarmService::class.java).apply {
                    action = AlarmService.ACTION_SET_CHALLENGE_DUCKING
                    putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarmA.id)
                    putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, tA)
                    putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, sessionA.fireId)
                    putExtra(AlarmService.EXTRA_CHALLENGE_DUCKING_ACTIVE, true)
                    mismatchedTokenEnv.writeTo(this)
                },
                0,
                3
            )
            awaitLatch(lDuck)
            assertFalse(getBooleanField(service, "challengeAudioDuckingActive"))
        } finally {
            svcCtrl.destroy()
        }
    }

    @Test
    fun p1a2_2_atomicWatermarkBarrierTestRejectsAbaInsideRoomTransaction() = runBlocking {
        val tA = baseWallMs
        val tB = tA + 5_000L
        val alarmA = saveTestAlarm(39_202L, nextTriggerTime = tA)
        val alarmB = saveTestAlarm(39_203L, nextTriggerTime = tB)
        val fireB = AlarmFireDismissContract.fireId(alarmB.id, tB)

        val engine = AlarmSessionTransitionEngine(sessionRepository)
        val bridge = AlarmSessionRuntimeBridge(
            authority = activeAuthority,
            repository = sessionRepository,
            transitionEngine = engine,
            inactiveAdapter = AlarmSessionInactiveAdapter,
            issuedOccurrenceDao = issuedOccurrenceDao,
            durableOperationIntentDao = durableIntentDao,
            alarmDao = db.alarmDao(),
            scheduleAuthorityDao = db.scheduleAuthorityDao()
        )
        val sessionA = admitFiringSession(alarmA, tA)
        val electionA = bridge.electForegroundOwner(
            nowWallClockMs = tA + 1_000L,
            elapsedRealtimeMs = baseElapsedMs + 1_000L,
            bootCount = baseBootCount
        ) as LifoForegroundElectionResult.ForegroundOwner
        val leaseA = electionA.ownerLease

        // Barrier right after pre-CAS owner check, immediately before Room @Transaction CAS!
        // A second independent writer admits AND completes B, restoring A as top non-completed FG (A -> B -> A).
        engine.testBeforeCasCommitHook = {
            engine.testBeforeCasCommitHook = null
            val secondWriter = AlarmSessionTransitionEngine(sessionRepository)
            val admitB = secondWriter.admitSession(
                AlarmSessionInactiveAdapter.createAdmitEvent(
                    alarm = alarmB,
                    settings = AppSettings(autoSilenceMinutes = 10),
                    effectiveNormalAutoSilenceMinutes = 10,
                    fireId = fireB,
                    occurrenceKey = AlarmOccurrenceId.fromAlarm(alarmB, tB).key,
                    canonicalBaseTriggerMs = tB,
                    scheduledTargetEpochMs = tB,
                    nowEpochMs = tB,
                    elapsedRealtimeMs = baseElapsedMs + 5_000L,
                    bootCount = baseBootCount
                )
            )
            val sessionB = (admitB as SessionTransitionOutcome.Success).session
            val stopB = secondWriter.transitionSession(
                sessionId = sessionB.sessionId,
                event = AlarmSessionEvent.Stop(tB + 1_000L),
                expectedVersion = sessionB.sessionVersion,
                expectedState = sessionB.sessionState,
                expectedAdmissionKey = sessionB.admissionKey,
                expectedGeneration = sessionB.generation,
                expectedRevision = sessionB.revision,
                currentWallClockMs = tB + 1_000L,
                currentElapsedRealtimeMs = baseElapsedMs + 6_000L,
                currentBootCount = baseBootCount,
                requireForegroundOwner = true
            )
            assertTrue(stopB is SessionTransitionOutcome.Success)
        }

        val stopOutcome = bridge.onStop(
            BridgeTerminalRequest(
                sessionId = sessionA.sessionId,
                expectedVersion = sessionA.sessionVersion,
                expectedState = sessionA.sessionState,
                expectedAdmissionKey = sessionA.admissionKey,
                expectedGeneration = sessionA.generation,
                expectedRevision = sessionA.revision,
                nowWallClockMs = tB + 2_000L,
                elapsedRealtimeMs = baseElapsedMs + 7_000L,
                bootCount = baseBootCount,
                expectedOwnerLease = leaseA
            )
        )
        assertTrue(stopOutcome is SessionBridgeOutcome.CanonicalResult)
        val transitionOutcome = (stopOutcome as SessionBridgeOutcome.CanonicalResult).outcome
        assertTrue(
            "Room @Transaction CAS must reject A->B->A watermark drift, got $transitionOutcome",
            transitionOutcome is SessionTransitionOutcome.StaleEventRejected &&
                transitionOutcome.reason == "WATERMARK_MISMATCH_OR_STALE_LEASE"
        )
        assertEquals(
            "A must remain FIRING when watermark drift rejected in Room TX",
            AlarmSessionState.FIRING.name,
            sessionRepository.getSessionById(sessionA.sessionId)!!.sessionState
        )
        assertNull(bridge.currentOwnerLeaseOrNull())
    }

    @Test
    fun p1a2_3_pendingIntentIdentityIncludesLeaseTokenAcrossProcessRestart() = runBlocking {
        val tA = baseWallMs
        val alarmA = saveTestAlarm(39_204L, nextTriggerTime = tA)
        val sessionA = admitFiringSession(alarmA, tA)

        // Process 1 bridge mints lease1 with ownerEpoch = 1L, watermark = W, leaseToken = token1
        val bridge1 = AlarmSessionRuntimeBridge(
            authority = activeAuthority,
            repository = sessionRepository,
            transitionEngine = AlarmSessionTransitionEngine(sessionRepository),
            inactiveAdapter = AlarmSessionInactiveAdapter,
            issuedOccurrenceDao = issuedOccurrenceDao,
            durableOperationIntentDao = durableIntentDao,
            alarmDao = db.alarmDao(),
            scheduleAuthorityDao = db.scheduleAuthorityDao()
        )
        val lease1 = (bridge1.electForegroundOwner(
            nowWallClockMs = tA + 1_000L,
            elapsedRealtimeMs = baseElapsedMs + 1_000L,
            bootCount = baseBootCount
        ) as LifoForegroundElectionResult.ForegroundOwner).ownerLease

        // Simulated process restart: bridge2 starts fresh with ownerEpoch = 1L, SAME watermark = W, DIFFERENT bridgeInstanceToken!
        val bridge2 = AlarmSessionRuntimeBridge(
            authority = activeAuthority,
            repository = sessionRepository,
            transitionEngine = AlarmSessionTransitionEngine(sessionRepository),
            inactiveAdapter = AlarmSessionInactiveAdapter,
            issuedOccurrenceDao = issuedOccurrenceDao,
            durableOperationIntentDao = durableIntentDao,
            alarmDao = db.alarmDao(),
            scheduleAuthorityDao = db.scheduleAuthorityDao()
        )
        val lease2 = (bridge2.electForegroundOwner(
            nowWallClockMs = tA + 2_000L,
            elapsedRealtimeMs = baseElapsedMs + 2_000L,
            bootCount = baseBootCount
        ) as LifoForegroundElectionResult.ForegroundOwner).ownerLease

        assertEquals(lease1.ownerEpoch, lease2.ownerEpoch)
        assertEquals(lease1.observedSequenceWatermark, lease2.observedSequenceWatermark)
        assertNotEquals(lease1.bridgeInstanceToken, lease2.bridgeInstanceToken)

        val env1 = AlarmFireDismissContract.CanonicalEnvelope.fromSession(sessionA, lease1)
        val env2 = AlarmFireDismissContract.CanonicalEnvelope.fromSession(sessionA, lease2)

        val fsiPi1 = AlarmFireDismissContract.firingFullScreenPendingIntent(
            context, alarmA.id, tA, sessionA.fireId, tA, "fsi", env1
        )
        val fsiPi2 = AlarmFireDismissContract.firingFullScreenPendingIntent(
            context, alarmA.id, tA, sessionA.fireId, tA, "fsi", env2
        )
        val snoozePi1 = AlarmFireDismissContract.snoozeActionPendingIntent(
            context, alarmA.id, tA, sessionA.fireId, tA, env1
        )
        val snoozePi2 = AlarmFireDismissContract.snoozeActionPendingIntent(
            context, alarmA.id, tA, sessionA.fireId, tA, env2
        )
        val dismissPi1 = AlarmFireDismissContract.dismissActionPendingIntent(
            context, alarmA.id, tA, sessionA.fireId, tA, env1
        )
        val dismissPi2 = AlarmFireDismissContract.dismissActionPendingIntent(
            context, alarmA.id, tA, sessionA.fireId, tA, env2
        )

        assertNotEquals(fsiPi1, fsiPi2)
        assertNotEquals(snoozePi1, snoozePi2)
        assertNotEquals(dismissPi1, dismissPi2)
        assertEquals(env1, AlarmFireDismissContract.CanonicalEnvelope.fromIntent(shadowOf(dismissPi1).savedIntent))
        assertEquals(env2, AlarmFireDismissContract.CanonicalEnvelope.fromIntent(shadowOf(dismissPi2).savedIntent))

        // DismissReceiver running in process 2 rejects old process 1 PI and accepts process 2 PI
        val staleLatch = CompletableDeferred<Unit>()
        DismissReceiver().apply {
            testCanonicalBridgeProvider = { bridge2 }
            testClockAndBootProvider = { Triple(tA + 3_000L, baseElapsedMs + 3_000L, baseBootCount) }
            testActionCompletionLatch = staleLatch
        }.onReceive(context, shadowOf(dismissPi1).savedIntent)
        awaitLatch(staleLatch)
        assertNull("Old process PI must not be accepted after process restart", shadowOf(app).nextStartedService)

        val freshLatch = CompletableDeferred<Unit>()
        DismissReceiver().apply {
            testCanonicalBridgeProvider = { bridge2 }
            testClockAndBootProvider = { Triple(tA + 4_000L, baseElapsedMs + 4_000L, baseBootCount) }
            testActionCompletionLatch = freshLatch
        }.onReceive(context, shadowOf(dismissPi2).savedIntent)
        awaitLatch(freshLatch)
        val forwarded = shadowOf(app).nextStartedService
        assertNotNull("Current process PI must be accepted", forwarded)
        assertEquals(env2, AlarmFireDismissContract.CanonicalEnvelope.fromIntent(forwarded))
    }

    @Test
    fun p1a2_4_outputFenceRejectsNullLeaseGuardsHapticFlashlightAndOldTeardown() = runBlocking {
        val tA = baseWallMs
        val tB = tA + 10_000L
        val alarmA = saveTestAlarm(39_205L, nextTriggerTime = tA).copy(
            overrideSystemVolume = true,
            volume = 0,
            vibrationEnabled = true,
            flashlightStrobe = true
        )
        val alarmB = saveTestAlarm(39_206L, nextTriggerTime = tB)
        alarmRepository.save(alarmA)
        val fireA = AlarmFireDismissContract.fireId(alarmA.id, tA)
        val fireB = AlarmFireDismissContract.fireId(alarmB.id, tB)

        val (controller, service) = buildService(clockProvider = { Triple(tA, baseElapsedMs, baseBootCount) })
        try {
            val startALatch = CompletableDeferred<Unit>()
            service.testStartAlarmCompletionLatch = startALatch
            service.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarmA.id, tA, fireA, expectedGeneration = 1),
                0,
                1
            )
            awaitLatch(startALatch)

            val genA = AlarmGeneration(alarmA.id, tA, fireA)
            val leaseA = service.currentCanonicalOwnerLeaseForTesting()!!
            val sessionA = sessionRepository.getSessionById(leaseA.sessionId)!!

            // 1. Bridge Active + null expectedOwnerLease MUST be rejected by isActiveCanonicalOwner
            val isOwnerMethod = AlarmService::class.java.getDeclaredMethod(
                "isActiveCanonicalOwner",
                AlarmGeneration::class.java,
                AlarmSessionRuntimeBridge::class.java,
                ForegroundOwnerLease::class.java,
                kotlin.coroutines.Continuation::class.java
            ).apply { isAccessible = true }
            val nullLeaseResult = kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Boolean> { cont ->
                @Suppress("UNCHECKED_CAST")
                isOwnerMethod.invoke(service, genA, activeBridge, null, cont)
            }
            assertFalse("Bridge Active + null expectedOwnerLease must be rejected", nullLeaseResult)

            // 2. Haptic-only composition loop checks owner on iterations & stops after external owner change
            val vibrateInvoked = CompletableDeferred<Unit>()
            val mockVibrator = mockk<android.os.Vibrator>(relaxed = true).apply {
                every { areAllPrimitivesSupported(any(), any()) } returns true
                every {
                    vibrate(any<android.os.VibrationEffect>(), any<android.media.AudioAttributes>())
                } answers {
                    vibrateInvoked.complete(Unit)
                }
            }
            setFieldIfPresent(service, "vibrator", mockVibrator)
            val epochField = AlarmService::class.java.getDeclaredField("deliveryEpoch").apply { isAccessible = true }
            val currentEpoch = (epochField.get(service) as java.util.concurrent.atomic.AtomicLong).get()
            val hapticLoopMethod = AlarmService::class.java.getDeclaredMethod(
                "startHapticOnlyCompositionLoop",
                AlarmGeneration::class.java,
                Long::class.javaPrimitiveType,
                AlarmSessionRuntimeBridge::class.java,
                ForegroundOwnerLease::class.java
            ).apply { isAccessible = true }
            val startedHaptic = hapticLoopMethod.invoke(
                service,
                genA,
                currentEpoch,
                activeBridge,
                leaseA
            ) as Boolean
            assertTrue(startedHaptic)
            withTimeout(5_000L) { vibrateInvoked.await() }
            ShadowLooper.idleMainLooper()
            verify(atLeast = 1) { mockVibrator.vibrate(any<android.os.VibrationEffect>(), any<android.media.AudioAttributes>()) }
            val hapticJobField = AlarmService::class.java.getDeclaredField("hapticOnlyJob").apply { isAccessible = true }
            val hapticJob = hapticJobField.get(service) as Job

            // Set up CameraManager shadow + startFlashlightStrobe loop while A is still owner
            val cm = context.getSystemService(Context.CAMERA_SERVICE) as android.hardware.camera2.CameraManager
            shadowOf(cm).addCamera(
                "0",
                org.robolectric.shadows.ShadowCameraCharacteristics.newCameraCharacteristics()
            )
            val strobeMethod = AlarmService::class.java.getDeclaredMethod(
                "startFlashlightStrobe",
                Class.forName("com.sysadmindoc.alarmclock.service.AlarmFlashlightStrobePlan"),
                AlarmGeneration::class.java,
                Long::class.javaPrimitiveType,
                AlarmSessionRuntimeBridge::class.java,
                ForegroundOwnerLease::class.java
            ).apply { isAccessible = true }
            val strobePlan = Class.forName("com.sysadmindoc.alarmclock.service.AlarmFlashlightStrobePlan")
                .getConstructor(Long::class.javaPrimitiveType, Long::class.javaPrimitiveType)
                .newInstance(100L, 100L)
            strobeMethod.invoke(service, strobePlan, genA, currentEpoch, activeBridge, leaseA)
            ShadowLooper.idleMainLooper()
            val flashJobField = AlarmService::class.java.getDeclaredField("flashlightJob").apply { isAccessible = true }
            val flashJob = flashJobField.get(service) as Job

            // Now preempt with B via AlarmService (B becomes active canonical owner)
            setFieldIfPresent(service, "testClockAndBootProvider", { Triple(tB, baseElapsedMs + 10_000L, baseBootCount) })
            val startBLatch = CompletableDeferred<Unit>()
            service.testStartAlarmCompletionLatch = startBLatch
            service.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarmB.id, tB, fireB, expectedGeneration = 1),
                0,
                2
            )
            awaitLatch(startBLatch)

            val leaseB = service.currentCanonicalOwnerLeaseForTesting()!!
            assertNotEquals(leaseA.sessionId, leaseB.sessionId)
            // Ensure A's haptic loop and flashlight loop stopped cleanly
            assertTrue("A's haptic job must be cancelled/completed after B takeover", hapticJob.isCancelled || hapticJob.isCompleted)
            assertTrue("A's flashlight job must be cancelled/completed after B takeover", flashJob.isCancelled || flashJob.isCompleted)

            // 3. Old owner teardown stopAlarmPlayback(genA) MUST NOT break new active owner B!
            val epochAfterB = (epochField.get(service) as java.util.concurrent.atomic.AtomicLong).get()
            val stopPlaybackMethod = AlarmService::class.java.getDeclaredMethod(
                "stopAlarmPlayback",
                AlarmGeneration::class.java
            ).apply { isAccessible = true }
            stopPlaybackMethod.invoke(service, genA)

            assertEquals(
                "Old owner teardown must NOT advance deliveryEpoch of active owner B",
                epochAfterB,
                (epochField.get(service) as java.util.concurrent.atomic.AtomicLong).get()
            )
            assertEquals(
                "Old owner teardown must NOT clear active owner B's lease",
                leaseB,
                service.currentCanonicalOwnerLeaseForTesting()
            )
            assertTrue(
                "Old owner teardown must NOT stop B's audio",
                service.testAudioStarted.get()
            )
            assertEquals(AlarmSessionState.FIRING.name, sessionRepository.getSessionById(sessionA.sessionId)!!.sessionState)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun canonicalHistory_normalSnoozeAndMultiSnoozeAnchor() = runBlocking {
        // 1. Normal dismissal (START -> DISMISS) anchors DISMISSED at canonicalBaseTriggerMs
        var nowWall = baseWallMs
        var nowElapsed = baseElapsedMs
        val alarmNormal = saveTestAlarm(39_301L, nextTriggerTime = nowWall)
        val fireNormal = AlarmFireDismissContract.fireId(alarmNormal.id, nowWall)
        val (ctrlNormal, svcNormal) = buildService(clockProvider = { Triple(nowWall, nowElapsed, baseBootCount) })
        try {
            val lStart = CompletableDeferred<Unit>()
            svcNormal.testStartAlarmCompletionLatch = lStart
            svcNormal.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarmNormal.id, nowWall, fireNormal, expectedGeneration = 1),
                0,
                1
            )
            awaitLatch(lStart)

            val sessionNormal = sessionRepository.getActiveSessionsForAlarm(alarmNormal.id).single()
            val envNormal = AlarmFireDismissContract.CanonicalEnvelope.fromSession(
                sessionNormal,
                activeBridge.currentOwnerLeaseOrNull()
            )
            nowWall += 1_000L
            nowElapsed += 1_000L
            val lDismiss = CompletableDeferred<Unit>()
            svcNormal.testOnDismissActionCompletionLatch = lDismiss
            svcNormal.onStartCommand(
                AlarmFireDismissContract.dismissServiceIntent(
                    context = context,
                    alarmId = alarmNormal.id,
                    scheduledAt = sessionNormal.canonicalBaseTriggerMs,
                    fireId = fireNormal,
                    canonicalEnvelope = envNormal
                ),
                0,
                2
            )
            awaitLatch(lDismiss)

            val eventDao = db.alarmEventDao()
            assertEquals(1, eventDao.countDismissedByOccurrence(alarmNormal.id, sessionNormal.canonicalBaseTriggerMs))
            assertEquals(0, eventDao.missedCountForAlarm(alarmNormal.id, 0L))
            val dismissedRow = eventDao.getRecent(10).single { it.alarmId == alarmNormal.id && it.action == AlarmEvent.ACTION_DISMISSED }
            assertEquals(sessionNormal.canonicalBaseTriggerMs, dismissedRow.scheduledTime)
            assertEquals(baseWallMs, dismissedRow.firedAt)
            assertEquals(baseWallMs + 1_000L, dismissedRow.actionAt)
        } finally {
            ctrlNormal.destroy()
        }

        // 2. Snooze + OS Refire + Dismissal anchors DISMISSED at canonicalBaseTriggerMs (0 at refire time)
        clearAllCanonicalTables()
        val tSnoozeBase = baseWallMs + 10_000L
        nowWall = tSnoozeBase
        nowElapsed = baseElapsedMs + 10_000L
        val alarmSnooze = saveTestAlarm(39_302L, nextTriggerTime = tSnoozeBase, snoozeDurationMinutes = 5, maxSnoozeCount = 3)
        val fireSnoozeBase = AlarmFireDismissContract.fireId(alarmSnooze.id, tSnoozeBase)
        val (ctrlSnooze, svcSnooze) = buildService(clockProvider = { Triple(nowWall, nowElapsed, baseBootCount) })
        try {
            val lStart = CompletableDeferred<Unit>()
            svcSnooze.testStartAlarmCompletionLatch = lStart
            svcSnooze.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarmSnooze.id, tSnoozeBase, fireSnoozeBase, expectedGeneration = 1),
                0,
                1
            )
            awaitLatch(lStart)
            val s1 = sessionRepository.getActiveSessionsForAlarm(alarmSnooze.id).single()
            val env1 = AlarmFireDismissContract.CanonicalEnvelope.fromSession(s1, activeBridge.currentOwnerLeaseOrNull())

            nowWall += 500L
            nowElapsed += 500L
            val lSnooze = CompletableDeferred<Unit>()
            svcSnooze.testOnSnoozeActionCompletionLatch = lSnooze
            svcSnooze.onStartCommand(
                AlarmFireDismissContract.snoozeServiceIntent(
                    context = context,
                    alarmId = alarmSnooze.id,
                    scheduledAt = tSnoozeBase,
                    fireId = fireSnoozeBase,
                    canonicalEnvelope = env1
                ),
                0,
                2
            )
            awaitLatch(lSnooze)

            val snoozed = sessionRepository.getSessionById(s1.sessionId)!!
            val refireAt = snoozed.refireEpochMs
            val snoozeIssueToken = issuedOccurrenceDao
                .getOccurrencesByAlarmAndScheduledAt(alarmSnooze.id, refireAt)
                .firstOrNull { it.status == IssuedOccurrence.STATUS_ISSUED }
                ?.issueToken
            assertNotNull(snoozeIssueToken)

            nowWall = refireAt
            nowElapsed += 5 * 60_000L
            val refireFireId = AlarmFireDismissContract.fireId(alarmSnooze.id, refireAt)
            val lRefire = CompletableDeferred<Unit>()
            svcSnooze.testStartAlarmCompletionLatch = lRefire
            svcSnooze.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(
                    context = context,
                    alarmId = alarmSnooze.id,
                    scheduledAt = refireAt,
                    fireId = refireFireId,
                    expectedGeneration = 1
                ).apply { putExtra(AlarmScheduler.EXTRA_ISSUE_TOKEN, snoozeIssueToken) },
                0,
                3
            )
            awaitLatch(lRefire)

            val refired = sessionRepository.getSessionById(s1.sessionId)!!
            val envRefired = AlarmFireDismissContract.CanonicalEnvelope.fromSession(refired, activeBridge.currentOwnerLeaseOrNull())
            nowWall = refireAt + 2_000L
            nowElapsed += 2_000L
            val lDismiss = CompletableDeferred<Unit>()
            svcSnooze.testOnDismissActionCompletionLatch = lDismiss
            svcSnooze.onStartCommand(
                AlarmFireDismissContract.dismissServiceIntent(
                    context = context,
                    alarmId = alarmSnooze.id,
                    scheduledAt = refireAt,
                    fireId = refireFireId,
                    canonicalEnvelope = envRefired
                ),
                0,
                4
            )
            awaitLatch(lDismiss)

            val eventDao = db.alarmEventDao()
            withTimeout(5_000L) {
                while (eventDao.getRecent(20).count { it.alarmId == alarmSnooze.id } < 2) {
                    ShadowLooper.idleMainLooper()
                    delay(15L)
                }
            }
            assertEquals(1, eventDao.countDismissedByOccurrence(alarmSnooze.id, tSnoozeBase))
            assertEquals(0, eventDao.countDismissedByOccurrence(alarmSnooze.id, refireAt))
            assertEquals(0, eventDao.missedCountForAlarm(alarmSnooze.id, 0L))

            val events = eventDao.getRecent(20).filter { it.alarmId == alarmSnooze.id }
            val snoozeRow = events.single { it.action == AlarmEvent.ACTION_SNOOZED }
            val dismissRow = events.single { it.action == AlarmEvent.ACTION_DISMISSED }
            assertEquals(tSnoozeBase, snoozeRow.scheduledTime)
            assertEquals(tSnoozeBase, dismissRow.scheduledTime)
            assertEquals(tSnoozeBase, dismissRow.firedAt)
            assertEquals(refireAt + 2_000L, dismissRow.actionAt)
        } finally {
            ctrlSnooze.destroy()
        }

        // 3. Multi-snooze (SNOOZE1 -> REFIRE1 -> SNOOZE2 -> REFIRE2 -> DISMISS) anchors all rows at canonicalBaseTriggerMs
        clearAllCanonicalTables()
        val tMultiBase = baseWallMs + 20_000L
        nowWall = tMultiBase
        nowElapsed = baseElapsedMs + 20_000L
        val alarmMulti = saveTestAlarm(39_303L, nextTriggerTime = tMultiBase, snoozeDurationMinutes = 5, maxSnoozeCount = 3)
        val fireMultiBase = AlarmFireDismissContract.fireId(alarmMulti.id, tMultiBase)
        val (ctrlMulti, svcMulti) = buildService(clockProvider = { Triple(nowWall, nowElapsed, baseBootCount) })
        try {
            val lStart = CompletableDeferred<Unit>()
            svcMulti.testStartAlarmCompletionLatch = lStart
            svcMulti.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarmMulti.id, tMultiBase, fireMultiBase, expectedGeneration = 1),
                0,
                1
            )
            awaitLatch(lStart)
            val s0 = sessionRepository.getActiveSessionsForAlarm(alarmMulti.id).single()
            val env0 = AlarmFireDismissContract.CanonicalEnvelope.fromSession(s0, activeBridge.currentOwnerLeaseOrNull())

            // Snooze 1
            nowWall += 500L
            nowElapsed += 500L
            val lSnooze1 = CompletableDeferred<Unit>()
            svcMulti.testOnSnoozeActionCompletionLatch = lSnooze1
            svcMulti.onStartCommand(
                AlarmFireDismissContract.snoozeServiceIntent(context, alarmMulti.id, tMultiBase, fireMultiBase, canonicalEnvelope = env0),
                0,
                2
            )
            awaitLatch(lSnooze1)
            val snoozed1 = sessionRepository.getSessionById(s0.sessionId)!!
            val refire1 = snoozed1.refireEpochMs
            val token1 = issuedOccurrenceDao.getOccurrencesByAlarmAndScheduledAt(alarmMulti.id, refire1)
                .first { it.status == IssuedOccurrence.STATUS_ISSUED }.issueToken

            // Refire 1
            nowWall = refire1
            nowElapsed += 5 * 60_000L
            val fireRefire1 = AlarmFireDismissContract.fireId(alarmMulti.id, refire1)
            val lRefire1 = CompletableDeferred<Unit>()
            svcMulti.testStartAlarmCompletionLatch = lRefire1
            svcMulti.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarmMulti.id, refire1, fireRefire1, expectedGeneration = 1)
                    .apply { putExtra(AlarmScheduler.EXTRA_ISSUE_TOKEN, token1) },
                0,
                3
            )
            awaitLatch(lRefire1)
            val firing1 = sessionRepository.getSessionById(s0.sessionId)!!
            val env1 = AlarmFireDismissContract.CanonicalEnvelope.fromSession(firing1, activeBridge.currentOwnerLeaseOrNull())

            // Snooze 2
            nowWall += 500L
            nowElapsed += 500L
            val lSnooze2 = CompletableDeferred<Unit>()
            svcMulti.testOnSnoozeActionCompletionLatch = lSnooze2
            svcMulti.onStartCommand(
                AlarmFireDismissContract.snoozeServiceIntent(context, alarmMulti.id, refire1, fireRefire1, canonicalEnvelope = env1),
                0,
                4
            )
            awaitLatch(lSnooze2)
            val snoozed2 = sessionRepository.getSessionById(s0.sessionId)!!
            val refire2 = snoozed2.refireEpochMs
            val token2 = issuedOccurrenceDao.getOccurrencesByAlarmAndScheduledAt(alarmMulti.id, refire2)
                .first { it.status == IssuedOccurrence.STATUS_ISSUED }.issueToken

            // Refire 2
            nowWall = refire2
            nowElapsed += 5 * 60_000L
            val fireRefire2 = AlarmFireDismissContract.fireId(alarmMulti.id, refire2)
            val lRefire2 = CompletableDeferred<Unit>()
            svcMulti.testStartAlarmCompletionLatch = lRefire2
            svcMulti.onStartCommand(
                AlarmFireDismissContract.startServiceIntent(context, alarmMulti.id, refire2, fireRefire2, expectedGeneration = 1)
                    .apply { putExtra(AlarmScheduler.EXTRA_ISSUE_TOKEN, token2) },
                0,
                5
            )
            awaitLatch(lRefire2)
            val firing2 = sessionRepository.getSessionById(s0.sessionId)!!
            val env2 = AlarmFireDismissContract.CanonicalEnvelope.fromSession(firing2, activeBridge.currentOwnerLeaseOrNull())

            // Dismiss
            nowWall = refire2 + 1_500L
            nowElapsed += 1_500L
            val lDismiss = CompletableDeferred<Unit>()
            svcMulti.testOnDismissActionCompletionLatch = lDismiss
            svcMulti.onStartCommand(
                AlarmFireDismissContract.dismissServiceIntent(context, alarmMulti.id, refire2, fireRefire2, canonicalEnvelope = env2),
                0,
                6
            )
            awaitLatch(lDismiss)

            val eventDao = db.alarmEventDao()
            withTimeout(5_000L) {
                while (eventDao.getRecent(20).count { it.alarmId == alarmMulti.id } < 3) {
                    ShadowLooper.idleMainLooper()
                    delay(15L)
                }
            }
            assertEquals(1, eventDao.countDismissedByOccurrence(alarmMulti.id, tMultiBase))
            assertEquals(0, eventDao.countDismissedByOccurrence(alarmMulti.id, refire1))
            assertEquals(0, eventDao.countDismissedByOccurrence(alarmMulti.id, refire2))
            assertEquals(0, eventDao.missedCountForAlarm(alarmMulti.id, 0L))
            val events = eventDao.getRecent(20).filter { it.alarmId == alarmMulti.id }
            val snoozeRows = events.filter { it.action == AlarmEvent.ACTION_SNOOZED }
            assertEquals(2, snoozeRows.size)
            assertTrue(snoozeRows.all { it.scheduledTime == tMultiBase })
            val dismissRow = events.single { it.action == AlarmEvent.ACTION_DISMISSED }
            assertEquals(tMultiBase, dismissRow.scheduledTime)
            assertEquals(tMultiBase, dismissRow.firedAt)
        } finally {
            ctrlMulti.destroy()
        }
    }
}
