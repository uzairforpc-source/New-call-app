package com.trrn.relay.protocol

/**
 * Pure-Kotlin 4:1 IMA ADPCM codec for 16 kHz mono 16-bit PCM voice frames.
 * Compresses a 640-byte (320-sample, 20 ms) frame down to 164 bytes (4-byte predictor header + 160 nibble bytes),
 * cutting wireless bandwidth by ~74% for smoother calls on weak Wi-Fi or hotspots with zero native dependencies.
 */
object ImaAdpcmCodec {
    private val INDEX_TABLE = intArrayOf(
        -1, -1, -1, -1, 2, 4, 6, 8,
        -1, -1, -1, -1, 2, 4, 6, 8
    )

    private val STEP_TABLE = intArrayOf(
        7, 8, 9, 10, 11, 12, 13, 14, 16, 17,
        19, 21, 23, 25, 28, 31, 34, 37, 41, 45,
        50, 55, 60, 66, 73, 80, 88, 97, 107, 118,
        130, 143, 157, 173, 190, 209, 230, 253, 279, 307,
        337, 371, 408, 449, 494, 544, 598, 658, 724, 796,
        876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066,
        2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871, 5358,
        5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899,
        15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767
    )

    /**
     * Stateless per-frame encoder so lost UDP packets never desync future frames.
     * Header (4 bytes): predictor LE int16 (bytes 0..1), stepIndex uint8 (byte 2), reserved 0 (byte 3).
     */
    fun encode(pcmLe16: ByteArray): ByteArray {
        val sampleCount = pcmLe16.size / 2
        if (sampleCount <= 0) return ByteArray(0)
        val outSize = 4 + ((sampleCount + 1) / 2)
        val out = ByteArray(outSize)

        var predictor = ((pcmLe16[1].toInt() shl 8) or (pcmLe16[0].toInt() and 0xFF)).toShort().toInt()
        var stepIndex = 0

        out[0] = (predictor and 0xFF).toByte()
        out[1] = ((predictor ushr 8) and 0xFF).toByte()
        out[2] = stepIndex.toByte()
        out[3] = 0

        var outIdx = 4
        var highNibble = false
        var packed = 0

        var i = 0
        while (i < sampleCount) {
            val sample = ((pcmLe16[i * 2 + 1].toInt() shl 8) or (pcmLe16[i * 2].toInt() and 0xFF)).toShort().toInt()
            var diff = sample - predictor
            var sign = 0
            if (diff < 0) {
                sign = 8
                diff = -diff
            }

            val step = STEP_TABLE[stepIndex]
            var delta = 0
            var vpDiff = step shr 3

            if (diff >= step) {
                delta = delta or 4
                diff -= step
                vpDiff += step
            }
            val step2 = step shr 1
            if (diff >= step2) {
                delta = delta or 2
                diff -= step2
                vpDiff += step2
            }
            val step4 = step shr 2
            if (diff >= step4) {
                delta = delta or 1
                vpDiff += step4
            }

            predictor = if (sign != 0) predictor - vpDiff else predictor + vpDiff
            predictor = predictor.coerceIn(-32768, 32767)

            val code = (delta or sign) and 0x0F
            stepIndex = (stepIndex + INDEX_TABLE[code]).coerceIn(0, 88)

            if (!highNibble) {
                packed = code
                highNibble = true
            } else {
                out[outIdx++] = (packed or (code shl 4)).toByte()
                highNibble = false
            }
            i++
        }
        if (highNibble && outIdx < out.size) {
            out[outIdx] = packed.toByte()
        }
        return out
    }

    fun decode(adpcm: ByteArray, expectedSamples: Int = TrrnConstants.SAMPLES_PER_FRAME): ByteArray {
        if (adpcm.size < 4) return ByteArray(0)
        var predictor = ((adpcm[1].toInt() shl 8) or (adpcm[0].toInt() and 0xFF)).toShort().toInt()
        var stepIndex = (adpcm[2].toInt() and 0xFF).coerceIn(0, 88)

        val maxSamples = (adpcm.size - 4) * 2
        val sampleCount = expectedSamples.coerceAtMost(maxSamples)
        val pcm = ByteArray(sampleCount * 2)

        for (i in 0 until sampleCount) {
            val packed = adpcm[4 + (i / 2)].toInt() and 0xFF
            val code = if ((i and 1) == 0) (packed and 0x0F) else (packed ushr 4)
            val step = STEP_TABLE[stepIndex]

            var vpDiff = step shr 3
            if ((code and 4) != 0) vpDiff += step
            if ((code and 2) != 0) vpDiff += step shr 1
            if ((code and 1) != 0) vpDiff += step shr 2

            predictor = if ((code and 8) != 0) predictor - vpDiff else predictor + vpDiff
            predictor = predictor.coerceIn(-32768, 32767)

            stepIndex = (stepIndex + INDEX_TABLE[code]).coerceIn(0, 88)

            pcm[i * 2] = (predictor and 0xFF).toByte()
            pcm[i * 2 + 1] = ((predictor ushr 8) and 0xFF).toByte()
        }
        return pcm
    }
}

/**
 * Sliding-window replay detector for UDP audio sequence numbers.
 */
class ReplayWindow(private val windowSize: Int = 64) {
    private var initialized = false
    private var highestSeq = 0L
    private var bitmap = 0L // tracks last 64 sequences below highestSeq

    @Synchronized
    fun accept(seq: Int): Boolean {
        val u = seq.toLong() and 0xFFFFFFFFL
        if (!initialized) {
            initialized = true
            highestSeq = u
            bitmap = 1L
            return true
        }
        if (u > highestSeq) {
            val shift = u - highestSeq
            bitmap = if (shift >= windowSize) 1L else ((bitmap shl shift.toInt()) or 1L)
            highestSeq = u
            return true
        }
        val diff = highestSeq - u
        if (diff >= windowSize) return false
        val bit = 1L shl diff.toInt()
        if ((bitmap and bit) != 0L) return false
        bitmap = bitmap or bit
        return true
    }

    @Synchronized
    fun reset() {
        initialized = false
        highestSeq = 0L
        bitmap = 0L
    }
}

/**
 * Per-client PIN brute-force protection with exponential lockout.
 */
class PinRateLimiter(
    private val maxFreeAttempts: Int = 5,
    private val baseLockoutMs: Long = 15_000L,
    private val maxLockoutMs: Long = 300_000L
) {
    private data class Entry(var failures: Int = 0, var lockedUntilMs: Long = 0L)
    private val entries = HashMap<String, Entry>()

    @Synchronized
    fun remainingLockoutMs(clientKey: String, nowMs: Long = System.currentTimeMillis()): Long {
        val entry = entries[clientKey] ?: return 0L
        return (entry.lockedUntilMs - nowMs).coerceAtLeast(0L)
    }

    @Synchronized
    fun recordFailure(clientKey: String, nowMs: Long = System.currentTimeMillis()): Long {
        val entry = entries.getOrPut(clientKey) { Entry() }
        entry.failures += 1
        if (entry.failures >= maxFreeAttempts) {
            val exponent = (entry.failures - maxFreeAttempts).coerceIn(0, 6)
            val lockout = (baseLockoutMs shl exponent).coerceAtMost(maxLockoutMs)
            entry.lockedUntilMs = nowMs + lockout
            return lockout
        }
        return 0L
    }

    @Synchronized
    fun recordSuccess(clientKey: String) {
        entries.remove(clientKey)
    }
}

/**
 * Bounded SMS deduplication cache (replaces single-slot lastKey check).
 */
class SmsDedupeCache(
    private val maxEntries: Int = 64,
    private val windowMs: Long = 6_000L
) {
    private val seen = LinkedHashMap<String, Long>(maxEntries, 0.75f, false)

    @Synchronized
    fun isDuplicate(sender: String, body: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val normalizedBody = body.trim()
        val senderKey = sender.filter { it.isDigit() }.takeLast(10).ifEmpty { sender.trim().lowercase() }
        val key = "$senderKey|$normalizedBody"
        val prev = seen[key]
        if (prev != null && nowMs - prev < windowMs) {
            return true
        }
        seen[key] = nowMs
        while (seen.size > maxEntries) {
            val first = seen.entries.iterator()
            if (first.hasNext()) {
                first.next()
                first.remove()
            } else {
                break
            }
        }
        return false
    }
}
