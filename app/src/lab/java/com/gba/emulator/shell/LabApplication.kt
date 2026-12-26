package com.gba.emulator.shell

import android.app.Activity
import android.app.Application
import android.os.Bundle
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.gba.emulator.shell.ui.GameplayTelemetry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Only the separate lab variant has this observer. Never reads the player's game or files. */
class LabApplication : Application(), Application.ActivityLifecycleCallbacks {
    override fun onCreate() {
        super.onCreate()
        registerActivityLifecycleCallbacks(this)
    }

    override fun onActivityCreated(activity: Activity, state: Bundle?) {
        if (activity !is MainActivity) return
        val run = activity.intent.getStringExtra("android_lab_run") ?: return
        if (!Regex("[0-9a-f]{32}").matches(run)) return
        val cache = PushedRomLoader.cacheRomFile(activity)
        val cachedAtLaunch = cache.exists()
        var seq = 0L
        activity.lifecycleScope.launch {
            activity.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                val model = ViewModelProvider(activity)[GameplayViewModel::class.java]
                while (true) {
                    delay(500)
                    val play = model.route.value is MainActivity.AppRoute.Play
                    val sample = GameplayTelemetry.latest
                    val id = activity.window.decorView.display?.displayId ?: continue
                    val metrics = JSONObject()
                        .put("play", if (play) 1 else 0)
                        .put("cached_at_launch", if (cachedAtLaunch) 1 else 0)
                    sample?.let {
                        metrics.put("frames", it.guestFrames).put("posts", it.posted)
                            .put("elapsed_ms", it.elapsedNanos / 1_000_000)
                            .put("guest_fps_milli", (it.guestFps * 1000).toLong())
                            .put("guest_stalls", it.stalls).put("step_p99_us", it.stepP99Micros)
                            .put("gap_p99_us", it.intervalP99Micros)
                            .put("discarded_ms", it.discardedNanos / 1_000_000)
                            .put("missing_stream_frames", it.unavailableAudioFrames)
                            .put("underruns", it.underruns).put("overflows", it.overflows)
                        it.audio?.let { stream ->
                            metrics.put("callbacks", stream.callbackCount).put("stream", stream.stream)
                                .put("missing", stream.underrunFrames).put("trimmed", stream.trimmedFrames)
                                .put("dropped", stream.droppedFrames).put("queued", stream.queuedFrames)
                                .put("buffer", stream.bufferFrames).put("callback_max_ns", stream.maxCallbackNanos)
                        }
                    }
                    withContext(Dispatchers.IO) {
                        // Stage only after the empty-library control has settled. No Play action.
                        if (!cachedAtLaunch && !play && seq == 5L && cache.createNewFile()) {
                            cache.writeBytes(SyntheticRom.buildPulseTestRom())
                        }
                        metrics.put("staged", if (cache.length() > 0) 1 else 0)
                        val doc = JSONObject().put("run", run).put("display", id)
                            .put("seq", ++seq).put("metrics", metrics)
                        val tmp = File(filesDir, "android-lab.tmp")
                        tmp.writeText(doc.toString())
                        Files.move(tmp.toPath(), File(filesDir, "android-lab.json").toPath(),
                            StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                    }
                }
            }
        }
    }

    override fun onActivityStarted(activity: Activity) {}
    override fun onActivityResumed(activity: Activity) {}
    override fun onActivityPaused(activity: Activity) {}
    override fun onActivityStopped(activity: Activity) {}
    override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) {}
    override fun onActivityDestroyed(activity: Activity) {}
}
