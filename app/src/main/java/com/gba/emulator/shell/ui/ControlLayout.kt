package com.gba.emulator.shell.ui

import com.gba.emulator.shell.KeypadButtons
import kotlin.math.abs

internal enum class Feedback { Off, Light, Firm }

internal data class TouchProfile(
    val size: Float = 1f,
    val inset: Float = 0.15f,
    val height: Float = 0.6f,
    val opacity: Float = 0.85f,
    val feedback: Feedback = Feedback.Light,
    val visible: Boolean = true,
) {
    companion object {
        fun defaults(wide: Boolean) = TouchProfile(opacity = if (wide) 0.75f else 1f)
    }
}

internal data class TouchTarget(
    val bit: Int,
    val label: String,
    val description: String,
    val x: Float,
    val y: Float,
    val width: Float,
    val height: Float = width,
) {
    fun contains(px: Float, py: Float) = px >= x && py >= y && px < x + width && py < y + height
}

/**
 * Five 48 dp rows fit in 240 dp. Keep a 120 dp viewport below the 48 dp
 * header or use the overlay, including in a short portrait split window.
 */
internal fun deckHeight(width: Float, height: Float, visible: Boolean): Float =
    if (!visible || width > height || height < 408f) 0f else (height * 0.48f).coerceIn(240f, 360f)

/** Shared drawing and hit geometry in dp. Fit both thumb clusters even at maximum size. */
internal class ControlLayout(width: Float, height: Float, profile: TouchProfile) {
    private val row = minOf(48f * profile.size, height / 5f)
    private val side = minOf(156f * profile.size, height - row * 2, width * 0.48f)
    private val edge = (width / 2 - side) * profile.inset
    private val y = row + (height - row * 2 - side) * profile.height
    private val center = side / 2
    private val cell = side / 3
    private val action = side * 0.44f
    private val shoulder = minOf(84f * profile.size, width * 0.21f)
    private val shoulderEdge = minOf(edge, width * 0.21f - shoulder)
    private val small = minOf(84f * profile.size, width * 0.45f)
    private val keys = listOf(
        TouchTarget(KeypadButtons.L, "L", "L Shoulder Button", shoulderEdge, 0f, shoulder, row),
        TouchTarget(KeypadButtons.R, "R", "R Shoulder Button", width - shoulderEdge - shoulder, 0f, shoulder, row),
        TouchTarget(KeypadButtons.A, "A", "A Button", width - edge - action, y + side * 0.1f, action),
        TouchTarget(KeypadButtons.B, "B", "B Button", width - edge - side, y + side * 0.46f, action),
        TouchTarget(KeypadButtons.SELECT, "Select", "Select Button", width / 2 - small - width * 0.01f,
            height - row, small, row),
        TouchTarget(KeypadButtons.START, "Start", "Start Button", width / 2 + width * 0.01f,
            height - row, small, row),
    )
    val targets = keys + listOf(
        TouchTarget(KeypadButtons.UP, "▲", "D-pad Up", edge + cell, y, cell),
        TouchTarget(KeypadButtons.DOWN, "▼", "D-pad Down", edge + cell, y + cell * 2, cell),
        TouchTarget(KeypadButtons.LEFT, "◀", "D-pad Left", edge, y + cell, cell),
        TouchTarget(KeypadButtons.RIGHT, "▶", "D-pad Right", edge + cell * 2, y + cell, cell),
    )

    fun maskAt(px: Float, py: Float): Int {
        keys.firstOrNull { it.contains(px, py) }?.let { return it.bit }
        val dx = px - edge - center
        val dy = py - y - center
        if (abs(dx) > center || abs(dy) > center) return 0
        // The four empty corners are intentional diagonal zones. Keep a small neutral center.
        val threshold = maxOf(center * 0.22f, maxOf(abs(dx), abs(dy)) * 0.45f)
        val horizontal = when {
            dx < -threshold -> KeypadButtons.LEFT
            dx > threshold -> KeypadButtons.RIGHT
            else -> 0
        }
        return horizontal or when {
            dy < -threshold -> KeypadButtons.UP
            dy > threshold -> KeypadButtons.DOWN
            else -> 0
        }
    }
}

internal fun shouldVibrate(mode: Feedback, previous: Int, next: Int) =
    mode != Feedback.Off && next and previous.inv() != 0
