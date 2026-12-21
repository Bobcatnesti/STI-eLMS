import SwiftUI
import Foundation

@main
struct STIeLMSCacheApp: App {
    init() {
        // WKWebView keeps its HTTP cache (memory + disk) inside the default
        // WKWebsiteDataStore, not in URLCache.shared, so there is nothing to
        // size here; "Clear cache" removes the WebKit cache. The crawler's
        // URLSession bypasses the HTTP cache (.reloadIgnoringLocalCacheData).
        // Drop preview temp files left behind by a previous run.
        OfflineStore.shared.clearPreviewFiles()
        // Start the path monitor now: its first update is asynchronous, and
        // a crawl started before it arrives would otherwise be rejected as
        // offline (A2-03).
        _ = NetworkMonitor.shared
        DebugLog.enabled = Settings.debugEnabled
    }

    var body: some Scene {
        WindowGroup("STI eLMS") {
            ContentView()
                .frame(minWidth: 480, minHeight: 640)
        }
    }
}
