package com.gba.emulator.shell.ui

import com.gba.emulator.shell.ApuAudioEngine
import java.util.Locale

/** One active run, excluding previous visits and pauses. No game or device identifiers. */
internal data class GameplaySnapshot(
    val sessionId: Long,
    val elapsedNanos: Long,
    val guestFrames: Long,
    val posted: Long,
    val stalls: Long,
    val stepP95Micros: Long,
    val stepP99Micros: Long,
    val lastInputToPostMicros: Long?,
    val underruns: Long,
    val overflows: Long,
    val audio: ApuAudioEngine.Metrics?,
    val speed: String,
    val mode: String,
    val unavailableAudioFrames: Long,
    val intervalP95Micros: Long,
    val intervalP99Micros: Long,
    val presentation: PresentationSummary,
    val discardedNanos: Long,
) {
    val guestFps get() = guestFrames * 1e9 / elapsedNanos.coerceAtLeast(1L)
    val presentationFps get() = posted * 1e9 / elapsedNanos.coerceAtLeast(1L)

    fun report() = buildString {
        appendLine("Last active run • ${elapsedNanos / 1_000_000} ms • ending at $speed / $mode")
        appendLine("Guest $guestFrames • %.2f fps • Canvas posts $posted • %.2f fps".format(
            Locale.ROOT, guestFps, presentationFps))
        appendLine("Guest gaps >50 ms $stalls • discarded pacing ${discardedNanos / 1_000_000} ms")
        appendLine("Recent p95/p99 µs (up to $WINDOW samples)")
        appendLine("Step + JNI $stepP95Micros/$stepP99Micros • guest gap $intervalP95Micros/$intervalP99Micros")
        with(presentation) {
            appendLine("Post gap ${gap.p95}/${gap.p99} • Canvas lock ${lock.p95}/${lock.p99} • draw + post incl. lock ${draw.p95}/${draw.p99}")
            appendLine("Post gaps >50 ms $stalls • unavailable $unavailable • lock failures $failed • skipped $skipped")
        }
        appendLine("Last keypad transition to matching Canvas post (proxy) µs ${lastInputToPostMicros ?: "unavailable"}")
        appendLine("Audio underrun callbacks $underruns • overflows $overflows • frames without stream $unavailableAudioFrames")
        if (audio == null) append("Output stream unavailable or muted")
        else with(audio) {
            appendLine("Stream $stream • $queuedFrames frames queued • $underrunFrames missing • $droppedFrames dropped • $trimmedFrames trimmed")
            append("Callbacks $callbackCount • slowest ${maxCallbackNanos / 1000} µs • buffer $bufferFrames frames")
        }
    }
}

internal object GameplayTelemetry {
    @Volatile var latest: GameplaySnapshot? = null
}

private const val WINDOW = 600
private const val STALL_NS = 50_000_000L

internal data class Percentiles(val p95: Long, val p99: Long)

/** No per-sample allocation. Sorting is reserved for periodic snapshots. */
internal class TimingWindow {
    private val values = LongArray(WINDOW)
    private var index = 0
    private var size = 0
    fun add(ns: Long) {
        values[index] = ns / 1000
        index = (index + 1) % WINDOW
        if (size < WINDOW) size++
    }

    fun summary(): Percentiles {
        if (size == 0) return Percentiles(0, 0)
        val sorted = values.copyOf(size).apply { sort() }
        return Percentiles(sorted[(95 * size - 1) / 100], sorted[(99 * size - 1) / 100])
    }
}

internal data class PresentationSummary(
    val posted: Long, val failed: Long, val unavailable: Long, val skipped: Long,
    val stalls: Long, val inputMicros: Long?,
    val gap: Percentiles, val lock: Percentiles, val draw: Percentiles,
)

/** Never hold this monitor while touching the Surface, native runtime, audio or storage. */
internal class PresentationMeter(started: Long) {
    private var previous = started
    private var posted = 0L
    private var unavailable = 0L
    private var failed = 0L
    private var skipped = 0L
    private var stalls = 0L
    private var inputMicros: Long? = null
    private val gap = TimingWindow()
    private val lock = TimingWindow()
    private val draw = TimingWindow()

    @Synchronized fun skip() { skipped++ }

    @Synchronized fun record(result: PresentResult, now: Long, input: Long?, lockNs: Long, drawNs: Long) {
        when (result) {
            PresentResult.Posted -> {
                posted++
                if (now - previous > STALL_NS) stalls++
                gap.add(now - previous)
                previous = now
                lock.add(lockNs)
                draw.add(drawNs)
                if (input != null) inputMicros = (now - input) / 1000
            }
            PresentResult.LockFailed -> failed++
            else -> unavailable++
        }
    }

    @Synchronized fun snapshot(now: Long) = PresentationSummary(
        posted, failed, unavailable, skipped, stalls + if (now - previous > STALL_NS) 1 else 0,
        inputMicros, gap.summary(), lock.summary(), draw.summary(),
    )
}

internal class GameplayMeter(val started: Long) {
    val presentation = PresentationMeter(started)
    private var previous = started
    private var guest = 0L
    private var stalls = 0L
    private val step = TimingWindow()
    private val interval = TimingWindow()

    fun complete(now: Long, stepNs: Long) {
        guest++
        step.add(stepNs)
        interval.add(now - previous)
        if (now - previous > STALL_NS) stalls++
        previous = now
    }

    fun snapshot(
        now: Long, speed: String, mode: String, discardedNs: Long, audio: ApuAudioEngine.Metrics?,
        underruns: Long, overflows: Long, unavailable: Long,
    ): GameplaySnapshot {
        val post = presentation.snapshot(now)
        val steps = step.summary()
        val gaps = interval.summary()
        return GameplaySnapshot(
            started, now - started, guest, post.posted, stalls, steps.p95, steps.p99, post.inputMicros,
            underruns, overflows, audio, speed, mode, unavailable, gaps.p95, gaps.p99, post, discardedNs,
        )
    }
}
