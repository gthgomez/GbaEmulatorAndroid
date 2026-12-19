package com.gba.emulator.shell.ui

internal const val MINUTE_NS = 60_000_000_000L
internal const val SOAK_NS = 60 * MINUTE_NS

/** Counters from a single unpaused gameplay loop. Never serialize the session token. */
internal data class LoopSample(
    val session: Long, val elapsed: Long, val guest: Long, val posted: Long,
    val stalls: Long, val gaps: Long, val overflows: Long,
)

internal data class SoakProgress(
    val active: Boolean = false,
    val elapsed: Long = 0,
    val guest: Long = 0,
    val posted: Long = 0,
    val stalls: Long = 0,
    val gaps: Long = 0,
    val overflows: Long = 0,
    val segments: Int = 0,
    val longest: Long = 0,
    val trace: String = "",
    val previous: LoopSample? = null,
) {
    fun advance(sample: LoopSample, thermal: Int, hz: Int, heapMiB: Long): SoakProgress {
        if (!active || sample.elapsed <= 0) return this
        val last = previous?.takeIf { it.session == sample.session }
        if (last != null && sample.elapsed <= last.elapsed) return this
        val time = elapsed + sample.elapsed - (last?.elapsed ?: 0)
        fun delta(value: Long, before: Long?) = if (before == null || value < before) value else value - before
        val frames = guest + delta(sample.guest, last?.guest)
        val posts = posted + delta(sample.posted, last?.posted)
        val drops = gaps + delta(sample.gaps, last?.gaps)
        val line = if (time / MINUTE_NS > elapsed / MINUTE_NS) {
            "${time / 1_000_000_000},$frames,$posts,$drops,$thermal,$hz,$heapMiB\n"
        } else ""
        return SoakProgress(time < SOAK_NS, time, frames, posts, stalls + delta(sample.stalls, last?.stalls),
            drops, overflows + delta(sample.overflows, last?.overflows), segments + if (last == null) 1 else 0,
            maxOf(longest, sample.elapsed), trace + line, sample)
    }

    fun summary() = buildString {
        append(if (active) "Recording" else if (elapsed >= SOAK_NS) "60 minutes recorded" else "Stopped")
        append(" • ${elapsed / 1_000_000_000}s of active play")
        append("\n$segments segments • longest ${longest / 1_000_000_000}s")
        append("\n$guest guest frames • $posted posts • $stalls stalls")
        append("\n$gaps underruns • $overflows overflows (when audio available)")
        if (trace.isNotEmpty()) {
            append("\nCumulative s,guest,posts,gaps,thermal level,Hz,heap MiB (-1 unavailable)\n")
            append(trace)
        }
    }
}

internal fun validatedTrace(value: String?): String =
    value?.takeIf { it.length <= 12_000 && it.count { c -> c == '\n' } <= 60 &&
        it.all { c -> c in '0'..'9' || c == '-' || c == ',' || c == '\n' } }.orEmpty()
