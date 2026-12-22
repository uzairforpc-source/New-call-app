package com.trrn.relay.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.trrn.relay.protocol.CallState
import com.trrn.relay.protocol.SimSlotInfo
import com.trrn.relay.terminal.ConnectionStatus
import com.trrn.relay.terminal.TerminalUiState

private val KEYPAD_ROWS = listOf(
    listOf("1" to "", "2" to "ABC", "3" to "DEF"),
    listOf("4" to "GHI", "5" to "JKL", "6" to "MNO"),
    listOf("7" to "PQRS", "8" to "TUV", "9" to "WXYZ"),
    listOf("*" to "", "0" to "+", "#" to "")
)

@Composable
fun TerminalRootScreen(
    state: TerminalUiState,
    onDial: (String) -> Unit,
    onHangup: () -> Unit,
    onToggleMute: () -> Unit,
    onToggleSpeaker: () -> Unit,
    onToggleAec: () -> Unit,
    onSelectSim: (Int) -> Unit,
    onSubmitPasscode: (String) -> Unit,
    onSearchAgain: () -> Unit,
    onForgetPairedPhone: () -> Unit,
    onSwitchRole: () -> Unit
) {
    if (state.callState == CallState.DIALING || state.callState == CallState.RINGING || state.callState == CallState.ACTIVE) {
        ActiveCallScreen(
            state = state,
            onToggleMute = onToggleMute,
            onToggleSpeaker = onToggleSpeaker,
            onHangup = onHangup
        )
        return
    }

    if (!state.isBound) {
        ActorPairingScreen(
            state = state,
            onSubmitPasscode = onSubmitPasscode,
            onSearchAgain = onSearchAgain,
            onSwitchRole = onSwitchRole
        )
        return
    }

    var selectedTab by remember { mutableIntStateOf(0) }
    var number by remember { mutableStateOf("") }

    Scaffold(
        containerColor = Color.White,
        bottomBar = {
            NavigationBar(containerColor = Color(0xFFF9F9FB)) {
                NavigationBarItem(
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    icon = { Icon(TrrnIcons.Dialpad, contentDescription = "Keypad") },
                    label = { Text("Keypad") }
                )
                NavigationBarItem(
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    icon = { Icon(TrrnIcons.History, contentDescription = "Recents") },
                    label = { Text("Recents") }
                )
                NavigationBarItem(
                    selected = selectedTab == 2,
                    onClick = { selectedTab = 2 },
                    icon = { Icon(TrrnIcons.Settings, contentDescription = "Settings") },
                    label = { Text("Settings") }
                )
            }
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            if (selectedTab != 2) {
                DualSimStatusHeader(
                    status = state.connectionStatus,
                    simSlots = state.simSlots,
                    selectedSimSlot = state.selectedSimSlot,
                    onSelectSim = onSelectSim
                )
            }

            state.errorBanner?.let { err ->
                Surface(
                    color = Color(0xFFFEF2F2),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 6.dp),
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, Color(0xFFFECACA))
                ) {
                    Text(
                        text = err,
                        color = Color(0xFFB91C1C),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(12.dp)
                    )
                }
            }

            when (selectedTab) {
                0 -> IosDialpadView(
                    number = number,
                    selectedSimLabel = state.simSlots.firstOrNull { it.slotIndex == state.selectedSimSlot }?.let {
                        "${it.label} · ${it.carrier}"
                    } ?: "SIM ${state.selectedSimSlot + 1}",
                    onDigit = { number += it },
                    onBackspace = { if (number.isNotEmpty()) number = number.dropLast(1) },
                    onCall = { onDial(number) }
                )
                1 -> RecentsView(
                    state = state,
                    onRedial = {
                        number = it
                        onDial(it)
                    }
                )
                2 -> ActorSettingsView(
                    state = state,
                    onToggleAec = onToggleAec,
                    onReconnect = onSearchAgain,
                    onForgetPairedPhone = onForgetPairedPhone,
                    onSwitchRole = onSwitchRole
                )
            }
        }
    }
}

@Composable
private fun DualSimStatusHeader(
    status: ConnectionStatus,
    simSlots: List<SimSlotInfo>,
    selectedSimSlot: Int,
    onSelectSim: (Int) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            simSlots.forEach { sim ->
                val isSelected = sim.slotIndex == selectedSimSlot
                Surface(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(12.dp))
                        .clickable { onSelectSim(sim.slotIndex) },
                    shape = RoundedCornerShape(12.dp),
                    color = if (isSelected) Color(0xFFECFDF5) else Color(0xFFF3F4F6),
                    border = BorderStroke(
                        1.dp,
                        if (isSelected) Color(0xFF34C759) else Color(0xFFE5E7EB)
                    )
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = sim.label,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                color = if (isSelected) Color(0xFF15803D) else Color(0xFF374151)
                            )
                            Text(
                                text = sim.carrier,
                                fontSize = 11.sp,
                                maxLines = 1,
                                color = if (sim.ready) Color(0xFF4B5563) else Color(0xFF9CA3AF)
                            )
                        }
                        AndroidSignalBars(
                            bars = sim.signalBars,
                            networkType = sim.networkType,
                            activeColor = if (sim.ready) {
                                if (isSelected) Color(0xFF16A34A) else Color(0xFF374151)
                            } else Color(0xFFD1D5DB)
                        )
                    }
                }
            }
        }

        if (status != ConnectionStatus.CONNECTED) {
            Text(
                text = when (status) {
                    ConnectionStatus.RECONNECTING -> "Reconnecting to Actual phone..."
                    ConnectionStatus.SEARCHING -> "Finding Actual phone..."
                    else -> "Waiting for Actual phone..."
                },
                style = MaterialTheme.typography.labelSmall,
                color = Color(0xFFB45309)
            )
        }
    }
}

@Composable
private fun ActorPairingScreen(
    state: TerminalUiState,
    onSubmitPasscode: (String) -> Unit,
    onSearchAgain: () -> Unit,
    onSwitchRole: () -> Unit
) {
    var passcode by remember { mutableStateOf("") }

    Scaffold(containerColor = Color(0xFFF8FAFC)) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(24.dp),
            verticalArrangement = Arrangement.Center
        ) {
            Text(
                text = "Connect to Actual Phone",
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold,
                color = Color(0xFF0F172A)
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = state.statusDetail,
                style = MaterialTheme.typography.bodyMedium,
                color = if (state.connectionStatus == ConnectionStatus.FOUND_NEEDS_PASSCODE) Color(0xFF15803D) else Color(0xFF475569)
            )

            state.errorBanner?.let { err ->
                Spacer(modifier = Modifier.height(12.dp))
                Surface(
                    color = Color(0xFFFEF2F2),
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, Color(0xFFFECACA)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = err,
                        color = Color(0xFFB91C1C),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(12.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(24.dp))

            OutlinedCard(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                border = BorderStroke(1.dp, Color(0xFFE2E8F0))
            ) {
                Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        text = "Enter the 6-digit passcode shown on your Actual phone. You only need to do this once.",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFF475569)
                    )
                    OutlinedTextField(
                        value = passcode,
                        onValueChange = { if (it.length <= 6 && it.all { ch -> ch.isDigit() }) passcode = it },
                        label = { Text("6-digit passcode") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Button(
                        onClick = { onSubmitPasscode(passcode) },
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF34C759))
                    ) {
                        Text("Bind Phones")
                    }
                    OutlinedButton(
                        onClick = onSearchAgain,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Search Wi-Fi / Hotspot Again")
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))
            OutlinedButton(
                onClick = onSwitchRole,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Switch Role (Actual / Actor)")
            }
        }
    }
}

@Composable
private fun IosDialpadView(
    number: String,
    selectedSimLabel: String,
    onDigit: (String) -> Unit,
    onBackspace: () -> Unit,
    onCall: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 28.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceBetween
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(72.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = number,
                    fontSize = if (number.length > 11) 26.sp else 36.sp,
                    fontWeight = FontWeight.Normal,
                    color = Color(0xFF111827),
                    maxLines = 1,
                    textAlign = TextAlign.Center
                )
            }
            Text(
                text = "Calling via $selectedSimLabel",
                fontSize = 11.sp,
                color = Color(0xFF6B7280)
            )
        }

        Column(verticalArrangement = Arrangement.spacedBy(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            KEYPAD_ROWS.forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(22.dp)) {
                    row.forEach { (digit, letters) ->
                        Box(
                            modifier = Modifier
                                .size(74.dp)
                                .clip(CircleShape)
                                .background(Color(0xFFE5E5EA))
                                .clickable { onDigit(digit) },
                            contentAlignment = Alignment.Center
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(
                                    text = digit,
                                    fontSize = 30.sp,
                                    fontWeight = FontWeight.Normal,
                                    color = Color.Black
                                )
                                if (letters.isNotEmpty()) {
                                    Text(
                                        text = letters,
                                        fontSize = 9.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        letterSpacing = 1.2.sp,
                                        color = Color(0xFF3C3C43)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 10.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Spacer(modifier = Modifier.size(48.dp))
            Box(
                modifier = Modifier
                    .size(72.dp)
                    .clip(CircleShape)
                    .background(Color(0xFF34C759))
                    .clickable { onCall() },
                contentAlignment = Alignment.Center
            ) {
                Icon(TrrnIcons.Call, contentDescription = "Call", tint = Color.White, modifier = Modifier.size(30.dp))
            }
            IconButton(onClick = onBackspace, modifier = Modifier.size(48.dp)) {
                Icon(TrrnIcons.Backspace, contentDescription = "Backspace", tint = Color(0xFF6B7280))
            }
        }
    }
}

@Composable
private fun ActiveCallScreen(
    state: TerminalUiState,
    onToggleMute: () -> Unit,
    onToggleSpeaker: () -> Unit,
    onHangup: () -> Unit
) {
    val mins = state.callDurationSec / 60
    val secs = state.callDurationSec % 60
    val timer = String.format("%02d:%02d", mins, secs)
    val stateLabel = when (state.callState) {
        CallState.DIALING -> "calling via SIM ${state.selectedSimSlot + 1}..."
        CallState.RINGING -> "ringing..."
        CallState.ACTIVE -> timer
        else -> "call ended"
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF1C1C1E))
            .padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceBetween
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(top = 40.dp)) {
            Text(
                text = "SIM ${state.selectedSimSlot + 1}",
                fontSize = 12.sp,
                color = Color(0xFFAEAEB2)
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = state.activeNumber,
                fontSize = 32.sp,
                fontWeight = FontWeight.Normal,
                color = Color.White
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = stateLabel,
                fontSize = 16.sp,
                color = Color(0xFFAEAEB2)
            )
        }

        Row(horizontalArrangement = Arrangement.spacedBy(32.dp)) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Box(
                    modifier = Modifier
                        .size(68.dp)
                        .clip(CircleShape)
                        .background(if (state.muted) Color.White else Color(0xFF2C2C2E))
                        .clickable { onToggleMute() },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        TrrnIcons.Mute,
                        contentDescription = "Mute",
                        tint = if (state.muted) Color.Black else Color.White
                    )
                }
                Spacer(modifier = Modifier.height(8.dp))
                Text(if (state.muted) "muted" else "mute", color = Color.White, style = MaterialTheme.typography.labelMedium)
            }

            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Box(
                    modifier = Modifier
                        .size(68.dp)
                        .clip(CircleShape)
                        .background(if (state.speakerOn) Color.White else Color(0xFF2C2C2E))
                        .clickable { onToggleSpeaker() },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        TrrnIcons.Speaker,
                        contentDescription = "Speaker",
                        tint = if (state.speakerOn) Color.Black else Color.White
                    )
                }
                Spacer(modifier = Modifier.height(8.dp))
                Text("speaker", color = Color.White, style = MaterialTheme.typography.labelMedium)
            }
        }

        Box(
            modifier = Modifier
                .padding(bottom = 28.dp)
                .size(72.dp)
                .clip(CircleShape)
                .background(Color(0xFFFF3B30))
                .clickable { onHangup() },
            contentAlignment = Alignment.Center
        ) {
            Icon(TrrnIcons.CallEnd, contentDescription = "End Call", tint = Color.White, modifier = Modifier.size(30.dp))
        }
    }
}

@Composable
private fun RecentsView(state: TerminalUiState, onRedial: (String) -> Unit) {
    if (state.recents.isEmpty()) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("No Recents", color = Color(0xFF6B7280))
        }
        return
    }
    LazyColumn(modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        items(state.recents) { item ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onRedial(item.number) }
                    .padding(vertical = 14.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text(item.number, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                    Text("${item.durationSec}s", style = MaterialTheme.typography.bodySmall, color = Color(0xFF6B7280))
                }
                Icon(TrrnIcons.Call, contentDescription = "Call ${item.number}", tint = Color(0xFF34C759))
            }
            HorizontalDivider(color = Color(0xFFF3F4F6))
        }
    }
}

@Composable
private fun ActorSettingsView(
    state: TerminalUiState,
    onToggleAec: () -> Unit,
    onReconnect: () -> Unit,
    onForgetPairedPhone: () -> Unit,
    onSwitchRole: () -> Unit
) {
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item {
            Text("Settings", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        }

        item {
            OutlinedCard(modifier = Modifier.fillMaxWidth(), border = BorderStroke(1.dp, Color(0xFFE2E8F0))) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Paired Actual Phone", fontWeight = FontWeight.SemiBold)
                    Text(
                        text = if (state.connectionStatus == ConnectionStatus.CONNECTED) {
                            "Connected and ready for calls."
                        } else {
                            "Searching for your Actual phone on Wi-Fi or Hotspot."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFF475569)
                    )
                    OutlinedButton(onClick = onReconnect, modifier = Modifier.fillMaxWidth()) {
                        Text("Check Connection")
                    }
                    OutlinedButton(onClick = onForgetPairedPhone, modifier = Modifier.fillMaxWidth()) {
                        Text("Unpair & Enter Different Passcode")
                    }
                }
            }
        }

        item {
            OutlinedCard(modifier = Modifier.fillMaxWidth(), border = BorderStroke(1.dp, Color(0xFFE2E8F0))) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Reduce Voice Echo", fontWeight = FontWeight.SemiBold)
                        Text(
                            "Helps prevent hearing your own voice during calls.",
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFF64748B)
                        )
                    }
                    Switch(checked = state.aecEnabled, onCheckedChange = { onToggleAec() })
                }
            }
        }

        item {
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
