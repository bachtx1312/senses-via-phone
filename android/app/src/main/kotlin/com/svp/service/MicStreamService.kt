package com.svp.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.svp.MainActivity
import com.svp.audio.AudioCapture
import com.svp.audio.OpusEncoder
import com.svp.data.UserPreferences
import com.svp.network.ServerStats
import com.svp.network.StreamServer
import com.svp.video.VideoCapture
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.concurrent.thread

private const val TAG = "MicStreamService"

class MicStreamService : Service() {

    private var captureThread: Thread? = null
    private var capture: AudioCapture? = null
    private var encoder: OpusEncoder? = null
    private var videoCapture: VideoCapture? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private val server = StreamServer()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START         -> startStreaming(intent)
            ACTION_SET_TORCH     -> {
                val enabled = intent.getBooleanExtra(EXTRA_TORCH_ENABLED, false)
                videoCapture?.setTorch(enabled)
            }
            ACTION_TRIGGER_FOCUS -> videoCapture?.triggerFocus()
            ACTION_STOP          -> stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun startStreaming(intent: Intent) {
        stopActivePipelines()

        val enableAudio      = intent.getBooleanExtra(EXTRA_ENABLE_AUDIO, true)
        val enableVideo      = intent.getBooleanExtra(EXTRA_ENABLE_VIDEO, false)
        val sampleRate       = intent.getIntExtra(EXTRA_SAMPLE_RATE, 48_000)
        val noiseSuppress    = intent.getBooleanExtra(EXTRA_NOISE_SUPPRESSION, false)
        val agc              = intent.getBooleanExtra(EXTRA_AGC, false)
        val echoCancellation = intent.getBooleanExtra(EXTRA_ECHO_CANCELLATION, false)
        val useFrontCamera   = intent.getBooleanExtra(EXTRA_USE_FRONT_CAMERA, false)
        val videoWidth       = intent.getIntExtra(EXTRA_VIDEO_WIDTH, 1280)
        val videoHeight      = intent.getIntExtra(EXTRA_VIDEO_HEIGHT, 720)
        val videoFps         = intent.getIntExtra(EXTRA_VIDEO_FPS, 30)
        val videoBitrateBps  = intent.getIntExtra(EXTRA_VIDEO_BITRATE_BPS, 3_000_000)
        val videoRotationDeg = intent.getIntExtra(EXTRA_VIDEO_ROTATION_DEG, -1)
        val torchEnabled     = intent.getBooleanExtra(EXTRA_TORCH_ENABLED, false) && !useFrontCamera

        if (!enableAudio && !enableVideo) {
            _lastError.value = "Enable at least Microphone or Camera before starting."
            stopSelf()
            return
        }

        _lastError.value = null
        createNotificationChannel()
        val notif = buildNotification(enableAudio, enableVideo)

        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            var types = 0
            if (enableAudio) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            if (enableVideo) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            types
        } else {
            0
        }

        try {
            ServiceCompat.startForeground(this, NOTIF_ID, notif, fgsType)
        } catch (e: Exception) {
            Log.e(TAG, "startForeground failed: ${e.message}", e)
            _lastError.value = "Failed to start foreground service: ${e.message}"
            stopSelf()
            return
        }

        acquireWakeLock()

        server.onConnected       = { _stats.value = server.stats }
        server.onDisconnected    = { _stats.value = ServerStats() }
        server.onStatsChanged    = { _stats.value = it }
        server.onRequestKeyFrame = { videoCapture?.requestKeyFrame() }
        server.start()

        try {
            if (enableAudio) {
                val cap = AudioCapture(
                    sampleRate             = sampleRate,
                    enableNoiseSuppression = noiseSuppress,
                    enableAgc              = agc,
                    enableEchoCancellation = echoCancellation,
                )
                val enc = OpusEncoder(sampleRate)
                capture = cap
                encoder = enc

                captureThread = thread(isDaemon = true, name = "svp-capture") {
                    try {
                        cap.start { pcm ->
                            val opus = enc.encode(pcm)
                            server.sendFrame(opus)
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Audio capture error: ${e.message}", e)
                        _lastError.value = "Audio error: ${e.message}"
                    }
                }
            }

            if (enableVideo) {
                val vc = VideoCapture(
                    context                 = applicationContext,
                    requestedWidth          = videoWidth,
                    requestedHeight         = videoHeight,
                    requestedFps            = videoFps,
                    bitrateBps              = videoBitrateBps,
                    useFrontCamera          = useFrontCamera,
                    rotationOverrideDegrees = videoRotationDeg,
                    initialTorchEnabled     = torchEnabled,
                )
                videoCapture = vc
                vc.start { nalData, flags, rotQuarters ->
                    server.sendVideoFrame(nalData, flags, rotQuarters)
                }
            }

            _state.value = ServiceState.RUNNING
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start streaming pipelines: ${e.message}", e)
            _lastError.value = "Start failed: ${e.message}"
            stopSelf()
        }
    }

    private fun acquireWakeLock() {
        runCatching {
            val pm = getSystemService(PowerManager::class.java)
            val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "svp:stream").apply {
                setReferenceCounted(false)
                acquire(12 * 60 * 60 * 1000L) // 12 hours safety cap
            }
            wakeLock = wl
        }
    }

    private fun stopActivePipelines() {
        capture?.stop()
        capture = null
        captureThread?.join(500)
        captureThread = null
        runCatching { encoder?.close() }
        encoder = null

        videoCapture?.stop()
        videoCapture = null
    }

    override fun onDestroy() {
        super.onDestroy()
        stopActivePipelines()
        server.stop()
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        wakeLock = null
        _state.value = ServiceState.STOPPED
        _stats.value = ServerStats()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // region Notification
    private fun createNotificationChannel() {
        val ch = NotificationChannel(
            CHANNEL_ID, "SVP Streaming", NotificationManager.IMPORTANCE_LOW
        ).apply { description = "Phone microphone and camera streaming" }
        getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
    }

    private fun buildNotification(audio: Boolean, video: Boolean) =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(
                when {
                    audio && video -> "SVP — Streaming mic & camera"
                    video          -> "SVP — Streaming camera"
                    else           -> "SVP — Streaming microphone"
                }
            )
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
        const val ACTION_START         = "com.svp.START"
        const val ACTION_SET_TORCH     = "com.svp.SET_TORCH"
        const val ACTION_TRIGGER_FOCUS = "com.svp.TRIGGER_FOCUS"
        const val ACTION_STOP          = "com.svp.STOP"

        const val EXTRA_ENABLE_AUDIO       = "enableAudio"
        const val EXTRA_ENABLE_VIDEO       = "enableVideo"
        const val EXTRA_SAMPLE_RATE        = "sampleRate"
        const val EXTRA_NOISE_SUPPRESSION  = "noiseSuppression"
        const val EXTRA_AGC                = "agc"
        const val EXTRA_ECHO_CANCELLATION  = "echoCancellation"
        const val EXTRA_USE_FRONT_CAMERA   = "useFrontCamera"
        const val EXTRA_VIDEO_WIDTH        = "videoWidth"
        const val EXTRA_VIDEO_HEIGHT       = "videoHeight"
        const val EXTRA_VIDEO_FPS          = "videoFps"
        const val EXTRA_VIDEO_BITRATE_BPS  = "videoBitrateBps"
        const val EXTRA_VIDEO_ROTATION_DEG = "videoRotationDeg"
        const val EXTRA_TORCH_ENABLED      = "torchEnabled"

        private const val CHANNEL_ID = "svp_mic"
        private const val NOTIF_ID   = 1

        private val _state     = MutableStateFlow(ServiceState.STOPPED)
        private val _stats     = MutableStateFlow(ServerStats())
        private val _lastError = MutableStateFlow<String?>(null)

        val state: StateFlow<ServiceState>  = _state
        val stats: StateFlow<ServerStats>   = _stats
        val lastError: StateFlow<String?>   = _lastError

        fun startIntent(ctx: Context, settings: UserPreferences.Settings) =
            Intent(ctx, MicStreamService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_ENABLE_AUDIO, settings.enableAudio)
                putExtra(EXTRA_ENABLE_VIDEO, settings.enableVideo)
                putExtra(EXTRA_SAMPLE_RATE, settings.sampleRate)
                putExtra(EXTRA_NOISE_SUPPRESSION, settings.noiseSuppression)
                putExtra(EXTRA_AGC, settings.agc)
                putExtra(EXTRA_ECHO_CANCELLATION, settings.echoCancellation)
                putExtra(EXTRA_USE_FRONT_CAMERA, settings.useFrontCamera)
                putExtra(EXTRA_VIDEO_WIDTH, settings.videoWidth)
                putExtra(EXTRA_VIDEO_HEIGHT, settings.videoHeight)
                putExtra(EXTRA_VIDEO_FPS, settings.videoFps)
                putExtra(EXTRA_VIDEO_BITRATE_BPS, settings.videoBitrateMbps * 1_000_000)
                putExtra(EXTRA_VIDEO_ROTATION_DEG, settings.videoRotationDegrees)
                putExtra(EXTRA_TORCH_ENABLED, settings.torchEnabled)
            }

        fun setTorchIntent(ctx: Context, enabled: Boolean) =
            Intent(ctx, MicStreamService::class.java).apply {
                action = ACTION_SET_TORCH
                putExtra(EXTRA_TORCH_ENABLED, enabled)
            }

        fun triggerFocusIntent(ctx: Context) =
            Intent(ctx, MicStreamService::class.java).apply {
                action = ACTION_TRIGGER_FOCUS
            }
    }
}

enum class ServiceState { STOPPED, RUNNING }
