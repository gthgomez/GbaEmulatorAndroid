package com.gba.emulator.shell.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.gba.emulator.shell.EmulatorSession
import com.gba.emulator.shell.StatePreview
import com.gba.emulator.shell.StateSlot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

private data class SnapshotPrompt(val title: String, val details: String, val action: () -> Unit)

@Composable
private fun SnapshotPreview(preview: StatePreview) {
    preview.image?.let { pixels ->
        Image(remember(pixels) { Rgb565Framebuffer.toImageBitmap(pixels) },
            contentDescription = "${preview.slot.label} preview", modifier = Modifier.width(120.dp))
    }
    Text("${DateFormat.getDateTimeInstance().format(Date(preview.savedAt))} · v${preview.schema}")
}

@Composable
internal fun StateSlotsButton(session: EmulatorSession, enabled: Boolean, onLoaded: () -> Unit) {
    var selected by remember { mutableStateOf<String?>(null) }
    TextButton(enabled = enabled, onClick = { selected = session.loadedRom?.sha256 }) {
        Text("Snapshots & rewind")
    }
    val sha = selected ?: return
    val scope = rememberCoroutineScope()
    var timeline by remember(sha) { mutableStateOf<EmulatorSession.Timeline?>(null) }
    var busy by remember(sha) { mutableStateOf(false) }
    var error by remember(sha) { mutableStateOf(false) }
    var message by remember(sha) { mutableStateOf<String?>(null) }
    var confirm by remember(sha) { mutableStateOf<SnapshotPrompt?>(null) }

    val loadWarning = "Loading an earlier point can roll back in-game progress. Your current cartridge data is backed up before loading."

    fun perform(play: Boolean = false, success: String? = null, task: () -> Unit) {
        if (busy) return
        busy = true
        message = null
        error = false
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    task()
                    if (play) null else session.timeline(sha)
                }
            }
            busy = false
            result.onFailure {
                error = true
                message = it.message ?: "Snapshot operation failed"
            }.onSuccess {
                if (play) {
                    selected = null
                    onLoaded()
                } else {
                    timeline = it
                    message = success
                }
            }
        }
    }

    LaunchedEffect(sha) { perform {} }
    val prompt = confirm
    if (prompt != null) {
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text(prompt.title) },
            text = {
                Text(prompt.details, modifier = Modifier.verticalScroll(rememberScrollState()))
            },
            confirmButton = {
                TextButton(onClick = { confirm = null; prompt.action() }) { Text("Confirm") }
            },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("Cancel") } },
        )
        return
    }

    AlertDialog(
        onDismissRequest = { if (!busy) selected = null },
        title = { Text("Snapshots & rewind") },
        text = {
            Column(Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState())) {
                if (busy) Text("Working…")
                message?.let {
                    Text(it, color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
                }
                timeline?.let { current ->
                    Text("Snapshots require this engine version. Save in-game before updating.")
                    current.previews.forEach { (slot, result) ->
                        HorizontalDivider()
                        val preview = result.getOrNull()
                        Text(slot.label, style = MaterialTheme.typography.titleMedium)
                        if (preview == null) {
                            Text(result.exceptionOrNull()?.message ?: "Empty")
                        } else {
                            SnapshotPreview(preview)
                        }
                        val recovery = current.recovery[slot]
                        recovery?.exceptionOrNull()?.let {
                            Text("Previous copy unavailable. ${it.message.orEmpty()}")
                        }
                        recovery?.getOrNull()?.let { selection ->
                            Text("Previous copy", style = MaterialTheme.typography.labelLarge)
                            SnapshotPreview(selection.preview)
                            TextButton(enabled = !busy, onClick = {
                                confirm = SnapshotPrompt(
                                    "Recover ${slot.label}?",
                                    "Restore the previous copy to this slot and keep any damaged file. Your current game and cartridge save will stay unchanged.",
                                ) {
                                    perform(success = "${slot.label} recovered. Choose Load to play from it.") {
                                        session.recoverSlot(sha, selection)
                                    }
                                }
                            }) { Text("Recover previous copy") }
                        }
                        Row(Modifier.fillMaxWidth()) {
                            if (slot != StateSlot.Resume && result.isSuccess) {
                                TextButton(enabled = !busy, onClick = {
                                    val save = { perform { session.saveSlot(sha, slot, preview?.generation) } }
                                    if (preview == null) save() else confirm = SnapshotPrompt(
                                        "Replace ${slot.label}?",
                                        "Save your current position in this slot? The existing snapshot will be replaced.",
                                        save,
                                    )
                                }) { Text("Save") }
                            }
                            if (preview != null) {
                                TextButton(enabled = !busy, onClick = {
                                    confirm = SnapshotPrompt("Load ${slot.label}?", loadWarning) {
                                        perform(play = true) { session.loadSlot(sha, slot, preview.generation) }
                                    }
                                }) { Text("Load") }
                            }
                        }
                    }
                    HorizontalDivider()
                    Text("Rewind", style = MaterialTheme.typography.titleMedium)
                    current.warning?.let { Text(it) }
                    if (current.canRewind) {
                        Text("This session only · 1 point every 120 frames · up to 8 MiB. Rewinding discards later points.")
                        TextButton(enabled = !busy, onClick = {
                            perform { session.configureRewind(sha, !current.enabled) }
                        }) { Text(if (current.enabled) "Turn off & clear" else "Enable rewind") }
                        listOf(1, 3, 6, 12).filter { it <= current.count }.forEach { steps ->
                            TextButton(enabled = !busy, onClick = {
                                confirm = SnapshotPrompt("Go back $steps point(s)?", loadWarning) {
                                    perform(play = true) { session.rewindFrames(sha, steps) }
                                }
                            }) { Text("Back $steps point(s)") }
                        }
                    } else Text("Unavailable for games larger than 2 MiB to limit capture delays.")
                }
            }
        },
        confirmButton = {
            TextButton(enabled = !busy, onClick = { selected = null }) { Text("Close") }
        },
    )
}
