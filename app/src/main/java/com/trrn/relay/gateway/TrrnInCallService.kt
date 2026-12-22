package com.trrn.relay.gateway

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.telecom.Call
import android.telecom.InCallService
import android.telecom.TelecomManager
import com.trrn.relay.protocol.CallState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

object TelecomStateRegistry {
    private val _callState = MutableStateFlow(CallState.IDLE)
    val callState: StateFlow<CallState> = _callState.asStateFlow()

    private val _activeNumber = MutableStateFlow<String?>(null)
    val activeNumber: StateFlow<String?> = _activeNumber.asStateFlow()

    private val _callDirection = MutableStateFlow("out")
    val callDirection: StateFlow<String> = _callDirection.asStateFlow()

    private val _activeRequestId = MutableStateFlow<String?>(null)
    val activeRequestId: StateFlow<String?> = _activeRequestId.asStateFlow()

    private val _isOnHold = MutableStateFlow(false)
    val isOnHold: StateFlow<Boolean> = _isOnHold.asStateFlow()

    private val _waitingNumber = MutableStateFlow<String?>(null)
    val waitingNumber: StateFlow<String?> = _waitingNumber.asStateFlow()

    private val _waitingRequestId = MutableStateFlow<String?>(null)
    val waitingRequestId: StateFlow<String?> = _waitingRequestId.asStateFlow()

    @Volatile
    var isActorConnected: Boolean = false

    @Volatile
    var onEarlyCallAudioGuard: (() -> Unit)? = null

    @Volatile
    var onAudioRouteLeakDetected: ((Int) -> Unit)? = null

    @Volatile
    var onWaitingCallChanged: ((number: String?, requestId: String?) -> Unit)? = null

    @Volatile
    private var lastAudioRoute: Int = android.telecom.CallAudioState.ROUTE_EARPIECE

    @Volatile
    private var lastSupportedRouteMask: Int = 0

    @Volatile
    private var activeService: TrrnInCallService? = null

    @Volatile
    private var activeCall: Call? = null

    @Volatile
    private var heldCall: Call? = null

    @Volatile
    private var waitingCall: Call? = null

    @Volatile
    private var waitingCallbackRef: Call.Callback? = null

    @Volatile
    private var lastCallStartMs: Long = 0L

    @Volatile
    private var lastHangupMs: Long = 0L

    @Volatile
    private var pendingHangupBeforeAttach: Boolean = false

    @Volatile
    private var callbackRef: Call.Callback? = null

    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    private fun runOnMain(block: () -> Unit) {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    fun setServiceRef(service: TrrnInCallService?) {
        activeService = service
    }

    fun setMuted(muted: Boolean) {
        runOnMain { runCatching { activeService?.setMuted(muted) } }
    }

    @Suppress("DEPRECATION")
    fun setSpeaker(enabled: Boolean) {
        runOnMain {
            runCatching {
                val route = if (enabled) {
                    android.telecom.CallAudioState.ROUTE_SPEAKER
                } else {
                    android.telecom.CallAudioState.ROUTE_EARPIECE
                }
                activeService?.setAudioRoute(route)
            }
        }
    }

    @Suppress("DEPRECATION")
    fun setWiredHeadsetRoute() {
        runOnMain {
            runCatching {
                val svc = activeService ?: return@runCatching
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    val endpoints = lastAvailableEndpoints
                    val wired = endpoints.firstOrNull { it.endpointType == android.telecom.CallEndpoint.TYPE_WIRED_HEADSET }
                    if (wired != null) {
                        svc.requestCallEndpointChange(wired, svc.mainExecutor, object : android.os.OutcomeReceiver<Void, android.telecom.CallEndpointException> {
                            override fun onResult(result: Void?) {}
                            override fun onError(error: android.telecom.CallEndpointException) {}
                        })
                    }
                }
                val mask = svc.callAudioState?.supportedRouteMask ?: lastSupportedRouteMask
                if ((mask and android.telecom.CallAudioState.ROUTE_WIRED_HEADSET) != 0) {
                    svc.setAudioRoute(android.telecom.CallAudioState.ROUTE_WIRED_HEADSET)
                }
            }
        }
    }

    @Volatile
    private var lastAvailableEndpoints: List<android.telecom.CallEndpoint> = emptyList()

    fun onAvailableEndpointsChanged(endpoints: List<android.telecom.CallEndpoint>) {
        lastAvailableEndpoints = endpoints
        if (isActorConnected) {
            val s = _callState.value
            if (s == CallState.DIALING || s == CallState.RINGING || s == CallState.ACTIVE) {
                setWiredHeadsetRoute()
            }
        }
    }

    @Suppress("DEPRECATION")
    fun currentAudioRouteLabel(): String {
        val route = activeService?.callAudioState?.route ?: lastAudioRoute
        return when (route) {
            android.telecom.CallAudioState.ROUTE_EARPIECE -> "EARPIECE"
            android.telecom.CallAudioState.ROUTE_SPEAKER -> "SPEAKER"
            android.telecom.CallAudioState.ROUTE_WIRED_HEADSET -> "WIRED_HEADSET"
            android.telecom.CallAudioState.ROUTE_BLUETOOTH -> "BLUETOOTH"
            else -> "ROUTE_$route"
        }
    }

    @Suppress("DEPRECATION")
    fun onAudioStateUpdated(audioState: android.telecom.CallAudioState?) {
        if (audioState == null) return
        lastAudioRoute = audioState.route
        lastSupportedRouteMask = audioState.supportedRouteMask
        if (isActorConnected &&
            (audioState.route == android.telecom.CallAudioState.ROUTE_EARPIECE ||
                audioState.route == android.telecom.CallAudioState.ROUTE_SPEAKER)
        ) {
            val s = _callState.value
            if (s == CallState.DIALING || s == CallState.RINGING || s == CallState.ACTIVE) {
                onAudioRouteLeakDetected?.invoke(audioState.route)
            }
        }
    }

    fun sendDtmf(digit: Char) {
        val upper = digit.uppercaseChar()
        if (upper !in "0123456789*#ABCD") return
        runOnMain {
            val target = activeCall ?: activeService?.calls?.firstOrNull {
                val st = it.details?.state
                st == Call.STATE_ACTIVE || st == Call.STATE_DIALING
            } ?: return@runOnMain
            runCatching {
                target.playDtmfTone(upper)
                mainHandler.postDelayed({
                    runCatching { target.stopDtmfTone() }
                }, 180L)
            }
        }
    }

    fun setHold(held: Boolean) {
        runOnMain {
            val target = activeCall ?: activeService?.calls?.firstOrNull {
                val st = it.details?.state
                st == Call.STATE_ACTIVE || st == Call.STATE_HOLDING
            } ?: return@runOnMain
            runCatching {
                if (held) {
                    target.hold()
                    _isOnHold.value = true
                } else {
                    target.unhold()
                    _isOnHold.value = false
                }
            }
        }
    }

    fun swapCalls() {
        runOnMain {
            val current = activeCall
            val other = heldCall ?: waitingCall
            if (other == null) {
                setHold(!_isOnHold.value)
                return@runOnMain
            }
            runCatching {
                val otherState = other.details?.state
                if (otherState == Call.STATE_RINGING) {
                    current?.hold()
                    other.answer(android.telecom.VideoProfile.STATE_AUDIO_ONLY)
                    heldCall = current
                    activeCall = other
                    waitingCall = null
                    _waitingNumber.value = null
                    _waitingRequestId.value = null
                    _isOnHold.value = false
                    onWaitingCallChanged?.invoke(null, null)
                } else {
                    current?.hold()
                    other.unhold()
                    heldCall = current
                    activeCall = other
                    _isOnHold.value = false
                }
                val num = activeCall?.details?.handle?.schemeSpecificPart
                if (!num.isNullOrBlank()) _activeNumber.value = num
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun answerWaitingCall() {
        swapCalls()
    }

    fun rejectWaitingCall() {
        runOnMain {
            val w = waitingCall ?: return@runOnMain
            waitingCallbackRef?.let { cb -> runCatching { w.unregisterCallback(cb) } }
            waitingCallbackRef = null
            waitingCall = null
            _waitingNumber.value = null
            _waitingRequestId.value = null
            onWaitingCallChanged?.invoke(null, null)
            runCatching { w.reject(false, null) }
        }
    }

    fun attachCall(call: Call, context: Context? = null) {
        val incomingState = call.details?.state ?: Call.STATE_NEW
        val existingActive = activeCall
        val existingState = existingActive?.details?.state
        val isExistingLive = existingActive != null && existingActive != call &&
            (existingState == Call.STATE_ACTIVE || existingState == Call.STATE_DIALING || existingState == Call.STATE_HOLDING)

        // Handle Call Waiting (second incoming call while a call is already active)
        if (isExistingLive && incomingState == Call.STATE_RINGING && isActorConnected) {
            waitingCall?.let { oldW ->
                waitingCallbackRef?.let { cb -> runCatching { oldW.unregisterCallback(cb) } }
            }
            waitingCall = call
            val wNum = call.details?.handle?.schemeSpecificPart.orEmpty().ifBlank { "Unknown" }
            val wReqId = java.util.UUID.randomUUID().toString()
            _waitingNumber.value = wNum
            _waitingRequestId.value = wReqId
            onWaitingCallChanged?.invoke(wNum, wReqId)
            val wcb = object : Call.Callback() {
                override fun onStateChanged(c: Call, newState: Int) {
                    if (waitingCall == c && (newState == Call.STATE_DISCONNECTED || newState == Call.STATE_DISCONNECTING)) {
                        runCatching { c.unregisterCallback(this) }
                        waitingCallbackRef = null
                        waitingCall = null
                        _waitingNumber.value = null
                        _waitingRequestId.value = null
                        onWaitingCallChanged?.invoke(null, null)
                    }
                }
            }
            waitingCallbackRef = wcb
            call.registerCallback(wcb)
            return
        }

        activeCall?.let { old ->
            callbackRef?.let { cb -> runCatching { old.unregisterCallback(cb) } }
        }
        activeCall = call
        _isOnHold.value = (incomingState == Call.STATE_HOLDING)
        val number = call.details?.handle?.schemeSpecificPart
        if (!number.isNullOrBlank()) {
            _activeNumber.value = number
        }
        val state = call.details?.state ?: Call.STATE_NEW
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            _callDirection.value = if (call.details?.callDirection == Call.Details.DIRECTION_INCOMING) "in" else "out"
        } else {
            _callDirection.value = if (state == Call.STATE_RINGING) "in" else "out"
        }
        if (_callDirection.value == "in" || state == Call.STATE_RINGING) {
            _activeRequestId.value = java.util.UUID.randomUUID().toString()
        }
        lastCallStartMs = System.currentTimeMillis()

        // If Actor sent HANGUP while Telecom was still spinning up this outgoing call, kill it immediately
        if (pendingHangupBeforeAttach && System.currentTimeMillis() - lastHangupMs < 5000L) {
            pendingHangupBeforeAttach = false
            runOnMain {
                runCatching {
                    if (state == Call.STATE_RINGING) {
                        call.reject(false, null)
                    } else {
                        call.disconnect()
                    }
                }
            }
            _callState.value = CallState.ENDED
            _activeRequestId.value = null
            return
        }
        pendingHangupBeforeAttach = false

        // Immediately silence earpiece/mic and start relay capture BEFORE Telecom plays early media or voice ads
        if (isActorConnected &&
            state != Call.STATE_DISCONNECTED &&
            state != Call.STATE_DISCONNECTING
        ) {
            onEarlyCallAudioGuard?.invoke()
        }

        updateFromAndroidState(state)

        // When Actor is connected, NEVER wake the screen or open a call UI on this phone.
        // Only open NormalCallActivity when disconnected so this phone still works normally.
        if (!isActorConnected && context != null) {
            runCatching {
                val intent = android.content.Intent(context, NormalCallActivity::class.java).apply {
                    addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
                context.startActivity(intent)
            }
        }

        val cb = object : Call.Callback() {
            override fun onStateChanged(call: Call, newState: Int) {
                if (activeCall == call) {
                    val updatedNum = call.details?.handle?.schemeSpecificPart
                    if (!updatedNum.isNullOrBlank()) {
                        _activeNumber.value = updatedNum
                    }
                    if (isActorConnected &&
                        newState != Call.STATE_DISCONNECTED &&
                        newState != Call.STATE_DISCONNECTING
                    ) {
                        onEarlyCallAudioGuard?.invoke()
                    }
                    updateFromAndroidState(newState)
                }
            }
        }
        callbackRef = cb
        call.registerCallback(cb)
    }

    fun detachCall(call: Call) {
        if (waitingCall == call) {
            waitingCallbackRef?.let { cb -> runCatching { call.unregisterCallback(cb) } }
            waitingCallbackRef = null
            waitingCall = null
            _waitingNumber.value = null
            _waitingRequestId.value = null
            onWaitingCallChanged?.invoke(null, null)
            return
        }
        if (heldCall == call) {
            heldCall = null
            return
        }
        if (activeCall == call) {
            callbackRef?.let { cb -> runCatching { call.unregisterCallback(cb) } }
            callbackRef = null
            activeCall = null
            pendingHangupBeforeAttach = false
            _isOnHold.value = false
            val resume = heldCall
            if (resume != null) {
                heldCall = null
                activeCall = resume
                runOnMain { runCatching { resume.unhold() } }
                val num = resume.details?.handle?.schemeSpecificPart
                if (!num.isNullOrBlank()) _activeNumber.value = num
                updateFromAndroidState(resume.details?.state ?: Call.STATE_ACTIVE)
                return
            }
            _callState.value = CallState.ENDED
            _activeRequestId.value = null
        }
    }

    @SuppressLint("MissingPermission")
    fun answerIncomingCall() {
        runOnMain {
            val target = activeCall ?: activeService?.calls?.firstOrNull { it.details?.state == Call.STATE_RINGING }
            runCatching {
                target?.answer(android.telecom.VideoProfile.STATE_AUDIO_ONLY)
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun rejectIncomingCall(context: Context? = null) {
        lastHangupMs = System.currentTimeMillis()
        pendingHangupBeforeAttach = true
        runOnMain {
            var acted = false
            val allCalls = buildList {
                activeCall?.let { add(it) }
                activeService?.calls?.forEach { if (!contains(it)) add(it) }
            }
            for (call in allCalls) {
                val ok = runCatching {
                    if (call.details?.state == Call.STATE_RINGING) {
                        call.reject(false, null)
                    } else {
                        call.disconnect()
                    }
                    true
                }.getOrDefault(false)
                if (ok) acted = true
            }

            if (context != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                runCatching {
                    val tm = context.getSystemService(TelecomManager::class.java)
                    @Suppress("DEPRECATION")
                    tm?.endCall()
                }
            }

            if (context != null && !acted) {
                scheduleRootEndCallIfStillInCall(context)
            }
        }
        _callState.value = CallState.ENDED
        _activeRequestId.value = null
    }

    @SuppressLint("MissingPermission")
    fun hangupActiveCall(context: Context? = null, force: Boolean = false) {
        val now = System.currentTimeMillis()
        // Prevent duplicate accidental hangup / butt-dial bounce
        if (!force && now - lastHangupMs < 400L) return
        lastHangupMs = now
        pendingHangupBeforeAttach = true

        runOnMain {
            var anyDisconnected = false
            val allCalls = buildList {
                activeCall?.let { add(it) }
                activeService?.calls?.forEach { if (!contains(it)) add(it) }
            }
            for (call in allCalls) {
                val ok = runCatching {
                    if (call.details?.state == Call.STATE_RINGING) {
                        call.reject(false, null)
                    } else {
                        call.disconnect()
                    }
                    true
                }.getOrDefault(false)
                if (ok) anyDisconnected = true
            }

            // Always try TelecomManager.endCall() as a backup in case InCallService didn't own the call yet
            if (context != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                runCatching {
                    val tm = context.getSystemService(TelecomManager::class.java)
                    if (!anyDisconnected || tm?.isInCall == true) {
                        @Suppress("DEPRECATION")
                        tm?.endCall()
                    }
                }
            }

            if (context != null) {
                scheduleRootEndCallIfStillInCall(context)
            }
        }

        _callState.value = CallState.ENDED
        _activeRequestId.value = null
    }

    @SuppressLint("MissingPermission")
    private fun scheduleRootEndCallIfStillInCall(context: Context) {
        val hangupTs = lastHangupMs
        mainHandler.postDelayed({
            if (lastHangupMs != hangupTs || !pendingHangupBeforeAttach) return@postDelayed
            runCatching {
                val tm = context.getSystemService(TelecomManager::class.java)
                val stillInCall = (tm?.isInCall == true) ||
                    (activeService?.calls?.any {
                        val s = it.details?.state
                        s != Call.STATE_DISCONNECTED && s != Call.STATE_DISCONNECTING
                    } == true)
                if (stillInCall) {
                    activeService?.calls?.forEach { call ->
                        runCatching {
                            if (call.details?.state == Call.STATE_RINGING) call.reject(false, null) else call.disconnect()
                        }
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        runCatching {
                            @Suppress("DEPRECATION")
                            tm?.endCall()
                        }
                    }
                    Thread {
                        if (RootShell.hasRoot()) {
                            RootShell.exec("input keyevent 6")
                        }
                    }.start()
                }
            }
        }, 650L)
    }

    fun prepareOutgoingCall(number: String, requestId: String?) {
        pendingHangupBeforeAttach = false
        _activeNumber.value = number
        _callDirection.value = "out"
        _activeRequestId.value = requestId
        lastCallStartMs = System.currentTimeMillis()
        _callState.value = CallState.DIALING
    }

    fun forceState(state: CallState, number: String? = _activeNumber.value) {
        _activeNumber.value = number
        _callState.value = state
        if (state == CallState.IDLE || state == CallState.ENDED || state == CallState.FAILED) {
            _activeRequestId.value = null
        }
    }

    private fun updateFromAndroidState(androidState: Int) {
        _isOnHold.value = (androidState == Call.STATE_HOLDING)
        _callState.value = when (androidState) {
            Call.STATE_NEW, Call.STATE_SELECT_PHONE_ACCOUNT, Call.STATE_DIALING, Call.STATE_CONNECTING -> CallState.DIALING
            Call.STATE_RINGING -> {
                _callDirection.value = "in"
                CallState.RINGING
            }
            Call.STATE_ACTIVE, Call.STATE_HOLDING -> CallState.ACTIVE
            Call.STATE_DISCONNECTED, Call.STATE_DISCONNECTING -> CallState.ENDED
            else -> CallState.IDLE
        }
    }
}

class TrrnInCallService : InCallService() {
    override fun onCreate() {
        super.onCreate()
        TelecomStateRegistry.setServiceRef(this)
    }

    override fun onDestroy() {
        TelecomStateRegistry.setServiceRef(null)
        super.onDestroy()
    }

    override fun onCallAdded(call: Call) {
        super.onCallAdded(call)
        TelecomStateRegistry.setServiceRef(this)
        TelecomStateRegistry.attachCall(call, this)
    }

    override fun onCallRemoved(call: Call) {
        super.onCallRemoved(call)
        TelecomStateRegistry.detachCall(call)
    }

    @Suppress("DEPRECATION")
    override fun onCallAudioStateChanged(audioState: android.telecom.CallAudioState?) {
        super.onCallAudioStateChanged(audioState)
        TelecomStateRegistry.onAudioStateUpdated(audioState)
    }

    override fun onAvailableCallEndpointsChanged(availableEndpoints: List<android.telecom.CallEndpoint>) {
        super.onAvailableCallEndpointsChanged(availableEndpoints)
        TelecomStateRegistry.onAvailableEndpointsChanged(availableEndpoints)
    }
}
