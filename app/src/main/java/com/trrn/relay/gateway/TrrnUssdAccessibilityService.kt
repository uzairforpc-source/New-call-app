package com.trrn.relay.gateway

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.telephony.SubscriptionManager
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

data class InteractiveUssdEvent(
    val requestId: String,
    val code: String,
    val simSlot: Int,
    val state: String, // "menu", "response", "error", "cancelled"
    val message: String,
    val canReply: Boolean,
    val canCancel: Boolean
)

/**
 * Coordinates interactive multi-step USSD sessions (e.g. *786#, banking/wallet menus)
 * between [GatewayForegroundService] and [TrrnUssdAccessibilityService].
 */
object InteractiveUssdBridge {
    private const val TAG = "InteractiveUssdBridge"

    @Volatile var serviceInstance: TrrnUssdAccessibilityService? = null
    @Volatile var isSessionActive: Boolean = false
    @Volatile var activeRequestId: String? = null
    @Volatile var activeCode: String = ""
    @Volatile var activeSimSlot: Int = 0
    @Volatile var lastEmittedSignature: String = ""
    @Volatile var awaitingReplyResponse: Boolean = false

    @Volatile var onEvent: ((InteractiveUssdEvent) -> Unit)? = null
    @Volatile var onLog: ((String) -> Unit)? = null

    fun ensureAccessibilityEnabledViaRoot(context: Context): Boolean {
        if (serviceInstance != null) return true
        if (!RootShell.hasRoot()) return false
        val pkg = context.packageName
        val svc = "$pkg/$pkg.gateway.TrrnUssdAccessibilityService"
        val cmd = """
            SVC="$svc"
            CUR="${'$'}(settings get secure enabled_accessibility_services 2>/dev/null)"
            case ":${'$'}CUR:" in
              *":${'$'}SVC:"*) ;;
              *)
                if [ -z "${'$'}CUR" ] || [ "${'$'}CUR" = "null" ]; then
                  settings put secure enabled_accessibility_services "${'$'}SVC" >/dev/null 2>&1 || true
                else
                  settings put secure enabled_accessibility_services "${'$'}CUR:${'$'}SVC" >/dev/null 2>&1 || true
                fi
              ;;
            esac
            settings put secure accessibility_enabled 1 >/dev/null 2>&1 || true
        """.trimIndent()
        val res = RootShell.exec(cmd, timeoutMs = 5_000L)
        return res.ok
    }

    @SuppressLint("MissingPermission")
    fun startSession(
        context: Context,
        scope: CoroutineScope,
        code: String,
        simSlot: Int,
        requestId: String
    ) {
        activeRequestId = requestId
        activeCode = code
        activeSimSlot = simSlot
        lastEmittedSignature = ""
        awaitingReplyResponse = false
        isSessionActive = true

        scope.launch(Dispatchers.IO) {
            if (serviceInstance == null) {
                val enabled = ensureAccessibilityEnabledViaRoot(context)
                if (enabled) {
                    // Wait briefly for Android to bind the AccessibilityService
                    repeat(16) {
                        if (serviceInstance != null) return@repeat
                        delay(100L)
                    }
                }
            }

            if (serviceInstance == null) {
                isSessionActive = false
                activeRequestId = null
                onEvent?.invoke(
                    InteractiveUssdEvent(
                        requestId = requestId,
                        code = code,
                        simSlot = simSlot,
                        state = "error",
                        message = "Interactive USSD needs Accessibility permission. Grant Root (auto-enables) or enable \"Simple Call USSD Menu Bridge\" in Android Accessibility Settings.",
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
                onLog?.invoke("Interactive USSD launched for $code on SIM ${simSlot + 1}.")
            }
        }
    }

    fun sendReply(replyText: String): Boolean {
        val svc = serviceInstance ?: return false
        if (!isSessionActive) return false
        lastEmittedSignature = ""
        awaitingReplyResponse = true
        return svc.submitReply(replyText)
    }

    fun cancelSession() {
        val svc = serviceInstance
        val hadActive = isSessionActive
        isSessionActive = false
        awaitingReplyResponse = false
        lastEmittedSignature = ""
        activeRequestId = null
        if (hadActive && svc != null) {
            svc.dismissActiveDialog()
        }
    }

    fun completeSession() {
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

/**
 * Lightweight AccessibilityService that stays completely idle except during an active
 * interactive USSD session started from the paired iPhone (e.g., *786#).
 */
class TrrnUssdAccessibilityService : AccessibilityService() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var lastDialogPackage: String? = null

    private val allowedPackages = setOf(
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

    override fun onServiceConnected() {
        super.onServiceConnected()
        InteractiveUssdBridge.serviceInstance = this
    }

    override fun onUnbind(intent: Intent?): Boolean {
        if (InteractiveUssdBridge.serviceInstance === this) {
            InteractiveUssdBridge.serviceInstance = null
        }
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (InteractiveUssdBridge.serviceInstance === this) {
            InteractiveUssdBridge.serviceInstance = null
        }
        super.onDestroy()
    }

    override fun onInterrupt() {
        // Nothing to interrupt
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (!InteractiveUssdBridge.isSessionActive) return
        val pkg = event?.packageName?.toString()?.lowercase().orEmpty()
        if (!isPhoneDialogPackage(pkg)) return
        val root = rootInActiveWindow ?: event?.source ?: return
        val rootPkg = root.packageName?.toString()?.lowercase().orEmpty()
        if (rootPkg.isNotEmpty() && !isPhoneDialogPackage(rootPkg)) return
        lastDialogPackage = rootPkg.ifEmpty { pkg }
        inspectUssdWindow(root)
    }

    private fun isPhoneDialogPackage(pkg: String): Boolean {
        if (pkg.isEmpty()) return false
        if (allowedPackages.contains(pkg)) return true
        return pkg.contains("com.android.phone") ||
            pkg.contains("mediatek.phone") ||
            pkg.contains("smart.caller") ||
            pkg.contains("transsion.dialer") ||
            pkg.contains("server.telecom")
    }

    private fun inspectUssdWindow(root: AccessibilityNodeInfo) {
        val reqId = InteractiveUssdBridge.activeRequestId ?: return
        val code = InteractiveUssdBridge.activeCode
        val slot = InteractiveUssdBridge.activeSimSlot

        val editNode = findEditableNode(root)
        val buttons = mutableListOf<AccessibilityNodeInfo>()
        collectButtons(root, buttons)

        val messageText = extractDialogMessage(root, editNode, buttons).trim()
        if (messageText.isEmpty()) return

        val low = messageText.lowercase()
        val isTransientLoading = editNode == null && (
            low.contains("ussd code running") ||
                low.contains("running...") ||
                low == "please wait" ||
                low == "please wait..."
            )
        if (isTransientLoading) return

        val hasEdit = editNode != null
        val hasCancel = buttons.any { isCancelButtonLabel(it.text?.toString().orEmpty()) } ||
            findByViewId(root, "android:id/button2") != null

        val signature = "$hasEdit|$messageText"
        if (signature == InteractiveUssdBridge.lastEmittedSignature) return
        InteractiveUssdBridge.lastEmittedSignature = signature
        InteractiveUssdBridge.awaitingReplyResponse = false

        val state = if (hasEdit) "menu" else "response"
        if (!hasEdit) {
            // Final message from carrier — auto-dismiss Android's dialog after forwarding
            mainHandler.postDelayed({
                if (!InteractiveUssdBridge.isSessionActive) return@postDelayed
                dismissActiveDialog()
                InteractiveUssdBridge.completeSession()
            }, 450L)
        }

        InteractiveUssdBridge.onEvent?.invoke(
            InteractiveUssdEvent(
                requestId = reqId,
                code = code,
                simSlot = slot,
                state = state,
                message = messageText,
                canReply = hasEdit,
                canCancel = hasCancel
            )
        )
    }

    fun submitReply(replyText: String): Boolean {
        val root = findActiveUssdRoot() ?: return false
        val editNode = findEditableNode(root) ?: return false

        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, replyText)
        }
        val setOk = editNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (!setOk) {
            // Focus first and retry once
            editNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            editNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        }

        mainHandler.postDelayed({
            val freshRoot = findActiveUssdRoot() ?: root
            val positive = findPositiveButton(freshRoot)
            positive?.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }, 120L)
        return true
    }

    fun dismissActiveDialog() {
        mainHandler.post {
            val root = findActiveUssdRoot()
            if (root != null) {
                val cancelBtn = findCancelButton(root)
                if (cancelBtn != null) {
                    cancelBtn.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    return@post
                }
                val okBtn = findPositiveButton(root)
                if (okBtn != null) {
                    okBtn.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    return@post
                }
            }
            performGlobalAction(GLOBAL_ACTION_BACK)
        }
    }

    private fun findActiveUssdRoot(): AccessibilityNodeInfo? {
        val active = rootInActiveWindow
        if (active != null && isPhoneDialogPackage(active.packageName?.toString()?.lowercase().orEmpty())) {
            return active
        }
        for (window in windows) {
            val r = window.root ?: continue
            val p = r.packageName?.toString()?.lowercase().orEmpty()
            if (isPhoneDialogPackage(p)) return r
        }
        return active
    }

    private fun findEditableNode(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        val cls = node.className?.toString().orEmpty()
        if (node.isEditable || cls.contains("EditText", ignoreCase = true)) {
            return node
        }
        for (i in 0 until node.childCount) {
            val hit = findEditableNode(node.getChild(i))
            if (hit != null) return hit
        }
        return null
    }

    private fun collectButtons(node: AccessibilityNodeInfo?, out: MutableList<AccessibilityNodeInfo>) {
        if (node == null) return
        val cls = node.className?.toString().orEmpty()
        if (node.isClickable && cls.contains("Button", ignoreCase = true)) {
            out.add(node)
        }
        for (i in 0 until node.childCount) {
            collectButtons(node.getChild(i), out)
        }
    }

    private fun findByViewId(root: AccessibilityNodeInfo, id: String): AccessibilityNodeInfo? {
        return runCatching { root.findAccessibilityNodeInfosByViewId(id)?.firstOrNull() }.getOrNull()
    }

    private fun findPositiveButton(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val buttons = mutableListOf<AccessibilityNodeInfo>()
        collectButtons(root, buttons)
        buttons.firstOrNull {
            val t = it.text?.toString()?.trim()?.lowercase().orEmpty()
            t == "send" || t == "ok" || t == "reply" || t == "submit" || t == "yes" || t == "next"
        }?.let { return it }
        return findByViewId(root, "android:id/button1")
            ?: buttons.lastOrNull { !isCancelButtonLabel(it.text?.toString().orEmpty()) }
    }

    private fun findCancelButton(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val buttons = mutableListOf<AccessibilityNodeInfo>()
        collectButtons(root, buttons)
        buttons.firstOrNull { isCancelButtonLabel(it.text?.toString().orEmpty()) }?.let { return it }
        return findByViewId(root, "android:id/button2")
    }

    private fun isCancelButtonLabel(raw: String): Boolean {
        val t = raw.trim().lowercase()
        return t == "cancel" || t == "close" || t == "dismiss" || t == "exit" || t == "no"
    }

    private fun extractDialogMessage(
        root: AccessibilityNodeInfo,
        editNode: AccessibilityNodeInfo?,
        buttons: List<AccessibilityNodeInfo>
    ): String {
        val msgNode = findByViewId(root, "android:id/message")
        val directMsg = msgNode?.text?.toString()?.trim().orEmpty()
        if (directMsg.isNotEmpty()) return directMsg

        val buttonTexts = buttons.mapNotNull { it.text?.toString()?.trim()?.lowercase() }.toSet()
        val editText = editNode?.text?.toString()?.trim().orEmpty()
        val parts = mutableListOf<String>()
        collectTexts(root, buttonTexts, editText, parts)
        return parts.distinct().joinToString("\n")
    }

    private fun collectTexts(
        node: AccessibilityNodeInfo?,
        buttonTexts: Set<String>,
        editText: String,
        out: MutableList<String>
    ) {
        if (node == null) return
        val cls = node.className?.toString().orEmpty()
        if (!cls.contains("Button", ignoreCase = true) && !cls.contains("EditText", ignoreCase = true) && !node.isEditable) {
            val txt = node.text?.toString()?.trim().orEmpty()
            if (txt.isNotEmpty() && txt != editText && !buttonTexts.contains(txt.lowercase())) {
                out.add(txt)
            }
        }
        for (i in 0 until node.childCount) {
            collectTexts(node.getChild(i), buttonTexts, editText, out)
        }
    }
}
