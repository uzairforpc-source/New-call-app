package com.trrn.relay

import com.trrn.relay.protocol.BackoffCalculator
import com.trrn.relay.protocol.EmergencyGuard
import com.trrn.relay.protocol.ImaAdpcmCodec
import com.trrn.relay.protocol.PinRateLimiter
import com.trrn.relay.protocol.ReplayWindow
import com.trrn.relay.protocol.SmsDedupeCache
import com.trrn.relay.protocol.TrrnConstants
import com.trrn.relay.protocol.UdpAudioCipher
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import kotlin.math.sin

class TrrnProtocolTest {
    @Test
    fun emergencyNumbersAreBlocked() {
        assertTrue(EmergencyGuard.isEmergencyNumber("911"))
        assertTrue(EmergencyGuard.isEmergencyNumber("112"))
        assertTrue(EmergencyGuard.isEmergencyNumber("999"))
        assertFalse(EmergencyGuard.isEmergencyNumber("+14155550199"))
    }

    @Test
    fun exponentialBackoffScalesAndCaps() {
        assertEquals(1000L, BackoffCalculator.nextDelayMs(0))
        assertEquals(2000L, BackoffCalculator.nextDelayMs(1))
        assertEquals(4000L, BackoffCalculator.nextDelayMs(2))
        assertEquals(30000L, BackoffCalculator.nextDelayMs(6))
    }

    @Test
    fun udpAudioCipherRoundTripsPcmFrame() {
        val cipher = UdpAudioCipher("tok_test_secret_123")
        val pcm = ByteArray(TrrnConstants.PCM_BYTES_PER_FRAME) { (it % 127).toByte() }
        val packet = cipher.encryptFrame(pcm, 7, 1000, compressAdpcm = false)
        val decrypted = cipher.decryptFrame(packet, packet.size)
        assertNotNull(decrypted)
        assertEquals(7, decrypted!!.first)
        assertArrayEquals(pcm, decrypted.second)
    }

    @Test
    fun udpAudioCipherCompressesAndRoundTripsAdpcmFrame() {
        val cipher = UdpAudioCipher("tok_adpcm_secret_456")
        val pcm = ByteArray(TrrnConstants.PCM_BYTES_PER_FRAME)
        for (i in 0 until TrrnConstants.SAMPLES_PER_FRAME) {
            val sample = (sin(i * 0.15) * 12000.0).toInt().toShort()
            pcm[i * 2] = (sample.toInt() and 0xFF).toByte()
            pcm[i * 2 + 1] = ((sample.toInt() ushr 8) and 0xFF).toByte()
        }
        val packet = cipher.encryptFrame(pcm, 1, 1000, compressAdpcm = true, useOpus = false)
        assertEquals("ADPCM flag byte should be 0x03", 0x03.toByte(), packet[3])
        assertTrue("ADPCM packet should be far smaller than raw PCM", packet.size < 250)
        val decrypted = cipher.decryptFrame(packet, packet.size)
        assertNotNull(decrypted)
        assertEquals(TrrnConstants.PCM_BYTES_PER_FRAME, decrypted!!.second.size)
    }

    @Test
    fun udpAudioCipherCompressesAndRoundTripsOpusFrame() {
        val cipher = UdpAudioCipher("tok_opus_secret_789")
        val pcm = ByteArray(TrrnConstants.PCM_BYTES_PER_FRAME)
        for (i in 0 until TrrnConstants.SAMPLES_PER_FRAME) {
            val sample = (sin(i * 0.15) * 12000.0).toInt().toShort()
            pcm[i * 2] = (sample.toInt() and 0xFF).toByte()
            pcm[i * 2 + 1] = ((sample.toInt() ushr 8) and 0xFF).toByte()
        }
        // Encode a couple of frames so Opus stabilizes bitrate/frame size
        var lastPacket: ByteArray? = null
        for (seq in 1..3) {
            val packet = cipher.encryptFrame(pcm, seq, seq * 20, compressAdpcm = true, useOpus = true)
            assertEquals("Opus flag byte should be 0x05", 0x05.toByte(), packet[3])
            val decrypted = cipher.decryptFrame(packet, packet.size)
            assertNotNull("Opus frame $seq must decrypt and decode cleanly", decrypted)
            assertEquals(seq, decrypted!!.first)
            assertEquals(TrrnConstants.PCM_BYTES_PER_FRAME, decrypted.second.size)
            lastPacket = packet
        }
        assertTrue("Opus packet should be compact (< 160 bytes)", lastPacket!!.size < 160)
    }

    @Test
    fun udpAudioCipherRejectsPlaintextAndReplayPackets() {
        val cipher = UdpAudioCipher("tok_sec_789")
        val fakePlaintext = ByteBuffer.allocate(TrrnConstants.UDP_HEADER_SIZE + TrrnConstants.GCM_NONCE_SIZE + 32)
            .putShort(TrrnConstants.UDP_MAGIC)
            .put(TrrnConstants.PROTOCOL_VERSION.toByte())
            .put(0x00.toByte()) // plaintext flag MUST be rejected
            .putInt(1)
            .putInt(100)
            .array()
        assertNull(cipher.decryptFrame(fakePlaintext, fakePlaintext.size))

        val pcm = ByteArray(TrrnConstants.PCM_BYTES_PER_FRAME)
        val valid = cipher.encryptFrame(pcm, 42, 2000, compressAdpcm = false)
        assertNotNull(cipher.decryptFrame(valid, valid.size))
        assertNull("Replayed packet must be rejected", cipher.decryptFrame(valid, valid.size))
    }

    @Test
    fun imaAdpcmMatches4To1Size() {
        val pcm = ByteArray(TrrnConstants.PCM_BYTES_PER_FRAME)
        val encoded = ImaAdpcmCodec.encode(pcm)
        assertEquals(164, encoded.size)
        val decoded = ImaAdpcmCodec.decode(encoded)
        assertEquals(TrrnConstants.PCM_BYTES_PER_FRAME, decoded.size)
    }

    @Test
    fun replayWindowAcceptsOutOfOrderAndRejectsDupes() {
        val rw = ReplayWindow(64)
        assertTrue(rw.accept(10))
        assertTrue(rw.accept(8))
        assertFalse(rw.accept(10))
        assertFalse(rw.accept(8))
        assertTrue(rw.accept(12))
        assertTrue(rw.accept(11))
        assertFalse(rw.accept(11))
    }

    @Test
    fun pinRateLimiterLocksOutAfterRepeatedFailures() {
        val limiter = PinRateLimiter(maxFreeAttempts = 3, baseLockoutMs = 15_000L, maxLockoutMs = 60_000L)
        assertEquals(0L, limiter.recordFailure("192.168.1.5", 1000L))
        assertEquals(0L, limiter.recordFailure("192.168.1.5", 2000L))
        assertTrue(limiter.recordFailure("192.168.1.5", 3000L) >= 15_000L)
        assertTrue(limiter.remainingLockoutMs("192.168.1.5", 4000L) > 0L)
        limiter.recordSuccess("192.168.1.5")
        assertEquals(0L, limiter.remainingLockoutMs("192.168.1.5", 4000L))
    }

    @Test
    fun smsDedupeCacheHandlesMultipleSenders() {
        val cache = SmsDedupeCache(maxEntries = 16, windowMs = 5_000L)
        assertFalse(cache.isDuplicate("+923001111111", "OTP 1234", 1000L))
        assertFalse(cache.isDuplicate("+923002222222", "Hello", 1100L))
        assertTrue(cache.isDuplicate("+923001111111", "OTP 1234", 2000L))
        assertFalse(cache.isDuplicate("+923001111111", "OTP 1234", 7000L))
    }
}
