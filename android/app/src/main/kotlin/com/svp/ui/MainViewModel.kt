package com.svp.ui

import android.app.Application
import android.content.Context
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

    val settings = prefs.settings
        .stateIn(viewModelScope, SharingStarted.Eagerly, UserPreferences.Settings())

    fun updateSampleRate(hz: Int)          { viewModelScope.launch { prefs.setSampleRate(hz) } }
    fun updateNoiseSuppression(on: Boolean) { viewModelScope.launch { prefs.setNoiseSuppression(on) } }
    fun updateAgc(on: Boolean)             { viewModelScope.launch { prefs.setAgc(on) } }
    fun updateEchoCancellation(on: Boolean) { viewModelScope.launch { prefs.setEchoCancellation(on) } }

    fun toggleStreaming(ctx: Context) {
        viewModelScope.launch {
            if (serviceState.value == ServiceState.RUNNING) {
                ContextCompat.startForegroundService(
                    ctx,
                    MicStreamService.startIntent(ctx, 0, false, false, false).apply {
                        action = MicStreamService.ACTION_STOP
                    }
                )
            } else {
                val s = settings.value
                ContextCompat.startForegroundService(
                    ctx,
                    MicStreamService.startIntent(
                        ctx,
                        s.sampleRate,
                        s.noiseSuppression,
                        s.agc,
                        s.echoCancellation,
                    )
                )
            }
        }
    }
}
