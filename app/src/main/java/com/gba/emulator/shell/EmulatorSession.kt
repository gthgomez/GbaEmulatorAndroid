package com.gba.emulator.shell

import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Long-lived native [AndroidRuntime] handle for gameplay (not one-shot self-tests).
 * All native entry points are serialized to avoid JNI races with the frame loop.
 */
class EmulatorSession internal constructor(
    private val cartridgeSaves: CartridgeSaveStore?,
    rewindClockNs: () -> Long = System::nanoTime,
) {
    constructor() : this(null)

    private var handle: Long = 0L
    private val lock = Any()
    private val closed = AtomicBoolean(false)
    private var gameplayKeypad: GameplayKeypad? = null
    private var appliedButtonMask: Int? = null
    private var failedFrame: GbaRuntimeBridge.FrameResult? = null

    // The game loop can be cancelled by rotation before it posts a UI error.
    // Keep failure and step admission in the same critical section as JNI.
    val gameplayFailure: GbaRuntimeBridge.FrameResult?
        get() = synchronized(lock) { failedFrame }

    val isStopped: Boolean get() = gameplayFailure != null

    // The native power-on image is a clean baseline even before the first
    // save exists. A missing file is only expected in that initial state.
    private var persistedSave: ByteArray? = null
    private var expectedOnDisk: ByteArray? = null
    private var lastLoadedRom: RomLoader.LoadedRom? = null
    private var romWithSaveError: RomLoader.LoadedRom? = null

    val loadedRom: RomLoader.LoadedRom?
        get() = synchronized(lock) { lastLoadedRom }

    internal val recoverableRomSha256: String?
        get() = synchronized(lock) { romWithSaveError?.sha256 }

    data class SaveDocument(val romSha256: String, val bytes: ByteArray)

    val isActive: Boolean
        get() = synchronized(lock) { !closed.get() && handle != 0L }

    fun ensureCreated() {
        synchronized(lock) {
            check(!closed.get()) { "EmulatorSession is closed" }
            if (handle == 0L) {
                handle = GbaRuntimeBridge.nativeCreate()
                check(handle != 0L) { "nativeCreate failed" }
            }
        }
    }

    private val engine by lazy { GbaRuntimeBridge.nativeEngineIdentity().substringBefore(' ') }
    private val sharedRewind by lazy { GbaRuntimeBridge.nativeSupportsSharedRewind() }
    private val rewind = RewindHistory({ GbaRuntimeBridge.nativeClearRewind(handle) }, rewindClockNs)

    private fun canRewind(rom: RomLoader.LoadedRom) = sharedRewind || rom.sizeBytes <= MAX_REWIND_ROM
    // Keep the launch decision in the session. Dismissing a dialog or recreating
    // the activity cannot choose the cartridge on the player's behalf.
    private var atCartridgeStart = false
    private var checkpointDue = false
    private var checkpointGeneration: String? = null
    private var checkpointReadable = true
    private val slots get() = checkNotNull(cartridgeSaves).slots

    // The original lock rejects 128 KiB Flash on decode. Keep in-game saves
    // working and never advertise a state we know cannot be restored.
    private fun supportsStates() = engine != "ed73298b81c80371c0d661fe11c18d987f66d20e" ||
        getCartridgeMetadata()?.saveType != CartridgeMetadata.SaveType.Flash128k

    internal fun snapshotsAvailable(): Boolean = synchronized(lock) {
        lastLoadedRom != null && supportsStates()
    }

    private fun current(sha: String) = lastLoadedRom?.takeIf { it.sha256 == sha }
        ?: throw IOException("The active game changed. Select the intended game and try again.")

    private fun archive(rom: RomLoader.LoadedRom, slot: StateSlot): ByteArray {
        check(supportsStates()) { "This engine only supports in-game saves for this cartridge." }
        val local = slot != StateSlot.Transfer
        return StateArchive.encode(
            slot, rom.sha256, rom.bytes, engine,
            GbaRuntimeBridge.encodeSaveState(handle) ?: throw IOException("Snapshot unavailable"),
            battery = if (slot == StateSlot.Resume) persistedSave else null,
            image = if (local) copyFramebuffer() else null,
            savedAt = if (local) System.currentTimeMillis() else 0,
        )
    }

    internal data class Timeline(
        val previews: Map<StateSlot, Result<StatePreview?>>,
        val recovery: Map<StateSlot, Result<SlotRecovery?>>,
        val canRewind: Boolean, val enabled: Boolean, val count: Int, val warning: String?,
    )

    // No native probing at boot. On opening the snapshots menu, verify
    // recoverable slots once per content digest. Never cache worker errors.
    private val checkedSlots = mutableMapOf<StateSlot, Pair<String, SnapshotRejected?>>()

    private fun inspectPrimary(rom: RomLoader.LoadedRom, slot: StateSlot, data: ByteArray, digest: String) {
        val cached = checkedSlots[slot]
        if (cached?.first == digest) {
            cached.second?.let { throw it }
            return
        }
        val rejected = try {
            verifyManualSnapshot(rom, slot, data)
            null
        } catch (error: SnapshotRejected) {
            error
        }
        checkedSlots[slot] = digest to rejected
        if (rejected != null) throw rejected
    }

    private fun primaryRejection(slot: StateSlot, data: ByteArray): SnapshotRejected {
        val checked = checkedSlots[slot]
        return checked?.takeIf { it.first == SaveRepository.sha256Hex(data) }?.second
            ?: throw IOException("Primary snapshot has no confirmed failure. Reopen snapshots.")
    }

    internal fun timeline(sha: String): Timeline = synchronized(lock) {
        val rom = current(sha)
        check(supportsStates()) { "Use in-game saves for this cartridge on this engine." }
        val previews = StateSlot.entries.filterNot { it == StateSlot.Transfer }.associateWith { slot ->
            runCatching {
                slots.read(sha, engine, slot)?.let { data ->
                    val preview = StateArchive.preview(data, slot, sha, engine, persistedSave)
                    if (slot.manual && slots.hasPrevious(sha, engine, slot)) {
                        inspectPrimary(rom, slot, data, preview.generation)
                    }
                    preview
                }
            }
        }
        val recovery = previews.filter { (slot, primary) -> slot.manual && primary.getOrNull() == null }
            .keys.associateWith { slot ->
                runCatching {
                    slots.recovery(sha, engine, slot) { data ->
                        throw primaryRejection(slot, data)
                    }
                }
            }
        Timeline(previews, recovery, canRewind(rom), rewind.enabled, rewind.count, rewind.warning)
    }

    internal fun configureRewind(sha: String, active: Boolean) = synchronized(lock) {
        require(canRewind(current(sha)) && supportsStates())
        rewind.configure(active)
    }

    internal fun rewindFrames(sha: String, steps: Int) = synchronized(lock) {
        val rom = current(sha)
        if (sharedRewind) {
            rewind.restoreNative(steps) {
                withRestoreBackup {
                    check(GbaRuntimeBridge.nativeRestoreRewind(handle, steps)) { "Rewind rejected." }
                    restored()
                }
            }
        } else rewind.restore(steps) {
            val state = StateArchive.decode(it, StateSlot.Transfer, sha, engine, rom.bytes, null)
            val result = restoreState(state)
            check(result == GbaRuntimeBridge.SaveStateDecodeStatus.Ok) { "Rewind rejected: $result" }
        }
    }

    private fun verifyManualSnapshot(rom: RomLoader.LoadedRom, slot: StateSlot, data: ByteArray) {
        val state = try {
            StateArchive.decode(data, slot, rom.sha256, engine, rom.bytes, null)
        } catch (failure: IOException) {
            throw SnapshotRejected(failure.message ?: "Invalid snapshot")
        }
        GbaRuntimeBridge.withHandle { scratch ->
            if (GbaRuntimeBridge.loadRom(scratch, rom.bytes) != GbaRuntimeBridge.RuntimeStatus.Ok) {
                throw IOException("Could not start snapshot verification. Try again.")
            }
            when (val status = GbaRuntimeBridge.loadSaveState(scratch, state)) {
                GbaRuntimeBridge.SaveStateDecodeStatus.Ok -> Unit
                GbaRuntimeBridge.SaveStateDecodeStatus.WorkerFailed ->
                    throw IOException("Snapshot verification interrupted. Try again.")
                else -> throw SnapshotRejected("Snapshot rejected: $status. No changes made.")
            }
        }
    }

    internal fun recoverSlot(sha: String, selection: SlotRecovery) = synchronized(lock) {
        val rom = current(sha)
        check(supportsStates())
        slots.recover(sha, engine, selection) { verifyManualSnapshot(rom, selection.preview.slot, it) }
    }

    internal fun saveSlot(sha: String, slot: StateSlot, expected: String?) = synchronized(lock) {
        require(slot != StateSlot.Resume && slot != StateSlot.Transfer)
        check(failedFrame == null) { "Restart or load a good snapshot before saving." }
        val rom = current(sha)
        if (expected != null) {
            val existing = slots.read(sha, engine, slot) ?: throw IOException("The snapshot is missing.")
            if (SaveRepository.sha256Hex(existing) != expected) throw IOException("Slot changed. Reopen snapshots.")
            verifyManualSnapshot(rom, slot, existing)
        }
        flushCartridgeSaveLocked()
        slots.write(sha, engine, slot, archive(rom, slot), expected)
    }

    internal fun pendingCheckpoint(): String? = synchronized(lock) {
        if (atCartridgeStart && hasCheckpoint()) lastLoadedRom?.sha256 else null
    }

    internal fun hasCheckpoint(): Boolean = synchronized(lock) {
        val rom = lastLoadedRom ?: return@synchronized false
        if (cartridgeSaves == null || !supportsStates()) return@synchronized false
        if (!checkpointReadable || checkpointGeneration == null) return@synchronized false
        runCatching {
            val data = slots.read(rom.sha256, engine, StateSlot.Resume) ?: return@synchronized false
            StateArchive.preview(data, StateSlot.Resume, rom.sha256, engine, persistedSave)
        }.isSuccess
    }

    internal fun resumeCheckpoint(expectedRomSha256: String) = synchronized(lock) {
        loadSlot(expectedRomSha256, StateSlot.Resume, checkNotNull(checkpointGeneration))
    }

    internal fun loadSlot(sha: String, slot: StateSlot, expected: String) = synchronized(lock) {
        val rom = current(sha)
        val data = slots.read(sha, engine, slot) ?: throw IOException("Snapshot is missing")
        check(SaveRepository.sha256Hex(data) == expected) { "Snapshot changed. Reopen snapshots." }
        flushCartridgeSaveLocked()
        val state = StateArchive.decode(data, slot, sha, engine, rom.bytes, persistedSave)
        val result = restoreState(state)
        check(result == GbaRuntimeBridge.SaveStateDecodeStatus.Ok) { "Snapshot rejected: $result" }
        rewind.clear()
    }

    fun notifyEmulationPaused(): Result<Unit> = runCatching {
        synchronized(lock) {
            flushCartridgeSaveLocked()
            val rom = lastLoadedRom
            if (rom != null && cartridgeSaves != null && checkpointDue && checkpointReadable && supportsStates()) {
                val data = archive(rom, StateSlot.Resume)
                slots.write(rom.sha256, engine, StateSlot.Resume, data, checkpointGeneration)
                checkpointGeneration = SaveRepository.sha256Hex(data)
                checkpointDue = false
            }
        }
    }

    fun flushCartridgeSave(): Result<Unit> = runCatching {
        synchronized(lock) { flushCartridgeSaveLocked() }
    }

    private fun flushCartridgeSaveLocked() {
        val store = cartridgeSaves ?: return
        val rom = lastLoadedRom ?: return
        val identity = saveIdentity(handle, rom) ?: return
        val save = GbaRuntimeBridge.exportCartridgeSave(handle)
            ?: throw IOException("Could not capture cartridge save")
        if (persistedSave?.contentEquals(save) == true) return
        if (failedFrame != null) {
            // Preserve possible unsaved progress separately. Never promote a
            // partial frame's writes over the last confirmed cartridge save.
            store.retainPrevious(identity, save)
            return
        }
        store.write(identity, save, expectedOnDisk)
        expectedOnDisk = save
        persistedSave = save
    }

    fun destroy(): Result<Unit> = synchronized(lock) {
        val persisted = runCatching { flushCartridgeSaveLocked() }
        rewind.configure(false)
        closed.set(true)
        gameplayKeypad?.setAccepting(false)
        gameplayKeypad = null
        if (handle != 0L) {
            GbaRuntimeBridge.nativeDestroy(handle)
            handle = 0L
        }
        lastLoadedRom = null
        romWithSaveError = null
        persistedSave = null
        expectedOnDisk = null
        persisted
    }

    fun loadRom(loaded: RomLoader.LoadedRom): GbaRuntimeBridge.RuntimeStatus = synchronized(lock) {
        romWithSaveError = null
        loadRomLocked(loaded, null)
    }

    // An asynchronous cache read must never replace a game selected in the meantime.
    // The cold-boot probe exercises cartridge saves, but does not own the player's
    // automatic resume slot. Only normal, interactive opens participate in that slot.
    internal fun loadDebugProbe(loaded: RomLoader.LoadedRom): Boolean = synchronized(lock) {
        if (lastLoadedRom != null || romWithSaveError != null) return@synchronized false
        if (loadRomLocked(loaded, null) != GbaRuntimeBridge.RuntimeStatus.Ok) return@synchronized false
        checkpointReadable = false
        checkpointGeneration = null
        true
    }

    internal fun recoverCartridge(expectedRomSha256: String, backup: ByteArray): RomLoader.LoadedRom = synchronized(lock) {
        val rom = romWithSaveError?.takeIf { it.sha256 == expectedRomSha256 }
            ?: throw IOException("Select the affected ROM again before restoring its cartridge backup")
        val status = loadRomLocked(rom, backup)
        if (status != GbaRuntimeBridge.RuntimeStatus.Ok) throw IOException("ROM recovery failed: ${status.name}")
        rom
    }

    private fun loadRomLocked(
        loaded: RomLoader.LoadedRom, recovery: ByteArray?, replacement: ByteArray? = null,
    ): GbaRuntimeBridge.RuntimeStatus {
        if (closed.get()) return GbaRuntimeBridge.RuntimeStatus.InvalidArgument
        flushCartridgeSaveLocked()
        val previousSave = if (recovery == null && handle != 0L && lastLoadedRom?.sha256 == loaded.sha256) {
            if (failedFrame != null) persistedSave
            else GbaRuntimeBridge.exportCartridgeSave(handle)?.takeIf { it.isNotEmpty() }
        } else {
            null
        }
        val next = GbaRuntimeBridge.nativeCreate()
        if (next == 0L) throw IOException("Cannot allocate a new game session. Close other apps and retry.")
        return try {
            val status = GbaRuntimeBridge.loadGame(next, loaded.bytes)
            if (status != GbaRuntimeBridge.RuntimeStatus.Ok) return status
            val identity = saveIdentity(next, loaded)
            val restore = try {
                val data = when {
                    recovery != null -> CartridgeSaveFile.decode(checkNotNull(identity), recovery)
                    replacement != null -> replacement
                    else -> previousSave ?: identity?.let { cartridgeSaves?.readForEngine(it, engine) }
                }
                if (data != null) {
                    val imported = GbaRuntimeBridge.importCartridgeSave(next, data)
                    if (imported != GbaRuntimeBridge.PersistenceStatus.Ok) {
                        throw IOException("Saved cartridge data was rejected: ${imported.name}")
                    }
                }
                if (recovery != null) {
                    checkNotNull(cartridgeSaves).replaceFromRecovery(checkNotNull(identity), checkNotNull(data))
                } else if (replacement != null) {
                    val old = previousSave ?: throw IOException("Could not capture cartridge save before import")
                    cartridgeSaves?.retainPrevious(checkNotNull(identity), old)
                    cartridgeSaves?.write(checkNotNull(identity), replacement, expectedOnDisk)
                }
                data
            } catch (failure: IOException) {
                if (replacement == null) romWithSaveError = loaded
                throw failure
            }
            val saved = restore ?: identity?.let { GbaRuntimeBridge.exportCartridgeSave(next) }
            // An unreadable optional checkpoint must neither block the game
            // nor be treated as an empty slot during the next suspension.
            val checkpoint = runCatching {
                cartridgeSaves?.slots?.read(loaded.sha256, engine, StateSlot.Resume)
                    ?.let(SaveRepository::sha256Hex)
            }
            checkpointReadable = checkpoint.isSuccess
            checkpointGeneration = checkpoint.getOrNull()
            atCartridgeStart = true
            checkpointDue = false
            rewind.configure(false)
            if (handle != 0L) GbaRuntimeBridge.nativeDestroy(handle)
            handle = next
            failedFrame = null
            gameplayKeypad?.setAccepting(false)
            gameplayKeypad = null
            appliedButtonMask = null
            lastLoadedRom = loaded
            romWithSaveError = null
            // A reload can carry an unwritten power-on image across runtimes.
            // Keep its original disk expectation until an actual commit.
            if (previousSave == null || replacement != null) expectedOnDisk = restore
            persistedSave = saved
            status
        } finally {
            if (handle != next) GbaRuntimeBridge.nativeDestroy(next)
        }
    }

    fun reloadLastRom(): GbaRuntimeBridge.RuntimeStatus = synchronized(lock) {
        lastLoadedRom?.let(::loadRom) ?: GbaRuntimeBridge.RuntimeStatus.InvalidArgument
    }

    private fun saveIdentity(nativeHandle: Long, loaded: RomLoader.LoadedRom): CartridgeSaveIdentity? {
        val type = GbaRuntimeBridge.getCartridgeMetadata(nativeHandle)?.saveType
        return when (type) {
            null, CartridgeMetadata.SaveType.None, CartridgeMetadata.SaveType.Ambiguous -> null
            else -> CartridgeSaveIdentity(loaded.sha256, type)
        }
    }

    fun getCartridgeMetadata(): CartridgeMetadata? {
        synchronized(lock) {
            if (closed.get() || handle == 0L) {
                return null
            }
            return GbaRuntimeBridge.getCartridgeMetadata(handle)
        }
    }

    fun setButtonMask(mask: Int): GbaRuntimeBridge.RuntimeStatus {
        synchronized(lock) {
            if (closed.get() || handle == 0L) {
                return GbaRuntimeBridge.RuntimeStatus.InvalidArgument
            }
            val status = GbaRuntimeBridge.setButtonMask(handle, mask)
            appliedButtonMask = if (status == GbaRuntimeBridge.RuntimeStatus.Ok) mask else null
            return status
        }
    }

    private fun stepLocked(maxInstructionSteps: Int): GbaRuntimeBridge.FrameResult {
        failedFrame?.let { return it }
        atCartridgeStart = false
        return GbaRuntimeBridge.stepFrame(handle, maxInstructionSteps).also { frame ->
            if (!frame.frameComplete) {
                failedFrame = frame
                checkpointDue = false
            }
        }
    }

    fun stepFrame(
        maxInstructionSteps: Int = DEFAULT_MAX_INSTRUCTIONS_PER_FRAME,
    ): GbaRuntimeBridge.FrameResult? {
        synchronized(lock) {
            if (closed.get() || handle == 0L) {
                return null
            }
            return stepLocked(maxInstructionSteps)
        }
    }

    fun copyFramebuffer(): ShortArray? {
        synchronized(lock) {
            if (closed.get() || handle == 0L) {
                return null
            }
            return GbaRuntimeBridge.copyFramebuffer(handle)
        }
    }

    fun getVideoDiagnostics(): GbaRuntimeBridge.VideoDiagnostics? {
        synchronized(lock) {
            if (closed.get() || handle == 0L) {
                return null
            }
            return GbaRuntimeBridge.getVideoDiagnostics(handle)
        }
    }

    fun exportCartridgeSaveFile(expectedRomSha256: String? = null): SaveDocument? = synchronized(lock) {
        expectedRomSha256?.let(::current)
        val rom = lastLoadedRom ?: return@synchronized null
        val identity = saveIdentity(handle, rom) ?: return@synchronized null
        val save = (if (failedFrame != null) persistedSave else GbaRuntimeBridge.exportCartridgeSave(handle))
            ?: return@synchronized null
        SaveDocument(rom.sha256, CartridgeSaveFile.encode(identity, save))
    }

    fun importCartridgeSaveFile(
        data: ByteArray, legacyRaw: Boolean, expectedRomSha256: String? = null,
        confirmSmallEeprom: Boolean = false,
    ): GbaRuntimeBridge.PersistenceStatus =
        synchronized(lock) {
            expectedRomSha256?.let(::current)
            val rom = lastLoadedRom ?: return@synchronized GbaRuntimeBridge.PersistenceStatus.InvalidArgument
            val identity = saveIdentity(handle, rom) ?: return@synchronized GbaRuntimeBridge.PersistenceStatus.NoSaveConfigured
            val payload = when {
                !legacyRaw -> CartridgeSaveFile.decode(identity, data)
                confirmSmallEeprom -> {
                    if (expectedRomSha256 == null || failedFrame != null) {
                        throw IOException("Reopen the selected game before importing a small EEPROM save.")
                    }
                    val current = GbaRuntimeBridge.exportCartridgeSave(handle)
                        ?: throw IOException("Cannot verify current EEPROM contents.")
                    identity.expandSmallEeprom(data, current, GbaRuntimeBridge.nativeSupportsNarrowEeprom())
                }
                else -> data.also(identity::checkSize)
            }
            // Restart in a staged runtime. The old game's working RAM could
            // otherwise overwrite restored progress on the next guest save.
            if (loadRomLocked(rom, recovery = null, replacement = payload.copyOf()) == GbaRuntimeBridge.RuntimeStatus.Ok) {
                GbaRuntimeBridge.PersistenceStatus.Ok
            } else {
                GbaRuntimeBridge.PersistenceStatus.ImportRejected
            }
        }

    fun encodeSaveState(expectedRomSha256: String? = null): SaveDocument? = synchronized(lock) {
        expectedRomSha256?.let(::current)
        if (failedFrame != null) throw IOException("Restart or load a good snapshot before exporting.")
        val rom = lastLoadedRom ?: return@synchronized null
        if (!supportsStates()) return@synchronized null
        SaveDocument(rom.sha256, archive(rom, StateSlot.Transfer))
    }

    fun loadSaveState(
        stateBytes: ByteArray, expectedRomSha256: String? = null,
    ): GbaRuntimeBridge.SaveStateDecodeStatus = synchronized(lock) {
        expectedRomSha256?.let(::current)
        val rom = lastLoadedRom ?: return@synchronized GbaRuntimeBridge.SaveStateDecodeStatus.TooSmall
        val state = if (StateArchive.legacy(stateBytes)) stateBytes else {
            StateArchive.decode(stateBytes, StateSlot.Transfer, rom.sha256, engine, rom.bytes, null)
        }
        restoreState(state).also {
            if (it == GbaRuntimeBridge.SaveStateDecodeStatus.Ok) rewind.clear()
        }
    }

    private fun restoreState(stateBytes: ByteArray): GbaRuntimeBridge.SaveStateDecodeStatus {
        synchronized(lock) {
            if (closed.get() || handle == 0L) {
                return GbaRuntimeBridge.SaveStateDecodeStatus.TooSmall
            }
            return withRestoreBackup {
                GbaRuntimeBridge.loadSaveState(handle, stateBytes).also {
                    if (it == GbaRuntimeBridge.SaveStateDecodeStatus.Ok) restored()
                }
            }
        }
    }

    private fun <T> withRestoreBackup(restore: () -> T): T {
        flushCartridgeSaveLocked()
        val rom = lastLoadedRom ?: return restore()
        val store = cartridgeSaves ?: return restore()
        val identity = saveIdentity(handle, rom) ?: return restore()
        val previous = GbaRuntimeBridge.exportCartridgeSave(handle)
            ?: throw IOException("Could not capture cartridge save before restoring state")
        return store.withRestoreBackup(identity, previous, expectedOnDisk, restore)
    }

    private fun restored() {
        appliedButtonMask = null
        failedFrame = null
        atCartridgeStart = false
        checkpointDue = true
    }

    fun stepFrameAndCopy(
        maxInstructionSteps: Int = DEFAULT_MAX_INSTRUCTIONS_PER_FRAME,
    ): Pair<GbaRuntimeBridge.FrameResult, ShortArray>? {
        synchronized(lock) {
            if (closed.get() || handle == 0L) {
                return null
            }
            val frame = stepLocked(maxInstructionSteps)
            val pixels = GbaRuntimeBridge.copyFramebuffer(handle)
            return frame to pixels
        }
    }

    data class GameplayStep(
        val frame: GbaRuntimeBridge.FrameResult,
        val audioBatchSize: Int,
    )

    internal fun stepGameplayFrame(keypad: GameplayKeypad, pixels: ShortArray, audio: ShortArray): GameplayStep? =
        synchronized(lock) {
            if (closed.get() || handle == 0L) return@synchronized null
            failedFrame?.let { return@synchronized GameplayStep(it, 0) }
            val mask = keypad.sampleFrame() ?: return@synchronized null
            if (gameplayKeypad !== keypad) {
                gameplayKeypad?.setAccepting(false)
                gameplayKeypad = keypad
            }
            if (mask != appliedButtonMask) {
                val status = setButtonMask(mask)
                check(status == GbaRuntimeBridge.RuntimeStatus.Ok) { "Runtime rejected gameplay keypad mask $mask ($status)" }
            }
            stepGameplayFrame(pixels, audio)
        }

    internal fun releaseGameplayKeypad(keypad: GameplayKeypad) {
        synchronized(lock) {
            keypad.setAccepting(false)
            if (gameplayKeypad === keypad) {
                if (appliedButtonMask != 0) setButtonMask(0)
                gameplayKeypad = null
            }
        }
    }

    fun stepGameplayFrame(
        pixelsDest: ShortArray,
        audioDest: ShortArray,
        maxInstructionSteps: Int = DEFAULT_MAX_INSTRUCTIONS_PER_FRAME,
    ): GameplayStep? {
        synchronized(lock) {
            if (closed.get() || handle == 0L) {
                return null
            }
            val frame = stepLocked(maxInstructionSteps)
            if (frame.hasFreshVideo) GbaRuntimeBridge.copyFramebuffer(handle, pixelsDest)
            val audioLength = if (frame.frameComplete) GbaRuntimeBridge.drainAudioBatch(handle, audioDest) else 0
            checkpointDue = frame.frameComplete
            if (checkpointDue && rewind.enabled) {
                if (sharedRewind) rewind.stepNative { GbaRuntimeBridge.nativeCaptureRewind(handle) }
                else rewind.step { archive(checkNotNull(lastLoadedRom), StateSlot.Transfer) }
            }
            return GameplayStep(frame, audioLength)
        }
    }

    fun drainAudioBatch(): ShortArray? {
        synchronized(lock) {
            if (closed.get() || handle == 0L) {
                return null
            }
            return GbaRuntimeBridge.drainAudioBatch(handle)
        }
    }

    companion object {
        private const val MAX_REWIND_ROM = 2 * 1024 * 1024
        const val DEFAULT_MAX_INSTRUCTIONS_PER_FRAME = 2_000_000
    }
}
