import SwiftUI
import UIKit

extension Notification.Name {
    static let trrnQuickAction = Notification.Name("trrnQuickAction")
}

final class ActorSceneDelegate: NSObject, UIWindowSceneDelegate {
    func scene(
        _ scene: UIScene,
        willConnectTo session: UISceneSession,
        options connectionOptions: UIScene.ConnectionOptions
    ) {
        if let shortcut = connectionOptions.shortcutItem {
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.15) {
                NotificationCenter.default.post(name: .trrnQuickAction, object: shortcut.type)
            }
        }
    }

    func windowScene(
        _ windowScene: UIWindowScene,
        performActionFor shortcutItem: UIApplicationShortcutItem,
        completionHandler: @escaping (Bool) -> Void
    ) {
        NotificationCenter.default.post(name: .trrnQuickAction, object: shortcutItem.type)
        completionHandler(true)
    }
}

final class ActorAppDelegate: NSObject, UIApplicationDelegate {
    func application(
        _ application: UIApplication,
        configurationForConnecting connectingSceneSession: UISceneSession,
        options: UIScene.ConnectionOptions
    ) -> UISceneConfiguration {
        let config = UISceneConfiguration(name: nil, sessionRole: connectingSceneSession.role)
        config.delegateClass = ActorSceneDelegate.self
        return config
    }
}

@main
struct SimpleCallActorApp: App {
    @UIApplicationDelegateAdaptor(ActorAppDelegate.self) private var appDelegate
    @StateObject private var client = ActorClient()
    @Environment(\.scenePhase) private var scenePhase

    var body: some Scene {
        WindowGroup {
            ActorRootView(client: client)
                .frame(maxWidth: .infinity, maxHeight: .infinity)
                .preferredColorScheme(client.isInCall ? .dark : client.appThemeMode.colorScheme)
                .tint(client.appAccentTheme.color)
                .onOpenURL { url in
                    client.handleIncomingUrl(url)
                }
                .onReceive(NotificationCenter.default.publisher(for: .trrnQuickAction)) { note in
                    if let actionType = note.object as? String {
                        client.handleQuickAction(actionType)
                    }
                }
                .onChange(of: scenePhase) { nextPhase in
                    if nextPhase == .active {
                        client.handleAppBecameActive()
                    }
                }
        }
    }
}
