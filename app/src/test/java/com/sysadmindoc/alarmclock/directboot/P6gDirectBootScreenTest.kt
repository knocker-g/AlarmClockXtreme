package com.sysadmindoc.alarmclock.directboot

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.sysadmindoc.alarmclock.directboot.outputauthority.SharedOutputAuthorityGate
import java.time.Duration
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowMediaPlayer

/** ACX Phase 4 P6-G: the screen before the first unlock follows its service, also when the end comes from elsewhere. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class P6gDirectBootScreenTest {
    private lateinit var context: Context
    private lateinit var deContext: Context
    private val at = 1_700_000_000_000L

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        deContext = context.createDeviceProtectedStorageContext()
        // Another test class may have left the shared gate switched on; then the first test here could neither ring nor stop.
        SharedOutputAuthorityGate.getInstance(context).apply { isEnabled = false; arbiter.clearForTesting() }
        DirectBootServiceTestFixture.clearAllDirectBootPrefs(deContext)
        DirectBootServiceTestFixture.configureAudioAndVibrationEnvironment(context)
        shadowOf(context as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    @After
    fun tearDown() {
        DirectBootServiceTestFixture.clearAllDirectBootPrefs(deContext)
        ShadowMediaPlayer.resetStaticState()
        SharedOutputAuthorityGate.getInstance(context).apply { isEnabled = false; arbiter.clearForTesting() }
    }

    private fun intent(action: String, id: Long, at: Long) = Intent(context, DirectBootAlarmService::class.java).apply {
        this.action = action
        putExtra(DirectBootAlarmReceiver.EXTRA_ALARM_ID, id)
        putExtra(DirectBootAlarmReceiver.EXTRA_TRIGGER_TIME, at)
        putExtra(DirectBootV2NormalIntentIdentity.EXTRA_GENERATION, 0)
        putExtra(DirectBootV2NormalIntentIdentity.EXTRA_INSTANCE_TOKEN, "")
        putExtra(DirectBootV2NormalIntentIdentity.EXTRA_RESTORE_EPOCH, 0L)
        putExtra(DirectBootAlarmReceiver.EXTRA_TIME_LABEL, "$id")
    }

    private fun screen(id: Long, at: Long): ActivityController<DirectBootAlarmActivity> = Robolectric.buildActivity(
        DirectBootAlarmActivity::class.java, DirectBootAlarmActivity.intent(context, id, "$id", 0, "", 0L, at)
    ).create().start().resume()

    private fun idle(millis: Long = 100L) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(millis))

    @Test
    fun stopFromNotification_closesTheScreen() {
        val service = Robolectric.buildService(DirectBootAlarmService::class.java).create()
        service.get().onStartCommand(intent(DirectBootAlarmService.ACTION_START, 1L, at), 0, 1)
        val screen = screen(1L, at)
        idle()
        assertFalse(screen.get().isFinishing)
        service.get().onStartCommand(intent(DirectBootAlarmService.ACTION_STOP, 1L, at), 0, 2)
        idle()
        assertTrue(screen.get().isFinishing)
        screen.destroy(); service.destroy()
    }

    /** No one confirmed that the stop button is visible, so the short limit applies; the screen may not outlive it. */
    @Test
    fun automaticStop_closesTheScreen() {
        val service = Robolectric.buildService(DirectBootAlarmService::class.java).create()
        service.get().onStartCommand(intent(DirectBootAlarmService.ACTION_START, 1L, at), 0, 1)
        val screen = screen(1L, at)
        idle()
        assertFalse(screen.get().isFinishing)
        idle(DirectBootServiceTestFixture.AUTO_STOP_MS + 1_000L)
        assertEquals(-1L, DirectBootServiceTestFixture.currentAlarmId(service.get()))
        assertTrue(screen.get().isFinishing)
        screen.destroy(); service.destroy()
    }

    /** The screen shows and stops the alarm that rings now, not the one it was opened for. */
    @Test
    fun nextAlarmRings_theScreenFollowsIt() {
        val service = Robolectric.buildService(DirectBootAlarmService::class.java).create()
        service.get().onStartCommand(intent(DirectBootAlarmService.ACTION_START, 1L, at), 0, 1)
        val screen = screen(1L, at)
        idle()
        service.get().onStartCommand(intent(DirectBootAlarmService.ACTION_START, 2L, at + 60_000L), 0, 2)
        idle()
        assertEquals(2L, DirectBootServiceTestFixture.currentAlarmId(service.get()))
        assertFalse(screen.get().isFinishing)
        assertEquals(2L, screen.get().intent.getLongExtra(DirectBootAlarmReceiver.EXTRA_ALARM_ID, -1L))
        service.get().onStartCommand(intent(DirectBootAlarmService.ACTION_STOP, 1L, at), 0, 3)
        idle()
        assertEquals("The old stop does not reach the next alarm", 2L, DirectBootServiceTestFixture.currentAlarmId(service.get()))
        assertFalse(screen.get().isFinishing)
        service.get().onStartCommand(intent(DirectBootAlarmService.ACTION_STOP, 2L, at + 60_000L), 0, 4)
        idle()
        assertTrue(screen.get().isFinishing)
        screen.destroy(); service.destroy()
    }
}
