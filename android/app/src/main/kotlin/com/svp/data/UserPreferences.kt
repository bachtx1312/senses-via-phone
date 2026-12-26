package com.svp.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.svp.audio.OpusEncoder
import kotlinx.coroutines.flow.map

private val Context.dataStore by preferencesDataStore("svp_prefs")

class UserPreferences(private val ctx: Context) {

    data class Settings(
        val enableAudio: Boolean          = true,
        val enableVideo: Boolean          = false,
        val sampleRate: Int               = 48_000,
        val noiseSuppression: Boolean     = false,
        val agc: Boolean                  = false,
        val echoCancellation: Boolean     = false,
        val useFrontCamera: Boolean       = false,
        val videoWidth: Int               = 1280,
        val videoHeight: Int              = 720,
        val videoFps: Int                 = 30,
        val videoBitrateMbps: Int         = 3,
        val videoRotationDegrees: Int     = -1,
        val torchEnabled: Boolean         = false,
    )

    val settings = ctx.dataStore.data.map { p ->
        val savedRate = p[KEY_SAMPLE_RATE] ?: 48_000
        val safeRate = if (savedRate in OpusEncoder.VALID_SAMPLE_RATES) savedRate else 48_000
        Settings(
            enableAudio          = p[KEY_ENABLE_AUDIO] ?: true,
            enableVideo          = p[KEY_ENABLE_VIDEO] ?: false,
            sampleRate           = safeRate,
            noiseSuppression     = p[KEY_NOISE_SUPPRESS] ?: false,
            agc                  = p[KEY_AGC] ?: false,
            echoCancellation     = p[KEY_ECHO_CANCEL] ?: false,
            useFrontCamera       = p[KEY_USE_FRONT_CAMERA] ?: false,
            videoWidth           = p[KEY_VIDEO_WIDTH] ?: 1280,
            videoHeight          = p[KEY_VIDEO_HEIGHT] ?: 720,
            videoFps             = p[KEY_VIDEO_FPS] ?: 30,
            videoBitrateMbps     = p[KEY_VIDEO_BITRATE_MBPS] ?: 3,
            videoRotationDegrees = p[KEY_VIDEO_ROTATION_DEG] ?: -1,
            torchEnabled         = p[KEY_TORCH_ENABLED] ?: false,
        )
    }

    suspend fun setEnableAudio(on: Boolean) {
        ctx.dataStore.edit { it[KEY_ENABLE_AUDIO] = on }
    }
    suspend fun setEnableVideo(on: Boolean) {
        ctx.dataStore.edit { it[KEY_ENABLE_VIDEO] = on }
    }
    suspend fun setSampleRate(hz: Int) {
        ctx.dataStore.edit { it[KEY_SAMPLE_RATE] = hz }
    }
    suspend fun setNoiseSuppression(on: Boolean) {
        ctx.dataStore.edit { it[KEY_NOISE_SUPPRESS] = on }
    }
    suspend fun setAgc(on: Boolean) {
        ctx.dataStore.edit { it[KEY_AGC] = on }
    }
    suspend fun setEchoCancellation(on: Boolean) {
        ctx.dataStore.edit { it[KEY_ECHO_CANCEL] = on }
    }
    suspend fun setUseFrontCamera(front: Boolean) {
        ctx.dataStore.edit { it[KEY_USE_FRONT_CAMERA] = front }
    }
    suspend fun setVideoResolution(width: Int, height: Int) {
        ctx.dataStore.edit {
            it[KEY_VIDEO_WIDTH] = width
            it[KEY_VIDEO_HEIGHT] = height
        }
    }
    suspend fun setVideoFps(fps: Int) {
        ctx.dataStore.edit { it[KEY_VIDEO_FPS] = fps }
    }
    suspend fun setVideoBitrateMbps(mbps: Int) {
        ctx.dataStore.edit { it[KEY_VIDEO_BITRATE_MBPS] = mbps }
    }
    suspend fun setVideoRotationDegrees(deg: Int) {
        ctx.dataStore.edit { it[KEY_VIDEO_ROTATION_DEG] = deg }
    }
    suspend fun setTorchEnabled(on: Boolean) {
        ctx.dataStore.edit { it[KEY_TORCH_ENABLED] = on }
    }

    companion object {
        private val KEY_ENABLE_AUDIO       = booleanPreferencesKey("enable_audio")
        private val KEY_ENABLE_VIDEO       = booleanPreferencesKey("enable_video")
        private val KEY_SAMPLE_RATE        = intPreferencesKey("sample_rate")
        private val KEY_NOISE_SUPPRESS     = booleanPreferencesKey("noise_suppress")
        private val KEY_AGC                = booleanPreferencesKey("agc")
        private val KEY_ECHO_CANCEL        = booleanPreferencesKey("echo_cancel")
        private val KEY_USE_FRONT_CAMERA   = booleanPreferencesKey("use_front_camera")
        private val KEY_VIDEO_WIDTH        = intPreferencesKey("video_width")
        private val KEY_VIDEO_HEIGHT       = intPreferencesKey("video_height")
        private val KEY_VIDEO_FPS          = intPreferencesKey("video_fps")
        private val KEY_VIDEO_BITRATE_MBPS = intPreferencesKey("video_bitrate_mbps")
        private val KEY_VIDEO_ROTATION_DEG = intPreferencesKey("video_rotation_deg")
        private val KEY_TORCH_ENABLED      = booleanPreferencesKey("torch_enabled")
    }
}
