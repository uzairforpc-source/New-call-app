package com.trrn.relay.gateway

import android.content.Context
import android.util.Base64
import com.trrn.relay.protocol.CallRecordingEntry
import com.trrn.relay.protocol.TrrnConstants
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Local mixed 16 kHz 16-bit mono WAV call recorder.
 * Stores recordings privately inside app storage (`filesDir/recordings`).
 */
class CallRecorder(private val context: Context) {
    private val dir = File(context.filesDir, "recordings").apply { mkdirs() }
    private val recording = AtomicBoolean(false)
    private var currentFile: File? = null
    private var currentId: String? = null
    private var currentNumber: String = ""
    private var currentDirection: String = "out"
    private var startedAtMs: Long = 0L
    private var dataBytesWritten: Long = 0L
    private var output: RandomAccessFile? = null
    private var latestUplinkFrame: ByteArray? = null
    private val lock = Any()

    fun isRecording(): Boolean = recording.get()

    fun start(number: String, direction: String): CallRecordingEntry? {
        synchronized(lock) {
            if (recording.get()) return currentEntryLocked()
            dir.mkdirs()
            val id = "rec-${System.currentTimeMillis()}-${UUID.randomUUID().toString().take(6)}"
            val safeFile = File(dir, "$id.wav")
            return runCatching {
                val raf = RandomAccessFile(safeFile, "rw")
                raf.setLength(0L)
                raf.write(buildWavHeader(0L))
                currentFile = safeFile
                currentId = id
                currentNumber = number.ifBlank { "Unknown" }
                currentDirection = direction
                startedAtMs = System.currentTimeMillis()
                dataBytesWritten = 0L
                latestUplinkFrame = null
                output = raf
                recording.set(true)
                writeMeta(id, currentNumber, currentDirection, startedAtMs)
                currentEntryLocked()
            }.getOrNull()
        }
    }

    fun onUplinkFrame(pcmFrame: ByteArray) {
        if (!recording.get()) return
        synchronized(lock) {
            latestUplinkFrame = pcmFrame.copyOf()
        }
    }

    fun onDownlinkFrame(pcmFrame: ByteArray) {
        if (!recording.get()) return
        synchronized(lock) {
            val raf = output ?: return
            val uplink = latestUplinkFrame
            latestUplinkFrame = null
            val mixed = mixFrames(pcmFrame, uplink)
            runCatching {
                raf.write(mixed)
                dataBytesWritten += mixed.size.toLong()
            }
        }
    }

    fun stop(): CallRecordingEntry? {
        synchronized(lock) {
            if (!recording.getAndSet(false)) return null
            val raf = output
            output = null
            val file = currentFile
            val id = currentId
            val num = currentNumber
            val dirStr = currentDirection
            val ts = startedAtMs
            val dataSize = dataBytesWritten
            currentFile = null
            currentId = null
            latestUplinkFrame = null

            runCatching {
                if (raf != null) {
                    raf.seek(0L)
                    raf.write(buildWavHeader(dataSize))
                    raf.close()
                }
            }

            if (file == null || id == null || dataSize < 3200L) {
                runCatching { file?.delete() }
                if (id != null) runCatching { File(dir, "$id.meta").delete() }
                return null
            }

            val durSec = (dataSize / (TrrnConstants.SAMPLE_RATE_HZ * 2L)).toInt().coerceAtLeast(1)
            return CallRecordingEntry(
                id = id,
                number = num,
                direction = dirStr,
                durationSec = durSec,
                sizeBytes = file.length(),
                timestampMs = ts
            )
        }
    }

    fun listRecordings(): List<CallRecordingEntry> {
        val files = dir.listFiles { f -> f.isFile && f.extension.equals("wav", ignoreCase = true) }
            .orEmpty()
            .sortedByDescending { it.lastModified() }
        return files.mapNotNull { file ->
            val id = file.nameWithoutExtension
            val meta = readMeta(id)
            val dataSize = (file.length() - 44L).coerceAtLeast(0L)
            val durSec = (dataSize / (TrrnConstants.SAMPLE_RATE_HZ * 2L)).toInt().coerceAtLeast(1)
            CallRecordingEntry(
                id = id,
                number = meta.first.ifBlank { "Unknown" },
                direction = meta.second.ifBlank { "out" },
                durationSec = durSec,
                sizeBytes = file.length(),
                timestampMs = meta.third.takeIf { it > 0L } ?: file.lastModified()
            )
        }
    }

    fun readRecordingBase64(id: String): String? {
        if (id.contains("/") || id.contains("\\") || id.contains("..")) return null
        val file = File(dir, "$id.wav")
        if (!file.exists() || file.length() > 8_000_000L) return null
        return runCatching {
            Base64.encodeToString(file.readBytes(), Base64.NO_WRAP)
        }.getOrNull()
    }

    fun deleteRecording(id: String): Boolean {
        if (id.contains("/") || id.contains("\\") || id.contains("..")) return false
        val wav = File(dir, "$id.wav")
        val meta = File(dir, "$id.meta")
        val deleted = wav.delete()
        runCatching { meta.delete() }
        return deleted
    }

    private fun currentEntryLocked(): CallRecordingEntry? {
        val id = currentId ?: return null
        val durSec = ((System.currentTimeMillis() - startedAtMs) / 1000L).toInt().coerceAtLeast(0)
        return CallRecordingEntry(
            id = id,
            number = currentNumber,
            direction = currentDirection,
            durationSec = durSec,
            sizeBytes = dataBytesWritten + 44L,
            timestampMs = startedAtMs
        )
    }

    private fun mixFrames(downlink: ByteArray, uplink: ByteArray?): ByteArray {
        if (uplink == null || uplink.isEmpty()) return downlink
        val out = ByteArray(downlink.size)
        var i = 0
        while (i + 1 < downlink.size) {
            val d = ((downlink[i + 1].toInt() shl 8) or (downlink[i].toInt() and 0xFF)).toShort().toInt()
            val u = if (i + 1 < uplink.size) {
                ((uplink[i + 1].toInt() shl 8) or (uplink[i].toInt() and 0xFF)).toShort().toInt()
            } else 0
            val mixed = (d + u).coerceIn(-32768, 32767)
            out[i] = (mixed and 0xFF).toByte()
            out[i + 1] = ((mixed ushr 8) and 0xFF).toByte()
            i += 2
        }
        return out
    }

    private fun buildWavHeader(dataBytes: Long): ByteArray {
        val sampleRate = TrrnConstants.SAMPLE_RATE_HZ
        val channels = 1
        val bitsPerSample = 16
        val byteRate = sampleRate * channels * (bitsPerSample / 8)
        val blockAlign = channels * (bitsPerSample / 8)
        val totalSize = (dataBytes + 36L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val dataLen = dataBytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val baos = ByteArrayOutputStream(44)
        val buf = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("RIFF".toByteArray(Charsets.US_ASCII))
        buf.putInt(totalSize)
        buf.put("WAVE".toByteArray(Charsets.US_ASCII))
        buf.put("fmt ".toByteArray(Charsets.US_ASCII))
        buf.putInt(16)
        buf.putShort(1.toShort())
        buf.putShort(channels.toShort())
        buf.putInt(sampleRate)
        buf.putInt(byteRate)
        buf.putShort(blockAlign.toShort())
        buf.putShort(bitsPerSample.toShort())
        buf.put("data".toByteArray(Charsets.US_ASCII))
        buf.putInt(dataLen)
        baos.write(buf.array())
        return baos.toByteArray()
    }

    private fun writeMeta(id: String, number: String, direction: String, timestampMs: Long) {
        runCatching {
            val clean = number.replace("|", " ")
            File(dir, "$id.meta").writeText("$clean|$direction|$timestampMs")
        }
    }

    private fun readMeta(id: String): Triple<String, String, Long> {
        return runCatching {
            val parts = File(dir, "$id.meta").readText().split("|")
            Triple(
                parts.getOrNull(0).orEmpty(),
                parts.getOrNull(1).orEmpty().ifBlank { "out" },
                parts.getOrNull(2)?.toLongOrNull() ?: 0L
            )
        }.getOrDefault(Triple("Unknown", "out", 0L))
    }
}
