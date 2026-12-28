package com.sysadmindoc.alarmclock.domain

import javax.inject.Inject
import javax.inject.Singleton

enum class ProductionSchedulingRoute {
    LEGACY_ONLY,
    OWNER_EXCLUSIVE
}

/**
 * Central, immutable production scheduling route authority for MAIN_ALARM_SLOT operations.
 *
 * Default: [ProductionSchedulingRoute.LEGACY_ONLY].
 * Immutable by contract: no runtime mutable flags, DataStore toggles, or automatic Owner activation.
 * [CONFIGURED_ROUTE] alone permits the Owner route, and changing it needs the approval of a person. [OwnerRouteAdmission]
 * can only hold a phone back on the Legacy route until its alarms are ready; it cannot open the Owner route by itself.
 */
@Singleton
class ProductionSchedulingRouteAuthority internal constructor(internal val configuredRoute: ProductionSchedulingRoute) {
    @Inject
    constructor() : this(CONFIGURED_ROUTE)

    /** Does not change while the process lives, so that no operation sees two routes. */
    val currentRoute: ProductionSchedulingRoute
        get() = if (configuredRoute == ProductionSchedulingRoute.OWNER_EXCLUSIVE && OwnerRouteAdmission.isAdmitted) {
            ProductionSchedulingRoute.OWNER_EXCLUSIVE
        } else {
            ProductionSchedulingRoute.LEGACY_ONLY
        }

    fun isOwnerRouteActive(): Boolean = currentRoute == ProductionSchedulingRoute.OWNER_EXCLUSIVE

    /** An Owner build on a phone that has not been admitted yet. Never true with the production setting. */
    internal fun isWaitingForAdmission(): Boolean =
        configuredRoute == ProductionSchedulingRoute.OWNER_EXCLUSIVE && !isOwnerRouteActive()

    companion object {
        internal val CONFIGURED_ROUTE: ProductionSchedulingRoute = ProductionSchedulingRoute.LEGACY_ONLY
    }
}
