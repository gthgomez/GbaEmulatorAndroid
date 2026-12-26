package com.gba.emulator.shell.ui

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.SystemClock
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.ui.platform.LocalContext
import com.gba.emulator.shell.RomLoader
import com.gba.emulator.shell.readSaveBytes
import com.gba.emulator.shell.writeAtomic
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Files

/** Keys are content hashes, never filenames or mutable document locations. */
internal class GameLibrary(private val context: Context) {
    private val prefs = context.getSharedPreferences("library", Context.MODE_PRIVATE)
    private val resolver = context.contentResolver

    fun games(): List<LibraryGame> {
        val entries = prefs.all
        return entries.keys.filter { it.endsWith(".uri") }.mapNotNull { key ->
            val id = key.removeSuffix(".uri")
            val uri = entries[key] as? String ?: return@mapNotNull null
            val name = entries["$id.name"] as? String ?: return@mapNotNull null
            LibraryGame(
                id, name, entries["$id.title"] as? String ?: name, uri,
                entries["$id.favorite"] == true,
                entries["$id.last"] as? Long ?: 0L,
                entries["$id.time"] as? Long ?: 0L,
            )
        }
    }

    fun favorite(game: LibraryGame) {
        prefs.edit().putBoolean("${game.id}.favorite", !game.favorite).apply()
    }

    fun rememberGame(rom: RomLoader.LoadedRom, uri: Uri): Boolean {
        val retained = !DocumentsContract.isTreeUri(uri) && retain(uri)
        val grants = if (retained) null else persistedReads()
        record(rom, uri, grants)
        return grants == null || uri.hasGrant(grants)
    }

    private fun persistedReads() = resolver.persistedUriPermissions
        .filter { it.isReadPermission }.mapTo(mutableSetOf()) { it.uri }

    private fun record(rom: RomLoader.LoadedRom, uri: Uri, grants: Set<Uri>?) {
        val id = rom.sha256
        // A temporary duplicate must not evict a durable link, even if its
        // provider is offline.
        if (grants != null && !uri.hasGrant(grants)) {
            val previous = prefs.getString("$id.uri", null)?.let(Uri::parse)
            if (previous != null && previous != uri && previous.hasGrant(grants)) return
        }
        prefs.edit()
            .putString("$id.uri", uri.toString())
            .putString("$id.title", rom.title)
            .putString("$id.name", rom.displayName.substringBeforeLast('.').take(160).ifBlank { rom.title })
            .apply()
    }

    fun retain(uri: Uri): Boolean = try {
        resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        true
    } catch (_: SecurityException) {
        false
    }

    fun readGame(uri: Uri, expected: String?): Result<RomLoader.LoadedRom> = runCatching {
        require(uri.scheme == "content")
        val loaded = RomLoader.load(context, uri).getOrThrow()
        requireMatchingGame(expected, loaded.sha256)
        loaded
    }

    suspend fun scan(tree: Uri): String {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(
            tree, DocumentsContract.getTreeDocumentId(tree),
        )
        val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE)
        val candidates = mutableListOf<Uri>()
        resolver.query(children, columns, null, null, null)?.use { rows ->
            val id = rows.getColumnIndexOrThrow(columns[0])
            val name = rows.getColumnIndexOrThrow(columns[1])
            val type = rows.getColumnIndexOrThrow(columns[2])
            while (rows.moveToNext()) {
                currentCoroutineContext().ensureActive()
                if (!rows.getString(id).isNullOrBlank() && rows.getString(type) != Document.MIME_TYPE_DIR &&
                    rows.getString(name)?.endsWith(".gba", ignoreCase = true) == true
                ) {
                    candidates += DocumentsContract.buildDocumentUriUsingTree(tree, rows.getString(id))
                }
            }
        } ?: throw IOException("Folder unavailable")
        return indexDocuments(candidates, candidates.isEmpty() || retain(tree))
    }

    /** A stale grant or a duplicate is local to one document. Keep the first readable
     * location for a content identity throughout this scan. */
    internal suspend fun indexDocuments(candidates: List<Uri>, retained: Boolean): String {
        val grants = if (retained) null else persistedReads()
        val seen = mutableSetOf<String>()
        var skipped = 0
        for (uri in candidates) {
            currentCoroutineContext().ensureActive()
            val rom = readGame(uri, null).getOrNull()
            currentCoroutineContext().ensureActive()
            when {
                rom == null -> skipped++
                seen.add(rom.sha256) -> record(rom, uri, grants)
            }
        }
        return "Linked ${seen.size} games · $skipped invalid or unreadable · ${candidates.size - seen.size - skipped} duplicates" +
            if (retained) "" else ". Temporary access only. Select this folder again after restart."
    }

    private fun Uri.hasGrant(grants: Set<Uri>): Boolean {
        if (this in grants) return true
        if (!DocumentsContract.isTreeUri(this)) return false
        return DocumentsContract.buildTreeDocumentUri(authority, DocumentsContract.getTreeDocumentId(this)) in grants
    }

    private fun coverFile(id: String) = context.filesDir.toPath().resolve("covers").resolve(
        id.also { require(it.matches(Regex("[a-f0-9]{64}"))) } + ".png",
    )

    fun updateCover(id: String, uri: Uri?) {
        if (uri == null) {
            Files.deleteIfExists(coverFile(id))
            return
        }
        require(uri.scheme == "content")
        val data = checkNotNull(resolver.openInputStream(uri)).use { it.readSaveBytes(4 * 1024 * 1024) }
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, 0, data.size, options)
        options.inSampleSize = coverSample(options.outWidth, options.outHeight)
        options.inJustDecodeBounds = false
        val bitmap = checkNotNull(BitmapFactory.decodeByteArray(data, 0, data.size, options))
        val output = ByteArrayOutputStream()
        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
        writeAtomic(coverFile(id), output.toByteArray())
    }

    fun cover(id: String): Bitmap? = runCatching {
        val path = coverFile(id)
        if (Files.exists(path)) BitmapFactory.decodeFile(path.toString()) else null
    }.getOrNull()

    fun played(id: String, millis: Long) {
        prefs.edit()
            .putLong("$id.time", prefs.getLong("$id.time", 0L) + millis)
            .putLong("$id.last", System.currentTimeMillis())
            .apply()
    }
}

@Composable
internal fun TrackPlaytime(id: String?, active: Boolean) {
    if (!active || id == null) return
    val context = LocalContext.current
    val library = remember { GameLibrary(context) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(id, lifecycle) {
        library.trackPlaytime(id, lifecycle)
    }
}

internal suspend fun GameLibrary.trackPlaytime(
    id: String,
    lifecycle: Lifecycle,
    now: () -> Long = SystemClock::elapsedRealtime,
) {
    // Lifecycle cancellation still runs when window rendering has stopped.
    lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
        val clock = PlayInterval(now())
        played(id, 0)
        try {
            while (true) {
                delay(30_000)
                played(id, clock.elapsed(now()))
            }
        } finally {
            played(id, clock.elapsed(now()))
        }
    }
}

internal fun resetGamePreferences(context: Context, id: String) {
    context.getSharedPreferences("play-$id", Context.MODE_PRIVATE)
        .edit().remove("playback_speed").remove("audio").apply()
}

// Seed a game's speed from the previous global value once. Resetting never clears that value.
internal fun gameplayPreferences(context: Context, id: String?): SharedPreferences {
    val global = context.getSharedPreferences("gameplay", Context.MODE_PRIVATE)
    if (id == null) return global
    val game = context.getSharedPreferences("play-$id", Context.MODE_PRIVATE)
    if (!game.contains("playback_speed")) {
        game.edit().putString("playback_speed", global.getString("playback_speed", "One")).apply()
    }
    return game
}
