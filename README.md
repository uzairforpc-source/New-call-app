# Trrn Relay — Dual-Role Android Cellular Gateway & Twoyi Terminal

Trrn Relay is a single Android application (plus an interactive web simulator and Node.js mock harness) that implements both sides of a local Wi-Fi cellular relay inspired by [github.com/UserJoo9/Trrn](https://github.com/UserJoo9/Trrn):

- **Gateway Mode (Host)**: Runs on a rooted physical Android phone holding a SIM card. Bridges Android `TelecomManager` / `InCallService` and SMS over WebSocket `:47800` and encrypted UDP `:47804`, advertised via mDNS `_trrn._tcp`.
- **Terminal Mode (Client)**: Runs inside **Twoyi** on an iPhone without root. Presents an iOS-inspired dialpad, recents log, active call screen, and unprivileged `AudioRecord`/`AudioTrack` voice relay with `AcousticEchoCanceler`.

---

## Repository Layout

- `app/` — Kotlin + Jetpack Compose Android project (`com.trrn.relay`)
- `magisk/` — Magisk module template granting `CAPTURE_AUDIO_OUTPUT` and `MODIFY_AUDIO_ROUTING` via `/system/etc/permissions/privapp-permissions-com.trrn.relay.xml`
- `mock/` — Standalone Node.js `mock-gateway.ts` and `mock-terminal.ts` + end-to-end protocol tests
- `docs/PROTOCOL.md` — Wire protocol specification (`:47800` WebSocket + `:47804` encrypted UDP PCM)
- `src/` — Interactive Dual-Role Hardware Simulator & Protocol Console (web preview)

---

## Setup Guide

### 1. Rooted Android Gateway Setup (Phone with SIM)

1. Build the Android APK using Android Studio or `./gradlew assembleRelease` (requires Android SDK 35 + JDK 17).
2. Install the app as a privileged system app using Magisk:
   - Place the signed `app-release.apk` at `magisk/system/priv-app/TrrnRelay/TrrnRelay.apk`.
   - Keep `magisk/system/etc/permissions/privapp-permissions-com.trrn.relay.xml` in the module zip.
   - Flash the zip in Magisk Manager and reboot.
3. Launch **Trrn Relay** and select **Gateway Mode**.
4. Grant Runtime Permissions (`PHONE`, `CALL_LOG`, `SMS`, `MICROPHONE`, `NOTIFICATIONS`) and set **Trrn Relay** as an active `InCallService` / companion dialer if required by your ROM.
5. Verify on the **Gateway Dashboard**:
   - **SIM Status**: Shows carrier name and ready state.
   - **Root / Priv-App**: Confirms `CAPTURE_AUDIO_OUTPUT` and `MODIFY_AUDIO_ROUTING`.
   - **Audio HAL Path**: Reports whether `VOICE_CALL` capture and `AudioDeviceInfo.TYPE_TELEPHONY` sink are exposed by your device HAL.

### 2. Twoyi-on-iPhone Terminal Setup (No Root Required)

1. Install **Twoyi** (rootless Android container) on the carried iPhone and ensure both iPhone and Gateway Android share the same local Wi-Fi subnet (multicast enabled).
2. Sideload the same `TrrnRelay.apk` inside Twoyi.
3. Launch **Trrn Relay** inside Twoyi and select **Terminal Mode**.
4. Grant **Microphone** permission inside Twoyi. (Do **not** grant or expect cellular permissions on iOS; the iPhone acts strictly as a Wi-Fi mic/speaker terminal through Twoyi.)
5. Pair with the Gateway:
   - Tap **Scan Local Subnet** (`_trrn._tcp`) or paste/scan the `trrn://pair?...` QR payload from the Gateway Dashboard and enter the 6-digit PIN.
   - After first pairing, Terminal saves the Gateway IP and token and auto-reconnects with exponential backoff (`1s → 2s → 4s → 8s → 16s → 30s`).

---

## Running Without Hardware (Web Simulator & Node Mock Harness)

### Interactive Web Simulator

Run the web simulator (`npm run dev` on port `3000`) to test Role Selection, iOS-style Terminal Dialpad, Gateway QR/PIN Dashboard, Multi-Gateway `_trrn._tcp` Picker, Emergency Number Blocking, Exponential Backoff Reconnect, and Audio HAL Diagnostics directly in the browser.

### Standalone Node Mock Gateway & Terminal

```bash
# Terminal 1: Start Mock Gateway on ws://127.0.0.1:47800 & udp://127.0.0.1:47804
npx tsx mock/mock-gateway.ts

# Terminal 2: Connect Mock Terminal using the printed 6-digit PIN
npx tsx mock/mock-terminal.ts <6-DIGIT-PIN>

# Run automated unit + mock end-to-end tests
npx --yes tsx --test src/protocol/trrnProtocol.test.ts mock/mock-e2e.test.ts
```

---

## Test Plan

1. **First Launch & Role Switching**: Launch app -> choose Gateway or Terminal -> force-close -> relaunch confirms persisted role -> switch role from Settings.
2. **mDNS & Pairing**: Start Gateway -> verify `_trrn._tcp` advertised -> Terminal discovers Gateway -> test wrong PIN (`AUTH_ERROR`) -> test valid 6-digit PIN / QR (`AUTH_OK` + `HOST_STATUS`).
3. **Multi-Gateway Picker**: Advertise 2 mock Gateways -> verify Terminal shows Gateway Picker instead of blindly connecting.
4. **Call Flow & Audio Relay**: Dial `+14155550199` on Terminal -> confirm Gateway logs `DIALING -> RINGING -> ACTIVE` -> verify `AUDIO_START` and bidirectional 16 kHz 20 ms UDP frames -> tap Mute and Speaker -> tap End Call -> verify `AUDIO_STOP` and `ENDED` recorded in Recents.
5. **Emergency Number Safety**: Dial `911` and `112` on Terminal -> verify blocked client-side before transmission AND verified blocked server-side by Gateway if sent raw over WebSocket.
6. **Auto-Reconnect**: Drop Wi-Fi or stop Gateway -> verify Terminal enters `RECONNECTING` with exponential backoff (`1s, 2s, 4s...`) -> restore Gateway -> verify automatic reconnect without manual IP entry.
7. **HAL Diagnostics**: Run Gateway on a device without `TYPE_TELEPHONY` sink -> verify Dashboard clearly reports `UNSUPPORTED_TELEPHONY_SINK` rather than silently failing.

---

## Known Limitations

- **Device-Dependent Gateway Audio HAL (`VOICE_CALL` & `TYPE_TELEPHONY`)**: Android OEM audio HALs differ significantly. Many stock kernels restrict `MediaRecorder.AudioSource.VOICE_CALL` or omit `AudioDeviceInfo.TYPE_TELEPHONY` from `AudioManager.getDevices(GET_DEVICES_OUTPUTS)`. When unsupported, Trrn Relay surfaces explicit HAL diagnostics; hardware workarounds (such as a Qualcomm/MediaTek `tinymix` mixer patch or an external ESP32 Bluetooth HFP bridge as noted in `UserJoo9/Trrn`) are required on those devices.
- **Twoyi Backgrounding on iOS**: iOS suspends backgrounded containers like Twoyi after prolonged idle periods. Keep Twoyi foregrounded during active calls or use local Wi-Fi keepalive.
- **Local Subnet Only**: Signaling (`:47800`) and UDP audio (`:47804`) assume a trusted local Wi-Fi subnet where multicast mDNS (`_trrn._tcp`) is permitted (avoid AP/client isolation).
