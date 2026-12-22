package com.sysadmindoc.alarmclock.ui.alarmfiring

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FiringSwipePolicyTest {
    @Test
    fun hybridUsesButtonsWithTouchExploration() {
        assertTrue(allowFiringSwipe("hybrid", quick = false, touchExploration = false))
        assertFalse(allowFiringSwipe("hybrid", quick = false, touchExploration = true))
    }

    @Test
    fun quickAndCanonicalAlwaysRetainButtons() {
        for (mode in listOf("buttons", "hybrid", "swipe")) {
            assertTrue(showFiringButtons(mode, quick = true, canonical = false))
            assertTrue(showFiringButtons(mode, quick = true, canonical = true))
            assertTrue(showFiringButtons(mode, quick = false, canonical = true))
        }
        assertFalse(showFiringButtons("swipe", quick = false, canonical = false))
    }

    @Test
    fun explicitModesAndQuickKeepTheirBehavior() {
        for (exploring in listOf(true, false)) {
            assertFalse(allowFiringSwipe("buttons", false, exploring))
            assertTrue(allowFiringSwipe("swipe", false, exploring))
            for (mode in listOf("buttons", "hybrid", "swipe")) {
                assertFalse(allowFiringSwipe(mode, true, exploring))
            }
        }
    }
}
