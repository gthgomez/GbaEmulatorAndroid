package com.gba.emulator.shell.ui

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Process
import android.provider.DocumentsContract
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.gba.emulator.shell.CartridgeMetadata
import com.gba.emulator.shell.CartridgeSaveIdentity
import com.gba.emulator.shell.CartridgeSaveStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.*
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Exercise real URI permissions between the app and test APK, without the system picker. */
internal fun checkLibraryTreeGrants(context: Context, dir: File) {
    val resolver = context.contentResolver
    val original = DocumentsContract.buildTreeDocumentUri(LibraryFixtureProvider.AUTHORITY, LibraryFixtureProvider.ORIGINAL)
    val moved = DocumentsContract.buildTreeDocumentUri(LibraryFixtureProvider.AUTHORITY, LibraryFixtureProvider.MOVED)
    fun permission(tree: Uri, action: String) {
        val done = CountDownLatch(1)
        var result = Activity.RESULT_CANCELED
        val request = Intent(action)
            .addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES or Intent.FLAG_RECEIVER_FOREGROUND)
            .setClassName(context.packageName + ".test", LibraryFixtureProvider.Grants::class.java.name)
            .putExtra("tree", DocumentsContract.getTreeDocumentId(tree))
        context.sendOrderedBroadcast(request, null, object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                result = resultCode
                done.countDown()
            }
        }, null, Activity.RESULT_CANCELED, null, null)
        assertTrue("Timed out waiting for test APK to $action", done.await(10, TimeUnit.SECONDS))
        assertEquals("Test APK could not $action", Activity.RESULT_OK, result)
    }
    fun persisted(tree: Uri) = resolver.persistedUriPermissions.any { it.isReadPermission && it.uri == tree }
    fun readable(uri: Uri) = context.checkUriPermission(uri, Process.myPid(), Process.myUid(),
        Intent.FLAG_GRANT_READ_URI_PERMISSION) == PackageManager.PERMISSION_GRANTED

    try {
        permission(original, "grant")
        val library = GameLibrary(context)
        assertEquals("Linked 1 games · 1 invalid or unreadable · 1 duplicates", runBlocking { library.scan(original) })
        assertTrue(persisted(original))
        val game = library.games().single { it.title == "GRANTTEST" }
        val firstFile = DocumentsContract.buildDocumentUriUsingTree(original, "first.GBA")
        assertEquals(firstFile.toString(), game.uri)
        assertTrue(readable(firstFile))
        assertEquals(game.id, GameLibrary(context).readGame(firstFile, game.id).getOrThrow().sha256)
        val identity = CartridgeSaveIdentity(game.id, CartridgeMetadata.SaveType.Sram32k)
        val progress = ByteArray(identity.sizeBytes) { (it % 127).toByte() }
        CartridgeSaveStore(dir).write(identity, progress, null)
        library.favorite(game)
        checkPlaytime(context, game.id)

        permission(moved, "temporary")
        val newFile = DocumentsContract.buildDocumentUriUsingTree(moved, "relinked.gba")
        assertFalse(persisted(moved))
        assertTrue(readable(newFile))
        // A transient duplicate must not replace a working, persisted folder link.
        assertFalse(library.retain(moved))
        assertFalse(library.rememberGame(library.readGame(newFile, game.id).getOrThrow(), newFile))
        assertEquals(firstFile.toString(), library.games().single { it.id == game.id }.uri)
        val temporary = runBlocking { library.scan(moved) }
        assertFalse(persisted(moved))
        assertTrue(temporary.startsWith("Linked 1 games · 0 invalid or unreadable · 0 duplicates"))
        assertTrue(temporary.contains("Temporary access only"))
        val before = GameLibrary(context).games().single { it.id == game.id }
        assertEquals(firstFile.toString(), before.uri)

        permission(moved, "grant")
        permission(original, "revoke")
        assertFalse(readable(firstFile))
        assertFalse(persisted(original))
        val reopened = GameLibrary(context)
        assertTrue(reopened.readGame(firstFile, game.id).isFailure)
        assertTrue(runCatching { runBlocking { reopened.scan(original) } }.isFailure)
        assertEquals(before, reopened.games().single { it.id == game.id })
        assertEquals("Linked 1 games · 0 invalid or unreadable · 0 duplicates", runBlocking { reopened.scan(moved) })
        assertTrue(persisted(moved))
        val fresh = GameLibrary(context)
        val relinked = fresh.games().single { it.id == game.id }
        assertEquals(before.copy(uri = newFile.toString(), name = "relinked"), relinked)
        assertTrue(relinked.favorite)
        assertEquals(4200L, relinked.playedMillis)
        assertEquals(game.id, fresh.readGame(newFile, game.id).getOrThrow().sha256)
        assertArrayEquals(progress, CartridgeSaveStore(dir).read(identity))
    } finally {
        try {
            permission(original, "revoke")
        } finally {
            permission(moved, "revoke")
        }
    }
}

private fun checkPlaytime(context: Context, id: String) = runBlocking {
    withContext(Dispatchers.Main.immediate) {
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry(this)
        }
        val library = GameLibrary(context)
        var now = 0L
        val readings = Channel<Long>(Channel.UNLIMITED)
        val tracking = launch {
            library.trackPlaytime(id, owner.lifecycle) {
                val value = now
                readings.trySend(value)
                value
            }
        }
        suspend fun advance(state: Lifecycle.State) {
            owner.lifecycle.currentState = state
            assertEquals(now, withTimeout(5_000) { readings.receive() })
            yield() // Finish the main-thread preference write using the sampled time.
        }
        advance(Lifecycle.State.RESUMED)
        now += 1200
        advance(Lifecycle.State.CREATED)
        assertEquals(1200L, library.games().single { it.id == id }.playedMillis)
        now += 3_600_000
        advance(Lifecycle.State.RESUMED)
        now += 3000
        advance(Lifecycle.State.DESTROYED)
        withTimeout(5_000) { tracking.join() }
        assertEquals(4200L, GameLibrary(context).games().single { it.id == id }.playedMillis)
    }
}
