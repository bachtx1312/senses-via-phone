package com.svp.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel

private val SAMPLE_RATES = listOf(16_000, 44_100, 48_000)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    vm: MainViewModel = viewModel(),
    onBack: () -> Unit,
) {
    val settings by vm.settings.collectAsState()
    var rateMenuOpen by remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Settings") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 24.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("Audio", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)

            // Sample rate dropdown
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Sample rate")
                Box {
                    OutlinedButton(onClick = { rateMenuOpen = true }) {
                        Text("${settings.sampleRate / 1000} kHz")
                    }
                    DropdownMenu(expanded = rateMenuOpen, onDismissRequest = { rateMenuOpen = false }) {
                        SAMPLE_RATES.forEach { hz ->
                            DropdownMenuItem(
                                text = { Text("${hz / 1000} kHz") },
                                onClick = {
                                    vm.updateSampleRate(hz)
                                    rateMenuOpen = false
                                }
                            )
                        }
                    }
                }
            }

            HorizontalDivider()
            Text("Effects (hardware-dependent)", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)

            ToggleRow("Noise suppression", settings.noiseSuppression) { vm.updateNoiseSuppression(it) }
            ToggleRow("Automatic gain control", settings.agc) { vm.updateAgc(it) }
            ToggleRow("Echo cancellation", settings.echoCancellation) { vm.updateEchoCancellation(it) }

            Spacer(Modifier.weight(1f))
            Text(
                "Changes apply on next Start.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.outline,
            )
        }
    }
}

@Composable
private fun ToggleRow(label: String, checked: Boolean, onToggle: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label)
        Switch(checked = checked, onCheckedChange = onToggle)
    }
}
