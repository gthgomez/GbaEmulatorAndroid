package com.gba.emulator.shell.ui

import com.gba.emulator.shell.KeypadButtons
import org.junit.Assert.*
import org.junit.Test

class ControlLayoutTest {
    @Test
    fun smallPortraitDeckPreservesViewportAndDefaultTargetSizes() {
        for ((width, height) in listOf(300f to 408f, 320f to 480f, 360f to 620f, 412f to 860f)) {
            val deck = deckHeight(width, height, true)
            assertTrue(height - deck - 48 >= 120f)
            assertTrue(ControlLayout(width, deck, TouchProfile.defaults(false)).targets.all {
                it.width >= 48f && it.height >= 48f
            })
        }
        assertEquals(360f, deckHeight(412f, 860f, true), 0f)
        assertEquals(620f * 0.48f, deckHeight(360f, 620f, true), 0f)
        assertEquals(0f, deckHeight(280f, 360f, true), 0f)
        assertEquals(0f, deckHeight(720f, 420f, true), 0f)
        assertEquals(0f, deckHeight(412f, 860f, false), 0f)
    }

    @Test
    fun everyKeyRemainsReachableAcrossOrientationSizeAndInsetExtremes() {
        for ((width, height) in listOf(220 to 128, 320 to 250, 380 to 360, 880 to 360, 1024 to 600, 1200 to 800)) {
            for (size in listOf(0.9f, 1f, 1.4f)) for (inset in listOf(0f, 0.5f, 1f)) for (vertical in listOf(0f, 1f)) {
                val layout = ControlLayout(width.toFloat(), height.toFloat(), TouchProfile(size, inset, vertical))
                assertEquals(10, layout.targets.size)
                for (key in layout.targets) {
                    assertTrue(key.x >= -0.001f && key.y >= -0.001f)
                    assertTrue(key.x + key.width <= width + 0.001f && key.y + key.height <= height + 0.001f)
                    assertEquals(key.bit, layout.maskAt(key.x + key.width / 2, key.y + key.height / 2))
                }
            }
        }
    }

    @Test
    fun diagonalThumbAndFourSimultaneousButtonsCanReleaseIndependently() {
        val layout = ControlLayout(820f, 340f, TouchProfile())
        fun target(bit: Int) = layout.targets.single { it.bit == bit }
        fun center(bit: Int) = target(bit).let { layout.maskAt(it.x + it.width / 2, it.y + it.height / 2) }
        val up = target(KeypadButtons.UP)
        val right = target(KeypadButtons.RIGHT)
        val diagonal = layout.maskAt(right.x + right.width / 2, up.y + up.height / 2)
        assertEquals(KeypadButtons.UP or KeypadButtons.RIGHT, diagonal)
        val held = diagonal or center(KeypadButtons.L) or center(KeypadButtons.R)
        val pressed = held or center(KeypadButtons.A) or center(KeypadButtons.B)
        assertEquals(0x353, pressed)
        assertEquals(0x350, held)
        assertEquals(0, layout.maskAt(up.x + up.width / 2, right.y + right.height / 2))
        assertEquals(0, layout.maskAt(-1f, -1f))
    }

    @Test
    fun hapticsOnlyFireForNewPressesWhileEnabled() {
        assertFalse(shouldVibrate(Feedback.Off, 0, 1))
        assertFalse(shouldVibrate(Feedback.Light, 3, 1))
        assertFalse(shouldVibrate(Feedback.Firm, 3, 3))
        assertTrue(shouldVibrate(Feedback.Light, 1, 3))
        assertTrue(shouldVibrate(Feedback.Firm, 1, 2))
    }
}
