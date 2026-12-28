package com.sysadmindoc.alarmclock.domain

import android.app.Application
import android.content.Context
import android.os.UserManager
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
    private val production = ProductionSchedulingRouteAuthority()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        shadowOf(context.getSystemService(UserManager::class.java)).setUserUnlocked(true)
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        ReservationAlerts.forgetProcessStateForTesting()
        rig = P6eRig(context)
        legacyStart()
    }

    @After
    fun tearDown() {
        legacyStart()
        rig.db.close()
    }

    private fun legacyStart() = OwnerRouteAdmission.onProcessStart(context, ProductionSchedulingRoute.LEGACY_ONLY)
    private fun ownerStart(at: Long = System.currentTimeMillis()) = OwnerRouteAdmission.onProcessStart(context, ProductionSchedulingRoute.OWNER_EXCLUSIVE, at)
    private fun review(route: ProductionSchedulingRouteAuthority = ownerBuild) = runBlocking { OwnerRouteAdmission.review(context, route, rig.assessor) }
    private fun file() = File(context.createDeviceProtectedStorageContext().dataDir, "shared_prefs/owner_route_admission.xml")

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
        ownerStart(); review(); ownerStart()
        assertTrue(ownerBuild.isOwnerRouteActive())
        assertFalse("The setting of the build decides", production.isOwnerRouteActive())
    }

    @Test
    fun ownerBuild_waits_thenChangesWithTheNextProcess() {
        rig.create()
        ownerStart()
        assertFalse(ownerBuild.isOwnerRouteActive())
        review()
        assertFalse("Never inside a running process", ownerBuild.isOwnerRouteActive())
        ownerStart()
        assertTrue(ownerBuild.isOwnerRouteActive())
        ownerStart(System.currentTimeMillis() + 86_400_000L)
        assertTrue("Admitted for good", ownerBuild.isOwnerRouteActive())
    }

    @Test
    fun oldOrWithdrawnResult_keepsTheLegacyRoute() {
        val id = rig.create()
        ownerStart(); review()
        ownerStart(System.currentTimeMillis() + OwnerRouteAdmission.READY_VALID_MILLIS + 60_000L)
        assertFalse("Too old", ownerBuild.isOwnerRouteActive())
        ownerStart()
        assertFalse("And dropped", ownerBuild.isOwnerRouteActive())
        review()
        ownerStart(System.currentTimeMillis() - 3_600_000L)
        assertFalse("The clock was set back", ownerBuild.isOwnerRouteActive())
        review()
        rig.db.openHelper.writableDatabase.execSQL("DELETE FROM schedule_authority WHERE alarmId = $id")
        review()
        ownerStart()
        assertFalse("A later check took it back", ownerBuild.isOwnerRouteActive())
    }

    @Test
    fun changeAfterTheCheck_takesTheResultBack() {
        rig.db.close()
        rig = P6eRig(context, realRoute = ownerBuild)
        val id = rig.create()
        ownerStart(); review()
        runBlocking {
            rig.repository.update(rig.definition(8).copy(id = id, nextTriggerTime = 0L))
            rig.scheduler.schedule(rig.alarm(id))
        }
        ownerStart()
        assertFalse(ownerBuild.isOwnerRouteActive())
        assertEquals("The Legacy reservation is the new one", listOf(rig.alarm(id).nextTriggerTime), rig.os()[id])
        review(); ownerStart()
        assertTrue(ownerBuild.isOwnerRouteActive())
        runBlocking { rig.scheduler.schedule(rig.alarm(id)) }
        assertEquals("One reservation on the Owner route", listOf(rig.alarm(id).nextTriggerTime), rig.os()[id])
    }

    @Test
    fun resultIsShorterThanTheLeadTime() =
        assertTrue(OwnerRouteAdmission.READY_VALID_MILLIS < ScheduleAuthorityPreflightAssessor.MIN_LEAD_MILLIS)

    @Test
    fun returnToLegacyAndBack_isCheckedAgain() {
        val id = rig.create()
        val reservation = rig.os()[id]
        ownerStart(); review(); ownerStart()
        assertTrue(ownerBuild.isOwnerRouteActive())
        legacyStart()
        assertFalse(file().exists())
        ownerStart()
        assertFalse("An interrupted or finished return starts over", ownerBuild.isOwnerRouteActive())
        review(); ownerStart()
        assertTrue(ownerBuild.isOwnerRouteActive())
        assertEquals("The reservation was never given up", reservation, rig.os()[id])
    }

    @Test
    fun unfinishedRestore_isNotAdmitted() {
        rig.create()
        val journal = File(context.filesDir, "restore_transaction.journal").apply { writeText("{}") }
        try {
            ownerStart(); review(); ownerStart()
            assertFalse(ownerBuild.isOwnerRouteActive())
        } finally {
            journal.delete()
        }
    }
}
