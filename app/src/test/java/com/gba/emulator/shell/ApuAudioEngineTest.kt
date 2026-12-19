package com.gba.emulator.shell

import android.media.AudioManager
import com.gba.emulator.shell.ui.AudioFocusLease
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * Host-level regression coverage for [ApuAudioEngine]'s lifecycle serialization.
 *
 * Emulation pushes audio from a background dispatcher while the lifecycle observer starts/stops
 * the stream on the main thread. These tests use [ApuAudioEngine.Driver] to prove the engine
 * never lets two native calls overlap (the pre-fix race: a concurrent stop() freeing the native
 * holder while enqueue() copies into it), and that a paused engine never pushes into a stopped
 * stream.
 */
class ApuAudioEngineTest {

    /** Records call counts and flags any overlapping (re-entrant) native call. */
    private class FakeDriver : ApuAudioEngine.Driver {
        private val inFlight = AtomicInteger(0)
        @Volatile
        var overlapDetected = false
            private set
        val totalCalls = AtomicInteger(0)
        val startCalls = AtomicInteger(0)
        val stopCalls = AtomicInteger(0)
        val enqueueCalls = AtomicInteger(0)
        @Volatile
        var lastSteadyMusic: Boolean? = null
        @Volatile
        var lastPlaybackRate: Float? = null

        var failed = false
        var canStart = true

        var counters: ApuAudioEngine.Metrics? = null
        override fun metrics() = counters

        override fun streamFailed() = failed

        override fun startStream(steadyMusic: Boolean, rate: Float): Boolean {
            enter()
            startCalls.incrementAndGet()
            if (!canStart) return false
            failed = false
            lastSteadyMusic = steadyMusic
            lastPlaybackRate = rate
            return true
        }

        override fun stopStream() {
            enter()
            stopCalls.incrementAndGet()
            // stop() frees the native holder, which owns the stream settings: model that so the
            // settings-survival test cannot pass on stale values.
            lastSteadyMusic = null
            lastPlaybackRate = null
        }

        override fun enqueue(samples: ShortArray, size: Int): Boolean {
            enter()
            enqueueCalls.incrementAndGet()
            return !failed
        }

        override fun availableFrames(): Int {
            enter()
            return 0
        }

        override fun playbackUnderruns(): Int {
            enter()
            return 0
        }

        override fun setSteadyMusicEnabled(enabled: Boolean) {
            enter()
            lastSteadyMusic = enabled
        }

        override fun setPlaybackRateMultiplier(multiplier: Float) {
            enter()
            lastPlaybackRate = multiplier
        }

        private fun enter() {
            totalCalls.incrementAndGet()
            if (inFlight.incrementAndGet() > 1) {
                overlapDetected = true
            }
            try {
                // Widen the race window so an unsynchronized engine reliably overlaps.
                Thread.sleep(0, 200_000)
            } finally {
                inFlight.decrementAndGet()
            }
        }
    }

    @Test
    fun stopTearsDownStreamAndAllowsRestart() {
        val driver = FakeDriver()
        val engine = ApuAudioEngine(driver)

        assertTrue(engine.start())
        assertEquals(1, driver.startCalls.get())

        engine.stop()
        assertEquals(1, driver.stopCalls.get())

        assertTrue(engine.start())
        assertEquals(2, driver.startCalls.get())
    }

    @Test
    fun stoppedEngineRejectsEnqueue() {
        val driver = FakeDriver()
        val engine = ApuAudioEngine(driver)

        // Never started: nothing reaches the native stream.
        engine.enqueueBatch(ShortArray(4) { 1 }, 4)
        assertEquals(0, driver.enqueueCalls.get())

        assertTrue(engine.start())
        val primed = driver.enqueueCalls.get()
        engine.stop()

        engine.enqueueBatch(ShortArray(4) { 1 }, 4)
        assertEquals("no audio may be pushed to a stopped stream", primed, driver.enqueueCalls.get())
    }

    @Test
    fun concurrentLifecycleAndFrameAudioCallsAreSerialized() {
        val driver = FakeDriver()
        val engine = ApuAudioEngine(driver)
        val threads = (0 until 8).map { worker ->
            Thread {
                repeat(300) { i ->
                    when ((worker + i) % 8) {
                        0 -> engine.start()
                        1 -> engine.stop()
                        2 -> engine.enqueueBatch(ShortArray(4) { 7 }, 4)
                        3 -> engine.setSteadyMusicEnabled(i % 2 == 0)
                        4 -> engine.setPlaybackRateMultiplier(1f)
                        5 -> engine.availableFrames
                        6 -> engine.playbackUnderruns
                        else -> engine.start()
                    }
                }
            }
        }

        threads.forEach { it.start() }
        threads.forEach { it.join() }

        assertTrue("the concurrency test must actually exercise the driver", driver.totalCalls.get() > 0)
        assertFalse("native audio calls must never overlap", driver.overlapDetected)
    }

    @Test
    fun startReappliesConfiguredStreamSettings() {
        val driver = FakeDriver()
        val engine = ApuAudioEngine(driver)

        assertTrue(engine.start())
        engine.setSteadyMusicEnabled(true)
        engine.setPlaybackRateMultiplier(2f)

        // A pause tears the native holder down; the rebuilt stream must inherit the last
        // configured mode instead of silently reverting to defaults.
        engine.stop()
        assertTrue(engine.start())
        assertTrue("steady music must survive a stream restart", driver.lastSteadyMusic == true)
        assertEquals(2f, driver.lastPlaybackRate!!, 0f)
    }

    @Test
    fun failedReopenCanBeRetriedWithoutEnqueueingIntoClosedStream() {
        val driver = FakeDriver()
        val engine = ApuAudioEngine(driver)
        assertTrue(engine.start())
        driver.failed = true
        driver.canStart = false
        assertFalse(engine.start())
        assertEquals(1, driver.stopCalls.get())
        engine.enqueueBatch(ShortArray(4))
        assertEquals(0, driver.enqueueCalls.get())
        driver.canStart = true
        assertTrue(engine.start())
        assertEquals(3, driver.startCalls.get())
        assertEquals(2L, engine.framesWithoutStream)
        engine.enqueueBatch(ShortArray(4))
        assertEquals(1, driver.enqueueCalls.get())
    }

    @Test
    fun enqueueBatchRejectsOddShortCount() {
        val driver = FakeDriver()
        val engine = ApuAudioEngine(driver)
        assertTrue(engine.start())
        try {
            engine.enqueueBatch(ShortArray(4) { 1 }, 3)
            fail("stereo PCM16 requires an even short count")
        } catch (expected: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun duplicateStartAndReopenKeepOneStreamAndCumulativeDropouts() {
        val driver = FakeDriver()
        val engine = ApuAudioEngine(driver)
        engine.beginMeasurement()
        assertTrue(engine.start())
        assertTrue(engine.start())
        assertEquals(1, driver.startCalls.get())
        driver.counters = ApuAudioEngine.Metrics(1, 0, 3, 600, 2, 14, 0, 0)
        driver.failed = true
        assertTrue(engine.start())
        assertEquals(2, driver.startCalls.get())
        assertEquals(1, driver.stopCalls.get())
        driver.counters = ApuAudioEngine.Metrics(2, 1, 1, 12, 0, 0, 0, 0)
        assertEquals(4L, engine.totals().underruns)
        assertEquals(2L, engine.totals().overflows)
        engine.stop()
        engine.stop()
        assertEquals(2, driver.stopCalls.get())
        assertEquals(4L, engine.totals().underruns)
        engine.beginMeasurement()
        assertEquals(0L, engine.totals().underruns)
    }

    @Test
    fun disconnectIsHandledAtNextWallSlotAndOnlyFailedOpensBackOff() {
        val driver = FakeDriver()
        val audio = ApuAudioEngine(driver)
        val output = GameplayAudioOutput(audio)
        val slot = EmulationFramePacer.GBA_FRAME_NS
        assertTrue(output.update(true, 0))
        driver.failed = true
        assertTrue(output.update(true, slot))
        assertEquals(2, driver.startCalls.get())
        assertEquals(1, driver.stopCalls.get())
        audio.enqueueBatch(shortArrayOf(1, -1))
        assertEquals(0L, audio.framesWithoutStream)
        driver.failed = true
        driver.canStart = false
        assertFalse(output.update(true, 2 * slot))
        driver.canStart = true
        repeat(59) { assertTrue(output.update(true, (it + 3) * slot)) }
        assertEquals(3, driver.startCalls.get())
        assertTrue(output.update(true, 2 * slot + 1_000_000_000L))
        assertEquals(4, driver.startCalls.get())
        assertEquals(2, driver.stopCalls.get())
        driver.failed = true
        driver.canStart = false
        assertFalse(output.update(true, 63 * slot))
        output.update(false, 64 * slot)
        driver.canStart = true
        assertTrue(output.update(true, 65 * slot))
        assertEquals(6, driver.startCalls.get())
        audio.stop()
    }

    @Test
    fun delayedFocusTransientLossAndStaleCallbacksNeverDuplicateAudio() {
        val driver = FakeDriver()
        val output = GameplayAudioOutput(ApuAudioEngine(driver))
        val lease = AudioFocusLease()
        output.update(lease.initial(AudioManager.AUDIOFOCUS_REQUEST_DELAYED), 0)
        assertEquals(0, driver.startCalls.get())
        fun event(code: Int) = output.update(lease.change(code), 1)
        event(AudioManager.AUDIOFOCUS_GAIN)
        event(AudioManager.AUDIOFOCUS_GAIN)
        assertEquals(1, driver.startCalls.get())
        event(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        event(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        assertEquals(1, driver.stopCalls.get())
        event(AudioManager.AUDIOFOCUS_GAIN)
        event(AudioManager.AUDIOFOCUS_LOSS)
        event(AudioManager.AUDIOFOCUS_GAIN)
        assertEquals(2, driver.startCalls.get())
        assertEquals(2, driver.stopCalls.get())
        val denied = AudioFocusLease()
        assertFalse(denied.initial(AudioManager.AUDIOFOCUS_REQUEST_FAILED))
        assertFalse(denied.change(AudioManager.AUDIOFOCUS_GAIN))
        val next = AudioFocusLease()
        assertTrue(next.initial(AudioManager.AUDIOFOCUS_REQUEST_GRANTED))
        next.close()
        assertFalse(next.change(AudioManager.AUDIOFOCUS_GAIN))
    }
}
