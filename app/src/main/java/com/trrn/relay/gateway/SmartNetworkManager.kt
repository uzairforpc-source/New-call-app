package com.trrn.relay.gateway

import android.content.Context
import android.net.wifi.WifiManager
import com.trrn.relay.data.AppPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Root-powered Wi-Fi & Hotspot manager:
 * 1. Keeps Wi-Fi ON and remembers every Wi-Fi network where the iPhone successfully connects.
 * 2. When disconnected from the iPhone — either with no Wi-Fi (15s) or on a Wi-Fi where the
 *    iPhone is not found (25s) — turns Hotspot ON automatically so the iPhone can join it.
 * 3. While Hotspot is ON (and not in an active call), checks for a saved Wi-Fi returning;
 *    if found, turns Hotspot OFF and reconnects to that Wi-Fi automatically.
 * 4. If no iPhone connects and no saved Wi-Fi is found within 5 minutes of Hotspot starting,
 *    turns Hotspot OFF automatically and re-enables Wi-Fi to save battery.
 */
class SmartNetworkManager(
    private val context: Context,
    private val prefs: AppPreferences,
    private val isActorConnected: () -> Boolean,
    private val isInActiveCall: () -> Boolean = { false },
    private val onStatusChanged: (String) -> Unit,
    private val onLog: (String) -> Unit
) {
    private val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    private var monitorJob: Job? = null
    private val hotspotActive = AtomicBoolean(false)
    private var lastHotspotSwitchMs = 0L
    private var hotspotStartedAtMs = 0L
    private var hotspotCooldownUntilMs = 0L
    private var lastWifiRetryMs = 0L
    private var lastWifiBackCheckMs = 0L
    private var disconnectedSinceMs = 0L
    private var lastObservedSsid: String? = null
    @Volatile private var cachedRootSsid: String? = null
    @Volatile private var lastSsidNetworkEpoch: Int = -1
    @Volatile private var lastRootSsidCheckMs: Long = 0L
    private val networkEpoch = AtomicInteger(0)

    fun onNetworkChanged() {
        val now = System.currentTimeMillis()
        networkEpoch.incrementAndGet()
        cachedRootSsid = null
        lastRootSsidCheckMs = 0L
        // If Wi-Fi changes outside our own Hotspot switch transition, allow fresh Hotspot recovery
        if (!hotspotActive.get() && now - lastHotspotSwitchMs > 15_000L) {
            hotspotCooldownUntilMs = 0L
        }
    }

    @Volatile
    var currentStatusNote: String = "Wi-Fi & Hotspot ready"
        private set

    fun isFallbackHotspotActive(): Boolean = hotspotActive.get()

    fun start(scope: CoroutineScope) {
        if (monitorJob?.isActive == true) return
        monitorJob = scope.launch(Dispatchers.IO) {
            // Brief startup wait so existing Wi-Fi finishes associating after boot
            delay(4_000L)
            val initialHotspot = ActualChecklistHelper.isHotspotActive()
            hotspotActive.set(initialHotspot)
            if (initialHotspot && !isActorConnected()) {
                hotspotStartedAtMs = System.currentTimeMillis()
            }

            while (isActive) {
                if (!prefs.isAutoNetworkRecoveryEnabled()) {
                    delay(10_000L)
                    continue
                }

                val savedSsids = prefs.getSharedWifiSsids()
                val now = System.currentTimeMillis()
                val osHotspotNow = ActualChecklistHelper.isHotspotActive()
                val hotspotNow = osHotspotNow || hotspotActive.get()
                if (osHotspotNow) {
                    hotspotActive.set(true)
                }

                // Connected to iPhone — reset disconnect & timeout timers, remember Wi-Fi SSID
                if (isActorConnected()) {
                    disconnectedSinceMs = 0L
                    hotspotStartedAtMs = 0L
                    hotspotCooldownUntilMs = 0L
                    val ssid = readCurrentWifiSsid()
                    if (!ssid.isNullOrBlank()) {
                        lastObservedSsid = ssid
                        val before = prefs.getLastSharedWifiSsid()
                        prefs.rememberSharedWifiSsid(ssid)
                        if (before != ssid) {
                            onLog("Saved Wi-Fi: $ssid")
                        }
                        if (hotspotNow) {
                            onLog("Connected on Wi-Fi ($ssid) — turning off Hotspot.")
                            disableHotspotViaRoot()
                            hotspotActive.set(false)
                        }
                        updateStatus("Connected on Wi-Fi ($ssid)")
                    } else if (hotspotNow) {
                        val hsSsid = prefs.getHotspotSsid()
                        if (savedSsids.isNotEmpty() && !isInActiveCall() && now - lastWifiBackCheckMs > 30_000L) {
                            lastWifiBackCheckMs = now
                            val returningWifi = findVisibleSharedWifi(savedSsids)
                            if (returningWifi != null) {
                                onLog("Saved Wi-Fi '$returningWifi' is back — turning off Hotspot and connecting...")
                                updateStatus("Switching back to Wi-Fi ($returningWifi)...")
                                switchFromHotspotToWifi(returningWifi)
                                delay(8_000L)
                                continue
                            }
                        }
                        updateStatus("Connected via Hotspot ($hsSsid)")
                    } else {
                        updateStatus("Connected")
                    }
                    delay(12_000L)
                    continue
                }

                // Not connected to iPhone yet
                if (disconnectedSinceMs == 0L) {
                    disconnectedSinceMs = now
                }

                // If Hotspot is already running, watch for saved Wi-Fi returning AND enforce 5-min auto-OFF
                if (hotspotNow) {
                    hotspotActive.set(true)
                    if (hotspotStartedAtMs == 0L) {
                        hotspotStartedAtMs = now
                    }
                    val hsSsid = prefs.getHotspotSsid()

                    // Check if saved Wi-Fi is back in range
                    if (savedSsids.isNotEmpty() && now - lastWifiBackCheckMs > 20_000L) {
                        lastWifiBackCheckMs = now
                        val returningWifi = findVisibleSharedWifi(savedSsids)
                        if (returningWifi != null) {
                            onLog("Saved Wi-Fi '$returningWifi' is back — turning off Hotspot and connecting...")
                            updateStatus("Switching back to Wi-Fi ($returningWifi)...")
                            switchFromHotspotToWifi(returningWifi)
                            delay(8_000L)
                            continue
                        }
                    }

                    // Turn Hotspot OFF after 5 minutes with no iPhone connection & no saved Wi-Fi found
                    val elapsedMs = now - hotspotStartedAtMs
                    if (elapsedMs >= HOTSPOT_IDLE_TIMEOUT_MS) {
                        onLog("No iPhone or saved Wi-Fi after 5 minutes — turning Hotspot OFF.")
                        updateStatus("Hotspot timed out (5 min) — back on Wi-Fi")
                        disableHotspotViaRoot()
                        hotspotActive.set(false)
                        hotspotStartedAtMs = 0L
                        hotspotCooldownUntilMs = now + HOTSPOT_COOLDOWN_MS
                        lastHotspotSwitchMs = now
                        delay(1_500L)
                        ensureWifiEnabledViaRoot()
                        delay(8_000L)
                        continue
                    }

                    val remainSec = ((HOTSPOT_IDLE_TIMEOUT_MS - elapsedMs) / 1000L).coerceAtLeast(0L)
                    val mins = remainSec / 60L
                    val secs = remainSec % 60L
                    updateStatus("Hotspot ON ($hsSsid) — auto-off in ${mins}m ${secs}s")
                    delay(8_000L)
                    continue
                }

                // Hotspot is OFF — keep Wi-Fi ON
                if (wifiManager?.isWifiEnabled != true) {
                    onLog("Wi-Fi is off — turning Wi-Fi ON...")
                    updateStatus("Turning Wi-Fi ON...")
                    ensureWifiEnabledViaRoot()
                    delay(5_000L)
                }

                val currentSsid = readCurrentWifiSsid()
                if (currentSsid != lastObservedSsid) {
                    lastObservedSsid = currentSsid
                    // Real Wi-Fi change occurred — reset disconnect timer and cooldown
                    if (!currentSsid.isNullOrBlank()) {
                        hotspotCooldownUntilMs = 0L
                    }
                }

                // If not connected to Wi-Fi yet, try visible saved Wi-Fi first
                if (currentSsid.isNullOrBlank() && savedSsids.isNotEmpty() && now - lastWifiRetryMs > 12_000L) {
                    val visible = findVisibleSharedWifi(savedSsids)
                    if (visible != null) {
                        onLog("Found saved Wi-Fi '$visible' — connecting...")
                        updateStatus("Connecting to Wi-Fi ($visible)...")
                        val triggered = forceConnectWifiViaRoot(visible)
                        lastWifiRetryMs = now
                        if (triggered) {
                            delay(8_000L)
                            val afterSsid = readCurrentWifiSsid()
                            if (!afterSsid.isNullOrBlank()) {
                                updateStatus("On Wi-Fi ($afterSsid) — waiting for iPhone")
                                continue
                            }
                        }
                    } else {
                        lastWifiRetryMs = now
                    }
                }

                val disconnectedForMs = now - disconnectedSinceMs
                val waitThresholdMs = if (currentSsid.isNullOrBlank()) NO_WIFI_HOTSPOT_DELAY_MS else ON_WIFI_HOTSPOT_DELAY_MS

                // In cooldown after a 5-min Hotspot timeout — stay on Wi-Fi without thrashing
                if (now < hotspotCooldownUntilMs) {
                    val label = if (!currentSsid.isNullOrBlank()) "On Wi-Fi ($currentSsid)" else "Wi-Fi standby"
                    updateStatus("$label — waiting for iPhone")
                    delay(8_000L)
                    continue
                }

                // If still waiting briefly before starting Hotspot, show clear status
                if (disconnectedForMs < waitThresholdMs) {
                    val remain = ((waitThresholdMs - disconnectedForMs) / 1000L).coerceAtLeast(1L)
                    val label = if (!currentSsid.isNullOrBlank()) "On Wi-Fi ($currentSsid)" else "No Wi-Fi"
                    updateStatus("$label — checking for iPhone (${remain}s)")
                    delay(5_000L)
                    continue
                }

                // Never disturb Wi-Fi or start Hotspot during an active phone call
                if (isInActiveCall()) {
                    delay(6_000L)
                    continue
                }

                // iPhone not found on same Wi-Fi (or no Wi-Fi) — turn Hotspot ON automatically
                if (now - lastHotspotSwitchMs > 20_000L && !isActorConnected()) {
                    val hsSsid = prefs.getHotspotSsid()
                    val hsPass = prefs.getHotspotPassword()
                    val reason = if (!currentSsid.isNullOrBlank()) {
                        "iPhone not found on Wi-Fi ($currentSsid)"
                    } else {
                        "Wi-Fi not found"
                    }
                    onLog("$reason — turning Hotspot ON ($hsSsid)...")
                    updateStatus("Starting Hotspot ($hsSsid)...")
                    val ok = enableHotspotViaRoot(
                        ssid = hsSsid,
                        password = hsPass,
                        allowWifiFallbackOff = !currentSsid.isNullOrBlank()
                    )
                    val finishedAt = System.currentTimeMillis()
                    lastHotspotSwitchMs = finishedAt
                    lastWifiBackCheckMs = finishedAt
                    if (ok) {
                        hotspotActive.set(true)
                        hotspotStartedAtMs = finishedAt
                        updateStatus("Hotspot ON ($hsSsid) — auto-off in 5m 0s")
                    } else {
                        updateStatus("Could not turn Hotspot ON automatically on this phone")
                    }
                }

                delay(6_000L)
            }
        }
    }

    fun stop() {
        monitorJob?.cancel()
        monitorJob = null
    }

    private suspend fun switchFromHotspotToWifi(targetSsid: String) {
        disableHotspotViaRoot()
        hotspotActive.set(false)
        hotspotStartedAtMs = 0L
        hotspotCooldownUntilMs = 0L
        lastHotspotSwitchMs = System.currentTimeMillis()
        delay(1_500L)
        ensureWifiEnabledViaRoot()
        delay(2_000L)
        forceConnectWifiViaRoot(targetSsid)
        lastWifiRetryMs = System.currentTimeMillis()
        disconnectedSinceMs = System.currentTimeMillis()
    }

    fun readCurrentWifiSsid(): String? {
        // 1. Standard WifiManager first (zero root / zero toast)
        val fromApi = runCatching {
            @Suppress("DEPRECATION")
            val info = wifiManager?.connectionInfo
            info?.ssid?.trim()?.removeSurrounding("\"")?.takeIf {
                it.isNotBlank() && !it.equals("<unknown ssid>", ignoreCase = true) && it != "0x"
            }
        }.getOrNull()
        if (!fromApi.isNullOrBlank()) {
            cachedRootSsid = fromApi
            lastSsidNetworkEpoch = networkEpoch.get()
            return fromApi
        }

        val epoch = networkEpoch.get()
        val nowMs = System.currentTimeMillis()
        if (lastSsidNetworkEpoch == epoch && (cachedRootSsid != null || nowMs - lastRootSsidCheckMs < 30_000L)) {
            return cachedRootSsid
        }
        if (wifiManager?.isWifiEnabled != true) {
            cachedRootSsid = null
            lastSsidNetworkEpoch = epoch
            lastRootSsidCheckMs = nowMs
            return null
        }

        val fromRoot = runCatching {
            val out = runSu("cmd wifi status 2>/dev/null || dumpsys wifi 2>/dev/null | grep -m1 'SSID:'")
            val regex = Regex("""SSID:\s*"?([^",\n\r]+)"?""")
            regex.find(out)?.groupValues?.getOrNull(1)
                ?.trim()
                ?.removeSurrounding("\"")
                ?.takeIf { it.isNotBlank() && !it.equals("<unknown ssid>", ignoreCase = true) }
        }.getOrNull()
        cachedRootSsid = fromRoot
        lastSsidNetworkEpoch = epoch
        lastRootSsidCheckMs = nowMs
        return fromRoot
    }

    private fun findVisibleSharedWifi(savedSsids: List<String>): String? {
        return runCatching {
            runSu("cmd wifi start-scan 2>/dev/null")
            val scan = runSu("cmd wifi list-scan-results 2>/dev/null")
            if (scan.isBlank()) return@runCatching null
            savedSsids.firstOrNull { ssid ->
                val tokenRegex = Regex("(?i)(?:^|\\s|\")" + Regex.escape(ssid) + "(?:\\s|\"|$)")
                scan.lines().any { line -> tokenRegex.containsMatchIn(line) }
            }
        }.getOrNull()
    }

    private fun ensureWifiEnabledViaRoot() {
        runSu("svc wifi enable 2>/dev/null || cmd wifi set-wifi-enabled enabled 2>/dev/null")
    }

    private fun forceConnectWifiViaRoot(ssid: String): Boolean {
        val safeSsid = ssid.replace("'", "'\"'\"'")
        val listOut = runSu("cmd wifi list-networks 2>/dev/null")
        val tokenRegex = Regex("(?i)(?:^|\\s|\")" + Regex.escape(ssid) + "(?:\\s|\"|$)")
        val netId = listOut.lines().firstOrNull { line ->
            tokenRegex.containsMatchIn(line)
        }?.trim()?.split(Regex("\\s+"))?.firstOrNull()?.takeIf { it.all(Char::isDigit) }

        if (netId != null) {
            val out = runSu(
                "wpa_cli -i wlan0 enable_network $netId 2>/dev/null && wpa_cli -i wlan0 select_network $netId 2>/dev/null"
            )
            if (out.contains("OK", ignoreCase = true)) {
                return true
            }
        }
        val res = runSu("cmd wifi connect-network '$safeSsid' open 2>/dev/null")
        return res.isNotBlank() && !res.contains("error", ignoreCase = true) && !res.contains("usage", ignoreCase = true)
    }

    private fun enableHotspotViaRoot(
        ssid: String,
        password: String,
        allowWifiFallbackOff: Boolean
    ): Boolean {
        val safeSsid = ssid.replace("'", "'\"'\"'")
        val safePass = password.replace("'", "'\"'\"'")
        val cmd = if (password.length >= 8) {
            "cmd wifi start-softap '$safeSsid' wpa2 '$safePass' 2>/dev/null || cmd connectivity start-tethering wifi 2>/dev/null"
        } else {
            "cmd connectivity start-tethering wifi 2>/dev/null || cmd wifi start-softap '$safeSsid' open 2>/dev/null"
        }
        var out = runSu(cmd)
        Thread.sleep(1_500L)
        if (verifyHotspotUp(out)) {
            return true
        }

        // Some Android devices without STA+AP concurrency reject SoftAP while Wi-Fi STA is connected.
        if (allowWifiFallbackOff && !isActorConnected() && !isInActiveCall()) {
            onLog("Retrying Hotspot after briefly pausing Wi-Fi...")
            runSu("cmd wifi set-wifi-enabled disabled 2>/dev/null || svc wifi disable 2>/dev/null")
            Thread.sleep(900L)
            out = runSu(cmd)
            Thread.sleep(1_800L)
            if (verifyHotspotUp(out)) {
                return true
            }
            // Restore Wi-Fi if Hotspot still could not start
            ensureWifiEnabledViaRoot()
        }
        return false
    }

    private fun verifyHotspotUp(startOutput: String): Boolean {
        if (ActualChecklistHelper.isHotspotActive()) return true
        val status = runSu("cmd wifi status 2>/dev/null; ip addr show 2>/dev/null | grep -E 'ap0|wlan1|swlan0|softap'")
        return status.contains("ap0") || status.contains("wlan1") || status.contains("swlan0") ||
            status.contains("softap", ignoreCase = true) ||
            startOutput.contains("started", ignoreCase = true) ||
            startOutput.contains("success", ignoreCase = true)
    }

    private fun disableHotspotViaRoot() {
        runSu("cmd wifi stop-softap 2>/dev/null; cmd connectivity stop-tethering wifi 2>/dev/null")
    }

    private fun updateStatus(note: String) {
        currentStatusNote = note
        onStatusChanged(note)
    }

    private fun runSu(command: String): String {
        if (!RootShell.hasRoot()) return ""
        return RootShell.exec(command).output
    }

    companion object {
        private const val NO_WIFI_HOTSPOT_DELAY_MS = 15_000L
        private const val ON_WIFI_HOTSPOT_DELAY_MS = 60_000L
        private const val HOTSPOT_IDLE_TIMEOUT_MS = 5 * 60_000L
        private const val HOTSPOT_COOLDOWN_MS = 10 * 60_000L
    }
}
