package com.svp.ui

import android.app.Application
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.svp.data.UserPreferences
import com.svp.service.MicStreamService
import com.svp.service.ServiceState
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class MainViewModel(app: Application) : AndroidViewModel(app) {

    private val prefs = UserPreferences(app)

    val serviceState = MicStreamService.state
        .stateIn(viewModelScope, SharingStarted.Eagerly, ServiceState.STOPPED)

    val stats = MicStreamService.stats
        .stateIn(viewModelScope, SharingStarted.Eagerly, com.svp.network.ServerStats())

    val lastError = MicStreamService.lastError
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val settings = prefs.settings
        .stateIn(viewModelScope, SharingStarted.Eagerly, UserPreferences.Settings())

    fun updateEnableAudio(ctx: Context, on: Boolean) {
        val next = settings.value.copy(enableAudio = on)
        viewModelScope.launch { prefs.setEnableAudio(on) }
        applyLiveIfRunning(ctx, next)
    }

    fun updateEnableVideo(ctx: Context, on: Boolean) {
        val next = settings.value.copy(enableVideo = on)
        viewModelScope.launch { prefs.setEnableVideo(on) }
        applyLiveIfRunning(ctx, next)
    }

    fun flipCamera(ctx: Context) {
        val nextFront = !settings.value.useFrontCamera
        val nextTorch = if (nextFront) false else settings.value.torchEnabled
        val next = settings.value.copy(useFrontCamera = nextFront, torchEnabled = nextTorch)
        viewModelScope.launch {
            prefs.setUseFrontCamera(nextFront)
            if (nextFront) prefs.setTorchEnabled(false)
        }
        if (next.enableVideo) {
            applyLiveIfRunning(ctx, next)
        }
    }

    fun toggleTorch(ctx: Context) {
        if (settings.value.useFrontCamera) return
        val nextTorch = !settings.value.torchEnabled
        viewModelScope.launch { prefs.setTorchEnabled(nextTorch) }
        if (serviceState.value == ServiceState.RUNNING && settings.value.enableVideo) {
            ctx.startService(MicStreamService.setTorchIntent(ctx, nextTorch))
        }
    }

    fun triggerFocus(ctx: Context) {
        if (serviceState.value == ServiceState.RUNNING && settings.value.enableVideo) {
            ctx.startService(MicStreamService.triggerFocusIntent(ctx))
        }
    }

    fun updateSampleRate(hz: Int)               { viewModelScope.launch { prefs.setSampleRate(hz) } }
    fun updateNoiseSuppression(on: Boolean)     { viewModelScope.launch { prefs.setNoiseSuppression(on) } }
    fun updateAgc(on: Boolean)                  { viewModelScope.launch { prefs.setAgc(on) } }
    fun updateEchoCancellation(on: Boolean)     { viewModelScope.launch { prefs.setEchoCancellation(on) } }
    fun updateUseFrontCamera(front: Boolean) {
        viewModelScope.launch {
            prefs.setUseFrontCamera(front)
            if (front) prefs.setTorchEnabled(false)
        }
    }
    fun updateVideoResolution(w: Int, h: Int)   { viewModelScope.launch { prefs.setVideoResolution(w, h) } }
    fun updateVideoFps(fps: Int)                { viewModelScope.launch { prefs.setVideoFps(fps) } }
    fun updateVideoBitrateMbps(mbps: Int)       { viewModelScope.launch { prefs.setVideoBitrateMbps(mbps) } }
    fun updateVideoRotationDegrees(deg: Int)    { viewModelScope.launch { prefs.setVideoRotationDegrees(deg) } }

    fun toggleStreaming(ctx: Context) {
        viewModelScope.launch {
            if (serviceState.value == ServiceState.RUNNING) {
                ctx.stopService(Intent(ctx, MicStreamService::class.java))
            } else {
                val s = settings.value
                if (!s.enableAudio && !s.enableVideo) return@launch
                ContextCompat.startForegroundService(
                    ctx,
                    MicStreamService.startIntent(ctx, s),
                )
            }
        }
    }

    private fun applyLiveIfRunning(ctx: Context, next: UserPreferences.Settings) {
        if (serviceState.value != ServiceState.RUNNING) return
        if (!next.enableAudio && !next.enableVideo) {
            ctx.stopService(Intent(ctx, MicStreamService::class.java))
        } else {
            ContextCompat.startForegroundService(
                ctx,
                MicStreamService.startIntent(ctx, next),
            )
        }
    }
}
