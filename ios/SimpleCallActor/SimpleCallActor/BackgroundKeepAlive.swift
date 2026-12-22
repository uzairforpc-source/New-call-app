import Foundation
import AVFoundation

/// Optional low-power silent audio keep-alive so iOS keeps the local Wi-Fi/VPN WebSocket
/// reachable when the screen is locked (no PushKit server required).
/// Uses `.mixWithOthers` so it never pauses music, podcasts, or videos,
/// and pauses automatically whenever a real call or CallKit audio session is active.
final class BackgroundKeepAlive {
    static let shared = BackgroundKeepAlive()

    private var player: AVAudioPlayer?
    private var isEnabled = false
    private var isPausedForCall = false
    private var observerRegistered = false

    private init() {}

    func setEnabled(_ enabled: Bool) {
        isEnabled = enabled
        if enabled {
            registerInterruptionObserverIfNeeded()
            startIfAllowed()
        } else {
            stopPlayer()
        }
    }

    func pauseForCall() {
        isPausedForCall = true
        stopPlayer()
    }

    func resumeAfterCall() {
        isPausedForCall = false
        startIfAllowed()
    }

    func ensureRunningIfEnabled() {
        guard isEnabled, !isPausedForCall else { return }
        if player?.isPlaying != true {
            startIfAllowed()
        }
    }

    private func startIfAllowed() {
        guard isEnabled, !isPausedForCall else { return }
        if player?.isPlaying == true { return }

        do {
            let session = AVAudioSession.sharedInstance()
            try session.setCategory(.playback, mode: .default, options: [.mixWithOthers])
            try session.setActive(true)

            if player == nil {
                let wavData = Self.makeSilentWav(sampleRate: 8000, durationSeconds: 1)
                let created = try AVAudioPlayer(data: wavData)
                created.volume = 0.0
                created.numberOfLoops = -1
                created.prepareToPlay()
                player = created
            }
            if player?.play() != true {
                let wavData = Self.makeSilentWav(sampleRate: 8000, durationSeconds: 1)
                let recreated = try AVAudioPlayer(data: wavData)
                recreated.volume = 0.0
                recreated.numberOfLoops = -1
                recreated.prepareToPlay()
                player = recreated
                recreated.play()
            }
        } catch {
            // Leave silently unstarted if system denies audio session momentarily
        }
    }

    private func stopPlayer() {
        player?.stop()
    }

    private func registerInterruptionObserverIfNeeded() {
        guard !observerRegistered else { return }
        observerRegistered = true
        NotificationCenter.default.addObserver(
            self,
            selector: #selector(handleInterruption(_:)),
            name: AVAudioSession.interruptionNotification,
            object: nil
        )
    }

    @objc private func handleInterruption(_ notification: Notification) {
        guard let info = notification.userInfo,
              let rawType = info[AVAudioSessionInterruptionTypeKey] as? UInt,
              let type = AVAudioSession.InterruptionType(rawValue: rawType) else {
            return
        }
        if type == .ended {
            startIfAllowed()
        }
    }

    /// Generates a minimal 16-bit mono silent PCM WAV buffer in memory.
    private static func makeSilentWav(sampleRate: UInt32, durationSeconds: UInt32) -> Data {
        let numChannels: UInt16 = 1
        let bitsPerSample: UInt16 = 16
        let byteRate = sampleRate * UInt32(numChannels) * UInt32(bitsPerSample / 8)
        let blockAlign = numChannels * (bitsPerSample / 8)
        let dataSize = byteRate * durationSeconds
        let chunkSize = 36 + dataSize

        var data = Data(capacity: Int(44 + dataSize))
        data.append(contentsOf: [0x52, 0x49, 0x46, 0x46]) // "RIFF"
        data.appendLE(chunkSize)
        data.append(contentsOf: [0x57, 0x41, 0x56, 0x45]) // "WAVE"
        data.append(contentsOf: [0x66, 0x6D, 0x74, 0x20]) // "fmt "
        data.appendLE(UInt32(16)) // PCM chunk size
        data.appendLE(UInt16(1))  // PCM format
        data.appendLE(numChannels)
        data.appendLE(sampleRate)
        data.appendLE(byteRate)
        data.appendLE(blockAlign)
        data.appendLE(bitsPerSample)
        data.append(contentsOf: [0x64, 0x61, 0x74, 0x61]) // "data"
        data.appendLE(dataSize)
        data.append(Data(count: Int(dataSize)))
        return data
    }
}

private extension Data {
    mutating func appendLE<T: FixedWidthInteger>(_ value: T) {
        var little = value.littleEndian
        Swift.withUnsafeBytes(of: &little) { bytes in
            append(contentsOf: bytes)
        }
    }
}
