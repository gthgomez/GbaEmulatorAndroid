package com.gba.emulator.shell.ui

import android.util.Log
import com.gba.emulator.shell.ApuAudioEngine
import com.gba.emulator.shell.AudioPlaybackMode
import com.gba.emulator.shell.BuildConfig
import com.gba.emulator.shell.EmulationFramePacer
import com.gba.emulator.shell.EmulatorSession
import com.gba.emulator.shell.GbaRuntimeBridge
import com.gba.emulator.shell.GameplayKeypad
import com.gba.emulator.shell.GameplayAudioOutput
import com.gba.emulator.shell.PlaybackSpeedController
import com.gba.emulator.shell.PlaytestDataLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/** Runs on the gameplay dispatcher. The viewport accepts a frame without waiting for Canvas. */
internal class GameplayLoop(
    private val session: EmulatorSession,
    private val viewport: GameViewportSurfaceController,
    private val audio: ApuAudioEngine,
    private val logger: PlaytestDataLogger,
    private val appContext: android.content.Context,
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
        val speedLabel: String,
    )

    suspend fun run(
        generation: Int,
        controls: () -> Controls,
        keypad: GameplayKeypad,
        reportSaveError: (Throwable) -> Unit,
        report: (Metrics) -> Unit,
    ): GbaRuntimeBridge.FrameResult? {
        val pacer = EmulationFramePacer()
        val speed = PlaybackSpeedController()
        val video = ShortArray(GbaRuntimeBridge.FRAMEBUFFER_PIXELS)
        val pcm = ShortArray(GbaRuntimeBridge.AUDIO_BATCH_CAPACITY)
        var lastControls: Controls? = null
        var completed = 0
        var lastSubmission = 0L
        var fresh = 0
        var guestCycles = 0L
        var nextAudit = 60
        val output = GameplayAudioOutput(audio)
        var discardedNanos = 0L
        val started = System.nanoTime()
        var lastFlush = started
        var flushedAtFrame = 0
        val meter = GameplayMeter(started)
        val silence = SilentFrameClock()
        var nextSnapshot = started + 500_000_000L
        fun publish(ended: Boolean) {
            val sound = audio.totals()
            val snapshot = meter.snapshot(
                System.nanoTime(), lastControls?.speed?.label ?: "unavailable",
                lastControls?.audioMode?.name ?: "unavailable", discardedNanos, sound.current,
                sound.underruns, sound.overflows, audio.framesWithoutStream,
            )
            GameplayTelemetry.latest = snapshot
            SoakMonitor.record(snapshot, ended)
        }
        audio.beginMeasurement()
        val hints = GameplayHints.open(appContext)
        try {
            logger.startSession()
            while (currentCoroutineContext().isActive) {
                val now = System.nanoTime()
                val wake = pacer.onWake(now)
                discardedNanos += wake.discardedNs
                val current = controls()
                val maximum = current.speed == PlaybackSpeedController.PlaybackSpeed.Max
                if (wake.slotsDue == 0) {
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
                val wantAudio = !maximum && current.audioMode != AudioPlaybackMode.Mute
                if (!wantAudio) output.update(false, now)

                val count = speed.stepsForWallSlots(wake.slotsDue)
                val honored = if (maximum) 1 else minOf(wake.slotsDue,
                    PlaybackSpeedController.MAX_CATCHUP_SLOTS_PER_ITERATION)
                discardedNanos += (wake.slotsDue - honored) * EmulationFramePacer.GBA_FRAME_NS
                for (index in 0 until count) {
                    if (index != 0 && current != controls()) break
                    if (!currentCoroutineContext().isActive) return null
                    val stepStarted = System.nanoTime()
                    val result = session.stepGameplayFrame(keypad, video, pcm) ?: return null
                    val frame = result.frame
                    val stepped = System.nanoTime()
                    val stepMillis = (stepped - stepStarted) / 1_000_000.0
                    guestCycles += frame.schedulerCyclesDelta
                    if (!frame.frameComplete) return frame
                    // The native step is synchronous. Pause may have cancelled us
                    // while it ran. Don't start a new stream or post that picture.
                    if (!currentCoroutineContext().isActive) return null
                    completed++
                    meter.complete(stepped, stepped - stepStarted)
                    hints?.report(current.speed.multiplier, stepped - stepStarted)
                    val silentFrames = silence.advance(frame.schedulerCyclesDelta)
                    if (wantAudio) {
                        // A cold first step can outlast the pre-roll. Open only once
                        // the first batch is ready, including when unmuting a stream.
                        if (index == 0 && !output.update(true, stepped)) {
                            Log.w(LOG_TAG, "audio stream unavailable; retrying in gameplay")
                        }
                        if (result.audioBatchSize > 0) audio.enqueueBatch(pcm, result.audioBatchSize)
                        else if (frame.audioUnderruns == 0) {
                            // Master-off and forced blank are legitimate silence. Keep device time moving.
                            audio.enqueueBatch(silence.zeros, silentFrames * ApuAudioEngine.CHANNEL_COUNT)
                        }
                    }
                    if (frame.hasFreshVideo) {
                        // Fast batches can skip intermediate pictures. A slow 4-frame
                        // batch must still give the display a chance each refresh.
                        val edge = keypad.sampledTransitionNanos
                        if (shouldPresentFrame(index, count, edge,
                                viewport.lastPresentedGeneration.value == generation, stepped - lastSubmission)) {
                            lastSubmission = stepped
                            viewport.submit(generation, video, meter.presentation, edge)
                        } else {
                            meter.presentation.skip()
                        }
                        fresh++
                    }

                    if (stepped >= nextSnapshot) {
                        publish(ended = false)
                        nextSnapshot = stepped + 500_000_000L
                    }
                    val updateDue = BuildConfig.DEBUG && (completed == 1 || completed % 30 == 0)
                    val underruns = if (updateDue || logger.enabled) audio.playbackUnderruns else 0
                    if (logger.enabled) logger.logFrame(
                        PlaytestDataLogger.FrameMetrics(
                            completed, stepMillis, frame.schedulerCyclesDelta, frame.executedSteps,
                            frame.renderedScanlines, frame.audioSamples, underruns, frame.audioUnderruns,
                        ),
                    )
                    if (updateDue) {
                        report(Metrics(frame, completed, stepMillis, result.audioBatchSize / 2, underruns,
                            wake.behindSchedule, current.speed.label))
                    }
                    if (completed == nextAudit) {
                        val present = meter.presentation.snapshot(System.nanoTime())
                        val sound = audio.metrics
                        val timing = GameplayTelemetry.latest?.takeIf { it.sessionId == started }
                        Log.i(LOG_TAG, "gameplay completed=$completed fresh=$fresh posted=${present.posted} " +
                            "reused=${present.reused} skipped=${present.skipped} " +
                            "lockP95us=${present.lock.p95} drawAndPostP95us=${present.draw.p95} " +
                            "unavailable=${present.unavailable} canvasFailed=${present.failed} " +
                            "stepP99us=${timing?.stepP99Micros ?: -1} gapP99us=${timing?.intervalP99Micros ?: -1} " +
                            "hintActive=${if (hints?.active == true) 1 else 0} " +
                            "speedFactor=" + (if (maximum) 0 else current.speed.multiplier) +
                            " playbackMode=" + when (current.audioMode) {
                                AudioPlaybackMode.Sync -> 1
                                AudioPlaybackMode.SteadyMusic -> 2
                                AudioPlaybackMode.Mute -> 3
                            } + " guestCycles=$guestCycles wallNanos=${System.nanoTime() - started} " +
                            "discardedWallNanos=$discardedNanos audio=$sound unavailableAudioFrames=${audio.framesWithoutStream}")
                        nextAudit = if (nextAudit == 60) 300 else nextAudit + 300
                    }
                    if (completed - flushedAtFrame >= 300 || stepped - lastFlush >= 5_000_000_000L) {
                        withContext(Dispatchers.IO) { session.flushCartridgeSave() }.onFailure(reportSaveError)
                        flushedAtFrame = completed
                        lastFlush = stepped
                    }
                }
            }
        } finally {
            try {
                try {
                    hints?.close()
                    session.releaseGameplayKeypad(keypad)
                    publish(ended = true)
                } finally {
                    audio.stop()
                }
            } finally {
                try {
                    logger.close()
                } finally {
                    withContext(NonCancellable + Dispatchers.IO) { session.notifyEmulationPaused() }
                        .onFailure(reportSaveError)
                }
            }
        }
        return null
    }

    private companion object {
        const val LOG_TAG = "FlowframeEmu"
    }
}

internal fun shouldPresentFrame(
    index: Int, count: Int, input: Long?, hasPicture: Boolean, sinceSubmissionNs: Long = 0L,
): Boolean = index == count - 1 || input != null || !hasPicture ||
    sinceSubmissionNs >= EmulationFramePacer.GBA_FRAME_NS * 9 / 10

/** Convert nominal guest cycles into silent stereo frames without rounding up every video frame. */
internal class SilentFrameClock {
    val zeros = ShortArray(GbaRuntimeBridge.AUDIO_BATCH_CAPACITY)
    private var remainder = 0L
    fun advance(cycles: Long): Int {
        val total = remainder + cycles
        remainder = total % CYCLES_PER_SAMPLE
        return (total / CYCLES_PER_SAMPLE).coerceIn(0, zeros.size.toLong() / ApuAudioEngine.CHANNEL_COUNT).toInt()
    }

    private companion object {
        const val CYCLES_PER_SAMPLE = 16_777_216L / ApuAudioEngine.SAMPLE_RATE_HZ
    }
}
