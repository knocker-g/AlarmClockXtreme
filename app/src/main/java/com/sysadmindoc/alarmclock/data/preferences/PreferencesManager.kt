package com.sysadmindoc.alarmclock.data.preferences

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.core.content.ContextCompat
import androidx.core.os.UserManagerCompat
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.doublePreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.squareup.moshi.JsonClass
import com.sysadmindoc.alarmclock.data.local.entity.AlarmIncidentEvent
import com.sysadmindoc.alarmclock.data.repository.AlarmIncidentRepository
import com.sysadmindoc.alarmclock.domain.ChronotypeEstimator
import com.sysadmindoc.alarmclock.domain.GroupTabPosition
import com.sysadmindoc.alarmclock.domain.JetLagDirection
import com.sysadmindoc.alarmclock.domain.LongPressThreshold
import com.sysadmindoc.alarmclock.service.AlarmGeneration
import com.sysadmindoc.alarmclock.service.AlarmService.Companion.ActiveAlarmSnapshot
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import java.io.IOException
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "alarm_settings")

const val DEFAULT_NEWS_FEED_URL = "https://news.google.com/rss?hl=en-US&gl=US&ceid=US:en"

@JsonClass(generateAdapter = true)
data class AppSettings(
    val is24HourFormat: Boolean = false,
    val defaultSnoozeDuration: Int = 10,
    val defaultGradualVolume: Int = 60,
    val usePhoneSpeakers: Boolean = false,
    // Alarm-clock scheduling normally shows the next alarm in the status bar.
    // Users who prefer a quieter status bar can opt into the exact-idle path.
    val showAlarmClockIcon: Boolean = true,
    val hideAlarmLabelsOnPublicSurfaces: Boolean = false,
    // Vacation mode
    val vacationModeEnabled: Boolean = false,
    val vacationStartMillis: Long = 0,
    val vacationEndMillis: Long = 0,
    // Dashboard
    val showWeatherOnDashboard: Boolean = true,
    val showCalendarOnDashboard: Boolean = true,
    val postDismissSummaryEnabled: Boolean = false,
    val lastKnownLatitude: Double = 0.0,
    val lastKnownLongitude: Double = 0.0,
    // Auto-silence
    val autoSilenceMinutes: Int = 10, // 0 = never, 5/10/15/30
    // Temperature unit
    val temperatureUnit: String = "fahrenheit", // "fahrenheit" or "celsius"
    // Manual location for weather
    val locationName: String = "", // e.g. "Dallas, Texas, United States"
    val useManualLocation: Boolean = false,
    // Bedtime
    val bedtimeEnabled: Boolean = false,
    val bedtimeHour: Int = 23,
    val bedtimeMinute: Int = 0,
    val sleepGoalHours: Int = 8,
    val sleepGoalMinutes: Int = 0,
    val bedtimeReminderMinutes: Int = 30,
    val chronotypeAnswers: String = "",
    val jetLagTargetWakeMinutes: Int = 8 * 60,
    val jetLagAdjustmentDays: Int = 4,
    val jetLagDirection: String = JetLagDirection.AUTO.storageKey,
    // v1.10.5: Own an app-created alarms-only DND rule for the sleep window.
    val bedtimeDndEnabled: Boolean = false,
    // On-call mode is device-local: it temporarily changes this device's DND
    // filter and must not silently migrate that policy to another device.
    val onCallModeEnabled: Boolean = false,
    // v1.15.0: "Stay up late tonight" — delay tonight's bedtime reminder
    // by N hours. Stored as an epoch-millis deadline; once System.currentTimeMillis()
    // exceeds this value the field is treated as expired and the next reminder
    // fires at the normal time. 0 = no override active.
    val bedtimeStayUpLateUntilMillis: Long = 0,
    // F2: Flip-to-snooze (global toggle)
    val flipToSnoozeEnabled: Boolean = false,
    // F11: Webhook integrations
    val webhookEnabled: Boolean = false,
    val webhookUrl: String = "",
    val webhookIncludeLabel: Boolean = true,
    val webhookSigningSecret: String = "",
    val webhookLastDeliveryStatus: String = "",
    val webhookLastDeliveryAtMillis: Long = 0,
    // Rolling newline-delimited delivery log (newest first), capped for the UI.
    val webhookDeliveryLog: String = "",
    // F13: Public holiday auto-skip
    val holidayAutoSkipEnabled: Boolean = false,
    val holidayCountryCode: String = "",  // ISO 3166-1 alpha-2 (e.g. "US", "GB")
    // F15: Philips Hue
    val hueBridgeIp: String = "",
    val hueApiKey: String = "",
    val hueLightIds: String = "",         // Comma-separated Hue light IDs
    val hueBridgeCertFingerprint: String = "",  // SHA-256 hex of bridge TLS cert (TOFU)
    // v1.2.0: Accent color (hex)
    val accentColor: String = "#5B9EF4",
    // v1.2.0: Adaptive challenge difficulty
    val adaptiveDifficultyEnabled: Boolean = false,
    // v1.2.0: Calendar auto-alarm
    val calendarAutoAlarmEnabled: Boolean = false,
    val calendarAutoAlarmMinutesBefore: Int = 60,
    val calendarCommuteAwareEnabled: Boolean = false,
    val calendarCommuteBaselineMinutes: Int = 0,
    val calendarCommuteWeatherExtraMinutes: Int = 15,
    val googleRoutesApiKey: String = "",
    // v1.2.0: Guardian defaults
    // v1.2.0: Custom typing phrases (newline-separated, appended to built-in)
    val customTypingPhrases: String = "",
    // v1.2.0: Night clock mode
    // v1.2.0: Motivational quotes on alarm screen
    val showMotivationalQuotes: Boolean = true,
    // v1.4.0: Use Android 12+ Material You dynamic color palette (overrides accent)
    val dynamicColorEnabled: Boolean = false,
    // v1.10.9: M3 Expressive shape rhythm and accent semantics. Default-on
    // since Compose BOM 2026.06+ ships stable M3 1.4.x without opt-in.
    val expressiveModeEnabled: Boolean = true,
    // Device-local accessibility companion to Android's Remove animations setting.
    val reduceMotionAndFlashing: Boolean = false,
    // v1.4.0: Proximity-sensor "cover phone to snooze" (global toggle, pairs with flip-to-snooze)
    val coverToSnoozeEnabled: Boolean = false,
    // v1.4.0: Pre-sleep bedtime checklist (newline-separated items; shown on Bedtime tab)
    val bedtimeChecklist: String = "",
    // v1.4.0: Sleep-sound auto-fade timer in minutes (0 = disabled)
    val sleepSoundTimerMinutes: Int = 0,
    // v1.4.0: Fade-out duration of the sleep-sound timer in seconds
    val sleepSoundFadeSeconds: Int = 60,
    // v1.4.0/v1.15.20: Repeat missed alarms — re-fire on unlock or unplug after a recent miss
    val repeatMissedAlarms: Boolean = true,
    // v1.4.0: Nap mode default duration (minutes) surfaced from the dashboard FAB
    val napDefaultMinutes: Int = 20,
    // v1.7.1: Bottom-nav visibility — Alarms and Settings always show; the
    // other three tabs can be hidden by users who don't use them.
    val showDashboardTab: Boolean = true,
    val showTimerTab: Boolean = true,
    val showWorldClockTab: Boolean = true,
    // v1.8.0: Show News tab (RSS feed reader, Google News default).
    val showNewsTab: Boolean = true,
    // v1.8.0: Show the Windy radar embed at the bottom of the Weather tab.
    val showRadarEmbed: Boolean = true,
    // v1.15.35 (ALA-115): Position of the group-filtering tabs in the alarm list.
    val groupTabPosition: String = GroupTabPosition.TOP.storageKey,
    // v1.8.0: News feed source URL. Defaults to Google News top stories,
    // but power users can paste any RSS/Atom URL — Rome handles all three
    // major feed flavors.
    // v1.11.2 (ALA-5): Now specifically the *custom* feed URL override for migration.
    // Use [newsActiveSourceId] and the news_sources table for current state.
    val newsFeedUrl: String = DEFAULT_NEWS_FEED_URL,
    val newsActiveSourceId: Long? = null,
    val newsSourcesSeeded: Boolean = false,
    // v1.11.3 (ALA-88): Active session persistence for process death recovery.
    val activeAlarmId: Long? = null,
    val activeAlarmScheduledAt: Long = 0L,
    val activeAlarmFireId: String = "",
    val activeAlarmFiredAt: Long = 0L,
    val activeAlarmState: String = "", // "FIRING" or "SNOOZED"
    val activeAlarmRefireAt: Long = 0L,
    // v1.11.6 (roadmap N6): "Pause all alarms" single-tap suspend. Distinct
    // from vacation mode — vacation requires a start+end date and only
    // touches repeating alarms; this hard-suspends every alarm (one-shots
    // included) until [pauseUntilMillis]. 0 = not paused. Once `pauseUntilMillis`
    // is in the past, the value is treated as expired and alarms resume on the
    // next reschedule pass.
    val pauseUntilMillis: Long = 0,
    // v1.13.1 (roadmap N12 + N13): user opt-in for Health Connect sleep
    // session reads. Defaults false because Health Connect requires its
    // own per-data-type permission grant (handled in a future release;
    // the first-pass UI surfaces the toggle + a status row but does not
    // yet pull data — see HealthConnectGateway). The Play Console health
    // permissions policy refresh required to actually ship the data path
    // is tracked alongside (roadmap N13).
    val healthConnectEnabled: Boolean = false,
    val cancellationLockMinutes: Int = 0,
    val holdToDismissMillis: Int = LongPressThreshold.DEFAULT_MILLIS,
    val firingControlMode: String = "hybrid",
    val challengeBypassEnabled: Boolean = false,
    val challengeBypassDelaySeconds: Int = 30,
    val challengeAudioDuckingEnabled: Boolean = false,
    val challengeAudioDuckPercent: Int = 35,
    // v1.14.19: YouTube engine provenance (Play flavor only; F-Droid ignores).
    val ytEngineBundledVersion: String = "",
    val ytEngineActiveVersion: String = "",
    val ytEngineLastUpdateMs: Long = 0,
    val ytEngineLastUpdateStatus: String = "",
    val ytEngineLastUpdateSource: String = "",
    val ytEngineLastFailureReason: String = "",
    // KNO-21: Reusable Quick Alarm delivery defaults snapshot
    val quickDefaultRingtoneUri: String = "",
    val quickDefaultVibrationEnabled: Boolean = true,
    val quickDefaultVolume: Int = 100
)

private const val LEGACY_VIOLET_ACCENT = "#7C5CFF"
private const val VIOLET_ACCENT = "#8F73FF"

private fun AppSettings.sanitized(): AppSettings {
    val normalizedVacationStart = vacationStartMillis.coerceAtLeast(0)
    val normalizedVacationEnd = vacationEndMillis.coerceAtLeast(0)
    val vacationWindowValid =
        normalizedVacationStart > 0 && normalizedVacationEnd > normalizedVacationStart
    val normalizedAccent = accentColor.trim()
        // The violet preset was brightened so it clears WCAG AA as label text
        // on a card. Remap the old value or a user who picked violet sees no
        // swatch selected and keeps the unreadable shade.
        .let { if (it.equals(LEGACY_VIOLET_ACCENT, ignoreCase = true)) VIOLET_ACCENT else it }
        .takeIf {
            it.startsWith("#") && runCatching { Color.parseColor(it) }.isSuccess
        } ?: "#5B9EF4"
    val normalizedTemperatureUnit =
        if (temperatureUnit.equals("celsius", ignoreCase = true)) "celsius" else "fahrenheit"
    val normalizedHolidayCountryCode = holidayCountryCode
        .trim()
        .uppercase(Locale.US)
        .filter(Char::isLetter)
        .take(2)
    val normalizedCustomTypingPhrases = customTypingPhrases
        .lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .joinToString("\n")
    val normalizedBedtimeChecklist = bedtimeChecklist
        .lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .joinToString("\n")
    val normalizedLocationName = locationName.trim().take(120)
    val normalizedGoogleRoutesApiKey = googleRoutesApiKey.trim().take(200)
    val normalizedWebhookStatus = webhookLastDeliveryStatus.trim().take(160)
    // Cap the rolling log so a runaway retry loop can't grow DataStore unbounded.
    val normalizedWebhookLog = webhookDeliveryLog.lineSequence().take(20).joinToString("\n").take(2_000)

    val normalizedPauseUntil = pauseUntilMillis.coerceAtLeast(0)
    return copy(
        defaultSnoozeDuration = defaultSnoozeDuration.coerceIn(1, 180),
        defaultGradualVolume = defaultGradualVolume.coerceIn(0, 300),
        vacationModeEnabled = vacationModeEnabled && vacationWindowValid,
        vacationStartMillis = normalizedVacationStart,
        vacationEndMillis = normalizedVacationEnd,
        lastKnownLatitude = lastKnownLatitude.coerceIn(-90.0, 90.0),
        lastKnownLongitude = lastKnownLongitude.coerceIn(-180.0, 180.0),
        autoSilenceMinutes = autoSilenceMinutes.coerceIn(0, 240),
        temperatureUnit = normalizedTemperatureUnit,
        locationName = normalizedLocationName,
        useManualLocation = useManualLocation && normalizedLocationName.isNotBlank(),
        bedtimeHour = bedtimeHour.coerceIn(0, 23),
        bedtimeMinute = bedtimeMinute.coerceIn(0, 59),
        sleepGoalHours = sleepGoalHours.coerceIn(1, 16),
        sleepGoalMinutes = sleepGoalMinutes.coerceIn(0, 59),
        bedtimeReminderMinutes = bedtimeReminderMinutes.coerceIn(0, 180),
        chronotypeAnswers = ChronotypeEstimator.sanitizeAnswers(chronotypeAnswers),
        jetLagTargetWakeMinutes = jetLagTargetWakeMinutes.coerceIn(0, 1_439),
        jetLagAdjustmentDays = jetLagAdjustmentDays.coerceIn(1, 14),
        jetLagDirection = JetLagDirection.fromKey(jetLagDirection).storageKey,
        groupTabPosition = GroupTabPosition.fromKey(groupTabPosition).storageKey,
        webhookUrl = webhookUrl.trim(),
        webhookSigningSecret = webhookSigningSecret.trim().take(256),
        webhookLastDeliveryStatus = normalizedWebhookStatus,
        webhookLastDeliveryAtMillis = webhookLastDeliveryAtMillis.coerceAtLeast(0),
        webhookDeliveryLog = normalizedWebhookLog,
        holidayCountryCode = normalizedHolidayCountryCode,
        hueBridgeIp = hueBridgeIp.trim(),
        hueApiKey = hueApiKey.trim(),
        hueLightIds = hueLightIds.trim(),
        hueBridgeCertFingerprint = hueBridgeCertFingerprint.trim(),
        accentColor = normalizedAccent,
        calendarAutoAlarmMinutesBefore = calendarAutoAlarmMinutesBefore.coerceIn(0, 720),
        calendarCommuteBaselineMinutes = calendarCommuteBaselineMinutes.coerceIn(0, 240),
        calendarCommuteWeatherExtraMinutes = calendarCommuteWeatherExtraMinutes.coerceIn(0, 120),
        googleRoutesApiKey = normalizedGoogleRoutesApiKey,
        customTypingPhrases = normalizedCustomTypingPhrases,
        bedtimeChecklist = normalizedBedtimeChecklist,
        sleepSoundTimerMinutes = sleepSoundTimerMinutes.coerceIn(0, 240),
        sleepSoundFadeSeconds = sleepSoundFadeSeconds.coerceIn(5, 600),
        napDefaultMinutes = napDefaultMinutes.coerceIn(1, 180),
        pauseUntilMillis = normalizedPauseUntil,
        cancellationLockMinutes = cancellationLockMinutes.coerceIn(0, 120),
        holdToDismissMillis = LongPressThreshold.coerceMillis(holdToDismissMillis),
        firingControlMode = firingControlMode.takeIf {
            it in setOf("hybrid", "buttons", "swipe")
        } ?: "hybrid",
        challengeBypassDelaySeconds = challengeBypassDelaySeconds.coerceIn(10, 120),
        challengeAudioDuckPercent = challengeAudioDuckPercent.coerceIn(10, 80),
        ytEngineLastFailureReason = ytEngineLastFailureReason.take(200)
    )
}

/**
 * v1.11.6 (roadmap N6): true if the user has currently paused all alarms via
 * the "Pause for N days" Settings action. Stale pauses (the timestamp is in
 * the past) are treated as expired so resume happens lazily on the next
 * schedule pass without needing a scheduled wake-up to clear the flag.
 */
fun AppSettings.isPaused(now: Long = System.currentTimeMillis()): Boolean =
    pauseUntilMillis > now

@Singleton
class PreferencesManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val alarmIncidentRepository: javax.inject.Provider<AlarmIncidentRepository>? = null
) {
    // v1.5.1: Lock-free latest-settings snapshot kept in sync by [settings]'s
    // collectors. Callers that can't suspend (scheduler math from a `combine`
    // block, sensor callbacks, receivers that need a quick peek) read this
    // instead of blocking DataStore. Initialised with defaults so the first
    // read before DataStore has emitted is still safe.
    @Volatile
    private var cachedSettings: AppSettings = AppSettings()
    @Volatile
    private var hasLoadedSettings = false
    @Volatile
    private var lastReadFailed = false

    private object Keys {
        val IS_24_HOUR = booleanPreferencesKey("is_24_hour")
        val DEFAULT_SNOOZE = intPreferencesKey("default_snooze")
        val DEFAULT_GRADUAL_VOLUME = intPreferencesKey("default_gradual_volume")
        val USE_PHONE_SPEAKERS = booleanPreferencesKey("use_phone_speakers")
        val SHOW_ALARM_CLOCK_ICON = booleanPreferencesKey("show_alarm_clock_icon")
        val HIDE_ALARM_LABELS_PUBLIC = booleanPreferencesKey("hide_alarm_labels_public")
        val VACATION_ENABLED = booleanPreferencesKey("vacation_enabled")
        val VACATION_START = longPreferencesKey("vacation_start")
        val VACATION_END = longPreferencesKey("vacation_end")
        val SHOW_WEATHER = booleanPreferencesKey("show_weather")
        val SHOW_CALENDAR = booleanPreferencesKey("show_calendar")
        val POST_DISMISS_SUMMARY = booleanPreferencesKey("post_dismiss_summary")
        val LAST_LATITUDE = doublePreferencesKey("last_latitude")
        val LAST_LONGITUDE = doublePreferencesKey("last_longitude")
        val AUTO_SILENCE = intPreferencesKey("auto_silence_minutes")
        val TEMPERATURE_UNIT = stringPreferencesKey("temperature_unit")
        val LOCATION_NAME = stringPreferencesKey("location_name")
        val USE_MANUAL_LOCATION = booleanPreferencesKey("use_manual_location")
        val BEDTIME_ENABLED = booleanPreferencesKey("bedtime_enabled")
        val BEDTIME_HOUR = intPreferencesKey("bedtime_hour")
        val BEDTIME_MINUTE = intPreferencesKey("bedtime_minute")
        val SLEEP_GOAL_HOURS = intPreferencesKey("sleep_goal_hours")
        val SLEEP_GOAL_MINUTES = intPreferencesKey("sleep_goal_minutes")
        val BEDTIME_REMINDER_MINUTES = intPreferencesKey("bedtime_reminder_minutes")
        val CHRONOTYPE_ANSWERS = stringPreferencesKey("chronotype_answers")
        val JET_LAG_TARGET_WAKE_MINUTES = intPreferencesKey("jet_lag_target_wake_minutes")
        val JET_LAG_ADJUSTMENT_DAYS = intPreferencesKey("jet_lag_adjustment_days")
        val JET_LAG_DIRECTION = stringPreferencesKey("jet_lag_direction")
        val BEDTIME_DND_ENABLED = booleanPreferencesKey("bedtime_dnd_enabled")
        val ON_CALL_MODE_ENABLED = booleanPreferencesKey("on_call_mode_enabled")
        val FLIP_TO_SNOOZE = booleanPreferencesKey("flip_to_snooze")
        val WEBHOOK_ENABLED = booleanPreferencesKey("webhook_enabled")
        val WEBHOOK_URL = stringPreferencesKey("webhook_url")
        val WEBHOOK_INCLUDE_LABEL = booleanPreferencesKey("webhook_include_label")
        val WEBHOOK_SIGNING_SECRET = stringPreferencesKey("webhook_signing_secret")
        val WEBHOOK_LAST_DELIVERY_STATUS = stringPreferencesKey("webhook_last_delivery_status")
        val WEBHOOK_LAST_DELIVERY_AT = longPreferencesKey("webhook_last_delivery_at")
        val WEBHOOK_DELIVERY_LOG = stringPreferencesKey("webhook_delivery_log")
        val HOLIDAY_AUTO_SKIP = booleanPreferencesKey("holiday_auto_skip")
        val HOLIDAY_COUNTRY_CODE = stringPreferencesKey("holiday_country_code")
        val HUE_BRIDGE_IP = stringPreferencesKey("hue_bridge_ip")
        val HUE_API_KEY = stringPreferencesKey("hue_api_key")
        val HUE_LIGHT_IDS = stringPreferencesKey("hue_light_ids")
        val HUE_BRIDGE_CERT_FINGERPRINT = stringPreferencesKey("hue_bridge_cert_fingerprint")
        val ACCENT_COLOR = stringPreferencesKey("accent_color")
        val ADAPTIVE_DIFFICULTY = booleanPreferencesKey("adaptive_difficulty")
        val CALENDAR_AUTO_ALARM = booleanPreferencesKey("calendar_auto_alarm")
        val CALENDAR_AUTO_ALARM_MINUTES = intPreferencesKey("calendar_auto_alarm_minutes")
        val CALENDAR_COMMUTE_AWARE = booleanPreferencesKey("calendar_commute_aware")
        val CALENDAR_COMMUTE_BASELINE_MINUTES = intPreferencesKey("calendar_commute_baseline_minutes")
        val CALENDAR_COMMUTE_WEATHER_EXTRA_MINUTES = intPreferencesKey("calendar_commute_weather_extra_minutes")
        val GOOGLE_ROUTES_API_KEY = stringPreferencesKey("google_routes_api_key")
        val CUSTOM_TYPING_PHRASES = stringPreferencesKey("custom_typing_phrases")
        val SHOW_MOTIVATIONAL_QUOTES = booleanPreferencesKey("show_motivational_quotes")
        val DYNAMIC_COLOR = booleanPreferencesKey("dynamic_color")
        val EXPRESSIVE_MODE = booleanPreferencesKey("expressive_mode")
        val REDUCE_MOTION_AND_FLASHING = booleanPreferencesKey("reduce_motion_and_flashing")
        val COVER_TO_SNOOZE = booleanPreferencesKey("cover_to_snooze")
        val BEDTIME_CHECKLIST = stringPreferencesKey("bedtime_checklist")
        val SLEEP_SOUND_TIMER = intPreferencesKey("sleep_sound_timer_minutes")
        val SLEEP_SOUND_FADE = intPreferencesKey("sleep_sound_fade_seconds")
        val REPEAT_MISSED_ALARMS = booleanPreferencesKey("repeat_missed_alarms")
        val NAP_DEFAULT_MINUTES = intPreferencesKey("nap_default_minutes")
        val SHOW_DASHBOARD_TAB = booleanPreferencesKey("show_dashboard_tab")
        val SHOW_TIMER_TAB = booleanPreferencesKey("show_timer_tab")
        val SHOW_WORLD_CLOCK_TAB = booleanPreferencesKey("show_world_clock_tab")
        val SHOW_NEWS_TAB = booleanPreferencesKey("show_news_tab")
        val SHOW_RADAR_EMBED = booleanPreferencesKey("show_radar_embed")
        val GROUP_TAB_POSITION = stringPreferencesKey("group_tab_position")
        val NEWS_FEED_URL = stringPreferencesKey("news_feed_url")
        val NEWS_ACTIVE_SOURCE_ID = longPreferencesKey("news_active_source_id")
        val NEWS_SOURCES_SEEDED = booleanPreferencesKey("news_sources_seeded")
        val ACTIVE_ALARM_ID = longPreferencesKey("active_alarm_id")
        val ACTIVE_ALARM_SCHEDULED_AT = longPreferencesKey("active_alarm_scheduled_at")
        val ACTIVE_ALARM_FIRE_ID = stringPreferencesKey("active_alarm_fire_id")
        val ACTIVE_ALARM_FIRED_AT = longPreferencesKey("active_alarm_fired_at")
        val ACTIVE_ALARM_STATE = stringPreferencesKey("active_alarm_state")
        val ACTIVE_ALARM_REFIRE_AT = longPreferencesKey("active_alarm_refire_at")
        val PAUSE_UNTIL = longPreferencesKey("pause_until_millis")
        val BEDTIME_STAY_UP_LATE_UNTIL = longPreferencesKey("bedtime_stay_up_late_until_millis")
        val HEALTH_CONNECT_ENABLED = booleanPreferencesKey("health_connect_enabled")
        val CANCELLATION_LOCK_MINUTES = intPreferencesKey("cancellation_lock_minutes")
        val HOLD_TO_DISMISS_MILLIS = intPreferencesKey("hold_to_dismiss_millis")
        val FIRING_CONTROL_MODE = stringPreferencesKey("firing_control_mode")
        val CHALLENGE_BYPASS_ENABLED = booleanPreferencesKey("challenge_bypass_enabled")
        val CHALLENGE_BYPASS_DELAY = intPreferencesKey("challenge_bypass_delay_seconds")
        val CHALLENGE_AUDIO_DUCKING_ENABLED = booleanPreferencesKey("challenge_audio_ducking_enabled")
        val CHALLENGE_AUDIO_DUCK_PERCENT = intPreferencesKey("challenge_audio_duck_percent")
        val YT_ENGINE_BUNDLED_VERSION = stringPreferencesKey("yt_engine_bundled_version")
        val YT_ENGINE_ACTIVE_VERSION = stringPreferencesKey("yt_engine_active_version")
        val YT_ENGINE_LAST_UPDATE_MS = longPreferencesKey("yt_engine_last_update_ms")
        val YT_ENGINE_LAST_UPDATE_STATUS = stringPreferencesKey("yt_engine_last_update_status")
        val YT_ENGINE_LAST_UPDATE_SOURCE = stringPreferencesKey("yt_engine_last_update_source")
        val YT_ENGINE_LAST_FAILURE_REASON = stringPreferencesKey("yt_engine_last_failure_reason")
        val QUICK_DEFAULT_RINGTONE_URI = stringPreferencesKey("quick_default_ringtone_uri")
        val QUICK_DEFAULT_VIBRATION_ENABLED = booleanPreferencesKey("quick_default_vibration_enabled")
        val QUICK_DEFAULT_VOLUME = intPreferencesKey("quick_default_volume")
    }

    @VisibleForTesting
    internal var testReadFaultInjector: (() -> Unit)? = null

    private val storedSettings: Flow<AppSettings> = context.dataStore.data
        .onEach {
            lastReadFailed = false
            testReadFaultInjector?.invoke()
        }
        .catch { e ->
            if (e is IOException) {
                // v1.9.1: DataStore reports IOException on both transient I/O
                // failures and on a corrupted preferences file (which it
                // recovers from by emitting empty preferences). Either way the
                // user sees their settings reset to defaults, including
                // sensitive ones like webhookUrl/hueApiKey/newsFeedUrl. Log so
                // we have a breadcrumb instead of a silent factory-reset.
                lastReadFailed = true
                Log.w(
                    "PreferencesManager",
                    "DataStore read failed; emitting defaults this collection",
                    e
                )
                emit(emptyPreferences())
            } else throw e
        }
        .map { it.toSettings().sanitized() }
        .onEach {
            testInitialLoadLatch?.await()
            if (!lastReadFailed) {
                cachedSettings = it
                hasLoadedSettings = true
            }
        }

    /**
     * The process can start before the first unlock after a reboot. The settings file cannot be seen then, and DataStore
     * would take it for a new install and keep the defaults after the unlock too. So the store is not touched until the
     * unlock; until then there are only defaults, which do not count as loaded.
     */
    val settings: Flow<AppSettings> = flow {
        if (!UserManagerCompat.isUserUnlocked(context)) {
            emit(emptyPreferences().toSettings().sanitized())
            awaitUserUnlocked()
        }
        emitAll(storedSettings)
    }

    private suspend fun awaitUserUnlocked() {
        val unlocked = CompletableDeferred<Unit>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                unlocked.complete(Unit)
            }
        }
        ContextCompat.registerReceiver(
            context, receiver, IntentFilter(Intent.ACTION_USER_UNLOCKED), ContextCompat.RECEIVER_NOT_EXPORTED
        )
        try {
            // The unlock may have come before the receiver.
            if (!UserManagerCompat.isUserUnlocked(context)) unlocked.await()
        } finally {
            context.unregisterReceiver(receiver)
        }
    }

    private suspend fun editStore(transform: suspend (MutablePreferences) -> Unit) {
        if (!UserManagerCompat.isUserUnlocked(context)) throw IOException("Settings are locked until the first unlock")
        context.dataStore.edit(transform)
    }

    suspend fun getCurrentSettings(): AppSettings = settings.first()

    /**
     * v1.5.1: Non-suspend snapshot for callers that cannot afford a DataStore
     * round-trip (e.g., [NextAlarmCalculator.solarTimeFor] invoked from a
     * ViewModel `combine { }` running on Dispatchers.Main). Writes refresh this
     * snapshot inside the same edit block so immediate reschedules see the new
     * settings without waiting for the next DataStore flow emission.
     */
    fun getCachedSettings(): AppSettings = cachedSettings

    val isSettingsLoaded: Boolean get() = hasLoadedSettings
    val hasSettingsReadError: Boolean get() = lastReadFailed

    /** Privacy-sensitive public surfaces fail closed during cold process start,
     *  before DataStore has emitted the user's persisted preference. */
    fun shouldHideLabelsOnPublicSurfaces(): Boolean {
        return !hasLoadedSettings || cachedSettings.hideAlarmLabelsOnPublicSurfaces
    }

    companion object {
        @VisibleForTesting
        internal var defaultInitialLoadLatch: CompletableDeferred<Unit>? = null
    }

    @VisibleForTesting
    internal var testInitialLoadLatch: CompletableDeferred<Unit>? = defaultInitialLoadLatch
    @VisibleForTesting
    internal var testFaultInjector: (() -> Unit)? = null

    internal enum class ActiveAlarmUpdateResult {
        COMMITTED,
        REJECTED_STALE,
        IDEMPOTENT_NOOP,
        FAILED_COMMIT
    }

    internal data class ActiveAlarmUpdateRequest(
        val snapshot: ActiveAlarmSnapshot?,
        val targetGen: AlarmGeneration? = null,
        val ack: CompletableDeferred<ActiveAlarmUpdateResult>? = null
    )

    internal enum class WriterPolicyDecision {
        ALLOW_UPDATE,
        REJECT_STALE,
        IDEMPOTENT_NOOP
    }

    internal object ActiveAlarmWriterPolicy {
        fun evaluateUpdate(
            storedId: Long?,
            storedScheduledAt: Long,
            storedFireId: String,
            storedState: String,
            storedRefireAt: Long,
            requestSnapshot: ActiveAlarmSnapshot?,
            targetGen: AlarmGeneration?
        ): WriterPolicyDecision {
            if (requestSnapshot == null) {
                // Fail-Closed: Clear request MUST specify targetGen to establish ownership
                val target = targetGen ?: return WriterPolicyDecision.REJECT_STALE
                if (storedId != null && storedId > 0L) {
                    val storedGen = AlarmGeneration(storedId, storedScheduledAt, storedFireId)
                    if (!storedGen.matches(target)) {
                        return WriterPolicyDecision.REJECT_STALE
                    }
                }
            } else if (requestSnapshot.state == "SNOOZED") {
                // SNOOZED update MUST have a valid positive refireAt
                if (requestSnapshot.refireAt <= 0L) {
                    return WriterPolicyDecision.REJECT_STALE
                }

                // Generation-Qualified Session Transition: SNOOZED update MUST specify explicit targetGen
                val target = targetGen ?: return WriterPolicyDecision.REJECT_STALE
                val snapshotGen = AlarmGeneration(
                    requestSnapshot.alarmId,
                    requestSnapshot.scheduledAt,
                    requestSnapshot.fireId
                )
                if (!snapshotGen.matches(target)) {
                    return WriterPolicyDecision.REJECT_STALE // Request snapshot does NOT match targetGen -> REJECT!
                }
                if (storedId == null || storedId <= 0L) {
                    return WriterPolicyDecision.REJECT_STALE // Stored active session is ABSENT -> REJECT SNOOZED creation without prior session!
                }
                val storedGen = AlarmGeneration(storedId, storedScheduledAt, storedFireId)
                if (!storedGen.matches(target)) {
                    return WriterPolicyDecision.REJECT_STALE // DataStore holds a DIFFERENT active generation -> REJECT SNOOZED update!
                }

                // Stored active session MUST be in a legal current state (FIRING or SNOOZED)
                if (storedState !in setOf("FIRING", "SNOOZED")) {
                    return WriterPolicyDecision.REJECT_STALE // Invalid/unknown/blank stored state -> REJECT!
                }

                // Check stored state for SNOOZED transition:
                if (storedState == "SNOOZED") {
                    if (storedRefireAt == requestSnapshot.refireAt) {
                        return WriterPolicyDecision.IDEMPOTENT_NOOP // Identical replay -> IDEMPOTENT_NOOP!
                    } else {
                        return WriterPolicyDecision.REJECT_STALE // Different refireAt -> REJECT!
                    }
                }
            }
            return WriterPolicyDecision.ALLOW_UPDATE
        }

        @Deprecated("Use evaluateUpdate for full decision classification")
        fun shouldExecuteUpdate(
            storedId: Long?,
            storedScheduledAt: Long,
            storedFireId: String,
            requestSnapshot: ActiveAlarmSnapshot?,
            targetGen: AlarmGeneration?
        ): Boolean {
            return evaluateUpdate(
                storedId, storedScheduledAt, storedFireId, "", 0L, requestSnapshot, targetGen
            ) == WriterPolicyDecision.ALLOW_UPDATE
        }
    }

    // Application-lived repository scope so active alarm DataStore updates
    // execute serially in strict FIFO order and survive component teardown (stopSelf / onDestroy).
    private val activeAlarmWriterScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeAlarmChannel = Channel<ActiveAlarmUpdateRequest>(Channel.UNLIMITED)

    init {
        activeAlarmWriterScope.launch {
            settings.collect {}
        }
        activeAlarmWriterScope.launch {
            for (request in activeAlarmChannel) {
                try {
                    updateActiveAlarmInternal(request)
                } catch (e: Exception) {
                    Log.w("PreferencesManager", "Failed to persist active alarm update", e)
                }
            }
        }
    }

    internal fun enqueueActiveAlarmUpdate(
        snapshot: ActiveAlarmSnapshot?,
        targetGen: AlarmGeneration? = null,
        ack: CompletableDeferred<ActiveAlarmUpdateResult>? = null
    ): Boolean {
        val result = activeAlarmChannel.trySend(ActiveAlarmUpdateRequest(snapshot, targetGen, ack))
        if (result.isFailure) {
            Log.w("PreferencesManager", "Failed to enqueue active alarm update request (channel closed or full)")
            ack?.complete(ActiveAlarmUpdateResult.FAILED_COMMIT)
            return false
        }
        return true
    }

    private suspend fun updateActiveAlarmInternal(request: ActiveAlarmUpdateRequest) {
        try {
            var updateResult = ActiveAlarmUpdateResult.COMMITTED
            editStore { prefs ->
                testFaultInjector?.invoke()
                val old = prefs.toSettings().sanitized()

                val policyDecision = ActiveAlarmWriterPolicy.evaluateUpdate(
                    storedId = old.activeAlarmId,
                    storedScheduledAt = old.activeAlarmScheduledAt,
                    storedFireId = old.activeAlarmFireId,
                    storedState = old.activeAlarmState,
                    storedRefireAt = old.activeAlarmRefireAt,
                    requestSnapshot = request.snapshot,
                    targetGen = request.targetGen
                )

                when (policyDecision) {
                    WriterPolicyDecision.REJECT_STALE -> {
                        updateResult = ActiveAlarmUpdateResult.REJECTED_STALE
                        return@editStore
                    }
                    WriterPolicyDecision.IDEMPOTENT_NOOP -> {
                        updateResult = ActiveAlarmUpdateResult.IDEMPOTENT_NOOP
                        return@editStore
                    }
                    WriterPolicyDecision.ALLOW_UPDATE -> {
                        // Proceed with edit
                    }
                }

                val snapshot = request.snapshot
                val newSettings = old.copy(
                    activeAlarmId = snapshot?.alarmId,
                    activeAlarmScheduledAt = snapshot?.scheduledAt ?: 0L,
                    activeAlarmFireId = snapshot?.fireId ?: "",
                    activeAlarmFiredAt = snapshot?.firedAt ?: 0L,
                    activeAlarmState = snapshot?.state ?: "",
                    activeAlarmRefireAt = snapshot?.refireAt ?: 0L
                )
                prefs.applySettings(newSettings)
            }
            request.ack?.complete(updateResult)
        } catch (e: Exception) {
            Log.w("PreferencesManager", "Failed to persist active alarm update", e)
            request.ack?.complete(ActiveAlarmUpdateResult.FAILED_COMMIT)
            val alarmId = request.snapshot?.alarmId ?: request.targetGen?.alarmId ?: -1L
            if (alarmId > 0L) {
                alarmIncidentRepository?.get()?.recordAsync(
                    alarmId = alarmId,
                    fireId = request.snapshot?.fireId ?: request.targetGen?.fireId ?: "",
                    scheduledAt = request.snapshot?.scheduledAt ?: request.targetGen?.scheduledAt ?: 0L,
                    type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                    status = AlarmIncidentEvent.STATUS_FAILED,
                    reasonCode = "ACTIVE_ALARM_PERSISTENCE_COMMIT_FAILED",
                    source = "PreferencesManager"
                )
            }
        }
    }

    suspend fun update(transform: (AppSettings) -> AppSettings) {
        editStore { prefs ->
            val old = prefs.toSettings().sanitized()
            val new = transform(old).sanitized()
            prefs.applySettings(new)
        }
    }

    private fun Preferences.toSettings(): AppSettings = AppSettings(
        is24HourFormat = this[Keys.IS_24_HOUR] ?: false,
        defaultSnoozeDuration = this[Keys.DEFAULT_SNOOZE] ?: 10,
        defaultGradualVolume = this[Keys.DEFAULT_GRADUAL_VOLUME] ?: 60,
        usePhoneSpeakers = this[Keys.USE_PHONE_SPEAKERS] ?: false,
        showAlarmClockIcon = this[Keys.SHOW_ALARM_CLOCK_ICON] ?: true,
        hideAlarmLabelsOnPublicSurfaces = this[Keys.HIDE_ALARM_LABELS_PUBLIC] ?: false,
        vacationModeEnabled = this[Keys.VACATION_ENABLED] ?: false,
        vacationStartMillis = this[Keys.VACATION_START] ?: 0,
        vacationEndMillis = this[Keys.VACATION_END] ?: 0,
        showWeatherOnDashboard = this[Keys.SHOW_WEATHER] ?: true,
        showCalendarOnDashboard = this[Keys.SHOW_CALENDAR] ?: true,
        postDismissSummaryEnabled = this[Keys.POST_DISMISS_SUMMARY] ?: false,
        lastKnownLatitude = this[Keys.LAST_LATITUDE] ?: 0.0,
        lastKnownLongitude = this[Keys.LAST_LONGITUDE] ?: 0.0,
        autoSilenceMinutes = this[Keys.AUTO_SILENCE] ?: 10,
        temperatureUnit = this[Keys.TEMPERATURE_UNIT] ?: "fahrenheit",
        locationName = this[Keys.LOCATION_NAME] ?: "",
        useManualLocation = this[Keys.USE_MANUAL_LOCATION] ?: false,
        bedtimeEnabled = this[Keys.BEDTIME_ENABLED] ?: false,
        bedtimeHour = this[Keys.BEDTIME_HOUR] ?: 23,
        bedtimeMinute = this[Keys.BEDTIME_MINUTE] ?: 0,
        sleepGoalHours = this[Keys.SLEEP_GOAL_HOURS] ?: 8,
        sleepGoalMinutes = this[Keys.SLEEP_GOAL_MINUTES] ?: 0,
        bedtimeReminderMinutes = this[Keys.BEDTIME_REMINDER_MINUTES] ?: 30,
        chronotypeAnswers = this[Keys.CHRONOTYPE_ANSWERS] ?: "",
        jetLagTargetWakeMinutes = this[Keys.JET_LAG_TARGET_WAKE_MINUTES] ?: 8 * 60,
        jetLagAdjustmentDays = this[Keys.JET_LAG_ADJUSTMENT_DAYS] ?: 4,
        jetLagDirection = this[Keys.JET_LAG_DIRECTION] ?: JetLagDirection.AUTO.storageKey,
        bedtimeDndEnabled = this[Keys.BEDTIME_DND_ENABLED] ?: false,
        onCallModeEnabled = this[Keys.ON_CALL_MODE_ENABLED] ?: false,
        bedtimeStayUpLateUntilMillis = this[Keys.BEDTIME_STAY_UP_LATE_UNTIL] ?: 0L,
        flipToSnoozeEnabled = this[Keys.FLIP_TO_SNOOZE] ?: false,
        webhookEnabled = this[Keys.WEBHOOK_ENABLED] ?: false,
        webhookUrl = this[Keys.WEBHOOK_URL] ?: "",
        webhookIncludeLabel = this[Keys.WEBHOOK_INCLUDE_LABEL] ?: true,
        webhookSigningSecret = this[Keys.WEBHOOK_SIGNING_SECRET] ?: "",
        webhookLastDeliveryStatus = this[Keys.WEBHOOK_LAST_DELIVERY_STATUS] ?: "",
        webhookLastDeliveryAtMillis = this[Keys.WEBHOOK_LAST_DELIVERY_AT] ?: 0L,
        webhookDeliveryLog = this[Keys.WEBHOOK_DELIVERY_LOG] ?: "",
        holidayAutoSkipEnabled = this[Keys.HOLIDAY_AUTO_SKIP] ?: false,
        holidayCountryCode = this[Keys.HOLIDAY_COUNTRY_CODE] ?: "",
        hueBridgeIp = this[Keys.HUE_BRIDGE_IP] ?: "",
        hueApiKey = this[Keys.HUE_API_KEY] ?: "",
        hueLightIds = this[Keys.HUE_LIGHT_IDS] ?: "",
        hueBridgeCertFingerprint = this[Keys.HUE_BRIDGE_CERT_FINGERPRINT] ?: "",
        accentColor = this[Keys.ACCENT_COLOR] ?: "#5B9EF4",
        adaptiveDifficultyEnabled = this[Keys.ADAPTIVE_DIFFICULTY] ?: false,
        calendarAutoAlarmEnabled = this[Keys.CALENDAR_AUTO_ALARM] ?: false,
        calendarAutoAlarmMinutesBefore = this[Keys.CALENDAR_AUTO_ALARM_MINUTES] ?: 60,
        calendarCommuteAwareEnabled = this[Keys.CALENDAR_COMMUTE_AWARE] ?: false,
        calendarCommuteBaselineMinutes = this[Keys.CALENDAR_COMMUTE_BASELINE_MINUTES] ?: 0,
        calendarCommuteWeatherExtraMinutes = this[Keys.CALENDAR_COMMUTE_WEATHER_EXTRA_MINUTES] ?: 15,
        googleRoutesApiKey = this[Keys.GOOGLE_ROUTES_API_KEY] ?: "",
        customTypingPhrases = this[Keys.CUSTOM_TYPING_PHRASES] ?: "",
        showMotivationalQuotes = this[Keys.SHOW_MOTIVATIONAL_QUOTES] ?: true,
        dynamicColorEnabled = this[Keys.DYNAMIC_COLOR] ?: false,
        expressiveModeEnabled = this[Keys.EXPRESSIVE_MODE] ?: false,
        reduceMotionAndFlashing = this[Keys.REDUCE_MOTION_AND_FLASHING] ?: false,
        coverToSnoozeEnabled = this[Keys.COVER_TO_SNOOZE] ?: false,
        bedtimeChecklist = this[Keys.BEDTIME_CHECKLIST] ?: "",
        sleepSoundTimerMinutes = this[Keys.SLEEP_SOUND_TIMER] ?: 0,
        sleepSoundFadeSeconds = this[Keys.SLEEP_SOUND_FADE] ?: 60,
        repeatMissedAlarms = this[Keys.REPEAT_MISSED_ALARMS] ?: true,
        napDefaultMinutes = this[Keys.NAP_DEFAULT_MINUTES] ?: 20,
        showDashboardTab = this[Keys.SHOW_DASHBOARD_TAB] ?: true,
        showTimerTab = this[Keys.SHOW_TIMER_TAB] ?: true,
        showWorldClockTab = this[Keys.SHOW_WORLD_CLOCK_TAB] ?: true,
        showNewsTab = this[Keys.SHOW_NEWS_TAB] ?: true,
        showRadarEmbed = this[Keys.SHOW_RADAR_EMBED] ?: true,
        groupTabPosition = this[Keys.GROUP_TAB_POSITION] ?: GroupTabPosition.TOP.storageKey,
        newsFeedUrl = this[Keys.NEWS_FEED_URL] ?: DEFAULT_NEWS_FEED_URL,
        newsActiveSourceId = this[Keys.NEWS_ACTIVE_SOURCE_ID],
        newsSourcesSeeded = this[Keys.NEWS_SOURCES_SEEDED] ?: false,
        activeAlarmId = this[Keys.ACTIVE_ALARM_ID],
        activeAlarmScheduledAt = this[Keys.ACTIVE_ALARM_SCHEDULED_AT] ?: 0L,
        activeAlarmFireId = this[Keys.ACTIVE_ALARM_FIRE_ID] ?: "",
        activeAlarmFiredAt = this[Keys.ACTIVE_ALARM_FIRED_AT] ?: 0L,
        activeAlarmState = this[Keys.ACTIVE_ALARM_STATE] ?: "",
        activeAlarmRefireAt = this[Keys.ACTIVE_ALARM_REFIRE_AT] ?: 0L,
        pauseUntilMillis = this[Keys.PAUSE_UNTIL] ?: 0L,
        healthConnectEnabled = this[Keys.HEALTH_CONNECT_ENABLED] ?: false,
        cancellationLockMinutes = this[Keys.CANCELLATION_LOCK_MINUTES] ?: 0,
        holdToDismissMillis = this[Keys.HOLD_TO_DISMISS_MILLIS] ?: LongPressThreshold.DEFAULT_MILLIS,
        firingControlMode = this[Keys.FIRING_CONTROL_MODE] ?: "hybrid",
        challengeBypassEnabled = this[Keys.CHALLENGE_BYPASS_ENABLED] ?: false,
        challengeBypassDelaySeconds = this[Keys.CHALLENGE_BYPASS_DELAY] ?: 30,
        challengeAudioDuckingEnabled = this[Keys.CHALLENGE_AUDIO_DUCKING_ENABLED] ?: false,
        challengeAudioDuckPercent = this[Keys.CHALLENGE_AUDIO_DUCK_PERCENT] ?: 35,
        ytEngineBundledVersion = this[Keys.YT_ENGINE_BUNDLED_VERSION] ?: "",
        ytEngineActiveVersion = this[Keys.YT_ENGINE_ACTIVE_VERSION] ?: "",
        ytEngineLastUpdateMs = this[Keys.YT_ENGINE_LAST_UPDATE_MS] ?: 0L,
        ytEngineLastUpdateStatus = this[Keys.YT_ENGINE_LAST_UPDATE_STATUS] ?: "",
        ytEngineLastUpdateSource = this[Keys.YT_ENGINE_LAST_UPDATE_SOURCE] ?: "",
        ytEngineLastFailureReason = this[Keys.YT_ENGINE_LAST_FAILURE_REASON] ?: "",
        quickDefaultRingtoneUri = this[Keys.QUICK_DEFAULT_RINGTONE_URI] ?: "",
        quickDefaultVibrationEnabled = this[Keys.QUICK_DEFAULT_VIBRATION_ENABLED] ?: true,
        quickDefaultVolume = this[Keys.QUICK_DEFAULT_VOLUME] ?: 100
    )

    suspend fun saveQuickDeliveryDefaults(
        ringtoneUri: String,
        vibrationEnabled: Boolean,
        volume: Int
    ) {
        try {
            editStore { prefs ->
                prefs[Keys.QUICK_DEFAULT_RINGTONE_URI] = ringtoneUri.trim()
                prefs[Keys.QUICK_DEFAULT_VIBRATION_ENABLED] = vibrationEnabled
                prefs[Keys.QUICK_DEFAULT_VOLUME] = volume.coerceIn(0, 100)
            }
        } catch (e: Exception) {
            Log.w("PreferencesManager", "Failed to save Quick delivery defaults", e)
        }
    }

    private fun MutablePreferences.applySettings(s: AppSettings) {
        this[Keys.IS_24_HOUR] = s.is24HourFormat
        this[Keys.DEFAULT_SNOOZE] = s.defaultSnoozeDuration
        this[Keys.DEFAULT_GRADUAL_VOLUME] = s.defaultGradualVolume
        this[Keys.USE_PHONE_SPEAKERS] = s.usePhoneSpeakers
        this[Keys.SHOW_ALARM_CLOCK_ICON] = s.showAlarmClockIcon
        this[Keys.HIDE_ALARM_LABELS_PUBLIC] = s.hideAlarmLabelsOnPublicSurfaces
        this[Keys.VACATION_ENABLED] = s.vacationModeEnabled
        this[Keys.VACATION_START] = s.vacationStartMillis
        this[Keys.VACATION_END] = s.vacationEndMillis
        this[Keys.SHOW_WEATHER] = s.showWeatherOnDashboard
        this[Keys.SHOW_CALENDAR] = s.showCalendarOnDashboard
        this[Keys.POST_DISMISS_SUMMARY] = s.postDismissSummaryEnabled
        this[Keys.LAST_LATITUDE] = s.lastKnownLatitude
        this[Keys.LAST_LONGITUDE] = s.lastKnownLongitude
        this[Keys.AUTO_SILENCE] = s.autoSilenceMinutes
        this[Keys.TEMPERATURE_UNIT] = s.temperatureUnit
        this[Keys.LOCATION_NAME] = s.locationName
        this[Keys.USE_MANUAL_LOCATION] = s.useManualLocation
        this[Keys.BEDTIME_ENABLED] = s.bedtimeEnabled
        this[Keys.BEDTIME_HOUR] = s.bedtimeHour
        this[Keys.BEDTIME_MINUTE] = s.bedtimeMinute
        this[Keys.SLEEP_GOAL_HOURS] = s.sleepGoalHours
        this[Keys.SLEEP_GOAL_MINUTES] = s.sleepGoalMinutes
        this[Keys.BEDTIME_REMINDER_MINUTES] = s.bedtimeReminderMinutes
        this[Keys.CHRONOTYPE_ANSWERS] = s.chronotypeAnswers
        this[Keys.JET_LAG_TARGET_WAKE_MINUTES] = s.jetLagTargetWakeMinutes
        this[Keys.JET_LAG_ADJUSTMENT_DAYS] = s.jetLagAdjustmentDays
        this[Keys.JET_LAG_DIRECTION] = s.jetLagDirection
        this[Keys.BEDTIME_DND_ENABLED] = s.bedtimeDndEnabled
        this[Keys.ON_CALL_MODE_ENABLED] = s.onCallModeEnabled
        this[Keys.BEDTIME_STAY_UP_LATE_UNTIL] = s.bedtimeStayUpLateUntilMillis
        this[Keys.FLIP_TO_SNOOZE] = s.flipToSnoozeEnabled
        this[Keys.WEBHOOK_ENABLED] = s.webhookEnabled
        this[Keys.WEBHOOK_URL] = s.webhookUrl
        this[Keys.WEBHOOK_INCLUDE_LABEL] = s.webhookIncludeLabel
        this[Keys.WEBHOOK_SIGNING_SECRET] = s.webhookSigningSecret
        this[Keys.WEBHOOK_LAST_DELIVERY_STATUS] = s.webhookLastDeliveryStatus
        this[Keys.WEBHOOK_LAST_DELIVERY_AT] = s.webhookLastDeliveryAtMillis
        this[Keys.WEBHOOK_DELIVERY_LOG] = s.webhookDeliveryLog
        this[Keys.HOLIDAY_AUTO_SKIP] = s.holidayAutoSkipEnabled
        this[Keys.HOLIDAY_COUNTRY_CODE] = s.holidayCountryCode
        this[Keys.HUE_BRIDGE_IP] = s.hueBridgeIp
        this[Keys.HUE_API_KEY] = s.hueApiKey
        this[Keys.HUE_LIGHT_IDS] = s.hueLightIds
        this[Keys.HUE_BRIDGE_CERT_FINGERPRINT] = s.hueBridgeCertFingerprint
        this[Keys.ACCENT_COLOR] = s.accentColor
        this[Keys.ADAPTIVE_DIFFICULTY] = s.adaptiveDifficultyEnabled
        this[Keys.CALENDAR_AUTO_ALARM] = s.calendarAutoAlarmEnabled
        this[Keys.CALENDAR_AUTO_ALARM_MINUTES] = s.calendarAutoAlarmMinutesBefore
        this[Keys.CALENDAR_COMMUTE_AWARE] = s.calendarCommuteAwareEnabled
        this[Keys.CALENDAR_COMMUTE_BASELINE_MINUTES] = s.calendarCommuteBaselineMinutes
        this[Keys.CALENDAR_COMMUTE_WEATHER_EXTRA_MINUTES] = s.calendarCommuteWeatherExtraMinutes
        this[Keys.GOOGLE_ROUTES_API_KEY] = s.googleRoutesApiKey
        this[Keys.CUSTOM_TYPING_PHRASES] = s.customTypingPhrases
        this[Keys.SHOW_MOTIVATIONAL_QUOTES] = s.showMotivationalQuotes
        this[Keys.DYNAMIC_COLOR] = s.dynamicColorEnabled
        this[Keys.EXPRESSIVE_MODE] = s.expressiveModeEnabled
        this[Keys.REDUCE_MOTION_AND_FLASHING] = s.reduceMotionAndFlashing
        this[Keys.COVER_TO_SNOOZE] = s.coverToSnoozeEnabled
        this[Keys.BEDTIME_CHECKLIST] = s.bedtimeChecklist
        this[Keys.SLEEP_SOUND_TIMER] = s.sleepSoundTimerMinutes
        this[Keys.SLEEP_SOUND_FADE] = s.sleepSoundFadeSeconds
        this[Keys.REPEAT_MISSED_ALARMS] = s.repeatMissedAlarms
        this[Keys.NAP_DEFAULT_MINUTES] = s.napDefaultMinutes
        this[Keys.SHOW_DASHBOARD_TAB] = s.showDashboardTab
        this[Keys.SHOW_TIMER_TAB] = s.showTimerTab
        this[Keys.SHOW_WORLD_CLOCK_TAB] = s.showWorldClockTab
        this[Keys.SHOW_NEWS_TAB] = s.showNewsTab
        this[Keys.SHOW_RADAR_EMBED] = s.showRadarEmbed
        this[Keys.GROUP_TAB_POSITION] = s.groupTabPosition
        this[Keys.NEWS_FEED_URL] = s.newsFeedUrl
        if (s.newsActiveSourceId != null) {
            this[Keys.NEWS_ACTIVE_SOURCE_ID] = s.newsActiveSourceId
        } else {
            remove(Keys.NEWS_ACTIVE_SOURCE_ID)
        }
        this[Keys.NEWS_SOURCES_SEEDED] = s.newsSourcesSeeded
        if (s.activeAlarmId != null) {
            this[Keys.ACTIVE_ALARM_ID] = s.activeAlarmId
            this[Keys.ACTIVE_ALARM_SCHEDULED_AT] = s.activeAlarmScheduledAt
            this[Keys.ACTIVE_ALARM_FIRE_ID] = s.activeAlarmFireId
            this[Keys.ACTIVE_ALARM_FIRED_AT] = s.activeAlarmFiredAt
            this[Keys.ACTIVE_ALARM_STATE] = s.activeAlarmState
            this[Keys.ACTIVE_ALARM_REFIRE_AT] = s.activeAlarmRefireAt
        } else {
            remove(Keys.ACTIVE_ALARM_ID)
            remove(Keys.ACTIVE_ALARM_SCHEDULED_AT)
            remove(Keys.ACTIVE_ALARM_FIRE_ID)
            remove(Keys.ACTIVE_ALARM_FIRED_AT)
            remove(Keys.ACTIVE_ALARM_STATE)
            remove(Keys.ACTIVE_ALARM_REFIRE_AT)
        }
        this[Keys.PAUSE_UNTIL] = s.pauseUntilMillis
        this[Keys.HEALTH_CONNECT_ENABLED] = s.healthConnectEnabled
        this[Keys.CANCELLATION_LOCK_MINUTES] = s.cancellationLockMinutes
        this[Keys.HOLD_TO_DISMISS_MILLIS] = s.holdToDismissMillis
        this[Keys.FIRING_CONTROL_MODE] = s.firingControlMode
        this[Keys.CHALLENGE_BYPASS_ENABLED] = s.challengeBypassEnabled
        this[Keys.CHALLENGE_BYPASS_DELAY] = s.challengeBypassDelaySeconds
        this[Keys.CHALLENGE_AUDIO_DUCKING_ENABLED] = s.challengeAudioDuckingEnabled
        this[Keys.CHALLENGE_AUDIO_DUCK_PERCENT] = s.challengeAudioDuckPercent
        this[Keys.YT_ENGINE_BUNDLED_VERSION] = s.ytEngineBundledVersion
        this[Keys.YT_ENGINE_ACTIVE_VERSION] = s.ytEngineActiveVersion
        this[Keys.YT_ENGINE_LAST_UPDATE_MS] = s.ytEngineLastUpdateMs
        this[Keys.YT_ENGINE_LAST_UPDATE_STATUS] = s.ytEngineLastUpdateStatus
        this[Keys.YT_ENGINE_LAST_UPDATE_SOURCE] = s.ytEngineLastUpdateSource
        this[Keys.YT_ENGINE_LAST_FAILURE_REASON] = s.ytEngineLastFailureReason
    }
}
