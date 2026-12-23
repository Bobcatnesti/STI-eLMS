# macOS app

SwiftUI + WKWebView wrapper with an offline crawler and cache controls - the
macOS sibling of the iOS app. **Cannot be built on Windows** - this needs
macOS with Xcode 15+ (and XcodeGen, `brew install xcodegen`).

> **Duplicated sources:** `ios/` and `macos/` share five Swift files
> (`DebugLog`, `NetworkMonitor`, `OfflineStore`, `Settings`, `SiteCrawler`)
> that are kept byte-for-byte identical - apply every fix to both copies.
> `ContentView`, `WebView`, `DebugLogView`, the app entry point and the
> `Info.plist` are platform-specific.

## Generate and build

```bash
cd macos
xcodegen generate
open STIeLMSCache.xcodeproj
```

Then build and run from Xcode (set your signing team first).

## Behavior

- Persistent `WKWebsiteDataStore.default()`: cookies, local storage and
  WKWebView's HTTP cache (memory + disk) survive restarts. WKWebView does not
  use `URLCache.shared`; the crawler's `URLSession` bypasses the HTTP cache
  (`.reloadIgnoringLocalCacheData`).
- Entra ID redirects stay in the app; other hosts open in the default browser.
  If nothing can open the link, an alert shows the URL with Copy Link, and web
  links can optionally be opened inside the app.
- `target="_blank"` links are loaded in the same web view so the session stays in
  one cookie jar.
- Full-window web view with Back / Forward / Home / Refresh buttons (top left,
  Command-[, Command-], Shift-Command-H, Command-R) and a floating menu (top right):
  - Cache site / Stop caching
  - Cache-first, Data saver, Wi-Fi Cache only, Auto-crawl dashboard
  - What to cache (16 toggles)
  - Cache limit slider (100 MB .. 8 GB)
  - Clear cache
  - Debug logging + Debug log sheet (Share / Save; turning logging off clears the log)

## Offline cache

The crawler (`SiteCrawler.swift`) walks the site with the logged-in cookies,
starting at the current page (or the last real STI page when an offline
preview is showing), and stores pages/assets in
`Application Support/STIeLMSCache/offline-cache` with a TSV index
(`url \t file \t mime \t time \t size \t keepClass [\t encoding]`) and
content-addressed SHA1 file names: identical payloads are stored once and
shared, and text pages are compressed at rest (encoding 1 - legacy compressed -
via the Compression framework; 0 is raw and the column is absent on old index
lines; the size column is the plain byte count and CRLF indexes are tolerated)
- the same format as the Android, Windows and Linux apps. Code 1 may hold gzip,
zlib-wrapped deflate or raw deflate depending on the writer: the Apple apps
write zlib, Linux writes gzip when it has no dictionary, and the Android and
Windows apps only write 0 or 2. The Linux, Android and Windows apps also write
encoding 2 (zstd + a trained eLMS dictionary); Apple's Compression framework
has no dictionary API, so the Apple apps keep writing encoding 1 (zlib) and
cannot read encoding 2 (TODO when a system API exists).
When the cache exceeds the limit,
entries with the lowest keep class (finished courses first, then other pages,
files, calendar, to-do, notifications, messages, enrolled courses) are evicted.

Two workers run normally, with a ~750 ms politeness delay per worker, a shared
30 s back-off on HTTP 429/503 (both workers wait; each URL is retried at most
3 times and then dropped with a log entry), same-site filtering, FNV-1a URL
dedupe and completed-course learning from `/user/completed/` pages. Paused or
rate-limited URLs are requeued instead of being lost to the dedupe set. (The
one-worker / longer-delay low-memory fallback in the shared code triggers at
`physicalMemory` <= 3 GiB: that is an iOS-device setting, and no Mac that can
run this app has so little RAM, so Macs practically never take it.)

`URLSession` buffers a response body before the MIME/size checks run, so a
huge file is downloaded once before it is discarded (TODO: cancel from a
streaming delegate on the response headers).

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

All cache types are enabled by default except "Finished course", matching
Windows. Auto-crawl is off by default.

## Notes

- Deployment target: macOS 12. Bundle id: `ph.sti.elmscache`.
- Wi-Fi detection uses `NWPathMonitor` (Network framework); "Wi-Fi Cache only"
  requires `.wifi` or `.wiredEthernet`. The monitor starts at app launch, so the
  first crawl already sees the real path state (and auto-crawl retries when the
  path becomes known).
- Cookies are snapshotted from `WKHTTPCookieStore` when a crawl starts. The
  snapshot carries only plain `name=value` pairs, so the crawler's jar
  rebuilds them as host-scoped cookies (path `/`, no expiry); cookies learned
  from `Set-Cookie` keep their domain, path, expiry and secure flag, and only
  cookies matching the request URL are sent. `Set-Cookie` responses (parsed
  against the final response URL, and only accepted for a real multi-label
  domain of the responding host) update both the jar and `WKHTTPCookieStore`.
- Offline preview files live in a temp directory, are replaced per URL and are
  capped at 32 files.
- The app icon is the STI icon resized into the standard macOS icon sizes and
  checked in under `Assets.xcassets/AppIcon.appiconset`. `scripts/make-icons.ps1`
  regenerates the Android, Linux, iOS and Windows icons only - it does not
  touch the macOS set, so replace those PNGs by hand if the logo changes.

## Not verified here

This project was written on Windows and has never been compiled on this
machine (CI builds it unsigned on macOS runners). On a Mac:

1. `xcodegen generate`, then build in Xcode and fix anything the compiler flags.
2. Log in through Entra ID and confirm the session persists across launches.
3. Run a crawl and check the offline store grows (Debug log shows entries/bytes).
4. Turn on Cache-first / Data saver / Wi-Fi Cache only and confirm they take effect; check Back / Forward / Home / Refresh.
5. Go offline, open a crawled page and confirm the `loadFileURL` fallback shows.
6. Check the cache limit slider evicts entries and "Clear cache" empties the store.
7. Debug log sheet: Share (NSSharingServicePicker) and Save (NSSavePanel) work.

## Audit notes

The app is compiled unsigned in CI on macOS runners (universal DMG), but there
is no Mac in the development environment and no runtime verification: all
behavior findings are inspection-based, and the checklist above is the manual
test plan. Open code-level items are tracked in `DEVELOPMENT.md` (section 11).
