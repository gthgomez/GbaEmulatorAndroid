package com.gba.emulator.shell.ui

import android.graphics.Bitmap
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.gba.emulator.shell.GbaRuntimeBridge
import java.nio.ShortBuffer

object Rgb565Framebuffer {
    internal fun create() = Bitmap.createBitmap(
        GbaRuntimeBridge.SCREEN_WIDTH,
        GbaRuntimeBridge.SCREEN_HEIGHT,
        Bitmap.Config.RGB_565,
    )

    // JNI already expanded GBA green to six bits. Keep the exact same packed
    // samples in gameplay, previews and save thumbnails, including full white.
    internal fun upload(bitmap: Bitmap, pixels: ShortArray): Bitmap {
        require(pixels.size == GbaRuntimeBridge.FRAMEBUFFER_PIXELS) {
            "expected ${GbaRuntimeBridge.FRAMEBUFFER_PIXELS} pixels, got ${pixels.size}"
        }
        bitmap.copyPixelsFromBuffer(ShortBuffer.wrap(pixels))
        return bitmap
    }

    fun toImageBitmap(rgb565Pixels: ShortArray): ImageBitmap =
        FramebufferPresenter().update(rgb565Pixels).image
}

/**
 * Bitmap + monotonic generation for Compose invalidation when the [ImageBitmap] reference is reused.
 */
data class PresentedFramebuffer(
    val image: ImageBitmap,
    val generation: Int,
)

/**
 * Converts RGB565 core pixels to a fresh [ImageBitmap] each frame.
 *
 * Reusing one [Bitmap]/[ImageBitmap] and mutating via [Bitmap.setPixels] does not reliably
 * invalidate Compose's GPU texture cache on Android — the viewport sizes correctly but stays black.
 */
class FramebufferPresenter {
    private var generation = 0

    fun update(rgb565Pixels: ShortArray): PresentedFramebuffer {
        val bitmap = Rgb565Framebuffer.upload(Rgb565Framebuffer.create(), rgb565Pixels)
        bitmap.prepareToDraw()
        generation += 1
        return PresentedFramebuffer(image = bitmap.asImageBitmap(), generation = generation)
    }
}
