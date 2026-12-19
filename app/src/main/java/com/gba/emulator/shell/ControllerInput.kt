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
        if (!event.isFromSource(InputDevice.SOURCE_JOYSTICK)) return false
        return joystick(event.deviceId, event.actionMasked, event::getAxisValue)
    }

    internal inline fun joystick(deviceId: Int, action: Int, axis: (Int) -> Float): Boolean {
        if (target == null) return false
        if (action == MotionEvent.ACTION_CANCEL) return cancelAxes(deviceId)
        if (action != MotionEvent.ACTION_MOVE) return false
        val mask = profile.axes(
            axis(MotionEvent.AXIS_X),
            axis(MotionEvent.AXIS_Y),
            axis(MotionEvent.AXIS_HAT_X),
            axis(MotionEvent.AXIS_HAT_Y),
            maxOf(axis(MotionEvent.AXIS_LTRIGGER), axis(MotionEvent.AXIS_BRAKE)),
            maxOf(axis(MotionEvent.AXIS_RTRIGGER), axis(MotionEvent.AXIS_GAS)),
        )
        updateAxes(deviceId, mask)
        return true
    }

    private fun updateAxes(deviceId: Int, mask: Int) {
        pads.getOrPut(deviceId) { Pad() }.axes = mask
        updateMask()
    }

    private fun cancelAxes(deviceId: Int): Boolean {
        // Android may cancel an axis stream without a neutral MOVE. Discard
        // queued deflections but preserve held keys, touch and other pads.
        val pad = pads[deviceId] ?: return false
        if (pad.axes != 0) {
            pad.axes = 0
            target?.resyncController(currentMask())
        }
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
