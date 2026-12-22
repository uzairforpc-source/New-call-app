import Foundation

#if canImport(WidgetKit)
import WidgetKit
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

enum SharedWidgetStore {
    static let appGroupId = "group.com.trrn.relay.actor"
    private static let snapshotKey = "trrn_widget_messages_snapshot_v1"

    private static var defaults: UserDefaults {
        UserDefaults(suiteName: appGroupId) ?? .standard
    }

    static func save(_ snapshot: WidgetMessagesSnapshot) {
        if let data = try? JSONEncoder().encode(snapshot) {
            defaults.set(data, forKey: snapshotKey)
        }
        #if canImport(WidgetKit)
        WidgetCenter.shared.reloadAllTimelines()
        #endif
    }

    static func load() -> WidgetMessagesSnapshot {
        guard let data = defaults.data(forKey: snapshotKey),
              let decoded = try? JSONDecoder().decode(WidgetMessagesSnapshot.self, from: data) else {
            return .empty
        }
        return decoded
    }
}
