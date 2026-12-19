package com.gba.emulator.shell.ui

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.Debug
import android.os.PowerManager
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import com.gba.emulator.shell.BuildConfig
import kotlinx.coroutines.delay

/** Optional minute trace, checkpointed every 15 active seconds and on pause. */
internal object SoakMonitor {
    private var prefs: SharedPreferences? = null
    private var lastWrite = 0L
    private var thermal = -1
    private var hz = -1
    private var heapMiB = -1L
    private var progress = SoakProgress()
    var checkpoint by mutableStateOf(SoakProgress())
        private set
    private val build = "${BuildConfig.APP_REVISION}.${BuildConfig.VERSION_CODE}"

    @Synchronized fun attach(context: Context) {
        if (prefs != null) return
        val p = context.getSharedPreferences("guided-soak", Context.MODE_PRIVATE)
        prefs = p
        if (p.getString("build", null) == build) {
            progress = SoakProgress(p.getBoolean("active", false), p.getLong("time", 0),
                p.getLong("guest", 0), p.getLong("posted", 0), p.getLong("stalls", 0),
                p.getLong("gaps", 0), p.getLong("overflows", 0), p.getInt("segments", 0),
                p.getLong("longest", 0), validatedTrace(p.getString("trace", "")),
                skips = p.getLong("skips", 0), postStalls = p.getLong("postStalls", 0),
                noAudio = p.getLong("noAudio", 0))
            checkpoint = progress
            lastWrite = progress.elapsed
        }
    }

    @Synchronized fun start() {
        progress = SoakProgress(active = true)
        save()
    }

    @Synchronized fun stop() {
        progress = progress.copy(active = false)
        save()
    }

    @Synchronized fun sensors(level: Int, refresh: Int, heap: Long) {
        thermal = level
        hz = refresh
        heapMiB = heap
    }

    @Synchronized fun record(snapshot: GameplaySnapshot, ended: Boolean) {
        if (!progress.active) return
        progress = progress.advance(LoopSample(snapshot.sessionId, snapshot.elapsedNanos, snapshot.guestFrames,
            snapshot.posted, snapshot.stalls, snapshot.underruns, snapshot.overflows,
            snapshot.presentation.skipped, snapshot.presentation.stalls,
            if (snapshot.guestFrames > 0) snapshot.intervalP95Micros else -1,
            if (snapshot.guestFrames > 0) snapshot.intervalP99Micros else -1,
            if (snapshot.posted > 0) snapshot.presentation.gap.p95 else -1,
            if (snapshot.posted > 0) snapshot.presentation.gap.p99 else -1,
            snapshot.unavailableAudioFrames), thermal, hz, heapMiB)
        if (ended || !progress.active || progress.elapsed - lastWrite >= 15_000_000_000L) save()
    }

    private fun save() {
        val s = progress
        checkpoint = s
        lastWrite = s.elapsed
        prefs?.edit()?.putString("build", build)?.putBoolean("active", s.active)?.putLong("time", s.elapsed)
            ?.putLong("guest", s.guest)?.putLong("posted", s.posted)?.putLong("stalls", s.stalls)
            ?.putLong("gaps", s.gaps)?.putLong("overflows", s.overflows)?.putInt("segments", s.segments)
            ?.putLong("skips", s.skips)?.putLong("postStalls", s.postStalls)?.putLong("noAudio", s.noAudio)
            ?.putLong("longest", s.longest)?.putString("trace", s.trace)?.apply()
    }
}

@Composable
internal fun GuidedSoakIndicator(visible: Boolean = true) {
    val context = LocalContext.current
    val view = LocalView.current
    remember(context) { SoakMonitor.attach(context) }
    val s = SoakMonitor.checkpoint
    if (!s.active) return
    LaunchedEffect(view) {
        val power = context.getSystemService(PowerManager::class.java)
        while (true) {
            val thermal = if (Build.VERSION.SDK_INT >= 29) power?.currentThermalStatus ?: -1 else -1
            val runtime = Runtime.getRuntime()
            SoakMonitor.sensors(thermal, view.display?.refreshRate?.toInt() ?: -1,
                (runtime.totalMemory() - runtime.freeMemory() + Debug.getNativeHeapAllocatedSize()) / 1048576)
            delay(10_000)
        }
    }
    if (visible) Text("Soak ${s.elapsed / MINUTE_NS}/60 min", color = Color.White,
        style = MaterialTheme.typography.labelSmall, maxLines = 1,
        modifier = Modifier.background(Color.Black.copy(alpha = 0.72f), MaterialTheme.shapes.small)
            .padding(horizontal = 6.dp, vertical = 2.dp))
}
