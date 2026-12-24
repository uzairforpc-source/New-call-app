package com.trrn.relay.gateway

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.media.RingtoneManager
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.telephony.SubscriptionManager
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.atomic.AtomicBoolean

data class DeviceControlSnapshot(
    val mobileDataEnabled: Boolean,
    val dataSimSlot: Int,
    val hotspotEnabled: Boolean,
    val wifiEnabled: Boolean,
    val bluetoothEnabled: Boolean,
    val airplaneModeEnabled: Boolean,
    val flashlightEnabled: Boolean,
    val ringerMode: String, // "normal", "vibrate", "silent"
    val batteryPercent: Int,
    val batteryCharging: Boolean,
    val screenOn: Boolean,
    val message: String? = null
)

/**
 * Executes real Android device controls (with root fallback on rooted devices)
 * for the iPhone Control tab.
 */
object DeviceControlHelper {
    private val torchEnabled = AtomicBoolean(false)
    private val torchCallbackRegistered = AtomicBoolean(false)
    @Volatile private var cachedTorchCameraId: String? = null

    private fun ensureTorchCallback(context: Context) {
        if (!torchCallbackRegistered.compareAndSet(false, true)) return
        runCatching {
            val cm = context.getSystemService(CameraManager::class.java) ?: return
            cm.registerTorchCallback(object : CameraManager.TorchCallback() {
                override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
                    if (cachedTorchCameraId == null || cachedTorchCameraId == cameraId) {
                        torchEnabled.set(enabled)
                    }
                }
            }, Handler(Looper.getMainLooper()))
        }
    }

    private fun resolveTorchCameraId(context: Context): String? {
        cachedTorchCameraId?.let { return it }
        return runCatching {
            val cm = context.getSystemService(CameraManager::class.java) ?: return null
            val chosen = cm.cameraIdList.firstOrNull { id ->
                val chars = cm.getCameraCharacteristics(id)
                val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                val lensFacing = chars.get(CameraCharacteristics.LENS_FACING)
                hasFlash && lensFacing == CameraCharacteristics.LENS_FACING_BACK
            } ?: cm.cameraIdList.firstOrNull { id ->
                cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            }
            cachedTorchCameraId = chosen
            chosen
        }.getOrNull()
    }

    @SuppressLint("MissingPermission")
    fun getState(context: Context, statusMessage: String? = null): DeviceControlSnapshot {
        ensureTorchCallback(context)
        val appCtx = context.applicationContext

        // Battery
        val batteryIntent = runCatching {
            appCtx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val batteryPct = if (level >= 0 && scale > 0) ((level * 100) / scale).coerceIn(0, 100) else -1
        val bStatus = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = bStatus == BatteryManager.BATTERY_STATUS_CHARGING || bStatus == BatteryManager.BATTERY_STATUS_FULL

        // Airplane mode
        val airplane = runCatching {
            Settings.Global.getInt(appCtx.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) == 1
        }.getOrDefault(false)

        // Default data SIM slot
        val dataSlot = resolveActiveDataSimSlot(appCtx)

        // Mobile data
        val mobileData = resolveMobileDataEnabled(appCtx, dataSlot)

        // Wi-Fi
        val wifiMgr = appCtx.getSystemService(WifiManager::class.java)
        val wifiOn = runCatching { wifiMgr?.isWifiEnabled == true }.getOrDefault(false)

        // Hotspot
        val hotspotOn = resolveHotspotEnabled(wifiMgr)

        // Bluetooth
        val btMgr = appCtx.getSystemService(BluetoothManager::class.java)
        val btOn = runCatching { btMgr?.adapter?.isEnabled == true }.getOrDefault(false)

        // Ringer mode (account for DND / zen_mode when Android sets Silent)
        val am = appCtx.getSystemService(AudioManager::class.java)
        val zenMode = runCatching { Settings.Global.getInt(appCtx.contentResolver, "zen_mode", 0) }.getOrDefault(0)
        val ringer = when (am?.ringerMode) {
            AudioManager.RINGER_MODE_SILENT -> "silent"
            AudioManager.RINGER_MODE_VIBRATE -> "vibrate"
            else -> if (zenMode > 0) "silent" else "normal"
        }

        // Screen interactive state
        val pm = appCtx.getSystemService(PowerManager::class.java)
        val screenOn = runCatching { pm?.isInteractive == true }.getOrDefault(true)

        return DeviceControlSnapshot(
            mobileDataEnabled = mobileData,
            dataSimSlot = dataSlot,
            hotspotEnabled = hotspotOn,
            wifiEnabled = wifiOn,
            bluetoothEnabled = btOn,
            airplaneModeEnabled = airplane,
            flashlightEnabled = torchEnabled.get(),
            ringerMode = ringer,
            batteryPercent = batteryPct,
            batteryCharging = charging,
            screenOn = screenOn,
            message = statusMessage
        )
    }

    @SuppressLint("MissingPermission")
    fun executeAction(context: Context, action: String, value: String?): Pair<Boolean, String> {
        ensureTorchCallback(context)
        val appCtx = context.applicationContext
        val boolVal = value?.equals("true", ignoreCase = true) == true
        return when (action.lowercase()) {
            "mobile_data" -> {
                val cmd = if (boolVal) "svc data enable" else "svc data disable"
                val ok = runRoot(cmd)
                if (ok) true to (if (boolVal) "Mobile data turned ON" else "Mobile data turned OFF")
                else false to "Root permission needed to toggle mobile data."
            }
            "data_sim" -> {
                val slot = (value?.toIntOrNull() ?: 0).coerceIn(0, 1)
                val subId = findSubIdForSlot(appCtx, slot)
                if (subId == null) {
                    false to "SIM ${slot + 1} is not ready."
                } else {
                    val cmd = buildString {
                        append("settings put global multi_sim_data_call $subId; ")
                        append("settings put global multi_sim_data_call_sub $subId; ")
                        append("settings put global mobile_data$subId 1; ")
                        append("settings put global mobile_data 1")
                    }
                    val ok = runRoot(cmd)
                    // Also trigger native reflection if privileged, harmless if denied
                    runCatching {
                        val sm = appCtx.getSystemService(SubscriptionManager::class.java)
                        val m = sm?.javaClass?.getMethod("setDefaultDataSubId", Int::class.javaPrimitiveType)
                        m?.invoke(sm, subId)
                    }
                    if (ok) true to "Switched data preference to SIM ${slot + 1}."
                    else false to "Could not switch data SIM (root required)."
                }
            }
            "hotspot" -> {
                val ok = toggleHotspot(appCtx, boolVal)
                if (ok) true to (if (boolVal) "Hotspot turned ON" else "Hotspot turned OFF")
                else false to "Hotspot toggle blocked by ROM — open Hotspot settings on Android."
            }
            "wifi" -> {
                val ok = runRoot(if (boolVal) "svc wifi enable" else "svc wifi disable")
                if (ok) true to (if (boolVal) "Wi-Fi turned ON" else "Wi-Fi turned OFF")
                else false to "Root permission needed to toggle Wi-Fi."
            }
            "bluetooth" -> {
                val ok = runRoot(if (boolVal) "svc bluetooth enable" else "svc bluetooth disable")
                if (ok) true to (if (boolVal) "Bluetooth turned ON" else "Bluetooth turned OFF")
                else false to "Root permission needed to toggle Bluetooth."
            }
            "airplane_mode" -> {
                val cmd = if (boolVal) {
                    "cmd connectivity airplane-mode enable || (settings put global airplane_mode_on 1 && am broadcast -a android.intent.action.AIRPLANE_MODE --ez state true)"
                } else {
                    "cmd connectivity airplane-mode disable || (settings put global airplane_mode_on 0 && am broadcast -a android.intent.action.AIRPLANE_MODE --ez state false)"
                }
                val ok = runRoot(cmd)
                if (ok) true to (if (boolVal) "Airplane mode ON" else "Airplane mode OFF")
                else false to "Could not toggle Airplane mode."
            }
            "flashlight" -> {
                val camId = resolveTorchCameraId(appCtx)
                if (camId == null) {
                    false to "Flashlight not available."
                } else {
                    val ok = runCatching {
                        val cm = appCtx.getSystemService(CameraManager::class.java) ?: return@runCatching false
                        cm.setTorchMode(camId, boolVal)
                        torchEnabled.set(boolVal)
                        true
                    }.getOrDefault(false)
                    if (ok) true to (if (boolVal) "Flashlight ON" else "Flashlight OFF")
                    else false to "Could not toggle flashlight."
                }
            }
            "ringer_mode" -> {
                val am = appCtx.getSystemService(AudioManager::class.java)
                val targetName = when (value?.lowercase()) {
                    "silent" -> "silent"
                    "vibrate" -> "vibrate"
                    else -> "normal"
                }
                val targetMode = when (targetName) {
                    "silent" -> AudioManager.RINGER_MODE_SILENT
                    "vibrate" -> AudioManager.RINGER_MODE_VIBRATE
                    else -> AudioManager.RINGER_MODE_NORMAL
                }
                val rootMode = when (targetMode) {
                    AudioManager.RINGER_MODE_SILENT -> "0"
                    AudioManager.RINGER_MODE_VIBRATE -> "1"
                    else -> "2"
                }

                // Clear or set DND cleanly via root because Android blocks/keeps DND on silent <-> ring transitions
                val rootCmd = when (targetMode) {
                    AudioManager.RINGER_MODE_SILENT ->
                        "cmd audio set-ringer-mode 0 2>/dev/null || settings put global mode_ringer 0; " +
                            "cmd notification set_dnd alarms 2>/dev/null || settings put global zen_mode 3"
                    AudioManager.RINGER_MODE_VIBRATE ->
                        "cmd notification set_dnd off 2>/dev/null || true; settings put global zen_mode 0; " +
                            "cmd audio set-ringer-mode 1 2>/dev/null || true; settings put global mode_ringer 1"
                    else ->
                        "cmd notification set_dnd off 2>/dev/null || true; settings put global zen_mode 0; " +
                            "cmd audio set-ringer-mode 2 2>/dev/null || true; settings put global mode_ringer 2"
                }
                val rootOk = runRoot(rootCmd)
                runCatching {
                    am?.ringerMode = targetMode
                    if (targetMode == AudioManager.RINGER_MODE_NORMAL && am != null) {
                        val curVol = am.getStreamVolume(AudioManager.STREAM_RING)
                        if (curVol <= 0) {
                            val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_RING)
                            am.setStreamVolume(AudioManager.STREAM_RING, ((maxVol * 3) / 5).coerceAtLeast(1), 0)
                        }
                    }
                }
                val directMatch = runCatching { am?.ringerMode == targetMode }.getOrDefault(false)
                if (rootOk || directMatch) {
                    true to "Ringer set to $targetName."
                } else {
                    false to "Root or Do Not Disturb permission needed to change ringer mode ($rootMode)."
                }
            }
            "find_phone" -> {
                playFindMyPhoneAlert(appCtx)
                true to "Ringing & vibrating Android phone for 4 seconds."
            }
            "screen_lock" -> {
                val ok = runRoot("input keyevent 223") // KEYCODE_SLEEP (never toggles screen on if already off)
                if (ok) true to "Android screen locked."
                else false to "Root permission needed to lock screen."
            }
            "screen_wake" -> {
                val ok = runRoot("input keyevent 224") // KEYCODE_WAKEUP
                if (ok) true to "Android screen turned ON."
                else false to "Root permission needed to wake screen."
            }
            else -> false to "Unknown control action: $action"
        }
    }

    @SuppressLint("MissingPermission")
    private fun findSubIdForSlot(context: Context, slot: Int): Int? {
        return runCatching {
            val sm = context.getSystemService(SubscriptionManager::class.java) ?: return null
            val info = sm.activeSubscriptionInfoList.orEmpty().firstOrNull { it.simSlotIndex == slot }
            info?.subscriptionId
        }.getOrNull()
    }

    @SuppressLint("MissingPermission")
    private fun resolveActiveDataSimSlot(context: Context): Int {
        return runCatching {
            val sm = context.getSystemService(SubscriptionManager::class.java)
            val defaultSub = SubscriptionManager.getDefaultDataSubscriptionId()
            if (defaultSub != SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
                val slot = sm?.activeSubscriptionInfoList.orEmpty()
                    .firstOrNull { it.subscriptionId == defaultSub }?.simSlotIndex
                if (slot != null && slot in 0..1) return slot
            }
            val raw = Settings.Global.getInt(context.contentResolver, "multi_sim_data_call", -1)
            if (raw >= 0) {
                val slot = sm?.activeSubscriptionInfoList.orEmpty()
                    .firstOrNull { it.subscriptionId == raw }?.simSlotIndex
                if (slot != null && slot in 0..1) return slot
            }
            0
        }.getOrDefault(0)
    }

    private fun resolveMobileDataEnabled(context: Context, dataSlot: Int): Boolean {
        val subId = findSubIdForSlot(context, dataSlot)
        if (subId != null) {
            val bySub = runCatching {
                Settings.Global.getInt(context.contentResolver, "mobile_data$subId", -1)
            }.getOrDefault(-1)
            if (bySub == 0 || bySub == 1) return bySub == 1
        }
        return runCatching {
            Settings.Global.getInt(context.contentResolver, "mobile_data", 0) == 1
        }.getOrDefault(false)
    }

    private fun resolveHotspotEnabled(wifiMgr: WifiManager?): Boolean {
        val viaReflection = runCatching {
            val m = wifiMgr?.javaClass?.getMethod("isWifiApEnabled")
            m?.invoke(wifiMgr) as? Boolean
        }.getOrNull()
        if (viaReflection != null) return viaReflection

        val viaState = runCatching {
            val m = wifiMgr?.javaClass?.getMethod("getWifiApState")
            val state = m?.invoke(wifiMgr) as? Int ?: return@runCatching null
            // WIFI_AP_STATE_ENABLING = 12, WIFI_AP_STATE_ENABLED = 13
            state == 12 || state == 13
        }.getOrNull()
        if (viaState != null) return viaState

        val out = runRootOutput("dumpsys wifi | grep -m 1 -E 'SoftApManager|curState=Started|mSoftApState' || true")
        return out.contains("Started", ignoreCase = true) || out.contains("ENABLED", ignoreCase = true)
    }

    private fun toggleHotspot(context: Context, enable: Boolean): Boolean {
        // 1. Try privileged ConnectivityManager.startTethering / stopTethering via reflection
        val viaConnMgr = runCatching {
            val cm = context.getSystemService("connectivity") ?: return@runCatching false
            if (enable) {
                val cbClass = Class.forName("android.net.ConnectivityManager\$OnStartTetheringCallback")
                val m = cm.javaClass.getMethod(
                    "startTethering",
                    Int::class.javaPrimitiveType,
                    Boolean::class.javaPrimitiveType,
                    cbClass
                )
                m.invoke(cm, 0, false, null)
                true
            } else {
                val m = cm.javaClass.getMethod("stopTethering", Int::class.javaPrimitiveType)
                m.invoke(cm, 0)
                true
            }
        }.getOrDefault(false)
        if (viaConnMgr) return true

        // 2. Fallback via root binder calls / cmd wifi for Android 14
        val cmd = if (enable) {
            "service call tethering 4 i32 0 2>/dev/null || service call wifi 47 2>/dev/null"
        } else {
            "service call tethering 5 i32 0 2>/dev/null || service call wifi 49 2>/dev/null"
        }
        return runRoot(cmd)
    }

    private fun playFindMyPhoneAlert(context: Context) {
        val mainHandler = Handler(Looper.getMainLooper())
        mainHandler.post {
            runCatching {
                val am = context.getSystemService(AudioManager::class.java)
                val maxAlarm = am?.getStreamMaxVolume(AudioManager.STREAM_ALARM) ?: 10
                val prevAlarm = am?.getStreamVolume(AudioManager.STREAM_ALARM) ?: maxAlarm
                am?.setStreamVolume(AudioManager.STREAM_ALARM, maxAlarm, 0)

                val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                    ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
                val ringtone = RingtoneManager.getRingtone(context, uri)
                ringtone?.play()

                val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    context.getSystemService(VibratorManager::class.java)?.defaultVibrator
                } else {
                    @Suppress("DEPRECATION")
                    context.getSystemService(Vibrator::class.java)
                }
                vibrator?.vibrate(
                    VibrationEffect.createWaveform(longArrayOf(0L, 450L, 200L, 450L, 200L, 450L, 200L, 450L), -1)
                )

                mainHandler.postDelayed({
                    runCatching { ringtone?.stop() }
                    runCatching { vibrator?.cancel() }
                    runCatching { am?.setStreamVolume(AudioManager.STREAM_ALARM, prevAlarm, 0) }
                }, 4000L)
            }
        }
    }

    private val rootShellLock = Any()
    @Volatile private var persistentSuProcess: Process? = null
    @Volatile private var persistentSuWriter: java.io.BufferedWriter? = null
    @Volatile private var persistentSuReader: BufferedReader? = null

    private fun runRoot(command: String): Boolean {
        synchronized(rootShellLock) {
            val fast = runPersistentRoot(command)
            if (fast != null) return fast == 0
        }
        return runCatching {
            val proc = ProcessBuilder("su", "-c", command)
                .redirectErrorStream(true)
                .start()
            val code = proc.waitFor()
            code == 0
        }.getOrDefault(false)
    }

    private fun runPersistentRoot(command: String): Int? {
        return runCatching {
            if (persistentSuProcess == null || persistentSuProcess?.isAlive != true ||
                persistentSuWriter == null || persistentSuReader == null
            ) {
                runCatching { persistentSuProcess?.destroyForcibly() }
                val proc = ProcessBuilder("su")
                    .redirectErrorStream(true)
                    .start()
                persistentSuProcess = proc
                persistentSuWriter = java.io.BufferedWriter(java.io.OutputStreamWriter(proc.outputStream, Charsets.UTF_8))
                persistentSuReader = BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8))
            }
            val token = "__TRRN_RC_${System.nanoTime()}__"
            val writer = persistentSuWriter ?: return@runCatching null
            val reader = persistentSuReader ?: return@runCatching null
            writer.write("$command\nprintf \"$token:%s\\n\" \"\$?\"\n")
            writer.flush()
            while (true) {
                val line = reader.readLine() ?: throw java.io.EOFException("su closed")
                val idx = line.indexOf("$token:")
                if (idx >= 0) {
                    return@runCatching line.substring(idx + token.length + 1).trim().toIntOrNull() ?: 0
                }
            }
            @Suppress("UNREACHABLE_CODE")
            null
        }.getOrElse {
            runCatching { persistentSuProcess?.destroyForcibly() }
            persistentSuProcess = null
            persistentSuWriter = null
            persistentSuReader = null
            null
        }
    }

    private fun runRootOutput(command: String): String {
        return runCatching {
            val proc = ProcessBuilder("su", "-c", command)
                .redirectErrorStream(true)
                .start()
            val text = BufferedReader(InputStreamReader(proc.inputStream)).use { it.readText() }
            proc.waitFor()
            text
        }.getOrDefault("")
    }
}
