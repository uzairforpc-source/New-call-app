import Foundation
import CallKit
import AVFoundation

/// Integrates Apple's native CallKit UI so incoming calls from the paired Actual phone
/// pop up full-screen on the locked iPhone with Slide-to-Answer and the default iPhone ringtone.
/// Works locally over Wi-Fi/Hotspot/VPN without requiring PushKit entitlements.
@MainActor
final class CallKitManager: NSObject, CXProviderDelegate {
    static let shared = CallKitManager()

    var onAnswerCall: ((UUID) -> Void)?
    var onEndCall: ((UUID) -> Void)?
    var onSetMuted: ((UUID, Bool) -> Void)?
    var onSetHeld: ((UUID, Bool) -> Void)?
    var onSendDtmf: ((UUID, String) -> Void)?
    var onAudioSessionActivated: (() -> Void)?
    var onAudioSessionDeactivated: (() -> Void)?

    private let provider: CXProvider
    private let callController = CXCallController()
    private(set) var currentCallUUID: UUID?
    private var isCallKitAudioActive = false
    var isSpeakerOn: Bool = false

    private override init() {
        let config = CXProviderConfiguration()
        config.supportsVideo = false
        config.maximumCallsPerCallGroup = 2
        config.maximumCallGroups = 2
        config.supportedHandleTypes = [.phoneNumber, .generic]
        config.includesCallsInRecents = true
        // Leaving ringtoneSound nil uses the iPhone's default system ringtone.
        config.ringtoneSound = nil
        self.provider = CXProvider(configuration: config)
        super.init()
        self.provider.setDelegate(self, queue: .main)
    }

    var hasActiveCall: Bool {
        currentCallUUID != nil
    }

    /// Updates CallKit's ringtone live using a sound filename located in Library/Sounds (or nil for iPhone default).
    func updateRingtoneSound(_ soundFileName: String?) {
        let config = CXProviderConfiguration()
        config.supportsVideo = false
        config.maximumCallsPerCallGroup = 2
        config.maximumCallGroups = 2
        config.supportedHandleTypes = [.phoneNumber, .generic]
        config.includesCallsInRecents = true
        config.ringtoneSound = soundFileName
        provider.configuration = config
    }

    func reportIncomingCall(
        uuid: UUID = UUID(),
        handle: String,
        displayName: String,
        completion: ((Error?) -> Void)? = nil
    ) {
        if let existing = currentCallUUID, existing != uuid {
            provider.reportCall(with: existing, endedAt: Date(), reason: .answeredElsewhere)
        }
        currentCallUUID = uuid

        let update = CXCallUpdate()
        let isPhone = handle.rangeOfCharacter(from: CharacterSet(charactersIn: "0123456789+")) != nil
        update.remoteHandle = CXHandle(type: isPhone ? .phoneNumber : .generic, value: handle.isEmpty ? "Unknown" : handle)
        update.localizedCallerName = displayName.isEmpty ? handle : displayName
        update.supportsGrouping = false
        update.supportsUngrouping = false
        update.supportsHolding = true
        update.supportsDTMF = true
        update.hasVideo = false

        provider.reportNewIncomingCall(with: uuid, update: update) { [weak self] error in
            Task { @MainActor in
                if error != nil {
                    self?.currentCallUUID = nil
                }
                completion?(error)
            }
        }
    }

    func reportOutgoingCallConnecting(uuid: UUID = UUID(), handle: String, displayName: String) {
        if let existing = currentCallUUID, existing != uuid {
            provider.reportCall(with: existing, endedAt: Date(), reason: .remoteEnded)
        }
        currentCallUUID = uuid

        let cxHandle = CXHandle(type: .phoneNumber, value: handle.isEmpty ? "Unknown" : handle)
        let action = CXStartCallAction(call: uuid, handle: cxHandle)
        action.contactIdentifier = displayName
        let transaction = CXTransaction(action: action)
        callController.request(transaction) { [weak self] _ in
            Task { @MainActor in
                self?.provider.reportOutgoingCall(with: uuid, startedConnectingAt: Date())
            }
        }
    }

    func reportOutgoingCallConnected() {
        guard let uuid = currentCallUUID else { return }
        provider.reportOutgoingCall(with: uuid, connectedAt: Date())
    }

    func reportCallConnectedFromRemote() {
        guard let uuid = currentCallUUID else { return }
        let action = CXAnswerCallAction(call: uuid)
        let tx = CXTransaction(action: action)
        callController.request(tx) { _ in }
    }

    func reportCallEnded(reason: CXCallEndedReason = .remoteEnded) {
        guard let uuid = currentCallUUID else { return }
        currentCallUUID = nil
        provider.reportCall(with: uuid, endedAt: Date(), reason: reason)
    }

    func requestEndCallFromApp() {
        guard let uuid = currentCallUUID else { return }
        currentCallUUID = nil
        let action = CXEndCallAction(call: uuid)
        let tx = CXTransaction(action: action)
        callController.request(tx) { [weak self] error in
            if error != nil {
                Task { @MainActor in
                    self?.provider.reportCall(with: uuid, endedAt: Date(), reason: .remoteEnded)
                }
            }
        }
    }

    func requestSetMutedFromApp(_ muted: Bool) {
        guard let uuid = currentCallUUID else { return }
        let action = CXSetMutedCallAction(call: uuid, muted: muted)
        callController.request(CXTransaction(action: action)) { _ in }
    }

    // MARK: - CXProviderDelegate

    nonisolated func providerDidReset(_ provider: CXProvider) {
        Task { @MainActor in
            self.currentCallUUID = nil
            self.isCallKitAudioActive = false
            self.onAudioSessionDeactivated?()
        }
    }

    nonisolated func provider(_ provider: CXProvider, perform action: CXAnswerCallAction) {
        let uuid = action.callUUID
        Task { @MainActor in
            self.configureVoiceAudioSession()
            self.onAnswerCall?(uuid)
            action.fulfill()
        }
    }

    nonisolated func provider(_ provider: CXProvider, perform action: CXEndCallAction) {
        let uuid = action.callUUID
        Task { @MainActor in
            if self.currentCallUUID == uuid {
                self.currentCallUUID = nil
            }
            self.onEndCall?(uuid)
            action.fulfill()
        }
    }

    nonisolated func provider(_ provider: CXProvider, perform action: CXSetMutedCallAction) {
        let uuid = action.callUUID
        let isMuted = action.isMuted
        Task { @MainActor in
            self.onSetMuted?(uuid, isMuted)
            action.fulfill()
        }
    }

    nonisolated func provider(_ provider: CXProvider, perform action: CXSetHeldCallAction) {
        let uuid = action.callUUID
        let isHeld = action.isOnHold
        Task { @MainActor in
            self.onSetHeld?(uuid, isHeld)
            action.fulfill()
        }
    }

    nonisolated func provider(_ provider: CXProvider, perform action: CXPlayDTMFCallAction) {
        let uuid = action.callUUID
        let digits = action.digits
        Task { @MainActor in
            self.onSendDtmf?(uuid, digits)
            action.fulfill()
        }
    }

    nonisolated func provider(_ provider: CXProvider, perform action: CXStartCallAction) {
        Task { @MainActor in
            self.configureVoiceAudioSession()
            action.fulfill()
        }
    }

    nonisolated func provider(_ provider: CXProvider, didActivate audioSession: AVAudioSession) {
        Task { @MainActor in
            self.isCallKitAudioActive = true
            self.onAudioSessionActivated?()
        }
    }

    nonisolated func provider(_ provider: CXProvider, didDeactivate audioSession: AVAudioSession) {
        Task { @MainActor in
            self.isCallKitAudioActive = false
            self.onAudioSessionDeactivated?()
        }
    }

    private func configureVoiceAudioSession() {
        let session = AVAudioSession.sharedInstance()
        let mode: AVAudioSession.Mode = isSpeakerOn ? .videoChat : .voiceChat
        let options: AVAudioSession.CategoryOptions = [.allowBluetooth]
        do {
            try session.setCategory(.playAndRecord, mode: mode, options: options)
        } catch {
            let fallbackOptions: AVAudioSession.CategoryOptions = isSpeakerOn
                ? [.allowBluetooth, .defaultToSpeaker]
                : [.allowBluetooth]
            try? session.setCategory(.playAndRecord, mode: .default, options: fallbackOptions)
        }
        try? session.setPreferredSampleRate(ActorConstants.sampleRate)
        try? session.setPreferredIOBufferDuration(0.02)
        try? session.overrideOutputAudioPort(isSpeakerOn ? .speaker : .none)
    }
}
