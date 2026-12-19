package com.gba.emulator.shell

import com.gba.emulator.shell.ui.LoopSample
import com.gba.emulator.shell.ui.MINUTE_NS
import com.gba.emulator.shell.ui.SOAK_NS
import com.gba.emulator.shell.ui.SoakProgress
import com.gba.emulator.shell.ui.validatedTrace
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DiagnosticsTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun scratchCheckLeavesSiblingDataUntouched() {
        val untouched = temporary.newFile("private")
        untouched.writeText("sentinel")
        exerciseCartridgeStore(temporary.root)
        assertEquals("sentinel", untouched.readText())
        assertEquals(listOf(untouched), temporary.root.listFiles()!!.toList())
    }

    @Test fun baselineFlagsSlowdownDivergenceAndSaveFailure() {
        val good = ProbeResult("fixture1", 60.0, 15000, 18000, 12L, true)
        assertTrue(good.compareToBaseline(good).startsWith("No regression"))
        assertTrue(good.copy(fps = 30.0).compareToBaseline(good).contains("throughput"))
        assertTrue(good.copy(p95Us = 25000).compareToBaseline(good).contains("p95"))
        assertTrue(good.copy(output = 0).compareToBaseline(good).contains("output"))
        assertTrue(good.copy(savesOk = false).compareToBaseline(good).contains("save"))
        assertTrue(good.copy(workload = "fixture2").compareToBaseline(good).contains("skipped"))
    }

    @Test fun soakOnlyCountsActiveTimeAndStopsAfterHour() {
        var run = SoakProgress(active = true)
        repeat(2) { visit ->
            repeat(3600) { i ->
                val tick = i + 1L
                val sample = LoopSample(visit + 1L, tick * 500_000_000, tick * 30, tick * 29, tick, tick, 0)
                run = run.advance(sample, 1, 120, 42)
                assertEquals(run, run.advance(sample, 1, 120, 42))
            }
            // Only persisted totals survive a process restart.
            run = run.copy(previous = null)
        }
        assertFalse(run.active)
        assertEquals(2, run.segments)
        assertEquals(SOAK_NS, run.elapsed)
        assertEquals(30 * MINUTE_NS, run.longest)
        assertEquals(216000L, run.guest)
        assertEquals(208800L, run.posted)
        assertEquals(7200L, run.gaps)
        assertEquals(60, run.trace.count { it == '\n' })
        assertEquals(run.trace, validatedTrace(run.trace))
        assertEquals(run, run.advance(LoopSample(5, MINUTE_NS, 1, 1, 1, 1, 1), 0, 0, 0))
    }

    @Test fun checkpointCannotInjectUnreviewedText() {
        listOf("content://secrets", "/sdcard/game.gba", "serial=1234", "token=abc", "1".repeat(12001),
            "0,0\n".repeat(61)).forEach { assertTrue(validatedTrace(it).isEmpty()) }
    }
}
