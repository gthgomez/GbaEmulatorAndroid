package com.gba.emulator.shell.ui

import android.util.Log
import com.gba.emulator.shell.ApuAudioEngine
import com.gba.emulator.shell.AudioPlaybackMode
import com.gba.emulator.shell.BuildConfig
import com.gba.emulator.shell.EmulationFramePacer
import com.gba.emulator.shell.EmulatorSession
import com.gba.emulator.shell.GbaRuntimeBridge
import com.gba.emulator.shell.PlaybackSpeedController
import com.gba.emulator.shell.PlaytestDataLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield

/** Runs on the gameplay dispatcher. The viewport accepts a frame without waiting for Canvas. */
internal class GameplayLoop(
    private val session: EmulatorSession,
    private val viewport: GameViewportSurfaceController,
    private val audio: ApuAudioEngine,
    private val logger: PlaytestDataLogger,
) {
    data class Controls(
        val speed: PlaybackSpeedController.PlaybackSpeed = PlaybackSpeedController.PlaybackSpeed.One,
        val audioMode: AudioPlaybackMode = AudioPlaybackMode.Sync,
    )

    data class Metrics(
        val step: GbaRuntimeBridge.FrameResult,
        val completedFrames: Int,
        val stepMillis: Double,
        val batchFrames: Int,
        val underruns: Int,
        val behindSchedule: Boolean,
        val video: GbaRuntimeBridge.VideoDiagnostics?,
    )

    suspend fun run(
        title: String,
        generation: Int,
        ignoreAbnormalStop: Boolean,
        controls: () -> Controls,
        sampleButtons: () -> Int,
        reportSaveError: (Throwable) -> Unit,
        report: (Metrics) -> Unit,
    ): GbaRuntimeBridge.FrameResult? {
        val pacer = EmulationFramePacer()
        val speed = PlaybackSpeedController()
        val video = ShortArray(GbaRuntimeBridge.FRAMEBUFFER_PIXELS)
        val pcm = ShortArray(GbaRuntimeBridge.AUDIO_BATCH_CAPACITY)
        var lastControls: Controls? = null
        var lastButtons: Int? = null
        var completed = 0
        var fresh = 0
        var guestCycles = 0L
        var nextAudit = 60
        var audioRetryAt = 0L
        var discardedNanos = 0L
        val started = System.nanoTime()
        logger.startSession(title)
        try {
            while (currentCoroutineContext().isActive) {
                val now = System.nanoTime()
                val wake = pacer.onWake(now)
                discardedNanos += wake.discardedNs
                val current = controls()
                val unlimited = current.speed == PlaybackSpeedController.PlaybackSpeed.Max
                if (!unlimited && wake.slotsDue == 0) {
                    delay((pacer.nanosUntilNextSlot(now) + 999_999L) / 1_000_000L)
                    continue
                }
                if (current != lastControls) {
                    speed.setSpeed(current.speed)
                    audio.setSteadyMusicEnabled(current.audioMode == AudioPlaybackMode.SteadyMusic)
                    audio.setPlaybackRateMultiplier(
                        if (current.audioMode == AudioPlaybackMode.Sync) speed.playbackRateMultiplier else 1f,
                    )
                    lastControls = current
                }
                val wantAudio = !unlimited && current.audioMode != AudioPlaybackMode.Mute
                if (!wantAudio) {
                    audio.stop()
                } else if (now >= audioRetryAt) {
                    if (!audio.start()) Log.w(LOG_TAG, "audio stream unavailable; retrying in gameplay")
                    audioRetryAt = now + 1_000_000_000L
                }

                val count = if (unlimited) 1 else speed.stepsForWallSlots(wake.slotsDue)
                repeat(count) {
                    if (!currentCoroutineContext().isActive) return null
                    val buttons = sampleButtons()
                    if (buttons != lastButtons) {
                        session.setButtonMask(buttons)
                        lastButtons = buttons
                    }
                    val stepStarted = System.nanoTime()
                    val result = session.stepGameplayFrame(video, pcm) ?: return null
                    val frame = result.frame
                    val stepMillis = (System.nanoTime() - stepStarted) / 1_000_000.0
                    guestCycles += frame.schedulerCyclesDelta
                    if (frame.status != GbaRuntimeBridge.RuntimeStatus.Ok ||
                        frame.stopReason == GbaRuntimeBridge.StopReason.Unknown ||
                        (frame.stopReason != GbaRuntimeBridge.StopReason.MaxSteps && !ignoreAbnormalStop)
                    ) return frame
                    if (!frame.frameComplete) return@repeat
                    completed++
                    if (wantAudio && result.audioBatchSize > 0) audio.enqueueBatch(pcm, result.audioBatchSize)
                    if (frame.hasFreshVideo) {
                        viewport.submit(generation, video)
                        fresh++
                    }

                    val underruns = audio.playbackUnderruns
                    logger.logFrame(
                        PlaytestDataLogger.FrameMetrics(
                            completed, stepMillis, frame.schedulerCyclesDelta, frame.executedSteps,
                            frame.renderedScanlines, frame.audioSamples, underruns, frame.audioUnderruns,
                            frame.stateHash, frame.stopReason.name, "0x${frame.finalPc.toUInt().toString(16)}",
                        ),
                    )
                    if (completed == 1 || completed % 30 == 0) {
                        val diagnostics = if (BuildConfig.DEBUG) session.getVideoDiagnostics() else null
                        report(Metrics(frame, completed, stepMillis, result.audioBatchSize / 2, underruns,
                            wake.behindSchedule, diagnostics))
                    }
                    if (completed == nextAudit) {
                        val present = viewport.stats
                        val sound = audio.metrics
                        Log.i(LOG_TAG, "gameplay completed=$completed fresh=$fresh posted=${present.posted} " +
                            "unavailable=${present.unavailable} canvasFailed=${present.failed} " +
                            "guestCycles=$guestCycles wallNanos=${System.nanoTime() - started} " +
                            "discardedWallNanos=$discardedNanos audio=$sound unavailableAudioFrames=${audio.framesWithoutStream}")
                        if (completed % 300 == 0) {
                            withContext(Dispatchers.IO) { session.flushCartridgeSave() }.onFailure(reportSaveError)
                        }
                        nextAudit = if (nextAudit == 60) 300 else nextAudit + 300
                    }
                }
                if (unlimited) yield()
            }
        } finally {
            session.setButtonMask(0)
            audio.stop()
            logger.close()
            withContext(NonCancellable + Dispatchers.IO) { session.notifyEmulationPaused() }
                .onFailure(reportSaveError)
        }
        return null
    }

    private companion object {
        const val LOG_TAG = "FlowframeEmu"
    }
}
