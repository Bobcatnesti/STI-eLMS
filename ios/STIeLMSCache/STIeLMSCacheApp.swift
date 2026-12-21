import SwiftUI
import Foundation

@main
struct STIeLMSCacheApp: App {
    init() {
        // Big persistent HTTP cache: pages and assets are reused instead of
        // re-downloaded. Cookies/session live in the default WKWebsiteDataStore.
        URLCache.shared = URLCache(
            memoryCapacity: 32 * 1024 * 1024,
            diskCapacity: 512 * 1024 * 1024,
            diskPath: "sti-elms-cache"
        )
    }

    var body: some Scene {
        WindowGroup {
            ContentView()
        }
    }
}
