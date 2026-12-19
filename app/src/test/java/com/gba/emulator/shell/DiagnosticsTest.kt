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
        val good = ProbeResult("fixture1", 2_000_000_000L, 15000, 18000, 12L, true)
        assertTrue(good.compareToBaseline(good).startsWith("No regression"))
        assertTrue(good.copy(timedNs = 4_000_000_000L).compareToBaseline(good).contains("throughput"))
        assertTrue(good.copy(p95Us = 25000).compareToBaseline(good).contains("p95"))
        assertTrue(good.copy(output = 0).compareToBaseline(good).contains("output"))
        assertTrue(good.copy(savesOk = false).compareToBaseline(good).contains("save"))
        assertTrue(good.copy(workload = "fixture2").compareToBaseline(good).contains("skipped"))
    }

    private val build = ProbeBuild(42, "a".repeat(40), "b".repeat(40) + " development lock=" + "c".repeat(40),
        35, "arm64-v8a", "debug")
    private val probe = ProbeResult("fixture1", 1_999_999_999L, 15000, 18000, -12L, true, Long.MIN_VALUE)

    @Test fun selectedProbeKeepsExactEvidenceAcrossUpdatesAndRejectsChangedRuntime() {
        val baseline = ProbeBaseline.select(build, probe)
        val saved = checkNotNull(ProbeBaseline.decode(baseline.encode()))
        assertEquals(baseline, saved)
        val newer = build.copy(version = 43, app = "d".repeat(40), engine = build.engine.replace('b', 'e'))
        val report = saved.report(probe, newer)
        assertTrue(report.startsWith("No regression"))
        assertTrue(report.contains(build.app) && report.contains(build.engine))
        assertTrue(report.contains("1999999999 ns") && report.contains("15000/18000"))
        assertTrue(report.contains(probe.workloadDigest))
        assertTrue(saved.report(probe.copy(workload = "fixture2"), newer).contains("skipped"))
        assertTrue(saved.report(probe.copy(machine = 22), newer).contains("machine hash changed"))
        for (changed in listOf(build.copy(api = 36), build.copy(type = "release"),
            build.copy(arch = "x86_64"), build.copy(arch = "unavailable"))) {
            assertTrue(saved.report(probe, changed).contains("skipped"))
        }
        assertEquals("arm64-v8a", probeArchitecture("aarch64"))
        assertEquals("unavailable", probeArchitecture("/sdcard/game.gba"))
    }

    @Test fun damagedOrUntrustedBaselineNeverEntersReport() {
        val selected = ProbeBaseline.select(build, probe)
        val raw = selected.encode()
        for (invalid in listOf(raw + "|token", raw.replace(build.engine, "content://private"),
            raw.replace(build.app, "/sdcard/game.gba"), raw.replace("debug", "debug\nsecret"),
            raw.replace("arm64-v8a", "serial=1234"), raw.replace(probe.workloadDigest, "secret"),
            selected.copy(timedNs = 0).encode(), selected.copy(p99 = 2).encode(), "x".repeat(513))) {
            assertEquals(null, ProbeBaseline.decode(invalid))
        }
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            ProbeBaseline.select(build, probe.copy(savesOk = false))
        }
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
