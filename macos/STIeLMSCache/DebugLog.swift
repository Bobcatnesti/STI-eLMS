import Foundation

/// In-app debug log: a 300-line ring buffer shown by "Debug log".
/// Disabled by default; every write is a no-op until the user turns
/// "Debug logging" on.
enum DebugLog {
    private static let maxLines = 300
    private static let lock = NSLock()
    private static var lines: [String] = []
    private static var _enabled = false

    private static let time: DateFormatter = {
        let formatter = DateFormatter()
        formatter.dateFormat = "HH:mm:ss"
        formatter.locale = Locale(identifier: "en_US_POSIX")
        return formatter
    }()

    static var enabled: Bool {
        get {
            lock.lock()
            defer { lock.unlock() }
            return _enabled
        }
        set {
            lock.lock()
            defer { lock.unlock() }
            _enabled = newValue
        }
    }

    // @autoclosure: the message is built only when logging is enabled.
    // Call sites interpolate URLs and counts, and with logging off (the
    // default) that work used to happen for nothing on every crawled page.
    static func d(_ message: @autoclosure () -> String) { add("D", message()) }
    static func w(_ message: @autoclosure () -> String) { add("W", message()) }
    static func e(_ message: @autoclosure () -> String) { add("E", message()) }

    private static func add(_ level: String, _ message: @autoclosure () -> String) {
        lock.lock()
        defer { lock.unlock() }
        guard _enabled else { return }
        let stamp = time.string(from: Date())
        lines.append("\(stamp) \(level) \(message())")
        if lines.count > maxLines {
            lines.removeFirst(lines.count - maxLines)
        }
    }

    static func dump() -> String {
        lock.lock()
        defer { lock.unlock() }
        return lines.joined(separator: "\n")
    }

    static func clear() {
        lock.lock()
        defer { lock.unlock() }
        lines.removeAll()
    }

    /// Log dump plus the state/settings block shown by the debug sheet.
    static func report() -> String {
        var text = dump()
        if text.isEmpty {
            text = "(no log entries yet)"
        }
        text += "\n\n--- state ---\n"
        text += "offline entries: \(OfflineStore.shared.count)\n"
        text += "offline bytes: \(OfflineStore.shared.bytes)\n"
        text += "offline limit: \(Settings.cacheLimitMb) MB\n"
        text += "debug logging: \(enabled)\n"
        text += "--- settings ---\n"
        text += "cache-first: \(Settings.cacheFirst)\n"
        text += "data saver: \(Settings.dataSaver)\n"
        text += "wifi only: \(Settings.wifiOnly)\n"
        text += "auto-crawl: \(Settings.autoCrawl)\n"
        for item in Settings.cacheItems {
            text += "\(item.label): \(Settings.bool(item.key, Settings.defaultFor(item.key)))\n"
        }
        return text
    }
}
