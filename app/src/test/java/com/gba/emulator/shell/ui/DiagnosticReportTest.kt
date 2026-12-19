package com.gba.emulator.shell.ui

import com.gba.emulator.shell.ApuAudioEngine
import com.gba.emulator.shell.DiagnosticProbe
import com.gba.emulator.shell.ProbeBaseline
import com.gba.emulator.shell.ProbeBuild
import com.gba.emulator.shell.ProbeResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticReportTest {
    private val identity = ProbeBuild(42, "a".repeat(40), "b".repeat(40) + " locked lock=" + "b".repeat(40),
        35, "arm64-v8a", "debug")
    private val build = InstalledEvidence(identity, "c".repeat(64), 44, 17, ExitCategory.NativeCrash)
    private val result = ProbeResult(DiagnosticProbe.workload(false), 2_000_000_000, 18000, 19000, -7, true, 42)
    private val baseline = ProbeBaseline.select(identity.copy(version = 41), result)
    private val session = 8572954695786581L
    private val sample = LoopSample(session, MINUTE_NS, 3500, 3400, 1, 2, 0)
    private val soak = SoakProgress(active = true).advance(sample, -1, 120, -1)

    @Test fun fullPreviewPreservesEvidenceAndExcludesInternalTokens() {
        val meter = GameplayMeter(session)
        meter.complete(session + 16_000_000, 5_000_000)
        meter.presentation.record(PresentResult.Posted, session + 17_000_000, session + 10_000_000, 10_000, 50_000)
        val stream = 467887464097L
        val audio = ApuAudioEngine.Metrics(stream, 11, 2, 3, 4, 5, 6, 7, 8, 9_000, 512)
        val game = meter.snapshot(session + 20_000_000, "1×", "Sync", 0, audio, 2, 4, 0)
        val report = DiagnosticReport(build, game, true, result, baseline = baseline,
            soak = soak, responses = listOf(1, 0, 2)).preview()
        for (value in listOf(identity.app, identity.engine, build.signer, "API 35 • arm64-v8a",
            "JVM 44 • native 17", "native crash", "1× / Sync", "Guest 1 • 50.00 fps",
            "Canvas posts 1 • 50.00 fps", "guest gap 16000/16000", "Post gap 17000/17000",
            "proxy) µs 7000", "5 dropped • 7 trimmed", "Callbacks 8", "Disposable saves • Passed",
            "Synthetic JNI • 60.00 fps", result.workloadDigest, "Baseline • Build 41", soak.trace,
            "release all • Pass", "interruption • Issue")) assertTrue(value, report.contains(value))
        assertFalse(report.contains(session.toString()))
        assertFalse(report.contains(stream.toString()))
    }

    @Test fun missingMeasurementsAreExplicitIncludingEmptyTimingWindows() {
        val empty = DiagnosticReport(build.copy(signer = "", exit = ExitCategory.Unknown)).preview()
        for (value in listOf("Signer SHA-256 unavailable", "exit (any build) • unavailable",
            "input and audio unavailable", "Disposable saves • Unavailable", "Benchmark unavailable",
            "Unavailable • start a soak", "reconnect • Untested")) assertTrue(value, empty.contains(value))
        val meter = GameplayMeter(0)
        val game = meter.snapshot(1, "1×", "Mute", 0, null, 0, 0, 0)
        val report = DiagnosticReport(build, game, false, status = BenchmarkStatus.Cancelled).preview()
        for (value in listOf("Step + JNI unavailable", "guest gap unavailable", "Post gap unavailable",
            "Canvas lock unavailable", "proxy) µs unavailable", "Output stream unavailable",
            "Disposable saves • Failed", "Benchmark cancelled")) assertTrue(value, report.contains(value))
        assertFalse(report.contains("0/0"))
        assertFalse(report.contains("No regression"))
        val opening = ApuAudioEngine.Metrics(1, 0, 0, 0, 0, 0, 0, 0)
        val startup = DiagnosticReport(build, game.copy(elapsedNanos = 0L, audio = opening)).preview()
        assertTrue(startup.contains("rates unavailable"))
        assertTrue(startup.contains("slowest unavailable"))
    }

    @Test fun hostileTextCannotReachTheActualPreview() {
        for (raw in listOf("content://provider/private", "/sdcard/private.gba", "serial=xyz", "token=abc",
            "private.gbsv", "data:image/png;base64,PRIVATE", "crash\n at private.stack()", session.toString())) {
            val game = GameplayMeter(session).snapshot(session + 1, raw, raw, 0, null, 0, 0, 0)
            val text = DiagnosticReport(build.copy(identity = identity.copy(engine = raw), signer = raw),
                game, true, result.copy(workload = raw), soak = soak.copy(trace = raw + "\n"),
                responses = listOf(999, -3)).preview()
            assertFalse(text.contains(raw))
            assertTrue(text.contains("Build identity unavailable"))
            assertTrue(text.contains("Signer SHA-256 unavailable"))
            assertTrue(text.contains("ending at unavailable / unavailable"))
            assertTrue(text.contains("unknown workload"))
            assertTrue(text.contains("release all • Untested"))
            val imported = DiagnosticReport(build, result = result, baseline = baseline.copy(
                build = identity.copy(app = raw))).preview()
            assertFalse(imported.contains(raw))
            assertTrue(imported.contains("Invalid baseline"))
        }
    }

    @Test fun traceAcceptsSixtyRowsAndDelayedSamplesAndRejectsMalformedOrExcessRows() {
        var run = SoakProgress(active = true)
        repeat(60) { run = run.advance(sample.copy(elapsed = (it + 1) * MINUTE_NS), -1, 120, -1) }
        assertEquals(60, run.trace.count { it == '\n' })
        assertTrue(DiagnosticReport(build, soak = run).preview().contains(run.trace))
        val delayed = soak.advance(sample.copy(elapsed = 4 * MINUTE_NS), -1, -1, -1)
        assertEquals(delayed.trace, validatedTrace(delayed.trace))
        assertTrue(delayed.trace.contains("240,3500,3400,2,-1,-1,-1,"))
        for (trace in listOf(run.trace + soak.trace, soak.trace + soak.trace, soak.trace.dropLast(1),
            soak.trace.replace(",120,", ",0120,"), soak.trace.replace(",-1,120,", ",7,120,"),
            soak.trace.replace(",3400,", ",-1,"), soak.trace.replace(",-1,-1,-1,-1,", ",9,2,9,2,"),
            "123456789876543\n", ",1".repeat(6001))) {
            assertEquals("", validatedTrace(trace))
        }
    }
}
