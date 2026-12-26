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
    private val isConnectedViaHotspot: () -> Boolean = { false },
    private val isInActiveCall: () -> Boolean = { false },
    private val onStatusChanged: (String) -> Unit,
    private val onLog: (String) -> Unit
) {
    private val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    private var monitorJob: Job? = null
    private val hotspotActive = AtomicBoolean(false)
    private val wasConnectedOnHotspot = AtomicBoolean(false)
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
    private val wakeSignal = AtomicBoolean(false)
    private val networkEpoch = AtomicInteger(0)
    private val triedSsidsForCycle = LinkedHashSet<String>()
    private var lastAltWifiAttemptMs = 0L

    fun onNetworkChanged() {
        networkEpoch.incrementAndGet()
        cachedRootSsid = null
        lastRootSsidCheckMs = 0L
        wakeSignal.set(true)
    }

    /** Called immediately when the iPhone disconnects so multi-Wi-Fi probe or Hotspot starts instantly. */
    fun onActorDisconnected() {
        val now = System.currentTimeMillis()
        disconnectedSinceMs = now
        triedSsidsForCycle.clear()
        lastAltWifiAttemptMs = 0L
        // Reset switch cooldown on a fresh disconnect so recovery flips immediately.
        lastHotspotSwitchMs = 0L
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
            delay(800L)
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

                // Connected to iPhone — enforce exclusive radio:
                // • Connected over Hotspot -> turn Wi-Fi OFF immediately.
                // • Connected over Wi-Fi    -> turn Hotspot OFF immediately.
                if (isActorConnected()) {
                    disconnectedSinceMs = 0L
                    if (triedSsidsForCycle.isNotEmpty()) triedSsidsForCycle.clear()
                    val ssid = readCurrentWifiSsid()
                    val viaHotspot = isConnectedViaHotspot() || (osHotspotNow && ssid.isNullOrBlank())
                    if (viaHotspot) {
                        wasConnectedOnHotspot.set(true)
                        val (hsSsid, _) = getEffectiveHotspotCredentials()
                        if (wifiManager?.isWifiEnabled == true) {
                            onLog("Connected via Hotspot ($hsSsid) — turning Wi-Fi OFF.")
                            disableWifiViaRoot()
                        }
                        updateStatus("Connected via Hotspot ($hsSsid) · Wi-Fi OFF")
                        sleepInterruptibly(6_000L)
                        continue
                    }

                    wasConnectedOnHotspot.set(false)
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
                    } else {
                        updateStatus("Connected")
                    }
                    sleepInterruptibly(6_000L)
                    continue
                }

                // Disconnected from iPhone:
                // If we just dropped from Hotspot, re-open Wi-Fi immediately and search for saved shared Wi-Fi.
                if (disconnectedSinceMs == 0L) {
                    disconnectedSinceMs = now
                }

                if (wasConnectedOnHotspot.compareAndSet(true, false) && !isInActiveCall()) {
                    onLog("Disconnected from Hotspot — re-opening Wi-Fi to search saved shared Wi-Fi...")
                    updateStatus("Re-opening Wi-Fi to search...")
                    ensureWifiEnabledViaRoot()
                    lastWifiRetryMs = now
                    lastWifiBackCheckMs = now
                    sleepInterruptibly(1_200L)
                    if (isActorConnected()) continue
                    if (savedSsids.isNotEmpty() && !isInActiveCall()) {
                        val returningWifi = findVisibleSharedWifi(savedSsids)
                        if (returningWifi != null) {
                            onLog("Found saved Wi-Fi '$returningWifi' — switching from Hotspot to Wi-Fi...")
                            updateStatus("Switching back to Wi-Fi ($returningWifi)...")
                            switchFromHotspotToWifi(returningWifi)
                            sleepInterruptibly(4_000L)
                            continue
                        }
                    }
                }

                if (osHotspotNow) {
                    val (hsSsid, _) = getEffectiveHotspotCredentials()
                    if (wifiManager?.isWifiEnabled != true && !isInActiveCall() && now - lastWifiRetryMs > 15_000L) {
                        lastWifiRetryMs = now
                        onLog("Hotspot disconnected — ensuring Wi-Fi is ON to watch for saved Wi-Fi.")
                        ensureWifiEnabledViaRoot()
                        sleepInterruptibly(1_000L)
                    } else if (savedSsids.isNotEmpty() && !isInActiveCall() && now - lastWifiBackCheckMs > 20_000L) {
                        lastWifiBackCheckMs = now
                        val currentWifi = readCurrentWifiSsid()
                        if (!currentWifi.isNullOrBlank() && savedSsids.any { it.equals(currentWifi, ignoreCase = true) }) {
                            updateStatus("Hotspot ON ($hsSsid) · Wi-Fi ready ($currentWifi)")
                        } else {
                            val returningWifi = findVisibleSharedWifi(savedSsids)
                            if (returningWifi != null) {
                                onLog("Saved Wi-Fi '$returningWifi' is back — turning off Hotspot and connecting...")
                                updateStatus("Switching back to Wi-Fi ($returningWifi)...")
                                switchFromHotspotToWifi(returningWifi)
                                sleepInterruptibly(4_000L)
                                continue
                            } else {
                                updateStatus("Hotspot ON ($hsSsid) — waiting for iPhone")
                            }
                        }
                    } else {
                        updateStatus("Hotspot ON ($hsSsid) — waiting for iPhone")
                    }
                    sleepInterruptibly(5_000L)
                    continue
                }

                // Hotspot is currently OFF while disconnected:
                // 1) Give current Wi-Fi a quick probe window
                // 2) Try any OTHER saved shared Wi-Fi networks in range (once each per disconnect cycle)
                // 3) If still not found on any available shared Wi-Fi, turn Hotspot ON IMMEDIATELY — even if connected to a Wi-Fi!
                val currentSsid = readCurrentWifiSsid()
                if (currentSsid != lastObservedSsid) {
                    lastObservedSsid = currentSsid
                }

                // Never disturb Wi-Fi/Hotspot mid-call
                if (isInActiveCall()) {
                    sleepInterruptibly(3_000L)
                    continue
                }

                if (!currentSsid.isNullOrBlank()) {
                    triedSsidsForCycle.add(currentSsid.lowercase())
                }

                val disconnectedForMs = now - disconnectedSinceMs
                val waitThresholdMs = if (currentSsid.isNullOrBlank()) {
                    NO_WIFI_HOTSPOT_DELAY_MS
                } else {
                    ON_WIFI_HOTSPOT_DELAY_MS
                }

                // Let current Wi-Fi try reconnecting briefly before cycling networks or enabling Hotspot
                if (disconnectedForMs < waitThresholdMs) {
                    sleepInterruptibly(500L)
                    continue
                }

                // Check if another saved shared Wi-Fi is visible and hasn't been tried in this disconnect cycle
                if (savedSsids.size > 1 && now - lastAltWifiAttemptMs > ALT_WIFI_PROBE_MS) {
                    val untried = savedSsids.filter { it.lowercase() !in triedSsidsForCycle }
                    if (untried.isNotEmpty()) {
                        val altWifi = findVisibleSharedWifi(untried)
                        if (altWifi != null) {
                            triedSsidsForCycle.add(altWifi.lowercase())
                            lastAltWifiAttemptMs = now
                            onLog("iPhone not found on ${currentSsid ?: "current Wi-Fi"} — trying other saved Wi-Fi '$altWifi'...")
                            updateStatus("Trying saved Wi-Fi ($altWifi)...")
                            ensureWifiEnabledViaRoot()
                            forceConnectWifiViaRoot(altWifi)
                            sleepInterruptibly(ALT_WIFI_PROBE_MS)
                            continue
                        } else {
                            // No other saved shared Wi-Fi visible right now — don't waste time, open Hotspot immediately
                            untried.forEach { triedSsidsForCycle.add(it.lowercase()) }
                        }
                    }
                } else if (savedSsids.size > 1 && lastAltWifiAttemptMs > 0L && now - lastAltWifiAttemptMs <= ALT_WIFI_PROBE_MS) {
                    sleepInterruptibly(500L)
                    continue
                }

                if (now - lastHotspotSwitchMs > HOTSPOT_RETRY_COOLDOWN_MS && !isActorConnected()) {
                    val (hsSsid, hsPass) = getEffectiveHotspotCredentials()
                    val reasonNote = if (!currentSsid.isNullOrBlank()) "iPhone not found on $currentSsid" else "No shared Wi-Fi"
                    onLog("$reasonNote — turning Hotspot ON ($hsSsid) immediately (no 5-min timeout)...")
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
                        updateStatus("Hotspot ON ($hsSsid) — always on until same Wi-Fi")
                    } else {
                        updateStatus("Retrying Hotspot ON ($hsSsid)...")
                    }
                }

                sleepInterruptibly(2_000L)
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
                "settings put system soft_ap_timeout_enabled 0 2>/dev/null || true; " +
                "settings put global wifi_ap_timeout_setting 0 2>/dev/null || true; " +
                "settings put secure wifi_ap_timeout_setting 0 2>/dev/null || true; " +
                "settings put global wifi_hotspot_auto_turn_off 0 2>/dev/null || true; " +
                "settings put secure wifi_hotspot_auto_turn_off 0 2>/dev/null || true; " +
                "settings put global softap_auto_shutdown 0 2>/dev/null || true; " +
                "settings put secure softap_auto_shutdown 0 2>/dev/null || true; " +
                "settings put global tether_auto_shutdown 0 2>/dev/null || true; " +
                "settings put global wifi_softap_timeout 0 2>/dev/null || true; " +
                "for f in /data/misc/apexdata/com.android.wifi/WifiConfigStoreSoftAp.xml /data/misc/wifi/WifiConfigStoreSoftAp.xml; do " +
                "  if [ -f \"\$f\" ]; then " +
                "    sed -i 's/name=\"AutoShutdownEnabled\" value=\"true\"/name=\"AutoShutdownEnabled\" value=\"false\"/g' \"\$f\" 2>/dev/null || true; " +
                "  fi; " +
                "done"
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

    private fun disableWifiViaRoot() {
        cachedRootSsid = null
        lastObservedSsid = null
        runSu("cmd wifi set-wifi-enabled disabled 2>/dev/null || svc wifi disable 2>/dev/null")
    }

    private fun disableWifiViaRoot() {
        cachedRootSsid = null
        lastObservedSsid = null
        runSu("cmd wifi set-wifi-enabled disabled 2>/dev/null || svc wifi disable 2>/dev/null")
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
        if (waitForHotspotUp(out, timeoutMs = 1_800L)) {
            return true
        }

        // 2. Fallback: explicit SoftAP with configured credentials (or open if pass < 8 chars)
        val cmdSoftAp = if (password.length >= 8) {
            "cmd wifi start-softap '$safeSsid' wpa2 '$safePass' 2>/dev/null"
        } else {
            "cmd wifi start-softap '$safeSsid' open 2>/dev/null"
        }
        out = runSu(cmdSoftAp)
        if (waitForHotspotUp(out, timeoutMs = 1_800L)) {
            return true
        }

        // 3. Fallback: root app_process bridge calling ConnectivityManager.startTethering directly
        if (TrrnRootBridgeClient.setHotspot(context, true)) {
            if (waitForHotspotUp("", timeoutMs = 1_800L)) {
                return true
            }
        }

        // 4. Devices without STA+AP concurrency reject SoftAP while Wi-Fi STA is active.
        if (allowWifiFallbackOff && !isActorConnected() && !isInActiveCall()) {
            onLog("Retrying Hotspot after briefly pausing Wi-Fi...")
            runSu("cmd wifi set-wifi-enabled disabled 2>/dev/null || svc wifi disable 2>/dev/null")
            Thread.sleep(600L)
            out = runSu("$cmdTether || $cmdSoftAp")
            if (waitForHotspotUp(out, timeoutMs = 2_100L)) {
                return true
            }
            if (TrrnRootBridgeClient.setHotspot(context, true)) {
                if (waitForHotspotUp("", timeoutMs = 2_100L)) {
                    return true
                }
            }
            ensureWifiEnabledViaRoot()
        }
        return false
    }

    private fun waitForHotspotUp(startOutput: String, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            if (verifyHotspotUp(startOutput)) return true
            if (System.currentTimeMillis() >= deadline) return false
            Thread.sleep(300L)
        }
    }

    private fun verifyHotspotUp(startOutput: String): Boolean {
        if (ActualChecklistHelper.isHotspotActive()) return true
        val status = runSu(
            "ip addr show 2>/dev/null | grep -E 'ap[0-9]|wlan1|swlan[0-9]|softap'; " +
                "dumpsys tethering 2>/dev/null | grep -m 3 -E 'Active|tethered|ap0|wlan1|swlan0' || true; " +
                "dumpsys wifi 2>/dev/null | grep -m 2 -E 'mSoftApState|curState=Started' || true"
        )
        return Regex("""\b(ap\d+|wlan1|swlan\d+|softap)\b""", RegexOption.IGNORE_CASE).containsMatchIn(status) ||
            status.contains("curState=Started", ignoreCase = true) ||
            status.contains("TETHERING_STATE_TETHERED", ignoreCase = true) ||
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
        private const val NO_WIFI_HOTSPOT_DELAY_MS = 0L
        private const val ON_WIFI_HOTSPOT_DELAY_MS = 1_500L
        private const val ALT_WIFI_PROBE_MS = 4_000L
        private const val HOTSPOT_RETRY_COOLDOWN_MS = 2_000L
    }
}
