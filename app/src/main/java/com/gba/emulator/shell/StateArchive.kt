package com.gba.emulator.shell

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Path
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

internal enum class StateSlot(val label: String) {
    Resume("Resume checkpoint"), One("Slot 1"), Two("Slot 2"), Three("Slot 3"), Transfer("Export");

    val manual: Boolean get() = this != Resume && this != Transfer
}

internal data class StatePreview(
    val slot: StateSlot,
    val savedAt: Long,
    val schema: Int,
    val image: ShortArray?,
    val generation: String,
)

/**
 * GBSS v3 onward contain the entire source cartridge. Omit that field from new
 * app-owned files and SAF exports. Rehydrate from the validated local game
 * only after checking the archive digest, identity and lengths. Native load
 * still verifies the machine hash, ROM bytes and save protocol before commit.
 */
internal object StateArchive {
    private const val MAGIC = 0x47425341 // GBSA
    private const val VERSION = 1
    private const val GBSS = 0x53534247
    // 16-byte header, 188-byte CPU, EWRAM/IWRAM/palette/VRAM/OAM and ROM length.
    const val ROM_OFFSET = 16 + 188 + (256 + 32 + 1 + 96 + 1) * 1024 + 4
    const val MAX_BYTES = 2 * 1024 * 1024
    private const val PIXELS = 240 * 160
    private const val DIGEST = 32
    private const val HEADER = 4 * 4 + 8 + 64 + 40 + DIGEST
    private const val TRAILER = DIGEST

    private fun digest(bytes: ByteArray, length: Int = bytes.size) =
        MessageDigest.getInstance("SHA-256").apply { update(bytes, 0, length) }.digest()

    private fun verify(ok: Boolean, reason: String) {
        if (!ok) throw IOException(reason)
    }

    fun legacy(data: ByteArray) = data.size >= 4 &&
        ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).int == GBSS

    fun encode(
        slot: StateSlot, romSha: String, rom: ByteArray, engine: String, state: ByteArray,
        battery: ByteArray? = null, image: ShortArray? = null, savedAt: Long = 0,
    ): ByteArray {
        require(romSha.matches(Regex("[0-9a-f]{64}")) && engine.matches(Regex("[0-9a-f]{40}")))
        require(image == null || image.size == PIXELS)
        val length = state.size - rom.size
        val total = HEADER + (image?.size ?: 0) * 2 + length + TRAILER
        verify(length >= ROM_OFFSET && total <= MAX_BYTES, "Unsupported snapshot length")
        val native = ByteBuffer.wrap(state).order(ByteOrder.LITTLE_ENDIAN)
        verify(native.int == GBSS && native.int >= 3 &&
            native.getInt(ROM_OFFSET - 4) == rom.size &&
            ByteBuffer.wrap(state, ROM_OFFSET, rom.size) == ByteBuffer.wrap(rom),
            "Snapshot does not match the current game or codec")
        val out = ByteBuffer.allocate(total)
        out.putInt(MAGIC).putInt(VERSION).putInt(slot.ordinal).putInt(image?.size ?: 0).putLong(savedAt)
        out.put(romSha.toByteArray(Charsets.US_ASCII)).put(engine.toByteArray(Charsets.US_ASCII))
        out.put(digest(battery ?: byteArrayOf()))
        if (image != null) {
            out.asShortBuffer().put(image)
            out.position(out.position() + image.size * 2)
        }
        out.put(state, 0, ROM_OFFSET)
        out.put(state, ROM_OFFSET + rom.size, length - ROM_OFFSET)
        out.put(digest(out.array(), out.position()))
        return out.array()
    }

    private fun checked(
        data: ByteArray, slot: StateSlot, romSha: String, engine: String, battery: ByteArray?,
    ): Pair<StatePreview, ByteBuffer> {
        verify(data.size in HEADER + ROM_OFFSET + TRAILER..MAX_BYTES, "Invalid snapshot length")
        val end = data.size - TRAILER
        verify(digest(data, end).contentEquals(data.copyOfRange(end, data.size)), "Snapshot checksum mismatch")
        val input = ByteBuffer.wrap(data, 0, end)
        verify(input.int == MAGIC && input.int == VERSION, "Unsupported snapshot format")
        verify(input.int == slot.ordinal, "Wrong snapshot slot")
        val pixels = input.int
        verify((pixels == 0 || pixels == PIXELS) && end >= HEADER + pixels * 2 + ROM_OFFSET, "Invalid preview")
        val savedAt = input.long
        fun ascii(size: Int) = String(ByteArray(size).also { input.get(it) }, Charsets.US_ASCII)
        verify(ascii(64) == romSha, "Snapshot belongs to another game")
        val source = ascii(40)
        verify(source == engine, "Requires engine ${source.take(10)}. Use your in-game save instead.")
        val original = ByteArray(DIGEST).also { input.get(it) }
        if (slot == StateSlot.Resume) {
            verify(original.contentEquals(digest(battery ?: byteArrayOf())),
                "Cartridge progress changed since suspension. Continue from the in-game save.")
        }
        val image = if (pixels == 0) null else ShortArray(pixels).also {
            input.asShortBuffer().get(it)
            input.position(input.position() + pixels * 2)
        }
        val native = input.slice().order(ByteOrder.LITTLE_ENDIAN)
        val version = native.getInt(4)
        verify(native.getInt(0) == GBSS && version >= 3, "Unsupported native state")
        return StatePreview(slot, savedAt, version, image, SaveRepository.sha256Hex(data)) to native
    }

    fun preview(data: ByteArray, slot: StateSlot, sha: String, engine: String, battery: ByteArray?) =
        checked(data, slot, sha, engine, battery).first

    fun decode(
        data: ByteArray, slot: StateSlot, sha: String, engine: String, rom: ByteArray, battery: ByteArray?,
    ): ByteArray {
        val native = checked(data, slot, sha, engine, battery).second
        verify(native.getInt(ROM_OFFSET - 4) == rom.size, "Wrong cartridge length")
        val state = ByteArray(native.remaining() + rom.size)
        native.get(state, 0, ROM_OFFSET)
        rom.copyInto(state, ROM_OFFSET)
        native.get(state, ROM_OFFSET + rom.size, native.remaining())
        return state
    }
}

internal data class SlotRecovery(val preview: StatePreview, val damagedGeneration: String?)

/** Only deterministic decode failures qualify a native snapshot for replacement. */
internal class SnapshotRejected(message: String) : IOException(message)

internal class SlotStore(
    filesDir: File,
    private val copyDamage: (Path, FileOutputStream) -> Unit = { source, out ->
        Files.newInputStream(source).use { it.copyTo(out) }
    },
    private val replaceRecovered: (Path, ByteArray) -> Unit = { target, bytes -> writeAtomic(target, bytes) },
) {
    private val root = filesDir.toPath().resolve("snapshots")

    private fun path(sha: String, engine: String, slot: StateSlot): Path {
        require(sha.matches(Regex("[0-9a-f]{64}")) && engine.matches(Regex("[0-9a-f]{40}")))
        require(slot != StateSlot.Transfer)
        return root.resolve(sha).resolve(engine).resolve(slot.name)
    }

    private fun previousPath(target: Path) = target.resolveSibling("${target.fileName}.previous")

    fun hasPrevious(sha: String, engine: String, slot: StateSlot): Boolean =
        Files.isRegularFile(previousPath(path(sha, engine, slot)))

    private fun readFile(file: Path): ByteArray? = try {
        Files.newInputStream(file).use { it.readSaveBytes(StateArchive.MAX_BYTES) }
    } catch (_: NoSuchFileException) {
        null
    }

    fun read(sha: String, engine: String, slot: StateSlot) = readFile(path(sha, engine, slot))

    // Even an oversized damaged file needs a stable identity. Stream it
    // instead of allocating an array based on an untrusted length.
    private fun fingerprint(file: Path): String {
        val digest = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(file).use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val n = input.read(buffer)
                if (n == -1) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    // Return null only for a missing primary. A readable, valid primary
    // cannot be replaced by this recovery path, even with a stale UI.
    private fun damagedGeneration(
        file: Path, sha: String, engine: String, slot: StateSlot, verifyPrimary: (ByteArray) -> Unit,
    ): String? {
        val size = try {
            Files.size(file)
        } catch (_: NoSuchFileException) {
            return null
        }
        if (size > StateArchive.MAX_BYTES) return fingerprint(file)
        val current = readFile(file) ?: return null
        try {
            StateArchive.preview(current, slot, sha, engine, null)
        } catch (_: IOException) {
            return SaveRepository.sha256Hex(current)
        }
        try {
            verifyPrimary(current)
        } catch (_: SnapshotRejected) {
            return SaveRepository.sha256Hex(current)
        }
        throw IOException("This slot already has a valid snapshot. Reopen snapshots.")
    }

    fun recovery(
        sha: String, engine: String, slot: StateSlot, verifyPrimary: (ByteArray) -> Unit = {},
    ): SlotRecovery? = synchronized(lock) {
        require(slot.manual)
        val target = path(sha, engine, slot)
        val data = readFile(previousPath(target)) ?: return@synchronized null
        val preview = StateArchive.preview(data, slot, sha, engine, null)
        SlotRecovery(preview, damagedGeneration(target, sha, engine, slot, verifyPrimary))
    }

    private fun retainDamaged(target: Path, generation: String) {
        val retained = target.resolveSibling("${target.fileName}.damaged-$generation.copy")
        if (Files.exists(retained) && fingerprint(retained) == generation) return
        val temporary = Files.createTempFile(target.parent, ".damage-", ".pending")
        try {
            FileOutputStream(temporary.toFile()).use { out ->
                copyDamage(target, out)
                out.fd.sync()
            }
            if (fingerprint(temporary) != generation) throw IOException("Damaged snapshot backup failed verification.")
            Files.move(temporary, retained, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    /** Repairs the slot on disk. Loading it remains a separate decision. */
    fun recover(
        sha: String, engine: String, selection: SlotRecovery, verifyNative: (ByteArray) -> Unit,
    ) = synchronized(lock) {
        val slot = selection.preview.slot
        require(slot.manual)
        val target = path(sha, engine, slot)
        val data = readFile(previousPath(target)) ?: throw IOException("The previous snapshot is missing.")
        val preview = StateArchive.preview(data, slot, sha, engine, null)
        if (preview.generation != selection.preview.generation) {
            throw IOException("The previous snapshot changed. Reopen snapshots.")
        }
        val damaged = damagedGeneration(target, sha, engine, slot) { current ->
            if (SaveRepository.sha256Hex(current) != selection.damagedGeneration) {
                throw IOException("The damaged slot changed. Reopen snapshots.")
            }
            verifyNative(current)
        }
        if (damaged != selection.damagedGeneration) {
            throw IOException("The damaged slot changed. Reopen snapshots.")
        }
        verifyNative(data)
        if (damaged != null) retainDamaged(target, damaged)
        // Never rotate damaged bytes into the known-good previous generation.
        replaceRecovered(target, data)
        if (fingerprint(target) != preview.generation) throw IOException("Snapshot repair failed verification.")
    }

    fun write(sha: String, engine: String, slot: StateSlot, data: ByteArray, expected: String?) =
        synchronized(lock) {
            val previous = read(sha, engine, slot)
            if (previous?.let(SaveRepository::sha256Hex) != expected) {
                throw IOException("Slot changed. Reopen snapshots to refresh.")
            }
            val target = path(sha, engine, slot)
            if (slot.manual) {
                StateArchive.preview(data, slot, sha, engine, null)
                if (previous != null) StateArchive.preview(previous, slot, sha, engine, null)
            }
            if (previous != null) writeAtomic(previousPath(target), previous)
            writeAtomic(target, data)
        }

    private companion object {
        val lock = Any()
    }
}
