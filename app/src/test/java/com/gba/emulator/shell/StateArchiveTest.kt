package com.gba.emulator.shell

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StateArchiveTest {
    @get:Rule val temporary = TemporaryFolder()
    private val engine = "a".repeat(40)
    private val rom = SyntheticRom.buildPersistenceTestRom()
    private val sha = SaveRepository.sha256Hex(rom)
    private val raw = ByteArray(StateArchive.ROM_OFFSET + rom.size + 32).also {
        ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(0x53534247).putInt(10).putInt(StateArchive.ROM_OFFSET - 4, rom.size)
        rom.copyInto(it, StateArchive.ROM_OFFSET)
    }
    private val battery = byteArrayOf(1)
    private val image = ShortArray(240 * 160) { it.toShort() }
    private val archive = StateArchive.encode(StateSlot.Resume, sha, rom, engine, raw, battery, image, 123)

    @Test fun snapshotRoundTripsAndRejectsStaleProgressOrWrongIdentity() {
        val preview = StateArchive.preview(archive, StateSlot.Resume, sha, engine, battery)
        assertEquals(123L, preview.savedAt)
        assertEquals(10, preview.schema)
        assertArrayEquals(image, preview.image)
        assertArrayEquals(raw, StateArchive.decode(archive, StateSlot.Resume, sha, engine, rom, battery))
        assertThrows(IOException::class.java) { StateArchive.preview(archive, StateSlot.One, sha, engine, battery) }
        assertThrows(IOException::class.java) { StateArchive.preview(archive, StateSlot.Resume, "b".repeat(64), engine, battery) }
        assertThrows(IOException::class.java) { StateArchive.preview(archive, StateSlot.Resume, sha, "b".repeat(40), battery) }
        assertThrows(IOException::class.java) { StateArchive.preview(archive, StateSlot.Resume, sha, engine, byteArrayOf(2)) }
        for (index in listOf(0, 15, 7000, archive.lastIndex)) {
            val corrupt = archive.clone().apply { this[index]++ }
            assertThrows(IOException::class.java) { StateArchive.preview(corrupt, StateSlot.Resume, sha, engine, battery) }
        }
        assertThrows(IOException::class.java) {
            StateArchive.encode(StateSlot.Transfer, sha, rom, engine, raw.clone().apply { this[StateArchive.ROM_OFFSET]++ })
        }
    }

    @Test fun slotReplacementRejectsStalePreviewAndInterruptedWrite() {
        val store = SlotStore(temporary.root)
        store.write(sha, engine, StateSlot.Resume, archive, null)
        val other = StateArchive.encode(StateSlot.Resume, sha, rom, engine, raw, battery, image, 124)
        assertThrows(IOException::class.java) { store.write(sha, engine, StateSlot.Resume, other, null) }
        val directory = temporary.root.resolve("snapshots/$sha/$engine")
        directory.resolve(".save-interrupted.pending").writeBytes(other.copyOf(100))
        assertArrayEquals(archive, store.read(sha, engine, StateSlot.Resume))
        assertNull(store.read(sha, engine, StateSlot.Two))
        store.write(sha, engine, StateSlot.Resume, other, SaveRepository.sha256Hex(archive))
        assertArrayEquals(other, store.read(sha, engine, StateSlot.Resume))
        assertArrayEquals(archive, directory.resolve("Resume.previous").readBytes())
    }

    @Test fun rewindBranchKeepsOlderPointsAndRejectsSlowCapture() {
        val history = RewindHistory()
        history.configure(true)
        repeat(15) { history.record(byteArrayOf(it.toByte()), 1) }
        assertEquals(12, history.count)
        assertThrows(IOException::class.java) { history.restore(5) { throw IOException() } }
        assertEquals(12, history.count)
        history.restore(5) { assertEquals(10, it.single().toInt()) }
        assertEquals(7, history.count)
        history.record(byteArrayOf(99), 1)
        history.restore(1) { assertEquals(99, it.single().toInt()) }
        history.restore(1) { assertEquals(9, it.single().toInt()) }
        history.record(byteArrayOf(), 20_000_001)
        assertFalse(history.enabled)
        assertEquals(0, history.count)
        assertNotNull(history.warning)
        history.configure(true)
        repeat(10) { history.record(ByteArray(1024 * 1024), 1) }
        assertEquals(8, history.count)
    }

    @Test fun fullStorageAndSilentShortWritePreservePrimary() {
        val primary = temporary.root.toPath().resolve("disposable")
        writeAtomic(primary, battery)
        assertThrows(IOException::class.java) {
            writeAtomic(primary, archive) { output, data ->
                output.write(data, 0, 256)
                throw IOException("ENOSPC")
            }
        }
        assertArrayEquals(battery, Files.readAllBytes(primary))
        assertThrows(IOException::class.java) {
            writeAtomic(primary, archive) { output, data -> output.write(data, 0, 256) }
        }
        assertArrayEquals(battery, Files.readAllBytes(primary))
        assertEquals(listOf("disposable"), temporary.root.list()!!.toList())
    }

    @Test fun damagedUpgradeCopyOversizedPrimaryAndStaleFilesRemainRecoverable() {
        val store = CartridgeSaveStore(temporary.root)
        val id = CartridgeSaveIdentity(sha, CartridgeMetadata.SaveType.Eeprom512)
        val original = ByteArray(id.sizeBytes) { 42 }
        store.write(id, original, null)
        store.readForEngine(id, engine)
        val catalog = SaveRecoveryCatalog(temporary.root)
        Files.write(catalog.list(sha).single().path, byteArrayOf(1))
        assertArrayEquals(original, store.readForEngine(id, engine))
        assertTrue(catalog.list(sha).any { "damaged" in it.id && it.size == 1L })
        val stale = catalog.directory(sha, "Cartridge", "automatic").resolve("auto-interrupted")
        Files.createDirectories(stale)
        Files.write(stale.resolve(".save-1.pending"), byteArrayOf(1))
        Files.setLastModifiedTime(stale, java.nio.file.attribute.FileTime.fromMillis(0))
        repeat(7) { store.write(id, original, original) }
        assertFalse(Files.exists(stale))
        val oversized = ByteArray(CartridgeSaveFile.MAX_BYTES + 1) { 5 }
        temporary.root.resolve("cartridge-saves/$sha.gbsv").writeBytes(oversized)
        store.replaceFromRecovery(id, original)
        assertArrayEquals(original, store.read(id))
        assertTrue(catalog.list(sha).any { Files.readAllBytes(it.path).contentEquals(oversized) })
        store.retainPrevious(id, original)
        store.retainPrevious(id, original)
        assertEquals(1, catalog.list(sha).count { "session" in it.id })
    }

    @Test fun upgradeRetryAndRotationPreserveProgressAcrossAllMedia() {
        for (type in CartridgeMetadata.SaveType.entries.filter { it.nativeCode in 1..5 }) {
            val id = CartridgeSaveIdentity(type.nativeCode.toString().repeat(64), type)
            val store = CartridgeSaveStore(temporary.root)
            val catalog = SaveRecoveryCatalog(temporary.root)
            var previous = ByteArray(id.sizeBytes) { 1 }
            store.write(id, previous, null)
            val blocked = catalog.directory(id.romSha256, "Cartridge", "upgrade")
            Files.createDirectories(blocked.parent)
            Files.createFile(blocked)
            assertThrows(IOException::class.java) { store.readForEngine(id, engine) }
            assertArrayEquals(previous, store.read(id))
            Files.delete(blocked)
            assertArrayEquals(previous, store.readForEngine(id, engine))
            repeat(8) { i ->
                val next = ByteArray(id.sizeBytes) { (i + 2).toByte() }
                store.write(id, next, previous)
                previous = next
            }
            assertArrayEquals(previous, store.readForEngine(id, engine))
            val copies = catalog.list(id.romSha256)
            assertEquals(6, copies.size)
            val original = copies.single { "upgrade" in it.id }
            assertArrayEquals(ByteArray(id.sizeBytes) { 1 }, CartridgeSaveFile.decode(id, Files.readAllBytes(original.path)))
            val primary = temporary.root.resolve("cartridge-saves/${id.romSha256}.gbsv")
            primary.writeBytes(byteArrayOf(1))
            assertThrows(IOException::class.java) { store.read(id) }
            val backup = copies.first { "automatic" in it.id }
            val recovered = CartridgeSaveFile.decode(id, Files.readAllBytes(backup.path))
            store.replaceFromRecovery(id, recovered)
            assertArrayEquals(recovered, store.read(id))
            assertTrue(Files.isRegularFile(backup.path))
        }
    }
}
