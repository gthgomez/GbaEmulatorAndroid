package com.gba.emulator.shell

import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Long-lived native [AndroidRuntime] handle for gameplay (not one-shot self-tests).
 * All native entry points are serialized to avoid JNI races with the frame loop.
 */
class EmulatorSession internal constructor(private val cartridgeSaves: CartridgeSaveStore?) {
    constructor() : this(null)

    private var handle: Long = 0L
    private val lock = Any()
    private val closed = AtomicBoolean(false)
    private var gameplayKeypad: GameplayKeypad? = null
    private var appliedButtonMask: Int? = null

    private var persistedSave: ByteArray? = null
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

    fun notifyEmulationPaused(): Result<Unit> = flushCartridgeSave()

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
        store.write(identity, save, persistedSave)
        persistedSave = save
    }

    fun destroy(): Result<Unit> = synchronized(lock) {
        val persisted = runCatching { flushCartridgeSaveLocked() }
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
        persisted
    }

    fun loadRom(loaded: RomLoader.LoadedRom): GbaRuntimeBridge.RuntimeStatus = synchronized(lock) {
        romWithSaveError = null
        loadRomLocked(loaded, null)
    }

    internal fun recoverCartridge(expectedRomSha256: String, backup: ByteArray): RomLoader.LoadedRom = synchronized(lock) {
        val rom = romWithSaveError?.takeIf { it.sha256 == expectedRomSha256 }
            ?: throw IOException("Select the affected ROM again before restoring its cartridge backup")
        val status = loadRomLocked(rom, backup)
        if (status != GbaRuntimeBridge.RuntimeStatus.Ok) throw IOException("ROM recovery failed: ${status.name}")
        rom
    }

    private fun loadRomLocked(loaded: RomLoader.LoadedRom, recovery: ByteArray?): GbaRuntimeBridge.RuntimeStatus {
        if (closed.get()) return GbaRuntimeBridge.RuntimeStatus.InvalidArgument
        flushCartridgeSaveLocked()
        val previousSave = if (recovery == null && handle != 0L && lastLoadedRom?.sha256 == loaded.sha256) {
            GbaRuntimeBridge.exportCartridgeSave(handle)?.takeIf { it.isNotEmpty() }
        } else {
            null
        }
        val next = GbaRuntimeBridge.nativeCreate()
        check(next != 0L) { "nativeCreate failed" }
        return try {
            val status = GbaRuntimeBridge.loadRom(next, loaded.bytes)
            if (status != GbaRuntimeBridge.RuntimeStatus.Ok) return status
            val identity = saveIdentity(next, loaded)
            val restore = try {
                val data = if (recovery != null) {
                    CartridgeSaveFile.decode(checkNotNull(identity), recovery)
                } else {
                    previousSave ?: identity?.let { cartridgeSaves?.read(it) }
                }
                if (data != null) {
                    val imported = GbaRuntimeBridge.importCartridgeSave(next, data)
                    if (imported != GbaRuntimeBridge.PersistenceStatus.Ok) {
                        throw IOException("Saved cartridge data was rejected: ${imported.name}")
                    }
                }
                if (recovery != null) {
                    checkNotNull(cartridgeSaves).replaceFromRecovery(checkNotNull(identity), checkNotNull(data))
                }
                data
            } catch (failure: IOException) {
                romWithSaveError = loaded
                throw failure
            }
            val saved = restore ?: identity?.let { GbaRuntimeBridge.exportCartridgeSave(next) }
            if (handle != 0L) GbaRuntimeBridge.nativeDestroy(handle)
            handle = next
            gameplayKeypad?.setAccepting(false)
            gameplayKeypad = null
            appliedButtonMask = null
            lastLoadedRom = loaded
            romWithSaveError = null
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

    fun stepFrame(
        maxInstructionSteps: Int = DEFAULT_MAX_INSTRUCTIONS_PER_FRAME,
    ): GbaRuntimeBridge.FrameResult? {
        synchronized(lock) {
            if (closed.get() || handle == 0L) {
                return null
            }
            return GbaRuntimeBridge.stepFrame(handle, maxInstructionSteps)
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

    fun exportCartridgeSaveFile(): SaveDocument? = synchronized(lock) {
        val rom = lastLoadedRom ?: return@synchronized null
        val identity = saveIdentity(handle, rom) ?: return@synchronized null
        val save = GbaRuntimeBridge.exportCartridgeSave(handle) ?: return@synchronized null
        SaveDocument(rom.sha256, CartridgeSaveFile.encode(identity, save))
    }

    fun importCartridgeSaveFile(data: ByteArray, legacyRaw: Boolean): GbaRuntimeBridge.PersistenceStatus =
        synchronized(lock) {
            val rom = lastLoadedRom ?: return@synchronized GbaRuntimeBridge.PersistenceStatus.InvalidArgument
            val identity = saveIdentity(handle, rom) ?: return@synchronized GbaRuntimeBridge.PersistenceStatus.NoSaveConfigured
            val payload = if (legacyRaw) data.also(identity::checkSize) else CartridgeSaveFile.decode(identity, data)
            val previous = GbaRuntimeBridge.exportCartridgeSave(handle)
                ?: throw IOException("Could not capture cartridge save before import")
            flushCartridgeSaveLocked()
            cartridgeSaves?.retainPrevious(identity, previous)
            val result = GbaRuntimeBridge.importCartridgeSave(handle, payload)
            if (result == GbaRuntimeBridge.PersistenceStatus.Ok) {
                try {
                    flushCartridgeSaveLocked()
                } catch (failure: Exception) {
                    GbaRuntimeBridge.importCartridgeSave(handle, previous)
                    throw failure
                }
            }
            result
        }

    fun encodeSaveState(): SaveDocument? = synchronized(lock) {
        val rom = lastLoadedRom ?: return@synchronized null
        val state = GbaRuntimeBridge.encodeSaveState(handle) ?: return@synchronized null
        SaveDocument(rom.sha256, state)
    }

    fun loadSaveState(stateBytes: ByteArray): GbaRuntimeBridge.SaveStateDecodeStatus {
        synchronized(lock) {
            if (closed.get() || handle == 0L) {
                return GbaRuntimeBridge.SaveStateDecodeStatus.TooSmall
            }
            flushCartridgeSaveLocked()
            val rom = lastLoadedRom
            val store = cartridgeSaves
            if (rom != null && store != null) {
                saveIdentity(handle, rom)?.let { identity ->
                    val previous = GbaRuntimeBridge.exportCartridgeSave(handle)
                        ?: throw IOException("Could not capture cartridge save before restoring state")
                    store.retainPrevious(identity, previous)
                }
            }
            appliedButtonMask = null
            return GbaRuntimeBridge.loadSaveState(handle, stateBytes)
        }
    }

    fun stepFrameAndCopy(
        maxInstructionSteps: Int = DEFAULT_MAX_INSTRUCTIONS_PER_FRAME,
    ): Pair<GbaRuntimeBridge.FrameResult, ShortArray>? {
        synchronized(lock) {
            if (closed.get() || handle == 0L) {
                return null
            }
            val frame = GbaRuntimeBridge.stepFrame(handle, maxInstructionSteps)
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
            val frame = GbaRuntimeBridge.stepFrame(handle, maxInstructionSteps)
            if (frame.hasFreshVideo) GbaRuntimeBridge.copyFramebuffer(handle, pixelsDest)
            val audioLength = if (frame.frameComplete) GbaRuntimeBridge.drainAudioBatch(handle, audioDest) else 0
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
        const val DEFAULT_MAX_INSTRUCTIONS_PER_FRAME = 2_000_000
    }
}
