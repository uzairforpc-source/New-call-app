package com.trrn.relay.gateway

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import com.trrn.relay.MainActivity

/**
 * Headless dial intent handler required by Android ROLE_DIALER so TrrnInCallService
 * can run with IN_CALL_SERVICE_UI=true and keep Actor-relayed calls completely hidden
 * in the background without waking the screen or popping the stock Phone app on top.
 */
class SilentDialerActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // When Actor is NOT connected, forward tel: links to another dialer app or our main UI.
        if (!TelecomStateRegistry.isActorConnected) {
            val data = intent?.data
            if (data != null && data.scheme == "tel") {
                val forward = Intent(Intent.ACTION_DIAL, data).addCategory(Intent.CATEGORY_DEFAULT)
                val target = packageManager.queryIntentActivities(forward, 0)
                    .firstOrNull { it.activityInfo.packageName != packageName }
                if (target != null) {
                    forward.setClassName(target.activityInfo.packageName, target.activityInfo.name)
                    forward.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    runCatching { startActivity(forward) }
                } else {
                    startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
            } else {
                startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        }
        finish()
    }
}
