import Foundation
import BackgroundTasks
import UserNotifications
import UIKit

/// Checks GitHub Releases on launch and whenever the app returns to the foreground.
/// iOS suspends ordinary app timers in the background, so foreground checks are
/// the reliable fallback; local notifications are delivered when permission exists.
final class ReleaseUpdateChecker: NSObject, UNUserNotificationCenterDelegate {
    static let shared = ReleaseUpdateChecker()
    private let repository = "Bobcatnesti/STI-eLMS"
    private var timer: Timer?
    private let session: URLSession = .shared

    private override init() { super.init() }

    func start() {
        let center = UNUserNotificationCenter.current()
        center.delegate = self
        center.requestAuthorization(options: [.alert, .sound]) { _, _ in
            self.check()
        }
        timer?.invalidate()
        timer = Timer.scheduledTimer(withTimeInterval: 12 * 60 * 60, repeats: true) { [weak self] _ in
            self?.check()
        }
    }

    // GitHub latest vs bundle tag; one local notification per tag; completion reports success.
    func check(completion: ((Bool) -> Void)? = nil) {
        guard let url = URL(string: "https://api.github.com/repos/\(repository)/releases/latest") else {
            completion?(false)
            return
        }
        var request = URLRequest(url: url)
        request.timeoutInterval = 12
        request.setValue("application/vnd.github+json", forHTTPHeaderField: "Accept")
        request.setValue("STI-eLMS-UpdateChecker", forHTTPHeaderField: "User-Agent")

        session.dataTask(with: request) { data, response, error in
            guard error == nil, let http = response as? HTTPURLResponse,
                  http.statusCode == 200, let data,
                  let release = try? JSONDecoder().decode(GitHubRelease.self, from: data),
                  !release.tag_name.isEmpty else {
                completion?(false)
                return
            }
            let current = Bundle.main.infoDictionary?["STIElMSReleaseTag"] as? String
                ?? Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String
                ?? "0.0.0"
            guard Self.compare(release.tag_name, current) > 0 else {
                completion?(true)
                return
            }

            let key = "STIeLMS.lastNotifiedRelease"
            guard UserDefaults.standard.string(forKey: key) != release.tag_name else {
                completion?(true)
                return
            }
            UNUserNotificationCenter.current().getNotificationSettings { settings in
                guard settings.authorizationStatus == .authorized
                        || settings.authorizationStatus == .provisional else {
                    // Network check succeeded; notification delivery is simply disabled.
                    completion?(true)
                    return
                }
                let content = UNMutableNotificationContent()
                content.title = "STI eLMS update available"
                content.body = "\(release.name ?? release.tag_name) is now available. Tap to read the release notes and download the right build."
                content.sound = .default
                content.userInfo = ["releaseURL": release.html_url]
                let notice = UNNotificationRequest(
                    identifier: "stielms-release-\(release.tag_name)",
                    content: content,
                    trigger: nil)
                UNUserNotificationCenter.current().add(notice) { error in
                    if error == nil {
                        UserDefaults.standard.set(release.tag_name, forKey: key)
                    }
                    completion?(error == nil)
                }
            }
        }.resume()
    }

    private struct GitHubRelease: Decodable {
        let tag_name: String
        let html_url: String
        let name: String?
    }

    private static func compare(_ lhs: String, _ rhs: String) -> Int {
        func parts(_ value: String) -> [Int] {
            value.drop(while: { !$0.isNumber })
                .split(whereSeparator: { !$0.isNumber })
                .compactMap { Int($0) }
        }
        let a = parts(lhs), b = parts(rhs)
        for index in 0..<max(a.count, b.count) {
            let av = index < a.count ? a[index] : 0
            let bv = index < b.count ? b[index] : 0
            if av != bv { return av < bv ? -1 : 1 }
        }
        return 0
    }

    func userNotificationCenter(_ center: UNUserNotificationCenter,
                                willPresent notification: UNNotification,
                                withCompletionHandler completionHandler: @escaping (UNNotificationPresentationOptions) -> Void) {
        completionHandler([.banner, .sound, .list])
    }

    func userNotificationCenter(_ center: UNUserNotificationCenter,
                                didReceive response: UNNotificationResponse,
                                withCompletionHandler completionHandler: @escaping () -> Void) {
        if let raw = response.notification.request.content.userInfo["releaseURL"] as? String,
           let url = URL(string: raw) {
            DispatchQueue.main.async { UIApplication.shared.open(url) }
        }
        completionHandler()
    }
}

final class AppLifecycleDelegate: NSObject, UIApplicationDelegate {
    private let refreshTaskIdentifier = "ph.sti.elmscache.release-refresh"

    func application(_ application: UIApplication,
                     didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]? = nil) -> Bool {
        // Register before launch completes, as required by BGTaskScheduler.
        BGTaskScheduler.shared.register(forTaskWithIdentifier: refreshTaskIdentifier,
                                        using: nil) { [weak self] task in
            guard let self, let refreshTask = task as? BGAppRefreshTask else {
                task.setTaskCompleted(success: false)
                return
            }
            self.handleAppRefresh(refreshTask)
        }
        ReleaseUpdateChecker.shared.start()
        scheduleAppRefresh()
        return true
    }

    func applicationDidBecomeActive(_ application: UIApplication) {
        ReleaseUpdateChecker.shared.check()
        scheduleAppRefresh()
    }

    private func scheduleAppRefresh() {
        let request = BGAppRefreshTaskRequest(identifier: refreshTaskIdentifier)
        request.earliestBeginDate = Date(timeIntervalSinceNow: 12 * 60 * 60)
        do {
            try BGTaskScheduler.shared.submit(request)
        } catch {
            // The OS may decline scheduling (for example, when background
            // refresh is disabled). Foreground checks remain active.
        }
    }

    // BGAppRefresh handler: reschedule, check, complete exactly once.
    private func handleAppRefresh(_ task: BGAppRefreshTask) {
        // Resubmit first so a completed or expired task does not stop future checks.
        scheduleAppRefresh()

        let lock = NSLock()
        var didFinish = false
        let finish: (Bool) -> Void = { success in
            lock.lock()
            let shouldFinish = !didFinish
            didFinish = true
            lock.unlock()
            if shouldFinish {
                task.setTaskCompleted(success: success)
            }
        }
        task.expirationHandler = {
            finish(false)
        }
        ReleaseUpdateChecker.shared.check(completion: finish)
    }
}
