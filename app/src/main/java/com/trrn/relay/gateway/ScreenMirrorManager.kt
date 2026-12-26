package com.trrn.relay.gateway

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.PowerManager
import android.util.Base64
import android.util.DisplayMetrics
import android.view.WindowManager
import com.trrn.relay.protocol.TrrnConstants
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

/**
 * Ultra-low-latency Android screen mirror targeting 50–60 FPS realtime:
 *
 * Primary path:  Hardware MediaCodec H.264/AVC via [TrrnRootBridge] (root app_process)
 *                streamed over a dedicated TCP_NODELAY socket (port 47806) with zero disk I/O,
 *                zero JPEG compression, and <3ms InputManager touch/key injection.
 * Fallback #1:   Persistent `screenrecord --output-format=h264` hardware pipe (still H.264 30–60 fps).
 * Fallback #2:   Legacy RAM-backed `screencap` JPEG frames over WebSocket v1.
 */
class ScreenMirrorManager(
    private val context: Context,
    private val expectedAuthToken: () -> String = { "" }
) {

    enum class Quality(
        val id: String,
        val wireCode: Byte,
        val maxDimH264: Int,
        val bitrateBps: Int,
        val targetFps: Int,
        val targetMaxDimJpeg: Int,
        val jpegQuality: Int,
        val frameIntervalMs: Long,
        val expectedFpsLabel: String
    ) {
        SMOOTH("smooth", 1, 1080, 5_500_000, 60, 780, 48, 8L, "50–60 FPS"),
        BALANCED("balanced", 2, 860, 3_200_000, 60, 560, 42, 48L, "40–60 FPS"),
        SAVER("saver", 3, 640, 1_400_000, 30, 380, 34, 120L, "~30 FPS");

        companion object {
            fun fromString(raw: String?): Quality = when (raw?.lowercase()) {
                "balanced" -> BALANCED
                "saver" -> SAVER
                else -> SMOOTH
            }
        }
    }

    private data class TcpClient(
        val socket: Socket,
        val out: BufferedOutputStream
    ) {
        val lock = Any()
        private val header = ByteArray(4)
        fun sendLengthPrefixed(packet: ByteArray): Boolean {
            return synchronized(lock) {
                try {
                    val len = packet.size
                    header[0] = ((len ushr 24) and 0xFF).toByte()
                    header[1] = ((len ushr 16) and 0xFF).toByte()
                    header[2] = ((len ushr 8) and 0xFF).toByte()
                    header[3] = (len and 0xFF).toByte()
                    out.write(header, 0, 4)
                    out.write(packet)
                    out.flush()
                    true
                } catch (_: Throwable) {
                    false
                }
            }
        }
        fun closeQuietly() {
            runCatching { socket.close() }
        }
    }

    private data class CapturedFrame(
        val pixels: IntArray,
        val outW: Int,
        val outH: Int,
        val origW: Int,
        val origH: Int,
        val quality: Quality,
        val hash: Long
    )

    private val running = AtomicBoolean(false)
    private val qualityRef = AtomicReference(Quality.SMOOTH)
    private val seqCounter = AtomicInteger(0)
    private val bridgeActive = AtomicBoolean(false)
    private val tcpClients = CopyOnWriteArrayList<TcpClient>()

    @Volatile private var tcpServerSocket: ServerSocket? = null
    @Volatile private var tcpAcceptThread: Thread? = null
    @Volatile private var captureThread: Thread? = null
    @Volatile private var encodeThread: Thread? = null
    @Volatile private var bridgeProcess: Process? = null
    @Volatile private var bridgeWriter: OutputStreamWriter? = null
    @Volatile private var captureProcess: Process? = null
    @Volatile private var inputProcess: Process? = null
    @Volatile private var inputWriter: OutputStreamWriter? = null
    @Volatile private var screenWakeLock: PowerManager.WakeLock? = null
    @Volatile private var lastScreenWidth: Int = 1080
    @Volatile private var lastScreenHeight: Int = 2400
    @Volatile private var lastH264KeyframePacket: ByteArray? = null

    private val framePipeLock = Object()
    private var pendingCapturedFrame: CapturedFrame? = null

    private val inputExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "SimpleCall-MirrorInput").apply {
            priority = Thread.MAX_PRIORITY
            isDaemon = true
        }
    }
    private val inputLock = Any()

    val isRunning: Boolean
        get() = running.get()

    val currentQuality: Quality
        get() = qualityRef.get()

    val currentScreenSize: Pair<Int, Int>
        get() = lastScreenWidth to lastScreenHeight

    fun setQuality(raw: String?) {
        val next = Quality.fromString(raw)
        val prev = qualityRef.getAndSet(next)
        if (prev != next && running.get() && bridgeActive.get()) {
            // Restart encoder cleanly to apply new bitrate/resolution/fps
            restartEncoderOnly()
        }
    }

    private fun restartEncoderOnly() {
        val p = bridgeProcess
        bridgeProcess = null
        bridgeWriter = null
        bridgeActive.set(false)
        runCatching { p?.destroyForcibly() }
    }

    fun start(
        qualityRaw: String?,
        onFrame: (packet: ByteArray, width: Int, height: Int, seq: Int) -> Unit,
        onStateChanged: (active: Boolean, width: Int, height: Int, message: String?) -> Unit
    ) {
        qualityRef.set(Quality.fromString(qualityRaw))
        refreshDisplayMetrics()
        ensureTcpServerStarted()

        if (running.getAndSet(true)) {
            acquireScreenWakeLock()
            val (w, h) = currentScreenSize
            onStateChanged(true, w, h, "Live screen mirror active (${qualityRef.get().expectedFpsLabel}).")
            return
        }

        if (!RootShell.hasRoot()) {
            running.set(false)
            val (w, h) = currentScreenSize
            onStateChanged(false, w, h, "Root permission is required on Android for live screen mirror.")
            return
        }

        acquireScreenWakeLock()
        seqCounter.set(0)
        lastH264KeyframePacket = null
        synchronized(framePipeLock) { pendingCapturedFrame = null }

        val t = Thread({
            try {
                // Keep Android awake and enable IME immediately
                prewarmInputShellAndWakeIfNeeded()

                while (running.get() && !Thread.currentThread().isInterrupted) {
                    val q = qualityRef.get()
                    val bridgeOk = runBridgeH264Loop(q, onFrame, onStateChanged)
                    if (!running.get()) break
                    if (bridgeOk) {
                        // Quality switch restarted loop cleanly — re-enter immediately
                        continue
                    }

                    // Fallback #1: hardware `screenrecord --output-format=h264`
                    val srOk = runScreenrecordH264Loop(q, onFrame, onStateChanged)
                    if (!running.get()) break
                    if (srOk) continue

                    // Fallback #2: legacy `screencap` JPEG stream
                    runLegacyScreencapJpegLoop(onFrame, onStateChanged)
                    break
                }
            } catch (_: InterruptedException) {
                // Normal stop
            } catch (_: Throwable) {
                if (running.get()) {
                    val (w, h) = currentScreenSize
                    onStateChanged(false, w, h, "Screen mirror stopped unexpectedly.")
                }
            } finally {
                running.set(false)
                bridgeActive.set(false)
                synchronized(framePipeLock) {
                    pendingCapturedFrame = null
                    framePipeLock.notifyAll()
                }
                releaseScreenWakeLock()
                destroyBridgeProcess()
                destroyCaptureProcess()
                encodeThread?.interrupt()
                encodeThread = null
                captureThread = null
                closeTcpClients()
                val (w, h) = currentScreenSize
                onStateChanged(false, w, h, null)
            }
        }, "SimpleCall-ScreenMirror").apply {
            priority = Thread.MAX_PRIORITY
            isDaemon = true
            start()
        }
        captureThread = t
    }

    // =========================================================================
    // DEDICATED TCP_NODELAY STREAM SERVER (PORT 47806)
    // =========================================================================

    private fun ensureTcpServerStarted() {
        if (tcpServerSocket != null && tcpAcceptThread?.isAlive == true) return
        runCatching {
            val srv = ServerSocket()
            srv.reuseAddress = true
            srv.bind(InetSocketAddress(TrrnConstants.SCREEN_MIRROR_PORT))
            tcpServerSocket = srv

            tcpAcceptThread = Thread({
                try {
                    while (!srv.isClosed) {
                        val sock = srv.accept()
                        sock.tcpNoDelay = true
                        runCatching { sock.trafficClass = 0x10 } // IPTOS_LOWDELAY
                        sock.sendBufferSize = 256 * 1024
                        sock.receiveBufferSize = 64 * 1024
                        sock.soTimeout = 10_000
                        Thread({
                            handleTcpClientHandshake(sock)
                        }, "SimpleCall-MirrorClient").apply {
                            isDaemon = true
                            priority = Thread.MAX_PRIORITY
                            start()
                        }
                    }
                } catch (_: Throwable) {
                    // Server closed
                }
            }, "SimpleCall-MirrorTcpServer").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun handleTcpClientHandshake(sock: Socket) {
        try {
            val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))
            val tokenLine = reader.readLine()?.trim().orEmpty()
            val expected = expectedAuthToken()
            if (expected.isNotEmpty() && tokenLine != expected) {
                sock.close()
                return
            }
            sock.soTimeout = 0
            val out = BufferedOutputStream(sock.getOutputStream(), 131072)
            val client = TcpClient(sock, out)
            tcpClients.add(client)

            // Immediately replay last keyframe (SPS/PPS + IDR) so the screen appears instantly
            lastH264KeyframePacket?.let { kf ->
                if (!client.sendLengthPrefixed(kf)) {
                    tcpClients.remove(client)
                    client.closeQuietly()
                    return
                }
            }

            // Keep reading ultra-fast reverse control commands right off the mirror TCP socket!
            while (!sock.isClosed && running.get()) {
                val line = reader.readLine() ?: break
                handleFastTcpCommand(line.trim())
            }
            sendBridgeInputInline("CANCEL 0 0")
            tcpClients.remove(client)
            client.closeQuietly()
        } catch (_: Throwable) {
            sendBridgeInputInline("CANCEL 0 0")
            runCatching { sock.close() }
        }
    }

    private fun handleFastTcpCommand(line: String) {
        if (line.isEmpty()) return
        val parts = line.split(' ')
        when (parts.getOrNull(0)) {
            "DOWN" -> {
                val nx = parts.getOrNull(1)?.toDoubleOrNull() ?: return
                val ny = parts.getOrNull(2)?.toDoubleOrNull() ?: return
                sendBridgeInputInline("DOWN ${normToPx(nx, lastScreenWidth)} ${normToPx(ny, lastScreenHeight)}")
            }
            "MOVE" -> {
                val nx = parts.getOrNull(1)?.toDoubleOrNull() ?: return
                val ny = parts.getOrNull(2)?.toDoubleOrNull() ?: return
                sendBridgeInputInline("MOVE ${normToPx(nx, lastScreenWidth)} ${normToPx(ny, lastScreenHeight)}")
            }
            "UP" -> {
                val nx = parts.getOrNull(1)?.toDoubleOrNull() ?: return
                val ny = parts.getOrNull(2)?.toDoubleOrNull() ?: return
                sendBridgeInputInline("UP ${normToPx(nx, lastScreenWidth)} ${normToPx(ny, lastScreenHeight)}")
            }
            "CANCEL" -> {
                val nx = parts.getOrNull(1)?.toDoubleOrNull() ?: 0.0
                val ny = parts.getOrNull(2)?.toDoubleOrNull() ?: 0.0
                sendBridgeInputInline("CANCEL ${normToPx(nx, lastScreenWidth)} ${normToPx(ny, lastScreenHeight)}")
            }
            "TAP" -> {
                val nx = parts.getOrNull(1)?.toDoubleOrNull() ?: return
                val ny = parts.getOrNull(2)?.toDoubleOrNull() ?: return
                dispatchTouch("tap", nx, ny)
            }
            "SWIPE" -> {
                val nx1 = parts.getOrNull(1)?.toDoubleOrNull() ?: return
                val ny1 = parts.getOrNull(2)?.toDoubleOrNull() ?: return
                val nx2 = parts.getOrNull(3)?.toDoubleOrNull() ?: return
                val ny2 = parts.getOrNull(4)?.toDoubleOrNull() ?: return
                val dur = parts.getOrNull(5)?.toIntOrNull()
                dispatchTouch("swipe", nx1, ny1, nx2, ny2, dur)
            }
            "LONG" -> {
                val nx = parts.getOrNull(1)?.toDoubleOrNull() ?: return
                val ny = parts.getOrNull(2)?.toDoubleOrNull() ?: return
                val dur = parts.getOrNull(3)?.toIntOrNull()
                dispatchTouch("long_press", nx, ny, durationMs = dur)
            }
            "KEY" -> {
                parts.getOrNull(1)?.let { dispatchKey(it) }
            }
        }
    }

    private fun broadcastH264Packet(
        packet: ByteArray,
        isKey: Boolean,
        origW: Int,
        origH: Int,
        seq: Int,
        wsFallback: (ByteArray, Int, Int, Int) -> Unit
    ) {
        if (isKey) {
            lastH264KeyframePacket = packet
        }
        val clients = tcpClients
        if (clients.isNotEmpty()) {
            for (c in clients) {
                if (!c.sendLengthPrefixed(packet)) {
                    tcpClients.remove(c)
                    c.closeQuietly()
                }
            }
        } else {
            // If iPhone hasn't attached TCP 47806 yet, still push over WebSocket v2
            wsFallback(packet, origW, origH, seq)
        }
    }

    private fun closeTcpClients() {
        for (c in tcpClients) {
            c.closeQuietly()
        }
        tcpClients.clear()
    }

    // =========================================================================
    // PRIMARY PATH: HARDWARE MEDIACODEC H.264 VIA TrrnRootBridge (50–60 FPS)
    // =========================================================================

    private fun runBridgeH264Loop(
        q: Quality,
        onFrame: (ByteArray, Int, Int, Int) -> Unit,
        onStateChanged: (Boolean, Int, Int, String?) -> Unit
    ): Boolean {
        val cmd = TrrnRootBridgeClient.buildLaunchCommand(
            context,
            "mirror",
            q.maxDimH264.toString(),
            q.bitrateBps.toString(),
            q.targetFps.toString()
        )
        var emittedAnyFrame = false
        var announced = false
        val startedAt = System.currentTimeMillis()
        try {
            val started = ProcessBuilder("su", "-c", cmd)
                .redirectErrorStream(false)
                .start()
            bridgeProcess = started
            bridgeWriter = OutputStreamWriter(started.outputStream, Charsets.UTF_8)
            bridgeActive.set(true)

            // Drain stderr asynchronously to grab real resolution and avoid blocking the child
            Thread({
                runCatching {
                    BufferedReader(InputStreamReader(started.errorStream, Charsets.UTF_8)).use { err ->
                        while (true) {
                            val line = err.readLine() ?: break
                            if (line.startsWith("READY:")) {
                                val wh = line.removePrefix("READY:").substringBefore(':')
                                val parts = wh.split('x')
                                val w = parts.getOrNull(0)?.toIntOrNull()
                                val h = parts.getOrNull(1)?.toIntOrNull()
                                if (w != null && h != null && w > 0 && h > 0) {
                                    lastScreenWidth = w
                                    lastScreenHeight = h
                                }
                            }
                        }
                    }
                }
            }, "SimpleCall-MirrorErr").apply {
                isDaemon = true
                start()
            }

            val bis = BufferedInputStream(started.inputStream, 262144)
            val lenBuf = ByteArray(4)
            var loopCount = 0

            while (running.get() && !Thread.currentThread().isInterrupted) {
                if (qualityRef.get() != q) {
                    return true // Quality changed — restart cleanly
                }
                val gotLen = tryReadFully(bis, lenBuf, 4)
                if (!gotLen) break
                val packetLen = readBeInt(lenBuf, 0)
                if (packetLen < 13 || packetLen > 4 * 1024 * 1024) {
                    break
                }
                val packet = ByteArray(packetLen)
                readFully(bis, packet, packetLen)

                if (packet[0] != 0x54.toByte() || packet[1] != 0x53.toByte() || packet[2] != 0x02.toByte()) {
                    continue
                }
                val isKey = (packet[3].toInt() and 0x01) != 0
                val origW = ((packet[4].toInt() and 0xFF) shl 8) or (packet[5].toInt() and 0xFF)
                val origH = ((packet[6].toInt() and 0xFF) shl 8) or (packet[7].toInt() and 0xFF)
                val seq = readBeInt(packet, 8)
                if (origW > 0 && origH > 0) {
                    lastScreenWidth = origW
                    lastScreenHeight = origH
                }

                emittedAnyFrame = true
                loopCount++
                if (loopCount % 120 == 1) {
                    ensureScreenAwakeDuringMirror()
                }
                if (!announced) {
                    announced = true
                    onStateChanged(true, lastScreenWidth, lastScreenHeight, "Hardware 60 FPS mirror active (${q.expectedFpsLabel}).")
                }
                broadcastH264Packet(packet, isKey, lastScreenWidth, lastScreenHeight, seq, onFrame)
            }
        } catch (_: Throwable) {
            // Fall through cleanly
        } finally {
            bridgeActive.set(false)
            destroyBridgeProcess()
        }
        // Only retry bridge if it was genuinely streaming (or quality changed); otherwise fall back
        return emittedAnyFrame && (System.currentTimeMillis() - startedAt > 1_200L) && running.get()
    }

    // =========================================================================
    // FALLBACK #1: HARDWARE `screenrecord --output-format=h264` PIPE
    // =========================================================================

    private fun runScreenrecordH264Loop(
        q: Quality,
        onFrame: (ByteArray, Int, Int, Int) -> Unit,
        onStateChanged: (Boolean, Int, Int, String?) -> Unit
    ): Boolean {
        val (origW, origH) = currentScreenSize
        val scale = minOf(1.0, q.maxDimH264.toDouble() / maxOf(origW, origH).toDouble())
        val encW = (((origW * scale).toInt() + 8) / 16 * 16).coerceAtLeast(320)
        val encH = (((origH * scale).toInt() + 8) / 16 * 16).coerceAtLeast(320)

        var emittedAny = false
        var announced = false
        try {
            val cmd = "screenrecord --output-format=h264 --bit-rate ${q.bitrateBps} --size ${encW}x${encH} --time-limit 175 -"
            val started = ProcessBuilder("su", "-c", cmd)
                .redirectErrorStream(false)
                .start()
            captureProcess = started

            val bis = BufferedInputStream(started.inputStream, 262144)
            val buf = ByteArray(65536)
            val acc = ByteArrayOutputStream(131072)
            var spsPpsCache = ByteArray(0)

            while (running.get() && !Thread.currentThread().isInterrupted) {
                if (qualityRef.get() != q) return true
                val n = bis.read(buf)
                if (n <= 0) break
                acc.write(buf, 0, n)
                val bytes = acc.toByteArray()
                val splitIdx = findLastStartCode(bytes)
                if (splitIdx <= 0) continue

                val complete = bytes.copyOfRange(0, splitIdx)
                val tail = bytes.copyOfRange(splitIdx, bytes.size)
                acc.reset()
                acc.write(tail)

                val nals = splitAnnexBNals(complete)
                val frameOut = ByteArrayOutputStream(complete.size + 64)
                var hasIdr = false
                for (nal in nals) {
                    val nalType = extractNalType(nal)
                    if (nalType == 7 || nalType == 8) {
                        val merged = ByteArrayOutputStream(spsPpsCache.size + nal.size)
                        if (nalType == 7) {
                            merged.write(nal)
                        } else {
                            merged.write(spsPpsCache)
                            merged.write(nal)
                        }
                        spsPpsCache = merged.toByteArray()
                    } else if (nalType == 5) {
                        hasIdr = true
                        if (spsPpsCache.isNotEmpty()) frameOut.write(spsPpsCache)
                        frameOut.write(nal)
                    } else if (nalType == 1) {
                        frameOut.write(nal)
                    }
                }
                val payload = frameOut.toByteArray()
                if (payload.isEmpty()) continue

                val seq = seqCounter.incrementAndGet()
                val packet = packBinaryFrameV2(hasIdr, origW, origH, seq, payload)
                emittedAny = true
                if (!announced) {
                    announced = true
                    onStateChanged(true, origW, origH, "Live H.264 screen mirror active (${q.expectedFpsLabel}).")
                }
                broadcastH264Packet(packet, hasIdr, origW, origH, seq, onFrame)
            }
        } catch (_: Throwable) {
            // Fall through to legacy JPEG
        } finally {
            destroyCaptureProcess()
        }
        return emittedAny && running.get()
    }

    private fun findLastStartCode(data: ByteArray): Int {
        var last = -1
        var i = 0
        while (i + 3 < data.size) {
            if (data[i] == 0.toByte() && data[i + 1] == 0.toByte()) {
                if (data[i + 2] == 1.toByte()) {
                    if (i > 0) last = i
                    i += 3
                    continue
                } else if (i + 4 < data.size && data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte()) {
                    if (i > 0) last = i
                    i += 4
                    continue
                }
            }
            i++
        }
        return last
    }

    private fun splitAnnexBNals(data: ByteArray): List<ByteArray> {
        val starts = ArrayList<Int>()
        var i = 0
        while (i + 3 < data.size) {
            if (data[i] == 0.toByte() && data[i + 1] == 0.toByte()) {
                if (data[i + 2] == 1.toByte()) {
                    starts.add(i)
                    i += 3
                    continue
                } else if (i + 4 < data.size && data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte()) {
                    starts.add(i)
                    i += 4
                    continue
                }
            }
            i++
        }
        if (starts.isEmpty()) return emptyList()
        val out = ArrayList<ByteArray>(starts.size)
        for (idx in starts.indices) {
            val s = starts[idx]
            val e = if (idx + 1 < starts.size) starts[idx + 1] else data.size
            if (e > s + 3) out.add(data.copyOfRange(s, e))
        }
        return out
    }

    private fun extractNalType(nal: ByteArray): Int {
        val offset = if (nal.size > 4 && nal[2] == 0.toByte() && nal[3] == 1.toByte()) 4 else 3
        if (offset >= nal.size) return -1
        return nal[offset].toInt() and 0x1F
    }

    // =========================================================================
    // FALLBACK #2: LEGACY `screencap` JPEG STREAM OVER WEBSOCKET (v1)
    // =========================================================================

    private fun runLegacyScreencapJpegLoop(
        onFrame: (ByteArray, Int, Int, Int) -> Unit,
        onStateChanged: (Boolean, Int, Int, String?) -> Unit
    ) {
        val encThread = Thread({
            var reusableBitmap: Bitmap? = null
            var lastSentHash = 0L
            var lastSentTimeMs = 0L
            var announced = false
            val jpegOut = ByteArrayOutputStream(48 * 1024)
            try {
                while (running.get() && !Thread.currentThread().isInterrupted) {
                    val frame: CapturedFrame? = synchronized(framePipeLock) {
                        while (pendingCapturedFrame == null && running.get()) {
                            framePipeLock.wait(250L)
                        }
                        val next = pendingCapturedFrame
                        pendingCapturedFrame = null
                        next
                    }
                    if (frame == null || !running.get()) break

                    val now = System.currentTimeMillis()
                    if (frame.hash == lastSentHash && now - lastSentTimeMs < 900L) continue

                    val bmp = reusableBitmap?.takeIf {
                        !it.isRecycled && it.width == frame.outW && it.height == frame.outH
                    } ?: run {
                        reusableBitmap?.recycle()
                        Bitmap.createBitmap(frame.outW, frame.outH, Bitmap.Config.RGB_565).also { reusableBitmap = it }
                    }
                    bmp.setPixels(frame.pixels, 0, frame.outW, 0, 0, frame.outW, frame.outH)
                    jpegOut.reset()
                    bmp.compress(Bitmap.CompressFormat.JPEG, frame.quality.jpegQuality, jpegOut)

                    val seq = seqCounter.incrementAndGet()
                    val packet = packBinaryFrameV1(frame.quality, frame.origW, frame.origH, seq, jpegOut.toByteArray())
                    lastSentHash = frame.hash
                    lastSentTimeMs = System.currentTimeMillis()

                    if (!announced) {
                        announced = true
                        onStateChanged(true, frame.origW, frame.origH, "Live screen mirror active (compatibility mode).")
                    }
                    onFrame(packet, frame.origW, frame.origH, seq)
                }
            } catch (_: InterruptedException) {
            } finally {
                runCatching { reusableBitmap?.recycle() }
            }
        }, "SimpleCall-MirrorEncode").apply {
            priority = Thread.MAX_PRIORITY
            isDaemon = true
            start()
        }
        encodeThread = encThread

        var reusableRowBuf = ByteArray(0)
        var pixelPoolA = IntArray(0)
        var pixelPoolB = IntArray(0)
        var usePoolA = true
        try {
            val started = ProcessBuilder("su").redirectErrorStream(false).start()
            captureProcess = started
            val writer = OutputStreamWriter(started.outputStream, Charsets.UTF_8)
            val bis = BufferedInputStream(started.inputStream, 262144)

            writer.write(
                "BASE_DIR=\"/dev\"\n" +
                    "if ! touch \"\$BASE_DIR/.trrn_t\" 2>/dev/null; then BASE_DIR=\"/data/local/tmp\"; else rm -f \"\$BASE_DIR/.trrn_t\"; fi\n" +
                    "RAW_F=\"\$BASE_DIR/.trrn_mirror.raw\"\n" +
                    "PNG_F=\"\$BASE_DIR/.trrn_mirror.png\"\n" +
                    "while IFS= read -r CMD; do\n" +
                    "  [ \"\$CMD\" = \"STOP\" ] && break\n" +
                    "  if [ \"\$CMD\" = \"RAW\" ]; then\n" +
                    "    if screencap \"\$RAW_F\" 2>/dev/null; then\n" +
                    "      SZ=\$(stat -c %s \"\$RAW_F\" 2>/dev/null)\n" +
                    "      [ -z \"\$SZ\" ] && SZ=\$(wc -c < \"\$RAW_F\" 2>/dev/null)\n" +
                    "      printf \"RAW %s\\n\" \"\${SZ:-0}\"\n" +
                    "      cat \"\$RAW_F\"\n" +
                    "    else\n" +
                    "      printf \"ERR 0\\n\"\n" +
                    "    fi\n" +
                    "  else\n" +
                    "    if screencap -p \"\$PNG_F\" 2>/dev/null; then\n" +
                    "      SZ=\$(stat -c %s \"\$PNG_F\" 2>/dev/null)\n" +
                    "      [ -z \"\$SZ\" ] && SZ=\$(wc -c < \"\$PNG_F\" 2>/dev/null)\n" +
                    "      printf \"PNG %s\\n\" \"\${SZ:-0}\"\n" +
                    "      cat \"\$PNG_F\"\n" +
                    "    else\n" +
                    "      printf \"ERR 0\\n\"\n" +
                    "    fi\n" +
                    "  fi\n" +
                    "done\n" +
                    "rm -f \"\$RAW_F\" \"\$PNG_F\"\n"
            )
            writer.flush()

            var useRawCapture = true
            var consecutiveErrors = 0
            val hdrBuf = ByteArray(12)

            while (running.get() && !Thread.currentThread().isInterrupted) {
                val frameStart = System.currentTimeMillis()
                writer.write(if (useRawCapture) "RAW\n" else "PNG\n")
                writer.flush()

                val headerLine = readAsciiLine(bis) ?: break
                val parts = headerLine.trim().split(' ')
                val tag = parts.getOrNull(0).orEmpty()
                val payloadSize = parts.getOrNull(1)?.trim()?.toIntOrNull() ?: 0

                if ((tag != "RAW" && tag != "PNG") || payloadSize <= 0 || payloadSize > 64 * 1024 * 1024) {
                    if (payloadSize in 1..(64 * 1024 * 1024)) skipFully(bis, payloadSize.toLong())
                    if (tag == "RAW") useRawCapture = false
                    consecutiveErrors++
                    if (consecutiveErrors >= 8) break
                    Thread.sleep(50L)
                    continue
                }

                val q = qualityRef.get()
                var origW = 0
                var origH = 0
                var outW = 0
                var outH = 0
                var activePixels: IntArray? = null
                var sampleHash = 1469598103934665603L

                if (tag == "RAW") {
                    if (payloadSize < 24) {
                        skipFully(bis, payloadSize.toLong())
                        useRawCapture = false
                        continue
                    }
                    readFully(bis, hdrBuf, 12)
                    val rawW = readLeInt(hdrBuf, 0)
                    val rawH = readLeInt(hdrBuf, 4)
                    val rawFmt = readLeInt(hdrBuf, 8)
                    val pixelBytes = rawW.toLong() * rawH.toLong() * 4L
                    val hdrBytes = payloadSize.toLong() - pixelBytes
                    if (rawW !in 120..4096 || rawH !in 120..4096 || rawFmt != 1 || (hdrBytes != 12L && hdrBytes != 16L)) {
                        skipFully(bis, (payloadSize - 12).toLong())
                        useRawCapture = false
                        continue
                    }
                    if (hdrBytes == 16L) skipFully(bis, 4L)

                    origW = rawW; origH = rawH
                    lastScreenWidth = origW; lastScreenHeight = origH
                    val step = (maxOf(origW, origH) / q.targetMaxDimJpeg).coerceAtLeast(1)
                    outW = (origW / step).coerceAtLeast(1)
                    outH = (origH / step).coerceAtLeast(1)
                    val rowBytes = origW * 4
                    if (reusableRowBuf.size < rowBytes) reusableRowBuf = ByteArray(rowBytes)
                    val total = outW * outH
                    val targetPool = if (usePoolA) {
                        if (pixelPoolA.size < total) pixelPoolA = IntArray(total)
                        pixelPoolA
                    } else {
                        if (pixelPoolB.size < total) pixelPoolB = IntArray(total)
                        pixelPoolB
                    }
                    usePoolA = !usePoolA
                    val stepBytes = step * 4
                    for (y in 0 until outH) {
                        val srcY = y * step
                        readFully(bis, reusableRowBuf, rowBytes)
                        val rowOffset = y * outW
                        var px = 0
                        for (x in 0 until outW) {
                            val r = reusableRowBuf[px].toInt() and 0xFF
                            val g = reusableRowBuf[px + 1].toInt() and 0xFF
                            val b = reusableRowBuf[px + 2].toInt() and 0xFF
                            val rgb = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                            targetPool[rowOffset + x] = rgb
                            if (((x + y) and 7) == 0) sampleHash = (sampleHash xor rgb.toLong()) * 1099511628211L
                            px += stepBytes
                        }
                        val nextSrcY = if (y + 1 < outH) (y + 1) * step else origH
                        val rowsToSkip = nextSrcY - srcY - 1
                        if (rowsToSkip > 0) skipFully(bis, rowsToSkip.toLong() * rowBytes.toLong())
                    }
                    activePixels = targetPool
                    consecutiveErrors = 0
                } else {
                    val pngBytes = ByteArray(payloadSize)
                    readFully(bis, pngBytes, payloadSize)
                    consecutiveErrors = 0
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(pngBytes, 0, pngBytes.size, bounds)
                    origW = bounds.outWidth; origH = bounds.outHeight
                    if (origW <= 0 || origH <= 0) continue
                    lastScreenWidth = origW; lastScreenHeight = origH
                    var sample = 1
                    while (maxOf(origW, origH) / (sample * 2) >= q.targetMaxDimJpeg) sample *= 2
                    val decoded = BitmapFactory.decodeByteArray(pngBytes, 0, pngBytes.size, BitmapFactory.Options().apply {
                        inSampleSize = sample
                        inPreferredConfig = Bitmap.Config.RGB_565
                    }) ?: continue
                    val targetBitmap = if (maxOf(decoded.width, decoded.height) > q.targetMaxDimJpeg + 60) {
                        val ratio = q.targetMaxDimJpeg.toFloat() / maxOf(decoded.width, decoded.height).toFloat()
                        Bitmap.createScaledBitmap(
                            decoded,
                            (decoded.width * ratio).roundToInt().coerceAtLeast(120),
                            (decoded.height * ratio).roundToInt().coerceAtLeast(120),
                            true
                        )
                    } else decoded
                    outW = targetBitmap.width; outH = targetBitmap.height
                    val total = outW * outH
                    val targetPool = if (usePoolA) {
                        if (pixelPoolA.size < total) pixelPoolA = IntArray(total)
                        pixelPoolA
                    } else {
                        if (pixelPoolB.size < total) pixelPoolB = IntArray(total)
                        pixelPoolB
                    }
                    usePoolA = !usePoolA
                    targetBitmap.getPixels(targetPool, 0, outW, 0, 0, outW, outH)
                    var idx = 0
                    while (idx < total) {
                        sampleHash = (sampleHash xor targetPool[idx].toLong()) * 1099511628211L
                        idx += 13
                    }
                    if (targetBitmap !== decoded) targetBitmap.recycle()
                    decoded.recycle()
                    activePixels = targetPool
                }

                if (activePixels != null && outW > 0 && outH > 0) {
                    synchronized(framePipeLock) {
                        pendingCapturedFrame = CapturedFrame(activePixels, outW, outH, origW, origH, q, sampleHash)
                        framePipeLock.notifyAll()
                    }
                }
                val sleepMs = q.frameIntervalMs - (System.currentTimeMillis() - frameStart)
                if (sleepMs > 0L) Thread.sleep(sleepMs)
            }
        } catch (_: Throwable) {
        } finally {
            destroyCaptureProcess()
            encodeThread?.interrupt()
            encodeThread = null
        }
    }

    fun stop() {
        running.set(false)
        bridgeActive.set(false)
        synchronized(framePipeLock) {
            pendingCapturedFrame = null
            framePipeLock.notifyAll()
        }
        releaseScreenWakeLock()
        captureThread?.interrupt()
        encodeThread?.interrupt()
        destroyBridgeProcess()
        destroyCaptureProcess()
        closeTcpClients()
    }

    fun shutdown() {
        stop()
        runCatching { tcpServerSocket?.close() }
        tcpServerSocket = null
        synchronized(inputLock) {
            runCatching { inputWriter?.write("exit\n"); inputWriter?.flush() }
            runCatching { inputProcess?.destroyForcibly() }
            inputWriter = null
            inputProcess = null
        }
        runCatching { inputExecutor.shutdownNow() }
    }

    private fun destroyBridgeProcess() {
        val p = bridgeProcess
        val w = bridgeWriter
        bridgeProcess = null
        bridgeWriter = null
        runCatching { w?.write("STOP\n"); w?.flush() }
        runCatching { p?.destroyForcibly() }
    }

    private fun destroyCaptureProcess() {
        val p = captureProcess
        captureProcess = null
        runCatching {
            p?.outputStream?.write("STOP\n".toByteArray(Charsets.UTF_8))
            p?.outputStream?.flush()
        }
        runCatching { p?.destroyForcibly() }
    }

    // =========================================================================
    // ULTRA-FAST INPUT INJECTION (BRIDGE <3ms, SHELL FALLBACK)
    // =========================================================================

    fun dispatchTouch(
        action: String,
        normX: Double,
        normY: Double,
        normEndX: Double? = null,
        normEndY: Double? = null,
        durationMs: Int? = null
    ) {
        val x1 = normToPx(normX, lastScreenWidth)
        val y1 = normToPx(normY, lastScreenHeight)
        when (action.lowercase()) {
            "down" -> {
                sendBridgeInputInline("DOWN $x1 $y1")
            }
            "move" -> {
                sendBridgeInputInline("MOVE $x1 $y1")
            }
            "up" -> {
                sendBridgeInputInline("UP $x1 $y1")
            }
            "cancel" -> {
                sendBridgeInputInline("CANCEL $x1 $y1")
            }
            "swipe" -> {
                val x2 = normToPx(normEndX ?: normX, lastScreenWidth)
                val y2 = normToPx(normEndY ?: normY, lastScreenHeight)
                val dur = (durationMs ?: 180).coerceIn(40, 1200)
                if (!sendBridgeInput("SWIPE $x1 $y1 $x2 $y2 $dur")) {
                    enqueueInputCommand("input swipe $x1 $y1 $x2 $y2 $dur")
                }
            }
            "long_press" -> {
                val dur = (durationMs ?: 550).coerceIn(400, 1500)
                if (!sendBridgeInput("LONG $x1 $y1 $dur")) {
                    enqueueInputCommand("input swipe $x1 $y1 $x1 $y1 $dur")
                }
            }
            else -> {
                if (!sendBridgeInput("TAP $x1 $y1")) {
                    enqueueInputCommand("input tap $x1 $y1")
                }
            }
        }
    }

    fun dispatchKey(keyAction: String) {
        val keyCode = when (keyAction.lowercase()) {
            "back" -> 4
            "home" -> 3
            "recents" -> 187
            "wake" -> 224
            "lock" -> 223
            "vol_up" -> 24
            "vol_down" -> 25
            "enter" -> 66
            "delete", "backspace" -> 67
            else -> return
        }
        if (!sendBridgeInput("KEY $keyCode")) {
            enqueueInputCommand("input keyevent $keyCode")
        }
    }

    fun dispatchText(rawText: String) {
        val sanitized = rawText
            .replace("\r", "")
            .replace("\n", "")
            .filter { ch -> ch.code in 0x20..0x7E }
            .take(240)
        if (sanitized.isEmpty()) return

        val b64 = Base64.encodeToString(sanitized.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        if (sendBridgeInput("TEXT $b64")) return

        val escaped = StringBuilder(sanitized.length * 2)
        for (ch in sanitized) {
            when (ch) {
                ' ' -> escaped.append("%s")
                '\\', '\'', '"', '`', '$', '&', ';', '|', '(', ')', '<', '>', '!', '*', '?', '[', ']', '{', '}', '~', '#' -> {
                    escaped.append('\\').append(ch)
                }
                else -> escaped.append(ch)
            }
        }
        enqueueInputCommand("input text $escaped")
    }

    private fun sendBridgeInputInline(line: String): Boolean {
        if (!bridgeActive.get()) return false
        val w = bridgeWriter ?: return false
        return runCatching {
            synchronized(inputLock) {
                w.write(line)
                w.write("\n")
                w.flush()
            }
            true
        }.getOrElse {
            bridgeActive.set(false)
            false
        }
    }

    private fun sendBridgeInput(line: String): Boolean {
        if (!bridgeActive.get()) return false
        val w = bridgeWriter ?: return false
        inputExecutor.execute {
            runCatching {
                synchronized(inputLock) {
                    w.write(line)
                    w.write("\n")
                    w.flush()
                }
            }.onFailure {
                bridgeActive.set(false)
            }
        }
        return true
    }

    @SuppressLint("WakelockTimeout")
    @Suppress("DEPRECATION")
    private fun acquireScreenWakeLock() {
        runCatching {
            val pm = context.getSystemService(PowerManager::class.java) ?: return
            if (screenWakeLock?.isHeld == true) return
            val wl = pm.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "SimpleCall:ScreenMirrorAwake"
            )
            wl.setReferenceCounted(false)
            wl.acquire()
            screenWakeLock = wl
        }
    }

    private fun releaseScreenWakeLock() {
        runCatching {
            if (screenWakeLock?.isHeld == true) screenWakeLock?.release()
        }
        screenWakeLock = null
    }

    private fun ensureScreenAwakeDuringMirror() {
        if (!running.get()) return
        runCatching {
            val pm = context.getSystemService(PowerManager::class.java) ?: return
            if (!pm.isInteractive) {
                acquireScreenWakeLock()
                dispatchKey("wake")
            }
        }
    }

    private fun prewarmInputShellAndWakeIfNeeded() {
        val pm = runCatching { context.getSystemService(PowerManager::class.java) }.getOrNull()
        val needsWake = pm != null && !pm.isInteractive
        enqueueInputCommand(
            buildString {
                append("settings put secure show_ime_with_hard_keyboard 1 >/dev/null 2>&1 || true")
                if (needsWake) append("; input keyevent 224")
            }
        )
    }

    private fun enqueueInputCommand(command: String) {
        inputExecutor.execute {
            if (!RootShell.hasRoot()) return@execute
            synchronized(inputLock) {
                try {
                    if (inputProcess == null || inputProcess?.isAlive != true || inputWriter == null) {
                        val p = ProcessBuilder("su").redirectErrorStream(true).start()
                        inputProcess = p
                        inputWriter = OutputStreamWriter(p.outputStream, Charsets.UTF_8)
                    }
                    inputWriter?.apply {
                        write(command)
                        write("\n")
                        flush()
                    }
                } catch (_: Throwable) {
                    runCatching { inputProcess?.destroyForcibly() }
                    inputProcess = null
                    inputWriter = null
                }
            }
        }
    }

    private fun normToPx(norm: Double, maxPx: Int): Int {
        val clamped = norm.coerceIn(0.0, 1.0)
        return (clamped * maxOf(1, maxPx - 1)).roundToInt().coerceIn(0, maxOf(0, maxPx - 1))
    }

    private fun refreshDisplayMetrics() {
        runCatching {
            val wm = context.getSystemService(WindowManager::class.java) ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bounds = wm.currentWindowMetrics.bounds
                if (bounds.width() > 0 && bounds.height() > 0) {
                    lastScreenWidth = bounds.width()
                    lastScreenHeight = bounds.height()
                }
            } else {
                val dm = DisplayMetrics()
                @Suppress("DEPRECATION")
                wm.defaultDisplay?.getRealMetrics(dm)
                if (dm.widthPixels > 0 && dm.heightPixels > 0) {
                    lastScreenWidth = dm.widthPixels
                    lastScreenHeight = dm.heightPixels
                }
            }
        }
    }

    private fun packBinaryFrameV1(
        quality: Quality,
        screenWidth: Int,
        screenHeight: Int,
        seq: Int,
        jpegPayload: ByteArray
    ): ByteArray {
        val packet = ByteArray(12 + jpegPayload.size)
        val buf = ByteBuffer.wrap(packet)
        buf.put(0x54.toByte()) // 'T'
        buf.put(0x53.toByte()) // 'S'
        buf.put(1.toByte()) // protocol v1 (JPEG)
        buf.put(quality.wireCode)
        buf.putShort(screenWidth.coerceIn(0, 65535).toShort())
        buf.putShort(screenHeight.coerceIn(0, 65535).toShort())
        buf.putInt(seq)
        System.arraycopy(jpegPayload, 0, packet, 12, jpegPayload.size)
        return packet
    }

    private fun packBinaryFrameV2(
        isKey: Boolean,
        screenWidth: Int,
        screenHeight: Int,
        seq: Int,
        h264Payload: ByteArray
    ): ByteArray {
        val packet = ByteArray(12 + h264Payload.size)
        val buf = ByteBuffer.wrap(packet)
        buf.put(0x54.toByte()) // 'T'
        buf.put(0x53.toByte()) // 'S'
        buf.put(2.toByte()) // protocol v2 (H.264 Annex-B)
        buf.put(if (isKey) 1.toByte() else 0.toByte())
        buf.putShort(screenWidth.coerceIn(0, 65535).toShort())
        buf.putShort(screenHeight.coerceIn(0, 65535).toShort())
        buf.putInt(seq)
        System.arraycopy(h264Payload, 0, packet, 12, h264Payload.size)
        return packet
    }

    private fun readLeInt(buf: ByteArray, offset: Int): Int {
        return (buf[offset].toInt() and 0xFF) or
            ((buf[offset + 1].toInt() and 0xFF) shl 8) or
            ((buf[offset + 2].toInt() and 0xFF) shl 16) or
            ((buf[offset + 3].toInt() and 0xFF) shl 24)
    }

    private fun readBeInt(buf: ByteArray, offset: Int): Int {
        return ((buf[offset].toInt() and 0xFF) shl 24) or
            ((buf[offset + 1].toInt() and 0xFF) shl 16) or
            ((buf[offset + 2].toInt() and 0xFF) shl 8) or
            (buf[offset + 3].toInt() and 0xFF)
    }

    private fun readAsciiLine(bis: InputStream): String? {
        val sb = StringBuilder(32)
        while (true) {
            val b = bis.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) return sb.toString()
            if (b != '\r'.code) sb.append(b.toChar())
        }
    }

    private fun tryReadFully(bis: InputStream, dest: ByteArray, length: Int): Boolean {
        var offset = 0
        while (offset < length) {
            val read = bis.read(dest, offset, length - offset)
            if (read < 0) return false
            offset += read
        }
        return true
    }

    private fun readFully(bis: InputStream, dest: ByteArray, length: Int) {
        if (!tryReadFully(bis, dest, length)) {
            throw EOFException("Unexpected end of frame stream")
        }
    }

    private fun skipFully(bis: InputStream, length: Long) {
        var remaining = length
        while (remaining > 0L) {
            val skipped = bis.skip(remaining)
            if (skipped <= 0L) {
                if (bis.read() == -1) break
                remaining--
            } else {
                remaining -= skipped
            }
        }
    }
}
