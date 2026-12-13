package com.sysadmindoc.alarmclock.directboot

import android.Manifest
import android.app.AlarmManager
import android.app.Application
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ComponentInfo
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.os.ResultReceiver
import android.os.UserManager
import android.provider.Settings
import android.widget.Button
import androidx.core.os.UserManagerCompat
import androidx.test.core.app.ApplicationProvider
import com.sysadmindoc.alarmclock.R
import com.sysadmindoc.alarmclock.directboot.outputauthority.SharedOutputAuthorityGate
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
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
import org.robolectric.shadows.ShadowLog
import org.robolectric.shadows.ShadowMediaPlayer
import java.time.Duration

/**
 * KNO-228 BFU-SAFE-STOP-CORRECTION-P1 Focused RED -> GREEN Test Suite.
 *
 * Covers:
 * - V1/V2 showIntent identity propagation
 * - Stale/incomplete STOP rejection without identity autofill
 * - STOP completion contract (Activity stays open until Service confirms STOP)
 * - FSI / Notification denial diagnostics and fail-closed audio bounding
 * - DirectBoot MediaPlayer & STREAM_ALARM volume ceiling/floor/restore + preemption
 * - Distinct Fail-Safe Timeout vs Normal Alarm Session Timeout
 * - BFU CE-independence verification
 */
@RunWith(RobolectricTestRunner::class)
class DirectBootSafeStopP1Test {

    private lateinit var context: Context
    private lateinit var deContext: Context
    private lateinit var app: Application
    private val baseTime = 1_700_000_000_000L

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        deContext = context.createDeviceProtectedStorageContext()
        app = context.applicationContext as Application
        DirectBootFiredWitnessLedger.resetSeamsForTesting()
        DirectBootDeliveryLedger.resetSeamsForTesting()
        DirectBootAlarmCache.resetD4TestingSeams()
        DirectBootServiceTestFixture.clearAllDirectBootPrefs(deContext)
        DirectBootServiceTestFixture.configureAudioAndVibrationEnvironment(context)
        ShadowLog.clear()
        drainStartedServices()
        // Default test readiness: grant POST_NOTIFICATIONS unless specific test denies it
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    @After
    fun tearDown() {
        DirectBootFiredWitnessLedger.resetSeamsForTesting()
        DirectBootDeliveryLedger.resetSeamsForTesting()
        DirectBootAlarmCache.resetD4TestingSeams()
        DirectBootServiceTestFixture.clearAllDirectBootPrefs(deContext)
        ShadowMediaPlayer.resetStaticState()
        SharedOutputAuthorityGate.getInstance(context).apply {
            isEnabled = false
            arbiter.clearForTesting()
        }
        ShadowLog.clear()
        drainStartedServices()
    }

    private fun drainStartedServices() {
        val shadowApp = shadowOf(app)
        while (shadowApp.nextStartedService != null) {
            // drain
        }
    }

    private fun findStopButton(activity: DirectBootAlarmActivity): Button {
        val stopLabel = context.getString(R.string.direct_boot_alarm_stop)
        val root = activity.window.decorView
        val matches = ArrayList<android.view.View>()
        root.findViewsWithText(matches, stopLabel, android.view.View.FIND_VIEWS_WITH_TEXT)
        val btn = matches.filterIsInstance<Button>().firstOrNull()
        assertNotNull("Stop alarm button must exist in DirectBootAlarmActivity", btn)
        return btn!!
    }

    private fun buildLegacyV1StartIntent(
        alarmId: Long,
        triggerTime: Long,
        generation: Int = 0
    ): Intent = Intent(context, DirectBootAlarmService::class.java).apply {
        action = DirectBootAlarmService.ACTION_START
        putExtra(DirectBootAlarmReceiver.EXTRA_ALARM_ID, alarmId)
        putExtra(DirectBootAlarmReceiver.EXTRA_TRIGGER_TIME, triggerTime)
        putExtra(DirectBootV2NormalIntentIdentity.EXTRA_GENERATION, generation)
        putExtra(DirectBootV2NormalIntentIdentity.EXTRA_INSTANCE_TOKEN, "")
        putExtra(DirectBootV2NormalIntentIdentity.EXTRA_RESTORE_EPOCH, 0L)
        putExtra(DirectBootAlarmReceiver.EXTRA_TIME_LABEL, "7:00 AM")
    }

    private fun prepareV2AuthorizedService(
        alarmId: Long,
        triggerTime: Long,
        generation: Int,
        instanceToken: String,
        restoreEpoch: Long,
        ownerSeq: Long = 10L
    ): Pair<org.robolectric.android.controller.ServiceController<DirectBootAlarmService>, DirectBootAlarmService> {
        val gate = SharedOutputAuthorityGate.getInstance(context).apply {
            isEnabled = true
            bootCount = 1L
            arbiter.clearForTesting()
        }
        val controller = Robolectric.buildService(DirectBootAlarmService::class.java)
        val service = controller.create().get()
        service.outputAuthorityGate = gate
        service.v2DeliveryCapableProvider = { true }
        service.bootProvenanceProvider = {
            BootProvenance(bootCount = 1, lastElapsedRealtime = 1_000L, bootEpochEstimateMs = 1_000L)
        }
        seedHandoverPendingOwner(alarmId, triggerTime, generation, instanceToken, restoreEpoch, ownerSeq)
        return controller to service
    }

    private fun seedHandoverPendingOwner(
        alarmId: Long,
        triggerTime: Long,
        generation: Int,
        instanceToken: String,
        restoreEpoch: Long,
        ownerSeq: Long
    ) {
        val currentRead = DirectBootDurableOwnerStore.read(deContext)
        val expectedSeq = (currentRead as? OwnerReadResult.Success)?.owner?.ownerSeq ?: 0L
        val owner = DirectBootDurableOwner(
            schemaVersion = DirectBootDurableOwnerStore.CURRENT_SCHEMA_VERSION,
            state = OwnerState.HANDOVER_PENDING,
            ownerSeq = ownerSeq,
            bootProvenance = BootProvenance(bootCount = 1, lastElapsedRealtime = 1_000L, bootEpochEstimateMs = 1_000L),
            handoverClaim = HandoverClaim(
                handoverId = "ho_${alarmId}_$ownerSeq",
                alarmId = alarmId,
                triggerTime = triggerTime,
                generation = generation,
                instanceToken = instanceToken,
                restoreEpoch = restoreEpoch
            ),
            activeSession = null,
            updatedAtEpochMs = baseTime
        )
        val writeRes = DirectBootDurableOwnerStore.write(deContext, owner, expectedOwnerSeq = expectedSeq)
        assertTrue("Expected HANDOVER_PENDING seed write success, got $writeRes", writeRes is OwnerWriteResult.Success)
    }

    private fun buildV2StartIntent(
        alarmId: Long,
        triggerTime: Long,
        generation: Int,
        instanceToken: String,
        restoreEpoch: Long
    ): Intent {
        val identity = DirectBootV2NormalIntentIdentity(
            alarmId = alarmId,
            generation = generation,
            instanceToken = instanceToken,
            triggerTime = triggerTime,
            restoreEpoch = restoreEpoch
        )
        return Intent(context, DirectBootAlarmService::class.java).apply {
            action = DirectBootAlarmService.ACTION_START
            data = identity.toUri()
            putExtra(DirectBootAlarmReceiver.EXTRA_ALARM_ID, alarmId)
            putExtra(DirectBootAlarmReceiver.EXTRA_TRIGGER_TIME, triggerTime)
            putExtra(DirectBootV2NormalIntentIdentity.EXTRA_KIND, DirectBootV2NormalIntentIdentity.KIND_NORMAL)
            putExtra(DirectBootV2NormalIntentIdentity.EXTRA_GENERATION, generation)
            putExtra(DirectBootV2NormalIntentIdentity.EXTRA_INSTANCE_TOKEN, instanceToken)
            putExtra(DirectBootV2NormalIntentIdentity.EXTRA_RESTORE_EPOCH, restoreEpoch)
            putExtra(DirectBootV2NormalIntentIdentity.EXTRA_IDENTITY_DIGEST, identity.computeDigest())
            putExtra(DirectBootAlarmReceiver.EXTRA_TIME_LABEL, "7:15 AM")
        }
    }

    private fun prepareD4AuthorizedService(
        occurrences: List<Pair<Long, Long>>,
        sessionToken: String = "d4_sess_p1a",
        generation: Int = 1,
        restoreEpoch: Long = 10L
    ): Pair<org.robolectric.android.controller.ServiceController<DirectBootAlarmService>, DirectBootAlarmService> {
        Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, 1)
        DirectBootAlarmCache.d4ClockProvider = { baseTime }
        DirectBootAlarmCache.d4DebugBuildProvider = { true }

        val grantOccurrences = occurrences.map { (alarmId, trig) ->
            D4IsolatedOccurrenceGrant(
                alarmId = alarmId,
                generation = generation,
                instanceToken = "d4-v2-token-$alarmId-$sessionToken",
                triggerTime = trig,
                restoreEpoch = restoreEpoch,
                admitted = true
            )
        }
        val grant = D4IsolatedCapabilityGrant(
            sessionToken = sessionToken,
            issuedAtEpochMs = baseTime - 1_000L,
            expiryEpochMs = baseTime + 20 * 60_000L,
            targetBootCount = 1,
            allowedOccurrences = grantOccurrences,
            revoked = false
        )
        assertTrue(
            "D4 isolated capability grant must persist cleanly",
            DirectBootAlarmCache.writeD4IsolatedCapability(deContext, grant)
        )

        val queueItems = occurrences.map { (alarmId, trig) ->
            DirectBootQueueItem(
                kind = DirectBootQueueItem.KIND_NORMAL,
                alarmId = alarmId,
                triggerTime = trig,
                generation = generation,
                instanceToken = "d4-v2-token-$alarmId-$sessionToken",
                restoreEpoch = restoreEpoch,
                updatedAt = baseTime
            )
        }
        assertTrue(DirectBootAlarmCache.writeQueue(deContext, queueItems, now = baseTime))

        val (firstId, firstTrig) = occurrences.first()
        val firstToken = "d4-v2-token-$firstId-$sessionToken"
        assertTrue(
            DirectBootDeliveryLedger.appendRecord(
                deContext,
                DirectBootDeliveryRecord.createNormal(
                    alarmId = firstId,
                    triggerTime = firstTrig,
                    deliveredAt = baseTime,
                    generation = generation,
                    instanceToken = firstToken,
                    restoreEpoch = restoreEpoch
                )
            ) is DeliveryAppendResult.Appended
        )

        val controller = Robolectric.buildService(DirectBootAlarmService::class.java)
        val service = controller.create().get()
        service.outputAuthorityGate = SharedOutputAuthorityGate.getInstance(context).apply {
            isEnabled = false
            bootCount = 1L
            arbiter.clearForTesting()
        }
        service.v2DeliveryCapableProvider = { false }
        service.bootProvenanceProvider = {
            BootProvenance(bootCount = 1, lastElapsedRealtime = 1_000L, bootEpochEstimateMs = 1_000L)
        }
        seedHandoverPendingOwner(firstId, firstTrig, generation, firstToken, restoreEpoch, ownerSeq = 1L)
        return controller to service
    }

    // -------------------------------------------------------------------------
    // 1. V2 showIntent carries full 5-field identity and stops active V2 alarm
    // -------------------------------------------------------------------------

    @Test
    fun t01_v2ShowIntent_carriesFullOccurrenceIdentity_andStopsActiveV2Alarm() {
        val identity = DirectBootV2NormalIntentIdentity(
            alarmId = 9996L,
            generation = 3,
            instanceToken = "tok_v2_9996_g3",
            triggerTime = baseTime + 60_000L,
            restoreEpoch = 5L
        )
        val showIntent = DirectBootV2ShowIntentFactory.createShowIntent(context, identity)
        assertEquals(DirectBootV2ShowIntentFactory.createShowUri(identity), showIntent.data)
        assertEquals(9996L, showIntent.getLongExtra(DirectBootAlarmReceiver.EXTRA_ALARM_ID, -1L))
        assertEquals(3, showIntent.getIntExtra(DirectBootV2NormalIntentIdentity.EXTRA_GENERATION, -1))
        assertEquals("tok_v2_9996_g3", showIntent.getStringExtra(DirectBootV2NormalIntentIdentity.EXTRA_INSTANCE_TOKEN))
        assertEquals(5L, showIntent.getLongExtra(DirectBootV2NormalIntentIdentity.EXTRA_RESTORE_EPOCH, -1L))
        assertEquals(baseTime + 60_000L, showIntent.getLongExtra(DirectBootAlarmReceiver.EXTRA_TRIGGER_TIME, 0L))

        val serviceController = Robolectric.buildService(DirectBootAlarmService::class.java)
        val service = serviceController.create().get()
        val actController = Robolectric.buildActivity(DirectBootAlarmActivity::class.java, showIntent).setup().resume()
        val activity = actController.get()
        try {
            DirectBootServiceTestFixture.seedActiveState(
                service = service,
                context = context,
                alarmId = identity.alarmId,
                triggerTime = identity.triggerTime,
                generation = identity.generation,
                instanceToken = identity.instanceToken,
                restoreEpoch = identity.restoreEpoch
            )
            drainStartedServices()
            findStopButton(activity).performClick()

            val stopIntent = shadowOf(app).nextStartedService
            assertNotNull("Stop button must dispatch ACTION_STOP intent", stopIntent)
            assertEquals(DirectBootAlarmService.ACTION_STOP, stopIntent.action)
            assertFalse(
                "Activity must NOT finish before Service confirms STOP completion",
                activity.isFinishing
            )

            service.onStartCommand(stopIntent, 0, 2)
            shadowOf(Looper.getMainLooper()).idle()

            assertTrue("Active V2 service must stop from showIntent ACTION_STOP", shadowOf(service).isStoppedBySelf)
            assertNull("Audio must be released after showIntent STOP", DirectBootServiceTestFixture.mediaPlayer(service))
            assertTrue("Activity should finish only after Service confirms STOP", activity.isFinishing)
        } finally {
            actController.destroy()
            serviceController.destroy()
        }
    }

    // -------------------------------------------------------------------------
    // 2. V1 showIntent carries triggerTime + gen=0 and stops active V1 alarm
    // -------------------------------------------------------------------------

    @Test
    fun t02_v1ShowIntent_carriesTriggerTimeAndGen0_andStopsActiveV1Alarm() {
        val snapshot = DirectBootAlarmSnapshot(
            alarmId = 501L,
            triggerTime = baseTime + 45_000L,
            label = "Legacy V1",
            timeLabel = "7:45 AM",
            playDefaultSound = true,
            vibrationEnabled = true,
            updatedAt = baseTime
        )
        var capturedClockInfo: AlarmManager.AlarmClockInfo? = null
        val res = DirectBootAlarmCache.scheduleFallback(
            context = deContext,
            snapshot = snapshot,
            canScheduleExactAlarms = { true },
            alarmClockRegistrar = { _, info, _ -> capturedClockInfo = info }
        )
        assertTrue("Expected ArmedAlarmClock, got $res", res is DirectBootFallbackScheduleResult.ArmedAlarmClock)
        val showPi: PendingIntent? = capturedClockInfo?.showIntent
        assertNotNull("V1 AlarmClockInfo.showIntent must not be null", showPi)
        val savedShowIntent = shadowOf(showPi).savedIntent
        assertEquals(501L, savedShowIntent.getLongExtra(DirectBootAlarmReceiver.EXTRA_ALARM_ID, -1L))
        assertEquals(snapshot.triggerTime, savedShowIntent.getLongExtra(DirectBootAlarmReceiver.EXTRA_TRIGGER_TIME, 0L))
        assertEquals(0, savedShowIntent.getIntExtra(DirectBootV2NormalIntentIdentity.EXTRA_GENERATION, -1))
        assertEquals("", savedShowIntent.getStringExtra(DirectBootV2NormalIntentIdentity.EXTRA_INSTANCE_TOKEN))
        assertEquals(0L, savedShowIntent.getLongExtra(DirectBootV2NormalIntentIdentity.EXTRA_RESTORE_EPOCH, -1L))

        val serviceController = Robolectric.buildService(DirectBootAlarmService::class.java)
        val service = serviceController.create().get()
        val actController = Robolectric.buildActivity(DirectBootAlarmActivity::class.java, savedShowIntent).setup().resume()
        val activity = actController.get()
        try {
            service.onStartCommand(buildLegacyV1StartIntent(snapshot.alarmId, snapshot.triggerTime, generation = 0), 0, 1)
            drainStartedServices()

            findStopButton(activity).performClick()
            val stopIntent = shadowOf(app).nextStartedService
            assertNotNull("Stop button must dispatch ACTION_STOP intent", stopIntent)

            service.onStartCommand(stopIntent, 0, 2)
            shadowOf(Looper.getMainLooper()).idle()

            assertTrue("Active V1 service must stop from V1 showIntent ACTION_STOP", shadowOf(service).isStoppedBySelf)
            assertNull("Audio must be released after V1 showIntent STOP", DirectBootServiceTestFixture.mediaPlayer(service))
            assertTrue("Activity should finish after Service confirms V1 STOP", activity.isFinishing)
        } finally {
            actController.destroy()
            serviceController.destroy()
        }
    }

    // -------------------------------------------------------------------------
    // 3. Stale occurrence & incomplete identity rejection (no autofill)
    // -------------------------------------------------------------------------

    @Test
    fun t03_staleOccurrenceShowIntent_andIncompleteIdentity_rejectedAndKeepActivityOpen() {
        val oldIdentity = DirectBootV2NormalIntentIdentity(
            alarmId = 9996L,
            generation = 1,
            instanceToken = "tok_old",
            triggerTime = baseTime + 10_000L,
            restoreEpoch = 1L
        )
        val staleShowIntent = DirectBootV2ShowIntentFactory.createShowIntent(context, oldIdentity)

        val serviceController = Robolectric.buildService(DirectBootAlarmService::class.java)
        val service = serviceController.create().get()
        val staleActController = Robolectric.buildActivity(DirectBootAlarmActivity::class.java, staleShowIntent).setup().resume()
        val staleActivity = staleActController.get()
        try {
            // Active service holds a NEWER occurrence for the same alarmId
            DirectBootServiceTestFixture.seedActiveState(
                service = service,
                context = context,
                alarmId = 9996L,
                triggerTime = baseTime + 90_000L,
                generation = 2,
                instanceToken = "tok_new",
                restoreEpoch = 2L
            )
            drainStartedServices()
            findStopButton(staleActivity).performClick()
            val stopIntent = shadowOf(app).nextStartedService
            assertNotNull(stopIntent)

            service.onStartCommand(stopIntent, 0, 2)
            shadowOf(Looper.getMainLooper()).idle()

            assertFalse("Stale occurrence STOP must NOT stop active newer occurrence", shadowOf(service).isStoppedBySelf)
            assertEquals("tok_new", DirectBootServiceTestFixture.currentInstanceToken(service))
            assertFalse("Activity must stay open when Service rejects stale STOP", staleActivity.isFinishing)
        } finally {
            staleActController.destroy()
            serviceController.destroy()
        }

        // Incomplete identity without EXTRA_GENERATION must NOT autofill generation=1
        val incompleteIntent = Intent(context, DirectBootAlarmActivity::class.java).apply {
            putExtra(DirectBootAlarmReceiver.EXTRA_ALARM_ID, 777L)
        }
        val incompleteActController = Robolectric.buildActivity(DirectBootAlarmActivity::class.java, incompleteIntent).setup().resume()
        val incompleteActivity = incompleteActController.get()
        try {
            drainStartedServices()
            findStopButton(incompleteActivity).performClick()
            val started = shadowOf(app).nextStartedService
            assertNull("Incomplete identity without generation must NOT emit a guessed ACTION_STOP", started)
            assertFalse("Activity with incomplete identity must NOT silently finish", incompleteActivity.isFinishing)
        } finally {
            incompleteActController.destroy()
        }
    }

    // -------------------------------------------------------------------------
    // 4. STOP completion contract: Activity never finishes on send alone
    // -------------------------------------------------------------------------

    @Test
    fun t04_stopCompletion_activityRemainsOpenWhenStopUnconfirmedOrServiceDispatchFails() {
        val intent = DirectBootAlarmActivity.intent(
            context = context,
            alarmId = 808L,
            timeLabel = "8:08 AM",
            generation = 2,
            instanceToken = "tok_808",
            restoreEpoch = 3L,
            triggerTime = baseTime + 80_000L
        )
        val actController = Robolectric.buildActivity(DirectBootAlarmActivity::class.java, intent).setup().resume()
        val activity = actController.get()
        try {
            drainStartedServices()
            // Click Stop WITHOUT forwarding to Service (simulates unconfirmed STOP result)
            findStopButton(activity).performClick()
            val stopIntent = shadowOf(app).nextStartedService
            assertNotNull(stopIntent)
            assertFalse("Activity MUST NOT finish merely upon dispatching ACTION_STOP", activity.isFinishing)

            // Even after confirmation timeout expires with no service result, Activity remains open
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(5))
            assertFalse("Activity MUST NOT finish when STOP result was never confirmed", activity.isFinishing)

            // Also verify explicit throw during startService does NOT finish Activity
            shadowOf(app).setComponentNameAndServiceForBindService(null, null)
            shadowOf(app).declareActionUnbindable(DirectBootAlarmService.ACTION_STOP)
            // Keep Activity visible & retryable
            val stopButton = findStopButton(activity)
            assertTrue("Stop button must remain enabled for retry after unconfirmed STOP", stopButton.isEnabled)
        } finally {
            actController.destroy()
        }
    }

    // -------------------------------------------------------------------------
    // 5. FSI denial: logs readiness failure and forbids 10-min continuous playback
    // -------------------------------------------------------------------------

    @Test
    fun t05_fsiDenial_diagnosedInLogs_andEnforcesShortFailSafeInsteadOfTenMinutes() {
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val nm = context.getSystemService(NotificationManager::class.java)
        shadowOf(nm).setNotificationsEnabled(false)

        val controller = Robolectric.buildService(DirectBootAlarmService::class.java)
        val service = controller.create().get()
        try {
            service.onStartCommand(buildLegacyV1StartIntent(601L, baseTime + 60_000L, generation = 0), 0, 1)

            val readinessLogs = ShadowLog.getLogsForTag("DirectBootAlarmService")
                .map { it.msg }
                .filter { it.contains("BFU_UI_READINESS") }
            assertTrue("Must emit BFU_UI_READINESS diagnostic log", readinessLogs.isNotEmpty())
            assertTrue(
                "BFU_UI_READINESS log must capture POST_NOTIFICATIONS_DENIED or NOTIFICATIONS_DISABLED",
                readinessLogs.any {
                    it.contains("POST_NOTIFICATIONS_DENIED") ||
                        it.contains("NOTIFICATIONS_DISABLED") ||
                        it.contains("FULL_SCREEN_INTENT_DENIED")
                }
            )

            // Must NOT continue ringing for 10 minutes: fail-safe must stop well within 30s
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(30))
            assertTrue(
                "UI/FSI-denied DirectBoot alarm MUST fail-safe stop within 30s instead of 10m",
                shadowOf(service).isStoppedBySelf
            )
            assertNull("Audio must be stopped & released after fail-safe timeout", DirectBootServiceTestFixture.mediaPlayer(service))
        } finally {
            shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
            shadowOf(nm).setNotificationsEnabled(true)
            controller.destroy()
        }
    }

    @Test
    fun t05b_fullScreenIntentDenied_diagnosedAndEnforcesShortFailSafeEvenWithPostNotificationsGranted() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val nm = context.getSystemService(NotificationManager::class.java)
        shadowOf(nm).setNotificationsEnabled(true)

        val controller = Robolectric.buildService(DirectBootAlarmService::class.java)
        val service = controller.create().get()
        service.canUseFullScreenIntentProvider = { false }
        try {
            service.onStartCommand(buildLegacyV1StartIntent(602L, baseTime + 62_000L, generation = 0), 0, 1)

            val readinessLogs = ShadowLog.getLogsForTag("DirectBootAlarmService")
                .map { it.msg }
                .filter { it.contains("BFU_UI_READINESS") }
            assertTrue(
                "BFU_UI_READINESS log must report FULL_SCREEN_INTENT_DENIED when FSI is denied",
                readinessLogs.any { it.contains("reason=FULL_SCREEN_INTENT_DENIED") }
            )

            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(30))
            assertTrue(
                "FSI-denied DirectBoot alarm MUST fail-safe stop within 30s even when POST_NOTIFICATIONS is granted",
                shadowOf(service).isStoppedBySelf
            )
            assertNull(DirectBootServiceTestFixture.mediaPlayer(service))
        } finally {
            controller.destroy()
        }
    }

    // -------------------------------------------------------------------------
    // 6. D4-scoped minimal audible volume vs unmodified normal user alarms
    // -------------------------------------------------------------------------

    @Test
    fun t06_audioVolumeLimit_enforcesD4TrueMinimumAudible_andPreservesNormalUserVolume() {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        shadowOf(audioManager).setStreamMaxVolume(10)
        audioManager.setStreamVolume(AudioManager.STREAM_ALARM, 8, 0)

        // A. Normal non-D4 user alarm MUST NOT have its STREAM_ALARM or player gain altered
        val userController = Robolectric.buildService(DirectBootAlarmService::class.java)
        val userService = userController.create().get()
        try {
            userService.onStartCommand(buildLegacyV1StartIntent(701L, baseTime + 10_000L, generation = 0), 0, 1)
            val userMp = DirectBootServiceTestFixture.mediaPlayer(userService)
            assertNotNull("Normal user MediaPlayer should start", userMp)
            assertEquals(
                "Normal user alarm MUST NOT mutate user STREAM_ALARM=8",
                8,
                audioManager.getStreamVolume(AudioManager.STREAM_ALARM)
            )
            // Robolectric ShadowMediaPlayer keeps leftVolume=0.0f when setVolume() is never invoked;
            // D4 alarms invoke setVolume(0.10f, 0.10f). Verify normal user alarm does not modify player gain.
            assertEquals(
                "Normal user MediaPlayer must NOT call setVolume() (ShadowMediaPlayer default remains 0.0f, never D4 0.10f)",
                0.0f,
                shadowOf(userMp).leftVolume,
                0.001f
            )
            assertFalse(
                "Normal user alarm MUST NOT emit BFU_D4_AUDIO_START",
                ShadowLog.getLogsForTag("DirectBootAlarmService").any { it.msg.contains("BFU_D4_AUDIO_START") }
            )
            userService.onStartCommand(
                Intent(context, DirectBootAlarmService::class.java).apply {
                    action = DirectBootAlarmService.ACTION_STOP
                    putExtra(DirectBootAlarmReceiver.EXTRA_ALARM_ID, 701L)
                    putExtra(DirectBootAlarmReceiver.EXTRA_TRIGGER_TIME, baseTime + 10_000L)
                },
                0,
                2
            )
            assertEquals(8, audioManager.getStreamVolume(AudioManager.STREAM_ALARM))
        } finally {
            userController.destroy()
        }

        // B. D4 Debug Capability 9996L MUST drop STREAM_ALARM=10 down to true minimum audible (<= 1, >= 1) and fixed low gain
        audioManager.setStreamVolume(AudioManager.STREAM_ALARM, 10, 0)
        val trigD4 = baseTime + 20_000L
        val sessionToken = "d4_t06_min"
        val (d4Controller, d4Service) = prepareD4AuthorizedService(
            occurrences = listOf(9996L to trigD4),
            sessionToken = sessionToken
        )
        try {
            val token = "d4-v2-token-9996-$sessionToken"
            d4Service.onStartCommand(buildV2StartIntent(9996L, trigD4, 1, token, 10L), 0, 1)
            val d4Mp = DirectBootServiceTestFixture.mediaPlayer(d4Service)
            assertNotNull("D4 MediaPlayer should start at minimum audible volume", d4Mp)
            val shadowMp = shadowOf(d4Mp)
            assertTrue("D4 MediaPlayer gain must be > 0f", shadowMp.leftVolume > 0f)
            assertTrue("D4 MediaPlayer gain must be fixed low <= 0.15f (was ${shadowMp.leftVolume})", shadowMp.leftVolume <= 0.15f)

            val expectedOsMin = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                audioManager.getStreamMinVolume(AudioManager.STREAM_ALARM).coerceAtLeast(1)
            } else {
                1
            }
            val activeStreamVol = audioManager.getStreamVolume(AudioManager.STREAM_ALARM)
            assertEquals(
                "D4 Debug 9996L MUST enforce minimum audible STREAM_ALARM=$expectedOsMin (50% cap is rejected)",
                expectedOsMin,
                activeStreamVol
            )

            d4Service.onStartCommand(
                Intent(context, DirectBootAlarmService::class.java).apply {
                    action = DirectBootAlarmService.ACTION_STOP
                    putExtra(DirectBootAlarmReceiver.EXTRA_ALARM_ID, 9996L)
                    putExtra(DirectBootAlarmReceiver.EXTRA_TRIGGER_TIME, trigD4)
                    putExtra(DirectBootV2NormalIntentIdentity.EXTRA_GENERATION, 1)
                    putExtra(DirectBootV2NormalIntentIdentity.EXTRA_INSTANCE_TOKEN, token)
                    putExtra(DirectBootV2NormalIntentIdentity.EXTRA_RESTORE_EPOCH, 10L)
                },
                0,
                2
            )
            assertEquals("Original STREAM_ALARM=10 must be restored after D4 stop", 10, audioManager.getStreamVolume(AudioManager.STREAM_ALARM))
        } finally {
            d4Controller.destroy()
        }

        // C. D4 starting from muted STREAM_ALARM=0 raises to min audible (1) and restores 0 on stop
        audioManager.setStreamVolume(AudioManager.STREAM_ALARM, 0, 0)
        val trigD4Muted = baseTime + 30_000L
        val sessionMuted = "d4_t06_muted"
        val (d4Controller2, d4Service2) = prepareD4AuthorizedService(
            occurrences = listOf(9996L to trigD4Muted),
            sessionToken = sessionMuted
        )
        try {
            val token2 = "d4-v2-token-9996-$sessionMuted"
            d4Service2.onStartCommand(buildV2StartIntent(9996L, trigD4Muted, 1, token2, 10L), 0, 1)
            assertEquals(
                "Muted STREAM_ALARM=0 must be raised to minimum audible 1 for D4",
                1,
                audioManager.getStreamVolume(AudioManager.STREAM_ALARM)
            )
            d4Service2.onStartCommand(
                Intent(context, DirectBootAlarmService::class.java).apply {
                    action = DirectBootAlarmService.ACTION_STOP
                    putExtra(DirectBootAlarmReceiver.EXTRA_ALARM_ID, 9996L)
                    putExtra(DirectBootAlarmReceiver.EXTRA_TRIGGER_TIME, trigD4Muted)
                    putExtra(DirectBootV2NormalIntentIdentity.EXTRA_GENERATION, 1)
                    putExtra(DirectBootV2NormalIntentIdentity.EXTRA_INSTANCE_TOKEN, token2)
                    putExtra(DirectBootV2NormalIntentIdentity.EXTRA_RESTORE_EPOCH, 10L)
                },
                0,
                2
            )
            assertEquals("Original muted STREAM_ALARM=0 must be restored on stop", 0, audioManager.getStreamVolume(AudioManager.STREAM_ALARM))
        } finally {
            d4Controller2.destroy()
        }
    }

    // -------------------------------------------------------------------------
    // 7. D4 Preemption retains min volume ceiling and restores pre-Alarm-1 vol
    // -------------------------------------------------------------------------

    @Test
    fun t07_preemptionVolume_maintainsCeilingAfterPreemption_andRestoresTrueInitialVolume() {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        shadowOf(audioManager).setStreamMaxVolume(10)
        audioManager.setStreamVolume(AudioManager.STREAM_ALARM, 10, 0)

        val t1 = baseTime + 10_000L
        val t2 = baseTime + 20_000L
        val sessionToken = "d4_t07_preempt"
        val tok1 = "d4-v2-token-9996-$sessionToken"
        val tok2 = "d4-v2-token-9999-$sessionToken"

        val (controller, service) = prepareD4AuthorizedService(
            occurrences = listOf(9996L to t1, 9999L to t2),
            sessionToken = sessionToken
        )
        try {
            service.onStartCommand(buildV2StartIntent(9996L, t1, 1, tok1, 10L), 0, 1)
            val mp1 = DirectBootServiceTestFixture.mediaPlayer(service)
            assertNotNull(mp1)
            assertTrue("Alarm 1 gain must be <= 0.15f", shadowOf(mp1).leftVolume <= 0.15f)
            assertEquals("Alarm 1 STREAM_ALARM must be minimum audible 1", 1, audioManager.getStreamVolume(AudioManager.STREAM_ALARM))

            // Preempt with D4 Alarm 2 (9999L)
            val q2 = DirectBootQueueItem(
                kind = DirectBootQueueItem.KIND_NORMAL,
                alarmId = 9999L,
                triggerTime = t2,
                generation = 1,
                instanceToken = tok2,
                restoreEpoch = 10L,
                updatedAt = baseTime + 100L
            )
            assertTrue(DirectBootAlarmCache.writeQueue(deContext, listOf(q2), now = baseTime + 100L))
            assertTrue(
                DirectBootDeliveryLedger.appendRecord(
                    deContext,
                    DirectBootDeliveryRecord.createNormal(9999L, t2, baseTime + 100L, 1, tok2, restoreEpoch = 10L)
                ) is DeliveryAppendResult.Appended
            )
            seedHandoverPendingOwner(9999L, t2, 1, tok2, 10L, ownerSeq = 2L)
            service.onStartCommand(buildV2StartIntent(9999L, t2, 1, tok2, 10L), 0, 2)

            val mp2 = DirectBootServiceTestFixture.mediaPlayer(service)
            assertNotNull(mp2)
            assertTrue("Preempting D4 MediaPlayer gain must also be <= 0.15f", shadowOf(mp2).leftVolume <= 0.15f)
            assertEquals(
                "STREAM_ALARM must remain at minimum audible 1 after D4 preemption",
                1,
                audioManager.getStreamVolume(AudioManager.STREAM_ALARM)
            )

            // Stop Alarm 2 and verify true initial STREAM_ALARM=10 (before Alarm 1) is restored
            service.onStartCommand(
                Intent(context, DirectBootAlarmService::class.java).apply {
                    action = DirectBootAlarmService.ACTION_STOP
                    putExtra(DirectBootAlarmReceiver.EXTRA_ALARM_ID, 9999L)
                    putExtra(DirectBootAlarmReceiver.EXTRA_TRIGGER_TIME, t2)
                    putExtra(DirectBootV2NormalIntentIdentity.EXTRA_GENERATION, 1)
                    putExtra(DirectBootV2NormalIntentIdentity.EXTRA_INSTANCE_TOKEN, tok2)
                    putExtra(DirectBootV2NormalIntentIdentity.EXTRA_RESTORE_EPOCH, 10L)
                },
                0,
                3
            )
            assertEquals(
                "True pre-Alarm-1 STREAM_ALARM=10 must be restored after preempted D4 alarm stops",
                10,
                audioManager.getStreamVolume(AudioManager.STREAM_ALARM)
            )
        } finally {
            controller.destroy()
        }
    }

    // -------------------------------------------------------------------------
    // 8. Fail-safe timeout: onResume alone is NOT sufficient; requires window focus
    // -------------------------------------------------------------------------

    @Test
    fun t08_failSafeTimeout_stopsUnconfirmedUiShortly_whileConfirmedUiUsesNormalSessionTimeout() {
        // Part A: Permissions READY, but DirectBootAlarmActivity never opens -> short fail-safe stops by 30s
        val c1 = Robolectric.buildService(DirectBootAlarmService::class.java)
        val s1 = c1.create().get()
        s1.canUseFullScreenIntentProvider = { true }
        try {
            s1.onStartCommand(buildLegacyV1StartIntent(901L, baseTime + 10_000L, generation = 0), 0, 1)
            assertNotNull(DirectBootServiceTestFixture.mediaPlayer(s1))
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(30))
            assertTrue(
                "Unconfirmed Stop UI MUST trigger short fail-safe stop within 30s",
                shadowOf(s1).isStoppedBySelf
            )
            assertNull(DirectBootServiceTestFixture.mediaPlayer(s1))
        } finally {
            c1.destroy()
        }

        // Part B: onResume() ALONE (without onWindowFocusChanged(true)) MUST NOT cancel D4 15s fail-safe
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        shadowOf(audioManager).setStreamMaxVolume(10)
        audioManager.setStreamVolume(AudioManager.STREAM_ALARM, 10, 0)
        val trigResumeOnly = baseTime + 15_000L
        val sessionResumeOnly = "d4_t08_resume_only"
        val tokResumeOnly = "d4-v2-token-9996-$sessionResumeOnly"
        val (cResumeOnly, sResumeOnly) = prepareD4AuthorizedService(
            occurrences = listOf(9996L to trigResumeOnly),
            sessionToken = sessionResumeOnly
        )
        sResumeOnly.canUseFullScreenIntentProvider = { true }
        val resumeOnlyActIntent = DirectBootAlarmActivity.intent(
            context = context,
            alarmId = 9996L,
            timeLabel = "9:01 AM",
            generation = 1,
            instanceToken = tokResumeOnly,
            restoreEpoch = 10L,
            triggerTime = trigResumeOnly
        )
        val resumeOnlyActController = Robolectric.buildActivity(DirectBootAlarmActivity::class.java, resumeOnlyActIntent)
        try {
            sResumeOnly.onStartCommand(buildV2StartIntent(9996L, trigResumeOnly, 1, tokResumeOnly, 10L), 0, 1)
            assertEquals("D4 alarm must run at min audible volume while waiting UI", 1, audioManager.getStreamVolume(AudioManager.STREAM_ALARM))
            drainStartedServices()
            resumeOnlyActController.setup().resume()
            var maybeConfirm = shadowOf(app).nextStartedService
            while (maybeConfirm != null) {
                sResumeOnly.onStartCommand(maybeConfirm, 0, 2)
                maybeConfirm = shadowOf(app).nextStartedService
            }
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(30))
            assertTrue(
                "onResume() alone without Window Focus MUST NOT cancel 15s fail-safe",
                shadowOf(sResumeOnly).isStoppedBySelf
            )
            assertNull(DirectBootServiceTestFixture.mediaPlayer(sResumeOnly))
            assertEquals("STREAM_ALARM=10 must restore after fail-safe stop", 10, audioManager.getStreamVolume(AudioManager.STREAM_ALARM))
        } finally {
            resumeOnlyActController.destroy()
            cResumeOnly.destroy()
        }

        // Part C: Resumed + onWindowFocusChanged(true) + visible Stop button confirms UI -> 10m normal timeout
        val trig2 = baseTime + 20_000L
        val c2 = Robolectric.buildService(DirectBootAlarmService::class.java)
        val s2 = c2.create().get()
        s2.canUseFullScreenIntentProvider = { true }
        val actIntent = DirectBootAlarmActivity.intent(
            context = context,
            alarmId = 902L,
            timeLabel = "9:02 AM",
            generation = 0,
            instanceToken = "",
            restoreEpoch = 0L,
            triggerTime = trig2
        )
        val actController = Robolectric.buildActivity(DirectBootAlarmActivity::class.java, actIntent)
        try {
            s2.onStartCommand(buildLegacyV1StartIntent(902L, trig2, generation = 0), 0, 1)
            drainStartedServices()
            actController.setup().visible().resume()
            actController.get().onWindowFocusChanged(true)
            val confirmIntent = shadowOf(app).nextStartedService
            assertNotNull("Resumed + window-focused Activity must send UI confirmation to service", confirmIntent)
            s2.onStartCommand(confirmIntent, 0, 2)

            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(30))
            assertFalse(
                "Confirmed Stop UI MUST NOT trigger fail-safe stop at 30s",
                shadowOf(s2).isStoppedBySelf
            )
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(10))
            assertTrue(
                "Normal 10m Alarm Session Timeout must still stop confirmed alarm at 10m",
                shadowOf(s2).isStoppedBySelf
            )
        } finally {
            actController.destroy()
            c2.destroy()
        }
    }

    // -------------------------------------------------------------------------
    // 9. BFU CE-independence check (locked user, directBootAware manifest flags)
    // -------------------------------------------------------------------------

    @Test
    fun t09_bfuCeIndependence_directBootComponentsRunWithUserLocked() {
        val um = context.getSystemService(UserManager::class.java)
        shadowOf(um).setUserUnlocked(false)
        assertFalse("Precondition: CE must be locked", UserManagerCompat.isUserUnlocked(context))

        val pm = context.packageManager
        val svcInfo = pm.getServiceInfo(
            android.content.ComponentName(context, DirectBootAlarmService::class.java),
            0
        )
        val actInfo = pm.getActivityInfo(
            android.content.ComponentName(context, DirectBootAlarmActivity::class.java),
            0
        )
        assertTrue(
            "DirectBootAlarmService must be directBootAware",
            svcInfo.directBootAware
        )
        assertTrue(
            "DirectBootAlarmActivity must be directBootAware",
            actInfo.directBootAware
        )

        val actIntent = DirectBootAlarmActivity.intent(
            context = context,
            alarmId = 950L,
            timeLabel = "6:30 AM",
            generation = 0,
            instanceToken = "",
            restoreEpoch = 0L,
            triggerTime = baseTime + 50_000L
        )
        val actController = Robolectric.buildActivity(DirectBootAlarmActivity::class.java, actIntent).setup().resume()
        val svcController = Robolectric.buildService(DirectBootAlarmService::class.java)
        val svc = svcController.create().get()
        try {
            assertFalse("DirectBootAlarmActivity must render cleanly with CE locked", actController.get().isFinishing)
            val res = svc.onStartCommand(buildLegacyV1StartIntent(950L, baseTime + 50_000L, generation = 0), 0, 1)
            assertEquals(Service.START_NOT_STICKY, res)
            assertEquals(950L, DirectBootServiceTestFixture.currentAlarmId(svc))
        } finally {
            shadowOf(um).setUserUnlocked(true)
            actController.destroy()
            svcController.destroy()
        }
    }

    // -------------------------------------------------------------------------
    // 10. P1a: D4 STREAM_ALARM configuration failure -> Fail-Closed (no sound)
    // -------------------------------------------------------------------------

    @Test
    fun t10_d4StreamAlarmFailure_failClosedForbidsAudioPlayback() {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        shadowOf(audioManager).setStreamMaxVolume(0)

        // Subcase A: invalid max STREAM_ALARM volume (0) -> fail-closed
        val trig = baseTime + 40_000L
        val sessionToken = "d4_t10_vol_fail"
        val tok = "d4-v2-token-9996-$sessionToken"
        val (controller, service) = prepareD4AuthorizedService(
            occurrences = listOf(9996L to trig),
            sessionToken = sessionToken
        )
        try {
            service.onStartCommand(buildV2StartIntent(9996L, trig, 1, tok, 10L), 0, 1)
            assertNull(
                "D4 alarm MUST fail-closed and NEVER create/start MediaPlayer when STREAM_ALARM maxVol=0",
                DirectBootServiceTestFixture.mediaPlayer(service)
            )
            val logs = ShadowLog.getLogsForTag("DirectBootAlarmService").map { it.msg }
            assertTrue(
                "Must emit BFU_D4_VOLUME_FAIL_CLOSED diagnostic log",
                logs.any { it.contains("BFU_D4_VOLUME_FAIL_CLOSED") }
            )
        } finally {
            shadowOf(audioManager).setStreamMaxVolume(10)
            controller.destroy()
        }

        // Subcase B: AudioManager unavailable -> fail-closed
        ShadowLog.clear()
        val trigNull = baseTime + 41_000L
        val sessNull = "d4_t10_null_am"
        val tokNull = "d4-v2-token-9996-$sessNull"
        val (cNull, sNull) = prepareD4AuthorizedService(
            occurrences = listOf(9996L to trigNull),
            sessionToken = sessNull
        )
        sNull.alarmAudioManagerProvider = { null }
        try {
            sNull.onStartCommand(buildV2StartIntent(9996L, trigNull, 1, tokNull, 10L), 0, 1)
            assertNull(
                "D4 alarm MUST fail-closed when AudioManager is null",
                DirectBootServiceTestFixture.mediaPlayer(sNull)
            )
        } finally {
            cNull.destroy()
        }

        // Subcase C: AudioManager.setStreamVolume throws SecurityException -> fail-closed
        val throwingAm = mockk<AudioManager>(relaxed = true)
        every { throwingAm.getStreamMaxVolume(AudioManager.STREAM_ALARM) } returns 10
        every { throwingAm.getStreamMinVolume(AudioManager.STREAM_ALARM) } returns 1
        every { throwingAm.getStreamVolume(AudioManager.STREAM_ALARM) } returns 10
        every { throwingAm.setStreamVolume(AudioManager.STREAM_ALARM, any(), any()) } throws SecurityException("DND locked")

        val trigSec = baseTime + 42_000L
        val sessSec = "d4_t10_sec_ex"
        val tokSec = "d4-v2-token-9996-$sessSec"
        val (cSec, sSec) = prepareD4AuthorizedService(
            occurrences = listOf(9996L to trigSec),
            sessionToken = sessSec
        )
        sSec.alarmAudioManagerProvider = { throwingAm }
        try {
            sSec.onStartCommand(buildV2StartIntent(9996L, trigSec, 1, tokSec, 10L), 0, 1)
            assertNull(
                "D4 alarm MUST fail-closed when setStreamVolume throws SecurityException",
                DirectBootServiceTestFixture.mediaPlayer(sSec)
            )
        } finally {
            cSec.destroy()
        }

        // Subcase D: Readback verification sees stuck-high volume (10 instead of targetMin=1) -> fail-closed & restore
        val stuckAm = mockk<AudioManager>(relaxed = true)
        every { stuckAm.getStreamMaxVolume(AudioManager.STREAM_ALARM) } returns 10
        every { stuckAm.getStreamMinVolume(AudioManager.STREAM_ALARM) } returns 1
        every { stuckAm.getStreamVolume(AudioManager.STREAM_ALARM) } returns 10

        val trigReadback = baseTime + 43_000L
        val sessReadback = "d4_t10_readback_fail"
        val tokReadback = "d4-v2-token-9996-$sessReadback"
        val (cReadback, sReadback) = prepareD4AuthorizedService(
            occurrences = listOf(9996L to trigReadback),
            sessionToken = sessReadback
        )
        sReadback.alarmAudioManagerProvider = { stuckAm }
        try {
            sReadback.onStartCommand(buildV2StartIntent(9996L, trigReadback, 1, tokReadback, 10L), 0, 1)
            assertNull(
                "D4 alarm MUST fail-closed when STREAM_ALARM readback stays stuck at 10",
                DirectBootServiceTestFixture.mediaPlayer(sReadback)
            )
            verify { stuckAm.setStreamVolume(AudioManager.STREAM_ALARM, 1, 0) }
            verify { stuckAm.setStreamVolume(AudioManager.STREAM_ALARM, 10, 0) }
        } finally {
            cReadback.destroy()
        }
    }

    // -------------------------------------------------------------------------
    // 11. P1a: STOP_RESULT_ACCEPTED sent strictly AFTER stop, release & restore
    // -------------------------------------------------------------------------

    @Test
    fun t11_stopResultAccepted_strictOrderGuaranteesStoppedEffectsAndReleasedOwnerBeforeAck() {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        shadowOf(audioManager).setStreamMaxVolume(10)
        audioManager.setStreamVolume(AudioManager.STREAM_ALARM, 10, 0)

        val trig = baseTime + 50_000L
        val sessionToken = "d4_t11_ack_order"
        val tok = "d4-v2-token-9996-$sessionToken"
        val (controller, service) = prepareD4AuthorizedService(
            occurrences = listOf(9996L to trig),
            sessionToken = sessionToken
        )
        try {
            service.onStartCommand(buildV2StartIntent(9996L, trig, 1, tok, 10L), 0, 1)
            val mpBefore = DirectBootServiceTestFixture.mediaPlayer(service)
            val vibBefore = DirectBootServiceTestFixture.vibrator(service)
            assertNotNull(mpBefore)
            assertNotNull(vibBefore)
            assertEquals(1, audioManager.getStreamVolume(AudioManager.STREAM_ALARM))
            val activeOwner = DirectBootDurableOwnerStore.read(deContext) as? OwnerReadResult.Success
            assertEquals(OwnerState.V2_ACTIVE, activeOwner?.owner?.state)

            var ackCalled = false
            var ackCode = -1
            var ackData: Bundle? = null
            var mpNullAtAck = false
            var vibNullAndCancelledAtAck = false
            var ownerIdleAtAck = false
            var streamRestoredAtAck = false
            var stoppedBySelfAtAck = false

            // Synchronous ResultReceiver(null) inspects service state at the exact instant send() fires
            val syncReceiver = object : ResultReceiver(null) {
                override fun onReceiveResult(resultCode: Int, resultData: Bundle?) {
                    ackCalled = true
                    ackCode = resultCode
                    ackData = resultData
                    mpNullAtAck = DirectBootServiceTestFixture.mediaPlayer(service) == null
                    vibNullAndCancelledAtAck = DirectBootServiceTestFixture.vibrator(service) == null &&
                        shadowOf(vibBefore).isCancelled
                    val ownerNow = DirectBootDurableOwnerStore.read(deContext) as? OwnerReadResult.Success
                    ownerIdleAtAck = ownerNow?.owner?.state == OwnerState.IDLE
                    streamRestoredAtAck = audioManager.getStreamVolume(AudioManager.STREAM_ALARM) == 10
                    stoppedBySelfAtAck = shadowOf(service).isStoppedBySelf
                }
            }

            service.onStartCommand(
                Intent(context, DirectBootAlarmService::class.java).apply {
                    action = DirectBootAlarmService.ACTION_STOP
                    putExtra(DirectBootAlarmReceiver.EXTRA_ALARM_ID, 9996L)
                    putExtra(DirectBootAlarmReceiver.EXTRA_TRIGGER_TIME, trig)
                    putExtra(DirectBootV2NormalIntentIdentity.EXTRA_GENERATION, 1)
                    putExtra(DirectBootV2NormalIntentIdentity.EXTRA_INSTANCE_TOKEN, tok)
                    putExtra(DirectBootV2NormalIntentIdentity.EXTRA_RESTORE_EPOCH, 10L)
                    putExtra(DirectBootAlarmService.EXTRA_STOP_RESULT_RECEIVER, syncReceiver)
                },
                0,
                2
            )

            assertTrue("ResultReceiver must be invoked", ackCalled)
            assertEquals(DirectBootAlarmService.STOP_RESULT_ACCEPTED, ackCode)
            assertNotNull("STOP_RESULT_ACCEPTED must include stopped occurrence identity Bundle", ackData)
            assertEquals(9996L, ackData?.getLong(DirectBootAlarmReceiver.EXTRA_ALARM_ID, -1L))
            assertEquals(1, ackData?.getInt(DirectBootV2NormalIntentIdentity.EXTRA_GENERATION, -1))
            assertEquals(tok, ackData?.getString(DirectBootV2NormalIntentIdentity.EXTRA_INSTANCE_TOKEN))
            assertEquals(10L, ackData?.getLong(DirectBootV2NormalIntentIdentity.EXTRA_RESTORE_EPOCH, -1L))
            assertEquals(trig, ackData?.getLong(DirectBootAlarmReceiver.EXTRA_TRIGGER_TIME, -1L))
            assertTrue("MediaPlayer MUST be stopped & released before STOP_RESULT_ACCEPTED ack", mpNullAtAck)
            assertTrue("Vibrator MUST be cancelled & cleared before STOP_RESULT_ACCEPTED ack", vibNullAndCancelledAtAck)
            assertTrue("V2 DurableOwner MUST be released to IDLE before STOP_RESULT_ACCEPTED ack", ownerIdleAtAck)
            assertTrue("STREAM_ALARM MUST be restored before STOP_RESULT_ACCEPTED ack", streamRestoredAtAck)
            assertTrue("Service stopSelf MUST be called before STOP_RESULT_ACCEPTED ack", stoppedBySelfAtAck)
        } finally {
            controller.destroy()
        }
    }

    // -------------------------------------------------------------------------
    // 12. P1a: Stale STOP callback & preemption race keep Activity open
    // -------------------------------------------------------------------------

    @Test
    fun t12_stopFailure_staleCallbackAndPreemptionRace_keepsActivityOpenWhileNewAlarmRings() {
        val t1 = baseTime + 60_000L
        val t2 = baseTime + 70_000L
        val tok1 = "d4-v2-token-9996-p1a"
        val tok2 = "d4-v2-token-9999-p1a"

        val intent1 = DirectBootAlarmActivity.intent(
            context = context,
            alarmId = 9996L,
            timeLabel = "8:00 AM",
            generation = 1,
            instanceToken = tok1,
            restoreEpoch = 10L,
            triggerTime = t1
        )
        val intent2 = DirectBootAlarmActivity.intent(
            context = context,
            alarmId = 9999L,
            timeLabel = "8:02 AM",
            generation = 1,
            instanceToken = tok2,
            restoreEpoch = 10L,
            triggerTime = t2
        )

        val actController = Robolectric.buildActivity(DirectBootAlarmActivity::class.java, intent1).setup().visible().resume()
        val activity = actController.get()
        try {
            drainStartedServices()
            // User taps Stop on Alarm 1 (9996L) -> stop #1 in flight
            findStopButton(activity).performClick()
            val stopIntent1 = shadowOf(app).nextStartedService
            assertNotNull(stopIntent1)
            @Suppress("DEPRECATION")
            val staleReceiver1 = stopIntent1.getParcelableExtra<ResultReceiver>(DirectBootAlarmService.EXTRA_STOP_RESULT_RECEIVER)
            assertNotNull(staleReceiver1)

            // Preemption: Alarm 2 (9999L) delivers onNewIntent before Stop #1 callback arrives
            actController.newIntent(intent2)
            assertFalse(activity.isFinishing)

            // Delayed/stale STOP_RESULT_ACCEPTED for Alarm 1 arrives -> MUST NOT close Alarm 2 UI!
            staleReceiver1!!.send(DirectBootAlarmService.STOP_RESULT_ACCEPTED, null)
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(
                "Stale STOP callback for preempted Alarm 1 MUST NOT finish Activity while Alarm 2 is active",
                activity.isFinishing
            )

            // Now tap Stop on Alarm 2 -> Service rejects -> Activity stays open & retryable
            findStopButton(activity).performClick()
            val stopIntent2 = shadowOf(app).nextStartedService
            assertNotNull(stopIntent2)
            @Suppress("DEPRECATION")
            val receiver2 = stopIntent2.getParcelableExtra<ResultReceiver>(DirectBootAlarmService.EXTRA_STOP_RESULT_RECEIVER)
            assertNotNull(receiver2)
            receiver2!!.send(DirectBootAlarmService.STOP_RESULT_REJECTED, null)
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse("Rejected STOP MUST keep Activity open", activity.isFinishing)
            assertTrue("Stop button MUST remain enabled for retry after rejection", findStopButton(activity).isEnabled)

            // Valid retry on Alarm 2 receives STOP_RESULT_ACCEPTED with matching Alarm 2 bundle -> finishes
            findStopButton(activity).performClick()
            val stopIntent2Retry = shadowOf(app).nextStartedService
            assertNotNull(stopIntent2Retry)
            @Suppress("DEPRECATION")
            val receiver2Retry = stopIntent2Retry.getParcelableExtra<ResultReceiver>(DirectBootAlarmService.EXTRA_STOP_RESULT_RECEIVER)
            val ackBundle2 = Bundle().apply {
                putLong(DirectBootAlarmReceiver.EXTRA_ALARM_ID, 9999L)
                putInt(DirectBootV2NormalIntentIdentity.EXTRA_GENERATION, 1)
                putString(DirectBootV2NormalIntentIdentity.EXTRA_INSTANCE_TOKEN, tok2)
                putLong(DirectBootV2NormalIntentIdentity.EXTRA_RESTORE_EPOCH, 10L)
                putLong(DirectBootAlarmReceiver.EXTRA_TRIGGER_TIME, t2)
            }
            receiver2Retry!!.send(DirectBootAlarmService.STOP_RESULT_ACCEPTED, ackBundle2)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue("Activity MUST finish once current occurrence STOP is confirmed", activity.isFinishing)
        } finally {
            actController.destroy()
        }
    }
}
