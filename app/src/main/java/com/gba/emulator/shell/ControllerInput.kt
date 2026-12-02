package com.gba.emulator.shell

import android.hardware.input.InputManager
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent

internal class ControllerInput : InputManager.InputDeviceListener {
    private data class Pad(var keys: Int = 0, var axes: Int = 0)

    private val pads = mutableMapOf<Int, Pad>()
    private var target: GameplayKeypad? = null

    fun attach(keypad: GameplayKeypad) {
        target?.setAccepting(false)
        pads.clear()
        target = keypad
        keypad.setAccepting(true)
    }

    fun detach(keypad: GameplayKeypad) {
        if (target !== keypad) return
        keypad.setAccepting(false)
        pads.clear()
        target = null
    }

    fun key(event: KeyEvent): Boolean {
        if (target == null) return false
        if (!event.isFromSource(InputDevice.SOURCE_GAMEPAD) &&
            !event.isFromSource(InputDevice.SOURCE_DPAD) &&
            !event.isFromSource(InputDevice.SOURCE_JOYSTICK)) return false
        val bit = when (event.keyCode) {
            KeyEvent.KEYCODE_BUTTON_A -> KeypadButtons.A
            KeyEvent.KEYCODE_BUTTON_B -> KeypadButtons.B
            KeyEvent.KEYCODE_BUTTON_START -> KeypadButtons.START
            KeyEvent.KEYCODE_BUTTON_SELECT -> KeypadButtons.SELECT
            KeyEvent.KEYCODE_BUTTON_L1 -> KeypadButtons.L
            KeyEvent.KEYCODE_BUTTON_R1 -> KeypadButtons.R
            KeyEvent.KEYCODE_DPAD_UP -> KeypadButtons.UP
            KeyEvent.KEYCODE_DPAD_DOWN -> KeypadButtons.DOWN
            KeyEvent.KEYCODE_DPAD_LEFT -> KeypadButtons.LEFT
            KeyEvent.KEYCODE_DPAD_RIGHT -> KeypadButtons.RIGHT
            else -> return false
        }
        if (event.action != KeyEvent.ACTION_DOWN && event.action != KeyEvent.ACTION_UP) return false
        val pad = pads.getOrPut(event.deviceId) { Pad() }
        pad.keys = if (event.action == KeyEvent.ACTION_DOWN) pad.keys or bit else pad.keys and bit.inv()
        updateMask()
        return true
    }

    fun motion(event: MotionEvent): Boolean {
        if (target == null) return false
        if (!event.isFromSource(InputDevice.SOURCE_JOYSTICK) || event.actionMasked != MotionEvent.ACTION_MOVE) return false
        val pad = pads.getOrPut(event.deviceId) { Pad() }
        pad.axes = axis(event.getAxisValue(MotionEvent.AXIS_X), KeypadButtons.LEFT, KeypadButtons.RIGHT) or
            axis(event.getAxisValue(MotionEvent.AXIS_HAT_X), KeypadButtons.LEFT, KeypadButtons.RIGHT) or
            axis(event.getAxisValue(MotionEvent.AXIS_Y), KeypadButtons.UP, KeypadButtons.DOWN) or
            axis(event.getAxisValue(MotionEvent.AXIS_HAT_Y), KeypadButtons.UP, KeypadButtons.DOWN)
        updateMask()
        return true
    }

    private fun axis(value: Float, negative: Int, positive: Int) = when {
        value < -0.5f -> negative
        value > 0.5f -> positive
        else -> 0
    }

    private fun updateMask() {
        target?.setController(pads.values.fold(0) { combined, pad -> combined or pad.keys or pad.axes })
    }

    fun clear() {
        pads.clear()
        target?.clear()
    }

    override fun onInputDeviceAdded(deviceId: Int) = Unit
    override fun onInputDeviceChanged(deviceId: Int) = onInputDeviceRemoved(deviceId)
    override fun onInputDeviceRemoved(deviceId: Int) {
        if (pads.remove(deviceId) != null) updateMask()
    }
}
