package com.gba.emulator.shell

import android.view.MotionEvent
import org.junit.Assert.*
import org.junit.Test

class ControllerInputTest {
    @Test
    fun remapSurvivesRoundTripAndNeverLosesAButton() {
        val profile = ControllerProfile().assign(KeypadButtons.A, PadKey.B).assign(KeypadButtons.L, PadKey.X)
        assertEquals(KeypadButtons.B, profile.bit(PadKey.A.code))
        assertEquals(KeypadButtons.A, profile.bit(PadKey.B.code))
        assertEquals(KeypadButtons.L, profile.bit(PadKey.X.code))
        assertEquals(0, profile.bit(PadKey.LeftShoulder.code))
        assertEquals(profile, ControllerProfile.restore(profile.bindings.joinToString(","), 0.5f))
        assertEquals(ControllerProfile(), ControllerProfile.restore("1,1", Float.NaN))
        assertEquals(ControllerProfile(), ControllerProfile.restore("???", 0.1f))
    }

    @Test
    fun deadZoneRejectsDriftWithoutDroppingCardinalMovement() {
        val profile = ControllerProfile(deadZone = 0.35f)
        assertEquals(0, profile.axis(0.35f, KeypadButtons.LEFT, KeypadButtons.RIGHT))
        assertEquals(0, profile.axis(-0.35f, KeypadButtons.LEFT, KeypadButtons.RIGHT))
        assertEquals(KeypadButtons.RIGHT, profile.axis(0.36f, KeypadButtons.LEFT, KeypadButtons.RIGHT))
        assertEquals(KeypadButtons.LEFT, profile.axis(-0.36f, KeypadButtons.LEFT, KeypadButtons.RIGHT))
    }

    @Test
    fun analogTriggersAndHatFollowPhysicalMappingAndKeepStickIndependent() {
        val profile = ControllerProfile().assign(KeypadButtons.A, PadKey.Up)
            .assign(KeypadButtons.L, PadKey.LeftTrigger).assign(KeypadButtons.R, PadKey.RightTrigger)
        assertEquals(KeypadButtons.UP or KeypadButtons.RIGHT or KeypadButtons.A or KeypadButtons.L,
            profile.axes(1f, -1f, 0f, -1f, 0.8f, 0.1f))
        assertEquals(KeypadButtons.R, profile.axes(0f, 0f, 0f, 0f, 0.3f, 1f))
        assertEquals(0, profile.axes(0f, 0f, 0f, 0f, 0f, 0f))
    }

    @Test
    fun cancelledJoystickDropsQueuedAxesAndPreservesOtherHeldInputs() {
        val controller = ControllerInput()
        val keypad = GameplayKeypad()
        controller.attach(keypad, ControllerProfile().assign(KeypadButtons.L, PadKey.LeftTrigger))
        fun move(device: Int, axis: Int, value: Float) = controller.joystick(device, MotionEvent.ACTION_MOVE) {
            if (it == axis) value else 0f
        }
        fun cancel(device: Int) = controller.joystick(device, MotionEvent.ACTION_CANCEL) {
            error("Cancellation has no axes to read")
        }
        assertTrue(move(12, MotionEvent.AXIS_X, 1f))
        assertEquals(KeypadButtons.RIGHT, keypad.sampleFrame())
        controller.keyChange(12, PadKey.B.code, true)
        assertTrue(move(13, MotionEvent.AXIS_HAT_Y, -1f))
        keypad.setTouch(KeypadButtons.A)
        assertTrue(move(12, MotionEvent.AXIS_LTRIGGER, 1f))
        assertFalse(cancel(99))
        assertTrue(cancel(12))
        repeat(3) { assertEquals(KeypadButtons.A or KeypadButtons.B or KeypadButtons.UP, keypad.sampleFrame()) }
        assertTrue(cancel(13))
        assertEquals(KeypadButtons.A or KeypadButtons.B, keypad.sampleFrame())
        assertTrue(move(12, MotionEvent.AXIS_BRAKE, 1f))
        assertEquals(KeypadButtons.A or KeypadButtons.B or KeypadButtons.L, keypad.sampleFrame())
        controller.detach(keypad)
        assertFalse(cancel(12))
    }

    @Test
    fun removalFocusLossAndReconnectRespectIndependentKeyStates() {
        val controller = ControllerInput()
        val keypad = GameplayKeypad()
        val profile = ControllerProfile().assign(KeypadButtons.A, PadKey.X)
        controller.attach(keypad, profile)
        assertFalse(controller.keyChange(12, PadKey.A.code, true))
        assertTrue(controller.keyChange(12, PadKey.X.code, true))
        controller.keyChange(15, PadKey.Up.code, true)
        assertEquals(KeypadButtons.A, keypad.sampleFrame())
        assertEquals(KeypadButtons.A or KeypadButtons.UP, keypad.sampleFrame())
        // An unconsumed press from a disconnected pad must not replay on the next frame.
        controller.keyChange(12, PadKey.B.code, true)
        keypad.setTouch(KeypadButtons.R)
        controller.onInputDeviceRemoved(12)
        assertEquals(KeypadButtons.UP or KeypadButtons.R, keypad.sampleFrame())
        keypad.setTouch(0)
        assertEquals(KeypadButtons.UP, keypad.sampleFrame())
        controller.clear()
        controller.keyChange(15, PadKey.Up.code, true, repeatCount = 1)
        assertEquals(0, keypad.sampleFrame())
        controller.detach(keypad)
        assertFalse(controller.keyChange(16, PadKey.X.code, true))
        assertNull(keypad.sampleFrame())
        controller.attach(keypad, profile)
        assertEquals(0, keypad.sampleFrame())
        controller.keyChange(16, PadKey.X.code, true)
        assertEquals(KeypadButtons.A, keypad.sampleFrame())
        controller.onInputDeviceChanged(16)
        assertEquals(0, keypad.sampleFrame())
    }
}
