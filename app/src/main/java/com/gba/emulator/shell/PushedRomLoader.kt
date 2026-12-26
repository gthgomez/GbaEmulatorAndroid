package com.gba.emulator.shell

import android.content.Context
import java.io.File
import java.io.IOException

/**
 * Debug-only ROM ingest from [Context.cacheDir]/rom-smoke.gba after `adb push`.
 */
object PushedRomLoader {
    const val CACHE_ROM_NAME = "rom-smoke.gba"

    fun cacheRomFile(context: Context): File = File(context.cacheDir, CACHE_ROM_NAME)

    fun hasPushedRom(context: Context): Boolean {
        val file = cacheRomFile(context)
        return file.isFile && file.length() > 0L
    }

    fun load(context: Context): Result<RomLoader.LoadedRom> = loadFile(cacheRomFile(context))

    internal fun loadFile(file: File): Result<RomLoader.LoadedRom> {
        if (!file.isFile) {
            return Result.failure(IOException("No pushed ROM at ${file.absolutePath}"))
        }
        return try {
            val size = file.length()
            if (size > RomLoader.MAX_ROM_BYTES) {
                throw IOException(RomValidator.ValidationError.TooLarge(RomLoader.MAX_ROM_BYTES / (1024 * 1024)).message)
            }
            // A push may still be writing. Enforce the cap on the stream too.
            val bytes = file.inputStream().use { input ->
                with(RomLoader) { input.readBytesUpTo(MAX_ROM_BYTES, size) }
            }
            RomValidator.validate(bytes).map { validation ->
                RomLoader.LoadedRom(
                    bytes = bytes,
                    displayName = file.name,
                    title = RomLoader.readCartridgeTitle(bytes),
                    sizeBytes = bytes.size,
                    validation = validation,
                )
            }
        } catch (ex: IOException) {
            Result.failure(ex)
        } catch (ex: IllegalArgumentException) {
            Result.failure(IOException(ex.message ?: "Invalid ROM", ex))
        }
    }
}
