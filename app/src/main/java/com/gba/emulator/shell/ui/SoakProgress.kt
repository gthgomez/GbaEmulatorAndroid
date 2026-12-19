package com.gba.emulator.shell.ui

internal const val MINUTE_NS = 60_000_000_000L
internal const val SOAK_NS = 60 * MINUTE_NS

/** Counters from a single unpaused gameplay loop. Never serialize the session token. */
internal data class LoopSample(
    val session: Long, val elapsed: Long, val guest: Long, val posted: Long,
    val stalls: Long, val gaps: Long, val overflows: Long,
    val skips: Long = 0, val postStalls: Long = 0,
    val guest95: Long = -1, val guest99: Long = -1,
    val post95: Long = -1, val post99: Long = -1,
    val noAudio: Long = 0,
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
    val skips: Long = 0, val postStalls: Long = 0, val noAudio: Long = 0,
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
        val skipped = skips + delta(sample.skips, last?.skips)
        val slowPosts = postStalls + delta(sample.postStalls, last?.postStalls)
        val unavailable = noAudio + delta(sample.noAudio, last?.noAudio)
        val line = if (time / MINUTE_NS > elapsed / MINUTE_NS) {
            "${time / 1_000_000_000},$frames,$posts,$drops,$thermal,$hz,$heapMiB," +
                "$skipped,$slowPosts,${sample.guest95},${sample.guest99},${sample.post95},${sample.post99},$unavailable\n"
        } else ""
        return SoakProgress(time < SOAK_NS, time, frames, posts, stalls + delta(sample.stalls, last?.stalls),
            drops, overflows + delta(sample.overflows, last?.overflows), segments + if (last == null) 1 else 0,
            maxOf(longest, sample.elapsed), trace + line, sample, skipped, slowPosts, unavailable)
    }

    fun summary() = buildString {
        append(when {
            active -> "Recording"
            longest >= SOAK_NS -> "Recorded a continuous hour"
            elapsed >= SOAK_NS -> "60 minutes cumulative"
            else -> "Stopped"
        })
        append(" • ${elapsed / 1_000_000_000}s of active play")
        append("\n$segments segments • longest ${longest / 1_000_000_000}s")
        if (elapsed > 0) {
            append("\n%.2f guest fps • %.2f posts/s".format(
                java.util.Locale.ROOT, guest * 1e9 / elapsed, posted * 1e9 / elapsed))
        }
        append("\n$guest guest frames • $posted posts • $skips skipped")
        append("\nGaps over 50 ms • $stalls guest • $postStalls posts")
        append("\n$noAudio audio frames submitted without a stream")
        append("\n$gaps underruns • $overflows overflows (when audio available)")
        if (trace.isNotEmpty()) {
            append("\nCumulative counts and recent gap percentiles in µs (up to 600 samples, -1 unavailable)\n")
            append("s,guest,posts,underruns,thermal,Hz,heap MiB,skipped,slow posts,guest95,guest99,post95,post99,no stream\n")
            append(trace)
        }
    }
}

// Only minute rows produced by advance() may leave app storage. A delayed
// sample may cross multiple minute boundaries, so gaps in time are valid.
internal fun validatedTrace(value: String?): String {
    if (value.isNullOrEmpty() || value.length > 12_000 || !value.endsWith('\n')) return ""
    val rows = value.dropLast(1).split('\n')
    if (rows.size > 60) return ""
    var minute = 0L
    for (row in rows) {
        val fields = row.split(',')
        if (fields.size != 14) return ""
        val data = fields.map {
            val n = it.toLongOrNull() ?: return ""
            if (n.toString() != it) return ""
            n
        }
        if (data[0] / 60 <= minute || minute >= 60) return ""
        minute = data[0] / 60
        if (data[4] !in -1L..6L || data[5] < -1 || data[6] < -1) return ""
        if (listOf(1, 2, 3, 7, 8, 13).any { data[it] < 0 }) return ""
        for (p95 in listOf(9, 11)) {
            val low = data[p95]
            val high = data[p95 + 1]
            if (low < -1 || high < low || (low == -1L && high != -1L)) return ""
        }
    }
    return value
}
