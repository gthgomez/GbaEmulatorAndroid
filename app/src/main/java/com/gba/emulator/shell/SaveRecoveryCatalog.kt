package com.gba.emulator.shell

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

internal class SaveRecoveryCatalog(filesDir: File) {
    private val root = filesDir.toPath().resolve("save-recovery")

    data class Copy(val id: String, val path: Path, val size: Long, val modifiedMillis: Long) {
        val label: String get() = "${path.parent.fileName} / ${path.fileName}"
        val cartridge: Boolean get() = path.parent.parent.parent.fileName.toString() == "Cartridge"
    }

    fun directory(romSha256: String, kind: String, source: String): Path {
        require(romSha256.matches(Regex("[0-9a-f]{64}")))
        return root.resolve(romSha256).resolve(kind).resolve(source)
    }

    fun retainCartridge(identity: CartridgeSaveIdentity, data: ByteArray) {
        val directory = directory(identity.romSha256, "Cartridge", "session")
        Files.createDirectories(directory)
        val record = Files.createTempDirectory(directory, "cartridge-")
        writeAtomic(record.resolve("previous"), data)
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
