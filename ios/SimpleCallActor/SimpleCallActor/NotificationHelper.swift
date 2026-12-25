import Foundation
import UserNotifications
import AudioToolbox
import AVFoundation
import CoreMedia
import CoreHaptics
import UIKit

final class NotificationHelper: NSObject, UNUserNotificationCenterDelegate, AVAudioPlayerDelegate {
    static let shared = NotificationHelper()

    static let incomingCallCategory = "TRRN_INCOMING_CALL"
    static let actionAnswer = "TRRN_ACTION_ANSWER"
    static let actionDecline = "TRRN_ACTION_DECLINE"

    static let smsMessageCategory = "TRRN_SMS_MESSAGE"
    static let actionReplySms = "TRRN_ACTION_REPLY_SMS"

    static let otpMessageCategory = "TRRN_OTP_MESSAGE"
    static let actionCopyOtp = "TRRN_ACTION_COPY_OTP"

    private static let customRingtoneBaseName = "trrn_custom_ringtone"
    private static let smsIconFileName = "trrn_sms_bubble.png"
    private static let otpIconFileName = "trrn_otp_shield.png"

    var onAnswerFromNotification: (() -> Void)?
    var onDeclineFromNotification: (() -> Void)?
    var onReplySms: ((String, String, Int) -> Void)?
    var onOpenMessages: ((String?) -> Void)?
    var onOpenRecents: (() -> Void)?
    var onVolumeSilence: (() -> Void)?

    private var ringPlayer: AVAudioPlayer?
    private var systemRingTimer: Timer?
    private var previewPlayer: AVAudioPlayer?
    private var onPreviewFinished: (() -> Void)?
    private var vibrateTimer: Timer?
    private var volumeObservation: NSKeyValueObservation?
    private var initialRingVolume: Float = 0
    private var availableSounds: Set<String> = []
    private var smsIconMasterUrl: URL?
    private var otpIconMasterUrl: URL?
    private var hapticEngine: CHHapticEngine?
    private var isRinging: Bool = false
    private var interruptionObserverInstalled: Bool = false

    private override init() {
        super.init()
    }

    func configure() {
        let center = UNUserNotificationCenter.current()
        center.delegate = self

        prepareRingtoneFilesIfNeeded()
        prepareSmsSoundsAndIconsIfNeeded()

        // Incoming Call category with Accept & Decline buttons
        let answer = UNNotificationAction(
            identifier: Self.actionAnswer,
            title: "Accept",
            options: [.foreground]
        )
        let decline = UNNotificationAction(
            identifier: Self.actionDecline,
            title: "Decline",
            options: [.destructive]
        )
        let callCategory = UNNotificationCategory(
            identifier: Self.incomingCallCategory,
            actions: [answer, decline],
            intentIdentifiers: [],
            options: [.customDismissAction]
        )

        // Distinct Text Message category with inline Reply input
        let reply = UNTextInputNotificationAction(
            identifier: Self.actionReplySms,
            title: "Reply",
            options: [],
            textInputButtonTitle: "Send",
            textInputPlaceholder: "Type a message..."
        )
        let smsCategory = UNNotificationCategory(
            identifier: Self.smsMessageCategory,
            actions: [reply],
            intentIdentifiers: [],
            options: []
        )

        let copyOtp = UNNotificationAction(
            identifier: Self.actionCopyOtp,
            title: "Copy Code",
            options: []
        )
        let otpCategory = UNNotificationCategory(
            identifier: Self.otpMessageCategory,
            actions: [copyOtp, reply],
            intentIdentifiers: [],
            options: []
        )

        center.setNotificationCategories([callCategory, smsCategory, otpCategory])
    }

    func requestAuthorization() {
        UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .sound, .badge]) { _, _ in }
    }

    func updateBadge(count: Int) {
        let safe = max(0, count)
        DispatchQueue.main.async {
            if #available(iOS 16.0, *) {
                UNUserNotificationCenter.current().setBadgeCount(safe) { _ in }
            } else {
                UIApplication.shared.applicationIconBadgeNumber = safe
            }
        }
    }

    // MARK: - Library/Sounds Helpers

    private func soundsDirectoryUrl() -> URL? {
        let fm = FileManager.default
        guard let libraryDir = fm.urls(for: .libraryDirectory, in: .userDomainMask).first else { return nil }
        let soundsDir = libraryDir.appendingPathComponent("Sounds", isDirectory: true)
        try? fm.createDirectory(at: soundsDir, withIntermediateDirectories: true)
        return soundsDir
    }

    private func soundUrl(for fileName: String) -> URL? {
        soundsDirectoryUrl()?.appendingPathComponent(fileName)
    }

    func customRingtoneExists(fileName: String?) -> Bool {
        guard let fileName, !fileName.isEmpty, let url = soundUrl(for: fileName) else { return false }
        return FileManager.default.fileExists(atPath: url.path)
    }

    /// Returns the filename inside Library/Sounds for CallKit & notifications, or nil for iPhone default.
    func soundFileNameForCallKit(preset: RingtonePreset, customFileName: String?) -> String? {
        switch preset {
        case .systemDefault:
            return nil
        case .custom:
            if let customFileName, customRingtoneExists(fileName: customFileName) {
                return customFileName
            }
            return RingtonePreset.classic.soundFileName
        case .classic, .marimba, .chime, .pulse:
            guard let name = preset.soundFileName else { return nil }
            if availableSounds.contains(name) || customRingtoneExists(fileName: name) {
                return name
            }
            return nil
        }
    }

    /// Imports a user-selected audio file into Library/Sounds as a CallKit/notification-safe sound (<= 28s).
    func importCustomRingtone(from sourceURL: URL, completion: @escaping (Result<String, Error>) -> Void) {
        let needsScope = sourceURL.startAccessingSecurityScopedResource()
        let finish: (Result<String, Error>) -> Void = { result in
            if needsScope {
                sourceURL.stopAccessingSecurityScopedResource()
            }
            DispatchQueue.main.async {
                completion(result)
            }
        }

        guard let soundsDir = soundsDirectoryUrl() else {
            finish(.failure(NSError(domain: "SimpleCallRingtone", code: 1, userInfo: [NSLocalizedDescriptionKey: "Unable to access app Sounds folder."])))
            return
        }

        let fm = FileManager.default
        let ext = sourceURL.pathExtension.lowercased()
        let directSafeExts: Set<String> = ["wav", "caf", "aif", "aiff"]
        let durationSec = AVURLAsset(url: sourceURL).duration.seconds
        let needsTrim = durationSec.isFinite && durationSec > 29.0

        // Clean any previously imported custom ringtones
        func removeOldCustomFiles() {
            if let items = try? fm.contentsOfDirectory(at: soundsDir, includingPropertiesForKeys: nil) {
                for item in items where item.lastPathComponent.hasPrefix(Self.customRingtoneBaseName) {
                    try? fm.removeItem(at: item)
                    availableSounds.remove(item.lastPathComponent)
                }
            }
        }

        if directSafeExts.contains(ext) && !needsTrim {
            let destName = "\(Self.customRingtoneBaseName).\(ext)"
            let destUrl = soundsDir.appendingPathComponent(destName)
            do {
                removeOldCustomFiles()
                try fm.copyItem(at: sourceURL, to: destUrl)
                availableSounds.insert(destName)
                finish(.success(destName))
            } catch {
                finish(.failure(error))
            }
            return
        }

        // Convert (.mp3, .m4a, etc.) or trim (>29s) into CallKit-compatible M4A capped at 28 seconds
        let destName = "\(Self.customRingtoneBaseName).m4a"
        let destUrl = soundsDir.appendingPathComponent(destName)
        let asset = AVURLAsset(url: sourceURL)
        guard let exporter = AVAssetExportSession(asset: asset, presetName: AVAssetExportPresetAppleM4A) else {
            finish(.failure(NSError(domain: "SimpleCallRingtone", code: 2, userInfo: [NSLocalizedDescriptionKey: "Unsupported audio format. Choose a WAV, M4A, MP3, or CAF file."])))
            return
        }

        removeOldCustomFiles()
        exporter.outputURL = destUrl
        exporter.outputFileType = .m4a
        if needsTrim {
            exporter.timeRange = CMTimeRange(start: .zero, duration: CMTime(seconds: 28.0, preferredTimescale: 600))
        } else if durationSec.isFinite && durationSec > 0 {
            exporter.timeRange = CMTimeRange(start: .zero, duration: CMTime(seconds: min(28.0, durationSec), preferredTimescale: 600))
        }
        exporter.exportAsynchronously { [weak self] in
            if exporter.status == .completed && fm.fileExists(atPath: destUrl.path) {
                self?.availableSounds.insert(destName)
                finish(.success(destName))
            } else {
                let err = exporter.error ?? NSError(domain: "SimpleCallRingtone", code: 3, userInfo: [NSLocalizedDescriptionKey: "Could not convert audio file."])
                finish(.failure(err))
            }
        }
    }

    func removeCustomRingtone() {
        let fm = FileManager.default
        guard let soundsDir = soundsDirectoryUrl(),
              let items = try? fm.contentsOfDirectory(at: soundsDir, includingPropertiesForKeys: nil) else {
            return
        }
        for item in items where item.lastPathComponent.hasPrefix(Self.customRingtoneBaseName) {
            try? fm.removeItem(at: item)
            availableSounds.remove(item.lastPathComponent)
        }
    }

    // MARK: - Ringtone Presets (WAV Synthesis)

    private func prepareRingtoneFilesIfNeeded() {
        guard let soundsDir = soundsDirectoryUrl() else { return }
        let fm = FileManager.default

        let presets: [(String, () -> Data)] = [
            ("trrn_ring.wav", { Self.generateClassicRingtoneWav(durationSec: 12.0) }),
            ("trrn_ring_marimba.wav", { Self.generateMarimbaRingtoneWav(durationSec: 12.0) }),
            ("trrn_ring_chime.wav", { Self.generateChimeRingtoneWav(durationSec: 12.0) }),
            ("trrn_ring_pulse.wav", { Self.generatePulseRingtoneWav(durationSec: 12.0) })
        ]

        for (fileName, builder) in presets {
            let target = soundsDir.appendingPathComponent(fileName)
            if !fm.fileExists(atPath: target.path) {
                try? builder().write(to: target, options: .atomic)
            }
            if fm.fileExists(atPath: target.path) {
                availableSounds.insert(fileName)
            }
        }
    }

    private static func wrapPcmAsWav(pcm: Data, sampleRate: Int) -> Data {
        var header = Data(capacity: 44)
        let byteRate = UInt32(sampleRate * 2)
        let dataSize = UInt32(pcm.count)
        let chunkSize = UInt32(36) + dataSize

        header.append(contentsOf: "RIFF".utf8)
        appendLE(chunkSize, to: &header)
        header.append(contentsOf: "WAVE".utf8)
        header.append(contentsOf: "fmt ".utf8)
        appendLE(UInt32(16), to: &header)          // PCM subchunk size
        appendLE(UInt16(1), to: &header)           // PCM format
        appendLE(UInt16(1), to: &header)           // Mono
        appendLE(UInt32(sampleRate), to: &header)  // Sample rate
        appendLE(byteRate, to: &header)
        appendLE(UInt16(2), to: &header)           // Block align
        appendLE(UInt16(16), to: &header)          // Bits per sample
        header.append(contentsOf: "data".utf8)
        appendLE(dataSize, to: &header)

        var wav = Data(capacity: header.count + pcm.count)
        wav.append(header)
        wav.append(pcm)
        return wav
    }

    private static func appendLE<T: FixedWidthInteger>(_ value: T, to data: inout Data) {
        var v = value.littleEndian
        withUnsafeBytes(of: &v) { data.append(contentsOf: $0) }
    }

    /// Classic warm dual-tone telephone ringtone (440Hz + 480Hz, 1.8s ring / 2.2s pause).
    private static func generateClassicRingtoneWav(durationSec: Double) -> Data {
        let sampleRate = 16000
        let totalSamples = Int(Double(sampleRate) * durationSec)
        let cycleSamples = sampleRate * 4
        let ringSamples = Int(Double(sampleRate) * 1.8)
        let fadeSamples = Int(Double(sampleRate) * 0.04)

        var pcm = Data(capacity: totalSamples * 2)
        for i in 0..<totalSamples {
            let pos = i % cycleSamples
            var sampleVal: Double = 0
            if pos < ringSamples {
                let t = Double(i) / Double(sampleRate)
                let wave = 0.42 * sin(2.0 * .pi * 440.0 * t)
                    + 0.42 * sin(2.0 * .pi * 480.0 * t)
                    + 0.08 * sin(2.0 * .pi * 880.0 * t)
                let shimmer = 0.85 + 0.15 * sin(2.0 * .pi * 16.0 * t)
                let env: Double
                if pos < fadeSamples {
                    env = Double(pos) / Double(fadeSamples)
                } else if pos > ringSamples - fadeSamples {
                    env = Double(ringSamples - pos) / Double(fadeSamples)
                } else {
                    env = 1.0
                }
                sampleVal = wave * shimmer * env * 0.65
            }
            var int16 = Int16(max(-1.0, min(1.0, sampleVal)) * 32767.0).littleEndian
            withUnsafeBytes(of: &int16) { pcm.append(contentsOf: $0) }
        }
        return wrapPcmAsWav(pcm: pcm, sampleRate: sampleRate)
    }

    /// Warm wooden marimba-inspired melody (C5-E5-G5-C6) repeating smoothly.
    private static func generateMarimbaRingtoneWav(durationSec: Double) -> Data {
        let sampleRate = 16000
        let totalSamples = Int(Double(sampleRate) * durationSec)
        let cycleSec = 2.0
        let notes: [(start: Double, freq: Double)] = [
            (0.00, 523.25), (0.16, 659.25), (0.32, 783.99), (0.48, 1046.50),
            (0.76, 783.99), (0.92, 659.25), (1.08, 523.25), (1.26, 659.25)
        ]

        var pcm = Data(capacity: totalSamples * 2)
        for i in 0..<totalSamples {
            let ct = (Double(i) / Double(sampleRate)).truncatingRemainder(dividingBy: cycleSec)
            var sampleVal: Double = 0
            for note in notes where ct >= note.start && ct < note.start + 0.34 {
                let nt = ct - note.start
                let env = min(1.0, nt / 0.006) * exp(-nt * 11.5)
                let wave = 0.78 * sin(2.0 * .pi * note.freq * nt) + 0.22 * sin(2.0 * .pi * note.freq * 3.0 * nt) * exp(-nt * 22.0)
                sampleVal += wave * env * 0.48
            }
            var int16 = Int16(max(-1.0, min(1.0, sampleVal)) * 32767.0).littleEndian
            withUnsafeBytes(of: &int16) { pcm.append(contentsOf: $0) }
        }
        return wrapPcmAsWav(pcm: pcm, sampleRate: sampleRate)
    }

    /// Bright crystalline bell chime sequence (F5-A5-C6).
    private static func generateChimeRingtoneWav(durationSec: Double) -> Data {
        let sampleRate = 16000
        let totalSamples = Int(Double(sampleRate) * durationSec)
        let cycleSec = 2.4
        let notes: [(start: Double, freq: Double)] = [
            (0.00, 698.46), (0.28, 880.00), (0.56, 1046.50),
            (0.95, 880.00), (1.22, 1046.50)
        ]

        var pcm = Data(capacity: totalSamples * 2)
        for i in 0..<totalSamples {
            let ct = (Double(i) / Double(sampleRate)).truncatingRemainder(dividingBy: cycleSec)
            var sampleVal: Double = 0
            for note in notes where ct >= note.start && ct < note.start + 0.85 {
                let nt = ct - note.start
                let env = min(1.0, nt / 0.01) * exp(-nt * 5.2)
                let wave = 0.65 * sin(2.0 * .pi * note.freq * nt)
                    + 0.25 * sin(2.0 * .pi * note.freq * 2.0 * nt) * exp(-nt * 9.0)
                    + 0.10 * sin(2.0 * .pi * note.freq * 2.75 * nt) * exp(-nt * 12.0)
                sampleVal += wave * env * 0.44
            }
            var int16 = Int16(max(-1.0, min(1.0, sampleVal)) * 32767.0).littleEndian
            withUnsafeBytes(of: &int16) { pcm.append(contentsOf: $0) }
        }
        return wrapPcmAsWav(pcm: pcm, sampleRate: sampleRate)
    }

    /// Modern gentle double-pulse call tone.
    private static func generatePulseRingtoneWav(durationSec: Double) -> Data {
        let sampleRate = 16000
        let totalSamples = Int(Double(sampleRate) * durationSec)
        let cycleSec = 2.2
        let pulses: [(start: Double, dur: Double)] = [(0.00, 0.36), (0.48, 0.36)]

        var pcm = Data(capacity: totalSamples * 2)
        for i in 0..<totalSamples {
            let ct = (Double(i) / Double(sampleRate)).truncatingRemainder(dividingBy: cycleSec)
            var sampleVal: Double = 0
            for p in pulses where ct >= p.start && ct < p.start + p.dur {
                let nt = ct - p.start
                let fade = min(1.0, nt / 0.025) * min(1.0, (p.dur - nt) / 0.05)
                let wave = 0.55 * sin(2.0 * .pi * 523.25 * nt) + 0.45 * sin(2.0 * .pi * 659.25 * nt)
                sampleVal += wave * fade * 0.48
            }
            var int16 = Int16(max(-1.0, min(1.0, sampleVal)) * 32767.0).littleEndian
            withUnsafeBytes(of: &int16) { pcm.append(contentsOf: $0) }
        }
        return wrapPcmAsWav(pcm: pcm, sampleRate: sampleRate)
    }

    // MARK: - SMS Chime Presets & Notification Icons

    private func prepareSmsSoundsAndIconsIfNeeded() {
        let fm = FileManager.default
        if let soundsDir = soundsDirectoryUrl() {
            let smsPresets: [(String, () -> Data)] = [
                ("trrn_sms.wav", { Self.generateSmsGlassWav() }),
                ("trrn_sms_droplet.wav", { Self.generateSmsDropletWav() }),
                ("trrn_sms_tritone.wav", { Self.generateSmsTriToneWav() })
            ]
            for (fileName, builder) in smsPresets {
                let target = soundsDir.appendingPathComponent(fileName)
                if !fm.fileExists(atPath: target.path) {
                    try? builder().write(to: target, options: .atomic)
                }
                if fm.fileExists(atPath: target.path) {
                    availableSounds.insert(fileName)
                }
            }
        }

        if let cacheDir = fm.urls(for: .cachesDirectory, in: .userDomainMask).first {
            let smsUrl = cacheDir.appendingPathComponent(Self.smsIconFileName)
            let otpUrl = cacheDir.appendingPathComponent(Self.otpIconFileName)
            if !fm.fileExists(atPath: smsUrl.path), let data = Self.renderBubbleThumbnailPng(isOtp: false) {
                try? data.write(to: smsUrl, options: .atomic)
            }
            if !fm.fileExists(atPath: otpUrl.path), let data = Self.renderBubbleThumbnailPng(isOtp: true) {
                try? data.write(to: otpUrl, options: .atomic)
            }
            smsIconMasterUrl = fm.fileExists(atPath: smsUrl.path) ? smsUrl : nil
            otpIconMasterUrl = fm.fileExists(atPath: otpUrl.path) ? otpUrl : nil
        }
    }

    /// Crisp two-note glass message chime (G5 -> C6).
    private static func generateSmsGlassWav() -> Data {
        let sampleRate = 16000
        let totalSamples = Int(Double(sampleRate) * 0.52)
        var pcm = Data(capacity: totalSamples * 2)

        for i in 0..<totalSamples {
            let t = Double(i) / Double(sampleRate)
            var sampleVal: Double = 0
            if t < 0.28 {
                let env = min(1.0, t / 0.008) * exp(-t * 14.0)
                sampleVal += (0.72 * sin(2.0 * .pi * 783.99 * t) + 0.22 * sin(2.0 * .pi * 1567.98 * t)) * env * 0.42
            }
            if t >= 0.11 {
                let nt = t - 0.11
                let env = min(1.0, nt / 0.008) * exp(-nt * 10.5)
                sampleVal += (0.70 * sin(2.0 * .pi * 1046.50 * nt) + 0.25 * sin(2.0 * .pi * 2093.0 * nt)) * env * 0.48
            }
            var int16 = Int16(max(-1.0, min(1.0, sampleVal)) * 32767.0).littleEndian
            withUnsafeBytes(of: &int16) { pcm.append(contentsOf: $0) }
        }
        return wrapPcmAsWav(pcm: pcm, sampleRate: sampleRate)
    }

    /// Smooth upward water-droplet pop.
    private static func generateSmsDropletWav() -> Data {
        let sampleRate = 16000
        let durationSec = 0.28
        let totalSamples = Int(Double(sampleRate) * durationSec)
        var pcm = Data(capacity: totalSamples * 2)
        var phase = 0.0

        for i in 0..<totalSamples {
            let t = Double(i) / Double(sampleRate)
            let freq = 420.0 + 760.0 * pow(t / durationSec, 0.72)
            phase += 2.0 * .pi * freq / Double(sampleRate)
            let env = min(1.0, t / 0.006) * exp(-t * 11.0)
            let sampleVal = sin(phase) * env * 0.62
            var int16 = Int16(max(-1.0, min(1.0, sampleVal)) * 32767.0).littleEndian
            withUnsafeBytes(of: &int16) { pcm.append(contentsOf: $0) }
        }
        return wrapPcmAsWav(pcm: pcm, sampleRate: sampleRate)
    }

    /// Classic three-note ascending ping (E5 -> G#5 -> B5).
    private static func generateSmsTriToneWav() -> Data {
        let sampleRate = 16000
        let totalSamples = Int(Double(sampleRate) * 0.62)
        let notes: [(start: Double, freq: Double)] = [
            (0.00, 659.25), (0.12, 830.61), (0.24, 987.77)
        ]
        var pcm = Data(capacity: totalSamples * 2)

        for i in 0..<totalSamples {
            let t = Double(i) / Double(sampleRate)
            var sampleVal: Double = 0
            for note in notes where t >= note.start && t < note.start + 0.34 {
                let nt = t - note.start
                let env = min(1.0, nt / 0.005) * exp(-nt * 12.5)
                sampleVal += (0.8 * sin(2.0 * .pi * note.freq * nt) + 0.2 * sin(2.0 * .pi * note.freq * 2.0 * nt)) * env * 0.45
            }
            var int16 = Int16(max(-1.0, min(1.0, sampleVal)) * 32767.0).littleEndian
            withUnsafeBytes(of: &int16) { pcm.append(contentsOf: $0) }
        }
        return wrapPcmAsWav(pcm: pcm, sampleRate: sampleRate)
    }

    private func smsNotificationSound(for preset: SmsTonePreset) -> UNNotificationSound? {
        switch preset {
        case .silent:
            return nil
        case .systemDefault:
            return .default
        case .glass, .droplet, .triTone:
            if let name = preset.soundFileName, availableSounds.contains(name) || customRingtoneExists(fileName: name) {
                return UNNotificationSound(named: UNNotificationSoundName(name))
            }
            return .default
        }
    }

    private static func renderBubbleThumbnailPng(isOtp: Bool) -> Data? {
        let size = CGSize(width: 160, height: 160)
        let renderer = UIGraphicsImageRenderer(size: size)
        let image = renderer.image { ctx in
            let rect = CGRect(origin: .zero, size: size)
            let bgPath = UIBezierPath(roundedRect: rect, cornerRadius: 36)
            bgPath.addClip()

            let topColor = isOtp
                ? UIColor(red: 0.05, green: 0.56, blue: 0.34, alpha: 1.0)
                : UIColor(red: 0.30, green: 0.87, blue: 0.44, alpha: 1.0)
            let bottomColor = isOtp
                ? UIColor(red: 0.02, green: 0.38, blue: 0.24, alpha: 1.0)
                : UIColor(red: 0.12, green: 0.72, blue: 0.30, alpha: 1.0)

            let colorSpace = CGColorSpaceCreateDeviceRGB()
            if let gradient = CGGradient(
                colorsSpace: colorSpace,
                colors: [topColor.cgColor, bottomColor.cgColor] as CFArray,
                locations: [0.0, 1.0]
            ) {
                ctx.cgContext.drawLinearGradient(
                    gradient,
                    start: CGPoint(x: 80, y: 0),
                    end: CGPoint(x: 80, y: 160),
                    options: []
                )
            } else {
                bottomColor.setFill()
                bgPath.fill()
            }

            let symbolName = isOtp ? "lock.shield.fill" : "message.fill"
            let cfg = UIImage.SymbolConfiguration(pointSize: 78, weight: .bold)
            if let symbol = UIImage(systemName: symbolName, withConfiguration: cfg)?.withTintColor(.white, renderingMode: .alwaysOriginal) {
                let sSize = symbol.size
                let origin = CGPoint(x: (size.width - sSize.width) / 2.0, y: (size.height - sSize.height) / 2.0)
                symbol.draw(in: CGRect(origin: origin, size: sSize))
            }
        }
        return image.pngData()
    }

    private func makeSmsAttachment(isOtp: Bool) -> UNNotificationAttachment? {
        guard let master = isOtp ? otpIconMasterUrl : smsIconMasterUrl else { return nil }
        let tempUrl = FileManager.default.temporaryDirectory
            .appendingPathComponent("trrn-att-\(UUID().uuidString).png")
        do {
            try FileManager.default.copyItem(at: master, to: tempUrl)
            return try UNNotificationAttachment(
                identifier: isOtp ? "otp-icon" : "sms-icon",
                url: tempUrl,
                options: [UNNotificationAttachmentOptionsThumbnailHiddenKey: false]
            )
        } catch {
            try? FileManager.default.removeItem(at: tempUrl)
            return nil
        }
    }

    // MARK: - Playback, Vibrations & Preview

    private func ensureHapticEngine() -> CHHapticEngine? {
        guard CHHapticEngine.capabilitiesForHardware().supportsHaptics else { return nil }
        if hapticEngine == nil {
            hapticEngine = try? CHHapticEngine()
            hapticEngine?.playsHapticsOnly = true
            hapticEngine?.isAutoShutdownEnabled = false
        }
        try? hapticEngine?.start()
        return hapticEngine
    }

    private func playStrongHapticBurst(durationSec: Double = 0.72) {
        if let engine = ensureHapticEngine() {
            let events: [CHHapticEvent] = [
                CHHapticEvent(
                    eventType: .hapticContinuous,
                    parameters: [
                        CHHapticEventParameter(parameterID: .hapticIntensity, value: 1.0),
                        CHHapticEventParameter(parameterID: .hapticSharpness, value: 0.85)
                    ],
                    relativeTime: 0.0,
                    duration: durationSec
                ),
                CHHapticEvent(
                    eventType: .hapticTransient,
                    parameters: [
                        CHHapticEventParameter(parameterID: .hapticIntensity, value: 1.0),
                        CHHapticEventParameter(parameterID: .hapticSharpness, value: 1.0)
                    ],
                    relativeTime: 0.0
                ),
                CHHapticEvent(
                    eventType: .hapticTransient,
                    parameters: [
                        CHHapticEventParameter(parameterID: .hapticIntensity, value: 1.0),
                        CHHapticEventParameter(parameterID: .hapticSharpness, value: 0.95)
                    ],
                    relativeTime: min(0.32, durationSec * 0.45)
                )
            ]
            if let pattern = try? CHHapticPattern(events: events, parameters: []),
               let player = try? engine.makePlayer(with: pattern) {
                try? player.start(atTime: CHHapticTimeImmediate)
            }
        }
        // Always layer the strong classic motor vibration as well so it works everywhere (including CallKit/background)
        AudioServicesPlaySystemSound(kSystemSoundID_Vibrate)
    }

    private func fireVibrationBeat(pattern: IncomingVibratePattern) {
        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            switch pattern {
            case .longCall:
                // Punchy continuous phone-ring rumble + triple full-power motor pulse
                self.playStrongHapticBurst(durationSec: 0.92)
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.34) {
                    guard self.vibrateTimer != nil else { return }
                    AudioServicesPlaySystemSound(kSystemSoundID_Vibrate)
                }
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.68) {
                    guard self.vibrateTimer != nil else { return }
                    AudioServicesPlaySystemSound(kSystemSoundID_Vibrate)
                }
            case .classic:
                self.playStrongHapticBurst(durationSec: 0.6)
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.36) {
                    guard self.vibrateTimer != nil else { return }
                    AudioServicesPlaySystemSound(kSystemSoundID_Vibrate)
                }
            case .heartbeat:
                self.playStrongHapticBurst(durationSec: 0.45)
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.28) {
                    guard self.vibrateTimer != nil else { return }
                    self.playStrongHapticBurst(durationSec: 0.35)
                }
            case .rapid:
                self.playStrongHapticBurst(durationSec: 0.28)
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.26) {
                    guard self.vibrateTimer != nil else { return }
                    self.playStrongHapticBurst(durationSec: 0.28)
                }
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.52) {
                    guard self.vibrateTimer != nil else { return }
                    AudioServicesPlaySystemSound(kSystemSoundID_Vibrate)
                }
            case .gentle:
                self.playStrongHapticBurst(durationSec: 0.35)
            }
        }
    }

    private func scheduleVibration(pattern: IncomingVibratePattern) {
        vibrateTimer?.invalidate()
        let timer = Timer(timeInterval: pattern.intervalSec, repeats: true) { [weak self] _ in
            self?.fireVibrationBeat(pattern: pattern)
        }
        // .common mode keeps vibrating smoothly even while scrolling, dragging banners, or minimizing
        RunLoop.main.add(timer, forMode: .common)
        vibrateTimer = timer
        fireVibrationBeat(pattern: pattern)
    }

    func startIncomingVibrateOnly(pattern: IncomingVibratePattern) {
        vibrateTimer?.invalidate()
        scheduleVibration(pattern: pattern)
    }

    private func installInterruptionObserverIfNeeded() {
        guard !interruptionObserverInstalled else { return }
        interruptionObserverInstalled = true
        NotificationCenter.default.addObserver(
            forName: AVAudioSession.interruptionNotification,
            object: nil,
            queue: .main
        ) { [weak self] note in
            guard let self, self.isRinging,
                  let info = note.userInfo,
                  let raw = info[AVAudioSessionInterruptionTypeKey] as? UInt,
                  let type = AVAudioSession.InterruptionType(rawValue: raw),
                  type == .ended else {
                return
            }
            let session = AVAudioSession.sharedInstance()
            try? session.setCategory(.playback, mode: .default, options: [.duckOthers])
            try? session.setActive(true)
            if self.ringPlayer?.isPlaying != true {
                self.ringPlayer?.play()
            }
        }
    }

    func startRingtone(
        vibrate: Bool = true,
        ringtonePreset: RingtonePreset = .systemDefault,
        customFileName: String? = nil,
        vibratePattern: IncomingVibratePattern = .longCall
    ) {
        stopRingtone()
        isRinging = true
        installInterruptionObserverIfNeeded()

        let session = AVAudioSession.sharedInstance()
        try? session.setCategory(.playback, mode: .default, options: [.duckOthers])
        try? session.setActive(true)

        if ringtonePreset == .systemDefault {
            // Loop a loud dual-tone ringtone on AVAudioSession.playback so it keeps ringing even when banner is minimized
            let wav = Self.generateClassicRingtoneWav(durationSec: 4.0)
            if let player = try? AVAudioPlayer(data: wav, fileTypeHint: AVFileType.wav.rawValue) {
                player.numberOfLoops = -1
                player.volume = 1.0
                player.prepareToPlay()
                player.play()
                ringPlayer = player
            }
            AudioServicesPlayAlertSound(1005)
            let timer = Timer(timeInterval: 3.0, repeats: true) { [weak self] _ in
                guard let self, self.isRinging else { return }
                AudioServicesPlayAlertSound(1005)
            }
            RunLoop.main.add(timer, forMode: .common)
            systemRingTimer = timer
        } else {
            let chosenName = soundFileNameForCallKit(preset: ringtonePreset, customFileName: customFileName) ?? "trrn_ring.wav"
            if let url = soundUrl(for: chosenName), FileManager.default.fileExists(atPath: url.path),
               let player = try? AVAudioPlayer(contentsOf: url) {
                player.numberOfLoops = -1
                player.volume = 1.0
                player.prepareToPlay()
                player.play()
                ringPlayer = player
            } else {
                let wav = Self.generateClassicRingtoneWav(durationSec: 4.0)
                if let player = try? AVAudioPlayer(data: wav, fileTypeHint: AVFileType.wav.rawValue) {
                    player.numberOfLoops = -1
                    player.volume = 1.0
                    player.prepareToPlay()
                    player.play()
                    ringPlayer = player
                }
            }
        }

        if vibrate {
            scheduleVibration(pattern: vibratePattern)
        }
        startVolumeSilenceObserver(session: session)
    }

    private func startVolumeSilenceObserver(session: AVAudioSession) {
        volumeObservation?.invalidate()
        initialRingVolume = session.outputVolume
        volumeObservation = session.observe(\.outputVolume, options: [.new]) { [weak self] _, change in
            guard let self, let newVol = change.newValue else { return }
            if abs(newVol - self.initialRingVolume) > 0.001 {
                DispatchQueue.main.async {
                    self.stopRingtone()
                    self.onVolumeSilence?()
                }
            }
        }
    }

    func previewRingtone(
        preset: RingtonePreset,
        customFileName: String?,
        onFinished: (() -> Void)? = nil
    ) {
        stopPreview()
        let session = AVAudioSession.sharedInstance()
        try? session.setCategory(.playback, mode: .default, options: [.mixWithOthers, .duckOthers])
        try? session.setActive(true)

        onPreviewFinished = onFinished
        if preset == .systemDefault {
            AudioServicesPlayAlertSound(1005)
            DispatchQueue.main.asyncAfter(deadline: .now() + 2.0) { [weak self] in
                self?.onPreviewFinished?()
                self?.onPreviewFinished = nil
                BackgroundKeepAlive.shared.ensureRunningIfEnabled()
            }
            return
        }
        let targetName = soundFileNameForCallKit(preset: preset, customFileName: customFileName) ?? "trrn_ring.wav"
        if let url = soundUrl(for: targetName), FileManager.default.fileExists(atPath: url.path),
           let player = try? AVAudioPlayer(contentsOf: url) {
            player.delegate = self
            player.numberOfLoops = 0
            player.volume = 0.9
            player.prepareToPlay()
            player.play()
            previewPlayer = player
        } else {
            AudioServicesPlaySystemSound(1005)
            onPreviewFinished?()
            onPreviewFinished = nil
        }
    }

    func stopPreview() {
        previewPlayer?.stop()
        previewPlayer = nil
        onPreviewFinished?()
        onPreviewFinished = nil
        BackgroundKeepAlive.shared.ensureRunningIfEnabled()
    }

    func previewSmsTone(preset: SmsTonePreset) {
        guard preset != .silent else { return }
        stopPreview()
        let session = AVAudioSession.sharedInstance()
        try? session.setCategory(.playback, mode: .default, options: [.mixWithOthers, .duckOthers])
        try? session.setActive(true)

        if preset == .systemDefault {
            AudioServicesPlaySystemSound(1007)
            return
        }
        if let name = preset.soundFileName, let url = soundUrl(for: name),
           FileManager.default.fileExists(atPath: url.path),
           let player = try? AVAudioPlayer(contentsOf: url) {
            player.delegate = self
            player.numberOfLoops = 0
            player.volume = 0.9
            player.prepareToPlay()
            player.play()
            previewPlayer = player
        } else {
            AudioServicesPlaySystemSound(1007)
        }
    }

    func previewVibratePattern(_ pattern: IncomingVibratePattern) {
        fireVibrationBeat(pattern: pattern)
    }

    func stopRingtone() {
        isRinging = false
        volumeObservation?.invalidate()
        volumeObservation = nil
        ringPlayer?.stop()
        ringPlayer = nil
        systemRingTimer?.invalidate()
        systemRingTimer = nil
        vibrateTimer?.invalidate()
        vibrateTimer = nil
        stopPreview()
    }

    func audioPlayerDidFinishPlaying(_ player: AVAudioPlayer, successfully flag: Bool) {
        if player === previewPlayer {
            previewPlayer = nil
            DispatchQueue.main.async { [weak self] in
                self?.onPreviewFinished?()
                self?.onPreviewFinished = nil
                BackgroundKeepAlive.shared.ensureRunningIfEnabled()
            }
        }
    }

    // MARK: - Distinct Call & Message Notifications

    func notifyIncomingCall(
        caller: String,
        simLabel: String,
        ringtonePreset: RingtonePreset = .systemDefault,
        customFileName: String? = nil
    ) {
        let content = UNMutableNotificationContent()
        content.title = caller
        content.subtitle = "Incoming Call · \(simLabel)"
        content.body = "Tap Accept to answer or Decline to reject."
        if let name = soundFileNameForCallKit(preset: ringtonePreset, customFileName: customFileName) {
            content.sound = UNNotificationSound(named: UNNotificationSoundName(name))
        } else if #available(iOS 15.2, *) {
            content.sound = .defaultRingtone
        } else {
            content.sound = .default
        }
        content.categoryIdentifier = Self.incomingCallCategory
        content.interruptionLevel = .timeSensitive
        content.userInfo = ["route": "call"]

        let req = UNNotificationRequest(identifier: "incoming-call-active", content: content, trigger: nil)
        let center = UNUserNotificationCenter.current()
        center.add(req)

        // Schedule repeating reminders while ringing so even if the banner is minimized/swiped,
        // the iPhone keeps ringing and buzzing until the call is answered, declined, or ended.
        for idx in 1...4 {
            let trigger = UNTimeIntervalNotificationTrigger(timeInterval: Double(idx) * 5.5, repeats: false)
            let reminder = UNNotificationRequest(identifier: "incoming-call-active-\(idx)", content: content, trigger: trigger)
            center.add(reminder)
        }
    }

    func clearIncomingCallNotification() {
        let ids = ["incoming-call-active", "incoming-call-active-1", "incoming-call-active-2", "incoming-call-active-3", "incoming-call-active-4"]
        let center = UNUserNotificationCenter.current()
        center.removeDeliveredNotifications(withIdentifiers: ids)
        center.removePendingNotificationRequests(withIdentifiers: ids)
    }

    func notifyMissedCall(caller: String, simLabel: String, badgeCount: Int = 0) {
        let content = UNMutableNotificationContent()
        content.title = caller
        content.subtitle = "Missed Call · \(simLabel)"
        content.body = "Tap to view in Recents or call back."
        content.sound = .default
        content.threadIdentifier = "missed-calls"
        content.userInfo = ["route": "recents"]
        if badgeCount > 0 {
            content.badge = NSNumber(value: badgeCount)
        }

        let req = UNNotificationRequest(identifier: "missed-\(UUID().uuidString)", content: content, trigger: nil)
        UNUserNotificationCenter.current().add(req)
    }

    func notifySms(
        senderDisplay: String,
        senderAddress: String,
        body: String,
        simSlot: Int,
        badgeCount: Int = 0,
        otp: DetectedOtp? = nil,
        smsTonePreset: SmsTonePreset = .glass
    ) {
        let content = UNMutableNotificationContent()
        if let otp {
            content.title = "\(otp.brand) Code: \(otp.code)"
            content.subtitle = otp.copiedAutomatically ? "Copied to clipboard · SIM \(simSlot + 1)" : "Verification Code · SIM \(simSlot + 1)"
            content.categoryIdentifier = Self.otpMessageCategory
        } else {
            content.title = senderDisplay
            content.subtitle = "Text Message · SIM \(simSlot + 1)"
            content.categoryIdentifier = Self.smsMessageCategory
        }
        content.body = body
        content.sound = smsNotificationSound(for: smsTonePreset)
        if let attachment = makeSmsAttachment(isOtp: otp != nil) {
            content.attachments = [attachment]
        }
        content.threadIdentifier = "sms-\(senderAddress)"
        content.interruptionLevel = .timeSensitive
        var info: [String: Any] = [
            "route": "messages",
            "address": senderAddress,
            "simSlot": simSlot
        ]
        if let otp {
            info["otpCode"] = otp.code
        }
        content.userInfo = info
        if badgeCount > 0 {
            content.badge = NSNumber(value: badgeCount)
        }

        let req = UNNotificationRequest(identifier: "sms-\(UUID().uuidString)", content: content, trigger: nil)
        UNUserNotificationCenter.current().add(req)
    }

    func notifySmsFailed(recipient: String) {
        let content = UNMutableNotificationContent()
        content.title = "Message Not Sent"
        content.subtitle = "Text Message Error"
        content.body = "Tap to retry sending to \(recipient)."
        content.sound = .default
        content.userInfo = ["route": "messages"]

        let req = UNNotificationRequest(identifier: "sms-fail-\(UUID().uuidString)", content: content, trigger: nil)
        UNUserNotificationCenter.current().add(req)
    }

    func notifyUssd(code: String, text: String) {
        let content = UNMutableNotificationContent()
        content.title = "Carrier Response"
        content.subtitle = "USSD \(code)"
        content.body = text
        content.sound = .default

        let req = UNNotificationRequest(identifier: "ussd-\(UUID().uuidString)", content: content, trigger: nil)
        UNUserNotificationCenter.current().add(req)
    }

    func notifyMissedSmsSummary(
        count: Int,
        latestSender: String,
        badgeCount: Int,
        smsTonePreset: SmsTonePreset = .glass
    ) {
        let content = UNMutableNotificationContent()
        content.title = "\(count) Unread Messages"
        content.body = "Latest from \(latestSender) and more arrived while disconnected."
        content.sound = smsNotificationSound(for: smsTonePreset)
        content.badge = NSNumber(value: max(1, badgeCount))
        content.threadIdentifier = "messages-summary"
        content.interruptionLevel = .timeSensitive
        content.userInfo = ["route": "messages"]

        let req = UNNotificationRequest(identifier: "sms-missed-summary", content: content, trigger: nil)
        UNUserNotificationCenter.current().add(req)
    }

    // Show banners even when app is open
    func userNotificationCenter(
        _ center: UNUserNotificationCenter,
        willPresent notification: UNNotification,
        withCompletionHandler completionHandler: @escaping (UNNotificationPresentationOptions) -> Void
    ) {
        completionHandler([.banner, .list, .sound, .badge])
    }

    func userNotificationCenter(
        _ center: UNUserNotificationCenter,
        didReceive response: UNNotificationResponse,
        withCompletionHandler completionHandler: @escaping () -> Void
    ) {
        let info = response.notification.request.content.userInfo
        switch response.actionIdentifier {
        case Self.actionAnswer:
            onAnswerFromNotification?()
        case Self.actionDecline:
            onDeclineFromNotification?()
        case Self.actionCopyOtp:
            if let code = info["otpCode"] as? String, !code.isEmpty {
                DispatchQueue.main.async {
                    UIPasteboard.general.string = code
                }
            }
        case Self.actionReplySms:
            if let textResp = response as? UNTextInputNotificationResponse {
                let text = textResp.userText.trimmingCharacters(in: .whitespacesAndNewlines)
                let address = (info["address"] as? String) ?? ""
                let slot = (info["simSlot"] as? Int) ?? 0
                if !address.isEmpty && !text.isEmpty {
                    onReplySms?(address, text, slot)
                }
            }
        default:
            if let route = info["route"] as? String {
                if route == "messages" {
                    let addr = info["address"] as? String
                    onOpenMessages?(addr)
                } else if route == "recents" {
                    onOpenRecents?()
                }
            }
        }
        completionHandler()
    }
}
