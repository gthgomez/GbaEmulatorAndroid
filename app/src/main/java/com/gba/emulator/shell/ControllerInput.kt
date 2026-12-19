package com.gba.emulator.shell

import android.hardware.input.InputManager
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent

internal class ControllerInput : InputManager.InputDeviceListener {
    private data class Pad(var keys: Int = 0, var axes: Int = 0)

    private val pads = mutableMapOf<Int, Pad>()
    private var target: GameplayKeypad? = null

    private var profile = ControllerProfile()

    fun attach(keypad: GameplayKeypad, bindings: ControllerProfile = ControllerProfile()) {
        profile = bindings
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
        if (event.action != KeyEvent.ACTION_DOWN && event.action != KeyEvent.ACTION_UP) return false
        return keyChange(event.deviceId, event.keyCode, event.action == KeyEvent.ACTION_DOWN, event.repeatCount)
    }

    internal fun keyChange(deviceId: Int, code: Int, pressed: Boolean, repeatCount: Int = 0): Boolean {
        if (target == null) return false
        val bit = profile.bit(code)
        if (bit == 0) return false
        // Repeated down events from a held key must not synthesize a new press after focus loss.
        if (pressed && repeatCount > 0) return true
        val pad = pads.getOrPut(deviceId) { Pad() }
        pad.keys = if (pressed) pad.keys or bit else pad.keys and bit.inv()
        updateMask()
        return true
    }

    fun motion(event: MotionEvent): Boolean {
        if (target == null) return false
        if (!event.isFromSource(InputDevice.SOURCE_JOYSTICK) || event.actionMasked != MotionEvent.ACTION_MOVE) return false
        val pad = pads.getOrPut(event.deviceId) { Pad() }
        pad.axes = profile.axes(
            event.getAxisValue(MotionEvent.AXIS_X),
            event.getAxisValue(MotionEvent.AXIS_Y),
            event.getAxisValue(MotionEvent.AXIS_HAT_X),
            event.getAxisValue(MotionEvent.AXIS_HAT_Y),
            maxOf(event.getAxisValue(MotionEvent.AXIS_LTRIGGER), event.getAxisValue(MotionEvent.AXIS_BRAKE)),
            maxOf(event.getAxisValue(MotionEvent.AXIS_RTRIGGER), event.getAxisValue(MotionEvent.AXIS_GAS)),
        )
        updateMask()
        return true
    }

    private fun currentMask() = pads.values.fold(0) { combined, pad -> combined or pad.keys or pad.axes }

    private fun updateMask() {
        target?.setController(currentMask())
    }

    fun clear() {
        pads.clear()
        target?.clear()
    }

    override fun onInputDeviceAdded(deviceId: Int) = Unit
    override fun onInputDeviceChanged(deviceId: Int) = onInputDeviceRemoved(deviceId)
    override fun onInputDeviceRemoved(deviceId: Int) {
        if (pads.remove(deviceId) != null) target?.resyncController(currentMask())
    }
}
