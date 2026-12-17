import SwiftUI
import UserNotifications

@main
struct FalconScaleApp: App {
    @UIApplicationDelegateAdaptor(AppDelegate.self) private var delegate
    @StateObject private var model = AppModel()
    @Environment(\.scenePhase) private var phase

    var body: some Scene {
        WindowGroup {
            HomeView()
                .environmentObject(model)
                .preferredColorScheme(.dark)
                .tint(Color(red: 0.06, green: 0.73, blue: 0.51))
                .onAppear {
                    delegate.model = model
                    model.requestNotifications()
                    model.configurePush()
                }
                // The QR code on the PC's Phones tab, scanned with the iPhone's camera.
                .onOpenURL { url in
                    if let link = PairLink.parse(url.absoluteString) { model.pairLink = link }
                }
        }
        .onChange(of: phase) { phase in
            if phase == .active {
                // Looking at the app is seeing the alert: no more reminders.
                UNUserNotificationCenter.current().removeAllDeliveredNotifications()
                model.startPolling()
            } else {
                model.stopPolling()
            }
        }
    }
}

final class AppDelegate: NSObject, UIApplicationDelegate, UNUserNotificationCenterDelegate {
    weak var model: AppModel?

    func application(_ application: UIApplication, didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]? = nil) -> Bool {
        UNUserNotificationCenter.current().delegate = self
        return true
    }

    /// With the app open, alerts still show and sound.
    func userNotificationCenter(_ center: UNUserNotificationCenter, willPresent notification: UNNotification, withCompletionHandler completionHandler: @escaping (UNNotificationPresentationOptions) -> Void) {
        completionHandler([.banner, .list, .sound])
    }

    /// A tapped alert opens the camera.
    func userNotificationCenter(_ center: UNUserNotificationCenter, didReceive response: UNNotificationResponse, withCompletionHandler completionHandler: @escaping () -> Void) {
        if response.notification.request.content.userInfo["openCamera"] as? Bool == true {
            Task { @MainActor in self.model?.openCamera = true }
        }
        completionHandler()
    }
}
