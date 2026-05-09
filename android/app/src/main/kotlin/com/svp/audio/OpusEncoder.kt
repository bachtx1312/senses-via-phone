package com.svp.audio

/**
 * Thin Kotlin wrapper around the native libopus encoder.
 *
 * Setup: the opus source tree must live at app/src/main/cpp/opus/ (git submodule).
 * Run: git submodule add https://gitlab.xiph.org/xiph/opus.git android/app/src/main/cpp/opus
 */
class OpusEncoder(sampleRate: Int = 48_000) : AutoCloseable {

    private val handle: Long
    private val outputBuf = ByteArray(4096)

    init {
        handle = nativeCreate(sampleRate, CHANNELS, APPLICATION_VOIP)
        check(handle != 0L) { "Failed to create native Opus encoder" }
        nativeSetBitrate(handle, DEFAULT_BITRATE_BPS)
        nativeSetComplexity(handle, DEFAULT_COMPLEXITY)
    }

    /**
     * Encodes one 20 ms PCM frame (960 samples, little-endian signed 16-bit) into Opus.
     * Returns a [ByteArray] containing the encoded packet; length varies per frame.
     */
    fun encode(pcm: ByteArray): ByteArray {
        require(pcm.size == AudioCapture.BYTES_PER_FRAME) {
            "Expected ${AudioCapture.BYTES_PER_FRAME} bytes, got ${pcm.size}"
        }
        val shorts = ShortArray(AudioCapture.SAMPLES_PER_FRAME) { i ->
            (pcm[i * 2].toInt() and 0xFF or (pcm[i * 2 + 1].toInt() shl 8)).toShort()
        }
        val encoded = nativeEncode(handle, shorts, AudioCapture.SAMPLES_PER_FRAME, outputBuf, outputBuf.size)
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
        private const val CHANNELS = 1
        private const val APPLICATION_VOIP = 2048  // OPUS_APPLICATION_VOIP
        private const val DEFAULT_BITRATE_BPS = 32_000
        private const val DEFAULT_COMPLEXITY = 5   // 0-10; 5 is a good RT balance

        init {
            System.loadLibrary("svp_audio")
        }
    }
}
