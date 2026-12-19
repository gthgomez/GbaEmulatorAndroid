package com.gba.emulator.shell

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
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

    private fun manual(savedAt: Long, slot: StateSlot = StateSlot.One, game: String = sha, revision: String = engine) =
        StateArchive.encode(slot, game, rom, revision, raw, image = image, savedAt = savedAt)

    @Test fun competingSlotWritesKeepOnlyTheWinnerAndConfirmedPreviousCopy() {
        val pool = Executors.newFixedThreadPool(2)
        try {
            for (slot in listOf(StateSlot.One, StateSlot.Two, StateSlot.Three, StateSlot.Resume)) {
                fun snapshot(time: Long) = if (slot.manual) manual(time, slot) else
                    StateArchive.encode(slot, sha, rom, engine, raw, battery, image, time)
                val first = snapshot(1)
                val expected = SaveRepository.sha256Hex(first)
                SlotStore(temporary.root).write(sha, engine, slot, first, null)
                val start = CyclicBarrier(2)
                val results = listOf(snapshot(2), snapshot(3)).map { candidate ->
                    pool.submit<ByteArray?> {
                        val session = SlotStore(temporary.root)
                        start.await(10, TimeUnit.SECONDS)
                        try {
                            session.write(sha, engine, slot, candidate, expected)
                            candidate
                        } catch (error: IOException) {
                            assertTrue(error.message.orEmpty().contains("Slot changed"))
                            null
                        }
                    }
                }
                val winner = results.mapNotNull { it.get(15, TimeUnit.SECONDS) }.single()
                val reopened = SlotStore(temporary.root)
                assertArrayEquals(winner, reopened.read(sha, engine, slot))
                val previous = temporary.root.resolve("snapshots/$sha/$engine/${slot.name}.previous")
                assertArrayEquals(first, previous.readBytes())
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun manualRecoveryRequiresConfirmationAndRetainsDamagedAndPreviousFiles() {
        val store = SlotStore(temporary.root)
        val target = temporary.root.resolve("snapshots/$sha/$engine/One")
        val previous = target.resolveSibling("One.previous")
        val initial = manual(123)
        val later = manual(456)
        store.write(sha, engine, StateSlot.One, initial, null)
        store.write(sha, engine, StateSlot.One, later, SaveRepository.sha256Hex(initial))
        assertThrows(IOException::class.java) { store.recovery(sha, engine, StateSlot.One) }
        val corrupt = later.clone().apply { this[lastIndex]++ }
        target.writeBytes(corrupt)
        val selection = store.recovery(sha, engine, StateSlot.One)!!
        assertEquals(123L, selection.preview.savedAt)
        assertArrayEquals(image, selection.preview.image)
        // Preview and cancellation have no side effects. A normal save cannot
        // rotate a damaged primary over the good backup, even with its digest.
        assertThrows(IOException::class.java) {
            store.write(sha, engine, StateSlot.One, later, selection.damagedGeneration)
        }
        assertArrayEquals(corrupt, target.readBytes())
        assertArrayEquals(initial, previous.readBytes())
        assertThrows(IOException::class.java) {
            store.recover(sha, engine, selection) { throw IOException("Native rejection") }
        }
        assertArrayEquals(corrupt, target.readBytes())
        store.recover(sha, engine, selection) { assertArrayEquals(initial, it) }
        assertArrayEquals(initial, target.readBytes())
        assertArrayEquals(initial, previous.readBytes())
        val retained = checkNotNull(target.parentFile).listFiles()!!.single { it.name.startsWith("One.damaged-") }
        assertArrayEquals(corrupt, retained.readBytes())
        assertThrows(IOException::class.java) { store.recover(sha, engine, selection) { fail() } }
    }

    @Test fun staleOrForeignManualRecoveryNeverTouchesThePrimary() {
        val store = SlotStore(temporary.root)
        val target = temporary.root.resolve("snapshots/$sha/$engine/One")
        val previous = target.resolveSibling("One.previous")
        val initial = manual(123)
        store.write(sha, engine, StateSlot.One, initial, null)
        previous.writeBytes(initial)
        target.writeBytes(byteArrayOf(1))
        val selection = store.recovery(sha, engine, StateSlot.One)!!
        for (foreign in listOf(
            manual(123, StateSlot.Two), manual(123, game = "0".repeat(64)),
            manual(123, revision = "b".repeat(40)), manual(789), byteArrayOf(2),
        )) {
            previous.writeBytes(foreign)
            assertThrows(IOException::class.java) { store.recover(sha, engine, selection) { fail() } }
            assertArrayEquals(byteArrayOf(1), target.readBytes())
            assertArrayEquals(foreign, previous.readBytes())
        }
        previous.writeBytes(initial)
        for (changed in listOf(byteArrayOf(3), manual(789))) {
            target.writeBytes(changed)
            assertThrows(IOException::class.java) { store.recover(sha, engine, selection) { fail() } }
            assertArrayEquals(changed, target.readBytes())
        }
        assertThrows(IllegalArgumentException::class.java) { store.recovery(sha, engine, StateSlot.Resume) }
        assertThrows(IllegalArgumentException::class.java) { store.recovery(sha, engine, StateSlot.Transfer) }
    }

    @Test fun missingAndOversizedManualPrimariesAreRecoverable() {
        val store = SlotStore(temporary.root)
        val target = temporary.root.resolve("snapshots/$sha/$engine/One")
        val first = manual(1)
        store.write(sha, engine, StateSlot.One, first, null)
        store.write(sha, engine, StateSlot.One, manual(2), SaveRepository.sha256Hex(first))
        assertTrue(target.delete())
        val missing = store.recovery(sha, engine, StateSlot.One)!!
        assertNull(missing.damagedGeneration)
        store.recover(sha, engine, missing) { assertArrayEquals(first, it) }
        assertArrayEquals(first, target.readBytes())
        val oversized = ByteArray(StateArchive.MAX_BYTES + 1) { 12 }
        target.writeBytes(oversized)
        val damaged = store.recovery(sha, engine, StateSlot.One)!!
        store.recover(sha, engine, damaged) { assertArrayEquals(first, it) }
        assertArrayEquals(first, target.readBytes())
        assertArrayEquals(oversized, checkNotNull(target.parentFile).listFiles()!!.single { it.name.contains(".damaged-") }.readBytes())
    }

    @Test fun interruptedDamageCopyAndFailedRepairLeaveOneVerifiedCopyOnRetry() {
        val original = manual(1)
        val damaged = byteArrayOf(1, 2, 3)
        val base = SlotStore(temporary.root)
        base.write(sha, engine, StateSlot.One, original, null)
        base.write(sha, engine, StateSlot.One, manual(2), SaveRepository.sha256Hex(original))
        val dir = temporary.root.resolve("snapshots/$sha/$engine")
        val target = dir.resolve("One")
        target.writeBytes(damaged)
        val proposed = base.recovery(sha, engine, StateSlot.One)!!
        val copyFailure = SlotStore(temporary.root, copyDamage = { _, output ->
            output.write(1)
            throw IOException("ENOSPC")
        })
        assertThrows(IOException::class.java) { copyFailure.recover(sha, engine, proposed) {} }
        val truncated = SlotStore(temporary.root, copyDamage = { _, output -> output.write(1) })
        assertThrows(IOException::class.java) { truncated.recover(sha, engine, proposed) {} }
        assertEquals(setOf("One", "One.previous"), dir.list()!!.toSet())
        var copies = 0
        val replaceFailure = SlotStore(temporary.root, copyDamage = { file, output ->
            copies++
            output.write(Files.readAllBytes(file))
        }, replaceRecovered = { _, _ -> throw IOException("ENOSPC") })
        repeat(3) { assertThrows(IOException::class.java) { replaceFailure.recover(sha, engine, proposed) {} } }
        assertEquals(1, copies)
        val retained = dir.resolve("One.damaged-${SaveRepository.sha256Hex(damaged)}.copy")
        assertArrayEquals(damaged, retained.readBytes())
        assertArrayEquals(damaged, target.readBytes())
        assertArrayEquals(original, dir.resolve("One.previous").readBytes())
        retained.writeBytes(byteArrayOf(7))
        base.recover(sha, engine, proposed) {}
        assertArrayEquals(damaged, retained.readBytes())
        assertArrayEquals(original, target.readBytes())
        assertEquals(3, dir.list()!!.size)
    }

    @Test fun nativeRejectionIsDifferentFromInconclusiveVerification() {
        val store = SlotStore(temporary.root)
        val first = manual(1)
        val second = manual(2)
        store.write(sha, engine, StateSlot.One, first, null)
        store.write(sha, engine, StateSlot.One, second, SaveRepository.sha256Hex(first))
        assertThrows(IOException::class.java) {
            store.recovery(sha, engine, StateSlot.One) { throw IOException("Worker unavailable") }
        }
        val recovery = store.recovery(sha, engine, StateSlot.One) { throw SnapshotRejected("Invalid hash") }!!
        assertThrows(IOException::class.java) {
            store.recover(sha, engine, recovery) { throw IOException("Worker unavailable") }
        }
        assertThrows(IOException::class.java) {
            store.recover(sha, engine, recovery) { /* now valid */ }
        }
        assertArrayEquals(second, store.read(sha, engine, StateSlot.One))
        store.recover(sha, engine, recovery) {
            if (it.contentEquals(second)) throw SnapshotRejected("Invalid hash")
            assertArrayEquals(first, it)
        }
        assertArrayEquals(first, store.read(sha, engine, StateSlot.One))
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

            // A retry after rotation must preserve the first upgrade copy.
            val reopened = CartridgeSaveStore(temporary.root)
            assertArrayEquals(recovered, reopened.readForEngine(id, engine))
            val originalBytes = Files.readAllBytes(original.path)
            val preUpgrade = CartridgeSaveFile.decode(id, originalBytes)
            assertArrayEquals(ByteArray(id.sizeBytes) { 1 }, preUpgrade)
            assertThrows(IOException::class.java) { reopened.replaceFromRecovery(id, preUpgrade) }
            assertArrayEquals(recovered, reopened.read(id))
            primary.writeBytes(byteArrayOf(2))
            reopened.replaceFromRecovery(id, preUpgrade)
            assertArrayEquals(preUpgrade, CartridgeSaveStore(temporary.root).readForEngine(id, engine))
            assertArrayEquals(originalBytes, Files.readAllBytes(original.path))
            assertArrayEquals(recovered, CartridgeSaveFile.decode(id, Files.readAllBytes(backup.path)))
        }
    }
}
