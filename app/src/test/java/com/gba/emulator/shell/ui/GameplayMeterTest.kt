package com.gba.emulator.shell.ui

import com.gba.emulator.shell.EmulationFramePacer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GameplayMeterTest {
    @Test fun catchUpKeepsTheNewestPictureAndNeverSuppressesInputOrRebind() {
        for (count in 1..8) {
            val selected = (0 until count).filter { shouldPresentFrame(it, count, null, true) }
            assertEquals(listOf(count - 1), selected)
            for (index in 0 until count) {
                assertTrue(shouldPresentFrame(index, count, 0L, true))
                assertTrue(shouldPresentFrame(index, count, null, false))
            }
        }
    }

    @Test fun slowFastForwardBatchesKeepDisplayingWhileTheEngineCatchesUp() {
        fun displayed(frameNs: Long): List<Int> {
            var elapsed = 0L
            return (0 until 4).filter { index ->
                elapsed += frameNs
                shouldPresentFrame(index, 4, null, true, elapsed).also { if (it) elapsed = 0L }
            }
        }
        assertEquals(listOf(3), displayed(3_000_000L))
        assertEquals(listOf(1, 3), displayed(8_000_000L))
        assertEquals(listOf(0, 1, 2, 3), displayed(17_000_000L))
        assertEquals(workTargetNs(1) / 2, workTargetNs(2))
        assertEquals(workTargetNs(4), workTargetNs(Int.MAX_VALUE))
    }

    @Test fun blockedConsumerIsIndependentFromGuestProgress() {
        val meter = GameplayMeter(0)
        val step = EmulationFramePacer.GBA_FRAME_NS
        repeat(60) { meter.complete((it + 1) * step, 9_000_000) }
        meter.presentation.record(PresentResult.LockFailed, 5 * step, step, 0, 0)
        repeat(57) { meter.presentation.skip() }
        val stalled = meter.snapshot(60 * step, "1×", "Sync", 0, null, 0, 0, 0)
        assertEquals(59.7275, stalled.guestFps, 0.001)
        assertEquals(0.0, stalled.presentationFps, 0.0)
        assertEquals(0L, stalled.stalls)
        assertEquals(1L, stalled.presentation.stalls)
        assertEquals(57L, stalled.presentation.skipped)
        assertEquals(1L, stalled.presentation.failed)
        assertNull(stalled.lastInputToPostMicros)
        meter.presentation.record(PresentResult.Posted, 61 * step, 60 * step, 1_000_000, 2_000_000)
        val recovered = meter.snapshot(62 * step, "1×", "Sync", 0, null, 0, 0, 0)
        assertEquals(1L, recovered.posted)
        assertEquals(1L, recovered.presentation.stalls)
        assertEquals(step / 1000, recovered.lastInputToPostMicros!!)
        assertEquals(1000L, recovered.presentation.lock.p95)
        assertEquals(2000L, recovered.presentation.draw.p99)
        assertTrue(recovered.report().contains("proxy"))
    }

    @Test fun percentileWindowEvictsOutliersAfter600Samples() {
        val times = TimingWindow()
        repeat(10) { times.add(1_000_000_000) }
        repeat(90) { times.add(1_000_000) }
        assertEquals(1_000_000L, times.summary().p95)
        repeat(600) { times.add((it + 1) * 1_000L) }
        assertEquals(Percentiles(570, 594), times.summary())
    }

    @Test fun silenceMatchesClockWithoutRoundingDrift() {
        val clock = SilentFrameClock()
        val cycles = EmulationFramePacer.CYCLES_PER_FRAME
        val frames = 60 * 60 * 60
        val samples = (1..frames).sumOf { clock.advance(cycles).toLong() }
        assertEquals(cycles * frames / 512L, samples)
        assertTrue(clock.zeros.all { it.toInt() == 0 })
    }

    @Test fun sixtyAnd120HzOfferSameHourOfGuestSlotsAndBoundedRecovery() {
        for (hz in listOf(60, 120)) {
            val pacer = EmulationFramePacer()
            val slots = (0..3600 * hz).sumOf { pacer.onWake(it * 1_000_000_000L / hz).slotsDue }
            assertEquals((3600 * EmulationFramePacer.TARGET_FPS).toInt(), slots)
            assertEquals(4, pacer.onWake(3602_000_000_000L).slotsDue)
            assertEquals(1, pacer.onWake(3602_000_000_000L + EmulationFramePacer.GBA_FRAME_NS).slotsDue)
        }
    }

    @Test fun integerScaleFallsBackToFitOnSmallSurfaces() {
        assertEquals(3f, viewportScale(950, 710, true), 0f)
        assertEquals(950f / 240f, viewportScale(950, 710, false), 0f)
        assertEquals(0.5f, viewportScale(240, 80, true), 0f)
    }

    @Test fun delayedPostsCannotReenableInputAfterSurfaceRecreationOrGameReset() {
        val gate = PresentationGate<Any>()
        val holder = Any()
        gate.bind(holder)
        val old = checkNotNull(gate.binding)
        gate.post(old, 0)
        assertEquals(0, gate.presented.value!!)
        gate.unbind(holder)
        assertNull(gate.presented.value)
        gate.bind(holder)
        gate.post(old, 0)
        assertNull(gate.presented.value)
        val current = checkNotNull(gate.binding)
        gate.post(current, 0)
        assertEquals(0, gate.presented.value!!)
        gate.invalidate(1)
        gate.post(current, 0)
        assertNull(gate.presented.value)
        gate.post(current, 1)
        gate.unbind(Any())
        assertEquals(1, gate.presented.value!!)
    }
}
