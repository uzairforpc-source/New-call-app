package com.trrn.relay.gateway

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.PowerManager
import android.util.DisplayMetrics
import android.view.WindowManager
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStreamWriter
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

/**
 * Streams Android screen frames at low latency and injects touch/key/text input via
 * persistent root shells. Uses raw RGBA framebuffer streaming (with seamless PNG fallback)
 * and keeps the Android screen awake for fluent remote touch & on-screen keyboard control.
 */
class ScreenMirrorManager(private val context: Context) {

    enum class Quality(
        val id: String,
        val wireCode: Byte,
        val targetMaxDim: Int,
        val jpegQuality: Int,
        val frameIntervalMs: Long,
        val expectedFpsLabel: String
    ) {
        SMOOTH("smooth", 1, 780, 48, 8L, "~20–30 FPS"),
        BALANCED("balanced", 2, 560, 42, 48L, "~12–18 FPS"),
        SAVER("saver", 3, 380, 34, 120L, "~6–10 FPS");

        companion object {
            fun fromString(raw: String?): Quality = when (raw?.lowercase()) {
                "balanced" -> BALANCED
                "saver" -> SAVER
                else -> SMOOTH
            }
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

    @Volatile private var captureThread: Thread? = null
    @Volatile private var encodeThread: Thread? = null
    @Volatile private var captureProcess: Process? = null
    @Volatile private var inputProcess: Process? = null
    @Volatile private var inputWriter: OutputStreamWriter? = null
    @Volatile private var screenWakeLock: PowerManager.WakeLock? = null
    @Volatile private var lastScreenWidth: Int = 1080
    @Volatile private var lastScreenHeight: Int = 2400

    private val framePipeLock = Object()
    private var pendingCapturedFrame: CapturedFrame? = null

    private val inputExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "SimpleCall-MirrorInput").apply { isDaemon = true }
    }
    private val inputLock = Any()

    val isRunning: Boolean
        get() = running.get()

    val currentQuality: Quality
        get() = qualityRef.get()

    val currentScreenSize: Pair<Int, Int>
        get() = lastScreenWidth to lastScreenHeight

    fun setQuality(raw: String?) {
        qualityRef.set(Quality.fromString(raw))
    }

    fun start(
        qualityRaw: String?,
        onFrame: (packet: ByteArray, width: Int, height: Int, seq: Int) -> Unit,
        onStateChanged: (active: Boolean, width: Int, height: Int, message: String?) -> Unit
    ) {
        qualityRef.set(Quality.fromString(qualityRaw))
        refreshDisplayMetrics()

        if (running.getAndSet(true)) {
            acquireScreenWakeLock()
            val (w, h) = currentScreenSize
            onStateChanged(true, w, h, "Screen mirror active (${qualityRef.get().expectedFpsLabel}).")
            return
        }

        if (!RootShell.hasRoot()) {
            running.set(false)
            val (w, h) = currentScreenSize
            onStateChanged(false, w, h, "Root permission is required on Android for live screen mirror.")
            return
        }

        acquireScreenWakeLock()
        prewarmInputShellAndWakeIfNeeded()

        seqCounter.set(0)
        synchronized(framePipeLock) {
            pendingCapturedFrame = null
        }

        // Stage 2: Dedicated asynchronous JPEG encoder & sender thread so Stage 1 capture runs continuously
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
                    if (frame.hash == lastSentHash && now - lastSentTimeMs < 900L) {
                        continue
                    }

                    val bmp = reusableBitmap?.takeIf {
                        !it.isRecycled && it.width == frame.outW && it.height == frame.outH
                    } ?: run {
                        reusableBitmap?.recycle()
                        Bitmap.createBitmap(frame.outW, frame.outH, Bitmap.Config.RGB_565).also {
                            reusableBitmap = it
                        }
                    }
                    bmp.setPixels(frame.pixels, 0, frame.outW, 0, 0, frame.outW, frame.outH)
                    jpegOut.reset()
                    bmp.compress(Bitmap.CompressFormat.JPEG, frame.quality.jpegQuality, jpegOut)

                    val jpegBytes = jpegOut.toByteArray()
                    val seq = seqCounter.incrementAndGet()
                    val packet = packBinaryFrame(
                        quality = frame.quality,
                        screenWidth = frame.origW,
                        screenHeight = frame.origH,
                        seq = seq,
                        jpegPayload = jpegBytes
                    )
                    lastSentHash = frame.hash
                    lastSentTimeMs = System.currentTimeMillis()

                    if (!announced) {
                        announced = true
                        onStateChanged(true, frame.origW, frame.origH, "Live screen mirror active (${frame.quality.expectedFpsLabel}).")
                    }
                    onFrame(packet, frame.origW, frame.origH, seq)
                }
            } catch (_: InterruptedException) {
                // Normal stop
            } finally {
                runCatching { reusableBitmap?.recycle() }
            }
        }, "SimpleCall-MirrorEncode").apply {
            priority = Thread.MAX_PRIORITY
            isDaemon = true
            start()
        }
        encodeThread = encThread

        // Stage 1: Dedicated capture thread using RAM-backed tmpfs (/dev) with disk fallback and zero subshell forks
        val t = Thread({
            var proc: Process? = null
            var reusableRowBuf = ByteArray(0)
            var pixelPoolA = IntArray(0)
            var pixelPoolB = IntArray(0)
            var usePoolA = true
            try {
                proc = ProcessBuilder("su")
                    .redirectErrorStream(false)
                    .start()
                captureProcess = proc

                val writer = OutputStreamWriter(proc.outputStream, Charsets.UTF_8)
                val bis = BufferedInputStream(proc.inputStream, 262144)

                // Prefer /dev (RAM tmpfs) for near-zero disk write latency; fall back to /data/local/tmp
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
                var loopCounter = 0
                val hdrBuf = ByteArray(12)

                while (running.get() && !Thread.currentThread().isInterrupted) {
                    val frameStart = System.currentTimeMillis()
                    loopCounter++
                    if (loopCounter % 20 == 1) {
                        ensureScreenAwakeDuringMirror()
                    }

                    writer.write(if (useRawCapture) "RAW\n" else "PNG\n")
                    writer.flush()

                    val headerLine = readAsciiLine(bis) ?: break
                    val parts = headerLine.trim().split(' ')
                    val tag = parts.getOrNull(0).orEmpty()
                    val payloadSize = parts.getOrNull(1)?.trim()?.toIntOrNull() ?: 0

                    if ((tag != "RAW" && tag != "PNG") || payloadSize <= 0 || payloadSize > 64 * 1024 * 1024) {
                        if (payloadSize > 0 && payloadSize <= 64 * 1024 * 1024) {
                            skipFully(bis, payloadSize.toLong())
                        }
                        if (tag == "RAW") {
                            useRawCapture = false
                        }
                        consecutiveErrors++
                        if (consecutiveErrors >= 8) {
                            val (w, h) = currentScreenSize
                            onStateChanged(false, w, h, "Could not capture Android screen.")
                            break
                        }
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
                        if (hdrBytes == 16L) {
                            skipFully(bis, 4L)
                        }

                        origW = rawW
                        origH = rawH
                        lastScreenWidth = origW
                        lastScreenHeight = origH

                        val maxOrig = maxOf(origW, origH)
                        val step = (maxOrig / q.targetMaxDim).coerceAtLeast(1)
                        outW = (origW / step).coerceAtLeast(1)
                        outH = (origH / step).coerceAtLeast(1)
                        val rowBytes = origW * 4

                        if (reusableRowBuf.size < rowBytes) {
                            reusableRowBuf = ByteArray(rowBytes)
                        }
                        val totalOutPixels = outW * outH
                        val targetPool = if (usePoolA) {
                            if (pixelPoolA.size < totalOutPixels) pixelPoolA = IntArray(totalOutPixels)
                            pixelPoolA
                        } else {
                            if (pixelPoolB.size < totalOutPixels) pixelPoolB = IntArray(totalOutPixels)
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
                                if (((x + y) and 7) == 0) {
                                    sampleHash = (sampleHash xor rgb.toLong()) * 1099511628211L
                                }
                                px += stepBytes
                            }
                            val nextSrcY = if (y + 1 < outH) (y + 1) * step else origH
                            val rowsToSkip = nextSrcY - srcY - 1
                            if (rowsToSkip > 0) {
                                skipFully(bis, rowsToSkip.toLong() * rowBytes.toLong())
                            }
                        }
                        activePixels = targetPool
                        consecutiveErrors = 0
                    } else {
                        val pngBytes = ByteArray(payloadSize)
                        readFully(bis, pngBytes, payloadSize)
                        consecutiveErrors = 0

                        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeByteArray(pngBytes, 0, pngBytes.size, bounds)
                        origW = bounds.outWidth
                        origH = bounds.outHeight
                        if (origW <= 0 || origH <= 0) {
                            continue
                        }
                        lastScreenWidth = origW
                        lastScreenHeight = origH

                        val maxOrig = maxOf(origW, origH)
                        var sample = 1
                        while (maxOrig / (sample * 2) >= q.targetMaxDim) {
                            sample *= 2
                        }

                        val decodeOpts = BitmapFactory.Options().apply {
                            inSampleSize = sample
                            inPreferredConfig = Bitmap.Config.RGB_565
                        }
                        val decoded = BitmapFactory.decodeByteArray(pngBytes, 0, pngBytes.size, decodeOpts)
                            ?: continue

                        var scaled: Bitmap? = null
                        val targetBitmap = try {
                            val curMax = maxOf(decoded.width, decoded.height)
                            if (curMax > q.targetMaxDim + 60) {
                                val ratio = q.targetMaxDim.toFloat() / curMax.toFloat()
                                val tw = (decoded.width * ratio).roundToInt().coerceAtLeast(120)
                                val th = (decoded.height * ratio).roundToInt().coerceAtLeast(120)
                                scaled = Bitmap.createScaledBitmap(decoded, tw, th, true)
                                scaled
                            } else {
                                decoded
                            }
                        } catch (_: Throwable) {
                            decoded
                        }
                        outW = targetBitmap.width
                        outH = targetBitmap.height
                        val totalOutPixels = outW * outH
                        val targetPool = if (usePoolA) {
                            if (pixelPoolA.size < totalOutPixels) pixelPoolA = IntArray(totalOutPixels)
                            pixelPoolA
                        } else {
                            if (pixelPoolB.size < totalOutPixels) pixelPoolB = IntArray(totalOutPixels)
                            pixelPoolB
                        }
                        usePoolA = !usePoolA
                        targetBitmap.getPixels(targetPool, 0, outW, 0, 0, outW, outH)
                        var idx = 0
                        while (idx < totalOutPixels) {
                            sampleHash = (sampleHash xor targetPool[idx].toLong()) * 1099511628211L
                            idx += 13
                        }
                        if (scaled != null && scaled !== decoded) {
                            scaled.recycle()
                        }
                        decoded.recycle()
                        activePixels = targetPool
                    }

                    if (activePixels != null && outW > 0 && outH > 0) {
                        synchronized(framePipeLock) {
                            pendingCapturedFrame = CapturedFrame(
                                pixels = activePixels,
                                outW = outW,
                                outH = outH,
                                origW = origW,
                                origH = origH,
                                quality = q,
                                hash = sampleHash
                            )
                            framePipeLock.notifyAll()
                        }
                    }

                    val elapsed = System.currentTimeMillis() - frameStart
                    val sleepMs = q.frameIntervalMs - elapsed
                    if (sleepMs > 0L) {
                        Thread.sleep(sleepMs)
                    }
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
                synchronized(framePipeLock) {
                    pendingCapturedFrame = null
                    framePipeLock.notifyAll()
                }
                releaseScreenWakeLock()
                runCatching {
                    proc?.outputStream?.write("STOP\n".toByteArray(Charsets.UTF_8))
                    proc?.outputStream?.flush()
                }
                runCatching { proc?.destroy() }
                if (captureProcess === proc) {
                    captureProcess = null
                }
                captureThread = null
                encodeThread?.interrupt()
                encodeThread = null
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

    fun stop() {
        running.set(false)
        synchronized(framePipeLock) {
            pendingCapturedFrame = null
            framePipeLock.notifyAll()
        }
        releaseScreenWakeLock()
        captureThread?.interrupt()
        encodeThread?.interrupt()
        val proc = captureProcess
        captureProcess = null
        runCatching {
            proc?.outputStream?.write("STOP\n".toByteArray(Charsets.UTF_8))
            proc?.outputStream?.flush()
        }
        runCatching { proc?.destroyForcibly() }
    }

    fun shutdown() {
        stop()
        synchronized(inputLock) {
            runCatching { inputWriter?.write("exit\n"); inputWriter?.flush() }
            runCatching { inputProcess?.destroyForcibly() }
            inputWriter = null
            inputProcess = null
        }
        runCatching { inputExecutor.shutdownNow() }
    }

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
        val cmd = when (action.lowercase()) {
            "swipe" -> {
                val x2 = normToPx(normEndX ?: normX, lastScreenWidth)
                val y2 = normToPx(normEndY ?: normY, lastScreenHeight)
                val dur = (durationMs ?: 220).coerceIn(60, 1200)
                "input swipe $x1 $y1 $x2 $y2 $dur"
            }
            "long_press" -> {
                val dur = (durationMs ?: 600).coerceIn(420, 1500)
                "input swipe $x1 $y1 $x1 $y1 $dur"
            }
            else -> "input tap $x1 $y1"
        }
        enqueueInputCommand(cmd)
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
        enqueueInputCommand("input keyevent $keyCode")
    }

    fun dispatchText(rawText: String) {
        val sanitized = rawText
            .replace("\r", "")
            .replace("\n", "")
            .filter { ch -> ch.code in 0x20..0x7E }
            .take(240)
        if (sanitized.isEmpty()) return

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
            if (screenWakeLock?.isHeld == true) {
                screenWakeLock?.release()
            }
        }
        screenWakeLock = null
    }

    private fun ensureScreenAwakeDuringMirror() {
        if (!running.get()) return
        runCatching {
            val pm = context.getSystemService(PowerManager::class.java) ?: return
            if (!pm.isInteractive) {
                acquireScreenWakeLock()
                enqueueInputCommand("input keyevent 224")
            }
        }
    }

    private fun prewarmInputShellAndWakeIfNeeded() {
        val pm = runCatching { context.getSystemService(PowerManager::class.java) }.getOrNull()
        val needsWake = pm != null && !pm.isInteractive
        // Keep persistent input su shell ready before first touch and ensure Android soft keyboard shows on focus
        enqueueInputCommand(
            buildString {
                append("settings put secure show_ime_with_hard_keyboard 1 >/dev/null 2>&1 || true")
                if (needsWake) {
                    append("; input keyevent 224")
                }
            }
        )
    }

    private fun enqueueInputCommand(command: String) {
        inputExecutor.execute {
            if (!RootShell.hasRoot()) return@execute
            synchronized(inputLock) {
                try {
                    if (inputProcess == null || inputProcess?.isAlive != true || inputWriter == null) {
                        val p = ProcessBuilder("su")
                            .redirectErrorStream(true)
                            .start()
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
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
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

    private fun packBinaryFrame(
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
        buf.put(1.toByte()) // protocol v1
        buf.put(quality.wireCode)
        buf.putShort(screenWidth.coerceIn(0, 65535).toShort())
        buf.putShort(screenHeight.coerceIn(0, 65535).toShort())
        buf.putInt(seq)
        System.arraycopy(jpegPayload, 0, packet, 12, jpegPayload.size)
        return packet
    }

    private fun readLeInt(buf: ByteArray, offset: Int): Int {
        return (buf[offset].toInt() and 0xFF) or
            ((buf[offset + 1].toInt() and 0xFF) shl 8) or
            ((buf[offset + 2].toInt() and 0xFF) shl 16) or
            ((buf[offset + 3].toInt() and 0xFF) shl 24)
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

    private fun readFully(bis: InputStream, dest: ByteArray, length: Int) {
        var offset = 0
        while (offset < length) {
            val read = bis.read(dest, offset, length - offset)
            if (read < 0) throw EOFException("Unexpected end of frame stream")
            offset += read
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
