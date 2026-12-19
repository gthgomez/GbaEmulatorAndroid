package com.gba.emulator.shell

import java.io.File
import java.io.FileOutputStream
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
    fun rotate(identity: CartridgeSaveIdentity, data: ByteArray) {
        CartridgeSaveFile.decode(identity, data)
        val root = directory(identity.romSha256, "Cartridge", "automatic")
        Files.createDirectories(root)
        val latest = Files.createTempDirectory(root, "auto-")
        writeAtomic(latest.resolve("previous"), data)
        val retained = Files.newInputStream(latest.resolve("previous")).use {
            it.readSaveBytes(CartridgeSaveFile.MAX_BYTES)
        }
        check(retained.contentEquals(data)) { "Could not verify recovery copy" }
        // Never prune the new copy, even if the device clock moved backwards.
        Files.list(root).use { children ->
            children.iterator().asSequence().filter { it != latest && Files.isDirectory(it, NOFOLLOW_LINKS) }
                .sortedByDescending { Files.getLastModifiedTime(it, NOFOLLOW_LINKS) }
                .drop(4).forEach { old ->
                    // A previous process may have died before renaming a temporary.
                    // Pruning must never block the new primary write.
                    try {
                        Files.deleteIfExists(old.resolve("previous"))
                        Files.newDirectoryStream(old, ".save-*.pending").use { pending ->
                            pending.forEach { Files.deleteIfExists(it) }
                        }
                        Files.deleteIfExists(old)
                    } catch (_: java.io.IOException) {
                        // Retried on the next rotation.
                    }
                }
        }
    }

    // Do not read an arbitrarily large damaged file into memory. The original
    // stays at its path until the replacement is committed by atomic rename.
    fun quarantine(identity: CartridgeSaveIdentity, source: Path) {
        val root = directory(identity.romSha256, "Cartridge", "damaged")
        Files.createDirectories(root)
        val target = Files.createTempDirectory(root, "damaged-").resolve("previous")
        FileOutputStream(target.toFile()).use { output ->
            Files.newInputStream(source).use { it.copyTo(output) }
            output.fd.sync()
        }
        if (Files.size(target) != Files.size(source)) throw java.io.IOException("Quarantine copy incomplete")
    }

    fun retainCartridge(identity: CartridgeSaveIdentity, data: ByteArray) {
        val directory = directory(identity.romSha256, "Cartridge", "session")
        Files.createDirectories(directory)
        val record = directory.resolve(SaveRepository.sha256Hex(data)).resolve("previous")
        if (Files.exists(record) && Files.size(record) == data.size.toLong() &&
            Files.readAllBytes(record).contentEquals(data)) return
        writeAtomic(record, data)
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
