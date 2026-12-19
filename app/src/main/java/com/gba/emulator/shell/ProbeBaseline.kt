package com.gba.emulator.shell

/** Keep revision changes visible across updates. Only compare the same runtime configuration. */
internal data class ProbeBuild(
    val version: Int, val app: String, val engine: String, val api: Int, val arch: String, val type: String,
) {
    fun summary() = "Build $version • $app\nEngine $engine\nAPI $api • $arch • $type"

    fun comparable(other: ProbeBuild) = arch != "unavailable" &&
        arch == other.arch && api == other.api && type == other.type
}

internal fun probeArchitecture(value: String?) = when (value) {
    "aarch64", "arm64", "arm64-v8a" -> "arm64-v8a"
    "x86_64", "amd64" -> "x86_64"
    else -> "unavailable"
}

/** Never echo arbitrary preference text into a report. Store the workload digest only.
 * The selected result has already passed the disposable save check.
 */
internal data class ProbeBaseline(
    val build: ProbeBuild,
    val workloadDigest: String,
    val timedNs: Long,
    val p95: Long,
    val p99: Long,
    val output: Long,
    val machine: Long,
) {
    fun encode() = with(build) {
        listOf(version, app, engine, api, arch, type, workloadDigest, timedNs, p95, p99, output, machine)
            .joinToString("|")
    }

    fun report(current: ProbeResult, installed: ProbeBuild): String {
        val provenance = "Baseline • ${build.summary()}\nWorkload SHA-256 $workloadDigest"
        // A different workload may also have a different frame count. Never
        // recompute its rate using the current build's sample count.
        if (current.workloadDigest != workloadDigest) return "Workload changed • comparison skipped\n$provenance"
        val previous = ProbeResult(current.workload, timedNs, p95, p99, output, true, machine)
        val verdict = if (build.comparable(installed)) current.compareToBaseline(previous)
            else "Runtime differs or unavailable • comparison skipped"
        return "$verdict\n$provenance\n${previous.measurements()}"
    }

    companion object {
        fun select(build: ProbeBuild, measured: ProbeResult): ProbeBaseline {
            require(measured.savesOk)
            return ProbeBaseline(build, measured.workloadDigest, measured.timedNs, measured.p95Us,
                measured.p99Us, measured.output, measured.machine)
        }

        fun decode(raw: String?): ProbeBaseline? {
            if (raw == null || raw.length > 512) return null
            val f = raw.split('|')
            if (f.size != 12 || !f[1].matches(Regex("local|[a-f0-9]{40}")) ||
                !f[2].matches(Regex("[a-f0-9]{40} (locked|development(-dirty)?) lock=[a-f0-9]{40}")) ||
                f[4] != probeArchitecture(f[4]) || f[5] !in setOf("debug", "release") ||
                !f[6].matches(Regex("[a-f0-9]{64}"))) return null
            return try {
                val build = ProbeBuild(f[0].toInt(), f[1], f[2], f[3].toInt(), f[4], f[5])
                ProbeBaseline(build, f[6], f[7].toLong(), f[8].toLong(), f[9].toLong(),
                    f[10].toLong(), f[11].toLong()).takeIf {
                    build.version > 0 && build.api > 0 && it.p95 > 0 && it.p99 >= it.p95 &&
                        it.timedNs / 1000 >= it.p99
                }
            } catch (_: NumberFormatException) {
                null
            }
        }
    }
}
