package com.sysadmindoc.alarmclock.domain.session

import android.app.AlarmManager
import android.app.Application
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.OneTimeWorkRequest
import androidx.work.Operation
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.google.common.util.concurrent.ListenableFuture
import com.squareup.moshi.Moshi
import com.sysadmindoc.alarmclock.data.backup.RecoveryOutcome
import com.sysadmindoc.alarmclock.data.backup.RestoreJournalCoordinator
import com.sysadmindoc.alarmclock.data.local.AlarmDatabase
import com.sysadmindoc.alarmclock.data.local.DurableOperationIntentDao
import com.sysadmindoc.alarmclock.data.local.IssuedOccurrenceDao
import com.sysadmindoc.alarmclock.data.local.entity.AlarmIncidentEvent
import com.sysadmindoc.alarmclock.data.local.entity.AlarmSessionEntity
import com.sysadmindoc.alarmclock.data.local.entity.DurableOperationIntent
import com.sysadmindoc.alarmclock.data.local.entity.IssueSlot
import com.sysadmindoc.alarmclock.data.local.entity.IssuedOccurrence
import com.sysadmindoc.alarmclock.data.local.entity.ScheduleAuthorityMeta
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.data.preferences.AppSettings
import com.sysadmindoc.alarmclock.data.preferences.PreferencesManager
import com.sysadmindoc.alarmclock.data.repository.AlarmIncidentRepository
import com.sysadmindoc.alarmclock.data.repository.AlarmRepository
import com.sysadmindoc.alarmclock.data.repository.AlarmSessionRepository
import com.sysadmindoc.alarmclock.data.repository.HolidayReconcileCoordinator
import com.sysadmindoc.alarmclock.data.repository.HolidayReconcileResult
import com.sysadmindoc.alarmclock.data.repository.HolidayRepository
import com.sysadmindoc.alarmclock.data.repository.WeatherRepository
import com.sysadmindoc.alarmclock.domain.AlarmScheduler
import com.sysadmindoc.alarmclock.domain.CanonicalSnoozeArmOutcome
import com.sysadmindoc.alarmclock.domain.CanonicalSnoozeRecoveryAction
import com.sysadmindoc.alarmclock.domain.CanonicalSnoozeRecoveryClass
import com.sysadmindoc.alarmclock.domain.CanonicalSnoozeRecoverySweepOutcome
import com.sysadmindoc.alarmclock.domain.CanonicalSnoozeScheduleRequest
import com.sysadmindoc.alarmclock.domain.NextAlarmCalculator
import com.sysadmindoc.alarmclock.domain.ProductionSchedulingRoute
import com.sysadmindoc.alarmclock.domain.ProductionSchedulingRouteAuthority
import com.sysadmindoc.alarmclock.domain.ScheduleAuthorityOwner
import com.sysadmindoc.alarmclock.receiver.AlarmReceiver
import com.sysadmindoc.alarmclock.worker.BootRescheduleWorker
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.spyk
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager
import java.io.File
import java.time.DayOfWeek
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class CanonicalSnoozePostRestoreEnqueueSafetyTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var dbFile: File
    private var fileDb: AlarmDatabase? = null

    private lateinit var inactiveAuthority: SessionRuntimeBridgeAuthority
    private lateinit var activeAuthority: SessionRuntimeBridgeAuthority

    private val baseWallMs = 1_870_000_000_000L
    private val baseElapsedMs = 900_000L
    private val baseBootCount = 12L

    private class TestListenableFuture<T> : ListenableFuture<T> {
        private val delegate = CompletableFuture<T>()
        private val listeners = CopyOnWriteArrayList<Pair<Runnable, Executor>>()

        fun complete(value: T) {
            if (delegate.complete(value)) {
                fireListeners()
            }
        }

        fun completeExceptionally(error: Throwable) {
            if (delegate.completeExceptionally(error)) {
                fireListeners()
            }
        }

        private fun fireListeners() {
            listeners.forEach { (listener, executor) ->
                executor.execute(listener)
            }
        }

        override fun addListener(listener: Runnable, executor: Executor) {
            if (delegate.isDone) {
                executor.execute(listener)
            } else {
                listeners.add(listener to executor)
                if (delegate.isDone && listeners.remove(listener to executor)) {
                    executor.execute(listener)
                }
            }
        }

        override fun cancel(mayInterruptIfRunning: Boolean): Boolean {
            val cancelled = delegate.cancel(mayInterruptIfRunning)
            if (cancelled) fireListeners()
            return cancelled
        }

        override fun isCancelled(): Boolean = delegate.isCancelled
        override fun isDone(): Boolean = delegate.isDone
        override fun get(): T = delegate.get()
        override fun get(timeout: Long, unit: TimeUnit): T = delegate.get(timeout, unit)
    }

    private fun testOperation(future: ListenableFuture<Operation.State.SUCCESS>): Operation {
        return object : Operation {
            override fun getState(): LiveData<Operation.State> =
                MutableLiveData(Operation.IN_PROGRESS)

            override fun getResult(): ListenableFuture<Operation.State.SUCCESS> = future
        }
    }

    private data class FileDbHandle(
        val db: AlarmDatabase,
        val alarmRepo: AlarmRepository,
        val sessionRepo: AlarmSessionRepository,
        val issuedDao: IssuedOccurrenceDao,
        val durableDao: DurableOperationIntentDao,
        val incidentRepo: AlarmIncidentRepository,
        val activeBridge: AlarmSessionRuntimeBridge,
        val calculator: NextAlarmCalculator,
        val prefs: PreferencesManager,
        val scheduler: AlarmScheduler
    )

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        clearJournalFiles()
        clearScheduledAlarms()
        dbFile = tempFolder.newFile("x1_a1_test.db")
        inactiveAuthority = SessionRuntimeBridgeAuthority()
        activeAuthority = SessionRuntimeBridgeAuthority.createTestActiveAuthority()
    }

    @After
    fun tearDown() {
        runCatching { unmockkStatic(PendingIntent::class) }
        runCatching { unmockkStatic(WorkManager::class) }
        clearJournalFiles()
        clearScheduledAlarms()
        fileDb?.let { if (it.isOpen) it.close() }
        fileDb = null
    }

    private fun openFreshFileHandle(
        calculator: NextAlarmCalculator = mockk(relaxed = true)
    ): FileDbHandle {
        fileDb?.let { if (it.isOpen) it.close() }
        val db = Room.databaseBuilder(context, AlarmDatabase::class.java, dbFile.absolutePath)
            .allowMainThreadQueries()
            .build()
        fileDb = db
        val alarmRepo = AlarmRepository(db, db.alarmDao(), db.alarmGroupDao())
        val sessionRepo = AlarmSessionRepository(db.alarmSessionDao())
        val issuedDao = db.issuedOccurrenceDao()
        val durableDao = db.durableOperationIntentDao()
        val incidentRepo = AlarmIncidentRepository(db.alarmIncidentEventDao(), context)
        val engine = AlarmSessionTransitionEngine(sessionRepo)
        val bridge = AlarmSessionRuntimeBridge(
            authority = activeAuthority,
            repository = sessionRepo,
            transitionEngine = engine,
            inactiveAdapter = AlarmSessionInactiveAdapter,
            issuedOccurrenceDao = issuedDao,
            durableOperationIntentDao = durableDao
        )
        val prefs = mockk<PreferencesManager>(relaxed = true).apply {
            every { isSettingsLoaded } returns true
            every { getCachedSettings() } returns AppSettings(showAlarmClockIcon = false)
            coEvery { getCurrentSettings() } returns AppSettings(showAlarmClockIcon = false)
            coEvery { update(any()) } returns Unit
        }
        val owner = ScheduleAuthorityOwner(
            authorityDao = db.scheduleAuthorityDao(),
            mainSlotApplier = { true },
            exactPermissionChecker = { true },
            context = context
        )
        val scheduler = AlarmScheduler(
            context = context,
            repository = alarmRepo,
            calculator = calculator,
            preferencesManager = prefs,
            holidayRepository = mockk<HolidayRepository>(relaxed = true),
            alarmIncidentRepository = incidentRepo,
            weatherRepository = mockk<WeatherRepository>(relaxed = true),
            scheduleAuthorityOwnerProvider = { owner },
            routeAuthority = ProductionSchedulingRouteAuthority()
        )
        return FileDbHandle(
            db = db,
            alarmRepo = alarmRepo,
            sessionRepo = sessionRepo,
            issuedDao = issuedDao,
            durableDao = durableDao,
            incidentRepo = incidentRepo,
            activeBridge = bridge,
            calculator = calculator,
            prefs = prefs,
            scheduler = scheduler
        )
    }

    private fun clearJournalFiles() {
        File(context.filesDir, RestoreJournalCoordinator.JOURNAL_FILENAME).delete()
        File(context.filesDir, "${RestoreJournalCoordinator.JOURNAL_FILENAME}.bak").delete()
    }

    @Suppress("DEPRECATION")
    private fun clearScheduledAlarms() {
        val shadowAm = shadowOf(context.getSystemService(Context.ALARM_SERVICE) as AlarmManager)
        while (shadowAm.peekNextScheduledAlarm() != null) {
            shadowAm.getNextScheduledAlarm()
        }
    }

    private fun lookupSnoozePiNoCreate(alarmId: Long, token: String): PendingIntent? {
        val intent = Intent(context, AlarmReceiver::class.java).apply {
            action = "com.sysadmindoc.alarmclock.ALARM_FIRE"
            data = Uri.parse(
                "alarmclock://alarm/issue?alarmId=$alarmId&token=${Uri.encode(token)}"
            )
        }
        return PendingIntent.getBroadcast(
            context,
            80001,
            intent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun initTestWorkManager(
        executor: Executor,
        schedulerProvider: () -> AlarmScheduler,
        authorityProvider: () -> SessionRuntimeBridgeAuthority?,
        onWorkerConstructed: ((BootRescheduleWorker) -> Unit)? = null
    ) {
        val factory = object : WorkerFactory() {
            override fun createWorker(
                appContext: Context,
                workerClassName: String,
                workerParameters: WorkerParameters
            ): ListenableWorker? {
                if (workerClassName != BootRescheduleWorker::class.java.name) return null
                val auth = authorityProvider()
                return BootRescheduleWorker(
                    context = appContext,
                    workerParams = workerParameters,
                    alarmScheduler = schedulerProvider(),
                    routeAuthority = ProductionSchedulingRouteAuthority(),
                    sessionRuntimeBridgeAuthority = auth
                ).also { worker ->
                    worker.allowPartialCanonicalTestHarness = (auth?.isBridgeActive() == true)
                    onWorkerConstructed?.invoke(worker)
                }
            }
        }
        val config = Configuration.Builder()
            .setExecutor(executor)
            .setTaskExecutor(executor)
            .setWorkerFactory(factory)
            .build()
        WorkManagerTestInitHelper.initializeTestWorkManager(context, config)
    }

    private suspend fun ensureMeta(db: AlarmDatabase, restoreEpoch: Long = 7L) {
        db.scheduleAuthorityDao().insertMeta(
            ScheduleAuthorityMeta(
                id = 1,
                restoreEpoch = restoreEpoch,
                bootstrapState = "INITIALIZED"
            )
        )
    }

    private suspend fun insertNormalAlarm(
        db: AlarmDatabase,
        id: Long,
        generation: Int = 1,
        revision: Int = 1,
        nextTriggerTime: Long = baseWallMs + 86_400_000L,
        restoreEpoch: Long = 7L
    ): Alarm {
        ensureMeta(db, restoreEpoch)
        val alarm = Alarm(
            id = id,
            hour = 7,
            minute = 0,
            repeatDays = DayOfWeek.entries.toSet(),
            scheduleKind = Alarm.SCHEDULE_KIND_REPEATING,
            kind = Alarm.KIND_NORMAL,
            isEnabled = true,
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
        bridge: AlarmSessionRuntimeBridge,
        alarm: Alarm,
        scheduledAt: Long = baseWallMs,
        nowMs: Long = baseWallMs + 1_000L
    ): AlarmSessionEntity {
        val outcome = bridge.onStart(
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
        return ((outcome as SessionBridgeOutcome.CanonicalResult).outcome as SessionTransitionOutcome.Success).session
    }

    private suspend fun insertR02Witness(
        handle: FileDbHandle,
        alarm: Alarm,
        snoozeAt: Long,
        token: String
    ): AlarmSessionEntity {
        val session = admitFiringSession(handle.activeBridge, alarm)
        val armOutcome = handle.scheduler.scheduleCanonicalSnoozeTokenized(
            bridgeAuthority = activeAuthority,
            request = CanonicalSnoozeScheduleRequest(
                sessionId = session.sessionId,
                sessionAdmissionKey = session.admissionKey,
                alarmId = alarm.id,
                snoozeAtMillis = snoozeAt,
                snoozeIssueToken = token,
                originalFireId = session.fireId,
                originalScheduledAt = session.canonicalBaseTriggerMs,
                expectedAlarmGeneration = alarm.generation,
                expectedSessionRevision = session.revision,
                nowMs = baseWallMs + 2_000L
            )
        )
        assertTrue("Expected Armed, got $armOutcome", armOutcome is CanonicalSnoozeArmOutcome.Armed)
        return session
    }

    private suspend fun armAndTransitionToSnoozed(
        handle: FileDbHandle,
        alarm: Alarm,
        snoozeAt: Long,
        token: String
    ): AlarmSessionEntity {
        val session = insertR02Witness(handle, alarm, snoozeAt, token)
        val snoozeOutcome = handle.activeBridge.onSnooze(
            BridgeSnoozeRequest(
                sessionId = session.sessionId,
                expectedVersion = session.sessionVersion,
                expectedState = session.sessionState,
                expectedAdmissionKey = session.admissionKey,
                expectedGeneration = alarm.generation,
                expectedRevision = session.revision,
                nowWallClockMs = baseWallMs + 2_500L,
                elapsedRealtimeMs = baseElapsedMs + 2_500L,
                bootCount = baseBootCount,
                targetRefireEpochMs = snoozeAt,
                osRegistrationProof = OsSnoozeRegistrationProof.Proven(snoozeAt, token)
            )
        )
        return ((snoozeOutcome as SessionBridgeOutcome.CanonicalResult).outcome as SessionTransitionOutcome.Success).session
    }

    private fun buildCoordinator(
        handle: FileDbHandle,
        authority: SessionRuntimeBridgeAuthority,
        holidayReconcileCoordinator: HolidayReconcileCoordinator? = null
    ): RestoreJournalCoordinator {
        return RestoreJournalCoordinator(
            context = context,
            database = handle.db,
            preferencesManager = handle.prefs,
            alarmScheduler = handle.scheduler,
            moshi = Moshi.Builder().build(),
            holidayReconcileCoordinator = holidayReconcileCoordinator
        ).also { coord ->
            coord.javaClass.declaredFields.firstOrNull {
                it.name == "testSessionRuntimeBridgeAuthorityOverride"
            }?.let { field ->
                field.isAccessible = true
                field.set(coord, authority)
            }
        }
    }

    private fun readRecoveryMutex(coordinator: RestoreJournalCoordinator): Mutex {
        val field = coordinator.javaClass.getDeclaredField("recoveryMutex")
        field.isAccessible = true
        return field.get(coordinator) as Mutex
    }

    // A01: Enqueue Operation completes asynchronously -> Enqueued reported ONLY AFTER Operation.result completes
    @Test
    fun A01_enqueueOperationCompletesSuccessfully_onlyEnqueuedAfterOperationCompletes() = runBlocking {
        val h1 = openFreshFileHandle()
        val alarm = insertNormalAlarm(h1.db, id = 301L)
        val pendingFuture = TestListenableFuture<Operation.State.SUCCESS>()
        val enqueueCalled = CountDownLatch(1)
        val capturedWorkName = AtomicReference<String?>(null)

        val mockWm = mockk<WorkManager>(relaxed = true)
        every {
            mockWm.enqueueUniqueWork(
                match<String> { it == BootRescheduleWorker.WORK_NAME || it == "post_restore_boot_reschedule_alarms" },
                any<ExistingWorkPolicy>(),
                any<OneTimeWorkRequest>()
            )
        } answers {
            capturedWorkName.set(firstArg())
            enqueueCalled.countDown()
            testOperation(pendingFuture)
        }
        mockkStatic(WorkManager::class)
        every { WorkManager.getInstance(any()) } returns mockWm

        val coordinator = buildCoordinator(h1, activeAuthority)
        coordinator.prepareTransaction(AppSettings(), listOf(alarm), emptyList())
        coordinator.markCommitted()

        val deferred = async(start = CoroutineStart.UNDISPATCHED) {
            coordinator.checkAndRecover()
        }

        withTimeout(5_000L) {
            while (enqueueCalled.count > 0L) delay(5L)
        }
        assertFalse("checkAndRecover must suspend until Operation completes", deferred.isCompleted)
        assertNull("Enqueued must NOT be reported before Operation completion", coordinator.lastPostRestoreEnqueueOutcome)

        val bg = Executors.newSingleThreadExecutor()
        try {
            bg.execute {
                pendingFuture.complete(Operation.SUCCESS)
            }
            val outcome = withTimeout(5_000L) { deferred.await() }
            assertEquals(RecoveryOutcome.RECOVERED_NEW, outcome)
            assertEquals(BootRescheduleWorker.PostRestoreEnqueueOutcome.Enqueued, coordinator.lastPostRestoreEnqueueOutcome)
            assertEquals("post_restore_boot_reschedule_alarms", capturedWorkName.get())
        } finally {
            bg.shutdownNow()
        }
    }

    // A02: Enqueue Operation fails asynchronously -> recorded as EnqueueFailed without faking restore failure
    @Test
    fun A02_enqueueOperationFailsAsynchronously_recordedAsEnqueueFailed() = runBlocking {
        val h1 = openFreshFileHandle()
        val alarm = insertNormalAlarm(h1.db, id = 302L)
        val failingFuture = TestListenableFuture<Operation.State.SUCCESS>()
        val enqueueCalled = CountDownLatch(1)

        val mockWm = mockk<WorkManager>(relaxed = true)
        every {
            mockWm.enqueueUniqueWork(
                match<String> { it == BootRescheduleWorker.WORK_NAME || it == "post_restore_boot_reschedule_alarms" },
                any<ExistingWorkPolicy>(),
                any<OneTimeWorkRequest>()
            )
        } answers {
            enqueueCalled.countDown()
            testOperation(failingFuture)
        }
        mockkStatic(WorkManager::class)
        every { WorkManager.getInstance(any()) } returns mockWm

        val coordinator = buildCoordinator(h1, activeAuthority)
        coordinator.prepareTransaction(AppSettings(), listOf(alarm), emptyList())
        coordinator.markCommitted()

        val bg = Executors.newSingleThreadExecutor()
        try {
            val deferred = async(start = CoroutineStart.UNDISPATCHED) {
                coordinator.checkAndRecover()
            }
            withTimeout(5_000L) {
                while (enqueueCalled.count > 0L) delay(5L)
            }
            bg.execute {
                failingFuture.completeExceptionally(IllegalStateException("Async WorkManager DB write failed"))
            }

            val outcome = withTimeout(5_000L) { deferred.await() }
            assertEquals(RecoveryOutcome.RECOVERED_NEW, outcome)
            assertFalse("Finalized restore journal must remain deleted", coordinator.hasUnresolvedJournal())
            val enqueueOutcome = coordinator.lastPostRestoreEnqueueOutcome
            assertTrue("Expected EnqueueFailed, got $enqueueOutcome", enqueueOutcome is BootRescheduleWorker.PostRestoreEnqueueOutcome.EnqueueFailed)
            val failed = enqueueOutcome as BootRescheduleWorker.PostRestoreEnqueueOutcome.EnqueueFailed
            assertTrue(failed.cause is IllegalStateException)
            assertTrue(failed.cause.message?.contains("Async WorkManager DB write failed") == true)

            val incidents = h1.db.alarmIncidentEventDao().getRecent(20)
                .filter { it.reasonCode == "CANONICAL_SNOOZE_POST_RESTORE_ENQUEUE_FAILED" }
            assertTrue("Expected EnqueueFailed diagnostic incident", incidents.isNotEmpty())
            assertEquals(AlarmIncidentEvent.STATUS_FAILED, incidents.first().status)
        } finally {
            bg.shutdownNow()
        }
    }

    // A03: Enqueue CancellationException propagates (both future cancellation and caller cancellation)
    @Test
    fun A03_enqueueCancellationExceptionPropagates() = runBlocking {
        // Case 1: Operation future cancelled asynchronously
        val h1 = openFreshFileHandle()
        val alarm = insertNormalAlarm(h1.db, id = 303L)
        val cancelledFuture = TestListenableFuture<Operation.State.SUCCESS>()
        val enqueueCalled1 = CountDownLatch(1)

        val mockWm = mockk<WorkManager>(relaxed = true)
        every {
            mockWm.enqueueUniqueWork(
                match<String> { it == BootRescheduleWorker.WORK_NAME || it == "post_restore_boot_reschedule_alarms" },
                any<ExistingWorkPolicy>(),
                any<OneTimeWorkRequest>()
            )
        } answers {
            enqueueCalled1.countDown()
            testOperation(cancelledFuture)
        }
        mockkStatic(WorkManager::class)
        every { WorkManager.getInstance(any()) } returns mockWm

        val coordinator = buildCoordinator(h1, activeAuthority)
        coordinator.prepareTransaction(AppSettings(), listOf(alarm), emptyList())
        coordinator.markCommitted()

        val bg = Executors.newSingleThreadExecutor()
        try {
            val deferred1 = async(start = CoroutineStart.UNDISPATCHED) {
                coordinator.checkAndRecover()
            }
            withTimeout(5_000L) {
                while (enqueueCalled1.count > 0L) delay(5L)
            }
            bg.execute { cancelledFuture.cancel(false) }

            var caught1: CancellationException? = null
            try {
                withTimeout(5_000L) { deferred1.await() }
            } catch (e: CancellationException) {
                caught1 = e
            }
            assertNotNull("Future CancellationException must propagate, not collapse into EnqueueFailed", caught1)
            assertNull(coordinator.lastPostRestoreEnqueueOutcome)

            // Case 2: Caller coroutine cancelled while awaiting pending Operation
            val pendingFuture2 = TestListenableFuture<Operation.State.SUCCESS>()
            val enqueueCalled2 = CountDownLatch(1)
            every {
                mockWm.enqueueUniqueWork(
                    match<String> { it == BootRescheduleWorker.WORK_NAME || it == "post_restore_boot_reschedule_alarms" },
                    any<ExistingWorkPolicy>(),
                    any<OneTimeWorkRequest>()
                )
            } answers {
                enqueueCalled2.countDown()
                testOperation(pendingFuture2)
            }
            coordinator.prepareTransaction(AppSettings(), listOf(alarm), emptyList())
            coordinator.markCommitted()

            val deferred2 = async(start = CoroutineStart.UNDISPATCHED) {
                coordinator.checkAndRecover()
            }
            withTimeout(5_000L) {
                while (enqueueCalled2.count > 0L) delay(5L)
            }
            deferred2.cancel(CancellationException("Caller cancelled during enqueue await"))
            var caught2: CancellationException? = null
            try {
                withTimeout(5_000L) { deferred2.await() }
            } catch (e: CancellationException) {
                caught2 = e
            }
            assertNotNull("Caller CancellationException must propagate", caught2)
            assertNull(coordinator.lastPostRestoreEnqueueOutcome)
        } finally {
            bg.shutdownNow()
        }
    }

    // A04: Restore mutex released BEFORE awaiting Operation completion & calling thread is never blocked
    @Test
    fun A04_restoreMutexReleasedBeforeAwait_nonBlockingOnCallingThread() = runBlocking {
        val h1 = openFreshFileHandle()
        val alarm = insertNormalAlarm(h1.db, id = 304L)
        val pendingFuture = TestListenableFuture<Operation.State.SUCCESS>()
        val enqueueCalled = CountDownLatch(1)

        val mockWm = mockk<WorkManager>(relaxed = true)
        every {
            mockWm.enqueueUniqueWork(
                match<String> { it == BootRescheduleWorker.WORK_NAME || it == "post_restore_boot_reschedule_alarms" },
                any<ExistingWorkPolicy>(),
                any<OneTimeWorkRequest>()
            )
        } answers {
            enqueueCalled.countDown()
            testOperation(pendingFuture)
        }
        mockkStatic(WorkManager::class)
        every { WorkManager.getInstance(any()) } returns mockWm

        val coordinator = buildCoordinator(h1, activeAuthority)
        val recoveryMutex = readRecoveryMutex(coordinator)
        coordinator.prepareTransaction(AppSettings(), listOf(alarm), emptyList())
        coordinator.markCommitted()

        // Run on the single runBlocking thread; if await blocked the thread, concurrent checkAndRecover() below would hang!
        val firstJob = async {
            coordinator.checkAndRecover()
        }
        withTimeout(5_000L) {
            while (enqueueCalled.count > 0L) {
                delay(5L)
            }
        }
        assertFalse("firstJob must remain suspended waiting on Operation", firstJob.isCompleted)
        assertFalse("recoveryMutex MUST be released before awaiting Operation completion", recoveryMutex.isLocked)

        // Prove recoveryMutex is genuinely free on the same thread while firstJob awaits Operation
        val concurrentOutcome = withTimeout(2_000L) {
            coordinator.checkAndRecover()
        }
        assertEquals(RecoveryOutcome.NONE, concurrentOutcome)

        pendingFuture.complete(Operation.SUCCESS)
        assertEquals(RecoveryOutcome.RECOVERED_NEW, withTimeout(5_000L) { firstJob.await() })
        assertEquals(BootRescheduleWorker.PostRestoreEnqueueOutcome.Enqueued, coordinator.lastPostRestoreEnqueueOutcome)
    }

    // A05: Original WORK_NAME + REPLACE does NOT cancel pending/queued post-restore recovery
    @Test
    fun A05_originalWorkNameReplaceDoesNotCancelPostRestoreRecovery() = runBlocking {
        val h1 = openFreshFileHandle()
        val alarm = insertNormalAlarm(h1.db, id = 305L)
        val snoozeAt = baseWallMs + 600_000L
        val token = "tok-a05-${UUID.randomUUID()}"
        insertR02Witness(h1, alarm, snoozeAt, token)

        val coordinator = buildCoordinator(h1, activeAuthority)
        coordinator.prepareTransaction(AppSettings(), listOf(alarm), emptyList())

        val wBootStarted = CountDownLatch(1)
        val allowWBootFinish = CountDownLatch(1)
        val postRestoreCompleted = CountDownLatch(1)
        val postRestoreSweeps = CopyOnWriteArrayList<CanonicalSnoozeRecoverySweepOutcome>()
        val singleThreadExecutor = Executors.newSingleThreadExecutor()
        try {
            initTestWorkManager(
                executor = singleThreadExecutor,
                schedulerProvider = { h1.scheduler },
                authorityProvider = { activeAuthority },
                onWorkerConstructed = { worker ->
                    val sourceAction = worker.inputData.getString("source_action").orEmpty()
                    worker.onCanonicalSnoozeRecoveryOutcome = { sweep ->
                        if (sourceAction == Intent.ACTION_BOOT_COMPLETED) {
                            wBootStarted.countDown()
                            allowWBootFinish.await(5, TimeUnit.SECONDS)
                        } else if (sourceAction == BootRescheduleWorker.ACTION_RESTORE_FINALIZED) {
                            postRestoreSweeps.add(sweep)
                            postRestoreCompleted.countDown()
                        }
                    }
                }
            )

            // W_boot starts on WORK_NAME while journal is PREPARED (fence active)
            BootRescheduleWorker.enqueue(context, Intent.ACTION_BOOT_COMPLETED, forceRecalculate = false)
            assertTrue("Initial BOOT_COMPLETED worker did not start", wBootStarted.await(5, TimeUnit.SECONDS))

            // Restore commits and finalizes -> enqueues post-restore work onto isolated unique work name
            coordinator.markCommitted()
            assertEquals(RecoveryOutcome.RECOVERED_NEW, coordinator.checkAndRecover())
            assertEquals(BootRescheduleWorker.PostRestoreEnqueueOutcome.Enqueued, coordinator.lastPostRestoreEnqueueOutcome)

            // Another caller invokes BootRescheduleWorker.enqueue (WORK_NAME + REPLACE) while post-restore work is queued!
            BootRescheduleWorker.enqueue(context, Intent.ACTION_TIME_CHANGED, forceRecalculate = true)

            // Post-restore unique work MUST NOT be cancelled by WORK_NAME + REPLACE
            val postRestoreInfosBefore = WorkManager.getInstance(context)
                .getWorkInfosForUniqueWork(BootRescheduleWorker.POST_RESTORE_WORK_NAME)
                .get()
            assertTrue(
                "Expected isolated post_restore_boot_reschedule_alarms work to be queued",
                postRestoreInfosBefore.isNotEmpty()
            )
            assertTrue(
                "Post-restore unique work must NOT be cancelled by WORK_NAME REPLACE",
                postRestoreInfosBefore.none { it.state == WorkInfo.State.CANCELLED }
            )

            allowWBootFinish.countDown()
            assertTrue("Post-restore worker did not run after WORK_NAME REPLACE", postRestoreCompleted.await(5, TimeUnit.SECONDS))
            withTimeout(5_000L) {
                while (
                    WorkManager.getInstance(context)
                        .getWorkInfosForUniqueWork(BootRescheduleWorker.POST_RESTORE_WORK_NAME)
                        .get()
                        .any { !it.state.isFinished }
                ) {
                    delay(10L)
                }
            }
            val completed = postRestoreSweeps.single() as CanonicalSnoozeRecoverySweepOutcome.Completed
            assertEquals(1, completed.cleanedCount)
            assertNull(lookupSnoozePiNoCreate(alarm.id, token))
            assertEquals(IssuedOccurrence.STATUS_REVOKED, h1.issuedDao.getOccurrence(token)?.status)
        } finally {
            allowWBootFinish.countDown()
            singleThreadExecutor.shutdownNow()
        }
    }

    // A06: Repeated finalization is idempotent with no circular re-enqueue and no retry storm
    @Test
    fun A06_repeatedFinalizeIsIdempotent_noCircularReEnqueueOrRetryStorm() = runBlocking {
        val h1 = openFreshFileHandle()
        val alarmR02 = insertNormalAlarm(h1.db, id = 306L)
        val alarmR03 = insertNormalAlarm(h1.db, id = 307L)
        val tokenR02 = "tok-a06-r02-${UUID.randomUUID()}"
        val tokenR03 = "tok-a06-r03-${UUID.randomUUID()}"
        insertR02Witness(h1, alarmR02, baseWallMs + 600_000L, tokenR02)
        armAndTransitionToSnoozed(h1, alarmR03, baseWallMs + 660_000L, tokenR03)
        // Wipe R03 OS PI so OS_REGISTRATION_MISSING is exercised without causing retry storm
        lookupSnoozePiNoCreate(alarmR03.id, tokenR03)?.cancel()

        val workerRuns = AtomicInteger(0)
        val sweeps = CopyOnWriteArrayList<CanonicalSnoozeRecoverySweepOutcome.Completed>()
        initTestWorkManager(
            executor = SynchronousExecutor(),
            schedulerProvider = { h1.scheduler },
            authorityProvider = { activeAuthority },
            onWorkerConstructed = { worker ->
                worker.onCanonicalSnoozeRecoveryOutcome = { sweep ->
                    if (sweep is CanonicalSnoozeRecoverySweepOutcome.Completed) {
                        sweeps.add(sweep)
                    }
                    workerRuns.incrementAndGet()
                }
            }
        )

        val coordinator = buildCoordinator(h1, activeAuthority)
        coordinator.prepareTransaction(AppSettings(), listOf(alarmR02, alarmR03), emptyList())
        coordinator.markCommitted()
        assertEquals(RecoveryOutcome.RECOVERED_NEW, coordinator.checkAndRecover())
        withTimeout(5_000L) {
            while (workerRuns.get() < 1) delay(10L)
        }
        delay(100L)
        assertEquals("Worker must run once per finalize (no circular re-enqueue or retry storm)", 1, workerRuns.get())

        coordinator.prepareTransaction(AppSettings(), listOf(alarmR02, alarmR03), emptyList())
        coordinator.markCommitted()
        assertEquals(RecoveryOutcome.RECOVERED_NEW, coordinator.checkAndRecover())
        withTimeout(5_000L) {
            while (workerRuns.get() < 2) delay(10L)
        }
        delay(100L)
        assertEquals(2, workerRuns.get())
        assertEquals(1, sweeps[0].cleanedCount)
        assertEquals(1, sweeps[0].osRegistrationMissingCount)
        assertEquals(0, sweeps[1].cleanedCount)
        assertEquals(1, sweeps[1].alreadyCleanCount)
        assertEquals(1, sweeps[1].osRegistrationMissingCount)
    }

    // A07: No journal -> RecoveryOutcome.NONE and zero re-enqueue
    @Test
    fun A07_noJournal_noReEnqueue() = runBlocking {
        val h1 = openFreshFileHandle()
        val mockWm = mockk<WorkManager>(relaxed = true)
        mockkStatic(WorkManager::class)
        every { WorkManager.getInstance(any()) } returns mockWm

        val coordinator = buildCoordinator(h1, activeAuthority)
        assertFalse(coordinator.hasUnresolvedJournal())

        val outcome = coordinator.checkAndRecover()
        assertEquals(RecoveryOutcome.NONE, outcome)
        assertNull(coordinator.lastPostRestoreEnqueueOutcome)
        verify(exactly = 0) {
            mockWm.enqueueUniqueWork(
                match<String> { it == BootRescheduleWorker.WORK_NAME || it == "post_restore_boot_reschedule_alarms" },
                any<ExistingWorkPolicy>(),
                any<OneTimeWorkRequest>()
            )
        }
    }

    // A08: Restore Pending (PENDING_RETRY) -> zero re-enqueue while journal still exists
    @Test
    fun A08_restorePending_noReEnqueue() = runBlocking {
        val h1 = openFreshFileHandle()
        val alarm = insertNormalAlarm(h1.db, id = 308L)
        val mockHoliday = mockk<HolidayReconcileCoordinator>(relaxed = true)
        coEvery {
            mockHoliday.reconcile(any(), any(), any(), any())
        } returns HolidayReconcileResult.PendingRetry(1, IllegalStateException("Simulated holiday retry"))

        val mockWm = mockk<WorkManager>(relaxed = true)
        mockkStatic(WorkManager::class)
        every { WorkManager.getInstance(any()) } returns mockWm

        val coordinator = buildCoordinator(h1, activeAuthority, holidayReconcileCoordinator = mockHoliday)
        coordinator.prepareTransaction(AppSettings(), listOf(alarm), emptyList())
        coordinator.markCommitted()

        val outcome = coordinator.checkAndRecover()
        assertEquals(RecoveryOutcome.PENDING_RETRY, outcome)
        assertTrue("Journal must still exist on PENDING_RETRY", coordinator.hasUnresolvedJournal())
        assertNull(coordinator.lastPostRestoreEnqueueOutcome)
        verify(exactly = 0) {
            mockWm.enqueueUniqueWork(
                match<String> { it == BootRescheduleWorker.WORK_NAME || it == "post_restore_boot_reschedule_alarms" },
                any<ExistingWorkPolicy>(),
                any<OneTimeWorkRequest>()
            )
        }
    }

    // A09: Production OFF -> zero WorkManager enqueue & zero canonical IO
    @Test
    fun A09_productionOff_zeroWorkManagerEnqueue() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AlarmDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            ensureMeta(db, restoreEpoch = 7L)
            val alarm = insertNormalAlarm(db, id = 309L)
            val spyIssued = spyk(db.issuedOccurrenceDao())
            val spyDurable = spyk(db.durableOperationIntentDao())
            val spySession = spyk(db.alarmSessionDao())
            val spyDb = spyk(db)
            every { spyDb.issuedOccurrenceDao() } returns spyIssued
            every { spyDb.durableOperationIntentDao() } returns spyDurable
            every { spyDb.alarmSessionDao() } returns spySession

            val alarmRepo = AlarmRepository(spyDb, spyDb.alarmDao(), spyDb.alarmGroupDao())
            val prefs = mockk<PreferencesManager>(relaxed = true).apply {
                every { isSettingsLoaded } returns true
                every { getCachedSettings() } returns AppSettings(showAlarmClockIcon = false)
                coEvery { getCurrentSettings() } returns AppSettings(showAlarmClockIcon = false)
                coEvery { update(any()) } returns Unit
            }
            val scheduler = AlarmScheduler(
                context = context,
                repository = alarmRepo,
                calculator = mockk(relaxed = true),
                preferencesManager = prefs,
                holidayRepository = mockk(relaxed = true),
                alarmIncidentRepository = AlarmIncidentRepository(db.alarmIncidentEventDao(), context),
                weatherRepository = mockk(relaxed = true),
                routeAuthority = ProductionSchedulingRouteAuthority()
            )

            val mockWm = mockk<WorkManager>(relaxed = true)
            mockkStatic(WorkManager::class)
            every { WorkManager.getInstance(any()) } returns mockWm

            val coordinator = RestoreJournalCoordinator(
                context = context,
                database = spyDb,
                preferencesManager = prefs,
                alarmScheduler = scheduler,
                moshi = Moshi.Builder().build()
            )
            coordinator.prepareTransaction(AppSettings(), listOf(alarm), emptyList())
            coordinator.markCommitted()

            assertEquals(RecoveryOutcome.RECOVERED_NEW, coordinator.checkAndRecover())
            assertNull(coordinator.lastPostRestoreEnqueueOutcome)
            assertEquals(ProductionSchedulingRoute.LEGACY_ONLY, ProductionSchedulingRouteAuthority().currentRoute)
            assertFalse(inactiveAuthority.isBridgeActive())
            verify(exactly = 0) {
                mockWm.enqueueUniqueWork(
                    match<String> { it == BootRescheduleWorker.WORK_NAME || it == "post_restore_boot_reschedule_alarms" },
                    any<ExistingWorkPolicy>(),
                    any<OneTimeWorkRequest>()
                )
            }
            coVerify(exactly = 0) { spyIssued.getActiveCanonicalSnoozeCandidateOccurrences() }
            coVerify(exactly = 0) { spyDurable.getSnoozeIntents() }
            coVerify(exactly = 0) { spySession.getSessionById(any()) }
        } finally {
            db.close()
        }
    }

    // A10: Existing R03 (3 classifications) and R01/R02/R04 unchanged
    @Test
    fun A10_existingR03AndR01R02R04_unchanged() = runBlocking {
        val h1 = openFreshFileHandle()
        val aR01 = insertNormalAlarm(h1.db, id = 310L)
        val aR02 = insertNormalAlarm(h1.db, id = 311L)
        val aR03Present = insertNormalAlarm(h1.db, id = 312L)
        val aR03Missing = insertNormalAlarm(h1.db, id = 313L)
        val aR03Unknown = insertNormalAlarm(h1.db, id = 314L)
        val aR04 = insertNormalAlarm(h1.db, id = 315L)

        // R01: FIRING + PREPARED + PENDING
        val sR01 = admitFiringSession(h1.activeBridge, aR01)
        val tokR01 = "tok-a10-r01-${UUID.randomUUID()}"
        h1.issuedDao.insertSlotInitial(IssueSlot(aR01.id, null, 1L))
        h1.issuedDao.insertOccurrence(
            IssuedOccurrence(
                issueToken = tokR01,
                alarmId = aR01.id,
                scheduledAt = baseWallMs + 600_000L,
                fireId = AlarmIncidentEvent.fireIdFor(aR01.id, baseWallMs + 600_000L),
                generationId = 2L,
                status = IssuedOccurrence.STATUS_PREPARED,
                outcome = IssuedOccurrence.OUTCOME_PENDING,
                alarmGeneration = aR01.generation,
                authorityInstanceToken = sR01.admissionKey,
                restoreEpoch = 7L,
                scheduleRevision = sR01.revision.toLong(),
                definitionRevision = 0L,
                createdAt = baseWallMs + 2_000L,
                updatedAt = baseWallMs + 2_000L
            )
        )
        h1.durableDao.insertValidatedIntent(
            DurableOperationIntent(
                operationToken = tokR01,
                alarmId = aR01.id,
                operationEpoch = baseWallMs + 2_000L,
                incarnationId = sR01.sessionId,
                operationKind = "SNOOZE",
                expectedOwnerToken = sR01.admissionKey,
                expectedScheduleRevision = sR01.revision.toLong(),
                expectedRestoreEpoch = 7L,
                phase = DurableOperationIntent.PHASE_PENDING,
                intentRevision = 1L,
                originalFireId = sR01.fireId,
                originalScheduledAt = sR01.canonicalBaseTriggerMs,
                candidateSnoozeAt = baseWallMs + 600_000L
            )
        )

        // R02: FIRING + ISSUED + PENDING
        val tokR02 = "tok-a10-r02-${UUID.randomUUID()}"
        insertR02Witness(h1, aR02, baseWallMs + 610_000L, tokR02)

        // R03 Present
        val tokR03Present = "tok-a10-r03p-${UUID.randomUUID()}"
        armAndTransitionToSnoozed(h1, aR03Present, baseWallMs + 620_000L, tokR03Present)

        // R03 Missing
        val tokR03Missing = "tok-a10-r03m-${UUID.randomUUID()}"
        armAndTransitionToSnoozed(h1, aR03Missing, baseWallMs + 630_000L, tokR03Missing)
        lookupSnoozePiNoCreate(aR03Missing.id, tokR03Missing)?.cancel()

        // R03 Unknown (per-token lookup throws)
        val tokR03Unknown = "tok-a10-r03u-${UUID.randomUUID()}"
        armAndTransitionToSnoozed(h1, aR03Unknown, baseWallMs + 640_000L, tokR03Unknown)

        // R04: COMPLETED + lingering ISSUED
        val tokR04 = "tok-a10-r04-${UUID.randomUUID()}"
        val sR04 = armAndTransitionToSnoozed(h1, aR04, baseWallMs + 650_000L, tokR04)
        h1.activeBridge.onStop(
            BridgeTerminalRequest(
                sessionId = sR04.sessionId,
                expectedVersion = sR04.sessionVersion,
                expectedState = sR04.sessionState,
                expectedAdmissionKey = sR04.admissionKey,
                expectedGeneration = sR04.generation,
                expectedRevision = sR04.revision,
                nowWallClockMs = baseWallMs + 3_000L,
                elapsedRealtimeMs = baseElapsedMs + 3_000L,
                bootCount = baseBootCount
            )
        )

        val sweepMain = h1.scheduler.recoverCanonicalSnoozeWitnesses(
            bridgeAuthority = activeAuthority
        ) as CanonicalSnoozeRecoverySweepOutcome.Completed
        val byTok = sweepMain.items.associateBy { it.snoozeIssueToken }
        assertEquals(CanonicalSnoozeRecoveryAction.COMPENSATED_AND_REVOKED, byTok.getValue(tokR01).action)
        assertEquals(CanonicalSnoozeRecoveryAction.COMPENSATED_AND_REVOKED, byTok.getValue(tokR02).action)
        assertEquals(CanonicalSnoozeRecoveryAction.RETAINED_VALID_SNOOZE, byTok.getValue(tokR03Present).action)
        assertEquals(CanonicalSnoozeRecoveryAction.OS_REGISTRATION_MISSING, byTok.getValue(tokR03Missing).action)
        assertEquals(CanonicalSnoozeRecoveryAction.COMPENSATED_AND_REVOKED, byTok.getValue(tokR04).action)
        assertEquals(CanonicalSnoozeRecoveryClass.R03_VALID_SNOOZED_RETAINED, byTok.getValue(tokR03Present).classification)
        assertEquals(CanonicalSnoozeRecoveryClass.R03_VALID_SNOOZED_RETAINED, byTok.getValue(tokR03Missing).classification)

        val sweepUnknown = h1.scheduler.recoverCanonicalSnoozeWitnesses(
            bridgeAuthority = activeAuthority,
            targetTokenFilter = tokR03Unknown,
            testOsPiLookupException = { SecurityException("Simulated PI lookup error") }
        ) as CanonicalSnoozeRecoverySweepOutcome.Completed
        assertEquals(CanonicalSnoozeRecoveryAction.OS_PRESENCE_UNKNOWN, sweepUnknown.items.single().action)
        assertEquals(0, sweepUnknown.retainedCount)
    }
}
