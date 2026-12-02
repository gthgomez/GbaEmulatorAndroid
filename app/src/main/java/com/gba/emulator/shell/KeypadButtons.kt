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
    private var touch = 0
    private var controller = 0
    private val pending = ArrayDeque<Int>()

    @Synchronized fun setTouch(mask: Int) = publish(mask, controller)
    @Synchronized fun setController(mask: Int) = publish(touch, mask)

    private fun publish(nextTouch: Int, nextController: Int) {
        if (!accepting) return
        val previous = touch or controller
        touch = nextTouch
        controller = nextController
        val current = touch or controller
        if (current == previous) return
        // If a ninth transition arrives before a guest frame drains the eight queued
        // states, resynchronize with the latest physical mask instead of replaying a backlog.
        if (pending.size == MAX_PENDING_STATES) pending.clear()
        pending.addLast(current)
    }

    @Synchronized fun sampleFrame(): Int? =
        if (accepting) pending.removeFirstOrNull() ?: (touch or controller) else null

    @Synchronized fun setAccepting(enabled: Boolean) {
        clear()
        accepting = enabled
    }

    @Synchronized fun clear() {
        touch = 0
        controller = 0
        pending.clear()
    }

    private companion object {
        const val MAX_PENDING_STATES = 8
    }
}
