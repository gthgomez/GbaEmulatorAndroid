package com.gba.emulator.shell

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

internal class SaveRecoveryCatalog(filesDir: File) {
    private val root = filesDir.toPath().resolve("save-recovery")

    data class Copy(val id: String, val path: Path, val size: Long, val modifiedMillis: Long) {
        val label: String get() {
            val date = java.text.DateFormat.getDateTimeInstance().format(java.util.Date(modifiedMillis))
            val kind = when (path.parent.parent.fileName.toString()) {
                "automatic" -> "Automatic save"
                "upgrade" -> "Before update · ${path.parent.fileName.toString().take(8)}"
                "session" -> "Before restore"
                "damaged" -> "Damaged copy"
                else -> if (cartridge) "Cartridge document" else "State document"
            }
            return "$kind · $date · ${path.fileName}"
        }
        val cartridge: Boolean get() = path.parent.parent.parent.fileName.toString() == "Cartridge"
    }

    fun directory(romSha256: String, kind: String, source: String): Path {
        require(romSha256.matches(Regex("[0-9a-f]{64}")))
        return root.resolve(romSha256).resolve(kind).resolve(source)
    }

    // Only automatic generations rotate. User imports, corruption evidence,
    // upgrade checkpoints and interrupted provider writes remain independent.
    fun beforeWrite(identity: CartridgeSaveIdentity, data: ByteArray): Path {
        CartridgeSaveFile.decode(identity, data)
        // A failed primary replacement can be retried indefinitely without
        // creating duplicate generations or aging out a successful backup.
        val root = directory(identity.romSha256, "Cartridge", "automatic")
        val latest = root.resolve("auto-${SaveRepository.sha256Hex(data)}")
        val record = latest.resolve("previous")
        if (Files.isRegularFile(record) && Files.size(record) == data.size.toLong() &&
            Files.readAllBytes(record).contentEquals(data)) {
            syncSaveDirectory(latest)
        } else {
            writeAtomic(record, data)
        }
        val retained = Files.newInputStream(record).use { it.readSaveBytes(CartridgeSaveFile.MAX_BYTES) }
        if (!retained.contentEquals(data)) throw java.io.IOException("Could not verify recovery copy")
        return latest
    }

    // Prune only after the primary rename and directory sync both succeeded.
    // A cleanup failure must not turn a successful commit into a stale retry.
    fun pruneAfterCommit(latest: Path, primary: Path) {
        try {
            // Rewind or import can reproduce an old payload. Its existing copy
            // must count as the newest backup both in the picker and on the
            // next rotation. Use the committed file's filesystem timestamp.
            val committed = Files.getLastModifiedTime(primary)
            Files.setLastModifiedTime(latest.resolve("previous"), committed)
            Files.setLastModifiedTime(latest, committed)
            Files.list(latest.parent).use { children ->
                children.iterator().asSequence()
                    .filter { it != latest && Files.isDirectory(it, NOFOLLOW_LINKS) }
                    .sortedByDescending { Files.getLastModifiedTime(it, NOFOLLOW_LINKS) }
                    .filter { old ->
                        if (Files.isRegularFile(old.resolve("previous"), NOFOLLOW_LINKS)) true
                        else { removeGeneration(old); false }
                    }
                    .drop(4).forEach(::removeGeneration)
            }
        } catch (_: java.io.IOException) {
            // Retried on the next rotation.
        } catch (_: java.io.UncheckedIOException) {
            // Files.list may wrap a traversal error.
        }
    }

    private fun removeGeneration(old: Path) {
        Files.deleteIfExists(old.resolve("previous"))
        Files.newDirectoryStream(old, ".save-*.pending").use { pending ->
            pending.forEach { Files.deleteIfExists(it) }
        }
        Files.deleteIfExists(old)
    }

    // Do not read an arbitrarily large damaged file into memory. The original
    // stays at its path until the replacement is committed by atomic rename.
    fun quarantine(identity: CartridgeSaveIdentity, source: Path) {
        val root = directory(identity.romSha256, "Cartridge", "damaged")
        val digest = saveFingerprint(source)
        val record = root.resolve("damaged-$digest").resolve("previous")
        retainDamagedCopy(source, record, digest) { file, out ->
            Files.newInputStream(file).use { it.copyTo(out) }
        }
    }

    fun retainCartridge(identity: CartridgeSaveIdentity, data: ByteArray) {
        val directory = directory(identity.romSha256, "Cartridge", "session")
        ensureSaveDirectory(directory)
        val record = directory.resolve(SaveRepository.sha256Hex(data)).resolve("previous")
        if (Files.exists(record) && Files.size(record) == data.size.toLong() &&
            Files.readAllBytes(record).contentEquals(data)) {
            syncSaveDirectory(record.parent)
            return
        }
        writeAtomic(record, data)
        if (Files.size(record) != data.size.toLong() || !Files.readAllBytes(record).contentEquals(data)) {
            throw java.io.IOException("Could not verify the pre-restore cartridge backup")
        }
    }

    fun list(romSha256: String): List<Copy> {
        require(romSha256.matches(Regex("[0-9a-f]{64}")))
        val romRoot = root.resolve(romSha256)
        if (!Files.exists(romRoot, NOFOLLOW_LINKS)) return emptyList()
        return Files.walk(romRoot, 4).use { paths ->
            paths.iterator().asSequence()
                .filter { it.nameCount == romRoot.nameCount + 4 }
                .filter { it.fileName.toString() in setOf("previous", "pending") }
                .filter { Files.isRegularFile(it, NOFOLLOW_LINKS) }
                .map {
                    Copy(romRoot.relativize(it).toString(), it, Files.size(it),
                        Files.getLastModifiedTime(it, NOFOLLOW_LINKS).toMillis())
                }
                .filter { it.size > 0 }
                .sortedByDescending { it.modifiedMillis }
                .toList()
        }
    }
}
