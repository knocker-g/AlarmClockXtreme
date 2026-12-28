package com.sysadmindoc.alarmclock.domain

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import kotlinx.coroutines.CancellationException

/**
 * Holds an Owner build on the Legacy route until the alarms of this phone are ready for the Owner.
 *
 * The check runs after a recovery run, under the recovery gate, and only records its result. The result is good for one
 * process start: the first one after the next restart of the phone, within [READY_VALID_MILLIS]. Every reservation was then
 * more than [ScheduleAuthorityPreflightAssessor.MIN_LEAD_MILLIS] away, so none has rung in between. A process that starts
 * again without a restart of the phone (ended by the system, stopped by the user, crashed) drops the result and changes
 * nothing: a forced stop, for one, also removes every reservation. An interruption at any step leaves the Legacy route.
 *
 * Both the result and the admission belong to one installation of the app. A Legacy build removes the record, and because
 * every return to an Owner build is a new installation, a record that could not be removed is worth nothing either.
 *
 * The record is device-protected, because the route is needed before the first unlock.
 */
internal object OwnerRouteAdmission {
    private const val TAG = "OwnerRouteAdmission"
    private const val FILE = "owner_route_admission"
    private const val READY = "ready"
    private const val ADMITTED = "admitted"

    /** Shorter than the lead time of the check. */
    const val READY_VALID_MILLIS = 15 * 60_000L

    /** Replaced only by tests that need storage which refuses. */
    internal var recordFile: (Context) -> File = { File(it.createDeviceProtectedStorageContext().filesDir, FILE) }

    @Volatile
    var isAdmitted: Boolean = false
        private set

    /** The record of an Owner build that has to use the Legacy route for now. */
    @Volatile
    private var waiting: File? = null

    /** Changes since the process started. A result is recorded only if none came during the check. */
    private var changes = 0L

    /** Once per process, before anything can schedule. With the production setting this looks for one file only. */
    @Synchronized
    fun onProcessStart(
        context: Context,
        configured: ProductionSchedulingRoute = ProductionSchedulingRouteAuthority.CONFIGURED_ROUTE,
        now: Long = System.currentTimeMillis(),
        sinceBoot: Long = SystemClock.elapsedRealtime()
    ) {
        isAdmitted = false
        waiting = null
        val owner = configured == ProductionSchedulingRoute.OWNER_EXCLUSIVE
        try {
            val file = recordFile(context)
            if (!owner) {
                if (!discard(file)) Log.e(TAG, "OWNER_ROUTE record=kept; it is void for any later installation")
                return
            }
            val installation = installation(context)
            val record = if (file.exists()) file.readText().split(' ') else emptyList()
            isAdmitted = record == listOf(ADMITTED, installation) ||
                (isFresh(record, installation, bootCount(context), now, sinceBoot) && write(file, "$ADMITTED $installation"))
            if (!isAdmitted) {
                waiting = file
                discard(file)
            }
            Log.i(TAG, "OWNER_ROUTE admitted=$isAdmitted")
        } catch (e: Exception) {
            isAdmitted = false
            if (owner) waiting = runCatching { recordFile(context) }.getOrNull()?.also { discard(it) }
            Log.e(TAG, "Route admission could not be read; the Legacy route stays", e)
        }
    }

    private fun isFresh(record: List<String>, installation: String, boot: Int, now: Long, sinceBoot: Long): Boolean {
        if (record.size != 4 || record[0] != READY || record[1] != installation) return false
        val checkedBoot = record[2].toIntOrNull() ?: return false
        val checkedAt = record[3].toLongOrNull() ?: return false
        // The time since the restart does not follow the clock, so a clock that was set back cannot renew an old result.
        return checkedBoot > 0 && boot == checkedBoot + 1 &&
            now - checkedAt in 0..READY_VALID_MILLIS && sinceBoot in 0..READY_VALID_MILLIS
    }

    /** After a recovery run of an Owner build that still uses the Legacy route. A failure never fails that run. */
    suspend fun review(context: Context, route: ProductionSchedulingRouteAuthority, assessor: ScheduleAuthorityPreflightAssessor?) {
        if (assessor == null || !route.isWaitingForAdmission()) return
        try {
            withdraw()
            ScheduleAuthorityOwner.withAuthenticatedRecoveryGate(context, onBlocked = {}) {
                val before = synchronized(this) { changes }
                val report = assessor.assessCutoverReadiness()
                record(context, report.assessedAt.takeIf { report.cutoverReady }, before)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Alarms could not be checked for the Owner route", e)
        }
    }

    /** Any change after the check: an edit, a ring, a snooze. The next recovery run checks again. */
    fun withdraw() {
        if (waiting == null) return
        synchronized(this) {
            changes++
            val file = waiting ?: return
            // Tried again with every later change, and void anyway unless the phone restarts within minutes.
            if (!discard(file)) Log.e(TAG, "OWNER_ROUTE withdrawn=false")
        }
    }

    @Synchronized
    private fun record(context: Context, readyAt: Long?, before: Long) {
        val file = waiting ?: return
        val boot = bootCount(context)
        val saved = readyAt != null && boot > 0 && changes == before && write(file, "$READY ${installation(context)} $boot $readyAt")
        if (!saved) discard(file)
        Log.i(TAG, "OWNER_ROUTE ready=$saved")
    }

    private fun installation(context: Context): String =
        context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime.toString()

    private fun bootCount(context: Context): Int = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, 0)

    /** True only if the text is on the storage. */
    private fun write(file: File, text: String): Boolean = try {
        val next = File(file.path + ".new")
        FileOutputStream(next).use { it.write(text.toByteArray()); it.fd.sync() }
        next.renameTo(file) && file.readText() == text
    } catch (e: IOException) {
        Log.e(TAG, "Route admission could not be saved", e)
        false
    }

    /** Emptied first, which also works on a full storage and lasts through a loss of power, then removed. */
    private fun discard(file: File): Boolean {
        if (!file.exists()) return true
        val emptied = try {
            FileOutputStream(file).use { it.fd.sync() }
            true
        } catch (e: IOException) {
            Log.e(TAG, "Route admission could not be emptied", e)
            false
        }
        return file.delete() || emptied
    }
}
