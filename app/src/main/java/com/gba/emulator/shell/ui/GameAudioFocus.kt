package com.gba.emulator.shell.ui

import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext

/** Focus callbacks only update desired state. The gameplay worker alone owns the Oboe stream. */
@Composable
internal fun rememberGameAudioFocus(wanted: Boolean): Boolean {
    val context = LocalContext.current
    var granted by remember(context, wanted) { mutableStateOf(false) }
    DisposableEffect(context, wanted) {
        val manager = context.getSystemService(AudioManager::class.java)
        if (!wanted || manager == null) return@DisposableEffect onDispose {}
        var attached = true
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_GAME)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build())
            .setAcceptsDelayedFocusGain(true)
            .setWillPauseWhenDucked(true)
            .setOnAudioFocusChangeListener({ event ->
                if (attached) granted = event == AudioManager.AUDIOFOCUS_GAIN
            }, Handler(Looper.getMainLooper()))
            .build()
        granted = manager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        onDispose {
            attached = false
            manager.abandonAudioFocusRequest(request)
        }
    }
    return granted
}
