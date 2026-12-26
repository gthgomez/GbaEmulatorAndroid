package com.gba.emulator.shell

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files

/** Synthetic game writes active-low KEYINPUT into the first byte of SRAM. */
private fun testGame(): ByteArray = SyntheticRom.buildPersistenceTestRom().apply {
    ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN).apply {
        putInt(0xE59F000Cu.toInt()) // LDR r0, [pc, #12]
        putInt(0xE59F100Cu.toInt()) // LDR r1, [pc, #12]
        putInt(0xE1D020B0u.toInt()) // LDRH r2, [r0]
        putInt(0xE5C12000u.toInt()) // STRB r2, [r1]
        putInt(0xEAFFFFFCu.toInt()) // B to LDRH
        putInt(0x04000130)
        putInt(0x0E000000)
    }
}

private fun cart(bytes: ByteArray) = RomLoader.LoadedRom(
    bytes, "rewind", "PERSISTTEST", bytes.size, RomValidator.validate(bytes).getOrThrow(),
)

fun main(args: Array<String>) {
    require(args.isEmpty() || args.contentEquals(arrayOf("--live")))
    val live = args.isNotEmpty()
    println(if (live) "Live capture budget" else "Functional replay with simulated 1 ms captures")
    var simulated = 0L
    var started: Long? = null
    val clock = {
        val now = System.nanoTime()
        val previous = started
        if (previous == null) {
            started = now
        } else {
            println("Host capture elapsed ns: ${now - previous}")
            started = null
        }
        if (live) now else simulated.also { simulated += 1_000_000L }
    }
    val directory = Files.createTempDirectory("rewind").toFile()
    val store = CartridgeSaveStore(directory)
    val session = EmulatorSession(store, clock)
    val game = cart(testGame())
    val sha = game.sha256
    val id = CartridgeSaveIdentity(sha, CartridgeMetadata.SaveType.Sram32k)
    val pixels = ShortArray(GbaRuntimeBridge.FRAMEBUFFER_PIXELS)
    val audio = ShortArray(GbaRuntimeBridge.AUDIO_BATCH_CAPACITY)
    fun progress() = CartridgeSaveFile.decode(id, checkNotNull(session.exportCartridgeSaveFile()).bytes)
    fun state() = checkNotNull(session.encodeSaveState()).bytes
    fun play(mask: Int, frames: Int = 120) {
        check(session.setButtonMask(mask) == GbaRuntimeBridge.RuntimeStatus.Ok)
        repeat(frames) { check(checkNotNull(session.stepGameplayFrame(pixels, audio)).frame.frameComplete) }
        check((progress()[0].toInt() and 255) == (255 xor mask))
    }
    fun points(expected: Int) {
        val timeline = session.timeline(sha)
        check(timeline.count == expected && timeline.enabled) {
            timeline.warning ?: "Expected $expected points, got ${timeline.count}"
        }
    }
    fun load(rom: RomLoader.LoadedRom) {
        check(session.loadRom(rom) == GbaRuntimeBridge.RuntimeStatus.Ok)
    }
    try {
        println(GbaRuntimeBridge.nativeEngineIdentity())
        if (GbaRuntimeBridge.nativeSupportsSharedRewind()) {
            for (mib in listOf(16, 32)) {
                val large = cart(SyntheticRom.buildPersistenceTestRom().copyOf(mib * 1024 * 1024).apply {
                    "FLASH1M_V".toByteArray().copyInto(this, 0xC0)
                    this[lastIndex] = 0x55
                })
                load(large)
                check(session.getCartridgeMetadata()?.saveType == CartridgeMetadata.SaveType.Flash128k)
                val key = large.sha256
                check(session.timeline(key).canRewind)
                session.configureRewind(key, true)
                repeat(120) { check(checkNotNull(session.stepGameplayFrame(pixels, audio)).frame.frameComplete) }
                check(session.timeline(key).count == 1) { session.timeline(key).warning ?: "Missing point" }
                val captured = state()
                check(session.setButtonMask(1) == GbaRuntimeBridge.RuntimeStatus.Ok)
                check(checkNotNull(session.stepGameplayFrame(pixels, audio)).frame.frameComplete)
                session.rewindFrames(key, 1)
                check(session.timeline(key).count == 0 && state().contentEquals(captured))
                check(session.setButtonMask(2) == GbaRuntimeBridge.RuntimeStatus.Ok)
                check(checkNotNull(session.stepGameplayFrame(pixels, audio)).frame.frameComplete)
                println("Verified $mib MiB Flash rewind and resumed play")
            }
        } else {
            val large = cart(game.bytes.copyOf(2 * 1024 * 1024 + 4))
            load(large)
            check(!session.timeline(large.sha256).canRewind)
            check(runCatching { session.configureRewind(large.sha256, true) }
                .exceptionOrNull() is IllegalArgumentException)
        }
        load(game)
        state()
        session.configureRewind(sha, true)
        play(1, 119)
        points(0)
        play(1, 1)
        points(1)
        val first = state()
        play(2)
        points(2)
        val second = state()
        play(4)
        points(3)
        val future = progress()
        check(store.read(id) == null && SaveRecoveryCatalog(directory).list(sha).isEmpty())
        session.rewindFrames(sha, 2)
        check(second.contentEquals(state()))
        points(1)
        check(future.contentEquals(store.read(id)))
        play(8)
        points(2)
        val branch = state()
        play(16, 1)
        session.rewindFrames(sha, 1)
        check(branch.contentEquals(state()))
        session.rewindFrames(sha, 1)
        check(first.contentEquals(state()))
        points(0)
        session.notifyEmulationPaused().getOrThrow()
        check(progress().contentEquals(store.read(id)))
        val backup = CartridgeSaveFile.encode(id, future)
        check(SaveRecoveryCatalog(directory).list(sha).any {
            it.cartridge && Files.readAllBytes(it.path).contentEquals(backup)
        })
        println("Verified branching, saved progress and pre-rewind recovery")
        play(32)
        points(1)
        // A competing writer wins between capture and restore. Rejection
        // must preserve both the live machine and its point for a retry.
        val before = state()
        val disk = checkNotNull(store.read(id))
        val competing = disk.copyOf().also { it[0] = 0x55 }
        val writer = CartridgeSaveStore(directory)
        writer.write(id, competing, disk)
        check(runCatching { session.rewindFrames(sha, 1) }.exceptionOrNull() is IOException)
        check(competing.contentEquals(store.read(id)))
        check(before.contentEquals(state()))
        points(1)
        writer.write(id, disk, competing)

        // The clean-save fast path after pausing must not skip the guard.
        session.flushCartridgeSave().getOrThrow()
        val clean = checkNotNull(store.read(id))
        writer.write(id, competing, clean)
        check(runCatching { session.rewindFrames(sha, 1) }.exceptionOrNull() is IOException)
        check(competing.contentEquals(store.read(id)))
        check(before.contentEquals(state()))
        points(1)
        writer.write(id, clean, competing)
        println("Verified dirty and clean rewind conflicts preserve the session and history")

        val other = cart(game.bytes.copyOf(game.bytes.size + 4))
        load(other)
        val switched = session.timeline(other.sha256)
        check(!switched.enabled && switched.count == 0)
        check(runCatching { session.rewindFrames(sha, 1) }.exceptionOrNull() is IOException)
        check(store.read(CartridgeSaveIdentity(other.sha256, id.type)) == null)
    } finally {
        try {
            session.destroy().getOrThrow()
        } finally {
            directory.deleteRecursively()
        }
    }
    println("PASS · rewind capture cadence, branching, save and game isolation")
}
