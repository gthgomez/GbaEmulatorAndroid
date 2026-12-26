package com.gba.emulator.shell.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Upload
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.LightMode
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.gba.emulator.shell.BridgeSelfTest
import com.gba.emulator.shell.BuildConfig
import com.gba.emulator.shell.CartridgeMetadata
import com.gba.emulator.shell.EmulatorSession
import com.gba.emulator.shell.GbaRuntimeBridge
import com.gba.emulator.shell.PersistenceSelfTest
import com.gba.emulator.shell.PushedRomLoader
import com.gba.emulator.shell.R
import com.gba.emulator.shell.RomLoader
import com.gba.emulator.shell.RomValidator
import com.gba.emulator.shell.RomVideoSelfTest
import com.gba.emulator.shell.RuntimeSelfTest
import com.gba.emulator.shell.SaveRecoveryCatalog
import com.gba.emulator.shell.SaveRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Suppress("LocalContextGetResourceValueCall")
@Composable
fun GbaEmulatorScreen(
    session: EmulatorSession,
    darkModeOverride: String,
    onDarkModeOverrideChanged: (String) -> Unit,
    onPlayRom: (RomLoader.LoadedRom) -> Unit,
    onResumePlay: () -> Unit,
) {
    val context = LocalContext.current
    val passFormat = stringResource(R.string.status_pass)
    val failFormat = stringResource(R.string.status_fail)
    val passFramebufferFormat = stringResource(R.string.status_pass_framebuffer)
    val noSaveDataMessage = stringResource(R.string.status_no_save_data)
    val saveExportedFormat = stringResource(R.string.status_save_exported)
    val saveImportedFormat = stringResource(R.string.status_save_imported)
    val saveStateExportedFormat = stringResource(R.string.status_save_state_exported)
    val saveStateLoadedFormat = stringResource(R.string.status_save_state_loaded)
    val persistenceIoFailedFormat = stringResource(R.string.status_persistence_io_failed)
    val persistenceImportFailedFormat = stringResource(R.string.status_persistence_import_failed)
    val scope = rememberCoroutineScope()

    val library = remember(context) { GameLibrary(context) }
    var statusText by remember { mutableStateOf("") }
    var checkpointRom by rememberSaveable { mutableStateOf<String?>(null) }
    var transferRom by rememberSaveable { mutableStateOf<String?>(null) }

    fun takeTransferGame(uri: Uri?): String? {
        val expected = transferRom
        transferRom = null
        if (uri == null) return null
        if (expected == null || expected != session.loadedRom?.sha256) {
            statusText = "Game changed. Select your game and try the transfer again."
            return null
        }
        return expected
    }

    var running by remember { mutableStateOf(false) }
    val initialName = session.loadedRom?.backupStem ?: "game"
    var romLoaded by remember { mutableStateOf(session.loadedRom != null) }
    var recoveryRomSha by rememberSaveable {
        mutableStateOf(session.recoverableRomSha256 ?: session.loadedRom?.sha256)
    }
    var damagedRomSha by rememberSaveable { mutableStateOf(session.recoverableRomSha256) }
    var lastMetadata by remember { mutableStateOf(session.getCartridgeMetadata()) }
    var snapshotsAvailable by remember { mutableStateOf(session.snapshotsAvailable()) }
    val hasCartridge = romLoaded && lastMetadata?.saveType.hasStorage()
    var suggestedSaveName by remember { mutableStateOf("$initialName.gbsv") }
    var suggestedStateName by remember { mutableStateOf("$initialName.gbss") }
    var confirmLegacyImport by remember { mutableStateOf(false) }
    var framebufferBitmap by remember { mutableStateOf<ImageBitmap?>(null) }
    var devToolsExpanded by remember { mutableStateOf(false) }

    val saveHintLabels = RomValidator.SaveTypeHint.entries.associateWith { hint ->
        stringResource(saveTypeHintLabelRes(hint))
    }

    suspend fun applyLoadedRom(loaded: RomLoader.LoadedRom) {
        // Recovery can make an existing checkpoint valid again. Every load
        // must offer it before the first frame can replace that progress.
        checkpointRom = withContext(Dispatchers.IO) { session.pendingCheckpoint() }
        romLoaded = true
        recoveryRomSha = loaded.sha256
        damagedRomSha = null
        val baseName = loaded.backupStem
        suggestedSaveName = "$baseName.gbsv"
        suggestedStateName = "$baseName.gbss"
        lastMetadata = session.getCartridgeMetadata()
        snapshotsAvailable = session.snapshotsAvailable()
        val hint = loaded.validation.saveTypeHint
        if (hint != RomValidator.SaveTypeHint.None) {
            saveNotice(hint, lastMetadata?.saveType)?.let { notice ->
                android.widget.Toast.makeText(context, notice, android.widget.Toast.LENGTH_LONG).show()
            }
        }
        val saveHint = saveHintLabels[loaded.validation.saveTypeHint] ?: loaded.validation.saveTypeHint.name
        statusText = context.getString(
            R.string.status_rom_loaded,
            loaded.title,
            loaded.sizeBytes,
            saveHint,
        )
        if (checkpointRom == null) onPlayRom(loaded)
    }

    fun loadGame(uri: Uri? = null, expected: String? = null) {
        if (running) return
        running = true
        framebufferBitmap = null
        statusText = context.getString(R.string.status_rom_loading)
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    if (uri == null) PushedRomLoader.load(context) else library.readGame(uri, expected)
                }
                val loaded = result.getOrElse { error ->
                    val detail = if (expected != null) {
                        "File changed or unavailable. Use Relink game to select the original ROM."
                    } else error.message ?: "unknown"
                    statusText = context.getString(R.string.status_rom_load_failed, detail)
                    return@launch
                }
                val active = session.loadedRom?.sha256 == loaded.sha256
                var temporary = false
                val accepted = withContext(Dispatchers.IO) {
                    val ok = active || session.loadRom(loaded) == GbaRuntimeBridge.RuntimeStatus.Ok
                    if (ok && uri != null) {
                        temporary = !library.rememberGame(loaded, uri)
                    }
                    ok
                }
                if (!accepted) {
                    statusText = context.getString(R.string.status_rom_rejected)
                    return@launch
                }
                if (temporary) {
                    android.widget.Toast.makeText(
                        context, "Temporary access only. You may need to select this game again after restart.",
                        android.widget.Toast.LENGTH_LONG,
                    ).show()
                }
                applyLoadedRom(loaded)
            } catch (error: java.io.IOException) {
                damagedRomSha = session.recoverableRomSha256
                recoveryRomSha = damagedRomSha ?: session.loadedRom?.sha256
                statusText = persistenceIoFailedFormat.format(error.message ?: "unknown")
            } finally {
                running = false
            }
        }
    }

    fun resumeFromLibrary() {
        if (running) return
        running = true
        scope.launch {
            try {
                checkpointRom = withContext(Dispatchers.IO) { session.pendingCheckpoint() }
                if (checkpointRom == null) onResumePlay()
            } finally {
                running = false
            }
        }
    }

    if (checkpointRom != null && checkpointRom == session.loadedRom?.sha256 && !running) {
        AlertDialog(
            onDismissRequest = { checkpointRom = null },
            title = { Text("Resume checkpoint?") },
            text = { Text("Resume where you stopped or start from the cartridge. Starting from the cartridge may replace your automatic checkpoint on the next pause.") },
            confirmButton = {
                TextButton(onClick = {
                    val id = checkpointRom ?: return@TextButton
                    checkpointRom = null
                    running = true
                    scope.launch {
                        try {
                            withContext(Dispatchers.IO) { session.resumeCheckpoint(id) }
                            onResumePlay()
                        } catch (error: Exception) {
                            statusText = "Checkpoint unavailable. ${error.message.orEmpty()}"
                        } finally {
                            running = false
                        }
                    }
                }) { Text("Resume") }
            },
            dismissButton = {
                TextButton(onClick = {
                    checkpointRom = null
                    onResumePlay()
                }) { Text("Use cartridge") }
            },
        )
    }

    val exportSaveLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/octet-stream"),
    ) { uri ->
        val id = takeTransferGame(uri) ?: return@rememberLauncherForActivityResult
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            running = true
            try {
                val document = withContext(Dispatchers.IO) { session.exportCartridgeSaveFile(expectedRomSha256 = id) }
                if (document == null || document.bytes.isEmpty()) {
                    statusText = noSaveDataMessage
                    return@launch
                }
                val writeResult = withContext(Dispatchers.IO) {
                    SaveRepository.writeBytesWithBackup(context, uri, document.bytes, document.romSha256, SaveRepository.Kind.Cartridge)
                }
                writeResult.fold(
                    onSuccess = {
                        statusText = saveExportedFormat.format(document.bytes.size, SaveRepository.sha256Hex(document.bytes))
                    },
                    onFailure = { error ->
                        statusText = persistenceIoFailedFormat.format(error.message ?: "unknown")
                    },
                )
            } catch (error: java.io.IOException) {
                statusText = persistenceIoFailedFormat.format(error.message ?: "unknown")
            } finally {
                running = false
            }
        }
    }

    // Discard an unconfirmed file on recreation. Never put save contents into a Bundle.
    var pendingEeprom by remember { mutableStateOf<EmulatorSession.SaveDocument?>(null) }

    fun showImportResult(status: GbaRuntimeBridge.PersistenceStatus, bytes: ByteArray) {
        statusText = if (status == GbaRuntimeBridge.PersistenceStatus.Ok) {
            framebufferBitmap = null
            saveImportedFormat.format(bytes.size, SaveRepository.sha256Hex(bytes))
        } else {
            persistenceImportFailedFormat.format(status.name)
        }
    }

    fun importCartridgeDocument(uri: Uri?, legacyRaw: Boolean) {
        val id = takeTransferGame(uri) ?: return
        if (uri == null) return
        scope.launch {
            running = true
            try {
                val imported = withContext(Dispatchers.IO) {
                    SaveRepository.read(context, uri, SaveRepository.Kind.Cartridge).mapCatching { bytes ->
                        // A provider can return after rotation, cancellation or a ROM switch.
                        ensureActive()
                        val small = legacyRaw && bytes.size == 512 &&
                            session.getCartridgeMetadata()?.saveType == CartridgeMetadata.SaveType.Eeprom8k
                        val status = if (small) null else {
                            session.importCartridgeSaveFile(bytes, legacyRaw, expectedRomSha256 = id)
                        }
                        status to bytes
                    }
                }
                imported.fold(
                    onSuccess = { (status, bytes) ->
                        if (status == null) {
                            pendingEeprom = EmulatorSession.SaveDocument(id, bytes)
                        } else {
                            showImportResult(status, bytes)
                        }
                    },
                    onFailure = { error ->
                        statusText = persistenceIoFailedFormat.format(error.message ?: "unknown")
                    },
                )
            } finally {
                running = false
            }
        }
    }

    val importSaveLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        importCartridgeDocument(uri, legacyRaw = false)
    }
    val importLegacyLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        importCartridgeDocument(uri, legacyRaw = true)
    }
    if (confirmLegacyImport) {
        AlertDialog(
            onDismissRequest = { confirmLegacyImport = false },
            title = { Text("Import legacy cartridge save") },
            text = {
                Text("Selected game · ${session.loadedRom?.edition.orEmpty()}\n" +
                    "Raw .sav files have no game ID. A save from another version can be the " +
                    "same size and replace your progress. Choose only a matching save.")
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmLegacyImport = false
                    transferRom = session.loadedRom?.sha256
                    importLegacyLauncher.launch(arrayOf("*/*"))
                }) { Text("Choose .sav") }
            },
            dismissButton = {
                TextButton(onClick = { confirmLegacyImport = false }) { Text("Cancel") }
            },
        )
    }

    pendingEeprom?.let { staged ->
        AlertDialog(
            onDismissRequest = { pendingEeprom = null },
            title = { Text("Import 512-byte EEPROM save?") },
            text = {
                Text("Game ID ${staged.romSha256.take(8)} uses an 8 KiB save file. " +
                    "Only continue if this is a complete 512-byte save for this game. " +
                    "A damaged file can also be this size. The rest of the save must be blank.")
            },
            confirmButton = {
                TextButton(onClick = {
                    pendingEeprom = null
                    scope.launch {
                        running = true
                        try {
                            val status = withContext(Dispatchers.IO) {
                                ensureActive()
                                session.importCartridgeSaveFile(staged.bytes, legacyRaw = true,
                                    expectedRomSha256 = staged.romSha256, confirmSmallEeprom = true)
                            }
                            showImportResult(status, staged.bytes)
                        } catch (error: java.io.IOException) {
                            statusText = persistenceIoFailedFormat.format(error.message ?: "unknown")
                        } finally {
                            running = false
                        }
                    }
                }) { Text("Import 512 bytes") }
            },
            dismissButton = {
                TextButton(onClick = { pendingEeprom = null }) { Text("Cancel") }
            },
        )
    }

    var recoveryCopies by remember { mutableStateOf<List<SaveRecoveryCatalog.Copy>?>(null) }
    var recoveryExportRom by rememberSaveable { mutableStateOf<String?>(null) }
    var recoveryExportId by rememberSaveable { mutableStateOf<String?>(null) }
    var recoveryRestoreRom by rememberSaveable { mutableStateOf<String?>(null) }
    val exportRecoveryLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream"),
    ) { uri ->
        val romSha = recoveryExportRom
        val copyId = recoveryExportId
        recoveryExportRom = null
        recoveryExportId = null
        if (uri != null && romSha != null && copyId != null) {
            scope.launch {
                running = true
                try {
                    withContext(Dispatchers.IO) {
                        SaveRepository.exportRecovery(context, uri, romSha, copyId)
                    }.fold(
                        onSuccess = { statusText = "Recovery copy exported" },
                        onFailure = { error ->
                            statusText = persistenceIoFailedFormat.format(error.message ?: "unknown")
                        },
                    )
                } finally {
                    running = false
                }
            }
        }
    }

    val restoreRecoveryLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val romSha = recoveryRestoreRom
        recoveryRestoreRom = null
        if (uri != null && romSha != null) {
            scope.launch {
                running = true
                try {
                    withContext(Dispatchers.IO) {
                        SaveRepository.read(context, uri, SaveRepository.Kind.Cartridge)
                            .mapCatching {
                                ensureActive()
                                session.recoverCartridge(romSha, it)
                            }
                    }.fold(
                        onSuccess = { applyLoadedRom(it) },
                        onFailure = { error ->
                            statusText = persistenceIoFailedFormat.format(error.message ?: "unknown")
                        },
                    )
                } finally {
                    running = false
                }
            }
        }
    }

    recoveryCopies?.let { copies ->
        AlertDialog(
            onDismissRequest = { recoveryCopies = null },
            title = { Text("Save recovery copies") },
            text = {
                Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState())) {
                    copies.forEach { copy ->
                        TextButton(onClick = {
                            val romSha = recoveryRomSha ?: return@TextButton
                            recoveryExportRom = romSha
                            recoveryExportId = copy.id
                            recoveryCopies = null
                            val extension = if (copy.cartridge) "gbsv" else "gbss"
                            exportRecoveryLauncher.launch("recovered-$extension.$extension")
                        }) {
                            Text("${copy.label} · ${copy.size} bytes")
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { recoveryCopies = null }) { Text("Close") }
            },
        )
    }

    val exportSaveStateLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/octet-stream"),
    ) { uri ->
        val id = takeTransferGame(uri) ?: return@rememberLauncherForActivityResult
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            running = true
            try {
                val document = withContext(Dispatchers.Default) { session.encodeSaveState(expectedRomSha256 = id) }
                if (document == null || document.bytes.isEmpty()) {
                    statusText = noSaveDataMessage
                    return@launch
                }
                val writeResult = withContext(Dispatchers.IO) {
                    SaveRepository.writeBytesWithBackup(context, uri, document.bytes, document.romSha256, SaveRepository.Kind.State)
                }
                writeResult.fold(
                    onSuccess = {
                        statusText = saveStateExportedFormat.format(document.bytes.size)
                    },
                    onFailure = { error ->
                        statusText = persistenceIoFailedFormat.format(error.message ?: "unknown")
                    },
                )
            } catch (error: java.io.IOException) {
                statusText = persistenceIoFailedFormat.format(error.message ?: "unknown")
            } finally {
                running = false
            }
        }
    }

    val importSaveStateLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        val id = takeTransferGame(uri) ?: return@rememberLauncherForActivityResult
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            running = true
            try {
                val readResult = withContext(Dispatchers.IO) { SaveRepository.read(context, uri, SaveRepository.Kind.State) }
                readResult.fold(
                    onSuccess = { bytes ->
                        val decodeStatus = withContext(Dispatchers.IO) {
                            session.loadSaveState(bytes, expectedRomSha256 = id)
                        }
                        if (decodeStatus == GbaRuntimeBridge.SaveStateDecodeStatus.Ok) {
                            statusText = saveStateLoadedFormat.format(decodeStatus.name)
                        } else {
                            statusText = persistenceImportFailedFormat.format(decodeStatus.name)
                        }
                    },
                    onFailure = { error ->
                        statusText = persistenceIoFailedFormat.format(error.message ?: "unknown")
                    },
                )
            } catch (error: java.io.IOException) {
                statusText = persistenceIoFailedFormat.format(error.message ?: "unknown")
            } finally {
                running = false
            }
        }
    }

    var scanJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }

    fun scanFolder(uri: Uri) {
        if (running) return
        running = true
        statusText = "Checking .gba files in this folder…"
        scanJob = scope.launch {
            try {
                statusText = withContext(Dispatchers.IO) { library.scan(uri) }
            } catch (_: Exception) {
                statusText = if (isActive) "Folder unavailable. Select it again." else "Scan stopped."
            } finally {
                running = false
                scanJob = null
            }
        }
    }

    val homeScroll = rememberScrollState()
    LaunchedEffect(statusText, running) {
        // SAF transfers start below the fold. Keep errors and recovery instructions visible.
        if (!running && statusText.isNotBlank()) homeScroll.scrollTo(0)
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .consumeWindowInsets(innerPadding)
                .imePadding()
                .verticalScroll(homeScroll)
                .padding(horizontal = 24.dp, vertical = 20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.Top),
            horizontalAlignment = Alignment.Start,
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.app_name), style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary)
                    Text("Library", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
                }
                IconButton(onClick = {
                    onDarkModeOverrideChanged(when (darkModeOverride) {
                        "system" -> "light"
                        "light" -> "dark"
                        else -> "system"
                    })
                }) {
                    Icon(when (darkModeOverride) {
                        "light" -> Icons.Default.LightMode
                        "dark" -> Icons.Default.DarkMode
                        else -> Icons.Default.Settings
                    }, contentDescription = "Theme set to $darkModeOverride. Change theme")
                }
            }
            if (statusText.isNotEmpty()) {
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
            if (running) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                scanJob?.let { job ->
                    TextButton(onClick = { job.cancel() }) { Text("Stop scan") }
                }
            }
            if (romLoaded) {
                Button(enabled = !running, onClick = ::resumeFromLibrary, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Default.PlayArrow, null)
                    val action = if (session.isStopped) "Review stop" else "Resume"
                    Text("$action · ${session.loadedRom?.displayName?.substringBeforeLast('.') ?: lastMetadata?.title}")
                }
                session.loadedRom?.let { game ->
                    Text(game.edition, style = MaterialTheme.typography.labelMedium)
                    saveNotice(game.validation.saveTypeHint, lastMetadata?.saveType)?.let { message ->
                        Text(message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                }
                lastMetadata?.let { metadata ->
                    val noMarker = session.loadedRom?.validation?.saveTypeHint == RomValidator.SaveTypeHint.None
                    val label = if (noMarker && !hasCartridge) R.string.save_type_none else saveTypeLabelRes(metadata.saveType)
                    Text(
                        stringResource(R.string.status_rom_metadata, metadata.title, metadata.gameCode,
                            metadata.makerCode, stringResource(label)),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
            LibraryShelf(
                library = library,
                activeId = session.loadedRom?.sha256,
                enabled = !running,
                open = ::loadGame,
                resume = ::resumeFromLibrary,
                scan = ::scanFolder,
                report = { statusText = it },
            )
            if (!running) DiagnosticsCenter()

            // Saves & States Card
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surface
                ),
                elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
                shape = RoundedCornerShape(16.dp)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        text = stringResource(R.string.saves_and_states),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface
                    )

                    StateSlotsButton(session = session, enabled = snapshotsAvailable && !running) { onResumePlay() }
                    if (romLoaded && !snapshotsAvailable) {
                        Text("This engine cannot restore snapshots for this cartridge. Use the game's Save menu and export a cartridge backup.")
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = "Cartridge Backup (.gbsv)",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = if (romLoaded && !hasCartridge) "Cartridge saving unavailable"
                                    else "Verified backups for the loaded ROM",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            IconButton(
                                enabled = hasCartridge && !running,
                                onClick = {
                                    transferRom = session.loadedRom?.sha256
                                    exportSaveLauncher.launch(suggestedSaveName)
                                }
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Download,
                                    contentDescription = "Export Save File",
                                    tint = if (romLoaded) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.38f)
                                )
                            }
                            IconButton(
                                enabled = hasCartridge && !running,
                                onClick = {
                                    transferRom = session.loadedRom?.sha256
                                    importSaveLauncher.launch(arrayOf("application/octet-stream", "*/*"))
                                }
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Upload,
                                    contentDescription = "Import Save File",
                                    tint = if (romLoaded) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.38f)
                                )
                            }
                        }
                    }

                    TextButton(enabled = hasCartridge && !running, onClick = { confirmLegacyImport = true }) {
                        Text("Import legacy .sav")
                    }

                    TextButton(enabled = recoveryRomSha != null && !running, onClick = {
                        val romSha = recoveryRomSha ?: return@TextButton
                        scope.launch {
                            withContext(Dispatchers.IO) {
                                SaveRepository.recoveryCopies(context, romSha)
                            }.fold(
                                onSuccess = { copies ->
                                    if (copies.isEmpty()) statusText = "No recovery copies for this ROM"
                                    else recoveryCopies = copies
                                },
                                onFailure = { error ->
                                    statusText = persistenceIoFailedFormat.format(error.message ?: "unknown")
                                },
                            )
                        }
                    }) {
                        Text("Export recovery copy")
                    }
                    damagedRomSha?.let { romSha ->
                        TextButton(enabled = !running, onClick = {
                            recoveryRestoreRom = romSha
                            restoreRecoveryLauncher.launch(arrayOf("application/octet-stream", "*/*"))
                        }) {
                            Text("Restore cartridge backup")
                        }
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = "Emulator Save State (.gbss)",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "Instant freeze-frame state backup",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            IconButton(
                                enabled = snapshotsAvailable && !running,
                                onClick = {
                                    transferRom = session.loadedRom?.sha256
                                    exportSaveStateLauncher.launch(suggestedStateName)
                                }
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Download,
                                    contentDescription = "Export Save State",
                                    tint = if (romLoaded) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.38f)
                                )
                            }
                            IconButton(
                                enabled = snapshotsAvailable && !running,
                                onClick = {
                                    transferRom = session.loadedRom?.sha256
                                    importSaveStateLauncher.launch(arrayOf("application/octet-stream", "*/*"))
                                }
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Upload,
                                    contentDescription = "Import Save State",
                                    tint = if (romLoaded) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.38f)
                                )
                            }
                        }
                    }
                }
            }

            // Quick Boot Card (Debug)
            if (BuildConfig.DEBUG && !running) {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f)
                    ),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Settings,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(18.dp)
                            )
                            Text(
                                text = "Quick Boot (Debug)",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Button(
                            enabled = PushedRomLoader.hasPushedRom(context),
                            onClick = {
                                loadGame()
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(stringResource(R.string.load_pushed_rom))
                        }
                        Text(
                            text = stringResource(R.string.load_pushed_rom_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f)
                        )
                    }
                }
            }


            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
                ),
                shape = RoundedCornerShape(12.dp),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = stringResource(R.string.privacy_heading),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = stringResource(R.string.privacy_summary),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
                    )
                }
            }

            if (BuildConfig.DEBUG) {
                TextButton(
                    onClick = { devToolsExpanded = !devToolsExpanded },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        stringResource(
                            if (devToolsExpanded) {
                                R.string.dev_tools_collapse
                            } else {
                                R.string.dev_tools_expand
                            },
                        ),
                    )
                }

                AnimatedVisibility(visible = devToolsExpanded) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        framebufferBitmap?.let { bitmap ->
                            GameViewportFrame(
                                screenWidth = GbaRuntimeBridge.SCREEN_WIDTH,
                                screenHeight = GbaRuntimeBridge.SCREEN_HEIGHT,
                            ) {
                                Image(
                                    bitmap = bitmap,
                                    contentDescription = stringResource(
                                        R.string.framebuffer_content_description,
                                    ),
                                    modifier = Modifier.fillMaxSize(),
                                    contentScale = ContentScale.Fit,
                                    filterQuality = FilterQuality.None,
                                )
                            }
                        }

                        OutlinedButton(
                            enabled = !running,
                            onClick = {
                                running = true
                                framebufferBitmap = null
                                statusText = context.getString(R.string.status_bridge_running)
                                scope.launch {
                                    val result = withContext(Dispatchers.Default) { BridgeSelfTest.run() }
                                    statusText = if (result.passed) {
                                        passFormat.format(result.summary)
                                    } else {
                                        failFormat.format(result.summary)
                                    }
                                    running = false
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(stringResource(R.string.run_bridge_self_test))
                        }

                        OutlinedButton(
                            enabled = !running,
                            onClick = {
                                running = true
                                framebufferBitmap = null
                                statusText = context.getString(R.string.status_persistence_running)
                                scope.launch {
                                    val result = withContext(Dispatchers.Default) { PersistenceSelfTest.run() }
                                    statusText = if (result.passed) {
                                        passFormat.format(result.summary)
                                    } else {
                                        failFormat.format(result.summary)
                                    }
                                    running = false
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(stringResource(R.string.run_persistence_self_test))
                        }

                        OutlinedButton(
                            enabled = !running,
                            onClick = {
                                running = true
                                framebufferBitmap = null
                                statusText = context.getString(R.string.status_rom_video_running)
                                scope.launch {
                                    val result = withContext(Dispatchers.Default) {
                                        RomVideoSelfTest.run(context)
                                    }
                                    statusText = when {
                                        result.skipped -> {
                                            context.getString(R.string.status_rom_video_skipped, result.summary)
                                        }
                                        result.passed -> passFormat.format(result.summary)
                                        else -> failFormat.format(result.summary)
                                    }
                                    running = false
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(stringResource(R.string.run_rom_video_self_test))
                        }

                        OutlinedButton(
                            enabled = !running,
                            onClick = {
                                running = true
                                framebufferBitmap = null
                                statusText = context.getString(R.string.status_runtime_running)
                                scope.launch {
                                    val result = withContext(Dispatchers.Default) { RuntimeSelfTest.run() }
                                    if (result.passed && result.framebufferRgb565 != null) {
                                        framebufferBitmap =
                                            Rgb565Framebuffer.toImageBitmap(result.framebufferRgb565)
                                        statusText = passFramebufferFormat.format(result.summary)
                                    } else if (result.passed) {
                                        statusText = passFormat.format(result.summary)
                                    } else {
                                        statusText = failFormat.format(result.summary)
                                    }
                                    running = false
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(stringResource(R.string.run_runtime_self_test))
                        }
                    }
                }
            }
        }
    }
}
