package com.sysadmindoc.alarmclock.domain

import android.content.Context
import android.util.Log
import java.io.File
import kotlinx.coroutines.CancellationException

/**
 * Holds an Owner build on the Legacy route until the alarms of this phone are ready for the Owner.
 *
 * The check runs after a recovery run, under the recovery gate, and only records its result. The route changes when the
 * next process starts, for example after a restart of the phone, and only while the result is fresh: every reservation
 * was then more than [ScheduleAuthorityPreflightAssessor.MIN_LEAD_MILLIS] away, so none has rung in between. A result that
 * is older, or that anything was scheduled after, is dropped and the check runs again. An interruption at any step
 * therefore leaves the phone on the Legacy route.
 *
 * The record is device-protected, because the route is needed before the first unlock. A Legacy build removes it, so a
 * return to the Owner build is checked again.
 */
internal object OwnerRouteAdmission {
    private const val TAG = "OwnerRouteAdmission"
    private const val PREFS = "owner_route_admission"
    private const val KEY_READY_AT = "ready_at"
    private const val KEY_ADMITTED = "admitted"

    /** Shorter than the lead time of the check. */
    const val READY_VALID_MILLIS = 15 * 60_000L

    @Volatile
    var isAdmitted: Boolean = false
        private set

    /** An Owner build that has to use the Legacy route for now. */
    @Volatile
    private var isWaiting = false

    /** Once per process, before anything can schedule. With the production setting this looks for one file only. */
    fun onProcessStart(
        context: Context,
        configured: ProductionSchedulingRoute = ProductionSchedulingRouteAuthority.CONFIGURED_ROUTE,
        now: Long = System.currentTimeMillis()
    ) {
        isAdmitted = false
        isWaiting = false
        val device = context.createDeviceProtectedStorageContext()
        try {
            if (configured != ProductionSchedulingRoute.OWNER_EXCLUSIVE) {
                if (File(device.dataDir, "shared_prefs/$PREFS.xml").exists()) device.deleteSharedPreferences(PREFS)
                return
            }
            val prefs = device.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val readyAt = prefs.getLong(KEY_READY_AT, 0L)
            isAdmitted = prefs.getBoolean(KEY_ADMITTED, false) || when {
                readyAt <= 0L -> false
                now - readyAt in 0..READY_VALID_MILLIS -> prefs.edit().remove(KEY_READY_AT).putBoolean(KEY_ADMITTED, true).commit()
                else -> {
                    prefs.edit().remove(KEY_READY_AT).commit()
                    false
                }
            }
            isWaiting = !isAdmitted
            Log.i(TAG, "Owner build: ${if (isAdmitted) "Owner route" else "Legacy route until the alarms are ready"}")
        } catch (e: Exception) {
            isAdmitted = false
            isWaiting = configured == ProductionSchedulingRoute.OWNER_EXCLUSIVE
            Log.e(TAG, "Route admission could not be read; the Legacy route stays", e)
        }
    }

    /** After a recovery run of an Owner build that still uses the Legacy route. A failure never fails that run. */
    suspend fun review(context: Context, route: ProductionSchedulingRouteAuthority, assessor: ScheduleAuthorityPreflightAssessor?) {
        if (assessor == null || !route.isWaitingForAdmission()) return
        try {
            ScheduleAuthorityOwner.withAuthenticatedRecoveryGate(context, onBlocked = { record(context, null) }) {
                val report = assessor.assessCutoverReadiness()
                record(context, report.assessedAt.takeIf { report.cutoverReady })
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Alarms could not be checked for the Owner route", e)
        }
    }

    /** Any scheduling after the check: an edit, a ring, a snooze. The next recovery run checks again. */
    fun withdraw(context: Context) {
        if (!isWaiting) return
        val prefs = context.createDeviceProtectedStorageContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.contains(KEY_READY_AT)) prefs.edit().remove(KEY_READY_AT).commit()
    }

    private fun record(context: Context, readyAt: Long?) {
        val prefs = context.createDeviceProtectedStorageContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val saved = prefs.edit().apply { if (readyAt == null) remove(KEY_READY_AT) else putLong(KEY_READY_AT, readyAt) }.commit()
        Log.i(TAG, if (readyAt != null && saved) "Ready: the Owner route starts with the next process" else "Not ready: the Legacy route stays")
    }
}
