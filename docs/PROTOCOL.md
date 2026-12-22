# Trrn Relay Wire Protocol Specification (v1)

Trrn Relay adopts the port layout, mDNS service type, and audio relay conventions of `github.com/UserJoo9/Trrn`.

## 1. Transport & Discovery

| Layer | Transport | Port | Purpose |
| :--- | :--- | :--- | :--- |
| Discovery | mDNS / DNS-SD | `5353` | Advertises `_trrn._tcp` on local Wi-Fi subnet |
| Signaling | WebSocket (`ws://`) | `47800` | Handshake, auth, host status, call control, SMS alerts |
| Audio | UDP (AES-256-GCM) | `47804` | Bidirectional 16 kHz 16-bit mono PCM, 20 ms frames |

### mDNS TXT Records (`_trrn._tcp`)

- `id`: Unique Gateway device ID (`trrn-xxxxxxxx`)
- `ip`: Gateway local IPv4 address
- `udp`: UDP audio port (`47804`)
- `v`: Protocol version (`1`)
- `carrier`: Active SIM carrier name
- `hal`: Audio HAL status (`SUPPORTED`, `UNSUPPORTED_TELEPHONY_SINK`, `UNSUPPORTED_VOICE_CALL_SOURCE`, `NO_ROOT_PRIVILEGE`)

## 2. Pairing URI Schema

```text
trrn://pair?id=<deviceId>&name=<deviceName>&ip=<lanIp>&port=47800&token=<authToken>&pin=<6digitPin>&v=1
```

Discovery priority on Terminal:
1. Saved Gateway IP + token/PIN (fastest reconnect)
2. mDNS `_trrn._tcp` scan (auto-connect if 1 Gateway, picker dialog if multiple)
3. Reconnect with exponential backoff: `1s, 2s, 4s, 8s, 16s, 30s` cap.

## 3. WebSocket Signaling Messages (`:47800`)

All messages are UTF-8 JSON objects containing a `type` field.

### Handshake & Auth
- **Gateway -> Terminal (`HELLO`)**: `{ "type": "HELLO", "protocolVersion": 1, "deviceId": "...", "deviceName": "...", "role": "gateway", "timestamp": 1700000000000 }`
- **Terminal -> Gateway (`AUTH`)**: `{ "type": "AUTH", "protocolVersion": 1, "deviceId": "...", "token": "...", "pin": "482910" }`
- **Gateway -> Terminal (`AUTH_OK` | `AUTH_ERROR`)**: Grants `sessionToken` and confirms `udpPort: 47804`, or returns `INVALID_CREDENTIALS`.
- **Gateway -> Terminal (`HOST_STATUS`)**: Reports SIM readiness, root/priv-app permissions, `audioHalStatus`, `audioDiagnostic`, connected terminal count, and current call state.

### Call Flow & Safety
- **Terminal -> Gateway (`DIAL`)**: `{ "type": "DIAL", "deviceId": "...", "number": "+14155550199", "requestId": "req-1" }`
- **Emergency Guard**: Both Terminal and Gateway reject emergency numbers (`911`, `112`, `999`, `000`, `110`, `119`, etc.) with `ERROR { code: "EMERGENCY_NUMBER_BLOCKED" }`.
- **Gateway -> Terminal (`CALL_STATE`)**: Emits `DIALING`, `RINGING`, `ACTIVE`, `ENDED`, or `FAILED`.
- **Gateway -> Terminal (`AUDIO_START` / `AUDIO_STOP`)**: Starts or stops UDP `:47804` streaming when entering/leaving `ACTIVE`.
- **Terminal -> Gateway (`HANGUP`)**: Terminates the active cellular call via Android `TelecomManager` / `InCallService`.
- **Bidirectional (`HEARTBEAT`)**: `{ "type": "HEARTBEAT", "deviceId": "...", "seq": 1, "timestamp": ... }` every 5 seconds.
- **Gateway -> Terminal (`SMS_RECEIVED`)**: `{ "type": "SMS_RECEIVED", "from": "...", "preview": "...", "timestamp": ... }`.

## 4. UDP Audio Packet Format (`:47804`)

- **Payload**: 16,000 Hz, 1 channel (mono), signed 16-bit little-endian PCM, 20 ms per frame = **320 samples (640 bytes)**.
- **Header (12 bytes, big-endian)**:
  - Bytes `0..1`: Magic `0x5452` (`"TR"`)
  - Byte `2`: Protocol version (`0x01`)
  - Byte `3`: Flags (`0x01` = AES-256-GCM encrypted)
  - Bytes `4..7`: `uint32` packet sequence number
  - Bytes `8..11`: `uint32` timestamp (ms)
- **Ciphertext**:
  - Bytes `12..23`: 12-byte random GCM nonce
  - Bytes `24..663`: AES-256-GCM ciphertext of 640-byte PCM frame (AAD = 12-byte header, key = `SHA-256(sessionToken)`)
  - Last 16 bytes: 128-bit GCM authentication tag
