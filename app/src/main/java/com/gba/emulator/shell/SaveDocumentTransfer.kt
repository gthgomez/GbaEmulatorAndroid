package com.gba.emulator.shell

import java.io.ByteArrayOutputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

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

// FileDescriptor.sync() persists the bytes. Persist the *name* separately,
// including each new directory linking it into the app's private files tree.
internal fun syncSaveDirectory(directory: Path) {
    if (System.getProperty("java.vm.name") == "Dalvik") {
        // Android's Java streams can reject a directory with EISDIR.
        try {
            val fd = android.system.Os.open(directory.toString(),
                android.system.OsConstants.O_RDONLY, 0)
            try {
                android.system.Os.fsync(fd)
            } finally {
                android.system.Os.close(fd)
            }
        } catch (error: android.system.ErrnoException) {
            throw IOException("Could not sync save directory", error)
        }
    } else {
        FileChannel.open(directory, StandardOpenOption.READ).use { it.force(true) }
    }
}

internal fun ensureSaveDirectory(directory: Path) {
    if (Files.isDirectory(directory)) return
    val parent = directory.parent ?: throw IOException("No parent directory for save")
    ensureSaveDirectory(parent)
    Files.createDirectories(directory)
    syncSaveDirectory(parent)
}

// The monitor serializes same-process sessions. An advisory lock on a stable
// sibling (never the replaced inode) protects the read/check/backup/write
// transaction against another process. A busy app must retry, not block the UI.
internal fun <T> withSaveLock(directory: Path, action: () -> T): T = synchronized(saveMonitor) {
    ensureSaveDirectory(directory)
    val guard = directory.resolveSibling(".${directory.fileName}.writer.lock")
    FileChannel.open(guard, StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { file ->
        val lock = try {
            file.tryLock()
        } catch (busy: OverlappingFileLockException) {
            throw IOException("Save already in progress. Retry when finished.", busy)
        } ?: throw IOException("Save already in progress. Retry when finished.")
        try {
            // A process killed before rename can leave unpublished scratch files.
            // Never remove provider backups named "pending" or any final files.
            Files.newDirectoryStream(directory, ".{save,damage}-*.pending").use { pending ->
                pending.forEach { Files.deleteIfExists(it) }
            }
            action()
        } finally {
            lock.release()
        }
    }
}

private val saveMonitor = Any()

// Even an oversized damaged file needs a stable identity. Stream it
// instead of allocating an array based on an untrusted length.
internal fun saveFingerprint(file: Path): String {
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

// Never publish a partial quarantine copy. Reuse verified copies on retry.
internal fun retainDamagedCopy(
    source: Path, retained: Path, generation: String, copy: (Path, FileOutputStream) -> Unit,
) {
    if (Files.exists(retained) && saveFingerprint(retained) == generation) {
        syncSaveDirectory(retained.parent)
        return
    }
    publishVerified(retained, { copy(source, it) }) { temporary ->
        if (saveFingerprint(temporary) != generation) throw IOException("Damaged save backup failed verification.")
    }
}

// Used only for app-owned files. A provider URI has no equivalent atomic-rename guarantee.
private fun publishVerified(target: Path, write: (FileOutputStream) -> Unit, verify: (Path) -> Unit) {
    ensureSaveDirectory(target.parent)
    val temporary = Files.createTempFile(target.parent, ".save-", ".pending")
    try {
        FileOutputStream(temporary.toFile()).use { output ->
            write(output)
            output.fd.sync()
        }
        verify(temporary)
        Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        syncSaveDirectory(target.parent)
    } finally {
        Files.deleteIfExists(temporary)
    }
}

internal fun writeAtomic(
    target: Path, data: ByteArray,
    write: (FileOutputStream, ByteArray) -> Unit = { output, bytes -> output.write(bytes) },
) {
    publishVerified(target, { write(it, data) }) { temporary ->
        if (Files.size(temporary) != data.size.toLong()) throw IOException("Incomplete private save")
        Files.newInputStream(temporary).use { input ->
            val buffer = ByteArray(8192)
            var offset = 0
            while (offset < data.size) {
                val count = input.read(buffer, 0, minOf(buffer.size, data.size - offset))
                if (count <= 0 || (0 until count).any { buffer[it] != data[offset + it] }) {
                    throw IOException("Private save failed read-back")
                }
                offset += count
            }
        }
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
    ensureSaveDirectory(recoveryRoot)
    val backup = Files.createTempDirectory(recoveryRoot, "export-")
    syncSaveDirectory(recoveryRoot)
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
