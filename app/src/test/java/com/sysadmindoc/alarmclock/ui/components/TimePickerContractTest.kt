package com.sysadmindoc.alarmclock.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TimePickerContractTest {

    @Test
    fun `TimePickerValue handles 00 00 and 23 59 boundary values`() {
        val midnight = TimePickerValue(0, 0)
        assertEquals(0, midnight.hour)
        assertEquals(0, midnight.minute)
        assertFalse(midnight.isPm)

        val endOfDay = TimePickerValue(23, 59)
        assertEquals(23, endOfDay.hour)
        assertEquals(59, endOfDay.minute)
        assertTrue(endOfDay.isPm)
    }

    @Test
    fun `TimePickerValue handles 12 AM and 12 PM conversions accurately`() {
        val midnight = TimePickerValue.from12Hour(12, 0, isPm = false)
        assertEquals(0, midnight.hour)
        assertEquals(0, midnight.minute)
        assertFalse(midnight.isPm)

        val noon = TimePickerValue.from12Hour(12, 0, isPm = true)
        assertEquals(12, noon.hour)
        assertEquals(0, noon.minute)
        assertTrue(noon.isPm)

        val am1 = TimePickerValue.from12Hour(1, 30, isPm = false)
        assertEquals(1, am1.hour)
        assertEquals(30, am1.minute)
        assertFalse(am1.isPm)

        val pm11 = TimePickerValue.from12Hour(11, 45, isPm = true)
        assertEquals(23, pm11.hour)
        assertEquals(45, pm11.minute)
        assertTrue(pm11.isPm)
    }

    @Test
    fun `TimePickerValue 12h and 24h display hour equivalence`() {
        val midnight = TimePickerValue(0, 15)
        assertEquals(0, midnight.displayHour(is24Hour = true))
        assertEquals(12, midnight.displayHour(is24Hour = false))

        val noon = TimePickerValue(12, 30)
        assertEquals(12, noon.displayHour(is24Hour = true))
        assertEquals(12, noon.displayHour(is24Hour = false))

        val lateEvening = TimePickerValue(23, 59)
        assertEquals(23, lateEvening.displayHour(is24Hour = true))
        assertEquals(11, lateEvening.displayHour(is24Hour = false))
    }

    @Test
    fun `CyclicWheelMath wraps negative and multi-revolution indices bidirectionally`() {
        // 24h hours
        assertEquals(23, CyclicWheelMath.wrapIndex(-1, 24))
        assertEquals(0, CyclicWheelMath.wrapIndex(24, 24))
        assertEquals(23, CyclicWheelMath.wrapIndex(24 * 3 - 1, 24))

        // 12h hours (list 1..12 mapped to indices 0..11)
        val hours12 = (1..12).toList()
        assertEquals(12, hours12[CyclicWheelMath.wrapIndex(-1, hours12.size)])
        assertEquals(1, hours12[CyclicWheelMath.wrapIndex(12, hours12.size)])

        // Minutes 0..59
        assertEquals(59, CyclicWheelMath.wrapIndex(-1, 60))
        assertEquals(0, CyclicWheelMath.wrapIndex(60, 60))
    }

    @Test
    fun `CyclicWheelMath nearestVirtualCenterIndex takes shortest cyclic step across boundaries`() {
        val centerAt00 = CyclicWheelMath.initialCenterIndex(0, 24)
        val stepBackTo23 = CyclicWheelMath.nearestVirtualCenterIndex(centerAt00, 23, 24)
        assertEquals(centerAt00 - 1, stepBackTo23)
        assertEquals(23, CyclicWheelMath.wrapIndex(stepBackTo23, 24))

        val centerAt23 = CyclicWheelMath.initialCenterIndex(23, 24)
        val stepForwardTo00 = CyclicWheelMath.nearestVirtualCenterIndex(centerAt23, 0, 24)
        assertEquals(centerAt23 + 1, stepForwardTo00)
        assertEquals(0, CyclicWheelMath.wrapIndex(stepForwardTo00, 24))

        val minuteCenterAt00 = CyclicWheelMath.initialCenterIndex(0, 60)
        val minuteBackTo59 = CyclicWheelMath.nearestVirtualCenterIndex(minuteCenterAt00, 59, 60)
        assertEquals(minuteCenterAt00 - 1, minuteBackTo59)
    }

    @Test
    fun `12h hour wrap preserves AM and PM independently`() {
        val twelvePm = TimePickerValue(12, 15)
        val wrappedForwardPm = TimePickerValue.from12Hour(1, twelvePm.minute, twelvePm.isPm)
        assertEquals(TimePickerValue(13, 15), wrappedForwardPm)

        val oneAm = TimePickerValue(1, 15)
        val wrappedBackwardAm = TimePickerValue.from12Hour(12, oneAm.minute, oneAm.isPm)
        assertEquals(TimePickerValue(0, 15), wrappedBackwardAm)
    }

    @Test
    fun `initial time 07 30 preserves exact values in 12h and 24h modes without drift`() {
        val initialTime = TimePickerValue(7, 30)

        assertEquals(7, initialTime.displayHour(is24Hour = true))
        assertEquals(30, initialTime.minute)

        assertEquals(7, initialTime.displayHour(is24Hour = false))
        assertEquals(30, initialTime.minute)
        assertFalse(initialTime.isPm)

        val reconstructed = TimePickerValue.from12Hour(
            displayHour = initialTime.displayHour(is24Hour = false),
            minute = initialTime.minute,
            isPm = initialTime.isPm
        )
        assertEquals(initialTime, reconstructed)
    }
}
