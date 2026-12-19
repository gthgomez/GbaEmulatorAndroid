package com.gba.emulator.shell

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Locale

/** No user-selected path or game is accepted. Even the deliberate corruption is on a scratch copy. */
internal fun exerciseCartridgeStore(cache: File) {
    val root = Files.createTempDirectory(cache.toPath(), "integrity-").toFile()
    try {
        val identity = CartridgeSaveIdentity("1".repeat(64), CartridgeMetadata.SaveType.Sram32k)
        val payload = ByteArray(identity.sizeBytes) { it.toByte() }
        CartridgeSaveStore(root).write(identity, payload, null)
        val fresh = CartridgeSaveStore(root)
        check(payload.contentEquals(fresh.read(identity)))
        val good = CartridgeSaveFile.encode(identity, payload)
        val copy = File(root, "scratch.gbsv")
        copy.writeBytes(good.copyOf().also { it[it.lastIndex] = 0 })
        val damaged = copy.readBytes()
        check(damaged.size == good.size && damaged.last() != good.last())
        try {
            CartridgeSaveFile.decode(identity, damaged)
            error("Damaged copy was accepted")
        } catch (_: IOException) {
            // Only the payload differs, so rejection exercises the integrity check.
        }
        check(payload.contentEquals(fresh.read(identity)))
    } finally {
        root.deleteRecursively()
    }
}

internal fun ByteArray.digestHex(): String =
    MessageDigest.getInstance("SHA-256").digest(this).joinToString("") { "%02x".format(Locale.ROOT, it) }

internal data class ProbeResult(
    val workload: String,
    val timedNs: Long,
    val p95Us: Long,
    val p99Us: Long,
    val output: Long,
    val savesOk: Boolean,
    val machine: Long = 0,
) {
    val fps get() = DiagnosticProbe.SAMPLES * 1e9 / timedNs
    val workloadDigest = workload.toByteArray().digestHex()

    fun compareToBaseline(previous: ProbeResult?): String {
        if (previous == null) return "No baseline selected"
        if (workload != previous.workload) return "Workload changed • comparison skipped"
        val flags = buildList {
            if (fps < previous.fps * 0.9) add("throughput down >10%")
            if (p95Us > previous.p95Us * 1.25) add("p95 up >25%")
            if (output != previous.output) add("video or audio output changed")
            if (machine != previous.machine) add("machine hash changed")
            if (!savesOk) add("save probe failed")
        }
        return if (flags.isEmpty()) "No regression detected in probe" else "Investigate " + flags.joinToString()
    }

    fun measurements() = "Synthetic JNI • %.2f fps • p95/p99 %d/%d µs".format(Locale.ROOT, fps, p95Us, p99Us) +
        "\nTimed work $timedNs ns • Video/PCM ${output.toULong().toString(16)} • machine ${machine.toULong().toString(16)}"

    fun summary() = measurements() + "\nSave check ${if (savesOk) "passed" else "failed"}\n$workload\nWorkload SHA-256 $workloadDigest"
}

/** A private native handle serialized across benchmark and save probes. Never touches gameplay. */
internal object DiagnosticProbe {
    const val WARMUP = 12
    const val SAMPLES = 120

    private val fixture by lazy { SyntheticRom.build12ByteTestRom() }
    private val demo by lazy {
        "ARM demo v1 • $WARMUP+$SAMPLES • A 4/8 • RGB565 + PCM • " +
            "${EmulatorSession.DEFAULT_MAX_INSTRUCTIONS_PER_FRAME} steps\n${fixture.digestHex()}"
    }

    fun workload(sampleVideo: Boolean) = if (sampleVideo) "$demo + video diagnostics every 30 frames" else demo

    @Synchronized fun engine() = GbaRuntimeBridge.nativeEngineIdentity()

    @Synchronized fun checkSaves(cache: File): Boolean = try {
        exerciseCartridgeStore(cache)
        PersistenceSelfTest.run().passed
    } catch (_: Exception) {
        false
    }

    @Synchronized fun run(cache: File, sampleVideo: Boolean = false, progress: (Int) -> Unit): ProbeResult {
        val pixels = ShortArray(GbaRuntimeBridge.FRAMEBUFFER_PIXELS)
        val audio = ShortArray(GbaRuntimeBridge.AUDIO_BATCH_CAPACITY)
        val budget = EmulatorSession.DEFAULT_MAX_INSTRUCTIONS_PER_FRAME
        val times = LongArray(SAMPLES)
        val result = GbaRuntimeBridge.withHandle { handle ->
            check(GbaRuntimeBridge.loadRom(handle, fixture.copyOf()) == GbaRuntimeBridge.RuntimeStatus.Ok)
            check(GbaRuntimeBridge.seedDemoEnvironment(handle) == GbaRuntimeBridge.RuntimeStatus.Ok)
            var signature = 1L
            var tone = false
            var clocks = 0L
            var stereoFrames = 0L
            repeat(WARMUP + SAMPLES) { index ->
                progress(index)
                val start = System.nanoTime()
                val buttons = if (index % 8 < 4) 1 else 0
                check(GbaRuntimeBridge.setButtonMask(handle, buttons) == GbaRuntimeBridge.RuntimeStatus.Ok)
                val frame = GbaRuntimeBridge.stepFrame(handle, budget)
                check(frame.hasFreshVideo && frame.unsupportedSteps == 0)
                GbaRuntimeBridge.copyFramebuffer(handle, pixels)
                val length = GbaRuntimeBridge.drainAudioBatch(handle, audio)
                // Exercise the debug gameplay readback at its normal cadence in
                // qualification runs. Keep the interactive baseline unchanged.
                if (sampleVideo && (index == 0 || (index + 1) % 30 == 0)) {
                    check(checkNotNull(GbaRuntimeBridge.getVideoDiagnostics(handle)).nonZeroPixelCount > 0)
                }
                if (index >= WARMUP) times[index - WARMUP] = System.nanoTime() - start
                // The seed advances the APU by three samples before the
                // first CPU instruction. All subsequent samples follow the
                // 16,777,216 / 32,768 clock ratio with no per-frame rounding.
                clocks += frame.schedulerCyclesDelta
                stereoFrames += length / 2
                check(stereoFrames == 3L + clocks / 512L)
                if (index == 0) check(GbaRuntimeBridge.pixel(handle, 0, 0) == 0x1234 && length >= 6)
                check(length == frame.audioSamples * 2 && pixels.all { it == 0xa464.toShort() })
                signature = signature * 31 + pixels.contentHashCode()
                signature = signature * 31 + length
                for (i in 0 until length) {
                    if (i % 2 == 0) check(audio[i].toInt() == 0)
                    if (audio[i].toInt() != 0) tone = true
                    signature = signature * 31 + audio[i]
                }
            }
            check(tone)
            signature to GbaRuntimeBridge.sessionStateHash(handle)
        }
        progress(WARMUP + SAMPLES)
        times.sort()
        return ProbeResult(workload(sampleVideo), times.sum(),
            times[(95 * SAMPLES - 1) / 100] / 1000, times[(99 * SAMPLES - 1) / 100] / 1000,
            result.first, checkSaves(cache), result.second)
    }
}
