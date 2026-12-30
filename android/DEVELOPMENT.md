# Android wrapper - code and maintenance guide

This document is the developer-facing guide to the Android wrapper: how the code is organized, how a request flows from the WebView to the offline store, and where to touch things when maintaining it. Build, install and user-facing behavior notes live in `android/PLATFORM_GUIDE.md`; the commands are not repeated here.

## 1. What this platform is

Android is the primary target of the repo (see the root `README.md`). The wrapper is a native, single-Activity Java app (package `ph.sti.elmscache`) around a `WebView` that loads `https://elms.sti.edu/`. It keeps the Microsoft Entra ID login inside the app so the session stays in the WebView cookie jar, and adds an offline layer on top:

- `MainActivity` - the only Activity: WebView host, navigation policy, floating menu, downloads, theme bridge.
- `OfflineStore` - content-addressed disk cache with a TSV index, zstd (dictionary) / legacy compressed / raw payloads and keep-class eviction.
- `SiteCrawler` - breadth-first crawler that fills the store using the logged-in WebView cookies.
- `CrawlService` - a `dataSync` foreground service that keeps a crawl alive while the app is in the background.
- `DebugLog` - a 300-line in-app ring buffer mirrored to logcat; turning debug logging off clears it.

There is no layout XML and no Kotlin: the UI is built in Java code. The only third-party runtime dependency is zstd-jni.

## 2. Stack and project layout

Toolchain facts from the Gradle files:

- Gradle 9.9.4 (wrapper), Android Gradle Plugin 9.5.3.
- `compileSdk 35`, `minSdk 21`, `targetSdk 34`, namespace/applicationId `ph.sti.elmscache`, versionCode 1, versionName "1.0".
- Java 17 source/target compatibility; `android/PLATFORM_GUIDE.md` lists the JDK/SDK requirements, CI builds with Temurin JDK 21.
- `gradle.properties` enables the configuration cache and build cache and gives the Gradle daemon 2 GB of heap.

| Path | Role |
| --- | --- |
| `android/settings.gradle.kts` | Repositories (`google()`, `mavenCentral()`, plugin portal), `FAIL_ON_PROJECT_REPOS`, single `:app` module, root name "STI eLMS Cache" |
| `android/build.gradle.kts` | Declares AGP 9.5.3 (`apply false`) |
| `android/app/build.gradle.kts` | App config, zstd-jni deps, dictionary staging, storecheck runtime copy |
| `android/gradle.properties` | Daemon JVM args, configuration/build cache |
| `android/gradle/wrapper/` | Gradle 9.9.4 wrapper |
| `android/app/src/main/AndroidManifest.xml` | Permissions, `MainActivity`, `CrawlService` |
| `android/app/src/main/java/ph/sti/elmscache/MainActivity.java` | Activity, WebView, menu, downloads, theme bridge |
| `.../OfflineStore.java` | TSV index + payload store |
| `.../SiteCrawler.java` | Breadth-first crawler |
| `.../CrawlService.java` | Foreground crawl service |
| `.../DebugLog.java` | In-app log ring buffer |
| `android/app/src/main/res/` | Launcher icons and `app_name` only |
| `android/app/proguard-rules.pro` | Keeps app and zstd-jni classes in the minified release build |
| `android/tools/storecheck/` | Desktop-JVM checks of `OfflineStore` and `DebugLog` |
| `assets/elms-dict.zstd` (repo root) | Trained zstd dictionary, staged into the APK at build time |

Two build details are easy to miss:

- `app/build.gradle.kts` registers `stage<Variant>ElmsDictionary`, which copies `../assets/elms-dict.zstd` (repo root) into a generated per-variant assets directory. The APK ships the dictionary without a second copy under `android/`.
- The same file creates a `storeCheckRuntime` configuration with the full zstd-jni jar and a `copyStoreCheckRuntime` task that stages it into `app/build/storecheck-libs` for the desktop store check. The app itself uses the zstd-jni AAR with the device ABIs.

Manifest facts:

- Permissions: `INTERNET`, `ACCESS_NETWORK_STATE`, `POST_NOTIFICATIONS`, `POST_PROMOTED_NOTIFICATIONS` (API 36+, app-op backed: lets the ongoing crawl notification be promoted to a Live Update chip), `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_DATA_SYNC`, and `WRITE_EXTERNAL_STORAGE` capped at `maxSdkVersion 28`.
- `android:allowBackup="false"` and `android:usesCleartextTraffic="false"` on the application.
- `MainActivity`: `exported`, `launchMode="singleTop"`, `configChanges` for orientation/screen size/keyboard, `adjustResize`.
- `CrawlService`: `exported="false"`, `foregroundServiceType="dataSync"` (the manifest carries a TODO about the dataSync time limit on newer Android).

## 3. Entry point and lifecycle

`MainActivity.onCreate` does, in order:

1. Reads `SharedPreferences("settings")` and applies `DebugLog.setEnabled(...)`.
2. Creates the `WebView` inside a try/catch. A `RuntimeException` means the system WebView engine is missing or disabled: it shows the guidance view from `buildWebViewUnavailableView()` and returns before touching `CookieManager` (which also needs the WebView provider).
3. Enables WebView debugging only for debug builds (`WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG)`).
4. Gets the process-wide `OfflineStore` and warms it on a `store-preload` thread (`store.count()`), so the first WebView request does not pay for the index parse. This deliberately happens after the WebView check: a broken engine never loads the zstd dictionary or spawns the preload thread.
5. Builds the view tree in code: WebView, a horizontal progress bar, the offline view, the floating menu button and the side handle.
6. Calls `configureWebView()` and loads `HOME_URL` (`https://elms.sti.edu/`) - or restores the WebView state from `savedInstanceState`, falling back to the home page when nothing is restorable.

The floating menu button is a 44 dp `TextView` showing "⋮". It is draggable, snaps to the nearest side edge on release, and its position is persisted as `menu_x`/`menu_y` (clamped to the current screen, since a saved position may predate a rotation). It fades to 0.35 alpha after 4 s idle. "Hide menu button" sets `menu_hidden` and shows an 8x64 dp handle at the right edge, which brings it back.

Lifecycle hooks:

- `onPause`: tells `CrawlService` the app is hidden (the crawler triples its delay), flushes cookies, lowers the renderer priority to `RENDERER_PRIORITY_BOUND` (API 26+), calls `webView.onPause()` and `pauseTimers()`.
- `onResume`: the reverse (`setAppVisible(true)`, `resumeTimers()`, `RENDERER_PRIORITY_IMPORTANT`, `onResume()`).
- `onTrimMemory(level)`: `webView.freeMemory()` at `TRIM_MEMORY_RUNNING_LOW` or above; `clearHistory()` at `TRIM_MEMORY_RUNNING_CRITICAL` (ignoring `TRIM_MEMORY_UI_HIDDEN`).
- `onLowMemory`: `freeMemory()`.
- `onBackPressed`: WebView history first, then the default behavior.
- `onSaveInstanceState`: `webView.saveState(Bundle)`.
- `onDestroy`: marks the JS bridge dead (`webViewDestroyed`), destroys leftover auth popups and the main WebView.

The activity is deliberately not recreated for rotation (`configChanges` in the manifest).

`CrawlService` is a started, not bound, service: `onBind` returns null and `onStartCommand` returns `START_NOT_STICKY`. `onTrimMemory` forwards memory pressure to the crawler (ignoring `TRIM_MEMORY_UI_HIDDEN`, since running in the background is the service's normal mode). `onDestroy` stops the crawler.

## 4. Component map

| Component | Runs on | Responsibility | Key collaborators |
| --- | --- | --- | --- |
| `MainActivity` | UI thread | WebView host, URL policy, menu, theme bridge, downloads, crawl triggers | `OfflineStore`, `CrawlService`, `SiteCrawler` (battery check) |
| `OfflineStore` | Caller threads (WebView IO, crawl workers, UI background threads) | Index + payload files, compression, dedupe, eviction | zstd-jni, `DebugLog` |
| `SiteCrawler` | `site-crawler` thread + a fixed worker pool | Fetch, store, link extraction, pause logic | `OfflineStore`, `CookieManager`, `HttpURLConnection` |
| `CrawlService` | Service main thread | Foreground notification, holds the current `SiteCrawler` in a static volatile field | `SiteCrawler`, `OfflineStore` |
| `DebugLog` | Any thread (synchronized append) | 300-line ring buffer + logcat tag `STIeLMS`; disabling clears it | "Debug log" menu dialog |

## 5. Data flow

### 5.1 Startup and login

The WebView is configured in `configureWebView()`:

- JavaScript, DOM storage and database storage on; wide viewport; overview mode; built-in zoom controls (hidden); multiple windows supported; media requires a user gesture.
- `harden(WebSettings)` disables file access, content access, geolocation and form-data saving, and sets mixed content to `MIXED_CONTENT_NEVER_ALLOW`. The same method is applied to auth popups.
- The user agent has `"; wv"` removed so the app looks like normal Chrome; Microsoft Entra ID refuses the stock embedded-WebView agent.
- `CookieManager` accepts cookies and third-party cookies for the main WebView (and for popups).
- `applyPrefs()` applies cache-first and data-saver settings (see 5.2).
- A single JavaScript interface, `STIeLMSTheme` (`ThemeBridge`), is added for the theme watcher.
- `WebViewClient`, `WebChromeClient` and a `DownloadListener` are installed.

Navigation policy (`handleUrl`): hosts matching `INTERNAL_HOST_SUFFIXES` stay in the WebView - `sti.edu`, `neolms.com`, `microsoftonline.com`, `microsoftonline-p.com`, `microsoft.com`, `live.com`, `office.com`, `msauth.net`, `msftauth.net`, `windows.net` - which is what keeps the Entra ID redirect chain inside the app. Every other `http`/`https` URL goes to the system browser via `openExternal`. `intent:` URLs are parsed but only an `ACTION_VIEW` intent whose data scheme is `http`, `https` or `mailto` is started, with `CATEGORY_BROWSABLE` added and component/selector cleared; anything else shows the "Can't open link" dialog. `mailto:`, `tel:` and `sms:` are handed to the system; unknown schemes show the same dialog (with "Copy link", plus "Open inside the app" for web URLs).

Microsoft sometimes opens the auth flow in a popup. `WebChromeClient.onCreateWindow` (only for real user gestures) creates a popup WebView, hardens it, gives it the same user agent and third-party cookie policy, and forwards only `http`/`https` navigations into the main WebView - never `javascript:`, `file:` or `intent:`. The popup is attached with 0x0 layout params (the transport requires attachment), destroyed exactly once by its own cleanup, and any leftovers are destroyed by `onDestroy`.

Session persistence: `CookieManager.flush()` runs at most every 30 s after a page finishes (`flushCookiesIfDue`) and always in `onPause`.

Session loss and account switches are detected in `onPageFinished`:

- On `/log_in` or the home path `/`, JavaScript checks for `a[href="/log_in/form"]`; if present, `CrawlService.stop()` is called (caching without a session is pointless).
- On `user_dashboard`, JavaScript extracts a user id from `/user/(show|information|enrolled|completed)/<id>` in the page HTML. If it differs from `last_user_id`, a `demote-cache` thread calls `offlineStore.demoteAll(-1)` and a Toast warns that the old cached pages will be replaced; the new id is saved. Entries are demoted, not deleted.

Downloads: the `DownloadListener` calls `startDownload`. On API 23-28 it first requests `WRITE_EXTERNAL_STORAGE` (request code 42) and retries after the result; `enqueueDownload` guesses the file name (`URLUtil.guessFileName`), adds the Cookie header and the WebView user agent, and enqueues a `DownloadManager` request into the public Downloads directory with a visible completion notification.

### 5.2 Browsing

`WebViewClient.shouldInterceptRequest` is the offline hook:

- It only acts on `GET` requests with an `http`/`https` scheme.
- When `cache_first` is on or `isOnline()` is false, it returns `offlineStore.open(url)`; a null result means "not intercepted" and the WebView proceeds with the network request (which fails offline and triggers the error callback).
- `isOnline()` is memoized for 1 s (`NETWORK_CHECK_TTL_MS`) in volatile fields, because WebView IO threads call it for every resource.

`applyPrefs()` sets the WebView `cacheMode` to `LOAD_CACHE_ELSE_NETWORK` in cache-first mode and `LOAD_DEFAULT` otherwise, and toggles image loading for data saver (`setLoadsImagesAutomatically` / `setBlockNetworkImage`). It runs at startup and when either toggle changes; toggling data saver also reloads the page.

Link taps go through `handleUrl` (5.1) via both the modern and the deprecated `shouldOverrideUrlLoading`.

`onPageFinished` is the per-page hook:

- Hides the progress bar and flushes cookies if due.
- On eLMS hosts (`sti.edu`, `neolms.com`), injects the theme watcher and syncs the system bars with the page background.
- On `user_dashboard`, runs the account-switch check.
- On `/log_in` or `/`, runs the logged-out check.
- On `user_dashboard`, if `auto_crawl` is true, the battery is OK and no auto crawl has started yet in this activity, calls `startCrawl(false)`.

The theme logic: `THEME_WATCHER_SCRIPT` is injected into every eLMS document. It installs a `MutationObserver` (debounced 150 ms), computes the body background luminance (`0.299 R + 0.587 G + 0.114 B`, threshold 0.5) and pings `STIeLMSTheme.notifyThemeChanged()` only when the result changes. The bridge ignores pings unless the current URL is an eLMS page, then runs `syncChromeWithPage`, which also injects dark scrollbar CSS. `applyChromeTheme` sets the status/navigation bar colors (`0xFF121212` dark, `0xFFFFFFFF` light) and the matching icon flags, with API-level fallbacks (status bar icons from API 23, navigation bar from API 26), and skips a repeated theme.

`onPageCommitVisible` injects the watcher earlier on API 23+; `onPageFinished` stays as the fallback for older releases.

Network errors: a main-frame error (`onReceivedError` with `isForMainFrame`, or the legacy callback compared against the main-frame URL on API < 23) calls `showOffline()`, which displays the offline view ("You're offline", Retry). Retry reloads when online, otherwise reloads the current URL (or the home page).

### 5.3 Crawling

Triggers:

- Menu "Cache site" -> `startCrawl(true)` (manual).
- Automatically after the dashboard loads when `auto_crawl` is true and `SiteCrawler.isBatteryOk` (charging, or level >= 15%, or level unknown), once per activity instance.
- Turning "Auto-crawl" on in the menu also starts a crawl immediately when none is running.

`startCrawl` guards: it refuses when a crawl is already running, when there is no internet (`SiteCrawler.hasInternet`), or when the current page still shows the login link (`a[href="/log_in/form"]`, checked with `evaluateJavascript`). `requireWifi` is `!manual && wifi_only` - a manual start ignores Wi-Fi-only as explicit consent. On API 33+ it requests `POST_NOTIFICATIONS`. The seed is the current WebView URL (or `HOME_URL`), enqueued through the same `allowedUrl` policy and canonicalizing `enqueue` as a discovered link; a rejected seed falls back to the home page.

`CrawlService.start` uses `startForegroundService` on API 26+ and catches `RuntimeException` (Android 12+ refuses background starts), showing a Toast. `onStartCommand`:

- Handles a stop action: stops the crawler and, if nothing is running, removes the foreground notification and stops itself.
- Ignores a second start while running.
- Creates the `crawl` notification channel (`IMPORTANCE_LOW`), posts "Starting..." via `startForeground`, then constructs `SiteCrawler` with the start URL extra (default home), `requireWifi` (extra, default `wifi_only`), the current prefs, user agent `WebSettings.getDefaultUserAgent(this).replace("; wv", "")`, and a listener.
- Guards late callbacks by comparing against the static `crawler` field (`self[0]`) before updating the notification, so a stopped crawl cannot tear down a newly started one.

`SiteCrawler` construction detects weak hardware (`ActivityManager.isLowRamDevice()` or memory class <= 192 MB). Weak devices get 1 worker instead of 2, a 1500 ms instead of 750 ms politeness delay, and 4000/15000 instead of 20000/100000 page/seen limits.

`run()` implements a breadth-first crawl:

- The queue is a `PriorityBlockingQueue<Task>`; `Task` orders by category priority, then discovery sequence.
- Category priority (also the order of `categoryOf`): enrolled course 0, messages 1, notifications 2, to-do 3, calendar 4, files 5, finished course 6, other 7.
- `seen` is a synchronized `HashSet<Long>` of 64-bit FNV-1a URL hashes; enqueueing stops at `maxSeen` and only adds unseen canonical URLs (`canonicalize` drops the `excalibur-click` and `section_id` query parameters).
- URL policy (`allowedUrl`, applied to the seed and every link): strip the fragment, `https` only, host `elms.sti.edu` or `*.sti.edu`, reject redirect helpers (`select_language`, `/account/configure`) and destructive/auth paths (`log_out`, `logout`, `sign_out`, `/delete`, `/auth/`). A rejected seed falls back to the home page.
- Workers (fixed thread pool) take tasks. If the URL is already stored, they read it back (markup/CSS only), learn completed-course ids and extract its links - no network and no politeness delay. Otherwise they check the network (`isWifi` when `requireWifi`, else `hasInternet`), requeue and pause 5 s if unavailable, report progress, fetch, store, extract links (resolved against the post-redirect URL), then sleep the politeness delay (tripled while the app is in the background).

`fetch()` details:

- Redirects are followed by hand, max 5 hops, and never downgraded to `http`. Cookies are attached only to STI hosts, and `Set-Cookie` headers are written back into `CookieManager` under the URL that answered. `Accept-Encoding: gzip` is requested and the body is gunzipped when needed. Timeouts: 15 s connect, 30 s read.
- A redirect to `login.microsoftonline` or `/log_in` sets the stop reason "Session expired - log in again".
- 429/503 requeues the URL and sleeps 30 s; other non-200 responses are dropped.
- MIME type comes from `Content-Type` (extension guess when missing) and `shouldCache` applies the "What to cache" configuration.
- Markup/CSS is buffered in memory with a cap of `min(32 MB, Runtime.maxMemory()/8)`. Everything else (images, PDFs, video, audio, files) is streamed to disk through `OfflineStore.putStream`, capped at 10 MB unless "Large files (over 10 MB)" is enabled.

Finished courses: `learnCompletedCourses` parses `/user/completed/` pages and collects 5+ digit ids from `course|classes|lesson` links; `isFinishedCourse` checks whether any 5+ digit id in a URL is known, which moves it to category 6.

Keep classes (`keepClassOf`), i.e. eviction priority: enrolled 7, messages 6, notifications 5, to-do 4, calendar 3, files 2, other 1, finished 0. Entries demoted after an account switch get -1.

Pauses and backoff:

- Memory pressure: `CrawlService.onTrimMemory` calls `setMemoryPaused(level >= TRIM_MEMORY_RUNNING_LOW)`. The setter is `synchronized`, so overlapping trim callbacks cannot race the pause timestamp. Workers requeue the task, report "Paused - low memory" and poll every 2 s; after 60 s the pause is cleared automatically in case Android never sends the matching "memory ok" level.
- No network: requeue, report "Paused - waiting for Wi-Fi/connection", poll every 5 s.
- Rate limit: requeue, sleep 30 s.

End of crawl: the run loop polls every 250 ms until `running` is false, `cached >= maxPages`, a stop reason exists, or the queue is empty with nothing in flight and no prune in progress. The reason is "Finished", "Page limit reached" or "Stopped". The listener callback is posted to the main thread; the service then posts the final notification and stops itself.

`pruneQueue` (after a "What to cache" toggle): `MainActivity` starts a `queue-prune` thread -> `CrawlService.pruneQueue()` -> `SiteCrawler.pruneQueue()`, which drains the queue, drops URLs whose type is now disabled and refills it. A `pruning` flag stops workers from mistaking the momentarily empty queue for the end of the crawl. The drain/refill is deliberate: on older Android, `PriorityBlockingQueue`'s iterator `remove()` does not actually remove items.

The notification shows "N cached, M queued", an ETA derived from pages per millisecond since the crawl started, and a storage line (`used / limit MB`, plus an estimate). Updates are throttled to one per 1500 ms and skipped when the text is unchanged; there is a Stop action. On API 36+ the ongoing notification is also styled for an official Live Updates chip: `Notification.ProgressStyle` is built reflectively (the project compiles against SDK 35) with progress segments for cached and queued pages, `setStyledByProgress(true)`, `setRequestPromotedOngoing(true)` and a short critical text holding the comma-grouped cached count (or "Paused"). The style is skipped silently below 36 and the legacy progress bar (MB used out of the MB limit) stays whenever it cannot be applied; the final notification always uses the legacy bar.

### 5.4 Serving from cache / offline fallback

- `OfflineStore.open(url)` returns a `WebResourceResponse` with the stored MIME type and `UTF-8` for textual types (the same `isTextualMime` as the writer: `text/*`, HTML, XML, JSON, JavaScript, CSS, SVG), no encoding otherwise. Compressed payloads are decoded while reading, so no `Content-Encoding` header is needed.
- Cache-first mode serves from the store even when online; when offline (per `isOnline`), the store is always tried first.
- A miss while offline falls through to the network request, whose main-frame error shows the offline view with Retry.
- Only `GET` `http`/`https` requests are intercepted: POSTs and other schemes always go to the WebView/network.
- The WebView's own HTTP cache is a second, independent cache (its mode is toggled by cache-first), so "Clear cache" clears both (`webView.clearCache(true)` plus `offlineStore.clear()`).

## 6. Offline store

On-disk layout under `filesDir/offline-cache`:

- `index.tsv` - one line per URL: `url`, `file`, `mime`, `timeMillis`, `size` (plain, uncompressed byte count), `keepClass`, `encoding`, tab-separated. The last two columns are optional when reading: a line with at least 5 columns loads, keepClass defaults to 0 and encoding to 0, so old caches keep working. A trailing `\r` from a CRLF index is stripped.
- Payload files named by the SHA-1 hex of the stored bytes (content-addressed). Identical responses share one file, and a file is deleted only when its last index entry is removed.
- Temporary files: `<name>.<threadId>.tmp` (atomic payload writes), `stream.<threadId>.tmp` and `.zst.tmp` (streamed puts), `index.tsv.tmp` (compaction).

`Entry` holds file, MIME, time, size (plain, uncompressed), keepClass and encoding: `ENC_RAW = 0`, `ENC_GZIP = 1` (legacy compressed: gzip, zlib or raw deflate), `ENC_ZSTD = 2`.

Lifecycle:

- `getInstance` is a synchronized per-process singleton (the Activity and the service share it).
- The index is parsed lazily (`ensureLoaded`, double-checked on a volatile flag) on first use, or warmed by the activity's `store-preload` thread.
- `load()` reads `index.tsv`, or `index.tsv.tmp` when the index is missing (an interrupted compaction), tolerates CRLF line endings, drops entries whose payload file vanished, and deletes payload files that no entry references. Disk accounting (the limit and `bytes()`) uses each payload file's actual length, not the index's plain size.
- The limit comes from `cache_limit_mb` (default 500 MB, `DEFAULT_LIMIT_BYTES`); `setLimitMb` first parses the index if it is not loaded yet (evicting an empty index would silently postpone the limit), then applies the new limit and evicts if needed.

Writes:

- `put(url, mime, data, keepClass)` rejects payloads larger than the whole store. Textual MIME types are zstd-compressed outside the lock (raw bytes are kept when compression does not shrink), the kept bytes are SHA-1-hashed outside the lock, then under the lock the file is written atomically, the index entry is replaced, eviction runs, the index line is appended and the index is compacted if needed.
- `putStream(url, mime, in, maxBytes, keepClass)` is the large-file path: the body is written to a temp file with a 64 KB buffer and a running SHA-1 while enforcing the cap; for text the temp file is compressed with the dictionary and the smaller representation is kept; the result is renamed to its content name (or an existing identical file is reused), then the same locked index update runs.

Eviction:

- The target after eviction is `limit - min(limit/20, 32 MB)`: a full store leaves slack, so the next full sort/rewrite happens after hundreds of pages instead of on every put.
- Candidates are sorted by: expired first (older than `TTL_MS` = 30 days), then keepClass ascending, then oldest first. Files are reference-counted, so shared payloads survive until their last entry is evicted. TTL never deletes anything on a timer - only when space is needed.
- `removeMatching(filter)` (per-category delete) and `demoteAll(-1)` (account switch) use the same reference counting and compact the index afterwards. `clear()` empties the index and deletes every file in the directory.

Compression:

- Textual MIME types (`text/*`, HTML, XML, JSON, JavaScript, CSS, SVG) use zstd level 3 with the shared dictionary; if the result is not smaller, raw bytes are stored. Images, video, audio, PDF and ZIP are stored as-is.
- Compressor and decompressor contexts are pooled (max 2 each) because zstd-jni frees native memory only on `close()`; the code comments explain that a ThreadLocal would leak one context per crawl worker.
- Reads decode by encoding: code 1 through a header sniff (`GZIPInputStream` for gzip, `InflaterInputStream` for zlib-wrapped or raw deflate), zstd via `ZstdInputStreamNoFinalizer` with the dictionary, raw as-is. `read()` has a fast path for zstd frames that record their content size (byte-array puts do; streamed ones do not).

Threading: `index` is a `ConcurrentHashMap`; mutations and eviction hold the store monitor; `totalSize`, `maxTotalBytes` and `loaded` are volatile; `visitEntries` snapshots under the lock, visits outside it, and reports each payload file's stored length on disk.

## 7. Settings and menu surface

Everything lives in `SharedPreferences("settings")`.

| Key | Default | Effect |
| --- | --- | --- |
| `cache_first` | false | Serve intercepted GETs from the store; WebView cache mode `LOAD_CACHE_ELSE_NETWORK` |
| `block_images` | false | Data saver: blocks images and reloads |
| `auto_crawl` | false | Start a crawl after the dashboard loads |
| `wifi_only` | true | Gates the automatic crawl and the service default |
| `cache_limit_mb` | 500 | Offline store limit |
| `cache_<type>` (16 keys) | all true except `cache_finished`, `cache_video` | What the crawler stores |
| `debug_log` | false | Enables `DebugLog` |
| `menu_hidden`, `menu_x`, `menu_y` | false, near bottom-right | Floating menu button state |
| `last_user_id` | "" | Account-switch detection on the dashboard |

Menu entries (`onCreateOptionsMenu`), with ids: Refresh (1), Cache site (7), Stop caching (8, visible only while running), Cache-first mode (3, checkable), Data saver (4), Auto-crawl (10), Wi-Fi Cache only (14), What to cache submenu (12) with 16 checkable items (20-35), Cache limit (16), Clear cache (5), Hide menu button (11), Debug log (15). `showOptionsMenu` shows them in a `PopupMenu` anchored to the floating button (its `Menu` is filled through `onCreateOptionsMenu`/`onPrepareOptionsMenu` and clicks go to `onOptionsItemSelected`); the framework options panel is not used because it is not recreated after the first dismissal on this action-bar-less activity.

- "What to cache" items show the stored size per category (e.g. `Video (312.4 MB)`). The popup opens immediately; the per-category scan runs on a `cache-usage` thread and updates the titles when it finishes. Sizes render as `KB`/`MB`, and a zero size formats as `0 KB`.
- Unchecking an item prunes the crawl queue and, if that category has stored bytes, offers to delete them now.
- "Cache limit" opens a SeekBar dialog: 100 MB to 8 GB in 100 MB steps (`max = 79`, value `100 + progress * 100`).
- "Clear cache" clears the WebView cache and the offline store.
- "Debug log" shows the ring buffer plus store/crawler/settings state, a "Debug logging" checkbox (unchecking it persists `debug_log` and clears the buffer), Share, and Save to `getExternalFilesDir(null)/debug-log.txt`.

## 8. Concurrency, limits and performance

Threads:

- UI thread: Activity, menu, dialogs; background results come back with `runOnUiThread`.
- WebView IO threads: `shouldInterceptRequest` -> `OfflineStore.open`.
- Activity helper threads: `store-preload`, `clear-cache`, `demote-cache`, `queue-prune`, `cache-delete`, `cache-limit`, `debug-log`, `save-debug-log`.
- Crawl: one `site-crawler` thread plus a fixed pool of 2 (1 on weak hardware) workers; `CrawlService` runs on the service main thread.

Numbers worth remembering (all from code):

| Area | Value |
| --- | --- |
| Politeness delay | 750 ms (1500 weak, x3 background) per worker |
| Page / seen limits | 20000 / 100000 (4000 / 15000 weak) |
| Run-loop poll / queue poll | 250 ms / 500 ms |
| Network pause / memory pause | 5 s / 2 s, memory pause capped at 60 s |
| Rate-limit backoff | 30 s |
| Fetch timeouts | 15 s connect, 30 s read |
| Redirects | max 5 |
| Large file cap / markup cap | 10 MB / 32 MB or heap/8 |
| Store TTL / default limit | 30 days / 500 MB (eviction slack 5% or 32 MB) |
| Network check TTL / cookie flush | 1 s / 30 s |
| Notification throttle / menu fade | 1500 ms / 4 s |
| zstd contexts | 2 compress + 2 decompress, pooled |

Memory handling: markup/CSS is the only payload buffered in the heap (bounded); everything else streams to disk. `onTrimMemory` frees WebView memory and pauses the crawl, and WebView timers pause while the activity is in the background.

Main-thread cost to watch: none of the per-category scans run on the UI thread anymore - the menu scan is on `cache-usage`, the uncheck scan on `cache-size` and the delete on `cache-delete`; the UI thread only applies titles and shows dialogs. `visitEntries` still iterates every entry and runs `URI.create` per entry on those worker threads (the snapshot itself is taken under the store lock), which is fine for thousands of entries and can take a moment for very large indexes.

## 9. Build, test and CI

- Build/install commands are in `android/PLATFORM_GUIDE.md` (`.\gradlew assembleDebug` / `assembleRelease` from `android/`, JDK 17+ and an Android SDK configured in the git-ignored `local.properties`). The Gradle 9.9.4 wrapper (`gradlew`) is checked in.
- Release builds enable R8 minification and resource shrinking, and are intentionally signed with the debug key (personal-use APK). `proguard-rules.pro` keeps `ph.sti.elmscache.**` and `com.github.luben.zstd.**`.
- There are no app unit or instrumentation tests. `android/tools/storecheck` holds the desktop-JVM checks: `run.ps1` compiles the real `OfflineStore.java` plus `OfflineStoreCheck.java` against small Android stubs with `javac`, then runs it on the desktop JVM with the repo dictionary (`-Delms.assets.dir=<repo>/assets`) and the full zstd-jni jar (staged by `gradlew :app:copyStoreCheckRuntime` into `app/build/storecheck-libs` when missing). It checks zstd round trips and reload, legacy code-1 entries (gzip, zlib and raw deflate), content dedupe, raw binary storage, old 6-column index lines, CRLF index lines, a cache limit applied before the first read, streamed text/binary payloads and oversized-stream rejection, shared-file eviction and removal, and concurrent writers plus a reader. The same script then compiles the real `DebugLog.java` against the tiny `android.util.Log` stub and runs `DebugLogCheck`: disabling clears the buffer, writes stay out while disabled, re-enabling starts empty, and 305 writes keep only the newest 300 lines. It needs PowerShell and a JDK and is not part of the Gradle build.
- CI: `.github/workflows/build-release.yml` runs an Android job on `ubuntu-latest` with Temurin JDK 21 and the Gradle action, executes `./gradlew assembleDebug assembleRelease` in `android/`, uploads `android/app/build/outputs/apk/**/*.apk`, and the release job publishes them as `STIeLMS-<tag>-android-universal.apk` / `-android-universal-debug.apk`. The APK is universal because the zstd-jni AAR bundles `armeabi-v7a`, `arm64-v8a`, `x86` and `x86_64` native libraries (there is no RISC-V build); the job verifies those four ABIs and runs the storecheck with PowerShell 7.
- Manual testing uses the account in the repo-root `.env` (git-ignored); credentials are never compiled into the app.

## 10. Common maintenance tasks

1. Add or rename a "What to cache" category - touch all of these: `SiteCrawler.CACHE_DEFAULTS` (default), the `Config` field, `fromPrefs`, `shouldCache` (MIME/category mapping), `categoryOf` if it is a URL category, `keepClassOf` (eviction priority); in `MainActivity`: the `addCacheItem` call in `onCreateOptionsMenu`, `CACHE_IDS`, `cacheKey(int)` and `cacheKeyFor(url, mime)` (size display and per-category delete).
2. Tune crawler behavior - constants at the top of `SiteCrawler`: `DELAY_NORMAL_MS`, `DELAY_WEAK_MS`, `MAX_PAGES_*`, `MAX_SEEN_*`, `PAUSE_POLL_MS`, `MEMORY_PAUSE_TIMEOUT_MS`, `MIN_BATTERY`, `LARGE_FILE_BYTES`, `MARKUP_MAX_BYTES`, `MAX_REDIRECTS`; worker count is in `run()`.
3. Change the default cache limit or slider range - `OfflineStore.DEFAULT_LIMIT_BYTES`, the `cache_limit_mb` default reads (the `OfflineStore` constructor and the `MainActivity` debug dialog) and `showCacheLimitDialog()` (the SeekBar max and the `100 + progress * 100` formula must match).
4. Change what stays inside the app - `MainActivity.INTERNAL_HOST_SUFFIXES` (navigation), `MainActivity.ELMS_HOST_SUFFIXES` (theme/JS bridge), `SiteCrawler.allowedUrl` (crawl scope) and `SiteCrawler.isStiHost` (cookie scope).
5. Upgrade zstd-jni - bump the single `zstdJniVersion` val in `app/build.gradle.kts`; it feeds both the app's `implementation(...@aar)` and the store check's `storeCheckRuntime(...)`. The comment there records the compileSdk 35 compatibility constraint.
6. Update the compression dictionary - replace `assets/elms-dict.zstd` at the repo root (it is staged automatically). Because the index does not record which dictionary compressed an entry, old zstd entries become undecodable (see section 11); clearing the cache after the swap avoids that.
7. Change the index format - extend `indexLine`/`load` with optional trailing columns like `keepClass` and `encoding` (old caches must keep loading) and add a case to `OfflineStoreCheck`.
8. Debug a device issue - enable "Debug log", read logcat tag `STIeLMS`, or Save the log to `debug-log.txt`; redact URLs/titles before sharing.
9. Bump the version - `versionCode`/`versionName` in `android/app/build.gradle.kts`.

## 11. Gotchas and known limitations

- The release APK is signed with the debug key (intentional for personal use); it is not a Play-store-ready build.
- Two caches coexist: the WebView HTTP cache and `OfflineStore`. Cache-first affects both (WebView cache mode plus request interception), and "Clear cache" clears both.
- Only `GET` `http`/`https` requests are served from the store; POSTs always hit the network.
- The limit is enforced on stored (post-compression) payload bytes; the index's size column records the plain size.
- TTL is an eviction preference, not a cleanup job: nothing is deleted just because it is 30 days old.
- A manual "Cache site" start ignores "Wi-Fi Cache only"; only the automatic crawl is gated.
- The Wi-Fi check is transport-based: a phone hotspot counts as Wi-Fi, and metered Wi-Fi is not distinguished.
- Replacing the zstd dictionary breaks decoding of previously stored zstd payloads (the format stores no dictionary id). They stay in the index until evicted or cleared and are served as misses.
- The "Finished course" and "Large files" rows in "What to cache" never show a size, and their delete dialog never appears: `MainActivity.cacheKeyFor` has no branch returning `cache_finished` or `cache_large_files`, so those entries are counted under other categories (finished-course pages under Enrolled course).
- `MainActivity` is the largest class in the module (about 1,600 lines) and builds all UI in code; there is no layout XML to edit, so search inside `onCreate`/`configureWebView` for view code.
- API 21 discipline: no `java.nio.file`, `Collections.sort` instead of `List#sort`, plain `Map` get/put instead of `Map#merge`. Keep that style in new code (the code comments call this out).
- `MainActivity.isOnline()` uses the deprecated `NetworkInfo.isConnected()`, while the crawler uses `NET_CAPABILITY_INTERNET` on API 23+: a captive portal can look online to the WebView fallback logic.
- `CrawlService` builds its own user agent (`WebSettings.getDefaultUserAgent`) instead of reusing the activity's; both strip `; wv`, but they are independent code paths.
- `DebugLog` keeps only 300 lines, is off by default, logs URLs and titles verbatim, and is cleared when logging is turned off - treat saved logs as sensitive.
- `allowBackup="false"` means the offline cache and preferences are not part of Android Auto Backup.
- TODOs left in the code: dataSync foreground service time limit (F-37), no wake lock so a crawl can stall in deep sleep (F-38), page limit counts stored pages only (F-39), UTF-8 assumed for extracted markup instead of the Content-Type charset (F-26), `HttpURLConnection` hides some raw headers (F-15), GET side effects only guarded by a deny-list (F-17), FNV-1a seen-set collisions (F-33), completed-course regex heuristic (F-42).
