package com.trrn.relay.gateway

import android.content.Context

/**
 * Invokes [TrrnRootBridge] inside a root `app_process` VM using this app's own APK DEX.
 */
object TrrnRootBridgeClient {
    private const val BRIDGE_CLASS = "com.trrn.relay.gateway.TrrnRootBridge"

    fun buildLaunchCommand(context: Context, vararg args: String): String {
        val apkPath = context.applicationInfo.sourceDir.replace("'", "'\"'\"'")
        val joinedArgs = args.joinToString(" ") { arg ->
            "'" + arg.replace("'", "'\"'\"'") + "'"
        }
        return "CLASSPATH='$apkPath' app_process / $BRIDGE_CLASS $joinedArgs"
    }

    fun setDefaultDataSubId(context: Context, subId: Int): Pair<Boolean, String> {
        if (!RootShell.hasRoot()) return false to "Root unavailable"
        val res = RootShell.exec(buildLaunchCommand(context, "setDataSub", subId.toString()), timeoutMs = 8_000L)
        return (res.ok && res.output.contains("OK:")) to res.output.trim()
    }

    fun setMobileDataEnabled(context: Context, subId: Int, enabled: Boolean): Pair<Boolean, String> {
        if (!RootShell.hasRoot()) return false to "Root unavailable"
        val res = RootShell.exec(
            buildLaunchCommand(context, "setMobileData", subId.toString(), if (enabled) "1" else "0"),
            timeoutMs = 8_000L
        )
        return (res.ok && res.output.contains("OK:")) to res.output.trim()
    }

    fun setHotspot(context: Context, enabled: Boolean): Boolean {
        if (!RootShell.hasRoot()) return false
        val res = RootShell.exec(
            buildLaunchCommand(context, "setHotspot", if (enabled) "1" else "0"),
            timeoutMs = 8_000L
        )
        return res.ok && res.output.contains("OK:")
    }
}
