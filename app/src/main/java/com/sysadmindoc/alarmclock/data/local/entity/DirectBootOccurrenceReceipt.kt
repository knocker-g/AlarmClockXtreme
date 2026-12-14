package com.sysadmindoc.alarmclock.data.local.entity

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

@Entity(
    tableName = "direct_boot_occurrence_receipts",
    indices = [
        Index(value = ["alarmId"]),
        Index(value = ["completedAt"]),
        Index(value = ["consumerOutcome"])
    ]
)
data class DirectBootOccurrenceReceipt(
    @PrimaryKey
    val occurrenceKey: String,
    val sourceRecordId: String,
    val recordType: String,
    val alarmId: Long,
    val triggerTime: Long,
    val generation: Int,
    val instanceToken: String,
    val restoreEpoch: Long,
    val sourcePayloadHash: String,
    val consumerOutcome: String,
    val completionSequence: Long = 0,
    val completedAt: Long
) {
    companion object {
        fun calculateCanonicalPayloadHash(
            sourceRecordId: String,
            recordType: String,
            alarmId: Long,
            triggerTime: Long,
            generation: Int,
            instanceToken: String,
            restoreEpoch: Long
        ): String {
            fun byteLen(s: String): Int = s.toByteArray(StandardCharsets.UTF_8).size

            val canonicalString = "ACX_RECEIPT_V1;" +
                "R_ID=${byteLen(sourceRecordId)}:$sourceRecordId;" +
                "TYPE=${byteLen(recordType)}:$recordType;" +
                "ALARM_ID=$alarmId;" +
                "TRIG=$triggerTime;" +
                "GEN=$generation;" +
                "TOKEN=${byteLen(instanceToken)}:$instanceToken;" +
                "EPOCH=$restoreEpoch"

            val digest = MessageDigest.getInstance("SHA-256")
                .digest(canonicalString.toByteArray(StandardCharsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }
        }

        fun quickOccurrenceKey(
            alarmId: Long,
            triggerTime: Long,
            restoreEpoch: Long = 0L
        ): String {
            return if (restoreEpoch > 0L) {
                "quick_${alarmId}_epoch${restoreEpoch}_trig_${triggerTime}"
            } else {
                "quick_${alarmId}_trig_${triggerTime}"
            }
        }

        /**
         * Canonical Quick restoreEpoch compatibility predicate (KNO-166 C3).
         * - Unknown/uninitialized currentRestoreEpoch (null or <= 0L): fail-closed suppress (true).
         * - Legacy unqualified receipt (restoreEpoch <= 0L): compatible with pre-restore epoch <= 1L,
         *   NEVER suppresses post-restore epoch >= 2L.
         * - Explicit epoch on both sides (> 0L): requires exact equality.
         */
        fun isQuickEpochCompatible(
            receiptRestoreEpoch: Long,
            currentRestoreEpoch: Long?
        ): Boolean {
            if (currentRestoreEpoch == null || currentRestoreEpoch <= 0L) return true
            if (receiptRestoreEpoch <= 0L) return currentRestoreEpoch <= 1L
            return receiptRestoreEpoch == currentRestoreEpoch
        }

        fun matchesQuickReceiptForEpoch(
            receipt: DirectBootOccurrenceReceipt,
            alarmId: Long,
            triggerTime: Long,
            currentRestoreEpoch: Long?
        ): Boolean {
            return receipt.recordType == "QUICK_DELIVERED" &&
                receipt.alarmId == alarmId &&
                receipt.triggerTime == triggerTime &&
                isQuickEpochCompatible(receipt.restoreEpoch, currentRestoreEpoch)
        }
    }
}
