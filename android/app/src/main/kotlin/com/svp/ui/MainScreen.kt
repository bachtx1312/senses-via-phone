package com.svp.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cameraswitch
import androidx.compose.material.icons.filled.CenterFocusStrong
import androidx.compose.material.icons.filled.FlashOff
import androidx.compose.material.icons.filled.FlashOn
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import com.svp.service.ServiceState
import java.net.Inet4Address
import java.net.NetworkInterface

private enum class PendingAction { START, ENABLE_AUDIO, ENABLE_VIDEO }

@Composable
fun MainScreen(vm: MainViewModel = viewModel()) {
    val ctx       = LocalContext.current
    val state     by vm.serviceState.collectAsState()
    val stats     by vm.stats.collectAsState()
    val settings  by vm.settings.collectAsState()
    val lastError by vm.lastError.collectAsState()
    val running   = state == ServiceState.RUNNING

    var showSettings  by remember { mutableStateOf(false) }
    var permError     by remember { mutableStateOf<String?>(null) }
    var pendingAction by remember { mutableStateOf<PendingAction?>(null) }

    fun hasPerm(p: String): Boolean =
        ContextCompat.checkSelfPermission(ctx, p) == PackageManager.PERMISSION_GRANTED

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val action = pendingAction
        pendingAction = null

        val audioGranted = results[Manifest.permission.RECORD_AUDIO] == true || hasPerm(Manifest.permission.RECORD_AUDIO)
        val cameraGranted = results[Manifest.permission.CAMERA] == true || hasPerm(Manifest.permission.CAMERA)

        when (action) {
            PendingAction.ENABLE_AUDIO -> {
                if (audioGranted) {
                    permError = null
                    vm.updateEnableAudio(ctx, true)
                } else {
                    permError = "Microphone permission is required."
                }
            }
            PendingAction.ENABLE_VIDEO -> {
                if (cameraGranted) {
                    permError = null
                    vm.updateEnableVideo(ctx, true)
                } else {
                    permError = "Camera permission is required."
                }
            }
            PendingAction.START, null -> {
                val audioOk = !settings.enableAudio || audioGranted
                val videoOk = !settings.enableVideo || cameraGranted
                if (audioOk && videoOk) {
                    permError = null
                    vm.toggleStreaming(ctx)
                } else {
                    val missing = buildList {
                        if (!audioOk) add("Microphone")
                        if (!videoOk) add("Camera")
                    }.joinToString(" & ")
                    permError = "$missing permission is required."
                }
            }
        }
    }

    if (showSettings) {
        SettingsScreen(vm = vm, onBack = { showSettings = false })
        return
    }

    val canStart = settings.enableAudio || settings.enableVideo

    Scaffold(
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = {
                    if (running) {
                        vm.toggleStreaming(ctx)
                    } else if (!canStart) {
                        permError = "Enable Microphone or Camera first."
                    } else {
                        val needed = buildList {
                            if (settings.enableAudio && !hasPerm(Manifest.permission.RECORD_AUDIO)) {
                                add(Manifest.permission.RECORD_AUDIO)
                            }
                            if (settings.enableVideo && !hasPerm(Manifest.permission.CAMERA)) {
                                add(Manifest.permission.CAMERA)
                            }
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                                !hasPerm(Manifest.permission.POST_NOTIFICATIONS)
                            ) {
                                add(Manifest.permission.POST_NOTIFICATIONS)
                            }
                        }
                        if (needed.isEmpty()) {
                            permError = null
                            vm.toggleStreaming(ctx)
                        } else {
                            pendingAction = PendingAction.START
                            permLauncher.launch(needed.toTypedArray())
                        }
                    }
                },
                text = { Text(if (running) "Stop" else "Start") },
                icon = {
                    Icon(
                        if (running) Icons.Default.Stop else Icons.Default.PlayArrow,
                        contentDescription = null,
                    )
                },
                containerColor = if (running) MaterialTheme.colorScheme.error
                                 else MaterialTheme.colorScheme.primary,
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("SVP", style = MaterialTheme.typography.headlineMedium)
                IconButton(onClick = { showSettings = true }) {
                    Icon(Icons.Default.Settings, contentDescription = "Settings")
                }
            }

            // Stream source toggles (live-toggleable even while streaming)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                FilterChip(
                    selected = settings.enableAudio,
                    onClick = {
                        val target = !settings.enableAudio
                        if (target && running && !hasPerm(Manifest.permission.RECORD_AUDIO)) {
                            pendingAction = PendingAction.ENABLE_AUDIO
                            permLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
                        } else {
                            permError = null
                            vm.updateEnableAudio(ctx, target)
                        }
                    },
                    label = { Text("Microphone") },
                    leadingIcon = {
                        Icon(
                            Icons.Default.Mic,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                    },
                )
                FilterChip(
                    selected = settings.enableVideo,
                    onClick = {
                        val target = !settings.enableVideo
                        if (target && running && !hasPerm(Manifest.permission.CAMERA)) {
                            pendingAction = PendingAction.ENABLE_VIDEO
                            permLauncher.launch(arrayOf(Manifest.permission.CAMERA))
                        } else {
                            permError = null
                            vm.updateEnableVideo(ctx, target)
                        }
                    },
                    label = { Text("Camera") },
                    leadingIcon = {
                        Icon(
                            Icons.Default.Videocam,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                    },
                )
            }

            // Quick camera controls: flip Back/Front + live Flash/Torch + Focus trigger
            if (settings.enableVideo) {
                val lens = if (settings.useFrontCamera) "Front" else "Back"
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    AssistChip(
                        onClick = { vm.flipCamera(ctx) },
                        label = { Text(lens) },
                        leadingIcon = {
                            Icon(
                                Icons.Default.Cameraswitch,
                                contentDescription = "Switch camera",
                                modifier = Modifier.size(18.dp),
                            )
                        },
                    )
                    FilterChip(
                        selected = settings.torchEnabled && !settings.useFrontCamera,
                        onClick = { vm.toggleTorch(ctx) },
                        enabled = !settings.useFrontCamera,
                        label = { Text(if (settings.torchEnabled && !settings.useFrontCamera) "Flash ON" else "Flash") },
                        leadingIcon = {
                            Icon(
                                if (settings.torchEnabled && !settings.useFrontCamera)
                                    Icons.Default.FlashOn
                                else
                                    Icons.Default.FlashOff,
                                contentDescription = "Toggle flash",
                                modifier = Modifier.size(18.dp),
                            )
                        },
                    )
                    AssistChip(
                        onClick = { vm.triggerFocus(ctx) },
                        enabled = running && !settings.useFrontCamera,
                        label = { Text("Focus") },
                        leadingIcon = {
                            Icon(
                                Icons.Default.CenterFocusStrong,
                                contentDescription = "Autofocus now",
                                modifier = Modifier.size(18.dp),
                            )
                        },
                    )
                }

                Text(
                    "${settings.videoWidth}×${settings.videoHeight} @ ${settings.videoFps} fps · ${settings.videoBitrateMbps} Mbps",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.outline,
                )
            }

            // Connection status chip
            val connected = stats.connected
            val statusColor = if (connected) MaterialTheme.colorScheme.primary
                              else MaterialTheme.colorScheme.outline
            val statusLabel = when {
                connected -> "Connected"
                running   -> "Waiting for client…"
                else      -> "Idle"
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    Modifier
                        .size(10.dp)
                        .background(statusColor, CircleShape)
                )
                Text(statusLabel, style = MaterialTheme.typography.bodyMedium)
            }

            if (connected) {
                if (settings.enableAudio) {
                    StatRow("Audio packets", stats.packetsSent.toString())
                }
                if (settings.enableVideo) {
                    StatRow("Video frames", stats.videoFramesSent.toString())
                }
                StatRow("RTT", if (stats.rttMs >= 0) "${stats.rttMs} ms" else "—")
            }

            if (running) {
                val phoneIp = remember { localIpAddress() }
                val modeFlags = when {
                    settings.enableVideo && !settings.enableAudio -> " --no-audio --video"
                    settings.enableVideo                          -> " --video"
                    else                                          -> ""
                }
                val hint = if (phoneIp != null)
                    "Wi-Fi:    svp --wifi $phoneIp$modeFlags\n" +
                    "Tether:   svp --tether$modeFlags\n" +
                    "USB/ADB:  svp --usb$modeFlags"
                else
                    "svp --usb$modeFlags  |  svp --tether$modeFlags  |  svp --wifi <ip>$modeFlags"
                Text(
                    hint,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.outline,
                )
            }

            val errText = permError ?: lastError
            if (errText != null) {
                Text(
                    errText,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

private fun localIpAddress(): String? = try {
    NetworkInterface.getNetworkInterfaces()
        ?.toList()
        ?.flatMap { it.inetAddresses.toList() }
        ?.firstOrNull { !it.isLoopbackAddress && it is Inet4Address }
        ?.hostAddress
} catch (_: Exception) { null }

@Composable
private fun StatRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(label, color = MaterialTheme.colorScheme.outline)
        Text(value, style = MaterialTheme.typography.bodyMedium)
    }
}
