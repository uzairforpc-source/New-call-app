import Foundation

#if canImport(WidgetKit)
import WidgetKit
#endif

#if canImport(ActivityKit)
import ActivityKit
#endif

/// Shared snapshot passed between the Phone app and the Messages Home Screen widget
/// via App Group UserDefaults (`group.com.trrn.relay.actor`).
struct WidgetSmsPreview: Codable, Identifiable, Equatable {
    let id: String
    let sender: String
    let address: String
    let body: String
    let simSlot: Int
    let timestampMs: Int64
    let isOutgoing: Bool
    let otpCode: String?
}

struct WidgetMessagesSnapshot: Codable, Equatable {
    var unreadSmsCount: Int
    var missedCallsCount: Int
    var isConnected: Bool
    var latestOtpCode: String?
    var latestOtpBrand: String?
    var recentPreviews: [WidgetSmsPreview]
    var updatedAtMs: Int64

    static let empty = WidgetMessagesSnapshot(
        unreadSmsCount: 0,
        missedCallsCount: 0,
        isConnected: false,
        latestOtpCode: nil,
        latestOtpBrand: nil,
        recentPreviews: [],
        updatedAtMs: 0
    )
}

enum WidgetControlKind: String, Codable, CaseIterable, Identifiable {
    case mobileData = "mobile_data"
    case hotspot = "hotspot"
    case wifi = "wifi"
    case bluetooth = "bluetooth"
    case flashlight = "flashlight"
    case ringer = "ringer_mode"
    case airplane = "airplane_mode"
    case screenWakeLock = "screen_wake_lock"

    var id: String { rawValue }

    var title: String {
        switch self {
        case .mobileData: return "Mobile Data"
        case .hotspot: return "Hotspot"
        case .wifi: return "Wi-Fi"
        case .bluetooth: return "Bluetooth"
        case .flashlight: return "Flashlight"
        case .ringer: return "Ringer"
        case .airplane: return "Airplane"
        case .screenWakeLock: return "Screen"
        }
    }

    var shortTitle: String {
        switch self {
        case .mobileData: return "Data"
        case .hotspot: return "Hotspot"
        case .wifi: return "Wi-Fi"
        case .bluetooth: return "BT"
        case .flashlight: return "Torch"
        case .ringer: return "Ringer"
        case .airplane: return "Airplane"
        case .screenWakeLock: return "Screen"
        }
    }
}

struct WidgetControlSnapshot: Codable, Equatable {
    var isConnected: Bool
    var peerName: String
    var mobileDataEnabled: Bool
    var dataSimSlot: Int
    var hotspotEnabled: Bool
    var wifiEnabled: Bool
    var bluetoothEnabled: Bool
    var airplaneModeEnabled: Bool
    var flashlightEnabled: Bool
    var ringerMode: String // "normal", "vibrate", "silent"
    var batteryPercent: Int
    var batteryCharging: Bool
    var screenOn: Bool
    var updatedAtMs: Int64

    static let empty = WidgetControlSnapshot(
        isConnected: false,
        peerName: "Android Phone",
        mobileDataEnabled: false,
        dataSimSlot: 0,
        hotspotEnabled: false,
        wifiEnabled: false,
        bluetoothEnabled: false,
        airplaneModeEnabled: false,
        flashlightEnabled: false,
        ringerMode: "normal",
        batteryPercent: -1,
        batteryCharging: false,
        screenOn: false,
        updatedAtMs: 0
    )

    func isOn(for kind: WidgetControlKind) -> Bool {
        switch kind {
        case .mobileData: return mobileDataEnabled
        case .hotspot: return hotspotEnabled
        case .wifi: return wifiEnabled
        case .bluetooth: return bluetoothEnabled
        case .flashlight: return flashlightEnabled
        case .ringer: return ringerMode != "silent"
        case .airplane: return airplaneModeEnabled
        case .screenWakeLock: return screenOn
        }
    }

    func valueLabel(for kind: WidgetControlKind) -> String {
        switch kind {
        case .mobileData: return mobileDataEnabled ? "ON · SIM \(dataSimSlot + 1)" : "OFF"
        case .hotspot: return hotspotEnabled ? "ON" : "OFF"
        case .wifi: return wifiEnabled ? "ON" : "OFF"
        case .bluetooth: return bluetoothEnabled ? "ON" : "OFF"
        case .flashlight: return flashlightEnabled ? "ON" : "OFF"
        case .ringer:
            switch ringerMode {
            case "silent": return "Silent"
            case "vibrate": return "Vibrate"
            default: return "Ring"
            }
        case .airplane: return airplaneModeEnabled ? "ON" : "OFF"
        case .screenWakeLock: return screenOn ? "Awake" : "Locked"
        }
    }

    func symbolName(for kind: WidgetControlKind) -> String {
        switch kind {
        case .mobileData: return "antenna.radiowaves.left.and.right"
        case .hotspot: return "personalhotspot"
        case .wifi: return wifiEnabled ? "wifi" : "wifi.slash"
        case .bluetooth: return "dot.radiowaves.left.and.right"
        case .flashlight: return flashlightEnabled ? "flashlight.on.fill" : "flashlight.off.fill"
        case .ringer:
            switch ringerMode {
            case "silent": return "bell.slash.fill"
            case "vibrate": return "iphone.radiowaves.left.and.right"
            default: return "bell.fill"
            }
        case .airplane: return "airplane"
        case .screenWakeLock: return screenOn ? "sun.max.fill" : "lock.fill"
        }
    }

    func nextToggleCommand(for kind: WidgetControlKind) -> (action: String, value: String) {
        switch kind {
        case .mobileData: return ("mobile_data", mobileDataEnabled ? "false" : "true")
        case .hotspot: return ("hotspot", hotspotEnabled ? "false" : "true")
        case .wifi: return ("wifi", wifiEnabled ? "false" : "true")
        case .bluetooth: return ("bluetooth", bluetoothEnabled ? "false" : "true")
        case .flashlight: return ("flashlight", flashlightEnabled ? "false" : "true")
        case .ringer:
            let next: String
            switch ringerMode {
            case "normal": next = "vibrate"
            case "vibrate": next = "silent"
            default: next = "normal"
            }
            return ("ringer_mode", next)
        case .airplane: return ("airplane_mode", airplaneModeEnabled ? "false" : "true")
        case .screenWakeLock: return (screenOn ? "screen_lock" : "screen_wake", "true")
        }
    }

    mutating func applyOptimistic(action: String, value: String?) {
        let boolVal = (value ?? "").lowercased() == "true"
        switch action.lowercased() {
        case "mobile_data": mobileDataEnabled = boolVal
        case "data_sim": dataSimSlot = Int(value ?? "0") ?? dataSimSlot
        case "hotspot": hotspotEnabled = boolVal
        case "wifi": wifiEnabled = boolVal
        case "bluetooth": bluetoothEnabled = boolVal
        case "airplane_mode": airplaneModeEnabled = boolVal
        case "flashlight": flashlightEnabled = boolVal
        case "ringer_mode": ringerMode = (value ?? "normal").lowercased()
        case "screen_wake": screenOn = true
        case "screen_lock": screenOn = false
        default: break
        }
        updatedAtMs = Int64(Date().timeIntervalSince1970 * 1000)
    }
}

struct SharedControlCommand: Codable, Equatable {
    let id: String
    let action: String
    let value: String?
    let createdAtMs: Int64
}

/// Bridge for in-process interactive AppIntent execution when running inside the main app process.
final class SharedControlCommandBridge {
    static let shared = SharedControlCommandBridge()
    static let darwinNotificationName = "com.trrn.relay.actor.controlCommand"
    static let stateUpdatedNotificationName = "com.trrn.relay.actor.controlStateUpdated"

    private let lock = NSLock()
    private var _handler: ((String, String?) -> Void)?

    func registerHandler(_ handler: @escaping (String, String?) -> Void) {
        lock.lock()
        _handler = handler
        lock.unlock()
    }

    func executeImmediatelyIfPossible(action: String, value: String?) -> Bool {
        lock.lock()
        let h = _handler
        lock.unlock()
        guard let h else { return false }
        h(action, value)
        return true
    }

    static func postDarwinControlSignal() {
        let center = CFNotificationCenterGetDarwinNotifyCenter()
        CFNotificationCenterPostNotification(
            center,
            CFNotificationName(darwinNotificationName as CFString),
            nil,
            nil,
            true
        )
    }

    static func postDarwinStateUpdatedSignal() {
        let center = CFNotificationCenterGetDarwinNotifyCenter()
        CFNotificationCenterPostNotification(
            center,
            CFNotificationName(stateUpdatedNotificationName as CFString),
            nil,
            nil,
            true
        )
    }
}

enum SharedWidgetStore {
    static let appGroupId = "group.com.trrn.relay.actor"
    private static let snapshotKey = "trrn_widget_messages_snapshot_v1"
    private static let controlSnapshotKey = "trrn_widget_control_snapshot_v1"
    private static let pendingCommandKey = "trrn_widget_pending_control_cmd_v1"

    private static var defaults: UserDefaults {
        UserDefaults(suiteName: appGroupId) ?? .standard
    }

    static func save(_ snapshot: WidgetMessagesSnapshot) {
        if let data = try? JSONEncoder().encode(snapshot) {
            defaults.set(data, forKey: snapshotKey)
        }
        #if canImport(WidgetKit)
        WidgetCenter.shared.reloadTimelines(ofKind: "SimpleCallMessagesWidget")
        #endif
    }

    static func load() -> WidgetMessagesSnapshot {
        guard let data = defaults.data(forKey: snapshotKey),
              let decoded = try? JSONDecoder().decode(WidgetMessagesSnapshot.self, from: data) else {
            return .empty
        }
        return decoded
    }

    private static let pendingCommandTtlMs: Int64 = 180_000

    static func saveControlState(_ snapshot: WidgetControlSnapshot, reloadWidgets: Bool = true) {
        if let data = try? JSONEncoder().encode(snapshot) {
            defaults.set(data, forKey: controlSnapshotKey)
            defaults.synchronize()
        }
        #if canImport(WidgetKit)
        if reloadWidgets {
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
        }
        #endif
        SharedControlCommandBridge.postDarwinStateUpdatedSignal()
    }

    static func loadControlState() -> WidgetControlSnapshot {
        defaults.synchronize()
        guard let data = defaults.data(forKey: controlSnapshotKey),
              let decoded = try? JSONDecoder().decode(WidgetControlSnapshot.self, from: data) else {
            return .empty
        }
        return decoded
    }

    static func enqueueControlCommand(action: String, value: String?) {
        var queue = loadPendingCommands()
        let nowMs = Int64(Date().timeIntervalSince1970 * 1000)
        // Keep recent commands (3 minutes) and coalesce identical actions so taps survive brief disconnects
        queue = queue.filter { nowMs - $0.createdAtMs < pendingCommandTtlMs && $0.action != action }
        queue.append(SharedControlCommand(id: UUID().uuidString, action: action, value: value, createdAtMs: nowMs))
        if let data = try? JSONEncoder().encode(queue) {
            defaults.set(data, forKey: pendingCommandKey)
            defaults.synchronize()
        }
        var optimistic = loadControlState()
        optimistic.applyOptimistic(action: action, value: value)
        saveControlState(optimistic, reloadWidgets: true)
        SharedControlCommandBridge.postDarwinControlSignal()
    }

    static func loadPendingCommands() -> [SharedControlCommand] {
        defaults.synchronize()
        guard let data = defaults.data(forKey: pendingCommandKey),
              let decoded = try? JSONDecoder().decode([SharedControlCommand].self, from: data) else {
            return []
        }
        return decoded
    }

    static func peekPendingCommands() -> [SharedControlCommand] {
        let nowMs = Int64(Date().timeIntervalSince1970 * 1000)
        return loadPendingCommands().filter { nowMs - $0.createdAtMs < pendingCommandTtlMs }
    }

    static func consumePendingCommands() -> [SharedControlCommand] {
        let items = loadPendingCommands()
        if !items.isEmpty {
            defaults.removeObject(forKey: pendingCommandKey)
            defaults.synchronize()
        }
        let nowMs = Int64(Date().timeIntervalSince1970 * 1000)
        return items.filter { nowMs - $0.createdAtMs < pendingCommandTtlMs }
    }
}

#if canImport(ActivityKit)
@available(iOS 16.2, *)
struct AndroidDataAttributes: ActivityAttributes {
    public struct ContentState: Codable, Hashable {
        var isConnected: Bool
        var mobileDataEnabled: Bool
        var dataSimSlot: Int
        var batteryPercent: Int
        var batteryCharging: Bool
        var wifiEnabled: Bool
        var hotspotEnabled: Bool
        var updatedAtMs: Int64
    }

    var deviceName: String
}
#endif
