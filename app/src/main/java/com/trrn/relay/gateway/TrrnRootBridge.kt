package com.trrn.relay.gateway

import android.graphics.Rect
import android.hardware.input.InputManager
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Privileged helper executed as UID 0 (root) via:
 *   CLASSPATH=<apk> app_process / com.trrn.relay.gateway.TrrnRootBridge <cmd> [args...]
 *
 * Uses ONLY standard Android SDK APIs + safe reflection so it works across Android 8-15
 * (including MediaTek MT6789 / Android 14 ROMs) without hardcoded binder transaction codes:
 *  - setDataSub <subId>
 *  - setMobileData <subId> <0|1>
 *  - setHotspot <0|1>
 *  - mirror <maxDim> <bitrate> <fps>   (streams hardware H.264 Annex-B + instant MotionEvent/KeyEvent injection)
 */
object TrrnRootBridge {

    private const val MODE_ASYNC = 0

    @JvmStatic
    fun main(args: Array<String>) {
        if (args.isEmpty()) {
            System.err.println("ERR: missing command")
            kotlin.system.exitProcess(2)
        }
        val ok = try {
            when (args[0]) {
                "setDataSub" -> {
                    val subId = args.getOrNull(1)?.toIntOrNull()
                    if (subId == null) fail("ERR: invalid subId") else handleSetDataSub(subId)
                }
                "setMobileData" -> {
                    val subId = args.getOrNull(1)?.toIntOrNull() ?: -1
                    val enable = args.getOrNull(2) == "1"
                    handleSetMobileData(subId, enable)
                }
                "setHotspot" -> {
                    val enable = args.getOrNull(1) == "1"
                    handleSetHotspot(enable)
                }
                "mirror" -> {
                    val maxDim = (args.getOrNull(1)?.toIntOrNull() ?: 1280).coerceIn(360, 1920)
                    val bitrate = (args.getOrNull(2)?.toIntOrNull() ?: 6_000_000).coerceIn(500_000, 16_000_000)
                    val fps = (args.getOrNull(3)?.toIntOrNull() ?: 60).coerceIn(15, 60)
                    runHardwareH264Mirror(maxDim, bitrate, fps)
                }
                else -> fail("ERR: unknown cmd ${args[0]}")
            }
        } catch (t: Throwable) {
            System.err.println("ERR: ${t.javaClass.simpleName}: ${t.message}")
            false
        }
        kotlin.system.exitProcess(if (ok) 0 else 1)
    }

    private fun fail(msg: String): Boolean {
        System.err.println(msg)
        return false
    }

    private fun getServiceBinder(name: String): IBinder? {
        return runCatching {
            val sm = Class.forName("android.os.ServiceManager")
            sm.getMethod("getService", String::class.java).invoke(null, name) as? IBinder
        }.getOrNull()
    }

    private fun handleSetDataSub(subId: Int): Boolean {
        val binder = getServiceBinder("isub") ?: return fail("ERR: isub service unavailable")
        val stubClass = Class.forName("com.android.internal.telephony.ISub\$Stub")
        val isub = stubClass.getMethod("asInterface", IBinder::class.java).invoke(null, binder)
            ?: return fail("ERR: ISub.asInterface returned null")

        val method = isub.javaClass.methods.firstOrNull {
            it.name == "setDefaultDataSubId" && it.parameterTypes.size == 1 && it.parameterTypes[0] == Int::class.javaPrimitiveType
        } ?: return fail("ERR: setDefaultDataSubId not found")

        method.invoke(isub, subId)
        val after = runCatching {
            val getter = isub.javaClass.methods.firstOrNull {
                it.name == "getDefaultDataSubId" && it.parameterTypes.isEmpty()
            }
            getter?.invoke(isub) as? Int
        }.getOrNull()
        println("OK:defaultDataSubId=${after ?: subId}")
        return after == null || after == subId
    }

    private fun handleSetMobileData(subId: Int, enable: Boolean): Boolean {
        val binder = getServiceBinder("phone") ?: return fail("ERR: phone service unavailable")
        val stubClass = Class.forName("com.android.internal.telephony.ITelephony\$Stub")
        val itel = stubClass.getMethod("asInterface", IBinder::class.java).invoke(null, binder)
            ?: return fail("ERR: ITelephony.asInterface returned null")

        var invoked = false
        val methods = itel.javaClass.methods

        // Android 12+ (including Android 14 / MT6789): setDataEnabledForReason(int subId, int reason=0, boolean enabled, String callingPackage)
        if (!invoked) {
            for (m in methods) {
                val p = m.parameterTypes
                if (m.name == "setDataEnabledForReason") {
                    val callRes = runCatching {
                        when {
                            p.size == 4 && p[0] == Int::class.javaPrimitiveType && p[1] == Int::class.javaPrimitiveType && p[2] == Boolean::class.javaPrimitiveType && p[3] == String::class.java -> {
                                m.invoke(itel, subId, 0, enable, "com.android.shell"); true
                            }
                            p.size == 3 && p[0] == Int::class.javaPrimitiveType && p[1] == Int::class.javaPrimitiveType && p[2] == Boolean::class.javaPrimitiveType -> {
                                m.invoke(itel, subId, 0, enable); true
                            }
                            else -> false
                        }
                    }.getOrDefault(false)
                    if (callRes) {
                        invoked = true
                        break
                    }
                }
            }
        }

        // Legacy / fallback: setUserDataEnabled(int subId, boolean enabled) or setDataEnabled(int subId, boolean enabled)
        if (!invoked) {
            for (name in listOf("setUserDataEnabled", "setDataEnabled")) {
                for (m in methods) {
                    val p = m.parameterTypes
                    if (m.name == name) {
                        val callRes = runCatching {
                            when {
                                p.size == 2 && p[0] == Int::class.javaPrimitiveType && p[1] == Boolean::class.javaPrimitiveType -> {
                                    m.invoke(itel, subId, enable); true
                                }
                                p.size == 3 && p[0] == Int::class.javaPrimitiveType && p[1] == Boolean::class.javaPrimitiveType && p[2] == String::class.java -> {
                                    m.invoke(itel, subId, enable, "com.android.shell"); true
                                }
                                p.size == 1 && p[0] == Boolean::class.javaPrimitiveType -> {
                                    m.invoke(itel, enable); true
                                }
                                else -> false
                            }
                        }.getOrDefault(false)
                        if (callRes) {
                            invoked = true
                            break
                        }
                    }
                }
                if (invoked) break
            }
        }

        if (!invoked) return fail("ERR: no setDataEnabled method matched on ITelephony")

        val stateAfter = runCatching {
            val g = methods.firstOrNull {
                it.name == "isDataEnabled" && it.parameterTypes.size == 1 && it.parameterTypes[0] == Int::class.javaPrimitiveType
            } ?: methods.firstOrNull {
                it.name == "getDataEnabled" && it.parameterTypes.size == 1 && it.parameterTypes[0] == Int::class.javaPrimitiveType
            }
            g?.invoke(itel, subId) as? Boolean
        }.getOrNull()
        println("OK:dataEnabled=${stateAfter ?: enable}")
        return true
    }

    private fun handleSetHotspot(enable: Boolean): Boolean {
        if (Looper.myLooper() == null) {
            @Suppress("DEPRECATION")
            Looper.prepareMainLooper()
        }
        val atClass = Class.forName("android.app.ActivityThread")
        val sysThread = atClass.getMethod("systemMain").invoke(null)
        val ctx = atClass.getMethod("getSystemContext").invoke(sysThread) as android.content.Context
        val executor = java.util.concurrent.Executor { r -> r.run() }

        if (enable) {
            // Remove Android 11-15 SoftApConfiguration 5-minute auto-shutdown limit at the framework layer
            runCatching {
                val wm = ctx.getSystemService("wifi") ?: return@runCatching
                val getCfg = wm.javaClass.methods.firstOrNull { it.name == "getSoftApConfiguration" && it.parameterTypes.isEmpty() } ?: return@runCatching
                val curCfg = getCfg.invoke(wm) ?: return@runCatching
                val builderCls = Class.forName("android.net.wifi.SoftApConfiguration\$Builder")
                val builder = builderCls.getConstructor(curCfg.javaClass).newInstance(curCfg)
                runCatching {
                    builderCls.getMethod("setAutoShutdownEnabled", Boolean::class.javaPrimitiveType).invoke(builder, false)
                }
                runCatching {
                    builderCls.getMethod("setShutdownTimeoutMillis", Long::class.javaPrimitiveType).invoke(builder, -1L)
                }
                val newCfg = builderCls.getMethod("build").invoke(builder)
                val setCfg = wm.javaClass.methods.firstOrNull {
                    it.name == "setSoftApConfiguration" && it.parameterTypes.size == 1
                }
                setCfg?.invoke(wm, newCfg)
            }
        }

        // 1. Android 11-15 TetheringManager.startTethering(TetheringRequest, Executor, StartTetheringCallback)
        val tmOk = runCatching {
            val tm = ctx.getSystemService("tethering") ?: return@runCatching false
            if (enable) {
                val reqBuilderClass = Class.forName("android.net.TetheringManager\$TetheringRequest\$Builder")
                val builder = reqBuilderClass.getConstructor(Int::class.javaPrimitiveType).newInstance(0) // TETHERING_WIFI = 0
                val req = reqBuilderClass.getMethod("build").invoke(builder)
                val cbClass = Class.forName("android.net.TetheringManager\$StartTetheringCallback")
                val cbProxy = java.lang.reflect.Proxy.newProxyInstance(
                    cbClass.classLoader,
                    arrayOf(cbClass)
                ) { _, _, _ -> null }
                val m = tm.javaClass.getMethod(
                    "startTethering",
                    req!!.javaClass,
                    java.util.concurrent.Executor::class.java,
                    cbClass
                )
                m.invoke(tm, req, executor, cbProxy)
            } else {
                val m = tm.javaClass.getMethod("stopTethering", Int::class.javaPrimitiveType)
                m.invoke(tm, 0)
            }
            true
        }.getOrDefault(false)
        if (tmOk) {
            println("OK:hotspot=$enable(tm)")
            return true
        }

        // 2. ConnectivityManager.startTethering / stopTethering (works on Android 8-14)
        val cmOk = runCatching {
            val cm = ctx.getSystemService("connectivity") ?: return@runCatching false
            if (enable) {
                val cbClass = Class.forName("android.net.ConnectivityManager\$OnStartTetheringCallback")
                val m = cm.javaClass.getMethod(
                    "startTethering",
                    Int::class.javaPrimitiveType,
                    Boolean::class.javaPrimitiveType,
                    cbClass
                )
                // Some OEMs reject null callbacks; try passing a minimal no-op instance or null fallback.
                val passed = runCatching {
                    val ctor = cbClass.getDeclaredConstructor()
                    ctor.isAccessible = true
                    m.invoke(cm, 0, false, ctor.newInstance())
                    true
                }.getOrDefault(false)
                if (!passed) {
                    m.invoke(cm, *arrayOf<Any?>(0, false, null))
                }
            } else {
                val m = cm.javaClass.getMethod("stopTethering", Int::class.javaPrimitiveType)
                m.invoke(cm, 0)
            }
            true
        }.getOrDefault(false)
        if (cmOk) {
            println("OK:hotspot=$enable(cm)")
            return true
        }

        // 3. WifiManager.startTetheredHotspot / stopSoftAp
        val wmOk = runCatching {
            val wm = ctx.getSystemService("wifi") ?: return@runCatching false
            if (enable) {
                val m = wm.javaClass.methods.firstOrNull { it.name == "startTetheredHotspot" && it.parameterTypes.size == 1 }
                if (m != null) {
                    m.invoke(wm, *arrayOf<Any?>(null))
                    true
                } else {
                    false
                }
            } else {
                val m = wm.javaClass.methods.firstOrNull { it.name == "stopSoftAp" && it.parameterTypes.isEmpty() }
                if (m != null) {
                    m.invoke(wm)
                    true
                } else {
                    false
                }
            }
        }.getOrDefault(false)
        if (wmOk) {
            println("OK:hotspot=$enable(wm)")
            return true
        }
        return fail("ERR: hotspot APIs failed")
    }

    // =========================================================================
    // HARDWARE 60 FPS H.264 SCREEN MIRROR + INSTANT INPUT INJECTION
    // =========================================================================

    private data class DisplayInfoData(val width: Int, val height: Int, val rotation: Int)

    private fun readDisplayInfo(): DisplayInfoData {
        return runCatching {
            val dmg = Class.forName("android.hardware.display.DisplayManagerGlobal")
            val inst = dmg.getMethod("getInstance").invoke(null)
            val info = dmg.getMethod("getDisplayInfo", Int::class.javaPrimitiveType).invoke(inst, 0)
                ?: return@runCatching DisplayInfoData(1080, 2400, 0)
            val fW = info.javaClass.getField("logicalWidth").getInt(info)
            val fH = info.javaClass.getField("logicalHeight").getInt(info)
            val fR = runCatching { info.javaClass.getField("rotation").getInt(info) }.getOrDefault(0)
            if (fW > 0 && fH > 0) DisplayInfoData(fW, fH, fR) else DisplayInfoData(1080, 2400, 0)
        }.getOrDefault(DisplayInfoData(1080, 2400, 0))
    }

    private fun createMirrorDisplay(name: String): IBinder? {
        // Standard path (Android 8-13 & many Android 14 ROMs including MTK)
        val sc = runCatching { Class.forName("android.view.SurfaceControl") }.getOrNull()
        if (sc != null) {
            val direct = runCatching {
                sc.getMethod("createDisplay", String::class.java, Boolean::class.javaPrimitiveType)
                    .invoke(null, name, false) as? IBinder
            }.getOrNull()
            if (direct != null) return direct
        }
        // Android 14 QPR / 15 DisplayControl fallback
        val dc = runCatching { Class.forName("com.android.server.display.DisplayControl") }.getOrNull()
        if (dc != null) {
            return runCatching {
                dc.getMethod("createDisplay", String::class.java, Boolean::class.javaPrimitiveType)
                    .invoke(null, name, false) as? IBinder
            }.getOrNull()
        }
        return null
    }

    private fun configureDisplaySurface(display: IBinder, surface: Surface, srcRect: Rect, dstRect: Rect) {
        val sc = Class.forName("android.view.SurfaceControl")
        val openTx = sc.getMethod("openTransaction")
        val closeTx = sc.getMethod("closeTransaction")
        val setSurface = sc.getMethod("setDisplaySurface", IBinder::class.java, Surface::class.java)
        val setProj = sc.getMethod(
            "setDisplayProjection",
            IBinder::class.java,
            Int::class.javaPrimitiveType,
            Rect::class.java,
            Rect::class.java
        )
        val setStack = sc.getMethod("setDisplayLayerStack", IBinder::class.java, Int::class.javaPrimitiveType)
        openTx.invoke(null)
        try {
            setSurface.invoke(null, display, surface)
            setProj.invoke(null, display, 0, srcRect, dstRect)
            setStack.invoke(null, display, 0)
        } finally {
            closeTx.invoke(null)
        }
    }

    private fun destroyMirrorDisplay(display: IBinder?) {
        display ?: return
        runCatching {
            val sc = Class.forName("android.view.SurfaceControl")
            sc.getMethod("destroyDisplay", IBinder::class.java).invoke(null, display)
        }
        runCatching {
            val dc = Class.forName("com.android.server.display.DisplayControl")
            dc.getMethod("destroyDisplay", IBinder::class.java).invoke(null, display)
        }
    }

    private fun runHardwareH264Mirror(maxDim: Int, bitrate: Int, targetFps: Int): Boolean {
        val info = readDisplayInfo()
        val origW = info.width
        val origH = info.height
        val scale = minOf(1.0, maxDim.toDouble() / maxOf(origW, origH).toDouble())
        // Align to 16px for MediaTek / Qualcomm hardware H.264 encoders
        val encW = (((origW * scale).toInt() + 8) / 16 * 16).coerceAtLeast(320)
        val encH = (((origH * scale).toInt() + 8) / 16 * 16).coerceAtLeast(320)

        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, encW, encH).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, targetFps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L) // 100ms keep-alive frame
            setInteger(MediaFormat.KEY_PRIORITY, 0) // Realtime
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                setInteger(MediaFormat.KEY_OPERATING_RATE, targetFps)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            }
            setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
        }

        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        val configured = runCatching {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            true
        }.getOrElse {
            // Some encoders reject low-latency / operating-rate / CBR keys — retry with minimal safe format
            val safeFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, encW, encH).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, targetFps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
            }
            codec.reset()
            codec.configure(safeFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            true
        }
        if (!configured) {
            runCatching { codec.release() }
            return fail("ERR: MediaCodec configure failed")
        }

        val inputSurface = codec.createInputSurface()
        val display = createMirrorDisplay("trrn-mirror")
        if (display == null) {
            runCatching { inputSurface.release() }
            runCatching { codec.release() }
            return fail("ERR: SurfaceControl.createDisplay returned null")
        }

        val srcRect = Rect(0, 0, origW, origH)
        val dstRect = Rect(0, 0, encW, encH)
        val configuredDisplay = runCatching {
            configureDisplaySurface(display, inputSurface, srcRect, dstRect)
            true
        }.getOrDefault(false)
        if (!configuredDisplay) {
            destroyMirrorDisplay(display)
            runCatching { inputSurface.release() }
            runCatching { codec.release() }
            return fail("ERR: configureDisplaySurface failed")
        }

        codec.start()
        System.err.println("READY:${origW}x${origH}:${encW}x${encH}")

        val running = AtomicBoolean(true)
        // Start instant stdin input injection thread (MotionEvent / KeyEvent directly via InputManager)
        val inputThread = Thread({
            handleInputCommands(running, origW, origH)
        }, "TrrnBridge-Input").apply {
            isDaemon = true
            start()
        }

        val out = BufferedOutputStream(FileOutputStream(FileDescriptor.out), 131072)
        val bufInfo = MediaCodec.BufferInfo()
        val lenHeader = ByteBuffer.allocate(16) // 4-byte totalLen + 12-byte TS v2 header
        var codecConfig: ByteArray? = null
        var seq = 0

        try {
            while (running.get()) {
                val idx = codec.dequeueOutputBuffer(bufInfo, 10_000L)
                if (idx >= 0) {
                    val outBuf = codec.getOutputBuffer(idx)
                    if (outBuf != null && bufInfo.size > 0) {
                        outBuf.position(bufInfo.offset)
                        outBuf.limit(bufInfo.offset + bufInfo.size)
                        val chunk = ByteArray(bufInfo.size)
                        outBuf.get(chunk)

                        val isConfig = (bufInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                        val isKey = (bufInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0

                        if (isConfig) {
                            codecConfig = chunk
                        } else {
                            val payload = if (isKey && codecConfig != null) {
                                val cfg = codecConfig!!
                                ByteArray(cfg.size + chunk.size).also {
                                    System.arraycopy(cfg, 0, it, 0, cfg.size)
                                    System.arraycopy(chunk, 0, it, cfg.size, chunk.size)
                                }
                            } else {
                                chunk
                            }
                            seq++
                            val packetLen = 12 + payload.size
                            lenHeader.clear()
                            lenHeader.putInt(packetLen)
                            lenHeader.put(0x54.toByte()) // 'T'
                            lenHeader.put(0x53.toByte()) // 'S'
                            lenHeader.put(0x02.toByte()) // v2 = H.264 Annex-B
                            lenHeader.put(if (isKey) 0x01.toByte() else 0x00.toByte())
                            lenHeader.putShort(origW.coerceIn(0, 65535).toShort())
                            lenHeader.putShort(origH.coerceIn(0, 65535).toShort())
                            lenHeader.putInt(seq)
                            out.write(lenHeader.array(), 0, 16)
                            out.write(payload)
                            out.flush()
                        }
                    }
                    codec.releaseOutputBuffer(idx, false)
                } else if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    continue
                }
            }
        } catch (_: Throwable) {
            // Pipe closed cleanly on stop
        } finally {
            running.set(false)
            runCatching { inputThread.interrupt() }
            runCatching { out.flush() }
            destroyMirrorDisplay(display)
            runCatching { codec.stop() }
            runCatching { codec.release() }
            runCatching { inputSurface.release() }
        }
        return true
    }

    private fun handleInputCommands(running: AtomicBoolean, screenW: Int, screenH: Int) {
        val injector = resolveInputInjector()
        val br = BufferedReader(InputStreamReader(System.`in`, Charsets.UTF_8))
        val charMap = runCatching { KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD) }.getOrNull()
        var activeDownTime = 0L
        var lastX = 0f
        var lastY = 0f

        fun emitMotion(downTime: Long, action: Int, x: Float, y: Float): Boolean {
            injector ?: return false
            return runCatching {
                val now = SystemClock.uptimeMillis()
                val clampedX = x.coerceIn(0f, screenW.toFloat())
                val clampedY = y.coerceIn(0f, screenH.toFloat())
                val ev = MotionEvent.obtain(downTime, now, action, clampedX, clampedY, 0).apply {
                    source = InputDevice.SOURCE_TOUCHSCREEN
                }
                val ok = injector(ev)
                ev.recycle()
                ok
            }.getOrDefault(false)
        }

        try {
            while (running.get()) {
                val line = br.readLine() ?: break
                val parts = line.trim().split(' ')
                when (parts.getOrNull(0)) {
                    "STOP" -> {
                        if (activeDownTime > 0L) {
                            emitMotion(activeDownTime, MotionEvent.ACTION_CANCEL, lastX, lastY)
                            activeDownTime = 0L
                        }
                        running.set(false)
                        break
                    }
                    "DOWN" -> {
                        val x = parts.getOrNull(1)?.toFloatOrNull() ?: continue
                        val y = parts.getOrNull(2)?.toFloatOrNull() ?: continue
                        if (activeDownTime > 0L) {
                            emitMotion(activeDownTime, MotionEvent.ACTION_CANCEL, lastX, lastY)
                        }
                        val dt = SystemClock.uptimeMillis()
                        if (emitMotion(dt, MotionEvent.ACTION_DOWN, x, y)) {
                            activeDownTime = dt
                            lastX = x
                            lastY = y
                        } else {
                            activeDownTime = 0L
                        }
                    }
                    "MOVE" -> {
                        val x = parts.getOrNull(1)?.toFloatOrNull() ?: continue
                        val y = parts.getOrNull(2)?.toFloatOrNull() ?: continue
                        if (activeDownTime <= 0L) {
                            val dt = SystemClock.uptimeMillis()
                            if (emitMotion(dt, MotionEvent.ACTION_DOWN, x, y)) {
                                activeDownTime = dt
                                lastX = x
                                lastY = y
                            }
                        } else {
                            lastX = x
                            lastY = y
                            emitMotion(activeDownTime, MotionEvent.ACTION_MOVE, x, y)
                        }
                    }
                    "UP" -> {
                        val x = parts.getOrNull(1)?.toFloatOrNull() ?: lastX
                        val y = parts.getOrNull(2)?.toFloatOrNull() ?: lastY
                        if (activeDownTime > 0L) {
                            emitMotion(activeDownTime, MotionEvent.ACTION_UP, x, y)
                            activeDownTime = 0L
                        } else if (!injectTap(injector, x, y)) {
                            execShell("input tap ${x.toInt()} ${y.toInt()}")
                        }
                    }
                    "CANCEL" -> {
                        val x = parts.getOrNull(1)?.toFloatOrNull() ?: lastX
                        val y = parts.getOrNull(2)?.toFloatOrNull() ?: lastY
                        if (activeDownTime > 0L) {
                            emitMotion(activeDownTime, MotionEvent.ACTION_CANCEL, x, y)
                            activeDownTime = 0L
                        }
                    }
                    "TAP" -> {
                        val x = parts.getOrNull(1)?.toFloatOrNull() ?: continue
                        val y = parts.getOrNull(2)?.toFloatOrNull() ?: continue
                        if (!injectTap(injector, x, y)) {
                            execShell("input tap ${x.toInt()} ${y.toInt()}")
                        }
                    }
                    "SWIPE" -> {
                        val x1 = parts.getOrNull(1)?.toFloatOrNull() ?: continue
                        val y1 = parts.getOrNull(2)?.toFloatOrNull() ?: continue
                        val x2 = parts.getOrNull(3)?.toFloatOrNull() ?: continue
                        val y2 = parts.getOrNull(4)?.toFloatOrNull() ?: continue
                        val dur = (parts.getOrNull(5)?.toIntOrNull() ?: 180).coerceIn(40, 1200)
                        if (!injectSwipe(injector, x1, y1, x2, y2, dur)) {
                            execShell("input swipe ${x1.toInt()} ${y1.toInt()} ${x2.toInt()} ${y2.toInt()} $dur")
                        }
                    }
                    "LONG" -> {
                        val x = parts.getOrNull(1)?.toFloatOrNull() ?: continue
                        val y = parts.getOrNull(2)?.toFloatOrNull() ?: continue
                        val dur = (parts.getOrNull(3)?.toIntOrNull() ?: 550).coerceIn(400, 1500)
                        if (!injectSwipe(injector, x, y, x, y, dur)) {
                            execShell("input swipe ${x.toInt()} ${y.toInt()} ${x.toInt()} ${y.toInt()} $dur")
                        }
                    }
                    "KEY" -> {
                        val code = parts.getOrNull(1)?.toIntOrNull() ?: continue
                        if (!injectKey(injector, code)) {
                            execShell("input keyevent $code")
                        }
                    }
                    "TEXT" -> {
                        val b64 = parts.getOrNull(1) ?: continue
                        val text = runCatching {
                            String(android.util.Base64.decode(b64, android.util.Base64.NO_WRAP), Charsets.UTF_8)
                        }.getOrNull() ?: continue
                        if (charMap != null && injector != null) {
                            val events = charMap.getEvents(text.toCharArray())
                            if (events != null) {
                                events.forEach { injector(it) }
                                continue
                            }
                        }
                        val safe = text.replace(" ", "%s").replace("'", "\\'")
                        execShell("input text $safe")
                    }
                }
            }
        } catch (_: Throwable) {
            // Stream closed
        } finally {
            if (activeDownTime > 0L) {
                emitMotion(activeDownTime, MotionEvent.ACTION_CANCEL, lastX, lastY)
                activeDownTime = 0L
            }
            running.set(false)
        }
    }

    private fun resolveInputInjector(): ((InputEvent) -> Boolean)? {
        // Android 14+: InputManagerGlobal.getInstance().injectInputEvent(event, mode)
        val img = runCatching {
            val cls = Class.forName("android.hardware.input.InputManagerGlobal")
            val inst = cls.getMethod("getInstance").invoke(null)
            val m = cls.getMethod("injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType)
            val fn: (InputEvent) -> Boolean = { ev -> (m.invoke(inst, ev, MODE_ASYNC) as? Boolean) ?: true }
            fn
        }.getOrNull()
        if (img != null) return img

        // Android 8-13: InputManager.getInstance().injectInputEvent(event, mode)
        return runCatching {
            val cls = InputManager::class.java
            val inst = cls.getMethod("getInstance").invoke(null)
            val m = cls.getMethod("injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType)
            val fn: (InputEvent) -> Boolean = { ev -> (m.invoke(inst, ev, MODE_ASYNC) as? Boolean) ?: true }
            fn
        }.getOrNull()
    }

    private fun injectTap(injector: ((InputEvent) -> Boolean)?, x: Float, y: Float): Boolean {
        injector ?: return false
        return runCatching {
            val now = SystemClock.uptimeMillis()
            val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, y, 0).apply {
                source = InputDevice.SOURCE_TOUCHSCREEN
            }
            injector(down)
            down.recycle()
            val up = MotionEvent.obtain(now, now + 18L, MotionEvent.ACTION_UP, x, y, 0).apply {
                source = InputDevice.SOURCE_TOUCHSCREEN
            }
            val ok = injector(up)
            up.recycle()
            ok
        }.getOrDefault(false)
    }

    private fun injectSwipe(
        injector: ((InputEvent) -> Boolean)?,
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        durationMs: Int
    ): Boolean {
        injector ?: return false
        return runCatching {
            val downTime = SystemClock.uptimeMillis()
            val steps = (durationMs / 16).coerceIn(4, 30)
            val stepMs = (durationMs.toLong() / steps).coerceAtLeast(6L)
            val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x1, y1, 0).apply {
                source = InputDevice.SOURCE_TOUCHSCREEN
            }
            injector(down)
            down.recycle()
            for (i in 1..steps) {
                val t = i.toFloat() / steps.toFloat()
                val curX = x1 + (x2 - x1) * t
                val curY = y1 + (y2 - y1) * t
                val eventTime = downTime + (i * stepMs)
                val move = MotionEvent.obtain(downTime, eventTime, MotionEvent.ACTION_MOVE, curX, curY, 0).apply {
                    source = InputDevice.SOURCE_TOUCHSCREEN
                }
                injector(move)
                move.recycle()
                Thread.sleep(stepMs.coerceAtMost(12L))
            }
            val up = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x2, y2, 0).apply {
                source = InputDevice.SOURCE_TOUCHSCREEN
            }
            val ok = injector(up)
            up.recycle()
            ok
        }.getOrDefault(false)
    }

    private fun injectKey(injector: ((InputEvent) -> Boolean)?, keyCode: Int): Boolean {
        injector ?: return false
        return runCatching {
            val now = SystemClock.uptimeMillis()
            val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD)
            val up = KeyEvent(now, now + 10L, KeyEvent.ACTION_UP, keyCode, 0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD)
            injector(down) && injector(up)
        }.getOrDefault(false)
    }

    private fun execShell(cmd: String) {
        runCatching {
            ProcessBuilder("sh", "-c", cmd).start()
        }
    }
}
