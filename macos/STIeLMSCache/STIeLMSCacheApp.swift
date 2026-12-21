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
        DebugLog.enabled = Settings.debugEnabled
    }

    var body: some Scene {
        WindowGroup("STI eLMS") {
            ContentView()
                .frame(minWidth: 480, minHeight: 640)
        }
    }
}
