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

    /// "312.4 MB" / "512 KB": the suffix shown on the "What to cache" menu
    /// entries, formatted like the Android app.
    static func formatSize(_ bytes: Int64) -> String {
        if bytes >= 1024 * 1024 {
            return String(format: "%.1f MB", Double(bytes) / (1024.0 * 1024.0))
        }
        if bytes >= 1024 {
            return "\(bytes / 1024) KB"
        }
        return "\(max(0, bytes)) B"
    }

    /// Which "What to cache" entry a stored URL belongs to: the MIME type
    /// decides for assets, the URL path for page types. Mirrors the Android
    /// app's cacheKeyFor, so an entry lands in the same category on every
    /// platform.
    static func cacheKeyFor(_ url: String, _ mime: String) -> String {
        let m = mime.lowercased()
        if m.contains("html") || m.contains("xml") || m.contains("json") {
            var path = url.lowercased()
            if let parsed = URL(string: url) {
                path = parsed.path.lowercased()
            }
            if path.contains("/inbox") || path.contains("/message") { return "cache_messages" }
            if path.contains("/notification") { return "cache_notifications" }
            if path.contains("to_do") || path.contains("todo") { return "cache_todo" }
            if path.contains("calendar") { return "cache_calendar" }
            if path.contains("/files/") || path.contains("/uploads/")
                || path.contains("/download") || path.contains("/documents/") {
                return "cache_files"
            }
            if path.contains("/student_") || path.contains("/course") || path.contains("dashboard") {
                return "cache_enrolled"
            }
            return "cache_other_pages"
        }
        if m.hasPrefix("image/") { return "cache_images" }
        if m.contains("css") || m.contains("font") || m.contains("woff") { return "cache_styles" }
        if m.contains("javascript") { return "cache_scripts" }
        if m.hasPrefix("video/") { return "cache_video" }
        if m.hasPrefix("audio/") { return "cache_audio" }
        if m.contains("pdf") { return "cache_pdf" }
        return "cache_docs"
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

    /// Auto-crawl starts off: a fresh install never crawls on its own, the
    /// user turns it on from the menu. A stored choice always wins.
    static var autoCrawl: Bool {
        get { bool("auto_crawl", false) }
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

    /// Last "What to cache" usage scan. The scan walks the whole offline
    /// index, and SwiftUI rebuilds the menu content on every body update
    /// (once per crawled page while a crawl runs), so the result is reused
    /// for a short interval instead of rescanning each time.
    private var usageCache: (time: Date, values: [String: Int64])?
    private static let usageCacheLifetime: TimeInterval = 2

    func invalidateUsageCache() {
        usageCache = nil
    }

    /// Stored bytes per "What to cache" key, for the menu labels.
    func storedBytesByKey() -> [String: Int64] {
        if let cache = usageCache,
           Date().timeIntervalSince(cache.time) < Self.usageCacheLifetime {
            return cache.values
        }
        var usage: [String: Int64] = [:]
        OfflineStore.shared.visitEntries { url, mime, size in
            usage[Settings.cacheKeyFor(url, mime), default: 0] += size
        }
        usageCache = (Date(), usage)
        return usage
    }

    /// Stored bytes for one "What to cache" key. Reuses the memoized scan:
    /// the menu just computed it, and a second full walk of the index for a
    /// single key is pure waste (the deletion re-checks the entries anyway).
    func storedBytes(for key: String) -> Int64 {
        storedBytesByKey()[key] ?? 0
    }

    /// Applies a new limit to the store immediately (evicts if needed).
    func setCacheLimit(_ mb: Int) {
        Settings.cacheLimitMb = mb
        invalidateUsageCache()
        // Evicting scans the whole index and deletes files: keep it off the
        // main thread (A2-11).
        DispatchQueue.global(qos: .utility).async {
            OfflineStore.shared.applyLimit()
        }
    }
}
