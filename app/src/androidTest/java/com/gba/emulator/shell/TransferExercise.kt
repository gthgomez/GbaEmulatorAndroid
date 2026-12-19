package com.gba.emulator.shell

import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue

/** Exercise native progress independently of the provider used to move the bytes. */
internal fun exerciseTransfers(
    root: File,
    transfer: (SaveRepository.Kind, String, ByteArray, ByteArray) -> ByteArray,
) {
    // Same SRAM handshake as check-emulator-process-save.py. Only booting
    // with the guest's previous 0x31 marker produces 0x62.
    val rom = SyntheticRom.buildPersistenceTestRom()
    ByteBuffer.wrap(rom).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer().put(intArrayOf(
        0xE3A0040Eu.toInt(), 0xE5D01000u.toInt(), 0xE3510031u.toInt(), 0x03A01062,
        0x13A01031, 0xE5C01000u.toInt(), 0xE1A00000u.toInt(), 0xEAFFFFFDu.toInt(),
    ))
    val game = RomLoader.LoadedRom(rom, "transfer.gba", "PERSISTTEST", rom.size,
        RomValidator.validate(rom).getOrThrow())
    val sha = game.sha256
    val id = CartridgeSaveIdentity(sha, CartridgeMetadata.SaveType.Sram32k)
    fun EmulatorSession.battery() = checkNotNull(exportCartridgeSaveFile(sha)).bytes
    fun EmulatorSession.state() = checkNotNull(encodeSaveState(sha)).bytes
    fun EmulatorSession.advance(marker: Int) {
        assertTrue(checkNotNull(stepFrame()).frameComplete)
        assertEquals(marker, CartridgeSaveFile.decode(id, battery()).first().toInt())
    }

    val source = EmulatorSession(CartridgeSaveStore(root.resolve("source")))
    val cartridge: ByteArray
    val snapshot: ByteArray
    try {
        assertEquals(GbaRuntimeBridge.RuntimeStatus.Ok, source.loadRom(game))
        source.advance(0x31)
        val first = source.battery()
        val state = source.state()
        assertEquals(GbaRuntimeBridge.RuntimeStatus.Ok, source.reloadLastRom())
        source.advance(0x62)
        cartridge = transfer(SaveRepository.Kind.Cartridge, sha, source.battery(), first)
        snapshot = transfer(SaveRepository.Kind.State, sha, source.state(), state)
        assertArrayEquals(first, cartridge)
        assertArrayEquals(state, snapshot)
    } finally {
        source.destroy().getOrThrow()
    }

    // Start with an independent store. Reloading the source's private save
    // would hide a broken document import.
    val target = EmulatorSession(CartridgeSaveStore(root.resolve("target")))
    try {
        assertEquals(GbaRuntimeBridge.RuntimeStatus.Ok, target.loadRom(game))
        assertEquals(GbaRuntimeBridge.PersistenceStatus.Ok, target.importCartridgeSaveFile(cartridge, false, sha))
        assertArrayEquals(cartridge, target.battery())
        target.advance(0x62)
        val advanced = target.state()
        val advancedBattery = target.battery()
        assertThrows(IOException::class.java) {
            target.importCartridgeSaveFile(cartridge.clone().apply { this[lastIndex]++ }, false, sha)
        }
        assertThrows(IOException::class.java) {
            target.loadSaveState(snapshot.clone().apply { this[lastIndex]++ }, sha)
        }
        assertArrayEquals(advanced, target.state())
        assertArrayEquals(advancedBattery, target.battery())
        assertEquals(GbaRuntimeBridge.SaveStateDecodeStatus.Ok, target.loadSaveState(snapshot, sha))
        assertArrayEquals(snapshot, target.state())
        assertArrayEquals(cartridge, target.battery())

        val states = listOf(StateSlot.One, StateSlot.Two, StateSlot.Three).associateWith { slot ->
            target.advance(0x31)
            target.saveSlot(sha, slot, null)
            target.state()
        }
        val previews = target.timeline(sha).previews
        for ((slot, bytes) in states) {
            val preview = checkNotNull(previews.getValue(slot).getOrThrow())
            assertEquals(slot, preview.slot)
            assertTrue(preview.savedAt > 0)
            assertEquals(GbaRuntimeBridge.FRAMEBUFFER_PIXELS, checkNotNull(preview.image).size)
            assertTrue(!target.state().contentEquals(bytes))
            target.loadSlot(sha, slot, preview.generation)
            assertArrayEquals(bytes, target.state())
        }
    } finally {
        target.destroy().getOrThrow()
    }
}
