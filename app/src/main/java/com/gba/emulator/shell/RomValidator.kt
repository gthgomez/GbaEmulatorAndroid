package com.gba.emulator.shell

/**
 * GBA cartridge header validation for user-supplied ROM bytes (Kotlin-side, pre-native load).
 */
object RomValidator {
    const val MIN_HEADER_BYTES = 0xBE
    const val FIXED_VALUE_OFFSET = 0xB2
    const val EXPECTED_FIXED_VALUE: Int = 0x96

    sealed class ValidationError(val message: String) {
        data object Empty : ValidationError("ROM file is empty")
        data object TooSmall : ValidationError("ROM is too small for a GBA cartridge header")
        data class TooLarge(val limitMiB: Int) :
            ValidationError("ROM exceeds ${limitMiB} MiB limit")

        data object OddSize : ValidationError("ROM size must be a multiple of 2 bytes. Select the extracted .gba file.")
        data object Archive : ValidationError("Compressed archives are unsupported. Extract the .gba file and open it directly.")
        data object InvalidHeader : ValidationError("Invalid GBA cartridge header (expected 0x96 at 0xB2)")
        data object BadComplement : ValidationError("GBA header complement check failed")
    }

    data class ValidationResult(
        val complementValid: Boolean,
        val fixedValueValid: Boolean,
        val saveTypeHint: SaveTypeHint,
    )

    enum class SaveTypeHint {
        None,
        Sram,
        Flash64,
        Flash128,
        Eeprom,
        Ambiguous,
    }

    fun validate(bytes: ByteArray, maxBytes: Int = RomLoader.MAX_ROM_BYTES): Result<ValidationResult> {
        if (bytes.isEmpty()) {
            return Result.failure(IllegalArgumentException(ValidationError.Empty.message))
        }
        if (bytes.size > maxBytes) {
            return Result.failure(
                IllegalArgumentException(ValidationError.TooLarge(maxBytes / (1024 * 1024)).message),
            )
        }
        // Identify common wrappers by their binary signatures. A stored ZIP
        // member can otherwise place plausible header bytes at GBA offsets.
        if (bytes.matchesAt(0, "PK\u0003\u0004") || bytes.matchesAt(0, "PK\u0005\u0006") ||
            bytes.matchesAt(0, "7z\u00bc\u00af\u0027\u001c") ||
            bytes.matchesAt(0, "Rar!\u001a\u0007") || bytes.matchesAt(0, "\u001f\u008b\u0008")) {
            return Result.failure(IllegalArgumentException(ValidationError.Archive.message))
        }
        if ((bytes.size and 0x1) != 0) {
            return Result.failure(IllegalArgumentException(ValidationError.OddSize.message))
        }
        if (bytes.size < MIN_HEADER_BYTES) {
            return Result.failure(IllegalArgumentException(ValidationError.TooSmall.message))
        }
        val fixedValueValid = (bytes[FIXED_VALUE_OFFSET].toInt() and 0xFF) == EXPECTED_FIXED_VALUE
        if (!fixedValueValid) {
            return Result.failure(IllegalArgumentException(ValidationError.InvalidHeader.message))
        }
        val complementValid = complementValid(bytes)
        if (!complementValid) {
            return Result.failure(IllegalArgumentException(ValidationError.BadComplement.message))
        }
        return Result.success(
            ValidationResult(
                complementValid = true,
                fixedValueValid = true,
                saveTypeHint = detectSaveTypeHint(bytes),
            ),
        )
    }

    fun complementValid(rom: ByteArray): Boolean {
        if (rom.size < MIN_HEADER_BYTES) {
            return false
        }
        var sum = 0x19
        for (offset in 0xA0..0xBD) {
            sum = (sum + (rom[offset].toInt() and 0xFF)) and 0xFF
        }
        return sum == 0
    }

    // Scan once, including unaligned tags and those beyond embedded NULs.
    // Multiple library versions of the same protocol are a single hint.
    fun detectSaveTypeHint(rom: ByteArray): SaveTypeHint {
        var found = SaveTypeHint.None
        for (i in rom.indices) {
            val next = when (rom[i].toInt()) {
                'S'.code -> if (rom.matchesAt(i, "SRAM_V") || rom.matchesAt(i, "SRAM_F_V"))
                    SaveTypeHint.Sram else continue
                'F'.code -> when {
                    rom.matchesAt(i, "FLASH1M_V") -> SaveTypeHint.Flash128
                    rom.matchesAt(i, "FLASH512_V") || rom.matchesAt(i, "FLASH_V") -> SaveTypeHint.Flash64
                    else -> continue
                }
                'E'.code -> if (rom.matchesAt(i, "EEPROM_V")) SaveTypeHint.Eeprom else continue
                else -> continue
            }
            if (found != SaveTypeHint.None && found != next) return SaveTypeHint.Ambiguous
            found = next
        }
        return found
    }

    private fun ByteArray.matchesAt(offset: Int, marker: String): Boolean {
        if (size - offset < marker.length) return false
        for (i in marker.indices) {
            if ((this[offset + i].toInt() and 0xff) != marker[i].code) return false
        }
        return true
    }
}
