[← Back to README](../README.md)

# iOS

SwiftUI + WKWebView wrapper, offline crawler, cache controls. Target iOS 15, bundle `ph.sti.elmscache`. Needs macOS, Xcode 15+, XcodeGen (`brew install xcodegen`); not buildable on Windows. Internals: [DEVELOPMENT.md](DEVELOPMENT.md).

Shared with `macos/` (byte-identical, fix both): `DebugLog`, `NetworkMonitor`, `OfflineStore`, `Settings`, `SiteCrawler`. Rest is platform-specific.

## Build

```bash
cd ios
xcodegen generate
open STIeLMSCache.xcodeproj
```

Set signing team, run on simulator/device.

## Usage

- Persistent session (cookies, local storage, WebKit HTTP cache). Entra ID stays in-app; other hosts -> Safari (failure alert: Copy Link / open inside for web). `_blank` loads in same view.
- Floating menu (top right): Refresh, Cache site / Stop caching, Cache-first, Data saver, Wi-Fi Cache only, Auto-crawl dashboard, What to cache (16), Cache limit (100 MB - 8 GB), Clear cache, Debug logging + log sheet (Share/Save; disabling clears).
- Defaults: all cache types except Finished course; auto-crawl off.
- Updates: asks notification permission at launch; checks GitHub Releases at launch and periodically; notifies once per new version; never installs.
- Wi-Fi only requires `.wifi`/`.wiredEthernet`. Crawl runs foreground only (iOS suspends).
- Saved debug logs: app Documents (visible in Files).
- Offline view is best-effort (no `https` interception): single cached HTML page after a failed load, may lack styles/images; an emergency view, not an offline browser.
- Files over 10 MB with Large files off are still downloaded once before being discarded.
- Crawler starts at the current page (last real STI page during an offline preview). Store: `Application Support/STIeLMSCache/offline-cache`; format, eviction, limits, settings keys: DEVELOPMENT.md, [../ARCHITECTURE.md](../ARCHITECTURE.md).

## Verification (never run on a Mac; CI builds unsigned simulator + device)

All behavior findings are inspection-based. Manual test plan:

1. `xcodegen generate`, build, fix compiler errors.
2. Entra ID login persists across launches.
3. Crawl grows store (Debug log entries/bytes).
4. Cache-first / Data saver / Wi-Fi only take effect.
5. Offline: crawled page loads via `loadFileURL` fallback.
6. Limit slider evicts; Clear cache empties.
7. Debug sheet Share/Save.

Open items: DEVELOPMENT.md "Gotchas and known limitations".
