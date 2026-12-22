package com.trrn.relay.gateway

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import android.telephony.SubscriptionManager
import com.trrn.relay.protocol.SmsDedupeCache
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow

data class InboundSmsEvent(
    val from: String,
    val body: String,
    val timestampMs: Long,
    val simSlot: Int = 0
)

object SmsEventBus {
    private val _events = MutableSharedFlow<InboundSmsEvent>(extraBufferCapacity = 32)
    val events = _events.asSharedFlow()

    private val dedupeCache = SmsDedupeCache(maxEntries = 64, windowMs = 6_000L)

    fun emit(event: InboundSmsEvent) {
        if (dedupeCache.isDuplicate(event.from, event.body)) {
            return
        }
        _events.tryEmit(event)
    }
}

class SmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val messages = Telephony.Sms.Intents.getMessagesFromIntent(intent)?.filterNotNull().orEmpty()
        if (messages.isEmpty()) return
        val sender = messages.firstOrNull()?.originatingAddress ?: "Unknown"
        val body = messages.joinToString("") { it.messageBody.orEmpty() }
        val ts = messages.firstOrNull()?.timestampMillis?.takeIf { it > 0L } ?: System.currentTimeMillis()
        val simSlot = resolveSimSlot(context, intent)
        SmsEventBus.emit(
            InboundSmsEvent(
                from = sender,
                body = body.take(1600),
                timestampMs = ts,
                simSlot = simSlot
            )
        )
    }

    private fun resolveSimSlot(context: Context, intent: Intent): Int {
        // Explicit slot extra present on many dual-SIM OEM ROMs
        val directSlot = intent.getIntExtra("slot", -1)
            .takeIf { it in 0..1 }
            ?: intent.getIntExtra("simSlot", -1).takeIf { it in 0..1 }
            ?: intent.getIntExtra("phone", -1).takeIf { it in 0..1 }
        if (directSlot != null) return directSlot

        // Standard Android subscriptionId -> simSlotIndex lookup
        val subId = intent.getIntExtra("subscription", -1)
            .takeIf { it >= 0 }
            ?: intent.getIntExtra("android.telephony.extra.SUBSCRIPTION_INDEX", -1).takeIf { it >= 0 }
            ?: intent.getIntExtra("subscription_id", -1).takeIf { it >= 0 }
            ?: return 0

        return runCatching {
            val sm = context.getSystemService(SubscriptionManager::class.java)
            sm?.activeSubscriptionInfoList.orEmpty()
                .firstOrNull { it.subscriptionId == subId }
                ?.simSlotIndex
                ?: 0
        }.getOrDefault(0)
    }
}
