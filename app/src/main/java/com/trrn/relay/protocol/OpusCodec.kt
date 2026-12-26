package com.trrn.relay.protocol

import io.github.jaredmdobson.concentus.OpusApplication
import io.github.jaredmdobson.concentus.OpusDecoder
import io.github.jaredmdobson.concentus.OpusEncoder
import io.github.jaredmdobson.concentus.OpusSignal

/**
 * Thread-safe RFC 6716 Opus wideband VoIP codec (16 kHz, mono, 20 ms / 320 samples).
 * Uses pure-Java Concentus so it runs identically on Android and JVM unit tests with zero NDK/CMake.
 * Separate encoder and decoder locks keep full-duplex TX and RX contention-free.
 */
class OpusCodec(
    private val sampleRateHz: Int = TrrnConstants.SAMPLE_RATE_HZ,
    private val channels: Int = TrrnConstants.CHANNELS,
    private val frameSamples: Int = TrrnConstants.SAMPLES_PER_FRAME,
    private val bitrateBps: Int = DEFAULT_BITRATE_BPS
) {
    private val encLock = Any()
    private val decLock = Any()

    private var encoder: OpusEncoder? = null
    private var decoder: OpusDecoder? = null

    private val encPcm = ShortArray(frameSamples * channels)
    private val encOut = ByteArray(MAX_PACKET_BYTES)
    private val decPcm = ShortArray(MAX_DECODE_SAMPLES * channels)

    init {
        synchronized(encLock) { createEncoderLocked() }
        synchronized(decLock) { createDecoderLocked() }
    }

    private fun createEncoderLocked(): OpusEncoder? {
        return runCatching {
            OpusEncoder(sampleRateHz, channels, OpusApplication.OPUS_APPLICATION_VOIP).apply {
                setBitrate(bitrateBps)
                setComplexity(3)
                setSignalType(OpusSignal.OPUS_SIGNAL_VOICE)
                setUseInbandFEC(true)
                setPacketLossPercent(5)
            }
        }.getOrNull().also { encoder = it }
    }

    private fun createDecoderLocked(): OpusDecoder? {
        return runCatching {
            OpusDecoder(sampleRateHz, channels)
        }.getOrNull().also { decoder = it }
    }

    /**
     * Encodes exactly one 20 ms little-endian 16-bit PCM frame (640 bytes at 16 kHz mono).
     * Returns null on invalid length or encoder error so callers can seamlessly fall back to IMA ADPCM.
     */
    fun encode(pcmLe: ByteArray): ByteArray? {
        val expectedBytes = frameSamples * channels * 2
        if (pcmLe.size != expectedBytes) return null
        return synchronized(encLock) {
            val enc = encoder ?: createEncoderLocked() ?: return@synchronized null
            try {
                val sampleCount = frameSamples * channels
                for (i in 0 until sampleCount) {
                    val lo = pcmLe[i * 2].toInt() and 0xFF
                    val hi = pcmLe[i * 2 + 1].toInt()
                    encPcm[i] = ((hi shl 8) or lo).toShort()
                }
                val encodedLen = enc.encode(encPcm, 0, frameSamples, encOut, 0, encOut.size)
                if (encodedLen <= 0) null else encOut.copyOf(encodedLen)
            } catch (_: Throwable) {
                null
            }
        }
    }

    /**
     * Decodes a single Opus packet into little-endian 16-bit PCM bytes.
     * Returns an empty ByteArray on corrupt/invalid data.
     */
    fun decode(opusPacket: ByteArray): ByteArray {
        if (opusPacket.isEmpty()) return ByteArray(0)
        return synchronized(decLock) {
            val dec = decoder ?: createDecoderLocked() ?: return@synchronized ByteArray(0)
            try {
                val decodedSamples = dec.decode(opusPacket, 0, opusPacket.size, decPcm, 0, MAX_DECODE_SAMPLES, false)
                if (decodedSamples <= 0) return@synchronized ByteArray(0)
                val totalShorts = decodedSamples * channels
                val out = ByteArray(totalShorts * 2)
                for (i in 0 until totalShorts) {
                    val s = decPcm[i].toInt()
                    out[i * 2] = (s and 0xFF).toByte()
                    out[i * 2 + 1] = ((s ushr 8) and 0xFF).toByte()
                }
                out
            } catch (_: Throwable) {
                ByteArray(0)
            }
        }
    }

    /**
     * Runs native Opus Packet Loss Concealment (PLC) for one missing 20 ms frame.
     */
    fun decodeLossConcealment(): ByteArray {
        return synchronized(decLock) {
            val dec = decoder ?: createDecoderLocked() ?: return@synchronized ByteArray(0)
            try {
                val decodedSamples = dec.decode(null, 0, 0, decPcm, 0, frameSamples, false)
                if (decodedSamples <= 0) return@synchronized ByteArray(0)
                val totalShorts = decodedSamples * channels
                val out = ByteArray(totalShorts * 2)
                for (i in 0 until totalShorts) {
                    val s = decPcm[i].toInt()
                    out[i * 2] = (s and 0xFF).toByte()
                    out[i * 2 + 1] = ((s ushr 8) and 0xFF).toByte()
                }
                out
            } catch (_: Throwable) {
                ByteArray(0)
            }
        }
    }

    fun reset() {
        synchronized(encLock) {
            try {
                encoder?.resetState()
            } catch (_: Throwable) {
                createEncoderLocked()
            }
        }
        synchronized(decLock) {
            try {
                decoder?.resetState()
            } catch (_: Throwable) {
                createDecoderLocked()
            }
        }
    }

    companion object {
        const val DEFAULT_BITRATE_BPS = 16_000
        private const val MAX_PACKET_BYTES = 1275
        private const val MAX_DECODE_SAMPLES = 960 // up to 60 ms at 16 kHz
    }
}
