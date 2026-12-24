package com.sysadmindoc.alarmclock.data.local

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.sysadmindoc.alarmclock.data.local.entity.ActigraphySession
import com.sysadmindoc.alarmclock.data.local.entity.AlarmEvent
import com.sysadmindoc.alarmclock.data.local.entity.AlarmGroup
import com.sysadmindoc.alarmclock.data.local.entity.AlarmIncidentEvent
import com.sysadmindoc.alarmclock.data.local.entity.DirectBootOccurrenceReceipt
import com.sysadmindoc.alarmclock.data.local.entity.DurableOperationIntent
import com.sysadmindoc.alarmclock.data.local.entity.NewsSource
import com.sysadmindoc.alarmclock.data.local.entity.PreSleepTagEntry
import com.sysadmindoc.alarmclock.data.local.entity.IssueSlot
import com.sysadmindoc.alarmclock.data.local.entity.IssuedOccurrence
import com.sysadmindoc.alarmclock.data.local.entity.ScheduleAuthority
import com.sysadmindoc.alarmclock.data.local.entity.ScheduleAuthorityMeta
import com.sysadmindoc.alarmclock.data.local.entity.SnoreEvent
import com.sysadmindoc.alarmclock.data.local.entity.AlarmAdmissionTombstoneEntity
import com.sysadmindoc.alarmclock.data.local.entity.AlarmSessionEntity
import com.sysadmindoc.alarmclock.data.local.entity.ScheduleException
import com.sysadmindoc.alarmclock.data.local.entity.SessionSequenceGeneratorEntity
import com.sysadmindoc.alarmclock.data.model.Alarm

@Database(
    entities = [
        Alarm::class,
        AlarmEvent::class,
        ActigraphySession::class,
        AlarmIncidentEvent::class,
        SnoreEvent::class,
        PreSleepTagEntry::class,
        AlarmGroup::class,
        NewsSource::class,
        ScheduleAuthority::class,
        ScheduleAuthorityMeta::class,
        DurableOperationIntent::class,
        IssuedOccurrence::class,
        IssueSlot::class,
        ScheduleException::class,
        AlarmSessionEntity::class,
        AlarmAdmissionTombstoneEntity::class,
        SessionSequenceGeneratorEntity::class,
        DirectBootOccurrenceReceipt::class
    ],
    version = AlarmDatabase.VERSION,
    exportSchema = true
)
@TypeConverters(Converters::class)
abstract class AlarmDatabase : RoomDatabase() {
    abstract fun alarmDao(): AlarmDao
    abstract fun alarmEventDao(): AlarmEventDao
    abstract fun actigraphySessionDao(): ActigraphySessionDao
    abstract fun alarmIncidentEventDao(): AlarmIncidentEventDao
    abstract fun snoreEventDao(): SnoreEventDao
    abstract fun preSleepTagDao(): PreSleepTagDao
    abstract fun alarmGroupDao(): AlarmGroupDao
    abstract fun newsSourceDao(): NewsSourceDao
    abstract fun scheduleAuthorityDao(): ScheduleAuthorityDao
    abstract fun durableOperationIntentDao(): DurableOperationIntentDao
    abstract fun issuedOccurrenceDao(): IssuedOccurrenceDao
    abstract fun scheduleExceptionDao(): ScheduleExceptionDao
    abstract fun alarmSessionDao(): AlarmSessionDao
    abstract fun directBootOccurrenceReceiptDao(): DirectBootOccurrenceReceiptDao

    companion object {
        const val VERSION = 39

        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE alarms ADD COLUMN challengeType TEXT NOT NULL DEFAULT 'NONE'")
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS alarm_events (
                        id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        alarmId INTEGER NOT NULL,
                        alarmLabel TEXT NOT NULL DEFAULT '',
                        scheduledTime INTEGER NOT NULL,
                        firedAt INTEGER NOT NULL,
                        action TEXT NOT NULL,
                        actionAt INTEGER NOT NULL DEFAULT 0,
                        challengeType TEXT NOT NULL DEFAULT 'NONE',
                        challengeSolveTimeMs INTEGER NOT NULL DEFAULT 0,
                        snoozeCount INTEGER NOT NULL DEFAULT 0,
                        dayOfWeek INTEGER NOT NULL DEFAULT 0
                    )
                """.trimIndent())
            }
        }

        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE alarms ADD COLUMN `group` TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE alarms ADD COLUMN flashWake INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE alarms ADD COLUMN vibrationPattern TEXT NOT NULL DEFAULT 'default'")
            }
        }

        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // F11: TTS morning announcement
                db.execSQL("ALTER TABLE alarms ADD COLUMN ttsEnabled INTEGER NOT NULL DEFAULT 0")
                // F4: Walk-steps challenge
                db.execSQL("ALTER TABLE alarms ADD COLUMN walkStepsRequired INTEGER NOT NULL DEFAULT 30")
                // F5: Post-alarm wake confirmation
                db.execSQL("ALTER TABLE alarms ADD COLUMN wakeConfirmEnabled INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE alarms ADD COLUMN wakeConfirmDelayMinutes INTEGER NOT NULL DEFAULT 10")
                // F7: Smart alarm window
                db.execSQL("ALTER TABLE alarms ADD COLUMN smartAlarmEnabled INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE alarms ADD COLUMN smartAlarmWindowMinutes INTEGER NOT NULL DEFAULT 30")
                // F13: Holiday auto-skip
                db.execSQL("ALTER TABLE alarms ADD COLUMN skipOnHolidays INTEGER NOT NULL DEFAULT 0")
                // F2: NFC tag challenge
                db.execSQL("ALTER TABLE alarms ADD COLUMN nfcTagId TEXT NOT NULL DEFAULT ''")
                // F1: Barcode/QR challenge
                db.execSQL("ALTER TABLE alarms ADD COLUMN barcodeValue TEXT NOT NULL DEFAULT ''")
                // F14: Spotify ringtone
                db.execSQL("ALTER TABLE alarms ADD COLUMN spotifyUri TEXT NOT NULL DEFAULT ''")
                // F15: Philips Hue sunrise
                db.execSQL("ALTER TABLE alarms ADD COLUMN hueEnabled INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE alarms ADD COLUMN huePreWakeMinutes INTEGER NOT NULL DEFAULT 30")
                // F16: Photo match challenge
                db.execSQL("ALTER TABLE alarms ADD COLUMN photoMatchUri TEXT NOT NULL DEFAULT ''")
            }
        }

        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Mission chaining
                db.execSQL("ALTER TABLE alarms ADD COLUMN challengeChain TEXT NOT NULL DEFAULT ''")
                // Progressive snooze
                db.execSQL("ALTER TABLE alarms ADD COLUMN progressiveSnooze INTEGER NOT NULL DEFAULT 0")
                // Backup sound escalation
                db.execSQL("ALTER TABLE alarms ADD COLUMN backupSoundEnabled INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE alarms ADD COLUMN backupSoundDelaySec INTEGER NOT NULL DEFAULT 40")
                // Sunrise simulation
                db.execSQL("ALTER TABLE alarms ADD COLUMN sunriseSimulation INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE alarms ADD COLUMN sunriseMinutes INTEGER NOT NULL DEFAULT 15")
                // Date-specific alarm
                db.execSQL("ALTER TABLE alarms ADD COLUMN specificDate TEXT NOT NULL DEFAULT ''")
                // Alarm profile
                db.execSQL("ALTER TABLE alarms ADD COLUMN profileName TEXT NOT NULL DEFAULT ''")
                // Early dismiss
                db.execSQL("ALTER TABLE alarms ADD COLUMN earlyDismissMinutes INTEGER NOT NULL DEFAULT 0")
                // Guardian Angel
                db.execSQL("ALTER TABLE alarms ADD COLUMN guardianEnabled INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE alarms ADD COLUMN guardianPhone TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE alarms ADD COLUMN guardianDelaySec INTEGER NOT NULL DEFAULT 300")
                // Location dismiss
                db.execSQL("ALTER TABLE alarms ADD COLUMN locationDismissEnabled INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE alarms ADD COLUMN locationDismissLat REAL NOT NULL DEFAULT 0.0")
                db.execSQL("ALTER TABLE alarms ADD COLUMN locationDismissLng REAL NOT NULL DEFAULT 0.0")
                db.execSQL("ALTER TABLE alarms ADD COLUMN locationDismissRadius INTEGER NOT NULL DEFAULT 100")
                // Wi-Fi dismiss
                db.execSQL("ALTER TABLE alarms ADD COLUMN wifiDismissSsid TEXT NOT NULL DEFAULT ''")
                // Internet radio
                db.execSQL("ALTER TABLE alarms ADD COLUMN internetRadioUrl TEXT NOT NULL DEFAULT ''")
                // Flashlight strobe
                db.execSQL("ALTER TABLE alarms ADD COLUMN flashlightStrobe INTEGER NOT NULL DEFAULT 0")
                // Morning routine
                db.execSQL("ALTER TABLE alarms ADD COLUMN morningRoutine TEXT NOT NULL DEFAULT ''")
            }
        }

        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // v1.4.0: Hardware button action (NONE/SNOOZE/DISMISS)
                db.execSQL("ALTER TABLE alarms ADD COLUMN hardwareButtonAction TEXT NOT NULL DEFAULT 'NONE'")
                // v1.4.0: Auto-dismiss when the ringtone/track finishes naturally
                db.execSQL("ALTER TABLE alarms ADD COLUMN dismissAtRingtoneEnd INTEGER NOT NULL DEFAULT 0")
                // v1.4.0: Random ringtone pool (comma-separated URIs)
                db.execSQL("ALTER TABLE alarms ADD COLUMN ringtonePool TEXT NOT NULL DEFAULT ''")
            }
        }

        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // v1.5.0: Sunrise/sunset-relative firing (minutes offset, anchor)
                db.execSQL("ALTER TABLE alarms ADD COLUMN solarOffsetMinutes INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE alarms ADD COLUMN solarAnchor TEXT NOT NULL DEFAULT 'SUNRISE'")
            }
        }

        val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // v1.10.3: Per-alarm deliberate hold confirmation for dismiss.
                db.execSQL("ALTER TABLE alarms ADD COLUMN holdToDismissEnabled INTEGER NOT NULL DEFAULT 0")
            }
        }

        val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // v1.12.0 (roadmap N7): Per-alarm vibration start-delay so
                // users can pair a long gradualVolumeSeconds fade-in with
                // late-arriving haptics for a "gentle wake" preset.
                db.execSQL("ALTER TABLE alarms ADD COLUMN vibrationDelaySeconds INTEGER NOT NULL DEFAULT 0")
            }
        }

        val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // v1.13.7 (roadmap X6): persist challenge retry counts so the
                // Statistics screen can correlate wake friction with sleep.
                db.execSQL("ALTER TABLE alarm_events ADD COLUMN challengeRetryCount INTEGER NOT NULL DEFAULT 0")
            }
        }

        val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // v1.13.8 (roadmap X2): compact smart-window actigraphy
                // summaries. Raw accelerometer samples are intentionally not
                // persisted.
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS actigraphy_sessions (
                        id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        alarmId INTEGER NOT NULL,
                        startedAt INTEGER NOT NULL,
                        endedAt INTEGER NOT NULL,
                        targetTime INTEGER NOT NULL,
                        totalMinutes INTEGER NOT NULL,
                        awakeMinutes INTEGER NOT NULL,
                        lightMinutes INTEGER NOT NULL,
                        deepMinutes INTEGER NOT NULL,
                        averageSleepIndex REAL NOT NULL,
                        firedEarly INTEGER NOT NULL,
                        algorithm TEXT NOT NULL
                    )
                    """.trimIndent()
                )
            }
        }

        val MIGRATION_12_13 = object : Migration(12, 13) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE actigraphy_sessions ADD COLUMN decisionReason TEXT NOT NULL DEFAULT 'UNKNOWN'")
                db.execSQL("ALTER TABLE actigraphy_sessions ADD COLUMN observedMinutesBeforeDecision INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE actigraphy_sessions ADD COLUMN smartWakeMode TEXT NOT NULL DEFAULT 'CONSERVATIVE'")
            }
        }

        val MIGRATION_13_14 = object : Migration(13, 14) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS alarm_incident_events (
                        id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        fireId TEXT NOT NULL,
                        alarmId INTEGER NOT NULL,
                        scheduledAt INTEGER NOT NULL,
                        eventAt INTEGER NOT NULL,
                        elapsedMs INTEGER NOT NULL,
                        type TEXT NOT NULL,
                        status TEXT NOT NULL,
                        reasonCode TEXT NOT NULL,
                        source TEXT NOT NULL,
                        sdkInt INTEGER NOT NULL,
                        standbyBucket TEXT NOT NULL,
                        exactAlarmAllowed TEXT NOT NULL,
                        notificationPermissionGranted TEXT NOT NULL,
                        fullScreenIntentAllowed TEXT NOT NULL,
                        batteryOptimizationsIgnored TEXT NOT NULL,
                        algorithmVersion TEXT NOT NULL
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS index_alarm_incident_events_alarmId ON alarm_incident_events(alarmId)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_alarm_incident_events_fireId ON alarm_incident_events(fireId)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_alarm_incident_events_eventAt ON alarm_incident_events(eventAt)")
            }
        }

        val MIGRATION_14_15 = object : Migration(14, 15) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE alarms ADD COLUMN weatherEarlyMinutes INTEGER NOT NULL DEFAULT 0")
            }
        }

        val MIGRATION_15_16 = object : Migration(15, 16) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE alarms ADD COLUMN requiredSquats INTEGER NOT NULL DEFAULT 10")
            }
        }

        val MIGRATION_16_17 = object : Migration(16, 17) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE alarms ADD COLUMN dismissActionType TEXT NOT NULL DEFAULT 'NONE'")
                db.execSQL("ALTER TABLE alarms ADD COLUMN dismissActionPayload TEXT NOT NULL DEFAULT ''")
            }
        }

        val MIGRATION_17_18 = object : Migration(17, 18) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE alarms ADD COLUMN firingBackgroundImageEnabled INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE alarms ADD COLUMN firingBackgroundImageUri TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE alarms ADD COLUMN firingBackgroundBlurEnabled INTEGER NOT NULL DEFAULT 1")
            }
        }

        val MIGRATION_18_19 = object : Migration(18, 19) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE alarms ADD COLUMN sortOrder INTEGER NOT NULL DEFAULT 0")
                db.execSQL(
                    """
                    UPDATE alarms
                    SET sortOrder = (
                        SELECT COUNT(*) * 1000
                        FROM alarms AS ranked
                        WHERE ranked.hour < alarms.hour
                            OR (ranked.hour = alarms.hour AND ranked.minute < alarms.minute)
                            OR (
                                ranked.hour = alarms.hour
                                    AND ranked.minute = alarms.minute
                                    AND ranked.id <= alarms.id
                            )
                    )
                    """.trimIndent()
                )
            }
        }

        val MIGRATION_19_20 = object : Migration(19, 20) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS snore_events (
                        id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        sessionStartedAt INTEGER NOT NULL,
                        startedAt INTEGER NOT NULL,
                        endedAt INTEGER NOT NULL,
                        durationMillis INTEGER NOT NULL,
                        peakDb REAL NOT NULL,
                        averageDb REAL NOT NULL,
                        windowCount INTEGER NOT NULL,
                        source TEXT NOT NULL
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS index_snore_events_sessionStartedAt ON snore_events(sessionStartedAt)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_snore_events_startedAt ON snore_events(startedAt)")
            }
        }

        val MIGRATION_20_21 = object : Migration(20, 21) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS pre_sleep_tag_entries (
                        localDate TEXT NOT NULL,
                        tagKey TEXT NOT NULL,
                        loggedAt INTEGER NOT NULL,
                        PRIMARY KEY(localDate, tagKey)
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS index_pre_sleep_tag_entries_localDate ON pre_sleep_tag_entries(localDate)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_pre_sleep_tag_entries_tagKey ON pre_sleep_tag_entries(tagKey)")
            }
        }

        val MIGRATION_21_22 = object : Migration(21, 22) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE alarms ADD COLUMN shiftPattern TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE alarms ADD COLUMN shiftPatternStartDate TEXT NOT NULL DEFAULT ''")
            }
        }

        val MIGRATION_22_23 = object : Migration(22, 23) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE alarms ADD COLUMN timezonePolicy TEXT NOT NULL DEFAULT 'LOCAL'")
                db.execSQL("ALTER TABLE alarms ADD COLUMN fixedTimezoneId TEXT NOT NULL DEFAULT ''")
            }
        }

        /**
         * Indices for the Stats queries. `alarm_events` had none and was never
         * pruned, so every stat scanned the whole table.
         */
        val MIGRATION_23_24 = object : Migration(23, 24) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_alarm_events_action ON alarm_events (action)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_alarm_events_firedAt ON alarm_events (firedAt)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_alarm_events_alarmId_firedAt " +
                        "ON alarm_events (alarmId, firedAt)"
                )
            }
        }

        /**
         * v1.15.42: dedicated table for group names to enable reusability even
         * when no alarm currently uses a group.
         */
        val MIGRATION_24_25 = object : Migration(24, 25) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS alarm_groups (name TEXT PRIMARY KEY NOT NULL)")
                // Seed standard groups
                db.execSQL("INSERT OR IGNORE INTO alarm_groups (name) VALUES ('Work'), ('School'), ('Gym'), ('Medication'), ('Personal'), ('Calendar')")
                // Seed existing user groups from alarms table
                db.execSQL("INSERT OR IGNORE INTO alarm_groups (name) SELECT DISTINCT `group` FROM alarms WHERE `group` != ''")
            }
        }

        /**
         * v1.15.43: Ensure standard groups are seeded even for users who already
         * migrated to v25 but missed the initial seeding due to onCreate only
         * firing on fresh database files.
         */
        val MIGRATION_25_26 = object : Migration(25, 26) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "INSERT OR IGNORE INTO alarm_groups (name) " +
                        "VALUES ('Work'), ('School'), ('Gym'), ('Medication'), ('Personal'), ('Calendar')"
                )
            }
        }

        /**
         * v1.11.2 (ALA-5): user-managed news sources.
         */
        val MIGRATION_26_27 = object : Migration(26, 27) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS news_sources (
                        id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        name TEXT NOT NULL,
                        feedUrl TEXT NOT NULL,
                        sortOrder INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
            }
        }

        /**
         * v28: KNO-227 P1A schedule authority schema expansion.
         */
        val MIGRATION_27_28 = object : Migration(27, 28) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `schedule_authority` (
                        `alarmId` INTEGER NOT NULL,
                        `instanceToken` TEXT NOT NULL,
                        `definitionRevision` INTEGER NOT NULL,
                        `scheduleRevision` INTEGER NOT NULL,
                        `lifecycle` TEXT NOT NULL,
                        `desiredOperation` TEXT NOT NULL,
                        `desiredTriggerMillis` INTEGER,
                        `reconcileState` TEXT NOT NULL,
                        `restoreEpoch` INTEGER NOT NULL,
                        `actionKey` TEXT,
                        PRIMARY KEY(`alarmId`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `schedule_authority_meta` (
                        `id` INTEGER NOT NULL,
                        `restoreEpoch` INTEGER NOT NULL,
                        `bootstrapState` TEXT NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "INSERT OR IGNORE INTO schedule_authority_meta (id, restoreEpoch, bootstrapState) " +
                        "VALUES (1, ${System.currentTimeMillis()}, 'INITIALIZED')"
                )
            }
        }

        fun installDurableIntentTriggers(db: SupportSQLiteDatabase) {
            DurableIntentTriggers.installTriggers(db)
        }

        val DATABASE_CALLBACK = object : RoomDatabase.Callback() {
            override fun onCreate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "INSERT OR IGNORE INTO alarm_groups (name) " +
                        "VALUES ('Work'), ('School'), ('Gym'), ('Medication'), ('Personal'), ('Calendar')"
                )
                db.execSQL(
                    "INSERT OR IGNORE INTO schedule_authority_meta (id, restoreEpoch, bootstrapState) " +
                        "VALUES (1, ${System.currentTimeMillis()}, 'INITIALIZED')"
                )
                installDurableIntentTriggers(db)
            }

            override fun onOpen(db: SupportSQLiteDatabase) {
                installDurableIntentTriggers(db)
                // Databases created before PR #58 never got their first restore epoch, and without it no alarm can be
                // saved or restored. While no ledger row exists, nothing refers to an epoch, so this is the same first
                // value as in onCreate. With rows present the epoch was lost, and a new one would be a guess.
                db.execSQL(
                    "INSERT INTO schedule_authority_meta (id, restoreEpoch, bootstrapState) " +
                        "SELECT 1, ${System.currentTimeMillis()}, 'INITIALIZED' " +
                        "WHERE NOT EXISTS (SELECT 1 FROM schedule_authority_meta) " +
                        "AND NOT EXISTS (SELECT 1 FROM schedule_authority)"
                )
            }
        }

        /**
         * v29: KNO-227 P3A/P3B-H inert durable operation intent schema foundation.
         */
        val MIGRATION_28_29 = object : Migration(28, 29) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `durable_operation_intent` (
                        `operationToken` TEXT NOT NULL,
                        `alarmId` INTEGER NOT NULL,
                        `operationEpoch` INTEGER NOT NULL,
                        `incarnationId` TEXT NOT NULL,
                        `operationKind` TEXT NOT NULL,
                        `expectedOwnerToken` TEXT,
                        `expectedScheduleRevision` INTEGER,
                        `expectedRestoreEpoch` INTEGER,
                        `phase` TEXT NOT NULL,
                        `intentRevision` INTEGER NOT NULL,
                        PRIMARY KEY(`operationToken`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE INDEX IF NOT EXISTS `index_durable_operation_intent_alarmId_phase`
                    ON `durable_operation_intent` (`alarmId`, `phase`)
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE INDEX IF NOT EXISTS `index_durable_operation_intent_alarmId`
                    ON `durable_operation_intent` (`alarmId`)
                    """.trimIndent()
                )
                installDurableIntentTriggers(db)
            }
        }

        /**
         * v30: KNO-227 P3B-N1 controlled migration admission for legacy trigger replacement.
         * Validates existing rows against invariants and classifies trigger definitions
         * BEFORE performing any trigger replacement.
         */
        val MIGRATION_29_30 = object : Migration(29, 30) {
            override fun migrate(db: SupportSQLiteDatabase) {
                val verifier = DurableIntentTriggerVerifier()

                // 1. Validate existing persisted intent rows against invariants
                verifier.validatePersistedIntents(db)

                // 2. Classify existing trigger definitions in sqlite_master
                when (val classification = verifier.classifyTriggers(db)) {
                    is TriggerClassificationResult.AlreadyCanonical -> {
                        // Triggers already match current canonical definitions; proceed safely
                    }
                    is TriggerClassificationResult.KnownLegacy -> {
                        // Drop known legacy triggers and install canonical triggers
                        db.execSQL("DROP TRIGGER IF EXISTS `trigger_durable_intent_unresolved_unique_insert`")
                        db.execSQL("DROP TRIGGER IF EXISTS `trigger_durable_intent_unresolved_unique_update`")
                        db.execSQL("DROP TRIGGER IF EXISTS `trigger_durable_intent_phase_insert`")
                        db.execSQL("DROP TRIGGER IF EXISTS `trigger_durable_intent_phase_update`")
                        db.execSQL("DROP TRIGGER IF EXISTS `trigger_durable_intent_identity_insert`")
                        db.execSQL("DROP TRIGGER IF EXISTS `trigger_durable_intent_identity_update`")

                        installDurableIntentTriggers(db)

                        val postVerify = verifier.verifyTriggers(db)
                        if (postVerify !is TriggerVerificationResult.Valid) {
                            error("Post-migration trigger verification failed: $postVerify")
                        }
                    }
                    is TriggerClassificationResult.UnknownOrModified -> {
                        // Abort migration safely without deleting or altering any data
                        error("Migration 29->30 aborted: ${classification.details}")
                    }
                }
            }
        }

        /**
         * v31: KNO-227 G1 inert provenance persistence foundation.
         * Adds nullable additive columns for causal provenance tracking:
         * - originalFireId (TEXT)
         * - originalScheduledAt (INTEGER)
         * - candidateSnoozeAt (INTEGER)
         */
        val MIGRATION_30_31 = object : Migration(30, 31) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `durable_operation_intent` ADD COLUMN `originalFireId` TEXT DEFAULT NULL")
                db.execSQL("ALTER TABLE `durable_operation_intent` ADD COLUMN `originalScheduledAt` INTEGER DEFAULT NULL")
                db.execSQL("ALTER TABLE `durable_operation_intent` ADD COLUMN `candidateSnoozeAt` INTEGER DEFAULT NULL")
            }
        }

        /**
         * v32: KNO-129 P1A inert issued occurrence persistence foundation.
         * Creates `issued_occurrences` and `issue_slots` tables.
         */
        val MIGRATION_31_32 = object : Migration(31, 32) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `issued_occurrences` (
                        `issueToken` TEXT NOT NULL,
                        `alarmId` INTEGER NOT NULL,
                        `scheduledAt` INTEGER NOT NULL,
                        `fireId` TEXT NOT NULL,
                        `generationId` INTEGER NOT NULL,
                        `status` TEXT NOT NULL,
                        `activatedAt` INTEGER,
                        `recoveryLeaseToken` TEXT,
                        `recoveryLeaseExpiresAt` INTEGER,
                        `outcome` TEXT NOT NULL,
                        `createdAt` INTEGER NOT NULL,
                        `updatedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`issueToken`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE INDEX IF NOT EXISTS `index_issued_occurrences_alarmId_scheduledAt`
                    ON `issued_occurrences` (`alarmId`, `scheduledAt`)
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE INDEX IF NOT EXISTS `index_issued_occurrences_status`
                    ON `issued_occurrences` (`status`)
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `issue_slots` (
                        `alarmId` INTEGER NOT NULL,
                        `currentIssueToken` TEXT,
                        `generationId` INTEGER NOT NULL,
                        PRIMARY KEY(`alarmId`)
                    )
                    """.trimIndent()
                )
            }
        }

        /**
         * v33: KNO-20 P1 Slice 1 Quick Alarm explicit persistence discriminator & trigger fields.
         * Adds `kind`, `quickTriggerEpochMs`, `quickRelativeElapsedMs`, `quickBootCount` columns to `alarms`.
         */
        val MIGRATION_32_33 = object : Migration(32, 33) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE alarms ADD COLUMN `kind` TEXT NOT NULL DEFAULT 'NORMAL'")
                db.execSQL("ALTER TABLE alarms ADD COLUMN `quickTriggerEpochMs` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE alarms ADD COLUMN `quickRelativeElapsedMs` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE alarms ADD COLUMN `quickBootCount` INTEGER NOT NULL DEFAULT -1")
            }
        }

        /**
         * v34: KNO-152 Slice A schedule foundation & schedule exceptions.
         * Adds `scheduleKind`, `generation`, `revision` columns to `alarms`.
         * Creates `schedule_exceptions` table with indexes.
         */
        val MIGRATION_33_34 = object : Migration(33, 34) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE alarms ADD COLUMN `scheduleKind` TEXT NOT NULL DEFAULT 'ONE_TIME'")
                db.execSQL("ALTER TABLE alarms ADD COLUMN `generation` INTEGER NOT NULL DEFAULT 1")
                db.execSQL("ALTER TABLE alarms ADD COLUMN `revision` INTEGER NOT NULL DEFAULT 1")

                // Update scheduleKind = 'REPEATING' for existing alarms where repeatDays != '' OR valid shiftPattern with start date
                db.execSQL(
                    """
                    UPDATE alarms SET `scheduleKind` = 'REPEATING'
                    WHERE (`repeatDays` IS NOT NULL AND `repeatDays` != '')
                       OR (`shiftPattern` IN ('DDNNO', 'FOUR_ON_FOUR_OFF', 'PANAMA', 'DUPONT', 'PITMAN')
                           AND `shiftPatternStartDate` IS NOT NULL AND `shiftPatternStartDate` != '')
                    """.trimIndent()
                )

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `schedule_exceptions` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `alarmId` INTEGER NOT NULL,
                        `baseTriggerTime` INTEGER NOT NULL,
                        `exceptionType` TEXT NOT NULL,
                        `overrideTriggerTime` INTEGER NOT NULL,
                        `generation` INTEGER NOT NULL,
                        `revision` INTEGER NOT NULL,
                        `createdAt` INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_schedule_exceptions_alarmId_baseTriggerTime_generation` ON `schedule_exceptions` (`alarmId`, `baseTriggerTime`, `generation`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_schedule_exceptions_alarmId` ON `schedule_exceptions` (`alarmId`)")
            }
        }

        val MIGRATION_34_35 = object : Migration(34, 35) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `issued_occurrences` ADD COLUMN `baseTriggerTime` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `issued_occurrences` ADD COLUMN `alarmGeneration` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `issued_occurrences` ADD COLUMN `authorityInstanceToken` TEXT DEFAULT NULL")
                db.execSQL("ALTER TABLE `issued_occurrences` ADD COLUMN `restoreEpoch` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `issued_occurrences` ADD COLUMN `scheduleRevision` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `issued_occurrences` ADD COLUMN `definitionRevision` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_issued_occurrences_alarmId_baseTriggerTime` ON `issued_occurrences` (`alarmId`, `baseTriggerTime`)")
            }
        }

        /**
         * v36: KNO-159 P2 durable Alarm-level HolidayPolicy foundation.
         * Adds canonical `holidayPolicy` column to `alarms` (`FOLLOW_BASE`, `EXCLUDE`, `INCLUDE`)
         * and migrates legacy `skipOnHolidays = 1` Normal alarm rows to `EXCLUDE`.
         */
        val MIGRATION_35_36 = object : Migration(35, 36) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `alarms` ADD COLUMN `holidayPolicy` TEXT NOT NULL DEFAULT 'FOLLOW_BASE'")
                db.execSQL("UPDATE `alarms` SET `holidayPolicy` = 'EXCLUDE' WHERE `skipOnHolidays` != 0 AND UPPER(`kind`) != 'QUICK'")
            }
        }

        /**
         * v37: KNO-160 Session persistence foundation & Room Schema 37.
         * Adds `alarm_admission_tombstones`, `session_sequence_generator`, and `alarm_sessions` tables.
         */
        val MIGRATION_36_37 = object : Migration(36, 37) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS `alarm_admission_tombstones` (
                        `admissionKey` TEXT NOT NULL,
                        `alarmId` INTEGER NOT NULL,
                        `sessionId` TEXT NOT NULL,
                        `occurrenceKey` TEXT NOT NULL,
                        `createdAtEpochMs` INTEGER NOT NULL,
                        `horizonEpochMs` INTEGER NOT NULL,
                        PRIMARY KEY(`admissionKey`)
                    )
                """.trimIndent())
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_alarm_admission_tombstones_admissionKey` ON `alarm_admission_tombstones` (`admissionKey`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_alarm_admission_tombstones_alarmId_occurrenceKey` ON `alarm_admission_tombstones` (`alarmId`, `occurrenceKey`)")

                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS `session_sequence_generator` (
                        `id` INTEGER NOT NULL DEFAULT 1,
                        `lastAllocatedSequence` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                """.trimIndent())

                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS `alarm_sessions` (
                        `sessionId` TEXT NOT NULL,
                        `admissionKey` TEXT NOT NULL,
                        `alarmId` INTEGER NOT NULL,
                        `originKind` TEXT NOT NULL,
                        `originScheduleKind` TEXT NOT NULL,
                        `generation` INTEGER NOT NULL,
                        `revision` INTEGER NOT NULL,
                        `fireId` TEXT NOT NULL,
                        `occurrenceKey` TEXT NOT NULL,
                        `canonicalBaseTriggerMs` INTEGER NOT NULL,
                        `scheduledTargetEpochMs` INTEGER NOT NULL,
                        `sessionState` TEXT NOT NULL,
                        `sessionVersion` INTEGER NOT NULL DEFAULT 1,
                        `creationSequence` INTEGER NOT NULL DEFAULT 0,
                        `snoozeCount` INTEGER NOT NULL DEFAULT 0,
                        `refireEpochMs` INTEGER NOT NULL DEFAULT 0,
                        `challengeUnlocked` INTEGER NOT NULL DEFAULT 0,
                        `createdAtEpochMs` INTEGER NOT NULL,
                        `createdElapsedRealtimeMs` INTEGER NOT NULL,
                        `bootCount` INTEGER NOT NULL DEFAULT -1,
                        `updatedAtEpochMs` INTEGER NOT NULL,
                        `absoluteDeadlineEpochMs` INTEGER NOT NULL,
                        `configurationSnapshotJson` TEXT NOT NULL,
                        `snapshotVersion` INTEGER NOT NULL DEFAULT 1,
                        `terminalReason` TEXT DEFAULT NULL,
                        `completedAtEpochMs` INTEGER DEFAULT NULL,
                        PRIMARY KEY(`sessionId`)
                    )
                """.trimIndent())

                db.execSQL("CREATE INDEX IF NOT EXISTS `index_alarm_sessions_alarmId_generation_scheduledTargetEpochMs` ON `alarm_sessions` (`alarmId`, `generation`, `scheduledTargetEpochMs`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_alarm_sessions_sessionState` ON `alarm_sessions` (`sessionState`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_alarm_sessions_alarmId_sessionState` ON `alarm_sessions` (`alarmId`, `sessionState`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_alarm_sessions_fireId` ON `alarm_sessions` (`fireId`)")
            }
        }

        val MIGRATION_37_38 = object : Migration(37, 38) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS `direct_boot_occurrence_receipts` (
                        `occurrenceKey` TEXT NOT NULL,
                        `sourceRecordId` TEXT NOT NULL,
                        `recordType` TEXT NOT NULL,
                        `alarmId` INTEGER NOT NULL,
                        `triggerTime` INTEGER NOT NULL,
                        `generation` INTEGER NOT NULL,
                        `instanceToken` TEXT NOT NULL,
                        `restoreEpoch` INTEGER NOT NULL,
                        `sourcePayloadHash` TEXT NOT NULL,
                        `consumerOutcome` TEXT NOT NULL,
                        `completionSequence` INTEGER NOT NULL,
                        `completedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`occurrenceKey`)
                    )
                """.trimIndent())
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_direct_boot_occurrence_receipts_alarmId` ON `direct_boot_occurrence_receipts` (`alarmId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_direct_boot_occurrence_receipts_completedAt` ON `direct_boot_occurrence_receipts` (`completedAt`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_direct_boot_occurrence_receipts_consumerOutcome` ON `direct_boot_occurrence_receipts` (`consumerOutcome`)")
            }
        }

        val MIGRATION_38_39 = object : Migration(38, 39) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `alarm_sessions` ADD COLUMN `fgAccumulatedElapsedMs` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `alarm_sessions` ADD COLUMN `fgSegmentStartElapsedMs` INTEGER NOT NULL DEFAULT -1")
                db.execSQL("ALTER TABLE `alarm_sessions` ADD COLUMN `fgSegmentBootCount` INTEGER NOT NULL DEFAULT -1")
                db.execSQL("ALTER TABLE `alarm_sessions` ADD COLUMN `fgTimerState` TEXT NOT NULL DEFAULT 'UNINITIALIZED'")
                db.execSQL("ALTER TABLE `alarm_sessions` ADD COLUMN `wakeCheckDeadlineElapsedMs` INTEGER NOT NULL DEFAULT -1")
                db.execSQL("ALTER TABLE `alarm_sessions` ADD COLUMN `wakeCheckDeadlineEpochMs` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `alarm_sessions` ADD COLUMN `wakeCheckBootCount` INTEGER NOT NULL DEFAULT -1")
            }
        }

        val ALL_MIGRATIONS = arrayOf(
            MIGRATION_1_2,
            MIGRATION_2_3,
            MIGRATION_3_4,
            MIGRATION_4_5,
            MIGRATION_5_6,
            MIGRATION_6_7,
            MIGRATION_7_8,
            MIGRATION_8_9,
            MIGRATION_9_10,
            MIGRATION_10_11,
            MIGRATION_11_12,
            MIGRATION_12_13,
            MIGRATION_13_14,
            MIGRATION_14_15,
            MIGRATION_15_16,
            MIGRATION_16_17,
            MIGRATION_17_18,
            MIGRATION_18_19,
            MIGRATION_19_20,
            MIGRATION_20_21,
            MIGRATION_21_22,
            MIGRATION_22_23,
            MIGRATION_23_24,
            MIGRATION_24_25,
            MIGRATION_25_26,
            MIGRATION_26_27,
            MIGRATION_27_28,
            MIGRATION_28_29,
            MIGRATION_29_30,
            MIGRATION_30_31,
            MIGRATION_31_32,
            MIGRATION_32_33,
            MIGRATION_33_34,
            MIGRATION_34_35,
            MIGRATION_35_36,
            MIGRATION_36_37,
            MIGRATION_37_38,
            MIGRATION_38_39
        )
    }
}
