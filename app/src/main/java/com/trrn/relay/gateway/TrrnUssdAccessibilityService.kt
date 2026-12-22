package com.trrn.relay.gateway

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.telephony.SubscriptionManager
import android.util.Log
import android.util.Xml
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.xmlpull.v1.XmlPullParser
import java.io.StringReader

data class InteractiveUssdEvent(
    val requestId: String,
    val code: String,
    val simSlot: Int,
    val state: String, // "menu", "response", "error", "cancelled"
    val message: String,
    val canReply: Boolean,
    val canCancel: Boolean
)

private data class RootNodeBounds(val cx: Int, val cy: Int)

private data class RootUssdSnapshot(
    val message: String,
    val hasEdit: Boolean,
    val canCancel: Boolean,
    val editCenter: RootNodeBounds?,
    val positiveCenter: RootNodeBounds?,
    val cancelCenter: RootNodeBounds?
)

/**
 * Pure-root interactive USSD session bridge (e.g. *786#, banking/wallet menus).
 *
 * Uses root `uiautomator dump` + `input tap`/`input text` directly so the app does NOT
 * declare or require Android Accessibility permission at all — eliminating Android 14's
 * "Restricted setting / harmful app" block completely.
 */
object InteractiveUssdBridge {
    private const val TAG = "InteractiveUssdBridge"
    private const val DUMP_PATH = "/data/local/tmp/trrn_ussd.xml"

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile var isSessionActive: Boolean = false
    @Volatile var activeRequestId: String? = null
    @Volatile var activeCode: String = ""
    @Volatile var activeSimSlot: Int = 0
    @Volatile var lastEmittedSignature: String = ""
    @Volatile var awaitingReplyResponse: Boolean = false

    @Volatile private var rootPollJob: Job? = null
    @Volatile private var lastRootSnapshot: RootUssdSnapshot? = null

    @Volatile var onEvent: ((InteractiveUssdEvent) -> Unit)? = null
    @Volatile var onLog: ((String) -> Unit)? = null

    private val phoneDialogPackages = setOf(
        "com.android.phone",
        "com.android.server.telecom",
        "com.mediatek.phone",
        "com.mediatek.incallui",
        "com.google.android.dialer",
        "com.android.dialer",
        "com.sh.smart.caller",
        "com.transsion.dialer",
        "com.samsung.android.incallui",
        "com.oplus.phone",
        "com.miui.phone"
    )

    private fun isPhoneDialogPackage(pkg: String): Boolean {
        if (pkg.isEmpty()) return false
        if (phoneDialogPackages.contains(pkg)) return true
        return pkg.contains("com.android.phone") ||
            pkg.contains("mediatek.phone") ||
            pkg.contains("smart.caller") ||
            pkg.contains("transsion.dialer") ||
            pkg.contains("server.telecom")
    }

    private fun isCancelButtonLabel(raw: String): Boolean {
        val t = raw.trim().lowercase()
        return t == "cancel" || t == "close" || t == "dismiss" || t == "exit" || t == "no"
    }

    private fun isPositiveButtonLabel(raw: String): Boolean {
        val t = raw.trim().lowercase()
        return t == "send" || t == "ok" || t == "reply" || t == "submit" || t == "yes" || t == "next"
    }

    @SuppressLint("MissingPermission")
    fun startSession(
        context: Context,
        scope: CoroutineScope,
        code: String,
        simSlot: Int,
        requestId: String
    ) {
        rootPollJob?.cancel()
        rootPollJob = null
        lastRootSnapshot = null
        activeRequestId = requestId
        activeCode = code
        activeSimSlot = simSlot
        lastEmittedSignature = ""
        awaitingReplyResponse = false
        isSessionActive = true

        scope.launch(Dispatchers.IO) {
            if (!RootShell.hasRoot()) {
                isSessionActive = false
                activeRequestId = null
                onEvent?.invoke(
                    InteractiveUssdEvent(
                        requestId = requestId,
                        code = code,
                        simSlot = simSlot,
                        state = "error",
                        message = "Grant Root permission on the Android phone to use interactive USSD menus.",
                        canReply = false,
                        canCancel = false
                    )
                )
                return@launch
            }

            val launched = launchCarrierUssdDial(context, code, simSlot)
            if (!launched) {
                isSessionActive = false
                activeRequestId = null
                onEvent?.invoke(
                    InteractiveUssdEvent(
                        requestId = requestId,
                        code = code,
                        simSlot = simSlot,
                        state = "error",
                        message = "Could not launch interactive USSD for $code on SIM ${simSlot + 1}.",
                        canReply = false,
                        canCancel = false
                    )
                )
            } else {
                onLog?.invoke("Interactive USSD launched via Root for $code on SIM ${simSlot + 1}.")
                startRootPollLoop(scope, requestId, code, simSlot)
            }
        }
    }

    private fun startRootPollLoop(
        scope: CoroutineScope,
        requestId: String,
        code: String,
        simSlot: Int
    ) {
        rootPollJob?.cancel()
        rootPollJob = scope.launch(Dispatchers.IO) {
            delay(650L)
            val deadline = System.currentTimeMillis() + 58_000L
            while (isSessionActive && activeRequestId == requestId && System.currentTimeMillis() < deadline) {
                if (awaitingReplyResponse) {
                    delay(450L)
                }
                val snap = dumpUssdDialogViaRoot()
                if (!isSessionActive || activeRequestId != requestId) break

                if (snap != null) {
                    lastRootSnapshot = snap
                    val sig = "${snap.hasEdit}|${snap.message}"
                    if (sig != lastEmittedSignature) {
                        lastEmittedSignature = sig
                        awaitingReplyResponse = false
                        val state = if (snap.hasEdit) "menu" else "response"
                        if (!snap.hasEdit) {
                            ioScope.launch {
                                delay(450L)
                                dismissRootDialog(snap)
                                completeSession()
                            }
                        }
                        onEvent?.invoke(
                            InteractiveUssdEvent(
                                requestId = requestId,
                                code = code,
                                simSlot = simSlot,
                                state = state,
                                message = snap.message,
                                canReply = snap.hasEdit,
                                canCancel = snap.canCancel
                            )
                        )
                        if (!snap.hasEdit) break
                    }
                }
                delay(450L)
            }
        }
    }

    private fun dumpUssdDialogViaRoot(): RootUssdSnapshot? {
        val cmd = """
            rm -f $DUMP_PATH
            uiautomator dump --compressed $DUMP_PATH >/dev/null 2>&1 || true
            if [ ! -s $DUMP_PATH ]; then
              uiautomator dump $DUMP_PATH >/dev/null 2>&1 || true
            fi
            if [ -s $DUMP_PATH ]; then
              cat $DUMP_PATH
              rm -f $DUMP_PATH
            fi
        """.trimIndent()
        val res = RootShell.exec(cmd, timeoutMs = 4_500L)
        if (!res.ok) return null
        val xml = res.output
        val startIdx = xml.indexOf("<hierarchy")
        if (startIdx < 0) return null
        return parseUssdHierarchyXml(xml.substring(startIdx))
    }

    private fun parseUssdHierarchyXml(xml: String): RootUssdSnapshot? {
        return runCatching {
            val parser = Xml.newPullParser()
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
            parser.setInput(StringReader(xml))

            var sawPhonePkg = false
            var messageById = ""
            val fallbackTexts = mutableListOf<String>()
            val buttonTexts = mutableSetOf<String>()
            var editTextVal = ""
            var editCenter: RootNodeBounds? = null
            var positiveCenter: RootNodeBounds? = null
            var cancelCenter: RootNodeBounds? = null
            var button1Center: RootNodeBounds? = null
            var button2Center: RootNodeBounds? = null
            var fallbackPositiveCenter: RootNodeBounds? = null

            var eventType = parser.eventType
            while (eventType != XmlPullParser.END_DOCUMENT) {
                if (eventType == XmlPullParser.START_TAG && parser.name == "node") {
                    val pkg = parser.getAttributeValue(null, "package")?.lowercase().orEmpty()
                    if (isPhoneDialogPackage(pkg)) {
                        sawPhonePkg = true
                        val cls = parser.getAttributeValue(null, "class").orEmpty()
                        val resId = parser.getAttributeValue(null, "resource-id").orEmpty()
                        val text = parser.getAttributeValue(null, "text")?.trim().orEmpty()
                        val clickable = parser.getAttributeValue(null, "clickable") == "true"
                        val bounds = parseBoundsCenter(parser.getAttributeValue(null, "bounds"))

                        val isEdit = cls.contains("EditText", ignoreCase = true) ||
                            resId.endsWith(":id/input_field") ||
                            resId.endsWith(":id/input")
                        val isButton = cls.contains("Button", ignoreCase = true) && clickable

                        if (isEdit) {
                            if (editCenter == null && bounds != null) editCenter = bounds
                            if (text.isNotEmpty()) editTextVal = text
                        } else if (isButton) {
                            val low = text.lowercase()
                            if (low.isNotEmpty()) buttonTexts.add(low)
                            if (resId == "android:id/button1" && bounds != null) button1Center = bounds
                            if (resId == "android:id/button2" && bounds != null) button2Center = bounds
                            if (isPositiveButtonLabel(text) && bounds != null) {
                                positiveCenter = bounds
                            } else if (isCancelButtonLabel(text) && bounds != null) {
                                cancelCenter = bounds
                            } else if (bounds != null) {
                                fallbackPositiveCenter = bounds
                            }
                        } else if (text.isNotEmpty()) {
                            if (resId == "android:id/message") {
                                messageById = text
                            } else {
                                fallbackTexts.add(text)
                            }
                        }
                    }
                }
                eventType = parser.next()
            }

            if (!sawPhonePkg) return null
            val message = messageById.ifBlank {
                fallbackTexts
                    .filter { it != editTextVal && !buttonTexts.contains(it.lowercase()) }
                    .distinct()
                    .joinToString("\n")
                    .trim()
            }
            if (message.isEmpty()) return null

            val lowMsg = message.lowercase()
            val isTransientLoading = editCenter == null && (
                lowMsg.contains("ussd code running") ||
                    lowMsg.contains("running...") ||
                    lowMsg == "please wait" ||
                    lowMsg == "please wait..."
                )
            if (isTransientLoading) return null

            val finalPositive = positiveCenter ?: button1Center ?: fallbackPositiveCenter
            val finalCancel = cancelCenter ?: button2Center
            RootUssdSnapshot(
                message = message,
                hasEdit = editCenter != null,
                canCancel = finalCancel != null,
                editCenter = editCenter,
                positiveCenter = finalPositive,
                cancelCenter = finalCancel
            )
        }.getOrNull()
    }

    private fun parseBoundsCenter(raw: String?): RootNodeBounds? {
        if (raw.isNullOrBlank()) return null
        val nums = Regex("\\d+").findAll(raw).mapNotNull { it.value.toIntOrNull() }.toList()
        if (nums.size < 4) return null
        val cx = (nums[0] + nums[2]) / 2
        val cy = (nums[1] + nums[3]) / 2
        if (cx <= 0 || cy <= 0) return null
        return RootNodeBounds(cx, cy)
    }

    private fun escapeInputTextForShell(raw: String): String {
        val cleaned = raw.replace("\r", "").replace("\n", "")
        val spaced = cleaned.replace(" ", "%s")
        return spaced.replace("'", "'\\''")
    }

    private fun dismissRootDialog(snapshot: RootUssdSnapshot?) {
        if (!RootShell.hasRoot()) return
        val target = snapshot?.cancelCenter ?: snapshot?.positiveCenter
        val cmd = if (target != null) {
            "input tap ${target.cx} ${target.cy}"
        } else {
            "input keyevent 4"
        }
        RootShell.exec(cmd, timeoutMs = 3_000L)
    }

    fun sendReply(replyText: String): Boolean {
        if (!isSessionActive || !RootShell.hasRoot()) return false
        val reqId = activeRequestId ?: return false
        val code = activeCode
        val slot = activeSimSlot
        lastEmittedSignature = ""
        awaitingReplyResponse = true

        ioScope.launch {
            val snap = lastRootSnapshot?.takeIf { it.editCenter != null } ?: dumpUssdDialogViaRoot()
            val edit = snap?.editCenter
            if (edit == null) {
                if (activeRequestId == reqId) {
                    completeSession()
                    onEvent?.invoke(
                        InteractiveUssdEvent(
                            requestId = reqId,
                            code = code,
                            simSlot = slot,
                            state = "error",
                            message = "Carrier menu closed or unavailable. Dial $code again.",
                            canReply = false,
                            canCancel = false
                        )
                    )
                }
                return@launch
            }

            val escaped = escapeInputTextForShell(replyText)
            RootShell.exec(
                "input tap ${edit.cx} ${edit.cy}; sleep 0.2; input text '$escaped'",
                timeoutMs = 4_000L
            )

            // Re-read button coordinates in case opening the keyboard shifted the dialog up.
            val freshPositive = dumpUssdDialogViaRoot()?.positiveCenter ?: snap.positiveCenter
            val submitCmd = freshPositive?.let {
                "input tap ${it.cx} ${it.cy}"
            } ?: "input keyevent 66"
            RootShell.exec(submitCmd, timeoutMs = 3_000L)
        }
        return true
    }

    fun cancelSession() {
        val hadActive = isSessionActive
        val snap = lastRootSnapshot
        rootPollJob?.cancel()
        rootPollJob = null
        lastRootSnapshot = null
        isSessionActive = false
        awaitingReplyResponse = false
        lastEmittedSignature = ""
        activeRequestId = null
        if (hadActive && RootShell.hasRoot()) {
            ioScope.launch {
                dismissRootDialog(snap)
            }
        }
    }

    fun completeSession() {
        rootPollJob?.cancel()
        rootPollJob = null
        lastRootSnapshot = null
        isSessionActive = false
        awaitingReplyResponse = false
        lastEmittedSignature = ""
        activeRequestId = null
    }

    @SuppressLint("MissingPermission")
    private fun launchCarrierUssdDial(context: Context, code: String, simSlot: Int): Boolean {
        val uri = Uri.fromParts("tel", code, null)
        val handle = resolvePhoneAccountHandle(context, simSlot)

        // Try TelecomManager.placeCall first (works seamlessly from foreground services on Android 14 Dual-SIM)
        val telecomOk = runCatching {
            val tm = context.getSystemService(TelecomManager::class.java) ?: return@runCatching false
            val extras = Bundle().apply {
                if (handle != null) {
                    putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, handle)
                }
            }
            tm.placeCall(uri, extras)
            true
        }.getOrElse {
            Log.w(TAG, "TelecomManager.placeCall failed for USSD: ${it.message}")
            false
        }
        if (telecomOk) return true

        // Fallback to ACTION_CALL Intent
        return runCatching {
            val intent = Intent(Intent.ACTION_CALL, uri).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (handle != null) {
                    putExtra(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, handle)
                }
            }
            context.startActivity(intent)
            true
        }.getOrElse {
            Log.w(TAG, "ACTION_CALL failed for USSD: ${it.message}")
            false
        }
    }

    @SuppressLint("MissingPermission")
    private fun resolvePhoneAccountHandle(context: Context, simSlot: Int): PhoneAccountHandle? {
        return runCatching {
            val tm = context.getSystemService(TelecomManager::class.java) ?: return null
            val sm = context.getSystemService(SubscriptionManager::class.java) ?: return null
            val sub = sm.activeSubscriptionInfoList.orEmpty().firstOrNull { it.simSlotIndex == simSlot }
                ?: return null
            val accounts = tm.callCapablePhoneAccounts
            accounts.firstOrNull { acc ->
                val id = acc.id
                id == sub.subscriptionId.toString() ||
                    id == sub.iccId ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && id.contains(sub.subscriptionId.toString()))
            } ?: accounts.getOrNull(simSlot)
        }.getOrNull()
    }
}
