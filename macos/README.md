# macOS app

SwiftUI + WKWebView wrapper with an offline crawler and cache controls - the
macOS sibling of the iOS app. **Cannot be built on Windows** - this needs
macOS with Xcode 15+ (and XcodeGen, `brew install xcodegen`).

## Generate and build

```bash
cd macos
xcodegen generate
open STIeLMSCache.xcodeproj
```

Then build and run from Xcode (set your signing team first).

## Behavior

- Persistent `WKWebsiteDataStore.default()`: cookies and local storage survive restarts.
- 512 MB shared `URLCache` for the HTTP cache.
- Entra ID redirects stay in the app; other hosts open in the default browser.
- `target="_blank"` links are loaded in the same web view so the session stays in
  one cookie jar.
- Full-window web view with a floating menu (top right):
  - Cache site / Stop caching
  - Cache-first, Data saver, Wi-Fi Cache only
  - What to cache (16 toggles)
  - Cache limit slider (100 MB .. 8 GB)
  - Clear cache
  - Debug logging + Debug log sheet (Share / Save)

## Offline cache

The crawler (`SiteCrawler.swift`) walks the site with the logged-in cookies,
starting at the current page, and stores pages/assets in
`Application Support/STIeLMSCache/offline-cache` with a TSV index
(`url \t file \t mime \t time \t size \t keepClass`) and SHA1 file names - the
same format as the Android and Windows apps. When the cache exceeds the limit,
entries with the lowest keep class (finished courses first, then other pages,
files, calendar, to-do, notifications, messages, enrolled courses) are evicted.

Two workers run normally, one on low-memory devices
(`ProcessInfo.physicalMemory` <= 3 GB), with a ~750 ms politeness delay per
worker, 30 s back-off on HTTP 429/503, same-site filtering, FNV-1a URL dedupe
and completed-course learning from `/user/completed/` pages.

## Known limitation: offline serving is best-effort

WKWebView does not expose a request-interception hook for `https` content, so
the crawler's cache cannot transparently replace network responses (unlike
WebView2 on Windows or WebView on Android). What works here:

- **Cache-first** sets the `URLRequest` cache policy to
  `.returnCacheDataElseLoad`, so the WebKit HTTP cache is preferred.
- **Data saver** blocks images through a `WKContentRuleList` (the only public
  image-blocking API).
- When a navigation fails and the network is offline (or cache-first is on),
  the app loads the cached page from disk via `loadFileURL` if it exists.

A cached page loaded that way is a single HTML file: its relative styles,
scripts and images are not served from the offline store, so it can render
unstyled or with missing assets. Treat it as an emergency offline view, not a
full offline browser.

## Settings keys (UserDefaults, shared with the other platforms)

`cache_first`, `block_images` (data saver), `wifi_only`, `auto_crawl`,
`cache_limit_mb`, `debug_log`, and the 16 `cache_*` toggles
(`cache_enrolled`, `cache_finished`, `cache_messages`, `cache_notifications`,
`cache_todo`, `cache_calendar`, `cache_files`, `cache_other_pages`,
`cache_images`, `cache_styles`, `cache_scripts`, `cache_docs`, `cache_pdf`,
`cache_video`, `cache_audio`, `cache_large_files`).

Everything is enabled by default except "Finished course", matching Windows.

## Notes

- Deployment target: macOS 12. Bundle id: `ph.sti.elmscache`.
- Wi-Fi detection uses `NWPathMonitor` (Network framework); "Wi-Fi Cache only"
  requires `.wifi` or `.wiredEthernet`.
- Cookies are snapshotted from `WKHTTPCookieStore` when a crawl starts.
- The app icon is the STI icon resized into the standard macOS icon sizes.

## Not verified here

This project was written on Windows and has never been compiled. On a Mac:

1. `xcodegen generate`, then build in Xcode and fix anything the compiler flags.
2. Log in through Entra ID and confirm the session persists across launches.
3. Run a crawl and check the offline store grows (Debug log shows entries/bytes).
4. Turn on Cache-first / Data saver / Wi-Fi Cache only and confirm they take effect.
5. Go offline, open a crawled page and confirm the `loadFileURL` fallback shows.
6. Check the cache limit slider evicts entries and "Clear cache" empties the store.
7. Debug log sheet: Share (NSSharingServicePicker) and Save (NSSavePanel) work.
