package com.gba.emulator.shell.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ScanlinePlacementTest {
    @Test fun onlyExactRecentPicturesInTheSameSessionCanBeReused() {
        val displayed = PostedPixels()
        val first = ShortArray(240 * 160)
        val next = first.clone()
        val meter = PresentationMeter(0L)
        fun matches(now: Long = 16_700_000L) = displayed.matches(next, meter, false, true, now)
        assertTrue(!matches())
        val spare = displayed.replace(first, meter, false, true, 0L)
        spare.fill(4)
        assertTrue(matches())
        assertTrue(!matches(25_000_000L))
        assertTrue(!displayed.matches(next, meter, true, true, 1L))
        assertTrue(!displayed.matches(next, meter, false, false, 1L))
        assertTrue(!displayed.matches(next, PresentationMeter(0L), false, true, 1L))
        next[next.lastIndex] = 1
        assertTrue(!matches())
        assertTrue(displayed.replace(next, meter, false, true, 17_000_000L) === first)
        assertTrue(matches(35_000_000L))
        displayed.invalidate()
        assertTrue(!matches(35_000_000L))
        meter.reuse()
        val values = meter.snapshot(1L)
        assertTrue(values.reused == 1L && values.posted == 0L && values.skipped == 0L)
    }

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
