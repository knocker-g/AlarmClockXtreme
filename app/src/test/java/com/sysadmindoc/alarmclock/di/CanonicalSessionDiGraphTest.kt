package com.sysadmindoc.alarmclock.di

import android.Manifest
import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.sysadmindoc.alarmclock.AlarmClockApp
import com.sysadmindoc.alarmclock.data.local.AlarmDatabase
import com.sysadmindoc.alarmclock.data.local.AlarmSessionDao
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.data.preferences.AppSettings
import com.sysadmindoc.alarmclock.data.preferences.PreferencesManager
import com.sysadmindoc.alarmclock.data.repository.AlarmRepository
import com.sysadmindoc.alarmclock.data.repository.AlarmSessionRepository
import com.sysadmindoc.alarmclock.directboot.outputauthority.SharedOutputAuthorityGate
import com.sysadmindoc.alarmclock.domain.AlarmScheduler
import com.sysadmindoc.alarmclock.domain.ProductionSchedulingRoute
import com.sysadmindoc.alarmclock.domain.ProductionSchedulingRouteAuthority
import com.sysadmindoc.alarmclock.domain.SessionDeadlineEvaluator
import com.sysadmindoc.alarmclock.domain.session.AlarmSessionEvent
import com.sysadmindoc.alarmclock.domain.session.AlarmSessionInactiveAdapter
import com.sysadmindoc.alarmclock.domain.session.AlarmSessionState
import com.sysadmindoc.alarmclock.domain.session.AlarmSessionTransitionEngine
import com.sysadmindoc.alarmclock.domain.session.NormalAlarmAdmissionFactory
import com.sysadmindoc.alarmclock.domain.session.PureSessionTransitionEvaluator
import com.sysadmindoc.alarmclock.domain.session.SessionTransitionOutcome
import com.sysadmindoc.alarmclock.receiver.AlarmReceiver
import com.sysadmindoc.alarmclock.service.AlarmFireDismissContract
import com.sysadmindoc.alarmclock.service.AlarmFullScreenFallback
import com.sysadmindoc.alarmclock.service.AlarmGeneration
import com.sysadmindoc.alarmclock.service.AlarmService
import com.sysadmindoc.alarmclock.service.AlarmServiceCallbackPolicy
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CanonicalSessionDiGraphTest {

    private lateinit var context: Context
    private lateinit var app: Application

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        app = context.applicationContext as Application
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        AlarmService.activeAlarm.set(null)
        AlarmServiceCallbackPolicy.defaultTracker.resetState()
        AlarmFullScreenFallback.clearForTesting()
    }

    @After
    fun tearDown() {
        AlarmService.activeAlarm.set(null)
        AlarmServiceCallbackPolicy.defaultTracker.resetState()
        AlarmFullScreenFallback.clearForTesting()
    }

    private fun countTableRows(db: AlarmDatabase, tableName: String): Int {
        db.openHelper.readableDatabase.query("SELECT COUNT(*) FROM $tableName").use { cursor ->
            return if (cursor.moveToFirst()) cursor.getInt(0) else 0
        }
    }

    @Test
    fun singletonComponentResolvesAllCanonicalSessionComponentsAsSingletons() {
        assertTrue("Robolectric test must run against real @HiltAndroidApp AlarmClockApp", app is AlarmClockApp)

        val entryPoint1 = EntryPointAccessors.fromApplication(app, CanonicalSessionEntryPoint::class.java)
        val entryPoint2 = EntryPointAccessors.fromApplication(app, CanonicalSessionEntryPoint::class.java)
        val appEntryPoint = EntryPointAccessors.fromApplication(app, AlarmClockApp.AppEntryPoint::class.java)

        val dao1 = entryPoint1.alarmSessionDao()
        val dao2 = entryPoint2.alarmSessionDao()
        val repo1 = entryPoint1.alarmSessionRepository()
        val repo2 = entryPoint2.alarmSessionRepository()
        val factory1 = entryPoint1.normalAlarmAdmissionFactory()
        val factory2 = entryPoint2.normalAlarmAdmissionFactory()
        val engine1 = entryPoint1.alarmSessionTransitionEngine()
        val engine2 = entryPoint2.alarmSessionTransitionEngine()
        val adapter = entryPoint1.alarmSessionInactiveAdapter()
        val evaluator = entryPoint1.pureSessionTransitionEvaluator()
        val deadlineEvaluator = entryPoint1.sessionDeadlineEvaluator()

        assertNotNull(dao1)
        assertNotNull(repo1)
        assertNotNull(factory1)
        assertNotNull(engine1)
        assertSame("AlarmSessionDao must be @Singleton in SingletonComponent", dao1, dao2)
        assertSame("AlarmSessionDao must come from the singleton AlarmDatabase", appEntryPoint.alarmDatabase().alarmSessionDao(), dao1)
        assertSame("AlarmSessionRepository must be @Singleton in SingletonComponent", repo1, repo2)
        assertSame("NormalAlarmAdmissionFactory must be @Singleton in SingletonComponent", factory1, factory2)
        assertSame("AlarmSessionTransitionEngine must be @Singleton in SingletonComponent", engine1, engine2)
        assertSame("AlarmSessionInactiveAdapter resolves canonical object", AlarmSessionInactiveAdapter, adapter)
        assertSame("PureSessionTransitionEvaluator resolves canonical object", PureSessionTransitionEvaluator, evaluator)
        assertSame("SessionDeadlineEvaluator resolves canonical object", SessionDeadlineEvaluator, deadlineEvaluator)
    }

    @Test
    fun hiltResolvedEngineAndAdapterExecuteOfflineRoomCasRoundTrip() = runBlocking {
        val sessionEntryPoint = EntryPointAccessors.fromApplication(app, CanonicalSessionEntryPoint::class.java)
        val appEntryPoint = EntryPointAccessors.fromApplication(app, AlarmClockApp.AppEntryPoint::class.java)
        val db = appEntryPoint.alarmDatabase()
        val dao = sessionEntryPoint.alarmSessionDao()
        val repository = sessionEntryPoint.alarmSessionRepository()
        val adapter = sessionEntryPoint.alarmSessionInactiveAdapter()
        val engine = sessionEntryPoint.alarmSessionTransitionEngine()

        val baseMs = 1_800_000_000_000L
        val elapsedMs = 500_000L
        val bootCount = 7L
        val alarm = Alarm(
            id = 99_901L,
            hour = 6,
            minute = 30,
            scheduleKind = Alarm.SCHEDULE_KIND_REPEATING,
            kind = Alarm.KIND_NORMAL,
            generation = 2,
            revision = 3,
            snoozeDurationMinutes = 10,
            maxSnoozeCount = 3,
            wakeConfirmEnabled = false
        )
        val settings = AppSettings(autoSilenceMinutes = 15)
        val occurrenceKey = "occ_di_roundtrip_99901"
        val fireId = "fire_di_roundtrip_99901"

        var createdSessionId: String? = null
        var createdAdmissionKey: String? = null
        try {
            val admitEvent = adapter.createAdmitEvent(
                alarm = alarm,
                settings = settings,
                effectiveNormalAutoSilenceMinutes = 15,
                fireId = fireId,
                occurrenceKey = occurrenceKey,
                canonicalBaseTriggerMs = baseMs,
                scheduledTargetEpochMs = baseMs,
                nowEpochMs = baseMs,
                elapsedRealtimeMs = elapsedMs,
                bootCount = bootCount
            )
            val admitOutcome = engine.admitSession(admitEvent)
            assertTrue("Admit must succeed via Hilt-resolved engine", admitOutcome is SessionTransitionOutcome.Success)
            val admitted = (admitOutcome as SessionTransitionOutcome.Success).session
            createdSessionId = admitted.sessionId
            createdAdmissionKey = admitted.admissionKey

            assertEquals(AlarmSessionState.FIRING.name, admitted.sessionState)
            assertEquals(1L, admitted.sessionVersion)
            assertNotNull(repository.getSessionById(admitted.sessionId))
            assertNotNull(dao.getTombstoneByAdmissionKey(admitted.admissionKey))

            val duplicateOutcome = engine.admitSession(admitEvent)
            assertTrue(
                "Duplicate admissionKey must be rejected by Room tombstone",
                duplicateOutcome is SessionTransitionOutcome.DuplicateAdmissionRejected
            )

            val snoozeReq = adapter.createTransitionRequest(
                sessionId = admitted.sessionId,
                expectedVersion = admitted.sessionVersion,
                expectedState = admitted.sessionState,
                expectedAdmissionKey = admitted.admissionKey,
                expectedGeneration = admitted.generation,
                expectedRevision = admitted.revision,
                currentWallClockMs = baseMs + 5_000L,
                currentElapsedRealtimeMs = elapsedMs + 5_000L,
                currentBootCount = bootCount,
                event = AlarmSessionEvent.Snooze(baseMs + 5_000L)
            )
            val snoozeOutcome = engine.transitionSession(
                sessionId = snoozeReq.sessionId,
                event = snoozeReq.event,
                expectedVersion = snoozeReq.expectedVersion,
                expectedState = snoozeReq.expectedState,
                expectedAdmissionKey = snoozeReq.expectedAdmissionKey,
                expectedGeneration = snoozeReq.expectedGeneration,
                expectedRevision = snoozeReq.expectedRevision,
                currentWallClockMs = snoozeReq.currentWallClockMs,
                currentElapsedRealtimeMs = snoozeReq.currentElapsedRealtimeMs,
                currentBootCount = snoozeReq.currentBootCount
            )
            assertTrue("Snooze transition must succeed", snoozeOutcome is SessionTransitionOutcome.Success)
            val snoozed = (snoozeOutcome as SessionTransitionOutcome.Success).session
            assertEquals(AlarmSessionState.SNOOZED.name, snoozed.sessionState)
            assertEquals(2L, snoozed.sessionVersion)
            assertEquals(1, snoozed.snoozeCount)

            val stopOutcome = engine.transitionSession(
                sessionId = snoozed.sessionId,
                event = AlarmSessionEvent.Stop(baseMs + 10_000L),
                expectedVersion = snoozed.sessionVersion,
                expectedState = snoozed.sessionState,
                expectedAdmissionKey = snoozed.admissionKey,
                expectedGeneration = snoozed.generation,
                expectedRevision = snoozed.revision,
                currentWallClockMs = baseMs + 10_000L,
                currentElapsedRealtimeMs = elapsedMs + 10_000L,
                currentBootCount = bootCount
            )
            assertTrue("Stop transition must succeed", stopOutcome is SessionTransitionOutcome.Success)
            val completed = (stopOutcome as SessionTransitionOutcome.Success).session
            assertEquals(AlarmSessionState.COMPLETED.name, completed.sessionState)
            assertEquals(3L, completed.sessionVersion)
            assertEquals("DISMISSED", completed.terminalReason)
            assertNotNull(completed.completedAtEpochMs)
        } finally {
            if (createdSessionId != null) {
                db.openHelper.writableDatabase.execSQL(
                    "DELETE FROM alarm_sessions WHERE sessionId = ?",
                    arrayOf(createdSessionId)
                )
            }
            if (createdAdmissionKey != null) {
                db.openHelper.writableDatabase.execSQL(
                    "DELETE FROM alarm_admission_tombstones WHERE admissionKey = ?",
                    arrayOf(createdAdmissionKey)
                )
            }
        }
    }

    @Test
    fun canonicalSessionRemainsDisconnectedFromProductionRuntime() = runBlocking {
        // 1. Immutable legacy production route & gate invariants remain intact
        val routeAuthority = ProductionSchedulingRouteAuthority()
        assertEquals(ProductionSchedulingRoute.LEGACY_ONLY, routeAuthority.currentRoute)
        assertFalse(routeAuthority.isOwnerRouteActive())
        assertFalse(SharedOutputAuthorityGate(bootCount = 1L, processSessionToken = "di-proof").isEnabled)

        // 2. Structural disconnection: runtime entry points do not hold canonical session dependencies
        val canonicalTypes = setOf(
            AlarmSessionDao::class.java,
            AlarmSessionRepository::class.java,
            AlarmSessionTransitionEngine::class.java,
            NormalAlarmAdmissionFactory::class.java,
            AlarmSessionInactiveAdapter::class.java
        )
        listOf(AlarmService::class.java, AlarmReceiver::class.java, AlarmScheduler::class.java).forEach { runtimeClass ->
            val leakedField = runtimeClass.declaredFields.firstOrNull { it.type in canonicalTypes }
            assertEquals(
                "${runtimeClass.simpleName} must NOT inject or hold canonical session field",
                null,
                leakedField
            )
        }

        // 3. Behavioral disconnection: real Hilt-injected AlarmService firing & dismiss writes 0 rows to canonical session tables
        val sessionEntryPoint = EntryPointAccessors.fromApplication(app, CanonicalSessionEntryPoint::class.java)
        val appEntryPoint = EntryPointAccessors.fromApplication(app, AlarmClockApp.AppEntryPoint::class.java)
        val db = appEntryPoint.alarmDatabase()
        val alarmRepository: AlarmRepository = appEntryPoint.alarmRepository()
        val preferencesManager: PreferencesManager = appEntryPoint.preferencesManager()

        assertEquals(0, countTableRows(db, "alarm_sessions"))
        assertEquals(0, countTableRows(db, "alarm_admission_tombstones"))

        val alarmId = 99_902L
        val scheduledAt = 1_800_000_123_000L
        val fireId = AlarmFireDismissContract.fireId(alarmId, scheduledAt)
        val gen = AlarmGeneration(alarmId, scheduledAt, fireId)
        alarmRepository.save(
            Alarm(
                id = alarmId,
                hour = 7,
                minute = 15,
                label = "Legacy Isolation Test",
                isEnabled = true,
                vibrationEnabled = false,
                nextTriggerTime = scheduledAt
            )
        )

        val controller = Robolectric.buildService(AlarmService::class.java).create()
        val service = controller.get()
        try {
            val startLatch = CompletableDeferred<Unit>()
            service.testStartAlarmCompletionLatch = startLatch

            val startIntent = AlarmFireDismissContract.startServiceIntent(
                context = context,
                alarmId = alarmId,
                scheduledAt = scheduledAt,
                fireId = fireId
            )
            service.onStartCommand(startIntent, 0, 1)

            withTimeout(5_000L) {
                while (!startLatch.isCompleted) {
                    ShadowLooper.idleMainLooper()
                    kotlinx.coroutines.yield()
                }
            }

            assertEquals(0, sessionEntryPoint.alarmSessionDao().getActiveSessions().size)
            assertEquals(0, countTableRows(db, "alarm_sessions"))
            assertEquals(0, countTableRows(db, "alarm_admission_tombstones"))

            val dismissIntent = AlarmFireDismissContract.dismissServiceIntent(
                context = context,
                alarmId = alarmId,
                scheduledAt = scheduledAt,
                fireId = fireId
            )
            service.onStartCommand(dismissIntent, 0, 2)
            ShadowLooper.idleMainLooper()

            assertEquals(0, countTableRows(db, "alarm_sessions"))
            assertEquals(0, countTableRows(db, "alarm_admission_tombstones"))
        } finally {
            controller.destroy()
            val ackClear = CompletableDeferred<PreferencesManager.ActiveAlarmUpdateResult>()
            preferencesManager.enqueueActiveAlarmUpdate(null, gen, ackClear)
            ackClear.await()
            db.openHelper.writableDatabase.execSQL("DELETE FROM alarms WHERE id = ?", arrayOf(alarmId))
        }
    }
}
