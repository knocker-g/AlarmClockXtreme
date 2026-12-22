package com.sysadmindoc.alarmclock.domain.session

import android.Manifest
import android.app.AlarmManager
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.WorkManager
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.workDataOf
import com.sysadmindoc.alarmclock.AlarmClockApp
import com.sysadmindoc.alarmclock.R
import com.sysadmindoc.alarmclock.data.local.AlarmDatabase
import com.sysadmindoc.alarmclock.data.local.entity.AlarmAdmissionTombstoneEntity
import com.sysadmindoc.alarmclock.data.local.entity.AlarmSessionEntity
import com.sysadmindoc.alarmclock.data.local.entity.DurableOperationIntent
import com.sysadmindoc.alarmclock.data.local.entity.IssuedOccurrence
import com.sysadmindoc.alarmclock.data.local.entity.IssueSlot
import com.sysadmindoc.alarmclock.data.local.entity.ScheduleAuthority
import com.sysadmindoc.alarmclock.data.local.entity.ScheduleAuthorityMeta
import com.sysadmindoc.alarmclock.data.local.entity.ScheduleException
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.data.preferences.AppSettings
import com.sysadmindoc.alarmclock.data.preferences.PreferencesManager
import com.sysadmindoc.alarmclock.data.repository.AlarmEventRepository
import com.sysadmindoc.alarmclock.data.repository.AlarmIncidentRepository
import com.sysadmindoc.alarmclock.data.repository.AlarmRepository
import com.sysadmindoc.alarmclock.data.repository.AlarmSessionRepository
import com.sysadmindoc.alarmclock.directboot.outputauthority.SharedOutputAuthorityGate
import com.sysadmindoc.alarmclock.domain.AlarmScheduler
import com.sysadmindoc.alarmclock.domain.NextAlarmCalculator
import com.sysadmindoc.alarmclock.domain.ProductionSchedulingRouteAuthority
import com.sysadmindoc.alarmclock.domain.evaluator.DurableSkipClaimAdapter
import com.sysadmindoc.alarmclock.domain.evaluator.DurableSkipClaimAdapterOutcome
import com.sysadmindoc.alarmclock.domain.evaluator.DurableSkipClaimOutcome
import com.sysadmindoc.alarmclock.receiver.SkipNextReceiver
import com.sysadmindoc.alarmclock.receiver.SnoozeCountdownReceiver
import com.sysadmindoc.alarmclock.service.AlarmFireDismissContract
import com.sysadmindoc.alarmclock.service.AlarmFullScreenFallback
import com.sysadmindoc.alarmclock.service.AlarmRuntimeState
import com.sysadmindoc.alarmclock.service.AlarmService
import com.sysadmindoc.alarmclock.service.NextAlarmNotifier
import com.sysadmindoc.alarmclock.ui.alarmfiring.AlarmFiringActivity
import com.sysadmindoc.alarmclock.worker.WakeConfirmWorker
import dagger.hilt.android.EntryPointAccessors
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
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
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager
import java.time.DayOfWeek

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class Kno44CanonicalNotificationTest {

    private lateinit var context: Context
    private lateinit var app: Application
    private lateinit var appEntryPoint: AlarmClockApp.AppEntryPoint
    private lateinit var db: AlarmDatabase
    private lateinit var alarmRepository: AlarmRepository
    private lateinit var sessionRepository: AlarmSessionRepository
    private lateinit var incidentRepository: AlarmIncidentRepository
    private lateinit var eventRepository: AlarmEventRepository
    private lateinit var activeAuthority: SessionRuntimeBridgeAuthority
    private lateinit var activeBridge: AlarmSessionRuntimeBridge
    private lateinit var mockWorkManager: WorkManager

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

        mockWorkManager = mockk(relaxed = true)
        mockkStatic(WorkManager::class)
        every { WorkManager.getInstance(any<Context>()) } returns mockWorkManager

        appEntryPoint = EntryPointAccessors.fromApplication(app, AlarmClockApp.AppEntryPoint::class.java)
        db = appEntryPoint.alarmDatabase()
        alarmRepository = appEntryPoint.alarmRepository()
        sessionRepository = AlarmSessionRepository(db.alarmSessionDao())
        incidentRepository = AlarmIncidentRepository(db.alarmIncidentEventDao(), context)
        eventRepository = AlarmEventRepository(db.alarmEventDao())

        activeAuthority = SessionRuntimeBridgeAuthority.createTestActiveAuthority()
        activeBridge = AlarmSessionRuntimeBridge(
            authority = activeAuthority,
            repository = sessionRepository,
            transitionEngine = AlarmSessionTransitionEngine(sessionRepository),
            inactiveAdapter = AlarmSessionInactiveAdapter,
            issuedOccurrenceDao = db.issuedOccurrenceDao(),
            durableOperationIntentDao = db.durableOperationIntentDao(),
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
        runBlocking {
            db.scheduleAuthorityDao().insertMeta(
                ScheduleAuthorityMeta(id = 1, restoreEpoch = 7L, bootstrapState = "INITIALIZED")
            )
        }
        (app as AlarmClockApp).testCanonicalBridgeAuthorityOverride = activeAuthority
        SnoozeCountdownReceiver.testCanonicalBridgeResolutionOverride = null
        SnoozeCountdownReceiver.testCanonicalBridgeProvider = { activeBridge }
        SnoozeCountdownReceiver.testClockProvider = { Triple(baseWallMs, baseElapsedMs, baseBootCount) }
        shadowOf(context.getSystemService(AlarmManager::class.java)).scheduledAlarms.clear()
    }

    @After
    fun tearDown() {
        SnoozeCountdownReceiver.testClockProvider = null
        SnoozeCountdownReceiver.testCanonicalBridgeProvider = null
        SnoozeCountdownReceiver.testCanonicalBridgeResolutionOverride = null
        (app as AlarmClockApp).testCanonicalBridgeAuthorityOverride = null
        createdAlarmIds.forEach { alarmId ->
            AlarmRuntimeState.clear(context, alarmId)
            db.openHelper.writableDatabase.execSQL("DELETE FROM alarms WHERE id = ?", arrayOf(alarmId))
            db.openHelper.writableDatabase.execSQL("DELETE FROM alarm_events WHERE alarmId = ?", arrayOf(alarmId))
            db.openHelper.writableDatabase.execSQL("DELETE FROM alarm_incident_events WHERE alarmId = ?", arrayOf(alarmId))
        }
        createdAlarmIds.clear()
        clearAllCanonicalTables()
        val am = context.getSystemService(AlarmManager::class.java)
        shadowOf(am).scheduledAlarms.clear()
        context.getSystemService(NotificationManager::class.java).cancelAll()
        unmockkAll()
    }

    private fun clearAllCanonicalTables() {
        db.openHelper.writableDatabase.execSQL("DELETE FROM durable_operation_intent")
        db.openHelper.writableDatabase.execSQL("DELETE FROM issued_occurrences")
        db.openHelper.writableDatabase.execSQL("DELETE FROM issue_slots")
        db.openHelper.writableDatabase.execSQL("DELETE FROM alarm_sessions")
        db.openHelper.writableDatabase.execSQL("DELETE FROM alarm_admission_tombstones")
    }

    private suspend fun insertSnoozedSessionWithWitnesses(
        session: AlarmSessionEntity,
        tombstone: AlarmAdmissionTombstoneEntity
    ) {
        val issueToken = "token_${session.sessionId}"
        db.alarmSessionDao().allocateSequenceAndInsertSession(session, tombstone)
        db.issuedOccurrenceDao().insertOccurrence(
            IssuedOccurrence(
                issueToken = issueToken,
                alarmId = session.alarmId,
                scheduledAt = session.refireEpochMs,
                fireId = session.fireId,
                generationId = session.generation.toLong(),
                status = IssuedOccurrence.STATUS_ISSUED,
                alarmGeneration = session.generation,
                authorityInstanceToken = session.admissionKey,
                restoreEpoch = 7L,
                scheduleRevision = session.revision.toLong()
            )
        )
        db.durableOperationIntentDao().insertRawIntent(
            DurableOperationIntent(
                operationToken = issueToken,
                alarmId = session.alarmId,
                operationEpoch = session.createdAtEpochMs,
                incarnationId = session.sessionId,
                operationKind = "SNOOZE",
                expectedOwnerToken = session.admissionKey,
                expectedScheduleRevision = session.revision.toLong(),
                expectedRestoreEpoch = 7L,
                phase = DurableOperationIntent.PHASE_PENDING,
                intentRevision = 1L,
                originalFireId = session.fireId,
                originalScheduledAt = session.scheduledTargetEpochMs,
                candidateSnoozeAt = session.refireEpochMs
            )
        )
    }

    private fun insertTestAlarm(
        kind: String = Alarm.KIND_NORMAL,
        scheduleKind: String = Alarm.SCHEDULE_KIND_REPEATING,
        repeatDays: Set<DayOfWeek> = setOf(DayOfWeek.MONDAY, DayOfWeek.TUESDAY),
        nextTrigger: Long = baseWallMs + 3_600_000L
    ): Alarm {
        val alarm = Alarm(
            hour = 8,
            minute = 0,
            isEnabled = true,
            label = "Morning Work",
            kind = kind,
            scheduleKind = scheduleKind,
            repeatDays = repeatDays,
            nextTriggerTime = nextTrigger,
            maxSnoozeCount = 3,
            snoozeDurationMinutes = 10,
            earlyDismissMinutes = 30
        )
        runBlocking {
            alarmRepository.save(alarm)
        }
        val inserted = runBlocking { alarmRepository.getById(alarm.id) ?: alarmRepository.getAll().last() }
        createdAlarmIds.add(inserted.id)
        return inserted
    }

    @Test
    fun testFgFiringNotificationIsNavigationOnlyWithoutActions() {
        val alarm = insertTestAlarm()
        val session = AlarmSessionEntity(
            sessionId = "session_firing_01",
            admissionKey = "tomb_01",
            alarmId = alarm.id,
            originKind = "NORMAL",
            originScheduleKind = "REPEATING",
            generation = alarm.generation,
            revision = 1,
            fireId = "fire_01",
            occurrenceKey = "occ_01",
            canonicalBaseTriggerMs = alarm.nextTriggerTime,
            scheduledTargetEpochMs = alarm.nextTriggerTime,
            sessionState = AlarmSessionState.FIRING.name,
            sessionVersion = 1L,
            createdAtEpochMs = baseWallMs,
            createdElapsedRealtimeMs = baseElapsedMs,
            bootCount = baseBootCount,
            updatedAtEpochMs = baseWallMs,
            absoluteDeadlineEpochMs = baseWallMs + 18_000_000L,
            configurationSnapshotJson = """{"kind":"normal","alarmId":1,"scheduledTargetEpochMs":1700000000000,"autoSilenceMinutes":10,"quickAutoSilenceMinutes":10}"""
        )
        runBlocking {
            db.alarmSessionDao().allocateSequenceAndInsertSession(
                session,
                AlarmAdmissionTombstoneEntity(
                    admissionKey = "tomb_01",
                    alarmId = alarm.id,
                    sessionId = "session_firing_01",
                    occurrenceKey = "occ_01",
                    createdAtEpochMs = baseWallMs,
                    horizonEpochMs = baseWallMs + 86_400_000L
                )
            )
        }

        val service = Robolectric.buildService(AlarmService::class.java).create().get()

        // Set canonical session on service
        val sessionField = AlarmService::class.java.getDeclaredField("currentCanonicalSession")
        sessionField.isAccessible = true
        sessionField.set(service, session)

        val buildMethod = AlarmService::class.java.getDeclaredMethod("buildAlarmNotification", Alarm::class.java)
        buildMethod.isAccessible = true
        val notification = buildMethod.invoke(service, alarm) as Notification

        // In canonical mode: navigation only, NO action buttons
        val actions = notification.actions
        assertTrue("Canonical firing notification must have NO action buttons", actions.isNullOrEmpty())
        assertEquals(NotificationCompat.VISIBILITY_PRIVATE, notification.visibility)

        // Navigation intents must be present
        assertNotNull("fullScreenIntent must be present for navigation", notification.fullScreenIntent)
        assertNotNull("contentIntent must be present for navigation", notification.contentIntent)

        // Public version verification
        val publicNotification = notification.publicVersion
        assertNotNull("publicVersion must be attached", publicNotification)
        assertEquals(NotificationCompat.VISIBILITY_PUBLIC, publicNotification.visibility)
        val shadowPublic = shadowOf(publicNotification)
        assertEquals("Alarm", shadowPublic.contentTitle.toString())
        assertEquals(context.getString(R.string.notif_alarm_ringing), shadowPublic.contentText.toString())
    }

    @Test
    fun testLegacyFiringNotificationPreservesActionButtonsWhenBridgeOff() {
        val alarm = insertTestAlarm()
        val service = Robolectric.buildService(AlarmService::class.java).create().get()

        // Legacy mode: currentCanonicalSession is null
        val sessionField = AlarmService::class.java.getDeclaredField("currentCanonicalSession")
        sessionField.isAccessible = true
        sessionField.set(service, null)

        val buildMethod = AlarmService::class.java.getDeclaredMethod("buildAlarmNotification", Alarm::class.java)
        buildMethod.isAccessible = true
        val notification = buildMethod.invoke(service, alarm) as Notification

        // Legacy mode must preserve action buttons (Snooze, Dismiss)
        val actions = notification.actions
        assertNotNull("Legacy mode must retain actions", actions)
        assertTrue("Legacy mode must have at least 1 action", actions!!.isNotEmpty())
    }

    @Test
    fun testSnoozeCountdownProjectsFromDurableSessionInRoom() {
        val alarm = insertTestAlarm()
        val refireTime = baseWallMs + 600_000L
        val session = AlarmSessionEntity(
            sessionId = "session_snoozed_01",
            admissionKey = "tomb_snoozed_01",
            alarmId = alarm.id,
            originKind = "NORMAL",
            originScheduleKind = "REPEATING",
            generation = alarm.generation,
            revision = 1,
            fireId = "fire_snoozed_01",
            occurrenceKey = "occ_snoozed_01",
            canonicalBaseTriggerMs = alarm.nextTriggerTime,
            scheduledTargetEpochMs = alarm.nextTriggerTime,
            sessionState = AlarmSessionState.SNOOZED.name,
            sessionVersion = 2L,
            snoozeCount = 1,
            refireEpochMs = refireTime,
            createdAtEpochMs = baseWallMs,
            createdElapsedRealtimeMs = baseElapsedMs,
            bootCount = baseBootCount,
            updatedAtEpochMs = baseWallMs,
            absoluteDeadlineEpochMs = baseWallMs + 18_000_000L,
            configurationSnapshotJson = """{"kind":"normal","alarmId":1,"scheduledTargetEpochMs":1700000000000,"autoSilenceMinutes":10,"quickAutoSilenceMinutes":10}"""
        )
        runBlocking {
            insertSnoozedSessionWithWitnesses(
                session,
                AlarmAdmissionTombstoneEntity(
                    admissionKey = "tomb_snoozed_01",
                    alarmId = alarm.id,
                    sessionId = "session_snoozed_01",
                    occurrenceKey = "occ_snoozed_01",
                    createdAtEpochMs = baseWallMs,
                    horizonEpochMs = baseWallMs + 86_400_000L
                )
            )
        }

        // Schedule snooze countdown in canonical mode
        SnoozeCountdownReceiver.schedule(
            context = context,
            startAtMillis = baseWallMs,
            endAtMillis = refireTime,
            sessionId = session.sessionId,
            sessionVersion = session.sessionVersion,
            isCanonical = true
        )

        val nm = context.getSystemService(NotificationManager::class.java)
        val shadowNm = shadowOf(nm)
        val notification = shadowNm.getNotification(SnoozeCountdownReceiver.NOTIFICATION_ID)
        assertNotNull("Snooze countdown notification must be posted", notification)
        assertEquals(NotificationCompat.VISIBILITY_PRIVATE, notification.visibility)

        val publicVersion = notification.publicVersion
        assertNotNull("Public version must be attached to snooze countdown", publicVersion)
        val shadowPublic = shadowOf(publicVersion)
        assertEquals("Alarm", shadowPublic.contentTitle.toString())

        // Cancel clears notification
        SnoozeCountdownReceiver.cancel(context, session.sessionId, session.sessionVersion)
        assertNull("Cancel must remove snooze countdown notification", shadowNm.getNotification(SnoozeCountdownReceiver.NOTIFICATION_ID))
    }

    @Test
    fun testCancelCanonicalWorkCarryoverCycleScoping() {
        val sessionId = "session_cycle_scope_test"

        // When cycleVersion > 0L: must cancel ONLY unique work for that cycle, NOT the whole session tag!
        WakeConfirmWorker.cancelCanonicalWork(context, sessionId, cycleVersion = 2L)
        verify(exactly = 1) {
            mockWorkManager.cancelUniqueWork("wake_confirm_${sessionId}_c2_activate")
        }
        verify(exactly = 1) {
            mockWorkManager.cancelUniqueWork("wake_confirm_${sessionId}_c2_timeout")
        }
        verify(exactly = 0) {
            mockWorkManager.cancelAllWorkByTag(WakeConfirmWorker.canonicalSessionTag(sessionId))
        }

        // When cycleVersion <= 0L (terminal session-wide cleanup): cancels all work by tag
        WakeConfirmWorker.cancelCanonicalWork(context, sessionId, cycleVersion = 0L)
        verify(exactly = 1) {
            mockWorkManager.cancelAllWorkByTag(WakeConfirmWorker.canonicalSessionTag(sessionId))
        }
    }

    @Test
    fun testFgWakeCheckActiveIsNavigationOnlyWithGenericPublicVersion() {
        val alarm = insertTestAlarm()
        val session = AlarmSessionEntity(
            sessionId = "session_wake_check_01",
            admissionKey = "tomb_wc_01",
            alarmId = alarm.id,
            originKind = "NORMAL",
            originScheduleKind = "REPEATING",
            generation = alarm.generation,
            revision = 1,
            fireId = "fire_wc_01",
            occurrenceKey = "occ_wc_01",
            canonicalBaseTriggerMs = alarm.nextTriggerTime,
            scheduledTargetEpochMs = alarm.nextTriggerTime,
            sessionState = AlarmSessionState.WAKE_CHECK_ACTIVE.name,
            sessionVersion = 1L,
            wakeCheckDeadlineEpochMs = baseWallMs + 60_000L,
            createdAtEpochMs = baseWallMs,
            createdElapsedRealtimeMs = baseElapsedMs,
            bootCount = baseBootCount,
            updatedAtEpochMs = baseWallMs,
            absoluteDeadlineEpochMs = baseWallMs + 18_000_000L,
            configurationSnapshotJson = """{"kind":"normal","alarmId":1,"scheduledTargetEpochMs":1700000000000,"autoSilenceMinutes":10,"quickAutoSilenceMinutes":10}"""
        )

        val postMethod = WakeConfirmWorker::class.java.getDeclaredMethod(
            "postCanonicalPrompt",
            AlarmSessionEntity::class.java,
            String::class.java,
            Boolean::class.java
        )
        postMethod.isAccessible = true

        val worker = TestListenableWorkerBuilder<WakeConfirmWorker>(context)
            .setInputData(
                workDataOf(
                    WakeConfirmWorker.KEY_CANONICAL_SESSION_ID to session.sessionId,
                    WakeConfirmWorker.KEY_CANONICAL_PHASE to WakeConfirmWorker.PHASE_ACTIVATE,
                    WakeConfirmWorker.KEY_CANONICAL_VERSION to session.sessionVersion
                )
            )
            .setWorkerFactory(object : androidx.work.WorkerFactory() {
                override fun createWorker(
                    appContext: Context,
                    workerClassName: String,
                    workerParameters: androidx.work.WorkerParameters
                ): ListenableWorker = WakeConfirmWorker(
                    context = appContext,
                    workerParams = workerParameters,
                    alarmRepository = alarmRepository,
                    preferencesManager = appEntryPoint.preferencesManager(),
                    alarmIncidentRepository = incidentRepository
                )
            })
            .build()

        val posted = postMethod.invoke(worker, session, "Morning Work", false) as Boolean
        assertTrue(posted)

        val nm = context.getSystemService(NotificationManager::class.java)
        val notifTag = WakeConfirmWorker.canonicalNotificationTag(session.sessionId, session.sessionVersion)
        val notifId = WakeConfirmWorker.canonicalNotificationId(session.sessionId, session.sessionVersion)
        val shadowNm = shadowOf(nm)
        val notification = shadowNm.getNotification(notifTag, notifId)

        assertNotNull("Wake check notification must be posted", notification)
        assertTrue("Wake check notification must have NO action buttons (navigation only)", notification.actions.isNullOrEmpty())
        assertEquals(NotificationCompat.VISIBILITY_PRIVATE, notification.visibility)

        val publicVersion = notification.publicVersion
        assertNotNull("Public version must be attached to wake check prompt", publicVersion)
        val shadowPublic = shadowOf(publicVersion)
        assertEquals("Alarm", shadowPublic.contentTitle.toString())

        // Cleanup
        WakeConfirmWorker.cancelCanonicalPrompt(context, session.sessionId, session.sessionVersion)
        assertNull("cancelCanonicalPrompt must dismiss wake check notification", shadowNm.getNotification(notifTag, notifId))
    }

    @Test
    fun testNextAlarmNotifierPreSessionNormalAndSkipRestrictions() {
        // 1. One-time alarm must NOT have skip action
        val oneTimeAlarm = insertTestAlarm(
            kind = Alarm.KIND_NORMAL,
            scheduleKind = Alarm.SCHEDULE_KIND_ONE_TIME,
            repeatDays = emptySet(),
            nextTrigger = System.currentTimeMillis() + 600_000L
        )

        // 2. Repeating Normal Alarm WITH override: displayed time != baseTriggerTime (within early dismissal window)
        val now = System.currentTimeMillis()
        val baseTriggerTime = now + 600_000L
        val overrideTriggerTime = baseTriggerTime + 300_000L // 15 min from now, well within 30 min window
        val repeatingAlarm = insertTestAlarm(
            kind = Alarm.KIND_NORMAL,
            scheduleKind = Alarm.SCHEDULE_KIND_REPEATING,
            repeatDays = setOf(DayOfWeek.MONDAY),
            nextTrigger = overrideTriggerTime
        )

        // Insert ScheduleException for the override
        runBlocking {
            db.scheduleExceptionDao().insert(
                ScheduleException(
                    alarmId = repeatingAlarm.id,
                    baseTriggerTime = baseTriggerTime,
                    exceptionType = ScheduleException.TYPE_TIME_OVERRIDE,
                    overrideTriggerTime = overrideTriggerTime,
                    generation = repeatingAlarm.generation,
                    revision = 1
                )
            )
        }

        val notifier = appEntryPoint.nextAlarmNotifier()
        val showMethod = NextAlarmNotifier::class.java.getDeclaredMethod(
            "showNotification",
            Alarm::class.java,
            Class.forName("com.sysadmindoc.alarmclock.service.NextAlarmNotificationSettings"),
            kotlin.coroutines.Continuation::class.java
        )
        showMethod.isAccessible = true

        val settingsClass = Class.forName("com.sysadmindoc.alarmclock.service.NextAlarmNotificationSettings")
        val settingsCtor = settingsClass.getDeclaredConstructor(Boolean::class.java, Boolean::class.java, java.lang.Long::class.java)
        settingsCtor.isAccessible = true
        val settings = settingsCtor.newInstance(false, false, null)

        val nm = context.getSystemService(NotificationManager::class.java)
        val shadowNm = shadowOf(nm)

        // Show notification for one-time alarm: must NOT have skip action button
        runBlocking {
            kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Unit> { cont ->
                showMethod.invoke(notifier, oneTimeAlarm, settings, cont)
            }
        }
        var notif = shadowNm.getNotification(NextAlarmNotifier.NOTIFICATION_ID_PERSISTENT)
        assertNotNull(notif)
        assertTrue("One-time alarm must NOT have skip action button", notif.actions.isNullOrEmpty())

        // Show notification for repeating alarm with override: must have skip action button
        runBlocking {
            kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Unit> { cont ->
                showMethod.invoke(notifier, repeatingAlarm, settings, cont)
            }
        }
        notif = shadowNm.getNotification(NextAlarmNotifier.NOTIFICATION_ID_PERSISTENT)
        assertNotNull(notif)
        assertFalse("Repeating normal alarm must have skip action button", notif.actions.isNullOrEmpty())

        // Privacy verification
        assertEquals(NotificationCompat.VISIBILITY_PRIVATE, notif.visibility)
        val publicNotif = notif.publicVersion
        assertNotNull("Next alarm persistent notification must have publicVersion", publicNotif)
        val shadowPublic = shadowOf(publicNotif)
        assertEquals("Alarm", shadowPublic.contentTitle.toString())
    }

    @Test
    fun testSkipClaimRejectsActiveSessionsAcrossAllStates() = runBlocking {
        val alarm = insertTestAlarm(
            kind = Alarm.KIND_NORMAL,
            scheduleKind = Alarm.SCHEDULE_KIND_REPEATING,
            repeatDays = setOf(DayOfWeek.MONDAY)
        )
        val baseTrigger = alarm.nextTriggerTime

        // Test each active state: FIRING, SNOOZED, WAKE_CHECK_WAITING, WAKE_CHECK_ACTIVE
        val states = listOf(
            AlarmSessionState.FIRING,
            AlarmSessionState.SNOOZED,
            AlarmSessionState.WAKE_CHECK_WAITING,
            AlarmSessionState.WAKE_CHECK_ACTIVE
        )

        for (state in states) {
            val session = AlarmSessionEntity(
                sessionId = "session_test_${state.name}",
                admissionKey = "tomb_test_${state.name}",
                alarmId = alarm.id,
                originKind = "NORMAL",
                originScheduleKind = "REPEATING",
                generation = alarm.generation,
                revision = 1,
                fireId = "fire_${state.name}",
                occurrenceKey = "occ_${state.name}",
                canonicalBaseTriggerMs = baseTrigger,
                scheduledTargetEpochMs = baseTrigger,
                sessionState = state.name,
                sessionVersion = 1L,
                createdAtEpochMs = baseWallMs,
                createdElapsedRealtimeMs = baseElapsedMs,
                bootCount = baseBootCount,
                updatedAtEpochMs = baseWallMs,
                absoluteDeadlineEpochMs = baseWallMs + 18_000_000L,
                configurationSnapshotJson = """{"kind":"normal","alarmId":1,"scheduledTargetEpochMs":1700000000000,"autoSilenceMinutes":10,"quickAutoSilenceMinutes":10}"""
            )
            db.alarmSessionDao().allocateSequenceAndInsertSession(
                session,
                AlarmAdmissionTombstoneEntity(
                    admissionKey = "tomb_test_${state.name}",
                    alarmId = alarm.id,
                    sessionId = session.sessionId,
                    occurrenceKey = session.occurrenceKey,
                    createdAtEpochMs = baseWallMs,
                    horizonEpochMs = baseWallMs + 86_400_000L
                )
            )

            val adapter = DurableSkipClaimAdapter(db)
            val result = adapter.executeSkipClaimAndReconcile(
                alarmId = alarm.id,
                expectedScheduledAt = baseTrigger,
                nowEpochMs = baseWallMs,
                expectedBaseTriggerTimeEpochMs = baseTrigger,
                expectedGeneration = alarm.generation,
                expectedRevision = 1
            )
            assertEquals("State ${state.name} must be rejected with ACTIVE_SESSION", DurableSkipClaimAdapterOutcome.ACTIVE_SESSION, result.outcome)

            // Cleanup session
            db.openHelper.writableDatabase.execSQL("DELETE FROM alarm_sessions WHERE sessionId = '${session.sessionId}'")
        }
    }

    @Test
    fun testSkipClaimRejectsUnsupportedSchedulesAndGenerationMismatch() = runBlocking {
        val adapter = DurableSkipClaimAdapter(db)
        // Quick alarm rejected
        val quickAlarm = insertTestAlarm(
            kind = Alarm.KIND_QUICK,
            scheduleKind = Alarm.SCHEDULE_KIND_ONE_TIME,
            repeatDays = emptySet()
        )
        var result = adapter.executeSkipClaimAndReconcile(
            alarmId = quickAlarm.id,
            expectedScheduledAt = quickAlarm.nextTriggerTime,
            nowEpochMs = baseWallMs,
            expectedBaseTriggerTimeEpochMs = quickAlarm.nextTriggerTime
        )
        assertEquals(DurableSkipClaimAdapterOutcome.UNSUPPORTED_SCHEDULE, result.outcome)

        // One-time alarm rejected
        val oneTimeAlarm = insertTestAlarm(
            kind = Alarm.KIND_NORMAL,
            scheduleKind = Alarm.SCHEDULE_KIND_ONE_TIME,
            repeatDays = emptySet()
        )
        result = adapter.executeSkipClaimAndReconcile(
            alarmId = oneTimeAlarm.id,
            expectedScheduledAt = oneTimeAlarm.nextTriggerTime,
            nowEpochMs = baseWallMs,
            expectedBaseTriggerTimeEpochMs = oneTimeAlarm.nextTriggerTime
        )
        assertEquals(DurableSkipClaimAdapterOutcome.UNSUPPORTED_SCHEDULE, result.outcome)

        // Repeating alarm with generation mismatch rejected
        val repeatingAlarm = insertTestAlarm(
            kind = Alarm.KIND_NORMAL,
            scheduleKind = Alarm.SCHEDULE_KIND_REPEATING,
            repeatDays = setOf(DayOfWeek.MONDAY)
        )
        result = adapter.executeSkipClaimAndReconcile(
            alarmId = repeatingAlarm.id,
            expectedScheduledAt = repeatingAlarm.nextTriggerTime,
            nowEpochMs = baseWallMs,
            expectedBaseTriggerTimeEpochMs = repeatingAlarm.nextTriggerTime,
            expectedGeneration = repeatingAlarm.generation + 1
        )
        assertEquals(DurableSkipClaimAdapterOutcome.STALE_OCCURRENCE, result.outcome)
    }

    @Test
    fun testSkipNextReceiverRejectsStaleGenerationAndAcceptsValid() = runBlocking {
        val now = System.currentTimeMillis()
        val tempAlarm = Alarm(
            hour = 8,
            minute = 0,
            isEnabled = true,
            scheduleKind = Alarm.SCHEDULE_KIND_REPEATING,
            repeatDays = DayOfWeek.entries.toSet()
        )
        val baseTrigger = NextAlarmCalculator().calculate(tempAlarm)
        val alarm = insertTestAlarm(
            kind = Alarm.KIND_NORMAL,
            scheduleKind = Alarm.SCHEDULE_KIND_REPEATING,
            repeatDays = DayOfWeek.entries.toSet(),
            nextTrigger = baseTrigger
        )

        db.scheduleAuthorityDao().insertAuthority(
            ScheduleAuthority(
                alarmId = alarm.id,
                instanceToken = "auth-token-${alarm.id}",
                definitionRevision = 1L,
                scheduleRevision = 1L,
                lifecycle = "LIVE",
                desiredOperation = "SET",
                desiredTriggerMillis = baseTrigger,
                reconcileState = "SETTLED",
                restoreEpoch = 7L,
                actionKey = null
            )
        )
        if (db.issuedOccurrenceDao().getSlot(alarm.id) == null) {
            db.issuedOccurrenceDao().insertSlotInitial(
                IssueSlot(
                    alarmId = alarm.id,
                    generationId = 1L,
                    currentIssueToken = null
                )
            )
        }

        val testClock = java.time.Clock.fixed(java.time.Instant.ofEpochMilli(now), java.time.ZoneId.systemDefault())

        // Create a stale skip intent with old generation
        val staleReceiver = SkipNextReceiver().apply {
            testScope = CoroutineScope(Dispatchers.Unconfined)
            testEntryPoint = appEntryPoint
            clock = testClock
        }
        val staleIntent = Intent(context, SkipNextReceiver::class.java).apply {
            putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarm.id)
            putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, baseTrigger)
            putExtra(SkipNextReceiver.EXTRA_BASE_TRIGGER_TIME, baseTrigger)
            putExtra(SkipNextReceiver.EXTRA_GENERATION, alarm.generation + 1)
            putExtra(SkipNextReceiver.EXTRA_REVISION, 1)
            putExtra(SkipNextReceiver.EXTRA_RESTORE_EPOCH, 7L)
        }

        // Send stale intent
        staleReceiver.onReceive(context, staleIntent)

        // Verify NO exception was inserted
        var exceptions = db.scheduleExceptionDao().getExceptionsForAlarm(alarm.id)
        assertTrue("Stale skip intent must NOT create a skip exception", exceptions.isEmpty())

        // Now send valid intent with matching generation
        val validReceiver = SkipNextReceiver().apply {
            testScope = CoroutineScope(Dispatchers.Unconfined)
            testEntryPoint = appEntryPoint
            clock = testClock
        }
        val validIntent = Intent(context, SkipNextReceiver::class.java).apply {
            putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarm.id)
            putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, baseTrigger)
            putExtra(SkipNextReceiver.EXTRA_BASE_TRIGGER_TIME, baseTrigger)
            putExtra(SkipNextReceiver.EXTRA_GENERATION, alarm.generation)
            putExtra(SkipNextReceiver.EXTRA_REVISION, 1)
            putExtra(SkipNextReceiver.EXTRA_RESTORE_EPOCH, 7L)
        }
        validReceiver.onReceive(context, validIntent)

        // Verify skip exception WAS inserted
        exceptions = db.scheduleExceptionDao().getExceptionsForAlarm(alarm.id)
        assertEquals("Valid skip intent must create a skip exception", 1, exceptions.size)
        assertEquals(ScheduleException.TYPE_SKIP, exceptions[0].exceptionType)
    }

    @Test
    fun testNextAlarmNotifierSkipActionBindsDurableIdentity() {
        val now = System.currentTimeMillis()
        val baseTriggerTime = now + 600_000L
        val repeatingAlarm = insertTestAlarm(
            kind = Alarm.KIND_NORMAL,
            scheduleKind = Alarm.SCHEDULE_KIND_REPEATING,
            repeatDays = setOf(DayOfWeek.MONDAY),
            nextTrigger = baseTriggerTime
        )

        val notifier = appEntryPoint.nextAlarmNotifier()
        val showMethod = NextAlarmNotifier::class.java.getDeclaredMethod(
            "showNotification",
            Alarm::class.java,
            Class.forName("com.sysadmindoc.alarmclock.service.NextAlarmNotificationSettings"),
            kotlin.coroutines.Continuation::class.java
        )
        showMethod.isAccessible = true

        val settingsClass = Class.forName("com.sysadmindoc.alarmclock.service.NextAlarmNotificationSettings")
        val settingsCtor = settingsClass.getDeclaredConstructor(Boolean::class.java, Boolean::class.java, java.lang.Long::class.java)
        settingsCtor.isAccessible = true
        val settings = settingsCtor.newInstance(false, false, null)

        val nm = context.getSystemService(NotificationManager::class.java)
        val shadowNm = shadowOf(nm)

        runBlocking {
            kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Unit> { cont ->
                showMethod.invoke(notifier, repeatingAlarm, settings, cont)
            }
        }
        val notif = shadowNm.getNotification(NextAlarmNotifier.NOTIFICATION_ID_PERSISTENT)
        assertNotNull(notif)
        assertFalse(notif.actions.isNullOrEmpty())

        val skipAction = notif.actions.first()
        val skipActionPi = skipAction.actionIntent
        assertNotNull(skipActionPi)

        val shadowPi = shadowOf(skipActionPi)
        val intent = shadowPi.savedIntent
        assertEquals(repeatingAlarm.nextTriggerTime, intent.getLongExtra(SkipNextReceiver.EXTRA_BASE_TRIGGER_TIME, -1L))
        assertEquals(repeatingAlarm.generation, intent.getIntExtra(SkipNextReceiver.EXTRA_GENERATION, -1))
        assertEquals(1, intent.getIntExtra(SkipNextReceiver.EXTRA_REVISION, -1))
        assertTrue("Intent data URI must bind skip identity", intent.dataString?.contains("acx://skip_alarm/${repeatingAlarm.id}") == true)
    }

    @Test
    fun countdownElectionYieldsToCallerBeforeProjectionCompletes() = runBlocking {
        val bridge = mockk<AlarmSessionRuntimeBridge>(relaxed = true)
        coEvery { bridge.isBridgeActive() } returns true
        SnoozeCountdownReceiver.testCanonicalBridgeProvider = { bridge }
        for (cancel in listOf(true, false)) {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            coEvery { bridge.projectForegroundOwnerReadOnly(any(), any(), any(), any()) } coAnswers {
                entered.complete(Unit)
                withTimeout(3_000L) { release.await() }
                LifoForegroundElectionResult.BlockedByUnknownOrQuarantine("UNKNOWN")
            }
            // A nested runBlocking cannot return control to release the projection.
            val operation = launch(start = CoroutineStart.UNDISPATCHED) {
                if (cancel) SnoozeCountdownReceiver.cancelAwait(context, "session_A", 1L)
                else SnoozeCountdownReceiver.scheduleAwait(
                    context, baseWallMs, baseWallMs + 600_000L, "session_A", 1L, true
                )
            }
            try {
                assertTrue(entered.isCompleted)
                assertTrue(operation.isActive)
            } finally {
                release.complete(Unit)
            }
            operation.join()
            assertFalse(operation.isCancelled)
        }
    }

    @Test
    fun testSnoozeCountdownCancelPreservesOtherSessionB() = runBlocking {
        val alarmB = insertTestAlarm()
        val refireTime = baseWallMs + 600_000L

        // Session B is active SNOOZED in Room
        val sessionB = AlarmSessionEntity(
            sessionId = "session_snoozed_B",
            admissionKey = "tomb_snoozed_B",
            alarmId = alarmB.id,
            originKind = "NORMAL",
            originScheduleKind = "REPEATING",
            generation = alarmB.generation,
            revision = 1,
            fireId = "fire_snoozed_B",
            occurrenceKey = "occ_snoozed_B",
            canonicalBaseTriggerMs = alarmB.nextTriggerTime,
            scheduledTargetEpochMs = alarmB.nextTriggerTime,
            sessionState = AlarmSessionState.SNOOZED.name,
            sessionVersion = 1L,
            snoozeCount = 1,
            refireEpochMs = refireTime,
            createdAtEpochMs = baseWallMs,
            createdElapsedRealtimeMs = baseElapsedMs,
            bootCount = baseBootCount,
            updatedAtEpochMs = baseWallMs,
            absoluteDeadlineEpochMs = baseWallMs + 18_000_000L,
            configurationSnapshotJson = """{"kind":"normal","alarmId":1,"scheduledTargetEpochMs":1700000000000,"autoSilenceMinutes":10,"quickAutoSilenceMinutes":10}"""
        )
        insertSnoozedSessionWithWitnesses(
            sessionB,
            AlarmAdmissionTombstoneEntity(
                admissionKey = "tomb_snoozed_B",
                alarmId = alarmB.id,
                sessionId = "session_snoozed_B",
                occurrenceKey = "occ_snoozed_B",
                createdAtEpochMs = baseWallMs,
                horizonEpochMs = baseWallMs + 86_400_000L
            )
        )

        // Schedule snooze countdown for session B first
        SnoozeCountdownReceiver.schedule(
            context = context,
            startAtMillis = baseWallMs,
            endAtMillis = refireTime,
            sessionId = sessionB.sessionId,
            sessionVersion = sessionB.sessionVersion,
            isCanonical = true
        )

        val nm = context.getSystemService(NotificationManager::class.java)
        val shadowNm = shadowOf(nm)
        assertNotNull(shadowNm.getNotification(SnoozeCountdownReceiver.NOTIFICATION_ID))

        // Session A calls cancel with targetSessionId = "session_snoozed_A"
        SnoozeCountdownReceiver.cancelAwait(
            context = context,
            targetSessionId = "session_snoozed_A",
            targetSessionVersion = 1L
        )

        // Notification must NOT be cancelled; Session B must be preserved / re-projected!
        val notifAfterACancel = shadowNm.getNotification(SnoozeCountdownReceiver.NOTIFICATION_ID)
        assertNotNull("Cancelling Session A must NOT destroy Session B's countdown notification", notifAfterACancel)

        // Cancelling Session B explicitly cancels the notification
        SnoozeCountdownReceiver.cancel(
            context = context,
            targetSessionId = "session_snoozed_B",
            targetSessionVersion = 1L
        )
        assertNull("Cancelling active Session B removes the countdown notification", shadowNm.getNotification(SnoozeCountdownReceiver.NOTIFICATION_ID))
    }

    @Test
    fun testSnoozeCountdownNavigationTargetsCurrentFg() = runBlocking {
        val alarm = insertTestAlarm()
        val refireTime = baseWallMs + 600_000L

        val session = AlarmSessionEntity(
            sessionId = "session_snoozed_nav",
            admissionKey = "tomb_snoozed_nav",
            alarmId = alarm.id,
            originKind = "NORMAL",
            originScheduleKind = "REPEATING",
            generation = alarm.generation,
            revision = 1,
            fireId = "fire_snoozed_nav",
            occurrenceKey = "occ_snoozed_nav",
            canonicalBaseTriggerMs = alarm.nextTriggerTime,
            scheduledTargetEpochMs = alarm.nextTriggerTime,
            sessionState = AlarmSessionState.SNOOZED.name,
            sessionVersion = 1L,
            snoozeCount = 1,
            refireEpochMs = refireTime,
            createdAtEpochMs = baseWallMs,
            createdElapsedRealtimeMs = baseElapsedMs,
            bootCount = baseBootCount,
            updatedAtEpochMs = baseWallMs,
            absoluteDeadlineEpochMs = baseWallMs + 18_000_000L,
            configurationSnapshotJson = """{"kind":"normal","alarmId":1,"scheduledTargetEpochMs":1700000000000,"autoSilenceMinutes":10,"quickAutoSilenceMinutes":10}"""
        )
        insertSnoozedSessionWithWitnesses(
            session,
            AlarmAdmissionTombstoneEntity(
                admissionKey = "tomb_snoozed_nav",
                alarmId = alarm.id,
                sessionId = "session_snoozed_nav",
                occurrenceKey = "occ_snoozed_nav",
                createdAtEpochMs = baseWallMs,
                horizonEpochMs = baseWallMs + 86_400_000L
            )
        )

        val shadowAmBefore = shadowOf(context.getSystemService(AlarmManager::class.java))
        assertNull("Precondition: AlarmManager must have no pending alarms before canonical schedule", shadowAmBefore.nextScheduledAlarm)

        SnoozeCountdownReceiver.schedule(
            context = context,
            startAtMillis = baseWallMs,
            endAtMillis = refireTime,
            sessionId = session.sessionId,
            sessionVersion = session.sessionVersion,
            isCanonical = true
        )

        val nm = context.getSystemService(NotificationManager::class.java)
        val shadowNm = shadowOf(nm)
        val notification = shadowNm.getNotification(SnoozeCountdownReceiver.NOTIFICATION_ID)
        assertNotNull(notification)

        val contentIntent = notification.contentIntent
        assertNotNull("Snooze countdown notification must have contentIntent", contentIntent)

        val shadowPi = shadowOf(contentIntent)
        val intent = shadowPi.savedIntent
        assertEquals("Navigation intent must target AlarmFiringActivity", AlarmFiringActivity::class.java.name, intent.component?.className)
        assertEquals("session_snoozed_nav", intent.getStringExtra(AlarmFireDismissContract.EXTRA_CANONICAL_SESSION_ID))
        assertEquals(AlarmSessionState.SNOOZED.name, intent.getStringExtra(AlarmService.EXTRA_ALARM_STATE))

        // Also verify AlarmManager was NOT given periodic wakeup in canonical mode
        val shadowAm = shadowOf(context.getSystemService(AlarmManager::class.java))
        assertNull("Canonical snooze countdown must not register periodic AlarmManager wakeups", shadowAm.nextScheduledAlarm)

        // Cleanup
        SnoozeCountdownReceiver.cancel(context, session.sessionId, session.sessionVersion)
    }

    @Test
    fun testAlarmFullScreenFallbackPostCanonicalIsSilent() = runBlocking {
        val alarm = insertTestAlarm()
        val envelope = AlarmFireDismissContract.CanonicalEnvelope(
            sessionId = "session_fsi_silent",
            sessionVersion = 1L,
            generation = alarm.generation,
            revision = 1,
            occurrenceKey = "occ_fsi_silent",
            ownerLeaseEpoch = baseWallMs,
            leaseWatermark = 1L,
            leaseToken = "token_silent"
        )

        val posted = AlarmFullScreenFallback.postCanonical(
            context = context,
            alarmId = alarm.id,
            scheduledAt = alarm.nextTriggerTime,
            fireId = "fire_fsi_silent",
            hideLabel = false,
            label = "Silent Ringing",
            canonicalEnvelope = envelope,
            alarmState = AlarmSessionState.FIRING.name,
            preNotifyCanonicalVerifier = { true }
        )
        assertTrue("Fallback notification should be posted", posted)

        val nm = context.getSystemService(NotificationManager::class.java)
        val shadowNm = shadowOf(nm)
        val notification = shadowNm.getNotification(AlarmService.NOTIFICATION_ID)
        assertNotNull(notification)
        assertNull("Canonical FIRING fallback notification must not have notification sound", notification.sound)
    }

    @Test
    fun testSnoozeCountdownStaleVersionCancellationAndStaleUpdateRejected() = runBlocking {
        val alarm = insertTestAlarm()
        val refireTime = baseWallMs + 600_000L
        val sessionV2 = AlarmSessionEntity(
            sessionId = "session_version_guard",
            admissionKey = "tomb_version_guard",
            alarmId = alarm.id,
            originKind = "NORMAL",
            originScheduleKind = "REPEATING",
            generation = alarm.generation,
            revision = 1,
            fireId = "fire_version_guard",
            occurrenceKey = "occ_version_guard",
            canonicalBaseTriggerMs = alarm.nextTriggerTime,
            scheduledTargetEpochMs = alarm.nextTriggerTime,
            sessionState = AlarmSessionState.SNOOZED.name,
            sessionVersion = 2L,
            snoozeCount = 1,
            refireEpochMs = refireTime,
            createdAtEpochMs = baseWallMs,
            createdElapsedRealtimeMs = baseElapsedMs,
            bootCount = baseBootCount,
            updatedAtEpochMs = baseWallMs,
            absoluteDeadlineEpochMs = baseWallMs + 18_000_000L,
            configurationSnapshotJson = """{"kind":"normal","alarmId":1,"scheduledTargetEpochMs":1700000000000,"autoSilenceMinutes":10,"quickAutoSilenceMinutes":10}"""
        )
        insertSnoozedSessionWithWitnesses(
            sessionV2,
            AlarmAdmissionTombstoneEntity(
                admissionKey = "tomb_version_guard",
                alarmId = alarm.id,
                sessionId = "session_version_guard",
                occurrenceKey = "occ_version_guard",
                createdAtEpochMs = baseWallMs,
                horizonEpochMs = baseWallMs + 86_400_000L
            )
        )

        SnoozeCountdownReceiver.schedule(
            context = context,
            startAtMillis = baseWallMs,
            endAtMillis = refireTime,
            sessionId = sessionV2.sessionId,
            sessionVersion = sessionV2.sessionVersion,
            isCanonical = true
        )

        val nm = context.getSystemService(NotificationManager::class.java)
        val shadowNm = shadowOf(nm)
        assertNotNull("Notification must be posted", shadowNm.getNotification(SnoozeCountdownReceiver.NOTIFICATION_ID))

        // Stale older version (v1) cancel MUST NOT clear v2 projection
        SnoozeCountdownReceiver.cancel(context, targetSessionId = sessionV2.sessionId, targetSessionVersion = 1L)
        assertNotNull("Stale older version cancel must be rejected; notification preserved", shadowNm.getNotification(SnoozeCountdownReceiver.NOTIFICATION_ID))

        // Version 0L (invalid version) cancel MUST NOT clear v2 projection
        SnoozeCountdownReceiver.cancel(context, targetSessionId = sessionV2.sessionId, targetSessionVersion = 0L)
        assertNotNull("Version 0L cancel must be rejected; notification preserved", shadowNm.getNotification(SnoozeCountdownReceiver.NOTIFICATION_ID))

        // Future version (v3) cancel MUST NOT clear v2 projection
        SnoozeCountdownReceiver.cancel(context, targetSessionId = sessionV2.sessionId, targetSessionVersion = 3L)
        assertNotNull("Future version cancel must be rejected; notification preserved", shadowNm.getNotification(SnoozeCountdownReceiver.NOTIFICATION_ID))

        // Legitimate current version (v2) cancel cleanly clears notification
        SnoozeCountdownReceiver.cancel(context, targetSessionId = sessionV2.sessionId, targetSessionVersion = 2L)
        assertNull("Matching version cancel must remove notification", shadowNm.getNotification(SnoozeCountdownReceiver.NOTIFICATION_ID))
    }

    @Test
    fun testSnoozeCountdownUnifiesToDurableRoomSessionDeadline() = runBlocking {
        val alarm = insertTestAlarm()
        val persistentRefireTime = baseWallMs + 900_000L
        val persistentStartTime = baseWallMs + 100_000L

        val sessionV1 = AlarmSessionEntity(
            sessionId = "session_durable_deadline",
            admissionKey = "tomb_durable_deadline",
            alarmId = alarm.id,
            originKind = "NORMAL",
            originScheduleKind = "REPEATING",
            generation = alarm.generation,
            revision = 1,
            fireId = "fire_durable_deadline",
            occurrenceKey = "occ_durable_deadline",
            canonicalBaseTriggerMs = alarm.nextTriggerTime,
            scheduledTargetEpochMs = alarm.nextTriggerTime,
            sessionState = AlarmSessionState.SNOOZED.name,
            sessionVersion = 1L,
            snoozeCount = 1,
            refireEpochMs = persistentRefireTime,
            createdAtEpochMs = baseWallMs,
            createdElapsedRealtimeMs = baseElapsedMs,
            bootCount = baseBootCount,
            updatedAtEpochMs = persistentStartTime,
            absoluteDeadlineEpochMs = baseWallMs + 18_000_000L,
            configurationSnapshotJson = """{"kind":"normal","alarmId":1,"scheduledTargetEpochMs":1700000000000,"autoSilenceMinutes":10,"quickAutoSilenceMinutes":10}"""
        )
        insertSnoozedSessionWithWitnesses(
            sessionV1,
            AlarmAdmissionTombstoneEntity(
                admissionKey = "tomb_durable_deadline",
                alarmId = alarm.id,
                sessionId = "session_durable_deadline",
                occurrenceKey = "occ_durable_deadline",
                createdAtEpochMs = baseWallMs,
                horizonEpochMs = baseWallMs + 86_400_000L
            )
        )

        // Caller passes transient times (e.g. startAt = baseWallMs, endAt = baseWallMs + 300_000L)
        SnoozeCountdownReceiver.schedule(
            context = context,
            startAtMillis = baseWallMs,
            endAtMillis = baseWallMs + 300_000L,
            sessionId = sessionV1.sessionId,
            sessionVersion = sessionV1.sessionVersion,
            isCanonical = true
        )

        val nm = context.getSystemService(NotificationManager::class.java)
        val shadowNm = shadowOf(nm)
        val notification = shadowNm.getNotification(SnoozeCountdownReceiver.NOTIFICATION_ID)
        assertNotNull("Notification must be posted", notification)

        // Notification 'when' time MUST match durable Room session refire deadline (persistentRefireTime), not caller transient endAt
        assertEquals("Snooze countdown notification must unify to durable Room session deadline", persistentRefireTime, notification.`when`)

        // Cleanup
        SnoozeCountdownReceiver.cancel(context, sessionV1.sessionId, sessionV1.sessionVersion)
    }

    @Test
    fun testSkipNextReceiverCanonicalMissingAttributesRejected() = runBlocking {
        val alarm = insertTestAlarm()
        val receiver = SkipNextReceiver()
        receiver.testEntryPoint = appEntryPoint
        receiver.testScope = this

        // Canonical Intent missing EXTRA_RESTORE_EPOCH
        val incompleteIntent = Intent(context, SkipNextReceiver::class.java).apply {
            data = android.net.Uri.parse("acx://skip_alarm/${alarm.id}/${alarm.nextTriggerTime}?gen=${alarm.generation}&rev=${alarm.revision}")
            putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarm.id)
            putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, alarm.nextTriggerTime)
            putExtra(SkipNextReceiver.EXTRA_BASE_TRIGGER_TIME, alarm.nextTriggerTime)
            putExtra(SkipNextReceiver.EXTRA_GENERATION, alarm.generation)
            putExtra(SkipNextReceiver.EXTRA_REVISION, alarm.revision)
            // EXTRA_RESTORE_EPOCH intentionally omitted
        }

        receiver.onReceive(context, incompleteIntent)
        val alarmAfter = alarmRepository.getById(alarm.id)
        assertNotNull(alarmAfter)
        assertEquals("Incomplete canonical skip must be rejected; trigger time unchanged", alarm.nextTriggerTime, alarmAfter!!.nextTriggerTime)
    }

    @Test
    fun testSkipNextReceiverRejectsWhenOriginEpochFenceIsUnknown() = runBlocking {
        val alarm = insertTestAlarm()

        // Clear schedule_authority_meta so origin restore epoch is unknown (null)
        db.openHelper.writableDatabase.execSQL("DELETE FROM schedule_authority_meta")
        db.openHelper.writableDatabase.execSQL("DELETE FROM schedule_authority WHERE alarmId = ?", arrayOf(alarm.id))

        val receiver = SkipNextReceiver()
        receiver.testEntryPoint = appEntryPoint
        receiver.testScope = this

        val intentWithEpoch = Intent(context, SkipNextReceiver::class.java).apply {
            data = android.net.Uri.parse("acx://skip_alarm/${alarm.id}/${alarm.nextTriggerTime}?gen=${alarm.generation}&rev=${alarm.revision}&epoch=7")
            putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarm.id)
            putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, alarm.nextTriggerTime)
            putExtra(SkipNextReceiver.EXTRA_BASE_TRIGGER_TIME, alarm.nextTriggerTime)
            putExtra(SkipNextReceiver.EXTRA_GENERATION, alarm.generation)
            putExtra(SkipNextReceiver.EXTRA_REVISION, alarm.revision)
            putExtra(SkipNextReceiver.EXTRA_RESTORE_EPOCH, 7L)
        }

        receiver.onReceive(context, intentWithEpoch)
        val alarmAfter = alarmRepository.getById(alarm.id)
        assertNotNull(alarmAfter)
        assertEquals("Skip must fail closed when origin epoch fence is unknown (null); trigger time unchanged", alarm.nextTriggerTime, alarmAfter!!.nextTriggerTime)
    }

    @Test
    fun testF65NullOrZeroIdentityRejectedWhenActive() = runBlocking {
        val alarm = insertTestAlarm()
        val refireTime = baseWallMs + 600_000L
        val session = AlarmSessionEntity(
            sessionId = "session_f65_identity",
            admissionKey = "tomb_f65_identity",
            alarmId = alarm.id,
            originKind = "NORMAL",
            originScheduleKind = "REPEATING",
            generation = alarm.generation,
            revision = 1,
            fireId = "fire_f65_identity",
            occurrenceKey = "occ_f65_identity",
            canonicalBaseTriggerMs = alarm.nextTriggerTime,
            scheduledTargetEpochMs = alarm.nextTriggerTime,
            sessionState = AlarmSessionState.SNOOZED.name,
            sessionVersion = 1L,
            snoozeCount = 1,
            refireEpochMs = refireTime,
            createdAtEpochMs = baseWallMs,
            createdElapsedRealtimeMs = baseElapsedMs,
            bootCount = baseBootCount,
            updatedAtEpochMs = baseWallMs,
            absoluteDeadlineEpochMs = baseWallMs + 18_000_000L,
            configurationSnapshotJson = """{"kind":"normal","alarmId":1,"scheduledTargetEpochMs":1700000000000,"autoSilenceMinutes":10,"quickAutoSilenceMinutes":10}"""
        )
        insertSnoozedSessionWithWitnesses(
            session,
            AlarmAdmissionTombstoneEntity(
                admissionKey = "tomb_f65_identity",
                alarmId = alarm.id,
                sessionId = "session_f65_identity",
                occurrenceKey = "occ_f65_identity",
                createdAtEpochMs = baseWallMs,
                horizonEpochMs = baseWallMs + 86_400_000L
            )
        )

        val nm = context.getSystemService(NotificationManager::class.java)
        val shadowNm = shadowOf(nm)

        // 1. Schedule with null ID / 0L version -> REJECTED (no notification posted)
        SnoozeCountdownReceiver.schedule(
            context = context,
            startAtMillis = baseWallMs,
            endAtMillis = refireTime,
            sessionId = null,
            sessionVersion = 0L,
            isCanonical = true
        )
        assertNull("Schedule with null ID/0L version must be rejected when Active", shadowNm.getNotification(SnoozeCountdownReceiver.NOTIFICATION_ID))

        // 2. Schedule with valid identity -> POSTED
        SnoozeCountdownReceiver.schedule(
            context = context,
            startAtMillis = baseWallMs,
            endAtMillis = refireTime,
            sessionId = session.sessionId,
            sessionVersion = session.sessionVersion,
            isCanonical = true
        )
        assertNotNull("Valid schedule must post notification", shadowNm.getNotification(SnoozeCountdownReceiver.NOTIFICATION_ID))

        // 3. Cancel with null ID / 0L version while active FG exists -> REJECTED (notification preserved)
        SnoozeCountdownReceiver.cancel(context, targetSessionId = null, targetSessionVersion = 0L)
        assertNotNull("Cancel with null ID/0L version must be rejected when Active session exists", shadowNm.getNotification(SnoozeCountdownReceiver.NOTIFICATION_ID))

        // 4. Cancel with matching identity -> Succeeded
        SnoozeCountdownReceiver.cancel(context, targetSessionId = session.sessionId, targetSessionVersion = session.sessionVersion)
        assertNull("Valid cancel removes notification", shadowNm.getNotification(SnoozeCountdownReceiver.NOTIFICATION_ID))
    }

    @Test
    fun testF65BlockedByUnknownOrQuarantineProhibitsNotificationAndPrefsChanges() = runBlocking {
        val mockBridge = mockk<AlarmSessionRuntimeBridge>(relaxed = true)
        coEvery { mockBridge.isBridgeActive() } returns true
        coEvery { mockBridge.projectForegroundOwnerReadOnly(any(), any(), any(), any()) } returns
            LifoForegroundElectionResult.BlockedByUnknownOrQuarantine("CORRUPT_SESSION_IDENTITY_OR_SEQUENCE")

        SnoozeCountdownReceiver.testCanonicalBridgeProvider = { mockBridge }

        val nm = context.getSystemService(NotificationManager::class.java)
        val shadowNm = shadowOf(nm)

        SnoozeCountdownReceiver.schedule(
            context = context,
            startAtMillis = baseWallMs,
            endAtMillis = baseWallMs + 600_000L,
            sessionId = "session_unknown_test",
            sessionVersion = 1L,
            isCanonical = true
        )

        assertNull("Unknown/Quarantine election must prohibit notification posting", shadowNm.getNotification(SnoozeCountdownReceiver.NOTIFICATION_ID))
    }
}
