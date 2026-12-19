package com.gba.emulator.shell

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DiagnosticProbeTest {
    @Test
    fun syntheticReplayRepeatsAndRejectsDamage() {
        val cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        assertThrows(CancellationException::class.java) {
            DiagnosticProbe.run(cache) { if (it == 2) throw CancellationException() }
        }
        val a = DiagnosticProbe.run(cache) {}
        val b = DiagnosticProbe.run(cache) {}
        assertTrue(a.savesOk && b.savesOk)
        assertTrue(a.fps > 0 && a.p95Us in 1..a.p99Us)
        assertEquals(a.workload, b.workload)
        assertEquals(a.output, b.output)
        assertEquals(a.machine, b.machine)
    }
}
