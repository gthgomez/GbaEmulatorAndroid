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
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val cache = app.cacheDir
        val build = com.gba.emulator.shell.ui.installedBuild(app)
        val installed = app.packageManager.getPackageInfo(app.packageName, 0)
        assertTrue(build.contains(BuildConfig.APP_REVISION))
        @Suppress("DEPRECATION")
        assertTrue(build.contains("(${installed.versionCode})"))
        assertTrue(build.contains(GbaRuntimeBridge.nativeEngineIdentity()))
        assertTrue(Regex("Signer SHA-256 [0-9a-f]{64}").containsMatchIn(build))
        assertTrue(!build.contains(cache.absolutePath))
        assertThrows(CancellationException::class.java) {
            DiagnosticProbe.run(cache) { if (it == 2) throw CancellationException() }
        }
        val a = DiagnosticProbe.run(cache) {}
        val identity = com.gba.emulator.shell.ui.probeBuild()
        assertTrue(identity.arch in setOf("arm64-v8a", "x86_64"))
        val baseline = ProbeBaseline.select(identity, a)
        assertEquals(baseline, ProbeBaseline.decode(baseline.encode()))
        val withVideo = List(2) { DiagnosticProbe.run(cache, sampleVideo = true) {} }
        val b = DiagnosticProbe.run(cache) {}
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        for ((i, result) in (listOf(a) + withVideo + b).withIndex()) {
            assertTrue(result.savesOk)
            assertTrue(result.timedNs > 0 && result.p95Us in 1..result.p99Us)
            assertEquals(a.output, result.output)
            assertEquals(a.machine, result.machine)
            instrumentation.sendStatus(2, android.os.Bundle().apply {
                putString("synthetic", "trial=$i video=${i in 1..2} fps=${result.fps} " +
                    "ns=${result.timedNs} workload=${result.workloadDigest} arch=${identity.arch} " +
                    "p95us=${result.p95Us} p99us=${result.p99Us} output=${result.output} machine=${result.machine}")
            })
        }
        assertEquals(withVideo.first().workload, withVideo.last().workload)
        assertTrue(a.workload != withVideo.first().workload)
        assertTrue(baseline.report(withVideo.first(), identity).contains("skipped"))
        assertTrue(!baseline.report(b, identity).contains("skipped"))
        val before = android.os.Debug.getNativeHeapAllocatedSize()
        repeat(32) {
            val runtime = RuntimeSelfTest.run()
            assertTrue(runtime.summary, runtime.passed)
        }
        val delta = android.os.Debug.getNativeHeapAllocatedSize() - before
        val canvas = checkViewportDrawing()
        val blocked = checkBlockedPresenter(app)
        instrumentation.sendStatus(2, android.os.Bundle().apply {
            putString("canvas", canvas)
            putString("blocked", blocked)
            putString("lifecycle", "32 create/load/step/destroy cycles, process native heap delta bytes=$delta")
        })
        assertTrue(a.savesOk && b.savesOk)
        assertTrue(a.fps > 0 && a.p95Us in 1..a.p99Us)
        assertEquals(a.workload, b.workload)
        assertEquals(a.output, b.output)
        assertEquals(a.machine, b.machine)
        if (android.os.Build.VERSION.SDK_INT >= 29) verifyProviderTransfers(app)
    }
}
