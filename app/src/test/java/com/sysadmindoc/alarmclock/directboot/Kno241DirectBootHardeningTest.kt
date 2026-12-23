package com.sysadmindoc.alarmclock.directboot

import android.app.AlarmManager
import android.app.Application
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.sysadmindoc.alarmclock.data.model.Alarm
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class Kno241DirectBootHardeningTest {

    private lateinit var appContext: Context
    private lateinit var context: Context
    private lateinit var deContext: Context
    private lateinit var alarmManager: AlarmManager
    private lateinit var shadowAlarmManager: ShadowAlarmManager

    private fun wrapWithAlarmManager(am: AlarmManager): Context {
        val baseDe = appContext.createDeviceProtectedStorageContext()
        val deWrapper = object : ContextWrapper(baseDe) {
            override fun isDeviceProtectedStorage(): Boolean = true
            override fun createDeviceProtectedStorageContext(): Context = this
            override fun getSystemService(name: String): Any? {
                if (name == Context.ALARM_SERVICE) return am
                return super.getSystemService(name)
            }
        }
        return object : ContextWrapper(appContext) {
            override fun isDeviceProtectedStorage(): Boolean = false
            override fun createDeviceProtectedStorageContext(): Context = deWrapper
            override fun getSystemService(name: String): Any? {
                if (name == Context.ALARM_SERVICE) return am
                return super.getSystemService(name)
            }
        }
    }

    @Before
    fun setUp() {
        appContext = ApplicationProvider.getApplicationContext()
        deContext = appContext.createDeviceProtectedStorageContext()
        alarmManager = appContext.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        shadowAlarmManager = shadowOf(alarmManager)
        context = wrapWithAlarmManager(alarmManager)
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        DirectBootAlarmCache.resetFiredMarkerSeamsForTesting()
        DirectBootAlarmCache.resetD4TestingSeams()
        DirectBootAlarmCache.clear(context)
        deContext.getSharedPreferences("direct_boot_next_alarm", Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    @After
    fun tearDown() {
        DirectBootAlarmCache.resetFiredMarkerSeamsForTesting()
        DirectBootAlarmCache.resetD4TestingSeams()
        DirectBootAlarmCache.clear(context)
    }

    @Test
    fun red_updatedAtOnlyResave_preservesOccurrenceUriAndDoesNotLeakOldPi() {
        val now1 = 1_800_000_000_000L
        val trigger = now1 + 600_000L
        val alarm = Alarm(id = 10L, hour = 7, minute = 0, isEnabled = true, generation = 2, revision = 1)

        DirectBootAlarmCache.saveIfEarlier(context, alarm, trigger, now = now1)
        val snap1 = DirectBootAlarmCache.read(context)
        assertNotNull(snap1)
        val arm1 = DirectBootAlarmCache.scheduleCachedAlarmWithResult(context, now = now1)
        assertTrue("Initial fallback arm must succeed", arm1.isArmed)
        assertEquals(1, shadowAlarmManager.scheduledAlarms.size)

        // Same occurrence re-saved later (only updatedAt changes)
        val now2 = now1 + 30_000L
        DirectBootAlarmCache.saveIfEarlier(context, alarm, trigger, now = now2)
        val snap2 = DirectBootAlarmCache.read(context)
        assertNotNull(snap2)

        assertEquals(
            "updatedAt-only re-save must preserve the same V1 occurrence URI",
            DirectBootAlarmReceiver.occurrenceUri(snap1!!),
            DirectBootAlarmReceiver.occurrenceUri(snap2!!)
        )

        // Cancelling snap2 must cancel the armed PI with 0 leftover OS alarms
        val outcome = DirectBootAlarmCache.removeIfMatchesWithOutcome(context, 10L, snap2)
        assertEquals(DirectBootAlarmCache.DirectBootV1RemoveStatus.CLEARED, outcome.status)
        assertEquals("Old PI must not remain armed after cancelling updatedAt-refreshed snapshot", 0, shadowAlarmManager.scheduledAlarms.size)
    }

    @Test
    fun red_saveIfEarlier_sameAlarmUpgradeFromLegacyGen0_cancelsOldPi() {
        val now = 1_800_000_000_000L
        val trigger = now + 600_000L
        val legacyAlarm = Alarm(id = 11L, hour = 7, minute = 0, isEnabled = true, generation = 0, revision = 1)

        DirectBootAlarmCache.saveIfEarlier(context, legacyAlarm, trigger, now = now)
        val legacySnap = DirectBootAlarmCache.read(context)!!
        assertNull("Legacy gen=0 snapshot must use data-less PI URI", DirectBootAlarmReceiver.occurrenceUri(legacySnap))

        val armLegacy = DirectBootAlarmCache.scheduleCachedAlarmWithResult(context, now = now)
        assertTrue(armLegacy.isArmed)
        assertEquals(1, shadowAlarmManager.scheduledAlarms.size)

        // Production upgrade sequence (mirrors AlarmScheduler.scheduleSystemAlarm):
        // 1) Read proven saved legacy gen=0 snapshot before set
        val fallbackBeforeSet = DirectBootAlarmCache.read(context)!!.takeIf { it.alarmId == 11L }!!
        // 2) Cancel the proven saved legacy gen=0 data-less PI
        val cancelLegacy = DirectBootAlarmCache.cancelSnapshot(context, fallbackBeforeSet)
        assertTrue("Cancelling proven saved legacy gen=0 PI must succeed, got $cancelLegacy", cancelLegacy is DirectBootFallbackCancelResult.Cancelled)
        assertEquals(
            "Upgrading proven saved legacy gen=0 snapshot must cancel old data-less PI",
            0,
            shadowAlarmManager.scheduledAlarms.size
        )

        // 3) Save upgraded versioned gen=1 snapshot, arm it, and verify legitimate cancel cleans it
        val upgradedAlarm = legacyAlarm.copy(generation = 1, revision = 2)
        DirectBootAlarmCache.saveIfEarlier(context, upgradedAlarm, trigger, now = now + 1_000L)
        val armUpgraded = DirectBootAlarmCache.scheduleCachedAlarmWithResult(context, now = now + 2_000L)
        assertTrue(armUpgraded.isArmed)
        assertEquals(1, shadowAlarmManager.scheduledAlarms.size)

        // Verify cancelling legacy gen=0 again cannot touch the upgraded gen=1 PI (different URI)
        DirectBootAlarmCache.cancelSnapshot(context, fallbackBeforeSet)
        assertEquals(
            "Stale legacy gen=0 cancel must NOT cancel upgraded versioned gen=1 PI",
            1,
            shadowAlarmManager.scheduledAlarms.size
        )

        val upgradedSnap = DirectBootAlarmCache.read(context)!!
        val cancelOutcome = DirectBootAlarmCache.removeIfMatchesWithOutcome(context, 11L, upgradedSnap)
        assertEquals(DirectBootAlarmCache.DirectBootV1RemoveStatus.CLEARED, cancelOutcome.status)
        assertEquals(0, shadowAlarmManager.scheduledAlarms.size)
    }

    @Test
    fun red_corruptPrefTypeInAlarmId_failsClosedInsteadOfCrashing() {
        val dePrefs = context.createDeviceProtectedStorageContext()
            .getSharedPreferences("direct_boot_next_alarm", Context.MODE_PRIVATE)
        dePrefs.edit()
            .putString("alarm_id", "CORRUPT_STRING_NOT_LONG")
            .putLong("trigger_time", 1_800_000_600_000L)
            .commit()

        val readResult = DirectBootAlarmCache.read(context)
        assertNull("Corrupt SharedPreferences type must fail closed to null instead of throwing ClassCastException", readResult)
    }

    @Test
    fun v2QueueAndFiredWitnessRemainUntouchedDuringV1Cancellation() {
        val now = 1_800_000_000_000L
        val trigger = now + 600_000L
        val alarm = Alarm(id = 12L, hour = 7, minute = 0, isEnabled = true, generation = 1, revision = 1)
        DirectBootAlarmCache.saveIfEarlier(context, alarm, trigger, now = now)
        val snap = DirectBootAlarmCache.read(context)!!
        DirectBootAlarmCache.scheduleCachedAlarmWithResult(context, now = now)

        val dePrefs = context.createDeviceProtectedStorageContext()
            .getSharedPreferences("direct_boot_next_alarm", Context.MODE_PRIVATE)
        val sentinelV2 = """{"schemaVersion":1,"items":[{"alarmId":99}]}"""
        dePrefs.edit()
            .putString(DirectBootAlarmCache.KEY_QUEUE_PAYLOAD, sentinelV2)
            .putLong("fired_alarm_id", 99L)
            .putLong("fired_trigger_time", now - 10_000L)
            .commit()

        val outcome = DirectBootAlarmCache.removeIfMatchesWithOutcome(context, 12L, snap)
        assertEquals(DirectBootAlarmCache.DirectBootV1RemoveStatus.CLEARED, outcome.status)
        assertEquals(sentinelV2, dePrefs.getString(DirectBootAlarmCache.KEY_QUEUE_PAYLOAD, null))
        assertEquals(99L, dePrefs.getLong("fired_alarm_id", -1L))
        assertEquals(0, shadowAlarmManager.scheduledAlarms.size)
    }

    /** Delivers the intent the OS really holds through the receiver and into a real service start. */
    private fun deliverArmedFallbackToService(alarm: Alarm, trigger: Long, now: Long): Pair<Intent, Long> {
        DirectBootAlarmCache.clear(context)
        DirectBootAlarmCache.saveIfEarlier(context, alarm, trigger, now = now)
        assertTrue(DirectBootAlarmCache.scheduleCachedAlarmWithResult(context, now = now).isArmed)
        val armed = shadowOf(shadowAlarmManager.scheduledAlarms.single().operation).savedIntent
        val started = mutableListOf<Intent>()
        DirectBootAlarmReceiver().onReceive(object : ContextWrapper(context) {
            override fun startForegroundService(service: Intent): ComponentName {
                started += service
                return ComponentName(packageName, DirectBootAlarmService::class.java.name)
            }
        }, armed)
        val serviceIntent = started.single()
        val controller = Robolectric.buildService(DirectBootAlarmService::class.java, serviceIntent).create()
        return try {
            controller.startCommand(0, 1)
            serviceIntent to DirectBootServiceTestFixture.currentAlarmId(controller.get())
        } finally {
            controller.destroy()
            shadowAlarmManager.scheduledAlarms.toList().forEach { alarmManager.cancel(it.operation!!) }
        }
    }

    @Test
    fun red_versionedV1Fallback_isAcceptedByServiceAsLegacyLane() {
        DirectBootServiceTestFixture.configureAudioAndVibrationEnvironment(appContext)
        val now = System.currentTimeMillis()
        for (generation in listOf(0, 1, 3)) {
            val id = 40L + generation
            val alarm = Alarm(id = id, hour = 7, minute = 0, isEnabled = true, generation = generation, revision = 1)
            val (serviceIntent, activeId) = deliverArmedFallbackToService(alarm, now + 60_000L, now)
            assertNull("V1 occurrence URI must stay out of the V2-only service data channel (gen=$generation)", serviceIntent.data)
            assertEquals("Pre-unlock fallback MUST ring (gen=$generation)", id, activeId)
        }
    }

    /** Runs a real V1 start and returns the tones the built-in generator played, before and after Stop. */
    private fun ringPreUnlock(alarm: Alarm): Pair<List<org.robolectric.shadows.ShadowToneGenerator.Tone>, String?> {
        org.robolectric.shadows.ShadowToneGenerator.reset()
        val now = System.currentTimeMillis()
        val trigger = now + 60_000L
        val snapshot = DirectBootAlarmSnapshot.fromAlarm(alarm, trigger, "7:00 AM", now)
        val start = Intent(shadowOf(DirectBootAlarmReceiver.pendingIntent(context, snapshot)).savedIntent)
            .setClass(appContext, DirectBootAlarmService::class.java)
            .setAction(DirectBootAlarmService.ACTION_START)
            .setData(null)
        val controller = Robolectric.buildService(DirectBootAlarmService::class.java, start).create()
        try {
            controller.startCommand(0, 1)
            val outcome = deContext.getSharedPreferences("direct_boot_next_alarm", Context.MODE_PRIVATE)
                .getString("fired_output_status", null)
            return org.robolectric.shadows.ShadowToneGenerator.getPlayedTones().toList() to outcome
        } finally {
            controller.destroy()
        }
    }

    private fun setSystemAlarmSound(uri: String?, registered: Boolean) {
        val resolver = appContext.contentResolver
        android.provider.Settings.System.putString(resolver, android.provider.Settings.System.ALARM_ALERT, uri)
        android.provider.Settings.System.putString(resolver, "alarm_alert_set", if (registered) "1" else null)
    }

    private val soundOnly = Alarm(id = 71L, hour = 7, minute = 0, isEnabled = true, generation = 1, revision = 1, vibrationEnabled = false)

    @Test
    fun red_unregisteredSystemAlarmSound_stillRingsBeforeUnlock() {
        setSystemAlarmSound(null, registered = false)
        val (tones, outcome) = ringPreUnlock(soundOnly)
        assertEquals("A pre-unlock alarm MUST NOT be silent because the system tone is not registered yet", 1, tones.size)
        assertEquals("OUTPUT_START_ACCEPTED", outcome)
    }

    @Test
    fun red_unreadableSystemAlarmSound_stillRingsBeforeUnlock() {
        setSystemAlarmSound("content://media/internal/audio/media/404", registered = true)
        assertEquals(1, ringPreUnlock(soundOnly).first.size)
    }

    @Test
    fun systemAlarmSoundChosenAsNone_staysSilentBeforeUnlock() {
        setSystemAlarmSound(null, registered = true)
        assertEquals("An explicit None in system settings is respected", 0, ringPreUnlock(soundOnly).first.size)
    }

    @Test
    fun silentAlarm_neverUsesTheBuiltInTone() {
        setSystemAlarmSound(null, registered = false)
        assertEquals(0, ringPreUnlock(soundOnly.copy(ringtoneUri = "silent")).first.size)
    }

    @Test
    fun playableSystemAlarmSound_doesNotUseTheBuiltInTone() {
        setSystemAlarmSound("content://media/internal/audio/media/9", registered = true)
        DirectBootServiceTestFixture.configureAudioAndVibrationEnvironment(appContext)
        val (tones, outcome) = ringPreUnlock(soundOnly)
        assertEquals(0, tones.size)
        assertEquals("OUTPUT_START_ACCEPTED", outcome)
    }
}
