package com.sysadmindoc.alarmclock.domain

import android.Manifest
import android.app.AlarmManager
import android.app.Instrumentation
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.UserManager
import android.provider.Settings
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.sysadmindoc.alarmclock.AlarmClockApp
import com.sysadmindoc.alarmclock.MainActivity
import com.sysadmindoc.alarmclock.R
import com.sysadmindoc.alarmclock.data.local.DirectBootOccurrenceReceiptDao
import com.sysadmindoc.alarmclock.data.local.entity.DirectBootOccurrenceReceipt
import com.sysadmindoc.alarmclock.data.local.entity.DurableOperationIntent
import com.sysadmindoc.alarmclock.data.local.entity.IssuedOccurrence
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.data.repository.AlarmRepository
import com.sysadmindoc.alarmclock.directboot.CeSlotReleaseResult
import com.sysadmindoc.alarmclock.directboot.CeTakeoverRecord
import com.sysadmindoc.alarmclock.directboot.CeTakeoverStorageState
import com.sysadmindoc.alarmclock.directboot.D4ExactCleanupResult
import com.sysadmindoc.alarmclock.directboot.D4IsolatedCapabilityGrant
import com.sysadmindoc.alarmclock.directboot.D4IsolatedOccurrenceGrant
import com.sysadmindoc.alarmclock.directboot.DirectBootAlarmActivity
import com.sysadmindoc.alarmclock.directboot.DirectBootAlarmCache
import com.sysadmindoc.alarmclock.directboot.DirectBootAlarmReceiver
import com.sysadmindoc.alarmclock.directboot.DirectBootAlarmService
import com.sysadmindoc.alarmclock.directboot.DirectBootAlarmSnapshot
import com.sysadmindoc.alarmclock.directboot.DirectBootCeTakeoverStore
import com.sysadmindoc.alarmclock.directboot.DirectBootDeliveryLedger
import com.sysadmindoc.alarmclock.directboot.DirectBootDeliveryRecord
import com.sysadmindoc.alarmclock.directboot.DirectBootDurableOwner
import com.sysadmindoc.alarmclock.directboot.DirectBootDurableOwnerStore
import com.sysadmindoc.alarmclock.directboot.DirectBootEventConsumerEngine
import com.sysadmindoc.alarmclock.directboot.DirectBootFiredWitnessLedger
import com.sysadmindoc.alarmclock.directboot.DirectBootFiredWitnessRecord
import com.sysadmindoc.alarmclock.directboot.DirectBootMissedRecord
import com.sysadmindoc.alarmclock.directboot.DirectBootMissedStore
import com.sysadmindoc.alarmclock.directboot.DirectBootQueueItem
import com.sysadmindoc.alarmclock.directboot.DirectBootRegistrationMarker
import com.sysadmindoc.alarmclock.directboot.DirectBootStorageLock
import com.sysadmindoc.alarmclock.directboot.DirectBootV2NormalIntentIdentity
import com.sysadmindoc.alarmclock.directboot.DirectBootV2ShowIntentFactory
import com.sysadmindoc.alarmclock.directboot.LedgerStorageState
import com.sysadmindoc.alarmclock.directboot.MarkerReadResult
import com.sysadmindoc.alarmclock.directboot.MarkerWriteResult
import com.sysadmindoc.alarmclock.directboot.MissedStoreStorageState
import com.sysadmindoc.alarmclock.directboot.OwnerReadResult
import com.sysadmindoc.alarmclock.directboot.OwnerState
import com.sysadmindoc.alarmclock.directboot.OwnerWriteResult
import com.sysadmindoc.alarmclock.directboot.QueueStorageState
import com.sysadmindoc.alarmclock.directboot.RegistrationMainState
import com.sysadmindoc.alarmclock.directboot.WitnessAckResult
import com.sysadmindoc.alarmclock.directboot.WitnessLedgerState
import com.sysadmindoc.alarmclock.directboot.outputauthority.SharedOutputAuthorityGate
import com.sysadmindoc.alarmclock.receiver.AlarmReceiver
import com.sysadmindoc.alarmclock.receiver.BootReceiver
import com.sysadmindoc.alarmclock.receiver.SkipNextReceiver
import com.sysadmindoc.alarmclock.service.NextAlarmNotifier
import com.sysadmindoc.alarmclock.util.StartupIsolationGate
import com.sysadmindoc.alarmclock.worker.AlarmHealthWorker
import com.sysadmindoc.alarmclock.worker.BootRescheduleWorker
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.time.DayOfWeek
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class MainV2RealOsSafetyTest {

    private fun getEntryPoint(context: Context): AlarmClockApp.AppEntryPoint {
        return EntryPointAccessors.fromApplication(
            context,
            AlarmClockApp.AppEntryPoint::class.java
        )
    }

    private fun grantNotificationAndExactAlarm(context: Context, instrumentation: Instrumentation) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                runCatching {
                    instrumentation.uiAutomation.grantRuntimePermission(
                        context.packageName,
                        Manifest.permission.POST_NOTIFICATIONS
                    )
                }
            }
        }
    }

    private fun executeShellOutput(instrumentation: Instrumentation, command: String): String {
        val descriptor = instrumentation.uiAutomation.executeShellCommand(command)
        return ParcelFileDescriptor.AutoCloseInputStream(descriptor).use {
            it.readBytes().toString(Charsets.UTF_8)
        }
    }

    // =========================================================================
    // D1: MAIN_V2 B vs C Non-Aliasing & OS Delivery Contract
    // =========================================================================

    @Test
    fun testD1_mainV2_tokenized_non_aliasing_and_fire() {
        runBlocking {
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val context = ApplicationProvider.getApplicationContext<Context>()
            grantNotificationAndExactAlarm(context, instrumentation)

            val entryPoint = getEntryPoint(context)
            val alarmScheduler = entryPoint.alarmScheduler()
            val incidentRepository = entryPoint.alarmIncidentRepository()
            incidentRepository.clearHistory()

            val alarmId = 9991L
            val tokenB = UUID.randomUUID().toString()
            val tokenC = UUID.randomUUID().toString()
            val now = System.currentTimeMillis()
            val triggerB = now + 15_000L
            val triggerC = now + 25_000L

            val piB = alarmScheduler.createTokenizedPendingIntent(alarmId, triggerB, "fire-D1-B-$tokenB", tokenB)
            val piC = alarmScheduler.createTokenizedPendingIntent(alarmId, triggerC, "fire-D1-C-$tokenC", tokenC)

            assertNotNull("D1 piB creation failed", piB)
            assertNotNull("D1 piC creation failed", piC)

            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager

            try {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerB, piB)
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerC, piC)

                val checkB = alarmScheduler.lookupTokenizedPendingIntentForCancel(alarmId, tokenB)
                val checkC = alarmScheduler.lookupTokenizedPendingIntentForCancel(alarmId, tokenC)
                assertNotNull("D1 tokenB must be armed in OS before cancel", checkB)
                assertNotNull("D1 tokenC must be armed in OS before cancel", checkC)

                // Cancel tokenB at T+5s
                am.cancel(piB)
                piB.cancel()

                val afterCancelB = alarmScheduler.lookupTokenizedPendingIntentForCancel(alarmId, tokenB)
                val afterCancelC = alarmScheduler.lookupTokenizedPendingIntentForCancel(alarmId, tokenC)
                assertNull("D1 tokenB must be canceled (FLAG_NO_CREATE null)", afterCancelB)
                assertNotNull("D1 tokenC must survive tokenB cancellation", afterCancelC)

                val dumpsys = executeShellOutput(instrumentation, "dumpsys alarm")
                assertTrue("Dumpsys alarm must contain app package", dumpsys.contains(context.packageName))
                assertTrue("Token C URI parity and encoding must be verified", alarmScheduler.verifyMainV2UriParity(alarmId, tokenC))
            } finally {
                runCatching { am.cancel(piB); piB.cancel() }
                runCatching { am.cancel(piC); piC.cancel() }
            }
        }
    }

    // =========================================================================
    // D2: MAIN_V2 vs QuickAlarm(id=1) vs DirectBoot 3-Lane Isolation Contract
    // =========================================================================

    @Test
    fun testD2_quick_directboot_mainv2_lane_isolation() {
        runBlocking {
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val context = ApplicationProvider.getApplicationContext<Context>()
            grantNotificationAndExactAlarm(context, instrumentation)

            val entryPoint = getEntryPoint(context)
            val alarmScheduler = entryPoint.alarmScheduler()

            val alarmId = 1L
            val tokenB = UUID.randomUUID().toString()
            val now = System.currentTimeMillis()

            // 1. QuickAlarm (requestCode = 80001, data = null)
            val quickIntent = Intent(context, AlarmReceiver::class.java).apply {
                putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarmId)
                putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, now + 20_000L)
                putExtra(AlarmScheduler.EXTRA_QUICK_ALARM, true)
            }
            val quickPi = PendingIntent.getBroadcast(
                context,
                80001,
                quickIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            // 2. DirectBoot Alarm (requestCode = 1, data = null, distinct action)
            val directBootIntent = Intent("com.sysadmindoc.alarmclock.DIRECT_BOOT_ALARM_FIRE").apply {
                setPackage(context.packageName)
                putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarmId)
                putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, now + 30_000L)
            }
            val directBootPi = PendingIntent.getBroadcast(
                context,
                1,
                directBootIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            // 3. MAIN_V2 (requestCode = 80001, data = alarmclock://alarm/issue?alarmId=1&token=$tokenB)
            val mainV2Pi = alarmScheduler.createTokenizedPendingIntent(alarmId, now + 15_000L, "fire-mainv2-$tokenB", tokenB)

            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager

            try {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, now + 20_000L, quickPi)
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, now + 30_000L, directBootPi)
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, now + 15_000L, mainV2Pi)

                val lookupQuick = PendingIntent.getBroadcast(
                    context, 80001, Intent(context, AlarmReceiver::class.java),
                    PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
                )
                val lookupDirectBoot = PendingIntent.getBroadcast(
                    context, 1, Intent("com.sysadmindoc.alarmclock.DIRECT_BOOT_ALARM_FIRE").setPackage(context.packageName),
                    PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
                )
                val lookupMainV2 = alarmScheduler.lookupTokenizedPendingIntentForCancel(alarmId, tokenB)

                assertNotNull("QuickAlarm PI must exist before cancel", lookupQuick)
                assertNotNull("DirectBoot PI must exist before cancel", lookupDirectBoot)
                assertNotNull("MAIN_V2 PI must exist before cancel", lookupMainV2)

                // Cancel MAIN_V2
                am.cancel(mainV2Pi)
                mainV2Pi.cancel()

                val afterCancelMainV2 = alarmScheduler.lookupTokenizedPendingIntentForCancel(alarmId, tokenB)
                val afterCancelQuick = PendingIntent.getBroadcast(
                    context, 80001, Intent(context, AlarmReceiver::class.java),
                    PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
                )
                val afterCancelDirectBoot = PendingIntent.getBroadcast(
                    context, 1, Intent("com.sysadmindoc.alarmclock.DIRECT_BOOT_ALARM_FIRE").setPackage(context.packageName),
                    PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
                )

                assertNull("MAIN_V2 PI must be canceled", afterCancelMainV2)
                assertNotNull("QuickAlarm PI must survive MAIN_V2 cancel", afterCancelQuick)
                assertNotNull("DirectBoot PI must survive MAIN_V2 cancel", afterCancelDirectBoot)
            } finally {
                runCatching { am.cancel(quickPi); quickPi.cancel() }
                runCatching { am.cancel(directBootPi); directBootPi.cancel() }
                runCatching { am.cancel(mainV2Pi); mainV2Pi.cancel() }
            }
        }
    }

    // =========================================================================
    // D3a: SIGKILL Warm Recovery Multi-Phase Contract
    // =========================================================================

    @Test
    fun testD3a_phase1_setup() {
        runBlocking {
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val context = ApplicationProvider.getApplicationContext<Context>()
            grantNotificationAndExactAlarm(context, instrumentation)

            val entryPoint = getEntryPoint(context)
            val alarmScheduler = entryPoint.alarmScheduler()
            val repo = entryPoint.alarmRepository()
            val db = entryPoint.alarmDatabase()

            val alarmId = 9993L
            val tokenB = "d3a-token-b-static"
            val tokenC = "d3a-token-c-static"
            val now = System.currentTimeMillis()

            // 1. PREEXISTING_DATA_PROTECTED: Check pre-existing alarm definition for alarmId = 9993L
            val existingAlarm = repo.getById(alarmId)
            if (existingAlarm != null && existingAlarm.label != "D3a Test Alarm") {
                assumeFalse("PREEXISTING_DATA_PROTECTED: Pre-existing alarm $alarmId does not belong to D3a test suite", true)
            } else if (existingAlarm != null && existingAlarm.label == "D3a Test Alarm") {
                // Purge previous test run DB data cleanly
                repo.deleteById(alarmId)
            }

            // 2. FIXED_TOKEN_FAIL_FAST: Fail-fast if tokenB intent already exists to prevent re-insert collision
            val existingIntent = db.durableOperationIntentDao().getIntentByToken(tokenB)
            if (existingIntent != null) {
                assumeFalse("FIXED_TOKEN_FAIL_FAST: Pre-existing intent $tokenB present (phase=${existingIntent.phase}), halting setup to prevent re-insert collision", true)
            }

            // Save test-owned Alarm DB definition
            val testAlarm = com.sysadmindoc.alarmclock.data.model.Alarm(
                id = alarmId,
                hour = 8,
                minute = 30,
                label = "D3a Test Alarm",
                isEnabled = true
            )
            repo.save(testAlarm)

            // Insert real PHASE_IN_FLIGHT DurableOperationIntent
            val intentB = DurableOperationIntent(
                operationToken = tokenB,
                alarmId = alarmId,
                operationEpoch = now,
                incarnationId = UUID.randomUUID().toString(),
                operationKind = "CANCEL",
                expectedOwnerToken = "authority-token-d3a",
                expectedScheduleRevision = 1L,
                expectedRestoreEpoch = 1L,
                phase = DurableOperationIntent.PHASE_IN_FLIGHT,
                intentRevision = 2L,
                originalFireId = "fire-D3a-B",
                originalScheduledAt = now + 300_000L
            )
            db.durableOperationIntentDao().insertValidatedIntent(intentB)

            val piB = alarmScheduler.createTokenizedPendingIntent(alarmId, now + 300_000L, "fire-D3a-B", tokenB)
            val piC = alarmScheduler.createTokenizedPendingIntent(alarmId, now + 450_000L, "fire-D3a-C", tokenC)

            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager

            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, now + 300_000L, piB)
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, now + 450_000L, piC)

            val checkB = alarmScheduler.lookupTokenizedPendingIntentForCancel(alarmId, tokenB)
            val checkC = alarmScheduler.lookupTokenizedPendingIntentForCancel(alarmId, tokenC)

            assertNotNull("D3a phase1 piB must be armed in OS", checkB)
            assertNotNull("D3a phase1 piC must be armed in OS", checkC)
            // DO NOT cancel PIs here; left armed for host SIGKILL!
        }
    }

    @Test
    fun testD3a_phase2_recovery() {
        runBlocking {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val entryPoint = getEntryPoint(context)
            val db = entryPoint.alarmDatabase()

            val tokenB = "d3a-token-b-static"
            val persistedIntent = db.durableOperationIntentDao().getIntentByToken(tokenB)
            assertNotNull("D3a phase2: Durable IN_FLIGHT intent must be persisted in Room DB", persistedIntent)
            assertEquals("D3a phase2: Intent phase must be IN_FLIGHT", DurableOperationIntent.PHASE_IN_FLIGHT, persistedIntent!!.phase)
            // Automated recovery reconciler activation is CUTOVER_GATED under LEGACY_ONLY
        }
    }

    @Test
    fun testD3a_phase3_cleanup() {
        runBlocking {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val entryPoint = getEntryPoint(context)
            val alarmScheduler = entryPoint.alarmScheduler()
            val repo = entryPoint.alarmRepository()
            val db = entryPoint.alarmDatabase()
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager

            val alarmId = 9993L
            val tokenB = "d3a-token-b-static"
            val tokenC = "d3a-token-c-static"

            var cleanupFailures = 0
            val cleanupReceipts = mutableListOf<String>()

            // PHASE3_PI_CLEANUP: Cancel both tokenB and tokenC PendingIntents and verify post-lookup
            listOf(tokenB, tokenC).forEach { token ->
                try {
                    val piBefore = alarmScheduler.lookupTokenizedPendingIntentForCancel(alarmId, token)
                    if (piBefore != null) {
                        am.cancel(piBefore)
                        piBefore.cancel()
                    }
                    val piAfter = alarmScheduler.lookupTokenizedPendingIntentForCancel(alarmId, token)
                    if (piAfter != null) {
                        cleanupFailures++
                        cleanupReceipts.add("Residual PI present for token $token")
                    }
                } catch (e: Throwable) {
                    cleanupFailures++
                    cleanupReceipts.add("Cleanup error for token $token: ${e.message}")
                }
            }

            // DURABLE_PHASE_COMPLETED & ROWS_UPDATED_CONTRACT
            try {
                val rowsUpdated = db.durableOperationIntentDao().completeDurableIntentAtomic(tokenB, alarmId)
                val checkIntent = db.durableOperationIntentDao().getIntentByToken(tokenB)
                assertEquals("ROWS_UPDATED_CONTRACT: completeDurableIntentAtomic MUST return 1 row updated", 1, rowsUpdated)
                assertNotNull("DURABLE_PHASE_COMPLETED: Intent must exist in DB", checkIntent)
                assertEquals("DURABLE_PHASE_COMPLETED: Intent phase MUST be PHASE_COMPLETED", DurableOperationIntent.PHASE_COMPLETED, checkIntent!!.phase)
            } catch (e: Throwable) {
                cleanupFailures++
                cleanupReceipts.add("Durable intent completion exception for $tokenB: ${e.message}")
            }

            // PHASE3_DB_CLEANUP: Delete test-owned DB alarm
            try {
                repo.deleteById(alarmId)
                if (repo.getById(alarmId) != null) {
                    cleanupFailures++
                    cleanupReceipts.add("Residual DB alarm $alarmId present after deletion")
                }
            } catch (e: Throwable) {
                cleanupFailures++
                cleanupReceipts.add("DB deletion error for alarm $alarmId: ${e.message}")
            }

            if (cleanupFailures > 0) {
                throw IllegalStateException("D3a Cleanup Failed: $cleanupFailures errors: $cleanupReceipts")
            }
        }
    }

    // =========================================================================
    // D3b: am force-stop Negative Control Multi-Phase Contract
    // =========================================================================

    @Test
    fun testD3b_phase1_setup() {
        runBlocking {
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val context = ApplicationProvider.getApplicationContext<Context>()
            grantNotificationAndExactAlarm(context, instrumentation)

            val entryPoint = getEntryPoint(context)
            val alarmScheduler = entryPoint.alarmScheduler()
            val db = entryPoint.alarmDatabase()

            val alarmId = 9994L
            val tokenB = "d3b-token-b-static"
            val now = System.currentTimeMillis()

            // Insert real IN_FLIGHT IssuedOccurrence DB row
            val occurrenceB = IssuedOccurrence(
                issueToken = tokenB,
                alarmId = alarmId,
                scheduledAt = now + 300_000L,
                fireId = "fire-D3b-B",
                generationId = 1L,
                status = IssuedOccurrence.STATUS_ISSUED,
                outcome = IssuedOccurrence.OUTCOME_PENDING
            )
            db.issuedOccurrenceDao().insertOccurrence(occurrenceB)

            val piB = alarmScheduler.createTokenizedPendingIntent(alarmId, now + 300_000L, "fire-D3b-B", tokenB)
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager

            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, now + 300_000L, piB)

            val checkB = alarmScheduler.lookupTokenizedPendingIntentForCancel(alarmId, tokenB)
            assertNotNull("D3b phase1 piB must be armed prior to force-stop", checkB)
            // DO NOT cancel PIs here; left armed for host am force-stop!
        }
    }

    @Test
    fun testD3b_phase2_verify() {
        runBlocking {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val entryPoint = getEntryPoint(context)
            val alarmScheduler = entryPoint.alarmScheduler()
            val db = entryPoint.alarmDatabase()

            val tokenB = "d3b-token-b-static"

            val checkB = alarmScheduler.lookupTokenizedPendingIntentForCancel(9994L, tokenB)
            assertNull("D3b phase2: force-stop must purge all PIs from OS", checkB)

            // Strict assertion: occurrence MUST NOT be null, and outcome MUST remain PENDING (COMPLETED_SETTLEMENT == 0)
            val occurrence = db.issuedOccurrenceDao().getOccurrence(tokenB)
            assertNotNull("D3b phase2: IssuedOccurrence MUST be present in DB", occurrence)
            assertEquals("D3b phase2: Outcome must remain PENDING after force-stop purge", IssuedOccurrence.OUTCOME_PENDING, occurrence!!.outcome)
        }
    }

    @Test
    fun testD3b_phase3_cleanup() {
        runBlocking {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val entryPoint = getEntryPoint(context)
            entryPoint.alarmRepository().deleteById(9994L)
        }
    }

    // =========================================================================
    // =========================================================================
    // D4: FBE Cold Boot 2-Alarm Isolated Capability Sequence Contract
    // =========================================================================

    @Test
    fun testD4_phase1_setup() {
        runD4Phase1Setup(includeSecondAlarm = true)
    }

    @Test
    fun testD4_phase1_setup_single_alarm() {
        runD4Phase1Setup(includeSecondAlarm = false)
    }

    private fun runD4Phase1Setup(includeSecondAlarm: Boolean) {
        runBlocking {
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val context = ApplicationProvider.getApplicationContext<Context>()
            grantNotificationAndExactAlarm(context, instrumentation)

            val entryPoint = getEntryPoint(context)
            val repo = entryPoint.alarmRepository()
            val alarmScheduler = entryPoint.alarmScheduler()
            val deContext = context.createDeviceProtectedStorageContext()

            val alarmId1 = 9996L
            val alarmId2 = 9999L
            val label1 = "D4 FBE Probe 1"
            val label2 = "D4 FBE Probe 2"
            val now = System.currentTimeMillis()
            val triggerTime1 = now + 180_000L // T+3min
            val triggerTime2 = now + 300_000L // T+5min
            val sessionToken = "d4-sess-" + UUID.randomUUID().toString().take(8)
            val restoreEpoch = now
            val token1 = "d4-v2-token-$alarmId1-$sessionToken"
            val token2 = "d4-v2-token-$alarmId2-$sessionToken"

            // 0. Single-alarm fail-closed pre-check BEFORE any mutation: never auto-delete residual 9999L
            if (!includeSecondAlarm) {
                assertNoResidualSecondAlarmBeforeSingleSetup(
                    context = context,
                    deContext = deContext,
                    instrumentation = instrumentation,
                    repo = repo,
                    alarmScheduler = alarmScheduler,
                    alarmId2 = alarmId2
                )
            }

            // 1. PREEXISTING_DATA_PROTECTED: Check pre-existing alarm definitions for 9996L (& 9999L in 2-alarm mode)
            // Require proven D4 test-session ownership via DE grant before deleting any pre-existing row
            val existing1 = repo.getById(alarmId1)
            if (existing1 != null) {
                if (DirectBootAlarmCache.isCeAlarmOwnedByD4Grant(deContext, existing1, label1)) {
                    repo.deleteById(alarmId1)
                } else {
                    assumeFalse("PREEXISTING_DATA_PROTECTED: Pre-existing alarm $alarmId1 lacks proven D4 session ownership", true)
                }
            }

            if (includeSecondAlarm) {
                val existing2 = repo.getById(alarmId2)
                if (existing2 != null) {
                    if (DirectBootAlarmCache.isCeAlarmOwnedByD4Grant(deContext, existing2, label2)) {
                        repo.deleteById(alarmId2)
                    } else {
                        assumeFalse("PREEXISTING_DATA_PROTECTED: Pre-existing alarm $alarmId2 lacks proven D4 session ownership", true)
                    }
                }
            }

            // 2. V1 & Non-D4 Queue Isolation Pre-Check
            val existingV1Snapshot = DirectBootAlarmCache.read(deContext)
            if (existingV1Snapshot != null && existingV1Snapshot.triggerTime in now..(now + 35 * 60_000L)) {
                assumeFalse("PREEXISTING_V1_CONFLICT: Active V1 DirectBoot snapshot ${existingV1Snapshot.alarmId} triggers within D4 35m window", true)
            }
            val conflictingEnabled = repo.getEnabled().filter {
                it.id != alarmId1 && it.id != alarmId2 && it.nextTriggerTime in now..(now + 35 * 60_000L)
            }
            if (conflictingEnabled.isNotEmpty()) {
                assumeFalse("PREEXISTING_ENABLED_ALARM_CONFLICT: Enabled CE alarms conflict within D4 35m window", true)
            }
            val preQueueState = DirectBootAlarmCache.inspectQueueStorageState(deContext)
            if (preQueueState is QueueStorageState.Corrupt || preQueueState is QueueStorageState.UnsupportedSchema) {
                assumeFalse("PREEXISTING_QUEUE_UNVERIFIABLE: DE Queue storage is $preQueueState", true)
            }
            if (preQueueState is QueueStorageState.ValidWithItems && preQueueState.items.isNotEmpty()) {
                val preGrant = DirectBootAlarmCache.readD4IsolatedCapability(deContext)
                val hasUnownedItem = preQueueState.items.any { item ->
                    preGrant == null ||
                        preGrant.revoked ||
                        preGrant.allowedOccurrences.none { occ ->
                            occ.alarmId == item.alarmId &&
                                occ.generation == item.generation &&
                                occ.instanceToken == item.instanceToken &&
                                occ.triggerTime == item.triggerTime &&
                                occ.restoreEpoch == item.restoreEpoch &&
                                item.instanceToken.contains(preGrant.sessionToken)
                        }
                }
                if (hasUnownedItem) {
                    assumeFalse("PREEXISTING_QUEUE_PROTECTED: DE Queue contains items without proven D4 session ownership", true)
                }
            }

            // 3. Read pre-reboot BOOT_COUNT strictly
            val preBootCount = try {
                Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT)
            } catch (t: Throwable) {
                throw IllegalStateException("D4 phase1 failed: BOOT_COUNT unavailable", t)
            }
            assertTrue("D4 phase1: preBootCount must be >= 0 (was $preBootCount)", preBootCount >= 0)

            // 4. Save test-owned Room definitions for Alarm 1 (9996L) (& Alarm 2 (9999L) only if includeSecondAlarm)
            // Under LEGACY_ONLY, AlarmScheduler projection hook is SkippedLegacyOnly; repo.save only writes CE Room.
            val alarm1 = com.sysadmindoc.alarmclock.data.model.Alarm(
                id = alarmId1,
                hour = 8,
                minute = 0,
                label = label1,
                isEnabled = true,
                nextTriggerTime = triggerTime1
            )
            repo.save(alarm1)
            if (includeSecondAlarm) {
                val alarm2 = com.sysadmindoc.alarmclock.data.model.Alarm(
                    id = alarmId2,
                    hour = 8,
                    minute = 2,
                    label = label2,
                    isEnabled = true,
                    nextTriggerTime = triggerTime2
                )
                repo.save(alarm2)
            }

            // 5. Persist D4 Isolated Capability Grant targeting targetBootCount = preBootCount + 1 (TTL = 30m)
            val occ1Grant = D4IsolatedOccurrenceGrant(
                alarmId = alarmId1,
                generation = 1,
                instanceToken = token1,
                triggerTime = triggerTime1,
                restoreEpoch = restoreEpoch,
                admitted = false
            )
            val occ2Grant = D4IsolatedOccurrenceGrant(
                alarmId = alarmId2,
                generation = 1,
                instanceToken = token2,
                triggerTime = triggerTime2,
                restoreEpoch = restoreEpoch,
                admitted = false
            )
            val grant = D4IsolatedCapabilityGrant(
                schemaVersion = 1,
                testSuiteTag = "D4_REAL_OS_FBE",
                sessionToken = sessionToken,
                issuedAtEpochMs = now,
                expiryEpochMs = now + 30 * 60_000L,
                targetBootCount = preBootCount + 1,
                allowedOccurrences = buildList {
                    add(occ1Grant)
                    if (includeSecondAlarm) add(occ2Grant)
                },
                revoked = false
            )
            assertTrue(
                "D4 phase1: writeD4IsolatedCapability must succeed",
                DirectBootAlarmCache.writeD4IsolatedCapability(deContext, grant)
            )

            // 6. Write DE Queue directly (DO NOT call saveIfEarlier or DirectBootRegistrationReconciler.reconcile pre-reboot)
            val queueItem1 = DirectBootQueueItem(
                kind = DirectBootQueueItem.KIND_NORMAL,
                alarmId = alarmId1,
                triggerTime = triggerTime1,
                generation = 1,
                instanceToken = token1,
                restoreEpoch = restoreEpoch,
                timeLabel = "08:00"
            )
            val queueItem2Template = DirectBootQueueItem(
                kind = DirectBootQueueItem.KIND_NORMAL,
                alarmId = alarmId2,
                triggerTime = triggerTime2,
                generation = 1,
                instanceToken = token2,
                restoreEpoch = restoreEpoch,
                timeLabel = "08:02"
            )
            val queueItemsToWrite = buildList {
                add(queueItem1)
                if (includeSecondAlarm) add(queueItem2Template)
            }
            assertTrue(
                "D4 phase1: writeQueue must succeed",
                DirectBootAlarmCache.writeQueue(deContext, queueItemsToWrite, now = now)
            )

            // 7. Verify zero V1 PI, zero V1 D4 scalar snapshot, and zero pre-reboot V2 PI
            assertNull("D4 phase1: zero V1 PI may be pre-armed", alarmScheduler.lookupTokenizedPendingIntentForCancel(alarmId1, token1))
            if (includeSecondAlarm) {
                assertNull("D4 phase1: zero V1 PI may be pre-armed", alarmScheduler.lookupTokenizedPendingIntentForCancel(alarmId2, token2))
            }
            val postV1Snapshot = DirectBootAlarmCache.read(deContext)
            assertFalse(
                "D4 phase1: V1 scalar snapshot must NOT be written for D4 alarms",
                postV1Snapshot != null && (postV1Snapshot.alarmId == alarmId1 || postV1Snapshot.alarmId == alarmId2)
            )
            val id1 = DirectBootV2NormalIntentIdentity.fromQueueItem(queueItem1)
            val id2 = DirectBootV2NormalIntentIdentity.fromQueueItem(queueItem2Template)
            assertNull("D4 phase1: zero pre-reboot V2 PI for 9996L", id1.lookupPendingIntentForCancel(context))
            assertNull("D4 phase1: zero pre-reboot V2 PI for 9999L", id2.lookupPendingIntentForCancel(context))

            if (!includeSecondAlarm) {
                val persistedGrant = DirectBootAlarmCache.readD4IsolatedCapability(deContext)
                assertNotNull("Single-alarm setup: D4 grant must exist", persistedGrant)
                assertEquals(
                    "Single-alarm setup: D4 grant must contain 9996L only",
                    listOf(alarmId1),
                    persistedGrant!!.allowedOccurrences.map { it.alarmId }
                )
                val postQueue = DirectBootAlarmCache.inspectQueueStorageState(deContext)
                assertTrue("Single-alarm setup: DE Queue must be ValidWithItems", postQueue is QueueStorageState.ValidWithItems)
                val queuedItems = (postQueue as QueueStorageState.ValidWithItems).items
                assertTrue("Single-alarm setup: DE Queue must contain 9996L", queuedItems.any { it.alarmId == alarmId1 })
                assertTrue("Single-alarm setup: DE Queue must exclude 9999L", queuedItems.none { it.alarmId == alarmId2 })
                assertNull("Single-alarm setup: 9999L CE row must remain absent", repo.getById(alarmId2))
                assertNull("Single-alarm setup: canonical V1 PI for 9999L must be absent", lookupCanonicalV1AlarmReceiverPendingIntent(context, alarmId2))
                assertNull("Single-alarm setup: tokenized V1 PI for 9999L must be absent", alarmScheduler.lookupTokenizedPendingIntentForCancel(alarmId2, token2))
            }
        }
    }

    private suspend fun assertNoResidualSecondAlarmBeforeSingleSetup(
        context: Context,
        deContext: Context,
        instrumentation: Instrumentation,
        repo: AlarmRepository,
        alarmScheduler: AlarmScheduler,
        alarmId2: Long
    ) {
        check(repo.getById(alarmId2) == null) {
            "SINGLE_ALARM_RESIDUAL_9999L_CE_ROW: Pre-existing CE row for $alarmId2 found; refusing silent deletion"
        }
        check(lookupCanonicalV1AlarmReceiverPendingIntent(context, alarmId2) == null) {
            "SINGLE_ALARM_RESIDUAL_9999L_V1_PI: Pre-existing canonical V1 PI for $alarmId2 found"
        }
        val v1Snapshot = DirectBootAlarmCache.read(deContext)
        check(v1Snapshot?.alarmId != alarmId2) {
            "SINGLE_ALARM_RESIDUAL_9999L_V1_SNAPSHOT: Pre-existing V1 scalar snapshot for $alarmId2 found"
        }

        when (val qState = DirectBootAlarmCache.inspectQueueStorageState(deContext)) {
            is QueueStorageState.Corrupt,
            is QueueStorageState.UnsupportedSchema -> {
                throw IllegalStateException("SINGLE_ALARM_UNVERIFIABLE_DE_QUEUE: $qState")
            }
            is QueueStorageState.ValidWithItems -> {
                check(qState.items.none { it.alarmId == alarmId2 }) {
                    "SINGLE_ALARM_RESIDUAL_9999L_DE_QUEUE: DE Queue contains residual $alarmId2 item"
                }
            }
            is QueueStorageState.Absent,
            is QueueStorageState.ValidEmpty -> Unit
        }

        val priorGrant = DirectBootAlarmCache.readD4IsolatedCapability(deContext)
        if (priorGrant != null) {
            if (!priorGrant.revoked) {
                check(priorGrant.allowedOccurrences.none { it.alarmId == alarmId2 }) {
                    "SINGLE_ALARM_RESIDUAL_9999L_GRANT: Active unrevoked D4 grant still authorizes $alarmId2"
                }
            }
            for (occ in priorGrant.allowedOccurrences.filter { it.alarmId == alarmId2 }) {
                val priorV2 = DirectBootV2NormalIntentIdentity(
                    alarmId = occ.alarmId,
                    generation = occ.generation,
                    instanceToken = occ.instanceToken,
                    triggerTime = occ.triggerTime,
                    restoreEpoch = occ.restoreEpoch
                )
                check(priorV2.lookupPendingIntentForCancel(context) == null) {
                    "SINGLE_ALARM_RESIDUAL_9999L_V2_PI: Active V2 PI for $alarmId2 found"
                }
                check(alarmScheduler.lookupTokenizedPendingIntentForCancel(alarmId2, occ.instanceToken) == null) {
                    "SINGLE_ALARM_RESIDUAL_9999L_TOKENIZED_V1_PI: Active tokenized V1 PI for $alarmId2 found"
                }
            }
        }

        when (val ledgerState = DirectBootDeliveryLedger.inspectStorageState(deContext)) {
            is LedgerStorageState.Corrupt,
            is LedgerStorageState.UnsupportedSchema -> {
                throw IllegalStateException("SINGLE_ALARM_UNVERIFIABLE_LEDGER: $ledgerState")
            }
            is LedgerStorageState.ValidWithRecords -> {
                check(ledgerState.records.none { it.alarmId == alarmId2 }) {
                    "SINGLE_ALARM_RESIDUAL_9999L_DELIVERY_LEDGER: Unacknowledged delivery ledger record for $alarmId2 found"
                }
            }
            is LedgerStorageState.Absent,
            is LedgerStorageState.ValidEmpty -> Unit
        }

        when (val takeoverState = DirectBootCeTakeoverStore.inspectStorageState(context)) {
            is CeTakeoverStorageState.CeLocked,
            is CeTakeoverStorageState.CeContextRejected,
            is CeTakeoverStorageState.Corrupt,
            is CeTakeoverStorageState.UnsupportedSchema -> {
                throw IllegalStateException("SINGLE_ALARM_UNVERIFIABLE_CE_TAKEOVER: $takeoverState")
            }
            is CeTakeoverStorageState.ValidWithRecords -> {
                check(takeoverState.records.none { it.alarmId == alarmId2 }) {
                    "SINGLE_ALARM_RESIDUAL_9999L_CE_TAKEOVER: Unconsumed CE takeover record for $alarmId2 found"
                }
            }
            is CeTakeoverStorageState.Absent,
            is CeTakeoverStorageState.ValidEmpty -> Unit
        }

        assertNoD4OsAlarmPresent(
            instrumentation = instrumentation,
            packageName = context.packageName,
            alarmIds = setOf(alarmId2),
            failurePrefix = "SINGLE_ALARM_RESIDUAL_9999L_OS_ALARM"
        )
    }

    private fun assertNoD4OsAlarmPresent(
        instrumentation: Instrumentation,
        packageName: String,
        alarmIds: Set<Long>,
        failurePrefix: String
    ) {
        val dumpsys = executeShellOutput(instrumentation, "dumpsys alarm")
        val offendingLines = dumpsys.lineSequence().filter { line ->
            val mentionsPkgOrScheme = line.contains(packageName) || line.contains("acx-directboot://")
            mentionsPkgOrScheme && alarmIds.any { id ->
                line.contains("acx-directboot://normal/alarm/$id/") ||
                    line.contains("acx-directboot://show-normal/alarm/$id/")
            }
        }.toList()
        check(offendingLines.isEmpty()) {
            "$failurePrefix: OS AlarmManager still contains D4 entry: ${offendingLines.joinToString("; ")}"
        }
    }

    @Test
    fun testD4_phase2_locked_verify() {
        runBlocking {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val userManager = context.getSystemService(UserManager::class.java)
            val isUnlocked = userManager?.isUserUnlocked ?: true

            assertTrue(
                "D4 Phase 2 MUST be executed when device is locked in DirectBoot state (isUserUnlocked == false)",
                !isUnlocked
            )

            val deContext = context.createDeviceProtectedStorageContext()
            val grant = DirectBootAlarmCache.readD4IsolatedCapability(deContext)
            assertNotNull("D4 Phase 2: D4 isolated capability grant must exist in DE storage", grant)
            assertFalse("D4 Phase 2: D4 grant must not be revoked", grant!!.revoked)

            val currentBootCount = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT)
            assertEquals("D4 Phase 2: currentBootCount must match grant.targetBootCount", grant.targetBootCount, currentBootCount)

            // Verify DE domain health during DirectBoot locked state
            val queueState = DirectBootAlarmCache.inspectQueueStorageState(deContext)
            assertTrue("D4 Phase 2: DE Queue state must not be corrupt/unsupported ($queueState)", queueState !is QueueStorageState.Corrupt && queueState !is QueueStorageState.UnsupportedSchema)
            val ledgerState = DirectBootDeliveryLedger.inspectStorageState(deContext)
            assertTrue("D4 Phase 2: DE DeliveryLedger must not be corrupt/unsupported ($ledgerState)", ledgerState !is LedgerStorageState.Corrupt && ledgerState !is LedgerStorageState.UnsupportedSchema)
            val witnessState = DirectBootFiredWitnessLedger.readWitnesses(deContext)
            assertTrue("D4 Phase 2: DE FiredWitnessLedger must not be corrupt/unsupported ($witnessState)", witnessState !is WitnessLedgerState.Corrupt && witnessState !is WitnessLedgerState.UnsupportedSchema)
            val ownerState = DirectBootDurableOwnerStore.read(deContext)
            assertTrue("D4 Phase 2: DE DurableOwner must not be corrupt/unsupported ($ownerState)", ownerState !is OwnerReadResult.Corrupt && ownerState !is OwnerReadResult.UnsupportedSchema)

            // DirectBoot locked CE verification: CE-backed Room DB read query MUST fail with IllegalStateException
            var ceAccessed = false
            try {
                val entryPoint = getEntryPoint(context)
                val repo = entryPoint.alarmRepository()
                repo.getById(9996L)
                ceAccessed = true
            } catch (e: IllegalStateException) {
                // Expected: CE Room DB query inaccessible under DirectBoot
            } catch (e: Throwable) {
                if (e !is IllegalStateException && e.cause !is IllegalStateException) {
                    throw IllegalStateException("D4 Locked Verify: Unexpected non-CE exception during query", e)
                }
            }
            assertFalse("CE Room DB query MUST NOT succeed during DirectBoot locked state", ceAccessed)
        }
    }

    @Test
    fun testD4_phase3_unlocked_verify() {
        runD4Phase3UnlockedVerify(expectSecondAlarm = true)
    }

    @Test
    fun testD4_phase3_unlocked_verify_single_alarm() {
        runD4Phase3UnlockedVerify(expectSecondAlarm = false)
    }

    private fun runD4Phase3UnlockedVerify(expectSecondAlarm: Boolean) {
        runBlocking {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val userManager = context.getSystemService(UserManager::class.java)
            val isUnlocked = userManager?.isUserUnlocked ?: true

            assertTrue("D4 phase3: User must be unlocked", isUnlocked)

            val deContext = context.createDeviceProtectedStorageContext()
            val grant = DirectBootAlarmCache.readD4IsolatedCapability(deContext)
            assertNotNull("D4 phase3: D4 grant must exist for sessionToken/restoreEpoch correlation", grant)
            val occ1 = grant!!.allowedOccurrences.first { it.alarmId == 9996L }
            val occ2 = if (expectSecondAlarm) {
                grant.allowedOccurrences.first { it.alarmId == 9999L }
            } else {
                assertEquals(
                    "D4 phase3 single-alarm: D4 grant must contain 9996L only",
                    listOf(9996L),
                    grant.allowedOccurrences.map { it.alarmId }
                )
                null
            }

            val entryPoint = getEntryPoint(context)
            val repo = entryPoint.alarmRepository()
            val db = entryPoint.alarmDatabase()
            val receiptDao = db.directBootOccurrenceReceiptDao()

            assertNotNull("D4 phase3: Alarm 1 (9996L) must be recovered in CE DB after unlock", repo.getById(9996L))
            if (expectSecondAlarm) {
                assertNotNull("D4 phase3: Alarm 2 (9999L) must be recovered in CE DB after unlock", repo.getById(9999L))
            } else {
                assertNull("D4 phase3 single-alarm: Alarm 2 (9999L) CE row must remain absent", repo.getById(9999L))
                assertNull(
                    "D4 phase3 single-alarm: Alarm 2 (9999L) V1 PI must remain absent",
                    lookupCanonicalV1AlarmReceiverPendingIntent(context, 9999L)
                )
                val qState = DirectBootAlarmCache.inspectQueueStorageState(deContext)
                assertTrue(
                    "D4 phase3 single-alarm: DE Queue must not be corrupt/unsupported ($qState)",
                    qState !is QueueStorageState.Corrupt && qState !is QueueStorageState.UnsupportedSchema
                )
                if (qState is QueueStorageState.ValidWithItems) {
                    assertTrue(
                        "D4 phase3 single-alarm: DE Queue must contain zero 9999L items",
                        qState.items.none { it.alarmId == 9999L }
                    )
                }
                assertTrue(
                    "D4 phase3 single-alarm: zero Room 38 receipt allowed for 9999L in this session",
                    receiptDao.findByAlarmId(9999L).none {
                        it.restoreEpoch == occ1.restoreEpoch || it.instanceToken.contains(grant.sessionToken)
                    }
                )
            }

            // Wait boundedly for unlock handoff/consumer retirement into Room 38 receipts
            var receipt1 = receiptDao.findByAlarmId(9996L).firstOrNull {
                it.instanceToken == occ1.instanceToken &&
                    it.restoreEpoch == occ1.restoreEpoch &&
                    it.consumerOutcome == "CONSUMED_DELIVERED"
            }
            var receipt2 = if (occ2 != null) {
                receiptDao.findByAlarmId(9999L).firstOrNull {
                    it.instanceToken == occ2.instanceToken &&
                        it.restoreEpoch == occ2.restoreEpoch &&
                        it.consumerOutcome == "CONSUMED_DELIVERED"
                }
            } else {
                null
            }
            val deadlineMs = System.currentTimeMillis() + 15_000L
            while ((receipt1 == null || (occ2 != null && receipt2 == null)) && System.currentTimeMillis() < deadlineMs) {
                delay(250L)
                if (receipt1 == null) {
                    receipt1 = receiptDao.findByAlarmId(9996L).firstOrNull {
                        it.instanceToken == occ1.instanceToken &&
                            it.restoreEpoch == occ1.restoreEpoch &&
                            it.consumerOutcome == "CONSUMED_DELIVERED"
                    }
                }
                if (occ2 != null && receipt2 == null) {
                    receipt2 = receiptDao.findByAlarmId(9999L).firstOrNull {
                        it.instanceToken == occ2.instanceToken &&
                            it.restoreEpoch == occ2.restoreEpoch &&
                            it.consumerOutcome == "CONSUMED_DELIVERED"
                    }
                }
            }
            assertNotNull("D4 phase3: Room 38 CONSUMED_DELIVERED receipt required for Alarm 9996L", receipt1)
            if (expectSecondAlarm) {
                assertNotNull("D4 phase3: Room 38 CONSUMED_DELIVERED receipt required for Alarm 9999L", receipt2)
            }
        }
    }

    private data class D4TargetSpec(
        val alarmId: Long,
        val expectedHour: Int,
        val expectedMinute: Int,
        val expectedLabel: String
    )

    private data class D4VerifiedTargetPlan(
        val spec: D4TargetSpec,
        val occurrence: D4IsolatedOccurrenceGrant,
        val receipt: DirectBootOccurrenceReceipt,
        val expectedCeAlarm: Alarm?
    )

    private data class D4AbortTargetPlan(
        val spec: D4TargetSpec,
        val occurrence: D4IsolatedOccurrenceGrant,
        val expectedCeAlarm: Alarm?
    )

    private fun buildD4TargetSpecs(): List<D4TargetSpec> = listOf(
        D4TargetSpec(9996L, 8, 0, "D4 FBE Probe 1"),
        D4TargetSpec(9999L, 8, 2, "D4 FBE Probe 2")
    )

    private fun isD4GrantStructurallyValid(
        grant: D4IsolatedCapabilityGrant,
        targetIds: Set<Long>
    ): Boolean {
        return grant.schemaVersion == 1 &&
            grant.testSuiteTag == "D4_REAL_OS_FBE" &&
            !grant.revoked &&
            grant.sessionToken.isNotBlank() &&
            grant.targetBootCount >= 0 &&
            grant.issuedAtEpochMs > 0L &&
            grant.expiryEpochMs > grant.issuedAtEpochMs &&
            (grant.expiryEpochMs - grant.issuedAtEpochMs) <= 30L * 60_000L &&
            grant.allowedOccurrences.isNotEmpty() &&
            grant.allowedOccurrences.all { it.alarmId in targetIds }
    }

    private fun isCeAlarmOwnedOrValidRollover(
        deContext: Context,
        spec: D4TargetSpec,
        occ: D4IsolatedOccurrenceGrant,
        existingCe: Alarm,
        calculator: NextAlarmCalculator,
        nowMs: Long
    ): Boolean {
        val identityMatch =
            !existingCe.isQuickAlarm &&
                existingCe.id == spec.alarmId &&
                existingCe.label == spec.expectedLabel &&
                existingCe.hour == spec.expectedHour &&
                existingCe.minute == spec.expectedMinute &&
                existingCe.generation == occ.generation
        val triggerMatch = if (existingCe.nextTriggerTime == occ.triggerTime) {
            DirectBootAlarmCache.isCeAlarmOwnedByD4Grant(deContext, existingCe, spec.expectedLabel)
        } else {
            isValidD4RolloverTrigger(
                alarm = existingCe,
                occ = occ,
                expectedHour = spec.expectedHour,
                expectedMinute = spec.expectedMinute,
                calculator = calculator,
                nowMs = nowMs
            )
        }
        return identityMatch && triggerMatch
    }

    private fun lookupCanonicalV1AlarmReceiverPendingIntent(
        context: Context,
        alarmId: Long
    ): PendingIntent? {
        val intent = Intent(context, AlarmReceiver::class.java).apply {
            action = "com.sysadmindoc.alarmclock.ALARM_FIRE"
        }
        return PendingIntent.getBroadcast(
            context,
            alarmId.toInt(),
            intent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun isValidD4RolloverTrigger(
        alarm: Alarm,
        occ: D4IsolatedOccurrenceGrant,
        expectedHour: Int,
        expectedMinute: Int,
        calculator: NextAlarmCalculator,
        nowMs: Long
    ): Boolean {
        if (!alarm.isEnabled) return false
        if (alarm.nextTriggerTime <= occ.triggerTime) return false
        if ((alarm.nextTriggerTime - occ.triggerTime) > 7L * 24L * 60L * 60L * 1000L) return false
        val scheduleZone = alarm.schedulingZone(ZoneId.systemDefault())
        val triggerZdt = ZonedDateTime.ofInstant(Instant.ofEpochMilli(alarm.nextTriggerTime), scheduleZone)
        if (triggerZdt.hour != expectedHour ||
            triggerZdt.minute != expectedMinute ||
            triggerZdt.second != 0 ||
            triggerZdt.nano != 0
        ) {
            return false
        }
        val firstRollover = calculator.calculate(
            alarm,
            ZonedDateTime.ofInstant(Instant.ofEpochMilli(occ.triggerTime), scheduleZone)
        )
        val latestRollover = calculator.calculate(
            alarm,
            ZonedDateTime.ofInstant(Instant.ofEpochMilli(maxOf(nowMs, occ.triggerTime)), scheduleZone)
        )
        return firstRollover > occ.triggerTime &&
            latestRollover >= firstRollover &&
            alarm.nextTriggerTime in firstRollover..latestRollover
    }

    @Test
    fun testD4_phase4_cleanup() {
        runBlocking {
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val context = ApplicationProvider.getApplicationContext<Context>()
            val entryPoint = getEntryPoint(context)
            val repo = entryPoint.alarmRepository()
            val db = entryPoint.alarmDatabase()
            val receiptDao = db.directBootOccurrenceReceiptDao()
            val alarmScheduler = entryPoint.alarmScheduler()
            val nextAlarmCalculator = entryPoint.nextAlarmCalculator()
            val nextAlarmNotifier = entryPoint.nextAlarmNotifier()
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val nm = context.getSystemService(NotificationManager::class.java)
            val deContext = context.createDeviceProtectedStorageContext()

            val targetSpecs = buildD4TargetSpecs()
            val targetIds = targetSpecs.map { it.alarmId }.toSet()
            val preReceiptsByAlarmId = targetIds.associateWith { id -> receiptDao.findByAlarmId(id) }

            var cleanupFailures = 0
            val cleanupReceipts = mutableListOf<String>()

            // Stage 1: Exact V2 PendingIntent cancellation from active D4 grant occurrences.
            // Fail-closed: any PI cancellation error or residual PI halts all later destructive stages and preserves Grant.
            val grant = DirectBootAlarmCache.readD4IsolatedCapability(deContext)
            var stage1Ok = true
            if (grant != null && !grant.revoked) {
                for (occ in grant.allowedOccurrences) {
                    try {
                        val identity = DirectBootV2NormalIntentIdentity(
                            alarmId = occ.alarmId,
                            generation = occ.generation,
                            instanceToken = occ.instanceToken,
                            triggerTime = occ.triggerTime,
                            restoreEpoch = occ.restoreEpoch
                        )
                        val piBefore = identity.lookupPendingIntentForCancel(context)
                        if (piBefore != null) {
                            am.cancel(piBefore)
                            piBefore.cancel()
                        }
                        val piAfter = identity.lookupPendingIntentForCancel(context)
                        if (piAfter != null) {
                            cleanupFailures++
                            cleanupReceipts.add("Residual V2 PI present for alarm ${occ.alarmId}")
                            stage1Ok = false
                            break
                        }
                    } catch (e: Throwable) {
                        cleanupFailures++
                        cleanupReceipts.add("Cleanup V2 PI error for alarm ${occ.alarmId}: ${e.message}")
                        stage1Ok = false
                        break
                    }
                }
            }

            // Stage 2: Exact 7-field removal of D4 items from DE Queue (never alarmId-only, clear(), or clearQueue()).
            // Gated on Stage 1 success; Blocked / PersistenceFailed / Throwable halts Stage 3 and Stage 4.
            var stage2Ok = false
            if (stage1Ok && cleanupFailures == 0) {
                try {
                    when (val exactCleanup = DirectBootAlarmCache.removeD4QueueItemsExact(deContext)) {
                        is D4ExactCleanupResult.Removed,
                        is D4ExactCleanupResult.NothingToRemove -> {
                            stage2Ok = true
                        }
                        is D4ExactCleanupResult.Blocked -> {
                            cleanupFailures++
                            cleanupReceipts.add("DE Queue exact cleanup BLOCKED: ${exactCleanup.reason}")
                        }
                        is D4ExactCleanupResult.PersistenceFailed -> {
                            cleanupFailures++
                            cleanupReceipts.add("DE Queue exact cleanup failed: ${exactCleanup.reason}")
                        }
                    }
                } catch (e: Throwable) {
                    cleanupFailures++
                    cleanupReceipts.add("DE Queue exact removal error: ${e.message}")
                }
            }

            // Stage 3 (Stage 3a Ownership Proof -> Stage 3b V1 PI Cancel -> Stage 3c CE Delete -> Stage 3d Target-Scoped DE V1 & OS Residual PI Cleanup)
            // Serialized with AlarmScheduler/BootRescheduleWorker via ScheduleAuthorityOwner.withAuthenticatedRecoveryGate.
            var stage3Ok = false
            val verifiedPlans = mutableListOf<D4VerifiedTargetPlan>()
            if (stage1Ok && stage2Ok && cleanupFailures == 0) {
                ScheduleAuthorityOwner.withAuthenticatedRecoveryGate(
                    context = context,
                    onBlocked = {
                        cleanupFailures++
                        cleanupReceipts.add("BLOCKED: ScheduleAuthorityOwner recovery gate blocked Stage 3")
                    }
                ) {
                    val nowMs = System.currentTimeMillis()
                    val liveGrant = DirectBootAlarmCache.readD4IsolatedCapability(deContext)
                    if (liveGrant == null || liveGrant.revoked) {
                        val lingeringDeV1 = shouldClearDeV1ScalarForTargets(
                            DirectBootAlarmCache.read(deContext)?.alarmId,
                            targetIds
                        )
                        val lingeringTargetPis = if (liveGrant != null) {
                            liveGrant.allowedOccurrences.flatMap { occ ->
                                collectRemainingTargetPendingIntents(
                                    context = context,
                                    alarmScheduler = alarmScheduler,
                                    occ = occ,
                                    additionalTriggerTimes = emptySet()
                                )
                            }
                        } else {
                            targetSpecs.flatMap { spec ->
                                if (lookupTargetShowIntentPendingIntent(context, spec.alarmId) != null) {
                                    listOf("showIntent(rc=${spec.alarmId.toInt()})")
                                } else {
                                    emptyList()
                                }
                            }
                        }
                        val hasLingeringArtifacts = targetSpecs.any { spec ->
                            repo.getById(spec.alarmId) != null ||
                                lookupCanonicalV1AlarmReceiverPendingIntent(context, spec.alarmId) != null
                        } || lingeringDeV1 || lingeringTargetPis.isNotEmpty()
                        if (hasLingeringArtifacts) {
                            cleanupFailures++
                            cleanupReceipts.add(
                                "BLOCKED: D4 grant missing or revoked while CE/V1/DE/PI D4 artifacts still exist (deV1=$lingeringDeV1, pis=$lingeringTargetPis)"
                            )
                        } else {
                            stage3Ok = true
                        }
                        return@withAuthenticatedRecoveryGate
                    }

                    // Stage 3a: Validate Grant + ALL target Occurrences + Room 38 Receipts (occurrence-scoped) + CE Ownership/Rollover BEFORE any mutation.
                    var proofFailed = false

                    val grantStructuralValid = isD4GrantStructurallyValid(liveGrant, targetIds)

                    if (!grantStructuralValid) {
                        cleanupFailures++
                        cleanupReceipts.add("BLOCKED: D4 grant failed structural validation")
                        proofFailed = true
                    }

                    if (!proofFailed) {
                        for (spec in targetSpecs) {
                            try {
                                val matchingOccs = liveGrant.allowedOccurrences.filter { it.alarmId == spec.alarmId }
                                if (matchingOccs.size > 1) {
                                    cleanupFailures++
                                    cleanupReceipts.add("BLOCKED: Multiple Grant occurrences for alarm ${spec.alarmId}")
                                    proofFailed = true
                                    break
                                }
                                val existingCe = repo.getById(spec.alarmId)
                                val existingV1Pi = lookupCanonicalV1AlarmReceiverPendingIntent(context, spec.alarmId)
                                if (matchingOccs.isEmpty()) {
                                    if (existingCe != null || existingV1Pi != null) {
                                        cleanupFailures++
                                        cleanupReceipts.add("BLOCKED: D4 target ${spec.alarmId} has artifacts outside active Grant")
                                        proofFailed = true
                                        break
                                    }
                                    continue
                                }

                                val occ = matchingOccs.single()
                                val expectedToken = "d4-v2-token-${spec.alarmId}-${liveGrant.sessionToken}"
                                val occValid =
                                    occ.generation >= 1 &&
                                        occ.triggerTime > 0L &&
                                        occ.restoreEpoch > 0L &&
                                        occ.instanceToken == expectedToken &&
                                        occ.triggerTime in liveGrant.issuedAtEpochMs..liveGrant.expiryEpochMs
                                if (!occValid) {
                                    cleanupFailures++
                                    cleanupReceipts.add("BLOCKED: D4 occurrence identity/window invalid for ${spec.alarmId}")
                                    proofFailed = true
                                    break
                                }

                                // Rules 9-11: Occurrence-scoped unique Room 38 CONSUMED_DELIVERED receipt (exact occurrenceKey + 5-tuple; preserves past audit receipts)
                                val receiptsForAlarm = receiptDao.findByAlarmId(spec.alarmId)
                                val expectedKey = computeD4OccurrenceKey(occ)
                                val receiptByKey = receiptDao.findByOccurrenceKey(expectedKey)
                                val receipt = findUniqueDeliveredReceiptForD4Occurrence(
                                    receiptsForAlarm = receiptsForAlarm,
                                    receiptByPrimaryKey = receiptByKey,
                                    occ = occ,
                                    issuedAtEpochMs = liveGrant.issuedAtEpochMs,
                                    expiryEpochMs = liveGrant.expiryEpochMs
                                )
                                if (receipt == null) {
                                    val colliding = findReceiptsCollidingWithD4Occurrence(receiptsForAlarm, occ)
                                    cleanupFailures++
                                    cleanupReceipts.add(
                                        "BLOCKED: Expected unique exact Room 38 CONSUMED_DELIVERED receipt for occurrenceKey=$expectedKey " +
                                            "(alarm=${spec.alarmId}, totalForAlarm=${receiptsForAlarm.size}, colliding=${colliding.size})"
                                    )
                                    proofFailed = true
                                    break
                                }

                                // Rule 14: Expired Grant requires delivery-admission evidence (occ.admitted == true) + valid Room 38 receipt
                                if (nowMs > liveGrant.expiryEpochMs && !occ.admitted) {
                                    cleanupFailures++
                                    cleanupReceipts.add("BLOCKED: Expired D4 grant lacks delivery admission proof for ${spec.alarmId}")
                                    proofFailed = true
                                    break
                                }

                                // Rules 12-13: Validate CE Alarm identity + exact trigger OR proven BootRescheduleWorker rollover
                                if (existingCe != null) {
                                    if (!isCeAlarmOwnedOrValidRollover(deContext, spec, occ, existingCe, nextAlarmCalculator, nowMs)) {
                                        cleanupFailures++
                                        cleanupReceipts.add("BLOCKED: Refused CE/V1 cleanup for alarm ${spec.alarmId} due to identity/trigger mismatch")
                                        proofFailed = true
                                        break
                                    }
                                }

                                verifiedPlans.add(D4VerifiedTargetPlan(spec, occ, receipt, existingCe))
                            } catch (e: Throwable) {
                                cleanupFailures++
                                cleanupReceipts.add("Stage 3a error for alarm ${spec.alarmId}: ${e.message}")
                                proofFailed = true
                                break
                            }
                        }
                    }

                    // Stage 3b: Pre-3b TOCTOU Re-Check (same occurrence-scoped receipt matcher) + Exact Canonical V1 PI Cancellation
                    var stage3bOk = false
                    if (!proofFailed && cleanupFailures == 0) {
                        var v1Failed = false
                        for (plan in verifiedPlans) {
                            try {
                                val currentGrant = DirectBootAlarmCache.readD4IsolatedCapability(deContext)
                                val currentReceiptsForAlarm = receiptDao.findByAlarmId(plan.spec.alarmId)
                                val currentReceiptByKey = receiptDao.findByOccurrenceKey(plan.receipt.occurrenceKey)
                                val currentCe = repo.getById(plan.spec.alarmId)
                                val unchangedBefore3b =
                                    currentGrant == liveGrant &&
                                        verifyD4OccurrenceReceiptToctouUnchanged(
                                            receiptsForAlarm = currentReceiptsForAlarm,
                                            receiptByPrimaryKey = currentReceiptByKey,
                                            occ = plan.occurrence,
                                            expectedReceipt = plan.receipt
                                        ) &&
                                        currentCe == plan.expectedCeAlarm
                                if (!unchangedBefore3b) {
                                    cleanupFailures++
                                    cleanupReceipts.add("TOCTOU_PRE_3B_STATE_CHANGED:${plan.spec.alarmId}")
                                    v1Failed = true
                                    break
                                }

                                if (!alarmScheduler.applyRawOsCancel(plan.spec.alarmId)) {
                                    cleanupFailures++
                                    cleanupReceipts.add("Stage 3b: applyRawOsCancel returned false for ${plan.spec.alarmId}")
                                    v1Failed = true
                                    break
                                }
                                if (lookupCanonicalV1AlarmReceiverPendingIntent(context, plan.spec.alarmId) != null) {
                                    cleanupFailures++
                                    cleanupReceipts.add("Stage 3b: Residual V1 PI present for ${plan.spec.alarmId}")
                                    v1Failed = true
                                    break
                                }
                            } catch (e: Throwable) {
                                cleanupFailures++
                                cleanupReceipts.add("Stage 3b error for ${plan.spec.alarmId}: ${e.message}")
                                v1Failed = true
                                break
                            }
                        }
                        if (!v1Failed && cleanupFailures == 0) {
                            stage3bOk = true
                        }
                    }

                    // Stage 3c: Pre-3c Grant Re-Check + Atomic SQLite Transaction CE Re-Verify & Delete (same occurrence-scoped receipt matcher)
                    var stage3cOk = false
                    if (stage3bOk && cleanupFailures == 0) {
                        var ceFailed = false
                        for (plan in verifiedPlans) {
                            try {
                                val currentGrant = DirectBootAlarmCache.readD4IsolatedCapability(deContext)
                                if (currentGrant != liveGrant) {
                                    cleanupFailures++
                                    cleanupReceipts.add("TOCTOU_PRE_3C_GRANT_CHANGED:${plan.spec.alarmId}")
                                    ceFailed = true
                                    break
                                }

                                val expectedExisting = plan.expectedCeAlarm
                                if (expectedExisting != null) {
                                    db.withTransaction {
                                        val txCe = repo.getById(plan.spec.alarmId)
                                        val txReceiptsForAlarm = receiptDao.findByAlarmId(plan.spec.alarmId)
                                        val txReceiptByKey = receiptDao.findByOccurrenceKey(plan.receipt.occurrenceKey)
                                        val txReceiptValid = verifyD4OccurrenceReceiptToctouUnchanged(
                                            receiptsForAlarm = txReceiptsForAlarm,
                                            receiptByPrimaryKey = txReceiptByKey,
                                            occ = plan.occurrence,
                                            expectedReceipt = plan.receipt
                                        )
                                        if (txCe != expectedExisting || !txReceiptValid) {
                                            throw IllegalStateException("TOCTOU_IN_TX_STATE_CHANGED:${plan.spec.alarmId}")
                                        }
                                        repo.deleteById(plan.spec.alarmId)
                                        if (repo.getById(plan.spec.alarmId) != null) {
                                            throw IllegalStateException("Residual DB alarm ${plan.spec.alarmId} present after deletion")
                                        }
                                    }
                                }
                            } catch (e: Throwable) {
                                cleanupFailures++
                                cleanupReceipts.add("Stage 3c error for alarm ${plan.spec.alarmId}: ${e.message}")
                                ceFailed = true
                                break
                            }
                        }
                        if (!ceFailed && cleanupFailures == 0) {
                            stage3cOk = true
                        }
                    }

                    // Stage 3d: Target-scoped DE V1 scalar + showIntent + BFU Activity FSI + DirectBootAlarmService STOP + Notification 2004 Ownership/Dismiss/Absence -> SkipNextReceiver PI cleanup
                    if (stage3cOk && cleanupFailures == 0) {
                        var residualFailed = false
                        for (plan in verifiedPlans) {
                            try {
                                val deV1Before = DirectBootAlarmCache.read(deContext)
                                if (shouldClearDeV1ScalarForTargets(deV1Before?.alarmId, setOf(plan.spec.alarmId))) {
                                    DirectBootAlarmCache.removeIfMatches(deContext, plan.spec.alarmId)
                                    val deV1After = DirectBootAlarmCache.read(deContext)
                                    if (deV1After?.alarmId == plan.spec.alarmId) {
                                        cleanupFailures++
                                        cleanupReceipts.add("Stage 3d: Residual DE V1 scalar present for ${plan.spec.alarmId}")
                                        residualFailed = true
                                        break
                                    }
                                }

                                cancelTargetShowIntentPendingIntent(context, am, plan.spec.alarmId)
                                cancelTargetV2ShowIntentPendingIntent(
                                    context = context,
                                    am = am,
                                    occ = plan.occurrence,
                                    allowAbsent = true,
                                    failurePrefix = "BLOCKED_D4_CLEANUP"
                                )
                                cancelTargetDirectBootDeliveryPendingIntents(context, am, plan.occurrence)
                            } catch (e: Throwable) {
                                cleanupFailures++
                                cleanupReceipts.add("Stage 3d error for ${plan.spec.alarmId}: ${e.message}")
                                residualFailed = true
                                break
                            }
                        }

                        if (!residualFailed && cleanupFailures == 0) {
                            try {
                                val preRevokeRemainingAll = repo.getAll()
                                val preRevokeRemainingEnabled = repo.getEnabled()
                                val preRevokeDeV1 = DirectBootAlarmCache.read(deContext)
                                val preRevokeSharedDecision = evaluateSharedNotificationCleanupEligibility(
                                    remainingAllAlarmIds = preRevokeRemainingAll.map { it.id },
                                    remainingEnabledAlarmIds = preRevokeRemainingEnabled.map { it.id },
                                    targetAlarmIds = targetIds,
                                    deV1SnapshotAlarmId = preRevokeDeV1?.alarmId
                                )
                                val expectedUid = context.applicationInfo.uid
                                val mainContentIntent = buildMainNotificationContentIntent(context)
                                val notifPort = object : Notif2004CleanupPort {
                                    override fun readActiveNotif2004(): Notif2004Snapshot? {
                                        val sbn = nm?.activeNotifications?.firstOrNull {
                                            it.id == NextAlarmNotifier.NOTIFICATION_ID_PERSISTENT
                                        } ?: return null
                                        val notif = sbn.notification
                                        return Notif2004Snapshot(
                                            notificationId = sbn.id,
                                            packageName = sbn.packageName,
                                            uid = sbn.uid,
                                            contentIntentPackage = notif.contentIntent?.creatorPackage,
                                            contentIntentUid = notif.contentIntent?.creatorUid,
                                            contentIntentIdentity = notif.contentIntent,
                                            actions = notif.actions.orEmpty().map { action ->
                                                val actionPi = action.actionIntent
                                                Notif2004ActionPiSnapshot(
                                                    creatorPackage = actionPi?.creatorPackage,
                                                    creatorUid = actionPi?.creatorUid,
                                                    piIdentity = actionPi
                                                )
                                            }
                                        )
                                    }

                                    override fun readMainContentPiIdentity(): Any? {
                                        return PendingIntent.getActivity(
                                            context,
                                            0,
                                            mainContentIntent,
                                            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
                                        )
                                    }

                                    override fun readAllowedTargetSkipPiIdentities(): Set<Any> {
                                        return verifiedPlans.flatMap { plan ->
                                            listOfNotNull(
                                                lookupSkipNextPendingIntent(
                                                    context,
                                                    plan.spec.alarmId,
                                                    plan.occurrence.triggerTime
                                                ),
                                                plan.expectedCeAlarm?.nextTriggerTime?.let {
                                                    lookupSkipNextPendingIntent(context, plan.spec.alarmId, it)
                                                }
                                            )
                                        }.toSet()
                                    }

                                    override fun stopObserving() {
                                        nextAlarmNotifier.stopObserving()
                                    }

                                    override fun dismissNotif2004() {
                                        nextAlarmNotifier.dismiss()
                                    }

                                    override fun sleepStep(stepMs: Long) {
                                        Thread.sleep(stepMs)
                                    }

                                    override fun nowMs(): Long = System.currentTimeMillis()

                                    override fun cancelTargetSkipPis() {
                                        for (plan in verifiedPlans) {
                                            cancelTargetSkipNextPendingIntents(
                                                context = context,
                                                am = am,
                                                alarmId = plan.spec.alarmId,
                                                triggerTimes = setOfNotNull(
                                                    plan.occurrence.triggerTime,
                                                    plan.expectedCeAlarm?.nextTriggerTime
                                                )
                                            )
                                        }
                                    }
                                }
                                runNotif2004ThenCancelSkipPiOrdering(
                                    allowClearNotif2004AndMainPi0 = preRevokeSharedDecision.allowClearNotif2004AndMainPi0,
                                    expectedPackageName = context.packageName,
                                    expectedUid = expectedUid,
                                    expectedNotifId = NextAlarmNotifier.NOTIFICATION_ID_PERSISTENT,
                                    timeoutMs = 5_000L,
                                    pollIntervalMs = 50L,
                                    port = notifPort
                                )
                            } catch (e: Throwable) {
                                cleanupFailures++
                                cleanupReceipts.add("Stage 3d Notification 2004 / Skip PI cleanup error: ${e.message}")
                                residualFailed = true
                            }
                        }

                        if (!residualFailed && cleanupFailures == 0) {
                            stage3Ok = true
                        }
                    }
                }
            }

            // Stage 4: Target-scoped revocation of D4 isolated capability grant ONLY after Stages 1, 2, and 3 ALL succeeded.
            if (stage1Ok && stage2Ok && stage3Ok && cleanupFailures == 0) {
                try {
                    val currentGrant = DirectBootAlarmCache.readD4IsolatedCapability(deContext)
                    if (currentGrant != null && !currentGrant.revoked) {
                        if (!DirectBootAlarmCache.revokeD4IsolatedCapability(deContext)) {
                            cleanupFailures++
                            cleanupReceipts.add("Failed to revoke D4 isolated capability grant")
                        }
                    }
                } catch (e: Throwable) {
                    cleanupFailures++
                    cleanupReceipts.add("D4 capability revocation error: ${e.message}")
                }
            }

            // Stage 5: Strictly gated shared Notification (2004/6503) & MainActivity PI (#0/#1) cleanup + Fail-closed post-cleanup completeness check
            if (stage1Ok && stage2Ok && stage3Ok && cleanupFailures == 0) {
                try {
                    val remainingAllAlarms = repo.getAll()
                    val remainingEnabledAlarms = repo.getEnabled()
                    val postDeV1 = DirectBootAlarmCache.read(deContext)
                    val sharedDecision = evaluateSharedNotificationCleanupEligibility(
                        remainingAllAlarmIds = remainingAllAlarms.map { it.id },
                        remainingEnabledAlarmIds = remainingEnabledAlarms.map { it.id },
                        targetAlarmIds = targetIds,
                        deV1SnapshotAlarmId = postDeV1?.alarmId
                    )
                    val expectedUid = context.applicationInfo.uid

                    if (sharedDecision.allowClearNotif2004AndMainPi0) {
                        val repostedNotif2004 = nm?.activeNotifications?.firstOrNull {
                            it.id == NextAlarmNotifier.NOTIFICATION_ID_PERSISTENT
                        }
                        check(repostedNotif2004 == null) {
                            "BLOCKED_D4_CLEANUP: Notification id=2004 active/reposted before Stage 5 MainActivity PI cancel"
                        }
                        val mainContentIntent = buildMainNotificationContentIntent(context)
                        val mainContentPi = PendingIntent.getActivity(
                            context,
                            0,
                            mainContentIntent,
                            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
                        )
                        if (mainContentPi != null) {
                            check(mainContentPi.creatorPackage == context.packageName && mainContentPi.creatorUid == expectedUid) {
                                "BLOCKED_D4_CLEANUP: MainActivity contentIntent(#0) creator mismatch"
                            }
                            am.cancel(mainContentPi)
                            mainContentPi.cancel()
                            check(
                                PendingIntent.getActivity(
                                    context,
                                    0,
                                    mainContentIntent,
                                    PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
                                ) == null
                            ) {
                                "BLOCKED_D4_CLEANUP: Residual MainActivity contentIntent(#0) PI remained after cancel"
                            }
                        }
                    }

                    if (sharedDecision.allowClearNotif6503AndHealthPi1) {
                        val activeNotif6503 = nm?.activeNotifications?.firstOrNull {
                            it.id == AlarmHealthWorker.NOTIFICATION_ID
                        }
                        val healthIntent = buildAlarmHealthContentIntent(context)
                        val healthPi = PendingIntent.getActivity(
                            context,
                            0,
                            healthIntent,
                            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
                        )
                        validateNotification6503OwnershipState(
                            notif6503Present = activeNotif6503 != null,
                            channelId = activeNotif6503?.notification?.channelId,
                            contentIntentPackage = activeNotif6503?.notification?.contentIntent?.creatorPackage,
                            contentIntentUid = activeNotif6503?.notification?.contentIntent?.creatorUid,
                            contentIntentMatchesExpectedHealthPi = activeNotif6503 == null ||
                                (healthPi != null && activeNotif6503.notification.contentIntent == healthPi),
                            expectedPackageName = context.packageName,
                            expectedUid = expectedUid
                        )
                        if (activeNotif6503 != null) {
                            nm.cancel(AlarmHealthWorker.NOTIFICATION_ID)
                            delay(100L)
                        }
                        if (healthPi != null) {
                            check(healthPi.creatorPackage == context.packageName && healthPi.creatorUid == expectedUid) {
                                "BLOCKED_D4_CLEANUP: AlarmHealthWorker contentIntent(#1) creator mismatch"
                            }
                            am.cancel(healthPi)
                            healthPi.cancel()
                            check(
                                PendingIntent.getActivity(
                                    context,
                                    0,
                                    healthIntent,
                                    PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
                                ) == null
                            ) {
                                "BLOCKED_D4_CLEANUP: Residual AlarmHealthWorker contentIntent(#1) PI remained after cancel"
                            }
                        }
                    }

                    val finalAllAlarms = repo.getAll()
                    val remainingTargetCeIds = finalAllAlarms.map { it.id }.filter { it in targetIds }
                    val remainingTargetDeQueueCount = when (val qState = DirectBootAlarmCache.inspectQueueStorageState(deContext)) {
                        is QueueStorageState.Corrupt,
                        is QueueStorageState.UnsupportedSchema -> {
                            throw IllegalStateException("BLOCKED_D4_CLEANUP: DE Queue unverifiable during final readback: $qState")
                        }
                        is QueueStorageState.ValidWithItems -> qState.items.count {
                            it.alarmId in targetIds || it.instanceToken.startsWith("d4-v2-token-")
                        }
                        is QueueStorageState.Absent,
                        is QueueStorageState.ValidEmpty -> 0
                    }
                    val finalDeV1 = DirectBootAlarmCache.read(deContext)
                    val alarmsDump = executeShellOutput(instrumentation, "dumpsys alarm")
                    val remainingTargetOsAlarmLines = alarmsDump.lineSequence().filter { line ->
                        val mentionsPkgOrScheme = line.contains(context.packageName) || line.contains("acx-directboot://")
                        mentionsPkgOrScheme && targetIds.any { id ->
                            line.contains("acx-directboot://normal/alarm/$id/") ||
                                line.contains("acx-directboot://show-normal/alarm/$id/") ||
                                Regex("""\balarmId=$id(?:\D|$)""").containsMatchIn(line) ||
                                Regex("""requestCode=$id(?:\D|$)""").containsMatchIn(line)
                        }
                    }.toList()
                    val remainingTargetPis = verifiedPlans.flatMap { plan ->
                        collectRemainingTargetPendingIntents(
                            context = context,
                            alarmScheduler = alarmScheduler,
                            occ = plan.occurrence,
                            additionalTriggerTimes = setOfNotNull(plan.expectedCeAlarm?.nextTriggerTime)
                        )
                    }
                    val allCeEmpty = finalAllAlarms.isEmpty()
                    val remainingPkgPis = if (allCeEmpty) {
                        extractPackagePendingIntentBlocks(instrumentation, context.packageName)
                    } else {
                        emptyList()
                    }
                    val notif2004Post = nm?.activeNotifications?.any {
                        it.id == NextAlarmNotifier.NOTIFICATION_ID_PERSISTENT
                    } == true
                    val notif6503Post = nm?.activeNotifications?.any {
                        it.id == AlarmHealthWorker.NOTIFICATION_ID
                    } == true
                    val auditPreserved = targetIds.all { id ->
                        receiptDao.findByAlarmId(id).containsAll(preReceiptsByAlarmId.getValue(id))
                    }

                    verifyPostCleanupCompleteness(
                        remainingTargetCeIds = remainingTargetCeIds,
                        remainingTargetDeQueueCount = remainingTargetDeQueueCount,
                        deV1SnapshotAlarmId = finalDeV1?.alarmId,
                        targetAlarmIds = targetIds,
                        remainingTargetOsAlarmLines = remainingTargetOsAlarmLines,
                        remainingTargetPendingIntents = remainingTargetPis,
                        allCeAlarmsEmpty = allCeEmpty,
                        allRemainingPackagePiBlocks = remainingPkgPis,
                        notif2004Present = notif2004Post,
                        notif6503Present = notif6503Post,
                        defaultAlarmSeededFlag = null,
                        auditReceiptPreserved = auditPreserved,
                        failurePrefix = "BLOCKED_D4_POST_CLEANUP"
                    )
                } catch (e: Throwable) {
                    cleanupFailures++
                    cleanupReceipts.add("Stage 5 verification error: ${e.message}")
                }
            }

            if (cleanupFailures > 0) {
                throw IllegalStateException("D4 Cleanup Failed: $cleanupFailures errors: $cleanupReceipts")
            }
        }
    }

    /**
     * Test-only pre-fire Abort Cleanup for RUNNING_UNLOCKED when no Room 38 receipt exists.
     * Normal post-delivery runs MUST use [testD4_phase4_cleanup].
     */
    @Test
    fun testD4_phase4_abort_cleanup() {
        runBlocking {
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val context = ApplicationProvider.getApplicationContext<Context>()
            val userManager = context.getSystemService(UserManager::class.java)
            val isUnlocked = userManager?.isUserUnlocked ?: true
            assertTrue("D4 abort cleanup MUST execute in RUNNING_UNLOCKED state", isUnlocked)

            val entryPoint = getEntryPoint(context)
            val repo = entryPoint.alarmRepository()
            val db = entryPoint.alarmDatabase()
            val receiptDao = db.directBootOccurrenceReceiptDao()
            val alarmScheduler = entryPoint.alarmScheduler()
            val nextAlarmCalculator = entryPoint.nextAlarmCalculator()
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val deContext = context.createDeviceProtectedStorageContext()

            val targetSpecs = buildD4TargetSpecs()
            val targetIds = targetSpecs.map { it.alarmId }.toSet()
            val initialGrant = DirectBootAlarmCache.readD4IsolatedCapability(deContext)

            // Idempotent no-op path: only allowed if Grant is absent/revoked AND every D4 surface is provably clean.
            if (initialGrant == null || initialGrant.revoked) {
                verifyCleanD4AfterAbortOrRevoke(
                    context = context,
                    deContext = deContext,
                    instrumentation = instrumentation,
                    repo = repo,
                    alarmScheduler = alarmScheduler,
                    targetSpecs = targetSpecs,
                    targetIds = targetIds,
                    revokedGrant = initialGrant
                )
                return@runBlocking
            }

            // A & B. Fail-closed pre-mutation Ownership Gate + Zero-Receipt + Unambiguous Pre-Fire Delivery State Gate
            val nowMs = System.currentTimeMillis()
            check(isD4GrantStructurallyValid(initialGrant, targetIds)) {
                "BLOCKED_ABORT_CLEANUP: D4 grant failed structural validation"
            }

            val abortPlans = mutableListOf<D4AbortTargetPlan>()
            for (spec in targetSpecs) {
                val matchingOccs = initialGrant.allowedOccurrences.filter { it.alarmId == spec.alarmId }
                check(matchingOccs.size <= 1) {
                    "BLOCKED_ABORT_CLEANUP: Multiple Grant occurrences for alarm ${spec.alarmId}"
                }
                val existingCe = repo.getById(spec.alarmId)
                val existingV1Pi = lookupCanonicalV1AlarmReceiverPendingIntent(context, spec.alarmId)
                if (matchingOccs.isEmpty()) {
                    check(existingCe == null && existingV1Pi == null) {
                        "BLOCKED_ABORT_CLEANUP: D4 target ${spec.alarmId} has artifacts outside active Grant"
                    }
                    continue
                }

                val occ = matchingOccs.single()
                val expectedToken = "d4-v2-token-${spec.alarmId}-${initialGrant.sessionToken}"
                check(
                    occ.generation >= 1 &&
                        occ.triggerTime > 0L &&
                        occ.restoreEpoch > 0L &&
                        occ.instanceToken == expectedToken &&
                        occ.triggerTime in initialGrant.issuedAtEpochMs..initialGrant.expiryEpochMs
                ) {
                    "BLOCKED_ABORT_CLEANUP: Occurrence identity/window invalid for ${spec.alarmId}"
                }

                // Zero Receipt Gate: Abort cleanup refuses if Room 38 already has any receipt for this occurrence/session
                val sessionReceipts = receiptDao.findByAlarmId(spec.alarmId).filter {
                    (it.instanceToken == occ.instanceToken && it.restoreEpoch == occ.restoreEpoch) ||
                        it.instanceToken.contains(initialGrant.sessionToken)
                }
                check(sessionReceipts.isEmpty()) {
                    "BLOCKED_ABORT_CLEANUP: Room 38 receipt exists for ${spec.alarmId}; run testD4_phase4_cleanup instead"
                }

                // Unambiguous pre-fire delivery-state check: fail closed on corrupt/in-flight delivery state
                assertUnambiguousPreFireDeliveryState(context, deContext, occ)

                if (existingCe != null) {
                    check(isCeAlarmOwnedOrValidRollover(deContext, spec, occ, existingCe, nextAlarmCalculator, nowMs)) {
                        "BLOCKED_ABORT_CLEANUP: Refused CE/V1 cleanup for ${spec.alarmId} due to identity/trigger mismatch"
                    }
                }

                abortPlans.add(D4AbortTargetPlan(spec, occ, existingCe))
            }

            // Stage 1: Exact V2 & tokenized V1 PI cancellation for target occurrences only
            for (plan in abortPlans) {
                val occ = plan.occurrence
                val identity = DirectBootV2NormalIntentIdentity(
                    alarmId = occ.alarmId,
                    generation = occ.generation,
                    instanceToken = occ.instanceToken,
                    triggerTime = occ.triggerTime,
                    restoreEpoch = occ.restoreEpoch
                )
                val piBefore = identity.lookupPendingIntentForCancel(context)
                if (piBefore != null) {
                    am.cancel(piBefore)
                    piBefore.cancel()
                }
                check(identity.lookupPendingIntentForCancel(context) == null) {
                    "BLOCKED_ABORT_CLEANUP: Residual V2 PI present for ${occ.alarmId}"
                }

                val tokPi = alarmScheduler.lookupTokenizedPendingIntentForCancel(occ.alarmId, occ.instanceToken)
                if (tokPi != null) {
                    am.cancel(tokPi)
                    tokPi.cancel()
                }
                check(alarmScheduler.lookupTokenizedPendingIntentForCancel(occ.alarmId, occ.instanceToken) == null) {
                    "BLOCKED_ABORT_CLEANUP: Residual tokenized V1 PI present for ${occ.alarmId}"
                }

                cancelTargetV2ShowIntentPendingIntent(
                    context = context,
                    am = am,
                    occ = occ,
                    allowAbsent = true,
                    failurePrefix = "BLOCKED_ABORT_CLEANUP"
                )
            }

            // Stage 2: Exact 7-field DE Queue removal; NothingToRemove is allowed ONLY when unfired state is proven
            when (val exactCleanup = DirectBootAlarmCache.removeD4QueueItemsExact(deContext)) {
                is D4ExactCleanupResult.Removed -> Unit
                is D4ExactCleanupResult.NothingToRemove -> {
                    for (plan in abortPlans) {
                        check(!plan.occurrence.admitted) {
                            "BLOCKED_ABORT_CLEANUP: DE Queue empty for admitted occurrence ${plan.spec.alarmId}; delivery state ambiguous"
                        }
                        assertUnambiguousPreFireDeliveryState(context, deContext, plan.occurrence)
                    }
                }
                is D4ExactCleanupResult.Blocked -> {
                    throw IllegalStateException("BLOCKED_ABORT_CLEANUP: DE Queue exact cleanup blocked: ${exactCleanup.reason}")
                }
                is D4ExactCleanupResult.PersistenceFailed -> {
                    throw IllegalStateException("BLOCKED_ABORT_CLEANUP: DE Queue exact cleanup failed: ${exactCleanup.reason}")
                }
            }

            // Stage 3: Authenticated Recovery Gate -> exact V1 PI cancel & atomic CE row deletion
            var stage3Ok = false
            ScheduleAuthorityOwner.withAuthenticatedRecoveryGate(
                context = context,
                onBlocked = {
                    throw IllegalStateException("BLOCKED_ABORT_CLEANUP: ScheduleAuthorityOwner recovery gate blocked Stage 3")
                }
            ) {
                for (plan in abortPlans) {
                    val currentGrant = DirectBootAlarmCache.readD4IsolatedCapability(deContext)
                    val currentReceipts = receiptDao.findByAlarmId(plan.spec.alarmId).filter {
                        (it.instanceToken == plan.occurrence.instanceToken && it.restoreEpoch == plan.occurrence.restoreEpoch) ||
                            it.instanceToken.contains(initialGrant.sessionToken)
                    }
                    val currentCe = repo.getById(plan.spec.alarmId)
                    check(
                        currentGrant == initialGrant &&
                            currentReceipts.isEmpty() &&
                            currentCe == plan.expectedCeAlarm
                    ) {
                        "TOCTOU_ABORT_CLEANUP_PRE_3B:${plan.spec.alarmId}"
                    }

                    check(alarmScheduler.applyRawOsCancel(plan.spec.alarmId)) {
                        "BLOCKED_ABORT_CLEANUP: applyRawOsCancel returned false for ${plan.spec.alarmId}"
                    }
                    check(lookupCanonicalV1AlarmReceiverPendingIntent(context, plan.spec.alarmId) == null) {
                        "BLOCKED_ABORT_CLEANUP: Residual canonical V1 PI for ${plan.spec.alarmId}"
                    }

                    val expectedExisting = plan.expectedCeAlarm
                    if (expectedExisting != null) {
                        db.withTransaction {
                            val txGrant = DirectBootAlarmCache.readD4IsolatedCapability(deContext)
                            val txCe = repo.getById(plan.spec.alarmId)
                            val txReceipts = receiptDao.findByAlarmId(plan.spec.alarmId).filter {
                                (it.instanceToken == plan.occurrence.instanceToken && it.restoreEpoch == plan.occurrence.restoreEpoch) ||
                                    it.instanceToken.contains(initialGrant.sessionToken)
                            }
                            if (txGrant != initialGrant || txCe != expectedExisting || txReceipts.isNotEmpty()) {
                                throw IllegalStateException("TOCTOU_ABORT_CLEANUP_IN_TX:${plan.spec.alarmId}")
                            }
                            repo.deleteById(plan.spec.alarmId)
                            if (repo.getById(plan.spec.alarmId) != null) {
                                throw IllegalStateException("BLOCKED_ABORT_CLEANUP: Residual CE alarm ${plan.spec.alarmId} after delete")
                            }
                        }
                    }
                }
                stage3Ok = true
            }
            check(stage3Ok) { "BLOCKED_ABORT_CLEANUP: Stage 3 did not complete" }

            // Stage 4: D4 Grant revoke + Final OS & storage readback
            check(DirectBootAlarmCache.revokeD4IsolatedCapability(deContext)) {
                "BLOCKED_ABORT_CLEANUP: Failed to revoke D4 isolated capability grant"
            }
            val revokedGrant = DirectBootAlarmCache.readD4IsolatedCapability(deContext)
            check(revokedGrant != null && revokedGrant.revoked) {
                "BLOCKED_ABORT_CLEANUP: D4 grant readback was not revoked"
            }

            verifyCleanD4AfterAbortOrRevoke(
                context = context,
                deContext = deContext,
                instrumentation = instrumentation,
                repo = repo,
                alarmScheduler = alarmScheduler,
                targetSpecs = targetSpecs,
                targetIds = targetIds,
                revokedGrant = revokedGrant
            )
        }
    }

    private fun assertUnambiguousPreFireDeliveryState(
        context: Context,
        deContext: Context,
        occ: D4IsolatedOccurrenceGrant
    ) {
        check(!occ.admitted) {
            "BLOCKED_ABORT_CLEANUP: Occurrence ${occ.alarmId} already admitted for delivery; abort state ambiguous"
        }
        when (val ledgerState = DirectBootDeliveryLedger.inspectStorageState(deContext)) {
            is LedgerStorageState.Corrupt,
            is LedgerStorageState.UnsupportedSchema -> {
                throw IllegalStateException("BLOCKED_ABORT_CLEANUP: DeliveryLedger unverifiable: $ledgerState")
            }
            is LedgerStorageState.ValidWithRecords -> {
                val hasMatch = ledgerState.records.any {
                    it.alarmId == occ.alarmId &&
                        it.instanceToken == occ.instanceToken &&
                        it.restoreEpoch == occ.restoreEpoch
                }
                check(!hasMatch) {
                    "BLOCKED_ABORT_CLEANUP: DeliveryLedger already holds record for ${occ.alarmId}"
                }
            }
            is LedgerStorageState.Absent,
            is LedgerStorageState.ValidEmpty -> Unit
        }
        when (val witnessState = DirectBootFiredWitnessLedger.readWitnesses(deContext)) {
            is WitnessLedgerState.Corrupt,
            is WitnessLedgerState.UnsupportedSchema -> {
                throw IllegalStateException("BLOCKED_ABORT_CLEANUP: FiredWitnessLedger unverifiable: $witnessState")
            }
            is WitnessLedgerState.ValidWithRecords -> {
                val hasMatch = witnessState.records.any {
                    it.alarmId == occ.alarmId &&
                        it.instanceToken == occ.instanceToken &&
                        it.restoreEpoch == occ.restoreEpoch
                }
                check(!hasMatch) {
                    "BLOCKED_ABORT_CLEANUP: FiredWitnessLedger already holds witness for ${occ.alarmId}"
                }
            }
            is WitnessLedgerState.Absent,
            is WitnessLedgerState.ValidEmpty -> Unit
        }
        when (val ownerState = DirectBootDurableOwnerStore.read(deContext)) {
            is OwnerReadResult.Corrupt,
            is OwnerReadResult.UnsupportedSchema -> {
                throw IllegalStateException("BLOCKED_ABORT_CLEANUP: DurableOwner unverifiable: $ownerState")
            }
            is OwnerReadResult.Success -> {
                val active = ownerState.owner.activeSession
                val claim = ownerState.owner.handoverClaim
                val matchesActive = ownerState.owner.state != OwnerState.IDLE &&
                    ((active != null && active.alarmId == occ.alarmId && active.instanceToken == occ.instanceToken) ||
                        (claim != null && claim.alarmId == occ.alarmId && claim.instanceToken == occ.instanceToken))
                check(!matchesActive) {
                    "BLOCKED_ABORT_CLEANUP: DurableOwner holds active/handover ownership for ${occ.alarmId}"
                }
            }
            is OwnerReadResult.Absent -> Unit
        }
        when (val takeoverState = DirectBootCeTakeoverStore.inspectStorageState(context)) {
            is CeTakeoverStorageState.CeLocked,
            is CeTakeoverStorageState.CeContextRejected,
            is CeTakeoverStorageState.Corrupt,
            is CeTakeoverStorageState.UnsupportedSchema -> {
                throw IllegalStateException("BLOCKED_ABORT_CLEANUP: CeTakeoverStore unverifiable: $takeoverState")
            }
            is CeTakeoverStorageState.ValidWithRecords -> {
                val hasMatch = takeoverState.records.any {
                    it.alarmId == occ.alarmId &&
                        it.instanceToken == occ.instanceToken &&
                        it.restoreEpoch == occ.restoreEpoch
                }
                check(!hasMatch) {
                    "BLOCKED_ABORT_CLEANUP: CeTakeoverStore holds unconsumed record for ${occ.alarmId}"
                }
            }
            is CeTakeoverStorageState.Absent,
            is CeTakeoverStorageState.ValidEmpty -> Unit
        }
    }

    private suspend fun verifyCleanD4AfterAbortOrRevoke(
        context: Context,
        deContext: Context,
        instrumentation: Instrumentation,
        repo: AlarmRepository,
        alarmScheduler: AlarmScheduler,
        targetSpecs: List<D4TargetSpec>,
        targetIds: Set<Long>,
        revokedGrant: D4IsolatedCapabilityGrant?
    ) {
        for (spec in targetSpecs) {
            check(repo.getById(spec.alarmId) == null) {
                "BLOCKED_ABORT_CLEANUP: Residual CE alarm ${spec.alarmId} present while D4 grant absent/revoked"
            }
            check(lookupCanonicalV1AlarmReceiverPendingIntent(context, spec.alarmId) == null) {
                "BLOCKED_ABORT_CLEANUP: Residual canonical V1 PI present for ${spec.alarmId}"
            }
        }
        val v1Snapshot = DirectBootAlarmCache.read(deContext)
        check(v1Snapshot == null || v1Snapshot.alarmId !in targetIds) {
            "BLOCKED_ABORT_CLEANUP: Residual V1 scalar snapshot for D4 target ${v1Snapshot?.alarmId}"
        }
        when (val qState = DirectBootAlarmCache.inspectQueueStorageState(deContext)) {
            is QueueStorageState.Corrupt,
            is QueueStorageState.UnsupportedSchema -> {
                throw IllegalStateException("BLOCKED_ABORT_CLEANUP: DE Queue unverifiable during readback: $qState")
            }
            is QueueStorageState.ValidWithItems -> {
                val leftoverD4 = qState.items.any {
                    it.alarmId in targetIds || it.instanceToken.startsWith("d4-v2-token-")
                }
                check(!leftoverD4) {
                    "BLOCKED_ABORT_CLEANUP: Residual D4 item still present in DE Queue"
                }
            }
            is QueueStorageState.Absent,
            is QueueStorageState.ValidEmpty -> Unit
        }
        if (revokedGrant != null) {
            for (occ in revokedGrant.allowedOccurrences) {
                val id = DirectBootV2NormalIntentIdentity(
                    alarmId = occ.alarmId,
                    generation = occ.generation,
                    instanceToken = occ.instanceToken,
                    triggerTime = occ.triggerTime,
                    restoreEpoch = occ.restoreEpoch
                )
                check(id.lookupPendingIntentForCancel(context) == null) {
                    "BLOCKED_ABORT_CLEANUP: Residual V2 PI present for revoked occurrence ${occ.alarmId}"
                }
                check(lookupV2ShowIntentPendingIntent(context, occ) == null) {
                    "BLOCKED_ABORT_CLEANUP: Residual V2 showIntent PI present for revoked occurrence ${occ.alarmId}"
                }
                check(alarmScheduler.lookupTokenizedPendingIntentForCancel(occ.alarmId, occ.instanceToken) == null) {
                    "BLOCKED_ABORT_CLEANUP: Residual tokenized V1 PI present for revoked occurrence ${occ.alarmId}"
                }
            }
        }
        assertNoD4OsAlarmPresent(
            instrumentation = instrumentation,
            packageName = context.packageName,
            alarmIds = targetIds,
            failurePrefix = "BLOCKED_ABORT_CLEANUP_OS_ALARM"
        )
    }

    // =========================================================================
    // D5: Binder Concurrency Smoke Probe (N=20) Contract
    // =========================================================================

    /**
     * D5 (E1 Fail-Closed Contract): Under LEGACY_ONLY route, production AlarmScheduler
     * tokenized scheduling APIs (applyTokenizedOsSet & cancelTokenizedScheduledAlarm)
     * fail-closed (return false) because ScheduleAuthorityOwner is dormant.
     */
    @Test
    fun testD5_e1_binder_concurrency_fail_closed_smoke_n20() {
        runBlocking {
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val context = ApplicationProvider.getApplicationContext<Context>()
            grantNotificationAndExactAlarm(context, instrumentation)

            val entryPoint = getEntryPoint(context)
            val alarmScheduler = entryPoint.alarmScheduler()
            val alarmId = 9995L
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager

            val trackedTokens = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
            val cleanupReceipts = java.util.concurrent.ConcurrentHashMap<String, String>()

            var primaryException: Throwable? = null

            try {
                coroutineScope {
                    val jobs = (0 until 20).map { iteration ->
                        async {
                            val tokenB = UUID.randomUUID().toString()
                            val tokenC = UUID.randomUUID().toString()
                            val now = System.currentTimeMillis()

                            // Track created token identities for cleanup in try/finally
                            trackedTokens.add(tokenB)
                            trackedTokens.add(tokenC)

                            // Under LEGACY_ONLY route, applyTokenizedOsSet returns false (fail-closed)
                            val applyB = alarmScheduler.applyTokenizedOsSet(alarmId, now + 15_000L, tokenB)
                            val applyC = alarmScheduler.applyTokenizedOsSet(alarmId, now + 25_000L, tokenC)

                            // Under LEGACY_ONLY route, cancelTokenizedScheduledAlarm returns false (fail-closed)
                            val cancelB = alarmScheduler.cancelTokenizedScheduledAlarm(alarmId, tokenB)

                            // E1 Fail-Closed Assertions: Confirm LEGACY_ONLY route refuses owner mutation
                            assertTrue("E1 Fail-Closed: applyTokenizedOsSet B must return false under LEGACY_ONLY", !applyB)
                            assertTrue("E1 Fail-Closed: applyTokenizedOsSet C must return false under LEGACY_ONLY", !applyC)
                            assertTrue("E1 Fail-Closed: cancelTokenizedScheduledAlarm B must return false under LEGACY_ONLY", !cancelB)
                        }
                    }
                    jobs.awaitAll()
                }

                assertEquals("D5 E1: Exactly 20 concurrent iterations completed", 20, trackedTokens.size / 2)
            } catch (t: Throwable) {
                primaryException = t
                throw t
            } finally {
                // Robust Cleanup: Attempt cleanup and record receipts for all tracked token identities
                var cleanupFailureCount = 0
                trackedTokens.forEach { token ->
                    try {
                        val piBefore = alarmScheduler.lookupTokenizedPendingIntentForCancel(alarmId, token)
                        if (piBefore != null) {
                            am.cancel(piBefore)
                            piBefore.cancel()
                        }
                        val piAfter = alarmScheduler.lookupTokenizedPendingIntentForCancel(alarmId, token)
                        val status = if (piAfter == null) "PURGED_OR_ABSENT" else "RESIDUAL_PI_PRESENT"
                        cleanupReceipts[token] = status
                        if (piAfter != null) {
                            cleanupFailureCount++
                        }
                    } catch (e: Throwable) {
                        cleanupReceipts[token] = "EXCEPTIONAL: ${e.message}"
                        cleanupFailureCount++
                    }
                }

                if (primaryException == null && cleanupFailureCount > 0) {
                    throw IllegalStateException("D5 Cleanup Verification Failed: $cleanupFailureCount residual PIs detected or cleanup exceptions recorded: $cleanupReceipts")
                }
            }
        }
    }

    /**
     * D5 (E2 Normal System Contract): Tests normal single-writer slot lock serialization & cancellation
     * when owner route is active via test-scoped routeAuthority injection with safe future triggers.
     */
    @Test
    fun testD5_e2_normal_cancellation_under_owner_route() {
        runBlocking {
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val context = ApplicationProvider.getApplicationContext<Context>()
            grantNotificationAndExactAlarm(context, instrumentation)

            val entryPoint = getEntryPoint(context)
            val baseScheduler = entryPoint.alarmScheduler()
            val alarmId = 9997L
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager

            // Verify production default route authority remains LEGACY_ONLY 100% unchanged
            val defaultProdAuthority = ProductionSchedulingRouteAuthority()
            assertFalse("Production default route MUST remain LEGACY_ONLY", defaultProdAuthority.isOwnerRouteActive())

            val mockOwnerRouteAuthority = ProductionSchedulingRouteAuthority()
            mockOwnerRouteAuthority.javaClass.getDeclaredField("currentRoute").apply {
                isAccessible = true
                set(mockOwnerRouteAuthority, ProductionSchedulingRoute.OWNER_EXCLUSIVE)
            }
            assertTrue("Test-scoped route authority MUST evaluate isOwnerRouteActive = true", mockOwnerRouteAuthority.isOwnerRouteActive())

            // Create test-scoped owner scheduler without touching default production LEGACY_ONLY route
            val ownerScheduler = AlarmScheduler(
                context = context,
                repository = entryPoint.alarmRepository(),
                calculator = entryPoint.nextAlarmCalculator(),
                preferencesManager = baseScheduler.let {
                    it.javaClass.getDeclaredField("preferencesManager").apply { isAccessible = true }.get(it) as com.sysadmindoc.alarmclock.data.preferences.PreferencesManager
                },
                holidayRepository = baseScheduler.let {
                    it.javaClass.getDeclaredField("holidayRepository").apply { isAccessible = true }.get(it) as com.sysadmindoc.alarmclock.data.repository.HolidayRepository
                },
                alarmIncidentRepository = entryPoint.alarmIncidentRepository(),
                weatherRepository = baseScheduler.let {
                    it.javaClass.getDeclaredField("weatherRepository").apply { isAccessible = true }.get(it) as com.sysadmindoc.alarmclock.data.repository.WeatherRepository
                },
                scheduleAuthorityOwnerProvider = baseScheduler.let {
                    @Suppress("UNCHECKED_CAST")
                    it.javaClass.getDeclaredField("scheduleAuthorityOwnerProvider").apply { isAccessible = true }.get(it) as javax.inject.Provider<ScheduleAuthorityOwner>
                },
                routeAuthority = mockOwnerRouteAuthority
            )

            val tokenB = UUID.randomUUID().toString()
            val tokenC = UUID.randomUUID().toString()
            val now = System.currentTimeMillis()
            // Safe future trigger times (+5 minutes and +7.5 minutes) to avoid accidental near-fire execution
            val triggerB = now + 300_000L
            val triggerC = now + 450_000L

            var primaryException: Throwable? = null

            try {
                // 1. SET B -> true
                val setB = ownerScheduler.applyTokenizedOsSet(alarmId, triggerB, tokenB)
                assertTrue("E2 Step 1: applyTokenizedOsSet B must succeed under owner route", setB)

                val checkB = ownerScheduler.lookupTokenizedPendingIntentForCancel(alarmId, tokenB)
                assertNotNull("E2 Step 1: tokenB must be armed in OS before reschedule", checkB)

                // 2. SET C -> true (automatically replaces B in slot and retires B)
                val setC = ownerScheduler.applyTokenizedOsSet(alarmId, triggerC, tokenC)
                assertTrue("E2 Step 2: applyTokenizedOsSet C must succeed under owner route", setC)

                // 3. Stale B Cancel -> false (expected false: tokenB was already automatically retired by C)
                val cancelB = ownerScheduler.cancelTokenizedScheduledAlarm(alarmId, tokenB)
                assertFalse("E2 Step 3: cancelTokenizedScheduledAlarm B MUST return false because tokenB was already retired by successor C", cancelB)

                // 4. Verify Stale B PI does not exist
                val checkAfterCancelB = ownerScheduler.lookupTokenizedPendingIntentForCancel(alarmId, tokenB)
                assertNull("E2 Step 4: tokenB PI must be absent/canceled", checkAfterCancelB)

                // 5. Verify Successor C PI exists in OS and slot
                val checkAfterCancelC = ownerScheduler.lookupTokenizedPendingIntentForCancel(alarmId, tokenC)
                assertNotNull("E2 Step 5: tokenC PI must survive as current active slot token", checkAfterCancelC)

                // 6. Active C Cancel -> true
                val cancelC = ownerScheduler.cancelTokenizedScheduledAlarm(alarmId, tokenC)
                assertTrue("E2 Step 6: cancelTokenizedScheduledAlarm C MUST succeed for current active slot token C", cancelC)

                // 7. Verify C PI does not exist after active cancellation
                val checkAfterCancelC2 = ownerScheduler.lookupTokenizedPendingIntentForCancel(alarmId, tokenC)
                assertNull("E2 Step 7: tokenC PI must be canceled after active slot cancellation", checkAfterCancelC2)
            } catch (t: Throwable) {
                primaryException = t
                throw t
            } finally {
                // 8. Robust Cleanup: Attempt cleanup for both B and C in finally block
                var cleanupFailures = 0
                val cleanupErrors = mutableListOf<String>()

                listOf(tokenB, tokenC).forEach { token ->
                    try {
                        val piBefore = ownerScheduler.lookupTokenizedPendingIntentForCancel(alarmId, token)
                        if (piBefore != null) {
                            am.cancel(piBefore)
                            piBefore.cancel()
                        }
                        val piAfter = ownerScheduler.lookupTokenizedPendingIntentForCancel(alarmId, token)
                        if (piAfter != null) {
                            cleanupFailures++
                            cleanupErrors.add("Residual PI present for token $token")
                        }
                    } catch (e: Throwable) {
                        cleanupFailures++
                        cleanupErrors.add("Cleanup exception for token $token: ${e.message}")
                    }
                }

                if (primaryException == null && cleanupFailures > 0) {
                    throw IllegalStateException("D5 E2 Cleanup Failed: $cleanupFailures residual PIs or cleanup errors recorded: $cleanupErrors")
                }
            }
        }
    }

    /**
     * D5 (E3 Comprehensive Orphan C Recovery Sweep Contract): Tests physical OS cancellation,
     * DB settlement to STATUS_REVOKED, 2nd sweep NOOP, and non-interference with Old B & Active C.
     */
    @Test
    fun testD5_e3_orphan_c_recovery_sweep_under_owner_route() {
        runBlocking {
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val context = ApplicationProvider.getApplicationContext<Context>()
            grantNotificationAndExactAlarm(context, instrumentation)

            val entryPoint = getEntryPoint(context)
            val baseScheduler = entryPoint.alarmScheduler()
            val db = entryPoint.alarmDatabase()
            val issuedDao = db.issuedOccurrenceDao()
            val repo = entryPoint.alarmRepository()
            val alarmId = 9998L
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager

            val mockOwnerRouteAuthority = ProductionSchedulingRouteAuthority()
            mockOwnerRouteAuthority.javaClass.getDeclaredField("currentRoute").apply {
                isAccessible = true
                set(mockOwnerRouteAuthority, ProductionSchedulingRoute.OWNER_EXCLUSIVE)
            }

            val ownerScheduler = AlarmScheduler(
                context = context,
                repository = repo,
                calculator = entryPoint.nextAlarmCalculator(),
                preferencesManager = baseScheduler.let {
                    it.javaClass.getDeclaredField("preferencesManager").apply { isAccessible = true }.get(it) as com.sysadmindoc.alarmclock.data.preferences.PreferencesManager
                },
                holidayRepository = baseScheduler.let {
                    it.javaClass.getDeclaredField("holidayRepository").apply { isAccessible = true }.get(it) as com.sysadmindoc.alarmclock.data.repository.HolidayRepository
                },
                alarmIncidentRepository = entryPoint.alarmIncidentRepository(),
                weatherRepository = baseScheduler.let {
                    it.javaClass.getDeclaredField("weatherRepository").apply { isAccessible = true }.get(it) as com.sysadmindoc.alarmclock.data.repository.WeatherRepository
                },
                scheduleAuthorityOwnerProvider = baseScheduler.let {
                    @Suppress("UNCHECKED_CAST")
                    it.javaClass.getDeclaredField("scheduleAuthorityOwnerProvider").apply { isAccessible = true }.get(it) as javax.inject.Provider<ScheduleAuthorityOwner>
                },
                routeAuthority = mockOwnerRouteAuthority
            )

            // 1. PREEXISTING_DATA_PROTECTED: Check pre-existing alarm definition for alarmId = 9998L
            val existingAlarm = repo.getById(alarmId)
            if (existingAlarm != null && existingAlarm.label != "D5 E3 Test Alarm") {
                assumeFalse("PREEXISTING_DATA_PROTECTED: Pre-existing alarm $alarmId does not belong to D5 E3 test suite", true)
            } else if (existingAlarm != null && existingAlarm.label == "D5 E3 Test Alarm") {
                // RERUN_ISOLATION: Safely purge previous test run DB records for alarmId = 9998L
                repo.deleteById(alarmId)
            }

            val tokenB = UUID.randomUUID().toString()
            val tokenC1 = UUID.randomUUID().toString()
            val tokenC2 = UUID.randomUUID().toString()
            val tokenActiveC = UUID.randomUUID().toString()
            val now = System.currentTimeMillis()
            val triggerTime = now + 300_000L
            val preparedTime = now - 120_000L

            var primaryException: Throwable? = null

            try {
                // Save test-owned Alarm DB definition for alarmId = 9998L before scheduling
                val testAlarm = com.sysadmindoc.alarmclock.data.model.Alarm(
                    id = alarmId,
                    hour = 9,
                    minute = 30,
                    label = "D5 E3 Test Alarm",
                    isEnabled = true
                )
                repo.save(testAlarm)

                // 1. Setup Old B (STATUS_REVOKED)
                issuedDao.reserveIssuedOccurrence(tokenB, alarmId, triggerTime, "fire-b-$tokenB", now = preparedTime - 1000L)
                val piB = ownerScheduler.createTokenizedPendingIntent(alarmId, triggerTime, "fire-b-$tokenB", tokenB)
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerTime, piB)
                issuedDao.casUpdateOccurrenceStatus(tokenB, IssuedOccurrence.STATUS_PREPARED, IssuedOccurrence.STATUS_REVOKED, updatedAt = now)

                // 2. Setup Orphan C1 (STATUS_PREPARED, createdAt = T-120s)
                issuedDao.reserveIssuedOccurrence(tokenC1, alarmId, triggerTime, "fire-orphan-c1-$tokenC1", now = preparedTime)
                val piC1 = ownerScheduler.createTokenizedPendingIntent(alarmId, triggerTime, "fire-orphan-c1-$tokenC1", tokenC1)
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerTime, piC1)

                // 3. Setup Orphan C2 (STATUS_SET_FAILED, createdAt = T-120s)
                issuedDao.reserveIssuedOccurrence(tokenC2, alarmId, triggerTime, "fire-orphan-c2-$tokenC2", now = preparedTime)
                val piC2 = ownerScheduler.createTokenizedPendingIntent(alarmId, triggerTime, "fire-orphan-c2-$tokenC2", tokenC2)
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerTime, piC2)
                issuedDao.casUpdateOccurrenceStatus(tokenC2, IssuedOccurrence.STATUS_PREPARED, IssuedOccurrence.STATUS_SET_FAILED, updatedAt = now)

                // 4. Setup Active C (STATUS_ISSUED, currentIssueToken = tokenActiveC)
                val activeCSetSuccess = ownerScheduler.applyTokenizedOsSet(alarmId, triggerTime + 60_000L, tokenActiveC)
                assertTrue("ACTIVE_C_SET_ASSERTED: Active C applyTokenizedOsSet MUST succeed", activeCSetSuccess)

                // Verify pre-conditions: All 4 PendingIntents are armed in OS
                assertNotNull("E3 Pre: piB must be armed in OS", ownerScheduler.lookupTokenizedPendingIntentForCancel(alarmId, tokenB))
                assertNotNull("E3 Pre: piC1 must be armed in OS", ownerScheduler.lookupTokenizedPendingIntentForCancel(alarmId, tokenC1))
                assertNotNull("E3 Pre: piC2 must be armed in OS", ownerScheduler.lookupTokenizedPendingIntentForCancel(alarmId, tokenC2))
                assertNotNull("E3 Pre: piActiveC must be armed in OS", ownerScheduler.lookupTokenizedPendingIntentForCancel(alarmId, tokenActiveC))

                // 5. Execute 1st Recovery Sweep
                val cleanedCount1 = ownerScheduler.reconcileOrphanPreparedOccurrences(thresholdMs = 60_000L)
                assertEquals("E3 1st Sweep: Exactly 2 orphan C occurrences (C1 PREPARED + C2 SET_FAILED) MUST be cleaned", 2, cleanedCount1)

                // 6. Post-sweep OS & DB verification for Orphan C1 & C2
                assertNull("E3 Post: Orphan C1 PI MUST be canceled from OS", ownerScheduler.lookupTokenizedPendingIntentForCancel(alarmId, tokenC1))
                assertNull("E3 Post: Orphan C2 PI MUST be canceled from OS", ownerScheduler.lookupTokenizedPendingIntentForCancel(alarmId, tokenC2))
                assertEquals("E3 Post: Orphan C1 status MUST settle to STATUS_REVOKED", IssuedOccurrence.STATUS_REVOKED, issuedDao.getOccurrence(tokenC1)!!.status)
                assertEquals("E3 Post: Orphan C2 status MUST settle to STATUS_REVOKED", IssuedOccurrence.STATUS_REVOKED, issuedDao.getOccurrence(tokenC2)!!.status)

                // 7. Non-Interference Verification: Active C and Old B MUST survive untouched
                assertNotNull("B_C_NONINTERFERENCE: Old B PendingIntent MUST survive sweep in OS", ownerScheduler.lookupTokenizedPendingIntentForCancel(alarmId, tokenB))
                assertEquals("B_C_NONINTERFERENCE: Old B DB status MUST remain STATUS_REVOKED", IssuedOccurrence.STATUS_REVOKED, issuedDao.getOccurrence(tokenB)!!.status)

                assertNotNull("B_C_NONINTERFERENCE: Active C PendingIntent MUST survive sweep in OS", ownerScheduler.lookupTokenizedPendingIntentForCancel(alarmId, tokenActiveC))
                assertEquals("B_C_NONINTERFERENCE: Active C DB status MUST remain STATUS_ISSUED", IssuedOccurrence.STATUS_ISSUED, issuedDao.getOccurrence(tokenActiveC)!!.status)

                // 8. 2nd Sweep NOOP Verification
                val cleanedCount2 = ownerScheduler.reconcileOrphanPreparedOccurrences(thresholdMs = 60_000L)
                assertEquals("E3 2nd Sweep: 2nd sweep MUST be NOOP (0 items cleaned)", 0, cleanedCount2)
            } catch (t: Throwable) {
                primaryException = t
                throw t
            } finally {
                // 10. TEST_DATA_ONLY_CLEANUP: Cancel test-owned PendingIntents and verify post-conditions
                var cleanupFailures = 0
                val cleanupReceipts = mutableListOf<String>()

                listOf(tokenB, tokenC1, tokenC2, tokenActiveC).forEach { token ->
                    try {
                        val piBefore = ownerScheduler.lookupTokenizedPendingIntentForCancel(alarmId, token)
                        if (piBefore != null) {
                            am.cancel(piBefore)
                            piBefore.cancel()
                        }
                        // PI_POST_CLEANUP_VERIFIED: Confirm PI is absent in OS
                        val piAfter = ownerScheduler.lookupTokenizedPendingIntentForCancel(alarmId, token)
                        if (piAfter != null) {
                            cleanupFailures++
                            cleanupReceipts.add("Residual PI present for token $token")
                        }
                    } catch (e: Throwable) {
                        cleanupFailures++
                        cleanupReceipts.add("Cleanup error for token $token: ${e.message}")
                    }
                }

                // DB Cleanup for test-owned alarm definition
                try {
                    repo.deleteById(alarmId)
                    // DB_POST_CLEANUP_VERIFIED: Confirm DB record deleted
                    if (repo.getById(alarmId) != null) {
                        cleanupFailures++
                        cleanupReceipts.add("Residual DB alarm $alarmId present after deletion")
                    }
                } catch (e: Throwable) {
                    cleanupFailures++
                    cleanupReceipts.add("DB deletion error for alarm $alarmId: ${e.message}")
                }

                // PRIMARY_EXCEPTION_PRESERVED & CLEANUP_FAILURE_REPORTED
                if (cleanupFailures > 0) {
                    val cleanupError = IllegalStateException("CLEANUP_FAILURE_REPORTED: $cleanupFailures errors during cleanup: $cleanupReceipts")
                    if (primaryException != null) {
                        primaryException.addSuppressed(cleanupError)
                    } else {
                        throw cleanupError
                    }
                }
            }
        }
    }

    /**
     * Test-only targeted cleanup for default alarms unexpectedly seeded by
     * `AlarmClockApp.seedDefaultAlarm()` during KNO-228 Gate D D1 (`alarm_id=1`) and
     * Quickboot resume (`alarm_id=9997`), plus residual `showIntent` (`requestCode=9996`)
     * left when `9996L` rolled over and `testD4_phase4_abort_cleanup` cancelled `AlarmReceiver(9996L)`.
     *
     * Must ONLY run after [testD4_phase4_abort_cleanup] has revoked the D4 grant and removed `9996L`.
     * Reads `default_alarm_seeded` without mutating `app_prefs.xml`.
     * Strictly fail-closed on any unexpected alarm, generation, receipt, or PendingIntent identity;
     * never falls back to `pm clear` or bulk cancellation.
     */
    @Test
    fun testD4_cleanup_seeded_default_alarm_1_only() {
        runBlocking {
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val context = ApplicationProvider.getApplicationContext<Context>()
            val userManager = context.getSystemService(UserManager::class.java)
            val isUnlocked = userManager?.isUserUnlocked ?: true
            assertTrue("Seeded default alarm cleanup MUST execute in RUNNING_UNLOCKED state", isUnlocked)

            val entryPoint = getEntryPoint(context)
            val repo = entryPoint.alarmRepository()
            val db = entryPoint.alarmDatabase()
            val authorityDao = db.scheduleAuthorityDao()
            val issuedDao = db.issuedOccurrenceDao()
            val receiptDao = db.directBootOccurrenceReceiptDao()
            val alarmScheduler = entryPoint.alarmScheduler()
            val nextAlarmNotifier = entryPoint.nextAlarmNotifier()
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val nm = context.getSystemService(NotificationManager::class.java)
            val deContext = context.createDeviceProtectedStorageContext()

            val targetSeededIds = listOf(1L, 9997L)
            val allowedSeededIdSet = targetSeededIds.toSet()

            val stageLogs = mutableListOf<String>()
            fun recordStage(stage: String, detail: String) {
                val entry = "$stage: $detail"
                stageLogs.add(entry)
                android.util.Log.i("D4TargetedRecovery", entry)
                println("D4TargetedRecovery | $entry")
            }

            // Stage 0: Fail-closed pre-mutation gate (read-only verification, no app_prefs mutation)
            val defaultSeededFlag = context.getSharedPreferences("app_prefs", 0)
                .getBoolean("default_alarm_seeded", false)
            check(defaultSeededFlag) {
                "BLOCKED_SEEDED_CLEANUP: default_alarm_seeded must already be true before cleanup"
            }

            val d4Grant = DirectBootAlarmCache.readD4IsolatedCapability(deContext)
            check(d4Grant == null || d4Grant.revoked) {
                "BLOCKED_SEEDED_CLEANUP: D4 grant must be absent or revoked before cleaning seeded default alarms"
            }
            check(repo.getById(9996L) == null && repo.getById(9999L) == null) {
                "BLOCKED_SEEDED_CLEANUP: D4 CE alarms (9996L/9999L) must be absent"
            }
            check(
                lookupCanonicalV1AlarmReceiverPendingIntent(context, 9996L) == null &&
                    lookupCanonicalV1AlarmReceiverPendingIntent(context, 9999L) == null
            ) {
                "BLOCKED_SEEDED_CLEANUP: D4 canonical V1 PIs must be absent"
            }
            check(
                receiptDao.findByAlarmId(1L).isEmpty() &&
                    receiptDao.findByAlarmId(9997L).isEmpty() &&
                    receiptDao.findByAlarmId(9996L).isEmpty() &&
                    receiptDao.findByAlarmId(9999L).isEmpty()
            ) {
                "BLOCKED_SEEDED_CLEANUP: Unexpected Room 38 receipts found"
            }
            when (val qState = DirectBootAlarmCache.inspectQueueStorageState(deContext)) {
                is QueueStorageState.Corrupt,
                is QueueStorageState.UnsupportedSchema -> {
                    throw IllegalStateException("BLOCKED_SEEDED_CLEANUP: DE Queue unverifiable: $qState")
                }
                is QueueStorageState.ValidWithItems -> {
                    check(
                        qState.items.none {
                            it.alarmId in setOf(1L, 9996L, 9997L, 9999L) ||
                                it.instanceToken.startsWith("d4-v2-token-")
                        }
                    ) {
                        "BLOCKED_SEEDED_CLEANUP: DE Queue still contains target or D4 items: ${qState.items.map { it.alarmId }}"
                    }
                }
                is QueueStorageState.Absent,
                is QueueStorageState.ValidEmpty -> Unit
            }
            assertNoD4OsAlarmPresent(
                instrumentation = instrumentation,
                packageName = context.packageName,
                alarmIds = setOf(9996L, 9999L),
                failurePrefix = "BLOCKED_SEEDED_CLEANUP_D4_OS_ALARM"
            )

            val allAlarms = repo.getAll()
            check(allAlarms.all { it.id in allowedSeededIdSet } && allAlarms.size <= targetSeededIds.size) {
                "BLOCKED_SEEDED_CLEANUP: Unexpected CE alarms present: ${allAlarms.map { it.id to it.label }}"
            }
            val allAuthorities = authorityDao.getAllAuthorities()
            check(allAuthorities.all { it.alarmId in allowedSeededIdSet }) {
                "BLOCKED_SEEDED_CLEANUP: Unexpected schedule_authority rows: ${allAuthorities.map { it.alarmId }}"
            }

            val existingAlarmsById = targetSeededIds.associateWith { repo.getById(it) }
            val existingAuthById = targetSeededIds.associateWith { authorityDao.getAuthorityByAlarmId(it) }
            val existingSlotsById = targetSeededIds.associateWith { issuedDao.getSlot(it) }
            val existingV1Snapshot = DirectBootAlarmCache.read(deContext)
            check(existingV1Snapshot == null || existingV1Snapshot.alarmId in allowedSeededIdSet) {
                "BLOCKED_SEEDED_CLEANUP: V1 DE scalar belongs to unexpected alarmId=${existingV1Snapshot?.alarmId}"
            }

            for (targetId in targetSeededIds) {
                val alarm = existingAlarmsById[targetId]
                val authority = existingAuthById[targetId]
                val slot = existingSlotsById[targetId]
                if (alarm != null) {
                    verifyExactSeededDefaultAlarmIdentity(
                        context = context,
                        expectedId = targetId,
                        alarm = alarm,
                        authority = authority,
                        slot = slot,
                        revokedD4Grant = d4Grant
                    )
                    if (existingV1Snapshot != null && existingV1Snapshot.alarmId == targetId) {
                        check(existingV1Snapshot.triggerTime == alarm.nextTriggerTime) {
                            "BLOCKED_SEEDED_CLEANUP: DE V1 scalar triggerTime ${existingV1Snapshot.triggerTime} != CE(${targetId}) ${alarm.nextTriggerTime}"
                        }
                    }
                } else {
                    check(authority == null && slot == null) {
                        "BLOCKED_SEEDED_CLEANUP: Orphaned metadata for absent alarm_id=$targetId (auth=$authority, slot=$slot)"
                    }
                    check(lookupCanonicalV1AlarmReceiverPendingIntent(context, targetId) == null) {
                        "BLOCKED_SEEDED_CLEANUP: Residual canonical V1 PI for absent alarm_id=$targetId"
                    }
                    check(existingV1Snapshot?.alarmId != targetId) {
                        "BLOCKED_SEEDED_CLEANUP: Orphaned V1 DE scalar for absent alarm_id=$targetId"
                    }
                }
            }

            val existing1 = existingAlarmsById[1L]
            val existing9997 = existingAlarmsById[9997L]
            if (existing1 != null && existing9997 != null) {
                check(existing1.createdAt < existing9997.createdAt) {
                    "BLOCKED_SEEDED_CLEANUP: Seeded alarm creation order anomaly (1L.createdAt=${existing1.createdAt}, 9997L.createdAt=${existing9997.createdAt})"
                }
                check(existing1.nextTriggerTime == existing9997.nextTriggerTime) {
                    "BLOCKED_SEEDED_CLEANUP: Seeded alarms trigger mismatch (1L=${existing1.nextTriggerTime}, 9997L=${existing9997.nextTriggerTime})"
                }
            }

            val d4Owns9996ShowIntent =
                d4Grant != null &&
                    d4Grant.revoked &&
                    d4Grant.allowedOccurrences.any { it.alarmId == 9996L } &&
                    repo.getById(9996L) == null &&
                    lookupCanonicalV1AlarmReceiverPendingIntent(context, 9996L) == null

            // Inspect dumpsys activity intents before mutation to ensure no unknown PI identities exist
            val prePiBlocks = extractPackagePendingIntentBlocks(instrumentation, context.packageName)
            assertOnlyExpectedRecoveryPendingIntents(
                context = context,
                blocks = prePiBlocks,
                seededTriggersById = existingAlarmsById.mapValues { (_, alarm) -> alarm?.nextTriggerTime },
                revokedD4Grant = d4Grant,
                allowRevoked9996ShowIntent = d4Owns9996ShowIntent,
                stageLabel = "PRE_MUTATION"
            )
            recordStage(
                "STAGE_0_PRECHECK",
                "PASS (presentSeeded=${existingAlarmsById.filterValues { it != null }.keys}, v1=${existingV1Snapshot?.alarmId}, d4Show9996Allowed=$d4Owns9996ShowIntent, piCount=${prePiBlocks.size})"
            )

            // Stage 1: Canonical OS AlarmManager + DE V1 scalar + FollowUp Worker cancel via AlarmScheduler
            // Note: OS AlarmManager / DE SharedPreferences side effects are NOT atomic with the later CE SQLite transaction.
            val stage1Statuses = mutableListOf<String>()
            for (targetId in targetSeededIds) {
                val alarm = existingAlarmsById[targetId]
                val needsSchedulerCancel =
                    alarm != null ||
                        existingV1Snapshot?.alarmId == targetId ||
                        lookupCanonicalV1AlarmReceiverPendingIntent(context, targetId) != null
                if (needsSchedulerCancel) {
                    val schedulerCancelled = alarmScheduler.cancelScheduledEntriesSuspending(
                        alarmId = targetId,
                        includeFollowUpWorkers = true
                    )
                    check(schedulerCancelled) {
                        "BLOCKED_SEEDED_CLEANUP: alarmScheduler.cancelScheduledEntriesSuspending($targetId) returned false"
                    }
                    check(lookupCanonicalV1AlarmReceiverPendingIntent(context, targetId) == null) {
                        "BLOCKED_SEEDED_CLEANUP: Residual canonical V1 AlarmReceiver PI for alarm_id=$targetId"
                    }
                    stage1Statuses.add("alarm_$targetId=CANCELLED")
                } else {
                    stage1Statuses.add("alarm_$targetId=ABSENT")
                }
            }
            check(DirectBootAlarmCache.read(deContext) == null) {
                "BLOCKED_SEEDED_CLEANUP: Residual DE V1 scalar snapshot after cancelScheduledEntriesSuspending"
            }
            recordStage("STAGE_1_SCHEDULER_CANCEL_AND_V1_DE", "PASS (${stage1Statuses.joinToString(", ")}, DE_V1=null)")

            // Stage 2: Exact showIntent PendingIntent verification & cancellation (1L, 9997L, and revoked 9996L rollover residual)
            val showLaunchIntent = buildShowIntentForIdentityCheck(context)
            val showTargets = buildList {
                if (existing1 != null) add(1)
                if (existing9997 != null) add(9997)
                if (d4Owns9996ShowIntent) add(9996)
            }
            val showPiStatuses = mutableListOf<String>()
            for (rc in showTargets) {
                val showPiBefore = PendingIntent.getActivity(
                    context,
                    rc,
                    showLaunchIntent,
                    PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
                )
                if (showPiBefore != null) {
                    check(showPiBefore.creatorPackage == context.packageName) {
                        "BLOCKED_SEEDED_CLEANUP: showIntent(rc=$rc) creatorPackage mismatch: ${showPiBefore.creatorPackage}"
                    }
                    am.cancel(showPiBefore)
                    showPiBefore.cancel()
                    val showPiAfter = PendingIntent.getActivity(
                        context,
                        rc,
                        showLaunchIntent,
                        PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
                    )
                    check(showPiAfter == null) {
                        "BLOCKED_SEEDED_CLEANUP: Residual showIntent(rc=$rc) PI remained after cancel"
                    }
                    showPiStatuses.add("show($rc)=CANCELLED")
                } else {
                    showPiStatuses.add("show($rc)=ABSENT")
                }
            }
            recordStage(
                "STAGE_2_SHOW_INTENT_CANCEL",
                "PASS (${showPiStatuses.joinToString(", ")}, cmp=${showLaunchIntent.component?.flattenToShortString()}, act=${showLaunchIntent.action})"
            )

            // Stage 3: Atomic CE SQLite Transaction (explicitly non-atomic with OS/DE stages above)
            val presentTargetIds = existingAlarmsById.filterValues { it != null }.keys
            if (presentTargetIds.isNotEmpty()) {
                db.withTransaction {
                    val txAllIds = repo.getAll().map { it.id }.toSet()
                    if (txAllIds != presentTargetIds) {
                        throw IllegalStateException("TOCTOU_SEEDED_CLEANUP_IN_TX: CE alarm set changed ($txAllIds != $presentTargetIds)")
                    }
                    for (targetId in targetSeededIds) {
                        val expectedAlarm = existingAlarmsById[targetId] ?: continue
                        val txAlarm = repo.getById(targetId)
                        val txAuthority = authorityDao.getAuthorityByAlarmId(targetId)
                        val txSlot = issuedDao.getSlot(targetId)
                        if (txAlarm != expectedAlarm ||
                            txAuthority != existingAuthById[targetId] ||
                            txSlot != existingSlotsById[targetId]
                        ) {
                            throw IllegalStateException("TOCTOU_SEEDED_CLEANUP_IN_TX: CE state changed for $targetId before delete")
                        }
                        repo.deleteById(targetId)
                        authorityDao.deleteAuthorityByAlarmId(targetId)
                        issuedDao.deleteSlotByAlarmId(targetId)

                        check(repo.getById(targetId) == null) {
                            "BLOCKED_SEEDED_CLEANUP: Residual alarms($targetId) row after delete"
                        }
                        check(authorityDao.getAuthorityByAlarmId(targetId) == null) {
                            "BLOCKED_SEEDED_CLEANUP: Residual schedule_authority($targetId) row after delete"
                        }
                        check(issuedDao.getSlot(targetId) == null) {
                            "BLOCKED_SEEDED_CLEANUP: Residual issue_slots($targetId) row after delete"
                        }
                    }
                }
                recordStage(
                    "STAGE_3_CE_DB_TX",
                    "PASS (deleted=${presentTargetIds.sorted()}, alarms=0, schedule_authority=0, issue_slots=0; non-atomic with OS side effects)"
                )
            } else {
                recordStage("STAGE_3_CE_DB_TX", "NO_OP (seeded default alarms 1L and 9997L already absent)")
            }

            // Stage 4: Stop reactive notifier observer & verify notification ownership before dismissing id=2004
            check(repo.getAll().isEmpty()) {
                "BLOCKED_SEEDED_CLEANUP: Cannot dismiss notification id=2004 while surviving alarms exist"
            }
            check(DirectBootAlarmCache.read(deContext) == null) {
                "BLOCKED_SEEDED_CLEANUP: Cannot dismiss notification id=2004 while DE V1 snapshot exists"
            }
            withContext(Dispatchers.IO) {
                nextAlarmNotifier.stopObserving()
            }

            val activeNotif2004 = nm?.activeNotifications?.firstOrNull {
                it.id == NextAlarmNotifier.NOTIFICATION_ID_PERSISTENT
            }
            if (activeNotif2004 != null) {
                val allowedActionPis = buildSet {
                    for (targetId in targetSeededIds) {
                        val alarm = existingAlarmsById[targetId]
                        if (alarm != null) {
                            lookupSkipNextPendingIntent(context, targetId, alarm.nextTriggerTime)?.let { add(it) }
                        }
                    }
                    d4Grant?.allowedOccurrences?.forEach { occ ->
                        lookupSkipNextPendingIntent(context, occ.alarmId, occ.triggerTime)?.let { add(it) }
                    }
                }
                val notifActions = activeNotif2004.notification.actions.orEmpty()
                for (action in notifActions) {
                    val actionPi = action.actionIntent
                    check(actionPi != null && actionPi.creatorPackage == context.packageName && actionPi in allowedActionPis) {
                        "BLOCKED_SEEDED_CLEANUP: Notification id=2004 owns unrecognized action PendingIntent"
                    }
                }
            }
            nextAlarmNotifier.dismiss()
            delay(200L)
            val remainingNotif2004 = nm?.activeNotifications?.firstOrNull {
                it.id == NextAlarmNotifier.NOTIFICATION_ID_PERSISTENT
            }
            check(remainingNotif2004 == null) {
                "BLOCKED_SEEDED_CLEANUP: Notification id=2004 remained active after dismiss"
            }
            recordStage("STAGE_4_NOTIFICATION_2004", "PASS (ownership verified, observer stopped, id=2004 dismissed)")

            // Stage 5: Cancel notification-owned SkipNextReceiver & contentIntent PIs using full Intent identity
            val skipPiResults = mutableListOf<String>()
            for (targetId in targetSeededIds) {
                val alarm = existingAlarmsById[targetId] ?: continue
                val skipPi = lookupSkipNextPendingIntent(context, targetId, alarm.nextTriggerTime)
                if (skipPi != null) {
                    check(skipPi.creatorPackage == context.packageName) {
                        "BLOCKED_SEEDED_CLEANUP: SkipNextReceiver($targetId) creatorPackage mismatch"
                    }
                    am.cancel(skipPi)
                    skipPi.cancel()
                    check(lookupSkipNextPendingIntent(context, targetId, alarm.nextTriggerTime) == null) {
                        "BLOCKED_SEEDED_CLEANUP: Residual SkipNextReceiver PI for $targetId"
                    }
                    skipPiResults.add("skip($targetId)=CANCELLED")
                } else {
                    skipPiResults.add("skip($targetId)=ABSENT")
                }
            }
            d4Grant?.allowedOccurrences?.forEach { occ ->
                val skipD4 = lookupSkipNextPendingIntent(context, occ.alarmId, occ.triggerTime)
                if (skipD4 != null) {
                    check(skipD4.creatorPackage == context.packageName) {
                        "BLOCKED_SEEDED_CLEANUP: SkipNextReceiver(${occ.alarmId}) creatorPackage mismatch"
                    }
                    am.cancel(skipD4)
                    skipD4.cancel()
                    check(lookupSkipNextPendingIntent(context, occ.alarmId, occ.triggerTime) == null) {
                        "BLOCKED_SEEDED_CLEANUP: Residual SkipNextReceiver PI for ${occ.alarmId}"
                    }
                    skipPiResults.add("skip(${occ.alarmId})=CANCELLED")
                } else {
                    skipPiResults.add("skip(${occ.alarmId})=ABSENT")
                }
            }

            val notifContentIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            val notifContentPiBefore = PendingIntent.getActivity(
                context,
                0,
                notifContentIntent,
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
            )
            if (notifContentPiBefore != null) {
                check(notifContentPiBefore.creatorPackage == context.packageName) {
                    "BLOCKED_SEEDED_CLEANUP: Notif contentIntent creatorPackage mismatch"
                }
                am.cancel(notifContentPiBefore)
                notifContentPiBefore.cancel()
                val notifContentPiAfter = PendingIntent.getActivity(
                    context,
                    0,
                    notifContentIntent,
                    PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
                )
                check(notifContentPiAfter == null) {
                    "BLOCKED_SEEDED_CLEANUP: Residual notification contentIntent PI remained"
                }
                skipPiResults.add("notifContent(rc=0)=CANCELLED")
            } else {
                skipPiResults.add("notifContent(rc=0)=ABSENT")
            }
            recordStage("STAGE_5_NOTIFICATION_PIS_CANCEL", "PASS (${skipPiResults.joinToString(", ")})")

            // Stage 6: Final CE/DE/OS/PI Readback inside test
            check(repo.getAll().isEmpty()) { "BLOCKED_SEEDED_CLEANUP: CE alarms not empty at final readback" }
            check(authorityDao.getAllAuthorities().isEmpty()) { "BLOCKED_SEEDED_CLEANUP: schedule_authority not empty at final readback" }
            for (targetId in targetSeededIds) {
                check(issuedDao.getSlot(targetId) == null) {
                    "BLOCKED_SEEDED_CLEANUP: issue_slots($targetId) not null at final readback"
                }
            }
            check(DirectBootAlarmCache.read(deContext) == null) { "BLOCKED_SEEDED_CLEANUP: DE V1 scalar not null at final readback" }
            check(context.getSharedPreferences("app_prefs", 0).getBoolean("default_alarm_seeded", false)) {
                "BLOCKED_SEEDED_CLEANUP: default_alarm_seeded did not remain true"
            }

            val postAlarmsDump = executeShellOutput(instrumentation, "dumpsys alarm")
            val lingeringAlarmLines = postAlarmsDump.lineSequence().filter { line ->
                line.contains(context.packageName) || line.contains("acx-directboot://")
            }.toList()
            check(lingeringAlarmLines.isEmpty()) {
                "BLOCKED_SEEDED_CLEANUP: Residual OS AlarmManager entries: ${lingeringAlarmLines.joinToString("; ")}"
            }

            val postPiBlocks = extractPackagePendingIntentBlocks(instrumentation, context.packageName)
            check(postPiBlocks.isEmpty()) {
                "BLOCKED_SEEDED_CLEANUP: Residual PendingIntents in dumpsys activity intents: ${postPiBlocks.joinToString(" | ")}"
            }
            recordStage("STAGE_6_FINAL_READBACK", "PASS (CE=0, auth=0, slot=0, DE_V1=null, OS_alarm=0, PI=0, notif_2004=0, seeded_guard=true)")
        }
    }

    private fun verifyExactSeededDefaultAlarmIdentity(
        context: Context,
        expectedId: Long,
        alarm: Alarm,
        authority: com.sysadmindoc.alarmclock.data.local.entity.ScheduleAuthority?,
        slot: com.sysadmindoc.alarmclock.data.local.entity.IssueSlot?,
        revokedD4Grant: D4IsolatedCapabilityGrant?
    ) {
        val weekdays = setOf(
            DayOfWeek.MONDAY,
            DayOfWeek.TUESDAY,
            DayOfWeek.WEDNESDAY,
            DayOfWeek.THURSDAY,
            DayOfWeek.FRIDAY
        )
        val expectedDefaultLabel = context.getString(R.string.default_alarm_label)
        val triggerZdt = Instant.ofEpochMilli(alarm.nextTriggerTime).atZone(ZoneId.systemDefault())
        val identityMatchesDefaultSeed =
            alarm.id == expectedId &&
                alarm.hour == 6 &&
                alarm.minute == 0 &&
                alarm.label == expectedDefaultLabel &&
                alarm.isEnabled &&
                !alarm.isQuickAlarm &&
                alarm.kind == Alarm.KIND_NORMAL &&
                alarm.scheduleKind == Alarm.SCHEDULE_KIND_REPEATING &&
                alarm.generation == 1 &&
                alarm.revision == 1 &&
                alarm.repeatDays == weekdays &&
                alarm.vibrationEnabled &&
                alarm.snoozeDurationMinutes == 10 &&
                alarm.challengeType == "NONE" &&
                alarm.nextTriggerTime > 0L &&
                triggerZdt.hour == 6 &&
                triggerZdt.minute == 0 &&
                triggerZdt.dayOfWeek in weekdays

        check(identityMatchesDefaultSeed) {
            "BLOCKED_SEEDED_CLEANUP: alarm_id=$expectedId does not match seeded default alarm identity: $alarm"
        }

        if (revokedD4Grant != null) {
            when (expectedId) {
                1L -> check(alarm.createdAt <= revokedD4Grant.expiryEpochMs) {
                    "BLOCKED_SEEDED_CLEANUP: alarm_id=1 createdAt=${alarm.createdAt} exceeds D4 grant expiry=${revokedD4Grant.expiryEpochMs}"
                }
                9997L -> check(alarm.createdAt > revokedD4Grant.expiryEpochMs) {
                    "BLOCKED_SEEDED_CLEANUP: alarm_id=9997 createdAt=${alarm.createdAt} is not post-D4-expiry (${revokedD4Grant.expiryEpochMs})"
                }
            }
        }

        if (authority != null) {
            check(
                authority.alarmId == expectedId &&
                    authority.instanceToken.startsWith("auth_${expectedId}_gen_1_") &&
                    authority.scheduleRevision == 1L &&
                    authority.lifecycle == "LIVE" &&
                    authority.desiredOperation == "SET" &&
                    authority.reconcileState == "SETTLED"
            ) {
                "BLOCKED_SEEDED_CLEANUP: schedule_authority($expectedId) unexpected state: $authority"
            }
        }

        if (slot != null) {
            check(
                slot.alarmId == expectedId &&
                    slot.currentIssueToken == null &&
                    slot.generationId == 1L
            ) {
                "BLOCKED_SEEDED_CLEANUP: issue_slots($expectedId) unexpected generation/token: $slot"
            }
        }
    }

    private fun buildShowIntentForIdentityCheck(context: Context): Intent {
        return context.packageManager.getLaunchIntentForPackage(context.packageName)
            ?: Intent().setClassName(
                context.packageName,
                "com.sysadmindoc.alarmclock.MainActivity"
            ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
    }

    private fun lookupSkipNextPendingIntent(
        context: Context,
        alarmId: Long,
        triggerTime: Long
    ): PendingIntent? {
        val skipIntent = Intent(context, SkipNextReceiver::class.java).apply {
            data = Uri.parse("acx://skip_alarm/$alarmId/$triggerTime")
            putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarmId)
            putExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, triggerTime)
        }
        val requestCode = (alarmId xor triggerTime).toInt() and 0x7FFFFFFF
        return PendingIntent.getBroadcast(
            context,
            requestCode,
            skipIntent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun extractPackagePendingIntentBlocks(
        instrumentation: Instrumentation,
        packageName: String
    ): List<String> {
        val output = executeShellOutput(instrumentation, "dumpsys activity intents")
        return parsePackagePendingIntentBlocksFromDumpsys(output, packageName)
    }

    private fun assertOnlyExpectedRecoveryPendingIntents(
        context: Context,
        blocks: List<String>,
        seededTriggersById: Map<Long, Long?>,
        revokedD4Grant: D4IsolatedCapabilityGrant?,
        allowRevoked9996ShowIntent: Boolean,
        stageLabel: String
    ) {
        val alarmReceiverCmp = ComponentName(context, AlarmReceiver::class.java).flattenToShortString()
        val mainActivityCmp = ComponentName(context, MainActivity::class.java).flattenToShortString()
        val skipReceiverCmp = ComponentName(context, SkipNextReceiver::class.java).flattenToShortString()
        val showLaunchCmp = buildShowIntentForIdentityCheck(context).component?.flattenToShortString() ?: mainActivityCmp

        val expectedAlarmReceiverRcs = buildSet {
            seededTriggersById.forEach { (id, trigger) ->
                if (trigger != null) add(id.toInt())
            }
        }
        val expectedShowIntentRcs = buildSet {
            seededTriggersById.forEach { (id, trigger) ->
                if (trigger != null) add(id.toInt())
            }
            if (allowRevoked9996ShowIntent) {
                add(9996)
            }
        }
        val expectedSkipPairs = buildSet {
            seededTriggersById.forEach { (id, trigger) ->
                if (trigger != null) {
                    val rc = (id xor trigger).toInt() and 0x7FFFFFFF
                    add("acx://skip_alarm/$id/$trigger" to rc.toString())
                }
            }
            revokedD4Grant?.allowedOccurrences?.forEach { occ ->
                val rc = (occ.alarmId xor occ.triggerTime).toInt() and 0x7FFFFFFF
                add("acx://skip_alarm/${occ.alarmId}/${occ.triggerTime}" to rc.toString())
            }
        }

        val expectedUid = context.applicationInfo.uid
        val expectedNotifContentPi = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )
        val activeNotifContentPi = context.getSystemService(NotificationManager::class.java)
            ?.activeNotifications
            ?.firstOrNull { it.id == NextAlarmNotifier.NOTIFICATION_ID_PERSISTENT }
            ?.notification
            ?.contentIntent
        val notifContent2004Verified =
            expectedNotifContentPi != null &&
                expectedNotifContentPi.creatorPackage == context.packageName &&
                expectedNotifContentPi.creatorUid == expectedUid &&
                activeNotifContentPi != null &&
                activeNotifContentPi == expectedNotifContentPi
        var matchedNotifContent0Count = 0

        for (block in blocks) {
            val isExpectedAlarmReceiver =
                block.contains("broadcastIntent") &&
                    block.contains("act=com.sysadmindoc.alarmclock.ALARM_FIRE") &&
                    block.contains("cmp=$alarmReceiverCmp") &&
                    expectedAlarmReceiverRcs.any { rc ->
                        Regex("""requestCode=$rc(?:\D|$)""").containsMatchIn(block)
                    }
            val isExpectedShowIntent =
                block.contains("startActivity") &&
                    block.contains("act=android.intent.action.MAIN") &&
                    block.contains("cat=[android.intent.category.LAUNCHER]") &&
                    block.contains("cmp=$showLaunchCmp") &&
                    expectedShowIntentRcs.any { rc ->
                        Regex("""requestCode=$rc(?:\D|$)""").containsMatchIn(block)
                    }
            val explicitRequestCode = Regex("""\brequestCode=(-?\d+)""").find(block)?.groupValues?.get(1)
            val isNotifContent0 =
                block.contains("type=startActivity") &&
                    Regex("""\buid=$expectedUid(?:\D|$)""").containsMatchIn(block) &&
                    Regex("""\bpackageName=${Regex.escape(context.packageName)}(?:\s|$)""").containsMatchIn(block) &&
                    Regex("""\bflags=0x4000000(?:\s|$)""").containsMatchIn(block) &&
                    block.contains("requestIntent=flg=0x20000000 ") &&
                    block.contains("cmp=$mainActivityCmp") &&
                    !block.contains("act=") &&
                    !block.contains("dat=") &&
                    !block.contains("cat=") &&
                    (explicitRequestCode == null || explicitRequestCode == "0") &&
                    notifContent2004Verified
            if (isNotifContent0) {
                matchedNotifContent0Count += 1
                check(matchedNotifContent0Count <= 1) {
                    "BLOCKED_SEEDED_CLEANUP ($stageLabel): Multiple PendingIntent records matched Notification id=2004 contentIntent: $block"
                }
            }
            val isExpectedSkip =
                block.contains("broadcastIntent") &&
                    block.contains("cmp=$skipReceiverCmp") &&
                    expectedSkipPairs.any { (uri, rc) ->
                        block.contains("dat=$uri") &&
                            Regex("""requestCode=$rc(?:\D|$)""").containsMatchIn(block)
                    }

            check(isExpectedAlarmReceiver || isExpectedShowIntent || isNotifContent0 || isExpectedSkip) {
                "BLOCKED_SEEDED_CLEANUP ($stageLabel): Unexpected PendingIntent identity in dumpsys activity intents: $block"
            }
        }
    }

    /**
     * Test-only targeted cleanup for Cycle 1 OS-7 residuals left after revoked D4 occurrence `9996L`
     * rolled over post-unlock (`DE V1 scalar 9996L`, `Notification id=6503`, `MainActivity` PIs `#0`/`#1`,
     * `showIntent rc=9996`, `DirectBootAlarmActivity` FSI PI, `DirectBootAlarmService STOP_ALARM` PI,
     * and rolled-over `SkipNextReceiver` PI).
     *
     * Strictly fail-closed on Stage 0 prechecks, preserves Room 38 Cycle 1 audit receipts,
     * and never runs `pm clear` or bulk cancellation.
     */
    @Test
    fun testD4_cleanup_cycle1_os7_residuals_only() {
        runBlocking {
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val context = ApplicationProvider.getApplicationContext<Context>()
            val userManager = context.getSystemService(UserManager::class.java)
            val isUnlocked = userManager?.isUserUnlocked ?: true
            assertTrue("Cycle 1 OS-7 residual cleanup MUST execute in RUNNING_UNLOCKED state", isUnlocked)

            val entryPoint = getEntryPoint(context)
            val repo = entryPoint.alarmRepository()
            val db = entryPoint.alarmDatabase()
            val authorityDao = db.scheduleAuthorityDao()
            val issuedDao = db.issuedOccurrenceDao()
            val receiptDao = db.directBootOccurrenceReceiptDao()
            val alarmScheduler = entryPoint.alarmScheduler()
            val nextAlarmNotifier = entryPoint.nextAlarmNotifier()
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val nm = context.getSystemService(NotificationManager::class.java)
            val deContext = context.createDeviceProtectedStorageContext()

            val targetAlarmId = 9996L
            val targetIds = setOf(targetAlarmId)
            val expectedUid = context.applicationInfo.uid

            fun recordStage(stage: String, detail: String) {
                val entry = "$stage: $detail"
                android.util.Log.i("D4Cycle1Os7Recovery", entry)
                println("D4Cycle1Os7Recovery | $entry")
            }

            // Stage 0: Fail-closed pre-mutation gate
            val defaultSeededFlag = context.getSharedPreferences("app_prefs", 0)
                .getBoolean("default_alarm_seeded", false)
            check(defaultSeededFlag) {
                "BLOCKED_CYCLE1_OS7_CLEANUP: default_alarm_seeded must already be true"
            }

            check(repo.getAll().isEmpty()) {
                "BLOCKED_CYCLE1_OS7_CLEANUP: CE alarms must be empty before residual cleanup: ${repo.getAll().map { it.id }}"
            }
            check(authorityDao.getAllAuthorities().isEmpty()) {
                "BLOCKED_CYCLE1_OS7_CLEANUP: schedule_authority must be empty: ${authorityDao.getAllAuthorities().map { it.alarmId }}"
            }
            check(issuedDao.getSlot(9996L) == null && issuedDao.getSlot(9999L) == null) {
                "BLOCKED_CYCLE1_OS7_CLEANUP: issue_slots for 9996L/9999L must be absent"
            }

            val preAlarmsDump = executeShellOutput(instrumentation, "dumpsys alarm")
            val preAlarmLines = extractActivePendingOsAlarmLinesFromDumpsys(
                output = preAlarmsDump,
                packageName = context.packageName,
                expectedUid = expectedUid
            )
            check(preAlarmLines.isEmpty()) {
                "BLOCKED_CYCLE1_OS7_CLEANUP: OS AlarmManager entries must already be 0: ${preAlarmLines.joinToString("; ")}"
            }

            val d4Grant = DirectBootAlarmCache.readD4IsolatedCapability(deContext)
            check(
                d4Grant != null &&
                    d4Grant.revoked &&
                    d4Grant.schemaVersion == 1 &&
                    d4Grant.testSuiteTag == "D4_REAL_OS_FBE" &&
                    d4Grant.sessionToken.isNotBlank() &&
                    d4Grant.allowedOccurrences.all { it.alarmId in setOf(9996L, 9999L) }
            ) {
                "BLOCKED_CYCLE1_OS7_CLEANUP: Revoked D4 capability grant invalid or absent: $d4Grant"
            }
            val occ9996 = d4Grant.allowedOccurrences.singleOrNull { it.alarmId == targetAlarmId }
                ?: throw IllegalStateException("BLOCKED_CYCLE1_OS7_CLEANUP: Revoked D4 grant missing 9996L occurrence")
            check(
                occ9996.generation >= 1 &&
                    occ9996.triggerTime > 0L &&
                    occ9996.restoreEpoch > 0L &&
                    occ9996.instanceToken == "d4-v2-token-9996-${d4Grant.sessionToken}"
            ) {
                "BLOCKED_CYCLE1_OS7_CLEANUP: Invalid revoked 9996L occurrence identity: $occ9996"
            }

            when (val qState = DirectBootAlarmCache.inspectQueueStorageState(deContext)) {
                is QueueStorageState.Corrupt,
                is QueueStorageState.UnsupportedSchema -> {
                    throw IllegalStateException("BLOCKED_CYCLE1_OS7_CLEANUP: DE Queue unverifiable: $qState")
                }
                is QueueStorageState.ValidWithItems -> {
                    check(
                        qState.items.none {
                            it.alarmId in setOf(1L, 9996L, 9997L, 9999L) ||
                                it.instanceToken.startsWith("d4-v2-token-")
                        }
                    ) {
                        "BLOCKED_CYCLE1_OS7_CLEANUP: DE Queue still contains target or D4 items: ${qState.items.map { it.alarmId }}"
                    }
                }
                is QueueStorageState.Absent,
                is QueueStorageState.ValidEmpty -> Unit
            }

            val preDeV1 = DirectBootAlarmCache.read(deContext)
            if (preDeV1 != null) {
                validateCycle1RolledOverDeV1Snapshot(
                    snapshot = preDeV1,
                    expectedAlarmId = targetAlarmId,
                    firedTriggerTime = occ9996.triggerTime
                )
            }

            val preReceiptCount = receiptDao.count()
            val preReceipts9996 = receiptDao.findByAlarmId(targetAlarmId)
            val expectedKey = computeD4OccurrenceKey(occ9996)
            val receiptByKey = receiptDao.findByOccurrenceKey(expectedKey)
            val matchedAuditReceipt = findUniqueDeliveredReceiptForD4Occurrence(
                receiptsForAlarm = preReceipts9996,
                receiptByPrimaryKey = receiptByKey,
                occ = occ9996,
                issuedAtEpochMs = d4Grant.issuedAtEpochMs,
                expiryEpochMs = d4Grant.expiryEpochMs
            )
            check(matchedAuditReceipt != null) {
                "BLOCKED_CYCLE1_OS7_CLEANUP: Missing unique exact Room 38 CONSUMED_DELIVERED receipt for Cycle 1 9996L ($expectedKey)"
            }

            val servicesDump = executeShellOutput(instrumentation, "dumpsys activity services ${context.packageName}")
            val audioDump = executeShellOutput(instrumentation, "dumpsys audio")
            assertNoActiveAlarmServiceOrAudioFromDumpsys(
                servicesDump = servicesDump,
                audioDump = audioDump,
                packageName = context.packageName,
                expectedUid = expectedUid
            )

            val activeNotif2004 = nm?.activeNotifications?.firstOrNull {
                it.id == NextAlarmNotifier.NOTIFICATION_ID_PERSISTENT
            }
            check(activeNotif2004 == null) {
                "BLOCKED_CYCLE1_OS7_CLEANUP: Notification id=2004 unexpectedly active"
            }

            val activeNotif6503 = nm?.activeNotifications?.firstOrNull {
                it.id == AlarmHealthWorker.NOTIFICATION_ID
            }
            val healthContentIntent = buildAlarmHealthContentIntent(context)
            val healthPiBefore = PendingIntent.getActivity(
                context,
                0,
                healthContentIntent,
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
            )
            validateNotification6503OwnershipState(
                notif6503Present = activeNotif6503 != null,
                channelId = activeNotif6503?.notification?.channelId,
                contentIntentPackage = activeNotif6503?.notification?.contentIntent?.creatorPackage,
                contentIntentUid = activeNotif6503?.notification?.contentIntent?.creatorUid,
                contentIntentMatchesExpectedHealthPi = activeNotif6503 == null ||
                    (healthPiBefore != null && activeNotif6503.notification.contentIntent == healthPiBefore),
                expectedPackageName = context.packageName,
                expectedUid = expectedUid
            )

            val prePiBlocks = extractPackagePendingIntentBlocks(instrumentation, context.packageName)
            val mainActivityCmp = ComponentName(context, MainActivity::class.java).flattenToShortString()
            val showLaunchCmp = buildShowIntentForIdentityCheck(context).component?.flattenToShortString() ?: mainActivityCmp
            val directBootActivityCmp = ComponentName(context, DirectBootAlarmActivity::class.java).flattenToShortString()
            val directBootServiceCmp = ComponentName(context, DirectBootAlarmService::class.java).flattenToShortString()
            val skipReceiverCmp = ComponentName(context, SkipNextReceiver::class.java).flattenToShortString()

            assertOnlyExpectedCycle1ResidualPendingIntents(
                blocks = prePiBlocks,
                packageName = context.packageName,
                expectedUid = expectedUid,
                mainActivityCmp = mainActivityCmp,
                showLaunchCmp = showLaunchCmp,
                directBootActivityCmp = directBootActivityCmp,
                directBootServiceCmp = directBootServiceCmp,
                skipReceiverCmp = skipReceiverCmp,
                revokedOcc = occ9996,
                deV1TriggerTime = preDeV1?.triggerTime,
                notif6503Present = activeNotif6503 != null,
                notif6503OwnershipVerified = activeNotif6503 != null,
                stageLabel = "STAGE_0_PRECHECK"
            )
            recordStage(
                "STAGE_0_PRECHECK",
                "PASS (CE=0, OS_alarm=0, deV1=${preDeV1?.triggerTime}, notif6503=${activeNotif6503 != null}, piCount=${prePiBlocks.size}, receiptKey=$expectedKey)"
            )

            // Stage 1: Target-scoped cancellation of the 7 Cycle 1 OS-7 residuals (Room 38 untouched)
            if (shouldClearDeV1ScalarForTargets(preDeV1?.alarmId, targetIds)) {
                DirectBootAlarmCache.removeIfMatches(deContext, targetAlarmId)
                check(DirectBootAlarmCache.read(deContext) == null) {
                    "BLOCKED_CYCLE1_OS7_CLEANUP: Residual DE V1 scalar remained after removeIfMatches(9996L)"
                }
            }

            cancelTargetShowIntentPendingIntent(context, am, targetAlarmId)
            cancelTargetDirectBootDeliveryPendingIntents(context, am, occ9996)
            cancelTargetSkipNextPendingIntents(
                context = context,
                am = am,
                alarmId = targetAlarmId,
                triggerTimes = setOfNotNull(occ9996.triggerTime, preDeV1?.triggerTime)
            )

            withContext(Dispatchers.IO) {
                nextAlarmNotifier.stopObserving()
            }
            nextAlarmNotifier.dismiss()
            val mainContentIntent = buildMainNotificationContentIntent(context)
            val mainContentPiBefore = PendingIntent.getActivity(
                context,
                0,
                mainContentIntent,
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
            )
            if (mainContentPiBefore != null) {
                check(mainContentPiBefore.creatorPackage == context.packageName && mainContentPiBefore.creatorUid == expectedUid) {
                    "BLOCKED_CYCLE1_OS7_CLEANUP: MainActivity contentIntent(#0) creator mismatch"
                }
                am.cancel(mainContentPiBefore)
                mainContentPiBefore.cancel()
                check(
                    PendingIntent.getActivity(
                        context,
                        0,
                        mainContentIntent,
                        PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
                    ) == null
                ) {
                    "BLOCKED_CYCLE1_OS7_CLEANUP: Residual MainActivity contentIntent(#0) PI remained"
                }
            }

            if (activeNotif6503 != null) {
                nm.cancel(AlarmHealthWorker.NOTIFICATION_ID)
                delay(100L)
                check(nm.activeNotifications.none { it.id == AlarmHealthWorker.NOTIFICATION_ID }) {
                    "BLOCKED_CYCLE1_OS7_CLEANUP: Notification id=6503 remained active after cancel"
                }
            }
            if (healthPiBefore != null) {
                check(healthPiBefore.creatorPackage == context.packageName && healthPiBefore.creatorUid == expectedUid) {
                    "BLOCKED_CYCLE1_OS7_CLEANUP: AlarmHealthWorker contentIntent(#1) creator mismatch"
                }
                am.cancel(healthPiBefore)
                healthPiBefore.cancel()
                check(
                    PendingIntent.getActivity(
                        context,
                        0,
                        healthContentIntent,
                        PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
                    ) == null
                ) {
                    "BLOCKED_CYCLE1_OS7_CLEANUP: Residual AlarmHealthWorker contentIntent(#1) PI remained"
                }
            }
            recordStage("STAGE_1_TARGETED_CANCEL", "PASS (DE_V1=cleared, showIntent=cleared, FSI=cleared, STOP=cleared, Skip=cleared, Notif6503=cleared, MainPIs=cleared)")

            // Stage 2: Final in-test readback & fail-closed completeness check (Room 38 audit receipt preserved)
            val postAllAlarms = repo.getAll()
            val postDeQueueCount = when (val qState = DirectBootAlarmCache.inspectQueueStorageState(deContext)) {
                is QueueStorageState.Corrupt,
                is QueueStorageState.UnsupportedSchema -> {
                    throw IllegalStateException("BLOCKED_CYCLE1_OS7_CLEANUP: DE Queue unverifiable at post-check: $qState")
                }
                is QueueStorageState.ValidWithItems -> qState.items.count {
                    it.alarmId in targetIds || it.instanceToken.startsWith("d4-v2-token-")
                }
                is QueueStorageState.Absent,
                is QueueStorageState.ValidEmpty -> 0
            }
            val postDeV1 = DirectBootAlarmCache.read(deContext)
            val postAlarmsDump = executeShellOutput(instrumentation, "dumpsys alarm")
            val postAlarmLines = extractActivePendingOsAlarmLinesFromDumpsys(
                output = postAlarmsDump,
                packageName = context.packageName,
                expectedUid = expectedUid
            )
            val postTargetPis = collectRemainingTargetPendingIntents(
                context = context,
                alarmScheduler = alarmScheduler,
                occ = occ9996,
                additionalTriggerTimes = setOfNotNull(preDeV1?.triggerTime)
            )
            val postPkgPiBlocks = extractPackagePendingIntentBlocks(instrumentation, context.packageName)
            val postNotif2004Present = nm?.activeNotifications?.any {
                it.id == NextAlarmNotifier.NOTIFICATION_ID_PERSISTENT
            } == true
            val postNotif6503Present = nm?.activeNotifications?.any {
                it.id == AlarmHealthWorker.NOTIFICATION_ID
            } == true
            val postDefaultSeeded = context.getSharedPreferences("app_prefs", 0)
                .getBoolean("default_alarm_seeded", false)
            val postReceiptCount = receiptDao.count()
            val postReceipts9996 = receiptDao.findByAlarmId(targetAlarmId)
            val auditPreserved =
                postReceiptCount == preReceiptCount &&
                    postReceipts9996 == preReceipts9996 &&
                    postReceipts9996.contains(matchedAuditReceipt)

            verifyPostCleanupCompleteness(
                remainingTargetCeIds = postAllAlarms.map { it.id },
                remainingTargetDeQueueCount = postDeQueueCount,
                deV1SnapshotAlarmId = postDeV1?.alarmId,
                targetAlarmIds = targetIds,
                remainingTargetOsAlarmLines = postAlarmLines,
                remainingTargetPendingIntents = postTargetPis,
                allCeAlarmsEmpty = postAllAlarms.isEmpty(),
                allRemainingPackagePiBlocks = postPkgPiBlocks,
                notif2004Present = postNotif2004Present,
                notif6503Present = postNotif6503Present,
                defaultAlarmSeededFlag = postDefaultSeeded,
                auditReceiptPreserved = auditPreserved,
                failurePrefix = "BLOCKED_CYCLE1_OS7_POST_CHECK"
            )
            recordStage(
                "STAGE_2_FINAL_READBACK",
                "PASS (CE=0, Room38_preserved=$postReceiptCount, DE_V1=null, OS_alarm=0, PI=0, Notif2004=false, Notif6503=false, seeded_guard=true)"
            )
        }
    }

    /**
     * Test-only one-shot recovery for the single residual Cycle 2 OS-4 V2 `show-normal`
     * PendingIntent (`requestCode=91702`, `DirectBootAlarmActivity`, `acx-directboot://show-normal/alarm/9996/v2/...`)
     * left after Gate 5 cleanup halted fail-closed with `d4_isolated_capability_grant.revoked=true`.
     *
     * Strictly fail-closed on Stage 0 prechecks, never executes `pm clear` or bulk cancellation,
     * and verifies byte-for-byte preservation of Room 38 Cycle 1 + Cycle 2 audit receipts.
     */
    @Test
    fun testD4_cleanup_cycle2_showintent_91702_only() {
        runBlocking {
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val context = ApplicationProvider.getApplicationContext<Context>()
            val userManager = context.getSystemService(UserManager::class.java)
            val isUnlocked = userManager?.isUserUnlocked ?: true
            assertTrue("Cycle 2 showIntent recovery MUST execute in RUNNING_UNLOCKED state", isUnlocked)

            val entryPoint = getEntryPoint(context)
            val repo = entryPoint.alarmRepository()
            val db = entryPoint.alarmDatabase()
            val authorityDao = db.scheduleAuthorityDao()
            val durableIntentDao = db.durableOperationIntentDao()
            val sessionDao = db.alarmSessionDao()
            val receiptDao = db.directBootOccurrenceReceiptDao()
            val alarmScheduler = entryPoint.alarmScheduler()
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val nm = context.getSystemService(NotificationManager::class.java)
            val deContext = context.applicationContext.createDeviceProtectedStorageContext()

            val targetAlarmId = 9996L
            val targetIds = setOf(targetAlarmId)
            val expectedUid = context.applicationInfo.uid
            val expectedPackage = context.packageName
            val expectedNotifIds = setOf(
                NextAlarmNotifier.NOTIFICATION_ID_PERSISTENT,
                AlarmHealthWorker.NOTIFICATION_ID,
                1011
            )

            fun queryTableRowCount(tableName: String): Long {
                db.openHelper.readableDatabase.query("SELECT COUNT(*) FROM $tableName").use { cursor ->
                    check(cursor.moveToFirst()) {
                        "BLOCKED_CYCLE2_SHOWINTENT_R1: Failed to read row count for $tableName"
                    }
                    return cursor.getLong(0)
                }
            }

            suspend fun verifyCleanCeAndDeAndOsSurfaces(stageLabel: String) {
                val bootCount = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT)
                check(bootCount == 4) {
                    "BLOCKED_CYCLE2_SHOWINTENT_R1 ($stageLabel): Expected boot_count=4, found $bootCount"
                }
                val defaultSeededFlag = context.getSharedPreferences("app_prefs", 0)
                    .getBoolean("default_alarm_seeded", false)
                check(defaultSeededFlag) {
                    "BLOCKED_CYCLE2_SHOWINTENT_R1 ($stageLabel): default_alarm_seeded must remain true"
                }

                check(repo.getAll().isEmpty() && queryTableRowCount("alarms") == 0L) {
                    "BLOCKED_CYCLE2_SHOWINTENT_R1 ($stageLabel): CE alarms must be empty"
                }
                check(authorityDao.getAllAuthorities().isEmpty() && queryTableRowCount("schedule_authority") == 0L) {
                    "BLOCKED_CYCLE2_SHOWINTENT_R1 ($stageLabel): schedule_authority must be empty"
                }
                check(queryTableRowCount("issue_slots") == 0L) {
                    "BLOCKED_CYCLE2_SHOWINTENT_R1 ($stageLabel): issue_slots must be empty"
                }
                check(queryTableRowCount("issued_occurrences") == 0L) {
                    "BLOCKED_CYCLE2_SHOWINTENT_R1 ($stageLabel): issued_occurrences must be empty"
                }
                check(sessionDao.getActiveSessions().isEmpty() && queryTableRowCount("alarm_sessions") == 0L) {
                    "BLOCKED_CYCLE2_SHOWINTENT_R1 ($stageLabel): alarm_sessions must be empty"
                }
                check(durableIntentDao.getAllIntents().isEmpty() && queryTableRowCount("durable_operation_intent") == 0L) {
                    "BLOCKED_CYCLE2_SHOWINTENT_R1 ($stageLabel): durable_operation_intent must be empty"
                }

                when (val qState = DirectBootAlarmCache.inspectQueueStorageState(deContext)) {
                    is QueueStorageState.Absent,
                    is QueueStorageState.ValidEmpty -> Unit
                    is QueueStorageState.ValidWithItems -> throw IllegalStateException(
                        "BLOCKED_CYCLE2_SHOWINTENT_R1 ($stageLabel): DE Queue must be empty: ${qState.items.map { it.alarmId }}"
                    )
                    is QueueStorageState.Corrupt,
                    is QueueStorageState.UnsupportedSchema -> throw IllegalStateException(
                        "BLOCKED_CYCLE2_SHOWINTENT_R1 ($stageLabel): DE Queue unverifiable: $qState"
                    )
                }

                when (val ledgerState = DirectBootDeliveryLedger.inspectStorageState(deContext)) {
                    is LedgerStorageState.Absent,
                    is LedgerStorageState.ValidEmpty -> Unit
                    is LedgerStorageState.ValidWithRecords -> throw IllegalStateException(
                        "BLOCKED_CYCLE2_SHOWINTENT_R1 ($stageLabel): DeliveryLedger must be empty (${ledgerState.records.size})"
                    )
                    is LedgerStorageState.Corrupt,
                    is LedgerStorageState.UnsupportedSchema -> throw IllegalStateException(
                        "BLOCKED_CYCLE2_SHOWINTENT_R1 ($stageLabel): DeliveryLedger unverifiable: $ledgerState"
                    )
                }

                when (val witnessState = DirectBootFiredWitnessLedger.readWitnesses(deContext)) {
                    is WitnessLedgerState.Absent,
                    is WitnessLedgerState.ValidEmpty -> Unit
                    is WitnessLedgerState.ValidWithRecords -> throw IllegalStateException(
                        "BLOCKED_CYCLE2_SHOWINTENT_R1 ($stageLabel): FiredWitnessLedger must be empty (${witnessState.records.size})"
                    )
                    is WitnessLedgerState.Corrupt,
                    is WitnessLedgerState.UnsupportedSchema -> throw IllegalStateException(
                        "BLOCKED_CYCLE2_SHOWINTENT_R1 ($stageLabel): FiredWitnessLedger unverifiable: $witnessState"
                    )
                }

                when (val ownerState = DirectBootDurableOwnerStore.read(deContext)) {
                    is OwnerReadResult.Success -> {
                        check(
                            ownerState.owner.state == OwnerState.IDLE &&
                                ownerState.owner.activeSession == null &&
                                ownerState.owner.handoverClaim == null
                        ) {
                            "BLOCKED_CYCLE2_SHOWINTENT_R1 ($stageLabel): DurableOwner must be IDLE: ${ownerState.owner}"
                        }
                    }
                    is OwnerReadResult.Absent,
                    is OwnerReadResult.Corrupt,
                    is OwnerReadResult.UnsupportedSchema -> throw IllegalStateException(
                        "BLOCKED_CYCLE2_SHOWINTENT_R1 ($stageLabel): DurableOwner invalid: $ownerState"
                    )
                }

                val deV1 = DirectBootAlarmCache.read(deContext)
                check(deV1 == null) {
                    "BLOCKED_CYCLE2_SHOWINTENT_R1 ($stageLabel): DE V1 scalar must be absent, found $deV1"
                }

                val alarmsDump = executeShellOutput(instrumentation, "dumpsys alarm")
                val pendingAlarmLines = extractActivePendingOsAlarmLinesFromDumpsys(
                    output = alarmsDump,
                    packageName = expectedPackage,
                    expectedUid = expectedUid
                )
                check(pendingAlarmLines.isEmpty()) {
                    "BLOCKED_CYCLE2_SHOWINTENT_R1 ($stageLabel): OS AlarmManager must have 0 pending alarms: ${pendingAlarmLines.joinToString("; ")}"
                }

                val activeNotifs = nm?.activeNotifications.orEmpty().filter { it.id in expectedNotifIds }
                check(activeNotifs.isEmpty()) {
                    "BLOCKED_CYCLE2_SHOWINTENT_R1 ($stageLabel): Notifications 2004/6503/1011 must be absent: ${activeNotifs.map { it.id }}"
                }

                val servicesDump = executeShellOutput(instrumentation, "dumpsys activity services $expectedPackage")
                val audioDump = executeShellOutput(instrumentation, "dumpsys audio")
                assertNoActiveAlarmServiceOrAudioFromDumpsys(
                    servicesDump = servicesDump,
                    audioDump = audioDump,
                    packageName = expectedPackage,
                    expectedUid = expectedUid
                )

                val appOpsOut = executeShellOutput(instrumentation, "appops get $expectedPackage USE_FULL_SCREEN_INTENT")
                check(Regex("""\bUSE_FULL_SCREEN_INTENT:\s*allow\b""").containsMatchIn(appOpsOut)) {
                    "BLOCKED_CYCLE2_SHOWINTENT_R1 ($stageLabel): USE_FULL_SCREEN_INTENT must be allow, got: ${appOpsOut.trim()}"
                }
            }

            fun recordStage(stage: String, detail: String) {
                val entry = "$stage: $detail"
                android.util.Log.i("D4Cycle2ShowIntentR1", entry)
                println("D4Cycle2ShowIntentR1 | $entry")
            }

            // Stage 0: Fail-closed pre-mutation gate
            verifyCleanCeAndDeAndOsSurfaces("STAGE_0_PRECHECK")

            val d4Grant = DirectBootAlarmCache.readD4IsolatedCapability(deContext)
            val preReceiptCount = receiptDao.count()
            val preReceipts9996 = receiptDao.findByAlarmId(targetAlarmId)
            val occ9996 = validateCycle2ShowIntent91702RevokedGrantAndReceipts(
                grant = d4Grant,
                receipts9996 = preReceipts9996,
                allReceiptCount = preReceiptCount
            )

            val prePiBlocks = extractPackagePendingIntentBlocks(instrumentation, expectedPackage)
            val directBootActivityCmp = ComponentName(context, DirectBootAlarmActivity::class.java).flattenToShortString()
            assertOnlyExpectedCycle2ShowIntent91702Residual(
                blocks = prePiBlocks,
                packageName = expectedPackage,
                expectedUid = expectedUid,
                directBootActivityCmp = directBootActivityCmp,
                revokedOcc = occ9996,
                stageLabel = "STAGE_0_PRECHECK"
            )

            val port = createRealV2ShowIntentCleanupPort(context, am)
            val identity = buildValidatedV2ShowIntentIdentity(occ9996)
            val prePiSnapshot = port.lookupShowIntent(identity)
                ?: throw IllegalStateException(
                    "BLOCKED_CYCLE2_SHOWINTENT_R1 (STAGE_0_PRECHECK): FLAG_NO_CREATE lookup returned null for expected 91702 PI"
                )
            check(
                prePiSnapshot.creatorPackage == expectedPackage &&
                    prePiSnapshot.creatorUid == expectedUid &&
                    prePiSnapshot.requestCode == DirectBootV2ShowIntentFactory.SHOW_REQUEST_CODE_V2
            ) {
                "BLOCKED_CYCLE2_SHOWINTENT_R1 (STAGE_0_PRECHECK): Lookup PI creator/rc mismatch: $prePiSnapshot"
            }

            recordStage(
                "STAGE_0_PRECHECK",
                "PASS (CE=0, Room38=$preReceiptCount, DE_Grant=revoked/d4-sess-66ae7956, OS_alarm=0, PI_count=1/rc=91702)"
            )

            // Stage 1: Single-target cancellation of Cycle 2 residual V2 showIntent (91702) ONLY
            val cancelOutcome = cancelV2ShowIntentForOccurrence(
                occ = occ9996,
                expectedPackageName = expectedPackage,
                expectedUid = expectedUid,
                allowAbsent = false,
                failurePrefix = "BLOCKED_CYCLE2_SHOWINTENT_R1",
                port = port
            )
            check(cancelOutcome == V2ShowIntentCancelOutcome.CANCELLED) {
                "BLOCKED_CYCLE2_SHOWINTENT_R1 (STAGE_1): Expected CANCELLED outcome, got $cancelOutcome"
            }
            recordStage("STAGE_1_SINGLE_PI_CANCEL", "PASS (V2 showIntent rc=91702 cancelled and confirmed absent via FLAG_NO_CREATE)")

            // Stage 2: Post-cancellation readback & fail-closed completeness check (Room 38 12-column equality preserved)
            verifyCleanCeAndDeAndOsSurfaces("STAGE_2_FINAL_READBACK")

            val postGrant = DirectBootAlarmCache.readD4IsolatedCapability(deContext)
            check(postGrant == d4Grant && postGrant?.revoked == true) {
                "BLOCKED_CYCLE2_SHOWINTENT_R1 (STAGE_2_FINAL_READBACK): D4 grant mutated unexpectedly"
            }
            val postTargetPis = collectRemainingTargetPendingIntents(
                context = context,
                alarmScheduler = alarmScheduler,
                occ = occ9996,
                additionalTriggerTimes = emptySet()
            )
            val postPkgPiBlocks = extractPackagePendingIntentBlocks(instrumentation, expectedPackage)
            val postReceiptCount = receiptDao.count()
            val postReceipts9996 = receiptDao.findByAlarmId(targetAlarmId)
            val auditPreserved =
                postReceiptCount == preReceiptCount &&
                    postReceipts9996 == preReceipts9996 &&
                    postReceipts9996.size == 2
            val postDefaultSeeded = context.getSharedPreferences("app_prefs", 0)
                .getBoolean("default_alarm_seeded", false)

            verifyPostCleanupCompleteness(
                remainingTargetCeIds = repo.getAll().map { it.id },
                remainingTargetDeQueueCount = 0,
                deV1SnapshotAlarmId = DirectBootAlarmCache.read(deContext)?.alarmId,
                targetAlarmIds = targetIds,
                remainingTargetOsAlarmLines = emptyList(),
                remainingTargetPendingIntents = postTargetPis,
                allCeAlarmsEmpty = true,
                allRemainingPackagePiBlocks = postPkgPiBlocks,
                notif2004Present = nm?.activeNotifications?.any { it.id == NextAlarmNotifier.NOTIFICATION_ID_PERSISTENT } == true,
                notif6503Present = nm?.activeNotifications?.any { it.id == AlarmHealthWorker.NOTIFICATION_ID } == true,
                defaultAlarmSeededFlag = postDefaultSeeded,
                auditReceiptPreserved = auditPreserved,
                failurePrefix = "BLOCKED_CYCLE2_SHOWINTENT_R1_POST_CHECK"
            )

            recordStage(
                "STAGE_2_FINAL_READBACK",
                "PASS (CE=0, Room38_preserved=$postReceiptCount, DE=clean, OS_alarm=0, PI=0, Notif=0, AppOps=allow, seeded_guard=true)"
            )
        }
    }

    /**
     * Test-only scoped recovery for Gate D Cycle 3 OS-5 partial delivery (`d4-sess-9faaff00`,
     * `9996L` delivered during BFU with emergency `am force-stop`, `9999L` successor registered
     * and OS-cancelled).
     *
     * Handles startup worker/observer races after `am instrument` clears `stopped=true`:
     * - Quiesces & cancels unique WorkManager jobs before reading DE/CE snapshot.
     * - Classifies startup state (`A`..`G`, `ALREADY_CLEAN`) and fails closed on drift/corruption.
     * - Retires DE `DirectBootDeliveryLedger` + `DirectBootFiredWitnessLedger` + `DirectBootQueue`
     *   under `DirectBootStorageLock.lock` strictly BEFORE retiring `DirectBootDurableOwner` `V2_ACTIVE -> IDLE`.
     * - Preserves Cycle 1 (`d4-sess-c7d203fc`) and Cycle 2 (`d4-sess-66ae7956`) Room 38 receipts
     *   12/12 byte-for-byte, plus any valid Cycle 3 receipt committed by a startup worker.
     */
    @Test
    fun testD4_cleanup_cycle3_partial_delivery_9faaff00_only() {
        runBlocking {
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val context = ApplicationProvider.getApplicationContext<Context>()
            val userManager = context.getSystemService(UserManager::class.java)
            val isUnlocked = userManager?.isUserUnlocked ?: true
            assertTrue("Cycle 3 partial-delivery recovery MUST execute in RUNNING_UNLOCKED state", isUnlocked)

            // Governance verification: Legacy flags MUST remain untouched & OFF
            val routeAuthority = ProductionSchedulingRouteAuthority()
            check(
                routeAuthority.currentRoute == ProductionSchedulingRoute.LEGACY_ONLY &&
                    !routeAuthority.isOwnerRouteActive() &&
                    !SharedOutputAuthorityGate.getInstance(context).isEnabled &&
                    !DirectBootAlarmReceiver.v2DeliveryCapableProvider() &&
                    !DirectBootAlarmService().v2DeliveryCapableProvider() &&
                    !BootReceiver().v2DeliveryCapableProvider()
            ) {
                "BLOCKED_CYCLE3_GOVERNANCE: Production flags unexpectedly active"
            }

            val entryPoint = getEntryPoint(context)
            val repo = entryPoint.alarmRepository()
            val db = entryPoint.alarmDatabase()
            val authorityDao = db.scheduleAuthorityDao()
            val durableIntentDao = db.durableOperationIntentDao()
            val sessionDao = db.alarmSessionDao()
            val receiptDao = db.directBootOccurrenceReceiptDao()
            val alarmScheduler = entryPoint.alarmScheduler()
            val nextAlarmCalculator = entryPoint.nextAlarmCalculator()
            val nextAlarmNotifier = entryPoint.nextAlarmNotifier()
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val nm = context.getSystemService(NotificationManager::class.java)
            val deContext = context.applicationContext.createDeviceProtectedStorageContext()
            val expectedUid = context.applicationInfo.uid
            val expectedPackage = context.packageName

            fun recordStage(stage: String, detail: String) {
                val entry = "$stage: $detail"
                android.util.Log.i("D4Cycle3Recovery", entry)
                println("D4Cycle3Recovery | $entry")
            }

            fun queryTableRowCount(tableName: String): Long {
                db.openHelper.readableDatabase.query("SELECT COUNT(*) FROM $tableName").use { cursor ->
                    check(cursor.moveToFirst()) {
                        "BLOCKED_CYCLE3_RECOVERY: Failed to query row count for $tableName"
                    }
                    return cursor.getLong(0)
                }
            }

            fun readAllRoom38Receipts(): List<DirectBootOccurrenceReceipt> {
                val sql =
                    "SELECT occurrenceKey, sourceRecordId, recordType, alarmId, triggerTime, generation, " +
                        "instanceToken, restoreEpoch, sourcePayloadHash, consumerOutcome, completionSequence, completedAt " +
                        "FROM direct_boot_occurrence_receipts ORDER BY completedAt ASC, occurrenceKey ASC"
                val out = mutableListOf<DirectBootOccurrenceReceipt>()
                db.openHelper.readableDatabase.query(sql).use { cursor ->
                    while (cursor.moveToNext()) {
                        out.add(
                            DirectBootOccurrenceReceipt(
                                occurrenceKey = cursor.getString(0),
                                sourceRecordId = cursor.getString(1),
                                recordType = cursor.getString(2),
                                alarmId = cursor.getLong(3),
                                triggerTime = cursor.getLong(4),
                                generation = cursor.getInt(5),
                                instanceToken = cursor.getString(6),
                                restoreEpoch = cursor.getLong(7),
                                sourcePayloadHash = cursor.getString(8),
                                consumerOutcome = cursor.getString(9),
                                completionSequence = cursor.getLong(10),
                                completedAt = cursor.getLong(11)
                            )
                        )
                    }
                }
                return out
            }

            // Stage 0a: Verify WorkManager isolation or quiesce & cancel unique background workers
            val isolatedMode = StartupIsolationGate.isIsolated()
            val uniqueWorkNames = listOf(
                BootRescheduleWorker.WORK_NAME,
                "alarm_health_check_now",
                "alarm_health_check",
                "calendar_auto_alarm_refresh",
                "calendar_auto_alarm",
                "holiday_sync"
            )
            val workManager: WorkManager?
            if (isolatedMode) {
                verifyStage0aWorkManagerIsolationOrThrow(
                    context = context,
                    failurePrefix = "BLOCKED_CYCLE3_RECOVERY_IN_FLIGHT"
                )
                workManager = null
                recordStage("STAGE_0_WORKMANAGER_QUIESCE", "PASS (isolated=true, WorkManager uninitialized, workdb absent, 0 jobs)")
            } else {
                val wm = WorkManager.getInstance(context)
                workManager = wm
                val quiesceDeadlineMs = System.currentTimeMillis() + 15_000L
                var stillRunningWorks: List<String> = emptyList()
                while (true) {
                    val running = withContext(Dispatchers.IO) {
                        uniqueWorkNames.filter { name ->
                            wm.getWorkInfosForUniqueWork(name).get().any {
                                it.state == WorkInfo.State.RUNNING
                            }
                        }
                    }
                    stillRunningWorks = running
                    if (running.isEmpty() || System.currentTimeMillis() >= quiesceDeadlineMs) {
                        break
                    }
                    delay(50L)
                }
                check(stillRunningWorks.isEmpty()) {
                    "BLOCKED_CYCLE3_RECOVERY_IN_FLIGHT: WorkManager jobs still RUNNING after quiesce timeout: $stillRunningWorks"
                }
                withContext(Dispatchers.IO) {
                    for (name in uniqueWorkNames) {
                        wm.cancelUniqueWork(name).result.get()
                    }
                    for (name in uniqueWorkNames) {
                        val active = wm.getWorkInfosForUniqueWork(name).get().filter {
                            it.state == WorkInfo.State.RUNNING || it.state == WorkInfo.State.ENQUEUED
                        }
                        check(active.isEmpty()) {
                            "BLOCKED_CYCLE3_RECOVERY_IN_FLIGHT: WorkManager '$name' remained active after cancel: $active"
                        }
                    }
                }
                recordStage("STAGE_0_WORKMANAGER_QUIESCE", "PASS (0 running/enqueued unique works)")
            }

            // Stage 0b: Build real Port backed by live DE/CE/OS/Room38 and execute fail-closed state machine
            val targetSpecs = buildD4TargetSpecs()
            val mainActivityCmp = ComponentName(context, MainActivity::class.java).flattenToShortString()
            val showLaunchCmp = buildShowIntentForIdentityCheck(context).component?.flattenToShortString() ?: mainActivityCmp
            val directBootActivityCmp = ComponentName(context, DirectBootAlarmActivity::class.java).flattenToShortString()
            val directBootServiceCmp = ComponentName(context, DirectBootAlarmService::class.java).flattenToShortString()
            val directBootReceiverCmp = ComponentName(context, DirectBootAlarmReceiver::class.java).flattenToShortString()
            val alarmReceiverCmp = ComponentName(context, AlarmReceiver::class.java).flattenToShortString()
            val skipReceiverCmp = ComponentName(context, SkipNextReceiver::class.java).flattenToShortString()

            fun buildCycle3CanonicalOccurrences(): List<D4IsolatedOccurrenceGrant> {
                return listOf(
                    D4IsolatedOccurrenceGrant(
                        alarmId = CYCLE3_ALARM_1_ID,
                        generation = 1,
                        instanceToken = CYCLE3_TOKEN_9996,
                        triggerTime = CYCLE3_ALARM_1_TRIGGER,
                        restoreEpoch = CYCLE3_RESTORE_EPOCH,
                        admitted = true
                    ),
                    D4IsolatedOccurrenceGrant(
                        alarmId = CYCLE3_ALARM_2_ID,
                        generation = 1,
                        instanceToken = CYCLE3_TOKEN_9999,
                        triggerTime = CYCLE3_ALARM_2_TRIGGER,
                        restoreEpoch = CYCLE3_RESTORE_EPOCH,
                        admitted = false
                    )
                )
            }

            fun captureLiveSnapshot(): Cycle3StateSnapshot {
                val bootCount = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
                val defaultSeeded = context.getSharedPreferences("app_prefs", 0)
                    .getBoolean("default_alarm_seeded", false)
                val appOpsOut = executeShellOutput(instrumentation, "appops get $expectedPackage USE_FULL_SCREEN_INTENT")
                val appOpsAllow = Regex("""\bUSE_FULL_SCREEN_INTENT:\s*allow\b""").containsMatchIn(appOpsOut)
                val runningWorks = if (workManager != null) {
                    uniqueWorkNames.filter { name ->
                        workManager.getWorkInfosForUniqueWork(name).get().any { it.state == WorkInfo.State.RUNNING }
                    }
                } else {
                    listOfNotNull(StartupIsolationGate.peekUnexpectedWorkerViolation())
                }

                val dePrefs = deContext.getSharedPreferences(DirectBootDeliveryLedger.PREFS_NAME, Context.MODE_PRIVATE)
                val rawGrantPresent = dePrefs.contains(DirectBootAlarmCache.KEY_D4_ISOLATED_CAPABILITY)
                val grant = DirectBootAlarmCache.readD4IsolatedCapability(deContext)
                val grantRawCorrupt = rawGrantPresent && grant == null

                val queueState = DirectBootAlarmCache.inspectQueueStorageState(deContext)
                val ledgerState = DirectBootDeliveryLedger.inspectStorageState(deContext)
                val witnessState = DirectBootFiredWitnessLedger.readWitnesses(deContext)
                val ownerState = DirectBootDurableOwnerStore.read(deContext)
                val markerState = DirectBootRegistrationMarker.read(deContext)
                val missedState = DirectBootMissedStore.inspectStorageState(deContext)
                val deV1 = DirectBootAlarmCache.read(deContext)
                val ceTakeoverState = DirectBootCeTakeoverStore.inspectStorageState(context)

                val ceAlarms = runBlocking { repo.getAll() }
                val receipts = readAllRoom38Receipts()

                val canonicalOccs = grant?.allowedOccurrences ?: buildCycle3CanonicalOccurrences()
                val v2ShowIds = mutableSetOf<Long>()
                val v2NormalIds = mutableSetOf<Long>()
                val otherTargetPiIds = mutableSetOf<Long>()

                for (occ in canonicalOccs) {
                    if (lookupV2ShowIntentPendingIntent(context, occ) != null) {
                        v2ShowIds.add(occ.alarmId)
                    }
                    val v2Id = DirectBootV2NormalIntentIdentity(
                        alarmId = occ.alarmId,
                        generation = occ.generation,
                        instanceToken = occ.instanceToken,
                        triggerTime = occ.triggerTime,
                        restoreEpoch = occ.restoreEpoch
                    )
                    if (v2Id.lookupPendingIntentForCancel(context) != null) {
                        v2NormalIds.add(occ.alarmId)
                    }
                    val hasAnyOtherTargetPi =
                        alarmScheduler.lookupTokenizedPendingIntentForCancel(occ.alarmId, occ.instanceToken) != null ||
                            lookupCanonicalV1AlarmReceiverPendingIntent(context, occ.alarmId) != null ||
                            lookupTargetShowIntentPendingIntent(context, occ.alarmId) != null ||
                            lookupSkipNextPendingIntent(context, occ.alarmId, occ.triggerTime) != null ||
                            run {
                                val (fsiRc, fsiIntent) = buildDirectBootActivityFsiPair(context, occ)
                                PendingIntent.getActivity(context, fsiRc, fsiIntent, PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE) != null
                            } ||
                            run {
                                val (stopRc, stopIntent) = buildDirectBootStopServicePair(context, occ)
                                PendingIntent.getService(context, stopRc, stopIntent, PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE) != null
                            }
                    if (hasAnyOtherTargetPi) {
                        otherTargetPiIds.add(occ.alarmId)
                    }
                }

                val alarmsDump = executeShellOutput(instrumentation, "dumpsys alarm")
                val pendingOsAlarmLines = extractActivePendingOsAlarmLinesFromDumpsys(
                    output = alarmsDump,
                    packageName = expectedPackage,
                    expectedUid = expectedUid
                )
                val hasUnknownOsAlarm = pendingOsAlarmLines.any { line ->
                    !line.contains("acx-directboot://normal/alarm/9996/") &&
                        !line.contains("acx-directboot://normal/alarm/9999/") &&
                        !line.contains("acx-directboot://show-normal/alarm/9996/") &&
                        !line.contains("acx-directboot://show-normal/alarm/9999/") &&
                        !Regex("""\brequestCode=(?:9996|9999|91701|91702)\b""").containsMatchIn(line)
                }

                val pkgPiBlocks = extractPackagePendingIntentBlocks(instrumentation, expectedPackage)
                val recognizedComponents = setOf(
                    mainActivityCmp,
                    showLaunchCmp,
                    directBootActivityCmp,
                    directBootServiceCmp,
                    directBootReceiverCmp,
                    alarmReceiverCmp,
                    skipReceiverCmp
                )
                var unownedPiCount = 0
                for (block in pkgPiBlocks) {
                    val matchesKnownCmp = recognizedComponents.any { block.contains("cmp=$it") }
                    val isKnownMainOrHealth = block.contains("cmp=$mainActivityCmp") &&
                        (block.contains("requestIntent=flg=0x20000000 ") || block.contains("dat=acx://navigate/settings"))
                    val isKnownTargetPi = canonicalOccs.any { occ ->
                        val v2Id = DirectBootV2NormalIntentIdentity(
                            occ.alarmId, occ.generation, occ.instanceToken, occ.triggerTime, occ.restoreEpoch
                        )
                        val v2Uri = v2Id.toUriString()
                        val showUri = DirectBootV2ShowIntentFactory.createShowUriString(v2Id)
                        block.contains("dat=$v2Uri") ||
                            block.contains("dat=$showUri") ||
                            block.contains("dat=acx://skip_alarm/${occ.alarmId}/") ||
                            block.contains("dat=acx-directboot-activity://alarm/${occ.alarmId}/") ||
                            block.contains("dat=acx-directboot-stop://alarm/${occ.alarmId}/") ||
                            (block.contains("cmp=$alarmReceiverCmp") && Regex("""\brequestCode=${occ.alarmId}\b""").containsMatchIn(block)) ||
                            (block.contains("cmp=$showLaunchCmp") && Regex("""\brequestCode=${occ.alarmId}\b""").containsMatchIn(block))
                    }
                    if (!matchesKnownCmp || (!isKnownMainOrHealth && !isKnownTargetPi)) {
                        unownedPiCount++
                    }
                }

                val activeNotifs = nm?.activeNotifications.orEmpty()
                val notif2004Present = activeNotifs.any { it.id == NextAlarmNotifier.NOTIFICATION_ID_PERSISTENT }
                val notif6503Present = activeNotifs.any { it.id == AlarmHealthWorker.NOTIFICATION_ID }
                val notif1011Present = activeNotifs.any { it.id == 1011 }

                val servicesDump = executeShellOutput(instrumentation, "dumpsys activity services $expectedPackage")
                val audioDump = executeShellOutput(instrumentation, "dumpsys audio")
                val activeServiceOrAudio = runCatching {
                    assertNoActiveAlarmServiceOrAudioFromDumpsys(
                        servicesDump = servicesDump,
                        audioDump = audioDump,
                        packageName = expectedPackage,
                        expectedUid = expectedUid
                    )
                    false
                }.getOrElse { true }

                return Cycle3StateSnapshot(
                    bootCount = bootCount,
                    userUnlocked = userManager?.isUserUnlocked ?: true,
                    routeLegacyOnly = routeAuthority.currentRoute == ProductionSchedulingRoute.LEGACY_ONLY &&
                        !routeAuthority.isOwnerRouteActive(),
                    sharedGateEnabled = SharedOutputAuthorityGate.getInstance(context).isEnabled,
                    v2DeliveryCapableEnabled = DirectBootAlarmReceiver.v2DeliveryCapableProvider() ||
                        DirectBootAlarmService().v2DeliveryCapableProvider() ||
                        BootReceiver().v2DeliveryCapableProvider(),
                    defaultAlarmSeeded = defaultSeeded,
                    appOpsFullScreenAllow = appOpsAllow,
                    runningWorkNames = runningWorks,
                    grant = grant,
                    grantRawCorrupt = grantRawCorrupt,
                    queueState = queueState,
                    deliveryLedgerState = ledgerState,
                    witnessLedgerState = witnessState,
                    durableOwnerResult = ownerState,
                    markerResult = markerState,
                    missedStoreState = missedState,
                    deV1Snapshot = deV1,
                    ceTakeoverState = ceTakeoverState,
                    ceAlarms = ceAlarms,
                    allRoom38Receipts = receipts,
                    targetV2ShowIntentIds = v2ShowIds,
                    targetV2NormalPiIds = v2NormalIds,
                    targetOtherPiIds = otherTargetPiIds,
                    otherSessionPiCount = unownedPiCount,
                    hasUnknownTargetOsAlarm = hasUnknownOsAlarm,
                    notif2004Present = notif2004Present,
                    notif6503Present = notif6503Present,
                    notif1011Present = notif1011Present,
                    activeServiceOrAudioDetected = activeServiceOrAudio,
                    allowUnrelatedSurvivors = false
                )
            }

            // On the dedicated test AVD pre-check, refuse if any unrecognized non-Cycle3 PI exists
            val initialProbe = captureLiveSnapshot()
            check(initialProbe.otherSessionPiCount == 0) {
                "BLOCKED_CYCLE3_RECOVERY: Unexpected non-Cycle3 PendingIntent(s) detected: count=${initialProbe.otherSessionPiCount}"
            }
            check(
                queryTableRowCount("schedule_authority") == 0L &&
                    queryTableRowCount("issue_slots") == 0L &&
                    queryTableRowCount("issued_occurrences") == 0L &&
                    queryTableRowCount("alarm_sessions") == 0L &&
                    queryTableRowCount("durable_operation_intent") == 0L
            ) {
                "BLOCKED_CYCLE3_RECOVERY: Non-empty V2 owner authority/session tables on AVD"
            }

            val v2ShowPort = createRealV2ShowIntentCleanupPort(context, am)
            val realPort = object : Cycle3PartialDeliveryPort {
                override fun readSnapshot(): Cycle3StateSnapshot = captureLiveSnapshot()

                override fun cancelTargetOsAndPendingIntents(
                    snapshot: Cycle3StateSnapshot,
                    occs: List<D4IsolatedOccurrenceGrant>
                ): List<String> {
                    val cancelled = mutableListOf<String>()
                    for (occ in occs) {
                        val showRes = cancelV2ShowIntentForOccurrence(
                            occ = occ,
                            expectedPackageName = expectedPackage,
                            expectedUid = expectedUid,
                            allowAbsent = true,
                            failurePrefix = "BLOCKED_CYCLE3_RECOVERY",
                            port = v2ShowPort
                        )
                        if (showRes == V2ShowIntentCancelOutcome.CANCELLED) {
                            cancelled.add("v2ShowNormal(${occ.alarmId})")
                        }
                        val v2Identity = DirectBootV2NormalIntentIdentity(
                            alarmId = occ.alarmId,
                            generation = occ.generation,
                            instanceToken = occ.instanceToken,
                            triggerTime = occ.triggerTime,
                            restoreEpoch = occ.restoreEpoch
                        )
                        val v2Pi = v2Identity.lookupPendingIntentForCancel(context)
                        if (v2Pi != null) {
                            check(v2Pi.creatorPackage == expectedPackage && v2Pi.creatorUid == expectedUid) {
                                "BLOCKED_CYCLE3_RECOVERY: V2 normal PI creator mismatch for ${occ.alarmId}"
                            }
                            am.cancel(v2Pi)
                            v2Pi.cancel()
                            check(v2Identity.lookupPendingIntentForCancel(context) == null) {
                                "BLOCKED_CYCLE3_RECOVERY: Residual V2 normal PI remained for ${occ.alarmId}"
                            }
                            cancelled.add("v2Normal(${occ.alarmId})")
                        }
                        val tokPi = alarmScheduler.lookupTokenizedPendingIntentForCancel(occ.alarmId, occ.instanceToken)
                        if (tokPi != null) {
                            check(tokPi.creatorPackage == expectedPackage && tokPi.creatorUid == expectedUid) {
                                "BLOCKED_CYCLE3_RECOVERY: Tokenized V1 PI creator mismatch for ${occ.alarmId}"
                            }
                            am.cancel(tokPi)
                            tokPi.cancel()
                            check(alarmScheduler.lookupTokenizedPendingIntentForCancel(occ.alarmId, occ.instanceToken) == null) {
                                "BLOCKED_CYCLE3_RECOVERY: Residual tokenized V1 PI remained for ${occ.alarmId}"
                            }
                            cancelled.add("tokenizedV1(${occ.alarmId})")
                        }
                        if (alarmScheduler.applyRawOsCancel(occ.alarmId)) {
                            cancelled.add("v1RawOsCancel(${occ.alarmId})")
                        }
                        cancelTargetShowIntentPendingIntent(context, am, occ.alarmId)
                        cancelTargetDirectBootDeliveryPendingIntents(context, am, occ)
                        cancelTargetSkipNextPendingIntents(
                            context = context,
                            am = am,
                            alarmId = occ.alarmId,
                            triggerTimes = setOfNotNull(
                                occ.triggerTime,
                                snapshot.ceAlarms.firstOrNull { it.id == occ.alarmId }?.nextTriggerTime
                            )
                        )
                    }
                    if (shouldClearDeV1ScalarForTargets(snapshot.deV1Snapshot?.alarmId, CYCLE3_TARGET_IDS)) {
                        DirectBootAlarmCache.removeIfMatches(deContext, snapshot.deV1Snapshot!!.alarmId)
                        check(DirectBootAlarmCache.read(deContext) == null) {
                            "BLOCKED_CYCLE3_RECOVERY: Residual DE V1 scalar remained"
                        }
                        cancelled.add("deV1(${snapshot.deV1Snapshot.alarmId})")
                    }
                    return cancelled
                }

                override fun retireDeDeliveryLedgerTargets(): Int {
                    synchronized(DirectBootStorageLock.lock) {
                        val state = DirectBootDeliveryLedger.inspectStorageState(deContext)
                        return when (state) {
                            is LedgerStorageState.Absent,
                            is LedgerStorageState.ValidEmpty -> 0
                            is LedgerStorageState.Corrupt -> throw IllegalStateException(
                                "BLOCKED_CYCLE3_RECOVERY: DeliveryLedger corrupt: ${state.reason}"
                            )
                            is LedgerStorageState.UnsupportedSchema -> throw IllegalStateException(
                                "BLOCKED_CYCLE3_RECOVERY: DeliveryLedger unsupported schema: ${state.foundVersion}"
                            )
                            is LedgerStorageState.ValidWithRecords -> {
                                val (targets, remaining) = state.records.partition {
                                    isCycle3TargetDeliveryRecord(it)
                                }
                                if (targets.isEmpty()) return 0
                                val json = DirectBootDeliveryLedger.serializeRecordsToJson(remaining)
                                val committed = DirectBootDeliveryLedger.getDePrefs(deContext)
                                    .edit()
                                    .putString(DirectBootDeliveryLedger.KEY_DELIVERY_LEDGER_PAYLOAD, json)
                                    .commit()
                                check(committed) {
                                    "BLOCKED_CYCLE3_RECOVERY: Failed to commit DeliveryLedger retirement"
                                }
                                val readback = DirectBootDeliveryLedger.inspectStorageState(deContext)
                                check(readback is LedgerStorageState.ValidEmpty || readback is LedgerStorageState.ValidWithRecords) {
                                    "BLOCKED_CYCLE3_RECOVERY: DeliveryLedger readback invalid: $readback"
                                }
                                val remainingReadback = (readback as? LedgerStorageState.ValidWithRecords)?.records.orEmpty()
                                check(remainingReadback.none { isCycle3TargetDeliveryRecord(it) } && remainingReadback == remaining) {
                                    "BLOCKED_CYCLE3_RECOVERY: DeliveryLedger readback mismatch after target retirement"
                                }
                                targets.size
                            }
                        }
                    }
                }

                override fun retireDeWitnessLedgerTargets(): Int {
                    synchronized(DirectBootStorageLock.lock) {
                        val state = DirectBootFiredWitnessLedger.readWitnesses(deContext)
                        return when (state) {
                            is WitnessLedgerState.Absent,
                            is WitnessLedgerState.ValidEmpty -> 0
                            is WitnessLedgerState.Corrupt -> throw IllegalStateException(
                                "BLOCKED_CYCLE3_RECOVERY: FiredWitnessLedger corrupt: ${state.reason}"
                            )
                            is WitnessLedgerState.UnsupportedSchema -> throw IllegalStateException(
                                "BLOCKED_CYCLE3_RECOVERY: FiredWitnessLedger unsupported schema: ${state.foundVersion}"
                            )
                            is WitnessLedgerState.ValidWithRecords -> {
                                val targets = state.records.filter { isCycle3TargetWitnessRecord(it) }
                                for (rec in targets) {
                                    val ackRes = DirectBootFiredWitnessLedger.acknowledgeWitness(deContext, rec.recordId)
                                    check(ackRes is WitnessAckResult.Acknowledged) {
                                        "BLOCKED_CYCLE3_RECOVERY: FiredWitness ACK failed for ${rec.recordId}: $ackRes"
                                    }
                                }
                                targets.size
                            }
                        }
                    }
                }

                override fun removeDeQueueTargets(): Int {
                    synchronized(DirectBootStorageLock.lock) {
                        val grant = DirectBootAlarmCache.readD4IsolatedCapability(deContext)
                        if (grant == null || grant.revoked) return 0
                        return when (val res = DirectBootAlarmCache.removeD4QueueItemsExact(deContext)) {
                            is D4ExactCleanupResult.Removed -> res.removedCount
                            is D4ExactCleanupResult.NothingToRemove -> 0
                            is D4ExactCleanupResult.Blocked -> throw IllegalStateException(
                                "BLOCKED_CYCLE3_RECOVERY: DE Queue exact cleanup blocked: ${res.reason}"
                            )
                            is D4ExactCleanupResult.PersistenceFailed -> throw IllegalStateException(
                                "BLOCKED_CYCLE3_RECOVERY: DE Queue exact cleanup failed: ${res.reason}"
                            )
                        }
                    }
                }

                override fun readDeliveryLedgerTargetCountLocked(): Int {
                    synchronized(DirectBootStorageLock.lock) {
                        return when (val state = DirectBootDeliveryLedger.inspectStorageState(deContext)) {
                            is LedgerStorageState.Absent,
                            is LedgerStorageState.ValidEmpty -> 0
                            is LedgerStorageState.ValidWithRecords -> state.records.count { isCycle3TargetDeliveryRecord(it) }
                            is LedgerStorageState.Corrupt -> throw IllegalStateException(
                                "BLOCKED_CYCLE3_RECOVERY: DeliveryLedger corrupt before Owner CAS: ${state.reason}"
                            )
                            is LedgerStorageState.UnsupportedSchema -> throw IllegalStateException(
                                "BLOCKED_CYCLE3_RECOVERY: DeliveryLedger unsupported schema before Owner CAS: ${state.foundVersion}"
                            )
                        }
                    }
                }

                override fun retireDurableOwnerV2ActiveToIdle(): String {
                    synchronized(DirectBootStorageLock.lock) {
                        val ledgerTargetCount = readDeliveryLedgerTargetCountLocked()
                        check(ledgerTargetCount == 0) {
                            "BLOCKED_CYCLE3_OWNER_ORDER: Cannot retire DurableOwner while DeliveryLedger retains $ledgerTargetCount Cycle 3 record(s)"
                        }
                        val ownerRead = DirectBootDurableOwnerStore.read(deContext)
                        val currentOwner = (ownerRead as? OwnerReadResult.Success)?.owner
                            ?: throw IllegalStateException("BLOCKED_CYCLE3_RECOVERY: DurableOwner invalid before CAS: $ownerRead")
                        if (currentOwner.state == OwnerState.IDLE) {
                            check(currentOwner.activeSession == null && currentOwner.handoverClaim == null) {
                                "BLOCKED_CYCLE3_RECOVERY: IDLE DurableOwner carries unexpected session/claim: $currentOwner"
                            }
                            return "ALREADY_IDLE(seq=${currentOwner.ownerSeq})"
                        }
                        check(currentOwner.state == OwnerState.V2_ACTIVE) {
                            "BLOCKED_CYCLE3_RECOVERY_IN_FLIGHT: DurableOwner not V2_ACTIVE (${currentOwner.state})"
                        }
                        val sess = currentOwner.activeSession
                        check(
                            sess != null &&
                                sess.alarmId == CYCLE3_ALARM_1_ID &&
                                sess.generation == 1 &&
                                sess.instanceToken == CYCLE3_TOKEN_9996 &&
                                sess.triggerTime == CYCLE3_ALARM_1_TRIGGER &&
                                sess.restoreEpoch == CYCLE3_RESTORE_EPOCH
                        ) {
                            "BLOCKED_CYCLE3_RECOVERY: DurableOwner activeSession identity mismatch: $sess"
                        }
                        val idleOwner = DirectBootDurableOwnerStore.createInitialIdle(
                            bootProvenance = currentOwner.bootProvenance,
                            nowEpochMs = System.currentTimeMillis()
                        )
                        val writeRes = DirectBootDurableOwnerStore.write(
                            context = deContext,
                            owner = idleOwner,
                            expectedOwnerSeq = currentOwner.ownerSeq
                        )
                        check(writeRes is OwnerWriteResult.Success) {
                            "BLOCKED_CYCLE3_OWNER_CAS: Failed to CAS retire DurableOwner from seq=${currentOwner.ownerSeq}: $writeRes"
                        }
                        return "RETIRED_V2_ACTIVE_TO_IDLE(${currentOwner.ownerSeq}->${writeRes.owner.ownerSeq})"
                    }
                }

                override fun retireRegistrationMarkerTarget(): String {
                    synchronized(DirectBootStorageLock.lock) {
                        val markerRead = DirectBootRegistrationMarker.read(deContext)
                        val marker = (markerRead as? MarkerReadResult.Success)?.marker
                            ?: throw IllegalStateException("BLOCKED_CYCLE3_RECOVERY: RegistrationMarker invalid before CAS: $markerRead")
                        check(
                            marker.mainState == RegistrationMainState.IDLE &&
                                marker.cancellingTarget == null &&
                                marker.registeringTarget == null
                        ) {
                            "BLOCKED_CYCLE3_RECOVERY_IN_FLIGHT: RegistrationMarker not IDLE: $marker"
                        }
                        val active = marker.activeIdentity
                            ?: return "ALREADY_NULL(opSeq=${marker.opSeq})"
                        check(isCycle3TargetMarkerIdentity(active)) {
                            "BLOCKED_CYCLE3_RECOVERY: RegistrationMarker activeIdentity mismatch: $active"
                        }
                        val cleanMarker = DirectBootRegistrationMarker.createInitialIdle(
                            activeIdentity = null,
                            bootProvenance = marker.bootProvenance,
                            nowEpochMs = System.currentTimeMillis()
                        )
                        val writeRes = DirectBootRegistrationMarker.write(
                            context = deContext,
                            marker = cleanMarker,
                            expectedOpSeq = marker.opSeq
                        )
                        check(writeRes is MarkerWriteResult.Success) {
                            "BLOCKED_CYCLE3_MARKER_CAS: Failed to CAS retire RegistrationMarker from opSeq=${marker.opSeq}: $writeRes"
                        }
                        return "RETIRED_ACTIVE_IDENTITY(${marker.opSeq}->${writeRes.marker.opSeq})"
                    }
                }

                override fun revokeCycle3Grant(): Boolean {
                    synchronized(DirectBootStorageLock.lock) {
                        val grant = DirectBootAlarmCache.readD4IsolatedCapability(deContext) ?: return false
                        if (grant.revoked) return true
                        check(grant.sessionToken == CYCLE3_SESSION_TOKEN) {
                            "BLOCKED_CYCLE3_RECOVERY: Refused revoke for unexpected sessionToken=${grant.sessionToken}"
                        }
                        check(DirectBootAlarmCache.revokeD4IsolatedCapability(deContext)) {
                            "BLOCKED_CYCLE3_RECOVERY: revokeD4IsolatedCapability returned false"
                        }
                        val postGrant = DirectBootAlarmCache.readD4IsolatedCapability(deContext)
                        check(postGrant != null && postGrant.revoked) {
                            "BLOCKED_CYCLE3_RECOVERY: D4 grant readback not revoked"
                        }
                        return true
                    }
                }

                override fun releaseTargetCeTakeoverRecords(): Int {
                    synchronized(DirectBootCeTakeoverStore.ceStorageLock) {
                        return when (val ceState = DirectBootCeTakeoverStore.inspectStorageState(context)) {
                            is CeTakeoverStorageState.Absent,
                            is CeTakeoverStorageState.ValidEmpty -> 0
                            is CeTakeoverStorageState.ValidWithRecords -> {
                                val targets = ceState.records.filter { isCycle3TargetCeTakeoverRecord(it) }
                                for (rec in targets) {
                                    val rel = DirectBootCeTakeoverStore.releaseSlotWithResult(context, rec.occurrenceKey)
                                    check(rel is CeSlotReleaseResult.Released || rel is CeSlotReleaseResult.AlreadyAbsent) {
                                        "BLOCKED_CYCLE3_RECOVERY: Failed to release CE takeover slot ${rec.occurrenceKey}: $rel"
                                    }
                                }
                                targets.size
                            }
                            else -> throw IllegalStateException(
                                "BLOCKED_CYCLE3_RECOVERY: CeTakeoverStore unverifiable: $ceState"
                            )
                        }
                    }
                }

                override fun deleteTargetCeAlarmsWithRoom38Toctou(
                    expectedCycle1: DirectBootOccurrenceReceipt,
                    expectedCycle2: DirectBootOccurrenceReceipt,
                    expectedValidCycle3: DirectBootOccurrenceReceipt?
                ): Int {
                    var deletedCount = 0
                    runBlocking {
                        val liveGrant = DirectBootAlarmCache.readD4IsolatedCapability(deContext)
                        db.withTransaction {
                            val currentReceipts = readAllRoom38Receipts()
                            check(isExpectedCycle1And2Room38Intact(currentReceipts)) {
                                "BLOCKED_CYCLE3_TOCTOU: Cycle 1 or Cycle 2 Room 38 receipt altered before CE delete"
                            }
                            if (expectedValidCycle3 != null) {
                                check(currentReceipts.singleOrNull { it.occurrenceKey == expectedValidCycle3.occurrenceKey } == expectedValidCycle3) {
                                    "BLOCKED_CYCLE3_TOCTOU: Valid Cycle 3 Room 38 receipt altered before CE delete"
                                }
                            }
                            for (spec in targetSpecs) {
                                val existingCe = repo.getById(spec.alarmId) ?: continue
                                val occ = liveGrant?.allowedOccurrences?.singleOrNull { it.alarmId == spec.alarmId }
                                    ?: throw IllegalStateException("BLOCKED_CYCLE3_TOCTOU: Grant missing ${spec.alarmId}")
                                check(
                                    !existingCe.isQuickAlarm &&
                                        existingCe.label == spec.expectedLabel &&
                                        existingCe.hour == spec.expectedHour &&
                                        existingCe.minute == spec.expectedMinute &&
                                        existingCe.generation == occ.generation &&
                                        (existingCe.nextTriggerTime == occ.triggerTime ||
                                            isValidD4RolloverTrigger(
                                                alarm = existingCe,
                                                occ = occ,
                                                expectedHour = spec.expectedHour,
                                                expectedMinute = spec.expectedMinute,
                                                calculator = nextAlarmCalculator,
                                                nowMs = System.currentTimeMillis()
                                            ))
                                ) {
                                    "BLOCKED_CYCLE3_RECOVERY: CE alarm ownership/rollover mismatch for ${spec.alarmId}: $existingCe"
                                }
                                repo.deleteById(spec.alarmId)
                                check(repo.getById(spec.alarmId) == null) {
                                    "BLOCKED_CYCLE3_RECOVERY: Residual CE alarm ${spec.alarmId} after delete"
                                }
                                deletedCount++
                            }
                        }
                    }
                    return deletedCount
                }

                override fun cleanupNotificationsWithA2Ordering(
                    remainingAllCeIds: List<Long>,
                    remainingEnabledCeIds: List<Long>,
                    targetIds: Set<Long>,
                    deV1AlarmId: Long?
                ): SharedCleanupDecision {
                    val decision = evaluateSharedNotificationCleanupEligibility(
                        remainingAllAlarmIds = remainingAllCeIds,
                        remainingEnabledAlarmIds = remainingEnabledCeIds,
                        targetAlarmIds = targetIds,
                        deV1SnapshotAlarmId = deV1AlarmId
                    )
                    val mainContentIntent = buildMainNotificationContentIntent(context)
                    val canonicalOccs = buildCycle3CanonicalOccurrences()
                    val notifPort = object : Notif2004CleanupPort {
                        override fun readActiveNotif2004(): Notif2004Snapshot? {
                            val sbn = nm?.activeNotifications?.firstOrNull {
                                it.id == NextAlarmNotifier.NOTIFICATION_ID_PERSISTENT
                            } ?: return null
                            val notif = sbn.notification
                            return Notif2004Snapshot(
                                notificationId = sbn.id,
                                packageName = sbn.packageName,
                                uid = sbn.uid,
                                contentIntentPackage = notif.contentIntent?.creatorPackage,
                                contentIntentUid = notif.contentIntent?.creatorUid,
                                contentIntentIdentity = notif.contentIntent,
                                actions = notif.actions.orEmpty().map { action ->
                                    val actionPi = action.actionIntent
                                    Notif2004ActionPiSnapshot(
                                        creatorPackage = actionPi?.creatorPackage,
                                        creatorUid = actionPi?.creatorUid,
                                        piIdentity = actionPi
                                    )
                                }
                            )
                        }

                        override fun readMainContentPiIdentity(): Any? {
                            return PendingIntent.getActivity(
                                context,
                                0,
                                mainContentIntent,
                                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
                            )
                        }

                        override fun readAllowedTargetSkipPiIdentities(): Set<Any> {
                            return canonicalOccs.mapNotNull { occ ->
                                lookupSkipNextPendingIntent(context, occ.alarmId, occ.triggerTime)
                            }.toSet()
                        }

                        override fun stopObserving() {
                            nextAlarmNotifier.stopObserving()
                        }

                        override fun dismissNotif2004() {
                            nextAlarmNotifier.dismiss()
                        }

                        override fun sleepStep(stepMs: Long) {
                            Thread.sleep(stepMs)
                        }

                        override fun nowMs(): Long = System.currentTimeMillis()

                        override fun cancelTargetSkipPis() {
                            for (occ in canonicalOccs) {
                                cancelTargetSkipNextPendingIntents(
                                    context = context,
                                    am = am,
                                    alarmId = occ.alarmId,
                                    triggerTimes = setOf(occ.triggerTime)
                                )
                            }
                        }
                    }

                    runNotif2004ThenCancelSkipPiOrdering(
                        allowClearNotif2004AndMainPi0 = decision.allowClearNotif2004AndMainPi0,
                        expectedPackageName = expectedPackage,
                        expectedUid = expectedUid,
                        expectedNotifId = NextAlarmNotifier.NOTIFICATION_ID_PERSISTENT,
                        timeoutMs = 5_000L,
                        pollIntervalMs = 50L,
                        port = notifPort
                    )

                    if (decision.allowClearNotif2004AndMainPi0) {
                        val mainContentPi = PendingIntent.getActivity(
                            context,
                            0,
                            mainContentIntent,
                            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
                        )
                        if (mainContentPi != null) {
                            check(mainContentPi.creatorPackage == expectedPackage && mainContentPi.creatorUid == expectedUid) {
                                "BLOCKED_CYCLE3_RECOVERY: MainActivity contentIntent(#0) creator mismatch"
                            }
                            am.cancel(mainContentPi)
                            mainContentPi.cancel()
                        }
                    }

                    if (decision.allowClearNotif6503AndHealthPi1) {
                        val activeNotif6503 = nm?.activeNotifications?.firstOrNull {
                            it.id == AlarmHealthWorker.NOTIFICATION_ID
                        }
                        val healthIntent = buildAlarmHealthContentIntent(context)
                        val healthPi = PendingIntent.getActivity(
                            context,
                            0,
                            healthIntent,
                            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
                        )
                        validateNotification6503OwnershipState(
                            notif6503Present = activeNotif6503 != null,
                            channelId = activeNotif6503?.notification?.channelId,
                            contentIntentPackage = activeNotif6503?.notification?.contentIntent?.creatorPackage,
                            contentIntentUid = activeNotif6503?.notification?.contentIntent?.creatorUid,
                            contentIntentMatchesExpectedHealthPi = activeNotif6503 == null ||
                                (healthPi != null && activeNotif6503.notification.contentIntent == healthPi),
                            expectedPackageName = expectedPackage,
                            expectedUid = expectedUid
                        )
                        if (activeNotif6503 != null) {
                            nm.cancel(AlarmHealthWorker.NOTIFICATION_ID)
                            Thread.sleep(100L)
                        }
                        if (healthPi != null) {
                            check(healthPi.creatorPackage == expectedPackage && healthPi.creatorUid == expectedUid) {
                                "BLOCKED_CYCLE3_RECOVERY: AlarmHealthWorker contentIntent(#1) creator mismatch"
                            }
                            am.cancel(healthPi)
                            healthPi.cancel()
                        }
                        if (nm?.activeNotifications?.any { it.id == 1011 } == true) {
                            nm.cancel(1011)
                        }
                    }
                    return decision
                }
            }

            val recoveryOutcome = executeCycle3PartialDeliveryRecovery(port = realPort)
            recordStage(
                "STAGE_1_RECOVERY_EXECUTION",
                "class=${recoveryOutcome.classification.startupClass}, mutated=${recoveryOutcome.mutated}, log=${recoveryOutcome.executionLog.joinToString(";")}"
            )

            // Final independent readback inside test
            val postSnapshot = captureLiveSnapshot()
            check(postSnapshot.otherSessionPiCount == 0 && !postSnapshot.hasUnknownTargetOsAlarm) {
                "BLOCKED_CYCLE3_POST_CHECK: Residual unknown OS alarm or package PI detected"
            }
            check(
                queryTableRowCount("schedule_authority") == 0L &&
                    queryTableRowCount("issue_slots") == 0L &&
                    queryTableRowCount("issued_occurrences") == 0L &&
                    queryTableRowCount("alarm_sessions") == 0L &&
                    queryTableRowCount("durable_operation_intent") == 0L
            ) {
                "BLOCKED_CYCLE3_POST_CHECK: V2 owner authority/session tables not empty"
            }
            val canonicalOccs = buildCycle3CanonicalOccurrences()
            val postTargetPis = canonicalOccs.flatMap { occ ->
                collectRemainingTargetPendingIntents(
                    context = context,
                    alarmScheduler = alarmScheduler,
                    occ = occ,
                    additionalTriggerTimes = emptySet()
                )
            }
            val postPkgPiBlocks = extractPackagePendingIntentBlocks(instrumentation, expectedPackage)
            val postAlarmsDump = executeShellOutput(instrumentation, "dumpsys alarm")
            val postOsAlarmLines = extractActivePendingOsAlarmLinesFromDumpsys(
                output = postAlarmsDump,
                packageName = expectedPackage,
                expectedUid = expectedUid
            )
            val auditPreserved = isExpectedCycle1And2Room38Intact(postSnapshot.allRoom38Receipts) &&
                (recoveryOutcome.classification.validCycle3Receipt == null ||
                    postSnapshot.allRoom38Receipts.contains(recoveryOutcome.classification.validCycle3Receipt))

            verifyPostCleanupCompleteness(
                remainingTargetCeIds = postSnapshot.ceAlarms.map { it.id },
                remainingTargetDeQueueCount = (postSnapshot.queueState as? QueueStorageState.ValidWithItems)?.items?.size ?: 0,
                deV1SnapshotAlarmId = postSnapshot.deV1Snapshot?.alarmId,
                targetAlarmIds = CYCLE3_TARGET_IDS,
                remainingTargetOsAlarmLines = postOsAlarmLines,
                remainingTargetPendingIntents = postTargetPis,
                allCeAlarmsEmpty = postSnapshot.ceAlarms.isEmpty(),
                allRemainingPackagePiBlocks = postPkgPiBlocks,
                notif2004Present = postSnapshot.notif2004Present,
                notif6503Present = postSnapshot.notif6503Present,
                defaultAlarmSeededFlag = postSnapshot.defaultAlarmSeeded,
                auditReceiptPreserved = auditPreserved,
                failurePrefix = "BLOCKED_CYCLE3_POST_CHECK"
            )
            if (isolatedMode) {
                verifyStage0aWorkManagerIsolationOrThrow(
                    context = context,
                    failurePrefix = "BLOCKED_CYCLE3_POST_CHECK"
                )
            }
            recordStage(
                "STAGE_2_FINAL_READBACK",
                "PASS (CE=0, Room38_preserved=${postSnapshot.allRoom38Receipts.size}, DE=clean, OS_alarm=0, PI=0, Notif=0, AppOps=allow, seeded_guard=true)"
            )
        }
    }

    private fun buildMainNotificationContentIntent(context: Context): Intent {
        return Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
    }

    private fun buildAlarmHealthContentIntent(context: Context): Intent {
        return Intent(context, MainActivity::class.java).apply {
            data = Uri.parse("acx://navigate/settings")
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
    }

    private fun buildDirectBootActivityFsiPair(
        context: Context,
        occ: D4IsolatedOccurrenceGrant
    ): Pair<Int, Intent> {
        val intent = DirectBootAlarmActivity.intent(
            context = context,
            alarmId = occ.alarmId,
            timeLabel = "",
            generation = occ.generation,
            instanceToken = occ.instanceToken,
            restoreEpoch = occ.restoreEpoch,
            triggerTime = occ.triggerTime
        )
        val rc = intent.data.toString().hashCode() and 0x7FFFFFFF
        return rc to intent
    }

    private fun buildDirectBootStopServicePair(
        context: Context,
        occ: D4IsolatedOccurrenceGrant
    ): Pair<Int, Intent> {
        val stopUri = Uri.parse(
            "acx-directboot-stop://alarm/${occ.alarmId}/gen/${occ.generation}/epoch/${occ.restoreEpoch}/trig/${occ.triggerTime}/tok/${occ.instanceToken}"
        )
        val intent = Intent(context, DirectBootAlarmService::class.java).apply {
            action = DirectBootAlarmService.ACTION_STOP
            data = stopUri
        }
        val rc = stopUri.toString().hashCode() and 0x7FFFFFFF
        return rc to intent
    }

    private fun lookupTargetShowIntentPendingIntent(
        context: Context,
        alarmId: Long
    ): PendingIntent? {
        return PendingIntent.getActivity(
            context,
            alarmId.toInt(),
            buildShowIntentForIdentityCheck(context),
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun cancelTargetShowIntentPendingIntent(
        context: Context,
        am: AlarmManager,
        alarmId: Long
    ) {
        val showLaunchIntent = buildShowIntentForIdentityCheck(context)
        val rc = alarmId.toInt()
        val piBefore = PendingIntent.getActivity(
            context,
            rc,
            showLaunchIntent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )
        if (piBefore != null) {
            check(piBefore.creatorPackage == context.packageName) {
                "BLOCKED_D4_CLEANUP: showIntent(rc=$rc) creatorPackage mismatch: ${piBefore.creatorPackage}"
            }
            am.cancel(piBefore)
            piBefore.cancel()
            check(
                PendingIntent.getActivity(
                    context,
                    rc,
                    showLaunchIntent,
                    PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
                ) == null
            ) {
                "BLOCKED_D4_CLEANUP: Residual showIntent(rc=$rc) PI remained after cancel"
            }
        }
    }

    private fun cancelTargetDirectBootDeliveryPendingIntents(
        context: Context,
        am: AlarmManager,
        occ: D4IsolatedOccurrenceGrant
    ) {
        val (fsiRc, fsiIntent) = buildDirectBootActivityFsiPair(context, occ)
        val fsiPiBefore = PendingIntent.getActivity(
            context,
            fsiRc,
            fsiIntent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )
        if (fsiPiBefore != null) {
            check(fsiPiBefore.creatorPackage == context.packageName) {
                "BLOCKED_D4_CLEANUP: DirectBootAlarmActivity PI(rc=$fsiRc) creatorPackage mismatch: ${fsiPiBefore.creatorPackage}"
            }
            am.cancel(fsiPiBefore)
            fsiPiBefore.cancel()
            check(
                PendingIntent.getActivity(
                    context,
                    fsiRc,
                    fsiIntent,
                    PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
                ) == null
            ) {
                "BLOCKED_D4_CLEANUP: Residual DirectBootAlarmActivity PI(rc=$fsiRc) remained after cancel"
            }
        }

        val (stopRc, stopIntent) = buildDirectBootStopServicePair(context, occ)
        val stopPiBefore = PendingIntent.getService(
            context,
            stopRc,
            stopIntent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )
        if (stopPiBefore != null) {
            check(stopPiBefore.creatorPackage == context.packageName) {
                "BLOCKED_D4_CLEANUP: DirectBootAlarmService STOP PI(rc=$stopRc) creatorPackage mismatch: ${stopPiBefore.creatorPackage}"
            }
            am.cancel(stopPiBefore)
            stopPiBefore.cancel()
            check(
                PendingIntent.getService(
                    context,
                    stopRc,
                    stopIntent,
                    PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
                ) == null
            ) {
                "BLOCKED_D4_CLEANUP: Residual DirectBootAlarmService STOP PI(rc=$stopRc) remained after cancel"
            }
        }
    }

    private fun cancelTargetSkipNextPendingIntents(
        context: Context,
        am: AlarmManager,
        alarmId: Long,
        triggerTimes: Set<Long>
    ) {
        val expectedUid = context.applicationInfo.uid
        for (trig in triggerTimes) {
            val skipPiBefore = lookupSkipNextPendingIntent(context, alarmId, trig)
            if (skipPiBefore != null) {
                check(
                    skipPiBefore.creatorPackage == context.packageName &&
                        skipPiBefore.creatorUid == expectedUid
                ) {
                    "BLOCKED_D4_CLEANUP: SkipNextReceiver($alarmId/$trig) creator mismatch: pkg=${skipPiBefore.creatorPackage} uid=${skipPiBefore.creatorUid}"
                }
                am.cancel(skipPiBefore)
                skipPiBefore.cancel()
                check(lookupSkipNextPendingIntent(context, alarmId, trig) == null) {
                    "BLOCKED_D4_CLEANUP: Residual SkipNextReceiver PI($alarmId/$trig) remained after cancel"
                }
            }
        }
    }

    private fun createRealV2ShowIntentCleanupPort(
        context: Context,
        am: AlarmManager
    ): V2ShowIntentCleanupPort {
        val deContext = context.applicationContext.createDeviceProtectedStorageContext()
        val expectedActivityCmp = ComponentName(deContext, DirectBootAlarmActivity::class.java)
        val cachedPis = HashMap<String, PendingIntent>()
        return object : V2ShowIntentCleanupPort {
            override fun buildExpectedShowUri(identity: DirectBootV2NormalIntentIdentity): String {
                val expectedUri = DirectBootV2ShowIntentFactory.createShowUriString(identity)
                val lookupIntent = DirectBootV2ShowIntentFactory.createShowIntent(deContext, identity)
                check(lookupIntent.data?.toString() == expectedUri) {
                    "BLOCKED_D4_CLEANUP: DirectBootV2ShowIntentFactory lookupIntent.data mismatch: ${lookupIntent.data} vs $expectedUri"
                }
                check(lookupIntent.component == expectedActivityCmp) {
                    "BLOCKED_D4_CLEANUP: DirectBootV2ShowIntentFactory lookupIntent.component mismatch: ${lookupIntent.component} vs $expectedActivityCmp"
                }
                return expectedUri
            }

            override fun lookupShowIntent(identity: DirectBootV2NormalIntentIdentity): V2ShowIntentPiSnapshot? {
                val expectedUri = buildExpectedShowUri(identity)
                val lookupIntent = DirectBootV2ShowIntentFactory.createShowIntent(deContext, identity)
                val pi = PendingIntent.getActivity(
                    deContext,
                    DirectBootV2ShowIntentFactory.SHOW_REQUEST_CODE_V2,
                    lookupIntent,
                    PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
                ) ?: return null
                cachedPis[expectedUri] = pi
                return V2ShowIntentPiSnapshot(
                    creatorPackage = pi.creatorPackage,
                    creatorUid = pi.creatorUid,
                    requestCode = DirectBootV2ShowIntentFactory.SHOW_REQUEST_CODE_V2,
                    uriString = expectedUri,
                    componentShortName = lookupIntent.component?.flattenToShortString()
                )
            }

            override fun cancelShowIntent(
                identity: DirectBootV2NormalIntentIdentity,
                snapshot: V2ShowIntentPiSnapshot
            ) {
                val key = DirectBootV2ShowIntentFactory.createShowUriString(identity)
                val pi = cachedPis.remove(key) ?: run {
                    val lookupIntent = DirectBootV2ShowIntentFactory.createShowIntent(deContext, identity)
                    PendingIntent.getActivity(
                        deContext,
                        DirectBootV2ShowIntentFactory.SHOW_REQUEST_CODE_V2,
                        lookupIntent,
                        PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
                    )
                }
                if (pi != null) {
                    am.cancel(pi)
                    pi.cancel()
                }
            }
        }
    }

    private fun lookupV2ShowIntentPendingIntent(
        context: Context,
        occ: D4IsolatedOccurrenceGrant
    ): PendingIntent? {
        val deContext = context.applicationContext.createDeviceProtectedStorageContext()
        val identity = buildValidatedV2ShowIntentIdentity(occ)
        val expectedUri = DirectBootV2ShowIntentFactory.createShowUriString(identity)
        val lookupIntent = DirectBootV2ShowIntentFactory.createShowIntent(deContext, identity)
        check(lookupIntent.data?.toString() == expectedUri) {
            "BLOCKED_D4_CLEANUP: DirectBootV2ShowIntentFactory lookupIntent.data mismatch: ${lookupIntent.data} vs $expectedUri"
        }
        return PendingIntent.getActivity(
            deContext,
            DirectBootV2ShowIntentFactory.SHOW_REQUEST_CODE_V2,
            lookupIntent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun cancelTargetV2ShowIntentPendingIntent(
        context: Context,
        am: AlarmManager,
        occ: D4IsolatedOccurrenceGrant,
        allowAbsent: Boolean = true,
        failurePrefix: String = "BLOCKED_D4_CLEANUP"
    ): V2ShowIntentCancelOutcome {
        return cancelV2ShowIntentForOccurrence(
            occ = occ,
            expectedPackageName = context.packageName,
            expectedUid = context.applicationInfo.uid,
            allowAbsent = allowAbsent,
            failurePrefix = failurePrefix,
            port = createRealV2ShowIntentCleanupPort(context, am)
        )
    }

    private fun collectRemainingTargetPendingIntents(
        context: Context,
        alarmScheduler: AlarmScheduler,
        occ: D4IsolatedOccurrenceGrant,
        additionalTriggerTimes: Set<Long>
    ): List<String> {
        val remaining = mutableListOf<String>()
        val v2Identity = DirectBootV2NormalIntentIdentity(
            alarmId = occ.alarmId,
            generation = occ.generation,
            instanceToken = occ.instanceToken,
            triggerTime = occ.triggerTime,
            restoreEpoch = occ.restoreEpoch
        )
        if (v2Identity.lookupPendingIntentForCancel(context) != null) {
            remaining.add("v2Normal(${occ.alarmId})")
        }
        if (lookupV2ShowIntentPendingIntent(context, occ) != null) {
            remaining.add("v2ShowNormal(${occ.alarmId})")
        }
        if (alarmScheduler.lookupTokenizedPendingIntentForCancel(occ.alarmId, occ.instanceToken) != null) {
            remaining.add("tokenizedV1(${occ.alarmId})")
        }
        if (lookupCanonicalV1AlarmReceiverPendingIntent(context, occ.alarmId) != null) {
            remaining.add("canonicalV1(${occ.alarmId})")
        }
        if (lookupTargetShowIntentPendingIntent(context, occ.alarmId) != null) {
            remaining.add("showIntent(${occ.alarmId})")
        }
        val (fsiRc, fsiIntent) = buildDirectBootActivityFsiPair(context, occ)
        if (PendingIntent.getActivity(context, fsiRc, fsiIntent, PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE) != null) {
            remaining.add("bfuActivityFsi(${occ.alarmId})")
        }
        val (stopRc, stopIntent) = buildDirectBootStopServicePair(context, occ)
        if (PendingIntent.getService(context, stopRc, stopIntent, PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE) != null) {
            remaining.add("bfuStopService(${occ.alarmId})")
        }
        for (trig in (additionalTriggerTimes + occ.triggerTime)) {
            if (lookupSkipNextPendingIntent(context, occ.alarmId, trig) != null) {
                remaining.add("skipNext(${occ.alarmId}/$trig)")
            }
        }
        return remaining
    }

    companion object {
        internal data class SharedCleanupDecision(
            val allowClearNotif2004AndMainPi0: Boolean,
            val allowClearNotif6503AndHealthPi1: Boolean,
            val blockedReason: String? = null
        )

        internal fun computeD4OccurrenceKey(occ: D4IsolatedOccurrenceGrant): String {
            return DirectBootCeTakeoverStore.computeOccurrenceKey(
                alarmId = occ.alarmId,
                triggerTime = occ.triggerTime,
                generation = occ.generation,
                instanceToken = occ.instanceToken
            )
        }

        internal fun findReceiptsCollidingWithD4Occurrence(
            receiptsForAlarm: List<DirectBootOccurrenceReceipt>,
            occ: D4IsolatedOccurrenceGrant
        ): List<DirectBootOccurrenceReceipt> {
            val expectedKey = computeD4OccurrenceKey(occ)
            return receiptsForAlarm.filter { receipt ->
                receipt.occurrenceKey == expectedKey ||
                    (receipt.alarmId == occ.alarmId &&
                        receipt.generation == occ.generation &&
                        receipt.instanceToken == occ.instanceToken &&
                        receipt.triggerTime == occ.triggerTime &&
                        receipt.restoreEpoch == occ.restoreEpoch)
            }
        }

        internal fun findUniqueDeliveredReceiptForD4Occurrence(
            receiptsForAlarm: List<DirectBootOccurrenceReceipt>,
            receiptByPrimaryKey: DirectBootOccurrenceReceipt?,
            occ: D4IsolatedOccurrenceGrant,
            issuedAtEpochMs: Long,
            expiryEpochMs: Long
        ): DirectBootOccurrenceReceipt? {
            val expectedKey = computeD4OccurrenceKey(occ)
            val matched = findReceiptsCollidingWithD4Occurrence(receiptsForAlarm, occ)
            if (matched.size != 1) return null
            val single = matched.single()
            val exactIdentity =
                single.occurrenceKey == expectedKey &&
                    single.alarmId == occ.alarmId &&
                    single.generation == occ.generation &&
                    single.instanceToken == occ.instanceToken &&
                    single.triggerTime == occ.triggerTime &&
                    single.restoreEpoch == occ.restoreEpoch
            if (!exactIdentity) return null
            if (receiptByPrimaryKey != single) return null
            if (single.consumerOutcome != "CONSUMED_DELIVERED") return null
            if (single.completedAt !in issuedAtEpochMs..expiryEpochMs) return null
            return single
        }

        internal fun verifyD4OccurrenceReceiptToctouUnchanged(
            receiptsForAlarm: List<DirectBootOccurrenceReceipt>,
            receiptByPrimaryKey: DirectBootOccurrenceReceipt?,
            occ: D4IsolatedOccurrenceGrant,
            expectedReceipt: DirectBootOccurrenceReceipt
        ): Boolean {
            val expectedKey = computeD4OccurrenceKey(occ)
            val matched = findReceiptsCollidingWithD4Occurrence(receiptsForAlarm, occ)
            return expectedReceipt.occurrenceKey == expectedKey &&
                matched.size == 1 &&
                matched.single() == expectedReceipt &&
                receiptByPrimaryKey == expectedReceipt
        }

        internal fun shouldClearDeV1ScalarForTargets(
            snapshotAlarmId: Long?,
            targetAlarmIds: Set<Long>
        ): Boolean {
            return snapshotAlarmId != null && snapshotAlarmId in targetAlarmIds
        }

        internal fun evaluateSharedNotificationCleanupEligibility(
            remainingAllAlarmIds: List<Long>,
            remainingEnabledAlarmIds: List<Long>,
            targetAlarmIds: Set<Long>,
            deV1SnapshotAlarmId: Long?
        ): SharedCleanupDecision {
            val targetStillInCe = remainingAllAlarmIds.any { it in targetAlarmIds }
            val unrelatedInCe = remainingAllAlarmIds.any { it !in targetAlarmIds }
            val targetInDeV1 = deV1SnapshotAlarmId != null && deV1SnapshotAlarmId in targetAlarmIds

            if (targetStillInCe || targetInDeV1) {
                return SharedCleanupDecision(
                    allowClearNotif2004AndMainPi0 = false,
                    allowClearNotif6503AndHealthPi1 = false,
                    blockedReason = "Target alarm still present in CE or DE V1"
                )
            }
            if (unrelatedInCe || remainingAllAlarmIds.isNotEmpty() || remainingEnabledAlarmIds.isNotEmpty() || deV1SnapshotAlarmId != null) {
                return SharedCleanupDecision(
                    allowClearNotif2004AndMainPi0 = false,
                    allowClearNotif6503AndHealthPi1 = false,
                    blockedReason = "Surviving unrelated CE/DE alarm present ($remainingAllAlarmIds, deV1=$deV1SnapshotAlarmId)"
                )
            }
            return SharedCleanupDecision(
                allowClearNotif2004AndMainPi0 = true,
                allowClearNotif6503AndHealthPi1 = true,
                blockedReason = null
            )
        }

        internal fun validateNotification6503OwnershipState(
            notif6503Present: Boolean,
            channelId: String?,
            contentIntentPackage: String?,
            contentIntentUid: Int?,
            contentIntentMatchesExpectedHealthPi: Boolean,
            expectedPackageName: String,
            expectedUid: Int
        ) {
            if (!notif6503Present) return
            check(channelId == "upcoming_alarm_channel") {
                "BLOCKED_NOTIF_6503_OWNERSHIP: Unexpected channelId=$channelId"
            }
            check(contentIntentPackage == expectedPackageName && contentIntentUid == expectedUid) {
                "BLOCKED_NOTIF_6503_OWNERSHIP: Creator mismatch pkg=$contentIntentPackage uid=$contentIntentUid"
            }
            check(contentIntentMatchesExpectedHealthPi) {
                "BLOCKED_NOTIF_6503_OWNERSHIP: contentIntent does not match expected acx://navigate/settings PendingIntent"
            }
        }

        internal fun validateNotification2004OwnershipState(
            notif2004Present: Boolean,
            contentIntentPackage: String?,
            contentIntentUid: Int?,
            contentIntentMatchesExpectedMainPi: Boolean,
            allActionIntentsOwned: Boolean,
            expectedPackageName: String,
            expectedUid: Int
        ) {
            if (!notif2004Present) return
            check(contentIntentPackage == expectedPackageName && contentIntentUid == expectedUid) {
                "BLOCKED_NOTIF_2004_OWNERSHIP: Creator mismatch pkg=$contentIntentPackage uid=$contentIntentUid"
            }
            check(contentIntentMatchesExpectedMainPi) {
                "BLOCKED_NOTIF_2004_OWNERSHIP: contentIntent does not match expected MainActivity PendingIntent"
            }
            check(allActionIntentsOwned) {
                "BLOCKED_NOTIF_2004_OWNERSHIP: Notification id=2004 owns unrecognized action PendingIntent"
            }
        }

        internal fun assertOnlyExpectedCycle1ResidualPendingIntents(
            blocks: List<String>,
            packageName: String,
            expectedUid: Int,
            mainActivityCmp: String,
            showLaunchCmp: String,
            directBootActivityCmp: String,
            directBootServiceCmp: String,
            skipReceiverCmp: String,
            revokedOcc: D4IsolatedOccurrenceGrant,
            deV1TriggerTime: Long?,
            notif6503Present: Boolean,
            notif6503OwnershipVerified: Boolean,
            stageLabel: String
        ) {
            if (notif6503Present) {
                check(notif6503OwnershipVerified) {
                    "BLOCKED_CYCLE1_OS7_CLEANUP ($stageLabel): Notification id=6503 ownership not verified"
                }
            }
            val uidPattern = Regex("""\buid=$expectedUid(?:\D|$)""")
            val pkgPattern = Regex("""\bpackageName=${Regex.escape(packageName)}(?:\s|$)""")
            val flags4M = Regex("""\bflags=0x4000000(?:\s|$)""")
            val rcRegex = Regex("""\brequestCode=(-?\d+)""")

            val fsiUri =
                "acx-directboot-activity://alarm/${revokedOcc.alarmId}/gen/${revokedOcc.generation}/epoch/${revokedOcc.restoreEpoch}/trig/${revokedOcc.triggerTime}/tok/${revokedOcc.instanceToken}"
            val fsiRc = fsiUri.hashCode() and 0x7FFFFFFF
            val stopUri =
                "acx-directboot-stop://alarm/${revokedOcc.alarmId}/gen/${revokedOcc.generation}/epoch/${revokedOcc.restoreEpoch}/trig/${revokedOcc.triggerTime}/tok/${revokedOcc.instanceToken}"
            val stopRc = stopUri.hashCode() and 0x7FFFFFFF
            val showRc = revokedOcc.alarmId.toInt()
            val expectedSkipPairs = buildSet {
                for (trig in setOfNotNull(revokedOcc.triggerTime, deV1TriggerTime)) {
                    val skipRc = (revokedOcc.alarmId xor trig).toInt() and 0x7FFFFFFF
                    add("acx://skip_alarm/${revokedOcc.alarmId}/$trig" to skipRc.toString())
                }
            }

            var matchedMain0Count = 0
            var matchedHealth1Count = 0
            var matchedShow2Count = 0
            var matchedFsi3Count = 0
            var matchedStop4Count = 0

            for (block in blocks) {
                val basePkgOk = uidPattern.containsMatchIn(block) && pkgPattern.containsMatchIn(block)
                val explicitRequestCode = rcRegex.find(block)?.groupValues?.get(1)

                val isMainContent0 =
                    basePkgOk &&
                        block.contains("type=startActivity") &&
                        flags4M.containsMatchIn(block) &&
                        block.contains("requestIntent=flg=0x20000000 ") &&
                        block.contains("cmp=$mainActivityCmp") &&
                        !block.contains("act=") &&
                        !block.contains("dat=") &&
                        !block.contains("cat=") &&
                        (explicitRequestCode == null || explicitRequestCode == "0")
                if (isMainContent0) {
                    matchedMain0Count += 1
                    check(matchedMain0Count <= 1) {
                        "BLOCKED_CYCLE1_OS7_CLEANUP ($stageLabel): Multiple PendingIntent records matched MainActivity #0: $block"
                    }
                    continue
                }

                val isHealthSettings1 =
                    basePkgOk &&
                        block.contains("type=startActivity") &&
                        flags4M.containsMatchIn(block) &&
                        block.contains("requestIntent=dat=acx://navigate/settings flg=0x24000000 ") &&
                        block.contains("cmp=$mainActivityCmp") &&
                        !block.contains("act=") &&
                        !block.contains("cat=") &&
                        (explicitRequestCode == null || explicitRequestCode == "0") &&
                        (!notif6503Present || notif6503OwnershipVerified)
                if (isHealthSettings1) {
                    matchedHealth1Count += 1
                    check(matchedHealth1Count <= 1) {
                        "BLOCKED_CYCLE1_OS7_CLEANUP ($stageLabel): Multiple PendingIntent records matched Health settings #1: $block"
                    }
                    continue
                }

                val isShowIntent2 =
                    basePkgOk &&
                        block.contains("type=startActivity") &&
                        block.contains("act=android.intent.action.MAIN") &&
                        block.contains("cat=[android.intent.category.LAUNCHER]") &&
                        block.contains("cmp=$showLaunchCmp") &&
                        explicitRequestCode == showRc.toString()
                if (isShowIntent2) {
                    matchedShow2Count += 1
                    check(matchedShow2Count <= 1) {
                        "BLOCKED_CYCLE1_OS7_CLEANUP ($stageLabel): Multiple PendingIntent records matched showIntent #2: $block"
                    }
                    continue
                }

                val isDirectBootFsi3 =
                    basePkgOk &&
                        block.contains("type=startActivity") &&
                        block.contains("dat=$fsiUri") &&
                        block.contains("cmp=$directBootActivityCmp") &&
                        explicitRequestCode == fsiRc.toString()
                if (isDirectBootFsi3) {
                    matchedFsi3Count += 1
                    check(matchedFsi3Count <= 1) {
                        "BLOCKED_CYCLE1_OS7_CLEANUP ($stageLabel): Multiple PendingIntent records matched DirectBootAlarmActivity #3: $block"
                    }
                    continue
                }

                val isDirectBootStop4 =
                    basePkgOk &&
                        block.contains("type=startService") &&
                        block.contains("act=com.sysadmindoc.alarmclock.directboot.STOP_ALARM") &&
                        block.contains("dat=$stopUri") &&
                        block.contains("cmp=$directBootServiceCmp") &&
                        explicitRequestCode == stopRc.toString()
                if (isDirectBootStop4) {
                    matchedStop4Count += 1
                    check(matchedStop4Count <= 1) {
                        "BLOCKED_CYCLE1_OS7_CLEANUP ($stageLabel): Multiple PendingIntent records matched DirectBootAlarmService STOP #4: $block"
                    }
                    continue
                }

                val isSkip5 =
                    basePkgOk &&
                        block.contains("type=broadcastIntent") &&
                        block.contains("cmp=$skipReceiverCmp") &&
                        expectedSkipPairs.any { (uri, rc) ->
                            block.contains("dat=$uri") && explicitRequestCode == rc
                        }
                if (isSkip5) {
                    continue
                }

                throw IllegalStateException(
                    "BLOCKED_CYCLE1_OS7_CLEANUP ($stageLabel): Unexpected PendingIntent identity in dumpsys activity intents: $block"
                )
            }
        }

        internal fun assertNoActiveAlarmServiceOrAudioFromDumpsys(
            servicesDump: String,
            audioDump: String,
            packageName: String,
            expectedUid: Int
        ) {
            val activeServiceHits = servicesDump.lineSequence().filter { line ->
                line.contains("ServiceRecord{") &&
                    line.contains(packageName) &&
                    (line.contains("DirectBootAlarmService") || line.contains("AlarmService"))
            }.toList()
            check(activeServiceHits.isEmpty()) {
                "BLOCKED_CYCLE1_OS7_CLEANUP: Active alarm service detected: ${activeServiceHits.joinToString("; ")}"
            }

            val activeAlarmAudioHits = audioDump.lineSequence().filter { line ->
                line.contains("AudioPlaybackConfiguration") &&
                    (line.contains(packageName) || line.contains("u/pid:$expectedUid/") || line.contains("uid:$expectedUid")) &&
                    line.contains("USAGE_ALARM") &&
                    line.contains("state:started", ignoreCase = true)
            }.toList()
            check(activeAlarmAudioHits.isEmpty()) {
                "BLOCKED_CYCLE1_OS7_CLEANUP: Active alarm audio playback detected: ${activeAlarmAudioHits.joinToString("; ")}"
            }
        }

        internal fun verifyPostCleanupCompleteness(
            remainingTargetCeIds: List<Long>,
            remainingTargetDeQueueCount: Int,
            deV1SnapshotAlarmId: Long?,
            targetAlarmIds: Set<Long>,
            remainingTargetOsAlarmLines: List<String>,
            remainingTargetPendingIntents: List<String>,
            allCeAlarmsEmpty: Boolean,
            allRemainingPackagePiBlocks: List<String>,
            notif2004Present: Boolean,
            notif6503Present: Boolean,
            defaultAlarmSeededFlag: Boolean?,
            auditReceiptPreserved: Boolean,
            failurePrefix: String
        ) {
            check(remainingTargetCeIds.isEmpty()) {
                "$failurePrefix: Residual CE alarms for targets: $remainingTargetCeIds"
            }
            check(remainingTargetDeQueueCount == 0) {
                "$failurePrefix: Residual DE Queue target items: $remainingTargetDeQueueCount"
            }
            check(!shouldClearDeV1ScalarForTargets(deV1SnapshotAlarmId, targetAlarmIds)) {
                "$failurePrefix: Residual DE V1 scalar owned by target alarmId=$deV1SnapshotAlarmId"
            }
            check(remainingTargetOsAlarmLines.isEmpty()) {
                "$failurePrefix: Residual OS AlarmManager entries: ${remainingTargetOsAlarmLines.joinToString("; ")}"
            }
            check(remainingTargetPendingIntents.isEmpty()) {
                "$failurePrefix: Residual target PendingIntents: ${remainingTargetPendingIntents.joinToString(", ")}"
            }
            if (allCeAlarmsEmpty) {
                check(allRemainingPackagePiBlocks.isEmpty()) {
                    "$failurePrefix: Residual package PendingIntents when CE is empty: ${allRemainingPackagePiBlocks.joinToString(" | ")}"
                }
                check(!notif2004Present) {
                    "$failurePrefix: Notification id=2004 remained active when CE is empty"
                }
                check(!notif6503Present) {
                    "$failurePrefix: Notification id=6503 remained active when CE is empty"
                }
            }
            if (defaultAlarmSeededFlag != null) {
                check(defaultAlarmSeededFlag) {
                    "$failurePrefix: default_alarm_seeded did not remain true"
                }
            }
            check(auditReceiptPreserved) {
                "$failurePrefix: Historical Room 38 audit receipt was not preserved"
            }
        }

        internal fun parsePackagePendingIntentBlocksFromDumpsys(
            output: String,
            packageName: String
        ): List<String> {
            val lines = output.lines()
            val headerPrefix = "  * $packageName:"
            val startIdx = lines.indexOfFirst { it.startsWith(headerPrefix) }
            if (startIdx < 0) return emptyList()

            val headerLine = lines[startIdx].trim()
            val declaredCount = Regex("""^\*\s+${Regex.escape(packageName)}:\s*(\d+)\s+items?$""")
                .matchEntire(headerLine)
                ?.groupValues
                ?.get(1)
                ?.toIntOrNull()
            if (headerLine != "* $packageName:" && declaredCount == null) {
                throw IllegalStateException("BLOCKED_PI_PARSE: Malformed package header line: ${lines[startIdx]}")
            }

            val topLevelHeaderRegex = Regex("""^#(\d+):\s+PendingIntentRecord\{[^}]+\}$""")
            val anyNumberedLineRegex = Regex("""^#\d+:""")

            val blocks = mutableListOf<String>()
            val current = StringBuilder()
            var topLevelIndent: Int? = null
            var cancelCallbacksIndent: Int? = null
            var expectedNextIndex = 0
            var currentHasDetailLine = false

            fun flushCurrentBlock() {
                if (current.isNotEmpty()) {
                    check(currentHasDetailLine) {
                        "BLOCKED_PI_PARSE: Truncated PendingIntentRecord without body lines: $current"
                    }
                    val block = current.toString().trim()
                    check(
                        block.contains("uid=") &&
                            block.contains("packageName=") &&
                            block.contains("type=") &&
                            block.contains("flags=") &&
                            block.contains("requestIntent=")
                    ) {
                        "BLOCKED_PI_PARSE: Incomplete PendingIntentRecord missing required fields: $block"
                    }
                    blocks.add(block)
                    current.clear()
                    currentHasDetailLine = false
                    cancelCallbacksIndent = null
                }
            }

            for (i in (startIdx + 1) until lines.size) {
                val line = lines[i]
                if (line.startsWith("  * ") || line.startsWith("    * ") || (line.isNotEmpty() && !line.startsWith(" "))) {
                    break
                }
                if (line.isBlank()) continue

                val indent = line.indexOfFirst { !it.isWhitespace() }
                val trimmed = line.trim()

                if (topLevelIndent == null) {
                    topLevelIndent = indent
                }

                if (indent < topLevelIndent) {
                    throw IllegalStateException("BLOCKED_PI_PARSE: Unexpected indentation before section end: $line")
                }

                if (indent == topLevelIndent) {
                    val match = topLevelHeaderRegex.matchEntire(trimmed)
                        ?: throw IllegalStateException("BLOCKED_PI_PARSE: Malformed or unknown top-level PendingIntent header: $line")
                    val recordIndex = match.groupValues[1].toIntOrNull()
                        ?: throw IllegalStateException("BLOCKED_PI_PARSE: Invalid PendingIntent index in header: $line")
                    check(recordIndex == expectedNextIndex) {
                        "BLOCKED_PI_PARSE: Non-sequential PendingIntent index (expected #$expectedNextIndex, got #$recordIndex): $line"
                    }
                    expectedNextIndex += 1
                    flushCurrentBlock()
                    current.append(trimmed)
                } else {
                    check(current.isNotEmpty()) {
                        "BLOCKED_PI_PARSE: Indented line without parent PendingIntentRecord: $line"
                    }
                    val currentCbIndent = cancelCallbacksIndent
                    if (currentCbIndent != null && indent <= currentCbIndent) {
                        cancelCallbacksIndent = null
                    }
                    if (trimmed == "mCancelCallbacks:") {
                        cancelCallbacksIndent = indent
                    } else if (trimmed.contains("PendingIntentRecord{")) {
                        throw IllegalStateException("BLOCKED_PI_PARSE: Nested or mis-indented PendingIntentRecord header: $line")
                    } else if (anyNumberedLineRegex.containsMatchIn(trimmed)) {
                        val activeCbIndent = cancelCallbacksIndent
                        check(activeCbIndent != null && indent > activeCbIndent) {
                            "BLOCKED_PI_PARSE: Unexpected numbered line outside mCancelCallbacks: $line"
                        }
                    }
                    current.append(" ").append(trimmed)
                    currentHasDetailLine = true
                }
            }

            flushCurrentBlock()

            if (declaredCount != null) {
                check(blocks.size == declaredCount) {
                    "BLOCKED_PI_PARSE: Declared $declaredCount PendingIntent items for $packageName, but parsed ${blocks.size} (possible truncation)"
                }
            }
            return blocks
        }

        internal fun extractActivePendingOsAlarmLinesFromDumpsys(
            output: String,
            packageName: String,
            expectedUid: Int
        ): List<String> {
            check(output.isNotBlank()) {
                "BLOCKED_OS_ALARM_PARSE: Empty dumpsys alarm output"
            }
            val lines = output.lines()
            val rootIdx = lines.indexOfFirst { it == "Current Alarm Manager state:" }
            check(rootIdx >= 0) {
                "BLOCKED_OS_ALARM_PARSE: Missing 'Current Alarm Manager state:' header"
            }

            val formattedUidToken = if (expectedUid >= 10000) {
                "u${expectedUid / 100000}a${(expectedUid % 100000) - 10000}"
            } else {
                null
            }
            val formattedUidRegex = formattedUidToken?.let {
                Regex("""\b${Regex.escape(it)}(?:\b|:)""")
            }
            val rawUidRegex = if (expectedUid > 0) {
                Regex("""(?:\buid[=:]\s*|\b)$expectedUid(?:\b|:)""")
            } else {
                null
            }

            fun lineMatchesTarget(line: String): Boolean {
                if (line.contains(packageName) || line.contains("acx-directboot://")) return true
                if (formattedUidRegex != null && formattedUidRegex.containsMatchIn(line)) return true
                if (rawUidRegex != null && line.contains("uid=") && rawUidRegex.containsMatchIn(line)) return true
                return false
            }

            val pendingCountHeaderRegex = Regex("""^  (\d+)\s+pending alarms:\s*$""")
            val pendingEntryHeaderRegex = Regex("""^    [A-Z_]+ #\d+: Alarm\{[0-9a-f]+ type \d+ .*\}\s*$""")
            val userWakeupCountRegex = Regex("""^    (\d+)\s+user wakeups scheduled:\s*$""")
            val pastDueNoneRegex = Regex("""^  Past-due non-wakeup alarms:\s*\(none\)\s*$""")
            val pastDueHeaderRegex = Regex("""^  Past-due non-wakeup alarms:\s*(.*)$""")
            val perUidHeaderRegex = Regex("""^  Pending alarms per uid:\s*\[(.*)]\s*$""")
            val twoSpaceHeaderRegex = Regex("""^  \S.*""")

            val knownNonAlarmSectionHeaders = setOf(
                "Settings:",
                "Feature Flags:",
                "Current AppStateTracker State:",
                "LazyAlarmStore stats:",
                "Temporary Quota Reserves:",
                "App Alarm history:",
                "Allow while idle history:",
                "Allow while idle compat history:",
                "Allow while idle listener history:",
                "Removal history:",
                "Top Alarms:",
                "Alarm Stats:",
                "Alarm manager stats:"
            )
            val knownPostPendingBoundaries = setOf(
                "Alarm manager stats:"
            )

            val activeHits = mutableListOf<String>()

            var seenNextAlarmClock = false
            var seenPendingAlarms = false
            var pendingAlarmsClosed = false
            var declaredPendingCount: Int? = null
            var parsedPendingCount = 0
            var currentEntryHeader: String? = null
            var currentEntryMatched = false

            var seenPendingBlocked = false
            var seenPendingPerUid = false
            var seenScheduledUserWakeups = false
            var declaredUserWakeupsCount: Int? = null
            var seenUserWakeupsDetailAfterCount = 0
            var seenPastDue = false
            var pastDueExpectsBody = false
            var pastDueBodyLineCount = 0
            var seenPostPendingBoundary = false

            var currentSection = "ROOT"

            fun flushPendingEntry() {
                currentEntryHeader = null
                currentEntryMatched = false
            }

            fun closeSectionIfPending(nextHeader: String) {
                if (currentSection == "PENDING_ALARMS") {
                    flushPendingEntry()
                    val expected = declaredPendingCount
                        ?: throw IllegalStateException("BLOCKED_OS_ALARM_PARSE: Missing declared pending alarm count")
                    check(parsedPendingCount == expected) {
                        "BLOCKED_OS_ALARM_PARSE: Declared $expected pending alarms, but parsed $parsedPendingCount (possible truncation before '$nextHeader')"
                    }
                    pendingAlarmsClosed = true
                } else if (currentSection == "SCHEDULED_USER_WAKEUPS") {
                    val wakeupsCount = declaredUserWakeupsCount
                        ?: throw IllegalStateException("BLOCKED_OS_ALARM_PARSE: Missing '<N> user wakeups scheduled:' under 'Scheduled user wakeups:'")
                    if (wakeupsCount > 0) {
                        check(seenUserWakeupsDetailAfterCount > 0) {
                            "BLOCKED_OS_ALARM_PARSE: Declared $wakeupsCount user wakeups scheduled, but no wakeup entries found before '$nextHeader'"
                        }
                    }
                } else if (currentSection == "PAST_DUE" && pastDueExpectsBody) {
                    check(pastDueBodyLineCount > 0) {
                        "BLOCKED_OS_ALARM_PARSE: 'Past-due non-wakeup alarms:' without '(none)' had no entries before '$nextHeader'"
                    }
                }
            }

            for (i in (rootIdx + 1) until lines.size) {
                val line = lines[i]
                if (line.isNotEmpty() && !line.startsWith(" ")) {
                    throw IllegalStateException("BLOCKED_OS_ALARM_PARSE: Unexpected top-level line after 'Current Alarm Manager state:': $line")
                }

                if (twoSpaceHeaderRegex.matches(line)) {
                    val trimmedHeader = line.trim()
                    closeSectionIfPending(trimmedHeader)

                    val pendingMatch = pendingCountHeaderRegex.matchEntire(line)
                    val perUidMatch = perUidHeaderRegex.matchEntire(line)
                    val pastDueMatch = pastDueHeaderRegex.matchEntire(line)

                    when {
                        trimmedHeader == "Next alarm clock information:" -> {
                            seenNextAlarmClock = true
                            currentSection = "NEXT_ALARM_CLOCK"
                        }
                        pendingMatch != null -> {
                            seenPendingAlarms = true
                            declaredPendingCount = pendingMatch.groupValues[1].toIntOrNull()
                                ?: throw IllegalStateException("BLOCKED_OS_ALARM_PARSE: Invalid pending count header: $line")
                            parsedPendingCount = 0
                            currentSection = "PENDING_ALARMS"
                        }
                        trimmedHeader == "Pending user blocked background alarms:" -> {
                            seenPendingBlocked = true
                            currentSection = "PENDING_BLOCKED"
                        }
                        perUidMatch != null -> {
                            seenPendingPerUid = true
                            currentSection = "PENDING_PER_UID"
                            val entries = perUidMatch.groupValues[1]
                                .split(',')
                                .map { it.trim() }
                                .filter { it.isNotEmpty() }
                            for (entry in entries) {
                                val parts = entry.split(':')
                                check(parts.size == 2 && parts[1].toIntOrNull() != null) {
                                    "BLOCKED_OS_ALARM_PARSE: Malformed 'Pending alarms per uid' token: $entry"
                                }
                                val uidKey = parts[0]
                                val count = parts[1].toInt()
                                val matchesUid = uidKey == formattedUidToken ||
                                    (expectedUid > 0 && uidKey == expectedUid.toString())
                                if (matchesUid && count > 0) {
                                    activeHits.add("Pending alarms per uid: $entry")
                                }
                            }
                        }
                        trimmedHeader.startsWith("Pending alarms per uid:") -> {
                            throw IllegalStateException("BLOCKED_OS_ALARM_PARSE: Malformed 'Pending alarms per uid' header: $line")
                        }
                        trimmedHeader == "Scheduled user wakeups:" -> {
                            seenScheduledUserWakeups = true
                            declaredUserWakeupsCount = null
                            seenUserWakeupsDetailAfterCount = 0
                            currentSection = "SCHEDULED_USER_WAKEUPS"
                        }
                        pastDueMatch != null -> {
                            seenPastDue = true
                            currentSection = "PAST_DUE"
                            if (pastDueNoneRegex.matches(line)) {
                                pastDueExpectsBody = false
                            } else {
                                pastDueExpectsBody = true
                                pastDueBodyLineCount = 0
                                val inlineRemainder = pastDueMatch.groupValues[1].trim()
                                if (inlineRemainder.isNotEmpty()) {
                                    pastDueBodyLineCount += 1
                                    if (lineMatchesTarget(inlineRemainder)) {
                                        activeHits.add("Past-due non-wakeup alarms: $inlineRemainder")
                                    }
                                }
                            }
                        }
                        trimmedHeader.contains("pending alarm", ignoreCase = true) -> {
                            throw IllegalStateException("BLOCKED_OS_ALARM_PARSE: Unknown pending alarm section structure: $line")
                        }
                        else -> {
                            val prefixMatch = knownNonAlarmSectionHeaders.any { trimmedHeader == it || trimmedHeader.startsWith(it) }
                            val boundaryMatch = knownPostPendingBoundaries.any { trimmedHeader == it || trimmedHeader.startsWith(it) }
                            if (boundaryMatch) {
                                seenPostPendingBoundary = true
                            }
                            if (prefixMatch || boundaryMatch ||
                                trimmedHeader.startsWith("App Standby Parole:") ||
                                trimmedHeader.startsWith("nowRTC=") ||
                                trimmedHeader.startsWith("mLast") ||
                                trimmedHeader.startsWith("RuntimeStarted=") ||
                                trimmedHeader.startsWith("Runtime uptime") ||
                                trimmedHeader.startsWith("Max wakeup delay:") ||
                                trimmedHeader.startsWith("Time since last dispatch:") ||
                                trimmedHeader.startsWith("Next non-wakeup") ||
                                trimmedHeader.startsWith("Next wakeup") ||
                                trimmedHeader.startsWith("Next kernel") ||
                                trimmedHeader.startsWith("Last wakeup:") ||
                                trimmedHeader.startsWith("Last trigger:") ||
                                trimmedHeader.startsWith("Num time change events:") ||
                                trimmedHeader.startsWith("App ids requesting SCHEDULE_EXACT_ALARM:") ||
                                trimmedHeader.startsWith("Last OP_SCHEDULE_EXACT_ALARM:") ||
                                trimmedHeader.startsWith("PendingIntent send count:") ||
                                trimmedHeader.startsWith("PendingIntent finish count:") ||
                                trimmedHeader.startsWith("Listener send count:") ||
                                trimmedHeader.startsWith("Listener finish count:")
                            ) {
                                currentSection = if (boundaryMatch) "POST_PENDING_STATS" else "IGNORED"
                            } else {
                                currentSection = "UNKNOWN"
                            }
                        }
                    }
                    continue
                }

                if (line.isBlank()) continue

                when (currentSection) {
                    "NEXT_ALARM_CLOCK" -> {
                        if (lineMatchesTarget(line)) {
                            activeHits.add("Next alarm clock: ${line.trim()}")
                        }
                    }
                    "PENDING_ALARMS" -> {
                        val indent = line.indexOfFirst { !it.isWhitespace() }
                        if (indent == 4) {
                            check(pendingEntryHeaderRegex.matches(line)) {
                                "BLOCKED_OS_ALARM_PARSE: Unknown pending alarm entry format: $line"
                            }
                            flushPendingEntry()
                            parsedPendingCount += 1
                            currentEntryHeader = line.trim()
                            if (lineMatchesTarget(line)) {
                                currentEntryMatched = true
                                activeHits.add(line.trim())
                            }
                        } else if (indent > 4) {
                            val header = currentEntryHeader
                                ?: throw IllegalStateException("BLOCKED_OS_ALARM_PARSE: Pending alarm detail line without parent entry: $line")
                            if (lineMatchesTarget(line)) {
                                if (!currentEntryMatched) {
                                    activeHits.add("$header [${line.trim()}]")
                                    currentEntryMatched = true
                                }
                            }
                        } else {
                            throw IllegalStateException("BLOCKED_OS_ALARM_PARSE: Unexpected indentation in pending alarms section: $line")
                        }
                    }
                    "PENDING_BLOCKED" -> {
                        val trimmed = line.trim()
                        if (trimmed != "none" && lineMatchesTarget(line)) {
                            activeHits.add("Pending blocked alarm: $trimmed")
                        }
                    }
                    "SCHEDULED_USER_WAKEUPS" -> {
                        val trimmed = line.trim()
                        val countMatch = userWakeupCountRegex.matchEntire(line)
                        if (countMatch != null) {
                            declaredUserWakeupsCount = countMatch.groupValues[1].toIntOrNull()
                                ?: throw IllegalStateException("BLOCKED_OS_ALARM_PARSE: Invalid user wakeups count: $line")
                        } else if (!trimmed.startsWith("User wakeup store file path:")) {
                            seenUserWakeupsDetailAfterCount += 1
                            if (lineMatchesTarget(line)) {
                                activeHits.add("Scheduled user wakeup: $trimmed")
                            }
                        }
                    }
                    "PAST_DUE" -> {
                        val trimmed = line.trim()
                        val isDelaySummary = trimmed.startsWith("Number of delayed alarms:") ||
                            trimmed.startsWith("Max delay time:")
                        if (!isDelaySummary) {
                            pastDueBodyLineCount += 1
                            if (pastDueExpectsBody || lineMatchesTarget(line)) {
                                if (lineMatchesTarget(line)) {
                                    activeHits.add("Past-due alarm: $trimmed")
                                }
                            }
                        }
                    }
                    "ROOT", "IGNORED", "POST_PENDING_STATS", "UNKNOWN" -> Unit
                }
            }

            closeSectionIfPending("<EOF>")

            check(
                seenNextAlarmClock &&
                    seenPendingAlarms &&
                    pendingAlarmsClosed &&
                    seenPendingBlocked &&
                    seenPendingPerUid &&
                    seenScheduledUserWakeups &&
                    seenPastDue &&
                    seenPostPendingBoundary
            ) {
                "BLOCKED_OS_ALARM_PARSE: Truncated or incomplete dumpsys alarm output (" +
                    "nextAlarmClock=$seenNextAlarmClock, pendingAlarms=$seenPendingAlarms, " +
                    "pendingClosed=$pendingAlarmsClosed, pendingBlocked=$seenPendingBlocked, " +
                    "pendingPerUid=$seenPendingPerUid, scheduledWakeups=$seenScheduledUserWakeups, " +
                    "pastDue=$seenPastDue, postBoundary=$seenPostPendingBoundary)"
            }

            return activeHits
        }

        internal fun validateCycle1RolledOverDeV1Snapshot(
            snapshot: DirectBootAlarmSnapshot,
            expectedAlarmId: Long = 9996L,
            firedTriggerTime: Long = 1796302093232L,
            expectedTriggerTime: Long = 1796338800000L,
            expectedTimeLabel: String = "08:00"
        ) {
            check(
                snapshot.alarmId == expectedAlarmId &&
                    snapshot.triggerTime == expectedTriggerTime &&
                    snapshot.triggerTime > firedTriggerTime &&
                    snapshot.label.isEmpty() &&
                    snapshot.timeLabel == expectedTimeLabel &&
                    snapshot.schemaVersion == DirectBootAlarmSnapshot.CURRENT_SCHEMA_VERSION &&
                    snapshot.timezonePolicy == Alarm.TIMEZONE_POLICY_LOCAL
            ) {
                "BLOCKED_CYCLE1_OS7_CLEANUP: DE V1 scalar does not match Cycle 1 rolled-over ${expectedAlarmId}L: $snapshot"
            }
        }

        internal data class Notif2004ActionPiSnapshot(
            val creatorPackage: String?,
            val creatorUid: Int?,
            val piIdentity: Any?
        )

        internal data class Notif2004Snapshot(
            val notificationId: Int,
            val packageName: String?,
            val uid: Int?,
            val contentIntentPackage: String?,
            val contentIntentUid: Int?,
            val contentIntentIdentity: Any?,
            val actions: List<Notif2004ActionPiSnapshot>
        )

        internal data class Notif2004CleanupOutcome(
            val notifInitiallyPresent: Boolean,
            val notifDismissed: Boolean,
            val targetSkipPisCancelled: Boolean,
            val skippedNotif2004DueToSurvivingAlarm: Boolean
        )

        internal interface Notif2004CleanupPort {
            fun readActiveNotif2004(): Notif2004Snapshot?
            fun readMainContentPiIdentity(): Any?
            fun readAllowedTargetSkipPiIdentities(): Set<Any>
            fun stopObserving()
            fun dismissNotif2004()
            fun sleepStep(stepMs: Long)
            fun nowMs(): Long
            fun cancelTargetSkipPis()
        }

        internal fun runNotif2004ThenCancelSkipPiOrdering(
            allowClearNotif2004AndMainPi0: Boolean,
            expectedPackageName: String,
            expectedUid: Int,
            expectedNotifId: Int = NextAlarmNotifier.NOTIFICATION_ID_PERSISTENT,
            timeoutMs: Long = 5_000L,
            pollIntervalMs: Long = 50L,
            port: Notif2004CleanupPort
        ): Notif2004CleanupOutcome {
            if (!allowClearNotif2004AndMainPi0) {
                port.cancelTargetSkipPis()
                check(port.readAllowedTargetSkipPiIdentities().isEmpty()) {
                    "BLOCKED_D4_CLEANUP: Residual target SkipNextReceiver PI remained when surviving alarm exists"
                }
                return Notif2004CleanupOutcome(
                    notifInitiallyPresent = false,
                    notifDismissed = false,
                    targetSkipPisCancelled = true,
                    skippedNotif2004DueToSurvivingAlarm = true
                )
            }

            // 1. Pre-cancel snapshot & ownership validation (while SkipNextReceiver PIs still exist)
            val initialNotif = port.readActiveNotif2004()
            val mainContentPi = port.readMainContentPiIdentity()
            val allowedSkipPis = port.readAllowedTargetSkipPiIdentities()

            if (initialNotif != null) {
                check(initialNotif.notificationId == expectedNotifId) {
                    "BLOCKED_NOTIF_2004_OWNERSHIP: Unexpected notification id=${initialNotif.notificationId}"
                }
                check(initialNotif.packageName == expectedPackageName && initialNotif.uid == expectedUid) {
                    "BLOCKED_NOTIF_2004_OWNERSHIP: Notification creator mismatch pkg=${initialNotif.packageName} uid=${initialNotif.uid}"
                }
                val contentMatches = mainContentPi != null && initialNotif.contentIntentIdentity == mainContentPi
                val allActionsOwned = initialNotif.actions.all { action ->
                    action.piIdentity != null &&
                        action.creatorPackage == expectedPackageName &&
                        action.creatorUid == expectedUid &&
                        action.piIdentity in allowedSkipPis
                }
                validateNotification2004OwnershipState(
                    notif2004Present = true,
                    contentIntentPackage = initialNotif.contentIntentPackage,
                    contentIntentUid = initialNotif.contentIntentUid,
                    contentIntentMatchesExpectedMainPi = contentMatches,
                    allActionIntentsOwned = allActionsOwned,
                    expectedPackageName = expectedPackageName,
                    expectedUid = expectedUid
                )
            } else {
                validateNotification2004OwnershipState(
                    notif2004Present = false,
                    contentIntentPackage = null,
                    contentIntentUid = null,
                    contentIntentMatchesExpectedMainPi = true,
                    allActionIntentsOwned = true,
                    expectedPackageName = expectedPackageName,
                    expectedUid = expectedUid
                )
            }

            // 2. Stop reactive observer and dismiss Notification 2004
            port.stopObserving()
            port.dismissNotif2004()

            // 3. Bounded absence confirmation + repost/race guard (never pass on fixed delay alone)
            if (initialNotif == null) {
                check(port.readActiveNotif2004() == null) {
                    "BLOCKED_D4_CLEANUP: Notification id=$expectedNotifId appeared unexpectedly during stopObserving/dismiss"
                }
                port.sleepStep(pollIntervalMs)
                check(port.readActiveNotif2004() == null) {
                    "BLOCKED_D4_CLEANUP: Notification id=$expectedNotifId reposted after stopObserving/dismiss"
                }
            } else {
                val startMs = port.nowMs()
                var absentConfirmed = false
                while (true) {
                    if (port.readActiveNotif2004() == null) {
                        absentConfirmed = true
                        break
                    }
                    if (port.nowMs() - startMs >= timeoutMs) {
                        break
                    }
                    port.sleepStep(pollIntervalMs)
                }
                check(absentConfirmed) {
                    "BLOCKED_D4_CLEANUP: Notification id=$expectedNotifId remained active after stopObserving+dismiss (${timeoutMs}ms timeout)"
                }
                port.sleepStep(pollIntervalMs)
                check(port.readActiveNotif2004() == null) {
                    "BLOCKED_D4_CLEANUP: Notification id=$expectedNotifId reposted after dismiss"
                }
            }

            // 4. Confirm absence again, then cancel target SkipNextReceiver PIs and verify absence
            check(port.readActiveNotif2004() == null) {
                "BLOCKED_D4_CLEANUP: Notification id=$expectedNotifId active immediately before SkipNextReceiver PI cancel"
            }
            port.cancelTargetSkipPis()
            check(port.readAllowedTargetSkipPiIdentities().isEmpty()) {
                "BLOCKED_D4_CLEANUP: Residual SkipNextReceiver PI remained after cancel"
            }

            // 5. Post-Skip-cancel repost guard
            check(port.readActiveNotif2004() == null) {
                "BLOCKED_D4_CLEANUP: Notification id=$expectedNotifId reposted after SkipNextReceiver PI cancel"
            }

            return Notif2004CleanupOutcome(
                notifInitiallyPresent = initialNotif != null,
                notifDismissed = initialNotif != null,
                targetSkipPisCancelled = true,
                skippedNotif2004DueToSurvivingAlarm = false
            )
        }

        internal data class V2ShowIntentPiSnapshot(
            val creatorPackage: String?,
            val creatorUid: Int?,
            val requestCode: Int,
            val uriString: String?,
            val componentShortName: String?
        )

        internal interface V2ShowIntentCleanupPort {
            fun buildExpectedShowUri(identity: DirectBootV2NormalIntentIdentity): String
            fun lookupShowIntent(identity: DirectBootV2NormalIntentIdentity): V2ShowIntentPiSnapshot?
            fun cancelShowIntent(identity: DirectBootV2NormalIntentIdentity, snapshot: V2ShowIntentPiSnapshot)
        }

        internal enum class V2ShowIntentCancelOutcome {
            CANCELLED,
            SAFE_ABSENT
        }

        internal fun buildValidatedV2ShowIntentIdentity(
            occ: D4IsolatedOccurrenceGrant
        ): DirectBootV2NormalIntentIdentity {
            check(
                occ.alarmId > 0L &&
                    occ.generation >= 1 &&
                    occ.instanceToken.isNotBlank() &&
                    occ.triggerTime > 0L &&
                    occ.restoreEpoch > 0L
            ) {
                "BLOCKED_D4_CLEANUP: Invalid occurrence identity for V2 showIntent: $occ"
            }
            return DirectBootV2NormalIntentIdentity(
                alarmId = occ.alarmId,
                generation = occ.generation,
                instanceToken = occ.instanceToken,
                triggerTime = occ.triggerTime,
                restoreEpoch = occ.restoreEpoch
            )
        }

        internal fun verifyV2ShowIntentUriContract(
            identity: DirectBootV2NormalIntentIdentity,
            actualUriString: String?,
            failurePrefix: String = "BLOCKED_D4_CLEANUP"
        ): String {
            val expectedUri = DirectBootV2ShowIntentFactory.createShowUriString(identity)
            val canonicalDigestUri =
                "${DirectBootV2ShowIntentFactory.URI_SCHEME}://${DirectBootV2ShowIntentFactory.URI_AUTHORITY_SHOW}/alarm/${identity.alarmId}/v2/${identity.computeDigest()}"
            check(expectedUri == canonicalDigestUri) {
                "$failurePrefix: DirectBootV2ShowIntentFactory canonical URI divergence: $expectedUri vs $canonicalDigestUri"
            }
            check(actualUriString == expectedUri) {
                "$failurePrefix: V2 showIntent URI mismatch: actual='$actualUriString' expected='$expectedUri'"
            }
            return expectedUri
        }

        internal fun isV2ShowIntentPresentForOccurrence(
            occ: D4IsolatedOccurrenceGrant,
            expectedPackageName: String,
            expectedUid: Int,
            port: V2ShowIntentCleanupPort
        ): Boolean {
            val identity = buildValidatedV2ShowIntentIdentity(occ)
            val builtUri = port.buildExpectedShowUri(identity)
            verifyV2ShowIntentUriContract(identity, builtUri, "BLOCKED_D4_CLEANUP")
            val pi = port.lookupShowIntent(identity) ?: return false
            check(
                pi.creatorPackage == expectedPackageName &&
                    pi.creatorUid == expectedUid &&
                    pi.requestCode == DirectBootV2ShowIntentFactory.SHOW_REQUEST_CODE_V2
            ) {
                "BLOCKED_D4_CLEANUP: V2 showIntent ownership/requestCode mismatch during readback: $pi"
            }
            if (pi.uriString != null) {
                verifyV2ShowIntentUriContract(identity, pi.uriString, "BLOCKED_D4_CLEANUP")
            }
            return true
        }

        internal fun cancelV2ShowIntentForOccurrence(
            occ: D4IsolatedOccurrenceGrant,
            expectedPackageName: String,
            expectedUid: Int,
            allowAbsent: Boolean = true,
            failurePrefix: String = "BLOCKED_D4_CLEANUP",
            port: V2ShowIntentCleanupPort
        ): V2ShowIntentCancelOutcome {
            val identity = buildValidatedV2ShowIntentIdentity(occ)
            val builtUri = port.buildExpectedShowUri(identity)
            val expectedUri = verifyV2ShowIntentUriContract(identity, builtUri, failurePrefix)
            val piBefore = port.lookupShowIntent(identity)
            if (piBefore == null) {
                check(allowAbsent) {
                    "$failurePrefix: Expected V2 showIntent(rc=${DirectBootV2ShowIntentFactory.SHOW_REQUEST_CODE_V2}) PI absent for alarm ${occ.alarmId}"
                }
                return V2ShowIntentCancelOutcome.SAFE_ABSENT
            }
            check(piBefore.requestCode == DirectBootV2ShowIntentFactory.SHOW_REQUEST_CODE_V2) {
                "$failurePrefix: V2 showIntent requestCode mismatch: actual=${piBefore.requestCode} expected=${DirectBootV2ShowIntentFactory.SHOW_REQUEST_CODE_V2}"
            }
            check(piBefore.creatorPackage == expectedPackageName) {
                "$failurePrefix: V2 showIntent(rc=${DirectBootV2ShowIntentFactory.SHOW_REQUEST_CODE_V2}) creatorPackage mismatch: ${piBefore.creatorPackage}"
            }
            check(piBefore.creatorUid == expectedUid) {
                "$failurePrefix: V2 showIntent(rc=${DirectBootV2ShowIntentFactory.SHOW_REQUEST_CODE_V2}) creatorUid mismatch: ${piBefore.creatorUid}"
            }
            verifyV2ShowIntentUriContract(identity, piBefore.uriString ?: expectedUri, failurePrefix)

            port.cancelShowIntent(identity, piBefore)

            val piAfter = port.lookupShowIntent(identity)
            check(piAfter == null) {
                "$failurePrefix: Residual V2 showIntent(rc=${DirectBootV2ShowIntentFactory.SHOW_REQUEST_CODE_V2}) PI remained after cancel for alarm ${occ.alarmId}"
            }
            return V2ShowIntentCancelOutcome.CANCELLED
        }

        internal fun validateCycle2ShowIntent91702RevokedGrantAndReceipts(
            grant: D4IsolatedCapabilityGrant?,
            receipts9996: List<DirectBootOccurrenceReceipt>,
            allReceiptCount: Long,
            expectedSessionToken: String = "d4-sess-66ae7956",
            expectedAlarmId: Long = 9996L,
            expectedBootCount: Int = 4
        ): D4IsolatedOccurrenceGrant {
            check(
                grant != null &&
                    grant.revoked &&
                    grant.schemaVersion == 1 &&
                    grant.testSuiteTag == "D4_REAL_OS_FBE" &&
                    grant.sessionToken == expectedSessionToken &&
                    grant.targetBootCount == expectedBootCount &&
                    grant.allowedOccurrences.size == 1
            ) {
                "BLOCKED_CYCLE2_SHOWINTENT_R1: Revoked D4 grant invalid or missing for Cycle 2: $grant"
            }
            val occ = grant.allowedOccurrences.single()
            check(
                occ.alarmId == expectedAlarmId &&
                    occ.generation == 1 &&
                    occ.triggerTime > 0L &&
                    occ.restoreEpoch > 0L &&
                    occ.admitted &&
                    occ.instanceToken == "d4-v2-token-$expectedAlarmId-$expectedSessionToken"
            ) {
                "BLOCKED_CYCLE2_SHOWINTENT_R1: Invalid Cycle 2 occurrence identity: $occ"
            }
            check(allReceiptCount == 2L && receipts9996.size == 2) {
                "BLOCKED_CYCLE2_SHOWINTENT_R1: Expected 2 Room 38 audit receipts (Cycle 1 + Cycle 2), found total=$allReceiptCount alarm9996=${receipts9996.size}"
            }
            val cycle1Present = receipts9996.any {
                it.alarmId == expectedAlarmId &&
                    it.generation == 1 &&
                    it.instanceToken == "d4-v2-token-9996-d4-sess-c7d203fc" &&
                    it.consumerOutcome == "CONSUMED_DELIVERED"
            }
            check(cycle1Present) {
                "BLOCKED_CYCLE2_SHOWINTENT_R1: Cycle 1 Room 38 audit receipt missing or altered"
            }
            val expectedKey = computeD4OccurrenceKey(occ)
            val cycle2ByKey = receipts9996.singleOrNull { it.occurrenceKey == expectedKey }
            val matchedCycle2 = findUniqueDeliveredReceiptForD4Occurrence(
                receiptsForAlarm = receipts9996,
                receiptByPrimaryKey = cycle2ByKey,
                occ = occ,
                issuedAtEpochMs = grant.issuedAtEpochMs,
                expiryEpochMs = grant.expiryEpochMs
            )
            check(matchedCycle2 != null) {
                "BLOCKED_CYCLE2_SHOWINTENT_R1: Missing unique exact Cycle 2 Room 38 CONSUMED_DELIVERED receipt ($expectedKey)"
            }
            return occ
        }

        internal fun assertOnlyExpectedCycle2ShowIntent91702Residual(
            blocks: List<String>,
            packageName: String,
            expectedUid: Int,
            directBootActivityCmp: String,
            revokedOcc: D4IsolatedOccurrenceGrant,
            stageLabel: String
        ) {
            check(blocks.size == 1) {
                "BLOCKED_CYCLE2_SHOWINTENT_R1 ($stageLabel): Expected exactly 1 package PendingIntent, found ${blocks.size}: ${blocks.joinToString(" | ")}"
            }
            val block = blocks.single()
            val identity = buildValidatedV2ShowIntentIdentity(revokedOcc)
            val expectedUri = DirectBootV2ShowIntentFactory.createShowUriString(identity)
            val expectedRc = DirectBootV2ShowIntentFactory.SHOW_REQUEST_CODE_V2.toString()

            val uidOk = Regex("""\buid=$expectedUid(?:\D|$)""").containsMatchIn(block)
            val pkgOk = Regex("""\bpackageName=${Regex.escape(packageName)}(?:\s|$)""").containsMatchIn(block)
            val typeOk = Regex("""\btype=startActivity(?:\s|$)""").containsMatchIn(block)
            val flagsOk = Regex("""\bflags=0x4000000(?:\s|$)""").containsMatchIn(block)
            val rcOk = Regex("""\brequestCode=$expectedRc(?:\D|$)""").containsMatchIn(block)
            val uriOk = Regex("""\bdat=${Regex.escape(expectedUri)}(?:\s|$)""").containsMatchIn(block)
            val cmpOk = Regex("""\bcmp=${Regex.escape(directBootActivityCmp)}(?:\s|$)""").containsMatchIn(block)

            check(uidOk && pkgOk && typeOk && flagsOk && rcOk && uriOk && cmpOk) {
                "BLOCKED_CYCLE2_SHOWINTENT_R1 ($stageLabel): PendingIntent identity mismatch (uid=$uidOk pkg=$pkgOk type=$typeOk flags=$flagsOk rc=$rcOk uri=$uriOk cmp=$cmpOk): $block"
            }
        }

        // =====================================================================
        // KNO-228 Cycle 3 OS-5 Partial-Delivery Scoped Recovery (d4-sess-9faaff00)
        // =====================================================================

        internal const val CYCLE3_SESSION_TOKEN = "d4-sess-9faaff00"
        internal const val CYCLE3_TEST_SUITE_TAG = "D4_REAL_OS_FBE"
        internal const val CYCLE3_TARGET_BOOT_COUNT = 5
        internal const val CYCLE3_ALARM_1_ID = 9996L
        internal const val CYCLE3_ALARM_2_ID = 9999L
        internal val CYCLE3_TARGET_IDS = setOf(CYCLE3_ALARM_1_ID, CYCLE3_ALARM_2_ID)
        internal const val CYCLE3_RESTORE_EPOCH = 1796363890334L
        internal const val CYCLE3_ALARM_1_TRIGGER = 1796364070334L
        internal const val CYCLE3_ALARM_2_TRIGGER = 1796364190334L
        internal const val CYCLE3_TOKEN_9996 = "d4-v2-token-9996-d4-sess-9faaff00"
        internal const val CYCLE3_TOKEN_9999 = "d4-v2-token-9999-d4-sess-9faaff00"

        internal enum class Cycle3StartupClass {
            A_F1R_EXACT,
            B_STARTUP_NOTIF_PI_ONLY,
            C_WORKER_STARTED_LEDGER_UNCONSUMED,
            D_CYCLE3_VALID_RECEIPT_COMMITTED,
            ALREADY_CLEAN,
            E_IN_FLIGHT_STATE_TRANSITION,
            F_IDENTITY_MISMATCH,
            G_UNKNOWN_OR_CORRUPT
        }

        internal enum class Cycle3PreconditionOutcome {
            PROCEED_SCOPED_RECOVERY,
            READBACK_ONLY_CLEAN,
            BLOCKED
        }

        internal data class Cycle3StateSnapshot(
            val bootCount: Int,
            val userUnlocked: Boolean,
            val routeLegacyOnly: Boolean,
            val sharedGateEnabled: Boolean,
            val v2DeliveryCapableEnabled: Boolean,
            val defaultAlarmSeeded: Boolean,
            val appOpsFullScreenAllow: Boolean,
            val runningWorkNames: List<String>,
            val grant: D4IsolatedCapabilityGrant?,
            val grantRawCorrupt: Boolean = false,
            val queueState: QueueStorageState,
            val deliveryLedgerState: LedgerStorageState,
            val witnessLedgerState: WitnessLedgerState,
            val durableOwnerResult: OwnerReadResult,
            val markerResult: MarkerReadResult,
            val missedStoreState: MissedStoreStorageState,
            val deV1Snapshot: DirectBootAlarmSnapshot?,
            val ceTakeoverState: CeTakeoverStorageState,
            val ceAlarms: List<Alarm>,
            val allRoom38Receipts: List<DirectBootOccurrenceReceipt>,
            val targetV2ShowIntentIds: Set<Long> = emptySet(),
            val targetV2NormalPiIds: Set<Long> = emptySet(),
            val targetOtherPiIds: Set<Long> = emptySet(),
            val otherSessionPiCount: Int = 0,
            val hasUnknownTargetOsAlarm: Boolean = false,
            val notif2004Present: Boolean = false,
            val notif6503Present: Boolean = false,
            val notif1011Present: Boolean = false,
            val activeServiceOrAudioDetected: Boolean = false,
            val allowUnrelatedSurvivors: Boolean = false
        )

        internal data class Cycle3ClassificationResult(
            val startupClass: Cycle3StartupClass,
            val outcome: Cycle3PreconditionOutcome,
            val reason: String,
            val validCycle3Receipt: DirectBootOccurrenceReceipt? = null,
            val targetDeliveredCount: Int = 0,
            val targetWitnessCount: Int = 0,
            val targetQueueCount: Int = 0,
            val targetCeTakeoverCount: Int = 0,
            val targetCeAlarmIds: Set<Long> = emptySet(),
            val unrelatedCeAlarmIds: Set<Long> = emptySet()
        )

        internal data class Cycle3RecoveryOutcome(
            val classification: Cycle3ClassificationResult,
            val mutated: Boolean,
            val executionLog: List<String>,
            val cycle3ReceiptPreserved: Boolean,
            val finalReceiptCount: Int,
            val otherSessionPisPreservedCount: Int
        )

        internal interface Cycle3PartialDeliveryPort {
            fun readSnapshot(): Cycle3StateSnapshot
            fun cancelTargetOsAndPendingIntents(
                snapshot: Cycle3StateSnapshot,
                occs: List<D4IsolatedOccurrenceGrant>
            ): List<String>
            fun retireDeDeliveryLedgerTargets(): Int
            fun retireDeWitnessLedgerTargets(): Int
            fun removeDeQueueTargets(): Int
            fun readDeliveryLedgerTargetCountLocked(): Int
            fun retireDurableOwnerV2ActiveToIdle(): String
            fun retireRegistrationMarkerTarget(): String
            fun revokeCycle3Grant(): Boolean
            fun releaseTargetCeTakeoverRecords(): Int
            fun deleteTargetCeAlarmsWithRoom38Toctou(
                expectedCycle1: DirectBootOccurrenceReceipt,
                expectedCycle2: DirectBootOccurrenceReceipt,
                expectedValidCycle3: DirectBootOccurrenceReceipt?
            ): Int
            fun cleanupNotificationsWithA2Ordering(
                remainingAllCeIds: List<Long>,
                remainingEnabledCeIds: List<Long>,
                targetIds: Set<Long>,
                deV1AlarmId: Long?
            ): SharedCleanupDecision
        }

        internal fun expectedCycle1Room38Receipt(): DirectBootOccurrenceReceipt = DirectBootOccurrenceReceipt(
            occurrenceKey = "ce_takeover_normal_9996_gen1_d4-v2-token-9996-d4-sess-c7d203fc_trig1796302093232",
            sourceRecordId = "delivery_NORMAL_9996_gen1_d4-v2-token-9996-d4-sess-c7d203fc_trig1796302093232",
            recordType = "DELIVERED",
            alarmId = 9996L,
            triggerTime = 1796302093232L,
            generation = 1,
            instanceToken = "d4-v2-token-9996-d4-sess-c7d203fc",
            restoreEpoch = 1796301913232L,
            sourcePayloadHash = "b177a07228495d343a0321dfa18d3fb05c656ac7be83407b3b2e8b83da1b946c",
            consumerOutcome = "CONSUMED_DELIVERED",
            completionSequence = 0L,
            completedAt = 1796302093345L
        )

        internal fun expectedCycle2Room38Receipt(): DirectBootOccurrenceReceipt = DirectBootOccurrenceReceipt(
            occurrenceKey = "ce_takeover_normal_9996_gen1_d4-v2-token-9996-d4-sess-66ae7956_trig1796359578831",
            sourceRecordId = "delivery_NORMAL_9996_gen1_d4-v2-token-9996-d4-sess-66ae7956_trig1796359578831",
            recordType = "DELIVERED",
            alarmId = 9996L,
            triggerTime = 1796359578831L,
            generation = 1,
            instanceToken = "d4-v2-token-9996-d4-sess-66ae7956",
            restoreEpoch = 1796359398831L,
            sourcePayloadHash = "0047015cfa091d69547b809fa4310f3d03d1b7cef105cab569c12618e58a0fa3",
            consumerOutcome = "CONSUMED_DELIVERED",
            completionSequence = 0L,
            completedAt = 1796359578968L
        )

        internal fun isExpectedCycle1And2Room38Intact(receipts: List<DirectBootOccurrenceReceipt>): Boolean {
            val c1Expected = expectedCycle1Room38Receipt()
            val c2Expected = expectedCycle2Room38Receipt()
            val c1Matches = receipts.filter {
                it.occurrenceKey == c1Expected.occurrenceKey || it.instanceToken == c1Expected.instanceToken
            }
            val c2Matches = receipts.filter {
                it.occurrenceKey == c2Expected.occurrenceKey || it.instanceToken == c2Expected.instanceToken
            }
            return c1Matches.size == 1 && c1Matches.single() == c1Expected &&
                c2Matches.size == 1 && c2Matches.single() == c2Expected
        }

        internal fun validateCycle3Room38Receipt(
            receipt: DirectBootOccurrenceReceipt,
            windowStartMs: Long = CYCLE3_RESTORE_EPOCH,
            windowEndMs: Long = CYCLE3_RESTORE_EPOCH + 1_800_000L
        ): Boolean {
            val expectedKey = DirectBootCeTakeoverStore.computeOccurrenceKey(
                alarmId = CYCLE3_ALARM_1_ID,
                triggerTime = CYCLE3_ALARM_1_TRIGGER,
                generation = 1,
                instanceToken = CYCLE3_TOKEN_9996
            )
            val expectedSourceRecordId = DirectBootDeliveryRecord.computeRecordId(
                kind = DirectBootDeliveryRecord.KIND_NORMAL,
                alarmId = CYCLE3_ALARM_1_ID,
                triggerTime = CYCLE3_ALARM_1_TRIGGER,
                generation = 1,
                instanceToken = CYCLE3_TOKEN_9996
            )
            if (receipt.occurrenceKey != expectedKey) return false
            if (receipt.sourceRecordId != expectedSourceRecordId) return false
            if (receipt.recordType != DirectBootDeliveryRecord.KIND_NORMAL.let { "DELIVERED" }) return false
            if (receipt.alarmId != CYCLE3_ALARM_1_ID) return false
            if (receipt.triggerTime != CYCLE3_ALARM_1_TRIGGER) return false
            if (receipt.generation != 1) return false
            if (receipt.instanceToken != CYCLE3_TOKEN_9996) return false
            if (receipt.restoreEpoch != CYCLE3_RESTORE_EPOCH) return false
            if (receipt.consumerOutcome != "CONSUMED_DELIVERED" && receipt.consumerOutcome != "CONSUMED_MISSED") {
                return false
            }
            if (receipt.completionSequence != 0L) return false
            if (receipt.completedAt !in windowStartMs..windowEndMs) return false
            val expectedHash = DirectBootEventConsumerEngine.calculateCanonicalPayloadHashV2(
                sourceRecordId = expectedSourceRecordId,
                recordType = "DELIVERED",
                alarmId = CYCLE3_ALARM_1_ID,
                triggerTime = CYCLE3_ALARM_1_TRIGGER,
                eventTimestamp = receipt.completedAt,
                generation = 1,
                instanceToken = CYCLE3_TOKEN_9996,
                restoreEpoch = CYCLE3_RESTORE_EPOCH,
                metadataString = "V2_INTENT_DELIVERY"
            )
            return receipt.sourcePayloadHash == expectedHash
        }

        internal fun isCycle3TargetDeliveryRecord(rec: DirectBootDeliveryRecord): Boolean {
            return rec.alarmId in CYCLE3_TARGET_IDS &&
                rec.generation == 1 &&
                rec.restoreEpoch == CYCLE3_RESTORE_EPOCH &&
                (
                    (rec.alarmId == CYCLE3_ALARM_1_ID && rec.instanceToken == CYCLE3_TOKEN_9996 && rec.triggerTime == CYCLE3_ALARM_1_TRIGGER) ||
                        (rec.alarmId == CYCLE3_ALARM_2_ID && rec.instanceToken == CYCLE3_TOKEN_9999 && rec.triggerTime == CYCLE3_ALARM_2_TRIGGER)
                    )
        }

        internal fun isCycle3TargetWitnessRecord(rec: DirectBootFiredWitnessRecord): Boolean {
            return rec.alarmId in CYCLE3_TARGET_IDS &&
                rec.generation == 1 &&
                rec.restoreEpoch == CYCLE3_RESTORE_EPOCH &&
                (
                    (rec.alarmId == CYCLE3_ALARM_1_ID && rec.instanceToken == CYCLE3_TOKEN_9996 && rec.triggerTime == CYCLE3_ALARM_1_TRIGGER) ||
                        (rec.alarmId == CYCLE3_ALARM_2_ID && rec.instanceToken == CYCLE3_TOKEN_9999 && rec.triggerTime == CYCLE3_ALARM_2_TRIGGER)
                    )
        }

        internal fun isCycle3TargetQueueItem(item: DirectBootQueueItem): Boolean {
            return item.kind == DirectBootQueueItem.KIND_NORMAL &&
                item.alarmId in CYCLE3_TARGET_IDS &&
                item.generation == 1 &&
                item.restoreEpoch == CYCLE3_RESTORE_EPOCH &&
                (
                    (item.alarmId == CYCLE3_ALARM_1_ID && item.instanceToken == CYCLE3_TOKEN_9996 && item.triggerTime == CYCLE3_ALARM_1_TRIGGER) ||
                        (item.alarmId == CYCLE3_ALARM_2_ID && item.instanceToken == CYCLE3_TOKEN_9999 && item.triggerTime == CYCLE3_ALARM_2_TRIGGER)
                    )
        }

        internal fun isCycle3TargetCeTakeoverRecord(rec: CeTakeoverRecord): Boolean {
            return rec.alarmId in CYCLE3_TARGET_IDS &&
                rec.generation == 1 &&
                rec.restoreEpoch == CYCLE3_RESTORE_EPOCH &&
                (
                    (rec.alarmId == CYCLE3_ALARM_1_ID && rec.instanceToken == CYCLE3_TOKEN_9996 && rec.triggerTime == CYCLE3_ALARM_1_TRIGGER) ||
                        (rec.alarmId == CYCLE3_ALARM_2_ID && rec.instanceToken == CYCLE3_TOKEN_9999 && rec.triggerTime == CYCLE3_ALARM_2_TRIGGER)
                    )
        }

        internal fun isCycle3TargetMarkerIdentity(id: DirectBootV2NormalIntentIdentity): Boolean {
            return id.kind == DirectBootV2NormalIntentIdentity.KIND_NORMAL &&
                id.alarmId in CYCLE3_TARGET_IDS &&
                id.generation == 1 &&
                id.restoreEpoch == CYCLE3_RESTORE_EPOCH &&
                (
                    (id.alarmId == CYCLE3_ALARM_1_ID && id.instanceToken == CYCLE3_TOKEN_9996 && id.triggerTime == CYCLE3_ALARM_1_TRIGGER) ||
                        (id.alarmId == CYCLE3_ALARM_2_ID && id.instanceToken == CYCLE3_TOKEN_9999 && id.triggerTime == CYCLE3_ALARM_2_TRIGGER)
                    )
        }

        internal fun isCycle3TargetGrantValid(grant: D4IsolatedCapabilityGrant): Boolean {
            if (grant.schemaVersion != 1) return false
            if (grant.testSuiteTag != CYCLE3_TEST_SUITE_TAG) return false
            if (grant.sessionToken != CYCLE3_SESSION_TOKEN) return false
            if (grant.targetBootCount != CYCLE3_TARGET_BOOT_COUNT) return false
            if (grant.issuedAtEpochMs != CYCLE3_RESTORE_EPOCH) return false
            if (grant.expiryEpochMs <= grant.issuedAtEpochMs) return false
            if (grant.allowedOccurrences.size != 2) return false
            val occ1 = grant.allowedOccurrences.singleOrNull { it.alarmId == CYCLE3_ALARM_1_ID } ?: return false
            val occ2 = grant.allowedOccurrences.singleOrNull { it.alarmId == CYCLE3_ALARM_2_ID } ?: return false
            val ok1 = occ1.generation == 1 &&
                occ1.instanceToken == CYCLE3_TOKEN_9996 &&
                occ1.triggerTime == CYCLE3_ALARM_1_TRIGGER &&
                occ1.restoreEpoch == CYCLE3_RESTORE_EPOCH
            val ok2 = occ2.generation == 1 &&
                occ2.instanceToken == CYCLE3_TOKEN_9999 &&
                occ2.triggerTime == CYCLE3_ALARM_2_TRIGGER &&
                occ2.restoreEpoch == CYCLE3_RESTORE_EPOCH
            return ok1 && ok2
        }

        internal fun classifyCycle3StartupState(snapshot: Cycle3StateSnapshot): Cycle3ClassificationResult {
            fun blocked(cls: Cycle3StartupClass, reason: String) = Cycle3ClassificationResult(
                startupClass = cls,
                outcome = Cycle3PreconditionOutcome.BLOCKED,
                reason = reason
            )

            if (!snapshot.userUnlocked) {
                return blocked(Cycle3StartupClass.G_UNKNOWN_OR_CORRUPT, "User CE storage is locked")
            }
            if (!snapshot.routeLegacyOnly || snapshot.sharedGateEnabled || snapshot.v2DeliveryCapableEnabled) {
                return blocked(
                    Cycle3StartupClass.F_IDENTITY_MISMATCH,
                    "Governance violation: routeLegacyOnly=${snapshot.routeLegacyOnly}, sharedGate=${snapshot.sharedGateEnabled}, v2Capable=${snapshot.v2DeliveryCapableEnabled}"
                )
            }
            if (snapshot.runningWorkNames.isNotEmpty()) {
                return blocked(
                    Cycle3StartupClass.E_IN_FLIGHT_STATE_TRANSITION,
                    "WorkManager jobs still running: ${snapshot.runningWorkNames}"
                )
            }
            if (snapshot.bootCount != CYCLE3_TARGET_BOOT_COUNT) {
                return blocked(
                    Cycle3StartupClass.F_IDENTITY_MISMATCH,
                    "Expected boot_count=$CYCLE3_TARGET_BOOT_COUNT, found ${snapshot.bootCount}"
                )
            }
            if (!snapshot.defaultAlarmSeeded || !snapshot.appOpsFullScreenAllow) {
                return blocked(
                    Cycle3StartupClass.G_UNKNOWN_OR_CORRUPT,
                    "Precondition mismatch: defaultAlarmSeeded=${snapshot.defaultAlarmSeeded}, appOpsAllow=${snapshot.appOpsFullScreenAllow}"
                )
            }
            if (snapshot.activeServiceOrAudioDetected || snapshot.hasUnknownTargetOsAlarm) {
                return blocked(
                    Cycle3StartupClass.G_UNKNOWN_OR_CORRUPT,
                    "Active alarm service/audio=${snapshot.activeServiceOrAudioDetected}, unknownOsAlarm=${snapshot.hasUnknownTargetOsAlarm}"
                )
            }

            // Check storage integrity across all DE & CE stores
            if (snapshot.grantRawCorrupt) {
                return blocked(Cycle3StartupClass.G_UNKNOWN_OR_CORRUPT, "D4 isolated capability grant corrupt")
            }
            when (snapshot.queueState) {
                is QueueStorageState.Corrupt -> return blocked(Cycle3StartupClass.G_UNKNOWN_OR_CORRUPT, "DE Queue corrupt: ${snapshot.queueState.reason}")
                is QueueStorageState.UnsupportedSchema -> return blocked(Cycle3StartupClass.G_UNKNOWN_OR_CORRUPT, "DE Queue unsupported schema: ${snapshot.queueState.foundVersion}")
                else -> Unit
            }
            when (snapshot.deliveryLedgerState) {
                is LedgerStorageState.Corrupt -> return blocked(Cycle3StartupClass.G_UNKNOWN_OR_CORRUPT, "DeliveryLedger corrupt: ${snapshot.deliveryLedgerState.reason}")
                is LedgerStorageState.UnsupportedSchema -> return blocked(Cycle3StartupClass.G_UNKNOWN_OR_CORRUPT, "DeliveryLedger unsupported schema: ${snapshot.deliveryLedgerState.foundVersion}")
                else -> Unit
            }
            when (snapshot.witnessLedgerState) {
                is WitnessLedgerState.Corrupt -> return blocked(Cycle3StartupClass.G_UNKNOWN_OR_CORRUPT, "FiredWitnessLedger corrupt: ${snapshot.witnessLedgerState.reason}")
                is WitnessLedgerState.UnsupportedSchema -> return blocked(Cycle3StartupClass.G_UNKNOWN_OR_CORRUPT, "FiredWitnessLedger unsupported schema: ${snapshot.witnessLedgerState.foundVersion}")
                else -> Unit
            }
            when (snapshot.missedStoreState) {
                is MissedStoreStorageState.Corrupt -> return blocked(Cycle3StartupClass.G_UNKNOWN_OR_CORRUPT, "MissedStore corrupt: ${snapshot.missedStoreState.reason}")
                is MissedStoreStorageState.UnsupportedSchema -> return blocked(Cycle3StartupClass.G_UNKNOWN_OR_CORRUPT, "MissedStore unsupported schema: ${snapshot.missedStoreState.foundVersion}")
                is MissedStoreStorageState.PersistenceUncertain -> return blocked(Cycle3StartupClass.G_UNKNOWN_OR_CORRUPT, "MissedStore uncertain: ${snapshot.missedStoreState.reason}")
                is MissedStoreStorageState.ValidWithRecords -> {
                    if (snapshot.missedStoreState.records.any { it.alarmId in CYCLE3_TARGET_IDS || it.instanceToken.contains(CYCLE3_SESSION_TOKEN) }) {
                        return blocked(Cycle3StartupClass.G_UNKNOWN_OR_CORRUPT, "Unexpected target MissedStore record present")
                    }
                }
                else -> Unit
            }
            when (snapshot.durableOwnerResult) {
                is OwnerReadResult.Corrupt -> return blocked(Cycle3StartupClass.G_UNKNOWN_OR_CORRUPT, "DurableOwner corrupt: ${snapshot.durableOwnerResult.reason}")
                is OwnerReadResult.UnsupportedSchema -> return blocked(Cycle3StartupClass.G_UNKNOWN_OR_CORRUPT, "DurableOwner unsupported schema: ${snapshot.durableOwnerResult.foundVersion}")
                is OwnerReadResult.Absent -> return blocked(Cycle3StartupClass.G_UNKNOWN_OR_CORRUPT, "DurableOwner absent")
                is OwnerReadResult.Success -> {
                    if (snapshot.durableOwnerResult.owner.state == OwnerState.HANDOVER_PENDING) {
                        return blocked(Cycle3StartupClass.E_IN_FLIGHT_STATE_TRANSITION, "DurableOwner in HANDOVER_PENDING")
                    }
                }
            }
            when (snapshot.markerResult) {
                is MarkerReadResult.Corrupt -> return blocked(Cycle3StartupClass.G_UNKNOWN_OR_CORRUPT, "RegistrationMarker corrupt: ${snapshot.markerResult.reason}")
                is MarkerReadResult.UnsupportedSchema -> return blocked(Cycle3StartupClass.G_UNKNOWN_OR_CORRUPT, "RegistrationMarker unsupported schema: ${snapshot.markerResult.foundVersion}")
                is MarkerReadResult.Absent -> return blocked(Cycle3StartupClass.G_UNKNOWN_OR_CORRUPT, "RegistrationMarker absent")
                is MarkerReadResult.Success -> {
                    val m = snapshot.markerResult.marker
                    if (m.mainState != RegistrationMainState.IDLE || m.cancellingTarget != null || m.registeringTarget != null) {
                        return blocked(
                            Cycle3StartupClass.E_IN_FLIGHT_STATE_TRANSITION,
                            "RegistrationMarker in-flight/blocked: mainState=${m.mainState}, phase=${m.phase}"
                        )
                    }
                }
            }
            when (snapshot.ceTakeoverState) {
                is CeTakeoverStorageState.CeLocked,
                is CeTakeoverStorageState.CeContextRejected,
                is CeTakeoverStorageState.Corrupt,
                is CeTakeoverStorageState.UnsupportedSchema -> {
                    return blocked(Cycle3StartupClass.G_UNKNOWN_OR_CORRUPT, "CeTakeoverStore unverifiable: ${snapshot.ceTakeoverState}")
                }
                else -> Unit
            }

            // Room 38 Cycle 1 & Cycle 2 12-column exact validation
            if (!isExpectedCycle1And2Room38Intact(snapshot.allRoom38Receipts)) {
                return blocked(
                    Cycle3StartupClass.F_IDENTITY_MISMATCH,
                    "Cycle 1 or Cycle 2 Room 38 receipt missing or 12-column mismatch"
                )
            }

            val c1Expected = expectedCycle1Room38Receipt()
            val c2Expected = expectedCycle2Room38Receipt()
            val nonC1C2Receipts = snapshot.allRoom38Receipts.filter {
                it != c1Expected && it != c2Expected
            }
            val cycle3CandidateReceipts = nonC1C2Receipts.filter {
                it.instanceToken == CYCLE3_TOKEN_9996 ||
                    it.instanceToken == CYCLE3_TOKEN_9999 ||
                    it.instanceToken.contains(CYCLE3_SESSION_TOKEN) ||
                    ((it.alarmId in CYCLE3_TARGET_IDS) && it.restoreEpoch == CYCLE3_RESTORE_EPOCH) ||
                    it.occurrenceKey == DirectBootCeTakeoverStore.computeOccurrenceKey(CYCLE3_ALARM_1_ID, CYCLE3_ALARM_1_TRIGGER, 1, CYCLE3_TOKEN_9996) ||
                    it.occurrenceKey == DirectBootCeTakeoverStore.computeOccurrenceKey(CYCLE3_ALARM_2_ID, CYCLE3_ALARM_2_TRIGGER, 1, CYCLE3_TOKEN_9999)
            }
            val unrelatedReceipts = nonC1C2Receipts - cycle3CandidateReceipts.toSet()
            if (unrelatedReceipts.isNotEmpty() && !snapshot.allowUnrelatedSurvivors) {
                return blocked(
                    Cycle3StartupClass.F_IDENTITY_MISMATCH,
                    "Unexpected Room 38 receipt(s) outside Cycle 1/2/3: ${unrelatedReceipts.map { it.occurrenceKey }}"
                )
            }

            val validCycle3Receipt: DirectBootOccurrenceReceipt? = when (cycle3CandidateReceipts.size) {
                0 -> null
                1 -> {
                    val cand = cycle3CandidateReceipts.single()
                    val winStart = snapshot.grant?.issuedAtEpochMs ?: CYCLE3_RESTORE_EPOCH
                    val winEnd = snapshot.grant?.expiryEpochMs ?: (CYCLE3_RESTORE_EPOCH + 1_800_000L)
                    if (!validateCycle3Room38Receipt(cand, winStart, winEnd)) {
                        return blocked(
                            Cycle3StartupClass.F_IDENTITY_MISMATCH,
                            "Invalid or forged Cycle 3 Room 38 receipt: $cand"
                        )
                    }
                    cand
                }
                else -> return blocked(
                    Cycle3StartupClass.F_IDENTITY_MISMATCH,
                    "Multiple Cycle 3 Room 38 receipts detected (${cycle3CandidateReceipts.size})"
                )
            }

            // Grant validation
            val grant = snapshot.grant
            if (grant != null && !isCycle3TargetGrantValid(grant)) {
                return blocked(
                    Cycle3StartupClass.F_IDENTITY_MISMATCH,
                    "D4 capability grant failed Cycle 3 identity validation (session=${grant.sessionToken}, boot=${grant.targetBootCount})"
                )
            }

            // Inspect DE stores for Cycle 3 targets vs drift
            val queueItems = (snapshot.queueState as? QueueStorageState.ValidWithItems)?.items.orEmpty()
            val targetQueueItems = queueItems.filter { it.alarmId in CYCLE3_TARGET_IDS || it.instanceToken.startsWith("d4-v2-token-") }
            for (item in targetQueueItems) {
                if (!isCycle3TargetQueueItem(item)) {
                    return blocked(Cycle3StartupClass.F_IDENTITY_MISMATCH, "Queue item identity mismatch: $item")
                }
            }
            val unrelatedQueueItems = queueItems - targetQueueItems.toSet()
            if (unrelatedQueueItems.isNotEmpty() && !snapshot.allowUnrelatedSurvivors) {
                return blocked(Cycle3StartupClass.F_IDENTITY_MISMATCH, "Unexpected unrelated DE Queue items: ${unrelatedQueueItems.map { it.alarmId }}")
            }

            val deliveryRecords = (snapshot.deliveryLedgerState as? LedgerStorageState.ValidWithRecords)?.records.orEmpty()
            val targetDeliveryRecords = deliveryRecords.filter { it.alarmId in CYCLE3_TARGET_IDS || it.instanceToken.startsWith("d4-v2-token-") }
            for (rec in targetDeliveryRecords) {
                if (!isCycle3TargetDeliveryRecord(rec)) {
                    return blocked(Cycle3StartupClass.F_IDENTITY_MISMATCH, "DeliveryLedger record identity mismatch: $rec")
                }
            }
            val unrelatedDeliveryRecords = deliveryRecords - targetDeliveryRecords.toSet()
            if (unrelatedDeliveryRecords.isNotEmpty() && !snapshot.allowUnrelatedSurvivors) {
                return blocked(Cycle3StartupClass.F_IDENTITY_MISMATCH, "Unexpected unrelated DeliveryLedger records: ${unrelatedDeliveryRecords.map { it.alarmId }}")
            }

            val witnessRecords = (snapshot.witnessLedgerState as? WitnessLedgerState.ValidWithRecords)?.records.orEmpty()
            val targetWitnessRecords = witnessRecords.filter { it.alarmId in CYCLE3_TARGET_IDS || it.instanceToken.startsWith("d4-v2-token-") }
            for (rec in targetWitnessRecords) {
                if (!isCycle3TargetWitnessRecord(rec)) {
                    return blocked(Cycle3StartupClass.F_IDENTITY_MISMATCH, "FiredWitnessLedger record identity mismatch: $rec")
                }
            }
            val unrelatedWitnessRecords = witnessRecords - targetWitnessRecords.toSet()
            if (unrelatedWitnessRecords.isNotEmpty() && !snapshot.allowUnrelatedSurvivors) {
                return blocked(Cycle3StartupClass.F_IDENTITY_MISMATCH, "Unexpected unrelated FiredWitness records: ${unrelatedWitnessRecords.map { it.alarmId }}")
            }

            val ceTakeoverRecords = (snapshot.ceTakeoverState as? CeTakeoverStorageState.ValidWithRecords)?.records.orEmpty()
            val targetCeTakeoverRecords = ceTakeoverRecords.filter { it.alarmId in CYCLE3_TARGET_IDS || it.instanceToken.startsWith("d4-v2-token-") }
            for (rec in targetCeTakeoverRecords) {
                if (!isCycle3TargetCeTakeoverRecord(rec)) {
                    return blocked(Cycle3StartupClass.F_IDENTITY_MISMATCH, "CeTakeover record identity mismatch: $rec")
                }
            }
            val unrelatedCeTakeoverRecords = ceTakeoverRecords - targetCeTakeoverRecords.toSet()
            if (unrelatedCeTakeoverRecords.isNotEmpty() && !snapshot.allowUnrelatedSurvivors) {
                return blocked(Cycle3StartupClass.F_IDENTITY_MISMATCH, "Unexpected unrelated CeTakeover records: ${unrelatedCeTakeoverRecords.map { it.alarmId }}")
            }

            // DurableOwner identity check
            val owner = (snapshot.durableOwnerResult as OwnerReadResult.Success).owner
            if (owner.state == OwnerState.V2_ACTIVE) {
                val sess = owner.activeSession
                val sessValid = sess != null &&
                    sess.alarmId == CYCLE3_ALARM_1_ID &&
                    sess.generation == 1 &&
                    sess.instanceToken == CYCLE3_TOKEN_9996 &&
                    sess.triggerTime == CYCLE3_ALARM_1_TRIGGER &&
                    sess.restoreEpoch == CYCLE3_RESTORE_EPOCH
                if (!sessValid) {
                    return blocked(Cycle3StartupClass.F_IDENTITY_MISMATCH, "DurableOwner V2_ACTIVE belongs to unexpected session: $sess")
                }
            }

            // RegistrationMarker identity check
            val marker = (snapshot.markerResult as MarkerReadResult.Success).marker
            if (marker.activeIdentity != null && !isCycle3TargetMarkerIdentity(marker.activeIdentity)) {
                return blocked(Cycle3StartupClass.F_IDENTITY_MISMATCH, "RegistrationMarker activeIdentity belongs to other occurrence: ${marker.activeIdentity}")
            }

            // DE V1 scalar check
            if (snapshot.deV1Snapshot != null &&
                snapshot.deV1Snapshot.alarmId !in CYCLE3_TARGET_IDS &&
                !snapshot.allowUnrelatedSurvivors
            ) {
                return blocked(Cycle3StartupClass.F_IDENTITY_MISMATCH, "Unexpected DE V1 scalar for alarmId=${snapshot.deV1Snapshot.alarmId}")
            }

            // CE alarms check
            val targetCeAlarms = snapshot.ceAlarms.filter { it.id in CYCLE3_TARGET_IDS }
            for (alarm in targetCeAlarms) {
                val expectedLabel = if (alarm.id == CYCLE3_ALARM_1_ID) "D4 FBE Probe 1" else "D4 FBE Probe 2"
                val expectedHour = 8
                val expectedMinute = if (alarm.id == CYCLE3_ALARM_1_ID) 0 else 2
                val ok = !alarm.isQuickAlarm &&
                    alarm.label == expectedLabel &&
                    alarm.hour == expectedHour &&
                    alarm.minute == expectedMinute &&
                    alarm.generation == 1
                if (!ok) {
                    return blocked(Cycle3StartupClass.F_IDENTITY_MISMATCH, "CE alarm identity mismatch for ${alarm.id}: $alarm")
                }
            }
            val unrelatedCeIds = snapshot.ceAlarms.map { it.id }.filter { it !in CYCLE3_TARGET_IDS }.toSet()
            if (unrelatedCeIds.isNotEmpty() && !snapshot.allowUnrelatedSurvivors) {
                return blocked(Cycle3StartupClass.F_IDENTITY_MISMATCH, "Unexpected CE alarms present: $unrelatedCeIds")
            }

            val hasTargetDeV1 = snapshot.deV1Snapshot != null && snapshot.deV1Snapshot.alarmId in CYCLE3_TARGET_IDS
            val hasTargetPis = snapshot.targetV2ShowIntentIds.isNotEmpty() ||
                snapshot.targetV2NormalPiIds.isNotEmpty() ||
                snapshot.targetOtherPiIds.isNotEmpty()
            val hasTargetNotifs = (!snapshot.allowUnrelatedSurvivors && unrelatedCeIds.isEmpty()) &&
                (snapshot.notif2004Present || snapshot.notif6503Present || snapshot.notif1011Present)
            val anyTargetArtifacts = targetQueueItems.isNotEmpty() ||
                targetDeliveryRecords.isNotEmpty() ||
                targetWitnessRecords.isNotEmpty() ||
                targetCeTakeoverRecords.isNotEmpty() ||
                targetCeAlarms.isNotEmpty() ||
                owner.state != OwnerState.IDLE ||
                marker.activeIdentity != null ||
                hasTargetDeV1 ||
                hasTargetPis ||
                hasTargetNotifs

            // If Grant is absent or already revoked, fail-closed unless ALL Cycle 3 targets are already clean
            if (grant == null || grant.revoked) {
                if (anyTargetArtifacts) {
                    return blocked(
                        Cycle3StartupClass.F_IDENTITY_MISMATCH,
                        "Grant missing or revoked while Cycle 3 target artifacts remain (ce=${targetCeAlarms.map { it.id }}, queue=${targetQueueItems.size}, ledger=${targetDeliveryRecords.size}, owner=${owner.state}, marker=${marker.activeIdentity?.alarmId})"
                    )
                }
                return if (validCycle3Receipt != null) {
                    Cycle3ClassificationResult(
                        startupClass = Cycle3StartupClass.D_CYCLE3_VALID_RECEIPT_COMMITTED,
                        outcome = Cycle3PreconditionOutcome.READBACK_ONLY_CLEAN,
                        reason = "Cycle 3 already clean with valid Cycle 3 Room 38 receipt preserved",
                        validCycle3Receipt = validCycle3Receipt,
                        unrelatedCeAlarmIds = unrelatedCeIds
                    )
                } else {
                    Cycle3ClassificationResult(
                        startupClass = Cycle3StartupClass.ALREADY_CLEAN,
                        outcome = Cycle3PreconditionOutcome.READBACK_ONLY_CLEAN,
                        reason = "Cycle 3 grant already revoked/absent and all Cycle 3 surfaces clean",
                        unrelatedCeAlarmIds = unrelatedCeIds
                    )
                }
            }

            // Grant is active (d4-sess-9faaff00, revoked=false)
            val startupClass = when {
                validCycle3Receipt != null -> Cycle3StartupClass.D_CYCLE3_VALID_RECEIPT_COMMITTED
                targetCeTakeoverRecords.isNotEmpty() ||
                    (targetDeliveryRecords.isNotEmpty() && owner.state == OwnerState.IDLE) ->
                    Cycle3StartupClass.C_WORKER_STARTED_LEDGER_UNCONSUMED
                hasTargetNotifs || hasTargetPis -> Cycle3StartupClass.B_STARTUP_NOTIF_PI_ONLY
                else -> Cycle3StartupClass.A_F1R_EXACT
            }

            return Cycle3ClassificationResult(
                startupClass = startupClass,
                outcome = Cycle3PreconditionOutcome.PROCEED_SCOPED_RECOVERY,
                reason = "Qualified Cycle 3 partial-delivery recovery ($startupClass)",
                validCycle3Receipt = validCycle3Receipt,
                targetDeliveredCount = targetDeliveryRecords.size,
                targetWitnessCount = targetWitnessRecords.size,
                targetQueueCount = targetQueueItems.size,
                targetCeTakeoverCount = targetCeTakeoverRecords.size,
                targetCeAlarmIds = targetCeAlarms.map { it.id }.toSet(),
                unrelatedCeAlarmIds = unrelatedCeIds
            )
        }

        internal fun executeCycle3PartialDeliveryRecovery(
            port: Cycle3PartialDeliveryPort
        ): Cycle3RecoveryOutcome {
            val initialSnapshot = port.readSnapshot()
            val classification = classifyCycle3StartupState(initialSnapshot)
            if (classification.outcome == Cycle3PreconditionOutcome.BLOCKED) {
                throw IllegalStateException(
                    "BLOCKED_CYCLE3_RECOVERY (${classification.startupClass}): ${classification.reason}"
                )
            }
            if (classification.outcome == Cycle3PreconditionOutcome.READBACK_ONLY_CLEAN) {
                return Cycle3RecoveryOutcome(
                    classification = classification,
                    mutated = false,
                    executionLog = listOf("READBACK_ONLY:${classification.startupClass}"),
                    cycle3ReceiptPreserved = classification.validCycle3Receipt != null,
                    finalReceiptCount = initialSnapshot.allRoom38Receipts.size,
                    otherSessionPisPreservedCount = initialSnapshot.otherSessionPiCount
                )
            }

            val grant = initialSnapshot.grant
                ?: throw IllegalStateException("BLOCKED_CYCLE3_RECOVERY: Missing grant for active recovery")
            val log = mutableListOf<String>()

            // Stage A: Target-scoped OS / PendingIntent cancel (never touches other-session PIs)
            val cancelledPis = port.cancelTargetOsAndPendingIntents(initialSnapshot, grant.allowedOccurrences)
            log.add("STAGE_A_OS_PI_CANCEL:${cancelledPis.joinToString(",")}")

            // Stage B: Retire DE DeliveryLedger + FiredWitness + Queue BEFORE retiring DurableOwner
            val retiredLedger = port.retireDeDeliveryLedgerTargets()
            val retiredWitness = port.retireDeWitnessLedgerTargets()
            val removedQueue = port.removeDeQueueTargets()
            log.add("STAGE_B_DE_RETIRE:ledger=$retiredLedger,witness=$retiredWitness,queue=$removedQueue")

            // Mandatory ordering invariant: DeliveryLedger target count MUST be 0 BEFORE DurableOwner CAS -> IDLE
            val remainingTargetLedgerBeforeOwner = port.readDeliveryLedgerTargetCountLocked()
            check(remainingTargetLedgerBeforeOwner == 0) {
                "BLOCKED_CYCLE3_OWNER_ORDER: DeliveryLedger still holds $remainingTargetLedgerBeforeOwner target record(s) before Owner CAS"
            }

            // Stage C: DurableOwner CAS V2_ACTIVE -> IDLE
            val ownerOutcome = port.retireDurableOwnerV2ActiveToIdle()
            log.add("STAGE_C_OWNER_CAS:$ownerOutcome")

            // Stage D: RegistrationMarker CAS activeIdentity -> null
            val markerOutcome = port.retireRegistrationMarkerTarget()
            log.add("STAGE_D_MARKER_CAS:$markerOutcome")

            // Stage E: Revoke D4 Grant (d4-sess-9faaff00)
            check(port.revokeCycle3Grant()) {
                "BLOCKED_CYCLE3_RECOVERY: Failed to revoke Cycle 3 Grant"
            }
            log.add("STAGE_E_GRANT_REVOKED")

            // Stage F: Release target CE takeover slots & delete target CE alarms with Room 38 TOCTOU check
            val releasedCeTakeover = port.releaseTargetCeTakeoverRecords()
            val deletedCeAlarms = port.deleteTargetCeAlarmsWithRoom38Toctou(
                expectedCycle1 = expectedCycle1Room38Receipt(),
                expectedCycle2 = expectedCycle2Room38Receipt(),
                expectedValidCycle3 = classification.validCycle3Receipt
            )
            log.add("STAGE_F_CE_CLEANUP:ceTakeover=$releasedCeTakeover,ceAlarms=$deletedCeAlarms")

            // Stage G: Notification 2004/6503/1011 & Skip PI A2-ordered cleanup (gated on remaining CE alarms)
            val midSnapshot = port.readSnapshot()
            val remainingAllCeIds = midSnapshot.ceAlarms.map { it.id }
            val remainingEnabledCeIds = midSnapshot.ceAlarms.filter { it.isEnabled }.map { it.id }
            val notifDecision = port.cleanupNotificationsWithA2Ordering(
                remainingAllCeIds = remainingAllCeIds,
                remainingEnabledCeIds = remainingEnabledCeIds,
                targetIds = CYCLE3_TARGET_IDS,
                deV1AlarmId = midSnapshot.deV1Snapshot?.alarmId
            )
            log.add("STAGE_G_NOTIFS:clear2004=${notifDecision.allowClearNotif2004AndMainPi0},clear6503=${notifDecision.allowClearNotif6503AndHealthPi1}")

            // Stage H & I: Post-recovery readback & Room 38 preservation verification
            val finalSnapshot = port.readSnapshot()
            check(isExpectedCycle1And2Room38Intact(finalSnapshot.allRoom38Receipts)) {
                "BLOCKED_CYCLE3_POST_CHECK: Cycle 1 or Cycle 2 Room 38 receipt altered after recovery"
            }
            val c3Preserved = if (classification.validCycle3Receipt != null) {
                check(finalSnapshot.allRoom38Receipts.contains(classification.validCycle3Receipt)) {
                    "BLOCKED_CYCLE3_POST_CHECK: Valid Cycle 3 Room 38 receipt was deleted or altered"
                }
                true
            } else {
                false
            }
            val finalQueueTargets = (finalSnapshot.queueState as? QueueStorageState.ValidWithItems)?.items
                ?.count { it.alarmId in CYCLE3_TARGET_IDS || it.instanceToken.startsWith("d4-v2-token-") } ?: 0
            val finalLedgerTargets = (finalSnapshot.deliveryLedgerState as? LedgerStorageState.ValidWithRecords)?.records
                ?.count { it.alarmId in CYCLE3_TARGET_IDS || it.instanceToken.startsWith("d4-v2-token-") } ?: 0
            val finalWitnessTargets = (finalSnapshot.witnessLedgerState as? WitnessLedgerState.ValidWithRecords)?.records
                ?.count { it.alarmId in CYCLE3_TARGET_IDS || it.instanceToken.startsWith("d4-v2-token-") } ?: 0
            val finalCeTakeoverTargets = (finalSnapshot.ceTakeoverState as? CeTakeoverStorageState.ValidWithRecords)?.records
                ?.count { it.alarmId in CYCLE3_TARGET_IDS || it.instanceToken.startsWith("d4-v2-token-") } ?: 0
            val finalOwner = (finalSnapshot.durableOwnerResult as? OwnerReadResult.Success)?.owner
            val finalMarker = (finalSnapshot.markerResult as? MarkerReadResult.Success)?.marker
            check(
                finalQueueTargets == 0 &&
                    finalLedgerTargets == 0 &&
                    finalWitnessTargets == 0 &&
                    finalCeTakeoverTargets == 0 &&
                    finalSnapshot.ceAlarms.none { it.id in CYCLE3_TARGET_IDS } &&
                    finalOwner?.state == OwnerState.IDLE &&
                    finalMarker?.mainState == RegistrationMainState.IDLE &&
                    finalMarker.activeIdentity == null &&
                    finalSnapshot.grant?.revoked == true &&
                    finalSnapshot.targetV2ShowIntentIds.isEmpty() &&
                    finalSnapshot.targetV2NormalPiIds.isEmpty() &&
                    finalSnapshot.targetOtherPiIds.isEmpty() &&
                    finalSnapshot.otherSessionPiCount == initialSnapshot.otherSessionPiCount
            ) {
                "BLOCKED_CYCLE3_POST_CHECK: Residual Cycle 3 state after recovery (q=$finalQueueTargets, l=$finalLedgerTargets, w=$finalWitnessTargets, ceT=$finalCeTakeoverTargets, ce=${finalSnapshot.ceAlarms.map { it.id }}, owner=${finalOwner?.state}, marker=${finalMarker?.activeIdentity?.alarmId}, revoked=${finalSnapshot.grant?.revoked})"
            }

            return Cycle3RecoveryOutcome(
                classification = classification,
                mutated = true,
                executionLog = log,
                cycle3ReceiptPreserved = c3Preserved,
                finalReceiptCount = finalSnapshot.allRoom38Receipts.size,
                otherSessionPisPreservedCount = finalSnapshot.otherSessionPiCount
            )
        }

        internal data class WorkDbInspectionResult(
            val databasesDbExists: Boolean,
            val databasesWalOrShmExists: Boolean,
            val noBackupDbExists: Boolean,
            val noBackupWalOrShmExists: Boolean,
            val presentFiles: List<String>,
            val inspectionErrors: List<String>
        ) {
            val isIndeterminate: Boolean
                get() = inspectionErrors.isNotEmpty()

            val isPresentOrIndeterminate: Boolean
                get() = presentFiles.isNotEmpty() || isIndeterminate

            val isConfirmedAbsent: Boolean
                get() = presentFiles.isEmpty() && inspectionErrors.isEmpty()
        }

        internal fun inspectWorkManagerDb(context: Context): WorkDbInspectionResult {
            val workDbName = "androidx.work.workdb"
            val companionSuffixes = listOf("", "-wal", "-shm", "-journal")
            val presentFiles = mutableListOf<String>()
            val inspectionErrors = mutableListOf<String>()

            fun inspectLocation(label: String, dirProvider: () -> File?): Pair<Boolean, Boolean> {
                val dir = try {
                    dirProvider()
                } catch (t: Throwable) {
                    inspectionErrors.add("$label dir lookup failed: ${t.javaClass.simpleName}: ${t.message}")
                    return false to false
                }
                if (dir == null) {
                    inspectionErrors.add("$label dir returned null")
                    return false to false
                }

                val dirExists = try {
                    dir.exists()
                } catch (t: Throwable) {
                    inspectionErrors.add("$label dir.exists() failed: ${t.javaClass.simpleName}: ${t.message}")
                    return false to false
                }

                if (!dirExists) {
                    val parent = dir.parentFile
                    if (parent != null) {
                        val parentUnreadable = try {
                            parent.exists() && (!parent.canRead() || !parent.canExecute())
                        } catch (t: Throwable) {
                            inspectionErrors.add(
                                "$label parent readability check failed: ${t.javaClass.simpleName}: ${t.message}"
                            )
                            return false to false
                        }
                        if (parentUnreadable) {
                            inspectionErrors.add(
                                "$label parent directory is not readable/executable: ${parent.absolutePath}"
                            )
                            return false to false
                        }
                    }
                    return false to false
                }

                val dirValid = try {
                    dir.isDirectory && dir.canRead() && dir.listFiles() != null
                } catch (t: Throwable) {
                    inspectionErrors.add("$label dir readability failed: ${t.javaClass.simpleName}: ${t.message}")
                    return false to false
                }
                if (!dirValid) {
                    inspectionErrors.add("$label path is not a readable directory: ${dir.absolutePath}")
                    return false to false
                }

                var mainDbFound = false
                var walOrShmFound = false
                for (suffix in companionSuffixes) {
                    val candidate = File(dir, "$workDbName$suffix")
                    val exists = try {
                        candidate.exists()
                    } catch (t: Throwable) {
                        inspectionErrors.add(
                            "$label candidate ${candidate.name} exists() failed: ${t.javaClass.simpleName}: ${t.message}"
                        )
                        false
                    }
                    if (exists) {
                        presentFiles.add(candidate.absolutePath)
                        if (suffix.isEmpty()) {
                            mainDbFound = true
                        } else {
                            walOrShmFound = true
                        }
                    }
                }
                return mainDbFound to walOrShmFound
            }

            val (dbMain, dbWalShm) = inspectLocation("databases") {
                context.getDatabasePath(workDbName)?.parentFile
            }
            val (nbMain, nbWalShm) = inspectLocation("no_backup") {
                context.noBackupFilesDir
            }

            return WorkDbInspectionResult(
                databasesDbExists = dbMain,
                databasesWalOrShmExists = dbWalShm,
                noBackupDbExists = nbMain,
                noBackupWalOrShmExists = nbWalShm,
                presentFiles = presentFiles.toList(),
                inspectionErrors = inspectionErrors.toList()
            )
        }

        internal fun verifyStage0aWorkManagerIsolationOrThrow(
            context: Context,
            failurePrefix: String = "BLOCKED_CYCLE3_RECOVERY_IN_FLIGHT",
            unexpectedViolationProvider: () -> String? = { StartupIsolationGate.peekUnexpectedWorkerViolation() },
            workManagerInitializedProvider: () -> Boolean = { WorkManager.isInitialized() },
            workDbInspector: (Context) -> WorkDbInspectionResult = { inspectWorkManagerDb(it) },
            pendingJobsProvider: (Context) -> List<Int> = { ctx ->
                val scheduler = ctx.getSystemService(JobScheduler::class.java)
                    ?: error("JobScheduler system service unavailable")
                scheduler.allPendingJobs.map { it.id }
            }
        ): WorkDbInspectionResult {
            val violation = try {
                unexpectedViolationProvider()
            } catch (t: Throwable) {
                throw IllegalStateException(
                    "$failurePrefix: Failed to inspect StartupIsolationGate violation: ${t.javaClass.simpleName}: ${t.message}",
                    t
                )
            }
            check(violation == null) {
                "$failurePrefix: Unexpected WorkManager worker invoked during startup isolation: $violation"
            }

            val wmInitialized = try {
                workManagerInitializedProvider()
            } catch (t: Throwable) {
                throw IllegalStateException(
                    "$failurePrefix: Failed to inspect WorkManager.isInitialized(): ${t.javaClass.simpleName}: ${t.message}",
                    t
                )
            }
            check(!wmInitialized) {
                "$failurePrefix: WorkManager initialized during startup isolation"
            }

            val workDb = workDbInspector(context)
            check(!workDb.isIndeterminate) {
                "$failurePrefix: Unable to inspect WorkManager DB paths (fail-closed): ${workDb.inspectionErrors}"
            }
            check(workDb.isConfirmedAbsent) {
                "$failurePrefix: WorkManager DB artifacts present during startup isolation: ${workDb.presentFiles}"
            }

            val pendingJobIds = try {
                pendingJobsProvider(context)
            } catch (t: Throwable) {
                throw IllegalStateException(
                    "$failurePrefix: Failed to inspect JobScheduler pending jobs (fail-closed): ${t.javaClass.simpleName}: ${t.message}",
                    t
                )
            }
            check(pendingJobIds.isEmpty()) {
                "$failurePrefix: Unexpected JobScheduler pending jobs during startup isolation: $pendingJobIds"
            }

            return workDb
        }

        internal fun createCycle3FixtureAlarm(
            id: Long,
            hour: Int,
            minute: Int,
            label: String,
            nextTriggerTime: Long,
            generation: Int = 1,
            revision: Int = 1,
            isEnabled: Boolean = true,
            isQuick: Boolean = false
        ): Alarm {
            return Alarm(
                id = id,
                hour = hour,
                minute = minute,
                label = label,
                isEnabled = isEnabled,
                nextTriggerTime = nextTriggerTime,
                kind = if (isQuick) Alarm.KIND_QUICK else Alarm.KIND_NORMAL,
                scheduleKind = Alarm.SCHEDULE_KIND_ONE_TIME,
                generation = generation,
                revision = revision
            )
        }
    }
}
