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
            val y = i / target.width - 13
            val color = observed[i]
            if (original[i] == Color.BLACK || y % 4 != 3) {
                check(color == original[i]) { "Unexpected LCD mark at pixel $i" }
                continue
            }
            // A 0x30 black overlay leaves 207/255 of the original channel.
            // Allow one unit for rounding by the software rasterizer.
            check(Color.alpha(color) == 255 && Color.blue(color) == 0)
            if (original[i] == Color.RED) {
                check(Color.red(color) in 206..208 && Color.green(color) == 0)
            } else {
                check(Color.green(color) in 206..208 && Color.red(color) == 0)
            }
            darkened++
        }
        check(darkened == 960 * 160) { "Expected one LCD row per guest line, got $darkened pixels" }
        renderer.lcdFilter = false
        draw()
        read()
        check(observed.contentEquals(original)) { "LCD residue on first unfiltered frame" }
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
