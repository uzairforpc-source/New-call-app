package com.trrn.relay.gateway

import android.Manifest
import android.app.role.RoleManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import java.io.File
import java.net.NetworkInterface

data class SetupCheckItem(
    val id: String,
    val title: String,
    val ok: Boolean,
    val fixHint: String,
    val actionLabel: String?
)

object ActualChecklistHelper {
    fun runChecks(context: Context, forceRootRecheck: Boolean = false): List<SetupCheckItem> {
        val rootOk = hasRootAccess(forceRecheck = forceRootRecheck)
        val moduleOk = hasHelperPermissions(context)
        val simOk = hasActiveSim(context)
        val permsOk = hasRuntimePermissions(context)
        val wifiPermOk = hasWifiAndLocationPermissions(context)
        val wifiOrHotspotOn = isWifiEnabled(context) || isHotspotActive()
        val wifiOk = wifiPermOk && wifiOrHotspotOn
        val bgOk = isBackgroundAlwaysAllowed(context)
        val dialerIsRelay = isDefaultDialer(context)
        val iPhoneConnected = TelecomStateRegistry.isActorConnected
        val dialerOk = rootOk || dialerIsRelay || !iPhoneConnected

        return listOf(
            SetupCheckItem(
                id = "root",
                title = "Root Access",
                ok = rootOk,
                fixHint = if (rootOk) "Root access is active (auto Wi-Fi/Hotspot & auto Default Phone switching enabled)." else "Open your root manager (Magisk) and allow Root access for Simple Call.",
                actionLabel = if (rootOk) null else "Request Root"
            ),
            SetupCheckItem(
                id = "module",
                title = "Call Audio Helper Module",
                ok = moduleOk,
                fixHint = if (moduleOk) {
                    "System call helper is active."
                } else if (rootOk) {
                    "Helper module missing or phone needs a reboot after installing."
                } else {
                    "Grant Root access first, then install the Helper module."
                },
                actionLabel = if (moduleOk) null else if (rootOk) "Install Helper" else "Recheck"
            ),
            SetupCheckItem(
                id = "dialer",
                title = "Auto Default Phone Switching",
                ok = dialerOk,
                fixHint = when {
                    dialerIsRelay && iPhoneConnected -> "Simple Call is default while iPhone is connected (restores your real Phone app on disconnect)."
                    !dialerIsRelay && rootOk -> "Your real Phone app is active right now — automatically switches to Simple Call when iPhone connects."
                    dialerIsRelay && !iPhoneConnected -> "Waiting to restore your real Phone app as default."
                    else -> "Grant Root so Simple Call can switch Default Phone automatically on connect/disconnect."
                },
                actionLabel = if (dialerOk) null else "Set Silent Dialer"
            ),
            SetupCheckItem(
                id = "sim",
                title = "SIM Card & Mobile Signal",
                ok = simOk,
                fixHint = if (simOk) "SIM card is ready to place calls." else "Insert an active SIM card and make sure mobile signal is on.",
                actionLabel = if (simOk) null else "Recheck"
            ),
            SetupCheckItem(
                id = "permissions",
                title = "Phone, SMS, Contacts & Mic Permissions",
                ok = permsOk,
                fixHint = if (permsOk) {
                    "All phone, SMS, contacts, call log, notification, and mic permissions granted."
                } else {
                    "Missing: ${missingRuntimePermissions(context).joinToString(", ") { shortPermName(it) }}."
                },
                actionLabel = if (permsOk) null else "Allow Permissions"
            ),
            SetupCheckItem(
                id = "wifi",
                title = "Wi-Fi, Location & Hotspot",
                ok = wifiOk,
                fixHint = when {
                    !wifiPermOk -> "Allow Location / Nearby Wi-Fi so the app reads Wi-Fi names without extra root calls."
                    !wifiOrHotspotOn -> "Wi-Fi and Hotspot are both off — turn on Wi-Fi or Hotspot so phones connect."
                    isWifiEnabled(context) -> "Wi-Fi is on and location permissions are ready."
                    else -> "Hotspot is active and ready for your Actor iPhone."
                },
                actionLabel = when {
                    !wifiPermOk -> "Allow Wi-Fi"
                    !wifiOrHotspotOn -> "Turn On Wi-Fi"
                    else -> null
                }
            ),
            SetupCheckItem(
                id = "background",
                title = "Always Run in Background",
                ok = bgOk,
                fixHint = if (bgOk) "Background battery limit is turned off." else "Disable battery saving so calls never drop when screen is off.",
                actionLabel = if (bgOk) null else "Fix Background"
            )
        )
    }

    fun hasRootAccess(forceRecheck: Boolean = false): Boolean {
        return RootShell.hasRoot(forceRecheck = forceRecheck)
    }

    fun hasHelperPermissions(context: Context): Boolean {
        val cap = ContextCompat.checkSelfPermission(
            context,
            "android.permission.CAPTURE_AUDIO_OUTPUT"
        ) == PackageManager.PERMISSION_GRANTED
        val mod = ContextCompat.checkSelfPermission(
            context,
            "android.permission.MODIFY_AUDIO_ROUTING"
        ) == PackageManager.PERMISSION_GRANTED
        return cap && mod
    }

    fun hasActiveSim(context: Context): Boolean {
        val tm = context.getSystemService(TelephonyManager::class.java) ?: return false
        return tm.simState == TelephonyManager.SIM_STATE_READY
    }

    fun requiredRuntimePermissions(): List<String> {
        val required = mutableListOf(
            Manifest.permission.READ_PHONE_STATE,
            Manifest.permission.CALL_PHONE,
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.RECEIVE_SMS,
            Manifest.permission.READ_SMS,
            Manifest.permission.SEND_SMS,
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.READ_CALL_LOG
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            required.add(Manifest.permission.ANSWER_PHONE_CALLS)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            required.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        return required
    }

    fun missingRuntimePermissions(context: Context): List<String> {
        return requiredRuntimePermissions().filter {
            ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
        }
    }

    fun hasRuntimePermissions(context: Context): Boolean {
        return missingRuntimePermissions(context).isEmpty()
    }

    fun requiredWifiAndLocationPermissions(): List<String> {
        val perms = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.NEARBY_WIFI_DEVICES)
        }
        return perms
    }

    fun hasWifiAndLocationPermissions(context: Context): Boolean {
        return requiredWifiAndLocationPermissions().all {
            ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    fun isWifiEnabled(context: Context): Boolean {
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        return runCatching { wifi?.isWifiEnabled == true }.getOrDefault(false)
    }

    fun isHotspotActive(): Boolean {
        return runCatching {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().any { nif ->
                if (nif.isLoopback || !nif.isUp) return@any false
                val name = nif.name.lowercase()
                (name.startsWith("ap") || name.startsWith("swlan") || name.startsWith("softap") || name == "wlan1") &&
                    nif.inetAddresses.toList().any { !it.isLoopbackAddress }
            }
        }.getOrDefault(false)
    }

    fun enableWifiViaRootOrSettings(context: Context): Pair<Boolean, String> {
        if (RootShell.hasRoot()) {
            RootShell.exec("svc wifi enable 2>/dev/null || cmd wifi set-wifi-enabled enabled 2>/dev/null")
            Thread.sleep(900L)
            if (isWifiEnabled(context)) {
                return true to "Wi-Fi turned on."
            }
        }
        runCatching {
            val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                Intent(Settings.Panel.ACTION_WIFI)
            } else {
                Intent(Settings.ACTION_WIFI_SETTINGS)
            }.apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
        return isWifiEnabled(context) to "Turn on Wi-Fi so both phones can reconnect."
    }

    fun grantAllRuntimePermissionsViaRoot(context: Context) {
        if (!RootShell.hasRoot()) return
        val pkg = context.packageName
        val allPerms = (requiredRuntimePermissions() + requiredWifiAndLocationPermissions()).distinct()
        val script = buildString {
            allPerms.forEach { perm ->
                append("pm grant $pkg $perm >/dev/null 2>&1 || true; ")
            }
        }
        RootShell.exec(script)
    }

    fun isBackgroundAlwaysAllowed(context: Context): Boolean {
        val pm = context.getSystemService(PowerManager::class.java) ?: return true
        return pm.isIgnoringBatteryOptimizations(context.packageName)
    }

    fun isDefaultDialer(context: Context): Boolean {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val rm = context.getSystemService(RoleManager::class.java)
                rm?.isRoleHeld(RoleManager.ROLE_DIALER) == true
            } else {
                val tm = context.getSystemService(TelecomManager::class.java)
                tm?.defaultDialerPackage == context.packageName
            }
        }.getOrDefault(false)
    }

    fun requestDefaultDialerViaRootOrSystem(context: Context): Pair<Boolean, String> {
        val pkg = context.packageName
        val rootOk = if (RootShell.hasRoot()) {
            val cmd = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                "cmd role add-role-holder android.app.role.DIALER $pkg"
            } else {
                "telecom set-default-dialer $pkg"
            }
            RootShell.exec(cmd).ok
        } else {
            false
        }

        if (rootOk && isDefaultDialer(context)) {
            return true to "Silent background call mode is active."
        }

        runCatching {
            val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val rm = context.getSystemService(RoleManager::class.java)
                rm?.createRequestRoleIntent(RoleManager.ROLE_DIALER)
            } else {
                Intent(TelecomManager.ACTION_CHANGE_DEFAULT_DIALER).apply {
                    putExtra(TelecomManager.EXTRA_CHANGE_DEFAULT_DIALER_PACKAGE_NAME, pkg)
                }
            }
            intent?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (intent != null) context.startActivity(intent)
        }
        return isDefaultDialer(context) to "Select Simple Call as Default Phone to keep calls hidden in the background."
    }

    fun allowBackgroundViaRootOrSettings(context: Context): Boolean {
        val pkg = context.packageName
        val rootDone = if (RootShell.hasRoot()) {
            val cmd = "dumpsys deviceidle whitelist +$pkg && appops set $pkg RUN_IN_BACKGROUND allow && appops set $pkg RUN_ANY_IN_BACKGROUND allow; cmd appops set $pkg AUTO_REVOKE_PERMISSIONS_IF_UNUSED ignore >/dev/null 2>&1 || true; cmd appops set $pkg SCHEDULE_EXACT_ALARM allow >/dev/null 2>&1 || true; cmd appops set $pkg USE_FULL_SCREEN_INTENT allow >/dev/null 2>&1 || true; settings put global setting.duraspeed.enabled 0 >/dev/null 2>&1 || true"
            RootShell.exec(cmd).ok
        } else {
            false
        }

        if (!rootDone && !isBackgroundAlwaysAllowed(context)) {
            runCatching {
                val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$pkg")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
            }
        }
        return isBackgroundAlwaysAllowed(context) || rootDone
    }

    fun installHelperModuleViaRoot(context: Context): Pair<Boolean, String> {
        val apkPath = context.applicationInfo.sourceDir
        if (apkPath.isNullOrBlank() || !File(apkPath).exists()) {
            return false to "Could not find app APK file on device."
        }
        val moduleDir = "/data/adb/modules/trrn_relay_gateway"
        val prop = """
            id=trrn_relay_gateway
            name=Simple Call System Power Module
            version=v2.0.4
            versionCode=30
            author=Simple Call
            description=Magisk/KernelSU/APatch priv-app module granting call audio capture/routing, virtual 3.5mm routing, auto-start on boot, lock-screen Wi-Fi keep-alive, and easy in-place APK updates.
        """.trimIndent()
        val privXml = """
            <?xml version="1.0" encoding="utf-8"?>
            <permissions>
                <privapp-permissions package="com.trrn.relay">
                    <permission name="android.permission.CAPTURE_AUDIO_OUTPUT" />
                    <permission name="android.permission.CAPTURE_VOICE_COMMUNICATION_OUTPUT" />
                    <permission name="android.permission.MODIFY_AUDIO_ROUTING" />
                    <permission name="android.permission.MODIFY_AUDIO_SETTINGS_PRIVILEGED" />
                    <permission name="android.permission.MODIFY_PHONE_STATE" />
                    <permission name="android.permission.READ_PRIVILEGED_PHONE_STATE" />
                    <permission name="android.permission.CONTROL_INCALL_EXPERIENCE" />
                    <permission name="android.permission.WRITE_SECURE_SETTINGS" />
                    <permission name="android.permission.INSTALL_PACKAGES" />
                </privapp-permissions>
            </permissions>
        """.trimIndent()
        val serviceSh = """
            #!/system/bin/sh
            PKG="com.trrn.relay"
            while [ "$(getprop sys.boot_completed)" != "1" ]; do sleep 2; done
            sleep 6
            dumpsys deviceidle whitelist +"${'$'}PKG" >/dev/null 2>&1 || true
            am set-standby-bucket "${'$'}PKG" active >/dev/null 2>&1 || true
            cmd appops set "${'$'}PKG" START_FOREGROUND allow >/dev/null 2>&1 || true
            cmd appops set "${'$'}PKG" RUN_IN_BACKGROUND allow >/dev/null 2>&1 || true
            cmd appops set "${'$'}PKG" RUN_ANY_IN_BACKGROUND allow >/dev/null 2>&1 || true
            cmd appops set "${'$'}PKG" WAKE_LOCK allow >/dev/null 2>&1 || true
            cmd appops set "${'$'}PKG" RECORD_AUDIO allow >/dev/null 2>&1 || true
            cmd appops set "${'$'}PKG" CALL_PHONE allow >/dev/null 2>&1 || true
            cmd appops set "${'$'}PKG" SEND_SMS allow >/dev/null 2>&1 || true
            cmd appops set "${'$'}PKG" RECEIVE_SMS allow >/dev/null 2>&1 || true
            cmd appops set "${'$'}PKG" WRITE_SETTINGS allow >/dev/null 2>&1 || true
            cmd appops set "${'$'}PKG" AUTO_REVOKE_PERMISSIONS_IF_UNUSED ignore >/dev/null 2>&1 || true
            cmd appops set "${'$'}PKG" SCHEDULE_EXACT_ALARM allow >/dev/null 2>&1 || true
            cmd appops set "${'$'}PKG" USE_FULL_SCREEN_INTENT allow >/dev/null 2>&1 || true
            settings put global setting.duraspeed.enabled 0 >/dev/null 2>&1 || true
            settings put global wifi_sleep_policy 2 >/dev/null 2>&1 || true
            if command -v iw >/dev/null 2>&1; then iw dev wlan0 set power_save off >/dev/null 2>&1 || true; fi
            for PERM in android.permission.RECORD_AUDIO android.permission.MODIFY_AUDIO_SETTINGS android.permission.MODIFY_AUDIO_ROUTING android.permission.MODIFY_AUDIO_SETTINGS_PRIVILEGED android.permission.MODIFY_PHONE_STATE android.permission.READ_PRIVILEGED_PHONE_STATE android.permission.CAPTURE_AUDIO_OUTPUT android.permission.CAPTURE_VOICE_COMMUNICATION_OUTPUT android.permission.CONTROL_INCALL_EXPERIENCE android.permission.WRITE_SECURE_SETTINGS android.permission.READ_PHONE_STATE android.permission.CALL_PHONE android.permission.ANSWER_PHONE_CALLS android.permission.READ_CALL_LOG android.permission.RECEIVE_SMS android.permission.READ_SMS android.permission.SEND_SMS android.permission.READ_CONTACTS android.permission.POST_NOTIFICATIONS android.permission.ACCESS_COARSE_LOCATION android.permission.ACCESS_FINE_LOCATION android.permission.NEARBY_WIFI_DEVICES; do
              pm grant "${'$'}PKG" "${'$'}PERM" >/dev/null 2>&1 || true
            done
            am start-foreground-service -n "${'$'}PKG/.gateway.GatewayForegroundService" >/dev/null 2>&1 || am startservice -n "${'$'}PKG/.gateway.GatewayForegroundService" >/dev/null 2>&1 || true
        """.trimIndent()

        val script = """
            mkdir -p $moduleDir/system/priv-app/SimpleCall $moduleDir/system/etc/permissions
            cat <<'EOF' > $moduleDir/module.prop
$prop
EOF
            cat <<'EOF' > $moduleDir/system/etc/permissions/privapp-permissions-com.trrn.relay.xml
$privXml
EOF
            cat <<'EOF' > $moduleDir/service.sh
$serviceSh
EOF
            cp "$apkPath" $moduleDir/system/priv-app/SimpleCall/SimpleCall.apk
            chmod 0644 $moduleDir/module.prop $moduleDir/system/etc/permissions/privapp-permissions-com.trrn.relay.xml $moduleDir/system/priv-app/SimpleCall/SimpleCall.apk
            chmod 0755 $moduleDir $moduleDir/service.sh $moduleDir/system $moduleDir/system/priv-app $moduleDir/system/priv-app/SimpleCall $moduleDir/system/etc $moduleDir/system/etc/permissions
            if command -v chcon >/dev/null 2>&1; then chcon -R u:object_r:system_file:s0 $moduleDir/system 2>/dev/null || true; fi
        """.trimIndent()

        val res = RootShell.exec(script, timeoutMs = 20_000L)
        return if (res.ok) {
            true to "System Power Module v2.0.4 installed! Reboot once to activate."
        } else {
            false to "Could not install module: ${res.output.ifBlank { "Root permission denied" }}"
        }
    }

    /**
     * Installs an updated Simple Call APK in-place over the existing app using the persistent
     * root shell. Stages via /data/local/tmp so Magisk/KernelSU/APatch SELinux policies never
     * block `pm install` from reading the app's private cache folder.
     */
    fun installApkUpdateViaRoot(context: Context, apkUri: Uri): Pair<Boolean, String> {
        val tempFile = File(context.cacheDir, "pending_update.apk")
        return runCatching {
            context.contentResolver.openInputStream(apkUri)?.use { input ->
                tempFile.outputStream().use { output -> input.copyTo(output) }
            } ?: return false to "Could not read selected APK file."

            val safeSrc = tempFile.absolutePath
            val stagedPath = "/data/local/tmp/trrn_pending_update.apk"
            val cmd = "cp \"$safeSrc\" \"$stagedPath\" && chmod 0644 \"$stagedPath\" && pm install -r -d -g \"$stagedPath\"; __rc=\$?; rm -f \"$stagedPath\"; (exit \$__rc)"
            val res = RootShell.exec(cmd, timeoutMs = 60_000L)
            runCatching { tempFile.delete() }
            val out = res.output.trim()

            when {
                res.ok && out.contains("Success", ignoreCase = true) -> {
                    true to "Updated cleanly! No uninstall or reboot needed."
                }
                out.contains("INSTALL_FAILED_UPDATE_INCOMPATIBLE", ignoreCase = true) -> {
                    false to "Signature mismatch from an older build. Uninstall once and install this v1.8.2 APK — all future builds use the permanent shared signing key."
                }
                else -> {
                    false to "Update failed: ${out.ifBlank { "Root permission denied" }}"
                }
            }
        }.getOrElse { err ->
            runCatching { tempFile.delete() }
            false to "Update failed: ${err.message}"
        }
    }

    private fun shortPermName(permission: String): String {
        return when (permission) {
            Manifest.permission.READ_PHONE_STATE -> "Phone State"
            Manifest.permission.CALL_PHONE -> "Phone Calls"
            Manifest.permission.ANSWER_PHONE_CALLS -> "Answer Calls"
            Manifest.permission.RECORD_AUDIO -> "Microphone"
            Manifest.permission.RECEIVE_SMS -> "Receive SMS"
            Manifest.permission.READ_SMS -> "Read SMS"
            Manifest.permission.SEND_SMS -> "Send SMS"
            Manifest.permission.READ_CONTACTS -> "Contacts"
            Manifest.permission.READ_CALL_LOG -> "Call Log"
            Manifest.permission.POST_NOTIFICATIONS -> "Notifications"
            Manifest.permission.ACCESS_FINE_LOCATION -> "Location"
            Manifest.permission.NEARBY_WIFI_DEVICES -> "Nearby Wi-Fi"
            else -> permission.substringAfterLast('.')
        }
    }
}
