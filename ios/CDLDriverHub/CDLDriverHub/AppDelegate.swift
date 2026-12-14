import UIKit
import UserNotifications

extension Notification.Name {
    static let cdlOpenRoadAlerts = Notification.Name("cdlOpenRoadAlerts")
}

final class AppDelegate: NSObject, UIApplicationDelegate, UNUserNotificationCenterDelegate {
    private let openAlertsKey = "cdl_open_alerts"

    func application(
        _ application: UIApplication,
        didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]? = nil
    ) -> Bool {
        let notifications = UNUserNotificationCenter.current()
        notifications.delegate = self
        notifications.requestAuthorization(options: [.alert, .sound, .badge]) { granted, _ in
            guard granted else { return }
            DispatchQueue.main.async {
                application.registerForRemoteNotifications()
            }
        }

        LocationPermissionManager.shared.resumeBackgroundTrackingIfAuthorized()
        return true
    }

    func applicationDidBecomeActive(_ application: UIApplication) {
        // APNs may have failed while offline on first launch, or the user may
        // have enabled notifications later in Settings. Retry on foreground.
        UNUserNotificationCenter.current().getNotificationSettings { settings in
            let enabled: Bool
            switch settings.authorizationStatus {
            case .authorized, .provisional, .ephemeral:
                enabled = true
            default:
                enabled = false
            }
            guard enabled else { return }
            DispatchQueue.main.async {
                application.registerForRemoteNotifications()
            }
        }
    }

    func application(
        _ application: UIApplication,
        didRegisterForRemoteNotificationsWithDeviceToken deviceToken: Data
    ) {
        let token = deviceToken.map { String(format: "%02.2hhx", $0) }.joined()
        MobileDeviceApi.registerPushToken(token)
    }

    func application(
        _ application: UIApplication,
        didFailToRegisterForRemoteNotificationsWithError error: Error
    ) {
        print("APNs registration failed: \(error.localizedDescription)")
    }

    func userNotificationCenter(
        _ center: UNUserNotificationCenter,
        willPresent notification: UNNotification,
        withCompletionHandler completionHandler: @escaping (UNNotificationPresentationOptions) -> Void
    ) {
        if notification.request.content.userInfo["kind"] as? String == "device_migration" {
            MobileDeviceApi.confirmMigration(notification.request.content.userInfo)
            completionHandler([])
            return
        }
        completionHandler([.banner, .sound, .badge])
    }

    func userNotificationCenter(
        _ center: UNUserNotificationCenter,
        didReceive response: UNNotificationResponse,
        withCompletionHandler completionHandler: @escaping () -> Void
    ) {
        if response.notification.request.content.userInfo["kind"] as? String == "device_migration" {
            MobileDeviceApi.confirmMigration(response.notification.request.content.userInfo)
            completionHandler()
            return
        }
        UserDefaults.standard.set(true, forKey: openAlertsKey)
        NotificationCenter.default.post(name: .cdlOpenRoadAlerts, object: nil)
        completionHandler()
    }
}
