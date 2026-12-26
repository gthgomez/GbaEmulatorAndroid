package com.gba.emulator.shell.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ScanlinePlacementTest {
    @Test fun fractionalLcdRowsFollowTheFinalBitmapBounds() {
        // An independent pixel-centre lookup must change rows on each boundary.
        for (height in 320..4096) {
            fun sample(y: Int) = (2 * y + 1) * 160 / (2 * height)
            var previous = 0
            for (row in 0 until 160) {
                val end = lcdRowEnd(row, height)
                assertTrue(end >= previous + 2)
                assertEquals(row, sample(end - 1))
                assertEquals(row + 1, sample(end))
                previous = end
            }
            assertEquals(height, previous)
        }
    }
}
