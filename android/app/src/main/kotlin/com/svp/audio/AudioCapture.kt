package com.svp.audio

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor

class AudioCapture(
    val sampleRate: Int = 48_000,
    private val enableNoiseSuppression: Boolean = false,
    private val enableAgc: Boolean = false,
    private val enableEchoCancellation: Boolean = false,
) {
    /** 20 ms frame size in samples for the configured Opus-compatible sample rate. */
    val samplesPerFrame: Int = sampleRate / 50
    val bytesPerFrame: Int = samplesPerFrame * 2

    @Volatile private var running = false

    private var record: AudioRecord? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var agc: AutomaticGainControl? = null
    private var echoCanceler: AcousticEchoCanceler? = null

    /**
     * Blocks the calling thread, emitting one [bytesPerFrame]-byte PCM frame per call to
     * [onFrame]. Returns when [stop] is called.
     */
    fun start(onFrame: (ByteArray) -> Unit) {
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        // Keep at least 4 frames in the hardware buffer to avoid overruns.
        val bufSize = maxOf(minBuf, bytesPerFrame * 4)

        val rec = AudioRecord(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            bufSize,
        )
        record = rec

        if (enableNoiseSuppression && NoiseSuppressor.isAvailable()) {
            noiseSuppressor = NoiseSuppressor.create(rec.audioSessionId)?.apply { enabled = true }
        }
        if (enableAgc && AutomaticGainControl.isAvailable()) {
            agc = AutomaticGainControl.create(rec.audioSessionId)?.apply { enabled = true }
        }
        if (enableEchoCancellation && AcousticEchoCanceler.isAvailable()) {
            echoCanceler = AcousticEchoCanceler.create(rec.audioSessionId)?.apply { enabled = true }
        }

        rec.startRecording()
        running = true

        val frame = ByteArray(bytesPerFrame)
        while (running) {
            var offset = 0
            // AudioRecord.read() may return fewer bytes than requested; loop until full frame.
            while (offset < bytesPerFrame && running) {
                val n = rec.read(frame, offset, bytesPerFrame - offset)
                if (n > 0) offset += n
            }
            if (running) onFrame(frame.copyOf())
        }
    }

    fun stop() {
        running = false
        noiseSuppressor?.release()
        agc?.release()
        echoCanceler?.release()
        runCatching { record?.stop() }
        runCatching { record?.release() }
        record = null
    }
}
