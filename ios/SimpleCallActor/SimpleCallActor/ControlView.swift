import SwiftUI
import UIKit
import UniformTypeIdentifiers

struct IosControlView: View {
    @ObservedObject var client: ActorClient

    @State private var confirmWifiOff = false
    @State private var confirmAirplaneOn = false
    @State private var syncNote: String? = nil
    @State private var showMirrorPrecautions = false
    @State private var showScreenMirror = false
    @State private var showApkImporter = false

    private var apkPickerContentTypes: [UTType] {
        var types: [UTType] = [.zip, .data]
        if let apkType = UTType(filenameExtension: "apk") {
            types.insert(apkType, at: 0)
        }
        return types
    }

    private let accentGreen = Color(red: 0.20, green: 0.78, blue: 0.35)

    private var dev: RemoteDeviceState {
        client.remoteDeviceState
    }

    private var isConnected: Bool {
        client.connectionState == .connected && client.isSocketAlive
    }

    var body: some View {
        NavigationStack {
            Form {
                // Live Android Status Header
                Section("Android Phone Status") {
                    HStack(spacing: 12) {
                        Circle()
                            .fill(isConnected ? accentGreen : Color.orange)
                            .frame(width: 10, height: 10)
                        VStack(alignment: .leading, spacing: 2) {
                            Text(client.peerDeviceName)
                                .font(.subheadline.weight(.semibold))
                            Text(isConnected ? "Connected · Ready for remote control" : "Disconnected — reconnect to control")
                                .font(.caption)
                                .foregroundColor(.secondary)
                        }
                        Spacer()
                        if dev.batteryPercent >= 0 {
                            HStack(spacing: 4) {
                                Image(systemName: dev.batteryCharging ? "battery.100.bolt" : batteryIcon(for: dev.batteryPercent))
                                    .foregroundColor(dev.batteryPercent <= 20 && !dev.batteryCharging ? .red : accentGreen)
                                Text("\(dev.batteryPercent)%")
                                    .font(.caption.monospacedDigit().weight(.semibold))
                            }
                        }
                    }

                    if let msg = dev.lastStatusMessage, !msg.isEmpty {
                        Text(msg)
                            .font(.caption)
                            .foregroundColor(accentGreen)
                    }
                }

                // Network & SIM Data Controls
                Section(header: Text("Data, Hotspot & Radios"), footer: Text("Requires root on your Android phone. Turning off Wi-Fi or enabling Airplane mode may disconnect both phones if you are connected over Wi-Fi.")) {
                    Toggle(isOn: Binding(
                        get: { dev.mobileDataEnabled },
                        set: { next in
                            CallHaptics.controlTap()
                            client.sendDeviceControl(action: "mobile_data", value: next ? "true" : "false")
                        }
                    )) {
                        Label("Mobile Data", systemImage: "antenna.radiowaves.left.and.right")
                    }
                    .tint(accentGreen)
                    .disabled(!isConnected || client.deviceControlBusy)

                    // Default Data SIM Picker (SIM 1 / SIM 2)
                    VStack(alignment: .leading, spacing: 8) {
                        Label("Data SIM", systemImage: "simcard.2.fill")
                            .font(.subheadline)
                        Picker("Data SIM", selection: Binding(
                            get: { dev.dataSimSlot },
                            set: { slot in
                                guard slot != dev.dataSimSlot else { return }
                                CallHaptics.controlTap()
                                client.sendDeviceControl(action: "data_sim", value: "\(slot)")
                            }
                        )) {
                            ForEach(0..<2, id: \.self) { slot in
                                let label = client.simSlots.first(where: { $0.slotIndex == slot })?.carrier
                                let clean = (label?.isEmpty == false && label != "No SIM") ? "SIM \(slot + 1) · \(label!)" : "SIM \(slot + 1)"
                                Text(clean).tag(slot)
                            }
                        }
                        .pickerStyle(.segmented)
                        .disabled(!isConnected || client.deviceControlBusy)
                    }
                    .padding(.vertical, 2)

                    Toggle(isOn: Binding(
                        get: { dev.hotspotEnabled },
                        set: { next in
                            CallHaptics.controlTap()
                            client.sendDeviceControl(action: "hotspot", value: next ? "true" : "false")
                        }
                    )) {
                        Label("Hotspot", systemImage: "personalhotspot")
                    }
                    .tint(accentGreen)
                    .disabled(!isConnected || client.deviceControlBusy)

                    Toggle(isOn: Binding(
                        get: { dev.wifiEnabled },
                        set: { next in
                            CallHaptics.controlTap()
                            if !next {
                                confirmWifiOff = true
                            } else {
                                client.sendDeviceControl(action: "wifi", value: "true")
                            }
                        }
                    )) {
                        Label("Wi-Fi", systemImage: "wifi")
                    }
                    .tint(accentGreen)
                    .disabled(!isConnected || client.deviceControlBusy)

                    Toggle(isOn: Binding(
                        get: { dev.bluetoothEnabled },
                        set: { next in
                            CallHaptics.controlTap()
                            client.sendDeviceControl(action: "bluetooth", value: next ? "true" : "false")
                        }
                    )) {
                        Label("Bluetooth", systemImage: "dot.radiowaves.left.and.right")
                    }
                    .tint(accentGreen)
                    .disabled(!isConnected || client.deviceControlBusy)

                    Toggle(isOn: Binding(
                        get: { dev.airplaneModeEnabled },
                        set: { next in
                            CallHaptics.controlTap()
                            if next {
                                confirmAirplaneOn = true
                            } else {
                                client.sendDeviceControl(action: "airplane_mode", value: "false")
                            }
                        }
                    )) {
                        Label("Airplane Mode", systemImage: "airplane")
                    }
                    .tint(.orange)
                    .disabled(!isConnected || client.deviceControlBusy)
                }

                // Hardware & Sound Controls
                Section("Quick Actions") {
                    Toggle(isOn: Binding(
                        get: { dev.flashlightEnabled },
                        set: { next in
                            CallHaptics.controlTap()
                            client.sendDeviceControl(action: "flashlight", value: next ? "true" : "false")
                        }
                    )) {
                        Label("Flashlight", systemImage: dev.flashlightEnabled ? "flashlight.on.fill" : "flashlight.off.fill")
                    }
                    .tint(.yellow)
                    .disabled(!isConnected)

                    VStack(alignment: .leading, spacing: 8) {
                        Label("Android Ringer Mode", systemImage: ringerIcon(for: dev.ringerMode))
                            .font(.subheadline)
                        Picker("Ringer", selection: Binding(
                            get: { dev.ringerMode },
                            set: { mode in
                                guard mode != dev.ringerMode else { return }
                                CallHaptics.controlTap()
                                client.sendDeviceControl(action: "ringer_mode", value: mode)
                            }
                        )) {
                            Text("Ring").tag("normal")
                            Text("Vibrate").tag("vibrate")
                            Text("Silent").tag("silent")
                        }
                        .pickerStyle(.segmented)
                        .disabled(!isConnected)
                    }
                    .padding(.vertical, 2)

                    Button {
                        CallHaptics.controlTap()
                        client.sendDeviceControl(action: "find_phone")
                    } label: {
                        Label("Find My Android (Ring & Vibrate)", systemImage: "bell.and.waves.left.and.right.fill")
                    }
                    .disabled(!isConnected)

                    HStack(spacing: 12) {
                        Button {
                            CallHaptics.controlTap()
                            client.sendDeviceControl(action: "screen_wake")
                        } label: {
                            Label("Wake Screen", systemImage: "sun.max.fill")
                                .frame(maxWidth: .infinity)
                        }
                        .buttonStyle(.bordered)
                        .disabled(!isConnected)

                        Button {
                            CallHaptics.controlTap()
                            client.sendDeviceControl(action: "screen_lock")
                        } label: {
                            Label("Lock Screen", systemImage: "lock.fill")
                                .frame(maxWidth: .infinity)
                        }
                        .buttonStyle(.bordered)
                        .disabled(!isConnected)
                    }
                    .padding(.vertical, 2)
                }

                // Sync Section
                Section(header: Text("Sync"), footer: Text("Refresh all messages, contacts, call history, and Android control status from your paired phone.")) {
                    Button {
                        CallHaptics.controlTap()
                        client.syncAllNow()
                        syncNote = "Sync requested at \(formattedNow())"
                    } label: {
                        HStack {
                            Spacer()
                            Label("Sync Everything Now", systemImage: "arrow.triangle.2.circlepath")
                                .font(.subheadline.weight(.semibold))
                            Spacer()
                        }
                    }
                    .buttonStyle(.borderedProminent)
                    .tint(accentGreen)
                    .disabled(!isConnected)

                    Button {
                        CallHaptics.controlTap()
                        client.syncMessages()
                        syncNote = "Synced messages at \(formattedNow())"
                    } label: {
                        Label("Sync Messages", systemImage: "message.fill")
                    }
                    .disabled(!isConnected)

                    Button {
                        CallHaptics.controlTap()
                        client.importFromActualPhone()
                        syncNote = "Requested contacts update at \(formattedNow())"
                    } label: {
                        Label("Sync Contacts", systemImage: "person.crop.circle.fill")
                    }
                    .disabled(!isConnected)

                    Button {
                        CallHaptics.controlTap()
                        client.syncCallLog()
                        syncNote = "Synced call log at \(formattedNow())"
                    } label: {
                        Label("Sync Call Log", systemImage: "clock.fill")
                    }
                    .disabled(!isConnected)

                    Button {
                        CallHaptics.controlTap()
                        client.requestDeviceState()
                        syncNote = "Refreshed Android status at \(formattedNow())"
                    } label: {
                        Label("Refresh Device Status", systemImage: "arrow.clockwise")
                    }
                    .disabled(!isConnected)

                    if let syncNote {
                        Text(syncNote)
                            .font(.caption)
                            .foregroundColor(.secondary)
                    }
                }

                // Remote Android APK Self-Updater (.apk or GitHub Actions .zip)
                Section(
                    header: Text("Update Android App (APK)"),
                    footer: Text("Pick a new Phone .apk or downloaded GitHub Actions .zip file from iPhone Files. Only verified updates for this Phone app are accepted and installed silently via root.")
                ) {
                    if !client.peerAppVersionName.isEmpty {
                        LabeledContent(
                            "Current Android Version",
                            value: "v\(client.peerAppVersionName) (Build \(client.peerAppVersionCode))"
                        )
                    }

                    Button {
                        CallHaptics.controlTap()
                        showApkImporter = true
                    } label: {
                        HStack {
                            Spacer()
                            Label(
                                client.apkUploadInProgress ? "Uploading Update..." : "Select Updated APK / Zip",
                                systemImage: "arrow.down.app.fill"
                            )
                            .font(.subheadline.weight(.semibold))
                            Spacer()
                        }
                    }
                    .buttonStyle(.borderedProminent)
                    .tint(accentGreen)
                    .disabled(!isConnected || client.apkUploadInProgress)
                    .fileImporter(
                        isPresented: $showApkImporter,
                        allowedContentTypes: apkPickerContentTypes,
                        allowsMultipleSelection: false
                    ) { result in
                        switch result {
                        case .success(let urls):
                            if let first = urls.first {
                                client.uploadAndroidApkUpdate(from: first)
                            }
                        case .failure(let error):
                            client.apkUpdateError = true
                            client.apkUpdateStatus = "Could not open file: \(error.localizedDescription)"
                        }
                    }

                    if client.apkUploadInProgress {
                        VStack(alignment: .leading, spacing: 6) {
                            ProgressView(value: client.apkUploadProgress, total: 1.0)
                                .tint(accentGreen)
                            Text("\(Int(client.apkUploadProgress * 100))% uploaded")
                                .font(.caption2.monospacedDigit())
                                .foregroundColor(.secondary)
                        }
                        .padding(.vertical, 2)
                    }

                    if let status = client.apkUpdateStatus, !status.isEmpty {
                        Text(status)
                            .font(.caption)
                            .foregroundColor(client.apkUpdateError ? .red : accentGreen)
                    }
                }
                .alert(
                    "Install Android App Update?",
                    isPresented: Binding(
                        get: { client.stagedApkUpdate != nil },
                        set: { shown in
                            if !shown && client.stagedApkUpdate != nil {
                                client.cancelStagedApk()
                            }
                        }
                    ),
                    presenting: client.stagedApkUpdate
                ) { _ in
                    Button("Cancel", role: .cancel) {
                        client.cancelStagedApk()
                    }
                    Button("Install Silently via Root") {
                        client.confirmInstallStagedApk()
                    }
                } message: { info in
                    let sizeMb = String(format: "%.1f MB", Double(info.sizeBytes) / (1024.0 * 1024.0))
                    let curLine = (info.currentVersionName != nil && info.currentVersionCode != nil)
                        ? "\nCurrent: v\(info.currentVersionName!) (Build \(info.currentVersionCode!))"
                        : ""
                    Text("Package: \(info.packageName)\nNew: v\(info.versionName) (Build \(info.versionCode))\(curLine)\nSize: \(sizeMb)\n\nAndroid will install silently and reconnect automatically in a few seconds.")
                }

                // Screen Mirror & Remote Control (last section, with precautions)
                Section(
                    header: Text("Screen Mirror & Control"),
                    footer: Text("Precautions: Streams Android live over your local Wi-Fi/Hotspot. Chats, OTPs, and banking apps appear on this iPhone; remote touches directly operate your Android device and continuous streaming uses extra battery.")
                ) {
                    VStack(alignment: .leading, spacing: 8) {
                        Label("Precautions Before Starting", systemImage: "exclamationmark.shield.fill")
                            .font(.subheadline.weight(.semibold))
                            .foregroundColor(.orange)
                        Text("• Keep both phones on a private Wi-Fi/Hotspot.\n• Use Touch Lock inside the viewer to prevent accidental taps.\n• Stop mirroring when done to save Android battery.")
                            .font(.caption)
                            .foregroundColor(.secondary)
                    }
                    .padding(.vertical, 4)

                    Button {
                        CallHaptics.controlTap()
                        showMirrorPrecautions = true
                    } label: {
                        HStack {
                            Spacer()
                            Label("Live Screen Mirror & Control", systemImage: "rectangle.inset.filled.and.person.filled")
                                .font(.subheadline.weight(.semibold))
                            Spacer()
                        }
                    }
                    .buttonStyle(.borderedProminent)
                    .tint(accentGreen)
                    .disabled(!isConnected)
                }
                .alert("Screen Mirror Precautions", isPresented: $showMirrorPrecautions) {
                    Button("Cancel", role: .cancel) {}
                    Button("I Understand — Start Mirror") {
                        client.startScreenMirror(quality: client.mirrorQuality)
                        showScreenMirror = true
                    }
                } message: {
                    Text("1. Everything on your Android screen (chats, OTPs, banking apps) will be visible on this iPhone.\n2. Every tap or swipe directly controls your Android phone—you can pause touches anytime with Touch Lock.\n3. Live streaming uses extra Android battery; tap Stop when finished.")
                }
            }
            .navigationTitle("Control")
            .onAppear {
                client.requestDeviceState()
            }
            .refreshable {
                client.requestDeviceState()
            }
            .alert("Turn Off Android Wi-Fi?", isPresented: $confirmWifiOff) {
                Button("Cancel", role: .cancel) {}
                Button("Turn Off", role: .destructive) {
                    client.sendDeviceControl(action: "wifi", value: "false")
                }
            } message: {
                Text("If both phones are connected over Wi-Fi, turning it off may disconnect this app until you reconnect via Hotspot or Wi-Fi.")
            }
            .alert("Enable Airplane Mode?", isPresented: $confirmAirplaneOn) {
                Button("Cancel", role: .cancel) {}
                Button("Enable", role: .destructive) {
                    client.sendDeviceControl(action: "airplane_mode", value: "true")
                }
            } message: {
                Text("This turns off cellular, Wi-Fi, and Hotspot on your Android phone and will disconnect this app.")
            }
            .fullScreenCover(isPresented: $showScreenMirror) {
                IosScreenMirrorSheet(client: client, isPresented: $showScreenMirror)
            }
        }
    }

    private func batteryIcon(for percent: Int) -> String {
        switch percent {
        case 0...15: return "battery.0"
        case 16...35: return "battery.25"
        case 36...65: return "battery.50"
        case 66...89: return "battery.75"
        default: return "battery.100"
        }
    }

    private func ringerIcon(for mode: String) -> String {
        switch mode {
        case "silent": return "bell.slash.fill"
        case "vibrate": return "iphone.radiowaves.left.and.right"
        default: return "bell.fill"
        }
    }

    private func formattedNow() -> String {
        let f = DateFormatter()
        f.timeStyle = .short
        return f.string(from: Date())
    }
}

struct IosScreenMirrorSheet: View {
    @ObservedObject var client: ActorClient
    @Binding var isPresented: Bool

    @State private var touchLocked = false
    @State private var showTextPrompt = false
    @State private var textToSend = ""
    @State private var dragStartNorm: CGPoint? = nil
    @State private var dragStartTime: Date? = nil
    @State private var touchIndicator: CGPoint? = nil
    @State private var indicatorHideTask: Task<Void, Never>? = nil

    private let accentGreen = Color(red: 0.20, green: 0.78, blue: 0.35)

    private var aspectRatio: CGFloat {
        let w = client.mirrorResolution.width
        let h = client.mirrorResolution.height
        guard w > 0, h > 0 else { return 1080.0 / 2400.0 }
        return w / h
    }

    var body: some View {
        VStack(spacing: 0) {
            // Top Control HUD
            HStack(spacing: 10) {
                Button {
                    client.stopScreenMirror()
                    isPresented = false
                } label: {
                    Label("Stop", systemImage: "xmark.circle.fill")
                        .font(.subheadline.weight(.semibold))
                        .foregroundColor(.white)
                        .padding(.horizontal, 10)
                        .padding(.vertical, 6)
                        .background(Color.red.opacity(0.85))
                        .clipShape(Capsule())
                }

                VStack(alignment: .leading, spacing: 1) {
                    Text(client.peerDeviceName)
                        .font(.caption.weight(.semibold))
                        .foregroundColor(.white)
                        .lineLimit(1)
                    if client.mirrorFps > 0.2 {
                        Text("\(Int(client.mirrorResolution.width))×\(Int(client.mirrorResolution.height)) · \(String(format: "%.0f", client.mirrorFps)) fps")
                            .font(.caption2.monospacedDigit())
                            .foregroundColor(.white.opacity(0.72))
                    } else {
                        Text(client.mirrorStatusMessage ?? "Connecting live view...")
                            .font(.caption2)
                            .foregroundColor(.white.opacity(0.72))
                            .lineLimit(1)
                    }
                }

                Spacer()

                Menu {
                    Button {
                        client.setScreenMirrorQuality("smooth")
                    } label: {
                        Label("Smooth (High)", systemImage: client.mirrorQuality == "smooth" ? "checkmark" : "sparkles")
                    }
                    Button {
                        client.setScreenMirrorQuality("balanced")
                    } label: {
                        Label("Balanced", systemImage: client.mirrorQuality == "balanced" ? "checkmark" : "gauge.medium")
                    }
                    Button {
                        client.setScreenMirrorQuality("saver")
                    } label: {
                        Label("Battery Saver", systemImage: client.mirrorQuality == "saver" ? "checkmark" : "battery.100")
                    }
                } label: {
                    HStack(spacing: 4) {
                        Image(systemName: "slider.horizontal.3")
                        Text(qualityShortLabel)
                    }
                    .font(.caption.weight(.semibold))
                    .foregroundColor(.white)
                    .padding(.horizontal, 10)
                    .padding(.vertical, 6)
                    .background(Color.white.opacity(0.16))
                    .clipShape(Capsule())
                }

                Button {
                    CallHaptics.controlTap()
                    touchLocked.toggle()
                } label: {
                    Image(systemName: touchLocked ? "lock.fill" : "hand.tap.fill")
                        .font(.system(size: 14, weight: .semibold))
                        .foregroundColor(touchLocked ? .black : .white)
                        .padding(8)
                        .background(touchLocked ? Color.orange : accentGreen.opacity(0.85))
                        .clipShape(Circle())
                }
                .accessibilityLabel(touchLocked ? "Unlock remote touch" : "Lock remote touch")
            }
            .padding(.horizontal, 14)
            .padding(.vertical, 10)
            .background(Color.black.opacity(0.92))

            if touchLocked {
                HStack(spacing: 6) {
                    Image(systemName: "lock.fill")
                        .font(.caption2)
                    Text("Touch Locked (View Only) — tap the lock button to resume control")
                        .font(.caption2.weight(.medium))
                }
                .foregroundColor(.black)
                .frame(maxWidth: .infinity)
                .padding(.vertical, 5)
                .background(Color.orange)
            }

            // Live Android Screen Canvas
            GeometryReader { geo in
                let fit = fittedFrame(in: geo.size, aspect: aspectRatio)
                ZStack {
                    Color(white: 0.06)

                    if let frameImage = client.mirrorFrame {
                        ZStack(alignment: .topLeading) {
                            Image(uiImage: frameImage)
                                .resizable()
                                .interpolation(.medium)
                                .frame(width: fit.width, height: fit.height)
                                .cornerRadius(12)
                                .overlay(
                                    RoundedRectangle(cornerRadius: 12)
                                        .stroke(Color.white.opacity(0.14), lineWidth: 1)
                                )

                            if let pt = touchIndicator {
                                Circle()
                                    .fill(accentGreen.opacity(0.45))
                                    .overlay(Circle().stroke(Color.white, lineWidth: 2))
                                    .frame(width: 28, height: 28)
                                    .position(x: pt.x * fit.width, y: pt.y * fit.height)
                                    .allowsHitTesting(false)
                            }
                        }
                        .frame(width: fit.width, height: fit.height)
                        .contentShape(Rectangle())
                        .gesture(
                            DragGesture(minimumDistance: 0, coordinateSpace: .local)
                                .onChanged { value in
                                    guard !touchLocked else { return }
                                    let norm = CGPoint(
                                        x: max(0, min(1, value.location.x / max(1, fit.width))),
                                        y: max(0, min(1, value.location.y / max(1, fit.height)))
                                    )
                                    if dragStartNorm == nil {
                                        dragStartNorm = norm
                                        dragStartTime = Date()
                                    }
                                    touchIndicator = norm
                                }
                                .onEnded { value in
                                    guard !touchLocked else {
                                        dragStartNorm = nil
                                        dragStartTime = nil
                                        return
                                    }
                                    let startNorm = dragStartNorm ?? CGPoint(
                                        x: max(0, min(1, value.startLocation.x / max(1, fit.width))),
                                        y: max(0, min(1, value.startLocation.y / max(1, fit.height)))
                                    )
                                    let endNorm = CGPoint(
                                        x: max(0, min(1, value.location.x / max(1, fit.width))),
                                        y: max(0, min(1, value.location.y / max(1, fit.height)))
                                    )
                                    let dx = value.location.x - value.startLocation.x
                                    let dy = value.location.y - value.startLocation.y
                                    let dist = hypot(dx, dy)
                                    let elapsedMs = Int((Date().timeIntervalSince(dragStartTime ?? Date())) * 1000.0)

                                    dragStartNorm = nil
                                    dragStartTime = nil
                                    touchIndicator = endNorm
                                    scheduleIndicatorHide()

                                    CallHaptics.controlTap()
                                    if dist < 12 {
                                        if elapsedMs >= 450 {
                                            client.sendScreenTouch(action: "long_press", start: endNorm, durationMs: min(1200, elapsedMs))
                                        } else {
                                            client.sendScreenTouch(action: "tap", start: endNorm)
                                        }
                                    } else {
                                        let swipeDur = max(120, min(900, elapsedMs))
                                        client.sendScreenTouch(action: "swipe", start: startNorm, end: endNorm, durationMs: swipeDur)
                                    }
                                }
                        )
                    } else {
                        VStack(spacing: 12) {
                            ProgressView()
                                .tint(.white)
                                .scaleEffect(1.2)
                            Text(client.mirrorStatusMessage ?? "Starting Android screen mirror...")
                                .font(.subheadline)
                                .foregroundColor(.white.opacity(0.8))
                                .multilineTextAlignment(.center)
                                .padding(.horizontal, 28)
                        }
                    }
                }
                .frame(maxWidth: .infinity, maxHeight: .infinity)
            }

            // Android Hardware & Navigation Bar
            VStack(spacing: 8) {
                HStack(spacing: 8) {
                    mirrorNavButton("Back", icon: "chevron.backward") {
                        client.sendScreenKey("back")
                    }
                    mirrorNavButton("Home", icon: "circle") {
                        client.sendScreenKey("home")
                    }
                    mirrorNavButton("Recents", icon: "square.on.square") {
                        client.sendScreenKey("recents")
                    }
                    mirrorNavButton("Type", icon: "keyboard") {
                        textToSend = ""
                        showTextPrompt = true
                    }
                }

                HStack(spacing: 8) {
                    mirrorNavButton("Wake", icon: "sun.max") {
                        client.sendScreenKey("wake")
                    }
                    mirrorNavButton("Lock", icon: "lock") {
                        client.sendScreenKey("lock")
                    }
                    mirrorNavButton("Vol -", icon: "speaker.wave.1") {
                        client.sendScreenKey("vol_down")
                    }
                    mirrorNavButton("Vol +", icon: "speaker.wave.3") {
                        client.sendScreenKey("vol_up")
                    }
                }
            }
            .padding(.horizontal, 12)
            .padding(.vertical, 10)
            .background(Color.black.opacity(0.94))
        }
        .background(Color.black.ignoresSafeArea())
        .preferredColorScheme(.dark)
        .onDisappear {
            indicatorHideTask?.cancel()
            client.stopScreenMirror()
        }
        .alert("Type Text on Android", isPresented: $showTextPrompt) {
            TextField("Enter text to send", text: $textToSend)
                .autocorrectionDisabled(true)
            Button("Cancel", role: .cancel) {}
            Button("Send") {
                client.sendScreenText(textToSend)
            }
        } message: {
            Text("Tap an input field on the mirrored Android screen first, then send your text.")
        }
    }

    private var qualityShortLabel: String {
        switch client.mirrorQuality {
        case "smooth": return "Smooth"
        case "saver": return "Saver"
        default: return "Balanced"
        }
    }

    private func fittedFrame(in container: CGSize, aspect: CGFloat) -> CGSize {
        let padW = max(120, container.width - 16)
        let padH = max(160, container.height - 16)
        let containerAspect = padW / padH
        if containerAspect > aspect {
            let h = padH
            return CGSize(width: h * aspect, height: h)
        } else {
            let w = padW
            return CGSize(width: w, height: w / max(0.2, aspect))
        }
    }

    private func scheduleIndicatorHide() {
        indicatorHideTask?.cancel()
        indicatorHideTask = Task {
            try? await Task.sleep(nanoseconds: 280_000_000)
            guard !Task.isCancelled else { return }
            await MainActor.run {
                touchIndicator = nil
            }
        }
    }

    @ViewBuilder
    private func mirrorNavButton(_ title: String, icon: String, action: @escaping () -> Void) -> some View {
        Button {
            action()
        } label: {
            HStack(spacing: 4) {
                Image(systemName: icon)
                    .font(.caption.weight(.semibold))
                Text(title)
                    .font(.caption.weight(.semibold))
                    .lineLimit(1)
            }
            .foregroundColor(.white)
            .frame(maxWidth: .infinity)
            .padding(.vertical, 9)
            .background(Color.white.opacity(0.14))
            .cornerRadius(10)
        }
        .buttonStyle(.plain)
        .disabled(touchLocked && title == "Type")
    }
}
