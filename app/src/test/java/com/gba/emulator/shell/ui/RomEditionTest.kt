package com.gba.emulator.shell.ui

import com.gba.emulator.shell.CartridgeMetadata.SaveType
import com.gba.emulator.shell.CartridgeSaveFile
import com.gba.emulator.shell.CartridgeSaveIdentity
import com.gba.emulator.shell.RomLoader
import com.gba.emulator.shell.RomValidator
import com.gba.emulator.shell.RomValidator.SaveTypeHint
import com.gba.emulator.shell.StateArchive
import com.gba.emulator.shell.StateSlot
import com.gba.emulator.shell.SyntheticRom
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

class RomEditionTest {
    private fun game(version: Int): RomLoader.LoadedRom {
        val data = SyntheticRom.buildPersistenceTestRomWithValidHeader()
        "FLASH1M_V103 SIIRTC_V001".encodeToByteArray().copyInto(data, 0xC0)
        data[data.lastIndex] = version.toByte()
        return RomLoader.LoadedRom(data, "Game.gba", "PERSISTTEST", data.size,
            RomValidator.validate(data).getOrThrow())
    }

    @Test fun sameFilenameAndHeaderDifferentBytesProduceSeparateChoices() {
        val first = game(1)
        val other = game(2)
        assertEquals(SaveTypeHint.Flash128, first.validation.saveTypeHint)
        assertNotEquals(first.backupStem, other.backupStem)
        assertNotEquals(first.edition, other.edition)
        assertEquals("Game-${first.sha256.take(8)}", first.backupStem)
        assertFalse(first.copy(displayName = "../Game.gba").backupStem.contains('/'))
        fun entry(rom: RomLoader.LoadedRom) = LibraryGame(rom.sha256, "Game", rom.title, "doc")
        val games = listOf(entry(first), entry(other))
        assertEquals(listOf(entry(first)), games.matching(first.sha256.take(8).uppercase(), LibraryFilter.All))
        assertEquals(games.matching("", LibraryFilter.All), games.reversed().matching("", LibraryFilter.All))
        assertTrue(games.matching(other.sha256.take(8), LibraryFilter.Favorites).isEmpty())
    }

    @Test fun structuredBackupAndResumeCheckTheFullCartridgeIdentity() {
        val first = game(1)
        val other = game(2)
        val id = CartridgeSaveIdentity(first.sha256, SaveType.Flash128k)
        val save = ByteArray(id.sizeBytes) { it.toByte() }
        val backup = CartridgeSaveFile.encode(id, save)
        assertArrayEquals(save, CartridgeSaveFile.decode(id, backup))
        assertThrows(IOException::class.java) {
            CartridgeSaveFile.decode(id.copy(romSha256 = other.sha256), backup)
        }
        val engine = "1".repeat(40)
        val raw = ByteArray(StateArchive.ROM_OFFSET + first.sizeBytes + 16)
        ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(0x53534247).putInt(13).putInt(StateArchive.ROM_OFFSET - 4, first.sizeBytes)
        first.bytes.copyInto(raw, StateArchive.ROM_OFFSET)
        val slot = StateSlot.Resume
        val archive = StateArchive.encode(slot, first.sha256, first.bytes, engine, raw, save)
        assertArrayEquals(raw, StateArchive.decode(archive, slot, first.sha256, engine, first.bytes, save))
        assertThrows(IOException::class.java) {
            StateArchive.decode(archive, slot, other.sha256, engine, other.bytes, save)
        }
    }

    @Test fun absentConflictingAndSupportedHardwareHaveDifferentMessages() {
        assertNull(saveNotice(SaveTypeHint.Flash128, SaveType.Flash128k))
        assertNotNull(saveNotice(SaveTypeHint.Sram, SaveType.Ambiguous))
        assertNotEquals(saveNotice(SaveTypeHint.None, SaveType.Ambiguous),
            saveNotice(SaveTypeHint.Ambiguous, SaveType.Ambiguous))
        assertFalse(SaveType.None.hasStorage())
        assertFalse(SaveType.Ambiguous.hasStorage())
        assertTrue(SaveType.Flash128k.hasStorage())
    }

    @Test fun narrowEepromRequiresCompatibleHardwareAndAnErasedTail() {
        val id = CartridgeSaveIdentity(game(1).sha256, SaveType.Eeprom8k)
        val raw = ByteArray(512) { it.toByte() }
        val old = ByteArray(id.sizeBytes) { -1 }
        val expanded = id.expandSmallEeprom(raw, old, true)
        assertArrayEquals(raw, expanded.copyOf(512))
        assertTrue(old.all { it == (-1).toByte() })
        assertArrayEquals(old.copyOfRange(512, old.size), expanded.copyOfRange(512, expanded.size))
        assertThrows(IOException::class.java) { CartridgeSaveFile.encode(id, raw) }
        assertThrows(IOException::class.java) { id.expandSmallEeprom(raw, old, false) }
        assertThrows(IOException::class.java) { id.expandSmallEeprom(raw.copyOf(511), old, true) }
        assertThrows(IOException::class.java) { id.expandSmallEeprom(raw, old.copyOf(512), true) }
        assertThrows(IOException::class.java) { id.copy(type = SaveType.Sram32k).expandSmallEeprom(raw, old, true) }
        old[512] = 0
        assertThrows(IOException::class.java) { id.expandSmallEeprom(raw, old, true) }
    }

    @Test fun maximumCartridgeRecognizesATrailingTagAndRejectsOverflow() {
        val data = game(0).bytes.copyOf(RomLoader.MAX_ROM_BYTES)
        data.fill(0, 0xC0)
        val tag = "FLASH1M_V".encodeToByteArray()
        tag.copyInto(data, data.size - tag.size)
        assertEquals(SaveTypeHint.Flash128, RomValidator.validate(data).getOrThrow().saveTypeHint)
        assertTrue(RomValidator.validate(data, maxBytes = data.size - 1).isFailure)
    }
}
