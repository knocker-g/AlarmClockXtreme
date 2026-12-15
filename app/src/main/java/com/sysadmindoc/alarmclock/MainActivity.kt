package com.sysadmindoc.alarmclock

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.sysadmindoc.alarmclock.data.local.DatabaseCompatibilityGate
import com.sysadmindoc.alarmclock.data.local.DatabaseCompatibilityStatus
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.data.preferences.AppSettings
import com.sysadmindoc.alarmclock.data.preferences.PreferencesManager
import com.sysadmindoc.alarmclock.data.repository.AlarmRepository
import com.sysadmindoc.alarmclock.data.share.AlarmShareCodec
import com.sysadmindoc.alarmclock.domain.AlarmScheduler
import com.sysadmindoc.alarmclock.service.AlarmGeneration
import com.sysadmindoc.alarmclock.service.AlarmService
import com.sysadmindoc.alarmclock.service.AlarmService.Companion.ActiveAlarmSnapshot
import com.sysadmindoc.alarmclock.service.AlarmServiceCallbackPolicy
import com.sysadmindoc.alarmclock.ui.alarmfiring.AlarmFiringActivity
import com.sysadmindoc.alarmclock.ui.alarmlist.AlarmListViewModel
import com.sysadmindoc.alarmclock.ui.components.WhatsNewDialog
import com.sysadmindoc.alarmclock.ui.navigation.AppNavigation
import com.sysadmindoc.alarmclock.ui.theme.AlarmClockXtremeTheme
import com.sysadmindoc.alarmclock.util.WhatsNewTracker
import dagger.Lazy
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import javax.inject.Inject

@AndroidEntryPoint
class MainActivity : ComponentActivity() {

    @Inject
    lateinit var preferencesManagerLazy: Lazy<PreferencesManager>
    private val preferencesManager get() = preferencesManagerLazy.get()

    @Inject
    lateinit var repositoryLazy: Lazy<AlarmRepository>
    private val repository get() = repositoryLazy.get()

    private val alarmListViewModel: AlarmListViewModel by viewModels()

    @androidx.annotation.VisibleForTesting
    internal var testCanonicalBridgeProvider: (() -> com.sysadmindoc.alarmclock.domain.session.AlarmSessionRuntimeBridge?)? = null

    @androidx.annotation.VisibleForTesting
    internal var testCanonicalBridgeResolutionOverride: (() -> com.sysadmindoc.alarmclock.domain.session.CanonicalBridgeResolution)? = null

    @androidx.annotation.VisibleForTesting
    internal var testClockAndBootProvider: (() -> Triple<Long, Long, Long>)? = null

    private fun resolveCanonicalClockAndBoot(): Triple<Long, Long, Long> {
        testClockAndBootProvider?.let { return it() }
        val nowWall = System.currentTimeMillis()
        val elapsed = android.os.SystemClock.elapsedRealtime()
        val bootCount = try {
            android.provider.Settings.Global.getLong(
                contentResolver,
                android.provider.Settings.Global.BOOT_COUNT,
                0L
            )
        } catch (_: Throwable) {
            0L
        }
        return Triple(nowWall, elapsed, bootCount)
    }

    private var lastHandledShareTokenKey: String? = null
    private var pendingSharedAlarmToken: String? = null
    private var pendingSharedAlarmDraft by mutableStateOf<Alarm?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        val isIncompatible = (application as? AlarmClockApp)?.databaseIncompatible == true ||
            DatabaseCompatibilityGate.preflight(this) ==
            DatabaseCompatibilityStatus.INCOMPATIBLE_NEWER_SCHEMA

        if (isIncompatible) {
            super.onCreate(savedInstanceState)
            enableEdgeToEdge()
            setContent {
                AlarmClockXtremeTheme {
                    DatabaseIncompatibilityScreen()
                }
            }
            return
        }

        installSplashScreen().setKeepOnScreenCondition {
            alarmListViewModel.uiState.value.isInitialLoading
        }
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        lastHandledShareTokenKey = savedInstanceState?.getString(KEY_LAST_HANDLED_SHARE_TOKEN_KEY)
        pendingSharedAlarmToken = savedInstanceState?.getString(KEY_PENDING_SHARE_TOKEN)
        pendingSharedAlarmToken?.let { restorePendingSharedAlarm(it) } ?: handleSharedAlarmIntent(intent)
        // v1.5.0: Decide once at launch whether to surface the What's-new
        // dialog; avoid re-checking during recomposition.
        val showWhatsNew = WhatsNewTracker.shouldShow(this, BuildConfig.VERSION_CODE)

        setContent {
            val settings = preferencesManager.settings.collectAsStateWithLifecycle(
                initialValue = AppSettings()
            )
            AlarmClockXtremeTheme(
                accentColorHex = settings.value.accentColor,
                dynamicColor = settings.value.dynamicColorEnabled,
                expressiveMode = settings.value.expressiveModeEnabled,
                reduceMotionAndFlashing = settings.value.reduceMotionAndFlashing
            ) {
                AppNavigation(
                    sharedAlarmDraft = pendingSharedAlarmDraft,
                    onSharedAlarmConsumed = {
                        pendingSharedAlarmDraft = null
                        pendingSharedAlarmToken = null
                    }
                )

                var dialogVisible by remember { mutableStateOf(showWhatsNew) }
                if (dialogVisible) {
                    WhatsNewDialog(
                        version = BuildConfig.VERSION_NAME,
                        highlights = WHATS_NEW_HIGHLIGHTS,
                        onOpenRoadmap = {
                            dialogVisible = false
                            WhatsNewTracker.markShown(this@MainActivity, BuildConfig.VERSION_CODE)
                            openRoadmap()
                        },
                        onDismiss = {
                            dialogVisible = false
                            WhatsNewTracker.markShown(this@MainActivity, BuildConfig.VERSION_CODE)
                        }
                    )
                }
            }
        }
    }

    private fun openRoadmap() {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(ROADMAP_URL))
        runCatching { startActivity(intent) }
            .onFailure {
                Toast.makeText(
                    this,
                    getString(R.string.roadmap_link_failed),
                    Toast.LENGTH_SHORT
                ).show()
            }
    }

    override fun onResume() {
        val isIncompatible = (application as? AlarmClockApp)?.databaseIncompatible == true ||
            DatabaseCompatibilityGate.preflight(this) ==
            DatabaseCompatibilityStatus.INCOMPATIBLE_NEWER_SCHEMA
        if (isIncompatible) {
            super.onResume()
            return
        }

        super.onResume()

        when (
            val bridgeResolution = com.sysadmindoc.alarmclock.domain.session.resolveCanonicalBridge(
                context = this,
                testBridgeProvider = testCanonicalBridgeProvider,
                testResolutionOverride = testCanonicalBridgeResolutionOverride
            )
        ) {
            is com.sysadmindoc.alarmclock.domain.session.CanonicalBridgeResolution.DependencyFailure -> {
                android.util.Log.w("MainActivity", "Canonical bridge dependency failure in onResume: ${bridgeResolution.reason}")
                return
            }

            is com.sysadmindoc.alarmclock.domain.session.CanonicalBridgeResolution.Active -> {
                val activeBridge = bridgeResolution.bridge
                lifecycleScope.launch {
                    val (nowWallMs, elapsedMs, bootCount) = resolveCanonicalClockAndBoot()
                    val election = activeBridge.projectForegroundOwnerReadOnly(
                        nowWallClockMs = nowWallMs,
                        elapsedRealtimeMs = elapsedMs,
                        bootCount = bootCount
                    )
                    if (election !is com.sysadmindoc.alarmclock.domain.session.LifoForegroundElectionResult.ForegroundOwner) {
                        return@launch
                    }
                    val fgSession = election.session
                    if (election.isRingingEligible) {
                        val gen = AlarmGeneration(
                            fgSession.alarmId,
                            fgSession.canonicalBaseTriggerMs,
                            fgSession.fireId
                        )
                        val alarm = repository.getById(fgSession.alarmId)
                        if (
                            alarm != null &&
                            alarm.isEnabled &&
                            !AlarmService.isUiSuppressedForGeneration(gen) &&
                            !AlarmServiceCallbackPolicy.defaultTracker.isFinalized(gen)
                        ) {
                            val restored = ActiveAlarmSnapshot(
                                alarmId = fgSession.alarmId,
                                scheduledAt = fgSession.canonicalBaseTriggerMs,
                                fireId = fgSession.fireId,
                                firedAt = fgSession.createdAtEpochMs,
                                state = "FIRING"
                            )
                            AlarmService.activeAlarm.compareAndSet(null, restored)
                            launchFiringActivity(
                                snapshot = restored,
                                canonicalEnvelope = com.sysadmindoc.alarmclock.service.AlarmFireDismissContract.CanonicalEnvelope.fromSession(
                                    fgSession
                                )
                            )
                        }
                        return@launch
                    }

                    if (fgSession.sessionState == com.sysadmindoc.alarmclock.domain.session.AlarmSessionState.WAKE_CHECK_ACTIVE.name) {
                        val gen = AlarmGeneration(
                            fgSession.alarmId,
                            fgSession.canonicalBaseTriggerMs,
                            fgSession.fireId
                        )
                        val alarm = repository.getById(fgSession.alarmId)
                        if (
                            alarm != null &&
                            alarm.isEnabled &&
                            !AlarmService.isUiSuppressedAsTerminal(gen) &&
                            !AlarmServiceCallbackPolicy.defaultTracker.isFinalized(gen)
                        ) {
                            val currentEnv = AlarmService.activeCanonicalEnvelope.value
                            if (currentEnv == null ||
                                currentEnv.sessionId != fgSession.sessionId ||
                                !currentEnv.hasOperationalLease
                            ) {
                                val elected = activeBridge.electForegroundOwner(
                                    nowWallClockMs = nowWallMs,
                                    elapsedRealtimeMs = elapsedMs,
                                    bootCount = bootCount
                                )
                                if (elected is com.sysadmindoc.alarmclock.domain.session.LifoForegroundElectionResult.ForegroundOwner &&
                                    elected.session.sessionId == fgSession.sessionId &&
                                    elected.session.sessionState == com.sysadmindoc.alarmclock.domain.session.AlarmSessionState.WAKE_CHECK_ACTIVE.name
                                ) {
                                    AlarmService.publishExternalCanonicalEnvelope(elected.session, elected.ownerLease)
                                }
                            }
                            val restoredWakeCheck = ActiveAlarmSnapshot(
                                alarmId = fgSession.alarmId,
                                scheduledAt = fgSession.canonicalBaseTriggerMs,
                                fireId = fgSession.fireId,
                                firedAt = fgSession.createdAtEpochMs,
                                state = com.sysadmindoc.alarmclock.domain.session.AlarmSessionState.WAKE_CHECK_ACTIVE.name,
                                refireAt = fgSession.wakeCheckDeadlineEpochMs
                            )
                            launchFiringActivity(
                                snapshot = restoredWakeCheck,
                                canonicalEnvelope = com.sysadmindoc.alarmclock.service.AlarmFireDismissContract.CanonicalEnvelope.fromSession(
                                    fgSession
                                )
                            )
                        }
                        return@launch
                    }

                    if (fgSession.sessionState == com.sysadmindoc.alarmclock.domain.session.AlarmSessionState.SNOOZED.name) {
                        val restoredSnoozed = ActiveAlarmSnapshot(
                            alarmId = fgSession.alarmId,
                            scheduledAt = fgSession.canonicalBaseTriggerMs,
                            fireId = fgSession.fireId,
                            firedAt = fgSession.createdAtEpochMs,
                            state = "SNOOZED",
                            refireAt = fgSession.refireEpochMs
                        )
                        AlarmService.activeAlarm.set(restoredSnoozed)
                    }
                }
                return
            }

            is com.sysadmindoc.alarmclock.domain.session.CanonicalBridgeResolution.Inactive -> Unit
        }

        // 1. Prioritize memory state (fastest)
        val memorySnapshot = AlarmService.activeAlarm.get()
        if (memorySnapshot != null) {
            val memoryGen = AlarmGeneration(
                memorySnapshot.alarmId,
                memorySnapshot.scheduledAt,
                memorySnapshot.fireId
            )
            if (
                memorySnapshot.state == "FIRING" &&
                !AlarmService.isUiSuppressedForGeneration(memoryGen) &&
                !AlarmServiceCallbackPolicy.defaultTracker.isFinalized(memoryGen)
            ) {
                launchFiringActivity(memorySnapshot)
            }
            return
        }

        // 2. Recovery path (async)
        val settings = preferencesManager.getCachedSettings()
        val savedId = settings.activeAlarmId
        if (savedId != null && savedId > 0L) {
            val expectedGen = AlarmGeneration(
                savedId,
                settings.activeAlarmScheduledAt,
                settings.activeAlarmFireId
            )
            // v1.11.3 (ALA-88): Robust persistent session recovery.
            lifecycleScope.launch {
                val alarm = repository.getById(savedId)
                val latestSettings = preferencesManager.getCurrentSettings()
                if (
                    latestSettings.activeAlarmId != savedId ||
                    latestSettings.activeAlarmScheduledAt != expectedGen.scheduledAt ||
                    latestSettings.activeAlarmFireId != expectedGen.fireId
                ) {
                    return@launch
                }
                val state = latestSettings.activeAlarmState
                val scheduledAt = latestSettings.activeAlarmScheduledAt
                val refireAt = latestSettings.activeAlarmRefireAt

                // Session is valid if alarm exists, is enabled, and nextTrigger
                // is consistent with the persisted session state.
                val triggerMatches = when (state) {
                    "SNOOZED" -> alarm?.nextTriggerTime == refireAt
                    "FIRING" -> alarm?.nextTriggerTime == scheduledAt
                    else -> false
                }

                if (alarm != null && alarm.isEnabled && triggerMatches) {
                    val restored = ActiveAlarmSnapshot(
                        alarmId = savedId,
                        scheduledAt = scheduledAt,
                        fireId = latestSettings.activeAlarmFireId,
                        firedAt = latestSettings.activeAlarmFiredAt,
                        state = state,
                        refireAt = refireAt
                    )
                    if (state == "SNOOZED") {
                        // Restore memory state cleanly without launching zombie firing UI.
                        AlarmService.activeAlarm.compareAndSet(null, restored)
                        return@launch
                    }
                    if (
                        state == "FIRING" &&
                        !AlarmService.isUiSuppressedForGeneration(expectedGen) &&
                        !AlarmServiceCallbackPolicy.defaultTracker.isFinalized(expectedGen)
                    ) {
                        // compareAndSet prevents multiple restores if onResume fires again
                        if (AlarmService.activeAlarm.compareAndSet(null, restored)) {
                            launchFiringActivity(restored)
                        }
                    }
                } else if (expectedGen.isValid) {
                    // Generation-qualified clear so a newer occurrence cannot be wiped.
                    preferencesManager.enqueueActiveAlarmUpdate(null, targetGen = expectedGen)
                } else {
                    preferencesManager.update { current ->
                        if (current.activeAlarmId == savedId) current.copy(activeAlarmId = null) else current
                    }
                }
            }
        }
    }

    private fun launchFiringActivity(
        snapshot: ActiveAlarmSnapshot,
        canonicalEnvelope: com.sysadmindoc.alarmclock.service.AlarmFireDismissContract.CanonicalEnvelope? = null
    ) {
        val intent = Intent(this, AlarmFiringActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra(AlarmScheduler.EXTRA_ALARM_ID, snapshot.alarmId)
            putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, snapshot.scheduledAt)
            putExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID, snapshot.fireId)
            putExtra(AlarmService.EXTRA_FIRED_AT, snapshot.firedAt)
            putExtra(AlarmService.EXTRA_ALARM_STATE, snapshot.state)
            putExtra(AlarmService.EXTRA_REFIRE_AT, snapshot.refireAt)
            canonicalEnvelope?.writeTo(this)
        }
        startActivity(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleSharedAlarmIntent(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(KEY_LAST_HANDLED_SHARE_TOKEN_KEY, lastHandledShareTokenKey)
        outState.putString(KEY_PENDING_SHARE_TOKEN, pendingSharedAlarmToken)
        super.onSaveInstanceState(outState)
    }

    private fun handleSharedAlarmIntent(intent: Intent?) {
        val uri = intent?.data ?: return
        if (uri.scheme != AlarmShareCodec.SCHEME || uri.host != AlarmShareCodec.HOST) return

        val token = uri.getQueryParameter(AlarmShareCodec.DATA_PARAM).orEmpty()
        if (token.isBlank()) return
        val tokenKey = AlarmShareCodec.tokenStorageKey(token)
        if (tokenKey == lastHandledShareTokenKey) return
        lastHandledShareTokenKey = tokenKey

        queueSharedAlarmDraft(token, showReadyToast = true)
    }

    private fun restorePendingSharedAlarm(token: String) {
        queueSharedAlarmDraft(token, showReadyToast = false)
    }

    private fun queueSharedAlarmDraft(token: String, showReadyToast: Boolean) {
        val decoded = AlarmShareCodec.decodeToken(token)
        decoded.fold(
            onSuccess = { alarm ->
                pendingSharedAlarmToken = token
                pendingSharedAlarmDraft = AlarmShareCodec.prepareImportedAlarm(
                    alarm = alarm,
                    defaultLabel = getString(R.string.share_default_alarm_label)
                )
                if (showReadyToast) {
                    Toast.makeText(
                        this,
                        getString(R.string.share_review_before_saving),
                        Toast.LENGTH_LONG
                    ).show()
                }
            },
            onFailure = {
                pendingSharedAlarmToken = null
                pendingSharedAlarmDraft = null
                Toast.makeText(
                    this,
                    getString(R.string.share_import_failed),
                    Toast.LENGTH_LONG
                ).show()
            }
        )
    }

    companion object {
        private const val KEY_LAST_HANDLED_SHARE_TOKEN_KEY = "last_handled_share_token_key"
        private const val KEY_PENDING_SHARE_TOKEN = "pending_share_token"
        private const val ROADMAP_URL = "https://github.com/SysAdminDoc/AlarmClockXtreme#roadmap"

        /**
         * Terse highlights for the "What's new" dialog — four concise
         * bullets max, written for users (not devs). Full release notes
         * live in CHANGELOG.md. Refresh on every shipping release so a
         * returning user sees the actual changes since they last opened
         * the app, not stale text from two versions ago.
         */
        private val WHATS_NEW_HIGHLIGHTS = listOf(
            "New reliability net: if an alarm is silently suppressed by the system, it now re-fires a couple of minutes later.",
            "Wake readiness warns you when total-silence Do Not Disturb would mute even your alarms.",
            "Fixed a small background resource leak in the Quick Settings skip-alarm tile.",
            "No new permissions."
        )
    }
}

@Composable
fun DatabaseIncompatibilityScreen() {
    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(24.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = stringResource(R.string.db_incompatible_title),
                style = MaterialTheme.colorScheme.error.let {
                    MaterialTheme.typography.headlineMedium.copy(color = it)
                },
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center
            )
            Spacer(modifier = Modifier.height(16.dp))
            Text(
                text = stringResource(R.string.db_incompatible_text),
                style = MaterialTheme.typography.bodyLarge,
                textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.onBackground
            )
        }
    }
}
