package com.gba.emulator.shell

import android.content.Context
import android.net.Uri
import java.io.IOException
import java.security.MessageDigest

/** SAF import/export and recovery storage for explicit document transfers. */
internal object SaveRepository {
    enum class Kind(val maxBytes: Int) {
        Cartridge(CartridgeSaveFile.MAX_BYTES),
        State(RomLoader.MAX_ROM_BYTES + 2 * 1024 * 1024),
    }

    private val documentLock = Any()

    fun read(context: Context, uri: Uri, kind: Kind): Result<ByteArray> = runCatching {
        context.contentResolver.openInputStream(uri)?.use { it.readSaveBytes(kind.maxBytes) }
            ?: throw IOException("Could not open save document for reading")
    }

    fun writeBytesWithBackup(
        context: Context,
        uri: Uri,
        data: ByteArray,
        romSha256: String,
        kind: Kind,
    ): Result<Unit> = runCatching {
        require(data.isNotEmpty() && data.size <= kind.maxBytes) { "Invalid save export length" }
        require(romSha256.matches(Regex("[0-9a-f]{64}")))
        val resolver = context.contentResolver
        val recovery = SaveRecoveryCatalog(context.filesDir).directory(
            romSha256, kind.name, sha256Hex(uri.toString().toByteArray(Charsets.UTF_8)),
        )
        synchronized(documentLock) {
            writeRecoverableDocument(
                recovery,
                data,
                read = { read(context, uri, kind).getOrThrow() },
                write = { bytes ->
                    resolver.openOutputStream(uri, "wt")?.use { output ->
                        output.write(bytes)
                        output.flush()
                    } ?: throw IOException("Could not open save document for writing")
                },
            )
        }
        Unit
    }

    fun recoveryCopies(context: Context, romSha256: String): Result<List<SaveRecoveryCatalog.Copy>> =
        runCatching { SaveRecoveryCatalog(context.filesDir).list(romSha256) }

    fun exportRecovery(
        context: Context,
        uri: Uri,
        romSha256: String,
        copyId: String,
    ): Result<Unit> = runCatching {
        val copy = SaveRecoveryCatalog(context.filesDir).list(romSha256).singleOrNull { it.id == copyId }
            ?: throw IOException("The selected recovery copy is unavailable")
        val kind = if (copy.cartridge) Kind.Cartridge else Kind.State
        val bytes = java.nio.file.Files.newInputStream(copy.path).use { it.readSaveBytes(kind.maxBytes) }
        writeBytesWithBackup(context, uri, bytes, romSha256, kind).getOrThrow()
    }

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
