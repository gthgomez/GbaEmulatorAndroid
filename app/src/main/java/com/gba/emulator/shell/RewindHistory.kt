package com.gba.emulator.shell

/** A session-local timeline. Captures never touch persistent storage. */
internal class RewindHistory(
    private val clearNative: () -> Unit = {},
    private val clockNs: () -> Long = System::nanoTime,
) {
    private val entries = ArrayDeque<ByteArray>()
    private var bytes = 0
    private var frames = 0
    var enabled = false
        private set
    var warning: String? = null
        private set
    private var nativeCount = 0
    val count: Int get() = nativeCount + entries.size

    fun configure(active: Boolean) {
        enabled = active
        warning = null
        clear()
    }

    fun clear() {
        frames = 0
        bytes = 0
        entries.clear()
        if (nativeCount > 0) clearNative()
        nativeCount = 0
    }

    inline fun step(capture: () -> ByteArray) = timedStep { start ->
        record(capture(), clockNs() - start)
    }

    // The engine owns both storage and eviction for shared-ROM snapshots.
    inline fun stepNative(capture: () -> Int) = timedStep { start ->
        val retained = capture()
        check(retained in 1..12)
        nativeCount = retained
        if (clockNs() - start > MAX_CAPTURE_NS) disable(TOO_SLOW)
    }

    fun restoreNative(steps: Int, load: () -> Unit) {
        require(steps in 1..nativeCount)
        load()
        nativeCount -= steps
        frames = 0
    }

    private inline fun timedStep(capture: (Long) -> Unit) {
        if (!enabled || !due()) return
        try {
            capture(clockNs())
        } catch (_: Exception) {
            disable("Could not capture a rewind point.")
        }
    }

    private fun due(): Boolean {
        if (++frames < 120) return false
        frames = 0
        return true
    }

    fun disable(message: String) {
        configure(false)
        warning = message
    }

    fun record(point: ByteArray, elapsedNs: Long) {
        if (elapsedNs > MAX_CAPTURE_NS || point.size > LIMIT) {
            disable(TOO_SLOW)
            return
        }
        while (bytes + point.size > LIMIT || entries.size >= 12) bytes -= entries.removeFirst().size
        entries.addLast(point)
        bytes += point.size
    }

    fun restore(steps: Int, load: (ByteArray) -> Unit) {
        require(steps in 1..count)
        load(entries[count - steps])
        repeat(steps) { bytes -= entries.removeLast().size }
        frames = 0
    }

    private companion object {
        const val MAX_CAPTURE_NS = 20_000_000L
        const val TOO_SLOW = "Capture too costly on this device. Rewind turned off."
        const val LIMIT = 8 * 1024 * 1024
    }
}
