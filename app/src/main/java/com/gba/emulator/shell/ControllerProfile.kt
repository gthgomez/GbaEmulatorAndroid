package com.gba.emulator.shell

import android.view.KeyEvent

/** Physical Android keys are independent of the USB/Bluetooth device ID assigned on connection. */
internal enum class PadKey(val label: String, val code: Int, val defaultBit: Int) {
    A("A", KeyEvent.KEYCODE_BUTTON_A, KeypadButtons.A),
    B("B", KeyEvent.KEYCODE_BUTTON_B, KeypadButtons.B),
    Start("Start", KeyEvent.KEYCODE_BUTTON_START, KeypadButtons.START),
    Select("Select", KeyEvent.KEYCODE_BUTTON_SELECT, KeypadButtons.SELECT),
    LeftShoulder("L1", KeyEvent.KEYCODE_BUTTON_L1, KeypadButtons.L),
    RightShoulder("R1", KeyEvent.KEYCODE_BUTTON_R1, KeypadButtons.R),
    Up("Up", KeyEvent.KEYCODE_DPAD_UP, KeypadButtons.UP),
    Down("Down", KeyEvent.KEYCODE_DPAD_DOWN, KeypadButtons.DOWN),
    Left("Left", KeyEvent.KEYCODE_DPAD_LEFT, KeypadButtons.LEFT),
    Right("Right", KeyEvent.KEYCODE_DPAD_RIGHT, KeypadButtons.RIGHT),
    X("X", KeyEvent.KEYCODE_BUTTON_X, 0),
    Y("Y", KeyEvent.KEYCODE_BUTTON_Y, 0),
    LeftTrigger("L2", KeyEvent.KEYCODE_BUTTON_L2, 0),
    RightTrigger("R2", KeyEvent.KEYCODE_BUTTON_R2, 0),
}

internal data class ControllerProfile(
    val bindings: List<Int> = PadKey.entries.map { it.defaultBit },
    val deadZone: Float = 0.5f,
) {
    fun bit(code: Int): Int = PadKey.entries.firstOrNull { it.code == code }
        ?.let { bindings[it.ordinal] } ?: 0

    fun physicalKey(bit: Int): PadKey = PadKey.entries[bindings.indexOf(bit)]

    // Swap any existing assignment so every GBA button stays reachable and a
    // release can never clear a bit still held by another key on this device.
    fun assign(bit: Int, key: PadKey): ControllerProfile {
        require(bit != 0 && bit in bindings)
        val next = bindings.toMutableList()
        next[bindings.indexOf(bit)] = next[key.ordinal]
        next[key.ordinal] = bit
        return copy(bindings = next)
    }

    fun axis(value: Float, negative: Int, positive: Int): Int = when {
        value < -deadZone -> negative
        value > deadZone -> positive
        else -> 0
    }

    // Android devices may send a D-pad as key events, hat axes or both.
    fun axes(x: Float, y: Float, hatX: Float, hatY: Float, left: Float, right: Float): Int =
        axis(x, KeypadButtons.LEFT, KeypadButtons.RIGHT) or
            axis(y, KeypadButtons.UP, KeypadButtons.DOWN) or
            axis(hatX, bindings[PadKey.Left.ordinal], bindings[PadKey.Right.ordinal]) or
            axis(hatY, bindings[PadKey.Up.ordinal], bindings[PadKey.Down.ordinal]) or
            axis(left, 0, bindings[PadKey.LeftTrigger.ordinal]) or
            axis(right, 0, bindings[PadKey.RightTrigger.ordinal])

    companion object {
        fun restore(encoded: String?, deadZone: Float): ControllerProfile {
            val defaults = ControllerProfile()
            val bits = encoded?.split(',')?.map { it.toIntOrNull() ?: return defaults }
            return ControllerProfile(
                bits?.takeIf { it.sorted() == defaults.bindings.sorted() } ?: defaults.bindings,
                deadZone.takeIf { it in 0.15f..0.8f } ?: defaults.deadZone,
            )
        }
    }
}
