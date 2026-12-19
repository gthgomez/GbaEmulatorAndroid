package com.gba.emulator.shell

import com.gba.emulator.shell.ui.*
import org.junit.Assert.*
import org.junit.Test

class SoakTraceTest {
    @Test fun carriesPostLossAcrossVisitsAndSamplesSeparateTimingWindows() {
        val a = LoopSample(7, MINUTE_NS, 3600, 3000, 0, 1, 2,
            50, 25, 100, 120, 200, 230, 5000)
        val first = SoakProgress(active = true).advance(a, 1, 120, 50)
        assertEquals("60,3600,3000,1,1,120,50,50,25,100,120,200,230,5000\n", first.trace)
        val second = first.advance(a.copy(elapsed = 2 * MINUTE_NS, skips = 53), 2, 60, 55)
        assertEquals(53L, second.skips)
        val restored = second.copy(previous = null).advance(a.copy(session = 8), -1, -1, -1)
        assertEquals(103L, restored.skips)
        assertEquals(50L, restored.postStalls)
        assertEquals(10000L, restored.noAudio)
        assertEquals(restored.trace, validatedTrace(restored.trace))
        assertTrue(restored.summary().contains("2 segments"))
        assertTrue(restored.summary().contains("longest 120s"))
        assertFalse(restored.summary().contains("continuous hour"))
    }

    @Test fun separatesAnUninterruptedHourFromCumulativePlay() {
        val sample = LoopSample(1, SOAK_NS / 2, 90000, 72000, 0, 0, 0)
        val start = SoakProgress(active = true).advance(sample, 1, 60, 25)
        assertTrue(start.advance(sample.copy(session = 2), 2, 60, 26).summary().contains("cumulative"))
        val single = start.advance(sample.copy(elapsed = SOAK_NS, guest = 180000, posted = 144000), 2, 60, 26)
        assertTrue(single.summary().contains("continuous hour"))
        assertTrue(single.summary().contains("50.00 guest fps"))
        assertTrue(single.summary().contains("40.00 posts/s"))
        assertEquals(single, single.advance(sample, 1, 120, 50))
    }
}
