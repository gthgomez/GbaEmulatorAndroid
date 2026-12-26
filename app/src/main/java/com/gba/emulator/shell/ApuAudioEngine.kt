package com.gba.emulator.shell

import java.util.concurrent.atomic.AtomicLong

/**
 * Oboe-backed playback for stereo PCM16 batches at [SAMPLE_RATE_HZ] (GBA APU contract).
 * Emulation pushes PCM into a native ring buffer; Oboe pulls it via a data callback.
 *
 * The gameplay worker owns stream start, enqueue and stop. The native singleton also
 * serializes lifecycle and producer calls across wrappers.
 */
class ApuAudioEngine internal constructor(
    private val driver: Driver?,
) {
    constructor() : this(null)

    /** Seam over the native audio entry points so the serialization contract is unit-testable. */
    internal interface Driver {
        fun startStream(steadyMusic: Boolean, rate: Float): Boolean
        fun streamFailed(): Boolean = false
        fun stopStream()
        fun enqueue(samples: ShortArray, size: Int): Boolean
        fun availableFrames(): Int
        fun playbackUnderruns(): Int
        fun metrics(): Metrics? = null
        fun setSteadyMusicEnabled(enabled: Boolean)
        fun setPlaybackRateMultiplier(multiplier: Float)
    }

    data class Metrics(
        val stream: Long,
        val queuedFrames: Long,
        val underrunCallbacks: Long,
        val underrunFrames: Long,
        val overflowEvents: Long,
        val droppedFrames: Long,
        val trimEvents: Long,
        val trimmedFrames: Long,
        val callbackCount: Long = 0,
        val maxCallbackNanos: Long = 0,
        val bufferFrames: Long = 0,
        val stretchFrames: Long = 0,
    )

    private val lock = Any()
    private val owner = nextOwner.incrementAndGet()
    private var running = false
    private var unavailableFrames = 0L
    private var retiredUnderruns = 0L
    private var retiredOverflows = 0L

    internal fun beginMeasurement() = synchronized(lock) {
        retiredUnderruns = 0L
        retiredOverflows = 0L
        unavailableFrames = 0L
    }

    internal data class Totals(val current: Metrics?, val underruns: Long, val overflows: Long)

    internal fun totals(): Totals = synchronized(lock) {
        val live = if (running) activeDriver().metrics() else null
        Totals(live, retiredUnderruns + (live?.underrunCallbacks ?: 0L),
            retiredOverflows + (live?.overflowEvents ?: 0L))
    }

    private fun retireStream() {
        activeDriver().metrics()?.let {
            retiredUnderruns += it.underrunCallbacks
            retiredOverflows += it.overflowEvents
        }
        activeDriver().stopStream()
        running = false
    }

    // Pass settings to native before start so the first callback uses them.
    private var steadyMusicEnabled = false
    private var rateMultiplier = 1f

    private val nativeDriver: Driver = object : Driver {
        override fun startStream(steadyMusic: Boolean, rate: Float) =
            nativeStart(owner, steadyMusic, rate)
        override fun streamFailed(): Boolean = nativeStreamFailed(owner)
        override fun stopStream() = nativeStop(owner)
        override fun enqueue(samples: ShortArray, size: Int) = nativeEnqueueBatch(owner, samples, size)
        override fun availableFrames(): Int = nativeAvailableFrames(owner)
        override fun playbackUnderruns(): Int = nativePlaybackUnderruns(owner)
        override fun metrics(): Metrics {
            val v = nativeMetrics(owner)
            return Metrics(v[0], v[1], v[2], v[3], v[4], v[5], v[6], v[7], v[8], v[9], v[10], v[11])
        }
        override fun setSteadyMusicEnabled(enabled: Boolean) = nativeSetSteadyMusicEnabled(owner, enabled)
        override fun setPlaybackRateMultiplier(multiplier: Float) =
            nativeSetPlaybackRateMultiplier(owner, multiplier)
    }

    private fun activeDriver(): Driver = driver ?: nativeDriver

    fun start(): Boolean = synchronized(lock) {
        if (running && !activeDriver().streamFailed()) {
            true
        } else {
            if (running) retireStream()
            running = activeDriver().startStream(steadyMusicEnabled, rateMultiplier)
            running
        }
    }

    fun stop() {
        synchronized(lock) {
            if (!running) {
                return@synchronized
            }
            retireStream()
        }
    }

    fun enqueueBatch(stereoPcm16Interleaved: ShortArray, size: Int = stereoPcm16Interleaved.size) {
        synchronized(lock) {
            if (stereoPcm16Interleaved.isEmpty() || size <= 0) {
                return@synchronized
            }
            val expectedSize = if (size < stereoPcm16Interleaved.size) size else stereoPcm16Interleaved.size
            require(expectedSize % 2 == 0) {
                "stereo PCM16 batch must have an even number of shorts"
            }
            if (!running || !activeDriver().enqueue(stereoPcm16Interleaved, expectedSize)) {
                unavailableFrames += expectedSize / CHANNEL_COUNT
            }
        }
    }

    /** @deprecated Use [enqueueBatch]. */
    fun queueBatch(stereoPcm16Interleaved: ShortArray) = enqueueBatch(stereoPcm16Interleaved)

    val availableFrames: Int
        get() = synchronized(lock) { if (running) activeDriver().availableFrames() else 0 }

    val playbackUnderruns: Int
        get() = synchronized(lock) { if (running) activeDriver().playbackUnderruns() else 0 }

    val framesWithoutStream: Long
        get() = synchronized(lock) { unavailableFrames }

    val metrics: Metrics?
        get() = synchronized(lock) { if (running) activeDriver().metrics() else null }

    fun setSteadyMusicEnabled(enabled: Boolean) {
        synchronized(lock) {
            steadyMusicEnabled = enabled
            if (running) {
                activeDriver().setSteadyMusicEnabled(enabled)
            }
        }
    }

    fun setPlaybackRateMultiplier(multiplier: Float) {
        synchronized(lock) {
            rateMultiplier = multiplier
            if (running) {
                activeDriver().setPlaybackRateMultiplier(multiplier)
            }
        }
    }

    private external fun nativeStart(owner: Long, steadyMusic: Boolean, rate: Float): Boolean
    private external fun nativeStreamFailed(owner: Long): Boolean
    private external fun nativeStop(owner: Long)
    private external fun nativeEnqueueBatch(owner: Long, stereoPcm16Interleaved: ShortArray, size: Int): Boolean
    private external fun nativeAvailableFrames(owner: Long): Int
    private external fun nativeSetSteadyMusicEnabled(owner: Long, enabled: Boolean)
    private external fun nativeSetPlaybackRateMultiplier(owner: Long, multiplier: Float)
    private external fun nativePlaybackUnderruns(owner: Long): Int
    private external fun nativeMetrics(owner: Long): LongArray

    companion object {
        const val SAMPLE_RATE_HZ = 32_768
        const val CHANNEL_COUNT = 2
        const val SAMPLES_PER_GBA_FRAME = 549
        private val nextOwner = AtomicLong()
    }
}
