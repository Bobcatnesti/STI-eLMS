import Foundation
import Combine

/// One entry of the "What to cache" menu.
struct CacheItem: Identifiable {
    let key: String
    let label: String
    var id: String { key }
}

/// UserDefaults-backed preferences. Keys match the Android and Windows apps.
enum Settings {
    private static var defaults: UserDefaults { UserDefaults.standard }

    static let cacheItems: [CacheItem] = [
        CacheItem(key: "cache_enrolled", label: "Enrolled course"),
        CacheItem(key: "cache_finished", label: "Finished course"),
        CacheItem(key: "cache_messages", label: "Messages"),
        CacheItem(key: "cache_notifications", label: "Notifications"),
        CacheItem(key: "cache_todo", label: "To-do"),
        CacheItem(key: "cache_calendar", label: "Calendar"),
        CacheItem(key: "cache_files", label: "Files and uploads"),
        CacheItem(key: "cache_other_pages", label: "Other pages"),
        CacheItem(key: "cache_images", label: "Images"),
        CacheItem(key: "cache_styles", label: "Styles"),
        CacheItem(key: "cache_scripts", label: "Scripts"),
        CacheItem(key: "cache_docs", label: "Documents"),
        CacheItem(key: "cache_pdf", label: "PDF"),
        CacheItem(key: "cache_video", label: "Video"),
        CacheItem(key: "cache_audio", label: "Audio"),
        CacheItem(key: "cache_large_files", label: "Large files (over 10 MB)")
    ]

    /// Everything is on by default except "Finished course", matching Windows.
    static func defaultFor(_ key: String) -> Bool {
        key != "cache_finished"
    }

    static func bool(_ key: String, _ fallback: Bool) -> Bool {
        guard defaults.object(forKey: key) != nil else { return fallback }
        return defaults.bool(forKey: key)
    }

    static func setBool(_ key: String, _ value: Bool) {
        defaults.set(value, forKey: key)
    }

    static func int(_ key: String, _ fallback: Int) -> Int {
        guard defaults.object(forKey: key) != nil else { return fallback }
        return defaults.integer(forKey: key)
    }

    static func setInt(_ key: String, _ value: Int) {
        defaults.set(value, forKey: key)
    }

    static var cacheFirst: Bool {
        get { bool("cache_first", false) }
        set { setBool("cache_first", newValue) }
    }

    /// "Data saver" is stored under `block_images` like on Android/Windows.
    static var dataSaver: Bool {
        get { bool("block_images", false) }
        set { setBool("block_images", newValue) }
    }

    static var wifiOnly: Bool {
        get { bool("wifi_only", true) }
        set { setBool("wifi_only", newValue) }
    }

    static var autoCrawl: Bool {
        get { bool("auto_crawl", true) }
        set { setBool("auto_crawl", newValue) }
    }

    static var debugEnabled: Bool {
        get { bool("debug_log", false) }
        set { setBool("debug_log", newValue) }
    }

    static var cacheLimitMb: Int {
        get { int("cache_limit_mb", 500) }
        set { setInt("cache_limit_mb", newValue) }
    }

    /// eLMS account the cache belongs to, remembered after each dashboard
    /// load. A different id means another account signed in on this install.
    static var lastUserId: String {
        get { defaults.string(forKey: "last_user_id") ?? "" }
        set { defaults.set(newValue, forKey: "last_user_id") }
    }
}

/// Observable mirror of `Settings` for the SwiftUI menus. Every change is
/// written straight back to UserDefaults, so the crawler (which reads
/// `Settings` live) sees it immediately.
final class AppModel: ObservableObject {
    @Published var cacheFirst: Bool = Settings.cacheFirst {
        didSet { Settings.cacheFirst = cacheFirst }
    }

    @Published var dataSaver: Bool = Settings.dataSaver {
        didSet { Settings.dataSaver = dataSaver }
    }

    @Published var wifiOnly: Bool = Settings.wifiOnly {
        didSet { Settings.wifiOnly = wifiOnly }
    }

    @Published var autoCrawl: Bool = Settings.autoCrawl {
        didSet { Settings.autoCrawl = autoCrawl }
    }

    @Published var debugEnabled: Bool = Settings.debugEnabled {
        didSet {
            Settings.debugEnabled = debugEnabled
            DebugLog.enabled = debugEnabled
        }
    }

    @Published private(set) var cacheItems: [String: Bool] = {
        var values: [String: Bool] = [:]
        for item in Settings.cacheItems {
            values[item.key] = Settings.bool(item.key, Settings.defaultFor(item.key))
        }
        return values
    }()

    func cacheItem(_ key: String) -> Bool {
        cacheItems[key] ?? Settings.defaultFor(key)
    }

    func setCacheItem(_ key: String, _ value: Bool) {
        cacheItems[key] = value
        Settings.setBool(key, value)
    }

    /// Applies a new limit to the store immediately (evicts if needed).
    func setCacheLimit(_ mb: Int) {
        Settings.cacheLimitMb = mb
        // Evicting scans the whole index and deletes files: keep it off the
        // main thread (A2-11).
        DispatchQueue.global(qos: .utility).async {
            OfflineStore.shared.applyLimit()
        }
    }
}
