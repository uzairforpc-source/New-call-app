package com.trrn.relay.gateway

import android.app.role.RoleManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.telecom.TelecomManager
import com.trrn.relay.data.AppPreferences

/**
 * Automatically switches Android's Default Phone (Dialer) app with immediate effect:
 * - When the paired iPhone Phone app connects -> makes Simple Call default via root so calls stay silent.
 * - When the paired iPhone Phone app disconnects -> immediately restores the real Phone app so calls
 *   ring and work normally on Android.
 * - Uses a lock + multi-method root fallback (RoleManager + remove-role-holder + telecom) so switches
 *   never race each other and work reliably across Android 9-14 ROMs.
 */
object DefaultDialerSwitcher {
    private val switchLock = Any()

    private val preferredStockDialers = listOf(
        "com.google.android.dialer",
        "com.samsung.android.dialer",
        "com.android.dialer",
        "com.oneplus.dialer",
        "com.oplus.dialer",
        "com.miui.contacts",
        "com.android.contacts",
        "com.android.phone",
        "com.huawei.contacts",
        "com.vivo.dialer",
        "com.asus.contacts",
        "com.sonyericsson.android.socialphonebook"
    )

    fun getCurrentDefaultDialer(context: Context): String? {
        return runCatching {
            val tm = context.getSystemService(TelecomManager::class.java)
            tm?.defaultDialerPackage?.takeIf { it.isNotBlank() }
        }.getOrNull() ?: runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && RootShell.hasRoot()) {
                val out = RootShell.exec("cmd role get-role-holders android.app.role.DIALER 2>/dev/null").output
                out.lineSequence()
                    .map { it.trim() }
                    .firstOrNull { it.isNotBlank() && it.contains('.') && !it.contains(' ') }
            } else {
                null
            }
        }.getOrNull()
    }

    fun isRelayDefaultDialer(context: Context): Boolean {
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

    /**
     * Snapshots the user's real Phone app package once (never overwrites it with com.trrn.relay).
     */
    fun captureRealDialerIfNeeded(context: Context, prefs: AppPreferences): String? {
        val ownPkg = context.packageName
        val current = runCatching {
            val tm = context.getSystemService(TelecomManager::class.java)
            tm?.defaultDialerPackage?.takeIf { it.isNotBlank() }
        }.getOrNull()
        if (!current.isNullOrBlank() && current != ownPkg) {
            prefs.setRealDialerPackage(current)
            return current
        }

        val saved = prefs.getRealDialerPackage()
        if (!saved.isNullOrBlank() && saved != ownPkg && isPackageInstalled(context, saved)) {
            return saved
        }

        val discovered = discoverStockDialer(context, ownPkg)
        if (!discovered.isNullOrBlank()) {
            prefs.setRealDialerPackage(discovered)
        }
        return discovered
    }

    fun switchToRelayDialer(context: Context, prefs: AppPreferences): Boolean {
        synchronized(switchLock) {
            val ownPkg = context.packageName
            captureRealDialerIfNeeded(context, prefs)
            if (isRelayDefaultDialer(context)) return true
            if (!RootShell.hasRoot()) return false
            return applyDefaultDialerViaRoot(context, targetPkg = ownPkg, removePkg = null)
        }
    }

    fun restoreRealDialer(context: Context, prefs: AppPreferences): Pair<Boolean, String?> {
        synchronized(switchLock) {
            val ownPkg = context.packageName
            val target = captureRealDialerIfNeeded(context, prefs)
                ?: return false to null

            if (target == ownPkg) return false to null
            if (!isRelayDefaultDialer(context)) return true to target
            if (!RootShell.hasRoot()) return false to target

            val restored = applyDefaultDialerViaRoot(context, targetPkg = target, removePkg = ownPkg)
            return restored to target
        }
    }

    private fun applyDefaultDialerViaRoot(context: Context, targetPkg: String, removePkg: String?): Boolean {
        val safeTarget = sanitizePkg(targetPkg)
        if (safeTarget.isBlank()) return false
        val safeRemove = removePkg?.let(::sanitizePkg)?.takeIf { it.isNotBlank() }
        val wantRelay = safeTarget == context.packageName

        fun matchesDesired(): Boolean = isRelayDefaultDialer(context) == wantDesiredState(wantRelay)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // 1. Primary RoleManager switch
            RootShell.exec(
                "cmd role add-role-holder --user 0 android.app.role.DIALER $safeTarget 2>/dev/null || " +
                    "cmd role add-role-holder android.app.role.DIALER $safeTarget 2>/dev/null",
                timeoutMs = 5_000L
            )
            if (matchesDesired()) return true
            Thread.sleep(80L)
            if (matchesDesired()) return true

            // 2. Some ROMs require removing the previous holder before assigning the real Phone app
            if (!safeRemove.isNullOrBlank()) {
                RootShell.exec(
                    "cmd role remove-role-holder --user 0 android.app.role.DIALER $safeRemove 2>/dev/null; " +
                        "cmd role remove-role-holder android.app.role.DIALER $safeRemove 2>/dev/null; " +
                        "cmd role add-role-holder --user 0 android.app.role.DIALER $safeTarget 2>/dev/null || " +
                        "cmd role add-role-holder android.app.role.DIALER $safeTarget 2>/dev/null",
                    timeoutMs = 5_000L
                )
                if (matchesDesired()) return true
                Thread.sleep(80L)
                if (matchesDesired()) return true
            }
        }

        // 3. Universal TelecomManager CLI fallback
        RootShell.exec("telecom set-default-dialer $safeTarget 2>/dev/null", timeoutMs = 5_000L)
        if (matchesDesired()) return true
        Thread.sleep(100L)
        return matchesDesired()
    }

    private fun wantDesiredState(wantRelay: Boolean): Boolean = wantRelay

    private fun sanitizePkg(pkg: String): String = pkg.replace(Regex("[^a-zA-Z0-9._]"), "")

    private fun isPackageInstalled(context: Context, pkg: String): Boolean {
        return runCatching {
            context.packageManager.getPackageInfo(pkg, 0)
            true
        }.getOrDefault(false)
    }

    private fun discoverStockDialer(context: Context, ownPkg: String): String? {
        val dialIntent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:"))
        val candidates = runCatching {
            context.packageManager.queryIntentActivities(dialIntent, 0)
                .mapNotNull { it.activityInfo?.packageName }
                .filter { it.isNotBlank() && it != ownPkg }
                .distinct()
        }.getOrDefault(emptyList())

        preferredStockDialers.firstOrNull { it in candidates }?.let { return it }
        if (candidates.isNotEmpty()) return candidates.first()

        // Fallback: check installed preferred stock dialers directly
        return preferredStockDialers.firstOrNull { isPackageInstalled(context, it) }
    }
}
