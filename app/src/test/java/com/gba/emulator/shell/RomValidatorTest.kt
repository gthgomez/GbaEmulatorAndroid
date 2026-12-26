package com.gba.emulator.shell

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RomValidatorTest {
    @Test fun compressedWrappersAreRejectedEvenWithPlausibleHeaderBytes() {
        for (marker in listOf("PK\u0003\u0004", "PK\u0005\u0006", "Rar!\u001a\u0007",
            "7z\u00bc\u00af\u0027\u001c", "\u001f\u008b\u0008")) {
            val image = SyntheticRom.buildPersistenceTestRom()
            marker.toByteArray(Charsets.ISO_8859_1).copyInto(image)
            assertTrue(RomValidator.complementValid(image))
            assertEquals(RomValidator.ValidationError.Archive.message,
                RomValidator.validate(image).exceptionOrNull()?.message)
        }
    }

    @Test
    fun complementValid_acceptsSyntheticPersistenceHeader() {
        val rom = SyntheticRom.buildPersistenceTestRomWithValidHeader()
        assertTrue(RomValidator.complementValid(rom))
        assertTrue(RomValidator.validate(rom).isSuccess)
    }

    @Test
    fun complementValid_rejectsFlippedComplement() {
        val rom = SyntheticRom.buildPersistenceTestRomWithValidHeader()
        rom[0xBD] = (rom[0xBD].toInt() xor 0xFF).toByte()
        assertFalse(RomValidator.complementValid(rom))
        assertTrue(RomValidator.validate(rom).isFailure)
    }

    @Test
    fun validate_rejectsInvalidFixedValue() {
        val rom = SyntheticRom.buildPersistenceTestRomWithValidHeader()
        rom[0xB2] = 0x00
        assertTrue(RomValidator.validate(rom).isFailure)
    }

    @Test
    fun aliasesRespectProtocolBoundariesAndEndOfFile() {
        fun hint(text: String) = RomValidator.detectSaveTypeHint(text.encodeToByteArray())
        assertEquals(RomValidator.SaveTypeHint.None, hint("SRAM_F_"))
        assertEquals(RomValidator.SaveTypeHint.Sram, hint("x\u0000xSRAM_F_V"))
        assertEquals(RomValidator.SaveTypeHint.Sram, hint("SRAM_V113 SRAM_F_V103"))
        assertEquals(RomValidator.SaveTypeHint.Ambiguous, hint("SRAM_F_V103 FLASH1M_V103"))
        assertEquals(RomValidator.SaveTypeHint.Flash64, hint("FLASH_V FLASH512_V"))
        assertEquals(RomValidator.SaveTypeHint.Ambiguous, hint("FLASH1M_V FLASH512_V"))
        assertEquals(RomValidator.SaveTypeHint.Eeprom, hint("EEPROM_V"))
        assertEquals(RomValidator.SaveTypeHint.Flash128, hint("FLASH1M_V103 SIIRTC_V001"))
    }
}
