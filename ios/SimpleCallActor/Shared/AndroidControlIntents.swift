import Foundation
import AppIntents
#if canImport(WidgetKit)
import WidgetKit
#endif
#if canImport(ActivityKit)
import ActivityKit
#endif

@available(iOS 16.0, *)
enum AndroidToggleKindAppEnum: String, AppEnum {
    case mobileData = "mobile_data"
    case hotspot = "hotspot"
    case wifi = "wifi"
    case bluetooth = "bluetooth"
    case flashlight = "flashlight"
    case ringer = "ringer_mode"
    case airplane = "airplane_mode"
    case screenWakeLock = "screen_wake_lock"

    static var typeDisplayRepresentation: TypeDisplayRepresentation = "Android Toggle"

    static var caseDisplayRepresentations: [AndroidToggleKindAppEnum: DisplayRepresentation] = [
        .mobileData: DisplayRepresentation(title: "Mobile Data", image: .init(systemName: "antenna.radiowaves.left.and.right")),
        .hotspot: DisplayRepresentation(title: "Hotspot", image: .init(systemName: "personalhotspot")),
        .wifi: DisplayRepresentation(title: "Wi-Fi", image: .init(systemName: "wifi")),
        .bluetooth: DisplayRepresentation(title: "Bluetooth", image: .init(systemName: "dot.radiowaves.left.and.right")),
        .flashlight: DisplayRepresentation(title: "Flashlight", image: .init(systemName: "flashlight.on.fill")),
        .ringer: DisplayRepresentation(title: "Ringer Mode", image: .init(systemName: "bell.fill")),
        .airplane: DisplayRepresentation(title: "Airplane Mode", image: .init(systemName: "airplane")),
        .screenWakeLock: DisplayRepresentation(title: "Wake / Lock Screen", image: .init(systemName: "sun.max.fill"))
    ]

    var controlKind: WidgetControlKind {
        WidgetControlKind(rawValue: rawValue) ?? .mobileData
    }
}

@available(iOS 17.0, *)
struct SelectAndroidToggleIntent: WidgetConfigurationIntent {
    static var title: LocalizedStringResource = "Choose Android Control"
    static var description = IntentDescription("Pick which Android toggle appears in this widget.")

    @Parameter(title: "Control", default: .mobileData)
    var control: AndroidToggleKindAppEnum

    init() {
        self.control = .mobileData
    }

    init(control: AndroidToggleKindAppEnum) {
        self.control = control
    }
}

@available(iOS 16.0, *)
private func dispatchWidgetControlAction(action: String, value: String?) {
    // Always persist optimistic state and command queue cleanly so in-app, widgets, Control Center,
    // and Android stay perfectly aligned whether the app is foregrounded, suspended, or reconnecting.
    var snap = SharedWidgetStore.loadControlState()
    snap.applyOptimistic(action: action, value: value)
    if SharedControlCommandBridge.shared.executeImmediatelyIfPossible(action: action, value: value) {
        SharedWidgetStore.saveControlState(snap, reloadWidgets: true)
    } else {
        SharedWidgetStore.enqueueControlCommand(action: action, value: value)
    }
    #if canImport(WidgetKit)
    WidgetCenter.shared.reloadTimelines(ofKind: "AndroidAllControlsWidget")
    WidgetCenter.shared.reloadTimelines(ofKind: "AndroidSingleControlWidget")
    #if compiler(>=6.0)
    if #available(iOS 18.0, iOSApplicationExtension 18.0, *) {
        ControlCenter.shared.reloadControls(ofKind: "AndroidMobileDataControlWidget")
        ControlCenter.shared.reloadControls(ofKind: "AndroidDataSimSwitchControlWidget")
        ControlCenter.shared.reloadControls(ofKind: "AndroidDataSim1ControlWidget")
        ControlCenter.shared.reloadControls(ofKind: "AndroidDataSim2ControlWidget")
        ControlCenter.shared.reloadAllControls()
    }
    #endif
    #endif
    #if canImport(ActivityKit)
    if #available(iOS 16.2, *) {
        let snap = SharedWidgetStore.loadControlState()
        let nextState = AndroidDataAttributes.ContentState(
            isConnected: snap.isConnected,
            mobileDataEnabled: snap.mobileDataEnabled,
            dataSimSlot: snap.dataSimSlot,
            batteryPercent: snap.batteryPercent,
            batteryCharging: snap.batteryCharging,
            wifiEnabled: snap.wifiEnabled,
            hotspotEnabled: snap.hotspotEnabled,
            updatedAtMs: snap.updatedAtMs
        )
        Task {
            let content = ActivityContent(state: nextState, staleDate: nil)
            for activity in Activity<AndroidDataAttributes>.activities {
                await activity.update(content)
            }
        }
    }
    #endif
}

@available(iOS 16.0, *)
struct ToggleAndroidControlIntent: AudioPlaybackIntent {
    static var title: LocalizedStringResource = "Toggle Android Control"
    static var description = IntentDescription("Quickly toggles Mobile Data, Hotspot, Wi-Fi, Bluetooth, Flashlight, Ringer, Airplane Mode, or Screen on your paired Android phone.")
    static var openAppWhenRun: Bool = false

    @Parameter(title: "Control")
    var controlRaw: String

    init() {
        self.controlRaw = WidgetControlKind.mobileData.rawValue
    }

    init(kind: WidgetControlKind) {
        self.controlRaw = kind.rawValue
    }

    func perform() async throws -> some IntentResult {
        let kind = WidgetControlKind(rawValue: controlRaw) ?? .mobileData
        let current = SharedWidgetStore.loadControlState()
        let cmd = current.nextToggleCommand(for: kind)
        dispatchWidgetControlAction(action: cmd.action, value: cmd.value)
        return .result()
    }
}

#if compiler(>=6.0)
@available(iOS 18.0, *)
struct SetAndroidDataIntent: SetValueIntent {
    static var title: LocalizedStringResource = "Android Mobile Data"
    static var description = IntentDescription("Turns Mobile Data ON or OFF on your paired Android phone.")
    static var openAppWhenRun: Bool = false

    @Parameter(title: "Mobile Data")
    var value: Bool

    init() {
        self.value = true
    }

    init(value: Bool) {
        self.value = value
    }

    func perform() async throws -> some IntentResult {
        dispatchWidgetControlAction(action: "mobile_data", value: value ? "true" : "false")
        return .result()
    }
}

@available(iOS 18.0, *)
struct ToggleAndroidDataSimIntent: AppIntent {
    static var title: LocalizedStringResource = "Switch Android Data SIM"
    static var description = IntentDescription("Switches Mobile Data between SIM 1 and SIM 2 on your paired Android phone.")
    static var openAppWhenRun: Bool = false

    func perform() async throws -> some IntentResult {
        let current = SharedWidgetStore.loadControlState()
        let nextSlot = current.dataSimSlot == 0 ? 1 : 0
        dispatchWidgetControlAction(action: "data_sim", value: "\(nextSlot)")
        return .result()
    }
}

@available(iOS 18.0, *)
struct SelectAndroidDataSim1Intent: AppIntent {
    static var title: LocalizedStringResource = "Use Data SIM 1"
    static var description = IntentDescription("Sets Mobile Data to SIM 1 on your paired Android phone.")
    static var openAppWhenRun: Bool = false

    func perform() async throws -> some IntentResult {
        dispatchWidgetControlAction(action: "data_sim", value: "0")
        return .result()
    }
}

@available(iOS 18.0, *)
struct SelectAndroidDataSim2Intent: AppIntent {
    static var title: LocalizedStringResource = "Use Data SIM 2"
    static var description = IntentDescription("Sets Mobile Data to SIM 2 on your paired Android phone.")
    static var openAppWhenRun: Bool = false

    func perform() async throws -> some IntentResult {
        dispatchWidgetControlAction(action: "data_sim", value: "1")
        return .result()
    }
}
#endif
