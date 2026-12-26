package com.svp.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel

private val SAMPLE_RATES = listOf(16_000, 24_000, 48_000)
private val RESOLUTIONS = listOf(
    Triple("480p (640×480)", 640, 480),
    Triple("720p (1280×720)", 1280, 720),
    Triple("1080p (1920×1080)", 1920, 1080),
)
private val FPS_OPTIONS = listOf(15, 30, 60)
private val BITRATE_OPTIONS = listOf(1, 2, 3, 5, 8)
private val ROTATION_OPTIONS = listOf(
    -1 to "Auto",
    0 to "0°",
    90 to "90°",
    180 to "180°",
    270 to "270°",
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    vm: MainViewModel = viewModel(),
    onBack: () -> Unit,
) {
    val settings by vm.settings.collectAsState()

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
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                "Audio",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
            )

            DropdownRow(
                label = "Sample rate",
                selectedText = "${settings.sampleRate / 1000} kHz",
                options = SAMPLE_RATES.map { it to "${it / 1000} kHz" },
                onSelect = { vm.updateSampleRate(it) },
            )

            ToggleRow("Noise suppression", settings.noiseSuppression) { vm.updateNoiseSuppression(it) }
            ToggleRow("Automatic gain control", settings.agc) { vm.updateAgc(it) }
            ToggleRow("Echo cancellation", settings.echoCancellation) { vm.updateEchoCancellation(it) }

            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))

            Text(
                "Video (Camera)",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
            )

            DropdownRow(
                label = "Camera",
                selectedText = if (settings.useFrontCamera) "Front" else "Back",
                options = listOf(false to "Back", true to "Front"),
                onSelect = { vm.updateUseFrontCamera(it) },
            )

            val currentResLabel = RESOLUTIONS.firstOrNull {
                it.second == settings.videoWidth && it.third == settings.videoHeight
            }?.first ?: "${settings.videoWidth}×${settings.videoHeight}"

            DropdownRow(
                label = "Resolution",
                selectedText = currentResLabel,
                options = RESOLUTIONS.map { (label, w, h) -> (w to h) to label },
                onSelect = { (w, h) -> vm.updateVideoResolution(w, h) },
            )

            DropdownRow(
                label = "Frame rate",
                selectedText = "${settings.videoFps} fps",
                options = FPS_OPTIONS.map { it to "$it fps" },
                onSelect = { vm.updateVideoFps(it) },
            )

            DropdownRow(
                label = "Bitrate",
                selectedText = "${settings.videoBitrateMbps} Mbps",
                options = BITRATE_OPTIONS.map { it to "$it Mbps" },
                onSelect = { vm.updateVideoBitrateMbps(it) },
            )

            val currentRotLabel = ROTATION_OPTIONS.firstOrNull {
                it.first == settings.videoRotationDegrees
            }?.second ?: "${settings.videoRotationDegrees}°"

            DropdownRow(
                label = "Rotation",
                selectedText = currentRotLabel,
                options = ROTATION_OPTIONS,
                onSelect = { vm.updateVideoRotationDegrees(it) },
            )

            Spacer(Modifier.height(16.dp))
            Text(
                "Changes apply on next Start.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.outline,
            )
        }
    }
}

@Composable
private fun <T> DropdownRow(
    label: String,
    selectedText: String,
    options: List<Pair<T, String>>,
    onSelect: (T) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label)
        Box {
            OutlinedButton(onClick = { open = true }) {
                Text(selectedText)
            }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                options.forEach { (value, text) ->
                    DropdownMenuItem(
                        text = { Text(text) },
                        onClick = {
                            onSelect(value)
                            open = false
                        }
                    )
                }
            }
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
