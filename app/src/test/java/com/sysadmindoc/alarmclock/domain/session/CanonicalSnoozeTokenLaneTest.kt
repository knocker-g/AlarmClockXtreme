package com.sysadmindoc.alarmclock.domain.session

import android.app.AlarmManager
import android.app.Application
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.sysadmindoc.alarmclock.data.backup.RestoreJournalCoordinator
import com.sysadmindoc.alarmclock.data.local.AlarmDatabase
import com.sysadmindoc.alarmclock.data.local.DurableOperationIntentDao
import com.sysadmindoc.alarmclock.data.local.IssuedOccurrenceDao
import com.sysadmindoc.alarmclock.data.local.entity.AlarmIncidentEvent
import com.sysadmindoc.alarmclock.data.local.entity.DurableOperationIntent
import com.sysadmindoc.alarmclock.data.local.entity.IssuedOccurrence
import com.sysadmindoc.alarmclock.data.local.entity.ScheduleAuthorityMeta
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.data.model.AlarmOccurrenceId
import com.sysadmindoc.alarmclock.data.preferences.AppSettings
import com.sysadmindoc.alarmclock.data.preferences.PreferencesManager
import com.sysadmindoc.alarmclock.data.repository.AlarmIncidentRepository
import com.sysadmindoc.alarmclock.data.repository.AlarmRepository
import com.sysadmindoc.alarmclock.data.repository.AlarmSessionRepository
import com.sysadmindoc.alarmclock.data.repository.HolidayRepository
import com.sysadmindoc.alarmclock.data.repository.WeatherRepository
import com.sysadmindoc.alarmclock.domain.AlarmScheduler
import com.sysadmindoc.alarmclock.domain.CanonicalSnoozeArmOutcome
import com.sysadmindoc.alarmclock.domain.CanonicalSnoozeCancelOutcome
import com.sysadmindoc.alarmclock.domain.CanonicalSnoozeScheduleRequest
import com.sysadmindoc.alarmclock.domain.CrossIdentitySafety
import com.sysadmindoc.alarmclock.domain.NextAlarmCalculator
import com.sysadmindoc.alarmclock.domain.OccurrenceLineageDescriptor
import com.sysadmindoc.alarmclock.domain.PendingIntentIdentityComparator
import com.sysadmindoc.alarmclock.domain.PendingIntentIdentityDescriptor
import com.sysadmindoc.alarmclock.domain.PendingIntentOperationType
import com.sysadmindoc.alarmclock.domain.ProductionSchedulingRoute
import com.sysadmindoc.alarmclock.domain.ProductionSchedulingRouteAuthority
import com.sysadmindoc.alarmclock.receiver.AlarmReceiver
import com.sysadmindoc.alarmclock.service.AlarmFireDismissContract
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.runBlocking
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
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager
import java.io.File
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class CanonicalSnoozeTokenLaneTest {

    private lateinit var context: Context
    private lateinit var db: AlarmDatabase
    private lateinit var alarmRepo: AlarmRepository
    private lateinit var sessionRepo: AlarmSessionRepository
    private lateinit var issuedDao: IssuedOccurrenceDao
    private lateinit var durableDao: DurableOperationIntentDao
    private lateinit var transitionEngine: AlarmSessionTransitionEngine
    private lateinit var inactiveAuthority: SessionRuntimeBridgeAuthority
    private lateinit var activeAuthority: SessionRuntimeBridgeAuthority
    private lateinit var inactiveBridge: AlarmSessionRuntimeBridge
    private lateinit var activeBridge: AlarmSessionRuntimeBridge
    private lateinit var scheduler: AlarmScheduler

    private val calculator: NextAlarmCalculator = mockk(relaxed = true)
    private val preferencesManager: PreferencesManager = mockk(relaxed = true)
    private val holidayRepository: HolidayRepository = mockk(relaxed = true)
    private val alarmIncidentRepository: AlarmIncidentRepository = mockk(relaxed = true)
    private val weatherRepository: WeatherRepository = mockk(relaxed = true)

    private val baseWallMs = 1_800_000_000_000L
    private val baseElapsedMs = 500_000L
    private val baseBootCount = 5L

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        File(context.filesDir, RestoreJournalCoordinator.JOURNAL_FILENAME).delete()
        File(context.filesDir, "${RestoreJournalCoordinator.JOURNAL_FILENAME}.bak").delete()

        mockkStatic(androidx.work.WorkManager::class)
        val mockWorkManager = mockk<androidx.work.WorkManager>(relaxed = true)
        every { androidx.work.WorkManager.getInstance(any<Context>()) } returns mockWorkManager

        db = Room.inMemoryDatabaseBuilder(context, AlarmDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        alarmRepo = AlarmRepository(
            dao = db.alarmDao(),
            groupDao = db.alarmGroupDao(),
            database = db
        )
        sessionRepo = AlarmSessionRepository(db.alarmSessionDao())
        issuedDao = db.issuedOccurrenceDao()
        durableDao = db.durableOperationIntentDao()
        transitionEngine = AlarmSessionTransitionEngine(sessionRepo)

        inactiveAuthority = SessionRuntimeBridgeAuthority()
        activeAuthority = SessionRuntimeBridgeAuthority.createTestActiveAuthority()

        inactiveBridge = AlarmSessionRuntimeBridge(
            authority = inactiveAuthority,
            repository = sessionRepo,
            transitionEngine = transitionEngine,
            inactiveAdapter = AlarmSessionInactiveAdapter,
            issuedOccurrenceDao = issuedDao,
            durableOperationIntentDao = durableDao
        )
        activeBridge = AlarmSessionRuntimeBridge(
            authority = activeAuthority,
            repository = sessionRepo,
            transitionEngine = transitionEngine,
            inactiveAdapter = AlarmSessionInactiveAdapter,
            issuedOccurrenceDao = issuedDao,
            durableOperationIntentDao = durableDao
        )

        every { preferencesManager.getCachedSettings() } returns AppSettings(showAlarmClockIcon = false)
        coEvery { preferencesManager.getCurrentSettings() } returns AppSettings(showAlarmClockIcon = false)

        scheduler = AlarmScheduler(
            context = context,
            repository = alarmRepo,
            calculator = calculator,
            preferencesManager = preferencesManager,
            holidayRepository = holidayRepository,
            alarmIncidentRepository = alarmIncidentRepository,
            weatherRepository = weatherRepository,
            routeAuthority = ProductionSchedulingRouteAuthority()
        )
    }

    @After
    fun tearDown() {
        unmockkStatic(androidx.work.WorkManager::class)
        scheduler.testAlarmManager = null
        db.close()
    }

    private fun shadowAlarmManager(): ShadowAlarmManager =
        shadowOf(context.getSystemService(Context.ALARM_SERVICE) as AlarmManager)

    private suspend fun insertNormalAlarm(
        id: Long = 101L,
        generation: Int = 1,
        revision: Int = 1,
        nextTriggerTime: Long = baseWallMs + 3_600_000L,
        repeating: Boolean = true,
        enabled: Boolean = true,
        restoreEpoch: Long = 7L
    ): Alarm {
        db.scheduleAuthorityDao().insertMeta(
            ScheduleAuthorityMeta(
                id = 1,
                restoreEpoch = restoreEpoch,
                bootstrapState = "INITIALIZED"
            )
        )
        val alarm = Alarm(
            id = id,
            hour = 7,
            minute = 0,
            repeatDays = if (repeating) java.time.DayOfWeek.values().toSet() else emptySet(),
            scheduleKind = if (repeating) Alarm.SCHEDULE_KIND_REPEATING else Alarm.SCHEDULE_KIND_ONE_TIME,
            kind = Alarm.KIND_NORMAL,
            isEnabled = enabled,
            nextTriggerTime = nextTriggerTime,
            generation = generation,
            revision = revision,
            snoozeDurationMinutes = 10,
            maxSnoozeCount = 3,
            wakeConfirmEnabled = false
        )
        db.alarmDao().insert(alarm)
        return alarm
    }

    private suspend fun admitFiringSession(
        alarm: Alarm,
        scheduledAt: Long = baseWallMs,
        nowMs: Long = baseWallMs + 1_000L
    ): com.sysadmindoc.alarmclock.data.local.entity.AlarmSessionEntity {
        val outcome = activeBridge.onStart(
            BridgeStartRequest(
                alarm = alarm,
                settings = AppSettings(autoSilenceMinutes = 15),
                effectiveNormalAutoSilenceMinutes = 15,
                fireId = AlarmIncidentEvent.fireIdFor(alarm.id, scheduledAt),
                canonicalBaseTriggerMs = scheduledAt,
                scheduledTargetEpochMs = scheduledAt,
                nowWallClockMs = nowMs,
                elapsedRealtimeMs = baseElapsedMs,
                bootCount = baseBootCount,
                incomingExpectedGeneration = alarm.generation
            )
        )
        val canonical = outcome as SessionBridgeOutcome.CanonicalResult
        return (canonical.outcome as SessionTransitionOutcome.Success).session
    }

    @Test
    fun T01_productionOffAuthorityFailsClosedWithZeroDbAndZeroOsSideEffects() = runBlocking {
        val alarm = insertNormalAlarm(id = 201L)
        val firingSession = admitFiringSession(alarm)
        val snoozeAt = baseWallMs + 600_000L
        val snoozeToken = UUID.randomUUID().toString()

        assertFalse(inactiveAuthority.isBridgeActive())
        assertEquals(ProductionSchedulingRoute.LEGACY_ONLY, ProductionSchedulingRouteAuthority().currentRoute)

        val armOutcome = scheduler.scheduleCanonicalSnoozeTokenized(
            bridgeAuthority = inactiveAuthority,
            request = CanonicalSnoozeScheduleRequest(
                sessionId = firingSession.sessionId,
                sessionAdmissionKey = firingSession.admissionKey,
                alarmId = alarm.id,
                snoozeAtMillis = snoozeAt,
                snoozeIssueToken = snoozeToken,
                originalFireId = firingSession.fireId,
                originalScheduledAt = firingSession.canonicalBaseTriggerMs,
                expectedAlarmGeneration = firingSession.generation,
                expectedSessionRevision = firingSession.revision,
                nowMs = baseWallMs + 5_000L
            )
        )
        assertTrue(armOutcome is CanonicalSnoozeArmOutcome.BridgeInactive)

        val cancelOutcome = scheduler.cancelCanonicalSnoozeTokenized(
            bridgeAuthority = inactiveAuthority,
            alarmId = alarm.id,
            snoozeIssueToken = snoozeToken,
            expectedAlarmGeneration = firingSession.generation,
            expectedSessionRevision = firingSession.revision,
            expectedScheduledAt = snoozeAt
        )
        assertTrue(cancelOutcome is CanonicalSnoozeCancelOutcome.BridgeInactive)

        val bridgeSnoozeOutcome = inactiveBridge.onSnooze(
            BridgeSnoozeRequest(
                sessionId = firingSession.sessionId,
                expectedVersion = firingSession.sessionVersion,
                expectedState = firingSession.sessionState,
                expectedAdmissionKey = firingSession.admissionKey,
                expectedGeneration = firingSession.generation,
                expectedRevision = firingSession.revision,
                nowWallClockMs = baseWallMs + 5_000L,
                elapsedRealtimeMs = baseElapsedMs + 5_000L,
                bootCount = baseBootCount,
                targetRefireEpochMs = snoozeAt,
                osRegistrationProof = OsSnoozeRegistrationProof.Proven(
                    armedTriggerEpochMs = snoozeAt,
                    snoozeIssueToken = snoozeToken
                )
            )
        )
        assertTrue(bridgeSnoozeOutcome is SessionBridgeOutcome.InactiveBridge)
        assertNull(issuedDao.getOccurrence(snoozeToken))
        assertNull(durableDao.getIntentByToken(snoozeToken))
        assertEquals(0, shadowAlarmManager().scheduledAlarms.size)
        assertEquals(AlarmSessionState.FIRING.name, sessionRepo.getSessionById(firingSession.sessionId)?.sessionState)
    }

    @Test
    fun T02_canonicalSnoozeTokenizedArmCommitsWitnessArmsDisjointPiAndSettlesIntentOnSnooze() = runBlocking {
        val alarm = insertNormalAlarm(id = 202L, generation = 3, revision = 2, restoreEpoch = 11L)
        val firingSession = admitFiringSession(alarm, scheduledAt = baseWallMs)
        val snoozeAt = baseWallMs + 600_000L
        val snoozeToken = UUID.randomUUID().toString()

        val armOutcome = scheduler.scheduleCanonicalSnoozeTokenized(
            bridgeAuthority = activeAuthority,
            request = CanonicalSnoozeScheduleRequest(
                sessionId = firingSession.sessionId,
                sessionAdmissionKey = firingSession.admissionKey,
                alarmId = alarm.id,
                snoozeAtMillis = snoozeAt,
                snoozeIssueToken = snoozeToken,
                originalFireId = firingSession.fireId,
                originalScheduledAt = firingSession.canonicalBaseTriggerMs,
                expectedAlarmGeneration = firingSession.generation,
                expectedSessionRevision = firingSession.revision,
                nowMs = baseWallMs + 5_000L
            )
        )
        assertTrue("Expected Armed outcome, got $armOutcome", armOutcome is CanonicalSnoozeArmOutcome.Armed)
        val armed = armOutcome as CanonicalSnoozeArmOutcome.Armed
        assertEquals(snoozeToken, armed.snoozeIssueToken)
        assertEquals(snoozeAt, armed.snoozeAtMillis)
        assertEquals(11L, armed.restoreEpoch)
        assertEquals(3, armed.expectedGeneration)
        assertTrue(armed.identitySafety is CrossIdentitySafety.ExactCandidate)

        // Verify PI exists via tokenized lookup and carries exact URI + extras
        val snoozePi = scheduler.lookupTokenizedPendingIntentForCancel(alarm.id, snoozeToken)
        assertNotNull(snoozePi)
        val scheduled = shadowAlarmManager().scheduledAlarms
        assertEquals(1, scheduled.size)
        assertEquals(snoozeAt, scheduled.single().triggerAtTime)

        val piIntent = shadowOf(snoozePi).savedIntent
        assertEquals("alarmclock://alarm/issue?alarmId=${alarm.id}&token=$snoozeToken", piIntent.data?.toString())
        assertEquals(80001, shadowOf(snoozePi).requestCode)
        assertEquals(snoozeToken, piIntent.getStringExtra(AlarmScheduler.EXTRA_ISSUE_TOKEN))
        assertEquals(3, piIntent.getIntExtra(AlarmScheduler.EXTRA_EXPECTED_GENERATION, 0))
        assertEquals(11L, piIntent.getLongExtra(AlarmScheduler.EXTRA_RESTORE_EPOCH, 0L))
        assertEquals(false, piIntent.getBooleanExtra(AlarmScheduler.EXTRA_QUICK_ALARM, true))

        // Verify Pre-OS witness transitioned PREPARED -> ISSUED with activatedAt=null (never breaks Legacy fallback gate)
        val occ = issuedDao.getOccurrence(snoozeToken)!!
        assertEquals(IssuedOccurrence.STATUS_ISSUED, occ.status)
        assertNull("Snooze occurrence MUST keep activatedAt == null", occ.activatedAt)
        assertEquals(0, issuedDao.countActivatedOccurrencesForAlarm(alarm.id))
        assertEquals(firingSession.canonicalBaseTriggerMs, occ.baseTriggerTime)
        assertEquals(3, occ.alarmGeneration)

        val durable = durableDao.getIntentByToken(snoozeToken)!!
        assertEquals("SNOOZE", durable.operationKind)
        assertEquals(DurableOperationIntent.PHASE_PENDING, durable.phase)
        assertEquals(firingSession.sessionId, durable.incarnationId)
        assertEquals(firingSession.admissionKey, durable.expectedOwnerToken)
        assertEquals(firingSession.fireId, durable.originalFireId)
        assertEquals(firingSession.canonicalBaseTriggerMs, durable.originalScheduledAt)
        assertEquals(snoozeAt, durable.candidateSnoozeAt)

        // Bridge SNOOZE transition commits Room SNOOZED and settles DurableOperationIntent -> COMPLETED
        val bridgeSnooze = activeBridge.onSnooze(
            BridgeSnoozeRequest(
                sessionId = firingSession.sessionId,
                expectedVersion = firingSession.sessionVersion,
                expectedState = firingSession.sessionState,
                expectedAdmissionKey = firingSession.admissionKey,
                expectedGeneration = firingSession.generation,
                expectedRevision = firingSession.revision,
                nowWallClockMs = baseWallMs + 6_000L,
                elapsedRealtimeMs = baseElapsedMs + 6_000L,
                bootCount = baseBootCount,
                targetRefireEpochMs = snoozeAt,
                osRegistrationProof = OsSnoozeRegistrationProof.Proven(
                    armedTriggerEpochMs = snoozeAt,
                    snoozeIssueToken = snoozeToken
                )
            )
        )
        assertTrue("Expected CanonicalResult, got $bridgeSnooze", bridgeSnooze is SessionBridgeOutcome.CanonicalResult)
        val success = (bridgeSnooze as SessionBridgeOutcome.CanonicalResult).outcome as SessionTransitionOutcome.Success
        assertEquals(AlarmSessionState.SNOOZED.name, success.session.sessionState)
        assertEquals(snoozeAt, success.session.refireEpochMs)
        assertEquals(DurableOperationIntent.PHASE_COMPLETED, durableDao.getIntentByToken(snoozeToken)?.phase)
    }

    @Test
    fun T03_legacyNormalRAndCanonicalSnoozeSCoexistWithoutCollisionAndCancelSeparately() = runBlocking {
        val nextRepeatingT2 = baseWallMs + 86_400_000L
        val alarm = insertNormalAlarm(id = 203L, generation = 2, revision = 1, nextTriggerTime = nextRepeatingT2, repeating = true)
        every { calculator.calculate(any(), any()) } returns nextRepeatingT2

        // 1. Arm Legacy Normal R on LEGACY_ONLY route (data=null, requestCode=203)
        val legacyOutcome = scheduler.schedule(alarm, requestWidgetUpdate = false)
        assertTrue(legacyOutcome is com.sysadmindoc.alarmclock.domain.ScheduleOutcome.Armed)
        assertEquals(1, shadowAlarmManager().scheduledAlarms.size)

        // 2. Admit canonical FIRING session and arm Canonical Snooze S
        val firingSession = admitFiringSession(alarm, scheduledAt = baseWallMs)
        val snoozeAt = baseWallMs + 600_000L
        val snoozeToken = UUID.randomUUID().toString()
        val snoozeOutcome = scheduler.scheduleCanonicalSnoozeTokenized(
            bridgeAuthority = activeAuthority,
            request = CanonicalSnoozeScheduleRequest(
                sessionId = firingSession.sessionId,
                sessionAdmissionKey = firingSession.admissionKey,
                alarmId = alarm.id,
                snoozeAtMillis = snoozeAt,
                snoozeIssueToken = snoozeToken,
                originalFireId = firingSession.fireId,
                originalScheduledAt = firingSession.canonicalBaseTriggerMs,
                expectedAlarmGeneration = alarm.generation,
                expectedSessionRevision = firingSession.revision,
                nowMs = baseWallMs + 5_000L
            )
        )
        assertTrue(snoozeOutcome is CanonicalSnoozeArmOutcome.Armed)

        // Both R and S coexist simultaneously in AlarmManager!
        val armedAlarms = shadowAlarmManager().scheduledAlarms
        assertEquals("Both Legacy Normal R and Canonical Snooze S must coexist", 2, armedAlarms.size)
        val uris = armedAlarms.map { shadowOf(it.operation).savedIntent.data?.toString() }.toSet()
        assertEquals(setOf(null, "alarmclock://alarm/issue?alarmId=${alarm.id}&token=$snoozeToken"), uris)

        // 3. Cancel ONLY S -> R stays armed and untouched!
        val cancelS = scheduler.cancelCanonicalSnoozeTokenized(
            bridgeAuthority = activeAuthority,
            alarmId = alarm.id,
            snoozeIssueToken = snoozeToken,
            expectedAlarmGeneration = alarm.generation,
            expectedSessionRevision = firingSession.revision,
            expectedScheduledAt = snoozeAt
        )
        assertTrue(cancelS is CanonicalSnoozeCancelOutcome.CancelledAndRevoked)
        assertEquals("Cancelling S must leave Legacy Normal R armed", 1, shadowAlarmManager().scheduledAlarms.size)
        val remainingIntent = shadowOf(shadowAlarmManager().scheduledAlarms.single().operation).savedIntent
        assertNull(remainingIntent.data)
        assertEquals(nextRepeatingT2, remainingIntent.getLongExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, 0L))

        // 4. Re-arm S and deliver BOTH S and R through AlarmReceiver -> both fire independently!
        val snoozeToken2 = UUID.randomUUID().toString()
        val rearmS = scheduler.scheduleCanonicalSnoozeTokenized(
            bridgeAuthority = activeAuthority,
            request = CanonicalSnoozeScheduleRequest(
                sessionId = firingSession.sessionId,
                sessionAdmissionKey = firingSession.admissionKey,
                alarmId = alarm.id,
                snoozeAtMillis = snoozeAt,
                snoozeIssueToken = snoozeToken2,
                originalFireId = firingSession.fireId,
                originalScheduledAt = firingSession.canonicalBaseTriggerMs,
                expectedAlarmGeneration = alarm.generation,
                expectedSessionRevision = firingSession.revision,
                nowMs = baseWallMs + 7_000L
            )
        )
        assertTrue(rearmS is CanonicalSnoozeArmOutcome.Armed)
        val armedAlarms2 = shadowAlarmManager().scheduledAlarms
        assertEquals(2, armedAlarms2.size)

        val appShadow = shadowOf(ApplicationProvider.getApplicationContext<Application>())
        val receiver = AlarmReceiver()
        val intentS = shadowOf(armedAlarms2.first { shadowOf(it.operation).savedIntent.data != null }.operation).savedIntent
        val intentR = shadowOf(armedAlarms2.first { shadowOf(it.operation).savedIntent.data == null }.operation).savedIntent

        receiver.onReceive(context, intentS)
        val serviceS = appShadow.nextStartedService
        assertNotNull(serviceS)
        assertEquals(snoozeToken2, serviceS.getStringExtra(AlarmScheduler.EXTRA_ISSUE_TOKEN))
        assertEquals(snoozeAt, serviceS.getLongExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, 0L))

        receiver.onReceive(context, intentR)
        val serviceR = appShadow.nextStartedService
        assertNotNull(serviceR)
        assertNull(serviceR.getStringExtra(AlarmScheduler.EXTRA_ISSUE_TOKEN))
        assertEquals(nextRepeatingT2, serviceR.getLongExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, 0L))
        assertEquals(0, issuedDao.countActivatedOccurrencesForAlarm(alarm.id))
    }

    @Test
    fun T04_exactTokenCancellationS1VsS2AndOsFailurePreservesUndeterminedState() = runBlocking {
        val alarm = insertNormalAlarm(id = 204L, generation = 1, revision = 1)
        val firingSession = admitFiringSession(alarm, scheduledAt = baseWallMs)
        val s1At = baseWallMs + 300_000L
        val s2At = baseWallMs + 900_000L
        val tokenS1 = UUID.randomUUID().toString()
        val tokenS2 = UUID.randomUUID().toString()

        // Arm S1 canonically
        val armS1 = scheduler.scheduleCanonicalSnoozeTokenized(
            bridgeAuthority = activeAuthority,
            request = CanonicalSnoozeScheduleRequest(
                sessionId = firingSession.sessionId,
                sessionAdmissionKey = firingSession.admissionKey,
                alarmId = alarm.id,
                snoozeAtMillis = s1At,
                snoozeIssueToken = tokenS1,
                originalFireId = firingSession.fireId,
                originalScheduledAt = firingSession.canonicalBaseTriggerMs,
                expectedAlarmGeneration = alarm.generation,
                expectedSessionRevision = firingSession.revision,
                nowMs = baseWallMs + 2_000L
            )
        )
        assertTrue(armS1 is CanonicalSnoozeArmOutcome.Armed)

        // Simulate S1 settled to COMPLETED and a subsequent snooze S2 armed on the same alarmId
        durableDao.updateIntentPhase(tokenS1, DurableOperationIntent.PHASE_COMPLETED)
        val armS2 = scheduler.scheduleCanonicalSnoozeTokenized(
            bridgeAuthority = activeAuthority,
            request = CanonicalSnoozeScheduleRequest(
                sessionId = firingSession.sessionId,
                sessionAdmissionKey = firingSession.admissionKey,
                alarmId = alarm.id,
                snoozeAtMillis = s2At,
                snoozeIssueToken = tokenS2,
                originalFireId = firingSession.fireId,
                originalScheduledAt = firingSession.canonicalBaseTriggerMs,
                expectedAlarmGeneration = alarm.generation,
                expectedSessionRevision = firingSession.revision,
                nowMs = baseWallMs + 4_000L
            )
        )
        assertTrue(armS2 is CanonicalSnoozeArmOutcome.Armed)
        assertNotNull(scheduler.lookupTokenizedPendingIntentForCancel(alarm.id, tokenS1))
        assertNotNull(scheduler.lookupTokenizedPendingIntentForCancel(alarm.id, tokenS2))

        // Cancel ONLY S1 -> S2 remains ISSUED and armed
        val cancelS1 = scheduler.cancelCanonicalSnoozeTokenized(
            bridgeAuthority = activeAuthority,
            alarmId = alarm.id,
            snoozeIssueToken = tokenS1,
            expectedAlarmGeneration = alarm.generation,
            expectedSessionRevision = firingSession.revision,
            expectedScheduledAt = s1At
        )
        assertTrue(cancelS1 is CanonicalSnoozeCancelOutcome.CancelledAndRevoked)
        assertNull(scheduler.lookupTokenizedPendingIntentForCancel(alarm.id, tokenS1))
        assertEquals(IssuedOccurrence.STATUS_REVOKED, issuedDao.getOccurrence(tokenS1)?.status)
        assertNotNull(scheduler.lookupTokenizedPendingIntentForCancel(alarm.id, tokenS2))
        assertEquals(IssuedOccurrence.STATUS_ISSUED, issuedDao.getOccurrence(tokenS2)?.status)

        // OS cancel exception on S2 must preserve undetermined state (NOT REVOKED / NOT ABORTED)
        val cancelS2Failed = scheduler.cancelCanonicalSnoozeTokenized(
            bridgeAuthority = activeAuthority,
            alarmId = alarm.id,
            snoozeIssueToken = tokenS2,
            expectedAlarmGeneration = alarm.generation,
            expectedSessionRevision = firingSession.revision,
            expectedScheduledAt = s2At,
            testOsCancelException = { RuntimeException("OS_CANCEL_IPC_FAILURE") }
        )
        assertTrue(cancelS2Failed is CanonicalSnoozeCancelOutcome.OsCancelUncertain)
        assertEquals(IssuedOccurrence.STATUS_ISSUED, issuedDao.getOccurrence(tokenS2)?.status)
        assertEquals(DurableOperationIntent.PHASE_PENDING, durableDao.getIntentByToken(tokenS2)?.phase)
        assertNotNull(scheduler.lookupTokenizedPendingIntentForCancel(alarm.id, tokenS2))
    }

    @Test
    fun T05_sameGenerationRepeatingOccurrenceIsolationAndIdentityComparatorProof() = runBlocking {
        val t1 = baseWallMs
        val t2 = baseWallMs + 86_400_000L
        val snoozeAt = t1 + 600_000L
        val alarm = insertNormalAlarm(id = 205L, generation = 1, revision = 1, nextTriggerTime = t2, repeating = true)
        val occ1 = AlarmOccurrenceId.fromAlarm(alarm, t1)
        val occ2 = AlarmOccurrenceId.fromAlarm(alarm, t2)
        assertNotEquals(occ1.key, occ2.key)

        val tokenS = UUID.randomUUID().toString()
        val encodedS = PendingIntentIdentityComparator.encodePercentUtf8(tokenS)
        val sDescriptor = PendingIntentIdentityDescriptor(
            operationType = PendingIntentOperationType.BROADCAST,
            creatorPackage = "com.sysadmindoc.alarmclock",
            creatorUserScope = 0,
            targetComponent = "com.sysadmindoc.alarmclock.receiver.AlarmReceiver",
            intentAction = "com.sysadmindoc.alarmclock.ALARM_FIRE",
            intentDataUri = "alarmclock://alarm/issue?alarmId=${alarm.id}&token=$encodedS",
            requestCode = 80001,
            flags = PendingIntent.FLAG_IMMUTABLE
        )
        val legacyDescriptor = PendingIntentIdentityDescriptor(
            operationType = PendingIntentOperationType.BROADCAST,
            creatorPackage = "com.sysadmindoc.alarmclock",
            creatorUserScope = 0,
            targetComponent = "com.sysadmindoc.alarmclock.receiver.AlarmReceiver",
            intentAction = "com.sysadmindoc.alarmclock.ALARM_FIRE",
            intentDataUri = null,
            requestCode = alarm.id.toInt(),
            flags = PendingIntent.FLAG_IMMUTABLE
        )
        val sLineage = OccurrenceLineageDescriptor(
            alarmId = alarm.id,
            scheduledTriggerMillis = snoozeAt,
            generation = 1,
            revision = 1,
            issueToken = tokenS,
            instanceToken = "session:test",
            restoreEpoch = 7L
        )
        val rLineage = OccurrenceLineageDescriptor(
            alarmId = alarm.id,
            scheduledTriggerMillis = t2,
            generation = 1,
            revision = 1,
            issueToken = null,
            instanceToken = "legacy",
            restoreEpoch = 7L
        )

        assertTrue(PendingIntentIdentityComparator.evaluateSafety(sDescriptor, sDescriptor, sLineage, sLineage) is CrossIdentitySafety.ExactCandidate)
        assertTrue(PendingIntentIdentityComparator.evaluateSafety(sDescriptor, legacyDescriptor, sLineage, rLineage) is CrossIdentitySafety.TargetMismatch)
        assertTrue(PendingIntentIdentityComparator.evaluateSafety(legacyDescriptor, legacyDescriptor, rLineage, rLineage) is CrossIdentitySafety.EvidenceIncomplete)
        assertTrue(
            PendingIntentIdentityComparator.evaluateSafety(
                legacyDescriptor,
                legacyDescriptor,
                rLineage.copy(issueToken = "legacy-alias-1"),
                rLineage.copy(issueToken = "legacy-alias-2")
            ) is CrossIdentitySafety.UnsafeAlias
        )
    }

    @Test
    fun T06_preOsWitnessFailClosedGuardsOsFailureRollbackAndPreparedReentryIdempotency() = runBlocking {
        val alarm = insertNormalAlarm(id = 206L, generation = 1, revision = 1)
        val firingSession = admitFiringSession(alarm, scheduledAt = baseWallMs)
        val snoozeAt = baseWallMs + 600_000L

        // 1. Existing unresolved CANCEL intent blocks Pre-OS Snooze witness via DurableIntentTriggers -> ZERO OS registration
        val cancelToken = "legacy-v1-cancel:${alarm.id}:${alarm.generation}:${UUID.randomUUID()}"
        durableDao.insertValidatedIntent(
            DurableOperationIntent(
                operationToken = cancelToken,
                alarmId = alarm.id,
                operationEpoch = baseWallMs + 1_000L,
                incarnationId = firingSession.fireId,
                operationKind = "CANCEL",
                expectedOwnerToken = "gen:${alarm.generation}",
                expectedScheduleRevision = 1L,
                expectedRestoreEpoch = 7L,
                phase = DurableOperationIntent.PHASE_PENDING,
                intentRevision = 1L,
                originalFireId = firingSession.fireId,
                originalScheduledAt = baseWallMs
            )
        )
        val blockedToken = UUID.randomUUID().toString()
        val blockedOutcome = scheduler.scheduleCanonicalSnoozeTokenized(
            bridgeAuthority = activeAuthority,
            request = CanonicalSnoozeScheduleRequest(
                sessionId = firingSession.sessionId,
                sessionAdmissionKey = firingSession.admissionKey,
                alarmId = alarm.id,
                snoozeAtMillis = snoozeAt,
                snoozeIssueToken = blockedToken,
                originalFireId = firingSession.fireId,
                originalScheduledAt = firingSession.canonicalBaseTriggerMs,
                expectedAlarmGeneration = firingSession.generation,
                expectedSessionRevision = firingSession.revision,
                nowMs = baseWallMs + 2_000L
            )
        )
        assertTrue(blockedOutcome is CanonicalSnoozeArmOutcome.WitnessRejected)
        assertNull(issuedDao.getOccurrence(blockedToken))
        assertEquals(0, shadowAlarmManager().scheduledAlarms.size)
        durableDao.updateIntentPhase(cancelToken, DurableOperationIntent.PHASE_ABORTED)

        // 2. OS registration exception marks SET_FAILED + ABORTED and never allows SNOOZED commit
        val mockAm = mockk<AlarmManager>(relaxed = true)
        every { mockAm.canScheduleExactAlarms() } returns true
        every { mockAm.setExactAndAllowWhileIdle(any(), any(), any()) } throws SecurityException("OS_EXACT_DENIED")
        scheduler.testAlarmManager = mockAm

        val failedToken = UUID.randomUUID().toString()
        val osFailOutcome = scheduler.scheduleCanonicalSnoozeTokenized(
            bridgeAuthority = activeAuthority,
            request = CanonicalSnoozeScheduleRequest(
                sessionId = firingSession.sessionId,
                sessionAdmissionKey = firingSession.admissionKey,
                alarmId = alarm.id,
                snoozeAtMillis = snoozeAt,
                snoozeIssueToken = failedToken,
                originalFireId = firingSession.fireId,
                originalScheduledAt = firingSession.canonicalBaseTriggerMs,
                expectedAlarmGeneration = firingSession.generation,
                expectedSessionRevision = firingSession.revision,
                nowMs = baseWallMs + 3_000L
            )
        )
        assertTrue(osFailOutcome is CanonicalSnoozeArmOutcome.PermissionBlocked)
        assertEquals(IssuedOccurrence.STATUS_SET_FAILED, issuedDao.getOccurrence(failedToken)?.status)
        assertEquals(DurableOperationIntent.PHASE_ABORTED, durableDao.getIntentByToken(failedToken)?.phase)

        val rejectedSnooze = activeBridge.onSnooze(
            BridgeSnoozeRequest(
                sessionId = firingSession.sessionId,
                expectedVersion = firingSession.sessionVersion,
                expectedState = firingSession.sessionState,
                expectedAdmissionKey = firingSession.admissionKey,
                expectedGeneration = firingSession.generation,
                expectedRevision = firingSession.revision,
                nowWallClockMs = baseWallMs + 4_000L,
                elapsedRealtimeMs = baseElapsedMs + 4_000L,
                bootCount = baseBootCount,
                targetRefireEpochMs = snoozeAt,
                osRegistrationProof = OsSnoozeRegistrationProof.Proven(
                    armedTriggerEpochMs = snoozeAt,
                    snoozeIssueToken = failedToken
                )
            )
        )
        assertTrue(rejectedSnooze is SessionBridgeOutcome.FailClosedRejected)
        assertEquals(AlarmSessionState.FIRING.name, sessionRepo.getSessionById(firingSession.sessionId)?.sessionState)
        scheduler.testAlarmManager = null

        // 3. Idempotent PREPARED re-entry (simulating recovery retry with identical Pre-OS witness)
        val retryToken = UUID.randomUUID().toString()
        var preOsCrashed = false
        val windowAResult = kotlin.runCatching {
            scheduler.scheduleCanonicalSnoozeTokenized(
                bridgeAuthority = activeAuthority,
                request = CanonicalSnoozeScheduleRequest(
                    sessionId = firingSession.sessionId,
                    sessionAdmissionKey = firingSession.admissionKey,
                    alarmId = alarm.id,
                    snoozeAtMillis = snoozeAt,
                    snoozeIssueToken = retryToken,
                    originalFireId = firingSession.fireId,
                    originalScheduledAt = firingSession.canonicalBaseTriggerMs,
                    expectedAlarmGeneration = firingSession.generation,
                    expectedSessionRevision = firingSession.revision,
                    nowMs = baseWallMs + 5_000L
                ),
                onPreOsRegistrationBarrier = {
                    preOsCrashed = true
                    throw IllegalStateException("SIMULATED_PROCESS_DEATH_WINDOW_A")
                }
            )
        }
        assertTrue(windowAResult.isFailure && preOsCrashed)
        val slotGenBeforeRetry = issuedDao.getSlot(alarm.id)!!.generationId
        assertEquals(IssuedOccurrence.STATUS_PREPARED, issuedDao.getOccurrence(retryToken)?.status)
        assertEquals(DurableOperationIntent.PHASE_PENDING, durableDao.getIntentByToken(retryToken)?.phase)
        assertEquals(0, shadowAlarmManager().scheduledAlarms.size)

        // Mismatched re-entry (different snoozeAt) must fail closed without bumping slot or arming OS
        val mismatchedRetry = scheduler.scheduleCanonicalSnoozeTokenized(
            bridgeAuthority = activeAuthority,
            request = CanonicalSnoozeScheduleRequest(
                sessionId = firingSession.sessionId,
                sessionAdmissionKey = firingSession.admissionKey,
                alarmId = alarm.id,
                snoozeAtMillis = snoozeAt + 60_000L,
                snoozeIssueToken = retryToken,
                originalFireId = firingSession.fireId,
                originalScheduledAt = firingSession.canonicalBaseTriggerMs,
                expectedAlarmGeneration = firingSession.generation,
                expectedSessionRevision = firingSession.revision,
                nowMs = baseWallMs + 6_000L
            )
        )
        assertTrue(mismatchedRetry is CanonicalSnoozeArmOutcome.WitnessRejected)
        assertEquals(0, shadowAlarmManager().scheduledAlarms.size)

        // Exact matching re-entry succeeds idempotently without bumping slot generationId
        val idempotentRetry = scheduler.scheduleCanonicalSnoozeTokenized(
            bridgeAuthority = activeAuthority,
            request = CanonicalSnoozeScheduleRequest(
                sessionId = firingSession.sessionId,
                sessionAdmissionKey = firingSession.admissionKey,
                alarmId = alarm.id,
                snoozeAtMillis = snoozeAt,
                snoozeIssueToken = retryToken,
                originalFireId = firingSession.fireId,
                originalScheduledAt = firingSession.canonicalBaseTriggerMs,
                expectedAlarmGeneration = firingSession.generation,
                expectedSessionRevision = firingSession.revision,
                nowMs = baseWallMs + 6_000L
            )
        )
        assertTrue(idempotentRetry is CanonicalSnoozeArmOutcome.Armed)
        assertEquals(slotGenBeforeRetry, issuedDao.getSlot(alarm.id)!!.generationId)
        assertEquals(IssuedOccurrence.STATUS_ISSUED, issuedDao.getOccurrence(retryToken)?.status)
    }

    @Test
    fun T07_bridgeRejectsConfusedIdentityTokensAndStaleRevokedSnoozeDelivery() = runBlocking {
        val alarm = insertNormalAlarm(id = 207L, generation = 2, revision = 1)
        val firingSession = admitFiringSession(alarm, scheduledAt = baseWallMs)
        val snoozeAt = baseWallMs + 600_000L

        // Forbid snoozeIssueToken == admissionKey or sessionId
        listOf(firingSession.admissionKey, firingSession.sessionId).forEach { confusedToken ->
            val armRejected = scheduler.scheduleCanonicalSnoozeTokenized(
                bridgeAuthority = activeAuthority,
                request = CanonicalSnoozeScheduleRequest(
                    sessionId = firingSession.sessionId,
                    sessionAdmissionKey = firingSession.admissionKey,
                    alarmId = alarm.id,
                    snoozeAtMillis = snoozeAt,
                    snoozeIssueToken = confusedToken,
                    originalFireId = firingSession.fireId,
                    originalScheduledAt = firingSession.canonicalBaseTriggerMs,
                    expectedAlarmGeneration = firingSession.generation,
                    expectedSessionRevision = firingSession.revision,
                    nowMs = baseWallMs + 5_000L
                )
            )
            assertTrue("Scheduler must reject confused token $confusedToken", armRejected is CanonicalSnoozeArmOutcome.WitnessRejected)

            val bridgeRejected = activeBridge.onSnooze(
                BridgeSnoozeRequest(
                    sessionId = firingSession.sessionId,
                    expectedVersion = firingSession.sessionVersion,
                    expectedState = firingSession.sessionState,
                    expectedAdmissionKey = firingSession.admissionKey,
                    expectedGeneration = firingSession.generation,
                    expectedRevision = firingSession.revision,
                    nowWallClockMs = baseWallMs + 5_000L,
                    elapsedRealtimeMs = baseElapsedMs + 5_000L,
                    bootCount = baseBootCount,
                    targetRefireEpochMs = snoozeAt,
                    osRegistrationProof = OsSnoozeRegistrationProof.Proven(
                        armedTriggerEpochMs = snoozeAt,
                        snoozeIssueToken = confusedToken
                    )
                )
            )
            assertTrue("Bridge must reject confused token $confusedToken", bridgeRejected is SessionBridgeOutcome.FailClosedRejected)
        }

        // Arm valid snooze, commit SNOOZED, then revoke token and prove onSnoozeRefire & onStart reject it without admitting new session
        val validToken = UUID.randomUUID().toString()
        assertTrue(
            scheduler.scheduleCanonicalSnoozeTokenized(
                bridgeAuthority = activeAuthority,
                request = CanonicalSnoozeScheduleRequest(
                    sessionId = firingSession.sessionId,
                    sessionAdmissionKey = firingSession.admissionKey,
                    alarmId = alarm.id,
                    snoozeAtMillis = snoozeAt,
                    snoozeIssueToken = validToken,
                    originalFireId = firingSession.fireId,
                    originalScheduledAt = firingSession.canonicalBaseTriggerMs,
                    expectedAlarmGeneration = firingSession.generation,
                    expectedSessionRevision = firingSession.revision,
                    nowMs = baseWallMs + 5_000L
                )
            ) is CanonicalSnoozeArmOutcome.Armed
        )
        assertTrue(
            activeBridge.onSnooze(
                BridgeSnoozeRequest(
                    sessionId = firingSession.sessionId,
                    expectedVersion = firingSession.sessionVersion,
                    expectedState = firingSession.sessionState,
                    expectedAdmissionKey = firingSession.admissionKey,
                    expectedGeneration = firingSession.generation,
                    expectedRevision = firingSession.revision,
                    nowWallClockMs = baseWallMs + 6_000L,
                    elapsedRealtimeMs = baseElapsedMs + 6_000L,
                    bootCount = baseBootCount,
                    targetRefireEpochMs = snoozeAt,
                    osRegistrationProof = OsSnoozeRegistrationProof.Proven(snoozeAt, validToken)
                )
            ) is SessionBridgeOutcome.CanonicalResult
        )
        assertTrue(
            scheduler.cancelCanonicalSnoozeTokenized(
                bridgeAuthority = activeAuthority,
                alarmId = alarm.id,
                snoozeIssueToken = validToken,
                expectedAlarmGeneration = alarm.generation,
                expectedSessionRevision = firingSession.revision,
                expectedScheduledAt = snoozeAt
            ) is CanonicalSnoozeCancelOutcome.CancelledAndRevoked
        )

        val staleRefire = activeBridge.onSnoozeRefire(
            BridgeSnoozeRefireRequest(
                alarmId = alarm.id,
                scheduledAtEpochMs = snoozeAt,
                expectedGeneration = alarm.generation,
                nowWallClockMs = snoozeAt,
                elapsedRealtimeMs = baseElapsedMs + 600_000L,
                bootCount = baseBootCount,
                incomingIssueToken = validToken
            )
        )
        assertTrue("Revoked snooze token must fail closed on refire", staleRefire is SessionBridgeOutcome.FailClosedRejected)

        val staleStart = activeBridge.onStart(
            BridgeStartRequest(
                alarm = alarm,
                settings = AppSettings(),
                fireId = AlarmIncidentEvent.fireIdFor(alarm.id, snoozeAt),
                canonicalBaseTriggerMs = snoozeAt,
                scheduledTargetEpochMs = snoozeAt,
                nowWallClockMs = snoozeAt,
                elapsedRealtimeMs = baseElapsedMs + 600_000L,
                bootCount = baseBootCount,
                incomingExpectedGeneration = alarm.generation,
                incomingIssueToken = validToken
            )
        )
        assertTrue("Revoked snooze token must never admit fresh session on onStart", staleStart is SessionBridgeOutcome.FailClosedRejected)
        assertEquals(1, sessionRepo.getActiveSessionsForAlarm(alarm.id).size)
    }

    @Test
    fun T08_alarmReceiverPropagatesIssueTokenAndWindowAReproducesCleanly() = runBlocking {
        val alarm = insertNormalAlarm(id = 208L, generation = 4, revision = 1)
        val firingSession = admitFiringSession(alarm, scheduledAt = baseWallMs)
        val snoozeAt = baseWallMs + 600_000L
        val snoozeToken = UUID.randomUUID().toString()

        val pi = scheduler.createTokenizedPendingIntent(
            alarmId = alarm.id,
            triggerTime = snoozeAt,
            fireId = AlarmIncidentEvent.fireIdFor(alarm.id, snoozeAt),
            issueToken = snoozeToken,
            restoreEpoch = 7L,
            expectedGeneration = 4
        )
        val deliveredBroadcast = shadowOf(pi).savedIntent

        val appShadow = shadowOf(ApplicationProvider.getApplicationContext<Application>())
        AlarmReceiver().onReceive(context, deliveredBroadcast)
        val startedServiceIntent = appShadow.nextStartedService
        assertNotNull(startedServiceIntent)
        assertEquals(snoozeToken, startedServiceIntent.getStringExtra(AlarmScheduler.EXTRA_ISSUE_TOKEN))
        assertEquals(4, startedServiceIntent.getIntExtra(AlarmScheduler.EXTRA_EXPECTED_GENERATION, 0))
        assertEquals(7L, startedServiceIntent.getLongExtra(AlarmScheduler.EXTRA_RESTORE_EPOCH, 0L))
        assertEquals(false, startedServiceIntent.getBooleanExtra(AlarmScheduler.EXTRA_QUICK_ALARM, true))

        val legacyContractIntent = AlarmFireDismissContract.startServiceIntent(
            context = context,
            alarmId = alarm.id,
            scheduledAt = baseWallMs,
            expectedGeneration = 4
        )
        assertFalse(legacyContractIntent.hasExtra(AlarmScheduler.EXTRA_ISSUE_TOKEN))

        // Verify Window A state isolation: Legacy Normal R armed, Window A crash leaves FIRING + PREPARED + PENDING without touching R
        scheduler.createTokenizedPendingIntent(alarm.id, snoozeAt, "unused", UUID.randomUUID().toString())
        val legacyPiIntent = Intent(context, AlarmReceiver::class.java).apply {
            action = "com.sysadmindoc.alarmclock.ALARM_FIRE"
            putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarm.id)
            putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, baseWallMs + 86_400_000L)
        }
        val legacyPi = PendingIntent.getBroadcast(
            context,
            alarm.id.toInt(),
            legacyPiIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        (context.getSystemService(Context.ALARM_SERVICE) as AlarmManager)
            .setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, baseWallMs + 86_400_000L, legacyPi)

        val windowAToken = UUID.randomUUID().toString()
        val windowA = kotlin.runCatching {
            scheduler.scheduleCanonicalSnoozeTokenized(
                bridgeAuthority = activeAuthority,
                request = CanonicalSnoozeScheduleRequest(
                    sessionId = firingSession.sessionId,
                    sessionAdmissionKey = firingSession.admissionKey,
                    alarmId = alarm.id,
                    snoozeAtMillis = snoozeAt,
                    snoozeIssueToken = windowAToken,
                    originalFireId = firingSession.fireId,
                    originalScheduledAt = firingSession.canonicalBaseTriggerMs,
                    expectedAlarmGeneration = firingSession.generation,
                    expectedSessionRevision = firingSession.revision,
                    nowMs = baseWallMs + 5_000L
                ),
                onPreOsRegistrationBarrier = { throw IllegalStateException("PROCESS_DEATH_WINDOW_A") }
            )
        }
        assertTrue(windowA.isFailure)
        assertEquals(IssuedOccurrence.STATUS_PREPARED, issuedDao.getOccurrence(windowAToken)?.status)
        assertEquals(DurableOperationIntent.PHASE_PENDING, durableDao.getIntentByToken(windowAToken)?.phase)
        assertEquals(AlarmSessionState.FIRING.name, sessionRepo.getSessionById(firingSession.sessionId)?.sessionState)
        assertNull(scheduler.lookupTokenizedPendingIntentForCancel(alarm.id, windowAToken))
        assertNotNull(
            PendingIntent.getBroadcast(
                context,
                alarm.id.toInt(),
                Intent(context, AlarmReceiver::class.java).apply { action = "com.sysadmindoc.alarmclock.ALARM_FIRE" },
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
            )
        )
    }

    @Test
    fun C01_osSetSuccessThenIssuedCasFailurePerformsExactCancellationAndRevokesWitness() = runBlocking {
        val alarm = insertNormalAlarm(id = 209L, generation = 3, revision = 1, restoreEpoch = 9L)
        val firingSession = admitFiringSession(alarm, scheduledAt = baseWallMs)
        val snoozeAt = baseWallMs + 600_000L
        val snoozeToken = UUID.randomUUID().toString()

        val outcome = scheduler.scheduleCanonicalSnoozeTokenized(
            bridgeAuthority = activeAuthority,
            request = CanonicalSnoozeScheduleRequest(
                sessionId = firingSession.sessionId,
                sessionAdmissionKey = firingSession.admissionKey,
                alarmId = alarm.id,
                snoozeAtMillis = snoozeAt,
                snoozeIssueToken = snoozeToken,
                originalFireId = firingSession.fireId,
                originalScheduledAt = firingSession.canonicalBaseTriggerMs,
                expectedAlarmGeneration = firingSession.generation,
                expectedSessionRevision = firingSession.revision,
                nowMs = baseWallMs + 5_000L
            ),
            testIssuedCasOverride = { 0 }
        )

        assertTrue("Expected CompensationCancelled, got $outcome", outcome is CanonicalSnoozeArmOutcome.CompensationCancelled)
        assertNull(scheduler.lookupTokenizedPendingIntentForCancel(alarm.id, snoozeToken))
        assertEquals(0, shadowAlarmManager().scheduledAlarms.size)
        assertEquals(IssuedOccurrence.STATUS_REVOKED, issuedDao.getOccurrence(snoozeToken)?.status)
        assertEquals(DurableOperationIntent.PHASE_ABORTED, durableDao.getIntentByToken(snoozeToken)?.phase)

        val bridgeSnooze = activeBridge.onSnooze(
            BridgeSnoozeRequest(
                sessionId = firingSession.sessionId,
                expectedVersion = firingSession.sessionVersion,
                expectedState = firingSession.sessionState,
                expectedAdmissionKey = firingSession.admissionKey,
                expectedGeneration = firingSession.generation,
                expectedRevision = firingSession.revision,
                nowWallClockMs = baseWallMs + 6_000L,
                elapsedRealtimeMs = baseElapsedMs + 6_000L,
                bootCount = baseBootCount,
                targetRefireEpochMs = snoozeAt,
                osRegistrationProof = OsSnoozeRegistrationProof.Proven(
                    armedTriggerEpochMs = snoozeAt,
                    snoozeIssueToken = snoozeToken
                )
            )
        )
        assertTrue(bridgeSnooze is SessionBridgeOutcome.FailClosedRejected)
    }

    @Test
    fun C02_osSetSuccessThenIssuedCasFailureWithOsCancelExceptionPreservesRecoverableWitness() = runBlocking {
        val alarm = insertNormalAlarm(id = 210L, generation = 2, revision = 1, restoreEpoch = 10L)
        val firingSession = admitFiringSession(alarm, scheduledAt = baseWallMs)
        val snoozeAt = baseWallMs + 600_000L
        val snoozeToken = UUID.randomUUID().toString()

        val outcome = scheduler.scheduleCanonicalSnoozeTokenized(
            bridgeAuthority = activeAuthority,
            request = CanonicalSnoozeScheduleRequest(
                sessionId = firingSession.sessionId,
                sessionAdmissionKey = firingSession.admissionKey,
                alarmId = alarm.id,
                snoozeAtMillis = snoozeAt,
                snoozeIssueToken = snoozeToken,
                originalFireId = firingSession.fireId,
                originalScheduledAt = firingSession.canonicalBaseTriggerMs,
                expectedAlarmGeneration = firingSession.generation,
                expectedSessionRevision = firingSession.revision,
                nowMs = baseWallMs + 5_000L
            ),
            testIssuedCasOverride = { 0 },
            testOsCancelException = { IllegalStateException("OS_CANCEL_IPC_FAILED") }
        )

        assertTrue("Expected CompensationUncertain, got $outcome", outcome is CanonicalSnoozeArmOutcome.CompensationUncertain)
        val uncertain = outcome as CanonicalSnoozeArmOutcome.CompensationUncertain
        assertEquals(snoozeToken, uncertain.snoozeIssueToken)
        assertTrue(uncertain.cause is IllegalStateException)

        // OS PI remains present AND persistent witness stays recoverable (PREPARED + PENDING + provenance)
        assertNotNull(scheduler.lookupTokenizedPendingIntentForCancel(alarm.id, snoozeToken))
        assertEquals(1, shadowAlarmManager().scheduledAlarms.size)
        val occ = issuedDao.getOccurrence(snoozeToken)!!
        assertEquals(IssuedOccurrence.STATUS_PREPARED, occ.status)
        assertEquals(firingSession.admissionKey, occ.authorityInstanceToken)
        assertEquals(DurableOperationIntent.PHASE_PENDING, durableDao.getIntentByToken(snoozeToken)?.phase)

        // Subsequent recovery retry via cancelCanonicalSnoozeTokenized succeeds cleanly
        val recovered = scheduler.cancelCanonicalSnoozeTokenized(
            bridgeAuthority = activeAuthority,
            alarmId = alarm.id,
            snoozeIssueToken = snoozeToken,
            expectedAlarmGeneration = firingSession.generation,
            expectedSessionRevision = firingSession.revision,
            expectedScheduledAt = snoozeAt
        )
        assertTrue("Expected CancelledAndRevoked on recovery, got $recovered", recovered is CanonicalSnoozeCancelOutcome.CancelledAndRevoked)
        assertNull(scheduler.lookupTokenizedPendingIntentForCancel(alarm.id, snoozeToken))
        assertEquals(IssuedOccurrence.STATUS_REVOKED, issuedDao.getOccurrence(snoozeToken)?.status)
        assertEquals(DurableOperationIntent.PHASE_ABORTED, durableDao.getIntentByToken(snoozeToken)?.phase)
    }

    @Test
    fun C03_cancelRejectsMissingOrMismatchedAuthorityProvenanceWithZeroOsCancellation() = runBlocking {
        val alarm = insertNormalAlarm(id = 211L, generation = 3, revision = 1, restoreEpoch = 12L)
        val firingSession = admitFiringSession(alarm, scheduledAt = baseWallMs)
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager

        // Case A: authorityInstanceToken=null AND expectedOwnerToken=null (even with incarnationId set)
        val tokenA = UUID.randomUUID().toString()
        val triggerA = baseWallMs + 300_000L
        issuedDao.insertOccurrence(
            IssuedOccurrence(
                issueToken = tokenA,
                alarmId = alarm.id,
                scheduledAt = triggerA,
                fireId = AlarmIncidentEvent.fireIdFor(alarm.id, triggerA),
                generationId = 2L,
                status = IssuedOccurrence.STATUS_ISSUED,
                activatedAt = null,
                baseTriggerTime = baseWallMs,
                alarmGeneration = alarm.generation,
                authorityInstanceToken = null,
                restoreEpoch = 12L,
                scheduleRevision = firingSession.revision.toLong()
            )
        )
        durableDao.insertValidatedIntent(
            DurableOperationIntent(
                operationToken = tokenA,
                alarmId = alarm.id,
                operationEpoch = baseWallMs + 1_000L,
                incarnationId = firingSession.sessionId,
                operationKind = "SNOOZE",
                expectedOwnerToken = null,
                expectedScheduleRevision = firingSession.revision.toLong(),
                expectedRestoreEpoch = 12L,
                phase = DurableOperationIntent.PHASE_PENDING,
                intentRevision = 1L,
                originalFireId = firingSession.fireId,
                originalScheduledAt = baseWallMs,
                candidateSnoozeAt = triggerA
            )
        )
        am.setExactAndAllowWhileIdle(
            AlarmManager.RTC_WAKEUP,
            triggerA,
            scheduler.createTokenizedPendingIntent(alarm.id, triggerA, "fA", tokenA, 12L, alarm.generation)
        )

        // Case B: authorityInstanceToken=null AND no DurableOperationIntent
        val tokenB = UUID.randomUUID().toString()
        val triggerB = baseWallMs + 600_000L
        issuedDao.insertOccurrence(
            IssuedOccurrence(
                issueToken = tokenB,
                alarmId = alarm.id,
                scheduledAt = triggerB,
                fireId = AlarmIncidentEvent.fireIdFor(alarm.id, triggerB),
                generationId = 3L,
                status = IssuedOccurrence.STATUS_ISSUED,
                activatedAt = null,
                baseTriggerTime = baseWallMs,
                alarmGeneration = alarm.generation,
                authorityInstanceToken = "   ",
                restoreEpoch = 12L,
                scheduleRevision = firingSession.revision.toLong()
            )
        )
        am.setExactAndAllowWhileIdle(
            AlarmManager.RTC_WAKEUP,
            triggerB,
            scheduler.createTokenizedPendingIntent(alarm.id, triggerB, "fB", tokenB, 12L, alarm.generation)
        )

        // Case C: authorityInstanceToken != expectedOwnerToken
        val tokenC = UUID.randomUUID().toString()
        val triggerC = baseWallMs + 900_000L
        issuedDao.insertOccurrence(
            IssuedOccurrence(
                issueToken = tokenC,
                alarmId = alarm.id,
                scheduledAt = triggerC,
                fireId = AlarmIncidentEvent.fireIdFor(alarm.id, triggerC),
                generationId = 4L,
                status = IssuedOccurrence.STATUS_ISSUED,
                activatedAt = null,
                baseTriggerTime = baseWallMs,
                alarmGeneration = alarm.generation,
                authorityInstanceToken = "owner-A",
                restoreEpoch = 12L,
                scheduleRevision = firingSession.revision.toLong()
            )
        )
        durableDao.updateIntentPhase(tokenA, DurableOperationIntent.PHASE_COMPLETED)
        durableDao.insertValidatedIntent(
            DurableOperationIntent(
                operationToken = tokenC,
                alarmId = alarm.id,
                operationEpoch = baseWallMs + 2_000L,
                incarnationId = firingSession.sessionId,
                operationKind = "SNOOZE",
                expectedOwnerToken = "owner-B",
                expectedScheduleRevision = firingSession.revision.toLong(),
                expectedRestoreEpoch = 12L,
                phase = DurableOperationIntent.PHASE_PENDING,
                intentRevision = 1L,
                originalFireId = firingSession.fireId,
                originalScheduledAt = baseWallMs,
                candidateSnoozeAt = triggerC
            )
        )
        am.setExactAndAllowWhileIdle(
            AlarmManager.RTC_WAKEUP,
            triggerC,
            scheduler.createTokenizedPendingIntent(alarm.id, triggerC, "fC", tokenC, 12L, alarm.generation)
        )

        val cancelA = scheduler.cancelCanonicalSnoozeTokenized(
            bridgeAuthority = activeAuthority,
            alarmId = alarm.id,
            snoozeIssueToken = tokenA,
            expectedAlarmGeneration = alarm.generation,
            expectedSessionRevision = firingSession.revision,
            expectedScheduledAt = triggerA
        )
        val cancelB = scheduler.cancelCanonicalSnoozeTokenized(
            bridgeAuthority = activeAuthority,
            alarmId = alarm.id,
            snoozeIssueToken = tokenB,
            expectedAlarmGeneration = alarm.generation,
            expectedSessionRevision = firingSession.revision,
            expectedScheduledAt = triggerB
        )
        val cancelC = scheduler.cancelCanonicalSnoozeTokenized(
            bridgeAuthority = activeAuthority,
            alarmId = alarm.id,
            snoozeIssueToken = tokenC,
            expectedAlarmGeneration = alarm.generation,
            expectedSessionRevision = firingSession.revision,
            expectedScheduledAt = triggerC
        )

        assertTrue("Missing provenance with intent must reject, got $cancelA", cancelA is CanonicalSnoozeCancelOutcome.Rejected)
        assertTrue("Blank provenance without intent must reject, got $cancelB", cancelB is CanonicalSnoozeCancelOutcome.Rejected)
        assertTrue("Mismatched provenance must reject, got $cancelC", cancelC is CanonicalSnoozeCancelOutcome.Rejected)

        // ZERO OS cancellations occurred; all 3 PIs and DB rows stay untouched
        assertEquals(3, shadowAlarmManager().scheduledAlarms.size)
        assertNotNull(scheduler.lookupTokenizedPendingIntentForCancel(alarm.id, tokenA))
        assertNotNull(scheduler.lookupTokenizedPendingIntentForCancel(alarm.id, tokenB))
        assertNotNull(scheduler.lookupTokenizedPendingIntentForCancel(alarm.id, tokenC))
        assertEquals(IssuedOccurrence.STATUS_ISSUED, issuedDao.getOccurrence(tokenA)?.status)
        assertEquals(IssuedOccurrence.STATUS_ISSUED, issuedDao.getOccurrence(tokenB)?.status)
        assertEquals(IssuedOccurrence.STATUS_ISSUED, issuedDao.getOccurrence(tokenC)?.status)
    }

    @Test
    fun C04_legitimatePersistedProvenanceCancelsCleanly() = runBlocking {
        val alarm = insertNormalAlarm(id = 212L, generation = 5, revision = 2, restoreEpoch = 15L)
        val firingSession = admitFiringSession(alarm, scheduledAt = baseWallMs)
        val snoozeAt = baseWallMs + 600_000L
        val validToken = UUID.randomUUID().toString()

        val armed = scheduler.scheduleCanonicalSnoozeTokenized(
            bridgeAuthority = activeAuthority,
            request = CanonicalSnoozeScheduleRequest(
                sessionId = firingSession.sessionId,
                sessionAdmissionKey = firingSession.admissionKey,
                alarmId = alarm.id,
                snoozeAtMillis = snoozeAt,
                snoozeIssueToken = validToken,
                originalFireId = firingSession.fireId,
                originalScheduledAt = firingSession.canonicalBaseTriggerMs,
                expectedAlarmGeneration = firingSession.generation,
                expectedSessionRevision = firingSession.revision,
                nowMs = baseWallMs + 3_000L
            )
        )
        assertTrue(armed is CanonicalSnoozeArmOutcome.Armed)

        val cancelled = scheduler.cancelCanonicalSnoozeTokenized(
            bridgeAuthority = activeAuthority,
            alarmId = alarm.id,
            snoozeIssueToken = validToken,
            expectedAlarmGeneration = alarm.generation,
            expectedSessionRevision = firingSession.revision,
            expectedScheduledAt = snoozeAt
        )
        assertTrue("Expected CancelledAndRevoked, got $cancelled", cancelled is CanonicalSnoozeCancelOutcome.CancelledAndRevoked)
        assertNull(scheduler.lookupTokenizedPendingIntentForCancel(alarm.id, validToken))
        assertEquals(0, shadowAlarmManager().scheduledAlarms.size)
        assertEquals(IssuedOccurrence.STATUS_REVOKED, issuedDao.getOccurrence(validToken)?.status)
        assertEquals(DurableOperationIntent.PHASE_ABORTED, durableDao.getIntentByToken(validToken)?.phase)
    }

    @Test
    fun C05_compensationAfterIssuedCasFailurePreservesLegacyRAndSiblingS2OnSameAlarmId() = runBlocking {
        val nextRepeatingT2 = baseWallMs + 86_400_000L
        val alarm = insertNormalAlarm(id = 213L, generation = 2, revision = 1, nextTriggerTime = nextRepeatingT2, repeating = true)
        every { calculator.calculate(any(), any()) } returns nextRepeatingT2

        // 1. Arm Legacy Normal R
        assertTrue(scheduler.schedule(alarm, requestWidgetUpdate = false) is com.sysadmindoc.alarmclock.domain.ScheduleOutcome.Armed)

        // 2. Admit firing session and arm valid sibling Snooze S2 (settled intent so S1 can proceed)
        val firingSession = admitFiringSession(alarm, scheduledAt = baseWallMs)
        val s2At = baseWallMs + 900_000L
        val tokenS2 = UUID.randomUUID().toString()
        val armS2 = scheduler.scheduleCanonicalSnoozeTokenized(
            bridgeAuthority = activeAuthority,
            request = CanonicalSnoozeScheduleRequest(
                sessionId = firingSession.sessionId,
                sessionAdmissionKey = firingSession.admissionKey,
                alarmId = alarm.id,
                snoozeAtMillis = s2At,
                snoozeIssueToken = tokenS2,
                originalFireId = firingSession.fireId,
                originalScheduledAt = firingSession.canonicalBaseTriggerMs,
                expectedAlarmGeneration = alarm.generation,
                expectedSessionRevision = firingSession.revision,
                nowMs = baseWallMs + 2_000L
            )
        )
        assertTrue(armS2 is CanonicalSnoozeArmOutcome.Armed)
        durableDao.updateIntentPhase(tokenS2, DurableOperationIntent.PHASE_COMPLETED)

        // 3. Arm S1 which succeeds on OS then hits ISSUED CAS failure -> exact compensation cancels ONLY S1
        val s1At = baseWallMs + 300_000L
        val tokenS1 = UUID.randomUUID().toString()
        val compS1 = scheduler.scheduleCanonicalSnoozeTokenized(
            bridgeAuthority = activeAuthority,
            request = CanonicalSnoozeScheduleRequest(
                sessionId = firingSession.sessionId,
                sessionAdmissionKey = firingSession.admissionKey,
                alarmId = alarm.id,
                snoozeAtMillis = s1At,
                snoozeIssueToken = tokenS1,
                originalFireId = firingSession.fireId,
                originalScheduledAt = firingSession.canonicalBaseTriggerMs,
                expectedAlarmGeneration = alarm.generation,
                expectedSessionRevision = firingSession.revision,
                nowMs = baseWallMs + 4_000L
            ),
            testIssuedCasOverride = { 0 }
        )
        assertTrue(compS1 is CanonicalSnoozeArmOutcome.CompensationCancelled)
        assertNull(scheduler.lookupTokenizedPendingIntentForCancel(alarm.id, tokenS1))

        // Legacy R AND Sibling S2 both remain armed and untouched
        assertEquals(2, shadowAlarmManager().scheduledAlarms.size)
        assertNotNull(scheduler.lookupTokenizedPendingIntentForCancel(alarm.id, tokenS2))
        assertEquals(IssuedOccurrence.STATUS_ISSUED, issuedDao.getOccurrence(tokenS2)?.status)
        val legacyPi = PendingIntent.getBroadcast(
            context,
            alarm.id.toInt(),
            Intent(context, AlarmReceiver::class.java).apply { action = "com.sysadmindoc.alarmclock.ALARM_FIRE" },
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )
        assertNotNull(legacyPi)
    }

    @Test
    fun C06_cancellationExceptionPropagatesFromCompensationAndCancelWithoutBeingSwallowed() = runBlocking {
        val alarm = insertNormalAlarm(id = 214L, generation = 3, revision = 1, restoreEpoch = 8L)
        val firingSession = admitFiringSession(alarm, scheduledAt = baseWallMs)
        val snoozeAt = baseWallMs + 600_000L

        // Subcase A: CancellationException during compensation after ISSUED CAS failure
        val tokenA = UUID.randomUUID().toString()
        var thrownInCompensation: kotlinx.coroutines.CancellationException? = null
        try {
            scheduler.scheduleCanonicalSnoozeTokenized(
                bridgeAuthority = activeAuthority,
                request = CanonicalSnoozeScheduleRequest(
                    sessionId = firingSession.sessionId,
                    sessionAdmissionKey = firingSession.admissionKey,
                    alarmId = alarm.id,
                    snoozeAtMillis = snoozeAt,
                    snoozeIssueToken = tokenA,
                    originalFireId = firingSession.fireId,
                    originalScheduledAt = firingSession.canonicalBaseTriggerMs,
                    expectedAlarmGeneration = firingSession.generation,
                    expectedSessionRevision = firingSession.revision,
                    nowMs = baseWallMs + 2_000L
                ),
                testIssuedCasOverride = { 0 },
                testOsCancelException = {
                    kotlinx.coroutines.CancellationException("COROUTINE_CANCELLED_IN_COMPENSATION")
                }
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            thrownInCompensation = e
        }
        assertNotNull("CancellationException must propagate from compensation", thrownInCompensation)
        assertEquals("COROUTINE_CANCELLED_IN_COMPENSATION", thrownInCompensation?.message)
        assertEquals(IssuedOccurrence.STATUS_PREPARED, issuedDao.getOccurrence(tokenA)?.status)
        assertEquals(DurableOperationIntent.PHASE_PENDING, durableDao.getIntentByToken(tokenA)?.phase)

        // Subcase B: CancellationException during cancelCanonicalSnoozeTokenized directly
        durableDao.updateIntentPhase(tokenA, DurableOperationIntent.PHASE_COMPLETED)
        val tokenB = UUID.randomUUID().toString()
        assertTrue(
            scheduler.scheduleCanonicalSnoozeTokenized(
                bridgeAuthority = activeAuthority,
                request = CanonicalSnoozeScheduleRequest(
                    sessionId = firingSession.sessionId,
                    sessionAdmissionKey = firingSession.admissionKey,
                    alarmId = alarm.id,
                    snoozeAtMillis = snoozeAt + 60_000L,
                    snoozeIssueToken = tokenB,
                    originalFireId = firingSession.fireId,
                    originalScheduledAt = firingSession.canonicalBaseTriggerMs,
                    expectedAlarmGeneration = firingSession.generation,
                    expectedSessionRevision = firingSession.revision,
                    nowMs = baseWallMs + 4_000L
                )
            ) is CanonicalSnoozeArmOutcome.Armed
        )

        var thrownInCancel: kotlinx.coroutines.CancellationException? = null
        try {
            scheduler.cancelCanonicalSnoozeTokenized(
                bridgeAuthority = activeAuthority,
                alarmId = alarm.id,
                snoozeIssueToken = tokenB,
                expectedAlarmGeneration = firingSession.generation,
                expectedSessionRevision = firingSession.revision,
                expectedScheduledAt = snoozeAt + 60_000L,
                testOsCancelException = {
                    kotlinx.coroutines.CancellationException("COROUTINE_CANCELLED_IN_CANCEL")
                }
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            thrownInCancel = e
        }
        assertNotNull("CancellationException must propagate from cancelCanonicalSnoozeTokenized", thrownInCancel)
        assertEquals("COROUTINE_CANCELLED_IN_CANCEL", thrownInCancel?.message)
        assertEquals(IssuedOccurrence.STATUS_ISSUED, issuedDao.getOccurrence(tokenB)?.status)
        assertEquals(DurableOperationIntent.PHASE_PENDING, durableDao.getIntentByToken(tokenB)?.phase)
    }
}
