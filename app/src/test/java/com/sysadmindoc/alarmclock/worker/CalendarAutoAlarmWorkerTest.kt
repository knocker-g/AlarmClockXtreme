package com.sysadmindoc.alarmclock.worker

import android.Manifest
import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker.Result
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.TestListenableWorkerBuilder
import com.sysadmindoc.alarmclock.data.local.CommuteHistoryStore
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.data.preferences.AppSettings
import com.sysadmindoc.alarmclock.data.preferences.PreferencesManager
import com.sysadmindoc.alarmclock.data.repository.AlarmRepository
import com.sysadmindoc.alarmclock.data.repository.CommuteRouteRepository
import com.sysadmindoc.alarmclock.data.repository.WeatherRepository
import com.sysadmindoc.alarmclock.domain.AlarmScheduler
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/**
 * The worker owns exactly one alarm row, recognised by its profile name.
 *
 * The original implementation inserted a fresh row every run and left seven
 * behind after a week, and the periodic pass racing a one-shot refresh could
 * still leave two. Both paths converge on `findExistingAutoAlarm`, so this
 * pins the row count rather than the mechanism.
 */
@RunWith(RobolectricTestRunner::class)
class CalendarAutoAlarmWorkerTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var repository: AlarmRepository
    private lateinit var scheduler: AlarmScheduler
    private lateinit var preferencesManager: PreferencesManager
    private val weather = mockk<WeatherRepository>(relaxed = true)
    private val routes = mockk<CommuteRouteRepository>(relaxed = true)
    private val history = mockk<CommuteHistoryStore>(relaxed = true)

    @Before
    fun setUp() {
        repository = mockk(relaxed = true)
        scheduler = mockk(relaxed = true)
        coEvery { scheduler.cancelSuspending(any()) } returns true
        preferencesManager = mockk()
    }

    @Test
    fun `a second auto-alarm row is deleted and the oldest kept`() = runBlocking {
        settings(enabled = false)
        coEvery { repository.getAll() } returns listOf(auto(id = 1L), auto(id = 2L), auto(id = 3L))

        assertEquals(Result.success(), worker().doWork())

        // Oldest wins because it is the one the user may have edited.
        coVerify(exactly = 1) { repository.delete(match { it.id == 2L }) }
        coVerify(exactly = 1) { repository.delete(match { it.id == 3L }) }
        coVerify(exactly = 0) { repository.delete(match { it.id == 1L }) }
        coVerify { scheduler.cancelSuspending(2L) }
        coVerify { scheduler.cancelSuspending(3L) }
    }

    @Test
    fun `turning the feature off disables the survivor instead of deleting it`() = runBlocking {
        settings(enabled = false)
        coEvery { repository.getAll() } returns listOf(auto(id = 1L), auto(id = 2L))

        worker().doWork()

        // Disabled, not deleted: the row carries whatever sound and time the
        // user set on it, and turning the feature back on should get those back.
        coVerify { repository.setEnabled(1L, enabled = false, nextTrigger = 0) }
        coVerify { scheduler.cancelSuspending(1L) }
        coVerify(exactly = 0) { repository.delete(match { it.id == 1L }) }
    }

    @Test
    fun `alarms the worker does not own are left alone`() = runBlocking {
        settings(enabled = false)
        val mine = auto(id = 1L)
        val theirs = auto(id = 9L).copy(profileName = "", label = "Work")
        coEvery { repository.getAll() } returns listOf(mine, theirs)

        worker().doWork()

        coVerify(exactly = 0) { repository.delete(theirs) }
        coVerify(exactly = 0) { scheduler.cancelSuspending(9L) }
        coVerify(exactly = 0) { repository.setEnabled(9L, any(), any()) }
    }

    @Test
    fun `an event-free tomorrow parks the row rather than adding another`() = runBlocking {
        // Robolectric has no calendar provider, so the query comes back empty,
        // which is exactly the shape of a day with nothing on it.
        settings(enabled = true)
        shadowOf(context as Application).grantPermissions(Manifest.permission.READ_CALENDAR)
        coEvery { repository.getAll() } returns listOf(auto(id = 1L), auto(id = 2L))

        assertEquals(Result.success(), worker().doWork())

        coVerify(exactly = 1) { repository.delete(match { it.id == 2L }) }
        coVerify { repository.setEnabled(1L, enabled = false, nextTrigger = 0) }
        coVerify(exactly = 0) { repository.save(any()) }
    }

    @Test
    fun `without calendar permission nothing is touched`() = runBlocking {
        settings(enabled = true)
        shadowOf(context as Application).denyPermissions(Manifest.permission.READ_CALENDAR)
        coEvery { repository.getAll() } returns listOf(auto(id = 1L), auto(id = 2L))

        assertEquals(Result.success(), worker().doWork())

        // Reading no events is not the same as there being none, so the stray
        // cleanup does not run either.
        coVerify(exactly = 0) { repository.delete(any()) }
        coVerify(exactly = 0) { repository.setEnabled(any(), any(), any()) }
    }

    @Test
    fun `turning feature off does not disable auto-alarm and returns retry when cancelSuspending returns false`() = runBlocking {
        settings(enabled = false)
        coEvery { repository.getAll() } returns listOf(auto(id = 1L))
        coEvery { scheduler.cancelSuspending(1L) } returns false

        val result = worker().doWork()

        assertEquals(Result.retry(), result)
        coVerify(exactly = 0) { repository.setEnabled(1L, enabled = false, nextTrigger = any()) }
    }

    @Test
    fun `event-free tomorrow does not disable auto-alarm and returns retry when cancelSuspending returns false`() = runBlocking {
        settings(enabled = true)
        shadowOf(context as Application).grantPermissions(Manifest.permission.READ_CALENDAR)
        coEvery { repository.getAll() } returns listOf(auto(id = 1L))
        coEvery { scheduler.cancelSuspending(1L) } returns false

        val result = worker().doWork()

        assertEquals(Result.retry(), result)
        coVerify(exactly = 0) { repository.setEnabled(1L, enabled = false, nextTrigger = any()) }
    }

    @Test
    fun `stray cleanup does not delete stray row and returns retry when cancelSuspending returns false`() = runBlocking {
        settings(enabled = false)
        coEvery { repository.getAll() } returns listOf(auto(id = 1L).copy(isEnabled = false), auto(id = 2L))
        coEvery { scheduler.cancelSuspending(2L) } returns false

        val result = worker().doWork()

        assertEquals(Result.retry(), result)
        coVerify(exactly = 0) { repository.delete(match { it.id == 2L }) }
    }

    @Test
    fun `tomorrow event re-arm aborts save and schedule and returns retry when cancelSuspending returns false`() = runBlocking {
        settings(enabled = true)
        shadowOf(context as Application).grantPermissions(Manifest.permission.READ_CALENDAR)
        val tomorrowStartMs = java.time.LocalDate.now().plusDays(1)
            .atTime(9, 0)
            .atZone(java.time.ZoneId.systemDefault())
            .toInstant()
            .toEpochMilli()
        val cursor = android.database.MatrixCursor(
            arrayOf(
                android.provider.CalendarContract.Instances.BEGIN,
                android.provider.CalendarContract.Instances.TITLE,
                android.provider.CalendarContract.Instances.ALL_DAY,
                android.provider.CalendarContract.Instances.EVENT_LOCATION
            )
        ).apply {
            addRow(arrayOf(tomorrowStartMs, "Standup", 0, ""))
        }
        val fakeProvider = object : android.content.ContentProvider() {
            override fun onCreate() = true
            override fun query(
                uri: android.net.Uri,
                projection: Array<out String>?,
                selection: String?,
                selectionArgs: Array<out String>?,
                sortOrder: String?
            ): android.database.Cursor = cursor
            override fun getType(uri: android.net.Uri): String? = null
            override fun insert(uri: android.net.Uri, values: android.content.ContentValues?): android.net.Uri? = null
            override fun delete(uri: android.net.Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
            override fun update(uri: android.net.Uri, values: android.content.ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
        }
        org.robolectric.shadows.ShadowContentResolver.registerProviderInternal(
            android.provider.CalendarContract.AUTHORITY,
            fakeProvider
        )
        coEvery { repository.getAll() } returns listOf(auto(id = 1L))
        coEvery { scheduler.cancelSuspending(1L) } returns false

        val result = worker().doWork()

        assertEquals(Result.retry(), result)
        coVerify(exactly = 0) { repository.save(any()) }
        coVerify(exactly = 0) { scheduler.schedule(any(), any(), any()) }
    }

    private fun settings(enabled: Boolean) {
        coEvery { preferencesManager.getCurrentSettings() } returns
            AppSettings(calendarAutoAlarmEnabled = enabled)
    }

    /** KNO-76: the forecast never moves an alarm time, even with a buffer that an older version stored. */
    @Test
    fun `a stored weather buffer and a snow forecast do not move the auto-alarm`() = runBlocking {
        val tomorrow = java.time.LocalDate.now().plusDays(1)
        coEvery { preferencesManager.getCurrentSettings() } returns AppSettings(
            calendarAutoAlarmEnabled = true,
            calendarAutoAlarmMinutesBefore = 60,
            calendarCommuteAwareEnabled = true,
            calendarCommuteWeatherExtraMinutes = 30
        )
        val snow = com.sysadmindoc.alarmclock.data.remote.WeatherResponse(
            current = null, hourly = null, currentUnits = null,
            daily = mockk(relaxed = true) {
                io.mockk.every { time } returns listOf(tomorrow.toString())
                io.mockk.every { weatherCode } returns listOf(75)
            }
        )
        assertEquals("the forecast is one that used to count", true, com.sysadmindoc.alarmclock.domain.CommuteAlarmPolicy.isDegradingWeather(snow, tomorrow))
        coEvery { weather.getCachedWeather(any(), any()) } returns snow
        coEvery { routes.estimateTransitMinutes(any(), any(), any(), any(), any()) } returns kotlin.Result.failure(IllegalStateException("no key"))
        coEvery { history.estimate(any(), any(), any()) } returns null
        coEvery { repository.getAll() } returns emptyList()
        shadowOf(context as Application).grantPermissions(Manifest.permission.READ_CALENDAR)
        OneEventCalendar.beginMs = tomorrow.atTime(10, 0).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        org.robolectric.Robolectric.setupContentProvider(OneEventCalendar::class.java, android.provider.CalendarContract.AUTHORITY)

        assertEquals(Result.success(), worker().doWork())

        coVerify(exactly = 1) { repository.save(match { it.hour == 9 && it.minute == 0 && it.specificDate == tomorrow.toString() }) }
    }

    /** ACX P6-E: moving the event starts a new generation of the alarm, and exactly that one has to be armed. */
    @Test
    fun `a moved event arms the new time at once and keeps the ledger in step`() = runBlocking {
        val tomorrow = java.time.LocalDate.now().plusDays(1)
        coEvery { preferencesManager.getCurrentSettings() } returns AppSettings(calendarAutoAlarmEnabled = true, calendarAutoAlarmMinutesBefore = 60)
        shadowOf(context as Application).grantPermissions(Manifest.permission.READ_CALENDAR)
        org.robolectric.Robolectric.setupContentProvider(OneEventCalendar::class.java, android.provider.CalendarContract.AUTHORITY)
        androidx.work.testing.WorkManagerTestInitHelper.initializeTestWorkManager(context)
        org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(true)
        val rig = com.sysadmindoc.alarmclock.domain.P6eRig(context)
        repository = rig.repository
        scheduler = rig.scheduler
        try {
            for (hour in listOf(10, 12)) {
                OneEventCalendar.beginMs = tomorrow.atTime(hour, 0).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
                assertEquals(Result.success(), worker().doWork())
                val alarm = rig.repository.getAll().single()
                assertEquals(OneEventCalendar.beginMs - 3_600_000L, alarm.nextTriggerTime)
                assertEquals(listOf(alarm.nextTriggerTime), rig.os()[alarm.id])
                assertEquals(emptyList<Any>(), rig.report().reviews)
                assertEquals(alarm.nextTriggerTime, rig.row(alarm.id)!!.desiredTriggerMillis)
            }
        } finally {
            rig.db.close()
        }
    }

    class OneEventCalendar : android.content.ContentProvider() {
        override fun onCreate() = true
        override fun query(uri: android.net.Uri, projection: Array<String>?, selection: String?, args: Array<String>?, order: String?): android.database.Cursor =
            android.database.MatrixCursor(projection!!).apply { addRow(arrayOf<Any>(beginMs, "standup", 0, "Station")) }
        override fun getType(uri: android.net.Uri): String? = null
        override fun insert(uri: android.net.Uri, values: android.content.ContentValues?): android.net.Uri? = null
        override fun delete(uri: android.net.Uri, selection: String?, args: Array<String>?) = 0
        override fun update(uri: android.net.Uri, values: android.content.ContentValues?, selection: String?, args: Array<String>?) = 0

        companion object { var beginMs = 0L }
    }

    private fun auto(id: Long) = Alarm(
        id = id,
        hour = 6,
        minute = 45,
        label = "Before: standup",
        isEnabled = true,
        group = "Calendar",
        profileName = "calendar_auto"
    )

    private fun worker(): CalendarAutoAlarmWorker =
        TestListenableWorkerBuilder<CalendarAutoAlarmWorker>(context)
            .setWorkerFactory(
                object : WorkerFactory() {
                    override fun createWorker(
                        appContext: Context,
                        workerClassName: String,
                        workerParameters: WorkerParameters
                    ) = CalendarAutoAlarmWorker(
                        context = appContext,
                        workerParams = workerParameters,
                        preferencesManager = preferencesManager,
                        repository = repository,
                        scheduler = scheduler,
                        weatherRepository = weather,
                        commuteRouteRepository = routes,
                        commuteHistoryStore = history
                    )
                }
            )
            .build()
}
