package com.gba.emulator.shell.ui

import com.gba.emulator.shell.CartridgeMetadata.SaveType
import com.gba.emulator.shell.RomLoader
import com.gba.emulator.shell.RomValidator.SaveTypeHint

// Short IDs only identify choices on screen. Storage always uses the full ROM digest.
internal val RomLoader.LoadedRom.edition: String
    get() = "${title.take(12)} · ${sha256.take(8)}"

internal val RomLoader.LoadedRom.backupStem: String
    get() {
        val base = displayName.substringBeforeLast('.')
            .replace(Regex("""[\p{Cc}\\/:*?"<>|]"""), "_")
            .take(64).trim(' ', '.').ifEmpty { "game" }
        return "$base-${sha256.take(8)}"
    }

internal fun SaveType?.hasStorage() = this != null && this != SaveType.Ambiguous && this != SaveType.None

// Older bridges use Ambiguous for both missing and conflicting tags.
internal fun saveNotice(hint: SaveTypeHint, actual: SaveType?): String? = when {
    hint == SaveTypeHint.Ambiguous ->
        "Conflicting save types detected. In-game saving may fail. Keep your original backup."
    actual.hasStorage() -> null
    hint == SaveTypeHint.None ->
        "No cartridge save type detected. In-game progress may be unavailable after restart."
    else -> "This engine could not enable the game's save hardware. Keep your original backup."
}
