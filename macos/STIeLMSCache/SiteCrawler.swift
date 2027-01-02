import Foundation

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
    private static let rateLimitBackoff: TimeInterval = 30
    private static let maxRetries = 3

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

    private static let sessionConfiguration: URLSessionConfiguration = {
        let configuration = URLSessionConfiguration.default
        configuration.requestCachePolicy = .reloadIgnoringLocalCacheData
        configuration.timeoutIntervalForRequest = 30
        configuration.timeoutIntervalForResource = 120
        configuration.httpShouldSetCookies = false
        configuration.httpCookieAcceptPolicy = .never
        // The crawler never reuses HTTP cache entries, so don't write to the
        // shared URLCache either (WKWebView does not use it anyway).
        configuration.urlCache = nil
        return configuration
    }()

    /// Rebuilds the Cookie header on every redirect hop. URLSession follows
    /// redirects on its own by re-sending the original request headers, which
    /// would hand the eLMS session cookie to whatever host the server points
    /// at; the jar scopes cookies per URL instead (the Windows app follows
    /// redirects by hand for the same reason, C3-09).
    private final class ScopedCookieRedirect: NSObject, URLSessionTaskDelegate {
        private let cookieProvider: (String) -> String?

        init(cookieProvider: @escaping (String) -> String?) {
            self.cookieProvider = cookieProvider
        }

        func urlSession(_ session: URLSession, task: URLSessionTask,
                        willPerformHTTPRedirection response: HTTPURLResponse,
                        newRequest request: URLRequest,
                        completionHandler: @escaping (URLRequest?) -> Void) {
            var scoped = request
            scoped.setValue(nil, forHTTPHeaderField: "Cookie")
            if let url = request.url,
               let cookie = cookieProvider(url.absoluteString), !cookie.isEmpty {
                scoped.setValue(cookie, forHTTPHeaderField: "Cookie")
            }
            completionHandler(scoped)
        }
    }

    private struct PendingItem {
        let url: String
        let priority: Int
        /// Rate-limit retries already used for this URL.
        var attempts = 0
    }

    /// Minimal FIFO with amortized O(1) dequeue. Swift has no ArrayDeque,
    /// and `Array.removeFirst()` is O(n), which made take() scan/shrink the
    /// whole queue on every item.
    private struct FIFO {
        private var items: [PendingItem] = []
        private var head = 0

        var count: Int { items.count - head }

        mutating func append(_ item: PendingItem) {
            items.append(item)
        }

        mutating func popFirst() -> PendingItem? {
            guard head < items.count else { return nil }
            let item = items[head]
            head += 1
            // Reclaim the consumed prefix once it dominates the buffer.
            if head > 256 && head * 2 >= items.count {
                items.removeFirst(head)
                head = 0
            }
            return item
        }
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
    /// Cookies parsed from Set-Cookie responses, so the owner can refresh the
    /// shared CookieJar and WKHTTPCookieStore.
    var onCookiesReceived: (([HTTPCookie]) -> Void)?

    private let store: OfflineStore
    private let startUrl: String
    private let userAgent: String
    private let cookieProvider: (String) -> String?
    /// One session per crawl so the redirect delegate can be scoped to this
    /// crawl's cookie jar; invalidated when the crawl finishes.
    private let session: URLSession
    /// Read live on every network check: turning "Wi-Fi Cache only" off
    /// while a crawl is paused waiting for Wi-Fi must let it continue.
    private let wifiRequired: () -> Bool
    private let lowMemory: Bool
    private let delay: TimeInterval
    private let maxPages: Int
    private let maxSeen: Int

    private let condition = NSCondition()
    /// One FIFO per content category (the category value is the priority),
    /// so the next item is always the oldest entry of the best non-empty
    /// queue instead of an O(n) scan of one big array.
    private var queues = [FIFO](repeating: FIFO(), count: 8)
    private var seen: Set<UInt64> = []
    private var completedIds: Set<String> = []
    private var cached = 0
    private var inFlight = 0
    private var stopReason: String?
    private var running = false
    /// Shared 429/503 backoff: every worker waits until this date before its
    /// next fetch instead of only the worker that was rate limited.
    private var backoffUntil = Date.distantPast
    /// URLSession tasks currently fetching, so stop() can cancel them instead
    /// of waiting out the 60 s fetch timeout. Guarded by `condition`.
    private var activeTasks: Set<URLSessionDataTask> = []

    init(store: OfflineStore, startUrl: String, userAgent: String,
         cookieProvider: @escaping (String) -> String?, wifiRequired: @escaping () -> Bool) {
        self.store = store
        self.startUrl = startUrl
        self.userAgent = userAgent
        self.cookieProvider = cookieProvider
        self.wifiRequired = wifiRequired
        self.session = URLSession(
            configuration: Self.sessionConfiguration,
            delegate: ScopedCookieRedirect(cookieProvider: cookieProvider),
            delegateQueue: nil)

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
        // Cancel in-flight fetches: a stopped crawl must not keep downloading
        // until the 60 s fetch timeout. Each cancelled task's completion
        // signals its waiting worker, which then exits through the normal
        // path, so finish() (and onFinished) still runs exactly once.
        let tasks = activeTasks
        activeTasks.removeAll()
        condition.broadcast()
        condition.unlock()
        for task in tasks {
            task.cancel()
        }
    }

    // Seeds queue, spawns 1-2 GCD workers; finish() on group completion.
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
        let queueSize = queuedCountLocked()
        let seenCount = seen.count
        let total = cached
        var reason = stopReason ?? (queueSize == 0 ? "Finished" : "Stopped")
        if stopReason == nil && total >= maxPages {
            reason = "Page limit reached"
        }
        condition.unlock()
        // Release the session (and with it the redirect delegate) now that
        // no worker can start another fetch.
        session.finishTasksAndInvalidate()
        DebugLog.d("crawl end: \(reason) cached=\(total) queue=\(queueSize) seen=\(seenCount)")
        onFinished?(reason, total)
    }

    // MARK: - Queue

    // Blocking priority dequeue; nil = drained or stopped.
    private func take() -> PendingItem? {
        condition.lock()
        defer { condition.unlock() }
        while running {
            for index in queues.indices {
                if let item = queues[index].popFirst() {
                    // Count the item as in flight under the same lock as the
                    // pop: otherwise another worker could see an empty queue
                    // and exit before this one increments inFlight (A2-05).
                    inFlight += 1
                    return item
                }
            }
            if inFlight == 0 {
                return nil
            }
            _ = condition.wait(until: Date(timeIntervalSinceNow: 0.5))
        }
        return nil
    }

    // Filter (http(s), *.sti.edu, no logout/destructive paths) -> hash dedupe -> priority queue.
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
        // `path` is already parsed and lowercased above: don't parse the
        // same URL a second time just to pick the queue.
        let priority = categoryLocked(url, path: path)
        queues[priority].append(PendingItem(url: url, priority: priority))
        condition.broadcast()
    }

    /// Puts an already-seen item back in the queue (pause / rate-limit
    /// retry). `enqueue` cannot be used for this: the URL is already in
    /// `seen`, so it would be silently dropped.
    private func requeue(_ item: PendingItem) {
        condition.lock()
        queues[min(max(item.priority, 0), queues.count - 1)].append(item)
        condition.broadcast()
        condition.unlock()
    }

    /// Must be called with the condition lock held.
    private func queuedCountLocked() -> Int {
        queues.reduce(0) { $0 + $1.count }
    }

    // MARK: - Categories

    /// `path` is the lowercased path of `url`, parsed once by the caller.
    private func categoryLocked(_ url: String, path: String) -> Int {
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

    // Scrapes /user/completed/ for course IDs (finished-course classification).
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

        if wifiRequired() && !NetworkMonitor.shared.isWifiOrWiredNow {
            requeue(item)
            report(paused: true, note: "Paused - waiting for Wi-Fi")
            Thread.sleep(forTimeInterval: 5)
            return
        }
        if !NetworkMonitor.shared.isOnlineNow {
            requeue(item)
            report(paused: true, note: "Paused - waiting for connection")
            Thread.sleep(forTimeInterval: 5)
            return
        }

        waitForBackoff()
        guard isRunning else { return }

        report(paused: false, note: "")

        let result = fetch(item.url, category: item.priority)
        if let reason = result.stopReason {
            condition.lock()
            if stopReason == nil { stopReason = reason }
            condition.unlock()
            stop()
            return
        }
        if result.rateLimited {
            // Back off every worker, not just this one, and retry the URL a
            // bounded number of times instead of hammering the server (A2-04).
            condition.lock()
            backoffUntil = max(backoffUntil, Date(timeIntervalSinceNow: Self.rateLimitBackoff))
            condition.unlock()
            if item.attempts < Self.maxRetries {
                requeue(PendingItem(url: item.url, priority: item.priority,
                                    attempts: item.attempts + 1))
            } else {
                DebugLog.w("dropping after \(Self.maxRetries) rate-limit retries: \(item.url)")
            }
            return
        }
        if let data = result.data {
            if store.put(url: item.url, mime: result.mime, data: data,
                         keepClass: Self.keepClassOf(item.priority)) {
                condition.lock()
                cached += 1
                condition.unlock()
                // Only markup and CSS are parsed: decoding images, PDFs,
                // fonts or media to String was pure waste.
                if Self.isMarkup(result.mime) {
                    let text = String(decoding: data, as: UTF8.self)
                    learnCompletedCourses(item.url, text)
                    extract(Self.linkPattern, text, item.url)
                } else if result.mime.contains("css") {
                    let text = String(decoding: data, as: UTF8.self)
                    extract(Self.cssUrlPattern, text, item.url)
                }
            }
        }
        // Politeness delay per worker.
        Thread.sleep(forTimeInterval: delay)
    }

    /// Sleeps while a shared 429/503 backoff is active so a second worker
    /// does not hit the server while the first one is being throttled.
    private func waitForBackoff() {
        while true {
            condition.lock()
            let wait = backoffUntil.timeIntervalSinceNow
            let active = running
            condition.unlock()
            if !active || wait <= 0 { return }
            Thread.sleep(forTimeInterval: min(wait, 1))
        }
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
        let queued = queuedCountLocked()
        condition.unlock()
        let progress = onProgress
        DispatchQueue.main.async {
            progress?(total, queued, paused, note)
        }
    }

    // MARK: - Fetch

    // Semaphore-blocked, cancellable GET; detects session expiry/rate limit; type/size filter.
    private func fetch(_ url: String, category: Int) -> FetchResult {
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
        // TODO(A4): URLSession buffers the whole body before the MIME/size
        // checks below run. A URLSessionDataDelegate could cancel on the
        // response headers instead of downloading a huge file first; until
        // then only the post-download checks apply.
        let task = session.dataTask(with: request) { data, response, error in
            box.data = data
            box.response = response
            box.error = error
            semaphore.signal()
        }
        // Register and resume under the lock: stop() either sees this task
        // and cancels it, or runs first and the fetch never starts. Resuming
        // only after registering guarantees a cancelled task was already
        // started, so its completion handler still signals the semaphore.
        condition.lock()
        guard running else {
            condition.unlock()
            // Never resume an abandoned task: cancel it so the session does
            // not retain a suspended task until it is invalidated.
            task.cancel()
            return result
        }
        activeTasks.insert(task)
        task.resume()
        condition.unlock()
        defer {
            condition.lock()
            activeTasks.remove(task)
            condition.unlock()
        }
        if semaphore.wait(timeout: .now() + 60) == .timedOut {
            task.cancel()
            DebugLog.w("fetch timeout \(url)")
            return result
        }

        if let error = box.error {
            // stop() cancels in-flight tasks: the resulting cancellation is
            // the expected outcome of a stopped crawl, not a fetch failure.
            let nsError = error as NSError
            if nsError.domain != NSURLErrorDomain || nsError.code != NSURLErrorCancelled {
                DebugLog.w("fetch error \(url): \(error.localizedDescription)")
            }
            return result
        }
        guard let http = box.response as? HTTPURLResponse else { return result }

        // Refresh the session cookies from Set-Cookie (also on error
        // responses: that is where servers rotate session cookies).
        // URLSession follows redirects itself, so parse against the final
        // response URL, not the one we requested (A2-02).
        learnCookies(from: http, url: http.url ?? requestUrl)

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
        // One settings snapshot per response instead of two full reads.
        let config = Config.fromSettings()
        guard shouldCache(mime, category: category, config: config) else {
            DebugLog.d("skip type \(mime) \(url)")
            return result
        }
        if !config.largeFiles && body.count > Self.largeFileBytes {
            DebugLog.d("skip large (\(body.count)B) \(url)")
            return result
        }
        result.data = body
        result.mime = mime
        DebugLog.d("200 \(mime) \(body.count)B \(url)")
        return result
    }

    /// Parses every Set-Cookie header and hands the cookies to the owner.
    /// `allHeaderFields` can coalesce repeated Set-Cookie fields into one
    /// comma-joined value, so split on the commas that start a new cookie
    /// (`name=`) instead of on every comma: Expires dates contain commas.
    private func learnCookies(from response: HTTPURLResponse, url: URL) {
        guard let host = url.host?.lowercased() else { return }
        var cookies: [HTTPCookie] = []
        for (key, value) in response.allHeaderFields {
            guard let name = key as? String, name.lowercased() == "set-cookie",
                  let header = value as? String else { continue }
            for field in Self.splitSetCookie(header) {
                for cookie in HTTPCookie.cookies(
                    withResponseHeaderFields: ["Set-Cookie": field], for: url) {
                    // Only the host that answered may set the cookie, and only
                    // for a real multi-label domain (never "com" or an IP), so
                    // a redirect cannot pollute the shared
                    // WKHTTPCookieStore (A2-02, C3A-03).
                    guard CookieJar.canLearn(cookie.domain, host: host) else {
                        DebugLog.w("cookie rejected \(cookie.name) domain=\(cookie.domain) host=\(host)")
                        continue
                    }
                    cookies.append(cookie)
                }
            }
        }
        guard !cookies.isEmpty else { return }
        let names = cookies.map { $0.name }.joined(separator: ",")
        DebugLog.d("cookie update: \(names)")
        onCookiesReceived?(cookies)
    }

    /// Splits a possibly comma-joined Set-Cookie value. A comma only starts a
    /// new cookie when it is outside a double-quoted value, followed by a
    /// token and `=` (a cookie name), and not inside a Path attribute value:
    /// Expires dates, quoted values and Paths may all contain commas.
    private static func splitSetCookie(_ header: String) -> [String] {
        let chars = Array(header)
        var fields: [[Character]] = []
        var current: [Character] = []
        var inQuotes = false
        var escaped = false
        // Index in `current` just after the last ';' (the attribute start).
        var attributeStart = 0
        var index = 0
        while index < chars.count {
            let char = chars[index]
            if escaped {
                current.append(char)
                escaped = false
            } else if char == "\"" {
                inQuotes.toggle()
                current.append(char)
            } else if char == "\\" && inQuotes {
                current.append(char)
                escaped = true
            } else if char == ";" {
                current.append(char)
                attributeStart = current.count
            } else if char == "," && !inQuotes
                && startsNewCookie(chars, at: index + 1)
                && !keepsPathComma(current, from: attributeStart, chars, comma: index) {
                fields.append(current)
                current = []
                attributeStart = 0
            } else {
                current.append(char)
            }
            index += 1
        }
        fields.append(current)
        return fields
            .map { String($0).trimmingCharacters(in: .whitespaces) }
            .filter { !$0.isEmpty }
    }

    /// True when the text at `start` begins a new cookie field: optional
    /// whitespace, then a cookie name (RFC 6265 token), then '='.
    private static func startsNewCookie(_ chars: [Character], at start: Int) -> Bool {
        var index = start
        while index < chars.count, chars[index] == " " || chars[index] == "\t" {
            index += 1
        }
        let nameStart = index
        while index < chars.count, isCookieNameChar(chars[index]) {
            index += 1
        }
        return index > nameStart && index < chars.count && chars[index] == "="
    }

    /// RFC 6265 token characters, as used in a cookie name.
    private static func isCookieNameChar(_ char: Character) -> Bool {
        if char.isASCII && (char.isLetter || char.isNumber) { return true }
        return "!#$%&'*+-.^_`|~".contains(char)
    }

    /// True when the comma belongs to the current Path attribute value:
    /// Paths may contain commas (`Path=/a,b=c`). A comma followed by
    /// whitespace is treated as a field separator instead, because coalesced
    /// Set-Cookie headers are joined with ", " and `Path=/` is often the last
    /// attribute of a cookie.
    private static func keepsPathComma(_ field: [Character], from start: Int,
                                       _ chars: [Character], comma: Int) -> Bool {
        guard comma + 1 < chars.count,
              chars[comma + 1] != " ", chars[comma + 1] != "\t",
              start < field.count else { return false }
        let attribute = String(field[start...]).trimmingCharacters(in: .whitespaces)
        guard let equals = attribute.firstIndex(of: "=") else { return false }
        return String(attribute[..<equals])
            .trimmingCharacters(in: .whitespaces)
            .lowercased() == "path"
    }

    // MIME -> user toggle; HTML/XML/JSON gated by URL category.
    private func shouldCache(_ mime: String, category: Int, config: Config) -> Bool {
        if mime.contains("html") || mime.contains("xml") || mime.contains("json") {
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
        let trimmed = unescapeHTML(reference).trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, let baseUrl = URL(string: base) else { return nil }
        return URL(string: trimmed, relativeTo: baseUrl)?.absoluteURL.absoluteString
    }

    /// Decodes the basic HTML entities found in href/src attributes.
    /// `&amp;` is replaced last so `&amp;quot;` decodes once, not twice.
    /// Hoisted: the table was rebuilt for every extracted link.
    private static let htmlEntities: [(String, String)] = [
        ("&#38;", "&"), ("&#x26;", "&"),
        ("&#34;", "\""), ("&#x22;", "\""),
        ("&#39;", "'"), ("&#x27;", "'"),
        ("&quot;", "\""), ("&apos;", "'"),
        ("&lt;", "<"), ("&gt;", ">"), ("&nbsp;", " "),
        ("&amp;", "&")
    ]

    private static func unescapeHTML(_ value: String) -> String {
        guard value.contains("&") else { return value }
        var text = value
        for (entity, replacement) in htmlEntities {
            text = text.replacingOccurrences(of: entity, with: replacement,
                                            options: .caseInsensitive)
        }
        return text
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
}

// MARK: - Cookie jar

/// Thread-safe cookie jar shared by the crawler's workers: Set-Cookie
/// responses update it while other workers are reading it. Cookies keep
/// their domain, path, expiry and secure flag and are matched against each
/// request URL (A2-01), so a cookie set for one part of the site is not sent
/// everywhere.
final class CookieJar {
    private let lock = NSLock()
    private var cookies: [String: HTTPCookie] = [:]

    /// `url` is the page the Cookie header snapshot came from: the plain
    /// name=value pairs carry no attributes, so they are scoped to it.
    init(header: String, url: URL) {
        let host = url.host ?? ""
        for part in header.split(separator: ";") {
            let pair = part.split(separator: "=", maxSplits: 1, omittingEmptySubsequences: false)
            guard pair.count == 2 else { continue }
            let name = String(pair[0]).trimmingCharacters(in: .whitespaces)
            let value = String(pair[1]).trimmingCharacters(in: .whitespaces)
            guard !name.isEmpty else { continue }
            var properties: [HTTPCookiePropertyKey: Any] = [
                .name: name,
                .value: value,
                .path: "/"
            ]
            if !host.isEmpty {
                properties[.domain] = host
                properties[.originURL] = url
            }
            if let cookie = HTTPCookie(properties: properties) {
                cookies[Self.key(cookie)] = cookie
            }
        }
    }

    /// Cookie header for one request: expired cookies are dropped and the
    /// rest are filtered by domain, path and secure flag for `url`.
    func header(for url: URL) -> String {
        lock.lock()
        defer { lock.unlock() }
        let now = Date()
        cookies = cookies.filter { _, cookie in
            guard let expires = cookie.expiresDate else { return true }
            return expires > now
        }
        return cookies.values
            .filter { Self.matches($0, url: url) }
            .sorted { $0.path.count > $1.path.count }
            .map { "\($0.name)=\($0.value)" }
            .joined(separator: "; ")
    }

    func update(_ newCookies: [HTTPCookie]) {
        lock.lock()
        defer { lock.unlock() }
        for cookie in newCookies {
            cookies[Self.key(cookie)] = cookie
        }
    }

    private static func key(_ cookie: HTTPCookie) -> String {
        "\(cookie.name)|\(cookie.domain.lowercased())|\(cookie.path)"
    }

    /// RFC 6265 domain-match. A Domain cookie (leading dot) may also match
    /// subdomains; a host-only cookie (no leading dot) only matches its exact
    /// host. Single-label and IP-address domains never match as Domain
    /// cookies.
    static func domainMatches(_ cookieDomain: String, host: String) -> Bool {
        let domain = cookieDomain.lowercased()
        let host = host.lowercased()
        guard domain.hasPrefix(".") else { return host == domain }
        let base = String(domain.dropFirst())
        guard base.contains("."), !isIPAddress(base) else { return false }
        return host == base || host.hasSuffix("." + base)
    }

    /// Whether a cookie learned from Set-Cookie may be stored at all: only for
    /// a real multi-label DNS name (no single labels like "com" or
    /// "localhost", no IP addresses) that matches the responding host.
    static func canLearn(_ cookieDomain: String, host: String) -> Bool {
        let domain = cookieDomain.lowercased()
        let base = domain.hasPrefix(".") ? String(domain.dropFirst()) : domain
        guard base.contains("."), !isIPAddress(base) else { return false }
        return domainMatches(cookieDomain, host: host)
    }

    private static func isIPAddress(_ value: String) -> Bool {
        if value.contains(":") { return true } // IPv6 literal
        let parts = value.split(separator: ".", omittingEmptySubsequences: false)
        guard parts.count == 4 else { return false }
        return parts.allSatisfy { part in
            guard let number = Int(part), number >= 0, number <= 255 else { return false }
            return String(part) == String(number)
        }
    }

    /// RFC 6265 path-match: prefix, at a "/" boundary. Shared with the web
    /// view's cookie-header builder so the rule exists once.
    static func pathMatches(_ cookiePath: String, requestPath: String) -> Bool {
        let path = cookiePath.isEmpty ? "/" : cookiePath
        return requestPath == path
            || (requestPath.hasPrefix(path)
                && (path.hasSuffix("/") || requestPath.dropFirst(path.count).hasPrefix("/")))
    }

    private static func matches(_ cookie: HTTPCookie, url: URL) -> Bool {
        guard let host = url.host?.lowercased() else { return false }
        guard domainMatches(cookie.domain, host: host) else { return false }
        let requestPath = url.path.isEmpty ? "/" : url.path
        guard pathMatches(cookie.path, requestPath: requestPath) else { return false }
        if cookie.isSecure && url.scheme?.lowercased() != "https" { return false }
        return true
    }
}
