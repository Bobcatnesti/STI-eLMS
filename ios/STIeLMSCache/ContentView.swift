import SwiftUI
import Foundation
import UIKit

struct ContentView: View {
    @StateObject private var model = AppModel()
    @StateObject private var web = WebController()

    @State private var crawler: SiteCrawler?
    @State private var crawling = false
    @State private var autoCrawlStarted = false
    @State private var status = ""
    @State private var showCacheLimit = false
    @State private var showDebugLog = false

    var body: some View {
        WebView(controller: web)
            .ignoresSafeArea(edges: .bottom)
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
                    onStopCaching: { crawler?.stop() },
                    onClearCache: clearCache,
                    onCacheLimit: { showCacheLimit = true },
                    onDebugLog: { showDebugLog = true }
                )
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
            .onChange(of: model.cacheFirst) { value in
                web.setCacheFirst(value)
            }
            .onChange(of: model.dataSaver) { value in
                web.setDataSaver(value)
            }
            .onChange(of: web.currentURL) { url in
                handleNavigation(url)
            }
    }

    // MARK: - Crawling

    private func startCrawl() {
        if crawling {
            status = "Caching already running"
            return
        }
        guard SiteCrawler.hasInternet else {
            status = "No internet connection"
            return
        }
        let startUrl = web.currentPageURL ?? WebController.homeURL
        web.cookieHeader(for: startUrl) { cookies in
            let crawler = SiteCrawler(
                store: OfflineStore.shared,
                startUrl: startUrl.absoluteString,
                userAgent: web.userAgent.isEmpty ? WebController.fallbackUserAgent : web.userAgent,
                cookieProvider: { _ in cookies },
                requireWifi: Settings.wifiOnly
            )
            crawler.onProgress = { cached, queued, paused, note in
                status = paused ? note : "Caching: \(cached) cached, \(queued) queued"
            }
            crawler.onFinished = { reason, cached in
                status = "\(reason) - \(cached) pages cached"
                crawling = false
                self.crawler = nil
            }
            self.crawler = crawler
            crawling = true
            crawler.start()
            status = "Caching site..."
        }
    }

    private func handleNavigation(_ url: URL?) {
        guard let url = url else { return }
        let absolute = url.absoluteString
        // Logged out by the user: the session is gone, so caching makes no sense.
        if absolute.contains("/log_in") || absolute.contains("login.microsoftonline") {
            crawler?.stop()
        }
        if !autoCrawlStarted && absolute.contains("user_dashboard") && Settings.autoCrawl {
            autoCrawlStarted = true
            startCrawl()
        }
    }

    private func clearCache() {
        OfflineStore.shared.clear()
        web.clearBrowserCache()
        status = "Cache cleared"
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
        .padding()
    }
}

// MARK: - Cache limit

struct CacheLimitView: View {
    @ObservedObject var model: AppModel
    @Environment(\.dismiss) private var dismiss
    @State private var limitMb: Double = Double(Settings.cacheLimitMb)

    var body: some View {
        NavigationView {
            VStack(alignment: .leading, spacing: 16) {
                Text(formatMb(Int(limitMb)))
                    .font(.headline)
                Slider(value: $limitMb, in: 100...8000, step: 100)
                Text("When the cache is full, older and less important pages are removed first.")
                    .font(.footnote)
                    .foregroundColor(.secondary)
                Spacer()
            }
            .padding()
            .navigationTitle("Cache limit")
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Cancel") { dismiss() }
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button("OK") {
                        model.setCacheLimit(Int(limitMb))
                        dismiss()
                    }
                }
            }
        }
        .onAppear { limitMb = Double(Settings.cacheLimitMb) }
        .navigationViewStyle(.stack)
    }

    private func formatMb(_ mb: Int) -> String {
        mb >= 1000 ? String(format: "%.1f GB", Double(mb) / 1000.0) : "\(mb) MB"
    }
}

#Preview {
    ContentView()
}
