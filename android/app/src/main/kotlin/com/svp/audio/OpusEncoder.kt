package com.svp.audio

/**
 * Thin Kotlin wrapper around the native libopus encoder.
 *
 * Setup: the opus source tree must live at app/src/main/cpp/opus/ (git submodule).
 * Run: git submodule update --init
 */
class OpusEncoder(val sampleRate: Int = 48_000) : AutoCloseable {

    private val samplesPerFrame: Int = sampleRate / 50
    private val bytesPerFrame: Int = samplesPerFrame * 2

    private val handle: Long
    private val outputBuf = ByteArray(4096)

    init {
        require(sampleRate in VALID_SAMPLE_RATES) {
            "Unsupported Opus sample rate: $sampleRate (valid: $VALID_SAMPLE_RATES)"
        }
        handle = nativeCreate(sampleRate, CHANNELS, APPLICATION_VOIP)
        check(handle != 0L) { "Failed to create native Opus encoder" }
        nativeSetBitrate(handle, DEFAULT_BITRATE_BPS)
        nativeSetComplexity(handle, DEFAULT_COMPLEXITY)
    }

    /**
     * Encodes one 20 ms PCM frame (little-endian signed 16-bit mono) into Opus.
     * Returns a [ByteArray] containing the encoded packet; length varies per frame.
     */
    fun encode(pcm: ByteArray): ByteArray {
        require(pcm.size == bytesPerFrame) {
            "Expected $bytesPerFrame bytes, got ${pcm.size}"
        }
        val shorts = ShortArray(samplesPerFrame) { i ->
            (pcm[i * 2].toInt() and 0xFF or (pcm[i * 2 + 1].toInt() shl 8)).toShort()
        }
        val encoded = nativeEncode(handle, shorts, samplesPerFrame, outputBuf, outputBuf.size)
        check(encoded > 0) { "Opus encode failed: $encoded" }
        return outputBuf.copyOf(encoded)
    }

    override fun close() = nativeDestroy(handle)

    // region JNI
    private external fun nativeCreate(sampleRate: Int, channels: Int, application: Int): Long
    private external fun nativeDestroy(handle: Long)
    private external fun nativeEncode(
        handle: Long,
        pcm: ShortArray,
        frameSize: Int,
        output: ByteArray,
        maxOutputLen: Int,
    ): Int
    private external fun nativeSetBitrate(handle: Long, bitrate: Int)
    private external fun nativeSetComplexity(handle: Long, complexity: Int)
    // endregion

    companion object {
        val VALID_SAMPLE_RATES = setOf(8_000, 12_000, 16_000, 24_000, 48_000)

        private const val CHANNELS = 1
        private const val APPLICATION_VOIP = 2048  // OPUS_APPLICATION_VOIP
        private const val DEFAULT_BITRATE_BPS = 32_000
        private const val DEFAULT_COMPLEXITY = 5   // 0-10; 5 is a good RT balance

        init {
            System.loadLibrary("svp_audio")
        }
    }
}
