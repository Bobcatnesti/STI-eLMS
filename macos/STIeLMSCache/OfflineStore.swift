import Foundation
import CryptoKit

struct OfflineEntry {
    var file: String
    var mime: String
    var time: Int64
    var size: Int64
    var keepClass: Int
}

/// Disk store for crawled pages/assets plus a TSV index
/// (url \t file \t mime \t time \t size \t keepClass - same format as the
/// Android and Windows apps). Files live in
/// Application Support/STIeLMSCache/offline-cache with SHA1 names.
/// Thread-safe: the crawler writes from its worker threads while the UI
/// reads from the main thread.
final class OfflineStore {
    static let shared = OfflineStore()

    private let lock = NSLock()
    private let dir: URL
    private let indexPath: URL
    private var index: [String: OfflineEntry] = [:]
    private var totalSize: Int64 = 0
    private var loaded = false

    private init() {
        let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
            ?? FileManager.default.temporaryDirectory
        dir = base
            .appendingPathComponent("STIeLMSCache", isDirectory: true)
            .appendingPathComponent("offline-cache", isDirectory: true)
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        indexPath = dir.appendingPathComponent("index.tsv")
    }

    var limitBytes: Int64 {
        Int64(max(1, Settings.cacheLimitMb)) * 1024 * 1024
    }

    // MARK: - Locked helpers

    /// Takes the lock once and makes sure the index has been parsed.
    private func withLock<T>(_ body: () -> T) -> T {
        lock.lock()
        defer { lock.unlock() }
        ensureLoaded()
        return body()
    }

    private func ensureLoaded() {
        if loaded { return }
        loaded = true
        guard let text = try? String(contentsOf: indexPath, encoding: .utf8) else { return }
        for line in text.split(separator: "\n", omittingEmptySubsequences: true) {
            let parts = line.split(separator: "\t", omittingEmptySubsequences: false).map { String($0) }
            guard parts.count >= 5,
                  let time = Int64(parts[3]),
                  let size = Int64(parts[4]) else { continue }
            let keepClass = parts.count > 5 ? (Int(parts[5]) ?? 0) : 0
            let entry = OfflineEntry(file: parts[1], mime: parts[2], time: time, size: size, keepClass: keepClass)
            if let old = index[parts[0]] {
                totalSize -= old.size
            }
            index[parts[0]] = entry
            totalSize += entry.size
        }
    }

    // MARK: - Reads

    func has(_ url: String) -> Bool {
        withLock {
            guard let entry = index[url] else { return false }
            return FileManager.default.fileExists(atPath: dir.appendingPathComponent(entry.file).path)
        }
    }

    var count: Int {
        withLock { index.count }
    }

    var bytes: Int64 {
        withLock { totalSize }
    }

    func mimeOf(_ url: String) -> String? {
        withLock { index[url]?.mime }
    }

    func fileURL(for url: String) -> URL? {
        withLock {
            guard let entry = index[url] else { return nil }
            let file = dir.appendingPathComponent(entry.file)
            return FileManager.default.fileExists(atPath: file.path) ? file : nil
        }
    }

    func read(_ url: String) -> Data? {
        withLock {
            guard let entry = index[url] else { return nil }
            return try? Data(contentsOf: dir.appendingPathComponent(entry.file))
        }
    }

    /// Writes the cached bytes to a temp file with a usable extension so
    /// WKWebView can display it with `loadFileURL`. Tries the exact URL, then
    /// the URL without its fragment. The previous preview of the same URL is
    /// replaced, and the directory is capped, so previews do not pile up
    /// during a session (A2-12). Disk I/O: call it off the main thread.
    func previewFileURL(for url: String) -> URL? {
        var candidates = [url]
        if let hash = url.firstIndex(of: "#") {
            candidates.append(String(url[..<hash]))
        }
        for candidate in candidates {
            guard let mime = mimeOf(candidate), let data = read(candidate) else { continue }
            let ext = Self.extensionFor(mime: mime, url: candidate)
            let name = Self.sha1(candidate)
            // File maintenance is serialized with clearPreviewFiles() and
            // other previews (C3A-07); the store lock is not held here.
            return Self.previewQueue.sync {
                let previewDir = Self.previewDirectory
                try? FileManager.default.createDirectory(
                    at: previewDir, withIntermediateDirectories: true)
                Self.removePreviewFiles(in: previewDir, named: name)
                let file = previewDir.appendingPathComponent(name).appendingPathExtension(ext)
                do {
                    try data.write(to: file, options: .atomic)
                    Self.prunePreviewFiles(in: previewDir)
                    return file
                } catch {
                    return nil
                }
            }
        }
        return nil
    }

    // MARK: - Writes

    /// Stores one response. Returns false when it was too big or could not
    /// be written.
    @discardableResult
    func put(url: String, mime: String, data: Data, keepClass: Int) -> Bool {
        withLock {
            if Int64(data.count) > limitBytes {
                return false
            }
            let name = Self.sha1(url)
            do {
                try data.write(to: dir.appendingPathComponent(name), options: .atomic)
            } catch {
                return false
            }
            if let old = index[url] {
                totalSize -= old.size
            }
            let entry = OfflineEntry(
                file: name,
                mime: mime,
                time: Int64(Date().timeIntervalSince1970 * 1000),
                size: Int64(data.count),
                keepClass: keepClass
            )
            index[url] = entry
            totalSize += entry.size
            let evicted = evictIfNeeded()
            // Only index entries that survived eviction: appending a line for
            // an entry evicted in this same call would resurrect a file that
            // no longer exists on the next load (A2-13).
            if index[url] != nil {
                appendIndex(url, entry)
            }
            if evicted {
                compactIndex()
            }
            return true
        }
    }

    /// Evicts lowest keep-class, then oldest, until the store fits the limit.
    private func evictIfNeeded() -> Bool {
        if totalSize <= limitBytes { return false }
        let victims = index.sorted { a, b in
            if a.value.keepClass != b.value.keepClass {
                return a.value.keepClass < b.value.keepClass
            }
            return a.value.time < b.value.time
        }
        for (url, entry) in victims {
            if totalSize <= limitBytes { break }
            index.removeValue(forKey: url)
            try? FileManager.default.removeItem(at: dir.appendingPathComponent(entry.file))
            totalSize -= entry.size
        }
        return true
    }

    private func appendIndex(_ url: String, _ entry: OfflineEntry) {
        guard let data = Self.indexLine(url, entry).data(using: .utf8) else { return }
        if let handle = try? FileHandle(forWritingTo: indexPath) {
            defer { try? handle.close() }
            _ = try? handle.seekToEnd()
            try? handle.write(contentsOf: data)
        } else {
            try? data.write(to: indexPath, options: .atomic)
        }
    }

    private func compactIndex() {
        var text = ""
        for (url, entry) in index {
            text += Self.indexLine(url, entry)
        }
        try? text.write(to: indexPath, atomically: true, encoding: .utf8)
    }

    private static func indexLine(_ url: String, _ entry: OfflineEntry) -> String {
        "\(url)\t\(entry.file)\t\(entry.mime)\t\(entry.time)\t\(entry.size)\t\(entry.keepClass)\n"
    }

    /// Applies the current `cache_limit_mb` (evicts immediately if needed).
    func applyLimit() {
        withLock {
            if evictIfNeeded() {
                compactIndex()
            }
        }
    }

    func clear() {
        withLock {
            index.removeAll()
            totalSize = 0
            let files = (try? FileManager.default.contentsOfDirectory(
                at: dir, includingPropertiesForKeys: nil)) ?? []
            for file in files {
                try? FileManager.default.removeItem(at: file)
            }
        }
        clearPreviewFiles()
    }

    /// Deletes the temporary files written for offline previews. Called when
    /// the cache is cleared and once at launch, so they never pile up.
    func clearPreviewFiles() {
        Self.previewQueue.sync {
            try? FileManager.default.removeItem(at: Self.previewDirectory)
        }
    }

    /// Serializes preview file maintenance (remove/write/prune) with clear()
    /// and with other previews running on the utility queue (C3A-07).
    private static let previewQueue = DispatchQueue(label: "STIeLMSCache.preview")

    /// At most this many preview files are kept (A2-12).
    private static let maxPreviewFiles = 32

    /// Deletes every preview file of one URL (the extension can change when
    /// the MIME type changes, so match the SHA1 base name, not the full name).
    private static func removePreviewFiles(in dir: URL, named name: String) {
        guard let files = try? FileManager.default.contentsOfDirectory(
            at: dir, includingPropertiesForKeys: nil) else { return }
        for file in files where file.deletingPathExtension().lastPathComponent == name {
            try? FileManager.default.removeItem(at: file)
        }
    }

    /// Keeps only the newest `maxPreviewFiles` previews.
    private static func prunePreviewFiles(in dir: URL) {
        guard let files = try? FileManager.default.contentsOfDirectory(
            at: dir, includingPropertiesForKeys: [.contentModificationDateKey]),
            files.count > maxPreviewFiles else { return }
        let sorted = files.sorted { a, b in
            let dateA = (try? a.resourceValues(forKeys: [.contentModificationDateKey]))?
                .contentModificationDate ?? .distantPast
            let dateB = (try? b.resourceValues(forKeys: [.contentModificationDateKey]))?
                .contentModificationDate ?? .distantPast
            return dateA < dateB
        }
        for file in sorted.dropLast(maxPreviewFiles) {
            try? FileManager.default.removeItem(at: file)
        }
    }

    // MARK: - Helpers

    private static var previewDirectory: URL {
        FileManager.default.temporaryDirectory
            .appendingPathComponent("STIeLMSCache-preview", isDirectory: true)
    }

    private static func sha1(_ text: String) -> String {
        let digest = Insecure.SHA1.hash(data: Data(text.utf8))
        var result = ""
        result.reserveCapacity(40)
        for byte in digest {
            result += String(format: "%02x", Int(byte))
        }
        return result
    }

    private static func extensionFor(mime: String, url: String) -> String {
        let mime = mime.lowercased()
        if mime.contains("html") { return "html" }
        if mime.contains("css") { return "css" }
        if mime.contains("javascript") { return "js" }
        if mime.contains("json") { return "json" }
        if mime.contains("svg") { return "svg" }
        if mime.contains("xml") { return "xml" }
        if mime.contains("pdf") { return "pdf" }
        if mime.hasPrefix("image/") {
            let subtype = mime.dropFirst("image/".count).split(separator: "+").first.map { String($0) } ?? "img"
            return subtype == "jpeg" ? "jpg" : subtype
        }
        if let pathExtension = URL(string: url)?.pathExtension, !pathExtension.isEmpty {
            return pathExtension
        }
        return "txt"
    }
}
