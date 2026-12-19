package com.gba.emulator.shell.ui

import com.gba.emulator.shell.BuildConfig
import com.gba.emulator.shell.DiagnosticProbe
import com.gba.emulator.shell.ProbeBaseline
import com.gba.emulator.shell.ProbeBuild
import com.gba.emulator.shell.ProbeResult

internal enum class ExitCategory(val label: String) {
    Unknown("unavailable"), Crash("crash"), NativeCrash("native crash"), Anr("unresponsive"),
    LowMemory("low memory"), Other("other"),
}

internal data class InstalledEvidence(
    val identity: ProbeBuild,
    val signer: String,
    val jvmMiB: Long,
    val nativeMiB: Long,
    val exit: ExitCategory,
) {
    fun summary() = buildString {
        if (identity.valid()) {
            appendLine("${BuildConfig.APPLICATION_ID} • ${identity.type} • API ${identity.api} • ${identity.arch}")
            appendLine("${BuildConfig.VERSION_NAME} (${identity.version}) • ${identity.app}")
            appendLine("Engine ${identity.engine}")
        } else appendLine("Build identity unavailable")
        appendLine("Signer SHA-256 ${signer.takeIf { it.matches(Regex("[a-f0-9]{64}")) } ?: "unavailable"}")
        appendLine("Heap MiB • JVM $jvmMiB • native $nativeMiB")
        append("Previous process exit (any build) • ${exit.label}")
    }
}

internal val checks = listOf(
    "Touch • hold diagonal + A/B, release all",
    "Controller • disconnect and reconnect",
    "Audio • speakers, Bluetooth and a focus interruption",
    "Display • rotate and compare 60/120 Hz",
    "Thermals • check late-session speed and audio",
    "Saves • reopen a disposable game after update",
)
internal val answers = listOf("Untested", "Pass", "Issue")

internal enum class BenchmarkStatus(val label: String) {
    Unavailable("Benchmark unavailable • run below"), Running("Benchmark running"),
    Cancelled("Benchmark cancelled"), Failed("Benchmark failed • check native frame and audio contracts"),
}

/** Preview and ACTION_SEND use one frozen text value. No player data, URIs or raw error strings. */
internal class DiagnosticReport(
    private val build: InstalledEvidence?,
    gameplay: GameplaySnapshot? = null,
    integrity: Boolean? = null,
    result: ProbeResult? = null,
    status: BenchmarkStatus = BenchmarkStatus.Unavailable,
    baseline: ProbeBaseline? = null,
    legacyBaseline: Boolean = false,
    private val soak: SoakProgress = SoakProgress(),
    private val responses: List<Int> = emptyList(),
) {
    private val measured = result?.takeIf {
        it.workload == DiagnosticProbe.workload(false) || it.workload == DiagnosticProbe.workload(true)
    }
    val benchmark = measured?.summary() ?: if (result == null) status.label else "Benchmark unavailable • unknown workload"
    val latest = gameplay?.report() ?: "Speed, frame distribution, input and audio unavailable • play first"
    val saves = when (integrity) {
        null -> "Unavailable • run save check"
        true -> "Passed"
        false -> "Failed"
    }
    val comparison = if (build == null || measured == null) "" else when {
        !build.identity.valid() -> "Build identity unavailable • comparison skipped"
        baseline != null -> baseline.report(measured, build.identity)
        legacyBaseline -> "Previous baseline incomplete • comparison skipped"
        else -> "No baseline selected"
    }

    fun preview() = buildString {
        appendLine(build?.summary() ?: "Build identity unavailable")
        appendLine("Latest gameplay\n$latest")
        appendLine("Touch-to-display latency and speaker quality require physical checks.")
        appendLine("Disposable saves • $saves")
        appendLine(benchmark)
        if (comparison.isNotEmpty()) appendLine(comparison)
        appendLine("Guided soak")
        if (soak.elapsed == 0L && !soak.active) appendLine("Unavailable • start a soak")
        else appendLine(soak.copy(trace = validatedTrace(soak.trace)).summary())
        checks.forEachIndexed { i, item ->
            appendLine("$item • ${answers.getOrNull(responses.getOrNull(i) ?: 0) ?: answers.first()}")
        }
    }
}
