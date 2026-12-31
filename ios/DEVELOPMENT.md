# iOS

## Stack and source map

Swift 5.9, SwiftUI and WKWebView; deployment target iOS 15; bundle ID ph.sti.elmscache. XcodeGen generates the project from project.yml.

| Source | Responsibility |
| --- | --- |
| STIeLMSCacheApp.swift / ContentView.swift | App lifecycle, crawl orchestration, status and menu UI |
| WebView.swift | WKWebView lifecycle, navigation, cookies, downloads and offline preview |
| SiteCrawler.swift | Priority queues, URLSession workers and scoped cookie redirects |
| OfflineStore.swift | TSV index, payload storage, compression, eviction and previews |
| Settings.swift / NetworkMonitor.swift / DebugLog.swift | Shared settings, network state and diagnostics |
| ReleaseUpdateChecker.swift | GitHub release checks and background refresh scheduling |

Five files are shared verbatim with macOS: DebugLog.swift, NetworkMonitor.swift, OfflineStore.swift, Settings.swift and SiteCrawler.swift. Keep both copies identical.

## Build and verify

On macOS:

    cd ios
    xcodegen generate
    open STIeLMSCache.xcodeproj

Select a signing team for device installation. CI builds an unsigned universal simulator app and an unsigned device IPA. There is no test target; CI is a compile/package check.

## Platform constraints

- WKWebView owns the persistent session. External links open through the system browser.
- No app-level HTTPS resource interception. On eligible load failures, the app loads a cached main-document preview; linked CSS, scripts and images may be unavailable.
- Crawler workers run while the app is active. iOS may suspend the app; background refresh is used for release checks, not crawling.
- The Apple store writes legacy encoding 1 and cannot decode zstd-dictionary encoding 2. The shared format is documented in [../ARCHITECTURE.md](../ARCHITECTURE.md).
- Account changes currently demote old entries and clear WebKit caches; they do not guarantee that old app-store content is inaccessible.
- Data resides in the app container, including Application Support/STIeLMSCache/offline-cache. The offline store is not application-encrypted.

For common store invariants and CI policy, see [../MAINTENANCE.md](../MAINTENANCE.md).
