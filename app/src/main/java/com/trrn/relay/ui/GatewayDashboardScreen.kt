package com.trrn.relay.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.trrn.relay.data.SpeakerLeakTestMode
import com.trrn.relay.gateway.GatewayDashboardState
import com.trrn.relay.gateway.SetupCheckItem

@Composable
fun AndroidSignalBars(
    bars: Int,
    networkType: String = "",
    activeColor: Color = Color(0xFF0F172A),
    inactiveColor: Color = Color(0xFFCBD5E1),
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.Bottom,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        if (networkType.isNotBlank()) {
            Text(
                text = networkType,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.SemiBold,
                color = activeColor
            )
        }
        Canvas(modifier = Modifier.size(width = 18.dp, height = 14.dp)) {
            val totalBars = 4
            val barWidth = size.width / (totalBars * 1.6f)
            val gap = barWidth * 0.6f
            for (i in 0 until totalBars) {
                val fraction = (i + 1) / totalBars.toFloat()
                val h = size.height * (0.28f + 0.72f * fraction)
                val x = i * (barWidth + gap)
                val y = size.height - h
                drawRoundRect(
                    color = if (i < bars) activeColor else inactiveColor,
                    topLeft = Offset(x, y),
                    size = Size(barWidth, h),
                    cornerRadius = CornerRadius(2f, 2f)
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GatewayDashboardScreen(
    state: GatewayDashboardState,
    onFixCheckItem: (SetupCheckItem) -> Unit,
    onRecheckAll: () -> Unit,
    onResetPairing: () -> Unit,
    onHangupCall: () -> Unit,
    onSwitchRole: () -> Unit,
    onDismissUssd: () -> Unit = {},
    onToggleMuteHardware: (Boolean) -> Unit = {},
    onToggleVirtualHeadphone: (Boolean) -> Unit = {},
    onToggleMuteAndroidMic: (Boolean) -> Unit = {},
    onCopyAudioDiagnostics: () -> Unit = {},
    onSelectSpeakerLeakTestMode: (SpeakerLeakTestMode) -> Unit = {},
    onCopyFullSoundList: () -> Unit = {},
    onToggleAutoNetwork: (Boolean) -> Unit = {},
    onSaveHotspotConfig: (String, String) -> Unit = { _, _ -> },
    onInstallApkUpdate: () -> Unit = {},
    onUpgradeModule: () -> Unit = {}
) {
    var showSettings by remember { mutableStateOf(false) }
    var hotspotSsidDraft by remember(state.hotspotSsid) { mutableStateOf(state.hotspotSsid) }
    var hotspotPassDraft by remember(state.hotspotPassword) { mutableStateOf(state.hotspotPassword) }
    var soundListCopied by remember { mutableStateOf(false) }

    if (showSettings) {
        Scaffold(
            containerColor = Color(0xFFF8FAFC),
            topBar = {
                TopAppBar(
                    title = { Text("Actual Phone Settings", fontWeight = FontWeight.SemiBold) },
                    actions = {
                        OutlinedButton(
                            onClick = { showSettings = false },
                            modifier = Modifier.padding(end = 12.dp)
                        ) { Text("Done") }
                    }
                )
            }
        ) { innerPadding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(innerPadding)
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                OutlinedCard(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.dp, Color(0xFFE2E8F0))
                ) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Silent SIM Bridge", fontWeight = FontWeight.SemiBold)
                        Text(
                            "This phone automatically stays quiet during calls and messages. Its speaker, earpiece, and microphone stay off while your iPhone handles all call voice.",
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFF475569)
                        )
                        Text(
                            text = "Status: Active automatically",
                            style = MaterialTheme.typography.labelSmall,
                            color = Color(0xFF0F766E)
                        )
                    }
                }

                OutlinedCard(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.dp, Color(0xFFE2E8F0))
                ) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Speaker Leak Test (One at a Time)", fontWeight = FontWeight.SemiBold, color = Color(0xFF0F172A))
                        Text(
                            "Pick one test fix at a time. Switching turns off the previous test right away — even during a call — so you can tell me which one stops the leak.",
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFF475569)
                        )
                        SpeakerLeakTestMode.entries.forEachIndexed { idx, mode ->
                            val selected = state.speakerLeakTestMode == mode
                            if (idx > 0) HorizontalDivider(color = Color(0xFFF1F5F9))
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { onSelectSpeakerLeakTestMode(mode) }
                                    .padding(vertical = 6.dp),
                                verticalAlignment = Alignment.Top
                            ) {
                                RadioButton(
                                    selected = selected,
                                    onClick = { onSelectSpeakerLeakTestMode(mode) },
                                    colors = RadioButtonDefaults.colors(selectedColor = Color(0xFF16A34A))
                                )
                                Column(
                                    modifier = Modifier
                                        .weight(1f)
                                        .padding(top = 6.dp, start = 4.dp)
                                ) {
                                    Text(
                                        text = mode.title,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                        color = if (selected) Color(0xFF15803D) else Color(0xFF0F172A)
                                    )
                                    Text(
                                        text = mode.subtitle,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = Color(0xFF475569)
                                    )
                                }
                            }
                        }
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(10.dp),
                            color = Color(0xFFF0FDF4),
                            border = BorderStroke(1.dp, Color(0xFFBBF7D0))
                        ) {
                            Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = state.speakerTestStatusNote.ifBlank { "Active: ${state.speakerLeakTestMode.title}" },
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = Color(0xFF166534)
                                )
                                Text(
                                    text = "Muted right now: ${state.mutedSpeakerCount} speaker switches · ${state.mutedMicCount} mic switches",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = Color(0xFF15803D)
                                )
                            }
                        }
                        OutlinedButton(
                            onClick = {
                                soundListCopied = true
                                onCopyFullSoundList()
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(if (soundListCopied) "Copied — paste it in chat" else "Copy Full Sound List (X6833B)")
                        }
                    }
                }

                OutlinedCard(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.dp, Color(0xFFE2E8F0))
                ) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Smart Wi-Fi & Hotspot Auto-Connect", fontWeight = FontWeight.SemiBold)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
                                Text("Auto Wi-Fi & Hotspot", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                                Text(
                                    "Turns Wi-Fi ON and connects to your saved Wi-Fi. If iPhone is not found on Wi-Fi, opens Hotspot automatically, then turns Hotspot off after 5 minutes without connection or when saved Wi-Fi returns.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Color(0xFF475569)
                                )
                            }
                            Switch(
                                checked = state.autoNetworkRecoveryEnabled,
                                onCheckedChange = onToggleAutoNetwork
                            )
                        }
                        Text(
                            text = "Status: ${state.networkStatusNote}",
                            style = MaterialTheme.typography.labelSmall,
                            color = Color(0xFF0F766E)
                        )
                        Text(
                            text = if (state.sharedWifiSsids.isNotEmpty()) {
                                "Saved shared Wi-Fi: ${state.sharedWifiSsids.joinToString(", ")}"
                            } else {
                                "No shared Wi-Fi saved yet — connect once to remember it automatically."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFF475569)
                        )
                        OutlinedTextField(
                            value = hotspotSsidDraft,
                            onValueChange = { hotspotSsidDraft = it },
                            label = { Text("Fallback Hotspot Name (optional)") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = hotspotPassDraft,
                            onValueChange = { hotspotPassDraft = it },
                            label = { Text("Hotspot Password (8+ chars, or blank for open)") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedButton(
                            onClick = { onSaveHotspotConfig(hotspotSsidDraft, hotspotPassDraft) },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Save Hotspot Settings")
                        }
                    }
                }

                OutlinedCard(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.dp, Color(0xFFE2E8F0))
                ) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Easy App Update (Root)", fontWeight = FontWeight.SemiBold)
                        Text(
                            "Pick a downloaded Simple Call APK to update in-place via root — all v1.8.2+ builds share one permanent signing key so future updates never hit signature mismatch.",
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFF475569)
                        )
                        Button(
                            onClick = {
                                onInstallApkUpdate()
                                showSettings = false
                            },
                            modifier = Modifier.fillMaxWidth(),
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF15803D))
                        ) {
                            Text("Install Updated APK")
                        }
                        OutlinedButton(
                            onClick = {
                                onUpgradeModule()
                                showSettings = false
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Upgrade System Power Module (v2.0.4)")
                        }
                    }
                }

                OutlinedCard(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.dp, Color(0xFFE2E8F0))
                ) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Phone Connection", fontWeight = FontWeight.SemiBold)
                        Text(
                            text = if (state.isBoundToActor) {
                                "This phone is permanently paired with your Actor phone."
                            } else {
                                "Waiting for your Actor phone to enter the passcode."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFF475569)
                        )
                        OutlinedButton(
                            onClick = {
                                onResetPairing()
                                showSettings = false
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Unpair & Create New Passcode")
                        }
                    }
                }

                OutlinedCard(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.dp, Color(0xFFE2E8F0))
                ) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Setup & Role", fontWeight = FontWeight.SemiBold)
                        OutlinedButton(
                            onClick = {
                                onRecheckAll()
                                showSettings = false
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Check Root & Permissions Again")
                        }
                        Button(
                            onClick = onSwitchRole,
                            modifier = Modifier.fillMaxWidth(),
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF0F172A))
                        ) {
                            Text("Switch Role (Actual / Actor)")
                        }
                    }
                }
            }
        }
        return
    }

    val allReady = state.checklist.isNotEmpty() && state.checklist.all { it.ok }

    Scaffold(
        containerColor = Color(0xFFF8FAFC),
        topBar = {
            TopAppBar(
                title = { Text("Actual Phone", fontWeight = FontWeight.SemiBold) },
                actions = {
                    OutlinedButton(
                        onClick = { showSettings = true },
                        modifier = Modifier.padding(end = 12.dp)
                    ) {
                        Text("Settings")
                    }
                }
            )
        }
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // Unrooted Testing Notice when Root or Helper is missing
            if (!state.rootGranted || !state.captureAudioOutput) {
                item {
                    Surface(
                        color = Color(0xFFF0F9FF),
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, Color(0xFFBAE6FD)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = "Testing without Root: Dialing, SIM 1/2 switching, signal bars & SMS alerts work while open, but Root + Magisk Helper is required to send call voice audio.",
                            modifier = Modifier.padding(14.dp),
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFF0C4A6E)
                        )
                    }
                }
            }

            state.statusNote?.let { note ->
                item {
                    Surface(
                        color = Color(0xFFFEF3C7),
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, Color(0xFFFDE68A)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = note,
                            modifier = Modifier.padding(14.dp),
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFF92400E)
                        )
                    }
                }
            }

            state.activeUssdCode?.let { ussdCode ->
                item {
                    Surface(
                        color = Color(0xFFFFF7ED),
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, Color(0xFFFDBA74)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = "USSD Running: $ussdCode",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = Color(0xFF9A3412)
                            )
                            Text(
                                text = state.activeUssdMessage ?: "Waiting for carrier response. Carrier USSD has no cancel option while running.",
                                style = MaterialTheme.typography.bodySmall,
                                color = Color(0xFF7C2D12)
                            )
                            OutlinedButton(onClick = onDismissUssd) {
                                Text("Hide & Ignore Result")
                            }
                        }
                    }
                }
            }

            // Passcode & Pairing Card
            item {
                OutlinedCard(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    border = BorderStroke(1.dp, Color(0xFFE2E8F0))
                ) {
                    Column(modifier = Modifier.padding(18.dp)) {
                        if (state.isBoundToActor) {
                            Text(
                                text = if (state.connectedTerminals > 0) "Actor Phone Connected" else "Paired & Running in Background",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = Color(0xFF15803D)
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = "Your phones are permanently linked. You do not need to enter a passcode again.",
                                style = MaterialTheme.typography.bodySmall,
                                color = Color(0xFF475569)
                            )
                            if (state.callState.name != "IDLE" && state.callState.name != "ENDED") {
                                Spacer(modifier = Modifier.height(10.dp))
                                Text(
                                    text = "Current Call (SIM ${state.activeSimSlot + 1}): ${state.callState.name} ${state.activeNumber.orEmpty()}".trim(),
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                    color = Color(0xFF0F172A)
                                )
                                Spacer(modifier = Modifier.height(8.dp))
                                Button(
                                    onClick = onHangupCall,
                                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFDC2626))
                                ) {
                                    Text("End Call (Cuts Both Phones)")
                                }
                            }
                        } else {
                            Text(
                                text = "Passcode for Your Actor Phone",
                                style = MaterialTheme.typography.labelMedium,
                                color = Color(0xFF64748B)
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = state.pairingPin,
                                style = MaterialTheme.typography.displaySmall,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                color = Color(0xFF0F172A)
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = "Connect both phones to the same Wi-Fi or Hotspot, open Actor on your other phone, and enter this passcode once.",
                                style = MaterialTheme.typography.bodySmall,
                                color = Color(0xFF475569)
                            )
                        }
                    }
                }
            }

            // Live Dual-SIM Cards with Real-time Signal Bars
            if (state.simSlots.isNotEmpty()) {
                item {
                    OutlinedCard(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                        border = BorderStroke(1.dp, Color(0xFFE2E8F0))
                    ) {
                        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text("SIM Cards & Live Signal", fontWeight = FontWeight.SemiBold, color = Color(0xFF0F172A))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                state.simSlots.forEach { sim ->
                                    Surface(
                                        modifier = Modifier.weight(1f),
                                        shape = RoundedCornerShape(12.dp),
                                        color = Color(0xFFF8FAFC),
                                        border = BorderStroke(1.dp, Color(0xFFE2E8F0))
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(12.dp),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(sim.label, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                                                Text(
                                                    text = sim.carrier,
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = if (sim.ready) Color(0xFF475569) else Color(0xFF94A3B8)
                                                )
                                            }
                                            AndroidSignalBars(
                                                bars = sim.signalBars,
                                                networkType = sim.networkType,
                                                activeColor = if (sim.ready) Color(0xFF16A34A) else Color(0xFF94A3B8)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Verification Checklist
            item {
                OutlinedCard(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    border = BorderStroke(1.dp, Color(0xFFE2E8F0))
                ) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = if (allReady) "Everything Ready" else "Setup Checks",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = Color(0xFF0F172A)
                            )
                            OutlinedButton(onClick = onRecheckAll) {
                                Text("Refresh")
                            }
                        }

                        state.checklist.forEachIndexed { idx, item ->
                            if (idx > 0) HorizontalDivider(color = Color(0xFFF1F5F9))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(
                                    modifier = Modifier.weight(1f).padding(end = 8.dp),
                                    verticalAlignment = Alignment.Top
                                ) {
                                    Text(
                                        text = if (item.ok) "✓" else "✗",
                                        fontWeight = FontWeight.Bold,
                                        color = if (item.ok) Color(0xFF16A34A) else Color(0xFFDC2626),
                                        modifier = Modifier.padding(end = 10.dp)
                                    )
                                    Column {
                                        Text(
                                            text = item.title,
                                            fontWeight = FontWeight.Medium,
                                            color = Color(0xFF0F172A),
                                            style = MaterialTheme.typography.bodyMedium
                                        )
                                        Text(
                                            text = item.fixHint,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = if (item.ok) Color(0xFF64748B) else Color(0xFFB45309)
                                        )
                                    }
                                }

                                if (!item.ok && item.actionLabel != null) {
                                    Button(
                                        onClick = { onFixCheckItem(item) },
                                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF0F172A))
                                    ) {
                                        Text(item.actionLabel)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
