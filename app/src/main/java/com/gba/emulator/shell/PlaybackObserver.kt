package com.gba.emulator.shell

import android.view.Window

/** In-process callbacks installed only by the lab application. No exported IPC. */
internal interface PlaybackObserver {
    var controls: PlaybackControls?
    var dialog: Window?
}

internal class PlaybackControls(
    val paused: Boolean,
    val active: Boolean,
    val audioFocus: Boolean,
    val pause: () -> Unit,
    val resume: () -> Unit,
    val configure: (PlaybackSpeedController.PlaybackSpeed, AudioPlaybackMode) -> Unit,
    val buttons: (Int) -> Unit,
)
