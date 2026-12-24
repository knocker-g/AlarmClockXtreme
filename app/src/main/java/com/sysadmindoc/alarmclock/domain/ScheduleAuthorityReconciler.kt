package com.sysadmindoc.alarmclock.domain

import android.util.Log
import com.sysadmindoc.alarmclock.data.local.ScheduleAuthorityDao
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.data.repository.AlarmRepository
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Startup and background reconciler for durable [ScheduleAuthority] operations.
 *
 * Source-level entrypoints:
 * - [com.sysadmindoc.alarmclock.worker.AlarmHealthWorker]
 * - [com.sysadmindoc.alarmclock.worker.BootRescheduleWorker]
 *
 * Guarantees:
 * - Re-reads CURRENT authority from DB for every row before applying (never replays stale job targets).
 * - Re-evaluates exact alarm capability.
 * - Never arms deleted or disabled alarms during SET replay when [alarmLookup] / [alarmRepository] is available.
 * - [reconcilePendingAuthorities] handles routine 'RECONCILING' state reconciliation.
 * - [reconcileBootAuthorities] handles dedicated post-boot OS re-registration for 'SETTLED' and 'RECONCILING' live authorities because OS AlarmManager registrations do NOT survive reboot.
 */
@Singleton
class ScheduleAuthorityReconciler private constructor(
    private val authorityDao: ScheduleAuthorityDao,
    private val owner: ScheduleAuthorityOwner,
    private val routeAuthority: ProductionSchedulingRouteAuthority,
    private val alarmRepository: AlarmRepository?,
    @Suppress("UNUSED_PARAMETER") privateConstructorMarker: Unit
) {

    @Inject
    constructor(
        authorityDao: ScheduleAuthorityDao,
        owner: ScheduleAuthorityOwner,
        routeAuthority: ProductionSchedulingRouteAuthority,
        alarmRepository: AlarmRepository
    ) : this(
        authorityDao = authorityDao,
        owner = owner,
        routeAuthority = routeAuthority,
        alarmRepository = alarmRepository as AlarmRepository?,
        privateConstructorMarker = Unit
    )

    constructor(
        authorityDao: ScheduleAuthorityDao,
        owner: ScheduleAuthorityOwner,
        routeAuthority: ProductionSchedulingRouteAuthority = ProductionSchedulingRouteAuthority()
    ) : this(
        authorityDao = authorityDao,
        owner = owner,
        routeAuthority = routeAuthority,
        alarmRepository = null,
        privateConstructorMarker = Unit
    )

    companion object {
        private const val TAG = "ScheduleAuthorityReconciler"
    }

    suspend fun reconcilePendingAuthorities(): Int = reconcilePendingBatch().armedCount
    suspend fun reconcileBootAuthorities(): Int = reconcileBootBatch().armedCount

    /**
     * @param repairSettled also re-applies live, future, SETTLED SETs. SETTLED proves a past OS acceptance,
     * not that AlarmManager still holds the reservation, and no API can query that. Re-applying the same
     * PendingIntent replaces an existing reservation, so an intact one is not duplicated.
     */
    suspend fun reconcilePendingBatch(
        repairSettled: Boolean = false,
        alarmLookup: (suspend (Long) -> Alarm?)? = null
    ): ScheduleOutcome.BatchResult = replay(boot = false, repairSettled = repairSettled, alarmLookup = alarmLookup)

    suspend fun reconcileBootBatch(
        alarmLookup: (suspend (Long) -> Alarm?)? = null
    ): ScheduleOutcome.BatchResult = replay(boot = true, repairSettled = false, alarmLookup = alarmLookup)

    private suspend fun replay(
        boot: Boolean,
        repairSettled: Boolean,
        alarmLookup: (suspend (Long) -> Alarm?)?
    ): ScheduleOutcome.BatchResult {
        val effectiveAlarmLookup: (suspend (Long) -> Alarm?)? =
            alarmLookup ?: alarmRepository?.let { repo -> { id -> repo.getById(id) } }
        val results = linkedMapOf<Long, ScheduleOutcome>()
        if (routeAuthority.isOwnerRouteActive()) {
            for (auth in authorityDao.getAllAuthorities()) {
                val id = auth.alarmId
                if (auth.reconcileState == "QUARANTINE") {
                    results[id] = ScheduleOutcome.RegistrationFailed(id)
                    continue
                }
                if (boot && auth.lifecycle != "LIVE") continue
                val repair = repairSettled && auth.reconcileState == "SETTLED" &&
                    auth.lifecycle == "LIVE" && auth.desiredOperation == "SET"
                if (auth.reconcileState != "RECONCILING" && !repair && !(boot && auth.reconcileState == "SETTLED")) continue
                val target = auth.desiredTriggerMillis
                if (auth.desiredOperation == "SET") {
                    if (effectiveAlarmLookup != null) {
                        val dbAlarm = try {
                            effectiveAlarmLookup(id)
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            results[id] = ScheduleOutcome.RegistrationFailed(id, e)
                            continue
                        }
                        if (dbAlarm == null) {
                            Log.w(TAG, "Skipping SET replay for deleted alarm $id")
                            results[id] = ScheduleOutcome.NoArm(id, "DELETED_ALARM")
                            continue
                        }
                        if (!dbAlarm.isEnabled) {
                            Log.i(TAG, "Skipping SET replay for disabled alarm $id")
                            results[id] = ScheduleOutcome.NoArm(id, "DISABLED_ALARM")
                            continue
                        }
                        if (dbAlarm.nextTriggerTime != target) {
                            // Every Owner SET records the alarm's own next time, so this target is not current.
                            // AlarmScheduler.bootstrapMissingOwnerAuthorities moves such a row; never arm it.
                            Log.w(TAG, "Refusing SET replay for alarm $id: authority target is not the alarm's next time")
                            results[id] = ScheduleOutcome.RegistrationFailed(
                                id, IllegalStateException("Authority target differs from the alarm's next time")
                            )
                            continue
                        }
                    }
                    if (target == null || target <= 0L) {
                        results[id] = ScheduleOutcome.RegistrationFailed(id)
                        continue
                    }
                    if ((boot || repair) && target <= System.currentTimeMillis()) {
                        results[id] = ScheduleOutcome.NoArm(id, "PAST_TRIGGER")
                        continue
                    }
                }
                val result = try {
                    if (boot || repair) owner.replayBootOsOperation(id) else owner.replayPersistedOperation(id)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    results[id] = ScheduleOutcome.RegistrationFailed(id, e)
                    continue
                }
                results[id] = when (result) {
                    is OwnerResult.OsAccepted -> {
                        val live = authorityDao.getAuthorityByAlarmId(id)
                        if (live != auth.copy(reconcileState = "SETTLED") ||
                            result.revision != auth.scheduleRevision || result.actionKey != auth.actionKey) {
                            ScheduleOutcome.RegistrationFailed(id)
                        } else if (auth.desiredOperation == "SET" && target != null) {
                            ScheduleOutcome.Armed(id, target)
                        } else ScheduleOutcome.NoArm(id, "CANCELLED")
                    }
                    is OwnerResult.PermissionBlocked -> ScheduleOutcome.PermissionBlocked(id, "EXACT_ALARM_PERMISSION_REVOKED")
                    OwnerResult.DuplicateIgnored -> ScheduleOutcome.NoArm(id, "DUPLICATE_IGNORED")
                    is OwnerResult.OutcomeUnknown -> ScheduleOutcome.RegistrationFailed(id, result.cause)
                    is OwnerResult.ConflictingAction, is OwnerResult.Superseded,
                    OwnerResult.AuthorityNotFound -> ScheduleOutcome.RegistrationFailed(id)
                }
            }
        }
        val batch = ScheduleOutcome.BatchResult(
            armedCount = results.values.count { it is ScheduleOutcome.Armed },
            blockedCount = results.values.count { it is ScheduleOutcome.PermissionBlocked },
            failedCount = results.values.count { it is ScheduleOutcome.RegistrationFailed },
            noArmCount = results.values.count { it is ScheduleOutcome.NoArm },
            outcomes = results
        )
        Log.i(TAG, "Owner replay boot=$boot armed=${batch.armedCount} blocked=${batch.blockedCount} failed=${batch.failedCount} noArm=${batch.noArmCount}")
        return batch
    }
}
