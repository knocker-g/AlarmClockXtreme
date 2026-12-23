package com.sysadmindoc.alarmclock.domain

import android.app.AlarmManager
import android.app.Application
import android.app.PendingIntent
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import androidx.work.Operation
import androidx.work.WorkManager
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.data.preferences.AppSettings
import com.sysadmindoc.alarmclock.data.preferences.PreferencesManager
import com.sysadmindoc.alarmclock.data.local.entity.AlarmIncidentEvent
import com.sysadmindoc.alarmclock.data.repository.AlarmIncidentRepository
import com.sysadmindoc.alarmclock.data.repository.AlarmRepository
import com.sysadmindoc.alarmclock.data.repository.HolidayRepository
import com.sysadmindoc.alarmclock.data.repository.WeatherRepository
import com.sysadmindoc.alarmclock.directboot.DirectBootAlarmCache
import com.sysadmindoc.alarmclock.directboot.DirectBootServiceTestFixture
import com.sysadmindoc.alarmclock.directboot.DirectBootAlarmReceiver
import com.sysadmindoc.alarmclock.directboot.DirectBootAlarmSnapshot
import com.sysadmindoc.alarmclock.receiver.AlarmReceiver
import com.sysadmindoc.alarmclock.service.AlarmGeneration
import com.sysadmindoc.alarmclock.service.BedtimeZenRuleManager
import com.sysadmindoc.alarmclock.service.SmartAlarmService
import com.sysadmindoc.alarmclock.widget.WidgetUpdater
import com.sysadmindoc.alarmclock.worker.FireWatchdogWorker
import com.sysadmindoc.alarmclock.worker.HueSunriseWorker
import com.sysadmindoc.alarmclock.worker.WakeConfirmOccurrenceStore
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import io.mockk.verify
import java.time.DayOfWeek
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager

/**
 * KNO-75 P0 Legacy Cancellation Rejection Regression Suite.
 *
 * Verifies that under the active LEGACY_ONLY route, stale cancellation rejections
 * (expectedGeneration / targetGen mismatch) and OS cancellation failures MUST NOT
 * fall through into DirectBoot cache/OS fallback removal or follow-up worker cleanup.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = Application::class)
class AlarmSchedulerLegacyCancelRejectionTest {

    private lateinit var context: Context
    private lateinit var repository: AlarmRepository
    private lateinit var calculator: NextAlarmCalculator
    private lateinit var preferencesManager: PreferencesManager
    private lateinit var holidayRepository: HolidayRepository
    private lateinit var incidentRepository: AlarmIncidentRepository
    private lateinit var weatherRepository: WeatherRepository
    private lateinit var workManager: WorkManager
    private lateinit var realAlarmManager: AlarmManager

    @Before
    fun setUp() {
        val baseContext: Context = ApplicationProvider.getApplicationContext()
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        realAlarmManager = baseContext.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        context = wrapWithAlarmManager(baseContext, realAlarmManager)

        DirectBootAlarmCache.clear(context)
        context.createDeviceProtectedStorageContext()
            .getSharedPreferences("direct_boot_next_alarm", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()

        repository = mockk(relaxed = true)
        calculator = mockk()
        preferencesManager = mockk()
        holidayRepository = mockk()
        incidentRepository = mockk(relaxed = true)
        weatherRepository = mockk(relaxed = true)
        workManager = mockk(relaxed = true)

        mockkStatic(WorkManager::class)
        every { WorkManager.getInstance(any<Context>()) } returns workManager
        every { workManager.cancelUniqueWork(any()) } returns mockk<Operation>(relaxed = true)
        every { workManager.cancelAllWorkByTag(any()) } returns mockk<Operation>(relaxed = true)

        mockkObject(WidgetUpdater)
        every { WidgetUpdater.requestUpdate(any()) } just Runs

        mockkObject(BedtimeZenRuleManager)
        every { BedtimeZenRuleManager.syncRule(any(), any(), any()) } returns mockk(relaxed = true)

        mockkObject(WakeConfirmOccurrenceStore)
        every { WakeConfirmOccurrenceStore.cancelAllForAlarm(any(), any()) } returns true

        coEvery { preferencesManager.getCurrentSettings() } returns AppSettings()
        every { preferencesManager.getCachedSettings() } returns AppSettings()
        coEvery { holidayRepository.isHoliday(any()) } returns false
        every { weatherRepository.getCachedWeather() } returns null
    }

    @After
    fun tearDown() {
        DirectBootAlarmCache.clear(context)
        unmockkAll()
    }

    private fun wrapWithAlarmManager(base: Context, alarmManager: AlarmManager): Context {
        val baseDe = base.createDeviceProtectedStorageContext()
        val deWrapper = object : ContextWrapper(baseDe) {
            override fun isDeviceProtectedStorage(): Boolean = true
            override fun createDeviceProtectedStorageContext(): Context = this
            override fun getSystemService(name: String): Any? {
                if (name == Context.ALARM_SERVICE) return alarmManager
                return super.getSystemService(name)
            }
        }
        return object : ContextWrapper(base) {
            override fun isDeviceProtectedStorage(): Boolean = false
            override fun createDeviceProtectedStorageContext(): Context = deWrapper
            override fun getSystemService(name: String): Any? {
                if (name == Context.ALARM_SERVICE) return alarmManager
                return super.getSystemService(name)
            }
        }
    }

    private fun newLegacyScheduler(
        ownerProvider: javax.inject.Provider<ScheduleAuthorityOwner>? = null,
        routeAuthority: ProductionSchedulingRouteAuthority = ProductionSchedulingRouteAuthority()
    ): AlarmScheduler = AlarmScheduler(
        context = context,
        repository = repository,
        calculator = calculator,
        preferencesManager = preferencesManager,
        holidayRepository = holidayRepository,
        alarmIncidentRepository = incidentRepository,
        weatherRepository = weatherRepository,
        scheduleAuthorityOwnerProvider = ownerProvider,
        routeAuthority = routeAuthority
    )

    private fun alarm(id: Long, generation: Int, triggerTime: Long): Alarm = Alarm(
        id = id,
        hour = 7,
        minute = 30,
        label = "Morning",
        isEnabled = true,
        repeatDays = setOf(DayOfWeek.MONDAY),
        nextTriggerTime = triggerTime,
        generation = generation
    )

    private fun armAllStateForB(alarmId: Long, generation: Int, triggerTime: Long) {
        // 1. Arm Main OS AlarmReceiver PendingIntent
        val mainIntent = Intent(context, AlarmReceiver::class.java).apply {
            action = "com.sysadmindoc.alarmclock.ALARM_FIRE"
            putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarmId)
            putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, triggerTime)
            putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, AlarmIncidentEvent.fireIdFor(alarmId, triggerTime))
        }
        val mainPi = PendingIntent.getBroadcast(
            context,
            alarmId.toInt(),
            mainIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        realAlarmManager.setAlarmClock(
            AlarmManager.AlarmClockInfo(triggerTime, mainPi),
            mainPi
        )

        // 2. Arm DirectBoot Snapshot + DirectBoot OS PendingIntent
        val now = triggerTime - 600_000L
        val alarmB = alarm(alarmId, generation = generation, triggerTime = triggerTime)
        DirectBootAlarmCache.saveIfEarlier(context, alarmB, triggerTime, now)
        armedSnapshot = requireNotNull(DirectBootAlarmCache.read(context))
        assertTrue(DirectBootAlarmCache.scheduleCachedAlarm(context, now))

        // 3. Arm SmartAlarmStart ForegroundService PendingIntent
        val smartIntent = Intent(context, SmartAlarmService::class.java).apply {
            action = SmartAlarmService.ACTION_START_SMART
            putExtra(SmartAlarmService.EXTRA_ALARM_ID, alarmId)
            putExtra(SmartAlarmService.EXTRA_TARGET_TIME, triggerTime)
        }
        val smartPi = PendingIntent.getForegroundService(
            context,
            (alarmId + 50000).toInt(),
            smartIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        realAlarmManager.setExactAndAllowWhileIdle(
            AlarmManager.RTC_WAKEUP,
            triggerTime - 60_000L,
            smartPi
        )
    }

    private fun lookupMainPendingIntent(alarmId: Long): PendingIntent? {
        val intent = Intent(context, AlarmReceiver::class.java).apply {
            action = "com.sysadmindoc.alarmclock.ALARM_FIRE"
        }
        return PendingIntent.getBroadcast(
            context,
            alarmId.toInt(),
            intent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private lateinit var armedSnapshot: DirectBootAlarmSnapshot

    private fun lookupDirectBootPendingIntent(alarmId: Long): PendingIntent? =
        DirectBootAlarmReceiver.pendingIntent(
            context = context,
            snapshot = armedSnapshot.also { require(it.alarmId == alarmId) },
            flags = PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )

    private fun lookupSmartAlarmPendingIntent(alarmId: Long): PendingIntent? {
        val smartIntent = Intent(context, SmartAlarmService::class.java).apply {
            action = SmartAlarmService.ACTION_START_SMART
        }
        return PendingIntent.getForegroundService(
            context,
            (alarmId + 50000).toInt(),
            smartIntent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )
    }

    @Test
    fun `red01 generation mismatch under LEGACY_ONLY preserves main OS DE snapshot DE PI and follow-up workers`() = runTest {
        val alarmId = 42L
        val triggerB = System.currentTimeMillis() + 1_200_000L
        val currentB = alarm(alarmId, generation = 2, triggerTime = triggerB)
        coEvery { repository.getById(alarmId) } returns currentB

        armAllStateForB(alarmId, generation = 2, triggerTime = triggerB)
        val shadowAm = Shadows.shadowOf(realAlarmManager)
        val initialScheduledCount = shadowAm.scheduledAlarms.size
        assertEquals(3, initialScheduledCount)

        val scheduler = newLegacyScheduler()
        assertFalse(ProductionSchedulingRouteAuthority().isOwnerRouteActive())

        // Stale cancellation from generation 1 must be rejected without running cleanup
        scheduler.cancelScheduledEntries(
            alarmId = alarmId,
            includeFollowUpWorkers = true,
            expectedGeneration = 1
        )

        assertNotNull("Main OS PendingIntent B MUST NOT be cancelled", lookupMainPendingIntent(alarmId))
        assertEquals("DE Snapshot B MUST NOT be removed", triggerB, DirectBootAlarmCache.read(context)?.triggerTime)
        assertNotNull("DirectBoot OS PendingIntent B MUST NOT be cancelled", lookupDirectBootPendingIntent(alarmId))
        assertNotNull("SmartAlarmStart PendingIntent B MUST NOT be cancelled", lookupSmartAlarmPendingIntent(alarmId))
        assertEquals("No OS AlarmManager entry may be cancelled on stale generation rejection", initialScheduledCount, shadowAm.scheduledAlarms.size)

        verify(exactly = 0) { workManager.cancelUniqueWork(HueSunriseWorker.uniqueName(alarmId)) }
        verify(exactly = 0) { workManager.cancelUniqueWork(FireWatchdogWorker.uniqueName(alarmId)) }
        verify(exactly = 0) { workManager.cancelUniqueWork("guardian_$alarmId") }
        verify(exactly = 0) { workManager.cancelUniqueWork("wake_confirm_$alarmId") }
        verify(exactly = 0) { workManager.cancelAllWorkByTag("wake_confirm_$alarmId") }
        verify(exactly = 0) { WakeConfirmOccurrenceStore.cancelAllForAlarm(any(), alarmId) }
    }

    @Test
    fun `red02 targetGen trigger mismatch under LEGACY_ONLY preserves main OS DE snapshot DE PI and follow-up workers`() = runTest {
        val alarmId = 43L
        val now = System.currentTimeMillis()
        val triggerT1 = now + 600_000L
        val triggerT2 = now + 1_800_000L
        val currentB = alarm(alarmId, generation = 2, triggerTime = triggerT2)
        coEvery { repository.getById(alarmId) } returns currentB

        armAllStateForB(alarmId, generation = 2, triggerTime = triggerT2)
        val shadowAm = Shadows.shadowOf(realAlarmManager)
        val initialScheduledCount = shadowAm.scheduledAlarms.size
        assertEquals(3, initialScheduledCount)

        val staleTargetGen = AlarmGeneration(
            alarmId = alarmId,
            scheduledAt = triggerT1,
            fireId = AlarmIncidentEvent.fireIdFor(alarmId, triggerT1)
        )

        val scheduler = newLegacyScheduler()
        scheduler.cancelScheduledEntries(
            alarmId = alarmId,
            includeFollowUpWorkers = true,
            targetGen = staleTargetGen
        )

        assertNotNull("Main OS PendingIntent B MUST NOT be cancelled", lookupMainPendingIntent(alarmId))
        assertEquals("DE Snapshot B MUST NOT be removed", triggerT2, DirectBootAlarmCache.read(context)?.triggerTime)
        assertNotNull("DirectBoot OS PendingIntent B MUST NOT be cancelled", lookupDirectBootPendingIntent(alarmId))
        assertNotNull("SmartAlarmStart PendingIntent B MUST NOT be cancelled", lookupSmartAlarmPendingIntent(alarmId))
        assertEquals("No OS AlarmManager entry may be cancelled on stale targetGen rejection", initialScheduledCount, shadowAm.scheduledAlarms.size)

        verify(exactly = 0) { workManager.cancelUniqueWork(HueSunriseWorker.uniqueName(alarmId)) }
        verify(exactly = 0) { workManager.cancelUniqueWork(FireWatchdogWorker.uniqueName(alarmId)) }
        verify(exactly = 0) { workManager.cancelUniqueWork("guardian_$alarmId") }
        verify(exactly = 0) { workManager.cancelUniqueWork("wake_confirm_$alarmId") }
        verify(exactly = 0) { workManager.cancelAllWorkByTag("wake_confirm_$alarmId") }
        verify(exactly = 0) { WakeConfirmOccurrenceStore.cancelAllForAlarm(any(), alarmId) }
    }

    @Test
    fun `control03 valid legacy cancellation cancels main OS DE snapshot DE PI and follow-up workers`() = runTest {
        val alarmId = 44L
        val triggerB = System.currentTimeMillis() + 1_200_000L
        val currentB = alarm(alarmId, generation = 2, triggerTime = triggerB)
        coEvery { repository.getById(alarmId) } returns currentB

        armAllStateForB(alarmId, generation = 2, triggerTime = triggerB)
        val shadowAm = Shadows.shadowOf(realAlarmManager)
        assertEquals(3, shadowAm.scheduledAlarms.size)

        val scheduler = newLegacyScheduler()
        scheduler.cancelScheduledEntries(
            alarmId = alarmId,
            includeFollowUpWorkers = true,
            expectedGeneration = 2
        )

        assertNull("Main OS PendingIntent MUST be cancelled on valid cancel", lookupMainPendingIntent(alarmId))
        assertNull("DE Snapshot MUST be cleared on valid cancel", DirectBootAlarmCache.read(context))
        assertNull("DirectBoot OS PendingIntent MUST be cancelled on valid cancel", lookupDirectBootPendingIntent(alarmId))
        assertNull("SmartAlarmStart PendingIntent MUST be cancelled on valid cancel", lookupSmartAlarmPendingIntent(alarmId))
        assertEquals("All 3 OS AlarmManager entries MUST be cancelled", 0, shadowAm.scheduledAlarms.size)

        verify(exactly = 1) { workManager.cancelUniqueWork(HueSunriseWorker.uniqueName(alarmId)) }
        verify(exactly = 1) { workManager.cancelUniqueWork(FireWatchdogWorker.uniqueName(alarmId)) }
        verify(exactly = 1) { workManager.cancelUniqueWork("guardian_$alarmId") }
        verify(exactly = 1) { workManager.cancelUniqueWork("wake_confirm_$alarmId") }
        verify(exactly = 1) { workManager.cancelAllWorkByTag("wake_confirm_$alarmId") }
        verify(exactly = 1) { WakeConfirmOccurrenceStore.cancelAllForAlarm(any(), alarmId) }
    }

    @Test
    fun `control04 OWNER_EXCLUSIVE rejection preserves existing owner route guard and side effects`() = runTest {
        val alarmId = 45L
        val triggerB = System.currentTimeMillis() + 1_200_000L
        val currentB = alarm(alarmId, generation = 2, triggerTime = triggerB)
        coEvery { repository.getById(alarmId) } returns currentB

        val mockOwner = mockk<ScheduleAuthorityOwner>()
        coEvery {
            mockOwner.executeOperation(alarmId, "CANCEL", null, any(), eq(1L))
        } returns OwnerResult.Superseded(2L)

        val ownerRouteAuthority = mockk<ProductionSchedulingRouteAuthority>()
        every { ownerRouteAuthority.isOwnerRouteActive() } returns true

        armAllStateForB(alarmId, generation = 2, triggerTime = triggerB)
        val shadowAm = Shadows.shadowOf(realAlarmManager)
        assertEquals(3, shadowAm.scheduledAlarms.size)

        val scheduler = newLegacyScheduler(
            ownerProvider = { mockOwner },
            routeAuthority = ownerRouteAuthority
        )
        scheduler.cancelScheduledEntries(
            alarmId = alarmId,
            includeFollowUpWorkers = true,
            expectedRevision = 1L,
            expectedGeneration = 2
        )

        coVerify(exactly = 1) { mockOwner.executeOperation(alarmId, "CANCEL", null, any(), eq(1L)) }
        assertNotNull("Main OS PendingIntent MUST remain intact on OWNER Superseded", lookupMainPendingIntent(alarmId))
        assertEquals("DE Snapshot MUST remain intact on OWNER Superseded", triggerB, DirectBootAlarmCache.read(context)?.triggerTime)
        assertNotNull("DirectBoot OS PendingIntent MUST remain intact on OWNER Superseded", lookupDirectBootPendingIntent(alarmId))
        assertEquals(3, shadowAm.scheduledAlarms.size)
        verify(exactly = 0) { workManager.cancelUniqueWork(any()) }
        verify(exactly = 0) { WakeConfirmOccurrenceStore.cancelAllForAlarm(any(), alarmId) }
    }

    @Test
    fun `control05 OS cancel failure under LEGACY_ONLY withholds DE and follow-up cleanup without conflating rejection`() = runTest {
        val alarmId = 46L
        val triggerB = System.currentTimeMillis() + 1_200_000L
        val currentB = alarm(alarmId, generation = 2, triggerTime = triggerB)
        coEvery { repository.getById(alarmId) } returns currentB

        armAllStateForB(alarmId, generation = 2, triggerTime = triggerB)

        val failingAm = mockk<AlarmManager>(relaxed = true)
        every { failingAm.cancel(any<PendingIntent>()) } answers {
            throw RuntimeException("Simulated OS AlarmManager cancel failure")
        }

        val scheduler = newLegacyScheduler().apply {
            testAlarmManager = failingAm
        }

        scheduler.cancelScheduledEntries(
            alarmId = alarmId,
            includeFollowUpWorkers = true,
            expectedGeneration = 2
        )

        verify(exactly = 1) { failingAm.cancel(any<PendingIntent>()) }
        assertEquals("DE Snapshot MUST be preserved when main OS cancel fails (OS state UNKNOWN)", triggerB, DirectBootAlarmCache.read(context)?.triggerTime)
        assertNotNull("DirectBoot OS PendingIntent MUST be preserved when main OS cancel fails", lookupDirectBootPendingIntent(alarmId))
        assertNotNull("SmartAlarmStart PendingIntent MUST be preserved when main OS cancel fails", lookupSmartAlarmPendingIntent(alarmId))
        verify(exactly = 0) { workManager.cancelUniqueWork(HueSunriseWorker.uniqueName(alarmId)) }
        verify(exactly = 0) { workManager.cancelUniqueWork(FireWatchdogWorker.uniqueName(alarmId)) }
        verify(exactly = 0) { workManager.cancelUniqueWork("guardian_$alarmId") }
        verify(exactly = 0) { workManager.cancelUniqueWork("wake_confirm_$alarmId") }
        verify(exactly = 0) { workManager.cancelAllWorkByTag("wake_confirm_$alarmId") }
        verify(exactly = 0) { WakeConfirmOccurrenceStore.cancelAllForAlarm(any(), alarmId) }
    }

    // ---- KNO-241: V1 fallback migration through the real Scheduler ----

    private fun armPreGenerationFallback(alarmId: Long, triggerTime: Long): DirectBootAlarmSnapshot {
        DirectBootServiceTestFixture.persistPreGenerationV1Snapshot(
            context, alarmId, triggerTime, System.currentTimeMillis()
        )
        assertTrue(DirectBootAlarmCache.scheduleCachedAlarm(context))
        return requireNotNull(DirectBootAlarmCache.read(context)).also { assertTrue(isFallbackArmed(it)) }
    }

    private fun isFallbackArmed(snapshot: DirectBootAlarmSnapshot): Boolean =
        DirectBootAlarmReceiver.pendingIntent(
            context, snapshot, PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        ) != null

    private fun stubStored(vararg alarms: Alarm) {
        coEvery { repository.getAuthorityByAlarmId(any()) } returns null
        alarms.forEach { stored -> coEvery { repository.getById(stored.id) } returns stored }
    }

    private fun deliverV1(snapshot: DirectBootAlarmSnapshot): Int {
        var starts = 0
        val recording = object : ContextWrapper(context) {
            override fun startForegroundService(service: Intent): android.content.ComponentName? {
                starts++
                return service.component
            }
        }
        val intent = Shadows.shadowOf(
            requireNotNull(DirectBootAlarmReceiver.pendingIntent(context, snapshot))
        ).savedIntent
        DirectBootAlarmReceiver().onReceive(recording, intent)
        return starts
    }

    @Test
    fun `kno241 accepted SET migrates pre-generation fallback to exactly one versioned fallback`() = runTest {
        val trigger = System.currentTimeMillis() + 1_200_000L
        val current = alarm(51L, generation = 1, triggerTime = trigger)
        stubStored(current)
        val old = armPreGenerationFallback(51L, trigger)

        assertTrue(newLegacyScheduler().scheduleAt(current, trigger, requestWidgetUpdate = false) is ScheduleOutcome.Armed)

        assertFalse("Old data-less PI MUST be gone", isFallbackArmed(old))
        assertTrue(DirectBootAlarmCache.scheduleCachedAlarm(context))
        val migrated = requireNotNull(DirectBootAlarmCache.read(context))
        assertEquals(1, migrated.generation)
        assertTrue(isFallbackArmed(migrated))
        assertEquals(
            "Main plus exactly one fallback",
            2,
            Shadows.shadowOf(realAlarmManager).scheduledAlarms.size
        )
        assertEquals("Current fallback rings once", 1, deliverV1(migrated))
        assertEquals("Late old A MUST NOT ring for the migrated occurrence", 0, deliverV1(old))
    }

    @Test
    fun `kno241 failed SET keeps pre-generation fallback armed and deliverable`() = runTest {
        val trigger = System.currentTimeMillis() + 1_200_000L
        val current = alarm(52L, generation = 1, triggerTime = trigger)
        stubStored(current)
        val old = armPreGenerationFallback(52L, trigger)
        val failingAm = mockk<AlarmManager>(relaxed = true)
        every { failingAm.setAlarmClock(any(), any()) } throws RuntimeException("Simulated SET failure")
        every { failingAm.setExactAndAllowWhileIdle(any(), any(), any()) } throws RuntimeException("Simulated SET failure")

        val outcome = newLegacyScheduler().apply { testAlarmManager = failingAm }
            .scheduleAt(current, trigger, requestWidgetUpdate = false)

        assertFalse("SET failure MUST NOT report Armed, got $outcome", outcome is ScheduleOutcome.Armed)
        assertTrue("Fallback MUST survive a failed SET", isFallbackArmed(old))
        assertEquals("Surviving fallback still rings", 1, deliverV1(old))
    }

    @Test
    fun `kno241 accepted SET cancels its own fallback after another alarm displaced the DE slot`() = runTest {
        val now = System.currentTimeMillis()
        val triggerA = now + 1_800_000L
        val alarmA = alarm(53L, generation = 1, triggerTime = triggerA)
        val alarmC = alarm(54L, generation = 1, triggerTime = now + 1_200_000L)
        stubStored(alarmA, alarmC)
        DirectBootAlarmCache.saveIfEarlier(context, alarmA, triggerA, now)
        assertTrue(DirectBootAlarmCache.scheduleCachedAlarm(context, now))
        val fallbackA = requireNotNull(DirectBootAlarmCache.read(context))
        val legacyA = fallbackA.copy(generation = 0)
        assertNotNull(DirectBootAlarmReceiver.pendingIntent(context, legacyA))
        val successorA = fallbackA.copy(generation = 2)
        assertNotNull(DirectBootAlarmReceiver.pendingIntent(context, successorA))

        val scheduler = newLegacyScheduler()
        assertTrue(scheduler.scheduleAt(alarmC, alarmC.nextTriggerTime, requestWidgetUpdate = false) is ScheduleOutcome.Armed)
        assertEquals("Precondition: C displaced A in the single DE slot", 54L, DirectBootAlarmCache.read(context)?.alarmId)
        assertTrue("SET for C MUST NOT cancel A", isFallbackArmed(fallbackA))
        val fallbackC = requireNotNull(DirectBootAlarmCache.read(context))
        assertNotNull(DirectBootAlarmReceiver.pendingIntent(context, fallbackC))

        assertTrue(scheduler.scheduleAt(alarmA, triggerA, requestWidgetUpdate = false) is ScheduleOutcome.Armed)

        assertFalse("A's versioned fallback MUST NOT be stranded", isFallbackArmed(fallbackA))
        assertFalse("A's data-less fallback MUST NOT be stranded", isFallbackArmed(legacyA))
        assertTrue("A newer generation MUST survive", isFallbackArmed(successorA))
        assertTrue("C's fallback MUST survive", isFallbackArmed(fallbackC))
        assertEquals(54L, DirectBootAlarmCache.read(context)?.alarmId)
    }

    /** A is armed in the OS the way LOCKED_BOOT leaves it; then C takes over the single DE slot. */
    private suspend fun armAThenDisplaceWithC(scheduler: AlarmScheduler, alarmA: Alarm, alarmC: Alarm): DirectBootAlarmSnapshot {
        DirectBootAlarmCache.saveIfEarlier(context, alarmA, alarmA.nextTriggerTime)
        assertTrue(DirectBootAlarmCache.scheduleCachedAlarm(context))
        val fallbackA = requireNotNull(DirectBootAlarmCache.read(context))
        assertTrue(scheduler.scheduleAt(alarmC, alarmC.nextTriggerTime, requestWidgetUpdate = false) is ScheduleOutcome.Armed)
        assertEquals("Precondition: C owns the DE slot", alarmC.id, DirectBootAlarmCache.read(context)?.alarmId)
        return fallbackA
    }

    @Test
    fun `kno241 displaced fallback still rings when its main SET fails`() = runTest {
        val now = System.currentTimeMillis()
        val alarmA = alarm(61L, generation = 2, triggerTime = now + 1_800_000L)
        val alarmC = alarm(62L, generation = 1, triggerTime = now + 1_200_000L)
        stubStored(alarmA, alarmC)
        val scheduler = newLegacyScheduler()
        val fallbackA = armAThenDisplaceWithC(scheduler, alarmA, alarmC)
        val failingAm = mockk<AlarmManager>(relaxed = true)
        every { failingAm.setAlarmClock(any(), any()) } throws RuntimeException("Simulated SET failure")
        every { failingAm.setExactAndAllowWhileIdle(any(), any(), any()) } throws RuntimeException("Simulated SET failure")
        scheduler.testAlarmManager = failingAm

        assertFalse(scheduler.scheduleAt(alarmA, alarmA.nextTriggerTime, requestWidgetUpdate = false) is ScheduleOutcome.Armed)

        assertTrue("A's only live reservation MUST survive", isFallbackArmed(fallbackA))
        assertEquals("Stale generation of A MUST NOT ring", 0, deliverV1(fallbackA.copy(generation = 1)))
        assertEquals("Unarmed occurrence of A MUST NOT ring", 0, deliverV1(fallbackA.copy(triggerTime = fallbackA.triggerTime + 60_000L)))
        assertEquals("A's only live reservation MUST ring", 1, deliverV1(fallbackA))
        assertEquals("C keeps the slot", 62L, DirectBootAlarmCache.read(context)?.alarmId)
    }

    @Test
    fun `kno241 due fallback rings once while the next occurrence is being scheduled`() = runTest {
        val due = System.currentTimeMillis() - 200L
        val next = due + 86_400_000L
        val alarmA = alarm(63L, generation = 2, triggerTime = due)
        stubStored(alarmA)
        DirectBootAlarmCache.saveIfEarlier(context, alarmA, due, now = due - 1_000L)
        assertTrue(DirectBootAlarmCache.scheduleCachedAlarm(context, due - 1_000L))
        val fallbackA = requireNotNull(DirectBootAlarmCache.read(context))
        coEvery { repository.updateNextTrigger(63L, next) } answers {
            coEvery { repository.getById(63L) } returns alarmA.copy(nextTriggerTime = next)
        }

        assertTrue(newLegacyScheduler().scheduleAt(alarmA, next, requestWidgetUpdate = false) is ScheduleOutcome.Armed)

        assertEquals("Precondition: slot moved on", next, DirectBootAlarmCache.read(context)?.triggerTime)
        assertEquals("The due occurrence MUST NOT be lost", 1, deliverV1(fallbackA))
        DirectBootAlarmCache.recordFired(context, 63L, due, System.currentTimeMillis())
        assertEquals("Redelivery MUST NOT ring twice", 0, deliverV1(fallbackA))
        assertEquals("Next occurrence MUST keep its evidence", next, DirectBootAlarmCache.read(context)?.triggerTime)
    }

    @Test
    fun `kno241 editing a displaced alarm retires the fallback of its old generation`() = runTest {
        val now = System.currentTimeMillis()
        val alarmA = alarm(64L, generation = 1, triggerTime = now + 1_800_000L)
        val alarmC = alarm(65L, generation = 1, triggerTime = now + 1_200_000L)
        stubStored(alarmA, alarmC)
        val scheduler = newLegacyScheduler()
        val fallbackA = armAThenDisplaceWithC(scheduler, alarmA, alarmC)
        val alarmB = alarmA.copy(generation = 2, nextTriggerTime = now + 3_600_000L)
        stubStored(alarmB)

        assertTrue(scheduler.scheduleAt(alarmB, alarmB.nextTriggerTime, requestWidgetUpdate = false) is ScheduleOutcome.Armed)

        assertFalse("Old generation MUST NOT stay in the OS", isFallbackArmed(fallbackA))
        assertEquals("Old generation MUST NOT ring", 0, deliverV1(fallbackA))
    }

    @Test
    fun `kno241 cancelling a displaced alarm retires its fallback and leaves the slot owner`() = runTest {
        val now = System.currentTimeMillis()
        val alarmA = alarm(66L, generation = 1, triggerTime = now + 1_800_000L)
        val alarmC = alarm(67L, generation = 1, triggerTime = now + 1_200_000L)
        stubStored(alarmA, alarmC)
        val scheduler = newLegacyScheduler()
        val fallbackA = armAThenDisplaceWithC(scheduler, alarmA, alarmC)

        assertTrue(scheduler.cancelScheduledEntriesWithResult(66L))

        assertFalse("Cancelled A MUST NOT stay in the OS", isFallbackArmed(fallbackA))
        assertEquals("Cancelled A MUST NOT ring", 0, deliverV1(fallbackA))
        assertEquals(67L, DirectBootAlarmCache.read(context)?.alarmId)
    }

    @Test
    fun `kno241 empty batch read cannot erase the snapshot of an alarm saved meanwhile`() = runTest {
        val alarmB = alarm(68L, generation = 1, triggerTime = System.currentTimeMillis() + 1_200_000L)
        stubStored(alarmB)
        val scheduler = newLegacyScheduler()
        val emptyRead = kotlinx.coroutines.CompletableDeferred<Unit>()
        var reads = 0
        coEvery { repository.getEnabledNormalAlarms() } coAnswers {
            // Read 1 is the weather prefetch outside the recovery gate; read 2 decides what to clear.
            if (++reads == 2) emptyRead.await()
            if (reads <= 2) emptyList() else listOf(alarmB)
        }

        val batch = launch { scheduler.rescheduleAllInBatches() }
        testScheduler.runCurrent()
        val saveB = launch { scheduler.scheduleAt(alarmB, alarmB.nextTriggerTime, requestWidgetUpdate = false) }
        testScheduler.runCurrent()
        emptyRead.complete(Unit)
        batch.join(); saveB.join()
        assertTrue("Precondition: the batch held an empty read", reads >= 2)

        assertEquals("B's evidence MUST survive a batch that read an empty list", 68L, DirectBootAlarmCache.read(context)?.alarmId)
    }

    /** Both alarms hold a main reservation and the evening one owns the single DE slot, as after a normal day. */
    private suspend fun eveningOwnsSlotWhileMorningIsScheduled(scheduler: AlarmScheduler, evening: Alarm, morning: Alarm) {
        stubStored(evening, morning)
        coEvery { repository.database.scheduleAuthorityDao().getMetaById(1) } returns null
        coEvery { repository.getEnabledNormalAlarms() } returns listOf(evening, morning)
        assertTrue(scheduler.scheduleAt(morning, morning.nextTriggerTime, requestWidgetUpdate = false) is ScheduleOutcome.Armed)
        DirectBootAlarmCache.saveIfEarlier(context, evening, evening.nextTriggerTime, now = evening.nextTriggerTime - 1_000L)
        assertEquals("Precondition: evening owns the slot", evening.id, DirectBootAlarmCache.read(context)?.alarmId)
    }

    @Test
    fun `kno241 slot returns to the earliest alarm after another alarm fired and moved to its next day`() = runTest {
        val now = System.currentTimeMillis()
        val evening = alarm(71L, generation = 1, triggerTime = now - 5_000L)
        val morning = alarm(72L, generation = 1, triggerTime = now + 28_800_000L)
        val scheduler = newLegacyScheduler()
        eveningOwnsSlotWhileMorningIsScheduled(scheduler, evening, morning)
        val next = evening.copy(nextTriggerTime = now + 86_400_000L)
        coEvery { repository.updateNextTrigger(71L, next.nextTriggerTime) } answers {
            stubStored(next, morning)
            coEvery { repository.getEnabledNormalAlarms() } returns listOf(next, morning)
        }

        assertTrue(scheduler.scheduleAt(evening, next.nextTriggerTime, requestWidgetUpdate = false) is ScheduleOutcome.Armed)

        val slot = DirectBootAlarmCache.read(context)
        assertEquals("Tomorrow morning MUST be able to ring before the first unlock", 72L, slot?.alarmId)
        assertEquals(morning.nextTriggerTime, slot?.triggerTime)
    }

    @Test
    fun `kno241 slot returns to the earliest alarm after another alarm was edited to a later time`() = runTest {
        val now = System.currentTimeMillis()
        val first = alarm(73L, generation = 1, triggerTime = now + 1_800_000L)
        val second = alarm(74L, generation = 1, triggerTime = now + 3_600_000L)
        val scheduler = newLegacyScheduler()
        eveningOwnsSlotWhileMorningIsScheduled(scheduler, first, second)
        val edited = first.copy(generation = 2, nextTriggerTime = now + 7_200_000L)
        stubStored(edited, second)
        coEvery { repository.getEnabledNormalAlarms() } returns listOf(edited, second)

        assertTrue(scheduler.scheduleAt(edited, edited.nextTriggerTime, requestWidgetUpdate = false) is ScheduleOutcome.Armed)

        assertEquals(74L, DirectBootAlarmCache.read(context)?.alarmId)
    }

    @Test
    fun `kno241 slot returns to the earliest alarm after a one shot fired`() = runTest {
        val now = System.currentTimeMillis()
        val oneShot = alarm(75L, generation = 1, triggerTime = now - 5_000L).copy(repeatDays = emptySet())
        val morning = alarm(76L, generation = 1, triggerTime = now + 28_800_000L)
        val scheduler = newLegacyScheduler()
        eveningOwnsSlotWhileMorningIsScheduled(scheduler, oneShot, morning)
        coEvery { repository.setEnabled(75L, false, 0L) } answers {
            stubStored(oneShot.copy(isEnabled = false, nextTriggerTime = 0L), morning)
            coEvery { repository.getEnabledNormalAlarms() } returns listOf(morning)
        }

        scheduler.handleAlarmFired(75L, oneShot.nextTriggerTime)

        assertEquals(76L, DirectBootAlarmCache.read(context)?.alarmId)
    }

    @Test
    fun `kno241 slot never goes to an alarm that lost its main reservation or was disabled`() = runTest {
        val now = System.currentTimeMillis()
        val evening = alarm(77L, generation = 1, triggerTime = now + 7_200_000L)
        val unregistered = alarm(78L, generation = 1, triggerTime = now + 1_800_000L)
        val disabledMeanwhile = alarm(79L, generation = 1, triggerTime = now + 1_200_000L)
        stubStored(evening, unregistered, disabledMeanwhile.copy(isEnabled = false))
        coEvery { repository.database.scheduleAuthorityDao().getMetaById(1) } returns null
        coEvery { repository.getEnabledNormalAlarms() } returns listOf(evening, unregistered, disabledMeanwhile)

        assertTrue(newLegacyScheduler().scheduleAt(evening, evening.nextTriggerTime, requestWidgetUpdate = false) is ScheduleOutcome.Armed)

        assertEquals(77L, DirectBootAlarmCache.read(context)?.alarmId)
    }
}
