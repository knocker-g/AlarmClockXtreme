package com.sysadmindoc.alarmclock.domain

import com.sysadmindoc.alarmclock.data.local.entity.AlarmSessionEntity

sealed class DeadlineEvaluationResult {
    object ValidActive : DeadlineEvaluationResult()
    data class ExpiredTimeout(val reason: String) : DeadlineEvaluationResult()
}

/**
 * Single source of truth for Session Absolute Timeout Deadline Evaluation (KNO-38 / KNO-163 P3-B).
 *
 * Enforces:
 * 1. Boot Identity Rule: Same-boot sessions require `session.bootCount == currentBootCount`. Boot count mismatches yield `REBOOT_BOOT_COUNT_INVALID_OR_MISMATCHED`.
 * 2. Monotonic Glitch & Monotonic Timeout: Same-boot monotonic elapsed time `elapsedMs >= FIVE_HOURS_MS` yields `MONOTONIC_TIMEOUT`.
 * 3. Wall-Clock Absolute Cap: Wall clock reaching or exceeding `session.absoluteDeadlineEpochMs` yields `ABSOLUTE_DEADLINE_EXCEEDED`.
 * 4. Wall-Clock Backward Jump: Wall clock rolling back prior to `session.createdAtEpochMs` yields `WALL_CLOCK_BACKWARD_JUMP`.
 */
object SessionDeadlineEvaluator {

    private const val FIVE_HOURS_MS = 5 * 3600 * 1000L

    fun evaluate(
        session: AlarmSessionEntity,
        currentWallClockMs: Long,
        currentElapsedRealtimeMs: Long,
        currentBootCount: Long
    ): DeadlineEvaluationResult {
        // 1. Strict Boot Identity Rule (Both MUST be valid >0L and identical)
        if (session.bootCount <= 0L || currentBootCount <= 0L || session.bootCount != currentBootCount) {
            return DeadlineEvaluationResult.ExpiredTimeout("REBOOT_BOOT_COUNT_INVALID_OR_MISMATCHED")
        }

        // 2. Same-Boot Monotonic Elapsed & Glitch Check
        if (session.createdElapsedRealtimeMs > 0L) {
            val elapsedMs = currentElapsedRealtimeMs - session.createdElapsedRealtimeMs
            if (elapsedMs < 0L) {
                return DeadlineEvaluationResult.ExpiredTimeout("MONOTONIC_CLOCK_GLITCH")
            }
            if (elapsedMs >= FIVE_HOURS_MS) {
                return DeadlineEvaluationResult.ExpiredTimeout("MONOTONIC_TIMEOUT")
            }
        }

        // 3. Wall-Clock Absolute Cap (5-hour cap from session creation)
        if (currentWallClockMs >= session.absoluteDeadlineEpochMs) {
            return DeadlineEvaluationResult.ExpiredTimeout("ABSOLUTE_DEADLINE_EXCEEDED")
        }

        // 4. Wall-Clock Backward Discontinuity Detection
        if (currentWallClockMs < session.createdAtEpochMs) {
            return DeadlineEvaluationResult.ExpiredTimeout("WALL_CLOCK_BACKWARD_JUMP")
        }

        return DeadlineEvaluationResult.ValidActive
    }
}
