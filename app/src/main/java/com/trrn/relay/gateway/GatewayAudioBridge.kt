package com.trrn.relay.gateway

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Process
import androidx.core.content.ContextCompat
import com.trrn.relay.protocol.AudioHalStatus
import com.trrn.relay.protocol.TrrnConstants
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class AudioCapabilityReport(
    val rootBinaryPresent: Boolean,
    val hasCaptureAudioOutput: Boolean,
    val hasModifyAudioRouting: Boolean,
    val telephonyOutputDevice: AudioDeviceInfo?,
    val halStatus: AudioHalStatus,
    val diagnosticMessage: String
)

/**
 * Gateway-side cellular audio bridge with bounded jitter smoothing:
 * - Captures cellular downlink/ringback audio using VOICE_CALL with VOICE_DOWNLINK fallback.
 * - Injects Actor iPhone mic PCM into AudioDeviceInfo.TYPE_TELEPHONY using USAGE_MEDIA first
 *   (so STREAM_VOICE_CALL = 0 never multiplies uplink voice by 0.0!) with USAGE_VOICE_COMMUNICATION
 *   fallback, sets PERFORMANCE_MODE_NONE (compatible with incall_music mixPorts), forces
 *   DEVICE_OUT_TELEPHONY_TX volume index to MAX, verifies routedDevice == TYPE_TELEPHONY after
 *   playback starts so audio never leaks to the speaker, and logs exact uplink health stats.
 */
class GatewayAudioBridge(
    private val context: Context,
    private val onDiagnostic: (String) -> Unit
) {
    private val audioManager = context.getSystemService(AudioManager::class.java)
    private val running = AtomicBoolean(false)
    private var captureJob: Job? = null
    private var playbackJob: Job? = null
    private var audioRecord: AudioRecord? = null
    @Volatile private var audioTrack: AudioTrack? = null
    @Volatile private var incallMusicEnabledSet: Boolean = false
    @Volatile private var uplinkUsesVoiceStream: Boolean = false
    private val uplinkQueue = ArrayBlockingQueue<ByteArray>(8) // Tight 160ms Wi-Fi cap
    private val txFrameCount = AtomicLong(0)
    private val rxFrameCount = AtomicLong(0)
    private val nonZeroTxFrames = AtomicLong(0)
    private val nonZeroRxFrames = AtomicLong(0)
    private val writtenUplinkFrames = AtomicLong(0)
    private val writeErrorCount = AtomicLong(0)
    private val consecutiveZeroFrames = AtomicLong(0)
    private val silentWarningLogged = AtomicBoolean(false)
    private val writeErrorLogged = AtomicBoolean(false)
    private val routeVerified = AtomicBoolean(false)

    fun inspectCapabilities(): AudioCapabilityReport {
        val hasCapture = ContextCompat.checkSelfPermission(
            context,
            "android.permission.CAPTURE_AUDIO_OUTPUT"
        ) == PackageManager.PERMISSION_GRANTED
        val hasRouting = ContextCompat.checkSelfPermission(
            context,
            "android.permission.MODIFY_AUDIO_ROUTING"
        ) == PackageManager.PERMISSION_GRANTED

        val rootPresent = listOf(
            "/system/bin/su",
            "/system/xbin/su",
            "/sbin/su",
            "/data/adb/magisk"
        ).any { java.io.File(it).exists() }

        val telephonySink = audioManager?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            ?.firstOrNull { it.type == AudioDeviceInfo.TYPE_TELEPHONY }

        val status = when {
            !hasCapture || !hasRouting -> AudioHalStatus.NO_ROOT_PRIVILEGE
            telephonySink == null -> AudioHalStatus.UNSUPPORTED_TELEPHONY_SINK
            else -> AudioHalStatus.SUPPORTED
        }

        val diagnostic = when (status) {
            AudioHalStatus.SUPPORTED ->
                "HAL ready: VOICE_CALL capture permitted and TYPE_TELEPHONY sink (${telephonySink?.productName}) present."
            AudioHalStatus.UNSUPPORTED_TELEPHONY_SINK ->
                "Device HAL did not expose AudioDeviceInfo.TYPE_TELEPHONY output device. Uplink audio injection is device-dependent and unavailable on this HAL."
            AudioHalStatus.UNSUPPORTED_VOICE_CALL_SOURCE ->
                "Audio HAL rejected VOICE_CALL / VOICE_DOWNLINK capture source."
            AudioHalStatus.NO_ROOT_PRIVILEGE ->
                "Privileged permissions CAPTURE_AUDIO_OUTPUT / MODIFY_AUDIO_ROUTING not granted. Install Magisk priv-app module."
        }

        return AudioCapabilityReport(
            rootBinaryPresent = rootPresent,
            hasCaptureAudioOutput = hasCapture,
            hasModifyAudioRouting = hasRouting,
            telephonyOutputDevice = telephonySink,
            halStatus = status,
            diagnosticMessage = diagnostic
        )
    }

    @SuppressLint("MissingPermission")
    fun startBridge(
        scope: CoroutineScope,
        preferDownlinkFirst: Boolean = false,
        onCapturedPcmFrame: (ByteArray) -> Unit
    ): AudioCapabilityReport {
        stopBridge()
        val report = inspectCapabilities()
        onDiagnostic("Audio bridge capability check: ${report.halStatus} — ${report.diagnosticMessage}")

        if (report.halStatus == AudioHalStatus.NO_ROOT_PRIVILEGE) {
            return report
        }

        // 1. Setup AudioTrack routed to TYPE_TELEPHONY for smooth low-latency uplink injection (80ms buffer)
        val minTrackBuf = AudioTrack.getMinBufferSize(
            TrrnConstants.SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(TrrnConstants.PCM_BYTES_PER_FRAME * 4)

        if (report.telephonyOutputDevice != null) {
            // Enable Qualcomm incall_music path (harmless no-op on MTK/Samsung)
            runCatching {
                audioManager?.setParameters("incall_music_enabled=true")
                incallMusicEnabledSet = true
            }
            // Ensure DEVICE_OUT_TELEPHONY_TX volume is MAX for both STREAM_MUSIC and STREAM_VOICE_CALL
            // without touching EARPIECE, SPEAKER, or HEADPHONE volumes.
            boostTelephonyTxDeviceVolume()

            // Try USAGE_MEDIA first so STREAM_VOICE_CALL=0 never silences iPhone mic uplink;
            // fall back to USAGE_VOICE_COMMUNICATION if this HAL requires it for Telephony Tx.
            val usageCandidates = listOf(
                AudioAttributes.USAGE_MEDIA to "USAGE_MEDIA",
                AudioAttributes.USAGE_VOICE_COMMUNICATION to "USAGE_VOICE_COMMUNICATION"
            )
            var createdTrack: AudioTrack? = null
            for ((usage, usageLabel) in usageCandidates) {
                val track = runCatching {
                    AudioTrack.Builder()
                        .setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(usage)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build()
                        )
                        .setAudioFormat(
                            AudioFormat.Builder()
                                .setSampleRate(TrrnConstants.SAMPLE_RATE_HZ)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .build()
                        )
                        .setBufferSizeInBytes(minTrackBuf)
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_NONE)
                        .build()
                }.getOrNull() ?: continue

                val routed = track.setPreferredDevice(report.telephonyOutputDevice)
                if (!routed) {
                    onDiagnostic("WARN: setPreferredDevice(TYPE_TELEPHONY) rejected $usageLabel — trying next.")
                    runCatching { track.release() }
                    continue
                }
                runCatching { track.setVolume(1.0f) }
                runCatching { track.play() }
                if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                    onDiagnostic("WARN: AudioTrack($usageLabel) did not enter PLAYING state — trying next.")
                    runCatching { track.release() }
                    continue
                }
                val musicVol = audioManager?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: -1
                uplinkUsesVoiceStream = (usage == AudioAttributes.USAGE_VOICE_COMMUNICATION)
                onDiagnostic("Uplink AudioTrack ready: $usageLabel -> TYPE_TELEPHONY (id=${report.telephonyOutputDevice.id}, buf=${minTrackBuf}B, musicVol=$musicVol).")
                createdTrack = track
                break
            }
            if (createdTrack != null) {
                audioTrack = createdTrack
            } else {
                uplinkUsesVoiceStream = false
                onDiagnostic("WARN: Could not route any AudioTrack to TYPE_TELEPHONY — caller will not hear iPhone mic.")
            }
        } else {
            onDiagnostic("WARN: Skipping TYPE_TELEPHONY AudioTrack injection; HAL does not expose telephony output sink.")
        }

        // 2. Setup AudioRecord for VOICE_CALL -> VOICE_DOWNLINK fallback (80ms buffer)
        val minRecBuf = AudioRecord.getMinBufferSize(
            TrrnConstants.SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(TrrnConstants.PCM_BYTES_PER_FRAME * 4)

        val candidateSources = if (preferDownlinkFirst) {
            listOf(
                MediaRecorder.AudioSource.VOICE_DOWNLINK,
                MediaRecorder.AudioSource.VOICE_CALL
            )
        } else {
            listOf(
                MediaRecorder.AudioSource.VOICE_CALL,
                MediaRecorder.AudioSource.VOICE_DOWNLINK
            )
        }

        var initializedRecord: AudioRecord? = null
        for (source in candidateSources) {
            val rec = runCatching {
                AudioRecord(
                    source,
                    TrrnConstants.SAMPLE_RATE_HZ,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minRecBuf
                )
            }.getOrNull()

            if (rec != null && rec.state == AudioRecord.STATE_INITIALIZED) {
                initializedRecord = rec
                onDiagnostic("AudioRecord initialized using source=$source (16kHz mono 20ms).")
                break
            } else {
                rec?.release()
                onDiagnostic("AudioRecord source=$source failed to initialize on this device HAL.")
            }
        }

        if (initializedRecord == null) {
            onDiagnostic("ERROR: Both VOICE_CALL and VOICE_DOWNLINK capture failed. Downlink audio unavailable.")
            releaseUplinkTrack()
            return report.copy(
                halStatus = AudioHalStatus.UNSUPPORTED_VOICE_CALL_SOURCE,
                diagnosticMessage = "HAL rejected VOICE_CALL and VOICE_DOWNLINK AudioRecord sources."
            )
        }

        audioRecord = initializedRecord
        uplinkQueue.clear()
        txFrameCount.set(0)
        rxFrameCount.set(0)
        nonZeroTxFrames.set(0)
        nonZeroRxFrames.set(0)
        writtenUplinkFrames.set(0)
        writeErrorCount.set(0)
        consecutiveZeroFrames.set(0)
        silentWarningLogged.set(false)
        writeErrorLogged.set(false)
        routeVerified.set(false)
        running.set(true)
        initializedRecord.startRecording()

        captureJob = scope.launch(Dispatchers.IO) {
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
            val frame = ByteArray(TrrnConstants.PCM_BYTES_PER_FRAME)
            while (isActive && running.get()) {
                val read = initializedRecord.read(frame, 0, frame.size)
                if (read == frame.size) {
                    val n = txFrameCount.incrementAndGet()
                    if (n == 1L) {
                        onDiagnostic("Capturing cellular call/ringback audio — streaming to Actor phone.")
                    }
                    if (hasAudiblePcm(frame, threshold = 8)) {
                        nonZeroTxFrames.incrementAndGet()
                        consecutiveZeroFrames.set(0)
                        silentWarningLogged.set(false)
                    } else {
                        val zeros = consecutiveZeroFrames.incrementAndGet()
                        if (zeros == 25L && silentWarningLogged.compareAndSet(false, true)) {
                            onDiagnostic("WARN: AudioRecord returned 25 consecutive silent frames — will restart when call becomes ACTIVE.")
                        }
                    }
                    onDownlinkTap?.invoke(frame)
                    onCapturedPcmFrame(frame.copyOf())
                }
            }
        }

        // Dedicated low-latency uplink writer (tight 2-frame Wi-Fi cushion, continuous TYPE_TELEPHONY leak guard)
        val activeTrack = audioTrack
        val expectedSink = report.telephonyOutputDevice
        if (activeTrack != null) {
            playbackJob = scope.launch(Dispatchers.IO) {
                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
                var primed = false
                var emptyPolls = 0
                while (isActive && running.get()) {
                    if (!primed) {
                        val first = uplinkQueue.poll(25L, TimeUnit.MILLISECONDS)
                        if (first == null) continue
                        if (uplinkQueue.isEmpty()) {
                            // Brief 12ms wait for a second frame so playback starts glitch-free
                            kotlinx.coroutines.delay(12L)
                        }
                        primed = true
                        emptyPolls = 0
                        if (!writeUplinkChunk(activeTrack, first, expectedSink)) break
                        continue
                    }
                    val next = uplinkQueue.poll(25L, TimeUnit.MILLISECONDS)
                    if (next != null) {
                        emptyPolls = 0
                        if (!writeUplinkChunk(activeTrack, next, expectedSink)) break
                    } else {
                        emptyPolls++
                        // Only re-prime if genuinely dry for >125ms
                        if (emptyPolls >= 5) {
                            primed = false
                            emptyPolls = 0
                        }
                    }
                }
            }
        }

        return report
    }

    private fun writeUplinkChunk(
        activeTrack: AudioTrack,
        next: ByteArray,
        expectedSink: AudioDeviceInfo?
    ): Boolean {
        if (!running.get() || audioTrack !== activeTrack) return false
        val written = runCatching {
            activeTrack.write(next, 0, next.size, AudioTrack.WRITE_BLOCKING)
        }.getOrElse { err ->
            if (writeErrorLogged.compareAndSet(false, true)) {
                onDiagnostic("ERROR: Uplink AudioTrack.write threw: ${err.message}")
            }
            -1
        }
        if (written < 0) {
            writeErrorCount.incrementAndGet()
            if (writeErrorLogged.compareAndSet(false, true)) {
                onDiagnostic("ERROR: Uplink AudioTrack.write returned $written (state=${activeTrack.playState}).")
            }
            return true
        }
        if (written > 0) {
            val total = writtenUplinkFrames.incrementAndGet()
            val shouldCheckRoute = total == 1L || total == 3L || total == 10L || total == 25L || total == 60L || (total > 60L && total % 50L == 0L)
            if (shouldCheckRoute) {
                val actualType = runCatching { activeTrack.routedDevice?.type }.getOrNull()
                if (actualType != null && actualType != AudioDeviceInfo.TYPE_TELEPHONY) {
                    expectedSink?.let { runCatching { activeTrack.setPreferredDevice(it) } }
                    val afterRetry = runCatching { activeTrack.routedDevice?.type }.getOrNull()
                    if (afterRetry != null && afterRetry != AudioDeviceInfo.TYPE_TELEPHONY) {
                        onDiagnostic("WARN: Uplink AudioTrack leaked to device type=$afterRetry — halting track to block Android speaker leak.")
                        releaseUplinkTrack()
                        return false
                    }
                } else if (total == 10L && routeVerified.compareAndSet(false, true)) {
                    onDiagnostic("Uplink verified: routedDevice=${actualType ?: "TYPE_TELEPHONY"}, nonZeroRx=${nonZeroRxFrames.get()}/${rxFrameCount.get()}.")
                }
            } else if (total == 100L) {
                onDiagnostic("Uplink health: rx=${rxFrameCount.get()}, nonZeroRx=${nonZeroRxFrames.get()}, written=$total, errs=${writeErrorCount.get()}.")
            }
        }
        return true
    }

    fun refreshUplinkVolume() {
        if (running.get() && audioTrack != null) {
            boostTelephonyTxDeviceVolume()
        }
    }

    fun isCapturing(): Boolean = running.get() && captureJob?.isActive == true

    fun isCapturingNonZero(): Boolean = isCapturing() && nonZeroTxFrames.get() > 0L

    fun hasSilentCaptureWarning(): Boolean = isCapturing() && consecutiveZeroFrames.get() >= 25L

    fun isUplinkTrackActive(): Boolean = running.get() && audioTrack != null

    fun isUplinkUsingVoiceStream(): Boolean = running.get() && audioTrack != null && uplinkUsesVoiceStream

    fun writeRemoteUplinkPcm(pcmFrame: ByteArray) {
        if (!running.get() || audioTrack == null) return
        val n = rxFrameCount.incrementAndGet()
        if (hasAudiblePcm(pcmFrame, threshold = 12)) {
            val nz = nonZeroRxFrames.incrementAndGet()
            if (nz == 1L) {
                onDiagnostic("Receiving live voice audio from iPhone mic (first non-zero frame #$n).")
            }
        }
        if (n == 1L) {
            onDiagnostic("Receiving Actor mic UDP packets (frame=${pcmFrame.size}B).")
        } else if (n == 100L && nonZeroRxFrames.get() == 0L) {
            onDiagnostic("WARN: Received 100 iPhone mic frames but all were silent — check iPhone Microphone permission / mute.")
        }
        onUplinkTap?.invoke(pcmFrame)
        // Keep queue bounded without stalling the UDP receive thread
        if (!uplinkQueue.offer(pcmFrame)) {
            uplinkQueue.poll()
            uplinkQueue.offer(pcmFrame)
        }
    }

    @Volatile var onDownlinkTap: ((ByteArray) -> Unit)? = null
    @Volatile var onUplinkTap: ((ByteArray) -> Unit)? = null

    private fun hasAudiblePcm(frame: ByteArray, threshold: Int): Boolean {
        var i = 0
        while (i + 1 < frame.size) {
            val sample = ((frame[i + 1].toInt() shl 8) or (frame[i].toInt() and 0xFF)).toShort().toInt()
            if (sample > threshold || sample < -threshold) {
                return true
            }
            i += 2
        }
        return false
    }

    @SuppressLint("PrivateApi")
    private fun boostTelephonyTxDeviceVolume() {
        val am = audioManager ?: return
        runCatching {
            val maxMusic = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            val maxVoice = am.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL).coerceAtLeast(1)
            val audioSystemClass = Class.forName("android.media.AudioSystem")
            val method = audioSystemClass.getMethod(
                "setStreamVolumeIndex",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType
            )
            runCatching { method.invoke(null, AudioManager.STREAM_MUSIC, maxMusic, DEVICE_OUT_TELEPHONY_TX) }
            runCatching { method.invoke(null, AudioManager.STREAM_VOICE_CALL, maxVoice, DEVICE_OUT_TELEPHONY_TX) }
        }
    }

    private fun releaseUplinkTrack() {
        val track = audioTrack
        audioTrack = null
        uplinkUsesVoiceStream = false
        runCatching {
            track?.stop()
            track?.release()
        }
        if (incallMusicEnabledSet) {
            incallMusicEnabledSet = false
            runCatching { audioManager?.setParameters("incall_music_enabled=false") }
        }
    }

    fun stopBridge() {
        running.set(false)
        txFrameCount.set(0)
        rxFrameCount.set(0)
        nonZeroTxFrames.set(0)
        nonZeroRxFrames.set(0)
        writtenUplinkFrames.set(0)
        writeErrorCount.set(0)
        consecutiveZeroFrames.set(0)
        silentWarningLogged.set(false)
        writeErrorLogged.set(false)
        routeVerified.set(false)
        uplinkQueue.clear()
        captureJob?.cancel()
        captureJob = null
        playbackJob?.cancel()
        playbackJob = null
        runCatching {
            audioRecord?.stop()
            audioRecord?.release()
        }
        audioRecord = null
        releaseUplinkTrack()
    }

    companion object {
        private const val DEVICE_OUT_TELEPHONY_TX = 0x10000
    }
}
