package com.sysadmindoc.alarmclock.ui.alarmlist

import android.app.Application
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.sysadmindoc.alarmclock.data.local.AlarmDatabase
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.data.preferences.AppSettings
import com.sysadmindoc.alarmclock.data.preferences.PreferencesManager
import com.sysadmindoc.alarmclock.data.repository.AlarmEventRepository
import com.sysadmindoc.alarmclock.data.repository.AlarmRepository
import com.sysadmindoc.alarmclock.data.repository.ScheduleExceptionRepository
import com.sysadmindoc.alarmclock.domain.NextAlarmCalculator
import com.sysadmindoc.alarmclock.domain.evaluator.DurableOneTimeOverrideAdapter
import io.mockk.every
import io.mockk.mockk
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** "Next alarm in 5 min" has to count down while the list is open, although nothing else changes. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CountdownMovesTest {
    private val time = TestCoroutineScheduler()
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private lateinit var db: AlarmDatabase

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher(time))
        db = Room.inMemoryDatabaseBuilder(context, AlarmDatabase::class.java).addCallback(AlarmDatabase.DATABASE_CALLBACK).allowMainThreadQueries().build()
        db.openHelper.writableDatabase
    }

    @After
    fun tearDown() {
        db.close()
        Dispatchers.resetMain()
    }

    @Test
    fun theTimeLeftIsWorkedOutAgainEveryHalfMinute() = runBlocking<Unit> {
        db.alarmDao().insert(Alarm(id = 1, hour = 7, nextTriggerTime = System.currentTimeMillis() + 86_400_000L))
        val asked = AtomicInteger()
        val calculator = mockk<NextAlarmCalculator>(relaxed = true) { every { formatRemaining(any(), any()) } answers { "${asked.incrementAndGet()}" } }
        val preferences = mockk<PreferencesManager>(relaxed = true) { every { settings } returns flowOf(AppSettings()) }
        val viewModel = AlarmListViewModel(
            context = context, repository = AlarmRepository(db, db.alarmDao(), db.alarmGroupDao()), scheduler = mockk(relaxed = true),
            calculator = calculator, preferencesManager = preferences, eventRepository = AlarmEventRepository(db.alarmEventDao()), database = db,
            scheduleExceptionRepository = ScheduleExceptionRepository(db.scheduleExceptionDao()),
            oneTimeOverrideAdapter = DurableOneTimeOverrideAdapter(database = db, alarmScheduler = mockk(relaxed = true))
        )
        try {
            // The database answers on its own threads; wait until nothing new comes any more.
            var before = -1
            while (before != asked.get() || before == 0) { before = asked.get(); Thread.sleep(300) }
            repeat(4) { round ->
                time.advanceTimeBy(30_001)
                val end = System.nanoTime() + 2_000_000_000L
                while (asked.get() < before + round + 1 && System.nanoTime() < end) Thread.sleep(20)
                assertTrue("Round $round: the time left stands still", asked.get() > before + round)
            }
            assertEquals("${asked.get()}", viewModel.uiState.value.remainingTime)
        } finally {
            viewModel.viewModelScope.cancel()
        }
    }
}
