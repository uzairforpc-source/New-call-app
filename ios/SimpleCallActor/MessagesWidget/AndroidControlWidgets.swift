import WidgetKit
import SwiftUI
import AppIntents
#if canImport(ActivityKit)
import ActivityKit
#endif

// MARK: - Timeline Providers

struct AndroidAllControlsEntry: TimelineEntry {
    let date: Date
    let state: WidgetControlSnapshot
}

struct AndroidAllControlsProvider: TimelineProvider {
    func placeholder(in context: Context) -> AndroidAllControlsEntry {
        AndroidAllControlsEntry(
            date: Date(),
            state: WidgetControlSnapshot(
                isConnected: true,
                peerName: "Android Phone",
                mobileDataEnabled: true,
                dataSimSlot: 0,
                hotspotEnabled: false,
                wifiEnabled: true,
                bluetoothEnabled: true,
                airplaneModeEnabled: false,
                flashlightEnabled: false,
                ringerMode: "normal",
                batteryPercent: 86,
                batteryCharging: false,
                screenOn: false,
                updatedAtMs: Int64(Date().timeIntervalSince1970 * 1000)
            )
        )
    }

    func getSnapshot(in context: Context, completion: @escaping (AndroidAllControlsEntry) -> Void) {
        completion(AndroidAllControlsEntry(date: Date(), state: SharedWidgetStore.loadControlState()))
    }

    func getTimeline(in context: Context, completion: @escaping (Timeline<AndroidAllControlsEntry>) -> Void) {
        let entry = AndroidAllControlsEntry(date: Date(), state: SharedWidgetStore.loadControlState())
        let next = Calendar.current.date(byAdding: .minute, value: 10, to: Date()) ?? Date().addingTimeInterval(600)
        completion(Timeline(entries: [entry], policy: .after(next)))
    }
}

struct AndroidSingleControlEntry: TimelineEntry {
    let date: Date
    let kind: WidgetControlKind
    let state: WidgetControlSnapshot
}

@available(iOS 17.0, *)
struct AndroidSingleControlProvider: AppIntentTimelineProvider {
    func placeholder(in context: Context) -> AndroidSingleControlEntry {
        AndroidSingleControlEntry(
            date: Date(),
            kind: .mobileData,
            state: AndroidAllControlsProvider().placeholder(in: context).state
        )
    }

    func snapshot(for configuration: SelectAndroidToggleIntent, in context: Context) async -> AndroidSingleControlEntry {
        AndroidSingleControlEntry(
            date: Date(),
            kind: configuration.control.controlKind,
            state: SharedWidgetStore.loadControlState()
        )
    }

    func timeline(for configuration: SelectAndroidToggleIntent, in context: Context) async -> Timeline<AndroidSingleControlEntry> {
        let entry = AndroidSingleControlEntry(
            date: Date(),
            kind: configuration.control.controlKind,
            state: SharedWidgetStore.loadControlState()
        )
        let next = Calendar.current.date(byAdding: .minute, value: 10, to: Date()) ?? Date().addingTimeInterval(600)
        return Timeline(entries: [entry], policy: .after(next))
    }
}

private struct ControlWidgetBackgroundModifier<BackgroundContent: View>: ViewModifier {
    let background: BackgroundContent

    func body(content: Content) -> some View {
        if #available(iOS 17.0, *) {
            content.containerBackground(for: .widget) {
                background
            }
        } else {
            content.background(background)
        }
    }
}

// MARK: - All-in-One Android Toggles Home Screen Widget

struct AndroidAllControlsWidgetView: View {
    @Environment(\.widgetFamily) private var family
    let entry: AndroidAllControlsEntry

    private let accentGreen = Color(red: 0.20, green: 0.78, blue: 0.35)

    private var shownKinds: [WidgetControlKind] {
        switch family {
        case .systemLarge:
            return [.mobileData, .hotspot, .wifi, .bluetooth, .flashlight, .ringer, .airplane, .screenWakeLock]
        default:
            return [.mobileData, .hotspot, .wifi, .bluetooth, .flashlight, .ringer]
        }
    }

    private var columns: [GridItem] {
        let count = family == .systemLarge ? 2 : 3
        return Array(repeating: GridItem(.flexible(), spacing: 8), count: count)
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack(spacing: 6) {
                Circle()
                    .fill(entry.state.isConnected ? accentGreen : Color.orange)
                    .frame(width: 8, height: 8)
                Text(entry.state.peerName)
                    .font(.caption.weight(.bold))
                    .foregroundColor(.primary)
                    .lineLimit(1)
                Spacer()
                if entry.state.batteryPercent >= 0 {
                    Label("\(entry.state.batteryPercent)%", systemImage: entry.state.batteryCharging ? "bolt.fill" : "battery.75")
                        .font(.caption2.monospacedDigit().weight(.semibold))
                        .foregroundColor(.secondary)
                }
            }

            LazyVGrid(columns: columns, spacing: 8) {
                ForEach(shownKinds) { kind in
                    controlTile(kind: kind)
                }
            }
        }
        .padding(12)
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
        .modifier(ControlWidgetBackgroundModifier(background: Color(.systemBackground)))
    }

    @ViewBuilder
    private func controlTile(kind: WidgetControlKind) -> some View {
        let active = entry.state.isOn(for: kind)
        let bgColor: Color = {
            if !active { return Color(.secondarySystemBackground) }
            if kind == .airplane { return Color.orange }
            if kind == .flashlight { return Color.yellow.opacity(0.92) }
            return accentGreen
        }()
        let fgColor: Color = {
            if !active { return .primary }
            return kind == .flashlight ? .black : .white
        }()

        let tileBody = VStack(alignment: .leading, spacing: family == .systemLarge ? 6 : 3) {
            HStack {
                Image(systemName: entry.state.symbolName(for: kind))
                    .font(.system(size: family == .systemLarge ? 16 : 13, weight: .bold))
                Spacer(minLength: 0)
            }
            Text(family == .systemLarge ? kind.title : kind.shortTitle)
                .font(.system(size: family == .systemLarge ? 13 : 11, weight: .bold))
                .lineLimit(1)
            Text(entry.state.valueLabel(for: kind))
                .font(.system(size: 10, weight: .medium))
                .opacity(active ? 0.92 : 0.72)
                .lineLimit(1)
        }
        .foregroundColor(fgColor)
        .padding(.horizontal, 10)
        .padding(.vertical, family == .systemLarge ? 10 : 7)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(RoundedRectangle(cornerRadius: 12, style: .continuous).fill(bgColor))

        if #available(iOS 17.0, *) {
            Button(intent: ToggleAndroidControlIntent(kind: kind)) {
                tileBody
            }
            .buttonStyle(.plain)
        } else {
            Link(destination: URL(string: "simplecallphone://control?action=\(kind.rawValue)")!) {
                tileBody
            }
        }
    }
}

struct AndroidAllControlsWidget: Widget {
    let kind: String = "AndroidAllControlsWidget"

    var body: some WidgetConfiguration {
        StaticConfiguration(kind: kind, provider: AndroidAllControlsProvider()) { entry in
            AndroidAllControlsWidgetView(entry: entry)
        }
        .configurationDisplayName("Android All Toggles")
        .description("Toggle Android Mobile Data, Hotspot, Wi-Fi, Bluetooth, Flashlight, Ringer, Airplane, and Screen from your Home Screen.")
        .supportedFamilies([.systemMedium, .systemLarge])
    }
}

// MARK: - Single Individual Android Toggle Home Screen & Lock Screen Widget

@available(iOS 17.0, *)
struct AndroidSingleControlWidgetView: View {
    @Environment(\.widgetFamily) private var family
    let entry: AndroidSingleControlEntry

    private let accentGreen = Color(red: 0.20, green: 0.78, blue: 0.35)

    var body: some View {
        switch family {
        case .accessoryCircular:
            Button(intent: ToggleAndroidControlIntent(kind: entry.kind)) {
                ZStack {
                    AccessoryWidgetBackground()
                    VStack(spacing: 1) {
                        Image(systemName: entry.state.symbolName(for: entry.kind))
                            .font(.system(size: 15, weight: .bold))
                        Text(entry.kind.shortTitle)
                            .font(.system(size: 9, weight: .semibold))
                            .lineLimit(1)
                    }
                }
            }
            .buttonStyle(.plain)
            .modifier(ControlWidgetBackgroundModifier(background: Color.clear))

        case .accessoryRectangular:
            Button(intent: ToggleAndroidControlIntent(kind: entry.kind)) {
                HStack(spacing: 8) {
                    Image(systemName: entry.state.symbolName(for: entry.kind))
                        .font(.system(size: 18, weight: .bold))
                    VStack(alignment: .leading, spacing: 1) {
                        Text(entry.kind.title)
                            .font(.caption.weight(.bold))
                        Text(entry.state.valueLabel(for: entry.kind))
                            .font(.caption2)
                            .opacity(0.85)
                    }
                    Spacer()
                }
            }
            .buttonStyle(.plain)
            .modifier(ControlWidgetBackgroundModifier(background: Color.clear))

        default:
            let active = entry.state.isOn(for: entry.kind)
            let bg: Color = {
                if !active { return Color(.secondarySystemBackground) }
                if entry.kind == .airplane { return .orange }
                if entry.kind == .flashlight { return Color(red: 0.96, green: 0.80, blue: 0.16) }
                return accentGreen
            }()
            let fg: Color = {
                if !active { return .primary }
                return entry.kind == .flashlight ? .black : .white
            }()

            Button(intent: ToggleAndroidControlIntent(kind: entry.kind)) {
                VStack(alignment: .leading, spacing: 8) {
                    HStack {
                        ZStack {
                            Circle()
                                .fill(active ? Color.white.opacity(0.22) : accentGreen.opacity(0.16))
                                .frame(width: 42, height: 42)
                            Image(systemName: entry.state.symbolName(for: entry.kind))
                                .font(.system(size: 19, weight: .bold))
                                .foregroundColor(active ? fg : accentGreen)
                        }
                        Spacer()
                        Circle()
                            .fill(entry.state.isConnected ? (active ? Color.white : accentGreen) : Color.orange)
                            .frame(width: 8, height: 8)
                    }
                    Spacer(minLength: 0)
                    Text(entry.kind.title)
                        .font(.subheadline.weight(.bold))
                        .foregroundColor(fg)
                        .lineLimit(1)
                    Text(entry.state.valueLabel(for: entry.kind))
                        .font(.caption.weight(.semibold))
                        .foregroundColor(fg.opacity(0.88))
                        .lineLimit(1)
                }
                .padding(14)
                .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .leading)
            }
            .buttonStyle(.plain)
            .modifier(ControlWidgetBackgroundModifier(background: bg))
        }
    }
}

@available(iOS 17.0, *)
struct AndroidSingleControlWidget: Widget {
    let kind: String = "AndroidSingleControlWidget"

    var body: some WidgetConfiguration {
        AppIntentConfiguration(
            kind: kind,
            intent: SelectAndroidToggleIntent.self,
            provider: AndroidSingleControlProvider()
        ) { entry in
            AndroidSingleControlWidgetView(entry: entry)
        }
        .configurationDisplayName("Android Single Toggle")
        .description("Add an individual fast toggle button (Data, Hotspot, Wi-Fi, Bluetooth, Flashlight, Ringer, Airplane, or Screen) to your Home Screen or Lock Screen.")
        .supportedFamilies([.systemSmall, .accessoryCircular, .accessoryRectangular])
    }
}

// MARK: - Notification Center / Lock Screen Mobile Data Live Activity

#if canImport(ActivityKit)
@available(iOS 16.2, *)
struct AndroidDataLiveActivity: Widget {
    private let accentGreen = Color(red: 0.20, green: 0.78, blue: 0.35)

    var body: some WidgetConfiguration {
        ActivityConfiguration(for: AndroidDataAttributes.self) { context in
            // Notification Center & Lock Screen persistent interactive panel
            HStack(spacing: 12) {
                ZStack {
                    Circle()
                        .fill(context.state.mobileDataEnabled ? accentGreen : Color.white.opacity(0.16))
                        .frame(width: 42, height: 42)
                    Image(systemName: "antenna.radiowaves.left.and.right")
                        .font(.system(size: 18, weight: .bold))
                        .foregroundColor(.white)
                }

                VStack(alignment: .leading, spacing: 2) {
                    HStack(spacing: 6) {
                        Text(context.attributes.deviceName)
                            .font(.subheadline.weight(.bold))
                            .foregroundColor(.white)
                            .lineLimit(1)
                        Circle()
                            .fill(context.state.isConnected ? accentGreen : Color.orange)
                            .frame(width: 7, height: 7)
                    }
                    Text("Mobile Data: \(context.state.mobileDataEnabled ? "ON" : "OFF") · SIM \(context.state.dataSimSlot + 1)")
                        .font(.caption.weight(.medium))
                        .foregroundColor(.white.opacity(0.82))
                }

                Spacer(minLength: 4)

                if #available(iOS 17.0, *) {
                    Button(intent: ToggleAndroidControlIntent(kind: .mobileData)) {
                        Text(context.state.mobileDataEnabled ? "Turn OFF" : "Turn ON")
                            .font(.caption.bold())
                            .foregroundColor(context.state.mobileDataEnabled ? .white : .black)
                            .padding(.horizontal, 12)
                            .padding(.vertical, 8)
                            .background(
                                Capsule().fill(context.state.mobileDataEnabled ? Color.red.opacity(0.88) : accentGreen)
                            )
                    }
                    .buttonStyle(.plain)
                }
            }
            .padding(.horizontal, 16)
            .padding(.vertical, 12)
            .activityBackgroundTint(Color.black.opacity(0.88))
            .activitySystemActionForegroundColor(.white)
        } dynamicIsland: { context in
            DynamicIsland {
                DynamicIslandExpandedRegion(.leading) {
                    Label("SIM \(context.state.dataSimSlot + 1)", systemImage: "antenna.radiowaves.left.and.right")
                        .font(.caption.bold())
                        .foregroundColor(context.state.mobileDataEnabled ? accentGreen : .secondary)
                }
                DynamicIslandExpandedRegion(.trailing) {
                    if context.state.batteryPercent >= 0 {
                        Label("\(context.state.batteryPercent)%", systemImage: "battery.75")
                            .font(.caption.monospacedDigit())
                    }
                }
                DynamicIslandExpandedRegion(.bottom) {
                    HStack {
                        Text("Android Data: \(context.state.mobileDataEnabled ? "ON" : "OFF")")
                            .font(.subheadline.weight(.semibold))
                        Spacer()
                        if #available(iOS 17.0, *) {
                            Button(intent: ToggleAndroidControlIntent(kind: .mobileData)) {
                                Text(context.state.mobileDataEnabled ? "Turn OFF" : "Turn ON")
                                    .font(.caption.bold())
                                    .padding(.horizontal, 12)
                                    .padding(.vertical, 6)
                                    .background(Capsule().fill(context.state.mobileDataEnabled ? Color.red : accentGreen))
                                    .foregroundColor(.white)
                            }
                            .buttonStyle(.plain)
                        }
                    }
                }
            } compactLeading: {
                Image(systemName: "antenna.radiowaves.left.and.right")
                    .foregroundColor(context.state.mobileDataEnabled ? accentGreen : .gray)
            } compactTrailing: {
                Text(context.state.mobileDataEnabled ? "ON" : "OFF")
                    .font(.caption2.bold())
                    .foregroundColor(context.state.mobileDataEnabled ? accentGreen : .secondary)
            } minimal: {
                Image(systemName: "antenna.radiowaves.left.and.right")
                    .foregroundColor(context.state.mobileDataEnabled ? accentGreen : .gray)
            }
        }
    }
}
#endif

// MARK: - iOS 18 Control Center Mobile Data Toggle

#if compiler(>=6.0)
@available(iOS 18.0, *)
struct AndroidDataControlValueProvider: ControlValueProvider {
    var previewValue: Bool { true }

    func currentValue() async throws -> Bool {
        SharedWidgetStore.loadControlState().mobileDataEnabled
    }
}

@available(iOS 18.0, *)
struct AndroidMobileDataControlWidget: ControlWidget {
    static let kind: String = "AndroidMobileDataControlWidget"

    var body: some ControlWidgetConfiguration {
        StaticControlConfiguration(
            kind: Self.kind,
            provider: AndroidDataControlValueProvider()
        ) { isOn in
            ControlWidgetToggle(
                "Android Data",
                isOn: isOn,
                action: SetAndroidDataIntent()
            ) { toggled in
                Label(toggled ? "Data ON" : "Data OFF", systemImage: "antenna.radiowaves.left.and.right")
            }
        }
        .displayName("Android Mobile Data")
        .description("Toggle Mobile Data ON or OFF on your paired Android phone from Control Center.")
    }
}

@available(iOS 18.0, *)
struct AndroidDataSimValueProvider: ControlValueProvider {
    var previewValue: Int { 0 }

    func currentValue() async throws -> Int {
        SharedWidgetStore.loadControlState().dataSimSlot
    }
}

@available(iOS 18.0, *)
struct AndroidDataSimSwitchControlWidget: ControlWidget {
    static let kind: String = "AndroidDataSimSwitchControlWidget"

    var body: some ControlWidgetConfiguration {
        StaticControlConfiguration(
            kind: Self.kind,
            provider: AndroidDataSimValueProvider()
        ) { slot in
            ControlWidgetButton(action: ToggleAndroidDataSimIntent()) {
                Label("Data SIM \(slot + 1)", systemImage: slot == 0 ? "1.circle.fill" : "2.circle.fill")
            }
        }
        .displayName("Switch Data SIM (1/2)")
        .description("Switch Mobile Data between SIM 1 and SIM 2 on your paired Android phone.")
    }
}

@available(iOS 18.0, *)
struct AndroidDataSim1ControlWidget: ControlWidget {
    static let kind: String = "AndroidDataSim1ControlWidget"

    var body: some ControlWidgetConfiguration {
        StaticControlConfiguration(
            kind: Self.kind,
            provider: AndroidDataSimValueProvider()
        ) { slot in
            ControlWidgetButton(action: SelectAndroidDataSim1Intent()) {
                Label(
                    slot == 0 ? "SIM 1 Active" : "Use SIM 1",
                    systemImage: slot == 0 ? "simcard.fill" : "simcard"
                )
            }
        }
        .displayName("Android Data SIM 1")
        .description("Set Android Mobile Data directly to SIM 1 from Control Center.")
    }
}

@available(iOS 18.0, *)
struct AndroidDataSim2ControlWidget: ControlWidget {
    static let kind: String = "AndroidDataSim2ControlWidget"

    var body: some ControlWidgetConfiguration {
        StaticControlConfiguration(
            kind: Self.kind,
            provider: AndroidDataSimValueProvider()
        ) { slot in
            ControlWidgetButton(action: SelectAndroidDataSim2Intent()) {
                Label(
                    slot == 1 ? "SIM 2 Active" : "Use SIM 2",
                    systemImage: slot == 1 ? "simcard.fill" : "simcard"
                )
            }
        }
        .displayName("Android Data SIM 2")
        .description("Set Android Mobile Data directly to SIM 2 from Control Center.")
    }
}
#endif
