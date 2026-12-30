import SwiftUI
import Foundation
import AppKit

@main
struct STIeLMSCacheApp: App {
    @NSApplicationDelegateAdaptor(AppLifecycleDelegate.self) private var appDelegate
    init() {
        // WKWebView keeps its HTTP cache (memory + disk) inside the default
        // WKWebsiteDataStore, not in URLCache.shared, so there is nothing to
        // size here; "Clear cache" removes the WebKit cache. The crawler's
        // URLSession bypasses the HTTP cache (.reloadIgnoringLocalCacheData).
        // Start the path monitor now: its first update is asynchronous, and
        // a crawl started before it arrives would otherwise be rejected as
        // offline (A2-03).
        _ = NetworkMonitor.shared
        // The first menu body reads the offline index for its size labels:
        // parse it on a worker instead of blocking the main thread. Preview
        // temp files left by a previous run are dropped there too (disk work).
        DispatchQueue.global(qos: .utility).async {
            OfflineStore.shared.clearPreviewFiles()
            OfflineStore.shared.preload()
        }
        DebugLog.enabled = Settings.debugEnabled
    }

    var body: some Scene {
        WindowGroup("STI eLMS") {
            ContentView()
                // Ideal size is the initial window size; the minimum keeps
                // the overlays usable when the user shrinks it.
                .frame(minWidth: 480, idealWidth: 1024,
                       minHeight: 640, idealHeight: 768)
        }
    }
}
