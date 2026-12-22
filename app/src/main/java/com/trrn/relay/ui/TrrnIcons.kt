package com.trrn.relay.ui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Phone
import androidx.compose.material.icons.filled.Settings
import androidx.compose.ui.graphics.vector.ImageVector

object TrrnIcons {
    val Call: ImageVector get() = Icons.Filled.Call
    val CallEnd: ImageVector get() = Icons.Filled.Close
    val Backspace: ImageVector get() = Icons.Filled.Clear
    val Dialpad: ImageVector get() = Icons.Filled.Phone
    val History: ImageVector get() = Icons.Filled.List
    val Settings: ImageVector get() = Icons.Filled.Settings
    val Mute: ImageVector get() = Icons.Filled.Lock
    val Speaker: ImageVector get() = Icons.Filled.Notifications
}
