package com.sysadmindoc.alarmclock.domain

import android.app.Application
import android.content.Context
import android.os.UserManager
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager

/** The build permits the Owner route, the phone can only delay it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class OwnerRouteAdmissionTest {
    private lateinit var context: Context
    private lateinit var rig: P6eRig
    private val ownerBuild = ProductionSchedulingRouteAuthority(ProductionSchedulingRoute.OWNER_EXCLUSIVE)
    private val realFile = OwnerRouteAdmission.recordFile
    private val production = ProductionSchedulingRouteAuthority()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        shadowOf(context.getSystemService(UserManager::class.java)).setUserUnlocked(true)
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        ReservationAlerts.forgetProcessStateForTesting()
        rig = P6eRig(context, realRoute = ownerBuild)
        setBoots(5)
        install()
        legacyStart()
    }

    @After
    fun tearDown() {
        OwnerRouteAdmission.recordFile = realFile
        legacyStart()
        rig.db.close()
    }

    private fun legacyStart() = OwnerRouteAdmission.onProcessStart(context, ProductionSchedulingRoute.LEGACY_ONLY)
    private fun ownerStart(at: Long = System.currentTimeMillis(), sinceBoot: Long = 20_000L) =
        OwnerRouteAdmission.onProcessStart(context, ProductionSchedulingRoute.OWNER_EXCLUSIVE, at, sinceBoot)
    private fun boots() = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, 0)
    private fun setBoots(count: Int) = Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, count)
    private fun restartPhone(at: Long = System.currentTimeMillis(), sinceBoot: Long = 20_000L) { setBoots(boots() + 1); ownerStart(at, sinceBoot) }
    /** A new installation, as every change between two builds is. */
    private fun install() = shadowOf(context.packageManager).getInternalMutablePackageInfo(context.packageName).let { it.lastUpdateTime += 1_000L }
    private fun ready() { ownerStart(); review(); assertTrue("precondition: a fresh result", recorded("ready")) }
    private fun recorded(state: String) = file().exists() && file().readText().startsWith("$state ")
    /** Storage that refuses to empty and to remove the record, and to write a new one. */
    private inner class Refusing : File(file().path) {
        var refuses = true
        override fun delete() = !refuses && super.delete()
        override fun getPath(): String = if (refuses) super.getPath() + "/refused" else super.getPath()
    }
    private fun review(route: ProductionSchedulingRouteAuthority = ownerBuild) = runBlocking { OwnerRouteAdmission.review(context, route, rig.assessor) }
    private fun file() = File(context.createDeviceProtectedStorageContext().filesDir, "owner_route_admission")

    @Test
    fun production_neverLeavesTheLegacyRoute_andWritesNothing() {
        rig.create()
        assertEquals(ProductionSchedulingRoute.LEGACY_ONLY, ProductionSchedulingRouteAuthority.CONFIGURED_ROUTE)
        assertTrue(rig.report().cutoverReady)
        review(production)
        OwnerRouteAdmission.onProcessStart(context)
        assertFalse(production.isOwnerRouteActive())
        assertFalse(file().exists())
    }

    @Test
    fun production_staysLegacy_evenWithAnAdmissionLeftByAnOwnerBuild() {
        rig.create()
        ready(); restartPhone()
        assertTrue(ownerBuild.isOwnerRouteActive())
        assertFalse("The setting of the build decides", production.isOwnerRouteActive())
    }

    @Test
    fun ownerBuild_waits_thenChangesWithTheNextRestartOfThePhone() {
        rig.create()
        ready()
        assertFalse("Never inside a running process", ownerBuild.isOwnerRouteActive())
        restartPhone()
        assertTrue(ownerBuild.isOwnerRouteActive())
        ownerStart(System.currentTimeMillis() + 86_400_000L, 86_400_000L)
        assertTrue("Admitted for good, also when only the process starts again", ownerBuild.isOwnerRouteActive())
    }

    /** Ended by the system, stopped by the user, a changed setting, a crash: all look like this. */
    @Test
    fun processThatStartsAgainWithoutARestartOfThePhone_dropsTheResult() {
        rig.create()
        ready()
        ownerStart()
        assertFalse(ownerBuild.isOwnerRouteActive())
        assertFalse(file().exists())
        restartPhone()
        assertFalse("Not taken up again later", ownerBuild.isOwnerRouteActive())
        ready(); restartPhone()
        assertTrue("A new check is", ownerBuild.isOwnerRouteActive())
    }

    @Test
    fun age_isLimitedToTheMillisecond_byTheClockAndByTheTimeSinceTheRestart() {
        rig.create()
        fun startsOwner(age: Long, sinceBoot: Long = 20_000L): Boolean {
            ready()
            val at = file().readText().split(' ')[3].toLong()
            restartPhone(at + age, sinceBoot)
            return ownerBuild.isOwnerRouteActive().also { legacyStart() }
        }
        val limit = OwnerRouteAdmission.READY_VALID_MILLIS
        assertTrue(startsOwner(limit))
        assertFalse(startsOwner(limit + 1))
        assertTrue(startsOwner(0))
        assertFalse("The clock was set back", startsOwner(-1))
        assertTrue(startsOwner(limit, limit))
        assertFalse("The clock was set back, the phone runs for longer", startsOwner(60_000L, limit + 1))
    }

    @Test
    fun missedRestart_unknownBootCount_orDamagedRecord_isNotUsed() {
        rig.create()
        ready(); setBoots(boots() + 1); restartPhone()
        assertFalse(ownerBuild.isOwnerRouteActive())
        val good = run { ready(); file().readText() }
        val boot = boots()
        for (text in listOf("", "ready", good.dropLast(14), "$good 1", good.replace("ready", "admitted"), "admitted", "admitted 0")) {
            setBoots(boot); file().writeText(text); restartPhone()
            assertFalse("record: $text", ownerBuild.isOwnerRouteActive())
        }
        setBoots(boot); file().writeText(good); restartPhone()
        assertTrue("The same record undamaged", ownerBuild.isOwnerRouteActive())
        install(); setBoots(0)
        ownerStart(); review()
        assertFalse("Without a boot count there is no result", file().exists())
    }

    @Test
    fun laterCheckThatFails_takesTheResultBack() {
        val id = rig.create()
        ready()
        rig.db.openHelper.writableDatabase.execSQL("DELETE FROM schedule_authority WHERE alarmId = $id")
        review()
        restartPhone()
        assertFalse(ownerBuild.isOwnerRouteActive())
    }

    @Test
    fun changeAfterTheCheck_takesTheResultBack() {
        val id = rig.create()
        ready()
        runBlocking { rig.repository.update(rig.definition(8).copy(id = id, nextTriggerTime = 0L)) }
        assertFalse("Already when it is saved: the process may end before it is scheduled", file().exists())
        runBlocking { rig.scheduler.schedule(rig.alarm(id)) }
        restartPhone()
        assertFalse(ownerBuild.isOwnerRouteActive())
        assertEquals("The Legacy reservation is the new one", listOf(rig.alarm(id).nextTriggerTime), rig.os()[id])
        ready()
        runBlocking { rig.scheduler.schedule(rig.alarm(id)) }
        assertFalse("A ring and a snooze schedule without an edit", file().exists())
        ready(); restartPhone()
        assertTrue(ownerBuild.isOwnerRouteActive())
        runBlocking { rig.scheduler.schedule(rig.alarm(id)) }
        assertEquals("One reservation on the Owner route", listOf(rig.alarm(id).nextTriggerTime), rig.os()[id])
    }

    @Test
    fun withdrawalThatStorageRefuses_isRepeated_andNeverOpensTheRouteInThisBoot() {
        val id = rig.create()
        ready()
        val storage = Refusing().also { refusing -> OwnerRouteAdmission.recordFile = { refusing } }
        storage.refuses = false; ownerStart(); review()
        assertTrue(recorded("ready"))
        storage.refuses = true
        OwnerRouteAdmission.withdraw()
        assertTrue("precondition: the storage refused", recorded("ready"))
        ownerStart()
        assertFalse(ownerBuild.isOwnerRouteActive())
        assertTrue(recorded("ready"))
        storage.refuses = false
        runBlocking { rig.scheduler.schedule(rig.alarm(id)) }
        assertFalse("The next change removes it", file().exists())
        restartPhone()
        assertFalse(ownerBuild.isOwnerRouteActive())
    }

    @Test
    fun recordThatCanBeEmptiedButNotRemoved_isVoid() {
        rig.create()
        val storage = object : File(file().path) { override fun delete() = false }
        OwnerRouteAdmission.recordFile = { storage }
        ready()
        OwnerRouteAdmission.withdraw()
        assertEquals(0L, file().length())
        restartPhone()
        assertFalse(ownerBuild.isOwnerRouteActive())
    }

    @Test
    fun admissionThatCannotBeSaved_keepsTheLegacyRoute() {
        rig.create()
        ready()
        File(file().path + ".new").mkdirs() // the new record cannot be written
        restartPhone()
        assertFalse(ownerBuild.isOwnerRouteActive())
        assertFalse(file().exists())
        review()
        assertFalse("And neither can a result", recorded("ready"))
    }

    @Test
    fun resultIsShorterThanTheLeadTime() =
        assertTrue(OwnerRouteAdmission.READY_VALID_MILLIS < ScheduleAuthorityPreflightAssessor.MIN_LEAD_MILLIS)

    @Test
    fun returnToLegacyAndBack_isCheckedAgain() {
        val id = rig.create()
        val reservation = rig.os()[id]
        ready(); restartPhone()
        assertTrue(ownerBuild.isOwnerRouteActive())
        install(); legacyStart()
        assertFalse(file().exists())
        install(); restartPhone()
        assertFalse("An interrupted or finished return starts over", ownerBuild.isOwnerRouteActive())
        ready(); restartPhone()
        assertTrue(ownerBuild.isOwnerRouteActive())
        assertEquals("The reservation was never given up", reservation, rig.os()[id])
    }

    @Test
    fun recordThatLegacyCouldNotRemove_isWorthNothingAfterTheReturn() {
        rig.create()
        for (state in listOf("ready", "admitted")) {
            OwnerRouteAdmission.recordFile = realFile
            ready(); if (state == "admitted") restartPhone()
            val storage = Refusing().also { refusing -> OwnerRouteAdmission.recordFile = { refusing } }
            install(); legacyStart()
            assertTrue("precondition: $state is still there", recorded(state))
            install(); storage.refuses = false; restartPhone()
            assertFalse("Old $state record", ownerBuild.isOwnerRouteActive())
            assertFalse(file().exists())
        }
        ready(); restartPhone()
        assertTrue(ownerBuild.isOwnerRouteActive())
    }

    @Test
    fun unfinishedRestore_isNotAdmitted() {
        rig.create()
        val journal = File(context.filesDir, "restore_transaction.journal").apply { writeText("{}") }
        try {
            ownerStart(); review()
            assertFalse(file().exists())
            restartPhone()
            assertFalse(ownerBuild.isOwnerRouteActive())
        } finally {
            journal.delete()
        }
    }
}
