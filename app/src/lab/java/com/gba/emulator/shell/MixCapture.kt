package com.gba.emulator.shell

import android.Manifest
import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.*
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresApi
import kotlinx.coroutines.*
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Optional Android playback mix. No microphone fallback or capture of other UIDs. */
@RequiresApi(29)
class MixCapture : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private val watchdog = object : Runnable {
        override fun run() {
            if (!leased(true)) {
                refused = true
                releaseGrant()
            } else handler.postDelayed(this, 1000)
        }
    }
    private var projection: MediaProjection? = null
    private var reader: AudioRecord? = null
    private var worker: Thread? = null
    @Volatile private var recording = false
    @Volatile private var data: ByteArray? = null

    companion object {
        @Volatile private var service: MixCapture? = null
        @Volatile var refused = false
        private var activeGrant: ((Boolean) -> Boolean)? = null
        private fun leased(focus: Boolean = false) = activeGrant?.invoke(focus) == true
        val granted get() = service != null && leased()

        fun releaseGrant() {
            activeGrant = null
            service?.stopSelf()
            service = null
        }
        fun begin(ms: Int) = service?.startReading(ms) ?: false
        fun end() = checkNotNull(service).finishReading()

        fun register(activity: MainActivity, lease: (Boolean) -> Boolean): () -> Unit {
            val capture = activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
                if (activeGrant === lease && leased() && it.resultCode == Activity.RESULT_OK && it.data != null) {
                    activity.startForegroundService(Intent(activity, MixCapture::class.java).putExtra("grant", it.data))
                } else refused = true
            }
            fun prompt() = capture.launch(activity.getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent())
            val permission = activity.registerForActivityResult(ActivityResultContracts.RequestPermission()) {
                if (it && activeGrant === lease && leased()) prompt() else refused = true
            }
            return {
                activeGrant = lease
                refused = false
                if (activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                    prompt()
                } else permission.launch(Manifest.permission.RECORD_AUDIO)
            }
        }
    }

    override fun onBind(intent: Intent?) = null
    @Suppress("DEPRECATION")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val channel = NotificationChannel("qa", "QA playback", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        startForeground(41, Notification.Builder(this, "qa").setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("Flowframe Lab playback capture").build())
        val grant = intent?.getParcelableExtra<Intent>("grant")
        if (grant == null || projection != null || !leased()) { stopSelf(); return START_NOT_STICKY }
        try {
            projection = getSystemService(MediaProjectionManager::class.java)
                .getMediaProjection(Activity.RESULT_OK, grant)!!
            projection!!.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() { service = null; refused = true; stopSelf() }
            }, Handler(mainLooper))
            service = this
            handler.postDelayed(watchdog, 1000)
        } catch (_: RuntimeException) { refused = true; stopSelf() }
        return START_NOT_STICKY
    }

    @Synchronized private fun startReading(ms: Int): Boolean {
        if (worker != null || projection == null || !leased(true)) return false
        val format = AudioFormat.Builder().setSampleRate(48000).setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build()
        val playback = AudioPlaybackCaptureConfiguration.Builder(projection!!)
            .addMatchingUid(android.os.Process.myUid()).addMatchingUsage(AudioAttributes.USAGE_GAME).build()
        val src = AudioRecord.Builder().setAudioFormat(format).setAudioPlaybackCaptureConfig(playback)
            .setBufferSizeInBytes(65536).build()
        try {
            src.startRecording()
            check(src.recordingState == AudioRecord.RECORDSTATE_RECORDING)
        } catch (e: RuntimeException) {
            src.release()
            throw e
        }
        reader = src
        val buffer = ByteArray(56 + (ms + 400) * 192)
        data = null
        recording = true
        worker = Thread({
            val start = System.nanoTime()
            var used = 56
            var first = 0L
            var last = 0L
            var calls = 0L
            var burst = 0L
            var failed = false
            while (recording && used < buffer.size) {
                val n = src.read(buffer, used, minOf(4096, buffer.size - used))
                if (n <= 0) {
                    failed = recording
                    break
                }
                last = System.nanoTime()
                if (calls == 0L) first = last
                used += n
                calls++
                burst = maxOf(burst, n / 4L)
            }
            val end = System.nanoTime()
            ByteBuffer.wrap(buffer).order(ByteOrder.LITTLE_ENDIAN).apply {
                putLong(start); putLong(end); putLong(first); putLong(last)
                putLong(calls); putLong(burst); putLong(if (failed || used == buffer.size) 1L else 0L)
            }
            data = buffer.copyOf(used)
        }, "QA-playback").apply { start() }
        return true
    }

    @Synchronized private fun finishReading(): ByteArray {
        recording = false
        reader?.stop()
        worker?.join(1500)
        reader?.release()
        reader = null
        worker = null
        return checkNotNull(data)
    }

    override fun onDestroy() {
        handler.removeCallbacks(watchdog)
        if (service === this) service = null
        if (reader != null) runCatching { finishReading() }
        projection?.stop()
        super.onDestroy()
    }
}
