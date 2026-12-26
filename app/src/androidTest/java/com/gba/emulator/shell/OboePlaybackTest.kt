package com.gba.emulator.shell

import android.os.Bundle
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Standalone process, before UI tests. Never request focus or emit a tone.
 * All gaps and overflow here are deliberate, not player-facing telemetry. */
@RunWith(AndroidJUnit4::class)
class OboePlaybackTest {
    @Test
    fun oboeStartsDrainsStopsAndReopens() {
        // Initialize the same native library normally loaded by the emulator.
        assertTrue(GbaRuntimeBridge.nativeEngineIdentity().isNotBlank())
        val first = ApuAudioEngine()
        val rival = ApuAudioEngine()
        try {
            first.setSteadyMusicEnabled(true)
            assertTrue("Oboe stream did not open", first.start())
            val empty = awaitMetrics(first, "intentional starvation") {
                it.callbackCount > 0 && it.underrunCallbacks > 0 && it.underrunFrames > 0 &&
                    it.queuedFrames == 0L
            }
            assertTrue(empty.stream > 0 && empty.bufferFrames > 0 && empty.maxCallbackNanos > 0)
            assertTrue(first.start())
            assertFalse("two owners accepted at once", rival.start())
            assertEquals(empty.stream, first.metrics?.stream)
            // The ring is empty and only this producer can add data. A single
            // write exceeding its 8,192-frame capacity must drop exactly the tail.
            first.enqueueBatch(ShortArray((8192 + 17) * ApuAudioEngine.CHANNEL_COUNT))
            val drained = awaitMetrics(first, "bounded queue drain") {
                it.callbackCount > empty.callbackCount && it.queuedFrames == 0L &&
                    it.underrunFrames > empty.underrunFrames && it.trimmedFrames > 0
            }
            assertEquals(empty.stream, drained.stream)
            assertEquals(1L, drained.overflowEvents)
            assertEquals(17L, drained.droppedFrames)
            assertEquals(0L, first.framesWithoutStream)
            // Pass silent data through each real callback path without opening
            // replacement streams or sending an audible signal to the device.
            first.setSteadyMusicEnabled(false)
            for (rate in listOf(2, 3, 4, 1)) {
                first.setPlaybackRateMultiplier(rate.toFloat())
                val before = checkNotNull(first.metrics)
                first.enqueueBatch(ShortArray(512 * rate * ApuAudioEngine.CHANNEL_COUNT))
                val after = awaitMetrics(first, "drain at ${rate}x") {
                    it.callbackCount > before.callbackCount && it.queuedFrames == 0L
                }
                assertEquals(drained.stream, after.stream)
                assertEquals(drained.droppedFrames, after.droppedFrames)
            }
            first.stop()
            assertNull(first.metrics)
            first.enqueueBatch(shortArrayOf(0, 0))
            assertEquals(1L, first.framesWithoutStream)
            assertTrue(rival.start())
            first.stop()
            val reopened = awaitMetrics(rival, "callbacks after ownership change") { it.callbackCount >= 2 }
            assertTrue(reopened.stream > drained.stream)
            assertEquals(0L, reopened.overflowEvents)
            assertEquals(0L, reopened.trimmedFrames)
            rival.stop()
            assertTrue(first.start())
            val resumed = awaitMetrics(first, "callbacks after resume") { it.callbackCount >= 2 }
            assertTrue(resumed.stream > reopened.stream)
            InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
                putString("oboe", "synthetic interruptions only. drained=$drained reopened=$reopened resumed=$resumed")
            })
        } finally {
            first.stop()
            rival.stop()
        }
    }

    private fun awaitMetrics(
        audio: ApuAudioEngine,
        condition: String,
        ready: (ApuAudioEngine.Metrics) -> Boolean,
    ): ApuAudioEngine.Metrics {
        val deadline = SystemClock.elapsedRealtime() + 10_000
        do {
            val metrics = checkNotNull(audio.metrics) { "Stream stopped before $condition" }
            if (ready(metrics)) return metrics
            SystemClock.sleep(10)
        } while (SystemClock.elapsedRealtime() < deadline)
        error("Timed out waiting for $condition. Last metrics ${audio.metrics}")
    }
}
