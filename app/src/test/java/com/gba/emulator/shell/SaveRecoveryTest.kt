package com.gba.emulator.shell

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

class SaveRecoveryTest {
    @get:Rule val temporary = TemporaryFolder()

    private val original = byteArrayOf(1, 2, 3, 4)
    private val replacement = byteArrayOf(6, 7, 8)

    @Test
    fun deniedReadLeavesDocumentUnopenedForWrite() {
        val root = temporary.root.toPath()
        var writes = 0
        assertThrows(IOException::class.java) {
            writeRecoverableDocument(root, replacement, { throw IOException("read denied") }) { writes++ }
        }
        assertEquals(0, writes)
        assertEquals(0, temporary.root.listFiles()!!.size)
    }

    @Test
    fun unavailableRecoveryStorageLeavesProviderUntouched() {
        val root = temporary.newFile("unwritable-root").toPath()
        var writes = 0
        assertThrows(IOException::class.java) {
            writeRecoverableDocument(root, replacement, { original }) { writes++ }
        }
        assertEquals(0, writes)
    }

    @Test
    fun interruptedProviderWriteRollsBackAndRetainsBothPayloads() {
        val root = temporary.root.toPath()
        var bytes = original
        var writes = 0
        val failure = assertThrows(IOException::class.java) {
            writeRecoverableDocument(root, replacement, { bytes }) { data ->
                if (++writes == 1) {
                    bytes = data.copyOf(1)
                    throw IOException("short write")
                }
                bytes = data
            }
        }
        assertTrue(failure.message!!.contains("Previous document restored"))
        assertArrayEquals(original, bytes)
        val recovery = temporary.root.listFiles()!!.single()
        assertArrayEquals(original, recovery.resolve("previous").readBytes())
        assertArrayEquals(replacement, recovery.resolve("pending").readBytes())
    }

    @Test
    fun unavailableRollbackPreservesOriginalInRecoveryDirectory() {
        val romSha256 = "a".repeat(64)
        val root = SaveRecoveryCatalog(temporary.root).directory(romSha256, "Cartridge", "provider")
        var bytes = original
        val failure = assertThrows(IOException::class.java) {
            writeRecoverableDocument(root, replacement, { bytes }) {
                bytes = byteArrayOf()
                throw IOException("provider unavailable")
            }
        }
        assertTrue(failure.message!!.contains("Provider rollback failed"))
        val copies = SaveRecoveryCatalog(temporary.root).list(romSha256)
        assertEquals(2, copies.size)
        assertArrayEquals(original, Files.readAllBytes(copies.single { it.path.fileName.toString() == "previous" }.path))
        assertArrayEquals(replacement, Files.readAllBytes(copies.single { it.path.fileName.toString() == "pending" }.path))
        assertEquals(emptyList<SaveRecoveryCatalog.Copy>(), SaveRecoveryCatalog(temporary.root).list("b".repeat(64)))
    }

    @Test
    fun repeatedWritesUseUniqueBackupsAndVerifyReadback() {
        val root = temporary.root.toPath()
        var bytes = original
        val first = writeRecoverableDocument(root, replacement, { bytes }) { bytes = it }!!
        val second = writeRecoverableDocument(root, original, { bytes }) { bytes = it }!!
        assertNotEquals(first, second)
        assertArrayEquals(original, Files.readAllBytes(first))
        assertArrayEquals(replacement, Files.readAllBytes(second))

        val error = assertThrows(IOException::class.java) {
            writeRecoverableDocument(root, replacement, { bytes }) {}
        }
        assertTrue(error.message!!.contains("different bytes"))
    }

    @Test
    fun cartridgeBackupRejectsWrongRomWrongTypeAndCorruption() {
        val identity = CartridgeSaveIdentity("a".repeat(64), CartridgeMetadata.SaveType.Eeprom512)
        val payload = ByteArray(identity.sizeBytes) { it.toByte() }
        val encoded = CartridgeSaveFile.encode(identity, payload)
        assertArrayEquals(payload, CartridgeSaveFile.decode(identity, encoded))
        assertThrows(IOException::class.java) {
            CartridgeSaveFile.decode(identity.copy(romSha256 = "b".repeat(64)), encoded)
        }
        assertThrows(IOException::class.java) {
            CartridgeSaveFile.decode(identity.copy(type = CartridgeMetadata.SaveType.Flash64k), encoded)
        }
        assertThrows(IOException::class.java) { CartridgeSaveFile.decode(identity, encoded.copyOf(encoded.size - 1)) }
        encoded[encoded.lastIndex] = 0
        assertThrows(IOException::class.java) { CartridgeSaveFile.decode(identity, encoded) }
    }

    @Test
    fun privateCopiesReloadAndRemainSeparateForDistinctRoms() {
        val first = CartridgeSaveIdentity("a".repeat(64), CartridgeMetadata.SaveType.Eeprom512)
        val second = first.copy(romSha256 = "b".repeat(64))
        val one = ByteArray(first.sizeBytes) { 1 }
        val two = ByteArray(first.sizeBytes) { 2 }
        val store = CartridgeSaveStore(temporary.root)
        store.write(first, one, expectedPrevious = null)
        store.write(second, two, expectedPrevious = null)
        val reopened = CartridgeSaveStore(temporary.root)
        assertArrayEquals(one, reopened.read(first))
        assertArrayEquals(two, reopened.read(second))
        assertThrows(IOException::class.java) { reopened.write(first, two, expectedPrevious = two) }
        assertArrayEquals(one, reopened.read(first))
    }

    @Test
    fun concurrentSessionsCannotBothReplaceTheSamePreviousGeneration() {
        val identity = CartridgeSaveIdentity("a".repeat(64), CartridgeMetadata.SaveType.Eeprom512)
        val previous = ByteArray(identity.sizeBytes)
        CartridgeSaveStore(temporary.root).write(identity, previous, null)
        val start = CountDownLatch(1)
        val successes = AtomicInteger()
        val conflicts = AtomicInteger()
        val writers = (1..2).map { value ->
            Thread {
                val store = CartridgeSaveStore(temporary.root)
                start.await()
                try {
                    store.write(identity, ByteArray(identity.sizeBytes) { value.toByte() }, previous)
                    successes.incrementAndGet()
                } catch (_: IOException) {
                    conflicts.incrementAndGet()
                }
            }.apply { start() }
        }
        start.countDown()
        writers.forEach(Thread::join)
        assertEquals(1, successes.get())
        assertEquals(1, conflicts.get())
    }
}
