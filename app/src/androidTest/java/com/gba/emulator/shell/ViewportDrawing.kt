package com.gba.emulator.shell

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import com.gba.emulator.shell.ui.GameViewportSurfaceController
import com.gba.emulator.shell.ui.Rgb565Framebuffer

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
        checkPackedColors(renderer)
        checkFractionalViewport(renderer)
        return "software4x ns plain=$plainA,$plainB lcd=$lcdA,$lcdB changed=$darkened"
    } finally {
        renderer.close()
        target.recycle()
    }
}

// Exercise every RGB565 value and verify that a later upload cannot change a thumbnail.
private fun checkPackedColors(renderer: GameViewportSurfaceController) {
    val pixels = ShortArray(240 * 160)
    val live = IntArray(pixels.size)
    val preview = IntArray(pixels.size)
    for (start in listOf(0, 32768)) {
        for (index in pixels.indices) pixels[index] = (start + index).toShort()
        renderer.prepareBitmap(pixels).getPixels(live, 0, 240, 0, 0, 240, 160)
        val thumbnail = Rgb565Framebuffer.toImageBitmap(pixels).asAndroidBitmap()
        try {
            pixels.fill(0)
            renderer.prepareBitmap(pixels)
            thumbnail.getPixels(preview, 0, 240, 0, 0, 240, 160)
            check(preview.contentEquals(live)) { "RGB565 game and thumbnail disagree" }
            if (start == 0) {
                check(preview[0] == Color.BLACK && preview[31] == Color.BLUE && preview[2016] == Color.GREEN)
            } else {
                check(preview[0xf800 - start] == Color.RED && preview[0xffff - start] == Color.WHITE)
            }
        } finally {
            thumbnail.recycle()
        }
    }
}

private fun checkFractionalViewport(renderer: GameViewportSurfaceController) {
    val frame = renderer.prepareBitmap(ShortArray(240 * 160) { 0xffff.toShort() })
    // Width limits the image to 607 x 404.67. Round to 405 and center it.
    val target = Bitmap.createBitmap(607, 461, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(target)
    try {
        renderer.integerScale = false
        for (filter in listOf(false, true, false)) {
            renderer.lcdFilter = filter
            renderer.drawFrame(canvas, frame, target.width, target.height)
            for (y in 0 until target.height) {
                val line = y - 28
                fun guestRow(at: Int) = (2 * at + 1) * 160 / (2 * 405)
                for (x in intArrayOf(0, 303, 606)) {
                    val pixel = target.getPixel(x, y)
                    val expectedBand = filter && line in 0 until 405 && guestRow(line) != guestRow(line + 1)
                    val correct = when {
                        line !in 0 until 405 -> pixel == Color.BLACK
                        expectedBand -> Color.red(pixel) in 206..208 && Color.green(pixel) in 206..208 &&
                            Color.blue(pixel) in 206..208 && Color.alpha(pixel) == 255
                        else -> pixel == Color.WHITE
                    }
                    check(correct) {
                        "Fractional viewport at $x,$y line=$line lcd=$filter band=$expectedBand pixel=${pixel.toUInt().toString(16)}"
                    }
                }
            }
        }
    } finally {
        target.recycle()
    }
}
