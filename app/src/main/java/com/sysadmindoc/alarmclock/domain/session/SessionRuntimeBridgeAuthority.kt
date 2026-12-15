package com.sysadmindoc.alarmclock.domain.session

import androidx.annotation.VisibleForTesting
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Central, immutable authority governing whether the Canonical Session Runtime Bridge
 * executes persistence/transitions (KNO-162 R3-P3-A).
 *
 * Production contract: always immutable OFF ([isBridgeActive] == false).
 * No mutable global flags, DataStore toggles, or public runtime switching APIs exist.
 * Separated from [com.sysadmindoc.alarmclock.domain.ProductionSchedulingRouteAuthority]
 * (KNO-228 MAIN_ALARM_SLOT).
 */
@Singleton
class SessionRuntimeBridgeAuthority private constructor(
    private val active: Boolean
) {
    @Inject
    constructor() : this(active = false)

    fun isBridgeActive(): Boolean = active

    companion object {
        @VisibleForTesting
        internal fun createTestActiveAuthority(): SessionRuntimeBridgeAuthority =
            SessionRuntimeBridgeAuthority(active = true)
    }
}
