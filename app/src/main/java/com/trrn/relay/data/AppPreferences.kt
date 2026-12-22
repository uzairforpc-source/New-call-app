package com.trrn.relay.data

import android.content.Context
import com.trrn.relay.protocol.AppRole
import com.trrn.relay.protocol.CallState
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.security.SecureRandom
import java.util.UUID

@Serializable
data class RecentCallRecord(
    val id: String,
    val number: String,
    val state: String,
    val durationSec: Int,
    val timestampMs: Long
)

enum class SpeakerLeakTestMode(
    val id: Int,
    val title: String,
    val subtitle: String
) {
    DEFAULT(
        0,
        "Default (No Test Fix)",
        "Uses the standard muting method as your baseline."
    ),
    TEST_1_FORCE_VOLUME_ZERO(
        1,
        "Test 1: Force Modem & Call Volume Zero",
        "Forces call, earpiece, and speaker volumes to true 0 on every call change."
    ),
    TEST_2_EXPANDED_MTK_MIXER(
        2,
        "Test 2: Expanded MediaTek / SmartPA Mute",
        "Reads spaced dB/Db/enum formats and extra MT6789/MT6366/JBL amp switches."
    ),
    TEST_3_LOCK_FREE_REMUTE(
        3,
        "Test 3: Instant Lock-Free Re-Mute",
        "Never skips mute commands during pickup and re-applies switches twice as fast."
    ),
    TEST_4_VENDOR_AUTO_DETECT(
        4,
        "Test 4: Vendor File Auto-Detect",
        "Reads your phone's /vendor/etc audio files (read-only) to find exact speaker switches."
    );

    companion object {
        fun fromId(id: Int): SpeakerLeakTestMode = entries.firstOrNull { it.id == id } ?: DEFAULT
    }
}

class AppPreferences(context: Context) {
    private val prefs = context.getSharedPreferences("trrn_relay_prefs", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    fun getSelectedRole(): AppRole? {
        val raw = prefs.getString(KEY_ROLE, null) ?: return null
        return runCatching { AppRole.valueOf(raw) }.getOrNull()
    }

    fun setSelectedRole(role: AppRole?) {
        if (role == null) {
            prefs.edit().remove(KEY_ROLE).apply()
        } else {
            prefs.edit().putString(KEY_ROLE, role.name).apply()
        }
    }

    fun getDeviceId(): String {
        val existing = prefs.getString(KEY_DEVICE_ID, null)
        if (!existing.isNullOrBlank()) return existing
        val created = "phone-${UUID.randomUUID().toString().take(8)}"
        prefs.edit().putString(KEY_DEVICE_ID, created).apply()
        return created
    }

    fun getGatewayAuthToken(): String {
        val existing = prefs.getString(KEY_GW_TOKEN, null)
        if (!existing.isNullOrBlank()) return existing
        val created = "bind_${UUID.randomUUID().toString().replace("-", "").take(20)}"
        prefs.edit().putString(KEY_GW_TOKEN, created).apply()
        return created
    }

    fun getGatewayPasscode(): String {
        val existing = prefs.getString(KEY_GW_PASSCODE, null)
        if (!existing.isNullOrBlank()) return existing
        return rotateGatewayPasscode()
    }

    fun rotateGatewayPasscode(): String {
        val code = String.format("%06d", SecureRandom().nextInt(1_000_000))
        prefs.edit().putString(KEY_GW_PASSCODE, code).apply()
        return code
    }

    fun resetGatewayBinding(): Pair<String, String> {
        val newToken = "bind_${UUID.randomUUID().toString().replace("-", "").take(20)}"
        val newCode = String.format("%06d", SecureRandom().nextInt(1_000_000))
        prefs.edit()
            .putString(KEY_GW_TOKEN, newToken)
            .putString(KEY_GW_PASSCODE, newCode)
            .putBoolean(KEY_GW_HAS_BOUND, false)
            .apply()
        return newToken to newCode
    }

    fun isGatewayBound(): Boolean = prefs.getBoolean(KEY_GW_HAS_BOUND, false)

    fun setGatewayBound(bound: Boolean) {
        prefs.edit().putBoolean(KEY_GW_HAS_BOUND, bound).apply()
    }

    // Built-in silent SIM bridge defaults (Infinix Note 30 4G / Android 14):
    // always keep this phone's speaker & mic off and avoid legacy OS mic mute so iPhone voice stays clear.
    fun isMuteActualHardwareDuringCall(): Boolean = true

    fun setMuteActualHardwareDuringCall(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_MUTE_ACTUAL_HARDWARE, true).apply()
    }

    fun isVirtualHeadphoneEnabled(): Boolean = true

    fun setVirtualHeadphoneEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_VIRTUAL_HEADPHONE, true).apply()
    }

    fun isMuteAndroidMicDuringRelay(): Boolean = false

    fun setMuteAndroidMicDuringRelay(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_MUTE_ANDROID_MIC_RELAY, false).apply()
    }

    fun getSpeakerLeakTestMode(): SpeakerLeakTestMode =
        SpeakerLeakTestMode.fromId(prefs.getInt(KEY_SPEAKER_LEAK_TEST_MODE, 0))

    fun setSpeakerLeakTestMode(mode: SpeakerLeakTestMode) {
        prefs.edit().putInt(KEY_SPEAKER_LEAK_TEST_MODE, mode.id).apply()
    }

    fun isAutoNetworkRecoveryEnabled(): Boolean =
        prefs.getBoolean(KEY_AUTO_NETWORK_RECOVERY, true)

    fun setAutoNetworkRecoveryEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_NETWORK_RECOVERY, enabled).apply()
    }

    fun getSharedWifiSsids(): List<String> {
        val raw = prefs.getString(KEY_SHARED_WIFI_SSIDS, null) ?: return emptyList()
        return runCatching { json.decodeFromString<List<String>>(raw) }.getOrDefault(emptyList())
    }

    fun getLastSharedWifiSsid(): String? = getSharedWifiSsids().firstOrNull()

    fun rememberSharedWifiSsid(rawSsid: String) {
        val clean = rawSsid.trim().removeSurrounding("\"").trim()
        if (clean.isBlank() || clean.equals("<unknown ssid>", ignoreCase = true) || clean.equals("0x", ignoreCase = true)) {
            return
        }
        val updated = (listOf(clean) + getSharedWifiSsids().filterNot { it.equals(clean, ignoreCase = true) }).take(12)
        prefs.edit().putString(KEY_SHARED_WIFI_SSIDS, json.encodeToString(updated)).apply()
    }

    fun getHotspotSsid(): String =
        prefs.getString(KEY_HOTSPOT_SSID, "SimpleCall-Hotspot").orEmpty().ifBlank { "SimpleCall-Hotspot" }

    fun setHotspotSsid(ssid: String) {
        prefs.edit().putString(KEY_HOTSPOT_SSID, ssid.trim().ifBlank { "SimpleCall-Hotspot" }).apply()
    }

    fun getHotspotPassword(): String =
        prefs.getString(KEY_HOTSPOT_PASS, "").orEmpty()

    fun setHotspotPassword(password: String) {
        prefs.edit().putString(KEY_HOTSPOT_PASS, password.trim()).apply()
    }

    fun isActorBound(): Boolean = !getSavedTerminalToken().isNullOrBlank()

    fun getSavedGatewayIp(): String? = prefs.getString(KEY_SAVED_GW_IP, null)
    fun getSavedGatewayPort(): Int = prefs.getInt(KEY_SAVED_GW_PORT, 47800)
    fun getSavedTerminalToken(): String? = prefs.getString(KEY_SAVED_TERMINAL_TOKEN, null)

    fun saveBoundActualPhone(ip: String, port: Int, bindToken: String) {
        prefs.edit()
            .putString(KEY_SAVED_GW_IP, ip)
            .putInt(KEY_SAVED_GW_PORT, port)
            .putString(KEY_SAVED_TERMINAL_TOKEN, bindToken)
            .apply()
    }

    fun clearSavedGateway() {
        prefs.edit()
            .remove(KEY_SAVED_GW_IP)
            .remove(KEY_SAVED_GW_PORT)
            .remove(KEY_SAVED_TERMINAL_TOKEN)
            .apply()
    }

    fun getRecents(): List<RecentCallRecord> {
        val raw = prefs.getString(KEY_RECENTS, null) ?: return emptyList()
        return runCatching { json.decodeFromString<List<RecentCallRecord>>(raw) }.getOrDefault(emptyList())
    }

    fun addRecent(number: String, state: CallState, durationSec: Int) {
        val updated = listOf(
            RecentCallRecord(
                id = UUID.randomUUID().toString().take(8),
                number = number,
                state = state.name,
                durationSec = durationSec,
                timestampMs = System.currentTimeMillis()
            )
        ) + getRecents().take(49)
        prefs.edit().putString(KEY_RECENTS, json.encodeToString(updated)).apply()
    }

    fun getRealDialerPackage(): String? = prefs.getString(KEY_REAL_DIALER_PKG, null)?.takeIf { it.isNotBlank() }

    fun setRealDialerPackage(pkg: String?) {
        if (pkg.isNullOrBlank()) {
            prefs.edit().remove(KEY_REAL_DIALER_PKG).apply()
        } else {
            prefs.edit().putString(KEY_REAL_DIALER_PKG, pkg.trim()).apply()
        }
    }

    fun getBlockedNumbers(): List<String> {
        val raw = prefs.getString(KEY_BLOCKED_NUMBERS, null) ?: return emptyList()
        return runCatching { json.decodeFromString<List<String>>(raw) }.getOrDefault(emptyList())
    }

    fun addBlockedNumber(raw: String): List<String> {
        val clean = raw.trim()
        if (clean.isEmpty()) return getBlockedNumbers()
        val key = normalizeMatchKey(clean)
        val current = getBlockedNumbers().filterNot { normalizeMatchKey(it) == key }
        val updated = (listOf(clean) + current).take(200)
        prefs.edit().putString(KEY_BLOCKED_NUMBERS, json.encodeToString(updated)).apply()
        return updated
    }

    fun removeBlockedNumber(raw: String): List<String> {
        val key = normalizeMatchKey(raw)
        val updated = getBlockedNumbers().filterNot { normalizeMatchKey(it) == key }
        prefs.edit().putString(KEY_BLOCKED_NUMBERS, json.encodeToString(updated)).apply()
        return updated
    }

    fun isNumberBlocked(raw: String): Boolean {
        val key = normalizeMatchKey(raw)
        if (key.isEmpty()) return false
        return getBlockedNumbers().any { normalizeMatchKey(it) == key }
    }

    private fun normalizeMatchKey(raw: String): String {
        val digits = raw.filter { it.isDigit() }
        return if (digits.length >= 7) digits.takeLast(10) else raw.trim().lowercase()
    }

    fun isAutoRecordCallsEnabled(): Boolean = prefs.getBoolean(KEY_AUTO_RECORD_CALLS, false)

    fun setAutoRecordCallsEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_RECORD_CALLS, enabled).apply()
    }

    companion object {
        private const val KEY_ROLE = "selected_role"
        private const val KEY_DEVICE_ID = "device_id"
        private const val KEY_GW_TOKEN = "gateway_auth_token"
        private const val KEY_GW_PASSCODE = "gateway_passcode"
        private const val KEY_GW_HAS_BOUND = "gateway_has_bound"
        private const val KEY_MUTE_ACTUAL_HARDWARE = "mute_actual_hardware_during_call"
        private const val KEY_VIRTUAL_HEADPHONE = "virtual_headphone_during_call"
        private const val KEY_MUTE_ANDROID_MIC_RELAY = "mute_android_mic_during_relay"
        private const val KEY_AUTO_NETWORK_RECOVERY = "auto_network_recovery"
        private const val KEY_SHARED_WIFI_SSIDS = "shared_wifi_ssids"
        private const val KEY_HOTSPOT_SSID = "fallback_hotspot_ssid"
        private const val KEY_HOTSPOT_PASS = "fallback_hotspot_pass"
        private const val KEY_REAL_DIALER_PKG = "real_dialer_package"
        private const val KEY_SAVED_GW_IP = "saved_gateway_ip"
        private const val KEY_SAVED_GW_PORT = "saved_gateway_port"
        private const val KEY_SAVED_TERMINAL_TOKEN = "saved_terminal_token"
        private const val KEY_RECENTS = "call_recents"
        private const val KEY_BLOCKED_NUMBERS = "blocked_numbers"
        private const val KEY_AUTO_RECORD_CALLS = "auto_record_calls"
        private const val KEY_SPEAKER_LEAK_TEST_MODE = "speaker_leak_test_mode"
    }
}
