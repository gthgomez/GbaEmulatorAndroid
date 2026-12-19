package com.gba.emulator.shell

import java.time.LocalDateTime
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CartridgeCalendarTest {
    @Test fun mapsLocalCalendarAcrossLeapAndWeekBoundaries() {
        val midnight = LocalDateTime.of(2024, 2, 29, 0, 0)
        assertArrayEquals(byteArrayOf(24, 2, 28, 3, 23, 59, 59), cartridgeCalendar(midnight.minusSeconds(1)))
        assertArrayEquals(byteArrayOf(24, 2, 29, 4, 0, 0, 0), cartridgeCalendar(midnight))
        assertArrayEquals(byteArrayOf(24, 3, 3, 0, 0, 0, 0), cartridgeCalendar(midnight.plusDays(3)))
    }

    @Test fun fallsBackOutsideTheTwoDigitClockCentury() {
        val first = LocalDateTime.of(2000, 1, 1, 0, 0)
        val last = LocalDateTime.of(2099, 12, 31, 23, 59, 59)
        assertNull(cartridgeCalendar(first.minusSeconds(1)))
        assertArrayEquals(byteArrayOf(0, 1, 1, 6, 0, 0, 0), cartridgeCalendar(first))
        assertArrayEquals(byteArrayOf(99, 12, 31, 4, 23, 59, 59), cartridgeCalendar(last))
        assertNull(cartridgeCalendar(last.plusSeconds(1)))
    }
}
