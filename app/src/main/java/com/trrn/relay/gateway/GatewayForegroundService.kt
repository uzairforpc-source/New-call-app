package com.trrn.relay.gateway

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.database.ContentObserver
import android.media.AudioManager
import android.media.Ringtone
import android.media.RingtoneManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.provider.CallLog
import android.provider.Telephony
import android.telecom.TelecomManager
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import androidx.core.app.NotificationCompat
import com.trrn.relay.R
import com.trrn.relay.data.AppPreferences
import com.trrn.relay.data.SpeakerLeakTestMode
import com.trrn.relay.protocol.CallState
import com.trrn.relay.protocol.EmergencyGuard
import com.trrn.relay.protocol.PairingPayload
import com.trrn.relay.protocol.PinRateLimiter
import com.trrn.relay.protocol.SignalingEnvelope
import com.trrn.relay.protocol.SimSlotInfo
import com.trrn.relay.protocol.SmsMessageEntry
import com.trrn.relay.protocol.TrrnConstants
import com.trrn.relay.protocol.TrrnJson
import com.trrn.relay.protocol.UdpAudioCipher
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.java_websocket.WebSocket
import org.java_websocket.framing.Framedata
import org.java_websocket.handshake.ClientHandshake
import org.java_websocket.server.WebSocketServer
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

data class GatewayDashboardState(
    val running: Boolean = false,
    val localIp: String = "0.0.0.0",
    val deviceId: String = "",
    val pairingPin: String = "000000",
    val authToken: String = "",
    val pairingUri: String = "",
    val isBoundToActor: Boolean = false,
    val simReady: Boolean = false,
    val simCarrier: String = "No SIM",
    val simSlots: List<SimSlotInfo> = emptyList(),
    val activeSimSlot: Int = 0,
    val rootGranted: Boolean = false,
    val captureAudioOutput: Boolean = false,
    val modifyAudioRouting: Boolean = false,
    val audioHalStatus: String = "UNKNOWN",
    val audioDiagnostic: String = "",
    val mdnsAdvertising: Boolean = false,
    val connectedTerminals: Int = 0,
    val callState: CallState = CallState.IDLE,
    val activeNumber: String? = null,
    val checklist: List<SetupCheckItem> = emptyList(),
    val statusNote: String? = null,
    val activeUssdCode: String? = null,
    val activeUssdMessage: String? = null,
    val muteActualHardware: Boolean = true,
    val virtualHeadphoneEnabled: Boolean = true,
    val muteAndroidMicDuringRelay: Boolean = false,
    val virtualHeadphoneActive: Boolean = false,
    val audioRouteNote: String = "Normal phone audio",
    val speakerLeakTestMode: SpeakerLeakTestMode = SpeakerLeakTestMode.DEFAULT,
    val mutedSpeakerCount: Int = 0,
    val mutedMicCount: Int = 0,
    val speakerTestStatusNote: String = "",
    val autoNetworkRecoveryEnabled: Boolean = true,
    val lastSharedWifiSsid: String? = null,
    val sharedWifiSsids: List<String> = emptyList(),
    val hotspotSsid: String = "",
    val hotspotPassword: String = "",
    val networkStatusNote: String = "Auto Wi-Fi/Hotspot ready",
    val diagnosticsLog: List<String> = emptyList()
)

class GatewayForegroundService : Service() {
    private val binder = LocalBinder()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var prefs: AppPreferences
    private lateinit var audioBridge: GatewayAudioBridge
    private lateinit var virtualAudioRouter: VirtualAudioRouter
    private lateinit var callRecorder: CallRecorder
    private val pinRateLimiter = PinRateLimiter()

    private var wsServer: TrrnWebSocketServer? = null
    @Volatile private var udpSocket: DatagramSocket? = null
    private var udpCipher: UdpAudioCipher? = null
    private var nsdManager: NsdManager? = null
    private var registrationListener: NsdManager.RegistrationListener? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var simPollJob: Job? = null
    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var smartNetworkManager: SmartNetworkManager? = null
    @Volatile private var androidLocalCallOnly: Boolean = false
    private var dialerRestoreJob: Job? = null
    private val dialerStateEpoch = AtomicInteger(0)
    @Volatile private var lastDialerReconcileAttemptMs: Long = 0L
    private var smsObserver: ContentObserver? = null
    private var callLogObserver: ContentObserver? = null
    private var smsSyncJob: Job? = null
    private var callLogSyncJob: Job? = null
    private var incomingAckJob: Job? = null
    @Volatile private var pendingIncomingAckId: String? = null
    @Volatile private var incomingAckReceived: Boolean = false
    @Volatile private var fallbackRingtone: Ringtone? = null
    private var ussdTimeoutJob: Job? = null
    private var discoveryBeaconJob: Job? = null
    @Volatile private var activeUssdRequestId: String? = null
    private val cancelledUssdRequestIds = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var lastCallEndedAtMs: Long = 0L

    private val authenticatedClients = ConcurrentHashMap<WebSocket, String>()
    private val pendingRoles = ConcurrentHashMap<WebSocket, String>()
    private val clientRoles = ConcurrentHashMap<WebSocket, String>()
    private val clientLastSeenMs = ConcurrentHashMap<WebSocket, Long>()
    private val clientOnHotspot = ConcurrentHashMap<WebSocket, Boolean>()
    private val clientSyncJobs = ConcurrentHashMap<WebSocket, Job>()
    private val mirrorSubscribers = ConcurrentHashMap.newKeySet<WebSocket>()
    private lateinit var screenMirrorManager: ScreenMirrorManager
    private lateinit var apkUpdateManager: ApkUpdateManager
    @Volatile private var apkUploadOwner: WebSocket? = null
    private var clientWatchdogJob: Job? = null
    @Volatile private var lastTerminalUdpAddress: InetSocketAddress? = null
    private val udpSequence = AtomicInteger(0)
    private val udpTxQueue = ArrayBlockingQueue<ByteArray>(8)
    @Volatile private var udpTxRunning = false
    private var udpTxThread: Thread? = null

    @Volatile private var lastPushedSmsTimestampMs: Long = 0L
    @Volatile private var lastPushedCallLogTimestampMs: Long = 0L
    @Volatile private var pendingPostCallDeltaSync: Boolean = false
    @Volatile private var lastBroadcastDeviceState: DeviceControlSnapshot? = null

    private fun isCallBusy(): Boolean {
        val s = TelecomStateRegistry.callState.value
        return s == CallState.DIALING || s == CallState.RINGING || s == CallState.ACTIVE
    }

    private fun hasCallClientConnected(): Boolean =
        authenticatedClients.keys.any { clientRoles[it] != "messages" }

    private fun isCallStateLive(state: CallState): Boolean =
        state == CallState.DIALING || state == CallState.RINGING || state == CallState.ACTIVE

    private val _state = MutableStateFlow(GatewayDashboardState())
    val state: StateFlow<GatewayDashboardState> = _state.asStateFlow()

    private var volumeKeyReceiver: BroadcastReceiver? = null

    inner class LocalBinder : Binder() {
        fun getService(): GatewayForegroundService = this@GatewayForegroundService
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        prefs = AppPreferences(this)
        audioBridge = GatewayAudioBridge(this) { msg -> appendLog(msg) }
        virtualAudioRouter = VirtualAudioRouter(this) { msg -> appendLog(msg) }
        virtualAudioRouter.setTestMode(prefs.getSpeakerLeakTestMode())
        callRecorder = CallRecorder(this)
        screenMirrorManager = ScreenMirrorManager(this) { _state.value.authToken }
        apkUpdateManager = ApkUpdateManager(this)
        audioBridge.onDownlinkTap = { frame -> callRecorder.onDownlinkFrame(frame) }
        audioBridge.onUplinkTap = { frame -> callRecorder.onUplinkFrame(frame) }
        TelecomStateRegistry.onWaitingCallChanged = { wNum, wReqId ->
            if (hasCallClientConnected() && !androidLocalCallOnly) {
                broadcastToCallClients(
                    SignalingEnvelope(
                        type = "CALL_WAITING",
                        waitingNumber = wNum,
                        waitingRequestId = wReqId,
                        waitingSimSlot = _state.value.activeSimSlot,
                        timestamp = System.currentTimeMillis()
                    )
                )
            }
        }
        InteractiveUssdBridge.onLog = { msg -> appendLog(msg) }
        InteractiveUssdBridge.onEvent = { evt ->
            if (cancelledUssdRequestIds.contains(evt.requestId)) {
                InteractiveUssdBridge.cancelSession()
            } else {
                if (evt.state == "menu") {
                    resetUssdTimeout(evt.requestId, evt.code, evt.simSlot, 60_000L)
                    _state.value = _state.value.copy(
                        activeUssdCode = evt.code,
                        activeUssdMessage = evt.message
                    )
                } else {
                    ussdTimeoutJob?.cancel()
                    ussdTimeoutJob = null
                    if (activeUssdRequestId == evt.requestId) {
                        activeUssdRequestId = null
                    }
                    _state.value = _state.value.copy(activeUssdCode = null, activeUssdMessage = null)
                }
                appendLog("USSD ${evt.code} [${evt.state}]")
                broadcastSignaling(
                    SignalingEnvelope(
                        type = "USSD_STATE",
                        state = evt.state,
                        ussdCode = evt.code,
                        simSlot = evt.simSlot,
                        requestId = evt.requestId,
                        message = evt.message,
                        canReply = evt.canReply,
                        canCancel = evt.canCancel
                    )
                )
            }
        }
        TelecomStateRegistry.onEarlyCallAudioGuard = {
            if (hasCallClientConnected() && !androidLocalCallOnly) {
                val isIncoming = TelecomStateRegistry.callDirection.value == "in"
                engageSilentRelayAudioMode(silenceIncomingRing = isIncoming)
                if (!isIncoming || TelecomStateRegistry.callState.value == CallState.ACTIVE) {
                    ensureRelayAudioStarted()
                }
            }
        }
        TelecomStateRegistry.onAudioRouteLeakDetected = { route ->
            if (hasCallClientConnected() && !androidLocalCallOnly && prefs.isMuteActualHardwareDuringCall()) {
                virtualAudioRouter.enforceRouteGuard(
                    serviceScope,
                    muteHardware = true,
                    keepUplinkUnmuted = true,
                    muteAndroidMic = prefs.isMuteAndroidMicDuringRelay()
                )
                val label = if (route == 8) "SPEAKER" else "EARPIECE"
                appendLog("Re-locked audio silence after ROM switched route to $label.")
            }
        }
        val volReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action != "android.media.VOLUME_CHANGED_ACTION") return
                val streamType = intent.getIntExtra("android.media.EXTRA_VOLUME_STREAM_TYPE", -1)
                if (streamType == AudioManager.STREAM_RING || streamType == AudioManager.STREAM_VOICE_CALL) {
                    if (TelecomStateRegistry.callState.value == CallState.RINGING &&
                        TelecomStateRegistry.callDirection.value == "in"
                    ) {
                        silenceIncomingRinger(notifyPeer = true, source = "volume button")
                    }
                }
            }
        }
        volumeKeyReceiver = volReceiver
        runCatching {
            val filter = IntentFilter("android.media.VOLUME_CHANGED_ACTION")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(volReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(volReceiver, filter)
            }
        }
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notification = buildNotification("Ready for Actor calls")
        startForegroundSafe(notification)

        if (!_state.value.running) {
            startGateway()
        } else {
            refreshChecklist()
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        runCatching {
            val restartIntent = Intent(applicationContext, GatewayForegroundService::class.java)
            val flags = PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE
            val pi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                PendingIntent.getForegroundService(applicationContext, 47802, restartIntent, flags)
            } else {
                PendingIntent.getService(applicationContext, 47802, restartIntent, flags)
            }
            val am = getSystemService(AlarmManager::class.java)
            am?.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + 1000L, pi)
        }
    }

    private fun startForegroundSafe(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val hasMic = androidx.core.content.ContextCompat.checkSelfPermission(
                this,
                android.Manifest.permission.RECORD_AUDIO
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
            val baseType = if (hasMic) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL
            }
            val withConnectedDevice = baseType or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            val started = runCatching {
                startForeground(NOTIFICATION_ID, notification, withConnectedDevice)
            }.isSuccess || runCatching {
                startForeground(NOTIFICATION_ID, notification, baseType)
            }.isSuccess
            if (!started) {
                runCatching {
                    startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL)
                }.onFailure {
                    runCatching { startForeground(NOTIFICATION_ID, notification) }
                }
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                )
            }.onFailure {
                runCatching {
                    startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL)
                }.onFailure {
                    runCatching { startForeground(NOTIFICATION_ID, notification) }
                }
            }
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    fun refreshChecklist(forceRootRecheck: Boolean = false) {
        serviceScope.launch {
            val checks = ActualChecklistHelper.runChecks(this@GatewayForegroundService, forceRootRecheck = forceRootRecheck)
            val halReport = audioBridge.inspectCapabilities()
            val slots = SimStatusHelper.readSimSlots(this@GatewayForegroundService)
            val primary = slots.firstOrNull { it.ready } ?: slots.firstOrNull()
            _state.value = _state.value.copy(
                checklist = checks,
                simReady = slots.any { it.ready },
                simCarrier = primary?.carrier ?: "No SIM",
                simSlots = slots,
                rootGranted = checks.firstOrNull { it.id == "root" }?.ok == true,
                captureAudioOutput = halReport.hasCaptureAudioOutput,
                modifyAudioRouting = halReport.hasModifyAudioRouting,
                audioHalStatus = halReport.halStatus.name,
                audioDiagnostic = halReport.diagnosticMessage
            )
            broadcastHostStatus()
        }
    }

    fun setStatusNote(note: String?) {
        _state.value = _state.value.copy(statusNote = note)
    }

    fun setMuteActualHardware(enabled: Boolean) {
        prefs.setMuteActualHardwareDuringCall(enabled)
        _state.value = _state.value.copy(muteActualHardware = enabled)
        if (!enabled) {
            virtualAudioRouter.restore(serviceScope)
            _state.value = _state.value.copy(
                virtualHeadphoneActive = false,
                audioRouteNote = "Normal phone audio"
            )
        }
    }

    fun setVirtualHeadphoneEnabled(enabled: Boolean) {
        prefs.setVirtualHeadphoneEnabled(enabled)
        _state.value = _state.value.copy(virtualHeadphoneEnabled = enabled)
        if (!enabled && virtualAudioRouter.isVirtualPlugActive()) {
            virtualAudioRouter.restore(serviceScope)
            _state.value = _state.value.copy(
                virtualHeadphoneActive = false,
                audioRouteNote = virtualAudioRouter.lastRouteNote
            )
        }
    }

    fun getAudioDiagnosticsSummary(): String = virtualAudioRouter.getDiagnosticsSummary()

    fun buildFullAudioDiagnosticsDump(): String = virtualAudioRouter.buildFullAudioDiagnosticsDump()

    fun buildDeepAudioChipDiagnosticsReport(
        callStateLabel: String,
        inCall: Boolean,
        captureTag: String
    ): String = virtualAudioRouter.buildDeepAudioChipDiagnosticsReport(callStateLabel, inCall, captureTag)

    fun setSpeakerLeakTestMode(mode: SpeakerLeakTestMode) {
        prefs.setSpeakerLeakTestMode(mode)
        val isCallLive = TelecomStateRegistry.callState.value.let {
            it == CallState.DIALING || it == CallState.RINGING || it == CallState.ACTIVE
        }
        _state.value = _state.value.copy(
            speakerLeakTestMode = mode,
            speakerTestStatusNote = if (isCallLive) {
                "Applying ${mode.title} right now..."
            } else {
                "Saved: ${mode.title} (active on your next call)"
            }
        )
        virtualAudioRouter.applyTestModeImmediately(serviceScope, mode) {
            _state.value = _state.value.copy(
                speakerLeakTestMode = mode,
                mutedSpeakerCount = virtualAudioRouter.getMutedSpeakerCount(),
                mutedMicCount = virtualAudioRouter.getMutedMicCount(),
                audioRouteNote = virtualAudioRouter.lastRouteNote,
                speakerTestStatusNote = if (isCallLive) {
                    "Active now: ${mode.title} (${virtualAudioRouter.getMutedSpeakerCount()} spk muted)"
                } else {
                    "Ready: ${mode.title} (applies automatically on next call)"
                }
            )
        }
    }

    fun silenceIncomingRinger(notifyPeer: Boolean = true, source: String = "local") {
        if (TelecomStateRegistry.callState.value != CallState.RINGING ||
            TelecomStateRegistry.callDirection.value != "in"
        ) {
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching { getSystemService(TelecomManager::class.java)?.silenceRinger() }
        }
        cancelIncomingAckAndFallbackRing()
        virtualAudioRouter.silenceRingerNow(serviceScope)
        appendLog("Incoming call silenced via $source.")
        if (notifyPeer && hasCallClientConnected() && !androidLocalCallOnly) {
            broadcastToCallClients(
                SignalingEnvelope(
                    type = "CALL_SILENCED",
                    requestId = TelecomStateRegistry.activeRequestId.value,
                    timestamp = System.currentTimeMillis()
                )
            )
        }
    }

    fun setMuteAndroidMicDuringRelay(enabled: Boolean) {
        prefs.setMuteAndroidMicDuringRelay(enabled)
        _state.value = _state.value.copy(muteAndroidMicDuringRelay = enabled)
        if (hasCallClientConnected() && TelecomStateRegistry.callState.value == CallState.ACTIVE) {
            engageSilentRelayAudioMode(silenceIncomingRing = false)
        }
        appendLog(
            if (enabled) "Legacy OS mic mute ON (WARNING: on MediaTek/Qualcomm this can also mute your iPhone voice)."
            else "Using hardware mic-mixer isolation (keeps iPhone voice flowing while cutting Android room mic)."
        )
    }

    fun setAutoNetworkRecoveryEnabled(enabled: Boolean) {
        prefs.setAutoNetworkRecoveryEnabled(enabled)
        _state.value = _state.value.copy(
            autoNetworkRecoveryEnabled = enabled,
            networkStatusNote = if (enabled) "Simple Wi-Fi / Hotspot active" else "Auto Wi-Fi / Hotspot paused"
        )
    }

    fun saveHotspotConfig(ssid: String, password: String) {
        val cleanSsid = ssid.trim()
        val cleanPass = password.trim()
        if (cleanSsid.isNotEmpty()) {
            prefs.setHotspotSsid(cleanSsid)
        }
        prefs.setHotspotPassword(cleanPass)
        _state.value = _state.value.copy(
            hotspotSsid = prefs.getHotspotSsid(),
            hotspotPassword = prefs.getHotspotPassword(),
            statusNote = "Saved fallback Hotspot settings (${prefs.getHotspotSsid()})."
        )
        appendLog("Updated fallback Hotspot config: ${prefs.getHotspotSsid()}")
    }

    fun hangupActiveCall() {
        lastCallEndedAtMs = System.currentTimeMillis()
        TelecomStateRegistry.hangupActiveCall(this)
        appendLog("Call ended from Actual phone.")
    }

    fun dismissActiveUssd() {
        val reqId = activeUssdRequestId
        if (!reqId.isNullOrBlank()) {
            cancelledUssdRequestIds.add(reqId)
        }
        ussdTimeoutJob?.cancel()
        ussdTimeoutJob = null
        activeUssdRequestId = null
        InteractiveUssdBridge.cancelSession()
        _state.value = _state.value.copy(activeUssdCode = null, activeUssdMessage = null)
        appendLog("USSD closed on Actual phone.")
    }

    fun resetPairingAndPasscode() {
        smartNetworkManager?.stop()
        androidLocalCallOnly = false
        dialerRestoreJob?.cancel()
        authenticatedClients.keys.forEach { runCatching { it.close() } }
        authenticatedClients.clear()
        pendingRoles.clear()
        clientRoles.clear()
        clientLastSeenMs.clear()
        clientOnHotspot.clear()
        clientOnHotspot.clear()
        restoreNormalAudioMode()
        setAndroidMicMutedForConnection(false)
        TelecomStateRegistry.isActorConnected = false
        syncDefaultDialerImmediate("pairing reset")
        val (newToken, newCode) = prefs.resetGatewayBinding()
        udpCipher = UdpAudioCipher(newToken)
        val localIp = resolveLocalIpv4Address()
        val pairing = PairingPayload(
            deviceId = _state.value.deviceId,
            deviceName = Build.MODEL ?: "Actual Phone",
            ip = localIp,
            port = TrrnConstants.WS_PORT,
            token = newToken,
            pin = newCode
        )
        _state.value = _state.value.copy(
            pairingPin = newCode,
            authToken = newToken,
            pairingUri = pairing.toUriString(),
            isBoundToActor = false,
            connectedTerminals = 0,
            statusNote = "Pairing reset. Enter the new passcode on your Actor phone."
        )
        appendLog("Pairing reset; new passcode generated.")
    }

    private fun startGateway() {
        acquireLocks()
        val deviceId = prefs.getDeviceId()
        val token = prefs.getGatewayAuthToken()
        val pin = prefs.getGatewayPasscode()
        val bound = prefs.isGatewayBound()
        val localIp = resolveLocalIpv4Address()
        val slots = SimStatusHelper.readSimSlots(this)
        val primary = slots.firstOrNull { it.ready } ?: slots.firstOrNull()
        val halReport = audioBridge.inspectCapabilities()

        udpCipher = UdpAudioCipher(token)

        val pairing = PairingPayload(
            deviceId = deviceId,
            deviceName = Build.MODEL ?: "Actual Phone",
            ip = localIp,
            port = TrrnConstants.WS_PORT,
            token = token,
            pin = pin
        )

        _state.value = GatewayDashboardState(
            running = true,
            localIp = localIp,
            deviceId = deviceId,
            pairingPin = pin,
            authToken = token,
            pairingUri = pairing.toUriString(),
            isBoundToActor = bound,
            simReady = slots.any { it.ready },
            simCarrier = primary?.carrier ?: "No SIM",
            simSlots = slots,
            rootGranted = false,
            captureAudioOutput = halReport.hasCaptureAudioOutput,
            modifyAudioRouting = halReport.hasModifyAudioRouting,
            audioHalStatus = halReport.halStatus.name,
            audioDiagnostic = halReport.diagnosticMessage,
            checklist = emptyList(),
            muteActualHardware = prefs.isMuteActualHardwareDuringCall(),
            virtualHeadphoneEnabled = prefs.isVirtualHeadphoneEnabled(),
            muteAndroidMicDuringRelay = prefs.isMuteAndroidMicDuringRelay(),
            virtualHeadphoneActive = virtualAudioRouter.isVirtualPlugActive(),
            audioRouteNote = virtualAudioRouter.lastRouteNote,
            speakerLeakTestMode = prefs.getSpeakerLeakTestMode(),
            mutedSpeakerCount = virtualAudioRouter.getMutedSpeakerCount(),
            mutedMicCount = virtualAudioRouter.getMutedMicCount(),
            speakerTestStatusNote = "Ready: ${prefs.getSpeakerLeakTestMode().title}",
            autoNetworkRecoveryEnabled = prefs.isAutoNetworkRecoveryEnabled(),
            lastSharedWifiSsid = prefs.getLastSharedWifiSsid(),
            sharedWifiSsids = prefs.getSharedWifiSsids(),
            hotspotSsid = prefs.getHotspotSsid(),
            hotspotPassword = prefs.getHotspotPassword()
        )

        appendLog("Actual Phone host started on $localIp")
        startWebSocketServer()
        startUdpRelay()
        startDiscoveryBeacon()
        registerMdnsService(localIp, deviceId, primary?.carrier ?: "No SIM", halReport.halStatus.name)
        registerNetworkCallback()
        registerContentObservers()
        startSmartNetworkManager()
        observeTelecomAndSms()
        startSimSignalPolling()
        // Snapshot the real Phone app and immediately enforce default dialer to match connection state
        syncDefaultDialerImmediate("startup", refreshAfter = false)
        // Run root & permission checks asynchronously so onStartCommand never blocks the main thread
        refreshChecklist()
    }

    private fun isSocketOnHotspot(conn: WebSocket): Boolean {
        val localAddr = runCatching { conn.localSocketAddress?.address }.getOrNull()
        val remoteIp = runCatching { conn.remoteSocketAddress?.address?.hostAddress }.getOrNull().orEmpty()
        if (localAddr != null) {
            val ifaceName = runCatching { NetworkInterface.getByInetAddress(localAddr)?.name }
                .getOrNull()
                ?.lowercase()
                .orEmpty()
            if (ifaceName.startsWith("ap") ||
                ifaceName.startsWith("swlan") ||
                ifaceName.startsWith("softap") ||
                ifaceName.startsWith("wlan1") ||
                ifaceName.startsWith("rndis") ||
                ifaceName.startsWith("tether")
            ) {
                return true
            }
        }
        return remoteIp.startsWith("192.168.43.") ||
            remoteIp.startsWith("192.168.137.") ||
            remoteIp.startsWith("192.168.225.")
    }

    private fun isClientConnectedViaHotspot(): Boolean {
        return authenticatedClients.keys.any { clientOnHotspot[it] == true }
    }

    private fun startSmartNetworkManager() {
        if (smartNetworkManager == null) {
            smartNetworkManager = SmartNetworkManager(
                context = this,
                prefs = prefs,
                isActorConnected = { hasCallClientConnected() || authenticatedClients.isNotEmpty() },
                isConnectedViaHotspot = { isClientConnectedViaHotspot() },
                isInActiveCall = {
                    val s = TelecomStateRegistry.callState.value
                    s == CallState.DIALING || s == CallState.RINGING || s == CallState.ACTIVE
                },
                onStatusChanged = { note ->
                    _state.value = _state.value.copy(
                        networkStatusNote = note,
                        lastSharedWifiSsid = prefs.getLastSharedWifiSsid(),
                        sharedWifiSsids = prefs.getSharedWifiSsids()
                    )
                },
                onLog = { appendLog(it) }
            )
        }
        smartNetworkManager?.start(serviceScope)
    }

    private fun registerContentObservers() {
        val mainHandler = Handler(Looper.getMainLooper())
        smsObserver = object : ContentObserver(mainHandler) {
            override fun onChange(selfChange: Boolean) {
                if (authenticatedClients.isEmpty()) return
                if (isCallBusy()) {
                    pendingPostCallDeltaSync = true
                    return
                }
                smsSyncJob?.cancel()
                smsSyncJob = serviceScope.launch {
                    delay(1500)
                    if (authenticatedClients.isEmpty()) return@launch
                    if (isCallBusy()) {
                        pendingPostCallDeltaSync = true
                        return@launch
                    }
                    pushDeltaSms()
                }
            }
        }
        callLogObserver = object : ContentObserver(mainHandler) {
            override fun onChange(selfChange: Boolean) {
                if (!hasCallClientConnected()) return
                if (isCallBusy()) {
                    pendingPostCallDeltaSync = true
                    return
                }
                callLogSyncJob?.cancel()
                callLogSyncJob = serviceScope.launch {
                    delay(900)
                    if (!hasCallClientConnected()) return@launch
                    if (isCallBusy()) {
                        pendingPostCallDeltaSync = true
                        return@launch
                    }
                    pushDeltaCallLogs()
                }
            }
        }
        runCatching {
            smsObserver?.let { contentResolver.registerContentObserver(Telephony.Sms.CONTENT_URI, true, it) }
            callLogObserver?.let { contentResolver.registerContentObserver(CallLog.Calls.CONTENT_URI, true, it) }
        }
    }

    private fun registerNetworkCallback() {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        connectivityManager = cm
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                smartNetworkManager?.onNetworkChanged()
                serviceScope.launch {
                    delay(600)
                    val newIp = resolveLocalIpv4Address()
                    val changed = newIp != _state.value.localIp
                    if (changed) {
                        _state.value = _state.value.copy(localIp = newIp)
                        appendLog("Network changed — ready at $newIp")
                    }
                    runCatching { registrationListener?.let { nsdManager?.unregisterService(it) } }
                    registerMdnsService(
                        newIp,
                        _state.value.deviceId,
                        _state.value.simCarrier,
                        _state.value.audioHalStatus
                    )
                    if (changed) {
                        broadcastHostStatus()
                    }
                }
            }

            override fun onLost(network: Network) {
                smartNetworkManager?.onNetworkChanged()
                if (authenticatedClients.isEmpty()) {
                    // No client connected — wake Hotspot recovery immediately!
                    smartNetworkManager?.onActorDisconnected()
                    return
                }
                // Actively probe open sockets right on Wi-Fi loss; if no pong/message returns
                // within 1.8s, close the half-open TCP socket so Hotspot opens immediately
                // instead of waiting 2-5 minutes for a kernel/WebSocket timeout.
                val lostAt = System.currentTimeMillis()
                val deadNow = mutableListOf<WebSocket>()
                val probed = mutableListOf<WebSocket>()
                authenticatedClients.keys.forEach { ws ->
                    if (!ws.isOpen) {
                        deadNow.add(ws)
                    } else {
                        probed.add(ws)
                        runCatching { ws.sendPing() }
                        safeSend(
                            ws,
                            TrrnJson.encode(
                                SignalingEnvelope(
                                    type = "HEARTBEAT",
                                    deviceId = _state.value.deviceId,
                                    timestamp = lostAt
                                )
                            )
                        )
                    }
                }
                if (deadNow.isNotEmpty()) {
                    deadNow.forEach { deadWs ->
                        clientSyncJobs.remove(deadWs)?.cancel()
                        mirrorSubscribers.remove(deadWs)
                        authenticatedClients.remove(deadWs)
                        pendingRoles.remove(deadWs)
                        clientRoles.remove(deadWs)
                        clientLastSeenMs.remove(deadWs)
                        clientOnHotspot.remove(deadWs)
                        clientOnHotspot.remove(deadWs)
                        runCatching { deadWs.close() }
                    }
                    stopMirrorIfNoSubscribers()
                    handleAllClientsLostIfEmpty()
                }
                if (probed.isNotEmpty()) {
                    serviceScope.launch(Dispatchers.IO) {
                        delay(1_800L)
                        val staleAfterLoss = probed.filter { ws ->
                            authenticatedClients.containsKey(ws) &&
                                (!ws.isOpen || (clientLastSeenMs[ws] ?: 0L) < lostAt)
                        }
                        if (staleAfterLoss.isNotEmpty()) {
                            appendLog("Wi-Fi lost and iPhone stopped responding — opening Hotspot immediately.")
                            staleAfterLoss.forEach { deadWs ->
                                clientSyncJobs.remove(deadWs)?.cancel()
                                mirrorSubscribers.remove(deadWs)
                                authenticatedClients.remove(deadWs)
                                pendingRoles.remove(deadWs)
                                clientRoles.remove(deadWs)
                                clientLastSeenMs.remove(deadWs)
                                clientOnHotspot.remove(deadWs)
                                runCatching { deadWs.close() }
                            }
                            stopMirrorIfNoSubscribers()
                            handleAllClientsLostIfEmpty()
                        }
                    }
                }
            }
        }
        networkCallback = callback
        // Track Wi-Fi specifically so cellular fluctuations or local-only hotspots never trigger false disconnects
        val req = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .build()
        runCatching { cm.registerNetworkCallback(req, callback) }
    }

    private fun startSimSignalPolling() {
        simPollJob?.cancel()
        simPollJob = serviceScope.launch(Dispatchers.IO) {
            while (isActive) {
                delay(2000)
                val nextSlots = SimStatusHelper.readSimSlots(this@GatewayForegroundService)
                if (nextSlots != _state.value.simSlots) {
                    val primary = nextSlots.firstOrNull { it.ready } ?: nextSlots.firstOrNull()
                    _state.value = _state.value.copy(
                        simSlots = nextSlots,
                        simReady = nextSlots.any { it.ready },
                        simCarrier = primary?.carrier ?: "No SIM"
                    )
                    broadcastHostStatus()
                }
                // Live-sync Android toggle/battery/screen changes to iPhone app, widgets, and Control Center.
                if (authenticatedClients.isNotEmpty()) {
                    runCatching {
                        val snap = DeviceControlHelper.getState(this@GatewayForegroundService)
                        val prev = lastBroadcastDeviceState
                        if (prev == null ||
                            prev.mobileDataEnabled != snap.mobileDataEnabled ||
                            prev.dataSimSlot != snap.dataSimSlot ||
                            prev.hotspotEnabled != snap.hotspotEnabled ||
                            prev.wifiEnabled != snap.wifiEnabled ||
                            prev.bluetoothEnabled != snap.bluetoothEnabled ||
                            prev.airplaneModeEnabled != snap.airplaneModeEnabled ||
                            prev.flashlightEnabled != snap.flashlightEnabled ||
                            prev.ringerMode != snap.ringerMode ||
                            prev.batteryPercent != snap.batteryPercent ||
                            prev.batteryCharging != snap.batteryCharging ||
                            prev.screenOn != snap.screenOn
                        ) {
                            lastBroadcastDeviceState = snap
                            broadcastSignaling(buildDeviceStateEnvelope(snap, null, true))
                        }
                    }
                } else {
                    lastBroadcastDeviceState = null
                }
            }
        }
    }

    @SuppressLint("WakelockTimeout")
    private fun acquireLocks() {
        val pm = getSystemService(PowerManager::class.java)
        if (wakeLock == null) {
            wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SimpleCall::ActualHost")?.apply {
                setReferenceCounted(false)
            }
        }
        runCatching { if (wakeLock?.isHeld != true) wakeLock?.acquire() }

        val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        if (wifiLock == null) {
            val lockMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wifi?.createWifiLock(lockMode, "SimpleCall::WifiLock")?.apply {
                setReferenceCounted(false)
            }
        }
        runCatching { if (wifiLock?.isHeld != true) wifiLock?.acquire() }

        if (multicastLock == null) {
            multicastLock = wifi?.createMulticastLock("trrn_mdns_lock")?.apply {
                setReferenceCounted(true)
            }
        }
        runCatching { if (multicastLock?.isHeld != true) multicastLock?.acquire() }

        serviceScope.launch(Dispatchers.IO) {
            if (RootShell.hasRoot()) {
                val pkg = packageName
                val cmd = buildString {
                    append("dumpsys deviceidle whitelist +$pkg >/dev/null 2>&1 || true; ")
                    append("am set-standby-bucket $pkg active >/dev/null 2>&1 || true; ")
                    append("cmd appops set $pkg START_FOREGROUND allow >/dev/null 2>&1 || true; ")
                    append("cmd appops set $pkg RUN_IN_BACKGROUND allow >/dev/null 2>&1 || true; ")
                    append("cmd appops set $pkg RUN_ANY_IN_BACKGROUND allow >/dev/null 2>&1 || true; ")
                    append("cmd appops set $pkg WAKE_LOCK allow >/dev/null 2>&1 || true; ")
                    append("cmd appops set $pkg AUTO_REVOKE_PERMISSIONS_IF_UNUSED ignore >/dev/null 2>&1 || true; ")
                    append("cmd appops set $pkg SCHEDULE_EXACT_ALARM allow >/dev/null 2>&1 || true; ")
                    append("cmd appops set $pkg USE_FULL_SCREEN_INTENT allow >/dev/null 2>&1 || true; ")
                    append("settings put global setting.duraspeed.enabled 0 >/dev/null 2>&1 || true; ")
                    append("settings put global wifi_sleep_policy 2 >/dev/null 2>&1 || true; ")
                    append("settings put global cached_apps_freezer disabled >/dev/null 2>&1 || true; ")
                    append("device_config put activity_manager_native_boot use_freezer false >/dev/null 2>&1 || true; ")
                    append("if command -v iw >/dev/null 2>&1; then for iface in wlan0 wlan1 ap0; do iw dev \$iface set power_save off >/dev/null 2>&1 || true; done; fi")
                }
                RootShell.exec(cmd, timeoutMs = 8_000L)
            }
        }
    }

    private fun ensureLocksHeld() {
        runCatching { if (wakeLock?.isHeld != true) wakeLock?.acquire() }
        runCatching { if (wifiLock?.isHeld != true) wifiLock?.acquire() }
    }

    private fun pushDeltaSms(target: WebSocket? = null) {
        val since = if (lastPushedSmsTimestampMs > 0L) (lastPushedSmsTimestampMs - 5_000L).coerceAtLeast(0L) else 0L
        val entries = ContactsSmsHelper.readSmsSince(this@GatewayForegroundService, since, limit = 200)
        if (entries.isEmpty()) return
        val maxTs = entries.maxOfOrNull { it.timestamp } ?: 0L
        if (maxTs > lastPushedSmsTimestampMs) lastPushedSmsTimestampMs = maxTs
        val env = SignalingEnvelope(type = "SMS_HISTORY", messages = entries, isDelta = since > 0L)
        if (target != null) safeSend(target, TrrnJson.encode(env)) else broadcastSignaling(env)
    }

    private fun pushDeltaCallLogs(target: WebSocket? = null) {
        val since = if (lastPushedCallLogTimestampMs > 0L) (lastPushedCallLogTimestampMs - 5_000L).coerceAtLeast(0L) else 0L
        val entries = ContactsSmsHelper.readCallLogSince(this@GatewayForegroundService, since, limit = 100)
        if (entries.isEmpty()) return
        val maxTs = entries.maxOfOrNull { it.timestampMs } ?: 0L
        if (maxTs > lastPushedCallLogTimestampMs) lastPushedCallLogTimestampMs = maxTs
        val env = SignalingEnvelope(type = "CALL_LOG_DATA", callLogs = entries, isDelta = since > 0L)
        if (target != null) safeSend(target, TrrnJson.encode(env)) else broadcastToCallClients(env)
    }

    private fun startWebSocketServer() {
        val server = TrrnWebSocketServer(InetSocketAddress(TrrnConstants.WS_PORT))
        server.isReuseAddr = true
        server.isTcpNoDelay = true
        server.connectionLostTimeout = 18
        server.start()
        wsServer = server
        startClientWatchdog()
    }

    private fun startClientWatchdog() {
        clientWatchdogJob?.cancel()
        clientWatchdogJob = serviceScope.launch {
            while (isActive) {
                delay(2000L)
                ensureLocksHeld()
                val now = System.currentTimeMillis()
                if (authenticatedClients.isNotEmpty()) {
                    val inLiveCall = isCallBusy()
                    val probeIdleMs = 6_000L
                    val maxIdleMs = if (inLiveCall) 25_000L else 12_000L
                    val stale = mutableListOf<WebSocket>()
                    authenticatedClients.keys.forEach { ws ->
                        val last = clientLastSeenMs[ws] ?: 0L
                        val idleFor = now - last
                        if (!ws.isOpen || idleFor > maxIdleMs) {
                            stale.add(ws)
                        } else if (idleFor > probeIdleMs) {
                            // Actively ping quiet sockets before ever considering them disconnected
                            runCatching { ws.sendPing() }
                            safeSend(
                                ws,
                                TrrnJson.encode(
                                    SignalingEnvelope(
                                        type = "HEARTBEAT",
                                        deviceId = _state.value.deviceId,
                                        timestamp = now
                                    )
                                )
                            )
                        }
                    }
                    stale.forEach { deadWs ->
                        appendLog("Client connection timed out — closing stale socket.")
                        runCatching { deadWs.close() }
                        clientSyncJobs.remove(deadWs)?.cancel()
                        mirrorSubscribers.remove(deadWs)
                        authenticatedClients.remove(deadWs)
                        pendingRoles.remove(deadWs)
                        clientRoles.remove(deadWs)
                        clientLastSeenMs.remove(deadWs)
                        clientOnHotspot.remove(deadWs)
                    }
                    if (stale.isNotEmpty()) {
                        stopMirrorIfNoSubscribers()
                        handleAllClientsLostIfEmpty()
                    }
                }

                // Safety reconciliation: ensure Android's default Phone app always matches live connection state
                if (now - lastDialerReconcileAttemptMs > 4_000L && RootShell.hasRoot()) {
                    val shouldBeRelay = hasCallClientConnected() && !androidLocalCallOnly
                    val currentlyRelay = DefaultDialerSwitcher.isRelayDefaultDialer(this@GatewayForegroundService)
                    if (shouldBeRelay != currentlyRelay) {
                        syncDefaultDialerImmediate(
                            if (shouldBeRelay) "connected mismatch" else "disconnected mismatch"
                        )
                    }
                }
            }
        }
    }

    private fun syncDefaultDialerImmediate(reason: String, refreshAfter: Boolean = true) {
        val epoch = dialerStateEpoch.incrementAndGet()
        lastDialerReconcileAttemptMs = System.currentTimeMillis()
        dialerRestoreJob?.cancel()
        dialerRestoreJob = serviceScope.launch(Dispatchers.IO) {
            if (epoch != dialerStateEpoch.get()) return@launch
            val latestWant = hasCallClientConnected() && !androidLocalCallOnly
            val changed = if (latestWant) {
                val wasRelay = DefaultDialerSwitcher.isRelayDefaultDialer(this@GatewayForegroundService)
                val ok = DefaultDialerSwitcher.switchToRelayDialer(this@GatewayForegroundService, prefs)
                if (ok && !wasRelay) {
                    appendLog("iPhone connected ($reason) — Simple Call set as default Phone app.")
                    true
                } else {
                    false
                }
            } else {
                val wasRelay = DefaultDialerSwitcher.isRelayDefaultDialer(this@GatewayForegroundService)
                val (restored, target) = DefaultDialerSwitcher.restoreRealDialer(this@GatewayForegroundService, prefs)
                if (restored && wasRelay && !target.isNullOrBlank()) {
                    appendLog("Disconnected ($reason) — real Phone app ($target) restored immediately.")
                    true
                } else {
                    false
                }
            }
            if ((hasCallClientConnected() && !androidLocalCallOnly) != latestWant) {
                syncDefaultDialerImmediate("state changed during switch", refreshAfter = true)
                return@launch
            }
            if (changed && refreshAfter) {
                refreshChecklist()
            }
        }
    }

    private fun handleAllClientsLostIfEmpty() {
        val anyCallClientLeft = hasCallClientConnected()
        TelecomStateRegistry.isActorConnected = anyCallClientLeft
        _state.value = _state.value.copy(connectedTerminals = authenticatedClients.size)
        if (anyCallClientLeft) return

        smartNetworkManager?.onActorDisconnected()
        val liveCall = TelecomStateRegistry.callState.value
        cancelIncomingAckAndFallbackRing()
        audioBridge.stopBridge()
        udpTxQueue.clear()
        restoreNormalAudioMode()
        setAndroidMicMutedForConnection(false)

        if (isCallStateLive(liveCall)) {
            if (androidLocalCallOnly) {
                // Started on Android before iPhone connected — leave Android's own call alone
                syncDefaultDialerImmediate("android-local call running on disconnect")
                appendLog("iPhone disconnected — pre-existing Android call continues untouched.")
            } else {
                // Relayed call owned by iPhone — cut it immediately on Android too
                lastCallEndedAtMs = System.currentTimeMillis()
                TelecomStateRegistry.hangupActiveCall(this@GatewayForegroundService, force = true)
                androidLocalCallOnly = false
                syncDefaultDialerImmediate("relayed call cut on disconnect")
                appendLog("iPhone disconnected mid-call — call cut immediately on both phones.")
            }
        } else {
            androidLocalCallOnly = false
            // Restore real Phone app immediately on disconnect so Android calls ring right away
            syncDefaultDialerImmediate("iPhone disconnected")
        }
    }

    private fun startUdpTxThread() {
        if (udpTxRunning && udpTxThread?.isAlive == true) return
        udpTxRunning = true
        udpTxThread = Thread({
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
            while (udpTxRunning && !Thread.currentThread().isInterrupted) {
                val pcmFrame = try {
                    udpTxQueue.poll(25L, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    break
                } ?: continue
                val target = lastTerminalUdpAddress ?: continue
                val sock = udpSocket ?: continue
                val encrypted = udpCipher?.encryptFrame(
                    pcmFrame,
                    udpSequence.incrementAndGet(),
                    (System.currentTimeMillis() and 0x7FFFFFFFL).toInt()
                ) ?: continue
                runCatching {
                    sock.send(DatagramPacket(encrypted, encrypted.size, target))
                }
            }
        }, "SimpleCall-UdpTx").apply {
            isDaemon = true
            start()
        }
    }

    private fun startUdpRelay() {
        startUdpTxThread()
        serviceScope.launch {
            runCatching {
                val sock = DatagramSocket(TrrnConstants.UDP_PORT)
                // DSCP EF (0xB8) puts voice packets in the highest-priority Wi-Fi WMM AC_VO queue
                runCatching { sock.trafficClass = 0xB8 }
                runCatching { sock.receiveBufferSize = 262_144 }
                runCatching { sock.sendBufferSize = 262_144 }
                udpSocket = sock
                val buffer = ByteArray(2048)
                val packet = DatagramPacket(buffer, buffer.size)
                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
                while (true) {
                    sock.receive(packet)
                    // Security hardening: only accept encrypted, replay-checked frames during a live relayed call
                    if (!hasCallClientConnected() || androidLocalCallOnly || !isCallBusy()) {
                        continue
                    }
                    val decoded = udpCipher?.decryptFrame(packet.data, packet.length, enforceReplay = true) ?: continue
                    // Update target ONLY after AES-GCM authentication succeeds
                    lastTerminalUdpAddress = InetSocketAddress(packet.address, packet.port)
                    audioBridge.writeRemoteUplinkPcm(decoded.first, decoded.second)
                }
            }.onFailure { err ->
                appendLog("Voice channel stopped: ${err.message}")
            }
        }
    }

    /**
     * Periodically broadcasts a lightweight UDP presence beacon so the paired Actor iPhone
     * discovers this phone in under a second even when mDNS/Bonjour is slow on hotspots.
     */
    private fun startDiscoveryBeacon() {
        discoveryBeaconJob?.cancel()
        discoveryBeaconJob = serviceScope.launch {
            runCatching {
                DatagramSocket().use { sock ->
                    sock.broadcast = true
                    while (isActive) {
                        val preferredIp = resolveLocalIpv4Address()
                        if (preferredIp != _state.value.localIp && preferredIp != "127.0.0.1") {
                            _state.value = _state.value.copy(localIp = preferredIp)
                        }
                        // Broadcast each non-cellular interface's OWN IP so the Actor never gets a cellular rmnet IP
                        val ifaces = runCatching { NetworkInterface.getNetworkInterfaces()?.toList().orEmpty() }.getOrDefault(emptyList())
                        var sentAny = false
                        for (nif in ifaces) {
                            if (nif.isLoopback || !nif.isUp || isCellularInterface(nif.name)) continue
                            for (ia in nif.interfaceAddresses) {
                                val addr = ia.address
                                val ip = addr?.hostAddress ?: continue
                                if (addr !is Inet4Address || addr.isLoopbackAddress || ip == "127.0.0.1") continue
                                val payload = "TRRN|${_state.value.deviceId}|$ip|${TrrnConstants.WS_PORT}"
                                    .toByteArray(Charsets.UTF_8)
                                val bcast = ia.broadcast as? Inet4Address
                                if (bcast != null) {
                                    runCatching {
                                        sock.send(DatagramPacket(payload, payload.size, bcast, TrrnConstants.UDP_DISCOVERY_PORT))
                                        sentAny = true
                                    }
                                }
                                runCatching {
                                    sock.send(DatagramPacket(payload, payload.size, InetAddress.getByName("255.255.255.255"), TrrnConstants.UDP_DISCOVERY_PORT))
                                    sentAny = true
                                }
                            }
                        }
                        if (!sentAny && preferredIp != "127.0.0.1") {
                            val payload = "TRRN|${_state.value.deviceId}|$preferredIp|${TrrnConstants.WS_PORT}"
                                .toByteArray(Charsets.UTF_8)
                            runCatching {
                                sock.send(DatagramPacket(payload, payload.size, InetAddress.getByName("255.255.255.255"), TrrnConstants.UDP_DISCOVERY_PORT))
                            }
                        }
                        delay(if (authenticatedClients.isEmpty()) 1000L else 4000L)
                    }
                }
            }
        }
    }

    private fun setAndroidMicMutedForConnection(muted: Boolean) {
        runCatching {
            val am = getSystemService(AudioManager::class.java) ?: return
            if (am.isMicrophoneMute != muted) {
                am.isMicrophoneMute = muted
            }
        }
    }

    private fun engageSilentRelayAudioMode(silenceIncomingRing: Boolean = false) {
        val muteAndroid = prefs.isMuteAndroidMicDuringRelay()
        // Never force AudioManager.isMicrophoneMute=true by default: on MediaTek/Qualcomm
        // it mutes the modem TX uplink (blocking iPhone mic audio). VirtualAudioRouter
        // isolates Android's physical room mic at the hardware mixer level instead.
        setAndroidMicMutedForConnection(muteAndroid)
        virtualAudioRouter.engageSilence(
            scope = serviceScope,
            muteHardware = prefs.isMuteActualHardwareDuringCall(),
            enableVirtualHeadphone = prefs.isVirtualHeadphoneEnabled(),
            silenceIncomingRing = silenceIncomingRing,
            keepUplinkUnmuted = true,
            muteAndroidMic = muteAndroid,
            uplinkUsesVoiceStream = audioBridge.isUplinkUsingVoiceStream()
        )
        _state.value = _state.value.copy(
            virtualHeadphoneActive = virtualAudioRouter.isVirtualPlugActive(),
            audioRouteNote = virtualAudioRouter.lastRouteNote
        )
    }

    private fun restoreNormalAudioMode() {
        virtualAudioRouter.restore(serviceScope)
        setAndroidMicMutedForConnection(false)
        _state.value = _state.value.copy(
            virtualHeadphoneActive = false,
            audioRouteNote = virtualAudioRouter.lastRouteNote
        )
    }

    private fun ensureRelayAudioStarted(forceRestart: Boolean = false, preferDownlinkFirst: Boolean = true) {
        if (!forceRestart && audioBridge.isCapturing()) {
            return
        }
        udpTxQueue.clear()
        startUdpTxThread()
        val report = audioBridge.startBridge(serviceScope, preferDownlinkFirst = preferDownlinkFirst) { pcmFrame ->
            if (!udpTxQueue.offer(pcmFrame)) {
                udpTxQueue.poll()
                udpTxQueue.offer(pcmFrame)
            }
        }
        // Re-apply silence after AudioTrack/AudioRecord open in case the ROM resets call volume
        engageSilentRelayAudioMode()
        broadcastToCallClients(
            SignalingEnvelope(
                type = "AUDIO_START",
                udpPort = TrrnConstants.UDP_PORT,
                sampleRate = TrrnConstants.SAMPLE_RATE_HZ,
                channels = TrrnConstants.CHANNELS,
                frameDurationMs = TrrnConstants.FRAME_DURATION_MS,
                encrypted = true,
                codec = "opus",
                audioHalStatus = report.halStatus.name,
                audioDiagnostic = report.diagnosticMessage
            )
        )
    }

    private fun registerMdnsService(ip: String, deviceId: String, carrier: String, halStatus: String) {
        val manager = getSystemService(NsdManager::class.java) ?: return
        nsdManager = manager

        val serviceInfo = NsdServiceInfo().apply {
            serviceName = "SimpleCall-${Build.MODEL ?: deviceId}"
            serviceType = TrrnConstants.MDNS_SERVICE_TYPE
            port = TrrnConstants.WS_PORT
            setAttribute("id", deviceId)
            setAttribute("ip", ip)
            setAttribute("udp", TrrnConstants.UDP_PORT.toString())
            setAttribute("v", TrrnConstants.PROTOCOL_VERSION.toString())
            setAttribute("carrier", carrier)
            setAttribute("hal", halStatus)
        }

        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                _state.value = _state.value.copy(mdnsAdvertising = true)
            }

            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                _state.value = _state.value.copy(mdnsAdvertising = false)
            }

            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {
                _state.value = _state.value.copy(mdnsAdvertising = false)
            }

            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
        }
        registrationListener = listener
        runCatching {
            manager.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, listener)
        }
    }

    private fun observeTelecomAndSms() {
        serviceScope.launch {
            TelecomStateRegistry.callState.collect { callState ->
                val number = TelecomStateRegistry.activeNumber.value.orEmpty()
                val dir = TelecomStateRegistry.callDirection.value
                val reqId = TelecomStateRegistry.activeRequestId.value
                _state.value = _state.value.copy(callState = callState, activeNumber = number.ifBlank { null })

                // When no Phone client is connected, leave Actual phone to work completely like a normal phone
                if (!hasCallClientConnected()) {
                    if (isCallStateLive(callState)) {
                        androidLocalCallOnly = true
                    } else {
                        androidLocalCallOnly = false
                    }
                    audioBridge.stopBridge()
                    if (callState == CallState.RINGING && DefaultDialerSwitcher.isRelayDefaultDialer(this@GatewayForegroundService)) {
                        syncDefaultDialerImmediate("call arrived while disconnected")
                    }
                    return@collect
                }

                // Never hijack or forward a call that started on Android before iPhone connected (or after disconnect).
                if (androidLocalCallOnly) {
                    if (!isCallStateLive(callState)) {
                        androidLocalCallOnly = false
                        appendLog("Android-local call ended — ready to relay future calls to iPhone.")
                        syncDefaultDialerImmediate("Android-local call ended")
                        if (pendingPostCallDeltaSync) {
                            pendingPostCallDeltaSync = false
                            serviceScope.launch {
                                delay(1500)
                                if (isCallBusy() || authenticatedClients.isEmpty()) return@launch
                                if (hasCallClientConnected()) pushDeltaCallLogs()
                                pushDeltaSms()
                            }
                        }
                    }
                    return@collect
                }

                broadcastToCallClients(
                    SignalingEnvelope(
                        type = "CALL_STATE",
                        state = callState.name,
                        number = number,
                        simSlot = _state.value.activeSimSlot,
                        direction = dir,
                        requestId = reqId,
                        timestamp = System.currentTimeMillis()
                    )
                )

                if (callState == CallState.RINGING && dir == "in") {
                    // Keep Actual phone silent while forwarding incoming call to Actor
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        runCatching {
                            getSystemService(TelecomManager::class.java)?.silenceRinger()
                        }
                    }
                    engageSilentRelayAudioMode(silenceIncomingRing = true)
                    startIncomingAckWatchdog(reqId ?: "", number)
                } else {
                    cancelIncomingAckAndFallbackRing()
                }

                if (callState == CallState.DIALING) {
                    // Run fast multi-stage mixer rescan right at DIALING so ringback / early media never leaks on Android
                    virtualAudioRouter.onCallBecameActive(
                        scope = serviceScope,
                        muteHardware = prefs.isMuteActualHardwareDuringCall(),
                        enableVirtualHeadphone = prefs.isVirtualHeadphoneEnabled(),
                        keepUplinkUnmuted = true,
                        muteAndroidMic = prefs.isMuteAndroidMicDuringRelay(),
                        uplinkUsesVoiceStream = audioBridge.isUplinkUsingVoiceStream()
                    )
                    _state.value = _state.value.copy(
                        virtualHeadphoneActive = virtualAudioRouter.isVirtualPlugActive(),
                        audioRouteNote = virtualAudioRouter.lastRouteNote
                    )
                    // Stream live carrier ringback tone to iPhone as soon as Telecom enters DIALING
                    ensureRelayAudioStarted()
                    // On MediaTek MT6789, VOICE_CALL often stays silent during early ringback;
                    // automatically retry with VOICE_DOWNLINK if still silent after ~1.2s / 2.8s.
                    serviceScope.launch {
                        for (attempt in 1..2) {
                            delay(if (attempt == 1) 1200L else 1600L)
                            if (TelecomStateRegistry.callState.value != CallState.DIALING || !hasCallClientConnected() || androidLocalCallOnly) break
                            if (audioBridge.hasSilentCaptureWarning() || !audioBridge.isCapturingNonZero()) {
                                val useDownlink = (attempt == 1)
                                appendLog("Pre-call audio still silent — restarting capture (attempt $attempt, ${if (useDownlink) "VOICE_DOWNLINK" else "VOICE_CALL fallback"}).")
                                ensureRelayAudioStarted(forceRestart = true, preferDownlinkFirst = useDownlink)
                            } else {
                                break
                            }
                        }
                    }
                } else if (callState == CallState.ACTIVE) {
                    virtualAudioRouter.onCallBecameActive(
                        scope = serviceScope,
                        muteHardware = prefs.isMuteActualHardwareDuringCall(),
                        enableVirtualHeadphone = prefs.isVirtualHeadphoneEnabled(),
                        keepUplinkUnmuted = true,
                        muteAndroidMic = prefs.isMuteAndroidMicDuringRelay(),
                        uplinkUsesVoiceStream = audioBridge.isUplinkUsingVoiceStream()
                    )
                    _state.value = _state.value.copy(
                        virtualHeadphoneActive = virtualAudioRouter.isVirtualPlugActive(),
                        audioRouteNote = virtualAudioRouter.lastRouteNote
                    )
                    // Force restart if AudioRecord returned only silence during pre-call/dialing;
                    // strictly prefer VOICE_DOWNLINK so Android room mic never leaks into iPhone earpiece.
                    ensureRelayAudioStarted(
                        forceRestart = audioBridge.hasSilentCaptureWarning() || !audioBridge.isCapturing(),
                        preferDownlinkFirst = true
                    )
                    audioBridge.refreshUplinkVolume()
                } else if (callState == CallState.ENDED || callState == CallState.FAILED || callState == CallState.IDLE) {
                    if (callState == CallState.ENDED || callState == CallState.FAILED) {
                        lastCallEndedAtMs = System.currentTimeMillis()
                    }
                    audioBridge.stopBridge()
                    if (callRecorder.isRecording()) {
                        val saved = callRecorder.stop()
                        if (saved != null) {
                            appendLog("Saved call recording (${saved.durationSec}s)")
                            broadcastToCallClients(
                                SignalingEnvelope(
                                    type = "RECORDING_STATE",
                                    recording = false,
                                    recordingId = saved.id,
                                    recordings = callRecorder.listRecordings()
                                )
                            )
                        }
                    }
                    udpTxQueue.clear()
                    udpCipher?.resetReplayWindow()
                    restoreNormalAudioMode()
                    broadcastToCallClients(SignalingEnvelope(type = "AUDIO_STOP", reason = callState.name))
                    if (callState == CallState.ENDED || callState == CallState.FAILED || pendingPostCallDeltaSync) {
                        val flushPending = pendingPostCallDeltaSync
                        pendingPostCallDeltaSync = false
                        serviceScope.launch {
                            delay(1500)
                            if (isCallBusy() || authenticatedClients.isEmpty()) return@launch
                            if (hasCallClientConnected()) {
                                pushDeltaCallLogs()
                            }
                            if (flushPending) {
                                pushDeltaSms()
                            }
                        }
                    }
                }
            }
        }

        serviceScope.launch {
            SmsEventBus.events.collect { sms ->
                if (prefs.isNumberBlocked(sms.from)) {
                    appendLog("Blocked spam SMS from ${sms.from}")
                    return@collect
                }
                appendLog("Text message received from ${sms.from} on SIM ${sms.simSlot + 1}")
                if (sms.timestampMs > lastPushedSmsTimestampMs) {
                    lastPushedSmsTimestampMs = sms.timestampMs
                }
                if (authenticatedClients.isNotEmpty()) {
                    if (isCallBusy()) {
                        // Never stall live voice calls with SMS traffic; flush via delta sync after hangup
                        pendingPostCallDeltaSync = true
                    } else {
                        broadcastSignaling(
                            SignalingEnvelope(
                                type = "SMS_RECEIVED",
                                from = sms.from,
                                preview = sms.body,
                                timestamp = sms.timestampMs,
                                simSlot = sms.simSlot
                            )
                        )
                    }
                }
            }
        }
    }

    private fun resetUssdTimeout(reqId: String, code: String, simSlot: Int, timeoutMs: Long = 60_000L) {
        ussdTimeoutJob?.cancel()
        ussdTimeoutJob = serviceScope.launch {
            delay(timeoutMs)
            if (activeUssdRequestId == reqId && !cancelledUssdRequestIds.contains(reqId)) {
                activeUssdRequestId = null
                InteractiveUssdBridge.cancelSession()
                _state.value = _state.value.copy(activeUssdCode = null, activeUssdMessage = null)
                appendLog("USSD $code timed out after ${timeoutMs / 1000}s.")
                broadcastSignaling(
                    SignalingEnvelope(
                        type = "USSD_STATE",
                        state = "error",
                        ussdCode = code,
                        simSlot = simSlot,
                        requestId = reqId,
                        message = "No response from carrier after ${timeoutMs / 1000} seconds.",
                        canReply = false,
                        canCancel = false
                    )
                )
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun executeUssdRequest(rawCode: String, requestedSlot: Int, requestId: String?) {
        val code = EmergencyGuard.sanitize(rawCode)
        val simSlot = requestedSlot.coerceIn(0, 1)
        val reqId = requestId?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString()
        InteractiveUssdBridge.cancelSession()
        activeUssdRequestId = reqId
        val runningMsg = "Running $code on SIM ${simSlot + 1}..."
        _state.value = _state.value.copy(
            activeSimSlot = simSlot,
            activeUssdCode = code,
            activeUssdMessage = runningMsg
        )
        appendLog("Running USSD $code on SIM ${simSlot + 1}...")
        broadcastSignaling(
            SignalingEnvelope(
                type = "USSD_STATE",
                state = "running",
                ussdCode = code,
                simSlot = simSlot,
                requestId = reqId,
                message = runningMsg,
                canReply = false,
                canCancel = true
            )
        )

        resetUssdTimeout(reqId, code, simSlot, 35_000L)

        val baseTm = getSystemService(TelephonyManager::class.java)
        val sm = getSystemService(SubscriptionManager::class.java)
        val sub = sm?.activeSubscriptionInfoList.orEmpty().firstOrNull { it.simSlotIndex == simSlot }
        val tm = if (sub != null) baseTm?.createForSubscriptionId(sub.subscriptionId) else baseTm

        if (tm == null) {
            ussdTimeoutJob?.cancel()
            activeUssdRequestId = null
            _state.value = _state.value.copy(activeUssdCode = null, activeUssdMessage = null)
            broadcastSignaling(
                SignalingEnvelope(
                    type = "USSD_STATE",
                    state = "error",
                    ussdCode = code,
                    simSlot = simSlot,
                    requestId = reqId,
                    message = "Mobile network unavailable for USSD.",
                    canReply = false,
                    canCancel = false
                )
            )
            return
        }

        val callback = object : TelephonyManager.UssdResponseCallback() {
            override fun onReceiveUssdResponse(telephonyManager: TelephonyManager, request: String, response: CharSequence) {
                ussdTimeoutJob?.cancel()
                if (activeUssdRequestId == reqId) {
                    activeUssdRequestId = null
                    _state.value = _state.value.copy(activeUssdCode = null, activeUssdMessage = null)
                }
                if (cancelledUssdRequestIds.contains(reqId)) {
                    appendLog("Ignored late USSD $code response (already closed).")
                    return
                }
                val text = response.toString()
                appendLog("USSD $code response received.")
                broadcastSignaling(
                    SignalingEnvelope(
                        type = "USSD_STATE",
                        state = "response",
                        ussdCode = code,
                        simSlot = simSlot,
                        requestId = reqId,
                        message = text,
                        canReply = false,
                        canCancel = false
                    )
                )
            }

            override fun onReceiveUssdResponseFailed(telephonyManager: TelephonyManager, request: String, failureCode: Int) {
                if (cancelledUssdRequestIds.contains(reqId)) {
                    ussdTimeoutJob?.cancel()
                    if (activeUssdRequestId == reqId) {
                        activeUssdRequestId = null
                        _state.value = _state.value.copy(activeUssdCode = null, activeUssdMessage = null)
                    }
                    appendLog("Ignored late USSD $code error (already closed).")
                    return
                }
                // Interactive menu USSD codes (like *786#) cause Android's single-shot API to fail with USSD_RETURN_FAILURE.
                // Seamlessly fall back to the interactive USSD session bridge so menus & replies work end-to-end.
                if (failureCode != TelephonyManager.USSD_ERROR_SERVICE_UNAVAIL) {
                    appendLog("USSD $code requires interactive session (code $failureCode) — launching menu bridge...")
                    broadcastSignaling(
                        SignalingEnvelope(
                            type = "USSD_STATE",
                            state = "running",
                            ussdCode = code,
                            simSlot = simSlot,
                            requestId = reqId,
                            message = "Opening interactive carrier menu for $code...",
                            canReply = false,
                            canCancel = true
                        )
                    )
                    resetUssdTimeout(reqId, code, simSlot, 60_000L)
                    InteractiveUssdBridge.startSession(
                        context = this@GatewayForegroundService,
                        scope = serviceScope,
                        code = code,
                        simSlot = simSlot,
                        requestId = reqId
                    )
                    return
                }

                ussdTimeoutJob?.cancel()
                if (activeUssdRequestId == reqId) {
                    activeUssdRequestId = null
                    _state.value = _state.value.copy(activeUssdCode = null, activeUssdMessage = null)
                }
                val errText = "Carrier USSD service unavailable."
                appendLog("USSD $code failed: $errText")
                broadcastSignaling(
                    SignalingEnvelope(
                        type = "USSD_STATE",
                        state = "error",
                        ussdCode = code,
                        simSlot = simSlot,
                        requestId = reqId,
                        message = errText,
                        canReply = false,
                        canCancel = false
                    )
                )
            }
        }

        runCatching {
            tm.sendUssdRequest(code, callback, Handler(Looper.getMainLooper()))
        }.onFailure { err ->
            appendLog("sendUssdRequest threw (${err.message}) — trying interactive menu bridge for $code...")
            resetUssdTimeout(reqId, code, simSlot, 60_000L)
            InteractiveUssdBridge.startSession(
                context = this@GatewayForegroundService,
                scope = serviceScope,
                code = code,
                simSlot = simSlot,
                requestId = reqId
            )
        }
    }

    @SuppressLint("MissingPermission")
    private fun placeCellularCall(rawNumber: String, requestedSlot: Int, requestId: String?) {
        val cleaned = EmergencyGuard.sanitize(rawNumber)
        if (EmergencyGuard.isUssdCode(cleaned)) {
            executeUssdRequest(cleaned, requestedSlot, requestId)
            return
        }
        val currentCall = TelecomStateRegistry.callState.value
        if (currentCall == CallState.ACTIVE || currentCall == CallState.DIALING) {
            appendLog("Ignored duplicate dial request for $cleaned while a call is already active.")
            return
        }
        if (System.currentTimeMillis() - lastCallEndedAtMs < 1500L) {
            appendLog("Ignored accidental re-dial for $cleaned right after hangup.")
            return
        }
        if (EmergencyGuard.isEmergencyNumber(cleaned)) {
            appendLog("Blocked emergency number ($cleaned). Use normal phone dialer for emergencies.")
            broadcastSignaling(
                SignalingEnvelope(
                    type = "ERROR",
                    code = "EMERGENCY_NUMBER_BLOCKED",
                    requestId = requestId,
                    message = "Emergency numbers must be dialed directly from the phone."
                )
            )
            TelecomStateRegistry.forceState(CallState.FAILED, cleaned)
            return
        }

        val simSlot = requestedSlot.coerceIn(0, 1)
        _state.value = _state.value.copy(activeSimSlot = simSlot)

        val telecom = getSystemService(TelecomManager::class.java)
        if (telecom == null) {
            appendLog("Could not start call: phone service unavailable.")
            TelecomStateRegistry.forceState(CallState.FAILED, cleaned)
            return
        }
        val extras = Bundle().apply {
            putBoolean(TelecomManager.EXTRA_START_CALL_WITH_SPEAKERPHONE, false)
            SimStatusHelper.resolvePhoneAccountForSlot(this@GatewayForegroundService, simSlot)?.let { handle ->
                putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, handle)
            }
        }

        runCatching {
            // Silence Actual phone hardware earpiece/mic and engage virtual headphone BEFORE dialing
            // so pre-call carrier voice replies / ads / ringback stay muted on Actual phone.
            // Start AudioRecord inside observeTelecomAndSms once Telecom actually enters DIALING
            // (starting VOICE_CALL capture before a call exists produces silent zero frames).
            engageSilentRelayAudioMode(silenceIncomingRing = false)
            TelecomStateRegistry.prepareOutgoingCall(cleaned, requestId)
            telecom.placeCall(Uri.fromParts("tel", cleaned, null), extras)
            appendLog("Calling $cleaned silently in background via SIM ${simSlot + 1}")
        }.onFailure { err ->
            audioBridge.stopBridge()
            restoreNormalAudioMode()
            appendLog("Could not start call: ${err.message}")
            TelecomStateRegistry.forceState(CallState.FAILED, cleaned)
        }
    }

    private fun buildHostStatusEnvelope(): SignalingEnvelope {
        val s = _state.value
        val (vName, vCode) = apkUpdateManager.getCurrentAppVersion()
        return SignalingEnvelope(
            type = "HOST_STATUS",
            deviceId = s.deviceId,
            deviceName = Build.MODEL ?: "Actual Phone",
            appVersionName = vName,
            appVersionCode = vCode,
            simReady = s.simReady,
            simCarrier = s.simCarrier,
            simSlots = s.simSlots,
            activeSimSlot = s.activeSimSlot,
            rootGranted = s.rootGranted,
            captureAudioOutput = s.captureAudioOutput,
            modifyAudioRouting = s.modifyAudioRouting,
            audioHalStatus = s.audioHalStatus,
            audioDiagnostic = s.audioDiagnostic,
            localIp = s.localIp,
            knownAddresses = resolveAllLocalIpv4Addresses(),
            connectedTerminals = s.connectedTerminals,
            state = s.callState.name,
            activeNumber = s.activeNumber
        )
    }

    private fun broadcastHostStatus() {
        if (authenticatedClients.isEmpty()) return
        broadcastSignaling(buildHostStatusEnvelope())
    }

    private fun isCellularInterface(rawName: String?): Boolean {
        val name = rawName?.lowercase().orEmpty()
        return name.startsWith("rmnet") ||
            name.startsWith("ccmni") ||
            name.startsWith("pdp") ||
            name.startsWith("v4-rmnet") ||
            name.startsWith("seth_w") ||
            name.startsWith("clat") ||
            name.startsWith("dummy")
    }

    private fun interfacePriority(rawName: String?, ip: String): Int {
        val name = rawName?.lowercase().orEmpty()
        return when {
            name.startsWith("wlan") || name.startsWith("swlan") || name.startsWith("ap") || name.startsWith("softap") -> 0
            ip.startsWith("192.168.") -> 1
            ip.startsWith("100.") || name.startsWith("tun") || name.startsWith("wg") || name.startsWith("tailscale") -> 2
            name.startsWith("eth") || name.startsWith("bridge") -> 3
            ip.startsWith("172.") || ip.startsWith("10.") -> 4
            else -> 5
        }
    }

    private fun resolveAllLocalIpv4Addresses(): List<String> {
        return runCatching {
            val ranked = mutableListOf<Pair<Int, String>>()
            val seen = linkedSetOf<String>()
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                .filter { !it.isLoopback && it.isUp && !isCellularInterface(it.name) }
                .forEach { nif ->
                    nif.inetAddresses.toList().forEach { addr ->
                        val ip = addr.hostAddress
                        if (!addr.isLoopbackAddress && addr is Inet4Address && !ip.isNullOrBlank() && ip != "127.0.0.1" && seen.add(ip)) {
                            ranked.add(interfacePriority(nif.name, ip) to ip)
                        }
                    }
                }
            ranked.sortedBy { it.first }.map { it.second }
        }.getOrDefault(emptyList())
    }

    private fun resolveLocalIpv4Address(): String {
        return resolveAllLocalIpv4Addresses().firstOrNull() ?: "127.0.0.1"
    }

    private fun safeSend(conn: WebSocket, payload: String) {
        if (conn.isOpen) {
            runCatching { conn.send(payload) }
        }
    }

    private fun broadcastSignaling(envelope: SignalingEnvelope) {
        val payload = TrrnJson.encode(envelope)
        authenticatedClients.keys.forEach { ws ->
            safeSend(ws, payload)
        }
    }

    private fun broadcastToCallClients(envelope: SignalingEnvelope) {
        val payload = TrrnJson.encode(envelope)
        authenticatedClients.keys.forEach { ws ->
            if (clientRoles[ws] != "messages") {
                safeSend(ws, payload)
            }
        }
    }

    private fun appendLog(entry: String) {
        val updated = (listOf(entry) + _state.value.diagnosticsLog).take(40)
        _state.value = _state.value.copy(diagnosticsLog = updated)
    }

    private fun startIncomingAckWatchdog(requestId: String, number: String) {
        cancelIncomingAckAndFallbackRing()
        pendingIncomingAckId = requestId
        incomingAckReceived = false
        incomingAckJob = serviceScope.launch {
            delay(2200L)
            if (!incomingAckReceived &&
                TelecomStateRegistry.callState.value == CallState.RINGING &&
                (requestId.isEmpty() || TelecomStateRegistry.activeRequestId.value == requestId)
            ) {
                appendLog("No response from Actor phone within 2s — ringing normally on this phone.")
                triggerLocalFallbackRing(number)
            }
        }
    }

    private fun handleIncomingAck(requestId: String?) {
        val matches = pendingIncomingAckId.isNullOrEmpty() || requestId.isNullOrEmpty() || requestId == pendingIncomingAckId
        if (matches) {
            incomingAckReceived = true
            cancelIncomingAckAndFallbackRing()
            appendLog("Actor phone acknowledged incoming call.")
        }
    }

    private fun triggerLocalFallbackRing(number: String) {
        runCatching {
            val nm = getSystemService(NotificationManager::class.java)
            val display = number.ifBlank { "Incoming Call" }
            val openIntent = Intent(this, NormalCallActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            val pi = PendingIntent.getActivity(
                this,
                0,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notif = NotificationCompat.Builder(this, FALLBACK_CHANNEL_ID)
                .setContentTitle("Incoming Call (Actor Unreachable)")
                .setContentText(display)
                .setSmallIcon(android.R.drawable.sym_call_incoming)
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            nm?.notify(FALLBACK_NOTIFICATION_ID, notif)
        }
        runCatching {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            val ringtone = RingtoneManager.getRingtone(this, uri)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                ringtone?.isLooping = true
            }
            fallbackRingtone = ringtone
            ringtone?.play()
        }
    }

    private fun cancelIncomingAckAndFallbackRing() {
        incomingAckJob?.cancel()
        incomingAckJob = null
        pendingIncomingAckId = null
        runCatching { fallbackRingtone?.stop() }
        fallbackRingtone = null
        runCatching {
            getSystemService(NotificationManager::class.java)?.cancel(FALLBACK_NOTIFICATION_ID)
        }
    }

    private fun createNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.gateway_channel_name),
            NotificationManager.IMPORTANCE_LOW
        )
        nm.createNotificationChannel(channel)

        val fallbackChannel = NotificationChannel(
            FALLBACK_CHANNEL_ID,
            "Incoming Call Safety Fallback",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Rings this phone normally if your Actor iPhone does not acknowledge an incoming call within 2 seconds."
        }
        nm.createNotificationChannel(fallbackChannel)
    }

    private fun buildNotification(text: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Simple Call — Actual Phone")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_phone_call)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        runCatching { volumeKeyReceiver?.let { unregisterReceiver(it) } }
        volumeKeyReceiver = null
        TelecomStateRegistry.onEarlyCallAudioGuard = null
        TelecomStateRegistry.isActorConnected = false
        setAndroidMicMutedForConnection(false)
        androidLocalCallOnly = false
        ussdTimeoutJob?.cancel()
        InteractiveUssdBridge.cancelSession()
        InteractiveUssdBridge.onEvent = null
        InteractiveUssdBridge.onLog = null
        discoveryBeaconJob?.cancel()
        dialerRestoreJob?.cancel()
        clientWatchdogJob?.cancel()
        clientSyncJobs.values.forEach { it.cancel() }
        clientSyncJobs.clear()
        simPollJob?.cancel()
        smsSyncJob?.cancel()
        callLogSyncJob?.cancel()
        cancelIncomingAckAndFallbackRing()
        smartNetworkManager?.stop()
        runCatching {
            if (DefaultDialerSwitcher.isRelayDefaultDialer(this)) {
                DefaultDialerSwitcher.restoreRealDialer(this, prefs)
            }
        }
        runCatching { smsObserver?.let { contentResolver.unregisterContentObserver(it) } }
        runCatching { callLogObserver?.let { contentResolver.unregisterContentObserver(it) } }
        audioBridge.stopBridge()
        mirrorSubscribers.clear()
        runCatching { screenMirrorManager.shutdown() }
        runCatching { apkUpdateManager.cancel() }
        apkUploadOwner = null
        udpTxRunning = false
        udpTxThread?.interrupt()
        udpTxThread = null
        udpTxQueue.clear()
        restoreNormalAudioMode()
        runCatching { wsServer?.stop(500) }
        runCatching { udpSocket?.close() }
        runCatching { registrationListener?.let { nsdManager?.unregisterService(it) } }
        runCatching { networkCallback?.let { connectivityManager?.unregisterNetworkCallback(it) } }
        runCatching { if (multicastLock?.isHeld == true) multicastLock?.release() }
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        serviceScope.cancel()
        super.onDestroy()
    }

    inner class TrrnWebSocketServer(address: InetSocketAddress) : WebSocketServer(address) {
        override fun onOpen(conn: WebSocket, handshake: ClientHandshake) {
            safeSend(
                conn,
                TrrnJson.encode(
                    SignalingEnvelope(
                        type = "HELLO",
                        deviceId = _state.value.deviceId,
                        deviceName = Build.MODEL ?: "Actual Phone",
                        role = "gateway",
                        timestamp = System.currentTimeMillis()
                    )
                )
            )
        }

        override fun onWebsocketPong(conn: WebSocket, f: Framedata) {
            super.onWebsocketPong(conn, f)
            clientLastSeenMs[conn] = System.currentTimeMillis()
        }

        override fun onMessage(conn: WebSocket, blob: ByteBuffer) {
            clientLastSeenMs[conn] = System.currentTimeMillis()
            if (!authenticatedClients.containsKey(conn)) return
            if (apkUploadOwner !== conn) return
            val len = blob.remaining()
            if (len < 8) return
            val bytes = ByteArray(len)
            blob.get(bytes)
            // Binary upload header: "TA" (0x54, 0x41), version 1, reserved 0, chunkIndex (4B BE)
            if (bytes[0] != 0x54.toByte() || bytes[1] != 0x41.toByte() || bytes[2] != 1.toByte()) {
                return
            }
            val chunkIndex = ((bytes[4].toInt() and 0xFF) shl 24) or
                ((bytes[5].toInt() and 0xFF) shl 16) or
                ((bytes[6].toInt() and 0xFF) shl 8) or
                (bytes[7].toInt() and 0xFF)
            val result = apkUpdateManager.appendChunk(chunkIndex, bytes, 8, bytes.size - 8)
            result.onSuccess { (received, total) ->
                if (chunkIndex % 4 == 0 || received >= total) {
                    val progress = if (total > 0L) received.toDouble() / total.toDouble() else 1.0
                    safeSend(
                        conn,
                        TrrnJson.encode(
                            SignalingEnvelope(
                                type = "APK_INSTALL_STATUS",
                                success = true,
                                apkProgress = progress,
                                message = "Receiving APK (${(progress * 100).toInt().coerceIn(0, 100)}%)..."
                            )
                        )
                    )
                }
            }.onFailure { err ->
                apkUploadOwner = null
                safeSend(
                    conn,
                    TrrnJson.encode(
                        SignalingEnvelope(
                            type = "APK_INSTALL_STATUS",
                            success = false,
                            message = err.message ?: "APK upload chunk failed."
                        )
                    )
                )
            }
        }

        override fun onMessage(conn: WebSocket, message: String) {
            clientLastSeenMs[conn] = System.currentTimeMillis()
            val env = runCatching { TrrnJson.decode(message) }.getOrNull() ?: return
            when (env.type) {
                "HELLO" -> {
                    env.role?.takeIf { it.isNotBlank() }?.let { pendingRoles[conn] = it }
                }
                "AUTH" -> {
                    val clientIp = conn.remoteSocketAddress?.address?.hostAddress ?: "unknown"
                    val lockoutMs = pinRateLimiter.remainingLockoutMs(clientIp)
                    if (lockoutMs > 0L) {
                        val secs = ((lockoutMs + 999L) / 1000L).coerceAtLeast(1L)
                        safeSend(
                            conn,
                            TrrnJson.encode(
                                SignalingEnvelope(
                                    type = "AUTH_ERROR",
                                    code = "RATE_LIMITED",
                                    message = "Too many wrong passcodes. Try again in ${secs}s."
                                )
                            )
                        )
                        return
                    }
                    val tokenBytes = env.token?.toByteArray(Charsets.UTF_8)
                    val expectedTokenBytes = _state.value.authToken.toByteArray(Charsets.UTF_8)
                    val validToken = tokenBytes != null && MessageDigest.isEqual(tokenBytes, expectedTokenBytes)
                    val pinBytes = env.pin?.toByteArray(Charsets.UTF_8)
                    val expectedPinBytes = _state.value.pairingPin.toByteArray(Charsets.UTF_8)
                    val validPin = pinBytes != null && MessageDigest.isEqual(pinBytes, expectedPinBytes)
                    if (validToken || validPin) {
                        pinRateLimiter.recordSuccess(clientIp)
                        val clientId = env.deviceId ?: "Actor Phone"
                        val role = env.role?.takeIf { it.isNotBlank() } ?: pendingRoles.remove(conn) ?: "terminal"
                        val isMessagesOnly = role == "messages"
                        // Evict any superseded/zombie socket for the same (deviceId, role) so
                        // Android never falsely reports "connected" while holding a dead connection.
                        val replacedSockets = authenticatedClients.entries
                            .filter { (other, otherId) -> other !== conn && otherId == clientId && clientRoles[other] == role }
                            .map { it.key }
                        replacedSockets.forEach { oldWs ->
                            clientSyncJobs.remove(oldWs)?.cancel()
                            authenticatedClients.remove(oldWs)
                            pendingRoles.remove(oldWs)
                            clientRoles.remove(oldWs)
                            clientLastSeenMs.remove(oldWs)
                            clientOnHotspot.remove(oldWs)
                            runCatching { oldWs.close(1000, "replaced") }
                        }
                        clientRoles[conn] = role
                        authenticatedClients[conn] = clientId
                        clientLastSeenMs[conn] = System.currentTimeMillis()
                        clientOnHotspot[conn] = isSocketOnHotspot(conn)
                        smartNetworkManager?.onNetworkChanged()
                        if (!isMessagesOnly) {
                            val liveCallAtAuth = TelecomStateRegistry.callState.value
                            if (isCallStateLive(liveCallAtAuth)) {
                                // Call was already ringing or active on Android before iPhone connected — never pass it to iPhone.
                                androidLocalCallOnly = true
                                TelecomStateRegistry.isActorConnected = true
                                setAndroidMicMutedForConnection(false)
                                appendLog("iPhone connected during an active Android call — keeping that call on Android only until ended.")
                            } else {
                                androidLocalCallOnly = false
                                TelecomStateRegistry.isActorConnected = true
                                // Clear any stale OS mic mute so iPhone mic uplink is never blocked on MediaTek/Qualcomm.
                                setAndroidMicMutedForConnection(prefs.isMuteAndroidMicDuringRelay())
                                syncDefaultDialerImmediate("AUTH", refreshAfter = replacedSockets.isEmpty())
                            }
                        }
                        prefs.setGatewayBound(true)
                        if (clientOnHotspot[conn] != true) {
                            val connectedSsid = smartNetworkManager?.readCurrentWifiSsid()
                            if (!connectedSsid.isNullOrBlank()) {
                                prefs.rememberSharedWifiSsid(connectedSsid)
                            }
                        }
                        // Pre-seed UDP target only from Phone/call clients so Messages never hijacks call audio
                        if (!isMessagesOnly) {
                            runCatching {
                                conn.remoteSocketAddress?.address?.let { peerAddr ->
                                    lastTerminalUdpAddress = InetSocketAddress(peerAddr, TrrnConstants.UDP_PORT)
                                }
                            }
                        }
                        _state.value = _state.value.copy(
                            isBoundToActor = true,
                            connectedTerminals = authenticatedClients.size,
                            localIp = resolveLocalIpv4Address(),
                            lastSharedWifiSsid = prefs.getLastSharedWifiSsid(),
                            sharedWifiSsids = prefs.getSharedWifiSsids()
                        )
                        if (replacedSockets.isEmpty()) {
                            appendLog(if (isMessagesOnly) "Messages app connected" else "Actor phone connected")
                        } else {
                            appendLog("Actor phone reconnected cleanly")
                        }
                        val (hsSsid, hsPass) = smartNetworkManager?.getEffectiveHotspotCredentials()
                            ?: (prefs.getHotspotSsid() to prefs.getHotspotPassword())
                        safeSend(
                            conn,
                            TrrnJson.encode(
                                SignalingEnvelope(
                                    type = "AUTH_OK",
                                    deviceId = _state.value.deviceId,
                                    sessionToken = _state.value.authToken,
                                    udpPort = TrrnConstants.UDP_PORT,
                                    codec = "opus",
                                    securityHardened = true,
                                    blockedNumbers = prefs.getBlockedNumbers(),
                                    hotspotSsid = hsSsid,
                                    hotspotPassword = hsPass,
                                    mirrorPort = TrrnConstants.SCREEN_MIRROR_PORT
                                )
                            )
                        )
                        safeSend(conn, TrrnJson.encode(buildHostStatusEnvelope()))
                        if (!isMessagesOnly) {
                            // Always report IDLE on connect when Android owns a local call; never hijack an existing call.
                            safeSend(
                                conn,
                                TrrnJson.encode(
                                    SignalingEnvelope(
                                        type = "CALL_STATE",
                                        state = CallState.IDLE.name,
                                        number = "",
                                        simSlot = _state.value.activeSimSlot,
                                        direction = "out",
                                        timestamp = System.currentTimeMillis()
                                    )
                                )
                            )
                        }
                        clientSyncJobs.remove(conn)?.cancel()
                        // Do NOT blast 400 old SMS / 500 call logs on every connect!
                        // The iPhone requests only deltas via SYNC_SMS / SYNC_CALL_LOG with sinceTimestamp.
                    } else {
                        val lockMs = pinRateLimiter.recordFailure(clientIp)
                        appendLog(
                            if (lockMs > 0L) "Rate-limited repeated wrong passcode attempts from $clientIp"
                            else "Wrong passcode entered on Actor phone"
                        )
                        safeSend(
                            conn,
                            TrrnJson.encode(
                                SignalingEnvelope(
                                    type = "AUTH_ERROR",
                                    code = if (lockMs > 0L) "RATE_LIMITED" else "INVALID_CREDENTIALS",
                                    message = if (lockMs > 0L) {
                                        "Too many wrong passcodes. Locked for ${(lockMs / 1000L).coerceAtLeast(1L)}s."
                                    } else {
                                        "Wrong passcode. Check the 6-digit passcode on your Actual phone."
                                    }
                                )
                            )
                        )
                    }
                }
                "DIAL" -> {
                    if (!authenticatedClients.containsKey(conn)) {
                        safeSend(conn, TrrnJson.encode(SignalingEnvelope(type = "ERROR", code = "UNAUTHORIZED", message = "Phones are not paired yet.")))
                        return
                    }
                    if (androidLocalCallOnly && isCallStateLive(TelecomStateRegistry.callState.value)) {
                        safeSend(
                            conn,
                            TrrnJson.encode(
                                SignalingEnvelope(
                                    type = "CALL_STATE",
                                    state = CallState.FAILED.name,
                                    number = env.number.orEmpty(),
                                    simSlot = env.simSlot ?: 0,
                                    requestId = env.requestId,
                                    reason = "android_call_active",
                                    timestamp = System.currentTimeMillis()
                                )
                            )
                        )
                        safeSend(
                            conn,
                            TrrnJson.encode(
                                SignalingEnvelope(
                                    type = "ERROR",
                                    code = "CALL_BUSY_ANDROID",
                                    message = "A call is already running on Android. End it on Android first."
                                )
                            )
                        )
                        return
                    }
                    // Offload Telecom & audio silencing so the WebSocket reader thread never stalls
                    val num = env.number.orEmpty()
                    val slot = env.simSlot ?: 0
                    val reqId = env.requestId
                    serviceScope.launch(Dispatchers.Default) {
                        placeCellularCall(num, slot, reqId)
                    }
                }
                "USSD_REQUEST" -> {
                    if (!authenticatedClients.containsKey(conn)) return
                    val code = env.ussdCode ?: env.number.orEmpty()
                    val slot = env.simSlot ?: 0
                    val reqId = env.requestId
                    serviceScope.launch(Dispatchers.Default) {
                        executeUssdRequest(code, slot, reqId)
                    }
                }
                "USSD_REPLY" -> {
                    if (!authenticatedClients.containsKey(conn)) return
                    val replyText = env.message.orEmpty().trim()
                    val reqId = env.requestId ?: activeUssdRequestId
                    val code = env.ussdCode ?: _state.value.activeUssdCode.orEmpty()
                    val slot = env.simSlot ?: _state.value.activeSimSlot
                    if (replyText.isEmpty() || reqId.isNullOrBlank()) return
                    serviceScope.launch(Dispatchers.Main) {
                        val sent = InteractiveUssdBridge.sendReply(replyText)
                        if (sent) {
                            resetUssdTimeout(reqId, code, slot, 60_000L)
                            broadcastSignaling(
                                SignalingEnvelope(
                                    type = "USSD_STATE",
                                    state = "running",
                                    ussdCode = code,
                                    simSlot = slot,
                                    requestId = reqId,
                                    message = "Sending reply \"$replyText\"...",
                                    canReply = false,
                                    canCancel = true
                                )
                            )
                            appendLog("USSD reply sent for $code.")
                        } else {
                            ussdTimeoutJob?.cancel()
                            activeUssdRequestId = null
                            _state.value = _state.value.copy(activeUssdCode = null, activeUssdMessage = null)
                            broadcastSignaling(
                                SignalingEnvelope(
                                    type = "USSD_STATE",
                                    state = "error",
                                    ussdCode = code,
                                    simSlot = slot,
                                    requestId = reqId,
                                    message = "Carrier menu closed or unavailable. Dial $code again.",
                                    canReply = false,
                                    canCancel = false
                                )
                            )
                        }
                    }
                }
                "USSD_CANCEL" -> {
                    if (!authenticatedClients.containsKey(conn)) return
                    val cancelId = env.requestId
                    if (!cancelId.isNullOrBlank()) {
                        cancelledUssdRequestIds.add(cancelId)
                    }
                    if (cancelId.isNullOrBlank() || cancelId == activeUssdRequestId) {
                        ussdTimeoutJob?.cancel()
                        ussdTimeoutJob = null
                        activeUssdRequestId = null
                        InteractiveUssdBridge.cancelSession()
                        _state.value = _state.value.copy(activeUssdCode = null, activeUssdMessage = null)
                    }
                    appendLog("USSD session cancelled from Actor phone.")
                }
                "INCOMING_ACK" -> {
                    if (!authenticatedClients.containsKey(conn)) return
                    handleIncomingAck(env.requestId)
                }
                "ANSWER" -> {
                    if (!authenticatedClients.containsKey(conn) || androidLocalCallOnly) return
                    cancelIncomingAckAndFallbackRing()
                    serviceScope.launch(Dispatchers.Default) {
                        TelecomStateRegistry.answerIncomingCall()
                    }
                    appendLog("Incoming call answered from Actor phone.")
                }
                "REJECT" -> {
                    if (!authenticatedClients.containsKey(conn) || androidLocalCallOnly) return
                    cancelIncomingAckAndFallbackRing()
                    lastCallEndedAtMs = System.currentTimeMillis()
                    val reqId = env.requestId
                    serviceScope.launch(Dispatchers.Default) {
                        TelecomStateRegistry.rejectIncomingCall(this@GatewayForegroundService)
                    }
                    broadcastSignaling(
                        SignalingEnvelope(
                            type = "CALL_STATE",
                            state = CallState.ENDED.name,
                            number = TelecomStateRegistry.activeNumber.value.orEmpty(),
                            simSlot = _state.value.activeSimSlot,
                            direction = TelecomStateRegistry.callDirection.value,
                            requestId = reqId,
                            timestamp = System.currentTimeMillis()
                        )
                    )
                    appendLog("Incoming call declined from Actor phone.")
                }
                "HANGUP" -> {
                    if (!authenticatedClients.containsKey(conn) || androidLocalCallOnly) return
                    lastCallEndedAtMs = System.currentTimeMillis()
                    val reqId = env.requestId
                    serviceScope.launch(Dispatchers.Default) {
                        TelecomStateRegistry.hangupActiveCall(this@GatewayForegroundService, force = true)
                    }
                    broadcastSignaling(
                        SignalingEnvelope(
                            type = "CALL_STATE",
                            state = CallState.ENDED.name,
                            number = TelecomStateRegistry.activeNumber.value.orEmpty(),
                            simSlot = _state.value.activeSimSlot,
                            direction = TelecomStateRegistry.callDirection.value,
                            requestId = reqId,
                            timestamp = System.currentTimeMillis()
                        )
                    )
                    appendLog("Call ended from Actor phone.")
                }
                "SYNC_CONTACTS" -> {
                    if (!authenticatedClients.containsKey(conn)) return
                    if (isCallBusy()) return
                    serviceScope.launch {
                        val contacts = ContactsSmsHelper.readContacts(this@GatewayForegroundService)
                        safeSend(conn, TrrnJson.encode(SignalingEnvelope(type = "CONTACTS_DATA", contacts = contacts)))
                    }
                }
                "SYNC_SMS" -> {
                    if (!authenticatedClients.containsKey(conn)) return
                    if (isCallBusy()) {
                        pendingPostCallDeltaSync = true
                        return
                    }
                    val since = (env.sinceTimestamp ?: 0L).coerceAtLeast(0L)
                    serviceScope.launch {
                        val history = ContactsSmsHelper.readSmsSince(this@GatewayForegroundService, since, limit = if (since > 0L) 200 else 400)
                        val maxTs = history.maxOfOrNull { it.timestamp } ?: 0L
                        if (maxTs > lastPushedSmsTimestampMs) lastPushedSmsTimestampMs = maxTs
                        safeSend(
                            conn,
                            TrrnJson.encode(
                                SignalingEnvelope(
                                    type = "SMS_HISTORY",
                                    messages = history,
                                    isDelta = since > 0L
                                )
                            )
                        )
                    }
                }
                "SYNC_CALL_LOG" -> {
                    if (!authenticatedClients.containsKey(conn)) return
                    if (isCallBusy()) {
                        pendingPostCallDeltaSync = true
                        return
                    }
                    val since = (env.sinceTimestamp ?: 0L).coerceAtLeast(0L)
                    serviceScope.launch {
                        val logs = ContactsSmsHelper.readCallLogSince(this@GatewayForegroundService, since, limit = if (since > 0L) 100 else 300)
                        val maxTs = logs.maxOfOrNull { it.timestampMs } ?: 0L
                        if (maxTs > lastPushedCallLogTimestampMs) lastPushedCallLogTimestampMs = maxTs
                        safeSend(
                            conn,
                            TrrnJson.encode(
                                SignalingEnvelope(
                                    type = "CALL_LOG_DATA",
                                    callLogs = logs,
                                    isDelta = since > 0L
                                )
                            )
                        )
                    }
                }
                "SEND_SMS" -> {
                    if (!authenticatedClients.containsKey(conn)) return
                    val to = env.to.orEmpty()
                    val body = env.body.orEmpty()
                    val slot = (env.simSlot ?: 0).coerceIn(0, 1)
                    val reqId = env.requestId ?: UUID.randomUUID().toString()
                    if (to.isBlank() || body.isBlank()) return
                    serviceScope.launch {
                        val (ok, err) = ContactsSmsHelper.sendSms(
                            context = this@GatewayForegroundService,
                            to = to,
                            body = body,
                            simSlot = slot,
                            requestId = reqId,
                            onStatusUpdate = { updatedReqId, deliveryStatus, errorMsg ->
                                broadcastSignaling(
                                    SignalingEnvelope(
                                        type = "SMS_STATUS",
                                        requestId = updatedReqId,
                                        deliveryStatus = deliveryStatus,
                                        message = errorMsg,
                                        timestamp = System.currentTimeMillis()
                                    )
                                )
                            }
                        )
                        val msg = SmsMessageEntry(
                            id = "out-$reqId",
                            address = to,
                            body = body,
                            direction = "out",
                            timestamp = System.currentTimeMillis(),
                            simSlot = slot,
                            status = if (ok) "sent" else "failed",
                            error = if (ok) null else err,
                            requestId = reqId
                        )
                        appendLog(if (ok) "Sent text to $to via SIM ${slot + 1}" else "SMS send failed: $err")
                        broadcastSignaling(
                            SignalingEnvelope(
                                type = "SMS_SENT",
                                requestId = reqId,
                                success = ok,
                                message = err,
                                smsMessage = msg
                            )
                        )
                    }
                }
                "DTMF" -> {
                    if (!authenticatedClients.containsKey(conn) || androidLocalCallOnly) return
                    val digit = env.dtmfDigit?.firstOrNull() ?: return
                    TelecomStateRegistry.sendDtmf(digit)
                    appendLog("Sent keypad tone '$digit' on active call.")
                }
                "HOLD" -> {
                    if (!authenticatedClients.containsKey(conn) || androidLocalCallOnly) return
                    val hold = env.isOnHold ?: true
                    TelecomStateRegistry.setHold(hold)
                    broadcastToCallClients(
                        SignalingEnvelope(
                            type = "CALL_STATE",
                            state = TelecomStateRegistry.callState.value.name,
                            number = TelecomStateRegistry.activeNumber.value.orEmpty(),
                            simSlot = _state.value.activeSimSlot,
                            direction = TelecomStateRegistry.callDirection.value,
                            isOnHold = hold,
                            timestamp = System.currentTimeMillis()
                        )
                    )
                    appendLog(if (hold) "Call placed on hold." else "Call resumed.")
                }
                "SWAP_CALLS" -> {
                    if (!authenticatedClients.containsKey(conn) || androidLocalCallOnly) return
                    TelecomStateRegistry.swapCalls()
                    appendLog("Swapped active / waiting call.")
                }
                "REJECT_WAITING" -> {
                    if (!authenticatedClients.containsKey(conn) || androidLocalCallOnly) return
                    TelecomStateRegistry.rejectWaitingCall()
                    appendLog("Declined waiting call.")
                }
                "SILENCE_RINGER" -> {
                    if (!authenticatedClients.containsKey(conn) || androidLocalCallOnly) return
                    silenceIncomingRinger(notifyPeer = false, source = "iPhone")
                }
                "REQUEST_DEVICE_STATE" -> {
                    if (!authenticatedClients.containsKey(conn)) return
                    serviceScope.launch(Dispatchers.IO) {
                        val snap = DeviceControlHelper.getState(this@GatewayForegroundService)
                        safeSend(conn, TrrnJson.encode(buildDeviceStateEnvelope(snap, env.requestId, true)))
                    }
                }
                "REQUEST_AUDIO_CHIP_DIAGNOSTICS" -> {
                    if (!authenticatedClients.containsKey(conn)) return
                    val reqId = env.requestId ?: UUID.randomUUID().toString()
                    val requestedTag = env.captureTag?.lowercase() ?: "auto"
                    serviceScope.launch(Dispatchers.IO) {
                        runCatching {
                            val currentCallState = TelecomStateRegistry.callState.value
                            val inCall = currentCallState == CallState.DIALING ||
                                currentCallState == CallState.RINGING ||
                                currentCallState == CallState.ACTIVE
                            val effectiveTag = when (requestedTag) {
                                "in_call" -> if (inCall) "in_call" else "in_call_requested_while_idle"
                                "idle" -> "idle"
                                else -> if (inCall) "in_call" else "idle"
                            }
                            appendLog("Collecting audio chip diagnostics ($effectiveTag)...")
                            val report = buildDeepAudioChipDiagnosticsReport(
                                callStateLabel = currentCallState.name,
                                inCall = inCall,
                                captureTag = effectiveTag
                            )
                            val totalBytes = report.toByteArray(Charsets.UTF_8).size
                            val chunkChars = 160_000
                            val chunks = if (report.isEmpty()) listOf("") else report.chunked(chunkChars)
                            val totalChunks = chunks.size
                            val mutedSpk = virtualAudioRouter.getMutedSpeakerCount()
                            val mutedMic = virtualAudioRouter.getMutedMicCount()
                            chunks.forEachIndexed { idx, piece ->
                                val chunkEnv = SignalingEnvelope(
                                    type = "AUDIO_CHIP_DIAGNOSTICS_CHUNK",
                                    deviceId = _state.value.deviceId,
                                    requestId = reqId,
                                    success = true,
                                    captureTag = effectiveTag,
                                    diagInCall = inCall,
                                    diagChunkIndex = idx,
                                    diagTotalChunks = totalChunks,
                                    diagChunkData = piece,
                                    diagTotalBytes = totalBytes,
                                    diagModel = android.os.Build.MODEL ?: "Android",
                                    diagMutedSpeakerCount = mutedSpk,
                                    diagMutedMicCount = mutedMic,
                                    diagCallState = currentCallState.name,
                                    message = if (idx == totalChunks - 1) "Captured $totalBytes bytes ($effectiveTag)." else "Sending part ${idx + 1}/$totalChunks...",
                                    timestamp = System.currentTimeMillis()
                                )
                                safeSend(conn, TrrnJson.encode(chunkEnv))
                                if (idx < totalChunks - 1) {
                                    delay(25L)
                                }
                            }
                            appendLog("Sent audio chip diagnostics ($effectiveTag, $totalBytes bytes, $totalChunks chunks).")
                        }.onFailure { err ->
                            appendLog("Audio chip diagnostics failed: ${err.message}")
                            safeSend(
                                conn,
                                TrrnJson.encode(
                                    SignalingEnvelope(
                                        type = "AUDIO_CHIP_DIAGNOSTICS_CHUNK",
                                        deviceId = _state.value.deviceId,
                                        requestId = reqId,
                                        success = false,
                                        diagChunkIndex = 0,
                                        diagTotalChunks = 1,
                                        diagChunkData = "",
                                        message = "Failed to collect audio diagnostics: ${err.message ?: "Unknown error"}",
                                        timestamp = System.currentTimeMillis()
                                    )
                                )
                            )
                        }
                    }
                }
                "DEVICE_CONTROL" -> {
                    if (!authenticatedClients.containsKey(conn)) return
                    val action = env.controlAction.orEmpty()
                    val value = env.controlValue
                    val reqId = env.requestId
                    serviceScope.launch(Dispatchers.IO) {
                        val (ok, msg) = DeviceControlHelper.executeAction(this@GatewayForegroundService, action, value)
                        appendLog("Remote control '$action'=${value ?: ""}: $msg")
                        val snap = DeviceControlHelper.getState(this@GatewayForegroundService, statusMessage = msg)
                        lastBroadcastDeviceState = snap
                        broadcastSignaling(buildDeviceStateEnvelope(snap, reqId, ok))
                    }
                }
                "SCREEN_MIRROR_START" -> {
                    if (!authenticatedClients.containsKey(conn)) return
                    val q = env.screenQuality ?: "smooth"
                    mirrorSubscribers.add(conn)
                    screenMirrorManager.start(
                        qualityRaw = q,
                        onFrame = { packet, _, _, _ ->
                            if (mirrorSubscribers.isEmpty()) {
                                screenMirrorManager.stop()
                                return@start
                            }
                            val isH264 = packet.size > 2 && packet[2] == 2.toByte()
                            mirrorSubscribers.forEach { sub ->
                                if (sub.isOpen) {
                                    // For legacy v1 JPEG skip stale frames when buffered; for H.264 preserve P-frame order
                                    if (isH264 || !sub.hasBufferedData()) {
                                        runCatching { sub.send(packet) }
                                    }
                                } else {
                                    mirrorSubscribers.remove(sub)
                                }
                            }
                            if (mirrorSubscribers.isEmpty()) {
                                screenMirrorManager.stop()
                            }
                        },
                        onStateChanged = { active, w, h, msg ->
                            val stateEnv = SignalingEnvelope(
                                type = "SCREEN_MIRROR_STATE",
                                deviceId = _state.value.deviceId,
                                mirrorActive = active,
                                mirrorPort = TrrnConstants.SCREEN_MIRROR_PORT,
                                screenQuality = screenMirrorManager.currentQuality.id,
                                screenWidth = w,
                                screenHeight = h,
                                message = msg,
                                timestamp = System.currentTimeMillis()
                            )
                            val payload = TrrnJson.encode(stateEnv)
                            mirrorSubscribers.forEach { sub -> safeSend(sub, payload) }
                            if (!active && !msg.isNullOrBlank()) {
                                safeSend(conn, payload)
                            }
                        }
                    )
                    appendLog("Live Android screen mirror started ($q).")
                }
                "SCREEN_MIRROR_STOP" -> {
                    if (!authenticatedClients.containsKey(conn)) return
                    mirrorSubscribers.remove(conn)
                    stopMirrorIfNoSubscribers()
                    val (w, h) = screenMirrorManager.currentScreenSize
                    safeSend(
                        conn,
                        TrrnJson.encode(
                            SignalingEnvelope(
                                type = "SCREEN_MIRROR_STATE",
                                deviceId = _state.value.deviceId,
                                mirrorActive = screenMirrorManager.isRunning,
                                mirrorPort = TrrnConstants.SCREEN_MIRROR_PORT,
                                screenQuality = screenMirrorManager.currentQuality.id,
                                screenWidth = w,
                                screenHeight = h,
                                message = "Screen mirror stopped.",
                                timestamp = System.currentTimeMillis()
                            )
                        )
                    )
                    appendLog("Live Android screen mirror stopped.")
                }
                "SCREEN_MIRROR_QUALITY" -> {
                    if (!authenticatedClients.containsKey(conn)) return
                    val q = env.screenQuality ?: "balanced"
                    screenMirrorManager.setQuality(q)
                    val (w, h) = screenMirrorManager.currentScreenSize
                    safeSend(
                        conn,
                        TrrnJson.encode(
                            SignalingEnvelope(
                                type = "SCREEN_MIRROR_STATE",
                                deviceId = _state.value.deviceId,
                                mirrorActive = screenMirrorManager.isRunning,
                                mirrorPort = TrrnConstants.SCREEN_MIRROR_PORT,
                                screenQuality = screenMirrorManager.currentQuality.id,
                                screenWidth = w,
                                screenHeight = h,
                                message = "Quality set to ${screenMirrorManager.currentQuality.id}.",
                                timestamp = System.currentTimeMillis()
                            )
                        )
                    )
                }
                "SCREEN_TOUCH" -> {
                    if (!authenticatedClients.containsKey(conn)) return
                    val x = env.touchX ?: return
                    val y = env.touchY ?: return
                    screenMirrorManager.dispatchTouch(
                        action = env.touchAction ?: "tap",
                        normX = x,
                        normY = y,
                        normEndX = env.touchEndX,
                        normEndY = env.touchEndY,
                        durationMs = env.touchDurationMs
                    )
                }
                "SCREEN_KEY" -> {
                    if (!authenticatedClients.containsKey(conn)) return
                    val key = env.keyAction ?: return
                    screenMirrorManager.dispatchKey(key)
                }
                "SCREEN_TEXT" -> {
                    if (!authenticatedClients.containsKey(conn)) return
                    val txt = env.inputText ?: return
                    screenMirrorManager.dispatchText(txt)
                }
                "APK_UPLOAD_START" -> {
                    if (!authenticatedClients.containsKey(conn)) return
                    val reqId = env.requestId ?: UUID.randomUUID().toString()
                    val fileName = env.apkFileName ?: "update.apk"
                    val size = env.apkSizeBytes ?: 0L
                    val sha = env.apkSha256
                    apkUpdateManager.beginUpload(reqId, fileName, size, sha).onSuccess {
                        apkUploadOwner = conn
                        safeSend(
                            conn,
                            TrrnJson.encode(
                                SignalingEnvelope(
                                    type = "APK_INSTALL_STATUS",
                                    requestId = reqId,
                                    success = true,
                                    apkProgress = 0.0,
                                    message = "Ready for upload..."
                                )
                            )
                        )
                    }.onFailure { err ->
                        apkUploadOwner = null
                        safeSend(
                            conn,
                            TrrnJson.encode(
                                SignalingEnvelope(
                                    type = "APK_INSTALL_STATUS",
                                    requestId = reqId,
                                    success = false,
                                    message = err.message ?: "Could not start APK upload."
                                )
                            )
                        )
                    }
                }
                "APK_UPLOAD_FINISH" -> {
                    if (!authenticatedClients.containsKey(conn)) return
                    val reqId = env.requestId.orEmpty()
                    serviceScope.launch(Dispatchers.IO) {
                        apkUploadOwner = null
                        apkUpdateManager.finishAndInspect(reqId).onSuccess { info ->
                            appendLog("Staged Phone APK update v${info.versionName} (${info.versionCode}), awaiting iPhone confirm.")
                            safeSend(
                                conn,
                                TrrnJson.encode(
                                    SignalingEnvelope(
                                        type = "APK_UPDATE_READY",
                                        requestId = info.requestId,
                                        success = true,
                                        apkFileName = info.fileName,
                                        apkPackageName = info.packageName,
                                        appVersionName = info.versionName,
                                        appVersionCode = info.versionCode,
                                        apkSizeBytes = info.apkSizeBytes,
                                        apkSha256 = info.sha256,
                                        message = "Verified ${info.packageName} v${info.versionName} (Build ${info.versionCode}). Tap Install to update."
                                    )
                                )
                            )
                        }.onFailure { err ->
                            appendLog("Rejected APK upload: ${err.message}")
                            safeSend(
                                conn,
                                TrrnJson.encode(
                                    SignalingEnvelope(
                                        type = "APK_INSTALL_STATUS",
                                        requestId = reqId,
                                        success = false,
                                        message = err.message ?: "Invalid APK update package."
                                    )
                                )
                            )
                        }
                    }
                }
                "APK_UPDATE_INSTALL" -> {
                    if (!authenticatedClients.containsKey(conn)) return
                    val reqId = env.requestId.orEmpty()
                    serviceScope.launch(Dispatchers.IO) {
                        apkUpdateManager.installStagedApk(reqId).onSuccess { info ->
                            appendLog("Installing Phone update v${info.versionName} (${info.versionCode}) silently via root...")
                            safeSend(
                                conn,
                                TrrnJson.encode(
                                    SignalingEnvelope(
                                        type = "APK_INSTALL_STATUS",
                                        requestId = reqId,
                                        success = true,
                                        appVersionName = info.versionName,
                                        appVersionCode = info.versionCode,
                                        message = "Installing Phone v${info.versionName} via root... Android will briefly restart and reconnect automatically."
                                    )
                                )
                            )
                        }.onFailure { err ->
                            appendLog("APK update install failed: ${err.message}")
                            safeSend(
                                conn,
                                TrrnJson.encode(
                                    SignalingEnvelope(
                                        type = "APK_INSTALL_STATUS",
                                        requestId = reqId,
                                        success = false,
                                        message = err.message ?: "Could not start APK install."
                                    )
                                )
                            )
                        }
                    }
                }
                "APK_UPDATE_CANCEL" -> {
                    if (!authenticatedClients.containsKey(conn)) return
                    apkUploadOwner = null
                    apkUpdateManager.cancel()
                    safeSend(
                        conn,
                        TrrnJson.encode(
                            SignalingEnvelope(
                                type = "APK_INSTALL_STATUS",
                                requestId = env.requestId,
                                success = true,
                                message = "Staged APK update discarded."
                            )
                        )
                    )
                }
                "RECORD_START" -> {
                    if (!authenticatedClients.containsKey(conn) || androidLocalCallOnly) return
                    val entry = callRecorder.start(
                        number = TelecomStateRegistry.activeNumber.value.orEmpty(),
                        direction = TelecomStateRegistry.callDirection.value
                    )
                    broadcastToCallClients(
                        SignalingEnvelope(
                            type = "RECORDING_STATE",
                            recording = entry != null,
                            recordingId = entry?.id
                        )
                    )
                    if (entry != null) appendLog("Call recording started.")
                }
                "RECORD_STOP" -> {
                    if (!authenticatedClients.containsKey(conn)) return
                    val saved = callRecorder.stop()
                    broadcastToCallClients(
                        SignalingEnvelope(
                            type = "RECORDING_STATE",
                            recording = false,
                            recordingId = saved?.id,
                            recordings = callRecorder.listRecordings()
                        )
                    )
                    if (saved != null) appendLog("Call recording saved (${saved.durationSec}s).")
                }
                "RECORDINGS_LIST" -> {
                    if (!authenticatedClients.containsKey(conn)) return
                    safeSend(
                        conn,
                        TrrnJson.encode(
                            SignalingEnvelope(
                                type = "RECORDINGS_DATA",
                                recordings = callRecorder.listRecordings()
                            )
                        )
                    )
                }
                "RECORDING_GET" -> {
                    if (!authenticatedClients.containsKey(conn)) return
                    val id = env.recordingId.orEmpty()
                    serviceScope.launch(Dispatchers.IO) {
                        val b64 = callRecorder.readRecordingBase64(id)
                        safeSend(
                            conn,
                            TrrnJson.encode(
                                SignalingEnvelope(
                                    type = "RECORDING_FILE",
                                    recordingId = id,
                                    success = b64 != null,
                                    recordingBase64 = b64
                                )
                            )
                        )
                    }
                }
                "RECORDING_DELETE" -> {
                    if (!authenticatedClients.containsKey(conn)) return
                    val id = env.recordingId.orEmpty()
                    callRecorder.deleteRecording(id)
                    safeSend(
                        conn,
                        TrrnJson.encode(
                            SignalingEnvelope(
                                type = "RECORDINGS_DATA",
                                recordings = callRecorder.listRecordings()
                            )
                        )
                    )
                }
                "SMS_MARK_READ" -> {
                    if (!authenticatedClients.containsKey(conn)) return
                    val address = env.to ?: env.from ?: return
                    serviceScope.launch(Dispatchers.IO) {
                        ContactsSmsHelper.markThreadRead(this@GatewayForegroundService, address)
                    }
                }
                "SMS_DELETE" -> {
                    if (!authenticatedClients.containsKey(conn)) return
                    val msgId = env.messageId ?: return
                    serviceScope.launch(Dispatchers.IO) {
                        ContactsSmsHelper.deleteSmsById(this@GatewayForegroundService, msgId)
                    }
                }
                "BLOCK_NUMBER" -> {
                    if (!authenticatedClients.containsKey(conn)) return
                    val num = env.blockedNumber.orEmpty()
                    val updated = prefs.addBlockedNumber(num)
                    broadcastSignaling(SignalingEnvelope(type = "BLOCKED_LIST", blockedNumbers = updated))
                }
                "UNBLOCK_NUMBER" -> {
                    if (!authenticatedClients.containsKey(conn)) return
                    val num = env.blockedNumber.orEmpty()
                    val updated = prefs.removeBlockedNumber(num)
                    broadcastSignaling(SignalingEnvelope(type = "BLOCKED_LIST", blockedNumbers = updated))
                }
                "GET_BLOCKED_LIST" -> {
                    if (!authenticatedClients.containsKey(conn)) return
                    safeSend(conn, TrrnJson.encode(SignalingEnvelope(type = "BLOCKED_LIST", blockedNumbers = prefs.getBlockedNumbers())))
                }
                "HEARTBEAT" -> {
                    safeSend(
                        conn,
                        TrrnJson.encode(
                            SignalingEnvelope(
                                type = "HEARTBEAT",
                                deviceId = _state.value.deviceId,
                                seq = env.seq,
                                timestamp = System.currentTimeMillis()
                            )
                        )
                    )
                }
            }
        }

        override fun onClose(conn: WebSocket, code: Int, reason: String, remote: Boolean) {
            clientSyncJobs.remove(conn)?.cancel()
            mirrorSubscribers.remove(conn)
            stopMirrorIfNoSubscribers()
            if (apkUploadOwner === conn) {
                apkUploadOwner = null
                apkUpdateManager.cancel()
            }
            val wasPresent = authenticatedClients.remove(conn) != null
            pendingRoles.remove(conn)
            clientRoles.remove(conn)
            clientLastSeenMs.remove(conn)
            clientOnHotspot.remove(conn)
            if (wasPresent) {
                handleAllClientsLostIfEmpty()
            }
        }

        override fun onError(conn: WebSocket?, ex: Exception) {
            appendLog("Connection notice: ${ex.message}")
            if (conn != null && !conn.isOpen) {
                clientSyncJobs.remove(conn)?.cancel()
                mirrorSubscribers.remove(conn)
                stopMirrorIfNoSubscribers()
                if (apkUploadOwner === conn) {
                    apkUploadOwner = null
                    apkUpdateManager.cancel()
                }
                val wasPresent = authenticatedClients.remove(conn) != null
                pendingRoles.remove(conn)
                clientRoles.remove(conn)
                clientLastSeenMs.remove(conn)
                clientOnHotspot.remove(conn)
                if (wasPresent) {
                    handleAllClientsLostIfEmpty()
                }
            }
        }

        override fun onStart() {
            appendLog("Waiting for Actor phone on same Wi-Fi or Hotspot")
        }
    }

    private fun buildDeviceStateEnvelope(
        snap: DeviceControlSnapshot,
        requestId: String?,
        success: Boolean
    ): SignalingEnvelope {
        val (hsSsid, hsPass) = smartNetworkManager?.getEffectiveHotspotCredentials()
            ?: (prefs.getHotspotSsid() to prefs.getHotspotPassword())
        return SignalingEnvelope(
            type = "DEVICE_STATE",
            deviceId = _state.value.deviceId,
            requestId = requestId,
            success = success,
            message = snap.message,
            mobileDataEnabled = snap.mobileDataEnabled,
            dataSimSlot = snap.dataSimSlot,
            hotspotEnabled = snap.hotspotEnabled,
            hotspotSsid = hsSsid,
            hotspotPassword = hsPass,
            wifiEnabled = snap.wifiEnabled,
            bluetoothEnabled = snap.bluetoothEnabled,
            airplaneModeEnabled = snap.airplaneModeEnabled,
            flashlightEnabled = snap.flashlightEnabled,
            ringerMode = snap.ringerMode,
            batteryPercent = snap.batteryPercent,
            batteryCharging = snap.batteryCharging,
            screenOn = snap.screenOn,
            timestamp = System.currentTimeMillis()
        )
    }

    private fun stopMirrorIfNoSubscribers() {
        if (mirrorSubscribers.isEmpty() && ::screenMirrorManager.isInitialized && screenMirrorManager.isRunning) {
            screenMirrorManager.stop()
        }
    }

    companion object {
        private const val CHANNEL_ID = "trrn_gateway_channel"
        private const val FALLBACK_CHANNEL_ID = "trrn_fallback_calls"
        private const val NOTIFICATION_ID = 47800
        private const val FALLBACK_NOTIFICATION_ID = 47801
    }
}
