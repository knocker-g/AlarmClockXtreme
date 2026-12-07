package com.sysadmindoc.alarmclock.ui.alarmedit

import android.app.Application
import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
import androidx.lifecycle.SavedStateHandle
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.sysadmindoc.alarmclock.R
import com.sysadmindoc.alarmclock.data.local.AlarmDatabase
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.data.preferences.AppSettings
import com.sysadmindoc.alarmclock.data.preferences.PreferencesManager
import com.sysadmindoc.alarmclock.data.repository.AlarmRepository
import com.sysadmindoc.alarmclock.domain.AlarmScheduler
import com.sysadmindoc.alarmclock.domain.NextAlarmCalculator
import com.sysadmindoc.alarmclock.domain.QuickCreationResult
import com.sysadmindoc.alarmclock.domain.ScheduleOutcome
import com.sysadmindoc.alarmclock.ui.alarmlist.components.OneTimeOverrideSheet
import com.sysadmindoc.alarmclock.ui.alarmlist.components.OneTimeOverrideTarget
import com.sysadmindoc.alarmclock.ui.components.WheelTimePicker
import com.sysadmindoc.alarmclock.ui.quickalarm.QuickAlarmCreateDialog
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.Locale
import java.util.TimeZone

@OptIn(ExperimentalCoroutinesApi::class, androidx.compose.material3.ExperimentalMaterial3Api::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "en", application = Application::class)
class Kno242InlineCyclicTimePickerUiTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private lateinit var db: AlarmDatabase
    private lateinit var repository: AlarmRepository
    private lateinit var scheduler: AlarmScheduler
    private lateinit var preferencesManager: PreferencesManager
    private var originalTimeZone: TimeZone? = null
    private var originalLocale: Locale? = null

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        originalTimeZone = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone(ZoneId.of("America/New_York")))
        originalLocale = Locale.getDefault()
        Locale.setDefault(Locale.US)

        db = Room.inMemoryDatabaseBuilder(context, AlarmDatabase::class.java)
            .addCallback(AlarmDatabase.DATABASE_CALLBACK)
            .allowMainThreadQueries()
            .build()
        repository = AlarmRepository(db, db.alarmDao(), db.alarmGroupDao())
        scheduler = mockk(relaxed = true)
        coEvery { scheduler.schedule(any()) } returns ScheduleOutcome.Armed(1L, 1_800_000_000_000L)

        preferencesManager = mockk(relaxed = true)
        coEvery { preferencesManager.getCurrentSettings() } returns AppSettings(is24HourFormat = true)
        every { preferencesManager.getCachedSettings() } returns AppSettings(is24HourFormat = true)
        coEvery { preferencesManager.settings } returns flowOf(AppSettings(is24HourFormat = true))
    }

    @After
    fun tearDown() {
        AlarmEditViewModel.nowTimeProvider = { LocalTime.now() }
        try { composeTestRule.waitForIdle() } catch (_: Exception) {}
        db.close()
        originalTimeZone?.let { TimeZone.setDefault(it) }
        originalLocale?.let { Locale.setDefault(it) }
        Dispatchers.resetMain()
    }

    @Test
    fun `1 inline cyclic wheel shows 3 rows around 00_00 and steps backward independently to 23_59`() {
        var hour by mutableIntStateOf(0)
        var minute by mutableIntStateOf(0)

        composeTestRule.setContent {
            WheelTimePicker(
                initialHour = hour,
                initialMinute = minute,
                is24Hour = true,
                onTimeChange = { h, m ->
                    hour = h
                    minute = m
                }
            )
        }
        composeTestRule.waitForIdle()

        // Hour 3-row display: 23 (above), 00 (center selected), 01 (below)
        composeTestRule.onNodeWithTag("wheel_hour_item_23").assertIsDisplayed().assertIsNotSelected()
        composeTestRule.onNodeWithTag("wheel_hour_item_00").assertIsDisplayed().assertIsSelected()
        composeTestRule.onNodeWithTag("wheel_hour_item_01").assertIsDisplayed().assertIsNotSelected()

        // Minute 3-row display: 59 (above), 00 (center selected), 01 (below)
        composeTestRule.onNodeWithTag("wheel_minute_item_59").assertIsDisplayed().assertIsNotSelected()
        composeTestRule.onNodeWithTag("wheel_minute_item_00").assertIsDisplayed().assertIsSelected()
        composeTestRule.onNodeWithTag("wheel_minute_item_01").assertIsDisplayed().assertIsNotSelected()

        // Step hour backward 1 slot (00 -> 23): minute must stay 00
        composeTestRule.onNodeWithTag("wheel_hour_item_23").performClick()
        composeTestRule.waitForIdle()
        assertEquals(23, hour)
        assertEquals(0, minute)
        composeTestRule.onNodeWithTag("wheel_hour_item_23").assertIsSelected()

        // Step minute backward 1 slot (00 -> 59): hour must stay 23 (independent, no borrow)
        composeTestRule.onNodeWithTag("wheel_minute_item_59").performClick()
        composeTestRule.waitForIdle()
        assertEquals(23, hour)
        assertEquals(59, minute)
        composeTestRule.onNodeWithTag("wheel_minute_item_59").assertIsSelected()

        // Step minute forward 1 slot (59 -> 00): hour must stay 23 (independent, no carry)
        composeTestRule.onNodeWithTag("wheel_minute_item_00").performClick()
        composeTestRule.waitForIdle()
        assertEquals(23, hour)
        assertEquals(0, minute)
        composeTestRule.onNodeWithTag("wheel_hour_item_23").assertIsSelected()
        composeTestRule.onNodeWithTag("wheel_minute_item_00").assertIsSelected()
    }

    @Test
    fun `2 multi-revolution cyclic scroll in both directions does not revert to 00_00`() {
        var hour by mutableIntStateOf(7)
        var minute by mutableIntStateOf(30)

        composeTestRule.setContent {
            WheelTimePicker(
                initialHour = hour,
                initialMinute = minute,
                is24Hour = true,
                onTimeChange = { h, m ->
                    hour = h
                    minute = m
                }
            )
        }
        composeTestRule.waitForIdle()

        // Scroll hour forward > 24 steps via gestures and step taps
        repeat(4) {
            composeTestRule.onNodeWithTag("wheel_hour").performTouchInput {
                swipeUp()
            }
            composeTestRule.waitForIdle()
        }
        val forwardHour = hour
        assertTrue("Hour after upward swipes must be valid 0..23", forwardHour in 0..23)

        // Scroll hour backward > 24 steps
        repeat(3) {
            composeTestRule.onNodeWithTag("wheel_hour").performTouchInput {
                swipeDown()
            }
            composeTestRule.waitForIdle()
        }
        val backwardHour = hour
        assertTrue("Hour after downward swipes must be valid 0..23", backwardHour in 0..23)

        // Ensure explicit step away from 00 does not revert to 00:00
        composeTestRule.onNodeWithTag(
            "wheel_hour_item_%02d".format((backwardHour + 1) % 24)
        ).performClick()
        composeTestRule.waitForIdle()
        assertEquals((backwardHour + 1) % 24, hour)

        composeTestRule.onNodeWithTag("wheel_minute_item_31").performClick()
        composeTestRule.waitForIdle()
        assertEquals(31, minute)
    }

    @Test
    fun `3 12h mode wraps 12 to 1 and 1 to 12 while preserving AM and PM`() {
        var hour by mutableIntStateOf(12) // 12:15 PM
        var minute by mutableIntStateOf(15)

        composeTestRule.setContent {
            WheelTimePicker(
                initialHour = hour,
                initialMinute = minute,
                is24Hour = false,
                onTimeChange = { h, m ->
                    hour = h
                    minute = m
                }
            )
        }
        composeTestRule.waitForIdle()

        // 12 PM initial state: 11 (above), 12 (center selected), 1 (below), PM selected
        composeTestRule.onNodeWithTag("wheel_hour_item_11").assertIsDisplayed().assertIsNotSelected()
        composeTestRule.onNodeWithTag("wheel_hour_item_12").assertIsDisplayed().assertIsSelected()
        composeTestRule.onNodeWithTag("wheel_hour_item_1").assertIsDisplayed().assertIsNotSelected()
        composeTestRule.onNodeWithTag("wheel_ampm_pm").assertIsSelected()
        composeTestRule.onNodeWithTag("wheel_ampm_am").assertIsNotSelected()

        // Wrap forward 12 -> 1 must remain PM (13:15)
        composeTestRule.onNodeWithTag("wheel_hour_item_1").performClick()
        composeTestRule.waitForIdle()
        assertEquals(13, hour)
        assertEquals(15, minute)
        composeTestRule.onNodeWithTag("wheel_ampm_pm").assertIsSelected()

        // Wrap backward 1 -> 12 must remain PM (12:15)
        composeTestRule.onNodeWithTag("wheel_hour_item_12").performClick()
        composeTestRule.waitForIdle()
        assertEquals(12, hour)
        composeTestRule.onNodeWithTag("wheel_ampm_pm").assertIsSelected()

        // Explicitly switch to AM -> 00:15
        composeTestRule.onNodeWithTag("wheel_ampm_am").performClick()
        composeTestRule.waitForIdle()
        assertEquals(0, hour)
        composeTestRule.onNodeWithTag("wheel_ampm_am").assertIsSelected()
    }

    @Test
    fun `4 new alarm uses draft time inline without dialog or numpad and persists only on save`() = runBlocking {
        AlarmEditViewModel.nowTimeProvider = { LocalTime.of(7, 32) } // rounds up to 07:35
        val viewModel = AlarmEditViewModel(
            savedStateHandle = SavedStateHandle(mapOf("alarmId" to -1L)),
            context = context,
            repository = repository,
            scheduler = scheduler,
            calculator = NextAlarmCalculator(),
            preferencesManager = preferencesManager
        )

        var navigatedBack = false
        composeTestRule.setContent {
            AlarmEditScreen(
                onNavigateBack = { navigatedBack = true },
                onOpenUpcomingTimeline = {},
                onOpenHolidayCalendar = {},
                viewModel = viewModel
            )
        }
        composeTestRule.waitUntil(timeoutMillis = 5_000) {
            viewModel.uiState.value.isLoaded &&
                composeTestRule.onAllNodesWithTag("wheel_hour").fetchSemanticsNodes().isNotEmpty()
        }
        composeTestRule.waitForIdle()

        // Initial new alarm value on wheel is 07:35 (not 00:00)
        assertEquals(7, viewModel.uiState.value.hour)
        assertEquals(35, viewModel.uiState.value.minute)
        assertFalse(viewModel.uiState.value.hasUnsavedChanges)
        composeTestRule.onNodeWithTag("wheel_hour_item_07").assertIsSelected()
        composeTestRule.onNodeWithTag("wheel_minute_item_35").assertIsSelected()

        // No dialog, no numpad toggle
        composeTestRule.onNodeWithText(context.getString(R.string.alarm_edit_choose_time)).assertDoesNotExist()
        composeTestRule.onNodeWithText(context.getString(R.string.alarm_edit_numpad_entry)).assertDoesNotExist()

        // Adjust wheel directly -> draft updates immediately, DB untouched
        composeTestRule.onNodeWithTag("wheel_hour_item_08").performClick()
        composeTestRule.onNodeWithTag("wheel_minute_item_36").performClick()
        composeTestRule.waitForIdle()

        assertEquals(8, viewModel.uiState.value.hour)
        assertEquals(36, viewModel.uiState.value.minute)
        assertTrue(viewModel.uiState.value.hasUnsavedChanges)
        assertEquals(0, db.alarmDao().getAll().size)
        coVerify(exactly = 0) { scheduler.schedule(any()) }

        // Back prompts discard; discarding leaves DB empty
        composeTestRule.onNodeWithContentDescription(
            context.getString(R.string.alarm_edit_cancel_accessibility)
        ).performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText(context.getString(R.string.alarm_edit_discard_title)).assertIsDisplayed()
        composeTestRule.onNodeWithText(context.getString(R.string.alarm_edit_discard_action)).performClick()
        composeTestRule.waitForIdle()

        assertTrue(navigatedBack)
        assertEquals(0, db.alarmDao().getAll().size)
        coVerify(exactly = 0) { scheduler.schedule(any()) }
    }

    @Test
    fun `5 existing alarm preserves wheel selection across subpage navigation and recreation and saves`() = runBlocking {
        val insertedId = repository.save(
            Alarm(
                hour = 14,
                minute = 45,
                label = "Afternoon",
                isEnabled = true
            )
        )
        val viewModel = AlarmEditViewModel(
            savedStateHandle = SavedStateHandle(mapOf("alarmId" to insertedId)),
            context = context,
            repository = repository,
            scheduler = scheduler,
            calculator = NextAlarmCalculator(),
            preferencesManager = preferencesManager
        )

        var showEditor by mutableStateOf(true)
        var navigatedBack = false
        composeTestRule.setContent {
            if (showEditor) {
                AlarmEditScreen(
                    onNavigateBack = { navigatedBack = true },
                    onOpenUpcomingTimeline = {},
                    onOpenHolidayCalendar = {},
                    viewModel = viewModel
                )
            }
        }
        composeTestRule.waitUntil(timeoutMillis = 5_000) {
            viewModel.uiState.value.isLoaded &&
                composeTestRule.onAllNodesWithTag("wheel_hour").fetchSemanticsNodes().isNotEmpty()
        }
        composeTestRule.waitForIdle()

        // Initial existing alarm time 14:45
        composeTestRule.onNodeWithTag("wheel_hour_item_14").assertIsSelected()
        composeTestRule.onNodeWithTag("wheel_minute_item_45").assertIsSelected()

        // Change to 15:46
        composeTestRule.onNodeWithTag("wheel_hour_item_15").performClick()
        composeTestRule.onNodeWithTag("wheel_minute_item_46").performClick()
        composeTestRule.waitForIdle()
        assertEquals(15, viewModel.uiState.value.hour)
        assertEquals(46, viewModel.uiState.value.minute)

        // Navigate to Sound subpage and back to Overview
        composeTestRule.onNodeWithTag("alarm_edit_list")
            .performScrollToNode(hasText(context.getString(R.string.alarm_edit_page_sound)))
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText(context.getString(R.string.alarm_edit_page_sound)).performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithContentDescription(
            context.getString(R.string.alarm_edit_back_overview_accessibility)
        ).performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("alarm_edit_list").performScrollToIndex(0)
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithTag("wheel_hour_item_15").assertIsSelected()
        composeTestRule.onNodeWithTag("wheel_minute_item_46").assertIsSelected()

        // Simulate UI recreation with surviving ViewModel
        showEditor = false
        composeTestRule.waitForIdle()
        showEditor = true
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("alarm_edit_list").performScrollToIndex(0)
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithTag("wheel_hour_item_15").assertIsSelected()
        composeTestRule.onNodeWithTag("wheel_minute_item_46").assertIsSelected()

        // Save persists 15:46 and schedules
        composeTestRule.onNodeWithText(context.getString(R.string.alarm_edit_save_changes)).performClick()
        composeTestRule.waitUntil(timeoutMillis = 5_000) { navigatedBack }
        composeTestRule.waitForIdle()

        assertTrue(navigatedBack)
        val saved = repository.getById(insertedId)!!
        assertEquals(15, saved.hour)
        assertEquals(46, saved.minute)
        coVerify(exactly = 1) { scheduler.schedule(match { it.id == insertedId && it.hour == 15 && it.minute == 46 }) }
    }

    @Test
    fun `6 wheel drag does not scroll parent editor list and exposes accessibility semantics`() = runBlocking {
        AlarmEditViewModel.nowTimeProvider = { LocalTime.of(10, 15) }
        val viewModel = AlarmEditViewModel(
            savedStateHandle = SavedStateHandle(mapOf("alarmId" to -1L)),
            context = context,
            repository = repository,
            scheduler = scheduler,
            calculator = NextAlarmCalculator(),
            preferencesManager = preferencesManager
        )

        composeTestRule.setContent {
            AlarmEditScreen(
                onNavigateBack = {},
                onOpenUpcomingTimeline = {},
                onOpenHolidayCalendar = {},
                viewModel = viewModel
            )
        }
        composeTestRule.waitUntil(timeoutMillis = 5_000) {
            viewModel.uiState.value.isLoaded &&
                composeTestRule.onAllNodesWithTag("wheel_hour").fetchSemanticsNodes().isNotEmpty()
        }
        composeTestRule.waitForIdle()

        // Accessibility contentDescription and stateDescription present
        composeTestRule.onNodeWithTag("wheel_hour").assert(
            SemanticsMatcher.expectValue(
                SemanticsProperties.ContentDescription,
                listOf(context.getString(R.string.time_picker_hour_wheel))
            )
        ).assert(
            SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "10")
        )
        composeTestRule.onNodeWithTag("wheel_minute").assert(
            SemanticsMatcher.expectValue(
                SemanticsProperties.ContentDescription,
                listOf(context.getString(R.string.time_picker_minute_wheel))
            )
        ).assert(
            SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "20")
        )

        // Swiping on the minute wheel changes minute without scrolling top card off screen
        composeTestRule.onNodeWithTag("wheel_minute").performTouchInput {
            swipeUp()
        }
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithText(context.getString(R.string.alarm_edit_preview_title)).assertIsDisplayed()
        assertTrue(viewModel.uiState.value.minute in 0..59)
        assertTrue(viewModel.uiState.value.minute != 20)
    }

    @Test
    fun `7 quick alarm absolute mode and one-time override reuse cyclic wheel cleanly`() {
        var createdAbsHour = -1
        var createdAbsMinute = -1
        var showQuick by mutableStateOf(true)
        var showOverride by mutableStateOf(false)

        var appliedHour = -1
        var appliedMinute = -1
        val targetDate = LocalDate.of(2026, 12, 1)
        var overrideTarget by mutableStateOf(
            OneTimeOverrideTarget(
                alarmId = 55L,
                expectedScheduledAt = 1_800_000_000_000L,
                expectedBaseTriggerTime = 1_800_000_000_000L,
                expectedGeneration = 1,
                expectedRevision = 1,
                alarmLabel = "Work",
                baseHour = 7,
                baseMinute = 0,
                repeatSummary = "Weekdays",
                targetDate = targetDate,
                selectedHour = 7,
                selectedMinute = 0
            )
        )

        composeTestRule.setContent {
            if (showQuick) {
                QuickAlarmCreateDialog(
                    is24HourFormat = true,
                    onDismissRequest = { showQuick = false },
                    onCreateRelative = { _, _, _, _, _ -> QuickCreationResult.ValidationRejected },
                    onCreateAbsolute = { h, m, _, _, _, _ ->
                        createdAbsHour = h
                        createdAbsMinute = m
                        QuickCreationResult.CreatedAndArmed(10L, 1_800_000_000_000L)
                    }
                )
            }
            if (showOverride) {
                OneTimeOverrideSheet(
                    target = overrideTarget,
                    is24Hour = true,
                    onTimeChange = { h, m ->
                        overrideTarget = overrideTarget.copy(selectedHour = h, selectedMinute = m)
                    },
                    onApplyTime = { h, m ->
                        appliedHour = h
                        appliedMinute = m
                    },
                    onSkipOnce = {},
                    onCancelOverride = {},
                    onDismiss = { showOverride = false }
                )
            }
        }
        composeTestRule.waitForIdle()

        // Quick opens relative-first
        composeTestRule.onNodeWithText(context.getString(R.string.quick_alarm_minutes_label)).assertIsDisplayed()

        // Switch to Absolute mode -> uses shared cyclic WheelTimePicker
        composeTestRule.onNodeWithText(context.getString(R.string.quick_alarm_mode_absolute)).performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("wheel_hour").assertIsDisplayed()
        composeTestRule.onNodeWithTag("wheel_minute").assertIsDisplayed()

        composeTestRule.onNodeWithTag("wheel_hour").performTouchInput { swipeUp() }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText(context.getString(R.string.alarm_edit_save_time)).performClick()
        composeTestRule.waitForIdle()

        assertTrue(createdAbsHour in 0..23)
        assertTrue(createdAbsMinute in 0..59)

        // Verify OneTimeOverrideSheet preserves target date & wheel state without reverting to 00:00
        showQuick = false
        showOverride = true
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithTag("wheel_hour").performScrollTo()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("wheel_hour_item_06").performSemanticsAction(SemanticsActions.OnClick)
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("wheel_minute_item_59").performSemanticsAction(SemanticsActions.OnClick)
        composeTestRule.waitForIdle()

        assertEquals(6, overrideTarget.selectedHour)
        assertEquals(59, overrideTarget.selectedMinute)
        assertEquals(targetDate, overrideTarget.targetDate)

        composeTestRule.onNodeWithText(context.getString(R.string.one_time_override_button_apply_time))
            .performScrollTo()
            .performSemanticsAction(SemanticsActions.OnClick)
        composeTestRule.waitForIdle()
        assertEquals(6, appliedHour)
        assertEquals(59, appliedMinute)
    }
}
