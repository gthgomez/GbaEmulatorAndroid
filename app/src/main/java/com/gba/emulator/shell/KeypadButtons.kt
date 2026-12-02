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
    private var touch = 0
    private var controller = 0
    private val pending = ArrayDeque<Int>()

    @Synchronized fun setTouch(mask: Int) = publish(mask, controller)
    @Synchronized fun setController(mask: Int) = publish(touch, mask)

    private fun publish(nextTouch: Int, nextController: Int) {
        val previous = touch or controller
        touch = nextTouch
        controller = nextController
        val current = touch or controller
        if (current == previous) return
        // Bound input latency if a suspended or stalled renderer receives a burst of events.
        if (pending.size == 8) pending.clear()
        pending.addLast(current)
    }

    @Synchronized fun sampleFrame(): Int = pending.removeFirstOrNull() ?: (touch or controller)

    @Synchronized fun clear() {
        touch = 0
        controller = 0
        pending.clear()
    }
}
