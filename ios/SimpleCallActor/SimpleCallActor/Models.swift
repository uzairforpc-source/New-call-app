import Foundation
import CryptoKit
import SwiftUI
import UniformTypeIdentifiers
#if canImport(Copus)
import Copus
#endif

enum ActorConstants {
    static let wsPort: UInt16 = 47800
    static let udpPort: UInt16 = 47804
    static let udpDiscoveryPort: UInt16 = 47805
    static let mirrorPort: UInt16 = 47806
    static let mdnsServiceType = "_trrn._tcp"
    static let protocolVersion = 1
    static let sampleRate: Double = 16000
    static let frameDurationMs: Int = 20
    static let samplesPerFrame: Int = 320
    static let pcmBytesPerFrame: Int = 640
    static let udpMagic: UInt16 = 0x5452 // "TR"
    static let screenMagic: UInt16 = 0x5453 // "TS"
    static let apkUploadMagic: UInt16 = 0x5441 // "TA"
    static let udpHeaderSize: Int = 12
    static let gcmNonceSize: Int = 12
    static let gcmTagSize: Int = 16
}

enum RemoteCallState: String, Codable {
    case idle = "IDLE"
    case dialing = "DIALING"
    case ringing = "RINGING"
    case active = "ACTIVE"
    case ended = "ENDED"
    case failed = "FAILED"
}

enum ActorConnectionState: Equatable {
    case disconnected
    case searching
    case foundNeedsPasscode
    case connecting
    case connected
    case reconnecting
    case wrongPasscode
}

struct SimSlotInfo: Codable, Identifiable, Equatable {
    var id: Int { slotIndex }
    let slotIndex: Int
    let label: String
    let carrier: String
    let ready: Bool
    let signalBars: Int // 0..4 Android signal bars
    let networkType: String?
    let accountId: String?

    static let defaults: [SimSlotInfo] = [
        SimSlotInfo(slotIndex: 0, label: "SIM 1", carrier: "SIM 1", ready: true, signalBars: 4, networkType: "LTE", accountId: nil),
        SimSlotInfo(slotIndex: 1, label: "SIM 2", carrier: "No SIM", ready: false, signalBars: 0, networkType: "", accountId: nil)
    ]
}

struct ContactEntry: Codable, Identifiable, Equatable {
    let id: String
    let name: String
    let phone: String
}

struct SmsMessageEntry: Codable, Identifiable, Equatable {
    let id: String
    let address: String
    let body: String
    let direction: String // "in" or "out"
    let timestamp: Int64
    let simSlot: Int
    var status: String? = "sent" // "sending", "sent", "failed"
    var error: String? = nil
    var requestId: String? = nil
}

struct RecentCallEntry: Codable, Identifiable, Equatable {
    let id: String
    let number: String
    let simSlot: Int
    let durationSec: Int
    let timestamp: String
    var callType: String? = "outgoing" // "incoming", "outgoing", "missed", "rejected"
    var timestampMs: Int64? = nil
}

struct UssdSessionState: Equatable {
    let code: String
    let status: String // "running", "menu", "response", "error", "cancelled"
    let message: String
    let simSlot: Int
    let requestId: String?
    var canReply: Bool = false
    var canCancel: Bool = false
}

struct SavedPeerConfig: Codable, Equatable {
    var deviceId: String
    var deviceName: String
    var authToken: String
    var knownAddresses: [String]
}

struct PeerConfigDocument: FileDocument {
    static var readableContentTypes: [UTType] { [.json] }

    var text: String

    init(text: String = "") {
        self.text = text
    }

    init(configuration: ReadConfiguration) throws {
        guard let data = configuration.file.regularFileContents,
              let str = String(data: data, encoding: .utf8) else {
            throw CocoaError(.fileReadCorruptFile)
        }
        self.text = str
    }

    func fileWrapper(configuration: WriteConfiguration) throws -> FileWrapper {
        FileWrapper(regularFileWithContents: Data(text.utf8))
    }
}

struct DetectedOtp: Identifiable, Equatable {
    let id: String
    let code: String
    let brand: String
    let sender: String
    let timestamp: Int64
    let copiedAutomatically: Bool
}

enum AppBadgeMode: String, CaseIterable, Identifiable {
    case combined = "combined"
    case messagesOnly = "messages_only"
    case off = "off"

    var id: String { rawValue }

    var label: String {
        switch self {
        case .combined: return "Messages + Missed Calls"
        case .messagesOnly: return "Messages Only"
        case .off: return "Off"
        }
    }
}

enum RingtonePreset: String, CaseIterable, Identifiable {
    case classic = "classic"
    case marimba = "marimba"
    case chime = "chime"
    case pulse = "pulse"
    case systemDefault = "system_default"
    case custom = "custom"

    var id: String { rawValue }

    var label: String {
        switch self {
        case .classic: return "Classic Dual-Tone"
        case .marimba: return "Marimba"
        case .chime: return "Crystal Chime"
        case .pulse: return "Soft Pulse"
        case .systemDefault: return "iPhone Default"
        case .custom: return "Custom Audio File"
        }
    }

    var soundFileName: String? {
        switch self {
        case .classic: return "trrn_ring.wav"
        case .marimba: return "trrn_ring_marimba.wav"
        case .chime: return "trrn_ring_chime.wav"
        case .pulse: return "trrn_ring_pulse.wav"
        case .systemDefault, .custom: return nil
        }
    }
}

enum SmsTonePreset: String, CaseIterable, Identifiable {
    case glass = "glass"
    case droplet = "droplet"
    case triTone = "tritone"
    case systemDefault = "system_default"
    case silent = "silent"

    var id: String { rawValue }

    var label: String {
        switch self {
        case .glass: return "Glass Chime"
        case .droplet: return "Droplet"
        case .triTone: return "Tri-Tone"
        case .systemDefault: return "iPhone Default"
        case .silent: return "Silent"
        }
    }

    var soundFileName: String? {
        switch self {
        case .glass: return "trrn_sms.wav"
        case .droplet: return "trrn_sms_droplet.wav"
        case .triTone: return "trrn_sms_tritone.wav"
        case .systemDefault, .silent: return nil
        }
    }
}

enum AppThemeMode: String, CaseIterable, Identifiable {
    case system = "system"
    case light = "light"
    case dark = "dark"

    var id: String { rawValue }

    var label: String {
        switch self {
        case .system: return "System (Auto)"
        case .light: return "Light"
        case .dark: return "Dark"
        }
    }

    var colorScheme: ColorScheme? {
        switch self {
        case .system: return nil
        case .light: return .light
        case .dark: return .dark
        }
    }
}

enum AppAccentTheme: String, CaseIterable, Identifiable {
    case green = "green"
    case blue = "blue"
    case indigo = "indigo"
    case teal = "teal"
    case orange = "orange"
    case rose = "rose"

    var id: String { rawValue }

    var label: String {
        switch self {
        case .green: return "Classic Green"
        case .blue: return "Ocean Blue"
        case .indigo: return "Indigo"
        case .teal: return "Teal"
        case .orange: return "Sunset Orange"
        case .rose: return "Rose"
        }
    }

    var color: Color {
        switch self {
        case .green: return Color(red: 0.20, green: 0.78, blue: 0.35)
        case .blue: return Color(red: 0.00, green: 0.48, blue: 1.00)
        case .indigo: return Color(red: 0.35, green: 0.34, blue: 0.84)
        case .teal: return Color(red: 0.08, green: 0.65, blue: 0.68)
        case .orange: return Color(red: 0.96, green: 0.52, blue: 0.12)
        case .rose: return Color(red: 0.90, green: 0.25, blue: 0.42)
        }
    }

    var deepColor: Color {
        switch self {
        case .green: return Color(red: 0.08, green: 0.50, blue: 0.24)
        case .blue: return Color(red: 0.00, green: 0.34, blue: 0.78)
        case .indigo: return Color(red: 0.24, green: 0.22, blue: 0.66)
        case .teal: return Color(red: 0.05, green: 0.46, blue: 0.50)
        case .orange: return Color(red: 0.76, green: 0.36, blue: 0.06)
        case .rose: return Color(red: 0.70, green: 0.14, blue: 0.30)
        }
    }
}

enum IncomingVibratePattern: String, CaseIterable, Identifiable {
    case longCall = "long_call"
    case classic = "classic"
    case heartbeat = "heartbeat"
    case rapid = "rapid"
    case gentle = "gentle"

    var id: String { rawValue }

    var label: String {
        switch self {
        case .longCall: return "Long Continuous (Default Call)"
        case .classic: return "Classic"
        case .heartbeat: return "Heartbeat"
        case .rapid: return "Rapid"
        case .gentle: return "Gentle"
        }
    }

    var intervalSec: TimeInterval {
        switch self {
        case .longCall: return 1.3
        case .classic: return 1.6
        case .heartbeat: return 1.4
        case .rapid: return 0.95
        case .gentle: return 2.1
        }
    }
}

struct IncomingReplyBubble: Identifiable, Equatable {
    let id: String
    let senderDisplay: String
    let address: String
    let body: String
    let simSlot: Int
    let timestamp: Int64
    let otpCode: String?
    let otpBrand: String?
}

struct SignalingEnvelope: Codable {
    var type: String
    var protocolVersion: Int? = ActorConstants.protocolVersion
    var deviceId: String? = nil
    var deviceName: String? = nil
    var role: String? = nil
    var token: String? = nil
    var pin: String? = nil
    var sessionToken: String? = nil
    var number: String? = nil
    var simSlot: Int? = nil
    var requestId: String? = nil
    var state: String? = nil
    var reason: String? = nil
    var code: String? = nil
    var message: String? = nil
    var udpPort: Int? = nil
    var sampleRate: Int? = nil
    var channels: Int? = nil
    var frameDurationMs: Int? = nil
    var encrypted: Bool? = nil
    var seq: Int64? = nil
    var timestamp: Int64? = nil
    var from: String? = nil
    var to: String? = nil
    var body: String? = nil
    var preview: String? = nil
    var success: Bool? = nil
    var contacts: [ContactEntry]? = nil
    var messages: [SmsMessageEntry]? = nil
    var smsMessage: SmsMessageEntry? = nil
    var callLogs: [RecentCallEntry]? = nil
    var direction: String? = nil // "in" or "out"
    var ussdCode: String? = nil
    var canReply: Bool? = nil
    var canCancel: Bool? = nil
    var ssid: String? = nil
    var simReady: Bool? = nil
    var simCarrier: String? = nil
    var simSlots: [SimSlotInfo]? = nil
    var activeSimSlot: Int? = nil
    var rootGranted: Bool? = nil
    var captureAudioOutput: Bool? = nil
    var modifyAudioRouting: Bool? = nil
    var audioHalStatus: String? = nil
    var audioDiagnostic: String? = nil
    var localIp: String? = nil
    var knownAddresses: [String]? = nil
    var connectedTerminals: Int? = nil
    var activeNumber: String? = nil
    var sinceTimestamp: Int64? = nil
    var isDelta: Bool? = nil
    var dtmfDigit: String? = nil
    var isOnHold: Bool? = nil
    var waitingNumber: String? = nil
    var waitingRequestId: String? = nil
    var waitingSimSlot: Int? = nil
    var recording: Bool? = nil
    var recordingId: String? = nil
    var recordings: [CallRecordingEntry]? = nil
    var recordingBase64: String? = nil
    var deliveryStatus: String? = nil
    var messageId: String? = nil
    var blockedNumber: String? = nil
    var blockedNumbers: [String]? = nil
    var codec: String? = nil
    var udpSessionKey: String? = nil
    var securityHardened: Bool? = nil
    var mobileDataEnabled: Bool? = nil
    var dataSimSlot: Int? = nil
    var hotspotEnabled: Bool? = nil
    var hotspotSsid: String? = nil
    var hotspotPassword: String? = nil
    var wifiEnabled: Bool? = nil
    var bluetoothEnabled: Bool? = nil
    var airplaneModeEnabled: Bool? = nil
    var flashlightEnabled: Bool? = nil
    var ringerMode: String? = nil
    var batteryPercent: Int? = nil
    var batteryCharging: Bool? = nil
    var screenOn: Bool? = nil
    var controlAction: String? = nil
    var controlValue: String? = nil
    var screenQuality: String? = nil
    var mirrorActive: Bool? = nil
    var mirrorPort: Int? = nil
    var screenWidth: Int? = nil
    var screenHeight: Int? = nil
    var touchAction: String? = nil
    var touchX: Double? = nil
    var touchY: Double? = nil
    var touchEndX: Double? = nil
    var touchEndY: Double? = nil
    var touchDurationMs: Int? = nil
    var keyAction: String? = nil
    var inputText: String? = nil
    var appVersionName: String? = nil
    var appVersionCode: Int64? = nil
    var apkFileName: String? = nil
    var apkPackageName: String? = nil
    var apkSizeBytes: Int64? = nil
    var apkSha256: String? = nil
    var apkProgress: Double? = nil
    var captureTag: String? = nil
    var diagInCall: Bool? = nil
    var diagChunkIndex: Int? = nil
    var diagTotalChunks: Int? = nil
    var diagChunkData: String? = nil
    var diagTotalBytes: Int? = nil
    var diagModel: String? = nil
    var diagMutedSpeakerCount: Int? = nil
    var diagMutedMicCount: Int? = nil
    var diagCallState: String? = nil
}

struct AudioChipSnapshot: Equatable {
    let captureTag: String
    let inCall: Bool
    let callState: String
    let model: String
    let totalBytes: Int
    let mutedSpeakerCount: Int
    let mutedMicCount: Int
    let capturedAt: Date
    let reportText: String
}

struct PlainTextDocument: FileDocument {
    static var readableContentTypes: [UTType] { [.plainText] }

    var text: String

    init(text: String = "") {
        self.text = text
    }

    init(configuration: ReadConfiguration) throws {
        guard let data = configuration.file.regularFileContents,
              let str = String(data: data, encoding: .utf8) else {
            throw CocoaError(.fileReadCorruptFile)
        }
        self.text = str
    }

    func fileWrapper(configuration: WriteConfiguration) throws -> FileWrapper {
        FileWrapper(regularFileWithContents: Data(text.utf8))
    }
}

enum AudioChipReportBuilder {
    static func suggestedFilename(idle: AudioChipSnapshot?, inCall: AudioChipSnapshot?) -> String {
        let modelRaw = (inCall?.model ?? idle?.model ?? "Android")
            .replacingOccurrences(of: " ", with: "-")
            .filter { $0.isLetter || $0.isNumber || $0 == "-" || $0 == "_" }
        let safeModel = modelRaw.isEmpty ? "Android" : modelRaw
        let fmt = DateFormatter()
        fmt.dateFormat = "yyyyMMdd-HHmm"
        let stamp = fmt.string(from: Date())
        let tag: String
        if idle != nil && inCall != nil {
            tag = "IdleAndCall"
        } else if inCall != nil {
            tag = "InCall"
        } else {
            tag = "Idle"
        }
        return "SimpleCall-Chip-Report-\(safeModel)-\(tag)-\(stamp).txt"
    }

    static func buildCombinedReport(idle: AudioChipSnapshot?, inCall: AudioChipSnapshot?) -> String {
        let fmt = DateFormatter()
        fmt.dateFormat = "yyyy-MM-dd HH:mm:ss Z"
        var out: [String] = []
        out.append("################################################################")
        out.append("# SIMPLE CALL — COMBINED ANDROID AUDIO CHIP DIAGNOSTIC EXPORT")
        out.append("################################################################")
        out.append("Exported At: \(fmt.string(from: Date()))")
        out.append("Device Model: \(inCall?.model ?? idle?.model ?? "Unknown")")
        out.append("Includes Idle Snapshot: \(idle != nil ? "YES (\(idle!.totalBytes) bytes, \(fmt.string(from: idle!.capturedAt)))" : "NO")")
        out.append("Includes During-Call Snapshot: \(inCall != nil ? "YES (\(inCall!.totalBytes) bytes, \(fmt.string(from: inCall!.capturedAt)), state=\(inCall!.callState))" : "NO")")
        out.append("")

        if let idle, let inCall {
            out.append("================================================================")
            out.append("SECTION 0: AUTOMATIC DIFF (IDLE -> DURING-CALL CHANGES)")
            out.append("================================================================")
            let diffText = computeMixerAndDapmDiff(idleText: idle.reportText, inCallText: inCall.reportText)
            out.append(diffText)
            out.append("")
        }

        if let idle {
            out.append("================================================================")
            out.append("PART 1: BASELINE / IDLE CHIP SNAPSHOT")
            out.append("================================================================")
            out.append(idle.reportText)
            out.append("")
        }

        if let inCall {
            out.append("================================================================")
            out.append("PART 2: LIVE DURING-CALL CHIP SNAPSHOT")
            out.append("================================================================")
            out.append(inCall.reportText)
            out.append("")
        }

        return out.joined(separator: "\n")
    }

    /// Parses ALSA mixer controls and ASoc DAPM widget lines from both snapshots and highlights
    /// every control that changed value or power state when the cellular call went active.
    static func computeMixerAndDapmDiff(idleText: String, inCallText: String) -> String {
        let idleMix = extractMixerControls(from: idleText)
        let callMix = extractMixerControls(from: inCallText)
        let idleDapm = extractDapmStates(from: idleText)
        let callDapm = extractDapmStates(from: inCallText)

        var lines: [String] = []
        lines.append("--- Changed ALSA Mixer Controls (tinymix / amixer) ---")
        var mixChanges = 0
        for key in Set(idleMix.keys).union(callMix.keys).sorted() {
            let v1 = idleMix[key] ?? "<absent>"
            let v2 = callMix[key] ?? "<absent>"
            if v1 != v2 {
                lines.append("  [\(key)]  IDLE: \(v1)   ==>   CALL: \(v2)")
                mixChanges += 1
            }
        }
        if mixChanges == 0 {
            lines.append("  (No mixer control differences detected, or phone was not in an active call during Part 2.)")
        } else {
            lines.append("  Total changed mixer controls: \(mixChanges)")
        }

        lines.append("")
        lines.append("--- Changed ASoc DAPM Power Widgets ---")
        var dapmChanges = 0
        for key in Set(idleDapm.keys).union(callDapm.keys).sorted() {
            let v1 = idleDapm[key] ?? "<absent>"
            let v2 = callDapm[key] ?? "<absent>"
            if v1 != v2 {
                lines.append("  [\(key)]  IDLE: \(v1)   ==>   CALL: \(v2)")
                dapmChanges += 1
            }
        }
        if dapmChanges == 0 {
            lines.append("  (No DAPM widget state changes detected.)")
        } else {
            lines.append("  Total changed DAPM widgets: \(dapmChanges)")
        }

        return lines.joined(separator: "\n")
    }

    private static func extractMixerControls(from text: String) -> [String: String] {
        var result: [String: String] = [:]
        var inMixerSection = false
        var currentCard = "c0"
        let pattern = #"^\s*\d+\s+(BOOL|INT|ENUM)\s+\d+\s+(.+?)\s{2,}(.+?)\s*$"#
        guard let regex = try? NSRegularExpression(pattern: pattern) else { return result }

        for rawLine in text.split(separator: "\n", omittingEmptySubsequences: false) {
            let line = String(rawLine)
            if line.contains("SECTION: 3. FULL HARDWARE MIXER CONTROLS") {
                inMixerSection = true
                continue
            }
            if inMixerSection && line.contains("SECTION: 4.") {
                break
            }
            guard inMixerSection else { continue }
            if line.hasPrefix("### Card ") {
                let cardNum = line.replacingOccurrences(of: "### Card ", with: "")
                    .replacingOccurrences(of: "###", with: "")
                    .trimmingCharacters(in: .whitespaces)
                currentCard = "c\(cardNum)"
                continue
            }
            let ns = line as NSString
            let range = NSRange(location: 0, length: ns.length)
            if let m = regex.firstMatch(in: line, range: range), m.numberOfRanges >= 4 {
                let name = ns.substring(with: m.range(at: 2)).trimmingCharacters(in: .whitespaces)
                let val = ns.substring(with: m.range(at: 3)).trimmingCharacters(in: .whitespaces)
                result["\(currentCard):\(name)"] = val
            }
        }
        return result
    }

    private static func extractDapmStates(from text: String) -> [String: String] {
        var result: [String: String] = [:]
        var currentFile = ""
        var inDapm = false
        for rawLine in text.split(separator: "\n", omittingEmptySubsequences: false) {
            let line = String(rawLine)
            if line.contains("--- ASoc DAPM Power Widgets") {
                inDapm = true
                continue
            }
            if inDapm && line.contains("SECTION: 3.") {
                break
            }
            guard inDapm else { continue }
            if line.hasPrefix(">>> DAPM_FILE:") {
                currentFile = line
                    .replacingOccurrences(of: ">>> DAPM_FILE:", with: "")
                    .replacingOccurrences(of: "<<<", with: "")
                    .trimmingCharacters(in: .whitespaces)
                continue
            }
            if line.contains(": On ") || line.contains(": Off ") || line.hasSuffix(": On") || line.hasSuffix(": Off") {
                let parts = line.split(separator: ":", maxSplits: 1)
                if parts.count == 2 {
                    let widget = parts[0].trimmingCharacters(in: .whitespaces)
                    let state = parts[1].trimmingCharacters(in: .whitespaces)
                    let shortFile = currentFile.split(separator: "/").last.map(String.init) ?? "dapm"
                    result["\(shortFile):\(widget)"] = state
                }
            }
        }
        return result
    }
}

struct StagedApkUpdateInfo: Equatable {
    let requestId: String
    let fileName: String
    let packageName: String
    let versionName: String
    let versionCode: Int64
    let sizeBytes: Int64
    let currentVersionName: String?
    let currentVersionCode: Int64?
}

struct RemoteDeviceState: Equatable {
    var mobileDataEnabled: Bool = false
    var dataSimSlot: Int = 0
    var hotspotEnabled: Bool = false
    var hotspotSsid: String = ""
    var hotspotPassword: String = ""
    var wifiEnabled: Bool = false
    var bluetoothEnabled: Bool = false
    var airplaneModeEnabled: Bool = false
    var flashlightEnabled: Bool = false
    var ringerMode: String = "normal"
    var batteryPercent: Int = -1
    var batteryCharging: Bool = false
    var screenOn: Bool = true
    var lastStatusMessage: String? = nil
    var lastStatusOk: Bool = true
    var lastUpdatedAt: Date? = nil
}

struct CallRecordingEntry: Codable, Identifiable, Equatable {
    let id: String
    let number: String
    let direction: String
    let durationSec: Int
    let sizeBytes: Int64
    let timestampMs: Int64
}

enum T9SearchHelper {
    static func lettersToDigits(_ text: String) -> String {
        var out = ""
        out.reserveCapacity(text.count)
        for ch in text.lowercased() {
            switch ch {
            case "a", "b", "c": out.append("2")
            case "d", "e", "f": out.append("3")
            case "g", "h", "i": out.append("4")
            case "j", "k", "l": out.append("5")
            case "m", "n", "o": out.append("6")
            case "p", "q", "r", "s": out.append("7")
            case "t", "u", "v": out.append("8")
            case "w", "x", "y", "z": out.append("9")
            case "0"..."9": out.append(ch)
            default: break
            }
        }
        return out
    }

    static func matchScore(query: String, name: String, phone: String) -> Int? {
        let qDigits = query.filter { "0123456789".contains($0) }
        if qDigits.isEmpty { return nil }
        let pDigits = phone.filter { "0123456789".contains($0) }

        if pDigits.hasPrefix(qDigits) { return 0 }
        // Match Pakistani/international numbers ignoring leading +92 / 0
        let localP = pDigits.hasPrefix("92") ? "0" + pDigits.dropFirst(2) : pDigits
        if localP.hasPrefix(qDigits) { return 1 }

        let nameWords = name.lowercased().split(whereSeparator: { !$0.isLetter && !$0.isNumber })
        for word in nameWords {
            let t9Word = lettersToDigits(String(word))
            if t9Word.hasPrefix(qDigits) { return 2 }
        }

        let t9Full = lettersToDigits(name)
        if t9Full.contains(qDigits) { return 3 }
        if pDigits.contains(qDigits) { return 4 }
        return nil
    }
}

enum ImaAdpcmCodec {
    private static let indexTable: [Int] = [
        -1, -1, -1, -1, 2, 4, 6, 8,
        -1, -1, -1, -1, 2, 4, 6, 8
    ]

    private static let stepTable: [Int] = [
        7, 8, 9, 10, 11, 12, 13, 14, 16, 17,
        19, 21, 23, 25, 28, 31, 34, 37, 41, 45,
        50, 55, 60, 66, 73, 80, 88, 97, 107, 118,
        130, 143, 157, 173, 190, 209, 230, 253, 279, 307,
        337, 371, 408, 449, 494, 544, 598, 658, 724, 796,
        876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066,
        2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871, 5358,
        5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899,
        15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767
    ]

    static func encode(_ pcm: Data) -> Data {
        let sampleCount = pcm.count / 2
        guard sampleCount > 0 else { return Data() }
        let bytes = [UInt8](pcm)
        var out = [UInt8](repeating: 0, count: 4 + ((sampleCount + 1) / 2))

        var predictor = Int(Int16(bitPattern: (UInt16(bytes[1]) << 8) | UInt16(bytes[0])))
        var stepIndex = 0
        out[0] = UInt8(predictor & 0xFF)
        out[1] = UInt8((predictor >> 8) & 0xFF)
        out[2] = UInt8(stepIndex)
        out[3] = 0

        var outIdx = 4
        var highNibble = false
        var packed = 0

        for i in 0..<sampleCount {
            let sample = Int(Int16(bitPattern: (UInt16(bytes[i * 2 + 1]) << 8) | UInt16(bytes[i * 2])))
            var diff = sample - predictor
            var sign = 0
            if diff < 0 {
                sign = 8
                diff = -diff
            }
            let step = stepTable[stepIndex]
            var delta = 0
            var vpDiff = step >> 3
            if diff >= step { delta |= 4; diff -= step; vpDiff += step }
            let step2 = step >> 1
            if diff >= step2 { delta |= 2; diff -= step2; vpDiff += step2 }
            let step4 = step >> 2
            if diff >= step4 { delta |= 1; vpDiff += step4 }

            predictor = sign != 0 ? (predictor - vpDiff) : (predictor + vpDiff)
            if predictor > 32767 { predictor = 32767 }
            if predictor < -32768 { predictor = -32768 }

            let code = (delta | sign) & 0x0F
            stepIndex = max(0, min(88, stepIndex + indexTable[code]))

            if !highNibble {
                packed = code
                highNibble = true
            } else {
                out[outIdx] = UInt8(packed | (code << 4))
                outIdx += 1
                highNibble = false
            }
        }
        if highNibble && outIdx < out.count {
            out[outIdx] = UInt8(packed)
        }
        return Data(out)
    }

    static func decode(_ adpcm: Data, expectedSamples: Int = ActorConstants.samplesPerFrame) -> Data {
        guard adpcm.count >= 4 else { return Data() }
        let bytes = [UInt8](adpcm)
        var predictor = Int(Int16(bitPattern: (UInt16(bytes[1]) << 8) | UInt16(bytes[0])))
        var stepIndex = max(0, min(88, Int(bytes[2])))
        let maxSamples = (bytes.count - 4) * 2
        let sampleCount = min(expectedSamples, maxSamples)
        var pcm = [UInt8](repeating: 0, count: sampleCount * 2)

        for i in 0..<sampleCount {
            let packed = Int(bytes[4 + (i / 2)])
            let code = (i & 1) == 0 ? (packed & 0x0F) : (packed >> 4)
            let step = stepTable[stepIndex]

            var vpDiff = step >> 3
            if (code & 4) != 0 { vpDiff += step }
            if (code & 2) != 0 { vpDiff += step >> 1 }
            if (code & 1) != 0 { vpDiff += step >> 2 }

            predictor = (code & 8) != 0 ? (predictor - vpDiff) : (predictor + vpDiff)
            if predictor > 32767 { predictor = 32767 }
            if predictor < -32768 { predictor = -32768 }

            stepIndex = max(0, min(88, stepIndex + indexTable[code]))

            pcm[i * 2] = UInt8(predictor & 0xFF)
            pcm[i * 2 + 1] = UInt8((predictor >> 8) & 0xFF)
        }
        return Data(pcm)
    }
}

enum EmergencyGuard {
    private static let emergencyNumbers: Set<String> = [
        "911", "112", "999", "000", "110", "111", "118", "119",
        "100", "101", "102", "103", "104", "108", "190", "192", "193",
        "995", "997", "998"
    ]

    static func sanitize(_ raw: String) -> String {
        raw.filter { "0123456789+*#".contains($0) }
    }

    /// Preserves alphanumeric/system SMS sender IDs (e.g. "JazzCash", "HBL", "SYSTEM")
    /// while stripping control/newline characters, or sanitizes numeric phone recipients.
    static func sanitizeSmsRecipient(_ raw: String) -> String {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return "" }
        if trimmed.contains(where: { $0.isLetter }) {
            return String(trimmed.unicodeScalars.filter { !CharacterSet.controlCharacters.contains($0) })
                .trimmingCharacters(in: .whitespacesAndNewlines)
        }
        let cleaned = sanitize(trimmed)
        return cleaned.isEmpty ? trimmed : cleaned
    }

    static func isUssdCode(_ raw: String) -> Bool {
        let cleaned = sanitize(raw)
        guard cleaned.count >= 3 else { return false }
        guard let first = cleaned.first, (first == "*" || first == "#"), cleaned.last == "#" else {
            return false
        }
        return true
    }

    static func isEmergencyNumber(_ raw: String) -> Bool {
        let digits = raw.filter(\.isNumber)
        guard !digits.isEmpty else { return false }
        if emergencyNumbers.contains(digits) { return true }
        if digits.count <= 5 && (digits.hasSuffix("911") || digits.hasSuffix("112") || digits.hasSuffix("999")) {
            let prefix = String(digits.dropLast(3))
            return ["", "0", "1", "9", "01", "00"].contains(prefix)
        }
        return false
    }
}

final class OpusCodec {
    private let sampleRate: Int32
    private let channels: Int32
    private let frameSamples: Int32
    private let encLock = NSLock()
    private let decLock = NSLock()

    #if canImport(Copus)
    private var encoder: OpaquePointer?
    private var decoder: OpaquePointer?
    private var encPcm: [Int16]
    private var encOut: [UInt8]
    private var decPcm: [Int16]
    #endif

    init(
        sampleRate: Int32 = Int32(ActorConstants.sampleRate),
        channels: Int32 = 1,
        frameSamples: Int32 = Int32(ActorConstants.samplesPerFrame)
    ) {
        self.sampleRate = sampleRate
        self.channels = channels
        self.frameSamples = frameSamples
        #if canImport(Copus)
        self.encPcm = [Int16](repeating: 0, count: Int(frameSamples * channels))
        self.encOut = [UInt8](repeating: 0, count: 1275)
        self.decPcm = [Int16](repeating: 0, count: 960 * Int(channels))

        var encErr: Int32 = 0
        self.encoder = opus_encoder_create(sampleRate, channels, Int32(OPUS_APPLICATION_VOIP), &encErr)
        if encErr != Int32(OPUS_OK), let ptr = self.encoder {
            opus_encoder_destroy(ptr)
            self.encoder = nil
        }

        var decErr: Int32 = 0
        self.decoder = opus_decoder_create(sampleRate, channels, &decErr)
        if decErr != Int32(OPUS_OK), let ptr = self.decoder {
            opus_decoder_destroy(ptr)
            self.decoder = nil
        }
        #endif
    }

    deinit {
        #if canImport(Copus)
        if let enc = encoder {
            opus_encoder_destroy(enc)
        }
        if let dec = decoder {
            opus_decoder_destroy(dec)
        }
        #endif
    }

    func encode(_ pcmLe: Data) -> Data? {
        #if canImport(Copus)
        let sampleCount = Int(frameSamples * channels)
        guard pcmLe.count == sampleCount * 2 else { return nil }

        encLock.lock()
        defer { encLock.unlock() }
        guard let enc = encoder else { return nil }

        // Explicit byte-level LE read avoids any unaligned pointer cast on Data slices
        pcmLe.withUnsafeBytes { rawBuf in
            for i in 0..<sampleCount {
                let lo = UInt16(rawBuf[i * 2])
                let hi = UInt16(rawBuf[i * 2 + 1]) << 8
                encPcm[i] = Int16(bitPattern: hi | lo)
            }
        }

        let encodedBytes: Int32 = encPcm.withUnsafeBufferPointer { pcmPtr in
            encOut.withUnsafeMutableBufferPointer { outPtr in
                guard let inBase = pcmPtr.baseAddress, let outBase = outPtr.baseAddress else { return -1 }
                return opus_encode(enc, inBase, frameSamples, outBase, Int32(outPtr.count))
            }
        }
        guard encodedBytes > 0 else { return nil }
        return Data(encOut[0..<Int(encodedBytes)])
        #else
        return nil
        #endif
    }

    func decode(_ opusPacket: Data) -> Data {
        #if canImport(Copus)
        guard !opusPacket.isEmpty else { return Data() }

        decLock.lock()
        defer { decLock.unlock() }
        guard let dec = decoder else { return Data() }

        let maxFrameSize = Int32(decPcm.count) / channels
        let decodedSamples: Int32 = opusPacket.withUnsafeBytes { rawBuf in
            let inBuf = rawBuf.bindMemory(to: UInt8.self)
            return decPcm.withUnsafeMutableBufferPointer { outPtr in
                guard let inBase = inBuf.baseAddress, let outBase = outPtr.baseAddress else { return -1 }
                return opus_decode(dec, inBase, Int32(inBuf.count), outBase, maxFrameSize, 0)
            }
        }
        guard decodedSamples > 0 else { return Data() }

        let totalShorts = Int(decodedSamples * channels)
        var out = [UInt8](repeating: 0, count: totalShorts * 2)
        for i in 0..<totalShorts {
            let bits = UInt16(bitPattern: decPcm[i])
            out[i * 2] = UInt8(bits & 0xFF)
            out[i * 2 + 1] = UInt8((bits >> 8) & 0xFF)
        }
        return Data(out)
        #else
        return Data()
        #endif
    }

    /// Synthesizes one smooth 20 ms concealment frame using Opus decoder vocal-tract state.
    func decodeLossConcealment() -> Data {
        #if canImport(Copus)
        decLock.lock()
        defer { decLock.unlock() }
        guard let dec = decoder else { return Data() }

        let decodedSamples: Int32 = decPcm.withUnsafeMutableBufferPointer { outPtr in
            guard let outBase = outPtr.baseAddress else { return -1 }
            return opus_decode(dec, nil, 0, outBase, frameSamples, 0)
        }
        guard decodedSamples > 0 else { return Data() }

        let totalShorts = Int(decodedSamples * channels)
        var out = [UInt8](repeating: 0, count: totalShorts * 2)
        for i in 0..<totalShorts {
            let bits = UInt16(bitPattern: decPcm[i])
            out[i * 2] = UInt8(bits & 0xFF)
            out[i * 2 + 1] = UInt8((bits >> 8) & 0xFF)
        }
        return Data(out)
        #else
        return Data()
        #endif
    }

    func reset() {
        #if canImport(Copus)
        encLock.lock()
        if let enc = encoder {
            _ = opus_encoder_init(enc, sampleRate, channels, Int32(OPUS_APPLICATION_VOIP))
        }
        encLock.unlock()

        decLock.lock()
        if let dec = decoder {
            _ = opus_decoder_init(dec, sampleRate, channels)
        }
        decLock.unlock()
        #endif
    }
}

final class UdpAudioCipher {
    private let key: SymmetricKey
    private let opusCodec = OpusCodec()

    init(authToken: String) {
        let hash = SHA256.hash(data: Data(authToken.utf8))
        self.key = SymmetricKey(data: hash)
    }

    func encryptFrame(
        pcmPayload: Data,
        sequence: UInt32,
        timestampMs: UInt32,
        compressAdpcm: Bool = true,
        useOpus: Bool = true
    ) -> Data? {
        let canCompress = compressAdpcm && pcmPayload.count >= 4 && (pcmPayload.count % 2 == 0)
        let opusPayload: Data? = (useOpus && canCompress && pcmPayload.count == ActorConstants.pcmBytesPerFrame)
            ? opusCodec.encode(pcmPayload)
            : nil
        let wirePayload: Data
        let flags: UInt8
        if let opusPayload {
            wirePayload = opusPayload
            flags = 0x05 // bit 0 = AES-GCM, bit 2 = Opus (RFC 6716)
        } else if canCompress {
            wirePayload = ImaAdpcmCodec.encode(pcmPayload)
            flags = 0x03 // bit 0 = AES-GCM, bit 1 = IMA ADPCM fallback
        } else {
            wirePayload = pcmPayload
            flags = 0x01 // bit 0 = AES-GCM, raw PCM
        }

        var header = Data(capacity: ActorConstants.udpHeaderSize)
        var magicBE = ActorConstants.udpMagic.bigEndian
        var seqBE = sequence.bigEndian
        var tsBE = timestampMs.bigEndian
        header.append(Data(bytes: &magicBE, count: 2))
        header.append(UInt8(ActorConstants.protocolVersion))
        header.append(flags)
        header.append(Data(bytes: &seqBE, count: 4))
        header.append(Data(bytes: &tsBE, count: 4))

        let nonce = AES.GCM.Nonce()
        guard let sealed = try? AES.GCM.seal(wirePayload, using: key, nonce: nonce, authenticating: header) else {
            return nil
        }

        var packet = Data(capacity: ActorConstants.udpHeaderSize + ActorConstants.gcmNonceSize + sealed.ciphertext.count + ActorConstants.gcmTagSize)
        packet.append(header)
        packet.append(contentsOf: nonce)
        packet.append(sealed.ciphertext)
        packet.append(sealed.tag)
        return packet
    }

    func decryptFrame(_ packet: Data) -> (UInt32, Data)? {
        let minLength = ActorConstants.udpHeaderSize + ActorConstants.gcmNonceSize + ActorConstants.gcmTagSize
        guard packet.count >= minLength else { return nil }

        let magic = (UInt16(packet[0]) << 8) | UInt16(packet[1])
        let version = Int(packet[2])
        let flags = packet[3]
        guard magic == ActorConstants.udpMagic, version == ActorConstants.protocolVersion else { return nil }

        let sequence = (UInt32(packet[4]) << 24) | (UInt32(packet[5]) << 16) | (UInt32(packet[6]) << 8) | UInt32(packet[7])
        // Security hardening: reject unencrypted UDP packets
        guard (flags & 0x01) != 0 else { return nil }

        let header = packet.subdata(in: 0..<ActorConstants.udpHeaderSize)
        let nonceStart = ActorConstants.udpHeaderSize
        let nonceEnd = nonceStart + ActorConstants.gcmNonceSize
        let tagStart = packet.count - ActorConstants.gcmTagSize
        guard tagStart > nonceEnd else { return nil }

        let nonceData = packet.subdata(in: nonceStart..<nonceEnd)
        let ciphertext = packet.subdata(in: nonceEnd..<tagStart)
        let tag = packet.subdata(in: tagStart..<packet.count)

        guard
            let nonce = try? AES.GCM.Nonce(data: nonceData),
            let sealedBox = try? AES.GCM.SealedBox(nonce: nonce, ciphertext: ciphertext, tag: tag),
            let plaintext = try? AES.GCM.open(sealedBox, using: key, authenticating: header)
        else {
            return nil
        }
        let pcm: Data
        if (flags & 0x04) != 0 {
            pcm = opusCodec.decode(plaintext)
        } else if (flags & 0x02) != 0 {
            pcm = ImaAdpcmCodec.decode(plaintext, expectedSamples: ActorConstants.samplesPerFrame)
        } else {
            pcm = plaintext
        }
        guard !pcm.isEmpty else { return nil }
        return (sequence, pcm)
    }

    func concealFrame() -> Data? {
        let plc = opusCodec.decodeLossConcealment()
        return plc.isEmpty ? nil : plc
    }
}
