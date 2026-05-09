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
    companion object {
        // 20 ms at 48 kHz = 960 samples; 2 bytes per sample (PCM 16-bit mono)
        const val SAMPLES_PER_FRAME = 960
        const val BYTES_PER_FRAME = SAMPLES_PER_FRAME * 2
    }

    @Volatile private var running = false

    private var record: AudioRecord? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var agc: AutomaticGainControl? = null
    private var echoCanceler: AcousticEchoCanceler? = null

    /**
     * Blocks the calling thread, emitting one [BYTES_PER_FRAME]-byte PCM frame per call to
     * [onFrame]. Returns when [stop] is called.
     */
    fun start(onFrame: (ByteArray) -> Unit) {
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        // Keep at least 4 frames in the hardware buffer to avoid overruns.
        val bufSize = maxOf(minBuf, BYTES_PER_FRAME * 4)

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

        val frame = ByteArray(BYTES_PER_FRAME)
        while (running) {
            var offset = 0
            // AudioRecord.read() may return fewer bytes than requested; loop until full frame.
            while (offset < BYTES_PER_FRAME && running) {
                val n = rec.read(frame, offset, BYTES_PER_FRAME - offset)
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
        record?.apply { stop(); release() }
        record = null
    }
}
