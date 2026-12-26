package com.gba.emulator.shell.ui

import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.gba.emulator.shell.CartridgeMetadata
import com.gba.emulator.shell.CartridgeSaveIdentity
import com.gba.emulator.shell.CartridgeSaveStore
import com.gba.emulator.shell.SyntheticRom
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class LibraryDocumentTest {
    @Test fun libraryRelinksByContentAndPreservesGamePreferences() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val prefix = UUID.randomUUID().toString()
        val prefs = mutableSetOf<String>()
        val dir = File(app.cacheDir, prefix)
        val context = object : ContextWrapper(app) {
            override fun getFilesDir() = dir
            override fun getSharedPreferences(name: String, mode: Int) =
                app.getSharedPreferences("$prefix-$name".also { prefs.add(it) }, mode)
        }
        val resolver = app.contentResolver
        val downloads = mutableListOf<Uri>()
        fun create(bytes: ByteArray): Uri {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "$prefix-${downloads.size}.gba")
                put(MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream")
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            }
            val uri = checkNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values))
            downloads += uri
            checkNotNull(resolver.openOutputStream(uri)).use { it.write(bytes) }
            return uri
        }
        try {
            val shelf = GameLibrary(context)
            val bytes = SyntheticRom.buildPersistenceTestRomWithValidHeader()
            val original = create(bytes)
            val game = shelf.readGame(original, null).getOrThrow()
            val id = game.sha256
            val identity = CartridgeSaveIdentity(id, CartridgeMetadata.SaveType.Sram32k)
            val progress = ByteArray(identity.sizeBytes) { (it % 251).toByte() }
            CartridgeSaveStore(dir).write(identity, progress, null)
            shelf.rememberGame(game, original)
            shelf.favorite(shelf.games().single())
            shelf.played(id, 1200)
            // This document URI has no persistable SAF grant. A missing
            // grant must fail without removing the library entry or its metadata.
            val ungranted = Uri.parse("content://com.android.externalstorage.documents/document/$prefix")
            assertFalse(shelf.retain(ungranted))
            assertTrue(shelf.readGame(ungranted, id).isFailure)
            resolver.delete(original, null, null)
            assertTrue(shelf.readGame(original, id).isFailure)
            assertTrue(shelf.readGame(create(byteArrayOf(1, 2)), null).isFailure)
            val changed = create(bytes.clone().apply { this[lastIndex]++ })
            assertNotEquals(id, shelf.readGame(changed, null).getOrThrow().sha256)
            assertTrue(shelf.readGame(changed, id).isFailure)
            assertEquals(original.toString(), shelf.games().single().uri)
            val moved = create(bytes)
            assertEquals(id, shelf.readGame(moved, id).getOrThrow().sha256)
            val duplicate = create(bytes)
            val outcome = runBlocking {
                shelf.indexDocuments(listOf(original, moved, ungranted, duplicate), retained = false)
            }
            assertTrue(outcome.startsWith("Linked 1 games · 2 invalid or unreadable · 1 duplicates"))
            assertTrue(outcome.contains("Temporary access only"))
            assertTrue(runBlocking { shelf.indexDocuments(emptyList(), true) }.startsWith("Linked 0 games"))
            val fresh = GameLibrary(context)
            val relinked = fresh.games().single()
            assertEquals(moved.toString(), relinked.uri)
            assertArrayEquals(progress, CartridgeSaveStore(dir).read(identity.copy(romSha256 = relinked.id)))
            assertEquals(1200L, relinked.playedMillis)
            assertTrue(relinked.favorite)
            assertTrue(relinked.lastPlayed > 0L)

            val deck = context.getSharedPreferences("layout", Context.MODE_PRIVATE)
            val wide = TouchProfile(1.4f, 1f, 0f, 0.35f, Feedback.Off, false)
            val tall = TouchProfile(0.9f, 0f, 1f, 1f, Feedback.Firm)
            PlayPreferences(deck).apply {
                save(true, wide)
                save(false, tall)
            }
            assertEquals(wide, PlayPreferences(deck).profile(true))
            assertEquals(tall, PlayPreferences(deck).profile(false))
            PlayPreferences(deck).save(true, TouchProfile.defaults(true))
            assertEquals(TouchProfile.defaults(true), PlayPreferences(deck).profile(true))
            assertEquals(tall, PlayPreferences(deck).profile(false))
            deck.edit().putFloat("tall.opacity", Float.NaN).putFloat("tall.size", -1f).apply()
            assertEquals(tall.copy(size = 1f), PlayPreferences(deck).profile(false))

            val global = gameplayPreferences(context, null)
            global.edit().putString("playback_speed", "Two").apply()
            val settings = gameplayPreferences(context, id)
            assertEquals("Two", settings.getString("playback_speed", null))
            settings.edit().putString("playback_speed", "Three").putString("audio", "Mute").apply()
            assertEquals("Three", gameplayPreferences(context, id).getString("playback_speed", null))
            assertEquals("Mute", gameplayPreferences(context, id).getString("audio", null))
            resetGamePreferences(context, id)
            assertFalse(gameplayPreferences(context, id).contains("audio"))
            assertEquals("Two", gameplayPreferences(context, id).getString("playback_speed", null))
            assertEquals("Two", global.getString("playback_speed", null))

            assertNull(fresh.cover(id))
            val output = ByteArrayOutputStream()
            val image = Bitmap.createBitmap(512, 512, Bitmap.Config.ARGB_8888)
            assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, output))
            val coverSource = create(output.toByteArray())
            fresh.updateCover(id, coverSource)
            resolver.delete(coverSource, null, null)
            assertNotNull(GameLibrary(context).cover(id))
            // Both guards must leave the previous thumbnail intact. One image is
            // valid but too wide, the other starts with a valid PNG and exceeds 4 MiB.
            val tooWide = Bitmap.createBitmap(8193, 1, Bitmap.Config.ARGB_8888)
            val widePng = ByteArrayOutputStream()
            assertTrue(tooWide.compress(Bitmap.CompressFormat.PNG, 100, widePng))
            val wideUri = create(widePng.toByteArray())
            assertThrows(IllegalArgumentException::class.java) { fresh.updateCover(id, wideUri) }
            val largeUri = create(output.toByteArray().copyOf(4 * 1024 * 1024 + 1))
            assertThrows(java.io.IOException::class.java) { fresh.updateCover(id, largeUri) }
            assertTrue(checkNotNull(fresh.cover(id)).width in 1..192)
            assertTrue(runCatching { fresh.updateCover(id, moved) }.isFailure)
            assertNotNull(fresh.cover(id))
            fresh.updateCover(id, null)
            checkLibraryTreeGrants(context, dir)
            assertNull(fresh.cover(id))
        } finally {
            downloads.forEach { resolver.delete(it, null, null) }
            prefs.forEach { app.deleteSharedPreferences(it) }
            dir.deleteRecursively()
        }
    }
}
