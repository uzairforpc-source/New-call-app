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
 * 1. Keeps Hotspot ALWAYS ON whenever disconnected from the iPhone (no 5-minute timeout or cooldown).
 * 2. Disables Android's built-in SoftAP auto-shutdown timeout via root settings.
 * 3. Reads real system SoftAP SSID & WPA2 passphrase so the iPhone always auto-joins cleanly.
 * 4. Once connected to the iPhone over a real Wi-Fi network, turns Hotspot OFF cleanly.
 *    If connected over Hotspot, checks periodically for a saved Wi-Fi returning (when not in a call).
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
    private var lastWifiRetryMs = 0L
    private var lastWifiBackCheckMs = 0L
    private var disconnectedSinceMs = 0L
    private var lastObservedSsid: String? = null
    private var softApTimeoutDisabled = false
    @Volatile private var cachedRootSsid: String? = null
    @Volatile private var lastSsidNetworkEpoch: Int = -1
    @Volatile private var lastRootSsidCheckMs: Long = 0L
    @Volatile private var lastCredReadMs: Long = 0L
    @Volatile private var cachedHotspotCreds: Pair<String, String>? = null
    @Volatile private var wakeSignal = AtomicBoolean(false)
    private val networkEpoch = AtomicInteger(0)

    fun onNetworkChanged() {
        networkEpoch.incrementAndGet()
        cachedRootSsid = null
        lastRootSsidCheckMs = 0L
        wakeSignal.set(true)
    }

    /** Called immediately when the iPhone disconnects so Hotspot starts without waiting for a slow poll cycle. */
    fun onActorDisconnected() {
        if (disconnectedSinceMs == 0L) {
            disconnectedSinceMs = System.currentTimeMillis()
        }
        wakeSignal.set(true)
    }

    @Volatile
    var currentStatusNote: String = "Wi-Fi & Hotspot ready"
        private set

    fun isFallbackHotspotActive(): Boolean = hotspotActive.get()

    /**
     * Reads the phone's actual configured SoftAP SSID & WPA2 passphrase via root
     * (Android 11+ WifiConfigStoreSoftAp.xml, legacy softap.conf, or dumpsys wifi),
     * falling back to saved AppPreferences values.
     */
    fun getEffectiveHotspotCredentials(forceRefresh: Boolean = false): Pair<String, String> {
        val now = System.currentTimeMillis()
        val cached = cachedHotspotCreds
        if (!forceRefresh && cached != null && now - lastCredReadMs < 60_000L) {
            return cached
        }
        lastCredReadMs = now
        val savedSsid = prefs.getHotspotSsid()
        val savedPass = prefs.getHotspotPassword()
        val fromSystem = readSystemHotspotCredentials()
        val result = if (fromSystem != null && fromSystem.first.isNotBlank()) {
            if (fromSystem.first != savedSsid || fromSystem.second != savedPass) {
                prefs.setHotspotSsid(fromSystem.first)
                if (fromSystem.second.isNotBlank()) {
                    prefs.setHotspotPassword(fromSystem.second)
                }
            }
            fromSystem
        } else {
            savedSsid to savedPass
        }
        cachedHotspotCreds = result
        return result
    }

    fun start(scope: CoroutineScope) {
        if (monitorJob?.isActive == true) return
        monitorJob = scope.launch(Dispatchers.IO) {
            delay(2_500L)
            disableOsSoftApTimeout()
            val (initSsid, _) = getEffectiveHotspotCredentials(forceRefresh = true)
            val initialHotspot = ActualChecklistHelper.isHotspotActive()
            hotspotActive.set(initialHotspot)
            if (initialHotspot) {
                updateStatus("Hotspot ON ($initSsid)")
            }

            while (isActive) {
                wakeSignal.set(false)
                if (!prefs.isAutoNetworkRecoveryEnabled()) {
                    sleepInterruptibly(8_000L)
                    continue
                }

                if (!softApTimeoutDisabled) {
                    disableOsSoftApTimeout()
                }

                val savedSsids = prefs.getSharedWifiSsids()
                val now = System.currentTimeMillis()
                val osHotspotNow = ActualChecklistHelper.isHotspotActive()
                hotspotActive.set(osHotspotNow)

                // Connected to iPhone — reset disconnect timer, remember Wi-Fi SSID
                if (isActorConnected()) {
                    disconnectedSinceMs = 0L
                    val ssid = readCurrentWifiSsid()
                    if (!ssid.isNullOrBlank()) {
                        lastObservedSsid = ssid
                        val before = prefs.getLastSharedWifiSsid()
                        prefs.rememberSharedWifiSsid(ssid)
                        if (before != ssid) {
                            onLog("Saved Wi-Fi: $ssid")
                        }
                        if (osHotspotNow) {
                            onLog("Connected on Wi-Fi ($ssid) — turning off Hotspot.")
                            disableHotspotViaRoot()
                            hotspotActive.set(false)
                        }
                        updateStatus("Connected on Wi-Fi ($ssid)")
                    } else if (osHotspotNow) {
                        val (hsSsid, _) = getEffectiveHotspotCredentials()
                        if (savedSsids.isNotEmpty() && !isInActiveCall() && now - lastWifiBackCheckMs > 30_000L) {
                            lastWifiBackCheckMs = now
                            val returningWifi = findVisibleSharedWifi(savedSsids)
                            if (returningWifi != null) {
                                onLog("Saved Wi-Fi '$returningWifi' is back — turning off Hotspot and connecting...")
                                updateStatus("Switching back to Wi-Fi ($returningWifi)...")
                                switchFromHotspotToWifi(returningWifi)
                                sleepInterruptibly(6_000L)
                                continue
                            }
                        }
                        updateStatus("Connected via Hotspot ($hsSsid)")
                    } else {
                        updateStatus("Connected")
                    }
                    sleepInterruptibly(8_000L)
                    continue
                }

                // Disconnected from iPhone: keep Hotspot ALWAYS ON (never auto-timeout or cool down)
                if (disconnectedSinceMs == 0L) {
                    disconnectedSinceMs = now
                }

                if (osHotspotNow) {
                    val (hsSsid, _) = getEffectiveHotspotCredentials()
                    // Keep Wi-Fi enabled concurrently when supported so saved Wi-Fi can reconnect automatically
                    if (wifiManager?.isWifiEnabled != true && !isInActiveCall() && now - lastWifiRetryMs > 25_000L) {
                        lastWifiRetryMs = now
                        // Only check for returning saved Wi-Fi if Wi-Fi radio is already on, so single-radio
                        // phones don't kill the active Hotspot while waiting for the iPhone to join.
                    } else if (savedSsids.isNotEmpty() && !isInActiveCall() && now - lastWifiBackCheckMs > 25_000L) {
                        lastWifiBackCheckMs = now
                        val currentSsid = readCurrentWifiSsid()
                        if (!currentSsid.isNullOrBlank() && savedSsids.any { it.equals(currentSsid, ignoreCase = true) }) {
                            updateStatus("Hotspot ON ($hsSsid) · Wi-Fi ready ($currentSsid)")
                        }
                    } else {
                        updateStatus("Hotspot ON ($hsSsid) — waiting for iPhone")
                    }
                    sleepInterruptibly(6_000L)
                    continue
                }

                // Hotspot is currently OFF while disconnected — try keeping Wi-Fi on briefly for quick LAN reconnect,
                // then FORCE Hotspot ON and keep it ON until the iPhone connects.
                val currentSsid = readCurrentWifiSsid()
                if (currentSsid != lastObservedSsid) {
                    lastObservedSsid = currentSsid
                }

                if (currentSsid.isNullOrBlank() && wifiManager?.isWifiEnabled != true) {
                    ensureWifiEnabledViaRoot()
                    sleepInterruptibly(2_000L)
                }

                if (currentSsid.isNullOrBlank() && savedSsids.isNotEmpty() && now - lastWifiRetryMs > 10_000L) {
                    val visible = findVisibleSharedWifi(savedSsids)
                    lastWifiRetryMs = now
                    if (visible != null) {
                        onLog("Found saved Wi-Fi '$visible' — connecting...")
                        forceConnectWifiViaRoot(visible)
                        sleepInterruptibly(4_000L)
                    }
                }

                val disconnectedForMs = now - disconnectedSinceMs
                val afterWifiCheck = readCurrentWifiSsid()
                val waitThresholdMs = if (afterWifiCheck.isNullOrBlank()) {
                    NO_WIFI_HOTSPOT_DELAY_MS
                } else {
                    ON_WIFI_HOTSPOT_DELAY_MS
                }

                if (disconnectedForMs < waitThresholdMs) {
                    val remain = ((waitThresholdMs - disconnectedForMs) / 1000L).coerceAtLeast(1L)
                    val prefix = if (afterWifiCheck.isNullOrBlank()) "No Wi-Fi" else "On Wi-Fi ($afterWifiCheck)"
                    updateStatus("$prefix — turning Hotspot ON in ${remain}s")
                    sleepInterruptibly(2_000L)
                    continue
                }

                // Never disturb Wi-Fi/Hotspot mid-call
                if (isInActiveCall()) {
                    sleepInterruptibly(4_000L)
                    continue
                }

                if (now - lastHotspotSwitchMs > 8_000L && !isActorConnected()) {
                    val (hsSsid, hsPass) = getEffectiveHotspotCredentials()
                    onLog("Disconnected — turning Hotspot ON ($hsSsid) and keeping it ON...")
                    updateStatus("Starting Hotspot ($hsSsid)...")
                    val ok = enableHotspotViaRoot(
                        ssid = hsSsid,
                        password = hsPass,
                        allowWifiFallbackOff = true
                    )
                    val finishedAt = System.currentTimeMillis()
                    lastHotspotSwitchMs = finishedAt
                    if (ok) {
                        hotspotActive.set(true)
                        updateStatus("Hotspot ON ($hsSsid) — waiting for iPhone")
                    } else {
                        updateStatus("Retrying Hotspot ON ($hsSsid)...")
                    }
                }

                sleepInterruptibly(5_000L)
            }
        }
    }

    fun stop() {
        monitorJob?.cancel()
        monitorJob = null
    }

    private suspend fun sleepInterruptibly(totalMs: Long) {
        var elapsed = 0L
        while (elapsed < totalMs && !wakeSignal.get()) {
            val step = minOf(500L, totalMs - elapsed)
            delay(step)
            elapsed += step
        }
    }

    private fun disableOsSoftApTimeout() {
        if (!RootShell.hasRoot()) return
        runSu(
            "settings put global soft_ap_timeout_enabled 0 2>/dev/null || true; " +
                "settings put secure soft_ap_timeout_enabled 0 2>/dev/null || true; " +
                "settings put system soft_ap_timeout_enabled 0 2>/dev/null || true"
        )
        softApTimeoutDisabled = true
    }

    private suspend fun switchFromHotspotToWifi(targetSsid: String) {
        disableHotspotViaRoot()
        hotspotActive.set(false)
        lastHotspotSwitchMs = System.currentTimeMillis()
        delay(1_200L)
        ensureWifiEnabledViaRoot()
        delay(1_800L)
        forceConnectWifiViaRoot(targetSsid)
        lastWifiRetryMs = System.currentTimeMillis()
        disconnectedSinceMs = System.currentTimeMillis()
    }

    fun readCurrentWifiSsid(): String? {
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
        if (lastSsidNetworkEpoch == epoch && (cachedRootSsid != null || nowMs - lastRootSsidCheckMs < 20_000L)) {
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

    private fun readSystemHotspotCredentials(): Pair<String, String>? {
        if (!RootShell.hasRoot()) return null
        return runCatching {
            val xml = runSu(
                "cat /data/misc/apexdata/com.android.wifi/WifiConfigStoreSoftAp.xml 2>/dev/null || " +
                    "cat /data/misc/wifi/WifiConfigStoreSoftAp.xml 2>/dev/null || true"
            )
            if (xml.isNotBlank()) {
                val ssid = Regex("""<string\s+name="SSID">([^<]+)</string>""")
                    .find(xml)?.groupValues?.getOrNull(1)?.trim()
                val pass = Regex("""<string\s+name="(?:Passphrase|PreSharedKey)">([^<]*)</string>""")
                    .find(xml)?.groupValues?.getOrNull(1)?.trim().orEmpty()
                if (!ssid.isNullOrBlank()) {
                    return@runCatching decodeXmlEntities(ssid) to decodeXmlEntities(pass)
                }
            }
            val dump = runSu("dumpsys wifi 2>/dev/null | grep -A 12 -E 'mSoftApConfig|SoftApConfiguration' | head -n 20")
            if (dump.isNotBlank()) {
                val ssid = Regex("""(?:mSsid|SSID)\s*[=:]\s*"?([^",\n\r}]+)"?""")
                    .find(dump)?.groupValues?.getOrNull(1)?.trim()
                val pass = Regex("""(?:mPassphrase|Passphrase|mPreSharedKey)\s*[=:]\s*"?([^",\n\r}]+)"?""")
                    .find(dump)?.groupValues?.getOrNull(1)?.trim().orEmpty()
                if (!ssid.isNullOrBlank() && !ssid.equals("null", ignoreCase = true)) {
                    val cleanPass = if (pass.equals("null", ignoreCase = true)) "" else pass
                    return@runCatching ssid to cleanPass
                }
            }
            null
        }.getOrNull()
    }

    private fun decodeXmlEntities(raw: String): String {
        return raw
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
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
        disableOsSoftApTimeout()
        val safeSsid = ssid.replace("'", "'\"'\"'")
        val safePass = password.replace("'", "'\"'\"'")

        // 1. Prefer starting the system's own configured tethered hotspot (preserves user SSID/pass + NAT)
        val cmdTether = "cmd connectivity start-tethering wifi 2>/dev/null"
        var out = runSu(cmdTether)
        Thread.sleep(1_400L)
        if (verifyHotspotUp(out)) {
            return true
        }

        // 2. Fallback: explicit SoftAP with configured credentials (or open if pass < 8 chars)
        val cmdSoftAp = if (password.length >= 8) {
            "cmd wifi start-softap '$safeSsid' wpa2 '$safePass' 2>/dev/null"
        } else {
            "cmd wifi start-softap '$safeSsid' open 2>/dev/null"
        }
        out = runSu(cmdSoftAp)
        Thread.sleep(1_500L)
        if (verifyHotspotUp(out)) {
            return true
        }

        // 3. Fallback: root app_process bridge calling ConnectivityManager.startTethering directly
        if (TrrnRootBridgeClient.setHotspot(context, true)) {
            Thread.sleep(1_500L)
            if (verifyHotspotUp("")) {
                return true
            }
        }

        // 4. Devices without STA+AP concurrency reject SoftAP while Wi-Fi STA is active.
        if (allowWifiFallbackOff && !isActorConnected() && !isInActiveCall()) {
            onLog("Retrying Hotspot after briefly pausing Wi-Fi...")
            runSu("cmd wifi set-wifi-enabled disabled 2>/dev/null || svc wifi disable 2>/dev/null")
            Thread.sleep(900L)
            out = runSu("$cmdTether || $cmdSoftAp")
            Thread.sleep(1_800L)
            if (verifyHotspotUp(out)) {
                return true
            }
            if (TrrnRootBridgeClient.setHotspot(context, true)) {
                Thread.sleep(1_600L)
                if (verifyHotspotUp("")) {
                    return true
                }
            }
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
        runSu("cmd connectivity stop-tethering wifi 2>/dev/null; cmd wifi stop-softap 2>/dev/null")
        TrrnRootBridgeClient.setHotspot(context, false)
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
        private const val NO_WIFI_HOTSPOT_DELAY_MS = 5_000L
        private const val ON_WIFI_HOTSPOT_DELAY_MS = 12_000L
    }
}
