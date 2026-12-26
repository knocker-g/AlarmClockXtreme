package com.sysadmindoc.alarmclock.ui.settings

import android.content.Context
import android.os.UserManager
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import com.sysadmindoc.alarmclock.R
import com.sysadmindoc.alarmclock.data.preferences.AppSettings
import com.sysadmindoc.alarmclock.domain.AlarmReview
import com.sysadmindoc.alarmclock.domain.AlarmReviewNeed
import com.sysadmindoc.alarmclock.domain.P6eRig
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager
import org.robolectric.shadows.ShadowLooper

/** ACX Phase 4 P6-E: what the user sees and presses is what is confirmed, and nothing else. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AlarmReviewScreenTest {
    @get:Rule
    val compose = createComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var rig: P6eRig
    private lateinit var viewModel: AlarmReviewViewModel

    @Before
    fun setUp() {
        shadowOf(context.getSystemService(UserManager::class.java)).setUserUnlocked(true)
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        rig = P6eRig(context)
        rig.db.openHelper.writableDatabase.execSQL("INSERT INTO sqlite_sequence(name, seq) VALUES ('alarms', 90000)")
        viewModel = AlarmReviewViewModel(rig.assessor, rig.scheduler, rig.repository, rig.prefs)
    }

    @After
    fun tearDown() = rig.db.close()

    private fun settle() {
        val end = System.currentTimeMillis() + 10_000L
        do {
            ShadowLooper.idleMainLooper()
            Thread.sleep(10)
        } while (viewModel.state.value.working && System.currentTimeMillis() < end)
        assertFalse("Still working", viewModel.state.value.working)
        ShadowLooper.idleMainLooper()
    }

    private fun refresh() = viewModel.refresh().also { settle() }
    private fun ids() = viewModel.state.value.reviews!!.map { it.alarm.id }.toSet()
    private fun text(id: Int, vararg args: Any) = context.getString(id, *args)

    @Test
    fun bulkConfirmation_coversOnlyWhatWasShown_andKeepsFailuresWithAReason() {
        val good = rig.createBeforeLedger(rig.definition(3))
        val changed = rig.createBeforeLedger(rig.definition(4))
        val smart = rig.createBeforeLedger(rig.definition(5).copy(smartAlarmEnabled = true))
        rig.createBeforeLedger(rig.definition(6).copy(isEnabled = false))
        refresh()
        val shown = viewModel.state.value.reviews!!
        assertEquals("Alarms that are off do not count", setOf(good, changed, smart), ids())

        val later = rig.createBeforeLedger(rig.definition(7))
        runBlocking { rig.db.alarmDao().update(rig.alarm(changed).copy(label = "changed")) }
        viewModel.confirm(shown)
        viewModel.confirm(shown) // the second tap of a double tap
        settle()

        assertEquals(1, viewModel.state.value.completed)
        assertEquals(setOf(changed, smart, later), ids())
        assertEquals(mapOf(changed to R.string.alarm_review_result_changed), viewModel.state.value.failures)
        assertEquals("SETTLED", rig.row(good)!!.reconcileState)
        listOf(changed, smart, later).forEach { assertNull(rig.row(it)) }

        viewModel.confirm(viewModel.state.value.reviews!!)
        settle()
        assertEquals(setOf(smart), ids())
        assertTrue(viewModel.state.value.failures.isEmpty())
    }

    @Test
    fun openingAndClosing_changesNothing() {
        val id = rig.createBeforeLedger()
        // The app adds its own sample alarm (id 1) in the background, at any moment. The alarms of the test start at 90001.
        fun reservations() = rig.os().filterKeys { it > 90_000L }
        val before = rig.alarm(id) to reservations()
        repeat(3) { refresh() }
        assertEquals(before, rig.alarm(id) to reservations())
        assertNull(rig.row(id))
    }

    @Test
    fun turningOff_followsTheAlarmList_andRespectsTheLock() {
        val id = rig.createBeforeLedger()
        refresh()
        rig.settings = AppSettings(cancellationLockMinutes = 120)
        runBlocking { rig.db.alarmDao().update(rig.alarm(id).copy(nextTriggerTime = System.currentTimeMillis() + 600_000L)) }
        viewModel.turnOff(viewModel.state.value.reviews!!.single())
        settle()
        assertTrue(rig.alarm(id).isEnabled)
        assertEquals(R.string.alarm_review_result_locked, viewModel.state.value.failures[id])

        rig.settings = AppSettings()
        viewModel.turnOff(viewModel.state.value.reviews!!.single())
        settle()
        assertFalse(rig.alarm(id).isEnabled)
        assertNull(rig.os()[id])
        assertTrue(ids().isEmpty())
    }

    @Test
    fun screen_asksBeforeConfirmingSeveral_andLocksButtonsWhileWorking() {
        val reviews = listOf(AlarmReviewNeed.CONFIRM, AlarmReviewNeed.CONFIRM, AlarmReviewNeed.EDIT, AlarmReviewNeed.RETRY, AlarmReviewNeed.WAIT)
            .mapIndexed { i, need -> AlarmReview(rig.definition(i + 2L, "alarm $i", id = i + 1L), emptyList(), 9L, need) }
        val state = mutableStateOf(AlarmReviewUiState(reviews = reviews, is24Hour = true))
        var confirmed: List<AlarmReview>? = null
        val edited = mutableListOf<Long>()
        compose.setContent {
            AlarmReviewContent(state.value, {}, { confirmed = it }, {}, {}, { edited += it }, {})
        }
        val list = compose.onNodeWithTag("alarm-review-list")
        fun button(id: Long, label: Int) = compose.onNode(hasText(text(label)) and hasAnyAncestor(hasTestTag("alarm-review-$id")))

        list.performScrollToNode(hasTestTag("alarm-review-3"))
        button(3L, R.string.alarm_review_edit).performClick()
        assertEquals(listOf(3L), edited)
        button(3L, R.string.alarm_review_keep).assertDoesNotExist()

        list.performScrollToNode(hasTestTag("alarm-review-all"))
        compose.onNodeWithTag("alarm-review-all").performClick()
        assertNull("Nothing happens before the answer", confirmed)
        // The list changes behind the question; the answer still covers what the question showed.
        state.value = state.value.copy(reviews = reviews + reviews[0].copy(alarm = reviews[0].alarm.copy(id = 77L)))
        compose.onNodeWithText(context.resources.getQuantityString(R.plurals.alarm_review_confirm_all_question, 2, 2)).assertExists()
        compose.onAllNodes(hasText(text(R.string.alarm_review_keep)) and hasAnyAncestor(androidx.compose.ui.test.isDialog()))[0].performClick()
        assertEquals(reviews.take(2), confirmed)

        state.value = AlarmReviewUiState(reviews = reviews.take(1), working = true)
        list.performScrollToNode(hasTestTag("alarm-review-1"))
        button(1L, R.string.alarm_review_keep).assertIsNotEnabled()
        button(1L, R.string.alarm_review_turn_off).assertIsNotEnabled()
    }

    @Test
    @Config(sdk = [33], qualifiers = "ja-w320dp-h480dp", fontScale = 2.0f)
    fun narrowJapaneseScreenWithLargeText_reachesEveryAction() {
        val review = AlarmReview(rig.definition(2, "朝", id = 1L), emptyList(), 9L, AlarmReviewNeed.CONFIRM)
        var kept = false
        compose.setContent {
            AlarmReviewContent(
                AlarmReviewUiState(reviews = listOf(review), failures = mapOf(1L to R.string.alarm_review_result_failed)),
                {}, { kept = true }, {}, {}, {}, {}
            )
        }
        for (label in listOf("この内容で使い続ける", "編集する", "オフにする")) {
            compose.onNodeWithTag("alarm-review-list").performScrollToNode(hasTestTag("alarm-review-1"))
            compose.onNodeWithText(label).assertExists()
        }
        compose.onNodeWithText("この内容で使い続ける").performClick()
        assertTrue(kept)
    }
}
