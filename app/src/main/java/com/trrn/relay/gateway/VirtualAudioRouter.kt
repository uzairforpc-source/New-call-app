package com.trrn.relay.gateway

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import com.trrn.relay.data.SpeakerLeakTestMode
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Deeply silences the Actual Android phone's internal earpiece, loudspeaker, and physical
 * microphone during relayed calls — WITHOUT muting the cellular modem DSP capture tap used
 * for the Actor iPhone downlink or killing the TYPE_TELEPHONY uplink:
 *
 * 1. Framework & AudioPolicy layer: zeroes STREAM_VOICE_CALL, STREAM_DTMF (and STREAM_RING
 *    when silencing incoming calls) across AudioManager + AudioSystem per-device indices
 *    (bypasses minVol=1 clamps), sets isMicrophoneMute = true (never InCallService.setMuted),
 *    applies setForceUse(FOR_COMMUNICATION/FOR_MEDIA, FORCE_HEADPHONES), and selects wired
 *    communication device on Android 12+.
 * 2. Virtual 3.5mm headphone plug: AudioSystem.setDeviceConnectionState + protected
 *    HEADSET_PLUG broadcast (never trusted alone, since ROMs may show the icon while still
 *    driving the physical earpiece/speaker PA).
 * 3. Root settings layer: dynamically snapshots and zeroes all `volume_voice*`, `volume_dtmf*`
 *    (and `volume_ring*` when ringing) keys in `settings system`, plus `cmd audio`.
 * 4. Deep multi-card ALSA hardware mixer layer (`tinymix` with `amixer` fallback): discovers
 *    every sound card in `/proc/asound/cards`, scans physical earpiece/receiver/speaker/PA/
 *    analog-output controls while STRICTLY avoiding any TX/ADC/DEC/MIC/UL/capture/routing
 *    control, handles BOOL/INT/ENUM (including Mute-polarity and dB ranges), re-scans when
 *    the call transitions to ACTIVE (when the HAL powers amps on), re-asserts muted values
 *    every ~1s throughout the call, and restores every exact original value on call end.
 */
class VirtualAudioRouter(
    private val context: Context,
    private val onDiagnostic: (String) -> Unit
) {
    private val audioManager = context.getSystemService(AudioManager::class.java)
    private val engaged = AtomicBoolean(false)
    private val virtualPlugActive = AtomicBoolean(false)
    private val headsetBroadcastSent = AtomicBoolean(false)
    private val rootShellBusy = AtomicBoolean(false)
    private val mixerScanPending = AtomicBoolean(false)
    private val remutePending = AtomicBoolean(false)
    private var watchdogJob: Job? = null
    private var activeRescanJob: Job? = null

    @Volatile private var savedVoiceCallVolume: Int? = null
    @Volatile private var savedDtmfVolume: Int? = null
    @Volatile private var savedRingVolume: Int? = null
    @Volatile private var savedNotificationVolume: Int? = null
    @Volatile private var savedMicMuteState: Boolean? = null
    @Volatile private var savedSpeakerphoneState: Boolean? = null
    @Volatile private var usedCommunicationDevice: Boolean = false
    @Volatile private var forceMediaApplied: Boolean = false
    @Volatile private var detectedMixerTool: String? = null
    @Volatile private var isBundledTrrnMixer: Boolean = false
    @Volatile private var mixerSupportsDashD: Boolean = false
    @Volatile private var currentSilenceIncomingRing: Boolean = false
    @Volatile private var currentEnableVirtualHeadphone: Boolean = true
    @Volatile private var currentKeepUplinkUnmuted: Boolean = true
    @Volatile private var currentMuteAndroidMic: Boolean = false
    @Volatile private var currentUplinkUsesVoiceStream: Boolean = false
    @Volatile private var currentTestMode: SpeakerLeakTestMode = SpeakerLeakTestMode.DEFAULT
    @Volatile private var mixerDumpWrittenForCall: Boolean = false
    @Volatile private var physicalMicParamsApplied: Boolean = false
    @Volatile private var lastMutedOutputCount: Int = 0
    @Volatile private var lastMutedMicCount: Int = 0
    @Volatile private var lastVerifiedMutedCount: Int = 0
    @Volatile private var lastRejectedControls: List<String> = emptyList()
    @Volatile private var lastUnmatchedHints: List<String> = emptyList()
    @Volatile private var vendorDiscoveryDone: Boolean = false
    @Volatile private var detectedSmartPaInfo: String = "Not scanned yet"
    private val vendorAutoDetectedControls = ConcurrentHashMap.newKeySet<String>()

    private val savedSystemSettings = ConcurrentHashMap<String, String>()
    // Key: (cardIndex, controlName) -> original value before we muted it
    private val savedMixerOriginals = ConcurrentHashMap<Pair<Int, String>, String>()
    // Key: (cardIndex, controlName) -> target mute value to continuously re-assert during call
    private val activeMixerMuteTargets = ConcurrentHashMap<Pair<Int, String>, String>()
    private val activeMixerOutputKeys = ConcurrentHashMap.newKeySet<Pair<Int, String>>()
    private val activeMixerMicKeys = ConcurrentHashMap.newKeySet<Pair<Int, String>>()

    @Volatile
    var lastRouteNote: String = "Normal phone audio"
        private set

    fun isVirtualPlugActive(): Boolean = virtualPlugActive.get() || headsetBroadcastSent.get()

    fun getTestMode(): SpeakerLeakTestMode = currentTestMode

    fun getMutedSpeakerCount(): Int = activeMixerOutputKeys.size

    fun getMutedMicCount(): Int = activeMixerMicKeys.size

    fun setTestMode(mode: SpeakerLeakTestMode) {
        currentTestMode = mode
    }

    /**
     * Switches the active speaker-leak test mode immediately.
     * If a call is active, restores mixer controls touched by the previous mode first
     * so each test runs cleanly in isolation with zero leftover mute contamination.
     */
    fun applyTestModeImmediately(
        scope: CoroutineScope,
        mode: SpeakerLeakTestMode,
        onApplied: () -> Unit = {}
    ) {
        val prevMode = currentTestMode
        currentTestMode = mode
        if (!engaged.get()) {
            onDiagnostic("Speaker Leak Test set to ${mode.title} (takes effect on next call).")
            onApplied()
            return
        }
        scope.launch(Dispatchers.IO) {
            if (prevMode != mode && RootShell.hasRoot()) {
                val tool = detectedMixerTool
                val dashD = mixerSupportsDashD
                val toRestore = savedMixerOriginals.toMap()
                savedMixerOriginals.clear()
                activeMixerMuteTargets.clear()
                activeMixerOutputKeys.clear()
                activeMixerMicKeys.clear()
                if (tool != null && toRestore.isNotEmpty()) {
                    val restoreCmd = buildString {
                        toRestore.forEach { (cardAndCtrl, origVal) ->
                            append(buildMixerSetCommand(tool, dashD, cardAndCtrl.first, cardAndCtrl.second, origVal))
                        }
                    }
                    if (restoreCmd.isNotBlank()) {
                        RootShell.exec(restoreCmd, timeoutMs = 8_000L)
                    }
                }
            }
            if (mode == SpeakerLeakTestMode.TEST_4_VENDOR_AUTO_DETECT) {
                vendorDiscoveryDone = false
            }
            audioManager?.let {
                applyFrameworkSilence(
                    it,
                    currentEnableVirtualHeadphone,
                    currentSilenceIncomingRing,
                    currentKeepUplinkUnmuted,
                    currentMuteAndroidMic
                )
            }
            // Restart watchdog so Test 3's faster cadence applies immediately
            watchdogJob?.cancel()
            watchdogJob = null
            ensureWatchdog(scope, muteHardware = true, enableVirtualHeadphone = currentEnableVirtualHeadphone)

            mixerScanPending.set(true)
            rescanMixerSync(currentSilenceIncomingRing)
            onDiagnostic("Switched live to ${mode.title} (${activeMixerOutputKeys.size} spk / ${activeMixerMicKeys.size} mic muted).")
            onApplied()
        }
    }

    @SuppressLint("PrivateApi")
    fun engageSilence(
        scope: CoroutineScope,
        muteHardware: Boolean,
        enableVirtualHeadphone: Boolean,
        silenceIncomingRing: Boolean = false,
        rescanHardwareMixer: Boolean = false,
        keepUplinkUnmuted: Boolean = true,
        muteAndroidMic: Boolean = false,
        uplinkUsesVoiceStream: Boolean = false
    ) {
        if (!muteHardware) return
        currentSilenceIncomingRing = silenceIncomingRing
        currentEnableVirtualHeadphone = enableVirtualHeadphone
        currentKeepUplinkUnmuted = keepUplinkUnmuted
        currentMuteAndroidMic = muteAndroidMic
        currentUplinkUsesVoiceStream = uplinkUsesVoiceStream
        val am = audioManager ?: return
        val firstEngage = engaged.compareAndSet(false, true)
        if (firstEngage) {
            mixerDumpWrittenForCall = false
        }
        val micTag = if (muteAndroidMic) "Android mic off" else "uplink open"

        runCatching {
            if (firstEngage) {
                savedVoiceCallVolume = am.getStreamVolume(AudioManager.STREAM_VOICE_CALL)
                savedDtmfVolume = am.getStreamVolume(AudioManager.STREAM_DTMF)
                savedRingVolume = am.getStreamVolume(AudioManager.STREAM_RING)
                savedNotificationVolume = am.getStreamVolume(AudioManager.STREAM_NOTIFICATION)
                savedMicMuteState = am.isMicrophoneMute
                @Suppress("DEPRECATION")
                savedSpeakerphoneState = am.isSpeakerphoneOn
            }
            applyFrameworkSilence(am, enableVirtualHeadphone, silenceIncomingRing, keepUplinkUnmuted, muteAndroidMic)
        }

        if (enableVirtualHeadphone && !virtualPlugActive.get()) {
            val plugged = setVirtualWiredHeadsetConnected(true)
            if (plugged) {
                virtualPlugActive.set(true)
                TelecomStateRegistry.setWiredHeadsetRoute()
                trySelectWiredCommunicationDevice(am)
                lastRouteNote = "Virtual wired headset (spk+mic) + hardware mixer mute · $micTag"
                onDiagnostic("Virtual 3.5mm wired headset engaged (out+in, $micTag).")
            }
        } else if (!enableVirtualHeadphone && (virtualPlugActive.get() || headsetBroadcastSent.get())) {
            detachVirtualHeadphone(scope)
        }

        if (enableVirtualHeadphone) {
            // Only FOR_MEDIA accepts FORCE_HEADPHONES on Android 14 (FOR_COMMUNICATION rejects it,
            // and 2/5 are actually FOR_RECORD / FOR_HDMI_SYSTEM_AUDIO in AOSP AudioSystem).
            if (setForceUse(FOR_MEDIA, FORCE_HEADPHONES)) forceMediaApplied = true
            trySelectWiredCommunicationDevice(am)
            TelecomStateRegistry.setWiredHeadsetRoute()
        }

        if (firstEngage) {
            snapshotAndApplyRootAsync(scope, silenceIncomingRing, enableVirtualHeadphone)
        } else if (rescanHardwareMixer) {
            mixerScanPending.set(true)
            rescanMixerAsync(scope, silenceIncomingRing)
        } else {
            applyRootSilenceAndReassertAsync(scope, silenceIncomingRing)
        }

        ensureWatchdog(scope, muteHardware, enableVirtualHeadphone)
    }

    /**
     * Called right when Telecom transitions to ACTIVE (and again 350ms later) so any
     * earpiece/speaker/PA control powered ON by the HAL after call setup gets muted immediately.
     */
    fun onCallBecameActive(
        scope: CoroutineScope,
        muteHardware: Boolean,
        enableVirtualHeadphone: Boolean,
        keepUplinkUnmuted: Boolean = true,
        muteAndroidMic: Boolean = false,
        uplinkUsesVoiceStream: Boolean = false
    ) {
        if (!muteHardware) return
        engageSilence(
            scope = scope,
            muteHardware = true,
            enableVirtualHeadphone = enableVirtualHeadphone,
            silenceIncomingRing = false,
            rescanHardwareMixer = true,
            keepUplinkUnmuted = keepUplinkUnmuted,
            muteAndroidMic = muteAndroidMic,
            uplinkUsesVoiceStream = uplinkUsesVoiceStream
        )
        activeRescanJob?.cancel()
        activeRescanJob = scope.launch(Dispatchers.IO) {
            for (waitMs in longArrayOf(50L, 150L, 300L, 600L, 1200L)) {
                delay(waitMs)
                if (!engaged.get()) break
                audioManager?.let {
                    applyFrameworkSilence(
                        it,
                        enableVirtualHeadphone,
                        false,
                        currentKeepUplinkUnmuted,
                        currentMuteAndroidMic
                    )
                }
                mixerScanPending.set(true)
                rescanMixerSync(silenceIncomingRing = false)
            }
        }
    }

    /**
     * Immediately re-locks routing when InCallService reports Telecom bounced back to
     * EARPIECE or SPEAKER mid-call.
     */
    fun enforceRouteGuard(
        scope: CoroutineScope,
        muteHardware: Boolean,
        keepUplinkUnmuted: Boolean = currentKeepUplinkUnmuted,
        muteAndroidMic: Boolean = currentMuteAndroidMic
    ) {
        if (!muteHardware || !engaged.get()) return
        currentKeepUplinkUnmuted = keepUplinkUnmuted
        currentMuteAndroidMic = muteAndroidMic
        val am = audioManager ?: return
        applyFrameworkSilence(
            am,
            currentEnableVirtualHeadphone,
            currentSilenceIncomingRing,
            keepUplinkUnmuted,
            muteAndroidMic
        )
        if (currentEnableVirtualHeadphone) {
            if (setForceUse(FOR_MEDIA, FORCE_HEADPHONES)) forceMediaApplied = true
            trySelectWiredCommunicationDevice(am)
            TelecomStateRegistry.setWiredHeadsetRoute()
        }
        mixerScanPending.set(true)
        rescanMixerAsync(scope, currentSilenceIncomingRing)
    }

    private fun applyFrameworkSilence(
        am: AudioManager,
        enableVirtualHeadphone: Boolean,
        silenceIncomingRing: Boolean,
        keepUplinkUnmuted: Boolean,
        muteAndroidMic: Boolean
    ) {
        runCatching {
            @Suppress("DEPRECATION")
            am.isSpeakerphoneOn = false
            TelecomStateRegistry.setSpeaker(false)
            val forceZeroMode = currentTestMode == SpeakerLeakTestMode.TEST_1_FORCE_VOLUME_ZERO
            val protectGlobalVoice = !forceZeroMode && keepUplinkUnmuted && currentUplinkUsesVoiceStream
            if (protectGlobalVoice) {
                // Only avoid global ADJUST_MUTE on STREAM_VOICE_CALL when uplink actually fell back
                // to USAGE_VOICE_COMMUNICATION. When USAGE_MEDIA is active, zero STREAM_VOICE_CALL hard!
                runCatching { am.adjustStreamVolume(AudioManager.STREAM_VOICE_CALL, AudioManager.ADJUST_UNMUTE, 0) }
                setStreamZeroWithoutGlobalMute(am, AudioManager.STREAM_VOICE_CALL)
            } else {
                zeroStream(am, AudioManager.STREAM_VOICE_CALL)
            }
            zeroStream(am, AudioManager.STREAM_DTMF)
            if (silenceIncomingRing) {
                zeroStream(am, AudioManager.STREAM_RING)
                zeroStream(am, AudioManager.STREAM_NOTIFICATION)
            }
            setVoiceDeviceVolumesZero(
                includeRing = silenceIncomingRing,
                keepUplinkUnmuted = keepUplinkUnmuted,
                protectGlobalVoice = protectGlobalVoice
            )
            setVoiceAttributesVolumeZero(includeRing = silenceIncomingRing)
            if (muteAndroidMic) {
                am.isMicrophoneMute = true
            } else if (am.isMicrophoneMute) {
                am.isMicrophoneMute = false
            }
            // Hint the HAL to turn off secondary/noise-cancel room mics without touching modem UL
            if (!physicalMicParamsApplied) {
                runCatching {
                    am.setParameters("dualmic_enabled=false")
                    am.setParameters("anc_enabled=false")
                }
                physicalMicParamsApplied = true
            }
            if (enableVirtualHeadphone) {
                TelecomStateRegistry.setWiredHeadsetRoute()
            }
        }
    }

    private fun setStreamZeroWithoutGlobalMute(am: AudioManager, stream: Int) {
        val minVol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching { am.getStreamMinVolume(stream) }.getOrDefault(0)
        } else {
            0
        }
        runCatching { am.setStreamVolume(stream, 0, 0) }
            .onFailure { runCatching { am.setStreamVolume(stream, minVol, 0) } }
    }

    private fun zeroStream(am: AudioManager, stream: Int) {
        setStreamZeroWithoutGlobalMute(am, stream)
        runCatching { am.adjustStreamVolume(stream, AudioManager.ADJUST_MUTE, 0) }
    }

    private fun trySelectWiredCommunicationDevice(am: AudioManager) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        runCatching {
            val devices = am.availableCommunicationDevices
            val target = devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET }
                ?: devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES }
            if (target != null) {
                if (am.communicationDevice?.id != target.id) {
                    if (am.setCommunicationDevice(target)) {
                        usedCommunicationDevice = true
                    }
                } else {
                    usedCommunicationDevice = true
                }
            }
        }
    }

    private fun ensureWatchdog(
        scope: CoroutineScope,
        muteHardware: Boolean,
        enableVirtualHeadphone: Boolean
    ) {
        if (watchdogJob?.isActive == true) return
        watchdogJob = scope.launch(Dispatchers.IO) {
            var ticks = 0
            while (isActive && engaged.get()) {
                val fastMode = currentTestMode == SpeakerLeakTestMode.TEST_3_LOCK_FREE_REMUTE
                delay(if (fastMode) 150L else 250L)
                if (!engaged.get() || !muteHardware) break
                val am = audioManager ?: break
                val forceZeroMode = currentTestMode == SpeakerLeakTestMode.TEST_1_FORCE_VOLUME_ZERO
                val protectGlobalVoice = !forceZeroMode && currentKeepUplinkUnmuted && currentUplinkUsesVoiceStream
                var volumeJumped = false
                runCatching {
                    @Suppress("DEPRECATION")
                    if (am.isSpeakerphoneOn) am.isSpeakerphoneOn = false
                    if (currentMuteAndroidMic) {
                        if (!am.isMicrophoneMute) am.isMicrophoneMute = true
                    } else if (am.isMicrophoneMute) {
                        am.isMicrophoneMute = false
                    }
                    if (forceZeroMode || am.getStreamVolume(AudioManager.STREAM_VOICE_CALL) > 0) {
                        if (protectGlobalVoice) {
                            setStreamZeroWithoutGlobalMute(am, AudioManager.STREAM_VOICE_CALL)
                        } else {
                            zeroStream(am, AudioManager.STREAM_VOICE_CALL)
                        }
                        volumeJumped = true
                    }
                    if (am.getStreamVolume(AudioManager.STREAM_DTMF) > 0) {
                        zeroStream(am, AudioManager.STREAM_DTMF)
                        volumeJumped = true
                    }
                    if (currentSilenceIncomingRing && am.getStreamVolume(AudioManager.STREAM_RING) > 0) {
                        zeroStream(am, AudioManager.STREAM_RING)
                        volumeJumped = true
                    }
                    if (enableVirtualHeadphone && (virtualPlugActive.get() || headsetBroadcastSent.get())) {
                        TelecomStateRegistry.setWiredHeadsetRoute()
                        if (setForceUse(FOR_MEDIA, FORCE_HEADPHONES)) forceMediaApplied = true
                        trySelectWiredCommunicationDevice(am)
                    }
                    setVoiceDeviceVolumesZero(
                        includeRing = currentSilenceIncomingRing,
                        keepUplinkUnmuted = currentKeepUplinkUnmuted,
                        protectGlobalVoice = protectGlobalVoice
                    )
                }
                ticks++
                // Re-scan every ~1s normally (or every ~0.6s in Test 3)
                val shouldFullRescan = mixerScanPending.compareAndSet(true, false) || (ticks % 4 == 0)
                if (shouldFullRescan) {
                    rescanMixerSync(currentSilenceIncomingRing)
                } else if (volumeJumped || remutePending.get() || ticks % 2 == 0) {
                    applyRootSilenceAndReassertSync(currentSilenceIncomingRing)
                }
            }
        }
    }

    fun restore(scope: CoroutineScope) {
        watchdogJob?.cancel()
        watchdogJob = null
        activeRescanJob?.cancel()
        activeRescanJob = null
        mixerScanPending.set(false)
        if (!engaged.compareAndSet(true, false)) {
            if (virtualPlugActive.get() || headsetBroadcastSent.get()) {
                detachVirtualHeadphone(scope)
            }
            return
        }

        val am = audioManager
        if (usedCommunicationDevice && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && am != null) {
            runCatching { am.clearCommunicationDevice() }
        }
        usedCommunicationDevice = false

        detachVirtualHeadphone(scope)
        if (forceMediaApplied) {
            setForceUse(FOR_MEDIA, FORCE_NONE)
            forceMediaApplied = false
        }

        val savedVoice = savedVoiceCallVolume
        val savedDtmf = savedDtmfVolume
        val savedRing = savedRingVolume
        val savedNotif = savedNotificationVolume
        val savedMute = savedMicMuteState
        val savedSpeaker = savedSpeakerphoneState
        val sysToRestore = savedSystemSettings.toMap()
        val mixerToRestore = savedMixerOriginals.toMap()
        val tool = detectedMixerTool
        val dashD = mixerSupportsDashD

        savedSystemSettings.clear()
        savedMixerOriginals.clear()
        activeMixerMuteTargets.clear()
        activeMixerOutputKeys.clear()
        activeMixerMicKeys.clear()

        runCatching {
            if (am != null) {
                runCatching { am.adjustStreamVolume(AudioManager.STREAM_VOICE_CALL, AudioManager.ADJUST_UNMUTE, 0) }
                savedVoice?.let {
                    runCatching { am.setStreamVolume(AudioManager.STREAM_VOICE_CALL, it, 0) }
                    restoreStreamDeviceVolume(AudioManager.STREAM_VOICE_CALL, it)
                }
                runCatching { am.adjustStreamVolume(AudioManager.STREAM_DTMF, AudioManager.ADJUST_UNMUTE, 0) }
                savedDtmf?.let {
                    runCatching { am.setStreamVolume(AudioManager.STREAM_DTMF, it, 0) }
                    restoreStreamDeviceVolume(AudioManager.STREAM_DTMF, it)
                }
                savedRing?.let {
                    runCatching { am.adjustStreamVolume(AudioManager.STREAM_RING, AudioManager.ADJUST_UNMUTE, 0) }
                    runCatching { am.setStreamVolume(AudioManager.STREAM_RING, it, 0) }
                    restoreStreamDeviceVolume(AudioManager.STREAM_RING, it)
                }
                savedNotif?.let {
                    runCatching { am.adjustStreamVolume(AudioManager.STREAM_NOTIFICATION, AudioManager.ADJUST_UNMUTE, 0) }
                    runCatching { am.setStreamVolume(AudioManager.STREAM_NOTIFICATION, it, 0) }
                    restoreStreamDeviceVolume(AudioManager.STREAM_NOTIFICATION, it)
                }
                runCatching {
                    val curMusic = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                    restoreStreamDeviceVolume(AudioManager.STREAM_MUSIC, curMusic)
                }
                runCatching { am.isMicrophoneMute = savedMute ?: false }
                if (physicalMicParamsApplied) {
                    physicalMicParamsApplied = false
                    runCatching {
                        am.setParameters("dualmic_enabled=true")
                        am.setParameters("anc_enabled=true")
                    }
                }
                @Suppress("DEPRECATION")
                if (savedSpeaker != null) {
                    am.isSpeakerphoneOn = savedSpeaker
                    TelecomStateRegistry.setSpeaker(savedSpeaker)
                }
            }
        }

        scope.launch(Dispatchers.IO) {
            runCatching {
                val cmd = buildString {
                    if (savedVoice != null) {
                        append("(cmd audio set-stream-volume 0 $savedVoice 0 2>/dev/null || ")
                        append("cmd media_session volume --stream 0 --set $savedVoice 2>/dev/null || ")
                        append("media volume --stream 0 --set $savedVoice 2>/dev/null); ")
                    }
                    if (savedDtmf != null) {
                        append("(cmd audio set-stream-volume 8 $savedDtmf 0 2>/dev/null || ")
                        append("cmd media_session volume --stream 8 --set $savedDtmf 2>/dev/null || ")
                        append("media volume --stream 8 --set $savedDtmf 2>/dev/null); ")
                    }
                    if (savedRing != null) {
                        append("(cmd audio set-stream-volume 2 $savedRing 0 2>/dev/null || ")
                        append("cmd media_session volume --stream 2 --set $savedRing 2>/dev/null || ")
                        append("media volume --stream 2 --set $savedRing 2>/dev/null); ")
                    }
                    sysToRestore.forEach { (key, value) ->
                        val safeKey = shQuote(key)
                        val safeVal = shQuote(value)
                        append("settings put system $safeKey $safeVal 2>/dev/null; ")
                    }
                    if (tool != null && mixerToRestore.isNotEmpty()) {
                        mixerToRestore.forEach { (cardAndCtrl, origVal) ->
                            append(buildMixerSetCommand(tool, dashD, cardAndCtrl.first, cardAndCtrl.second, origVal))
                        }
                    }
                }
                if (cmd.isNotBlank() && RootShell.hasRoot()) {
                    RootShell.exec(cmd)
                }
            }
        }

        savedVoiceCallVolume = null
        savedDtmfVolume = null
        savedRingVolume = null
        savedNotificationVolume = null
        savedMicMuteState = null
        savedSpeakerphoneState = null
        currentSilenceIncomingRing = false
        lastRouteNote = "Normal phone audio"
    }

    private fun detachVirtualHeadphone(scope: CoroutineScope) {
        if (virtualPlugActive.compareAndSet(true, false)) {
            setVirtualWiredHeadsetConnected(false)
            onDiagnostic("Virtual 3.5mm headset detached — normal audio restored.")
        }
        if (headsetBroadcastSent.compareAndSet(true, false)) {
            scope.launch(Dispatchers.IO) {
                if (RootShell.hasRoot()) {
                    RootShell.exec("am broadcast -a android.intent.action.HEADSET_PLUG --ei state 0 --ei microphone 1 --es name SimpleCall 2>/dev/null")
                }
            }
        }
    }

    private fun snapshotAndApplyRootAsync(
        scope: CoroutineScope,
        silenceIncomingRing: Boolean,
        enableVirtualHeadphone: Boolean
    ) {
        scope.launch(Dispatchers.IO) {
            if (!rootShellBusy.compareAndSet(false, true)) return@launch
            try {
                if (RootShell.hasRoot()) {
                    snapshotSystemVolumeKeys()
                    if (engaged.get()) {
                        applyRootSilenceAndReassertSync(silenceIncomingRing)
                        scanAndMuteHardwareMixersLocked(logSummary = true)
                        // Drain any ACTIVE transition scan that arrived while we were busy
                        while (engaged.get() && mixerScanPending.compareAndSet(true, false)) {
                            applyRootSilenceAndReassertSync(currentSilenceIncomingRing)
                            scanAndMuteHardwareMixersLocked(logSummary = false)
                        }
                    }
                }
                if (engaged.get()) {
                    if (enableVirtualHeadphone) {
                        val bRes = if (RootShell.hasRoot()) {
                            RootShell.exec("am broadcast -a android.intent.action.HEADSET_PLUG --ei state 1 --ei microphone 1 --es name SimpleCall")
                        } else {
                            RootCommandResult(-1, "")
                        }
                        if (bRes.ok && bRes.output.contains("Broadcast completed")) {
                            headsetBroadcastSent.set(true)
                            TelecomStateRegistry.setWiredHeadsetRoute()
                            audioManager?.let { trySelectWiredCommunicationDevice(it) }
                        }
                        val outMuted = activeMixerOutputKeys.size
                        val micMuted = activeMixerMicKeys.size
                        val routeStr = TelecomStateRegistry.currentAudioRouteLabel()
                        lastRouteNote = when {
                            outMuted > 0 || micMuted > 0 ->
                                "Hardware muted (${outMuted} spk, ${micMuted} mic) + virtual headset"
                            virtualPlugActive.get() && headsetBroadcastSent.get() ->
                                "Virtual wired headset (spk+mic) + root mute"
                            virtualPlugActive.get() ->
                                "Virtual wired headset route + root mute"
                            headsetBroadcastSent.get() ->
                                "Virtual headset signal + root mute"
                            else ->
                                "Strict root + software mute"
                        }
                        onDiagnostic("$lastRouteNote [route=$routeStr, mode=${audioManager?.mode ?: -1}, vol=${audioManager?.getStreamVolume(AudioManager.STREAM_VOICE_CALL) ?: -1}]")
                    } else {
                        val outMuted = activeMixerOutputKeys.size
                        val micMuted = activeMixerMicKeys.size
                        lastRouteNote = if (outMuted > 0 || micMuted > 0) {
                            "Hardware muted (${outMuted} spk, ${micMuted} mic)"
                        } else {
                            "Strict root + software mute"
                        }
                    }
                }
            } finally {
                rootShellBusy.set(false)
            }
        }
    }

    private fun rescanMixerAsync(scope: CoroutineScope, silenceIncomingRing: Boolean) {
        scope.launch(Dispatchers.IO) {
            rescanMixerSync(silenceIncomingRing)
        }
    }

    private fun rescanMixerSync(silenceIncomingRing: Boolean) {
        if (!rootShellBusy.compareAndSet(false, true)) {
            mixerScanPending.set(true)
            if (currentTestMode == SpeakerLeakTestMode.TEST_3_LOCK_FREE_REMUTE) {
                remutePending.set(true)
            }
            return
        }
        try {
            var keepScanning = true
            var first = true
            while (keepScanning && engaged.get() && RootShell.hasRoot()) {
                mixerScanPending.set(false)
                remutePending.set(false)
                applyRootSilenceAndReassertSync(if (first) silenceIncomingRing else currentSilenceIncomingRing)
                scanAndMuteHardwareMixersLocked(logSummary = false)
                first = false
                keepScanning = mixerScanPending.get() ||
                    (currentTestMode == SpeakerLeakTestMode.TEST_3_LOCK_FREE_REMUTE && remutePending.get())
            }
        } finally {
            rootShellBusy.set(false)
        }
    }

    private fun applyRootSilenceAndReassertAsync(scope: CoroutineScope, silenceIncomingRing: Boolean) {
        scope.launch(Dispatchers.IO) {
            if (!rootShellBusy.compareAndSet(false, true)) {
                if (currentTestMode == SpeakerLeakTestMode.TEST_3_LOCK_FREE_REMUTE) {
                    remutePending.set(true)
                }
                return@launch
            }
            try {
                do {
                    remutePending.set(false)
                    applyRootSilenceAndReassertSync(silenceIncomingRing)
                } while (
                    engaged.get() &&
                    currentTestMode == SpeakerLeakTestMode.TEST_3_LOCK_FREE_REMUTE &&
                    remutePending.get()
                )
            } finally {
                rootShellBusy.set(false)
            }
        }
    }

    private fun snapshotSystemVolumeKeys() {
        runCatching {
            val res = RootShell.exec("settings list system 2>/dev/null")
            if (!res.ok || res.output.isBlank()) return
            val staticKeys = setOf(
                "volume_voice",
                "volume_voice_earpiece",
                "volume_voice_speaker",
                "volume_voice_headset",
                "volume_voice_headphone",
                "volume_voice_bt_a2dp",
                "volume_voice_usb_headset",
                "volume_dtmf",
                "volume_dtmf_earpiece",
                "volume_dtmf_speaker",
                "volume_dtmf_headset",
                "volume_ring_speaker",
                "volume_ring_earpiece"
            )
            for (line in res.output.lines()) {
                val idx = line.indexOf('=')
                if (idx <= 0) continue
                val key = line.substring(0, idx).trim()
                val value = line.substring(idx + 1).trim()
                val matches = key in staticKeys ||
                    key.startsWith("volume_voice_") ||
                    key.startsWith("volume_dtmf_") ||
                    key.startsWith("volume_ring_")
                if (matches && value.isNotEmpty() && value != "null" && value.all { it.isDigit() }) {
                    savedSystemSettings.putIfAbsent(key, value)
                }
            }
        }
    }

    private fun applyRootSilenceAndReassertSync(silenceIncomingRing: Boolean) {
        runCatching {
            if (!RootShell.hasRoot()) return
            val tool = detectedMixerTool
            val dashD = mixerSupportsDashD
            val forceZeroMode = currentTestMode == SpeakerLeakTestMode.TEST_1_FORCE_VOLUME_ZERO
            val protectGlobalVoice = !forceZeroMode && currentKeepUplinkUnmuted && currentUplinkUsesVoiceStream
            val cmd = buildString {
                if (!protectGlobalVoice) {
                    append("(cmd audio set-stream-volume 0 0 0 2>/dev/null || ")
                    append("cmd media_session volume --stream 0 --set 0 2>/dev/null || ")
                    append("media volume --stream 0 --set 0 2>/dev/null); ")
                    append("settings put system volume_voice 0 2>/dev/null; ")
                }
                if (forceZeroMode) {
                    append("settings put system volume_voice_bluetooth_sco 0 2>/dev/null; ")
                    append("settings put system volume_voice_usb_headset 0 2>/dev/null; ")
                }
                append("(cmd audio set-stream-volume 8 0 0 2>/dev/null || ")
                append("cmd media_session volume --stream 8 --set 0 2>/dev/null || ")
                append("media volume --stream 8 --set 0 2>/dev/null); ")
                append("settings put system volume_voice_earpiece 0 2>/dev/null; ")
                append("settings put system volume_voice_speaker 0 2>/dev/null; ")
                append("settings put system volume_voice_headset 0 2>/dev/null; ")
                append("settings put system volume_voice_headphone 0 2>/dev/null; ")
                append("settings put system volume_dtmf 0 2>/dev/null; ")
                append("settings put system volume_dtmf_speaker 0 2>/dev/null; ")
                append("settings put system volume_dtmf_earpiece 0 2>/dev/null; ")
                savedSystemSettings.keys.forEach { k ->
                    val isGlobalVoiceKey = k == "volume_voice"
                    if (k.startsWith("volume_dtmf") || (k.startsWith("volume_voice") && (!protectGlobalVoice || !isGlobalVoiceKey))) {
                        append("settings put system ${shQuote(k)} 0 2>/dev/null; ")
                    } else if (silenceIncomingRing && k.startsWith("volume_ring")) {
                        append("settings put system ${shQuote(k)} 0 2>/dev/null; ")
                    }
                }
                if (silenceIncomingRing) {
                    append("(cmd audio set-stream-volume 2 0 0 2>/dev/null || ")
                    append("cmd media_session volume --stream 2 --set 0 2>/dev/null || ")
                    append("media volume --stream 2 --set 0 2>/dev/null); ")
                    append("settings put system volume_ring_speaker 0 2>/dev/null; ")
                    append("settings put system volume_ring_earpiece 0 2>/dev/null; ")
                }
                if (tool != null && activeMixerMuteTargets.isNotEmpty()) {
                    activeMixerMuteTargets.forEach { (cardAndCtrl, muteVal) ->
                        append(buildMixerSetCommand(tool, dashD, cardAndCtrl.first, cardAndCtrl.second, muteVal))
                    }
                }
            }
            if (cmd.isNotBlank()) {
                RootShell.exec(cmd, timeoutMs = 8_000L)
            }
        }
    }

    // MARK: - Deep Multi-Card ALSA Hardware Mixer Discovery & Muting

    private fun scanAndMuteHardwareMixersLocked(logSummary: Boolean) {
        runCatching {
            if (!RootShell.hasRoot()) return
            if (currentTestMode == SpeakerLeakTestMode.TEST_4_VENDOR_AUTO_DETECT && !vendorDiscoveryDone) {
                discoverVendorAudioControlsReadOnly()
            }
            val tool = resolveMixerTool() ?: run {
                if (logSummary) onDiagnostic("Mixer: neither tinymix nor amixer found — relying on root volume + virtual headset.")
                return
            }
            val cards = discoverSoundCards()
            val newlyMutedOut = mutableListOf<String>()
            val newlyMutedMic = mutableListOf<String>()
            val candidateHints = mutableListOf<String>()
            val muteCmd = StringBuilder()

            for (card in cards) {
                if (tool.endsWith("amixer")) {
                    scanAmixerCard(tool, card, newlyMutedOut, newlyMutedMic, muteCmd, candidateHints)
                } else {
                    scanTinymixCard(tool, card, newlyMutedOut, newlyMutedMic, muteCmd, candidateHints)
                }
            }

            if (muteCmd.isNotEmpty() && engaged.get()) {
                val execRes = RootShell.exec(muteCmd.toString(), timeoutMs = 10_000L)
                if (isBundledTrrnMixer && execRes.output.isNotBlank()) {
                    var okCount = 0
                    val rejected = mutableListOf<String>()
                    for (line in execRes.output.lines()) {
                        val trimmed = line.trim()
                        if (trimmed.startsWith("OK:")) {
                            okCount++
                        } else if (trimmed.startsWith("ERR:") || trimmed.startsWith("MISMATCH:")) {
                            rejected.add(trimmed.take(72))
                        }
                    }
                    lastVerifiedMutedCount = okCount
                    lastRejectedControls = rejected.take(10)
                    if (rejected.isNotEmpty() && logSummary) {
                        onDiagnostic("Mixer rejected/reverted (${rejected.size}): ${rejected.take(3).joinToString(" | ")}")
                    }
                }
                val outTotal = activeMixerOutputKeys.size
                val micTotal = activeMixerMicKeys.size
                val preview = (newlyMutedOut.take(5) + newlyMutedMic.take(5)).joinToString(", ")
                val extra = (newlyMutedOut.size + newlyMutedMic.size) - (minOf(newlyMutedOut.size, 5) + minOf(newlyMutedMic.size, 5))
                val suffix = if (extra > 0) " (+$extra more)" else ""
                val verifyTag = if (isBundledTrrnMixer) " [verified=$lastVerifiedMutedCount, err=${lastRejectedControls.size}]" else ""
                onDiagnostic("Muted +${newlyMutedOut.size} spk / +${newlyMutedMic.size} mic controls ($outTotal spk, $micTotal mic locked)$verifyTag: $preview$suffix")
                lastRouteNote = "Hardware muted (${outTotal} spk, ${micTotal} mic) + virtual headset"
            } else if (logSummary) {
                val outTotal = activeMixerOutputKeys.size
                val micTotal = activeMixerMicKeys.size
                val toolName = if (isBundledTrrnMixer) "built-in ALSA ioctl" else tool.substringAfterLast('/')
                onDiagnostic("Mixer check ($toolName, hw=${Build.MODEL}/${Build.HARDWARE}, cards=${cards.joinToString(",")}) — $outTotal spk / $micTotal mic locked silent.")
                if ((outTotal == 0 || micTotal == 0) && candidateHints.isNotEmpty()) {
                    onDiagnostic("Unmatched mixer hints: ${candidateHints.take(12).joinToString(", ")}")
                }
            }

            lastMutedOutputCount = activeMixerOutputKeys.size
            lastMutedMicCount = activeMixerMicKeys.size
            lastUnmatchedHints = candidateHints.take(18)

            if ((activeMixerOutputKeys.isEmpty() || activeMixerMicKeys.isEmpty()) && !mixerDumpWrittenForCall) {
                mixerDumpWrittenForCall = true
                val dumpCmd = if (tool.endsWith("amixer")) {
                    cards.joinToString("; ") { c -> "${shQuote(tool)} -c $c contents 2>/dev/null" }
                } else if (mixerSupportsDashD) {
                    cards.joinToString("; ") { c -> "${shQuote(tool)} -D $c 2>/dev/null" }
                } else {
                    "${shQuote(tool)} 2>/dev/null"
                }
                RootShell.exec("($dumpCmd) | head -n 600 > /data/local/tmp/simplecall_mixer_dump.txt 2>/dev/null", timeoutMs = 6_000L)
            }
        }
    }

    /**
     * Builds a short human-readable summary of locked hardware speaker & mic controls
     * and any unmatched candidates to help diagnose tricky ROMs.
     */
    fun getDiagnosticsSummary(): String {
        val outList = activeMixerOutputKeys.take(10).joinToString(", ") { "c${it.first}:${it.second}" }
        val micList = activeMixerMicKeys.take(10).joinToString(", ") { "c${it.first}:${it.second}" }
        val hints = lastUnmatchedHints.take(10).joinToString(", ")
        return buildString {
            append("Model: ${Build.MODEL} (${Build.HARDWARE})\n")
            append("Test Mode: ${currentTestMode.title}\n")
            append("Mixer Tool: ${detectedMixerTool?.let { if (isBundledTrrnMixer) "built-in ALSA ($it)" else it } ?: "Not resolved yet"}\n")
            append("SmartPA Info: $detectedSmartPaInfo\n")
            append("Route: $lastRouteNote\n")
            append("Speaker mixers muted: ${activeMixerOutputKeys.size.coerceAtLeast(lastMutedOutputCount)}")
            if (outList.isNotEmpty()) append(" [$outList]")
            append("\n")
            append("Mic mixers muted: ${activeMixerMicKeys.size.coerceAtLeast(lastMutedMicCount)}")
            if (micList.isNotEmpty()) append(" [$micList]")
            append("\n")
            if (isBundledTrrnMixer) {
                append("Verified writes: $lastVerifiedMutedCount, Rejected: ${lastRejectedControls.size}\n")
                if (lastRejectedControls.isNotEmpty()) {
                    append("Rejected details: ${lastRejectedControls.take(5).joinToString(" | ")}\n")
                }
            }
            if (vendorAutoDetectedControls.isNotEmpty()) {
                append("Vendor discovered: ${vendorAutoDetectedControls.take(15).joinToString(", ")}\n")
            }
            if (hints.isNotEmpty()) append("Unmatched hints: $hints\n")
            append("Full dump path: /data/local/tmp/simplecall_mixer_dump.txt")
        }
    }

    /**
     * Read-only root discovery for Test 4: inspects SmartPA drivers and /vendor/etc audio XMLs
     * to find exact speaker/receiver/earpiece mixer control names on the Infinix X6833B.
     */
    private fun discoverVendorAudioControlsReadOnly() {
        vendorDiscoveryDone = true
        runCatching {
            val driverRes = RootShell.exec(
                "ls /sys/bus/i2c/drivers 2>/dev/null | grep -iE 'aw8|aw_|fs1|sia|tfa|tas|cs35|rt55|smartpa|spk|amp' || true; " +
                    "ls /sys/module 2>/dev/null | grep -iE 'aw8|aw_|fs1|sia|tfa|tas|cs35|rt55|smartpa|mt6366|mt6789' || true",
                timeoutMs = 5_000L
            )
            val hits = driverRes.output.lines().map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            detectedSmartPaInfo = if (hits.isNotEmpty()) hits.joinToString(", ") else "No SmartPA name matched"

            val xmlRes = RootShell.exec(
                "grep -rhiE 'ctl name=\"[^\"]*(rcv|ear|handset|spk|speaker|smartpa|aw_|aw8|fs1|sia|amp|adda_dl|lol|hpl|hpr)[^\"]*\"' " +
                    "/vendor/etc/mixer_paths*.xml /vendor/etc/audio_device.xml /vendor/etc/audio_param/*.xml 2>/dev/null | head -n 160",
                timeoutMs = 6_000L
            )
            val nameRegex = Regex("ctl\\s+name=\"([^\"]+)\"")
            var added = 0
            for (m in nameRegex.findAll(xmlRes.output)) {
                val ctrl = m.groupValues[1].trim()
                val low = ctrl.lowercase()
                val isInputOrUnsafe = listOf("mic", "adc", "dmic", "amic", "tx", "ul_", "_ul", "uplink", "record", "capture", "loopback")
                    .any { low.contains(it) }
                if (!isInputOrUnsafe && ctrl.isNotEmpty()) {
                    vendorAutoDetectedControls.add(low)
                    added++
                }
            }
            onDiagnostic("Vendor scan: SmartPA=[$detectedSmartPaInfo], found $added speaker/earpiece mixer names.")
        }
    }

    /**
     * Builds an uncapped read-only sound diagnostic text ready to copy/paste for analysis.
     */
    fun buildFullAudioDiagnosticsDump(): String {
        if (!RootShell.hasRoot()) {
            return "Root access is required to read your phone's sound switch list.\n" + getDiagnosticsSummary()
        }
        val tool = resolveMixerTool()
        val cards = discoverSoundCards()
        val sb = StringBuilder()
        sb.appendLine("=== Simple Call Full Sound Diagnostic ===")
        sb.appendLine("Model: ${Build.MODEL} (${Build.DEVICE} / ${Build.HARDWARE})")
        sb.appendLine("Android: ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
        sb.appendLine("Build: ${Build.DISPLAY}")
        sb.appendLine("Active Test Mode: ${currentTestMode.title}")
        sb.appendLine("Muted now: ${activeMixerOutputKeys.size} spk / ${activeMixerMicKeys.size} mic")
        sb.appendLine("Route: $lastRouteNote")
        sb.appendLine()

        val metaCmd = """
            echo "--- /proc/asound/cards ---"
            cat /proc/asound/cards 2>/dev/null
            echo "--- /proc/asound/pcm ---"
            cat /proc/asound/pcm 2>/dev/null
            echo "--- SmartPA drivers (i2c/module) ---"
            ls /sys/bus/i2c/drivers 2>/dev/null | grep -iE 'aw|fs1|sia|tfa|tas|cs35|rt55|pa|spk|amp|aud' || true
            ls /sys/module 2>/dev/null | grep -iE 'aw|fs1|sia|tfa|tas|cs35|rt55|smartpa|mt6366|mt6789|snd_soc' || true
            echo "--- Vendor audio XML files ---"
            ls /vendor/etc/*audio* /vendor/etc/*mixer* 2>/dev/null || true
            echo "--- Vendor speaker/RCV kctls ---"
            grep -rhiE 'ctl name="[^"]*(rcv|ear|handset|spk|speaker|smartpa|aw|fs1|sia|tfa|tas|amp|adda_dl|lol|hpl|hpr)[^"]*"' /vendor/etc/mixer_paths*.xml /vendor/etc/audio_device.xml /vendor/etc/audio_param/*.xml 2>/dev/null | sort -u | head -n 200 || true
        """.trimIndent()
        val metaRes = RootShell.exec(metaCmd, timeoutMs = 8_000L)
        sb.appendLine(metaRes.output)
        sb.appendLine()

        if (tool != null) {
            sb.appendLine("--- Full Mixer Output ($tool, cards=${cards.joinToString(",")}) ---")
            for (c in cards) {
                val listCmd = if (tool.endsWith("amixer")) {
                    "${shQuote(tool)} -c $c contents 2>/dev/null"
                } else if (mixerSupportsDashD) {
                    "${shQuote(tool)} -D $c 2>/dev/null"
                } else {
                    if (c != 0) continue
                    "${shQuote(tool)} 2>/dev/null"
                }
                val mixRes = RootShell.exec(listCmd, timeoutMs = 10_000L)
                sb.appendLine("### Card $c ###")
                sb.appendLine(mixRes.output)
            }
        } else {
            sb.appendLine("No tinymix/amixer binary found.")
        }
        return sb.toString()
    }

    /**
     * Collects a comprehensive read-only audio chip, SmartPA, ALSA mixer, ASoc DAPM,
     * vendor XML, framework policy, and kernel diagnostic report suitable for exporting
     * from the paired iPhone directly to iOS Files (.txt).
     */
    fun buildDeepAudioChipDiagnosticsReport(
        callStateLabel: String,
        inCall: Boolean,
        captureTag: String
    ): String {
        val sb = StringBuilder(256 * 1024)
        val hasRoot = RootShell.hasRoot()
        val nowIso = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", java.util.Locale.US)
            .format(java.util.Date())

        fun section(title: String) {
            sb.appendLine()
            sb.appendLine("================================================================")
            sb.appendLine("SECTION: $title")
            sb.appendLine("================================================================")
        }

        sb.appendLine("################################################################")
        sb.appendLine("# SIMPLE CALL — FULL ANDROID AUDIO CHIP DIAGNOSTIC REPORT")
        sb.appendLine("################################################################")
        sb.appendLine("Captured At: $nowIso")
        sb.appendLine("Capture Tag: $captureTag")
        sb.appendLine("In Call At Capture: $inCall ($callStateLabel)")
        sb.appendLine("Root Available: $hasRoot")
        sb.appendLine("Manufacturer: ${Build.MANUFACTURER}")
        sb.appendLine("Brand: ${Build.BRAND}")
        sb.appendLine("Model: ${Build.MODEL}")
        sb.appendLine("Device: ${Build.DEVICE}")
        sb.appendLine("Product: ${Build.PRODUCT}")
        sb.appendLine("Hardware: ${Build.HARDWARE}")
        sb.appendLine("Board: ${Build.BOARD}")
        sb.appendLine("Supported ABIs: ${Build.SUPPORTED_ABIS.joinToString(", ")}")
        sb.appendLine("Android: ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
        sb.appendLine("Build Display: ${Build.DISPLAY}")
        sb.appendLine("Fingerprint: ${Build.FINGERPRINT}")

        // 1. Live Router & AudioManager State
        section("1. PLATFORM, ROUTER & AUDIOMANAGER STATE")
        sb.appendLine("Engaged: ${engaged.get()}")
        sb.appendLine("Virtual Plug Active: ${virtualPlugActive.get()} (broadcastSent=${headsetBroadcastSent.get()})")
        sb.appendLine("Test Mode: ${currentTestMode.title}")
        sb.appendLine("Route Note: $lastRouteNote")
        sb.appendLine("Detected SmartPA Info: $detectedSmartPaInfo")
        sb.appendLine("Muted Speaker Controls (${activeMixerOutputKeys.size}): ${activeMixerOutputKeys.joinToString(", ") { "c${it.first}:${it.second}" }}")
        sb.appendLine("Muted Mic Controls (${activeMixerMicKeys.size}): ${activeMixerMicKeys.joinToString(", ") { "c${it.first}:${it.second}" }}")
        sb.appendLine("Vendor Auto-Detected Controls (${vendorAutoDetectedControls.size}): ${vendorAutoDetectedControls.take(120).joinToString(", ")}")
        if (lastUnmatchedHints.isNotEmpty()) {
            sb.appendLine("Unmatched Hints: ${lastUnmatchedHints.joinToString(", ")}")
        }
        audioManager?.let { am ->
            runCatching {
                sb.appendLine("AudioManager.mode: ${am.mode}")
                @Suppress("DEPRECATION")
                val speakerOn = am.isSpeakerphoneOn
                @Suppress("DEPRECATION")
                val wiredHeadsetOn = am.isWiredHeadsetOn
                sb.appendLine("AudioManager.isSpeakerphoneOn: $speakerOn")
                sb.appendLine("AudioManager.isMicrophoneMute: ${am.isMicrophoneMute}")
                sb.appendLine("AudioManager.isBluetoothScoOn: ${am.isBluetoothScoOn}")
                sb.appendLine("AudioManager.isWiredHeadsetOn: $wiredHeadsetOn")
                val streams = listOf(
                    "VOICE_CALL" to AudioManager.STREAM_VOICE_CALL,
                    "RING" to AudioManager.STREAM_RING,
                    "MUSIC" to AudioManager.STREAM_MUSIC,
                    "ALARM" to AudioManager.STREAM_ALARM,
                    "NOTIFICATION" to AudioManager.STREAM_NOTIFICATION,
                    "DTMF" to AudioManager.STREAM_DTMF,
                    "SYSTEM" to AudioManager.STREAM_SYSTEM
                )
                for ((name, stream) in streams) {
                    val cur = am.getStreamVolume(stream)
                    val max = am.getStreamMaxVolume(stream)
                    val min = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) am.getStreamMinVolume(stream) else -1
                    sb.appendLine("Stream $name: $cur (min=$min, max=$max)")
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val commDev = am.communicationDevice
                    sb.appendLine("Communication Device: ${commDev?.let { "${it.type} (${it.productName}, addr=${it.address})" } ?: "none"}")
                }
                val outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                sb.appendLine("Output Devices (${outputs.size}):")
                for (d in outputs) {
                    sb.appendLine("  OUT id=${d.id} type=${d.type} name='${d.productName}' addr='${d.address}'")
                }
                val inputs = am.getDevices(AudioManager.GET_DEVICES_INPUTS)
                sb.appendLine("Input Devices (${inputs.size}):")
                for (d in inputs) {
                    sb.appendLine("  IN id=${d.id} type=${d.type} name='${d.productName}' addr='${d.address}'")
                }
            }
        }

        if (!hasRoot) {
            section("ROOT UNAVAILABLE")
            sb.appendLine("Root permission was not granted on Android.")
            sb.appendLine("Hardware mixers, SmartPA I2C nodes, vendor XMLs, debugfs DAPM, and kernel logs require root.")
            return sb.toString()
        }

        // System properties related to audio / platform / SmartPA / modem
        runCatching {
            val propsRes = RootShell.exec(
                "getprop | grep -iE 'audio|vendor\\.audio|ro\\.hardware|ro\\.board|ro\\.soc|ro\\.product\\.device|ro\\.mediatek|ro\\.vendor\\.mtk|mtk|qcom|smartpa|aw8|aw_|fs1|sia|tfa|tas|codec|sound|ril|telephony|persist\\.vendor\\.audio|persist\\.sys\\.audio' | sort",
                timeoutMs = 8_000L
            )
            sb.appendLine("--- Audio & Platform Properties ---")
            sb.appendLine(propsRes.output.take(40_000))
        }

        // 2. Sound Cards, PCM, I2C Bus, SmartPA Drivers, Firmware & ASoc DAPM
        section("2. SOUND CARDS, PCM, I2C SMARTPA & ASOC DAPM")
        runCatching {
            val hwCmd = """
                echo "--- /proc/asound/cards ---"
                cat /proc/asound/cards 2>/dev/null || true
                echo "--- /proc/asound/pcm ---"
                cat /proc/asound/pcm 2>/dev/null || true
                echo "--- /proc/asound/devices ---"
                cat /proc/asound/devices 2>/dev/null || true
                echo "--- /proc/asound/modules ---"
                cat /proc/asound/modules 2>/dev/null || true
                echo "--- /proc/asound/version ---"
                cat /proc/asound/version 2>/dev/null || true
                echo "--- I2C Devices (bus/name/driver) ---"
                for d in /sys/bus/i2c/devices/*; do
                    [ -e "${'$'}d" ] || continue
                    nm="${'$'}(cat "${'$'}d/name" 2>/dev/null)"
                    drv="${'$'}(basename "${'$'}(readlink "${'$'}d/driver" 2>/dev/null)" 2>/dev/null)"
                    mod="${'$'}(cat "${'$'}d/modalias" 2>/dev/null)"
                    echo "${'$'}(basename "${'$'}d") | name=${'$'}nm | driver=${'$'}drv | modalias=${'$'}mod"
                done
                echo "--- SmartPA / Audio I2C Drivers ---"
                ls -la /sys/bus/i2c/drivers 2>/dev/null | grep -iE 'aw|fs1|sia|tfa|tas|cs35|rt55|pa|spk|rcv|amp|aud|codec|mt63|pmic|snd' || true
                echo "--- Kernel Audio / Codec / SmartPA Modules ---"
                ls /sys/module 2>/dev/null | grep -iE 'aw|fs1|sia|tfa|tas|cs35|rt55|smartpa|mt6366|mt6789|mt6|snd_soc|afe|audio|codec|spk|rcv|amp|scp|adsp|ccci' | sort || true
                echo "--- SmartPA / Audio Sysfs Nodes ---"
                ls -d /sys/bus/i2c/devices/* /sys/class/sound/* 2>/dev/null | head -n 120 || true
                echo "--- SmartPA / Audio Firmware Files ---"
                ls -la /vendor/firmware /vendor/etc/firmware 2>/dev/null | grep -iE 'aw|fs1|fsm|sia|tfa|tas|smartpa|spk|acf|cnt|audio|adsp|scp' | head -n 100 || true
                echo "--- Loaded Audio HAL Libraries ---"
                ls -la /vendor/lib64/hw/audio*.so /vendor/lib/hw/audio*.so /vendor/lib64/*smartpa*.so /vendor/lib64/*fsm*.so /vendor/lib64/*aw*.so /vendor/lib64/libaudio*.so 2>/dev/null | head -n 100 || true
                echo "--- Active Magisk Modules ---"
                for m in /data/adb/modules/*; do
                    [ -d "${'$'}m" ] || continue
                    echo "MODULE: ${'$'}(basename "${'$'}m") (disabled=${'$'}([ -f "${'$'}m/disable" ] && echo yes || echo no))"
                    cat "${'$'}m/module.prop" 2>/dev/null || true
                done
            """.trimIndent()
            val hwRes = RootShell.exec(hwCmd, timeoutMs = 15_000L)
            sb.appendLine(hwRes.output.take(120_000))
        }

        // ASoc DAPM Power Widgets (shows exactly which physical amp / speaker / earpiece is ON!)
        runCatching {
            val dapmCmd = """
                echo "--- ASoc DebugFS Tree ---"
                if [ -d /sys/kernel/debug/asoc ]; then
                    echo "Cards: ${'$'}(ls /sys/kernel/debug/asoc 2>/dev/null)"
                    echo "--- ASoc Components ---"
                    cat /sys/kernel/debug/asoc/components 2>/dev/null | head -n 200 || true
                    echo "--- ASoc DAIs ---"
                    cat /sys/kernel/debug/asoc/dais 2>/dev/null | head -n 200 || true
                    for f in ${'$'}(find /sys/kernel/debug/asoc -maxdepth 4 -type f 2>/dev/null | grep -iE 'dapm|bias|pop|spk|rcv|ear|pa|amp|reg' | head -n 45); do
                        echo ">>> DAPM_FILE: ${'$'}f <<<"
                        cat "${'$'}f" 2>/dev/null | head -n 180 || true
                    done
                else
                    echo "/sys/kernel/debug/asoc not mounted"
                fi
                echo "--- SmartPA / Speaker I2C Sysfs Values ---"
                for f in ${'$'}(find /sys/bus/i2c/devices /sys/class -maxdepth 4 -type f 2>/dev/null | grep -iE 'aw8|aw_pa|fs1|sia|tfa|tas|smartpa|spk_mode|pa_enable|pa_status|rcv' | head -n 40); do
                    case "${'$'}f" in
                        *uevent*|*power/*) continue ;;
                    esac
                    echo ">>> SYSFS: ${'$'}f = ${'$'}(cat "${'$'}f" 2>/dev/null | head -n 25 | tr '\n' ' ') <<<"
                done
            """.trimIndent()
            val dapmRes = RootShell.exec(dapmCmd, timeoutMs = 12_000L)
            sb.appendLine("--- ASoc DAPM Power Widgets & SmartPA State ---")
            sb.appendLine(dapmRes.output.take(150_000))
        }

        // 3. Uncapped Hardware Mixers (tinymix / amixer across EVERY card)
        val tool = resolveMixerTool()
        val cards = discoverSoundCards()
        section("3. FULL HARDWARE MIXER CONTROLS (${tool ?: "none"}, cards=${cards.joinToString(",")})")
        if (tool != null) {
            for (c in cards) {
                val listCmd = if (tool.endsWith("amixer")) {
                    "${shQuote(tool)} -c $c contents 2>/dev/null"
                } else if (mixerSupportsDashD) {
                    "${shQuote(tool)} -D $c 2>/dev/null"
                } else {
                    if (c != 0) continue
                    "${shQuote(tool)} 2>/dev/null"
                }
                val mixRes = RootShell.exec(listCmd, timeoutMs = 12_000L)
                sb.appendLine("### Card $c ###")
                sb.appendLine(mixRes.output.take(220_000))
                sb.appendLine()
            }
        } else {
            sb.appendLine("No tinymix/amixer binary found on device.")
        }

        // 4. Vendor Audio XMLs & Config Files
        section("4. VENDOR AUDIO XMLS & POLICY CONFIGS")
        runCatching {
            val listCmd = """
                echo "--- Vendor/ODM Audio Config Files ---"
                ls -la /vendor/etc/*audio* /vendor/etc/*mixer* /odm/etc/*audio* /odm/etc/*mixer* /vendor/etc/audio_param 2>/dev/null | head -n 200 || true
                echo "--- Audio XML kctls (speaker/rcv/ear/amp/pa/dl) ---"
                grep -rhiE 'ctl name="[^"]*(rcv|ear|handset|spk|speaker|smartpa|aw|fs1|sia|tfa|tas|amp|adda_dl|lol|hpl|hpr|dl_|ul_|voice|call|speech)[^"]*"' /vendor/etc/mixer_paths*.xml /vendor/etc/audio_device.xml /vendor/etc/audio_param/*.xml /odm/etc/mixer_paths*.xml 2>/dev/null | sort -u | head -n 350 || true
            """.trimIndent()
            val listRes = RootShell.exec(listCmd, timeoutMs = 10_000L)
            sb.appendLine(listRes.output.take(100_000))

            // Dump full contents of key routing XMLs (bounded per file so report stays snappy)
            val xmlTargets = RootShell.exec(
                "ls /vendor/etc/mixer_paths*.xml /vendor/etc/audio_device.xml /vendor/etc/audio_policy_configuration.xml /vendor/etc/audio_policy_volumes*.xml /vendor/etc/audio_effects*.xml /odm/etc/mixer_paths*.xml /odm/etc/audio_device.xml 2>/dev/null | sort -u | head -n 12",
                timeoutMs = 5_000L
            ).output.lines().map { it.trim() }.filter { it.startsWith("/") }

            for (path in xmlTargets) {
                val fileRes = RootShell.exec("head -c 65536 ${shQuote(path)} 2>/dev/null", timeoutMs = 6_000L)
                if (fileRes.output.isNotBlank()) {
                    sb.appendLine()
                    sb.appendLine("--- FILE: $path (first 64KB) ---")
                    sb.appendLine(fileRes.output)
                }
            }
        }

        // 5. Runtime Audio Framework Dumps (dumpsys audio / flinger / policy)
        section("5. RUNTIME AUDIO FRAMEWORK (DUMPSYS)")
        runCatching {
            val dsAudio = RootShell.exec("dumpsys audio 2>/dev/null | head -n 320", timeoutMs = 8_000L)
            sb.appendLine("--- dumpsys audio (head 320) ---")
            sb.appendLine(dsAudio.output.take(60_000))
        }
        runCatching {
            val dsFlinger = RootShell.exec("dumpsys media.audio_flinger 2>/dev/null | head -n 320", timeoutMs = 8_000L)
            sb.appendLine()
            sb.appendLine("--- dumpsys media.audio_flinger (head 320) ---")
            sb.appendLine(dsFlinger.output.take(60_000))
        }
        runCatching {
            val dsPolicy = RootShell.exec("dumpsys media.audio_policy 2>/dev/null | head -n 320", timeoutMs = 8_000L)
            sb.appendLine()
            sb.appendLine("--- dumpsys media.audio_policy (head 320) ---")
            sb.appendLine(dsPolicy.output.take(60_000))
        }

        // 6. Filtered Kernel dmesg & Audio HAL logcat
        section("6. KERNEL DMESG & AUDIO HAL LOGCAT")
        runCatching {
            val dmesgRes = RootShell.exec(
                "dmesg 2>/dev/null | grep -iE 'smartpa|aw87|aw88|aw_pa|awinic|fs1|foursemi|sia8|sipa|tfa98|tas25|cs35|rt55|mt6366|mt6789|snd_soc|asoc|afe|speaker|rcv|earpiece|handset|audio_dsp|speech' | tail -n 250 || true",
                timeoutMs = 8_000L
            )
            sb.appendLine("--- dmesg (audio / SmartPA filtered, tail 250) ---")
            sb.appendLine(dmesgRes.output.take(50_000))
        }
        runCatching {
            val logRes = RootShell.exec(
                "logcat -d -t 800 2>/dev/null | grep -iE 'AudioALSA|AudioFlinger|AudioPolicy|AudioManager|SpeechDriver|SmartPA|aw8|fs1|sia|VirtualAudioRouter|GatewayAudio|Telecom|SimpleCall' | tail -n 220 || true",
                timeoutMs = 8_000L
            )
            sb.appendLine()
            sb.appendLine("--- logcat (audio / HAL filtered, tail 220) ---")
            sb.appendLine(logRes.output.take(50_000))
        }

        sb.appendLine()
        sb.appendLine("################################################################")
        sb.appendLine("# END OF AUDIO CHIP DIAGNOSTIC REPORT")
        sb.appendLine("################################################################")
        return sb.toString()
    }

    /**
     * Allows user to immediately silence the physical ringer when a hardware volume key is pressed.
     */
    fun silenceRingerNow(scope: CoroutineScope) {
        currentSilenceIncomingRing = true
        val am = audioManager ?: return
        runCatching {
            zeroStream(am, AudioManager.STREAM_RING)
            zeroStream(am, AudioManager.STREAM_NOTIFICATION)
            setVoiceDeviceVolumesZero(
                includeRing = true,
                keepUplinkUnmuted = currentKeepUplinkUnmuted,
                protectGlobalVoice = currentKeepUplinkUnmuted && currentUplinkUsesVoiceStream
            )
            setVoiceAttributesVolumeZero(includeRing = true)
        }
        applyRootSilenceAndReassertAsync(scope, silenceIncomingRing = true)
    }

    private fun resolveMixerTool(): String? {
        detectedMixerTool?.let { return it }
        // 1. Prefer our bundled zero-dependency Linux ALSA ioctl helper (works even on ROMs
        //    like Infinix X6833B Android 14 that omit tinymix and amixer completely).
        val nativeDir = context.applicationInfo.nativeLibraryDir
        if (!nativeDir.isNullOrBlank()) {
            val bundled = java.io.File(nativeDir, "libtrrn_mixer.so")
            if (bundled.exists()) {
                val test = RootShell.exec("${shQuote(bundled.absolutePath)} -D 0 2>&1", timeoutMs = 6_000L)
                if (test.ok && test.output.contains("Number of controls", ignoreCase = true)) {
                    detectedMixerTool = bundled.absolutePath
                    isBundledTrrnMixer = true
                    mixerSupportsDashD = true
                    return bundled.absolutePath
                } else {
                    onDiagnostic("Bundled ALSA helper check failed: ${test.output.take(160)}")
                }
            }
        }
        // 2. Fallback to system tinymix / amixer
        val probe = RootShell.exec(
            "for p in \"\$(command -v tinymix 2>/dev/null)\" /vendor/bin/tinymix /system/bin/tinymix /system/xbin/tinymix /product/bin/tinymix /odm/bin/tinymix \"\$(command -v amixer 2>/dev/null)\" /vendor/bin/amixer /system/bin/amixer; do [ -n \"\$p\" ] && [ -x \"\$p\" ] && echo \"\$p\" && break; done"
        )
        val found = probe.output.lines().firstOrNull { it.trim().startsWith("/") }?.trim() ?: return null
        detectedMixerTool = found
        isBundledTrrnMixer = false
        if (!found.endsWith("amixer")) {
            // Avoid piping into `head` here because SIGPIPE can cause false non-zero exit codes
            val dTest = RootShell.exec("${shQuote(found)} -D 0 2>/dev/null", timeoutMs = 6_000L)
            mixerSupportsDashD = dTest.output.contains(Regex("""\b(?:BOOL|INT|ENUM)\b|Number of controls""", RegexOption.IGNORE_CASE))
        } else {
            mixerSupportsDashD = true
        }
        return found
    }

    private fun discoverSoundCards(): List<Int> {
        val res = RootShell.exec("cat /proc/asound/cards 2>/dev/null")
        val ids = res.output.lines()
            .mapNotNull { line -> Regex("""^\s*(\d+)\s+\[""").find(line)?.groupValues?.getOrNull(1)?.toIntOrNull() }
            .distinct()
            .sorted()
        return if (ids.isEmpty()) listOf(0) else ids
    }

    private fun scanTinymixCard(
        tool: String,
        card: Int,
        newlyMutedOut: MutableList<String>,
        newlyMutedMic: MutableList<String>,
        muteCmd: StringBuilder,
        candidateHints: MutableList<String>
    ) {
        val listCmd = if (mixerSupportsDashD) {
            "${shQuote(tool)} -D $card 2>/dev/null"
        } else {
            if (card != 0) return
            "${shQuote(tool)} 2>/dev/null"
        }
        var listRes = RootShell.exec(listCmd, timeoutMs = 10_000L)
        if (listRes.output.isBlank() && mixerSupportsDashD && card == 0) {
            listRes = RootShell.exec("${shQuote(tool)} 2>/dev/null", timeoutMs = 10_000L)
            if (listRes.output.isNotBlank()) {
                mixerSupportsDashD = false
            }
        }
        if (listRes.output.isBlank()) return

        // Handle formats:
        // "12  BOOL  1  EAR Switch                               On"
        // "18  INT   1  RX0 Digital Volume                       84 (range 0->124)"
        // "25  ENUM  1  Handset_PGA_GAIN                         >0Db 1Db 2Db"
        // "30  INT   2  SPK_VOL                                  50 50 (range 0->100)"
        val lineRegex = Regex("""^\s*\d+\s+(BOOL|INT|ENUM)\s+\d+\s+(.+?)\s{1,}(.+?)\s*$""")
        val hintKeywords = listOf("spk", "speaker", "ear", "rcv", "receiver", "handset", "amp", "pa_", "pa ", "rx0", "rx1", "rx2", "wsa", "rdac", "pga", "mic", "adc", "dec", "dmic", "amic")

        for (rawLine in listRes.output.lines()) {
            val match = lineRegex.find(rawLine) ?: continue
            val type = match.groupValues[1].uppercase()
            val rest = rawLine.replaceFirst(Regex("""^\s*\d+\s+(?:BOOL|INT|ENUM)\s+\d+\s+"""), "")
            val parsed = splitTinymixNameAndValue(type, rest) ?: continue
            val ctrlName = parsed.first.trim()
            val valueSpec = parsed.second.trim()
            if (ctrlName.isEmpty() || valueSpec.isEmpty()) continue

            val isOut = isSafePhysicalOutputControl(ctrlName)
            val isMic = !isOut && isSafePhysicalMicControl(ctrlName)
            if (!isOut && !isMic) {
                val low = ctrlName.lowercase()
                if (candidateHints.size < 18 && hintKeywords.any { low.contains(it) }) {
                    candidateHints.add("c$card:$ctrlName")
                }
                continue
            }

            val lowerName = ctrlName.lowercase()
            val isMuteControl = lowerName.contains("mute") && !lowerName.contains("unmute")
            val (currentVal, targetVal) = computeTinymixMute(type, valueSpec, isMuteControl) ?: continue
            if (currentVal.equals(targetVal, ignoreCase = true)) continue

            val key = card to ctrlName
            savedMixerOriginals.putIfAbsent(key, currentVal)
            activeMixerMuteTargets[key] = targetVal
            muteCmd.append(buildMixerSetCommand(tool, mixerSupportsDashD, card, ctrlName, targetVal))
            if (isMic) {
                activeMixerMicKeys.add(key)
                newlyMutedMic.add("c$card:$ctrlName=$targetVal")
            } else {
                activeMixerOutputKeys.add(key)
                newlyMutedOut.add("c$card:$ctrlName=$targetVal")
            }
        }
    }

    private fun splitTinymixNameAndValue(type: String, nameAndValue: String): Pair<String, String>? {
        // Preferred: 2+ spaces or tab separator used by standard Android tinymix
        val tabOrMulti = Regex("""^(.+?)(?:\t+|\s{2,})(.+)$""").find(nameAndValue)
        if (tabOrMulti != null) {
            return tabOrMulti.groupValues[1] to tabOrMulti.groupValues[2]
        }
        // Fallback for single-space tinymix output
        return when (type) {
            "BOOL" -> Regex("""^(.+?)\s+((?:On|Off)(?:\s+(?:On|Off))*)$""", RegexOption.IGNORE_CASE)
                .find(nameAndValue)?.let { it.groupValues[1] to it.groupValues[2] }
            "INT" -> Regex("""^(.+?)\s+(-?\d+(?:\s+-?\d+)*(?:\s*\([^)]*\))?)$""")
                .find(nameAndValue)?.let { it.groupValues[1] to it.groupValues[2] }
            "ENUM" -> {
                val gtIdx = nameAndValue.indexOf('>')
                if (gtIdx > 0) {
                    val before = nameAndValue.substring(0, gtIdx).trimEnd()
                    val splitAt = before.lastIndexOf("  ").takeIf { it >= 0 } ?: before.lastIndexOf(' ')
                    if (splitAt > 0) {
                        return nameAndValue.substring(0, splitAt) to nameAndValue.substring(splitAt + 1)
                    }
                }
                null
            }
            else -> null
        }
    }

    private fun computeTinymixMute(
        type: String,
        valueSpec: String,
        isMuteControl: Boolean
    ): Pair<String, String>? {
        return when (type) {
            "BOOL" -> {
                val values = valueSpec.split(Regex("""\s+"""))
                    .takeWhile { it.equals("On", true) || it.equals("Off", true) }
                    .map { if (it.equals("On", true)) "On" else "Off" }
                if (values.isEmpty()) return null
                val targetSingle = if (isMuteControl) "On" else "Off"
                val current = values.joinToString(" ")
                val target = List(values.size) { targetSingle }.joinToString(" ")
                current to target
            }
            "INT" -> {
                val rangeMatch = Regex("""range\s+(-?\d+)\s*->\s*(-?\d+)""").find(valueSpec)
                val minVal = rangeMatch?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
                val maxVal = rangeMatch?.groupValues?.getOrNull(2)?.toIntOrNull() ?: 1
                val beforeParen = valueSpec.substringBefore('(').trim()
                val numbers = beforeParen.split(Regex("""\s+"""))
                    .filter { it.toIntOrNull() != null }
                if (numbers.isEmpty()) return null
                val targetSingle = if (isMuteControl) {
                    // Mute toggles usually have range 0->1
                    if (maxVal <= 1) "1" else maxVal.toString()
                } else {
                    minVal.toString()
                }
                val current = numbers.joinToString(" ")
                val target = List(numbers.size) { targetSingle }.joinToString(" ")
                current to target
            }
            "ENUM" -> {
                val tokens = if (valueSpec.contains(" | ")) {
                    valueSpec.split(Regex("""\s*\|\s*""")).map { it.trim() }.filter { it.isNotBlank() }
                } else {
                    val expanded = currentTestMode == SpeakerLeakTestMode.TEST_2_EXPANDED_MTK_MIXER
                    val rawTokens = valueSpec.split(Regex("""\s+""")).filter { it.isNotBlank() }
                    // Merge spaced dB tokens (e.g. "-6" "dB" -> "-6 dB") in Test 2
                    if (expanded) {
                        val merged = mutableListOf<String>()
                        var i = 0
                        while (i < rawTokens.size) {
                            val curTok = rawTokens[i]
                            val nextTok = rawTokens.getOrNull(i + 1)
                            if (nextTok != null && nextTok.equals("db", true) && Regex("""^[>*\[]?[+-]?\d+(?:\.\d+)?$""").matches(curTok)) {
                                merged.add("$curTok $nextTok")
                                i += 2
                            } else {
                                merged.add(curTok)
                                i++
                            }
                        }
                        merged
                    } else {
                        rawTokens
                    }
                }
                val expanded = currentTestMode == SpeakerLeakTestMode.TEST_2_EXPANDED_MTK_MIXER
                if (tokens.isEmpty()) return null
                val selectedRaw = tokens.firstOrNull { it.startsWith(">") }
                    ?: if (expanded) {
                        tokens.firstOrNull { it.startsWith("*") || (it.startsWith("[") && it.endsWith("]")) }
                    } else {
                        null
                    }
                    ?: return null
                val current = selectedRaw.removePrefix(">").removePrefix("*").removeSurrounding("[", "]")
                val choices = tokens.map { it.removePrefix(">").removePrefix("*").removeSurrounding("[", "]") }
                if (choices.size < 2) return null

                val target = if (isMuteControl) {
                    choices.firstOrNull { it.equals("on", true) }
                        ?: choices.firstOrNull { it.equals("mute", true) }
                        ?: choices.firstOrNull { it.equals("muted", true) }
                        ?: choices.firstOrNull { it.equals("enable", true) || it.equals("enabled", true) }
                        ?: choices.firstOrNull { it == "1" }
                        ?: return null
                } else {
                    choices.firstOrNull { it.equals("off", true) }
                        ?: choices.firstOrNull { it.equals("open", true) }
                        ?: choices.firstOrNull { it.equals("mute", true) || it.equals("muted", true) }
                        ?: choices.firstOrNull { it.equals("disable", true) || it.equals("disabled", true) }
                        ?: choices.firstOrNull { it.equals("zero", true) || it == "0" }
                        ?: choices.firstOrNull { it.equals("none", true) }
                        ?: (if (expanded) choices.firstOrNull { it.equals("min", true) || it.equals("low", true) || it.equals("close", true) } else null)
                        ?: pickLowestDbChoice(choices)
                        ?: return null
                }
                current to target
            }
            else -> null
        }
    }

    private fun pickLowestDbChoice(choices: List<String>): String? {
        val dbRegex = Regex("""^([+-]?\d+(?:\.\d+)?)\s*db$""", RegexOption.IGNORE_CASE)
        val parsed = choices.mapNotNull { ch ->
            dbRegex.find(ch.trim())?.groupValues?.getOrNull(1)?.toDoubleOrNull()?.let { ch to it }
        }
        return parsed.minByOrNull { it.second }?.first
    }

    private fun scanAmixerCard(
        tool: String,
        card: Int,
        newlyMutedOut: MutableList<String>,
        newlyMutedMic: MutableList<String>,
        muteCmd: StringBuilder,
        candidateHints: MutableList<String>
    ) {
        val res = RootShell.exec("${shQuote(tool)} -c $card scontrols 2>/dev/null", timeoutMs = 8_000L)
        if (res.output.isBlank()) return
        val nameRegex = Regex("""Simple mixer control '([^']+)'""")
        val allNames = nameRegex.findAll(res.output).map { it.groupValues[1] }.distinct().toList()
        val hintKeywords = listOf("spk", "speaker", "ear", "rcv", "receiver", "handset", "amp", "pa_", "pa ", "mic", "adc", "dec")
        val matched = allNames.mapNotNull { name ->
            val isOut = isSafePhysicalOutputControl(name)
            val isMic = !isOut && isSafePhysicalMicControl(name)
            if (!isOut && !isMic) {
                if (candidateHints.size < 18 && hintKeywords.any { name.lowercase().contains(it) }) {
                    candidateHints.add("c$card:$name")
                }
                null
            } else {
                name to isMic
            }
        }.take(48)

        for ((name, isMic) in matched) {
            val getRes = RootShell.exec("${shQuote(tool)} -c $card sget ${shQuote(name)} 2>/dev/null", timeoutMs = 3_000L)
            if (getRes.output.isBlank()) continue
            val out = getRes.output
            val isMute = name.lowercase().contains("mute") && !name.lowercase().contains("unmute")
            val key = card to name
            fun recordTarget(cur: String, tgt: String) {
                savedMixerOriginals.putIfAbsent(key, cur)
                activeMixerMuteTargets[key] = tgt
                muteCmd.append(buildMixerSetCommand(tool, true, card, name, tgt))
                if (isMic) {
                    activeMixerMicKeys.add(key)
                    newlyMutedMic.add("c$card:$name=$tgt")
                } else {
                    activeMixerOutputKeys.add(key)
                    newlyMutedOut.add("c$card:$name=$tgt")
                }
            }
            val isSwitch = out.contains("[on]") || out.contains("[off]")
            if (isSwitch) {
                val cur = if (out.contains("[on]")) "on" else "off"
                val tgt = if (isMute) "on" else "off"
                if (cur != tgt) recordTarget(cur, tgt)
                continue
            }
            val limitsMatch = Regex("""Limits:\s*(?:Playback\s+|Capture\s+)?(-?\d+)\s*-\s*(-?\d+)""").find(out)
            val valMatch = Regex("""(?::\s*(?:Playback|Capture)\s+|:\s*)(-?\d+)\s*\[""").find(out)
            if (limitsMatch != null && valMatch != null) {
                val minVal = limitsMatch.groupValues[1]
                val maxVal = limitsMatch.groupValues[2]
                val curVal = valMatch.groupValues[1]
                val tgtVal = if (isMute) maxVal else minVal
                if (curVal != tgtVal) recordTarget(curVal, tgtVal)
                continue
            }
            val itemsLine = out.lines().firstOrNull { it.trim().startsWith("Items:") }
            val selectedLine = out.lines().firstOrNull { it.trim().startsWith("Item0:") }
            if (itemsLine != null && selectedLine != null) {
                val choices = Regex("""'([^']*)'""").findAll(itemsLine).map { it.groupValues[1] }.toList()
                val currentItem = Regex("""'([^']*)'""").find(selectedLine)?.groupValues?.getOrNull(1)
                if (choices.size >= 2 && currentItem != null) {
                    val targetItem = if (isMute) {
                        choices.firstOrNull { it.equals("on", true) || it.equals("mute", true) || it.equals("muted", true) || it.equals("enable", true) || it == "1" }
                    } else {
                        choices.firstOrNull { it.equals("off", true) || it.equals("open", true) || it.equals("mute", true) || it.equals("muted", true) || it.equals("disable", true) || it.equals("zero", true) || it == "0" || it.equals("none", true) }
                            ?: pickLowestDbChoice(choices)
                    }
                    if (targetItem != null && !currentItem.equals(targetItem, true)) {
                        recordTarget(currentItem, targetItem)
                    }
                }
            }
        }
    }

    private fun buildMixerSetCommand(
        tool: String,
        dashD: Boolean,
        card: Int,
        ctrlName: String,
        value: String
    ): String {
        val safeTool = shQuote(tool)
        val safeCtrl = shQuote(ctrlName)
        // Allow multi-channel numeric/bool tinymix args (e.g. "0 0" or "Off Off") to be passed as separate tokens
        val formattedVal = if (!tool.endsWith("amixer") && Regex("""^(?:-?\d+|On|Off)(?:\s+(?:-?\d+|On|Off))+$""", RegexOption.IGNORE_CASE).matches(value.trim())) {
            value.trim()
        } else {
            shQuote(value)
        }
        val redirect = if (isBundledTrrnMixer && tool == detectedMixerTool) "2>&1" else "2>/dev/null"
        return if (tool.endsWith("amixer")) {
            "$safeTool -c $card sset $safeCtrl $formattedVal $redirect; "
        } else if (dashD) {
            "$safeTool -D $card $safeCtrl $formattedVal $redirect; "
        } else {
            "$safeTool $safeCtrl $formattedVal $redirect; "
        }
    }

    /**
     * Conservative safety filter:
     * - STRICTLY blocks any control related to TX/uplink, mic, ADC/DEC, DSP/modem capture,
     *   muxes, or internal mixer routing so VOICE_CALL downlink capture and TYPE_TELEPHONY
     *   uplink injection can never be disrupted.
     * - Matches physical earpiece/receiver, loudspeaker/SmartPA, and analog output DAC/HPH
     *   controls across Qualcomm, MediaTek, Samsung Exynos, and Unisoc chipsets.
     */
    private fun isSafePhysicalOutputControl(rawName: String): Boolean {
        val n = rawName.lowercase().trim()
        if (n.isEmpty()) return false

        val expandedMtk = currentTestMode == SpeakerLeakTestMode.TEST_2_EXPANDED_MTK_MIXER
        val vendorAuto = currentTestMode == SpeakerLeakTestMode.TEST_4_VENDOR_AUTO_DETECT

        // Test 4: allow exact speaker/earpiece names discovered directly from /vendor/etc audio XMLs
        if (vendorAuto && vendorAutoDetectedControls.contains(n)) {
            val hardBlock = listOf("tx", "adc", "dec", "mic", "dmic", "amic", "uplink", "_ul", "ul_", "record", "capture", "loopback")
            if (hardBlock.none { n.contains(it) }) return true
        }

        // Exact hardware switches confirmed from Infinix X6833B / mt6789mt6366 audio_device.xml & dmesg:
        // Turns off earpiece (RCV Mux), loudspeaker (LOL/HPL/HPR Mux), FourSemi/Transsion 2-in-1 SmartPA,
        // Handset analog volume, sidetone echo, and modem->speaker DAC path (MD1_TO_ADDA_DL)
        // WITHOUT touching UL2_CH1/UL_MONO_1_CH1 PCM_2_CAP_CH1 (VOICE_DOWNLINK capture) or incall_music.
        if (n in MT6789_SAFE_SPEAKER_MUTE_CONTROLS) return true

        // Hard deny-list (protects VOICE_CALL capture, TX uplink, DSP & core call routing graph)
        val coreCaptureOrUplinkBlocked = if (expandedMtk) {
            listOf(
                "tx", "adc", "dec", "mic", "dmic", "amic", "uplink", "_ul", "ul_", "ul ",
                "record", "incall_rec", "voc_rec", "audio_rec", "voice_rec", "call_rec",
                "pcm_rec", "ul_rec", "rec_vol", "rec_gain", "rec_switch", "rec_mute",
                "capture", "q6", "mmode", "slim",
                "bgs", "speech_", "md_", "multimedia", "loopback", "voip",
                "vi_", "iv_", "anc", "ecns"
            )
        } else {
            listOf(
                "tx", "adc", "dec", "mic", "dmic", "amic", "uplink", "_ul", "ul_", "ul ",
                "record", "incall_rec", "voc_rec", "audio_rec", "voice_rec", "call_rec",
                "pcm_rec", "ul_rec", "rec_vol", "rec_gain", "rec_switch", "rec_mute",
                "capture", "modem", "afe", "q6", "mmode", "slim",
                "bgs", "speech_", "md_", "dsp", "multimedia", "loopback", "voip",
                "routing", "vi_", "iv_", "anc", "ecns", "sidetone"
            )
        }
        if (coreCaptureOrUplinkBlocked.any { n.contains(it) }) return false

        // Explicit physical speaker/SmartPA amp switches are safe even if tagged with i2s/tdm/voice
        val explicitAmpOverride = listOf(
            "smartpa", "smart_pa", "aw_dev", "aw_pa", "aw_spk", "aw88", "aw87", "awinic",
            "tran_2n1", "tran_aw87", "fsm_", "foursemi",
            "fs16", "fs18", "sia81", "ext_speaker_amp", "ext_spk_amp", "speaker_amp",
            "spk_amp", "audio_amp_l", "audio_amp_r", "voice_amp", "rcv_amp", "ear_amp",
            "headset_speaker_amp", "tfa98", "tas25", "tas27", "cs35l", "rt55"
        )
        val isExplicitAmp = explicitAmpOverride.any { n.contains(it) }

        val transportBlocked = listOf("mi2s", "tdm", "i2s", "pcm", "voice_call", "voc", "in_call", "incall")
        if (!isExplicitAmp && !(expandedMtk && (n.contains("voice_playback") || n.contains("i2s3_") || n.contains("adda_dl"))) && transportBlocked.any { n.contains(it) }) {
            return false
        }

        // Safe analog output muxes (only altered when ENUM offers Off/Open/Mute/None/Zero!)
        val safeOutputMuxes = listOf(
            "rcv mux", "rcv_mux", "ear mux", "ear_mux", "earpiece mux", "receiver mux",
            "lol mux", "lol_mux", "lor mux", "lor_mux", "hpl mux", "hpl_mux", "hpr mux", "hpr_mux",
            "spk mux", "spk_mux", "spkl mux", "spkr mux", "spkl_mux", "spkr_mux",
            "headphone mux", "headset mux", "dac in mux", "adda_dl_ch1", "adda_dl_ch2", "adda dl ch"
        )
        if (safeOutputMuxes.any { n.contains(it) }) return true

        // Test 2 also allows MediaTek MT6789/MT6366/SmartPA output switches containing mux/mixer
        if (expandedMtk && listOf("handset", "receiver", "earpiece", "spk", "speaker", "rcv", "adda_dl", "aw_dev", "fs18", "sia81", "voice_playback").any { n.contains(it) }) {
            return true
        }

        if (n.contains("mux") || n.contains("mixer") || n.contains("comp")) return false

        // Safe allow-list: physical transducer amps, switches, PAs, PGAs & output digital volumes
        val exactOrPrefix = listOf(
            "ear_s", "ear switch", "ear pa", "ear_pa", "ear amp", "ear_amp", "ear gain",
            "ear mute", "ear_mute", "ear_rdac", "ear_dig", "ear_vol", "ear_dac", "ear_out",
            "ear_en", "ear0", "ear1", "earo", "earpiece", "receiver", "rcv_amp", "rcv switch",
            "rcv_switch", "receiver_switch", "earpiece_switch", "rcv pa", "rcv_pa", "rcv gain", "rcv volume", "rcv_vol", "rcv mute",
            "rcv_mute", "rcv_dig", "rcv_dac", "rcv_out", "rcv_en", "rcv_boost", "ext_rec_amp",
            "ext_rcv", "handset", "epout", "vol_ear",
            "speaker", "spk switch", "spk_switch", "ext_spk_switch", "spk pa", "spk_pa", "spk amp", "spk_amp",
            "spk_vol", "spk volume", "spk gain", "spk_gain", "spk mute", "spk_mute", "spk_dig",
            "spk_out", "spk_dac", "spk_rdac", "spk_pga", "spk_pga_gain", "spk_en", "spk_l", "spk_r", "l_spk",
            "r_spk", "spk_boost", "spkl", "spkr", "spkrleft", "spkrright", "spkrmono", "ext_speaker",
            "ext_spk", "int_spk", "main speaker", "sub speaker", "bottom speaker", "top speaker",
            "l_speaker", "r_speaker", "top_spk", "bot_spk", "sub_spk", "main_spk", "vol_spk",
            "smartpa", "smart_pa", "smartpa_switch", "pa enable", "pa_enable", "pa switch", "pa_switch",
            "pa_en", "pa_mute", "pa mute", "pa_gain", "pa_vol", "pa_boost", "pa_l", "pa_r",
            "classd", "tfa", "tfa98", "aw88", "aw87", "fs16", "fs18", "fs18xx", "sia81", "sia81xx",
            "cs35l", "cs40l", "max98", "tas25", "tas27", "rt55", "nau88", "es92",
            "mt635", "mt6357", "mt6358", "mt6359", "mt636", "mt6366", "mt6789",
            "wsa_rx", "wsa rx", "wsa_pa", "aw_dev", "aw_dev_0", "aw_dev_1", "aw_pa", "aw_spk",
            "aw882", "aw883", "awinic", "audio_amp_l", "audio_amp_r", "audio_amp_l_switch", "audio_amp_r_switch",
            "speaker_amp", "speaker_amp_switch", "voice_amp", "voice_amp_switch", "ext_speaker_amp", "ext_speaker_amp_switch", "ext_spk_amp", "audio_speaker_pga",
            "speaker_pga", "receiver_pga", "handset_pga", "handset_pga_gain", "headset_pga_gain",
            "lol_pga_gain", "hpl_pga_gain", "hpr_pga_gain", "audio_spk", "audio_rcv", "smartpa_",
            "mtk_spk", "adda_dl_gain", "adda_dl_vol", "adda_dl_mute", "audio_dl_gain",
            "hpl_pga", "hpr_pga", "hp_l", "hp_r", "ear_pga", "headset_pgal", "headset_pgar",
            "lol_pga", "lor_pga", "dl1_vol", "dl2_vol", "dl1_gain", "dl2_gain", "dl_gain", "dl1_pga_gain", "dl2_pga_gain",
            "spkout", "audio_amp", "audio_speaker", "audio_earpiece", "amp_switch", "amp switch",
            "amp_en", "amp_gain", "amp gain", "headset_speaker_amp",
            "hphl", "hphr", "hph ", "hph_", "headphone", "headset volume", "headset_pga",
            "headset_vol", "hpout", "lol_", "lor_", "lo1_", "lo2_", "lineout",
            "dvc_rx", "dac volume", "dac gain", "dac_vol", "dac_gain"
        )
        if (exactOrPrefix.any { n.contains(it) }) return true
        if (Regex("""\brcv\b""").containsMatchIn(n)) return true
        if (Regex("""\b(?:spk|ear|rcv)\d*[_\s](?:vol|volume|gain|mute|switch|en|pa|amp)\b""").containsMatchIn(n)) return true

        // Qualcomm / Bolero / WCD codec RX Digital Volume & Mute controls (post-AFE hardware codec gain)
        if (Regex("""^(?:rx_macro\s+|rx_rx|rx_|wcd_|bolero_)?rx\d+\s+(?:mix\s+)?digital\s+(?:volume|mute)$""").matches(n)) return true
        if (Regex("""^wsa_rx\d+\s+(?:digital\s+(?:volume|mute)|switch)$""").matches(n)) return true
        if (Regex("""^(?:rx_macro\s+)?rx\s*int\d+\s+(?:mix\s+)?digital\s+(?:volume|mute)$""").matches(n)) return true
        if (Regex("""^cdc_rx\d+\s+(?:digital\s+(?:volume|mute)|switch)$""").matches(n)) return true

        return false
    }

    /**
     * Hardware microphone filter:
     * Mutes ONLY physical analog/digital microphone input stages (ADC/DEC/DMIC/AMIC/MICBIAS/
     * Preamp/TX Digital Volume/UL_PGA) so the Android room mic is completely dead during relayed calls
     * WITHOUT touching modem DSP incall_music (TYPE_TELEPHONY) uplink injection or VOICE_CALL capture.
     */
    private fun isSafePhysicalMicControl(rawName: String): Boolean {
        val n = rawName.lowercase().trim()
        if (n.isEmpty()) return false

        val blockedMicTokens = listOf(
            "voice_call", "voc", "incall", "in_call", "telephony", "modem", "afe", "q6",
            "mmode", "slim", "mi2s", "tdm", "i2s", "pcm", "bgs", "speech_", "md_", "dsp",
            "multimedia", "loopback", "voip", "mux", "mixer", "routing", "record", "capture",
            "vi_", "iv_", "anc", "ecns", "sidetone", "comp", "spkr", "speaker", "earpiece",
            "ear_", "hph", "wsa", "micsource", "_src"
        )
        if (blockedMicTokens.any { n.contains(it) }) return false
        if (Regex("""\bear\b""").containsMatchIn(n)) return false

        val micAllow = listOf(
            "dmic", "dmic0", "dmic1", "dmic2", "dmic3", "amic", "amic_", "dmic_",
            "micbias", "mic_bias", "mic_bias0", "mic_bias1", "mic_bias2", "mic_bias3",
            "mic1_bias", "mic2_bias", "audio_mic_bias",
            "mic pga", "mic_pga", "audio_mic_pga", "pga_mic", "mic switch", "mic_switch",
            "mic mute", "mic_mute", "mic volume", "mic_vol", "mic gain", "mic_gain",
            "main mic", "main_mic", "main_mic_switch", "sub mic", "sub_mic", "sub_mic_switch",
            "rear mic", "rear_mic", "back mic", "back_mic", "top mic", "top_mic",
            "bot mic", "bot_mic", "bottom mic", "bottom_mic",
            "ref mic", "ref_mic", "ref_mic_switch", "aux mic", "aux_mic",
            "pri_mic", "sec_mic", "tert_mic", "quat_mic",
            "handset mic", "headset mic", "headset_mic", "builtin mic", "builtin_mic",
            "int_mic", "ext_mic", "in_mic", "adc_gain", "adc volume", "adc_vol", "adc_mute",
            "audio_preamp", "audio_preamp1_switch", "audio_preamp2_switch",
            "preamp1", "preamp2", "preamp_l", "preamp_r",
            "audio_adc_", "audio_adc_1", "audio_adc_2", "audio_adc_3", "audio_adc_4",
            "audio_mic1", "audio_mic2", "audio_mic3",
            "mt6366_adc", "mt6358_adc", "mt6359_adc",
            "adc_1_switch", "adc_2_switch", "adc_3_switch", "adc0_switch", "adc1_switch",
            "adc2_switch", "adc3_switch", "adc_l_gain", "adc_r_gain", "mtk_mic",
            "adda_ul_gain", "adda_ul_vol", "adda_ul_mute", "audio_ul_gain", "ul_vol", "ul_mute",
            "ul1_vol", "ul2_vol", "pga1_", "pga2_", "pga3_", "pga4_",
            "audio_pga1", "audio_pga2", "audio_pga3", "audio_pga4",
            "audio_pga1_setting", "audio_pga2_setting", "audio_pga3_setting", "audio_pga4_setting",
            "pga_l", "pga_r",
            "mt_mic", "ul_pga", "ul_gain", "ul1_gain", "ul2_gain", "tx_adc",
            "in1l", "in1r", "in2l", "in2r", "in3l", "in3r", "in1_pga", "in2_pga",
            "mbhc_btn", "mbhc bias"
        )
        if (micAllow.any { n.contains(it) }) return true

        // Codec TX/DEC/ADC/MIC per-channel volume, mute & switches (strictly physical mic front-end)
        if (Regex("""^(?:tx_macro\s+|tx_tx|tx_|wcd_|bolero_)?tx\d+\s+(?:mix\s+)?digital\s+(?:volume|mute)$""").matches(n)) return true
        if (Regex("""^(?:va_|tx_)?dec\d+[_\s]+(?:volume|switch|mute)$""").matches(n)) return true
        if (Regex("""^(?:va_)?dmic\d*(?:[_\s]+(?:volume|gain|switch|mute))?$""").matches(n)) return true
        if (Regex("""^amic\d*(?:[_\s]+(?:volume|gain|switch|mute))?$""").matches(n)) return true
        if (Regex("""^mic\d+[_\s]+(?:volume|vol|gain|switch|mute)$""").matches(n)) return true
        if (Regex("""^adc\d+[_\s]+(?:volume|vol|gain|switch|mute)$""").matches(n)) return true
        if (Regex("""^adc\d+\s+ch\d+\s+(?:volume|gain|switch|mute)$""").matches(n)) return true
        if (Regex("""^tx_dec\d+\s+(?:volume|switch|mute)$""").matches(n)) return true

        return false
    }

    private fun shQuote(s: String): String = "'" + s.replace("'", "'\"'\"'") + "'"

    // MARK: - Private AudioSystem Helpers

    @SuppressLint("PrivateApi")
    private fun setVirtualWiredHeadsetConnected(connected: Boolean): Boolean {
        val state = if (connected) DEVICE_STATE_AVAILABLE else DEVICE_STATE_UNAVAILABLE
        // Plug BOTH output (ROLE_OUTPUT=2, TYPE_WIRED_HEADSET=3) and input (ROLE_INPUT=1, TYPE_WIRED_HEADSET=3)
        // so Android routes BOTH speaker AND microphone away from the internal earpiece/speaker and room mic.
        val modernOutOk = invokeSetDeviceConnectionStateModern(role = 2, type = 3, state = state)
        val modernInOk = invokeSetDeviceConnectionStateModern(role = 1, type = 3, state = state)
        if (modernOutOk || modernInOk) return true

        // Legacy signatures: try WIRED_HEADSET (out + in) first, then WIRED_HEADPHONE
        val legacyOutOk = invokeSetDeviceConnectionStateLegacy(DEVICE_OUT_WIRED_HEADSET, state)
        val legacyInOk = invokeSetDeviceConnectionStateLegacy(DEVICE_IN_WIRED_HEADSET, state)
        if (legacyOutOk || legacyInOk) return true

        return invokeSetDeviceConnectionStateModern(role = 2, type = 4, state = state) ||
            invokeSetDeviceConnectionStateLegacy(DEVICE_OUT_WIRED_HEADPHONE, state)
    }

    @SuppressLint("PrivateApi")
    private fun invokeSetDeviceConnectionStateModern(role: Int, type: Int, state: Int): Boolean {
        return runCatching {
            val audioSystemClass = Class.forName("android.media.AudioSystem")
            val attrClass = Class.forName("android.media.AudioDeviceAttributes")
            val ctor = attrClass.getConstructor(
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                String::class.java
            )
            val attrs = ctor.newInstance(role, type, "")
            val method = audioSystemClass.getMethod(
                "setDeviceConnectionState",
                attrClass,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType
            )
            val res = method.invoke(null, attrs, state, AUDIO_FORMAT_DEFAULT) as? Int ?: -1
            res == 0
        }.getOrDefault(false)
    }

    @SuppressLint("PrivateApi")
    private fun invokeSetDeviceConnectionStateLegacy(device: Int, state: Int): Boolean {
        val ok5 = runCatching {
            val audioSystemClass = Class.forName("android.media.AudioSystem")
            val method = audioSystemClass.getMethod(
                "setDeviceConnectionState",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                String::class.java,
                String::class.java,
                Int::class.javaPrimitiveType
            )
            val res = method.invoke(
                null,
                device,
                state,
                "",
                "SimpleCallVirtualHeadset",
                AUDIO_FORMAT_DEFAULT
            ) as? Int ?: -1
            res == 0
        }.getOrDefault(false)
        if (ok5) return true

        return runCatching {
            val audioSystemClass = Class.forName("android.media.AudioSystem")
            val method = audioSystemClass.getMethod(
                "setDeviceConnectionState",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                String::class.java,
                String::class.java
            )
            val res = method.invoke(
                null,
                device,
                state,
                "",
                "SimpleCallVirtualHeadset"
            ) as? Int ?: -1
            res == 0
        }.getOrDefault(false)
    }

    @SuppressLint("PrivateApi")
    private fun setForceUse(usage: Int, config: Int): Boolean {
        return runCatching {
            val audioSystemClass = Class.forName("android.media.AudioSystem")
            val method = audioSystemClass.getMethod(
                "setForceUse",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType
            )
            val res = method.invoke(null, usage, config) as? Int ?: -1
            res == 0
        }.getOrDefault(false)
    }

    @SuppressLint("PrivateApi")
    private fun setVoiceDeviceVolumesZero(
        includeRing: Boolean,
        keepUplinkUnmuted: Boolean,
        protectGlobalVoice: Boolean
    ) {
        val am = audioManager
        runCatching {
            val audioSystemClass = Class.forName("android.media.AudioSystem")
            val method = audioSystemClass.getMethod(
                "setStreamVolumeIndex",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType
            )
            for (device in VOICE_OUTPUT_DEVICES) {
                runCatching { method.invoke(null, AudioManager.STREAM_VOICE_CALL, 0, device) }
                runCatching { method.invoke(null, AudioManager.STREAM_DTMF, 0, device) }
                // Hard-zero STREAM_MUSIC ONLY on physical transducers — never on DEVICE_OUT_DEFAULT,
                // because some MediaTek HALs map USAGE_MEDIA Telephony Tx fallback to DEVICE_OUT_DEFAULT
                // and zeroing it would silence the iPhone microphone uplink!
                if (device != DEVICE_OUT_DEFAULT) {
                    runCatching { method.invoke(null, AudioManager.STREAM_MUSIC, 0, device) }
                }
                if (includeRing) {
                    runCatching { method.invoke(null, AudioManager.STREAM_RING, 0, device) }
                    runCatching { method.invoke(null, AudioManager.STREAM_NOTIFICATION, 0, device) }
                }
            }
            if ((keepUplinkUnmuted || protectGlobalVoice) && am != null) {
                val maxMusic = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                val maxVoice = am.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL).coerceAtLeast(1)
                runCatching { method.invoke(null, AudioManager.STREAM_MUSIC, maxMusic, DEVICE_OUT_TELEPHONY_TX) }
                if (protectGlobalVoice) {
                    runCatching { method.invoke(null, AudioManager.STREAM_VOICE_CALL, maxVoice, DEVICE_OUT_TELEPHONY_TX) }
                }
            }
        }
    }

    @SuppressLint("PrivateApi")
    private fun setVoiceAttributesVolumeZero(includeRing: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        runCatching {
            val audioSystemClass = Class.forName("android.media.AudioSystem")
            val attrClass = Class.forName("android.media.AudioAttributes")
            val method = audioSystemClass.getMethod(
                "setVolumeIndexForAttributes",
                attrClass,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType
            )
            val voiceAttr = android.media.AudioAttributes.Builder()
                .setUsage(android.media.AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            val callAssistantAttr = runCatching {
                android.media.AudioAttributes.Builder()
                    .setUsage(USAGE_CALL_ASSISTANT)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            }.getOrNull()
            val dtmfAttr = android.media.AudioAttributes.Builder()
                .setUsage(android.media.AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING)
                .build()
            val ringAttr = if (includeRing) {
                android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                    .build()
            } else null

            for (device in VOICE_OUTPUT_DEVICES) {
                runCatching { method.invoke(null, voiceAttr, 0, device) }
                if (callAssistantAttr != null && device != DEVICE_OUT_DEFAULT) {
                    runCatching { method.invoke(null, callAssistantAttr, 0, device) }
                }
                runCatching { method.invoke(null, dtmfAttr, 0, device) }
                if (ringAttr != null) {
                    runCatching { method.invoke(null, ringAttr, 0, device) }
                }
            }
        }
    }

    @SuppressLint("PrivateApi")
    private fun restoreStreamDeviceVolume(stream: Int, index: Int) {
        runCatching {
            val audioSystemClass = Class.forName("android.media.AudioSystem")
            val method = audioSystemClass.getMethod(
                "setStreamVolumeIndex",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType
            )
            for (device in VOICE_OUTPUT_DEVICES) {
                runCatching { method.invoke(null, stream, index, device) }
            }
        }
    }

    companion object {
        private const val DEVICE_OUT_EARPIECE = 0x1
        private const val DEVICE_OUT_SPEAKER = 0x2
        private const val DEVICE_OUT_WIRED_HEADSET = 0x4
        private const val DEVICE_OUT_WIRED_HEADPHONE = 0x8
        private const val DEVICE_OUT_ANLG_DOCK_HEADSET = 0x800
        private const val DEVICE_OUT_DGTL_DOCK_HEADSET = 0x1000
        private const val DEVICE_OUT_USB_DEVICE = 0x4000
        private const val DEVICE_OUT_LINE = 0x20000
        private const val DEVICE_OUT_AUX_LINE = 0x200000
        private const val DEVICE_OUT_SPEAKER_SAFE = 0x400000
        private const val DEVICE_OUT_USB_HEADSET = 0x4000000
        private const val DEVICE_OUT_DEFAULT = 0x40000000
        private const val DEVICE_OUT_TELEPHONY_TX = 0x10000
        private const val DEVICE_IN_WIRED_HEADSET = -0x7ffffff0 // 0x80000010
        private val VOICE_OUTPUT_DEVICES = intArrayOf(
            DEVICE_OUT_EARPIECE,
            DEVICE_OUT_SPEAKER,
            DEVICE_OUT_SPEAKER_SAFE,
            DEVICE_OUT_WIRED_HEADSET,
            DEVICE_OUT_WIRED_HEADPHONE,
            DEVICE_OUT_USB_HEADSET,
            DEVICE_OUT_USB_DEVICE,
            DEVICE_OUT_LINE,
            DEVICE_OUT_AUX_LINE,
            DEVICE_OUT_ANLG_DOCK_HEADSET,
            DEVICE_OUT_DGTL_DOCK_HEADSET,
            DEVICE_OUT_DEFAULT
        )
        private const val USAGE_CALL_ASSISTANT = 17
        private const val FOR_MEDIA = 1
        private const val FORCE_NONE = 0
        private const val FORCE_HEADPHONES = 2
        private const val DEVICE_STATE_UNAVAILABLE = 0
        private const val DEVICE_STATE_AVAILABLE = 1
        private const val AUDIO_FORMAT_DEFAULT = 0

        // Exact lowercased kctls verified from Infinix X6833B (/vendor/etc/audio_device.xml + dmesg):
        // Safe to turn OFF during relayed calls without disrupting VOICE_DOWNLINK capture or incall_music.
        private val MT6789_SAFE_SPEAKER_MUTE_CONTROLS = setOf(
            "rcv mux",
            "lol mux",
            "hpl mux",
            "hpr mux",
            "tran_2n1_speaker_switch",
            "tran_aw87xxx_speaker_switch",
            "ext_speaker_amp switch",
            "handset volume",
            "sidetone filter switch",
            "adda_dl_ch1 pcm_2_cap_ch1",
            "adda_dl_ch2 pcm_2_cap_ch1"
        )
    }
}
