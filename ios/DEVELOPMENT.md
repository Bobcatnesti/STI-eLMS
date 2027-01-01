[← Back to README](../README.md)

# iOS code guide (+ shared Apple sources)

Swift 5.9, SwiftUI + WKWebView on `https://elms.sti.edu/`; display name "STI eLMS", target `STIeLMSCache`, iOS 15, iPhone/iPad (`TARGETED_DEVICE_FAMILY "1,2"`). Build/usage: [PLATFORM_GUIDE.md](PLATFORM_GUIDE.md). macOS differences: [../macos/DEVELOPMENT.md](../macos/DEVELOPMENT.md). Sections 4-6 and 8 cover files shared by both.

## 1. Layout

`project.yml` (XcodeGen; `.xcodeproj` not committed): `SWIFT_VERSION 5.9`, `bundleIdPrefix ph.sti`, sources = `STIeLMSCache/` minus `Info.plist` (new files auto-included on `xcodegen generate`), `INFOPLIST_FILE: STIeLMSCache/Info.plist`, `GENERATE_INFOPLIST_FILE: NO`, local defaults `MARKETING_VERSION "1.0"`, `CURRENT_PROJECT_VERSION "1"`, `STI_ELMS_RELEASE_TAG "v0.0.0-dev"` (CI overrides all three), `AppIcon`. TODO A23: availability never compiler-checked against iOS 15.

| File (`STIeLMSCache/`) | Scope | Role |
| --- | --- | --- |
| `STIeLMSCacheApp.swift` | iOS | `@main`, startup |
| `ContentView.swift` | iOS | root, crawl orchestration, auto-crawl latches, status capsule, offline overlay, `CacheMenu`, `CacheLimitView` |
| `WebView.swift` | iOS | `WebController`, `WebView` representable, delegates, cookies, theme JS, `InAppNavigation`, `DownloadDestinations` |
| `ReleaseUpdateChecker.swift` | iOS (macOS has its own) | GitHub release check, notification; `AppLifecycleDelegate` |
| `DebugLogView.swift` | iOS | log sheet, `ShareSheet` (`UIActivityViewController`), Save |
| `Info.plist` | iOS | display name, `UIBackgroundModes fetch`, `BGTaskSchedulerPermittedIdentifiers`, `STIElMSReleaseTag`, `UIFileSharingEnabled`, `LSSupportsOpeningDocumentsInPlace`, empty launch screen, 4 orientations |
| `PrivacyInfo.xcprivacy` | iOS | no tracking/collection; UserDefaults + file-timestamp reasons (A16) |
| `Settings.swift` | shared | `CacheItem`, `Settings` keys, `AppModel` |
| `NetworkMonitor.swift` | shared | `NWPathMonitor`: main-thread `@Published` + locked snapshot |
| `DebugLog.swift` | shared | 300-line ring buffer + `report()` (state + settings) |
| `OfflineStore.swift` | shared | `OfflineEntry`, index, payloads, previews |
| `SiteCrawler.swift` | shared | `SiteCrawler`, `CookieJar` (static `pathMatches` also used by WebView) |

Frameworks: UIKit, WebKit (`WKDownload`, `WKContentRuleList`, `WKHTTPCookieStore`), Network, BackgroundTasks, UserNotifications, CryptoKit `Insecure.SHA1`, `NSData` zlib.

## 2. Lifecycle

App `init()`: touch `NetworkMonitor.shared` (first path update async; early crawl would read offline, A2-03); utility queue: `clearPreviewFiles()` then `preload()` (parse index off main; menu reads store for size labels); `DebugLog.enabled = Settings.debugEnabled`. `WindowGroup { ContentView() }`; `@StateObject` `AppModel`, `WebController`; `@State` crawler + latches. Crawling has no background handling.

### Update check (`ReleaseUpdateChecker`)

- `AppLifecycleDelegate` (`@UIApplicationDelegateAdaptor`): registers `BGAppRefreshTask` `ph.sti.elmscache.release-refresh` (requested >= 12 h apart, iOS decides), requests notification permission at launch, then checks; 12 h in-process timer.
- Also has an `applicationDidBecomeActive` check, but SwiftUI apps use scenes, so iOS likely never calls it (unverified).
- `GET api.github.com/repos/Bobcatnesti/STI-eLMS/releases/latest` (12 s timeout); compares numbers in `tag_name` with `STIElMSReleaseTag` (dev build sees any release as newer).
- One notification per tag (`STIeLMS.lastNotifiedRelease`), tap opens release page. No menu item, no install.

## 3. WebView

- `WebController` `@MainActor`; `websiteDataStore = .default()`, JS, `.mobile` content mode, document-start theme script + `stielmsTheme` handler (held weakly to break retain cycle), back/forward gestures, no link preview; loads home via `request(for:)`: cache-first -> `.returnCacheDataElseLoad` else `.useProtocolCachePolicy`.
- UA: `navigator.userAgent` at startup; `fallbackUserAgent` until then.
- Delegate witnesses `nonisolated`, hop with `Task { @MainActor }` (Swift 5.9 warning, Swift 6 error).
- `isInternal` (suffix or subdomain): `sti.edu`, `neolms.com`, `microsoftonline.com`, `microsoftonline-p.com`, `microsoft.com`, `live.com`, `office.com`, `msauth.net`, `msftauth.net`, `windows.net`. External -> `UIApplication.shared.open`; unhandled -> alert (Copy Link, Open in App for http(s), Cancel). `InAppNavigation`: locked one-shot allowance. Only http/https/mailto/tel/sms (`isSafeExternalScheme`); others logged, ignored.
- `decidePolicyFor`: records `lastRequestedURL` for loaded main-frame navigations (not `file:`, not external), `lastRemoteURL` only if `isSTIURL` (`sti.edu`/subdomain; login hosts never crawl seeds). Allows `file:`. `shouldPerformDownload` -> `.download`. Non-displayable main-frame MIME -> download (subframe responses never).
- `_blank`: `createWebViewWith` loads the original request (keeps POST) with same cache policy, returns nil.
- Downloads -> `Documents/Downloads`, `name (1).ext`; `NSLock`-reserved until done (WebKit creates file after callback). Status "Downloading ..."/finished/failed; non-sticky clears 4 s.
- `didFinish`: clear offline, reset crash count, publish `currentURL`, theme probe, update `lastRemoteURL`, account check. WebContent terminate: reload; 3rd consecutive -> "Browser engine stopped" alert, no loop (engine ships with iOS; nothing to reinstall).
- Theme: MutationObserver (150 ms), effective bg luminance (ancestors alpha-composited from white; `0.299R+0.587G+0.114B` < 0.5 = dark), posts on change; `applyPageTheme` overrides window/root VC `userInterfaceStyle`; page scripts inject dark scrollbars.
- Login check `loginCheckScript`: `a[href="/log_in/form"]` -> loggedout; errors = logged in (crawler self-stops).
- Account: dashboard `userIdScript` (`/user/(show|information|enrolled|completed)/<id>`); non-empty different `lastUserId` -> `accountNotice`, `demoteAll(keepClass: -1)` (utility), `clearBrowserCache(reload: false)` (else cache-first serves old account), then save id.
- Cache-first toggle reloads http(s). Data saver: `WKContentRuleList` blocking `resource-type: image`, reload.
- `handleFailure` (`NSURLErrorDomain`, not cancelled): keep failed URL; if cache-first, offline, or not-connected/connection-lost/cannot-find-host/cannot-connect/timeout -> `previewFileURL(for:)` (utility), `loadFileURL` (dir-scoped); no copy or other error -> `isOffline` panel + Retry (shown even when online).
- `reload()` from panel targets `lastRequestedURL`; Refresh reloads shown page (`file://` preview -> last request/home).
- `clearBrowserCache(reload:)`: disk, memory, offline-app caches (not `URLCache.shared`, unused). "Clear cache" clears these plus the offline store.

## 4. Crawler (shared)

`startCrawl()` (ContentView): refuse if running/pending (`crawlPending` set synchronously vs double tap) or known offline; `isLoggedOut` -> "Log in to eLMS first - caching only runs while logged in"; seed `web.seedURL ?? homeURL` (`seedURL` = current STI URL else `lastRemoteURL`, never `file://`); `CookieJar(header: web.cookieHeader(for:), url:)`; `SiteCrawler(store:startUrl:userAgent:cookieProvider:wifiRequired:)`; wire `onCookiesReceived` (jar + `WKHTTPCookieStore`), `onProgress`, `onFinished`; `start()`.

- Cookie snapshot is `name=value` only: host-scoped, path `/`, no expiry. `Set-Cookie`-learned cookies keep domain/path/expiry/secure; RFC 6265 matching; accepted only for real multi-label domain of responding host, parsed on final URL, split safely (Expires commas).
- 8 FIFO queues = priority: enrolled 0, messages 1, notifications 2, to-do 3, calendar 4, files 5, finished 6, other 7. `FIFO` = array + head index (amortized O(1), reclaim after 256).
- Scope `elms.sti.edu`/`*.sti.edu`; skip logout, delete, `/auth/`, language, account-config. FNV-1a 64 of canonical URL (drop `section_id`, `excalibur-click`), capped set.
- Completed ids from `/user/completed/` -> `completedIds`; matching course URLs = finished.
- Limits: 20000 pages / 100000 seen, 2 workers, 750 ms each; low-memory (`physicalMemory <= 3 GiB`): 4000 / 15000, 1 worker, 1.5 s.
- 429/503: shared 30 s backoff, max 3 retries then drop (logged). Paused (Wi-Fi/offline) requeued; paused sleep 5 s.
- `URLSession`: `.reloadIgnoringLocalCacheData`, no `urlCache`, no auto cookies, 30 s request / 120 s resource; `ScopedCookieRedirect` rewrites Cookie per hop; 60 s semaphore wait then cancel. Only 200 stored.
- MIME + 16 toggles filter; > 10 MB skipped unless large files. Full body buffered before checks (TODO A4: cancel on response headers from a streaming delegate).
- keepClass: enrolled 7, messages 6, notifications 5, to-do 4, calendar 3, files 2, other 1, finished 0. Markup parsed for links/completed, CSS for `url()`.
- End: "Finished", "Stopped", "Page limit reached", "Session expired - log in again". `stop()` clears `running`, cancels in-flight tasks, broadcasts; `finish()` reports once.
- Threads: utility-queue workers, `NSCondition`; empty-queue-with-in-flight wait 0.5 s; `take()` increments `inFlight` under same lock (A2-05). Network via locked snapshot (`isOnlineNow`, `isWifiOrWiredNow`, A2-10).
- Auto-crawl: URL contains `user_dashboard` + `autoCrawl` -> once; latches `autoCrawlStarted`/`autoCrawlStopped`; leaving dashboard re-arms; unknown network -> `retryAutoCrawl()` on change; `/log_in`/`login.microsoftonline` stops.

## 5. Offline store (shared)

Singleton, `NSLock`, `Application Support/STIeLMSCache/offline-cache/index.tsv`; index/payload layout matches Android/Windows/Linux.

- Line: `url \t file \t mime \t time(epoch ms) \t size(plain) \t keepClass [\t encoding]`; app always writes encoding; missing = 0; trailing `\r` stripped; lossy UTF-8, bad lines skipped (crash truncation).
- Payloads: SHA-1 of stored bytes (40 hex, `isPayloadName`), `fileRefs` refcount.
- Encoding: 0 raw; 1 legacy (Compression `.zlib` = raw DEFLATE, RFC 1951, despite code comments saying zlib; written for textual if smaller; reads raw deflate + gzip, not zlib-wrapped); 2 zstd-dict (other platforms; no dictionary API here: `read` returns nil, TODO).
- `totalSize`, limit and usage labels count plain (uncompressed) bytes, per entry even when payloads are shared (Android counts on-disk).
- Limit `clamp(cache_limit_mb, 1...1_000_000) * 1 MiB`, default 500; `put` rejects > limit (uncompressed).
- `put`: compress/hash/write (atomic) outside lock; under lock refs, replace, `totalSize`, evict, append, compact if evicted; concurrently evicted payload rewritten.
- Eviction: > 30 days (`ttlMs`) first (no timer), then keepClass, then oldest. Put-driven target `limit - min(limit/20, 32 MiB)`; `applyLimit()` exact. (500 MB -> put target 475 MB.)
- Load: orphan payloads swept (a not-yet-indexed concurrent write may be swept, then rewritten).
- Read: lookup locked, I/O unlocked. API: `has` (checks file), `count`, `bytes`, `mimeOf`, `read`, `visitEntries` (runs locked; no store calls), `removeMatching` (compacts, returns bytes), `demoteAll`, `clear` (incl. previews), `applyLimit`.
- Index compacts only on eviction/removal/demotion (stale lines otherwise).
- Previews: `previewFileURL(for:)` exact then fragment-stripped URL; temp dir `STIeLMSCache-preview` (serial queue `STIeLMSCache.preview`), name SHA-1(URL) + MIME extension, replaces prior, max 32; deleted at launch/clear.

## 6. Settings and menu (shared keys)

`AppModel` mirrors `UserDefaults`, writes in `didSet` (crawler reads `Settings` live); memoizes usage scan 2 s (menu rebuilds per page; `visitEntries` + `cacheKeyFor(url:mime)`).

Defaults: `cache_first`, `block_images`, `auto_crawl`, `debug_log` false; `wifi_only` true; `cache_limit_mb` 500; `last_user_id` ""; 16 `cache_*` true except `cache_finished`.

`CacheMenu` (floating, top right; no update check item): Refresh, Cache site, Stop caching (enabled while running), Cache-first, Data saver, Wi-Fi Cache only, Auto-crawl dashboard, What to cache (sizes; unchecking a non-empty type confirms, `removeMatching` off-main, "Freed X"), Cache limit..., Clear cache, Debug logging, Debug log... .

`CacheLimitView`: 100-8000 MB step 100 (GB from 1024; "MB" = MiB); OK -> `setCacheLimit` (writes, invalidates usage cache, evicts off-main).

`DebugLog`: 300 lines, locked, `HH:mm:ss D|W msg`, `@autoclosure` args, disabling clears. `DebugLogView`: `report()` on appear; Share; Save `debug-log.txt` to Documents.

## 7. Build and test

No test target or tests. CI `ios` job (`macos-26-intel`): XcodeGen, unsigned universal simulator app + unsigned ARM64 `.ipa`; build only. Heavy disk work (clear, category delete, limit, demotion, preview, preload) stays off main thread.

## 8. Maintenance tasks

- Shared file: apply to both, `diff`; iOS-only behavior goes in `WebView`/`ContentView`/`DebugLogView`/app/`Info.plist`.
- New file: add to `STIeLMSCache/`, rerun `xcodegen generate`.
- Setting: same key all platforms; `Settings` + `AppModel` (`@Published` + `didSet`) + menu; crawler: `SiteCrawler.Config.fromSettings()` or live closure (`wifiRequired` is live on purpose).
- Cache category: `cacheItems`, `defaultFor`, `cacheKeyFor`, `Config` + `fromSettings`, `shouldCache`, category/keepClass.
- Tuning: `maxPagesNormal/Weak`, `maxSeenNormal/Weak`, `largeFileBytes`, `rateLimitBackoff`, `maxRetries`, `lowMemory` in `init`.
- Format changes: cross-platform TSV contract.
- Hosts/downloads: `WebView.swift` (`homeURL`, `internalHostSuffixes`, `isSTIURL`, `isSafeExternalScheme`, `downloadDestination`) + `SiteCrawler.enqueue` filter, together.
- Auto-crawl: `ContentView.handleNavigation`/`retryAutoCrawl` + latches.
- Version: set by CI (`0.1.<run>`, build = run number, `STI_ELMS_RELEASE_TAG`); `project.yml` holds local defaults.
- Debug: `DebugLog.d/w`; Share/Save report.

## 9. Gotchas and known limitations

- No https interception: offline = standalone HTML without relative assets, only after nav failure; navigation inside leaves app web context.
- "You're offline" panel also shows for non-network errors.
- Foreground-only crawl; no background URLSession.
- Crawler never re-fetches a stored URL: pages don't refresh until evicted or cleared. After an account switch, same-URL pages of the old account remain (despite the "will be replaced" alert); use Clear cache.
- Initial cookie snapshot loses attributes.
- Encoding 2 unreadable until evicted/re-crawled.
- Body fully downloaded before size/MIME filter (A4).
- Finished-course pages bucket under Enrolled in usage labels (`cacheKeyFor` ignores completion), though `keepClass` ranks them lower.
- `NWPathMonitor` starts unknown: UI allows crawl; crawler rechecks per item.
- Unsigned CI builds, no tests.
- Account switch demotes, never wipes: old-account pages stay readable until evicted.
- Duplicated shared sources: a one-sided fix silently drifts iOS/macOS apart.
- Index dictionary, 64-bit `seen` hashes and head-index FIFOs are deliberate: they keep long crawls cheap.
