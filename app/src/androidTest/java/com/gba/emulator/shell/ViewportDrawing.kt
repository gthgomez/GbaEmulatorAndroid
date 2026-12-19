package com.gba.emulator.shell

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import com.gba.emulator.shell.ui.GameViewportSurfaceController

/** Measures software drawing separately from Surface locking, pacing and scan-out. */
internal fun checkViewportDrawing(): String {
    val renderer = GameViewportSurfaceController().apply { integerScale = true }
    val target = Bitmap.createBitmap(982, 666, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(target)
    try {
        val source = ShortArray(240 * 160) {
            (if ((it % 240 + it / 240) % 2 == 0) 0xf800 else 0x07e0).toShort()
        }
        val frame = renderer.prepareBitmap(source)
        fun draw() = renderer.drawFrame(canvas, frame, target.width, target.height)
        val observed = IntArray(target.width * target.height)
        fun read() = target.getPixels(observed, 0, target.width, 0, 0, target.width, target.height)
        // 4× nearest-neighbour, centered at (11, 13). Verify every boundary
        // and every letterbox pixel after drawing over a nonblack buffer.
        target.eraseColor(Color.MAGENTA)
        draw()
        read()
        for (i in observed.indices) {
            val x = i % target.width - 11
            val y = i / target.width - 13
            val expected = when {
                x !in 0 until 960 || y !in 0 until 640 -> Color.BLACK
                (x / 4 + y / 4) % 2 == 0 -> Color.RED
                else -> Color.GREEN
            }
            check(observed[i] == expected) { "Viewport pixel mismatch at $x,$y" }
        }
        val original = observed.clone()
        renderer.lcdFilter = true
        draw()
        read()
        var darkened = 0
        for (i in observed.indices) {
            if (observed[i] == original[i]) continue
            check(original[i] != Color.BLACK)
            check(Color.red(observed[i]) + Color.green(observed[i]) in 1..254)
            darkened++
        }
        check(darkened == 960 * 160) { "Expected one LCD row per guest line, got $darkened pixels" }
        fun measure(filter: Boolean): Long {
            renderer.lcdFilter = filter
            repeat(4) { draw() }
            val start = System.nanoTime()
            repeat(30) { draw() }
            return (System.nanoTime() - start) / 30
        }
        val plainA = measure(false)
        val lcdA = measure(true)
        val lcdB = measure(true)
        val plainB = measure(false)
        read()
        check(observed.contentEquals(original)) { "Turning LCD off left stale pixels" }
        return "software4x ns plain=$plainA,$plainB lcd=$lcdA,$lcdB changed=$darkened"
    } finally {
        renderer.close()
        target.recycle()
    }
}
