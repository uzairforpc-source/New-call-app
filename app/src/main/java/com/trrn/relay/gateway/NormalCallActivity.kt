package com.trrn.relay.gateway

import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.trrn.relay.protocol.CallState

/**
 * Shown on the Actual phone ONLY when no Actor phone is connected (normal-phone mode),
 * or when the user manually taps the 2-second fallback incoming call notification.
 * Never launched while Actor is connected so the Actual screen stays dark and silent.
 */
class NormalCallActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }

        setContent {
            MaterialTheme {
                val callState by TelecomStateRegistry.callState.collectAsState()
                val activeNumber by TelecomStateRegistry.activeNumber.collectAsState()
                val direction by TelecomStateRegistry.callDirection.collectAsState()
                var muted by remember { mutableStateOf(false) }
                var speaker by remember { mutableStateOf(false) }

                LaunchedEffect(callState) {
                    if (callState == CallState.IDLE || callState == CallState.ENDED || callState == CallState.FAILED) {
                        finish()
                    }
                }

                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color(0xFF0E141B))
                        .padding(horizontal = 28.dp, vertical = 56.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            text = when {
                                callState == CallState.RINGING && direction == "in" -> "Incoming Call"
                                callState == CallState.DIALING -> "Calling..."
                                callState == CallState.ACTIVE -> "On Call"
                                else -> "Call"
                            },
                            color = Color(0xFF9FB0C3),
                            fontSize = 16.sp
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        Text(
                            text = activeNumber?.ifBlank { "Unknown" } ?: "Unknown",
                            color = Color.White,
                            fontSize = 30.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }

                    if (callState == CallState.RINGING && direction == "in") {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceEvenly
                        ) {
                            Button(
                                onClick = {
                                    TelecomStateRegistry.rejectIncomingCall(this@NormalCallActivity)
                                    finish()
                                },
                                shape = CircleShape,
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFDC2626)),
                                modifier = Modifier.size(80.dp)
                            ) {
                                Text("Decline", fontSize = 12.sp, color = Color.White)
                            }
                            Button(
                                onClick = {
                                    TelecomStateRegistry.answerIncomingCall()
                                },
                                shape = CircleShape,
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF16A34A)),
                                modifier = Modifier.size(80.dp)
                            ) {
                                Text("Answer", fontSize = 12.sp, color = Color.White)
                            }
                        }
                    } else {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceEvenly
                            ) {
                                Button(
                                    onClick = {
                                        muted = !muted
                                        TelecomStateRegistry.setMuted(muted)
                                    },
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = if (muted) Color(0xFF2563EB) else Color(0xFF1F2A37)
                                    )
                                ) {
                                    Text(if (muted) "Muted" else "Mute", color = Color.White)
                                }
                                Button(
                                    onClick = {
                                        speaker = !speaker
                                        TelecomStateRegistry.setSpeaker(speaker)
                                    },
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = if (speaker) Color(0xFF2563EB) else Color(0xFF1F2A37)
                                    )
                                ) {
                                    Text(if (speaker) "Speaker On" else "Speaker", color = Color.White)
                                }
                            }
                            Spacer(modifier = Modifier.height(28.dp))
                            Button(
                                onClick = {
                                    TelecomStateRegistry.hangupActiveCall(this@NormalCallActivity, force = true)
                                    finish()
                                },
                                shape = CircleShape,
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFDC2626)),
                                modifier = Modifier.size(80.dp)
                            ) {
                                Text("End", fontSize = 14.sp, color = Color.White)
                            }
                        }
                    }
                }
            }
        }
    }
}
