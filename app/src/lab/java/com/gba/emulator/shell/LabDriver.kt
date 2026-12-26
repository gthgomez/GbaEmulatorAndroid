package com.gba.emulator.shell

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.coroutines.resume

internal object LabAudio {
    init { System.loadLibrary("gbaemulator") }
    external fun begin(ms: Int, mix: Boolean): Boolean
    external fun end(): Array<ByteArray>
    external fun outputDevice(): Int
    external fun setSharedMix(on: Boolean)
}

/** The only transport is a bounded mailbox in this debuggable app's private directory. */
internal class LabDriver(
    private val activity: MainActivity, private val app: LabApplication, private val run: String,
) {
    private class MixConsentDenied : Exception()

    private val requestMix = if (android.os.Build.VERSION.SDK_INT >= 29) {
        MixCapture.register(activity) { requireFocus ->
            tracing && connected() && !activity.isDestroyed && sameDisplay() &&
                (!requireFocus || focused())
        }
    } else null
    private val model = ViewModelProvider(activity)[GameplayViewModel::class.java]
    private val files = activity.filesDir
    private val request = File(files, "lab-request")
    private val heartbeat = File(files, "lab-heartbeat")
    private var display = -1
    private fun sameDisplay() = activity.window.decorView.display?.displayId == display &&
        window.decorView.display?.displayId == display
    private fun focused() = activity.lifecycle.currentState == Lifecycle.State.RESUMED &&
        window.decorView.hasWindowFocus()
    private val window get() = app.dialog ?: activity.window
    private var tracing = false
    private var latest = JSONObject()
    private var rows = JSONArray()
    private var actions = JSONArray()

    fun sample(value: JSONObject) {
        latest = value
        if (tracing && rows.length() < 600) rows.put(value)
    }

    fun connected() = System.currentTimeMillis() - heartbeat.lastModified() in 0..9000

    private fun foreground() {
        check(focused() && sameDisplay())
        check(connected())
    }

    suspend fun serve() {
        while (true) {
            delay(120)
            val text = withContext(Dispatchers.IO) {
                if (request.length() !in 1L..12000L) return@withContext null
                request.readText().also { check(request.delete()) }
            } ?: continue
            val cmd = runCatching { JSONObject(text) }.getOrNull() ?: continue
            val requested = cmd.optInt("display", -1)
            if (cmd.optString("run") != run || requested < 0 ||
                requested != activity.window.decorView.display?.displayId) continue
            display = requested
            val id = cmd.optString("id")
            if (!Regex("[0-9a-f]{16}").matches(id)) continue
            val reply = JSONObject().put("id", id).put("run", run).put("display", display)
            val file = File(files, "lab-result.zip")
            var index = 0
            try {
                val steps = cmd.getJSONArray("actions")
                require(steps.length() in 1..48)
                rows = JSONArray()
                actions = JSONArray()
                tracing = true
                val zip = withContext(Dispatchers.IO) {
                    ZipOutputStream(file.outputStream().buffered()).apply { setLevel(0) }
                }
                try {
                    withTimeout(105000) {
                        while (index < steps.length()) {
                            val action = steps.getJSONObject(index)
                            foreground()
                            val mark = JSONObject().put("index", index).put("start_us", System.nanoTime() / 1000)
                            actions.put(mark)
                            perform(action, index, zip)
                            mark.put("end_us", System.nanoTime() / 1000)
                            index++
                        }
                    }
                    val trace = JSONObject().put("id", id).put("run", run).put("display", display)
                        .put("samples", rows).put("actions", actions)
                    write(zip, "trace.json", trace.toString().toByteArray())
                } finally {
                    tracing = false
                    withContext(NonCancellable + Dispatchers.IO) { zip.close() }
                }
                reply.put("bytes", file.length())
            } catch (e: CancellationException) {
                if (e !is TimeoutCancellationException) throw e
                reply.put("failed", index)
            } catch (e: Exception) {
                reply.put("failed", index).put("reason", e.javaClass.simpleName)
            } finally {
                tracing = false
                if (android.os.Build.VERSION.SDK_INT >= 29) MixCapture.releaseGrant()
                withContext(NonCancellable + Dispatchers.IO) {
                    val temp = File(files, "lab-reply.tmp")
                    temp.writeText(reply.toString())
                    Files.move(temp.toPath(), File(files, "lab-reply").toPath(),
                        StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                }
            }
        }
    }

    private suspend fun write(zip: ZipOutputStream, name: String, value: ByteArray) =
        withContext(Dispatchers.IO) {
            zip.putNextEntry(ZipEntry(name))
            zip.write(value)
            zip.closeEntry()
        }

    private suspend fun awaitState(test: () -> Boolean) = withTimeout(6000) {
        while (!test()) delay(50)
        foreground()
    }

    private suspend fun perform(a: JSONObject, index: Int, zip: ZipOutputStream) {
        val ms = a.optInt("ms", 0)
        require(ms in 0..30000)
        when (a.getString("action")) {
            "authorize_mix" -> {
                check(android.os.Build.VERSION.SDK_INT >= 29)
                if (!MixCapture.granted) {
                    checkNotNull(requestMix).invoke()
                    withTimeout(45000) {
                        while (!MixCapture.granted || !window.decorView.hasWindowFocus()) {
                            check(connected())
                            if (MixCapture.refused) throw MixConsentDenied()
                            delay(150)
                        }
                    }
                }
                if (a.optInt("shared") == 1) {
                    foreground()
                    check(model.route.value == MainActivity.AppRoute.Home)
                    LabAudio.setSharedMix(true)
                    app.sharedMix = true
                }
            }
            "play" -> {
                check(model.route.value == MainActivity.AppRoute.Home)
                val rom = withContext(Dispatchers.IO) { PushedRomLoader.load(activity).getOrThrow() }
                foreground()
                check(model.session.loadDebugProbe(rom))
                model.route.value = MainActivity.AppRoute.Play(rom.title)
                awaitState { app.controls?.active == true && latest.optInt("play") == 1 }
            }
            "pause" -> {
                check(app.controls?.active == true)
                app.controls!!.pause()
                awaitState { app.controls?.paused == true && app.dialog?.decorView?.hasWindowFocus() == true }
            }
            "resume" -> {
                check(app.controls?.paused == true)
                awaitState { app.controls!!.resume(); app.controls?.active == true && app.dialog == null }
            }
            "configure" -> {
                val factor = a.getInt("speed")
                val speed = PlaybackSpeedController.PlaybackSpeed.entries.single { it.multiplier == factor }
                val mode = when (a.getInt("mode")) {
                    1 -> AudioPlaybackMode.Sync
                    2 -> AudioPlaybackMode.SteadyMusic
                    else -> error("mode")
                }
                check(app.controls?.active == true)
                app.controls!!.configure(speed, mode)
                awaitState { latest.optInt("speed") == factor && latest.optInt("mode") == a.getInt("mode") }
            }
            "button" -> {
                val buttons = app.controls!!.buttons
                check(app.controls!!.active)
                val mask = a.getInt("mask")
                require(mask in 1..1023 && ms in 10..3000)
                try { buttons(mask); delay(ms.toLong()) } finally { buttons(0) }
            }
            "tap", "swipe" -> gesture(a, ms)
            "wait" -> delay(ms.toLong())
            "shot" -> {
                val image = screenshot(window)
                withContext(Dispatchers.IO) {
                    zip.putNextEntry(ZipEntry("$index.png"))
                    check(image.compress(Bitmap.CompressFormat.PNG, 100, zip))
                    zip.closeEntry()
                    image.recycle()
                }
            }
            "record" -> {
                require(ms in 500..10000)
                awaitState { app.controls?.active == true && latest.optInt("callbacks") > 0 }
                val mix = a.optInt("mix") == 1
                if (mix) check(MixCapture.begin(ms))
                lateinit var data: Array<ByteArray>
                var started = false
                var mixed: ByteArray? = null
                try {
                    withContext(NonCancellable + Dispatchers.Default) {
                        started = LabAudio.begin(ms, mix)
                        check(started)
                    }
                    val until = SystemClock.uptimeMillis() + ms
                    while (true) {
                        val remaining = until - SystemClock.uptimeMillis()
                        if (remaining <= 0L) break
                        delay(minOf(remaining, 150L))
                        foreground()
                    }
                } finally {
                    withContext(NonCancellable + Dispatchers.IO) {
                        try { if (started) data = LabAudio.end() }
                        finally { if (mix) mixed = MixCapture.end() }
                    }
                }
                write(zip, "$index.in", data[0])
                write(zip, "$index.out", data[1])
                mixed?.let { write(zip, "$index.mix", it) }
            }
            else -> error("unsupported")
        }
        foreground()
    }

    private suspend fun gesture(a: JSONObject, duration: Int) {
        val target = window
        val view = target.decorView
        val down = SystemClock.uptimeMillis()
        fun point(key: String, size: Int) = a.getInt(key).also { require(it in 0..10000) } * (size - 1) / 10000f
        val x = point("x", view.width)
        val y = point("y", view.height)
        val endX = if (a.has("x2")) point("x2", view.width) else x
        val endY = if (a.has("y2")) point("y2", view.height) else y
        fun dispatch(code: Int, progress: Float) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), code, x + (endX - x) * progress,
                y + (endY - y) * progress, 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            try { checkNotNull(target.callback).dispatchTouchEvent(event) } finally { event.recycle() }
        }
        require(duration in 10..3000)
        dispatch(MotionEvent.ACTION_DOWN, 0f)
        try {
            do {
                delay(16)
                foreground()
                check(target === window)
                val progress = (SystemClock.uptimeMillis() - down) / duration.toFloat()
                if (progress >= 1f) break
                if (a.has("x2")) dispatch(MotionEvent.ACTION_MOVE, progress)
            } while (true)
            dispatch(MotionEvent.ACTION_UP, 1f)
        } catch (e: Exception) {
            dispatch(MotionEvent.ACTION_CANCEL, 0f)
            throw e
        }
    }

    private fun View.surface(): SurfaceView? {
        if (this is SurfaceView && isShown && holder.surface.isValid) return this
        if (this is ViewGroup) for (i in 0 until childCount) getChildAt(i).surface()?.let { return it }
        return null
    }

    private suspend fun screenshot(target: Window): Bitmap {
        val root = target.decorView
        val scale = minOf(1f, 1080f / maxOf(root.width, root.height))
        val result = Bitmap.createBitmap((root.width * scale).toInt(), (root.height * scale).toInt(), Bitmap.Config.ARGB_8888)
        val handler = Handler(Looper.getMainLooper())
        suspend fun copy(block: (PixelCopy.OnPixelCopyFinishedListener) -> Unit) {
            val code = suspendCancellableCoroutine<Int> { c -> block { if (c.isActive) c.resume(it) } }
            check(code == PixelCopy.SUCCESS)
        }
        copy { PixelCopy.request(target, result, it, handler) }
        root.surface()?.let { surface ->
            val game = Bitmap.createBitmap(surface.width, surface.height, Bitmap.Config.ARGB_8888)
            copy { PixelCopy.request(surface, game, it, handler) }
            val xy = IntArray(2)
            surface.getLocationInWindow(xy)
            val rect = Rect(xy[0], xy[1], xy[0] + game.width, xy[1] + game.height)
            Canvas(result).apply { scale(scale, scale); drawBitmap(game, null, rect, null) }
            game.recycle()
        }
        return result
    }
}
