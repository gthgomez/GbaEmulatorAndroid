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
internal class LabApplication : Application(), Application.ActivityLifecycleCallbacks, PlaybackObserver {
    override var controls: PlaybackControls? = null
    override var dialog: android.view.Window? = null
    var sharedMix = false
    private val audio by lazy { getSystemService(android.media.AudioManager::class.java) }
    private var routeType = 0
    private var device = -1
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
        val driver = LabDriver(activity, this, run)
        activity.lifecycleScope.launch {
            driver.serve()
        }
        // The initial probes can take longer than a short screen timeout.
        // Release the wake request if the broker or wireless link disappears.
        val launch = android.os.SystemClock.elapsedRealtime()
        val keepOn = android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        activity.window.addFlags(keepOn)
        activity.lifecycleScope.launch {
            activity.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                val model = ViewModelProvider(activity)[GameplayViewModel::class.java]
                while (true) {
                    delay(250)
                    val awake = android.os.SystemClock.elapsedRealtime() - launch < 45000 || driver.connected()
                    if (awake != (activity.window.attributes.flags and keepOn != 0)) {
                        if (awake) activity.window.addFlags(keepOn) else activity.window.clearFlags(keepOn)
                    }
                    val outputId = LabAudio.outputDevice()
                    if (device != outputId) {
                        device = outputId
                        routeType = getSystemService(android.media.AudioManager::class.java)
                            .getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS)
                            .firstOrNull { it.id == device }?.type ?: 0
                    }
                    val play = model.route.value is MainActivity.AppRoute.Play
                    val sample = GameplayTelemetry.latest
                    val id = activity.window.decorView.display?.displayId ?: continue
                    val metrics = JSONObject()
                        .put("play", if (play) 1 else 0)
                        .put("t_us", System.nanoTime() / 1000)
                        .put("paused", if (controls?.paused == true) 1 else 0)
                        .put("focus", if (controls?.audioFocus == true) 1 else 0)
                        .put("output_hint", routeType)
                        .put("quiet_fixture", 1)
                        .put("mix_shared", if (sharedMix) 1 else 0)
                        .put("media_volume", audio.getStreamVolume(android.media.AudioManager.STREAM_MUSIC))
                        .put("ready", if (controls?.active == true) 1 else 0)
                        .put("cached_at_launch", if (cachedAtLaunch) 1 else 0)
                    if (play) sample?.let {
                        metrics.put("epoch", it.sessionId / 1000)
                            .put("speed", when (it.speed) {
                                "1×" -> 1; "2×" -> 2; "3×" -> 3; "4×" -> 4; "Max" -> 0; else -> -1
                            })
                            .put("mode", when (it.mode) {
                                "Sync" -> 1; "SteadyMusic" -> 2; "Mute" -> 3; else -> -1
                            })
                            .put("frames", it.guestFrames).put("posts", it.posted)
                            .put("elapsed_ms", it.elapsedNanos / 1_000_000)
                            .put("guest_fps_milli", (it.guestFps * 1000).toLong())
                            .put("guest_stalls", it.stalls).put("step_p99_us", it.stepP99Micros)
                            .put("gap_p99_us", it.intervalP99Micros)
                            .put("discarded_ms", it.discardedNanos / 1_000_000)
                            .put("missing_stream_frames", it.unavailableAudioFrames)
                            .put("underruns", it.underruns).put("overflows", it.overflows)
                        it.audio?.let { stream ->
                            metrics.put("callbacks", stream.callbackCount).put("stream", stream.stream)
                                .put("stretched", stream.stretchFrames)
                                .put("trims", stream.trimEvents)
                                .put("missing", stream.underrunFrames).put("trimmed", stream.trimmedFrames)
                                .put("dropped", stream.droppedFrames).put("queued", stream.queuedFrames)
                                .put("buffer", stream.bufferFrames).put("callback_max_ns", stream.maxCallbackNanos)
                        }
                    }
                    driver.sample(JSONObject(metrics.toString()))
                    withContext(Dispatchers.IO) {
                        // Stage only after the empty-library control has settled. No Play action.
                        if (!cachedAtLaunch && !play && seq == 11L && cache.createNewFile()) {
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
