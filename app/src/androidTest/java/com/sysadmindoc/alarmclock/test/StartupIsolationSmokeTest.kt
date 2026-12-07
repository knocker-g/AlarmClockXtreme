package com.sysadmindoc.alarmclock.test

import android.app.job.JobScheduler
import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.util.Log
import java.io.File
import androidx.core.os.UserManagerCompat
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.sysadmindoc.alarmclock.AlarmClockApp
import com.sysadmindoc.alarmclock.BuildConfig
import com.sysadmindoc.alarmclock.data.backup.JournalDiskState
import com.sysadmindoc.alarmclock.data.backup.RestoreJournalCoordinator
import com.sysadmindoc.alarmclock.data.local.AlarmDatabase
import com.sysadmindoc.alarmclock.data.local.entity.DirectBootOccurrenceReceipt
import com.sysadmindoc.alarmclock.directboot.CeTakeoverStorageState
import com.sysadmindoc.alarmclock.directboot.D4IsolatedOccurrenceGrant
import com.sysadmindoc.alarmclock.directboot.DirectBootAlarmReceiver
import com.sysadmindoc.alarmclock.directboot.DirectBootAlarmService
import com.sysadmindoc.alarmclock.directboot.DirectBootCeTakeoverStore
import com.sysadmindoc.alarmclock.directboot.DirectBootDeliveryLedger
import com.sysadmindoc.alarmclock.directboot.DirectBootEventConsumerEngine
import com.sysadmindoc.alarmclock.directboot.DirectBootUnlockReceiver
import com.sysadmindoc.alarmclock.directboot.LedgerStorageState
import com.sysadmindoc.alarmclock.directboot.MarkerReadResult
import com.sysadmindoc.alarmclock.directboot.MissedStoreStorageState
import com.sysadmindoc.alarmclock.directboot.OwnerReadResult
import com.sysadmindoc.alarmclock.directboot.QueueStorageState
import com.sysadmindoc.alarmclock.directboot.WitnessLedgerState
import com.sysadmindoc.alarmclock.directboot.outputauthority.SharedOutputAuthorityGate
import com.sysadmindoc.alarmclock.domain.MainV2RealOsSafetyTest
import com.sysadmindoc.alarmclock.domain.ProductionSchedulingRoute
import com.sysadmindoc.alarmclock.domain.ProductionSchedulingRouteAuthority
import com.sysadmindoc.alarmclock.receiver.BootReceiver
import com.sysadmindoc.alarmclock.util.StartupIsolationGate
import com.sysadmindoc.alarmclock.worker.BootRescheduleWorker
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters

/**
 * Real-OS pre-recovery Startup Isolation smoke tests for KNO-228 R4-B (built in R3-B).
 *
 * Test splits (matching Section 5/6):
 * - Isolation normal & ordering (S1, S2): [smoke01_s1_isolatedOptInContract_runnerAndArgs],
 *   [smoke02_s2_runnerActivatedGateBeforeApplicationOnCreate]
 * - Hilt / Application / WorkManager (S3, S4): [smoke03_s3_hiltEntryPointWorks_and_applicationSideEffectsSkipped],
 *   [smoke04_s4_workManagerUninitialized_workDbAbsent_andZeroJobs]
 * - Receiver isolation (S5, S6): [smoke05_s5_bootReceiver_ignoresAllActions_distinguishingOsAndDirectInvoke],
 *   [smoke06_s6_directBootUnlockReceiver_ignoresBroadcast_andRecoveryApiIntact]
 * - Isolated governance readback (S8 isolated): [smoke08a_s8_isolatedGovernance_andCleanStateDiff]
 * - Fail-closed negative violation (S7, run in its OWN isolated process):
 *   [smoke07_s7_negativeViolation_realWorkManagerSentinel_refusesRecovery_andRunnerReportsFailure]
 * - Normal mode compatibility (S1, S8 normal mode, run WITHOUT -e acx_startup_isolation true):
 *   [smoke08b_s8_normalModeParity_nonIsolatedBehavior_andGovernance]
 */
@RunWith(AndroidJUnit4::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class StartupIsolationSmokeTest {

    private fun executeShellOutput(command: String): String {
        val descriptor = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
        return ParcelFileDescriptor.AutoCloseInputStream(descriptor).use {
            it.readBytes().toString(Charsets.UTF_8)
        }
    }

    private fun readAppBooleanField(app: AlarmClockApp, fieldName: String): Boolean {
        val field = AlarmClockApp::class.java.getDeclaredField(fieldName).apply {
            isAccessible = true
        }
        return field.getBoolean(app)
    }

    private fun readAppObjectField(app: AlarmClockApp, fieldName: String): Any? {
        val field = AlarmClockApp::class.java.getDeclaredField(fieldName).apply {
            isAccessible = true
        }
        return field.get(app)
    }

    private fun countPackageJobSchedulerJobs(context: Context): Int {
        val dumpsys = executeShellOutput("dumpsys jobscheduler")
        val jobPattern = Regex("""^\s*JOB #\d+/\d+:.*\Q${context.packageName}\E""", RegexOption.MULTILINE)
        return jobPattern.findAll(dumpsys).count()
    }

    private fun assertGovernanceInvariants(context: Context) {
        val routeAuthority = ProductionSchedulingRouteAuthority()
        assertEquals(ProductionSchedulingRoute.LEGACY_ONLY, routeAuthority.currentRoute)
        assertFalse("ProductionSchedulingRouteAuthority MUST remain LEGACY_ONLY", routeAuthority.isOwnerRouteActive())
        assertFalse(
            "SharedOutputAuthorityGate MUST remain disabled",
            SharedOutputAuthorityGate.getInstance(context).isEnabled
        )
        assertFalse(
            "DirectBootAlarmReceiver v2DeliveryCapableProvider MUST remain false",
            DirectBootAlarmReceiver.v2DeliveryCapableProvider()
        )
        assertFalse(
            "DirectBootAlarmService v2DeliveryCapableProvider MUST remain false",
            DirectBootAlarmService().v2DeliveryCapableProvider()
        )
        assertFalse(
            "BootReceiver v2DeliveryCapableProvider MUST remain false",
            BootReceiver().v2DeliveryCapableProvider()
        )
        val journalState = RestoreJournalCoordinator.readVerifiedDiskState(context)
        assertFalse(
            "RestoreJournalCoordinator must not be stuck in PHASE_PREPARED",
            journalState is JournalDiskState.Verified &&
                journalState.phase == RestoreJournalCoordinator.PHASE_PREPARED
        )
    }

    // =========================================================================
    // Isolation Normal & Ordering (S1, S2)
    // =========================================================================

    @Test
    fun smoke01_s1_isolatedOptInContract_runnerAndArgs() {
        assumeTrue("Requires -e acx_startup_isolation true", StartupIsolationGate.isIsolated())

        assertTrue("Smoke test requires BuildConfig.DEBUG", BuildConfig.DEBUG)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assertTrue(
            "Active runner must be StartupIsolationTestRunner, was ${instrumentation.javaClass.name}",
            instrumentation is StartupIsolationTestRunner
        )

        val rawArg = InstrumentationRegistry.getArguments().getString(StartupIsolationGate.INSTRUMENTATION_ARG_KEY)
        assertEquals("true", rawArg)
        assertTrue(StartupIsolationGate.isIsolated())
        assertFalse(StartupIsolationGate.hasUnexpectedWorkerViolation())

        // Strict argument parsing must reject invalid values without altering live isolation state
        val invalidBundle = Bundle().apply {
            putString(StartupIsolationGate.INSTRUMENTATION_ARG_KEY, "invalid_value")
        }
        try {
            StartupIsolationGate.enableFromInstrumentationArgs(invalidBundle)
            fail("Expected IllegalStateException for invalid acx_startup_isolation argument")
        } catch (_: IllegalStateException) {
            assertTrue(StartupIsolationGate.isIsolated())
        }

        val falseBundle = Bundle().apply {
            putString(StartupIsolationGate.INSTRUMENTATION_ARG_KEY, "false")
        }
        assertFalse(StartupIsolationGate.enableFromInstrumentationArgs(falseBundle))
        assertTrue("False bundle check must not clear active process gate", StartupIsolationGate.isIsolated())
    }

    @Test
    fun smoke02_s2_runnerActivatedGateBeforeApplicationOnCreate() {
        assumeTrue("Requires -e acx_startup_isolation true", StartupIsolationGate.isIsolated())

        val app = ApplicationProvider.getApplicationContext<Context>().applicationContext as AlarmClockApp
        assertTrue(StartupIsolationGate.isIsolated())

        // Application.onCreate() executes before any @Test method; these fields prove it observed isIsolated()==true
        assertFalse(
            "AlarmClockApp.initializeUnlockedApp() must not have executed",
            readAppBooleanField(app, "unlockedStartupComplete")
        )
        assertNull(readAppObjectField(app, "startedNextAlarmNotifier"))
        assertNull(readAppObjectField(app, "missedReplayReceiver"))
        assertNull(readAppObjectField(app, "unlockReceiver"))

        val markerTs = System.currentTimeMillis()
        Log.i("StartupIsolationSmoke", "S2_TIMELINE_CHECK_AT=$markerTs")
        val appLogcat = executeShellOutput("logcat -d -v threadtime -s AlarmClockApp:I StartupIsolationSmoke:I")
        val skipLogPresent = appLogcat.contains("StartupIsolationGate active; skipping unlocked/post-unlock initialization")
        println("S2_TIMELINE | markerTs=$markerTs | skipLogPresent=$skipLogPresent")
        if (skipLogPresent) {
            val lines = appLogcat.lines().filter {
                it.contains("StartupIsolationGate active") || it.contains("S2_TIMELINE_CHECK_AT=$markerTs")
            }
            lines.forEach { println("S2_LOGCAT | $it") }
        }
    }

    // =========================================================================
    // Hilt / Application & WorkManager (S3, S4)
    // =========================================================================

    @Test
    fun smoke03_s3_hiltEntryPointWorks_and_applicationSideEffectsSkipped() {
        assumeTrue("Requires -e acx_startup_isolation true", StartupIsolationGate.isIsolated())

        val context = ApplicationProvider.getApplicationContext<Context>()
        val app = context.applicationContext as AlarmClockApp
        assertFalse(app.databaseIncompatible)

        val entryPoint = EntryPointAccessors.fromApplication(app, AlarmClockApp.AppEntryPoint::class.java)
        assertNotNull(entryPoint.alarmRepository())
        assertNotNull(entryPoint.alarmDatabase())
        assertNotNull(entryPoint.alarmScheduler())
        assertNotNull(entryPoint.nextAlarmNotifier())
        assertNotNull(entryPoint.preferencesManager())
        assertNotNull(entryPoint.restoreJournalCoordinator())

        assertFalse(readAppBooleanField(app, "unlockedStartupComplete"))
        assertNull(readAppObjectField(app, "startedNextAlarmNotifier"))
        assertNull(readAppObjectField(app, "missedReplayReceiver"))

        val appPrefs = context.getSharedPreferences("app_prefs", Context.MODE_PRIVATE)
        assertFalse("default_alarm_seeded must not be written under isolation", appPrefs.contains("default_alarm_seeded"))
        assertFalse(
            "reliability_build_fingerprint must not be written under isolation",
            appPrefs.contains("reliability_build_fingerprint")
        )

        val nm = context.getSystemService(NotificationManager::class.java)
        assertEquals("No active notifications expected on isolated clean AVD", 0, nm?.activeNotifications.orEmpty().size)
    }

    @Test
    fun smoke04_s4_workManagerUninitialized_workDbAbsent_andZeroJobs() {
        assumeTrue("Requires -e acx_startup_isolation true", StartupIsolationGate.isIsolated())

        val context = ApplicationProvider.getApplicationContext<Context>()
        assertFalse("WorkManager MUST remain uninitialized during isolation", WorkManager.isInitialized())
        val workDbInspection = MainV2RealOsSafetyTest.inspectWorkManagerDb(context)
        assertTrue(
            "androidx.work.workdb (including no_backup/WAL/SHM) MUST be confirmed absent during isolation: $workDbInspection",
            workDbInspection.isConfirmedAbsent
        )
        val jobScheduler = context.getSystemService(JobScheduler::class.java)
        assertTrue(
            "JobScheduler.allPendingJobs MUST be empty during isolation",
            jobScheduler?.allPendingJobs.orEmpty().isEmpty()
        )
        assertEquals(
            "dumpsys jobscheduler MUST show 0 jobs for ${context.packageName}",
            0,
            countPackageJobSchedulerJobs(context)
        )
    }

    // =========================================================================
    // Receiver Isolation (S5, S6)
    // =========================================================================

    @Test
    fun smoke05_s5_bootReceiver_ignoresAllActions_distinguishingOsAndDirectInvoke() {
        assumeTrue("Requires -e acx_startup_isolation true", StartupIsolationGate.isIsolated())

        val context = ApplicationProvider.getApplicationContext<Context>()
        val preWorkInit = WorkManager.isInitialized()
        val preWorkDbInspection = MainV2RealOsSafetyTest.inspectWorkManagerDb(context)
        val preJobs = context.getSystemService(JobScheduler::class.java)?.allPendingJobs.orEmpty().size
        val osBootLogs = executeShellOutput("logcat -d -v threadtime -s BootReceiver:I")
            .lines()
            .filter { it.contains("StartupIsolationGate active") }

        assertFalse("Pre-direct-invoke WorkManager must be uninitialized", preWorkInit)
        assertTrue("Pre-direct-invoke workdb must be confirmed absent: $preWorkDbInspection", preWorkDbInspection.isConfirmedAbsent)
        assertEquals("Pre-direct-invoke JobScheduler jobs must be 0", 0, preJobs)

        val actions = listOf(
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED
        )
        val directScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        for (action in actions) {
            val receiver = BootReceiver().apply {
                testScope = directScope
                v2DeliveryCapableProvider = { true }
                reconcilerProvider = { error("BootReceiver reconciler MUST NOT run when isolated ($action)") }
                legacyFallbackScheduler = { error("BootReceiver legacy fallback MUST NOT run when isolated ($action)") }
            }
            receiver.onReceive(context, Intent(action))
            assertNull(receiver.lastReconcileResult)
            assertNull(receiver.lastLegacyFallbackResult)
        }

        assertFalse(WorkManager.isInitialized())
        val postWorkDbInspection = MainV2RealOsSafetyTest.inspectWorkManagerDb(context)
        assertTrue("Post-direct-invoke workdb must remain confirmed absent: $postWorkDbInspection", postWorkDbInspection.isConfirmedAbsent)
        assertEquals(0, context.getSystemService(JobScheduler::class.java)?.allPendingJobs.orEmpty().size)
        val missedPrefs = context.getSharedPreferences("missed_alarm_state", Context.MODE_PRIVATE)
        assertTrue("missed_alarm_state must remain empty", missedPrefs.all.isEmpty())

        println(
            "S5_AUDIT | osBroadcastIgnoredLogs=${osBootLogs.size} | directInvokeActions=${actions.size} | workInit=false | workDb=false | jobs=0"
        )
    }

    @Test
    fun smoke06_s6_directBootUnlockReceiver_ignoresBroadcast_andRecoveryApiIntact() = runBlocking {
        assumeTrue("Requires -e acx_startup_isolation true", StartupIsolationGate.isIsolated())

        val context = ApplicationProvider.getApplicationContext<Context>()
        val deContext = context.createDeviceProtectedStorageContext()
        val preTakeoverState = DirectBootCeTakeoverStore.inspectStorageState(context)
        val preLedgerState = DirectBootDeliveryLedger.inspectStorageState(deContext)
        assertTrue(
            "Clean AVD precondition expects empty/absent CE takeover store, got $preTakeoverState",
            preTakeoverState is CeTakeoverStorageState.Absent || preTakeoverState is CeTakeoverStorageState.ValidEmpty
        )
        assertTrue(
            "Clean AVD precondition expects empty/absent DE ledger, got $preLedgerState",
            preLedgerState is LedgerStorageState.Absent || preLedgerState is LedgerStorageState.ValidEmpty
        )

        // 1. OS Broadcast path must be isolated
        DirectBootUnlockReceiver().onReceive(context, Intent(Intent.ACTION_USER_UNLOCKED))
        Thread.sleep(150L)

        val postTakeoverState = DirectBootCeTakeoverStore.inspectStorageState(context)
        assertEquals(preTakeoverState, postTakeoverState)
        assertFalse(WorkManager.isInitialized())
        val postUnlockWorkDb = MainV2RealOsSafetyTest.inspectWorkManagerDb(context)
        assertTrue("WorkDB must remain confirmed absent after USER_UNLOCKED: $postUnlockWorkDb", postUnlockWorkDb.isConfirmedAbsent)
        assertEquals(0, context.getSystemService(JobScheduler::class.java)?.allPendingJobs.orEmpty().size)

        // 2. Explicit recovery companion API remains callable and intact (using in-memory DB on clean stores)
        val inMemDb = Room.inMemoryDatabaseBuilder(context, AlarmDatabase::class.java).build()
        try {
            val recoveryResult = DirectBootUnlockReceiver.runUnlockedRecovery(
                context = context,
                deContext = deContext,
                ceContext = context,
                database = inMemDb
            )
            assertTrue(
                "Expected NoPendingRecords on clean stores, got $recoveryResult",
                recoveryResult is DirectBootEventConsumerEngine.ConsumerExecutionResult.NoPendingRecords
            )
        } finally {
            inMemDb.close()
        }
    }

    // =========================================================================
    // Isolated Governance Readback (S8 Isolated)
    // =========================================================================

    @Test
    fun smoke08a_s8_isolatedGovernance_andCleanStateDiff() {
        assumeTrue("Requires -e acx_startup_isolation true", StartupIsolationGate.isIsolated())

        val context = ApplicationProvider.getApplicationContext<Context>()
        assertGovernanceInvariants(context)
        assertFalse(WorkManager.isInitialized())
        val workDbInspection = MainV2RealOsSafetyTest.inspectWorkManagerDb(context)
        assertTrue("WorkDB must remain confirmed absent in S8 isolated readback: $workDbInspection", workDbInspection.isConfirmedAbsent)
        assertEquals(0, context.getSystemService(JobScheduler::class.java)?.allPendingJobs.orEmpty().size)
        assertFalse(StartupIsolationGate.hasUnexpectedWorkerViolation())
    }

    // =========================================================================
    // Fail-Closed Negative Violation (S7 — MUST run in its OWN isolated process)
    // =========================================================================

    @Test
    fun smoke07_s7_negativeViolation_realWorkManagerSentinel_refusesRecovery_andRunnerReportsFailure() {
        assumeTrue("Requires -e acx_startup_isolation true", StartupIsolationGate.isIsolated())

        val context = ApplicationProvider.getApplicationContext<Context>()
        assertFalse("S7 must start from uninitialized WorkManager", WorkManager.isInitialized())
        val preWorkDbInspection = MainV2RealOsSafetyTest.inspectWorkManagerDb(context)
        assertTrue(
            "S7 must start with workdb confirmed absent: $preWorkDbInspection",
            preWorkDbInspection.isConfirmedAbsent
        )
        assertFalse(StartupIsolationGate.hasUnexpectedWorkerViolation())

        // 1. Trigger REAL WorkManager dispatch (NOT direct WorkerFactory call)
        val wm = WorkManager.getInstance(context)
        val request = OneTimeWorkRequestBuilder<BootRescheduleWorker>().build()
        wm.enqueue(request).result.get()

        val deadlineMs = System.currentTimeMillis() + 10_000L
        while (!StartupIsolationGate.hasUnexpectedWorkerViolation() && System.currentTimeMillis() < deadlineMs) {
            Thread.sleep(50L)
        }
        assertTrue(
            "FailClosedIsolationWorkerFactory sentinel MUST record real WorkManager dispatch",
            StartupIsolationGate.hasUnexpectedWorkerViolation()
        )
        val recordedViolation = StartupIsolationGate.peekUnexpectedWorkerViolation()
        assertNotNull(recordedViolation)
        assertTrue(
            "Recorded violation must name BootRescheduleWorker, was $recordedViolation",
            recordedViolation!!.contains(BootRescheduleWorker::class.java.name)
        )

        val workInfo = wm.getWorkInfoById(request.id).get()
        assertNotNull(workInfo)
        assertTrue(
            "Sentinel Result.retry() must NOT mark work SUCCEEDED or FAILED (state=${workInfo?.state})",
            workInfo!!.state != WorkInfo.State.SUCCEEDED && workInfo.state != WorkInfo.State.FAILED
        )
        runCatching { wm.cancelWorkById(request.id).result.get() }

        // Acknowledge real-OS WorkManager Result.retry() side effect honestly: workdb (in no_backup/) & WM initialized now exist
        assertTrue(WorkManager.isInitialized())
        val postWorkDbInspection = MainV2RealOsSafetyTest.inspectWorkManagerDb(context)
        assertTrue(
            "WorkDB inspection must succeed without error after real WorkManager enqueue: $postWorkDbInspection",
            postWorkDbInspection.inspectionErrors.isEmpty()
        )
        assertTrue(
            "Expected no_backup/androidx.work.workdb to exist after real WorkManager enqueue: $postWorkDbInspection",
            postWorkDbInspection.noBackupDbExists
        )
        assertTrue(
            "Expected WorkDB artifacts present after real WorkManager enqueue: $postWorkDbInspection",
            postWorkDbInspection.presentFiles.isNotEmpty()
        )

        // 2. Refuse Recovery start via Cycle3 recovery engine port boundary WITHOUT mutating CE/DE/OS
        val nonMutatingPort = object : MainV2RealOsSafetyTest.Companion.Cycle3PartialDeliveryPort {
            override fun readSnapshot(): MainV2RealOsSafetyTest.Companion.Cycle3StateSnapshot {
                return MainV2RealOsSafetyTest.Companion.Cycle3StateSnapshot(
                    bootCount = 5,
                    userUnlocked = true,
                    routeLegacyOnly = true,
                    sharedGateEnabled = false,
                    v2DeliveryCapableEnabled = false,
                    defaultAlarmSeeded = true,
                    appOpsFullScreenAllow = true,
                    runningWorkNames = listOfNotNull(StartupIsolationGate.peekUnexpectedWorkerViolation()),
                    grant = null,
                    queueState = QueueStorageState.Absent,
                    deliveryLedgerState = LedgerStorageState.Absent,
                    witnessLedgerState = WitnessLedgerState.Absent,
                    durableOwnerResult = OwnerReadResult.Absent,
                    markerResult = MarkerReadResult.Absent,
                    missedStoreState = MissedStoreStorageState.Absent,
                    deV1Snapshot = null,
                    ceTakeoverState = CeTakeoverStorageState.Absent,
                    ceAlarms = emptyList(),
                    allRoom38Receipts = listOf(
                        MainV2RealOsSafetyTest.expectedCycle1Room38Receipt(),
                        MainV2RealOsSafetyTest.expectedCycle2Room38Receipt()
                    )
                )
            }

            override fun cancelTargetOsAndPendingIntents(
                snapshot: MainV2RealOsSafetyTest.Companion.Cycle3StateSnapshot,
                occs: List<D4IsolatedOccurrenceGrant>
            ): List<String> = error("Recovery MUST NOT run when isolation violated")

            override fun retireDeDeliveryLedgerTargets(): Int =
                error("Recovery MUST NOT run when isolation violated")

            override fun retireDeWitnessLedgerTargets(): Int =
                error("Recovery MUST NOT run when isolation violated")

            override fun removeDeQueueTargets(): Int =
                error("Recovery MUST NOT run when isolation violated")

            override fun readDeliveryLedgerTargetCountLocked(): Int =
                error("Recovery MUST NOT run when isolation violated")

            override fun retireDurableOwnerV2ActiveToIdle(): String =
                error("Recovery MUST NOT run when isolation violated")

            override fun retireRegistrationMarkerTarget(): String =
                error("Recovery MUST NOT run when isolation violated")

            override fun revokeCycle3Grant(): Boolean =
                error("Recovery MUST NOT run when isolation violated")

            override fun releaseTargetCeTakeoverRecords(): Int =
                error("Recovery MUST NOT run when isolation violated")

            override fun deleteTargetCeAlarmsWithRoom38Toctou(
                expectedCycle1: DirectBootOccurrenceReceipt,
                expectedCycle2: DirectBootOccurrenceReceipt,
                expectedValidCycle3: DirectBootOccurrenceReceipt?
            ): Int = error("Recovery MUST NOT run when isolation violated")

            override fun cleanupNotificationsWithA2Ordering(
                remainingAllCeIds: List<Long>,
                remainingEnabledCeIds: List<Long>,
                targetIds: Set<Long>,
                deV1AlarmId: Long?
            ): MainV2RealOsSafetyTest.Companion.SharedCleanupDecision = error("Recovery MUST NOT run when isolation violated")
        }

        val blockedError = try {
            MainV2RealOsSafetyTest.executeCycle3PartialDeliveryRecovery(nonMutatingPort)
            throw AssertionError("Expected executeCycle3PartialDeliveryRecovery to block on recorded isolation violation")
        } catch (expected: IllegalStateException) {
            expected
        }
        assertTrue(
            "Expected BLOCKED_CYCLE3_RECOVERY (E_IN_FLIGHT_STATE_TRANSITION), got ${blockedError.message}",
            blockedError.message?.contains("BLOCKED_CYCLE3_RECOVERY (E_IN_FLIGHT_STATE_TRANSITION)") == true
        )

        val stage0aBlockedError = try {
            MainV2RealOsSafetyTest.verifyStage0aWorkManagerIsolationOrThrow(
                context = context,
                failurePrefix = "BLOCKED_CYCLE3_RECOVERY_IN_FLIGHT"
            )
            throw AssertionError("Expected Stage 0a isolation guard to refuse when WorkManager violation/workdb present")
        } catch (expected: IllegalStateException) {
            expected
        }
        assertTrue(
            "Expected BLOCKED_CYCLE3_RECOVERY_IN_FLIGHT from Stage 0a guard, got ${stage0aBlockedError.message}",
            stage0aBlockedError.message?.startsWith("BLOCKED_CYCLE3_RECOVERY_IN_FLIGHT:") == true
        )

        // 3. Intentionally keep violation latched so StartupIsolationTestRunner.finish()
        //    reports Activity.RESULT_CANCELED (0) + "acx_startup_isolation_violation".
        assertTrue(StartupIsolationGate.hasUnexpectedWorkerViolation())
        println(
            "S7_NEGATIVE_PROOF | violation=$recordedViolation | noBackupWorkDb=${postWorkDbInspection.noBackupDbExists} | recoveryBlocked=${blockedError.message} | stage0aBlocked=${stage0aBlockedError.message}"
        )
    }

    @Test
    fun smoke09_workDbInspection_and_stage0aGuard_contract() {
        assumeTrue("Requires -e acx_startup_isolation true", StartupIsolationGate.isIsolated())

        val baseContext = ApplicationProvider.getApplicationContext<Context>()
        val sandboxRoot = File(baseContext.cacheDir, "workdb-contract-${System.nanoTime()}").apply { mkdirs() }
        try {
            fun makeFakeContext(
                dbDir: File?,
                noBackupDir: File?,
                throwOnDb: Boolean = false,
                throwOnNoBackup: Boolean = false
            ): Context = object : ContextWrapper(baseContext) {
                override fun getDatabasePath(name: String?): File {
                    if (throwOnDb) throw SecurityException("Simulated getDatabasePath failure")
                    @Suppress("UNCHECKED_CAST")
                    if (dbDir == null) return (null as File)
                    return File(dbDir, name ?: "")
                }

                override fun getNoBackupFilesDir(): File {
                    if (throwOnNoBackup) throw SecurityException("Simulated noBackupFilesDir failure")
                    @Suppress("UNCHECKED_CAST")
                    return noBackupDir as File
                }
            }

            // 1. Both absent -> isConfirmedAbsent == true & Stage 0a passes
            val cleanDbDir = File(sandboxRoot, "case_clean/databases")
            val cleanNbDir = File(sandboxRoot, "case_clean/no_backup")
            val cleanCtx = makeFakeContext(cleanDbDir, cleanNbDir)
            val cleanResult = MainV2RealOsSafetyTest.inspectWorkManagerDb(cleanCtx)
            assertTrue("Expected confirmed absent when both dirs absent: $cleanResult", cleanResult.isConfirmedAbsent)
            assertFalse(cleanResult.isPresentOrIndeterminate)
            MainV2RealOsSafetyTest.verifyStage0aWorkManagerIsolationOrThrow(
                context = cleanCtx,
                unexpectedViolationProvider = { null },
                workManagerInitializedProvider = { false },
                pendingJobsProvider = { emptyList() }
            )

            // 2. databases/ DB present -> detected & Stage 0a rejects
            val dbOnlyDir = File(sandboxRoot, "case_db/databases").apply { mkdirs() }
            val dbOnlyNb = File(sandboxRoot, "case_db/no_backup").apply { mkdirs() }
            File(dbOnlyDir, "androidx.work.workdb").writeText("sqlite")
            val dbOnlyResult = MainV2RealOsSafetyTest.inspectWorkManagerDb(makeFakeContext(dbOnlyDir, dbOnlyNb))
            assertTrue(dbOnlyResult.databasesDbExists)
            assertFalse(dbOnlyResult.noBackupDbExists)
            assertFalse(dbOnlyResult.isConfirmedAbsent)
            val dbReject = runCatching {
                MainV2RealOsSafetyTest.verifyStage0aWorkManagerIsolationOrThrow(
                    context = makeFakeContext(dbOnlyDir, dbOnlyNb),
                    unexpectedViolationProvider = { null },
                    workManagerInitializedProvider = { false },
                    pendingJobsProvider = { emptyList() }
                )
            }.exceptionOrNull()
            assertTrue(dbReject is IllegalStateException)

            // 3. no_backup/ DB present -> detected & Stage 0a rejects
            val nbOnlyDir = File(sandboxRoot, "case_nb/databases").apply { mkdirs() }
            val nbOnlyNb = File(sandboxRoot, "case_nb/no_backup").apply { mkdirs() }
            File(nbOnlyNb, "androidx.work.workdb").writeText("sqlite")
            val nbOnlyResult = MainV2RealOsSafetyTest.inspectWorkManagerDb(makeFakeContext(nbOnlyDir, nbOnlyNb))
            assertFalse(nbOnlyResult.databasesDbExists)
            assertTrue(nbOnlyResult.noBackupDbExists)
            assertFalse(nbOnlyResult.isConfirmedAbsent)
            val nbReject = runCatching {
                MainV2RealOsSafetyTest.verifyStage0aWorkManagerIsolationOrThrow(
                    context = makeFakeContext(nbOnlyDir, nbOnlyNb),
                    unexpectedViolationProvider = { null },
                    workManagerInitializedProvider = { false },
                    pendingJobsProvider = { emptyList() }
                )
            }.exceptionOrNull()
            assertTrue(nbReject is IllegalStateException)

            // 4. WAL/SHM remnants without main file -> detected & Stage 0a rejects
            val walDir = File(sandboxRoot, "case_wal/databases").apply { mkdirs() }
            val walNb = File(sandboxRoot, "case_wal/no_backup").apply { mkdirs() }
            File(walNb, "androidx.work.workdb-wal").writeText("wal")
            File(walDir, "androidx.work.workdb-shm").writeText("shm")
            val walResult = MainV2RealOsSafetyTest.inspectWorkManagerDb(makeFakeContext(walDir, walNb))
            assertTrue(walResult.noBackupWalOrShmExists)
            assertTrue(walResult.databasesWalOrShmExists)
            assertFalse(walResult.isConfirmedAbsent)
            val walReject = runCatching {
                MainV2RealOsSafetyTest.verifyStage0aWorkManagerIsolationOrThrow(
                    context = makeFakeContext(walDir, walNb),
                    unexpectedViolationProvider = { null },
                    workManagerInitializedProvider = { false },
                    pendingJobsProvider = { emptyList() }
                )
            }.exceptionOrNull()
            assertTrue(walReject is IllegalStateException)

            // 5. Uninspectable DB path -> fail-closed (indeterminate, NOT absent) & Stage 0a rejects
            val throwNbResult = MainV2RealOsSafetyTest.inspectWorkManagerDb(
                makeFakeContext(cleanDbDir, cleanNbDir, throwOnNoBackup = true)
            )
            assertTrue(throwNbResult.isIndeterminate)
            assertTrue(throwNbResult.isPresentOrIndeterminate)
            assertFalse(throwNbResult.isConfirmedAbsent)
            val fileInsteadOfDir = File(sandboxRoot, "case_notdir").apply { writeText("not-a-dir") }
            val notDirResult = MainV2RealOsSafetyTest.inspectWorkManagerDb(
                makeFakeContext(cleanDbDir, fileInsteadOfDir)
            )
            assertTrue(notDirResult.isIndeterminate)
            assertFalse(notDirResult.isConfirmedAbsent)
            val uninspectableReject = runCatching {
                MainV2RealOsSafetyTest.verifyStage0aWorkManagerIsolationOrThrow(
                    context = makeFakeContext(cleanDbDir, cleanNbDir, throwOnNoBackup = true),
                    unexpectedViolationProvider = { null },
                    workManagerInitializedProvider = { false },
                    pendingJobsProvider = { emptyList() }
                )
            }.exceptionOrNull()
            assertTrue(uninspectableReject is IllegalStateException)

            // 6. Stage 0a rejects WM initialized, worker violation, pending jobs, uninspectable JobScheduler
            assertTrue(
                runCatching {
                    MainV2RealOsSafetyTest.verifyStage0aWorkManagerIsolationOrThrow(
                        context = cleanCtx,
                        unexpectedViolationProvider = { null },
                        workManagerInitializedProvider = { true },
                        pendingJobsProvider = { emptyList() }
                    )
                }.exceptionOrNull() is IllegalStateException
            )
            assertTrue(
                runCatching {
                    MainV2RealOsSafetyTest.verifyStage0aWorkManagerIsolationOrThrow(
                        context = cleanCtx,
                        unexpectedViolationProvider = { BootRescheduleWorker::class.java.name },
                        workManagerInitializedProvider = { false },
                        pendingJobsProvider = { emptyList() }
                    )
                }.exceptionOrNull() is IllegalStateException
            )
            assertTrue(
                runCatching {
                    MainV2RealOsSafetyTest.verifyStage0aWorkManagerIsolationOrThrow(
                        context = cleanCtx,
                        unexpectedViolationProvider = { null },
                        workManagerInitializedProvider = { false },
                        pendingJobsProvider = { listOf(101) }
                    )
                }.exceptionOrNull() is IllegalStateException
            )
            assertTrue(
                runCatching {
                    MainV2RealOsSafetyTest.verifyStage0aWorkManagerIsolationOrThrow(
                        context = cleanCtx,
                        unexpectedViolationProvider = { null },
                        workManagerInitializedProvider = { false },
                        pendingJobsProvider = { error("JobScheduler unavailable") }
                    )
                }.exceptionOrNull() is IllegalStateException
            )
        } finally {
            sandboxRoot.deleteRecursively()
        }
    }

    // =========================================================================
    // Normal Mode Compatibility (S1, S8 Normal Mode — run WITHOUT isolation arg)
    // =========================================================================

    @Test
    fun smoke08b_s8_normalModeParity_nonIsolatedBehavior_andGovernance() {
        assumeTrue("Requires normal mode (acx_startup_isolation != true)", !StartupIsolationGate.isIsolated())

        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assertTrue(instrumentation is StartupIsolationTestRunner)
        assertFalse(StartupIsolationGate.isIsolated())

        val falseBundle = Bundle().apply {
            putString(StartupIsolationGate.INSTRUMENTATION_ARG_KEY, "false")
        }
        assertFalse(StartupIsolationGate.enableFromInstrumentationArgs(falseBundle))
        assertFalse(StartupIsolationGate.isIsolated())

        val context = ApplicationProvider.getApplicationContext<Context>()
        val app = context.applicationContext as AlarmClockApp
        assertGovernanceInvariants(context)

        if (UserManagerCompat.isUserUnlocked(context)) {
            assertTrue(
                "Normal unlocked startup must complete initializeUnlockedApp()",
                readAppBooleanField(app, "unlockedStartupComplete")
            )
            assertTrue(
                "Normal unlocked startup must initialize WorkManager",
                WorkManager.isInitialized()
            )
        }
        println(
            "S8_NORMAL_PARITY | isolated=false | unlockedComplete=${readAppBooleanField(app, "unlockedStartupComplete")} | workInit=${WorkManager.isInitialized()}"
        )
    }
}
