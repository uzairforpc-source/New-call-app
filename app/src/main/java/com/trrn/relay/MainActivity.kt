package com.trrn.relay

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import com.trrn.relay.data.AppPreferences
import com.trrn.relay.gateway.ActualChecklistHelper
import com.trrn.relay.gateway.GatewayDashboardState
import com.trrn.relay.gateway.GatewayForegroundService
import com.trrn.relay.gateway.TelecomStateRegistry
import com.trrn.relay.protocol.AppRole
import com.trrn.relay.protocol.CallState
import com.trrn.relay.terminal.TerminalClient
import com.trrn.relay.ui.GatewayDashboardScreen
import com.trrn.relay.ui.RoleSelectionScreen
import com.trrn.relay.ui.TerminalRootScreen

class MainActivity : ComponentActivity() {
    @Volatile private var activeGatewayService: GatewayForegroundService? = null

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if ((keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP) &&
            TelecomStateRegistry.callState.value == CallState.RINGING &&
            TelecomStateRegistry.callDirection.value == "in"
        ) {
            activeGatewayService?.silenceIncomingRinger(notifyPeer = true, source = "volume button")
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = AppPreferences(this)

        setContent {
            MaterialTheme {
                var selectedRole by remember { mutableStateOf(prefs.getSelectedRole()) }
                var gatewayService by remember { mutableStateOf<GatewayForegroundService?>(null) }

                val permissionLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.RequestMultiplePermissions()
                ) {
                    gatewayService?.refreshChecklist()
                }

                val apkPickerLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.OpenDocument()
                ) { uri ->
                    if (uri != null) {
                        gatewayService?.setStatusNote("Installing update in-place via root...")
                        Thread {
                            val (_, msg) = ActualChecklistHelper.installApkUpdateViaRoot(this@MainActivity, uri)
                            runOnUiThread {
                                gatewayService?.setStatusNote(msg)
                                gatewayService?.refreshChecklist()
                            }
                        }.start()
                    }
                }

                val requestPermissionsForRole = { role: AppRole? ->
                    val perms = buildList {
                        add(Manifest.permission.RECORD_AUDIO)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            add(Manifest.permission.POST_NOTIFICATIONS)
                            add(Manifest.permission.NEARBY_WIFI_DEVICES)
                        }
                        add(Manifest.permission.ACCESS_COARSE_LOCATION)
                        add(Manifest.permission.ACCESS_FINE_LOCATION)
                        if (role == AppRole.GATEWAY) {
                            add(Manifest.permission.READ_PHONE_STATE)
                            add(Manifest.permission.CALL_PHONE)
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                add(Manifest.permission.ANSWER_PHONE_CALLS)
                            }
                            add(Manifest.permission.RECEIVE_SMS)
                            add(Manifest.permission.READ_SMS)
                            add(Manifest.permission.SEND_SMS)
                            add(Manifest.permission.READ_CONTACTS)
                            add(Manifest.permission.READ_CALL_LOG)
                        }
                    }.distinct().toTypedArray()
                    permissionLauncher.launch(perms)
                }

                LaunchedEffect(selectedRole) {
                    if (selectedRole != null) {
                        requestPermissionsForRole(selectedRole)
                    }
                }

                when (selectedRole) {
                    null -> {
                        RoleSelectionScreen { role ->
                            prefs.setSelectedRole(role)
                            selectedRole = role
                        }
                    }

                    AppRole.GATEWAY -> {
                        DisposableEffect(Unit) {
                            val intent = Intent(this@MainActivity, GatewayForegroundService::class.java)
                            ContextCompat.startForegroundService(this@MainActivity, intent)
                            val conn = object : ServiceConnection {
                                override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                                    val svc = (service as? GatewayForegroundService.LocalBinder)?.getService()
                                    gatewayService = svc
                                    activeGatewayService = svc
                                    svc?.refreshChecklist()
                                }

                                override fun onServiceDisconnected(name: ComponentName?) {
                                    gatewayService = null
                                    activeGatewayService = null
                                }
                            }
                            bindService(intent, conn, Context.BIND_AUTO_CREATE)
                            onDispose {
                                activeGatewayService = null
                                runCatching { unbindService(conn) }
                            }
                        }

                        val gwState by (gatewayService?.state?.collectAsState()
                            ?: remember { mutableStateOf(GatewayDashboardState()) })

                        GatewayDashboardScreen(
                            state = gwState,
                            onFixCheckItem = { item ->
                                when (item.id) {
                                    "root" -> {
                                        Thread {
                                            val ok = ActualChecklistHelper.hasRootAccess(forceRecheck = true)
                                            runOnUiThread {
                                                gatewayService?.setStatusNote(
                                                    if (ok) "Root access granted." else "Please allow Root access in your Magisk app, then tap Refresh."
                                                )
                                                gatewayService?.refreshChecklist(forceRootRecheck = true)
                                            }
                                        }.start()
                                    }
                                    "module" -> {
                                        gatewayService?.setStatusNote("Installing System Power Module...")
                                        Thread {
                                            val (_, msg) = ActualChecklistHelper.installHelperModuleViaRoot(this@MainActivity)
                                            runOnUiThread {
                                                gatewayService?.setStatusNote(msg)
                                                gatewayService?.refreshChecklist()
                                            }
                                        }.start()
                                    }
                                    "dialer" -> {
                                        Thread {
                                            val (_, msg) = ActualChecklistHelper.requestDefaultDialerViaRootOrSystem(this@MainActivity)
                                            runOnUiThread {
                                                gatewayService?.setStatusNote(msg)
                                                gatewayService?.refreshChecklist()
                                            }
                                        }.start()
                                    }
                                    "permissions" -> {
                                        requestPermissionsForRole(AppRole.GATEWAY)
                                    }
                                    "wifi" -> {
                                        if (!ActualChecklistHelper.hasWifiAndLocationPermissions(this@MainActivity)) {
                                            requestPermissionsForRole(AppRole.GATEWAY)
                                        } else {
                                            Thread {
                                                val (_, msg) = ActualChecklistHelper.enableWifiViaRootOrSettings(this@MainActivity)
                                                runOnUiThread {
                                                    gatewayService?.setStatusNote(msg)
                                                    gatewayService?.refreshChecklist()
                                                }
                                            }.start()
                                        }
                                    }
                                    "background" -> {
                                        Thread {
                                            ActualChecklistHelper.allowBackgroundViaRootOrSettings(this@MainActivity)
                                            runOnUiThread {
                                                gatewayService?.refreshChecklist()
                                            }
                                        }.start()
                                    }
                                    else -> gatewayService?.refreshChecklist()
                                }
                            },
                            onRecheckAll = {
                                gatewayService?.setStatusNote(null)
                                gatewayService?.refreshChecklist(forceRootRecheck = true)
                            },
                            onResetPairing = { gatewayService?.resetPairingAndPasscode() },
                            onHangupCall = { gatewayService?.hangupActiveCall() },
                            onDismissUssd = { gatewayService?.dismissActiveUssd() },
                            onToggleMuteHardware = { gatewayService?.setMuteActualHardware(it) },
                            onToggleVirtualHeadphone = { gatewayService?.setVirtualHeadphoneEnabled(it) },
                            onToggleMuteAndroidMic = { gatewayService?.setMuteAndroidMicDuringRelay(it) },
                            onCopyAudioDiagnostics = {
                                val report = gatewayService?.getAudioDiagnosticsSummary()
                                    ?: "Start relay service first to inspect hardware mixers."
                                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                cm?.setPrimaryClip(ClipData.newPlainText("Simple Call Audio Diagnostics", report))
                                gatewayService?.setStatusNote("Copied audio mixer diagnostics.")
                            },
                            onSelectSpeakerLeakTestMode = { mode ->
                                gatewayService?.setSpeakerLeakTestMode(mode)
                            },
                            onCopyFullSoundList = {
                                val svc = gatewayService
                                if (svc == null) {
                                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                    cm?.setPrimaryClip(ClipData.newPlainText("Simple Call Sound List", "Start relay service first."))
                                } else {
                                    svc.setStatusNote("Reading your phone's full sound list...")
                                    Thread {
                                        val dump = svc.buildFullAudioDiagnosticsDump()
                                        runOnUiThread {
                                            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                            cm?.setPrimaryClip(ClipData.newPlainText("Simple Call Full Sound List", dump))
                                            svc.setStatusNote("Full sound list copied — paste it in chat.")
                                        }
                                    }.start()
                                }
                            },
                            onToggleAutoNetwork = { gatewayService?.setAutoNetworkRecoveryEnabled(it) },
                            onSaveHotspotConfig = { ssid, pass -> gatewayService?.saveHotspotConfig(ssid, pass) },
                            onInstallApkUpdate = {
                                apkPickerLauncher.launch(arrayOf("application/vnd.android.package-archive", "*/*"))
                            },
                            onUpgradeModule = {
                                gatewayService?.setStatusNote("Upgrading System Power Module...")
                                Thread {
                                    val (_, msg) = ActualChecklistHelper.installHelperModuleViaRoot(this@MainActivity)
                                    runOnUiThread {
                                        gatewayService?.setStatusNote(msg)
                                        gatewayService?.refreshChecklist()
                                    }
                                }.start()
                            },
                            onSwitchRole = {
                                stopService(Intent(this@MainActivity, GatewayForegroundService::class.java))
                                prefs.setSelectedRole(null)
                                selectedRole = null
                            }
                        )
                    }

                    AppRole.TERMINAL -> {
                        val terminalClient = remember { TerminalClient(this@MainActivity) }
                        val uiState by terminalClient.state.collectAsState()

                        LaunchedEffect(Unit) {
                            terminalClient.autoConnect()
                        }

                        DisposableEffect(Unit) {
                            onDispose { terminalClient.disconnect() }
                        }

                        TerminalRootScreen(
                            state = uiState,
                            onDial = { terminalClient.dial(it) },
                            onHangup = { terminalClient.hangup() },
                            onToggleMute = { terminalClient.toggleMute() },
                            onToggleSpeaker = { terminalClient.toggleSpeaker() },
                            onToggleAec = { terminalClient.toggleAec() },
                            onSelectSim = { terminalClient.selectSimSlot(it) },
                            onSubmitPasscode = { terminalClient.submitPasscode(it) },
                            onSearchAgain = { terminalClient.findActualPhoneOnWifiOrHotspot() },
                            onForgetPairedPhone = { terminalClient.forgetPairedPhone() },
                            onSwitchRole = {
                                terminalClient.disconnect()
                                prefs.setSelectedRole(null)
                                selectedRole = null
                            }
                        )
                    }
                }
            }
        }
    }
}
