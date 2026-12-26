package com.gba.emulator.shell

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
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

    @Test
    fun sameSizeDamagedWriteNeverReplacesOriginal() {
        val primary = temporary.root.toPath().resolve("primary")
        writeAtomic(primary, original)
        assertThrows(IOException::class.java) {
            writeAtomic(primary, replacement) { out, bytes -> out.write(bytes.reversedArray()) }
        }
        assertArrayEquals(original, Files.readAllBytes(primary))
    }

    @Test
    fun kernelStorageFailureAfterPartialWritePreservesPrimary() {
        val full = File("/dev/full")
        org.junit.Assume.assumeTrue("Requires the Linux ENOSPC device", full.exists() && !full.isFile)
        val primary = temporary.root.toPath().resolve("primary")
        writeAtomic(primary, original)
        val failure = assertThrows(IOException::class.java) {
            writeAtomic(primary, replacement) { out, _ ->
                out.write(1)
                FileOutputStream(full).use { it.write(2) }
            }
        }
        assertTrue(failure.message.orEmpty().contains("No space left on device"))
        assertArrayEquals(original, Files.readAllBytes(primary))
        assertEquals(listOf("primary"), temporary.root.list()!!.toList())
    }

    @Test
    fun retryAfterAlreadyPublishedCartridgeDoesNotRotateAgain() {
        val identity = CartridgeSaveIdentity("a".repeat(64), CartridgeMetadata.SaveType.Eeprom512)
        val store = CartridgeSaveStore(temporary.root)
        val catalog = SaveRecoveryCatalog(temporary.root)
        val initial = ByteArray(identity.sizeBytes) { 1 }
        val confirmed = ByteArray(identity.sizeBytes) { 2 }
        store.write(identity, initial, null)
        store.write(identity, initial, null)
        assertTrue(catalog.list(identity.romSha256).isEmpty())
        store.write(identity, confirmed, initial)
        val before = catalog.list(identity.romSha256)
        store.write(identity, confirmed, initial)
        assertEquals(before, catalog.list(identity.romSha256))
        assertThrows(IOException::class.java) { store.write(identity, initial, initial) }
        assertArrayEquals(confirmed, store.read(identity))
    }

    @Test
    fun deletedGenerationCannotBeRecreatedByStaleWriter() {
        val identity = CartridgeSaveIdentity("a".repeat(64), CartridgeMetadata.SaveType.Eeprom512)
        val store = CartridgeSaveStore(temporary.root)
        val old = ByteArray(identity.sizeBytes) { 1 }
        val next = ByteArray(identity.sizeBytes) { 2 }
        store.write(identity, old, null)
        val file = temporary.root.resolve("cartridge-saves/${identity.romSha256}.gbsv")
        Files.move(file.toPath(), temporary.root.resolve("retained").toPath())
        assertThrows(IOException::class.java) { store.write(identity, next, old) }
        assertThrows(IOException::class.java) { store.write(identity, old, old) }
        assertThrows(IOException::class.java) {
            store.withRestoreBackup(identity, old, old) { error("Deleted save allowed restore") }
        }
        assertTrue(!file.exists())
        store.replaceFromRecovery(identity, old)
        assertArrayEquals(old, store.read(identity))
    }

    @Test
    fun replayedProgressReturnsToFrontOfBackupRotation() {
        val id = CartridgeSaveIdentity("a".repeat(64), CartridgeMetadata.SaveType.Eeprom512)
        val store = CartridgeSaveStore(temporary.root)
        val catalog = SaveRecoveryCatalog(temporary.root)
        fun data(value: Int) = ByteArray(id.sizeBytes) { value.toByte() }
        fun backups() = catalog.list(id.romSha256).associateBy {
            CartridgeSaveFile.decode(id, Files.readAllBytes(it.path)).first().toInt()
        }
        store.write(id, data(0), null)
        for (i in 1..4) store.write(id, data(i), data(i - 1))
        // Returning to an earlier point can reproduce a payload byte for byte.
        store.write(id, data(0), data(4))
        backups().forEach { (value, copy) ->
            val time = java.nio.file.attribute.FileTime.fromMillis(1000L * (value + 1))
            Files.setLastModifiedTime(copy.path, time)
            Files.setLastModifiedTime(copy.path.parent, time)
        }
        store.write(id, data(5), data(0))
        val latest = catalog.list(id.romSha256).first()
        assertArrayEquals(data(0), CartridgeSaveFile.decode(id, Files.readAllBytes(latest.path)))
        store.write(id, data(6), data(5))
        assertEquals(setOf(0, 2, 3, 4, 5), backups().keys)
        val retained = backups().getValue(0).path
        temporary.root.resolve("cartridge-saves/${id.romSha256}.gbsv").writeBytes(byteArrayOf(1))
        store.replaceFromRecovery(id, CartridgeSaveFile.decode(id, Files.readAllBytes(retained)))
        assertArrayEquals(data(0), store.read(id))
        assertTrue(Files.isRegularFile(retained))
    }

    @Test
    fun failedPrimaryRetriesDoNotPruneSuccessfulGenerations() {
        val identity = CartridgeSaveIdentity("a".repeat(64), CartridgeMetadata.SaveType.Eeprom512)
        val store = CartridgeSaveStore(temporary.root)
        val catalog = SaveRecoveryCatalog(temporary.root)
        var previous: ByteArray? = null
        repeat(6) { i ->
            val next = ByteArray(identity.sizeBytes) { i.toByte() }
            store.write(identity, next, previous)
            previous = next
        }
        val old = catalog.list(identity.romSha256)
        assertEquals(5, old.size)
        val data = CartridgeSaveFile.encode(identity, checkNotNull(previous))
        repeat(10) {
            // A process dies after publishing the backup, before the primary.
            catalog.beforeWrite(identity, data)
        }
        assertEquals(6, catalog.list(identity.romSha256).size)
        old.forEach { assertTrue(Files.isRegularFile(it.path)) }
        assertArrayEquals(previous, store.read(identity))
        store.write(identity, ByteArray(identity.sizeBytes) { 8 }, previous)
        assertEquals(5, catalog.list(identity.romSha256).size)
    }

    @Test
    fun killingCompetingWriterReleasesLockAndKeepsConfirmedProgress() {
        val identity = CartridgeSaveIdentity("a".repeat(64), CartridgeMetadata.SaveType.Eeprom512)
        val store = CartridgeSaveStore(temporary.root)
        val first = ByteArray(identity.sizeBytes) { 1 }
        val second = ByteArray(identity.sizeBytes) { 2 }
        store.write(identity, first, null)
        // Gradle's worker JVM uses a separate classloader. Locate just the child
        // class, production classes, Android stubs and Kotlin runtime.
        val classpath = listOf(InterruptedWriter::class.java, CartridgeSaveStore::class.java,
            android.system.ErrnoException::class.java, Unit::class.java).map {
                File(checkNotNull(it.protectionDomain).codeSource.location.toURI())
            }.distinct().joinToString(File.pathSeparator)
        val child = ProcessBuilder(
            File(System.getProperty("java.home"), "bin/java").path, "-cp", classpath,
            InterruptedWriter::class.java.name, temporary.root.absolutePath, identity.romSha256,
        ).inheritIO().start()
        try {
            val marker = temporary.root.resolve("ready")
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
            while (!marker.exists() && child.isAlive && System.nanoTime() < deadline) Thread.sleep(10)
            assertTrue("Writer never reached the interrupted publication point", marker.exists())
            val busy = assertThrows(IOException::class.java) { store.write(identity, second, first) }
            assertTrue(busy.message.orEmpty().contains("Save already in progress"))
            assertArrayEquals(first, store.read(identity))
        } finally {
            child.destroyForcibly()
            assertTrue(child.waitFor(10, TimeUnit.SECONDS))
        }
        val dir = temporary.root.resolve("cartridge-saves")
        assertEquals(1, dir.listFiles()!!.count { it.name.endsWith(".pending") })
        val reopened = CartridgeSaveStore(temporary.root)
        assertArrayEquals(first, reopened.read(identity))
        reopened.write(identity, second, first)
        assertArrayEquals(second, reopened.read(identity))
        assertEquals(0, dir.listFiles()!!.count { it.name.endsWith(".pending") })
        val copy = SaveRecoveryCatalog(temporary.root).list(identity.romSha256).single()
        assertArrayEquals(first, CartridgeSaveFile.decode(identity, Files.readAllBytes(copy.path)))
    }
}

internal object InterruptedWriter {
    @JvmStatic fun main(args: Array<String>) {
        val root = File(args[0])
        val directory = root.toPath().resolve("cartridge-saves")
        withSaveLock(directory) {
            writeAtomic(directory.resolve("${args[1]}.gbsv"), ByteArray(256)) { out, _ ->
                out.write(123)
                out.fd.sync()
                check(root.resolve("ready").createNewFile())
                Thread.sleep(30_000)
                error("Parent did not terminate the writer")
            }
        }
    }
}
