package com.sysadmindoc.alarmclock.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PendingIntentCreatorPackageSafetyTest {

    private val releasePackage =
        "com.sysadmindoc.alarmclock"

    private val debugPackage =
        "com.sysadmindoc.alarmclock.debug"

    private val isolatedPackage =
        "com.sysadmindoc.alarmclock.debug.acxisolated"

    private val foreignPackage =
        "com.sysadmindoc.alarmclock.debug.foreign"

    private fun descriptor(
        creatorPackage: String,
        userScope: Int = 0,
        token: String = "issue-token-a"
    ): PendingIntentIdentityDescriptor {
        return PendingIntentIdentityDescriptor(
            operationType =
                PendingIntentOperationType.BROADCAST,
            creatorPackage = creatorPackage,
            creatorUserScope = userScope,
            targetComponent =
                "com.sysadmindoc.alarmclock.receiver.AlarmReceiver",
            intentAction =
                "com.sysadmindoc.alarmclock.ALARM_FIRE",
            intentDataUri =
                "alarmclock://alarm/issue?alarmId=202&token=$token",
            requestCode = 80001,
            flags =
                PendingIntentIdentityComparator.FLAG_IMMUTABLE
        )
    }

    private fun lineage(
        token: String = "issue-token-a",
        generation: Int = 3
    ): OccurrenceLineageDescriptor {
        return OccurrenceLineageDescriptor(
            alarmId = 202L,
            scheduledTriggerMillis = 1800000000000L,
            generation = generation,
            revision = 2,
            issueToken = token,
            instanceToken = "instance-token-a",
            restoreEpoch = 11L
        )
    }

    private fun evaluateSelf(
        candidate: PendingIntentIdentityDescriptor,
        expectedPackage: String
    ): CrossIdentitySafety {
        val occurrence = lineage()

        return PendingIntentIdentityComparator.evaluateSafety(
            candidate,
            candidate,
            occurrence,
            occurrence,
            expectedCreatorPackage = expectedPackage
        )
    }

    @Test
    fun I01_releasePackageAccepted() {
        assertTrue(
            evaluateSelf(
                descriptor(releasePackage),
                releasePackage
            ) is CrossIdentitySafety.ExactCandidate
        )
    }

    @Test
    fun I02_debugPackageAccepted() {
        assertTrue(
            evaluateSelf(
                descriptor(debugPackage),
                debugPackage
            ) is CrossIdentitySafety.ExactCandidate
        )
    }

    @Test
    fun I03_isolatedPackageAccepted() {
        assertTrue(
            evaluateSelf(
                descriptor(isolatedPackage),
                isolatedPackage
            ) is CrossIdentitySafety.ExactCandidate
        )
    }

    @Test
    fun I04_blankExpectedPackageRejected() {
        assertTrue(
            evaluateSelf(
                descriptor(releasePackage),
                ""
            ) is CrossIdentitySafety.EvidenceIncomplete
        )
    }

    @Test
    fun I05_sameForeignDescriptorPairRejected() {
        assertFalse(
            evaluateSelf(
                descriptor(foreignPackage),
                isolatedPackage
            ) is CrossIdentitySafety.ExactCandidate
        )
    }

    @Test
    fun I06_releaseAndDebugKeysDistinct() {
        assertEquals(
            OsKeyComparison.DISTINCT,
            PendingIntentIdentityComparator.compareOsKeys(
                descriptor(releasePackage),
                descriptor(debugPackage)
            )
        )
    }

    @Test
    fun I07_debugAndIsolatedKeysDistinct() {
        assertEquals(
            OsKeyComparison.DISTINCT,
            PendingIntentIdentityComparator.compareOsKeys(
                descriptor(debugPackage),
                descriptor(isolatedPackage)
            )
        )
    }

    @Test
    fun I08_foreignCreatorUserRejected() {
        assertFalse(
            evaluateSelf(
                descriptor(isolatedPackage, userScope = 10),
                isolatedPackage
            ) is CrossIdentitySafety.ExactCandidate
        )
    }

    @Test
    fun I09_differentIssueTokenRejected() {
        val result =
            PendingIntentIdentityComparator.evaluateSafety(
                descriptor(isolatedPackage),
                descriptor(
                    isolatedPackage,
                    token = "issue-token-b"
                ),
                lineage(),
                lineage(token = "issue-token-b"),
                expectedCreatorPackage = isolatedPackage
            )

        assertTrue(
            result is CrossIdentitySafety.TargetMismatch
        )
    }

    @Test
    fun I10_differentGenerationRejected() {
        val key = descriptor(isolatedPackage)

        val result =
            PendingIntentIdentityComparator.evaluateSafety(
                key,
                key,
                lineage(generation = 3),
                lineage(generation = 4),
                expectedCreatorPackage = isolatedPackage
            )

        assertTrue(
            result is CrossIdentitySafety.UnsafeAlias
        )
    }

    @Test
    fun I11_legacyAliasRejected() {
        val legacy = descriptor(isolatedPackage).copy(
            intentDataUri = null,
            isLegacyV1Alias = true
        )

        assertFalse(
            evaluateSelf(
                legacy,
                isolatedPackage
            ) is CrossIdentitySafety.ExactCandidate
        )
    }

    @Test
    fun I12_defaultContractPreserved() {
        val key = descriptor(releasePackage)
        val occurrence = lineage()

        assertTrue(
            PendingIntentIdentityComparator.evaluateSafety(
                key,
                key,
                occurrence,
                occurrence
            ) is CrossIdentitySafety.ExactCandidate
        )

        val isolated = descriptor(isolatedPackage)

        assertFalse(
            PendingIntentIdentityComparator.evaluateSafety(
                isolated,
                isolated,
                occurrence,
                occurrence
            ) is CrossIdentitySafety.ExactCandidate
        )
    }
}
