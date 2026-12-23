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

@org.jetbrains.annotations.VisibleForTesting
internal var testWakeCheckRefireServiceStarter: ((Intent) -> Unit)? = null

@org.jetbrains.annotations.VisibleForTesting
internal var testWakeCheckRefireBridgeProvider: (() -> com.sysadmindoc.alarmclock.domain.session.AlarmSessionRuntimeBridge?)? = null

@org.jetbrains.annotations.VisibleForTesting
internal var testWakeCheckRefirePreferencesManager: com.sysadmindoc.alarmclock.data.preferences.PreferencesManager? = null

@org.jetbrains.annotations.VisibleForTesting
internal var testLegacyWakeCheckRefireServiceStarter: ((Intent) -> Unit)? = null

@org.jetbrains.annotations.VisibleForTesting
internal var testLegacyWakeCheckRefirePreferencesManager: com.sysadmindoc.alarmclock.data.preferences.PreferencesManager? = null

@org.jetbrains.annotations.VisibleForTesting
internal var testLegacyWakeConfirmNowMillisProvider: (() -> Long)? = null

/**
 * Receives the alarm broadcast from AlarmManager and starts the foreground
 * AlarmService, which handles audio playback, vibration, and launching the
 * full-screen dismiss/snooze UI.
 */
class AlarmReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == AlarmService.ACTION_WAKE_CHECK_REFIRE) {
            handleWakeCheckRefire(context, intent)
            return
        }
        if (intent.action == AlarmService.ACTION_LEGACY_WAKE_CHECK_REFIRE) {
            handleLegacyWakeCheckRefire(context, intent)
            return
        }
        if (intent.action == AlarmService.ACTION_LEGACY_WAKE_CONFIRM_START) {
            handleLegacyWakeConfirmStart(context, intent)
            return
        }
        if (intent.action == AlarmService.ACTION_LEGACY_WAKE_CONFIRM_TIMEOUT) {
            handleLegacyWakeConfirmTimeout(context, intent)
            return
        }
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
        val incomingOwnerInstanceToken = intent.getStringExtra(
            com.sysadmindoc.alarmclock.domain.OwnerWorkIdentity.EXTRA_OWNER_INSTANCE_TOKEN
        )
        val incomingOwnerScheduleRevision = intent.getLongExtra(
            com.sysadmindoc.alarmclock.domain.OwnerWorkIdentity.EXTRA_OWNER_SCHEDULE_REVISION,
            0L
        )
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
            issueToken = incomingIssueToken,
            ownerInstanceToken = incomingOwnerInstanceToken,
            ownerScheduleRevision = incomingOwnerScheduleRevision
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

    private suspend fun flushLegacyReceiverIncidents(
        context: Context,
        incidentRepo: com.sysadmindoc.alarmclock.data.repository.AlarmIncidentRepository?,
        events: List<ReceiverAlarmIncident>
    ) {
        if (events.isNotEmpty()) {
            if (incidentRepo != null) {
                runCatching {
                    events.forEach { event ->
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
                }
            } else {
                runCatching { recordAlarmIncidentsDirect(context, events) }
            }
        }
        runCatching { testOnIncidentRecordedCompletion?.invoke(events) }
    }

    private fun handleLegacyWakeConfirmStart(context: Context, intent: Intent) {
        val alarmId = intent.getLongExtra(AlarmScheduler.EXTRA_ALARM_ID, -1L)
        val scheduledAt = intent.getLongExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, -1L)
        val rawFireId = intent.getStringExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID).orEmpty().trim()
        val effectiveFireId = rawFireId.ifBlank {
            if (alarmId > 0L && scheduledAt > 0L) AlarmIncidentEvent.fireIdFor(alarmId, scheduledAt) else ""
        }
        val refireCount = intent.getIntExtra(AlarmService.EXTRA_WAKE_CONFIRM_REFIRE_COUNT, -1)
        val stepToken = intent.getStringExtra(com.sysadmindoc.alarmclock.worker.WakeConfirmWorker.KEY_STEP_TOKEN).orEmpty()
        val hasExpectedGenerationExtra = intent.hasExtra(AlarmScheduler.EXTRA_EXPECTED_GENERATION)
        val incomingExpectedGeneration = intent.getIntExtra(AlarmScheduler.EXTRA_EXPECTED_GENERATION, 0)
        val hasRestoreEpochExtra = intent.hasExtra(AlarmScheduler.EXTRA_RESTORE_EPOCH)
        val incomingRestoreEpoch = intent.getLongExtra(AlarmScheduler.EXTRA_RESTORE_EPOCH, 0L)

        val deliveryWakeLock = AlarmDeliveryWakeLock.acquire(context)
        val pending = try { goAsync() } catch (_: Exception) { null }
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO).launch {
            val incidents = mutableListOf<ReceiverAlarmIncident>()
            var resolvedIncidentRepo: com.sysadmindoc.alarmclock.data.repository.AlarmIncidentRepository? = null
            try {
                val appContext = context.applicationContext
                val entryPoint = try {
                    EntryPointAccessors.fromApplication(
                        appContext,
                        com.sysadmindoc.alarmclock.AlarmClockApp.AppEntryPoint::class.java
                    )
                } catch (_: Throwable) { null }
                val alarmRepo = testAlarmRepository ?: entryPoint?.alarmRepository()
                val incidentRepo = testIncidentRepository ?: entryPoint?.alarmIncidentRepository()
                val prefs = testLegacyWakeCheckRefirePreferencesManager ?: entryPoint?.preferencesManager()
                resolvedIncidentRepo = incidentRepo

                if (alarmId <= 0L ||
                    scheduledAt <= 0L ||
                    refireCount !in 0..com.sysadmindoc.alarmclock.worker.WakeConfirmWorker.MAX_REFIRES
                ) {
                    incidents += ReceiverAlarmIncident(
                        alarmId = alarmId.coerceAtLeast(0L),
                        fireId = effectiveFireId,
                        scheduledAt = scheduledAt.coerceAtLeast(0L),
                        type = AlarmIncidentEvent.TYPE_WAKE_CONFIRM,
                        status = AlarmIncidentEvent.STATUS_FAILED,
                        reasonCode = "INVALID_LEGACY_WAKE_CONFIRM_START_REJECTED",
                        source = "AlarmReceiver"
                    )
                    return@launch
                }

                if (isCanonicalBridgeActive(context)) {
                    incidents += ReceiverAlarmIncident(
                        alarmId = alarmId,
                        fireId = effectiveFireId,
                        scheduledAt = scheduledAt,
                        type = AlarmIncidentEvent.TYPE_WAKE_CONFIRM,
                        status = AlarmIncidentEvent.STATUS_FAILED,
                        reasonCode = "LEGACY_WAKE_CONFIRM_START_BRIDGE_ACTIVE",
                        source = "AlarmReceiver"
                    )
                    return@launch
                }

                incidents += ReceiverAlarmIncident(
                    alarmId = alarmId,
                    fireId = effectiveFireId,
                    scheduledAt = scheduledAt,
                    type = AlarmIncidentEvent.TYPE_BROADCAST,
                    status = AlarmIncidentEvent.STATUS_RECEIVED,
                    reasonCode = "LEGACY_WAKE_CONFIRM_START_ALARM_DELIVERED",
                    source = "AlarmReceiver"
                )

                val alarm = try {
                    alarmRepo?.getById(alarmId)?.sanitized()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    null
                }
                if (alarm == null) {
                    com.sysadmindoc.alarmclock.worker.WakeConfirmOccurrenceStore.cancelOccurrenceWithReason(
                        context = context,
                        alarmId = alarmId,
                        scheduledAt = scheduledAt,
                        reasonCode = "WAKE_CONFIRM_ALARM_ROW_MISSING"
                    )
                    incidents += ReceiverAlarmIncident(
                        alarmId = alarmId,
                        fireId = effectiveFireId,
                        scheduledAt = scheduledAt,
                        type = AlarmIncidentEvent.TYPE_WAKE_CONFIRM,
                        status = AlarmIncidentEvent.STATUS_SKIPPED,
                        reasonCode = "WAKE_CONFIRM_ALARM_ROW_MISSING",
                        source = "AlarmReceiver"
                    )
                    return@launch
                }

                val isOneShot = !alarm.isRecurringSchedule
                if (!alarm.isEnabled && !isOneShot) {
                    com.sysadmindoc.alarmclock.worker.WakeConfirmOccurrenceStore.cancelOccurrenceWithReason(
                        context = context,
                        alarmId = alarmId,
                        scheduledAt = scheduledAt,
                        reasonCode = "WAKE_CONFIRM_ALARM_DISABLED"
                    )
                    incidents += ReceiverAlarmIncident(
                        alarmId = alarmId,
                        fireId = effectiveFireId,
                        scheduledAt = scheduledAt,
                        type = AlarmIncidentEvent.TYPE_WAKE_CONFIRM,
                        status = AlarmIncidentEvent.STATUS_SKIPPED,
                        reasonCode = "WAKE_CONFIRM_ALARM_DISABLED",
                        source = "AlarmReceiver"
                    )
                    return@launch
                }

                if (!alarm.wakeConfirmEnabled) {
                    com.sysadmindoc.alarmclock.worker.WakeConfirmOccurrenceStore.cancelOccurrenceWithReason(
                        context = context,
                        alarmId = alarmId,
                        scheduledAt = scheduledAt,
                        reasonCode = "WAKE_CONFIRM_DISABLED"
                    )
                    incidents += ReceiverAlarmIncident(
                        alarmId = alarmId,
                        fireId = effectiveFireId,
                        scheduledAt = scheduledAt,
                        type = AlarmIncidentEvent.TYPE_WAKE_CONFIRM,
                        status = AlarmIncidentEvent.STATUS_SKIPPED,
                        reasonCode = "WAKE_CONFIRM_DISABLED",
                        source = "AlarmReceiver"
                    )
                    return@launch
                }

                val epochResult = com.sysadmindoc.alarmclock.worker.WakeConfirmOccurrenceStore
                    .readRestoreEpoch(alarmRepo?.database)
                val metaEpoch = (epochResult as? com.sysadmindoc.alarmclock.worker.WakeConfirmOccurrenceStore.RestoreEpochReadResult.Present)?.epoch ?: 0L
                val staleGeneration = hasExpectedGenerationExtra &&
                    incomingExpectedGeneration > 0 &&
                    !alarm.isQuickAlarm &&
                    alarm.generation != incomingExpectedGeneration
                val staleEpoch = hasRestoreEpochExtra &&
                    incomingRestoreEpoch > 0L &&
                    epochResult is com.sysadmindoc.alarmclock.worker.WakeConfirmOccurrenceStore.RestoreEpochReadResult.Present &&
                    incomingRestoreEpoch != metaEpoch
                if (staleGeneration || staleEpoch) {
                    incidents += ReceiverAlarmIncident(
                        alarmId = alarmId,
                        fireId = effectiveFireId,
                        scheduledAt = scheduledAt,
                        type = AlarmIncidentEvent.TYPE_WAKE_CONFIRM,
                        status = AlarmIncidentEvent.STATUS_SKIPPED,
                        reasonCode = "LEGACY_WAKE_CONFIRM_START_STALE_REJECTED",
                        source = "AlarmReceiver"
                    )
                    return@launch
                }

                val roomDismissChecker: suspend () -> Boolean = {
                    val db = alarmRepo?.database
                    if (db == null) {
                        false
                    } else {
                        val eventCount = db.alarmEventDao().countDismissedByOccurrence(alarmId, scheduledAt)
                        val incidentCount = db.alarmIncidentEventDao().countDismissedIncidentsByOccurrence(alarmId, scheduledAt)
                        eventCount > 0 || incidentCount > 0
                    }
                }
                when (
                    com.sysadmindoc.alarmclock.worker.WakeConfirmOccurrenceStore.checkAndMigrateConfirmation(
                        context = context,
                        alarmId = alarmId,
                        scheduledAt = scheduledAt,
                        roomDismissChecker = roomDismissChecker
                    )
                ) {
                    is com.sysadmindoc.alarmclock.worker.WakeConfirmOccurrenceStore.ConfirmationStatus.Confirmed -> {
                        incidents += ReceiverAlarmIncident(
                            alarmId = alarmId,
                            fireId = effectiveFireId,
                            scheduledAt = scheduledAt,
                            type = AlarmIncidentEvent.TYPE_WAKE_CONFIRM,
                            status = AlarmIncidentEvent.STATUS_SUCCEEDED,
                            reasonCode = "WAKE_CONFIRM_CONFIRMED",
                            source = "AlarmReceiver"
                        )
                        return@launch
                    }
                    is com.sysadmindoc.alarmclock.worker.WakeConfirmOccurrenceStore.ConfirmationStatus.StorageUnverifiable -> {
                        incidents += ReceiverAlarmIncident(
                            alarmId = alarmId,
                            fireId = effectiveFireId,
                            scheduledAt = scheduledAt,
                            type = AlarmIncidentEvent.TYPE_WAKE_CONFIRM,
                            status = AlarmIncidentEvent.STATUS_FAILED,
                            reasonCode = "WAKE_CONFIRM_STORAGE_UNVERIFIABLE",
                            source = "AlarmReceiver"
                        )
                        return@launch
                    }
                    is com.sysadmindoc.alarmclock.worker.WakeConfirmOccurrenceStore.ConfirmationStatus.Unconfirmed -> Unit
                }

                if (!AlarmScheduler.canScheduleExactAlarms(context)) {
                    incidents += ReceiverAlarmIncident(
                        alarmId = alarmId,
                        fireId = effectiveFireId,
                        scheduledAt = scheduledAt,
                        type = AlarmIncidentEvent.TYPE_SCHEDULE,
                        status = AlarmIncidentEvent.STATUS_FAILED,
                        reasonCode = "WAKE_CONFIRM_TIMEOUT_EXACT_ALARM_PERMISSION_DENIED",
                        source = "AlarmReceiver"
                    )
                    return@launch
                }

                val nowMs = testLegacyWakeConfirmNowMillisProvider?.invoke() ?: System.currentTimeMillis()
                val deadlineMillis = nowMs +
                    com.sysadmindoc.alarmclock.worker.WakeConfirmWorker.CONFIRM_WAIT_SECONDS * 1_000L
                val claimResult = com.sysadmindoc.alarmclock.worker.WakeConfirmOccurrenceStore
                    .tryClaimLegacyPromptActivation(
                        context = context,
                        alarmId = alarmId,
                        scheduledAt = scheduledAt,
                        refireCount = refireCount,
                        workerOrBroadcastStepToken = stepToken,
                        incomingFireId = effectiveFireId,
                        incomingExpectedGeneration = if (hasExpectedGenerationExtra) incomingExpectedGeneration else -1,
                        incomingRestoreEpoch = if (hasRestoreEpochExtra) incomingRestoreEpoch else -1L,
                        deadlineMillis = deadlineMillis,
                        nowMillis = nowMs
                    )
                if (claimResult is com.sysadmindoc.alarmclock.worker.WakeConfirmOccurrenceStore.LegacyPromptActivationClaimResult.Rejected) {
                    incidents += ReceiverAlarmIncident(
                        alarmId = alarmId,
                        fireId = effectiveFireId,
                        scheduledAt = scheduledAt,
                        type = AlarmIncidentEvent.TYPE_WAKE_CONFIRM,
                        status = AlarmIncidentEvent.STATUS_SKIPPED,
                        reasonCode = if (claimResult.isDuplicate) {
                            "LEGACY_WAKE_CONFIRM_START_DUPLICATE_IGNORED"
                        } else {
                            "LEGACY_WAKE_CONFIRM_START_STALE_REJECTED"
                        },
                        source = "AlarmReceiver"
                    )
                    return@launch
                }

                val claimedRecord = (claimResult as com.sysadmindoc.alarmclock.worker.WakeConfirmOccurrenceStore.LegacyPromptActivationClaimResult.Claimed).record
                val resolvedFireId = claimedRecord.fireId.ifBlank { effectiveFireId }
                val resolvedExpectedGen = claimedRecord.expectedGeneration.coerceAtLeast(0)
                val resolvedRestoreEpoch = claimedRecord.restoreEpoch.coerceAtLeast(0L)
                val settings = try {
                    prefs?.getCurrentSettings()
                } catch (_: Throwable) {
                    null
                }
                val showAlarmClockIcon = settings?.showAlarmClockIcon ?: false
                val hideLabel = settings?.hideAlarmLabelsOnPublicSurfaces ?: false

                val timeoutScheduled = try {
                    AlarmScheduler.scheduleLegacyWakeConfirmTimeoutExactAlarm(
                        context = appContext,
                        alarmId = alarmId,
                        scheduledAt = scheduledAt,
                        fireId = resolvedFireId,
                        refireCount = refireCount,
                        stepToken = stepToken,
                        triggerAtMs = deadlineMillis,
                        showAlarmClockIcon = showAlarmClockIcon,
                        expectedGeneration = resolvedExpectedGen,
                        restoreEpoch = resolvedRestoreEpoch
                    )
                } catch (_: SecurityException) {
                    incidents += ReceiverAlarmIncident(
                        alarmId = alarmId,
                        fireId = resolvedFireId,
                        scheduledAt = scheduledAt,
                        type = AlarmIncidentEvent.TYPE_SCHEDULE,
                        status = AlarmIncidentEvent.STATUS_FAILED,
                        reasonCode = "WAKE_CONFIRM_TIMEOUT_EXACT_ALARM_PERMISSION_DENIED",
                        source = "AlarmReceiver"
                    )
                    return@launch
                } catch (e: Exception) {
                    incidents += ReceiverAlarmIncident(
                        alarmId = alarmId,
                        fireId = resolvedFireId,
                        scheduledAt = scheduledAt,
                        type = AlarmIncidentEvent.TYPE_SCHEDULE,
                        status = AlarmIncidentEvent.STATUS_FAILED,
                        reasonCode = "WAKE_CONFIRM_TIMEOUT_OS_SCHEDULE_FAILED_${e.javaClass.simpleName}",
                        source = "AlarmReceiver"
                    )
                    return@launch
                }
                if (!timeoutScheduled) {
                    incidents += ReceiverAlarmIncident(
                        alarmId = alarmId,
                        fireId = resolvedFireId,
                        scheduledAt = scheduledAt,
                        type = AlarmIncidentEvent.TYPE_SCHEDULE,
                        status = AlarmIncidentEvent.STATUS_FAILED,
                        reasonCode = "WAKE_CONFIRM_TIMEOUT_EXACT_ALARM_PERMISSION_DENIED",
                        source = "AlarmReceiver"
                    )
                    return@launch
                }

                incidents += ReceiverAlarmIncident(
                    alarmId = alarmId,
                    fireId = resolvedFireId,
                    scheduledAt = scheduledAt,
                    type = AlarmIncidentEvent.TYPE_SCHEDULE,
                    status = AlarmIncidentEvent.STATUS_SUCCEEDED,
                    reasonCode = if (showAlarmClockIcon) {
                        "WAKE_CONFIRM_TIMEOUT_SET_ALARM_CLOCK"
                    } else {
                        "WAKE_CONFIRM_TIMEOUT_SET_EXACT_ALLOW_WHILE_IDLE"
                    },
                    source = "AlarmReceiver"
                )

                com.sysadmindoc.alarmclock.worker.WakeConfirmWorker.ensureChannel(context)
                incidents += ReceiverAlarmIncident(
                    alarmId = alarmId,
                    fireId = resolvedFireId,
                    scheduledAt = scheduledAt,
                    type = AlarmIncidentEvent.TYPE_WAKE_CONFIRM,
                    status = AlarmIncidentEvent.STATUS_REQUESTED,
                    reasonCode = "WAKE_CONFIRM_PROMPT_REQUESTED",
                    source = "AlarmReceiver"
                )
                val promptPosted = com.sysadmindoc.alarmclock.worker.WakeConfirmWorker.postPrompt(
                    context = context,
                    alarmId = alarmId,
                    label = alarm.label,
                    hideLabel = hideLabel,
                    fireId = resolvedFireId,
                    scheduledAt = scheduledAt,
                    refireCount = refireCount,
                    deadlineMillis = deadlineMillis
                )
                if (promptPosted &&
                    (com.sysadmindoc.alarmclock.worker.WakeConfirmOccurrenceStore.isOccurrenceConfirmedInCe(context, alarmId, scheduledAt) ||
                        com.sysadmindoc.alarmclock.worker.WakeConfirmOccurrenceStore.isOccurrenceStaleOrTerminal(context, alarmId, scheduledAt))
                ) {
                    com.sysadmindoc.alarmclock.worker.WakeConfirmWorker.cancelPrompt(context, alarmId, scheduledAt)
                    AlarmScheduler.cancelLegacyWakeConfirmTimeoutExactAlarm(
                        context = appContext,
                        alarmId = alarmId,
                        scheduledAt = scheduledAt,
                        fireId = resolvedFireId,
                        refireCount = refireCount
                    )
                    incidents += ReceiverAlarmIncident(
                        alarmId = alarmId,
                        fireId = resolvedFireId,
                        scheduledAt = scheduledAt,
                        type = AlarmIncidentEvent.TYPE_WAKE_CONFIRM,
                        status = AlarmIncidentEvent.STATUS_SKIPPED,
                        reasonCode = "WAKE_CONFIRM_PROMPT_CANCELLED_RACE",
                        source = "AlarmReceiver"
                    )
                    return@launch
                }
                incidents += ReceiverAlarmIncident(
                    alarmId = alarmId,
                    fireId = resolvedFireId,
                    scheduledAt = scheduledAt,
                    type = AlarmIncidentEvent.TYPE_WAKE_CONFIRM,
                    status = if (promptPosted) AlarmIncidentEvent.STATUS_SUCCEEDED else AlarmIncidentEvent.STATUS_FAILED,
                    reasonCode = if (promptPosted) "WAKE_CONFIRM_PROMPT_POSTED" else "WAKE_CONFIRM_PROMPT_NO_NOTIFICATION_MANAGER",
                    source = "AlarmReceiver"
                )
            } finally {
                flushLegacyReceiverIncidents(context, resolvedIncidentRepo, incidents)
                AlarmDeliveryWakeLock.release(deliveryWakeLock)
                pending?.finish()
            }
        }
    }

    private fun handleLegacyWakeConfirmTimeout(context: Context, intent: Intent) {
        val alarmId = intent.getLongExtra(AlarmScheduler.EXTRA_ALARM_ID, -1L)
        val scheduledAt = intent.getLongExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, -1L)
        val rawFireId = intent.getStringExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID).orEmpty().trim()
        val effectiveFireId = rawFireId.ifBlank {
            if (alarmId > 0L && scheduledAt > 0L) AlarmIncidentEvent.fireIdFor(alarmId, scheduledAt) else ""
        }
        val refireCount = intent.getIntExtra(AlarmService.EXTRA_WAKE_CONFIRM_REFIRE_COUNT, -1)
        val stepToken = intent.getStringExtra(com.sysadmindoc.alarmclock.worker.WakeConfirmWorker.KEY_STEP_TOKEN).orEmpty()
        val hasExpectedGenerationExtra = intent.hasExtra(AlarmScheduler.EXTRA_EXPECTED_GENERATION)
        val incomingExpectedGeneration = intent.getIntExtra(AlarmScheduler.EXTRA_EXPECTED_GENERATION, 0)
        val hasRestoreEpochExtra = intent.hasExtra(AlarmScheduler.EXTRA_RESTORE_EPOCH)
        val incomingRestoreEpoch = intent.getLongExtra(AlarmScheduler.EXTRA_RESTORE_EPOCH, 0L)

        val deliveryWakeLock = AlarmDeliveryWakeLock.acquire(context)
        val pending = try { goAsync() } catch (_: Exception) { null }
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO).launch {
            val incidents = mutableListOf<ReceiverAlarmIncident>()
            var resolvedIncidentRepo: com.sysadmindoc.alarmclock.data.repository.AlarmIncidentRepository? = null
            try {
                val appContext = context.applicationContext
                val entryPoint = try {
                    EntryPointAccessors.fromApplication(
                        appContext,
                        com.sysadmindoc.alarmclock.AlarmClockApp.AppEntryPoint::class.java
                    )
                } catch (_: Throwable) { null }
                val alarmRepo = testAlarmRepository ?: entryPoint?.alarmRepository()
                val incidentRepo = testIncidentRepository ?: entryPoint?.alarmIncidentRepository()
                val prefs = testLegacyWakeCheckRefirePreferencesManager ?: entryPoint?.preferencesManager()
                resolvedIncidentRepo = incidentRepo

                if (alarmId <= 0L ||
                    scheduledAt <= 0L ||
                    refireCount !in 0..com.sysadmindoc.alarmclock.worker.WakeConfirmWorker.MAX_REFIRES
                ) {
                    incidents += ReceiverAlarmIncident(
                        alarmId = alarmId.coerceAtLeast(0L),
                        fireId = effectiveFireId,
                        scheduledAt = scheduledAt.coerceAtLeast(0L),
                        type = AlarmIncidentEvent.TYPE_WAKE_CONFIRM,
                        status = AlarmIncidentEvent.STATUS_FAILED,
                        reasonCode = "INVALID_LEGACY_WAKE_CONFIRM_TIMEOUT_REJECTED",
                        source = "AlarmReceiver"
                    )
                    return@launch
                }

                if (isCanonicalBridgeActive(context)) {
                    incidents += ReceiverAlarmIncident(
                        alarmId = alarmId,
                        fireId = effectiveFireId,
                        scheduledAt = scheduledAt,
                        type = AlarmIncidentEvent.TYPE_WAKE_CONFIRM,
                        status = AlarmIncidentEvent.STATUS_FAILED,
                        reasonCode = "LEGACY_WAKE_CONFIRM_TIMEOUT_BRIDGE_ACTIVE",
                        source = "AlarmReceiver"
                    )
                    return@launch
                }

                incidents += ReceiverAlarmIncident(
                    alarmId = alarmId,
                    fireId = effectiveFireId,
                    scheduledAt = scheduledAt,
                    type = AlarmIncidentEvent.TYPE_BROADCAST,
                    status = AlarmIncidentEvent.STATUS_RECEIVED,
                    reasonCode = "LEGACY_WAKE_CONFIRM_TIMEOUT_ALARM_DELIVERED",
                    source = "AlarmReceiver"
                )

                val roomDismissChecker: suspend () -> Boolean = {
                    val db = alarmRepo?.database
                    if (db == null) {
                        false
                    } else {
                        val eventCount = db.alarmEventDao().countDismissedByOccurrence(alarmId, scheduledAt)
                        val incidentCount = db.alarmIncidentEventDao().countDismissedIncidentsByOccurrence(alarmId, scheduledAt)
                        eventCount > 0 || incidentCount > 0
                    }
                }
                when (
                    com.sysadmindoc.alarmclock.worker.WakeConfirmOccurrenceStore.checkAndMigrateConfirmation(
                        context = context,
                        alarmId = alarmId,
                        scheduledAt = scheduledAt,
                        roomDismissChecker = roomDismissChecker
                    )
                ) {
                    is com.sysadmindoc.alarmclock.worker.WakeConfirmOccurrenceStore.ConfirmationStatus.Confirmed -> {
                        com.sysadmindoc.alarmclock.worker.WakeConfirmWorker.cancelPrompt(context, alarmId, scheduledAt)
                        incidents += ReceiverAlarmIncident(
                            alarmId = alarmId,
                            fireId = effectiveFireId,
                            scheduledAt = scheduledAt,
                            type = AlarmIncidentEvent.TYPE_WAKE_CONFIRM,
                            status = AlarmIncidentEvent.STATUS_SUCCEEDED,
                            reasonCode = "WAKE_CONFIRM_CONFIRMED",
                            source = "AlarmReceiver"
                        )
                        return@launch
                    }
                    is com.sysadmindoc.alarmclock.worker.WakeConfirmOccurrenceStore.ConfirmationStatus.StorageUnverifiable -> {
                        com.sysadmindoc.alarmclock.worker.WakeConfirmWorker.cancelPrompt(context, alarmId, scheduledAt)
                        incidents += ReceiverAlarmIncident(
                            alarmId = alarmId,
                            fireId = effectiveFireId,
                            scheduledAt = scheduledAt,
                            type = AlarmIncidentEvent.TYPE_WAKE_CONFIRM,
                            status = AlarmIncidentEvent.STATUS_FAILED,
                            reasonCode = "WAKE_CONFIRM_STORAGE_UNVERIFIABLE",
                            source = "AlarmReceiver"
                        )
                        return@launch
                    }
                    is com.sysadmindoc.alarmclock.worker.WakeConfirmOccurrenceStore.ConfirmationStatus.Unconfirmed -> Unit
                }

                var alarmLookupFailed = false
                val latestAlarm = try {
                    alarmRepo?.getById(alarmId)?.sanitized()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    alarmLookupFailed = true
                    null
                }
                if (alarmLookupFailed) {
                    incidents += ReceiverAlarmIncident(
                        alarmId = alarmId,
                        fireId = effectiveFireId,
                        scheduledAt = scheduledAt,
                        type = AlarmIncidentEvent.TYPE_WAKE_CONFIRM,
                        status = AlarmIncidentEvent.STATUS_FAILED,
                        reasonCode = "WAKE_CONFIRM_REFIRE_TRANSIENT_DB_ERROR",
                        source = "AlarmReceiver"
                    )
                    runCatching {
                        com.sysadmindoc.alarmclock.worker.AlarmHealthWorker.enqueueImmediate(appContext)
                    }
                    return@launch
                }
                if (latestAlarm == null) {
                    com.sysadmindoc.alarmclock.worker.WakeConfirmWorker.cancelPrompt(context, alarmId, scheduledAt)
                    com.sysadmindoc.alarmclock.worker.WakeConfirmOccurrenceStore.cancelOccurrenceWithReason(
                        context = context,
                        alarmId = alarmId,
                        scheduledAt = scheduledAt,
                        reasonCode = "WAKE_CONFIRM_ALARM_ROW_MISSING"
                    )
                    incidents += ReceiverAlarmIncident(
                        alarmId = alarmId,
                        fireId = effectiveFireId,
                        scheduledAt = scheduledAt,
                        type = AlarmIncidentEvent.TYPE_WAKE_CONFIRM,
                        status = AlarmIncidentEvent.STATUS_SKIPPED,
                        reasonCode = "WAKE_CONFIRM_ALARM_ROW_MISSING",
                        source = "AlarmReceiver"
                    )
                    return@launch
                }
                if (!latestAlarm.isEnabled && latestAlarm.isRecurringSchedule) {
                    com.sysadmindoc.alarmclock.worker.WakeConfirmWorker.cancelPrompt(context, alarmId, scheduledAt)
                    com.sysadmindoc.alarmclock.worker.WakeConfirmOccurrenceStore.cancelOccurrenceWithReason(
                        context = context,
                        alarmId = alarmId,
                        scheduledAt = scheduledAt,
                        reasonCode = "WAKE_CONFIRM_ALARM_DISABLED"
                    )
                    incidents += ReceiverAlarmIncident(
                        alarmId = alarmId,
                        fireId = effectiveFireId,
                        scheduledAt = scheduledAt,
                        type = AlarmIncidentEvent.TYPE_WAKE_CONFIRM,
                        status = AlarmIncidentEvent.STATUS_SKIPPED,
                        reasonCode = "WAKE_CONFIRM_ALARM_DISABLED",
                        source = "AlarmReceiver"
                    )
                    return@launch
                }

                val showAlarmClockIcon = try {
                    prefs?.getCurrentSettings()?.showAlarmClockIcon ?: false
                } catch (_: Throwable) {
                    false
                }

                val nowMs = testLegacyWakeConfirmNowMillisProvider?.invoke() ?: System.currentTimeMillis()
                val timeoutClaim = com.sysadmindoc.alarmclock.worker.WakeConfirmOccurrenceStore
                    .tryClaimLegacyPromptTimeout(
                        context = context,
                        alarmId = alarmId,
                        scheduledAt = scheduledAt,
                        refireCount = refireCount,
                        broadcastStepToken = stepToken,
                        incomingFireId = effectiveFireId,
                        incomingExpectedGeneration = if (hasExpectedGenerationExtra) incomingExpectedGeneration else -1,
                        incomingRestoreEpoch = if (hasRestoreEpochExtra) incomingRestoreEpoch else -1L,
                        nowMillis = nowMs
                    )
                when (timeoutClaim) {
                    is com.sysadmindoc.alarmclock.worker.WakeConfirmOccurrenceStore.LegacyPromptTimeoutClaimResult.Early -> {
                        val rearmed = runCatching {
                            AlarmScheduler.scheduleLegacyWakeConfirmTimeoutExactAlarm(
                                context = appContext,
                                alarmId = alarmId,
                                scheduledAt = scheduledAt,
                                fireId = effectiveFireId,
                                refireCount = refireCount,
                                stepToken = stepToken,
                                triggerAtMs = timeoutClaim.promptDeadlineMillis,
                                showAlarmClockIcon = showAlarmClockIcon,
                                expectedGeneration = incomingExpectedGeneration.coerceAtLeast(0),
                                restoreEpoch = incomingRestoreEpoch.coerceAtLeast(0L)
                            )
                        }.getOrDefault(false)
                        incidents += ReceiverAlarmIncident(
                            alarmId = alarmId,
                            fireId = effectiveFireId,
                            scheduledAt = scheduledAt,
                            type = AlarmIncidentEvent.TYPE_SCHEDULE,
                            status = if (rearmed) AlarmIncidentEvent.STATUS_SKIPPED else AlarmIncidentEvent.STATUS_FAILED,
                            reasonCode = if (rearmed) {
                                "WAKE_CONFIRM_TIMEOUT_EARLY_REARMED"
                            } else {
                                "WAKE_CONFIRM_TIMEOUT_EARLY_REARM_FAILED"
                            },
                            source = "AlarmReceiver"
                        )
                        return@launch
                    }
                    is com.sysadmindoc.alarmclock.worker.WakeConfirmOccurrenceStore.LegacyPromptTimeoutClaimResult.Rejected -> {
                        if (!timeoutClaim.isDuplicate) {
                            com.sysadmindoc.alarmclock.worker.WakeConfirmWorker.cancelPrompt(context, alarmId, scheduledAt)
                        }
                        incidents += ReceiverAlarmIncident(
                            alarmId = alarmId,
                            fireId = effectiveFireId,
                            scheduledAt = scheduledAt,
                            type = AlarmIncidentEvent.TYPE_WAKE_CONFIRM,
                            status = AlarmIncidentEvent.STATUS_SKIPPED,
                            reasonCode = if (timeoutClaim.isDuplicate) {
                                "LEGACY_WAKE_CONFIRM_TIMEOUT_DUPLICATE_IGNORED"
                            } else {
                                "LEGACY_WAKE_CONFIRM_TIMEOUT_STALE_REJECTED"
                            },
                            source = "AlarmReceiver"
                        )
                        return@launch
                    }
                    is com.sysadmindoc.alarmclock.worker.WakeConfirmOccurrenceStore.LegacyPromptTimeoutClaimResult.Claimed -> Unit
                }

                com.sysadmindoc.alarmclock.worker.WakeConfirmWorker.cancelPrompt(context, alarmId, scheduledAt)
                incidents += ReceiverAlarmIncident(
                    alarmId = alarmId,
                    fireId = effectiveFireId,
                    scheduledAt = scheduledAt,
                    type = AlarmIncidentEvent.TYPE_WAKE_CONFIRM,
                    status = AlarmIncidentEvent.STATUS_FAILED,
                    reasonCode = "WAKE_CONFIRM_TIMED_OUT",
                    source = "AlarmReceiver"
                )

                if (refireCount >= com.sysadmindoc.alarmclock.worker.WakeConfirmWorker.MAX_REFIRES) {
                    incidents += ReceiverAlarmIncident(
                        alarmId = alarmId,
                        fireId = effectiveFireId,
                        scheduledAt = scheduledAt,
                        type = AlarmIncidentEvent.TYPE_WAKE_CONFIRM,
                        status = AlarmIncidentEvent.STATUS_SKIPPED,
                        reasonCode = "WAKE_CONFIRM_REFIRE_CAP_REACHED",
                        source = "AlarmReceiver"
                    )
                    return@launch
                }

                if (!AlarmScheduler.canScheduleExactAlarms(context)) {
                    com.sysadmindoc.alarmclock.worker.WakeConfirmOccurrenceStore.cancelOccurrenceWithReason(
                        context = context,
                        alarmId = alarmId,
                        scheduledAt = scheduledAt,
                        reasonCode = "WAKE_CONFIRM_REFIRE_EXACT_ALARM_PERMISSION_DENIED"
                    )
                    incidents += ReceiverAlarmIncident(
                        alarmId = alarmId,
                        fireId = effectiveFireId,
                        scheduledAt = scheduledAt,
                        type = AlarmIncidentEvent.TYPE_SCHEDULE,
                        status = AlarmIncidentEvent.STATUS_FAILED,
                        reasonCode = "WAKE_CONFIRM_REFIRE_EXACT_ALARM_PERMISSION_DENIED",
                        source = "AlarmReceiver"
                    )
                    return@launch
                }

                val rec = timeoutClaim.record
                val epochResult = com.sysadmindoc.alarmclock.worker.WakeConfirmOccurrenceStore
                    .readRestoreEpoch(alarmRepo?.database)
                if (epochResult is com.sysadmindoc.alarmclock.worker.WakeConfirmOccurrenceStore.RestoreEpochReadResult.ReadError) {
                    val nextAttempt = com.sysadmindoc.alarmclock.worker.WakeConfirmOccurrenceStore
                        .recordPreConsumeRefireFailureAttempt(
                            context = context,
                            alarmId = alarmId,
                            scheduledAt = scheduledAt,
                            workerStepToken = rec.stepToken,
                            maxAttempts = com.sysadmindoc.alarmclock.worker.WakeConfirmWorker.MAX_REFIRE_SCHEDULE_RETRIES,
                            reasonCode = "WAKE_CONFIRM_REFIRE_TRANSIENT_EPOCH_READ_ERROR"
                        )
                    val exhausted = nextAttempt !in 1 until com.sysadmindoc.alarmclock.worker.WakeConfirmWorker.MAX_REFIRE_SCHEDULE_RETRIES
                    incidents += ReceiverAlarmIncident(
                        alarmId = alarmId,
                        fireId = effectiveFireId,
                        scheduledAt = scheduledAt,
                        type = AlarmIncidentEvent.TYPE_SCHEDULE,
                        status = AlarmIncidentEvent.STATUS_FAILED,
                        reasonCode = if (exhausted) {
                            "WAKE_CONFIRM_REFIRE_RETRY_EXHAUSTED"
                        } else {
                            "WAKE_CONFIRM_REFIRE_TRANSIENT_EPOCH_READ_ERROR"
                        },
                        source = "AlarmReceiver"
                    )
                    if (!exhausted) {
                        runCatching {
                            com.sysadmindoc.alarmclock.worker.AlarmHealthWorker.enqueueImmediate(appContext)
                        }
                    }
                    return@launch
                }
                val dbEpoch = (epochResult as? com.sysadmindoc.alarmclock.worker.WakeConfirmOccurrenceStore.RestoreEpochReadResult.Present)?.epoch ?: 0L
                val alarmGen = latestAlarm.generation.takeIf { !latestAlarm.isQuickAlarm && it > 0 } ?: 0
                val staleGen = !latestAlarm.isQuickAlarm && (
                    (rec.expectedGeneration > 0 && latestAlarm.generation != rec.expectedGeneration) ||
                        (rec.expectedGeneration == 0 && latestAlarm.generation > 0)
                    )
                val staleEpoch = rec.restoreEpoch >= 0L && rec.restoreEpoch != dbEpoch
                if (staleGen || staleEpoch) {
                    val staleReason = if (staleEpoch) {
                        "WAKE_CONFIRM_REFIRE_CANCELLED_STALE_RESTORE_EPOCH"
                    } else {
                        "WAKE_CONFIRM_REFIRE_CANCELLED_STALE_GENERATION"
                    }
                    com.sysadmindoc.alarmclock.worker.WakeConfirmOccurrenceStore.cancelOccurrenceWithReason(
                        context = context,
                        alarmId = alarmId,
                        scheduledAt = scheduledAt,
                        reasonCode = staleReason
                    )
                    incidents += ReceiverAlarmIncident(
                        alarmId = alarmId,
                        fireId = effectiveFireId,
                        scheduledAt = scheduledAt,
                        type = AlarmIncidentEvent.TYPE_SCHEDULE,
                        status = AlarmIncidentEvent.STATUS_SKIPPED,
                        reasonCode = staleReason,
                        source = "AlarmReceiver"
                    )
                    return@launch
                }

                val consumeResult = com.sysadmindoc.alarmclock.worker.WakeConfirmOccurrenceStore
                    .consumeRefireStep(
                        context = context,
                        alarmId = alarmId,
                        scheduledAt = scheduledAt,
                        currentRefireCount = refireCount,
                        workerStepToken = rec.stepToken,
                        expectedGeneration = alarmGen,
                        restoreEpoch = dbEpoch
                    )
                if (consumeResult !is com.sysadmindoc.alarmclock.worker.WakeConfirmOccurrenceStore.RefireConsumeResult.Consumed) {
                    incidents += ReceiverAlarmIncident(
                        alarmId = alarmId,
                        fireId = effectiveFireId,
                        scheduledAt = scheduledAt,
                        type = AlarmIncidentEvent.TYPE_WAKE_CONFIRM,
                        status = AlarmIncidentEvent.STATUS_SKIPPED,
                        reasonCode = "WAKE_CONFIRM_REFIRE_STEP_REJECTED",
                        source = "AlarmReceiver"
                    )
                    return@launch
                }

                val nextRefire = consumeResult.nextRefireCount
                val resolvedFireId = consumeResult.record.fireId.ifBlank { effectiveFireId }
                val expectedGeneration = if (consumeResult.record.expectedGeneration >= 0) {
                    consumeResult.record.expectedGeneration
                } else {
                    alarmGen
                }
                val restoreEpoch = if (consumeResult.record.restoreEpoch >= 0L) {
                    consumeResult.record.restoreEpoch
                } else {
                    dbEpoch
                }
                try {
                    val scheduled = AlarmScheduler.scheduleLegacyWakeCheckRefireExactAlarm(
                        context = appContext,
                        alarmId = alarmId,
                        scheduledAt = scheduledAt,
                        fireId = resolvedFireId,
                        refireCount = nextRefire,
                        triggerAtMs = System.currentTimeMillis(),
                        showAlarmClockIcon = showAlarmClockIcon,
                        expectedGeneration = expectedGeneration,
                        restoreEpoch = restoreEpoch
                    )
                    if (!scheduled) {
                        com.sysadmindoc.alarmclock.worker.WakeConfirmOccurrenceStore
                            .recordLegacyRefireOsScheduleFailureAttempt(
                                context = context,
                                alarmId = alarmId,
                                scheduledAt = scheduledAt,
                                refireCount = nextRefire,
                                permanent = true,
                                maxAttempts = com.sysadmindoc.alarmclock.worker.WakeConfirmWorker.MAX_REFIRE_SCHEDULE_RETRIES,
                                reasonCode = "WAKE_CONFIRM_REFIRE_EXACT_ALARM_UNAVAILABLE"
                            )
                        incidents += ReceiverAlarmIncident(
                            alarmId = alarmId,
                            fireId = resolvedFireId,
                            scheduledAt = scheduledAt,
                            type = AlarmIncidentEvent.TYPE_SCHEDULE,
                            status = AlarmIncidentEvent.STATUS_FAILED,
                            reasonCode = "WAKE_CONFIRM_REFIRE_EXACT_ALARM_UNAVAILABLE",
                            source = "AlarmReceiver"
                        )
                        return@launch
                    }
                    com.sysadmindoc.alarmclock.worker.WakeConfirmOccurrenceStore.markLegacyRefireOsScheduled(
                        context = context,
                        alarmId = alarmId,
                        scheduledAt = scheduledAt,
                        refireCount = nextRefire
                    )
                    incidents += ReceiverAlarmIncident(
                        alarmId = alarmId,
                        fireId = resolvedFireId,
                        scheduledAt = scheduledAt,
                        type = AlarmIncidentEvent.TYPE_SCHEDULE,
                        status = AlarmIncidentEvent.STATUS_SUCCEEDED,
                        reasonCode = if (showAlarmClockIcon) {
                            "WAKE_CHECK_REFIRE_SET_ALARM_CLOCK"
                        } else {
                            "WAKE_CHECK_REFIRE_SET_EXACT_ALLOW_WHILE_IDLE"
                        },
                        source = "AlarmReceiver"
                    )
                } catch (_: SecurityException) {
                    com.sysadmindoc.alarmclock.worker.WakeConfirmOccurrenceStore
                        .recordLegacyRefireOsScheduleFailureAttempt(
                            context = context,
                            alarmId = alarmId,
                            scheduledAt = scheduledAt,
                            refireCount = nextRefire,
                            permanent = true,
                            maxAttempts = com.sysadmindoc.alarmclock.worker.WakeConfirmWorker.MAX_REFIRE_SCHEDULE_RETRIES,
                            reasonCode = "WAKE_CONFIRM_REFIRE_OS_SECURITY_EXCEPTION"
                        )
                    incidents += ReceiverAlarmIncident(
                        alarmId = alarmId,
                        fireId = resolvedFireId,
                        scheduledAt = scheduledAt,
                        type = AlarmIncidentEvent.TYPE_SCHEDULE,
                        status = AlarmIncidentEvent.STATUS_FAILED,
                        reasonCode = "WAKE_CONFIRM_REFIRE_OS_SECURITY_EXCEPTION",
                        source = "AlarmReceiver"
                    )
                } catch (e: Exception) {
                    val nextAttempt = com.sysadmindoc.alarmclock.worker.WakeConfirmOccurrenceStore
                        .recordLegacyRefireOsScheduleFailureAttempt(
                            context = context,
                            alarmId = alarmId,
                            scheduledAt = scheduledAt,
                            refireCount = nextRefire,
                            permanent = false,
                            maxAttempts = com.sysadmindoc.alarmclock.worker.WakeConfirmWorker.MAX_REFIRE_SCHEDULE_RETRIES,
                            reasonCode = "WAKE_CONFIRM_REFIRE_OS_SCHEDULE_FAILED_${e.javaClass.simpleName}"
                        )
                    val exhausted = nextAttempt !in 1 until com.sysadmindoc.alarmclock.worker.WakeConfirmWorker.MAX_REFIRE_SCHEDULE_RETRIES
                    incidents += ReceiverAlarmIncident(
                        alarmId = alarmId,
                        fireId = resolvedFireId,
                        scheduledAt = scheduledAt,
                        type = AlarmIncidentEvent.TYPE_SCHEDULE,
                        status = AlarmIncidentEvent.STATUS_FAILED,
                        reasonCode = if (exhausted) {
                            "WAKE_CONFIRM_REFIRE_RETRY_EXHAUSTED"
                        } else {
                            "WAKE_CONFIRM_REFIRE_OS_SCHEDULE_FAILED_${e.javaClass.simpleName}"
                        },
                        source = "AlarmReceiver"
                    )
                }
            } finally {
                flushLegacyReceiverIncidents(context, resolvedIncidentRepo, incidents)
                AlarmDeliveryWakeLock.release(deliveryWakeLock)
                pending?.finish()
            }
        }
    }

    private fun handleLegacyWakeCheckRefire(context: Context, intent: Intent) {
        val alarmId = intent.getLongExtra(AlarmScheduler.EXTRA_ALARM_ID, -1L)
        val scheduledAt = intent.getLongExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, -1L)
        val fireId = intent.getStringExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID).orEmpty()
        val refireCount = intent.getIntExtra(AlarmService.EXTRA_WAKE_CONFIRM_REFIRE_COUNT, -1)
        val incomingRestoreEpoch = intent.getLongExtra(AlarmScheduler.EXTRA_RESTORE_EPOCH, 0L)
        val incomingExpectedGeneration = intent.getIntExtra(AlarmScheduler.EXTRA_EXPECTED_GENERATION, 0)

        if (alarmId <= 0L ||
            scheduledAt <= 0L ||
            fireId.isBlank() ||
            refireCount !in 1..com.sysadmindoc.alarmclock.worker.WakeConfirmWorker.MAX_REFIRES
        ) {
            Log.w(
                "AlarmReceiver",
                "Rejected invalid ACTION_LEGACY_WAKE_CHECK_REFIRE broadcast: alarmId=$alarmId, scheduledAt=$scheduledAt, refireCount=$refireCount"
            )
            recordAlarmIncidentAsync(
                context = context,
                alarmId = alarmId.coerceAtLeast(0L),
                fireId = fireId,
                scheduledAt = scheduledAt.coerceAtLeast(0L),
                type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "INVALID_LEGACY_WAKE_CHECK_REFIRE_REJECTED",
                source = "AlarmReceiver"
            )
            return
        }

        if (isCanonicalBridgeActive(context)) {
            Log.w("AlarmReceiver", "Rejected ACTION_LEGACY_WAKE_CHECK_REFIRE while canonical bridge is active (alarm=$alarmId)")
            recordAlarmIncidentAsync(
                context = context,
                alarmId = alarmId,
                fireId = fireId,
                scheduledAt = scheduledAt,
                type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "LEGACY_WAKE_CHECK_REFIRE_BRIDGE_ACTIVE",
                source = "AlarmReceiver"
            )
            return
        }

        val hasExpectedGenerationExtra = intent.hasExtra(AlarmScheduler.EXTRA_EXPECTED_GENERATION)
        val hasRestoreEpochExtra = intent.hasExtra(AlarmScheduler.EXTRA_RESTORE_EPOCH)
        val deliveryClaim = com.sysadmindoc.alarmclock.worker.WakeConfirmOccurrenceStore
            .tryClaimLegacyRefireDelivery(
                context = context,
                alarmId = alarmId,
                scheduledAt = scheduledAt,
                refireCount = refireCount,
                incomingFireId = fireId,
                incomingExpectedGeneration = if (hasExpectedGenerationExtra) incomingExpectedGeneration else -1,
                incomingRestoreEpoch = if (hasRestoreEpochExtra) incomingRestoreEpoch else -1L
            )
        if (deliveryClaim is com.sysadmindoc.alarmclock.worker.WakeConfirmOccurrenceStore.LegacyRefireDeliveryClaimResult.Rejected) {
            Log.w(
                "AlarmReceiver",
                "Rejected ACTION_LEGACY_WAKE_CHECK_REFIRE for ($alarmId, $scheduledAt, r=$refireCount): ${deliveryClaim.reason}"
            )
            recordAlarmIncidentAsync(
                context = context,
                alarmId = alarmId,
                fireId = fireId,
                scheduledAt = scheduledAt,
                type = AlarmIncidentEvent.TYPE_BROADCAST,
                status = if (deliveryClaim.isDuplicate) AlarmIncidentEvent.STATUS_SKIPPED else AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = if (deliveryClaim.isDuplicate) {
                    "LEGACY_WAKE_CHECK_REFIRE_DUPLICATE_REJECTED"
                } else {
                    "LEGACY_WAKE_CHECK_REFIRE_STALE_REJECTED"
                },
                source = "AlarmReceiver"
            )
            return
        }

        val gate = outputAuthorityGateSeam ?: com.sysadmindoc.alarmclock.directboot.outputauthority.SharedOutputAuthorityGate.getInstance(context)
        val occKey = com.sysadmindoc.alarmclock.directboot.OutputOccurrenceKey(alarmId, scheduledAt, refireCount)
        var claimNonceForRefire: String? = null
        if (gate.isEnabled) {
            val gateAuth = gate.reserveWakeConfirmRefire(context, occKey)
            if (gateAuth !is com.sysadmindoc.alarmclock.directboot.outputauthority.OutputAuthorizationResult.Authorized) {
                Log.w("AlarmReceiver", "Legacy WakeCheck gate reservation rejected for $occKey: $gateAuth")
                recordAlarmIncidentAsync(
                    context = context,
                    alarmId = alarmId,
                    fireId = fireId,
                    scheduledAt = scheduledAt,
                    type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                    status = AlarmIncidentEvent.STATUS_FAILED,
                    reasonCode = "WAKE_CONFIRM_REFIRE_GATE_DENIED",
                    source = "AlarmReceiver"
                )
                return
            }
            claimNonceForRefire = gateAuth.activeNonce
        }

        val serviceIntent = AlarmFireDismissContract.startServiceIntent(
            context = context,
            alarmId = alarmId,
            scheduledAt = scheduledAt,
            fireId = fireId,
            restoreEpoch = incomingRestoreEpoch,
            expectedGeneration = incomingExpectedGeneration
        ).apply {
            putExtra(AlarmService.EXTRA_WAKE_CONFIRM_REFIRE_COUNT, refireCount)
            putExtra(AlarmService.EXTRA_LEGACY_WAKE_CHECK_ENFORCE_GENERATION, true)
            claimNonceForRefire?.let { putExtra(AlarmService.EXTRA_CLAIM_NONCE, it) }
        }

        val deliveryWakeLock = AlarmDeliveryWakeLock.acquire(context)
        var serviceStartSucceeded = false
        try {
            val starter = testLegacyWakeCheckRefireServiceStarter
            if (starter != null) {
                starter.invoke(serviceIntent)
            } else {
                context.startForegroundService(serviceIntent)
            }
            serviceStartSucceeded = true
            recordAlarmIncidentsAsync(
                context = context,
                events = listOf(
                    ReceiverAlarmIncident(
                        alarmId = alarmId,
                        fireId = fireId,
                        scheduledAt = scheduledAt,
                        type = AlarmIncidentEvent.TYPE_BROADCAST,
                        status = AlarmIncidentEvent.STATUS_RECEIVED,
                        reasonCode = "LEGACY_WAKE_CHECK_REFIRE_ALARM_DELIVERED",
                        source = "AlarmReceiver"
                    ),
                    ReceiverAlarmIncident(
                        alarmId = alarmId,
                        fireId = fireId,
                        scheduledAt = scheduledAt,
                        type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                        status = AlarmIncidentEvent.STATUS_REQUESTED,
                        reasonCode = "WAKE_CONFIRM_REFIRE_REQUESTED",
                        source = "AlarmReceiver"
                    )
                )
            )
        } catch (e: Exception) {
            Log.e("AlarmReceiver", "ACTION_LEGACY_WAKE_CHECK_REFIRE startForegroundService failed for ($alarmId, $scheduledAt, r=$refireCount)", e)
            val failureIncident = ReceiverAlarmIncident(
                alarmId = alarmId,
                fireId = fireId,
                scheduledAt = scheduledAt,
                type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "WAKE_CONFIRM_REFIRE_FGS_START_FAILED_${e.javaClass.simpleName}",
                source = "AlarmReceiver"
            )
            val pending = try { goAsync() } catch (_: Exception) { null }
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO).launch {
                val incidents = mutableListOf(failureIncident)
                try {
                    val appContext = context.applicationContext
                    val entryPoint = try {
                        EntryPointAccessors.fromApplication(
                            appContext,
                            com.sysadmindoc.alarmclock.AlarmClockApp.AppEntryPoint::class.java
                        )
                    } catch (_: Throwable) { null }
                    val alarmRepo = testAlarmRepository ?: entryPoint?.alarmRepository()
                    val prefs = testLegacyWakeCheckRefirePreferencesManager ?: entryPoint?.preferencesManager()
                    val latestAlarm = try {
                        alarmRepo?.getById(alarmId)?.sanitized()
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                        null
                    }
                    val epochResult = if (alarmRepo != null) {
                        com.sysadmindoc.alarmclock.worker.WakeConfirmOccurrenceStore.readRestoreEpoch(alarmRepo.database)
                    } else {
                        com.sysadmindoc.alarmclock.worker.WakeConfirmOccurrenceStore.RestoreEpochReadResult.ReadError(
                            IllegalStateException("AlarmRepository unavailable")
                        )
                    }
                    val epochReadable = epochResult !is com.sysadmindoc.alarmclock.worker.WakeConfirmOccurrenceStore.RestoreEpochReadResult.ReadError
                    val metaEpoch = (epochResult as? com.sysadmindoc.alarmclock.worker.WakeConfirmOccurrenceStore.RestoreEpochReadResult.Present)?.epoch ?: 0L
                    val generationOk = latestAlarm != null &&
                        (incomingExpectedGeneration <= 0 || latestAlarm.isQuickAlarm || latestAlarm.generation == incomingExpectedGeneration)
                    val epochOk = epochReadable && when {
                        incomingRestoreEpoch > 0L ->
                            epochResult is com.sysadmindoc.alarmclock.worker.WakeConfirmOccurrenceStore.RestoreEpochReadResult.Present &&
                                incomingRestoreEpoch == metaEpoch
                        else -> true
                    }
                    val hideLabel = try {
                        prefs?.getCurrentSettings()?.hideAlarmLabelsOnPublicSurfaces ?: false
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                        false
                    }
                    val alarmEligible = latestAlarm != null &&
                        (latestAlarm.isEnabled || !latestAlarm.isRecurringSchedule) &&
                        generationOk &&
                        epochOk &&
                        !com.sysadmindoc.alarmclock.worker.WakeConfirmOccurrenceStore
                            .isOccurrenceConfirmedInCe(context, alarmId, scheduledAt) &&
                        !com.sysadmindoc.alarmclock.worker.WakeConfirmOccurrenceStore
                            .isOccurrenceStaleOrTerminal(context, alarmId, scheduledAt)
                    var fallbackPosted = alarmEligible && com.sysadmindoc.alarmclock.service.AlarmFullScreenFallback.post(
                        context = context,
                        alarmId = latestAlarm!!.id,
                        scheduledAt = scheduledAt,
                        fireId = fireId,
                        hideLabel = hideLabel,
                        label = latestAlarm.label,
                        claimNonce = claimNonceForRefire,
                        refireCount = refireCount,
                        roomReceiptChecker = if (gate.isEnabled) {
                            roomReceiptCheckerSeam ?: { aid, sched ->
                                alarmRepo?.database?.directBootOccurrenceReceiptDao()
                                    ?.findByAlarmId(aid)
                                    ?.any { it.triggerTime == sched } == true
                            }
                        } else null,
                        authorityGate = gate
                    )
                    if (fallbackPosted &&
                        (com.sysadmindoc.alarmclock.worker.WakeConfirmOccurrenceStore.isOccurrenceConfirmedInCe(context, alarmId, scheduledAt) ||
                            com.sysadmindoc.alarmclock.worker.WakeConfirmOccurrenceStore.isOccurrenceStaleOrTerminal(context, alarmId, scheduledAt))
                    ) {
                        runCatching {
                            androidx.core.app.NotificationManagerCompat.from(context)
                                .cancel(com.sysadmindoc.alarmclock.service.AlarmService.NOTIFICATION_ID)
                        }
                        fallbackPosted = false
                    }
                    if (gate.isEnabled && !fallbackPosted && claimNonceForRefire != null) {
                        gate.abortClaim(
                            context,
                            occKey,
                            claimNonceForRefire,
                            com.sysadmindoc.alarmclock.directboot.LegacyTerminalOutcome.REJECTED_NO_OUTPUT
                        )
                    }
                    incidents += ReceiverAlarmIncident(
                        alarmId = alarmId,
                        fireId = fireId,
                        scheduledAt = scheduledAt,
                        type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                        status = if (fallbackPosted) AlarmIncidentEvent.STATUS_SUCCEEDED else AlarmIncidentEvent.STATUS_FAILED,
                        reasonCode = if (fallbackPosted) "WAKE_CONFIRM_FSI_FALLBACK" else "WAKE_CONFIRM_REFIRE_START_FAILED",
                        source = "AlarmReceiver"
                    )
                    runCatching { recordAlarmIncidentsDirect(context, incidents) }
                    testOnIncidentRecordedCompletion?.invoke(incidents)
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

    private fun handleWakeCheckRefire(context: Context, intent: Intent) {
        val alarmId = intent.getLongExtra(AlarmScheduler.EXTRA_ALARM_ID, -1L)
        val scheduledAt = intent.getLongExtra(AlarmScheduler.EXTRA_SCHEDULED_AT, -1L)
        val fireId = intent.getStringExtra(AlarmScheduler.EXTRA_ALARM_FIRE_ID).orEmpty()
        val envelope = AlarmFireDismissContract.CanonicalEnvelope.fromIntent(intent)

        if (alarmId <= 0L ||
            scheduledAt <= 0L ||
            fireId.isBlank() ||
            envelope == null ||
            !envelope.isValid
        ) {
            Log.w(
                "AlarmReceiver",
                "Rejected invalid ACTION_WAKE_CHECK_REFIRE broadcast: alarmId=$alarmId, scheduledAt=$scheduledAt, envelopeValid=${envelope?.isValid}"
            )
            recordAlarmIncidentAsync(
                context = context,
                alarmId = alarmId.coerceAtLeast(0L),
                fireId = fireId,
                scheduledAt = scheduledAt.coerceAtLeast(0L),
                type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "INVALID_WAKE_CHECK_REFIRE_REJECTED",
                source = "AlarmReceiver"
            )
            return
        }

        if (!isCanonicalBridgeActive(context)) {
            Log.w("AlarmReceiver", "Rejected ACTION_WAKE_CHECK_REFIRE while canonical bridge is inactive (session=${envelope.sessionId})")
            recordAlarmIncidentAsync(
                context = context,
                alarmId = alarmId,
                fireId = fireId,
                scheduledAt = scheduledAt,
                type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "WAKE_CHECK_REFIRE_BRIDGE_INACTIVE",
                source = "AlarmReceiver"
            )
            return
        }

        val serviceIntent = AlarmFireDismissContract.wakeCheckRefireServiceIntent(
            context = context,
            alarmId = alarmId,
            scheduledAt = scheduledAt,
            fireId = fireId,
            sessionId = envelope.sessionId,
            cycleVersion = envelope.sessionVersion,
            generation = envelope.generation,
            revision = envelope.revision,
            occurrenceKey = envelope.occurrenceKey
        )
        val deliveryWakeLock = AlarmDeliveryWakeLock.acquire(context)
        var serviceStartSucceeded = false
        try {
            val starter = testWakeCheckRefireServiceStarter
            if (starter != null) {
                starter.invoke(serviceIntent)
            } else {
                context.startForegroundService(serviceIntent)
            }
            serviceStartSucceeded = true
            recordAlarmIncidentsAsync(
                context = context,
                events = listOf(
                    ReceiverAlarmIncident(
                        alarmId = alarmId,
                        fireId = fireId,
                        scheduledAt = scheduledAt,
                        type = AlarmIncidentEvent.TYPE_BROADCAST,
                        status = AlarmIncidentEvent.STATUS_RECEIVED,
                        reasonCode = "WAKE_CHECK_REFIRE_ALARM_DELIVERED",
                        source = "AlarmReceiver"
                    ),
                    ReceiverAlarmIncident(
                        alarmId = alarmId,
                        fireId = fireId,
                        scheduledAt = scheduledAt,
                        type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                        status = AlarmIncidentEvent.STATUS_REQUESTED,
                        reasonCode = "WAKE_CHECK_REFIRE_START_REQUESTED",
                        source = "AlarmReceiver"
                    )
                )
            )
        } catch (e: Exception) {
            Log.e("AlarmReceiver", "ACTION_WAKE_CHECK_REFIRE startForegroundService failed for session ${envelope.sessionId}", e)
            val failureIncident = ReceiverAlarmIncident(
                alarmId = alarmId,
                fireId = fireId,
                scheduledAt = scheduledAt,
                type = AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "WAKE_CHECK_REFIRE_FGS_START_FAILED_${e.javaClass.simpleName}",
                source = "AlarmReceiver"
            )
            val pending = try { goAsync() } catch (_: Exception) { null }
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO).launch {
                val incidents = mutableListOf(failureIncident)
                try {
                    val appContext = context.applicationContext
                    val entryPoint = try {
                        EntryPointAccessors.fromApplication(
                            appContext,
                            com.sysadmindoc.alarmclock.AlarmClockApp.AppEntryPoint::class.java
                        )
                    } catch (_: Throwable) { null }
                    val canonicalEntryPoint = try {
                        EntryPointAccessors.fromApplication(
                            appContext,
                            com.sysadmindoc.alarmclock.di.CanonicalSessionEntryPoint::class.java
                        )
                    } catch (_: Throwable) { null }
                    val activeBridge = testWakeCheckRefireBridgeProvider?.invoke()
                        ?: canonicalEntryPoint?.alarmSessionRuntimeBridge()
                    val alarmRepo = testAlarmRepository ?: entryPoint?.alarmRepository()
                    val prefs = testWakeCheckRefirePreferencesManager ?: entryPoint?.preferencesManager()
                    val currentSession = activeBridge?.getSessionById(envelope.sessionId)
                    val alarm = alarmRepo?.getById(alarmId)?.sanitized()
                    var fallbackPosted = false
                    if (activeBridge != null &&
                        activeBridge.isBridgeActive() &&
                        currentSession != null &&
                        currentSession.sessionState == com.sysadmindoc.alarmclock.domain.session.AlarmSessionState.FIRING.name &&
                        envelope.matches(currentSession) &&
                        alarm != null
                    ) {
                        val nowWall = System.currentTimeMillis()
                        val elapsedMs = android.os.SystemClock.elapsedRealtime()
                        val bootCount = runCatching {
                            android.provider.Settings.Global.getLong(
                                appContext.contentResolver,
                                android.provider.Settings.Global.BOOT_COUNT,
                                -1L
                            )
                        }.getOrDefault(-1L).takeIf { it > 0L }
                            ?: (outputAuthorityGateSeam ?: com.sysadmindoc.alarmclock.directboot.outputauthority.SharedOutputAuthorityGate.getInstance(appContext)).resolveBootCount(appContext)
                            ?: -1L
                        val election = activeBridge.electForegroundOwner(
                            nowWallClockMs = nowWall,
                            elapsedRealtimeMs = elapsedMs,
                            bootCount = bootCount
                        )
                        if (election is com.sysadmindoc.alarmclock.domain.session.LifoForegroundElectionResult.ForegroundOwner &&
                            election.isRingingEligible &&
                            envelope.matches(election.session)
                        ) {
                            fallbackPosted = com.sysadmindoc.alarmclock.service.AlarmFullScreenFallback.postCanonical(
                                context = context,
                                alarmId = alarm.id,
                                scheduledAt = currentSession.canonicalBaseTriggerMs,
                                fireId = currentSession.fireId,
                                hideLabel = prefs?.getCurrentSettings()?.hideAlarmLabelsOnPublicSurfaces ?: false,
                                label = alarm.label,
                                canonicalEnvelope = AlarmFireDismissContract.CanonicalEnvelope.fromSession(currentSession),
                                alarmState = com.sysadmindoc.alarmclock.domain.session.AlarmSessionState.FIRING.name,
                                preNotifyCanonicalVerifier = {
                                    val latest = activeBridge.getSessionById(currentSession.sessionId)
                                    latest != null &&
                                        latest.sessionState == com.sysadmindoc.alarmclock.domain.session.AlarmSessionState.FIRING.name &&
                                        envelope.matches(latest) &&
                                        activeBridge.verifyCanonicalForegroundOwnerStillCurrent(
                                            expectedSessionId = currentSession.sessionId,
                                            expectedLease = election.ownerLease
                                        )
                                }
                            )
                            if (!fallbackPosted) {
                                activeBridge.onAbsoluteTimeout(
                                    request = com.sysadmindoc.alarmclock.domain.session.BridgeTerminalRequest(
                                        sessionId = currentSession.sessionId,
                                        expectedVersion = currentSession.sessionVersion,
                                        expectedState = currentSession.sessionState,
                                        expectedAdmissionKey = currentSession.admissionKey,
                                        expectedGeneration = currentSession.generation,
                                        expectedRevision = currentSession.revision,
                                        nowWallClockMs = nowWall,
                                        elapsedRealtimeMs = elapsedMs,
                                        bootCount = bootCount
                                    ),
                                    reason = "WAKE_CHECK_REFIRE_FGS_AND_FALLBACK_FAILED"
                                )
                                activeBridge.electForegroundOwner(
                                    nowWallClockMs = nowWall,
                                    elapsedRealtimeMs = elapsedMs,
                                    bootCount = bootCount
                                )
                            }
                        }
                    }
                    runCatching { recordAlarmIncidentsDirect(context, incidents) }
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
