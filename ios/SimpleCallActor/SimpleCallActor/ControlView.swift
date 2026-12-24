import SwiftUI

struct IosControlView: View {
    @ObservedObject var client: ActorClient

    @State private var confirmWifiOff = false
    @State private var confirmAirplaneOn = false
    @State private var syncNote: String? = nil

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

                // Sync Section at the bottom (as requested)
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
