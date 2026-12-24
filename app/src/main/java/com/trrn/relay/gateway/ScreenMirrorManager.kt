package com.trrn.relay.gateway

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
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
 * Streams Android screen frames and injects touch/key/text input via persistent
 * root shells so mirroring starts hands-free without Android 14 MediaProjection
 * confirmation dialogs.
 */
class ScreenMirrorManager(private val context: Context) {

    enum class Quality(
        val id: String,
        val wireCode: Byte,
        val targetMaxDim: Int,
        val jpegQuality: Int,
        val frameIntervalMs: Long
    ) {
        SMOOTH("smooth", 1, 560, 58, 55L),
        BALANCED("balanced", 2, 400, 46, 120L),
        SAVER("saver", 3, 280, 36, 250L);

        companion object {
            fun fromString(raw: String?): Quality = when (raw?.lowercase()) {
                "smooth" -> SMOOTH
                "saver" -> SAVER
                else -> BALANCED
            }
        }
    }

    private val running = AtomicBoolean(false)
    private val qualityRef = AtomicReference(Quality.BALANCED)
    private val seqCounter = AtomicInteger(0)

    @Volatile private var captureThread: Thread? = null
    @Volatile private var captureProcess: Process? = null
    @Volatile private var inputProcess: Process? = null
    @Volatile private var inputWriter: OutputStreamWriter? = null
    @Volatile private var lastScreenWidth: Int = 1080
    @Volatile private var lastScreenHeight: Int = 2400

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
            val (w, h) = currentScreenSize
            onStateChanged(true, w, h, "Screen mirror active (${qualityRef.get().id}).")
            return
        }

        if (!RootShell.hasRoot()) {
            running.set(false)
            val (w, h) = currentScreenSize
            onStateChanged(false, w, h, "Root permission is required on Android for live screen mirror.")
            return
        }

        seqCounter.set(0)
        val t = Thread({
            var proc: Process? = null
            try {
                proc = ProcessBuilder("su")
                    .redirectErrorStream(false)
                    .start()
                captureProcess = proc

                val writer = OutputStreamWriter(proc.outputStream, Charsets.UTF_8)
                val bis = BufferedInputStream(proc.inputStream, 65536)

                // Single persistent root shell loop using deterministic length-prefixed PNG framing
                writer.write(
                    "TMP=\"/data/local/tmp/.trrn_mirror.png\"\n" +
                        "while IFS= read -r CMD; do\n" +
                        "  [ \"\$CMD\" = \"STOP\" ] && break\n" +
                        "  if screencap -p \"\$TMP\" 2>/dev/null; then\n" +
                        "    SZ=\$(wc -c < \"\$TMP\" 2>/dev/null | tr -d ' \\t\\r\\n')\n" +
                        "    [ -z \"\$SZ\" ] && SZ=\$(stat -c %s \"\$TMP\" 2>/dev/null | tr -d ' \\t\\r\\n')\n" +
                        "    [ -z \"\$SZ\" ] && SZ=0\n" +
                        "    printf \"FRAME %s\\n\" \"\$SZ\"\n" +
                        "    cat \"\$TMP\"\n" +
                        "  else\n" +
                        "    printf \"ERR 0\\n\"\n" +
                        "  fi\n" +
                        "done\n" +
                        "rm -f \"\$TMP\"\n"
                )
                writer.flush()

                var announced = false
                var consecutiveErrors = 0
                val jpegOut = ByteArrayOutputStream(48 * 1024)

                while (running.get() && !Thread.currentThread().isInterrupted) {
                    val frameStart = System.currentTimeMillis()
                    writer.write("NEXT\n")
                    writer.flush()

                    val headerLine = readAsciiLine(bis) ?: break
                    val parts = headerLine.trim().split(' ')
                    val tag = parts.getOrNull(0).orEmpty()
                    val payloadSize = parts.getOrNull(1)?.toIntOrNull() ?: 0

                    if (tag != "FRAME" || payloadSize <= 0 || payloadSize > 16 * 1024 * 1024) {
                        if (payloadSize > 0 && payloadSize <= 16 * 1024 * 1024) {
                            skipFully(bis, payloadSize)
                        }
                        consecutiveErrors++
                        if (consecutiveErrors >= 8) {
                            val (w, h) = currentScreenSize
                            onStateChanged(false, w, h, "Could not capture Android screen.")
                            break
                        }
                        Thread.sleep(150L)
                        continue
                    }

                    val pngBytes = ByteArray(payloadSize)
                    readFully(bis, pngBytes, payloadSize)
                    consecutiveErrors = 0

                    val q = qualityRef.get()
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(pngBytes, 0, pngBytes.size, bounds)
                    val origW = bounds.outWidth
                    val origH = bounds.outHeight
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
                        if (curMax > q.targetMaxDim + 80) {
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

                    jpegOut.reset()
                    targetBitmap.compress(Bitmap.CompressFormat.JPEG, q.jpegQuality, jpegOut)
                    if (scaled != null && scaled !== decoded) {
                        scaled.recycle()
                    }
                    decoded.recycle()

                    val jpegBytes = jpegOut.toByteArray()
                    val seq = seqCounter.incrementAndGet()
                    val packet = packBinaryFrame(
                        quality = q,
                        screenWidth = origW,
                        screenHeight = origH,
                        seq = seq,
                        jpegPayload = jpegBytes
                    )

                    if (!announced) {
                        announced = true
                        onStateChanged(true, origW, origH, "Live screen mirror active (${q.id}).")
                    }
                    onFrame(packet, origW, origH, seq)

                    val elapsed = System.currentTimeMillis() - frameStart
                    val sleepMs = (q.frameIntervalMs - elapsed).coerceAtLeast(8L)
                    Thread.sleep(sleepMs)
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
                runCatching {
                    proc?.outputStream?.write("STOP\n".toByteArray(Charsets.UTF_8))
                    proc?.outputStream?.flush()
                }
                runCatching { proc?.destroy() }
                if (captureProcess === proc) {
                    captureProcess = null
                }
                captureThread = null
                val (w, h) = currentScreenSize
                onStateChanged(false, w, h, null)
            }
        }, "SimpleCall-ScreenMirror").apply {
            isDaemon = true
            start()
        }
        captureThread = t
    }

    fun stop() {
        running.set(false)
        captureThread?.interrupt()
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
                val dur = (durationMs ?: 260).coerceIn(80, 1200)
                "input swipe $x1 $y1 $x2 $y2 $dur"
            }
            "long_press" -> {
                val dur = (durationMs ?: 650).coerceIn(450, 1500)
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

        // Escape shell-sensitive characters strictly and use %s for Android `input text` spaces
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

    private fun skipFully(bis: InputStream, length: Int) {
        var remaining = length.toLong()
        while (remaining > 0) {
            val skipped = bis.skip(remaining)
            if (skipped <= 0) {
                if (bis.read() == -1) break
                remaining--
            } else {
                remaining -= skipped
            }
        }
    }
}
