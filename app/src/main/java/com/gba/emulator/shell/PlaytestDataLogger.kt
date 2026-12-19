package com.gba.emulator.shell

import android.content.Context
import android.provider.Settings
import android.util.Log
import java.io.File
import java.io.IOException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Optional local developer CSV. Never included in a shareable report. */
class PlaytestDataLogger(private val context: Context) {
    data class FrameMetrics(
        val frameIndex: Int,
        val frameMs: Double,
        val cyclesDelta: Long,
        val executedSteps: Int,
        val renderedScanlines: Int,
        val audioSamples: Int,
        val playbackUnderruns: Int,
        val coreUnderruns: Int,
    )

    private var batch = ArrayList<FrameMetrics>()
    // Accessed only on the shared writer, serializing creation, retention and appends across resumes.
    private var file: File? = null
    @Volatile var enabled = false
        private set

    fun startSession() {
        enabled = try {
            Settings.Global.getInt(context.contentResolver, "gba_playtest_logging", 0) != 0
        } catch (_: SecurityException) {
            false
        }
    }

    fun logFrame(metrics: FrameMetrics) {
        if (!enabled) return
        batch.add(metrics)
        if (batch.size >= 300) flush()
    }

    private fun flush() {
        if (batch.isEmpty()) return
        val rows = batch
        batch = ArrayList()
        try {
            writer.execute {
                try {
                    val trace = file ?: newTrace().also { file = it }
                    val csv = buildString {
                        for (m in rows) with(m) {
                            appendLine("$frameIndex,$frameMs,$cyclesDelta,$executedSteps,$renderedScanlines," +
                                "$audioSamples,$playbackUnderruns,$coreUnderruns")
                        }
                    }
                    // All fields are ASCII. Never block gameplay waiting for a full queue or storage.
                    if (trace.length() + csv.length <= MAX_BYTES) trace.appendText(csv)
                    else enabled = false
                } catch (_: IOException) {
                    enabled = false
                    Log.w(TAG, "Local trace stopped after a storage error")
                }
            }
        } catch (_: RejectedExecutionException) {
            enabled = false
            Log.w(TAG, "Local trace stopped because the writer fell behind")
        }
    }

    private fun newTrace(): File {
        val dir = File(context.cacheDir, "frame-traces")
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Trace storage unavailable")
        val old = dir.listFiles { f -> f.name.startsWith("frames-") && f.extension == "csv" }
            ?: throw IOException("Trace directory unreadable")
        old.sortedByDescending { it.lastModified() }.drop(1).forEach {
            if (!it.delete()) throw IOException("Trace rotation failed")
        }
        return File.createTempFile("frames-", ".csv", dir).apply {
            writeText("frame_index,frame_ms,cycles_delta,executed_steps,rendered_scanlines," +
                "audio_samples,playback_underruns,core_underruns\n")
        }
    }

    fun close() {
        enabled = false
        flush()
    }

    private companion object {
        const val TAG = "PlaytestDataLogger"
        const val MAX_BYTES = 8L * 1024 * 1024
        val writer = ThreadPoolExecutor(0, 1, 5, TimeUnit.SECONDS, ArrayBlockingQueue(2))
    }
}
