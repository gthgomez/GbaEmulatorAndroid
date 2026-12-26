package com.gba.emulator.shell

import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.security.MessageDigest

internal data class CartridgeSaveIdentity(
    val romSha256: String,
    val type: CartridgeMetadata.SaveType,
) {
    val sizeBytes = when (type) {
        CartridgeMetadata.SaveType.Sram32k -> 32 * 1024
        CartridgeMetadata.SaveType.Flash64k -> 64 * 1024
        CartridgeMetadata.SaveType.Flash128k -> 128 * 1024
        CartridgeMetadata.SaveType.Eeprom512 -> 512
        CartridgeMetadata.SaveType.Eeprom8k -> 8 * 1024
        else -> throw IllegalArgumentException("Cartridge has no configured save type")
    }

    init {
        require(romSha256.matches(Regex("[0-9a-f]{64}")))
    }

    // A six-bit EEPROM dump can occupy the first 64 blocks of an 8 KiB
    // backing store. Never discard a single programmed block beyond them.
    fun expandSmallEeprom(raw: ByteArray, current: ByteArray, supported: Boolean): ByteArray {
        if (!supported || type != CartridgeMetadata.SaveType.Eeprom8k || raw.size != 512) {
            throw IOException("This cartridge or engine cannot import a 512-byte EEPROM save.")
        }
        checkSize(current)
        if ((raw.size until current.size).any { current[it] != (-1).toByte() }) {
            throw IOException("This game already uses more than 512 bytes. Choose an 8192-byte save.")
        }
        return current.copyOf().also { raw.copyInto(it) }
    }

    fun checkSize(payload: ByteArray) {
        if (payload.size != sizeBytes) {
            throw IOException("Expected $sizeBytes bytes for ${type.name}, found ${payload.size}")
        }
    }
}

/** The .gbsv format binds the cartridge payload to the exact loaded ROM and save protocol. */
internal object CartridgeSaveFile {
    private const val MAGIC = 0x47425331 // GBS1
    private const val ROM_HASH_SIZE = 64
    private const val DIGEST_SIZE = 32
    private const val HEADER_SIZE = 8 + ROM_HASH_SIZE + DIGEST_SIZE
    const val MAX_BYTES = HEADER_SIZE + 128 * 1024

    fun encode(identity: CartridgeSaveIdentity, payload: ByteArray): ByteArray {
        identity.checkSize(payload)
        return ByteBuffer.allocate(HEADER_SIZE + payload.size)
            .putInt(MAGIC)
            .putInt(identity.type.nativeCode)
            .put(identity.romSha256.toByteArray(Charsets.US_ASCII))
            .put(digest(payload))
            .put(payload)
            .array()
    }

    fun decode(identity: CartridgeSaveIdentity, data: ByteArray): ByteArray {
        if (data.size < HEADER_SIZE) throw IOException("Invalid cartridge backup header")
        val input = ByteBuffer.wrap(data)
        if (input.int != MAGIC) throw IOException("Invalid cartridge backup format")
        if (input.int != identity.type.nativeCode) throw IOException("Incompatible cartridge save type")
        val rom = ByteArray(ROM_HASH_SIZE).also { input.get(it) }
        if (String(rom, Charsets.US_ASCII) != identity.romSha256) {
            throw IOException("Cartridge backup belongs to a different ROM")
        }
        val checksum = ByteArray(DIGEST_SIZE).also { input.get(it) }
        if (input.remaining() != identity.sizeBytes) throw IOException("Invalid cartridge backup length")
        val payload = ByteArray(identity.sizeBytes).also { input.get(it) }
        if (!MessageDigest.isEqual(checksum, digest(payload))) throw IOException("Cartridge backup checksum mismatch")
        return payload
    }

    private fun digest(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)
}

internal class CartridgeSaveStore(filesDir: File) {
    private val directory = filesDir.toPath().resolve("cartridge-saves")
    private val recovery = SaveRecoveryCatalog(filesDir)
    val slots = SlotStore(filesDir)

    // First load after an engine change. Never migrate the primary in place.
    // A failed or interrupted copy leaves the original untouched for retry.
    fun readForEngine(identity: CartridgeSaveIdentity, engine: String): ByteArray? = withSaveLock(directory) {
        require(engine.matches(Regex("[0-9a-f]{40}")))
        val original = readFile(identity) ?: return@withSaveLock null
        val payload = CartridgeSaveFile.decode(identity, original)
        val copy = recovery.directory(identity.romSha256, "Cartridge", "upgrade")
            .resolve(engine).resolve("previous")
        if (Files.exists(copy)) {
            try {
                CartridgeSaveFile.decode(identity, Files.newInputStream(copy).use {
                    it.readSaveBytes(CartridgeSaveFile.MAX_BYTES)
                })
                return@withSaveLock payload
            } catch (_: IOException) {
                recovery.quarantine(identity, copy)
            }
        }
        writeAtomic(copy, original)
        val backup = Files.newInputStream(copy).use { it.readSaveBytes(CartridgeSaveFile.MAX_BYTES) }
        if (!backup.contentEquals(original)) throw IOException("Upgrade backup verification failed")
        CartridgeSaveFile.decode(identity, backup)
        payload
    }

    private fun path(identity: CartridgeSaveIdentity) = directory.resolve("${identity.romSha256}.gbsv")

    private fun readFile(identity: CartridgeSaveIdentity): ByteArray? = try {
        Files.newInputStream(path(identity)).use { it.readSaveBytes(CartridgeSaveFile.MAX_BYTES) }
    } catch (_: NoSuchFileException) {
        null
    }

    fun read(identity: CartridgeSaveIdentity): ByteArray? =
        readFile(identity)?.let { CartridgeSaveFile.decode(identity, it) }

    fun write(identity: CartridgeSaveIdentity, payload: ByteArray, expectedPrevious: ByteArray?) = withSaveLock(directory) {
        val previous = read(identity)
        if (previous == null && expectedPrevious != null) {
            throw IOException("Cartridge save disappeared after the game loaded. Preserve current progress before reopening.")
        }
        if (previous != null && expectedPrevious?.contentEquals(previous) != true) {
            // A failed directory sync may have exposed the complete new file.
            // An identical retry can finish the sync without replacing anything.
            if (previous.contentEquals(payload)) {
                syncSaveDirectory(directory)
                return@withSaveLock
            }
            throw IOException("Cartridge save on disk changed after the game loaded")
        }
        val replacement = CartridgeSaveFile.encode(identity, payload)
        val retained = previous?.let { recovery.beforeWrite(identity, CartridgeSaveFile.encode(identity, it)) }
        writeAtomic(path(identity), replacement)
        if (retained != null) recovery.pruneAfterCommit(retained, path(identity))
    }

    fun retainPrevious(identity: CartridgeSaveIdentity, payload: ByteArray) {
        recovery.retainCartridge(identity, CartridgeSaveFile.encode(identity, payload))
    }

    // An unchanged guest save skips the flush. Recheck the actual primary
    // even then, and exclude competing writers until the restore completes.
    fun <T> withRestoreBackup(
        identity: CartridgeSaveIdentity, payload: ByteArray, expected: ByteArray?, restore: () -> T,
    ): T = withSaveLock(directory) {
        if (!read(identity).contentEquals(expected)) {
            throw IOException("Cartridge save changed or disappeared. Export current progress before reopening.")
        }
        retainPrevious(identity, payload)
        restore()
    }

    fun replaceFromRecovery(identity: CartridgeSaveIdentity, payload: ByteArray) = withSaveLock(directory) {
        val replacement = CartridgeSaveFile.encode(identity, payload)
        val primary = path(identity)
        if (Files.exists(primary) && Files.size(primary) > CartridgeSaveFile.MAX_BYTES) {
            recovery.quarantine(identity, primary)
        } else readFile(identity)?.let { current ->
            val stillDamaged = try {
                CartridgeSaveFile.decode(identity, current)
                false
            } catch (_: IOException) {
                true
            }
            if (!stillDamaged) throw IOException("The cartridge save is already valid. Reload the ROM before importing a backup.")
            recovery.retainCartridge(identity, current)
        }
        writeAtomic(path(identity), replacement)
    }
}
