package com.trrn.relay.terminal

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import com.trrn.relay.protocol.TrrnConstants
import com.trrn.relay.protocol.UdpAudioCipher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Unprivileged Terminal audio engine designed to run cleanly inside Twoyi on iPhone.
 * Uses only standard Android AudioRecord (MIC / VOICE_COMMUNICATION) and AudioTrack
 * routed to Twoyi's virtualized audio stack. Never touches iOS cellular audio.
 */
class TerminalAudioEngine(
    private val context: Context,
    private val onDiagnostic: (String) -> Unit
) {
    private val audioManager = context.getSystemService(AudioManager::class.java)
    private val active = AtomicBoolean(false)
    private val muted = AtomicBoolean(false)
    private val speakerOn = AtomicBoolean(false)

    private var socket: DatagramSocket? = null
    private var cipher: UdpAudioCipher? = null
    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null
    private var aec: AcousticEchoCanceler? = null
    private var ns: NoiseSuppressor? = null
    private var txJob: Job? = null
    private var rxJob: Job? = null
    private val sequence = AtomicInteger(0)

    @SuppressLint("MissingPermission")
    fun start(
        scope: CoroutineScope,
        gatewayIp: String,
        udpPort: Int,
        sessionToken: String
    ) {
        stop()
        cipher = UdpAudioCipher(sessionToken)

        val minRecBuf = AudioRecord.getMinBufferSize(
            TrrnConstants.SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(TrrnConstants.PCM_BYTES_PER_FRAME * 4)

        val minPlayBuf = AudioTrack.getMinBufferSize(
            TrrnConstants.SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(TrrnConstants.PCM_BYTES_PER_FRAME * 4)

        val rec = runCatching {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                TrrnConstants.SAMPLE_RATE_HZ,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minRecBuf
            )
        }.getOrNull()

        if (rec == null || rec.state != AudioRecord.STATE_INITIALIZED) {
            onDiagnostic("ERROR: Terminal AudioRecord initialization failed inside Twoyi.")
            rec?.release()
            return
        }

        if (AcousticEchoCanceler.isAvailable()) {
            aec = AcousticEchoCanceler.create(rec.audioSessionId)?.apply { enabled = true }
            onDiagnostic("AcousticEchoCanceler enabled on Terminal mic.")
        } else {
            onDiagnostic("AcousticEchoCanceler unavailable in container; continuing without AEC.")
        }

        if (NoiseSuppressor.isAvailable()) {
            ns = NoiseSuppressor.create(rec.audioSessionId)?.apply { enabled = true }
        }

        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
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
            .setBufferSizeInBytes(minPlayBuf)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        @Suppress("DEPRECATION")
        audioManager.isSpeakerphoneOn = speakerOn.get()

        val sock = DatagramSocket()
        val remoteAddr = InetSocketAddress(gatewayIp, udpPort)
        socket = sock
        audioRecord = rec
        audioTrack = track

        active.set(true)
        rec.startRecording()
        track.play()

        txJob = scope.launch(Dispatchers.IO) {
            val pcm = ByteArray(TrrnConstants.PCM_BYTES_PER_FRAME)
            while (isActive && active.get()) {
                val read = rec.read(pcm, 0, pcm.size)
                if (read == pcm.size) {
                    val payload = if (muted.get()) ByteArray(pcm.size) else pcm
                    val encrypted = cipher?.encryptFrame(
                        payload,
                        sequence.incrementAndGet(),
                        (System.currentTimeMillis() and 0x7FFFFFFFL).toInt()
                    ) ?: continue
                    runCatching {
                        sock.send(DatagramPacket(encrypted, encrypted.size, remoteAddr))
                    }
                }
            }
        }

        rxJob = scope.launch(Dispatchers.IO) {
            val buf = ByteArray(2048)
            val packet = DatagramPacket(buf, buf.size)
            while (isActive && active.get()) {
                runCatching {
                    sock.receive(packet)
                    val decoded = cipher?.decryptFrame(packet.data, packet.length)
                    if (decoded != null) {
                        track.write(decoded.second, 0, decoded.second.size)
                    }
                }
            }
        }
        onDiagnostic("Terminal UDP :$udpPort 16kHz PCM relay started.")
    }

    fun setMuted(isMuted: Boolean) {
        muted.set(isMuted)
    }

    fun setSpeakerphone(enabled: Boolean) {
        speakerOn.set(enabled)
        @Suppress("DEPRECATION")
        audioManager.isSpeakerphoneOn = enabled
    }

    fun stop() {
        active.set(false)
        txJob?.cancel()
        rxJob?.cancel()
        txJob = null
        rxJob = null
        runCatching { aec?.release() }
        runCatching { ns?.release() }
        aec = null
        ns = null
        runCatching {
            audioRecord?.stop()
            audioRecord?.release()
        }
        audioRecord = null
        runCatching {
            audioTrack?.stop()
            audioTrack?.release()
        }
        audioTrack = null
        runCatching { socket?.close() }
        socket = null
        audioManager.mode = AudioManager.MODE_NORMAL
    }
}
