package com.sysadmindoc.alarmclock.ui.components

import android.app.Application
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.sysadmindoc.alarmclock.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en", application = Application::class)
class WheelTimePickerUiTest {
    @get:Rule val compose = createComposeRule()
    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private val draft = mutableStateOf(TimePickerValue(7, 30))
    private val edits = mutableListOf<TimePickerValue>()

    private fun show(use24Hour: Boolean) {
        compose.setContent {
            LazyColumn {
                item {
                    WheelTimePicker(draft.value.hour, draft.value.minute, use24Hour) { h, m ->
                        draft.value = TimePickerValue(h, m)
                        edits.add(draft.value)
                    }
                }
            }
        }
        compose.waitForIdle()
    }

    private fun wheel(label: Int) =
        compose.onNodeWithContentDescription(app.getString(label)).fetchSemanticsNode().config

    private fun step(label: Int, action: Int) {
        val actions = wheel(label)[SemanticsActions.CustomActions]
        compose.runOnIdle { assertTrue(actions.single { it.label == app.getString(action) }.action()) }
        compose.waitForIdle()
    }

    @Test
    fun initialAndExternalDraftUpdatesNeverWriteBack() {
        show(true)
        assertEquals("07", wheel(R.string.alarm_wheel_hour)[SemanticsProperties.StateDescription])
        assertEquals("30", wheel(R.string.alarm_wheel_minute)[SemanticsProperties.StateDescription])
        compose.runOnIdle { draft.value = TimePickerValue(23, 59) }
        assertEquals("23", wheel(R.string.alarm_wheel_hour)[SemanticsProperties.StateDescription])
        assertEquals("59", wheel(R.string.alarm_wheel_minute)[SemanticsProperties.StateDescription])
        compose.runOnIdle { assertTrue(edits.isEmpty()) }
    }

    @Test
    fun independentWrapsEmitOneChangePerStep() {
        draft.value = TimePickerValue(0, 0)
        show(true)
        step(R.string.alarm_wheel_minute, R.string.alarm_wheel_previous)
        step(R.string.alarm_wheel_hour, R.string.alarm_wheel_previous)
        step(R.string.alarm_wheel_minute, R.string.alarm_wheel_next)
        step(R.string.alarm_wheel_hour, R.string.alarm_wheel_next)
        compose.runOnIdle {
            assertEquals(
                listOf(TimePickerValue(0, 59), TimePickerValue(23, 59),
                    TimePickerValue(23, 0), TimePickerValue(0, 0)),
                edits
            )
        }
    }

    @Test
    fun periodSelectionPreservesMinuteAndDoesNotEmitDuplicates() {
        draft.value = TimePickerValue(0, 17)
        show(false)
        assertEquals("12", wheel(R.string.alarm_wheel_hour)[SemanticsProperties.StateDescription])
        repeat(2) { compose.onNodeWithText(app.getString(R.string.alarm_edit_pm)).performClick() }
        step(R.string.alarm_wheel_hour, R.string.alarm_wheel_next)
        compose.onNodeWithText(app.getString(R.string.alarm_edit_am)).performClick()
        compose.runOnIdle {
            assertEquals(listOf(TimePickerValue(12, 17), TimePickerValue(13, 17), TimePickerValue(1, 17)), edits)
        }
    }
}
