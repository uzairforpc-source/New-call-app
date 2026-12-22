package com.trrn.relay.gateway

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.trrn.relay.data.AppPreferences
import com.trrn.relay.protocol.AppRole

/**
 * Automatically starts the Actual Phone gateway service after device reboot
 * or app update so Wi-Fi/Hotspot recovery and pairing run without opening the app.
 * Falls back to root `am start-foreground-service` if Android 14+ restricts BOOT_COMPLETED starts.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val shouldStart = action == Intent.ACTION_BOOT_COMPLETED ||
            action == Intent.ACTION_MY_PACKAGE_REPLACED ||
            action == "android.intent.action.QUICKBOOT_POWERON" ||
            action == "com.htc.intent.action.QUICKBOOT_POWERON"
        if (!shouldStart) return

        val prefs = AppPreferences(context)
        if (prefs.getSelectedRole() != AppRole.GATEWAY) return

        val appCtx = context.applicationContext
        val started = runCatching {
            val svcIntent = Intent(appCtx, GatewayForegroundService::class.java)
            ContextCompat.startForegroundService(appCtx, svcIntent)
            true
        }.getOrDefault(false)

        if (!started) {
            val pendingResult = goAsync()
            Thread {
                try {
                    if (RootShell.hasRoot()) {
                        val pkg = appCtx.packageName
                        RootShell.exec(
                            "dumpsys deviceidle whitelist +$pkg >/dev/null 2>&1 || true; " +
                                "am start-foreground-service -n $pkg/.gateway.GatewayForegroundService >/dev/null 2>&1 || " +
                                "am startservice -n $pkg/.gateway.GatewayForegroundService >/dev/null 2>&1 || true",
                            timeoutMs = 8_000L
                        )
                    }
                } finally {
                    runCatching { pendingResult.finish() }
                }
            }.start()
        }
    }
}
