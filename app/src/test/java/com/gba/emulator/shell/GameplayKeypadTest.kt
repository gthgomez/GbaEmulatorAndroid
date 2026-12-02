package com.gba.emulator.shell

import org.junit.Assert.assertEquals
import org.junit.Test

class GameplayKeypadTest {
    @Test
    fun samplesTransitionsThatArriveWhileOneGuestFrameIsRunning() {
        val keypad = GameplayKeypad()
        keypad.setTouch(KeypadButtons.A)
        keypad.setTouch(0)
        keypad.setController(KeypadButtons.UP)
        keypad.setController(0)

        assertEquals(listOf(KeypadButtons.A, 0, KeypadButtons.UP, 0), List(4) { keypad.sampleFrame() })
        assertEquals(0, keypad.sampleFrame())
    }

    @Test
    fun combinesHeldSourcesAndClearsPendingInputOnFocusLoss() {
        val keypad = GameplayKeypad()
        keypad.setController(KeypadButtons.A)
        keypad.setTouch(KeypadButtons.A or KeypadButtons.UP)
        keypad.setController(0)
        assertEquals(KeypadButtons.A, keypad.sampleFrame())
        assertEquals(KeypadButtons.A or KeypadButtons.UP, keypad.sampleFrame())
        assertEquals(KeypadButtons.A or KeypadButtons.UP, keypad.sampleFrame())
        keypad.setTouch(0)
        keypad.setTouch(KeypadButtons.B)
        keypad.clear()
        assertEquals(0, keypad.sampleFrame())
    }
}
