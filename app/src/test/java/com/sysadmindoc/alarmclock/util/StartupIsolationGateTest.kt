package com.sysadmindoc.alarmclock.util

import android.app.Application
import android.app.job.JobScheduler
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.sysadmindoc.alarmclock.AlarmClockApp
import com.sysadmindoc.alarmclock.data.local.AlarmDatabase
import com.sysadmindoc.alarmclock.directboot.DirectBootCeTakeoverStore
import com.sysadmindoc.alarmclock.directboot.DirectBootDeliveryLedger
import com.sysadmindoc.alarmclock.directboot.DirectBootDeliveryRecord
import com.sysadmindoc.alarmclock.directboot.DirectBootEventConsumerEngine
import com.sysadmindoc.alarmclock.directboot.DirectBootFallbackScheduleResult
import com.sysadmindoc.alarmclock.directboot.DirectBootUnlockReceiver
import com.sysadmindoc.alarmclock.directboot.ReconcilerResult
import com.sysadmindoc.alarmclock.receiver.BootReceiver
import com.sysadmindoc.alarmclock.worker.BootRescheduleWorker
import dagger.hilt.android.EntryPointAccessors
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters
import org.junit.runners.model.FrameworkMethod
import org.robolectric.DefaultTestLifecycle
import org.robolectric.RobolectricTestRunner
import org.robolectric.TestLifecycle
import org.robolectric.annotation.Config
import org.robolectric.internal.bytecode.Sandbox
import java.io.File
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
annotation class EnableStartupIsolation

class StartupIsolationRobolectricTestRunner(testClass: Class<*>) : RobolectricTestRunner(testClass) {
    override fun beforeTest(
        sandbox: Sandbox,
        method: FrameworkMethod,
        bootstrappedMethod: Method
    ) {
        val gateClass = sandbox.bootstrappedClass<Any>(StartupIsolationGate::class.java)
        val gateInstance = gateClass.getField("INSTANCE").get(null)
        gateClass.getMethod("resetForTesting").invoke(gateInstance)

        val annotationClass = sandbox.bootstrappedClass<Annotation>(EnableStartupIsolation::class.java)
        if (bootstrappedMethod.isAnnotationPresent(annotationClass)) {
            gateClass.getMethod("enableForTestProcess").invoke(gateInstance)
        }
        super.beforeTest(sandbox, method, bootstrappedMethod)
    }

    override fun getTestLifecycleClass(): Class<out TestLifecycle<*>> =
        StartupIsolationTestLifecycle::class.java
}

class StartupIsolationTestLifecycle : DefaultTestLifecycle() {
    override fun afterTest(method: Method) {
        try {
            super.afterTest(method)
        } finally {
            DirectBootUnlockReceiver.resetSeamsForTesting()
            DirectBootCeTakeoverStore.resetSeamsForTesting()
            StartupIsolationGate.resetForTesting()
        }
    }
}

/**
 * Focused GREEN verification suite for Candidate C-R1 startup isolation (KNO-228 R2-A).
 */
@RunWith(StartupIsolationRobolectricTestRunner::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
@Config(sdk = [35])
class StartupIsolationGateTest {

    @Test
    @Config(application = Application::class)
    fun green01_defaultOff_and_instrumentationArgParsing_isStrictFailClosed() {
        assertFalse(StartupIsolationGate.isIsolated())

        assertFalse(StartupIsolationGate.enableFromInstrumentationArgs(null))
        assertFalse(StartupIsolationGate.isIsolated())

        val explicitFalse = Bundle().apply {
            putString(StartupIsolationGate.INSTRUMENTATION_ARG_KEY, "false")
        }
        assertFalse(StartupIsolationGate.enableFromInstrumentationArgs(explicitFalse))
        assertFalse(StartupIsolationGate.isIsolated())

        val invalidArg = Bundle().apply {
            putString(StartupIsolationGate.INSTRUMENTATION_ARG_KEY, "1")
        }
        try {
            StartupIsolationGate.enableFromInstrumentationArgs(invalidArg)
            fail("Expected IllegalStateException for invalid acx_startup_isolation value")
        } catch (expected: IllegalStateException) {
            assertFalse(StartupIsolationGate.isIsolated())
        }

        val explicitTrue = Bundle().apply {
            putString(StartupIsolationGate.INSTRUMENTATION_ARG_KEY, "true")
        }
        assertTrue(StartupIsolationGate.enableFromInstrumentationArgs(explicitTrue))
        assertTrue(StartupIsolationGate.isIsolated())
    }

    @Test
    @Config(application = Application::class)
    fun green02_nonDebugBuild_alwaysFailsClosed() {
        StartupIsolationGate.debugBuildOverrideProvider = { false }

        assertFalse(StartupIsolationGate.isIsolated())
        val trueBundle = Bundle().apply {
            putString(StartupIsolationGate.INSTRUMENTATION_ARG_KEY, "true")
        }
        try {
            StartupIsolationGate.enableFromInstrumentationArgs(trueBundle)
            fail("Expected non-debug build to reject enableFromInstrumentationArgs")
        } catch (_: IllegalStateException) {
            assertFalse(StartupIsolationGate.isIsolated())
        }

        try {
            StartupIsolationGate.enableForTestProcess()
            fail("Expected non-debug build to reject enableForTestProcess")
        } catch (_: IllegalStateException) {
            assertFalse(StartupIsolationGate.isIsolated())
        }
    }

    @Test
    @EnableStartupIsolation
    fun green03_isolatedStartup_alarmClockApp_skipsSideEffects_andPreservesHiltEntryPoint() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val app = context.applicationContext as AlarmClockApp
        assertTrue(StartupIsolationGate.isIsolated())

        // Hilt / AppEntryPoint remains fully functional for recovery tests
        val entryPoint = EntryPointAccessors.fromApplication(app, AlarmClockApp.AppEntryPoint::class.java)
        assertNotNull(entryPoint.alarmRepository())
        assertNotNull(entryPoint.alarmDatabase())
        assertNotNull(entryPoint.alarmScheduler())
        assertNotNull(entryPoint.nextAlarmNotifier())
        assertNotNull(entryPoint.preferencesManager())
        assertNotNull(entryPoint.restoreJournalCoordinator())

        // WorkManager, JobScheduler, NextAlarmNotifier, Receivers, and prefs remain untouched
        assertFalse(WorkManager.isInitialized())
        assertFalse(context.getDatabasePath("androidx.work.workdb").exists())
        val jobScheduler = context.getSystemService(JobScheduler::class.java)
        assertEquals(0, jobScheduler?.allPendingJobs.orEmpty().size)

        val notifierField = AlarmClockApp::class.java.getDeclaredField("startedNextAlarmNotifier").apply {
            isAccessible = true
        }
        assertNull(notifierField.get(app))

        val missedReplayField = AlarmClockApp::class.java.getDeclaredField("missedReplayReceiver").apply {
            isAccessible = true
        }
        assertNull(missedReplayField.get(app))

        val unlockedCompleteField = AlarmClockApp::class.java.getDeclaredField("unlockedStartupComplete").apply {
            isAccessible = true
        }
        assertFalse(unlockedCompleteField.getBoolean(app))

        val appPrefs = context.getSharedPreferences("app_prefs", Context.MODE_PRIVATE)
        assertFalse(appPrefs.contains("default_alarm_seeded"))
        assertFalse(appPrefs.contains("reliability_build_fingerprint"))
    }

    @Test
    @EnableStartupIsolation
    fun green04_isolatedStartup_sentinelWorkerFactory_recordsViolationAndReturnsRetry() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val app = context.applicationContext as AlarmClockApp

        val factory = app.workManagerConfiguration.workerFactory
        assertFalse(StartupIsolationGate.hasUnexpectedWorkerViolation())

        val workerParams = mockk<WorkerParameters>(relaxed = true)
        val worker = factory.createWorkerWithDefaultFallback(
            context,
            BootRescheduleWorker::class.java.name,
            workerParams
        )
        assertNotNull(worker)
        assertTrue(StartupIsolationGate.hasUnexpectedWorkerViolation())
        assertEquals(
            BootRescheduleWorker::class.java.name,
            StartupIsolationGate.peekUnexpectedWorkerViolation()
        )

        val result = (worker as androidx.work.CoroutineWorker).doWork()
        assertEquals(ListenableWorker.Result.retry(), result)
        assertEquals(
            BootRescheduleWorker::class.java.name,
            StartupIsolationGate.consumeUnexpectedWorkerViolation()
        )
        assertFalse(StartupIsolationGate.hasUnexpectedWorkerViolation())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    @EnableStartupIsolation
    fun green05_isolatedStartup_bootReceiver_ignoresAllFiveActionsWithZeroSideEffects() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val missedPrefs = context.getSharedPreferences("missed_alarm_state", Context.MODE_PRIVATE)
        missedPrefs.edit().putLong("missed_alarm_at", 123456L).commit()

        val reconcilerCalls = AtomicInteger(0)
        val legacyCalls = AtomicInteger(0)

        val actions = listOf(
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED
        )
        for (action in actions) {
            val receiver = BootReceiver().apply {
                testScope = CoroutineScope(UnconfinedTestDispatcher())
                v2DeliveryCapableProvider = { true }
                reconcilerProvider = {
                    reconcilerCalls.incrementAndGet()
                    error("Reconciler must not be invoked when isolated")
                }
                legacyFallbackScheduler = {
                    legacyCalls.incrementAndGet()
                    error("Legacy fallback must not be invoked when isolated")
                }
            }
            receiver.onReceive(context, Intent(action))
        }

        assertEquals(0, reconcilerCalls.get())
        assertEquals(0, legacyCalls.get())
        assertTrue(missedPrefs.contains("missed_alarm_at"))
        val appPrefs = context.getSharedPreferences("app_prefs", Context.MODE_PRIVATE)
        assertFalse(appPrefs.contains("reliability_build_fingerprint"))
        assertFalse(WorkManager.isInitialized())
        assertFalse(context.getDatabasePath("androidx.work.workdb").exists())
        val jobScheduler = context.getSystemService(JobScheduler::class.java)
        assertEquals(0, jobScheduler?.allPendingJobs.orEmpty().size)
    }

    @Test
    @EnableStartupIsolation
    fun green06_isolatedStartup_directBootUnlockReceiver_ignoresBroadcast_whileExplicitRunUnlockedRecoveryWorks() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val deContext = context.createDeviceProtectedStorageContext()
        DirectBootCeTakeoverStore.unlockGateSeam = { true }
        DirectBootCeTakeoverStore.clear(context)

        DirectBootDeliveryLedger.appendRecord(
            deContext,
            DirectBootDeliveryRecord.createNormal(
                alarmId = 9996L,
                triggerTime = 1_800_000_000_000L,
                deliveredAt = 1_800_000_001_000L,
                generation = 1,
                instanceToken = "tok-green06",
                provenance = "GREEN06_PROBE",
                restoreEpoch = 1L
            )
        )

        val dbAccessedByReceiver = AtomicBoolean(false)
        val inMemDb = Room.inMemoryDatabaseBuilder(context, AlarmDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        DirectBootUnlockReceiver.databaseSeam = {
            dbAccessedByReceiver.set(true)
            inMemDb
        }

        try {
            // 1. OS broadcast path is isolated and executes zero work
            DirectBootUnlockReceiver().onReceive(context, Intent(Intent.ACTION_USER_UNLOCKED))
            Thread.sleep(100L)
            assertFalse(dbAccessedByReceiver.get())
            assertFalse(WorkManager.isInitialized())

            // 2. Explicit companion recovery invocation remains fully functional
            val explicitResult = DirectBootUnlockReceiver.runUnlockedRecovery(
                context = context,
                deContext = deContext,
                ceContext = context,
                database = inMemDb
            )
            assertTrue(
                "Explicit runUnlockedRecovery must remain functional even when broadcast gate is isolated, got $explicitResult",
                explicitResult is DirectBootEventConsumerEngine.ConsumerExecutionResult.Success ||
                    explicitResult is DirectBootEventConsumerEngine.ConsumerExecutionResult.IncompleteRetirement ||
                    explicitResult is DirectBootEventConsumerEngine.ConsumerExecutionResult.NoPendingRecords
            )
        } finally {
            inMemDb.close()
        }
    }

    @Test
    @Config(application = Application::class)
    fun green08_manifestDriftGuard_zeroAndroidProcess_workManagerInitializerRemoved_andRunnerRegistered() {
        val mainManifest = File("src/main/AndroidManifest.xml")
        assertTrue("Missing app/src/main/AndroidManifest.xml", mainManifest.exists())
        val mainXml = mainManifest.readText()
        assertFalse(
            "All components must share one OS process (zero android:process attributes)",
            mainXml.contains("android:process")
        )
        assertTrue(
            "WorkManagerInitializer removal must remain present in AndroidManifest.xml",
            mainXml.contains("androidx.work.WorkManagerInitializer") &&
                mainXml.contains("""tools:node="remove"""")
        )

        val androidTestManifest = File("src/androidTest/AndroidManifest.xml")
        assertTrue("Missing app/src/androidTest/AndroidManifest.xml", androidTestManifest.exists())
        val testManifestXml = androidTestManifest.readText()
        assertTrue(
            "StartupIsolationTestRunner must be registered in app/src/androidTest/AndroidManifest.xml",
            testManifestXml.contains("com.sysadmindoc.alarmclock.test.StartupIsolationTestRunner")
        )
        assertTrue(
            "targetPackage must use \${applicationId}",
            testManifestXml.contains("""android:targetPackage="${'$'}{applicationId}"""")
        )
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun green09_normalModeParity_alarmClockAppAndReceiversExecuteNormallyWithoutIsolation() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val app = context.applicationContext as AlarmClockApp

        assertFalse(StartupIsolationGate.isIsolated())
        assertSame(app.workerFactory, app.workManagerConfiguration.workerFactory)
        assertTrue(WorkManager.isInitialized())

        val notifierField = AlarmClockApp::class.java.getDeclaredField("startedNextAlarmNotifier").apply {
            isAccessible = true
        }
        assertNotNull(notifierField.get(app))

        val receiver = BootReceiver().apply {
            testScope = CoroutineScope(UnconfinedTestDispatcher())
        }
        receiver.onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        Thread.sleep(150L)

        val appPrefs = context.getSharedPreferences("app_prefs", Context.MODE_PRIVATE)
        assertTrue(appPrefs.contains("reliability_build_fingerprint"))
    }
}
