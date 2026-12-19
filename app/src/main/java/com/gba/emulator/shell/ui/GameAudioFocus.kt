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

/** Main-thread state for one Android request. A permanent loss requires an
 * explicit new request (resume or unmute), even if a stale GAIN arrives. */
internal class AudioFocusLease {
    private var attached = true

    fun initial(result: Int): Boolean {
        if (result == AudioManager.AUDIOFOCUS_REQUEST_FAILED) close()
        return attached && result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    fun change(event: Int): Boolean {
        if (event == AudioManager.AUDIOFOCUS_LOSS) close()
        return attached && event == AudioManager.AUDIOFOCUS_GAIN
    }

    fun close() { attached = false }
}

/** Focus callbacks only update desired state. The gameplay worker alone owns the Oboe stream. */
@Composable
internal fun rememberGameAudioFocus(wanted: Boolean): Boolean {
    val context = LocalContext.current
    var granted by remember(context, wanted) { mutableStateOf(false) }
    DisposableEffect(context, wanted) {
        val manager = context.getSystemService(AudioManager::class.java)
        if (!wanted || manager == null) return@DisposableEffect onDispose {}
        val lease = AudioFocusLease()
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_GAME)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build())
            .setAcceptsDelayedFocusGain(true)
            .setWillPauseWhenDucked(true)
            .setOnAudioFocusChangeListener({ event ->
                granted = lease.change(event)
            }, Handler(Looper.getMainLooper()))
            .build()
        granted = lease.initial(manager.requestAudioFocus(request))
        onDispose {
            lease.close()
            manager.abandonAudioFocusRequest(request)
        }
    }
    return granted
}
