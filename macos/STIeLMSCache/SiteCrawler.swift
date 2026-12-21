import Foundation
import Network

/// Breadth-first crawler that fills `OfflineStore` using the logged-in
/// WebView cookies. Gentle on the server, weak hardware and the user's data.
/// Two workers normally, one on low-memory devices.
final class SiteCrawler {

    /// Which kinds of content the crawler is allowed to store.
    struct Config {
        var enrolled = true
        var finished = false
        var messages = true
        var notifications = true
        var todo = true
        var calendar = true
        var files = true
        var otherPages = true
        var images = true
        var styles = true
        var scripts = true
        var docs = true
        var pdf = true
        var video = true
        var audio = true
        var largeFiles = true

        static func defaultFor(_ key: String) -> Bool {
            Settings.defaultFor(key)
        }

        /// Reads the "What to cache" selections from UserDefaults.
        static func fromSettings() -> Config {
            var config = Config()
            config.enrolled = Settings.bool("cache_enrolled", defaultFor("cache_enrolled"))
            config.finished = Settings.bool("cache_finished", defaultFor("cache_finished"))
            config.messages = Settings.bool("cache_messages", defaultFor("cache_messages"))
            config.notifications = Settings.bool("cache_notifications", defaultFor("cache_notifications"))
            config.todo = Settings.bool("cache_todo", defaultFor("cache_todo"))
            config.calendar = Settings.bool("cache_calendar", defaultFor("cache_calendar"))
            config.files = Settings.bool("cache_files", defaultFor("cache_files"))
            config.otherPages = Settings.bool("cache_other_pages", defaultFor("cache_other_pages"))
            config.images = Settings.bool("cache_images", defaultFor("cache_images"))
            config.styles = Settings.bool("cache_styles", defaultFor("cache_styles"))
            config.scripts = Settings.bool("cache_scripts", defaultFor("cache_scripts"))
            config.docs = Settings.bool("cache_docs", defaultFor("cache_docs"))
            config.pdf = Settings.bool("cache_pdf", defaultFor("cache_pdf"))
            config.video = Settings.bool("cache_video", defaultFor("cache_video"))
            config.audio = Settings.bool("cache_audio", defaultFor("cache_audio"))
            config.largeFiles = Settings.bool("cache_large_files", defaultFor("cache_large_files"))
            return config
        }
    }

    // Content categories, in crawl order: what the user sees first is fetched
    // first. The value doubles as the queue priority.
    private static let catEnrolled = 0
    private static let catMessages = 1
    private static let catNotifications = 2
    private static let catTodo = 3
    private static let catCalendar = 4
    private static let catFiles = 5
    private static let catFinished = 6
    private static let catOther = 7

    private static let largeFileBytes = 10 * 1024 * 1024
    private static let maxPagesNormal = 20000
    private static let maxPagesWeak = 4000
    private static let maxSeenNormal = 100000
    private static let maxSeenWeak = 15000

    private static let linkPattern = try! NSRegularExpression(
        pattern: "(?:href|src|action|data-src)\\s*=\\s*[\"']([^\"'#][^\"']*)[\"']",
        options: [.caseInsensitive])
    private static let cssUrlPattern = try! NSRegularExpression(
        pattern: "url\\(\\s*[\"']?([^\"')]+)[\"']?\\s*\\)",
        options: [.caseInsensitive])
    private static let completedCourseIdPattern = try! NSRegularExpression(
        pattern: "href=\"[^\"]*(?:course|classes|lesson)[^\"]*?(\\d{5,})\"",
        options: [.caseInsensitive])
    private static let urlIdPattern = try! NSRegularExpression(pattern: "(\\d{5,})")

    private static let session: URLSession = {
        let configuration = URLSessionConfiguration.default
        configuration.requestCachePolicy = .reloadIgnoringLocalCacheData
        configuration.timeoutIntervalForRequest = 30
        configuration.timeoutIntervalForResource = 120
        configuration.httpShouldSetCookies = false
        configuration.httpCookieAcceptPolicy = .never
        return URLSession(configuration: configuration)
    }()

    private struct PendingItem {
        let url: String
        let priority: Int
        let seq: Int64
    }

    private struct FetchResult {
        var data: Data?
        var mime = ""
        var rateLimited = false
        var stopReason: String?
    }

    /// Shared box between the URLSession callback and the waiting worker.
    private final class FetchBox {
        var data: Data?
        var response: URLResponse?
        var error: Error?
    }

    var onProgress: ((_ cached: Int, _ queued: Int, _ paused: Bool, _ note: String) -> Void)?
    var onFinished: ((_ reason: String, _ cached: Int) -> Void)?

    private let store: OfflineStore
    private let startUrl: String
    private let userAgent: String
    private let cookieProvider: (String) -> String?
    private let requireWifi: Bool
    private let lowMemory: Bool
    private let delay: TimeInterval
    private let maxPages: Int
    private let maxSeen: Int

    private let condition = NSCondition()
    private var queue: [PendingItem] = []
    private var seen: Set<UInt64> = []
    private var completedIds: Set<String> = []
    private var sequence: Int64 = 0
    private var cached = 0
    private var inFlight = 0
    private var stopReason: String?
    private var running = false

    init(store: OfflineStore, startUrl: String, userAgent: String,
         cookieProvider: @escaping (String) -> String?, requireWifi: Bool) {
        self.store = store
        self.startUrl = startUrl
        self.userAgent = userAgent
        self.cookieProvider = cookieProvider
        self.requireWifi = requireWifi

        // Weak hardware: fewer parallel downloads, longer pauses, fewer pages.
        let memory = ProcessInfo.processInfo.physicalMemory
        lowMemory = memory <= 3 * 1024 * 1024 * 1024
        delay = lowMemory ? 1.5 : 0.75
        maxPages = lowMemory ? Self.maxPagesWeak : Self.maxPagesNormal
        maxSeen = lowMemory ? Self.maxSeenWeak : Self.maxSeenNormal
    }

    var isRunning: Bool {
        condition.lock()
        defer { condition.unlock() }
        return running
    }

    func stop() {
        condition.lock()
        running = false
        condition.broadcast()
        condition.unlock()
    }

    func start() {
        condition.lock()
        running = true
        condition.unlock()

        enqueue(Self.stripFragment(startUrl))

        let workers = lowMemory ? 1 : 2
        DebugLog.d("crawl start seed=\(startUrl) workers=\(workers)")
        let group = DispatchGroup()
        for _ in 0..<workers {
            DispatchQueue.global(qos: .utility).async(group: group) { [weak self] in
                self?.workerLoop()
            }
        }
        group.notify(queue: .main) { [weak self] in
            self?.finish()
        }
    }

    private func finish() {
        condition.lock()
        running = false
        let queueSize = queue.count
        let seenCount = seen.count
        let total = cached
        var reason = stopReason ?? (queue.isEmpty ? "Finished" : "Stopped")
        if stopReason == nil && total >= maxPages {
            reason = "Page limit reached"
        }
        condition.unlock()
        DebugLog.d("crawl end: \(reason) cached=\(total) queue=\(queueSize) seen=\(seenCount)")
        onFinished?(reason, total)
    }

    // MARK: - Queue

    private func take() -> PendingItem? {
        condition.lock()
        defer { condition.unlock() }
        while running {
            if !queue.isEmpty {
                var best = 0
                for i in 1..<queue.count {
                    let candidate = queue[i]
                    let current = queue[best]
                    if candidate.priority < current.priority
                        || (candidate.priority == current.priority && candidate.seq < current.seq) {
                        best = i
                    }
                }
                return queue.remove(at: best)
            }
            if inFlight == 0 {
                return nil
            }
            _ = condition.wait(until: Date(timeIntervalSinceNow: 0.5))
        }
        return nil
    }

    private func enqueue(_ rawUrl: String) {
        let url = Self.stripFragment(rawUrl)
        guard let parsed = URL(string: url),
              let scheme = parsed.scheme?.lowercased(),
              scheme == "http" || scheme == "https",
              let host = parsed.host?.lowercased() else { return }
        // Same-site filter: the LMS and its subdomains only.
        if host != "elms.sti.edu" && !host.hasSuffix(".sti.edu") { return }
        let path = parsed.path.lowercased()
        if path.contains("log_out") || path.contains("logout") || path.contains("sign_out")
            || path.contains("/delete") || path.contains("/auth/") { return }
        let lower = url.lowercased()
        if lower.contains("select_language") || lower.contains("/account/configure") { return }

        let hash = Self.hash64(Self.canonicalize(url))
        condition.lock()
        defer { condition.unlock() }
        if seen.count >= maxSeen || seen.contains(hash) { return }
        seen.insert(hash)
        sequence += 1
        queue.append(PendingItem(url: url, priority: categoryLocked(url), seq: sequence))
        condition.broadcast()
    }

    // MARK: - Categories

    private func category(_ url: String) -> Int {
        condition.lock()
        defer { condition.unlock() }
        return categoryLocked(url)
    }

    private func categoryLocked(_ url: String) -> Int {
        let path = Self.pathOf(url)
        if path.contains("/inbox") || path.contains("/message") { return Self.catMessages }
        if path.contains("/notification") { return Self.catNotifications }
        if path.contains("to_do") || path.contains("todo") { return Self.catTodo }
        if path.contains("calendar") { return Self.catCalendar }
        if path.contains("/files/") || path.contains("/uploads/")
            || path.contains("/download") || path.contains("/documents/") { return Self.catFiles }
        if path.contains("/student_") || path.contains("/course") || path.contains("dashboard") {
            return isFinishedCourseLocked(url) ? Self.catFinished : Self.catEnrolled
        }
        return Self.catOther
    }

    /// A course URL counts as finished when one of its numeric ids was seen
    /// on the user's "Completed" page.
    private func isFinishedCourseLocked(_ url: String) -> Bool {
        if completedIds.isEmpty { return false }
        let ns = url as NSString
        let range = NSRange(location: 0, length: ns.length)
        for match in Self.urlIdPattern.matches(in: url, range: range) {
            if completedIds.contains(ns.substring(with: match.range)) {
                return true
            }
        }
        return false
    }

    private func learnCompletedCourses(_ url: String, _ html: String) {
        if !Self.pathOf(url).contains("/user/completed/") { return }
        let ns = html as NSString
        let range = NSRange(location: 0, length: ns.length)
        var ids: [String] = []
        let matches = Self.completedCourseIdPattern.matches(in: html, range: range)
        for match in matches where match.numberOfRanges > 1 {
            ids.append(ns.substring(with: match.range(at: 1)))
        }
        condition.lock()
        let before = completedIds.count
        completedIds.formUnion(ids)
        let after = completedIds.count
        condition.unlock()
        if after != before {
            DebugLog.d("learned completed course ids: \(after)")
        }
    }

    /// Eviction weight: when the store is full, low values are deleted first.
    private static func keepClassOf(_ category: Int) -> Int {
        if category == catEnrolled { return 7 }
        if category == catMessages { return 6 }
        if category == catNotifications { return 5 }
        if category == catTodo { return 4 }
        if category == catCalendar { return 3 }
        if category == catFiles { return 2 }
        if category == catFinished { return 0 }
        return 1
    }

    // MARK: - Workers

    private func workerLoop() {
        while isRunning {
            guard let item = take() else { return }

            condition.lock()
            inFlight += 1
            condition.unlock()

            process(item)

            condition.lock()
            inFlight -= 1
            condition.broadcast()
            condition.unlock()
        }
    }

    /// Handles one queue item. Every exit path returns here, so the worker's
    /// in-flight counter is always decremented by `workerLoop`.
    private func process(_ item: PendingItem) {
        condition.lock()
        let overLimit = cached >= maxPages
        condition.unlock()
        if overLimit { return }

        // Already cached: still walk its links so a resumed crawl does not
        // miss pages reachable only through cached pages.
        if store.has(item.url) {
            walkCached(item.url)
            return
        }

        if requireWifi && !NetworkMonitor.shared.isWifiOrWired {
            enqueue(item.url)
            report(paused: true, note: "Paused - waiting for Wi-Fi")
            Thread.sleep(forTimeInterval: 5)
            return
        }
        if !NetworkMonitor.shared.isOnline {
            enqueue(item.url)
            report(paused: true, note: "Paused - waiting for connection")
            Thread.sleep(forTimeInterval: 5)
            return
        }

        report(paused: false, note: "")

        let result = fetch(item.url)
        if let reason = result.stopReason {
            condition.lock()
            if stopReason == nil { stopReason = reason }
            condition.unlock()
            stop()
            return
        }
        if result.rateLimited {
            enqueue(item.url)
            DebugLog.w("backing off 30s after rate limit")
            Thread.sleep(forTimeInterval: 30)
            return
        }
        if let data = result.data {
            let text = String(decoding: data, as: UTF8.self)
            if store.put(url: item.url, mime: result.mime, data: data,
                         keepClass: Self.keepClassOf(item.priority)) {
                condition.lock()
                cached += 1
                condition.unlock()
                if Self.isMarkup(result.mime) {
                    learnCompletedCourses(item.url, text)
                    extract(Self.linkPattern, text, item.url)
                } else if result.mime.contains("css") {
                    extract(Self.cssUrlPattern, text, item.url)
                }
            }
        }
        // Politeness delay per worker.
        Thread.sleep(forTimeInterval: delay)
    }

    private func walkCached(_ url: String) {
        guard let mime = store.mimeOf(url),
              Self.isMarkup(mime) || mime.contains("css") else { return }
        guard let data = store.read(url) else { return }
        let text = String(decoding: data, as: UTF8.self)
        if Self.isMarkup(mime) {
            learnCompletedCourses(url, text)
            extract(Self.linkPattern, text, url)
        }
        if mime.contains("css") {
            extract(Self.cssUrlPattern, text, url)
        }
    }

    private func report(paused: Bool, note: String) {
        condition.lock()
        let total = cached
        let queued = queue.count
        condition.unlock()
        let progress = onProgress
        DispatchQueue.main.async {
            progress?(total, queued, paused, note)
        }
    }

    // MARK: - Fetch

    private func fetch(_ url: String) -> FetchResult {
        var result = FetchResult()
        guard let requestUrl = URL(string: url) else { return result }

        var request = URLRequest(url: requestUrl)
        request.timeoutInterval = 30
        request.setValue(userAgent, forHTTPHeaderField: "User-Agent")
        if let cookie = cookieProvider(url), !cookie.isEmpty {
            request.setValue(cookie, forHTTPHeaderField: "Cookie")
        }

        let box = FetchBox()
        let semaphore = DispatchSemaphore(value: 0)
        let task = Self.session.dataTask(with: request) { data, response, error in
            box.data = data
            box.response = response
            box.error = error
            semaphore.signal()
        }
        task.resume()
        if semaphore.wait(timeout: .now() + 60) == .timedOut {
            task.cancel()
            DebugLog.w("fetch timeout \(url)")
            return result
        }

        if let error = box.error {
            DebugLog.w("fetch error \(url): \(error.localizedDescription)")
            return result
        }
        guard let http = box.response as? HTTPURLResponse else { return result }

        let finalUrl = http.url?.absoluteString ?? url
        if finalUrl.contains("login.microsoftonline") || finalUrl.contains("/log_in") {
            DebugLog.w("session expired at \(finalUrl)")
            result.stopReason = "Session expired - log in again"
            return result
        }
        if http.statusCode == 429 || http.statusCode == 503 {
            DebugLog.w("rate limited (\(http.statusCode)) \(url)")
            result.rateLimited = true
            return result
        }
        guard http.statusCode == 200, let body = box.data else {
            DebugLog.d("\(http.statusCode) \(url)")
            return result
        }

        var mime = (http.mimeType ?? "").lowercased()
        if mime.isEmpty {
            mime = Self.guessMime(url)
        }
        guard shouldCache(url, mime) else {
            DebugLog.d("skip type \(mime) \(url)")
            return result
        }
        if !Config.fromSettings().largeFiles && body.count > Self.largeFileBytes {
            DebugLog.d("skip large (\(body.count)B) \(url)")
            return result
        }
        result.data = body
        result.mime = mime
        DebugLog.d("200 \(mime) \(body.count)B \(url)")
        return result
    }

    private func shouldCache(_ url: String, _ mime: String) -> Bool {
        let config = Config.fromSettings()
        if mime.contains("html") || mime.contains("xml") || mime.contains("json") {
            let category = self.category(url)
            if category == Self.catEnrolled { return config.enrolled }
            if category == Self.catFinished { return config.finished }
            if category == Self.catMessages { return config.messages }
            if category == Self.catNotifications { return config.notifications }
            if category == Self.catTodo { return config.todo }
            if category == Self.catCalendar { return config.calendar }
            if category == Self.catFiles { return config.files }
            return config.otherPages
        }
        if mime.hasPrefix("image/") { return config.images }
        if mime.contains("css") || mime.contains("font") || mime.contains("woff") { return config.styles }
        if mime.contains("javascript") { return config.scripts }
        if mime.hasPrefix("video/") { return config.video }
        if mime.hasPrefix("audio/") { return config.audio }
        if mime.contains("pdf") { return config.pdf }
        return config.docs
    }

    // MARK: - Links

    private func extract(_ regex: NSRegularExpression, _ text: String, _ baseUrl: String) {
        let ns = text as NSString
        let range = NSRange(location: 0, length: ns.length)
        for match in regex.matches(in: text, range: range) where match.numberOfRanges > 1 {
            let reference = ns.substring(with: match.range(at: 1))
            if let resolved = Self.resolve(baseUrl, reference) {
                enqueue(resolved)
            }
        }
    }

    private static func resolve(_ base: String, _ reference: String) -> String? {
        let trimmed = reference.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, let baseUrl = URL(string: base) else { return nil }
        return URL(string: trimmed, relativeTo: baseUrl)?.absoluteURL.absoluteString
    }

    // MARK: - URL helpers

    /// 64-bit FNV-1a: URLs cost ~8 bytes instead of a whole string each.
    private static func hash64(_ value: String) -> UInt64 {
        var hash: UInt64 = 0xcbf29ce484222325
        for unit in value.utf16 {
            hash ^= UInt64(unit)
            hash = hash &* 0x100000001b3
        }
        return hash
    }

    /// Dedup key: same page reached through cosmetic or per-section variants
    /// counts once (e.g. student_lesson/show/N?lesson_id=X&section_id=Y).
    private static func canonicalize(_ url: String) -> String {
        guard var components = URLComponents(string: url),
              let query = components.query, !query.isEmpty else { return url }
        let kept = query.split(separator: "&", omittingEmptySubsequences: false).filter { part in
            let name = part.split(separator: "=", maxSplits: 1, omittingEmptySubsequences: false)
                .first.map { $0.lowercased() } ?? ""
            return name != "section_id" && name != "excalibur-click"
        }
        components.query = kept.isEmpty ? nil : kept.joined(separator: "&")
        return components.string ?? url
    }

    private static func isMarkup(_ mime: String) -> Bool {
        mime.contains("html") || mime.contains("xml")
    }

    private static func guessMime(_ url: String) -> String {
        let ext = URL(string: url)?.pathExtension.lowercased() ?? ""
        switch ext {
        case "css": return "text/css"
        case "js": return "application/javascript"
        case "png": return "image/png"
        case "jpg", "jpeg": return "image/jpeg"
        case "gif": return "image/gif"
        case "svg": return "image/svg+xml"
        case "webp": return "image/webp"
        case "pdf": return "application/pdf"
        case "mp4": return "video/mp4"
        case "mp3": return "audio/mpeg"
        default: return "application/octet-stream"
        }
    }

    private static func pathOf(_ url: String) -> String {
        if let parsed = URL(string: url) {
            return parsed.path.lowercased()
        }
        return url.lowercased()
    }

    private static func stripFragment(_ url: String) -> String {
        guard let hash = url.firstIndex(of: "#") else { return url }
        return String(url[..<hash])
    }

    // MARK: - Connectivity

    static var hasInternet: Bool { NetworkMonitor.shared.isOnline }
    static var hasWifiOrWired: Bool { NetworkMonitor.shared.isWifiOrWired }
}
