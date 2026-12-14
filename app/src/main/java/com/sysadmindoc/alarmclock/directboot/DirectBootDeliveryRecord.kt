package com.sysadmindoc.alarmclock.directboot

import com.sysadmindoc.alarmclock.data.model.Alarm
import org.json.JSONException
import org.json.JSONObject

/**
 * Inactive versioned Direct Boot Delivery Ledger record representation for KNO-75.
 *
 * Invariants & Identity Boundaries:
 * - Domain separation between [Alarm.KIND_NORMAL] ("NORMAL") and [Alarm.KIND_QUICK] ("QUICK").
 * - Concrete occurrence trigger epoch instant [triggerTime].
 * - Actual delivery receipt wall-clock instant [deliveredAt].
 * - Normal generation / lineage: strictly requires caller-supplied authoritative [generation] (>= 1)
 *   and non-blank [instanceToken]. Fabricated or synthesized defaults are prohibited.
 *   - Normal record identity combines alarmId, generation, instanceToken, and triggerTime.
 * - Quick persisted trigger identity: derived recordId: "delivery_QUICK_${alarmId}_trig${triggerTime}".
 *   PRODUCER QUALIFICATION REQUIREMENT: Quick alarm lifecycle does not maintain authority generation or instanceToken.
 *   While (alarmId, triggerTime) uniquely identifies a Quick alarm in a single active schedule session,
 *   uniqueness across database restores, ID reuse, or re-seeding cannot be formally proven without producer qualification
 *   (e.g., boot count, instance UUID, or producer monotonic counter). Therefore, Quick identity is designated as
 *   requiring producer qualification in a later slice. No synthetic lineage fields or unprovable exactly-once delivery
 *   claims are fabricated here.
 * - Restore/boot provenance metadata [provenance].
 * - Schema version [schemaVersion] (strictly [CURRENT_SCHEMA_VERSION]).
 * - Privacy invariant: Zero user-authored labels, contact data, Guardian credentials, or audio URIs are accepted or serialized.
 */
data class DirectBootDeliveryRecord(
    val recordId: String,                  // Unique canonical ledger record ID
    val kind: String,                      // "NORMAL" or "QUICK"
    val alarmId: Long,                     // Database primary key (> 0L)
    val triggerTime: Long,                 // Scheduled concrete trigger epoch instant in millis (> 0L)
    val deliveredAt: Long,                 // Wall-clock receipt instant in millis (> 0L)
    val generation: Int,                   // Schedule generation (Normal: >= 1; Quick: 0)
    val instanceToken: String,             // ScheduleAuthority lineage token (required non-blank for Normal; empty for Quick)
    val provenance: String = "",           // Optional provenance metadata (e.g., "BOOT", "RESTORE", or "")
    val restoreEpoch: Long = 0L,           // Restore epoch provenance (> 0L for DE v2)
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION
) {
    /**
     * Evaluates record validity according to KNO-75 / KNO-166 D1-R2 invariants.
     *
     * @param allowLegacyQuickRecordId When true (persisted readback path ONLY), accepts exact legacy
     * un-epoched Quick recordId ("delivery_QUICK_${alarmId}_trig${triggerTime}") for schemaVersion 1 or 2.
     * Mismatched _epochX_ tags are ALWAYS rejected regardless of this flag.
     */
    @JvmOverloads
    fun evaluateValidation(allowLegacyQuickRecordId: Boolean = false): DeliveryValidationStatus {
        if (schemaVersion != CURRENT_SCHEMA_VERSION && schemaVersion != 1) {
            return DeliveryValidationStatus.INVALID_SCHEMA_VERSION
        }
        if (alarmId <= 0L) return DeliveryValidationStatus.INVALID_ALARM_ID
        if (triggerTime <= 0L) return DeliveryValidationStatus.INVALID_TRIGGER_TIME
        if (deliveredAt <= 0L) return DeliveryValidationStatus.INVALID_DELIVERY_TIME
        if (kind != KIND_NORMAL && kind != KIND_QUICK) return DeliveryValidationStatus.UNKNOWN_KIND

        if (kind == KIND_NORMAL) {
            if (generation < 1) return DeliveryValidationStatus.MISSING_NORMAL_GENERATION
            if (instanceToken.isBlank()) return DeliveryValidationStatus.MISSING_NORMAL_INSTANCE_TOKEN
            if (schemaVersion >= 2 && restoreEpoch <= 0L) return DeliveryValidationStatus.INVALID_RESTORE_EPOCH
        } else {
            if (generation != 0 || instanceToken.isNotEmpty()) {
                return DeliveryValidationStatus.RECORD_ID_MISMATCH
            }
            if (restoreEpoch < 0L) {
                return DeliveryValidationStatus.INVALID_RESTORE_EPOCH
            }
        }

        // Validate recordId matches expected canonical lineage (or exact persisted legacy Quick format on readback)
        val expectedRecordId = computeRecordId(
            kind = kind,
            alarmId = alarmId,
            triggerTime = triggerTime,
            generation = generation,
            instanceToken = instanceToken,
            restoreEpoch = restoreEpoch
        )
        if (recordId != expectedRecordId) {
            val isAllowedPersistedLegacyQuick = allowLegacyQuickRecordId &&
                kind == KIND_QUICK &&
                (schemaVersion == 1 || schemaVersion == CURRENT_SCHEMA_VERSION) &&
                recordId == computeLegacyQuickRecordId(alarmId, triggerTime)
            if (!isAllowedPersistedLegacyQuick) {
                return DeliveryValidationStatus.RECORD_ID_MISMATCH
            }
        }

        return DeliveryValidationStatus.VALID
    }

    val isValid: Boolean get() = evaluateValidation(allowLegacyQuickRecordId = false) == DeliveryValidationStatus.VALID

    /**
     * Serializes delivery record into JSON for Device Protected Storage.
     * Guaranteed free of user-authored labels, contacts, URIs, or secrets.
     */
    fun toJson(): JSONObject = JSONObject().apply {
        put("recordId", recordId)
        put("kind", kind)
        put("alarmId", alarmId)
        put("triggerTime", triggerTime)
        put("deliveredAt", deliveredAt)
        put("generation", generation)
        put("instanceToken", instanceToken)
        put("provenance", provenance)
        put("restoreEpoch", restoreEpoch)
        put("schemaVersion", schemaVersion)
    }

    companion object {
        const val CURRENT_SCHEMA_VERSION = 2
        const val KIND_NORMAL = Alarm.KIND_NORMAL
        const val KIND_QUICK = Alarm.KIND_QUICK
        const val PROVENANCE_LEGACY_DELIVERY = "LEGACY_DELIVERY"

        fun computeLegacyQuickRecordId(alarmId: Long, triggerTime: Long): String {
            return "delivery_QUICK_${alarmId}_trig${triggerTime}"
        }

        @JvmOverloads
        fun computeRecordId(
            kind: String,
            alarmId: Long,
            triggerTime: Long,
            generation: Int,
            instanceToken: String,
            restoreEpoch: Long = 0L
        ): String {
            return if (kind == KIND_NORMAL) {
                "delivery_NORMAL_${alarmId}_gen${generation}_${instanceToken}_trig${triggerTime}"
            } else if (restoreEpoch > 0L) {
                "delivery_QUICK_${alarmId}_epoch${restoreEpoch}_trig${triggerTime}"
            } else {
                computeLegacyQuickRecordId(alarmId, triggerTime)
            }
        }

        @JvmOverloads
        fun isValidQuickRecordId(
            recordId: String,
            alarmId: Long,
            triggerTime: Long,
            restoreEpoch: Long,
            schemaVersion: Int,
            allowLegacyRead: Boolean = true
        ): Boolean {
            if (alarmId <= 0L || triggerTime <= 0L || restoreEpoch < 0L) return false
            if (schemaVersion != CURRENT_SCHEMA_VERSION && schemaVersion != 1) return false
            val canonical = computeRecordId(KIND_QUICK, alarmId, triggerTime, 0, "", restoreEpoch)
            if (recordId == canonical) return true
            return allowLegacyRead && recordId == computeLegacyQuickRecordId(alarmId, triggerTime)
        }

        /**
         * Creates a Normal delivery record.
         * Callers MUST supply authoritative [generation] and [instanceToken]; defaults are forbidden.
         */
        fun createNormal(
            alarmId: Long,
            triggerTime: Long,
            deliveredAt: Long,
            generation: Int,
            instanceToken: String,
            provenance: String = "",
            restoreEpoch: Long = 1L,
            schemaVersion: Int = CURRENT_SCHEMA_VERSION
        ): DirectBootDeliveryRecord {
            return DirectBootDeliveryRecord(
                recordId = computeRecordId(KIND_NORMAL, alarmId, triggerTime, generation, instanceToken),
                kind = KIND_NORMAL,
                alarmId = alarmId,
                triggerTime = triggerTime,
                deliveredAt = deliveredAt,
                generation = generation,
                instanceToken = instanceToken,
                provenance = provenance,
                restoreEpoch = restoreEpoch,
                schemaVersion = schemaVersion
            )
        }

        /**
         * Creates a Quick delivery record.
         * Generates epoch-qualified recordId when [restoreEpoch] > 0L, or legacy un-epoched format when 0L.
         */
        fun createQuick(
            alarmId: Long,
            triggerTime: Long,
            deliveredAt: Long,
            provenance: String = "",
            restoreEpoch: Long = 0L,
            schemaVersion: Int = CURRENT_SCHEMA_VERSION
        ): DirectBootDeliveryRecord {
            return DirectBootDeliveryRecord(
                recordId = computeRecordId(KIND_QUICK, alarmId, triggerTime, 0, "", restoreEpoch),
                kind = KIND_QUICK,
                alarmId = alarmId,
                triggerTime = triggerTime,
                deliveredAt = deliveredAt,
                generation = 0,
                instanceToken = "",
                provenance = provenance,
                restoreEpoch = restoreEpoch,
                schemaVersion = schemaVersion
            )
        }

        @Throws(JSONException::class)
        fun fromJson(json: JSONObject): DirectBootDeliveryRecord {
            return DirectBootDeliveryRecord(
                recordId = json.optString("recordId", ""),
                kind = json.optString("kind", ""),
                alarmId = json.optLong("alarmId", -1L),
                triggerTime = json.optLong("triggerTime", 0L),
                deliveredAt = json.optLong("deliveredAt", 0L),
                generation = json.optInt("generation", -1),
                instanceToken = json.optString("instanceToken", ""),
                provenance = json.optString("provenance", ""),
                restoreEpoch = json.optLong("restoreEpoch", 0L),
                schemaVersion = json.optInt("schemaVersion", -1)
            )
        }
    }
}

enum class DeliveryValidationStatus {
    VALID,
    INVALID_ALARM_ID,
    INVALID_TRIGGER_TIME,
    INVALID_DELIVERY_TIME,
    UNKNOWN_KIND,
    MISSING_NORMAL_GENERATION,
    MISSING_NORMAL_INSTANCE_TOKEN,
    INVALID_RESTORE_EPOCH,
    INVALID_SCHEMA_VERSION,
    RECORD_ID_MISMATCH
}
