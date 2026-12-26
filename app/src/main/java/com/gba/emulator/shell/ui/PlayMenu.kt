package com.gba.emulator.shell.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.gba.emulator.shell.*
import com.gba.emulator.shell.R
import kotlin.math.roundToInt

private enum class Page { Pause, Touch, Gamepad, Restart }

@Composable
internal fun PlayMenu(
    session: EmulatorSession,
    ready: Boolean,
    stopped: Boolean,
    status: String,
    debugInfo: String,
    speed: PlaybackSpeedController.PlaybackSpeed,
    onSpeed: (PlaybackSpeedController.PlaybackSpeed) -> Unit,
    audio: AudioPlaybackMode,
    onAudio: (AudioPlaybackMode) -> Unit,
    integerScale: Boolean,
    onIntegerScale: (Boolean) -> Unit,
    lcdFilter: Boolean,
    onLcdFilter: (Boolean) -> Unit,
    wide: Boolean,
    touch: TouchProfile,
    onTouch: (TouchProfile) -> Unit,
    gamepad: ControllerProfile,
    onGamepad: (ControllerProfile) -> Unit,
    onResume: () -> Unit,
    onRestart: () -> Unit,
    onRestored: () -> Unit,
    onExit: () -> Unit,
) {
    var page by remember { mutableStateOf(Page.Pause) }
    fun back() {
        if (page != Page.Pause) page = Page.Pause else if (ready) onResume()
    }
    Dialog(onDismissRequest = ::back, properties = DialogProperties(
        dismissOnClickOutside = false, usePlatformDefaultWidth = false,
    )) {
        val view = androidx.compose.ui.platform.LocalView.current
        val observer = view.context.applicationContext as? PlaybackObserver
        if (observer != null) {
            DisposableEffect(view) {
                observer.dialog = (view.parent as? androidx.compose.ui.window.DialogWindowProvider)?.window
                onDispose { observer.dialog = null }
            }
        }
        MaterialTheme(colorScheme = FlowframeColorSchemes.dark) {
            Surface(
                modifier = Modifier.safeDrawingPadding().padding(8.dp).widthIn(max = 540.dp).fillMaxWidth(),
                shape = MaterialTheme.shapes.extraLarge,
            ) {
                BoxWithConstraints(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                    val stackTitle = maxWidth < 260.dp || LocalDensity.current.fontScale >= 1.4f
                    val scrollHeader = stackTitle || maxHeight < 240.dp
                    val previewHeight = minOf(272.dp, maxHeight * 0.5f)
                    val heading = when (page) {
                        Page.Pause -> if (stopped) "Stopped" else "Paused"
                        Page.Touch -> if (wide) "Landscape" else "Portrait"
                        Page.Gamepad -> "Controller"
                        Page.Restart -> "Restart game?"
                    }
                    // A fixed, wrapped heading must never displace the scrolling body.
                    val scroll = key(page) { rememberScrollState() }
                    Column(if (scrollHeader) Modifier.verticalScroll(scroll) else Modifier) {
                        if (stackTitle) Text(heading, style = MaterialTheme.typography.titleMedium)
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                            if (stackTitle) Spacer(Modifier.weight(1f))
                            else Text(heading, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                            if (page == Page.Pause) {
                                IconButton(onClick = { page = Page.Restart }, enabled = ready) {
                                    Icon(Icons.Default.Refresh, stringResource(R.string.restart_game))
                                }
                            }
                            Button(onClick = ::back, enabled = ready) {
                                Text(if (page == Page.Pause) {
                                    if (stopped) "Close" else "Resume"
                                } else "Back")
                            }
                        }
                        Column(
                            (if (scrollHeader) Modifier else Modifier.verticalScroll(scroll))
                                .fillMaxWidth().padding(vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            when (page) {
                                Page.Pause -> {
                                    if (!ready) LinearProgressIndicator(Modifier.fillMaxWidth())
                                    if (status.isNotBlank()) Text(status, color = MaterialTheme.colorScheme.error)
                                    OutlinedButton(onClick = onExit, enabled = ready, modifier = Modifier.fillMaxWidth()) {
                                        Text("Return to library")
                                    }
                                    SpeedSelectorRow(speed, onSpeed)
                                    StateSlotsButton(session = session, enabled = ready) { onRestored() }
                                    Text("Audio", style = MaterialTheme.typography.titleSmall)
                                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        for (choice in AudioPlaybackMode.entries) {
                                            FilterChip(audio == choice, { onAudio(choice) }, label = {
                                                Text(when (choice) {
                                                    AudioPlaybackMode.Sync -> "Sync"
                                                    AudioPlaybackMode.SteadyMusic -> stringResource(R.string.game_steady_music)
                                                    AudioPlaybackMode.Mute -> "Mute"
                                                })
                                            })
                                        }
                                    }
                                    if (audio == AudioPlaybackMode.SteadyMusic) Text(stringResource(R.string.game_steady_music_helper))
                                    Toggle("Integer scaling", integerScale, onIntegerScale)
                                    Toggle("LCD filter", lcdFilter, onLcdFilter)
                                    OutlinedButton(onClick = { page = Page.Touch }, modifier = Modifier.fillMaxWidth()) {
                                        Text("Touch layout & feedback")
                                    }
                                    OutlinedButton(onClick = { page = Page.Gamepad }, modifier = Modifier.fillMaxWidth()) {
                                        Text("Controller mapping")
                                    }
                                    if (debugInfo.isNotEmpty()) Text(debugInfo, style = MaterialTheme.typography.bodySmall)
                                }
                                Page.Touch -> TouchSettings(wide, touch, previewHeight, onTouch)
                                Page.Gamepad -> PadSettings(gamepad, onGamepad)
                                Page.Restart -> {
                                    Text("Return to the game’s startup screen? Any unsaved progress will be lost.")
                                    Button(enabled = ready, onClick = { page = Page.Pause; onRestart() }) { Text("Restart now") }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Toggle(label: String, enabled: Boolean, change: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Switch(enabled, change, modifier = Modifier.semantics { contentDescription = label })
    }
}

@Composable
private fun Adjustment(label: String, value: Float, range: ClosedFloatingPointRange<Float>, change: (Float) -> Unit) {
    Text("$label · ${(value * 100).roundToInt()}%")
    Slider(value, change, valueRange = range, modifier = Modifier.semantics { contentDescription = label })
}

@Composable
private fun TouchSettings(wide: Boolean, touch: TouchProfile, previewHeight: Dp, change: (TouchProfile) -> Unit) {
    Toggle("Show touch controls", touch.visible) { change(touch.copy(visible = it)) }
    Text("Try the layout here. Preview taps do not reach your game.")
    TouchGameControls(
        touch, {}, Modifier.fillMaxWidth().height(previewHeight).background(FlowframeColors.PlayStageBlack),
        preview = true,
    )
    Text("Haptic feedback")
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (mode in Feedback.entries) {
            FilterChip(mode == touch.feedback, { change(touch.copy(feedback = mode)) }, label = { Text(mode.name) })
        }
    }
    Adjustment("Button size", touch.size, 0.9f..1.4f) { change(touch.copy(size = it)) }
    Adjustment("Distance from edge", touch.inset, 0f..1f) { change(touch.copy(inset = it)) }
    Adjustment("Vertical position", touch.height, 0f..1f) { change(touch.copy(height = it)) }
    Adjustment("Opacity", touch.opacity, 0.35f..1f) { change(touch.copy(opacity = it)) }
    TextButton(onClick = { change(TouchProfile.defaults(wide)) }) { Text("Reset layout") }
}

@Composable
private fun PadSettings(profile: ControllerProfile, change: (ControllerProfile) -> Unit) {
    Text("USB and Bluetooth · Choose a physical key for each GBA button. Assigned keys swap places. The hat follows D-pad mapping. The left stick always moves.")
    Adjustment("Stick dead zone", profile.deadZone, 0.15f..0.8f) { change(profile.copy(deadZone = it)) }
    for (button in PadKey.entries.filter { it.defaultBit != 0 }) {
        var expanded by remember { mutableStateOf(false) }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("GBA ${button.label}", Modifier.weight(1f))
            Box {
                OutlinedButton(onClick = { expanded = true }) {
                    Text(profile.physicalKey(button.defaultBit).label)
                }
                DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                    for (key in PadKey.entries) {
                        DropdownMenuItem(text = { Text(key.label) }, onClick = {
                            expanded = false
                            change(profile.assign(button.defaultBit, key))
                        })
                    }
                }
            }
        }
    }
    TextButton(onClick = { change(ControllerProfile()) }) { Text("Reset controller") }
}
