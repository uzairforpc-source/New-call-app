#!/system/bin/sh
# Runs after boot completes as root (Magisk / KernelSU / APatch)
# Keeps permissions active and auto-starts Simple Call without forcing Default Phone
# (Default Phone switches automatically to Simple Call when iPhone connects,
#  and switches back to the real Phone app when iPhone disconnects.)

MODDIR="${0%/*}"
PKG="com.trrn.relay"

while [ "$(getprop sys.boot_completed)" != "1" ]; do
  sleep 2
done
sleep 6

# Battery optimization & background execution exemptions
dumpsys deviceidle whitelist +"$PKG" >/dev/null 2>&1 || true
am set-standby-bucket "$PKG" active >/dev/null 2>&1 || true
cmd appops set "$PKG" START_FOREGROUND allow >/dev/null 2>&1 || true
cmd appops set "$PKG" RUN_IN_BACKGROUND allow >/dev/null 2>&1 || true
cmd appops set "$PKG" RUN_ANY_IN_BACKGROUND allow >/dev/null 2>&1 || true
cmd appops set "$PKG" WAKE_LOCK allow >/dev/null 2>&1 || true
cmd appops set "$PKG" RECORD_AUDIO allow >/dev/null 2>&1 || true
cmd appops set "$PKG" CALL_PHONE allow >/dev/null 2>&1 || true
cmd appops set "$PKG" SEND_SMS allow >/dev/null 2>&1 || true
cmd appops set "$PKG" RECEIVE_SMS allow >/dev/null 2>&1 || true
cmd appops set "$PKG" WRITE_SETTINGS allow >/dev/null 2>&1 || true
cmd appops set "$PKG" AUTO_REVOKE_PERMISSIONS_IF_UNUSED ignore >/dev/null 2>&1 || true
cmd appops set "$PKG" SCHEDULE_EXACT_ALARM allow >/dev/null 2>&1 || true
cmd appops set "$PKG" USE_FULL_SCREEN_INTENT allow >/dev/null 2>&1 || true

# Disable MediaTek DuraSpeed & Android 14 cached app freezer (prevents XOS 14 / Infinix Note 30 4G from freezing sockets)
settings put global setting.duraspeed.enabled 0 >/dev/null 2>&1 || true
device_config put activity_manager_native_boot use_freezer false >/dev/null 2>&1 || true
cmd appops set "$PKG" SYSTEM_ALERT_WINDOW allow >/dev/null 2>&1 || true
cmd appops set "$PKG" CHANGE_WIFI_STATE allow >/dev/null 2>&1 || true

# Keep Wi-Fi and hotspot interfaces awake and low-latency when screen is locked
settings put global wifi_sleep_policy 2 >/dev/null 2>&1 || true
if command -v iw >/dev/null 2>&1; then
  for IFACE in wlan0 wlan1 ap0; do
    iw dev "$IFACE" set power_save off >/dev/null 2>&1 || true
  done
fi

# Grant required runtime & privileged audio permissions (best-effort)
for PERM in \
  android.permission.RECORD_AUDIO \
  android.permission.MODIFY_AUDIO_SETTINGS \
  android.permission.MODIFY_AUDIO_ROUTING \
  android.permission.MODIFY_AUDIO_SETTINGS_PRIVILEGED \
  android.permission.MODIFY_PHONE_STATE \
  android.permission.READ_PRIVILEGED_PHONE_STATE \
  android.permission.CAPTURE_AUDIO_OUTPUT \
  android.permission.CAPTURE_VOICE_COMMUNICATION_OUTPUT \
  android.permission.CONTROL_INCALL_EXPERIENCE \
  android.permission.WRITE_SECURE_SETTINGS \
  android.permission.READ_PHONE_STATE \
  android.permission.CALL_PHONE \
  android.permission.ANSWER_PHONE_CALLS \
  android.permission.READ_CALL_LOG \
  android.permission.RECEIVE_SMS \
  android.permission.READ_SMS \
  android.permission.SEND_SMS \
  android.permission.READ_CONTACTS \
  android.permission.POST_NOTIFICATIONS \
  android.permission.ACCESS_COARSE_LOCATION \
  android.permission.ACCESS_FINE_LOCATION \
  android.permission.NEARBY_WIFI_DEVICES
do
  pm grant "$PKG" "$PERM" >/dev/null 2>&1 || true
done

# Auto-start the gateway foreground service so Wi-Fi/Hotspot & pairing work right after reboot
am start-foreground-service -n "$PKG/.gateway.GatewayForegroundService" >/dev/null 2>&1 || \
  am startservice -n "$PKG/.gateway.GatewayForegroundService" >/dev/null 2>&1 || true
