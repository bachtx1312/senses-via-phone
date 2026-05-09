package com.svp.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.svp.MainActivity
import com.svp.audio.AudioCapture
import com.svp.audio.OpusEncoder
import com.svp.network.ServerStats
import com.svp.network.StreamServer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.concurrent.thread

class MicStreamService : Service() {

    private var captureThread: Thread? = null
    private var capture: AudioCapture? = null
    private var encoder: OpusEncoder? = null
    private val server = StreamServer()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startStreaming(intent)
            ACTION_STOP  -> stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun startStreaming(intent: Intent) {
        val sampleRate      = intent.getIntExtra(EXTRA_SAMPLE_RATE, 48_000)
        val noiseSuppress   = intent.getBooleanExtra(EXTRA_NOISE_SUPPRESSION, false)
        val agc             = intent.getBooleanExtra(EXTRA_AGC, false)
        val echoCancellation = intent.getBooleanExtra(EXTRA_ECHO_CANCELLATION, false)

        createNotificationChannel()
        val notif = buildNotification()
        startForeground(NOTIF_ID, notif)

        _state.value = ServiceState.RUNNING

        capture = AudioCapture(
            sampleRate            = sampleRate,
            enableNoiseSuppression = noiseSuppress,
            enableAgc             = agc,
            enableEchoCancellation = echoCancellation,
        )
        encoder = OpusEncoder(sampleRate)

        server.onConnected    = { _stats.value = server.stats }
        server.onDisconnected = { _stats.value = ServerStats() }
        server.start()

        val enc = encoder!!
        val cap = capture!!

        captureThread = thread(isDaemon = true, name = "svp-capture") {
            cap.start { pcm ->
                val opus = enc.encode(pcm)
                server.sendFrame(opus)
                _stats.value = server.stats
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        capture?.stop()
        captureThread?.join(500)
        encoder?.close()
        server.stop()
        _state.value = ServiceState.STOPPED
        _stats.value  = ServerStats()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // region Notification
    private fun createNotificationChannel() {
        val ch = NotificationChannel(
            CHANNEL_ID, "SVP Microphone", NotificationManager.IMPORTANCE_LOW
        ).apply { description = "Phone microphone streaming" }
        getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
    }

    private fun buildNotification() = NotificationCompat.Builder(this, CHANNEL_ID)
        .setContentTitle("SVP — Streaming microphone")
        .setContentText("Tap to open")
        .setSmallIcon(android.R.drawable.ic_btn_speak_now)
        .setOngoing(true)
        .setContentIntent(
            PendingIntent.getActivity(
                this, 0,
                Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE,
            )
        )
        .addAction(
            android.R.drawable.ic_media_pause, "Stop",
            PendingIntent.getService(
                this, 1,
                Intent(this, MicStreamService::class.java).apply { action = ACTION_STOP },
                PendingIntent.FLAG_IMMUTABLE,
            )
        )
        .build()
    // endregion

    companion object {
        const val ACTION_START = "com.svp.START"
        const val ACTION_STOP  = "com.svp.STOP"

        const val EXTRA_SAMPLE_RATE        = "sampleRate"
        const val EXTRA_NOISE_SUPPRESSION  = "noiseSuppression"
        const val EXTRA_AGC                = "agc"
        const val EXTRA_ECHO_CANCELLATION  = "echoCancellation"

        private const val CHANNEL_ID = "svp_mic"
        private const val NOTIF_ID   = 1

        private val _state = MutableStateFlow(ServiceState.STOPPED)
        private val _stats = MutableStateFlow(ServerStats())

        val state: StateFlow<ServiceState> = _state
        val stats: StateFlow<ServerStats>  = _stats

        fun startIntent(ctx: Context, sampleRate: Int, noiseSuppress: Boolean, agc: Boolean, echo: Boolean) =
            Intent(ctx, MicStreamService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_SAMPLE_RATE, sampleRate)
                putExtra(EXTRA_NOISE_SUPPRESSION, noiseSuppress)
                putExtra(EXTRA_AGC, agc)
                putExtra(EXTRA_ECHO_CANCELLATION, echo)
            }
    }
}

enum class ServiceState { STOPPED, RUNNING }
