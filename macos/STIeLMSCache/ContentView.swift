import SwiftUI
import Foundation

struct ContentView: View {
    @StateObject private var model = AppModel()
    @StateObject private var web = WebController()
    @ObservedObject private var network = NetworkMonitor.shared

    @State private var crawler: SiteCrawler?
    @State private var crawling = false
    @State private var crawlPending = false
    @State private var autoCrawlStarted = false
    /// Set when the user stops a crawl: auto-crawl stays off until the
    /// dashboard is left (C3A-01).
    @State private var autoCrawlStopped = false
    @State private var status = ""
    @State private var showCacheLimit = false
    @State private var showDebugLog = false

    var body: some View {
        WebView(controller: web)
            .overlay {
                if web.isOffline {
                    VStack(spacing: 12) {
                        Text("You're offline")
                            .font(.headline)
                        Text("This page isn't cached yet.\nPages you already visited can still be shown from the cache.")
                            .font(.footnote)
                            .multilineTextAlignment(.center)
                        Button("Retry") { web.reload() }
                    }
                    .padding(24)
                    .background(.ultraThinMaterial, in: RoundedRectangle(cornerRadius: 16))
                }
            }
            .overlay(alignment: .topTrailing) {
                CacheMenu(
                    model: model,
                    crawling: crawling,
                    onCacheSite: startCrawl,
                    onStopCaching: {
                        autoCrawlStopped = true
                        crawler?.stop()
                    },
                    onClearCache: clearCache,
                    onCacheLimit: { showCacheLimit = true },
                    onDebugLog: { showDebugLog = true }
                )
            }
            .overlay(alignment: .topLeading) {
                HStack(spacing: 10) {
                    Button { web.goBack() } label: {
                        Image(systemName: "chevron.left")
                    }
                    .disabled(!web.canGoBack)
                    .keyboardShortcut("[", modifiers: .command)
                    .help("Back (Command-[)")
                    Button { web.goForward() } label: {
                        Image(systemName: "chevron.right")
                    }
                    .disabled(!web.canGoForward)
                    .keyboardShortcut("]", modifiers: .command)
                    .help("Forward (Command-])")
                    Button { web.goHome() } label: {
                        Image(systemName: "house")
                    }
                    .keyboardShortcut("h", modifiers: [.command, .shift])
                    .help("Home (Shift-Command-H)")
                }
                .buttonStyle(.borderless)
                .padding(10)
                .background(.ultraThinMaterial, in: Capsule())
                .padding()
            }
            .overlay(alignment: .bottomLeading) {
                if !status.isEmpty {
                    Text(status)
                        .font(.caption)
                        .padding(.horizontal, 10)
                        .padding(.vertical, 6)
                        .background(.ultraThinMaterial, in: Capsule())
                        .padding()
                }
            }
            .sheet(isPresented: $showCacheLimit) {
                CacheLimitView(model: model)
            }
            .sheet(isPresented: $showDebugLog) {
                DebugLogView()
            }
            .alert("Account changed", isPresented: Binding(
                get: { web.accountNotice != nil },
                set: { if !$0 { web.accountNotice = nil } }
            )) {
                Button("OK", role: .cancel) { web.accountNotice = nil }
            } message: {
                Text(web.accountNotice ?? "")
            }
            .onChange(of: model.cacheFirst) { value in
                web.setCacheFirst(value)
            }
            .onChange(of: model.dataSaver) { value in
                web.setDataSaver(value)
            }
            .onChange(of: web.currentURL) { url in
                handleNavigation(url)
            }
            .onChange(of: network.isKnown) { known in
                if known { retryAutoCrawl() }
            }
            .onChange(of: network.isOnline) { online in
                if online { retryAutoCrawl() }
            }
    }

    // MARK: - Crawling

    private func startCrawl() {
        if crawling || crawlPending {
            status = "Caching already running"
            return
        }
        guard !network.isKnown || network.isOnline else {
            status = "No internet connection"
            autoCrawlStarted = false
            return
        }
        // Set synchronously: the flags only flip in async callbacks, so a
        // double tap could otherwise start two crawlers.
        crawlPending = true
        // TODO(A11): these closures capture the view's state wrappers; audit
        // for retain cycles if the crawler can outlive the view.
        // Never crawl the anonymous portal: require an eLMS session first.
        web.isLoggedOut { loggedOut in
            if loggedOut {
                crawlPending = false
                autoCrawlStarted = false
                status = "Log in to eLMS first - caching only runs while logged in"
                return
            }
            // Seed from the last real page: after an offline preview the web
            // view shows a file:// URL, which the crawler would reject (0 pages).
            let startUrl = web.seedURL ?? WebController.homeURL
            web.cookieHeader(for: startUrl) { cookies in
                crawlPending = false
                let jar = CookieJar(header: cookies, url: startUrl)
                let crawler = SiteCrawler(
                    store: OfflineStore.shared,
                    startUrl: startUrl.absoluteString,
                    userAgent: web.userAgent.isEmpty ? WebController.fallbackUserAgent : web.userAgent,
                    cookieProvider: { url in jar.header(for: URL(string: url) ?? startUrl) },
                    requireWifi: Settings.wifiOnly
                )
                crawler.onCookiesReceived = { cookies in
                    jar.update(cookies)
                    WebController.storeCookies(cookies)
                }
                crawler.onProgress = { cached, queued, paused, note in
                    status = paused ? note : "Caching: \(cached) cached, \(queued) queued"
                }
                crawler.onFinished = { reason, cached in
                    status = "\(reason) - \(cached) pages cached"
                    crawling = false
                    crawlPending = false
                    // Keep the auto-crawl latch: a network change while the
                    // dashboard is still showing must not restart it (C3A-01).
                    self.crawler = nil
                }
                self.crawler = crawler
                crawling = true
                crawler.start()
                status = "Caching site..."
            }
        }
    }

    private func handleNavigation(_ url: URL?) {
        guard let url = url else { return }
        let absolute = url.absoluteString
        // Logged out by the user: the session is gone, so caching makes no sense.
        if absolute.contains("/log_in") || absolute.contains("login.microsoftonline") {
            crawler?.stop()
        }
        guard absolute.contains("user_dashboard") else {
            // Leaving the dashboard re-arms auto-crawl for the next visit; a
            // finished or user-stopped crawl must not restart on a network
            // change while the dashboard is still showing (C3A-01).
            autoCrawlStarted = false
            autoCrawlStopped = false
            return
        }
        if !autoCrawlStarted && !autoCrawlStopped && Settings.autoCrawl {
            autoCrawlStarted = true
            startCrawl()
        }
    }

    /// The path monitor delivers its first update asynchronously. If an
    /// auto-crawl was requested before the state was known, start it now
    /// instead of silently losing it (A2-03).
    private func retryAutoCrawl() {
        guard Settings.autoCrawl, !autoCrawlStarted, !autoCrawlStopped, network.isOnline,
              let absolute = web.currentURL?.absoluteString,
              absolute.contains("user_dashboard") else { return }
        autoCrawlStarted = true
        startCrawl()
    }

    private func clearCache() {
        status = "Clearing cache..."
        // Deleting thousands of files is slow: keep it off the main thread.
        DispatchQueue.global(qos: .utility).async {
            OfflineStore.shared.clear() // also removes preview temp files
            DispatchQueue.main.async {
                web.clearBrowserCache()
                status = "Cache cleared"
            }
        }
    }
}

// MARK: - Menu

struct CacheMenu: View {
    @ObservedObject var model: AppModel
    let crawling: Bool
    let onCacheSite: () -> Void
    let onStopCaching: () -> Void
    let onClearCache: () -> Void
    let onCacheLimit: () -> Void
    let onDebugLog: () -> Void

    var body: some View {
        Menu {
            Button(action: onCacheSite) {
                Label("Cache site", systemImage: "arrow.down.circle")
            }
            Button(action: onStopCaching) {
                Label("Stop caching", systemImage: "stop.circle")
            }
            .disabled(!crawling)
            Divider()
            Toggle("Cache-first", isOn: $model.cacheFirst)
            Toggle("Data saver", isOn: $model.dataSaver)
            Toggle("Wi-Fi Cache only", isOn: $model.wifiOnly)
            Toggle("Auto-crawl dashboard", isOn: $model.autoCrawl)
            Menu("What to cache") {
                ForEach(Settings.cacheItems) { item in
                    Toggle(item.label, isOn: Binding(
                        get: { model.cacheItem(item.key) },
                        set: { model.setCacheItem(item.key, $0) }
                    ))
                }
            }
            Divider()
            Button("Cache limit...", action: onCacheLimit)
            Button("Clear cache", action: onClearCache)
            Divider()
            Toggle("Debug logging", isOn: $model.debugEnabled)
            Button("Debug log...", action: onDebugLog)
        } label: {
            Image(systemName: "slider.horizontal.3")
                .font(.system(size: 16, weight: .semibold))
                .padding(10)
                .background(.ultraThinMaterial, in: Circle())
        }
        .menuStyle(.borderlessButton)
        .menuIndicator(.hidden)
        .fixedSize()
        .padding()
    }
}

// MARK: - Cache limit

struct CacheLimitView: View {
    @ObservedObject var model: AppModel
    @Environment(\.dismiss) private var dismiss
    @State private var limitMb: Double = Double(Settings.cacheLimitMb)

    var body: some View {
        VStack(alignment: .leading, spacing: 16) {
            Text(formatMb(Int(limitMb)))
                .font(.headline)
            Slider(value: $limitMb, in: 100...8000, step: 100)
            Text("When the cache is full, older and less important pages are removed first.")
                .font(.footnote)
                .foregroundColor(.secondary)
            HStack {
                Spacer()
                Button("Cancel") { dismiss() }
                Button("OK") {
                    model.setCacheLimit(Int(limitMb))
                    dismiss()
                }
                .keyboardShortcut(.defaultAction)
            }
        }
        .padding(20)
        .frame(width: 420)
        .onAppear { limitMb = Double(Settings.cacheLimitMb) }
    }

    private func formatMb(_ mb: Int) -> String {
        mb >= 1000 ? String(format: "%.1f GB", Double(mb) / 1000.0) : "\(mb) MB"
    }
}
