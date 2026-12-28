package com.sysadmindoc.alarmclock.domain

import android.app.Application
import android.content.Context
import android.os.UserManager
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import com.sysadmindoc.alarmclock.data.local.entity.AlarmEvent
import com.sysadmindoc.alarmclock.data.local.entity.AlarmIncidentEvent
import com.sysadmindoc.alarmclock.data.local.entity.DurableOperationIntent
import com.sysadmindoc.alarmclock.data.local.entity.ScheduleException
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.data.preferences.AppSettings
import com.sysadmindoc.alarmclock.domain.AlarmScheduler.ConfirmAlarmResult
import com.sysadmindoc.alarmclock.worker.FireWatchdogWorker
import java.time.Instant
import java.time.ZoneId
import java.util.TimeZone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager

/** ACX Phase 4 P6-E: taking alarms without a ledger row into the ledger, only as the user saw them. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class P6eConfirmationTest {
    private lateinit var context: Context
    private lateinit var rig: P6eRig
    private val zone = TimeZone.getDefault()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        shadowOf(context.getSystemService(UserManager::class.java)).setUserUnlocked(true)
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        rig = P6eRig(context)
    }

    @After
    fun tearDown() {
        rig.db.close()
        TimeZone.setDefault(zone)
    }

    private fun shown(id: Long): AlarmReview = rig.report().reviews.single { it.alarm.id == id }

    private fun confirm(review: AlarmReview): ConfirmAlarmResult = runBlocking {
        rig.scheduler.confirmExistingAlarm(review.alarm, review.exceptions, review.restoreEpoch)
    }

    private fun assertNothingChanged(id: Long, before: Alarm, reservations: Map<Long, List<Long>>) {
        assertNull("No row may be left behind", rig.row(id))
        assertEquals(before, rig.alarm(id))
        assertEquals("The existing reservation stays", reservations, rig.os())
    }

    private fun assertInOrder(id: Long) {
        val alarm = rig.alarm(id)
        val row = rig.row(id)!!
        assertEquals("SETTLED", row.reconcileState)
        assertEquals("SET", row.desiredOperation)
        assertEquals(alarm.nextTriggerTime, row.desiredTriggerMillis)
        assertEquals(9L, row.restoreEpoch)
        assertEquals(listOf(alarm.nextTriggerTime), rig.os()[id])
        assertTrue(rig.report().reviews.none { it.alarm.id == id })
    }

    @Test
    fun confirmedAlarm_keepsItsIdentity_andThenRunsOnTheOwnerRoute() {
        val id = rig.createBeforeLedger()
        val before = rig.alarm(id)
        assertEquals(AlarmReviewNeed.CONFIRM, shown(id).need)
        assertNull("Reading must not write", rig.row(id))

        assertEquals(ConfirmAlarmResult.CONFIRMED, confirm(shown(id)))
        assertEquals("Id, generation, definition and next time stay", before, rig.alarm(id))
        assertInOrder(id)
        assertTrue("Every alarm is checked", rig.report().cutoverReady)
        assertFalse("That never opens the route by itself", ProductionSchedulingRouteAuthority().isOwnerRouteActive())

        rig.ownerActive = true
        rig.loseOsReservations()
        rig.boot()
        assertInOrder(id)
        assertEquals(before, rig.alarm(id))
    }

    @Test
    fun withoutConfirmation_theOwnerNeverTakesTheAlarm() {
        val id = rig.createBeforeLedger()
        rig.ownerActive = true
        rig.boot()
        rig.health()
        assertNull(rig.row(id))
        assertEquals(AlarmReviewNeed.CONFIRM, shown(id).need)
    }

    @Test
    fun confirmationDuringAPause_settlesAsNotPlanned_andTheAlarmReturnsAfterIt() {
        val paused = rig.createBeforeLedger()
        rig.settings = AppSettings(pauseUntilMillis = System.currentTimeMillis() + 90_000_000L)
        runBlocking { rig.scheduler.rescheduleAllInBatches(forceRecalculate = true) }
        assertEquals(0L, rig.alarm(paused).nextTriggerTime)
        assertEquals(ConfirmAlarmResult.CONFIRMED, confirm(shown(paused)))
        assertEquals("CANCEL", rig.row(paused)!!.desiredOperation)
        assertEquals("SETTLED", rig.row(paused)!!.reconcileState)
        assertNull(rig.os()[paused])

        rig.settings = AppSettings()
        runBlocking { rig.scheduler.rescheduleAllInBatches() }
        assertInOrder(paused)
    }

    @Test
    fun exceptionsStay() {
        val id = rig.createBeforeLedger()
        val alarm = rig.alarm(id)
        val skipped = alarm.nextTriggerTime
        runBlocking {
            rig.db.scheduleExceptionDao().insert(
                ScheduleException(alarmId = id, baseTriggerTime = skipped, exceptionType = ScheduleException.TYPE_SKIP, generation = alarm.generation)
            )
            rig.scheduler.schedule(alarm)
        }
        assertTrue(rig.alarm(id).nextTriggerTime > skipped)
        val review = shown(id)
        assertEquals(1, review.exceptions.size)
        assertEquals(ConfirmAlarmResult.CONFIRMED, confirm(review))
        assertInOrder(id)
        assertEquals(review.exceptions, runBlocking { rig.db.scheduleExceptionDao().getAll() })
    }

    // Counterexamples 5, 6, 7 and a changed exception: whatever changed after it was shown is not confirmed.
    @Test
    fun anythingThatChangedAfterItWasShown_isNotConfirmed() {
        val changes = listOf<Pair<String, (Long) -> Unit>>(
            "edited" to { id -> runBlocking { rig.repository.update(rig.definition(hours = 9).copy(id = id)) } },
            "volume only" to { id -> runBlocking { rig.db.alarmDao().update(rig.alarm(id).copy(volume = 10)) } },
            "label only" to { id -> runBlocking { rig.db.alarmDao().update(rig.alarm(id).copy(label = "other")) } },
            "rang meanwhile" to { id -> runBlocking { rig.db.alarmDao().update(rig.alarm(id).copy(nextTriggerTime = rig.alarm(id).nextTriggerTime + 86_400_000L)) } },
            "switched off" to { id -> runBlocking { rig.db.alarmDao().update(rig.alarm(id).copy(isEnabled = false)) } },
            "skipped" to { id ->
                runBlocking {
                    rig.db.scheduleExceptionDao().insert(
                        ScheduleException(alarmId = id, baseTriggerTime = 5L, exceptionType = ScheduleException.TYPE_SKIP, generation = 1)
                    )
                }
            },
            "deleted" to { id -> runBlocking { rig.db.alarmDao().getById(id)?.let { rig.db.alarmDao().delete(it) } } },
            "restored" to { _ ->
                rig.db.openHelper.writableDatabase.execSQL("UPDATE schedule_authority_meta SET restoreEpoch = restoreEpoch + 1")
            }
        )
        for ((what, change) in changes) {
            val id = rig.createBeforeLedger()
            val review = shown(id)
            change(id)
            assertEquals(what, ConfirmAlarmResult.CHANGED, confirm(review))
            assertNull(what, rig.row(id))
        }
    }

    // Counterexample 9 and the other states in which nothing may be registered.
    @Test
    fun activeSnoozeOrUnfinishedOperation_blocksWithoutTouchingTheReservation() {
        val id = rig.createBeforeLedger()
        val before = rig.alarm(id)
        val reservations = rig.os()
        val review = shown(id)

        for (state in listOf("FIRING", "SNOOZED")) {
            rig.settings = AppSettings(activeAlarmId = id, activeAlarmState = state, activeAlarmScheduledAt = before.nextTriggerTime - 1)
            assertEquals(AlarmReviewNeed.WAIT, shown(id).need)
            assertEquals(ConfirmAlarmResult.BUSY, confirm(review))
            assertNothingChanged(id, before, reservations)
        }
        rig.settings = AppSettings()

        runBlocking {
            rig.db.durableOperationIntentDao().insertRawIntent(
                DurableOperationIntent(
                    operationToken = "op", alarmId = id, operationEpoch = 1L, incarnationId = "f", operationKind = "CANCEL",
                    expectedOwnerToken = "gen:1", expectedScheduleRevision = 1L, expectedRestoreEpoch = 9L,
                    phase = DurableOperationIntent.PHASE_PENDING, intentRevision = 1L, originalFireId = "f", originalScheduledAt = 1L
                )
            )
        }
        assertEquals(AlarmReviewNeed.WAIT, shown(id).need)
        assertEquals(ConfirmAlarmResult.BUSY, confirm(review))
        assertNothingChanged(id, before, reservations)
    }

    @Test
    fun smartTiming_mustBeClearedFirst() {
        val id = rig.createBeforeLedger(rig.definition().copy(smartAlarmEnabled = true))
        val before = rig.alarm(id)
        val review = shown(id)
        assertEquals(AlarmReviewNeed.EDIT, review.need)
        assertEquals(ConfirmAlarmResult.NEEDS_EDIT, confirm(review))
        assertNothingChanged(id, before, rig.os())

        runBlocking {
            rig.repository.update(before.copy(smartAlarmEnabled = false))
            rig.scheduler.schedule(rig.alarm(id))
        }
        assertEquals(ConfirmAlarmResult.CONFIRMED, confirm(shown(id)))
        assertInOrder(id)
    }

    @Test
    fun missingPermission_isReported_andRetryFinishes() {
        val id = rig.createBeforeLedger()
        val review = shown(id)
        val before = rig.alarm(id)
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        assertEquals(ConfirmAlarmResult.PERMISSION_MISSING, confirm(review))
        assertNull(rig.row(id))
        assertEquals(before, rig.alarm(id))
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        assertEquals(ConfirmAlarmResult.CONFIRMED, confirm(shown(id)))
        assertInOrder(id)
    }

    /** The process ended after the row was written and before AlarmManager was asked. */
    @Test
    fun interruptedConfirmation_isFinishedByRetryOrByTheNextHealthRun() {
        for (finish in listOf<(Long) -> Unit>(
            { id -> assertEquals(ConfirmAlarmResult.CONFIRMED, runBlocking { rig.scheduler.retryPendingRegistration(id) }) },
            { _ -> rig.health() },
            { _ -> rig.boot() }
        )) {
            val id = rig.createBeforeLedger()
            val review = shown(id)
            runBlocking { rig.repository.admitConfirmedAlarm(review.alarm, review.exceptions, review.restoreEpoch) }
            val token = rig.row(id)!!.instanceToken
            assertEquals("Not done yet", AlarmReviewNeed.RETRY, shown(id).need)
            finish(id)
            assertEquals("The same row is finished", token, rig.row(id)!!.instanceToken)
            assertInOrder(id)
        }
    }

    // Counterexample 8.
    @Test
    fun simultaneousConfirmations_leaveOneRowAndOneReservation() {
        val id = rig.createBeforeLedger()
        val review = shown(id)
        val results = runBlocking {
            List(6) { async(Dispatchers.Default) { rig.scheduler.confirmExistingAlarm(review.alarm, review.exceptions, review.restoreEpoch) } }.awaitAll()
        }
        assertEquals(List(6) { ConfirmAlarmResult.CONFIRMED }, results)
        assertInOrder(id)
        assertEquals(1, runBlocking { rig.db.scheduleAuthorityDao().getAllAuthorities() }.count { it.alarmId == id })
    }

    // Counterexample 4: the id was used before; the row of the new alarm is its own.
    @Test
    fun aRowOfAnotherAlarmWithTheSameId_isNeverSettledOrReplaced() {
        val id = rig.createBeforeLedger()
        val review = shown(id)
        runBlocking { rig.repository.admitConfirmedAlarm(review.alarm, review.exceptions, review.restoreEpoch) }
        val other = rig.row(id)!!.copy(instanceToken = "auth_${id}_gen_1_00000000-0000-0000-0000-000000000000")
        val pending = rig.row(id)!!
        val dao = rig.db.scheduleAuthorityDao()
        suspend fun settle(token: String, epoch: Long, revision: Long, definition: Long, at: Long?) =
            dao.settleAcceptedLegacyOperation(id, token, epoch, revision, definition, if (at == null) "CANCEL" else "SET", at)
        val at = rig.alarm(id).nextTriggerTime
        runBlocking {
            assertEquals("other token", 0, settle(other.instanceToken, 9L, pending.scheduleRevision, pending.definitionRevision, at))
            assertEquals("other epoch", 0, settle(pending.instanceToken, 8L, pending.scheduleRevision, pending.definitionRevision, at))
            assertEquals("later revision", 0, settle(pending.instanceToken, 9L, pending.scheduleRevision + 1, pending.definitionRevision, at))
            assertEquals("other definition", 0, settle(pending.instanceToken, 9L, pending.scheduleRevision, 1L, at))
            assertEquals("not the alarm's time", 0, settle(pending.instanceToken, 9L, pending.scheduleRevision, pending.definitionRevision, at + 1))
            assertEquals("cancelled while planned", 0, settle(pending.instanceToken, 9L, pending.scheduleRevision, pending.definitionRevision, null))
            assertEquals(pending, rig.row(id))
            assertEquals(1, settle(pending.instanceToken, 9L, pending.scheduleRevision, pending.definitionRevision, at))
        }
    }

    // Counterexamples 1 and 2: work of the time before the confirmation.
    @Test
    fun watchdogFromBeforeTheConfirmation_worksOnLegacy_andIsRefusedByTheOwner() {
        val id = rig.createBeforeLedger()
        val rungAt = rig.alarm(id).nextTriggerTime
        assertEquals(ConfirmAlarmResult.CONFIRMED, confirm(shown(id)))
        val row = rig.row(id)
        val reservations = rig.os()
        val input = arrayOf<Pair<String, Any?>>(
            FireWatchdogWorker.KEY_ALARM_ID to id, FireWatchdogWorker.KEY_SCHEDULED_AT to rungAt,
            FireWatchdogWorker.KEY_EXPECTED_GENERATION to 1
        )
        rig.watchdog(*input)
        assertEquals(row, rig.row(id))
        assertEquals("Early legacy work changes nothing", reservations, rig.os())

        rig.ownerActive = true
        rig.boot()
        val ownerRow = rig.row(id)
        val ownerReservations = rig.os()
        while (shadowOf(context as Application).nextStartedService != null) Unit
        rig.watchdog(*input)
        assertEquals(ownerRow, rig.row(id))
        assertEquals(ownerReservations, rig.os())
        assertNull("Old work may not start the alarm", shadowOf(context as Application).nextStartedService)
    }

    // Counterexample 3: a cancellation that was decided before the confirmation arrives after it.
    @Test
    fun cancellationFromBeforeTheConfirmation_cannotRemoveTheNewReservation() {
        val id = rig.createBeforeLedger()
        assertEquals(ConfirmAlarmResult.CONFIRMED, confirm(shown(id)))
        rig.ownerActive = true
        rig.boot()
        val before = rig.os()
        val result = runBlocking { rig.owner.executeOperation(id, "CANCEL", null, "cancel-from-before", expectedRevision = null) }
        assertTrue("$result", result is OwnerResult.Superseded)
        assertEquals(before, rig.os())
        assertInOrder(id)
    }

    // Counterexample 10.
    @Test
    fun afterTheConfirmation_goingWest_neitherRepeatsNorLosesAnOccurrence() {
        val id = rig.createBeforeLedger()
        val rung = rig.alarm(id).nextTriggerTime - 86_400_000L
        runBlocking {
            rig.db.alarmDao().update(rig.alarm(id).copy(createdAt = 1_000L))
            rig.db.alarmEventDao().insert(
                AlarmEvent(alarmId = id, scheduledTime = rung, firedAt = rung, actionAt = rung + 1, action = AlarmEvent.ACTION_DISMISSED)
            )
        }
        assertEquals(ConfirmAlarmResult.CONFIRMED, confirm(shown(id)))
        val here = ZoneId.systemDefault()
        val rungDate = Instant.ofEpochMilli(rung).atZone(here).toLocalDate()
        for (owner in listOf(false, true)) {
            rig.ownerActive = owner
            TimeZone.setDefault(TimeZone.getTimeZone("Pacific/Honolulu"))
            rig.boot(android.content.Intent.ACTION_TIMEZONE_CHANGED, force = true)
            val next = Instant.ofEpochMilli(rig.alarm(id).nextTriggerTime).atZone(ZoneId.systemDefault())
            assertTrue("$next must be after $rungDate", next.toLocalDate() > rungDate)
            assertEquals(rig.alarm(id).time, next.toLocalTime())
            assertInOrder(id)
            TimeZone.setDefault(TimeZone.getTimeZone(here))
            rig.boot(android.content.Intent.ACTION_TIMEZONE_CHANGED, force = true)
            assertInOrder(id)
        }
    }

    @Test
    fun restoredPendingRow_isSettledOnTheOwnerRouteToo_andAnOldEpochIsNot() {
        val ids = runBlocking { rig.repository.restoreAlarmsTransaction(listOf(rig.definition(6, id = 51L)), isReplace = true) }
        val id = ids.single()
        assertEquals(AlarmReviewNeed.RETRY, shown(id).need)
        rig.ownerActive = true
        rig.boot()
        assertEquals("SETTLED", rig.row(id)!!.reconcileState)

        rig.ownerActive = false
        val settled = rig.row(id)!!
        runBlocking {
            rig.db.scheduleAuthorityDao().insertAuthority(settled.copy(reconcileState = "RECONCILING", restoreEpoch = settled.restoreEpoch - 1))
            rig.scheduler.schedule(rig.alarm(id))
        }
        assertEquals("A row of an earlier restore stays pending", "RECONCILING", rig.row(id)!!.reconcileState)
        assertEquals(AlarmReviewNeed.RECREATE, shown(id).need)
    }

    // E5-A
    @Test
    fun fireOfTheLeftZone_isReplacedOnlyWhenALaterReservationExists() {
        for (owner in listOf(false, true)) {
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Tokyo"))
            rig.ownerActive = false
            val fresh = P6eRig(context)
            rig.db.close()
            rig = fresh
            // Rings in Tokyo just now; in Honolulu the same wall time is still ahead.
            val at = java.time.ZonedDateTime.now().withSecond(0).withNano(0)
            val id = rig.create(rig.definition(hours = 0).copy(hour = at.hour, minute = at.minute, nextTriggerTime = 0L))
            val stale = at.toInstant().toEpochMilli()
            runBlocking { rig.db.alarmDao().update(rig.alarm(id).copy(nextTriggerTime = stale)) }
            rig.ownerActive = owner
            fun replaced() = runBlocking { rig.scheduler.replaceFireOfLeftZone(rig.alarm(id), stale) }

            assertFalse("Without a zone change it is the real time", replaced())
            TimeZone.setDefault(TimeZone.getTimeZone("Pacific/Honolulu"))
            assertFalse("A snooze is not a schedule time", runBlocking { rig.scheduler.replaceFireOfLeftZone(rig.alarm(id), stale + 60_000L) })

            // The receiver has already noted the delivery when the service asks.
            runBlocking {
                rig.incidents.record(
                    alarmId = id, fireId = "f", scheduledAt = stale, type = AlarmIncidentEvent.TYPE_NOTIFICATION, reasonCode = "ALARM_NOTIFICATION_POSTED",
                    status = AlarmIncidentEvent.STATUS_SUCCEEDED, source = "test"
                )
            }
            rig.settings = AppSettings(activeAlarmId = id, activeAlarmState = "FIRING", activeAlarmScheduledAt = stale)
            assertTrue("owner=$owner", replaced())
            val next = Instant.ofEpochMilli(rig.alarm(id).nextTriggerTime).atZone(ZoneId.systemDefault())
            assertTrue(next.toInstant().toEpochMilli() > System.currentTimeMillis())
            assertEquals(rig.alarm(id).time, next.toLocalTime())
            // The recovery work of the same change must keep today's occurrence, although the old time was delivered.
            rig.boot(android.content.Intent.ACTION_TIMEZONE_CHANGED, force = true)
            assertEquals(next.toInstant().toEpochMilli(), rig.alarm(id).nextTriggerTime)
            assertEquals(listOf(rig.alarm(id).nextTriggerTime), rig.os()[id])
        }
    }

    @Test
    fun fireOfTheLeftZone_ringsWhenNothingReplacesIt() {
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Tokyo"))
        rig.db.close()
        rig = P6eRig(context)
        val at = java.time.ZonedDateTime.now().withSecond(0).withNano(0)
        val stale = at.toInstant().toEpochMilli()
        val id = rig.create(rig.definition(hours = 0).copy(hour = at.hour, minute = at.minute, nextTriggerTime = 0L))
        runBlocking { rig.db.alarmDao().update(rig.alarm(id).copy(nextTriggerTime = stale)) }
        TimeZone.setDefault(TimeZone.getTimeZone("Pacific/Honolulu"))
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        assertFalse("Without permission nothing would ring later", runBlocking { rig.scheduler.replaceFireOfLeftZone(rig.alarm(id), stale) })
        ShadowAlarmManager.setCanScheduleExactAlarms(true)

        runBlocking { rig.db.alarmDao().update(rig.alarm(id).copy(nextTriggerTime = stale, timezonePolicy = Alarm.TIMEZONE_POLICY_FIXED, fixedTimezoneId = "Asia/Tokyo")) }
        assertFalse("A fixed zone does not move", runBlocking { rig.scheduler.replaceFireOfLeftZone(rig.alarm(id), stale) })
        assertNotEquals(0L, stale)
    }

    // E5-D: a full day of difference between two zones.
    @Test
    fun exceptionsKeepTheirLocalDateAcrossAFullDay() {
        for (owner in listOf(false, true)) {
            TimeZone.setDefault(TimeZone.getTimeZone("Pacific/Pago_Pago"))
            rig.db.close()
            rig = P6eRig(context, ownerActive = false)
            val id = rig.create(rig.definition(hours = 50))
            val first = rig.alarm(id).nextTriggerTime
            runBlocking {
                rig.db.scheduleExceptionDao().insert(
                    ScheduleException(alarmId = id, baseTriggerTime = first, exceptionType = ScheduleException.TYPE_SKIP, generation = rig.alarm(id).generation)
                )
                rig.scheduler.schedule(rig.alarm(id))
            }
            rig.ownerActive = owner
            val skippedDate = Instant.ofEpochMilli(first).atZone(ZoneId.systemDefault()).toLocalDate()
            for (name in listOf("Pacific/Apia", "Pacific/Kiritimati", "Pacific/Pago_Pago")) {
                TimeZone.setDefault(TimeZone.getTimeZone(name))
                rig.boot(android.content.Intent.ACTION_TIMEZONE_CHANGED, force = true)
                val exception = runBlocking { rig.db.scheduleExceptionDao().getAll() }.single()
                assertEquals(name, skippedDate, Instant.ofEpochMilli(exception.baseTriggerTime).atZone(ZoneId.systemDefault()).toLocalDate())
                assertNotEquals(name, skippedDate, Instant.ofEpochMilli(rig.alarm(id).nextTriggerTime).atZone(ZoneId.systemDefault()).toLocalDate())
                assertEquals(name, listOf(rig.alarm(id).nextTriggerTime), rig.os()[id])
            }
        }
    }
}
