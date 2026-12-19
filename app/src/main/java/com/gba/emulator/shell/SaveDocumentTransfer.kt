package com.gba.emulator.shell

import java.io.ByteArrayOutputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

internal fun InputStream.readSaveBytes(limit: Int): ByteArray {
    val result = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val count = read(buffer, 0, minOf(buffer.size, limit - result.size() + 1))
        if (count < 0) return result.toByteArray()
        if (count == 0) throw IOException("Save stream stopped making progress")
        if (count > limit - result.size()) throw IOException("Save exceeds the $limit-byte limit")
        result.write(buffer, 0, count)
    }
}

// Used only for app-owned files. A provider URI has no equivalent atomic-rename guarantee.
internal fun writeAtomic(
    target: Path, data: ByteArray,
    write: (FileOutputStream, ByteArray) -> Unit = { output, bytes -> output.write(bytes) },
) {
    Files.createDirectories(target.parent)
    val temporary = Files.createTempFile(target.parent, ".save-", ".pending")
    try {
        FileOutputStream(temporary.toFile()).use { output ->
            write(output, data)
            output.fd.sync()
        }
        if (Files.size(temporary) != data.size.toLong()) throw IOException("Incomplete private save")
        Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } finally {
        Files.deleteIfExists(temporary)
    }
}

internal fun writeRecoverableDocument(
    recoveryRoot: Path,
    data: ByteArray,
    read: () -> ByteArray,
    write: (ByteArray) -> Unit,
): Path? {
    val previous = read()
    if (previous.contentEquals(data)) return null
    Files.createDirectories(recoveryRoot)
    val backup = Files.createTempDirectory(recoveryRoot, "export-")
    val original = backup.resolve("previous")
    val pending = backup.resolve("pending")
    writeAtomic(original, previous)
    writeAtomic(pending, data)
    try {
        write(data)
        if (!read().contentEquals(data)) throw IOException("Provider returned different bytes after write")
    } catch (failure: Exception) {
        // The provider may have failed after truncating the document. The
        // retained copies survive process termination and rejected rollbacks.
        val restored = runCatching {
            if (!read().contentEquals(previous)) write(previous)
            if (!read().contentEquals(previous)) throw IOException("Provider rollback verification failed")
        }
        val outcome = if (restored.isSuccess) "Previous document restored" else "Provider rollback failed"
        throw IOException("$outcome. Recovery ID ${backup.fileName}: ${failure.message}", failure)
            .also { error -> restored.exceptionOrNull()?.let(error::addSuppressed) }
    }
    runCatching { Files.deleteIfExists(pending) }
    if (previous.isNotEmpty()) return original
    runCatching {
        Files.deleteIfExists(original)
        Files.deleteIfExists(backup)
    }
    return null
}
