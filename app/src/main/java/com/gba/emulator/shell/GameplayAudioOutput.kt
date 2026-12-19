package com.gba.emulator.shell

/** Owned by one gameplay worker. Poll an open stream at the wall-slot cadence.
 * Back off only after a failed open, never after a successful start. */
internal class GameplayAudioOutput(private val engine: ApuAudioEngine) {
    private var nextOpenNs: Long? = null

    /** False only for a failed open, so logging is bounded while a route is absent. */
    fun update(wanted: Boolean, nowNs: Long): Boolean {
        if (!wanted) {
            engine.stop()
            nextOpenNs = null
            return true
        }
        val retry = nextOpenNs
        if (retry != null && nowNs - retry < 0) return true
        // start() checks the owner's failure flag and reuses a healthy stream.
        val started = engine.start()
        nextOpenNs = if (started) null else nowNs + 1_000_000_000L
        return started
    }
}
