package com.gba.emulator.shell

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.media.ImageReader
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.test.platform.app.InstrumentationRegistry
import com.gba.emulator.shell.ui.GameViewportSurfaceController
import com.gba.emulator.shell.ui.PresentationMeter
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** Suspend one lock, retire the binding, reuse the holder and flood the real
 * conflated channel. Canvas pixels are offscreen. No compositor or vsync claim. */
internal fun checkBlockedPresenter(context: Context): String =
    "rebind=" + checkBlockedPresenter(context, true) + " invalidate=" + checkBlockedPresenter(context, false)

private fun checkBlockedPresenter(context: Context, rebind: Boolean): String {
    val current = if (rebind) 0 else 1
    lateinit var delegate: SurfaceHolder
    InstrumentationRegistry.getInstrumentation().runOnMainSync {
        delegate = SurfaceView(context).holder
    }
    val renderer = GameViewportSurfaceController()
    val meter = PresentationMeter(System.nanoTime())
    val pixels = ShortArray(240 * 160) { 0x001f }
    val bitmap = Bitmap.createBitmap(240, 160, Bitmap.Config.ARGB_8888)
    bitmap.eraseColor(Color.MAGENTA)
    val locked = CountDownLatch(1)
    val resume = CountDownLatch(1)
    val producer = Executors.newSingleThreadExecutor()
    ImageReader.newInstance(240, 160, PixelFormat.RGBA_8888, 2).use { reader ->
        val holder = object : SurfaceHolder by delegate {
            lateinit var callbacks: SurfaceHolder.Callback
            var locks = 0
            var unlocks = 0
            override fun getSurface() = reader.surface
            override fun getSurfaceFrame() = Rect(0, 0, 240, 160)
            override fun addCallback(callback: SurfaceHolder.Callback) { callbacks = callback }
            override fun lockCanvas(): Canvas {
                if (++locks == 1) {
                    locked.countDown()
                    check(resume.await(20, TimeUnit.SECONDS))
                }
                return Canvas(bitmap)
            }
            override fun unlockCanvasAndPost(canvas: Canvas) {
                if (++unlocks == 1) {
                    check(bitmap.getPixel(0, 0) == Color.BLACK && bitmap.getPixel(239, 159) == Color.BLACK) {
                        "Retired lock exposed the previous surface contents"
                    }
                }
            }
        }
        renderer.bindHolder(holder)
        holder.callbacks.surfaceCreated(holder)
        try {
            runBlocking {
                val presenter = launch(Dispatchers.Default) { renderer.presentFrames() }
                try {
                    renderer.submit(0, pixels, meter, null)
                    check(locked.await(10, TimeUnit.SECONDS)) { "Presenter did not lock" }
                    producer.submit {
                        if (rebind) {
                            holder.callbacks.surfaceDestroyed(holder)
                            holder.callbacks.surfaceCreated(holder)
                        } else {
                            renderer.invalidate(current)
                        }
                        renderer.submit(current - 1, pixels, meter, null) // rejected generation
                        pixels.fill(0xf800.toShort())
                        repeat(119) { renderer.submit(current, pixels, meter, null) }
                        pixels.fill(0x07e0)
                        renderer.submit(current, pixels, meter, null)
                        pixels.fill(0x001f) // producer may immediately reuse its buffer
                    }.get(10, TimeUnit.SECONDS)
                    check(renderer.lastPresentedGeneration.value == null)
                    check(meter.snapshot(System.nanoTime()).skipped == 120L)
                    resume.countDown()
                    withTimeout(10_000) { renderer.lastPresentedGeneration.first { it == current } }
                } finally {
                    resume.countDown()
                    renderer.close()
                    presenter.join()
                }
            }
            val observed = meter.snapshot(System.nanoTime())
            check(holder.locks == 2 && holder.unlocks == 2)
            check(observed.posted == 1L && observed.unavailable == 1L && observed.failed == 0L)
            check(bitmap.getPixel(0, 0) == Color.GREEN && bitmap.getPixel(239, 159) == Color.GREEN)
            return "submitted=122 skipped=${observed.skipped} invalid=${observed.unavailable} posted=${observed.posted}"
        } finally {
            producer.shutdownNow()
            holder.callbacks.surfaceDestroyed(holder)
            bitmap.recycle()
        }
    }
}
