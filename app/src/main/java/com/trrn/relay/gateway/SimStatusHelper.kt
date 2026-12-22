package com.trrn.relay.gateway

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.telephony.SubscriptionInfo
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import com.trrn.relay.protocol.SimSlotInfo

object SimStatusHelper {

    @SuppressLint("MissingPermission")
    fun readSimSlots(context: Context): List<SimSlotInfo> {
        val tm = context.getSystemService(TelephonyManager::class.java)
        val sm = context.getSystemService(SubscriptionManager::class.java)

        val subs: List<SubscriptionInfo> = runCatching {
            sm?.activeSubscriptionInfoList.orEmpty()
        }.getOrDefault(emptyList())

        if (subs.isEmpty()) {
            // Fallback to default single-SIM TelephonyManager if activeSubscriptionInfoList is restricted
            val ready = tm?.simState == TelephonyManager.SIM_STATE_READY
            val carrier = tm?.networkOperatorName?.takeIf { it.isNotBlank() } ?: if (ready) "SIM 1" else "No SIM"
            val bars = if (ready) readSignalBars(tm) else 0
            val net = if (ready) readNetworkType(tm) else ""
            return listOf(
                SimSlotInfo(slotIndex = 0, label = "SIM 1", carrier = carrier, ready = ready, signalBars = bars, networkType = net),
                SimSlotInfo(slotIndex = 1, label = "SIM 2", carrier = "No SIM", ready = false, signalBars = 0, networkType = "")
            )
        }

        val bySlot = subs.associateBy { it.simSlotIndex }
        return listOf(0, 1).map { slot ->
            val info = bySlot[slot]
            if (info == null) {
                SimSlotInfo(
                    slotIndex = slot,
                    label = "SIM ${slot + 1}",
                    carrier = "No SIM",
                    ready = false,
                    signalBars = 0,
                    networkType = ""
                )
            } else {
                val subTm = tm?.createForSubscriptionId(info.subscriptionId) ?: tm
                val carrier = info.carrierName?.toString()?.takeIf { it.isNotBlank() }
                    ?: info.displayName?.toString()?.takeIf { it.isNotBlank() }
                    ?: subTm?.networkOperatorName?.takeIf { it.isNotBlank() }
                    ?: "SIM ${slot + 1}"
                val ready = if (subTm != null) {
                    subTm.simState == TelephonyManager.SIM_STATE_READY
                } else {
                    true
                }
                val bars = if (ready) readSignalBars(subTm) else 0
                val net = if (ready) readNetworkType(subTm) else ""
                SimSlotInfo(
                    slotIndex = slot,
                    label = "SIM ${slot + 1}",
                    carrier = carrier,
                    ready = ready,
                    signalBars = bars,
                    networkType = net,
                    accountId = info.subscriptionId.toString()
                )
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun resolvePhoneAccountForSlot(context: Context, simSlot: Int): PhoneAccountHandle? {
        val telecom = context.getSystemService(TelecomManager::class.java) ?: return null
        val accounts = runCatching { telecom.callCapablePhoneAccounts }.getOrDefault(emptyList())
        if (accounts.isEmpty()) return null

        val sm = context.getSystemService(SubscriptionManager::class.java)
        val sub = runCatching { sm?.activeSubscriptionInfoList.orEmpty() }
            .getOrDefault(emptyList())
            .firstOrNull { it.simSlotIndex == simSlot }

        if (sub != null) {
            val tm = context.getSystemService(TelephonyManager::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && tm != null) {
                val matched = accounts.firstOrNull { handle ->
                    runCatching { tm.getSubscriptionId(handle) == sub.subscriptionId }.getOrDefault(false)
                }
                if (matched != null) return matched
            }
            val idMatch = accounts.firstOrNull { it.id.contains(sub.subscriptionId.toString()) }
            if (idMatch != null) return idMatch
        }

        return accounts.getOrNull(simSlot) ?: accounts.firstOrNull()
    }

    @SuppressLint("MissingPermission")
    private fun readSignalBars(tm: TelephonyManager?): Int {
        if (tm == null) return 0
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val level = runCatching { tm.signalStrength?.level }.getOrNull()
            if (level != null) return level.coerceIn(0, 4)
        }
        return if (tm.simState == TelephonyManager.SIM_STATE_READY) 3 else 0
    }

    @SuppressLint("MissingPermission")
    private fun readNetworkType(tm: TelephonyManager?): String {
        if (tm == null) return ""
        val type = runCatching { tm.dataNetworkType }.getOrDefault(TelephonyManager.NETWORK_TYPE_UNKNOWN)
        return when (type) {
            20 -> "5G" // TelephonyManager.NETWORK_TYPE_NR
            TelephonyManager.NETWORK_TYPE_LTE -> "LTE"
            TelephonyManager.NETWORK_TYPE_HSPAP,
            TelephonyManager.NETWORK_TYPE_HSPA,
            TelephonyManager.NETWORK_TYPE_HSDPA,
            TelephonyManager.NETWORK_TYPE_HSUPA,
            TelephonyManager.NETWORK_TYPE_UMTS -> "3G"
            TelephonyManager.NETWORK_TYPE_EDGE,
            TelephonyManager.NETWORK_TYPE_GPRS,
            TelephonyManager.NETWORK_TYPE_GSM -> "2G"
            else -> ""
        }
    }
}
