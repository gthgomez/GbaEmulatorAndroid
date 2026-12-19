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
import com.gba.emulator.shell.StateSlot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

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
    var message by remember(sha) { mutableStateOf<String?>(null) }
    var confirm by remember(sha) { mutableStateOf<Pair<String, () -> Unit>?>(null) }

    fun perform(play: Boolean = false, task: () -> Unit) {
        if (busy) return
        busy = true
        message = null
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    task()
                    if (play) null else session.timeline(sha)
                }
            }
            busy = false
            result.onFailure { message = it.message ?: "Snapshot operation failed" }
                .onSuccess {
                    if (play) {
                        selected = null
                        onLoaded()
                    } else timeline = it
                }
        }
    }

    LaunchedEffect(sha) { perform {} }
    val prompt = confirm
    if (prompt != null) {
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text(prompt.first) },
            text = {
                Text(if (prompt.first.startsWith("Replace")) {
                    "Save your current position in this slot? The existing snapshot will be replaced."
                } else {
                    "Loading an earlier point can roll back in-game progress. Your current cartridge data is backed up before loading."
                })
            },
            confirmButton = {
                TextButton(onClick = { confirm = null; prompt.second() }) { Text("Confirm") }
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
                message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                timeline?.let { current ->
                    Text("Snapshots require this engine version. Save in-game before updating.")
                    current.previews.forEach { (slot, result) ->
                        HorizontalDivider()
                        val preview = result.getOrNull()
                        Text(slot.label, style = MaterialTheme.typography.titleMedium)
                        if (preview == null) {
                            Text(result.exceptionOrNull()?.message ?: "Empty")
                        } else {
                            preview.image?.let { pixels ->
                                Image(remember(pixels) { Rgb565Framebuffer.toImageBitmap(pixels) },
                                    contentDescription = "${slot.label} preview", modifier = Modifier.width(120.dp))
                            }
                            Text("${DateFormat.getDateTimeInstance().format(Date(preview.savedAt))} · v${preview.schema}")
                        }
                        Row(Modifier.fillMaxWidth()) {
                            if (slot != StateSlot.Resume && result.isSuccess) {
                                TextButton(enabled = !busy, onClick = {
                                    val save = { perform { session.saveSlot(sha, slot, preview?.generation) } }
                                    if (preview == null) save() else confirm = "Replace ${slot.label}?" to save
                                }) { Text("Save") }
                            }
                            if (preview != null) {
                                TextButton(enabled = !busy, onClick = {
                                    confirm = "Load ${slot.label}?" to {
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
                                confirm = "Go back $steps point(s)?" to {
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
