package com.gba.emulator.shell

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RomValidatorTest {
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
