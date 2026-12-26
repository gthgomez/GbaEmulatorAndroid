package com.gba.emulator.shell.ui

import android.content.Context
import android.os.Build
import android.os.PerformanceHintManager
import android.os.Process
import androidx.annotation.RequiresApi
import com.gba.emulator.shell.EmulationFramePacer

/** Bind scheduling feedback only to the dedicated emulation thread for active play. */
internal interface GameplayHints : AutoCloseable {
    val active: Boolean
    fun report(speed: Int, elapsedNs: Long)

    companion object {
        fun open(context: Context): GameplayHints? {
            if (Build.VERSION.SDK_INT < 31) return null
            return try {
                AndroidHints.open(context)
            } catch (_: RuntimeException) {
                null // Optional service can be unavailable on vendor builds.
            }
        }
    }
}

// Leave a small part of each slot for input, presenting and queuing audio.
// Max is unbounded and muted. Cap feedback at the same target as 4x.
internal fun workTargetNs(speed: Int) =
    (EmulationFramePacer.GBA_FRAME_NS * 9 / 10) / speed.coerceIn(1, 4)

@RequiresApi(31)
private class AndroidHints(private val session: PerformanceHintManager.Session) : GameplayHints {
    private var target = workTargetNs(1)
    override var active = true
        private set

    override fun report(speed: Int, elapsedNs: Long) {
        if (!active || elapsedNs <= 0) return
        try {
            val desired = workTargetNs(speed)
            if (target != desired) {
                session.updateTargetWorkDuration(desired)
                target = desired
            }
            session.reportActualWorkDuration(elapsedNs)
        } catch (_: RuntimeException) {
            close()
        }
    }

    override fun close() {
        if (!active) return
        active = false
        try { session.close() } catch (_: RuntimeException) { /* Optional hint session only. */ }
    }

    companion object {
        fun open(context: Context): GameplayHints? =
            context.getSystemService(PerformanceHintManager::class.java)
                ?.createHintSession(intArrayOf(Process.myTid()), workTargetNs(1))
                ?.let { AndroidHints(it) }
    }
}
