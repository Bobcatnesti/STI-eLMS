# macOS wrapper - code and maintenance guide

This is the developer-facing guide to the macOS app: how the SwiftUI/WKWebView
shell, the crawler and the offline store fit together, and what to watch when
maintaining them. Build and install commands live in `macos/PLATFORM_GUIDE.md`; this
document does not repeat them. The project is an Xcode/XcodeGen project and
**cannot be built on Windows** - it needs macOS with Xcode 15+ and XcodeGen.

## 1. What this platform is

`macos/` is the macOS sibling of the iOS app: a native SwiftUI wrapper around
`WKWebView` for https://elms.sti.edu/ (STI's NeoLMS behind Microsoft Entra ID
SSO). It provides:

- a persistent WebKit session (`WKWebsiteDataStore.default()`), so cookies,
  local storage and WebKit's HTTP cache survive restarts;
- an in-app browser with Back / Forward / Home / Refresh controls, a floating
  cache menu and keyboard shortcuts;
- a breadth-first offline crawler that walks the LMS with the logged-in
  cookies and writes pages/assets into a shared-format offline store;
- cache-first browsing, an image-blocking "data saver" and a best-effort
  offline page preview when a navigation fails.

The bundle is `ph.sti.elmscache`, the display name is "STI eLMS", and the
deployment target is macOS 12.0.

## 2. Stack and project layout

- Language/UI: Swift 5.9, SwiftUI, AppKit, WebKit, Network, Combine, CryptoKit.
- Project generation: `project.yml` (XcodeGen) produces
  `STIeLMSCache.xcodeproj`; the generated project is git-ignored
  (`macos/.gitignore` ignores `*.xcodeproj`, `build/`, `DerivedData/`).
- Target: one macOS application target, `STIeLMSCache`, with scheme
  `STIeLMSCache` (build all, run Debug).
- Signing: automatic (`CODE_SIGN_STYLE: Automatic`), hardened runtime
  enabled, `COMBINE_HIDPI_IMAGES: YES`, marketing version 1.0.

Files under `macos/STIeLMSCache/`:

| File | Role | Shared with `ios/`? |
| --- | --- | --- |
| `STIeLMSCacheApp.swift` | `@main` entry point, launch-time setup | No |
| `ContentView.swift` | Root view, overlays, crawl orchestration, cache menu, cache-limit sheet | No |
| `WebView.swift` | `WebController` (WKWebView owner), navigation/UI/download delegates, `WebView` representable | No |
| `DebugLogView.swift` | Debug log sheet with Share and Save | No |
| `Info.plist` | Bundle metadata | No |
| `PrivacyInfo.xcprivacy` | Privacy manifest (no tracking or collected data; UserDefaults and file-timestamp API reasons) | No |
| `SiteCrawler.swift` | Breadth-first crawler and `CookieJar` | Yes |
| `OfflineStore.swift` | TSV index + content-addressed payload store | Yes |
| `Settings.swift` | `Settings`, `CacheItem`, `AppModel` | Yes |
| `NetworkMonitor.swift` | `NWPathMonitor` singleton | Yes |
| `DebugLog.swift` | 300-line in-memory log ring buffer (cleared when disabled) | Yes |

**Duplication rule:** the five shared Swift files are kept byte-for-byte
identical between `ios/` and `macos/`. Every fix to them must be applied to
both copies - there is no shared framework or symlink. The macOS-specific
files (`ContentView`, `WebView`, `DebugLogView`, the app entry point,
`Info.plist` and `PrivacyInfo.xcprivacy`) are where platform behavior belongs.

`Info.plist` only carries the usual bundle keys (display name "STI eLMS",
`NSHighResolutionCapable`, `NSPrincipalClass` = `NSApplication`,
`LSMinimumSystemVersion` from the deployment target). It declares no App
Transport Security exceptions, and no entitlements file is checked in.

The app icon lives in `Assets.xcassets/AppIcon.appiconset`: `icon_16`,
`icon_32`, `icon_64`, `icon_128`, `icon_256`, `icon_512` and `icon_1024` PNGs
mapped to the standard macOS 1x/2x slots. `project.yml` sets
`ASSETCATALOG_COMPILER_APPICON_NAME: AppIcon`. `scripts/make-icons.ps1`
regenerates the Android, Linux, iOS and Windows icons only, so a logo change
means replacing the macOS PNGs by hand.

## 3. Entry point and lifecycle

`STIeLMSCacheApp` (`@main struct ... : App`) is the only entry point. Its
`init()` runs before any scene is created and does three things:

1. `_ = NetworkMonitor.shared` - start the path monitor immediately. Its first
   update is asynchronous, and a crawl started before that update would
   otherwise be rejected as offline (the `A2-03` fix).
2. `DispatchQueue.global(qos: .utility).async { ... }` - drop preview temp
   files left by a previous run (`OfflineStore.shared.clearPreviewFiles()`)
   and parse `index.tsv` (`preload()`) on a worker instead of doing that disk
   work on the main thread during the first menu body update.
3. `DebugLog.enabled = Settings.debugEnabled` - mirror the saved preference
   into the log singleton.

`body` is a single `WindowGroup("STI eLMS")` containing `ContentView`, with
`.frame(minWidth: 480, idealWidth: 1024, minHeight: 640, idealHeight: 768)`
(the ideal size is the initial window size; the minimum keeps the overlays
usable when the window is shrunk). There is no `NSApplicationDelegate`;
`Info.plist` names `NSApplication` as the principal class and SwiftUI owns the
menu bar. The app has no explicit termination handler - the preview directory
is cleaned at the next launch, and WebKit's data store persists on its own.

`ContentView` owns `@StateObject private var model = AppModel()` and
`@StateObject private var web = WebController()`, and observes
`NetworkMonitor.shared`. Creating `WebController` constructs the `WKWebView`
and immediately loads `https://elms.sti.edu/`.

## 4. Component map

- **`WebController`** (`WebView.swift`) - `@MainActor final class ... :
  NSObject, ObservableObject`. Owns the single `WKWebView`, publishes
  `currentURL`, `isOffline`, `canGoBack`, `canGoForward`, `accountNotice` and
  `downloadStatus`, and implements `WKNavigationDelegate`, `WKUIDelegate` and
  `WKDownloadDelegate`. It also holds the theme scripts, the data-saver
  content rule, cookie bridging and download destination logic.
- **`WebView`** (`WebView.swift`) - tiny `NSViewRepresentable` that returns
  `controller.webView` and does nothing in `updateNSView`.
- **`ContentView`** (`ContentView.swift`) - composes the web view with four
  overlays: the offline panel, the top-leading navigation buttons, the
  top-trailing `CacheMenu`, and the bottom-leading status capsule (download
  messages take priority over crawl status). Owns `SiteCrawler` and the
  `crawling` / `crawlPending` / `autoCrawlStarted` / `autoCrawlStopped` state.
- **`CacheMenu`** - the floating menu: cache controls, "What to cache"
  toggles with per-category sizes, cache limit, clear cache and debug log.
- **`CacheLimitView`** - slider sheet (100 MB ... 8 GB) that applies the limit.
- **`AppModel`** (`Settings.swift`, shared) - observable mirror of
  `Settings`; every `@Published` change writes straight back to
  `UserDefaults`, and it memoizes the "What to cache" usage scan for 2 seconds.
- **`SiteCrawler`** (`SiteCrawler.swift`, shared) - workers, priority queues,
  fetch logic, completed-course learning and `Set-Cookie` parsing.
- **`CookieJar`** (`SiteCrawler.swift`, shared) - thread-safe cookie store
  with RFC 6265 domain/path/secure matching (`pathMatches` is shared with the
  web view's cookie-header builder).
- **`OfflineStore`** (`OfflineStore.swift`, shared) - disk store and index.
- **`NetworkMonitor`** (`NetworkMonitor.swift`, shared) - `NWPathMonitor`
  singleton exposing both main-thread `@Published` flags and a lock-protected
  snapshot for crawler workers.
- **`DebugLog`** (`DebugLog.swift`, shared) - 300-line ring buffer with
  `d`/`w` levels, and `report()` which appends state and settings. Setting
  `enabled` to false clears the buffer under its lock.
- **`DebugLogView`** (`DebugLogView.swift`) - monospaced log sheet; Share is an
  `NSButton` wired to `NSSharingServicePicker` (because `ShareLink` needs
  macOS 13), Save uses `NSSavePanel` with `debug-log.txt`.

## 5. Data flow

### 5.1 Startup and login

1. Launch setup runs (section 3), then `WebController.init` builds a
   `WKWebViewConfiguration` with the default data store, JavaScript enabled
   and `preferredContentMode = .desktop`, registers the document-start theme
   watcher and its `ThemeMessageHandler` (name `stielmsTheme`), creates the
   web view, sets delegates, enables magnification, loads the home URL, and
   asynchronously reads `navigator.userAgent` for the crawler.
2. Navigation policy keeps `http(s)` URLs on the internal host suffix list in
   the app: `sti.edu`, `neolms.com`, `microsoftonline.com`,
   `microsoftonline-p.com`, `microsoft.com`, `live.com`, `office.com`,
   `msauth.net`, `msftauth.net`, `windows.net`. The Entra ID redirect flow
   therefore completes inside the web view. Other hosts are handed to
   `NSWorkspace`.
3. Login state is detected with `loginCheckScript`: if the page contains
   `a[href="/log_in/form"]` it is `loggedout`, otherwise `loggedin`.
   Evaluation errors count as logged in - the crawler stops itself when the
   session expires.
4. On a dashboard load (`didFinish` with a URL containing `user_dashboard`),
   `checkAccount` runs `userIdScript`, which extracts a numeric id from
   `/user/(show|information|enrolled|completed)/<id>` markup. If it differs
   from `Settings.lastUserId`, `accountNotice` shows the "New account - old
   cached pages will be replaced" alert and `OfflineStore.demoteAll(keepClass:
   -1)` runs on a utility queue. Old entries are demoted, not deleted: they
   stay readable until eviction replaces them. WebKit's HTTP cache is then
   cleared without a reload (`clearBrowserCache(reload: false)`), so cache-first
   cannot serve the old account's pages, and `lastUserId` is saved.
5. Cookies live in `WKWebsiteDataStore.default().httpCookieStore`. The
   crawler's jar is seeded from a cookie-header snapshot and every
   `Set-Cookie` the crawler learns is written back into both the jar and the
   WebKit cookie store.

### 5.2 Browsing

- **Requests:** `WebController.request(for:)` sets
  `.returnCacheDataElseLoad` when cache-first is on, otherwise
  `.useProtocolCachePolicy`. Toggling cache-first reloads the current
  `http(s)` URL.
- **Navigation policy:** file URLs (offline previews) are always allowed.
  Internal hosts are allowed. External URLs are cancelled and opened with
  `NSWorkspace`; if no app handles them, an `NSAlert` offers "Copy Link" and,
  for web URLs, "Open in App". Only `http`, `https`, `mailto`, `tel` and `sms`
  are ever handed to the system; other schemes are ignored with a debug log
  line. A one-shot `InAppNavigation` allowance lets the user's "Open in App"
  choice past the external check. Only pages the web view actually loads are
  remembered as the reload/offline-retry target: an external link handed to
  the system opener is never recorded.
- **Downloads:** a navigation flagged `shouldPerformDownload`, or a main-frame
  response whose MIME type the web view cannot show, becomes a `WKDownload`.
  Destinations go to the user's Downloads folder and never overwrite:
  `name (1).ext`, `name (2).ext`, ... `DownloadDestinations` reserves each
  chosen path until the download finishes or fails. The status capsule shows
  a sticky "Downloading ..." message and a 4-second finished/failed message.
- **`target="_blank"`:** `WKUIDelegate.createWebViewWith` loads the original
  request (not just its URL: a form popup may be a POST whose body would
  otherwise be dropped) in the same web view with the configured cache policy
  (`request(for:)`) and returns nil, keeping one cookie jar.
- **Theme chrome:** a MutationObserver (150 ms debounce) recomputes the page
  background luminance - each ancestor background composited over the next,
  alpha included, from the white page canvas - and posts only on change;
  `didFinish` re-runs the same probe as a fallback. The window's `NSAppearance`
  switches between `darkAqua` and `aqua`, and the injected CSS themes the
  scrollbars.
- **Data saver:** blocks images through a compiled `WKContentRuleList`
  (`data-saver-images`, trigger `.*`, resource type `image`). It is compiled
  once per process, added/removed from the user content controller, and the
  page is reloaded on toggle.
- **Controls:** the top-left capsule has Back, Forward, Home and Refresh
  buttons with `.borderless` style and shortcuts Command-[, Command-],
  Shift-Command-H and Command-R (tooltips show them). Back/Forward are
  disabled from `canGoBack`/`canGoForward`, refreshed on commit, finish and
  failure. Two-finger trackpad swipes navigate back/forward as well
  (`allowsBackForwardNavigationGestures`).
- **Crashes:** if the WebContent process terminates, the web view reloads; on
  the third consecutive termination the counter resets and an alert
  ("Browser engine stopped") explains that the engine is part of macOS.

### 5.3 Crawling

`ContentView.startCrawl()`:

1. Refuses if a crawl is running or pending ("Caching already running"), and
   refuses when the network is known to be offline ("No internet connection").
2. Sets `crawlPending` synchronously so a double tap cannot start two
   crawlers, then checks `web.isLoggedOut` - caching never runs on the
   anonymous portal.
3. Seeds from `web.seedURL ?? WebController.homeURL`. `seedURL` is the current
   web-view URL when it is a real STI URL, otherwise `lastRemoteURL` - after an
   offline preview the web view shows `file://`, which the crawler would
   reject (0 pages).
4. Takes a cookie snapshot for the seed URL, builds
   `CookieJar(header:url:)` and a `SiteCrawler` with the web view's user agent
   (or `fallbackUserAgent`), a cookie provider, and `wifiRequired:
   { Settings.wifiOnly }`.
5. Wires callbacks: `onCookiesReceived` updates the jar and
   `WebController.storeCookies`; `onProgress` updates the status capsule
   ("Caching: N cached, M queued", or the pause note); `onFinished` shows
   "&lt;reason&gt; - N pages cached" and clears the running state.

Auto-crawl: navigating to a URL containing `user_dashboard` starts a crawl
when `Settings.autoCrawl` is on and neither latch is set. Leaving the dashboard
re-arms it. If the network state was unknown at that moment, the `isKnown` /
`isOnline` change handlers call `retryAutoCrawl()`. A user stop sets
`autoCrawlStopped` so a network change cannot restart the crawl while the
dashboard is still showing. Navigating to `/log_in` or a
`login.microsoftonline` URL stops the crawler.

Inside `SiteCrawler`:

- **Workers:** 2 normally, 1 when `physicalMemory <= 3 GiB` (with a 1.5 s
  politeness delay instead of 0.75 s, and lower page/seen caps). On a Mac the
  low-memory branch practically never triggers.
- **Queues:** eight FIFO queues, one per category, in crawl order:
  enrolled courses, messages, notifications, to-do, calendar, files, finished
  courses, other. The category value is the priority. A custom amortized
  O(1) `FIFO` avoids `Array.removeFirst()`.
- **Dedupe:** 64-bit FNV-1a of a canonicalized URL (drops `section_id` and
  `excalibur-click` query parameters); `seen` is capped at 100,000 normally,
  15,000 on weak hardware.
- **Same-site filter:** only `elms.sti.edu` and `*.sti.edu`. Logout, delete,
  `/auth/`, language-selector and account-configuration URLs are skipped.
- **Fetch:** a per-crawl `URLSession` with
  `.reloadIgnoringLocalCacheData`, 30 s request timeout, 120 s resource
  timeout, cookies disabled and `urlCache = nil`. A `ScopedCookieRedirect`
  delegate rebuilds the Cookie header on every redirect hop so the session
  cookie cannot leak to another host. Each fetch waits on a semaphore with a
  60 s timeout.
- **Rate limits:** HTTP 429/503 sets a shared 30 s backoff that pauses every
  worker; each URL is retried at most 3 times, then dropped with a log line.
  Paused (Wi-Fi-only or offline) and rate-limited URLs are requeued rather
  than lost to the dedupe set.
- **Stopping:** `stop()` clears `running`, cancels the in-flight `URLSession`
  tasks (so a stopped crawl does not wait out the 60 s fetch timeout) and
  broadcasts the queue condition; `finish()` still reports once.
- **Politeness:** each worker sleeps 0.75 s (1.5 s low-memory) after processing
  an item, and sleeps 5 s while paused.
- **Content filters:** MIME type plus the 16 "What to cache" toggles; bodies
  over 10 MB are skipped unless "Large files" is enabled. Only markup and CSS
  are parsed for links.
- **Completed courses:** `/user/completed/` pages are scanned for course ids,
  which mark matching course URLs as "finished" (lowest eviction priority).
- **Eviction weight (`keepClass`)**: finished courses 0, other 1, files 2,
  calendar 3, to-do 4, notifications 5, messages 6, enrolled courses 7.

### 5.4 Serving from cache / offline fallback

WKWebView has no public request-interception hook for `https` content, so the
crawler's store cannot transparently replace network responses (unlike
WebView2 on Windows or WebView on Android). What works:

- **Cache-first** prefers WebKit's own HTTP cache via
  `.returnCacheDataElseLoad`.
- **Data saver** blocks images.
- **Failure fallback:** `handleFailure` runs on navigation errors. It ignores
  non-`NSURLErrorDomain` errors and cancellations, takes
  `lastRequestedURL ?? webView.url` (must be `http(s)`), and proceeds when
  cache-first is on, the network monitor says offline, or the error is one of
  `NSURLErrorNotConnectedToInternet`, `NetworkConnectionLost`,
  `CannotFindHost`, `CannotConnectToHost` or `TimedOut`. On a utility queue it
  calls `OfflineStore.previewFileURL(for:)` and, on success, loads the preview
  with `loadFileURL(_:allowingReadAccessTo:)`; otherwise it sets `isOffline`,
  which shows the "You're offline" panel with a Retry button.
- **Clear cache** removes WebKit's disk/memory/offline-application caches
  (`WKWebsiteDataTypeDiskCache`, `MemoryCache`,
  `OfflineWebApplicationCache`), in addition to clearing the offline store.

The preview is a single HTML file: relative styles, scripts and images are not
served from the store, so pages can render unstyled or with missing assets.
Treat it as an emergency offline view, not a full offline browser. Only the
exact URL (or the URL without its fragment) is looked up, and the preview file
is named by the SHA1 of that URL with an extension derived from the MIME type.

## 6. Offline store

`OfflineStore` is a singleton over
`Application Support/STIeLMSCache/offline-cache` (falling back to the
temporary directory), with `index.tsv` inside it.

- **Index format** (shared with the Android, Windows and Linux apps):
  `url \t file \t mime \t time \t size \t keepClass [\t encoding]`.
  Lines with only five columns are old and mean raw bytes; the sixth column is
  the eviction priority; the optional seventh is the encoding. `size` is the
  plain (uncompressed) byte count, and a trailing `\r` from a CRLF index is
  stripped. The index is decoded lossily: invalid UTF-8 is replaced and a
  malformed line is skipped, so a crash-truncated line cannot discard every
  entry.
- **Encodings:** 0 = raw, 1 = legacy compressed (this app writes zlib through
  Apple's Compression framework for textual MIME types when it shrinks the
  payload; the reader also accepts gzip from other writers), 2 = zstd + eLMS
  dictionary (written by the Linux, Android and Windows apps, **not readable
  here**: Apple's Compression framework exposes no dictionary API; `read`
  returns nil for code 2).
- **Payload files** are named by the SHA1 of the stored bytes (validated as 40
  hex characters before any path is used). Identical content is stored once
  and shared; `fileRefs` counts references and only the last reference deletes
  a file. At index load, unreferenced files are swept as orphans.
- **Limit:** `limitBytes` is `clamp(cache_limit_mb, 1...1_000_000) * 1 MiB`;
  the default is 500 MB. `put` rejects a single payload larger than the
  limit.
- **Eviction:** entries older than 30 days (`ttlMs`) are evicted first, then
  lowest `keepClass`, then oldest, until the store fits the target. The TTL
  only reorders eviction - nothing is deleted on a timer. A `put`-triggered
  eviction targets `limit - min(limit/20, 32 MiB)` (for 500 MB: 475 MB), so
  the full sort and index rewrite happen after many pages instead of on every
  write. Changing the limit (`applyLimit`) evicts to the exact limit.
- **Writes:** compression and hashing happen before the lock; the payload
  write happens outside the lock; the index update, refcount change,
  eviction, append and compaction happen under the lock. A payload removed by
  a concurrent eviction between those steps is rewritten.
- **Reads:** only the index lookup is locked; reading and decompressing a
  payload is not. `has` checks the payload file after the lookup, and callers
  otherwise use `read`, `previewFileURL` or `mimeOf`.
- **Previews:** `previewFileURL` writes to
  `temporaryDirectory/STIeLMSCache-preview`, serialized on
  `STIeLMSCache.preview`, replacing the previous preview of the same URL and
  keeping at most 32 files.
- **Maintenance:** `clear()` empties the index, payloads and previews;
  `removeMatching` deletes one "What to cache" category and returns freed
  bytes; `demoteAll` lowers every entry's `keepClass` on an account change;
  `applyLimit` enforces a new limit; `visitEntries` walks the index under the
  lock for the menu's size labels.

## 7. Settings and menu surface

Preferences are `UserDefaults` keys shared with the other platforms
(`Settings.swift`):

| Key | Default | Meaning |
| --- | --- | --- |
| `cache_first` | false | Prefer WebKit's HTTP cache |
| `block_images` | false | "Data saver" |
| `wifi_only` | true | Crawl only on Wi-Fi/Ethernet |
| `auto_crawl` | false | Crawl when the dashboard opens |
| `cache_limit_mb` | 500 | Store limit |
| `debug_log` | false | In-app debug log |
| `last_user_id` | "" | Last eLMS account id seen |
| 16 `cache_*` toggles | all true except `cache_finished` | What to cache |

The floating `CacheMenu` (top right, `slider.horizontal.3` in a circle)
contains: Cache site; Stop caching (disabled unless a crawl runs); toggles for
Cache-first, Data saver, Wi-Fi Cache only and Auto-crawl dashboard; a "What to
cache" submenu with the 16 toggles and their cached sizes; Cache limit...;
Clear cache; Debug logging; Debug log....

Unchecking a "What to cache" entry prompts a destructive confirmation when
that category has stored data, and deletes it off the main thread
(`removeMatching`), reporting "Freed X". The cache-limit sheet is a slider from
100 to 8000 MB in steps of 100, 420 points wide, with the value shown in GB
from 1024 MB (1024-based, like the store's MiB accounting); OK calls
`AppModel.setCacheLimit`, which evicts on a utility queue.

The debug log sheet is at least 560x420 points, monospaced and selectable.
`DebugLog.report()` appends the offline entry count, byte total, limit, debug
flag and every setting to the 300-line log dump. Share opens
`NSSharingServicePicker`; Save writes `debug-log.txt` through `NSSavePanel`;
Close uses the cancel action.

## 8. Concurrency, limits and performance

- **Actors:** `WebController` is `@MainActor`. WK delegate protocol witnesses
  are `nonisolated` and hop back with `Task { @MainActor in ... }` before
  touching controller state (a warning under Swift 5.9, an error under
  Swift 6).
- **Locks:** `OfflineStore` (NSLock), `CookieJar` (NSLock), `DebugLog`
  (NSLock), the `NetworkMonitor` snapshot, `InAppNavigation` and
  `DownloadDestinations`. The crawler's queues use `NSCondition`.
- **Threads:** crawler workers run on the global utility queue; network
  callbacks, WebKit delegates and SwiftUI are main-thread. Heavy disk work
  (index preload, clear, demotion, preview writing, limit enforcement,
  category deletion) is explicitly pushed off the main thread.
- **Crawler limits:** 20,000 pages / 100,000 seen URLs normally (4,000 /
  15,000 low-memory), 2 workers (1), 0.75 s (1.5 s) delay, 30 s shared
  backoff, 3 retries, 10 MB large-file cutoff, 60 s per-fetch wait, 30 s
  request / 120 s resource timeouts.
- **Store limits:** 500 MB default, 100 MB...8 GB UI slider, 1 MB...~976 GB
  hard clamp, 30-day eviction TTL, 32 preview files, eviction slack
  `min(limit/20, 32 MiB)`.
- **UI limits:** 300 debug lines, 2 s usage-scan memoization, 150 ms theme
  debounce, 4 s auto-clearing download messages, 480x640 minimum window
  (1024x768 ideal).
- **Memory:** the index is held in a dictionary, `seen` is a set of 64-bit
  hashes, and each queue is a FIFO with a head index - all deliberate choices
  to keep long crawls cheap.

## 9. Build, test and CI

Local build (details in `macos/PLATFORM_GUIDE.md`): `cd macos`, `xcodegen generate`,
`open STIeLMSCache.xcodeproj`, set the signing team, run. Xcode 15+ and
XcodeGen (`brew install xcodegen`) are required. This cannot be done on
Windows.

There is no test target in `project.yml`. Verification is manual - the
"Not verified here" checklist in `macos/PLATFORM_GUIDE.md` (login persistence, crawl
growth, cache-first / data saver / Wi-Fi-only, Back/Forward/Home/Refresh, offline
fallback, limit eviction, Clear cache, debug Share/Save) is the current test
plan. CI compiles the unsigned universal app on a macOS runner, but no one has
run it from this project on a Mac; `project.yml` carries a TODO noting API
availability has never been checked by a compiler against the macOS 12
deployment target.

CI (`.github/workflows/build-release.yml`, job `macos`) runs on
`macos-26-intel`:

1. install XcodeGen, `xcodegen generate`;
2. `xcodebuild -project STIeLMSCache.xcodeproj -scheme STIeLMSCache
   -configuration Release -destination 'platform=macOS'
   ARCHS="arm64 x86_64" ONLY_ACTIVE_ARCH=NO -derivedDataPath build
   CODE_SIGNING_ALLOWED=NO CODE_SIGNING_REQUIRED=NO` - a universal, unsigned
   build;
3. package the `.app` into `STIeLMS.dmg` with `hdiutil` (UDZO);
4. upload the DMG artifact; the release job renames it
   `STIeLMS-<tag>-macos.dmg`.

The release notes tell users the DMG is unsigned and needs right-click ->
Open the first time. CI does not run any tests.

## 10. Common maintenance tasks

- **Fix shared behavior** (crawler, store, settings, network monitor, debug
  log): edit both `ios/STIeLMSCache/...` and `macos/STIeLMSCache/...`, keeping
  the files byte-for-byte identical. Diff them before committing.
- **Add a setting:** add the key/default in `Settings.swift`, a `@Published`
  mirror with a `didSet` in `AppModel`, and a toggle in `CacheMenu`
  (`ContentView.swift`). If the crawler reads it, also wire it through
  `SiteCrawler.Config.fromSettings()` or the initializer closure.
- **Add a "What to cache" category:** extend `Settings.cacheItems`,
  `defaultFor`, `cacheKeyFor`, the `SiteCrawler.Config` field and
  `fromSettings`, `shouldCache`, and (if it has a priority) the crawler
  category/`keepClass` mapping. Keep the key names aligned with the other
  platform apps.
- **Change cached hosts:** `WebController.homeURL`, `internalHostSuffixes`,
  `isSTIURL` and `isSafeExternalScheme` live in `WebView.swift`; the crawler
  has its own same-site filter and skip list in `SiteCrawler.enqueue`. Update
  all of them together or logins/crawls will diverge.
- **Update the icon:** replace the PNGs in
  `Assets.xcassets/AppIcon.appiconset` by hand; the icon script does not cover
  macOS.
- **Change the cache limit range:** the slider is in `CacheLimitView`
  (`ContentView.swift`), the clamp is in `OfflineStore.limitBytes`, and the
  documented default is in `Settings.cacheLimitMb`.
- **Bump the version:** `MARKETING_VERSION` and `CURRENT_PROJECT_VERSION` in
  `project.yml`; `Info.plist` reads both from build settings.
- **Add diagnostics:** call `DebugLog.d/w` (autoclosured, so disabled
  logging costs almost nothing); `report()` automatically includes store and
  settings state.
- **Add a platform capability:** put it in the macOS-specific files
  (`WebView.swift`/`ContentView.swift`) instead of the shared ones when iOS
  cannot support it.

## 11. Gotchas and known limitations

- **No local build on Windows or this machine:** CI compiles it on macOS
  runners, but nobody has built it locally here; expect compiler fixes on the
  first local Mac build.
- **Duplicated sources:** a fix in only one of `ios/` or `macos/` silently
  drifts the platforms apart.
- **Best-effort offline serving:** WKWebView cannot intercept `https`
  subresources, so a cached preview is one HTML file without its relative
  assets. Only exact-URL (or fragment-stripped) previews work.
- **Encoding 2 is unreadable:** zstd + dictionary pages written by the Linux,
  Android and Windows apps return nil on Apple platforms; there is a TODO for
  when a system dictionary API exists.
- **Huge downloads are buffered:** `URLSession` completes the response body
  before the MIME/size checks run, so an oversized file is downloaded once
  and then discarded (TODO `A4`).
- **Cookie snapshot is lossy:** the jar seeds plain `name=value` pairs as
  host-scoped cookies (path `/`, no expiry). Cookies learned from
  `Set-Cookie` keep their full attributes and are validated against the
  responding host before being stored.
- **Network state starts unknown:** until `NWPathMonitor` delivers its first
  update, `isKnown` is false; the UI allows a crawl in that window and the
  crawler itself re-checks connectivity per item. "Wi-Fi Cache only" requires
  `.wifi` or `.wiredEthernet`, so a Mac on a hotspot or USB tether pauses.
- **Low-memory branch:** the `physicalMemory <= 3 GiB` fallback exists for iOS
  devices; Macs practically never take it.
- **`target="_blank"`** never opens a second WebKit window; it reuses the main
  web view by design.
- **Swift 6:** the nonisolated delegate witnesses are a warning under Swift
  5.9 and will be errors under Swift 6 strict concurrency; the project pins
  `SWIFT_VERSION: "5.9"`.
- **`ShareLink`** is unavailable on the macOS 12 deployment target, hence the
  AppKit share button.
- **No sandbox entitlement** is checked in; the app relies on hardened
  runtime plus automatic signing. Add an App Sandbox entitlement before any
  Mac App Store submission (the privacy manifest is already checked in).
- **The "You're offline" panel is also shown for non-network failures**
  (when none of the offline/fallback conditions match), because `handleFailure`
  sets `isOffline` in that branch too - the label is broader than the actual
  cause.
- **The index only compacts on eviction or removal:** normal operation
  appends lines, so `index.tsv` can contain stale lines until a compaction
  (the in-memory index is authoritative during a session).
- **Account switching demotes, never wipes:** old-account pages remain
  readable until eviction, which can be surprising after a login change.
