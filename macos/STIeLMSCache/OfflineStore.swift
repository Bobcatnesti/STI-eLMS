import Foundation
import CryptoKit

struct OfflineEntry {
    var file: String
    var mime: String
    var time: Int64
    var size: Int64
    var keepClass: Int
    /// Stored encoding of the payload file: 0 = raw, 1 = legacy compressed
    /// (gzip on Linux, Compression/zlib here - still what this app writes),
    /// 2 = zstd + eLMS dictionary (written by the Linux, Android and Windows
    /// apps; not readable here). read(_:) returns plain bytes.
    var encoding: Int = 0
}

/// Disk store for crawled pages/assets plus a TSV index
/// (url \t file \t mime \t time \t size \t keepClass [\t encoding] - same
/// format as the Android, Windows and Linux apps; old lines without the
/// trailing column stored plain bytes, 1 is the legacy compressed encoding,
/// 2 is zstd). Files live in
/// Application Support/STIeLMSCache/offline-cache and are named by the SHA1
/// of their stored bytes, so identical content is stored once and shared.
/// Thread-safe: the crawler writes from its worker threads while the UI
/// reads from the main thread.
final class OfflineStore {
    static let shared = OfflineStore()

    /// Entries older than this are evicted first when space is needed.
    /// Nothing is deleted on a timer: the TTL only reorders eviction.
    static let ttlMs: Int64 = 30 * 24 * 60 * 60 * 1000

    private let lock = NSLock()
    private let dir: URL
    private let indexPath: URL
    private var index: [String: OfflineEntry] = [:]
    /// Payload files are content-addressed, so several URLs can reference
    /// the same file: file name -> reference count.
    private var fileRefs: [String: Int] = [:]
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
        // Clamp before scaling: a corrupt defaults value (the slider writes
        // 100...8000) must not overflow the multiplication and trap.
        Int64(min(max(1, Settings.cacheLimitMb), 1_000_000)) * 1024 * 1024
    }

    /// Loads the index now on the calling thread. Called on a worker at
    /// launch so the first store access does not parse the index on the main
    /// thread (the menu labels read the store on every body update).
    func preload() {
        withLock {}
    }

    // MARK: - Locked helpers

    /// Takes the lock once and makes sure the index has been parsed.
    private func withLock<T>(_ body: () -> T) -> T {
        lock.lock()
        defer { lock.unlock() }
        ensureLoaded()
        return body()
    }

    // Lazy one-shot index replay (last write wins), refcount rebuild, orphan GC.
    private func ensureLoaded() {
        if loaded { return }
        loaded = true
        // Lossy decode: a line truncated by a crash (possibly mid-UTF-8) must
        // not discard the whole index - String(contentsOf:encoding:) throws on
        // the first invalid byte and every entry would look gone.
        guard let data = try? Data(contentsOf: indexPath) else { return }
        let text = String(decoding: data, as: UTF8.self)
        for rawLine in text.split(separator: "\n", omittingEmptySubsequences: true) {
            // A Windows-written index ends its lines with CRLF. The stray \r
            // would cling to the last field, so Int() would fail and
            // keepClass/encoding would silently fall back to 0: strip it
            // before splitting the fields.
            let line = rawLine.last == "\r" ? rawLine.dropLast() : rawLine
            let parts = line.split(separator: "\t", omittingEmptySubsequences: false).map { String($0) }
            guard parts.count >= 5,
                  Self.isPayloadName(parts[1]),
                  let time = Int64(parts[3]),
                  let size = Int64(parts[4]) else { continue }
            let keepClass = parts.count > 5 ? (Int(parts[5]) ?? 0) : 0
            // Old index lines have no encoding column: they stored plain
            // bytes. 1 is legacy gzip, 2 is zstd (Linux, Android, Windows).
            let encoding = parts.count > 6 ? (Int(parts[6]) ?? 0) : 0
            let entry = OfflineEntry(file: parts[1], mime: parts[2], time: time,
                                     size: size, keepClass: keepClass,
                                     encoding: encoding)
            if let old = index[parts[0]] {
                totalSize -= old.size
            }
            index[parts[0]] = entry
            totalSize += entry.size
        }
        // Count references only after the whole index is parsed: counting
        // line by line could transiently hit zero for a shared file that a
        // later line still references.
        for entry in index.values {
            fileRefs[entry.file, default: 0] += 1
        }
        // Payload files are content-addressed and only reachable through the
        // index, so anything unreferenced is an orphan (a crash between
        // writing a file and appending its index line) that would otherwise
        // take disk space forever. This runs under the store lock: no index
        // entry is being added right now. A payload that a concurrent put
        // wrote outside the lock but has not indexed yet may be swept here;
        // put re-creates it when it takes the lock.
        // Names only: building a URL object for every payload file (there can
        // be tens of thousands) was pure allocation - a URL is only needed
        // for the rare orphan that is actually deleted.
        if let names = try? FileManager.default.contentsOfDirectory(atPath: dir.path) {
            for name in names where name != "index.tsv" && fileRefs[name] == nil {
                try? FileManager.default.removeItem(atPath: dir.appendingPathComponent(name).path)
            }
        }
    }

    /// Hex digits of a payload name, plus their complement. Hoisted: building
    /// both sets for every parsed index line was pure allocation.
    private static let payloadNameHex =
        CharacterSet(charactersIn: "0123456789abcdefABCDEF")
    private static let payloadNameNonHex = payloadNameHex.inverted

    /// Payload files are named by the SHA1 of their stored bytes. A corrupt
    /// or hostile index line must never make the store read or delete a file
    /// outside its directory (the Windows store applies the same rule).
    private static func isPayloadName(_ name: String) -> Bool {
        name.count == 40 && name.rangeOfCharacter(from: payloadNameNonHex) == nil
    }

    /// Drops one reference to a stored file. Content-addressed files are
    /// shared, so only the last reference deletes it.
    private func releaseFile(_ file: String) {
        let refs = fileRefs[file] ?? 0
        if refs > 1 {
            fileRefs[file] = refs - 1
        } else {
            fileRefs.removeValue(forKey: file)
            if refs == 1 {
                try? FileManager.default.removeItem(at: dir.appendingPathComponent(file))
            }
        }
    }

    // MARK: - Reads

    func has(_ url: String) -> Bool {
        // Only the index lookup is guarded: the file check is a syscall and
        // must not serialize the UI with the crawler's workers.
        guard let file = withLock({ index[url]?.file }) else { return false }
        return FileManager.default.fileExists(atPath: dir.appendingPathComponent(file).path)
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

    // Plaintext payload; nil = miss or undecodable encoding.
    func read(_ url: String) -> Data? {
        // Only the index lookup is guarded: reading and decompressing a
        // payload can be slow for a large page and must not block the UI or
        // the crawler's other workers. An entry evicted meanwhile reads nil.
        guard let entry = withLock({ index[url] }) else { return nil }
        guard let data = try? Data(contentsOf: dir.appendingPathComponent(entry.file)) else {
            return nil
        }
        switch entry.encoding {
        case 0:
            return data
        case 1:
            // Compressed at rest only: callers always get plain bytes.
            // Code 1 is "legacy compressed": this app writes zlib-wrapped
            // deflate, but other writers may have stored gzip (RFC 1952) or
            // raw deflate. Try the payload as-is, then unwrap a gzip member
            // and retry its deflate body.
            if let plain = try? (data as NSData).decompressed(using: .zlib) {
                return plain as Data
            }
            guard let body = Self.gzipDeflateBody(data),
                  let plain = try? (body as NSData).decompressed(using: .zlib) else {
                return nil
            }
            return plain as Data
        default:
            // TODO: code 2 is zstd + the eLMS dictionary. Apple's system
            // frameworks (Compression) expose no dictionary API, so this
            // app keeps gzip (code 1) and cannot read code 2.
            return nil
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
        if Int64(data.count) > limitBytes {
            return false
        }
        // Text pages, CSS, JS, JSON and SVG shrink a lot; keep the
        // compressed form only when it is actually smaller.
        // TODO: use zstd + the eLMS dictionary like the Linux app once a
        // system framework provides it (Compression has no dictionary
        // API). Code 1 keeps every entry this app wrote readable.
        // Compression and hashing are the CPU-heavy part of a put: do them
        // before taking the lock so the UI and other workers can still use
        // the store meanwhile.
        var stored = data
        var encoding = 0
        if Self.isTextual(mime), !data.isEmpty,
           let compressed = try? (data as NSData).compressed(using: .zlib),
           compressed.count < data.count {
            stored = compressed as Data
            encoding = 1
        }
        // Content-addressed: identical stored bytes are written once
        // and shared by every URL that returns them.
        let name = Self.sha1(stored)
        let file = dir.appendingPathComponent(name)
        // The payload write is the largest I/O of a put: do it outside the
        // store lock so the UI (menu labels) and the other workers keep
        // reading the index meanwhile. Content-addressed files hold the
        // same bytes for the same name, so an overlapping write by another
        // worker is harmless (atomic replace). Same direction as L2-06 and
        // the Windows store.
        if !FileManager.default.fileExists(atPath: file.path) {
            do {
                try stored.write(to: file, options: .atomic)
            } catch {
                return false
            }
        }
        return withLock {
            // clear() or an eviction of the last reference may have removed
            // the file between the write above and this lock: rewrite it
            // here (rare) instead of indexing a missing payload.
            if !FileManager.default.fileExists(atPath: file.path) {
                do {
                    try stored.write(to: file, options: .atomic)
                } catch {
                    return false
                }
            }
            // Reference the new file before releasing the old one:
            // re-putting the same content must not drop the shared file's
            // count to zero.
            fileRefs[name, default: 0] += 1
            if let old = index[url] {
                totalSize -= old.size
                releaseFile(old.file)
            }
            let entry = OfflineEntry(
                file: name,
                mime: mime,
                time: Int64(Date().timeIntervalSince1970 * 1000),
                size: Int64(data.count),
                keepClass: keepClass,
                encoding: encoding
            )
            index[url] = entry
            totalSize += entry.size
            let evicted = evictIfNeeded(target: evictionTarget)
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

    /// Low-water mark for evictions triggered by a put: the store is left
    /// some slack below the limit, so the next eviction (a full sort plus a
    /// whole index rewrite) happens after many pages instead of on every put
    /// once the store is full. Changing the limit still evicts to the exact
    /// limit.
    private var evictionTarget: Int64 {
        let limit = limitBytes
        return limit - min(limit / 20, 32 * 1024 * 1024)
    }

    /// Evicts expired entries first, then lowest keep-class, then oldest,
    /// until the store fits `target`. Expiry only reorders eviction:
    /// nothing is deleted on a timer.
    private func evictIfNeeded(target: Int64) -> Bool {
        if totalSize <= target { return false }
        let now = Int64(Date().timeIntervalSince1970 * 1000)
        let victims = index.sorted { a, b in
            let aExpired = now - a.value.time > Self.ttlMs
            let bExpired = now - b.value.time > Self.ttlMs
            if aExpired != bExpired { return aExpired }
            if a.value.keepClass != b.value.keepClass {
                return a.value.keepClass < b.value.keepClass
            }
            return a.value.time < b.value.time
        }
        for (url, entry) in victims {
            if totalSize <= target { break }
            index.removeValue(forKey: url)
            // The file may still be referenced by another URL with the same
            // stored bytes: only the last reference deletes it.
            releaseFile(entry.file)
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

    // Atomic full rewrite of index TSV.
    private func compactIndex() {
        var text = ""
        for (url, entry) in index {
            text += Self.indexLine(url, entry)
        }
        try? text.write(to: indexPath, atomically: true, encoding: .utf8)
    }

    private static func indexLine(_ url: String, _ entry: OfflineEntry) -> String {
        "\(url)\t\(entry.file)\t\(entry.mime)\t\(entry.time)\t\(entry.size)\t\(entry.keepClass)\t\(entry.encoding)\n"
    }

    /// Applies the current `cache_limit_mb` (evicts immediately if needed).
    func applyLimit() {
        withLock {
            if evictIfNeeded(target: limitBytes) {
                compactIndex()
            }
        }
    }

    /// Read-only walk over every stored entry, e.g. to sum sizes per
    /// "What to cache" category. The visitor runs under the store lock, so it
    /// must not call back into the store.
    func visitEntries(_ visit: (_ url: String, _ mime: String, _ size: Int64) -> Void) {
        withLock {
            for (url, entry) in index {
                visit(url, entry.mime, entry.size)
            }
        }
    }

    /// Removes every matching entry. Payload files are content-addressed and
    /// shared, so a file is deleted only when no remaining entry references
    /// it; the index is compacted afterwards.
    /// - Returns: bytes freed.
    @discardableResult
    func removeMatching(_ matches: (_ url: String, _ mime: String) -> Bool) -> Int64 {
        withLock {
            // Collect first: mutating `index` while iterating it is unsafe.
            var removed: [(String, OfflineEntry)] = []
            for (url, entry) in index where matches(url, entry.mime) {
                removed.append((url, entry))
            }
            var freed: Int64 = 0
            for (url, entry) in removed {
                index.removeValue(forKey: url)
                totalSize -= entry.size
                freed += entry.size
                releaseFile(entry.file)
            }
            // Compact even when the freed bytes are zero (empty payloads):
            // the removed lines would otherwise resurrect on the next load.
            if !removed.isEmpty {
                compactIndex()
            }
            return freed
        }
    }

    /// Lowers the priority of every entry, e.g. when another account logs in.
    /// Nothing is deleted: the old account's pages stay readable until
    /// eviction replaces them with the new account's entries.
    func demoteAll(keepClass: Int) {
        withLock {
            index = index.mapValues { entry in
                var demoted = entry
                demoted.keepClass = keepClass
                return demoted
            }
            compactIndex()
        }
    }

    func clear() {
        withLock {
            index.removeAll()
            fileRefs.removeAll()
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

    /// Returns the deflate body of a gzip member (RFC 1952), or nil when the
    /// data is not a complete gzip member. Every length is bounds-checked:
    /// a truncated or corrupt payload must never crash the reader.
    private static func gzipDeflateBody(_ data: Data) -> Data? {
        let start = data.startIndex
        let end = data.endIndex
        // Fixed header: ID1 ID2 CM FLG MTIME(4) XFL OS.
        guard data.count >= 10,
              data[start] == 0x1f, data[start + 1] == 0x8b, data[start + 2] == 8 else {
            return nil
        }
        let flags = data[start + 3]
        var offset = 10
        if flags & 0x04 != 0 { // FEXTRA: 2-byte little-endian length + payload
            guard data.count >= offset + 2 else { return nil }
            let length = Int(data[start + offset]) | Int(data[start + offset + 1]) << 8
            offset += 2 + length
            guard offset <= data.count else { return nil }
        }
        if flags & 0x08 != 0 { // FNAME: zero-terminated file name
            while offset < data.count && data[start + offset] != 0 { offset += 1 }
            guard offset < data.count else { return nil }
            offset += 1
        }
        if flags & 0x10 != 0 { // FCOMMENT: zero-terminated comment
            while offset < data.count && data[start + offset] != 0 { offset += 1 }
            guard offset < data.count else { return nil }
            offset += 1
        }
        if flags & 0x02 != 0 { // FHCRC: 2-byte header CRC
            guard data.count >= offset + 2 else { return nil }
            offset += 2
        }
        // The deflate body sits between the header and the 8-byte trailer
        // (CRC32 + ISIZE).
        guard data.count >= offset + 8 else { return nil }
        return data[(start + offset)..<(end - 8)]
    }

    private static var previewDirectory: URL {
        FileManager.default.temporaryDirectory
            .appendingPathComponent("STIeLMSCache-preview", isDirectory: true)
    }

    /// Textual payloads are worth compressing; images, video, audio, PDFs
    /// and archives are already compressed.
    private static func isTextual(_ mime: String) -> Bool {
        let mime = mime.lowercased()
        if mime.hasPrefix("text/") { return true }
        for needle in ["html", "xml", "json", "javascript", "css", "svg"]
        where mime.contains(needle) {
            return true
        }
        return false
    }

    private static func sha1(_ text: String) -> String {
        sha1(Data(text.utf8))
    }

    private static func sha1(_ data: Data) -> String {
        let digest = Insecure.SHA1.hash(data: data)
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
