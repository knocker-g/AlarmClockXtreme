package com.sysadmindoc.alarmclock.domain

import android.content.Context
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.sysadmindoc.alarmclock.AlarmClockApp
import com.sysadmindoc.alarmclock.data.local.entity.AlarmSessionEntity
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.data.model.AlarmOccurrenceId
import com.sysadmindoc.alarmclock.di.CanonicalSessionEntryPoint
import com.sysadmindoc.alarmclock.domain.session.CanonicalBridgeResolution
import com.sysadmindoc.alarmclock.domain.session.resolveCanonicalBridge
import com.sysadmindoc.alarmclock.service.AlarmFireDismissContract
import com.sysadmindoc.alarmclock.service.AlarmService
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CanonicalRuntimeCompositionDeviceTest {

    private fun getCanonicalEntryPoint(context: Context): CanonicalSessionEntryPoint {
        return EntryPointAccessors.fromApplication(
            context.applicationContext,
            CanonicalSessionEntryPoint::class.java
        )
    }

    private fun getAppEntryPoint(context: Context): AlarmClockApp.AppEntryPoint {
        return EntryPointAccessors.fromApplication(
            context.applicationContext,
            AlarmClockApp.AppEntryPoint::class.java
        )
    }

    @Test
    fun testFullNormalLifecycle_Start_Snooze_NaturalOSRefire_Stop() {
        runBlocking {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val canonicalEntryPoint = getCanonicalEntryPoint(context)
            val appEntryPoint = getAppEntryPoint(context)

            val repo = appEntryPoint.alarmRepository()
            val sessionDao = appEntryPoint.alarmDatabase().alarmSessionDao()
            val eventDao = appEntryPoint.alarmDatabase().alarmEventDao()

            // FIX 1: Use canonicalEntryPoint.alarmSessionRepository() natively without manual instantiation
            val sessionRepo = canonicalEntryPoint.alarmSessionRepository()

            // STEP A: Dynamic Reusable Test Alarm ID from Instrumentation arguments (default 9922L)
            val args = androidx.test.platform.app.InstrumentationRegistry.getArguments()
            val argId = args.getString("acxTestAlarmId")?.toLongOrNull()
            val testAlarmId = argId ?: 9922L

            // STEP B: Actual Capability Oracle
            val alarmManager = context.getSystemService(android.app.AlarmManager::class.java)
            val exactAlarmCapability = if (android.os.Build.VERSION.SDK_INT >= 31) {
                alarmManager?.canScheduleExactAlarms() == true
            } else true
            println("ACX_S0_DIAG: ACTUAL_EXACT_ALARM_CAPABILITY=$exactAlarmCapability")
            assertTrue("Exact alarm capability MUST be available on test environment", exactAlarmCapability)

            // =========================================================================
            // EXISTING ALARM PROTECTION (Check BEFORE Modifications, FAIL on existing)
            // =========================================================================
            val existing = repo.getById(testAlarmId)
            if (existing != null) {
                throw AssertionError("Pre-existing alarm $testAlarmId found in repository! Tests MUST NOT overwrite or modify existing non-test alarms.")
            }

            var ownedAlarmId: Long? = null
            var ownedSessionId: String? = null
            val traceLogs = mutableListOf<String>()

            try {
                // =========================================================================
                // INJECTED BRIDGE AUTHORITY VERIFICATION
                // =========================================================================
                val bridgeAuthority = canonicalEntryPoint.sessionRuntimeBridgeAuthority()
                assertTrue("Injected SessionRuntimeBridgeAuthority MUST be active in isolated candidate APK", bridgeAuthority.isBridgeActive())

                val activeResolution = resolveCanonicalBridge(context)
                assertTrue("Standard resolveCanonicalBridge(context) MUST resolve to Active in isolated candidate APK", activeResolution is CanonicalBridgeResolution.Active)

                val activeBridge = (activeResolution as CanonicalBridgeResolution.Active).bridge
                assertTrue("Injected bridge.isBridgeActive() MUST be true", activeBridge.isBridgeActive())
                val routeAuthority = ProductionSchedulingRouteAuthority()
                assertFalse("Scheduling Route MUST remain LEGACY_ONLY", routeAuthority.isOwnerRouteActive())

                traceLogs.add("Actual DI Authority Verified: SessionRuntimeBridgeAuthority = Active, resolveCanonicalBridge(context) = Active, Route = LEGACY_ONLY")

                // Pre-admission check
                val preAdmissionSessions = sessionRepo.getActiveSessions().filter { it.alarmId == testAlarmId }
                assertTrue("Pre-admission active session count MUST be 0 for test alarm $testAlarmId", preAdmissionSessions.isEmpty())

                // Save owned test alarm
                val now = System.currentTimeMillis()
                val testAlarm = Alarm(
                    id = testAlarmId,
                    hour = 8,
                    minute = 0,
                    label = "Packet S0 Final Correction A3 Test Alarm",
                    isEnabled = true
                )
                repo.save(testAlarm)
                ownedAlarmId = testAlarmId

                val fireId = "fire_s0_a3_${testAlarmId}_$now"
                val expectedOccurrenceKey = AlarmOccurrenceId.fromAlarm(testAlarm, now).key

                // =========================================================================
                // STAGE A: REAL SERVICE ADMISSION (START -> STRICTLY FIRING)
                // =========================================================================
                ContextCompat.startForegroundService(
                    context,
                    AlarmFireDismissContract.startServiceIntent(context, testAlarmId, now, fireId)
                )

                val admissionDeadlineElapsed = SystemClock.elapsedRealtime() + 10_000L
                var createdSession: AlarmSessionEntity? = null
                while (SystemClock.elapsedRealtime() < admissionDeadlineElapsed) {
                    val activeSessions = sessionRepo.getActiveSessions()
                    createdSession = activeSessions.firstOrNull { it.alarmId == testAlarmId }
                    if (createdSession != null) break
                    delay(200L)
                }

                assertNotNull("Real AlarmSessionEntity MUST be created in Room after AlarmService start", createdSession)
                val session = createdSession!!
                ownedSessionId = session.sessionId

                assertTrue("sessionId MUST start with session_", session.sessionId.startsWith("session_"))
                assertTrue("admissionKey MUST start with admission_", session.admissionKey.startsWith("admission_"))
                assertEquals("sessionVersion MUST be 1L on admission", 1L, session.sessionVersion)
                assertEquals("sessionState MUST be strictly FIRING on admission", "FIRING", session.sessionState)
                assertEquals("occurrenceKey MUST match expected occurrence", expectedOccurrenceKey, session.occurrenceKey)
                assertEquals("alarmId MUST match test alarm", testAlarmId, session.alarmId)

                traceLogs.add("Stage A (SERVICE ADMISSION) Verified: Room session created (id=$ownedSessionId, state=${session.sessionState}, version=${session.sessionVersion})")

                // =========================================================================
                // STAGE B: REAL SERVICE SNOOZE & OS REGISTRATION (SNOOZE -> STRICTLY SNOOZED)
                // =========================================================================
                context.startService(
                    AlarmFireDismissContract.snoozeServiceIntent(
                        context = context,
                        alarmId = testAlarmId,
                        scheduledAt = now,
                        fireId = fireId,
                        customMinutes = 1
                    )
                )

                val snoozeDeadlineElapsed = SystemClock.elapsedRealtime() + 10_000L
                var snoozedSession: AlarmSessionEntity? = null
                while (SystemClock.elapsedRealtime() < snoozeDeadlineElapsed) {
                    val s = sessionRepo.getSessionById(session.sessionId)
                    if (s != null && s.sessionState == "SNOOZED") {
                        snoozedSession = s
                        break
                    }
                    delay(200L)
                }

                assertNotNull("Session MUST transition strictly to SNOOZED in Room after Service Snooze intent", snoozedSession)
                assertEquals("sessionState MUST be strictly SNOOZED", "SNOOZED", snoozedSession!!.sessionState)
                assertTrue("sessionVersion MUST increment on Snooze", snoozedSession!!.sessionVersion > session.sessionVersion)
                assertTrue("refireEpochMs MUST be in future", snoozedSession!!.refireEpochMs > now)

                traceLogs.add("Stage B (SERVICE SNOOZE) Verified: Session transitioned strictly to SNOOZED (id=$ownedSessionId, version=${snoozedSession!!.sessionVersion}, refireEpochMs=${snoozedSession!!.refireEpochMs})")

                // Checkpoint for emulator dumpsys alarm observation
                println("CHECKPOINT_OS_DUMP_TRIGGER: SNOOZED active in OS AlarmManager for session $ownedSessionId at refireEpochMs=${snoozedSession!!.refireEpochMs}")

                // =========================================================================
                // FIX 5: NATURAL OS REFIRE & EARLY REFIRE ASSERTION
                // =========================================================================
                val refireDeadlineElapsed = SystemClock.elapsedRealtime() + 90_000L
                var refiredSession: AlarmSessionEntity? = null
                val snoozedVersion = snoozedSession!!.sessionVersion
                val targetRefireEpoch = snoozedSession!!.refireEpochMs

                while (SystemClock.elapsedRealtime() < refireDeadlineElapsed) {
                    val currentWall = System.currentTimeMillis()
                    val s = sessionRepo.getSessionById(session.sessionId)
                    if (s != null && s.sessionState == "FIRING" && s.sessionVersion > snoozedVersion) {
                        if (currentWall < targetRefireEpoch) {
                            throw AssertionError("EARLY_REFIRE_DETECTED: Session refired at wall clock $currentWall before target snooze refire epoch $targetRefireEpoch!")
                        }
                        refiredSession = s
                        break
                    }
                    delay(500L)
                }

                assertNotNull("Natural OS Refire MUST be delivered before deadline", refiredSession)
                assertEquals("Refired session ID MUST match original session ID", session.sessionId, refiredSession!!.sessionId)
                assertEquals("Refired sessionState MUST be strictly FIRING", "FIRING", refiredSession!!.sessionState)
                assertTrue("Refired sessionVersion MUST be strictly greater than snoozed version", refiredSession!!.sessionVersion > snoozedVersion)

                traceLogs.add("Stage C (NATURAL OS REFIRE) Verified: Session refired strictly to FIRING via OS delivery (id=$ownedSessionId, version=${refiredSession!!.sessionVersion}, state=${refiredSession!!.sessionState})")

                // =========================================================================
                // STEP D: CURRENT OPERATIONAL IDENTITY & FORMAL TERMINATION (STOP -> COMPLETED)
                // =========================================================================
                val actionReadyDeadline =
                    SystemClock.elapsedRealtime() + 10_000L

                val expectedSession = checkNotNull(refiredSession)

                var currentDismissIntent: android.content.Intent? = null

                while (SystemClock.elapsedRealtime() < actionReadyDeadline) {
                    val envelopeBefore =
                        AlarmService.activeCanonicalEnvelope.value

                    val snapshotBefore =
                        AlarmService.activeAlarm.get()

                    val snapshotAfter =
                        AlarmService.activeAlarm.get()

                    val envelopeAfter =
                        AlarmService.activeCanonicalEnvelope.value

                    if (
                        snapshotBefore != null &&
                        envelopeBefore != null &&
                        snapshotBefore == snapshotAfter &&
                        envelopeBefore == envelopeAfter &&
                        snapshotBefore.alarmId == testAlarmId &&
                        snapshotBefore.state == "FIRING" &&
                        snapshotBefore.scheduledAt > 0L &&
                        snapshotBefore.fireId.isNotBlank() &&
                        envelopeBefore.sessionId == expectedSession.sessionId &&
                        envelopeBefore.sessionVersion == expectedSession.sessionVersion &&
                        envelopeBefore.generation == expectedSession.generation &&
                        envelopeBefore.revision == expectedSession.revision &&
                        envelopeBefore.occurrenceKey == expectedSession.occurrenceKey &&
                        envelopeBefore.hasOperationalLease
                    ) {
                        currentDismissIntent =
                            AlarmFireDismissContract.dismissServiceIntent(
                                context = context,
                                alarmId = snapshotBefore.alarmId,
                                scheduledAt = snapshotBefore.scheduledAt,
                                fireId = snapshotBefore.fireId,
                                firedAt = snapshotBefore.firedAt,
                                canonicalEnvelope = envelopeBefore
                            )

                        println(
                            "ACX_S0_DIAG: CURRENT_ACTION_IDENTITY" +
                                " alarmId=${snapshotBefore.alarmId}" +
                                " scheduledAt=${snapshotBefore.scheduledAt}" +
                                " fireId=${snapshotBefore.fireId}" +
                                " sessionId=${envelopeBefore.sessionId}" +
                                " version=${envelopeBefore.sessionVersion}"
                        )

                        break
                    }

                    delay(100L)
                }

                assertNotNull(
                    "Current published operational identity MUST become ready",
                    currentDismissIntent
                )

                context.startService(checkNotNull(currentDismissIntent))

                val stopDeadlineElapsed = SystemClock.elapsedRealtime() + 15_000L
                var terminalSession: AlarmSessionEntity? = null
                while (SystemClock.elapsedRealtime() < stopDeadlineElapsed) {
                    val s = sessionRepo.getSessionById(session.sessionId)
                    if (s != null && s.sessionState == "COMPLETED") {
                        terminalSession = s
                        break
                    }
                    delay(200L)
                }

                assertNotNull("Formal Dismiss MUST transition session state strictly to COMPLETED", terminalSession)
                assertEquals("sessionState MUST be strictly COMPLETED", "COMPLETED", terminalSession!!.sessionState)

                // C2: Terminal Reason Oracle
                val actualTerminalReason = terminalSession!!.terminalReason
                assertEquals("Formal Dismiss MUST complete with DISMISSED", "DISMISSED", actualTerminalReason)
                println("ACX_S0_DIAG: TERMINAL_REASON_READBACK=$actualTerminalReason")

                traceLogs.add("Stage D (MANDATORY COMPLETION) Verified: Session completed in Room DB (id=$ownedSessionId, state=COMPLETED, terminalReason=$actualTerminalReason)")

                // =========================================================================
                // FIX 2: OCCURRENCE UNIQUENESS ORACLE (READ-ONLY ROOM39 SQL QUERY)
                // =========================================================================
                val db = appEntryPoint.alarmDatabase().openHelper.readableDatabase
                val cursor = db.query(
                    "SELECT COUNT(*) FROM alarm_sessions WHERE occurrenceKey = ?",
                    arrayOf<Any>(expectedOccurrenceKey)
                )
                var occurrenceSessionCount = 0
                if (cursor.moveToFirst()) {
                    occurrenceSessionCount = cursor.getInt(0)
                }
                cursor.close()

                assertEquals("Occurrence $expectedOccurrenceKey MUST have exactly 1 session in Room39", 1, occurrenceSessionCount)
                traceLogs.add("Fix 2 Occurrence Oracle Verified: Exactly 1 session record in Room39 for occurrence $expectedOccurrenceKey")

                // =========================================================================
                // FIX 3: EXACT HISTORY ORACLE (USING BUILT-IN PRODUCTION AlarmEventDao)
                // =========================================================================
                val activeSessionsForAlarm = sessionRepo.getActiveSessionsForAlarm(testAlarmId)
                assertTrue("Active session count for completed alarm $testAlarmId MUST be 0", activeSessionsForAlarm.isEmpty())

                var dismissedHistoryCount = 0
                val historyDeadlineElapsed = SystemClock.elapsedRealtime() + 10_000L

                while (SystemClock.elapsedRealtime() < historyDeadlineElapsed) {
                    dismissedHistoryCount = eventDao.countDismissedByOccurrence(testAlarmId, refiredSession!!.canonicalBaseTriggerMs)
                    if (dismissedHistoryCount == 1) break
                    if (dismissedHistoryCount > 1) {
                        throw AssertionError("DUPLICATE_HISTORY_EVENT_DETECTED: Found $dismissedHistoryCount DISMISSED events for occurrence ${refiredSession!!.canonicalBaseTriggerMs}")
                    }
                    delay(200L)
                }

                assertEquals("Exactly 1 DISMISSED history event MUST be recorded for occurrence", 1, dismissedHistoryCount)
                traceLogs.add("Fix 3 History Oracle Verified: Exactly 1 DISMISSED history event in alarm_events for occurrence ${refiredSession!!.canonicalBaseTriggerMs}")

                val observedDismissedHistoryCount =
                    eventDao.countDismissedByOccurrence(
                        testAlarmId,
                        expectedSession.canonicalBaseTriggerMs
                    )

                assertEquals(
                    "Dismissed history readback MUST remain exactly one",
                    1,
                    observedDismissedHistoryCount
                )

                val unexpectedMissedHistoryCount =
                    eventDao.missedCountForAlarm(
                        testAlarmId,
                        0L
                    )

                assertEquals(
                    "Dismiss lifecycle MUST NOT produce MISSED history",
                    0,
                    unexpectedMissedHistoryCount
                )

                println(
                    "ACX_S0_DIAG: HISTORY_READBACK" +
                        " dismissed=$observedDismissedHistoryCount" +
                        " missed=$unexpectedMissedHistoryCount"
                )

                traceLogs.forEach { println(it) }

            } finally {
                // =========================================================================
                // CONDITIONAL CLEANUP (DELETE ALARM ONLY IF SESSION COMPLETED)
                // =========================================================================
                var cleanupFailures = 0
                val cleanupErrors = mutableListOf<String>()

                if (ownedSessionId != null && ownedAlarmId != null) {
                    val finalSessionState = sessionRepo.getSessionById(ownedSessionId!!)?.sessionState
                    if (finalSessionState == "COMPLETED") {
                        try {
                            repo.deleteById(ownedAlarmId!!)
                            assertNull(
                                "Owned test alarm MUST be absent after cleanup",
                                repo.getById(ownedAlarmId!!)
                            )
                            println("Cleanup Verified: Deleted alarm $ownedAlarmId after session COMPLETED")
                        } catch (e: Throwable) {
                            cleanupFailures++
                            cleanupErrors.add("Alarm deletion error for $ownedAlarmId: ${e.message}")
                        }
                    } else {
                        println("Data Preservation: Session $ownedSessionId state is ${finalSessionState ?: "NULL"}; Alarm $ownedAlarmId retained for failure analysis")
                    }
                }

                if (cleanupFailures > 0) {
                    throw IllegalStateException("CLEANUP_FAILURE_REPORTED: $cleanupFailures errors during cleanup: $cleanupErrors")
                }
            }
        }
    }
}
