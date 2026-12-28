package com.sysadmindoc.alarmclock.domain

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.sysadmindoc.alarmclock.data.local.AlarmDatabase
import com.sysadmindoc.alarmclock.data.local.DurableOperationIntentDao
import com.sysadmindoc.alarmclock.data.local.LocalEvidenceReadResult
import com.sysadmindoc.alarmclock.data.local.LocalIncarnationEvidenceReader
import com.sysadmindoc.alarmclock.data.local.ScheduleAuthorityDao
import com.sysadmindoc.alarmclock.data.local.entity.DurableOperationIntent
import com.sysadmindoc.alarmclock.data.local.entity.ScheduleAuthority
import com.sysadmindoc.alarmclock.data.local.entity.ScheduleAuthorityMeta
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.data.preferences.AppSettings
import com.sysadmindoc.alarmclock.data.preferences.PreferencesManager
import com.sysadmindoc.alarmclock.data.repository.AlarmRepository
import com.sysadmindoc.alarmclock.service.AlarmService
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class ScheduleAuthorityPreflightAssessorTest {

    private lateinit var context: Context
    private lateinit var database: AlarmDatabase
    private lateinit var authorityDao: ScheduleAuthorityDao
    private lateinit var durableIntentDao: DurableOperationIntentDao
    private lateinit var alarmRepository: AlarmRepository
    private lateinit var localReader: LocalIncarnationEvidenceReader
    private lateinit var preferencesManager: PreferencesManager
    private lateinit var assessor: ScheduleAuthorityPreflightAssessor

    private val testAlarm = Alarm(
        id = 42L,
        hour = 7,
        minute = 30,
        label = "Preflight Test Alarm",
        isEnabled = true,
        nextTriggerTime = 1000L
    )

    private val testMeta = ScheduleAuthorityMeta(id = 1, restoreEpoch = 100L, bootstrapState = "ENFORCED")

    private val readyAuthority = ScheduleAuthority(
        alarmId = 42L,
        instanceToken = "token-verified-42",
        definitionRevision = ScheduleAuthorityBootstrapAdapter.computeDefinitionRevision(testAlarm),
        scheduleRevision = 1L,
        lifecycle = "LIVE",
        desiredOperation = "SET",
        desiredTriggerMillis = 2000L,
        reconcileState = "SETTLED",
        restoreEpoch = 100L,
        actionKey = "act-42"
    )

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        database = Room.inMemoryDatabaseBuilder(context, AlarmDatabase::class.java)
            .allowMainThreadQueries()
            .addCallback(AlarmDatabase.DATABASE_CALLBACK)
            .build()
        authorityDao = database.scheduleAuthorityDao()
        durableIntentDao = database.durableOperationIntentDao()
        alarmRepository = mockk()
        localReader = mockk()
        preferencesManager = mockk()

        AlarmService.activeAlarm.set(null)

        coEvery { preferencesManager.getCurrentSettings() } returns AppSettings()
        coEvery { preferencesManager.hasSettingsReadError } returns false
        coEvery { localReader.readLocalEvidence() } returns LocalEvidenceReadResult.Success(
            localState = MarkerState.PRESENT_VALID,
            localId = "token-verified-42",
            localCompletion = CompletionState.COMPLETE
        )

        assessor = ScheduleAuthorityPreflightAssessor(
            alarmRepository = alarmRepository,
            authorityDao = authorityDao,
            durableIntentDao = durableIntentDao,
            localReader = localReader,
            preferencesManager = preferencesManager,
            exceptionDao = database.scheduleExceptionDao(),
            scheduleAuthorityOwnerProvider = null, // Nullable provider represents legacy bypasses reachable
            context = context,
            database = database,
            holidayRepository = mockk(relaxed = true)
        )
    }

    @After
    fun tearDown() {
        AlarmService.activeAlarm.set(null)
        database.close()
    }

    @Test
    fun `one missing Authority is classified as UNKNOWN and blocks cutover`() = runBlocking {
        coEvery { alarmRepository.getAll() } returns listOf(testAlarm)
        authorityDao.insertMeta(testMeta)

        val report = assessor.assessCutoverReadiness()

        assertEquals(1, report.enabledAlarmCount)
        assertEquals(1, report.unknownCount)
        assertEquals(AlarmCohortClassification.UNKNOWN, report.classifications[42L])
        assertFalse("Cutover MUST be false when an enabled alarm is UNKNOWN", report.cutoverReady)
        assertTrue(report.blockerReasons.contains(ScheduleAuthorityPreflightAssessor.BLOCKER_UNEXPOSED_AUTHORITY))
    }

    @Test
    fun `one quarantined Authority is classified as QUARANTINED and blocks cutover`() = runBlocking {
        coEvery { alarmRepository.getAll() } returns listOf(testAlarm)
        authorityDao.insertMeta(testMeta)
        authorityDao.insertAuthority(readyAuthority.copy(reconcileState = "QUARANTINE"))

        val report = assessor.assessCutoverReadiness()

        assertEquals(1, report.quarantinedCount)
        assertEquals(AlarmCohortClassification.QUARANTINED, report.classifications[42L])
        assertFalse("Cutover MUST be false when an enabled alarm is QUARANTINED", report.cutoverReady)
    }

    @Test
    fun `RECONCILING Authority causes QUARANTINED classification and PENDING_RECONCILING blocker`() = runBlocking {
        coEvery { alarmRepository.getAll() } returns listOf(testAlarm)
        authorityDao.insertMeta(testMeta)
        authorityDao.insertAuthority(readyAuthority.copy(reconcileState = "RECONCILING"))

        val report = assessor.assessCutoverReadiness()

        assertEquals(1, report.quarantinedCount)
        assertEquals(AlarmCohortClassification.QUARANTINED, report.classifications[42L])
        assertTrue(report.blockerReasons.contains(ScheduleAuthorityPreflightAssessor.BLOCKER_PENDING_RECONCILIATION))
        assertFalse("Cutover MUST be false when authority is RECONCILING", report.cutoverReady)
    }

    @Test
    fun `persisted FIRING session is classified as ACTIVE_SESSION_OWNED and blocks cutover`() = runBlocking {
        coEvery { alarmRepository.getAll() } returns listOf(testAlarm)
        authorityDao.insertMeta(testMeta)
        authorityDao.insertAuthority(readyAuthority)

        val firingSettings = AppSettings(
            activeAlarmId = 42L,
            activeAlarmScheduledAt = 1000L,
            activeAlarmFireId = "fire-42-1000",
            activeAlarmFiredAt = System.currentTimeMillis(),
            activeAlarmState = "FIRING"
        )
        coEvery { preferencesManager.getCurrentSettings() } returns firingSettings

        val report = assessor.assessCutoverReadiness()

        assertEquals(1, report.activeSessionCount)
        assertEquals(AlarmCohortClassification.ACTIVE_SESSION_OWNED, report.classifications[42L])
        assertTrue(report.blockerReasons.contains(ScheduleAuthorityPreflightAssessor.BLOCKER_ACTIVE_SESSION_PROTECTED))
        assertFalse("Cutover MUST be false when active FIRING session exists", report.cutoverReady)
    }

    @Test
    fun `persisted SNOOZED session is classified as ACTIVE_SESSION_OWNED and blocks cutover`() = runBlocking {
        coEvery { alarmRepository.getAll() } returns listOf(testAlarm)
        authorityDao.insertMeta(testMeta)
        authorityDao.insertAuthority(readyAuthority)

        val snoozedSettings = AppSettings(
            activeAlarmId = 42L,
            activeAlarmScheduledAt = 1000L,
            activeAlarmFireId = "fire-42-1000",
            activeAlarmFiredAt = System.currentTimeMillis(),
            activeAlarmState = "SNOOZED",
            activeAlarmRefireAt = System.currentTimeMillis() + 600_000L
        )
        coEvery { preferencesManager.getCurrentSettings() } returns snoozedSettings

        val report = assessor.assessCutoverReadiness()

        assertEquals(1, report.activeSessionCount)
        assertEquals(AlarmCohortClassification.ACTIVE_SESSION_OWNED, report.classifications[42L])
        assertTrue(report.blockerReasons.contains(ScheduleAuthorityPreflightAssessor.BLOCKER_ACTIVE_SESSION_PROTECTED))
        assertFalse("Cutover MUST be false when active SNOOZED session exists", report.cutoverReady)
    }

    @Test
    fun `unresolved DurableOperationIntent causes QUARANTINED classification`() = runBlocking {
        coEvery { alarmRepository.getAll() } returns listOf(testAlarm)
        authorityDao.insertMeta(testMeta)
        authorityDao.insertAuthority(readyAuthority)

        val pendingIntent = DurableOperationIntent(
            operationToken = "intent-42-1",
            alarmId = 42L,
            operationEpoch = 100L,
            incarnationId = "token-verified-42",
            operationKind = "SET",
            expectedOwnerToken = "token-verified-42",
            expectedScheduleRevision = 1L,
            expectedRestoreEpoch = 100L,
            phase = "PENDING",
            intentRevision = 1L,
            originalFireId = "fire-42",
            originalScheduledAt = 2000L,
            candidateSnoozeAt = null
        )
        durableIntentDao.insertValidatedIntent(pendingIntent)

        val report = assessor.assessCutoverReadiness()

        assertEquals(1, report.quarantinedCount)
        assertEquals(AlarmCohortClassification.QUARANTINED, report.classifications[42L])
        assertTrue(report.blockerReasons.contains(ScheduleAuthorityPreflightAssessor.BLOCKER_UNRESOLVED_DURABLE_INTENT))
        assertFalse("Cutover MUST be false when unresolved DurableIntent exists", report.cutoverReady)
    }

    @Test
    fun `unsupported policy smartAlarmEnabled causes QUARANTINED classification`() = runBlocking {
        val smartAlarm = testAlarm.copy(smartAlarmEnabled = true)
        coEvery { alarmRepository.getAll() } returns listOf(smartAlarm)
        authorityDao.insertMeta(testMeta)
        authorityDao.insertAuthority(readyAuthority)

        val report = assessor.assessCutoverReadiness()

        assertEquals(1, report.quarantinedCount)
        assertEquals(AlarmCohortClassification.QUARANTINED, report.classifications[42L])
        assertTrue(report.blockerReasons.contains(ScheduleAuthorityPreflightAssessor.BLOCKER_UNSUPPORTED_SCHEDULING_POLICY))
        assertFalse("Cutover MUST be false when alarm uses unsupported smartAlarm policy", report.cutoverReady)
    }

    @Test
    fun `Hue alone does not block an alarm`() = runBlocking {
        coEvery { alarmRepository.getAll() } returns listOf(testAlarm.copy(hueEnabled = true))
        authorityDao.insertMeta(testMeta)
        authorityDao.insertAuthority(readyAuthority.copy(definitionRevision = ScheduleAuthorityBootstrapAdapter.computeDefinitionRevision(testAlarm.copy(hueEnabled = true))))

        val report = assessor.assessCutoverReadiness()

        assertEquals(AlarmCohortClassification.OWNER_READY, report.classifications[42L])
        assertFalse(report.blockerReasons.contains(ScheduleAuthorityPreflightAssessor.BLOCKER_UNSUPPORTED_SCHEDULING_POLICY))
    }

    /** Rows written with the alarm itself carry their own token; the Owner schedules them without the marker. */
    @Test
    fun `row created with the alarm is ready although no local marker exists`() = runBlocking {
        coEvery { localReader.readLocalEvidence() } returns LocalEvidenceReadResult.Success(MarkerState.ABSENT, null, CompletionState.UNKNOWN)
        coEvery { alarmRepository.getAll() } returns listOf(testAlarm)
        authorityDao.insertMeta(testMeta)
        authorityDao.insertAuthority(readyAuthority.copy(instanceToken = "auth_42_gen_1_0f8fad5b-d9cb-469f-a165-70867728950e"))

        val report = assessor.assessCutoverReadiness()

        assertEquals(AlarmCohortClassification.OWNER_READY, report.classifications[42L])
        assertFalse(report.cutoverReady)
    }

    /** Without a marker only the exact token that saving writes proves the row; a similar one proves nothing. */
    @Test
    fun `a token that only looks like a saved one is not accepted`() = runBlocking {
        coEvery { localReader.readLocalEvidence() } returns LocalEvidenceReadResult.Success(MarkerState.ABSENT, null, CompletionState.UNKNOWN)
        coEvery { alarmRepository.getAll() } returns listOf(testAlarm)
        authorityDao.insertMeta(testMeta)
        val uuid = "0f8fad5b-d9cb-469f-a165-70867728950e"
        val good = readyAuthority.copy(instanceToken = "auth_42_gen_1_$uuid")
        val bad = listOf(
            good.copy(instanceToken = "auth_42_"), good.copy(instanceToken = "auth_42_gen_1_abc"), good.copy(instanceToken = "auth_42_gen_1_${uuid}x"),
            good.copy(instanceToken = "auth_7_gen_1_$uuid"), good.copy(instanceToken = "auth_42_gen_99_$uuid"), good.copy(instanceToken = "auth_42_gen_0_$uuid"),
            good.copy(restoreEpoch = good.restoreEpoch + 1), good.copy(definitionRevision = good.definitionRevision + 1), good.copy(lifecycle = "DISABLED")
        )
        for (row in bad + good) {
            authorityDao.deleteAuthorityByAlarmId(42L)
            authorityDao.insertAuthority(row)
            val report = assessor.assessCutoverReadiness()
            assertEquals("$row", row == good, report.classifications[42L] == AlarmCohortClassification.OWNER_READY)
            assertFalse(report.cutoverReady)
        }
    }

    /** Reports only: the alarm rows, the ledger and the enabled intent stay as they are, and a repaired alarm passes. */
    @Test
    fun `findings separate unschedulable alarms from unsupported features and clear after the repair`() = runBlocking {
        coEvery { localReader.readLocalEvidence() } returns LocalEvidenceReadResult.Success(MarkerState.ABSENT, null, CompletionState.UNKNOWN)
        val hue = testAlarm.copy(id = 1L, hueEnabled = true)
        val weather = testAlarm.copy(id = 2L, weatherEarlyMinutes = 10, hueEnabled = true)
        val both = testAlarm.copy(id = 3L, weatherEarlyMinutes = 10, smartAlarmEnabled = true)
        val old = testAlarm.copy(id = 4L)
        val oldSmart = testAlarm.copy(id = 5L, smartAlarmEnabled = true)
        val off = testAlarm.copy(id = 6L, smartAlarmEnabled = true, isEnabled = false)
        fun row(alarm: Alarm) = readyAuthority.copy(
            alarmId = alarm.id, instanceToken = "auth_${alarm.id}_gen_1_0f8fad5b-d9cb-469f-a165-70867728950e",
            definitionRevision = ScheduleAuthorityBootstrapAdapter.computeDefinitionRevision(alarm)
        )
        authorityDao.insertMeta(testMeta)
        listOf(hue, weather, both).forEach { authorityDao.insertAuthority(row(it)) }
        coEvery { alarmRepository.getAll() } returns listOf(hue, weather, both, old, oldSmart, off)
        val rows = authorityDao.getAllAuthorities()

        val report = assessor.assessCutoverReadiness()

        assertEquals(
            mapOf(
                3L to CutoverAlarmFinding(setOf(CutoverAlarmIssue.SMART_TIMING), schedulable = true),
                4L to CutoverAlarmFinding(setOf(CutoverAlarmIssue.NO_AUTHORITY_EVIDENCE), schedulable = false),
                5L to CutoverAlarmFinding(setOf(CutoverAlarmIssue.SMART_TIMING, CutoverAlarmIssue.NO_AUTHORITY_EVIDENCE), schedulable = false)
            ),
            report.findings
        )
        assertEquals(AlarmCohortClassification.OWNER_READY, report.classifications[1L])
        assertEquals(rows, authorityDao.getAllAuthorities())
        assertFalse(report.cutoverReady)

        val repaired = both.copy(smartAlarmEnabled = false)
        authorityDao.deleteAuthorityByAlarmId(3L)
        authorityDao.insertAuthority(row(repaired))
        coEvery { alarmRepository.getAll() } returns listOf(repaired)
        val after = assessor.assessCutoverReadiness()
        assertEquals(emptyMap<Long, CutoverAlarmFinding>(), after.findings)
        assertEquals(AlarmCohortClassification.OWNER_READY, after.classifications[3L])
    }

    @Test
    fun `legacyBypassesReachable is true when owner provider is null and reports explicit blockers`() = runBlocking {
        coEvery { alarmRepository.getAll() } returns listOf(testAlarm)
        authorityDao.insertMeta(testMeta)
        authorityDao.insertAuthority(readyAuthority)

        val report = assessor.assessCutoverReadiness()

        assertEquals(1, report.ownerReadyCount)
        assertTrue("legacyBypassesReachable MUST be true when scheduleAuthorityOwnerProvider is null", report.legacyBypassesReachable)
        assertTrue(report.blockerReasons.contains(ScheduleAuthorityPreflightAssessor.BLOCKER_LEGACY_WRITER_REACHABLE))
        assertTrue(report.blockerReasons.contains(ScheduleAuthorityPreflightAssessor.BLOCKER_DIRECT_BOOT_ORDER_UNSAFE))
        assertTrue(report.blockerReasons.contains(ScheduleAuthorityPreflightAssessor.BLOCKER_DUPLICATE_NOT_OS_PROOF))
        assertTrue(report.blockerReasons.contains(ScheduleAuthorityPreflightAssessor.BLOCKER_OS_REGISTRATION_UNPROVEN))
        assertFalse("Cutover MUST be false while legacy bypasses remain reachable", report.cutoverReady)
    }
}
