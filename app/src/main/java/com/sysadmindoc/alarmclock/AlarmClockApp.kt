package com.sysadmindoc.alarmclock

import android.app.Activity
import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.os.UserManager
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import com.sysadmindoc.alarmclock.data.backup.RestoreJournalCoordinator
import com.sysadmindoc.alarmclock.data.local.DatabaseCompatibilityGate
import com.sysadmindoc.alarmclock.data.local.DatabaseCompatibilityStatus
import com.sysadmindoc.alarmclock.data.preferences.PreferencesManager
import com.sysadmindoc.alarmclock.receiver.MissedAlarmUnlockReceiver
import com.sysadmindoc.alarmclock.service.AlarmService
import com.sysadmindoc.alarmclock.service.AlarmVolumeRestore
import com.sysadmindoc.alarmclock.service.NextAlarmNotifier
import com.sysadmindoc.alarmclock.service.YouTubeDownloadInitializer
import com.sysadmindoc.alarmclock.util.ReliabilityDoctor
import com.sysadmindoc.alarmclock.wear.WearNextAlarmBridge
import com.sysadmindoc.alarmclock.worker.AlarmHealthWorker
import com.sysadmindoc.alarmclock.worker.CalendarAutoAlarmWorker
import com.sysadmindoc.alarmclock.worker.HolidaySyncWorker
import com.sysadmindoc.alarmclock.worker.WakeConfirmOccurrenceStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.android.HiltAndroidApp
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.util.concurrent.TimeUnit
import javax.inject.Inject

@HiltAndroidApp
class AlarmClockApp : Application(), Configuration.Provider {

    @Inject lateinit var workerFactory: HiltWorkerFactory

    /**
     * Flavor-bound: real on play (unpacks yt-dlp binaries), no-op on f-droid.
     * Run off the main thread so process startup isn't blocked.
     */
    @Inject lateinit var youTubeDownloadInitializer: YouTubeDownloadInitializer
    @Inject lateinit var preferencesManager: PreferencesManager
    @Inject lateinit var wearNextAlarmBridge: WearNextAlarmBridge

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var unlockedStartupComplete = false
    private var unlockReceiver: BroadcastReceiver? = null
    private var missedReplayReceiver: BroadcastReceiver? = null
    private var startedNextAlarmNotifier: NextAlarmNotifier? = null

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(workerFactory)
            .build()

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface AppEntryPoint {
        fun nextAlarmNotifier(): NextAlarmNotifier
        fun alarmRepository(): com.sysadmindoc.alarmclock.data.repository.AlarmRepository
        fun alarmDatabase(): com.sysadmindoc.alarmclock.data.local.AlarmDatabase
        fun alarmScheduler(): com.sysadmindoc.alarmclock.domain.AlarmScheduler
        fun nextAlarmCalculator(): com.sysadmindoc.alarmclock.domain.NextAlarmCalculator
        fun alarmEventRepository(): com.sysadmindoc.alarmclock.data.repository.AlarmEventRepository
        fun alarmIncidentRepository(): com.sysadmindoc.alarmclock.data.repository.AlarmIncidentRepository
        fun webhookService(): com.sysadmindoc.alarmclock.service.WebhookService
        fun preferencesManager(): PreferencesManager
        fun restoreJournalCoordinator(): RestoreJournalCoordinator
    }

    override fun onCreate() {
        super.onCreate()
        com.sysadmindoc.alarmclock.domain.OwnerRouteAdmission.onProcessStart(this)
        AlarmVolumeRestore.putBack(this)
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) = AlarmVolumeRestore.putBack(activity)
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })

        if (!isUserUnlocked()) {
            registerPostUnlockInitializer()
            return
        }

        initializeUnlockedApp(WakeConfirmOccurrenceStore.RecoveryTrigger.PROCESS_DEATH)
    }

    var databaseIncompatible = false
        private set

    @androidx.annotation.VisibleForTesting
    internal var testCanonicalBridgeAuthorityOverride: com.sysadmindoc.alarmclock.domain.session.SessionRuntimeBridgeAuthority? = null

    private fun initializeUnlockedApp(
        recoveryTrigger: WakeConfirmOccurrenceStore.RecoveryTrigger =
            WakeConfirmOccurrenceStore.RecoveryTrigger.PROCESS_DEATH
    ) {
        if (unlockedStartupComplete) return

        val compatibilityStatus = DatabaseCompatibilityGate.preflight(this)
        if (compatibilityStatus == DatabaseCompatibilityStatus.INCOMPATIBLE_NEWER_SCHEMA) {
            databaseIncompatible = true
            unlockedStartupComplete = true
            return
        }

        unlockedStartupComplete = true

        val entryPoint = EntryPointAccessors.fromApplication(this, AppEntryPoint::class.java)
        val restoreOutcome = try {
            runBlocking(Dispatchers.IO) {
                entryPoint.restoreJournalCoordinator().checkAndRecover()
            }
        } catch (e: Exception) {
            Log.e("AlarmClockApp", "Critical restore journal recovery failure. Aborting startup for safety.", e)
            throw RuntimeException("Critical restore journal recovery failure", e)
        }
        ReliabilityDoctor.recordCurrentBuildFingerprint(this)
        unlockReceiver?.let { receiver ->
            runCatching { unregisterReceiver(receiver) }
            unlockReceiver = null
        }

        // Install crash logger for debugging
        com.sysadmindoc.alarmclock.util.CrashLogger.install(this)
        AlarmService.createNotificationChannels(this)
        registerMissedAlarmReplayReceiver()

        // F13: Schedule weekly holiday sync
        val holidaySync = PeriodicWorkRequestBuilder<HolidaySyncWorker>(7, TimeUnit.DAYS).build()
        WorkManager.getInstance(this).enqueueUniquePeriodicWork(
            "holiday_sync",
            ExistingPeriodicWorkPolicy.KEEP,
            holidaySync
        )

        // Proactive alarm-health check: detect when battery optimization or
        // permissions are re-enabled after Android updates and warn the user
        // before their next alarm silently fails.
        val healthCheck = PeriodicWorkRequestBuilder<AlarmHealthWorker>(6, TimeUnit.HOURS).build()
        WorkManager.getInstance(this).enqueueUniquePeriodicWork(
            "alarm_health_check",
            ExistingPeriodicWorkPolicy.KEEP,
            healthCheck
        )

        val deContext = createDeviceProtectedStorageContext()
        if (com.sysadmindoc.alarmclock.directboot.DirectBootUnlockReceiver.hasPendingTakeoverRecords(deContext, this)) {
            AlarmHealthWorker.enqueueImmediate(this)
        }

        // v1.10.6: Keep the first-meeting auto-alarm responsive without
        // running periodic calendar reads when the feature is disabled.
        appScope.launch {
            val settings = preferencesManager.getCurrentSettings()
            if (settings.calendarAutoAlarmEnabled) {
                CalendarAutoAlarmWorker.schedulePeriodic(this@AlarmClockApp)
            } else {
                CalendarAutoAlarmWorker.cancelPeriodic(this@AlarmClockApp)
            }
            CalendarAutoAlarmWorker.enqueueRefresh(this@AlarmClockApp, "app_start")
        }

        val sessionEntryPoint = EntryPointAccessors.fromApplication(
            this,
            com.sysadmindoc.alarmclock.di.CanonicalSessionEntryPoint::class.java
        )
        val bridgeAuthority = testCanonicalBridgeAuthorityOverride ?: sessionEntryPoint.sessionRuntimeBridgeAuthority()
        if (!bridgeAuthority.isBridgeActive() &&
            (WakeConfirmOccurrenceStore.getPendingRetryableEnqueues(this).isNotEmpty() ||
                WakeConfirmOccurrenceStore.hasPendingLegacyRefireRecovery(this))
        ) {
            appScope.launch {
                try {
                    WakeConfirmOccurrenceStore.recoverPendingEnqueues(
                        context = this@AlarmClockApp,
                        alarmRepository = entryPoint.alarmRepository(),
                        trigger = recoveryTrigger,
                        alarmIncidentRepository = entryPoint.alarmIncidentRepository()
                    )
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w("AlarmClockApp", "Pending WakeConfirm recovery failed during $recoveryTrigger", e)
                }
            }
        }

        dispatchCanonicalStartupRecovery(
            recoveryTrigger = recoveryTrigger,
            restoreOutcome = restoreOutcome,
            bridgeAuthority = bridgeAuthority
        )

        // Start persistent next-alarm notification observer
        entryPoint.nextAlarmNotifier().also { notifier ->
            startedNextAlarmNotifier = notifier
            notifier.startObserving()
        }
        wearNextAlarmBridge.start()

        // v1.7.0: Unpack yt-dlp binaries off the main thread so the YouTube
        // download path is ready by the time the user opens the ringtone
        // picker. No-op on the f-droid flavor.
        appScope.launch {
            try {
                youTubeDownloadInitializer.initialize()
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                // Init failure must NOT crash the app — the downloader checks
                // isAvailable() before letting the UI start a download.
            }
        }

        // Seed default alarm on first launch
        val prefs = getSharedPreferences("app_prefs", 0)
        if (!prefs.getBoolean("default_alarm_seeded", false)) {
            appScope.launch {
                try {
                    seedDefaultAlarm(entryPoint)
                    prefs.edit().putBoolean("default_alarm_seeded", true).apply()
                } catch (_: Exception) { /* Will retry next launch */ }
            }
        }
    }

    @androidx.annotation.VisibleForTesting
    internal fun dispatchCanonicalStartupRecovery(
        recoveryTrigger: WakeConfirmOccurrenceStore.RecoveryTrigger,
        restoreOutcome: com.sysadmindoc.alarmclock.data.backup.RecoveryOutcome,
        bridgeAuthority: com.sysadmindoc.alarmclock.domain.session.SessionRuntimeBridgeAuthority
    ) {
        if (!bridgeAuthority.isBridgeActive()) return
        if (restoreOutcome != com.sysadmindoc.alarmclock.data.backup.RecoveryOutcome.NONE) return
        val sourceAction = if (recoveryTrigger == WakeConfirmOccurrenceStore.RecoveryTrigger.UNLOCK) {
            Intent.ACTION_USER_UNLOCKED
        } else {
            com.sysadmindoc.alarmclock.worker.BootRescheduleWorker.ACTION_PROCESS_START
        }
        com.sysadmindoc.alarmclock.worker.BootRescheduleWorker.enqueue(
            context = this,
            sourceAction = sourceAction,
            forceRecalculate = false,
            bridgeAuthority = bridgeAuthority
        )
    }

    /** Robolectric calls this between test sandboxes. Android devices do not,
     * but keeping process-lifetime observers cancellable prevents database
     * collectors from escaping their owning application in host tests. */
    override fun onTerminate() {
        startedNextAlarmNotifier?.stopObserving()
        startedNextAlarmNotifier = null
        missedReplayReceiver?.let { runCatching { unregisterReceiver(it) } }
        missedReplayReceiver = null
        if (::wearNextAlarmBridge.isInitialized) {
            wearNextAlarmBridge.stop()
        }
        runBlocking {
            appScope.coroutineContext[Job]?.cancelAndJoin()
        }
        super.onTerminate()
    }

    private fun isUserUnlocked(): Boolean {
        val userManager = getSystemService(UserManager::class.java)
        return userManager?.isUserUnlocked != false
    }

    /**
     * The repeat-missed-alarm safety net must be context-registered:
     * USER_PRESENT and ACTION_POWER_DISCONNECTED are not on the
     * implicit-broadcast exception list, so a manifest-declared receiver
     * never receives them on API 26+ and the replay feature silently
     * dead-ends. Registered for the process lifetime once user storage is
     * unlocked — the missed-alarm record is written by AlarmService, so the
     * process is alive whenever a replay could become due.
     */
    private fun registerMissedAlarmReplayReceiver() {
        if (missedReplayReceiver != null) return
        val receiver = MissedAlarmUnlockReceiver()
        missedReplayReceiver = receiver
        // RECEIVER_EXPORTED is deliberate: both actions are protected system
        // broadcasts (no app can spoof them), and the pre-API-33 emulation of
        // NOT_EXPORTED gates delivery behind a dynamic signature permission
        // that breaks host-test broadcast delivery for the whole process.
        ContextCompat.registerReceiver(
            this,
            receiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_USER_PRESENT)
                addAction(Intent.ACTION_POWER_DISCONNECTED)
            },
            ContextCompat.RECEIVER_EXPORTED
        )
    }

    private fun registerPostUnlockInitializer() {
        if (unlockReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == Intent.ACTION_USER_UNLOCKED) {
                    initializeUnlockedApp(WakeConfirmOccurrenceStore.RecoveryTrigger.UNLOCK)
                }
            }
        }
        unlockReceiver = receiver
        ContextCompat.registerReceiver(
            this,
            receiver,
            IntentFilter(Intent.ACTION_USER_UNLOCKED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    private suspend fun seedDefaultAlarm(ep: AppEntryPoint) {
        val repo = ep.alarmRepository()
        val scheduler = ep.alarmScheduler()
        val calculator = ep.nextAlarmCalculator()

        val weekdays = setOf(
            java.time.DayOfWeek.MONDAY,
            java.time.DayOfWeek.TUESDAY,
            java.time.DayOfWeek.WEDNESDAY,
            java.time.DayOfWeek.THURSDAY,
            java.time.DayOfWeek.FRIDAY
        )

        val alarm = com.sysadmindoc.alarmclock.data.model.Alarm(
            hour = 6,
            minute = 0,
            label = getString(R.string.default_alarm_label),
            isEnabled = true,
            repeatDays = weekdays,
            vibrationEnabled = true,
            snoozeDurationMinutes = 10,
            challengeType = "NONE"
        )

        val id = repo.save(alarm)
        val triggerTime = calculator.calculate(alarm)
        repo.updateNextTrigger(id, triggerTime)
        val outcome = scheduler.schedule(alarm.copy(id = id, nextTriggerTime = triggerTime))
        if (outcome is com.sysadmindoc.alarmclock.domain.ScheduleOutcome.RegistrationFailed) {
            android.util.Log.w("AlarmClockApp", "Default seed alarm $id saved in DB, but OS registration failed; pending background recovery")
        }
    }
}
