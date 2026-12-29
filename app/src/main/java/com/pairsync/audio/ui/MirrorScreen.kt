package com.pairsync.audio.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.AudioFile
import androidx.compose.material.icons.rounded.AutoFixHigh
import androidx.compose.material.icons.rounded.BluetoothAudio
import androidx.compose.material.icons.rounded.CellTower
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Headphones
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Save
import androidx.compose.material.icons.rounded.Speaker
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Usb
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pairsync.audio.audio.DiscoveredHost
import com.pairsync.audio.audio.HostTelemetry
import com.pairsync.audio.audio.OutputDeviceOption
import com.pairsync.audio.audio.OutputKind
import com.pairsync.audio.audio.ReceiverTelemetry
import com.pairsync.audio.service.ActiveSessionMode
import com.pairsync.audio.ui.theme.AccentAmber
import com.pairsync.audio.ui.theme.AccentRed
import com.pairsync.audio.ui.theme.AccentSky
import com.pairsync.audio.ui.theme.AccentTeal
import com.pairsync.audio.ui.theme.BgDark
import com.pairsync.audio.ui.theme.BorderSubtle
import com.pairsync.audio.ui.theme.CardDark
import com.pairsync.audio.ui.theme.CardElevated
import com.pairsync.audio.ui.theme.TextPrimary
import com.pairsync.audio.ui.theme.TextSecondary
import kotlin.math.roundToInt

enum class AppTab(val label: String) {
    WIFI_HOST("Host"),
    WIFI_JOIN("Join"),
}

data class MirrorUiState(
    val selectedTab: AppTab = AppTab.WIFI_HOST,
    val activeMode: ActiveSessionMode = ActiveSessionMode.IDLE,
    val outputs: List<OutputDeviceOption> = emptyList(),
    val selectedReceiverOutId: Int? = null,
    val hostSyncDelayMs: Int = 0,
    val gain: Float = 1.0f,
    val muted: Boolean = false,
    val hostTelemetry: HostTelemetry = HostTelemetry(),
    val receiverTelemetry: ReceiverTelemetry = ReceiverTelemetry(),
    val discoveredHosts: List<DiscoveredHost> = emptyList(),
    val manualHostIp: String = "",
    val hostTestTick: Boolean = false,
    val presetFeedback: String? = null,
)

@Composable
fun MirrorScreen(
    state: MirrorUiState,
    onSelectTab: (AppTab) -> Unit,
    onRefreshDevices: () -> Unit,
    onSelectReceiverOut: (Int?) -> Unit,
    onSavePreset: () -> Unit,
    onGainChange: (Float) -> Unit,
    onToggleMute: () -> Unit,
    onToggleHost: () -> Unit,
    onToggleHostTick: () -> Unit,
    onPickLocalAudio: () -> Unit,
    onStopLocalAudio: () -> Unit,
    onHostSyncDelayChange: (Int) -> Unit,
    onManualHostIpChange: (String) -> Unit,
    onPickDiscoveredHost: (DiscoveredHost) -> Unit,
    onToggleReceiver: () -> Unit,
    onAutoCalibrate: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scroll = rememberScrollState()
    val hasError = state.hostTelemetry.error != null || state.receiverTelemetry.error != null

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(BgDark)
            .verticalScroll(scroll)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        // Header
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column {
                Text(
                    text = "PairSync",
                    color = TextPrimary,
                    fontSize = 26.sp,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = when (state.selectedTab) {
                        AppTab.WIFI_HOST -> "Wireless audio sync • Host sender"
                        AppTab.WIFI_JOIN -> "Wireless audio sync • Client receiver"
                    },
                    color = TextSecondary,
                    fontSize = 12.5.sp,
                )
            }
            StatusPill(activeMode = state.activeMode, hasError = hasError)
        }

        // Clean 2-tab mode switcher
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(CardDark)
                .padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            AppTab.entries.forEach { tab ->
                val selected = state.selectedTab == tab
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = if (selected) CardElevated else Color.Transparent,
                    border = if (selected) BorderStroke(1.dp, AccentTeal.copy(alpha = 0.5f)) else null,
                    modifier = Modifier
                        .weight(1f)
                        .height(42.dp)
                        .clickable { onSelectTab(tab) },
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Text(
                            text = tab.label,
                            color = if (selected) AccentTeal else TextSecondary,
                            fontSize = 13.5.sp,
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            }
        }

        when (state.selectedTab) {
            AppTab.WIFI_HOST -> WifiHostContent(
                state = state,
                onToggleHost = onToggleHost,
                onToggleHostTick = onToggleHostTick,
                onPickLocalAudio = onPickLocalAudio,
                onStopLocalAudio = onStopLocalAudio,
                onHostSyncDelayChange = onHostSyncDelayChange,
                onSavePreset = onSavePreset,
            )

            AppTab.WIFI_JOIN -> WifiJoinContent(
                state = state,
                onRefreshDevices = onRefreshDevices,
                onManualHostIpChange = onManualHostIpChange,
                onPickDiscoveredHost = onPickDiscoveredHost,
                onSelectReceiverOut = onSelectReceiverOut,
                onGainChange = onGainChange,
                onToggleMute = onToggleMute,
                onToggleReceiver = onToggleReceiver,
                onAutoCalibrate = onAutoCalibrate,
            )
        }

        // Honest Android usage tips
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = CardElevated.copy(alpha = 0.55f),
            border = BorderStroke(1.dp, BorderSubtle),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier.padding(12.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.Top,
            ) {
                Icon(
                    Icons.Rounded.Info,
                    contentDescription = null,
                    tint = TextSecondary,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = "Best sync tips: use 5 GHz Wi-Fi/Hotspot, keep phone Bluetooth volume fixed after calibrating (use PairSync's volume slider instead), and turn off Dolby Atmos / EQ differences. DRM apps (Netflix, Prime) and newer Spotify builds block AudioPlaybackCapture — use Pick & Play Song for lossless local tracks.",
                    color = TextSecondary,
                    fontSize = 11.5.sp,
                    lineHeight = 16.sp,
                )
            }
        }

        Spacer(Modifier.height(12.dp))
    }
}

@Composable
private fun WifiHostContent(
    state: MirrorUiState,
    onToggleHost: () -> Unit,
    onToggleHostTick: () -> Unit,
    onPickLocalAudio: () -> Unit,
    onStopLocalAudio: () -> Unit,
    onHostSyncDelayChange: (Int) -> Unit,
    onSavePreset: () -> Unit,
) {
    val running = state.activeMode == ActiveSessionMode.LAN_HOST
    val host = state.hostTelemetry

    HeroCard(
        statusText = host.statusMessage,
        statusColor = when {
            host.error != null -> AccentRed
            host.calibrating -> AccentAmber
            running -> AccentTeal
            else -> TextPrimary
        },
        description = "Stream lossless 48 kHz stereo PCM over Wi-Fi/Hotspot to Client phone(s). All delay controls live right here on the Host.",
        buttonLabel = if (running) "Stop Hosting" else "Start System Audio Host",
        buttonActive = running,
        buttonIcon = if (running) Icons.Rounded.Stop else Icons.Rounded.CellTower,
        onClick = onToggleHost,
    )

    val d = state.hostSyncDelayMs
    val directionLabel = when {
        d > 0 -> "+$d ms (delays Client)"
        d < 0 -> "$d ms (delays Host)"
        else -> "0 ms (centered)"
    }
    val ackNote = when {
        state.presetFeedback != null -> state.presetFeedback
        d > 0 && running && host.clientAckedDelayMs == d -> "Client confirmed +$d ms ✓"
        d > 0 && running && host.receiverCount > 0 -> "Sending +$d ms to Client..."
        d < 0 && (host.localFilePlaying || state.hostTestTick) -> "Delaying Host by ${-d} ms so Client catches up"
        d < 0 -> "Negative delay applies to Local Song & 1 Hz Tick (Android blocks delaying external apps like YouTube)"
        else -> "Slide RIGHT (+ms) to delay Client • Slide LEFT (-ms) to delay Host"
    }

    SectionCard(
        title = "Sync Delay (Host Controls Both)",
        trailing = {
            Text(
                text = if (d > 0) "+$d ms" else "$d ms",
                color = if (d < 0) AccentSky else AccentTeal,
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace,
            )
        },
    ) {
        Text(
            text = directionLabel,
            color = if (d < 0) AccentSky else AccentTeal,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
        )
        Slider(
            value = d.toFloat(),
            onValueChange = { onHostSyncDelayChange(it.roundToInt()) },
            valueRange = -500f..500f,
            colors = SliderDefaults.colors(
                thumbColor = if (d < 0) AccentSky else AccentTeal,
                activeTrackColor = if (d < 0) AccentSky else AccentTeal,
                inactiveTrackColor = BorderSubtle,
            ),
        )
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            NudgeButton("-10", Modifier.weight(1f)) { onHostSyncDelayChange(d - 10) }
            NudgeButton("-1", Modifier.weight(1f)) { onHostSyncDelayChange(d - 1) }
            NudgeButton("0", Modifier.weight(0.9f)) { onHostSyncDelayChange(0) }
            NudgeButton("+1", Modifier.weight(1f)) { onHostSyncDelayChange(d + 1) }
            NudgeButton("+10", Modifier.weight(1f)) { onHostSyncDelayChange(d + 10) }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = ackNote,
                color = if (ackNote.contains("✓") || state.presetFeedback != null) AccentTeal else TextSecondary,
                fontSize = 11.5.sp,
                lineHeight = 15.sp,
                modifier = Modifier.weight(1f).padding(end = 8.dp),
            )
            OutlinedButton(
                onClick = onSavePreset,
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(1.dp, BorderSubtle),
            ) {
                Icon(Icons.Rounded.Save, null, tint = AccentSky, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text("Save", color = TextPrimary, fontSize = 12.sp)
            }
        }
        host.lastCalibrationNote?.let { note ->
            BannerBox(positive = true, text = note)
        }
    }

    SectionCard(title = "Lossless Local Song (True Host Delay)") {
        Text(
            text = "Pick any MP3, FLAC, M4A, WAV, or OGG file on this phone. Supports negative Sync Delay (-ms) so Host truly waits for Client — bit-exact 48 kHz audio with zero capture blocks.",
            color = TextSecondary,
            fontSize = 12.sp,
            lineHeight = 16.sp,
        )
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = onPickLocalAudio,
                colors = ButtonDefaults.buttonColors(containerColor = AccentSky, contentColor = Color(0xFF061B29)),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.weight(1f),
            ) {
                Icon(Icons.Rounded.AudioFile, null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(if (host.localFilePlaying) "Change Song" else "Pick & Play Song", fontSize = 12.5.sp, fontWeight = FontWeight.Bold)
            }
            if (host.localFilePlaying) {
                OutlinedButton(
                    onClick = onStopLocalAudio,
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, AccentRed.copy(alpha = 0.6f)),
                ) {
                    Text("Stop", color = AccentRed, fontSize = 12.5.sp)
                }
            }
        }
        if (host.localFileName.isNotBlank()) {
            Text(
                text = "Playing: ${host.localFileName}",
                color = AccentTeal,
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace,
            )
        }
    }

    AnimatedVisibility(visible = running) {
        SectionCard(title = "Connection Info") {
            if (host.localIps.isEmpty()) {
                Text(
                    text = "No Wi-Fi / Hotspot IP detected. Turn on Wi-Fi or Mobile Hotspot.",
                    color = AccentAmber,
                    fontSize = 12.5.sp,
                )
            } else {
                Text("Client phones auto-discover this Host, or enter this IP:", color = TextSecondary, fontSize = 12.sp)
                host.localIps.forEach { ip ->
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = CardElevated,
                        border = BorderStroke(1.dp, AccentTeal.copy(alpha = 0.4f)),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(Icons.Rounded.Wifi, null, tint = AccentTeal, modifier = Modifier.size(18.dp))
                            Text(ip, color = TextPrimary, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                        }
                    }
                }
            }

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                TelemetryStat("Clients", "${host.receiverCount}")
                TelemetryStat("Packets", "${host.packetsSent}")
                TelemetryStat("Packet Size", "5 ms (984B)")
            }

            if (host.receiverNames.isNotEmpty()) {
                Text(
                    text = "Connected: ${host.receiverNames.joinToString(", ")}",
                    color = AccentTeal,
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                )
            }

            CaptureMeter(rms = host.captureRms)

            OutlinedButton(
                onClick = onToggleHostTick,
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(1.dp, if (state.hostTestTick) AccentTeal else BorderSubtle),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.Rounded.GraphicEq, null, tint = if (state.hostTestTick) AccentTeal else AccentSky, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(
                    text = if (state.hostTestTick) "Stop 1 Hz Sync Tick" else "Play 1 Hz Sync Tick (Test Without Music)",
                    color = if (state.hostTestTick) AccentTeal else TextPrimary,
                    fontSize = 12.5.sp,
                )
            }
        }
    }

    SectionCard(title = "Quick Setup") {
        Text(
            text = "1. Connect both phones to the same 5 GHz Wi-Fi (or turn on Mobile Hotspot here).\n" +
                "2. Pair the slower BT speaker/headset to Host; pair the other BT or wired headset to Client.\n" +
                "3. Tap Start System Audio Host (or Pick & Play Song) here.\n" +
                "4. On Phone 2, open PairSync → Join → connect → tap Auto-Calibrate Delay!",
            color = TextSecondary,
            fontSize = 12.sp,
            lineHeight = 18.sp,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WifiJoinContent(
    state: MirrorUiState,
    onRefreshDevices: () -> Unit,
    onManualHostIpChange: (String) -> Unit,
    onPickDiscoveredHost: (DiscoveredHost) -> Unit,
    onSelectReceiverOut: (Int?) -> Unit,
    onGainChange: (Float) -> Unit,
    onToggleMute: () -> Unit,
    onToggleReceiver: () -> Unit,
    onAutoCalibrate: () -> Unit,
) {
    val running = state.activeMode == ActiveSessionMode.LAN_RECEIVER
    val rx = state.receiverTelemetry

    HeroCard(
        statusText = rx.statusMessage,
        statusColor = when {
            rx.error != null -> AccentRed
            rx.calibration.running -> AccentAmber
            running && rx.connected -> AccentTeal
            running -> AccentAmber
            else -> TextPrimary
        },
        description = "Receive lossless 48 kHz audio onto this phone's Bluetooth or wired headphones. No screen-capture prompt required here.",
        buttonLabel = if (running) "Disconnect" else "Join Host Stream",
        buttonActive = running,
        buttonIcon = if (running) Icons.Rounded.Stop else Icons.Rounded.Wifi,
        onClick = onToggleReceiver,
        enabled = running || state.manualHostIp.isNotBlank(),
    )

    SectionCard(title = "Select Host Phone") {
        if (state.discoveredHosts.isEmpty()) {
            Text(
                text = "Searching Wi-Fi/Hotspot for PairSync Host... (or enter IP manually below)",
                color = TextSecondary,
                fontSize = 12.sp,
            )
        } else {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                state.discoveredHosts.forEach { host ->
                    FilterChip(
                        selected = state.manualHostIp == host.hostIp,
                        onClick = { onPickDiscoveredHost(host) },
                        label = { Text("${host.deviceName} (${host.hostIp})", fontSize = 12.sp) },
                        leadingIcon = { Icon(Icons.Rounded.CellTower, null, modifier = Modifier.size(16.dp)) },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = AccentTeal.copy(alpha = 0.2f),
                            selectedLabelColor = AccentTeal,
                            selectedLeadingIconColor = AccentTeal,
                        ),
                    )
                }
            }
        }
        OutlinedTextField(
            value = state.manualHostIp,
            onValueChange = onManualHostIpChange,
            enabled = !running,
            singleLine = true,
            label = { Text("Host IP Address", fontSize = 12.sp) },
            placeholder = { Text("e.g. 192.168.43.1", color = TextSecondary) },
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = AccentTeal,
                unfocusedBorderColor = BorderSubtle,
                focusedTextColor = TextPrimary,
                unfocusedTextColor = TextPrimary,
            ),
            modifier = Modifier.fillMaxWidth(),
        )
    }

    SectionCard(title = "Automatic Acoustic Calibration") {
        Text(
            text = "Keep this phone's mic roughly equidistant from both speakers/headphones and tap Auto-Calibrate. Runs 5 chirp rounds (Round 1 warms up Bluetooth) with sub-ms timestamp compensation and sends the exact offset back to Host.",
            color = TextSecondary,
            fontSize = 12.sp,
            lineHeight = 16.sp,
        )
        Button(
            onClick = onAutoCalibrate,
            enabled = running && rx.connected && !rx.calibration.running,
            colors = ButtonDefaults.buttonColors(
                containerColor = AccentSky,
                contentColor = Color(0xFF061B29),
            ),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth().height(46.dp),
        ) {
            if (rx.calibration.running) {
                CircularProgressIndicator(color = Color(0xFF061B29), strokeWidth = 2.dp, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Calibrating (${rx.calibration.round}/${rx.calibration.totalRounds})...", fontWeight = FontWeight.Bold)
            } else {
                Icon(Icons.Rounded.AutoFixHigh, null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Auto-Calibrate Delay", fontWeight = FontWeight.Bold)
            }
        }
        if (rx.calibration.message.isNotBlank()) {
            BannerBox(
                positive = rx.calibration.success == true,
                text = rx.calibration.message,
                detail = rx.calibration.measuredDeltaMs?.let {
                    "Measured delta: ${it.roundToInt()} ms"
                },
            )
        }
    }

    SectionCard(
        title = "Sync Status",
        trailing = {
            Text(
                text = "+${rx.userDelayMs} ms",
                color = AccentTeal,
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace,
            )
        },
    ) {
        Text(
            text = "Delay is controlled exclusively from the Host phone (or set automatically by Auto-Calibrate above).",
            color = TextSecondary,
            fontSize = 12.sp,
            lineHeight = 16.sp,
        )
    }

    VolumeCard(gain = state.gain, muted = state.muted, onGainChange = onGainChange, onToggleMute = onToggleMute)

    SectionCard(
        title = "Client Output",
        trailing = {
            IconButton(onClick = onRefreshDevices, modifier = Modifier.size(32.dp)) {
                Icon(Icons.Rounded.Refresh, "Refresh outputs", tint = AccentSky, modifier = Modifier.size(18.dp))
            }
        },
    ) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            FilterChip(
                selected = state.selectedReceiverOutId == null,
                onClick = { onSelectReceiverOut(null) },
                enabled = !running,
                label = { Text("Active BT / Default", fontSize = 12.sp) },
            )
            state.outputs.forEach { dev ->
                FilterChip(
                    selected = dev.id == state.selectedReceiverOutId,
                    onClick = { onSelectReceiverOut(dev.id) },
                    enabled = !running,
                    label = { Text("${dev.name} • ${dev.kind.label}", fontSize = 11.5.sp) },
                    leadingIcon = { Icon(deviceIcon(dev.kind), null, modifier = Modifier.size(15.dp)) },
                )
            }
        }
    }

    AnimatedVisibility(visible = running) {
        SectionCard(title = "Network & Sync Telemetry") {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                TelemetryStat("Buffer", "${rx.bufferFillMs.roundToInt()} ms")
                TelemetryStat("Target", "${rx.targetFillMs} ms")
                TelemetryStat("Drift", "${rx.driftPpm} ppm")
                TelemetryStat("Loss", String.format("%.2f%%", rx.lossPercent))
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                TelemetryStat("Jitter", String.format("%.1f ms", rx.jitterMs))
                TelemetryStat("Reordered", "${rx.reorderedPackets}")
                TelemetryStat("Packets", "${rx.receivedPackets}")
                TelemetryStat("Xruns", "${rx.underruns}/${rx.overruns}")
            }
            Text(
                text = "Output route: ${rx.routedDeviceName}",
                color = AccentTeal,
                fontSize = 11.5.sp,
                fontFamily = FontFamily.Monospace,
            )
        }
    }
}

@Composable
private fun HeroCard(
    statusText: String,
    statusColor: Color,
    description: String,
    buttonLabel: String,
    buttonActive: Boolean,
    buttonIcon: ImageVector,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = CardDark,
        border = BorderStroke(1.dp, if (buttonActive) AccentTeal.copy(alpha = 0.5f) else BorderSubtle),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(text = statusText, color = statusColor, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            Text(text = description, color = TextSecondary, fontSize = 12.5.sp, lineHeight = 17.sp)
            Button(
                onClick = onClick,
                enabled = enabled,
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (buttonActive) AccentRed else AccentTeal,
                    contentColor = Color(0xFF071917),
                ),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth().height(50.dp),
            ) {
                Icon(buttonIcon, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(text = buttonLabel, fontSize = 15.sp, fontWeight = FontWeight.Bold)
            }
        }
    }
}

@Composable
private fun VolumeCard(gain: Float, muted: Boolean, onGainChange: (Float) -> Unit, onToggleMute: () -> Unit) {
    SectionCard(
        title = "Client Volume (Software Gain)",
        trailing = {
            Text(
                text = if (muted) "Muted" else "${(gain * 100).roundToInt()}%",
                color = if (muted) AccentAmber else TextPrimary,
                fontSize = 14.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.SemiBold,
            )
        },
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            IconButton(onClick = onToggleMute) {
                Icon(
                    imageVector = if (muted) Icons.AutoMirrored.Rounded.VolumeOff else Icons.AutoMirrored.Rounded.VolumeUp,
                    contentDescription = "Toggle mute",
                    tint = if (muted) AccentAmber else AccentSky,
                )
            }
            Slider(
                value = gain,
                onValueChange = onGainChange,
                valueRange = 0f..1.5f,
                modifier = Modifier.weight(1f),
                colors = SliderDefaults.colors(
                    thumbColor = AccentSky,
                    activeTrackColor = AccentSky,
                    inactiveTrackColor = BorderSubtle,
                ),
            )
        }
    }
}

@Composable
private fun CaptureMeter(rms: Float) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("Capture level", color = TextSecondary, fontSize = 11.5.sp)
            Text(
                text = if (rms < 0.0005f) "Silent / Blocked" else "Active",
                color = if (rms < 0.0005f) AccentAmber else AccentTeal,
                fontSize = 11.5.sp,
            )
        }
        LinearProgressIndicator(
            progress = { (rms * 4f).coerceIn(0f, 1f) },
            color = if (rms < 0.0005f) AccentAmber else AccentTeal,
            trackColor = BorderSubtle,
            modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)),
        )
    }
}

@Composable
private fun BannerBox(positive: Boolean, text: String, detail: String? = null) {
    val accent = if (positive) AccentTeal else AccentAmber
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = accent.copy(alpha = 0.12f),
        border = BorderStroke(1.dp, accent.copy(alpha = 0.45f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Icon(
                imageVector = if (positive) Icons.Rounded.CheckCircle else Icons.Rounded.Warning,
                contentDescription = null,
                tint = accent,
                modifier = Modifier.size(18.dp),
            )
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(text = text, color = TextPrimary, fontSize = 12.sp, lineHeight = 16.sp)
                if (!detail.isNullOrBlank()) {
                    Text(text = detail, color = TextSecondary, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                }
            }
        }
    }
}

@Composable
private fun SectionCard(
    title: String,
    trailing: @Composable (() -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = CardDark,
        border = BorderStroke(1.dp, BorderSubtle),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(text = title, color = TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                trailing?.invoke()
            }
            content()
        }
    }
}

@Composable
private fun StatusPill(activeMode: ActiveSessionMode, hasError: Boolean) {
    val color = when {
        hasError -> AccentRed
        activeMode != ActiveSessionMode.IDLE -> AccentTeal
        else -> TextSecondary
    }
    val label = when {
        hasError -> "Error"
        activeMode == ActiveSessionMode.LAN_HOST -> "Hosting"
        activeMode == ActiveSessionMode.LAN_RECEIVER -> "Connected"
        else -> "Idle"
    }
    Surface(
        shape = RoundedCornerShape(50),
        color = color.copy(alpha = 0.14f),
        border = BorderStroke(1.dp, color.copy(alpha = 0.45f)),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(modifier = Modifier.size(7.dp).clip(CircleShape).background(color))
            Text(text = label, color = color, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
private fun NudgeButton(label: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = CardElevated,
        border = BorderStroke(1.dp, BorderSubtle),
        modifier = modifier.height(38.dp).clickable(onClick = onClick),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(label, color = TextPrimary, fontSize = 13.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
private fun TelemetryStat(label: String, value: String) {
    Column(horizontalAlignment = Alignment.Start) {
        Text(text = label, color = TextSecondary, fontSize = 10.5.sp)
        Text(text = value, color = TextPrimary, fontSize = 13.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold)
    }
}

private fun deviceIcon(kind: OutputKind): ImageVector = when (kind) {
    OutputKind.BLUETOOTH_A2DP, OutputKind.BLUETOOTH_LE -> Icons.Rounded.BluetoothAudio
    OutputKind.WIRED -> Icons.Rounded.Headphones
    OutputKind.USB -> Icons.Rounded.Usb
    OutputKind.SPEAKER -> Icons.Rounded.Speaker
    OutputKind.OTHER -> Icons.Rounded.Headphones
}
