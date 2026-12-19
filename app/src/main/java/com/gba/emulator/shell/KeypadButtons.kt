package com.gba.emulator.shell

/** GBA KEYINPUT active-low bitmask (pressed bits set). */
object KeypadButtons {
    const val A = 0x0001
    const val B = 0x0002
    const val SELECT = 0x0004
    const val START = 0x0008
    const val RIGHT = 0x0010
    const val LEFT = 0x0020
    const val UP = 0x0040
    const val DOWN = 0x0080
    const val R = 0x0100
    const val L = 0x0200

    fun combine(pressed: Set<Int>): Int = pressed.fold(0) { mask, bit -> mask or bit }
}

/** Deliver touch and controller transitions in order, even when a native frame outlasts a tap. */
internal class GameplayKeypad {
    private var accepting = false
    // A pad has distinct sources for digital keys and axes. Never merge their
    // bits before sampling: an overlapping press may outlive a cancellation.
    class Source
    private val touch = Source()
    private val controller = Source()
    private val physical = mutableMapOf<Source, Int>()
    private val sampled = mutableMapOf<Source, Int>()
    private var sampledMask = 0
    private data class Transition(val source: Source, val mask: Int, val at: Long)
    private val pending = ArrayDeque<Transition>()
    // Read by the gameplay worker immediately after sampling the keypad during a step.
    var sampledTransitionNanos: Long? = null
        private set

    fun setTouch(mask: Int) = publish(touch, mask)
    fun setController(mask: Int) = publish(controller, mask)

    private fun MutableMap<Source, Int>.update(source: Source, mask: Int) {
        if (mask == 0) remove(source) else put(source, mask)
    }

    private fun resync() {
        pending.clear()
        sampled.clear()
        sampled.putAll(physical)
        sampledMask = sampled.values.fold(0, Int::or)
    }

    @Synchronized fun publish(source: Source, mask: Int) {
        if (!accepting || (physical[source] ?: 0) == mask) return
        // A ninth transition resynchronizes instead of replaying an old backlog.
        if (pending.size == MAX_PENDING_STATES) resync()
        physical.update(source, mask)
        pending.addLast(Transition(source, mask, System.nanoTime()))
    }

    @Synchronized fun cancel(source: Source, also: Source? = null) {
        physical.remove(source)
        sampled.remove(source)
        if (also != null) {
            physical.remove(also)
            sampled.remove(also)
        }
        pending.removeAll { it.source === source || it.source === also }
        // Preserve the order of every remaining tap. If only final held states
        // remain, report them all immediately as on a device disconnect.
        if (pending.all { (physical[it.source] ?: 0) == it.mask }) resync()
        else sampledMask = sampled.values.fold(0, Int::or)
    }

    @Synchronized fun sampleFrame(): Int? {
        sampledTransitionNanos = null
        if (!accepting) return null
        while (pending.isNotEmpty()) {
            val transition = pending.removeFirst()
            sampled.update(transition.source, transition.mask)
            val mask = sampled.values.fold(0, Int::or)
            if (mask == sampledMask) continue
            sampledTransitionNanos = transition.at
            sampledMask = mask
            break
        }
        return sampledMask
    }

    @Synchronized fun setAccepting(enabled: Boolean) {
        clear()
        accepting = enabled
    }

    @Synchronized fun clear() {
        physical.clear()
        sampled.clear()
        sampledMask = 0
        pending.clear()
    }

    private companion object {
        const val MAX_PENDING_STATES = 8
    }
}
