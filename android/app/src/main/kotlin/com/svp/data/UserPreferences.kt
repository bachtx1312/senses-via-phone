package com.svp.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.map

private val Context.dataStore by preferencesDataStore("svp_prefs")

class UserPreferences(private val ctx: Context) {

    data class Settings(
        val sampleRate: Int        = 48_000,
        val noiseSuppression: Boolean = false,
        val agc: Boolean           = false,
        val echoCancellation: Boolean = false,
    )

    val settings = ctx.dataStore.data.map { p ->
        Settings(
            sampleRate       = p[KEY_SAMPLE_RATE] ?: 48_000,
            noiseSuppression = p[KEY_NOISE_SUPPRESS] ?: false,
            agc              = p[KEY_AGC] ?: false,
            echoCancellation = p[KEY_ECHO_CANCEL] ?: false,
        )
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

    companion object {
        private val KEY_SAMPLE_RATE   = intPreferencesKey("sample_rate")
        private val KEY_NOISE_SUPPRESS = booleanPreferencesKey("noise_suppress")
        private val KEY_AGC           = booleanPreferencesKey("agc")
        private val KEY_ECHO_CANCEL   = booleanPreferencesKey("echo_cancel")
    }
}
