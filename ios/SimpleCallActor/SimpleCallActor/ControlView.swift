import SwiftUI
import UIKit
import UniformTypeIdentifiers

struct IosControlView: View {
    @ObservedObject var client: ActorClient

    @State private var confirmWifiOff = false
    @State private var confirmAirplaneOn = false
    @State private var syncNote: String? = nil
    @State private var showMirrorSetup = false
    @State private var selectedMirrorQuality = "smooth"
    @State private var showScreenMirror = false
    @State private var showApkImporter = false
    @State private var showChipReportExporter = false
    @State private var chipReportDoc = PlainTextDocument()
    @State private var chipReportFilename = "SimpleCall-Chip-Report.txt"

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
                            .foregroundColor(dev.lastStatusOk ? accentGreen : .orange)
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
                    .disabled(!isConnected)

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
                        .disabled(!isConnected)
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
                    .disabled(!isConnected)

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
                    .disabled(!isConnected)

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
                    .disabled(!isConnected)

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
                    .disabled(!isConnected)

                    Toggle(isOn: Binding(
                        get: { client.autoJoinHotspotEnabled },
                        set: { enabled in
                            CallHaptics.controlTap()
                            client.setAutoJoinHotspotEnabled(enabled)
                        }
                    )) {
                        VStack(alignment: .leading, spacing: 2) {
                            Label("Auto-Join Hotspot on Disconnect", systemImage: "wifi.exclamationmark")
                            if !client.androidHotspotSsid.isEmpty {
                                Text("Target: \(client.androidHotspotSsid)")
                                    .font(.caption2)
                                    .foregroundColor(.secondary)
                            } else {
                                Text("Connects to Android Hotspot when Wi-Fi drops")
                                    .font(.caption2)
                                    .foregroundColor(.secondary)
                            }
                        }
                    }
                    .tint(accentGreen)

                    if !isConnected && !client.androidHotspotSsid.isEmpty {
                        Button {
                            CallHaptics.controlTap()
                            client.attemptAutoJoinAndroidHotspot(reason: "manual tap", force: true)
                        } label: {
                            Label("Connect to \(client.androidHotspotSsid)", systemImage: "personalhotspot")
                        }
                    }
                }

                // Notification Panel & Home Screen Widgets
                Section(
                    header: Text("Notification Panel & Home Screen Widgets"),
                    footer: Text("Pin Mobile Data ON/OFF right inside your iPhone Lock Screen / Notification Center via Live Activity, add the Android Mobile Data toggle to iOS 18 Control Center (+ → Android Mobile Data), or add the All-in-One & Single Control widgets to your Home Screen.")
                ) {
                    Toggle(isOn: Binding(
                        get: { client.dataLiveActivityEnabled },
                        set: { enabled in
                            CallHaptics.controlTap()
                            client.setDataLiveActivity(enabled: enabled)
                        }
                    )) {
                        VStack(alignment: .leading, spacing: 2) {
                            Label("Notification Panel Data Toggle", systemImage: "platter.filled.top.and.arrow.up.iphone")
                            Text("Shows live Mobile Data ON/OFF, Wi-Fi & battery in Notification Center")
                                .font(.caption2)
                                .foregroundColor(.secondary)
                        }
                    }
                    .tint(accentGreen)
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

                // Dedicated Audio Chip Diagnostics & Files (.txt) Exporter
                Section(
                    header: Text("Audio Chip Diagnostics"),
                    footer: Text("Fetches a read-only report of Android's audio chip, SmartPA drivers, I2C devices, ASoc DAPM power widgets, full tinymix/amixer switches, vendor XML configs, and HAL state. Save the combined .txt report to iPhone Files to share for exact internal-speaker mute fixes.")
                ) {
                    if client.audioChipIdleSnapshot != nil || client.audioChipInCallSnapshot != nil {
                        HStack(spacing: 10) {
                            if let idle = client.audioChipIdleSnapshot {
                                Label(
                                    "Idle ✓ (\(formattedByteSize(idle.totalBytes)))",
                                    systemImage: "checkmark.circle.fill"
                                )
                                .font(.caption.weight(.semibold))
                                .foregroundColor(accentGreen)
                            }
                            if let live = client.audioChipInCallSnapshot {
                                Label(
                                    "In-Call ✓ (\(formattedByteSize(live.totalBytes)))",
                                    systemImage: "phone.fill.connection"
                                )
                                .font(.caption.weight(.semibold))
                                .foregroundColor(accentGreen)
                            }
                        }
                        .padding(.vertical, 2)
                    }

                    if client.audioChipPromptDuringCall && client.audioChipInCallSnapshot == nil {
                        VStack(alignment: .leading, spacing: 6) {
                            Label("Capture Active Call Routing Too", systemImage: "waveform.path.ecg")
                                .font(.subheadline.weight(.semibold))
                                .foregroundColor(.orange)
                            Text("Android was idle during Part 1. Make or answer a brief test call, then tap below so speaker/SmartPA switches that turn ON during a call are automatically diffed.")
                                .font(.caption)
                                .foregroundColor(.secondary)
                        }
                        .padding(.vertical, 2)
                    }

                    Button {
                        CallHaptics.controlTap()
                        client.requestAudioChipDiagnostics(captureTag: "auto")
                    } label: {
                        HStack {
                            Spacer()
                            Label(
                                client.audioChipFetching ? "Fetching Audio Chip Data..." : "Fetch Audio Chip Report",
                                systemImage: "cpu.fill"
                            )
                            .font(.subheadline.weight(.semibold))
                            Spacer()
                        }
                    }
                    .buttonStyle(.borderedProminent)
                    .tint(accentGreen)
                    .disabled(!isConnected || client.audioChipFetching)

                    if client.audioChipIdleSnapshot != nil && client.audioChipInCallSnapshot == nil {
                        Button {
                            CallHaptics.controlTap()
                            client.requestAudioChipDiagnostics(captureTag: "in_call")
                        } label: {
                            HStack {
                                Spacer()
                                Label("Capture During-Call Snapshot", systemImage: "phone.badge.waveform.fill")
                                    .font(.subheadline.weight(.semibold))
                                Spacer()
                            }
                        }
                        .buttonStyle(.bordered)
                        .tint(.orange)
                        .disabled(!isConnected || client.audioChipFetching)
                    }

                    if client.audioChipIdleSnapshot != nil || client.audioChipInCallSnapshot != nil {
                        Button {
                            CallHaptics.controlTap()
                            chipReportDoc = client.buildAudioChipReportDocument()
                            chipReportFilename = client.suggestedAudioChipReportFilename()
                            showChipReportExporter = true
                        } label: {
                            HStack {
                                Spacer()
                                Label("Save Report to Files (.txt)", systemImage: "square.and.arrow.down.fill")
                                    .font(.subheadline.weight(.semibold))
                                Spacer()
                            }
                        }
                        .buttonStyle(.borderedProminent)
                        .tint(.blue)
                        .disabled(client.audioChipFetching)

                        Button(role: .destructive) {
                            CallHaptics.controlTap()
                            client.resetAudioChipDiagnostics()
                        } label: {
                            Label("Reset Snapshots", systemImage: "trash")
                                .font(.caption)
                        }
                        .disabled(client.audioChipFetching)
                    }

                    if client.audioChipFetching {
                        VStack(alignment: .leading, spacing: 6) {
                            ProgressView(value: client.audioChipFetchProgress, total: 1.0)
                                .tint(accentGreen)
                            Text("\(Int(client.audioChipFetchProgress * 100))% received")
                                .font(.caption2.monospacedDigit())
                                .foregroundColor(.secondary)
                        }
                        .padding(.vertical, 2)
                    }

                    if let status = client.audioChipStatusMessage, !status.isEmpty {
                        Text(status)
                            .font(.caption)
                            .foregroundColor(client.audioChipError ? .red : .secondary)
                    }
                }
                .fileExporter(
                    isPresented: $showChipReportExporter,
                    document: chipReportDoc,
                    contentType: .plainText,
                    defaultFilename: chipReportFilename
                ) { result in
                    switch result {
                    case .success:
                        client.audioChipError = false
                        client.audioChipStatusMessage = "Saved \(chipReportFilename) to Files."
                    case .failure(let error):
                        client.audioChipError = true
                        client.audioChipStatusMessage = "Could not save report: \(error.localizedDescription)"
                    }
                }

                // Screen Mirror & Remote Control (last section, with precautions)
                Section(
                    header: Text("Screen Mirror & Control"),
                    footer: Text("Precautions: Streams Android live over local Wi-Fi/Hotspot with both screens kept awake. Only the cross (×) button appears to exit; everything else is controlled directly by touch.")
                ) {
                    VStack(alignment: .leading, spacing: 8) {
                        Label("Precautions Before Starting", systemImage: "exclamationmark.shield.fill")
                            .font(.subheadline.weight(.semibold))
                            .foregroundColor(.orange)
                        Text("• Keep both phones on a private Wi-Fi/Hotspot.\n• Chats, OTPs, and Android's keyboard appear live on this screen.\n• Both screens stay awake until you tap × to close.")
                            .font(.caption)
                            .foregroundColor(.secondary)
                    }
                    .padding(.vertical, 4)

                    Button {
                        CallHaptics.controlTap()
                        selectedMirrorQuality = client.mirrorQuality
                        showMirrorSetup = true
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
            }
            .navigationTitle("Control")
            .onAppear {
                client.requestDeviceState()
            }
            .task(id: isConnected) {
                guard isConnected else { return }
                while !Task.isCancelled {
                    try? await Task.sleep(nanoseconds: 3_000_000_000)
                    guard !Task.isCancelled else { break }
                    client.requestDeviceState()
                }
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
            .sheet(isPresented: $showMirrorSetup) {
                ScreenMirrorSetupSheet(
                    selectedQuality: $selectedMirrorQuality,
                    accentGreen: accentGreen,
                    onStart: {
                        showMirrorSetup = false
                        client.startScreenMirror(quality: selectedMirrorQuality)
                        showScreenMirror = true
                    }
                )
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

    private func formattedByteSize(_ bytes: Int) -> String {
        if bytes >= 1024 * 1024 {
            return String(format: "%.1f MB", Double(bytes) / (1024.0 * 1024.0))
        }
        return String(format: "%.0f KB", max(1.0, Double(bytes) / 1024.0))
    }
}

struct IosScreenMirrorSheet: View {
    @ObservedObject var client: ActorClient
    @Binding var isPresented: Bool

    @State private var dragStartNorm: CGPoint? = nil
    @State private var dragStartTime: Date? = nil
    @State private var touchIndicator: CGPoint? = nil
    @State private var indicatorHideTask: Task<Void, Never>? = nil
    @State private var bottomDismissDragY: CGFloat = 0

    private let accentGreen = Color(red: 0.20, green: 0.78, blue: 0.35)

    private var aspectRatio: CGFloat {
        let w = client.mirrorResolution.width
        let h = client.mirrorResolution.height
        guard w > 0, h > 0 else { return 1080.0 / 2400.0 }
        return w / h
    }

    private func closeMirror() {
        CallHaptics.controlTap()
        client.stopScreenMirror()
        isPresented = false
    }

    var body: some View {
        ZStack(alignment: .topTrailing) {
            Color.black.ignoresSafeArea()

            // Full-screen Android display controlled 100% by direct touch
            GeometryReader { geo in
                let fit = fittedFrame(in: geo.size, aspect: aspectRatio)
                ZStack {
                    Color.black

                    if client.mirrorUsingH264 || client.mirrorFrame != nil {
                        ZStack(alignment: .topLeading) {
                            if client.mirrorUsingH264 {
                                H264MirrorRepresentable()
                                    .frame(width: fit.width, height: fit.height)
                            } else if let frameImage = client.mirrorFrame {
                                Image(uiImage: frameImage)
                                    .resizable()
                                    .interpolation(.medium)
                                    .frame(width: fit.width, height: fit.height)
                            }

                            if let pt = touchIndicator {
                                Circle()
                                    .fill(accentGreen.opacity(0.4))
                                    .overlay(Circle().stroke(Color.white.opacity(0.9), lineWidth: 1.5))
                                    .frame(width: 24, height: 24)
                                    .position(x: pt.x * fit.width, y: pt.y * fit.height)
                                    .allowsHitTesting(false)
                            }
                        }
                        .frame(width: fit.width, height: fit.height)
                        .contentShape(Rectangle())
                        .gesture(
                            DragGesture(minimumDistance: 0, coordinateSpace: .local)
                                .onChanged { value in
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
                                        if elapsedMs >= 420 {
                                            client.sendScreenTouch(action: "long_press", start: endNorm, durationMs: min(1200, elapsedMs))
                                        } else {
                                            client.sendScreenTouch(action: "tap", start: endNorm)
                                        }
                                    } else {
                                        let swipeDur = max(60, min(850, elapsedMs))
                                        client.sendScreenTouch(action: "swipe", start: startNorm, end: endNorm, durationMs: swipeDur)
                                    }
                                }
                        )
                    } else {
                        VStack(spacing: 12) {
                            ProgressView()
                                .tint(.white)
                                .scaleEffect(1.2)
                            Text(client.mirrorStatusMessage ?? "Starting Android screen...")
                                .font(.subheadline)
                                .foregroundColor(.white.opacity(0.8))
                                .multilineTextAlignment(.center)
                                .padding(.horizontal, 28)
                        }
                    }
                }
                .frame(maxWidth: .infinity, maxHeight: .infinity)
            }
            .offset(y: min(0, bottomDismissDragY * 0.35))
            .scaleEffect(1.0 - min(0.08, max(0, -bottomDismissDragY / 1400.0)))
            .ignoresSafeArea(edges: .bottom)

            // Bottom-edge swipe-up zone to exit screen mirror smoothly (without intercepting Android touches above it)
            VStack {
                Spacer()
                ZStack {
                    Color.clear
                    Capsule()
                        .fill(Color.white.opacity(bottomDismissDragY < -10 ? 0.85 : 0.45))
                        .frame(width: 128, height: 5)
                        .padding(.bottom, 8)
                }
                .frame(maxWidth: .infinity)
                .frame(height: 36)
                .contentShape(Rectangle())
                .gesture(
                    DragGesture(minimumDistance: 10)
                        .onChanged { value in
                            if value.translation.height < 0 {
                                bottomDismissDragY = value.translation.height
                            }
                        }
                        .onEnded { value in
                            let dy = value.translation.height
                            let pred = value.predictedEndTranslation.height
                            if dy < -65 || pred < -120 {
                                withAnimation(.easeOut(duration: 0.16)) {
                                    bottomDismissDragY = -180
                                }
                                closeMirror()
                            } else {
                                withAnimation(.spring(response: 0.28, dampingFraction: 0.82)) {
                                    bottomDismissDragY = 0
                                }
                            }
                        }
                )
            }
            .ignoresSafeArea(edges: .bottom)

            // Floating cross button to exit screen mirror
            Button {
                closeMirror()
            } label: {
                Image(systemName: "xmark")
                    .font(.system(size: 16, weight: .bold))
                    .foregroundColor(.white)
                    .frame(width: 36, height: 36)
                    .background(Color.black.opacity(0.62))
                    .overlay(
                        Circle()
                            .stroke(Color.white.opacity(0.28), lineWidth: 1)
                    )
                    .clipShape(Circle())
            }
            .padding(.top, 10)
            .padding(.trailing, 14)
            .accessibilityLabel("Close Screen Mirror")
        }
        .preferredColorScheme(.dark)
        .defersSystemGestures(on: .bottom)
        .onAppear {
            UIApplication.shared.isIdleTimerDisabled = true
        }
        .onDisappear {
            UIApplication.shared.isIdleTimerDisabled = false
            indicatorHideTask?.cancel()
            client.stopScreenMirror()
        }
    }

    private func fittedFrame(in container: CGSize, aspect: CGFloat) -> CGSize {
        let padW = max(120, container.width)
        let padH = max(160, container.height)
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
            try? await Task.sleep(nanoseconds: 220_000_000)
            guard !Task.isCancelled else { return }
            await MainActor.run {
                touchIndicator = nil
            }
        }
    }
}

private struct MirrorQualityOption: Identifiable {
    let id: String
    let title: String
    let subtitle: String
    let expectedFps: String
}

private struct ScreenMirrorSetupSheet: View {
    @Environment(\.dismiss) private var dismiss
    @Binding var selectedQuality: String
    let accentGreen: Color
    let onStart: () -> Void

    private let options: [MirrorQualityOption] = [
        MirrorQualityOption(
            id: "smooth",
            title: "Ultra (H.264 Hardware)",
            subtitle: "Best fluidity & <3ms touch response",
            expectedFps: "50–60 FPS"
        ),
        MirrorQualityOption(
            id: "balanced",
            title: "Balanced",
            subtitle: "Crisp clarity with lower bitrate",
            expectedFps: "40–60 FPS"
        ),
        MirrorQualityOption(
            id: "saver",
            title: "Data Saver",
            subtitle: "Lightweight for weak Wi-Fi/Hotspot",
            expectedFps: "~30 FPS"
        )
    ]

    var body: some View {
        NavigationStack {
            List {
                Section(header: Text("Choose Stream Quality & Expected FPS")) {
                    ForEach(options) { opt in
                        let isSelected = selectedQuality == opt.id
                        Button {
                            CallHaptics.controlTap()
                            selectedQuality = opt.id
                        } label: {
                            HStack(spacing: 12) {
                                Image(systemName: isSelected ? "checkmark.circle.fill" : "circle")
                                    .font(.title3)
                                    .foregroundColor(isSelected ? accentGreen : .secondary)

                                VStack(alignment: .leading, spacing: 2) {
                                    Text(opt.title)
                                        .font(.subheadline.weight(.semibold))
                                        .foregroundColor(.primary)
                                    Text(opt.subtitle)
                                        .font(.caption)
                                        .foregroundColor(.secondary)
                                }

                                Spacer()

                                Text(opt.expectedFps)
                                    .font(.caption.monospacedDigit().weight(.bold))
                                    .foregroundColor(isSelected ? accentGreen : .secondary)
                                    .padding(.horizontal, 8)
                                    .padding(.vertical, 4)
                                    .background(
                                        (isSelected ? accentGreen : Color.secondary).opacity(0.14)
                                    )
                                    .clipShape(Capsule())
                            }
                            .padding(.vertical, 4)
                            .contentShape(Rectangle())
                        }
                        .buttonStyle(.plain)
                    }
                }

                Section(header: Text("Precautions")) {
                    Label("Chats, OTPs, and Android's keyboard appear live on this iPhone.", systemImage: "exclamationmark.shield.fill")
                        .font(.caption)
                        .foregroundColor(.secondary)
                    Label("Control Android completely by touch; tap × anytime to stop.", systemImage: "hand.tap.fill")
                        .font(.caption)
                        .foregroundColor(.secondary)
                    Label("Both screens stay awake until you exit mirroring.", systemImage: "sun.max.fill")
                        .font(.caption)
                        .foregroundColor(.secondary)
                }

                Section {
                    Button {
                        CallHaptics.controlTap()
                        onStart()
                    } label: {
                        HStack {
                            Spacer()
                            Label("I Understand — Start Mirror", systemImage: "play.fill")
                                .font(.headline)
                            Spacer()
                        }
                    }
                    .listRowBackground(accentGreen)
                    .foregroundColor(.white)
                }
            }
            .navigationTitle("Screen Mirror")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Cancel") { dismiss() }
                }
            }
        }
        .presentationDetents([.medium, .large])
    }
}

