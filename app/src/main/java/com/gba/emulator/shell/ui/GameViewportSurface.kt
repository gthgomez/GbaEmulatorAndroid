package com.gba.emulator.shell.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import com.gba.emulator.shell.GbaRuntimeBridge
import java.util.concurrent.ArrayBlockingQueue
import kotlin.math.roundToInt
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Outcome of a [GameViewportSurfaceController.presentOnSurface] attempt. Lets the frame loop
 * distinguish "emulated but never posted" from "posted" so soak telemetry can measure
 * zero-presentation stalls.
 */
enum class PresentResult {
    /** Frame was drawn and posted via [SurfaceHolder.unlockCanvasAndPost]. */
    Posted,

    /** No [SurfaceHolder] is bound (surface not created yet or already destroyed). */
    NoHolder,

    /** The holder's surface exists but is not valid. */
    InvalidSurface,

    /** [SurfaceHolder.lockCanvas] returned null (e.g. BLAST buffer pool starved). */
    LockFailed,

    /** The surface frame has zero/negative dimensions; nothing was drawn. */
    InvalidDimensions,
}

/**
 * Primary gameplay viewport: [SurfaceView] + [Canvas.drawBitmap] avoids Compose/Skia texture
 * caching issues with per-frame RGB565 uploads.
 */
class GameViewportSurfaceController {
    @Volatile var integerScale = false
    @Volatile var lcdFilter = false

    private data class Frame(
        val generation: Int,
        val pixels: ShortArray,
        val meter: PresentationMeter,
        val input: Long?,
    )

    // At most one buffer is pending, one is being drawn and one is being copied.
    private val free = ArrayBlockingQueue<ShortArray>(3).apply {
        repeat(3) { add(ShortArray(GbaRuntimeBridge.FRAMEBUFFER_PIXELS)) }
    }
    private val frames = Channel<Frame>(Channel.CONFLATED, onUndeliveredElement = {
        it.meter.skip()
        free.add(it.pixels)
    })
    private val gate = PresentationGate<SurfaceHolder>()
    val lastPresentedGeneration = gate.presented

    fun invalidate(generation: Int) = gate.invalidate(generation)

    internal fun submit(generation: Int, pixels: ShortArray, meter: PresentationMeter, input: Long?) {
        if (generation != gate.generation) return meter.skip()
        val target = free.poll() ?: return meter.skip()
        pixels.copyInto(target)
        if (frames.trySend(Frame(generation, target, meter, input)).isFailure) {
            meter.skip()
            free.add(target)
        }
    }

    suspend fun presentFrames() {
        // Owned only by the presenter. Rotate the last posted buffer back
        // into the producer pool when a new image replaces it.
        val displayed = PostedPixels()
        for (frame in frames) {
            var recycle = frame.pixels
            try {
                if (frame.generation != gate.generation) {
                    frame.meter.skip()
                    continue
                }
                val binding = gate.binding
                val integer = integerScale
                val lcd = lcdFilter
                val result = try {
                    if (binding == null) PresentResult.NoHolder
                    else {
                        // Binding, size changes and timeline resets clear gate.presented.
                        if (frame.input == null && gate.presented.value == frame.generation &&
                            displayed.matches(frame.pixels, frame.meter, integer, lcd, System.nanoTime()) &&
                            binding.holder.surface?.isValid == true) {
                            frame.meter.reuse()
                            continue
                        }
                        presentOnSurface(prepareBitmap(frame.pixels), frame.generation, binding, integer, lcd)
                    }
                } catch (_: IllegalStateException) {
                    PresentResult.LockFailed
                } catch (_: IllegalArgumentException) {
                    PresentResult.LockFailed
                }
                val now = System.nanoTime()
                frame.meter.record(result, now, frame.input, lastLockCanvasNanos, lastPresentNanos)
                if (result == PresentResult.Posted && binding != null) {
                    recycle = displayed.replace(frame.pixels, frame.meter, integer, lcd, now)
                    gate.post(binding, frame.generation)
                } else {
                    displayed.invalidate()
                }
            } finally {
                free.add(recycle)
            }
        }
    }

    fun close() {
        frames.cancel()
    }

    private val bitmap = Rgb565Framebuffer.create()
    private val paint = Paint().apply { isFilterBitmap = false }
    private val lcdPaint = Paint().apply {
        color = 0x30000000
        isAntiAlias = false
        style = Paint.Style.FILL
    }
    private val scanlines = Path()
    private val srcRect = Rect(0, 0, GbaRuntimeBridge.SCREEN_WIDTH, GbaRuntimeBridge.SCREEN_HEIGHT)
    private val dstRect = Rect()
    private val lcdBounds = Rect()

    /**
     * Wall time of the most recent [presentOnSurface] call in nanoseconds (lock + draw + post).
     * Zero when the call bailed out before locking. Written on the present thread, read by the
     * frame loop after the present coroutine completes (happens-before via structured
     * concurrency; [Volatile] kept as defensive documentation).
     */
    @Volatile
    var lastPresentNanos: Long = 0L
        private set

    /**
     * Time spent inside [SurfaceHolder.lockCanvas] in the most recent [presentOnSurface] call.
     */
    @Volatile
    var lastLockCanvasNanos: Long = 0L
        private set

    fun bind(surfaceView: SurfaceView) = bindHolder(surfaceView.holder)

    internal fun bindHolder(target: SurfaceHolder) {
        target.addCallback(
            object : SurfaceHolder.Callback {
                override fun surfaceCreated(holder: SurfaceHolder) {
                    gate.bind(holder)
                }

                override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                    gate.bind(holder)
                }

                override fun surfaceDestroyed(holder: SurfaceHolder) {
                    gate.unbind(holder)
                }
            },
        )
    }

    fun prepareBitmap(rgb565Pixels: ShortArray): Bitmap =
        Rgb565Framebuffer.upload(bitmap, rgb565Pixels)

    /** Same draw path for a locked Surface buffer and the offline Canvas probe.
     * Call on the presentation thread only. The paint and scratch coordinates are reused. */
    internal fun drawFrame(
        canvas: Canvas, frameBitmap: Bitmap, viewWidth: Int, viewHeight: Int,
        integer: Boolean = integerScale, lcd: Boolean = lcdFilter,
    ) {
        if (viewWidth <= 0 || viewHeight <= 0) return
        val scale = viewportScale(viewWidth, viewHeight, integer)
        // Truncating can discard a full column even when the width sets the scale.
        val drawnWidth = (GbaRuntimeBridge.SCREEN_WIDTH * scale).roundToInt().coerceIn(1, viewWidth)
        val drawnHeight = (GbaRuntimeBridge.SCREEN_HEIGHT * scale).roundToInt().coerceIn(1, viewHeight)
        val left = (viewWidth - drawnWidth) / 2
        val top = (viewHeight - drawnHeight) / 2
        dstRect.set(left, top, left + drawnWidth, top + drawnHeight)
        // Clear letterboxes on every acquired buffer, including after resize.
        if (drawnWidth != viewWidth || drawnHeight != viewHeight) canvas.drawColor(Color.BLACK)
        canvas.drawBitmap(frameBitmap, srcRect, dstRect, paint)
        if (lcd && scale >= 2f) {
            if (lcdBounds != dstRect) {
                lcdBounds.set(dstRect)
                val lines = GbaRuntimeBridge.SCREEN_HEIGHT
                val thickness = (drawnHeight / (4f * lines)).roundToInt().coerceAtLeast(1)
                // Exact, integral bands include both end pixels even when the
                // viewport touches the Canvas clip. Rebuild only after a resize.
                scanlines.rewind()
                repeat(lines) { row ->
                    val bottom = top + lcdRowEnd(row, drawnHeight)
                    scanlines.addRect(left.toFloat(), (bottom - thickness).toFloat(),
                        dstRect.right.toFloat(), bottom.toFloat(), Path.Direction.CW)
                }
            }
            canvas.drawPath(scanlines, lcdPaint)
        }
    }

    /**
     * Draws [frameBitmap] onto the surface and posts it. Safe to call from the emulation loop
     * thread (classic render-thread pattern); bails out without locking when the surface is not
     * valid (e.g. BLAST buffer starvation or a destroyed SurfaceView) so the caller never blocks
     * the main thread on [SurfaceHolder.lockCanvas]. Note that [Surface.isValid] is not a
     * zero-wait guarantee: [SurfaceHolder.lockCanvas] can still be throttled while the surface
     * is available, and a slow lock blocks this (non-main) thread. Returns
     * [PresentResult.Posted] only when [SurfaceHolder.unlockCanvasAndPost] actually ran.
     */
    private fun presentOnSurface(
        frameBitmap: Bitmap,
        generation: Int,
        binding: PresentationGate.Binding<SurfaceHolder>,
        integer: Boolean,
        lcd: Boolean,
    ): PresentResult {
        lastPresentNanos = 0L
        lastLockCanvasNanos = 0L
        val presentStartNanos = System.nanoTime()
        if (binding !== gate.binding) return PresentResult.InvalidSurface
        val holder = binding.holder
        val surface = holder.surface ?: return PresentResult.NoHolder
        if (!surface.isValid) {
            return PresentResult.InvalidSurface
        }
        val lockStartNanos = System.nanoTime()
        val canvas = holder.lockCanvas() ?: run {
            lastPresentNanos = System.nanoTime() - presentStartNanos
            return PresentResult.LockFailed
        }
        lastLockCanvasNanos = System.nanoTime() - lockStartNanos
        try {
            if (binding !== gate.binding || generation != gate.generation) {
                // A successful lock has to be posted even if retired while
                // waiting for it. Never expose the previous buffer contents.
                canvas.drawColor(Color.BLACK)
                return PresentResult.InvalidSurface
            }
            val viewWidth = holder.surfaceFrame.width()
            val viewHeight = holder.surfaceFrame.height()
            if (viewWidth <= 0 || viewHeight <= 0) {
                canvas.drawColor(Color.BLACK)
                return PresentResult.InvalidDimensions
            }
            drawFrame(canvas, frameBitmap, viewWidth, viewHeight, integer, lcd)
        } finally {
            holder.unlockCanvasAndPost(canvas)
            lastPresentNanos = System.nanoTime() - presentStartNanos
        }
        return PresentResult.Posted
    }
}

@Composable
fun GameViewportSurface(
    controller: GameViewportSurfaceController,
    modifier: Modifier = Modifier,
) {
    AndroidView(
        modifier = modifier,
        factory = { context ->
            SurfaceView(context).apply {
                // Retain an input target in touch mode so the first D-pad press reaches gameplay.
                isFocusableInTouchMode = true
                isFocusedByDefault = true
                controller.bind(this)
                post { requestFocus() }
            }
        },
    )
}


/** Only a successful Canvas post supplies a reference image. An exact
 * comparison avoids collisions. Reuse never extends the refresh deadline. */
internal class PostedPixels {
    private var pixels = ShortArray(GbaRuntimeBridge.FRAMEBUFFER_PIXELS)
    private var session: PresentationMeter? = null
    private var lastPost = 0L
    private var integer = false
    private var lcd = false

    fun matches(next: ShortArray, meter: PresentationMeter, scale: Boolean, filter: Boolean, now: Long) =
        session === meter && now - lastPost in 0L until 25_000_000L &&
            scale == integer && filter == lcd && pixels.contentEquals(next)

    fun replace(next: ShortArray, meter: PresentationMeter, scale: Boolean, filter: Boolean, now: Long): ShortArray {
        val recycle = pixels
        pixels = next
        session = meter
        integer = scale
        lcd = filter
        lastPost = now
        return recycle
    }

    fun invalidate() { session = null }
}

// Exclusive destination boundary using nearest-neighbour pixel centres.
// Exact half-pixel ties belong to the following source row.
internal fun lcdRowEnd(row: Int, drawnHeight: Int): Int {
    val lines = GbaRuntimeBridge.SCREEN_HEIGHT
    return ((row + 1) * drawnHeight + (lines - 1) / 2) / lines
}

internal fun viewportScale(width: Int, height: Int, integer: Boolean): Float {
    val fit = minOf(
        width.toFloat() / GbaRuntimeBridge.SCREEN_WIDTH,
        height.toFloat() / GbaRuntimeBridge.SCREEN_HEIGHT,
    )
    return if (integer && fit >= 1f) fit.toInt().toFloat() else fit
}

/** Android may reuse the very same holder after destruction. Each binding is a distinct lifetime.
 * Only readiness publication takes this monitor. Canvas operations never hold it.
 */
internal class PresentationGate<T : Any> {
    class Binding<T>(val holder: T)

    private val ready = MutableStateFlow<Int?>(null)
    val presented = ready.asStateFlow()
    @Volatile var binding: Binding<T>? = null
        private set
    @Volatile var generation = 0
        private set

    @Synchronized fun invalidate(next: Int) {
        generation = next
        ready.value = null
    }

    @Synchronized fun bind(holder: T) {
        binding = Binding(holder)
        ready.value = null
    }

    @Synchronized fun unbind(holder: T) {
        if (binding?.holder !== holder) return
        binding = null
        ready.value = null
    }

    @Synchronized fun post(target: Binding<T>, frameGeneration: Int) {
        if (target === binding && generation == frameGeneration) ready.value = frameGeneration
    }
}
