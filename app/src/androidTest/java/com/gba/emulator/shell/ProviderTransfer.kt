package com.gba.emulator.shell

import android.annotation.TargetApi
import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.nio.file.Files
import java.util.UUID
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

/** Pending Downloads rows are visible only to their owner. Never publish them. */
@TargetApi(29)
internal fun verifyProviderTransfers(app: Context) {
    val root = Files.createTempDirectory(app.cacheDir.toPath(), "provider-").toFile()
    val scratch = object : ContextWrapper(app) {
        override fun getFilesDir(): File = root
    }
    val resolver = app.contentResolver
    try {
        exerciseTransfers(root) { kind, sha, previous, replacement ->
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "fixture-${UUID.randomUUID()}.bin")
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = checkNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values))
            try {
                // Seed a real document before using the production overwrite
                // path, then verify its backup and the provider independently.
                checkNotNull(resolver.openOutputStream(uri, "wt")).use { it.write(previous) }
                assertTrue(!previous.contentEquals(replacement))
                SaveRepository.writeBytesWithBackup(scratch, uri, replacement, sha, kind).getOrThrow()
                val backup = SaveRepository.recoveryCopies(scratch, sha).getOrThrow().single {
                    it.cartridge == (kind == SaveRepository.Kind.Cartridge)
                }
                assertArrayEquals(previous, Files.readAllBytes(backup.path))
                assertArrayEquals(replacement, checkNotNull(resolver.openInputStream(uri)).use { it.readBytes() })
                SaveRepository.read(scratch, uri, kind).getOrThrow()
            } finally {
                assertEquals(1, resolver.delete(uri, null, null))
            }
        }
    } finally {
        assertTrue(root.deleteRecursively())
    }
}
