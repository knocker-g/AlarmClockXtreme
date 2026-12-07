package com.sysadmindoc.alarmclock.domain

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.sysadmindoc.alarmclock.AlarmClockApp
import com.sysadmindoc.alarmclock.data.local.entity.AlarmIncidentEvent
import com.sysadmindoc.alarmclock.data.local.entity.AlarmSessionEntity
import com.sysadmindoc.alarmclock.data.local.entity.DurableOperationIntent
import com.sysadmindoc.alarmclock.data.local.entity.IssuedOccurrence
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.data.model.AlarmOccurrenceId
import com.sysadmindoc.alarmclock.data.preferences.isPaused
import com.sysadmindoc.alarmclock.di.CanonicalSessionEntryPoint
import com.sysadmindoc.alarmclock.domain.session.CanonicalBridgeResolution
import com.sysadmindoc.alarmclock.domain.session.LifoForegroundElectionResult
import com.sysadmindoc.alarmclock.domain.session.resolveCanonicalBridge
import com.sysadmindoc.alarmclock.receiver.AlarmReceiver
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
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters
import java.time.Instant
import java.time.ZonedDateTime

@RunWith(AndroidJUnit4::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class S1ANaturalSchedulingDeliveryDeviceTest {

    companion object {
        private const val TAG = "ACX_S1A"
        private const val ACTION_ALARM_FIRE = "com.sysadmindoc.alarmclock.ALARM_FIRE"
        private const val CHECKPOINT_SETTLE_MS = 1_500L
    }

    private fun emit(msg: String) {
        Log.i(TAG, msg)
        println("$TAG: $msg")
    }

    private suspend fun emitCheckpoint(name: String, details: String) {
        emit("CHECKPOINT:$name $details")
        delay(CHECKPOINT_SETTLE_MS)
    }

    private fun getCanonicalEntryPoint(context: Context): CanonicalSessionEntryPoint =
        EntryPointAccessors.fromApplication(
            context.applicationContext,
            CanonicalSessionEntryPoint::class.java
        )

    private fun getAppEntryPoint(context: Context): AlarmClockApp.AppEntryPoint =
        EntryPointAccessors.fromApplication(
            context.applicationContext,
            AlarmClockApp.AppEntryPoint::class.java
        )

    private fun lookupLegacyNormalPendingIntent(context: Context, alarmId: Long): PendingIntent? {
        val intent = Intent(context, AlarmReceiver::class.java).apply {
            action = ACTION_ALARM_FIRE
        }
        return PendingIntent.getBroadcast(
            context,
            alarmId.toInt(),
            intent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun nextSafeMinuteTarget(nowZdt: ZonedDateTime = ZonedDateTime.now()): ZonedDateTime {
        return (if (nowZdt.second >= 35) nowZdt.plusMinutes(2) else nowZdt.plusMinutes(1))
            .withSecond(0)
            .withNano(0)
    }

    private fun readBootCount(context: Context): Long {
        return try {
            Settings.Global.getLong(context.contentResolver, Settings.Global.BOOT_COUNT, 0L)
        } catch (_: Throwable) {
            0L
        }
    }

    @Test
    fun a_scenarioA_normalOneTime_naturalDelivery_dismiss_offRetained() {
        runBlocking {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val canonicalEntryPoint = getCanonicalEntryPoint(context)
            val appEntryPoint = getAppEntryPoint(context)

            val repo = appEntryPoint.alarmRepository()
            val scheduler = appEntryPoint.alarmScheduler()
            val calculator = appEntryPoint.nextAlarmCalculator()
            val db = appEntryPoint.alarmDatabase()
            val eventDao = db.alarmEventDao()
            val incidentDao = db.alarmIncidentEventDao()
            val issuedDao = db.issuedOccurrenceDao()
            val durableDao = db.durableOperationIntentDao()
            val prefs = appEntryPoint.preferencesManager()
            val sessionRepo = canonicalEntryPoint.alarmSessionRepository()

            val alarmManager = context.getSystemService(AlarmManager::class.java)
            val exactAlarmCapability = if (Build.VERSION.SDK_INT >= 31) {
                alarmManager?.canScheduleExactAlarms() == true
            } else true
            val settings = prefs.getCurrentSettings()
            emit("SCENARIO_A_ENV exactAlarm=$exactAlarmCapability showAlarmClockIcon=${settings.showAlarmClockIcon} isPaused=${settings.isPaused()}")
            assertTrue("Exact alarm capability MUST be available", exactAlarmCapability)
            assertFalse("App MUST NOT be globally paused", settings.isPaused())

            val bridgeAuthority = canonicalEntryPoint.sessionRuntimeBridgeAuthority()
            assertTrue("Bridge authority MUST be active", bridgeAuthority.isBridgeActive())
            val resolution = resolveCanonicalBridge(context)
            assertTrue("Bridge MUST resolve Active", resolution is CanonicalBridgeResolution.Active)
            val activeBridge = (resolution as CanonicalBridgeResolution.Active).bridge
            assertTrue("activeBridge.isBridgeActive() MUST be true", activeBridge.isBridgeActive())
            val routeAuthority = ProductionSchedulingRouteAuthority()
            assertFalse("Scheduling route MUST remain LEGACY_ONLY", routeAuthority.isOwnerRouteActive())
            emit("SCENARIO_A_AUTHORITY bridge=ON route=LEGACY_ONLY directBootV2=DEFAULT_DENY")

            var ownedAlarmId: Long? = null
            var ownedSessionId: String? = null

            try {
                val targetZdt = nextSafeMinuteTarget()
                val draftAlarm = Alarm(
                    id = 0L,
                    hour = targetZdt.hour,
                    minute = targetZdt.minute,
                    label = "S1A Scenario A Normal OneTime",
                    isEnabled = true,
                    repeatDays = emptySet(),
                    snoozeDurationMinutes = 1,
                    kind = Alarm.KIND_NORMAL
                )
                val newAlarmId = repo.save(draftAlarm)
                assertTrue("Inserted alarmId MUST be positive", newAlarmId > 0L)
                ownedAlarmId = newAlarmId

                val savedAlarm = repo.getById(newAlarmId)
                assertNotNull("Saved alarm MUST exist in Room", savedAlarm)
                val expectedTriggerMs = calculator.calculate(savedAlarm!!)
                val targetEpochMs = targetZdt.toInstant().toEpochMilli()
                assertEquals("Calculated trigger MUST match target minute", targetEpochMs, expectedTriggerMs)

                val scheduleOutcome = scheduler.schedule(savedAlarm)
                emit("SCENARIO_A_SCHEDULE outcome=$scheduleOutcome expectedTriggerMs=$expectedTriggerMs")
                assertTrue("Scheduler outcome MUST be Armed", scheduleOutcome is ScheduleOutcome.Armed)
                assertEquals("Armed trigger MUST match expectedTriggerMs", expectedTriggerMs, (scheduleOutcome as ScheduleOutcome.Armed).triggerTime)

                // A1: Definition enabled and scheduled
                val armedAlarm = repo.getById(newAlarmId)!!
                val armedAuthority = repo.getAuthorityByAlarmId(newAlarmId)
                assertTrue("A1: Alarm MUST be enabled", armedAlarm.isEnabled)
                assertEquals("A1: Alarm nextTriggerTime MUST equal expectedTriggerMs", expectedTriggerMs, armedAlarm.nextTriggerTime)
                assertFalse("A1: Alarm MUST NOT be recurring", armedAlarm.isRecurringSchedule)
                assertNotNull("A1: ScheduleAuthority MUST exist for new normal alarm", armedAuthority)
                emit("SCENARIO_A_A1 alarmId=$newAlarmId enabled=${armedAlarm.isEnabled} nextTrigger=${armedAlarm.nextTriggerTime} gen=${armedAlarm.generation} rev=${armedAlarm.revision} authLifecycle=${armedAuthority?.lifecycle} authOp=${armedAuthority?.desiredOperation}")

                // A2: Actual AlarmManager registration
                val legacyPi = lookupLegacyNormalPendingIntent(context, newAlarmId)
                assertNotNull("A2: Legacy V1 PendingIntent MUST exist in OS", legacyPi)
                val nextClock = alarmManager?.nextAlarmClock
                emit("SCENARIO_A_A2 legacyPiPresent=${legacyPi != null} nextAlarmClockTrigger=${nextClock?.triggerTime}")

                // A3: Issued occurrence and delivery identity
                val slot = issuedDao.getSlot(newAlarmId)
                val preIssued = issuedDao.getOccurrencesByAlarmAndScheduledAt(newAlarmId, expectedTriggerMs)
                val preDurable = durableDao.getIntentsByAlarmId(newAlarmId)
                val expectedFireId = AlarmIncidentEvent.fireIdFor(newAlarmId, expectedTriggerMs)
                val expectedOccurrenceKey = AlarmOccurrenceId.fromAlarm(armedAlarm, expectedTriggerMs).key
                emit("SCENARIO_A_A3 issueSlotToken=${slot?.currentIssueToken} issueSlotGenId=${slot?.generationId} preIssuedCount=${preIssued.size} preDurableCount=${preDurable.size} expectedFireId=$expectedFireId expectedOccurrenceKey=$expectedOccurrenceKey")
                assertNotNull("A3: IssueSlot MUST exist", slot)

                emitCheckpoint("CHECKPOINT_A_ARMED", "alarmId=$newAlarmId triggerMs=$expectedTriggerMs")

                // A4: Wait for genuine AlarmManager delivery (NO synthetic START intent)
                val deliveryWaitMs = ((expectedTriggerMs - System.currentTimeMillis()).coerceAtLeast(0L)) + 35_000L
                val deliveryDeadlineElapsed = SystemClock.elapsedRealtime() + deliveryWaitMs
                var createdSession: AlarmSessionEntity? = null
                var broadcastCount = 0
                while (SystemClock.elapsedRealtime() < deliveryDeadlineElapsed) {
                    broadcastCount = incidentDao.countByOccurrenceAndType(newAlarmId, expectedTriggerMs, AlarmIncidentEvent.TYPE_BROADCAST)
                    val active = sessionRepo.getActiveSessionsForAlarm(newAlarmId)
                    if (active.isNotEmpty() && broadcastCount > 0) {
                        createdSession = active.first()
                        break
                    }
                    delay(250L)
                }

                val deliveredWallMs = System.currentTimeMillis()
                assertTrue("A4: AlarmManager broadcast incident MUST be recorded", broadcastCount >= 1)
                assertNotNull("A4/A5: Canonical session MUST be admitted after natural delivery", createdSession)
                val session = createdSession!!
                ownedSessionId = session.sessionId
                emit("SCENARIO_A_A4 deliveredAt=$deliveredWallMs deltaMs=${deliveredWallMs - expectedTriggerMs} broadcastCount=$broadcastCount sessionId=${session.sessionId} version=${session.sessionVersion} state=${session.sessionState}")

                // A5: Exactly one canonical session admitted for occurrence
                val readableDb = db.openHelper.readableDatabase
                val occCursor = readableDb.query(
                    "SELECT COUNT(*) FROM alarm_sessions WHERE occurrenceKey = ?",
                    arrayOf<Any>(expectedOccurrenceKey)
                )
                val occSessionCount = if (occCursor.moveToFirst()) occCursor.getInt(0) else 0
                occCursor.close()
                val alarmCursor = readableDb.query(
                    "SELECT COUNT(*) FROM alarm_sessions WHERE alarmId = ?",
                    arrayOf<Any>(newAlarmId)
                )
                val alarmSessionCount = if (alarmCursor.moveToFirst()) alarmCursor.getInt(0) else 0
                alarmCursor.close()
                assertEquals("A5: Exactly 1 session for occurrenceKey", 1, occSessionCount)
                assertEquals("A5: Exactly 1 session for alarmId", 1, alarmSessionCount)

                // A6: Session FIRING with immutable occurrence identity
                assertEquals("A6: Session state MUST be FIRING", "FIRING", session.sessionState)
                assertEquals("A6: Session occurrenceKey MUST match", expectedOccurrenceKey, session.occurrenceKey)
                assertEquals("A6: Session canonicalBaseTriggerMs MUST match", expectedTriggerMs, session.canonicalBaseTriggerMs)
                assertEquals("A6: Session fireId MUST match", expectedFireId, session.fireId)
                assertTrue("A6: sessionId prefix", session.sessionId.startsWith("session_"))
                assertTrue("A6: admissionKey prefix", session.admissionKey.startsWith("admission_"))

                // A7: Normal One-time Definition remains enabled during active session
                val duringFiringAlarm = repo.getById(newAlarmId)!!
                assertTrue("A7: Normal One-time definition MUST remain enabled while FIRING", duringFiringAlarm.isEnabled)
                assertEquals("A7: Normal One-time nextTriggerTime MUST remain T1 while FIRING", expectedTriggerMs, duringFiringAlarm.nextTriggerTime)
                emit("SCENARIO_A_A7 duringFiringEnabled=${duringFiringAlarm.isEnabled} duringFiringNextTrigger=${duringFiringAlarm.nextTriggerTime}")

                // Wait for published operational action identity on AlarmService
                val actionReadyDeadline = SystemClock.elapsedRealtime() + 10_000L
                var dismissIntent: Intent? = null
                while (SystemClock.elapsedRealtime() < actionReadyDeadline) {
                    val envBefore = AlarmService.activeCanonicalEnvelope.value
                    val snapBefore = AlarmService.activeAlarm.get()
                    val snapAfter = AlarmService.activeAlarm.get()
                    val envAfter = AlarmService.activeCanonicalEnvelope.value
                    if (snapBefore != null &&
                        envBefore != null &&
                        snapBefore == snapAfter &&
                        envBefore == envAfter &&
                        snapBefore.alarmId == newAlarmId &&
                        snapBefore.state == "FIRING" &&
                        envBefore.sessionId == session.sessionId &&
                        envBefore.sessionVersion == session.sessionVersion &&
                        envBefore.occurrenceKey == expectedOccurrenceKey &&
                        envBefore.hasOperationalLease
                    ) {
                        dismissIntent = AlarmFireDismissContract.dismissServiceIntent(
                            context = context,
                            alarmId = snapBefore.alarmId,
                            scheduledAt = snapBefore.scheduledAt,
                            fireId = snapBefore.fireId,
                            firedAt = snapBefore.firedAt,
                            canonicalEnvelope = envBefore
                        )
                        break
                    }
                    delay(100L)
                }
                assertNotNull("A8: Operational action identity MUST publish while FIRING", dismissIntent)

                emitCheckpoint("CHECKPOINT_A_FIRING", "alarmId=$newAlarmId sessionId=${session.sessionId} version=${session.sessionVersion}")

                // A8: Dismiss through existing production action path
                context.startService(dismissIntent!!)

                // A9: Session COMPLETED / DISMISSED
                val stopDeadline = SystemClock.elapsedRealtime() + 15_000L
                var terminalSession: AlarmSessionEntity? = null
                while (SystemClock.elapsedRealtime() < stopDeadline) {
                    val s = sessionRepo.getSessionById(session.sessionId)
                    if (s != null && s.sessionState == "COMPLETED") {
                        terminalSession = s
                        break
                    }
                    delay(150L)
                }
                assertNotNull("A9: Session MUST transition to COMPLETED", terminalSession)
                assertEquals("A9: terminalReason MUST be DISMISSED", "DISMISSED", terminalSession!!.terminalReason)
                assertEquals("A9: occurrenceKey MUST remain immutable", expectedOccurrenceKey, terminalSession.occurrenceKey)
                assertEquals("A9: canonicalBaseTriggerMs MUST remain immutable", expectedTriggerMs, terminalSession.canonicalBaseTriggerMs)
                emit("SCENARIO_A_A9 sessionId=${terminalSession.sessionId} state=${terminalSession.sessionState} version=${terminalSession.sessionVersion} terminalReason=${terminalSession.terminalReason}")

                // A10: Exactly one correctly keyed terminal History event
                val historyDeadline = SystemClock.elapsedRealtime() + 10_000L
                var dismissedCount = 0
                while (SystemClock.elapsedRealtime() < historyDeadline) {
                    dismissedCount = eventDao.countDismissedByOccurrence(newAlarmId, expectedTriggerMs)
                    if (dismissedCount == 1) break
                    delay(150L)
                }
                val totalAlarmEvents = eventDao.countForAlarm(newAlarmId, 0L)
                val missedEvents = eventDao.missedCountForAlarm(newAlarmId, 0L)
                assertEquals("A10: Exactly 1 DISMISSED history event at expectedTriggerMs", 1, dismissedCount)
                assertEquals("A10: Total alarm_events for alarm MUST be 1", 1, totalAlarmEvents)
                assertEquals("A10: Missed alarm_events MUST be 0", 0, missedEvents)
                emit("SCENARIO_A_A10 dismissedCount=$dismissedCount totalAlarmEvents=$totalAlarmEvents missed=$missedEvents")

                // A11: Normal One-time Definition becomes OFF and remains present (BEFORE cleanup!)
                // A12: No residual OS reservation, session, owner or output
                val settleDeadline = SystemClock.elapsedRealtime() + 10_000L
                var postDismissAlarm: Alarm? = null
                var postDismissPi: PendingIntent? = null
                var postActiveSessions: List<AlarmSessionEntity> = emptyList()
                var postOwnerLease = activeBridge.currentOwnerLeaseOrNull()
                while (SystemClock.elapsedRealtime() < settleDeadline) {
                    postDismissAlarm = repo.getById(newAlarmId)
                    postDismissPi = lookupLegacyNormalPendingIntent(context, newAlarmId)
                    postActiveSessions = sessionRepo.getActiveSessionsForAlarm(newAlarmId)
                    postOwnerLease = activeBridge.currentOwnerLeaseOrNull()
                    if (postDismissAlarm != null &&
                        !postDismissAlarm.isEnabled &&
                        postDismissAlarm.nextTriggerTime == 0L &&
                        postDismissPi == null &&
                        postActiveSessions.isEmpty() &&
                        postOwnerLease == null &&
                        AlarmService.activeAlarm.get() == null &&
                        AlarmService.activeCanonicalEnvelope.value == null
                    ) {
                        break
                    }
                    delay(150L)
                }
                assertNotNull("A11: Normal One-time definition MUST remain present in Room after completion", postDismissAlarm)
                assertFalse("A11: Normal One-time definition MUST become isEnabled=false", postDismissAlarm!!.isEnabled)
                assertEquals("A11: Normal One-time nextTriggerTime MUST become 0", 0L, postDismissAlarm.nextTriggerTime)
                val postAuthority = repo.getAuthorityByAlarmId(newAlarmId)
                assertEquals("A11: ScheduleAuthority lifecycle MUST become DISABLED", "DISABLED", postAuthority?.lifecycle)
                assertEquals("A11: ScheduleAuthority desiredOperation MUST become CANCEL", "CANCEL", postAuthority?.desiredOperation)

                assertNull("A12: Residual Legacy V1 PendingIntent MUST be null", postDismissPi)
                assertTrue("A12: Active sessions for alarm MUST be empty", postActiveSessions.isEmpty())
                assertNull("A12: Owner lease MUST be cleared", postOwnerLease)
                assertNull("A12: AlarmService.activeAlarm MUST be null", AlarmService.activeAlarm.get())
                assertNull("A12: AlarmService.activeCanonicalEnvelope MUST be null", AlarmService.activeCanonicalEnvelope.value)

                emit("SCENARIO_A_A11_A12 present=true enabled=${postDismissAlarm.isEnabled} nextTrigger=${postDismissAlarm.nextTriggerTime} authLifecycle=${postAuthority?.lifecycle} piNull=${postDismissPi == null} activeSessions=${postActiveSessions.size} ownerLeaseNull=${postOwnerLease == null}")
                emitCheckpoint("CHECKPOINT_A_DISMISSED", "alarmId=$newAlarmId sessionId=${terminalSession.sessionId}")
            } finally {
                if (ownedAlarmId != null && ownedSessionId != null) {
                    val finalState = sessionRepo.getSessionById(ownedSessionId)?.sessionState
                    if (finalState == "COMPLETED") {
                        scheduler.cancelSuspending(ownedAlarmId)
                        repo.deleteById(ownedAlarmId)
                        assertNull("Cleanup: Scenario A alarm MUST be deleted", repo.getById(ownedAlarmId))
                        assertNull("Cleanup: Scenario A PI MUST be null", lookupLegacyNormalPendingIntent(context, ownedAlarmId))
                        emit("SCENARIO_A_CLEANUP_DONE deletedAlarmId=$ownedAlarmId")
                    } else {
                        emit("SCENARIO_A_CLEANUP_SKIPPED alarmId=$ownedAlarmId sessionState=$finalState")
                    }
                }
            }
        }
    }

    @Test
    fun b_scenarioB_normalRepeating_naturalDelivery_snooze_dismiss_nextPreserved() {
        runBlocking {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val canonicalEntryPoint = getCanonicalEntryPoint(context)
            val appEntryPoint = getAppEntryPoint(context)

            val repo = appEntryPoint.alarmRepository()
            val scheduler = appEntryPoint.alarmScheduler()
            val calculator = appEntryPoint.nextAlarmCalculator()
            val db = appEntryPoint.alarmDatabase()
            val eventDao = db.alarmEventDao()
            val incidentDao = db.alarmIncidentEventDao()
            val issuedDao = db.issuedOccurrenceDao()
            val durableDao = db.durableOperationIntentDao()
            val prefs = appEntryPoint.preferencesManager()
            val sessionRepo = canonicalEntryPoint.alarmSessionRepository()

            val activeResolution = resolveCanonicalBridge(context)
            assertTrue("Bridge MUST resolve Active", activeResolution is CanonicalBridgeResolution.Active)
            val activeBridge = (activeResolution as CanonicalBridgeResolution.Active).bridge
            assertFalse("App MUST NOT be paused", prefs.getCurrentSettings().isPaused())

            var ownedAlarmId: Long? = null
            var ownedSessionId: String? = null

            try {
                val targetZdt = nextSafeMinuteTarget()
                val repeatDays = setOf(targetZdt.dayOfWeek, targetZdt.plusDays(1).dayOfWeek)
                val draftAlarm = Alarm(
                    id = 0L,
                    hour = targetZdt.hour,
                    minute = targetZdt.minute,
                    label = "S1A Scenario B Normal Repeating",
                    isEnabled = true,
                    repeatDays = repeatDays,
                    snoozeDurationMinutes = 1,
                    kind = Alarm.KIND_NORMAL
                )
                val newAlarmId = repo.save(draftAlarm)
                assertTrue("Inserted repeating alarmId MUST be positive", newAlarmId > 0L)
                ownedAlarmId = newAlarmId

                val savedAlarm = repo.getById(newAlarmId)!!
                assertTrue("Alarm MUST be recurring schedule", savedAlarm.isRecurringSchedule)
                val t1ExpectedMs = calculator.calculate(savedAlarm)
                assertEquals("Initial repeating trigger T1 MUST match target minute", targetZdt.toInstant().toEpochMilli(), t1ExpectedMs)
                val t2ExpectedMs = calculator.calculate(
                    savedAlarm,
                    ZonedDateTime.ofInstant(Instant.ofEpochMilli(t1ExpectedMs + 60_000L), targetZdt.zone)
                )
                assertTrue("Next repeating trigger T2 MUST be > T1 + 60s", t2ExpectedMs > t1ExpectedMs + 60_000L)

                val scheduleOutcome = scheduler.schedule(savedAlarm)
                emit("SCENARIO_B_SCHEDULE outcome=$scheduleOutcome T1=$t1ExpectedMs expectedT2=$t2ExpectedMs")
                assertTrue("Repeating scheduler outcome MUST be Armed", scheduleOutcome is ScheduleOutcome.Armed)
                assertEquals("Armed trigger MUST equal T1", t1ExpectedMs, (scheduleOutcome as ScheduleOutcome.Armed).triggerTime)

                val initialPi = lookupLegacyNormalPendingIntent(context, newAlarmId)
                assertNotNull("B1: Legacy V1 Normal PendingIntent MUST be registered at T1", initialPi)
                emitCheckpoint("CHECKPOINT_B_ARMED", "alarmId=$newAlarmId T1=$t1ExpectedMs expectedT2=$t2ExpectedMs")

                // B1: Wait for natural AlarmManager delivery of T1
                val deliveryWaitMs = ((t1ExpectedMs - System.currentTimeMillis()).coerceAtLeast(0L)) + 35_000L
                val deliveryDeadlineElapsed = SystemClock.elapsedRealtime() + deliveryWaitMs
                var createdSession: AlarmSessionEntity? = null
                var broadcastCount = 0
                while (SystemClock.elapsedRealtime() < deliveryDeadlineElapsed) {
                    broadcastCount = incidentDao.countByOccurrenceAndType(newAlarmId, t1ExpectedMs, AlarmIncidentEvent.TYPE_BROADCAST)
                    val active = sessionRepo.getActiveSessionsForAlarm(newAlarmId)
                    if (active.isNotEmpty() && broadcastCount > 0) {
                        createdSession = active.first()
                        break
                    }
                    delay(250L)
                }

                assertTrue("B1: AlarmManager broadcast incident MUST be recorded", broadcastCount >= 1)
                assertNotNull("B2: Canonical session MUST be admitted on natural delivery", createdSession)
                val initialSession = createdSession!!
                ownedSessionId = initialSession.sessionId
                val expectedOccurrenceKey = AlarmOccurrenceId.fromAlarm(savedAlarm, t1ExpectedMs).key
                val expectedFireId = AlarmIncidentEvent.fireIdFor(newAlarmId, t1ExpectedMs)

                assertEquals("B2: Session state MUST be FIRING", "FIRING", initialSession.sessionState)
                assertEquals("B2: Occurrence key MUST match T1", expectedOccurrenceKey, initialSession.occurrenceKey)
                assertEquals("B2: canonicalBaseTriggerMs MUST match T1", t1ExpectedMs, initialSession.canonicalBaseTriggerMs)

                // Wait for active published envelope before invoking Snooze
                val actionReadyDeadline = SystemClock.elapsedRealtime() + 10_000L
                var snoozeIntent: Intent? = null
                while (SystemClock.elapsedRealtime() < actionReadyDeadline) {
                    val envBefore = AlarmService.activeCanonicalEnvelope.value
                    val snapBefore = AlarmService.activeAlarm.get()
                    val snapAfter = AlarmService.activeAlarm.get()
                    val envAfter = AlarmService.activeCanonicalEnvelope.value
                    if (snapBefore != null &&
                        envBefore != null &&
                        snapBefore == snapAfter &&
                        envBefore == envAfter &&
                        snapBefore.alarmId == newAlarmId &&
                        snapBefore.state == "FIRING" &&
                        envBefore.sessionId == initialSession.sessionId &&
                        envBefore.sessionVersion == initialSession.sessionVersion &&
                        envBefore.hasOperationalLease
                    ) {
                        snoozeIntent = AlarmFireDismissContract.snoozeServiceIntent(
                            context = context,
                            alarmId = snapBefore.alarmId,
                            scheduledAt = snapBefore.scheduledAt,
                            fireId = snapBefore.fireId,
                            firedAt = snapBefore.firedAt,
                            customMinutes = 1,
                            canonicalEnvelope = envBefore
                        )
                        break
                    }
                    delay(100L)
                }
                assertNotNull("Active FIRING operational envelope MUST be ready for Snooze", snoozeIntent)
                context.startService(snoozeIntent!!)

                // Wait for SNOOZED state in Room and verify B5/B6 schedule separation
                val snoozeDeadline = SystemClock.elapsedRealtime() + 15_000L
                var snoozedSession: AlarmSessionEntity? = null
                while (SystemClock.elapsedRealtime() < snoozeDeadline) {
                    val s = sessionRepo.getSessionById(initialSession.sessionId)
                    if (s != null && s.sessionState == "SNOOZED") {
                        snoozedSession = s
                        break
                    }
                    delay(150L)
                }
                assertNotNull("Session MUST transition to SNOOZED", snoozedSession)
                val snoozed = snoozedSession!!
                val snoozeRefireMs = snoozed.refireEpochMs
                assertTrue("Snooze refireEpochMs MUST be > T1", snoozeRefireMs > t1ExpectedMs)
                assertTrue("B4: Snooze deadline MUST be independent of next Normal T2", snoozeRefireMs < t2ExpectedMs)

                // B6: Existing current session identity remains unchanged
                assertEquals("B6: sessionId MUST remain unchanged across Snooze", initialSession.sessionId, snoozed.sessionId)
                assertEquals("B6: admissionKey MUST remain unchanged across Snooze", initialSession.admissionKey, snoozed.admissionKey)
                assertEquals("B6: occurrenceKey MUST remain unchanged across Snooze", expectedOccurrenceKey, snoozed.occurrenceKey)
                assertEquals("B6: canonicalBaseTriggerMs MUST remain T1", t1ExpectedMs, snoozed.canonicalBaseTriggerMs)
                assertTrue("Session version MUST increment on Snooze", snoozed.sessionVersion > initialSession.sessionVersion)

                // B5: Snooze reservation does NOT overwrite Normal schedule identity
                val snoozeToken = activeBridge.findActiveSnoozeTokenForSession(snoozed)
                assertNotNull("B5: Active tokenized snooze witness MUST exist for SNOOZED session", snoozeToken)
                val snoozeOcc = issuedDao.getOccurrence(snoozeToken!!)
                val snoozeDurable = durableDao.getIntentByToken(snoozeToken)
                val snoozePi = scheduler.lookupTokenizedPendingIntentForCancel(newAlarmId, snoozeToken)
                assertNotNull("B5: Snooze IssuedOccurrence MUST exist", snoozeOcc)
                assertEquals("B5: Snooze IssuedOccurrence MUST point to snoozeRefireMs", snoozeRefireMs, snoozeOcc!!.scheduledAt)
                assertEquals("B5: Snooze IssuedOccurrence baseTriggerTime MUST stay T1", t1ExpectedMs, snoozeOcc.baseTriggerTime)
                assertNotNull("B5: Snooze DurableOperationIntent MUST exist", snoozeDurable)
                assertEquals("B5: DurableOperationIntent kind MUST be SNOOZE", "SNOOZE", snoozeDurable!!.operationKind)
                assertNotNull("B5: Tokenized Snooze PendingIntent MUST exist in AlarmManager", snoozePi)

                val alarmWhileSnoozed = repo.getById(newAlarmId)!!
                assertTrue("B5: Repeating alarm definition MUST stay enabled while SNOOZED", alarmWhileSnoozed.isEnabled)
                assertEquals("B5: Snooze reservation MUST NOT overwrite Normal Alarm.nextTriggerTime", t1ExpectedMs, alarmWhileSnoozed.nextTriggerTime)
                val authWhileSnoozed = repo.getAuthorityByAlarmId(newAlarmId)
                emit("SCENARIO_B_PRE_DISMISS sessionId=${snoozed.sessionId} version=${snoozed.sessionVersion} snoozeRefireMs=$snoozeRefireMs snoozeToken=$snoozeToken alarmNextTrigger=${alarmWhileSnoozed.nextTriggerTime} authDesiredTrigger=${authWhileSnoozed?.desiredTriggerMillis}")

                emitCheckpoint("CHECKPOINT_B_SNOOZED", "alarmId=$newAlarmId sessionId=${snoozed.sessionId} snoozeRefireMs=$snoozeRefireMs")

                // B7: Terminate SNOOZED session via production DISMISS action
                val nowWall = System.currentTimeMillis()
                val elapsed = SystemClock.elapsedRealtime()
                val bootCount = readBootCount(context)
                assertTrue("Boot count MUST be positive", bootCount > 0L)
                val election = activeBridge.electForegroundOwner(
                    nowWallClockMs = nowWall,
                    elapsedRealtimeMs = elapsed,
                    bootCount = bootCount
                )
                assertTrue("B7: electForegroundOwner MUST return ForegroundOwner for SNOOZED session", election is LifoForegroundElectionResult.ForegroundOwner)
                val fgOwner = election as LifoForegroundElectionResult.ForegroundOwner
                assertEquals("B7: Elected owner MUST match snoozed sessionId", snoozed.sessionId, fgOwner.session.sessionId)
                assertEquals("B7: Elected owner state MUST be SNOOZED", "SNOOZED", fgOwner.session.sessionState)
                assertFalse("B7: SNOOZED owner isRingingEligible MUST be false", fgOwner.isRingingEligible)

                val snoozedEnvelope = AlarmFireDismissContract.CanonicalEnvelope.fromSession(fgOwner.session, fgOwner.ownerLease)
                assertTrue("B7: Snoozed envelope MUST carry valid operational lease", snoozedEnvelope.hasOperationalLease)

                val dismissSnoozedIntent = AlarmFireDismissContract.dismissServiceIntent(
                    context = context,
                    alarmId = newAlarmId,
                    scheduledAt = t1ExpectedMs,
                    fireId = expectedFireId,
                    firedAt = snoozed.createdAtEpochMs,
                    canonicalEnvelope = snoozedEnvelope
                )
                context.startService(dismissSnoozedIntent)

                // Wait for COMPLETED / DISMISSED and post-dismiss repeating rearm (T2)
                val completeDeadline = SystemClock.elapsedRealtime() + 15_000L
                var terminalSession: AlarmSessionEntity? = null
                var postDismissAlarm: Alarm? = null
                var postSnoozePi: PendingIntent? = snoozePi
                var postNormalPi: PendingIntent? = null
                while (SystemClock.elapsedRealtime() < completeDeadline) {
                    terminalSession = sessionRepo.getSessionById(initialSession.sessionId)
                    postDismissAlarm = repo.getById(newAlarmId)
                    postSnoozePi = scheduler.lookupTokenizedPendingIntentForCancel(newAlarmId, snoozeToken)
                    postNormalPi = lookupLegacyNormalPendingIntent(context, newAlarmId)
                    if (terminalSession?.sessionState == "COMPLETED" &&
                        postDismissAlarm != null &&
                        postDismissAlarm.nextTriggerTime == t2ExpectedMs &&
                        postSnoozePi == null &&
                        postNormalPi != null &&
                        sessionRepo.getActiveSessionsForAlarm(newAlarmId).isEmpty() &&
                        activeBridge.currentOwnerLeaseOrNull() == null
                    ) {
                        break
                    }
                    delay(150L)
                }

                // B6 / B7 assertions
                assertNotNull("B7: Terminal session MUST exist", terminalSession)
                assertEquals("B7: Session state MUST be COMPLETED", "COMPLETED", terminalSession!!.sessionState)
                assertEquals("B7: Terminal reason MUST be DISMISSED", "DISMISSED", terminalSession.terminalReason)
                assertEquals("B6: Terminal sessionId unchanged", initialSession.sessionId, terminalSession.sessionId)
                assertEquals("B6: Terminal occurrenceKey unchanged", expectedOccurrenceKey, terminalSession.occurrenceKey)
                assertEquals("B6: Terminal canonicalBaseTriggerMs unchanged", t1ExpectedMs, terminalSession.canonicalBaseTriggerMs)

                // B3 / B4 / B8 assertions
                assertNotNull("B3: Repeating alarm definition MUST remain present", postDismissAlarm)
                assertTrue("B3: Repeating alarm MUST remain enabled", postDismissAlarm!!.isEnabled)
                assertEquals("B3: Next repeating occurrence MUST advance to T2", t2ExpectedMs, postDismissAlarm.nextTriggerTime)
                assertTrue("B4: Next Normal T2 MUST be strictly after and distinct from snoozeRefireMs", t2ExpectedMs > snoozeRefireMs)
                assertNull("B7: Tokenized Snooze PendingIntent MUST be cancelled on dismiss", postSnoozePi)
                assertNotNull("B8: Next Normal Legacy V1 PendingIntent MUST remain valid after snooze cancellation", postNormalPi)

                val postSnoozeOcc = issuedDao.getOccurrence(snoozeToken)
                val postSnoozeDurable = durableDao.getIntentByToken(snoozeToken)
                assertEquals("B7: Snooze IssuedOccurrence MUST become REVOKED", IssuedOccurrence.STATUS_REVOKED, postSnoozeOcc?.status)
                assertEquals("B7: Snooze DurableOperationIntent MUST become COMPLETED", DurableOperationIntent.PHASE_COMPLETED, postSnoozeDurable?.phase)

                // B9 assertions: no duplicate admission, no MISSED history, single DISMISSED event at T1
                val readableDb = db.openHelper.readableDatabase
                val occCursor = readableDb.query(
                    "SELECT COUNT(*) FROM alarm_sessions WHERE occurrenceKey = ?",
                    arrayOf<Any>(expectedOccurrenceKey)
                )
                val occCount = if (occCursor.moveToFirst()) occCursor.getInt(0) else 0
                occCursor.close()
                val alarmCursor = readableDb.query(
                    "SELECT COUNT(*) FROM alarm_sessions WHERE alarmId = ?",
                    arrayOf<Any>(newAlarmId)
                )
                val alarmSessCount = if (alarmCursor.moveToFirst()) alarmCursor.getInt(0) else 0
                alarmCursor.close()
                assertEquals("B9: Exactly 1 session for occurrenceKey", 1, occCount)
                assertEquals("B9: Exactly 1 session for alarmId", 1, alarmSessCount)

                val historyDeadline = SystemClock.elapsedRealtime() + 10_000L
                var dismissedEvents = 0
                while (SystemClock.elapsedRealtime() < historyDeadline) {
                    dismissedEvents = eventDao.countDismissedByOccurrence(newAlarmId, t1ExpectedMs)
                    if (dismissedEvents == 1) break
                    delay(150L)
                }
                val totalEvents = eventDao.countForAlarm(newAlarmId, 0L)
                val missedEvents = eventDao.missedCountForAlarm(newAlarmId, 0L)
                val snoozeEvtCursor = readableDb.query(
                    "SELECT COUNT(*) FROM alarm_events WHERE alarmId = ? AND scheduledTime = ? AND action = 'SNOOZED'",
                    arrayOf<Any>(newAlarmId, t1ExpectedMs)
                )
                val snoozedEvents = if (snoozeEvtCursor.moveToFirst()) snoozeEvtCursor.getInt(0) else 0
                snoozeEvtCursor.close()
                assertEquals("B9: Exactly 1 DISMISSED history event at T1", 1, dismissedEvents)
                assertEquals("B9: Exactly 1 SNOOZED history event at T1", 1, snoozedEvents)
                assertEquals("B9: Total history events for alarm MUST be 2 (SNOOZED + DISMISSED)", 2, totalEvents)
                assertEquals("B9: Unexpected MISSED history MUST be 0", 0, missedEvents)

                emit("SCENARIO_B_POST_DISMISS sessionId=${terminalSession.sessionId} state=${terminalSession.sessionState} reason=${terminalSession.terminalReason} nextTriggerT2=${postDismissAlarm.nextTriggerTime} snoozeOccStatus=${postSnoozeOcc?.status} snoozeDurablePhase=${postSnoozeDurable?.phase} normalPiPresent=${postNormalPi != null} dismissedEvents=$dismissedEvents snoozedEvents=$snoozedEvents totalEvents=$totalEvents missed=$missedEvents")
                emitCheckpoint("CHECKPOINT_B_DISMISSED", "alarmId=$newAlarmId sessionId=${terminalSession.sessionId} nextTriggerT2=$t2ExpectedMs")
            } finally {
                if (ownedAlarmId != null && ownedSessionId != null) {
                    val finalState = sessionRepo.getSessionById(ownedSessionId)?.sessionState
                    if (finalState == "COMPLETED") {
                        scheduler.cancelSuspending(ownedAlarmId)
                        repo.deleteById(ownedAlarmId)
                        assertNull("Cleanup: Scenario B alarm MUST be deleted", repo.getById(ownedAlarmId))
                        assertNull("Cleanup: Scenario B Normal PI MUST be null", lookupLegacyNormalPendingIntent(context, ownedAlarmId))
                        emit("SCENARIO_B_CLEANUP_DONE deletedAlarmId=$ownedAlarmId")
                        emitCheckpoint("CHECKPOINT_CLEANUP_DONE", "alarmId=$ownedAlarmId")
                    } else {
                        emit("SCENARIO_B_CLEANUP_SKIPPED alarmId=$ownedAlarmId sessionState=$finalState")
                    }
                }
            }
        }
    }
}
