[← Back to README](../README.md)

# Android code guide

Primary target. Single-Activity Java app (`ph.sti.elmscache`), `WebView` on `https://elms.sti.edu/`, Entra ID login in-app (session in WebView cookie jar). No layout XML, no Kotlin; UI built in Java. Sole third-party runtime dep: zstd-jni. Build/usage: [PLATFORM_GUIDE.md](PLATFORM_GUIDE.md). Shared design/store format: [../ARCHITECTURE.md](../ARCHITECTURE.md).

## 1. Components

| Class | Threads | Role |
| --- | --- | --- |
| `MainActivity` | UI | WebView host, URL policy, floating menu, downloads, theme bridge, crawl triggers |
| `OfflineStore` | callers (WebView IO, crawl workers, UI bg) | TSV index + content-addressed payloads, zstd-dict/legacy/raw, keep-class eviction |
| `SiteCrawler` | `site-crawler` + worker pool | Crawl with WebView cookies (`HttpURLConnection`, `CookieManager`) |
| `CrawlService` | service main | `dataSync` foreground service; current crawler in static volatile field |
| `DebugLog` | any (synchronized) | 300-line ring buffer + logcat tag `STIeLMS`; disabling clears |
| `UpdateChecker` | `github-update-check` thread | GitHub latest-release check + notification |
| `UpdateCheckJobService` | `JobService` | Daily `UpdateChecker` run |

## 2. Build layout

- Gradle 9.9.4 (checked-in wrapper), AGP 9.5.3, versionCode/versionName from `-PappVersionCode`/`-PappVersionName` (local default 1 / `0.0.0-dev`), `BuildConfig.UPDATE_REPOSITORY` = `Bobcatnesti/STI-eLMS`, Java 17 source/target; CI Temurin JDK 21. `gradle.properties`: configuration + build cache, 2 GB daemon heap.
- `settings.gradle.kts`: `google()`, `mavenCentral()`, plugin portal; `FAIL_ON_PROJECT_REPOS`; module `:app`; root "STI eLMS Cache". `build.gradle.kts`: AGP `apply false`.
- `app/build.gradle.kts`: `stage<Variant>ElmsDictionary` copies `../assets/elms-dict.zstd` (repo root) into generated per-variant assets (no second copy under `android/`); `storeCheckRuntime` config + `copyStoreCheckRuntime` stage full zstd-jni jar to `app/build/storecheck-libs` (app uses the AAR).
- `app/src/main/res/`: launcher icons + `app_name` only. `app/proguard-rules.pro`: keeps `ph.sti.elmscache.**`, `com.github.luben.zstd.**`.
- Manifest: perms `INTERNET`, `ACCESS_NETWORK_STATE`, `POST_NOTIFICATIONS`, `RECEIVE_BOOT_COMPLETED` (persisted update job), `POST_PROMOTED_NOTIFICATIONS` (API 36+, app-op; Live Update chip), `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_DATA_SYNC`, `WRITE_EXTERNAL_STORAGE` (`maxSdkVersion 28`). `allowBackup=false`, `usesCleartextTraffic=false`. `MainActivity`: exported, `singleTop`, `configChanges` orientation/screenSize/keyboard, `adjustResize`. `CrawlService`: not exported, `foregroundServiceType=dataSync` (TODO: dataSync time limit). `UpdateCheckJobService`: not exported, `BIND_JOB_SERVICE`.

## 3. Lifecycle

`MainActivity.onCreate` order:

1. Read `SharedPreferences("settings")`; `DebugLog.setEnabled`.
2. Create WebView in try/catch; `RuntimeException` (engine missing/disabled) -> `buildWebViewUnavailableView()`, return before touching `CookieManager`.
3. WebView debugging in debug builds only.
4. Get singleton `OfflineStore`, warm on `store-preload` (`store.count()`) so the first WebView request skips index parse; after the WebView check so a broken engine never loads the dictionary.
5. Build views: WebView, progress bar, offline view, floating button, side handle.
6. `UpdateChecker.scheduleDaily`; API 33+ without notification permission -> request it now (code 43, update check runs on the result), else `checkNow`.
7. `configureWebView()`; restore `savedInstanceState` else load `HOME_URL`.

- Button: 44 dp `TextView` "⋮", edge-snap, position `menu_x`/`menu_y` (clamped to screen: saved position may predate rotation), fade to 0.35 after 4 s idle; hidden (`menu_hidden`) -> 8x64 dp right-edge handle.
- `onPause`: `CrawlService` hidden (delay x3), flush cookies, `RENDERER_PRIORITY_BOUND` (26+), `webView.onPause()`, `pauseTimers()`. `onResume` reverses (`RENDERER_PRIORITY_IMPORTANT`).
- `onTrimMemory`: `freeMemory()` at >= `RUNNING_LOW`; `clearHistory()` at >= `RUNNING_CRITICAL` (ignore `UI_HIDDEN`). `onLowMemory`: `freeMemory()`.
- Back: WebView history first. `saveState` on save. `onDestroy`: set `webViewDestroyed`, dismiss menu, destroy popups and WebView. No recreation on rotation (`onConfigurationChanged` re-clamps the button).
- `CrawlService`: started, `onBind` null, `START_NOT_STICKY`; `onTrimMemory` forwards to crawler (ignore `UI_HIDDEN`); `onDestroy` stops crawler.

## 4. WebView

`configureWebView()`:

- JS, DOM/database storage, wide viewport, overview, zoom (controls hidden), multiple windows, media needs gesture.
- `harden()` (also popups): no file/content access, geolocation, form data; `MIXED_CONTENT_NEVER_ALLOW`.
- UA: strip `"; wv"` (Entra ID rejects embedded-WebView UA). Cookies + third-party cookies (popups too).
- `applyPrefs()`: cache-first -> `LOAD_CACHE_ELSE_NETWORK` else `LOAD_DEFAULT`; data saver -> `setLoadsImagesAutomatically`/`setBlockNetworkImage`; runs at startup and on toggle (data saver also reloads).
- JS interface `STIeLMSTheme` (`ThemeBridge`); `WebViewClient`, `WebChromeClient`, `DownloadListener`.

Navigation (`handleUrl`, via both `shouldOverrideUrlLoading` variants):

- `INTERNAL_HOST_SUFFIXES` stay in WebView: `sti.edu`, `neolms.com`, `microsoftonline.com`, `microsoftonline-p.com`, `microsoft.com`, `live.com`, `office.com`, `msauth.net`, `msftauth.net`, `windows.net`. Other http(s) -> `openExternal`. The list keeps the Entra ID redirect chain in-app.
- `intent:`: only `ACTION_VIEW` with http/https/mailto data, add `CATEGORY_BROWSABLE`, clear component/selector; else "Can't open link". `mailto`/`tel`/`sms` -> system. Unknown -> same dialog.
- Auth popups (`onCreateWindow`, user gesture only): hardened WebView attached at 0x0 (transport requires attachment), same UA/cookie policy, forwards only http(s) to main WebView (never `javascript:`/`file:`/`intent:`); destroyed once; leftovers in `onDestroy`.

Cookie flush: max every 30 s on page finish (`flushCookiesIfDue`) and always `onPause`.

Interception (`shouldInterceptRequest`): GET http(s) only. If `cache_first` or offline -> `offlineStore.open(url)`; null -> network (offline fails -> error callback). `isOnline()` memoized 1 s (`NETWORK_CHECK_TTL_MS`, volatile; IO threads call it per resource). `open` returns `WebResourceResponse` with stored MIME, `UTF-8` for textual (`isTextualMime`: `text/*`, HTML, XML, JSON, JS, CSS, SVG); decodes while reading (no `Content-Encoding`). "Clear cache" clears WebView HTTP cache and store.

`onPageFinished`:

- Hide progress, flush cookies; on eLMS hosts (`sti.edu`, `neolms.com`) inject theme watcher + sync system bars.
- `/log_in` or `/`: if `a[href="/log_in/form"]` present -> `CrawlService.stop()` (nothing to cache without a session).
- `user_dashboard`: extract user id from `/user/(show|information|enrolled|completed)/<id>`; differs from `last_user_id` -> `demote-cache` thread `demoteAll(-1)` (demoted, not deleted) + Toast warning old pages will be replaced; save id. Then if `auto_crawl`, battery OK, no auto crawl yet this activity -> `startCrawl(false)`.

Theme: `THEME_WATCHER_SCRIPT` (MutationObserver, 150 ms debounce, body bg luminance `0.299R+0.587G+0.114B`, threshold 0.5) calls `notifyThemeChanged()` on change; ignored unless current URL is eLMS. `syncChromeWithPage` adds dark scrollbar CSS; `applyChromeTheme` sets bar colors (`0xFF121212` dark / `0xFFFFFFFF` light) and icon flags (status 23+, nav 26+), skipping repeats. Also injected in `onPageCommitVisible` (23+).

Errors: main-frame `onReceivedError` (`isForMainFrame`; legacy callback compares main-frame URL on API < 23) -> `showOffline()` ("You're offline", Retry: reload current URL or home).

Downloads (`startDownload`): API 23-28 request `WRITE_EXTERNAL_STORAGE` (code 42) then retry; `enqueueDownload` uses `URLUtil.guessFileName`, adds Cookie + UA, `DownloadManager` to public Downloads, visible completion notification.

## 5. Crawling

Triggers: menu "Cache site" (`startCrawl(true)`); auto on dashboard (`isBatteryOk`: charging, >= 15% or unknown; once per activity); enabling Auto-crawl while idle.

`startCrawl`: refuses if running, no internet (`hasInternet`) or login link present (`evaluateJavascript`). `requireWifi = !manual && wifi_only`. API 33+ requests `POST_NOTIFICATIONS` if still missing. Seed = current URL or `HOME_URL` through `allowedUrl` + canonicalizing `enqueue`; rejected -> home.

Service: `startForegroundService` (26+), catch `RuntimeException` (12+ background-start refusal) -> Toast. `onStartCommand`: stop action -> stop crawler, remove notification/self if idle; ignore second start; channel `crawl` (`IMPORTANCE_LOW`), `startForeground` "Starting...", build `SiteCrawler` (start URL, `requireWifi` default `wifi_only`, prefs, UA from `WebSettings.getDefaultUserAgent` minus `; wv`, listener). Late callbacks checked against static `crawler` (`self[0]`) so a stopped crawl can't tear down a new one.

Weak device (`isLowRamDevice()` or memory class <= 192 MB): 1 worker (else 2), 1500 ms delay (else 750), 4000/15000 pages/seen (else 20000/100000).

`run()`:

- `PriorityBlockingQueue<Task>`: category priority then discovery seq. `categoryOf`: enrolled 0, messages 1, notifications 2, to-do 3, calendar 4, files 5, finished 6, other 7.
- `seen`: synchronized `HashSet<Long>` of 64-bit FNV-1a canonical URL hashes; stop enqueue at `maxSeen`. `canonicalize` drops `excalibur-click`, `section_id`.
- Links: `href`/`src`/`action`/`data-src` in markup, also `url()` in CSS. Type toggles are read per fetch (effective mid-crawl).
- `allowedUrl` (seed + links): strip fragment; `https`; `elms.sti.edu`/`*.sti.edu`; reject `select_language`, `/account/configure`, `log_out`, `logout`, `sign_out`, `/delete`, `/auth/`.
- Worker: cached URL -> read markup/CSS, learn completed ids, extract links (no network, no delay). Else check `isWifi`/`hasInternet` (unavailable: requeue, pause 5 s), report, fetch, store, extract (resolved against post-redirect URL), sleep delay (per worker; x3 in background).

`fetch()`:

- Manual redirects, max 5, never downgraded to http; cookies to STI hosts only; `Set-Cookie` written to `CookieManager` under the answering URL; `Accept-Encoding: gzip`; timeouts 15 s connect / 30 s read.
- Redirect to `login.microsoftonline` or `/log_in` -> stop "Session expired - log in again".
- 429/503: requeue, sleep 30 s. Other non-200: drop.
- MIME from `Content-Type` (else extension); `shouldCache` applies config.
- Markup/CSS in memory, cap `min(32 MB, maxMemory()/8)`; rest streamed via `OfflineStore.putStream`, cap 10 MB unless large files enabled.

Finished courses: `learnCompletedCourses` collects 5+ digit ids from `course|classes|lesson` links on `/user/completed/`; `isFinishedCourse` matches any such id in URL -> category 6.

`keepClassOf`: enrolled 7, messages 6, notifications 5, to-do 4, calendar 3, files 2, other 1, finished 0; demoted -1.

Pauses: `onTrimMemory` -> `setMemoryPaused(level >= RUNNING_LOW)` (synchronized: no timestamp race); workers requeue, "Paused - low memory", poll 2 s, auto-clear after 60 s (in case Android never sends the matching OK level). No network: requeue, "Paused - waiting for Wi-Fi/connection", poll 5 s.

End: loop polls 250 ms until `!running`, `cached >= maxPages`, stop reason, or empty queue with nothing in flight and no prune. Reasons "Finished"/"Page limit reached"/"Stopped"; callback on main thread; service posts final notification, stops.

`pruneQueue` (after type toggle): `queue-prune` thread -> `CrawlService.pruneQueue()` -> drain, drop disabled types, refill (drain/refill because old `PriorityBlockingQueue` iterator `remove()` is a no-op); `pruning` flag prevents false end.

Notification: "N cached, M queued", ETA (pages/ms), "used / limit MB" + estimate; throttled 1500 ms, skip unchanged; Stop action. API 36+: reflective `Notification.ProgressStyle` (compile SDK 35), cached/queued segments, `setStyledByProgress(true)`, `setRequestPromotedOngoing(true)`, short critical text = comma-grouped count or "Paused"; skipped silently below 36/failure (legacy MB progress bar); final notification always legacy.

## 6. Offline store

`filesDir/offline-cache`:

- `index.tsv`: `url, file, mime, timeMillis, size (uncompressed), keepClass, encoding`. >= 5 columns loads (keepClass, encoding default 0); trailing `\r` stripped.
- Payloads: SHA-1 hex of stored bytes; deleted with last referencing entry.
- Temps: `<name>.<threadId>.tmp`, `stream.<threadId>.tmp`, `.zst.tmp`, `index.tsv.tmp` (compaction).
- `ENC_RAW=0`, `ENC_GZIP=1` (gzip/zlib/raw deflate), `ENC_ZSTD=2`.

Lifecycle: synchronized `getInstance` singleton (Activity + service); lazy `ensureLoaded` (double-checked volatile). `load()` reads `index.tsv`, else `index.tsv.tmp` (interrupted compaction), tolerates CRLF, drops entries with missing files, deletes unreferenced files. Limit and `bytes()` use actual file lengths. Limit `cache_limit_mb` (`DEFAULT_LIMIT_BYTES` 500 MB); `setLimitMb` loads index first (else eviction of empty index postpones limit), then evicts.

Writes:

- `put(url, mime, data, keepClass)`: reject > store limit; compress textual and SHA-1 outside lock; under lock: atomic write, replace entry, evict, append line, compact if needed.
- `putStream(url, mime, in, maxBytes, keepClass)`: temp file, 64 KB buffer, running SHA-1, cap; text: compress temp, keep smaller; rename to hash (or reuse); same locked update.

Eviction: target `limit - min(limit/20, 32 MB)` (slack avoids per-put sort); order: expired (`TTL_MS` 30 days), keepClass asc, oldest; refcounted. `removeMatching(filter)` refcount + compact; `demoteAll(-1)` rewrites keep class + compacts; `clear()` deletes all files.

Compression: textual -> zstd level 3 + dict, raw if not smaller; images/video/audio/PDF/ZIP raw. Pooled contexts (max 2 compress + 2 decompress; zstd-jni frees native memory only on `close()`, ThreadLocal would leak per worker). Code 1 decoded by header sniff (`GZIPInputStream`/`InflaterInputStream`); zstd `ZstdInputStreamNoFinalizer`; `read()` fast path for frames with content size (byte-array puts only).

Threading: `ConcurrentHashMap` index; mutations/eviction under store monitor; `totalSize`, `maxTotalBytes`, `loaded` volatile; `visitEntries` snapshots under lock, visits outside, reports on-disk length.

## 7. Settings and menu

`SharedPreferences("settings")`:

| Key | Default |
| --- | --- |
| `cache_first` | false |
| `block_images` | false |
| `auto_crawl` | false |
| `wifi_only` | true (gates auto crawl + service default) |
| `cache_limit_mb` | 500 |
| `cache_<type>` (16) | true except `cache_finished`, `cache_video` |
| `debug_log` | false |
| `menu_hidden`, `menu_x`, `menu_y` | false, near bottom-right |
| `last_user_id` | "" |
| `last_update_notified` | "" (release tag already notified) |

Menu (`showOptionsMenu`): custom bottom-sheet `Dialog` (86% screen height) with ONLINE/OFFLINE badge. A `PopupMenu` is only the `Menu` model (`onCreateOptionsMenu`/`onPrepareOptionsMenu`; actions go to `onOptionsItemSelected`). Sections: quick actions (Refresh 1; Cache site 7 or Stop caching 8 while running), Browsing switches (Cache-first 3, Data saver 4, Auto-crawl 10, Wi-Fi Cache only 14), collapsed content types (items 20-35), Maintenance (Cache limit 16, Clear cache 5, Debug log 15, Check for updates 17, Hide button 11).

- Per-type sizes: sheet opens immediately; `cache-usage` thread updates titles (KB/MB; zero = `0 KB`).
- Cache limit: SeekBar 100 MB-8 GB, 100 MB steps (`max=79`, `100 + progress*100`).
- Debug log dialog: buffer + store/crawler/settings state, "Debug logging" checkbox (uncheck persists and clears), Share, Save to `getExternalFilesDir(null)/debug-log.txt`.

### Update check (`UpdateChecker`)

- `GET api.github.com/repos/<UPDATE_REPOSITORY>/releases/latest`, no auth, 7 s timeouts; compares the numbers in `tag_name` with `VERSION_NAME` (a local `0.0.0-dev` build sees any release as newer).
- Runs: every launch, daily `JobScheduler` job (id 7301, any network, persisted, 2 h flex on 24+), menu "Check for updates" (only this one shows a Toast, including failure).
- Newer release: one notification per tag (channel `app_updates`), tap opens the release page. No download or install.

## 8. Concurrency and performance

Threads: UI (`runOnUiThread` for results); WebView IO (`shouldInterceptRequest`); `store-preload`, `clear-cache`, `demote-cache`, `queue-prune`, `cache-size` (uncheck scan), `cache-usage`, `cache-delete`, `cache-limit`, `debug-log`, `save-debug-log`, `github-update-check`; `site-crawler` + 2 (weak 1) workers. Run-loop poll 250 ms, queue poll 500 ms. Only markup/CSS buffered in heap. Per-category scans are off UI thread; `visitEntries` runs `URI.create` per entry (slow only for very large indexes).

## 9. Test and CI

- R8 minify + resource shrink on release; debug-key signed intentionally.
- No unit/instrumentation tests. `tools/storecheck/run.ps1` (PowerShell + JDK, not in Gradle): `javac` real `OfflineStore.java` + `OfflineStoreCheck.java` + Android stubs, run with `-Delms.assets.dir=<repo>/assets` and full zstd-jni jar (`gradlew :app:copyStoreCheckRuntime` if missing). Covers zstd round trips/reload, code-1 (gzip, zlib, raw deflate), dedupe, raw binary, 6-column and CRLF lines, limit before first read, streamed + oversized rejection, shared-file eviction/removal, concurrent writers + reader. Then `DebugLogCheck` on real `DebugLog.java` + `android.util.Log` stub: disable clears, no writes while disabled, re-enable empty, 305 writes keep 300.
- CI (ubuntu, Temurin 21): `./gradlew -PappVersionCode=<run_number*100+attempt> -PappVersionName=<release tag without v> assembleDebug assembleRelease`, uploads `app/build/outputs/apk/**/*.apk`; released as `STIeLMS-<tag>-android-universal.apk` / `-android-universal-debug.apk`; verifies ABIs `armeabi-v7a`, `arm64-v8a`, `x86`, `x86_64` (zstd-jni has no RISC-V), runs storecheck (pwsh 7).
- Manual testing: root `.env` account.

## 10. Maintenance tasks

1. Add/rename cache type: `SiteCrawler.CACHE_DEFAULTS`, `Config` field, `fromPrefs`, `shouldCache`, `categoryOf` (if URL category), `keepClassOf`; `MainActivity`: `addCacheItem` in `onCreateOptionsMenu`, `CACHE_IDS`, `cacheKey(int)`, `cacheKeyFor(url, mime)`.
2. Tune crawler (`SiteCrawler` constants): `DELAY_NORMAL_MS`, `DELAY_WEAK_MS`, `MAX_PAGES_*`, `MAX_SEEN_*`, `PAUSE_POLL_MS`, `MEMORY_PAUSE_TIMEOUT_MS`, `MIN_BATTERY`, `LARGE_FILE_BYTES`, `MARKUP_MAX_BYTES`, `MAX_REDIRECTS`; workers in `run()`.
3. Default limit/slider: `OfflineStore.DEFAULT_LIMIT_BYTES`, `cache_limit_mb` default reads (`OfflineStore` ctor, `MainActivity` debug dialog), `showCacheLimitDialog()` (max must match formula).
4. In-app scope: `MainActivity.INTERNAL_HOST_SUFFIXES` (navigation), `ELMS_HOST_SUFFIXES` (theme/JS), `SiteCrawler.allowedUrl` (crawl), `isStiHost` (cookies).
5. zstd-jni: bump `zstdJniVersion` in `app/build.gradle.kts` (app + storecheck); comment there records compileSdk 35 constraint.
6. Dictionary: replace `assets/elms-dict.zstd` (auto-staged); clear cache (section 11).
7. Index format: optional trailing columns in `indexLine`/`load`; add `OfflineStoreCheck` case.
8. Debug device: enable Debug log, logcat `STIeLMS`, or save file; redact before sharing.
9. Version: set by CI (`RELEASE_TAG` in `.github/workflows/build-release.yml`); `app/build.gradle.kts` only holds local defaults.

## 11. Gotchas and known limitations

- Debug-key release APK: not Play-ready.
- Two caches (WebView HTTP + `OfflineStore`); cache-first and Clear cache affect both.
- Store serves GET http(s) only. Limit is on stored (compressed) bytes; index size is uncompressed. TTL never deletes on a timer.
- Manual crawl ignores Wi-Fi-only; Wi-Fi check is transport-based (hotspot = Wi-Fi, metered ignored).
- New dictionary breaks old zstd entries (no dict id stored): served as misses until evicted/cleared.
- "Finished course" and "Large files" show no size and no delete dialog: `cacheKeyFor` never returns `cache_finished`/`cache_large_files` (finished pages count under Enrolled course, and deleting Enrolled removes them).
- Queue prune guesses MIME from the URL extension: extensionless pages read as `application/octet-stream` = "Documents". So unchecking a page category doesn't prune them (still fetched, then not stored), and unchecking Documents drops most queued pages.
- Crawler never re-fetches a stored URL: pages don't refresh until evicted or cleared. After an account switch, same-URL pages of the old account are still served offline/cache-first (despite the "will be replaced" Toast); use Clear cache.
- `MainActivity` ~2,000 lines; view code in `onCreate`/`configureWebView`.
- API 21 rules: no `java.nio.file`; `Collections.sort` not `List#sort`; get/put not `Map#merge`.
- `isOnline()` uses deprecated `NetworkInfo.isConnected()`, crawler uses `NET_CAPABILITY_INTERNET` (23+): captive portal can look online.
- `CrawlService` builds its own UA (separate code path from Activity's).
- Debug log: 300 lines, off by default, URLs/titles verbatim (sensitive), cleared on disable.
- TODOs: F-37 dataSync time limit; F-38 no wake lock (deep-sleep stall); F-39 page limit counts stored only; F-26 UTF-8 assumed, ignores Content-Type charset; F-15 `HttpURLConnection` hides raw headers; F-17 GET side effects only deny-listed; F-33 FNV-1a collisions; F-42 completed-course regex heuristic.
