package com.trrn.relay.terminal

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import com.trrn.relay.data.AppPreferences
import com.trrn.relay.data.RecentCallRecord
import com.trrn.relay.protocol.BackoffCalculator
import com.trrn.relay.protocol.CallState
import com.trrn.relay.protocol.DiscoveredGateway
import com.trrn.relay.protocol.EmergencyGuard
import com.trrn.relay.protocol.SignalingEnvelope
import com.trrn.relay.protocol.SimSlotInfo
import com.trrn.relay.protocol.TrrnConstants
import com.trrn.relay.protocol.TrrnJson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.java_websocket.client.WebSocketClient
import org.java_websocket.handshake.ServerHandshake
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.URI
import java.util.UUID

enum class ConnectionStatus {
    DISCONNECTED,
    SEARCHING,
    FOUND_NEEDS_PASSCODE,
    CONNECTING,
    CONNECTED,
    RECONNECTING,
    WRONG_PASSCODE
}

data class TerminalUiState(
    val isBound: Boolean = false,
    val connectionStatus: ConnectionStatus = ConnectionStatus.SEARCHING,
    val statusDetail: String = "Looking for your Actual phone...",
    val foundHostIp: String? = null,
    val foundHostName: String? = null,
    val discoveredGateways: List<DiscoveredGateway> = emptyList(),
    val simSlots: List<SimSlotInfo> = listOf(
        SimSlotInfo(0, "SIM 1", "SIM 1", true, 3, "LTE"),
        SimSlotInfo(1, "SIM 2", "No SIM", false, 0, "")
    ),
    val selectedSimSlot: Int = 0,
    val callState: CallState = CallState.IDLE,
    val activeNumber: String = "",
    val callDurationSec: Int = 0,
    val muted: Boolean = false,
    val speakerOn: Boolean = false,
    val aecEnabled: Boolean = true,
    val errorBanner: String? = null,
    val backoffAttempt: Int = 0,
    val recents: List<RecentCallRecord> = emptyList()
)

class TerminalClient(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = AppPreferences(appContext)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val audioEngine = TerminalAudioEngine(appContext) { }
    private val nsdManager = appContext.getSystemService(NsdManager::class.java)

    private var wsClient: WebSocketClient? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var heartbeatJob: Job? = null
    private var reconnectJob: Job? = null
    private var searchJob: Job? = null
    private var callTimerJob: Job? = null
    private var manualDisconnect = false
    private var heartbeatSeq = 0L
    @Volatile private var lastServerMessageMs = 0L
    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private val _state = MutableStateFlow(
        TerminalUiState(
            isBound = prefs.isActorBound(),
            recents = prefs.getRecents()
        )
    )
    val state: StateFlow<TerminalUiState> = _state.asStateFlow()

    fun selectSimSlot(slot: Int) {
        val next = slot.coerceIn(0, 1)
        _state.value = _state.value.copy(selectedSimSlot = next)
    }

    fun autoConnect() {
        manualDisconnect = false
        registerNetworkCallback()
        val savedIp = prefs.getSavedGatewayIp()
        val savedToken = prefs.getSavedTerminalToken()

        if (!savedIp.isNullOrBlank() && !savedToken.isNullOrBlank()) {
            _state.value = _state.value.copy(
                isBound = true,
                connectionStatus = ConnectionStatus.CONNECTING,
                statusDetail = "Connecting..."
            )
            connectWithCredentials(savedIp, prefs.getSavedGatewayPort(), token = savedToken, pin = null)
        } else {
            findActualPhoneOnWifiOrHotspot()
        }
    }

    private fun registerNetworkCallback() {
        if (networkCallback != null) return
        val cm = appContext.getSystemService(ConnectivityManager::class.java) ?: return
        connectivityManager = cm
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (manualDisconnect) return
                // Never disrupt a live open connection
                if (wsClient?.isOpen == true) return
                val status = _state.value.connectionStatus
                if (status != ConnectionStatus.CONNECTED && status != ConnectionStatus.WRONG_PASSCODE) {
                    scope.launch {
                        delay(700)
                        if (wsClient?.isOpen == true) return@launch
                        if (prefs.isActorBound()) {
                            autoConnect()
                        } else {
                            findActualPhoneOnWifiOrHotspot()
                        }
                    }
                }
            }
        }
        networkCallback = callback
        val req = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        runCatching { cm.registerNetworkCallback(req, callback) }
    }

    fun findActualPhoneOnWifiOrHotspot() {
        stopMdnsDiscovery()
        searchJob?.cancel()
        _state.value = _state.value.copy(
            connectionStatus = ConnectionStatus.SEARCHING,
            statusDetail = "Looking for Actual phone on Wi-Fi or Hotspot...",
            errorBanner = null
        )

        startMdnsListener()

        searchJob = scope.launch {
            val foundIp = probeLocalSubnetsForHost()
            if (foundIp != null && _state.value.connectionStatus == ConnectionStatus.SEARCHING) {
                onHostIpFound(foundIp, "Actual Phone ($foundIp)")
            } else if (_state.value.connectionStatus == ConnectionStatus.SEARCHING) {
                delay(2500)
                if (_state.value.connectionStatus == ConnectionStatus.SEARCHING) {
                    _state.value = _state.value.copy(
                        connectionStatus = ConnectionStatus.DISCONNECTED,
                        statusDetail = "Actual phone not found yet. Share Wi-Fi or Hotspot."
                    )
                }
            }
        }
    }

    private suspend fun probeLocalSubnetsForHost(): String? {
        val candidates = linkedSetOf<String>()
        val wifi = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        @Suppress("DEPRECATION")
        val gwInt = wifi?.dhcpInfo?.gateway ?: 0
        if (gwInt != 0) {
            val gwIp = String.format(
                "%d.%d.%d.%d",
                gwInt and 0xff,
                (gwInt shr 8) and 0xff,
                (gwInt shr 16) and 0xff,
                (gwInt shr 24) and 0xff
            )
            if (gwIp != "0.0.0.0") candidates.add(gwIp)
        }
        candidates.addAll(listOf("192.168.43.1", "192.168.49.1", "172.20.10.1", "192.168.137.1"))

        val localIp = resolveLocalIpv4Address()
        if (localIp != null) {
            val prefix = localIp.substringBeforeLast('.')
            for (i in 1..254) {
                val ip = "$prefix.$i"
                if (ip != localIp) candidates.add(ip)
            }
        }

        val chunked = candidates.toList().chunked(32)
        for (batch in chunked) {
            val hits = batch.map { ip ->
                scope.async(Dispatchers.IO) {
                    if (isPortOpen(ip, TrrnConstants.WS_PORT, 180)) ip else null
                }
            }.awaitAll().filterNotNull()
            if (hits.isNotEmpty()) return hits.first()
        }
        return null
    }

    private fun isPortOpen(ip: String, port: Int, timeoutMs: Int): Boolean {
        return runCatching {
            Socket().use { sock ->
                sock.connect(InetSocketAddress(ip, port), timeoutMs)
                true
            }
        }.getOrDefault(false)
    }

    private fun startMdnsListener() {
        val manager = nsdManager ?: return
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {}
            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (!serviceInfo.serviceType.contains("_trrn")) return
                @Suppress("DEPRECATION")
                manager.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
                    override fun onServiceResolved(resolved: NsdServiceInfo) {
                        @Suppress("DEPRECATION")
                        val ip = resolved.host?.hostAddress ?: return
                        onHostIpFound(ip, resolved.serviceName)
                    }
                })
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
        }
        discoveryListener = listener
        runCatching {
            manager.discoverServices(TrrnConstants.MDNS_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        }
    }

    private fun stopMdnsDiscovery() {
        discoveryListener?.let { runCatching { nsdManager?.stopServiceDiscovery(it) } }
        discoveryListener = null
    }

    private fun onHostIpFound(ip: String, name: String) {
        val savedToken = prefs.getSavedTerminalToken()
        if (!savedToken.isNullOrBlank()) {
            connectWithCredentials(ip, TrrnConstants.WS_PORT, token = savedToken, pin = null)
        } else {
            _state.value = _state.value.copy(
                foundHostIp = ip,
                foundHostName = name,
                connectionStatus = ConnectionStatus.FOUND_NEEDS_PASSCODE,
                statusDetail = "Found your Actual phone"
            )
        }
    }

    fun submitPasscode(pin: String) {
        val cleaned = pin.filter { it.isDigit() }
        if (cleaned.length != 6) {
            _state.value = _state.value.copy(errorBanner = "Enter the 6-digit passcode shown on your Actual phone.")
            return
        }
        val ip = _state.value.foundHostIp
        if (ip.isNullOrBlank()) {
            scope.launch {
                val probed = probeLocalSubnetsForHost()
                if (probed != null) {
                    connectWithCredentials(probed, TrrnConstants.WS_PORT, token = null, pin = cleaned)
                } else {
                    _state.value = _state.value.copy(errorBanner = "Could not find Actual phone on this Wi-Fi or Hotspot.")
                }
            }
            return
        }
        connectWithCredentials(ip, TrrnConstants.WS_PORT, token = null, pin = cleaned)
    }

    fun forgetPairedPhone() {
        manualDisconnect = true
        heartbeatJob?.cancel()
        reconnectJob?.cancel()
        audioEngine.stop()
        wsClient?.close()
        prefs.clearSavedGateway()
        _state.value = _state.value.copy(
            isBound = false,
            foundHostIp = null,
            connectionStatus = ConnectionStatus.SEARCHING,
            statusDetail = "Looking for your Actual phone...",
            errorBanner = null
        )
        manualDisconnect = false
        findActualPhoneOnWifiOrHotspot()
    }

    private fun connectWithCredentials(ip: String, port: Int, token: String?, pin: String?) {
        wsClient?.close()
        _state.value = _state.value.copy(
            connectionStatus = ConnectionStatus.CONNECTING,
            statusDetail = "Connecting...",
            errorBanner = null
        )

        val uri = URI("ws://$ip:$port")
        val client = object : WebSocketClient(uri) {
            override fun onOpen(handshakedata: ServerHandshake?) {
                send(
                    TrrnJson.encode(
                        SignalingEnvelope(
                            type = "AUTH",
                            deviceId = prefs.getDeviceId(),
                            deviceName = Build.MODEL ?: "Actor Phone",
                            token = token?.takeIf { it.isNotBlank() },
                            pin = pin?.takeIf { it.isNotBlank() }
                        )
                    )
                )
            }

            override fun onMessage(message: String) {
                if (wsClient !== this) return
                handleSignaling(ip, port, message)
            }

            override fun onClose(code: Int, reason: String?, remote: Boolean) {
                if (wsClient !== this) return
                heartbeatJob?.cancel()
                audioEngine.stop()
                lastServerMessageMs = 0L
                if (_state.value.callState != CallState.IDLE) {
                    stopCallTimerAndRecord(_state.value.activeNumber, CallState.FAILED)
                    _state.value = _state.value.copy(
                        callState = CallState.IDLE,
                        callDurationSec = 0,
                        muted = false,
                        speakerOn = false,
                        errorBanner = "Connection lost — call screen closed."
                    )
                }
                if (!manualDisconnect && _state.value.connectionStatus != ConnectionStatus.WRONG_PASSCODE) {
                    scheduleReconnect(ip, port)
                }
            }

            override fun onError(ex: Exception?) {}
        }
        wsClient = client
        client.connect()
    }

    private fun handleSignaling(ip: String, port: Int, raw: String) {
        val env = runCatching { TrrnJson.decode(raw) }.getOrNull() ?: return
        lastServerMessageMs = System.currentTimeMillis()
        if (_state.value.isBound &&
            _state.value.connectionStatus != ConnectionStatus.CONNECTED &&
            env.type != "HELLO" && env.type != "AUTH_ERROR" && env.type != "AUTH_OK"
        ) {
            _state.value = _state.value.copy(
                connectionStatus = ConnectionStatus.CONNECTED,
                statusDetail = "Ready",
                errorBanner = null,
                backoffAttempt = 0
            )
        }
        when (env.type) {
            "AUTH_OK" -> {
                val sessionToken = env.sessionToken.orEmpty()
                prefs.saveBoundActualPhone(ip, port, sessionToken)
                _state.value = _state.value.copy(
                    isBound = true,
                    foundHostIp = ip,
                    connectionStatus = ConnectionStatus.CONNECTED,
                    statusDetail = "Ready",
                    backoffAttempt = 0,
                    errorBanner = null
                )
                startHeartbeat()
            }
            "AUTH_ERROR" -> {
                if (prefs.isActorBound()) {
                    prefs.clearSavedGateway()
                }
                _state.value = _state.value.copy(
                    isBound = false,
                    connectionStatus = ConnectionStatus.WRONG_PASSCODE,
                    statusDetail = "Passcode did not match",
                    errorBanner = env.message ?: "Wrong passcode. Check your Actual phone and try again."
                )
            }
            "HOST_STATUS" -> {
                val incomingSlots = env.simSlots
                val currentSlot = _state.value.selectedSimSlot
                val nextSlot = if (!incomingSlots.isNullOrEmpty() && incomingSlots.none { it.slotIndex == currentSlot && it.ready }) {
                    incomingSlots.firstOrNull { it.ready }?.slotIndex ?: currentSlot
                } else {
                    currentSlot
                }
                _state.value = _state.value.copy(
                    foundHostName = env.deviceName ?: "Actual Phone",
                    simSlots = incomingSlots?.takeIf { it.isNotEmpty() } ?: _state.value.simSlots,
                    selectedSimSlot = nextSlot
                )
            }
            "CALL_STATE" -> {
                val parsed = runCatching { CallState.valueOf(env.state.orEmpty()) }.getOrDefault(CallState.IDLE)
                val number = env.number ?: _state.value.activeNumber
                if (_state.value.connectionStatus != ConnectionStatus.CONNECTED &&
                    (parsed == CallState.DIALING || parsed == CallState.RINGING || parsed == CallState.ACTIVE)
                ) {
                    return
                }
                if (parsed == CallState.ACTIVE) {
                    _state.value = _state.value.copy(callState = parsed, activeNumber = number)
                    startCallTimer()
                } else if (parsed == CallState.ENDED || parsed == CallState.FAILED || parsed == CallState.IDLE) {
                    audioEngine.stop()
                    stopCallTimerAndRecord(number, parsed)
                    _state.value = _state.value.copy(
                        callState = CallState.IDLE,
                        callDurationSec = 0,
                        muted = false,
                        speakerOn = false
                    )
                } else {
                    _state.value = _state.value.copy(callState = parsed, activeNumber = number)
                }
            }
            "AUDIO_START" -> {
                val token = prefs.getSavedTerminalToken().orEmpty()
                audioEngine.start(scope, ip, env.udpPort ?: TrrnConstants.UDP_PORT, token)
            }
            "AUDIO_STOP" -> {
                audioEngine.stop()
            }
            "ERROR" -> {
                _state.value = _state.value.copy(errorBanner = env.message)
            }
        }
    }

    fun dial(rawNumber: String) {
        val cleaned = EmergencyGuard.sanitize(rawNumber)
        if (cleaned.isBlank()) {
            _state.value = _state.value.copy(errorBanner = "Enter a phone number.")
            return
        }
        if (EmergencyGuard.isEmergencyNumber(cleaned)) {
            _state.value = _state.value.copy(
                errorBanner = "Emergency numbers ($cleaned) cannot be placed here. Use the phone's main emergency dialer."
            )
            return
        }
        val socket = wsClient
        val isFresh = System.currentTimeMillis() - lastServerMessageMs < 35_000L
        if (manualDisconnect || _state.value.connectionStatus != ConnectionStatus.CONNECTED || socket == null || !socket.isOpen || !isFresh) {
            _state.value = _state.value.copy(errorBanner = "Not connected to your Actual phone.")
            return
        }
        val simSlot = _state.value.selectedSimSlot
        val sent = runCatching {
            socket.send(
                TrrnJson.encode(
                    SignalingEnvelope(
                        type = "DIAL",
                        deviceId = prefs.getDeviceId(),
                        number = cleaned,
                        simSlot = simSlot,
                        requestId = UUID.randomUUID().toString().take(8)
                    )
                )
            )
            true
        }.getOrDefault(false)
        if (!sent) {
            _state.value = _state.value.copy(errorBanner = "Connection lost — call not started.")
            return
        }
        _state.value = _state.value.copy(
            activeNumber = cleaned,
            callState = CallState.DIALING,
            callDurationSec = 0,
            errorBanner = null
        )
    }

    fun hangup() {
        wsClient?.takeIf { it.isOpen }?.send(
            TrrnJson.encode(SignalingEnvelope(type = "HANGUP", deviceId = prefs.getDeviceId()))
        )
        audioEngine.stop()
        stopCallTimerAndRecord(_state.value.activeNumber, CallState.ENDED)
        _state.value = _state.value.copy(callState = CallState.IDLE)
    }

    fun toggleMute() {
        val next = !_state.value.muted
        audioEngine.setMuted(next)
        _state.value = _state.value.copy(muted = next)
    }

    fun toggleSpeaker() {
        val next = !_state.value.speakerOn
        audioEngine.setSpeakerphone(next)
        _state.value = _state.value.copy(speakerOn = next)
    }

    fun toggleAec() {
        _state.value = _state.value.copy(aecEnabled = !_state.value.aecEnabled)
    }

    private fun scheduleReconnect(ip: String, port: Int) {
        reconnectJob?.cancel()
        val attempt = _state.value.backoffAttempt
        val delayMs = BackoffCalculator.nextDelayMs(attempt)
        _state.value = _state.value.copy(
            connectionStatus = ConnectionStatus.RECONNECTING,
            statusDetail = "Reconnecting...",
            backoffAttempt = attempt + 1
        )
        reconnectJob = scope.launch {
            delay(delayMs)
            if (!manualDisconnect) {
                val savedToken = prefs.getSavedTerminalToken()
                if (!savedToken.isNullOrBlank()) {
                    val targetIp = if (isPortOpen(ip, port, 300)) ip else (probeLocalSubnetsForHost() ?: ip)
                    connectWithCredentials(targetIp, port, token = savedToken, pin = null)
                }
            }
        }
    }

    private fun startHeartbeat() {
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch {
            while (isActive) {
                delay(5000)
                wsClient?.takeIf { it.isOpen }?.send(
                    TrrnJson.encode(
                        SignalingEnvelope(
                            type = "HEARTBEAT",
                            deviceId = prefs.getDeviceId(),
                            seq = ++heartbeatSeq,
                            timestamp = System.currentTimeMillis()
                        )
                    )
                )
            }
        }
    }

    private fun startCallTimer() {
        callTimerJob?.cancel()
        callTimerJob = scope.launch {
            var secs = 0
            while (isActive) {
                delay(1000)
                secs++
                _state.value = _state.value.copy(callDurationSec = secs)
            }
        }
    }

    private fun stopCallTimerAndRecord(number: String, finalState: CallState) {
        val duration = _state.value.callDurationSec
        callTimerJob?.cancel()
        callTimerJob = null
        if (number.isNotBlank()) {
            prefs.addRecent(number, finalState, duration)
            _state.value = _state.value.copy(recents = prefs.getRecents())
        }
    }

    private fun resolveLocalIpv4Address(): String? {
        return runCatching {
            NetworkInterface.getNetworkInterfaces().toList()
                .flatMap { it.inetAddresses.toList() }
                .firstOrNull { !it.isLoopbackAddress && it is Inet4Address }
                ?.hostAddress
        }.getOrNull()
    }

    fun disconnect() {
        manualDisconnect = true
        searchJob?.cancel()
        reconnectJob?.cancel()
        heartbeatJob?.cancel()
        callTimerJob?.cancel()
        stopMdnsDiscovery()
        runCatching { networkCallback?.let { connectivityManager?.unregisterNetworkCallback(it) } }
        networkCallback = null
        audioEngine.stop()
        wsClient?.close()
    }
}
