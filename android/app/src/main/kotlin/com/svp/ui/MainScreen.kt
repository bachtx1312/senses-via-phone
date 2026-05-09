package com.svp.ui

import android.Manifest
import android.content.pm.PackageManager
import java.net.Inet4Address
import java.net.NetworkInterface
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import com.svp.service.ServiceState

@Composable
fun MainScreen(vm: MainViewModel = viewModel()) {
    val ctx          = LocalContext.current
    val state        by vm.serviceState.collectAsState()
    val stats        by vm.stats.collectAsState()
    val running      = state == ServiceState.RUNNING

    var showSettings by remember { mutableStateOf(false) }
    var permDenied   by remember { mutableStateOf(false) }

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) vm.toggleStreaming(ctx) else permDenied = true
    }

    if (showSettings) {
        SettingsScreen(onBack = { showSettings = false })
        return
    }

    Scaffold(
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = {
                    if (running) {
                        vm.toggleStreaming(ctx)
                    } else {
                        val hasPerm = ContextCompat.checkSelfPermission(
                            ctx, Manifest.permission.RECORD_AUDIO
                        ) == PackageManager.PERMISSION_GRANTED
                        if (hasPerm) vm.toggleStreaming(ctx)
                        else permLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    }
                },
                text = { Text(if (running) "Stop" else "Start") },
                icon = {
                    Icon(
                        if (running) Icons.Default.Stop else Icons.Default.Mic,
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
                StatRow("Packets sent", stats.packetsSent.toString())
                StatRow("RTT", if (stats.rttMs >= 0) "${stats.rttMs} ms" else "—")
            }

            if (running) {
                val phoneIp = remember { localIpAddress() }
                val hint = if (phoneIp != null)
                    "Wi-Fi:    svp --wifi $phoneIp\n" +
                    "Tether:   svp --tether  (enable USB tethering in Settings)\n" +
                    "USB/ADB:  svp --usb"
                else
                    "svp --usb  |  svp --tether  |  svp --wifi <phone-ip>"
                Text(
                    hint,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.outline,
                )
            }

            if (permDenied) {
                Text(
                    "Microphone permission is required.",
                    color = MaterialTheme.colorScheme.error,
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
