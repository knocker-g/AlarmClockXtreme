package com.sysadmindoc.alarmclock.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.sysadmindoc.alarmclock.data.local.entity.AlarmIncidentEvent
import com.sysadmindoc.alarmclock.domain.AlarmScheduler
import com.sysadmindoc.alarmclock.service.AlarmFireDismissContract
import com.sysadmindoc.alarmclock.service.AlarmService
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.launch

@org.jetbrains.annotations.VisibleForTesting
internal var testAlarmRepository: com.sysadmindoc.alarmclock.data.repository.AlarmRepository? = null

@org.jetbrains.annotations.VisibleForTesting
internal var testIssuedOccurrenceDao: com.sysadmindoc.alarmclock.data.local.IssuedOccurrenceDao? = null

@org.jetbrains.annotations.VisibleForTesting
internal var outputAuthorityGateSeam: com.sysadmindoc.alarmclock.directboot.outputauthority.SharedOutputAuthorityGate? = null

@org.jetbrains.annotations.VisibleForTesting
internal var roomReceiptCheckerSeam: ((Long, Long) -> Boolean)? = null

@org.jetbrains.annotations.VisibleForTesting
internal var testCanonicalBridgeAuthorityOverride: com.sysadmindoc.alarmclock.domain.session.SessionRuntimeBridgeAuthority? = null

/**
 * Receives the alarm broadcast from AlarmManager and starts the foreground
 * AlarmService, which handles audio playback, vibration, and launching the
 * full-screen dismiss/snooze UI.
 */
class AlarmReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val alarmId = intent.getLongExtra(AlarmScheduler.EXTRA_ALARM_ID, -1)
        if (alarmId == -1L) return
        val scheduledAt = intent.getLongExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, 0L)
        val isQuickIntent = intent.getBooleanExtra(AlarmScheduler.EXTRA_QUICK_ALARM, false)
        val bridgeActive = isCanonicalBridgeActive(context)
        val deliveryKind = if (bridgeActive && isQuickIntent) {
            com.sysadmindoc.alarmclock.directboot.DirectBootDeliveryRecord.KIND_QUICK
        } else {
            com.sysadmindoc.alarmclock.directboot.DirectBootDeliveryRecord.KIND_NORMAL
        }

        val deContext = if (context.isDeviceProtectedStorage) context else context.createDeviceProtectedStorageContext()

        // C7-I1 Legacy / DirectBoot Owner Safety Fence:
        // Reject legacy broadcast if DirectBoot has already delivered this occurrence (or DE stores are corrupt/unverifiable).
        if (isOccurrenceDeliveredByDirectBoot(context, alarmId, scheduledAt, deliveryKind)) {
            Log.w("AlarmReceiver", "Legacy broadcast for alarm $alarmId ($deliveryKind) @ $scheduledAt rejected: already delivered by DirectBoot or DE witness invalid")
            return
        }

        val fireId = intent.getStringExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID)
            ?: AlarmIncidentEvent.fireIdFor(alarmId, scheduledAt)
        val hasRestoreEpochExtra = intent.hasExtra(AlarmScheduler.EXTRA_RESTORE_EPOCH)
        val incomingRestoreEpoch = intent.getLongExtra(AlarmScheduler.EXTRA_RESTORE_EPOCH, 0L)
        val hasExpectedGenerationExtra = intent.hasExtra(AlarmScheduler.EXTRA_EXPECTED_GENERATION)
        val incomingExpectedGeneration = intent.getIntExtra(AlarmScheduler.EXTRA_EXPECTED_GENERATION, 0)
        val incomingIssueToken = intent.getStringExtra(AlarmScheduler.EXTRA_ISSUE_TOKEN)
        val incomingIsQuick: Boolean? = if (intent.hasExtra(AlarmScheduler.EXTRA_QUICK_ALARM)) {
            intent.getBooleanExtra(AlarmScheduler.EXTRA_QUICK_ALARM, false)
        } else {
            null
        }

        val gate = outputAuthorityGateSeam ?: com.sysadmindoc.alarmclock.directboot.outputauthority.SharedOutputAuthorityGate.getInstance(context)
        var claimNonce: String? = null
        var occKey: com.sysadmindoc.alarmclock.directboot.OutputOccurrenceKey? = null
        var unlockedClaimNonce: String? = null
        var unlockedOccKey: com.sysadmindoc.alarmclock.directboot.OutputOccurrenceKey? = null

        if (deliveryKind == com.sysadmindoc.alarmclock.directboot.DirectBootDeliveryRecord.KIND_QUICK) {
            if (alarmId <= 0L || scheduledAt <= 0L) {
                Log.w("AlarmReceiver", "Quick authority reservation rejected: invalid occurrence identity (alarmId=$alarmId, scheduledAt=$scheduledAt)")
                return
            }
            val effectiveBootCount = gate.resolveBootCount(context) ?: if (gate.isEnabled) {
                Log.w("AlarmReceiver", "Quick authority reservation rejected: boot count unobtainable")
                return
            } else {
                0L
            }
            val quickNonce = gate.nextNonce(if (gate.isEnabled) "handover" else "unlocked-quick")
            val quickRes = com.sysadmindoc.alarmclock.directboot.DirectBootLegacyClaimStore
                .commitQuickLegacyClaimAndLedgerAtomically(
                    context = deContext,
                    alarmId = alarmId,
                    scheduledAt = scheduledAt,
                    source = com.sysadmindoc.alarmclock.directboot.LegacyClaimSource.ALARM_RECEIVER,
                    claimNonce = quickNonce,
                    processSessionToken = gate.processSessionToken,
                    bootCount = effectiveBootCount,
                    gateEnabled = gate.isEnabled,
                    restoreEpoch = incomingRestoreEpoch.coerceAtLeast(0L),
                    expectedGeneration = 0,
                    claimRestoreEpoch = if (hasRestoreEpochExtra) incomingRestoreEpoch else null
                )
            if (quickRes !is com.sysadmindoc.alarmclock.directboot.QuickAtomicCommitResult.Committed) {
                Log.w("AlarmReceiver", "Quick atomic claim rejected for alarm $alarmId @ $scheduledAt: $quickRes")
                return
            }
            val qKey = com.sysadmindoc.alarmclock.directboot.OutputOccurrenceKey(alarmId, scheduledAt, 0)
            if (gate.isEnabled) {
                claimNonce = quickNonce
                occKey = qKey
            } else {
                unlockedClaimNonce = quickNonce
                unlockedOccKey = qKey
            }
        } else if (gate.isEnabled) {
            if (alarmId <= 0L || scheduledAt <= 0L) {
                Log.w("AlarmReceiver", "Authority reservation rejected: invalid occurrence identity (alarmId=$alarmId, scheduledAt=$scheduledAt)")
                return
            }
            val key = com.sysadmindoc.alarmclock.directboot.OutputOccurrenceKey(alarmId, scheduledAt, 0)
            val res = gate.reserveForServiceStart(context, key, com.sysadmindoc.alarmclock.directboot.LegacyClaimSource.ALARM_RECEIVER)
            if (res !is com.sysadmindoc.alarmclock.directboot.outputauthority.OutputAuthorizationResult.Authorized) {
                Log.w("AlarmReceiver", "Authority reservation rejected for alarm $alarmId @ $scheduledAt: $res")
                recordAlarmIncidentsAsync(context, listOf(
                    ReceiverAlarmIncident(
                        alarmId = alarmId,
                        fireId = fireId,
                        scheduledAt = scheduledAt,
                        type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                        status = AlarmIncidentEvent.STATUS_FAILED,
                        reasonCode = "AUTHORITY_RESERVATION_REJECTED_${res.javaClass.simpleName}",
                        source = "AlarmReceiver"
                    )
                ))
                return
            }
            claimNonce = res.activeNonce
            occKey = key
        } else if (alarmId > 0L && scheduledAt > 0L) {
            val uNonce = gate.nextNonce("unlocked")
            val effectiveBootCount = gate.resolveBootCount(context) ?: 0L
            val res = com.sysadmindoc.alarmclock.directboot.DirectBootLegacyClaimStore.reserveUnlockedNormalClaim(
                context = deContext,
                alarmId = alarmId,
                scheduledAt = scheduledAt,
                source = com.sysadmindoc.alarmclock.directboot.LegacyClaimSource.ALARM_RECEIVER,
                claimNonce = uNonce,
                processSessionToken = gate.processSessionToken,
                bootCount = effectiveBootCount,
                restoreEpoch = if (hasRestoreEpochExtra) incomingRestoreEpoch else null,
                expectedGeneration = if (hasExpectedGenerationExtra && incomingExpectedGeneration > 0) incomingExpectedGeneration else null
            )
            if (res !is com.sysadmindoc.alarmclock.directboot.UnlockedNormalReserveResult.Reserved) {
                Log.w("AlarmReceiver", "Unlocked normal claim rejected for alarm $alarmId @ $scheduledAt: $res")
                return
            }
            unlockedClaimNonce = res.claimNonce
            unlockedOccKey = res.key
        }

        val incidents = mutableListOf(
            ReceiverAlarmIncident(
                alarmId = alarmId,
                fireId = fireId,
                scheduledAt = scheduledAt,
                type = AlarmIncidentEvent.TYPE_BROADCAST,
                status = AlarmIncidentEvent.STATUS_RECEIVED,
                reasonCode = "ALARM_MANAGER_DELIVERED",
                source = "AlarmReceiver"
            )
        )

        val serviceIntent = AlarmFireDismissContract.startServiceIntent(
            context = context,
            alarmId = alarmId,
            scheduledAt = scheduledAt,
            fireId = fireId,
            restoreEpoch = incomingRestoreEpoch,
            isQuickAlarm = incomingIsQuick,
            expectedGeneration = incomingExpectedGeneration,
            issueToken = incomingIssueToken
        ).apply {
            if (hasRestoreEpochExtra && incomingRestoreEpoch <= 0L) {
                putExtra(AlarmScheduler.EXTRA_RESTORE_EPOCH, incomingRestoreEpoch)
            }
            if (claimNonce != null) {
                putExtra(AlarmService.EXTRA_CLAIM_NONCE, claimNonce)
            }
            if (unlockedClaimNonce != null) {
                putExtra(AlarmService.EXTRA_UNLOCKED_CLAIM_NONCE, unlockedClaimNonce)
            }
        }
        val deliveryWakeLock = AlarmDeliveryWakeLock.acquire(context)
        var serviceStartSucceeded = false

        try {
            context.startForegroundService(serviceIntent)
            serviceStartSucceeded = true
            incidents += ReceiverAlarmIncident(
                alarmId = alarmId,
                fireId = fireId,
                scheduledAt = scheduledAt,
                type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                status = AlarmIncidentEvent.STATUS_REQUESTED,
                reasonCode = "START_FOREGROUND_SERVICE",
                source = "AlarmReceiver"
            )
            recordAlarmIncidentsAsync(context, incidents)
        } catch (e: Exception) {
            // ForegroundServiceStartNotAllowedException (API 31+) when the app is
            // background-restricted at the exact moment AlarmManager wakes it.
            // Log for diagnostics and perform non-blocking async recovery on Dispatchers.IO.
            Log.e("AlarmReceiver", "startForegroundService failed for alarm $alarmId", e)
            incidents += ReceiverAlarmIncident(
                alarmId = alarmId,
                fireId = fireId,
                scheduledAt = scheduledAt,
                type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "START_FOREGROUND_SERVICE_FAILED_${e.javaClass.simpleName}",
                source = "AlarmReceiver"
            )

            // Asynchronous recovery using goAsync() on Dispatchers.IO (NO runBlocking!)
            val pending = try { goAsync() } catch (_: Exception) { null }
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO).launch {
                var abortHandled = false
                var resolvedIncidentRepo: com.sysadmindoc.alarmclock.data.repository.AlarmIncidentRepository? = null
                try {
                    val entryPoint = try {
                        EntryPointAccessors.fromApplication(
                            context.applicationContext,
                            com.sysadmindoc.alarmclock.AlarmClockApp.AppEntryPoint::class.java
                        )
                    } catch (_: Throwable) { null }
                    val alarmRepo = testAlarmRepository ?: entryPoint?.alarmRepository()
                    val incidentRepo = testIncidentRepository ?: entryPoint?.alarmIncidentRepository()
                    resolvedIncidentRepo = incidentRepo

                    if (alarmRepo == null || incidentRepo == null) {
                        Log.w("AlarmReceiver", "Dependencies unavailable during fallback recovery for alarm $alarmId")
                        if (occKey != null && claimNonce != null) {
                            abortHandled = true
                            val aborted = gate.abortClaim(context, occKey, claimNonce, com.sysadmindoc.alarmclock.directboot.LegacyTerminalOutcome.REJECTED_NO_OUTPUT)
                            if (aborted) {
                                com.sysadmindoc.alarmclock.directboot.DirectBootLegacyClaimStore.retireCompletedLegacyClaim(deContext, occKey)
                            } else {
                                Log.e("AlarmReceiver", "abortClaim failed while dependencies unavailable for alarm $alarmId")
                            }
                        } else if (unlockedOccKey != null && unlockedClaimNonce != null) {
                            abortHandled = true
                            com.sysadmindoc.alarmclock.directboot.DirectBootLegacyClaimStore.abortAndRetireUnlockedClaim(
                                deContext,
                                unlockedOccKey,
                                unlockedClaimNonce,
                                com.sysadmindoc.alarmclock.directboot.LegacyTerminalOutcome.REJECTED_NO_OUTPUT
                            )
                        }
                        return@launch
                    }

                    val diskState = com.sysadmindoc.alarmclock.data.backup.RestoreJournalCoordinator.readVerifiedDiskState(context)
                    val currentAlarm = alarmRepo.getById(alarmId)?.sanitized()
                    val metaEpoch = try {
                        alarmRepo.database.scheduleAuthorityDao().getMetaById(1)?.restoreEpoch ?: 0L
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                        0L
                    }
                    val staleFireReason = when {
                        diskState is com.sysadmindoc.alarmclock.data.backup.JournalDiskState.InvalidOrBlocked ||
                            (diskState is com.sysadmindoc.alarmclock.data.backup.JournalDiskState.Verified &&
                                diskState.phase == com.sysadmindoc.alarmclock.data.backup.RestoreJournalCoordinator.PHASE_PREPARED) ->
                            "RESTORE_PREPARED_FENCE"
                        currentAlarm != null && incomingIsQuick != null && incomingIsQuick != currentAlarm.isQuickAlarm ->
                            "ALARM_KIND_MISMATCH"
                        incomingRestoreEpoch > 0L && metaEpoch > 0L && incomingRestoreEpoch != metaEpoch ->
                            "STALE_RESTORE_EPOCH"
                        currentAlarm != null &&
                            !currentAlarm.isQuickAlarm &&
                            incomingExpectedGeneration > 0 &&
                            currentAlarm.generation != incomingExpectedGeneration ->
                            "STALE_GENERATION"
                        incomingRestoreEpoch <= 0L &&
                            currentAlarm != null &&
                            !currentAlarm.isQuickAlarm &&
                            diskState !is com.sysadmindoc.alarmclock.data.backup.JournalDiskState.Absent &&
                            currentAlarm.nextTriggerTime > 0L &&
                            scheduledAt > 0L &&
                            currentAlarm.nextTriggerTime != scheduledAt ->
                            "STALE_TRIGGER_DURING_PENDING_JOURNAL"
                        else -> null
                    }

                    if (staleFireReason != null) {
                        Log.w("AlarmReceiver", "Rejecting stale fallback for alarm $alarmId @ $scheduledAt: $staleFireReason")
                        if (occKey != null && claimNonce != null) {
                            abortHandled = true
                            val aborted = gate.abortClaim(
                                context,
                                occKey,
                                claimNonce,
                                com.sysadmindoc.alarmclock.directboot.LegacyTerminalOutcome.REJECTED_NO_OUTPUT
                            )
                            if (aborted) {
                                com.sysadmindoc.alarmclock.directboot.DirectBootLegacyClaimStore.retireCompletedLegacyClaim(deContext, occKey)
                            } else {
                                Log.e("AlarmReceiver", "abortClaim failed after stale fire rejection for alarm $alarmId")
                                incidents += ReceiverAlarmIncident(
                                    alarmId = alarmId,
                                    fireId = fireId,
                                    scheduledAt = scheduledAt,
                                    type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                                    status = AlarmIncidentEvent.STATUS_FAILED,
                                    reasonCode = "AUTHORITY_ABORT_CLAIM_FAILED",
                                    source = "AlarmReceiver"
                                )
                            }
                        } else if (unlockedOccKey != null && unlockedClaimNonce != null) {
                            abortHandled = true
                            com.sysadmindoc.alarmclock.directboot.DirectBootLegacyClaimStore.abortAndRetireUnlockedClaim(
                                deContext,
                                unlockedOccKey,
                                unlockedClaimNonce,
                                com.sysadmindoc.alarmclock.directboot.LegacyTerminalOutcome.REJECTED_NO_OUTPUT
                            )
                        }
                        incidents += ReceiverAlarmIncident(
                            alarmId = alarmId,
                            fireId = fireId,
                            scheduledAt = scheduledAt,
                            type = AlarmIncidentEvent.TYPE_NOTIFICATION,
                            status = AlarmIncidentEvent.STATUS_FAILED,
                            reasonCode = "STALE_FIRE_REJECTED_$staleFireReason",
                            source = "AlarmReceiver"
                        )
                    } else {
                    val issueToken = intent.getStringExtra(AlarmScheduler.EXTRA_ISSUE_TOKEN).orEmpty()
                    val issuedDao = testIssuedOccurrenceDao ?: alarmRepo.issuedOccurrenceDao()
                    val hasActivatedTokenizedOccurrence = issuedDao.countActivatedOccurrencesForAlarm(alarmId) > 0

                    val isCurrentOccurrence = if (issueToken.isNotBlank()) {
                        issuedDao.evaluateActiveOccurrenceAdmission(
                            issueToken = issueToken,
                            expectedAlarmId = alarmId,
                            expectedScheduledAt = scheduledAt,
                            expectedFireId = fireId
                        )
                    } else {
                        // Legacy tokenless broadcast:
                        // Admissible ONLY IF alarm has NEVER activated a tokenized occurrence (!hasActivatedTokenizedOccurrence).
                        // Once hasActivatedTokenizedOccurrence == true, tokenless broadcasts are STRICTLY REJECTED!
                        if (!hasActivatedTokenizedOccurrence) {
                            val alarm = currentAlarm
                            val deliveryCount = incidentRepo.occurrenceDeliveryCount(alarmId, scheduledAt)
                            alarm != null && alarm.isEnabled && scheduledAt > 0L && deliveryCount == 0
                        } else {
                            Log.w("AlarmReceiver", "Rejecting legacy tokenless broadcast for alarm $alarmId: alarm migrated to tokenized authority")
                            false
                        }
                    }

                    if (isCurrentOccurrence) {
                        val leaseToken = java.util.UUID.randomUUID().toString()
                        val now = System.currentTimeMillis()
                        val leaseDurationMs = 15000L
                        val leased = if (issueToken.isNotBlank()) {
                            issuedDao.claimFallbackLease(
                                issueToken = issueToken,
                                alarmId = alarmId,
                                scheduledAt = scheduledAt,
                                fireId = fireId,
                                leaseToken = leaseToken,
                                expiresAt = now + leaseDurationMs,
                                now = now
                            ) == 1
                        } else {
                            true
                        }

                        if (leased) {
                            val hideLabel = try {
                                entryPoint?.preferencesManager()?.shouldHideLabelsOnPublicSurfaces() ?: false
                            } catch (_: Throwable) { false }
                            val roomChecker = roomReceiptCheckerSeam ?: try {
                                val dao = alarmRepo.database.directBootOccurrenceReceiptDao()
                                val checker: (Long, Long) -> Boolean = if (bridgeActive && isQuickIntent) {
                                    val currentRestoreEpoch = try {
                                        alarmRepo.database.scheduleAuthorityDao().getMetaById(1)?.restoreEpoch
                                    } catch (e: kotlinx.coroutines.CancellationException) {
                                        throw e
                                    } catch (_: Throwable) {
                                        null
                                    }
                                    val quickFn: (Long, Long) -> Boolean = { aId, sAt ->
                                        dao.findByAlarmId(aId).any {
                                            com.sysadmindoc.alarmclock.data.local.entity.DirectBootOccurrenceReceipt
                                                .matchesQuickReceiptForEpoch(it, aId, sAt, currentRestoreEpoch)
                                        }
                                    }
                                    quickFn
                                } else {
                                    { aId, sAt ->
                                        dao.findByAlarmId(aId).any { it.triggerTime == sAt }
                                    }
                                }
                                checker
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                throw e
                            } catch (_: Throwable) { null }

                            val quickClaimObservedOrUncertain = bridgeActive &&
                                isQuickIntent &&
                                scheduledAt > 0L &&
                                com.sysadmindoc.alarmclock.directboot.DirectBootLegacyClaimStore
                                    .inspectQuickClaimOutputStatus(
                                        if (context.isDeviceProtectedStorage) context else context.createDeviceProtectedStorageContext(),
                                        alarmId,
                                        scheduledAt
                                    ) != com.sysadmindoc.alarmclock.directboot.QuickClaimOutputStatus.NONE_OR_PRE_OUTPUT

                            val quickAlreadyDeliveredInCe = bridgeActive &&
                                isQuickIntent &&
                                scheduledAt > 0L &&
                                ((roomChecker?.invoke(alarmId, scheduledAt) == true) || quickClaimObservedOrUncertain)

                            if (quickAlreadyDeliveredInCe) {
                                Log.w("AlarmReceiver", "Rejecting Quick fallback for alarm $alarmId @ $scheduledAt: CE QUICK_DELIVERED receipt already exists")
                                if (occKey != null && claimNonce != null) {
                                    abortHandled = true
                                    val aborted = gate.abortClaim(
                                        context,
                                        occKey,
                                        claimNonce,
                                        com.sysadmindoc.alarmclock.directboot.LegacyTerminalOutcome.DUPLICATE_ABORTED
                                    )
                                    if (aborted) {
                                        com.sysadmindoc.alarmclock.directboot.DirectBootLegacyClaimStore.retireCompletedLegacyClaim(deContext, occKey)
                                    } else {
                                        Log.e("AlarmReceiver", "abortClaim failed after CE Quick receipt rejection for alarm $alarmId")
                                    }
                                } else if (unlockedOccKey != null && unlockedClaimNonce != null) {
                                    abortHandled = true
                                    com.sysadmindoc.alarmclock.directboot.DirectBootLegacyClaimStore.abortAndRetireUnlockedClaim(
                                        deContext,
                                        unlockedOccKey,
                                        unlockedClaimNonce,
                                        com.sysadmindoc.alarmclock.directboot.LegacyTerminalOutcome.DUPLICATE_ABORTED
                                    )
                                }
                                if (issueToken.isNotBlank()) {
                                    issuedDao.releaseFallbackLeaseOnFailure(issueToken, leaseToken, System.currentTimeMillis())
                                }
                                incidents += ReceiverAlarmIncident(
                                    alarmId = alarmId,
                                    fireId = fireId,
                                    scheduledAt = scheduledAt,
                                    type = AlarmIncidentEvent.TYPE_NOTIFICATION,
                                    status = AlarmIncidentEvent.STATUS_SKIPPED,
                                    reasonCode = "FALLBACK_REJECTED_DIRECT_BOOT_RECEIPT",
                                    source = "AlarmReceiver"
                                )
                            } else {
                            val fallbackPosted = try {
                                com.sysadmindoc.alarmclock.service.AlarmFullScreenFallback.post(
                                    context = context,
                                    alarmId = alarmId,
                                    scheduledAt = scheduledAt,
                                    fireId = fireId,
                                    hideLabel = hideLabel,
                                    claimNonce = claimNonce,
                                    refireCount = 0,
                                    roomReceiptChecker = roomChecker,
                                    authorityGate = if (gate.isEnabled) gate else null
                                )
                            } catch (e: Exception) {
                                Log.e("AlarmReceiver", "AlarmFullScreenFallback.post threw exception for alarm $alarmId", e)
                                false
                            }

                            if (fallbackPosted) {
                                abortHandled = true
                                if (unlockedOccKey != null && unlockedClaimNonce != null) {
                                    com.sysadmindoc.alarmclock.directboot.DirectBootLegacyClaimStore.transitionUnlockedClaim(
                                        context = deContext,
                                        key = unlockedOccKey,
                                        expectedFrom = com.sysadmindoc.alarmclock.directboot.LegacyClaimState.START_REQUESTED,
                                        toState = com.sysadmindoc.alarmclock.directboot.LegacyClaimState.OUTPUT_OBSERVED,
                                        expectedNonce = unlockedClaimNonce,
                                        newNonce = unlockedClaimNonce,
                                        processSessionToken = gate.processSessionToken,
                                        bootCount = gate.resolveBootCount(context) ?: 0L
                                    )
                                }
                                val ackSuccess = if (issueToken.isNotBlank()) {
                                    issuedDao.acknowledgeFallbackPosted(issueToken, leaseToken, System.currentTimeMillis()) == 1
                                } else {
                                    true
                                }

                                if (ackSuccess) {
                                    incidents += ReceiverAlarmIncident(
                                        alarmId = alarmId,
                                        fireId = fireId,
                                        scheduledAt = scheduledAt,
                                        type = AlarmIncidentEvent.TYPE_NOTIFICATION,
                                        status = AlarmIncidentEvent.STATUS_SUCCEEDED,
                                        reasonCode = "ALARM_NOTIFICATION_POSTED",
                                        source = "AlarmReceiver"
                                    )
                                } else {
                                    Log.w("AlarmReceiver", "Fallback ACK rejected for alarm $alarmId (token '$issueToken')")
                                    incidents += ReceiverAlarmIncident(
                                        alarmId = alarmId,
                                        fireId = fireId,
                                        scheduledAt = scheduledAt,
                                        type = AlarmIncidentEvent.TYPE_NOTIFICATION,
                                        status = AlarmIncidentEvent.STATUS_FAILED,
                                        reasonCode = "FALLBACK_ACK_REJECTED",
                                        source = "AlarmReceiver"
                                    )
                                }
                            } else {
                                val abortSucceeded = if (occKey != null && claimNonce != null) {
                                    abortHandled = true
                                    val aborted = gate.abortClaim(context, occKey, claimNonce, com.sysadmindoc.alarmclock.directboot.LegacyTerminalOutcome.REJECTED_NO_OUTPUT)
                                    if (aborted) {
                                        com.sysadmindoc.alarmclock.directboot.DirectBootLegacyClaimStore.retireCompletedLegacyClaim(deContext, occKey)
                                    }
                                    aborted
                                } else if (unlockedOccKey != null && unlockedClaimNonce != null) {
                                    abortHandled = true
                                    com.sysadmindoc.alarmclock.directboot.DirectBootLegacyClaimStore.abortAndRetireUnlockedClaim(
                                        deContext,
                                        unlockedOccKey,
                                        unlockedClaimNonce,
                                        com.sysadmindoc.alarmclock.directboot.LegacyTerminalOutcome.REJECTED_NO_OUTPUT
                                    )
                                } else {
                                    abortHandled = true
                                    true
                                }

                                if (abortSucceeded) {
                                    if (issueToken.isNotBlank()) {
                                        issuedDao.releaseFallbackLeaseOnFailure(issueToken, leaseToken, System.currentTimeMillis())
                                    }
                                } else {
                                    Log.e("AlarmReceiver", "abortClaim failed after fallback failure for alarm $alarmId; preserving fail-closed state")
                                    incidents += ReceiverAlarmIncident(
                                        alarmId = alarmId,
                                        fireId = fireId,
                                        scheduledAt = scheduledAt,
                                        type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                                        status = AlarmIncidentEvent.STATUS_FAILED,
                                        reasonCode = "AUTHORITY_ABORT_CLAIM_FAILED",
                                        source = "AlarmReceiver"
                                    )
                                }

                                incidents += ReceiverAlarmIncident(
                                    alarmId = alarmId,
                                    fireId = fireId,
                                    scheduledAt = scheduledAt,
                                    type = AlarmIncidentEvent.TYPE_NOTIFICATION,
                                    status = AlarmIncidentEvent.STATUS_FAILED,
                                    reasonCode = "FALLBACK_NOTIFICATION_FAILED",
                                    source = "AlarmReceiver"
                                )
                            }
                            }
                        } else {
                            Log.w("AlarmReceiver", "Skipping fallback for alarm $alarmId: fallback lease claim rejected (token '$issueToken')")
                            if (occKey != null && claimNonce != null) {
                                abortHandled = true
                                val aborted = gate.abortClaim(context, occKey, claimNonce, com.sysadmindoc.alarmclock.directboot.LegacyTerminalOutcome.REJECTED_NO_OUTPUT)
                                if (aborted) {
                                    com.sysadmindoc.alarmclock.directboot.DirectBootLegacyClaimStore.retireCompletedLegacyClaim(deContext, occKey)
                                } else {
                                    Log.e("AlarmReceiver", "abortClaim failed after lease rejection for alarm $alarmId; preserving fail-closed state")
                                    incidents += ReceiverAlarmIncident(
                                        alarmId = alarmId,
                                        fireId = fireId,
                                        scheduledAt = scheduledAt,
                                        type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                                        status = AlarmIncidentEvent.STATUS_FAILED,
                                        reasonCode = "AUTHORITY_ABORT_CLAIM_FAILED",
                                        source = "AlarmReceiver"
                                    )
                                }
                            } else if (unlockedOccKey != null && unlockedClaimNonce != null) {
                                abortHandled = true
                                com.sysadmindoc.alarmclock.directboot.DirectBootLegacyClaimStore.abortAndRetireUnlockedClaim(
                                    deContext,
                                    unlockedOccKey,
                                    unlockedClaimNonce,
                                    com.sysadmindoc.alarmclock.directboot.LegacyTerminalOutcome.REJECTED_NO_OUTPUT
                                )
                            }
                        }
                    } else {
                        Log.w("AlarmReceiver", "Skipping fallback for alarm $alarmId: stale, disabled or duplicate occurrence (token '$issueToken')")
                        if (occKey != null && claimNonce != null) {
                            abortHandled = true
                            val aborted = gate.abortClaim(context, occKey, claimNonce, com.sysadmindoc.alarmclock.directboot.LegacyTerminalOutcome.REJECTED_NO_OUTPUT)
                            if (aborted) {
                                com.sysadmindoc.alarmclock.directboot.DirectBootLegacyClaimStore.retireCompletedLegacyClaim(deContext, occKey)
                            } else {
                                Log.e("AlarmReceiver", "abortClaim failed after occurrence admission rejection for alarm $alarmId; preserving fail-closed state")
                                incidents += ReceiverAlarmIncident(
                                    alarmId = alarmId,
                                    fireId = fireId,
                                    scheduledAt = scheduledAt,
                                    type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                                    status = AlarmIncidentEvent.STATUS_FAILED,
                                    reasonCode = "AUTHORITY_ABORT_CLAIM_FAILED",
                                    source = "AlarmReceiver"
                                )
                            }
                        } else if (unlockedOccKey != null && unlockedClaimNonce != null) {
                            abortHandled = true
                            com.sysadmindoc.alarmclock.directboot.DirectBootLegacyClaimStore.abortAndRetireUnlockedClaim(
                                deContext,
                                unlockedOccKey,
                                unlockedClaimNonce,
                                com.sysadmindoc.alarmclock.directboot.LegacyTerminalOutcome.REJECTED_NO_OUTPUT
                            )
                        }
                    }
                    }

                    // Record all incidents directly using suspend repository API before pending.finish()
                    incidents.forEach { event ->
                        incidentRepo.record(
                            alarmId = event.alarmId,
                            fireId = event.fireId.ifBlank {
                                AlarmIncidentEvent.fireIdFor(event.alarmId, event.scheduledAt)
                            },
                            scheduledAt = event.scheduledAt,
                            type = event.type,
                            status = event.status,
                            reasonCode = event.reasonCode,
                            source = event.source
                        )
                    }
                    runCatching { testOnIncidentRecordedCompletion?.invoke(incidents) }
                } catch (fallbackError: Exception) {
                    Log.e("AlarmReceiver", "Asynchronous fallback recovery failed for alarm $alarmId", fallbackError)
                    if (!abortHandled && occKey != null && claimNonce != null) {
                        val aborted = gate.abortClaim(context, occKey, claimNonce, com.sysadmindoc.alarmclock.directboot.LegacyTerminalOutcome.REJECTED_NO_OUTPUT)
                        if (aborted) {
                            com.sysadmindoc.alarmclock.directboot.DirectBootLegacyClaimStore.retireCompletedLegacyClaim(deContext, occKey)
                        } else {
                            Log.e("AlarmReceiver", "abortClaim failed in fallback error handler for alarm $alarmId; preserving fail-closed state")
                            incidents += ReceiverAlarmIncident(
                                alarmId = alarmId,
                                fireId = fireId,
                                scheduledAt = scheduledAt,
                                type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                                status = AlarmIncidentEvent.STATUS_FAILED,
                                reasonCode = "AUTHORITY_ABORT_CLAIM_FAILED",
                                source = "AlarmReceiver"
                            )
                        }
                    } else if (!abortHandled && unlockedOccKey != null && unlockedClaimNonce != null) {
                        com.sysadmindoc.alarmclock.directboot.DirectBootLegacyClaimStore.abortAndRetireUnlockedClaim(
                            deContext,
                            unlockedOccKey,
                            unlockedClaimNonce,
                            com.sysadmindoc.alarmclock.directboot.LegacyTerminalOutcome.REJECTED_NO_OUTPUT
                        )
                    }
                    resolvedIncidentRepo?.let { repo ->
                        runCatching {
                            incidents.forEach { event ->
                                repo.record(
                                    alarmId = event.alarmId,
                                    fireId = event.fireId.ifBlank {
                                        AlarmIncidentEvent.fireIdFor(event.alarmId, event.scheduledAt)
                                    },
                                    scheduledAt = event.scheduledAt,
                                    type = event.type,
                                    status = event.status,
                                    reasonCode = event.reasonCode,
                                    source = event.source
                                )
                            }
                            testOnIncidentRecordedCompletion?.invoke(incidents)
                        }
                    }
                } finally {
                    AlarmDeliveryWakeLock.release(deliveryWakeLock)
                    pending?.finish()
                }
            }
        } finally {
            if (!serviceStartSucceeded) {
                AlarmDeliveryWakeLock.release(deliveryWakeLock)
            }
        }
    }

    companion object {
        @Suppress("VisibleForTesting")
        @android.annotation.SuppressLint("VisibleForTests")
        internal fun isCanonicalBridgeActive(context: Context): Boolean {
            testCanonicalBridgeAuthorityOverride?.let { return it.isBridgeActive() }
            val appContext = context.applicationContext
            (appContext as? com.sysadmindoc.alarmclock.AlarmClockApp)
                ?.testCanonicalBridgeAuthorityOverride
                ?.let { return it.isBridgeActive() }
            return runCatching {
                EntryPointAccessors.fromApplication(
                    appContext,
                    com.sysadmindoc.alarmclock.di.CanonicalSessionEntryPoint::class.java
                ).sessionRuntimeBridgeAuthority().isBridgeActive()
            }.getOrDefault(false)
        }

        @org.jetbrains.annotations.VisibleForTesting
        @JvmOverloads
        internal fun claimLegacyDelivery(
            context: Context,
            alarmId: Long,
            scheduledAt: Long,
            kind: String = com.sysadmindoc.alarmclock.directboot.DirectBootDeliveryRecord.KIND_NORMAL,
            restoreEpoch: Long = 0L
        ): Boolean {
            if (alarmId <= 0L || scheduledAt <= 0L) return false
            val deContext = if (context.isDeviceProtectedStorage) context else context.createDeviceProtectedStorageContext()
            return try {
                val record = if (kind == com.sysadmindoc.alarmclock.directboot.DirectBootDeliveryRecord.KIND_QUICK) {
                    com.sysadmindoc.alarmclock.directboot.DirectBootDeliveryRecord.createQuick(
                        alarmId = alarmId,
                        triggerTime = scheduledAt,
                        deliveredAt = System.currentTimeMillis(),
                        provenance = com.sysadmindoc.alarmclock.directboot.DirectBootDeliveryRecord.PROVENANCE_LEGACY_DELIVERY,
                        restoreEpoch = restoreEpoch
                    )
                } else {
                    com.sysadmindoc.alarmclock.directboot.DirectBootDeliveryRecord.createNormal(
                        alarmId = alarmId,
                        triggerTime = scheduledAt,
                        deliveredAt = System.currentTimeMillis(),
                        generation = 1,
                        instanceToken = "legacy_claim_$alarmId",
                        provenance = com.sysadmindoc.alarmclock.directboot.DirectBootDeliveryRecord.PROVENANCE_LEGACY_DELIVERY,
                        restoreEpoch = 1L
                    )
                }
                val res = com.sysadmindoc.alarmclock.directboot.DirectBootDeliveryLedger.appendRecord(deContext, record)
                res is com.sysadmindoc.alarmclock.directboot.DeliveryAppendResult.Appended
            } catch (_: Exception) {
                false
            }
        }

        @org.jetbrains.annotations.VisibleForTesting
        @JvmOverloads
        internal fun isOccurrenceDeliveredByDirectBoot(
            context: Context,
            alarmId: Long,
            scheduledAt: Long,
            kind: String = com.sysadmindoc.alarmclock.directboot.DirectBootDeliveryRecord.KIND_NORMAL
        ): Boolean {
            val deContext = if (context.isDeviceProtectedStorage) context else context.createDeviceProtectedStorageContext()
            val ceContext = context.applicationContext
            return try {
                val ledgerState = com.sysadmindoc.alarmclock.directboot.DirectBootDeliveryLedger.readUnacknowledgedRecords(deContext)
                if (kind == com.sysadmindoc.alarmclock.directboot.DirectBootDeliveryRecord.KIND_QUICK) {
                    if (scheduledAt > 0L && roomReceiptCheckerSeam?.invoke(alarmId, scheduledAt) == true) {
                        return true
                    }
                    var currentRestoreEpoch: Long? = null
                    if (scheduledAt > 0L && androidx.core.os.UserManagerCompat.isUserUnlocked(context)) {
                        val repo = try {
                            testAlarmRepository ?: EntryPointAccessors.fromApplication(
                                ceContext,
                                com.sysadmindoc.alarmclock.AlarmClockApp.AppEntryPoint::class.java
                            ).alarmRepository()
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (_: Throwable) {
                            null
                        }
                        if (repo != null) {
                            currentRestoreEpoch = try {
                                kotlinx.coroutines.runBlocking {
                                    repo.database.scheduleAuthorityDao().getMetaById(1)?.restoreEpoch
                                }
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                throw e
                            } catch (_: Throwable) {
                                null
                            }
                            val hasCeQuickReceipt = try {
                                val dao = repo.database.directBootOccurrenceReceiptDao()
                                dao.findByAlarmId(alarmId).any {
                                    com.sysadmindoc.alarmclock.data.local.entity.DirectBootOccurrenceReceipt
                                        .matchesQuickReceiptForEpoch(it, alarmId, scheduledAt, currentRestoreEpoch)
                                }
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                throw e
                            } catch (_: Throwable) {
                                false
                            }
                            if (hasCeQuickReceipt) {
                                return true
                            }
                        }
                    }
                    if (scheduledAt > 0L &&
                        com.sysadmindoc.alarmclock.directboot.DirectBootLegacyClaimStore.inspectQuickClaimOutputStatus(
                            deContext,
                            alarmId,
                            scheduledAt
                        ) != com.sysadmindoc.alarmclock.directboot.QuickClaimOutputStatus.NONE_OR_PRE_OUTPUT
                    ) {
                        return true
                    }
                    return when (ledgerState) {
                        is com.sysadmindoc.alarmclock.directboot.LedgerStorageState.Corrupt,
                        is com.sysadmindoc.alarmclock.directboot.LedgerStorageState.UnsupportedSchema -> true
                        is com.sysadmindoc.alarmclock.directboot.LedgerStorageState.ValidWithRecords -> {
                            scheduledAt > 0L && ledgerState.records.any {
                                it.kind == com.sysadmindoc.alarmclock.directboot.DirectBootDeliveryRecord.KIND_QUICK &&
                                    it.alarmId == alarmId &&
                                    it.triggerTime == scheduledAt &&
                                    it.generation == 0 &&
                                    it.instanceToken.isEmpty() &&
                                    it.provenance != com.sysadmindoc.alarmclock.directboot.DirectBootDeliveryRecord.PROVENANCE_LEGACY_DELIVERY &&
                                    com.sysadmindoc.alarmclock.directboot.DirectBootDeliveryRecord.isValidQuickRecordId(
                                        recordId = it.recordId,
                                        alarmId = alarmId,
                                        triggerTime = scheduledAt,
                                        restoreEpoch = it.restoreEpoch,
                                        schemaVersion = it.schemaVersion,
                                        allowLegacyRead = true
                                    ) &&
                                    com.sysadmindoc.alarmclock.data.local.entity.DirectBootOccurrenceReceipt
                                        .isQuickEpochCompatible(it.restoreEpoch, currentRestoreEpoch)
                            }
                        }
                        is com.sysadmindoc.alarmclock.directboot.LedgerStorageState.Absent,
                        is com.sysadmindoc.alarmclock.directboot.LedgerStorageState.ValidEmpty -> false
                    }
                }

                val inLedger = when (ledgerState) {
                    is com.sysadmindoc.alarmclock.directboot.LedgerStorageState.Corrupt,
                    is com.sysadmindoc.alarmclock.directboot.LedgerStorageState.UnsupportedSchema -> true
                    is com.sysadmindoc.alarmclock.directboot.LedgerStorageState.ValidWithRecords ->
                        ledgerState.records.any {
                            it.kind == com.sysadmindoc.alarmclock.directboot.DirectBootDeliveryRecord.KIND_NORMAL &&
                                it.alarmId == alarmId &&
                                (scheduledAt <= 0L || it.triggerTime == scheduledAt)
                        }
                    is com.sysadmindoc.alarmclock.directboot.LedgerStorageState.Absent,
                    is com.sysadmindoc.alarmclock.directboot.LedgerStorageState.ValidEmpty -> false
                }

                if (inLedger) return true

                val ceState = com.sysadmindoc.alarmclock.directboot.DirectBootCeTakeoverStore.inspectStorageState(ceContext)
                if (ceState is com.sysadmindoc.alarmclock.directboot.CeTakeoverStorageState.ValidWithRecords) {
                    ceState.records.any { it.alarmId == alarmId && (scheduledAt <= 0L || it.triggerTime == scheduledAt) }
                } else false
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                kind == com.sysadmindoc.alarmclock.directboot.DirectBootDeliveryRecord.KIND_QUICK
            }
        }
    }
}
