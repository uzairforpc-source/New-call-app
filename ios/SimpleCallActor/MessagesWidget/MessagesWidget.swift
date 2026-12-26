import WidgetKit
import SwiftUI

struct MessagesWidgetEntry: TimelineEntry {
    let date: Date
    let snapshot: WidgetMessagesSnapshot
}

struct MessagesTimelineProvider: TimelineProvider {
    func placeholder(in context: Context) -> MessagesWidgetEntry {
        MessagesWidgetEntry(
            date: Date(),
            snapshot: WidgetMessagesSnapshot(
                unreadSmsCount: 2,
                missedCallsCount: 0,
                isConnected: true,
                latestOtpCode: "482910",
                latestOtpBrand: "JazzCash",
                recentPreviews: [
                    WidgetSmsPreview(
                        id: "p1",
                        sender: "JazzCash",
                        address: "8558",
                        body: "Your OTP is 482910. Do not share with anyone.",
                        simSlot: 0,
                        timestampMs: Int64(Date().timeIntervalSince1970 * 1000),
                        isOutgoing: false,
                        otpCode: "482910"
                    ),
                    WidgetSmsPreview(
                        id: "p2",
                        sender: "Ali",
                        address: "+923001234567",
                        body: "Call me when free.",
                        simSlot: 1,
                        timestampMs: Int64(Date().timeIntervalSince1970 * 1000) - 120_000,
                        isOutgoing: false,
                        otpCode: nil
                    )
                ],
                updatedAtMs: Int64(Date().timeIntervalSince1970 * 1000)
            )
        )
    }

    func getSnapshot(in context: Context, completion: @escaping (MessagesWidgetEntry) -> Void) {
        let entry = MessagesWidgetEntry(date: Date(), snapshot: SharedWidgetStore.load())
        completion(entry)
    }

    func getTimeline(in context: Context, completion: @escaping (Timeline<MessagesWidgetEntry>) -> Void) {
        let entry = MessagesWidgetEntry(date: Date(), snapshot: SharedWidgetStore.load())
        let nextRefresh = Calendar.current.date(byAdding: .minute, value: 15, to: Date()) ?? Date().addingTimeInterval(900)
        completion(Timeline(entries: [entry], policy: .after(nextRefresh)))
    }
}

private struct WidgetBackgroundModifier<BackgroundContent: View>: ViewModifier {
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

struct MessagesWidgetEntryView: View {
    @Environment(\.widgetFamily) private var family
    let entry: MessagesWidgetEntry

    private var unread: Int {
        max(0, entry.snapshot.unreadSmsCount)
    }

    private var widgetDeepLink: URL {
        if entry.snapshot.latestOtpCode != nil && unread > 0 {
            return URL(string: "simplecallphone://otp")!
        }
        return URL(string: "simplecallphone://messages")!
    }

    var body: some View {
        switch family {
        case .accessoryCircular:
            lockScreenCircularView
        case .systemMedium:
            mediumWidgetView
        default:
            smallWidgetView
        }
    }

    // MARK: - Small Home Screen Icon + Live Unread Counter

    private var smallWidgetView: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack(alignment: .top) {
                ZStack {
                    RoundedRectangle(cornerRadius: 12, style: .continuous)
                        .fill(Color.white.opacity(0.22))
                        .frame(width: 44, height: 44)
                    Image(systemName: "message.fill")
                        .font(.system(size: 22, weight: .bold))
                        .foregroundColor(.white)
                }
                Spacer()
                if unread > 0 {
                    Text(unread > 99 ? "99+" : "\(unread)")
                        .font(.system(size: 14, weight: .bold))
                        .monospacedDigit()
                        .foregroundColor(.white)
                        .padding(.horizontal, 8)
                        .padding(.vertical, 3)
                        .background(Capsule().fill(Color(red: 1.0, green: 0.23, blue: 0.19)))
                } else {
                    Text("0")
                        .font(.system(size: 12, weight: .semibold))
                        .monospacedDigit()
                        .foregroundColor(.white.opacity(0.85))
                        .padding(.horizontal, 7)
                        .padding(.vertical, 3)
                        .background(Capsule().fill(Color.white.opacity(0.20)))
                }
            }

            Spacer(minLength: 0)

            Text("Messages")
                .font(.system(size: 16, weight: .bold))
                .foregroundColor(.white)

            if let otp = entry.snapshot.latestOtpCode, let brand = entry.snapshot.latestOtpBrand, !otp.isEmpty {
                HStack(spacing: 4) {
                    Image(systemName: "lock.shield.fill")
                        .font(.caption2)
                    Text("\(brand): \(otp)")
                        .font(.caption2.monospacedDigit().weight(.semibold))
                        .lineLimit(1)
                }
                .foregroundColor(.white.opacity(0.95))
            } else if let latest = entry.snapshot.recentPreviews.first {
                Text("\(latest.sender): \(latest.body)")
                    .font(.caption2)
                    .foregroundColor(.white.opacity(0.88))
                    .lineLimit(2)
            } else {
                Text(unread > 0 ? "\(unread) unread" : "No unread texts")
                    .font(.caption2)
                    .foregroundColor(.white.opacity(0.85))
            }
        }
        .padding(14)
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .leading)
        .modifier(WidgetBackgroundModifier(
            background: LinearGradient(
                colors: [
                    Color(red: 0.29, green: 0.86, blue: 0.43),
                    Color(red: 0.10, green: 0.67, blue: 0.28)
                ],
                startPoint: .topLeading,
                endPoint: .bottomTrailing
            )
        ))
        .widgetURL(widgetDeepLink)
    }

    // MARK: - Medium Home Screen Card (Unread Counter + Quick Compose + 2 Latest Texts)

    private var mediumWidgetView: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack(spacing: 8) {
                RoundedRectangle(cornerRadius: 8, style: .continuous)
                    .fill(
                        LinearGradient(
                            colors: [
                                Color(red: 0.30, green: 0.87, blue: 0.44),
                                Color(red: 0.12, green: 0.72, blue: 0.30)
                            ],
                            startPoint: .top,
                            endPoint: .bottom
                        )
                    )
                    .frame(width: 26, height: 26)
                    .overlay(
                        Image(systemName: "message.fill")
                            .font(.system(size: 13, weight: .bold))
                            .foregroundColor(.white)
                    )

                Text("Messages")
                    .font(.subheadline.weight(.bold))
                    .foregroundColor(.primary)

                if unread > 0 {
                    Text(unread > 99 ? "99+ unread" : "\(unread) unread")
                        .font(.caption2.monospacedDigit().weight(.bold))
                        .foregroundColor(.white)
                        .padding(.horizontal, 7)
                        .padding(.vertical, 2)
                        .background(Capsule().fill(Color(red: 1.0, green: 0.23, blue: 0.19)))
                }

                Spacer()

                Link(destination: URL(string: "simplecallphone://compose")!) {
                    Image(systemName: "square.and.pencil")
                        .font(.system(size: 14, weight: .semibold))
                        .foregroundColor(Color(red: 0.08, green: 0.56, blue: 0.26))
                        .frame(width: 28, height: 28)
                        .background(Circle().fill(Color(red: 0.20, green: 0.78, blue: 0.35).opacity(0.14)))
                }
            }

            if let otp = entry.snapshot.latestOtpCode, let brand = entry.snapshot.latestOtpBrand, !otp.isEmpty {
                Link(destination: URL(string: "simplecallphone://otp")!) {
                    HStack(spacing: 6) {
                        Image(systemName: "lock.shield.fill")
                            .font(.caption2.bold())
                        Text("\(brand) OTP:")
                            .font(.caption2.weight(.semibold))
                        Text(otp)
                            .font(.caption.monospacedDigit().weight(.bold))
                        Spacer()
                        Text("Open")
                            .font(.caption2.weight(.semibold))
                    }
                    .foregroundColor(Color(red: 0.05, green: 0.44, blue: 0.22))
                    .padding(.horizontal, 10)
                    .padding(.vertical, 5)
                    .background(RoundedRectangle(cornerRadius: 8).fill(Color(red: 0.20, green: 0.78, blue: 0.35).opacity(0.14)))
                }
            }

            let rows = Array(entry.snapshot.recentPreviews.prefix(entry.snapshot.latestOtpCode == nil ? 2 : 1))
            if rows.isEmpty {
                Spacer(minLength: 0)
                Text("Synced texts from your Actual phone will appear here.")
                    .font(.caption)
                    .foregroundColor(.secondary)
                Spacer(minLength: 0)
            } else {
                ForEach(rows) { row in
                    let encoded = row.address.addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed) ?? ""
                    Link(destination: URL(string: "simplecallphone://messages?to=\(encoded)")!) {
                        HStack(alignment: .center, spacing: 8) {
                            Circle()
                                .fill(row.otpCode != nil ? Color(red: 0.08, green: 0.56, blue: 0.30).opacity(0.16) : Color(red: 0.20, green: 0.78, blue: 0.35).opacity(0.16))
                                .frame(width: 28, height: 28)
                                .overlay(
                                    Image(systemName: row.otpCode != nil ? "key.fill" : (row.isOutgoing ? "arrow.up.right" : "arrow.down.left"))
                                        .font(.system(size: 11, weight: .bold))
                                        .foregroundColor(Color(red: 0.08, green: 0.50, blue: 0.24))
                                )
                            VStack(alignment: .leading, spacing: 1) {
                                HStack {
                                    Text(row.sender)
                                        .font(.caption.weight(.semibold))
                                        .foregroundColor(.primary)
                                        .lineLimit(1)
                                    Spacer()
                                    Text("SIM \(row.simSlot + 1)")
                                        .font(.system(size: 10))
                                        .foregroundColor(.secondary)
                                }
                                Text(row.body)
                                    .font(.caption2)
                                    .foregroundColor(.secondary)
                                    .lineLimit(1)
                            }
                        }
                    }
                }
            }
            Spacer(minLength: 0)
        }
        .padding(14)
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .leading)
        .modifier(WidgetBackgroundModifier(background: Color(.systemBackground)))
        .widgetURL(widgetDeepLink)
    }

    // MARK: - Lock Screen Circular Counter

    private var lockScreenCircularView: some View {
        ZStack {
            AccessoryWidgetBackground()
            VStack(spacing: 1) {
                Image(systemName: "message.fill")
                    .font(.system(size: 16, weight: .bold))
                Text(unread > 99 ? "99+" : "\(unread)")
                    .font(.system(size: 14, weight: .bold))
                    .monospacedDigit()
            }
        }
        .modifier(WidgetBackgroundModifier(background: Color.clear))
        .widgetURL(widgetDeepLink)
    }
}

struct MessagesWidget: Widget {
    let kind: String = "SimpleCallMessagesWidget"

    var body: some WidgetConfiguration {
        StaticConfiguration(kind: kind, provider: MessagesTimelineProvider()) { entry in
            MessagesWidgetEntryView(entry: entry)
        }
        .configurationDisplayName("Messages")
        .description("Green Messages icon with live unread SMS count and quick compose.")
        .supportedFamilies([.systemSmall, .systemMedium, .accessoryCircular])
    }
}

@main
struct MessagesWidgetMain {
    static func main() {
        #if compiler(>=6.0)
        if #available(iOSApplicationExtension 18.0, *) {
            MessagesWidgetBundle18.main()
            return
        }
        #endif
        if #available(iOSApplicationExtension 17.0, *) {
            MessagesWidgetBundle17.main()
        } else if #available(iOSApplicationExtension 16.2, *) {
            MessagesWidgetBundle16_2.main()
        } else {
            MessagesWidgetBundle16.main()
        }
    }
}

struct MessagesWidgetBundle16: WidgetBundle {
    var body: some Widget {
        MessagesWidget()
        AndroidAllControlsWidget()
    }
}

@available(iOS 16.2, *)
struct MessagesWidgetBundle16_2: WidgetBundle {
    var body: some Widget {
        MessagesWidget()
        AndroidAllControlsWidget()
        #if canImport(ActivityKit)
        AndroidDataLiveActivity()
        #endif
    }
}

@available(iOS 17.0, *)
struct MessagesWidgetBundle17: WidgetBundle {
    var body: some Widget {
        MessagesWidget()
        AndroidAllControlsWidget()
        AndroidSingleControlWidget()
        #if canImport(ActivityKit)
        AndroidDataLiveActivity()
        #endif
    }
}

#if compiler(>=6.0)
@available(iOS 18.0, *)
struct MessagesWidgetBundle18: WidgetBundle {
    var body: some Widget {
        MessagesWidget()
        AndroidAllControlsWidget()
        AndroidSingleControlWidget()
        #if canImport(ActivityKit)
        AndroidDataLiveActivity()
        #endif
        AndroidMobileDataControlWidget()
        AndroidDataSimSwitchControlWidget()
        AndroidDataSim1ControlWidget()
        AndroidDataSim2ControlWidget()
    }
}
#endif
