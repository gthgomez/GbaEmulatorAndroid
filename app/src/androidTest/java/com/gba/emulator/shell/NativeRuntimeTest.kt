package com.gba.emulator.shell

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import java.nio.file.Files

@RunWith(AndroidJUnit4::class)
class NativeRuntimeTest {
    @Test
    fun nativeIdentityAndFrameStepAreUsable() {
        val identity = GbaRuntimeBridge.nativeEngineIdentity()
        assertTrue(identity, identity.matches(Regex("[0-9a-f]{40} (locked|development(-dirty)?) lock=[0-9a-f]{40}")))
        if (identity.contains(" locked ")) assertEquals(identity.substringBefore(' '), identity.substringAfter("lock="))
        val runtime = RuntimeSelfTest.run()
        assertTrue(runtime.summary, runtime.passed)
        val persistence = PersistenceSelfTest.run()
        assertTrue(persistence.summary, persistence.passed)
        verifyRetiredKeypadCannotReleaseHeldButtons()
        verifyFrameClock()
        if (identity.contains(" development ")) verifyGuestSound()
    }

    private fun verifyGuestSound() = GbaRuntimeBridge.withHandle { handle ->
        // Only guest instructions program this pulse. No demo channel or Direct Sound.
        val bytes = SyntheticRom.buildPersistenceTestRom()
        val program = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        program.putInt(0xe3a00301u.toInt()) // mov r0, #0x04000000
        val writes = listOf(0x84 to 0x80, 0x80 to 0x0177, 0x82 to 2, 0x62 to 0xf080, 0x64 to 0x86e9)
        writes.forEachIndexed { index, (offset, value) ->
            val address = 0x60 + index * 4
            program.putInt(address, value)
            program.putInt(0xe59f1000u.toInt() or (address - program.position() - 8)) // ldr r1, literal
            program.putInt(0xe1c010b0u.toInt() or ((offset and 0xf0) shl 4) or (offset and 15)) // strh
        }
        program.putInt(0xe1a00000u.toInt()).putInt(0xeafffffdu.toInt())
        assertEquals(GbaRuntimeBridge.RuntimeStatus.Ok, GbaRuntimeBridge.loadRom(handle, bytes))
        fun sound(): ShortArray {
            val frame = GbaRuntimeBridge.stepFrame(handle, 2_000_000)
            assertTrue(frame.frameComplete && frame.hasFreshVideo)
            val pcm = GbaRuntimeBridge.drainAudioBatch(handle)
            assertTrue(pcm.size > 1000)
            var positive = false
            var negative = false
            for (i in pcm.indices step 2) {
                assertEquals(0, pcm[i].toInt())
                if (pcm[i + 1] > 0) positive = true
                if (pcm[i + 1] < 0) negative = true
            }
            assertTrue("Guest pulse was silent or constant", positive && negative)
            return pcm
        }
        sound()
        val state = checkNotNull(GbaRuntimeBridge.encodeSaveState(handle))
        val hash = GbaRuntimeBridge.sessionStateHash(handle)
        val next = sound()
        assertEquals(GbaRuntimeBridge.SaveStateDecodeStatus.Ok, GbaRuntimeBridge.loadSaveState(handle, state))
        assertEquals(hash, GbaRuntimeBridge.sessionStateHash(handle))
        assertArrayEquals(next, sound())
    }

    private fun verifyFrameClock() {
        // The split must not charge the first three instructions twice.
        fun replay(split: Boolean) = GbaRuntimeBridge.withHandle { handle ->
            val bytes = SyntheticRom.build12ByteTestRom()
            assertEquals(GbaRuntimeBridge.RuntimeStatus.Ok, GbaRuntimeBridge.loadRom(handle, bytes))
            assertEquals(GbaRuntimeBridge.RuntimeStatus.Ok, GbaRuntimeBridge.seedDemoEnvironment(handle))
            var cycles = 0L
            if (split) {
                val partial = GbaRuntimeBridge.stepFrame(handle, 3)
                assertFalse(partial.frameComplete)
                assertTrue(partial.schedulerCyclesDelta > 0)
                cycles += partial.schedulerCyclesDelta
            }
            repeat(24) { i ->
                val frame = GbaRuntimeBridge.stepFrame(handle, 2_000_000)
                assertTrue(frame.frameComplete)
                cycles += frame.schedulerCyclesDelta
                // This program has no DMA. A frame can end within one
                // instruction of its boundary, independent of previous overruns.
                assertTrue(cycles - (i + 1) * 280896L in 0L..31L)
            }
            cycles to GbaRuntimeBridge.sessionStateHash(handle)
        }
        assertEquals(replay(false), replay(true))
    }

    private fun verifyRetiredKeypadCannotReleaseHeldButtons() {
        val bytes = SyntheticRom.buildPersistenceTestRom()
        val cartridge = RomLoader.LoadedRom(bytes, "keypad.gba", "PERSISTTEST", bytes.size,
            RomValidator.validate(bytes).getOrThrow())
        val session = EmulatorSession()
        val pixels = ShortArray(GbaRuntimeBridge.FRAMEBUFFER_PIXELS)
        val audio = ShortArray(GbaRuntimeBridge.AUDIO_BATCH_CAPACITY)
        val previous = GameplayKeypad().apply { setAccepting(true) }
        val current = GameplayKeypad().apply { setAccepting(true) }
        try {
            assertEquals(GbaRuntimeBridge.RuntimeStatus.Ok, session.loadRom(cartridge))
            checkNotNull(session.stepGameplayFrame(previous, pixels, audio))
            current.setController(KeypadButtons.A)
            checkNotNull(session.stepGameplayFrame(current, pixels, audio))
            val held = checkNotNull(session.encodeSaveState()).bytes
            session.releaseGameplayKeypad(previous)
            assertNull(session.stepGameplayFrame(previous, pixels, audio))
            assertArrayEquals(held, checkNotNull(session.encodeSaveState()).bytes)
            session.releaseGameplayKeypad(current)
            assertTrue("The current owner's release must clear the native held key",
                !held.contentEquals(checkNotNull(session.encodeSaveState()).bytes))
        } finally {
            session.destroy().getOrThrow()
        }
    }

    @Test
    fun rejectsWrongRomStateWithoutChangingLiveSession() = GbaRuntimeBridge.withHandle { live ->
        verifyClockBootAndReplay(live)
        val rom = SyntheticRom.buildPersistenceTestRom()
        val other = rom.copyOf().also { it[it.lastIndex] = 0x52.toByte() }
        val foreignState = GbaRuntimeBridge.withHandle { scratch ->
            assertEquals(GbaRuntimeBridge.RuntimeStatus.Ok, GbaRuntimeBridge.loadRom(scratch, other))
            checkNotNull(GbaRuntimeBridge.encodeSaveState(scratch))
        }
        assertEquals(GbaRuntimeBridge.RuntimeStatus.Ok, GbaRuntimeBridge.loadRom(live, rom))
        val originalHash = GbaRuntimeBridge.sessionStateHash(live)
        assertEquals(GbaRuntimeBridge.SaveStateDecodeStatus.WrongRom,
            GbaRuntimeBridge.loadSaveState(live, foreignState))
        assertEquals(originalHash, GbaRuntimeBridge.sessionStateHash(live))
        assertEquals(GbaRuntimeBridge.SaveStateDecodeStatus.TooSmall,
            GbaRuntimeBridge.loadSaveState(live, byteArrayOf(1)))
        assertEquals(originalHash, GbaRuntimeBridge.sessionStateHash(live))
    }

    private fun verifyClockBootAndReplay(handle: Long) {
        val plain = SyntheticRom.buildPersistenceTestRom()
        val clock = plain + "SIIRTC_V001".toByteArray()
        val leapDay = java.time.LocalDateTime.of(2024, 2, 29, 12, 0)
        fun boot(rom: ByteArray, day: Long): Long {
            assertEquals(GbaRuntimeBridge.RuntimeStatus.Ok,
                GbaRuntimeBridge.loadGame(handle, rom, leapDay.plusDays(day)))
            return GbaRuntimeBridge.sessionStateHash(handle)
        }
        assertEquals(boot(plain, 0), boot(plain, 1))
        val first = boot(clock, 0)
        val snapshot = checkNotNull(GbaRuntimeBridge.encodeSaveState(handle))
        val later = boot(clock, 1)
        if (GbaRuntimeBridge.nativeSupportsRtcSeed()) {
            assertTrue("RTC cartridge must see the supplied launch day", first != later)
        } else {
            assertEquals("Legacy pins keep their deterministic startup", first, later)
        }
        assertEquals(GbaRuntimeBridge.SaveStateDecodeStatus.Ok,
            GbaRuntimeBridge.loadSaveState(handle, snapshot))
        assertEquals(first, GbaRuntimeBridge.sessionStateHash(handle))
        assertEquals(first, boot(clock, 0))
    }

    private fun verifySmallEeprom(store: CartridgeSaveStore) {
        val bytes = SyntheticRom.buildPersistenceTestRom()
        "EEPROM_V124".encodeToByteArray().copyInto(bytes, 0xC0)
        val rom = RomLoader.LoadedRom(bytes, "small.gba", "PERSISTTEST", bytes.size,
            RomValidator.validate(bytes).getOrThrow())
        val session = EmulatorSession(store)
        try {
            assertEquals(GbaRuntimeBridge.RuntimeStatus.Ok, session.loadRom(rom))
            assertEquals(CartridgeMetadata.SaveType.Eeprom8k, session.getCartridgeMetadata()?.saveType)
            val raw = ByteArray(512) { it.toByte() }
            val previous = checkNotNull(session.exportCartridgeSaveFile()).bytes
            assertThrows(IOException::class.java) { session.importCartridgeSaveFile(raw, true) }
            assertThrows(IOException::class.java) { session.importCartridgeSaveFile(raw, true, "0".repeat(64), true) }
            if (!GbaRuntimeBridge.nativeSupportsNarrowEeprom()) {
                assertThrows(IOException::class.java) { session.importCartridgeSaveFile(raw, true, rom.sha256, true) }
                assertArrayEquals(previous, checkNotNull(session.exportCartridgeSaveFile()).bytes)
                return
            }
            assertEquals(GbaRuntimeBridge.PersistenceStatus.Ok,
                session.importCartridgeSaveFile(raw, true, rom.sha256, true))
            val identity = CartridgeSaveIdentity(rom.sha256, CartridgeMetadata.SaveType.Eeprom8k)
            val padded = ByteArray(8192) { -1 }.also { raw.copyInto(it) }
            assertArrayEquals(padded, store.read(identity))
            padded[padded.lastIndex] = 0
            assertEquals(GbaRuntimeBridge.PersistenceStatus.Ok, session.importCartridgeSaveFile(padded, true))
            assertThrows(IOException::class.java) { session.importCartridgeSaveFile(raw, true, rom.sha256, true) }
            assertArrayEquals(padded, store.read(identity))
        } finally {
            session.destroy().getOrThrow()
        }
    }

    private fun verifyFlashEditions(store: CartridgeSaveStore) {
        // Identical header, filename and save protocol. Only the final byte differs.
        fun edition(value: Byte): RomLoader.LoadedRom {
            val bytes = SyntheticRom.buildPersistenceTestRom()
            "FLASH1M_V103 SIIRTC_V001".encodeToByteArray().copyInto(bytes, 0xC0)
            bytes[bytes.lastIndex] = value
            return RomLoader.LoadedRom(bytes, "same.gba", "PERSISTTEST", bytes.size,
                RomValidator.validate(bytes).getOrThrow())
        }
        val first = edition(1)
        val second = edition(2)
        val saved = mutableListOf<ByteArray>()
        val games = listOf(first, second)
        val session = EmulatorSession(store)
        try {
            games.forEachIndexed { index, rom ->
                assertEquals(GbaRuntimeBridge.RuntimeStatus.Ok, session.loadRom(rom))
                assertEquals(CartridgeMetadata.SaveType.Flash128k, session.getCartridgeMetadata()?.saveType)
                val payload = ByteArray(128 * 1024) { (it + index).toByte() }
                val identity = CartridgeSaveIdentity(rom.sha256, CartridgeMetadata.SaveType.Flash128k)
                val backup = CartridgeSaveFile.encode(identity, payload)
                assertEquals(GbaRuntimeBridge.PersistenceStatus.Ok,
                    session.importCartridgeSaveFile(backup, legacyRaw = false, expectedRomSha256 = rom.sha256))
                saved.add(backup)
                if (session.snapshotsAvailable()) {
                    val state = checkNotNull(session.encodeSaveState()).bytes
                    assertEquals(GbaRuntimeBridge.SaveStateDecodeStatus.Ok, session.loadSaveState(state))
                } else {
                    assertNull(session.encodeSaveState())
                }
            }
            assertThrows(IOException::class.java) { session.importCartridgeSaveFile(saved[0], legacyRaw = false) }
            assertArrayEquals(saved[1], session.exportCartridgeSaveFile()!!.bytes)
        } finally {
            session.destroy().getOrThrow()
        }
        val cold = EmulatorSession(store)
        try {
            games.forEachIndexed { index, rom ->
                assertEquals(GbaRuntimeBridge.RuntimeStatus.Ok, cold.loadRom(rom))
                assertArrayEquals(saved[index], cold.exportCartridgeSaveFile()!!.bytes)
            }
        } finally {
            cold.destroy().getOrThrow()
        }
    }

    @Test
    fun cartridgeSurvivesReloadSwitchAndNewNativeSession() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val fixtureDir = Files.createTempDirectory(context.cacheDir.toPath(), "save-fixture").toFile()
        val store = CartridgeSaveStore(fixtureDir)
        val rom = SyntheticRom.buildPersistenceTestRom()
        fun loadable(bytes: ByteArray) = RomLoader.LoadedRom(
            bytes, "same-display-name.gba", "PERSISTTEST", bytes.size,
            RomValidator.validate(bytes).getOrThrow(),
        )
        val first = loadable(rom)
        val other = loadable(rom.copyOf().also { it[it.lastIndex] = 0x42.toByte() })
        val save = ByteArray(32 * 1024) { 0x36.toByte() }
        val session = EmulatorSession(store)
        val reopened = EmulatorSession(store)
        try {
            verifyFlashEditions(store)
            verifySmallEeprom(store)
            assertEquals(GbaRuntimeBridge.RuntimeStatus.Ok, session.loadRom(first))
            assertEquals(GbaRuntimeBridge.RuntimeStatus.Ok, session.reloadLastRom())
            assertEquals(GbaRuntimeBridge.PersistenceStatus.Ok, session.importCartridgeSaveFile(save, legacyRaw = true))
            val encoded = checkNotNull(session.exportCartridgeSaveFile()).bytes
            assertEquals(GbaRuntimeBridge.RuntimeStatus.Ok, session.reloadLastRom())
            assertArrayEquals(encoded, session.exportCartridgeSaveFile()!!.bytes)
            val confirmed = fixtureDir.resolve("cartridge-saves/${first.sha256}.gbsv")
            val moved = fixtureDir.resolve("retained")
            Files.move(confirmed.toPath(), moved.toPath())
            assertThrows(IOException::class.java) {
                session.importCartridgeSaveFile(ByteArray(save.size) { 7 }, legacyRaw = true)
            }
            assertTrue(!confirmed.exists())
            assertArrayEquals(encoded, session.exportCartridgeSaveFile()!!.bytes)
            Files.move(moved.toPath(), confirmed.toPath())
            assertEquals(GbaRuntimeBridge.RuntimeStatus.Ok, session.loadRom(other))
            assertEquals(GbaRuntimeBridge.RuntimeStatus.Ok, reopened.loadRom(first))
            assertArrayEquals(encoded, reopened.exportCartridgeSaveFile()!!.bytes)
            val earlier = checkNotNull(reopened.encodeSaveState()).bytes
            reopened.saveSlot(first.sha256, StateSlot.One, null)
            val preview = reopened.timeline(first.sha256).previews.getValue(StateSlot.One).getOrThrow()!!
            assertEquals(GbaRuntimeBridge.FRAMEBUFFER_PIXELS, preview.image!!.size)
            assertThrows(IOException::class.java) { reopened.saveSlot(first.sha256, StateSlot.One, null) }
            assertThrows(IOException::class.java) { reopened.loadSlot(other.sha256, StateSlot.One, preview.generation) }
            val corrupted = earlier.clone().apply { this[lastIndex]++ }
            assertThrows(IOException::class.java) { reopened.loadSaveState(corrupted) }
            assertArrayEquals(earlier, reopened.encodeSaveState()!!.bytes)
            checkNotNull(reopened.stepGameplayFrame(ShortArray(GbaRuntimeBridge.FRAMEBUFFER_PIXELS),
                ShortArray(GbaRuntimeBridge.AUDIO_BATCH_CAPACITY)))
            val advanced = reopened.encodeSaveState()!!.bytes
            assertTrue(!earlier.contentEquals(advanced))
            // Lose the latest manual slot, then opt in to the backup.
            // The scratch native verifier must never alter the live game.
            reopened.saveSlot(first.sha256, StateSlot.One, preview.generation)
            val engine = GbaRuntimeBridge.nativeEngineIdentity().substringBefore(' ')
            val slot = fixtureDir.resolve("snapshots/${first.sha256}/$engine/One")
            val previous = slot.resolveSibling("One.previous")
            val valid = previous.readBytes()
            slot.writeBytes(byteArrayOf(1, 2, 3))
            val selected = reopened.timeline(first.sha256).recovery.getValue(StateSlot.One).getOrThrow()!!
            val badHash = StateArchive.decode(valid, StateSlot.One, first.sha256, engine, first.bytes, null)
            badHash[8]++
            previous.writeBytes(StateArchive.encode(StateSlot.One, first.sha256, first.bytes, engine, badHash))
            val rejected = reopened.timeline(first.sha256).recovery.getValue(StateSlot.One).getOrThrow()!!
            assertThrows(IOException::class.java) { reopened.recoverSlot(first.sha256, rejected) }
            assertArrayEquals(advanced, reopened.encodeSaveState()!!.bytes)
            assertArrayEquals(byteArrayOf(1, 2, 3), slot.readBytes())
            previous.writeBytes(valid)
            assertThrows(IOException::class.java) { reopened.recoverSlot(other.sha256, selected) }
            reopened.recoverSlot(first.sha256, selected)
            assertArrayEquals(valid, slot.readBytes())
            assertArrayEquals(valid, previous.readBytes())
            // A valid outer checksum can wrap an invalid machine hash.
            val nativeDamage = StateArchive.encode(StateSlot.One, first.sha256, first.bytes, engine, badHash)
            slot.writeBytes(nativeDamage)
            val timeline = reopened.timeline(first.sha256)
            assertTrue(timeline.previews.getValue(StateSlot.One).exceptionOrNull() is SnapshotRejected)
            val repair = timeline.recovery.getValue(StateSlot.One).getOrThrow()!!
            assertEquals(SaveRepository.sha256Hex(nativeDamage), repair.damagedGeneration)
            reopened.recoverSlot(first.sha256, repair)
            assertArrayEquals(valid, slot.readBytes())
            assertArrayEquals(valid, previous.readBytes())
            assertArrayEquals(nativeDamage, slot.resolveSibling("One.damaged-${repair.damagedGeneration}.copy").readBytes())
            assertArrayEquals(advanced, reopened.encodeSaveState()!!.bytes)
            assertArrayEquals(encoded, reopened.exportCartridgeSaveFile()!!.bytes)
            reopened.notifyEmulationPaused().getOrThrow()
            assertNull(reopened.pendingCheckpoint()) // Already playing, not a cold launch.
            val cold = EmulatorSession(store)
            try {
                assertEquals(GbaRuntimeBridge.RuntimeStatus.Ok, cold.loadRom(first))
                assertTrue(cold.hasCheckpoint())
                val checkpoint = slot.resolveSibling("Resume")
                val beforePause = checkpoint.readBytes()
                assertEquals(first.sha256, cold.pendingCheckpoint())
                // A delayed debug load loses to a user selection. A fresh debug launch
                // may cold-boot this same cartridge without touching its resume slot.
                assertFalse(cold.loadDebugProbe(other))
                assertEquals(first.sha256, cold.loadedRom?.sha256)
                val probe = EmulatorSession(store)
                try {
                    assertTrue(probe.loadDebugProbe(first))
                    val video = ShortArray(GbaRuntimeBridge.FRAMEBUFFER_PIXELS)
                    val samples = ShortArray(GbaRuntimeBridge.AUDIO_BATCH_CAPACITY)
                    repeat(2) { assertTrue(probe.stepGameplayFrame(video, samples)!!.frame.frameComplete) }
                    probe.notifyEmulationPaused().getOrThrow()
                    assertArrayEquals(beforePause, checkpoint.readBytes())
                    assertArrayEquals(encoded, probe.exportCartridgeSaveFile()!!.bytes)
                } finally {
                    probe.destroy().getOrThrow()
                }
                cold.notifyEmulationPaused().getOrThrow()
                assertArrayEquals(beforePause, checkpoint.readBytes())
                assertThrows(IOException::class.java) { cold.resumeCheckpoint(other.sha256) }
                assertEquals(first.sha256, cold.pendingCheckpoint())
                cold.resumeCheckpoint(first.sha256)
                assertNull(cold.pendingCheckpoint())
                assertArrayEquals(advanced, cold.encodeSaveState()!!.bytes)
            } finally {
                cold.destroy().getOrThrow()
            }
            reopened.loadSlot(first.sha256, StateSlot.One, preview.generation)
            assertArrayEquals(earlier, reopened.encodeSaveState()!!.bytes)
            // A suspended SAF read completing after a ROM switch cannot
            // apply untagged raw data to the newly active cartridge.
            assertThrows(IOException::class.java) {
                reopened.importCartridgeSaveFile(ByteArray(save.size), true, other.sha256)
            }
            assertThrows(IOException::class.java) { reopened.loadSaveState(earlier, other.sha256) }
            assertArrayEquals(encoded, reopened.exportCartridgeSaveFile()!!.bytes)
            val pixels = ShortArray(GbaRuntimeBridge.FRAMEBUFFER_PIXELS)
            val audio = ShortArray(GbaRuntimeBridge.AUDIO_BATCH_CAPACITY)
            val exhausted = reopened.stepGameplayFrame(pixels, audio, maxInstructionSteps = 1)!!
            assertTrue(!exhausted.frame.frameComplete)
            assertEquals(exhausted.frame, reopened.gameplayFailure)
            assertTrue(reopened.isStopped)
            assertEquals(exhausted, reopened.stepGameplayFrame(pixels, audio))
            assertEquals(exhausted.frame, reopened.stepFrame())
            assertThrows(IOException::class.java) { reopened.loadSaveState(corrupted) }
            assertTrue(reopened.isStopped)
            assertEquals(GbaRuntimeBridge.SaveStateDecodeStatus.Ok, reopened.loadSaveState(earlier))
            assertNull(reopened.gameplayFailure)
            assertTrue(reopened.stepGameplayFrame(pixels, audio)!!.frame.frameComplete)
            reopened.stepGameplayFrame(pixels, audio, maxInstructionSteps = 1)
            assertTrue(reopened.isStopped)
            assertEquals(GbaRuntimeBridge.RuntimeStatus.Ok, reopened.reloadLastRom())
            assertNull(reopened.gameplayFailure)
            val trap = loadable(rom.clone().apply {
                // Write 0x31 to SRAM, then trap on program_harness_test's
                // unsupported opcode. These writes never form a valid frame.
                java.nio.ByteBuffer.wrap(this).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                    .putInt(0xE3A0040Eu.toInt()).putInt(0xE3A01031u.toInt())
                    .putInt(0xE5C01000u.toInt()).putInt(0xEC000000u.toInt())
            })
            val trapId = CartridgeSaveIdentity(trap.sha256, CartridgeMetadata.SaveType.Sram32k)
            store.write(trapId, save, null)
            assertEquals(GbaRuntimeBridge.RuntimeStatus.Ok, reopened.loadRom(trap))
            val stopped = reopened.stepGameplayFrame(pixels, audio)!!
            assertEquals(GbaRuntimeBridge.StopReason.UnsupportedInstruction, stopped.frame.stopReason)
            reopened.notifyEmulationPaused().getOrThrow()
            assertEquals(stopped, reopened.stepGameplayFrame(pixels, audio))
            assertTrue(!reopened.hasCheckpoint())
            assertArrayEquals(save, store.read(trapId))
            assertArrayEquals(CartridgeSaveFile.encode(trapId, save), reopened.exportCartridgeSaveFile()!!.bytes)
            assertTrue(SaveRecoveryCatalog(fixtureDir).list(trap.sha256).any {
                CartridgeSaveFile.decode(trapId, Files.readAllBytes(it.path)).first() == 0x31.toByte()
            })
            assertEquals(GbaRuntimeBridge.RuntimeStatus.Ok, reopened.loadRom(first))
            assertNull(reopened.gameplayFailure)
            val newer = ByteArray(save.size) { 0x72.toByte() }
            assertEquals(GbaRuntimeBridge.PersistenceStatus.Ok,
                reopened.importCartridgeSaveFile(newer, legacyRaw = true))
            val newerBackup = checkNotNull(reopened.exportCartridgeSaveFile()).bytes
            assertEquals(GbaRuntimeBridge.SaveStateDecodeStatus.Ok, reopened.loadSaveState(earlier))
            reopened.notifyEmulationPaused().getOrThrow()
            assertArrayEquals(encoded, reopened.exportCartridgeSaveFile()!!.bytes)
            val retained = SaveRecoveryCatalog(fixtureDir).list(first.sha256)
            assertTrue(retained.any { Files.readAllBytes(it.path).contentEquals(newerBackup) })
        } finally {
            reopened.destroy()
            session.destroy()
            fixtureDir.deleteRecursively()
        }
    }

    @Test
    fun recoversCorruptPrimaryWithoutLosingEitherCopy() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val fixtureDir = Files.createTempDirectory(context.cacheDir.toPath(), "corrupt-save").toFile()
        val store = CartridgeSaveStore(fixtureDir)
        val bytes = SyntheticRom.buildPersistenceTestRom()
        val rom = RomLoader.LoadedRom(bytes, "test.gba", "PERSISTTEST", bytes.size,
            RomValidator.validate(bytes).getOrThrow())
        val identity = CartridgeSaveIdentity(rom.sha256, CartridgeMetadata.SaveType.Sram32k)
        val save = ByteArray(identity.sizeBytes) { 0x36 }
        val goodBackup = CartridgeSaveFile.encode(identity, save)
        val damaged = byteArrayOf(7, 5, 1)
        store.write(identity, save, null)
        store.retainPrevious(identity, save)
        // Prepare a real pause checkpoint against precisely the progress
        // that will be recovered after the damaged primary is quarantined.
        val seed = EmulatorSession(store)
        val prior = try {
            assertEquals(GbaRuntimeBridge.RuntimeStatus.Ok, seed.loadRom(rom))
            val step = seed.stepGameplayFrame(ShortArray(GbaRuntimeBridge.FRAMEBUFFER_PIXELS),
                ShortArray(GbaRuntimeBridge.AUDIO_BATCH_CAPACITY))
            assertTrue(checkNotNull(step).frame.frameComplete)
            seed.notifyEmulationPaused().getOrThrow()
            assertTrue(seed.hasCheckpoint())
            checkNotNull(seed.encodeSaveState()).bytes
        } finally {
            seed.destroy().getOrThrow()
        }
        val primary = fixtureDir.toPath().resolve("cartridge-saves/${rom.sha256}.gbsv")
        Files.write(primary, damaged)
        val session = EmulatorSession(store)
        try {
            assertThrows(IOException::class.java) { session.loadRom(rom) }
            assertNull(session.loadedRom)
            assertEquals(rom.sha256, session.recoverableRomSha256)
            val wrongRom = identity.copy(romSha256 = "0".repeat(64))
            assertThrows(IOException::class.java) {
                session.recoverCartridge(rom.sha256, CartridgeSaveFile.encode(wrongRom, save))
            }
            assertArrayEquals(damaged, Files.readAllBytes(primary))
            assertEquals(rom.sha256, session.recoverCartridge(rom.sha256, goodBackup).sha256)
            assertEquals(rom.sha256, session.pendingCheckpoint())
            session.notifyEmulationPaused().getOrThrow()
            assertEquals(rom.sha256, session.pendingCheckpoint())
            session.resumeCheckpoint(rom.sha256)
            assertNull(session.pendingCheckpoint())
            assertArrayEquals(prior, checkNotNull(session.encodeSaveState()).bytes)
            assertArrayEquals(goodBackup, session.exportCartridgeSaveFile()!!.bytes)
            assertArrayEquals(goodBackup, Files.readAllBytes(primary))
            val copies = SaveRecoveryCatalog(fixtureDir).list(rom.sha256).map { Files.readAllBytes(it.path) }
            assertTrue(copies.any { it.contentEquals(goodBackup) })
            assertTrue(copies.any { it.contentEquals(damaged) })
        } finally {
            session.destroy()
            fixtureDir.deleteRecursively()
        }
    }
}
