package com.sysadmindoc.alarmclock.domain

import android.app.Application
import android.content.Context
import android.os.UserManager
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** ACX Phase 4 P6-E: ordinary use on the Legacy route must leave a ledger that the readiness check accepts. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class P6eLedgerDefectsTest {
    private lateinit var rig: P6eRig

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.getSystemService(UserManager::class.java)).setUserUnlocked(true)
        org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(true)
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        rig = P6eRig(context)
    }

    @After
    fun tearDown() = rig.db.close()

    private fun assertReady(what: String, vararg ids: Long) {
        val report = rig.report()
        for (id in ids) {
            assertEquals("$what: ${rig.row(id)} ${report.blockerReasons}", AlarmCohortClassification.OWNER_READY, report.classifications[id])
            assertEquals("$what: ledger target", rig.alarm(id).nextTriggerTime, rig.row(id)!!.desiredTriggerMillis)
            assertEquals("$what: one OS reservation", listOf(rig.alarm(id).nextTriggerTime), rig.os()[id])
        }
        assertEquals("$what: nothing else is open", emptyList<String>(), report.blockerReasons)
    }

    @Test
    fun newAlarm_isReady() = assertReady("new", rig.create())

    @Test
    fun editedAlarm_isReady() {
        val id = rig.create()
        val edited = rig.definition(hours = 7).copy(id = id, nextTriggerTime = 0L)
        runBlocking {
            rig.repository.update(edited)
            rig.scheduler.schedule(rig.alarm(id))
        }
        assertReady("edited", id)
    }

    @Test
    fun switchedOffAndOn_isReady() {
        val id = rig.create()
        val next = rig.alarm(id).nextTriggerTime
        runBlocking {
            rig.scheduler.cancelSuspending(id)
            rig.repository.setEnabled(id, false, 0L)
            rig.repository.setEnabled(id, true, next)
            rig.scheduler.schedule(rig.alarm(id))
        }
        assertReady("toggled", id)
    }

    @Test
    fun restoredAlarms_areReady() {
        val kept = rig.create()
        val added = runBlocking { rig.repository.restoreAlarmsTransaction(listOf(rig.definition(6), rig.definition(8)), isReplace = false) }
        runBlocking { rig.scheduler.rescheduleAllInBatches() }
        assertReady("append", kept, *added.toLongArray())
        val replaced = runBlocking { rig.repository.restoreAlarmsTransaction(listOf(rig.definition(9, id = 41L)), isReplace = true) }
        runBlocking { rig.scheduler.rescheduleAllInBatches() }
        assertReady("replace", *replaced.toLongArray())
    }

    @Test
    fun rowLeftPendingByAnEarlierBuild_isSettledByTheNextHealthRun() {
        val id = rig.create()
        runBlocking {
            val row = rig.row(id)!!
            rig.db.scheduleAuthorityDao().insertAuthority(row.copy(reconcileState = "RECONCILING", scheduleRevision = row.scheduleRevision + 1))
        }
        rig.health()
        assertReady("health", id)
    }

    /** Databases created before PR #58 have the ledger tables but no epoch row; saving an alarm failed on them. */
    @Test
    fun databaseFromBeforeTheLedger_getsItsFirstEpoch_butALostOneIsNotInvented() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "p6e-open.db"
        fun open() = androidx.room.Room.databaseBuilder(context, com.sysadmindoc.alarmclock.data.local.AlarmDatabase::class.java, name)
            .addCallback(com.sysadmindoc.alarmclock.data.local.AlarmDatabase.DATABASE_CALLBACK).allowMainThreadQueries().build()
        fun dropEpochAndReopen() = open().run {
            openHelper.writableDatabase.execSQL("DELETE FROM schedule_authority_meta")
            close()
            open()
        }
        context.deleteDatabase(name)
        try {
            val db = dropEpochAndReopen()
            val epoch = runBlocking { db.scheduleAuthorityDao().getMetaById(1)?.restoreEpoch }
            org.junit.Assert.assertTrue("epoch=$epoch", (epoch ?: 0L) > 0L)
            val repository = com.sysadmindoc.alarmclock.data.repository.AlarmRepository(db, db.alarmDao(), db.alarmGroupDao())
            val id = runBlocking { repository.save(rig.definition()) }
            assertEquals(epoch, runBlocking { repository.getAuthorityByAlarmId(id) }!!.restoreEpoch)
            db.close()
            open().run {
                assertEquals("Stays the same", epoch, runBlocking { scheduleAuthorityDao().getMetaById(1) }!!.restoreEpoch)
                close()
            }
            dropEpochAndReopen().run {
                assertEquals("Rows of a lost epoch prove nothing", null, runBlocking { scheduleAuthorityDao().getMetaById(1) })
                close()
            }
        } finally {
            context.deleteDatabase(name)
        }
    }
}
