package com.gba.emulator.shell

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EmulationFramePacerTest {
    @Test
    fun firstWakeConsumesOneSlot() {
        val pacer = EmulationFramePacer()
        val prime = pacer.onWake(0L)
        assertEquals(0, prime.slotsDue)
        val wake = pacer.onWake(EmulationFramePacer.GBA_FRAME_NS)
        assertEquals(1, wake.slotsDue)
        assertFalse(wake.behindSchedule)
    }

    @Test
    fun accumulatesPartialWallTimeBeforeSlot() {
        val pacer = EmulationFramePacer()
        pacer.onWake(0L)
        val half = EmulationFramePacer.GBA_FRAME_NS / 2
        val first = pacer.onWake(half)
        assertEquals(0, first.slotsDue)

        val second = pacer.onWake(half + EmulationFramePacer.GBA_FRAME_NS)
        assertEquals(1, second.slotsDue)
    }

    @Test
    fun highRefreshCatchesUpWithTwoSlots() {
        val pacer = EmulationFramePacer()
        pacer.onWake(0L)
        val wake = pacer.onWake(EmulationFramePacer.GBA_FRAME_NS * 2)
        assertEquals(2, wake.slotsDue)
        assertTrue(wake.behindSchedule)
    }

    @Test
    fun longStallIsCappedAtMaxCatchupSlots() {
        val pacer = EmulationFramePacer()
        pacer.onWake(0L)
        // A multi-second stall must not schedule an unbounded slot batch.
        val wake = pacer.onWake(EmulationFramePacer.GBA_FRAME_NS * 1000L)
        assertEquals(4, wake.slotsDue)
        assertTrue(wake.behindSchedule)
        assertEquals(EmulationFramePacer.GBA_FRAME_NS * 1000L, wake.wallDeltaNs)
        assertEquals(EmulationFramePacer.GBA_FRAME_NS * 996L, wake.discardedNs)
    }

    @Test
    fun resetClearsAccumulator() {
        val pacer = EmulationFramePacer()
        pacer.onWake(0L)
        pacer.onWake(EmulationFramePacer.GBA_FRAME_NS / 2)
        pacer.reset()
        pacer.onWake(0L)
        val wake = pacer.onWake(EmulationFramePacer.GBA_FRAME_NS)
        assertEquals(1, wake.slotsDue)
    }

    @Test
    fun repeatedUiJitterAndMissedDeadlinesKeepTheOriginalFractionalPhase() {
        val frame = EmulationFramePacer.GBA_FRAME_NS
        for (refresh in listOf(60, 120)) {
            val pacer = EmulationFramePacer()
            val speed = PlaybackSpeedController()
            var completed = 0L
            var lost = 0L
            var stalled = 0L
            var delayed = 0
            pacer.onWake(0)
            for (tick in 1..(refresh * 120)) {
                // Inject 0–2 ms wake jitter, a skipped refresh, and repeated
                // quarter-second producer stalls on the emulation dispatcher.
                if (tick % 109 == 0) continue
                if (tick % 997 == 0) stalled += 250_000_000L
                val now = tick * 1_000_000_000L / refresh + stalled + (tick % 3) * 1_000_000L
                val wake = pacer.onWake(now)
                val steps = speed.stepsForWallSlots(wake.slotsDue)
                assertTrue(steps in 0..2)
                if (wake.behindSchedule) delayed++
                lost += wake.discardedNs + (wake.slotsDue - steps) * frame
                completed += steps
                val phase = now - lost - completed * frame
                assertTrue(phase in 0 until frame)
                assertEquals(frame - phase, pacer.nanosUntilNextSlot(now))
            }
            assertTrue(delayed > 0 && lost > 0)
            // The admitted runtime remains within one frame of the exact
            // hardware cadence, independent of the number of display wakes.
            assertEquals(120 * EmulationFramePacer.TARGET_FPS,
                completed + (lost - stalled).toDouble() / frame, 1.0)
        }
    }
}
