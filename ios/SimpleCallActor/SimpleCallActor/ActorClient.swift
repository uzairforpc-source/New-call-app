import Foundation
import Combine
import Darwin
import Network
import AVFoundation
#if canImport(AVFAudio)
import AVFAudio
#endif
import AudioToolbox
import UIKit
import Contacts
import CryptoKit
import Security
import os
#if canImport(ActivityKit)
import ActivityKit
#endif
#if canImport(NetworkExtension)
import NetworkExtension
#endif

private enum PeerConfigKeychain {
    private static let service = "com.trrn.relay.actor.pairing"
    private static let configAccount = "saved_peer_config"
    private static let deviceIdAccount = "actor_device_id"

    static func saveString(_ value: String, account: String) {
        let data = Data(value.utf8)
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account
        ]
        SecItemDelete(query as CFDictionary)
        let addQuery: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
            kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlock,
            kSecValueData as String: data
        ]
        SecItemAdd(addQuery as CFDictionary, nil)
    }

    static func loadString(account: String) -> String? {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
            kSecReturnData as String: true,
            kSecMatchLimit as String: kSecMatchLimitOne
        ]
        var result: AnyObject?
        let status = SecItemCopyMatching(query as CFDictionary, &result)
        guard status == errSecSuccess, let data = result as? Data else { return nil }
        return String(data: data, encoding: .utf8)
    }

    static func delete(account: String) {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account
        ]
        SecItemDelete(query as CFDictionary)
    }

    static func savePeerConfig(_ json: String) {
        guard !json.isEmpty else { return }
        saveString(json, account: configAccount)
    }

    static func loadPeerConfig() -> SavedPeerConfig? {
        guard let raw = loadString(account: configAccount),
              let data = raw.data(using: .utf8),
              let cfg = try? JSONDecoder().decode(SavedPeerConfig.self, from: data),
              !cfg.authToken.isEmpty else {
            return nil
        }
        return cfg
    }

    static func clearPeerConfig() {
        delete(account: configAccount)
    }

    static func saveDeviceId(_ id: String) {
        guard !id.isEmpty else { return }
        saveString(id, account: deviceIdAccount)
    }

    static func loadDeviceId() -> String? {
        loadString(account: deviceIdAccount)
    }
}

enum CallHaptics {
    static var isEnabled: Bool = true

    static func dialStarted() {
        guard isEnabled else { return }
        UIImpactFeedbackGenerator(style: .light).impactOccurred()
    }

    static func callConnected() {
        guard isEnabled else { return }
        UINotificationFeedbackGenerator().notificationOccurred(.success)
    }

    static func callEnded() {
        guard isEnabled else { return }
        let gen = UIImpactFeedbackGenerator(style: .medium)
        gen.impactOccurred()
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.09) {
            guard isEnabled else { return }
            UIImpactFeedbackGenerator(style: .light).impactOccurred()
        }
    }

    static func callFailed() {
        guard isEnabled else { return }
        UINotificationFeedbackGenerator().notificationOccurred(.error)
    }

    static func controlTap() {
        guard isEnabled else { return }
        UISelectionFeedbackGenerator().selectionChanged()
    }
}

@MainActor
final class ActorClient: ObservableObject {
    @Published var isBound: Bool = false
    @Published var connectionState: ActorConnectionState = .searching
    @Published var statusDetail: String = "Looking for your Actual phone on Wi-Fi or Hotspot..."
    @Published var errorBanner: String? = nil

    @Published var callState: RemoteCallState = .idle
    @Published var callDirection: String = "out" // "in" or "out"
    @Published var activeNumber: String = ""
    @Published var callDurationSec: Int = 0
    @Published var muted: Bool = false
    @Published var speakerOn: Bool = false
    @Published var aecEnabled: Bool = true
    @Published var micBoostEnabled: Bool = true
    @Published var callHapticsEnabled: Bool = true
    @Published var vibrateForIncomingCall: Bool = true
    @Published var incomingVibratePattern: IncomingVibratePattern = .longCall
    @Published var ringtonePreset: RingtonePreset = .systemDefault
    @Published var customRingtoneFileName: String? = nil
    @Published var customRingtoneDisplayName: String? = nil
    @Published var smsTonePreset: SmsTonePreset = .glass
    @Published var vibrateForIncomingSms: Bool = true
    @Published var soundStatusMessage: String? = nil
    @Published var isPreviewingRingtone: Bool = false
    @Published var audioStatusNote: String? = nil
    @Published var ussdSession: UssdSessionState? = nil

    @Published var simSlots: [SimSlotInfo] = SimSlotInfo.defaults
    @Published var selectedSimSlot: Int = 0
    @Published var recents: [RecentCallEntry] = []
    @Published var contacts: [ContactEntry] = []
    @Published var smsMessages: [SmsMessageEntry] = []
    @Published var contactStatusMessage: String? = nil
    @Published var unreadMessagesCount: Int = 0
    @Published var missedCallsCount: Int = 0
    @Published var requestedTab: Int? = nil
    @Published var requestedCompose: Bool = false
    @Published var requestedOtpFilter: Bool = false
    @Published var requestedThreadAddress: String? = nil
    @Published var latestOtp: DetectedOtp? = nil
    @Published var activeReplyBubble: IncomingReplyBubble? = nil
    var activeThreadKey: String? = nil
    private var smsMutationEpoch: UInt64 = 0

    @Published var callKitEnabled: Bool = true
    @Published var keepAliveWhileLocked: Bool = true
    @Published var autoCopyOtp: Bool = true
    @Published var badgeMode: AppBadgeMode = .combined
    @Published var appThemeMode: AppThemeMode = .system
    @Published var appAccentTheme: AppAccentTheme = .green
    @Published var isDialCooldown: Bool = false

    @Published var discoveredHostIp: String? = nil
    @Published var manualHostIp: String = ""
    @Published var knownHostAddresses: [String] = []
    @Published var peerDeviceName: String = "Actual Phone"
    @Published var peerDeviceId: String = ""
    @Published var configStatusMessage: String? = nil

    @Published var isSocketAlive: Bool = false
    @Published var isOnHold: Bool = false
    @Published var waitingNumber: String? = nil
    @Published var waitingRequestId: String? = nil
    @Published var isRecording: Bool = false
    @Published var isRingerSilenced: Bool = false
    @Published var recordings: [CallRecordingEntry] = []
    @Published var blockedNumbers: [String] = []
    @Published var pinnedThreadKeys: [String] = []
    @Published var lastReadTimestampByThread: [String: Int64] = [:]
    @Published var manuallyUnreadThreadKeys: Set<String> = []
    @Published var pinnedMessageIdsByThread: [String: String] = [:]
    @Published var micPermissionDenied: Bool = false
    @Published var activeAudioCodec: String = "opus"
    @Published var securityHardened: Bool = true
    @Published var remoteDeviceState: RemoteDeviceState = RemoteDeviceState()
    @Published var deviceControlBusy: Bool = false
    @Published var dataLiveActivityEnabled: Bool = false
    @Published var mirrorFrame: UIImage? = nil
    @Published var mirrorActive: Bool = false
    @Published var mirrorUsingH264: Bool = false
    @Published var mirrorPort: UInt16 = ActorConstants.mirrorPort
    @Published var mirrorQuality: String = "smooth"
    @Published var mirrorResolution: CGSize = CGSize(width: 1080, height: 2400)
    @Published var mirrorFps: Double = 0
    @Published var mirrorStatusMessage: String? = nil
    @Published var androidHotspotSsid: String = ""
    @Published var androidHotspotPassword: String = ""
    @Published var autoJoinHotspotEnabled: Bool = true
    @Published var peerAppVersionName: String = ""
    @Published var peerAppVersionCode: Int64 = 0
    @Published var apkUploadInProgress: Bool = false
    @Published var apkUploadProgress: Double = 0
    @Published var apkUpdateStatus: String? = nil
    @Published var apkUpdateError: Bool = false
    @Published var stagedApkUpdate: StagedApkUpdateInfo? = nil
    @Published var audioChipIdleSnapshot: AudioChipSnapshot? = nil
    @Published var audioChipInCallSnapshot: AudioChipSnapshot? = nil
    @Published var audioChipFetching: Bool = false
    @Published var audioChipFetchProgress: Double = 0
    @Published var audioChipStatusMessage: String? = nil
    @Published var audioChipError: Bool = false
    @Published var audioChipPromptDuringCall: Bool = false
    private var mirrorFrameTimestamps: [CFAbsoluteTime] = []
    private var mirrorHighestDecodedSeq: UInt32 = 0
    private var mirrorLatestIncomingSeq: UInt32 = 0
    private let mirrorDecodeQueue = DispatchQueue(label: "com.trrn.relay.mirror.decode", qos: .userInteractive)
    private let mirrorTcpQueue = DispatchQueue(label: "com.trrn.relay.mirror.tcp", qos: .userInteractive)
    private var mirrorTcpConn: NWConnection? = nil
    private let mirrorTcpBuffer = MirrorTcpFrameBuffer()
    private var mirrorTcpConnected = false
    private let mirrorSeqLock = UnfairLock()
    private var pendingControlOverrides: [String: (reqId: String, expiresAt: Date)] = [:]
    private var lastHotspotJoinAttemptAt: Date = .distantPast
    private var pendingHotspotJoinWhenActive: Bool = false
    private var isJoiningHotspot: Bool = false
    private var apkUploadTask: Task<Void, Never>? = nil
    private var audioChipActiveRequestId: String? = nil
    private var audioChipChunkBuffer: [Int: String] = [:]
    private var audioChipTimeoutTask: Task<Void, Never>? = nil

    var isInCall: Bool {
        callState == .dialing || callState == .ringing || callState == .active
    }

    var isIncomingRinging: Bool {
        callState == .ringing && callDirection == "in"
    }

    var canPlaceCalls: Bool {
        isBound &&
        connectionState == .connected &&
        isSocketAlive &&
        callState == .idle &&
        !isDialCooldown &&
        !pendingHangupOnReconnect
    }

    private let deviceId: String
    private var webSocketTask: URLSessionWebSocketTask?
    private let urlSession: URLSession = {
        let cfg = URLSessionConfiguration.default
        // NEVER set a short timeoutIntervalForResource on a WebSocket URLSession — it kills live sockets!
        cfg.timeoutIntervalForRequest = 60
        cfg.timeoutIntervalForResource = 60 * 60 * 24 * 7
        cfg.waitsForConnectivity = false
        cfg.networkServiceType = .responsiveData
        cfg.multipathServiceType = .none
        cfg.shouldUseExtendedBackgroundIdleMode = true
        cfg.requestCachePolicy = .reloadIgnoringLocalCacheData
        return URLSession(configuration: cfg)
    }()
    private var browser: NWBrowser?
    private var beaconListener: UdpBeaconListener?
    private var discoveryProbeTask: Task<Void, Never>?
    private var connectWatchdogTask: Task<Void, Never>?
    private var connectStartedAt: Date = Date.distantPast
    private var failedHostCooldown: [String: Date] = [:]
    private var pathMonitor: NWPathMonitor?
    private var lastPathSignature: String = ""
    private var heartbeatTask: Task<Void, Never>?
    private var autoSyncTask: Task<Void, Never>?
    private var durationTask: Task<Void, Never>?
    private var reconnectTask: Task<Void, Never>?
    private var audioBridge: IosUdpAudioBridge?
    private let callKit = CallKitManager.shared
    private var activeSessionToken: String?
    private var activeHostAddress: String?
    private var activeRequestId: String?
    private var activeUssdRequestId: String?
    private var cancelledUssdRequestIds: Set<String> = []
    private var ussdTimeoutTask: Task<Void, Never>?
    private var dialCooldownTask: Task<Void, Never>?
    private var hangupRetryTask: Task<Void, Never>?
    private var hangupClearTask: Task<Void, Never>?
    @Published var pendingHangupOnReconnect: Bool = false
    private var pendingHangupRequestId: String?
    private var callStartedAt: Date = Date.distantPast
    private var lastHangupAt: Date = Date.distantPast
    private var lastCallEndedAt: Date = Date.distantPast
    private var lastDialNumber: String = ""
    private var lastDialAt: Date = Date.distantPast
    private var reconnectAttempt: Int = 0
    private var pendingPasscode: String?
    private var isManualUnpair: Bool = false
    private var lastServerResponseAt: Date = Date.distantPast
    private var lastWifiIp: String = ""
    private var consecutiveHeartbeatFailures: Int = 0
    private var activeAudioBridgePort: UInt16? = nil
    private var lastFullSyncAt: Date = .distantPast
    private var smsPersistTask: Task<Void, Never>?
    private var contactsPersistTask: Task<Void, Never>?
    private var recentsPersistTask: Task<Void, Never>?

    private var replyBubbleDismissTask: Task<Void, Never>?
    private var lastWidgetSnapshot: WidgetMessagesSnapshot? = nil
    private var lastControlWidgetSnapshot: WidgetControlSnapshot? = nil
    private var controlCommandObserver: NSObjectProtocol? = nil
    private var controlStateObserver: NSObjectProtocol? = nil
    private var seenSmsKeys: Set<String> = []
    private var seenSmsKeyOrder: [String] = []
    private var hasEverSyncedSms: Bool = false
    private var hasSyncedContactsOnce: Bool = false
    private var pendingManualContactUpdate: Bool = false
    private var pendingPostCallSync: Bool = false
    private var lastSyncedSmsTimestamp: Int64 = 0
    private var lastSyncedCallLogTimestamp: Int64 = 0
    private var seenSmsPersistTask: Task<Void, Never>?

    private let defaults = UserDefaults.standard
    private enum Keys {
        static let deviceId = "actor_device_id"
        static let boundHostIp = "actor_bound_ip"
        static let boundToken = "actor_bound_token"
        static let isBound = "actor_is_bound"
        static let recents = "actor_recents_json"
        static let contacts = "actor_contacts_json"
        static let contactsSyncedOnce = "actor_contacts_synced_once"
        static let sms = "actor_sms_json"
        static let seenSmsKeys = "actor_seen_sms_keys"
        static let hasEverSyncedSms = "actor_has_ever_synced_sms"
        static let lastSyncedSmsTs = "actor_last_synced_sms_ts"
        static let lastSyncedCallLogTs = "actor_last_synced_call_log_ts"
        static let simSlot = "actor_selected_sim"
        static let aecEnabled = "actor_aec_enabled"
        static let micBoostEnabled = "actor_mic_boost_enabled"
        static let callHapticsEnabled = "actor_call_haptics_enabled"
        static let vibrateForIncomingCall = "actor_vibrate_incoming_call"
        static let incomingVibratePattern = "actor_incoming_vibrate_pattern"
        static let ringtonePreset = "actor_ringtone_preset"
        static let customRingtoneFileName = "actor_custom_ringtone_file"
        static let customRingtoneDisplayName = "actor_custom_ringtone_name"
        static let smsTonePreset = "actor_sms_tone_preset"
        static let vibrateForIncomingSms = "actor_vibrate_incoming_sms"
        static let callKitEnabled = "actor_callkit_enabled"
        static let keepAliveWhileLocked = "actor_keep_alive_locked"
        static let autoCopyOtp = "actor_auto_copy_otp"
        static let badgeMode = "actor_badge_mode"
        static let unreadSmsCount = "actor_unread_sms_count"
        static let knownAddresses = "actor_known_addresses"
        static let peerDeviceId = "actor_peer_device_id"
        static let peerDeviceName = "actor_peer_device_name"
        static let blockedNumbers = "actor_blocked_numbers"
        static let pinnedThreads = "actor_pinned_threads"
        static let lastReadByThread = "actor_last_read_by_thread"
        static let manuallyUnreadThreads = "actor_manually_unread_threads"
        static let pinnedMessagesByThread = "actor_pinned_messages_by_thread"
        static let dataLiveActivityEnabled = "actor_data_live_activity"
        static let androidHotspotSsid = "actor_android_hotspot_ssid"
        static let androidHotspotPassword = "actor_android_hotspot_pass"
        static let autoJoinHotspot = "actor_auto_join_hotspot"
        static let appThemeMode = "actor_app_theme_mode"
        static let appAccentTheme = "actor_app_accent_theme"
    }

    init() {
        if let existing = defaults.string(forKey: Keys.deviceId), !existing.isEmpty {
            self.deviceId = existing
            PeerConfigKeychain.saveDeviceId(existing)
        } else if let kcId = PeerConfigKeychain.loadDeviceId(), !kcId.isEmpty {
            defaults.set(kcId, forKey: Keys.deviceId)
            self.deviceId = kcId
        } else {
            let created = "ios-\(UUID().uuidString.prefix(8))"
            defaults.set(created, forKey: Keys.deviceId)
            PeerConfigKeychain.saveDeviceId(created)
            self.deviceId = created
        }

        var boundFlag = defaults.bool(forKey: Keys.isBound)
        var savedToken = defaults.string(forKey: Keys.boundToken) ?? ""
        var savedHost = defaults.string(forKey: Keys.boundHostIp)
        var savedKnown = defaults.stringArray(forKey: Keys.knownAddresses) ?? []
        var savedPeerId = defaults.string(forKey: Keys.peerDeviceId) ?? ""
        var savedPeerName = defaults.string(forKey: Keys.peerDeviceName) ?? "Actual Phone"

        // Automatically recover pairing from iOS Keychain if app was reinstalled cleanly
        if (!boundFlag || savedToken.isEmpty), let kc = PeerConfigKeychain.loadPeerConfig() {
            boundFlag = true
            savedToken = kc.authToken
            savedPeerId = kc.deviceId
            savedPeerName = kc.deviceName.isEmpty ? "Actual Phone" : kc.deviceName
            savedKnown = kc.knownAddresses
            savedHost = savedKnown.first ?? savedHost
            defaults.set(true, forKey: Keys.isBound)
            defaults.set(savedToken, forKey: Keys.boundToken)
            defaults.set(savedPeerId, forKey: Keys.peerDeviceId)
            defaults.set(savedPeerName, forKey: Keys.peerDeviceName)
            defaults.set(savedKnown, forKey: Keys.knownAddresses)
            if let savedHost, !savedHost.isEmpty {
                defaults.set(savedHost, forKey: Keys.boundHostIp)
            }
            self.configStatusMessage = "Restored pairing automatically from iPhone Keychain."
        }

        self.isBound = boundFlag
        self.discoveredHostIp = savedHost
        self.manualHostIp = savedHost ?? ""
        self.knownHostAddresses = savedKnown
        self.peerDeviceId = savedPeerId
        self.peerDeviceName = savedPeerName
        self.selectedSimSlot = defaults.integer(forKey: Keys.simSlot)
        self.blockedNumbers = defaults.stringArray(forKey: Keys.blockedNumbers) ?? []
        self.pinnedThreadKeys = defaults.stringArray(forKey: Keys.pinnedThreads) ?? []
        if let rawLastRead = defaults.dictionary(forKey: Keys.lastReadByThread) as? [String: NSNumber] {
            var mapped: [String: Int64] = [:]
            for (k, v) in rawLastRead { mapped[k] = v.int64Value }
            self.lastReadTimestampByThread = mapped
        }
        if let rawUnread = defaults.stringArray(forKey: Keys.manuallyUnreadThreads) {
            self.manuallyUnreadThreadKeys = Set(rawUnread)
        }
        if let rawPins = defaults.dictionary(forKey: Keys.pinnedMessagesByThread) as? [String: String] {
            self.pinnedMessageIdsByThread = rawPins
        }
        self.dataLiveActivityEnabled = defaults.bool(forKey: Keys.dataLiveActivityEnabled)
        if defaults.object(forKey: Keys.aecEnabled) != nil {
            self.aecEnabled = defaults.bool(forKey: Keys.aecEnabled)
        }
        if defaults.object(forKey: Keys.micBoostEnabled) != nil {
            self.micBoostEnabled = defaults.bool(forKey: Keys.micBoostEnabled)
        }
        if defaults.object(forKey: Keys.callHapticsEnabled) != nil {
            self.callHapticsEnabled = defaults.bool(forKey: Keys.callHapticsEnabled)
        }
        CallHaptics.isEnabled = self.callHapticsEnabled
        if defaults.object(forKey: Keys.vibrateForIncomingCall) != nil {
            self.vibrateForIncomingCall = defaults.bool(forKey: Keys.vibrateForIncomingCall)
        }
        if let rawPat = defaults.string(forKey: Keys.incomingVibratePattern),
           let pat = IncomingVibratePattern(rawValue: rawPat) {
            self.incomingVibratePattern = pat
        }
        if let rawRing = defaults.string(forKey: Keys.ringtonePreset),
           let preset = RingtonePreset(rawValue: rawRing) {
            self.ringtonePreset = preset
        }
        self.customRingtoneFileName = defaults.string(forKey: Keys.customRingtoneFileName)
        self.customRingtoneDisplayName = defaults.string(forKey: Keys.customRingtoneDisplayName)
        if self.ringtonePreset == .custom && !NotificationHelper.shared.customRingtoneExists(fileName: self.customRingtoneFileName) {
            self.ringtonePreset = .systemDefault
            self.customRingtoneFileName = nil
            self.customRingtoneDisplayName = nil
        }
        if let rawSms = defaults.string(forKey: Keys.smsTonePreset),
           let smsPreset = SmsTonePreset(rawValue: rawSms) {
            self.smsTonePreset = smsPreset
        }
        if defaults.object(forKey: Keys.vibrateForIncomingSms) != nil {
            self.vibrateForIncomingSms = defaults.bool(forKey: Keys.vibrateForIncomingSms)
        }
        if defaults.object(forKey: Keys.callKitEnabled) != nil {
            self.callKitEnabled = defaults.bool(forKey: Keys.callKitEnabled)
        }
        if defaults.object(forKey: Keys.keepAliveWhileLocked) != nil {
            self.keepAliveWhileLocked = defaults.bool(forKey: Keys.keepAliveWhileLocked)
        }
        if defaults.object(forKey: Keys.autoCopyOtp) != nil {
            self.autoCopyOtp = defaults.bool(forKey: Keys.autoCopyOtp)
        }
        if let rawMode = defaults.string(forKey: Keys.badgeMode),
           let mode = AppBadgeMode(rawValue: rawMode) {
            self.badgeMode = mode
        }
        if let rawTheme = defaults.string(forKey: Keys.appThemeMode),
           let theme = AppThemeMode(rawValue: rawTheme) {
            self.appThemeMode = theme
        }
        if let rawAccent = defaults.string(forKey: Keys.appAccentTheme),
           let accent = AppAccentTheme(rawValue: rawAccent) {
            self.appAccentTheme = accent
        }
        self.androidHotspotSsid = defaults.string(forKey: Keys.androidHotspotSsid) ?? ""
        self.androidHotspotPassword = defaults.string(forKey: Keys.androidHotspotPassword) ?? ""
        if defaults.object(forKey: Keys.autoJoinHotspot) != nil {
            self.autoJoinHotspotEnabled = defaults.bool(forKey: Keys.autoJoinHotspot)
        }
        self.unreadMessagesCount = defaults.integer(forKey: Keys.unreadSmsCount)
        if let raw = defaults.data(forKey: Keys.recents),
           let decoded = try? JSONDecoder().decode([RecentCallEntry].self, from: raw) {
            self.recents = decoded
        }
        if let raw = defaults.data(forKey: Keys.contacts),
           let decoded = try? JSONDecoder().decode([ContactEntry].self, from: raw) {
            self.contacts = decoded
        }
        self.hasSyncedContactsOnce = defaults.bool(forKey: Keys.contactsSyncedOnce) || !self.contacts.isEmpty
        if !self.contacts.isEmpty && !defaults.bool(forKey: Keys.contactsSyncedOnce) {
            defaults.set(true, forKey: Keys.contactsSyncedOnce)
        }
        if let raw = defaults.data(forKey: Keys.sms),
           let decoded = try? JSONDecoder().decode([SmsMessageEntry].self, from: raw) {
            self.smsMessages = decoded
        }
        if let savedSmsTs = defaults.object(forKey: Keys.lastSyncedSmsTs) as? NSNumber {
            self.lastSyncedSmsTimestamp = savedSmsTs.int64Value
        }
        if let maxLocalSmsTs = self.smsMessages.map(\.timestamp).max(), maxLocalSmsTs > self.lastSyncedSmsTimestamp {
            self.lastSyncedSmsTimestamp = maxLocalSmsTs
        }
        if let savedLogTs = defaults.object(forKey: Keys.lastSyncedCallLogTs) as? NSNumber {
            self.lastSyncedCallLogTimestamp = savedLogTs.int64Value
        }
        if let maxLocalLogTs = self.recents.compactMap(\.timestampMs).max(), maxLocalLogTs > self.lastSyncedCallLogTimestamp {
            self.lastSyncedCallLogTimestamp = maxLocalLogTs
        }
        self.hasEverSyncedSms = defaults.bool(forKey: Keys.hasEverSyncedSms)
        let savedSeen = defaults.stringArray(forKey: Keys.seenSmsKeys) ?? []
        self.seenSmsKeyOrder = savedSeen
        self.seenSmsKeys = Set(savedSeen)
        // Upgrade safety: seed seen keys from existing history so old messages never flood notifications
        if !self.hasEverSyncedSms && !self.smsMessages.isEmpty {
            for msg in self.smsMessages {
                let keys = Self.smsSeenLookupKeys(for: msg)
                if self.seenSmsKeys.insert(keys.id).inserted {
                    self.seenSmsKeyOrder.append(keys.id)
                }
                if self.seenSmsKeys.insert(keys.bucket).inserted {
                    self.seenSmsKeyOrder.append(keys.bucket)
                }
            }
            if self.seenSmsKeyOrder.count > 4000 {
                let dropped = self.seenSmsKeyOrder.count - 4000
                self.seenSmsKeyOrder.removeFirst(dropped)
                self.seenSmsKeys = Set(self.seenSmsKeyOrder)
            }
            self.hasEverSyncedSms = true
            defaults.set(true, forKey: Keys.hasEverSyncedSms)
            defaults.set(self.seenSmsKeyOrder, forKey: Keys.seenSmsKeys)
        }
        // Upgrade safety: seed per-thread read cursor once if never saved so existing history isn't all highlighted unread
        if defaults.object(forKey: Keys.lastReadByThread) == nil && !self.smsMessages.isEmpty {
            var seeded: [String: Int64] = [:]
            for msg in self.smsMessages where msg.direction != "out" {
                let key = Self.threadMatchKey(msg.address)
                guard !key.isEmpty else { continue }
                if msg.timestamp > (seeded[key] ?? 0) {
                    seeded[key] = msg.timestamp
                }
            }
            self.lastReadTimestampByThread = seeded
            persistLastReadByThread()
        }
        self.micPermissionDenied = Self.isMicPermissionDenied()
        recomputeUnreadMessagesCount(syncBadge: false)

        configureNotifications()
        startNetworkPathMonitor()
        startDiscovery()
    }

    nonisolated static func isMicPermissionGranted() -> Bool {
        if #available(iOS 17.0, *) {
            return AVAudioApplication.shared.recordPermission == .granted
        }
        return AVAudioSession.sharedInstance().recordPermission == .granted
    }

    nonisolated static func isMicPermissionDenied() -> Bool {
        if #available(iOS 17.0, *) {
            return AVAudioApplication.shared.recordPermission == .denied
        }
        return AVAudioSession.sharedInstance().recordPermission == .denied
    }

    func ensureMicrophonePermission(completion: ((Bool) -> Void)? = nil) {
        if #available(iOS 17.0, *) {
            switch AVAudioApplication.shared.recordPermission {
            case .granted:
                micPermissionDenied = false
                completion?(true)
            case .denied:
                micPermissionDenied = true
                completion?(false)
            case .undetermined:
                AVAudioApplication.requestRecordPermission { [weak self] granted in
                    DispatchQueue.main.async {
                        self?.micPermissionDenied = !granted
                        completion?(granted)
                    }
                }
            @unknown default:
                micPermissionDenied = true
                completion?(false)
            }
            return
        }
        let session = AVAudioSession.sharedInstance()
        switch session.recordPermission {
        case .granted:
            micPermissionDenied = false
            completion?(true)
        case .denied:
            micPermissionDenied = true
            completion?(false)
        case .undetermined:
            session.requestRecordPermission { [weak self] granted in
                DispatchQueue.main.async {
                    self?.micPermissionDenied = !granted
                    completion?(granted)
                }
            }
        @unknown default:
            micPermissionDenied = true
            completion?(false)
        }
    }

    private func configureNotifications() {
        let helper = NotificationHelper.shared
        helper.configure()
        applyRingtoneToCallKit()
        helper.onAnswerFromNotification = { [weak self] in
            Task { @MainActor in self?.answerIncomingCall() }
        }
        helper.onDeclineFromNotification = { [weak self] in
            Task { @MainActor in self?.rejectIncomingCall() }
        }
        helper.onReplySms = { [weak self] address, body, slot in
            Task { @MainActor in self?.sendSms(to: address, body: body, simSlot: slot) }
        }
        helper.onOpenMessages = { [weak self] address in
            Task { @MainActor in
                guard let self else { return }
                self.requestedTab = 3
                if let address, !address.isEmpty {
                    self.requestedThreadAddress = address
                }
            }
        }
        helper.onOpenRecents = { [weak self] in
            Task { @MainActor in self?.requestedTab = 0 }
        }
        helper.onVolumeSilence = { [weak self] in
            Task { @MainActor in self?.silenceIncomingRinger(notifyPeer: true) }
        }

        callKit.onAnswerCall = { [weak self] _ in
            guard let self else { return }
            self.answerIncomingCall(fromCallKit: true)
        }
        callKit.onEndCall = { [weak self] _ in
            guard let self else { return }
            if self.callState == .ringing && self.callDirection == "in" {
                self.rejectIncomingCall(fromCallKit: true)
            } else if self.callState != .idle {
                self.hangupCall(bypassDebounce: true, fromCallKit: true)
            }
        }
        callKit.onSetMuted = { [weak self] _, isMuted in
            guard let self else { return }
            self.muted = isMuted
            self.audioBridge?.setMuted(isMuted)
        }
        callKit.onSetHeld = { [weak self] _, isHeld in
            guard let self else { return }
            self.setHold(isHeld)
        }
        callKit.onSendDtmf = { [weak self] _, digits in
            guard let self else { return }
            for ch in digits {
                self.sendDtmf(String(ch))
            }
        }
        callKit.onAudioSessionActivated = { [weak self] in
            BackgroundKeepAlive.shared.pauseForCall()
            guard let self, self.callState == .dialing || self.callState == .active else { return }
            self.audioBridge?.ensureEngineRunning(speakerOn: self.speakerOn)
            self.audioBridge?.setMuted(self.muted)
        }
        callKit.onAudioSessionDeactivated = { [weak self] in
            guard let self else { return }
            if self.isBound && self.keepAliveWhileLocked && self.callState == .idle {
                BackgroundKeepAlive.shared.resumeAfterCall()
            }
        }

        BackgroundKeepAlive.shared.setEnabled(isBound && keepAliveWhileLocked)
        registerWidgetControlBridge()
        syncAppBadge()
        syncControlWidgetSnapshot()
    }

    private func registerWidgetControlBridge() {
        SharedControlCommandBridge.shared.registerHandler { [weak self] action, value in
            Task { @MainActor in
                guard let self else { return }
                if self.connectionState == .connected && self.isSocketAlive {
                    self.sendDeviceControl(action: action, value: value, queueIfDisconnected: true)
                } else {
                    SharedWidgetStore.enqueueControlCommand(action: action, value: value)
                    self.applySharedControlStateIfNewer()
                }
            }
        }
        if controlCommandObserver == nil {
            controlCommandObserver = NotificationCenter.default.addObserver(
                forName: Notification.Name("trrnWidgetControlCommand"),
                object: nil,
                queue: .main
            ) { [weak self] _ in
                Task { @MainActor in
                    self?.applySharedControlStateIfNewer()
                    self?.consumePendingWidgetControlCommands()
                }
            }
            CFNotificationCenterAddObserver(
                CFNotificationCenterGetDarwinNotifyCenter(),
                nil,
                { _, _, _, _, _ in
                    NotificationCenter.default.post(name: Notification.Name("trrnWidgetControlCommand"), object: nil)
                },
                SharedControlCommandBridge.darwinNotificationName as CFString,
                nil,
                .deliverImmediately
            )
        }
        if controlStateObserver == nil {
            controlStateObserver = NotificationCenter.default.addObserver(
                forName: Notification.Name("trrnWidgetControlStateUpdated"),
                object: nil,
                queue: .main
            ) { [weak self] _ in
                Task { @MainActor in
                    self?.applySharedControlStateIfNewer()
                }
            }
            CFNotificationCenterAddObserver(
                CFNotificationCenterGetDarwinNotifyCenter(),
                nil,
                { _, _, _, _, _ in
                    NotificationCenter.default.post(name: Notification.Name("trrnWidgetControlStateUpdated"), object: nil)
                },
                SharedControlCommandBridge.stateUpdatedNotificationName as CFString,
                nil,
                .deliverImmediately
            )
        }
    }

    private func applySharedControlStateIfNewer() {
        let shared = SharedWidgetStore.loadControlState()
        let prevTs = lastControlWidgetSnapshot?.updatedAtMs ?? 0
        guard shared.updatedAtMs > prevTs || (shared.updatedAtMs == prevTs && shared != lastControlWidgetSnapshot) else { return }
        lastControlWidgetSnapshot = shared
        var changed = false
        // Mirror optimistic/intent updates into in-app Control tab without echoing back to SharedWidgetStore (prevents feedback loops)
        if remoteDeviceState.mobileDataEnabled != shared.mobileDataEnabled {
            remoteDeviceState.mobileDataEnabled = shared.mobileDataEnabled
            changed = true
        }
        if remoteDeviceState.dataSimSlot != shared.dataSimSlot {
            remoteDeviceState.dataSimSlot = shared.dataSimSlot
            changed = true
        }
        if remoteDeviceState.hotspotEnabled != shared.hotspotEnabled {
            remoteDeviceState.hotspotEnabled = shared.hotspotEnabled
            changed = true
        }
        if remoteDeviceState.wifiEnabled != shared.wifiEnabled {
            remoteDeviceState.wifiEnabled = shared.wifiEnabled
            changed = true
        }
        if remoteDeviceState.bluetoothEnabled != shared.bluetoothEnabled {
            remoteDeviceState.bluetoothEnabled = shared.bluetoothEnabled
            changed = true
        }
        if remoteDeviceState.airplaneModeEnabled != shared.airplaneModeEnabled {
            remoteDeviceState.airplaneModeEnabled = shared.airplaneModeEnabled
            changed = true
        }
        if remoteDeviceState.flashlightEnabled != shared.flashlightEnabled {
            remoteDeviceState.flashlightEnabled = shared.flashlightEnabled
            changed = true
        }
        if remoteDeviceState.ringerMode != shared.ringerMode {
            remoteDeviceState.ringerMode = shared.ringerMode
            changed = true
        }
        if remoteDeviceState.screenOn != shared.screenOn {
            remoteDeviceState.screenOn = shared.screenOn
            changed = true
        }
        if changed {
            syncDataLiveActivityIfNeeded()
        }
    }

    func handleAppBecameActive() {
        micPermissionDenied = Self.isMicPermissionDenied()
        applySharedControlStateIfNewer()
        syncAppBadge()
        syncControlWidgetSnapshot()
        guard isBound else { return }
        if callState == .idle && keepAliveWhileLocked {
            BackgroundKeepAlive.shared.ensureRunningIfEnabled()
        }
        if connectionState == .connected && isSocketAlive {
            sendHeartbeatProbe()
            consumePendingWidgetControlCommands()
            // Only re-sync when stale; live Android observers push changes immediately
            if Date().timeIntervalSince(lastFullSyncAt) > 120 {
                syncAllDataSilently()
            }
        } else if !isManualUnpair {
            if pendingHotspotJoinWhenActive || Self.getLocalWiFiAddress() == nil {
                attemptAutoJoinAndroidHotspot(reason: "app active while disconnected")
            }
            startDiscovery()
        }
    }

    var currentBadgeCount: Int {
        switch badgeMode {
        case .combined: return unreadMessagesCount + missedCallsCount
        case .messagesOnly: return unreadMessagesCount
        case .off: return 0
        }
    }

    func syncAppBadge() {
        defaults.set(unreadMessagesCount, forKey: Keys.unreadSmsCount)
        NotificationHelper.shared.updateBadge(count: currentBadgeCount)
        syncWidgetSnapshot()
    }

    func setBadgeMode(_ mode: AppBadgeMode) {
        badgeMode = mode
        defaults.set(mode.rawValue, forKey: Keys.badgeMode)
        syncAppBadge()
    }

    func syncWidgetSnapshot() {
        var latestByKey: [String: SmsMessageEntry] = [:]
        for msg in smsMessages {
            let key = Self.threadMatchKey(msg.address)
            if let existing = latestByKey[key] {
                if msg.timestamp >= existing.timestamp {
                    latestByKey[key] = msg
                }
            } else {
                latestByKey[key] = msg
            }
        }
        let topThreads = latestByKey.values
            .sorted { $0.timestamp > $1.timestamp }
            .prefix(3)
            .map { msg -> WidgetSmsPreview in
                let code = msg.direction != "out" ? OtpExtractor.extractCode(from: msg.body, sender: msg.address) : nil
                return WidgetSmsPreview(
                    id: msg.id,
                    sender: contactName(for: msg.address) ?? msg.address,
                    address: msg.address,
                    body: msg.body,
                    simSlot: msg.simSlot,
                    timestampMs: msg.timestamp,
                    isOutgoing: msg.direction == "out",
                    otpCode: code
                )
            }

        let snapshot = WidgetMessagesSnapshot(
            unreadSmsCount: unreadMessagesCount,
            missedCallsCount: missedCallsCount,
            isConnected: connectionState == .connected,
            latestOtpCode: latestOtp?.code,
            latestOtpBrand: latestOtp?.brand,
            recentPreviews: Array(topThreads),
            updatedAtMs: Int64(Date().timeIntervalSince1970 * 1000)
        )

        if let prev = lastWidgetSnapshot {
            let same = prev.unreadSmsCount == snapshot.unreadSmsCount &&
                prev.missedCallsCount == snapshot.missedCallsCount &&
                prev.isConnected == snapshot.isConnected &&
                prev.latestOtpCode == snapshot.latestOtpCode &&
                prev.latestOtpBrand == snapshot.latestOtpBrand &&
                prev.recentPreviews == snapshot.recentPreviews
            if same { return }
        }
        lastWidgetSnapshot = snapshot
        SharedWidgetStore.save(snapshot)
    }

    func syncControlWidgetSnapshot(forceReload: Bool = false) {
        let snap = WidgetControlSnapshot(
            isConnected: connectionState == .connected && isSocketAlive,
            peerName: peerDeviceName,
            mobileDataEnabled: remoteDeviceState.mobileDataEnabled,
            dataSimSlot: remoteDeviceState.dataSimSlot,
            hotspotEnabled: remoteDeviceState.hotspotEnabled,
            wifiEnabled: remoteDeviceState.wifiEnabled,
            bluetoothEnabled: remoteDeviceState.bluetoothEnabled,
            airplaneModeEnabled: remoteDeviceState.airplaneModeEnabled,
            flashlightEnabled: remoteDeviceState.flashlightEnabled,
            ringerMode: remoteDeviceState.ringerMode,
            batteryPercent: remoteDeviceState.batteryPercent,
            batteryCharging: remoteDeviceState.batteryCharging,
            screenOn: remoteDeviceState.screenOn,
            updatedAtMs: Int64(Date().timeIntervalSince1970 * 1000)
        )
        if !forceReload, let prev = lastControlWidgetSnapshot {
            let same = prev.isConnected == snap.isConnected &&
                prev.peerName == snap.peerName &&
                prev.mobileDataEnabled == snap.mobileDataEnabled &&
                prev.dataSimSlot == snap.dataSimSlot &&
                prev.hotspotEnabled == snap.hotspotEnabled &&
                prev.wifiEnabled == snap.wifiEnabled &&
                prev.bluetoothEnabled == snap.bluetoothEnabled &&
                prev.airplaneModeEnabled == snap.airplaneModeEnabled &&
                prev.flashlightEnabled == snap.flashlightEnabled &&
                prev.ringerMode == snap.ringerMode &&
                prev.batteryPercent == snap.batteryPercent &&
                prev.batteryCharging == snap.batteryCharging &&
                prev.screenOn == snap.screenOn
            if same { return }
        }
        lastControlWidgetSnapshot = snap
        SharedWidgetStore.saveControlState(snap, reloadWidgets: true)
        syncDataLiveActivityIfNeeded()
    }

    func consumePendingWidgetControlCommands() {
        guard connectionState == .connected && isSocketAlive else { return }
        let pending = SharedWidgetStore.consumePendingCommands()
        for cmd in pending {
            sendDeviceControl(action: cmd.action, value: cmd.value)
        }
    }

    func setDataLiveActivity(enabled: Bool) {
        dataLiveActivityEnabled = enabled
        defaults.set(enabled, forKey: Keys.dataLiveActivityEnabled)
        #if canImport(ActivityKit)
        if #available(iOS 16.2, *) {
            if enabled {
                guard ActivityAuthorizationInfo().areActivitiesEnabled else {
                    dataLiveActivityEnabled = false
                    defaults.set(false, forKey: Keys.dataLiveActivityEnabled)
                    remoteDeviceState.lastStatusMessage = "Enable Live Activities in iPhone Settings → Phone."
                    return
                }
                let state = currentLiveActivityState()
                let existing = Activity<AndroidDataAttributes>.activities
                if existing.isEmpty {
                    let attrs = AndroidDataAttributes(deviceName: peerDeviceName)
                    do {
                        _ = try Activity.request(
                            attributes: attrs,
                            content: .init(state: state, staleDate: nil)
                        )
                        remoteDeviceState.lastStatusMessage = "Notification Panel Data Toggle enabled."
                    } catch {
                        dataLiveActivityEnabled = false
                        defaults.set(false, forKey: Keys.dataLiveActivityEnabled)
                        remoteDeviceState.lastStatusMessage = "Could not start Live Activity: \(error.localizedDescription)"
                    }
                } else {
                    Task {
                        let content = ActivityContent(state: state, staleDate: nil)
                        for act in existing {
                            await act.update(content)
                        }
                    }
                }
            } else {
                let existing = Activity<AndroidDataAttributes>.activities
                Task {
                    for act in existing {
                        await act.end(nil, dismissalPolicy: .immediate)
                    }
                }
                remoteDeviceState.lastStatusMessage = "Notification Panel Data Toggle hidden."
            }
        }
        #endif
    }

    private func syncDataLiveActivityIfNeeded() {
        #if canImport(ActivityKit)
        if #available(iOS 16.2, *) {
            let existing = Activity<AndroidDataAttributes>.activities
            guard !existing.isEmpty else { return }
            let state = currentLiveActivityState()
            Task {
                let content = ActivityContent(state: state, staleDate: nil)
                for act in existing {
                    await act.update(content)
                }
            }
        }
        #endif
    }

    #if canImport(ActivityKit)
    @available(iOS 16.2, *)
    private func currentLiveActivityState() -> AndroidDataAttributes.ContentState {
        AndroidDataAttributes.ContentState(
            isConnected: connectionState == .connected && isSocketAlive,
            mobileDataEnabled: remoteDeviceState.mobileDataEnabled,
            dataSimSlot: remoteDeviceState.dataSimSlot,
            batteryPercent: remoteDeviceState.batteryPercent,
            batteryCharging: remoteDeviceState.batteryCharging,
            wifiEnabled: remoteDeviceState.wifiEnabled,
            hotspotEnabled: remoteDeviceState.hotspotEnabled,
            updatedAtMs: Int64(Date().timeIntervalSince1970 * 1000)
        )
    }
    #endif

    func handleIncomingUrl(_ url: URL) {
        guard url.scheme?.lowercased() == "simplecallphone" else { return }
        let host = (url.host ?? "").lowercased()
        let components = URLComponents(url: url, resolvingAgainstBaseURL: false)
        let toParam = components?.queryItems?.first(where: { $0.name == "to" })?.value?.trimmingCharacters(in: .whitespacesAndNewlines)
        switch host {
        case "messages", "sms":
            requestedOtpFilter = false
            requestedTab = 3
            if let toParam, !toParam.isEmpty {
                requestedThreadAddress = toParam
            }
        case "compose", "newmessage":
            requestedOtpFilter = false
            requestedTab = 3
            requestedCompose = true
            if let toParam, !toParam.isEmpty {
                requestedThreadAddress = toParam
            }
        case "otp":
            requestedOtpFilter = true
            requestedTab = 3
        case "keypad", "dial":
            requestedTab = 2
        case "recents", "calls":
            requestedTab = 0
        case "control":
            requestedTab = 5
            if let action = components?.queryItems?.first(where: { $0.name == "action" })?.value,
               let value = components?.queryItems?.first(where: { $0.name == "value" })?.value,
               !action.isEmpty {
                sendDeviceControl(action: action, value: value)
            }
        default:
            requestedTab = 3
        }
    }

    func handleQuickAction(_ actionType: String) {
        switch actionType {
        case "com.trrn.relay.actor.messages":
            requestedOtpFilter = false
            requestedTab = 3
        case "com.trrn.relay.actor.compose":
            requestedOtpFilter = false
            requestedTab = 3
            requestedCompose = true
        case "com.trrn.relay.actor.keypad":
            requestedTab = 2
        default:
            break
        }
    }

    func pauseReplyBubbleAutoDismiss() {
        replyBubbleDismissTask?.cancel()
        replyBubbleDismissTask = nil
    }

    func dismissReplyBubble() {
        replyBubbleDismissTask?.cancel()
        replyBubbleDismissTask = nil
        activeReplyBubble = nil
    }

    func sendQuickReply(bubble: IncomingReplyBubble, text: String) {
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return }
        sendSms(to: bubble.address, body: trimmed, simSlot: bubble.simSlot)
        let generator = UINotificationFeedbackGenerator()
        generator.notificationOccurred(.success)
        dismissReplyBubble()
    }

    func requestNotificationPermission() {
        NotificationHelper.shared.requestAuthorization()
    }

    func toggleCallKit(_ enabled: Bool) {
        callKitEnabled = enabled
        defaults.set(enabled, forKey: Keys.callKitEnabled)
    }

    func toggleKeepAliveWhileLocked(_ enabled: Bool) {
        keepAliveWhileLocked = enabled
        defaults.set(enabled, forKey: Keys.keepAliveWhileLocked)
        BackgroundKeepAlive.shared.setEnabled(isBound && enabled)
    }

    func toggleAutoCopyOtp(_ enabled: Bool) {
        autoCopyOtp = enabled
        defaults.set(enabled, forKey: Keys.autoCopyOtp)
    }

    func copyOtp(_ code: String) {
        UIPasteboard.general.string = code
        let generator = UINotificationFeedbackGenerator()
        generator.notificationOccurred(.success)
    }

    func dismissLatestOtp() {
        latestOtp = nil
    }

    func shutdown() {
        pathMonitor?.cancel()
        browser?.cancel()
        beaconListener?.stop()
        beaconListener = nil
        discoveryProbeTask?.cancel()
        discoveryProbeTask = nil
        connectWatchdogTask?.cancel()
        connectWatchdogTask = nil
        heartbeatTask?.cancel()
        autoSyncTask?.cancel()
        durationTask?.cancel()
        reconnectTask?.cancel()
        BackgroundKeepAlive.shared.setEnabled(false)
        callKit.reportCallEnded(reason: .remoteEnded)
        NotificationHelper.shared.stopRingtone()
        NotificationHelper.shared.clearIncomingCallNotification()
        closeSocketOnly()
        audioBridge?.stop()
        audioBridge = nil
    }

    func selectSimSlot(_ slot: Int) {
        selectedSimSlot = slot
        defaults.set(slot, forKey: Keys.simSlot)
    }

    func toggleMute() {
        muted.toggle()
        CallHaptics.controlTap()
        audioBridge?.setMuted(muted)
        callKit.requestSetMutedFromApp(muted)
    }

    func toggleSpeaker() {
        speakerOn.toggle()
        CallHaptics.controlTap()
        callKit.isSpeakerOn = speakerOn
        audioBridge?.setSpeaker(speakerOn)
    }

    func toggleAec(_ enabled: Bool) {
        aecEnabled = enabled
        defaults.set(enabled, forKey: Keys.aecEnabled)
        audioBridge?.setAecEnabled(enabled)
    }

    func toggleMicBoost(_ enabled: Bool) {
        micBoostEnabled = enabled
        defaults.set(enabled, forKey: Keys.micBoostEnabled)
        audioBridge?.setMicBoostEnabled(enabled)
    }

    func toggleCallHaptics(_ enabled: Bool) {
        callHapticsEnabled = enabled
        CallHaptics.isEnabled = enabled
        defaults.set(enabled, forKey: Keys.callHapticsEnabled)
        if enabled {
            CallHaptics.controlTap()
        }
    }

    func toggleVibrateForIncomingCall(_ enabled: Bool) {
        vibrateForIncomingCall = enabled
        defaults.set(enabled, forKey: Keys.vibrateForIncomingCall)
        if enabled {
            NotificationHelper.shared.previewVibratePattern(incomingVibratePattern)
        }
    }

    func setIncomingVibratePattern(_ pattern: IncomingVibratePattern) {
        incomingVibratePattern = pattern
        defaults.set(pattern.rawValue, forKey: Keys.incomingVibratePattern)
        if vibrateForIncomingCall {
            NotificationHelper.shared.previewVibratePattern(pattern)
        }
    }

    func previewIncomingVibrate() {
        NotificationHelper.shared.previewVibratePattern(incomingVibratePattern)
    }

    func setRingtonePreset(_ preset: RingtonePreset) {
        if preset == .custom && !NotificationHelper.shared.customRingtoneExists(fileName: customRingtoneFileName) {
            soundStatusMessage = "Import an audio file first to use a custom ringtone."
            return
        }
        ringtonePreset = preset
        defaults.set(preset.rawValue, forKey: Keys.ringtonePreset)
        applyRingtoneToCallKit()
        soundStatusMessage = "Ringtone set to \(preset.label)."
    }

    func applyRingtoneToCallKit() {
        let soundName = NotificationHelper.shared.soundFileNameForCallKit(
            preset: ringtonePreset,
            customFileName: customRingtoneFileName
        )
        callKit.updateRingtoneSound(soundName)
    }

    func togglePreviewRingtone() {
        if isPreviewingRingtone {
            NotificationHelper.shared.stopPreview()
            isPreviewingRingtone = false
            return
        }
        isPreviewingRingtone = true
        NotificationHelper.shared.previewRingtone(
            preset: ringtonePreset,
            customFileName: customRingtoneFileName
        ) { [weak self] in
            Task { @MainActor in
                self?.isPreviewingRingtone = false
            }
        }
    }

    func importCustomRingtone(from url: URL) {
        soundStatusMessage = "Importing audio file..."
        let displayName = url.deletingPathExtension().lastPathComponent
        NotificationHelper.shared.importCustomRingtone(from: url) { [weak self] result in
            Task { @MainActor in
                guard let self else { return }
                switch result {
                case .success(let savedFileName):
                    self.customRingtoneFileName = savedFileName
                    self.customRingtoneDisplayName = displayName.isEmpty ? "Custom Audio" : displayName
                    self.ringtonePreset = .custom
                    self.defaults.set(savedFileName, forKey: Keys.customRingtoneFileName)
                    self.defaults.set(self.customRingtoneDisplayName, forKey: Keys.customRingtoneDisplayName)
                    self.defaults.set(RingtonePreset.custom.rawValue, forKey: Keys.ringtonePreset)
                    self.applyRingtoneToCallKit()
                    self.soundStatusMessage = "Imported \"\(self.customRingtoneDisplayName ?? "Custom Audio")\" (trimmed to max 28s for iOS calls)."
                case .failure(let error):
                    self.soundStatusMessage = "Import failed: \(error.localizedDescription)"
                }
            }
        }
    }

    func removeCustomRingtone() {
        NotificationHelper.shared.stopPreview()
        isPreviewingRingtone = false
        NotificationHelper.shared.removeCustomRingtone()
        customRingtoneFileName = nil
        customRingtoneDisplayName = nil
        defaults.removeObject(forKey: Keys.customRingtoneFileName)
        defaults.removeObject(forKey: Keys.customRingtoneDisplayName)
        if ringtonePreset == .custom {
            ringtonePreset = .systemDefault
            defaults.set(RingtonePreset.systemDefault.rawValue, forKey: Keys.ringtonePreset)
        }
        applyRingtoneToCallKit()
        soundStatusMessage = "Custom ringtone removed. Using \(ringtonePreset.label)."
    }

    func setSmsTonePreset(_ preset: SmsTonePreset) {
        smsTonePreset = preset
        defaults.set(preset.rawValue, forKey: Keys.smsTonePreset)
        NotificationHelper.shared.previewSmsTone(preset: preset)
    }

    func toggleVibrateForIncomingSms(_ enabled: Bool) {
        vibrateForIncomingSms = enabled
        defaults.set(enabled, forKey: Keys.vibrateForIncomingSms)
        if enabled {
            UIImpactFeedbackGenerator(style: .medium).impactOccurred()
        }
    }

    func playDtmfFeedback(_ digit: String) {
        CallHaptics.controlTap()
        let toneMap: [String: SystemSoundID] = [
            "0": 1200, "1": 1201, "2": 1202, "3": 1203,
            "4": 1204, "5": 1205, "6": 1206, "7": 1207,
            "8": 1208, "9": 1209, "*": 1210, "#": 1211
        ]
        if let sid = toneMap[digit] {
            AudioServicesPlaySystemSound(sid)
        }
    }

    func sendDtmf(_ digit: String) {
        playDtmfFeedback(digit)
        guard callState == .active || callState == .dialing else { return }
        sendEnvelope(SignalingEnvelope(type: "DTMF", deviceId: deviceId, dtmfDigit: digit))
    }

    func setHold(_ hold: Bool) {
        isOnHold = hold
        CallHaptics.controlTap()
        sendEnvelope(SignalingEnvelope(type: "HOLD", deviceId: deviceId, isOnHold: hold))
    }

    func toggleHold() {
        setHold(!isOnHold)
    }

    func swapCalls() {
        CallHaptics.controlTap()
        isOnHold = false
        waitingNumber = nil
        waitingRequestId = nil
        sendEnvelope(SignalingEnvelope(type: "SWAP_CALLS", deviceId: deviceId))
    }

    func rejectWaitingCall() {
        CallHaptics.controlTap()
        waitingNumber = nil
        waitingRequestId = nil
        sendEnvelope(SignalingEnvelope(type: "REJECT_WAITING", deviceId: deviceId))
    }

    func toggleRecording() {
        CallHaptics.controlTap()
        if isRecording {
            sendEnvelope(SignalingEnvelope(type: "RECORD_STOP", deviceId: deviceId))
            isRecording = false
        } else {
            sendEnvelope(SignalingEnvelope(type: "RECORD_START", deviceId: deviceId))
            isRecording = true
        }
    }

    func refreshRecordings() {
        sendEnvelope(SignalingEnvelope(type: "RECORDINGS_LIST", deviceId: deviceId))
    }

    func deleteRecording(_ id: String) {
        recordings.removeAll { $0.id == id }
        sendEnvelope(SignalingEnvelope(type: "RECORDING_DELETE", deviceId: deviceId, recordingId: id))
    }

    private func persistLastReadByThread() {
        var box: [String: NSNumber] = [:]
        for (k, v) in lastReadTimestampByThread {
            box[k] = NSNumber(value: v)
        }
        defaults.set(box, forKey: Keys.lastReadByThread)
    }

    private func persistManuallyUnreadThreads() {
        defaults.set(Array(manuallyUnreadThreadKeys), forKey: Keys.manuallyUnreadThreads)
    }

    private func persistPinnedMessages() {
        defaults.set(pinnedMessageIdsByThread, forKey: Keys.pinnedMessagesByThread)
    }

    func threadUnreadCount(address: String) -> Int {
        let key = Self.threadMatchKey(address)
        guard !key.isEmpty else { return 0 }
        let lastRead = lastReadTimestampByThread[key] ?? 0
        var count = 0
        for msg in smsMessages where msg.direction != "out" {
            if Self.threadMatchKey(msg.address) == key && msg.timestamp > lastRead {
                count += 1
            }
        }
        if count == 0 && manuallyUnreadThreadKeys.contains(key) {
            return 1
        }
        return count
    }

    func isThreadUnread(address: String) -> Bool {
        let key = Self.threadMatchKey(address)
        guard !key.isEmpty else { return false }
        if manuallyUnreadThreadKeys.contains(key) { return true }
        let lastRead = lastReadTimestampByThread[key] ?? 0
        return smsMessages.contains { msg in
            msg.direction != "out" && Self.threadMatchKey(msg.address) == key && msg.timestamp > lastRead
        }
    }

    func recomputeUnreadMessagesCount(syncBadge: Bool = true) {
        var unreadByKey: [String: Int] = [:]
        for msg in smsMessages where msg.direction != "out" {
            let key = Self.threadMatchKey(msg.address)
            guard !key.isEmpty else { continue }
            let lastRead = lastReadTimestampByThread[key] ?? 0
            if msg.timestamp > lastRead {
                unreadByKey[key, default: 0] += 1
            }
        }
        for key in manuallyUnreadThreadKeys {
            if unreadByKey[key] == nil {
                unreadByKey[key] = 1
            }
        }
        unreadMessagesCount = unreadByKey.values.reduce(0, +)
        if syncBadge {
            syncAppBadge()
        }
    }

    func setAppThemeMode(_ mode: AppThemeMode) {
        appThemeMode = mode
        defaults.set(mode.rawValue, forKey: Keys.appThemeMode)
    }

    func setAppAccentTheme(_ accent: AppAccentTheme) {
        appAccentTheme = accent
        defaults.set(accent.rawValue, forKey: Keys.appAccentTheme)
    }

    func markThreadRead(address: String) {
        let key = Self.threadMatchKey(address)
        if !key.isEmpty {
            // Only advance the read cursor to an actual synced incoming message timestamp —
            // never to iPhone's local wall-clock `now`, which could hide future Android SMS if clocks skew.
            if let latestIncomingTs = smsMessages
                .filter({ $0.direction != "out" && Self.threadMatchKey($0.address) == key })
                .map(\.timestamp)
                .max() {
                let prev = lastReadTimestampByThread[key] ?? 0
                if latestIncomingTs > prev {
                    lastReadTimestampByThread[key] = latestIncomingTs
                    persistLastReadByThread()
                }
            }
            if manuallyUnreadThreadKeys.remove(key) != nil {
                persistManuallyUnreadThreads()
            }
            recomputeUnreadMessagesCount()
        }
        sendEnvelope(SignalingEnvelope(type: "SMS_MARK_READ", deviceId: deviceId, to: address))
    }

    func markThreadUnread(address: String) {
        let key = Self.threadMatchKey(address)
        guard !key.isEmpty else { return }
        CallHaptics.controlTap()
        manuallyUnreadThreadKeys.insert(key)
        persistManuallyUnreadThreads()
        recomputeUnreadMessagesCount()
    }

    func pinnedMessageId(for address: String) -> String? {
        let key = Self.threadMatchKey(address)
        guard !key.isEmpty else { return nil }
        return pinnedMessageIdsByThread[key]
    }

    func togglePinMessage(id: String, address: String) {
        let key = Self.threadMatchKey(address)
        guard !key.isEmpty else { return }
        CallHaptics.controlTap()
        if pinnedMessageIdsByThread[key] == id {
            pinnedMessageIdsByThread.removeValue(forKey: key)
        } else {
            pinnedMessageIdsByThread[key] = id
        }
        persistPinnedMessages()
    }

    func deleteSms(_ entry: SmsMessageEntry) {
        smsMutationEpoch &+= 1
        smsMessages.removeAll { $0.id == entry.id }
        let key = Self.threadMatchKey(entry.address)
        if !key.isEmpty && pinnedMessageIdsByThread[key] == entry.id {
            pinnedMessageIdsByThread.removeValue(forKey: key)
            persistPinnedMessages()
        }
        persistSms()
        recomputeUnreadMessagesCount()
        sendEnvelope(SignalingEnvelope(type: "SMS_DELETE", deviceId: deviceId, messageId: entry.id))
    }

    func isBlocked(_ raw: String) -> Bool {
        let key = Self.threadMatchKey(raw)
        if key.isEmpty { return false }
        return blockedNumbers.contains { Self.threadMatchKey($0) == key }
    }

    func blockNumber(_ raw: String) {
        let clean = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !clean.isEmpty else { return }
        if !isBlocked(clean) {
            blockedNumbers.insert(clean, at: 0)
            defaults.set(blockedNumbers, forKey: Keys.blockedNumbers)
        }
        sendEnvelope(SignalingEnvelope(type: "BLOCK_NUMBER", deviceId: deviceId, blockedNumber: clean))
    }

    func unblockNumber(_ raw: String) {
        let key = Self.threadMatchKey(raw)
        blockedNumbers.removeAll { Self.threadMatchKey($0) == key }
        defaults.set(blockedNumbers, forKey: Keys.blockedNumbers)
        sendEnvelope(SignalingEnvelope(type: "UNBLOCK_NUMBER", deviceId: deviceId, blockedNumber: raw))
    }

    func isThreadPinned(address: String) -> Bool {
        let key = Self.threadMatchKey(address)
        guard !key.isEmpty else { return false }
        return pinnedThreadKeys.contains(key)
    }

    func togglePinThread(address: String) {
        let key = Self.threadMatchKey(address)
        guard !key.isEmpty else { return }
        CallHaptics.controlTap()
        if let idx = pinnedThreadKeys.firstIndex(of: key) {
            pinnedThreadKeys.remove(at: idx)
        } else {
            pinnedThreadKeys.insert(key, at: 0)
        }
        defaults.set(pinnedThreadKeys, forKey: Keys.pinnedThreads)
    }

    func rememberKnownAddresses(_ incoming: [String]) {
        let combined = incoming + knownHostAddresses
        var seen = Set<String>()
        var cleaned: [String] = []
        for raw in combined {
            let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !trimmed.isEmpty,
                  trimmed != "127.0.0.1",
                  trimmed != "0.0.0.0",
                  !trimmed.hasPrefix("ws://"),
                  !trimmed.hasPrefix("wss://") else { continue }
            if seen.insert(trimmed).inserted {
                cleaned.append(trimmed)
            }
        }
        cleaned.sort { a, b in
            func rank(_ s: String) -> Int {
                if s.hasPrefix("192.168.") { return 0 }
                if s.hasPrefix("172.20.10.") { return 1 }
                if s.hasPrefix("10.") { return 2 }
                return 3
            }
            return rank(a) < rank(b)
        }
        let capped = Array(cleaned.prefix(12))
        if capped != knownHostAddresses {
            knownHostAddresses = capped
            defaults.set(capped, forKey: Keys.knownAddresses)
            persistPeerConfigToKeychain()
        }
    }

    func persistPeerConfigToKeychain() {
        guard isBound, let token = defaults.string(forKey: Keys.boundToken), !token.isEmpty else { return }
        let json = exportPeerConfigJson()
        if !json.isEmpty {
            PeerConfigKeychain.savePeerConfig(json)
        }
        PeerConfigKeychain.saveDeviceId(deviceId)
    }

    func exportPeerConfigJson() -> String {
        let cfg = SavedPeerConfig(
            deviceId: peerDeviceId,
            deviceName: peerDeviceName,
            authToken: defaults.string(forKey: Keys.boundToken) ?? "",
            knownAddresses: knownHostAddresses
        )
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.prettyPrinted, .sortedKeys]
        if let data = try? encoder.encode(cfg), let str = String(data: data, encoding: .utf8) {
            return str
        }
        return ""
    }

    @discardableResult
    func importPeerConfigFile(url: URL) -> Bool {
        let scoped = url.startAccessingSecurityScopedResource()
        defer {
            if scoped {
                url.stopAccessingSecurityScopedResource()
            }
        }
        guard let text = try? String(contentsOf: url, encoding: .utf8) else {
            configStatusMessage = "Could not read backup file."
            errorBanner = "Could not read the selected backup file."
            return false
        }
        return importPeerConfigJson(text)
    }

    @discardableResult
    func importPeerConfigJson(_ raw: String) -> Bool {
        guard let data = raw.trimmingCharacters(in: .whitespacesAndNewlines).data(using: .utf8),
              let cfg = try? JSONDecoder().decode(SavedPeerConfig.self, from: data),
              !cfg.authToken.isEmpty else {
            configStatusMessage = "Invalid backup config file."
            errorBanner = "Selected backup file is not a valid Phone connection backup."
            return false
        }
        defaults.set(cfg.authToken, forKey: Keys.boundToken)
        defaults.set(true, forKey: Keys.isBound)
        defaults.set(cfg.deviceId, forKey: Keys.peerDeviceId)
        defaults.set(cfg.deviceName, forKey: Keys.peerDeviceName)
        self.isBound = true
        self.isManualUnpair = false
        self.errorBanner = nil
        self.peerDeviceId = cfg.deviceId
        self.peerDeviceName = cfg.deviceName.isEmpty ? "Actual Phone" : cfg.deviceName
        self.rememberKnownAddresses(cfg.knownAddresses)
        if let firstIp = knownHostAddresses.first {
            self.discoveredHostIp = firstIp
            self.manualHostIp = firstIp
            defaults.set(firstIp, forKey: Keys.boundHostIp)
        }
        persistPeerConfigToKeychain()
        configStatusMessage = "Restored \(self.peerDeviceName) (\(knownHostAddresses.count) saved addresses)."
        startDiscovery()
        return true
    }

    // MARK: - Contacts & Caller ID Lookup

    func contactName(for rawPhone: String) -> String? {
        let needle = Self.phoneMatchKey(rawPhone)
        guard !needle.isEmpty else { return nil }
        return contacts.first { Self.phoneMatchKey($0.phone) == needle }?.name
    }

    func addContact(name: String, phone: String) {
        let cleanName = name.trimmingCharacters(in: .whitespacesAndNewlines)
        let cleanPhone = EmergencyGuard.sanitize(phone)
        guard !cleanName.isEmpty, !cleanPhone.isEmpty else { return }
        let entry = ContactEntry(id: UUID().uuidString, name: cleanName, phone: cleanPhone)
        mergeContacts([entry])
        contactStatusMessage = "Saved \(cleanName)."
    }

    func importFromiPhoneContacts() {
        let store = CNContactStore()
        store.requestAccess(for: .contacts) { [weak self] granted, error in
            Task { @MainActor in
                guard let self else { return }
                if !granted || error != nil {
                    self.contactStatusMessage = "Allow Contacts access in iPhone Settings to import."
                    return
                }
                let keys: [CNKeyDescriptor] = [
                    CNContactGivenNameKey as CNKeyDescriptor,
                    CNContactFamilyNameKey as CNKeyDescriptor,
                    CNContactOrganizationNameKey as CNKeyDescriptor,
                    CNContactPhoneNumbersKey as CNKeyDescriptor
                ]
                var imported: [ContactEntry] = []
                let request = CNContactFetchRequest(keysToFetch: keys)
                do {
                    try store.enumerateContacts(with: request) { cn, _ in
                        let fullName = "\(cn.givenName) \(cn.familyName)".trimmingCharacters(in: .whitespaces)
                        let displayName = fullName.isEmpty ? cn.organizationName.trimmingCharacters(in: .whitespaces) : fullName
                        for number in cn.phoneNumbers {
                            let phone = EmergencyGuard.sanitize(number.value.stringValue)
                            if !phone.isEmpty {
                                imported.append(
                                    ContactEntry(
                                        id: "\(cn.identifier)-\(phone)",
                                        name: displayName.isEmpty ? phone : displayName,
                                        phone: phone
                                    )
                                )
                            }
                        }
                    }
                    self.mergeContacts(imported)
                    self.contactStatusMessage = "Imported \(imported.count) numbers from iPhone."
                } catch {
                    self.contactStatusMessage = "Could not read iPhone contacts."
                }
            }
        }
    }

    func importFromActualPhone() {
        guard connectionState == .connected else {
            contactStatusMessage = "Connect to your Actual phone first to update contacts."
            return
        }
        guard callState == .idle else {
            contactStatusMessage = "Finish your current call before updating contacts."
            return
        }
        pendingManualContactUpdate = true
        contactStatusMessage = "Checking Actual phone for new contacts..."
        sendEnvelope(SignalingEnvelope(type: "SYNC_CONTACTS", deviceId: deviceId))
    }

    @discardableResult
    private func mergeContacts(_ incoming: [ContactEntry], onlyAddNew: Bool = false) -> Int {
        var byKey: [String: ContactEntry] = [:]
        for existing in contacts {
            let key = Self.phoneMatchKey(existing.phone)
            if !key.isEmpty { byKey[key] = existing }
        }
        var addedCount = 0
        for item in incoming {
            let key = Self.phoneMatchKey(item.phone)
            guard !key.isEmpty else { continue }
            if byKey[key] == nil {
                byKey[key] = item
                addedCount += 1
            } else if !onlyAddNew {
                byKey[key] = item
            }
        }
        let sorted = byKey.values.sorted {
            $0.name.localizedCaseInsensitiveCompare($1.name) == .orderedAscending
        }
        contacts = sorted
        contactsPersistTask?.cancel()
        let snapshot = sorted
        contactsPersistTask = Task.detached(priority: .utility) {
            if let encoded = try? JSONEncoder().encode(snapshot) {
                UserDefaults.standard.set(encoded, forKey: Keys.contacts)
            }
        }
        return addedCount
    }

    // MARK: - Synced SMS Messages (Full History, Sent & Received, Retry)

    private func sendDeltaSmsRequest() {
        let since = lastSyncedSmsTimestamp > 0 ? max(0, lastSyncedSmsTimestamp - 5_000) : 0
        sendEnvelope(
            SignalingEnvelope(
                type: "SYNC_SMS",
                deviceId: deviceId,
                sinceTimestamp: since > 0 ? since : nil,
                isDelta: since > 0 ? true : nil
            )
        )
    }

    private func sendDeltaCallLogRequest() {
        let since = lastSyncedCallLogTimestamp > 0 ? max(0, lastSyncedCallLogTimestamp - 5_000) : 0
        sendEnvelope(
            SignalingEnvelope(
                type: "SYNC_CALL_LOG",
                deviceId: deviceId,
                sinceTimestamp: since > 0 ? since : nil,
                isDelta: since > 0 ? true : nil
            )
        )
    }

    private func updateSmsSyncCursor(_ timestamp: Int64) {
        if timestamp > lastSyncedSmsTimestamp {
            lastSyncedSmsTimestamp = timestamp
            defaults.set(NSNumber(value: timestamp), forKey: Keys.lastSyncedSmsTs)
        }
    }

    private func updateCallLogSyncCursor(_ timestamp: Int64) {
        if timestamp > lastSyncedCallLogTimestamp {
            lastSyncedCallLogTimestamp = timestamp
            defaults.set(NSNumber(value: timestamp), forKey: Keys.lastSyncedCallLogTs)
        }
    }

    private func flushPendingPostCallSyncIfNeeded() {
        guard pendingPostCallSync else { return }
        pendingPostCallSync = false
        Task { [weak self] in
            try? await Task.sleep(nanoseconds: 1_500_000_000)
            guard !Task.isCancelled else { return }
            await MainActor.run {
                guard let self,
                      self.connectionState == .connected,
                      self.isSocketAlive,
                      self.callState == .idle else { return }
                self.sendDeltaSmsRequest()
                self.sendDeltaCallLogRequest()
            }
        }
    }

    func syncAllDataSilently() {
        guard connectionState == .connected && isSocketAlive else { return }
        if callState != .idle {
            pendingPostCallSync = true
            return
        }
        lastFullSyncAt = Date()
        if !hasSyncedContactsOnce {
            sendEnvelope(SignalingEnvelope(type: "SYNC_CONTACTS", deviceId: deviceId))
        }
        sendDeltaSmsRequest()
        sendDeltaCallLogRequest()
    }

    func syncMessages() {
        guard connectionState == .connected else { return }
        if callState != .idle {
            pendingPostCallSync = true
            return
        }
        sendDeltaSmsRequest()
    }

    func syncCallLog() {
        guard connectionState == .connected else { return }
        if callState != .idle {
            pendingPostCallSync = true
            return
        }
        sendDeltaCallLogRequest()
    }

    func requestDeviceState() {
        guard connectionState == .connected else { return }
        sendEnvelope(
            SignalingEnvelope(
                type: "REQUEST_DEVICE_STATE",
                deviceId: deviceId,
                requestId: UUID().uuidString
            )
        )
    }

    // MARK: - Audio Chip Diagnostics Fetch & Combined Export

    func requestAudioChipDiagnostics(captureTag: String = "auto") {
        guard connectionState == .connected && isSocketAlive else {
            audioChipError = true
            audioChipStatusMessage = "Connect to your Android phone first."
            return
        }
        let reqId = UUID().uuidString
        audioChipActiveRequestId = reqId
        audioChipChunkBuffer.removeAll()
        audioChipFetching = true
        audioChipFetchProgress = 0.05
        audioChipError = false
        audioChipStatusMessage = captureTag == "in_call"
            ? "Scanning live during-call audio chip & SmartPA state..."
            : "Inspecting audio chip, SmartPA, mixers, XMLs & HAL..."

        audioChipTimeoutTask?.cancel()
        audioChipTimeoutTask = Task { [weak self] in
            try? await Task.sleep(nanoseconds: 35_000_000_000)
            guard !Task.isCancelled else { return }
            await MainActor.run {
                guard let self, self.audioChipFetching, self.audioChipActiveRequestId == reqId else { return }
                self.audioChipFetching = false
                self.audioChipActiveRequestId = nil
                self.audioChipChunkBuffer.removeAll()
                self.audioChipError = true
                self.audioChipStatusMessage = "Timed out waiting for Android diagnostics. Make sure your Android app is updated and connected, then retry."
            }
        }

        sendEnvelope(
            SignalingEnvelope(
                type: "REQUEST_AUDIO_CHIP_DIAGNOSTICS",
                deviceId: deviceId,
                requestId: reqId,
                captureTag: captureTag
            )
        )
    }

    func resetAudioChipDiagnostics() {
        audioChipTimeoutTask?.cancel()
        audioChipActiveRequestId = nil
        audioChipChunkBuffer.removeAll()
        audioChipFetching = false
        audioChipFetchProgress = 0
        audioChipIdleSnapshot = nil
        audioChipInCallSnapshot = nil
        audioChipPromptDuringCall = false
        audioChipError = false
        audioChipStatusMessage = nil
    }

    func buildAudioChipReportDocument() -> PlainTextDocument {
        let combined = AudioChipReportBuilder.buildCombinedReport(
            idle: audioChipIdleSnapshot,
            inCall: audioChipInCallSnapshot
        )
        return PlainTextDocument(text: combined)
    }

    func suggestedAudioChipReportFilename() -> String {
        AudioChipReportBuilder.suggestedFilename(
            idle: audioChipIdleSnapshot,
            inCall: audioChipInCallSnapshot
        )
    }

    private func handleAudioChipDiagnosticsChunk(_ env: SignalingEnvelope) {
        guard let reqId = env.requestId, reqId == audioChipActiveRequestId else { return }
        if env.success == false {
            audioChipTimeoutTask?.cancel()
            audioChipFetching = false
            audioChipActiveRequestId = nil
            audioChipChunkBuffer.removeAll()
            audioChipError = true
            audioChipStatusMessage = env.message ?? "Android could not collect audio chip diagnostics."
            return
        }

        let idx = env.diagChunkIndex ?? 0
        let total = max(1, env.diagTotalChunks ?? 1)
        let piece = env.diagChunkData ?? ""
        audioChipChunkBuffer[idx] = piece
        audioChipFetchProgress = min(0.99, Double(audioChipChunkBuffer.count) / Double(total))
        if let msg = env.message, !msg.isEmpty {
            audioChipStatusMessage = msg
        }

        guard audioChipChunkBuffer.count >= total else { return }

        audioChipTimeoutTask?.cancel()
        var merged = ""
        for i in 0..<total {
            merged.append(audioChipChunkBuffer[i] ?? "")
        }
        audioChipChunkBuffer.removeAll()
        audioChipActiveRequestId = nil
        audioChipFetching = false
        audioChipFetchProgress = 1.0
        audioChipError = false

        let inCall = env.diagInCall ?? false
        let tag = env.captureTag ?? (inCall ? "in_call" : "idle")
        let byteCount = env.diagTotalBytes ?? merged.utf8.count
        let snap = AudioChipSnapshot(
            captureTag: tag,
            inCall: inCall,
            callState: env.diagCallState ?? (inCall ? "ACTIVE" : "IDLE"),
            model: env.diagModel ?? peerDeviceName,
            totalBytes: byteCount,
            mutedSpeakerCount: env.diagMutedSpeakerCount ?? 0,
            mutedMicCount: env.diagMutedMicCount ?? 0,
            capturedAt: Date(),
            reportText: merged
        )

        if inCall {
            audioChipInCallSnapshot = snap
            audioChipPromptDuringCall = false
            let kb = String(format: "%.1f KB", Double(byteCount) / 1024.0)
            audioChipStatusMessage = audioChipIdleSnapshot != nil
                ? "During-call snapshot captured (\(kb)) with Idle diff ready. Tap Save Report to Files (.txt)."
                : "Live during-call snapshot captured (\(kb)). Tap Save Report to Files (.txt)."
        } else {
            audioChipIdleSnapshot = snap
            audioChipPromptDuringCall = (audioChipInCallSnapshot == nil)
            let kb = String(format: "%.1f KB", Double(byteCount) / 1024.0)
            if tag == "in_call_requested_while_idle" {
                audioChipStatusMessage = "Saved baseline (\(kb)), but Android reported no active call. Start a call and tap Capture During-Call Snapshot."
            } else {
                audioChipStatusMessage = "Baseline (Idle) captured (\(kb)). Save now or make a brief test call to capture active routing too."
            }
        }
    }

    func sendDeviceControl(action: String, value: String? = nil, queueIfDisconnected: Bool = false) {
        guard connectionState == .connected && isSocketAlive else {
            if queueIfDisconnected {
                SharedWidgetStore.enqueueControlCommand(action: action, value: value)
                applySharedControlStateIfNewer()
            } else {
                remoteDeviceState.lastStatusMessage = "Not connected to Android phone."
                remoteDeviceState.lastStatusOk = false
            }
            return
        }
        let key = action.lowercased()
        let reqId = UUID().uuidString
        let lockDuration: TimeInterval = (key == "data_sim" || key == "hotspot" || key == "airplane_mode") ? 5.0 : 3.5
        pendingControlOverrides[key] = (reqId: reqId, expiresAt: Date().addingTimeInterval(lockDuration))

        // Optimistic immediate UI & widget update (protected against stale polls until Android confirms reqId)
        let boolVal = (value ?? "").lowercased() == "true"
        switch key {
        case "mobile_data": remoteDeviceState.mobileDataEnabled = boolVal
        case "data_sim": remoteDeviceState.dataSimSlot = Int(value ?? "0") ?? remoteDeviceState.dataSimSlot
        case "hotspot": remoteDeviceState.hotspotEnabled = boolVal
        case "wifi": remoteDeviceState.wifiEnabled = boolVal
        case "bluetooth": remoteDeviceState.bluetoothEnabled = boolVal
        case "airplane_mode": remoteDeviceState.airplaneModeEnabled = boolVal
        case "flashlight": remoteDeviceState.flashlightEnabled = boolVal
        case "ringer_mode": remoteDeviceState.ringerMode = (value ?? "normal").lowercased()
        case "screen_wake": remoteDeviceState.screenOn = true
        case "screen_lock": remoteDeviceState.screenOn = false
        default: break
        }
        remoteDeviceState.lastStatusOk = true
        deviceControlBusy = false
        syncControlWidgetSnapshot()
        sendEnvelope(
            SignalingEnvelope(
                type: "DEVICE_CONTROL",
                deviceId: deviceId,
                requestId: reqId,
                controlAction: action,
                controlValue: value
            )
        )
    }

    func updateAndroidHotspotCredentials(ssid: String, password: String) {
        let cleanSsid = ssid.trimmingCharacters(in: .whitespacesAndNewlines)
        let cleanPass = password.trimmingCharacters(in: .whitespacesAndNewlines)
        androidHotspotSsid = cleanSsid
        androidHotspotPassword = cleanPass
        remoteDeviceState.hotspotSsid = cleanSsid
        remoteDeviceState.hotspotPassword = cleanPass
        defaults.set(cleanSsid, forKey: Keys.androidHotspotSsid)
        defaults.set(cleanPass, forKey: Keys.androidHotspotPassword)
    }

    func setAutoJoinHotspotEnabled(_ enabled: Bool) {
        autoJoinHotspotEnabled = enabled
        defaults.set(enabled, forKey: Keys.autoJoinHotspot)
    }

    func attemptAutoJoinAndroidHotspot(reason: String, force: Bool = false) {
        #if canImport(NetworkExtension)
        guard autoJoinHotspotEnabled, isBound, !isManualUnpair else { return }
        if connectionState == .connected && isSocketAlive && !force { return }
        let ssid = androidHotspotSsid.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !ssid.isEmpty else { return }

        if UIApplication.shared.applicationState != .active {
            pendingHotspotJoinWhenActive = true
            return
        }
        pendingHotspotJoinWhenActive = false

        let now = Date()
        if !force && (isJoiningHotspot || now.timeIntervalSince(lastHotspotJoinAttemptAt) < 18.0) {
            return
        }
        isJoiningHotspot = true
        lastHotspotJoinAttemptAt = now
        statusDetail = "Connecting to Android Hotspot (\(ssid))..."

        let pass = androidHotspotPassword
        let config: NEHotspotConfiguration
        if pass.count >= 8 {
            config = NEHotspotConfiguration(ssid: ssid, passphrase: pass, isWEP: false)
        } else {
            config = NEHotspotConfiguration(ssid: ssid)
        }
        config.joinOnce = false

        NEHotspotConfigurationManager.shared.apply(config) { [weak self] error in
            Task { @MainActor in
                guard let self else { return }
                self.isJoiningHotspot = false
                if let error = error as NSError? {
                    // Code 13 = alreadyAssociated, treat as success!
                    if error.domain == NEHotspotConfigurationErrorDomain && error.code == NEHotspotConfigurationError.alreadyAssociated.rawValue {
                        self.statusDetail = "Connected to Hotspot (\(ssid)) — finding Android..."
                        self.probeHotspotGatewayAddresses()
                    } else if error.domain == NEHotspotConfigurationErrorDomain && error.code == NEHotspotConfigurationError.userDenied.rawValue {
                        self.statusDetail = "Tap Connect Hotspot to join \(ssid)."
                    } else {
                        self.startDiscovery()
                    }
                    return
                }
                self.statusDetail = "Joined Hotspot (\(ssid)) — connecting..."
                self.probeHotspotGatewayAddresses()
            }
        }
        #endif
    }

    private func probeHotspotGatewayAddresses() {
        guard let token = defaults.string(forKey: Keys.boundToken), !token.isEmpty else {
            startDiscovery()
            return
        }
        let candidates = ["192.168.43.1", "192.168.49.1", "192.168.137.1", "192.168.1.1"]
        for (idx, ip) in candidates.enumerated() {
            Task { @MainActor [weak self] in
                if idx > 0 {
                    try? await Task.sleep(nanoseconds: UInt64(idx * 180_000_000))
                }
                guard let self, self.isBound, !self.isManualUnpair, !(self.connectionState == .connected && self.isSocketAlive) else { return }
                self.connectWebSocket(address: ip, pin: nil, token: token)
            }
        }
        if connectionState != .connecting {
            startDiscovery()
        }
    }

    func syncAllNow() {
        guard connectionState == .connected else {
            remoteDeviceState.lastStatusMessage = "Connect to your Android phone first to sync."
            return
        }
        importFromActualPhone()
        syncMessages()
        syncCallLog()
        requestDeviceState()
        remoteDeviceState.lastStatusMessage = "Syncing contacts, messages, call log & device status..."
    }

    // MARK: - Live Android Screen Mirror & Remote Control

    func startScreenMirror(quality: String? = nil) {
        let q = quality ?? mirrorQuality
        mirrorQuality = q
        guard connectionState == .connected else {
            mirrorStatusMessage = "Connect to your Android phone first."
            return
        }
        mirrorSeqLock.lock()
        mirrorLatestIncomingSeq = 0
        mirrorSeqLock.unlock()
        mirrorTcpBuffer.resetH264Meta()
        mirrorHighestDecodedSeq = 0
        mirrorFrameTimestamps.removeAll()
        mirrorFps = 0
        mirrorFrame = nil
        mirrorUsingH264 = false
        H264MirrorDecoder.shared.reset()
        mirrorStatusMessage = "Starting 60 FPS Android screen stream..."
        mirrorActive = true
        sendEnvelope(
            SignalingEnvelope(
                type: "SCREEN_MIRROR_START",
                deviceId: deviceId,
                requestId: UUID().uuidString,
                screenQuality: q
            )
        )
        connectMirrorTcp(port: mirrorPort)
    }

    func stopScreenMirror() {
        mirrorActive = false
        mirrorUsingH264 = false
        mirrorFps = 0
        mirrorFrameTimestamps.removeAll()
        mirrorStatusMessage = nil
        mirrorSeqLock.lock()
        mirrorLatestIncomingSeq = 0
        mirrorSeqLock.unlock()
        mirrorTcpBuffer.resetH264Meta()
        _ = sendFastMirrorTcpLine("CANCEL 0.5 0.5")
        disconnectMirrorTcp()
        H264MirrorDecoder.shared.reset()
        guard connectionState == .connected else { return }
        sendEnvelope(
            SignalingEnvelope(
                type: "SCREEN_MIRROR_STOP",
                deviceId: deviceId,
                requestId: UUID().uuidString
            )
        )
    }

    private func connectMirrorTcp(port: UInt16) {
        disconnectMirrorTcp()
        guard mirrorActive else { return }
        let host = (discoveredHostIp?.isEmpty == false ? discoveredHostIp : defaults.string(forKey: Keys.boundHostIp)) ?? ""
        guard !host.isEmpty, let nwPort = NWEndpoint.Port(rawValue: port) else { return }
        let authToken = activeSessionToken ?? defaults.string(forKey: Keys.boundToken) ?? ""

        let tcpOpts = NWProtocolTCP.Options()
        tcpOpts.noDelay = true
        tcpOpts.enableFastOpen = true
        let params = NWParameters(tls: nil, tcp: tcpOpts)
        params.serviceClass = .interactiveVideo
        let conn = NWConnection(host: NWEndpoint.Host(host), port: nwPort, using: params)
        mirrorTcpConn = conn
        mirrorTcpConnected = false
        let buffer = mirrorTcpBuffer
        buffer.clear(keepingCapacity: true)

        conn.stateUpdateHandler = { [weak self] state in
            guard let self else { return }
            switch state {
            case .ready:
                let authData = Data((authToken + "\n").utf8)
                conn.send(content: authData, completion: .contentProcessed { _ in })
                Task { @MainActor [weak self] in
                    self?.mirrorTcpConnected = true
                }
                self.receiveMirrorTcpLoop(conn: conn, buffer: buffer)
            case .failed, .cancelled:
                Task { @MainActor [weak self] in
                    if self?.mirrorTcpConn === conn {
                        self?.mirrorTcpConnected = false
                    }
                }
            default:
                break
            }
        }
        conn.start(queue: mirrorTcpQueue)
    }

    private func disconnectMirrorTcp() {
        mirrorTcpConnected = false
        mirrorTcpConn?.cancel()
        mirrorTcpConn = nil
        mirrorTcpBuffer.clear(keepingCapacity: false)
    }

    private nonisolated func receiveMirrorTcpLoop(conn: NWConnection, buffer: MirrorTcpFrameBuffer) {
        conn.receive(minimumIncompleteLength: 1, maximumLength: 131072) { [weak self] data, _, isComplete, error in
            guard let self else { return }
            if let data, !data.isEmpty {
                let (packets, invalid) = buffer.appendAndDrain(data)
                if invalid {
                    conn.cancel()
                    return
                }
                if !packets.isEmpty {
                    var jpegFallbackPackets: [Data] = []
                    for packet in packets {
                        // Fast path: decode TS v2 H.264 Annex-B right off mirrorTcpQueue with ZERO MainActor hop!
                        if packet.count > 12 && packet[0] == 0x54 && packet[1] == 0x53 && packet[2] == 0x02 {
                            let isKey = (packet[3] & 0x01) != 0
                            let w = (Int(packet[4]) << 8) | Int(packet[5])
                            let h = (Int(packet[6]) << 8) | Int(packet[7])
                            let payload = packet.subdata(in: 12..<packet.count)
                            H264MirrorDecoder.shared.enqueueAnnexBFrame(payload, isKeyframe: isKey)

                            let notifyUI = buffer.shouldNotifyH264Meta(width: w, height: h)

                            if notifyUI {
                                Task { @MainActor [weak self] in
                                    guard let self, self.mirrorActive else { return }
                                    if !self.mirrorUsingH264 {
                                        self.mirrorUsingH264 = true
                                    }
                                    if w > 0 && h > 0 && (Int(self.mirrorResolution.width) != w || Int(self.mirrorResolution.height) != h) {
                                        self.mirrorResolution = CGSize(width: w, height: h)
                                    }
                                }
                            }
                        } else {
                            jpegFallbackPackets.append(packet)
                        }
                    }
                    if !jpegFallbackPackets.isEmpty {
                        Task { @MainActor [weak self] in
                            guard let self else { return }
                            for packet in jpegFallbackPackets {
                                self.handleIncomingBinary(packet)
                            }
                        }
                    }
                }
            }
            if isComplete || error != nil {
                Task { @MainActor [weak self] in
                    if self?.mirrorTcpConn === conn {
                        self?.mirrorTcpConnected = false
                    }
                }
                return
            }
            self.receiveMirrorTcpLoop(conn: conn, buffer: buffer)
        }
    }

    private func sendFastMirrorTcpLine(_ line: String) -> Bool {
        guard mirrorTcpConnected, let conn = mirrorTcpConn else { return false }
        let payload = Data((line + "\n").utf8)
        conn.send(content: payload, completion: .contentProcessed { _ in })
        return true
    }

    func setScreenMirrorQuality(_ quality: String) {
        mirrorQuality = quality
        guard connectionState == .connected, mirrorActive else { return }
        sendEnvelope(
            SignalingEnvelope(
                type: "SCREEN_MIRROR_QUALITY",
                deviceId: deviceId,
                requestId: UUID().uuidString,
                screenQuality: quality
            )
        )
    }

    /// Ultra-low-latency live touch event streaming directly over TCP_NODELAY (<3 ms).
    func sendLiveTouch(phase: String, point: CGPoint) {
        guard connectionState == .connected else { return }
        let cx = max(0.0, min(1.0, Double(point.x)))
        let cy = max(0.0, min(1.0, Double(point.y)))
        let cmd: String
        switch phase.lowercased() {
        case "down":
            cmd = "DOWN \(cx) \(cy)"
        case "move":
            cmd = "MOVE \(cx) \(cy)"
        case "up":
            cmd = "UP \(cx) \(cy)"
        default:
            cmd = "CANCEL \(cx) \(cy)"
        }
        if sendFastMirrorTcpLine(cmd) { return }
        // Only fall back to WebSocket on final up/tap if TCP isn't attached yet
        if phase.lowercased() == "up" {
            sendEnvelope(
                SignalingEnvelope(
                    type: "SCREEN_TOUCH",
                    deviceId: deviceId,
                    touchAction: "tap",
                    touchX: cx,
                    touchY: cy
                )
            )
        }
    }

    func sendScreenTouch(
        action: String,
        start: CGPoint,
        end: CGPoint? = nil,
        durationMs: Int? = nil
    ) {
        guard connectionState == .connected else { return }
        let cx = max(0.0, min(1.0, Double(start.x)))
        let cy = max(0.0, min(1.0, Double(start.y)))
        let ex = end.map { max(0.0, min(1.0, Double($0.x))) }
        let ey = end.map { max(0.0, min(1.0, Double($0.y))) }

        // Fast path: straight over TCP_NODELAY mirror socket (<3ms!)
        let sentFast: Bool
        switch action.lowercased() {
        case "swipe":
            sentFast = sendFastMirrorTcpLine("SWIPE \(cx) \(cy) \(ex ?? cx) \(ey ?? cy) \(durationMs ?? 180)")
        case "long_press":
            sentFast = sendFastMirrorTcpLine("LONG \(cx) \(cy) \(durationMs ?? 550)")
        default:
            sentFast = sendFastMirrorTcpLine("TAP \(cx) \(cy)")
        }
        if sentFast { return }

        sendEnvelope(
            SignalingEnvelope(
                type: "SCREEN_TOUCH",
                deviceId: deviceId,
                touchAction: action,
                touchX: cx,
                touchY: cy,
                touchEndX: ex,
                touchEndY: ey,
                touchDurationMs: durationMs
            )
        )
    }

    func sendScreenKey(_ keyAction: String) {
        guard connectionState == .connected else { return }
        CallHaptics.controlTap()
        if sendFastMirrorTcpLine("KEY \(keyAction)") { return }
        sendEnvelope(
            SignalingEnvelope(
                type: "SCREEN_KEY",
                deviceId: deviceId,
                keyAction: keyAction
            )
        )
    }

    func sendScreenText(_ text: String) {
        guard connectionState == .connected, !text.isEmpty else { return }
        sendEnvelope(
            SignalingEnvelope(
                type: "SCREEN_TEXT",
                deviceId: deviceId,
                inputText: text
            )
        )
    }

    // MARK: - Remote Android APK Update (.apk or GitHub Actions .zip)

    func uploadAndroidApkUpdate(from url: URL) {
        guard connectionState == .connected, isSocketAlive, let wsTask = webSocketTask else {
            apkUpdateError = true
            apkUpdateStatus = "Connect to your Android phone first before sending an update."
            return
        }
        apkUploadTask?.cancel()
        stagedApkUpdate = nil
        apkUpdateError = false
        apkUploadInProgress = true
        apkUploadProgress = 0
        apkUpdateStatus = "Reading selected file..."

        let reqId = UUID().uuidString
        apkUploadTask = Task { [weak self] in
            guard let self else { return }
            let scoped = url.startAccessingSecurityScopedResource()
            defer {
                if scoped {
                    url.stopAccessingSecurityScopedResource()
                }
            }

            let fileData: Data
            do {
                fileData = try Data(contentsOf: url, options: .mappedIfSafe)
            } catch {
                await MainActor.run {
                    self.apkUploadInProgress = false
                    self.apkUpdateError = true
                    self.apkUpdateStatus = "Could not open file: \(error.localizedDescription)"
                }
                return
            }

            let fileName = url.lastPathComponent.isEmpty ? "update.apk" : url.lastPathComponent
            let lower = fileName.lowercased()
            guard lower.hasSuffix(".apk") || lower.hasSuffix(".zip") else {
                await MainActor.run {
                    self.apkUploadInProgress = false
                    self.apkUpdateError = true
                    self.apkUpdateStatus = "Please select an .apk file or a GitHub Actions .zip bundle."
                }
                return
            }

            let maxBytes = 150 * 1024 * 1024
            guard !fileData.isEmpty && fileData.count <= maxBytes else {
                await MainActor.run {
                    self.apkUploadInProgress = false
                    self.apkUpdateError = true
                    self.apkUpdateStatus = "File must be between 1 byte and 150 MB."
                }
                return
            }

            let digest = SHA256.hash(data: fileData)
            let shaHex = digest.map { String(format: "%02x", $0) }.joined()
            let totalBytes = Int64(fileData.count)

            await MainActor.run {
                self.apkUpdateStatus = "Uploading \(fileName)..."
                self.sendEnvelope(
                    SignalingEnvelope(
                        type: "APK_UPLOAD_START",
                        deviceId: self.deviceId,
                        requestId: reqId,
                        apkFileName: fileName,
                        apkSizeBytes: totalBytes,
                        apkSha256: shaHex
                    )
                )
            }

            let chunkSize = 256 * 1024
            var offset = 0
            var chunkIndex: UInt32 = 0
            while offset < fileData.count {
                if Task.isCancelled { return }
                let end = min(fileData.count, offset + chunkSize)
                let slice = fileData.subdata(in: offset..<end)

                var packet = Data(capacity: 8 + slice.count)
                packet.append(UInt8((ActorConstants.apkUploadMagic >> 8) & 0xFF))
                packet.append(UInt8(ActorConstants.apkUploadMagic & 0xFF))
                packet.append(1) // protocol v1
                packet.append(0)
                var idxBE = chunkIndex.bigEndian
                packet.append(Data(bytes: &idxBE, count: 4))
                packet.append(slice)

                let sendErr: Error? = await withCheckedContinuation { continuation in
                    wsTask.send(.data(packet)) { error in
                        continuation.resume(returning: error)
                    }
                }
                if let sendErr {
                    await MainActor.run {
                        self.apkUploadInProgress = false
                        self.apkUpdateError = true
                        self.apkUpdateStatus = "Upload interrupted: \(sendErr.localizedDescription)"
                    }
                    return
                }

                offset = end
                chunkIndex &+= 1
                let pct = Double(offset) / Double(fileData.count)
                await MainActor.run {
                    if self.apkUploadInProgress {
                        self.apkUploadProgress = pct
                        self.apkUpdateStatus = "Uploading \(fileName) (\(Int(pct * 100))%)..."
                    }
                }
            }

            if Task.isCancelled { return }
            await MainActor.run {
                self.apkUploadProgress = 1.0
                self.apkUpdateStatus = "Verifying APK package on Android..."
                self.sendEnvelope(
                    SignalingEnvelope(
                        type: "APK_UPLOAD_FINISH",
                        deviceId: self.deviceId,
                        requestId: reqId
                    )
                )
            }
        }
    }

    func confirmInstallStagedApk() {
        guard let staged = stagedApkUpdate else { return }
        guard connectionState == .connected else {
            apkUpdateError = true
            apkUpdateStatus = "Not connected to Android phone."
            return
        }
        CallHaptics.controlTap()
        stagedApkUpdate = nil
        apkUpdateError = false
        apkUpdateStatus = "Starting silent root install for v\(staged.versionName)..."
        sendEnvelope(
            SignalingEnvelope(
                type: "APK_UPDATE_INSTALL",
                deviceId: deviceId,
                requestId: staged.requestId
            )
        )
    }

    func cancelStagedApk() {
        apkUploadTask?.cancel()
        let reqId = stagedApkUpdate?.requestId
        stagedApkUpdate = nil
        apkUploadInProgress = false
        apkUploadProgress = 0
        apkUpdateError = false
        apkUpdateStatus = "Update cancelled."
        guard connectionState == .connected else { return }
        sendEnvelope(
            SignalingEnvelope(
                type: "APK_UPDATE_CANCEL",
                deviceId: deviceId,
                requestId: reqId
            )
        )
    }

    private func handleIncomingBinary(_ data: Data) {
        guard data.count > 12,
              data[0] == UInt8((ActorConstants.screenMagic >> 8) & 0xFF),
              data[1] == UInt8(ActorConstants.screenMagic & 0xFF) else {
            return
        }
        let version = data[2]
        let flags = data[3]
        let width = (Int(data[4]) << 8) | Int(data[5])
        let height = (Int(data[6]) << 8) | Int(data[7])
        let seq = (UInt32(data[8]) << 24) | (UInt32(data[9]) << 16) | (UInt32(data[10]) << 8) | UInt32(data[11])
        let payload = data.subdata(in: 12..<data.count)

        // v2 = Hardware H.264 Annex-B (zero-copy VideoToolbox + AVSampleBufferDisplayLayer!)
        if version == 2 {
            let isKey = (flags & 0x01) != 0
            H264MirrorDecoder.shared.enqueueAnnexBFrame(payload, isKeyframe: isKey)
            Task { @MainActor [weak self] in
                guard let self, self.mirrorActive else { return }
                if !self.mirrorUsingH264 {
                    self.mirrorUsingH264 = true
                }
                if width > 0 && height > 0 && (Int(self.mirrorResolution.width) != width || Int(self.mirrorResolution.height) != height) {
                    self.mirrorResolution = CGSize(width: width, height: height)
                }
            }
            return
        }

        // v1 = Legacy JPEG fallback
        guard version == 1 else { return }
        mirrorSeqLock.lock()
        if seq > mirrorLatestIncomingSeq || mirrorLatestIncomingSeq - seq > 50 {
            mirrorLatestIncomingSeq = seq
        }
        mirrorSeqLock.unlock()

        mirrorDecodeQueue.async { [weak self] in
            guard let self else { return }
            self.mirrorSeqLock.lock()
            let latest = self.mirrorLatestIncomingSeq
            self.mirrorSeqLock.unlock()
            if latest > seq && latest - seq < 50 {
                return
            }
            guard let img = UIImage(data: payload) else { return }
            Task { @MainActor [weak self] in
                guard let self, self.mirrorActive else { return }
                guard seq >= self.mirrorHighestDecodedSeq || self.mirrorHighestDecodedSeq - seq > 50 else { return }
                self.mirrorHighestDecodedSeq = seq
                self.mirrorFrame = img
                if width > 0 && height > 0 {
                    self.mirrorResolution = CGSize(width: width, height: height)
                }
                let now = CFAbsoluteTimeGetCurrent()
                self.mirrorFrameTimestamps.append(now)
                self.mirrorFrameTimestamps.removeAll { now - $0 > 1.5 }
                if self.mirrorFrameTimestamps.count >= 2,
                   let first = self.mirrorFrameTimestamps.first {
                    let span = max(0.25, now - first)
                    self.mirrorFps = Double(self.mirrorFrameTimestamps.count - 1) / span
                }
            }
        }
    }

    func markMessagesRead() {
        var changed = false
        for msg in smsMessages where msg.direction != "out" {
            let key = Self.threadMatchKey(msg.address)
            guard !key.isEmpty else { continue }
            if msg.timestamp > (lastReadTimestampByThread[key] ?? 0) {
                lastReadTimestampByThread[key] = msg.timestamp
                changed = true
            }
        }
        if changed {
            persistLastReadByThread()
        }
        if !manuallyUnreadThreadKeys.isEmpty {
            manuallyUnreadThreadKeys.removeAll()
            persistManuallyUnreadThreads()
        }
        recomputeUnreadMessagesCount()
    }

    func markRecentsSeen() {
        missedCallsCount = 0
        syncAppBadge()
    }

    func sendSms(
        to rawNumber: String,
        body: String,
        simSlot: Int? = nil,
        existingRequestId: String? = nil,
        replacingEntryId: String? = nil,
        replacingRequestId: String? = nil
    ) {
        let cleaned = EmergencyGuard.sanitizeSmsRecipient(rawNumber)
        let trimmedBody = body.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !cleaned.isEmpty, !trimmedBody.isEmpty else { return }
        let slot = simSlot ?? selectedSimSlot
        let reqId = existingRequestId ?? UUID().uuidString
        let connected = connectionState == .connected

        smsMutationEpoch &+= 1
        if let replaceId = replacingEntryId, !replaceId.isEmpty {
            smsMessages.removeAll { msg in
                msg.id == replaceId ||
                (replacingRequestId != nil && !replacingRequestId!.isEmpty && msg.requestId == replacingRequestId)
            }
        }

        let optimistic = SmsMessageEntry(
            id: "out-\(reqId)",
            address: cleaned,
            body: trimmedBody,
            direction: "out",
            timestamp: Int64(Date().timeIntervalSince1970 * 1000),
            simSlot: slot,
            status: connected ? "sending" : "failed",
            error: connected ? nil : "Offline — tap Retry when connected",
            requestId: reqId
        )
        upsertSms(optimistic)

        guard connected else {
            errorBanner = "Not connected. Message saved with Retry."
            NotificationHelper.shared.notifySmsFailed(recipient: contactName(for: cleaned) ?? cleaned)
            return
        }
        sendEnvelope(
            SignalingEnvelope(
                type: "SEND_SMS",
                deviceId: deviceId,
                simSlot: slot,
                requestId: reqId,
                to: cleaned,
                body: trimmedBody
            )
        )
    }

    func retrySms(_ entry: SmsMessageEntry) {
        // Use a brand-new requestId so delayed Android failure broadcasts from an
        // earlier attempt cannot flip the retried message back to failed/red.
        sendSms(
            to: entry.address,
            body: entry.body,
            simSlot: entry.simSlot,
            existingRequestId: nil,
            replacingEntryId: entry.id,
            replacingRequestId: entry.requestId
        )
    }

    nonisolated private static func smsFingerprintMatches(_ a: SmsMessageEntry, _ b: SmsMessageEntry) -> Bool {
        guard a.direction == b.direction else { return false }
        let keyA = phoneMatchKey(a.address)
        let keyB = phoneMatchKey(b.address)
        let addrMatch = (!keyA.isEmpty && keyA == keyB) ||
            a.address.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() ==
            b.address.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        guard addrMatch else { return false }
        let bodyA = a.body.trimmingCharacters(in: .whitespacesAndNewlines)
        let bodyB = b.body.trimmingCharacters(in: .whitespacesAndNewlines)
        guard bodyA == bodyB else { return false }
        return abs(a.timestamp - b.timestamp) < 120_000
    }

    nonisolated private static func smsBucketKey(_ entry: SmsMessageEntry) -> String {
        let key = phoneMatchKey(entry.address)
        let addrKey = key.isEmpty ? entry.address.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() : key
        let bodyKey = entry.body.trimmingCharacters(in: .whitespacesAndNewlines)
        return "\(entry.direction)|\(addrKey)|\(bodyKey)"
    }

    nonisolated private static func isCanonicalSmsId(_ id: String) -> Bool {
        id.hasPrefix("sms-")
    }

    nonisolated private static func smsTimeBucket(_ timestamp: Int64) -> Int64 {
        timestamp / 120_000
    }

    nonisolated private static func smsSeenLookupKeys(for entry: SmsMessageEntry) -> (id: String, bucket: String, prevBucket: String, nextBucket: String) {
        let bKey = smsBucketKey(entry)
        let tb = smsTimeBucket(entry.timestamp)
        return (entry.id, "\(bKey)|\(tb)", "\(bKey)|\(tb - 1)", "\(bKey)|\(tb + 1)")
    }

    nonisolated private static func isSmsSeen(_ entry: SmsMessageEntry, in seenSet: Set<String>) -> Bool {
        let keys = smsSeenLookupKeys(for: entry)
        return seenSet.contains(keys.id) ||
            seenSet.contains(keys.bucket) ||
            seenSet.contains(keys.prevBucket) ||
            seenSet.contains(keys.nextBucket)
    }

    private func recordSeenSms(_ entry: SmsMessageEntry) {
        let keys = Self.smsSeenLookupKeys(for: entry)
        var changed = false
        if seenSmsKeys.insert(keys.id).inserted {
            seenSmsKeyOrder.append(keys.id)
            changed = true
        }
        if seenSmsKeys.insert(keys.bucket).inserted {
            seenSmsKeyOrder.append(keys.bucket)
            changed = true
        }
        if seenSmsKeyOrder.count > 4000 {
            seenSmsKeyOrder.removeFirst(seenSmsKeyOrder.count - 4000)
            seenSmsKeys = Set(seenSmsKeyOrder)
            changed = true
        }
        if changed {
            persistSeenSmsKeys()
        }
    }

    private func persistSeenSmsKeys() {
        let snapshot = seenSmsKeyOrder
        seenSmsPersistTask?.cancel()
        seenSmsPersistTask = Task.detached(priority: .utility) {
            try? await Task.sleep(nanoseconds: 120_000_000)
            guard !Task.isCancelled else { return }
            UserDefaults.standard.set(snapshot, forKey: Keys.seenSmsKeys)
        }
    }

    @discardableResult
    private func upsertSms(_ entry: SmsMessageEntry) -> Bool {
        smsMutationEpoch &+= 1
        if let idx = smsMessages.firstIndex(where: { $0.id == entry.id }) {
            let existing = smsMessages[idx]
            var resolved = entry
            if existing.status == "delivered" && resolved.status == "sent" {
                resolved.status = "delivered"
                resolved.error = nil
            } else if resolved.status == "sent" || resolved.status == "delivered" || resolved.status == "sending" {
                resolved.error = nil
            }
            smsMessages[idx] = resolved
            smsMessages.sort { $0.timestamp < $1.timestamp }
            persistSms()
            return false
        }
        if let dupIdx = smsMessages.firstIndex(where: { Self.smsFingerprintMatches($0, entry) }) {
            let existing = smsMessages[dupIdx]
            // Prefer canonical Android DB rows ("sms-...") over temporary "in-"/"out-" rows,
            // and never keep a stale failed status when a retried update succeeded.
            if Self.isCanonicalSmsId(entry.id) || !Self.isCanonicalSmsId(existing.id) {
                var resolved = entry
                if existing.status == "delivered" && resolved.status == "sent" {
                    resolved.status = "delivered"
                    resolved.error = nil
                } else if resolved.status == "sent" || resolved.status == "delivered" || resolved.status == "sending" {
                    resolved.error = nil
                }
                smsMessages[dupIdx] = resolved
            } else if existing.status == "failed" && entry.status != "failed" {
                smsMessages[dupIdx].status = entry.status
                smsMessages[dupIdx].error = (entry.status == "sent" || entry.status == "delivered" || entry.status == "sending") ? nil : entry.error
            }
            smsMessages.sort { $0.timestamp < $1.timestamp }
            persistSms()
            return false
        }
        smsMessages.append(entry)
        smsMessages.sort { $0.timestamp < $1.timestamp }
        persistSms()
        return true
    }

    private func mergeSmsHistory(_ incoming: [SmsMessageEntry], retryCount: Int = 0) {
        // O(N) hash-bucketed merge keeps UI completely fluent even with 1500+ messages
        let mergeStartEpoch = smsMutationEpoch
        let current = smsMessages
        let wasEverSynced = hasEverSyncedSms
        let seenSetSnapshot = seenSmsKeys
        let seenOrderSnapshot = seenSmsKeyOrder
        Task.detached(priority: .utility) { [weak self] in
            var merged: [SmsMessageEntry] = []
            merged.reserveCapacity(incoming.count + current.count / 4)
            var indexById: [String: Int] = [:]
            var buckets: [String: [Int]] = [:]

            // Pre-index existing messages to detect truly missed incoming texts (even if read on Android)
            var existingIds: Set<String> = []
            var existingBuckets: [String: [Int64]] = [:]
            for existing in current {
                existingIds.insert(existing.id)
                let bKey = Self.smsBucketKey(existing)
                existingBuckets[bKey, default: []].append(existing.timestamp)
            }

            var updatedSeenSet = seenSetSnapshot
            var updatedSeenOrder = seenOrderSnapshot
            var missedIncoming: [SmsMessageEntry] = []

            func markSeen(_ item: SmsMessageEntry) {
                let keys = Self.smsSeenLookupKeys(for: item)
                if updatedSeenSet.insert(keys.id).inserted {
                    updatedSeenOrder.append(keys.id)
                }
                if updatedSeenSet.insert(keys.bucket).inserted {
                    updatedSeenOrder.append(keys.bucket)
                }
            }

            for item in incoming {
                if wasEverSynced && item.direction == "in" && !Self.isSmsSeen(item, in: updatedSeenSet) {
                    let bKey = Self.smsBucketKey(item)
                    let alreadyLocal = existingIds.contains(item.id) ||
                        (existingBuckets[bKey]?.contains(where: { abs($0 - item.timestamp) < 120_000 }) == true)
                    if !alreadyLocal {
                        missedIncoming.append(item)
                    }
                }
                markSeen(item)
            }
            for existing in current {
                markSeen(existing)
            }
            if updatedSeenOrder.count > 4000 {
                updatedSeenOrder.removeFirst(updatedSeenOrder.count - 4000)
                updatedSeenSet = Set(updatedSeenOrder)
            }

            func insertOrUpdate(_ item: SmsMessageEntry, preserveFailed: Bool) {
                if let existingIdx = indexById[item.id] {
                    if !preserveFailed {
                        if Self.isCanonicalSmsId(item.id) || !Self.isCanonicalSmsId(merged[existingIdx].id) {
                            merged[existingIdx] = item
                        }
                    } else if item.status == "failed" && merged[existingIdx].status == "sending" {
                        merged[existingIdx] = item
                    }
                    return
                }
                let bKey = Self.smsBucketKey(item)
                if let candidateIndices = buckets[bKey] {
                    for idx in candidateIndices {
                        if abs(merged[idx].timestamp - item.timestamp) < 120_000 {
                            if !preserveFailed {
                                if Self.isCanonicalSmsId(item.id) || !Self.isCanonicalSmsId(merged[idx].id) {
                                    indexById.removeValue(forKey: merged[idx].id)
                                    merged[idx] = item
                                    indexById[item.id] = idx
                                }
                            } else if item.status == "failed" && merged[idx].status == "sending" {
                                indexById.removeValue(forKey: merged[idx].id)
                                merged[idx] = item
                                indexById[item.id] = idx
                            }
                            return
                        }
                    }
                }
                let newIdx = merged.count
                merged.append(item)
                indexById[item.id] = newIdx
                buckets[bKey, default: []].append(newIdx)
            }

            for item in incoming {
                insertOrUpdate(item, preserveFailed: false)
            }
            for existing in current {
                insertOrUpdate(existing, preserveFailed: true)
            }
            merged.sort { $0.timestamp < $1.timestamp }
            missedIncoming.sort { $0.timestamp < $1.timestamp }
            let trimmed = Array(merged.suffix(1500))
            let encoded = try? JSONEncoder().encode(trimmed)

            await MainActor.run { [weak self] in
                guard let self else { return }
                if self.smsMutationEpoch != mergeStartEpoch && retryCount < 3 {
                    self.mergeSmsHistory(incoming, retryCount: retryCount + 1)
                    return
                }
                if let encoded {
                    UserDefaults.standard.set(encoded, forKey: Keys.sms)
                }
                UserDefaults.standard.set(true, forKey: Keys.hasEverSyncedSms)
                UserDefaults.standard.set(updatedSeenOrder, forKey: Keys.seenSmsKeys)

                let oldById = Dictionary(current.map { ($0.id, $0) }, uniquingKeysWith: { _, latest in latest })
                let liveIds = Set(self.smsMessages.map(\.id))
                let arrivedDuringMerge = self.smsMessages.filter { live in
                    guard let prev = oldById[live.id] else { return true }
                    return prev.status != live.status || prev.timestamp != live.timestamp || prev.error != live.error
                }
                self.seenSmsKeys = updatedSeenSet
                self.seenSmsKeyOrder = updatedSeenOrder
                self.hasEverSyncedSms = true
                self.smsMessages = trimmed.filter { oldById[$0.id] == nil || liveIds.contains($0.id) }
                if let maxTs = trimmed.map(\.timestamp).max() {
                    self.updateSmsSyncCursor(maxTs)
                }
                for live in arrivedDuringMerge {
                    _ = self.upsertSms(live)
                    self.recordSeenSms(live)
                }

                // Alert & mark unread for any messages received while iPhone was disconnected
                // (even if those messages were already read on Android).
                if !missedIncoming.isEmpty {
                    let newlyMissed = missedIncoming.filter { missed in
                        !arrivedDuringMerge.contains(where: { Self.smsFingerprintMatches($0, missed) })
                    }
                    if !newlyMissed.isEmpty {
                        // Keep messages in the currently open thread marked read; leave all others unread until viewed
                        let activeKey = self.activeThreadKey ?? ""
                        var unreadFlagsChanged = false
                        var readCursorChanged = false
                        for msg in newlyMissed {
                            let key = Self.threadMatchKey(msg.address)
                            guard !key.isEmpty else { continue }
                            if !activeKey.isEmpty && key == activeKey {
                                if msg.timestamp > (self.lastReadTimestampByThread[key] ?? 0) {
                                    self.lastReadTimestampByThread[key] = msg.timestamp
                                    readCursorChanged = true
                                }
                            } else if (self.lastReadTimestampByThread[key] ?? 0) >= msg.timestamp {
                                // Clock skew or prior read cursor must never swallow a brand-new incoming SMS.
                                if self.manuallyUnreadThreadKeys.insert(key).inserted {
                                    unreadFlagsChanged = true
                                }
                            }
                        }
                        if readCursorChanged {
                            self.persistLastReadByThread()
                        }
                        if unreadFlagsChanged {
                            self.persistManuallyUnreadThreads()
                        }
                        self.recomputeUnreadMessagesCount()
                        var newestOtp: DetectedOtp? = nil
                        for msg in newlyMissed.reversed() {
                            if let code = OtpExtractor.extractCode(from: msg.body, sender: msg.address) {
                                let brand = OtpExtractor.brandName(for: msg.address, body: msg.body)
                                let otp = DetectedOtp(
                                    id: "otp-\(msg.timestamp)-\(code)",
                                    code: code,
                                    brand: brand,
                                    sender: msg.address,
                                    timestamp: msg.timestamp,
                                    copiedAutomatically: self.autoCopyOtp
                                )
                                if newestOtp == nil {
                                    newestOtp = otp
                                    if self.autoCopyOtp {
                                        UIPasteboard.general.string = code
                                    }
                                    self.latestOtp = otp
                                }
                            }
                        }
                        let badge = self.currentBadgeCount
                        let notifyBatch: [SmsMessageEntry]
                        if newlyMissed.count > 5 {
                            notifyBatch = Array(newlyMissed.suffix(4))
                            if let latest = newlyMissed.last {
                                let latestSender = self.contactName(for: latest.address) ?? latest.address
                                NotificationHelper.shared.notifyMissedSmsSummary(
                                    count: newlyMissed.count,
                                    latestSender: latestSender,
                                    badgeCount: badge,
                                    smsTonePreset: self.smsTonePreset
                                )
                            }
                        } else {
                            notifyBatch = newlyMissed
                        }
                        for msg in notifyBatch {
                            let senderDisplay = self.contactName(for: msg.address) ?? msg.address
                            let msgOtp: DetectedOtp? = OtpExtractor.extractCode(from: msg.body, sender: msg.address).map { code in
                                DetectedOtp(
                                    id: "otp-\(msg.timestamp)-\(code)",
                                    code: code,
                                    brand: OtpExtractor.brandName(for: msg.address, body: msg.body),
                                    sender: msg.address,
                                    timestamp: msg.timestamp,
                                    copiedAutomatically: self.autoCopyOtp
                                )
                            }
                            NotificationHelper.shared.notifySms(
                                senderDisplay: senderDisplay,
                                senderAddress: msg.address,
                                body: msg.body,
                                simSlot: msg.simSlot,
                                badgeCount: badge,
                                otp: msgOtp,
                                smsTonePreset: self.smsTonePreset
                            )
                        }
                    }
                }
                self.syncWidgetSnapshot()
            }
        }
    }

    private func persistSms() {
        let trimmed = Array(smsMessages.suffix(1500))
        smsPersistTask?.cancel()
        smsPersistTask = Task.detached(priority: .utility) {
            try? await Task.sleep(nanoseconds: 120_000_000)
            guard !Task.isCancelled else { return }
            if let encoded = try? JSONEncoder().encode(trimmed) {
                UserDefaults.standard.set(encoded, forKey: Keys.sms)
            }
        }
        syncWidgetSnapshot()
    }

    // MARK: - Network Change Auto-Reconnect & Discovery

    private func startNetworkPathMonitor() {
        let monitor = NWPathMonitor()
        monitor.pathUpdateHandler = { [weak self] path in
            guard let self else { return }
            let wifiIp = Self.getLocalWiFiAddress() ?? ""
            let signature = "\(path.status)-\(wifiIp)"
            Task { @MainActor in
                let prevWifiIp = self.lastWifiIp
                let changed = !self.lastPathSignature.isEmpty && signature != self.lastPathSignature
                self.lastPathSignature = signature
                self.lastWifiIp = wifiIp

                guard !self.isManualUnpair else { return }

                // If Wi-Fi disconnected completely, automatically join the paired Android hotspot!
                if self.isBound && wifiIp.isEmpty && !(self.connectionState == .connected && self.isSocketAlive) {
                    self.attemptAutoJoinAndroidHotspot(reason: "wifi disconnected")
                }

                guard path.status == .satisfied, changed else { return }

                // Never knock a healthy live socket into .reconnecting on background cellular/AWDL/utun churn!
                if self.isSocketAlive && self.webSocketTask?.state == .running {
                    if self.connectionState != .connected && self.isBound && self.activeSessionToken != nil {
                        self.connectionState = .connected
                        self.statusDetail = "Ready"
                        self.errorBanner = nil
                    }
                    // If Wi-Fi IP actually changed, probe the existing socket softly instead of tearing it down
                    if !wifiIp.isEmpty && wifiIp != prevWifiIp {
                        self.sendHeartbeatProbe()
                    }
                    return
                }

                if self.isBound {
                    self.startDiscovery()
                } else if self.connectionState == .disconnected {
                    self.startDiscovery()
                }
            }
        }
        self.pathMonitor = monitor
        monitor.start(queue: DispatchQueue.global(qos: .utility))
    }

    func startDiscovery() {
        // Never disrupt a healthy live connection — self-heal UI state if anything bumped it
        if isSocketAlive && webSocketTask?.state == .running {
            if isBound && activeSessionToken != nil && connectionState != .connected {
                connectionState = .connected
                statusDetail = "Ready"
                errorBanner = nil
            }
            return
        }
        // Let an in-flight connect attempt finish its 9s watchdog instead of resetting it
        if connectionState == .connecting && Date().timeIntervalSince(connectStartedAt) < 9.0 {
            return
        }
        isManualUnpair = false
        errorBanner = nil
        reconnectTask?.cancel()
        if isBound {
            connectionState = .reconnecting
            statusDetail = "Finding Actual phone on Wi-Fi..."
        } else {
            connectionState = .searching
            statusDetail = "Looking for your Actual phone on Wi-Fi or Hotspot..."
        }
        discoveredHostIp = defaults.string(forKey: Keys.boundHostIp)

        // 1. Try saved bound IP directly in parallel right away (fastest path on same Wi-Fi / Hotspot)
        if isBound,
           let savedIp = discoveredHostIp,
           !savedIp.isEmpty,
           !savedIp.hasPrefix("ws://"),
           !savedIp.hasPrefix("wss://"),
           let token = defaults.string(forKey: Keys.boundToken),
           !token.isEmpty {
            let failedRecently = failedHostCooldown[savedIp].map { Date().timeIntervalSince($0) < 1.0 } ?? false
            if !failedRecently {
                connectWebSocket(address: savedIp, pin: nil, token: token)
            }
        }
        // If Wi-Fi has no local IP yet, also nudge Hotspot auto-join immediately in parallel
        if isBound && Self.getLocalWiFiAddress() == nil && !isManualUnpair {
            attemptAutoJoinAndroidHotspot(reason: "discovery without wifi ip")
        }

        // 2. Start instant UDP presence beacon listener (reads real packet sender IP via recvfrom)
        beaconListener?.stop()
        let listener = UdpBeaconListener(port: ActorConstants.udpDiscoveryPort) { [weak self] foundIp in
            Task { @MainActor in
                guard let self, !(self.connectionState == .connected && self.isSocketAlive) else { return }
                self.handleHostFound(foundIp, bypassCooldown: true)
            }
        }
        beaconListener = listener
        listener.start()

        // 3. Start Bonjour/mDNS browsing concurrently
        stopBrowser()
        let descriptor = NWBrowser.Descriptor.bonjour(type: ActorConstants.mdnsServiceType, domain: "local.")
        let nwBrowser = NWBrowser(for: descriptor, using: NWParameters.tcp)
        self.browser = nwBrowser

        nwBrowser.browseResultsChangedHandler = { [weak self] results, _ in
            guard let self else { return }
            let services: [(String, String, String)] = results.compactMap { result in
                if case let .service(name, type, domain, _) = result.endpoint {
                    return (name, type, domain)
                }
                return nil
            }
            Task { @MainActor in
                for (name, type, domain) in services {
                    self.resolveBonjourEndpoint(name: name, type: type, domain: domain)
                }
            }
        }
        nwBrowser.start(queue: .main)

        // 4. Probe known local IPs & current Wi-Fi/Hotspot subnet in parallel
        discoveryProbeTask?.cancel()
        discoveryProbeTask = Task { [weak self] in
            guard let self else { return }
            await self.probeCommonHostAddresses()
        }
    }

    private func stopBrowser() {
        browser?.cancel()
        browser = nil
    }

    private func resolveBonjourEndpoint(name: String, type: String, domain: String) {
        let endpoint = NWEndpoint.service(name: name, type: type, domain: domain, interface: nil)
        let connection = NWConnection(to: endpoint, using: .tcp)
        connection.stateUpdateHandler = { [weak self] state in
            if case .ready = state,
               case let .hostPort(host, _) = connection.currentPath?.remoteEndpoint {
                let ip = ActorClient.cleanHostString(String(describing: host))
                connection.cancel()
                Task { @MainActor in
                    self?.handleHostFound(ip)
                }
            } else if case .failed = state {
                connection.cancel()
            }
        }
        connection.start(queue: .main)
    }

    private func probeCommonHostAddresses() async {
        var candidates: [String] = []
        // Prioritize every remembered local Wi-Fi/Hotspot address before subnet scan
        candidates.append(contentsOf: knownHostAddresses.filter { !$0.hasPrefix("ws://") && !$0.hasPrefix("wss://") })
        if let saved = defaults.string(forKey: Keys.boundHostIp), !saved.isEmpty, !saved.hasPrefix("ws://"), !saved.hasPrefix("wss://") {
            candidates.append(saved)
        }
        if !manualHostIp.trimmingCharacters(in: .whitespaces).isEmpty {
            candidates.append(manualHostIp.trimmingCharacters(in: .whitespaces))
        }
        candidates.append(contentsOf: ["192.168.43.1", "192.168.49.1", "172.20.10.2", "172.20.10.3", "192.168.137.1"])

        if let localIp = Self.getLocalWiFiAddress() {
            let parts = localIp.split(separator: ".")
            if parts.count == 4 {
                let prefix = "\(parts[0]).\(parts[1]).\(parts[2])."
                for hostNum in 1...254 {
                    let ip = "\(prefix)\(hostNum)"
                    if ip != localIp {
                        candidates.append(ip)
                    }
                }
            }
        }

        let unique = Array(NSOrderedSet(array: candidates).compactMap { $0 as? String })
        let localPrefix = Self.getLocalWiFiAddress().flatMap { addr -> String? in
            let parts = addr.split(separator: ".")
            return parts.count == 4 ? "\(parts[0]).\(parts[1]).\(parts[2])." : nil
        }
        // Sort priority: fast-check saved/same-subnet IPs first, never block behind stale unreachable IPs
        let savedBoundIp = defaults.string(forKey: Keys.boundHostIp)
        let knownSet = Set(knownHostAddresses)
        let rank: (String) -> Int = { ip in
            if ip == savedBoundIp { return 0 }
            if let lp = localPrefix, ip.hasPrefix(lp) { return 1 }
            if knownSet.contains(ip) { return 2 }
            return 3
        }
        let priorityCandidates = unique.sorted { rank($0) < rank($1) }

        // Give a direct saved-IP or UDP beacon attempt a brief head start so we don't flood Wi-Fi
        let hasDirectConnect = await MainActor.run { self.connectionState == .connecting }
        if hasDirectConnect {
            try? await Task.sleep(nanoseconds: 550_000_000)
            guard !Task.isCancelled else { return }
            let alreadyConnected = await MainActor.run { self.connectionState == .connected && self.isSocketAlive }
            if alreadyConnected { return }
        }

        await withTaskGroup(of: String?.self) { group in
            var index = 0
            let batchSize = 20
            while index < priorityCandidates.count && !Task.isCancelled {
                if await MainActor.run(body: { self.connectionState == .connected && self.isSocketAlive }) {
                    group.cancelAll()
                    return
                }
                let slice = priorityCandidates[index..<min(index + batchSize, priorityCandidates.count)]
                index += batchSize
                for ip in slice {
                    group.addTask {
                        let reachable = await Self.tcpProbe(ip: ip, port: ActorConstants.wsPort, timeoutMs: 500)
                        return reachable ? ip : nil
                    }
                }
                for await found in group {
                    if let found {
                        await MainActor.run {
                            self.handleHostFound(found, bypassCooldown: true)
                        }
                        group.cancelAll()
                        return
                    }
                }
            }
        }

        guard !Task.isCancelled else { return }
        let stillDisconnected = !(connectionState == .connected && isSocketAlive) && connectionState != .connecting
        if stillDisconnected {
            if isBound && !isManualUnpair {
                // Keep retrying automatically every 2.0s until both phones are connected
                connectionState = .reconnecting
                statusDetail = "Waiting for Actual phone on same Wi-Fi/Hotspot..."
                reconnectTask?.cancel()
                reconnectTask = Task { [weak self] in
                    try? await Task.sleep(nanoseconds: 2_000_000_000)
                    guard !Task.isCancelled else { return }
                    await MainActor.run {
                        guard let self, self.isBound, !self.isManualUnpair, !(self.connectionState == .connected && self.isSocketAlive) else { return }
                        self.startDiscovery()
                    }
                }
            } else if discoveredHostIp == nil {
                connectionState = .disconnected
                statusDetail = "Actual phone not found yet. Make sure both phones are on the same Wi-Fi or Hotspot."
            }
        }
    }

    private func handleHostFound(_ ip: String, bypassCooldown: Bool = false) {
        if isSocketAlive && webSocketTask?.state == .running { return }
        // Don't kill an active connect handshake started less than 9.0s ago
        if connectionState == .connecting && Date().timeIntervalSince(connectStartedAt) < 9.0 { return }
        if !bypassCooldown, let failedAt = failedHostCooldown[ip], Date().timeIntervalSince(failedAt) < 2.5 {
            return
        }
        discoveredHostIp = ip
        manualHostIp = ip

        if isBound, let token = defaults.string(forKey: Keys.boundToken), !token.isEmpty {
            connectWebSocket(address: ip, pin: nil, token: token)
        } else {
            connectionState = .foundNeedsPasscode
            statusDetail = "Found your Actual phone at \(ip)"
        }
    }

    func connectWithManualIp(_ ip: String) {
        let trimmed = ip.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return }
        errorBanner = nil
        discoveredHostIp = trimmed
        manualHostIp = trimmed
        if isBound, let token = defaults.string(forKey: Keys.boundToken), !token.isEmpty {
            connectWebSocket(address: trimmed, pin: nil, token: token)
        } else {
            connectionState = .foundNeedsPasscode
            statusDetail = "Ready to pair with \(trimmed)"
        }
    }

    func submitPasscode(_ rawPin: String) {
        let pin = rawPin.filter(\.isNumber)
        guard pin.count == 6 else {
            errorBanner = "Enter the 6-digit passcode shown on your Actual phone."
            return
        }
        let target = discoveredHostIp
            ?? (!manualHostIp.trimmingCharacters(in: .whitespaces).isEmpty ? manualHostIp.trimmingCharacters(in: .whitespaces) : nil)

        guard let address = target else {
            errorBanner = "Actual phone not found yet. Check Wi-Fi or Hotspot, or enter its IP."
            return
        }
        errorBanner = nil
        connectWebSocket(address: address, pin: pin, token: nil)
    }

    private func connectWebSocket(address: String, pin: String?, token: String?) {
        closeSocketOnly()
        pendingPasscode = pin
        activeHostAddress = address
        connectStartedAt = Date()
        consecutiveHeartbeatFailures = 0
        connectionState = .connecting
        statusDetail = "Connecting to Actual phone..."

        let cleanAddr = address.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !cleanAddr.isEmpty,
              let url = URL(string: "ws://\(cleanAddr):\(ActorConstants.wsPort)") else {
            errorBanner = "Invalid Actual phone address."
            connectionState = .disconnected
            return
        }

        let task = urlSession.webSocketTask(with: url)
        // Allow up to 16 MB JSON payloads (default 1 MB drops large SMS/Contacts syncs and causes disconnect loops!)
        task.maximumMessageSize = 16 * 1024 * 1024
        self.webSocketTask = task
        task.resume()

        // Start receive loop before sending AUTH so replies are never missed
        receiveLoop(task: task, hostAddress: cleanAddr)

        // 12.0s handshake watchdog so Wi-Fi power-save wakeups finish cleanly without false disconnects
        connectWatchdogTask?.cancel()
        connectWatchdogTask = Task { [weak self] in
            try? await Task.sleep(nanoseconds: 12_000_000_000)
            guard !Task.isCancelled else { return }
            await MainActor.run {
                guard let self, self.webSocketTask === task, !(self.connectionState == .connected && self.isSocketAlive) else { return }
                self.failedHostCooldown[cleanAddr] = Date()
                self.handleSocketClosed(hostAddress: cleanAddr, task: task)
            }
        }

        sendEnvelope(
            SignalingEnvelope(
                type: "HELLO",
                deviceId: deviceId,
                deviceName: UIDevice.current.name,
                role: "terminal",
                timestamp: Int64(Date().timeIntervalSince1970 * 1000)
            )
        )
        sendEnvelope(
            SignalingEnvelope(
                type: "AUTH",
                deviceId: deviceId,
                token: token,
                pin: pin
            )
        )
    }

    private func receiveLoop(task: URLSessionWebSocketTask, hostAddress: String) {
        task.receive { [weak self] result in
            guard let self else { return }
            Task { @MainActor in
                // Ignore callbacks from superseded/canceled sockets so they never kill a live connection
                guard self.webSocketTask === task else { return }
                switch result {
                case .success(let message):
                    switch message {
                    case .string(let text):
                        self.handleIncomingText(text, hostAddress: hostAddress)
                    case .data(let binary):
                        self.handleIncomingBinary(binary)
                    @unknown default:
                        break
                    }
                    self.receiveLoop(task: task, hostAddress: hostAddress)
                case .failure:
                    self.failedHostCooldown[hostAddress] = Date()
                    self.handleSocketClosed(hostAddress: hostAddress, task: task)
                }
            }
        }
    }

    private func handleIncomingText(_ text: String, hostAddress: String) {
        guard let data = text.data(using: .utf8),
              let env = try? JSONDecoder().decode(SignalingEnvelope.self, from: data) else {
            return
        }
        lastServerResponseAt = Date()
        consecutiveHeartbeatFailures = 0

        // Self-heal: receiving any authenticated message proves this socket is live and connected
        if isBound && activeSessionToken != nil && env.type != "HELLO" && env.type != "AUTH_ERROR" && env.type != "AUTH_OK" {
            if !isSocketAlive || connectionState != .connected {
                connectWatchdogTask?.cancel()
                connectWatchdogTask = nil
                beaconListener?.stop()
                beaconListener = nil
                stopBrowser()
                discoveryProbeTask?.cancel()
                discoveryProbeTask = nil
                isSocketAlive = true
                connectionState = .connected
                statusDetail = "Ready"
                errorBanner = nil
                reconnectAttempt = 0
                startHeartbeat()
                startAutoSyncLoop()
            }
        }

        switch env.type {
        case "AUTH_OK":
            // Stop concurrent discovery and connect watchdog once authenticated
            connectWatchdogTask?.cancel()
            connectWatchdogTask = nil
            beaconListener?.stop()
            beaconListener = nil
            stopBrowser()
            discoveryProbeTask?.cancel()
            discoveryProbeTask = nil
            failedHostCooldown.removeAll()

            let token = env.sessionToken ?? ""
            activeSessionToken = token
            pendingPasscode = nil
            defaults.set(true, forKey: Keys.isBound)
            defaults.set(hostAddress, forKey: Keys.boundHostIp)
            defaults.set(token, forKey: Keys.boundToken)
            isBound = true
            discoveredHostIp = hostAddress
            persistPeerConfigToKeychain()
            reconnectAttempt = 0
            isSocketAlive = true
            lastServerResponseAt = Date()
            connectionState = .connected
            statusDetail = "Ready"
            errorBanner = nil
            audioStatusNote = nil
            if let codec = env.codec { activeAudioCodec = codec }
            if let sec = env.securityHardened { securityHardened = sec }
            if let serverBlocked = env.blockedNumbers {
                blockedNumbers = serverBlocked
                defaults.set(serverBlocked, forKey: Keys.blockedNumbers)
            }
            if let hsSsid = env.hotspotSsid, !hsSsid.isEmpty {
                updateAndroidHotspotCredentials(ssid: hsSsid, password: env.hotspotPassword ?? androidHotspotPassword)
            }
            if let mp = env.mirrorPort, mp > 0 && mp <= 65535 {
                mirrorPort = UInt16(mp)
            }
            startHeartbeat()
            sendHeartbeatProbe()
            startAutoSyncLoop()
            NotificationHelper.shared.requestAuthorization()
            ensureMicrophonePermission()
            BackgroundKeepAlive.shared.setEnabled(keepAliveWhileLocked && callState == .idle)
            if pendingHangupOnReconnect {
                let reqId = pendingHangupRequestId
                sendEnvelope(SignalingEnvelope(type: "HANGUP", deviceId: deviceId, requestId: reqId, reason: "delayed_hangup"))
                clearPendingHangup()
            }
            // Keep live calls crystal-clear on reconnect: only sync deltas when idle.
            if callState == .idle {
                if !hasSyncedContactsOnce {
                    sendEnvelope(SignalingEnvelope(type: "SYNC_CONTACTS", deviceId: deviceId))
                }
                sendDeltaSmsRequest()
                sendDeltaCallLogRequest()
                lastFullSyncAt = Date()
            } else {
                pendingPostCallSync = true
            }
            applySharedControlStateIfNewer()
            let hadPendingWidgetCmds = !SharedWidgetStore.peekPendingCommands().isEmpty
            consumePendingWidgetControlCommands()
            if !hadPendingWidgetCmds {
                requestDeviceState()
                syncControlWidgetSnapshot(forceReload: true)
            }

        case "AUTH_ERROR":
            pendingPasscode = nil
            if isBound {
                unpairPhones()
            } else {
                connectionState = .wrongPasscode
                statusDetail = "Passcode did not match"
                errorBanner = env.message ?? "Wrong passcode. Check your Actual phone and try again."
            }

        case "HOST_STATUS":
            if let devId = env.deviceId, !devId.isEmpty {
                peerDeviceId = devId
                defaults.set(devId, forKey: Keys.peerDeviceId)
            }
            if let devName = env.deviceName, !devName.isEmpty {
                peerDeviceName = devName
                defaults.set(devName, forKey: Keys.peerDeviceName)
            }
            if let vName = env.appVersionName, !vName.isEmpty {
                peerAppVersionName = vName
            }
            if let vCode = env.appVersionCode, vCode > 0 {
                peerAppVersionCode = vCode
            }
            var discovered: [String] = env.knownAddresses ?? []
            if let lip = env.localIp, !lip.isEmpty { discovered.append(lip) }
            if let active = activeHostAddress, !active.isEmpty { discovered.append(active) }
            rememberKnownAddresses(discovered)
            persistPeerConfigToKeychain()
            if let slots = env.simSlots, !slots.isEmpty {
                self.simSlots = slots
                if !slots.contains(where: { $0.slotIndex == selectedSimSlot && $0.ready }),
                   let readySlot = slots.first(where: \.ready) {
                    selectedSimSlot = readySlot.slotIndex
                }
            } else if let carrier = env.simCarrier {
                self.simSlots = [
                    SimSlotInfo(
                        slotIndex: 0,
                        label: "SIM 1",
                        carrier: carrier,
                        ready: env.simReady ?? true,
                        signalBars: (env.simReady ?? true) ? 4 : 0,
                        networkType: "LTE",
                        accountId: nil
                    )
                ]
            }

        case "CALL_STATE":
            let nextState = RemoteCallState(rawValue: env.state ?? "IDLE") ?? .idle
            let prevState = callState
            // Never open the Call Interface screen if disconnected, mid-disconnect, or right after user hung up
            if (nextState == .dialing || nextState == .ringing || nextState == .active) &&
                (!isSocketAlive || connectionState != .connected || pendingHangupOnReconnect) {
                return
            }
            if let slot = env.simSlot {
                selectedSimSlot = slot
            }
            if let dir = env.direction {
                callDirection = dir
            }
            if let reqId = env.requestId {
                activeRequestId = reqId
            }
            // Verify number: only accept number update when non-empty and not replacing a live outgoing call unexpectedly
            if let num = env.number, !num.isEmpty {
                if prevState == .idle || callDirection == "in" || activeNumber.isEmpty || Self.phoneMatchKey(num) == Self.phoneMatchKey(activeNumber) {
                    activeNumber = num
                }
            }

            if nextState == .ringing && callDirection == "in" && prevState != .ringing {
                callStartedAt = Date()
                callState = .ringing
                BackgroundKeepAlive.shared.pauseForCall()
                // Immediately acknowledge so Actual Android phone stays silent instead of falling back to local ring
                sendEnvelope(
                    SignalingEnvelope(
                        type: "INCOMING_ACK",
                        deviceId: deviceId,
                        number: activeNumber,
                        simSlot: selectedSimSlot,
                        requestId: activeRequestId
                    )
                )
                let callerLabel = contactName(for: activeNumber) ?? activeNumber
                NotificationHelper.shared.stopPreview()
                isPreviewingRingtone = false
                if callKitEnabled {
                    applyRingtoneToCallKit()
                    callKit.reportIncomingCall(handle: activeNumber, displayName: callerLabel) { [weak self] error in
                        Task { @MainActor in
                            guard let self else { return }
                            if error != nil {
                                NotificationHelper.shared.startRingtone(
                                    vibrate: self.vibrateForIncomingCall,
                                    ringtonePreset: self.ringtonePreset,
                                    customFileName: self.customRingtoneFileName,
                                    vibratePattern: self.incomingVibratePattern
                                )
                                NotificationHelper.shared.notifyIncomingCall(
                                    caller: callerLabel,
                                    simLabel: "SIM \(self.selectedSimSlot + 1)",
                                    ringtonePreset: self.ringtonePreset,
                                    customFileName: self.customRingtoneFileName
                                )
                            } else if self.vibrateForIncomingCall {
                                NotificationHelper.shared.startIncomingVibrateOnly(pattern: self.incomingVibratePattern)
                            }
                        }
                    }
                } else {
                    NotificationHelper.shared.startRingtone(
                        vibrate: vibrateForIncomingCall,
                        ringtonePreset: ringtonePreset,
                        customFileName: customRingtoneFileName,
                        vibratePattern: incomingVibratePattern
                    )
                    NotificationHelper.shared.notifyIncomingCall(
                        caller: callerLabel,
                        simLabel: "SIM \(selectedSimSlot + 1)",
                        ringtonePreset: ringtonePreset,
                        customFileName: customRingtoneFileName
                    )
                }
            } else if nextState == .active && prevState != .active {
                NotificationHelper.shared.stopRingtone()
                NotificationHelper.shared.clearIncomingCallNotification()
                BackgroundKeepAlive.shared.pauseForCall()
                callStartedAt = Date()
                callState = .active
                CallHaptics.callConnected()
                if callDirection == "out" {
                    callKit.reportOutgoingCallConnected()
                }
                startAudioBridgeIfNeeded(udpPort: ActorConstants.udpPort, forceRestart: false)
                audioBridge?.ensureEngineRunning(speakerOn: speakerOn)
                audioBridge?.setMuted(muted)
                startCallTimer()
            } else if nextState == .idle || nextState == .ended || nextState == .failed {
                clearPendingHangup()
                NotificationHelper.shared.stopRingtone()
                NotificationHelper.shared.clearIncomingCallNotification()
                callKit.reportCallEnded(reason: nextState == .failed ? .failed : .remoteEnded)
                if prevState != .idle {
                    if nextState == .failed {
                        CallHaptics.callFailed()
                    } else {
                        CallHaptics.callEnded()
                    }
                }
                let wasIncomingMissed = (callDirection == "in" && prevState == .ringing)
                if wasIncomingMissed && !activeNumber.isEmpty {
                    missedCallsCount += 1
                    syncAppBadge()
                    NotificationHelper.shared.notifyMissedCall(
                        caller: contactName(for: activeNumber) ?? activeNumber,
                        simLabel: "SIM \(selectedSimSlot + 1)",
                        badgeCount: currentBadgeCount
                    )
                }
                if !activeNumber.isEmpty && (prevState == .active || prevState == .dialing || prevState == .ringing) {
                    let callType = wasIncomingMissed ? "missed" : (callDirection == "in" ? "incoming" : "outgoing")
                    recordRecent(number: activeNumber, simSlot: selectedSimSlot, duration: callDurationSec, callType: callType)
                }
                stopCallTimer()
                audioBridge?.stop()
                audioBridge = nil
                activeAudioBridgePort = nil
                audioStatusNote = nil
                muted = false
                speakerOn = false
                isOnHold = false
                isRecording = false
                waitingNumber = nil
                waitingRequestId = nil
                callKit.isSpeakerOn = false
                callDurationSec = 0
                callDirection = "out"
                activeRequestId = nil
                activeNumber = ""
                callState = .idle
                triggerDialCooldown()
                if isBound && keepAliveWhileLocked {
                    BackgroundKeepAlive.shared.resumeAfterCall()
                }
                if nextState == .failed {
                    errorBanner = env.reason ?? "Call could not be completed."
                }
                flushPendingPostCallSyncIfNeeded()
            } else {
                callState = nextState
                if nextState == .dialing && callDirection == "out" {
                    startAudioBridgeIfNeeded(udpPort: ActorConstants.udpPort, forceRestart: false)
                }
            }

        case "USSD_STATE":
            let code = env.ussdCode ?? ussdSession?.code ?? ""
            let state = env.state ?? "response"
            let message = env.message ?? (state == "running" ? "Running \(code)..." : "Done")
            let slot = env.simSlot ?? selectedSimSlot
            let reqId = env.requestId
            let canReply = env.canReply ?? (state == "menu")
            let canCancel = env.canCancel ?? canReply

            // Ignore stale responses for USSD requests the user already closed/cancelled
            if let reqId, cancelledUssdRequestIds.contains(reqId) {
                return
            }
            if let activeId = activeUssdRequestId, let reqId, reqId != activeId {
                return
            }

            if state == "running" || state == "menu" {
                if let reqId, !reqId.isEmpty {
                    activeUssdRequestId = reqId
                }
                ussdTimeoutTask?.cancel()
                let waitSec: UInt64 = (state == "menu") ? 60 : 45
                let expectedReqId = activeUssdRequestId
                ussdTimeoutTask = Task { [weak self] in
                    try? await Task.sleep(nanoseconds: waitSec * 1_000_000_000)
                    guard !Task.isCancelled else { return }
                    await MainActor.run {
                        guard let self,
                              self.activeUssdRequestId == expectedReqId,
                              self.ussdSession?.status == "running" || self.ussdSession?.status == "menu" else { return }
                        self.activeUssdRequestId = nil
                        self.ussdSession = UssdSessionState(
                            code: code,
                            status: "error",
                            message: "Carrier USSD session timed out. Dial \(code) again.",
                            simSlot: slot,
                            requestId: expectedReqId,
                            canReply: false,
                            canCancel: false
                        )
                    }
                }
            } else {
                ussdTimeoutTask?.cancel()
                ussdTimeoutTask = nil
                activeUssdRequestId = nil
            }

            // Never pop a USSD modal over an active or ringing phone call; send a quiet notification instead
            if callState != .idle {
                if state == "response" || state == "error" || state == "menu" {
                    NotificationHelper.shared.notifyUssd(code: code, text: message)
                }
                return
            }

            ussdSession = UssdSessionState(
                code: code,
                status: state,
                message: message,
                simSlot: slot,
                requestId: reqId,
                canReply: canReply,
                canCancel: canCancel
            )
            if state == "response" || state == "error" {
                NotificationHelper.shared.notifyUssd(code: code, text: message)
            }

        case "AUDIO_START":
            if let hal = env.audioHalStatus {
                switch hal {
                case "NO_ROOT_PRIVILEGE":
                    audioStatusNote = "Install & reboot Magisk Audio Helper on Actual phone for voice."
                case "UNSUPPORTED_VOICE_CALL_SOURCE":
                    audioStatusNote = "Actual phone ROM blocked call audio capture."
                case "UNSUPPORTED_TELEPHONY_SINK":
                    audioStatusNote = "Listening enabled (ROM lacks mic uplink sink)."
                default:
                    audioStatusNote = "Connecting voice audio..."
                }
            } else {
                audioStatusNote = "Connecting voice audio..."
            }
            let udpPort = UInt16(env.udpPort ?? Int(ActorConstants.udpPort))
            startAudioBridgeIfNeeded(udpPort: udpPort, forceRestart: false)
            audioBridge?.ensureEngineRunning(speakerOn: speakerOn)

        case "AUDIO_STOP":
            audioBridge?.stop()
            audioBridge = nil
            activeAudioBridgePort = nil
            audioStatusNote = nil

        case "CONTACTS_DATA":
            guard !hasSyncedContactsOnce || pendingManualContactUpdate else { break }
            let incoming = env.contacts ?? []
            let onlyAddNew = hasSyncedContactsOnce
            let added = mergeContacts(incoming, onlyAddNew: onlyAddNew)
            let isFirstSync = !hasSyncedContactsOnce
            hasSyncedContactsOnce = true
            pendingManualContactUpdate = false
            defaults.set(true, forKey: Keys.contactsSyncedOnce)
            if isFirstSync {
                contactStatusMessage = "Saved \(contacts.count) contacts from Actual phone."
            } else if added > 0 {
                contactStatusMessage = "Added \(added) new contacts (\(contacts.count) total)."
            } else {
                contactStatusMessage = "Contacts are up to date (\(contacts.count) total)."
            }

        case "SMS_HISTORY":
            mergeSmsHistory(env.messages ?? [])

        case "CALL_LOG_DATA":
            let incoming = env.callLogs ?? []
            if !incoming.isEmpty {
                let mergedLogs: [RecentCallEntry]
                if env.isDelta == true {
                    var byId: [String: RecentCallEntry] = [:]
                    for existing in recents { byId[existing.id] = existing }
                    for item in incoming { byId[item.id] = item }
                    mergedLogs = Array(byId.values)
                } else {
                    mergedLogs = incoming
                }
                let sorted = mergedLogs.sorted { ($0.timestampMs ?? 0) > ($1.timestampMs ?? 0) }
                recents = sorted
                if let maxTs = sorted.compactMap(\.timestampMs).max() {
                    updateCallLogSyncCursor(maxTs)
                }
                let toSave = Array(sorted.prefix(500))
                recentsPersistTask?.cancel()
                recentsPersistTask = Task.detached(priority: .utility) {
                    if let encoded = try? JSONEncoder().encode(toSave) {
                        UserDefaults.standard.set(encoded, forKey: Keys.recents)
                    }
                }
            }

        case "SMS_SENT":
            if let msg = env.smsMessage {
                smsMutationEpoch &+= 1
                let reqKey = env.requestId ?? msg.requestId ?? ""
                let prevStatus = smsMessages.first(where: {
                    (!reqKey.isEmpty && ($0.id == "out-\(reqKey)" || $0.requestId == reqKey)) || $0.id == msg.id
                })?.status
                if !reqKey.isEmpty {
                    smsMessages.removeAll { $0.id == "out-\(reqKey)" || $0.requestId == reqKey }
                }
                var resolved = msg
                if prevStatus == "delivered" && resolved.status == "sent" {
                    resolved.status = "delivered"
                    resolved.error = nil
                } else if resolved.status == "sent" || resolved.status == "delivered" {
                    resolved.error = nil
                }
                upsertSms(resolved)
            }
            if env.success == false {
                let target = env.smsMessage?.address ?? "recipient"
                errorBanner = env.message ?? "Message failed to send. Tap Retry on the message."
                NotificationHelper.shared.notifySmsFailed(recipient: contactName(for: target) ?? target)
            }

        case "SMS_STATUS":
            if let reqId = env.requestId, let dStatus = env.deliveryStatus {
                if let idx = smsMessages.firstIndex(where: { $0.requestId == reqId || $0.id == "out-\(reqId)" }) {
                    smsMutationEpoch &+= 1
                    smsMessages[idx].status = dStatus
                    if dStatus == "sent" || dStatus == "delivered" {
                        smsMessages[idx].error = nil
                    } else if let err = env.message {
                        smsMessages[idx].error = err
                    }
                    persistSms()
                }
            }

        case "CALL_WAITING":
            waitingNumber = env.waitingNumber
            waitingRequestId = env.waitingRequestId

        case "CALL_SILENCED":
            NotificationHelper.shared.stopRingtone()
            isRingerSilenced = true

        case "RECORDING_STATE":
            if let rec = env.recording { isRecording = rec }
            if let list = env.recordings { recordings = list }

        case "RECORDINGS_DATA":
            if let list = env.recordings { recordings = list }

        case "BLOCKED_LIST":
            if let list = env.blockedNumbers {
                blockedNumbers = list
                defaults.set(list, forKey: Keys.blockedNumbers)
            }

        case "DEVICE_STATE":
            deviceControlBusy = false
            let now = Date()
            let respReqId = env.requestId
            // Drop expired override locks
            pendingControlOverrides = pendingControlOverrides.filter { $0.value.expiresAt > now }

            func shouldAccept(_ key: String) -> Bool {
                guard let pending = pendingControlOverrides[key] else { return true }
                if let respReqId, respReqId == pending.reqId {
                    pendingControlOverrides.removeValue(forKey: key)
                    return true
                }
                return false
            }

            var updated = remoteDeviceState
            if let v = env.mobileDataEnabled, shouldAccept("mobile_data") { updated.mobileDataEnabled = v }
            if let v = env.dataSimSlot, shouldAccept("data_sim") { updated.dataSimSlot = v }
            if let v = env.hotspotEnabled, shouldAccept("hotspot") { updated.hotspotEnabled = v }
            if let hsSsid = env.hotspotSsid, !hsSsid.isEmpty {
                updated.hotspotSsid = hsSsid
                updated.hotspotPassword = env.hotspotPassword ?? updated.hotspotPassword
                if hsSsid != androidHotspotSsid || (env.hotspotPassword ?? androidHotspotPassword) != androidHotspotPassword {
                    updateAndroidHotspotCredentials(ssid: hsSsid, password: env.hotspotPassword ?? androidHotspotPassword)
                }
            }
            if let v = env.wifiEnabled, shouldAccept("wifi") { updated.wifiEnabled = v }
            if let v = env.bluetoothEnabled, shouldAccept("bluetooth") { updated.bluetoothEnabled = v }
            if let v = env.airplaneModeEnabled, shouldAccept("airplane_mode") { updated.airplaneModeEnabled = v }
            if let v = env.flashlightEnabled, shouldAccept("flashlight") { updated.flashlightEnabled = v }
            if let v = env.ringerMode, shouldAccept("ringer_mode") { updated.ringerMode = v }
            if let v = env.batteryPercent { updated.batteryPercent = v }
            if let v = env.batteryCharging { updated.batteryCharging = v }
            if let v = env.screenOn { updated.screenOn = v }
            if let msg = env.message, !msg.isEmpty {
                updated.lastStatusMessage = msg
                updated.lastStatusOk = env.success ?? true
            }
            updated.lastUpdatedAt = now
            remoteDeviceState = updated
            syncControlWidgetSnapshot()

        case "AUDIO_CHIP_DIAGNOSTICS_CHUNK":
            handleAudioChipDiagnosticsChunk(env)

        case "SCREEN_MIRROR_STATE":
            if let active = env.mirrorActive {
                mirrorActive = active
            }
            if let mp = env.mirrorPort, mp > 0 && mp <= 65535 {
                let nextPort = UInt16(mp)
                mirrorPort = nextPort
                if mirrorActive && !mirrorTcpConnected {
                    connectMirrorTcp(port: nextPort)
                }
            }
            if let q = env.screenQuality, !q.isEmpty {
                mirrorQuality = q
            }
            if let w = env.screenWidth, let h = env.screenHeight, w > 0, h > 0 {
                mirrorResolution = CGSize(width: w, height: h)
            }
            if let msg = env.message {
                mirrorStatusMessage = msg
            }

        case "APK_UPDATE_READY":
            apkUploadInProgress = false
            apkUploadProgress = 1.0
            apkUpdateError = false
            apkUpdateStatus = env.message ?? "APK verified and ready to install."
            if let reqId = env.requestId,
               let pkg = env.apkPackageName,
               let vName = env.appVersionName,
               let vCode = env.appVersionCode {
                stagedApkUpdate = StagedApkUpdateInfo(
                    requestId: reqId,
                    fileName: env.apkFileName ?? "update.apk",
                    packageName: pkg,
                    versionName: vName,
                    versionCode: vCode,
                    sizeBytes: env.apkSizeBytes ?? 0,
                    currentVersionName: peerAppVersionName.isEmpty ? nil : peerAppVersionName,
                    currentVersionCode: peerAppVersionCode > 0 ? peerAppVersionCode : nil
                )
            }

        case "APK_INSTALL_STATUS":
            if let p = env.apkProgress {
                apkUploadProgress = p
            }
            let ok = env.success ?? true
            apkUpdateError = !ok
            if !ok {
                apkUploadTask?.cancel()
                apkUploadInProgress = false
                stagedApkUpdate = nil
            }
            if let msg = env.message, !msg.isEmpty {
                apkUpdateStatus = msg
            }

        case "SMS_RECEIVED":
            let from = env.from ?? "Message"
            if isBlocked(from) { return }
            let body = env.preview ?? env.body ?? ""
            let ts = env.timestamp ?? Int64(Date().timeIntervalSince1970 * 1000)
            let slot = env.simSlot ?? selectedSimSlot
            let incomingEntry = SmsMessageEntry(
                id: "in-\(ts)-\(from)",
                address: from,
                body: body,
                direction: "in",
                timestamp: ts,
                simSlot: slot,
                status: "sent"
            )
            let isNew = upsertSms(incomingEntry)
            recordSeenSms(incomingEntry)
            updateSmsSyncCursor(ts)
            if isNew {
                var detectedOtp: DetectedOtp? = nil
                if let code = OtpExtractor.extractCode(from: body, sender: from) {
                    let brand = OtpExtractor.brandName(for: from, body: body)
                    if autoCopyOtp {
                        UIPasteboard.general.string = code
                        let generator = UINotificationFeedbackGenerator()
                        generator.notificationOccurred(.success)
                    }
                    let otp = DetectedOtp(
                        id: "otp-\(ts)-\(code)",
                        code: code,
                        brand: brand,
                        sender: from,
                        timestamp: ts,
                        copiedAutomatically: autoCopyOtp
                    )
                    latestOtp = otp
                    detectedOtp = otp
                }
                let senderDisplay = contactName(for: from) ?? from
                let incomingKey = Self.threadMatchKey(from)
                let sameThreadOpen = !incomingKey.isEmpty && activeThreadKey == incomingKey
                if sameThreadOpen {
                    if ts > (lastReadTimestampByThread[incomingKey] ?? 0) {
                        lastReadTimestampByThread[incomingKey] = ts
                        persistLastReadByThread()
                    }
                    if manuallyUnreadThreadKeys.remove(incomingKey) != nil {
                        persistManuallyUnreadThreads()
                    }
                } else if !incomingKey.isEmpty && (lastReadTimestampByThread[incomingKey] ?? 0) >= ts {
                    // Protect new incoming SMS from being hidden as read if iPhone/Android clocks differ.
                    if manuallyUnreadThreadKeys.insert(incomingKey).inserted {
                        persistManuallyUnreadThreads()
                    }
                }
                recomputeUnreadMessagesCount()
                NotificationHelper.shared.notifySms(
                    senderDisplay: senderDisplay,
                    senderAddress: from,
                    body: body,
                    simSlot: slot,
                    badgeCount: currentBadgeCount,
                    otp: detectedOtp,
                    smsTonePreset: smsTonePreset
                )
                if vibrateForIncomingSms && callState == .idle {
                    UIImpactFeedbackGenerator(style: .medium).impactOccurred()
                }
                if callState == .idle && !sameThreadOpen {
                    let bubble = IncomingReplyBubble(
                        id: "bub-\(ts)-\(UUID().uuidString.prefix(4))",
                        senderDisplay: senderDisplay,
                        address: from,
                        body: body,
                        simSlot: slot,
                        timestamp: ts,
                        otpCode: detectedOtp?.code,
                        otpBrand: detectedOtp?.brand
                    )
                    activeReplyBubble = bubble
                    replyBubbleDismissTask?.cancel()
                    let bubbleId = bubble.id
                    replyBubbleDismissTask = Task { [weak self] in
                        try? await Task.sleep(nanoseconds: 12_000_000_000)
                        guard !Task.isCancelled else { return }
                        await MainActor.run {
                            if self?.activeReplyBubble?.id == bubbleId {
                                self?.activeReplyBubble = nil
                            }
                        }
                    }
                }
            }

        case "ERROR":
            errorBanner = env.message ?? "Unable to complete request."

        default:
            break
        }
    }

    private func handleSocketClosed(hostAddress: String, task: URLSessionWebSocketTask? = nil) {
        if let task, self.webSocketTask !== task {
            return
        }
        isSocketAlive = false
        mirrorActive = false
        mirrorFps = 0
        syncControlWidgetSnapshot()
        if apkUploadInProgress {
            apkUploadTask?.cancel()
            apkUploadInProgress = false
            apkUpdateError = true
            apkUpdateStatus = "Connection lost during APK transfer."
        }
        connectWatchdogTask?.cancel()
        connectWatchdogTask = nil
        lastServerResponseAt = .distantPast
        heartbeatTask?.cancel()
        autoSyncTask?.cancel()

        if callState != .idle {
            NotificationHelper.shared.stopRingtone()
            NotificationHelper.shared.clearIncomingCallNotification()
            audioBridge?.stop()
            audioBridge = nil
            activeAudioBridgePort = nil
            callKit.reportCallEnded(reason: .failed)
            CallHaptics.callFailed()
            if !activeNumber.isEmpty {
                recordRecent(number: activeNumber, simSlot: selectedSimSlot, duration: callDurationSec, callType: callDirection == "in" ? "missed" : "outgoing")
            }
            stopCallTimer()
            muted = false
            speakerOn = false
            callKit.isSpeakerOn = false
            callState = .idle
            callDirection = "out"
            callDurationSec = 0
            activeRequestId = nil
            activeNumber = ""
            audioStatusNote = nil
            triggerDialCooldown()
            errorBanner = "Connection lost — call ended on both phones."
            if isBound && keepAliveWhileLocked {
                BackgroundKeepAlive.shared.resumeAfterCall()
            }
        } else {
            NotificationHelper.shared.stopRingtone()
            NotificationHelper.shared.clearIncomingCallNotification()
            audioBridge?.stop()
            audioBridge = nil
            activeAudioBridgePort = nil
            callKit.reportCallEnded(reason: .failed)
            if isBound && keepAliveWhileLocked {
                BackgroundKeepAlive.shared.resumeAfterCall()
            }
        }

        // Mark any in-flight 'sending' SMS as 'failed' so Retry appears cleanly
        var updatedSending = false
        for idx in smsMessages.indices where smsMessages[idx].status == "sending" {
            smsMessages[idx].status = "failed"
            smsMessages[idx].error = "Connection interrupted — tap Retry"
            updatedSending = true
        }
        if updatedSending {
            smsMutationEpoch &+= 1
            persistSms()
        }
        guard isBound, !isManualUnpair, let token = defaults.string(forKey: Keys.boundToken), !token.isEmpty else {
            if connectionState != .wrongPasscode {
                connectionState = discoveredHostIp != nil ? .foundNeedsPasscode : .disconnected
            }
            return
        }

        connectionState = .reconnecting
        statusDetail = callState != .idle ? "Reconnecting live call..." : "Reconnecting to Actual phone..."
        reconnectAttempt += 1
        let backoffs: [Double] = [0.15, 0.45, 0.9, 1.5, 2.2]
        let delaySec = backoffs[min(max(0, reconnectAttempt - 1), backoffs.count - 1)]
        reconnectTask?.cancel()
        reconnectTask = Task {
            try? await Task.sleep(nanoseconds: UInt64(delaySec * 1_000_000_000))
            guard !Task.isCancelled else { return }
            await MainActor.run {
                if self.isBound && !self.isManualUnpair && !(self.connectionState == .connected && self.isSocketAlive) {
                    if self.reconnectAttempt >= 2 || Self.getLocalWiFiAddress() == nil {
                        self.attemptAutoJoinAndroidHotspot(reason: "reconnect attempt \(self.reconnectAttempt)")
                    }
                    // On first four retries, immediately re-try the last working IP before doing a full subnet scan
                    if self.reconnectAttempt <= 4 && !hostAddress.isEmpty {
                        self.connectWebSocket(address: hostAddress, pin: nil, token: token)
                    } else {
                        self.startDiscovery()
                    }
                }
            }
        }
    }

    private func triggerDialCooldown() {
        lastCallEndedAt = Date()
        isDialCooldown = true
        dialCooldownTask?.cancel()
        dialCooldownTask = Task { [weak self] in
            try? await Task.sleep(nanoseconds: 1_500_000_000)
            guard !Task.isCancelled else { return }
            await MainActor.run {
                self?.isDialCooldown = false
            }
        }
    }

    func placeCall(_ rawNumber: String) {
        let cleaned = EmergencyGuard.sanitize(rawNumber)
        guard !cleaned.isEmpty else {
            errorBanner = "Enter a phone number to call."
            return
        }
        if EmergencyGuard.isUssdCode(cleaned) {
            runUssdCode(cleaned)
            return
        }
        if EmergencyGuard.isEmergencyNumber(cleaned) {
            errorBanner = "Emergency numbers (\(cleaned)) cannot be placed through relay. Use your iPhone emergency dialer directly."
            return
        }
        guard connectionState == .connected,
              isSocketAlive,
              let task = webSocketTask,
              task.state == .running else {
            errorBanner = "Not connected to your Actual phone."
            if isBound && !isManualUnpair && connectionState != .reconnecting && connectionState != .connecting {
                startDiscovery()
            }
            return
        }
        guard callState == .idle else {
            return
        }
        if pendingHangupOnReconnect {
            // Do not permanently lock dialing if a previous hangup ack was missed while already connected
            clearPendingHangup()
        }
        let now = Date()
        // Block accidental re-dial right after hanging up or duplicate double-taps
        if now.timeIntervalSince(lastCallEndedAt) < 1.5 || isDialCooldown {
            return
        }
        if cleaned == lastDialNumber && now.timeIntervalSince(lastDialAt) < 2.0 {
            return
        }
        lastDialNumber = cleaned
        lastDialAt = now

        let reqId = UUID().uuidString
        let targetHost = activeHostAddress ?? discoveredHostIp ?? ""
        errorBanner = nil

        // Optimistic instant response on a live Wi-Fi socket; rolls back immediately if send fails
        CallHaptics.dialStarted()
        activeNumber = cleaned
        activeRequestId = reqId
        callDirection = "out"
        callStartedAt = Date()
        callDurationSec = 0
        callState = .dialing
        BackgroundKeepAlive.shared.pauseForCall()
        if callKitEnabled {
            callKit.reportOutgoingCallConnecting(
                handle: cleaned,
                displayName: contactName(for: cleaned) ?? cleaned
            )
        }
        startAudioBridgeIfNeeded(udpPort: ActorConstants.udpPort, forceRestart: false)
        // Re-verify engine right after CallKit finishes activating audio so early ringback is audible
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.45) { [weak self] in
            guard let self, self.callState == .dialing || self.callState == .active else { return }
            self.audioBridge?.ensureEngineRunning(speakerOn: self.speakerOn)
        }

        sendEnvelope(
            SignalingEnvelope(
                type: "DIAL",
                deviceId: deviceId,
                number: cleaned,
                simSlot: selectedSimSlot,
                requestId: reqId
            )
        ) { [weak self] error in
            if let error {
                Task { @MainActor in
                    guard let self else { return }
                    if self.activeRequestId == reqId {
                        self.callKit.reportCallEnded(reason: .failed)
                        self.audioBridge?.stop()
                        self.audioBridge = nil
                        self.activeAudioBridgePort = nil
                        self.callState = .idle
                        self.activeRequestId = nil
                        self.activeNumber = ""
                    }
                    self.errorBanner = "Connection lost — call not started."
                    self.handleSocketClosed(hostAddress: targetHost, task: task)
                    _ = error
                }
            }
        }
    }

    private func startAudioBridgeIfNeeded(udpPort: UInt16, forceRestart: Bool) {
        if !forceRestart, audioBridge != nil, activeAudioBridgePort == udpPort {
            return
        }
        let targetIp = discoveredHostIp ?? activeHostAddress
        guard let token = activeSessionToken,
              let ip = targetIp,
              !ip.hasPrefix("ws://") && !ip.hasPrefix("wss://") else {
            return
        }
        audioBridge?.stop()
        activeAudioBridgePort = udpPort
        let bridge = IosUdpAudioBridge(
            hostIp: ip,
            port: udpPort,
            sessionToken: token,
            speakerOn: speakerOn,
            muted: muted,
            aecEnabled: aecEnabled,
            micBoostEnabled: micBoostEnabled,
            onFirstPacketReceived: { [weak self] in
                Task { @MainActor in
                    if self?.callState == .dialing {
                        self?.audioStatusNote = "Live ringback / carrier audio"
                    } else if self?.audioStatusNote == "Live ringback / carrier audio" || self?.audioStatusNote == "Connecting voice audio..." {
                        self?.audioStatusNote = nil
                    }
                }
            },
            onAudioWarning: { [weak self] warning in
                Task { @MainActor in
                    self?.audioStatusNote = warning
                }
            }
        )
        self.audioBridge = bridge
        ensureMicrophonePermission { [weak self, weak bridge] granted in
            guard let self, let bridge, self.audioBridge === bridge else { return }
            self.micPermissionDenied = !granted
            if !granted {
                self.audioStatusNote = "Allow Microphone in iPhone Settings to send voice."
            } else if self.audioStatusNote == "Allow Microphone in iPhone Settings to send voice." {
                self.audioStatusNote = nil
            }
            bridge.start()
        }
    }

    func runUssdCode(_ rawCode: String) {
        let code = EmergencyGuard.sanitize(rawCode)
        guard connectionState == .connected else {
            errorBanner = "Connect to your Actual phone to run \(code)."
            return
        }
        let reqId = UUID().uuidString
        activeUssdRequestId = reqId
        ussdSession = UssdSessionState(
            code: code,
            status: "running",
            message: "Running \(code) on SIM \(selectedSimSlot + 1)...",
            simSlot: selectedSimSlot,
            requestId: reqId,
            canReply: false,
            canCancel: true
        )
        ussdTimeoutTask?.cancel()
        ussdTimeoutTask = Task { [weak self] in
            try? await Task.sleep(nanoseconds: 45_000_000_000)
            guard !Task.isCancelled else { return }
            await MainActor.run {
                guard let self,
                      self.activeUssdRequestId == reqId,
                      !self.cancelledUssdRequestIds.contains(reqId),
                      self.ussdSession?.status == "running" else { return }
                self.activeUssdRequestId = nil
                self.ussdSession = UssdSessionState(
                    code: code,
                    status: "error",
                    message: "No response from carrier after 45 seconds. You can safely close this.",
                    simSlot: self.selectedSimSlot,
                    requestId: reqId,
                    canReply: false,
                    canCancel: false
                )
            }
        }
        sendEnvelope(
            SignalingEnvelope(
                type: "USSD_REQUEST",
                deviceId: deviceId,
                simSlot: selectedSimSlot,
                requestId: reqId,
                ussdCode: code
            )
        )
    }

    func sendUssdReply(_ rawReply: String) {
        let reply = rawReply.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !reply.isEmpty, let current = ussdSession, let reqId = current.requestId ?? activeUssdRequestId else { return }
        guard connectionState == .connected else {
            errorBanner = "Connect to your Actual phone to reply to \(current.code)."
            return
        }
        ussdSession = UssdSessionState(
            code: current.code,
            status: "running",
            message: "Sending \"\(reply)\"...",
            simSlot: current.simSlot,
            requestId: reqId,
            canReply: false,
            canCancel: true
        )
        ussdTimeoutTask?.cancel()
        ussdTimeoutTask = Task { [weak self] in
            try? await Task.sleep(nanoseconds: 60_000_000_000)
            guard !Task.isCancelled else { return }
            await MainActor.run {
                guard let self,
                      self.activeUssdRequestId == reqId,
                      self.ussdSession?.status == "running" else { return }
                self.activeUssdRequestId = nil
                self.ussdSession = UssdSessionState(
                    code: current.code,
                    status: "error",
                    message: "No reply from carrier after 60 seconds.",
                    simSlot: current.simSlot,
                    requestId: reqId,
                    canReply: false,
                    canCancel: false
                )
            }
        }
        sendEnvelope(
            SignalingEnvelope(
                type: "USSD_REPLY",
                deviceId: deviceId,
                simSlot: current.simSlot,
                requestId: reqId,
                message: reply,
                ussdCode: current.code
            )
        )
    }

    func dismissUssdDialog() {
        let current = ussdSession
        let reqId = current?.requestId ?? activeUssdRequestId
        ussdTimeoutTask?.cancel()
        ussdTimeoutTask = nil
        if let reqId, !reqId.isEmpty {
            cancelledUssdRequestIds.insert(reqId)
            if current?.status == "running" || current?.status == "menu" || current?.canCancel == true {
                sendEnvelope(
                    SignalingEnvelope(
                        type: "USSD_CANCEL",
                        deviceId: deviceId,
                        requestId: reqId,
                        ussdCode: current?.code
                    )
                )
            }
        }
        activeUssdRequestId = nil
        ussdSession = nil
    }

    func silenceIncomingRinger(notifyPeer: Bool = true) {
        guard isIncomingRinging else { return }
        NotificationHelper.shared.stopRingtone()
        isRingerSilenced = true
        if notifyPeer {
            sendEnvelope(SignalingEnvelope(type: "SILENCE_RINGER", deviceId: deviceId, requestId: activeRequestId))
        }
    }

    func answerIncomingCall(fromCallKit: Bool = false) {
        guard callState != .active else { return }
        isRingerSilenced = false
        NotificationHelper.shared.stopRingtone()
        NotificationHelper.shared.clearIncomingCallNotification()
        BackgroundKeepAlive.shared.pauseForCall()
        callStartedAt = Date()
        CallHaptics.callConnected()
        if !fromCallKit && callKit.hasActiveCall {
            callKit.reportCallConnectedFromRemote()
        }
        sendEnvelope(SignalingEnvelope(type: "ANSWER", deviceId: deviceId, requestId: activeRequestId))
        callState = .active
        startAudioBridgeIfNeeded(udpPort: ActorConstants.udpPort, forceRestart: false)
        audioBridge?.ensureEngineRunning(speakerOn: speakerOn)
        audioBridge?.setMuted(muted)
        startCallTimer()
    }

    func rejectIncomingCall(fromCallKit: Bool = false) {
        guard callState != .idle else { return }
        isRingerSilenced = false
        let reqId = activeRequestId
        NotificationHelper.shared.stopRingtone()
        NotificationHelper.shared.clearIncomingCallNotification()
        CallHaptics.callEnded()
        if !fromCallKit && callKit.hasActiveCall {
            callKit.requestEndCallFromApp()
        }
        sendReliableEndEnvelope(type: "REJECT", requestId: reqId, reason: "user_declined")
        if !activeNumber.isEmpty {
            recordRecent(number: activeNumber, simSlot: selectedSimSlot, duration: 0, callType: "rejected")
        }
        stopCallTimer()
        audioBridge?.stop()
        audioBridge = nil
        activeAudioBridgePort = nil
        muted = false
        speakerOn = false
        callKit.isSpeakerOn = false
        callDirection = "out"
        activeRequestId = nil
        activeNumber = ""
        callState = .idle
        callDurationSec = 0
        triggerDialCooldown()
        if isBound && keepAliveWhileLocked {
            BackgroundKeepAlive.shared.resumeAfterCall()
        }
        flushPendingPostCallSyncIfNeeded()
    }

    func hangupCall(bypassDebounce: Bool = false, fromCallKit: Bool = false) {
        guard callState != .idle else { return }
        let now = Date()
        // Only debounce rapid duplicate taps (never block cancelling a call right after dialing)
        if !bypassDebounce && now.timeIntervalSince(lastHangupAt) < 0.35 {
            return
        }
        lastHangupAt = now
        let reqId = activeRequestId

        NotificationHelper.shared.stopRingtone()
        NotificationHelper.shared.clearIncomingCallNotification()
        CallHaptics.callEnded()
        if !fromCallKit && callKit.hasActiveCall {
            callKit.requestEndCallFromApp()
        }
        sendReliableEndEnvelope(type: "HANGUP", requestId: reqId, reason: "user_hangup")
        if !activeNumber.isEmpty {
            recordRecent(number: activeNumber, simSlot: selectedSimSlot, duration: callDurationSec, callType: callDirection == "in" ? "incoming" : "outgoing")
        }
        stopCallTimer()
        audioBridge?.stop()
        audioBridge = nil
        activeAudioBridgePort = nil
        muted = false
        speakerOn = false
        callKit.isSpeakerOn = false
        callDirection = "out"
        activeRequestId = nil
        activeNumber = ""
        callState = .idle
        callDurationSec = 0
        triggerDialCooldown()
        if isBound && keepAliveWhileLocked {
            BackgroundKeepAlive.shared.resumeAfterCall()
        }
        flushPendingPostCallSyncIfNeeded()
    }

    private func clearPendingHangup() {
        hangupRetryTask?.cancel()
        hangupRetryTask = nil
        hangupClearTask?.cancel()
        hangupClearTask = nil
        pendingHangupOnReconnect = false
        pendingHangupRequestId = nil
    }

    private func sendReliableEndEnvelope(type: String, requestId: String?, reason: String) {
        let env = SignalingEnvelope(type: type, deviceId: deviceId, requestId: requestId, reason: reason)
        if connectionState != .connected || webSocketTask == nil {
            pendingHangupOnReconnect = true
            pendingHangupRequestId = requestId
            if isBound && !isManualUnpair {
                startDiscovery()
            }
            return
        }
        pendingHangupOnReconnect = true
        pendingHangupRequestId = requestId
        sendEnvelope(env) { [weak self] error in
            if error != nil {
                Task { @MainActor in
                    self?.pendingHangupOnReconnect = true
                    self?.pendingHangupRequestId = requestId
                }
            }
        }
        hangupRetryTask?.cancel()
        hangupRetryTask = Task { [weak self] in
            try? await Task.sleep(nanoseconds: 850_000_000)
            guard !Task.isCancelled else { return }
            await MainActor.run {
                guard let self, self.pendingHangupOnReconnect else { return }
                if self.connectionState == .connected {
                    self.sendEnvelope(SignalingEnvelope(type: "HANGUP", deviceId: self.deviceId, requestId: requestId, reason: "hangup_retry"))
                }
            }
        }
        // Safety auto-clear so a dropped CALL_STATE: ENDED echo never permanently locks the Keypad
        hangupClearTask?.cancel()
        hangupClearTask = Task { [weak self] in
            try? await Task.sleep(nanoseconds: 3_000_000_000)
            guard !Task.isCancelled else { return }
            await MainActor.run {
                guard let self, self.pendingHangupOnReconnect, self.connectionState == .connected, self.isSocketAlive else { return }
                self.clearPendingHangup()
            }
        }
    }

    func unpairPhones() {
        isManualUnpair = true
        mirrorActive = false
        mirrorFrame = nil
        BackgroundKeepAlive.shared.setEnabled(false)
        callKit.reportCallEnded(reason: .remoteEnded)
        reconnectTask?.cancel()
        autoSyncTask?.cancel()
        closeSocketOnly()
        defaults.set(false, forKey: Keys.isBound)
        defaults.removeObject(forKey: Keys.boundToken)
        PeerConfigKeychain.clearPeerConfig()
        isBound = false
        activeSessionToken = nil
        errorBanner = nil
        syncControlWidgetSnapshot(forceReload: true)
        startDiscovery()
    }

    private func sendEnvelope(_ envelope: SignalingEnvelope, completion: ((Error?) -> Void)? = nil) {
        guard let task = webSocketTask,
              let data = try? JSONEncoder().encode(envelope),
              let json = String(data: data, encoding: .utf8) else {
            completion?(NSError(domain: "SimpleCall", code: -1))
            return
        }
        task.send(.string(json)) { error in
            completion?(error)
        }
    }

    private func startAutoSyncLoop() {
        autoSyncTask?.cancel()
        autoSyncTask = Task {
            // Android pushes SMS/call-log changes in real time; keep only a gentle 5-min safety sync
            while !Task.isCancelled {
                try? await Task.sleep(nanoseconds: 300_000_000_000)
                guard !Task.isCancelled else { return }
                await MainActor.run {
                    if self.connectionState == .connected && self.isSocketAlive && self.callState == .idle {
                        self.lastFullSyncAt = Date()
                        self.sendDeltaSmsRequest()
                        self.sendDeltaCallLogRequest()
                    } else if self.callState != .idle {
                        self.pendingPostCallSync = true
                    }
                }
            }
        }
    }

    private func sendHeartbeatProbe() {
        guard isSocketAlive, let activeTask = webSocketTask, activeTask.state == .running else { return }
        activeTask.sendPing { [weak self] error in
            guard let self else { return }
            Task { @MainActor in
                guard self.webSocketTask === activeTask else { return }
                if error == nil {
                    self.lastServerResponseAt = Date()
                    self.consecutiveHeartbeatFailures = 0
                }
            }
        }
        sendEnvelope(
            SignalingEnvelope(
                type: "HEARTBEAT",
                deviceId: deviceId,
                seq: Int64(Date().timeIntervalSince1970),
                timestamp: Int64(Date().timeIntervalSince1970 * 1000)
            )
        ) { [weak self] error in
            guard let self else { return }
            Task { @MainActor in
                guard self.webSocketTask === activeTask else { return }
                if error != nil {
                    self.consecutiveHeartbeatFailures += 1
                    if self.consecutiveHeartbeatFailures >= 8 && Date().timeIntervalSince(self.lastServerResponseAt) > 45.0 {
                        self.handleSocketClosed(hostAddress: self.activeHostAddress ?? "", task: activeTask)
                    }
                } else {
                    self.consecutiveHeartbeatFailures = 0
                }
            }
        }
    }

    private func startHeartbeat() {
        heartbeatTask?.cancel()
        heartbeatTask = Task {
            var seq: Int64 = 1
            while !Task.isCancelled {
                try? await Task.sleep(nanoseconds: 4_000_000_000)
                guard !Task.isCancelled else { return }
                await MainActor.run {
                    self.applySharedControlStateIfNewer()
                    guard self.isSocketAlive, let activeTask = self.webSocketTask else { return }
                    self.consumePendingWidgetControlCommands()
                    if Date().timeIntervalSince(self.lastServerResponseAt) > 22.0 {
                        self.handleSocketClosed(hostAddress: self.activeHostAddress ?? "", task: activeTask)
                        return
                    }
                    // Native RFC 6455 ping keeps Wi-Fi/Hotspot TCP alive at OS level
                    activeTask.sendPing { [weak self] error in
                        guard let self else { return }
                        Task { @MainActor in
                            guard self.webSocketTask === activeTask else { return }
                            if error == nil {
                                self.lastServerResponseAt = Date()
                                self.consecutiveHeartbeatFailures = 0
                            }
                        }
                    }
                    self.sendEnvelope(
                        SignalingEnvelope(
                            type: "HEARTBEAT",
                            deviceId: self.deviceId,
                            seq: seq,
                            timestamp: Int64(Date().timeIntervalSince1970 * 1000)
                        )
                    ) { [weak self] error in
                        guard let self else { return }
                        Task { @MainActor in
                            guard self.webSocketTask === activeTask else { return }
                            if error != nil {
                                self.consecutiveHeartbeatFailures += 1
                                if self.consecutiveHeartbeatFailures >= 3 && Date().timeIntervalSince(self.lastServerResponseAt) > 12.0 {
                                    self.handleSocketClosed(hostAddress: self.activeHostAddress ?? "", task: activeTask)
                                }
                            } else {
                                self.consecutiveHeartbeatFailures = 0
                            }
                        }
                    }
                }
                seq += 1
            }
        }
    }

    private func startCallTimer() {
        durationTask?.cancel()
        callDurationSec = 0
        durationTask = Task {
            while !Task.isCancelled {
                try? await Task.sleep(nanoseconds: 1_000_000_000)
                guard !Task.isCancelled else { return }
                await MainActor.run {
                    self.callDurationSec += 1
                }
            }
        }
    }

    private func stopCallTimer() {
        durationTask?.cancel()
        durationTask = nil
    }

    private func closeSocketOnly() {
        isSocketAlive = false
        connectWatchdogTask?.cancel()
        connectWatchdogTask = nil
        heartbeatTask?.cancel()
        autoSyncTask?.cancel()
        webSocketTask?.cancel(with: .normalClosure, reason: nil)
        webSocketTask = nil
    }

    private func recordRecent(number: String, simSlot: Int, duration: Int, callType: String = "outgoing") {
        let formatter = DateFormatter()
        formatter.dateStyle = .short
        formatter.timeStyle = .short
        let nowMs = Int64(Date().timeIntervalSince1970 * 1000)
        let entry = RecentCallEntry(
            id: UUID().uuidString,
            number: number,
            simSlot: simSlot,
            durationSec: duration,
            timestamp: formatter.string(from: Date()),
            callType: callType,
            timestampMs: nowMs
        )
        recents = [entry] + recents.prefix(499)
        if let encoded = try? JSONEncoder().encode(recents) {
            defaults.set(encoded, forKey: Keys.recents)
        }
    }

    nonisolated static func phoneMatchKey(_ raw: String) -> String {
        let digits = raw.filter(\.isNumber)
        return digits.count > 10 ? String(digits.suffix(10)) : digits
    }

    nonisolated static func threadMatchKey(_ raw: String) -> String {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        if trimmed.contains(where: { $0.isLetter }) {
            return trimmed.lowercased()
        }
        let key = phoneMatchKey(trimmed)
        return key.isEmpty ? trimmed.lowercased() : key
    }

    nonisolated private static func cleanHostString(_ raw: String) -> String {
        raw.split(separator: "%").first.map(String.init) ?? raw
    }

    nonisolated private static func tcpProbe(ip: String, port: UInt16, timeoutMs: Int) async -> Bool {
        guard let nwPort = NWEndpoint.Port(rawValue: port) else { return false }
        return await withCheckedContinuation { continuation in
            let endpoint = NWEndpoint.hostPort(host: NWEndpoint.Host(ip), port: nwPort)
            let conn = NWConnection(to: endpoint, using: .tcp)
            final class Gate: @unchecked Sendable {
                private let lock = NSLock()
                private var done = false
                func claim() -> Bool {
                    lock.lock()
                    defer { lock.unlock() }
                    if done { return false }
                    done = true
                    return true
                }
            }
            let gate = Gate()

            conn.stateUpdateHandler = { state in
                switch state {
                case .ready:
                    if gate.claim() {
                        conn.cancel()
                        continuation.resume(returning: true)
                    }
                case .failed, .cancelled:
                    if gate.claim() {
                        continuation.resume(returning: false)
                    }
                default:
                    break
                }
            }
            conn.start(queue: .global())
            DispatchQueue.global().asyncAfter(deadline: .now() + .milliseconds(timeoutMs)) {
                if gate.claim() {
                    conn.cancel()
                    continuation.resume(returning: false)
                }
            }
        }
    }

    nonisolated private static func getLocalWiFiAddress() -> String? {
        var address: String?
        var ifaddr: UnsafeMutablePointer<ifaddrs>?
        if getifaddrs(&ifaddr) == 0, let firstAddr = ifaddr {
            defer { freeifaddrs(ifaddr) }
            for ptr in sequence(first: firstAddr, next: { $0.pointee.ifa_next }) {
                let interface = ptr.pointee
                let addrFamily = interface.ifa_addr.pointee.sa_family
                if addrFamily == UInt8(AF_INET) {
                    let name = String(cString: interface.ifa_name)
                    if name == "en0" || name == "bridge100" || name.hasPrefix("utun") {
                        var hostname = [CChar](repeating: 0, count: Int(NI_MAXHOST))
                        let hostnameLen = socklen_t(hostname.count)
                        getnameinfo(interface.ifa_addr, socklen_t(interface.ifa_addr.pointee.sa_len), &hostname, hostnameLen, nil, 0, NI_NUMERICHOST)
                        address = String(cString: hostname)
                        if name == "en0" { break }
                    }
                }
            }
        }
        return address
    }
}

/// Lightweight UDP broadcast listener that catches the Actual Android phone's
/// periodic presence beacon ("TRRN|<deviceId>|<ip>|<port>") in < 0.5 seconds.
final class UdpBeaconListener {
    private let port: UInt16
    private let onHostDiscovered: (String) -> Void
    private var sockFd: Int32 = -1
    private var readSource: DispatchSourceRead?
    private let queue = DispatchQueue(label: "com.trrn.relay.beacon", qos: .utility)

    init(port: UInt16, onHostDiscovered: @escaping (String) -> Void) {
        self.port = port
        self.onHostDiscovered = onHostDiscovered
    }

    func start() {
        stop()
        let fd = Darwin.socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP)
        guard fd >= 0 else { return }

        var reuse: Int32 = 1
        Darwin.setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &reuse, socklen_t(MemoryLayout<Int32>.size))
        Darwin.setsockopt(fd, SOL_SOCKET, SO_REUSEPORT, &reuse, socklen_t(MemoryLayout<Int32>.size))

        let flags = Darwin.fcntl(fd, F_GETFL, 0)
        if flags >= 0 {
            _ = Darwin.fcntl(fd, F_SETFL, flags | O_NONBLOCK)
        }

        var addr = sockaddr_in()
        addr.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
        addr.sin_family = sa_family_t(AF_INET)
        addr.sin_port = port.bigEndian
        addr.sin_addr = in_addr(s_addr: INADDR_ANY.bigEndian)

        let bindResult = withUnsafePointer(to: &addr) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                Darwin.bind(fd, $0, socklen_t(MemoryLayout<sockaddr_in>.size))
            }
        }
        guard bindResult == 0 else {
            Darwin.close(fd)
            return
        }

        self.sockFd = fd
        let source = DispatchSource.makeReadSource(fileDescriptor: fd, queue: queue)
        source.setEventHandler { [weak self] in
            self?.drainPackets()
        }
        source.setCancelHandler {
            Darwin.close(fd)
        }
        self.readSource = source
        source.resume()
    }

    func stop() {
        if let src = readSource {
            readSource = nil
            sockFd = -1
            src.cancel()
        } else if sockFd >= 0 {
            let fd = sockFd
            sockFd = -1
            Darwin.close(fd)
        }
    }

    private func drainPackets() {
        guard sockFd >= 0 else { return }
        let bufSize = 256
        var buffer = [UInt8](repeating: 0, count: bufSize)
        while true {
            var senderAddr = sockaddr_in()
            var senderLen = socklen_t(MemoryLayout<sockaddr_in>.size)
            let count: Int = buffer.withUnsafeMutableBytes { rawBuf in
                guard let baseAddress = rawBuf.baseAddress else { return -1 }
                let cap = rawBuf.count
                return withUnsafeMutablePointer(to: &senderAddr) { ptr in
                    ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) { sockPtr in
                        Darwin.recvfrom(sockFd, baseAddress, cap, 0, sockPtr, &senderLen)
                    }
                }
            }
            if count <= 0 { break }
            let data = Data(buffer.prefix(count))
            guard let text = String(data: data, encoding: .utf8),
                  text.hasPrefix("TRRN|") else { continue }
            // Prefer the actual UDP packet sender IP (guaranteed reachable on this Wi-Fi/Hotspot!)
            let ipBufLen = socklen_t(INET_ADDRSTRLEN)
            var ipBuf = [CChar](repeating: 0, count: Int(ipBufLen))
            var sinAddr = senderAddr.sin_addr
            let senderIp: String
            if Darwin.inet_ntop(AF_INET, &sinAddr, &ipBuf, ipBufLen) != nil {
                senderIp = String(cString: ipBuf)
            } else {
                senderIp = ""
            }
            if !senderIp.isEmpty && senderIp != "0.0.0.0" && senderIp != "127.0.0.1" {
                onHostDiscovered(senderIp)
                continue
            }
            let parts = text.split(separator: "|").map(String.init)
            if parts.count >= 3 {
                let ip = parts[2].trimmingCharacters(in: .whitespacesAndNewlines)
                if !ip.isEmpty && ip != "127.0.0.1" {
                    onHostDiscovered(ip)
                }
            }
        }
    }
}

/// Minimal os_unfair_lock wrapper allocated on the heap so Swift exclusivity (SE-0176) is always satisfied.
final class UnfairLock: @unchecked Sendable {
    private let raw: os_unfair_lock_t

    init() {
        raw = os_unfair_lock_t.allocate(capacity: 1)
        raw.initialize(to: os_unfair_lock())
    }

    deinit {
        raw.deinitialize(count: 1)
        raw.deallocate()
    }

    func lock() {
        os_unfair_lock_lock(raw)
    }

    func unlock() {
        os_unfair_lock_unlock(raw)
    }
}

/// Real-time safe circular jitter buffer for 16 kHz mono Int16 PCM downlink audio.
/// Tuned for click-free fluent Wi-Fi calls: 80ms cushion, 8-slot out-of-order reordering,
/// Opus PLC + 3ms crossfaded splice smoothing, continuous slew-limited speech gain, and
/// gentle noise expansion between words (eliminates "kt ktt" threshold & boundary clicks).
final class MirrorTcpFrameBuffer: @unchecked Sendable {
    private let lock = UnfairLock()
    private var buf = Data()
    private var h264Active = false
    private var lastWidth = 0
    private var lastHeight = 0

    func clear(keepingCapacity: Bool) {
        lock.lock()
        buf.removeAll(keepingCapacity: keepingCapacity)
        h264Active = false
        lastWidth = 0
        lastHeight = 0
        lock.unlock()
    }

    func resetH264Meta() {
        lock.lock()
        h264Active = false
        lastWidth = 0
        lastHeight = 0
        lock.unlock()
    }

    func shouldNotifyH264Meta(width: Int, height: Int) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        var changed = false
        if !h264Active {
            h264Active = true
            changed = true
        }
        if width > 0 && height > 0 && (lastWidth != width || lastHeight != height) {
            lastWidth = width
            lastHeight = height
            changed = true
        }
        return changed
    }

    func appendAndDrain(_ data: Data) -> (packets: [Data], invalid: Bool) {
        lock.lock()
        defer { lock.unlock() }
        buf.append(data)
        var packets: [Data] = []
        while buf.count >= 4 {
            let s = buf.startIndex
            let packetLen = (Int(buf[s]) << 24) | (Int(buf[s + 1]) << 16) | (Int(buf[s + 2]) << 8) | Int(buf[s + 3])
            if packetLen < 13 || packetLen > 4 * 1024 * 1024 {
                buf.removeAll()
                return (packets, true)
            }
            guard buf.count >= 4 + packetLen else { break }
            let pktStart = s + 4
            packets.append(buf.subdata(in: pktStart..<(pktStart + packetLen)))
            buf.removeSubrange(s..<(pktStart + packetLen))
        }
        return (packets, false)
    }
}

final class PcmJitterRingBuffer: @unchecked Sendable {
    private let lock = UnfairLock()
    private let capacity: Int
    private let targetPrebuffer: Int
    private let maxBuffered: Int
    private var samples: [Int16]
    private var readIndex: Int = 0
    private var writeIndex: Int = 0
    private var count: Int = 0
    private var primed: Bool = false
    private var lastSample: Float = 0.0
    private var resumeFadeSamplesRemaining: Int = 0
    private var resumeFromSample: Float = 0.0
    private var underrunSamples: Int = 0
    private var hasSeq: Bool = false
    private var expectedSeq: UInt32 = 0
    private var reorderSlots: [UInt32: Data] = [:]
    // Zero-alloc soft bass boost + DC blocker + slew-limited smooth AGC + between-word noise expander
    private var dcPrevIn: Float = 0.0
    private var dcPrevOut: Float = 0.0
    private var bassLp: Float = 0.0
    private var envLevel: Float = 0.02
    private var smoothGain: Float = 1.65
    private var gateGain: Float = 1.0

    init(
        capacity: Int = ActorConstants.samplesPerFrame * 24,      // 480ms ring
        targetPrebuffer: Int = ActorConstants.samplesPerFrame * 3, // 60ms tight low-delay Wi-Fi cushion
        maxBuffered: Int = ActorConstants.samplesPerFrame * 8      // 160ms low-latency cap
    ) {
        self.capacity = capacity
        self.targetPrebuffer = targetPrebuffer
        self.maxBuffered = maxBuffered
        self.samples = [Int16](repeating: 0, count: capacity)
    }

    func reset() {
        lock.lock()
        readIndex = 0
        writeIndex = 0
        count = 0
        primed = false
        lastSample = 0.0
        resumeFadeSamplesRemaining = 0
        resumeFromSample = 0.0
        underrunSamples = 0
        hasSeq = false
        expectedSeq = 0
        reorderSlots.removeAll(keepingCapacity: true)
        dcPrevIn = 0.0
        dcPrevOut = 0.0
        bassLp = 0.0
        envLevel = 0.02
        smoothGain = 1.65
        gateGain = 1.0
        lock.unlock()
    }

    private func enqueuePcmLocked(_ pcm: Data) {
        let sampleCount = pcm.count / 2
        guard sampleCount > 0 else { return }
        pcm.withUnsafeBytes { rawPtr in
            let byteCount = sampleCount * 2
            guard rawPtr.count >= byteCount else { return }
            for i in 0..<sampleCount {
                let lo = UInt16(rawPtr[i * 2])
                let hi = UInt16(rawPtr[i * 2 + 1]) << 8
                let sample = Int16(bitPattern: lo | hi)
                if count == capacity {
                    readIndex = (readIndex + 1) % capacity
                    count -= 1
                }
                samples[writeIndex] = sample
                writeIndex = (writeIndex + 1) % capacity
                count += 1
            }
        }
    }

    private func concealLocked(sampleCount: Int, plcData: Data?) {
        if let plcData, plcData.count >= 2 {
            enqueuePcmLocked(plcData)
            return
        }
        let concealCount = min(ActorConstants.samplesPerFrame, sampleCount)
        var decay = Float(count > 0 ? samples[(writeIndex - 1 + capacity) % capacity] : 0)
        for _ in 0..<concealCount {
            decay *= 0.96
            if count == capacity {
                readIndex = (readIndex + 1) % capacity
                count -= 1
            }
            samples[writeIndex] = Int16(max(-32767, min(32767, decay)))
            writeIndex = (writeIndex + 1) % capacity
            count += 1
        }
    }

    private func flushOrderedLocked() {
        while let nextPcm = reorderSlots.removeValue(forKey: expectedSeq) {
            enqueuePcmLocked(nextPcm)
            expectedSeq = expectedSeq &+ 1
        }
    }

    func push(seq: UInt32, pcm: Data, concealProvider: (() -> Data?)? = nil) {
        let sampleCount = pcm.count / 2
        guard sampleCount > 0 else { return }

        lock.lock()
        if !hasSeq {
            hasSeq = true
            expectedSeq = seq &+ 1
            enqueuePcmLocked(pcm)
        } else {
            let delta = Int32(bitPattern: seq &- expectedSeq)
            if delta == 0 {
                enqueuePcmLocked(pcm)
                expectedSeq = expectedSeq &+ 1
                flushOrderedLocked()
            } else if delta < 0 && delta > -40 {
                // Late / duplicate packet already emitted
                lock.unlock()
                return
            } else if delta <= -40 || delta > 40 {
                // Stream restarted or jumped significantly
                readIndex = 0
                writeIndex = 0
                count = 0
                primed = false
                resumeFadeSamplesRemaining = 48
                resumeFromSample = lastSample
                reorderSlots.removeAll(keepingCapacity: true)
                expectedSeq = seq &+ 1
                enqueuePcmLocked(pcm)
            } else {
                // Slightly ahead (out-of-order Wi-Fi packet): stash up to 8 slots to reorder smoothly
                if reorderSlots[seq] == nil {
                    reorderSlots[seq] = pcm
                }
                while reorderSlots.count > 8 {
                    if let nextPcm = reorderSlots.removeValue(forKey: expectedSeq) {
                        enqueuePcmLocked(nextPcm)
                        expectedSeq = expectedSeq &+ 1
                    } else if let minKey = reorderSlots.keys.min(by: { Int32(bitPattern: $0 &- expectedSeq) < Int32(bitPattern: $1 &- expectedSeq) }) {
                        let gap = Int32(bitPattern: minKey &- expectedSeq)
                        if gap > 0 && gap <= 3 {
                            for _ in 0..<gap {
                                concealLocked(sampleCount: sampleCount, plcData: concealProvider?())
                            }
                        }
                        expectedSeq = minKey
                        flushOrderedLocked()
                    } else {
                        break
                    }
                }
            }
        }

        // Trim oldest samples with a 48-sample (3ms) crossfade so latency cap never clicks
        if count > maxBuffered {
            let drop = count - targetPrebuffer
            let xfade = min(48, min(drop, count - drop))
            let newRead = (readIndex + drop) % capacity
            if xfade > 0 {
                for k in 0..<xfade {
                    let oldIdx = (readIndex + k) % capacity
                    let newIdx = (newRead + k) % capacity
                    let t = Float(k + 1) / Float(xfade + 1)
                    let blended = (1.0 - t) * Float(samples[oldIdx]) + t * Float(samples[newIdx])
                    samples[newIdx] = Int16(max(-32767, min(32767, blended)))
                }
            }
            readIndex = newRead
            count -= drop
        }

        if !primed && count >= targetPrebuffer {
            primed = true
            underrunSamples = 0
        }
        lock.unlock()
    }

    func render(into dst: UnsafeMutablePointer<Float>, frameCount: Int) {
        lock.lock()
        if !primed {
            if count >= targetPrebuffer {
                primed = true
                underrunSamples = 0
                resumeFadeSamplesRemaining = 48
                resumeFromSample = lastSample
            } else {
                lock.unlock()
                for i in 0..<frameCount {
                    dst[i] = 0.0
                }
                return
            }
        }

        var localCount = count
        var localRead = readIndex
        var localLast = lastSample
        var localResumeRem = resumeFadeSamplesRemaining
        var localResumeFrom = resumeFromSample
        var localUnderrun = underrunSamples
        let cap = capacity

        let dcCoeff: Float = 0.992
        let bassAlpha: Float = 0.085   // ~220 Hz 1-pole low-pass at 16 kHz
        let bassBoost: Float = 0.24
        let idleGain: Float = 1.35
        let baseGain: Float = 1.75
        let maxAutoGain: Float = 2.35

        for i in 0..<frameCount {
            var raw: Float
            if localCount > 0 {
                let s = Float(samples[localRead]) / 32768.0
                localRead += 1
                if localRead == cap { localRead = 0 }
                localCount -= 1
                if localUnderrun > 0 {
                    // Start 3ms smooth crossfade when audio resumes after an underrun
                    localResumeRem = 48
                    localResumeFrom = localLast
                    localUnderrun = 0
                }
                if localResumeRem > 0 {
                    let t = Float(49 - localResumeRem) / 49.0
                    raw = localResumeFrom * (1.0 - t) + s * t
                    localResumeRem -= 1
                } else {
                    raw = s
                }
                localLast = raw
            } else {
                // Smooth exponential decay down to zero (zero phase-jump clicks!)
                localLast *= 0.96
                raw = localLast
                localUnderrun += 1
            }

            // 1-pole DC blocker prevents modem DTX steps from clicking
            let dcOut = raw - dcPrevIn + dcCoeff * dcPrevOut
            dcPrevIn = raw
            dcPrevOut = dcOut

            // Soft bass warmth shelf
            bassLp += bassAlpha * (dcOut - bassLp)
            let warmed = dcOut + bassBoost * bassLp

            // Continuous smooth speech leveling (no discrete threshold jumps between words)
            let absVal = warmed < 0 ? -warmed : warmed
            let envCoeff: Float = absVal > envLevel ? 0.008 : 0.0005
            envLevel += envCoeff * (absVal - envLevel)

            // Gentle downward expander avoids rhythmic "tch tch" pumping between words
            let targetGate: Float
            if envLevel >= 0.009 {
                targetGate = 1.0
            } else if envLevel <= 0.002 {
                targetGate = 0.72
            } else {
                targetGate = 0.72 + 0.28 * ((envLevel - 0.002) / 0.007)
            }
            let gateCoeff: Float = targetGate > gateGain ? 0.004 : 0.0006
            gateGain += gateCoeff * (targetGate - gateGain)

            let speechRatio = max(0.0, min(1.0, (envLevel - 0.005) / 0.015))
            let desiredAuto = min(maxAutoGain, max(baseGain, (0.20 / max(0.015, envLevel)) * 0.68))
            let targetGain = idleGain + speechRatio * (desiredAuto - idleGain)
            smoothGain += 0.0009 * (targetGain - smoothGain)

            let boosted = warmed * smoothGain * gateGain
            // Soft-knee tanh limiter prevents harsh clipping/buzz on the earpiece
            let limited: Float
            if boosted > 0.74 {
                limited = 0.74 + 0.24 * tanhf((boosted - 0.74) / 0.24)
            } else if boosted < -0.74 {
                limited = -0.74 + 0.24 * tanhf((boosted + 0.74) / 0.24)
            } else {
                limited = boosted
            }
            dst[i] = max(-0.98, min(0.98, limited))
        }

        readIndex = localRead
        count = localCount
        lastSample = localLast
        resumeFadeSamplesRemaining = localResumeRem
        resumeFromSample = localResumeFrom
        underrunSamples = localUnderrun
        // Only re-prime if genuinely dry for > 180ms so transient Wi-Fi jitter never stutters
        if localUnderrun > ActorConstants.samplesPerFrame * 9 {
            primed = false
            underrunSamples = 0
        }
        lock.unlock()
    }
}

/// Allocation-free phase-accumulating resampler with DC blocker, anti-aliasing low-pass
/// decimation, and continuous slew-limited AGC converting any AVAudioPCMBuffer into crisp
/// 16 kHz mono little-endian Int16 PCM bytes with zero between-word click artifacts.
final class PcmMicResampler {
    private let boostLock = UnfairLock()
    private var boostEnabled: Bool = true
    private var phase: Double = 0.0
    private var prevSample: Float = 0.0
    private var dcPrevIn: Float = 0.0
    private var dcPrevOut: Float = 0.0
    private var agcEnv: Float = 0.03
    private var smoothMicGain: Float = 3.2
    private var micGateGain: Float = 1.0
    private var initialized: Bool = false

    func setBoostEnabled(_ enabled: Bool) {
        boostLock.lock()
        boostEnabled = enabled
        boostLock.unlock()
    }

    func reset() {
        phase = 0.0
        prevSample = 0.0
        dcPrevIn = 0.0
        dcPrevOut = 0.0
        agcEnv = 0.03
        boostLock.lock()
        let boosted = boostEnabled
        boostLock.unlock()
        smoothMicGain = boosted ? 3.2 : 1.8
        micGateGain = 1.0
        initialized = false
    }

    func convertTo16kHzInt16Data(_ buffer: AVAudioPCMBuffer) -> (data: Data, peakAbs: Float)? {
        let frameCount = Int(buffer.frameLength)
        let format = buffer.format
        let srcRate = format.sampleRate
        let channels = Int(format.channelCount)
        guard frameCount > 0, srcRate > 0, channels > 0 else { return nil }

        let targetRate = ActorConstants.sampleRate
        let step = srcRate / targetRate

        var mono = [Float](repeating: 0, count: frameCount)
        if format.commonFormat == .pcmFormatFloat32, let channelData = buffer.floatChannelData {
            if format.isInterleaved {
                let src = channelData[0]
                let invCh = 1.0 / Float(channels)
                for i in 0..<frameCount {
                    var sum: Float = 0
                    let base = i * channels
                    for c in 0..<channels { sum += src[base + c] }
                    mono[i] = sum * invCh
                }
            } else if channels == 1 {
                let src = channelData[0]
                for i in 0..<frameCount { mono[i] = src[i] }
            } else {
                let invCh = 1.0 / Float(channels)
                for i in 0..<frameCount {
                    var sum: Float = 0
                    for c in 0..<channels { sum += channelData[c][i] }
                    mono[i] = sum * invCh
                }
            }
        } else if format.commonFormat == .pcmFormatInt16, let channelData = buffer.int16ChannelData {
            let scale: Float = 1.0 / 32768.0
            if format.isInterleaved {
                let src = channelData[0]
                let invCh = scale / Float(channels)
                for i in 0..<frameCount {
                    var sum: Float = 0
                    let base = i * channels
                    for c in 0..<channels { sum += Float(src[base + c]) }
                    mono[i] = sum * invCh
                }
            } else if channels == 1 {
                let src = channelData[0]
                for i in 0..<frameCount { mono[i] = Float(src[i]) * scale }
            } else {
                let invCh = scale / Float(channels)
                for i in 0..<frameCount {
                    var sum: Float = 0
                    for c in 0..<channels { sum += Float(channelData[c][i]) }
                    mono[i] = sum * invCh
                }
            }
        } else {
            return nil
        }

        // 1-pole DC blocker removes sub-audible mic offset / wind rumble before decimation
        let dcCoeff: Float = 0.995
        for i in 0..<frameCount {
            let x = mono[i]
            let y = x - dcPrevIn + dcCoeff * dcPrevOut
            dcPrevIn = x
            dcPrevOut = y
            mono[i] = y
        }

        if !initialized {
            prevSample = mono[0]
            initialized = true
        }

        let estimatedOut = Int(Double(frameCount) / step) + 4
        var outBytes = [UInt8]()
        outBytes.reserveCapacity(estimatedOut * 2)

        var pos = phase
        let maxPos = Double(frameCount)
        var peakAbs: Float = 0
        boostLock.lock()
        let boostActive = boostEnabled
        boostLock.unlock()
        let baseMicGain: Float = boostActive ? 3.2 : 1.6
        let maxMicGain: Float = boostActive ? 7.5 : 2.6
        let targetLevel: Float = boostActive ? 0.36 : 0.24
        let speechStart: Float = boostActive ? 0.0022 : 0.004
        let speechSpan: Float = boostActive ? 0.006 : 0.010
        let envAttack: Float = boostActive ? 0.015 : 0.008
        let envRelease: Float = boostActive ? 0.00035 : 0.0005
        let gainSmooth: Float = boostActive ? 0.0032 : 0.002
        let gateOpen: Float = boostActive ? 0.0038 : 0.007
        let gateClose: Float = boostActive ? 0.0012 : 0.0018
        let gateFloor: Float = boostActive ? 0.15 : 0.22
        let limiterKnee: Float = boostActive ? 0.72 : 0.78
        let limiterHeadroom: Float = 0.98 - limiterKnee
        let useAntiAlias = step > 1.05
        while pos < maxPos {
            let raw: Float
            if useAntiAlias {
                let winStart = max(0, Int(floor(pos)))
                let winEnd = min(frameCount, max(winStart + 1, Int(ceil(pos + step))))
                var sum: Float = 0
                for k in winStart..<winEnd { sum += mono[k] }
                raw = sum / Float(winEnd - winStart)
            } else {
                let idx = Int(floor(pos))
                let frac = Float(pos - Double(idx))
                let s0: Float = idx <= 0 ? prevSample : mono[idx - 1]
                let s1: Float = idx < frameCount ? mono[idx] : mono[frameCount - 1]
                raw = s0 + (s1 - s0) * frac
            }
            let absRaw = raw < 0 ? -raw : raw
            if absRaw > peakAbs { peakAbs = absRaw }

            // Continuous smoothed envelope & slew-limited gain (never snaps at zero-crossings)
            let coeff: Float = absRaw > agcEnv ? envAttack : envRelease
            agcEnv += coeff * (absRaw - agcEnv)

            let speechRatio = max(0.0, min(1.0, (agcEnv - speechStart) / speechSpan))
            let desiredAuto = min(maxMicGain, max(baseMicGain, targetLevel / max(0.010, agcEnv)))
            let targetGain = baseMicGain + speechRatio * (desiredAuto - baseMicGain)
            smoothMicGain += gainSmooth * (targetGain - smoothMicGain)

            // Smooth noise gate keeps quiet room pauses clean without boosting background hiss
            let targetGate: Float
            if agcEnv >= gateOpen {
                targetGate = 1.0
            } else if agcEnv <= gateClose {
                targetGate = gateFloor
            } else {
                targetGate = gateFloor + (1.0 - gateFloor) * ((agcEnv - gateClose) / (gateOpen - gateClose))
            }
            micGateGain += 0.0025 * (targetGate - micGateGain)

            let boosted = raw * smoothMicGain * micGateGain
            // Soft-knee tanh limiter prevents harsh clipping so Opus stays crisp and distortion-free
            let limited: Float
            if boosted > limiterKnee {
                limited = limiterKnee + limiterHeadroom * tanhf((boosted - limiterKnee) / limiterHeadroom)
            } else if boosted < -limiterKnee {
                limited = -limiterKnee + limiterHeadroom * tanhf((boosted + limiterKnee) / limiterHeadroom)
            } else {
                limited = boosted
            }
            let clamped = max(-0.98, min(0.98, limited))
            let intVal = Int16(clamped * 32767.0)
            let bits = UInt16(bitPattern: intVal)
            outBytes.append(UInt8(bits & 0xFF))
            outBytes.append(UInt8((bits >> 8) & 0xFF))
            pos += step
        }

        phase = pos - maxPos
        prevSample = mono[frameCount - 1]
        return outBytes.isEmpty ? nil : (Data(outBytes), peakAbs)
    }
}

final class IosUdpAudioBridge {
    private let hostIp: String
    private let port: UInt16
    private var connection: NWConnection
    private var usedBoundPort = true
    private let cipher: UdpAudioCipher
    private let engine = AVAudioEngine()
    private var sourceNode: AVAudioSourceNode?
    private let jitterBuffer = PcmJitterRingBuffer()
    private let micResampler = PcmMicResampler()
    // Standard Float32 format for AVAudioSourceNode -> mainMixerNode (continuous CoreAudio SRC)
    private let playbackFormat = AVAudioFormat(standardFormatWithSampleRate: ActorConstants.sampleRate, channels: 1)!
    private var txSeq: UInt32 = 0
    private var isMuted: Bool
    private var isAecEnabled: Bool
    private var useNodeVoiceProcessing: Bool
    private var isSpeakerOn: Bool
    private var lastConfiguredSpeakerOn: Bool? = nil
    private var lastSpeakerChangeAt: CFAbsoluteTime = 0
    private var speakerRequestId: UInt64 = 0
    private var isEngineRunningFlag: Bool = false
    private var micTapRetryScheduled: Bool = false
    private var configChangeDebounceWork: DispatchWorkItem?
    private var running = false
    private var sourceAttached = false
    private var micTapInstalled = false
    private var firstPacketReported = false
    private var txMicCallbacks: Int = 0
    private var txNonZeroBuffers: Int = 0
    private var micHealthAttempts: Int = 0
    private var micHealthTimer: DispatchSourceTimer?
    private var txResidualBuffer = Data()
    private var observers: [NSObjectProtocol] = []
    private let stateLock = UnfairLock()
    private let audioQueue = DispatchQueue(label: "com.trrn.relay.audio", qos: .userInteractive)
    private let onFirstPacketReceived: (() -> Void)?
    private let onAudioWarning: ((String) -> Void)?

    init(
        hostIp: String,
        port: UInt16,
        sessionToken: String,
        speakerOn: Bool,
        muted: Bool,
        aecEnabled: Bool,
        micBoostEnabled: Bool = true,
        onFirstPacketReceived: (() -> Void)? = nil,
        onAudioWarning: ((String) -> Void)? = nil
    ) {
        self.hostIp = hostIp
        self.port = port
        self.connection = Self.makeConnection(hostIp: hostIp, port: port, bindLocalPort: true)
        self.cipher = UdpAudioCipher(authToken: sessionToken)
        self.isMuted = muted
        self.isAecEnabled = aecEnabled
        self.useNodeVoiceProcessing = false
        self.isSpeakerOn = speakerOn
        self.onFirstPacketReceived = onFirstPacketReceived
        self.onAudioWarning = onAudioWarning
        self.micResampler.setBoostEnabled(micBoostEnabled)
    }

    private static func makeConnection(hostIp: String, port: UInt16, bindLocalPort: Bool) -> NWConnection {
        let params = NWParameters.udp
        params.allowLocalEndpointReuse = true
        // Prioritize Wi-Fi WMM AC_VO voice queue for lowest call latency
        params.serviceClass = .interactiveVoice
        if bindLocalPort, let nwPort = NWEndpoint.Port(rawValue: port) {
            // Bind to 47804 so Android's pre-seeded UDP audio delivers immediately
            params.requiredLocalEndpoint = NWEndpoint.hostPort(host: NWEndpoint.Host.ipv4(IPv4Address.any), port: nwPort)
        }
        return NWConnection(
            host: NWEndpoint.Host(hostIp),
            port: NWEndpoint.Port(rawValue: port) ?? .any,
            using: params
        )
    }

    func setMuted(_ muted: Bool) {
        stateLock.lock()
        self.isMuted = muted
        stateLock.unlock()
    }

    func setAecEnabled(_ enabled: Bool) {
        stateLock.lock()
        self.isAecEnabled = enabled
        self.useNodeVoiceProcessing = false
        let active = self.running
        let speaker = self.isSpeakerOn
        stateLock.unlock()
        if active {
            audioQueue.async { [weak self] in
                self?.configureAudioSession(speakerOn: speaker)
            }
        }
    }

    func setMicBoostEnabled(_ enabled: Bool) {
        micResampler.setBoostEnabled(enabled)
    }

    func setSpeaker(_ speakerOn: Bool) {
        stateLock.lock()
        self.isSpeakerOn = speakerOn
        self.lastConfiguredSpeakerOn = speakerOn
        self.lastSpeakerChangeAt = CFAbsoluteTimeGetCurrent()
        self.speakerRequestId &+= 1
        let reqId = self.speakerRequestId
        let active = self.running
        let aec = self.isAecEnabled
        stateLock.unlock()

        audioQueue.async { [weak self] in
            guard let self else { return }
            let session = AVAudioSession.sharedInstance()
            // Fast, crash-proof path: switch output port directly without stopping AVAudioEngine
            // or flipping AVAudioSession.Mode between .voiceChat and .videoChat mid-call.
            try? session.overrideOutputAudioPort(speakerOn ? .speaker : .none)
            guard active else { return }
            self.sourceNode?.volume = 1.0
            self.engine.mainMixerNode.outputVolume = 1.0
            if !self.engine.isRunning {
                self.engine.prepare()
                try? self.engine.start()
                self.setEngineRunningFlag(self.engine.isRunning)
            }
            // Single debounced verification in case CallKit/CoreAudio resisted overrideOutputAudioPort.
            self.audioQueue.asyncAfter(deadline: .now() + 0.30) { [weak self] in
                guard let self else { return }
                self.stateLock.lock()
                let isLatest = (self.speakerRequestId == reqId)
                let stillActive = self.running
                let desired = self.isSpeakerOn
                self.stateLock.unlock()
                guard isLatest, stillActive else { return }

                let currentSession = AVAudioSession.sharedInstance()
                let outputs = currentSession.currentRoute.outputs
                let onSpeaker = outputs.contains { $0.portType == .builtInSpeaker }
                let hasExternalOutput = outputs.contains {
                    $0.portType == .bluetoothA2DP || $0.portType == .bluetoothHFP ||
                    $0.portType == .bluetoothLE || $0.portType == .headphones || $0.portType == .usbAudio
                }
                if !hasExternalOutput && desired != onSpeaker {
                    self.stateLock.lock()
                    self.lastSpeakerChangeAt = CFAbsoluteTimeGetCurrent()
                    self.stateLock.unlock()
                    if desired {
                        try? currentSession.setCategory(.playAndRecord, mode: .default, options: [.allowBluetooth, .defaultToSpeaker])
                        try? currentSession.setActive(true)
                        try? currentSession.overrideOutputAudioPort(.speaker)
                    } else {
                        try? currentSession.setCategory(.playAndRecord, mode: aec ? .voiceChat : .default, options: [.allowBluetooth])
                        try? currentSession.setActive(true)
                        try? currentSession.overrideOutputAudioPort(.none)
                    }
                }
                self.sourceNode?.volume = 1.0
                self.engine.mainMixerNode.outputVolume = 1.0
                if !self.engine.isRunning {
                    self.engine.prepare()
                    try? self.engine.start()
                    self.setEngineRunningFlag(self.engine.isRunning)
                }
                self.installMicTapIfReady(forceReinstall: false)
            }
        }
    }

    private func setEngineRunningFlag(_ value: Bool) {
        stateLock.lock()
        isEngineRunningFlag = value
        stateLock.unlock()
    }

    /// Re-activates engine after CallKit activation or call connect and safely ensures the mic tap is live
    /// without needlessly tearing down a healthy running graph.
    func ensureEngineRunning(speakerOn: Bool) {
        stateLock.lock()
        let active = running
        self.isSpeakerOn = speakerOn
        self.lastConfiguredSpeakerOn = speakerOn
        stateLock.unlock()
        guard active else { return }

        audioQueue.async { [weak self] in
            guard let self else { return }
            self.stateLock.lock()
            let stillActive = self.running
            self.stateLock.unlock()
            guard stillActive else { return }
            self.configureAudioSession(speakerOn: speakerOn)
            self.attachSourceNodeIfNeeded()
            self.sourceNode?.volume = 1.0
            self.engine.mainMixerNode.outputVolume = 1.0
            if !self.engine.isRunning {
                self.engine.prepare()
                try? self.engine.start()
                self.setEngineRunningFlag(self.engine.isRunning)
            }
            self.installMicTapIfReady(forceReinstall: false)
            self.sendSilenceKick()
        }
    }

    func start() {
        stateLock.lock()
        if running {
            stateLock.unlock()
            return
        }
        running = true
        firstPacketReported = false
        txMicCallbacks = 0
        txNonZeroBuffers = 0
        micHealthAttempts = 0
        txResidualBuffer.removeAll(keepingCapacity: false)
        let speaker = isSpeakerOn
        stateLock.unlock()

        jitterBuffer.reset()
        micResampler.reset()
        registerAudioObservers()
        startConnection()

        audioQueue.async { [weak self] in
            guard let self else { return }
            self.stateLock.lock()
            let stillActive = self.running
            self.stateLock.unlock()
            guard stillActive else { return }

            self.configureAudioSession(speakerOn: speaker)
            self.attachSourceNodeIfNeeded()
            self.engine.prepare()
            try? self.engine.start()
            self.setEngineRunningFlag(self.engine.isRunning)
            self.receiveNextPacket()

            self.sendSilenceKick()
            self.audioQueue.asyncAfter(deadline: .now() + 0.12) { [weak self] in
                self?.sendSilenceKick()
            }
            self.audioQueue.asyncAfter(deadline: .now() + 0.35) { [weak self] in
                self?.sendSilenceKick()
            }

            self.installMicTapIfReady(forceReinstall: true)
            self.startMicHealthWatchdog()
        }
    }

    private func attachSourceNodeIfNeeded() {
        stateLock.lock()
        let alreadyAttached = sourceAttached
        stateLock.unlock()
        if alreadyAttached { return }

        let jb = self.jitterBuffer
        let node = AVAudioSourceNode(format: playbackFormat) { _, _, frameCount, audioBufferList -> OSStatus in
            let ablPointer = UnsafeMutableAudioBufferListPointer(audioBufferList)
            guard let outBuf = ablPointer.first,
                  let dst = outBuf.mData?.assumingMemoryBound(to: Float.self) else {
                return noErr
            }
            jb.render(into: dst, frameCount: Int(frameCount))
            return noErr
        }
        self.sourceNode = node
        engine.attach(node)
        engine.connect(node, to: engine.mainMixerNode, format: playbackFormat)
        node.volume = 1.0
        engine.mainMixerNode.outputVolume = 1.0

        stateLock.lock()
        sourceAttached = true
        stateLock.unlock()
    }

    private func registerAudioObservers() {
        removeAudioObservers()
        let nc = NotificationCenter.default
        let configObs = nc.addObserver(forName: .AVAudioEngineConfigurationChange, object: engine, queue: .main) { [weak self] _ in
            self?.scheduleEngineOrRouteRecovery(reinstallMic: true, applySession: false)
        }
        let routeObs = nc.addObserver(forName: AVAudioSession.routeChangeNotification, object: nil, queue: .main) { [weak self] note in
            guard let self else { return }
            let rawReason = note.userInfo?[AVAudioSessionRouteChangeReasonKey] as? UInt
            let reason = rawReason.flatMap { AVAudioSession.RouteChangeReason(rawValue: $0) }
            // Never read AVAudioEngine state off .main; inspect safely on audioQueue.
            if reason == .override || reason == .categoryChange || reason == .noSuitableRouteForCategory {
                self.stateLock.lock()
                let elapsed = CFAbsoluteTimeGetCurrent() - self.lastSpeakerChangeAt
                let engineUp = self.isEngineRunningFlag
                self.stateLock.unlock()
                if elapsed < 0.8 && engineUp {
                    return
                }
                self.scheduleEngineOrRouteRecovery(reinstallMic: false, applySession: false)
                return
            }
            let shouldReinstallMic = (reason == .newDeviceAvailable || reason == .oldDeviceUnavailable || reason == .routeConfigurationChange || reason == .wakeFromSleep)
            if shouldReinstallMic {
                self.scheduleEngineOrRouteRecovery(reinstallMic: true, applySession: false)
            }
        }
        let interruptObs = nc.addObserver(forName: AVAudioSession.interruptionNotification, object: nil, queue: .main) { [weak self] note in
            guard let self,
                  let typeVal = note.userInfo?[AVAudioSessionInterruptionTypeKey] as? UInt,
                  let type = AVAudioSession.InterruptionType(rawValue: typeVal),
                  type == .ended else { return }
            self.scheduleEngineOrRouteRecovery(reinstallMic: true, applySession: true)
        }
        observers = [configObs, routeObs, interruptObs]
    }

    private func removeAudioObservers() {
        let nc = NotificationCenter.default
        for obs in observers {
            nc.removeObserver(obs)
        }
        observers.removeAll()
        stateLock.lock()
        let pending = configChangeDebounceWork
        configChangeDebounceWork = nil
        stateLock.unlock()
        pending?.cancel()
    }

    private func scheduleEngineOrRouteRecovery(reinstallMic: Bool, applySession: Bool) {
        audioQueue.async { [weak self] in
            guard let self else { return }
            self.stateLock.lock()
            let active = self.running
            let prev = self.configChangeDebounceWork
            self.stateLock.unlock()
            prev?.cancel()
            guard active else { return }
            let work = DispatchWorkItem { [weak self] in
                self?.handleEngineOrRouteChanged(reinstallMic: reinstallMic, applySession: applySession)
            }
            self.stateLock.lock()
            self.configChangeDebounceWork = work
            self.stateLock.unlock()
            self.audioQueue.asyncAfter(deadline: .now() + 0.14, execute: work)
        }
    }

    private func handleEngineOrRouteChanged(reinstallMic: Bool, applySession: Bool) {
        stateLock.lock()
        let active = self.running
        let speaker = self.isSpeakerOn
        stateLock.unlock()
        guard active else { return }

        if applySession {
            configureAudioSession(speakerOn: speaker)
        } else {
            let session = AVAudioSession.sharedInstance()
            let outputs = session.currentRoute.outputs
            let hasExternal = outputs.contains {
                $0.portType == .bluetoothA2DP || $0.portType == .bluetoothHFP ||
                $0.portType == .bluetoothLE || $0.portType == .headphones || $0.portType == .usbAudio
            }
            if !hasExternal {
                let onSpeaker = outputs.contains { $0.portType == .builtInSpeaker }
                if onSpeaker != speaker {
                    try? session.overrideOutputAudioPort(speaker ? .speaker : .none)
                }
            }
        }
        attachSourceNodeIfNeeded()
        sourceNode?.volume = 1.0
        engine.mainMixerNode.outputVolume = 1.0
        if !engine.isRunning {
            engine.prepare()
            try? engine.start()
            setEngineRunningFlag(engine.isRunning)
        }
        if reinstallMic {
            installMicTapIfReady(forceReinstall: true)
        } else {
            installMicTapIfReady(forceReinstall: false)
        }
    }

    private func startMicHealthWatchdog() {
        micHealthTimer?.cancel()
        let timer = DispatchSource.makeTimerSource(queue: audioQueue)
        timer.schedule(deadline: .now() + 1.2, repeating: 1.5)
        timer.setEventHandler { [weak self] in
            guard let self else { return }
            self.stateLock.lock()
            let active = self.running
            let muted = self.isMuted
            let callbacks = self.txMicCallbacks
            let nonZero = self.txNonZeroBuffers
            let attempts = self.micHealthAttempts
            let speaker = self.isSpeakerOn
            if active && !muted && (callbacks == 0 || nonZero == 0) {
                self.micHealthAttempts += 1
            }
            self.stateLock.unlock()

            guard active else {
                self.micHealthTimer?.cancel()
                self.micHealthTimer = nil
                return
            }
            if nonZero > 0 || muted {
                return
            }
            // Retry aggressively at first, then keep trying periodically (every 3rd tick) instead of permanently giving up
            if attempts > 12 && (attempts % 3 != 0) {
                return
            }
            if ActorClient.isMicPermissionDenied() {
                self.onAudioWarning?("Allow Microphone in iPhone Settings to send voice.")
                return
            }
            if callbacks == 0 || attempts == 4 || attempts == 8 {
                self.restartEngineWithoutNodeVoiceProcessing(speakerOn: speaker)
            } else {
                self.installMicTapIfReady(forceReinstall: callbacks == 0)
                if !self.engine.isRunning {
                    self.engine.prepare()
                    try? self.engine.start()
                    self.setEngineRunningFlag(self.engine.isRunning)
                }
            }
        }
        self.micHealthTimer = timer
        timer.resume()
    }

    private func restartEngineWithoutNodeVoiceProcessing(speakerOn: Bool) {
        stateLock.lock()
        let active = running
        stateLock.unlock()
        guard active else { return }

        engine.inputNode.removeTap(onBus: 0)
        engine.stop()
        setEngineRunningFlag(false)
        micResampler.reset()
        configureAudioSession(speakerOn: speakerOn)
        attachSourceNodeIfNeeded()
        sourceNode?.volume = 1.0
        engine.mainMixerNode.outputVolume = 1.0
        engine.prepare()
        try? engine.start()
        setEngineRunningFlag(engine.isRunning)
        stateLock.lock()
        micTapInstalled = false
        stateLock.unlock()
        installMicTapIfReady(forceReinstall: true)
    }

    private func startConnection() {
        connection.stateUpdateHandler = { [weak self] state in
            guard let self else { return }
            switch state {
            case .ready:
                self.sendSilenceKick()
            case .failed:
                self.stateLock.lock()
                let shouldFallback = self.running && self.usedBoundPort
                if shouldFallback { self.usedBoundPort = false }
                self.stateLock.unlock()
                if shouldFallback {
                    self.connection.cancel()
                    self.connection = Self.makeConnection(hostIp: self.hostIp, port: self.port, bindLocalPort: false)
                    self.startConnection()
                    self.receiveNextPacket()
                }
            default:
                break
            }
        }
        connection.start(queue: .global(qos: .userInteractive))
    }

    private func installMicTapIfReady(forceReinstall: Bool) {
        guard ActorClient.isMicPermissionGranted() else {
            if ActorClient.isMicPermissionDenied() {
                onAudioWarning?("Allow Microphone in iPhone Settings to send voice.")
            }
            return
        }

        stateLock.lock()
        let active = running
        let alreadyInstalled = micTapInstalled
        stateLock.unlock()
        guard active else { return }
        if alreadyInstalled && !forceReinstall { return }

        let input = engine.inputNode
        let hwFormat = input.inputFormat(forBus: 0)
        let outFormat = input.outputFormat(forBus: 0)
        let formatsValid =
            hwFormat.sampleRate > 0 && hwFormat.channelCount > 0 &&
            outFormat.sampleRate > 0 && outFormat.channelCount > 0 &&
            hwFormat.sampleRate == outFormat.sampleRate &&
            hwFormat.channelCount == outFormat.channelCount
        guard formatsValid else {
            stateLock.lock()
            micTapInstalled = false
            let shouldSchedule = !micTapRetryScheduled
            if shouldSchedule { micTapRetryScheduled = true }
            stateLock.unlock()
            if shouldSchedule {
                audioQueue.asyncAfter(deadline: .now() + 0.25) { [weak self] in
                    guard let self else { return }
                    self.stateLock.lock()
                    self.micTapRetryScheduled = false
                    let stillActive = self.running
                    self.stateLock.unlock()
                    if stillActive {
                        self.installMicTapIfReady(forceReinstall: true)
                    }
                }
            }
            return
        }

        input.removeTap(onBus: 0)
        micResampler.reset()
        stateLock.lock()
        micTapInstalled = true
        stateLock.unlock()

        // 960 frames at 48 kHz = exact 20 ms frame boundary matching UDP Opus packets cleanly.
        // Pass validated explicit outFormat (matching hwFormat) so installTap never throws NSException.
        input.installTap(onBus: 0, bufferSize: 960, format: outFormat) { [weak self] buffer, _ in
            guard let self else { return }
            self.stateLock.lock()
            let shouldSend = self.running && !self.isMuted
            if self.running {
                self.txMicCallbacks &+= 1
            }
            self.stateLock.unlock()
            guard shouldSend else { return }
            if let result = self.micResampler.convertTo16kHzInt16Data(buffer) {
                if result.peakAbs > 0.0005 {
                    self.stateLock.lock()
                    self.txNonZeroBuffers &+= 1
                    self.stateLock.unlock()
                }
                self.sendPcmData(result.data)
            }
        }

        if !engine.isRunning {
            engine.prepare()
            try? engine.start()
            setEngineRunningFlag(engine.isRunning)
        }
    }

    private func sendSilenceKick() {
        stateLock.lock()
        let active = running
        stateLock.unlock()
        guard active else { return }
        let silence = Data(repeating: 0, count: ActorConstants.pcmBytesPerFrame)
        sendPcmData(silence)
    }

    func stop() {
        stateLock.lock()
        if !running {
            stateLock.unlock()
            return
        }
        running = false
        micTapInstalled = false
        sourceAttached = false
        lastConfiguredSpeakerOn = nil
        txResidualBuffer.removeAll(keepingCapacity: false)
        let activeConn = connection
        stateLock.unlock()

        removeAudioObservers()
        activeConn.cancel()
        setEngineRunningFlag(false)
        audioQueue.async { [weak self] in
            guard let self else { return }
            self.micHealthTimer?.cancel()
            self.micHealthTimer = nil
            self.engine.inputNode.removeTap(onBus: 0)
            self.engine.stop()
            self.setEngineRunningFlag(false)
            if let node = self.sourceNode {
                self.engine.detach(node)
                self.sourceNode = nil
            }
            self.jitterBuffer.reset()
            self.micResampler.reset()
            try? AVAudioSession.sharedInstance().setActive(false, options: .notifyOthersOnDeactivation)
        }
    }

    private func sendPcmData(_ data: Data) {
        var chunksToSend: [(UInt32, Data)] = []
        stateLock.lock()
        txResidualBuffer.append(data)
        while txResidualBuffer.count >= ActorConstants.pcmBytesPerFrame {
            let chunk = txResidualBuffer.prefix(ActorConstants.pcmBytesPerFrame)
            chunksToSend.append((txSeq &+ 1, Data(chunk)))
            txSeq &+= 1
            txResidualBuffer.removeFirst(ActorConstants.pcmBytesPerFrame)
        }
        stateLock.unlock()

        let ts = UInt32(truncatingIfNeeded: UInt64(Date().timeIntervalSince1970 * 1000))
        for (seq, chunk) in chunksToSend {
            if let packet = cipher.encryptFrame(pcmPayload: chunk, sequence: seq, timestampMs: ts) {
                connection.send(content: packet, completion: .contentProcessed { _ in })
            }
        }
    }

    private func receiveNextPacket() {
        stateLock.lock()
        let active = running
        let activeConn = connection
        stateLock.unlock()
        guard active else { return }
        activeConn.receiveMessage { [weak self] data, _, _, _ in
            guard let self else { return }
            self.stateLock.lock()
            let stillActive = self.running && self.connection === activeConn
            self.stateLock.unlock()
            guard stillActive else { return }
            if let data, let (seq, pcm) = self.cipher.decryptFrame(data), pcm.count >= 2 {
                var reportFirst = false
                self.stateLock.lock()
                if !self.firstPacketReported {
                    self.firstPacketReported = true
                    reportFirst = true
                }
                self.stateLock.unlock()
                if reportFirst {
                    self.onFirstPacketReceived?()
                }
                self.jitterBuffer.push(seq: seq, pcm: pcm) { [weak self] in
                    self?.cipher.concealFrame()
                }
            }
            self.receiveNextPacket()
        }
    }

    private func configureAudioSession(speakerOn: Bool) {
        let session = AVAudioSession.sharedInstance()
        stateLock.lock()
        let aec = isAecEnabled
        self.lastSpeakerChangeAt = CFAbsoluteTimeGetCurrent()
        self.lastConfiguredSpeakerOn = speakerOn
        stateLock.unlock()
        // Stay on .voiceChat consistently for hardware AEC + CallKit stability;
        // toggle speaker via .defaultToSpeaker + overrideOutputAudioPort without mid-call mode churn.
        let mode: AVAudioSession.Mode = aec ? .voiceChat : .default
        let options: AVAudioSession.CategoryOptions = speakerOn
            ? [.allowBluetooth, .defaultToSpeaker]
            : [.allowBluetooth]
        do {
            try session.setCategory(.playAndRecord, mode: mode, options: options)
        } catch {
            try? session.setCategory(.playAndRecord, mode: .default, options: options)
        }
        try? session.setPreferredSampleRate(ActorConstants.sampleRate)
        try? session.setPreferredIOBufferDuration(0.02)
        if session.isInputAvailable {
            try? session.setPreferredInputNumberOfChannels(1)
            let currentInputs = session.currentRoute.inputs
            let hasExternalInput = currentInputs.contains {
                $0.portType == .bluetoothHFP || $0.portType == .headsetMic || $0.portType == .usbAudio
            }
            let alreadyBuiltIn = currentInputs.contains { $0.portType == .builtInMic }
            if !hasExternalInput && !alreadyBuiltIn,
               let builtInMic = session.availableInputs?.first(where: { $0.portType == .builtInMic }) {
                try? session.setPreferredInput(builtInMic)
            }
        }
        try? session.setActive(true)
        do {
            try session.overrideOutputAudioPort(speakerOn ? .speaker : .none)
        } catch {
            if speakerOn {
                try? session.setCategory(.playAndRecord, mode: .default, options: [.allowBluetooth, .defaultToSpeaker])
                try? session.setActive(true)
                try? session.overrideOutputAudioPort(.speaker)
            }
        }
        sourceNode?.volume = 1.0
        engine.mainMixerNode.outputVolume = 1.0
    }
}
